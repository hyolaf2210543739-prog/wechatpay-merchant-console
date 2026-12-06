package io.github.wxmc.domain.reconcile;

import io.github.wxmc.domain.money.Money;
import java.util.Objects;

/**
 * 本地支付单在对账场景下的只读快照（避免对账把整个聚合根搬进内存）。
 */
public record LocalOrderSnapshot(
    long orderId,
    String outTradeNo,
    String transactionId,
    Money paidAmount,
    Money refundedAmount,
    String status,
    String tradeState
) {

    public LocalOrderSnapshot {
        Objects.requireNonNull(outTradeNo, "outTradeNo");
        Objects.requireNonNull(paidAmount, "paidAmount");
        Objects.requireNonNull(refundedAmount, "refundedAmount");
        Objects.requireNonNull(status, "status");
    }
}
