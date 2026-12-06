package io.github.wxmc.domain.channel;

/**
 * 支付方式。服务商模式与普通模式的接口差异见 docs/miniprogram.md 第 1 节。
 */
public enum PayMethod {

    /** 小程序 / 公众号内 JSAPI 支付。 */
    JSAPI(true),
    /** 扫码支付（Native）。 */
    NATIVE(false),
    /** H5（手机浏览器）。 */
    H5(false),
    /** APP 支付。 */
    APP(false);

    private final boolean requiresOpenId;

    PayMethod(boolean requiresOpenId) {
        this.requiresOpenId = requiresOpenId;
    }

    public boolean requiresOpenId() {
        return requiresOpenId;
    }
}
