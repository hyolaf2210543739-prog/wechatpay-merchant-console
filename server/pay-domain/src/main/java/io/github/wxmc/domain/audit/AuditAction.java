package io.github.wxmc.domain.audit;

/**
 * 必审事件清单（企划书 13.5）。审计动作必须是枚举，
 * 否则"要不要审计"会变成每个开发者自由心证，最后一定漏。
 */
public enum AuditAction {

    LOGIN("登录"),
    LOGIN_FAIL("登录失败"),
    LOGOUT("登出"),
    MFA_BIND("MFA 绑定"),
    MFA_UNBIND("MFA 解绑"),
    PASSWORD_CHANGE("修改密码"),
    ROLE_CHANGE("角色与权限变更"),
    DATA_SCOPE_CHANGE("数据范围变更"),
    MERCHANT_CREATE("商户新增"),
    MERCHANT_UPDATE("商户修改"),
    MERCHANT_DISABLE("商户停用"),
    MERCHANT_ENABLE("商户启用"),
    CERT_IMPORT("证书导入"),
    CERT_ROTATE("证书轮换"),
    CERT_REVOKE("证书销毁"),
    SECRET_DECRYPT("密钥解密"),
    ORDER_CREATE("创建订单"),
    ORDER_CLOSE("关闭订单"),
    ORDER_MANUAL_FIX("人工改单"),
    REFUND_CREATE("发起退款"),
    REFUND_APPROVE("退款复核"),
    RECONCILE_DOWNLOAD("账单下载"),
    RECONCILE_HANDLE("对账差异处理"),
    RECONCILE_CLOSE("对账批次关闭"),
    DATA_EXPORT("数据导出"),
    CONFIG_CHANGE("系统配置变更"),
    AUDIT_CHAIN_CHECK("审计链校验"),
    RATE_LIMIT_TRIP("限流触发"),
    RISK_BLOCK("风控拦截");

    private final String label;

    AuditAction(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
