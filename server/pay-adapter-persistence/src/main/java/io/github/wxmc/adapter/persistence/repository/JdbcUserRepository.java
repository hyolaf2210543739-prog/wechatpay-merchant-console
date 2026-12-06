package io.github.wxmc.adapter.persistence.repository;

import io.github.wxmc.adapter.persistence.support.UtcTimes;
import io.github.wxmc.application.port.UserRepository;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.rbac.DataScopeType;
import io.github.wxmc.domain.rbac.Permission;
import io.github.wxmc.domain.security.SealedSecret;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@code sys_user / sys_role / sys_permission / sys_user_role / sys_role_permission / sys_data_scope}
 * 的 JDBC 实现。
 *
 * <p><b>为什么权限与数据范围都在仓储里装配</b>：两者都是"由角色推导出来的派生视图"，
 * 让每个上层调用点自己拼一次，迟早会出现"登录时算一遍、鉴权时算另一遍"的偏差。
 * 这里把它固化成一条查询链：用户 → 角色 → 权限点 / 数据范围。</p>
 *
 * <p><b>为什么未知权限码只告警不报错</b>：权限点会随版本增删，回滚时库里可能残留
 * 新版本的权限码。让登录因为"多了一个不认识的字符串"而整体失败，是把一次配置问题
 * 升级成一次不可用事故；正确做法是忽略未知码（最小权限原则天然满足）并留下告警。</p>
 *
 * <p><b>为什么数据范围空集不等于全量</b>：{@link DataScope} 用"空集合"表示
 * 一个商户都看不到，用 {@code ALL} 表示全公司。仓储严格按角色配置装配，
 * 绝不在"没查出范围"时兜底成 ALL —— 那正是越权漏洞的经典来源（企划书 11.6 A01）。</p>
 */
