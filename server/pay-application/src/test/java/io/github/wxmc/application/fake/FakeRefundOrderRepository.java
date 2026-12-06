package io.github.wxmc.application.fake;

import io.github.wxmc.application.port.CursorPage;
import io.github.wxmc.application.port.RefundOrderRepository;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.refund.RefundOrder;
import io.github.wxmc.domain.refund.RefundStatus;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 内存退款单仓储。
 *
 * <p>两个语义决定了退款金额会不会被多退：{@code findInFlightByPaymentOrderId} 必须把
 * CREATED 与 PROCESSING 都算在途；乐观锁没命中时必须返回 {@code false}。</p>
 */
public final class FakeRefundOrderRepository implements RefundOrderRepository {

    private final Map<Long, RefundOrder> byId = new LinkedHashMap<>();
    private final Map<String, Long> idByOutRefundNo = new LinkedHashMap<>();
    private final List<RefundAggregateRow> aggregateOverride = new ArrayList<>();
    private final List<RefundAggregateRow> aggregateResult = new ArrayList<>();
    private final CallLog log;
    private long sequence;
    /** 注入临时故障：验证"非状态机拒绝的异常必须保持 PENDING 等重试"。 */
    public RuntimeException findError;

    public FakeRefundOrderRepository() {
        this(new CallLog());
    }

    public FakeRefundOrderRepository(CallLog log) {
        this.log = log;
    }

    public CallLog log() {
        return log;
    }

    @Override
    public long insert(RefundOrder refund) {
        if (idByOutRefundNo.containsKey(refund.outRefundNo())) {
            throw new DomainException(ErrorCodes.REFUND_DUPLICATED, "out_refund_no 已存在: " + refund.outRefundNo());
        }
        long id = refund.id() != 0 ? refund.id() : ++sequence;
        if (refund.id() == 0) {
            refund.assignId(id);
        }
        sequence = Math.max(sequence, id);
        byId.put(id, copy(refund));
        idByOutRefundNo.put(refund.outRefundNo(), id);
        log.record("refund.insert:" + refund.outRefundNo());
        return id;
    }

    @Override
    public boolean update(RefundOrder refund) {
        RefundOrder stored = byId.get(refund.id());
        if (stored == null || refund.version() != stored.version() + 1) {
            if (stored != null) {
                log.record("refund.update.rejected:" + refund.outRefundNo());
            }
            return false;
        }
        byId.put(refund.id(), copy(refund));
        log.record("refund.update:" + refund.status().name());
        return true;
    }

    @Override
    public Optional<RefundOrder> findById(long id) {
        return Optional.ofNullable(byId.get(id)).map(FakeRefundOrderRepository::copy);
    }

    @Override
    public Optional<RefundOrder> findByIdForUpdate(long id) {
        log.record("refund.findForUpdate:" + id);
        return findById(id);
    }

    @Override
    public Optional<RefundOrder> findByOutRefundNo(String outRefundNo) {
        if (findError != null) {
            throw findError;
        }
        Long id = idByOutRefundNo.get(outRefundNo);
        return id == null ? Optional.empty() : findById(id);
    }

    @Override
    public List<RefundOrder> findInFlightByPaymentOrderId(long paymentOrderId) {
        return snapshot().stream()
            .filter(refund -> refund.paymentOrderId() == paymentOrderId)
            .filter(refund -> refund.status() == RefundStatus.CREATED || refund.status() == RefundStatus.PROCESSING)
            .toList();
    }

    @Override
    public List<RefundOrder> findPendingSubmit(int limit) {
        return snapshot().stream()
            .filter(refund -> refund.status() == RefundStatus.CREATED)
            .limit(limit)
            .toList();
    }

    @Override
    public List<RefundOrder> findStuckProcessing(Instant before, int limit) {
        return snapshot().stream()
            .filter(refund -> refund.status() == RefundStatus.PROCESSING)
            .filter(refund -> refund.createdAt().isBefore(before))
            .limit(limit)
            .toList();
    }

    @Override
    public CursorPage<RefundOrder> search(RefundQuery query) {
        // 退款单本身不带商户号，数据范围过滤由 SQL join 完成；此处只按状态/单号筛选即可
        List<RefundOrder> matched = snapshot().stream()
            .filter(refund -> query.statuses() == null || query.statuses().isEmpty()
                || query.statuses().contains(refund.status()))
            .filter(refund -> query.outRefundNo() == null || query.outRefundNo().equals(refund.outRefundNo()))
            .filter(refund -> query.outTradeNo() == null || query.outTradeNo().equals(refund.outTradeNo()))
            .limit(query.limit() <= 0 ? 20 : query.limit())
            .toList();
        return new CursorPage<>(matched, null);
    }

    @Override
    public RefundStat statByOperator(String operatorId, Instant fromInclusive, Instant toExclusive) {
        long count = 0;
        long amountSum = 0;
        for (RefundOrder refund : snapshot()) {
            if (!operatorId.equals(refund.operatorId())) {
                continue;
            }
            if (refund.createdAt().isBefore(fromInclusive) || !refund.createdAt().isBefore(toExclusive)) {
                continue;
            }
            count++;
            amountSum += refund.amount().cents();
        }
        return new RefundStat(count, amountSum);
    }

    @Override
    public long countByPaymentOrder(long paymentOrderId, Instant fromInclusive, Instant toExclusive) {
        return snapshot().stream()
            .filter(refund -> refund.paymentOrderId() == paymentOrderId)
            .filter(refund -> !refund.createdAt().isBefore(fromInclusive))
            .filter(refund -> refund.createdAt().isBefore(toExclusive))
            .count();
    }

    @Override
    public long countByStatus(RefundStatus status, Instant fromInclusive, Instant toExclusive) {
        return snapshot().stream()
            .filter(refund -> refund.status() == status)
            .filter(refund -> !refund.createdAt().isBefore(fromInclusive))
            .filter(refund -> refund.createdAt().isBefore(toExclusive))
            .count();
    }

    @Override
    public List<RefundAggregateRow> aggregateSuccessByMerchant(Instant fromInclusive, Instant toExclusive,
                                                               List<Long> merchantIds) {
        if (!aggregateOverride.isEmpty()) {
            return List.copyOf(aggregateOverride);
        }
        return List.copyOf(aggregateResult);
    }

    /** 报表测试用：直接给出退款聚合结果（退款金额只来自退款单，企划书 13.7）。 */
    public void overrideSuccessAggregate(List<RefundAggregateRow> rows) {
        aggregateOverride.clear();
        aggregateOverride.addAll(rows);
    }

    public int size() {
        return byId.size();
    }

    public List<RefundOrder> all() {
        return snapshot();
    }

    private List<RefundOrder> snapshot() {
        return byId.values().stream().map(FakeRefundOrderRepository::copy).toList();
    }

    private static RefundOrder copy(RefundOrder refund) {
        return RefundOrder.builder()
            .id(refund.id())
            .outRefundNo(refund.outRefundNo())
            .paymentOrderId(refund.paymentOrderId())
            .outTradeNo(refund.outTradeNo())
            .tenantId(refund.tenantId())
            .amount(refund.amount())
            .reason(refund.reason())
            .operatorId(refund.operatorId())
            .createdAt(refund.createdAt())
            .requiresApproval(refund.requiresApproval())
            .approvedBy(refund.approvedBy())
            .approvedAt(refund.approvedAt())
            .status(refund.status())
            .channelRefundId(refund.channelRefundId())
            .failureCode(refund.failureCode())
            .finishedAt(refund.finishedAt())
            .version(refund.version())
            .build();
    }
}
