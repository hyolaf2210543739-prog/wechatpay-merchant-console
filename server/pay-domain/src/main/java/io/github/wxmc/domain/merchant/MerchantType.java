package io.github.wxmc.domain.merchant;

/**
 * 商户类型决定接口形态：普通商户走 {@code /v3/pay/transactions/*}，
 * 服务商模式下由服务商代特约商户发起，走 {@code /v3/pay/partner/transactions/*}（企划书 10.1）。
 */
public enum MerchantType {

    /** 普通商户（自己收款）。 */
    NORMAL(true, false, false),
    /** 服务商（代特约商户发起，资金直达特约商户）。 */
    SERVICE_PROVIDER(false, true, false),
    /** 特约商户（子商户，资金落自己账户）。 */
    SUB_MERCHANT(false, false, true);

    private final boolean selfPays;
    private final boolean canPrepayForOthers;
    private final boolean requiresParent;

    MerchantType(boolean selfPays, boolean canPrepayForOthers, boolean requiresParent) {
        this.selfPays = selfPays;
        this.canPrepayForOthers = canPrepayForOthers;
        this.requiresParent = requiresParent;
    }

    public boolean selfPays() {
        return selfPays;
    }

    public boolean canPrepayForOthers() {
        return canPrepayForOthers;
    }

    /** 特约商户必须挂在服务商下面，否则 sub_mchid 无从校验。 */
    public boolean requiresParent() {
        return requiresParent;
    }
}
