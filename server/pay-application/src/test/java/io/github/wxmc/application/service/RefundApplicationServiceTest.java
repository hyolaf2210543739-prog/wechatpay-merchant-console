package io.github.wxmc.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.application.AppFixture;
import io.github.wxmc.application.TestErrors;
import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.dto.RefundRequestCommand;
import io.github.wxmc.application.dto.RefundSearchQuery;
import io.github.wxmc.application.dto.RefundView;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.audit.AuditRecord;
import io.github.wxmc.domain.channel.ChannelRefundResult;
import io.github.wxmc.domain.channel.RefundState;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.OrderSource;
import io.github.wxmc.domain.order.OrderStatus;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.refund.RefundOrder;
import io.github.wxmc.domain.refund.RefundStatus;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 退款用例的规则护栏 —— 全系统最容易产生资损的写路径（企划书 11.10 / 13.3）。
 */
class RefundApplicationServiceTest {

    private static final long MERCHANT_ID = 88L;
    private static final String OUT_TRADE_NO = "WXMC0000000099";
    private static final AuditContext OPERATOR = new AuditContext("trace-refund",
        AuditRecord.ActorType.USER, "u1", "10.0.0.1", "JUnit");
    private static final AuditContext APPROVER = new AuditContext("trace-approve",
        AuditRecord.ActorType.USER, "u2", "10.0.0.2", "JUnit");

    private AppFixture fixture;
    private PaymentOrder order;

    @BeforeEach
    void setUp() {
        fixture = new AppFixture();
        fixture.merchants.seed(AppFixture.activeMerchant(MERCHANT_ID));
        order = fixture.seedPaidOrder(OUT_TRADE_NO, MERCHANT_ID, 600_000L);
    }

    private RefundView request(long amountCents) {
        return fixture.refundService.request(new RefundRequestCommand(OUT_TRADE_NO, amountCents, "用户申请退款"),
            DataScope.all(), OPERATOR);
    }

    @Test
    @DisplayName("在途扣减：已有 PROCESSING 退款时，第二笔超过（已付−已退−在途）必须被拒（40002）")
    void inFlightRefundsAreDeductedFromAvailableBalance() {
        fixture.seedRefund(order.id(), OUT_TRADE_NO, "WXRFTEST0001", 360_000L, RefundStatus.PROCESSING, "u9", false);

        TestErrors.assertCode(ErrorCodes.REFUND_AMOUNT_EXCEEDED, () -> request(300_000L));
        assertThat(fixture.refundOrders.size()).as("被拒的退款不得落单").isEqualTo(1);
        assertThat(fixture.orders.stored(OUT_TRADE_NO).orElseThrow().status())
            .as("被拒的退款不得占用订单状态").isEqualTo(OrderStatus.PAID);

        // 恰好等于可退余额（600000 − 360000 = 240000）是允许的
        RefundView accepted = request(240_000L);
        assertThat(accepted.amountCents()).isEqualTo(240_000L);
        assertThat(fixture.refundOrders.size()).isEqualTo(2);
    }

