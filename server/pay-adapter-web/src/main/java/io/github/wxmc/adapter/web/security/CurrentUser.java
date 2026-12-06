package io.github.wxmc.adapter.web.security;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.rbac.DataScope;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * 当前登录主体的读取入口。
 */
public final class CurrentUser {

    private CurrentUser() {
    }

    public static WxmcPrincipal principalOrNull() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof WxmcPrincipal principal)) {
            return null;
        }
        return principal;
    }

    public static WxmcPrincipal requirePrincipal() {
        WxmcPrincipal principal = principalOrNull();
        if (principal == null) {
            throw new DomainException(ErrorCodes.UNAUTHENTICATED, "请先登录");
        }
        return principal;
    }

    /** 数据范围一律来自令牌，绝不接受前端传入。 */
    public static DataScope dataScope() {
        return requirePrincipal().dataScope();
    }
}
