package io.github.wxmc.adapter.persistence.memory;

import io.github.wxmc.application.port.LoginAttemptStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 进程内登录失败计数与锁定（Redis 不可用时的兜底）。
 *
 * <p><b>为什么计数窗口用"首次失败起算"而不是滑动窗口</b>：企划书 11.2 的口径是
 * "同账号 5 次失败锁 15 分钟；同 IP 20 次/小时"。用固定窗口（首次失败起算 TTL）
 * 实现足以表达这条规则，且不会因为滑动窗口的复杂度引入新的时间边界 bug。
 * 代价是窗口边界上可能出现略多于 5 次的失败尝试，对暴力破解防护没有实质影响。</p>
 *
 * <p><b>为什么锁定与失败计数分开存</b>：锁定是"状态"（必须可查询、可延长），
 * 计数是"统计"（会自然过期）。混在一起会出现"锁定期间失败计数又加 1、导致锁被续期"
 * 的逻辑混乱——那会让攻击者用错误密码不断延长受害者的锁定时间，形成拒绝服务。</p>
 */
public final class InMemoryLoginAttemptStore implements LoginAttemptStore {

    private final Map<String, Counter> usernameFailures = new ConcurrentHashMap<>();
    private final Map<String, Counter> ipFailures = new ConcurrentHashMap<>();
    private final Map<String, Instant> locks = new ConcurrentHashMap<>();
    private final Clock clock;

    public InMemoryLoginAttemptStore(Clock clock) {
        this.clock = clock;
    }

    @Override
    public long recordFailure(String username, String ip, Duration ttl) {
        increment(usernameFailures, username, ttl);
        increment(ipFailures, ip, ttl);
        return countByUsername(username);
    }

    @Override
    public long countByUsername(String username) {
        return read(usernameFailures, username);
    }

    @Override
    public long countByIp(String ip) {
        return read(ipFailures, ip);
    }

    @Override
    public void clear(String username, String ip) {
        usernameFailures.remove(key(username));
        ipFailures.remove(key(ip));
        locks.remove(key(username));
    }

    @Override
    public boolean isLocked(String username) {
        Instant lockedUntil = locks.get(key(username));
        return lockedUntil != null && lockedUntil.isAfter(clock.instant());
    }

    @Override
    public void lock(String username, Duration duration) {
        locks.put(key(username), clock.instant().plus(duration));
    }

    private void increment(Map<String, Counter> target, String rawKey, Duration ttl) {
        Instant now = clock.instant();
        target.compute(key(rawKey), (ignored, existing) -> {
            if (existing == null || !existing.expiresAt().isAfter(now)) {
                return new Counter(new AtomicLong(1), now.plus(ttl));
            }
            existing.count().incrementAndGet();
            return existing;
        });
    }

    private long read(Map<String, Counter> source, String rawKey) {
        Counter counter = source.get(key(rawKey));
        if (counter == null) {
            return 0L;
        }
        if (!counter.expiresAt().isAfter(clock.instant())) {
            source.remove(key(rawKey));
            return 0L;
        }
        return counter.count().get();
    }

    private static String key(String raw) {
        return raw == null ? "<null>" : raw;
    }

    /** 固定窗口计数器。 */
    private record Counter(AtomicLong count, Instant expiresAt) {
    }
}
