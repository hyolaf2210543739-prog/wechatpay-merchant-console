package io.github.wxmc.application.fake;

import io.github.wxmc.application.port.BillStorage;
import io.github.wxmc.application.port.ReconcileRepository;
import io.github.wxmc.domain.reconcile.BillRow;
import io.github.wxmc.domain.reconcile.BillType;
import io.github.wxmc.domain.reconcile.DiffCode;
import io.github.wxmc.domain.reconcile.LocalOrderSnapshot;
import io.github.wxmc.domain.reconcile.LocalRefundSnapshot;
import io.github.wxmc.domain.reconcile.ReconcileDiff;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 内存对账仓储：批次、原文件、staging 行、差异明细。
 *
 * <p>staging 行必须按单号<b>升序</b>返回（归并比对的正确性前提），
 * 本地快照流必须按 {@code merchantId} 隔离（跨商户混流会被判成短款）。</p>
 */
public final class FakeReconcileRepository implements ReconcileRepository {

    private final Map<Long, ReconcileBatch> batches = new LinkedHashMap<>();
    private final Map<Long, BillFileRecord> billFiles = new LinkedHashMap<>();
    private final Map<Long, List<BillRow>> stagingRows = new LinkedHashMap<>();
    private final Map<Long, ReconcileDiffRecord> diffs = new LinkedHashMap<>();
    private final Map<Long, List<LocalOrderSnapshot>> localOrders = new LinkedHashMap<>();
    private final Map<Long, List<LocalRefundSnapshot>> localRefunds = new LinkedHashMap<>();
    private final CallLog log;
    private long batchSequence;
    private long diffSequence;

    public FakeReconcileRepository() {
        this(new CallLog());
    }

    public FakeReconcileRepository(CallLog log) {
        this.log = log;
    }

    public CallLog log() {
        return log;
    }

    @Override
    public long createBatch(ReconcileBatch batch) {
        long id = ++batchSequence;
        batches.put(id, new ReconcileBatch(id, batch.merchantId(), batch.billType(), batch.billDate(),
            batch.fileHash(), batch.totalCount(), batch.totalAmountCents(), batch.status(),
            batch.failureReason(), batch.createdAt(), batch.finishedAt()));
        log.record("reconcile.createBatch:" + id);
        return id;
    }

    @Override
    public boolean updateBatch(ReconcileBatch batch) {
        if (!batches.containsKey(batch.id())) {
            return false;
        }
        batches.put(batch.id(), batch);
        log.record("reconcile.updateBatch:" + batch.status());
        return true;
    }

    @Override
    public Optional<ReconcileBatch> findBatch(long id) {
        return Optional.ofNullable(batches.get(id));
    }

    @Override
    public Optional<ReconcileBatch> findBatchByDate(long merchantId, BillType billType, LocalDate billDate) {
        return batches.values().stream()
            .filter(batch -> batch.merchantId() == merchantId && batch.billType() == billType
                && batch.billDate().equals(billDate))
            .findFirst();
    }

    @Override
    public List<ReconcileBatch> findBatches(LocalDate billDate) {
        return batches.values().stream().filter(batch -> batch.billDate().equals(billDate)).toList();
    }

    @Override
    public Optional<ReconcileBatch> findLatestBatch() {
        return batches.isEmpty() ? Optional.empty() : Optional.of(batches.get(batchSequence));
    }

    @Override
    public void saveBillFile(long batchId, BillFileRecord file) {
        billFiles.put(batchId, file);
        log.record("reconcile.saveBillFile:" + file.fileName());
    }

    @Override
    public Optional<BillFileRecord> findBillFile(long batchId) {
        return Optional.ofNullable(billFiles.get(batchId));
    }

    @Override
    public void saveStagingRows(long batchId, List<BillRow> rows) {
        stagingRows.put(batchId, List.copyOf(rows));
    }

