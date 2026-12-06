package io.github.wxmc.domain.rbac;

/**
 * 数据权限类型：决定"这个人能看到哪些商户/门店的数据"。
 *
 * <p>服务端一律由会话推导，绝不接受前端传入的 merchant_id 决定范围（企划书 11.6 A01）。</p>
 */
public enum DataScopeType {

    /** 全公司。 */
    ALL,
    /** 指定商户（可多选）。 */
    MERCHANT,
    /** 指定门店（可多选，隐含其所属商户）。 */
    STORE
}
