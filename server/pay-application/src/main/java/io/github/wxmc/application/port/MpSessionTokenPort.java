package io.github.wxmc.application.port;

import java.time.Instant;
import java.util.Optional;

/**
 * 小程序端自建登录态令牌端口（企划书 8：小程序端自建登录态）。
 *
 * <p>与管理端 JWT 分开：小程序令牌只代表"某个 appid 下的某个用户"，
 * 绝不能用于管理端接口；两者用不同的 typ 声明隔离，互不通用。</p>
 */
public interface MpSessionTokenPort {

    IssuedMpToken issue(long mpUserId, String appId, String openid);

    Optional<MpClaims> parse(String token);

    /**
     * 签发结果。
     */
    record IssuedMpToken(String token, Instant expiresAt) {
    }

    /**
     * 令牌声明。
     */
    record MpClaims(long mpUserId, String appId, String openid, Instant expiresAt) {
    }
}
