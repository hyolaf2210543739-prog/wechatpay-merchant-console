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
    String decryptedJson
) {

    public boolean isPaymentEvent() {
        return eventType != null && eventType.contains("TRANSACTION");
    }

    public boolean isRefundEvent() {
        return eventType != null && eventType.contains("REFUND");
    }
}
