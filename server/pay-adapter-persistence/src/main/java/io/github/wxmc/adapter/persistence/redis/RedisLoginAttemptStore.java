package io.github.wxmc.adapter.persistence.redis;

import io.github.wxmc.adapter.persistence.memory.InMemoryLoginAttemptStore;
import io.github.wxmc.application.port.LoginAttemptStore;
import java.time.Duration;
import java.util.List;

/**
 * Redis 实现的登录失败计数与锁定，Redis 不可用时降级为进程内实现。
 *
 * <p><b>为什么计数器必须在 Redis 而不在应用内存</b>：登录接口是多实例负载均衡的，
 * 攻击者只要让请求轮流打到不同实例，进程内计数就永远到不了 5 次。
 * 这类"分布式下的防护失效"最容易被漏测，因为单机测试永远是通的。</p>
 *
 * <p><b>为什么锁与计数分开存两个 key</b>：锁是状态（可查询、可延长），计数是统计（TTL 过期）。
 * 混在一个 key 里会出现"锁定期间失败计数被续期、锁被无限延长"的拒绝服务风险。</p>
 */
public final class RedisLoginAttemptStore implements LoginAttemptStore {

    private static final String USERNAME_PREFIX = "wxmc:login:user:";
    private static final String IP_PREFIX = "wxmc:login:ip:";
    private static final String LOCK_PREFIX = "wxmc:login:lock:";

    private final RedisAvailability redis;
    private final InMemoryLoginAttemptStore fallback;

    public RedisLoginAttemptStore(RedisAvailability redis, InMemoryLoginAttemptStore fallback) {
        this.redis = redis;
        this.fallback = fallback;
    }

    @Override
    public long recordFailure(String username, String ip, Duration ttl) {
        if (!redis.available()) {
            return fallback.recordFailure(username, ip, ttl);
        }
        try {
            long usernameCount = increment(USERNAME_PREFIX + username, ttl);
            increment(IP_PREFIX + ip, ttl);
            return usernameCount;
        } catch (RuntimeException ex) {
            redis.degrade("登录失败计数", ex);
            return fallback.recordFailure(username, ip, ttl);
        }
    }

    @Override
    public long countByUsername(String username) {
        if (!redis.available()) {
            return fallback.countByUsername(username);
        }
        return read(USERNAME_PREFIX + username);
    }

    @Override
    public long countByIp(String ip) {
        if (!redis.available()) {
            return fallback.countByIp(ip);
        }
        return read(IP_PREFIX + ip);
    }

    @Override
    public void clear(String username, String ip) {
        if (!redis.available()) {
            fallback.clear(username, ip);
            return;
        }
        try {
            redis.template().delete(List.of(USERNAME_PREFIX + username, IP_PREFIX + ip, LOCK_PREFIX + username));
        } catch (RuntimeException ex) {
            redis.degrade("登录失败计数", ex);
            fallback.clear(username, ip);
        }
    }

    @Override
    public boolean isLocked(String username) {
        if (!redis.available()) {
            return fallback.isLocked(username);
        }
        try {
            return Boolean.TRUE.equals(redis.template().hasKey(LOCK_PREFIX + username));
        } catch (RuntimeException ex) {
            redis.degrade("登录失败计数", ex);
            return fallback.isLocked(username);
        }
    }

    @Override
    public void lock(String username, Duration duration) {
        if (!redis.available()) {
            fallback.lock(username, duration);
            return;
        }
        try {
            redis.template().opsForValue().set(LOCK_PREFIX + username, "1", duration);
        } catch (RuntimeException ex) {
            redis.degrade("登录失败计数", ex);
            fallback.lock(username, duration);
        }
    }

    private long increment(String key, Duration ttl) {
        Long value = redis.template().opsForValue().increment(key);
        if (value != null && value == 1L) {
            // 只在第一次写入时设置 TTL：失败计数是固定窗口，不能每次失败都续期
            redis.template().expire(key, ttl);
        }
        return value == null ? 0L : value;
    }

    private long read(String key) {
        if (!redis.available()) {
            return 0L;
        }
        try {
            String raw = redis.template().opsForValue().get(key);
            return raw == null ? 0L : Long.parseLong(raw);
        } catch (RuntimeException ex) {
            redis.degrade("登录失败计数", ex);
            return 0L;
        }
    }
}
