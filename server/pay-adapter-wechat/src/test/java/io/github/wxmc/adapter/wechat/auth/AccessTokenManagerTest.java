package io.github.wxmc.adapter.wechat.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.adapter.wechat.WechatPaySettings;
import io.github.wxmc.adapter.wechat.support.InMemoryLockRegistry;
import io.github.wxmc.adapter.wechat.support.MockWechatHttpClient;
import io.github.wxmc.adapter.wechat.support.MutableClock;
import io.github.wxmc.domain.channel.ChannelException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * access_token 中控测试（企划书 10.7 的"各实例各刷 → 互相踢掉"故障防线）。
 *
 * <p>最关键的一条是并发：20 个线程同时发现 token 过期时，只能有<b>一次</b>真实刷新。
 * 否则线上四实例部署就会出现"消息时好时坏、日志全是 token 失效"。</p>
 */
class AccessTokenManagerTest {

    private static final long MERCHANT_ID = 42L;
    private static final String APP_ID = "wx8888888888888888";
    private static final String APP_SECRET = "app-secret-not-real";

    private final MockWechatHttpClient http = new MockWechatHttpClient();
    private final MutableClock clock = MutableClock.at("2026-12-06T00:00:00Z");

    @Test
    @DisplayName("并发 20 线程只真正刷新一次（分布式锁 + 双检）")
    void concurrent_refresh_happens_once() throws Exception {
        http.enqueueJson("{\"access_token\":\"TOKEN-1\",\"expires_in\":7200}");
        AccessTokenManager manager = manager();
        int threads = 20;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        List<String> tokens = java.util.Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int index = 0; index < threads; index++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        tokens.add(manager.accessToken(MERCHANT_ID, APP_ID, APP_SECRET));
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(tokens).hasSize(threads).containsOnly("TOKEN-1");
        assertThat(http.callCount()).as("20 个线程只允许一次真实刷新").isEqualTo(1);
    }

    @Test
    @DisplayName("有效期 7200s：提前 5 分钟刷新，缓存期内不重复请求")
    void refreshes_five_minutes_before_expiry() {
        http.enqueueJson("{\"access_token\":\"TOKEN-1\",\"expires_in\":7200}")
            .enqueueJson("{\"access_token\":\"TOKEN-2\",\"expires_in\":7200}");
        AccessTokenManager manager = manager();

        assertThat(manager.accessToken(MERCHANT_ID, APP_ID, APP_SECRET)).isEqualTo("TOKEN-1");
        clock.advance(Duration.ofSeconds(6_800));
        assertThat(manager.accessToken(MERCHANT_ID, APP_ID, APP_SECRET))
            .as("未进入提前刷新窗口，应复用缓存")
            .isEqualTo("TOKEN-1");
        assertThat(http.callCount()).isEqualTo(1);

        clock.advance(Duration.ofSeconds(200));
        assertThat(manager.accessToken(MERCHANT_ID, APP_ID, APP_SECRET)).isEqualTo("TOKEN-2");
        assertThat(http.callCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("主动失效后重新刷新（收到 token 失效错误时调用）")
    void invalidate_forces_refresh() {
        http.enqueueJson("{\"access_token\":\"TOKEN-1\",\"expires_in\":7200}")
            .enqueueJson("{\"access_token\":\"TOKEN-2\",\"expires_in\":7200}");
        AccessTokenManager manager = manager();
        manager.accessToken(MERCHANT_ID, APP_ID, APP_SECRET);

        manager.invalidate(MERCHANT_ID, APP_ID);

        assertThat(manager.accessToken(MERCHANT_ID, APP_ID, APP_SECRET)).isEqualTo("TOKEN-2");
        assertThat(http.callCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("appid 错误（40013）不可重试：重试只会继续失败")
    void invalid_appid_is_not_retryable() {
        http.enqueueJson("{\"errcode\":40013,\"errmsg\":\"invalid appid\"}");
        AccessTokenManager manager = manager();

        assertThatThrownBy(() -> manager.accessToken(MERCHANT_ID, APP_ID, APP_SECRET))
            .isInstanceOfSatisfying(ChannelException.class, ex -> {
                assertThat(ex.retryable()).isFalse();
                assertThat(ex.channelCode()).isEqualTo("ACCESS_TOKEN_40013");
            });
    }

    @Test
    @DisplayName("系统繁忙（-1）可重试")
    void system_busy_is_retryable() {
        http.enqueueJson("{\"errcode\":-1,\"errmsg\":\"system error\"}");
        AccessTokenManager manager = manager();

        assertThatThrownBy(() -> manager.accessToken(MERCHANT_ID, APP_ID, APP_SECRET))
            .isInstanceOfSatisfying(ChannelException.class, ex -> assertThat(ex.retryable()).isTrue());
    }

    @Test
    @DisplayName("网络失败可重试")
    void transport_failure_is_retryable() {
        http.enqueueTransportFailure("NETWORK_TIMEOUT", true);
        AccessTokenManager manager = manager();

        assertThatThrownBy(() -> manager.accessToken(MERCHANT_ID, APP_ID, APP_SECRET))
            .isInstanceOfSatisfying(ChannelException.class, ex -> assertThat(ex.retryable()).isTrue());
    }

    @Test
    @DisplayName("响应缺少 access_token：可重试（不当成空 token 下发）")
    void response_without_token_is_rejected() {
        http.enqueueJson("{\"expires_in\":7200}");
        AccessTokenManager manager = manager();

        assertThatThrownBy(() -> manager.accessToken(MERCHANT_ID, APP_ID, APP_SECRET))
            .isInstanceOfSatisfying(ChannelException.class, ex -> {
                assertThat(ex.retryable()).isTrue();
                assertThat(ex.channelCode()).isEqualTo("ACCESS_TOKEN_MISSING");
            });
    }

    @Test
    @DisplayName("不同 appid 各自独立缓存（openid 是 per-appid 的）")
    void cache_is_keyed_by_app_id() {
        http.enqueueJson("{\"access_token\":\"TOKEN-A\",\"expires_in\":7200}")
            .enqueueJson("{\"access_token\":\"TOKEN-B\",\"expires_in\":7200}");
        AccessTokenManager manager = manager();

        assertThat(manager.accessToken(MERCHANT_ID, APP_ID, APP_SECRET)).isEqualTo("TOKEN-A");
        assertThat(manager.accessToken(MERCHANT_ID, "wx0000000000000000", APP_SECRET)).isEqualTo("TOKEN-B");
        assertThat(http.callCount()).isEqualTo(2);
        assertThat(manager.accessToken(MERCHANT_ID, APP_ID, APP_SECRET)).isEqualTo("TOKEN-A");
    }

    private AccessTokenManager manager() {
        return new AccessTokenManager(http, new InMemoryLockRegistry(), WechatPaySettings.defaults(), clock);
    }
}
