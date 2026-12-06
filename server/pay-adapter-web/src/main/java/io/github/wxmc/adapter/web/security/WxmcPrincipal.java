package io.github.wxmc.adapter.web.security;

import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.rbac.Permission;
import java.util.Objects;
import java.util.Set;

/**
 * 当前登录主体（从访问令牌解析而来）。
 *
 * <p>数据范围与权限点是<b>服务端从令牌推导</b>的，请求体里出现的 merchant_id
 * 只作为"缩窄条件"，绝不作为授权依据（企划书 11.6 A01）。</p>
 */
public record WxmcPrincipal(
    long userId,
    String username,
    Set<String> roles,
    Set<Permission> permissions,
    DataScope dataScope,
    boolean mfaBound
) {

    public WxmcPrincipal {
        Objects.requireNonNull(username, "username");
        roles = roles == null ? Set.of() : Set.copyOf(roles);
        permissions = permissions == null ? Set.of() : Set.copyOf(permissions);
        dataScope = dataScope == null ? DataScope.none() : dataScope;
    }

    public boolean has(Permission permission) {
        return permissions.contains(permission);
    }
}
