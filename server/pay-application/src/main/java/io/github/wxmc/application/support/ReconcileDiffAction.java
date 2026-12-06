package io.github.wxmc.application.support;

/**
 * 差异处理动作（对应企划书 13.3 处理矩阵）。
 *
 * <p>刻意不提供"直接改本地金额"这种动作：所有修正都是<b>新增补录/冲正记录</b>，
 * 否则对账差异会变成"把账改对"而不是"把钱找回来"。</p>
 */
public enum ReconcileDiffAction {

    /** D01 长款：按渠道账单补录订单（来源标 RECONCILE）。 */
    REBUILD_ORDER,
    /** D07 重复记录：保留最早，其余标记重复。 */
    MARK_DUPLICATE,
    /** D04 状态不符：以渠道为准修正本地状态（记修正审计）。 */
    SYNC_STATUS,
    /** D03 金额不符等：冻结该单，等待人工核查（禁止自动修正）。 */
    FREEZE,
    /** 确认无需处理（必须填写理由）。 */
    IGNORE
}
