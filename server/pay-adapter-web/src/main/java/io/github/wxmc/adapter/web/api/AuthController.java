package io.github.wxmc.adapter.web.api;

import io.github.wxmc.adapter.web.security.CurrentUser;
import io.github.wxmc.adapter.web.security.WxmcPrincipal;
import io.github.wxmc.adapter.web.web.TraceIdFilter;
import io.github.wxmc.application.dto.LoginCommand;
import io.github.wxmc.application.dto.LoginResult;
import io.github.wxmc.application.dto.MfaBinding;
import io.github.wxmc.application.dto.TokenPair;
import io.github.wxmc.application.port.UserRepository;
import io.github.wxmc.application.service.AuthApplicationService;
import io.github.wxmc.domain.rbac.Permission;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 认证接口。
 *
 * <p>注意：{@code /login} 与 {@code /mfa/verify} 在安全配置里被放行，
 * 其余一律需要访问令牌；{@code /logout} 与 {@code /refresh} 使用刷新令牌自证身份。</p>
 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthApplicationService authService;
    private final UserRepository users;

    public AuthController(AuthApplicationService authService, UserRepository users) {
        this.authService = authService;
        this.users = users;
    }

    @PostMapping("/login")
    public ApiResponse<LoginResult> login(@Valid @RequestBody LoginRequest request, HttpServletRequest http) {
        LoginResult result = authService.login(new LoginCommand(request.username(), request.password(),
            io.github.wxmc.adapter.web.security.AuditContexts.clientIp(http), http.getHeader("User-Agent")));
        return ApiResponse.ok(result, TraceIdFilter.currentTraceId());
    }

    @PostMapping("/mfa/verify")
    public ApiResponse<TokenPair> verifyMfa(@Valid @RequestBody MfaVerifyRequest request, HttpServletRequest http) {
        TokenPair pair = authService.verifyMfa(request.challengeToken(), request.code(),
            io.github.wxmc.adapter.web.security.AuditContexts.clientIp(http), http.getHeader("User-Agent"));
        return ApiResponse.ok(pair, TraceIdFilter.currentTraceId());
    }

    @PostMapping("/refresh")
    public ApiResponse<TokenPair> refresh(@Valid @RequestBody RefreshRequest request, HttpServletRequest http) {
        TokenPair pair = authService.refresh(request.refreshToken(),
            io.github.wxmc.adapter.web.security.AuditContexts.clientIp(http), http.getHeader("User-Agent"));
        return ApiResponse.ok(pair, TraceIdFilter.currentTraceId());
    }

    @PostMapping("/logout")
    public ApiResponse<Void> logout(@Valid @RequestBody RefreshRequest request) {
        authService.logout(request.refreshToken());
        return ApiResponse.ok(null, TraceIdFilter.currentTraceId());
    }

    @GetMapping("/me")
    public ApiResponse<MeResponse> me() {
        WxmcPrincipal principal = CurrentUser.requirePrincipal();
        UserRepository.UserAccount account = users.findById(principal.userId()).orElse(null);
        MeResponse response = new MeResponse(principal.userId(), principal.username(),
            account == null ? principal.username() : account.displayName(),
            account != null && account.mfaEnabled(),
            account != null && account.mustChangePassword(),
            List.copyOf(principal.roles()),
            principal.permissions().stream().map(Permission::code).toList(),
            new ScopeBody(principal.dataScope().type().name(), List.copyOf(principal.dataScope().merchantIds()),
                List.copyOf(principal.dataScope().storeIds())));
        return ApiResponse.ok(response, TraceIdFilter.currentTraceId());
    }

    @PostMapping("/password")
    public ApiResponse<Void> changePassword(@Valid @RequestBody ChangePasswordRequest request) {
        authService.changePassword(CurrentUser.requirePrincipal().userId(), request.oldPassword(),
            request.newPassword());
        return ApiResponse.ok(null, TraceIdFilter.currentTraceId());
    }

    @PostMapping("/mfa/bind")
    public ApiResponse<MfaBinding> beginMfaBinding() {
        return ApiResponse.ok(authService.beginMfaBinding(CurrentUser.requirePrincipal().userId()),
            TraceIdFilter.currentTraceId());
    }

    @PostMapping("/mfa/bind/confirm")
    public ApiResponse<Void> confirmMfaBinding(@Valid @RequestBody MfaConfirmRequest request) {
        authService.confirmMfaBinding(CurrentUser.requirePrincipal().userId(), request.code());
        return ApiResponse.ok(null, TraceIdFilter.currentTraceId());
    }

    /** 登录请求。 */
    public record LoginRequest(@NotBlank String username, @NotBlank String password) {
    }

    /** MFA 校验请求。 */
    public record MfaVerifyRequest(@NotBlank String challengeToken, @NotBlank String code) {
    }

    /** 刷新 / 登出请求。 */
    public record RefreshRequest(@NotBlank String refreshToken) {
    }

    /** 修改口令请求。 */
    public record ChangePasswordRequest(@NotBlank String oldPassword, @NotBlank String newPassword) {
    }

    /** MFA 绑定确认请求。 */
    public record MfaConfirmRequest(@NotBlank String code) {
    }

    /** 当前用户信息。 */
    public record MeResponse(long userId, String username, String displayName, boolean mfaBound,
                             boolean mustChangePassword, List<String> roles, List<String> permissions,
                             ScopeBody dataScope) {
    }

    /** 数据范围。 */
    public record ScopeBody(String type, List<Long> merchantIds, List<Long> storeIds) {
    }

    /** 供 bootstrap 检查用户是否必须改密（预留）。 */
    public static boolean mustChangePassword(UserRepository.UserAccount account) {
        return account.mustChangePassword();
    }
}
