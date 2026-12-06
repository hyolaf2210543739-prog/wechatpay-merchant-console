package io.github.wxmc.adapter.persistence.repository;

import io.github.wxmc.adapter.persistence.support.SqlWhere;
import io.github.wxmc.adapter.persistence.support.UtcTimes;
import io.github.wxmc.application.port.ReportDailyRepository;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.report.DailyAggregate;
import io.github.wxmc.domain.report.ReportMetrics;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Repository;

/**
 * {@code report_daily} 的 JDBC 实现。
 *
 * <p><b>为什么 upsert 写成"先 UPDATE，未命中再 INSERT"而不是 {@code ON DUPLICATE KEY UPDATE}</b>：
 * 唯一索引 {@code uk_report_dim(merchant_id, store_id, stat_date)} 里的 {@code store_id} 可空，
 * 而 MySQL 的唯一索引把多个 NULL 视为互不相同 —— 商户维度汇总行（{@code store_id IS NULL}）
 * 因此**不会**被唯一索引拦住，{@code ON DUPLICATE KEY UPDATE} 对它不生效，重跑会插入重复行。
 * 改成显式的"按维度 UPDATE，未命中才 INSERT"后，两种维度都幂等；
 * 插入仍可能撞上"另一个实例同时插入"，此时捕获唯一键冲突并重试一次 UPDATE 即可收敛。</p>
 *
 * <p><b>为什么净额字段也要落库</b>：实收/净入账是 {@link ReportMetrics} 的口径，
 * 只能有一处实现；把它们物化到表里是为了让看板与导出都直接读列，
 * 而不是每个查询各写一遍减法（那正是口径漂移的开始）。</p>
 */
@Repository
public class JdbcReportDailyRepository extends AbstractJdbcRepository implements ReportDailyRepository {

    private static final String COLUMNS = "id, merchant_id, store_id, stat_date, transaction_amount, refund_amount, "
        + "fee_amount, net_received_amount, net_settlement_amount, order_count, refund_count";

    private static final String UPDATE_SQL = "UPDATE report_daily SET transaction_amount = :transactionAmount, "
        + "refund_amount = :refundAmount, fee_amount = :feeAmount, net_received_amount = :netReceivedAmount, "
        + "net_settlement_amount = :netSettlementAmount, order_count = :orderCount, refund_count = :refundCount, "
        + "updated_at = :updatedAt WHERE merchant_id = :merchantId AND stat_date = :statDate";

    private static final String INSERT_SQL = "INSERT INTO report_daily (tenant_id, merchant_id, store_id, stat_date, "
        + "transaction_amount, refund_amount, fee_amount, net_received_amount, net_settlement_amount, order_count, "
        + "refund_count, created_at, updated_at) VALUES ('0', :merchantId, :storeId, :statDate, :transactionAmount, "
        + ":refundAmount, :feeAmount, :netReceivedAmount, :netSettlementAmount, :orderCount, :refundCount, "
        + ":createdAt, :updatedAt)";

    public JdbcReportDailyRepository(DataSource dataSource, Clock clock) {
        super(dataSource, clock);
    }

    @Override
    public void upsert(DailyAggregate aggregate) {
        long merchantId = parseMerchantId(aggregate.merchantId());
        LocalDate statDate = parseStatDate(aggregate.statDate());
        ReportMetrics metrics = ReportMetrics.of(aggregate);
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("merchantId", merchantId)
            .addValue("storeId", aggregate.storeId())
            .addValue("statDate", statDate)
            .addValue("transactionAmount", aggregate.transactionAmount().cents())
            .addValue("refundAmount", aggregate.refundAmount().cents())
            .addValue("feeAmount", aggregate.feeAmount().cents())
            .addValue("netReceivedAmount", metrics.netReceivedAmount().cents())
            .addValue("netSettlementAmount", metrics.netSettlementAmount().cents())
            .addValue("orderCount", aggregate.orderCount())
            .addValue("refundCount", aggregate.refundCount())
            .addValue("createdAt", UtcTimes.toDb(now()))
            .addValue("updatedAt", UtcTimes.toDb(now()));
        String updateSql = aggregate.storeId() == null
            ? UPDATE_SQL + " AND store_id IS NULL"
            : UPDATE_SQL + " AND store_id = :storeId";
        if (namedJdbc.update(updateSql, params) > 0) {
            return;
        }
        try {
            namedJdbc.update(INSERT_SQL, params);
        } catch (DuplicateKeyException concurrentInsert) {
            // 另一个实例刚插入了同一维度：退化为更新，保证最终只有一行
            namedJdbc.update(updateSql, params);
        }
    }

    @Override
    public Optional<DailyAggregate> find(long merchantId, Long storeId, LocalDate statDate) {
        SqlWhere where = SqlWhere.create()
            .andEq("merchant_id", "merchantId", merchantId)
            .andEq("stat_date", "statDate", statDate);
        if (storeId == null) {
            where.and("store_id IS NULL");
        } else {
            where.andEq("store_id", "storeId", storeId);
        }
        List<DailyAggregate> rows = namedJdbc.query("SELECT " + COLUMNS + " FROM report_daily" + where.sql(),
            where.params(), this::mapRow);
        return rows.stream().findFirst();
    }

    @Override
    public List<DailyAggregate> findRange(boolean allMerchants, List<Long> merchantIds, Long storeId,
                                          LocalDate from, LocalDate to) {
        if (!allMerchants && (merchantIds == null || merchantIds.isEmpty())) {
            return List.of();
        }
        SqlWhere where = SqlWhere.create()
            .andAtLeast("stat_date", "fromDate", from)
            .andAtMost("stat_date", "toDate", to);
        if (!allMerchants) {
            where.andIn("merchant_id", "merchantIds", merchantIds);
        }
        if (storeId == null) {
            where.and("store_id IS NULL");
        } else {
            where.andEq("store_id", "storeId", storeId);
        }
        return namedJdbc.query("SELECT " + COLUMNS + " FROM report_daily" + where.sql()
            + " ORDER BY stat_date ASC, merchant_id ASC, id ASC", where.params(), this::mapRow);
    }

    @Override
    public void deleteByDate(LocalDate statDate) {
        jdbc.update("DELETE FROM report_daily WHERE stat_date = ?", statDate);
    }

    // ------------------------------------------------------------------
    // 行映射
    // ------------------------------------------------------------------

    private DailyAggregate mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new DailyAggregate(
            String.valueOf(rs.getLong("merchant_id")),
            UtcTimes.readNullableLong(rs, "store_id"),
            UtcTimes.readDate(rs, "stat_date").toString(),
            Money.ofCents(rs.getLong("transaction_amount")),
            Money.ofCents(rs.getLong("refund_amount")),
            Money.ofCents(rs.getLong("fee_amount")),
            rs.getLong("order_count"),
            rs.getLong("refund_count"));
    }

    private static long parseMerchantId(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "报表维度中的商户 ID 必须是数字: " + raw);
        }
    }

    private static LocalDate parseStatDate(String raw) {
        try {
            return LocalDate.parse(raw);
        } catch (RuntimeException ex) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "报表日期必须是 yyyy-MM-dd 格式: " + raw);
        }
    }
}
