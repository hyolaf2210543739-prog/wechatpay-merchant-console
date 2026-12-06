package io.github.wxmc.domain.channel;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 原始回调报文（未验签、未解密）。
 *
 * @param merchantId 本系统路由到的商户（回调 URL 携带商户标识，由网关层解析）
 */
public record RawNotify(long merchantId, Map<String, String> headers, byte[] body) {

    /** 报文大小上限 64KB（企划书 11.8 第 1 步）。 */
    public static final int MAX_BODY_BYTES = 64 * 1024;

    public RawNotify {
        headers = Map.copyOf(headers);
        body = body.clone();
    }

    /** 返回副本：原始报文用于验签，被外部改写会让"验签通过但内容不同"成为可能。 */
    @Override
    public byte[] body() {
        return body.clone();
    }

    public boolean withinSizeLimit() {
        return body.length <= MAX_BODY_BYTES;
    }

    public String header(String name) {
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name)) {
                return entry.getValue();
            }
        }
        return null;
    }

    public String bodyAsString() {
        return new String(body, StandardCharsets.UTF_8);
    }
}
