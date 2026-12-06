package io.github.wxmc.application.service;

import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.dto.LoginCommand;
import io.github.wxmc.application.dto.LoginResult;
import io.github.wxmc.application.dto.MfaBinding;
import io.github.wxmc.application.dto.TokenPair;
import io.github.wxmc.application.port.LoginAttemptStore;
import io.github.wxmc.application.port.PasswordHasher;
import io.github.wxmc.application.port.SecretCipher;
import io.github.wxmc.application.port.SessionRepository;
import io.github.wxmc.application.port.TokenIssuer;
import io.github.wxmc.application.port.TotpVerifier;
import io.github.wxmc.application.port.UserRepository;
import io.github.wxmc.application.support.PasswordPolicy;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.audit.AuditHasher;
import io.github.wxmc.domain.audit.AuditRecord;
import io.github.wxmc.domain.audit.AuditResult;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;

/**
 * 认证用例（企划书 11.2）。
 *
 * <p>这里集中了四条安全规则，任何一条被绕过都等于全站敞开：</p>
 * <ol>
 *   <li>登录失败锁定（同账号 5 次 / 15 分钟，同 IP 20 次 / 小时）；</li>
 *   <li>管理员与财务强制 MFA：密码通过只发挑战令牌，不发访问令牌；</li>
 *   <li>刷新令牌一次性使用 + 轮换，检测到重放即撤销整个会话家族；</li>
 *   <li>并发会话上限 3，超出踢掉最早。</li>
 * </ol>
 */
public class AuthApplicationService {

    private static final int MAX_FAILED_ATTEMPTS = 5;
    private static final Duration LOCK_DURATION = Duration.ofMinutes(15);
    private static final long MAX_IP_ATTEMPTS_PER_HOUR = 20L;
    private static final Duration REFRESH_TTL = Duration.ofDays(7);
    private static final Duration MFA_CHALLENGE_TTL = Duration.ofMinutes(5);
    private static final int MAX_CONCURRENT_SESSIONS = 3;

    private final UserRepository users;
    private final SessionRepository sessions;
    private final LoginAttemptStore attempts;
    private final PasswordHasher hasher;
    private final TotpVerifier totp;
    private final TokenIssuer tokenIssuer;
    private final SecretCipher cipher;
    private final AuditService audit;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public AuthApplicationService(UserRepository users, SessionRepository sessions, LoginAttemptStore attempts,
                                  PasswordHasher hasher, TotpVerifier totp, TokenIssuer tokenIssuer,
                                  SecretCipher cipher, AuditService audit, Clock clock) {
        this.users = users;
        this.sessions = sessions;
        this.attempts = attempts;
        this.hasher = hasher;
        this.totp = totp;
        this.tokenIssuer = tokenIssuer;
        this.cipher = cipher;
        this.audit = audit;
        this.clock = clock;
    }

    /**
     * 第一步：账号密码。
     */
    public LoginResult login(LoginCommand command) {
        Objects.requireNonNull(command, "command");
        String username = command.username() == null ? "" : command.username().trim();
        AuditContext context = new AuditContext(traceId(), AuditRecord.ActorType.USER, username,
            command.ip(), command.userAgent());
        if (attempts.isLocked(username)) {
            audit.denied(context, AuditAction.LOGIN_FAIL, "USER", username, null, Map.of("reason", "locked"));
            throw new DomainException(ErrorCodes.LOGIN_LOCKED, "账号已锁定，请 15 分钟后重试");
        }
        if (attempts.countByIp(command.ip()) >= MAX_IP_ATTEMPTS_PER_HOUR) {
            audit.denied(context, AuditAction.LOGIN_FAIL, "USER", username, null, Map.of("reason", "ip-limited"));
            throw new DomainException(ErrorCodes.RATE_LIMITED, "同一 IP 尝试次数过多，请稍后重试");
        }
        var maybeUser = users.findByUsername(username);
        if (maybeUser.isEmpty() || !hasher.verify(command.password(), maybeUser.orElseThrow().passwordHash())) {
            registerFailure(username, command.ip(), context);
            throw new DomainException(ErrorCodes.UNAUTHENTICATED, "用户名或密码不正确");
        }
        UserRepository.UserAccount user = maybeUser.orElseThrow();
        if (!user.isActive()) {
            audit.denied(context, AuditAction.LOGIN_FAIL, "USER", username, null, Map.of("reason", "disabled"));
            throw new DomainException(ErrorCodes.FORBIDDEN, "账号已停用");
        }
        attempts.clear(username, command.ip());
        if (user.mfaEnabled()) {
            String challenge = tokenIssuer.issueMfaChallenge(user.id(), user.username(),
                clock.instant().plus(MFA_CHALLENGE_TTL));
            return LoginResult.mfaChallenge(challenge, user.mustChangePassword());
        }
        return issueTokens(user, command.ip(), command.userAgent(), context, AuditAction.LOGIN);
    }

