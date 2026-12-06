package io.github.wxmc.adapter.persistence.repository;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.adapter.persistence.support.RepositoryTestSupport;
import io.github.wxmc.adapter.persistence.support.TestFixtures;
import io.github.wxmc.application.port.UserRepository;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.rbac.DataScopeType;
import io.github.wxmc.domain.rbac.Permission;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link JdbcUserRepository} 集成测试（RBAC + 数据范围）。
 *
 * <p>内置角色来自 Flyway 种子（H2 schema 里有等价数据），因此这里同时验证了
 * "种子数据与 domain 的 Permission 枚举对得上"这件事——一旦有人改名权限码，
 * 登录后拿到的权限集就会少一项，这类问题极难在人工测试中发现。</p>
 */
class UserRepositoryTest extends RepositoryTestSupport {

    private JdbcUserRepository repository() {
        return new JdbcUserRepository(db.dataSource(), TestFixtures.FIXED_CLOCK);
    }

    @Test
    @DisplayName("种子角色：SUPER_ADMIN 拥有全部权限且数据范围为 ALL")
    void superAdminHasAllPermissionsAndGlobalScope() {
        JdbcUserRepository repository = repository();

        UserRepository.RoleDefinition role = repository.findRole("SUPER_ADMIN").orElseThrow();

        assertThat(role.permissions()).hasSize(Permission.values().length);
        assertThat(role.permissions()).contains(Permission.CONFIG_MANAGE, Permission.ROLE_MANAGE);
        assertThat(role.dataScope().type()).isEqualTo(DataScopeType.ALL);
        assertThat(role.dataScope().allowsMerchant(123_456L)).isTrue();
        assertThat(repository.listRoles()).hasSize(4);
    }

    @Test
    @DisplayName("种子角色：FINANCE 只有财务相关权限，且默认看不到任何商户（需显式授权）")
    void financeRoleIsLeastPrivilege() {
        JdbcUserRepository repository = repository();

        UserRepository.RoleDefinition role = repository.findRole("FINANCE").orElseThrow();

        assertThat(role.permissions()).contains(Permission.REFUND_CREATE, Permission.REFUND_APPROVE,
            Permission.RECONCILE_HANDLE);
        assertThat(role.permissions()).doesNotContain(Permission.USER_MANAGE, Permission.CERT_MANAGE);
        assertThat(role.dataScope().type()).isEqualTo(DataScopeType.MERCHANT);
        assertThat(role.dataScope().isEmpty()).isTrue();
        assertThat(role.dataScope().allowsMerchant(1L)).isFalse();
        assertThat(repository.findRole("NOT_EXISTS")).isEmpty();
    }

    @Test
    @DisplayName("建用户：角色与权限一起落库，权限按角色并集装配")
    void insertPersistsRolesAndMergedPermissions() {
        JdbcUserRepository repository = repository();

        long id = repository.insert(TestFixtures.user("alice", "FINANCE", "OPERATOR"));

        UserRepository.UserAccount account = repository.findByUsername("alice").orElseThrow();
        assertThat(account.id()).isEqualTo(id);
        assertThat(account.roleCodes()).containsExactlyInAnyOrder("FINANCE", "OPERATOR");
        assertThat(account.permissions()).hasSize(10);
        assertThat(account.has(Permission.REFUND_APPROVE)).isTrue();
        assertThat(account.has(Permission.ORDER_MANUAL_FIX)).isTrue();
        assertThat(account.has(Permission.USER_MANAGE)).isFalse();
        assertThat(account.dataScope().isEmpty()).as("两个角色都没有显式授权范围").isTrue();
        assertThat(account.isActive()).isTrue();
        assertThat(repository.count()).isEqualTo(1L);
    }

    @Test
    @DisplayName("数据范围装配：角色被授予指定商户后，用户按并集可见")
    void dataScopeIsMergedFromRoles() {
        JdbcUserRepository repository = repository();
        repository.upsertRole(new UserRepository.RoleDefinition("ANALYST", "分析师",
            Set.of(Permission.REPORT_READ), DataScope.ofMerchants(Set.of(1001L, 1002L)), "只看两家商户报表"));
        repository.insert(TestFixtures.user("bob", "ANALYST"));

        UserRepository.RoleDefinition role = repository.findRole("ANALYST").orElseThrow();
        assertThat(role.permissions()).containsExactly(Permission.REPORT_READ);
        assertThat(role.dataScope().merchantIds()).containsExactlyInAnyOrder(1001L, 1002L);

        UserRepository.UserAccount account = repository.findByUsername("bob").orElseThrow();
        assertThat(account.dataScope().allowsMerchant(1001L)).isTrue();
        assertThat(account.dataScope().allowsMerchant(1003L)).isFalse();
        assertThat(account.permissions()).containsExactly(Permission.REPORT_READ);
    }

