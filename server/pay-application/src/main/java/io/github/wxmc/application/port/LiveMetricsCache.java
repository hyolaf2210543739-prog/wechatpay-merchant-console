package io.github.wxmc.application.port;

import java.time.LocalDate;

/**
 * 当天数据的实时累加器（Redis），用于看板"今日"卡片（企划书 12.4）。
 *
 * <p>当天数据不落预聚合表，避免高频写；次日由定时任务结算成 {@code report_daily}。</p>
 */
public interface LiveMetricsCache {

    /**
     * 累加当天已收款金额与手续费。
     *
     * <p>实现必须<b>同时</b>累加商户维度键与全局维度键（{@code merchantId=0, storeId=null}），
     * 否则看板在全公司视角只能退化成"实时 SUM 业务表"——那正是要避免的雪崩源头。</p>
     */
    void addPaid(long merchantId, Long storeId, LocalDate date, long amountCents, long feeCents);

    void addRefund(long merchantId, Long storeId, LocalDate date, long amountCents);

    Snapshot snapshot(long merchantId, Long storeId, LocalDate date);

    /**
     * 当天累计值。
     */
    record Snapshot(long paidAmountCents, long feeCents, long refundAmountCents, long paidCount, long refundCount) {
        public static Snapshot empty() {
            return new Snapshot(0, 0, 0, 0, 0);
        }
    }
}
