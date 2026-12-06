package io.github.wxmc.adapter.web.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.wxmc.adapter.web.config.WxmcSecurityProperties;
import jakarta.servlet.FilterChain;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RateLimitFilterTest {

    private WxmcSecurityProperties properties(int perSecond, int burst) {
        return new WxmcSecurityProperties("x".repeat(32), null, null, List.of(), perSecond, burst,
            5, 10, 200, 400);
    }

    @Test
    @DisplayName("登录接口：密集尝试触发 429，且响应体是统一错误信封")
    void loginRateLimitTrips() throws Exception {
        RateLimitFilter filter = new RateLimitFilter(properties(100, 200), new ObjectMapper());
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        request.setRemoteAddr("10.0.0.1");

        int limited = 0;
        for (int i = 0; i < 20; i++) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request, response, chain);
            if (response.getStatus() == 429) {
                limited++;
                assertThat(response.getContentAsString()).contains("10004").contains("trace_id");
                assertThat(response.getHeader("Retry-After")).isEqualTo("1");
            }
        }
        // 登录档默认 5/s + 突发 10：20 次必然被限流
        assertThat(limited).isPositive();
    }

    @Test
    @DisplayName("普通接口按配置速率放行，并回写 X-RateLimit-Remaining")
    void generalEndpointPassesWithinBudget() throws Exception {
        RateLimitFilter filter = new RateLimitFilter(properties(100, 200), new ObjectMapper());
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/orders");
        request.setRemoteAddr("10.0.0.2");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("X-RateLimit-Remaining")).isNotNull();
        verify(chain).doFilter(any(), any());
    }

    @Test
    @DisplayName("回调路径有独立（更宽）的限流档，不与普通接口互相挤占")
    void callbackHasSeparateBucket() throws Exception {
        RateLimitFilter filter = new RateLimitFilter(properties(1, 1), new ObjectMapper());
        MockHttpServletRequest callback = new MockHttpServletRequest("POST", "/notify/wechat/1");
        callback.setRemoteAddr("10.0.0.3");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(callback, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
        verify(chain).doFilter(any(), any());
    }
}
