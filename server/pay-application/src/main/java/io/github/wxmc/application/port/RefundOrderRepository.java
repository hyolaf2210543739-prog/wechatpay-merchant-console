package io.github.wxmc.application.port;

import io.github.wxmc.domain.refund.RefundOrder;
import io.github.wxmc.domain.refund.RefundStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 退款单仓储端口。
 */
public interface RefundOrderRepository {

    /** @return 自增主键 */
    long insert(RefundOrder refund);

    boolean update(RefundOrder refund);

    Optional<RefundOrder> findById(long id);

    Optional<RefundOrder> findByIdForUpdate(long id);

    Optional<RefundOrder> findByOutRefundNo(String outRefundNo);

    /** 同一支付单下未终结的退款单（用于扣除在途金额，防止并发超额退款）。 */
    List<RefundOrder> findInFlightByPaymentOrderId(long paymentOrderId);

    /** 待提交渠道的退款单（人工复核通过后补偿提交）。 */
    List<RefundOrder> findPendingSubmit(int limit);

    /** 处理中需要主动查询的退款单。 */
    List<RefundOrder> findStuckProcessing(Instant before, int limit);

    CursorPage<RefundOrder> search(RefundQuery query);

    /** 风控：统计操作人在窗口内的退款笔数与总额。 */
    RefundStat statByOperator(String operatorId, Instant fromInclusive, Instant toExclusive);

    /** 风控：统计同一支付单在窗口内的退款笔数。 */
    long countByPaymentOrder(long paymentOrderId, Instant fromInclusive, Instant toExclusive);

    long countByStatus(RefundStatus status, Instant fromInclusive, Instant toExclusive);

    /**
     * 报表用：按 (商户, 门店) 聚合成功退款。
     *
     * <p>退款金额必须来自退款单，而不是"订单累计退款字段的当日差值"——
     * 后者在跨日退款、部分退款多次的情况下会算错，而报表口径一旦错就等于全错（企划书 13.7）。</p>
     */
    List<RefundAggregateRow> aggregateSuccessByMerchant(Instant fromInclusive, Instant toExclusive,
                                                        List<Long> merchantIds);

    /**
     * 退款聚合行。
     */
    record RefundAggregateRow(long merchantId, Long storeId, long refundCount, long amountSum) {
    }

    /**
     * 风控统计结果。
     */
    record RefundStat(long count, long amountSum) {
    }

    /**
     * 退款查询条件。
     */
    record RefundQuery(
        boolean allMerchants,
        List<Long> merchantIds,
        List<RefundStatus> statuses,
        Instant createdFrom,
        Instant createdTo,
        String outRefundNo,
        String outTradeNo,
        String cursor,
        int limit
    ) {
    }
}
