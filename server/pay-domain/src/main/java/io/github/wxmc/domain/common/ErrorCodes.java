package io.github.wxmc.domain.common;

/**
 * 全局错误码分段（企划书 8 · 接口设计规范）。
 *
 * <pre>
 *   1xxxx 通用 / 认证
 *   2xxxx 商户与证书
 *   3xxxx 订单
 *   4xxxx 退款
 *   5xxxx 对账
 *   6xxxx 报表与看板
 *   7xxxx 权限与审计
 * </pre>
 *
 * <p>约定：{@code message} 面向调用方，绝不携带堆栈、SQL、内部路径（附录 A）。</p>
 */
public final class ErrorCodes {

    // ---- 1xxxx 通用 ----
    public static final String PARAM_INVALID = "10001";
    public static final String UNAUTHENTICATED = "10002";
    public static final String FORBIDDEN = "10003";
    public static final String RATE_LIMITED = "10004";
    public static final String IDEMPOTENCY_CONFLICT = "10005";
    public static final String NOT_FOUND = "10006";
    public static final String INTERNAL_ERROR = "10007";
    public static final String MFA_REQUIRED = "10008";
    public static final String TOKEN_REUSED = "10009";

    // ---- 2xxxx 商户与证书 ----
    public static final String MERCHANT_NOT_FOUND = "20001";
    public static final String MERCHANT_DISABLED = "20002";
    public static final String MERCHANT_APPID_NOT_BOUND = "20003";
    public static final String CERT_EXPIRED = "20004";
    public static final String CERT_ROTATE_FAILED = "20005";
    public static final String SECRET_DECRYPT_FAILED = "20006";
    public static final String SECRET_KEK_UNKNOWN = "20007";

    // ---- 3xxxx 订单 ----
    public static final String ORDER_NOT_FOUND = "30001";
    public static final String ORDER_DUPLICATED = "30002";
    public static final String ORDER_STATE_ILLEGAL = "30003";
    public static final String ORDER_AMOUNT_INVALID = "30004";
    public static final String ORDER_ALREADY_PAID = "30005";
    public static final String ORDER_CHANNEL_ERROR = "30006";
    public static final String ORDER_CLOSED = "30007";

    // ---- 4xxxx 退款 ----
    public static final String REFUND_NOT_FOUND = "40001";
    public static final String REFUND_AMOUNT_EXCEEDED = "40002";
    public static final String REFUND_STATE_ILLEGAL = "40003";
    public static final String REFUND_NEEDS_APPROVAL = "40004";
    public static final String REFUND_DUPLICATED = "40005";

    // ---- 5xxxx 对账 ----
    public static final String BILL_DOWNLOAD_FAILED = "50001";
    public static final String BILL_FORMAT_INVALID = "50002";
    public static final String BILL_SUMMARY_MISMATCH = "50003";
    public static final String RECONCILE_BATCH_NOT_FOUND = "50004";
    public static final String RECONCILE_DIFF_NOT_FOUND = "50005";
    public static final String RECONCILE_ALREADY_CLOSED = "50006";

    // ---- 6xxxx 报表 ----
    public static final String REPORT_RANGE_INVALID = "60001";

    // ---- 7xxxx 权限与审计 ----
    public static final String PERMISSION_DENIED = "70001";
    public static final String DATA_SCOPE_DENIED = "70002";
    public static final String AUDIT_CHAIN_BROKEN = "70003";
    public static final String LOGIN_LOCKED = "70004";
    public static final String MFA_INVALID = "70005";

    private ErrorCodes() {
    }
}
