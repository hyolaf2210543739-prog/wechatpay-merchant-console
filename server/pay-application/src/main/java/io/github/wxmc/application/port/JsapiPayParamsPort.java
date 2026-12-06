package io.github.wxmc.application.port;

import java.util.Map;

/**
 * 小程序支付参数（paySign 等）生成端口。
 *
 * <p>为什么放在 adapter 而不是应用层：签名需要<b>商户 API 私钥</b>，
 * 而私钥的解封属于"密钥使用"这一类敏感动作，必须集中在渠道适配层
 * 并由 {@code SecretCipher} 记账（企划书 11.3 解密审计）。</p>
 */
public interface JsapiPayParamsPort {

    /**
     * 生成 {@code wx.requestPayment} 所需的全部参数。
     *
     * @param merchantId 收款商户（决定用哪把私钥）
     * @param appId      小程序 appid（必须与 prepay_id 同源，否则报 appid 不一致）
     * @param prepayId   下单得到的 prepay_id
     */
    Map<String, String> buildPayParams(long merchantId, String appId, String prepayId);
}
