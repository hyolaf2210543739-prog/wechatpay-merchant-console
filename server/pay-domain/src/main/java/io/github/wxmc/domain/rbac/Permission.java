package io.github.wxmc.domain.rbac;

/**
 * 功能权限点（RBAC）。码值与前端菜单、后端接口一一对应，避免"菜单能点但接口 403"。
 */
public enum Permission {

    ORDER_READ("order:read", "订单查看"),
    ORDER_MANUAL_FIX("order:fix", "订单人工处置"),
    REFUND_CREATE("refund:create", "发起退款"),
    REFUND_APPROVE("refund:approve", "退款复核"),
    MERCHANT_READ("merchant:read", "商户查看"),
    MERCHANT_MANAGE("merchant:manage", "商户维护"),
    CERT_MANAGE("cert:manage", "证书管理"),
    RECONCILE_READ("reconcile:read", "对账查看"),
    RECONCILE_HANDLE("reconcile:handle", "对账差异处理"),
    REPORT_READ("report:read", "报表查看"),
    DATA_EXPORT("data:export", "数据导出"),
    USER_MANAGE("user:manage", "用户管理"),
    ROLE_MANAGE("role:manage", "角色与权限管理"),
    AUDIT_READ("audit:read", "审计日志查看"),
    CONFIG_MANAGE("config:manage", "系统配置");

    private final String code;
    private final String label;

    Permission(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public static Permission ofCode(String code) {
        for (Permission value : values()) {
            if (value.code.equals(code)) {
                return value;
            }
        }
        throw new IllegalArgumentException("未知权限码: " + code);
    }
}
