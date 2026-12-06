package io.github.wxmc.application.fake;

import io.github.wxmc.application.port.LoginAttemptStore;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * 登录失败计数与锁定的内存实现（企划书 11.2：同账号 5 次 / 15 分钟，同 IP 20 次 / 小时）。
 *
 * <p>计数与锁定必须真实生效：如果 {@code isLocked} 恒为 false，
 * "5 次失败后锁定"的测试就只是在跑一遍空逻辑。</p>
 */
public final class FakeLoginAttemptStore implements LoginAttemptStore {

    private final Map<String, Long> failuresByUsername = new HashMap<>();
    private final Map<String, Long> failuresByIp = new HashMap<>();
    private final Map<String, Instant> lockedUntil = new HashMap<>();
    private final Map<String, Duration> lockDurations = new HashMap<>();
    private final MutableClock clock;

    public FakeLoginAttemptStore(MutableClock clock) {
        this.clock = clock;
    }

    @Override
    public long recordFailure(String username, String ip, Duration ttl) {
        long usernameFailures = failuresByUsername.merge(username, 1L, Long::sum);
        failuresByIp.merge(ip, 1L, Long::sum);
        return usernameFailures;
    }

    @Override
    public long countByUsername(String username) {
        return failuresByUsername.getOrDefault(username, 0L);
    }

    @Override
    public long countByIp(String ip) {
        return failuresByIp.getOrDefault(ip, 0L);
    }

    @Override
    public void clear(String username, String ip) {
        failuresByUsername.remove(username);
        failuresByIp.remove(ip);
        lockedUntil.remove(username);
    }

    @Override
    public boolean isLocked(String username) {
        Instant until = lockedUntil.get(username);
        return until != null && until.isAfter(clock.instant());
    }

    @Override
    public void lock(String username, Duration duration) {
        lockedUntil.put(username, clock.instant().plus(duration));
        lockDurations.put(username, duration);
    }

    public Duration lockDurationOf(String username) {
        return lockDurations.get(username);
    }

    /** 直接设定 IP 维度的失败次数，用于"同 IP 20 次/小时"边界测试。 */
    public void seedIpFailures(String ip, long count) {
        failuresByIp.put(ip, count);
    }
}
