package io.github.wxmc.domain.reconcile;

/**
 * 对账差异码与处理矩阵（企划书 13.3）。
 *
 * <p>原则：所有修正都以"新增冲正 / 补录记录"实现，绝不 UPDATE 原始记录。
 * 因此本枚举里没有任何 {@code FIX_LOCAL_ROW} 之类的动作，
 * 只有"补录 / 冻结 / 冒泡人工"三类。</p>
 */
public enum DiffCode {

    /** 微信有、本地无：补建订单，来源标 RECONCILE。 */
    D01("长款", "渠道有记录、本地无订单", false, true),
    /** 本地有、微信无：主动查单确认，确无则关单并标 PHANTOM。 */
    D02("短款", "本地有订单、渠道无记录", true, false),
    /** 金额不符：冻结该单，人工核查，禁自动修正。 */
    D03("金额不符", "本地与渠道金额不一致", true, false),
    /** 状态不符：以渠道为准修正，记修正审计。 */
    D04("状态不符", "本地状态与渠道状态不一致", false, true),
    /** 退款差异：本地有退款、渠道无。 */
    D05("退款差异", "本地退款单在渠道账单中不存在", true, false),
    /** 手续费不符：费率配置错，需追溯历史。 */
    D06("手续费不符", "手续费与费率表不一致", true, false),
    /** 重复记录：保留最早，其余标 DUPLICATE。 */
    D07("重复记录", "同一单号出现多条记录", false, true);

    private final String label;
    private final String description;
    private final boolean assetLossRisk;
    private final boolean autoFixable;

    DiffCode(String label, String description, boolean assetLossRisk, boolean autoFixable) {
        this.label = label;
        this.description = description;
        this.assetLossRisk = assetLossRisk;
        this.autoFixable = autoFixable;
    }

    public String label() {
        return label;
    }

    public String description() {
        return description;
    }

    /** 是否可能造成资损——是则必须在上线/值班手册里单列处置人。 */
    public boolean assetLossRisk() {
        return assetLossRisk;
    }

    /** 是否允许系统自动处置（补录/标重复）；D03 等必须人工。 */
    public boolean autoFixable() {
        return autoFixable;
    }
}
