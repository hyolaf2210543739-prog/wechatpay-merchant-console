package io.github.wxmc.domain.order;

/**
 * 支付单状态（企划书 7.2 状态机）。
 *
 * <pre>
 * CREATED ──→ PAYING ──→ PAID ──→ REFUNDING ──┬──→ PARTIAL_REFUNDED
 *    │                                         └──→ REFUNDED
 *    ├──→ CLOSED（超时 / 主动关单）
 *    └──→ PAY_FAILED
 * </pre>
 *
 * <p>{@code CLOSED} 与 {@code REFUNDED} 是终态：任何"事后到账"都必须走对账长款（D01）补录，
 * 不允许把已关闭的单直接改回 {@code PAID}——那会掩盖一笔真实的资金流入。</p>
 */
public enum OrderStatus {

    /** 已落本地单，尚未向渠道下单。 */
    CREATED,
    /** 已取得 prepay_id / 二维码，等待用户支付。 */
    PAYING,
    /** 渠道确认收款。 */
    PAID,
    /** 存在在途退款。 */
    REFUNDING,
    /** 部分退款成功，仍有可退余额。 */
    PARTIAL_REFUNDED,
    /** 全额退款完成，终态。 */
    REFUNDED,
    /** 已关闭（超时或主动），终态。 */
    CLOSED,
    /** 下单失败（渠道拒绝 / 参数错误），可重试。 */
    PAY_FAILED;

    public boolean isTerminal() {
        return this == REFUNDED || this == CLOSED;
    }

    /** 是否已确认收到钱（含后续退款）。 */
    public boolean isPaidLike() {
        return this == PAID || this == REFUNDING || this == PARTIAL_REFUNDED || this == REFUNDED;
    }
}
