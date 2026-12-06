package io.github.wxmc.application.service;

import io.github.wxmc.application.dto.DashboardView;
import io.github.wxmc.application.port.LiveMetricsCache;
import io.github.wxmc.application.port.MerchantCertRepository;
import io.github.wxmc.application.port.MerchantRepository;
import io.github.wxmc.application.port.PaymentOrderRepository;
import io.github.wxmc.application.port.ReconcileRepository;
import io.github.wxmc.application.port.RefundOrderRepository;
import io.github.wxmc.application.port.ReportDailyRepository;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.report.DailyAggregate;
import io.github.wxmc.domain.report.ReportMetrics;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 报表与看板用例（P0 模块五）。
 *
 * <p>两条铁律：</p>
 * <ol>
 *   <li><b>口径唯一实现</b>：所有派生指标都从 {@link ReportMetrics} 取，
 *       页面、导出、API 不允许各算一遍（企划书 13.7）；</li>
 *   <li><b>不实时聚合业务表</b>：历史查 {@code report_daily}，今天查 Redis 累加器。</li>
 * </ol>
 */
public class ReportApplicationService {

    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final int TREND_DAYS = 14;
    private static final int TOP_MERCHANTS = 5;
    private static final int SCAN_LIMIT = 1000;

    private final PaymentOrderRepository orders;
    private final RefundOrderRepository refunds;
    private final ReportDailyRepository reports;
    private final LiveMetricsCache liveMetrics;
    private final MerchantRepository merchants;
    private final MerchantCertRepository certs;
    private final ReconcileRepository reconcile;
    private final TransactionTemplate tx;
    private final Clock clock;

    public ReportApplicationService(PaymentOrderRepository orders, RefundOrderRepository refunds,
                                     ReportDailyRepository reports, LiveMetricsCache liveMetrics,
                                     MerchantRepository merchants, MerchantCertRepository certs,
                                     ReconcileRepository reconcile, TransactionTemplate tx, Clock clock) {
        this.orders = orders;
        this.refunds = refunds;
        this.reports = reports;
        this.liveMetrics = liveMetrics;
        this.merchants = merchants;
        this.certs = certs;
        this.reconcile = reconcile;
        this.tx = tx;
        this.clock = clock;
    }

    /**
     * 日终预聚合（定时任务，T+1 结算前一天）。
     *
     * @return 写入的维度行数
     */
    public int aggregateDaily(LocalDate statDate) {
        Instant dayStart = statDate.atStartOfDay(BUSINESS_ZONE).toInstant();
        Instant dayEnd = dayStart.plus(Duration.ofDays(1));
        List<Merchant> all = merchants.findAllActive();
        List<Long> merchantIds = all.stream().map(Merchant::id).toList();
        Map<Long, String> nameIndex = new HashMap<>();
        all.forEach(merchant -> nameIndex.put(merchant.id(), merchant.merchantNo()));

        // 口径（企划书 13.7）：交易金额 = 周期内「进入 PAID」的订单金额合计，不扣退款。
        // 因此必须按 paid_at 取数、且包含之后又退款/已全退的订单——
        // 若按「当前状态 == PAID」过滤，当日支付当日全额退款的订单会被漏计，
        // 结果是退款率 > 100%、实收为负，财务会立刻判定报表不可信。
        Map<String, DailyAggregate> aggregates = new LinkedHashMap<>();
        for (Merchant merchant : all) {
            java.util.Iterator<PaymentOrder> paidOrders =
                orders.streamPaidOrdersOfDay(merchant.id(), dayStart, dayEnd);
            while (paidOrders.hasNext()) {
                PaymentOrder order = paidOrders.next();
                accumulate(aggregates, order.merchantId(), order.storeId(), statDate,
                    order.paidAmount(), order.feeAmount(), 1L);
            }
        }
        List<RefundOrderRepository.RefundAggregateRow> refundRows =
            refunds.aggregateSuccessByMerchant(dayStart, dayEnd, merchantIds);
        for (RefundOrderRepository.RefundAggregateRow row : refundRows) {
            accumulateRefund(aggregates, row.merchantId(), row.storeId(), statDate,
                Money.ofCents(row.amountSum()), row.refundCount());
        }
        tx.executeWithoutResult(status -> {
            reports.deleteByDate(statDate);
            aggregates.values().forEach(reports::upsert);
        });
        return aggregates.size();
    }

    private void accumulate(Map<String, DailyAggregate> aggregates, long merchantId, Long storeId,
                            LocalDate date, Money amount, Money fee, long count) {
        String key = merchantId + ":" + storeId;
        DailyAggregate existing = aggregates.get(key);
        DailyAggregate updated = existing == null
            ? new DailyAggregate(String.valueOf(merchantId), storeId, date.toString(), amount, Money.ZERO, fee,
                count, 0)
            : new DailyAggregate(existing.merchantId(), storeId, date.toString(),
                existing.transactionAmount().plus(amount), existing.refundAmount(),
                existing.feeAmount().plus(fee), existing.orderCount() + count, existing.refundCount());
        aggregates.put(key, updated);
    }

    private void accumulateRefund(Map<String, DailyAggregate> aggregates, long merchantId, Long storeId,
                                  LocalDate date, Money amount, long count) {
        String key = merchantId + ":" + storeId;
        DailyAggregate existing = aggregates.get(key);
        DailyAggregate updated = existing == null
            ? new DailyAggregate(String.valueOf(merchantId), storeId, date.toString(), Money.ZERO, amount, Money.ZERO,
                0, count)
            : new DailyAggregate(existing.merchantId(), storeId, date.toString(), existing.transactionAmount(),
                existing.refundAmount().plus(amount), existing.feeAmount(), existing.orderCount(),
                existing.refundCount() + count);
        aggregates.put(key, updated);
    }

