package io.github.wxmc.application.fake;

import io.github.wxmc.application.port.CursorPage;
import io.github.wxmc.application.port.PaymentOrderRepository;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.order.OrderStateTransition;
import io.github.wxmc.domain.order.OrderStatus;
import io.github.wxmc.domain.order.PaymentOrder;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 内存支付单仓储，忠实实现端口契约里三条与资金安全相关的语义：
 *
 * <ol>
 *   <li>{@code out_trade_no} 唯一索引 —— 重复建单必须抛 30002（四道闸第一道）；</li>
 *   <li>乐观锁 —— 版本不是"上一版 + 1"时返回 {@code false}，绝不覆盖；</li>
 *   <li>状态流水 —— 每次 {@code appendStateLog} 都留痕，供 13.6 溯源断言。</li>
 * </ol>
 *
 * <p>内部保存的是<b>副本</b>：服务层拿到对象后即使忘了调用 {@code update}，
 * 也不会把状态悄悄写进仓储——否则"状态确实落库了"这类测试会假绿。</p>
 */
public final class FakePaymentOrderRepository implements PaymentOrderRepository {

    private final Map<Long, PaymentOrder> byId = new LinkedHashMap<>();
    private final Map<String, Long> idByOutTradeNo = new LinkedHashMap<>();
    private final Map<Long, List<OrderStateTransition>> stateLogs = new LinkedHashMap<>();
    private final CallLog log;
    private long sequence;
    private boolean updateRejected;

    public FakePaymentOrderRepository() {
        this(new CallLog());
    }

    public FakePaymentOrderRepository(CallLog log) {
        this.log = log;
    }

    public CallLog log() {
        return log;
    }

    @Override
    public long insert(PaymentOrder order) {
        if (idByOutTradeNo.containsKey(order.outTradeNo())) {
            throw new DomainException(ErrorCodes.ORDER_DUPLICATED, "out_trade_no 已存在: " + order.outTradeNo());
        }
        long id = order.id() != 0 ? order.id() : ++sequence;
        if (order.id() == 0) {
            order.assignId(id);
        }
        sequence = Math.max(sequence, id);
        byId.put(id, copy(order));
        idByOutTradeNo.put(order.outTradeNo(), id);
        log.record("order.insert:" + order.outTradeNo());
        return id;
    }

    @Override
    public boolean update(PaymentOrder order) {
        PaymentOrder stored = byId.get(order.id());
        if (stored == null) {
            updateRejected = true;
            return false;
        }
        if (order.version() != stored.version() + 1) {
            // 生产实现的 WHERE version = :expected 在这里命不中：并发写必须让调用方重试
            updateRejected = true;
            log.record("order.update.rejected:" + order.outTradeNo());
            return false;
        }
        byId.put(order.id(), copy(order));
        log.record("order.update:" + order.status().name());
        return true;
    }

    @Override
    public Optional<PaymentOrder> findById(long id) {
        return Optional.ofNullable(byId.get(id)).map(FakePaymentOrderRepository::copy);
    }

    @Override
    public Optional<PaymentOrder> findByIdForUpdate(long id) {
        log.record("order.findForUpdate:" + id);
        return findById(id);
    }

    @Override
    public Optional<PaymentOrder> findByOutTradeNo(String outTradeNo) {
        Long id = idByOutTradeNo.get(outTradeNo);
        return id == null ? Optional.empty() : findById(id);
    }

    @Override
    public void appendStateLog(OrderStateTransition transition) {
        appendStateLog(transition, null, null);
    }

    @Override
    public void appendStateLog(OrderStateTransition transition, String operatorId, String traceId) {
        stateLogs.computeIfAbsent(transition.orderId(), key -> new ArrayList<>()).add(transition);
        log.record("order.stateLog:" + transition.from() + "->" + transition.to() + ":" + transition.source());
    }

    @Override
    public List<OrderStateTransition> findStateLogs(long orderId) {
        return List.copyOf(stateLogs.getOrDefault(orderId, List.of()));
    }

    @Override
    public List<PaymentOrder> findStuckPaying(Instant before, int limit) {
        return snapshot().stream()
            .filter(order -> order.status() == OrderStatus.PAYING)
            .filter(order -> order.createdAt().isBefore(before))
            .limit(limit)
            .toList();
    }

    @Override
    public List<PaymentOrder> findExpiredUnpaid(Instant now, int limit) {
        return snapshot().stream()
            .filter(order -> !order.status().isTerminal())
            .filter(order -> order.expireAt() != null && !order.expireAt().isAfter(now))
            .limit(limit)
            .toList();
    }

    @Override
    public CursorPage<PaymentOrder> search(OrderQuery query) {
        List<PaymentOrder> matched = snapshot().stream()
            .filter(order -> query.allMerchants() || query.merchantIds().contains(order.merchantId()))
            .filter(order -> query.statuses() == null || query.statuses().isEmpty()
                || query.statuses().contains(order.status()))
            .filter(order -> query.storeIds() == null || query.storeIds().isEmpty()
                || query.storeIds().contains(order.storeId()))
            .filter(order -> query.outTradeNo() == null || query.outTradeNo().equals(order.outTradeNo()))
            .filter(order -> query.transactionId() == null || query.transactionId().equals(order.transactionId()))
            .filter(order -> query.createdFrom() == null || !order.createdAt().isBefore(query.createdFrom()))
            .filter(order -> query.createdTo() == null || order.createdAt().isBefore(query.createdTo()))
            .limit(query.limit() <= 0 ? 20 : query.limit())
            .toList();
        return new CursorPage<>(matched, null);
    }

