package io.github.wxmc.adapter.web.security;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 权限拦截：按方法/类上的 {@link RequirePermission} 校验当前主体。
 *
 * <p>放在 Interceptor 而不是纯方法体里判断，是为了让"这个接口需要什么权限"
 * 在路由注册处就能一眼看到，评审时也能静态检查（附录 A 要求默认拒绝）。</p>
 */
public class PermissionInterceptor implements HandlerInterceptor {

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod method)) {
            return true;
        }
        RequirePermission annotation = method.getMethodAnnotation(RequirePermission.class);
        if (annotation == null) {
            annotation = method.getBeanType().getAnnotation(RequirePermission.class);
        }
        if (annotation == null) {
            return true;
        }
        WxmcPrincipal principal = CurrentUser.principalOrNull();
        if (principal == null) {
            throw new DomainException(ErrorCodes.UNAUTHENTICATED, "请先登录");
        }
        if (!principal.has(annotation.value())) {
            throw new DomainException(ErrorCodes.PERMISSION_DENIED,
                "缺少权限：" + annotation.value().label());
        }
        return true;
    }
}
