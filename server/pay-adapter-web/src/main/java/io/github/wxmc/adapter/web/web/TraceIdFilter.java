package io.github.wxmc.adapter.web.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 链路标识注入：每个请求一个 {@code trace_id}，贯穿日志、审计与响应体（企划书 15.1）。
 *
 * <p>必须排在最前（{@code HIGHEST_PRECEDENCE}）：否则在鉴权失败等早期分支里
 * 拿不到 trace_id，用户报障时会话两边对不上。</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

    /** MDC 键名，与日志 pattern 中的 %X{trace_id} 对应。 */
    public static final String TRACE_ID = "trace_id";
    private static final String HEADER = "X-Trace-Id";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String incoming = request.getHeader(HEADER);
        String traceId = sanitize(incoming);
        MDC.put(TRACE_ID, traceId);
        response.setHeader(HEADER, traceId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            MDC.remove(TRACE_ID);
        }
    }

    private String sanitize(String incoming) {
        if (incoming != null && incoming.matches("^[0-9a-fA-F]{32}$")) {
            return incoming.toLowerCase(java.util.Locale.ROOT);
        }
        return UUID.randomUUID().toString().replace("-", "");
    }

    /** 供应用层构造审计上下文使用。 */
    public static String currentTraceId() {
        String value = MDC.get(TRACE_ID);
        return value == null ? UUID.randomUUID().toString().replace("-", "") : value;
    }
}
