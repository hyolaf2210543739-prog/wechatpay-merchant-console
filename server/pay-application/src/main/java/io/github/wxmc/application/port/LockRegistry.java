package io.github.wxmc.application.port;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * 分布式锁端口（Redis 实现，单机部署时可退化为本地锁）。
 *
 * <p>用途：{@code access_token} 单点刷新、对账任务互斥、账单下载防重复。
 * 只用于"避免重复劳动"，不作为资金正确性的唯一保障——正确性靠唯一索引与状态机。</p>
 */
public interface LockRegistry {

    /**
     * 尝试加锁执行，拿不到锁时返回 {@code null}（调用方决定跳过还是等待）。
     */
    <T> T tryWithLock(String lockKey, Duration lease, Supplier<T> action);

    /** 阻塞式加锁执行。 */
    <T> T withLock(String lockKey, Duration lease, Duration waitTimeout, Supplier<T> action);
}
