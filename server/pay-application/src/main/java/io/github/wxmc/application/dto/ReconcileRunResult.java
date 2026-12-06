package io.github.wxmc.application.dto;

import java.util.List;

/**
 * 一次对账运行的结果汇总（供管理端展示"今天对账跑成什么样了"）。
 */
public record ReconcileRunResult(
    int batchesCreated,
    int batchesSucceeded,
    int batchesFailed,
    long diffCount,
    long assetLossRiskCount,
    List<String> failures
) {
}
