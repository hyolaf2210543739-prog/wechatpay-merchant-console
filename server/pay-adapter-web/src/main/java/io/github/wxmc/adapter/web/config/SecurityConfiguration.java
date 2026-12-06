package io.github.wxmc.adapter.web.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.wxmc.adapter.web.api.ApiResponse;
import io.github.wxmc.adapter.web.security.JwtAuthenticationFilter;
import io.github.wxmc.adapter.web.security.JwtTokenIssuer;
import io.github.wxmc.adapter.web.security.MfaGateFilter;
import io.github.wxmc.adapter.web.security.MpTokenIssuer;
import io.github.wxmc.adapter.web.security.PasswordHashers;
import io.github.wxmc.adapter.web.security.Rfc6238TotpVerifier;
import io.github.wxmc.adapter.web.web.TraceIdFilter;
import io.github.wxmc.application.port.PasswordHasher;
import io.github.wxmc.application.port.MpSessionTokenPort;
import io.github.wxmc.application.port.TokenIssuer;
import io.github.wxmc.application.port.TotpVerifier;
import io.github.wxmc.domain.common.ErrorCodes;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * 安全配置：无状态 JWT + 默认拒绝 + 安全响应头。
 *
 * <p>几个刻意的选择：</p>
 * <ul>
 *   <li><b>不用 Session</b>：管理端与回调网关都必须能水平扩容；</li>
 *   <li><b>不用 Cookie 承载令牌</b>，因此 CSRF 不构成主要威胁面；
 *       令牌放 Authorization 头 + 前端内存，配合 CSP 与 SameSite 策略（企划书 11.9）；</li>
 *   <li><b>默认拒绝</b>：除登录/刷新/健康检查/回调外，一律需要认证；</li>
 *   <li><b>安全头</b>：HSTS、X-Frame-Options=DENY、CSP、Referrer-Policy。</li>
 * </ul>
 */
@Configuration
@EnableWebSecurity
@EnableConfigurationProperties(WxmcSecurityProperties.class)
public class SecurityConfiguration {

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, TokenIssuer tokenIssuer,
                                                   ObjectMapper objectMapper,
                                                   WxmcSecurityProperties properties) throws Exception {
        http.csrf(AbstractHttpConfigurer::disable)
            .cors(cors -> cors.configurationSource(corsConfigurationSource(properties)))
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .headers(headers -> headers
                .frameOptions(frame -> frame.deny())
                .httpStrictTransportSecurity(hsts -> hsts
                    .includeSubDomains(true)
                    .maxAgeInSeconds(31_536_000))
                .referrerPolicy(referrer -> referrer
                    .policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN))
                .contentTypeOptions(options -> { })
                .contentSecurityPolicy(csp -> csp.policyDirectives(
                    "default-src 'self'; script-src 'self'; object-src 'none'; frame-ancestors 'none'")))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                .requestMatchers("/api/v1/auth/login", "/api/v1/auth/mfa/verify", "/api/v1/auth/refresh")
                .permitAll()
                .requestMatchers("/notify/**").permitAll()
                .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info").permitAll()
                .requestMatchers("/api/v1/public/**").permitAll()
                .requestMatchers("/error").permitAll()
                .anyRequest().authenticated())
            .exceptionHandling(handling -> handling
                .authenticationEntryPoint((request, response, ex) -> writeError(response, objectMapper,
                    HttpServletResponse.SC_UNAUTHORIZED, ErrorCodes.UNAUTHENTICATED, "登录状态无效，请重新登录"))
                .accessDeniedHandler((request, response, ex) -> writeError(response, objectMapper,
                    HttpServletResponse.SC_FORBIDDEN, ErrorCodes.FORBIDDEN, "没有该操作的权限")))
            .addFilterBefore(new JwtAuthenticationFilter(tokenIssuer), UsernamePasswordAuthenticationFilter.class)
            // 强制 MFA 闸门必须在鉴权之后：它依赖已解析出的主体角色与 mfaBound 声明
            .addFilterAfter(new MfaGateFilter(objectMapper), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    private void writeError(HttpServletResponse response, ObjectMapper objectMapper, int status, String code,
                            String message) throws java.io.IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getWriter(),
            ApiResponse.fail(code, message, TraceIdFilter.currentTraceId()));
    }

    private CorsConfigurationSource corsConfigurationSource(WxmcSecurityProperties properties) {
        CorsConfiguration configuration = new CorsConfiguration();
        List<String> origins = properties.allowedOrigins();
        if (origins.isEmpty()) {
            // 默认同源部署：不注册任何跨域来源，避免"顺手开 * "这种最常见的安全事故
            configuration.setAllowedOrigins(List.of());
        } else {
            configuration.setAllowedOrigins(origins);
        }
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(List.of("Authorization", "Content-Type", "Idempotency-Key", "X-Trace-Id"));
        configuration.setExposedHeaders(List.of("X-Trace-Id", "X-RateLimit-Remaining"));
        configuration.setAllowCredentials(false);
        configuration.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", configuration);
        return source;
    }

    @Bean
    public TokenIssuer tokenIssuer(WxmcSecurityProperties properties) {
        return new JwtTokenIssuer(properties.jwtSecret(), properties.accessTokenTtl(),
            properties.mfaChallengeTtl());
    }

    /**
     * 小程序登录态令牌（2 小时，短于管理端刷新周期：小程序端可以重新 wx.login）。
     */
    @Bean
    public MpSessionTokenPort mpSessionTokenPort(WxmcSecurityProperties properties) {
        return new MpTokenIssuer(properties.jwtSecret(), java.time.Duration.ofHours(2));
    }

    @Bean
    public PasswordHasher passwordHasher() {
        return new PasswordHashers();
    }

    @Bean
    public TotpVerifier totpVerifier() {
        return new Rfc6238TotpVerifier();
    }
}
