package io.github.wxmc.application.fake;

import io.github.wxmc.application.port.UserRepository;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 内存用户与角色仓储。{@link UserRepository.UserAccount} 是不可变记录，
 * 所有 withXxx 都会产出新对象，update 时必须整条替换。
 */
public final class FakeUserRepository implements UserRepository {

    private final Map<Long, UserAccount> byId = new LinkedHashMap<>();
    private final Map<String, Long> idByUsername = new LinkedHashMap<>();
    private final Map<String, RoleDefinition> roles = new LinkedHashMap<>();
    private final Map<Long, List<String>> userRoles = new LinkedHashMap<>();
    private long sequence;

    public FakeUserRepository seed(UserAccount... accounts) {
        for (UserAccount account : accounts) {
            long id = account.id() != 0 ? account.id() : ++sequence;
            sequence = Math.max(sequence, id);
            byId.put(id, account);
            idByUsername.put(account.username(), id);
        }
        return this;
    }

    public FakeUserRepository seedRole(RoleDefinition role) {
        roles.put(role.code(), role);
        return this;
    }

    @Override
    public Optional<UserAccount> findByUsername(String username) {
        Long id = idByUsername.get(username);
        return id == null ? Optional.empty() : findById(id);
    }

    @Override
    public Optional<UserAccount> findById(long id) {
        return Optional.ofNullable(byId.get(id));
    }

    @Override
    public void update(UserAccount account) {
        byId.put(account.id(), account);
        idByUsername.put(account.username(), account.id());
    }

    @Override
    public long insert(UserAccount account) {
        long id = account.id() != 0 ? account.id() : ++sequence;
        sequence = Math.max(sequence, id);
        UserAccount stored = new UserAccount(id, account.username(), account.displayName(), account.passwordHash(),
            account.status(), account.mfaEnabled(), account.mfaSecret(), account.permissions(), account.dataScope(),
            account.mustChangePassword(), account.failedAttempts(), account.lockedUntil(), account.lastLoginAt(),
            account.roleCodes(), account.createdAt());
        byId.put(id, stored);
        idByUsername.put(account.username(), id);
        return id;
    }

    @Override
    public List<UserAccount> list(int limit, long offset) {
        return byId.values().stream().skip(offset).limit(limit).toList();
    }

    @Override
    public long count() {
        return byId.size();
    }

    @Override
    public Optional<RoleDefinition> findRole(String roleCode) {
        return Optional.ofNullable(roles.get(roleCode));
    }

    @Override
    public List<RoleDefinition> listRoles() {
        return new ArrayList<>(roles.values());
    }

    @Override
    public void upsertRole(RoleDefinition role) {
        roles.put(role.code(), role);
    }

    @Override
    public void replaceUserRoles(long userId, List<String> roleCodes) {
        userRoles.put(userId, List.copyOf(roleCodes));
        UserAccount account = byId.get(userId);
        if (account != null) {
            byId.put(userId, new UserAccount(account.id(), account.username(), account.displayName(),
                account.passwordHash(), account.status(), account.mfaEnabled(), account.mfaSecret(),
                account.permissions(), account.dataScope(), account.mustChangePassword(), account.failedAttempts(),
                account.lockedUntil(), account.lastLoginAt(), List.copyOf(roleCodes), account.createdAt()));
        }
    }

    public List<String> rolesOf(long userId) {
        return userRoles.getOrDefault(userId, List.of());
    }
}
