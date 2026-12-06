package io.github.wxmc.application.port;

import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.rbac.Permission;
import java.time.Instant;
import java.util.Set;

/**
 * 访问令牌签发与校验端口（实现用 JWT + RS256/HS256，位于 adapter-web）。
 *
 * <p>把 JWT 细节挡在应用层之外，是为了让"令牌里放什么"变成纯业务决策。</p>
 */
public interface TokenIssuer {

    IssuedAccessToken issueAccessToken(long userId, String username, Set<String> roles,
                                       Set<Permission> permissions, DataScope scope, boolean mfaBound);

    /** 校验并解析；非法/过期返回空。 */
    java.util.Optional<AccessClaims> parse(String accessToken);

    /** MFA 挑战令牌（登录密码通过但尚未完成二次验证）。 */
    String issueMfaChallenge(long userId, String username, Instant expiresAt);

    java.util.Optional<MfaChallenge> parseMfaChallenge(String challengeToken);

    /**
     * 签发结果。
     */
    record IssuedAccessToken(String token, String jti, Instant expiresAt) {
    }

    /**
     * 访问令牌声明。
     */
    record AccessClaims(long userId, String username, Set<String> roles, Set<Permission> permissions,
                        DataScope scope, boolean mfaBound, Instant expiresAt) {
    }

    /**
     * MFA 挑战声明。
     */
    record MfaChallenge(long userId, String username, Instant expiresAt) {
    }
}