@Repository
public class JdbcUserRepository extends AbstractJdbcRepository implements UserRepository {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcUserRepository.class);

    private static final String USER_COLUMNS = "id, username, display_name, password_hash, status, mfa_enabled, "
        + "mfa_secret_cipher, mfa_wrapped_dek, kek_id, key_version, must_change_password, failed_attempts, "
        + "locked_until, last_login_at, created_at";

    private static final String INSERT_USER_SQL = "INSERT INTO sys_user (tenant_id, username, display_name, "
        + "password_hash, status, mfa_enabled, mfa_secret_cipher, mfa_wrapped_dek, kek_id, key_version, "
        + "must_change_password, failed_attempts, locked_until, last_login_at, created_at, updated_at) VALUES "
        + "('0', :username, :displayName, :passwordHash, :status, :mfaEnabled, :mfaCipher, :mfaWrappedDek, "
        + ":kekId, :keyVersion, :mustChangePassword, :failedAttempts, :lockedUntil, :lastLoginAt, :createdAt, "
        + ":updatedAt)";

    private static final String UPDATE_USER_SQL = "UPDATE sys_user SET display_name = :displayName, "
        + "password_hash = :passwordHash, status = :status, mfa_enabled = :mfaEnabled, "
        + "mfa_secret_cipher = :mfaCipher, mfa_wrapped_dek = :mfaWrappedDek, "
        + "kek_id = :kekId, key_version = :keyVersion, must_change_password = :mustChangePassword, "
        + "failed_attempts = :failedAttempts, locked_until = :lockedUntil, last_login_at = :lastLoginAt, "
        + "updated_at = :updatedAt WHERE id = :id";

    public JdbcUserRepository(DataSource dataSource, Clock clock) {
        super(dataSource, clock);
    }

    @Override
    public Optional<UserAccount> findByUsername(String username) {
        List<UserRow> rows = jdbc.query("SELECT " + USER_COLUMNS + " FROM sys_user WHERE username = ?",
            this::mapUserRow, username);
        return loadAccounts(rows).stream().findFirst();
    }

    @Override
    public Optional<UserAccount> findById(long id) {
        List<UserRow> rows = jdbc.query("SELECT " + USER_COLUMNS + " FROM sys_user WHERE id = ?",
            this::mapUserRow, id);
        return loadAccounts(rows).stream().findFirst();
    }

    @Override
    @Transactional
    public void update(UserAccount account) {
        SealedSecret secret = account.mfaSecret();
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("id", account.id())
            .addValue("displayName", account.displayName())
            .addValue("passwordHash", account.passwordHash())
            .addValue("status", account.status())
            .addValue("mfaEnabled", account.mfaEnabled() ? 1 : 0)
            .addValue("mfaCipher", secret == null ? null : secret.cipherText())
            .addValue("mfaWrappedDek", secret == null ? null : secret.wrappedDek())
            .addValue("kekId", secret == null ? null : secret.kekId())
            .addValue("keyVersion", secret == null ? 0 : secret.keyVersion())
            .addValue("mustChangePassword", account.mustChangePassword() ? 1 : 0)
            .addValue("failedAttempts", account.failedAttempts())
            .addValue("lockedUntil", UtcTimes.toDb(account.lockedUntil()))
            .addValue("lastLoginAt", UtcTimes.toDb(account.lastLoginAt()))
            .addValue("updatedAt", UtcTimes.toDb(now()));
        namedJdbc.update(UPDATE_USER_SQL, params);
    }

    @Override
    @Transactional
    public long insert(UserAccount account) {
        SealedSecret secret = account.mfaSecret();
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("username", account.username())
            .addValue("displayName", account.displayName())
            .addValue("passwordHash", account.passwordHash())
            .addValue("status", account.status())
            .addValue("mfaEnabled", account.mfaEnabled() ? 1 : 0)
            .addValue("mfaCipher", secret == null ? null : secret.cipherText())
            .addValue("mfaWrappedDek", secret == null ? null : secret.wrappedDek())
            .addValue("kekId", secret == null ? null : secret.kekId())
            .addValue("keyVersion", secret == null ? 0 : secret.keyVersion())
            .addValue("mustChangePassword", account.mustChangePassword() ? 1 : 0)
            .addValue("failedAttempts", account.failedAttempts())
            .addValue("lockedUntil", UtcTimes.toDb(account.lockedUntil()))
            .addValue("lastLoginAt", UtcTimes.toDb(account.lastLoginAt()))
            .addValue("createdAt", UtcTimes.toDb(account.createdAt() == null ? now() : account.createdAt()))
            .addValue("updatedAt", UtcTimes.toDb(now()));
        KeyHolder keyHolder = new GeneratedKeyHolder();
        namedJdbc.update(INSERT_USER_SQL, params, keyHolder, new String[] {"id"});
        long id = requireGeneratedId(keyHolder);
        // 建用户时连角色一起落库：调用方 create 之后立刻 findById 期望拿到权限，
        // 如果角色要另存一次，中间态就是"用户存在但没有任何权限"，登录会莫名其妙只有半套功能
        if (account.roleCodes() != null && !account.roleCodes().isEmpty()) {
            replaceUserRoles(id, account.roleCodes());
        }
        return id;
    }

    @Override
    public List<UserAccount> list(int limit, long offset) {
        return loadAccounts(jdbc.query("SELECT " + USER_COLUMNS + " FROM sys_user ORDER BY id ASC LIMIT ? OFFSET ?",
            this::mapUserRow, normalizeLimit(limit, 200), Math.max(offset, 0L)));
    }

    @Override
    public long count() {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class);
        return count == null ? 0L : count;
    }

    // ------------------------------------------------------------------
    // 角色
    // ------------------------------------------------------------------

    @Override
    public Optional<RoleDefinition> findRole(String roleCode) {
        List<RoleRow> rows = jdbc.query("SELECT id, role_code, role_name, description, data_scope_type "
            + "FROM sys_role WHERE role_code = ?", this::mapRoleRow, roleCode);
        return loadRoles(rows).stream().findFirst();
    }

    @Override
    public List<RoleDefinition> listRoles() {
        return loadRoles(jdbc.query("SELECT id, role_code, role_name, description, data_scope_type "
            + "FROM sys_role ORDER BY id ASC", this::mapRoleRow));
    }

    @Override
    @Transactional
    public void upsertRole(RoleDefinition role) {
        DataScope scope = role.dataScope() == null ? DataScope.none() : role.dataScope();
        List<Long> existing = jdbc.queryForList("SELECT id FROM sys_role WHERE role_code = ?", Long.class,
            role.code());
        long roleId;
        if (existing.isEmpty()) {
            KeyHolder keyHolder = new GeneratedKeyHolder();
            namedJdbc.update("INSERT INTO sys_role (role_code, role_name, description, data_scope_type, created_at) "
                    + "VALUES (:code, :name, :description, :scopeType, :createdAt)",
                new MapSqlParameterSource()
                    .addValue("code", role.code())
                    .addValue("name", role.name())
                    .addValue("description", role.description())
                    .addValue("scopeType", scope.type().name())
                    .addValue("createdAt", UtcTimes.toDb(now())), keyHolder, new String[] {"id"});
            roleId = requireGeneratedId(keyHolder);
        } else {
            roleId = existing.get(0);
            namedJdbc.update("UPDATE sys_role SET role_name = :name, description = :description, "
                    + "data_scope_type = :scopeType WHERE id = :id",
                new MapSqlParameterSource()
                    .addValue("id", roleId)
                    .addValue("name", role.name())
                    .addValue("description", role.description())
                    .addValue("scopeType", scope.type().name()));
        }
        replaceRolePermissions(roleId, role.permissions());
        replaceRoleDataScope(roleId, scope);
    }

    @Override
    @Transactional
    public void replaceUserRoles(long userId, List<String> roleCodes) {
        jdbc.update("DELETE FROM sys_user_role WHERE user_id = ?", userId);
        if (roleCodes == null || roleCodes.isEmpty()) {
            return;
        }
        Map<String, Long> roleIds = roleIdsByCode(roleCodes);
        List<Object[]> args = new ArrayList<>(roleCodes.size());
        for (String code : new LinkedHashSet<>(roleCodes)) {
            Long roleId = roleIds.get(code);
            if (roleId == null) {
                LOG.warn("忽略不存在的角色码: {}", code);
                continue;
            }
            args.add(new Object[] {userId, roleId});
        }
        if (!args.isEmpty()) {
            jdbc.batchUpdate("INSERT INTO sys_user_role (user_id, role_id) VALUES (?, ?)", args);
        }
    }

    // ------------------------------------------------------------------
    // 装配
    // ------------------------------------------------------------------

    private List<UserAccount> loadAccounts(List<UserRow> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<Long> userIds = rows.stream().map(UserRow::id).toList();
        Map<Long, List<String>> rolesByUser = rolesByUserIds(userIds);
        Set<String> allRoleCodes = new LinkedHashSet<>();
        rolesByUser.values().forEach(allRoleCodes::addAll);
        Map<String, Set<Permission>> permissions = permissionsByRole(allRoleCodes);
        Map<String, DataScope> scopes = dataScopeByRole(allRoleCodes);

        List<UserAccount> accounts = new ArrayList<>(rows.size());
        for (UserRow row : rows) {
            List<String> roleCodes = rolesByUser.getOrDefault(row.id(), List.of());
            Set<Permission> merged = new LinkedHashSet<>();
            List<DataScope> scopeParts = new ArrayList<>(roleCodes.size());
            for (String code : roleCodes) {
                merged.addAll(permissions.getOrDefault(code, Set.of()));
                DataScope scope = scopes.get(code);
                if (scope != null) {
                    scopeParts.add(scope);
                }
            }
            accounts.add(new UserAccount(row.id(), row.username(), row.displayName(), row.passwordHash(),
                row.status(), row.mfaEnabled(), row.mfaSecret(), Set.copyOf(merged), DataScope.union(scopeParts),
                row.mustChangePassword(), row.failedAttempts(), row.lockedUntil(), row.lastLoginAt(),
                List.copyOf(roleCodes), row.createdAt()));
        }
        return accounts;
    }

    private List<RoleDefinition> loadRoles(List<RoleRow> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<Long> roleIds = rows.stream().map(RoleRow::id).toList();
        Map<Long, Set<String>> permissionCodes = permissionCodesByRoleId(roleIds);
        Map<Long, DataScope> scopes = scopesByRoleId(roleIds);
        List<RoleDefinition> definitions = new ArrayList<>(rows.size());
        for (RoleRow row : rows) {
            Set<Permission> parsed = new LinkedHashSet<>();
            for (String code : permissionCodes.getOrDefault(row.id(), Set.of())) {
                parsePermission(code).ifPresent(parsed::add);
            }
            definitions.add(new RoleDefinition(row.roleCode(), row.roleName(), Set.copyOf(parsed),
                scopes.getOrDefault(row.id(), DataScope.none()), row.description()));
        }
        return definitions;
    }

    private Map<Long, List<String>> rolesByUserIds(Collection<Long> userIds) {
        Map<Long, List<String>> result = new LinkedHashMap<>();
        if (userIds.isEmpty()) {
            return result;
        }
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("ids", List.copyOf(userIds));
        namedJdbc.query("SELECT ur.user_id, r.role_code FROM sys_user_role ur JOIN sys_role r ON r.id = ur.role_id "
            + "WHERE ur.user_id IN (:ids) ORDER BY r.role_code ASC", params, rs -> {
                result.computeIfAbsent(rs.getLong("user_id"), key -> new ArrayList<>()).add(rs.getString("role_code"));
            });
        return result;
    }

    private Map<String, Set<Permission>> permissionsByRole(Collection<String> roleCodes) {
        Map<String, Set<Permission>> result = new LinkedHashMap<>();
        if (roleCodes.isEmpty()) {
            return result;
        }
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("codes", List.copyOf(roleCodes));
        namedJdbc.query("SELECT r.role_code, rp.permission_code FROM sys_role_permission rp "
            + "JOIN sys_role r ON r.id = rp.role_id WHERE r.role_code IN (:codes)", params, rs -> {
                String roleCode = rs.getString("role_code");
                String permissionCode = rs.getString("permission_code");
                parsePermission(permissionCode).ifPresent(permission ->
                    result.computeIfAbsent(roleCode, key -> new LinkedHashSet<>()).add(permission));
            });
        return result;
    }

    private Map<String, DataScope> dataScopeByRole(Collection<String> roleCodes) {
        Map<String, DataScope> result = new LinkedHashMap<>();
        if (roleCodes.isEmpty()) {
            return result;
        }
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("codes", List.copyOf(roleCodes));
        Map<String, DataScopeType> types = new LinkedHashMap<>();
        namedJdbc.query("SELECT role_code, data_scope_type FROM sys_role WHERE role_code IN (:codes)", params,
            rs -> {
                types.put(rs.getString("role_code"), DataScopeType.valueOf(rs.getString("data_scope_type")));
            });
        Map<String, Set<Long>> merchants = new LinkedHashMap<>();
        Map<String, Set<Long>> stores = new LinkedHashMap<>();
        namedJdbc.query("SELECT r.role_code, ds.scope_type, ds.merchant_id, ds.store_id FROM sys_data_scope ds "
            + "JOIN sys_role r ON r.id = ds.role_id WHERE r.role_code IN (:codes)", params, rs -> {
                String code = rs.getString("role_code");
                String scopeType = rs.getString("scope_type");
                Long merchantId = UtcTimes.readNullableLong(rs, "merchant_id");
                Long storeId = UtcTimes.readNullableLong(rs, "store_id");
                if ("MERCHANT".equals(scopeType) && merchantId != null) {
                    merchants.computeIfAbsent(code, key -> new LinkedHashSet<>()).add(merchantId);
                } else if ("STORE".equals(scopeType) && storeId != null) {
                    stores.computeIfAbsent(code, key -> new LinkedHashSet<>()).add(storeId);
                }
            });
        for (Map.Entry<String, DataScopeType> entry : types.entrySet()) {
            String code = entry.getKey();
            Set<Long> roleMerchants = merchants.getOrDefault(code, Set.of());
            if (entry.getValue() == DataScopeType.ALL) {
                result.put(code, DataScope.all());
            } else if (!stores.getOrDefault(code, Set.of()).isEmpty()) {
                result.put(code, DataScope.union(List.of(
                    DataScope.ofMerchants(roleMerchants), DataScope.ofStores(stores.get(code)))));
            } else {
                result.put(code, DataScope.ofMerchants(roleMerchants));
            }
        }
        return result;
    }

    private Map<Long, Set<String>> permissionCodesByRoleId(Collection<Long> roleIds) {
        Map<Long, Set<String>> result = new LinkedHashMap<>();
        if (roleIds.isEmpty()) {
            return result;
        }
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("ids", List.copyOf(roleIds));
        namedJdbc.query("SELECT role_id, permission_code FROM sys_role_permission WHERE role_id IN (:ids)", params,
            rs -> {
                result.computeIfAbsent(rs.getLong("role_id"), key -> new LinkedHashSet<>())
                    .add(rs.getString("permission_code"));
            });
        return result;
    }

    private Map<Long, DataScope> scopesByRoleId(Collection<Long> roleIds) {
        Map<Long, DataScope> result = new LinkedHashMap<>();
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("ids", List.copyOf(roleIds));
        Map<Long, DataScopeType> types = new LinkedHashMap<>();
        namedJdbc.query("SELECT id, data_scope_type FROM sys_role WHERE id IN (:ids)", params, rs -> {
            types.put(rs.getLong("id"), DataScopeType.valueOf(rs.getString("data_scope_type")));
        });
        Map<Long, Set<Long>> merchants = new LinkedHashMap<>();
        Map<Long, Set<Long>> stores = new LinkedHashMap<>();
        namedJdbc.query("SELECT role_id, scope_type, merchant_id, store_id FROM sys_data_scope "
            + "WHERE role_id IN (:ids)", params, rs -> {
                long roleId = rs.getLong("role_id");
                String scopeType = rs.getString("scope_type");
                Long merchantId = UtcTimes.readNullableLong(rs, "merchant_id");
                Long storeId = UtcTimes.readNullableLong(rs, "store_id");
                if ("MERCHANT".equals(scopeType) && merchantId != null) {
                    merchants.computeIfAbsent(roleId, key -> new LinkedHashSet<>()).add(merchantId);
                } else if ("STORE".equals(scopeType) && storeId != null) {
                    stores.computeIfAbsent(roleId, key -> new LinkedHashSet<>()).add(storeId);
                }
            });
        for (Map.Entry<Long, DataScopeType> entry : types.entrySet()) {
            Long roleId = entry.getKey();
            Set<Long> storeIds = stores.getOrDefault(roleId, Set.of());
            if (entry.getValue() == DataScopeType.ALL) {
                result.put(roleId, DataScope.all());
            } else if (!storeIds.isEmpty()) {
                result.put(roleId, DataScope.union(List.of(
                    DataScope.ofMerchants(merchants.getOrDefault(roleId, Set.of())), DataScope.ofStores(storeIds))));
            } else {
                result.put(roleId, DataScope.ofMerchants(merchants.getOrDefault(roleId, Set.of())));
            }
        }
        return result;
    }

    private Map<String, Long> roleIdsByCode(Collection<String> roleCodes) {
        Map<String, Long> result = new LinkedHashMap<>();
        if (roleCodes.isEmpty()) {
            return result;
        }
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("codes", List.copyOf(roleCodes));
        namedJdbc.query("SELECT id, role_code FROM sys_role WHERE role_code IN (:codes)", params, rs -> {
            result.put(rs.getString("role_code"), rs.getLong("id"));
        });
        return result;
    }

    private void replaceRolePermissions(long roleId, Set<Permission> permissions) {
        jdbc.update("DELETE FROM sys_role_permission WHERE role_id = ?", roleId);
        if (permissions == null || permissions.isEmpty()) {
            return;
        }
        List<Object[]> args = permissions.stream()
            .map(permission -> new Object[] {roleId, permission.code()})
            .toList();
        jdbc.batchUpdate("INSERT INTO sys_role_permission (role_id, permission_code) VALUES (?, ?)", args);
    }

    private void replaceRoleDataScope(long roleId, DataScope scope) {
        jdbc.update("DELETE FROM sys_data_scope WHERE role_id = ?", roleId);
        List<Object[]> args = new ArrayList<>();
        if (scope.type() == DataScopeType.MERCHANT) {
            for (Long merchantId : scope.merchantIds()) {
                args.add(new Object[] {roleId, "MERCHANT", merchantId, null});
            }
        }
        for (Long storeId : scope.storeIds()) {
            args.add(new Object[] {roleId, "STORE", null, storeId});
        }
        if (!args.isEmpty()) {
            jdbc.batchUpdate("INSERT INTO sys_data_scope (role_id, scope_type, merchant_id, store_id) "
                + "VALUES (?, ?, ?, ?)", args);
        }
    }

    private static Optional<Permission> parsePermission(String code) {
        try {
            return Optional.of(Permission.ofCode(code));
        } catch (IllegalArgumentException unknown) {
            LOG.warn("忽略未知权限码（可能来自更新版本的种子数据）: {}", code);
            return Optional.empty();
        }
    }

    // ------------------------------------------------------------------
    // 行映射
    // ------------------------------------------------------------------

    private UserRow mapUserRow(ResultSet rs, int rowNum) throws SQLException {
        SealedSecret mfaSecret = null;
        String cipher = rs.getString("mfa_secret_cipher");
        if (cipher != null && !cipher.isBlank()) {
            mfaSecret = new SealedSecret(cipher, rs.getString("mfa_wrapped_dek"), rs.getString("kek_id"),
                Math.max(rs.getInt("key_version"), 1), SealedSecret.ALG_AES_256_GCM);
        }
        return new UserRow(
            rs.getLong("id"),
            rs.getString("username"),
            rs.getString("display_name"),
            rs.getString("password_hash"),
            rs.getString("status"),
            rs.getBoolean("mfa_enabled"),
            mfaSecret,
            rs.getBoolean("must_change_password"),
            rs.getInt("failed_attempts"),
            UtcTimes.readInstant(rs, "locked_until"),
            UtcTimes.readInstant(rs, "last_login_at"),
            UtcTimes.readInstant(rs, "created_at"));
    }

    private RoleRow mapRoleRow(ResultSet rs, int rowNum) throws SQLException {
        return new RoleRow(rs.getLong("id"), rs.getString("role_code"), rs.getString("role_name"),
            rs.getString("description"));
    }

    /** 用户的原始行（权限、角色另行装配）。 */
    private record UserRow(long id, String username, String displayName, String passwordHash, String status,
                           boolean mfaEnabled, SealedSecret mfaSecret, boolean mustChangePassword,
                           int failedAttempts, Instant lockedUntil, Instant lastLoginAt, Instant createdAt) {
    }

    /** 角色的原始行。 */
    private record RoleRow(long id, String roleCode, String roleName, String description) {
    }
}
