package io.github.wxmc.application.dto;

import java.util.List;

/**
 * 仪表盘视图：今日指标 + 趋势 + 商户排行 + 待办告警。
 *
 * <p>金额单位一律"分"。今日数据来自 Redis 累加器，历史数据来自预聚合表，
 * 都不触碰业务表的实时聚合（企划书 12.4）。</p>
 */
public record DashboardView(
    Today today,
    List<TrendPoint> trend,
    List<MerchantRank> topMerchants,
    Alerts alerts
) {

    /** 今日指标。 */
    public record Today(
        long transactionAmountCents,
        long refundAmountCents,
        long netReceivedAmountCents,
        long feeAmountCents,
        String refundRate,
        long orderCount,
        long refundCount
    ) {
    }

    /** 趋势点（按日）。 */
    public record TrendPoint(String date, long transactionAmountCents, long refundAmountCents, long orderCount) {
    }

    /** 商户排行。 */
    public record MerchantRank(long merchantId, String merchantName, long transactionAmountCents, long orderCount) {
    }

    /** 待办告警：非零即应被值班看到（企划书 13.8 第 8 条）。 */
    public record Alerts(long openDiffs, long stuckOrders, long certsExpiring, long pendingRefunds) {
    }
}
