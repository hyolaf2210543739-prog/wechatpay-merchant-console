package io.github.wxmc.adapter.persistence.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.wxmc.adapter.persistence.memory.InMemoryIdempotencyStore;
import io.github.wxmc.adapter.persistence.memory.InMemoryLockRegistry;
import io.github.wxmc.adapter.persistence.support.TestFixtures;
import io.github.wxmc.application.port.IdempotencyStore;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * Redis 适配器"在线路径"测试（用 Mockito 代替真实 Redis）。
 *
 * <p>为什么不引嵌入式 Redis：它需要一个真实 redis-server 二进制，在 CI 与开发机上
 * 都不稳定。而这里要验证的其实不是 Redis 的行为，而是<b>本工程的用法</b>——
 * SET NX 的返回值为 true/false 时分别怎么走、异常时是否降级、释放锁有没有比对 token。
 * 这些都能用受控的假客户端精确断言，并且可以稳定构造"Redis 抖动"这一分支。</p>
 *
 * <p>真实 Redis 上的语义（Stream 消费组、Lua 脚本）仍需在集成环境冒烟，已记入报告的风险清单。</p>
 */
class RedisAdaptersOnlinePathTest {

    private StringRedisTemplate template;
    private ValueOperations<String, String> valueOperations;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        template = mock(StringRedisTemplate.class);
        valueOperations = mock(ValueOperations.class);
        RedisConnectionFactory connectionFactory = mock(RedisConnectionFactory.class);
        RedisConnection connection = mock(RedisConnection.class);
        when(template.getConnectionFactory()).thenReturn(connectionFactory);
        when(connectionFactory.getConnection()).thenReturn(connection);
        when(template.opsForValue()).thenReturn(valueOperations);
    }

    private RedisAvailability available() {
        RedisAvailability availability = RedisAvailability.probe(template);
        assertThat(availability.available()).as("假客户端 ping 成功，应当判定可用").isTrue();
        return availability;
    }

    @Test
    @DisplayName("幂等（在线）：SET NX 成功即占位成功；已存在时返回首次结果")
    void idempotencyUsesSetNx() {
        RedisAvailability availability = available();
        RedisIdempotencyStore store = new RedisIdempotencyStore(availability,
            new InMemoryIdempotencyStore(TestFixtures.FIXED_CLOCK));
        Duration ttl = Duration.ofHours(24);
        when(valueOperations.setIfAbsent(eq("wxmc:idem:key-1"), anyString(), eq(ttl))).thenReturn(true);

        assertThat(store.tryReserve("key-1", "fp-1", ttl)).isEmpty();

        when(valueOperations.setIfAbsent(eq("wxmc:idem:key-2"), anyString(), eq(ttl))).thenReturn(false);
        when(valueOperations.get("wxmc:idem:key-2")).thenReturn("fp-1\n200\n{\"ok\":true}");
        IdempotencyStore.StoredResponse existing = store.tryReserve("key-2", "fp-1", ttl).orElseThrow();
        assertThat(existing.status()).isEqualTo(200);
        assertThat(existing.bodyJson()).isEqualTo("{\"ok\":true}");

        when(valueOperations.setIfAbsent(eq("wxmc:idem:key-3"), anyString(), eq(ttl))).thenReturn(false);
        when(valueOperations.get("wxmc:idem:key-3")).thenReturn(null);
        assertThat(store.tryReserve("key-3", "fp-3", ttl).orElseThrow().status())
            .as("值在占位与读取之间过期时，保守返回'处理中'").isEqualTo(InMemoryIdempotencyStore.PENDING_STATUS);
    }

    @Test
    @DisplayName("幂等（在线写结果/释放）：走 SET 与 DEL，且键带命名空间前缀")
    void idempotencySavesAndReleases() {
        RedisAvailability availability = available();
        RedisIdempotencyStore store = new RedisIdempotencyStore(availability,
            new InMemoryIdempotencyStore(TestFixtures.FIXED_CLOCK));
        Duration ttl = Duration.ofHours(24);

        store.saveResponse("key-4", new IdempotencyStore.StoredResponse("fp", 201, "{}"), ttl);
        store.release("key-4");

        verify(valueOperations).set(eq("wxmc:idem:key-4"), anyString(), eq(ttl));
        verify(template).delete("wxmc:idem:key-4");
    }

    @Test
    @DisplayName("幂等（Redis 抖动）：SET NX 抛异常时降级为进程内幂等，不向调用方抛错")
    void idempotencyDegradesOnRedisFailure() {
        RedisAvailability availability = available();
        RedisIdempotencyStore store = new RedisIdempotencyStore(availability,
            new InMemoryIdempotencyStore(TestFixtures.FIXED_CLOCK));
        Duration ttl = Duration.ofHours(24);
        when(valueOperations.setIfAbsent(anyString(), anyString(), any(Duration.class)))
            .thenThrow(new QueryTimeoutException("redis timeout"));

        assertThat(store.tryReserve("key-5", "fp", ttl)).as("降级后仍然占位成功").isEmpty();
        assertThat(availability.available()).isFalse();
        assertThat(store.tryReserve("key-5", "fp", ttl)).as("第二次走进程内实现，识别为重复").isPresent();
    }

    @Test
    @DisplayName("分布式锁（在线）：SET NX 成功则执行动作，释放时用 Lua 比对 token")
    void lockAcquiresAndReleasesWithToken() {
        RedisAvailability availability = available();
        RedisLockRegistry registry = new RedisLockRegistry(availability, new InMemoryLockRegistry());
        Duration lease = Duration.ofSeconds(30);
        when(valueOperations.setIfAbsent(eq("wxmc:lock:reconcile"), anyString(), eq(lease))).thenReturn(true);

        String result = registry.tryWithLock("reconcile", lease, () -> "done");

        assertThat(result).isEqualTo("done");
        verify(template).execute(any(RedisScript.class), eq(List.of("wxmc:lock:reconcile")), anyString());
    }

    @Test
    @DisplayName("分布式锁（在线）：已被占用时 tryWithLock 返回 null、不执行动作")
    void lockReturnsNullWhenHeldByAnotherInstance() {
        RedisAvailability availability = available();
        RedisLockRegistry registry = new RedisLockRegistry(availability, new InMemoryLockRegistry());
        Duration lease = Duration.ofSeconds(30);
        when(valueOperations.setIfAbsent(anyString(), anyString(), eq(lease))).thenReturn(false);

        assertThat(registry.tryWithLock("token", lease, () -> "should-not-run")).isNull();
    }

    @Test
    @DisplayName("分布式锁（动作抛错）：异常原样抛给调用方，且不会因为降级而重复执行")
    void lockPropagatesActionFailureWithoutDoubleExecution() {
        RedisAvailability availability = available();
        RedisLockRegistry registry = new RedisLockRegistry(availability, new InMemoryLockRegistry());
        Duration lease = Duration.ofSeconds(30);
        when(valueOperations.setIfAbsent(anyString(), anyString(), eq(lease))).thenReturn(true);
        int[] executions = {0};

        assertThat(org.assertj.core.api.Assertions.catchThrowable(() ->
            registry.tryWithLock("cert", lease, () -> {
                executions[0]++;
                throw new IllegalStateException("channel down");
            }))).isInstanceOf(IllegalStateException.class);
        assertThat(executions[0]).isEqualTo(1);
        assertThat(availability.available()).as("动作异常不应被当成 Redis 故障").isTrue();
    }

    @Test
    @DisplayName("分布式锁（Redis 抖动）：加锁阶段失败则降级为进程内锁并执行动作")
    void lockDegradesWhenRedisUnavailable() {
        RedisAvailability availability = available();
        RedisLockRegistry registry = new RedisLockRegistry(availability, new InMemoryLockRegistry());
        Duration lease = Duration.ofSeconds(30);
        when(valueOperations.setIfAbsent(anyString(), anyString(), eq(lease)))
            .thenThrow(new QueryTimeoutException("redis timeout"));

        assertThat(registry.tryWithLock("bill", lease, () -> "fallback")).isEqualTo("fallback");
        assertThat(availability.available()).isFalse();
    }
}
