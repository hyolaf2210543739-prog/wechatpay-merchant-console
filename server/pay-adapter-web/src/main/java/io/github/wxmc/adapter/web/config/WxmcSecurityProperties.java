package io.github.wxmc.adapter.web.config;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 安全相关配置（全部来自环境变量，禁止硬编码默认密钥）。
 *
 * @param jwtSecret      HS256 密钥（≥32 字节），由 {@code WXMC_JWT_SECRET} 注入
 * @param accessTokenTtl 访问令牌有效期（默认 15 分钟，企划书 11.2）
 * @param mfaChallengeTtl MFA 挑战令牌有效期
 * @param allowedOrigins 允许的跨域来源（默认同源部署，留空即不开放跨域）
 * @param ipRateLimitPerSecond 单 IP 每秒请求上限（令牌桶）
 * @param ipRateLimitBurst     单 IP 突发容量
 */
@ConfigurationProperties(prefix = "wxmc.security")
public record WxmcSecurityProperties(
    String jwtSecret,
    Duration accessTokenTtl,
    Duration mfaChallengeTtl,
    List<String> allowedOrigins,
    Integer ipRateLimitPerSecond,
    Integer ipRateLimitBurst
) {

    public WxmcSecurityProperties {
        if (accessTokenTtl == null) {
            accessTokenTtl = Duration.ofMinutes(15);
        }
        if (mfaChallengeTtl == null) {
            mfaChallengeTtl = Duration.ofMinutes(5);
        }
        if (allowedOrigins == null) {
            allowedOrigins = List.of();
        }
        if (ipRateLimitPerSecond == null) {
            ipRateLimitPerSecond = 100;
        }
        if (ipRateLimitBurst == null) {
            ipRateLimitBurst = 200;
        }
    }
}
