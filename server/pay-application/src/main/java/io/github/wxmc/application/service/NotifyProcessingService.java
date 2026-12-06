package io.github.wxmc.application.service;

import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.port.NotifyLogRepository;
import io.github.wxmc.application.port.PaymentOrderRepository;
import io.github.wxmc.application.port.RefundOrderRepository;
import io.github.wxmc.application.support.NotifyTask;
import io.github.wxmc.application.support.NotifyTaskCodec;
import io.github.wxmc.domain.channel.ChannelRefundResult;
import io.github.wxmc.domain.channel.RefundState;
import io.github.wxmc.domain.channel.TradeState;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.OrderSource;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.refund.RefundOrder;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 回调的异步业务处理（队列消费）。
 *
 * <p>与接收端分离，好处是：接收端的 P99 只需压到 50ms（验签+落库），
 * 而这里可以慢慢做状态机、指标、审计，甚至失败后重试，不影响微信侧体验（企划书 12.1）。</p>
 *
 * <p>失败分类很重要：</p>
 * <ul>
 *   <li>幂等命中（已处理过）→ 标记 DUPLICATE，不再重试；</li>
 *   <li>订单不存在 → 标记 FAIL 且<b>不重试</b>，等次日对账来补录（长款 D01）；</li>
 *   <li>并发冲突/临时异常 → 保持 PENDING，由重试任务处理。</li>
 * </ul>
 */
public class NotifyProcessingService {

    private static final Logger LOG = LoggerFactory.getLogger(NotifyProcessingService.class);

    private final NotifyLogRepository notifyLogs;
    private final PaymentOrderRepository orders;
    private final RefundOrderRepository refunds;
    private final RefundApplicationService refundService;
    private final PaymentStateRecorder recorder;
    private final NotifyTaskCodec codec;
    private final Clock clock;

    public NotifyProcessingService(NotifyLogRepository notifyLogs, PaymentOrderRepository orders,
                                   RefundOrderRepository refunds, RefundApplicationService refundService,
                                   PaymentStateRecorder recorder, NotifyTaskCodec codec, Clock clock) {
        this.notifyLogs = notifyLogs;
        this.orders = orders;
        this.refunds = refunds;
        this.refundService = refundService;
        this.recorder = recorder;
        this.codec = codec;
        this.clock = clock;
    }

    /**
     * 处理一条已落库的回调。
     *
     * @return true 表示本条已终结（成功、重复或明确失败），false 表示需要重试
     */
    public boolean process(long notifyLogId) {
        Optional<NotifyLogRepository.NotifyLogRecord> maybeRecord = notifyLogs.findById(notifyLogId);
        if (maybeRecord.isEmpty()) {
            return true;
        }
        NotifyLogRepository.NotifyLogRecord record = maybeRecord.orElseThrow();
        if (!"PENDING".equals(record.processResult())) {
            return true;
        }
        AuditContext context = new AuditContext(record.traceId(),
            io.github.wxmc.domain.audit.AuditRecord.ActorType.SYSTEM, "notify-" + record.eventType(),
            "channel", "wechatpay-notify");
        NotifyTask task;
        try {
            task = codec.decode(record.decryptedBody());
        } catch (RuntimeException ex) {
            markProcessed(notifyLogId, "FAIL", record);
            LOG.warn("回调任务解析失败 logId={} err={}", notifyLogId, ex.getMessage());
            return true;
        }
        Instant occurredAt = parseInstant(task.occurredAt());
        try {
            Outcome outcome = task.eventType() != null && task.eventType().contains("REFUND")
                ? handleRefund(task, context)
                : handlePayment(task, context, occurredAt);
            markProcessed(notifyLogId, outcome.name(), record);
            return true;
        } catch (io.github.wxmc.domain.common.DomainException ex) {
            // 状态机拒绝（乱序回调）或并发冲突：留痕，交给重试/对账，不在这里"猜"
            LOG.warn("回调处理失败 logId={} code={} msg={}", notifyLogId, ex.code(), ex.getMessage());
            markProcessed(notifyLogId, "FAIL", record);
            return true;
        } catch (RuntimeException ex) {
            LOG.error("回调处理异常，将重试 logId={}", notifyLogId, ex);
            return false;
        }
    }