    /**
     * 第二步：动态码。
     */
    public TokenPair verifyMfa(String challengeToken, String code, String ip, String userAgent) {
        TokenIssuer.MfaChallenge challenge = tokenIssuer.parseMfaChallenge(challengeToken)
            .orElseThrow(() -> new DomainException(ErrorCodes.MFA_INVALID, "挑战令牌无效或已过期"));
        UserRepository.UserAccount user = users.findById(challenge.userId())
            .orElseThrow(() -> new DomainException(ErrorCodes.UNAUTHENTICATED, "用户不存在"));
        AuditContext context = new AuditContext(traceId(), AuditRecord.ActorType.USER, user.username(),
            ip, userAgent);
        if (!user.mfaEnabled() || user.mfaSecret() == null) {
            throw new DomainException(ErrorCodes.MFA_INVALID, "该账号未绑定 MFA");
        }
        String secret = cipher.open(user.mfaSecret());
        boolean valid;
        try {
            valid = totp.verify(secret, code, clock.instant());
        } finally {
            // 明文密钥用后即弃：不留在任何字段里
            secret = "";
        }
        if (!valid) {
            attempts.recordFailure(user.username(), ip, Duration.ofHours(1));
            audit.failure(context, AuditAction.LOGIN_FAIL, "USER", user.username(), null, Map.of("reason", "mfa"));
            throw new DomainException(ErrorCodes.MFA_INVALID, "动态码不正确");
        }
        LoginResult result = issueTokens(user, ip, userAgent, context, AuditAction.LOGIN);
        return new TokenPair(result.accessToken(), result.refreshToken(), result.expiresInSeconds());
    }

    /**
     * 刷新令牌（一次性使用 + 轮换 + 重放检测）。
     */
    public TokenPair refresh(String refreshToken, String ip, String userAgent) {
        String hash = AuditHasher.sha256Hex(refreshToken);
        SessionRepository.RefreshToken session = sessions.findByHash(hash)
            .orElseThrow(() -> new DomainException(ErrorCodes.UNAUTHENTICATED, "刷新令牌无效"));
        Instant now = clock.instant();
        AuditContext context = new AuditContext(traceId(), AuditRecord.ActorType.USER,
            String.valueOf(session.userId()), ip, userAgent);
        if (session.usedAt() != null) {
            // 重放：说明令牌可能被窃取，撤销整个家族并把用户踢下线
            sessions.revokeFamily(session.familyId(), "token-reuse", now);
            audit.denied(context, AuditAction.LOGIN_FAIL, "REFRESH_TOKEN", session.familyId(),
                null, Map.of("reason", "reuse-detected"));
            throw new DomainException(ErrorCodes.TOKEN_REUSED, "检测到令牌重放，请重新登录");
        }
        if (!session.isUsable(now)) {
            throw new DomainException(ErrorCodes.UNAUTHENTICATED, "刷新令牌已过期或已撤销");
        }
        UserRepository.UserAccount user = users.findById(session.userId())
            .orElseThrow(() -> new DomainException(ErrorCodes.UNAUTHENTICATED, "用户不存在"));
        if (!user.isActive()) {
            throw new DomainException(ErrorCodes.FORBIDDEN, "账号已停用");
        }
        sessions.markUsed(session.id(), now);
        enforceConcurrentSessionLimit(user, now);
        TokenIssuer.IssuedAccessToken access = tokenIssuer.issueAccessToken(user.id(), user.username(),
            java.util.Set.copyOf(user.roleCodes() == null ? java.util.List.of() : user.roleCodes()),
            user.permissions(), user.dataScope(), user.mfaEnabled());
        String newRefresh = newRefreshToken();
        sessions.insert(new SessionRepository.RefreshToken(0L, user.id(), AuditHasher.sha256Hex(newRefresh),
            session.familyId(), ip, userAgent, now, now.plus(REFRESH_TTL), null, false, null));
        return new TokenPair(access.token(), newRefresh,
            Duration.between(now, access.expiresAt()).toSeconds());
    }

    /** 登出：撤销整个会话家族。 */
    public void logout(String refreshToken) {
        String hash = AuditHasher.sha256Hex(refreshToken);
        sessions.findByHash(hash).ifPresent(session -> {
            sessions.revokeFamily(session.familyId(), "logout", clock.instant());
            AuditContext context = new AuditContext(traceId(), AuditRecord.ActorType.USER,
                String.valueOf(session.userId()), null, null);
            audit.success(context, AuditAction.LOGOUT, "REFRESH_TOKEN", session.familyId(), null, null);
        });
    }

    /** 修改口令（校验旧口令 + 策略 + 撤销其他会话）。 */
    public void changePassword(long userId, String oldPassword, String newPassword) {
        UserRepository.UserAccount user = users.findById(userId)
            .orElseThrow(() -> new DomainException(ErrorCodes.UNAUTHENTICATED, "用户不存在"));
        AuditContext context = new AuditContext(traceId(), AuditRecord.ActorType.USER, user.username(), null, null);
        if (!hasher.verify(oldPassword, user.passwordHash())) {
            audit.failure(context, AuditAction.PASSWORD_CHANGE, "USER", user.username(), null, Map.of());
            throw new DomainException(ErrorCodes.UNAUTHENTICATED, "原口令不正确");
        }
        PasswordPolicy.validate(newPassword, user.username());
        users.update(user.withPasswordHash(hasher.hash(newPassword), false));
        sessions.revokeAllForUser(userId, "password-changed", clock.instant());
        audit.success(context, AuditAction.PASSWORD_CHANGE, "USER", user.username(), null,
            Map.of("sessionsRevoked", true));
    }

