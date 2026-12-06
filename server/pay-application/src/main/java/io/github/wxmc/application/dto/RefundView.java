package io.github.wxmc.application.dto;

import io.github.wxmc.domain.refund.RefundOrder;
import java.time.Instant;

/**
 * 退款单视图。
 */
public record RefundView(
    long id,
    String outRefundNo,
    String outTradeNo,
    long amountCents,
    String status,
    String channelRefundId,
    String reason,
    String operatorId,
    boolean requiresApproval,
    String approvedBy,
    Instant approvedAt,
    String failureCode,
    Instant createdAt,
    Instant finishedAt
) {

    public static RefundView of(RefundOrder refund) {
        return new RefundView(refund.id(), refund.outRefundNo(), refund.outTradeNo(), refund.amount().cents(),
            refund.status().name(), refund.channelRefundId(), refund.reason(), refund.operatorId(),
            refund.requiresApproval(), refund.approvedBy(), refund.approvedAt(), refund.failureCode(),
            refund.createdAt(), refund.finishedAt());
    }
}
