package io.github.wxmc.adapter.wechat.auth;

/**
 * 微信支付 APIv3 的固定头名与签名方案名。
 *
 * <p>这些字符串是协议常量，散落在各处最容易被拼错（例如把 {@code Wechatpay-Serial} 写成
 * {@code Wechatpay-Serial-Number}），且错了之后表现只是"验签一直失败"，极难排查。
 * 因此集中一处，并禁止在其它类里写字面量。</p>
 */
public final class WechatPayHeaders {

    /** Authorization 方案名（企划书 11.8：签名算法 WECHATPAY2-SHA256-RSA2048）。 */
    public static final String SCHEMA = "WECHATPAY2-SHA256-RSA2048";

    public static final String AUTHORIZATION = "Authorization";
    public static final String ACCEPT = "Accept";
    public static final String CONTENT_TYPE = "Content-Type";
    public static final String USER_AGENT = "User-Agent";

    /** 回调/应答签名。 */
    public static final String WECHATPAY_SIGNATURE = "Wechatpay-Signature";
    /** 回调/应答签名使用的平台证书序列号（按它选证书验签）。 */
    public static final String WECHATPAY_SERIAL = "Wechatpay-Serial";
    /** 回调/应答时间戳（秒），用于 ±5 分钟窗口校验。 */
    public static final String WECHATPAY_TIMESTAMP = "Wechatpay-Timestamp";
    /** 回调/应答随机串。 */
    public static final String WECHATPAY_NONCE = "Wechatpay-Nonce";
    /** 回调签名类型，正常值即 {@link #SCHEMA}。 */
    public static final String WECHATPAY_SIGNATURE_TYPE = "Wechatpay-Signature-Type";

    /** 微信返回的请求标识，出问题时要凭它找微信侧日志。 */
    public static final String REQUEST_ID = "Request-ID";

    public static final String APPLICATION_JSON = "application/json";

    private WechatPayHeaders() {
    }
}
