package io.github.wxmc.adapter.web.security;

import io.github.wxmc.application.port.TokenIssuer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Bearer 令牌鉴权过滤器。
 *
 * <p>令牌非法/过期时<b>不抛异常、不写响应</b>，只是不设置认证上下文，
 * 交由 Spring Security 的 entry point 统一返回 401——避免在过滤器里手写响应体
 * 导致错误格式与全局约定不一致。</p>
 */
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final String HEADER = "Authorization";
    private static final String PREFIX = "Bearer ";

    private final TokenIssuer tokenIssuer;

    public JwtAuthenticationFilter(TokenIssuer tokenIssuer) {
        this.tokenIssuer = tokenIssuer;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String header = request.getHeader(HEADER);
        if (header != null && header.startsWith(PREFIX)) {
            String token = header.substring(PREFIX.length()).trim();
            tokenIssuer.parse(token).ifPresent(claims -> {
                WxmcPrincipal principal = new WxmcPrincipal(claims.userId(), claims.username(), claims.roles(),
                    claims.permissions(), claims.scope(), claims.mfaBound());
                List<SimpleGrantedAuthority> authorities = claims.permissions().stream()
                    .map(permission -> new SimpleGrantedAuthority(permission.code()))
                    .toList();
                var authentication = new UsernamePasswordAuthenticationToken(principal, token, authorities);
                SecurityContextHolder.getContext().setAuthentication(authentication);
            });
        }
        filterChain.doFilter(request, response);
    }
}
