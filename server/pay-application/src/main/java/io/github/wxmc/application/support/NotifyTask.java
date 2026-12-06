package io.github.wxmc.application.support;

/**
 * 回调处理任务（从 {@code notify_log.decrypted_body} 还原）。
 *
 * <p>把它显式序列化落库，而不是"处理时再解析一遍原始报文"，
 * 是为了让回调的可重放性不依赖渠道接口是否还能返回同样内容——
 * 三个月后补处理一条失败回调时，渠道早就查不到那条报文了。</p>
 *
 * @param tradeState 渠道标准化状态名（TradeState）
 * @param occurredAt ISO-8601 时间
 */
public record NotifyTask(
    long merchantId,
    long notifyLogId,
    String eventType,
    String resourceId,
    String outTradeNo,
    String transactionId,
    String outRefundNo,
    String tradeState,
    long amountCents,
    long paidAmountCents,
    long refundAmountCents,
    String payerOpenId,
    String occurredAt,
    /* 退款类回调的标准化退款状态（SUCCESS/CLOSED/ABNORMAL/PROCESSING），交易类为 null。 */
    String refundState
) {
}
