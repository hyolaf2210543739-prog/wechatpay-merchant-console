package io.github.wxmc.adapter.web.security;

import io.github.wxmc.application.port.TokenIssuer;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.rbac.DataScopeType;
import io.github.wxmc.domain.rbac.Permission;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.crypto.SecretKey;

/**
 * 访问令牌签发与校验（JWT / HS256）。
 *
 * <p>安全要求落地情况：</p>
 * <ul>
 *   <li>密钥必须来自环境变量且 ≥32 字节，缺失直接启动失败（不提供默认值，防止线上用默认密钥）；</li>
 *   <li>令牌只放"做出授权判断所需的最小集合"：uid、角色、权限点、数据范围；</li>
 *   <li>访问令牌 15 分钟，刷新令牌是另一条一次性链路（见 AuthApplicationService）。</li>
 * </ul>
 */
public class JwtTokenIssuer implements TokenIssuer {

    private static final String CLAIM_USER_ID = "uid";
    private static final String CLAIM_ROLES = "roles";
    private static final String CLAIM_PERMISSIONS = "perms";
    private static final String CLAIM_DATA_SCOPE = "ds";
    private static final String CLAIM_MFA = "mfa";
    private static final String CLAIM_TYPE = "typ";
    private static final String TYPE_ACCESS = "access";
    private static final String TYPE_MFA = "mfa";

    private final SecretKey key;
    private final Duration accessTokenTtl;
    private final Duration mfaChallengeTtl;

    public JwtTokenIssuer(String secret, Duration accessTokenTtl, Duration mfaChallengeTtl) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException(
                "WXMC_JWT_SECRET 未配置或长度不足 32 字节；请用 `openssl rand -base64 48` 生成后写入环境变量");
        }
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.accessTokenTtl = accessTokenTtl;
        this.mfaChallengeTtl = mfaChallengeTtl;
    }

    @Override
    public IssuedAccessToken issueAccessToken(long userId, String username, Set<String> roles,
                                              Set<Permission> permissions, DataScope scope, boolean mfaBound) {
        Instant now = Instant.now();
        Instant expiresAt = now.plus(accessTokenTtl);
        String jti = UUID.randomUUID().toString().replace("-", "");
        String token = Jwts.builder()
            .subject(username)
            .id(jti)
            .claim(CLAIM_USER_ID, userId)
            .claim(CLAIM_ROLES, List.copyOf(roles == null ? Set.of() : roles))
            .claim(CLAIM_PERMISSIONS, permissions == null ? List.of()
                : permissions.stream().map(Permission::code).toList())
            .claim(CLAIM_DATA_SCOPE, encodeScope(scope))
            .claim(CLAIM_MFA, mfaBound)
            .claim(CLAIM_TYPE, TYPE_ACCESS)
            .issuedAt(Date.from(now))
            .expiration(Date.from(expiresAt))
            .signWith(key)
            .compact();
        return new IssuedAccessToken(token, jti, expiresAt);
    }

    @Override
    public Optional<AccessClaims> parse(String accessToken) {
        try {
            Claims claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(accessToken).getPayload();
            if (!TYPE_ACCESS.equals(claims.get(CLAIM_TYPE, String.class))) {
                return Optional.empty();
            }
            Number uid = claims.get(CLAIM_USER_ID, Number.class);
            if (uid == null) {
                return Optional.empty();
            }
            List<?> roles = claims.get(CLAIM_ROLES, List.class);
            List<?> perms = claims.get(CLAIM_PERMISSIONS, List.class);
            Set<String> roleCodes = roles == null ? Set.of()
                : roles.stream().map(String::valueOf).collect(Collectors.toUnmodifiableSet());
            Set<Permission> permissions = perms == null ? Set.of()
                : perms.stream().map(String::valueOf).map(Permission::ofCode)
                    .collect(Collectors.toUnmodifiableSet());
            Boolean mfaBound = claims.get(CLAIM_MFA, Boolean.class);
            return Optional.of(new AccessClaims(uid.longValue(), claims.getSubject(), roleCodes, permissions,
                decodeScope(claims.get(CLAIM_DATA_SCOPE, Map.class)), Boolean.TRUE.equals(mfaBound),
                claims.getExpiration().toInstant()));
        } catch (JwtException | IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    @Override
    public String issueMfaChallenge(long userId, String username, Instant expiresAt) {
        return Jwts.builder()
            .subject(username)
            .claim(CLAIM_USER_ID, userId)
            .claim(CLAIM_TYPE, TYPE_MFA)
            .issuedAt(Date.from(Instant.now()))
            .expiration(Date.from(expiresAt != null ? expiresAt : Instant.now().plus(mfaChallengeTtl)))
            .signWith(key)
            .compact();
    }

    @Override
    public Optional<MfaChallenge> parseMfaChallenge(String challengeToken) {
        try {
            Claims claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(challengeToken).getPayload();
            if (!TYPE_MFA.equals(claims.get(CLAIM_TYPE, String.class))) {
                return Optional.empty();
            }
            Number uid = claims.get(CLAIM_USER_ID, Number.class);
            if (uid == null) {
                return Optional.empty();
            }
            return Optional.of(new MfaChallenge(uid.longValue(), claims.getSubject(),
                claims.getExpiration().toInstant()));
        } catch (JwtException | IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    private Map<String, Object> encodeScope(DataScope scope) {
        DataScope effective = scope == null ? DataScope.none() : scope;
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("t", effective.type().name());
        map.put("m", new ArrayList<>(effective.merchantIds()));
        map.put("s", new ArrayList<>(effective.storeIds()));
        return map;
    }

    private DataScope decodeScope(Map<?, ?> raw) {
        if (raw == null) {
            return DataScope.none();
        }
        DataScopeType type;
        try {
            type = DataScopeType.valueOf(String.valueOf(raw.get("t")));
        } catch (IllegalArgumentException ex) {
            throw new DomainException(ErrorCodes.UNAUTHENTICATED, "令牌数据范围非法");
        }
        Set<Long> merchantIds = toLongSet(raw.get("m"));
        Set<Long> storeIds = toLongSet(raw.get("s"));
        return switch (type) {
            case ALL -> DataScope.all();
            case STORE -> DataScope.ofStores(storeIds);
            case MERCHANT -> merchantIds.isEmpty() ? DataScope.none() : DataScope.ofMerchants(merchantIds);
        };
    }

    private Set<Long> toLongSet(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return Set.of();
        }
        return list.stream().filter(Number.class::isInstance).map(Number.class::cast)
            .map(Number::longValue).collect(Collectors.toUnmodifiableSet());
    }
}
