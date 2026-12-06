package io.github.wxmc.adapter.web.ratelimit;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.wxmc.adapter.web.api.ApiResponse;
import io.github.wxmc.adapter.web.config.WxmcSecurityProperties;
import io.github.wxmc.adapter.web.security.AuditContexts;
import io.github.wxmc.adapter.web.web.TraceIdFilter;
import io.github.wxmc.domain.common.ErrorCodes;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * IP 级限流过滤器（企划书 11.7 三层令牌桶中的第一层）。
 *
 * <p>登录与回调单独一档阈值：</p>
 * <ul>
 *   <li>登录：严（挡撞库），5 次/秒/IP；</li>
 *   <li>回调：宽（挡洪水但绝不能把正常重试挡掉），200 次/秒/IP；</li>
 *   <li>其他：常规值。</li>
 * </ul>
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private static final String REMAINING_HEADER = "X-RateLimit-Remaining";

    private final TokenBucketRateLimiter general;
    private final TokenBucketRateLimiter login;
    private final TokenBucketRateLimiter callback;
    private final ObjectMapper objectMapper;

    public RateLimitFilter(WxmcSecurityProperties properties, ObjectMapper objectMapper) {
        this.general = new TokenBucketRateLimiter(properties.ipRateLimitPerSecond(), properties.ipRateLimitBurst());
        this.login = new TokenBucketRateLimiter(properties.authRateLimitPerSecond(),
            properties.authRateLimitBurst());
        this.callback = new TokenBucketRateLimiter(properties.callbackRateLimitPerSecond(),
            properties.callbackRateLimitBurst());
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String path = request.getRequestURI();
        String ip = AuditContexts.clientIp(request);
        TokenBucketRateLimiter limiter = limiterFor(path);
        String key = limiter == general ? "ip:" + ip : bucketPrefix(path) + ip;
        int remaining = limiter.tryAcquire(key);
        response.setHeader(REMAINING_HEADER, String.valueOf(Math.max(remaining, 0)));
        if (remaining < 0) {
            response.setStatus(429);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            response.setHeader("Retry-After", "1");
            objectMapper.writeValue(response.getWriter(), ApiResponse.fail(ErrorCodes.RATE_LIMITED,
                "请求过于频繁，请稍后重试", TraceIdFilter.currentTraceId()));
            return;
        }
        filterChain.doFilter(request, response);
    }

    private TokenBucketRateLimiter limiterFor(String path) {
        if (path.startsWith("/notify/")) {
            return callback;
        }
        if (path.startsWith("/api/v1/auth/")) {
            return login;
        }
        return general;
    }

    private String bucketPrefix(String path) {
        if (path.startsWith("/notify/")) {
            return "notify:";
        }
        return "auth:";
    }
}
