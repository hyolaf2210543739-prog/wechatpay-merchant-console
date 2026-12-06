package io.github.wxmc.domain.channel;

import io.github.wxmc.domain.money.Money;
import java.time.Instant;

/**
 * 下单（获取 prepay_id / code_url）命令。
 *
 * <p>注意 {@code prepayId} 有效期 2 小时且不能被并发复用（企划书 10.1 ③）：
 * 应用层每次拉起支付都应重新下单，而不是把旧 prepay_id 反复下发。</p>
 */
public record PrepayCommand(
    ChannelContext context,
    String outTradeNo,
    Money amount,
    String description,
    String payerOpenId,
    PayMethod payMethod,
    Instant expireAt,
    String attach,
    String notifyUrl
) {
}
