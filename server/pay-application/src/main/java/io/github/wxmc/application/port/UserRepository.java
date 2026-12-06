package io.github.wxmc.application.port;

import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.rbac.Permission;
import io.github.wxmc.domain.security.SealedSecret;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 用户与角色仓储端口（RBAC + 数据权限）。
 */
public interface UserRepository {

    Optional<UserAccount> findByUsername(String username);

    Optional<UserAccount> findById(long id);

    void update(UserAccount account);

    /** @return 自增主键 */
    long insert(UserAccount account);

    List<UserAccount> list(int limit, long offset);

    long count();

    /** 角色定义（权限点集合）。 */
    Optional<RoleDefinition> findRole(String roleCode);

    List<RoleDefinition> listRoles();

    void upsertRole(RoleDefinition role);

    void replaceUserRoles(long userId, List<String> roleCodes);

    /**
     * 后台用户。
     *
     * @param permissions  功能权限（由角色合并而来）
     * @param dataScope    数据范围（由角色 + 显式授权合并而来）
     * @param mfaSecret    已绑定 TOTP 时非空（信封加密存储）
     */
    record UserAccount(
        long id,
        String username,
        String displayName,
        String passwordHash,
        String status,
        boolean mfaEnabled,
        SealedSecret mfaSecret,
        Set<Permission> permissions,
        DataScope dataScope,
        boolean mustChangePassword,
        int failedAttempts,
        Instant lockedUntil,
        Instant lastLoginAt,
        List<String> roleCodes,
        Instant createdAt
    ) {
        public static final String STATUS_ACTIVE = "ACTIVE";
        public static final String STATUS_DISABLED = "DISABLED";

        public boolean isActive() {
            return STATUS_ACTIVE.equals(status);
        }

        public boolean has(Permission permission) {
            return permissions != null && permissions.contains(permission);
        }

        public UserAccount withPasswordHash(String newHash, boolean requireChange) {
            return new UserAccount(id, username, displayName, newHash, status, mfaEnabled, mfaSecret,
                permissions, dataScope, requireChange, failedAttempts, lockedUntil, lastLoginAt, roleCodes, createdAt);
        }

        public UserAccount withMfa(SealedSecret secret, boolean enabled) {
            return new UserAccount(id, username, displayName, passwordHash, status, enabled, secret,
                permissions, dataScope, mustChangePassword, failedAttempts, lockedUntil, lastLoginAt, roleCodes,
                createdAt);
        }

        /**
         * 记录一次成功登录。
         *
         * <p><b>不</b>清除 {@code mustChangePassword}：首登改密的要求必须由"真的改了密"
         * 来消除，否则只要登录一次就自动放行，等于首登强制改密形同虚设。</p>
         */
        public UserAccount withLogin(Instant at) {
            return new UserAccount(id, username, displayName, passwordHash, status, mfaEnabled, mfaSecret,
                permissions, dataScope, mustChangePassword, 0, null, at, roleCodes, createdAt);
        }

        public UserAccount withFailedAttempts(int attempts, Instant lockedTill) {
            return new UserAccount(id, username, displayName, passwordHash, status, mfaEnabled, mfaSecret,
                permissions, dataScope, mustChangePassword, attempts, lockedTill, lastLoginAt, roleCodes, createdAt);
        }

        public UserAccount withStatus(String newStatus) {
            return new UserAccount(id, username, displayName, passwordHash, newStatus, mfaEnabled, mfaSecret,
                permissions, dataScope, mustChangePassword, failedAttempts, lockedUntil, lastLoginAt, roleCodes,
                createdAt);
        }
    }

    /**
     * 角色定义。
     */
    record RoleDefinition(String code, String name, Set<Permission> permissions,
                          DataScope dataScope, String description) {
    }
}
