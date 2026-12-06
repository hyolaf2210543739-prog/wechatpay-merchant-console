package io.github.wxmc.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.application.AppFixture;
import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.audit.AuditHasher;
import io.github.wxmc.domain.channel.ChannelOrderQuery;
import io.github.wxmc.domain.channel.TradeState;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.OrderStatus;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.refund.RefundStatus;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 后台任务的规则护栏（企划书 13.4 第三道闸 / 14.4 降级预案）。
 *
 * <p>所有任务都必须：可重入、有界、失败可见。这里重点守两条：
 * 补偿任务不能把"已付的订单"当卡单去关掉；审计链断开必须被发现（P0）。</p>
 */
class MaintenanceApplicationServiceTest {

    private static final long MERCHANT_ID = 88L;

    private AppFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new AppFixture();
        fixture.merchants.seed(AppFixture.activeMerchant(MERCHANT_ID));
    }

    @Test
    @DisplayName("消费回调队列：处理成功即 ack；无法解析的消息不 ack 也不中断整批")
    void consumeNotifyQueueProcessesAndAcks() {
        PaymentOrder order = fixture.seed(AppFixture.payingOrder(1L, "WXMC0000000099", MERCHANT_ID, 10_000L));
        long logId = fixture.seedNotifyTask(new io.github.wxmc.application.support.NotifyTask(MERCHANT_ID, 0L,
            "TRANSACTION.SUCCESS", "res-1", "WXMC0000000099", "4200001", null, "SUCCESS", 10_000L, 10_000L, 0L,
            "oOpenId", AppFixture.DEFAULT_NOW.toString(), null), "dedup-q1");
        fixture.queue.publish(CallbackApplicationService.TOPIC_NOTIFY, String.valueOf(logId));
        fixture.queue.publish(CallbackApplicationService.TOPIC_NOTIFY, "not-a-number");

        int processed = fixture.maintenanceService.consumeNotifyQueue(200);

        assertThat(processed).isEqualTo(1);
        assertThat(fixture.notifyLogs.findById(logId).orElseThrow().processResult()).isEqualTo("SUCCESS");
        assertThat(fixture.orders.stored(order.outTradeNo()).orElseThrow().status()).isEqualTo(OrderStatus.PAID);
        assertThat(fixture.queue.inFlightCount(CallbackApplicationService.TOPIC_NOTIFY))
            .as("处理成功的已 ack，解析失败的那条留在可见性超时里等重投（不能被误 ack 丢掉）").isEqualTo(1);
    }

    @Test
    @DisplayName("主动查单补偿：PAYING 超 60 秒的订单查到已支付就入账（回调丢失兜底）")
    void queryStuckOrdersBooksPaidOrder() {
        PaymentOrder order = fixture.seed(AppFixture.payingOrder(1L, "WXMC0000000101", MERCHANT_ID, 10_000L));
        // 3 分钟是退避时间表上的一个取点（60s / 3m / 7m / 15m / 30m）
        fixture.clock.advance(Duration.ofMinutes(3));
        fixture.channel.queryResult = new ChannelOrderQuery("WXMC0000000101", "4200002",
            Money.ofCents(10_000L), Money.ofCents(10_000L), TradeState.SUCCESS, fixture.clock.instant(), "{}");

        int handled = fixture.maintenanceService.queryStuckOrders(100);

        assertThat(handled).isEqualTo(1);
        PaymentOrder stored = fixture.orders.stored(order.outTradeNo()).orElseThrow();
        assertThat(stored.status()).isEqualTo(OrderStatus.PAID);
        assertThat(stored.transactionId()).isEqualTo("4200002");
    }

    @Test
    @DisplayName("未到退避取点不查单：刚 PAYING 两分钟的订单不打渠道（省配额、避免高峰打满）")
    void queryStuckOrdersSkipsOutsideBackoffPoints() {
        PaymentOrder order = fixture.seed(AppFixture.payingOrder(1L, "WXMC0000000103", MERCHANT_ID, 10_000L));
        fixture.clock.advance(Duration.ofMinutes(2));

        int handled = fixture.maintenanceService.queryStuckOrders(100);

        assertThat(handled).isZero();
        assertThat(fixture.channel.queryCalls).as("2 分钟不是 60s/3m/7m/15m/30m 任一取点").isZero();
        assertThat(fixture.orders.stored(order.outTradeNo()).orElseThrow().status())
            .isEqualTo(OrderStatus.PAYING);
    }

    @Test
    @DisplayName("主动查单遇到渠道抖动：不中断整批，订单保持 PAYING 等下一轮")
    void queryStuckOrdersSurvivesChannelError() {
        PaymentOrder order = fixture.seed(AppFixture.payingOrder(1L, "WXMC0000000102", MERCHANT_ID, 10_000L));
        fixture.clock.advance(Duration.ofMinutes(3));
        fixture.channel.queryError = io.github.wxmc.application.fake.FakeChannel.retryableError();

        assertThat(fixture.maintenanceService.queryStuckOrders(100)).isZero();
        assertThat(fixture.orders.stored(order.outTradeNo()).orElseThrow().status())
            .isEqualTo(OrderStatus.PAYING);
    }

    @Test
    @DisplayName("超时关单：只关真正过期且未付款的订单；已收款订单即使过期也不能被关掉")
    void closeExpiredOrdersSkipsPaidOrders() {
        PaymentOrder expired = PaymentOrder.builder()
            .id(11L).outTradeNo("WXMC0000000111").merchantId(MERCHANT_ID).appId("wx0000000000000088")
            .channel(io.github.wxmc.domain.channel.ChannelType.WECHAT_PAY)
            .payMethod(io.github.wxmc.domain.channel.PayMethod.JSAPI)
            .amount(Money.ofCents(1_000L)).feeRateBp(60).status(OrderStatus.CREATED)
            .createdAt(Instant.parse("2026-12-06T00:00:00Z"))
            .expireAt(Instant.parse("2026-12-06T01:00:00Z")).build();
        fixture.orders.insert(expired);
        PaymentOrder paidButExpired = PaymentOrder.builder()
            .id(12L).outTradeNo("WXMC0000000112").merchantId(MERCHANT_ID).appId("wx0000000000000088")
            .channel(io.github.wxmc.domain.channel.ChannelType.WECHAT_PAY)
            .payMethod(io.github.wxmc.domain.channel.PayMethod.JSAPI)
            .amount(Money.ofCents(1_000L)).paidAmount(Money.ofCents(1_000L)).feeRateBp(60)
            .transactionId("4200012").status(OrderStatus.PAID).paidAt(Instant.parse("2026-12-06T00:30:00Z"))
            .createdAt(Instant.parse("2026-12-06T00:00:00Z"))
            .expireAt(Instant.parse("2026-12-06T01:00:00Z")).build();
        fixture.orders.insert(paidButExpired);

        int closed = fixture.maintenanceService.closeExpiredOrders(100);

        assertThat(closed).isEqualTo(1);
        assertThat(fixture.orders.stored("WXMC0000000111").orElseThrow().status())
            .isEqualTo(OrderStatus.CLOSED);
        assertThat(fixture.orders.stored("WXMC0000000112").orElseThrow().status())
            .as("已收款的单只能退款，不能被关掉").isEqualTo(OrderStatus.PAID);
    }

    @Test
    @DisplayName("退款补偿 / 证书退役 / 回调补投：都按 limit 有界执行")
    void delegateTasksAreBounded() {
        PaymentOrder order = fixture.seed(AppFixture.refundingOrder(21L, "WXMC0000000121", MERCHANT_ID, 10_000L, 0L));
        fixture.seedRefund(order.id(), "WXMC0000000121", "WXRFTEST7001", 2_000L, RefundStatus.CREATED, "u1", false);

        assertThat(fixture.maintenanceService.retryRefunds(10)).isEqualTo(1);
        assertThat(fixture.refundOrders.findByOutRefundNo("WXRFTEST7001").orElseThrow().status())
            .isEqualTo(RefundStatus.SUCCESS);
        assertThat(fixture.maintenanceService.retireCertificates(10)).isZero();

        fixture.seedActiveCert(MERCHANT_ID);
        long logId = fixture.seedNotifyTask(new io.github.wxmc.application.support.NotifyTask(MERCHANT_ID, 0L,
            "TRANSACTION.SUCCESS", "res-x", "WXMC_NOT_EXIST", "4200009", null, "SUCCESS", 1L, 1L, 0L, null,
            AppFixture.DEFAULT_NOW.toString(), null), "dedup-q2");
        fixture.clock.advance(Duration.ofMinutes(10));
        assertThat(fixture.maintenanceService.requeuePendingNotifications(10)).isEqualTo(1);
        assertThat(fixture.queue.payloads(CallbackApplicationService.TOPIC_NOTIFY))
            .contains(String.valueOf(logId));
    }

    @Test
    @DisplayName("对账与报表任务：委托给对应对账/报表服务，结果原样返回")
    void reconcileAndReportTasksDelegate() {
        fixture.channel.billFile = new io.github.wxmc.domain.channel.ChannelBillFile(
            io.github.wxmc.domain.reconcile.BillType.TRADE, "bill.csv", "csv".getBytes(java.nio.charset.StandardCharsets.UTF_8),
            "text/csv", new io.github.wxmc.domain.reconcile.BillSummary(0L, Money.ZERO, 0L, Money.ZERO, Money.ZERO),
            java.util.List.of());
        LocalDate billDate = LocalDate.of(2026, 12, 5);

        var result = fixture.maintenanceService.reconcileDaily(billDate);
        assertThat(result.batchesSucceeded()).isEqualTo(3);

        assertThat(fixture.maintenanceService.aggregateReports(billDate)).isZero();
    }

    @Test
    @DisplayName("审计链校验：正常通过；被篡改必须返回 invalid（断链是 P0）")
    void auditChainVerificationDetectsTampering() {
        fixture.merchantService.create(new io.github.wxmc.application.dto.CreateMerchantCommand("MCH000901",
            "商户A", null, null, "wx1234567890abcdef", null, 60, "张三"), AuditContext.system("t1"));
        fixture.merchantService.create(new io.github.wxmc.application.dto.CreateMerchantCommand("MCH000902",
            "商户B", null, null, "wx1234567890abcdef", null, 60, "李四"), AuditContext.system("t2"));
        LocalDate day = fixture.clock.instant().atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate();

        AuditHasher.ChainVerification valid = fixture.maintenanceService.verifyAuditChain(day);
        assertThat(valid.valid()).isTrue();

        fixture.auditRecords.tamperLatestAfterJson("{\"hacked\":true}");
        AuditHasher.ChainVerification broken = fixture.maintenanceService.verifyAuditChain(day);

        assertThat(broken.valid()).isFalse();
        assertThat(broken.reason()).isNotBlank();
        assertThat(AuditAction.AUDIT_CHAIN_CHECK).isNotNull();
    }

    @Test
    @DisplayName("一键 tick：分钟级任务串起来跑，各计数分别返回")
    void tickRunsMinuteLevelJobs() {
        PaymentOrder order = fixture.seed(AppFixture.payingOrder(31L, "WXMC0000000131", MERCHANT_ID, 10_000L));
        PaymentOrder stuck = fixture.seed(AppFixture.payingOrder(32L, "WXMC0000000132", MERCHANT_ID, 10_000L));
        fixture.clock.advance(Duration.ofMinutes(3));
        fixture.channel.queryResult = new ChannelOrderQuery("WXMC0000000132", "4200032",
            Money.ofCents(10_000L), Money.ofCents(10_000L), TradeState.SUCCESS, fixture.clock.instant(), "{}");
        long logId = fixture.seedNotifyTask(new io.github.wxmc.application.support.NotifyTask(MERCHANT_ID, 0L,
            "TRANSACTION.SUCCESS", "res-t", "WXMC0000000131", "4200031", null, "SUCCESS", 10_000L, 10_000L, 0L,
            "oOpenId", AppFixture.DEFAULT_NOW.toString(), null), "dedup-tick");
        fixture.queue.publish(CallbackApplicationService.TOPIC_NOTIFY, String.valueOf(logId));

        MaintenanceApplicationService.MaintenanceTick tick = fixture.maintenanceService.tick();

        assertThat(tick.queueConsumed()).isEqualTo(1);
        assertThat(tick.ordersQueried()).isEqualTo(1);
        assertThat(fixture.orders.stored(order.outTradeNo()).orElseThrow().status())
            .as("回调把它付掉了").isEqualTo(OrderStatus.PAID);
        assertThat(fixture.orders.stored(stuck.outTradeNo()).orElseThrow().status())
            .as("查单补偿把它付掉了").isEqualTo(OrderStatus.PAID);
    }
}
