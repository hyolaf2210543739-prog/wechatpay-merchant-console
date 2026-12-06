package io.github.wxmc.application.dto;

import io.github.wxmc.domain.order.OrderStatus;
import java.time.Instant;

/**
 * 下单响应。前端用 {@code prepayId} 调 {@code wx.requestPayment}。
 *
 * <p>{@code status=CREATED} 表示本地单已建、渠道下单未成功（可凭单号重试或稍后查询）；
 * 此时 {@code prepayId} 为空，前端应提示"支付暂不可用"而不是让用户干等。</p>
 */
public record PrepayView(
    String outTradeNo,
    String prepayId,
    String codeUrl,
    OrderStatus status,
    Instant expireAt,
    String message
) {
}
