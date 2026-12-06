package io.github.wxmc.adapter.web.security;

import io.github.wxmc.application.port.MpSessionTokenPort;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 小程序接口鉴权：从 {@code Authorization: Bearer} 或 {@code X-Mp-Token} 解析小程序令牌。
 *
 * <p>解析成功写入请求属性，控制器通过 {@link #current(HttpServletRequest)} 读取；
 * 解析失败统一 401，不区分"格式错/过期/类型不对"，避免给探测者反馈信号。</p>
 */
public class MpAuthInterceptor implements HandlerInterceptor {

    private static final String ATTRIBUTE = "wxmc.mp.claims";
    private static final String HEADER = "X-Mp-Token";

    private final MpSessionTokenPort tokenPort;

    public MpAuthInterceptor(MpSessionTokenPort tokenPort) {
        this.tokenPort = tokenPort;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String token = extract(request);
        if (token == null) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return false;
        }
        return tokenPort.parse(token).map(claims -> {
            request.setAttribute(ATTRIBUTE, claims);
            return true;
        }).orElseGet(() -> {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return false;
        });
    }

    private String extract(HttpServletRequest request) {
        String header = request.getHeader(HEADER);
        if (header != null && !header.isBlank()) {
            return header.trim();
        }
        String authorization = request.getHeader("Authorization");
        if (authorization != null && authorization.startsWith("Bearer ")) {
            return authorization.substring("Bearer ".length()).trim();
        }
        return null;
    }

    /** 取当前小程序身份；未通过拦截器时抛 NPE 级别的编程错误（不应发生）。 */
    public static MpSessionTokenPort.MpClaims current(HttpServletRequest request) {
        Object claims = request.getAttribute(ATTRIBUTE);
        if (!(claims instanceof MpSessionTokenPort.MpClaims value)) {
            throw new IllegalStateException("小程序鉴权拦截器未生效");
        }
        return value;
    }
}
