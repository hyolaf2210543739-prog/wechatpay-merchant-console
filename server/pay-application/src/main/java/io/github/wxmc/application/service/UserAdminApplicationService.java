package io.github.wxmc.application.service;

import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.port.PasswordHasher;
import io.github.wxmc.application.port.SessionRepository;
import io.github.wxmc.application.port.UserRepository;
import io.github.wxmc.application.support.PasswordPolicy;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.rbac.Permission;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 用户与角色管理（P0 模块六）。
 *
 * <p>三个硬约束：新建用户强制首登改密；重置口令后撤销全部会话；
 * 角色变更立即影响权限（令牌 15 分钟过期，最迟 15 分钟内生效，
 * 需要"立刻生效"时前端应引导重新登录）。</p>
 */
public class UserAdminApplicationService {

    private static final int MAX_LIST = 200;

    private final UserRepository users;
    private final SessionRepository sessions;
    private final PasswordHasher hasher;
    private final AuditService audit;
    private final Clock clock;

    public UserAdminApplicationService(UserRepository users, SessionRepository sessions, PasswordHasher hasher,
                                       AuditService audit, Clock clock) {
        this.users = users;
        this.sessions = sessions;
        this.hasher = hasher;
        this.audit = audit;
        this.clock = clock;
    }

    public List<UserRepository.UserAccount> list(int limit, long offset) {
        return users.list(Math.min(limit <= 0 ? 50 : limit, MAX_LIST), Math.max(offset, 0));
    }

    public UserRepository.UserAccount create(String username, String displayName, String rawPassword,
                                             List<String> roleCodes, AuditContext context) {
        if (username == null || !username.matches("^[a-zA-Z0-9_.-]{3,32}$")) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "用户名必须是 3~32 位字母数字或 _.-");
        }
        if (users.findByUsername(username).isPresent()) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "用户名已存在");
        }
        PasswordPolicy.validate(rawPassword, username);
        Set<Permission> permissions = permissionsOf(roleCodes);
        UserRepository.UserAccount account = new UserRepository.UserAccount(0L, username,
            displayName == null || displayName.isBlank() ? username : displayName,
            hasher.hash(rawPassword), UserRepository.UserAccount.STATUS_ACTIVE, false, null, permissions,
            DataScope.none(), true, 0, null, null, roleCodes == null ? List.of() : List.copyOf(roleCodes),
            clock.instant());
        long id = users.insert(account);
        audit.success(context, AuditAction.ROLE_CHANGE, "USER", username, null,
            Map.of("created", true, "roles", account.roleCodes()));
        return users.findById(id).orElse(account);
    }

    public void disable(long userId, String reason, AuditContext context) {
        UserRepository.UserAccount user = users.findById(userId)
            .orElseThrow(() -> new DomainException(ErrorCodes.PARAM_INVALID, "用户不存在"));
        users.update(user.withStatus(UserRepository.UserAccount.STATUS_DISABLED));
        sessions.revokeAllForUser(userId, "user-disabled", clock.instant());
        audit.success(context, AuditAction.ROLE_CHANGE, "USER", user.username(),
            Map.of("status", user.status()), Map.of("status", UserRepository.UserAccount.STATUS_DISABLED,
                "reason", String.valueOf(reason)));
    }

    public void enable(long userId, AuditContext context) {
        UserRepository.UserAccount user = users.findById(userId)
            .orElseThrow(() -> new DomainException(ErrorCodes.PARAM_INVALID, "用户不存在"));
        users.update(user.withStatus(UserRepository.UserAccount.STATUS_ACTIVE));
        audit.success(context, AuditAction.ROLE_CHANGE, "USER", user.username(),
            Map.of("status", user.status()), Map.of("status", UserRepository.UserAccount.STATUS_ACTIVE));
    }

    public void resetPassword(long userId, String newPassword, AuditContext context) {
        UserRepository.UserAccount user = users.findById(userId)
            .orElseThrow(() -> new DomainException(ErrorCodes.PARAM_INVALID, "用户不存在"));
        PasswordPolicy.validate(newPassword, user.username());
        users.update(user.withPasswordHash(hasher.hash(newPassword), true));
        sessions.revokeAllForUser(userId, "password-reset", clock.instant());
        audit.success(context, AuditAction.PASSWORD_CHANGE, "USER", user.username(), null,
            Map.of("resetBy", context.actorId()));
    }

    public void replaceRoles(long userId, List<String> roleCodes, AuditContext context) {
        Objects.requireNonNull(roleCodes, "roleCodes");
        UserRepository.UserAccount user = users.findById(userId)
            .orElseThrow(() -> new DomainException(ErrorCodes.PARAM_INVALID, "用户不存在"));
        users.replaceUserRoles(userId, roleCodes);
        sessions.revokeAllForUser(userId, "roles-changed", clock.instant());
        audit.success(context, AuditAction.ROLE_CHANGE, "USER", user.username(),
            Map.of("roles", user.roleCodes()), Map.of("roles", roleCodes));
    }

    public List<UserRepository.RoleDefinition> listRoles() {
        return users.listRoles();
    }

    public void upsertRole(UserRepository.RoleDefinition role, AuditContext context) {
        users.upsertRole(role);
        audit.success(context, AuditAction.ROLE_CHANGE, "ROLE", role.code(), null,
            Map.of("permissions", role.permissions().stream().map(Permission::code).toList(),
                "dataScopeType", role.dataScope().type().name()));
    }

    private Set<Permission> permissionsOf(List<String> roleCodes) {
        if (roleCodes == null || roleCodes.isEmpty()) {
            return Set.of();
        }
        Set<Permission> permissions = new java.util.HashSet<>();
        for (String code : roleCodes) {
            users.findRole(code).ifPresent(role -> permissions.addAll(role.permissions()));
        }
        return Set.copyOf(permissions);
    }
}
