package io.github.wxmc.application.service;

import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.dto.CreateOrderCommand;
import io.github.wxmc.application.dto.OrderSearchQuery;
import io.github.wxmc.application.dto.OrderStateLogView;
import io.github.wxmc.application.dto.OrderView;
import io.github.wxmc.application.dto.PrepayView;
import io.github.wxmc.application.port.ChannelRegistry;
import io.github.wxmc.application.port.CursorPage;
import io.github.wxmc.application.port.PaymentOrderRepository;
import io.github.wxmc.application.port.RefundOrderRepository;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.channel.ChannelContext;
import io.github.wxmc.domain.channel.ChannelException;
import io.github.wxmc.domain.channel.ChannelOrderQuery;
import io.github.wxmc.domain.channel.CloseCommand;
import io.github.wxmc.domain.channel.PayChannel;
import io.github.wxmc.domain.channel.PrepayCommand;
import io.github.wxmc.domain.channel.PrepayResult;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.OrderSource;
import io.github.wxmc.domain.order.OrderStatus;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.rbac.DataScope;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 订单中心用例（P0 模块二）。
 *
 * <p>下单顺序严格遵守企划书 5.3 第 3 条：<b>先建本地单，再请求微信</b>。
 * 只反过来的写法，在网络超时那天会产生"钱扣了、单丢了"的黑洞。</p>
 *
 * <p>关键路径（12.4）：</p>
 * <ol>
 *   <li>本地事务内建单（CREATED）→ 提交；</li>
 *   <li>事务外调微信统一下单（不在长事务里持有连接等外部 HTTP）；</li>
 *   <li>成功后迁移到 PAYING 并返回 prepay_id。</li>
 * </ol>
 */
public class OrderApplicationService {

    private static final int MAX_PAGE_LIMIT = 100;
    private static final int DEFAULT_PAGE_LIMIT = 20;
    /** 订单默认有效期 2 小时，与 prepay_id 生命周期一致。 */
    private static final Duration ORDER_TTL = Duration.ofHours(2);

    private final PaymentOrderRepository orders;
    private final RefundOrderRepository refundOrders;
    private final MerchantApplicationService merchants;
    private final ChannelRegistry channels;
    private final AuditService audit;
    private final PaymentStateRecorder recorder;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final TradeNoHolder tradeNos;

    public OrderApplicationService(PaymentOrderRepository orders, RefundOrderRepository refundOrders,
                                   MerchantApplicationService merchants, ChannelRegistry channels,
                                   AuditService audit, PaymentStateRecorder recorder, TransactionTemplate tx,
                                   Clock clock, TradeNoHolder tradeNos) {
        this.orders = orders;
        this.refundOrders = refundOrders;
        this.merchants = merchants;
        this.channels = channels;
        this.audit = audit;
        this.recorder = recorder;
        this.tx = tx;
        this.clock = clock;
        this.tradeNos = tradeNos;
    }

    /** 单号生成器的薄包装，便于测试替换。 */
    @FunctionalInterface
    public interface TradeNoHolder {
        String nextOrderNo(Instant now);
    }

