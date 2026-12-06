package io.github.wxmc.domain.channel;

/**
 * 退款结果。
 *
 * @param failureReason 渠道失败原因（成功时为 null）
 */
public record ChannelRefundResult(String channelRefundId, RefundState state, String failureReason, String rawJson) {
}
