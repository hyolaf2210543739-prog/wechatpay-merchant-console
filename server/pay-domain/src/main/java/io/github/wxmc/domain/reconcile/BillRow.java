package io.github.wxmc.domain.reconcile;

import io.github.wxmc.domain.money.Money;
import java.util.Objects;

/**
 * 渠道账单的一行（解析后的规范化形态，不含原始字符串）。
 *
 * <p>{@code lineNo} 保留原始行号：财务复核时要能一键回到原文件那一行，
 * 这是"对账单可核验"的最低要求。</p>
 */
public record BillRow(
    int lineNo,
    BillType billType,
    String outTradeNo,
    String outRefundNo,
    String transactionId,
    Money amount,
    Money refundAmount,
    Money feeAmount,
    String tradeState,
    String tradeTime
) {

    public BillRow {
        Objects.requireNonNull(billType, "billType");
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(refundAmount, "refundAmount");
        Objects.requireNonNull(feeAmount, "feeAmount");
    }

    /** 退款账单场景下的主键是 {@code out_refund_no}，交易账单则是 {@code out_trade_no}。 */
    public String key() {
        return outRefundNo != null && !outRefundNo.isBlank() ? outRefundNo : outTradeNo;
    }
}