    /**
     * 创建订单并向渠道下单。
     */
    public PrepayView createOrder(CreateOrderCommand command, DataScope scope, AuditContext context) {
        Objects.requireNonNull(command, "command");
        Merchant merchant = merchants.get(command.merchantId(), scope);
        if (!merchant.canPrepay()) {
            throw new DomainException(ErrorCodes.MERCHANT_DISABLED,
                "商户当前状态为 " + merchant.status() + "，不允许下单");
        }
        Money amount = Money.ofAmount(command.amountCents());
        // 金额为 0 的订单在渠道侧是无意义的（企划书 7.1 金额单位是分，0 分等于白送一个单号），
        // 必须在本地就拒掉：否则会留下"永远付不了"的脏单，且要等对账才能发现（缺陷 D-1）。
        if (!amount.isPositive()) {
            throw new DomainException(ErrorCodes.ORDER_AMOUNT_INVALID, "订单金额必须大于 0");
        }
        if (command.payMethod().requiresOpenId()
            && (command.payerOpenId() == null || command.payerOpenId().isBlank())) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "JSAPI 支付必须提供 payerOpenId");
        }
        Instant now = clock.instant();
        String outTradeNo = tradeNos.nextOrderNo(now);
        String appId = command.appId() != null ? command.appId() : merchant.appId();
        String subAppId = command.subAppId() != null ? command.subAppId() : merchant.subAppId();

        PaymentOrder order = PaymentOrder.builder()
            .outTradeNo(outTradeNo)
            .merchantId(merchant.id())
            .storeId(command.storeId())
            .appId(appId)
            .subAppId(subAppId)
            .channel(io.github.wxmc.domain.channel.ChannelType.WECHAT_PAY)
            .payMethod(command.payMethod())
            .amount(amount)
            .feeRateBp(merchant.feeRateBp())
            .description(command.description())
            .payerOpenId(command.payerOpenId())
            .attach(command.attach())
            .createdAt(now)
            .expireAt(now.plus(ORDER_TTL))
            .build();

        // 第 1 步：本地事务建单，唯一索引兜住重复
        tx.executeWithoutResult(status -> {
            orders.insert(order);
            audit.success(context, AuditAction.ORDER_CREATE, "PAYMENT_ORDER", outTradeNo,
                null, recorder.describe(order));
        });

        // 第 2 步：事务外请求渠道
        ChannelContext channelContext = merchants.channelContext(merchant);
        PayChannel channel = channels.resolve(order.channel(), merchant.id(), appId, subAppId);
        try {
            PrepayResult result = channel.prepay(new PrepayCommand(channelContext, outTradeNo, amount,
                command.description(), command.payerOpenId(), command.payMethod(), order.expireAt(),
                command.attach(), command.notifyUrl()));
            // 第 3 步：迁移到 PAYING
            recorder.apply(order, order.markPrepayCreated(result.prepayId(), OrderSource.QUERY, clock.instant()),
                OrderSource.QUERY, context);
            return new PrepayView(outTradeNo, result.prepayId(), result.codeUrl(), order.status(),
                order.expireAt(), "支付凭证已下发");
        } catch (ChannelException ex) {
            if (ex.retryable()) {
                // 本地单已存在，可凭单号重试/查证：绝不因为渠道抖动就"把单丢了"
                audit.failure(context, AuditAction.ORDER_CREATE, "PAYMENT_ORDER", outTradeNo,
                    null, java.util.Map.of("channelError", String.valueOf(ex.channelCode())));
                return new PrepayView(outTradeNo, null, null, order.status(), order.expireAt(),
                    "支付通道暂时不可用，订单已创建，可稍后重新发起支付");
            }
            recorder.apply(order, order.markPayFailed(ex.getMessage(), OrderSource.QUERY, clock.instant()),
                OrderSource.QUERY, context);
            throw new DomainException(ErrorCodes.ORDER_CHANNEL_ERROR, "下单失败：" + ex.getMessage());
        }
    }

    /**
     * 重新拉起支付：同一订单重新下单获取新的 prepay_id（禁止复用旧凭证，企划书 10.1 ③）。
     */
    public PrepayView reprepay(String outTradeNo, DataScope scope, AuditContext context) {
        PaymentOrder order = requireOrder(outTradeNo, scope);
        if (order.status() != OrderStatus.CREATED && order.status() != OrderStatus.PAYING
            && order.status() != OrderStatus.PAY_FAILED) {
            throw new DomainException(ErrorCodes.ORDER_STATE_ILLEGAL,
                "当前状态 " + order.status() + " 不允许重新发起支付");
        }
        Merchant merchant = merchants.get(order.merchantId(), scope);
        if (order.isExpired(clock.instant())) {
            throw new DomainException(ErrorCodes.ORDER_CLOSED, "订单已过期，请重新下单");
        }
        PayChannel channel = channels.resolve(order.channel(), merchant.id(), order.appId(), order.subAppId());
        PrepayResult result = channel.prepay(new PrepayCommand(merchants.channelContext(merchant),
            order.outTradeNo(), order.amount(), order.description(), order.payerOpenId(), order.payMethod(),
            order.expireAt(), order.attach(), null));
        int versionBefore = order.version();
        boolean transitioned = recorder.apply(order,
            order.markPrepayCreated(result.prepayId(), OrderSource.MANUAL, clock.instant()), OrderSource.MANUAL,
            context);
        if (!transitioned && order.version() != versionBefore && !orders.update(order)) {
            // 幂等迁移（订单本来就是 PAYING）：状态没变但 prepay_id 换新了，必须单独落库，
            // 否则"最后一次下发的凭证"只存在于内存与响应里（排查时看到的是旧凭证）。
            throw new DomainException(ErrorCodes.ORDER_STATE_ILLEGAL, "订单状态被并发修改，请重试");
        }
        return new PrepayView(order.outTradeNo(), result.prepayId(), result.codeUrl(), order.status(),
            order.expireAt(), "已重新生成支付凭证");
    }

    public OrderView detail(String outTradeNo, DataScope scope) {
        PaymentOrder order = requireOrder(outTradeNo, scope);
        List<OrderStateLogView> logs = orders.findStateLogs(order.id()).stream()
            .map(OrderStateLogView::of)
            .toList();
        return OrderView.of(order, logs, refundOrders.search(new RefundOrderRepository.RefundQuery(
            scope.type() == io.github.wxmc.domain.rbac.DataScopeType.ALL,
            List.copyOf(scope.merchantIds()), List.of(), null, null, null, outTradeNo, null, 20)).items());
    }

    public CursorPage<OrderView> search(OrderSearchQuery query, DataScope scope) {
        int limit = Math.min(query.limit() <= 0 ? DEFAULT_PAGE_LIMIT : query.limit(), MAX_PAGE_LIMIT);
        List<OrderStatus> statuses = query.statuses() == null ? List.of()
            : query.statuses().stream().map(v -> OrderStatus.valueOf(v.toUpperCase(Locale.ROOT))).toList();
        List<Long> merchantIds = query.merchantId() != null
            ? List.of(query.merchantId())
            : List.copyOf(scope.merchantIds());
        PaymentOrderRepository.OrderQuery repoQuery = new PaymentOrderRepository.OrderQuery(
            scope.type() == io.github.wxmc.domain.rbac.DataScopeType.ALL, merchantIds,
            query.storeId() == null ? List.of() : List.of(query.storeId()), statuses,
            query.createdFrom(), query.createdTo(), query.outTradeNo(), query.transactionId(),
            query.cursor(), limit);
        CursorPage<PaymentOrder> page = orders.search(repoQuery);
        return new CursorPage<>(page.items().stream().map(order -> OrderView.of(order, List.of(), List.of())).toList(),
            page.nextCursor());
    }

    /**
     * 主动查单（四道闸第三道的手动触发入口）。
     */
    public OrderView syncFromChannel(String outTradeNo, DataScope scope, AuditContext context) {
        PaymentOrder order = requireOrder(outTradeNo, scope);
        if (order.status().isTerminal() || order.status().isPaidLike()) {
            return detail(outTradeNo, scope);
        }
        Merchant merchant = merchants.get(order.merchantId(), scope);
        PayChannel channel = channels.resolve(order.channel(), merchant.id(), order.appId(), order.subAppId());
        ChannelOrderQuery query = channel.query(outTradeNo, merchants.channelContext(merchant));
        applyQueryResult(order, query, OrderSource.QUERY, context);
        return detail(outTradeNo, scope);
    }

    /**
     * 应用渠道查单结果（回调补偿与人工查单共用）。
     */
    public void applyQueryResult(PaymentOrder order, ChannelOrderQuery query, OrderSource source,
                                 AuditContext context) {
        if (query.state().isPaid()) {
            recorder.apply(order, order.markPaid(query.paidAmount(), query.transactionId(), source, clock.instant()),
                source, context);
        } else if (query.state().isFinalUnpaid() && order.status() == OrderStatus.PAYING) {
            audit.success(context, AuditAction.ORDER_CLOSE, "PAYMENT_ORDER", order.outTradeNo(),
                null, java.util.Map.of("channelState", query.state().name()));
        }
    }

    /**
     * 关单：<b>先关渠道，再关本地</b>。
     *
     * <p>反过来做，一旦渠道关单失败，用户仍可能付款，
     * 而本地已是终态 CLOSED —— 那笔钱只能靠次日对账发现（长款）。</p>
     */
    public OrderView close(String outTradeNo, String reason, DataScope scope, AuditContext context) {
        PaymentOrder order = requireOrder(outTradeNo, scope);
        if (order.status().isPaidLike()) {
            throw new DomainException(ErrorCodes.ORDER_CLOSED, "订单已收款，不能关闭，应发起退款");
        }
        if (order.status() == OrderStatus.CLOSED) {
            return detail(outTradeNo, scope);
        }
        Merchant merchant = merchants.get(order.merchantId(), scope);
        PayChannel channel = channels.resolve(order.channel(), merchant.id(), order.appId(), order.subAppId());
        try {
            channel.close(new CloseCommand(merchants.channelContext(merchant), outTradeNo));
        } catch (ChannelException ex) {
            // 渠道说"已支付"：不是失败，是要先去查单入账
            ChannelOrderQuery query = channel.query(outTradeNo, merchants.channelContext(merchant));
            if (query.state().isPaid()) {
                applyQueryResult(order, query, OrderSource.QUERY, context);
                throw new DomainException(ErrorCodes.ORDER_ALREADY_PAID, "订单已支付，无法关闭");
            }
            audit.failure(context, AuditAction.ORDER_CLOSE, "PAYMENT_ORDER", outTradeNo,
                null, java.util.Map.of("channelError", String.valueOf(ex.channelCode())));
            throw new DomainException(ErrorCodes.ORDER_CHANNEL_ERROR, "渠道关单失败：" + ex.getMessage());
        }
        recorder.apply(order, order.close(reason, OrderSource.MANUAL, clock.instant()), OrderSource.MANUAL, context);
        return detail(outTradeNo, scope);
    }

    public PaymentOrder requireOrder(String outTradeNo, DataScope scope) {
        PaymentOrder order = orders.findByOutTradeNo(outTradeNo)
            .orElseThrow(() -> new DomainException(ErrorCodes.ORDER_NOT_FOUND, "订单不存在"));
        scope.requireMerchantAccess(order.merchantId());
        return order;
    }

    /** 补偿任务用：直接按主键取单（不做数据范围校验，任务本身是全量）。 */
    public Optional<PaymentOrder> findById(long orderId) {
        return orders.findByIdForUpdate(orderId);
    }
}
