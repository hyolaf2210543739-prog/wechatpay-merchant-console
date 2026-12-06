package io.github.wxmc.domain.reconcile;

/**
 * 账单类型。T+1 对账必须三类账单全下（企划书 13.2 第 1 步 / 22.3 验收项）。
 */
public enum BillType {

    /** 交易账单：{@code /v3/bill/tradebill}，{@code bill_type=ALL}。 */
    TRADE("/v3/bill/tradebill", "交易账单"),
    /** 退款账单：{@code /v3/bill/refundbill}。 */
    REFUND("/v3/bill/refundbill", "退款账单"),
    /** 资金账单：{@code /v3/bill/fundflowbill}，用于核对手续费与结算。 */
    FUND("/v3/bill/fundflowbill", "资金账单");

    private final String apiPath;
    private final String label;

    BillType(String apiPath, String label) {
        this.apiPath = apiPath;
        this.label = label;
    }

    public String apiPath() {
        return apiPath;
    }

    public String label() {
        return label;
    }
}
