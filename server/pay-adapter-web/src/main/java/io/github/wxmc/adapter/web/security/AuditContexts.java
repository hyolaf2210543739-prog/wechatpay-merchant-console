package io.github.wxmc.adapter.web.security;

import io.github.wxmc.adapter.web.web.TraceIdFilter;
import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.domain.audit.AuditRecord;
import jakarta.servlet.http.HttpServletRequest;

/**
 * 从请求上下文构造审计上下文（trace_id / 操作人 / IP / UA）。
 */
public final class AuditContexts {

    private static final int MAX_UA_LENGTH = 255;

    private AuditContexts() {
    }

    public static AuditContext of(HttpServletRequest request) {
        WxmcPrincipal principal = CurrentUser.principalOrNull();
        return new AuditContext(TraceIdFilter.currentTraceId(), AuditRecord.ActorType.USER,
            principal == null ? "anonymous" : String.valueOf(principal.userId()),
            clientIp(request), truncate(request.getHeader("User-Agent")));
    }

    public static AuditContext system(String action) {
        return new AuditContext(TraceIdFilter.currentTraceId(), AuditRecord.ActorType.SYSTEM, action,
            "127.0.0.1", "scheduler");
    }

    /**
     * 是否信任 {@code X-Forwarded-For}。
     *
     * <p>默认 <b>false</b>：直接信任 XFF 首段等于把"绕过限流 / 伪造审计 IP"的开关
     * 交给了客户端（企划书 11.6 A01 的典型变体）。只有部署在 Nginx/云 LB 之后、
     * 且代理会覆写该头时才打开（{@code wxmc.security.trust-forwarded-headers=true}）。</p>
     */
    private static volatile boolean trustForwardedHeaders = false;

    public static void setTrustForwardedHeaders(boolean trust) {
        trustForwardedHeaders = trust;
    }

    /**
     * 取真实客户端 IP。
     *
     * <p>可信代理场景取 XFF 第一段（最靠近客户端的那一跳）；否则只信 {@code remoteAddr}。</p>
     */
    public static String clientIp(HttpServletRequest request) {
        if (trustForwardedHeaders) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                return forwarded.split(",")[0].trim();
            }
            String realIp = request.getHeader("X-Real-IP");
            if (realIp != null && !realIp.isBlank()) {
                return realIp.trim();
            }
        }
        return request.getRemoteAddr();
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() > MAX_UA_LENGTH ? value.substring(0, MAX_UA_LENGTH) : value;
    }
}
