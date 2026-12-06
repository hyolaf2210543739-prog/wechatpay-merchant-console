package io.github.wxmc.adapter.persistence.config;

import io.github.wxmc.adapter.persistence.memory.InMemoryEventQueue;
import io.github.wxmc.adapter.persistence.memory.InMemoryIdempotencyStore;
import io.github.wxmc.adapter.persistence.memory.InMemoryLiveMetricsCache;
import io.github.wxmc.adapter.persistence.memory.InMemoryLockRegistry;
import io.github.wxmc.adapter.persistence.memory.InMemoryLoginAttemptStore;
import io.github.wxmc.adapter.persistence.redis.RedisAvailability;
import io.github.wxmc.adapter.persistence.redis.RedisEventQueue;
import io.github.wxmc.adapter.persistence.redis.RedisIdempotencyStore;
import io.github.wxmc.adapter.persistence.redis.RedisLiveMetricsCache;
import io.github.wxmc.adapter.persistence.redis.RedisLockRegistry;
import io.github.wxmc.adapter.persistence.redis.RedisLoginAttemptStore;
import io.github.wxmc.application.port.EventQueue;
import io.github.wxmc.application.port.IdempotencyStore;
import io.github.wxmc.application.port.LiveMetricsCache;
import io.github.wxmc.application.port.LockRegistry;
import io.github.wxmc.application.port.LoginAttemptStore;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Redis 版基础设施装配（{@code wxmc.redis.enabled=true} 或缺省时生效）。
 *
 * <p><b>关键设计：即使这里生效，Redis 挂了也不会让应用不可用</b>。
 * 每个实现内部持有一个进程内兜底实例，{@link RedisAvailability} 在构造期 ping 一次、
 * 运行期任何一次失败都会把状态切为"不可用"并自动走兜底（企划书 14.4 降级预案）。
 * 所以"开关打开"并不等于"强依赖 Redis"，而是"优先用 Redis，退化时保证功能可用"。</p>
 *
 * <p>只有当部署方明确要"纯内存、绝不尝试连 Redis"（容器里没有 Redis 也不希望
 * 启动日志刷 WARN、或单机小规模部署）时，才设置 {@code wxmc.redis.enabled=false}，
 * 此时由 {@link InMemoryInfraConfiguration} 提供实现。</p>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "wxmc.redis", name = "enabled", havingValue = "true", matchIfMissing = true)
public class RedisInfraConfiguration {

    /**
     * 可用性探测 Bean：整个应用只探测一次，避免每个组件各自 ping 造成启动抖动。
     *
     * <p>用 {@link ObjectProvider} 取 {@link StringRedisTemplate}：若部署方排除了
     * Redis 自动配置（没有客户端 Bean），这里退化为"不可用"而不是让启动崩掉。</p>
     */
    @Bean
    public RedisAvailability wxmcRedisAvailability(ObjectProvider<StringRedisTemplate> templates) {
        return RedisAvailability.probe(templates.getIfAvailable());
    }

    @Bean
    public IdempotencyStore idempotencyStore(RedisAvailability redis, Clock clock) {
        return new RedisIdempotencyStore(redis, new InMemoryIdempotencyStore(clock));
    }

    @Bean
    public LockRegistry lockRegistry(RedisAvailability redis) {
        return new RedisLockRegistry(redis, new InMemoryLockRegistry());
    }

    @Bean
    public EventQueue eventQueue(RedisAvailability redis, Clock clock) {
        return new RedisEventQueue(redis, new InMemoryEventQueue(clock));
    }

    @Bean
    public LiveMetricsCache liveMetricsCache(RedisAvailability redis) {
        return new RedisLiveMetricsCache(redis, new InMemoryLiveMetricsCache());
    }

    /**
     * 登录失败计数与锁定。
     *
     * <p>用 {@code @ConditionalOnMissingBean} 把定义权留给上层：认证相关的 Web 适配层如果
     * 自己实现了更贴合的安全策略（例如按 IP 段限流、告警联动），只要先注册同名类型的 Bean，
     * 这里就自动让位，避免"同类型两个 Bean 导致注入歧义"。</p>
     */
    @Bean
    @ConditionalOnMissingBean(LoginAttemptStore.class)
    public LoginAttemptStore loginAttemptStore(RedisAvailability redis, Clock clock) {
        return new RedisLoginAttemptStore(redis, new InMemoryLoginAttemptStore(clock));
    }
}
