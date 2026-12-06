package io.github.wxmc.adapter.persistence.memory;

import io.github.wxmc.application.port.LockRegistry;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 进程内锁（Redis 不可用时的兜底）。
 *
 * <p><b>为什么用 {@link ReentrantLock} 而不是 synchronized</b>：端口要求
 * "拿不到锁返回 null"（tryWithLock）与"最多等一段时间"（withLock）两种语义，
 * 而 synchronized 只能无限阻塞。ReentrantLock 的 {@code tryLock(timeout)} 正好对应。</p>
 *
 * <p><b>lease 参数在这里没有实际作用</b>：进程内锁不可能"持有者崩了但锁没释放"
 * （进程没了锁自然消失），所以租约到期自动释放是不需要的；保留参数只是为了与端口契约一致。
 * 真正的租约语义在 Redis 实现里靠 {@code SET NX PX} 提供。</p>
 *
 * <p>与端口文档一致：这类锁只用于"避免重复劳动"（对账互斥、token 刷新），
 * 不承担资金正确性——那由唯一索引与状态机保证。</p>
 */
public final class InMemoryLockRegistry implements LockRegistry {

    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    @Override
    public <T> T tryWithLock(String lockKey, Duration lease, Supplier<T> action) {
        ReentrantLock lock = locks.computeIfAbsent(lockKey, key -> new ReentrantLock());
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
        ReentrantLock lock = locks.computeIfAbsent(lockKey, key -> new ReentrantLock());
        boolean acquired;
        try {
            acquired = lock.tryLock(Math.max(waitTimeout.toMillis(), 0L), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "等待锁时线程被中断: " + lockKey);
        }
        if (!acquired) {
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "获取锁超时，可能有另一个任务正在执行: " + lockKey);
        }
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    /** 当前持有的锁数量（仅诊断用，避免测试误以为锁泄漏）。 */
    public int heldLockCount() {
        return (int) locks.values().stream().filter(ReentrantLock::isLocked).count();
    }
}
