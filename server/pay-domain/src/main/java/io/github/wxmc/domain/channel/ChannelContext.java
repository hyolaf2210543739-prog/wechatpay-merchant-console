package io.github.wxmc.domain.channel;

import io.github.wxmc.domain.merchant.MerchantType;

/**
 * 渠道调用所需的商户上下文。
 *
 * <p>服务商模式与普通模式的参数差异全部收敛在这一份上下文里（企划书 10.1）：
 * 普通模式只用 {@code merchantNo + appId}；
 * 服务商模式用 {@code serviceProviderNo + subMerchantNo + spAppId + subAppId}。
 * 适配层据此决定调用 {@code /v3/pay/transactions/*} 还是 {@code /v3/pay/partner/transactions/*}。</p>
 *
 * @param merchantId       本地商户主键（审计与日志用）
 * @param merchantNo       收款商户号（普通商户 = mchid；特约商户 = sub_mchid）
 * @param merchantType     商户类型
 * @param serviceProviderNo 服务商商户号（普通商户模式为空）
 * @param appId            当前小程序/应用 appid（服务商模式下为 sp_appid）
 * @param subAppId         特约商户小程序 appid（普通模式为空）
 */
public record ChannelContext(
    long merchantId,
    String merchantNo,
    MerchantType merchantType,
    String serviceProviderNo,
    String appId,
    String subAppId
) {

    public boolean partnerMode() {
        return merchantType == MerchantType.SERVICE_PROVIDER || merchantType == MerchantType.SUB_MERCHANT;
    }

    /** 特约商户的场景必须同时具备 sp_* 与 sub_* 参数。 */
    public boolean hasCompletePartnerParams() {
        return serviceProviderNo != null && !serviceProviderNo.isBlank()
            && merchantNo != null && !merchantNo.isBlank();
    }
}
