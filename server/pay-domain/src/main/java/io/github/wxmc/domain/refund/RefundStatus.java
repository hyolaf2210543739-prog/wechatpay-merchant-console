package io.github.wxmc.domain.refund;

/**
 * 退款单状态。与支付单 1:N，每笔退款独立记录（企划书 7.1）。
 */
public enum RefundStatus {

    /** 本地已落单，尚未请求渠道。 */
    CREATED,
    /** 已请求渠道，结果未知（网络超时也落这个状态，靠主动查询收敛）。 */
    PROCESSING,
    /** 渠道确认退款成功。 */
    SUCCESS,
    /** 渠道确认退款终结失败。 */
    FAILED;

    public boolean isTerminal() {
        return this == SUCCESS || this == FAILED;
    }
}
