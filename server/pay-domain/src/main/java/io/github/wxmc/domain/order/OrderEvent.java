package io.github.wxmc.domain.order;

/**
 * 驱动订单状态迁移的业务事件。事件名即审计日志中的 {@code event} 字段。
 */
public enum OrderEvent {

    /** 本地单已取得渠道支付凭证（prepay_id / code_url）。 */
    PREPAY_CREATED,
    /** 渠道确认收款（回调 / 主动查单 / 人工 / 对账）。 */
    PAY_SUCCEEDED,
    /** 渠道明确返回支付失败。 */
    PAY_FAILED,
    /** 关单（超时关单或用户/运营主动关闭）。 */
    ORDER_CLOSED,
    /** 发起退款（占用可退余额）。 */
    REFUND_REQUESTED,
    /** 渠道确认退款成功。 */
    REFUND_SUCCEEDED,
    /** 渠道确认退款失败且已终结。 */
    REFUND_FAILED
}
