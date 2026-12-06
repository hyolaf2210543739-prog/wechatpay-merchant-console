package io.github.wxmc.adapter.persistence.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.adapter.persistence.support.RepositoryTestSupport;
import io.github.wxmc.adapter.persistence.support.TestFixtures;
import io.github.wxmc.application.port.ReconcileRepository;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.reconcile.BillRow;
import io.github.wxmc.domain.reconcile.BillType;
import io.github.wxmc.domain.reconcile.DiffCode;
import io.github.wxmc.domain.reconcile.LocalOrderSnapshot;
import io.github.wxmc.domain.reconcile.LocalRefundSnapshot;
import io.github.wxmc.domain.reconcile.ReconcileDiff;
import io.github.wxmc.domain.refund.RefundOrder;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link JdbcReconcileRepository} 集成测试。
 *
 * <p>覆盖对账链路的四张表与两条本地快照流：批次维度唯一、原文件留痕、
 * staging 流式读取（跨批翻页不丢行）、差异明细的生命周期（OPEN → HANDLED + 留痕）。</p>
 */
class ReconcileRepositoryTest extends RepositoryTestSupport {

    private static final long MERCHANT_ID = 7001L;
    private static final LocalDate BILL_DATE = LocalDate.parse("2026-12-05");
    private static final String FILE_HASH = "a".repeat(64);

    private JdbcReconcileRepository repository() {
        return new JdbcReconcileRepository(db.dataSource(), TestFixtures.FIXED_CLOCK);
    }

    private ReconcileRepository.ReconcileBatch batch(BillType billType) {
        return new ReconcileRepository.ReconcileBatch(0L, MERCHANT_ID, billType, BILL_DATE, FILE_HASH,
            120L, 456_700L, ReconcileRepository.ReconcileBatch.STATUS_RUNNING, null, TestFixtures.NOW, null);
    }

    @Test
    @DisplayName("批次：创建返回主键、按维度可查、(商户+类型+日期) 唯一")
    void createAndFindBatch() {
        JdbcReconcileRepository repository = repository();

        long id = repository.createBatch(batch(BillType.TRADE));

        assertThat(id).isPositive();
        ReconcileRepository.ReconcileBatch stored = repository.findBatch(id).orElseThrow();
        assertThat(stored.merchantId()).isEqualTo(MERCHANT_ID);
        assertThat(stored.billType()).isEqualTo(BillType.TRADE);
        assertThat(stored.billDate()).isEqualTo(BILL_DATE);
        assertThat(stored.totalAmountCents()).isEqualTo(456_700L);
        assertThat(stored.status()).isEqualTo(ReconcileRepository.ReconcileBatch.STATUS_RUNNING);
        assertThat(repository.findBatchByDate(MERCHANT_ID, BillType.TRADE, BILL_DATE)).map(
            ReconcileRepository.ReconcileBatch::id).contains(id);
        assertThat(repository.findBatchByDate(MERCHANT_ID, BillType.REFUND, BILL_DATE)).isEmpty();
        assertThat(repository.findBatches(BILL_DATE)).hasSize(1);
        assertThat(repository.findLatestBatch()).map(ReconcileRepository.ReconcileBatch::id).contains(id);

        assertThatThrownBy(() -> repository.createBatch(batch(BillType.TRADE)))
            .isInstanceOf(DomainException.class)
            .hasMessageContaining("已有对账批次");
    }

    @Test
    @DisplayName("批次状态推进：成功时写入完成时间与失败原因清空")
    void updateBatchAdvancesStatus() {
        JdbcReconcileRepository repository = repository();
        long id = repository.createBatch(batch(BillType.TRADE));

        boolean updated = repository.updateBatch(new ReconcileRepository.ReconcileBatch(id, MERCHANT_ID,
            BillType.TRADE, BILL_DATE, FILE_HASH, 118L, 450_000L,
            ReconcileRepository.ReconcileBatch.STATUS_SUCCESS, null, TestFixtures.NOW,
            TestFixtures.NOW.plusSeconds(30)));

        assertThat(updated).isTrue();
        ReconcileRepository.ReconcileBatch stored = repository.findBatch(id).orElseThrow();
        assertThat(stored.status()).isEqualTo(ReconcileRepository.ReconcileBatch.STATUS_SUCCESS);
        assertThat(stored.totalCount()).isEqualTo(118L);
        assertThat(stored.finishedAt()).isEqualTo(TestFixtures.NOW.plusSeconds(30));
    }

