package io.github.wxmc.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.application.AppFixture;
import io.github.wxmc.application.TestErrors;
import io.github.wxmc.application.dto.DashboardView;
import io.github.wxmc.application.port.RefundOrderRepository;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.merchant.MerchantCert;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.OrderStatus;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.reconcile.DiffCode;
import io.github.wxmc.domain.reconcile.ReconcileDiff;
import io.github.wxmc.domain.refund.RefundStatus;
import io.github.wxmc.domain.report.DailyAggregate;
import io.github.wxmc.domain.report.ReportMetrics;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 报表与看板的规则护栏（企划书 13.7 口径定义）。
 *
 * <p>口径错等于全错：<b>交易金额不扣退款、退款金额单独聚合、手续费逐笔计算</b>，
 * 三者混在一个字段里，财务永远对不上账。</p>
 */
class ReportApplicationServiceTest {

    private static final long MERCHANT_ID = 88L;
    private static final LocalDate STAT_DATE = LocalDate.of(2026, 12, 5);
    /** 业务时区 Asia/Shanghai 下的"今天"。 */
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 6);

    private AppFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new AppFixture();
        fixture.merchants.seed(AppFixture.activeMerchant(MERCHANT_ID), AppFixture.activeMerchant(99L));
    }

    /** 当日入账的订单（paid_at 落在 STAT_DATE 内，金额与已退金额可指定）。 */
    private PaymentOrder paidOnStatDate(long id, String outTradeNo, Long storeId, long paidCents,
                                        long refundedCents, OrderStatus status) {
        return PaymentOrder.builder()
            .id(id).outTradeNo(outTradeNo).merchantId(MERCHANT_ID).storeId(storeId)
            .appId("wx0000000000000088")
            .channel(io.github.wxmc.domain.channel.ChannelType.WECHAT_PAY)
            .payMethod(io.github.wxmc.domain.channel.PayMethod.JSAPI)
            .amount(Money.ofCents(paidCents)).paidAmount(Money.ofCents(paidCents))
            .refundedAmount(Money.ofCents(refundedCents)).feeRateBp(60).transactionId("4200" + id)
            .status(status)
            .paidAt(Instant.parse("2026-12-05T02:00:00Z"))
            .createdAt(Instant.parse("2026-12-05T01:50:00Z"))
            .expireAt(Instant.parse("2026-12-05T03:50:00Z"))
            .build();
    }

    @Test
    @DisplayName("预聚合口径：交易金额=当日入账金额合计（含随后退款/已全退的订单，不扣退款），退款单独聚合")
    void aggregateKeepsTransactionAndRefundSeparate() {
        // 两笔当日入账：一笔当天全额退款、一笔部分退款 —— 交易金额仍按入账金额全额计入
        fixture.seed(paidOnStatDate(1L, "WXMC_REPORT_401", 5L, 30_000L, 30_000L, OrderStatus.REFUNDED));
        fixture.seed(paidOnStatDate(2L, "WXMC_REPORT_402", 5L, 20_000L, 5_000L,
            OrderStatus.PARTIAL_REFUNDED));
        // 前一日入账的订单不属于本日口径
        fixture.seed(PaymentOrder.builder()
            .id(3L).outTradeNo("WXMC_REPORT_403").merchantId(MERCHANT_ID).storeId(5L)
            .appId("wx0000000000000088")
            .channel(io.github.wxmc.domain.channel.ChannelType.WECHAT_PAY)
            .payMethod(io.github.wxmc.domain.channel.PayMethod.JSAPI)
            .amount(Money.ofCents(9_999L)).paidAmount(Money.ofCents(9_999L)).feeRateBp(60)
            .transactionId("4200403").status(OrderStatus.PAID)
            .paidAt(Instant.parse("2026-12-04T02:00:00Z"))
            .createdAt(Instant.parse("2026-12-04T01:50:00Z")).build());
        fixture.refundOrders.overrideSuccessAggregate(List.of(
            new RefundOrderRepository.RefundAggregateRow(MERCHANT_ID, 5L, 1L, 5_000L)));

        int written = fixture.reportService.aggregateDaily(STAT_DATE);

        assertThat(written).isEqualTo(1);
        DailyAggregate aggregate = fixture.reportDaily.find(MERCHANT_ID, 5L, STAT_DATE).orElseThrow();
        assertThat(aggregate.transactionAmount()).as("交易金额不扣退款（含已全退的那笔）")
            .isEqualTo(Money.ofCents(50_000L));
        assertThat(aggregate.refundAmount()).as("退款金额独立聚合").isEqualTo(Money.ofCents(5_000L));
        assertThat(aggregate.feeAmount()).as("手续费逐笔计算后求和").isEqualTo(Money.ofCents(300L));
        assertThat(aggregate.orderCount()).isEqualTo(2L);
        assertThat(aggregate.refundCount()).isEqualTo(1L);

        ReportMetrics metrics = fixture.reportService.metricsOf(aggregate);
        assertThat(metrics.netReceivedAmount()).isEqualTo(Money.ofCents(45_000L));
        assertThat(metrics.netSettlementAmount()).isEqualTo(Money.ofCents(44_700L));
        assertThat(metrics.refundRate().toString()).isEqualTo("10.00%");
        assertThat(metrics.averageOrderAmount()).isEqualTo(Money.ofCents(25_000L));
    }

    @Test
    @DisplayName("预聚合只认已入账订单：CREATED / PAYING / PAY_FAILED / CLOSED 一律不进交易金额")
    void aggregateIgnoresNonPaidStatuses() {
        fixture.orders.insert(PaymentOrder.builder()
            .id(11L).outTradeNo("WXMC_REPORT_411").merchantId(MERCHANT_ID).appId("wx0000000000000088")
            .channel(io.github.wxmc.domain.channel.ChannelType.WECHAT_PAY)
            .payMethod(io.github.wxmc.domain.channel.PayMethod.JSAPI)
            .amount(Money.ofCents(7_000L)).feeRateBp(60).status(OrderStatus.CREATED)
            .createdAt(Instant.parse("2026-12-05T02:00:00Z")).build());
        fixture.orders.insert(PaymentOrder.builder()
            .id(12L).outTradeNo("WXMC_REPORT_412").merchantId(MERCHANT_ID).appId("wx0000000000000088")
            .channel(io.github.wxmc.domain.channel.ChannelType.WECHAT_PAY)
            .payMethod(io.github.wxmc.domain.channel.PayMethod.JSAPI)
            .amount(Money.ofCents(8_000L)).feeRateBp(60).status(OrderStatus.PAYING)
            .createdAt(Instant.parse("2026-12-05T02:00:00Z")).build());
        fixture.orders.insert(PaymentOrder.builder()
            .id(13L).outTradeNo("WXMC_REPORT_413").merchantId(MERCHANT_ID).appId("wx0000000000000088")
            .channel(io.github.wxmc.domain.channel.ChannelType.WECHAT_PAY)
            .payMethod(io.github.wxmc.domain.channel.PayMethod.JSAPI)
            .amount(Money.ofCents(9_000L)).feeRateBp(60).status(OrderStatus.PAY_FAILED)
            .createdAt(Instant.parse("2026-12-05T02:00:00Z")).build());

        assertThat(fixture.reportService.aggregateDaily(STAT_DATE)).isZero();
        assertThat(fixture.reportDaily.size()).isZero();
    }

    @Test
    @DisplayName("重跑聚合是幂等的：同一天跑两次，行数不翻倍、金额不变")
    void aggregateIsIdempotent() {
        fixture.seed(paidOnStatDate(1L, "WXMC_REPORT_421", 5L, 10_000L, 0L, OrderStatus.PAID));

        fixture.reportService.aggregateDaily(STAT_DATE);
        fixture.reportService.aggregateDaily(STAT_DATE);

        assertThat(fixture.reportDaily.size()).as("行数不翻倍").isEqualTo(1);
        DailyAggregate aggregate = fixture.reportDaily.find(MERCHANT_ID, 5L, STAT_DATE).orElseThrow();
        assertThat(aggregate.transactionAmount()).isEqualTo(Money.ofCents(10_000L));
        assertThat(aggregate.orderCount()).isEqualTo(1L);
        assertThat(fixture.reportDaily.log().count("report.deleteByDate")).isEqualTo(2);
    }

    @Test
    @DisplayName("只有退款没有交易的日子：退款率不除零，仍能出报表")
    void refundOnlyDayDoesNotDivideByZero() {
        fixture.refundOrders.overrideSuccessAggregate(List.of(
            new RefundOrderRepository.RefundAggregateRow(MERCHANT_ID, 5L, 1L, 5_000L)));

        fixture.reportService.aggregateDaily(STAT_DATE);

        DailyAggregate aggregate = fixture.reportDaily.find(MERCHANT_ID, 5L, STAT_DATE).orElseThrow();
        assertThat(aggregate.transactionAmount()).isEqualTo(Money.ZERO);
        assertThat(aggregate.refundCount()).isEqualTo(1L);
        assertThat(fixture.reportService.metricsOf(aggregate).refundRate().toString()).isEqualTo("0.00%");
    }

    @Test
    @DisplayName("看板零数据：今日卡片全 0、退款率 0.00%、趋势与排行都是空列表，绝不抛异常")
    void dashboardOnEmptyData() {
        DashboardView view = fixture.reportService.dashboard(DataScope.all());

        assertThat(view.today().transactionAmountCents()).isZero();
        assertThat(view.today().refundAmountCents()).isZero();
        assertThat(view.today().netReceivedAmountCents()).isZero();
        assertThat(view.today().refundRate()).isEqualTo("0.00%");
        assertThat(view.today().orderCount()).isZero();
        assertThat(view.trend()).isEmpty();
        assertThat(view.topMerchants()).isEmpty();
        assertThat(view.alerts().openDiffs()).isZero();
    }

    @Test
    @DisplayName("看板今日卡片：当天数字来自 Redis 累加器（含全局键），不实时 SUM 业务表")
    void dashboardTodayUsesLiveMetrics() {
        fixture.liveMetrics.addPaid(MERCHANT_ID, null, TODAY, 10_000L, 60L);
        fixture.liveMetrics.addPaid(MERCHANT_ID, null, TODAY, 5_000L, 30L);
        fixture.liveMetrics.addRefund(MERCHANT_ID, null, TODAY, 3_000L);

        DashboardView all = fixture.reportService.dashboard(DataScope.all());
        assertThat(all.today().transactionAmountCents()).isEqualTo(15_000L);
        assertThat(all.today().refundAmountCents()).isEqualTo(3_000L);
        assertThat(all.today().netReceivedAmountCents()).isEqualTo(12_000L);
        assertThat(all.today().feeAmountCents()).isEqualTo(90L);
        assertThat(all.today().orderCount()).isEqualTo(2L);

        DashboardView scoped = fixture.reportService.dashboard(DataScope.ofMerchants(Set.of(MERCHANT_ID)));
        assertThat(scoped.today().transactionAmountCents()).isEqualTo(15_000L);
    }

    @Test
    @DisplayName("看板趋势与排行：按日聚合并按交易额倒序取前 5")
    void dashboardTrendAndRanks() {
        fixture.reportDaily.upsert(new DailyAggregate(String.valueOf(MERCHANT_ID), null,
            STAT_DATE.toString(), Money.ofCents(10_000L), Money.ZERO, Money.ofCents(60L), 1L, 0L));
        fixture.reportDaily.upsert(new DailyAggregate("99", null, STAT_DATE.toString(),
            Money.ofCents(20_000L), Money.ZERO, Money.ofCents(120L), 2L, 0L));

        DashboardView view = fixture.reportService.dashboard(DataScope.all());

        assertThat(view.trend()).hasSize(1);
        DashboardView.TrendPoint point = view.trend().get(0);
        assertThat(point.date()).isEqualTo(STAT_DATE.toString());
        assertThat(point.transactionAmountCents()).isEqualTo(30_000L);
        assertThat(point.orderCount()).isEqualTo(3L);
        assertThat(view.topMerchants()).hasSize(2);
        assertThat(view.topMerchants().get(0).merchantId()).isEqualTo(99L);
        assertThat(view.topMerchants().get(0).merchantName()).isEqualTo("测试商户-99");
    }

    @Test
    @DisplayName("看板告警：待处理差异 / 卡单 / 证书到期 / 待提交退款都要能被看见（差异非零即告警）")
    void dashboardAlertsExposeOperationalRisks() {
        PaymentOrder stuck = PaymentOrder.builder()
            .id(61L).outTradeNo("WXMC_STUCK_0001").merchantId(MERCHANT_ID).appId("wx0000000000000088")
            .channel(io.github.wxmc.domain.channel.ChannelType.WECHAT_PAY)
            .payMethod(io.github.wxmc.domain.channel.PayMethod.JSAPI)
            .amount(Money.ofCents(1_000L)).feeRateBp(60).status(OrderStatus.PAYING)
            .createdAt(fixture.clock.instant().minus(Duration.ofHours(2)))
            .expireAt(fixture.clock.instant().plus(Duration.ofHours(1))).build();
        fixture.orders.insert(stuck);
        fixture.refundOrders.insert(io.github.wxmc.domain.refund.RefundOrder.builder()
            .outRefundNo("WXRFTEST_ALERT").paymentOrderId(61L).outTradeNo("WXMC_STUCK_0001")
            .amount(Money.ofCents(100L)).operatorId("u1").createdAt(fixture.clock.instant()).build());
        fixture.certs.insert(MerchantCert.builder().id(62L).merchantId(MERCHANT_ID).serialNo("SERIAL-EXP")
            .privateKeySecret(AppFixture.sealed("-----BEGIN PRIVATE KEY-----"))
            .notBefore(fixture.clock.instant().minus(Duration.ofDays(300)))
            .notAfter(fixture.clock.instant().plus(Duration.ofDays(10)))
            .createdAt(fixture.clock.instant())
            .status(MerchantCert.CertStatus.ACTIVE).build());
        long batchId = fixture.reconcile.createBatch(new io.github.wxmc.application.port.ReconcileRepository
            .ReconcileBatch(0L, MERCHANT_ID, io.github.wxmc.domain.reconcile.BillType.TRADE, STAT_DATE, "hash",
                0L, 0L, io.github.wxmc.application.port.ReconcileRepository.ReconcileBatch.STATUS_SUCCESS, null,
                fixture.clock.instant(), fixture.clock.instant()));
        fixture.reconcile.saveDiffs(batchId, List.of(ReconcileDiff.of(DiffCode.D03, "WXMC_GAP_9", "42000G9",
            Money.ofCents(1L), Money.ofCents(2L), "金额不一致")));

        DashboardView.Alerts alerts = fixture.reportService.dashboard(DataScope.all()).alerts();

        assertThat(alerts.openDiffs()).isEqualTo(1);
        assertThat(alerts.stuckOrders()).isEqualTo(1);
        assertThat(alerts.certsExpiring()).isEqualTo(1);
        assertThat(alerts.pendingRefunds()).isEqualTo(1);

        DashboardView.Alerts scoped = fixture.reportService.dashboard(
            DataScope.ofMerchants(Set.of(MERCHANT_ID))).alerts();
        assertThat(scoped.stuckOrders()).as("非全量范围不扫全表卡单").isZero();
    }

    @Test
    @DisplayName("没有可见商户的账号看板直接 20002/70002 拒绝，而不是给出全公司数据")
    void dashboardWithoutMerchantScopeIsRejected() {
        TestErrors.assertCode(ErrorCodes.DATA_SCOPE_DENIED,
            () -> fixture.reportService.dashboard(DataScope.none()));
    }

    @Test
    @DisplayName("日报区间查询：起止颠倒或超过 366 天一律 60001")
    void dailyRangeRejectsInvalidRanges() {
        TestErrors.assertCode(ErrorCodes.REPORT_RANGE_INVALID,
            () -> fixture.reportService.dailyRange(STAT_DATE, STAT_DATE.minusDays(1), null, null, DataScope.all()));
        TestErrors.assertCode(ErrorCodes.REPORT_RANGE_INVALID, () -> fixture.reportService.dailyRange(
            STAT_DATE, STAT_DATE.plusDays(367), null, null, DataScope.all()));
        TestErrors.assertCode(ErrorCodes.REPORT_RANGE_INVALID,
            () -> fixture.reportService.dailyRange(null, STAT_DATE, null, null, DataScope.all()));
        TestErrors.assertCode(ErrorCodes.DATA_SCOPE_DENIED, () -> fixture.reportService.dailyRange(STAT_DATE,
            STAT_DATE, 999L, null, DataScope.ofMerchants(Set.of(MERCHANT_ID))));

        fixture.reportDaily.upsert(new DailyAggregate(String.valueOf(MERCHANT_ID), null,
            STAT_DATE.toString(), Money.ofCents(1_000L), Money.ZERO, Money.ZERO, 1L, 0L));
        assertThat(fixture.reportService.dailyRange(STAT_DATE, STAT_DATE, MERCHANT_ID, null,
            DataScope.ofMerchants(Set.of(MERCHANT_ID)))).hasSize(1);
        assertThat(fixture.reportService.dailyRange(STAT_DATE.minusDays(5), STAT_DATE, MERCHANT_ID, 5L,
            DataScope.ofMerchants(Set.of(MERCHANT_ID)))).isEmpty();
    }
}
