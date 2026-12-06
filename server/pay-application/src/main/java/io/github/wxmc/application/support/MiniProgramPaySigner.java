package io.github.wxmc.application.support;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.Signature;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 小程序支付参数签名（微信 JSAPI 的 {@code paySign}）。
 *
 * <p>待签名串规则：</p>
 * <pre>
 *   appId\n timeStamp\n nonceStr\n package\n
 * </pre>
 * <p>使用商户 API 私钥做 SHA256withRSA。放在应用层而不是 web 层，
 * 是因为"签名串怎么拼"属于支付协议的一部分，与 HTTP 无关；
 * 私钥本身仍由 adapter 层通过 {@code SecretCipher} 解封后传入（不在应用层解密）。</p>
 */
public class MiniProgramPaySigner {

    private static final String ALGORITHM = "SHA256withRSA";
    private static final String SIGN_TYPE = "RSA";

    /**
     * 生成 {@code wx.requestPayment} 所需参数。
     *
     * @param appId     小程序 appid
     * @param prepayId  微信下单返回的 prepay_id
     * @param privateKey 商户 API 私钥（已解封，调用方负责用后清零）
     * @param timestamp 秒级时间戳
     */
    public Map<String, String> buildPayParams(String appId, String prepayId, PrivateKey privateKey, long timestamp) {
        Objects.requireNonNull(appId, "appId");
        Objects.requireNonNull(prepayId, "prepayId");
        Objects.requireNonNull(privateKey, "privateKey");
        String timeStamp = String.valueOf(timestamp);
        String nonceStr = UUID.randomUUID().toString().replace("-", "").substring(0, 32);
        String packageValue = "prepay_id=" + prepayId;
        String message = appId + "\n" + timeStamp + "\n" + nonceStr + "\n" + packageValue + "\n";
        String paySign = sign(message, privateKey);
        Map<String, String> params = new LinkedHashMap<>();
        params.put("appId", appId);
        params.put("timeStamp", timeStamp);
        params.put("nonceStr", nonceStr);
        params.put("package", packageValue);
        params.put("signType", SIGN_TYPE);
        params.put("paySign", paySign);
        return params;
    }

    private String sign(String message, PrivateKey privateKey) {
        try {
            Signature signature = Signature.getInstance(ALGORITHM);
            signature.initSign(privateKey);
            signature.update(message.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(signature.sign());
        } catch (GeneralSecurityException ex) {
            throw new DomainException(ErrorCodes.ORDER_CHANNEL_ERROR, "支付参数签名失败");
        }
    }
}
