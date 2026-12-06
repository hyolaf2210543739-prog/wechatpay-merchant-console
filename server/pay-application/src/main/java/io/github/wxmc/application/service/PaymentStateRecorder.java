package io.github.wxmc.application.service;

import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.port.LiveMetricsCache;
import io.github.wxmc.application.port.PaymentOrderRepository;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.OrderSource;
import io.github.wxmc.domain.order.OrderStateTransition;
import io.github.wxmc.domain.order.PaymentOrder;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 支付单状态变更的"唯一执行通道"：状态机 → 落库 → 状态流水 → 审计 → 当天指标。
 *
 * <p>把这五步收在一个类里，是为了避免"某个入口忘了写状态流水"或
 * "回调链路更新了订单但看板数字没动"这类最难查的不一致（企划书 5.3 / 13.6）。</p>
 */
public class PaymentStateRecorder {

    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    private final PaymentOrderRepository orders;
    private final AuditService audit;
    private final LiveMetricsCache liveMetrics;
    private final TransactionTemplate tx;
    private final Clock clock;

    public PaymentStateRecorder(PaymentOrderRepository orders, AuditService audit, LiveMetricsCache liveMetrics,
                                TransactionTemplate tx, Clock clock) {
        this.orders = orders;
        this.audit = audit;
        this.liveMetrics = liveMetrics;
        this.tx = tx;
        this.clock = clock;
    }

    /**
     * 应用一次状态迁移。幂等命中（空迁移）时只记一条审计，不改库。
     *
     * @return true 表示状态确实发生了变化
     */
    public boolean apply(PaymentOrder order, Optional<OrderStateTransition> maybeTransition, OrderSource source,
                         AuditContext context) {
        return applyInternal(order, maybeTransition, source, context, null);
    }

    /**
     * 应用一次"退款成功"迁移，同时把本次退款额累加到当天指标。
     *
     * <p>金额由调用方显式传入而不是从文案里解析——
     * 指标数字不允许依赖字符串格式，否则改一句提示语就会导致看板统计漂移。</p>
     */
    public boolean applyRefundSuccess(PaymentOrder order, Optional<OrderStateTransition> maybeTransition,
                                      Money refundAmount, OrderSource source, AuditContext context) {
        return applyInternal(order, maybeTransition, source, context, refundAmount);
    }

    private boolean applyInternal(PaymentOrder order, Optional<OrderStateTransition> maybeTransition,
                                  OrderSource source, AuditContext context, Money refundDelta) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (maybeTransition.isEmpty()) {
                audit.success(context, auditActionOf(source), "PAYMENT_ORDER", order.outTradeNo(),
                    null, Map.of("noop", true, "status", order.status().name()));
                return false;
            }
            OrderStateTransition transition = maybeTransition.orElseThrow();
            if (!orders.update(order)) {
                // 乐观锁失败：说明有并发更新，必须让调用方重试，绝不能覆盖
                throw new DomainException(ErrorCodes.ORDER_STATE_ILLEGAL, "订单状态被并发修改，请重试");
            }
            orders.appendStateLog(transition, context.actorId(), context.traceId());
            recordMetrics(order, transition, refundDelta);
            audit.success(context, auditActionOf(source), "PAYMENT_ORDER", order.outTradeNo(),
                Map.of("status", transition.from().name()), Map.of("status", transition.to().name()));
            return true;
        }));
    }

    private void recordMetrics(PaymentOrder order, OrderStateTransition transition, Money refundDelta) {
        LocalDate today = clock.instant().atZone(BUSINESS_ZONE).toLocalDate();
        if (transition.to() == io.github.wxmc.domain.order.OrderStatus.PAID) {
            liveMetrics.addPaid(order.merchantId(), order.storeId(), today,
                order.paidAmount().cents(), order.feeAmount().cents());
        }
        if (refundDelta != null && refundDelta.isPositive()) {
            liveMetrics.addRefund(order.merchantId(), order.storeId(), today, refundDelta.cents());
        }
    }

    private AuditAction auditActionOf(OrderSource source) {
        return switch (source) {
            case CALLBACK -> AuditAction.ORDER_CREATE;
            case QUERY -> AuditAction.ORDER_CREATE;
            case MANUAL -> AuditAction.ORDER_MANUAL_FIX;
            case RECONCILE -> AuditAction.RECONCILE_HANDLE;
        };
    }

    /**
     * 供补偿任务使用的简易描述（写入审计的 before/after）。
     */
    public Map<String, Object> describe(PaymentOrder order) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("outTradeNo", order.outTradeNo());
        map.put("status", order.status().name());
        map.put("paidAmount", order.paidAmount().cents());
        map.put("refundedAmount", order.refundedAmount().cents());
        return map;
    }

    // 便于测试断言时间基准
    Instant now() {
        return clock.instant();
    }
}
