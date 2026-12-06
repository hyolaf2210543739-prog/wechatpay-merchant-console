package io.github.wxmc.adapter.persistence.repository;

import io.github.wxmc.adapter.persistence.support.CursorCodec;
import io.github.wxmc.adapter.persistence.support.KeysetBatchIterator;
import io.github.wxmc.adapter.persistence.support.SealedSecretCodec;
import io.github.wxmc.adapter.persistence.support.SqlWhere;
import io.github.wxmc.adapter.persistence.support.UtcTimes;
import io.github.wxmc.application.port.CursorPage;
import io.github.wxmc.application.port.PaymentOrderRepository;
import io.github.wxmc.application.port.SecretCipher;
import io.github.wxmc.domain.channel.ChannelType;
import io.github.wxmc.domain.channel.PayMethod;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.OrderEvent;
import io.github.wxmc.domain.order.OrderSource;
import io.github.wxmc.domain.order.OrderStateTransition;
import io.github.wxmc.domain.order.OrderStatus;
import io.github.wxmc.domain.order.PaymentOrder;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.Iterator;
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
 * {@code payment_order} 的 JDBC 实现。
 *
 * <p><b>为什么金额与时间都不做"顺手转换"</b>：金额列是 {@code BIGINT} 分，
 * 领域值对象 {@link Money} 内部也是分，两者一一对应，因此这里只用
 * {@code Money.ofCents}/{@code cents()} 做"搬运"，不做任何除法或四舍五入——
 * 任何一次"元/分"换算都是差一分事故的入口。时间统一走
 * {@link UtcTimes}（UTC + 毫秒），避免 JVM 默认时区参与。</p>
 *
 * <p><b>关于 {@code fee_amount}</b>：领域对象每次构造都会用费率快照重算手续费，
 * 读库时不信任库里的值；但库里仍要写它，因为报表的 SQL 聚合
 * （{@code SUM(fee_amount)}）必须能在数据库侧完成，不能把一百万行拉进内存再算。</p>
 *
 * <p><b>关于敏感字段</b>：{@code payer_open_id_cipher} 只存信封加密后的字节，
 * 读时用 {@link SecretCipher} 解开；日志里永远不出现明文 openid。</p>
 */
@Repository
public class JdbcPaymentOrderRepository extends AbstractJdbcRepository implements PaymentOrderRepository {

    private static final String COLUMNS = "id, tenant_id, out_trade_no, merchant_id, store_id, app_id, sub_app_id, "
        + "channel, pay_method, amount, paid_amount, refunded_amount, fee_amount, fee_rate_bp, status, "
        + "transaction_id, payer_open_id_cipher, description, attach, prepay_id, expire_at, paid_at, closed_at, "
        + "close_reason, version, created_at";

    private static final String INSERT_SQL = "INSERT INTO payment_order (tenant_id, out_trade_no, merchant_id, "
        + "store_id, app_id, sub_app_id, channel, pay_method, amount, paid_amount, refunded_amount, fee_amount, "
        + "fee_rate_bp, currency, status, transaction_id, payer_open_id_cipher, description, attach, prepay_id, "
        + "expire_at, paid_at, closed_at, close_reason, version, created_at, updated_at) VALUES (:tenantId, "
        + ":outTradeNo, :merchantId, :storeId, :appId, :subAppId, :channel, :payMethod, :amount, :paidAmount, "
        + ":refundedAmount, :feeAmount, :feeRateBp, :currency, :status, :transactionId, :openIdCipher, "
        + ":description, :attach, :prepayId, :expireAt, :paidAt, :closedAt, :closeReason, :version, "
        + ":createdAt, :updatedAt)";

    /**
     * 乐观锁更新。
     *
     * <p>只更新"状态机可能改变"的列：金额、费率、appid、付款人 openid 在建单后都是不可变的，
     * 把它们排除在 UPDATE 之外有两层好处：一是"人工改单"这类高危操作在 SQL 层没有后门；
     * 二是密文字段不会被无意义地重新加密（每次加密都会换随机 DEK/IV，白白制造写入churn，
     * 也让"密文指纹"失去可比性）。</p>
     */
    private static final String UPDATE_SQL = "UPDATE payment_order SET status = :status, "
        + "paid_amount = :paidAmount, refunded_amount = :refundedAmount, transaction_id = :transactionId, "
        + "prepay_id = :prepayId, paid_at = :paidAt, closed_at = :closedAt, close_reason = :closeReason, "
        + "version = version + 1, updated_at = :updatedAt WHERE id = :id AND version = :expectedVersion";

