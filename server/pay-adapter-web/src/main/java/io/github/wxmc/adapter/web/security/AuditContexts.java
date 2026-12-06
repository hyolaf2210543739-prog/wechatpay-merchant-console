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
     * 取真实客户端 IP：仅在可信代理层设置 X-Forwarded-For 时使用，
     * 否则取 {@code remoteAddr}——防伪造 IP 刷限流。
     */
    public static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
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
