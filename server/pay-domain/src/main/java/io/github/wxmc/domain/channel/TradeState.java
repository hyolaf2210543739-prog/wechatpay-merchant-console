package io.github.wxmc.domain.channel;

/**
 * 渠道侧交易状态（标准化后）。不同支付渠道的原始状态值在适配层被归一到这里，
 * 业务层只认这一套，P2 接入支付宝时无需改动。
 */
public enum TradeState {

    /** 已支付成功。 */
    SUCCESS,
    /** 已支付且发生过退款（微信 side 的 REFUND 状态）。 */
    REFUND,
    /** 未支付。 */
    NOTPAY,
    /** 已关闭。 */
    CLOSED,
    /** 已撤销（付款码支付场景）。 */
    REVOKED,
    /** 用户支付中。 */
    USERPAYING,
    /** 支付失败（如余额不足）。 */
    PAYERROR,
    /** 无法识别（保守处理：不据此改单）。 */
    UNKNOWN;

    public boolean isPaid() {
        return this == SUCCESS || this == REFUND;
    }

    /** 是否"不可能再变成已支付"的终态（可安全关单）。 */
    public boolean isFinalUnpaid() {
        return this == CLOSED || this == REVOKED || this == PAYERROR;
    }
}
