package io.github.wxmc.adapter.persistence.redis;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.adapter.persistence.memory.InMemoryEventQueue;
import io.github.wxmc.adapter.persistence.memory.InMemoryIdempotencyStore;
import io.github.wxmc.adapter.persistence.memory.InMemoryLiveMetricsCache;
import io.github.wxmc.adapter.persistence.memory.InMemoryLockRegistry;
import io.github.wxmc.adapter.persistence.memory.InMemoryLoginAttemptStore;
import io.github.wxmc.adapter.persistence.support.TestFixtures;
import io.github.wxmc.application.port.EventQueue;
import io.github.wxmc.application.port.IdempotencyStore;
import io.github.wxmc.application.port.LiveMetricsCache;
import io.github.wxmc.application.port.LoginAttemptStore;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Redis 适配器在"没有 Redis"时的行为测试。
 *
 * <p><b>这是本模块最重要的一条可用性约束</b>：企划书 14.4 要求 Redis 全挂时系统仍能提供
 * 只读与下单降级能力。如果适配器在连接不可用时抛异常，那么抛出的位置会是幂等过滤器、
 * 分布式锁、队列发布——正好覆盖所有写路径，等于"缓存故障升级为全站 500"。</p>
 *
 * <p>这里用两个真实的"不可用"形态验证：完全没配置连接工厂（{@code null}）与
 * 配置了模板但没有工厂（{@code new StringRedisTemplate()}）。两者都必须在构造期
 * 判定为不可用并自动走进程内实现，而不是抛异常。</p>
 */
class RedisDegradationTest {

    private static final LocalDate TODAY = LocalDate.parse("2026-12-06");

    @Test
    @DisplayName("可用性探测：没有客户端/没有连接工厂时判定不可用且不抛异常")
    void probeHandlesMissingClient() {
        assertThat(RedisAvailability.probe(null).available()).isFalse();
        assertThat(RedisAvailability.probe(new StringRedisTemplate()).available()).isFalse();
    }

    @Test
    @DisplayName("幂等：Redis 不可用时降级为进程内幂等，语义不变")
    void idempotencyFallsBack() {
        RedisAvailability availability = RedisAvailability.probe(null);
        RedisIdempotencyStore store = new RedisIdempotencyStore(availability,
            new InMemoryIdempotencyStore(TestFixtures.FIXED_CLOCK));
        Duration ttl = Duration.ofHours(24);

        assertThat(store.tryReserve("key", "fp", ttl)).isEmpty();
        assertThat(store.tryReserve("key", "fp", ttl)).isPresent();
        store.saveResponse("key", new IdempotencyStore.StoredResponse("fp", 200, "{}"), ttl);
        assertThat(store.tryReserve("key", "fp", ttl).orElseThrow().status()).isEqualTo(200);
        store.release("key");
        assertThat(store.tryReserve("key", "fp", ttl)).isEmpty();
    }

    @Test
    @DisplayName("分布式锁：Redis 不可用时降级为进程内锁，动作照常执行")
    void lockFallsBack() {
        RedisAvailability availability = RedisAvailability.probe(new StringRedisTemplate());
        RedisLockRegistry registry = new RedisLockRegistry(availability, new InMemoryLockRegistry());

        assertThat(registry.tryWithLock("reconcile", Duration.ofSeconds(5), () -> "ok")).isEqualTo("ok");
        assertThat(registry.withLock("reconcile", Duration.ofSeconds(5), Duration.ofSeconds(1), () -> "ok2"))
            .isEqualTo("ok2");
    }

    @Test
    @DisplayName("事件队列：Redis 不可用时降级为进程内队列，发布/拉取/ack 全通")
    void eventQueueFallsBack() {
        RedisAvailability availability = RedisAvailability.probe(null);
        RedisEventQueue queue = new RedisEventQueue(availability,
            new InMemoryEventQueue(TestFixtures.FIXED_CLOCK));

        queue.publish("notify", "payload");
        List<EventQueue.EventMessage> messages = queue.poll("notify", "group", 10, Duration.ofSeconds(30));
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0).payload()).isEqualTo("payload");
        queue.ack("notify", "group", messages.get(0).id());
        assertThat(queue.consumerName()).isNotBlank();
    }

    @Test
    @DisplayName("实时指标：Redis 不可用时降级为进程内累加")
    void liveMetricsFallsBack() {
        RedisAvailability availability = RedisAvailability.probe(null);
        RedisLiveMetricsCache cache = new RedisLiveMetricsCache(availability, new InMemoryLiveMetricsCache());

        cache.addPaid(1001L, null, TODAY, 5_000L, 30L);
        cache.addRefund(1001L, null, TODAY, 1_000L);

        LiveMetricsCache.Snapshot snapshot = cache.snapshot(1001L, null, TODAY);
        assertThat(snapshot.paidAmountCents()).isEqualTo(5_000L);
        assertThat(snapshot.refundAmountCents()).isEqualTo(1_000L);
        assertThat(cache.snapshot(1001L, 9L, TODAY)).isEqualTo(LiveMetricsCache.Snapshot.empty());
    }

    @Test
    @DisplayName("登录计数：Redis 不可用时降级为进程内计数与锁定")
    void loginAttemptsFallBack() {
        RedisAvailability availability = RedisAvailability.probe(null);
        RedisLoginAttemptStore store = new RedisLoginAttemptStore(availability,
            new InMemoryLoginAttemptStore(TestFixtures.FIXED_CLOCK));

        assertThat(store.recordFailure("alice", "10.0.0.1", Duration.ofMinutes(15))).isEqualTo(1);
        assertThat(store.countByUsername("alice")).isEqualTo(1);
        assertThat(store.countByIp("10.0.0.1")).isEqualTo(1);
        store.lock("alice", Duration.ofMinutes(15));
        assertThat(store.isLocked("alice")).isTrue();
        store.clear("alice", "10.0.0.1");
        assertThat(store.isLocked("alice")).isFalse();
        assertThat(availability.available()).isFalse();
    }

    @Test
    @DisplayName("降级是单向的：一旦判定不可用，不再反复尝试连接")
    void degradationIsSticky() {
        RedisAvailability availability = RedisAvailability.probe(null);
        availability.degrade("测试组件", new IllegalStateException("boom"));

        assertThat(availability.available()).isFalse();
        assertThat(availability.template()).isNull();
    }
}
