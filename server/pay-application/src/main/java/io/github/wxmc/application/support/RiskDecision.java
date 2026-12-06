package io.github.wxmc.application.support;

/**
 * 风控判定结果（企划书 11.10）。
 *
 * @param allowed          是否放行
 * @param requiresApproval 是否需要第二人复核
 * @param ruleCode        命中规则码（写审计，便于复盘）
 * @param reason          人可读原因（返回给操作人，不含内部细节）
 */
public record RiskDecision(boolean allowed, boolean requiresApproval, String ruleCode, String reason) {

    public static RiskDecision pass() {
        return new RiskDecision(true, false, null, null);
    }

    public static RiskDecision approval(String ruleCode, String reason) {
        return new RiskDecision(true, true, ruleCode, reason);
    }

    public static RiskDecision block(String ruleCode, String reason) {
        return new RiskDecision(false, false, ruleCode, reason);
    }
}
