package io.github.wxmc.application.dto;

import java.time.Instant;
import java.util.List;

/**
 * 退款检索条件。
 */
public record RefundSearchQuery(
    Long merchantId,
    List<String> statuses,
    Instant createdFrom,
    Instant createdTo,
    String outRefundNo,
    String outTradeNo,
    String cursor,
    int limit
) {
}
