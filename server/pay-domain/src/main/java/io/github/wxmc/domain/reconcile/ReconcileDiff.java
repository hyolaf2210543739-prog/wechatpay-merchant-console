package io.github.wxmc.domain.reconcile;

import io.github.wxmc.domain.money.Money;

/**
 * 一条对账差异（写入 {@code reconcile_detail}，并生成差异工单）。
 *
 * @param diffCode      差异码
 * @param outTradeNo    商户订单号（可能为先渠道侧才有的"长款"，仍保留渠道单号便于追溯）
 * @param outRefundNo   退款单号（退款类差异才有）
 * @param channelTxnId  渠道交易单号
 * @param localAmount   本地金额（无则 0）
 * @param channelAmount 渠道金额（无则 0）
 * @param detail        人可读说明，直接进工单
 * @param assetLossRisk 是否可能资损
 */
public record ReconcileDiff(
    DiffCode diffCode,
    String outTradeNo,
    String outRefundNo,
    String channelTxnId,
    Money localAmount,
    Money channelAmount,
    String detail,
    boolean assetLossRisk
) {

    public static ReconcileDiff of(DiffCode code, String outTradeNo, String channelTxnId,
                                   Money localAmount, Money channelAmount, String detail) {
        return new ReconcileDiff(code, outTradeNo, null, channelTxnId, localAmount, channelAmount,
            detail, code.assetLossRisk());
    }

    /** 金额差（渠道 − 本地）。 */
    public Money amountGap() {
        return channelAmount.minus(localAmount);
    }
}
