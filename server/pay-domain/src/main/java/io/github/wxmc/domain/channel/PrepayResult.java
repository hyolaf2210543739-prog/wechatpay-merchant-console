package io.github.wxmc.domain.channel;

import java.time.Instant;
import java.util.Objects;

/**
 * 下单结果。
 *
 * @param prepayId  微信 prepay_id（JSAPI）
 * @param codeUrl   二维码链接（Native）
 * @param expireAt  过期时间
 * @param rawJson   渠道原始响应（留痕，敏感字段已脱敏）
 */
public record PrepayResult(String prepayId, String codeUrl, Instant expireAt, String rawJson) {

    public PrepayResult {
        Objects.requireNonNull(rawJson, "rawJson");
    }
}
