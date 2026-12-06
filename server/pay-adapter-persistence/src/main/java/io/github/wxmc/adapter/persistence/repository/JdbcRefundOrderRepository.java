package io.github.wxmc.adapter.persistence.repository;

import io.github.wxmc.adapter.persistence.support.CursorCodec;
import io.github.wxmc.adapter.persistence.support.SqlWhere;
import io.github.wxmc.adapter.persistence.support.UtcTimes;
import io.github.wxmc.application.port.CursorPage;
import io.github.wxmc.application.port.RefundOrderRepository;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.refund.RefundOrder;
import io.github.wxmc.domain.refund.RefundStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

/**
 * {@code refund_order} 的 JDBC 实现。
 *
 * <p><b>为什么退款单的 {@code merchant_id}/{@code store_id} 要回查支付单</b>：
 * 退款聚合本身不持有商户归属（它只关心金额与渠道单号），但报表与数据权限需要
 * 按商户/门店过滤 {@code refund_order}。让应用层传进来会有"传错商户"的风险，
 * 因此这里在插入时用支付单的真实归属回填——归属只有一个真值来源。</p>
 *
 * <p><b>为什么在途退款要单独查</b>：可退余额 = 已付 − 已成功退款，但在途
 * （CREATED/PROCESSING）的退款还没从已付里扣掉。并发发起两笔退款时，
 * 只有把在途金额也算进去才拦得住超额退款（企划书 12.5 行锁 + 在途扣减）。</p>
 */
@Repository
public class JdbcRefundOrderRepository extends AbstractJdbcRepository implements RefundOrderRepository {

    private static final String COLUMNS = "id, tenant_id, out_refund_no, payment_order_id, out_trade_no, merchant_id, "
        + "store_id, amount, status, channel_refund_id, reason, operator_id, requires_approval, approved_by, "
        + "approved_at, failure_code, finished_at, version, created_at";

    private static final String INSERT_SQL = "INSERT INTO refund_order (tenant_id, out_refund_no, payment_order_id, "
        + "out_trade_no, merchant_id, store_id, amount, status, channel_refund_id, reason, operator_id, "
        + "requires_approval, approved_by, approved_at, failure_code, finished_at, version, created_at, updated_at) "
        + "VALUES (:tenantId, :outRefundNo, :paymentOrderId, :outTradeNo, :merchantId, :storeId, :amount, :status, "
        + ":channelRefundId, :reason, :operatorId, :requiresApproval, :approvedBy, :approvedAt, :failureCode, "
        + ":finishedAt, :version, :createdAt, :updatedAt)";

    /**
     * 乐观锁更新。
     *
     * <p>必须紧跟一次成功的领域迁移调用（如 {@code markSuccess}）。
     * 若领域方法因幂等命中而没有自增 version，本方法会返回 false —— 这是正确语义：
     * 没有状态变化就不该有 UPDATE，调用方也不该把它当成错误。</p>
     */
    private static final String UPDATE_SQL = "UPDATE refund_order SET status = :status, "
        + "channel_refund_id = :channelRefundId, failure_code = :failureCode, finished_at = :finishedAt, "
        + "approved_by = :approvedBy, approved_at = :approvedAt, version = version + 1, updated_at = :updatedAt "
        + "WHERE id = :id AND version = :expectedVersion";

    public JdbcRefundOrderRepository(DataSource dataSource, Clock clock) {
        super(dataSource, clock);
    }

    @Override
    public long insert(RefundOrder refund) {
        OrderScope scope = loadOrderScope(refund.paymentOrderId());
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("tenantId", refund.tenantId())
            .addValue("outRefundNo", refund.outRefundNo())
            .addValue("paymentOrderId", refund.paymentOrderId())
            .addValue("outTradeNo", refund.outTradeNo())
            .addValue("merchantId", scope.merchantId())
            .addValue("storeId", scope.storeId())
            .addValue("amount", refund.amount().cents())
            .addValue("status", refund.status().name())
            .addValue("channelRefundId", refund.channelRefundId())
            .addValue("reason", truncate(refund.reason(), 128))
            .addValue("operatorId", truncate(refund.operatorId(), 64))
            .addValue("requiresApproval", refund.requiresApproval() ? 1 : 0)
            .addValue("approvedBy", refund.approvedBy())
            .addValue("approvedAt", UtcTimes.toDb(refund.approvedAt()))
            .addValue("failureCode", refund.failureCode())
            .addValue("finishedAt", UtcTimes.toDb(refund.finishedAt()))
            .addValue("version", refund.version())
            .addValue("createdAt", UtcTimes.toDb(refund.createdAt()))
            .addValue("updatedAt", UtcTimes.toDb(now()));
        KeyHolder keyHolder = new GeneratedKeyHolder();
        try {
            namedJdbc.update(INSERT_SQL, params, keyHolder, new String[] {"id"});
        } catch (DuplicateKeyException ex) {
            throw new DomainException(ErrorCodes.REFUND_DUPLICATED, "商户退款单号已存在: " + refund.outRefundNo());
        }
        long id = requireGeneratedId(keyHolder);
        refund.assignId(id);
        return id;
    }

