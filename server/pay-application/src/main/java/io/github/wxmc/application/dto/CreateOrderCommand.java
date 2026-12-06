package io.github.wxmc.application.dto;

import io.github.wxmc.domain.channel.PayMethod;

/**
 * 创建订单（含向渠道下单）。
 *
 * <p>金额以"分"传入，服务端不接受前端传来的"元"字符串，避免解析歧义。</p>
 */
public record CreateOrderCommand(
    long merchantId,
    Long storeId,
    String appId,
    String subAppId,
    long amountCents,
    PayMethod payMethod,
    String description,
    String payerOpenId,
    String attach,
    String notifyUrl
) {
}