    private static final String STATE_LOG_SQL = "INSERT INTO order_state_log (order_id, from_status, to_status, "
        + "event, source, detail, operator_id, trace_id, created_at) VALUES (:orderId, :fromStatus, :toStatus, "
        + ":event, :source, :detail, :operatorId, :traceId, :createdAt)";

    private final SecretCipher secretCipher;

    public JdbcPaymentOrderRepository(DataSource dataSource, Clock clock, SecretCipher secretCipher) {
        super(dataSource, clock);
        this.secretCipher = Objects.requireNonNull(secretCipher, "secretCipher");
    }

    @Override
    public long insert(PaymentOrder order) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("tenantId", order.tenantId())
            .addValue("outTradeNo", order.outTradeNo())
            .addValue("merchantId", order.merchantId())
            .addValue("storeId", order.storeId())
            .addValue("appId", order.appId())
            .addValue("subAppId", order.subAppId())
            .addValue("channel", order.channel().name())
            .addValue("payMethod", order.payMethod().name())
            .addValue("amount", order.amount().cents())
            .addValue("paidAmount", order.paidAmount().cents())
            .addValue("refundedAmount", order.refundedAmount().cents())
            .addValue("feeAmount", order.feeAmount().cents())
            .addValue("feeRateBp", order.feeRateBp())
            .addValue("currency", "CNY")
            .addValue("status", order.status().name())
            .addValue("transactionId", order.transactionId())
            .addValue("openIdCipher", seal(order.payerOpenId()))
            .addValue("description", order.description())
            .addValue("attach", order.attach())
            .addValue("prepayId", order.prepayId())
            .addValue("expireAt", UtcTimes.toDb(order.expireAt()))
            .addValue("paidAt", UtcTimes.toDb(order.paidAt()))
            .addValue("closedAt", UtcTimes.toDb(order.closedAt()))
            .addValue("closeReason", order.closeReason())
            .addValue("version", order.version())
            .addValue("createdAt", UtcTimes.toDb(order.createdAt()))
            .addValue("updatedAt", UtcTimes.toDb(now()));
        KeyHolder keyHolder = new GeneratedKeyHolder();
        try {
            namedJdbc.update(INSERT_SQL, params, keyHolder, new String[] {"id"});
        } catch (DuplicateKeyException ex) {
            // 四道闸第一道：唯一索引拦下重复建单，转成业务错误码而不是 500
            throw new DomainException(ErrorCodes.ORDER_DUPLICATED, "商户订单号已存在: " + order.outTradeNo());
        }
        long id = requireGeneratedId(keyHolder);
        // 回填主键：状态流水必须写真实 order_id，否则 13.6 的溯源链断在第一环
        order.assignId(id);
        return id;
    }

    @Override
    public boolean update(PaymentOrder order) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("id", order.id())
            .addValue("expectedVersion", storedVersionFor(order.version()))
            .addValue("status", order.status().name())
            .addValue("paidAmount", order.paidAmount().cents())
            .addValue("refundedAmount", order.refundedAmount().cents())
            .addValue("transactionId", order.transactionId())
            .addValue("prepayId", order.prepayId())
            .addValue("paidAt", UtcTimes.toDb(order.paidAt()))
            .addValue("closedAt", UtcTimes.toDb(order.closedAt()))
            .addValue("closeReason", order.closeReason())
            .addValue("updatedAt", UtcTimes.toDb(now()));
        return namedJdbc.update(UPDATE_SQL, params) > 0;
    }

    @Override
    public Optional<PaymentOrder> findById(long id) {
        List<PaymentOrder> rows = jdbc.query("SELECT " + COLUMNS + " FROM payment_order WHERE id = ?",
            this::mapRow, id);
        return rows.stream().findFirst();
    }

    @Override
    public Optional<PaymentOrder> findByIdForUpdate(long id) {
        // 退款/改单必须加行锁：可退余额的判定与占用之间不能有窗口，否则并发退款会超额
        List<PaymentOrder> rows = jdbc.query("SELECT " + COLUMNS + " FROM payment_order WHERE id = ? FOR UPDATE",
            this::mapRow, id);
        return rows.stream().findFirst();
    }

    @Override
    public Optional<PaymentOrder> findByOutTradeNo(String outTradeNo) {
        List<PaymentOrder> rows = jdbc.query("SELECT " + COLUMNS + " FROM payment_order WHERE out_trade_no = ?",
            this::mapRow, outTradeNo);
        return rows.stream().findFirst();
    }

    @Override
    public void appendStateLog(OrderStateTransition transition) {
        appendStateLog(transition, null, null);
    }

    @Override
    public void appendStateLog(OrderStateTransition transition, String operatorId, String traceId) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("orderId", transition.orderId())
            .addValue("fromStatus", transition.from().name())
            .addValue("toStatus", transition.to().name())
            .addValue("event", transition.event().name())
            .addValue("source", transition.source().name())
            .addValue("detail", truncate(transition.detail(), 255))
            .addValue("operatorId", blankToNull(operatorId))
            // trace_id 是 CHAR(32)：外部传入的链路号超长时截断而不是让一次状态迁移失败
            .addValue("traceId", truncate(blankToNull(traceId), 32))
            .addValue("createdAt", UtcTimes.toDb(transition.occurredAt()));
        namedJdbc.update(STATE_LOG_SQL, params);
    }

    @Override
    public List<OrderStateTransition> findStateLogs(long orderId) {
        return jdbc.query("SELECT order_id, from_status, to_status, event, source, detail, created_at "
            + "FROM order_state_log WHERE order_id = ? ORDER BY id ASC", (rs, rowNum) -> new OrderStateTransition(
                rs.getLong("order_id"),
                OrderStatus.valueOf(rs.getString("from_status")),
                OrderStatus.valueOf(rs.getString("to_status")),
                OrderEvent.valueOf(rs.getString("event")),
                OrderSource.valueOf(rs.getString("source")),
                UtcTimes.readInstant(rs, "created_at"),
                rs.getString("detail")), orderId);
    }

    @Override
    public List<PaymentOrder> findStuckPaying(Instant before, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM payment_order WHERE status = ? AND created_at < ? "
                + "ORDER BY created_at ASC LIMIT ?",
            this::mapRow, OrderStatus.PAYING.name(), UtcTimes.toDb(before), normalizeLimit(limit, 1000));
    }

    @Override
    public List<PaymentOrder> findExpiredUnpaid(Instant now, int limit) {
        // 只扫"未收款且已过期"的单：已收款订单即使过期也不能关（企划书 7.2 不变式）
        return jdbc.query("SELECT " + COLUMNS + " FROM payment_order WHERE status IN (?, ?) AND expire_at IS NOT NULL "
                + "AND expire_at <= ? ORDER BY expire_at ASC LIMIT ?",
            this::mapRow, OrderStatus.CREATED.name(), OrderStatus.PAYING.name(), UtcTimes.toDb(now),
            normalizeLimit(limit, 1000));
    }

    @Override
    public CursorPage<PaymentOrder> search(OrderQuery query) {
        Objects.requireNonNull(query, "query");
        if (!query.allMerchants() && (query.merchantIds() == null || query.merchantIds().isEmpty())) {
            // 空数据范围 = 一个都看不到，绝不退化成"查全表"
            return CursorPage.empty();
        }
        int limit = CursorCodec.normalizeLimit(query.limit());
        SqlWhere where = SqlWhere.create()
            .andInOptional("store_id", "storeIds", query.storeIds())
            .andEnumIn("status", "statuses", query.statuses())
            .andAtLeast("created_at", "createdFrom", UtcTimes.toDb(query.createdFrom()))
            .andBefore("created_at", "createdTo", UtcTimes.toDb(query.createdTo()))
            .andEq("out_trade_no", "outTradeNo", blankToNull(query.outTradeNo()))
            .andEq("transaction_id", "transactionId", blankToNull(query.transactionId()))
            .andBefore("id", "cursorId", CursorCodec.decode(query.cursor()));
        if (!query.allMerchants()) {
            where.andIn("merchant_id", "merchantIds", query.merchantIds());
        }
        where.params().addValue("limit", limit + 1);
        List<PaymentOrder> rows = namedJdbc.query(
            "SELECT " + COLUMNS + " FROM payment_order" + where.sql() + " ORDER BY id DESC LIMIT :limit",
            where.params(), this::mapRow);
        return CursorCodec.page(rows, limit, PaymentOrder::id);
    }

    @Override
    public Iterator<PaymentOrder> streamPaidOrdersOfDay(long merchantId, Instant dayStart, Instant dayEnd) {
        return new KeysetBatchIterator<>(0L, KeysetBatchIterator.DEFAULT_BATCH_SIZE, PaymentOrder::id,
            lastId -> jdbc.query("SELECT " + COLUMNS + " FROM payment_order WHERE merchant_id = ? "
                    + "AND status IN (?, ?, ?, ?) AND paid_at >= ? AND paid_at < ? AND id > ? "
                    + "ORDER BY id ASC LIMIT ?",
                this::mapRow, merchantId, OrderStatus.PAID.name(), OrderStatus.REFUNDING.name(),
                OrderStatus.PARTIAL_REFUNDED.name(), OrderStatus.REFUNDED.name(),
                UtcTimes.toDb(dayStart), UtcTimes.toDb(dayEnd), lastId, KeysetBatchIterator.DEFAULT_BATCH_SIZE));
    }

    @Override
    public List<OrderAggregateRow> aggregateByMerchant(Instant fromInclusive, Instant toExclusive,
                                                      Collection<Long> merchantIds) {
        if (merchantIds == null || merchantIds.isEmpty()) {
            return List.of();
        }
        SqlWhere where = SqlWhere.create()
            .andIn("merchant_id", "merchantIds", merchantIds)
            .andAtLeast("created_at", "fromTime", UtcTimes.toDb(fromInclusive))
            .andBefore("created_at", "toTime", UtcTimes.toDb(toExclusive));
        return namedJdbc.query("SELECT merchant_id, store_id, status, COUNT(*) AS order_count, "
                + "COALESCE(SUM(amount), 0) AS amount_sum, COALESCE(SUM(fee_amount), 0) AS fee_sum "
                + "FROM payment_order" + where.sql() + " GROUP BY merchant_id, store_id, status",
            where.params(), (rs, rowNum) -> new OrderAggregateRow(
                rs.getLong("merchant_id"),
                UtcTimes.readNullableLong(rs, "store_id"),
                OrderStatus.valueOf(rs.getString("status")),
                rs.getLong("order_count"),
                rs.getLong("amount_sum"),
                rs.getLong("fee_sum")));
    }

    @Override
    public long countByStatus(OrderStatus status, Instant fromInclusive, Instant toExclusive) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM payment_order WHERE status = ? "
                + "AND created_at >= ? AND created_at < ?", Long.class,
            status.name(), UtcTimes.toDb(fromInclusive), UtcTimes.toDb(toExclusive));
        return count == null ? 0L : count;
    }

    // ------------------------------------------------------------------
    // 行映射
    // ------------------------------------------------------------------

    private PaymentOrder mapRow(ResultSet rs, int rowNum) throws SQLException {
        PaymentOrder.Builder builder = PaymentOrder.builder()
            .id(rs.getLong("id"))
            .tenantId(rs.getString("tenant_id"))
            .outTradeNo(rs.getString("out_trade_no"))
            .merchantId(rs.getLong("merchant_id"))
            .storeId(UtcTimes.readNullableLong(rs, "store_id"))
            .appId(rs.getString("app_id"))
            .subAppId(rs.getString("sub_app_id"))
            .channel(ChannelType.valueOf(rs.getString("channel")))
            .payMethod(PayMethod.valueOf(rs.getString("pay_method")))
            .amount(Money.ofCents(rs.getLong("amount")))
            .paidAmount(Money.ofCents(rs.getLong("paid_amount")))
            .refundedAmount(Money.ofCents(rs.getLong("refunded_amount")))
            .feeRateBp(rs.getInt("fee_rate_bp"))
            .status(OrderStatus.valueOf(rs.getString("status")))
            .transactionId(rs.getString("transaction_id"))
            .payerOpenId(open(rs.getBytes("payer_open_id_cipher")))
            .description(rs.getString("description"))
            .attach(rs.getString("attach"))
            .prepayId(rs.getString("prepay_id"))
            .createdAt(UtcTimes.readInstant(rs, "created_at"))
            .expireAt(UtcTimes.readInstant(rs, "expire_at"))
            .paidAt(UtcTimes.readInstant(rs, "paid_at"))
            .closedAt(UtcTimes.readInstant(rs, "closed_at"))
            .closeReason(rs.getString("close_reason"))
            .version(rs.getInt("version"));
        return builder.build();
    }

    private byte[] seal(String plaintext) {
        return plaintext == null ? null : SealedSecretCodec.encode(secretCipher.seal(plaintext));
    }

    private String open(byte[] cipher) {
        return secretCipher.open(SealedSecretCodec.decode(cipher));
    }

    /** {@code detail} 列只有 255 字符：超长裁剪而不是让整笔业务失败。 */
    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
