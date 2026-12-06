package io.github.wxmc.domain.order;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 订单状态机：唯一允许变更状态的地方（企划书 7.2 —— 禁止任何地方直接 {@code UPDATE status}）。
 *
 * <p>状态只能沿箭头方向迁移；回退必须走"冲正 / 补录"生成新记录，不得原位修改。
 * 回调乱序（先退款事件后支付事件）会在这里被拒绝并留下告警线索。</p>
 */
public final class OrderStateMachine {

    private static final Map<OrderStatus, Set<OrderEvent>> ALLOWED;

    static {
        Map<OrderStatus, Set<OrderEvent>> map = new EnumMap<>(OrderStatus.class);
        map.put(OrderStatus.CREATED, EnumSet.of(
            OrderEvent.PREPAY_CREATED, OrderEvent.PAY_SUCCEEDED, OrderEvent.PAY_FAILED, OrderEvent.ORDER_CLOSED));
        map.put(OrderStatus.PAYING, EnumSet.of(
            OrderEvent.PREPAY_CREATED, OrderEvent.PAY_SUCCEEDED, OrderEvent.PAY_FAILED, OrderEvent.ORDER_CLOSED));
        // 下单失败后允许用同一 out_trade_no 重试（微信侧幂等），因此 PAY_FAILED 可回到 PAYING
        map.put(OrderStatus.PAY_FAILED, EnumSet.of(
            OrderEvent.PREPAY_CREATED, OrderEvent.PAY_SUCCEEDED, OrderEvent.ORDER_CLOSED));
        map.put(OrderStatus.PAID, EnumSet.of(OrderEvent.REFUND_REQUESTED));
        map.put(OrderStatus.REFUNDING, EnumSet.of(
            OrderEvent.REFUND_REQUESTED, OrderEvent.REFUND_SUCCEEDED, OrderEvent.REFUND_FAILED));
        map.put(OrderStatus.PARTIAL_REFUNDED, EnumSet.of(OrderEvent.REFUND_REQUESTED));
        map.put(OrderStatus.REFUNDED, EnumSet.noneOf(OrderEvent.class));
        map.put(OrderStatus.CLOSED, EnumSet.noneOf(OrderEvent.class));
        ALLOWED = Collections.unmodifiableMap(map);
    }

    private OrderStateMachine() {
    }

    public static boolean allows(OrderStatus from, OrderEvent event) {
        return ALLOWED.getOrDefault(from, Set.of()).contains(event);
    }

    /**
     * 校验迁移合法性，非法时抛出 30003（订单状态不允许该操作）。
     */
    public static void requireAllowed(OrderStatus from, OrderEvent event) {
        if (!allows(from, event)) {
            throw new DomainException(ErrorCodes.ORDER_STATE_ILLEGAL,
                "当前状态 " + from + " 不允许事件 " + event + "（状态只能沿箭头方向迁移）");
        }
    }

    /** 用于自检与文档生成：某状态下的全部合法事件。 */
    public static Set<OrderEvent> allowedEvents(OrderStatus from) {
        return ALLOWED.getOrDefault(from, Set.of());
    }
}
