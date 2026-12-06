package io.github.wxmc.application.dto;

import io.github.wxmc.domain.reconcile.ReconcileDiff;

/**
 * 差异明细视图（金额单位：分）。
 */
public record ReconcileDiffView(
    long id,
    long batchId,
    String diffCode,
    String diffCodeLabel,
    String outTradeNo,
    String outRefundNo,
    String channelTxnId,
    long localAmountCents,
    long channelAmountCents,
    long amountGapCents,
    String detail,
    String status,
    boolean assetLossRisk,
    boolean autoFixable,
    String handledBy,
    String handlingAction,
    String handledNote
) {

    public static ReconcileDiffView of(long id, long batchId, ReconcileDiff diff, String status,
                                       String handledBy, String handlingAction, String handledNote) {
        return new ReconcileDiffView(id, batchId, diff.diffCode().name(), diff.diffCode().label(),
            diff.outTradeNo(), diff.outRefundNo(), diff.channelTxnId(), diff.localAmount().cents(),
            diff.channelAmount().cents(), diff.amountGap().cents(), diff.detail(), status,
            diff.assetLossRisk(), diff.diffCode().autoFixable(), handledBy, handlingAction, handledNote);
    }
}