    /** 生成 MFA 绑定信息（此时尚未启用，需要用户用动态码确认）。 */
    public MfaBinding beginMfaBinding(long userId) {
        UserRepository.UserAccount user = users.findById(userId)
            .orElseThrow(() -> new DomainException(ErrorCodes.UNAUTHENTICATED, "用户不存在"));
        String secret = totp.generateSecret();
        users.update(user.withMfa(cipher.seal(secret), false));
        return new MfaBinding(secret, totp.provisioningUri(secret, user.username(), "WXMC 支付管理后台"));
    }

    /** 确认绑定：动态码校验通过才真正启用。 */
    public void confirmMfaBinding(long userId, String code) {
        UserRepository.UserAccount user = users.findById(userId)
            .orElseThrow(() -> new DomainException(ErrorCodes.UNAUTHENTICATED, "用户不存在"));
        if (user.mfaSecret() == null) {
            throw new DomainException(ErrorCodes.MFA_INVALID, "请先开始绑定流程");
        }
        String secret = cipher.open(user.mfaSecret());
        boolean valid;
        try {
            valid = totp.verify(secret, code, clock.instant());
        } finally {
            secret = "";
        }
        AuditContext context = new AuditContext(traceId(), AuditRecord.ActorType.USER, user.username(), null, null);
        if (!valid) {
            audit.failure(context, AuditAction.MFA_BIND, "USER", user.username(), null, Map.of());
            throw new DomainException(ErrorCodes.MFA_INVALID, "动态码不正确，绑定未完成");
        }
        users.update(user.withMfa(user.mfaSecret(), true));
        audit.success(context, AuditAction.MFA_BIND, "USER", user.username(), null, Map.of("enabled", true));
    }

    /** 供 web 层做"必须改密"判断。 */
    public UserRepository.UserAccount currentUser(long userId) {
        return users.findById(userId)
            .orElseThrow(() -> new DomainException(ErrorCodes.UNAUTHENTICATED, "用户不存在"));
    }

    private LoginResult issueTokens(UserRepository.UserAccount user, String ip, String userAgent,
                                    AuditContext context, AuditAction action) {
        Instant now = clock.instant();
        enforceConcurrentSessionLimit(user, now);
        TokenIssuer.IssuedAccessToken access = tokenIssuer.issueAccessToken(user.id(), user.username(),
            java.util.Set.copyOf(user.roleCodes() == null ? java.util.List.of() : user.roleCodes()),
            user.permissions(), user.dataScope(), user.mfaEnabled());
        String refreshToken = newRefreshToken();
        String familyId = randomHex(16);
        sessions.insert(new SessionRepository.RefreshToken(0L, user.id(), AuditHasher.sha256Hex(refreshToken),
            familyId, ip, userAgent, now, now.plus(REFRESH_TTL), null, false, null));
        users.update(user.withLogin(now));
        AuditContext loginContext = new AuditContext(context.traceId(), AuditRecord.ActorType.USER,
            user.username(), ip, userAgent);
        audit.record(loginContext, action, "USER", user.username(), null,
            Map.of("roles", user.roleCodes() == null ? java.util.List.of() : user.roleCodes()), AuditResult.SUCCESS);
        return LoginResult.tokens(access.token(), refreshToken,
            Duration.between(now, access.expiresAt()).toSeconds(), false);
    }

    private void enforceConcurrentSessionLimit(UserRepository.UserAccount user, Instant now) {
        int active = sessions.countActiveFamilies(user.id(), now);
        if (active >= MAX_CONCURRENT_SESSIONS) {
            sessions.findOldestActiveFamily(user.id(), now)
                .ifPresent(family -> sessions.revokeFamily(family, "session-limit", now));
        }
    }

    private void registerFailure(String username, String ip, AuditContext context) {
        long failures = attempts.recordFailure(username, ip, Duration.ofHours(1));
        if (failures >= MAX_FAILED_ATTEMPTS) {
            attempts.lock(username, LOCK_DURATION);
        }
        audit.record(context, AuditAction.LOGIN_FAIL, "USER", username, null,
            Map.of("failures", failures), AuditResult.FAIL);
    }

    private String newRefreshToken() {
        byte[] bytes = new byte[48];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String randomHex(int bytes) {
        byte[] buffer = new byte[bytes];
        random.nextBytes(buffer);
        return io.github.wxmc.domain.audit.AuditHasher.sha256Hex(
            Base64.getEncoder().encodeToString(buffer)).substring(0, bytes * 2);
    }

    private String traceId() {
        return randomHex(16);
    }
}
