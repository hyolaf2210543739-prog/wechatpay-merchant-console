package io.github.wxmc.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.application.AppFixture;
import io.github.wxmc.application.TestErrors;
import io.github.wxmc.application.dto.LoginCommand;
import io.github.wxmc.application.dto.LoginResult;
import io.github.wxmc.application.dto.TokenPair;
import io.github.wxmc.application.fake.AuthFakes;
import io.github.wxmc.application.port.UserRepository;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.rbac.Permission;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 认证用例的规则护栏（企划书 11.2）。
 *
 * <p>四条规则任何一条被绕过都等于全站敞开：失败锁定、强制 MFA、
 * 刷新令牌一次性 + 重放即撤销家族、并发会话上限。</p>
 */
class AuthApplicationServiceTest {

    private static final String PASSWORD = "Str0ng!Passw0rd";
    private static final String IP = "10.0.0.7";

    private AppFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new AppFixture();
        fixture.users.seed(account(1L, "u1", false));
    }

    private UserRepository.UserAccount account(long id, String username, boolean mfaEnabled) {
        return new UserRepository.UserAccount(id, username, "财务小李", fixture.hasher.hash(PASSWORD),
            UserRepository.UserAccount.STATUS_ACTIVE, mfaEnabled,
            mfaEnabled ? AppFixture.sealed(AuthFakes.Totp.SECRET) : null,
            Set.of(Permission.REFUND_CREATE, Permission.ORDER_READ), DataScope.all(), false, 0, null, null,
            List.of("FINANCE"), AppFixture.DEFAULT_NOW);
    }

    private LoginResult login(String username, String password) {
        return fixture.authService.login(new LoginCommand(username, password, IP, "JUnit"));
    }

    @Test
    @DisplayName("同账号 5 次失败即锁定 15 分钟，第 6 次直接 70004（不再校验口令）")
    void fiveFailuresLockTheAccount() {
        for (int attempt = 1; attempt <= 4; attempt++) {
            TestErrors.assertCode(ErrorCodes.UNAUTHENTICATED, () -> login("u1", "wrong-password"));
            assertThat(fixture.attempts.isLocked("u1")).as("第 %s 次失败还不该锁", attempt).isFalse();
        }
        TestErrors.assertCode(ErrorCodes.UNAUTHENTICATED, () -> login("u1", "wrong-password"));

        assertThat(fixture.attempts.isLocked("u1")).isTrue();
        assertThat(fixture.attempts.lockDurationOf("u1")).isEqualTo(Duration.ofMinutes(15));
        assertThat(fixture.users.findByUsername("u1").orElseThrow().passwordHash())
            .as("失败不应改动口令哈希").isEqualTo(fixture.hasher.hash(PASSWORD));

        TestErrors.assertCode(ErrorCodes.LOGIN_LOCKED, () -> login("u1", PASSWORD));
        assertThat(fixture.auditRecords.records().stream()
            .filter(record -> record.action() == AuditAction.LOGIN_FAIL
                && record.result() == io.github.wxmc.domain.audit.AuditResult.FAIL))
            .as("每次口令错误都要留一条 FAIL 审计").hasSize(5);
        assertThat(fixture.auditRecords.records().stream()
            .filter(record -> record.action() == AuditAction.LOGIN_FAIL
                && record.result() == io.github.wxmc.domain.audit.AuditResult.DENIED))
            .as("锁定拦截要留 DENIED 审计").hasSize(1);
    }

    @Test
    @DisplayName("登录成功：清空失败计数、发访问令牌 + 刷新令牌、记录最近登录时间")
    void successfulLoginClearsFailures() {
        TestErrors.assertCode(ErrorCodes.UNAUTHENTICATED, () -> login("u1", "wrong-password"));
        TestErrors.assertCode(ErrorCodes.UNAUTHENTICATED, () -> login("u1", "wrong-password"));

        LoginResult result = login("u1", PASSWORD);

        assertThat(result.requiresMfa()).isFalse();
        assertThat(result.accessToken()).isNotBlank();
        assertThat(result.refreshToken()).isNotBlank();
        assertThat(result.expiresInSeconds()).isEqualTo(900L);
        assertThat(fixture.attempts.countByUsername("u1")).isZero();
        assertThat(fixture.sessions.size()).as("每次登录建一个会话家族").isEqualTo(1);
        assertThat(fixture.users.findByUsername("u1").orElseThrow().lastLoginAt())
            .isEqualTo(fixture.clock.instant());
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.LOGIN);
    }

    @Test
    @DisplayName("MFA 必填：密码通过只发挑战令牌，动态码校验通过才发访问令牌（且令牌标记 mfaBound）")
    void mfaProtectedLoginIssuesTokensOnlyAfterTotp() {
        fixture.users.seed(account(2L, "admin", true));

        LoginResult challenge = login("admin", PASSWORD);
        assertThat(challenge.requiresMfa()).isTrue();
        assertThat(challenge.accessToken()).isNull();
        assertThat(challenge.refreshToken()).isNull();
        assertThat(challenge.challengeToken()).isNotBlank();
        assertThat(fixture.sessions.size()).as("未完成 MFA 不得建立会话").isZero();

        TestErrors.assertCode(ErrorCodes.MFA_INVALID,
            () -> fixture.authService.verifyMfa(challenge.challengeToken(), "000000", IP, "JUnit"));

        TokenPair pair = fixture.authService.verifyMfa(challenge.challengeToken(), "123456", IP, "JUnit");
        assertThat(pair.accessToken()).isNotBlank();
        assertThat(fixture.tokenIssuer.parse(pair.accessToken()).orElseThrow().mfaBound()).isTrue();
        assertThat(fixture.sessions.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("MFA 边界：未绑定 MFA 的账号走二次验证被拒（70005），挑战令牌无效也被拒")
    void mfaEdgeCasesAreRejected() {
        LoginResult normal = login("u1", PASSWORD);
        assertThat(normal.requiresMfa()).isFalse();

        String challenge = fixture.tokenIssuer.issueMfaChallenge(1L, "u1",
            fixture.clock.instant().plus(Duration.ofMinutes(5)));
        TestErrors.assertCode(ErrorCodes.MFA_INVALID,
            () -> fixture.authService.verifyMfa(challenge, "123456", IP, "JUnit"));
        TestErrors.assertCode(ErrorCodes.MFA_INVALID,
            () -> fixture.authService.verifyMfa("bogus-challenge", "123456", IP, "JUnit"));
    }

    @Test
    @DisplayName("刷新令牌：一次性使用 + 轮换；旧令牌被重放即撤销整个家族（10009）")
    void refreshTokenReplayRevokesWholeFamily() {
        LoginResult loginResult = login("u1", PASSWORD);
        TokenPair rotated = fixture.authService.refresh(loginResult.refreshToken(), IP, "JUnit");

        assertThat(rotated.refreshToken()).isNotEqualTo(loginResult.refreshToken());
        assertThat(fixture.sessions.size()).as("轮换后旧令牌被标记使用、新令牌入库").isEqualTo(2);

        TestErrors.assertCode(ErrorCodes.TOKEN_REUSED,
            () -> fixture.authService.refresh(loginResult.refreshToken(), IP, "JUnit"));
        assertThat(fixture.sessions.countRevoked("token-reuse"))
            .as("重放要撤销整个家族，而不只是那一条").isEqualTo(2);
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.LOGIN_FAIL
                && record.afterJson() != null && record.afterJson().contains("reuse-detected"));
    }

    @Test
    @DisplayName("并发会话上限 3：第 4 次登录踢掉最早家族，活跃家族始终不超过 3")
    void concurrentSessionLimitIsEnforced() {
        for (int i = 1; i <= 4; i++) {
            fixture.clock.advance(Duration.ofMinutes(1));
            login("u1", PASSWORD);
        }

        assertThat(fixture.sessions.countActiveFamilies(1L, fixture.clock.instant())).isEqualTo(3);
        assertThat(fixture.sessions.countRevoked("session-limit")).isEqualTo(1);
        assertThat(fixture.sessions.lastRevokeReason).isEqualTo("session-limit");
    }

    @Test
    @DisplayName("同 IP 1 小时 20 次：直接限流（防止撞库）")
    void ipRateLimitIsEnforced() {
        fixture.attempts.seedIpFailures(IP, 20);

        TestErrors.assertCode(ErrorCodes.RATE_LIMITED, () -> login("u1", PASSWORD));
    }

    @Test
    @DisplayName("停用账号不许登录（10003），未知用户同样走失败计数（不泄露账号是否存在）")
    void disabledAndUnknownAccountsAreRejected() {
        fixture.users.seed(new UserRepository.UserAccount(3L, "gone", "已离职", fixture.hasher.hash(PASSWORD),
            UserRepository.UserAccount.STATUS_DISABLED, false, null, Set.of(), DataScope.all(), false, 0, null,
            null, List.of(), AppFixture.DEFAULT_NOW));

        TestErrors.assertCode(ErrorCodes.FORBIDDEN, () -> login("gone", PASSWORD));
        TestErrors.assertCode(ErrorCodes.UNAUTHENTICATED, () -> login("nobody", PASSWORD));
        assertThat(fixture.attempts.countByUsername("nobody")).isEqualTo(1);
    }

    @Test
    @DisplayName("刷新令牌过期：拒绝（10002），不能凭过期的令牌续命")
    void expiredRefreshTokenIsRejected() {
        LoginResult loginResult = login("u1", PASSWORD);
        fixture.clock.advance(Duration.ofDays(8));

        TestErrors.assertCode(ErrorCodes.UNAUTHENTICATED,
            () -> fixture.authService.refresh(loginResult.refreshToken(), IP, "JUnit"));
    }

    @Test
    @DisplayName("登出：撤销整个家族（已登出的家族不能再刷新）")
    void logoutRevokesFamily() {
        LoginResult loginResult = login("u1", PASSWORD);

        fixture.authService.logout(loginResult.refreshToken());

        assertThat(fixture.sessions.countRevoked("logout")).isEqualTo(1);
        TestErrors.assertCode(ErrorCodes.UNAUTHENTICATED,
            () -> fixture.authService.refresh(loginResult.refreshToken(), IP, "JUnit"));
    }

    @Test
    @DisplayName("改密：校验旧口令 + 口令策略 + 撤销其他会话")
    void changePasswordValidatesOldAndRevokesSessions() {
        login("u1", PASSWORD);

        TestErrors.assertCode(ErrorCodes.UNAUTHENTICATED,
            () -> fixture.authService.changePassword(1L, "wrong-old", "N3w!Passw0rdX"));
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID,
            () -> fixture.authService.changePassword(1L, PASSWORD, "short"));
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID,
            () -> fixture.authService.changePassword(1L, PASSWORD, "u1-Strong!2026"));
        TestErrors.assertCode(ErrorCodes.UNAUTHENTICATED,
            () -> fixture.authService.changePassword(404L, PASSWORD, "N3w!Passw0rdX"));

        fixture.authService.changePassword(1L, PASSWORD, "N3w!Passw0rdX");

        assertThat(fixture.hasher.verify("N3w!Passw0rdX",
            fixture.users.findById(1L).orElseThrow().passwordHash())).isTrue();
        assertThat(fixture.sessions.countRevoked("password-changed")).isEqualTo(1);
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.PASSWORD_CHANGE
                && record.result() == io.github.wxmc.domain.audit.AuditResult.SUCCESS);
    }

    @Test
    @DisplayName("MFA 绑定：先生成密钥（未启用），动态码确认后才真正启用")
    void mfaBindingRequiresCodeConfirmation() {
        var binding = fixture.authService.beginMfaBinding(1L);
        assertThat(binding.secretBase32()).isEqualTo(AuthFakes.Totp.SECRET);
        assertThat(binding.otpauthUri()).startsWith("otpauth://totp/");
        assertThat(fixture.users.findById(1L).orElseThrow().mfaEnabled()).isFalse();

        TestErrors.assertCode(ErrorCodes.MFA_INVALID, () -> fixture.authService.confirmMfaBinding(1L, "999999"));

        fixture.authService.confirmMfaBinding(1L, "123456");
        assertThat(fixture.users.findById(1L).orElseThrow().mfaEnabled()).isTrue();
        assertThat(fixture.auditRecords.records()).anyMatch(record -> record.action() == AuditAction.MFA_BIND);
    }

    @Test
    @DisplayName("currentUser：用户不存在时 10002，而不是返回 null 让上层 NPE")
    void currentUserRejectsMissingUser() {
        assertThat(fixture.authService.currentUser(1L).username()).isEqualTo("u1");
        TestErrors.assertCode(ErrorCodes.UNAUTHENTICATED, () -> fixture.authService.currentUser(404L));
    }
}
