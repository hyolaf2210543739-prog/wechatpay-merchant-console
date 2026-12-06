package io.github.wxmc.adapter.persistence.config;

import io.github.wxmc.adapter.persistence.memory.InMemoryEventQueue;
import io.github.wxmc.adapter.persistence.memory.InMemoryIdempotencyStore;
import io.github.wxmc.adapter.persistence.memory.InMemoryLiveMetricsCache;
import io.github.wxmc.adapter.persistence.memory.InMemoryLockRegistry;
import io.github.wxmc.adapter.persistence.memory.InMemoryLoginAttemptStore;
import io.github.wxmc.application.port.EventQueue;
import io.github.wxmc.application.port.IdempotencyStore;
import io.github.wxmc.application.port.LiveMetricsCache;
import io.github.wxmc.application.port.LockRegistry;
import io.github.wxmc.application.port.LoginAttemptStore;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 纯进程内基础设施装配（{@code wxmc.redis.enabled=false} 时生效）。
 *
 * <p><b>什么时候该用它</b>：单机 Docker Compose 部署、或明确"不要任何 Redis 依赖"的
 * 私有化环境。此时幂等、锁、队列、看板累加器都在进程内实现：
 * 所有功能可用，但<b>不能多实例水平扩展</b>——两个实例之间的幂等与锁互不可见。
 * 这一取舍必须在部署文档里写清，而不是让运维在扩到 2 个实例后才发现重复退款。</p>
 *
 * <p>资金正确性并不依赖 Redis：重复建单靠唯一索引、状态冲突靠乐观锁与状态机、
 * 对账差异靠日终比对。Redis 只是让"避免重复劳动"更早生效。</p>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "wxmc.redis", name = "enabled", havingValue = "false")
public class InMemoryInfraConfiguration {

    @Bean
    public IdempotencyStore idempotencyStore(Clock clock) {
        return new InMemoryIdempotencyStore(clock);
    }

    @Bean
    public LockRegistry lockRegistry() {
        return new InMemoryLockRegistry();
    }

    @Bean
    public EventQueue eventQueue(Clock clock) {
        return new InMemoryEventQueue(clock);
    }

    @Bean
    public LiveMetricsCache liveMetricsCache() {
        return new InMemoryLiveMetricsCache();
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
    public LoginAttemptStore loginAttemptStore(Clock clock) {
        return new InMemoryLoginAttemptStore(clock);
    }
}
