package io.github.wxmc.application.fake;

import io.github.wxmc.application.port.ReportDailyRepository;
import io.github.wxmc.domain.report.DailyAggregate;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 内存 {@code report_daily}：按 (商户, 门店, 日期) 幂等覆盖写入。
 *
 * <p>看板只读这张表，所以"重跑聚合不能把数字翻倍"这条必须在这里成立。</p>
 */
public final class FakeReportDailyRepository implements ReportDailyRepository {

    private final Map<String, DailyAggregate> byKey = new LinkedHashMap<>();
    private final CallLog log;
    public int upsertCalls;

    public FakeReportDailyRepository() {
        this(new CallLog());
    }

    public FakeReportDailyRepository(CallLog log) {
        this.log = log;
    }

    @Override
    public void upsert(DailyAggregate aggregate) {
        upsertCalls++;
        byKey.put(key(aggregate.merchantId(), aggregate.storeId(), aggregate.statDate()), aggregate);
        log.record("report.upsert:" + aggregate.statDate());
    }

    @Override
    public Optional<DailyAggregate> find(long merchantId, Long storeId, LocalDate statDate) {
        return Optional.ofNullable(byKey.get(key(String.valueOf(merchantId), storeId, statDate.toString())));
    }

    @Override
    public List<DailyAggregate> findRange(boolean allMerchants, List<Long> merchantIds, Long storeId,
                                         LocalDate from, LocalDate to) {
        return byKey.values().stream()
            .filter(aggregate -> allMerchants || merchantIds.contains(Long.parseLong(aggregate.merchantId())))
            .filter(aggregate -> storeId == null || storeId.equals(aggregate.storeId()))
            .filter(aggregate -> {
                LocalDate date = LocalDate.parse(aggregate.statDate());
                return !date.isBefore(from) && !date.isAfter(to);
            })
            .toList();
    }

    @Override
    public void deleteByDate(LocalDate statDate) {
        byKey.values().removeIf(aggregate -> aggregate.statDate().equals(statDate.toString()));
        log.record("report.deleteByDate:" + statDate);
    }

    public int size() {
        return byKey.size();
    }

    public CallLog log() {
        return log;
    }

    private static String key(String merchantId, Long storeId, String statDate) {
        return merchantId + ":" + storeId + ":" + statDate;
    }
}