    /**
     * 报表口径取数：<b>按 {@code paid_at} 落在当日</b>，且包含"已支付但随后退款/已全退"的订单。
     *
     * <p>按 {@code created_at} + 当前状态 PAID 过滤会把"当日支付当日全额退款"的订单漏掉，
     * 结果是退款率 > 100%、实收为负（企划书 13.7）。</p>
     */
    @Override
    public Iterator<PaymentOrder> streamPaidOrdersOfDay(long merchantId, Instant dayStart, Instant dayEnd) {
        return snapshot().stream()
            .filter(order -> order.merchantId() == merchantId)
            .filter(order -> order.status().isPaidLike())
            .filter(order -> order.paidAt() != null)
            .filter(order -> !order.paidAt().isBefore(dayStart) && order.paidAt().isBefore(dayEnd))
            .sorted(Comparator.comparingLong(PaymentOrder::id))
            .iterator();
    }

    @Override
    public List<OrderAggregateRow> aggregateByMerchant(Instant fromInclusive, Instant toExclusive,
                                                       Collection<Long> merchantIds) {
        if (!aggregateOverride.isEmpty()) {
            // 报表口径测试需要精确控制聚合数字；Fake 不必重写一遍 SQL 的 GROUP BY
            return List.copyOf(aggregateOverride);
        }
        Map<String, AggregateAccumulator> grouped = new LinkedHashMap<>();
        for (PaymentOrder order : snapshot()) {
            if (!merchantIds.contains(order.merchantId())) {
                continue;
            }
            if (order.createdAt().isBefore(fromInclusive) || !order.createdAt().isBefore(toExclusive)) {
                continue;
            }
            String key = order.merchantId() + ":" + order.storeId() + ":" + order.status();
            grouped.computeIfAbsent(key, ignored -> new AggregateAccumulator(order.merchantId(), order.storeId(),
                order.status())).add(order);
        }
        List<OrderAggregateRow> rows = new ArrayList<>();
        grouped.values().forEach(accumulator -> rows.add(accumulator.toRow()));
        return rows;
    }

    private final List<OrderAggregateRow> aggregateOverride = new ArrayList<>();

    /** 报表测试用：直接给出 SQL 侧的聚合结果，避免在 Fake 里重写一遍 GROUP BY。 */
    public void overrideAggregate(List<OrderAggregateRow> rows) {
        aggregateOverride.clear();
        aggregateOverride.addAll(rows);
    }

    private static final class AggregateAccumulator {

        private final long merchantId;
        private final Long storeId;
        private final OrderStatus status;
        private long orderCount;
        private long amountSum;
        private long feeSum;

        AggregateAccumulator(long merchantId, Long storeId, OrderStatus status) {
            this.merchantId = merchantId;
            this.storeId = storeId;
            this.status = status;
        }

        void add(PaymentOrder order) {
            orderCount++;
            amountSum += order.amount().cents();
            feeSum += order.feeAmount().cents();
        }

        OrderAggregateRow toRow() {
            return new OrderAggregateRow(merchantId, storeId, status, orderCount, amountSum, feeSum);
        }
    }

    @Override
    public long countByStatus(OrderStatus status, Instant fromInclusive, Instant toExclusive) {
        return snapshot().stream()
            .filter(order -> order.status() == status)
            .filter(order -> !order.createdAt().isBefore(fromInclusive) && order.createdAt().isBefore(toExclusive))
            .count();
    }

    /** 人为把仓储里的版本推高，模拟"另一个事务已经改过这张单"。 */
    public void forceStoredVersion(long id, int version) {
        PaymentOrder stored = byId.get(id);
        if (stored == null) {
            throw new IllegalStateException("订单不存在: " + id);
        }
        PaymentOrder bumped = copy(stored);
        byId.put(id, rebuild(bumped, version));
    }

    public boolean lastUpdateRejected() {
        return updateRejected;
    }

    public int size() {
        return byId.size();
    }

    public Optional<PaymentOrder> stored(String outTradeNo) {
        return findByOutTradeNo(outTradeNo);
    }

    private List<PaymentOrder> snapshot() {
        return byId.values().stream().map(FakePaymentOrderRepository::copy).toList();
    }

    private static PaymentOrder rebuild(PaymentOrder order, int version) {
        return baseBuilder(order).version(version).build();
    }

    private static PaymentOrder copy(PaymentOrder order) {
        return baseBuilder(order).build();
    }

    private static PaymentOrder.Builder baseBuilder(PaymentOrder order) {
        return PaymentOrder.builder()
            .id(order.id())
            .outTradeNo(order.outTradeNo())
            .merchantId(order.merchantId())
            .storeId(order.storeId())
            .appId(order.appId())
            .subAppId(order.subAppId())
            .tenantId(order.tenantId())
            .channel(order.channel())
            .payMethod(order.payMethod())
            .amount(order.amount())
            .feeRateBp(order.feeRateBp())
            .description(order.description())
            .payerOpenId(order.payerOpenId())
            .attach(order.attach())
            .createdAt(order.createdAt())
            .expireAt(order.expireAt())
            .status(order.status())
            .paidAmount(order.paidAmount())
            .refundedAmount(order.refundedAmount())
            .transactionId(order.transactionId())
            .prepayId(order.prepayId())
            .paidAt(order.paidAt())
            .closedAt(order.closedAt())
            .closeReason(order.closeReason())
            .version(order.version());
    }
}
