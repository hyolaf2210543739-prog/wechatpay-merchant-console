package io.github.wxmc.application.service;

import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.dto.RefundRequestCommand;
import io.github.wxmc.application.dto.RefundSearchQuery;
import io.github.wxmc.application.dto.RefundView;
import io.github.wxmc.application.port.ChannelRegistry;
import io.github.wxmc.application.port.CursorPage;
import io.github.wxmc.application.port.PaymentOrderRepository;
import io.github.wxmc.application.port.RefundOrderRepository;
import io.github.wxmc.application.support.RiskControlService;
import io.github.wxmc.application.support.RiskDecision;
import io.github.wxmc.application.support.TradeNoGenerator;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.channel.ChannelException;
import io.github.wxmc.domain.channel.ChannelRefundResult;
import io.github.wxmc.domain.channel.PayChannel;
import io.github.wxmc.domain.channel.RefundCommand;
import io.github.wxmc.domain.channel.RefundState;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.OrderSource;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.refund.RefundOrder;
import io.github.wxmc.domain.refund.RefundStatus;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 退款用例（P0 模块二）。
 *
 * <p>退款是全系统<b>最容易产生资损</b>的写路径，因此这里坚持四条：</p>
 * <ol>
 *   <li>行锁：{@code SELECT ... FOR UPDATE} 锁支付单，串行化同一订单的并发退款；</li>
 *   <li>在途扣减：可退余额 = 已付 − 已成功退款 − 在途退款，防止"两笔并发各退一半以上"；</li>
 *   <li>双人复核：大额 / 非工作时间自动转复核，复核人不得为发起人；</li>
 *   <li>先本地、后渠道，且幂等键是 {@code out_refund_no}，重试永不产生重复退款。</li>
 * </ol>
 */
public class RefundApplicationService {

    private static final int MAX_PAGE_LIMIT = 100;
    private static final int DEFAULT_PAGE_LIMIT = 20;

    private final RefundOrderRepository refunds;
    private final PaymentOrderRepository orders;
    private final MerchantApplicationService merchants;
    private final ChannelRegistry channels;
    private final RiskControlService risk;
    private final AuditService audit;
    private final PaymentStateRecorder recorder;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final TradeNoGenerator tradeNos;

    public RefundApplicationService(RefundOrderRepository refunds, PaymentOrderRepository orders,
                                    MerchantApplicationService merchants, ChannelRegistry channels,
                                    RiskControlService risk, AuditService audit, PaymentStateRecorder recorder,
                                    TransactionTemplate tx, Clock clock, TradeNoGenerator tradeNos) {
        this.refunds = refunds;
        this.orders = orders;
        this.merchants = merchants;
        this.channels = channels;
        this.risk = risk;
        this.audit = audit;
        this.recorder = recorder;
        this.tx = tx;
        this.clock = clock;
        this.tradeNos = tradeNos;
    }

