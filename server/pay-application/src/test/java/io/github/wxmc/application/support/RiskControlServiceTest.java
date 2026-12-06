package io.github.wxmc.application.support;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.application.fake.CallLog;
import io.github.wxmc.application.fake.FakeRefundOrderRepository;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.refund.RefundOrder;
import io.github.wxmc.domain.refund.RefundStatus;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 资金侧风控规则的边界值（企划书 11.10）。
 *
 * <p>边界值是这类规则唯一值得测的东西：4999.99 与 5000.00 差一分钱，
 * 但一个放行、一个要双人复核；21:59 与 22:00 差一分钟，也一样。</p>
 */
class RiskControlServiceTest {

    /** 2026-12-06 14:00 Asia/Shanghai —— 工作时间内。 */
    private static final Instant WORKING_HOURS = Instant.parse("2026-12-06T06:00:00Z");
    private static final long PAYMENT_ORDER_ID = 77L;

    private FakeRefundOrderRepository refunds;
    private RiskControlService risk;
    private long refundSequence;

    @BeforeEach
    void setUp() {
        refunds = new FakeRefundOrderRepository(new CallLog());
        risk = new RiskControlService(refunds);
        refundSequence = 0L;
    }

    private void seedRefund(long amountCents, String operatorId, Instant createdAt, int count) {
        for (int i = 0; i < count; i++) {
            RefundOrder refund = RefundOrder.builder()
                .outRefundNo("WXRFRISK" + String.format("%06d", ++refundSequence))
                .paymentOrderId(PAYMENT_ORDER_ID)
                .outTradeNo("WXMC_RISK_0001")
                .amount(Money.ofCents(amountCents))
                .operatorId(operatorId)
                .createdAt(createdAt)
                .status(RefundStatus.SUCCESS)
                .finishedAt(createdAt)
                .build();
            refunds.insert(refund);
        }
    }

    @Test
    @DisplayName("单笔边界：4999.99 元放行，5000.00 元转双人复核")
    void approvalThresholdBoundary() {
        RiskDecision below = risk.evaluateRefund(PAYMENT_ORDER_ID, Money.ofCents(499_999L), "u1", WORKING_HOURS);
        assertThat(below.allowed()).isTrue();
        assertThat(below.requiresApproval()).isFalse();
        assertThat(below.ruleCode()).isNull();

        RiskDecision at = risk.evaluateRefund(PAYMENT_ORDER_ID, Money.ofCents(500_000L), "u1", WORKING_HOURS);
        assertThat(at.allowed()).isTrue();
        assertThat(at.requiresApproval()).isTrue();
        assertThat(at.ruleCode()).isEqualTo("R_LARGE_REFUND");
        assertThat(at.reason()).contains("5000");
    }

    @Test
    @DisplayName("同一订单 24h 内退款 > 3 次：第 4 笔拦截（阈值 3 是“不超过”，不是“不超过 4”）")
    void refundFrequencyBoundary() {
        seedRefund(100L, "u9", WORKING_HOURS.minusSeconds(3600), 2);
        assertThat(risk.evaluateRefund(PAYMENT_ORDER_ID, Money.ofCents(100L), "u1", WORKING_HOURS).allowed())
            .as("已退 2 笔仍可继续").isTrue();

        seedRefund(100L, "u9", WORKING_HOURS.minusSeconds(1800), 1);
        RiskDecision decision = risk.evaluateRefund(PAYMENT_ORDER_ID, Money.ofCents(100L), "u1", WORKING_HOURS);
        assertThat(decision.allowed()).isFalse();
        assertThat(decision.ruleCode()).isEqualTo("R_REFUND_FREQ");
        assertThat(decision.reason()).contains("24 小时");
    }