    private Outcome handlePayment(NotifyTask task, AuditContext context, Instant occurredAt) {
        Optional<PaymentOrder> maybeOrder = orders.findByOutTradeNo(task.outTradeNo());
        if (maybeOrder.isEmpty()) {
            LOG.warn("回调对应的订单不存在（长款，待对账补录） outTradeNo={}", task.outTradeNo());
            return Outcome.FAIL;
        }
        PaymentOrder order = maybeOrder.orElseThrow();
        TradeState state = parseTradeState(task.tradeState());
        if (!state.isPaid()) {
            return Outcome.SUCCESS;
        }
        Money paid = Money.ofCents(Math.max(task.paidAmountCents(), task.amountCents()));
        boolean changed = recorder.apply(order,
            order.markPaid(paid, task.transactionId(), OrderSource.CALLBACK, occurredAt), OrderSource.CALLBACK, context);
        return changed ? Outcome.SUCCESS : Outcome.DUPLICATE;
    }

    private Outcome handleRefund(NotifyTask task, AuditContext context) {
        if (task.outRefundNo() == null || task.outRefundNo().isBlank()) {
            return Outcome.FAIL;
        }
        Optional<RefundOrder> maybeRefund = refunds.findByOutRefundNo(task.outRefundNo());
        if (maybeRefund.isEmpty()) {
            LOG.warn("退款回调对应的退款单不存在 outRefundNo={}", task.outRefundNo());
            return Outcome.FAIL;
        }
        RefundOrder refund = maybeRefund.orElseThrow();
        ChannelRefundResult result = new ChannelRefundResult(task.resourceId(),
            mapRefundState(task.refundState() != null ? task.refundState() : task.tradeState()), null, null);
        refundService.applyChannelResult(refund.id(), result, OrderSource.CALLBACK, context);
        return Outcome.SUCCESS;
    }

    /**
     * 退款状态归一。
     *
     * <p>优先使用适配层给出的 {@code refundState}（来自渠道的 {@code refund_status}）；
     * 没有时退化为按交易状态猜——但"猜"永远只是兜底，不能当主路径：
     * 把 CLOSED 误判成 PROCESSING 会让退款永远停在在途，占用可退余额。</p>
     */
    private RefundState mapRefundState(String rawState) {
        if (rawState == null) {
            return RefundState.PROCESSING;
        }
        return switch (rawState) {
            case "SUCCESS" -> RefundState.SUCCESS;
            case "CLOSED" -> RefundState.CLOSED;
            case "ABNORMAL" -> RefundState.ABNORMAL;
            default -> RefundState.PROCESSING;
        };
    }

    private TradeState parseTradeState(String rawState) {
        if (rawState == null) {
            return TradeState.UNKNOWN;
        }
        try {
            return TradeState.valueOf(rawState);
        } catch (IllegalArgumentException ex) {
            return TradeState.UNKNOWN;
        }
    }

    private Instant parseInstant(String value) {
        try {
            return value == null ? clock.instant() : Instant.parse(value);
        } catch (RuntimeException ex) {
            return clock.instant();
        }
    }

    private void markProcessed(long id, String result, NotifyLogRepository.NotifyLogRecord record) {
        notifyLogs.markProcessed(id, result, clock.instant());
        if (!"SUCCESS".equals(result) && !"DUPLICATE".equals(result)) {
            LOG.info("回调 {} 标记为 {}（retry={}）", id, result, record.retryCount());
        }
    }

    /** 处理结果。 */
    private enum Outcome {
        SUCCESS,
        DUPLICATE,
        FAIL
    }
}
