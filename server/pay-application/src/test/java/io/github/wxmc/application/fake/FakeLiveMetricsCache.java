package io.github.wxmc.application.fake;

import io.github.wxmc.application.port.LiveMetricsCache;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 当天指标累加器，按端口契约<b>同时</b>写商户维度键与全局键 {@code (0, null)}。
 *
 * <p>少了全局键，看板的"全公司"视角就只能实时 SUM 业务表 —— 那正是要避免的雪崩源头（企划书 12.4）。</p>
 */
public final class FakeLiveMetricsCache implements LiveMetricsCache {

    private static final long GLOBAL_MERCHANT = 0L;

    private final Map<String, long[]> slots = new LinkedHashMap<>();

    @Override
    public void addPaid(long merchantId, Long storeId, LocalDate date, long amountCents, long feeCents) {
        accumulate(key(merchantId, storeId, date), amountCents, feeCents, true);
        accumulate(key(GLOBAL_MERCHANT, null, date), amountCents, feeCents, true);
    }

    @Override
    public void addRefund(long merchantId, Long storeId, LocalDate date, long amountCents) {
        accumulate(key(merchantId, storeId, date), amountCents, 0L, false);
        accumulate(key(GLOBAL_MERCHANT, null, date), amountCents, 0L, false);
    }

    @Override
    public Snapshot snapshot(long merchantId, Long storeId, LocalDate date) {
        long[] slot = slots.get(key(merchantId, storeId, date));
        if (slot == null) {
            return Snapshot.empty();
        }
        return new Snapshot(slot[0], slot[1], slot[2], slot[3], slot[4]);
    }

    private void accumulate(String key, long amountCents, long feeCents, boolean paid) {
        long[] slot = slots.computeIfAbsent(key, ignored -> new long[5]);
        if (paid) {
            slot[0] += amountCents;
            slot[1] += feeCents;
            slot[3] += 1;
        } else {
            slot[2] += amountCents;
            slot[4] += 1;
        }
    }

    private static String key(long merchantId, Long storeId, LocalDate date) {
        return merchantId + ":" + storeId + ":" + date;
    }
}
