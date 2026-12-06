package io.github.wxmc.domain.order;

/**
 * 状态变更的触发来源，写入 {@code order_state_log.source}（企划书 7.2 / 13.6）。
 *
 * <p>这是"这笔钱是谁说了算"的凭证：CALLBACK 可能重复也可能丢失，
 * QUERY 是主动求证，RECONCILE 是渠道账单兜底，MANUAL 必须留人。</p>
 */
public enum OrderSource {

    /** 微信支付回调。 */
    CALLBACK("回调"),
    /** 主动查单补偿（四道闸之第三道）。 */
    QUERY("主动查单"),
    /** 运营/财务人工操作。 */
    MANUAL("人工"),
    /** 日终对账（四道闸之第四道）。 */
    RECONCILE("对账");

    private final String label;

    OrderSource(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