    @Override
    public Iterator<BillRow> streamStagingRows(long batchId) {
        return stagingRows.getOrDefault(batchId, List.of()).stream()
            .sorted(Comparator.comparing(BillRow::key))
            .iterator();
    }

    @Override
    public int saveDiffs(long batchId, List<ReconcileDiff> items) {
        for (ReconcileDiff diff : items) {
            long id = ++diffSequence;
            diffs.put(id, new ReconcileDiffRecord(id, batchId, diff, "OPEN", null, null, null, null, null));
        }
        log.record("reconcile.saveDiffs:" + items.size());
        return items.size();
    }

    @Override
    public List<ReconcileDiffRecord> listDiffs(long batchId, DiffCode diffCode, boolean onlyOpen) {
        return diffs.values().stream()
            .filter(record -> record.batchId() == batchId)
            .filter(record -> diffCode == null || record.diff().diffCode() == diffCode)
            .filter(record -> !onlyOpen || "OPEN".equals(record.status()))
            .toList();
    }

    @Override
    public Optional<ReconcileDiffRecord> findDiff(long diffId) {
        return Optional.ofNullable(diffs.get(diffId));
    }

    @Override
    public void handleDiff(DiffRecord record) {
        ReconcileDiffRecord stored = diffs.get(record.id());
        if (stored == null) {
            return;
        }
        diffs.put(record.id(), new ReconcileDiffRecord(stored.id(), stored.batchId(), stored.diff(),
            record.status(), record.handledBy(), record.handlingAction(), record.note(), record.attachmentPath(),
            record.handledAt()));
        log.record("reconcile.handleDiff:" + record.handlingAction());
    }

    @Override
    public DiffSummary summarize(long batchId) {
        List<ReconcileDiffRecord> records = listDiffs(batchId, null, false);
        long open = records.stream().filter(record -> "OPEN".equals(record.status())).count();
        long risk = records.stream().filter(record -> record.diff().assetLossRisk()).count();
        return new DiffSummary(records.size(), open, risk);
    }

    @Override
    public long countOpenDiffs() {
        return diffs.values().stream().filter(record -> "OPEN".equals(record.status())).count();
    }

    @Override
    public Iterator<LocalOrderSnapshot> streamLocalOrders(long merchantId, Instant dayStart, Instant dayEnd) {
        return localOrders.getOrDefault(merchantId, List.of()).stream()
            .sorted(Comparator.comparing(LocalOrderSnapshot::outTradeNo))
            .iterator();
    }

    @Override
    public Iterator<LocalRefundSnapshot> streamLocalRefunds(long merchantId, Instant dayStart, Instant dayEnd) {
        return localRefunds.getOrDefault(merchantId, List.of()).stream()
            .sorted(Comparator.comparing(LocalRefundSnapshot::outRefundNo))
            .iterator();
    }

    public void seedLocalOrders(long merchantId, LocalOrderSnapshot... snapshots) {
        localOrders.put(merchantId, new ArrayList<>(List.of(snapshots)));
    }

    public void seedLocalRefunds(long merchantId, LocalRefundSnapshot... snapshots) {
        localRefunds.put(merchantId, new ArrayList<>(List.of(snapshots)));
    }

    public List<ReconcileDiffRecord> allDiffs() {
        return List.copyOf(diffs.values());
    }

    /** 账单原文件存储的内存实现：留痕 + SHA256 一致性可校验（企划书 13.2 第 3 步）。 */
    public static final class Storage implements BillStorage {

        private final Map<String, byte[]> files = new LinkedHashMap<>();

        @Override
        public String store(String fileName, byte[] content, String contentType) {
            String path = "mem://bill/" + fileName;
            files.put(path, content.clone());
            return path;
        }

        @Override
        public byte[] load(String storagePath) {
            byte[] content = files.get(storagePath);
            return content == null ? new byte[0] : content.clone();
        }

        public int size() {
            return files.size();
        }

        public String textOf(String storagePath) {
            return new String(load(storagePath), StandardCharsets.UTF_8);
        }
    }
}
