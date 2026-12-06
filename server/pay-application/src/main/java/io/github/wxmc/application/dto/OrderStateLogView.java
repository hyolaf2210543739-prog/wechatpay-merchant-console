package io.github.wxmc.application.dto;

import io.github.wxmc.domain.order.OrderStateTransition;
import java.time.Instant;

/**
 * 订单状态时间线的一行（对应 {@code order_state_log}）。
 */
public record OrderStateLogView(
    String fromStatus,
    String toStatus,
    String event,
    String source,
    String sourceLabel,
    String detail,
    Instant occurredAt
) {

    public static OrderStateLogView of(OrderStateTransition transition) {
        return new OrderStateLogView(transition.from().name(), transition.to().name(),
            transition.event().name(), transition.source().name(), transition.source().label(),
            transition.detail(), transition.occurredAt());
    }
}
