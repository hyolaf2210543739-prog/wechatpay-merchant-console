package io.github.wxmc.domain.channel;

import io.github.wxmc.domain.money.Money;

/**
 * 退款命令。
 *
 * @param totalAmount 原订单金额（渠道要求传入，用于校验累计退款不超过订单金额）
 */
public record RefundCommand(
    ChannelContext context,
    String outTradeNo,
    String outRefundNo,
    Money refundAmount,
    Money totalAmount,
    String reason,
    String notifyUrl
) {
}
