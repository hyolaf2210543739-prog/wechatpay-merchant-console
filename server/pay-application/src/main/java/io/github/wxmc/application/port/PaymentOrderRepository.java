package io.github.wxmc.application.port;

import io.github.wxmc.domain.order.OrderStateTransition;
import io.github.wxmc.domain.order.OrderStatus;
import io.github.wxmc.domain.order.PaymentOrder;
import java.time.Instant;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;

/**
 * 支付单仓储端口。所有实现必须保证：
 * <ul>
 *   <li>{@code out_trade_no} 唯一索引存在（四道闸之第一道）；</li>
 *   <li>状态更新走乐观锁（version）并同步写 {@code order_state_log}；</li>
 *   <li>查询一律带数据范围条件，不接受"查全表再过滤"。</li>
 * </ul>
 */
public interface PaymentOrderRepository {

    /**
     * 新建；违反唯一索引时抛 {@code ORDER_DUPLICATED}。
     *
     * @return 自增主键（调用方需要它写状态流水与关联退款单）
     */
    long insert(PaymentOrder order);

    /** 按状态机迁移结果更新（乐观锁）；返回是否命中。 */
    boolean update(PaymentOrder order);

    /** 按主键读取（不加锁，只读场景）。 */
    Optional<PaymentOrder> findById(long id);

    /** 加行锁读取（退款/人工改单必须用它，避免并发超额退款）。 */
    Optional<PaymentOrder> findByIdForUpdate(long id);

    Optional<PaymentOrder> findByOutTradeNo(String outTradeNo);

    /** 追加状态迁移日志（含来源，便于 13.6 溯源）。 */
    void appendStateLog(OrderStateTransition transition);

    /**
     * 追加状态迁移日志并记录操作人与链路。
     *
     * <p>默认实现退化为 {@link #appendStateLog(OrderStateTransition)}，
     * 保证适配层可以渐进实现；生产实现应覆盖它，否则人工改单只能靠 audit_log 追溯。</p>
     */
    default void appendStateLog(OrderStateTransition transition, String operatorId, String traceId) {
        appendStateLog(transition);
    }

    /**
     * 查询状态时间线（按 id 升序）。
     *
     * <p>默认返回空，适配层应实现——订单详情页要能回答"每次变更由什么触发"（企划书 13.6）。</p>
     */
    default List<OrderStateTransition> findStateLogs(long orderId) {
        return List.of();
    }

    /** 主动查单补偿候选：PAYING 且创建时间早于阈值。 */
    List<PaymentOrder> findStuckPaying(Instant before, int limit);

    /** 超时关单候选：非终态且已过期。 */
    List<PaymentOrder> findExpiredUnpaid(Instant now, int limit);

    /** 游标分页查询（cursor 为上一页最后一条的 ID 或复合游标）。 */
    CursorPage<PaymentOrder> search(OrderQuery query);

    /** 对账用：按单号升序流式返回某日已收款订单快照。 */
    Iterator<PaymentOrder> streamPaidOrdersOfDay(long merchantId, Instant dayStart, Instant dayEnd);

    /** 报表用：按状态与时间窗口聚合。 */
    List<OrderAggregateRow> aggregateByMerchant(Instant fromInclusive, Instant toExclusive,
                                                Collection<Long> merchantIds);

    long countByStatus(OrderStatus status, Instant fromInclusive, Instant toExclusive);

    /**
     * 报表聚合行（SQL 侧已完成 GROUP BY，应用层只做口径计算）。
     */
    record OrderAggregateRow(long merchantId, Long storeId, OrderStatus status,
                             long orderCount, long amountSum, long feeSum) {
    }

    /**
     * 查询条件。{@code merchantIds} 为空表示"无可见范围"，即返回空结果；
     * {@code allMerchants=true} 才表示全公司可见（与 DataScope.ALL 对应）。
     */
    record OrderQuery(
        boolean allMerchants,
        List<Long> merchantIds,
        List<Long> storeIds,
        List<OrderStatus> statuses,
        Instant createdFrom,
        Instant createdTo,
        String outTradeNo,
        String transactionId,
        String cursor,
        int limit
    ) {
    }
}
