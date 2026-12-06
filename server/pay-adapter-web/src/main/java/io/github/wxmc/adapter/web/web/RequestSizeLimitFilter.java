package io.github.wxmc.adapter.web.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.wxmc.adapter.web.api.ApiResponse;
import io.github.wxmc.domain.common.ErrorCodes;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 请求体大小限制（企划书 11.7：请求体 ≤256KB，回调 ≤64KB，超限 413）。
 *
 * <p>放在最前面用 {@code Content-Length} 快速拒绝，避免把几十 MB 的报文读进内存——
 * 这是最廉价也最有效的 DoS 防护之一。没有 Content-Length（chunked）的请求
 * 由 Tomcat 的 {@code maxSwallowSize} 与后续的业务校验兜住。</p>
 */
public class RequestSizeLimitFilter extends OncePerRequestFilter {

    /** 管理端写接口上限 256KB。 */
    private static final long MAX_API_BODY = 256L * 1024L;
    /** 回调上限 64KB（由渠道报文规格决定）。 */
    private static final long MAX_CALLBACK_BODY = 64L * 1024L;

    private final ObjectMapper objectMapper;

    public RequestSizeLimitFilter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        long declared = request.getContentLengthLong();
        long limit = request.getRequestURI().startsWith("/notify/") ? MAX_CALLBACK_BODY : MAX_API_BODY;
        if (declared > limit) {
            response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            objectMapper.writeValue(response.getWriter(), ApiResponse.fail(ErrorCodes.PARAM_INVALID,
                "请求体超过 " + (limit / 1024) + "KB 限制", TraceIdFilter.currentTraceId()));
            return;
        }
        chain.doFilter(request, response);
    }
}
