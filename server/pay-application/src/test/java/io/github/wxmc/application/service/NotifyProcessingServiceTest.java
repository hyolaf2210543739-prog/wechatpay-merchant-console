package io.github.wxmc.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.application.AppFixture;
import io.github.wxmc.application.port.NotifyLogRepository;
import io.github.wxmc.application.support.NotifyTask;
import io.github.wxmc.domain.channel.RefundState;
import io.github.wxmc.domain.order.OrderSource;
import io.github.wxmc.domain.order.OrderStatus;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.refund.RefundOrder;
import io.github.wxmc.domain.refund.RefundStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 回调异步处理的规则护栏（企划书 13.4 第二道闸的后半段）。
 *
 * <p>失败必须被正确分类：幂等命中 → DUPLICATE，订单不存在 → FAIL 且不重试（等对账补录长款），
 * 临时异常 → 保持 PENDING 交给重试任务。混为一谈会造成"无限重试打爆队列"或"丢单"。</p>
 */
class NotifyProcessingServiceTest {

    private static final long MERCHANT_ID = 88L;
    private static final String OUT_TRADE_NO = "WXMC0000000099";

    private AppFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new AppFixture();
        fixture.merchants.seed(AppFixture.activeMerchant(MERCHANT_ID));
    }

    private NotifyTask paymentTask(String outTradeNo, String transactionId, String tradeState, long amountCents) {
        return new NotifyTask(MERCHANT_ID, 0L, "TRANSACTION.SUCCESS", "res-1", outTradeNo, transactionId, null,
            tradeState, amountCents, amountCents, 0L, "oOpenId", AppFixture.DEFAULT_NOW.toString(), null);
    }

    private NotifyTask refundTask(String outTradeNo, String outRefundNo, String tradeState, long amountCents) {
        return new NotifyTask(MERCHANT_ID, 0L, "REFUND.SUCCESS", "res-r1", outTradeNo, null, outRefundNo,
            tradeState, amountCents, amountCents, amountCents, null, AppFixture.DEFAULT_NOW.toString(), tradeState);
    }

    private String resultOf(long notifyLogId) {
        return fixture.notifyLogs.findById(notifyLogId).orElseThrow().processResult();
    }

    @Test
    @DisplayName("支付回调处理成功：订单 PAID + 来源 CALLBACK + markProcessed(SUCCESS)")
    void successfulPaymentCallbackMarksOrderPaid() {
        PaymentOrder order = fixture.seed(AppFixture.payingOrder(1L, OUT_TRADE_NO, MERCHANT_ID, 10_000L));
        long logId = fixture.seedNotifyTask(paymentTask(OUT_TRADE_NO, "4200001", "SUCCESS", 10_000L), "dedup-1");

        boolean done = fixture.notifyService.process(logId);

        assertThat(done).isTrue();
        PaymentOrder stored = fixture.orders.stored(OUT_TRADE_NO).orElseThrow();
        assertThat(stored.status()).isEqualTo(OrderStatus.PAID);
        assertThat(stored.transactionId()).isEqualTo("4200001");
        assertThat(fixture.orders.findStateLogs(order.id()).get(0).source()).isEqualTo(OrderSource.CALLBACK);
        assertThat(resultOf(logId)).isEqualTo("SUCCESS");
        assertThat(fixture.liveMetrics.snapshot(MERCHANT_ID, null, fixture.clock.instant()
            .atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate()).paidAmountCents())
            .as("入账必须同时更新当天指标").isEqualTo(10_000L);
    }

    @Test
    @DisplayName("重复事件（同渠道单号再次回调）：标记 DUPLICATE，不再重复入账")
    void duplicateEventIsMarkedDuplicate() {
        fixture.seed(AppFixture.payingOrder(1L, OUT_TRADE_NO, MERCHANT_ID, 10_000L));
        fixture.notifyService.process(fixture.seedNotifyTask(
            paymentTask(OUT_TRADE_NO, "4200001", "SUCCESS", 10_000L), "dedup-1"));
        long duplicateId = fixture.seedNotifyTask(
            paymentTask(OUT_TRADE_NO, "4200001", "SUCCESS", 10_000L), "dedup-2");

        fixture.notifyService.process(duplicateId);

        assertThat(resultOf(duplicateId)).isEqualTo("DUPLICATE");
        assertThat(fixture.orders.stored(OUT_TRADE_NO).orElseThrow().status()).isEqualTo(OrderStatus.PAID);
        assertThat(fixture.liveMetrics.snapshot(MERCHANT_ID, null, fixture.clock.instant()
            .atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate()).paidCount())
            .as("重复回调不得把指标翻倍").isEqualTo(1L);
    }

    @Test
    @DisplayName("回调订单不存在：标记 FAIL 且不重试（等次日对账按长款 D01 补录）")
    void unknownOrderIsMarkedFailAndNotRetried() {
        long logId = fixture.seedNotifyTask(paymentTask("WXMC_NOT_EXIST", "4200002", "SUCCESS", 10_000L),
            "dedup-3");

        boolean done = fixture.notifyService.process(logId);

        assertThat(done).isTrue();
        assertThat(resultOf(logId)).isEqualTo("FAIL");
        assertThat(fixture.orders.size()).isZero();
        assertThat(fixture.queue.published()).as("不重试就不能再入队").isEmpty();
    }

    @Test
    @DisplayName("乱序/冲突回调（已支付但渠道单号不同）：标记 FAIL，不覆盖已有渠道单号")
    void conflictingTransactionIdIsRejected() {
        fixture.seed(AppFixture.paidOrder(1L, OUT_TRADE_NO, MERCHANT_ID, 10_000L));
        long logId = fixture.seedNotifyTask(paymentTask(OUT_TRADE_NO, "420000DIFFERENT", "SUCCESS", 10_000L),
            "dedup-4");

        boolean done = fixture.notifyService.process(logId);

        assertThat(done).isTrue();
        assertThat(resultOf(logId)).isEqualTo("FAIL");
        assertThat(fixture.orders.stored(OUT_TRADE_NO).orElseThrow().transactionId()).isNotEqualTo("420000DIFFERENT");
    }

    @Test
    @DisplayName("非支付终态的回调（NOTPAY）：标记 SUCCESS 但绝不动订单状态")
    void notPaidStateDoesNotChangeOrder() {
        fixture.seed(AppFixture.payingOrder(1L, OUT_TRADE_NO, MERCHANT_ID, 10_000L));
        long logId = fixture.seedNotifyTask(paymentTask(OUT_TRADE_NO, "4200003", "NOTPAY", 10_000L), "dedup-5");

        fixture.notifyService.process(logId);

        assertThat(resultOf(logId)).isEqualTo("SUCCESS");
        assertThat(fixture.orders.stored(OUT_TRADE_NO).orElseThrow().status()).isEqualTo(OrderStatus.PAYING);
        assertThat(fixture.log.count("order.update")).isZero();
    }

    @Test
    @DisplayName("退款回调 SUCCESS：退款单成功 + 订单转 REFUNDED")
    void refundCallbackDrivesOrderRefunded() {
        PaymentOrder order = fixture.seed(AppFixture.refundingOrder(1L, OUT_TRADE_NO, MERCHANT_ID, 10_000L, 0L));
        RefundOrder refund = fixture.seedRefund(order.id(), OUT_TRADE_NO, "WXRFTEST9000", 10_000L,
            RefundStatus.CREATED, "u1", false);
        long logId = fixture.seedNotifyTask(refundTask(OUT_TRADE_NO, "WXRFTEST9000", "SUCCESS", 10_000L),
            "dedup-6");

        fixture.notifyService.process(logId);

        assertThat(resultOf(logId)).isEqualTo("SUCCESS");
        assertThat(fixture.refundOrders.findByOutRefundNo(refund.outRefundNo()).orElseThrow().status())
            .isEqualTo(RefundStatus.SUCCESS);
        assertThat(fixture.orders.stored(OUT_TRADE_NO).orElseThrow().status()).isEqualTo(OrderStatus.REFUNDED);
    }

    @Test
    @DisplayName("退款回调 PROCESSING：退款单转处理中，订单留在 REFUNDING")
    void refundCallbackProcessingKeepsOrderRefunding() {
        PaymentOrder order = fixture.seed(AppFixture.refundingOrder(1L, OUT_TRADE_NO, MERCHANT_ID, 10_000L, 0L));
        fixture.seedRefund(order.id(), OUT_TRADE_NO, "WXRFTEST9001", 3_000L, RefundStatus.CREATED, "u1", false);
        long logId = fixture.seedNotifyTask(refundTask(OUT_TRADE_NO, "WXRFTEST9001", "PROCESSING", 3_000L),
            "dedup-7");

        fixture.notifyService.process(logId);

        assertThat(fixture.refundOrders.findByOutRefundNo("WXRFTEST9001").orElseThrow().status())
            .isEqualTo(RefundStatus.PROCESSING);
        assertThat(fixture.orders.stored(OUT_TRADE_NO).orElseThrow().status()).isEqualTo(OrderStatus.REFUNDING);
    }

    @Test
    @DisplayName("退款回调缺退款单号 / 退款单不存在：标记 FAIL，不无限重试")
    void refundCallbackWithoutRefundRecordFails() {
        long missingNo = fixture.seedNotifyTask(refundTask(OUT_TRADE_NO, null, "SUCCESS", 1_000L), "dedup-8");
        long missingRecord = fixture.seedNotifyTask(refundTask(OUT_TRADE_NO, "WXRFTEST_MISSING", "SUCCESS",
            1_000L), "dedup-9");

        assertThat(fixture.notifyService.process(missingNo)).isTrue();
        assertThat(fixture.notifyService.process(missingRecord)).isTrue();
        assertThat(resultOf(missingNo)).isEqualTo("FAIL");
        assertThat(resultOf(missingRecord)).isEqualTo("FAIL");
    }

    @Test
    @DisplayName("日志不存在 / 已处理过：直接返回终结，不重复处理（幂等消费）")
    void missingOrAlreadyProcessedLogIsSkipped() {
        assertThat(fixture.notifyService.process(404L)).isTrue();

        fixture.seed(AppFixture.payingOrder(1L, OUT_TRADE_NO, MERCHANT_ID, 10_000L));
        long logId = fixture.seedNotifyTask(paymentTask(OUT_TRADE_NO, "4200001", "SUCCESS", 10_000L), "dedup-10");
        fixture.notifyLogs.markProcessed(logId, "SUCCESS", fixture.clock.instant());

        assertThat(fixture.notifyService.process(logId)).isTrue();
        assertThat(fixture.orders.stored(OUT_TRADE_NO).orElseThrow().status())
            .as("已处理的回调不得二次入账").isEqualTo(OrderStatus.PAYING);
    }

    @Test
    @DisplayName("日志载荷损坏：标记 FAIL 并终结（解析不了就交给人工，不能无限重试）")
    void brokenPayloadIsMarkedFail() {
        long logId = fixture.notifyLogs.insertIfAbsent(new NotifyLogRepository.NotifyLogRecord(0L,
            "trace-broken", MERCHANT_ID, "dedup-broken", "TRANSACTION.SUCCESS", OUT_TRADE_NO, "4200001", "sig",
            "{}", "{\"not-a-task\":true}", true, "PENDING", 0, 1L, fixture.clock.instant(), null)).orElseThrow();

        assertThat(fixture.notifyService.process(logId)).isTrue();
        assertThat(resultOf(logId)).isEqualTo("FAIL");
    }

    @Test
    @DisplayName("回调金额与本地订单不一致：按渠道金额入账前先被状态机拒绝 → FAIL（差异留给对账）")
    void amountMismatchIsRejectedByStateMachine() {
        fixture.seed(AppFixture.payingOrder(1L, OUT_TRADE_NO, MERCHANT_ID, 10_000L));
        long logId = fixture.seedNotifyTask(paymentTask(OUT_TRADE_NO, "4200001", "SUCCESS", 9_999L), "dedup-11");

        assertThat(fixture.notifyService.process(logId)).isTrue();
        assertThat(resultOf(logId)).isEqualTo("FAIL");
        assertThat(fixture.orders.stored(OUT_TRADE_NO).orElseThrow().status()).isEqualTo(OrderStatus.PAYING);
    }

    @Test
    @DisplayName("临时异常（不是状态机拒绝）：保持 PENDING 并返回 false，交给重试任务而不是直接判死")
    void temporaryFailureKeepsRecordPending() {
        PaymentOrder order = fixture.seed(AppFixture.refundingOrder(1L, OUT_TRADE_NO, MERCHANT_ID, 10_000L, 0L));
        fixture.seedRefund(order.id(), OUT_TRADE_NO, "WXRFTEST9003", 2_000L, RefundStatus.CREATED, "u1", false);
        long logId = fixture.seedNotifyTask(refundTask(OUT_TRADE_NO, "WXRFTEST9003", "SUCCESS", 2_000L),
            "dedup-13");
        fixture.refundOrders.findError = new IllegalStateException("数据库连接抖动");

        boolean done = fixture.notifyService.process(logId);

        assertThat(done).as("可重试异常必须让消费者不要 ack").isFalse();
        assertThat(resultOf(logId)).as("日志必须留在 PENDING").isEqualTo("PENDING");
    }

    @Test
    @DisplayName("退款 ABNORMAL：退款单转 FAILED、订单退回 PAID")
    void abnormalRefundRestoresOrderToPaid() {
        PaymentOrder order = fixture.seed(AppFixture.refundingOrder(1L, OUT_TRADE_NO, MERCHANT_ID, 10_000L, 0L));
        fixture.seedRefund(order.id(), OUT_TRADE_NO, "WXRFTEST9002", 3_000L, RefundStatus.CREATED, "u1", false);
        long logId = fixture.seedNotifyTask(refundTask(OUT_TRADE_NO, "WXRFTEST9002", "ABNORMAL", 3_000L),
            "dedup-12");

        fixture.notifyService.process(logId);

        assertThat(fixture.refundOrders.findByOutRefundNo("WXRFTEST9002").orElseThrow().status())
            .isEqualTo(RefundStatus.FAILED);
        assertThat(fixture.orders.stored(OUT_TRADE_NO).orElseThrow().status()).isEqualTo(OrderStatus.PAID);
        assertThat(RefundState.CLOSED).isNotNull();
    }
}
