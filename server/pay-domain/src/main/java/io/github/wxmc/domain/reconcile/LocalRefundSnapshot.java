package io.github.wxmc.domain.reconcile;

import io.github.wxmc.domain.money.Money;
import java.util.Objects;

/**
 * 本地退款单在对账场景下的只读快照。
 */
public record LocalRefundSnapshot(
    long refundId,
    String outRefundNo,
    String outTradeNo,
    Money amount,
    String status
) {

    public LocalRefundSnapshot {
        Objects.requireNonNull(outRefundNo, "outRefundNo");
        Objects.requireNonNull(outTradeNo, "outTradeNo");
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(status, "status");
    }
}
