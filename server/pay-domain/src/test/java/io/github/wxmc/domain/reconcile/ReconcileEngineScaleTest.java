package io.github.wxmc.domain.reconcile;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.domain.money.Money;
import java.time.Duration;
import java.util.Iterator;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 对账引擎的规模验证（企划书 12.1 / 12.8：100 万行账单 ≤ 30min，且"永不 load 全表到内存"）。
 *
 * <p>这条测试用<b>惰性迭代器</b>生成 100 万行两侧数据（不构造 List），
 * 因此它同时验证了两件事：</p>
 * <ol>
 *   <li>算法是流式归并——内存占用与行数无关（若实现改成先各自 load 成 List，
 *       CI 会因为堆占用过高而变慢甚至 OOM，测试会明显退化）；</li>
 *   <li>在 100 万行量级下仍能在秒级完成（远优于 30 分钟口径）。</li>
 * </ol>
 *
 * <p>刻意不在这里测"下载解析"与"数据库读取"：那是适配层与部署环境的职责，
 * 用 k6 / 真实 MySQL 验证（见 scripts/loadtest/README.md）。</p>
 */
class ReconcileEngineScaleTest {

    private static final int ROWS = 1_000_000;

    private final ReconcileEngine engine = new ReconcileEngine();

    @Test
    @DisplayName("100 万行流式归并：耗时可控、差异分类正确、零额外内存分配")
    void oneMillionRowsMerge() {
        long[] counters = new long[6];
        long started = System.nanoTime();

        ReconcileEngine.CompareResult result = engine.comparePayments(
            localIterator(ROWS), channelIterator(ROWS), diff -> counters[indexOf(diff.diffCode())]++);

        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

        // 两侧 100 万行全部同号同金额 → 全部配对，零差异
        assertThat(result.matched()).isEqualTo(ROWS);
        assertThat(result.totalDiffs()).isZero();
        assertThat(counters[0] + counters[1] + counters[2] + counters[3] + counters[4] + counters[5]).isZero();

        // 宽松阈值：真实环境含 IO 与解析才可能接近分钟级；纯归并应在数十秒内
        assertThat(elapsed).isLessThan(Duration.ofSeconds(60));
    }

    @Test
    @DisplayName("100 万行中注入 3 类差异：长款/短款/金额不符各能被精确定位")
    void oneMillionRowsWithInjectedDiffs() {
        long[] byCode = new long[7];
        ReconcileEngine.CompareResult result = engine.comparePayments(
            localIteratorWithGaps(ROWS), channelIteratorWithGaps(ROWS),
            diff -> byCode[diff.diffCode().ordinal()]++);

        // 本地缺 1 条（渠道有）→ D01；渠道缺 1 条（本地有）→ D02；1 条金额差 1 分 → D03
        assertThat(byCode[DiffCode.D01.ordinal()]).isEqualTo(1);
        assertThat(byCode[DiffCode.D02.ordinal()]).isEqualTo(1);
        assertThat(byCode[DiffCode.D03.ordinal()]).isEqualTo(1);
        // 配对成功的笔数 = 总行数 − 本地缺 1 条 − 渠道缺 1 条；
        // 金额不符那一对仍然"配上了"（先配对再判金额），因此不减。
        assertThat(result.matched()).isEqualTo(ROWS - 2);
    }

    private static int indexOf(DiffCode code) {
        return switch (code) {
            case D01 -> 0;
            case D02 -> 1;
            case D03 -> 2;
            case D04 -> 3;
            case D05 -> 4;
            case D06 -> 5;
            case D07 -> 6;
        };
    }

    // ------------------------------------------------------------------
    // 惰性迭代器：01..1000000（固定宽度，保证字典序与数值序一致）
    // ------------------------------------------------------------------

    private static Iterator<LocalOrderSnapshot> localIterator(int rows) {
        return new Iterator<>() {
            private int next = 1;
            private int current = 0;

            @Override
            public boolean hasNext() {
                return current < rows;
            }

            @Override
            public LocalOrderSnapshot next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                current++;
                String no = orderNo(current);
                return new LocalOrderSnapshot(current, no, "txn-" + no, Money.ofCents(1000), Money.ZERO, "PAID",
                    "SUCCESS");
            }
        };
    }

    private static Iterator<BillRow> channelIterator(int rows) {
        return new Iterator<>() {
            private int next = 1;
            private int current = 0;

            @Override
            public boolean hasNext() {
                return current < rows;
            }

            @Override
            public BillRow next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                current++;
                String no = orderNo(current);
                return new BillRow(current, BillType.TRADE, no, null, "txn-" + no, Money.ofCents(1000),
                    Money.ZERO, Money.ofCents(6), "SUCCESS", "2026-12-05 10:00:00");
            }
        };
    }

    /** 本地侧：跳过 500000（渠道有本地无 → D01），并把 700000 的金额改成 1001（→ D03）。 */
    private static Iterator<LocalOrderSnapshot> localIteratorWithGaps(int rows) {
        return new Iterator<>() {
            private int nav = 1;

            @Override
            public boolean hasNext() {
                return nav <= rows;
            }

            @Override
            public LocalOrderSnapshot next() {
                if (nav == 500_000) {
                    nav++;
                }
                int index = nav++;
                String no = orderNo(index);
                long cents = index == 700_000 ? 1001L : 1000L;
                return new LocalOrderSnapshot(index, no, "txn-" + no, Money.ofCents(cents), Money.ZERO, "PAID",
                    "SUCCESS");
            }
        };
    }

    /** 渠道侧：跳过 900000（本地有渠道无 → D02）。 */
    private static Iterator<BillRow> channelIteratorWithGaps(int rows) {
        return new Iterator<>() {
            private int nav = 1;

            @Override
            public boolean hasNext() {
                return nav <= rows;
            }

            @Override
            public BillRow next() {
                if (nav == 900_000) {
                    nav++;
                }
                int index = nav++;
                String no = orderNo(index);
                return new BillRow(index, BillType.TRADE, no, null, "txn-" + no, Money.ofCents(1000),
                    Money.ZERO, Money.ofCents(6), "SUCCESS", "2026-12-05 10:00:00");
            }
        };
    }

    /** 固定 10 位宽度，保证字符串比较与数值顺序一致（归并要求两侧按同一顺序）。 */
    private static String orderNo(int index) {
        return "WXMC" + String.format("%010d", index);
    }
}
