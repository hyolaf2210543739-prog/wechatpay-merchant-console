package io.github.wxmc.domain.channel;

/**
 * 关单命令。
 */
public record CloseCommand(ChannelContext context, String outTradeNo) {
}
