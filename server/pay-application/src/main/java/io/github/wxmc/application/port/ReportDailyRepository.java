package io.github.wxmc.application.port;

import io.github.wxmc.domain.report.DailyAggregate;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 日报预聚合仓储端口（{@code report_daily}）。
 *
 * <p>看板只查这张表，禁止实时聚合业务表（企划书 12.4）。</p>
 */
public interface ReportDailyRepository {

    /** 幂等 upsert：同 (merchant, store, date) 覆盖写入。 */
    void upsert(DailyAggregate aggregate);

    Optional<DailyAggregate> find(long merchantId, Long storeId, LocalDate statDate);

    List<DailyAggregate> findRange(boolean allMerchants, List<Long> merchantIds, Long storeId,
                                   LocalDate from, LocalDate to);

    /** 删除某日数据（重跑前清理）。 */
    void deleteByDate(LocalDate statDate);
}