    @Override
    public boolean update(RefundOrder refund) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("id", refund.id())
            .addValue("expectedVersion", storedVersionFor(refund.version()))
            .addValue("status", refund.status().name())
            .addValue("channelRefundId", refund.channelRefundId())
            .addValue("failureCode", refund.failureCode())
            .addValue("finishedAt", UtcTimes.toDb(refund.finishedAt()))
            .addValue("approvedBy", refund.approvedBy())
            .addValue("approvedAt", UtcTimes.toDb(refund.approvedAt()))
            .addValue("updatedAt", UtcTimes.toDb(now()));
        return namedJdbc.update(UPDATE_SQL, params) > 0;
    }

    @Override
    public Optional<RefundOrder> findById(long id) {
        List<RefundOrder> rows = jdbc.query("SELECT " + COLUMNS + " FROM refund_order WHERE id = ?",
            this::mapRow, id);
        return rows.stream().findFirst();
    }

    @Override
    public Optional<RefundOrder> findByIdForUpdate(long id) {
        List<RefundOrder> rows = jdbc.query(
            "SELECT " + COLUMNS + " FROM refund_order WHERE id = ? FOR UPDATE", this::mapRow, id);
        return rows.stream().findFirst();
    }

    @Override
    public Optional<RefundOrder> findByOutRefundNo(String outRefundNo) {
        List<RefundOrder> rows = jdbc.query("SELECT " + COLUMNS + " FROM refund_order WHERE out_refund_no = ?",
            this::mapRow, outRefundNo);
        return rows.stream().findFirst();
    }

    @Override
    public List<RefundOrder> findInFlightByPaymentOrderId(long paymentOrderId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM refund_order WHERE payment_order_id = ? "
                + "AND status IN (?, ?) ORDER BY id ASC",
            this::mapRow, paymentOrderId, RefundStatus.CREATED.name(), RefundStatus.PROCESSING.name());
    }

    @Override
    public List<RefundOrder> findPendingSubmit(int limit) {
        // 待提交 = 还在 CREATED，且"无需复核"或"已复核通过"
        return jdbc.query("SELECT " + COLUMNS + " FROM refund_order WHERE status = ? "
                + "AND (requires_approval = 0 OR approved_by IS NOT NULL) ORDER BY created_at ASC, id ASC LIMIT ?",
            this::mapRow, RefundStatus.CREATED.name(), normalizeLimit(limit, 500));
    }

    @Override
    public List<RefundOrder> findStuckProcessing(Instant before, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM refund_order WHERE status = ? AND updated_at < ? "
                + "ORDER BY updated_at ASC LIMIT ?",
            this::mapRow, RefundStatus.PROCESSING.name(), UtcTimes.toDb(before), normalizeLimit(limit, 500));
    }

    @Override
    public CursorPage<RefundOrder> search(RefundQuery query) {
        Objects.requireNonNull(query, "query");
        if (!query.allMerchants() && (query.merchantIds() == null || query.merchantIds().isEmpty())) {
            return CursorPage.empty();
        }
        int limit = CursorCodec.normalizeLimit(query.limit());
        SqlWhere where = SqlWhere.create()
            .andEnumIn("status", "statuses", query.statuses())
            .andAtLeast("created_at", "createdFrom", UtcTimes.toDb(query.createdFrom()))
            .andBefore("created_at", "createdTo", UtcTimes.toDb(query.createdTo()))
            .andEq("out_refund_no", "outRefundNo", blankToNull(query.outRefundNo()))
            .andEq("out_trade_no", "outTradeNo", blankToNull(query.outTradeNo()))
            .andBefore("id", "cursorId", CursorCodec.decode(query.cursor()));
        if (!query.allMerchants()) {
            where.andIn("merchant_id", "merchantIds", query.merchantIds());
        }
        where.params().addValue("limit", limit + 1);
        List<RefundOrder> rows = namedJdbc.query(
            "SELECT " + COLUMNS + " FROM refund_order" + where.sql() + " ORDER BY id DESC LIMIT :limit",
            where.params(), this::mapRow);
        return CursorCodec.page(rows, limit, RefundOrder::id);
    }

    @Override
    public RefundStat statByOperator(String operatorId, Instant fromInclusive, Instant toExclusive) {
        return jdbc.queryForObject("SELECT COUNT(*) AS cnt, COALESCE(SUM(amount), 0) AS total "
                + "FROM refund_order WHERE operator_id = ? AND created_at >= ? AND created_at < ?",
            (rs, rowNum) -> new RefundStat(rs.getLong("cnt"), rs.getLong("total")),
            blankToNull(operatorId), UtcTimes.toDb(fromInclusive), UtcTimes.toDb(toExclusive));
    }

    @Override
    public long countByPaymentOrder(long paymentOrderId, Instant fromInclusive, Instant toExclusive) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM refund_order WHERE payment_order_id = ? "
                + "AND created_at >= ? AND created_at < ?", Long.class,
            paymentOrderId, UtcTimes.toDb(fromInclusive), UtcTimes.toDb(toExclusive));
        return count == null ? 0L : count;
    }

    @Override
    public List<RefundAggregateRow> aggregateSuccessByMerchant(Instant fromInclusive, Instant toExclusive,
                                                               List<Long> merchantIds) {
        if (merchantIds == null || merchantIds.isEmpty()) {
            return List.of();
        }
        // 只用 SUCCESS 的单据：失败/在途退款没有真实资金流出，进报表会虚增退款额
        SqlWhere where = SqlWhere.create()
            .andIn("merchant_id", "merchantIds", merchantIds)
            .andEq("status", "status", RefundStatus.SUCCESS.name())
            .andAtLeast("finished_at", "fromTime", UtcTimes.toDb(fromInclusive))
            .andBefore("finished_at", "toTime", UtcTimes.toDb(toExclusive));
        return namedJdbc.query("SELECT merchant_id, store_id, COUNT(*) AS refund_count, "
                + "COALESCE(SUM(amount), 0) AS amount_sum FROM refund_order" + where.sql()
                + " GROUP BY merchant_id, store_id",
            where.params(), (rs, rowNum) -> new RefundAggregateRow(
                rs.getLong("merchant_id"),
                UtcTimes.readNullableLong(rs, "store_id"),
                rs.getLong("refund_count"),
                rs.getLong("amount_sum")));
    }

    @Override
    public long countByStatus(RefundStatus status, Instant fromInclusive, Instant toExclusive) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM refund_order WHERE status = ? "
                + "AND created_at >= ? AND created_at < ?", Long.class,
            status.name(), UtcTimes.toDb(fromInclusive), UtcTimes.toDb(toExclusive));
        return count == null ? 0L : count;
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    private RefundOrder mapRow(ResultSet rs, int rowNum) throws SQLException {
        return RefundOrder.builder()
            .id(rs.getLong("id"))
            .tenantId(rs.getString("tenant_id"))
            .outRefundNo(rs.getString("out_refund_no"))
            .paymentOrderId(rs.getLong("payment_order_id"))
            .outTradeNo(rs.getString("out_trade_no"))
            .amount(Money.ofCents(rs.getLong("amount")))
            .status(RefundStatus.valueOf(rs.getString("status")))
            .channelRefundId(rs.getString("channel_refund_id"))
            .reason(rs.getString("reason"))
            .operatorId(rs.getString("operator_id"))
            .requiresApproval(rs.getBoolean("requires_approval"))
            .approvedBy(rs.getString("approved_by"))
            .approvedAt(UtcTimes.readInstant(rs, "approved_at"))
            .failureCode(rs.getString("failure_code"))
            .finishedAt(UtcTimes.readInstant(rs, "finished_at"))
            .version(rs.getInt("version"))
            .createdAt(UtcTimes.readInstant(rs, "created_at"))
            .build();
    }

    /**
     * 从支付单读取商户/门店归属（退款单自己的归属由支付单唯一决定）。
     *
     * @throws DomainException 支付单不存在——退款单不允许挂在不存在的订单上
     */
    private OrderScope loadOrderScope(long paymentOrderId) {
        List<Long> merchants = jdbc.queryForList("SELECT merchant_id FROM payment_order WHERE id = ?",
            Long.class, paymentOrderId);
        if (merchants.isEmpty() || merchants.get(0) == null) {
            throw new DomainException(ErrorCodes.ORDER_NOT_FOUND, "退款单关联的支付单不存在: " + paymentOrderId);
        }
        List<Long> stores = jdbc.queryForList("SELECT store_id FROM payment_order WHERE id = ?",
            Long.class, paymentOrderId);
        return new OrderScope(merchants.get(0), stores.isEmpty() ? null : stores.get(0));
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** 支付单的归属信息（退款单继承它）。 */
    private record OrderScope(long merchantId, Long storeId) {
    }
}
