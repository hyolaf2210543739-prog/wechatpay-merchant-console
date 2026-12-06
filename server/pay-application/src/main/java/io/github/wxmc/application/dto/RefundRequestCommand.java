package io.github.wxmc.application.dto;

/**
 * 发起退款命令。{@code reason} 会进入审计与对账工单，便于客服复盘。
 */
public record RefundRequestCommand(
    String outTradeNo,
    long amountCents,
    String reason
) {
}
