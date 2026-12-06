package io.github.wxmc.adapter.persistence.memory;

import io.github.wxmc.application.port.LiveMetricsCache;
import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 进程内"今日"指标累加器（Redis 不可用时的兜底）。
 *
 * <p><b>为什么当天数据不落库</b>：看板的"今日"卡片每次刷新都要最新值，
 * 若每次回调都去 {@code UPDATE report_daily}，就是把高频写压到预聚合表上，
 * 反而制造新的热点行（企划书 12.4）。累加器只在内存/Redis 里加数，次日由定时任务
 * 结算成 {@code report_daily}（一次性顺序写入）。</p>
 *
 * <p><b>已知取舍</b>：多实例部署时各实例只累加自己处理的那部分，看板数字会偏小；
 * 生产必须用 Redis 版本（{@code HINCRBY} 天然跨实例累加）。这里作为单机/降级实现。</p>
 */
public final class InMemoryLiveMetricsCache implements LiveMetricsCache {

    private final Map<String, Counters> counters = new ConcurrentHashMap<>();

    @Override
    public void addPaid(long merchantId, Long storeId, LocalDate date, long amountCents, long feeCents) {
        Counters target = counters.computeIfAbsent(key(merchantId, storeId, date), ignored -> new Counters());
        target.paidAmount.addAndGet(amountCents);
        target.fee.addAndGet(feeCents);
        target.paidCount.incrementAndGet();
    }

    @Override
    public void addRefund(long merchantId, Long storeId, LocalDate date, long amountCents) {
        Counters target = counters.computeIfAbsent(key(merchantId, storeId, date), ignored -> new Counters());
        target.refundAmount.addAndGet(amountCents);
        target.refundCount.incrementAndGet();
    }

    @Override
    public Snapshot snapshot(long merchantId, Long storeId, LocalDate date) {
        Counters target = counters.get(key(merchantId, storeId, date));
        if (target == null) {
            return Snapshot.empty();
        }
        return new Snapshot(target.paidAmount.get(), target.fee.get(), target.refundAmount.get(),
            target.paidCount.get(), target.refundCount.get());
    }

    /** 清理某日之前的累加器（次日结算完成后调用，避免内存无限增长）。 */
    public void evictBefore(LocalDate date) {
        String cutoff = date.toString();
        counters.keySet().removeIf(key -> key.substring(key.lastIndexOf(':') + 1).compareTo(cutoff) < 0);
    }

    private static String key(long merchantId, Long storeId, LocalDate date) {
        return "wxmc:live:" + merchantId + ":" + (storeId == null ? "all" : storeId) + ":" + date;
    }

    /** 单个维度下的累加器。 */
    private static final class Counters {
        private final AtomicLong paidAmount = new AtomicLong();
        private final AtomicLong fee = new AtomicLong();
        private final AtomicLong refundAmount = new AtomicLong();
        private final AtomicLong paidCount = new AtomicLong();
        private final AtomicLong refundCount = new AtomicLong();
    }
}
