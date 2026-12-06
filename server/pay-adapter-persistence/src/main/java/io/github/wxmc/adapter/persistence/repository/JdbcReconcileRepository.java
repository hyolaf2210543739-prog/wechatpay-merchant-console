package io.github.wxmc.adapter.persistence.repository;

import io.github.wxmc.adapter.persistence.support.KeysetBatchIterator;
import io.github.wxmc.adapter.persistence.support.SqlWhere;
import io.github.wxmc.adapter.persistence.support.UtcTimes;
import io.github.wxmc.application.port.ReconcileRepository;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.OrderStatus;
import io.github.wxmc.domain.reconcile.BillRow;
import io.github.wxmc.domain.reconcile.BillType;
import io.github.wxmc.domain.reconcile.DiffCode;
import io.github.wxmc.domain.reconcile.LocalOrderSnapshot;
import io.github.wxmc.domain.reconcile.LocalRefundSnapshot;
import io.github.wxmc.domain.reconcile.ReconcileDiff;
import io.github.wxmc.domain.refund.RefundStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.function.Function;
import javax.sql.DataSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

/**
 * 对账相关表（{@code reconcile_batch / reconcile_bill_file / reconcile_staging / reconcile_detail}）
 * 与本地快照流的 JDBC 实现。
 *
 * <p><b>为什么 staging 与差异明细都用批量插入</b>：一份交易账单动辄数万行，
 * 逐行 {@code INSERT} 的往返开销会让 T+1 任务跑不进 30 分钟的窗口（企划书 12.1）。
 * 批量提交的同时仍保持"整批在一个事务里"，避免出现"解析了一半"的批次。</p>
 *
 * <p><b>为什么本地快照流按商户维度取数</b>：跨商户混流会把 A 商户的订单
 * 判成 B 商户账单的"短款"，这类误报会直接摧毁财务对系统的信任。</p>
 *
 * <p><b>关于 {@link BillRow#billType()}</b>：staging 表没有 {@code bill_type} 列，
 * 因为批次本身就唯一确定了账单类型；再存一列只会带来"批次说 TRADE、行说 REFUND"的不一致可能。</p>
 */
@Repository
public class JdbcReconcileRepository extends AbstractJdbcRepository implements ReconcileRepository {

    private static final int DIFF_DETAIL_MAX = 512;

    private static final String BATCH_COLUMNS = "id, merchant_id, bill_type, bill_date, file_hash, total_count, "
        + "total_amount, status, failure_reason, created_at, finished_at";

    private static final String DIFF_COLUMNS = "id, batch_id, diff_code, out_trade_no, out_refund_no, channel_txn_id, "
        + "local_amount, channel_amount, detail, status, asset_loss_risk, handling_action, handled_by, handled_note, "
        + "attachment_path, handled_at";

    private static final String INSERT_STAGING_SQL = "INSERT INTO reconcile_staging (batch_id, line_no, out_trade_no, "
        + "out_refund_no, transaction_id, amount, refund_amount, fee_amount, trade_state, trade_time) VALUES "
        + "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String INSERT_DIFF_SQL = "INSERT INTO reconcile_detail (batch_id, diff_code, out_trade_no, "
        + "out_refund_no, channel_txn_id, local_amount, channel_amount, amount_gap, detail, status, asset_loss_risk, "
        + "created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    public JdbcReconcileRepository(DataSource dataSource, Clock clock) {
        super(dataSource, clock);
    }

    // ------------------------------------------------------------------
    // 批次
    // ------------------------------------------------------------------