    @Test
    @DisplayName("原文件留存：文件名、路径、SHA256 与大小都可回读")
    void savesBillFile() {
        JdbcReconcileRepository repository = repository();
        long id = repository.createBatch(batch(BillType.TRADE));

        repository.saveBillFile(id, new ReconcileRepository.BillFileRecord("2026-12-05.csv",
            "2026/12/05/2026-12-05.csv", FILE_HASH, 2048L, "text/csv"));

        ReconcileRepository.BillFileRecord stored = repository.findBillFile(id).orElseThrow();
        assertThat(stored.fileName()).isEqualTo("2026-12-05.csv");
        assertThat(stored.storagePath()).isEqualTo("2026/12/05/2026-12-05.csv");
        assertThat(stored.sha256()).isEqualTo(FILE_HASH);
        assertThat(stored.sizeBytes()).isEqualTo(2048L);
        assertThat(repository.findBillFile(999_999L)).isEmpty();
    }

    @Test
    @DisplayName("staging：批量写入后可按 id 升序流式读取，跨批翻页不丢行")
    void streamsStagingRowsAcrossBatches() {
        JdbcReconcileRepository repository = repository();
        long id = repository.createBatch(batch(BillType.TRADE));
        List<BillRow> rows = new ArrayList<>();
        for (int index = 1; index <= 620; index++) {
            rows.add(TestFixtures.billRow(index, String.format("OT2026%08d", index), 100L * index, 6L));
        }

        repository.saveStagingRows(id, rows);

        Iterator<BillRow> iterator = repository.streamStagingRows(id);
        int count = 0;
        String previousKey = "";
        while (iterator.hasNext()) {
            BillRow row = iterator.next();
            assertThat(row.billType()).isEqualTo(BillType.TRADE);
            assertThat(row.outTradeNo().compareTo(previousKey)).as("按 id 升序即按写入顺序").isPositive();
            previousKey = row.outTradeNo();
            count++;
        }
        assertThat(count).as("必须跨 keyset 分批取全 620 行").isEqualTo(620);
        assertThat(repository.streamStagingRows(999_999L)).isExhausted();
    }

    @Test
    @DisplayName("差异明细：写入、按码/状态筛选、处理留痕、汇总与待处理计数")
    void diffsLifecycle() {
        JdbcReconcileRepository repository = repository();
        long id = repository.createBatch(batch(BillType.TRADE));

        int written = repository.saveDiffs(id, List.of(
            new ReconcileDiff(DiffCode.D03, "OT20261206100001", null, "4200A", Money.ofCents(1000L),
                Money.ofCents(900L), "金额不一致", true),
            new ReconcileDiff(DiffCode.D01, "OT20261206100002", null, "4200B", Money.ZERO,
                Money.ofCents(500L), "渠道有本地无", false)));

        assertThat(written).isEqualTo(2);
        List<ReconcileRepository.ReconcileDiffRecord> all = repository.listDiffs(id, null, false);
        assertThat(all).hasSize(2);
        ReconcileRepository.ReconcileDiffRecord risky = all.stream()
            .filter(record -> record.diff().diffCode() == DiffCode.D03).findFirst().orElseThrow();
        assertThat(risky.status()).isEqualTo("OPEN");
        assertThat(risky.diff().amountGap().cents()).isEqualTo(-100L);
        assertThat(risky.diff().assetLossRisk()).isTrue();
        assertThat(repository.listDiffs(id, DiffCode.D01, true)).hasSize(1);
        assertThat(repository.summarize(id).total()).isEqualTo(2);
        assertThat(repository.summarize(id).assetLossRisk()).isEqualTo(1);
        assertThat(repository.countOpenDiffs()).isEqualTo(2);

        repository.handleDiff(new ReconcileRepository.DiffRecord(risky.id(), "MANUAL_FIX", "user-1",
            "已与渠道核对", "attachment/2026/12/05/diff.png", "HANDLED", TestFixtures.NOW.plusSeconds(60)));

        ReconcileRepository.ReconcileDiffRecord handled = repository.findDiff(risky.id()).orElseThrow();
        assertThat(handled.status()).isEqualTo("HANDLED");
        assertThat(handled.handledBy()).isEqualTo("user-1");
        assertThat(handled.handledNote()).isEqualTo("已与渠道核对");
        assertThat(handled.attachmentPath()).isEqualTo("attachment/2026/12/05/diff.png");
        assertThat(handled.handledAt()).isEqualTo(TestFixtures.NOW.plusSeconds(60));
        assertThat(repository.summarize(id).open()).as("处理后 OPEN 计数下降").isEqualTo(1);
        assertThat(repository.countOpenDiffs()).isEqualTo(1);
        assertThat(repository.findDiff(999_999L)).isEmpty();
    }

