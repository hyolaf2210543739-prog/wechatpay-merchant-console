package io.github.wxmc.domain.channel;

import io.github.wxmc.domain.money.Money;
import java.time.Instant;

/**
 * 主动查单结果（四道闸之第三道的数据来源）。
 *
 * <p>回调 ≠ 准绳，主动查单才是。查单结果必须能回答：是否到账、到账多少、渠道单号是什么。</p>
 */
public record ChannelOrderQuery(
    String outTradeNo,
    String transactionId,
    Money amount,
    Money paidAmount,
    TradeState state,
    Instant paidAt,
    String rawJson
) {
}
