package io.github.wxmc.adapter.web.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.wxmc.adapter.web.api.ApiResponse;
import io.github.wxmc.adapter.web.web.TraceIdFilter;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.rbac.RoleCodes;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 强制 MFA 闸门（企划书 11.2：管理员、财务强制 TOTP MFA）。
 *
 * <p>设计取舍：不是"没绑 MFA 就不许登录"（那会导致管理员永远无法完成绑定），
 * 而是"没绑 MFA 的强制角色只能访问认证相关接口"。
 * 这样既能登录进去绑定，又不能让未完成二次验证的管理员动用业务权限。</p>
 */
public class MfaGateFilter extends OncePerRequestFilter {

    /** 需要强制 MFA 的角色。 */
    private static final java.util.Set<String> MFA_REQUIRED_ROLES = java.util.Set.of(RoleCodes.SUPER_ADMIN,
        RoleCodes.FINANCE);

    private final ObjectMapper objectMapper;

    public MfaGateFilter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        WxmcPrincipal principal = CurrentUser.principalOrNull();
        String path = request.getRequestURI();
        boolean authEndpoint = path.startsWith("/api/v1/auth/");
        if (principal != null && !principal.mfaBound() && !authEndpoint
            && principal.roles().stream().anyMatch(MFA_REQUIRED_ROLES::contains)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            objectMapper.writeValue(response.getWriter(), ApiResponse.fail(ErrorCodes.MFA_REQUIRED,
                "管理员与财务账号必须先在「个人设置」绑定动态码（MFA）后才能使用管理功能",
                TraceIdFilter.currentTraceId()));
            return;
        }
        chain.doFilter(request, response);
    }
}
