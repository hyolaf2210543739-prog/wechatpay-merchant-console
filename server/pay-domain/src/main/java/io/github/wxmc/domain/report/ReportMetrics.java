package io.github.wxmc.domain.report;

import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.money.Percent;
import java.util.Objects;

/**
 * 报表口径的唯一实现（企划书 13.7）。
 *
 * <p>口径不统一，财务永远对不上账。因此这里刻意只有一套公式，任何页面、
 * 任何导出都从 {@link #of(DailyAggregate)} 取数，禁止在 Spring 服务里再算一遍。</p>
 *
 * <pre>
 *   交易金额 = 周期内进入 PAID 的订单金额合计（不扣退款）
 *   退款金额 = 周期内退款成功的金额合计
 *   实收金额 = 交易金额 − 退款金额
 *   手续费   = 逐笔计算后求和（不是总额 × 费率）
 *   净入账   = 实收金额 − 手续费
 *   退款率   = 退款金额 ÷ 交易金额
 * </pre>
 */
public record ReportMetrics(
    Money transactionAmount,
    Money refundAmount,
    Money feeAmount,
    long orderCount,
    long refundCount
) {

    public ReportMetrics {
        Objects.requireNonNull(transactionAmount, "transactionAmount");
        Objects.requireNonNull(refundAmount, "refundAmount");
        Objects.requireNonNull(feeAmount, "feeAmount");
        if (orderCount < 0 || refundCount < 0) {
            throw new IllegalArgumentException("笔数不能为负");
        }
    }

    public static ReportMetrics of(DailyAggregate aggregate) {
        Objects.requireNonNull(aggregate, "aggregate");
        return new ReportMetrics(aggregate.transactionAmount(), aggregate.refundAmount(),
            aggregate.feeAmount(), aggregate.orderCount(), aggregate.refundCount());
    }

    /** 实收金额 = 交易 − 退款。 */
    public Money netReceivedAmount() {
        return transactionAmount.minus(refundAmount);
    }

    /** 净入账 = 实收 − 手续费。 */
    public Money netSettlementAmount() {
        return netReceivedAmount().minus(feeAmount);
    }

    public Percent refundRate() {
        return Percent.ratio(refundAmount, transactionAmount);
    }

    /** 客单价（整数分，四舍五入）。零笔数时返回 0。 */
    public Money averageOrderAmount() {
        if (orderCount == 0) {
            return Money.ZERO;
        }
        long cents = Math.floorDiv(transactionAmount.cents() + orderCount / 2, orderCount);
        return Money.ofCents(cents);
    }
}
