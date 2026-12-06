package io.github.wxmc.domain.merchant;

/**
 * 商户状态。DISABLED 表示业务侧停用：不允许新建订单，历史订单仍可查、可退款。
 */
public enum MerchantStatus {

    /** 已建档未完成接入（证书未导入 / sub_appid 未绑定）。 */
    PENDING,
    /** 可用。 */
    ACTIVE,
    /** 停用（可恢复）。 */
    DISABLED,
    /** 证书或授权过期，需要重新接入。 */
    EXPIRED;

    public boolean canPrepay() {
        return this == ACTIVE;
    }
}
