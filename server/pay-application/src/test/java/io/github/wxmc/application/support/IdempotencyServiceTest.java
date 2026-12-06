package io.github.wxmc.application.support;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.application.TestErrors;
import io.github.wxmc.application.fake.EventQueueFake;
import io.github.wxmc.application.port.IdempotencyStore;
import io.github.wxmc.domain.common.ErrorCodes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 写接口幂等编排（企划书 8 / 11.7）。
 *
 * <p>三个语义必须分清：<b>同 key 同指纹</b> → 直接回放首次结果（用户重复点击不算错）；
 * <b>同 key 不同指纹</b> → 409 冲突（前端复用 key 发不同请求是 bug，必须暴露）；
 * <b>同 key 先前失败</b> → 释放占位，允许重试。</p>
 */
class IdempotencyServiceTest {

    private EventQueueFake.Idempotency store;
    private IdempotencyService service;

    @BeforeEach
    void setUp() {
        store = new EventQueueFake.Idempotency();
        service = new IdempotencyService(store);
    }

    @Test
    @DisplayName("首个请求占位成功：begin 返回空表示“可以继续执行”")
    void firstRequestReservesTheKey() {
        assertThat(service.begin("key-1", "POST /refunds#abc")).isEmpty();
        assertThat(store.contains("key-1")).as("占位必须落库，否则并发请求都能通过").isTrue();
    }

    @Test
    @DisplayName("同 key 同指纹：直接复用首次响应，不重复执行")
    void sameKeySameFingerprintReplaysTheFirstResponse() {
        service.begin("key-1", "POST /refunds#abc");
        service.complete("key-1", "POST /refunds#abc", 200, "{\"id\":1}");

        var replayed = service.begin("key-1", "POST /refunds#abc").orElseThrow();

        assertThat(replayed.status()).isEqualTo(200);
        assertThat(replayed.bodyJson()).isEqualTo("{\"id\":1}");
        assertThat(replayed.fingerprint()).isEqualTo("POST /refunds#abc");
    }

    @Test
    @DisplayName("同 key 不同指纹：冲突 10005（同一把钥匙开两把锁必须报错，不能静默返回旧结果）")
    void sameKeyDifferentFingerprintConflicts() {
        service.begin("key-1", "POST /refunds#abc");
        service.complete("key-1", "POST /refunds#abc", 200, "{\"id\":1}");

        TestErrors.assertCode(ErrorCodes.IDEMPOTENCY_CONFLICT,
            () -> service.begin("key-1", "POST /refunds#zzz"));
    }

    @Test
    @DisplayName("执行失败释放占位后，同 key 仍可重试（否则一次网络抖动就锁死用户 24 小时）")
    void abortedKeyCanBeRetried() {
        service.begin("key-1", "POST /refunds#abc");
        service.abort("key-1");

        assertThat(store.contains("key-1")).isFalse();
        assertThat(service.begin("key-1", "POST /refunds#abc")).isEmpty();
    }

    @Test
    @DisplayName("空 key：幂等编排直接放行，不写存储（客户端没传就不能凭空造一个）")
    void blankKeySkipsIdempotency() {
        assertThat(service.begin(null, "fp")).isEmpty();
        assertThat(service.begin("   ", "fp")).isEmpty();
        service.complete(null, "fp", 200, "{}");
        service.abort(null);
        assertThat(store.contains(" ")).isFalse();
    }

    @Test
    @DisplayName("保存响应使用调用方给的指纹与状态码，不做二次加工")
    void completeStoresCallerPayload() {
        service.complete("key-2", "fp-2", 201, "{\"ok\":true}");

        IdempotencyStore.StoredResponse stored = service.begin("key-2", "fp-2").orElseThrow();
        assertThat(stored.status()).isEqualTo(201);
        assertThat(stored.bodyJson()).isEqualTo("{\"ok\":true}");
    }
}