    @Test
    @DisplayName("本地快照流：按商户维度取已收款订单与成功退款，互不串商户")
    void streamsLocalSnapshotsPerMerchant() {
        JdbcReconcileRepository repository = repository();
        JdbcPaymentOrderRepository orders = new JdbcPaymentOrderRepository(db.dataSource(),
            TestFixtures.FIXED_CLOCK, cipher);
        JdbcRefundOrderRepository refunds = new JdbcRefundOrderRepository(db.dataSource(),
            TestFixtures.FIXED_CLOCK);

        PaymentOrder paid = TestFixtures.paidOrder("OT20261206100011", MERCHANT_ID, 5_000L);
        orders.insert(paid);
        orders.insert(TestFixtures.paidOrder("OT20261206100012", 9002L, 5_000L));
        orders.insert(TestFixtures.newOrder("OT20261206100013", MERCHANT_ID, 5_000L));

        RefundOrder refund = TestFixtures.refund("RF20261206000111", paid, 1_200L).build();
        refunds.insert(refund);
        refund.markSuccess("5000RF1", TestFixtures.NOW);
        refunds.update(refund);

        Iterator<LocalOrderSnapshot> orderSnapshots = repository.streamLocalOrders(MERCHANT_ID,
            TestFixtures.NOW.minus(Duration.ofHours(1)), TestFixtures.NOW.plus(Duration.ofHours(1)));
        List<LocalOrderSnapshot> ordersFound = new ArrayList<>();
        orderSnapshots.forEachRemaining(ordersFound::add);
        assertThat(ordersFound).extracting(LocalOrderSnapshot::outTradeNo).containsExactly("OT20261206100011");
        assertThat(ordersFound.get(0).paidAmount().cents()).isEqualTo(5_000L);
        assertThat(ordersFound.get(0).transactionId()).isEqualTo("4200OT20261206100011");

        Iterator<LocalRefundSnapshot> refundSnapshots = repository.streamLocalRefunds(MERCHANT_ID,
            TestFixtures.NOW.minus(Duration.ofHours(1)), TestFixtures.NOW.plus(Duration.ofHours(1)));
        List<LocalRefundSnapshot> refundsFound = new ArrayList<>();
        refundSnapshots.forEachRemaining(refundsFound::add);
        assertThat(refundsFound).extracting(LocalRefundSnapshot::outRefundNo).containsExactly("RF20261206000111");
        assertThat(refundsFound.get(0).amount().cents()).isEqualTo(1_200L);
        List<LocalOrderSnapshot> otherMerchantOrders = new ArrayList<>();
        repository.streamLocalOrders(9002L, TestFixtures.NOW.minus(Duration.ofHours(1)),
            TestFixtures.NOW.plus(Duration.ofHours(1))).forEachRemaining(otherMerchantOrders::add);
        assertThat(otherMerchantOrders).extracting(LocalOrderSnapshot::outTradeNo)
            .as("另一个商户只看到自己的订单，跨商户混流会制造假短款")
            .containsExactly("OT20261206100012");

        List<LocalRefundSnapshot> otherMerchantRefunds = new ArrayList<>();
        repository.streamLocalRefunds(9002L, TestFixtures.NOW.minus(Duration.ofHours(1)),
            TestFixtures.NOW.plus(Duration.ofHours(1))).forEachRemaining(otherMerchantRefunds::add);
        assertThat(otherMerchantRefunds).isEmpty();
    }
}
