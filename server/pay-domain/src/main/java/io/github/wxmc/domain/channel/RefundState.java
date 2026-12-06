package io.github.wxmc.domain.channel;

/**
 * 渠道退款状态（标准化）。
 */
public enum RefundState {

    /** 退款成功。 */
    SUCCESS,
    /** 退款处理中（异步，需查询收敛）。 */
    PROCESSING,
    /** 退款关闭/失败。 */
    CLOSED,
    /** 退款异常（需人工介入，如银行卡已注销）。 */
    ABNORMAL
}
