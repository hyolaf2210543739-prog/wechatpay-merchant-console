package io.github.wxmc.application.support;

import io.github.wxmc.application.port.RefundOrderRepository;
import io.github.wxmc.domain.money.Money;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Objects;

/**
 * 资金侧风控规则（企划书 11.10）。
 *
 * <p>规则数值集中在这里且可被审计：一旦资金出事，第一件事就是回答
 * "当时的规则阈值是多少、谁改的"。因此阈值变更也必须写审计（见 CONFIG_CHANGE）。</p>
 */
public class RiskControlService {

    /** 单笔退款超过 5000 元 → 双人复核。 */
    public static final long APPROVAL_THRESHOLD_CENTS = 500_000L;
    /** 同一订单 24h 内退款超过 3 次 → 拦截。 */
    public static final int MAX_REFUNDS_PER_ORDER_PER_DAY = 3;
    /** 同一操作人 1h 内退款总额超过 5 万元 → 拦截。 */
    public static final long OPERATOR_HOURLY_LIMIT_CENTS = 5_000_000L;
    /** 非工作时间（22:00–08:00）大额退款 → 复核；此处"大额"按 1000 元。 */
    public static final long AFTER_HOURS_APPROVAL_CENTS = 100_000L;

    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    private final RefundOrderRepository refundOrders;

    public RiskControlService(RefundOrderRepository refundOrders) {
        this.refundOrders = refundOrders;
    }

    /**
     * 退款前评估。
     *
     * @param paymentOrderId 支付单主键
     * @param refundAmount   本次退款金额
     * @param operatorId     操作人
     * @param now            当前时间
     */
    public RiskDecision evaluateRefund(long paymentOrderId, Money refundAmount, String operatorId, Instant now) {
        Objects.requireNonNull(refundAmount, "refundAmount");
        long dailyCount = refundOrders.countByPaymentOrder(paymentOrderId, now.minus(Duration.ofDays(1)), now);
        if (dailyCount >= MAX_REFUNDS_PER_ORDER_PER_DAY) {
            return RiskDecision.block("R_REFUND_FREQ",
                "同一订单 24 小时内退款次数已达上限（" + MAX_REFUNDS_PER_ORDER_PER_DAY + " 次），请人工核查");
        }
        RefundOrderRepository.RefundStat hourly =
            refundOrders.statByOperator(operatorId, now.minus(Duration.ofHours(1)), now);
        if (hourly.amountSum() + refundAmount.cents() > OPERATOR_HOURLY_LIMIT_CENTS) {
            return RiskDecision.block("R_OPERATOR_HOURLY_LIMIT",
                "该操作人 1 小时内退款总额将超过 5 万元上限，请联系财务负责人");
        }
        if (refundAmount.cents() >= APPROVAL_THRESHOLD_CENTS) {
            return RiskDecision.approval("R_LARGE_REFUND",
                "单笔退款超过 5000 元，需第二人复核后提交渠道");
        }
        if (isAfterHours(now) && refundAmount.cents() >= AFTER_HOURS_APPROVAL_CENTS) {
            return RiskDecision.approval("R_AFTER_HOURS",
                "非工作时间（22:00–08:00）大额退款，需第二人复核");
        }
        return RiskDecision.pass();
    }

    private boolean isAfterHours(Instant now) {
        ZonedDateTime local = now.atZone(BUSINESS_ZONE);
        int hour = local.getHour();
        return hour >= 22 || hour < 8;
    }
}
