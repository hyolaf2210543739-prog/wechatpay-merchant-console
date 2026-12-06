package io.github.wxmc.domain.order;

import java.time.Instant;
import java.util.Objects;

/**
 * 一次合法状态迁移的描述，由领域对象产出、由应用层落库到 {@code order_state_log}。
 *
 * <p>把它做成不可变记录而不是"直接改字段再存库"，
 * 是为了保证"状态变了"和"留下了证据"在同一事务里无法拆开。</p>
 *
 * @param orderId    支付单主键
 * @param from       迁移前状态
 * @param to         迁移后状态
 * @param event      触发事件
 * @param source     触发来源
 * @param occurredAt 发生时间（统一 UTC）
 * @param detail     说明（渠道单号、退款单号、失败原因等）
 */
public record OrderStateTransition(
    long orderId,
    OrderStatus from,
    OrderStatus to,
    OrderEvent event,
    OrderSource source,
    Instant occurredAt,
    String detail
) {

    public OrderStateTransition {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(occurredAt, "occurredAt");
    }

    public boolean changed() {
        return from != to;
    }
}
