package io.github.wxmc.adapter.web.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class TokenBucketRateLimiterTest {

    @Test
    @DisplayName("突发容量用尽即限流，不同 key 互不影响")
    void burstLimit() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1, 3);
        assertThat(limiter.tryAcquire("ip1")).isGreaterThanOrEqualTo(0);
        assertThat(limiter.tryAcquire("ip1")).isGreaterThanOrEqualTo(0);
        assertThat(limiter.tryAcquire("ip1")).isGreaterThanOrEqualTo(0);
        assertThat(limiter.tryAcquire("ip1")).isNegative();
        assertThat(limiter.tryAcquire("ip2")).isGreaterThanOrEqualTo(0);
    }

    @Test
    @DisplayName("按速率补充令牌（等待后可再次通过）")
    void refill() throws InterruptedException {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(100, 1);
        assertThat(limiter.tryAcquire("k")).isGreaterThanOrEqualTo(0);
        assertThat(limiter.tryAcquire("k")).isNegative();
        Thread.sleep(60);
        assertThat(limiter.tryAcquire("k")).isGreaterThanOrEqualTo(0);
    }
}
