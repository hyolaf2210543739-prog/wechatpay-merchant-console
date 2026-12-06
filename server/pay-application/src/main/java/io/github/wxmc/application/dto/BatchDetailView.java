package io.github.wxmc.application.dto;

import io.github.wxmc.application.port.ReconcileRepository;
import java.time.Instant;

/**
 * 对账批次详情（含差异汇总）。差异笔数非零即应出现在监控大盘上（企划书 13.8）。
 */
public record BatchDetailView(
    long id,
    long merchantId,
    String billType,
    String billDate,
    String status,
    long totalCount,
    long totalAmountCents,
    String fileHash,
    String failureReason,
    Instant createdAt,
    Instant finishedAt,
    long diffTotal,
    long diffOpen,
    long assetLossRiskCount,
    String fileName,
    String storagePath
) {

    public static BatchDetailView of(ReconcileRepository.ReconcileBatch batch, ReconcileRepository.DiffSummary summary,
                                     ReconcileRepository.BillFileRecord file) {
        return new BatchDetailView(batch.id(), batch.merchantId(), batch.billType().name(),
            batch.billDate().toString(), batch.status(), batch.totalCount(), batch.totalAmountCents(),
            batch.fileHash(), batch.failureReason(), batch.createdAt(), batch.finishedAt(),
            summary.total(), summary.open(), summary.assetLossRisk(),
            file == null ? null : file.fileName(), file == null ? null : file.storagePath());
    }
}
