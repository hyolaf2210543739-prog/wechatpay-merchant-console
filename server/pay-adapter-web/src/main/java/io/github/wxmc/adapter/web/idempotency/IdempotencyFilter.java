package io.github.wxmc.adapter.web.idempotency;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.wxmc.adapter.web.api.ApiResponse;
import io.github.wxmc.adapter.web.web.TraceIdFilter;
import io.github.wxmc.application.port.IdempotencyStore;
import io.github.wxmc.application.support.IdempotencyService;
import io.github.wxmc.domain.audit.AuditHasher;
import io.github.wxmc.domain.common.ErrorCodes;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 写接口幂等过滤器（企划书 8 / 11.7）。
 *
 * <p>语义：</p>
 * <ul>
 *   <li>同 key + 同请求指纹 + 已有成功响应 → 直接重放首次结果（不重复执行）；</li>
 *   <li>同 key + 同指纹但仍在处理中 → 409，提示客户端稍后重试；</li>
 *   <li>同 key + 不同指纹 → 409 冲突（防止客户端复用 key 发不同请求）；</li>
 *   <li>首次执行失败 → 释放占位，允许重试。</li>
 * </ul>
 */
public class IdempotencyFilter extends OncePerRequestFilter {

    private static final String HEADER = "Idempotency-Key";
    private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");
    /** 表示"占位中"的响应状态，用于区分并发重复请求。 */
    private static final int PENDING_STATUS = 0;

    private final IdempotencyService idempotencyService;
    private final ObjectMapper objectMapper;

    public IdempotencyFilter(IdempotencyService idempotencyService, ObjectMapper objectMapper) {
        this.idempotencyService = idempotencyService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String key = request.getHeader(HEADER);
        return key == null || key.isBlank() || !WRITE_METHODS.contains(request.getMethod())
            || request.getRequestURI().startsWith("/api/v1/auth/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String key = request.getHeader(HEADER);
        byte[] body = request.getInputStream().readAllBytes();
        String fingerprint = AuditHasher.sha256Hex(request.getMethod() + "\n" + request.getRequestURI() + "\n"
            + String.valueOf(request.getQueryString()) + "\n" + AuditHasher.sha256Hex(
                new String(body, StandardCharsets.ISO_8859_1)));
        CachedBodyRequest wrappedRequest = new CachedBodyRequest(request, body);

        Optional<IdempotencyStore.StoredResponse> existing;
        try {
            existing = idempotencyService.begin(key, fingerprint);
        } catch (RuntimeException ex) {
            writeJson(response, HttpServletResponse.SC_CONFLICT, ErrorCodes.IDEMPOTENCY_CONFLICT,
                "同一 Idempotency-Key 被用于不同的请求内容");
            return;
        }
        if (existing.isPresent()) {
            IdempotencyStore.StoredResponse stored = existing.orElseThrow();
            if (stored.status() == PENDING_STATUS) {
                writeJson(response, HttpServletResponse.SC_CONFLICT, ErrorCodes.IDEMPOTENCY_CONFLICT,
                    "相同请求正在处理中，请稍后重试");
                return;
            }
            response.setStatus(stored.status());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write(stored.bodyJson());
            response.getWriter().flush();
            return;
        }

        CapturingResponseWrapper capture = new CapturingResponseWrapper(response);
        try {
            filterChain.doFilter(wrappedRequest, capture);
        } finally {
            int status = capture.getStatus();
            byte[] content = capture.captured();
            if (status >= 200 && status < 300) {
                idempotencyService.complete(key, fingerprint, status, new String(content, StandardCharsets.UTF_8));
            } else {
                // 失败不缓存：允许客户端修正后用同一 key 重试
                idempotencyService.abort(key);
            }
            capture.flushTo(response);
        }
    }

    private void writeJson(HttpServletResponse response, int status, String code, String message)
        throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getWriter(), ApiResponse.fail(code, message, TraceIdFilter.currentTraceId()));
    }
}
