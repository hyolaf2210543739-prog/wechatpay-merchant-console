package io.github.wxmc.adapter.persistence.redis;

import io.github.wxmc.adapter.persistence.memory.InMemoryIdempotencyStore;
import io.github.wxmc.application.port.IdempotencyStore;
import java.time.Duration;
import java.util.Optional;

/**
 * Redis 实现的幂等存储（{@code SET NX PX}），Redis 不可用时自动降级为进程内实现。
 *
 * <p><b>为什么用 {@code SET key value NX PX ttl} 一条命令</b>：
 * "判断是否存在"和"写入占位"必须是原子的，否则两个并发请求会同时通过判断，
 * 幂等就退化成了"事后统计重复次数"。{@code SET NX PX} 在 Redis 单线程里天然原子，
 * 而且把过期时间一起写进去，不会出现"占了位永不过期"导致 key 永久阻塞。</p>
 *
 * <p>值里编码三个部分（请求指纹、状态码、响应体）：请求指纹用于识别"同 key 不同请求"
 * （必须拒绝而不是返回旧结果），状态码 0 表示"首次请求仍在执行中"。</p>
 */
public final class RedisIdempotencyStore implements IdempotencyStore {

    private static final String KEY_PREFIX = "wxmc:idem:";
    private static final String FIELD_SEPARATOR = "\n";
    private static final int DECODE_LIMIT = 3;

    private final RedisAvailability redis;
    private final InMemoryIdempotencyStore fallback;

    public RedisIdempotencyStore(RedisAvailability redis, InMemoryIdempotencyStore fallback) {
        this.redis = redis;
        this.fallback = fallback;
    }

    @Override
    public Optional<StoredResponse> tryReserve(String key, String requestFingerprint, Duration ttl) {
        if (!redis.available()) {
            return fallback.tryReserve(key, requestFingerprint, ttl);
        }
        StoredResponse pending = new StoredResponse(requestFingerprint, InMemoryIdempotencyStore.PENDING_STATUS, null);
        Boolean reserved;
        try {
            reserved = redis.template().opsForValue()
                .setIfAbsent(KEY_PREFIX + key, encode(pending), ttl);
        } catch (RuntimeException ex) {
            redis.degrade("幂等存储", ex);
            return fallback.tryReserve(key, requestFingerprint, ttl);
        }
        if (Boolean.TRUE.equals(reserved)) {
            return Optional.empty();
        }
        try {
            String existing = redis.template().opsForValue().get(KEY_PREFIX + key);
            return Optional.of(existing == null ? pending : decode(existing, requestFingerprint));
        } catch (RuntimeException ex) {
            redis.degrade("幂等存储", ex);
            return fallback.tryReserve(key, requestFingerprint, ttl);
        }
    }

    @Override
    public void saveResponse(String key, StoredResponse response, Duration ttl) {
        if (!redis.available()) {
            fallback.saveResponse(key, response, ttl);
            return;
        }
        try {
            redis.template().opsForValue().set(KEY_PREFIX + key, encode(response), ttl);
        } catch (RuntimeException ex) {
            redis.degrade("幂等存储", ex);
            fallback.saveResponse(key, response, ttl);
        }
    }

    @Override
    public void release(String key) {
        if (!redis.available()) {
            fallback.release(key);
            return;
        }
        try {
            redis.template().delete(KEY_PREFIX + key);
        } catch (RuntimeException ex) {
            redis.degrade("幂等存储", ex);
            fallback.release(key);
        }
    }

    private static String encode(StoredResponse response) {
        return response.fingerprint() + FIELD_SEPARATOR + response.status() + FIELD_SEPARATOR
            + (response.bodyJson() == null ? "" : response.bodyJson());
    }

    private static StoredResponse decode(String raw, String requestFingerprint) {
        String[] parts = raw.split(FIELD_SEPARATOR, DECODE_LIMIT);
        if (parts.length < 3) {
            // 值被外部改坏：保守地当成"正在执行"，让调用方按重复请求处理
            return new StoredResponse(requestFingerprint, InMemoryIdempotencyStore.PENDING_STATUS, null);
        }
        int status;
        try {
            status = Integer.parseInt(parts[1]);
        } catch (NumberFormatException ex) {
            status = InMemoryIdempotencyStore.PENDING_STATUS;
        }
        String body = parts[2].isEmpty() ? null : parts[2];
        return new StoredResponse(parts[0], status, body);
    }
}