    /**
     * 发起退款。命中复核规则时只落单，不提交渠道。
     */
    public RefundView request(RefundRequestCommand command, DataScope scope, AuditContext context) {
        Objects.requireNonNull(command, "command");
        PaymentOrder snapshot = orders.findByOutTradeNo(command.outTradeNo())
            .orElseThrow(() -> new DomainException(ErrorCodes.ORDER_NOT_FOUND, "订单不存在"));
        scope.requireMerchantAccess(snapshot.merchantId());
        Money amount = Money.ofCents(command.amountCents());
        Instant now = clock.instant();

        RefundOrder created = tx.execute(status -> {
            PaymentOrder order = orders.findByIdForUpdate(snapshot.id())
                .orElseThrow(() -> new DomainException(ErrorCodes.ORDER_NOT_FOUND, "订单不存在"));
            // 先判状态再判余额：未支付的单退款应得到"状态不允许"（30003）而不是"余额不足"（40002），
            // 否则前端会把状态问题误读成金额问题（领域侧 PaymentOrder.requestRefund 的注释也是这个要求）。
            if (!order.status().isPaidLike()) {
                throw new DomainException(ErrorCodes.ORDER_STATE_ILLEGAL,
                    "当前状态 " + order.status() + " 不允许发起退款");
            }
            Money available = availableForRefund(order);
            if (amount.isGreaterThan(available)) {
                throw new DomainException(ErrorCodes.REFUND_AMOUNT_EXCEEDED,
                    "本次退款 " + amount.toYuanString() + " 超过当前可退余额 " + available.toYuanString()
                        + "（已扣除在途退款）");
            }
            RiskDecision decision = risk.evaluateRefund(order.id(), amount, context.actorId(), now);
            if (!decision.allowed()) {
                audit.denied(context, AuditAction.REFUND_CREATE, "PAYMENT_ORDER", order.outTradeNo(),
                    null, Map.of("rule", String.valueOf(decision.ruleCode()), "reason", decision.reason()));
                throw new DomainException(ErrorCodes.REFUND_NEEDS_APPROVAL, decision.reason());
            }
            RefundOrder refund = RefundOrder.builder()
                .outRefundNo(tradeNos.nextRefundNo(now))
                .paymentOrderId(order.id())
                .outTradeNo(order.outTradeNo())
                .amount(amount)
                .reason(command.reason())
                .operatorId(context.actorId())
                .requiresApproval(decision.requiresApproval())
                .createdAt(now)
                .build();
            refunds.insert(refund);
            recorder.apply(order, order.requestRefund(amount, OrderSource.MANUAL, now), OrderSource.MANUAL, context);
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("amount", amount.cents());
            after.put("requiresApproval", decision.requiresApproval());
            after.put("rule", decision.ruleCode());
            audit.success(context, AuditAction.REFUND_CREATE, "REFUND_ORDER", refund.outRefundNo(), null, after);
            return refund;
        });
        if (created == null) {
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "退款单创建失败");
        }
        if (created.awaitingApproval()) {
            return RefundView.of(created);
        }
        return submitToChannel(created.id(), context);
    }

    /**
     * 双人复核通过后提交渠道。
     */
    public RefundView approve(String outRefundNo, String note, DataScope scope, AuditContext context) {
        RefundOrder target = refunds.findByOutRefundNo(outRefundNo)
            .orElseThrow(() -> new DomainException(ErrorCodes.REFUND_NOT_FOUND, "退款单不存在"));
        PaymentOrder order = orders.findById(target.paymentOrderId())
            .orElseThrow(() -> new DomainException(ErrorCodes.ORDER_NOT_FOUND, "订单不存在"));
        scope.requireMerchantAccess(order.merchantId());

        Boolean approved = tx.execute(status -> {
            RefundOrder locked = refunds.findByIdForUpdate(target.id())
                .orElseThrow(() -> new DomainException(ErrorCodes.REFUND_NOT_FOUND, "退款单不存在"));
            boolean done = locked.approve(context.actorId(), clock.instant());
            if (done) {
                refunds.update(locked);
                Map<String, Object> after = new LinkedHashMap<>();
                after.put("approvedBy", context.actorId());
                after.put("note", note);
                audit.success(context, AuditAction.REFUND_APPROVE, "REFUND_ORDER", locked.outRefundNo(),
                    null, after);
            }
            return done;
        });
        if (Boolean.FALSE.equals(approved)) {
            // 已复核过：幂等返回当前状态
            return RefundView.of(refunds.findByOutRefundNo(outRefundNo).orElseThrow());
        }
        return submitToChannel(target.id(), context);
    }

    /**
     * 提交渠道（幂等：同一 {@code out_refund_no} 重复提交由渠道侧去重）。
     */
    public RefundView submitToChannel(long refundId, AuditContext context) {
        RefundOrder refund = refunds.findById(refundId)
            .orElseThrow(() -> new DomainException(ErrorCodes.REFUND_NOT_FOUND, "退款单不存在"));
        if (!refund.canSubmitToChannel()) {
            return RefundView.of(refund);
        }
        PaymentOrder order = orders.findById(refund.paymentOrderId())
            .orElseThrow(() -> new DomainException(ErrorCodes.ORDER_NOT_FOUND, "订单不存在"));
        Merchant merchant = merchants.get(order.merchantId(), DataScope.all());
        PayChannel channel = channels.resolve(order.channel(), merchant.id(), order.appId(), order.subAppId());
        try {
            ChannelRefundResult result = channel.refund(new RefundCommand(
                merchants.channelContext(merchant), refund.outTradeNo(), refund.outRefundNo(),
                refund.amount(), order.paidAmount(), refund.reason(), null));
            applyChannelResult(refundId, result, OrderSource.MANUAL, context);
        } catch (ChannelException ex) {
            if (!ex.retryable()) {
                applyChannelResult(refundId, new ChannelRefundResult(null, RefundState.CLOSED,
                    ex.getMessage(), null), OrderSource.MANUAL, context);
            } else {
                // 可重试：保持 CREATED 并在审计里留痕，由补提交任务重试（幂等安全）
                audit.failure(context, AuditAction.REFUND_CREATE, "REFUND_ORDER", refund.outRefundNo(),
                    null, Map.of("channelError", String.valueOf(ex.channelCode())));
            }
        }
        return RefundView.of(refunds.findById(refundId).orElseThrow());
    }

    /**
     * 主动查询退款（异步退款收敛）。
     */
    public RefundView queryChannel(String outRefundNo, DataScope scope, AuditContext context) {
        RefundOrder refund = refunds.findByOutRefundNo(outRefundNo)
            .orElseThrow(() -> new DomainException(ErrorCodes.REFUND_NOT_FOUND, "退款单不存在"));
        PaymentOrder order = orders.findById(refund.paymentOrderId())
            .orElseThrow(() -> new DomainException(ErrorCodes.ORDER_NOT_FOUND, "订单不存在"));
        scope.requireMerchantAccess(order.merchantId());
        if (refund.status().isTerminal()) {
            return RefundView.of(refund);
        }
        Merchant merchant = merchants.get(order.merchantId(), DataScope.all());
        PayChannel channel = channels.resolve(order.channel(), merchant.id(), order.appId(), order.subAppId());
        ChannelRefundResult result = channel.queryRefund(outRefundNo, merchants.channelContext(merchant));
        applyChannelResult(refund.id(), result, OrderSource.QUERY, context);
        return RefundView.of(refunds.findById(refund.id()).orElseThrow());
    }

    /**
     * 应用渠道退款结果。回调链路与查单链路共用，保证两条路径收敛到同一状态机。
     */
    public void applyChannelResult(long refundId, ChannelRefundResult result, OrderSource source,
                                   AuditContext context) {
        tx.executeWithoutResult(status -> {
            RefundOrder refund = refunds.findByIdForUpdate(refundId)
                .orElseThrow(() -> new DomainException(ErrorCodes.REFUND_NOT_FOUND, "退款单不存在"));
            PaymentOrder order = orders.findByIdForUpdate(refund.paymentOrderId())
                .orElseThrow(() -> new DomainException(ErrorCodes.ORDER_NOT_FOUND, "订单不存在"));
            Instant now = clock.instant();
            switch (result.state()) {
                case SUCCESS -> {
                    refund.markSuccess(result.channelRefundId() == null ? "UNKNOWN" : result.channelRefundId(), now);
                    refunds.update(refund);
                    recorder.applyRefundSuccess(order, order.refundSucceeded(refund.amount(), source, now),
                        refund.amount(), source, context);
                }
                case PROCESSING -> {
                    refund.markProcessing();
                    refunds.update(refund);
                }
                case CLOSED, ABNORMAL -> {
                    refund.markFailed(result.failureReason(), now);
                    refunds.update(refund);
                    recorder.apply(order, order.refundFailed(result.failureReason(), source, now), source, context);
                }
                default -> { }
            }
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("channelState", result.state().name());
            after.put("channelRefundId", result.channelRefundId());
            audit.success(context, AuditAction.REFUND_CREATE, "REFUND_ORDER", refund.outRefundNo(), null, after);
        });
    }

    public CursorPage<RefundView> search(RefundSearchQuery query, DataScope scope) {
        int limit = Math.min(query.limit() <= 0 ? DEFAULT_PAGE_LIMIT : query.limit(), MAX_PAGE_LIMIT);
        List<RefundStatus> statuses = query.statuses() == null ? List.of()
            : query.statuses().stream().map(v -> RefundStatus.valueOf(v.toUpperCase(Locale.ROOT))).toList();
        List<Long> merchantIds = query.merchantId() != null
            ? List.of(query.merchantId())
            : List.copyOf(scope.merchantIds());
        CursorPage<RefundOrder> page = refunds.search(new RefundOrderRepository.RefundQuery(
            scope.type() == io.github.wxmc.domain.rbac.DataScopeType.ALL, merchantIds, statuses,
            query.createdFrom(), query.createdTo(), query.outRefundNo(), query.outTradeNo(),
            query.cursor(), limit));
        return new CursorPage<>(page.items().stream().map(RefundView::of).toList(), page.nextCursor());
    }

    /** 可退余额 = 订单可退 − 在途退款（CREATED / PROCESSING）。 */
    Money availableForRefund(PaymentOrder order) {
        Money inFlight = Money.ZERO;
        for (RefundOrder refund : refunds.findInFlightByPaymentOrderId(order.id())) {
            inFlight = inFlight.plus(refund.amount());
        }
        return order.refundableBalance().minus(inFlight);
    }

    /**
     * 待提交 / 待收敛的退款补偿（定时任务）。
     *
     * @return 处理条数
     */
    public int retryPending(int limit) {
        int handled = 0;
        for (RefundOrder refund : refunds.findPendingSubmit(limit)) {
            if (!refund.canSubmitToChannel()) {
                continue;
            }
            submitToChannel(refund.id(), AuditContext.system("job-refund-retry"));
            handled++;
        }
        for (RefundOrder refund : refunds.findStuckProcessing(clock.instant().minusSeconds(60), limit)) {
            queryChannel(refund.outRefundNo(), DataScope.all(), AuditContext.system("job-refund-query"));
            handled++;
        }
        return handled;
    }
}
