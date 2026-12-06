package io.github.wxmc.adapter.wechat.http;

import java.util.Map;
import java.util.Objects;

/**
 * 一次待执行的 HTTP 请求（值对象，只描述不执行）。
 *
 * <p>为什么要在适配层定义自己的请求对象而不是直接用 JDK 的 {@code HttpRequest}：
 * JDK 的 {@code HttpRequest} 只能由 {@code HttpClient} 发出，测试里无法"先构造再断言"。
 * 这里把"请求内容"与"如何发送"拆开，{@link WechatHttpClient} 就是那个可替换的接缝——
 * 单测里换成 Mock 实现即可保证绝不访问真实网络。</p>
 *
 * @param method  HTTP 方法
 * @param url     绝对 URL（含必要 query）
 * @param headers 请求头，大小写不敏感读取
 * @param body    请求体字节；GET 时为长度为 0 的数组（不是 null，避免各处判空）
 */
public record WechatHttpRequest(WechatHttpMethod method, String url, Map<String, String> headers, byte[] body) {

    public WechatHttpRequest {
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(url, "url");
        if (url.isBlank()) {
            throw new IllegalArgumentException("url 不能为空");
        }
        headers = headers == null ? Map.of() : Map.copyOf(headers);
        body = body == null ? new byte[0] : body.clone();
    }

    public static WechatHttpRequest get(String url, Map<String, String> headers) {
        return new WechatHttpRequest(WechatHttpMethod.GET, url, headers, new byte[0]);
    }

    public static WechatHttpRequest post(String url, Map<String, String> headers, byte[] body) {
        return new WechatHttpRequest(WechatHttpMethod.POST, url, headers, body == null ? new byte[0] : body);
    }

    /** 请求头按名字读取，大小写不敏感（HTTP 头不区分大小写，但 Map 区分）。 */
    public String header(String name) {
        if (name == null) {
            return null;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /** 覆盖读法：防止内容被意外写入日志（可能含 openid 等 L3 数据）。 */
    @Override
    public String toString() {
        return method.name() + " " + url + " (body=" + body.length + "B)";
    }
}
