package io.github.wxmc.adapter.wechat.http;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 一次 HTTP 响应（值对象）。
 *
 * <p>保留原始字节而不是提前转成字符串：验签必须对"报文原始字节"做摘要，
 * 先解码再编码回去会在非 UTF-8 或有 BOM 的响应上改变字节，导致验签随机失败。</p>
 *
 * @param statusCode HTTP 状态码
 * @param headers    响应头
 * @param body       响应体原始字节
 */
public record WechatHttpResponse(int statusCode, Map<String, String> headers, byte[] body) {

    public WechatHttpResponse {
        headers = headers == null ? Map.of() : Map.copyOf(headers);
        body = body == null ? new byte[0] : body.clone();
    }

    public static WechatHttpResponse of(int statusCode, Map<String, String> headers, byte[] body) {
        return new WechatHttpResponse(statusCode, headers, body);
    }

    public boolean isSuccessful() {
        return statusCode >= 200 && statusCode < 300;
    }

    public String bodyAsString() {
        return new String(body, StandardCharsets.UTF_8);
    }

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

    @Override
    public String toString() {
        return "HTTP " + statusCode + " (" + body.length + "B)";
    }
}
