package io.github.wxmc.adapter.persistence.redis;

import io.github.wxmc.adapter.persistence.memory.InMemoryLockRegistry;
import io.github.wxmc.application.port.LockRegistry;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * Redis 实现的分布式锁（{@code SET NX PX} + Lua 比对释放）。
 *
 * <p><b>为什么释放必须用 Lua 比对 token</b>：如果直接 {@code DEL}，会出现这种事故——
 * 实例 A 拿到锁后发生 STW（GC）超过租约，锁自动过期；实例 B 拿到锁开始干活；
 * A 醒来后 {@code DEL} 掉的是 B 的锁，于是 C 又能拿到锁并与 B 并发执行。
 * "只有持有者能释放自己的锁"这一点只能靠"读出值比对后再删"的原子脚本保证。</p>
 *
 * <p><b>为什么不实现自动续租（watchdog）</b>：续租依赖后台线程与时钟，一旦线程池饥饿
 * 反而会制造"锁永远不过期"的假死。本系统的锁只用于避免重复劳动
 * （对账互斥、token 单点刷新），租约给足即可；正确性不依赖它。</p>
 *
 * <p>Redis 不可用时整体退化为进程内锁：单实例部署语义不变，多实例部署只是"少了一层
 * 跨实例去重"，业务正确性仍由唯一索引与状态机兜住（企划书 12.5）。</p>
 */
public final class RedisLockRegistry implements LockRegistry {

    private static final String KEY_PREFIX = "wxmc:lock:";
    private static final Duration RETRY_INTERVAL = Duration.ofMillis(50);

    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
        "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
        Long.class);

    private final RedisAvailability redis;
    private final InMemoryLockRegistry fallback;

    public RedisLockRegistry(RedisAvailability redis, InMemoryLockRegistry fallback) {
        this.redis = redis;
        this.fallback = fallback;
    }

    @Override
    public <T> T tryWithLock(String lockKey, Duration lease, Supplier<T> action) {
        if (!redis.available()) {
            return fallback.tryWithLock(lockKey, lease, action);
        }
        String token = UUID.randomUUID().toString();
        boolean acquired;
        try {
            acquired = Boolean.TRUE.equals(redis.template().opsForValue()
                .setIfAbsent(KEY_PREFIX + lockKey, token, lease));
        } catch (RuntimeException ex) {
            // 只把"加锁失败"降级；动作本身的异常必须原样抛给调用方，否则会被执行两次
            redis.degrade("分布式锁", ex);
            return fallback.tryWithLock(lockKey, lease, action);
        }
        if (!acquired) {
            return null;
        }
        try {
            return action.get();
        } finally {
            releaseQuietly(lockKey, token);
        }
    }

    @Override
    public <T> T withLock(String lockKey, Duration lease, Duration waitTimeout, Supplier<T> action) {
        long deadline = System.nanoTime() + waitTimeout.toNanos();
        while (true) {
            Boolean acquired;
            String token = UUID.randomUUID().toString();
            try {
                acquired = redis.template().opsForValue().setIfAbsent(KEY_PREFIX + lockKey, token, lease);
            } catch (RuntimeException ex) {
                redis.degrade("分布式锁", ex);
                return fallback.withLock(lockKey, lease, waitTimeout, action);
            }
            if (Boolean.TRUE.equals(acquired)) {
                try {
                    return action.get();
                } finally {
                    releaseQuietly(lockKey, token);
                }
            }
            if (System.nanoTime() >= deadline) {
                throw new DomainException(ErrorCodes.INTERNAL_ERROR,
                    "获取锁超时，可能有另一个任务正在执行: " + lockKey);
            }
            sleepQuietly();
        }
    }

    private void releaseQuietly(String lockKey, String token) {
        if (!redis.available()) {
            return;
        }
        try {
            redis.template().execute(RELEASE_SCRIPT, List.of(KEY_PREFIX + lockKey), token);
        } catch (RuntimeException ex) {
            // 释放失败只会让锁等到租约自然到期，不影响业务结果，记一笔即可
            redis.degrade("分布式锁", ex);
        }
    }

    private static void sleepQuietly() {
        try {
            Thread.sleep(RETRY_INTERVAL.toMillis());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "等待分布式锁时线程被中断");
        }
    }
}
