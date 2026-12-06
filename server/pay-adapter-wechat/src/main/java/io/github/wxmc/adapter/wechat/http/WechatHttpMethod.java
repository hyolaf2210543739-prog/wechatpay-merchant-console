package io.github.wxmc.adapter.wechat.http;

/**
 * 微信支付 APIv3 用到的最小 HTTP 方法集合。
 *
 * <p>刻意不复用 {@code java.net.http.HttpRequest.BodyPublishers} 或第三方枚举：
 * 待签名串的第一个字段就是"HTTP 方法的大写形式"，把它收敛成一个只含大写名的枚举，
 * 可以从类型层面消灭"签名用了 get、请求发了 GET"这类只在生产才暴露的签名失败。</p>
 */
public enum WechatHttpMethod {

    GET,
    POST;

    /** 待签名串首行使用的方法名（大写）。 */
    public String verb() {
        return name();
    }
}
