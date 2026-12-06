package io.github.wxmc.application.fake;

import io.github.wxmc.application.port.PasswordHasher;
import io.github.wxmc.application.port.SessionRepository;
import io.github.wxmc.application.port.TokenIssuer;
import io.github.wxmc.application.port.TotpVerifier;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.rbac.Permission;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 认证相关端口的替身集合：口令、TOTP、令牌签发、刷新令牌仓储。
 *
 * <p>放在一个文件里是因为它们只服务于"认证链路"这一条用例，
 * 拆成四个文件反而让"一次登录到底动了哪些端口"变得难以一眼看清。</p>
 */
public final class AuthFakes {

    private AuthFakes() {
    }

    /** 口令哈希：可逆替身，够用且能断言"库里没有明文"。 */
    public static final class Hasher implements PasswordHasher {

        private static final String PREFIX = "argon2id::";

        @Override
        public String hash(String rawPassword) {
            return PREFIX + rawPassword;
        }

        @Override
        public boolean verify(String rawPassword, String storedHash) {
            if (rawPassword == null || storedHash == null || !storedHash.startsWith(PREFIX)) {
                return false;
            }
            return storedHash.equals(PREFIX + rawPassword);
        }
    }

    /** TOTP：固定密钥 + 固定动态码，便于断言"码错不放行"。 */
    public static final class Totp implements TotpVerifier {

        public static final String SECRET = "JBSWY3DPEHPK3PXP";
        public String expectedCode = "123456";
        public int verifyCalls;

        @Override
        public String generateSecret() {
            return SECRET;
        }

        @Override
        public String provisioningUri(String secret, String accountName, String issuer) {
            return "otpauth://totp/" + issuer + ":" + accountName + "?secret=" + secret;
        }

        @Override
        public boolean verify(String secretBase32, String code, Instant at) {
            verifyCalls++;
            return SECRET.equals(secretBase32) && expectedCode.equals(code);
        }

        @Override
        public String currentCode(String secretBase32, Instant at) {
            return expectedCode;
        }
    }

    /**
     * 令牌签发：访问令牌用 "access-<userId>" 这样的可读串，挑战令牌单独建档。
     */
    public static final class TokenIssuerFake implements TokenIssuer {

        private final MutableClock clock;
        private final Map<String, AccessClaims> accessTokens = new HashMap<>();
        private final Map<String, MfaChallenge> challenges = new HashMap<>();
        public boolean mfaBoundOnLastIssue;
        public Set<String> lastRoles;

        public TokenIssuerFake(MutableClock clock) {
            this.clock = clock;
        }

        @Override
        public IssuedAccessToken issueAccessToken(long userId, String username, Set<String> roles,
                                                  Set<Permission> permissions, DataScope scope, boolean mfaBound) {
            String token = "access-" + userId + "-" + (accessTokens.size() + 1);
            Instant expiresAt = clock.instant().plusSeconds(900);
            accessTokens.put(token, new AccessClaims(userId, username, roles, permissions, scope, mfaBound,
                expiresAt));
            mfaBoundOnLastIssue = mfaBound;
            lastRoles = roles;
            return new IssuedAccessToken(token, "jti-" + accessTokens.size(), expiresAt);
        }

        @Override
        public Optional<AccessClaims> parse(String accessToken) {
            return Optional.ofNullable(accessTokens.get(accessToken));
        }

        @Override
        public String issueMfaChallenge(long userId, String username, Instant expiresAt) {
            String token = "mfa-challenge-" + userId;
            challenges.put(token, new MfaChallenge(userId, username, expiresAt));
            return token;
        }

        @Override
        public Optional<MfaChallenge> parseMfaChallenge(String challengeToken) {
            return Optional.ofNullable(challenges.get(challengeToken));
        }
    }

    /**
     * 刷新令牌仓储：<b>真正实现"一次性使用 + 家族撤销 + 并发家族计数"</b>。
     *
     * <p>如果这里写成"永远返回可用"，重放检测测试就会假绿——
     * 那正是企划书 11.2 里最要命的一条。</p>
     */
    public static final class Sessions implements SessionRepository {

        private final Map<Long, RefreshToken> byId = new LinkedHashMap<>();
        private final Map<String, Long> idByHash = new LinkedHashMap<>();
        private final MutableClock clock;
        private long sequence;
        public String lastRevokeReason;

        public Sessions(MutableClock clock) {
            this.clock = clock;
        }

        @Override
        public void insert(RefreshToken token) {
            long id = token.id() != 0 ? token.id() : ++sequence;
            sequence = Math.max(sequence, id);
            RefreshToken stored = new RefreshToken(id, token.userId(), token.tokenHash(), token.familyId(),
                token.ip(), token.userAgent(), token.issuedAt(), token.expiresAt(), token.usedAt(),
                token.revoked(), token.revokeReason());
            byId.put(id, stored);
            idByHash.put(token.tokenHash(), id);
        }

        @Override
        public Optional<RefreshToken> findByHash(String tokenHash) {
            Long id = idByHash.get(tokenHash);
            return id == null ? Optional.empty() : Optional.of(byId.get(id));
        }

        @Override
        public void markUsed(long id, Instant usedAt) {
            RefreshToken token = byId.get(id);
            if (token == null) {
                return;
            }
            byId.put(id, new RefreshToken(token.id(), token.userId(), token.tokenHash(), token.familyId(),
                token.ip(), token.userAgent(), token.issuedAt(), token.expiresAt(), usedAt, token.revoked(),
                token.revokeReason()));
        }

        @Override
        public void revokeFamily(String familyId, String reason, Instant at) {
            lastRevokeReason = reason;
            for (Map.Entry<Long, RefreshToken> entry : byId.entrySet()) {
                RefreshToken token = entry.getValue();
                if (familyId.equals(token.familyId()) && !token.revoked()) {
                    entry.setValue(new RefreshToken(token.id(), token.userId(), token.tokenHash(),
                        token.familyId(), token.ip(), token.userAgent(), token.issuedAt(), token.expiresAt(),
                        token.usedAt(), true, reason));
                }
            }
        }

        @Override
        public void revokeAllForUser(long userId, String reason, Instant at) {
            lastRevokeReason = reason;
            for (Map.Entry<Long, RefreshToken> entry : byId.entrySet()) {
                RefreshToken token = entry.getValue();
                if (token.userId() == userId && !token.revoked()) {
                    entry.setValue(new RefreshToken(token.id(), token.userId(), token.tokenHash(),
                        token.familyId(), token.ip(), token.userAgent(), token.issuedAt(), token.expiresAt(),
                        token.usedAt(), true, reason));
                }
            }
        }

        @Override
        public int countActiveFamilies(long userId, Instant now) {
            return (int) byId.values().stream()
                .filter(token -> token.userId() == userId)
                .filter(token -> token.isUsable(now))
                .map(RefreshToken::familyId)
                .distinct()
                .count();
        }

        @Override
        public Optional<String> findOldestActiveFamily(long userId, Instant now) {
            return byId.values().stream()
                .filter(token -> token.userId() == userId)
                .filter(token -> token.isUsable(now))
                .min((left, right) -> left.issuedAt().compareTo(right.issuedAt()))
                .map(RefreshToken::familyId);
        }

        public long countRevoked(String reason) {
            return byId.values().stream()
                .filter(token -> token.revoked() && reason.equals(token.revokeReason()))
                .count();
        }

        public int size() {
            return byId.size();
        }

        public MutableClock clock() {
            return clock;
        }
    }
}