    @Override
    public long createBatch(ReconcileBatch batch) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("tenantId", "0")
            .addValue("merchantId", batch.merchantId())
            .addValue("billType", batch.billType().name())
            .addValue("billDate", batch.billDate())
            .addValue("fileHash", batch.fileHash())
            .addValue("totalCount", batch.totalCount())
            .addValue("totalAmount", batch.totalAmountCents())
            .addValue("status", batch.status())
            .addValue("failureReason", truncate(batch.failureReason(), 255))
            .addValue("createdAt", UtcTimes.toDb(batch.createdAt() == null ? now() : batch.createdAt()))
            .addValue("finishedAt", UtcTimes.toDb(batch.finishedAt()));
        KeyHolder keyHolder = new GeneratedKeyHolder();
        try {
            namedJdbc.update("INSERT INTO reconcile_batch (tenant_id, merchant_id, bill_type, bill_date, file_hash, "
                + "total_count, total_amount, status, failure_reason, created_at, finished_at) VALUES (:tenantId, "
                + ":merchantId, :billType, :billDate, :fileHash, :totalCount, :totalAmount, :status, :failureReason, "
                + ":createdAt, :finishedAt)", params, keyHolder, new String[] {"id"});
        } catch (DuplicateKeyException duplicated) {
            throw new DomainException(ErrorCodes.PARAM_INVALID,
                "该商户在此账单日期已有对账批次（同一 商户+账单类型+日期 只能有一个批次）");
        }
        return requireGeneratedId(keyHolder);
    }

    @Override
    public boolean updateBatch(ReconcileBatch batch) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("id", batch.id())
            .addValue("fileHash", batch.fileHash())
            .addValue("totalCount", batch.totalCount())
            .addValue("totalAmount", batch.totalAmountCents())
            .addValue("status", batch.status())
            .addValue("failureReason", truncate(batch.failureReason(), 255))
            .addValue("finishedAt", UtcTimes.toDb(batch.finishedAt()));
        return namedJdbc.update("UPDATE reconcile_batch SET file_hash = :fileHash, total_count = :totalCount, "
            + "total_amount = :totalAmount, status = :status, failure_reason = :failureReason, "
            + "finished_at = :finishedAt WHERE id = :id", params) > 0;
    }

    @Override
    public Optional<ReconcileBatch> findBatch(long id) {
        List<ReconcileBatch> rows = jdbc.query("SELECT " + BATCH_COLUMNS + " FROM reconcile_batch WHERE id = ?",
            this::mapBatch, id);
        return rows.stream().findFirst();
    }

    @Override
    public Optional<ReconcileBatch> findBatchByDate(long merchantId, BillType billType, LocalDate billDate) {
        List<ReconcileBatch> rows = jdbc.query("SELECT " + BATCH_COLUMNS + " FROM reconcile_batch "
            + "WHERE merchant_id = ? AND bill_type = ? AND bill_date = ?",
            this::mapBatch, merchantId, billType.name(), billDate);
        return rows.stream().findFirst();
    }

    @Override
    public List<ReconcileBatch> findBatches(LocalDate billDate) {
        return jdbc.query("SELECT " + BATCH_COLUMNS + " FROM reconcile_batch WHERE bill_date = ? "
            + "ORDER BY merchant_id ASC, bill_type ASC, id ASC", this::mapBatch, billDate);
    }

    @Override
    public Optional<ReconcileBatch> findLatestBatch() {
        List<ReconcileBatch> rows = jdbc.query("SELECT " + BATCH_COLUMNS + " FROM reconcile_batch "
            + "ORDER BY id DESC LIMIT 1", this::mapBatch);
        return rows.stream().findFirst();
    }

    // ------------------------------------------------------------------
    // 账单原文件
    // ------------------------------------------------------------------

    @Override
    public void saveBillFile(long batchId, BillFileRecord file) {
        jdbc.update("INSERT INTO reconcile_bill_file (batch_id, file_name, storage_path, sha256, size_bytes, "
                + "content_type, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            batchId, file.fileName(), file.storagePath(), file.sha256(), file.sizeBytes(), file.contentType(),
            UtcTimes.toDb(now()));
    }

    @Override
    public Optional<BillFileRecord> findBillFile(long batchId) {
        List<BillFileRecord> rows = jdbc.query("SELECT file_name, storage_path, sha256, size_bytes, content_type "
            + "FROM reconcile_bill_file WHERE batch_id = ?", (rs, rowNum) -> new BillFileRecord(
                rs.getString("file_name"),
                rs.getString("storage_path"),
                rs.getString("sha256"),
                rs.getLong("size_bytes"),
                rs.getString("content_type")), batchId);
        return rows.stream().findFirst();
    }

    // ------------------------------------------------------------------
    // staging
    // ------------------------------------------------------------------

    @Override
    public void saveStagingRows(long batchId, List<BillRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        List<Object[]> args = new ArrayList<>(rows.size());
        for (BillRow row : rows) {
            args.add(new Object[] {
                batchId,
                row.lineNo(),
                blankToNull(row.outTradeNo()),
                blankToNull(row.outRefundNo()),
                blankToNull(row.transactionId()),
                row.amount().cents(),
                row.refundAmount().cents(),
                row.feeAmount().cents(),
                row.tradeState(),
                row.tradeTime()
            });
        }
        jdbc.batchUpdate(INSERT_STAGING_SQL, args);
    }

    @Override
    public Iterator<BillRow> streamStagingRows(long batchId) {
        // 账单类型由批次唯一确定（staging 表不冗余该列），因此先取一次批次再逐行映射
        BillType billType = findBatch(batchId).map(ReconcileBatch::billType).orElse(BillType.TRADE);
        Iterator<StagingRow> source = new KeysetBatchIterator<>(0L, KeysetBatchIterator.DEFAULT_BATCH_SIZE,
            StagingRow::id, lastId -> jdbc.query("SELECT id, line_no, out_trade_no, out_refund_no, transaction_id, "
                    + "amount, refund_amount, fee_amount, trade_state, trade_time FROM reconcile_staging "
                    + "WHERE batch_id = ? AND id > ? ORDER BY id ASC LIMIT ?",
                (rs, rowNum) -> new StagingRow(rs.getLong("id"), mapBillRow(rs, billType)),
                batchId, lastId, KeysetBatchIterator.DEFAULT_BATCH_SIZE));
        return new MappingIterator<>(source, StagingRow::row);
    }

    // ------------------------------------------------------------------
    // 差异明细
    // ------------------------------------------------------------------

    @Override
    public int saveDiffs(long batchId, List<ReconcileDiff> diffs) {
        if (diffs == null || diffs.isEmpty()) {
            return 0;
        }
        Instant createdAt = now();
        List<Object[]> args = new ArrayList<>(diffs.size());
        for (ReconcileDiff diff : diffs) {
            args.add(new Object[] {
                batchId,
                diff.diffCode().name(),
                blankToNull(diff.outTradeNo()),
                blankToNull(diff.outRefundNo()),
                blankToNull(diff.channelTxnId()),
                diff.localAmount().cents(),
                diff.channelAmount().cents(),
                diff.amountGap().cents(),
                truncate(diff.detail(), DIFF_DETAIL_MAX),
                "OPEN",
                diff.assetLossRisk() ? 1 : 0,
                UtcTimes.toDb(createdAt)
            });
        }
        int[] updated = jdbc.batchUpdate(INSERT_DIFF_SQL, args);
        return updated.length;
    }

    @Override
    public List<ReconcileDiffRecord> listDiffs(long batchId, DiffCode diffCode, boolean onlyOpen) {
        SqlWhere where = SqlWhere.create()
            .andEq("batch_id", "batchId", batchId)
            .andEnum("diff_code", "diffCode", diffCode);
        if (onlyOpen) {
            where.andEq("status", "status", "OPEN");
        }
        return namedJdbc.query("SELECT " + DIFF_COLUMNS + " FROM reconcile_detail" + where.sql()
            + " ORDER BY diff_code ASC, id ASC", where.params(), this::mapDiffRecord);
    }

    @Override
    public Optional<ReconcileDiffRecord> findDiff(long diffId) {
        List<ReconcileDiffRecord> rows = jdbc.query("SELECT " + DIFF_COLUMNS + " FROM reconcile_detail WHERE id = ?",
            this::mapDiffRecord, diffId);
        return rows.stream().findFirst();
    }

    @Override
    public void handleDiff(DiffRecord diff) {
        jdbc.update("UPDATE reconcile_detail SET status = ?, handling_action = ?, handled_by = ?, handled_note = ?, "
                + "attachment_path = ?, handled_at = ? WHERE id = ?",
            diff.status(), truncate(diff.handlingAction(), 32), truncate(diff.handledBy(), 64),
            truncate(diff.note(), 512), truncate(diff.attachmentPath(), 512), UtcTimes.toDb(diff.handledAt()),
            diff.id());
    }

    @Override
    public DiffSummary summarize(long batchId) {
        DiffSummary summary = jdbc.queryForObject("SELECT COUNT(*) AS total, "
                + "COALESCE(SUM(CASE WHEN status = 'OPEN' THEN 1 ELSE 0 END), 0) AS open_count, "
                + "COALESCE(SUM(CASE WHEN asset_loss_risk = 1 THEN 1 ELSE 0 END), 0) AS risk_count "
                + "FROM reconcile_detail WHERE batch_id = ?",
            (rs, rowNum) -> new DiffSummary(rs.getLong("total"), rs.getLong("open_count"), rs.getLong("risk_count")),
            batchId);
        return summary == null ? new DiffSummary(0, 0, 0) : summary;
    }

    @Override
    public long countOpenDiffs() {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM reconcile_detail WHERE status = ?", Long.class, "OPEN");
        return count == null ? 0L : count;
    }

    // ------------------------------------------------------------------
    // 本地快照流
    // ------------------------------------------------------------------

    @Override
    public Iterator<LocalOrderSnapshot> streamLocalOrders(long merchantId, Instant dayStart, Instant dayEnd) {
        return new KeysetBatchIterator<>(0L, KeysetBatchIterator.DEFAULT_BATCH_SIZE, LocalOrderSnapshot::orderId,
            lastId -> jdbc.query("SELECT id, out_trade_no, transaction_id, paid_amount, refunded_amount, status "
                    + "FROM payment_order WHERE merchant_id = ? AND status IN (?, ?, ?, ?) "
                    + "AND paid_at >= ? AND paid_at < ? AND id > ? ORDER BY id ASC LIMIT ?",
                (rs, rowNum) -> {
                    String status = rs.getString("status");
                    return new LocalOrderSnapshot(rs.getLong("id"), rs.getString("out_trade_no"),
                        rs.getString("transaction_id"), Money.ofCents(rs.getLong("paid_amount")),
                        Money.ofCents(rs.getLong("refunded_amount")), status, status);
                },
                merchantId, OrderStatus.PAID.name(), OrderStatus.REFUNDING.name(),
                OrderStatus.PARTIAL_REFUNDED.name(), OrderStatus.REFUNDED.name(),
                UtcTimes.toDb(dayStart), UtcTimes.toDb(dayEnd), lastId, KeysetBatchIterator.DEFAULT_BATCH_SIZE));
    }

    @Override
    public Iterator<LocalRefundSnapshot> streamLocalRefunds(long merchantId, Instant dayStart, Instant dayEnd) {
        return new KeysetBatchIterator<>(0L, KeysetBatchIterator.DEFAULT_BATCH_SIZE, LocalRefundSnapshot::refundId,
            lastId -> jdbc.query("SELECT id, out_refund_no, out_trade_no, amount, status FROM refund_order "
                    + "WHERE merchant_id = ? AND status = ? AND finished_at >= ? AND finished_at < ? AND id > ? "
                    + "ORDER BY id ASC LIMIT ?",
                (rs, rowNum) -> new LocalRefundSnapshot(rs.getLong("id"), rs.getString("out_refund_no"),
                    rs.getString("out_trade_no"), Money.ofCents(rs.getLong("amount")), rs.getString("status")),
                merchantId, RefundStatus.SUCCESS.name(), UtcTimes.toDb(dayStart), UtcTimes.toDb(dayEnd), lastId,
                KeysetBatchIterator.DEFAULT_BATCH_SIZE));
    }

    // ------------------------------------------------------------------
    // 行映射
    // ------------------------------------------------------------------

    private ReconcileBatch mapBatch(ResultSet rs, int rowNum) throws SQLException {
        return new ReconcileBatch(
            rs.getLong("id"),
            rs.getLong("merchant_id"),
            BillType.valueOf(rs.getString("bill_type")),
            UtcTimes.readDate(rs, "bill_date"),
            rs.getString("file_hash"),
            rs.getLong("total_count"),
            rs.getLong("total_amount"),
            rs.getString("status"),
            rs.getString("failure_reason"),
            UtcTimes.readInstant(rs, "created_at"),
            UtcTimes.readInstant(rs, "finished_at"));
    }

    private BillRow mapBillRow(ResultSet rs, BillType billType) throws SQLException {
        return new BillRow(
            rs.getInt("line_no"),
            billType,
            rs.getString("out_trade_no"),
            rs.getString("out_refund_no"),
            rs.getString("transaction_id"),
            Money.ofCents(rs.getLong("amount")),
            Money.ofCents(rs.getLong("refund_amount")),
            Money.ofCents(rs.getLong("fee_amount")),
            rs.getString("trade_state"),
            rs.getString("trade_time"));
    }

    private ReconcileDiffRecord mapDiffRecord(ResultSet rs, int rowNum) throws SQLException {
        ReconcileDiff diff = new ReconcileDiff(
            DiffCode.valueOf(rs.getString("diff_code")),
            rs.getString("out_trade_no"),
            rs.getString("out_refund_no"),
            rs.getString("channel_txn_id"),
            Money.ofCents(rs.getLong("local_amount")),
            Money.ofCents(rs.getLong("channel_amount")),
            rs.getString("detail"),
            rs.getBoolean("asset_loss_risk"));
        return new ReconcileDiffRecord(
            rs.getLong("id"),
            rs.getLong("batch_id"),
            diff,
            rs.getString("status"),
            rs.getString("handled_by"),
            rs.getString("handling_action"),
            rs.getString("handled_note"),
            rs.getString("attachment_path"),
            UtcTimes.readInstant(rs, "handled_at"));
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** staging 行快照（带主键，用于 keyset 推进；端口只暴露 {@link BillRow}）。 */
    private record StagingRow(long id, BillRow row) {
    }

    /** 把内部快照迭代器适配成端口需要的类型。 */
    private static final class MappingIterator<S, T> implements Iterator<T> {

        private final Iterator<S> source;
        private final Function<S, T> mapper;

        private MappingIterator(Iterator<S> source, Function<S, T> mapper) {
            this.source = source;
            this.mapper = mapper;
        }

        @Override
        public boolean hasNext() {
            return source.hasNext();
        }

        @Override
        public T next() {
            if (!source.hasNext()) {
                throw new NoSuchElementException("快照流已遍历完毕");
            }
            return mapper.apply(source.next());
        }
    }
}
