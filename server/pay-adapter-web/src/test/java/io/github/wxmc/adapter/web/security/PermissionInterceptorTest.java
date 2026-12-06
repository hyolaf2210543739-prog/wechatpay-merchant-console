package io.github.wxmc.adapter.web.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.rbac.Permission;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.method.HandlerMethod;

class PermissionInterceptorTest {

    private final PermissionInterceptor interceptor = new PermissionInterceptor();

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private void login(Set<Permission> permissions) {
        WxmcPrincipal principal = new WxmcPrincipal(1L, "alice", Set.of("OPERATOR"), permissions,
            DataScope.all(), true);
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(principal, "t", java.util.List.of()));
    }

    @Test
    @DisplayName("有权限点则放行；无权限点抛 70001（默认拒绝）")
    void permissionEnforced() throws Exception {
        HandlerMethod handler = mockHandler(Permission.REFUND_CREATE);
        login(Set.of(Permission.REFUND_CREATE));
        assertThat(interceptor.preHandle(new MockHttpServletRequest(), new MockHttpServletResponse(), handler))
            .isTrue();

        login(Set.of(Permission.ORDER_READ));
        assertThatThrownBy(() -> interceptor.preHandle(new MockHttpServletRequest(),
            new MockHttpServletResponse(), handler))
            .isInstanceOf(DomainException.class)
            .extracting(ex -> ((DomainException) ex).code()).isEqualTo(ErrorCodes.PERMISSION_DENIED);
    }

    @Test
    @DisplayName("未登录访问需权限接口 → 401")
    void unauthenticated() throws Exception {
        HandlerMethod handler = mockHandler(Permission.MERCHANT_READ);
        assertThatThrownBy(() -> interceptor.preHandle(new MockHttpServletRequest(),
            new MockHttpServletResponse(), handler))
            .isInstanceOf(DomainException.class)
            .extracting(ex -> ((DomainException) ex).code()).isEqualTo(ErrorCodes.UNAUTHENTICATED);
    }

    @Test
    @DisplayName("未标注权限的处理器直接放行（如认证接口）")
    void noAnnotation() throws Exception {
        HandlerMethod handler = mock(HandlerMethod.class);
        when(handler.getMethodAnnotation(RequirePermission.class)).thenReturn(null);
        when(handler.getBeanType()).thenReturn((Class) Object.class);
        assertThat(interceptor.preHandle(new MockHttpServletRequest(), new MockHttpServletResponse(), handler))
            .isTrue();
    }

    private HandlerMethod mockHandler(Permission permission) {
        RequirePermission annotation = mock(RequirePermission.class);
        when(annotation.value()).thenReturn(permission);
        HandlerMethod handler = mock(HandlerMethod.class);
        when(handler.getMethodAnnotation(RequirePermission.class)).thenReturn(annotation);
        return handler;
    }
}
