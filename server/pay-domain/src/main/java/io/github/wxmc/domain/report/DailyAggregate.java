package io.github.wxmc.domain.report;

import io.github.wxmc.domain.money.Money;
import java.util.Objects;

/**
 * 预聚合表 {@code report_daily} 的一行输入。
 *
 * <p>看板禁止实时 {@code SELECT SUM()}（企划书 12.4）：报表查询会拖垮业务库，
 * 这是后台系统最常见的雪崩源头。日维度由定时任务预聚合，当天数据用 Redis 累加器。</p>
 */
public record DailyAggregate(
    String merchantId,
    Long storeId,
    String statDate,
    Money transactionAmount,
    Money refundAmount,
    Money feeAmount,
    long orderCount,
    long refundCount
) {

    public DailyAggregate {
        Objects.requireNonNull(merchantId, "merchantId");
        Objects.requireNonNull(statDate, "statDate");
        Objects.requireNonNull(transactionAmount, "transactionAmount");
        Objects.requireNonNull(refundAmount, "refundAmount");
        Objects.requireNonNull(feeAmount, "feeAmount");
    }

    public DailyAggregate plus(DailyAggregate other) {
        return new DailyAggregate(merchantId, storeId, statDate,
            transactionAmount.plus(other.transactionAmount),
            refundAmount.plus(other.refundAmount),
            feeAmount.plus(other.feeAmount),
            orderCount + other.orderCount,
            refundCount + other.refundCount);
    }
}
