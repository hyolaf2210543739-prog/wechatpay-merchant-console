package io.github.wxmc.adapter.web.ratelimit;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 进程内令牌桶限流（IP 级 + 接口级双保险中的第一层）。
 *
 * <p>多实例部署时进程内限流只能挡住单实例流量，真正的全局限流由网关层（Nginx
 * {@code limit_req}）承担；两层叠加才不会出现"压测时单实例被打满"（企划书 12.6）。</p>
 *
 * <p>实现要点：桶按 key 懒创建、定期清理，避免恶意 key 膨胀内存。</p>
 */
public class TokenBucketRateLimiter {

    private static final long CLEANUP_INTERVAL_NANOS = Duration.ofMinutes(5).toNanos();

    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final AtomicLong lastCleanup = new AtomicLong(System.nanoTime());
    private final double refillPerSecond;
    private final int burst;

    public TokenBucketRateLimiter(double refillPerSecond, int burst) {
        this.refillPerSecond = refillPerSecond;
        this.burst = burst;
    }

    /**
     * 尝试取一个令牌。
     *
     * @return 剩余令牌数；负数表示被限流
     */
    public int tryAcquire(String key) {
        long now = System.nanoTime();
        cleanupIfNeeded(now);
        Bucket bucket = buckets.computeIfAbsent(key, k -> new Bucket(burst, now));
        synchronized (bucket) {
            refill(bucket, now);
            if (bucket.tokens >= 1.0d) {
                bucket.tokens -= 1.0d;
                return (int) Math.floor(bucket.tokens);
            }
            return -1;
        }
    }

    private void refill(Bucket bucket, long now) {
        double elapsedSeconds = (now - bucket.lastRefillNanos) / 1_000_000_000.0d;
        if (elapsedSeconds > 0) {
            bucket.tokens = Math.min(burst, bucket.tokens + elapsedSeconds * refillPerSecond);
            bucket.lastRefillNanos = now;
        }
    }

    private void cleanupIfNeeded(long now) {
        long last = lastCleanup.get();
        if (now - last < CLEANUP_INTERVAL_NANOS || !lastCleanup.compareAndSet(last, now)) {
            return;
        }
        long threshold = now - Duration.ofMinutes(10).toNanos();
        buckets.entrySet().removeIf(entry -> entry.getValue().lastRefillNanos < threshold);
    }

    private static final class Bucket {
        private double tokens;
        private long lastRefillNanos;

        Bucket(double tokens, long lastRefillNanos) {
            this.tokens = tokens;
            this.lastRefillNanos = lastRefillNanos;
        }
    }
}
