package io.github.wxmc.application.dto;

import java.time.Instant;
import java.util.List;

/**
 * 订单检索条件（游标分页；禁止大偏移）。
 *
 * <p>{@code merchantId}/{@code storeId} 只是"缩窄范围"的过滤器，
 * 真正的可见范围永远由服务端会话推导的 DataScope 决定（企划书 11.6 A01）。</p>
 */
public record OrderSearchQuery(
    Long merchantId,
    Long storeId,
    List<String> statuses,
    Instant createdFrom,
    Instant createdTo,
    String outTradeNo,
    String transactionId,
    String cursor,
    int limit
) {
}
