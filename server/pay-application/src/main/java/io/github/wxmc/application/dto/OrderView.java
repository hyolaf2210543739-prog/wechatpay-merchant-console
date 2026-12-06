package io.github.wxmc.application.dto;

import io.github.wxmc.domain.order.OrderStatus;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.refund.RefundOrder;
import java.time.Instant;
import java.util.List;

/**
 * 订单详情视图。金额一律为"分"，且同时给出"这笔钱从哪来"的溯源信息（企划书 13.6）。
 */
public record OrderView(
    long id,
    String outTradeNo,
    long merchantId,
    Long storeId,
    String appId,
    String subAppId,
    String channel,
    String payMethod,
    long amountCents,
    long paidAmountCents,
    long refundedAmountCents,
    long refundableAmountCents,
    long feeAmountCents,
    int feeRateBp,
    OrderStatus status,
    boolean refundable,
    String transactionId,
    String description,
    String payerOpenIdMasked,
    Instant createdAt,
    Instant expireAt,
    Instant paidAt,
    Instant closedAt,
    String closeReason,
    List<OrderStateLogView> stateLogs,
    List<RefundView> refunds
) {

    public static OrderView of(PaymentOrder order, List<OrderStateLogView> stateLogs, List<RefundOrder> refunds) {
        return new OrderView(order.id(), order.outTradeNo(), order.merchantId(), order.storeId(),
            order.appId(), order.subAppId(), order.channel().name(), order.payMethod().name(),
            order.amount().cents(), order.paidAmount().cents(), order.refundedAmount().cents(),
            order.refundableBalance().cents(), order.feeAmount().cents(), order.feeRateBp(),
            order.status(), order.isRefundable(), order.transactionId(), order.description(),
            maskOpenId(order.payerOpenId()), order.createdAt(), order.expireAt(), order.paidAt(),
            order.closedAt(), order.closeReason(), stateLogs,
            refunds == null ? List.of() : refunds.stream().map(RefundView::of).toList());
    }

    /** 展示脱敏：只保留前 6 后 4（L3 敏感字段，企划书 11.5）。 */
    static String maskOpenId(String openId) {
        if (openId == null || openId.length() <= 10) {
            return openId == null ? null : "***";
        }
        return openId.substring(0, 6) + "****" + openId.substring(openId.length() - 4);
    }
}
