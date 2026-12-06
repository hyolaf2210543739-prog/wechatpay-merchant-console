package io.github.wxmc.adapter.persistence.repository;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.adapter.persistence.support.RepositoryTestSupport;
import io.github.wxmc.adapter.persistence.support.TestFixtures;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.report.DailyAggregate;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link JdbcReportDailyRepository} 集成测试。
 *
 * <p><b>重点在 upsert 幂等</b>：{@code report_daily} 的唯一索引包含可空的 {@code store_id}，
 * 而 MySQL 的唯一索引把多个 NULL 视为互不相同，因此"商户维度汇总行"其实**不受**唯一索引约束。
 * 这条测试就是用来证明实现没有依赖那个不成立的假设（重跑不会插入第二行）。</p>
 */
class ReportDailyRepositoryTest extends RepositoryTestSupport {

    private static final LocalDate STAT_DATE = LocalDate.parse("2026-12-05");

    private JdbcReportDailyRepository repository() {
        return new JdbcReportDailyRepository(db.dataSource(), TestFixtures.FIXED_CLOCK);
    }

    @Test
    @DisplayName("首次写入：净额字段按 ReportMetrics 口径物化")
    void upsertInsertsWithComputedNetAmounts() {
        JdbcReportDailyRepository repository = repository();

        repository.upsert(TestFixtures.daily("8001", null, "2026-12-05", 100_000L, 20_000L, 600L, 12L, 2L));

        DailyAggregate stored = repository.find(8001L, null, STAT_DATE).orElseThrow();
        assertThat(stored.merchantId()).isEqualTo("8001");
        assertThat(stored.transactionAmount().cents()).isEqualTo(100_000L);
        assertThat(stored.refundAmount().cents()).isEqualTo(20_000L);
        assertThat(stored.feeAmount().cents()).isEqualTo(600L);
        assertThat(stored.orderCount()).isEqualTo(12L);
        assertThat(stored.refundCount()).isEqualTo(2L);
        assertThat(db.jdbc().queryForObject("SELECT net_received_amount FROM report_daily", Long.class))
            .as("实收 = 交易 − 退款").isEqualTo(80_000L);
        assertThat(db.jdbc().queryForObject("SELECT net_settlement_amount FROM report_daily", Long.class))
            .as("净入账 = 实收 − 手续费").isEqualTo(79_400L);
    }

    @Test
    @DisplayName("重跑幂等：同维度再次 upsert 只覆盖、不新增（商户维度 store_id 为 NULL）")
    void upsertIsIdempotentForNullableStoreDimension() {
        JdbcReportDailyRepository repository = repository();

        repository.upsert(TestFixtures.daily("8001", null, "2026-12-05", 100_000L, 20_000L, 600L, 12L, 2L));
        repository.upsert(TestFixtures.daily("8001", null, "2026-12-05", 150_000L, 30_000L, 900L, 18L, 3L));
        repository.upsert(TestFixtures.daily("8001", null, "2026-12-05", 150_000L, 30_000L, 900L, 18L, 3L));

        assertThat(db.jdbc().queryForObject("SELECT COUNT(*) FROM report_daily", Long.class))
            .as("同一维度只允许一行").isEqualTo(1L);
        DailyAggregate stored = repository.find(8001L, null, STAT_DATE).orElseThrow();
        assertThat(stored.transactionAmount().cents()).isEqualTo(150_000L);
        assertThat(stored.orderCount()).isEqualTo(18L);
    }

    @Test
    @DisplayName("门店维度与商户维度是两行，互不覆盖")
    void storeLevelAndMerchantLevelRowsCoexist() {
        JdbcReportDailyRepository repository = repository();

        repository.upsert(TestFixtures.daily("8002", null, "2026-12-05", 100_000L, 0L, 600L, 10L, 0L));
        repository.upsert(TestFixtures.daily("8002", 31L, "2026-12-05", 60_000L, 0L, 360L, 6L, 0L));
        repository.upsert(TestFixtures.daily("8002", 31L, "2026-12-05", 70_000L, 0L, 420L, 7L, 0L));

        assertThat(db.jdbc().queryForObject("SELECT COUNT(*) FROM report_daily", Long.class)).isEqualTo(2L);
        assertThat(repository.find(8002L, null, STAT_DATE).orElseThrow().transactionAmount().cents())
            .isEqualTo(100_000L);
        assertThat(repository.find(8002L, 31L, STAT_DATE).orElseThrow().transactionAmount().cents())
            .isEqualTo(70_000L);
        assertThat(repository.find(8002L, 99L, STAT_DATE)).isEmpty();
    }

    @Test
    @DisplayName("区间查询：数据范围过滤 + 按日期升序返回")
    void findRangeRespectsScopeAndOrdering() {
        JdbcReportDailyRepository repository = repository();
        repository.upsert(TestFixtures.daily("8003", null, "2026-12-04", 10_000L, 0L, 60L, 1L, 0L));
        repository.upsert(TestFixtures.daily("8003", null, "2026-12-05", 20_000L, 0L, 120L, 2L, 0L));
        repository.upsert(TestFixtures.daily("8004", null, "2026-12-05", 30_000L, 0L, 180L, 3L, 0L));

        List<DailyAggregate> range = repository.findRange(false, List.of(8003L), null,
            STAT_DATE.minusDays(1), STAT_DATE);
        assertThat(range).extracting(DailyAggregate::statDate)
            .containsExactly("2026-12-04", "2026-12-05");
        assertThat(range.get(0).transactionAmount()).isEqualTo(Money.ofCents(10_000L));
        assertThat(repository.findRange(false, List.of(), null, STAT_DATE.minusDays(1), STAT_DATE))
            .as("空数据范围返回空").isEmpty();
        assertThat(repository.findRange(true, List.of(), null, STAT_DATE, STAT_DATE))
            .extracting(DailyAggregate::merchantId).containsExactlyInAnyOrder("8003", "8004");
    }

    @Test
    @DisplayName("按日清理：重跑前删除该日全部维度")
    void deleteByDateRemovesAllDimensions() {
        JdbcReportDailyRepository repository = repository();
        repository.upsert(TestFixtures.daily("8005", null, "2026-12-05", 10_000L, 0L, 60L, 1L, 0L));
        repository.upsert(TestFixtures.daily("8005", 11L, "2026-12-05", 10_000L, 0L, 60L, 1L, 0L));
        repository.upsert(TestFixtures.daily("8005", null, "2026-12-06", 10_000L, 0L, 60L, 1L, 0L));

        repository.deleteByDate(STAT_DATE);

        assertThat(db.jdbc().queryForObject("SELECT COUNT(*) FROM report_daily", Long.class)).isEqualTo(1L);
        assertThat(repository.find(8005L, null, STAT_DATE.minusDays(-1))).isPresent();
    }
}