    @Test
    @DisplayName("风控 24h 内第 4 笔：拦截并写 DENIED 审计（同一订单退款 > 3 次）")
    void fourthRefundIn24HoursIsBlocked() {
        for (int i = 1; i <= 3; i++) {
            fixture.seedRefund(order.id(), OUT_TRADE_NO, "WXRFTESTF00" + i, 100L, RefundStatus.SUCCESS, "u9", false);
        }
        fixture.clock.advance(Duration.ofMinutes(1));

        TestErrors.assertCode(ErrorCodes.REFUND_NEEDS_APPROVAL, () -> request(100L));
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.REFUND_CREATE
                && record.result() == io.github.wxmc.domain.audit.AuditResult.DENIED);
        assertThat(fixture.channel.refundCalls).isZero();
    }

    @Test
    @DisplayName("风控 操作人 1h 累计 > 5 万：拦截（不管单笔多小）")
    void operatorHourlyLimitIsBlocked() {
        // 操作人限额是跨订单的：两笔成功退款发生在别的单上，也照样计入 1 小时累计
        fixture.seedRefund(999L, "WXMC_OTHER_0001", "WXRFTEST1000", 2_499_500L, RefundStatus.SUCCESS, "u1", false);
        fixture.seedRefund(999L, "WXMC_OTHER_0001", "WXRFTEST1001", 2_499_500L, RefundStatus.SUCCESS, "u1", false);
        fixture.clock.advance(Duration.ofMinutes(1));

        TestErrors.assertCode(ErrorCodes.REFUND_NEEDS_APPROVAL, () -> request(2_000L));
        assertThat(fixture.refundOrders.size()).isEqualTo(2);
        assertThat(fixture.channel.refundCalls).isZero();
    }

    @Test
    @DisplayName("风控 单笔 ≥5000 元：转双人复核，只落单、绝不调渠道")
    void largeRefundRequiresApprovalAndSkipsChannel() {
        RefundView view = request(500_000L);

        assertThat(view.requiresApproval()).isTrue();
        assertThat(view.status()).isEqualTo(RefundStatus.CREATED.name());
        assertThat(view.approvedBy()).isNull();
        assertThat(fixture.channel.refundCalls).as("需复核的退款不得提前发到渠道").isZero();
        assertThat(fixture.orders.stored(OUT_TRADE_NO).orElseThrow().status())
            .as("发起退款即占用可退余额（REFUNDING）").isEqualTo(OrderStatus.REFUNDING);
    }

    @Test
    @DisplayName("风控 边界：4999.99 元不需要复核，直接提交渠道（工作时间内）")
    void belowThresholdRefundGoesStraightToChannel() {
        RefundView view = request(499_999L);

        assertThat(view.requiresApproval()).isFalse();
        assertThat(fixture.channel.refundCalls).isEqualTo(1);
        assertThat(view.status()).isEqualTo(RefundStatus.SUCCESS.name());
    }

    @Test
    @DisplayName("风控 非工作时间（22:00–08:00）大额退款强制复核")
    void afterHoursRefundRequiresApproval() {
        fixture.clock.set(java.time.Instant.parse("2026-12-06T14:30:00Z")); // 22:30 Asia/Shanghai

        RefundView view = request(150_000L);

        assertThat(view.requiresApproval()).isTrue();
        assertThat(fixture.channel.refundCalls).isZero();
    }

    @Test
    @DisplayName("复核：复核人 == 发起人被拒（10003），退款单仍在等待复核")
    void approverMustDifferFromInitiator() {
        RefundView pending = request(500_000L);

        TestErrors.assertCode(ErrorCodes.FORBIDDEN,
            () -> fixture.refundService.approve(pending.outRefundNo(), "自己批自己", DataScope.all(), OPERATOR));
        assertThat(fixture.channel.refundCalls).isZero();
        RefundOrder stored = fixture.refundOrders.findByOutRefundNo(pending.outRefundNo()).orElseThrow();
        assertThat(stored.approvedBy()).isNull();
        assertThat(stored.awaitingApproval()).isTrue();
    }

    @Test
    @DisplayName("复核通过后提交渠道，退款成功驱动订单到 REFUNDED（全额）")
    void approvalSubmitsToChannelAndRefundsOrder() {
        RefundView pending = request(600_000L);

        RefundView approved = fixture.refundService.approve(pending.outRefundNo(), "同意全额退", DataScope.all(),
            APPROVER);

        assertThat(fixture.channel.refundCalls).isEqualTo(1);
        assertThat(approved.status()).isEqualTo(RefundStatus.SUCCESS.name());
        assertThat(approved.approvedBy()).isEqualTo("u2");
        PaymentOrder stored = fixture.orders.stored(OUT_TRADE_NO).orElseThrow();
        assertThat(stored.status()).isEqualTo(OrderStatus.REFUNDED);
        assertThat(stored.refundedAmount().cents()).isEqualTo(600_000L);
        List<io.github.wxmc.domain.order.OrderStateTransition> logs = fixture.orders.findStateLogs(stored.id());
        assertThat(logs).anyMatch(transition -> transition.to() == OrderStatus.REFUNDING);
        assertThat(logs).anyMatch(transition -> transition.to() == OrderStatus.REFUNDED);
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.REFUND_APPROVE);
    }

    @Test
    @DisplayName("重复复核是幂等的：已复核的退款单直接返回当前状态，不重复提交渠道")
    void approveIsIdempotent() {
        RefundView pending = request(500_000L);
        fixture.refundService.approve(pending.outRefundNo(), "同意", DataScope.all(), APPROVER);
        int calls = fixture.channel.refundCalls;

        RefundView again = fixture.refundService.approve(pending.outRefundNo(), "同意", DataScope.all(), APPROVER);

        assertThat(again.status()).isEqualTo(RefundStatus.SUCCESS.name());
        assertThat(fixture.channel.refundCalls).isEqualTo(calls);
    }

    @Test
    @DisplayName("渠道结果三态：SUCCESS → PARTIAL_REFUNDED，PROCESSING → 订单留在 REFUNDING，CLOSED → 退回 PAID")
    void channelResultsDriveOrderStateMachine() {
        // SUCCESS 且为部分退款
        PaymentOrder partialOrder = fixture.seed(AppFixture.refundingOrder(21L, "WXMC0000000021", MERCHANT_ID,
            10_000L, 0L));
        RefundOrder partialRefund = fixture.seedRefund(partialOrder.id(), "WXMC0000000021", "WXRFTEST2000", 3_000L,
            RefundStatus.CREATED, "u1", false);
        fixture.refundService.applyChannelResult(partialRefund.id(),
            new ChannelRefundResult("ch-1", RefundState.SUCCESS, null, "{}"), OrderSource.CALLBACK, OPERATOR);
        assertThat(fixture.orders.stored("WXMC0000000021").orElseThrow().status())
            .isEqualTo(OrderStatus.PARTIAL_REFUNDED);

        // PROCESSING：订单保持 REFUNDING
        PaymentOrder processingOrder = fixture.seed(AppFixture.refundingOrder(22L, "WXMC0000000022", MERCHANT_ID,
            10_000L, 0L));
        RefundOrder processingRefund = fixture.seedRefund(processingOrder.id(), "WXMC0000000022", "WXRFTEST2001",
            3_000L, RefundStatus.CREATED, "u1", false);
        fixture.refundService.applyChannelResult(processingRefund.id(),
            new ChannelRefundResult("ch-2", RefundState.PROCESSING, null, "{}"), OrderSource.QUERY, OPERATOR);
        assertThat(fixture.refundOrders.findByOutRefundNo("WXRFTEST2001").orElseThrow().status())
            .isEqualTo(RefundStatus.PROCESSING);
        assertThat(fixture.orders.stored("WXMC0000000022").orElseThrow().status())
            .isEqualTo(OrderStatus.REFUNDING);

        // CLOSED：退款终结失败，订单退回 PAID（可退余额未被占用）
        PaymentOrder closedOrder = fixture.seed(AppFixture.refundingOrder(23L, "WXMC0000000023", MERCHANT_ID,
            10_000L, 0L));
        RefundOrder closedRefund = fixture.seedRefund(closedOrder.id(), "WXMC0000000023", "WXRFTEST2002", 3_000L,
            RefundStatus.CREATED, "u1", false);
        fixture.refundService.applyChannelResult(closedRefund.id(),
            new ChannelRefundResult(null, RefundState.CLOSED, "账户余额不足", "{}"), OrderSource.QUERY, OPERATOR);
        assertThat(fixture.refundOrders.findByOutRefundNo("WXRFTEST2002").orElseThrow().status())
            .isEqualTo(RefundStatus.FAILED);
        PaymentOrder closedStored = fixture.orders.stored("WXMC0000000023").orElseThrow();
        assertThat(closedStored.status()).isEqualTo(OrderStatus.PAID);
        assertThat(closedStored.refundedAmount().isZero()).isTrue();
        assertThat(fixture.liveMetrics.snapshot(MERCHANT_ID, null, fixture.clock.instant()
            .atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate()).refundAmountCents())
            .as("只有成功退款才进退款指标（此处的 3000 来自前面那笔 SUCCESS）").isEqualTo(3_000L);
    }

    @Test
    @DisplayName("退款成功会同时累加当天退款指标（退款金额独立聚合，企划书 13.7）")
    void refundSuccessUpdatesLiveMetrics() {
        RefundView view = request(4_000L);

        var today = fixture.clock.instant().atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate();
        assertThat(fixture.liveMetrics.snapshot(MERCHANT_ID, null, today).refundAmountCents()).isEqualTo(4_000L);
        assertThat(fixture.liveMetrics.snapshot(0L, null, today).refundAmountCents())
            .as("全局键也必须同步累加（看板全公司视角）").isEqualTo(4_000L);
        assertThat(view.status()).isEqualTo(RefundStatus.SUCCESS.name());
    }

    @Test
    @DisplayName("渠道可重试异常：退款单保持 CREATED（不发明新状态），由补提交任务重试")
    void retryableChannelErrorKeepsRefundCreated() {
        fixture.channel.refundError = io.github.wxmc.application.fake.FakeChannel.retryableError();

        RefundView view = request(2_000L);

        assertThat(view.status()).isEqualTo(RefundStatus.CREATED.name());
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.REFUND_CREATE
                && record.result() == io.github.wxmc.domain.audit.AuditResult.FAIL);

        fixture.channel.refundError = null;
        int handled = fixture.refundService.retryPending(10);
        assertThat(handled).isEqualTo(1);
        assertThat(fixture.refundOrders.findByOutRefundNo(view.outRefundNo()).orElseThrow().status())
            .isEqualTo(RefundStatus.SUCCESS);
    }

    @Test
    @DisplayName("渠道终态失败（不可重试）：退款单 FAILED 且订单回到 PAID")
    void fatalChannelErrorClosesRefund() {
        fixture.channel.refundError = io.github.wxmc.application.fake.FakeChannel.fatalError();

        RefundView view = request(2_000L);

        assertThat(view.status()).isEqualTo(RefundStatus.FAILED.name());
        assertThat(fixture.orders.stored(OUT_TRADE_NO).orElseThrow().status()).isEqualTo(OrderStatus.PAID);
    }

    @Test
    @DisplayName("补偿任务也会主动查在途退款（PROCESSING 超 60s）")
    void retryPendingQueriesStuckProcessing() {
        PaymentOrder refunding = fixture.seed(AppFixture.refundingOrder(31L, "WXMC0000000031", MERCHANT_ID,
            10_000L, 0L));
        fixture.seedRefund(refunding.id(), "WXMC0000000031", "WXRFTEST3000", 2_000L, RefundStatus.PROCESSING,
            "u1", false);
        fixture.clock.advance(Duration.ofMinutes(5));
        fixture.channel.queryRefundResult = new ChannelRefundResult("ch-3", RefundState.SUCCESS, null, "{}");

        int handled = fixture.refundService.retryPending(10);

        assertThat(handled).isEqualTo(1);
        assertThat(fixture.channel.queryRefundCalls).isEqualTo(1);
        assertThat(fixture.refundOrders.findByOutRefundNo("WXRFTEST3000").orElseThrow().status())
            .isEqualTo(RefundStatus.SUCCESS);
        assertThat(fixture.orders.stored("WXMC0000000031").orElseThrow().status())
            .isEqualTo(OrderStatus.PARTIAL_REFUNDED);
    }

    @Test
    @DisplayName("主动查退款：终态退款单直接返回，不再打扰渠道")
    void queryChannelSkipsTerminalRefunds() {
        RefundView view = request(2_000L);
        int calls = fixture.channel.queryRefundCalls;

        RefundView again = fixture.refundService.queryChannel(view.outRefundNo(), DataScope.all(), OPERATOR);

        assertThat(again.status()).isEqualTo(RefundStatus.SUCCESS.name());
        assertThat(fixture.channel.queryRefundCalls).isEqualTo(calls);
    }

    @Test
    @DisplayName("未支付订单不许退款（30003），超额退款被拒（40002）")
    void refundRequiresPaidOrderAndEnoughBalance() {
        fixture.seed(AppFixture.payingOrder(41L, "WXMC0000000041", MERCHANT_ID, 10_000L));
        TestErrors.assertCode(ErrorCodes.ORDER_STATE_ILLEGAL, () -> fixture.refundService.request(
            new RefundRequestCommand("WXMC0000000041", 100L, "退款"), DataScope.all(), OPERATOR));

        TestErrors.assertCode(ErrorCodes.REFUND_AMOUNT_EXCEEDED, () -> request(600_001L));
        assertThat(fixture.refundOrders.size()).isZero();
    }

    @Test
    @DisplayName("数据范围：越权对别人商户的订单发起退款被拒（70002）")
    void refundRespectsDataScope() {
        DataScope otherScope = DataScope.ofMerchants(Set.of(999L));

        TestErrors.assertCode(ErrorCodes.DATA_SCOPE_DENIED, () -> fixture.refundService.request(
            new RefundRequestCommand(OUT_TRADE_NO, 100L, "退款"), otherScope, OPERATOR));
        assertThat(fixture.refundOrders.size()).isZero();
    }

    @Test
    @DisplayName("退款单不存在 / 订单不存在：返回明确错误码而不是 NPE")
    void missingRecordsProduceDomainErrors() {
        TestErrors.assertCode(ErrorCodes.REFUND_NOT_FOUND,
            () -> fixture.refundService.approve("WXRFTEST_NOT_EXIST", "同意", DataScope.all(), APPROVER));
        TestErrors.assertCode(ErrorCodes.ORDER_NOT_FOUND, () -> fixture.refundService.request(
            new RefundRequestCommand("WXMC_NOT_EXIST", 100L, "退款"), DataScope.all(), OPERATOR));
    }

    @Test
    @DisplayName("退款列表：状态过滤生效，limit 有上限")
    void searchPassesFilters() {
        request(1_000L);

        var page = fixture.refundService.search(new RefundSearchQuery(null, List.of("success"), null, null, null,
            OUT_TRADE_NO, null, 5_000), DataScope.all());

        assertThat(page.items()).hasSize(1);
        assertThat(page.items().get(0).status()).isEqualTo(RefundStatus.SUCCESS.name());
        assertThat(fixture.refundService.search(new RefundSearchQuery(null, List.of("failed"), null, null, null,
            OUT_TRADE_NO, null, 20), DataScope.all()).items()).isEmpty();
    }

    @Test
    @DisplayName("可退余额算法：已付 − 已退 − 在途，不含已失败退款")
    void availableForRefundExcludesFailedAndIncludesInFlight() {
        // 已成功退 1000 的订单：订单自身的 refundedAmount 已经反映它，不用在途再扣一遍
        PaymentOrder stored = fixture.seed(PaymentOrder.builder()
            .id(51L).outTradeNo("WXMC0000000051").merchantId(MERCHANT_ID)
            .appId("wx0000000000000088").channel(io.github.wxmc.domain.channel.ChannelType.WECHAT_PAY)
            .payMethod(io.github.wxmc.domain.channel.PayMethod.JSAPI)
            .amount(Money.ofCents(600_000L)).paidAmount(Money.ofCents(600_000L))
            .refundedAmount(Money.ofCents(1_000L)).feeRateBp(60)
            .transactionId("4200051")
            .status(OrderStatus.PARTIAL_REFUNDED).paidAt(AppFixture.DEFAULT_NOW)
            .createdAt(AppFixture.DEFAULT_NOW).expireAt(AppFixture.DEFAULT_NOW.plusSeconds(7200)).build());
        fixture.seedRefund(stored.id(), "WXMC0000000051", "WXRFTEST4000", 1_000L, RefundStatus.SUCCESS, "u9", false);
        fixture.seedRefund(stored.id(), "WXMC0000000051", "WXRFTEST4001", 2_000L, RefundStatus.CREATED, "u9", false);
        fixture.seedRefund(stored.id(), "WXMC0000000051", "WXRFTEST4002", 4_000L, RefundStatus.FAILED, "u9", false);

        assertThat(fixture.refundService.availableForRefund(stored)).isEqualTo(Money.ofCents(597_000L));
    }
}
