package io.github.wxmc.adapter.persistence.redis;

import io.github.wxmc.adapter.persistence.memory.InMemoryLiveMetricsCache;
import io.github.wxmc.application.port.LiveMetricsCache;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.data.redis.core.HashOperations;

/**
 * Redis 实现的"今日"指标累加器（{@code HINCRBY}），Redis 不可用时降级为进程内累加。
 *
 * <p><b>为什么是 Hash 而不是五个独立 String</b>：看板的"今日"卡片要一次读齐
 * 交易额/手续费/退款额/笔数，五个 key 意味着五次往返且可能读到"跨秒不一致"的快照
 * （交易额是新的、笔数是旧的）。一个 Hash 一次 {@code HGETALL} 拿到同一时刻的整组数字，
 * 而 {@code HINCRBY} 仍然是原子的增量写。</p>
 *
 * <p><b>为什么带 TTL</b>：当天数据的恢复手段是"次日重算 + 当日可重建"，
 * 因此允许它过期消失（保留 3 天足够覆盖跨日结算与排查窗口），不必像业务表那样永久留存。</p>
 */
public final class RedisLiveMetricsCache implements LiveMetricsCache {

    private static final String KEY_PREFIX = "wxmc:live:";
    private static final String FIELD_PAID_AMOUNT = "paidAmount";
    private static final String FIELD_FEE = "fee";
    private static final String FIELD_REFUND_AMOUNT = "refundAmount";
    private static final String FIELD_PAID_COUNT = "paidCount";
    private static final String FIELD_REFUND_COUNT = "refundCount";
    private static final Duration TTL = Duration.ofDays(3);

    private final RedisAvailability redis;
    private final InMemoryLiveMetricsCache fallback;

    public RedisLiveMetricsCache(RedisAvailability redis, InMemoryLiveMetricsCache fallback) {
        this.redis = redis;
        this.fallback = fallback;
    }

    @Override
    public void addPaid(long merchantId, Long storeId, LocalDate date, long amountCents, long feeCents) {
        if (!redis.available()) {
            fallback.addPaid(merchantId, storeId, date, amountCents, feeCents);
            return;
        }
        String key = key(merchantId, storeId, date);
        try {
            HashOperations<String, Object, Object> hash = redis.template().opsForHash();
            hash.increment(key, FIELD_PAID_AMOUNT, amountCents);
            hash.increment(key, FIELD_FEE, feeCents);
            hash.increment(key, FIELD_PAID_COUNT, 1L);
            redis.template().expire(key, TTL);
        } catch (RuntimeException ex) {
            redis.degrade("实时指标", ex);
            fallback.addPaid(merchantId, storeId, date, amountCents, feeCents);
        }
    }

    @Override
    public void addRefund(long merchantId, Long storeId, LocalDate date, long amountCents) {
        if (!redis.available()) {
            fallback.addRefund(merchantId, storeId, date, amountCents);
            return;
        }
        String key = key(merchantId, storeId, date);
        try {
            HashOperations<String, Object, Object> hash = redis.template().opsForHash();
            hash.increment(key, FIELD_REFUND_AMOUNT, amountCents);
            hash.increment(key, FIELD_REFUND_COUNT, 1L);
            redis.template().expire(key, TTL);
        } catch (RuntimeException ex) {
            redis.degrade("实时指标", ex);
            fallback.addRefund(merchantId, storeId, date, amountCents);
        }
    }

    @Override
    public Snapshot snapshot(long merchantId, Long storeId, LocalDate date) {
        if (!redis.available()) {
            return fallback.snapshot(merchantId, storeId, date);
        }
        try {
            Map<Object, Object> values = redis.template().opsForHash().entries(key(merchantId, storeId, date));
            if (values == null || values.isEmpty()) {
                return Snapshot.empty();
            }
            return new Snapshot(read(values, FIELD_PAID_AMOUNT), read(values, FIELD_FEE),
                read(values, FIELD_REFUND_AMOUNT), read(values, FIELD_PAID_COUNT), read(values, FIELD_REFUND_COUNT));
        } catch (RuntimeException ex) {
            redis.degrade("实时指标", ex);
            return fallback.snapshot(merchantId, storeId, date);
        }
    }

    private static long read(Map<Object, Object> values, String field) {
        Object raw = values.get(field);
        if (raw == null) {
            return 0L;
        }
        try {
            return Long.parseLong(String.valueOf(raw));
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private static String key(long merchantId, Long storeId, LocalDate date) {
        return KEY_PREFIX + merchantId + ":" + (storeId == null ? "all" : storeId) + ":" + date;
    }
}
