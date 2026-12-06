package io.github.wxmc.adapter.wechat.api;

import io.github.wxmc.domain.channel.RefundState;
import io.github.wxmc.domain.channel.TradeState;
import java.util.Locale;

/**
 * 微信原始状态串 → domain 标准状态的唯一转换点。
 *
 * <p>为什么不让每个调用点各自 {@code switch}：微信的状态值大小写不规范（历史报文出现过
 * {@code SUCCESS} 与 {@code success} 混用），而且"未知状态怎么办"是安全决策——
 * 交易侧必须映射成 {@link TradeState#UNKNOWN}（保守：不据此改单），
 * 退款侧必须映射成 {@link RefundState#PROCESSING}（保守：继续查单收敛，而不是判定失败）。
 * 这种"不确定时往哪边倒"的策略只应存在一处。</p>
 */
public final class WechatTradeStates {

    private WechatTradeStates() {
    }

    /**
     * 交易状态映射。无法识别的值一律 {@link TradeState#UNKNOWN}：宁可后续再查一次单，
     * 也不能把"看不懂的状态"当成支付成功或失败去改账。
     */
    public static TradeState toTradeState(String wechatState) {
        if (wechatState == null || wechatState.isBlank()) {
            return TradeState.UNKNOWN;
        }
        return switch (wechatState.toUpperCase(Locale.ROOT)) {
            case "SUCCESS" -> TradeState.SUCCESS;
            case "REFUND" -> TradeState.REFUND;
            case "NOTPAY" -> TradeState.NOTPAY;
            case "CLOSED" -> TradeState.CLOSED;
            case "REVOKED" -> TradeState.REVOKED;
            case "USERPAYING" -> TradeState.USERPAYING;
            case "PAYERROR" -> TradeState.PAYERROR;
            default -> TradeState.UNKNOWN;
        };
    }

    /**
     * 退款状态映射：{@code SUCCESS / CLOSED / PROCESSING / ABNORMAL}。
     *
     * <p>未知值映射成 {@link RefundState#PROCESSING}（并会在调用点记 warn 日志）：
     * 退款是"钱要不要退"的问题，未知状态下最安全的动作是继续查询收敛，
     * 而不是擅自判定成功（可能重复退款）或失败（用户拿不到钱）。
     */
    public static RefundState toRefundState(String wechatStatus) {
        if (wechatStatus == null || wechatStatus.isBlank()) {
            return RefundState.PROCESSING;
        }
        return switch (wechatStatus.toUpperCase(Locale.ROOT)) {
            case "SUCCESS" -> RefundState.SUCCESS;
            case "CLOSED" -> RefundState.CLOSED;
            case "PROCESSING" -> RefundState.PROCESSING;
            case "ABNORMAL" -> RefundState.ABNORMAL;
            default -> RefundState.PROCESSING;
        };
    }
}
