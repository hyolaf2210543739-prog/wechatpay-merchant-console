package io.github.wxmc.domain.channel;

import io.github.wxmc.domain.money.Money;
import java.time.Instant;

/**
 * 标准化后的回调事件。
 *
 * <p>{@code dedupKey} 由适配层按 "eventType + outTradeNo + resourceId" 生成，
 * 落库时是 {@code notify_log} 的唯一索引 —— 这是四道闸中的第 2 道。</p>
 */
public record NotifyEvent(
    long merchantId,
    String dedupKey,
    String eventType,
    String resourceId,
    String outTradeNo,
    String transactionId,
    String outRefundNo,
    TradeState tradeState,
    Money amount,
    Money refundAmount,
    Money paidAmount,
    String payerOpenId,
    Instant occurredAt,
    String rawJson,
    String decryptedJson,
    /* 退款事件专用的标准化状态；交易事件为 null。 */
    RefundState refundState
) {

    /**
     * 兼容构造器：交易类回调不需要退款状态。
     *
     * <p>保留它是为了让"只关心交易事件"的渠道实现不必被迫传 {@code null} 占位，
     * 同时避免因为新增字段而破坏已实现的适配层（向后兼容优先，企划书 16.5）。</p>
     */
    public NotifyEvent(long merchantId, String dedupKey, String eventType, String resourceId,
                       String outTradeNo, String transactionId, String outRefundNo, TradeState tradeState,
                       Money amount, Money refundAmount, Money paidAmount, String payerOpenId,
                       Instant occurredAt, String rawJson, String decryptedJson) {
        this(merchantId, dedupKey, eventType, resourceId, outTradeNo, transactionId, outRefundNo, tradeState,
            amount, refundAmount, paidAmount, payerOpenId, occurredAt, rawJson, decryptedJson, null);
    }

    public boolean isPaymentEvent() {
        return eventType != null && eventType.contains("TRANSACTION");
    }

    public boolean isRefundEvent() {
        return eventType != null && eventType.contains("REFUND");
    }
}
