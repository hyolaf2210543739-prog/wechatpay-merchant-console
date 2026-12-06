package io.github.wxmc.bootstrap.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.wxmc.adapter.web.config.WxmcSecurityProperties;
import io.github.wxmc.adapter.web.idempotency.IdempotencyFilter;
import io.github.wxmc.adapter.web.ratelimit.RateLimitFilter;
import io.github.wxmc.adapter.web.web.RequestSizeLimitFilter;
import io.github.wxmc.application.support.IdempotencyService;
import org.springframework.boot.autoconfigure.security.SecurityProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * 过滤器装配。
 *
 * <p>顺序很重要：</p>
 * <ol>
 *   <li>TraceId：最前（错误响应也要带 trace_id）；</li>
 *   <li>限流：在安全链之前（登录接口必须先被限流保护，否则撞库直接打到 BCrypt）；</li>
 *   <li>安全链：Spring Security；</li>
 *   <li>幂等：在安全链之后（需要已认证主体，且只拦写请求）。</li>
 * </ol>
 */
@Configuration(proxyBeanMethods = false)
public class WebFilterConfiguration {

    @Bean
    public FilterRegistrationBean<RequestSizeLimitFilter> requestSizeLimitFilterRegistration(
        ObjectMapper objectMapper) {
        FilterRegistrationBean<RequestSizeLimitFilter> registration =
            new FilterRegistrationBean<>(new RequestSizeLimitFilter(objectMapper));
        registration.addUrlPatterns("/api/*", "/notify/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 5);
        registration.setName("requestSizeLimitFilter");
        return registration;
    }

    @Bean
    public FilterRegistrationBean<RateLimitFilter> rateLimitFilterRegistration(
        WxmcSecurityProperties properties, ObjectMapper objectMapper) {
        FilterRegistrationBean<RateLimitFilter> registration =
            new FilterRegistrationBean<>(new RateLimitFilter(properties, objectMapper));
        registration.addUrlPatterns("/api/*", "/notify/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        registration.setName("rateLimitFilter");
        return registration;
    }

    @Bean
    public FilterRegistrationBean<IdempotencyFilter> idempotencyFilterRegistration(
        IdempotencyService idempotencyService, ObjectMapper objectMapper) {
        FilterRegistrationBean<IdempotencyFilter> registration =
            new FilterRegistrationBean<>(new IdempotencyFilter(idempotencyService, objectMapper));
        registration.addUrlPatterns("/api/*");
        registration.setOrder(SecurityProperties.DEFAULT_FILTER_ORDER + 10);
        registration.setName("idempotencyFilter");
        return registration;
    }
}
