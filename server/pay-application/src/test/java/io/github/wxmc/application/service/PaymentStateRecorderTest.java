package io.github.wxmc.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.application.AppFixture;
import io.github.wxmc.application.TestErrors;
import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.OrderSource;
import io.github.wxmc.domain.order.OrderStateTransition;
import io.github.wxmc.domain.order.OrderStatus;
import io.github.wxmc.domain.order.PaymentOrder;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 状态变更唯一执行通道（企划书 5.3 / 13.6）。
 *
 * <p>五件事必须绑在一起：状态机 → 落库 → 状态流水 → 审计 → 当天指标。
 * 少任何一步都会出现"某个入口改了状态但看板没动"这类最难查的不一致。</p>
 */
class PaymentStateRecorderTest {

    private static final long MERCHANT_ID = 88L;
    private static final AuditContext CONTEXT = new AuditContext("trace-recorder",
        io.github.wxmc.domain.audit.AuditRecord.ActorType.SYSTEM, "job", "127.0.0.1", "JUnit");

    private AppFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new AppFixture();
    }

    private PaymentOrder payingOrder(String outTradeNo) {
        return fixture.seed(AppFixture.payingOrder(1L, outTradeNo, MERCHANT_ID, 10_000L));
    }

    @Test
    @DisplayName("空迁移（幂等命中）：只记一条 noop 审计，不改库、不写状态流水")
    void noopTransitionOnlyWritesAudit() {
        PaymentOrder order = payingOrder("WXMC0000000201");
        order.markPaid(Money.ofCents(10_000L), "4200201", OrderSource.CALLBACK, fixture.clock.instant());

        boolean changed = fixture.recorder.apply(order, Optional.empty(), OrderSource.CALLBACK, CONTEXT);

        assertThat(changed).isFalse();
        assertThat(fixture.log.count("order.update")).isZero();
        assertThat(fixture.orders.findStateLogs(order.id())).isEmpty();
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.afterJson() != null && record.afterJson().contains("\"noop\":true"));
    }

    @Test
    @DisplayName("正常迁移：落库 + 状态流水（含操作人与链路）+ 审计 before/after")
    void transitionPersistsStateAndLog() {
        PaymentOrder order = payingOrder("WXMC0000000202");
        Optional<OrderStateTransition> transition = order.markPaid(Money.ofCents(10_000L), "4200202",
            OrderSource.CALLBACK, fixture.clock.instant());

        boolean changed = fixture.recorder.apply(order, transition, OrderSource.CALLBACK, CONTEXT);

        assertThat(changed).isTrue();
        PaymentOrder stored = fixture.orders.stored("WXMC0000000202").orElseThrow();
        assertThat(stored.status()).isEqualTo(OrderStatus.PAID);
        assertThat(stored.version()).as("乐观锁版本必须跟着涨").isEqualTo(1);
        assertThat(fixture.orders.findStateLogs(stored.id())).hasSize(1);
        assertThat(fixture.orders.findStateLogs(stored.id()).get(0).source()).isEqualTo(OrderSource.CALLBACK);
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.beforeJson() != null && record.beforeJson().contains("PAYING")
                && record.afterJson() != null && record.afterJson().contains("PAID"));
    }

    @Test
    @DisplayName("乐观锁失败：抛 30003 并拒绝覆盖（并发写只能让调用方重试，绝不能后写覆盖先写）")
    void optimisticLockConflictIsRejected() {
        PaymentOrder order = payingOrder("WXMC0000000203");
        fixture.orders.forceStoredVersion(order.id(), 9);
        Optional<OrderStateTransition> transition = order.markPaid(Money.ofCents(10_000L), "4200203",
            OrderSource.CALLBACK, fixture.clock.instant());

        TestErrors.assertCode(ErrorCodes.ORDER_STATE_ILLEGAL,
            () -> fixture.recorder.apply(order, transition, OrderSource.CALLBACK, CONTEXT));
        assertThat(fixture.orders.stored("WXMC0000000203").orElseThrow().status())
            .as("被拒的写入不得落库").isEqualTo(OrderStatus.PAYING);
        assertThat(fixture.orders.findStateLogs(order.id())).isEmpty();
        assertThat(fixture.orders.lastUpdateRejected()).isTrue();
    }

    @Test
    @DisplayName("入账同时累加当天指标：商户维度与全局维度都要写（看板不能退化成实时 SUM 业务表）")
    void paidTransitionUpdatesLiveMetrics() {
        PaymentOrder order = payingOrder("WXMC0000000204");

        fixture.recorder.apply(order, order.markPaid(Money.ofCents(10_000L), "4200204", OrderSource.CALLBACK,
            fixture.clock.instant()), OrderSource.CALLBACK, CONTEXT);

        LocalDate today = fixture.clock.instant().atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate();
        var merchantSnapshot = fixture.liveMetrics.snapshot(MERCHANT_ID, null, today);
        assertThat(merchantSnapshot.paidAmountCents()).isEqualTo(10_000L);
        assertThat(merchantSnapshot.feeCents()).isEqualTo(60L);
        assertThat(merchantSnapshot.paidCount()).isEqualTo(1L);
        assertThat(fixture.liveMetrics.snapshot(0L, null, today).paidAmountCents())
            .as("全局键必须同步").isEqualTo(10_000L);
    }

    @Test
    @DisplayName("退款成功迁移：只有正数退款额才进退款指标（金额由调用方显式传入，不从文案解析）")
    void refundSuccessUpdatesRefundMetricOnlyWhenPositive() {
        PaymentOrder order = fixture.seed(AppFixture.refundingOrder(2L, "WXMC0000000205", MERCHANT_ID, 10_000L, 0L));

        fixture.recorder.applyRefundSuccess(order, order.refundSucceeded(Money.ofCents(4_000L),
            OrderSource.MANUAL, fixture.clock.instant()), Money.ofCents(4_000L), OrderSource.MANUAL, CONTEXT);
        fixture.recorder.applyRefundSuccess(order, Optional.empty(), Money.ZERO, OrderSource.MANUAL, CONTEXT);

        LocalDate today = fixture.clock.instant().atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate();
        assertThat(fixture.liveMetrics.snapshot(MERCHANT_ID, null, today).refundAmountCents()).isEqualTo(4_000L);
        assertThat(fixture.liveMetrics.snapshot(MERCHANT_ID, null, today).refundCount()).isEqualTo(1L);
        assertThat(fixture.orders.stored("WXMC0000000205").orElseThrow().status())
            .isEqualTo(OrderStatus.PARTIAL_REFUNDED);
    }

    @Test
    @DisplayName("状态变更来源决定审计动作：人工改单必须标 ORDER_MANUAL_FIX，对账修正标 RECONCILE_HANDLE")
    void auditActionFollowsSource() {
        PaymentOrder manual = payingOrder("WXMC0000000206");
        fixture.recorder.apply(manual, manual.close("人工关单", OrderSource.MANUAL, fixture.clock.instant()),
            OrderSource.MANUAL, CONTEXT);

        PaymentOrder reconciled = fixture.seed(AppFixture.payingOrder(3L, "WXMC0000000207", MERCHANT_ID, 5_000L));
        fixture.recorder.apply(reconciled, reconciled.markPaid(Money.ofCents(5_000L), "4200207",
            OrderSource.RECONCILE, fixture.clock.instant()), OrderSource.RECONCILE, CONTEXT);

        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == io.github.wxmc.domain.audit.AuditAction.ORDER_MANUAL_FIX);
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == io.github.wxmc.domain.audit.AuditAction.RECONCILE_HANDLE);
    }

    @Test
    @DisplayName("describe 生成可读快照，写进审计的 before 字段（排查时必须能看懂当时的账）")
    void describeProducesReadableSnapshot() {
        PaymentOrder order = payingOrder("WXMC0000000208");

        Map<String, Object> described = fixture.recorder.describe(order);

        assertThat(described).containsEntry("outTradeNo", "WXMC0000000208")
            .containsEntry("status", "PAYING")
            .containsEntry("paidAmount", 0L)
            .containsEntry("refundedAmount", 0L);
        assertThat(fixture.recorder.now()).isEqualTo(fixture.clock.instant());
    }
}