    /**
     * 仪表盘。
     */
    public DashboardView dashboard(DataScope scope) {
        LocalDate today = clock.instant().atZone(BUSINESS_ZONE).toLocalDate();
        long merchantKey = scope.type() == io.github.wxmc.domain.rbac.DataScopeType.ALL
            ? 0L : firstMerchantId(scope);
        LiveMetricsCache.Snapshot snapshot = liveMetrics.snapshot(merchantKey, null, today);
        ReportMetrics todayMetrics = new ReportMetrics(Money.ofCents(snapshot.paidAmountCents()),
            Money.ofCents(snapshot.refundAmountCents()), Money.ofCents(snapshot.feeCents()),
            snapshot.paidCount(), snapshot.refundCount());

        Map<Long, Merchant> merchantIndex = new HashMap<>();
        merchants.findAllActive().forEach(merchant -> merchantIndex.put(merchant.id(), merchant));

        List<DailyAggregate> range = reports.findRange(scope.type() == io.github.wxmc.domain.rbac.DataScopeType.ALL,
            List.copyOf(scope.merchantIds()), null, today.minusDays(TREND_DAYS), today.minusDays(1));
        List<DashboardView.TrendPoint> trend = buildTrend(range);
        List<DashboardView.MerchantRank> ranks = buildRanks(range, merchantIndex);
        DashboardView.Alerts alerts = buildAlerts(scope);

        DashboardView.Today todayView = new DashboardView.Today(todayMetrics.transactionAmount().cents(),
            todayMetrics.refundAmount().cents(), todayMetrics.netReceivedAmount().cents(),
            todayMetrics.feeAmount().cents(), todayMetrics.refundRate().toString(),
            todayMetrics.orderCount(), todayMetrics.refundCount());
        return new DashboardView(todayView, trend, ranks, alerts);
    }

    private long firstMerchantId(DataScope scope) {
        Optional<Long> first = scope.merchantIds().stream().findFirst();
        if (first.isEmpty() && scope.type() == io.github.wxmc.domain.rbac.DataScopeType.ALL) {
            return 0L;
        }
        return first.orElseThrow(() -> new DomainException(ErrorCodes.DATA_SCOPE_DENIED, "当前账号没有可见商户"));
    }

    private List<DashboardView.TrendPoint> buildTrend(List<DailyAggregate> range) {
        Map<String, long[]> byDate = new LinkedHashMap<>();
        for (DailyAggregate aggregate : range) {
            long[] slot = byDate.computeIfAbsent(aggregate.statDate(), k -> new long[3]);
            slot[0] += aggregate.transactionAmount().cents();
            slot[1] += aggregate.refundAmount().cents();
            slot[2] += aggregate.orderCount();
        }
        List<DashboardView.TrendPoint> trend = new ArrayList<>(byDate.size());
        byDate.forEach((date, slot) ->
            trend.add(new DashboardView.TrendPoint(date, slot[0], slot[1], slot[2])));
        return trend;
    }

    private List<DashboardView.MerchantRank> buildRanks(List<DailyAggregate> range,
                                                        Map<Long, Merchant> merchantIndex) {
        Map<Long, long[]> byMerchant = new HashMap<>();
        for (DailyAggregate aggregate : range) {
            long merchantId = Long.parseLong(aggregate.merchantId());
            long[] slot = byMerchant.computeIfAbsent(merchantId, k -> new long[2]);
            slot[0] += aggregate.transactionAmount().cents();
            slot[1] += aggregate.orderCount();
        }
        return byMerchant.entrySet().stream()
            .sorted((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]))
            .limit(TOP_MERCHANTS)
            .map(entry -> {
                Merchant merchant = merchantIndex.get(entry.getKey());
                return new DashboardView.MerchantRank(entry.getKey(),
                    merchant == null ? String.valueOf(entry.getKey()) : merchant.name(),
                    entry.getValue()[0], entry.getValue()[1]);
            })
            .toList();
    }

    private DashboardView.Alerts buildAlerts(DataScope scope) {
        Instant now = clock.instant();
        long stuck = scope.type() == io.github.wxmc.domain.rbac.DataScopeType.ALL
            ? orders.findStuckPaying(now.minus(Duration.ofMinutes(30)), SCAN_LIMIT).size()
            : 0L;
        long expiring = certs.findExpiringBefore(now.plus(Duration.ofDays(30))).size();
        long pendingRefunds = refunds.findPendingSubmit(SCAN_LIMIT).size();
        return new DashboardView.Alerts(reconcile.countOpenDiffs(), stuck, expiring, pendingRefunds);
    }

    /**
     * 日维度报表（含下钻到明细的入口由订单列表提供）。
     */
    public List<DailyAggregate> dailyRange(LocalDate from, LocalDate to, Long merchantId, Long storeId,
                                           DataScope scope) {
        if (from == null || to == null || from.isAfter(to)) {
            throw new DomainException(ErrorCodes.REPORT_RANGE_INVALID, "报表时间范围不合法");
        }
        if (from.plusDays(366).isBefore(to)) {
            throw new DomainException(ErrorCodes.REPORT_RANGE_INVALID, "单次查询不得超过 366 天");
        }
        if (merchantId != null) {
            scope.requireMerchantAccess(merchantId);
        }
        boolean all = scope.type() == io.github.wxmc.domain.rbac.DataScopeType.ALL;
        return reports.findRange(all, List.copyOf(scope.merchantIds()), storeId, from, to);
    }

    /** 报表指标的对外视图（含派生字段），保证导出与页面同口径。 */
    public ReportMetrics metricsOf(DailyAggregate aggregate) {
        return ReportMetrics.of(aggregate);
    }
}
