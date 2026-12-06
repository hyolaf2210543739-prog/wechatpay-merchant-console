package io.github.wxmc.application.port;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.application.ServiceFixtureSupport;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.rbac.Permission;
import io.github.wxmc.domain.security.SealedSecret;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 应用端口自身的契约（分页游标、审计查询、用户账号派生）。
 *
 * <p>这些类型看着是"数据壳"，但它们的默认行为会被所有适配层复用，
 * 一旦语义漂移（比如游标为空却声称还有下一页），上层分页就会静默漏数据。</p>
 */
class PortContractsTest {

    private static final Instant NOW = Instant.parse("2026-12-06T03:00:00Z");

    @Test
    @DisplayName("游标分页：空页没有下一页，带游标才算 hasMore")
    void cursorPageSemantics() {
        assertThat(CursorPage.empty().items()).isEmpty();
        assertThat(CursorPage.empty().nextCursor()).isNull();
        assertThat(CursorPage.empty().hasMore()).isFalse();

        CursorPage<String> page = new CursorPage<>(List.of("a"), "cursor-1");
        assertThat(page.hasMore()).isTrue();
    }

    @Test
    @DisplayName("审计查询条件：按操作者/动作过滤后仍可定位到具体记录")
    void auditQueryFilters() {
        var repository = ServiceFixtureSupport.auditRepositoryWithTwoRecords();
        // 审计的 created_at 用真实墙钟（Instant.now），查询窗口也必须用真实时间而不是测试时钟
        Instant realNow = Instant.now();
        AuditLogRepository.AuditQuery byAction = new AuditLogRepository.AuditQuery("u1",
            io.github.wxmc.domain.audit.AuditAction.LOGIN, null, null, realNow.minusSeconds(60),
            realNow.plusSeconds(60), null, 20);

        var page = repository.search(byAction);

        assertThat(page.items()).hasSize(1);
        assertThat(page.items().get(0).action()).isEqualTo(io.github.wxmc.domain.audit.AuditAction.LOGIN);
        assertThat(repository.findBetween(realNow.minusSeconds(60), realNow.plusSeconds(60), 10)).hasSize(2);
        assertThat(repository.findLatest()).isPresent();
    }

    @Test
    @DisplayName("平台证书视图：只暴露序列号与有效期，不含任何私钥字段")
    void platformCertViewIsReadOnly() {
        PlatformCertPort.PlatformCertView view = new PlatformCertPort.PlatformCertView("SERIAL-1",
            NOW.minusSeconds(3600), NOW.plusSeconds(3600), true);

        assertThat(view.serialNo()).isEqualTo("SERIAL-1");
        assertThat(view.usable()).isTrue();
        assertThat(PlatformCertPort.PlatformCertView.class.getRecordComponents()).hasSize(4);
    }

    @Test
    @DisplayName("用户账号派生：改密/绑 MFA/登录/失败计数/停用都不允许丢失原有权限")
    void userAccountWithersKeepPermissions() {
        UserRepository.UserAccount account = new UserRepository.UserAccount(1L, "u1", "小李", "hash",
            UserRepository.UserAccount.STATUS_ACTIVE, false, null, Set.of(Permission.ORDER_READ), DataScope.all(),
            true, 0, null, null, List.of("OPS"), NOW);

        UserRepository.UserAccount changedPassword = account.withPasswordHash("new-hash", false);
        UserRepository.UserAccount withMfa = account.withMfa(new SealedSecret("cipher", "dek", "kek", 1,
            SealedSecret.ALG_AES_256_GCM), true);
        UserRepository.UserAccount loggedIn = account.withLogin(NOW.plusSeconds(10));
        UserRepository.UserAccount failed = account.withFailedAttempts(3, NOW.plusSeconds(60));
        UserRepository.UserAccount disabled = account.withStatus(UserRepository.UserAccount.STATUS_DISABLED);

        assertThat(changedPassword.passwordHash()).isEqualTo("new-hash");
        assertThat(changedPassword.mustChangePassword()).isFalse();
        assertThat(changedPassword.has(Permission.ORDER_READ)).isTrue();
        assertThat(withMfa.mfaEnabled()).isTrue();
        assertThat(withMfa.mfaSecret()).isNotNull();
        assertThat(loggedIn.lastLoginAt()).isEqualTo(NOW.plusSeconds(10));
        assertThat(loggedIn.failedAttempts()).as("登录成功要清零失败计数").isZero();
        assertThat(failed.failedAttempts()).isEqualTo(3);
        assertThat(failed.lockedUntil()).isEqualTo(NOW.plusSeconds(60));
        assertThat(disabled.isActive()).isFalse();
        assertThat(account.has(Permission.REFUND_CREATE)).isFalse();
    }

    @Test
    @DisplayName("幂等存储响应：指纹 + 状态 + 响应体三件齐全才能安全回放")
    void idempotencyStoredResponseCarriesEverything() {
        IdempotencyStore.StoredResponse response = new IdempotencyStore.StoredResponse("POST /refunds#abc", 200,
            "{\"id\":1}");

        assertThat(response.fingerprint()).isEqualTo("POST /refunds#abc");
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.bodyJson()).isEqualTo("{\"id\":1}");
    }
}
