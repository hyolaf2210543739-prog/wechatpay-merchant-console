package io.github.wxmc.domain.reconcile;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.domain.money.Money;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ReconcileEngineTest {

    private final ReconcileEngine engine = new ReconcileEngine();
    private final List<ReconcileDiff> diffs = new ArrayList<>();
    private final ReconcileEngine.DiffSink sink = diffs::add;

    private static LocalOrderSnapshot local(String no, long ccents, String status) {
        return new LocalOrderSnapshot(1L, no, "txn-" + no, Money.ofCents(ccents), Money.ZERO, status, status);
    }

    private static BillRow bill(int line, String no, long cents, String state) {
        return new BillRow(line, BillType.TRADE, no, null, "txn-" + no,
            Money.ofCents(cents), Money.ZERO, Money.ZERO, state, "2026-12-05 10:00:00");
    }

    @Test
    @DisplayName("完全一致：零差异")
    void cleanReconcile() {
        Iterator<LocalOrderSnapshot> locals = List.of(local("A001", 100, "PAID"), local("A002", 200, "PAID")).iterator();
        Iterator<BillRow> bills = List.of(bill(1, "A001", 100, "SUCCESS"), bill(2, "A002", 200, "SUCCESS")).iterator();
        ReconcileEngine.CompareResult result = engine.comparePayments(locals, bills, sink);
        assertThat(result.clean()).isTrue();
        assertThat(result.matched()).isEqualTo(2);
        assertThat(diffs).isEmpty();
    }

    @Test
    @DisplayName("长款 D01：渠道有、本地无")
    void channelOnlyIsLongModel() {
        Iterator<LocalOrderSnapshot> locals = List.<LocalOrderSnapshot>of().iterator();
        Iterator<BillRow> bills = List.of(bill(1, "A001", 100, "SUCCESS")).iterator();
        ReconcileEngine.CompareResult result = engine.comparePayments(locals, bills, sink);
        assertThat(result.channelOnly()).isEqualTo(1);
        assertThat(diffs).singleElement().satisfies(d -> {
            assertThat(d.diffCode()).isEqualTo(DiffCode.D01);
            assertThat(d.assetLossRisk()).isFalse();
            assertThat(d.detail()).contains("第 1 行");
        });
    }

    @Test
    @DisplayName("短款 D02：本地有、渠道无（可能资损）")
    void localOnlyIsShortModel() {
        Iterator<LocalOrderSnapshot> locals = List.of(local("A001", 100, "PAID")).iterator();
        Iterator<BillRow> bills = List.<BillRow>of().iterator();
        ReconcileEngine.CompareResult result = engine.comparePayments(locals, bills, sink);
        assertThat(result.localOnly()).isEqualTo(1);
        assertThat(diffs).singleElement().satisfies(d -> {
            assertThat(d.diffCode()).isEqualTo(DiffCode.D02);
            assertThat(d.assetLossRisk()).isTrue();
        });
    }

    @Test
    @DisplayName("金额不符 D03：冻结该单，禁自动修正")
    void amountMismatch() {
        Iterator<LocalOrderSnapshot> locals = List.of(local("A001", 100, "PAID")).iterator();
        Iterator<BillRow> bills = List.of(bill(1, "A001", 99, "SUCCESS")).iterator();
        ReconcileEngine.CompareResult result = engine.comparePayments(locals, bills, sink);
        assertThat(result.amountMismatch()).isEqualTo(1);
        assertThat(diffs).singleElement().satisfies(d -> {
            assertThat(d.diffCode()).isEqualTo(DiffCode.D03);
            assertThat(d.diffCode().autoFixable()).isFalse();
            assertThat(d.amountGap().cents()).isEqualTo(-1L);
        });
    }

    @Test
    @DisplayName("状态不符 D04：本地 PAYING 但渠道 SUCCESS")
    void statusMismatch() {
        Iterator<LocalOrderSnapshot> locals = List.of(local("A001", 100, "PAYING")).iterator();
        Iterator<BillRow> bills = List.of(bill(1, "A001", 100, "SUCCESS")).iterator();
        ReconcileEngine.CompareResult result = engine.comparePayments(locals, bills, sink);
        assertThat(result.statusMismatch()).isEqualTo(1);
        assertThat(diffs).singleElement().satisfies(d -> {
            assertThat(d.diffCode()).isEqualTo(DiffCode.D04);
            assertThat(d.detail()).contains("PAYING").contains("SUCCESS");
        });
    }

    @Test
    @DisplayName("重复记录 D07：渠道同单号多条，保留最早")
    void duplicatesOnChannelSide() {
        Iterator<LocalOrderSnapshot> locals = List.of(local("A001", 100, "PAID")).iterator();
        Iterator<BillRow> bills = List.of(bill(1, "A001", 100, "SUCCESS"), bill(2, "A001", 100, "SUCCESS")).iterator();
        ReconcileEngine.CompareResult result = engine.comparePayments(locals, bills, sink);
        assertThat(result.duplicates()).isEqualTo(1);
        assertThat(diffs).singleElement().satisfies(d -> assertThat(d.diffCode()).isEqualTo(DiffCode.D07));
    }

    @Test
    @DisplayName("本地同单号重复（历史脏数据）也识别为 D07")
    void duplicatesOnLocalSide() {
        Iterator<LocalOrderSnapshot> locals = List.of(local("A001", 100, "PAID"), local("A001", 100, "PAID")).iterator();
        Iterator<BillRow> bills = List.of(bill(1, "A001", 100, "SUCCESS")).iterator();
        ReconcileEngine.CompareResult result = engine.comparePayments(locals, bills, sink);
        assertThat(result.duplicates()).isEqualTo(1);
        assertThat(result.matched()).isEqualTo(1);
    }

    @Test
    @DisplayName("乱序与交叉：双向归并正确处理多组差异")
    void mixedBatch() {
        Iterator<LocalOrderSnapshot> locals = List.of(
            local("A001", 100, "PAID"),
            local("A003", 300, "PAID"),
            local("A005", 500, "PAID")).iterator();
        Iterator<BillRow> bills = List.of(
            bill(1, "A002", 200, "SUCCESS"),
            bill(2, "A003", 300, "SUCCESS"),
            bill(3, "A005", 499, "SUCCESS")).iterator();
        ReconcileEngine.CompareResult result = engine.comparePayments(locals, bills, sink);
        assertThat(result.channelOnly()).isEqualTo(1);
        assertThat(result.localOnly()).isEqualTo(1);
        assertThat(result.amountMismatch()).isEqualTo(1);
        assertThat(result.matched()).isEqualTo(2);
        assertThat(diffs).extracting(ReconcileDiff::diffCode)
            .containsExactlyInAnyOrder(DiffCode.D01, DiffCode.D02, DiffCode.D03);
    }

    @Test
    @DisplayName("退款比对：本地退款单渠道缺失 → D05；金额不一致 → D03")
    void refundCompare() {
        LocalRefundSnapshot localRefund = new LocalRefundSnapshot(1L, "R001", "A001", Money.ofCents(300), "SUCCESS");
        BillRow refundBill = new BillRow(1, BillType.REFUND, "A001", "R001", "txn-A001",
            Money.ZERO, Money.ofCents(200), Money.ZERO, "SUCCESS", "2026-12-05 10:00:00");
        ReconcileEngine.CompareResult result = engine.compareRefunds(
            List.of(localRefund).iterator(), List.of(refundBill).iterator(), sink);
        assertThat(result.amountMismatch()).isEqualTo(1);
        assertThat(diffs).singleElement().satisfies(d -> assertThat(d.diffCode()).isEqualTo(DiffCode.D03));

        diffs.clear();
        ReconcileEngine.CompareResult missing = engine.compareRefunds(
            List.of(localRefund).iterator(), List.<BillRow>of().iterator(), sink);
        assertThat(missing.localOnly()).isEqualTo(1);
        assertThat(diffs).singleElement().satisfies(d -> assertThat(d.diffCode()).isEqualTo(DiffCode.D05));
    }

    @Test
    @DisplayName("账单完整性：汇总行与解析结果不一致必须整批失败")
    void billCompleteness() {
        BillSummary summary = new BillSummary(2L, Money.ofCents(300), 0L, Money.ZERO, Money.ZERO);
        assertThat(engine.verifyBillCompleteness(summary, 2, Money.ofCents(300))).isEmpty();
        var problem = engine.verifyBillCompleteness(summary, 1, Money.ofCents(300));
        assertThat(problem).isPresent();
        assertThat(problem.orElseThrow().diffCode()).isEqualTo(DiffCode.D03);
        assertThat(problem.orElseThrow().detail()).contains("整批重下");
    }
}
