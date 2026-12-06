package io.github.wxmc.domain.report;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.domain.money.Money;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ReportMetricsTest {

    private static DailyAggregate aggregate(long transaction, long refund, long fee, long orders, long refunds) {
        return new DailyAggregate("88", 5L, "2026-12-05",
            Money.ofCents(transaction), Money.ofCents(refund), Money.ofCents(fee), orders, refunds);
    }

    @Test
    @DisplayName("口径：实收 = 交易 − 退款；净入账 = 实收 − 手续费")
    void derivedAmounts() {
        ReportMetrics metrics = ReportMetrics.of(aggregate(100000, 20000, 600, 50, 3));
        assertThat(metrics.transactionAmount().cents()).isEqualTo(100000L);
        assertThat(metrics.refundAmount().cents()).isEqualTo(20000L);
        assertThat(metrics.netReceivedAmount().cents()).isEqualTo(80000L);
        assertThat(metrics.netSettlementAmount().cents()).isEqualTo(79400L);
        assertThat(metrics.refundRate().basisPoints()).isEqualTo(2000);
        assertThat(metrics.averageOrderAmount().cents()).isEqualTo(2000L);
    }

    @Test
    @DisplayName("零交易：退款率与客单价不除零")
    void zeroSafe() {
        ReportMetrics metrics = ReportMetrics.of(aggregate(0, 0, 0, 0, 0));
        assertThat(metrics.refundRate().basisPoints()).isZero();
        assertThat(metrics.averageOrderAmount().cents()).isZero();
        assertThat(metrics.netSettlementAmount().cents()).isZero();
    }

    @Test
    @DisplayName("客单价四舍五入到分")
    void averageRounding() {
        ReportMetrics metrics = ReportMetrics.of(aggregate(100, 0, 0, 3, 0));
        assertThat(metrics.averageOrderAmount().cents()).isEqualTo(33L);
        ReportMetrics two = ReportMetrics.of(aggregate(101, 0, 0, 2, 0));
        assertThat(two.averageOrderAmount().cents()).isEqualTo(51L);
    }

    @Test
    @DisplayName("聚合相加：同维度多日累加")
    void aggregatePlus() {
        DailyAggregate a = aggregate(100, 10, 1, 1, 1);
        DailyAggregate b = aggregate(200, 20, 2, 2, 2);
        DailyAggregate sum = a.plus(b);
        assertThat(sum.transactionAmount().cents()).isEqualTo(300L);
        assertThat(sum.orderCount()).isEqualTo(3);
        assertThat(sum.refundCount()).isEqualTo(3);
    }
}
