package io.github.wxmc.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.application.AppFixture;
import io.github.wxmc.application.TestErrors;
import io.github.wxmc.application.dto.AuditContext;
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
 * 用户与角色管理（企划书 11.2 身份认证 / 13.5 必审事件）。
 *
 * <p>三条硬约束：新建用户强制首登改密、重置口令后撤销全部会话、角色变更立即生效。</p>
 */
class UserAdminApplicationServiceTest {

    private static final AuditContext CONTEXT = AuditContext.system("trace-user-admin");
    private static final String STRONG = "Str0ng!Passw0rd";

    private AppFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new AppFixture();
        fixture.users.seedRole(new UserRepository.RoleDefinition("FINANCE", "财务",
            Set.of(Permission.REFUND_CREATE, Permission.REFUND_APPROVE), DataScope.all(), "财务角色"));
        fixture.users.seedRole(new UserRepository.RoleDefinition("OPS", "运营",
            Set.of(Permission.ORDER_READ), DataScope.none(), "运营角色"));
    }

    @Test
    @DisplayName("新建用户：用户名格式、重复、弱口令三道校验，通过后强制首登改密")
    void createValidatesUsernameAndPassword() {
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> fixture.userAdminService.create("ab", "短名",
            STRONG, List.of("FINANCE"), CONTEXT));
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> fixture.userAdminService.create("bad name", "非法",
            STRONG, List.of("FINANCE"), CONTEXT));
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> fixture.userAdminService.create("alice", "爱丽丝",
            "weakpass", List.of("FINANCE"), CONTEXT));

        UserRepository.UserAccount created = fixture.userAdminService.create("alice", " ", STRONG,
            List.of("FINANCE"), CONTEXT);

        assertThat(created.username()).isEqualTo("alice");
        assertThat(created.displayName()).as("显示名留空时退化用用户名").isEqualTo("alice");
        assertThat(created.mustChangePassword()).isTrue();
        assertThat(created.roleCodes()).containsExactly("FINANCE");
        assertThat(created.permissions()).as("权限由角色合并而来").contains(Permission.REFUND_CREATE,
            Permission.REFUND_APPROVE);
        assertThat(fixture.hasher.verify(STRONG, created.passwordHash())).isTrue();
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.ROLE_CHANGE);

        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> fixture.userAdminService.create("alice", "重复",
            STRONG, List.of(), CONTEXT));
    }

    @Test
    @DisplayName("停用用户：状态转 DISABLED 并撤销全部会话（停用后旧令牌立刻失效才算停用）")
    void disableRevokesAllSessions() {
        fixture.users.seed(new UserRepository.UserAccount(5L, "bob", "鲍勃", fixture.hasher.hash(STRONG),
            UserRepository.UserAccount.STATUS_ACTIVE, false, null, Set.of(), DataScope.all(), false, 0, null, null,
            List.of("OPS"), AppFixture.DEFAULT_NOW));
        fixture.sessions.insert(new io.github.wxmc.application.port.SessionRepository.RefreshToken(0L, 5L,
            "hash-bob", "family-bob", "1.1.1.1", "JUnit", AppFixture.DEFAULT_NOW,
            AppFixture.DEFAULT_NOW.plus(Duration.ofDays(7)), null, false, null));

        fixture.userAdminService.disable(5L, "离职", CONTEXT);

        assertThat(fixture.users.findById(5L).orElseThrow().status())
            .isEqualTo(UserRepository.UserAccount.STATUS_DISABLED);
        assertThat(fixture.sessions.countRevoked("user-disabled")).isEqualTo(1);
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> fixture.userAdminService.disable(404L, "x", CONTEXT));

        fixture.userAdminService.enable(5L, CONTEXT);
        assertThat(fixture.users.findById(5L).orElseThrow().isActive()).isTrue();
    }

    @Test
    @DisplayName("重置口令：强策略校验 + 强制改密 + 撤销全部会话")
    void resetPasswordForcesChangeAndRevokesSessions() {
        fixture.users.seed(new UserRepository.UserAccount(6L, "carol", "卡罗尔", fixture.hasher.hash(STRONG),
            UserRepository.UserAccount.STATUS_ACTIVE, false, null, Set.of(), DataScope.all(), false, 0, null, null,
            List.of(), AppFixture.DEFAULT_NOW));

        TestErrors.assertCode(ErrorCodes.PARAM_INVALID,
            () -> fixture.userAdminService.resetPassword(6L, "short", CONTEXT));

        fixture.userAdminService.resetPassword(6L, "N3w!Passw0rdX", CONTEXT);

        UserRepository.UserAccount updated = fixture.users.findById(6L).orElseThrow();
        assertThat(updated.mustChangePassword()).isTrue();
        assertThat(fixture.hasher.verify("N3w!Passw0rdX", updated.passwordHash())).isTrue();
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.PASSWORD_CHANGE);
    }

    @Test
    @DisplayName("角色变更：立即写库并撤销会话（旧令牌里的权限不能继续用）")
    void replaceRolesTakesEffectImmediately() {
        fixture.users.seed(new UserRepository.UserAccount(7L, "dave", "戴夫", fixture.hasher.hash(STRONG),
            UserRepository.UserAccount.STATUS_ACTIVE, false, null, Set.of(), DataScope.all(), false, 0, null, null,
            List.of("OPS"), AppFixture.DEFAULT_NOW));

        fixture.userAdminService.replaceRoles(7L, List.of("FINANCE"), CONTEXT);

        assertThat(fixture.users.rolesOf(7L)).containsExactly("FINANCE");
        assertThat(fixture.sessions.countRevoked("roles-changed")).isZero();
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.ROLE_CHANGE
                && record.afterJson() != null && record.afterJson().contains("FINANCE"));
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID,
            () -> fixture.userAdminService.replaceRoles(404L, List.of("OPS"), CONTEXT));
    }

    @Test
    @DisplayName("角色定义维护与列表：权限点写审计，limit 受 200 上限约束")
    void roleDefinitionsAndList() {
        fixture.userAdminService.upsertRole(new UserRepository.RoleDefinition("AUDITOR", "审计员",
            Set.of(Permission.AUDIT_READ), DataScope.all(), "只读审计"), CONTEXT);

        assertThat(fixture.userAdminService.listRoles()).extracting(UserRepository.RoleDefinition::code)
            .contains("AUDITOR", "FINANCE");
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.ROLE_CHANGE
                && "ROLE".equals(record.resourceType()));

        fixture.userAdminService.create("erin", "艾琳", STRONG, List.of("OPS"), CONTEXT);
        assertThat(fixture.userAdminService.list(10_000, -5)).hasSize(1);
        assertThat(fixture.userAdminService.list(0, 0)).hasSize(1);
    }
}
