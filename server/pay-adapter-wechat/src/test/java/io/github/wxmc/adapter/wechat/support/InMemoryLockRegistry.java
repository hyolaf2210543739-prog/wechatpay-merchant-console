package io.github.wxmc.adapter.wechat.support;

import io.github.wxmc.application.port.LockRegistry;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 内存版 {@link LockRegistry}（测试专用）。
 *
 * <p>生产实现是 Redis 分布式锁，但"20 个线程只刷新一次 access_token"这条测试
 * 只依赖锁的互斥语义，不依赖 Redis；用内存实现可以让这条关键测试在
 * 无中间件的环境下跑起来，而且比启动 Redis 快几个数量级。</p>
 */
public final class InMemoryLockRegistry implements LockRegistry {

    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    @Override
    public <T> T tryWithLock(String lockKey, Duration lease, Supplier<T> action) {
        ReentrantLock lock = lockFor(lockKey);
        if (!lock.tryLock()) {
            return null;
        }
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public <T> T withLock(String lockKey, Duration lease, Duration waitTimeout, Supplier<T> action) {
        ReentrantLock lock = lockFor(lockKey);
        boolean acquired;
        try {
            acquired = lock.tryLock(waitTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("获取锁被中断: " + lockKey, ex);
        }
        if (!acquired) {
            throw new IllegalStateException("获取锁超时: " + lockKey);
        }
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    private ReentrantLock lockFor(String key) {
        return locks.computeIfAbsent(key, k -> new ReentrantLock());
    }
}
