package io.github.wxmc.adapter.web.api;

import io.github.wxmc.adapter.web.security.AuditContexts;
import io.github.wxmc.adapter.web.security.CurrentUser;
import io.github.wxmc.adapter.web.security.RequirePermission;
import io.github.wxmc.adapter.web.web.TraceIdFilter;
import io.github.wxmc.application.port.UserRepository;
import io.github.wxmc.application.service.UserAdminApplicationService;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.rbac.DataScopeType;
import io.github.wxmc.domain.rbac.Permission;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.Set;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户与角色管理接口（P0 模块六）。
 */
@RestController
@RequestMapping("/api/v1")
public class UserController {

    private final UserAdminApplicationService userService;

    public UserController(UserAdminApplicationService userService) {
        this.userService = userService;
    }

    @GetMapping("/users")
    @RequirePermission(Permission.USER_MANAGE)
    public ApiResponse<List<UserView>> listUsers(@RequestParam(required = false, defaultValue = "50") int limit,
                                                 @RequestParam(required = false, defaultValue = "0") long offset) {
        return ApiResponse.ok(userService.list(limit, offset).stream().map(UserView::of).toList(),
            TraceIdFilter.currentTraceId());
    }

    @PostMapping("/users")
    @RequirePermission(Permission.USER_MANAGE)
    public ApiResponse<UserView> createUser(@Valid @RequestBody CreateUserRequest request, HttpServletRequest http) {
        UserRepository.UserAccount account = userService.create(request.username(), request.displayName(),
            request.password(), request.roleCodes(), AuditContexts.of(http));
        return ApiResponse.ok(UserView.of(account), TraceIdFilter.currentTraceId());
    }

    @PostMapping("/users/{id}/disable")
    @RequirePermission(Permission.USER_MANAGE)
    public ApiResponse<Void> disable(@PathVariable long id, @RequestBody(required = false) ReasonRequest request,
                                     HttpServletRequest http) {
        userService.disable(id, request == null ? null : request.reason(), AuditContexts.of(http));
        return ApiResponse.ok(null, TraceIdFilter.currentTraceId());
    }

    @PostMapping("/users/{id}/enable")
    @RequirePermission(Permission.USER_MANAGE)
    public ApiResponse<Void> enable(@PathVariable long id, HttpServletRequest http) {
        userService.enable(id, AuditContexts.of(http));
        return ApiResponse.ok(null, TraceIdFilter.currentTraceId());
    }

    @PostMapping("/users/{id}/reset-password")
    @RequirePermission(Permission.USER_MANAGE)
    public ApiResponse<Void> resetPassword(@PathVariable long id,
                                           @Valid @RequestBody ResetPasswordRequest request,
                                           HttpServletRequest http) {
        userService.resetPassword(id, request.newPassword(), AuditContexts.of(http));
        return ApiResponse.ok(null, TraceIdFilter.currentTraceId());
    }

    @PostMapping("/users/{id}/roles")
    @RequirePermission(Permission.ROLE_MANAGE)
    public ApiResponse<Void> replaceRoles(@PathVariable long id, @Valid @RequestBody RolesRequest request,
                                          HttpServletRequest http) {
        userService.replaceRoles(id, request.roleCodes(), AuditContexts.of(http));
        return ApiResponse.ok(null, TraceIdFilter.currentTraceId());
    }

    @GetMapping("/roles")
    @RequirePermission(Permission.ROLE_MANAGE)
    public ApiResponse<List<RoleView>> listRoles() {
        return ApiResponse.ok(userService.listRoles().stream().map(RoleView::of).toList(),
            TraceIdFilter.currentTraceId());
    }

    @PostMapping("/roles")
    @RequirePermission(Permission.ROLE_MANAGE)
    public ApiResponse<Void> upsertRole(@Valid @RequestBody RoleRequest request, HttpServletRequest http) {
        Set<Permission> permissions = request.permissions().stream().map(Permission::ofCode)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
        DataScope scope = switch (request.dataScopeType()) {
            case ALL -> DataScope.all();
            case STORE -> DataScope.ofStores(Set.copyOf(request.storeIds() == null ? List.of() : request.storeIds()));
            case MERCHANT -> DataScope.ofMerchants(Set.copyOf(
                request.merchantIds() == null ? List.of() : request.merchantIds()));
        };
        userService.upsertRole(new UserRepository.RoleDefinition(request.code(), request.name(), permissions,
            scope, request.description()), AuditContexts.of(http));
        return ApiResponse.ok(null, TraceIdFilter.currentTraceId());
    }

    @GetMapping("/permissions")
    @RequirePermission(Permission.ROLE_MANAGE)
    public ApiResponse<List<PermissionView>> listPermissions() {
        return ApiResponse.ok(java.util.Arrays.stream(Permission.values())
            .map(p -> new PermissionView(p.code(), p.label())).toList(), TraceIdFilter.currentTraceId());
    }

    /** 用户视图（不含哈希与密钥）。 */
    public record UserView(long id, String username, String displayName, String status, boolean mfaEnabled,
                           List<String> roles, List<String> permissions, String dataScopeType,
                           boolean mustChangePassword, java.time.Instant lastLoginAt) {

        public static UserView of(UserRepository.UserAccount account) {
            return new UserView(account.id(), account.username(), account.displayName(), account.status(),
                account.mfaEnabled(), account.roleCodes() == null ? List.of() : account.roleCodes(),
                account.permissions() == null ? List.of()
                    : account.permissions().stream().map(Permission::code).toList(),
                account.dataScope() == null ? DataScopeType.MERCHANT.name() : account.dataScope().type().name(),
                account.mustChangePassword(), account.lastLoginAt());
        }
    }

    /** 角色视图。 */
    public record RoleView(String code, String name, String description, List<String> permissions,
                           String dataScopeType) {

        public static RoleView of(UserRepository.RoleDefinition role) {
            return new RoleView(role.code(), role.name(), role.description(),
                role.permissions().stream().map(Permission::code).toList(),
                role.dataScope() == null ? DataScopeType.MERCHANT.name() : role.dataScope().type().name());
        }
    }

    /** 权限点视图。 */
    public record PermissionView(String code, String label) {
    }

    /** 新建用户请求。 */
    public record CreateUserRequest(@NotBlank String username, String displayName, @NotBlank String password,
                                    List<String> roleCodes) {
    }

    /** 重置口令请求。 */
    public record ResetPasswordRequest(@NotBlank String newPassword) {
    }

    /** 角色分配请求。 */
    public record RolesRequest(@NotNull List<String> roleCodes) {
    }

    /** 停用/启用原因。 */
    public record ReasonRequest(String reason) {
    }

    /** 角色定义请求。 */
    public record RoleRequest(@NotBlank String code, @NotBlank String name, String description,
                              @NotNull List<String> permissions, @NotNull DataScopeType dataScopeType,
                              List<Long> merchantIds, List<Long> storeIds) {
    }
}