    @Test
    @DisplayName("操作人 1h 累计：恰好 5 万放行，超一分钱即拦截")
    void operatorHourlyLimitBoundary() {
        seedRefund(2_500_000L, "u1", WORKING_HOURS.minusSeconds(600), 1);
        seedRefund(2_500_000L, "u1", WORKING_HOURS.minusSeconds(300), 1);

        assertThat(risk.evaluateRefund(PAYMENT_ORDER_ID, Money.ofCents(0L), "u1", WORKING_HOURS).allowed())
            .as("累计恰好 5 万不触发").isTrue();

        RiskDecision over = risk.evaluateRefund(PAYMENT_ORDER_ID, Money.ofCents(1L), "u1", WORKING_HOURS);
        assertThat(over.allowed()).isFalse();
        assertThat(over.ruleCode()).isEqualTo("R_OPERATOR_HOURLY_LIMIT");

        assertThat(risk.evaluateRefund(PAYMENT_ORDER_ID, Money.ofCents(1L), "u2", WORKING_HOURS).allowed())
            .as("限额按操作人算，别人不受影响").isTrue();
    }

    @Test
    @DisplayName("非工作时间边界：22:00 与 07:59 强制复核，21:59 与 08:00 放行")
    void afterHoursBoundary() {
        // Asia/Shanghai = UTC+8
        assertThat(risk.evaluateRefund(PAYMENT_ORDER_ID, Money.ofCents(100_000L), "u1",
            Instant.parse("2026-12-06T13:59:00Z")).requiresApproval())
            .as("21:59 属工作时间").isFalse();
        assertThat(risk.evaluateRefund(PAYMENT_ORDER_ID, Money.ofCents(100_000L), "u1",
            Instant.parse("2026-12-06T14:00:00Z")).requiresApproval())
            .as("22:00 起强制复核").isTrue();
        assertThat(risk.evaluateRefund(PAYMENT_ORDER_ID, Money.ofCents(99_999L), "u1",
            Instant.parse("2026-12-06T14:00:00Z")).requiresApproval())
            .as("非工作时间也要达到 1000 元才复核").isFalse();
        assertThat(risk.evaluateRefund(PAYMENT_ORDER_ID, Money.ofCents(100_000L), "u1",
            Instant.parse("2026-12-05T23:59:00Z")).requiresApproval())
            .as("07:59 仍属非工作时间").isTrue();
        assertThat(risk.evaluateRefund(PAYMENT_ORDER_ID, Money.ofCents(100_000L), "u1",
            Instant.parse("2026-12-06T00:00:00Z")).requiresApproval())
            .as("08:00 恢复正常").isFalse();
    }

    @Test
    @DisplayName("拦截优先于复核：超频 + 大额时返回 block，而不是“复核即可”")
    void blockWinsOverApproval() {
        seedRefund(100L, "u9", WORKING_HOURS.minusSeconds(600), 3);

        RiskDecision decision = risk.evaluateRefund(PAYMENT_ORDER_ID, Money.ofCents(500_000L), "u1", WORKING_HOURS);

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.requiresApproval()).isFalse();
        assertThat(decision.ruleCode()).isEqualTo("R_REFUND_FREQ");
    }

    @Test
    @DisplayName("全放行：返回 pass，规则码为空（便于审计区分“没命中规则”与“命中但放行”）")
    void passReturnsNoRuleCode() {
        RiskDecision decision = risk.evaluateRefund(PAYMENT_ORDER_ID, Money.ofCents(1_000L), "u1", WORKING_HOURS);

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.requiresApproval()).isFalse();
        assertThat(decision.ruleCode()).isNull();
        assertThat(decision.reason()).isNull();
    }

    @Test
    @DisplayName("阈值常量必须与企划书 11.10 一致（改阈值等于改风控政策，必须走审计）")
    void thresholdsMatchTheSpecification() {
        assertThat(RiskControlService.APPROVAL_THRESHOLD_CENTS).isEqualTo(500_000L);
        assertThat(RiskControlService.MAX_REFUNDS_PER_ORDER_PER_DAY).isEqualTo(3);
        assertThat(RiskControlService.OPERATOR_HOURLY_LIMIT_CENTS).isEqualTo(5_000_000L);
    }
}
