package io.github.wxmc.application.port;

import io.github.wxmc.domain.reconcile.BillRow;
import io.github.wxmc.domain.reconcile.BillType;
import io.github.wxmc.domain.reconcile.DiffCode;
import io.github.wxmc.domain.reconcile.LocalOrderSnapshot;
import io.github.wxmc.domain.reconcile.LocalRefundSnapshot;
import io.github.wxmc.domain.reconcile.ReconcileDiff;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;

/**
 * 对账仓储端口：批次、账单原始文件、staging 行、差异明细。
 */
public interface ReconcileRepository {

    long createBatch(ReconcileBatch batch);

    boolean updateBatch(ReconcileBatch batch);

    Optional<ReconcileBatch> findBatch(long id);

    Optional<ReconcileBatch> findBatchByDate(long merchantId, BillType billType, LocalDate billDate);

    List<ReconcileBatch> findBatches(LocalDate billDate);

    Optional<ReconcileBatch> findLatestBatch();

    /**
     * 保存账单原始文件（对象存储 + SHA256 留存）。
     */
    void saveBillFile(long batchId, BillFileRecord file);

    Optional<BillFileRecord> findBillFile(long batchId);

    /** 写入 staging 行（解压解析后原样落库，不做业务判断）。 */
    void saveStagingRows(long batchId, List<BillRow> rows);

    /** 按单号升序流式读取 staging 行（供归并比对）。 */
    Iterator<BillRow> streamStagingRows(long batchId);

    /** 保存差异明细，返回写入条数。 */
    int saveDiffs(long batchId, List<ReconcileDiff> diffs);

    List<ReconcileDiffRecord> listDiffs(long batchId, DiffCode diffCode, boolean onlyOpen);

    Optional<ReconcileDiffRecord> findDiff(long diffId);

    /** 差异处理留痕（处理人、方式、备注）。 */
    void handleDiff(DiffRecord diff);

    /** 汇总：批次差异笔数与资损风险笔数。 */
    DiffSummary summarize(long batchId);

    /** 待处理差异总数（监控指标 reconcile_diff_count，非零即告警）。 */
    long countOpenDiffs();

    /**
     * 本地已收款订单快照流（按单号升序，单商户维度）。
     *
     * <p>必须带 merchantId：跨商户混流会把 A 商户的订单判成 B 商户账单的"短款"，
     * 这类错误一旦进差异工单，财务会直接失去对系统的信任。</p>
     */
    Iterator<LocalOrderSnapshot> streamLocalOrders(long merchantId, Instant dayStart, Instant dayEnd);

    /** 本地成功退款单快照流（按退款单号升序，单商户维度）。 */
    Iterator<LocalRefundSnapshot> streamLocalRefunds(long merchantId, Instant dayStart, Instant dayEnd);

    /**
     * 对账批次。
     */
    record ReconcileBatch(
        long id,
        long merchantId,
        BillType billType,
        LocalDate billDate,
        String fileHash,
        long totalCount,
        long totalAmountCents,
        String status,
        String failureReason,
        Instant createdAt,
        Instant finishedAt
    ) {
        public static final String STATUS_RUNNING = "RUNNING";
        public static final String STATUS_SUCCESS = "SUCCESS";
        public static final String STATUS_FAILED = "FAILED";
        public static final String STATUS_CLOSED = "CLOSED";
    }

    /**
     * 账单原始文件留存记录（供事后复核）。
     */
    record BillFileRecord(String fileName, String storagePath, String sha256, long sizeBytes, String contentType) {
    }

    /**
     * 差异明细（含主键与处理状态，管理端据此逐条处理）。
     *
     * @param diff        领域侧的差异内容
     * @param status      OPEN / HANDLED / IGNORED
     */
    record ReconcileDiffRecord(
        long id,
        long batchId,
        ReconcileDiff diff,
        String status,
        String handledBy,
        String handlingAction,
        String handledNote,
        String attachmentPath,
        Instant handledAt
    ) {
    }

    /**
     * 差异处理记录。
     */
    record DiffRecord(
        long id,
        String handlingAction,
        String handledBy,
        String note,
        String attachmentPath,
        String status,
        Instant handledAt
    ) {
    }

    /**
     * 批次差异汇总。
     */
    record DiffSummary(long total, long open, long assetLossRisk) {
    }
}
