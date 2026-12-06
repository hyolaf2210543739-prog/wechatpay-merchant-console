package io.github.wxmc.adapter.web.security;

import io.github.wxmc.application.port.MpSessionTokenPort;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import javax.crypto.SecretKey;

/**
 * 小程序登录态令牌（与管理端 JWT 用同一密钥但不同 typ）。
 *
 * <p>为什么必须分 typ：管理端令牌里带 permissions / dataScope，
 * 小程序令牌只有"某个 appid 下的某个用户"。若共用一个 typ，
 * 一旦校验处漏判，小程序用户就可能拿着自己的令牌访问管理端接口。</p>
 */
public class MpTokenIssuer implements MpSessionTokenPort {

    private static final String CLAIM_TYPE = "typ";
    private static final String TYPE_MP = "mp";
    private static final String CLAIM_MP_USER_ID = "mpUid";
    private static final String CLAIM_APP_ID = "appid";
    private static final String CLAIM_OPEN_ID = "openid";

    private final SecretKey key;
    private final Duration ttl;

    public MpTokenIssuer(String secret, Duration ttl) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("WXMC_JWT_SECRET 未配置或长度不足 32 字节");
        }
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.ttl = ttl;
    }

    @Override
    public IssuedMpToken issue(long mpUserId, String appId, String openid) {
        Instant now = Instant.now();
        Instant expiresAt = now.plus(ttl);
        String token = Jwts.builder()
            .subject(String.valueOf(mpUserId))
            .claim(CLAIM_TYPE, TYPE_MP)
            .claim(CLAIM_MP_USER_ID, mpUserId)
            .claim(CLAIM_APP_ID, appId)
            .claim(CLAIM_OPEN_ID, openid)
            .issuedAt(Date.from(now))
            .expiration(Date.from(expiresAt))
            .signWith(key)
            .compact();
        return new IssuedMpToken(token, expiresAt);
    }

    @Override
    public Optional<MpClaims> parse(String token) {
        try {
            Claims claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
            if (!TYPE_MP.equals(claims.get(CLAIM_TYPE, String.class))) {
                return Optional.empty();
            }
            Number mpUserId = claims.get(CLAIM_MP_USER_ID, Number.class);
            String appId = claims.get(CLAIM_APP_ID, String.class);
            String openid = claims.get(CLAIM_OPEN_ID, String.class);
            if (mpUserId == null || appId == null || openid == null) {
                return Optional.empty();
            }
            return Optional.of(new MpClaims(mpUserId.longValue(), appId, openid,
                claims.getExpiration().toInstant()));
        } catch (JwtException | IllegalArgumentException ex) {
            return Optional.empty();
        }
    }
}
