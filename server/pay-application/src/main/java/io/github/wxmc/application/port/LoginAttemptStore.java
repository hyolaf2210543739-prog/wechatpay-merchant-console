package io.github.wxmc.application.port;

import java.time.Duration;

/**
 * 登录失败计数与锁定（企划书 11.2：同账号 5 次失败锁 15 分钟；同 IP 20 次/小时）。
 */
public interface LoginAttemptStore {

    long recordFailure(String username, String ip, Duration ttl);

    long countByUsername(String username);

    long countByIp(String ip);

    void clear(String username, String ip);

    boolean isLocked(String username);

    void lock(String username, Duration duration);
}
