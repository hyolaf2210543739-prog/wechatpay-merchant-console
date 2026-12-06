package io.github.wxmc.domain.rbac;

/**
 * 内置角色码。
 *
 * <p>角色是数据（可自定义），但"哪几个角色被系统特殊对待"必须是代码常量——
 * 否则运维改个角色名就悄悄绕过了强制 MFA 或权限边界。</p>
 */
public final class RoleCodes {

    /** 超级管理员：全部权限 + 全量数据。 */
    public static final String SUPER_ADMIN = "SUPER_ADMIN";
    /** 财务：对账、退款复核、报表导出。 */
    public static final String FINANCE = "FINANCE";
    /** 运营：订单查看与人工处置、退款发起。 */
    public static final String OPERATOR = "OPERATOR";
    /** 审计：只读审计日志与订单。 */
    public static final String AUDITOR = "AUDITOR";

    private RoleCodes() {
    }
}