    @Test
    @DisplayName("角色更新：权限集合是覆盖式的（新增的消失、被删的补回）")
    void upsertRoleReplacesPermissions() {
        JdbcUserRepository repository = repository();
        repository.upsertRole(new UserRepository.RoleDefinition("TEMP", "临时角色",
            Set.of(Permission.ORDER_READ, Permission.REPORT_READ), DataScope.all(), "初始"));
        repository.upsertRole(new UserRepository.RoleDefinition("TEMP", "临时角色v2",
            Set.of(Permission.AUDIT_READ), DataScope.all(), "更新后"));

        UserRepository.RoleDefinition role = repository.findRole("TEMP").orElseThrow();
        assertThat(role.name()).isEqualTo("临时角色v2");
        assertThat(role.permissions()).containsExactly(Permission.AUDIT_READ);
        assertThat(role.description()).isEqualTo("更新后");
    }

    @Test
    @DisplayName("替换用户角色：旧角色解绑、新角色生效；未知角色码被忽略")
    void replaceUserRolesRebindsRoles() {
        JdbcUserRepository repository = repository();
        long id = repository.insert(TestFixtures.user("carol", "OPERATOR"));

        repository.replaceUserRoles(id, List.of("AUDITOR", "NO_SUCH_ROLE"));

        UserRepository.UserAccount account = repository.findByUsername("carol").orElseThrow();
        assertThat(account.roleCodes()).containsExactly("AUDITOR");
        assertThat(account.permissions()).contains(Permission.AUDIT_READ);
        assertThat(account.permissions()).doesNotContain(Permission.ORDER_MANUAL_FIX);
        assertThat(db.jdbc().queryForObject("SELECT COUNT(*) FROM sys_user_role WHERE user_id = ?",
            Long.class, id)).isEqualTo(1L);
    }

    @Test
    @DisplayName("用户更新：MFA 密钥以密文落库、状态变更生效")
    void updatePersistsMfaSecretAndStatus() {
        JdbcUserRepository repository = repository();
        long id = repository.insert(TestFixtures.user("dave", "SUPER_ADMIN"));

        UserRepository.UserAccount account = repository.findById(id).orElseThrow();
        repository.update(account.withMfa(TestFixtures.cipher().seal("TOTP-SECRET"), true));
        repository.update(repository.findById(id).orElseThrow()
            .withStatus(UserRepository.UserAccount.STATUS_DISABLED));

        assertThat(db.jdbc().queryForObject("SELECT mfa_secret_cipher FROM sys_user WHERE id = ?",
            String.class, id)).as("MFA 密钥只存密文").doesNotContain("TOTP-SECRET");
        UserRepository.UserAccount stored = repository.findById(id).orElseThrow();
        assertThat(stored.mfaEnabled()).isTrue();
        assertThat(TestFixtures.cipher().open(stored.mfaSecret())).isEqualTo("TOTP-SECRET");
        assertThat(stored.isActive()).isFalse();
    }

    @Test
    @DisplayName("未知权限码只告警不报错（回滚残留的新版本权限码不应让登录失败）")
    void unknownPermissionCodesAreIgnored() {
        JdbcUserRepository repository = repository();
        Long roleId = db.jdbc().queryForObject("SELECT id FROM sys_role WHERE role_code = 'SUPER_ADMIN'",
            Long.class);
        db.jdbc().update("INSERT INTO sys_role_permission (role_id, permission_code) VALUES (?, ?)",
            roleId, "future:unknown");

        UserRepository.RoleDefinition role = repository.findRole("SUPER_ADMIN").orElseThrow();
        assertThat(role.permissions()).hasSize(Permission.values().length);
    }

    @Test
    @DisplayName("列表与计数：按 id 升序分页")
    void listsUsersWithLimitAndOffset() {
        JdbcUserRepository repository = repository();
        repository.insert(TestFixtures.user("u1", "OPERATOR"));
        repository.insert(TestFixtures.user("u2", "OPERATOR"));
        repository.insert(TestFixtures.user("u3", "OPERATOR"));

        assertThat(repository.list(2, 0)).extracting(UserRepository.UserAccount::username)
            .containsExactly("u1", "u2");
        assertThat(repository.list(2, 2)).extracting(UserRepository.UserAccount::username)
            .containsExactly("u3");
        assertThat(repository.count()).isEqualTo(3L);
        assertThat(repository.findByUsername("nobody")).isEmpty();
        assertThat(repository.findById(999_999L)).isEmpty();
    }
}
