package io.github.wxmc.adapter.persistence.memory;

import io.github.wxmc.application.port.IdempotencyStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 进程内幂等存储（Redis 不可用时的兜底，也用于单机/测试部署）。
 *
 * <p><b>为什么"占位"和"结果"要放在同一条记录里</b>：幂等语义有两个阶段——
 * 请求进来先占位（防并发重复执行），执行完再改写为结果（同 key 直接返回首次结果）。
 * 如果两者分两个容器存放，中间任何一次崩溃都会留下"占了位但没有结果"的永久阻塞；
 * 放在同一条带过期时间的记录里，最坏情况只是等 TTL 到点后允许重试。</p>
 *
 * <p><b>已知边界</b>：仅在单实例内有效。多实例部署必须用 Redis（或数据库唯一键），
 * 否则两个实例会各自认为自己是"第一次"。这正是企划书 11.7 把幂等放在 Redis 的原因。</p>
 */
public final class InMemoryIdempotencyStore implements IdempotencyStore {

    /** 占位但尚未完成时返回的伪状态码：调用方应据此返回 409/继续等待，而不是当成成功响应。 */
    public static final int PENDING_STATUS = 0;

    /** 触发过期清理的水位：避免长期运行后 Map 里堆满已过期键。 */
    private static final int PURGE_THRESHOLD = 10_000;

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final Clock clock;

    public InMemoryIdempotencyStore(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Optional<StoredResponse> tryReserve(String key, String requestFingerprint, Duration ttl) {
        purgeIfNeeded();
        Instant now = clock.instant();
        Entry fresh = new Entry(new StoredResponse(requestFingerprint, PENDING_STATUS, null), now.plus(ttl));
        Entry existing = entries.putIfAbsent(key, fresh);
        if (existing == null) {
            return Optional.empty();
        }
        if (!existing.expiresAt().isAfter(now)) {
            // 已过期：视为没占过位，覆盖后继续执行（与 Redis 的 SET NX PX 行为一致）
            entries.put(key, fresh);
            return Optional.empty();
        }
        return Optional.of(existing.response());
    }

    @Override
    public void saveResponse(String key, StoredResponse response, Duration ttl) {
        entries.put(key, new Entry(response, clock.instant().plus(ttl)));
    }

    @Override
    public void release(String key) {
        entries.remove(key);
    }

    private void purgeIfNeeded() {
        if (entries.size() < PURGE_THRESHOLD) {
            return;
        }
        Instant now = clock.instant();
        entries.entrySet().removeIf(entry -> !entry.getValue().expiresAt().isAfter(now));
    }

    /** 幂等记录（响应 + 过期时刻）。 */
    private record Entry(StoredResponse response, Instant expiresAt) {
    }
}
