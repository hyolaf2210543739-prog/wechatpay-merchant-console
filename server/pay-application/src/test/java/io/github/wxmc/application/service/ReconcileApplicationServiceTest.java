package io.github.wxmc.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.application.AppFixture;
import io.github.wxmc.application.TestErrors;
import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.dto.BatchDetailView;
import io.github.wxmc.application.dto.ReconcileDiffView;
import io.github.wxmc.application.dto.ReconcileRunResult;
import io.github.wxmc.application.port.ReconcileRepository;
import io.github.wxmc.application.support.ReconcileDiffAction;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.channel.ChannelBillFile;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.OrderSource;
import io.github.wxmc.domain.order.OrderStatus;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.reconcile.BillRow;
import io.github.wxmc.domain.reconcile.BillSummary;
import io.github.wxmc.domain.reconcile.BillType;
import io.github.wxmc.domain.reconcile.DiffCode;
import io.github.wxmc.domain.reconcile.LocalOrderSnapshot;
import io.github.wxmc.domain.reconcile.ReconcileDiff;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 对账中心的规则护栏（企划书 13.2 九步流程 / 13.3 差异处理矩阵）。
 *
 * <p>两条最容易被"优化掉"但绝不能省：<b>完整性校验</b>（半份账单会判出几十笔假短款）
 * 与<b>差异动作白名单</b>（D03 只允许冻结/结案，任何"自动改金额"都会把对账变成改账）。</p>
 */
class ReconcileApplicationServiceTest {

    private static final AuditContext CONTEXT = AuditContext.system("trace-reconcile");
    private static final LocalDate BILL_DATE = LocalDate.of(2026, 12, 5);
    private static final long MERCHANT_ID = 88L;

    private AppFixture fixture;
    private Merchant merchant;

    @BeforeEach
    void setUp() {
        fixture = new AppFixture();
        merchant = AppFixture.activeMerchant(MERCHANT_ID);
        fixture.merchants.seed(merchant);
    }

    private static BillRow tradeRow(int lineNo, String outTradeNo, long amountCents, String transactionId) {
        return new BillRow(lineNo, BillType.TRADE, outTradeNo, null, transactionId, Money.ofCents(amountCents),
            Money.ZERO, Money.ZERO, "SUCCESS", "2026-12-05 12:00:00");
    }

    private void billFile(List<BillRow> rows, BillSummary summary) {
        fixture.channel.billFile = new ChannelBillFile(BillType.TRADE, "tradebill-20261205.csv",
            "out_trade_no,amount\n".getBytes(StandardCharsets.UTF_8), "text/csv", summary, rows);
    }

    /** 直接在仓储里造一个批次 + 一条差异，用于验证"处理动作"本身（不经过下载解析）。 */
    private long seedBatchWithDiff(ReconcileDiff diff) {
        long batchId = fixture.reconcile.createBatch(new ReconcileRepository.ReconcileBatch(0L, MERCHANT_ID,
            BillType.TRADE, BILL_DATE, "hash", 1L, 5_000L, ReconcileRepository.ReconcileBatch.STATUS_SUCCESS,
            null, fixture.clock.instant(), fixture.clock.instant()));
        fixture.reconcile.saveDiffs(batchId, List.of(diff));
        return batchId;
    }

    private long onlyDiffId() {
        return fixture.reconcile.allDiffs().get(fixture.reconcile.allDiffs().size() - 1).id();
    }

    @Test
    @DisplayName("完整性校验失败：汇总行与实际解析结果不符 → 批次 FAILED + 抛 50003（绝不生成差异工单）")
    void summaryMismatchFailsTheWholeBatch() {
        billFile(List.of(tradeRow(1, "WXMC_ROW_0001", 5_000L, "42000ROW1")),
            new BillSummary(2L, Money.ofCents(10_000L), 0L, Money.ZERO, Money.ZERO));

        TestErrors.assertCode(ErrorCodes.BILL_SUMMARY_MISMATCH,
            () -> fixture.reconcileService.runOne(merchant, BillType.TRADE, BILL_DATE, CONTEXT));

        List<ReconcileRepository.ReconcileBatch> batches = fixture.reconcile.findBatches(BILL_DATE);
        assertThat(batches).hasSize(1);
        assertThat(batches.get(0).status()).isEqualTo(ReconcileRepository.ReconcileBatch.STATUS_FAILED);
        assertThat(batches.get(0).failureReason()).contains("汇总");
        assertThat(fixture.reconcile.allDiffs()).as("半份账单不得产出差异").isEmpty();
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.RECONCILE_DOWNLOAD
                && record.result() == io.github.wxmc.domain.audit.AuditResult.FAIL);
    }

    @Test
    @DisplayName("原文件留存：下载后必须落对象存储 + 记 SHA256（事后复核只能靠它）")
    void billFileIsStoredWithHash() {
        billFile(List.of(tradeRow(1, "WXMC_ROW_0001", 5_000L, "42000ROW1")),
            new BillSummary(1L, Money.ofCents(5_000L), 0L, Money.ZERO, Money.ZERO));

        fixture.reconcileService.runOne(merchant, BillType.TRADE, BILL_DATE, CONTEXT);

        long batchId = fixture.reconcile.findBatches(BILL_DATE).get(0).id();
        assertThat(fixture.billStorage.size()).isEqualTo(1);
        assertThat(fixture.reconcile.findBillFile(batchId)).isPresent();
        assertThat(fixture.reconcile.findBatch(batchId).orElseThrow().fileHash()).hasSize(64);
    }

    @Test
    @DisplayName("D01 长款 + REBUILD_ORDER：新增补录订单（PAID / 来源 RECONCILE），绝不修改原记录")
    void longRecordIsRebuiltAsNewOrder() {
        billFile(List.of(tradeRow(1, "WXMC_LONG_0001", 5_000L, "42000ROW1")),
            new BillSummary(1L, Money.ofCents(5_000L), 0L, Money.ZERO, Money.ZERO));
        var outcome = fixture.reconcileService.runOne(merchant, BillType.TRADE, BILL_DATE, CONTEXT).orElseThrow();

        assertThat(outcome.diffCount()).isEqualTo(1);
        assertThat(outcome.riskCount()).as("长款不是资损").isZero();
        long batchId = fixture.reconcile.findBatches(BILL_DATE).get(0).id();
        ReconcileRepository.ReconcileDiffRecord record = fixture.reconcile.listDiffs(batchId, DiffCode.D01, true)
            .get(0);
        assertThat(record.diff().outTradeNo()).isEqualTo("WXMC_LONG_0001");

        fixture.reconcileService.handleDiff(batchId, record.id(), ReconcileDiffAction.REBUILD_ORDER,
            "渠道有本地无，补录订单", DataScope.all(), CONTEXT);

        PaymentOrder rebuilt = fixture.orders.stored("WXMC_LONG_0001").orElseThrow();
        assertThat(rebuilt.status()).isEqualTo(OrderStatus.PAID);
        assertThat(rebuilt.merchantId()).isEqualTo(MERCHANT_ID);
        assertThat(rebuilt.paidAmount()).isEqualTo(Money.ofCents(5_000L));
        assertThat(rebuilt.transactionId()).isEqualTo("42000ROW1");
        assertThat(fixture.orders.findStateLogs(rebuilt.id()).get(0).source())
            .as("补录必须标 RECONCILE 以便溯源").isEqualTo(OrderSource.RECONCILE);
        assertThat(fixture.log.count("order.update")).as("补录不允许 UPDATE 任何已有记录").isZero();
        assertThat(fixture.reconcile.findDiff(record.id()).orElseThrow().status()).isEqualTo("HANDLED");
    }

    @Test
    @DisplayName("差异动作白名单：D03（金额不符）只允许 FREEZE / IGNORE —— 资损保护的核心断言")
    void amountMismatchOnlyAllowsFreezeOrIgnore() {
        assertThat(ReconcileApplicationService.allowedActions(DiffCode.D03))
            .containsExactlyInAnyOrder(ReconcileDiffAction.FREEZE, ReconcileDiffAction.IGNORE);
        assertThat(ReconcileApplicationService.allowedActions(DiffCode.D02))
            .containsExactlyInAnyOrder(ReconcileDiffAction.CLOSE_ORDER, ReconcileDiffAction.FREEZE,
                ReconcileDiffAction.IGNORE);
        assertThat(ReconcileApplicationService.allowedActions(DiffCode.D05))
            .containsExactlyInAnyOrder(ReconcileDiffAction.RESEND_REFUND, ReconcileDiffAction.FREEZE,
                ReconcileDiffAction.IGNORE);
        assertThat(ReconcileApplicationService.allowedActions(DiffCode.D06))
            .containsExactlyInAnyOrder(ReconcileDiffAction.FREEZE, ReconcileDiffAction.IGNORE);
        assertThat(ReconcileApplicationService.allowedActions(DiffCode.D04))
            .containsExactlyInAnyOrder(ReconcileDiffAction.SYNC_STATUS, ReconcileDiffAction.IGNORE);
        assertThat(ReconcileApplicationService.allowedActions(DiffCode.D07))
            .containsExactlyInAnyOrder(ReconcileDiffAction.MARK_DUPLICATE, ReconcileDiffAction.IGNORE);
        assertThat(ReconcileApplicationService.allowedActions(DiffCode.D01))
            .containsExactlyInAnyOrder(ReconcileDiffAction.REBUILD_ORDER, ReconcileDiffAction.FREEZE,
                ReconcileDiffAction.IGNORE);
    }

    @Test
    @DisplayName("D03 用 REBUILD_ORDER / SYNC_STATUS 处理：一律 10001 拒绝（禁止自动修正金额）")
    void amountMismatchRejectsAutoFixActions() {
        ReconcileDiff d03 = ReconcileDiff.of(DiffCode.D03, "WXMC_GAP_0001", "42000GAP1",
            Money.ofCents(4_000L), Money.ofCents(5_000L), "金额不一致");
        long batchId = seedBatchWithDiff(d03);
        long diffId = onlyDiffId();

        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> fixture.reconcileService.handleDiff(batchId, diffId,
            ReconcileDiffAction.REBUILD_ORDER, "自动补录", DataScope.all(), CONTEXT));
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> fixture.reconcileService.handleDiff(batchId, diffId,
            ReconcileDiffAction.SYNC_STATUS, "自动同步", DataScope.all(), CONTEXT));

        assertThat(fixture.orders.size()).as("被拒的动作不得产生任何订单写入").isZero();
        assertThat(fixture.reconcile.findDiff(diffId).orElseThrow().status()).isEqualTo("OPEN");

        fixture.reconcileService.handleDiff(batchId, diffId, ReconcileDiffAction.FREEZE, "冻结待人工核查",
            DataScope.all(), CONTEXT);
        assertThat(fixture.reconcile.findDiff(diffId).orElseThrow().status()).isEqualTo("HANDLED");
        assertThat(fixture.reconcile.findDiff(diffId).orElseThrow().handlingAction()).isEqualTo("FREEZE");
    }

    @Test
    @DisplayName("D02 短款不允许补录：只有长款（D01）能新增订单")
    void shortRecordCannotBeRebuilt() {
        ReconcileDiff d02 = ReconcileDiff.of(DiffCode.D02, "WXMC_SHORT_0001", "42000S1",
            Money.ofCents(5_000L), Money.ZERO, "本地有渠道无");
        long batchId = seedBatchWithDiff(d02);

        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> fixture.reconcileService.handleDiff(batchId,
            onlyDiffId(), ReconcileDiffAction.REBUILD_ORDER, "补录", DataScope.all(), CONTEXT));
        assertThat(fixture.orders.size()).isZero();
        // 动作是"差异码专属"的：长款也不能用关单动作糊过去
        long d01Batch = seedBatchWithDiff(ReconcileDiff.of(DiffCode.D01, "WXMC_LONG_0501", "42000L1",
            Money.ZERO, Money.ofCents(5_000L), "渠道有本地无"));
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> fixture.reconcileService.handleDiff(d01Batch,
            onlyDiffId(), ReconcileDiffAction.CLOSE_ORDER, "关掉", DataScope.all(), CONTEXT));
    }

    @Test
    @DisplayName("D02 短款 + CLOSE_ORDER：查单确认渠道无记录后关单并标 PHANTOM（不删原记录）")
    void phantomShortRecordIsClosed() {
        PaymentOrder local = fixture.seed(AppFixture.payingOrder(51L, "WXMC_SHORT_0501", MERCHANT_ID, 5_000L));
        fixture.reconcile.seedLocalOrders(MERCHANT_ID, new LocalOrderSnapshot(local.id(), "WXMC_SHORT_0501", null,
            Money.ofCents(5_000L), Money.ZERO, "PAYING", "NOTPAY"));
        billFile(List.of(), new BillSummary(0L, Money.ZERO, 0L, Money.ZERO, Money.ZERO));
        fixture.channel.queryResult = new io.github.wxmc.domain.channel.ChannelOrderQuery("WXMC_SHORT_0501", null,
            Money.ofCents(5_000L), null, io.github.wxmc.domain.channel.TradeState.NOTPAY, null, "{}");

        fixture.reconcileService.runOne(merchant, BillType.TRADE, BILL_DATE, CONTEXT);
        long batchId = fixture.reconcile.findBatches(BILL_DATE).get(0).id();
        var d02 = fixture.reconcile.listDiffs(batchId, DiffCode.D02, true).get(0);

        fixture.reconcileService.handleDiff(batchId, d02.id(), ReconcileDiffAction.CLOSE_ORDER, "渠道无记录",
            DataScope.all(), CONTEXT);

        PaymentOrder closed = fixture.orders.stored("WXMC_SHORT_0501").orElseThrow();
        assertThat(closed.status()).isEqualTo(OrderStatus.CLOSED);
        assertThat(closed.closeReason()).contains("PHANTOM");
        assertThat(fixture.channel.queryCalls).as("关单前必须先主动查单确认").isEqualTo(1);
    }

    @Test
    @DisplayName("D02 关单前查单发现其实已支付：拒绝关单（30005），改按 D04 处理")
    void phantomCloseRejectsActuallyPaidOrder() {
        PaymentOrder local = fixture.seed(AppFixture.payingOrder(52L, "WXMC_SHORT_0502", MERCHANT_ID, 5_000L));
        fixture.channel.queryResult = new io.github.wxmc.domain.channel.ChannelOrderQuery("WXMC_SHORT_0502",
            "42000PAID", Money.ofCents(5_000L), Money.ofCents(5_000L),
            io.github.wxmc.domain.channel.TradeState.SUCCESS, AppFixture.DEFAULT_NOW, "{}");
        long batchId = seedBatchWithDiff(ReconcileDiff.of(DiffCode.D02, "WXMC_SHORT_0502", null,
            Money.ofCents(5_000L), Money.ZERO, "本地有渠道无"));

        TestErrors.assertCode(ErrorCodes.ORDER_ALREADY_PAID, () -> fixture.reconcileService.handleDiff(batchId,
            onlyDiffId(), ReconcileDiffAction.CLOSE_ORDER, "渠道无记录", DataScope.all(), CONTEXT));

        assertThat(fixture.orders.stored("WXMC_SHORT_0502").orElseThrow().status())
            .as("查单已入账，绝不能被关掉").isEqualTo(OrderStatus.PAID);
        assertThat(fixture.channel.closeCalls).isZero();
        assertThat(local.id()).isEqualTo(52L);
    }

    @Test
    @DisplayName("D05 退款差异 + RESEND_REFUND：用同一 out_refund_no 重发（渠道幂等，不会退两次）")
    void refundDiffIsResentWithSameRefundNo() {
        PaymentOrder order = fixture.seed(AppFixture.refundingOrder(53L, "WXMC_REF_0521", MERCHANT_ID, 10_000L, 0L));
        fixture.seedRefund(order.id(), "WXMC_REF_0521", "WXRFTEST_0521", 3_000L,
            io.github.wxmc.domain.refund.RefundStatus.CREATED, "u1", false);
        long batchId = seedBatchWithDiff(new ReconcileDiff(DiffCode.D05, "WXMC_REF_0521", "WXRFTEST_0521", null,
            Money.ofCents(3_000L), Money.ZERO, "本地退款单在渠道账单中不存在", true));

        fixture.reconcileService.handleDiff(batchId, onlyDiffId(), ReconcileDiffAction.RESEND_REFUND, "重发退款",
            DataScope.all(), CONTEXT);

        assertThat(fixture.channel.refundCalls).isEqualTo(1);
        assertThat(fixture.channel.refundCommands.get(0).outRefundNo()).isEqualTo("WXRFTEST_0521");
        assertThat(fixture.refundOrders.findByOutRefundNo("WXRFTEST_0521").orElseThrow().status())
            .isEqualTo(io.github.wxmc.domain.refund.RefundStatus.SUCCESS);
        assertThat(fixture.orders.stored("WXMC_REF_0521").orElseThrow().status())
            .isEqualTo(OrderStatus.PARTIAL_REFUNDED);
    }

    @Test
    @DisplayName("D05 重发时必须带退款单号（缺号一律 10001，不能盲发）")
    void resendRefundRequiresRefundNo() {
        long batchId = seedBatchWithDiff(new ReconcileDiff(DiffCode.D05, "WXMC_REF_0522", null, null,
            Money.ofCents(3_000L), Money.ZERO, "本地有渠道无", true));

        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> fixture.reconcileService.handleDiff(batchId,
            onlyDiffId(), ReconcileDiffAction.RESEND_REFUND, "重发", DataScope.all(), CONTEXT));
        assertThat(fixture.channel.refundCalls).isZero();
    }

    @Test
    @DisplayName("干净的一天：本地与账单逐笔一致时不得产出任何差异（总额校验不能把“本地 vs 0”当差异）")
    void cleanDayProducesNoDiff() {
        fixture.seed(PaymentOrder.builder()
            .id(61L).outTradeNo("WXMC_CLEAN_0601").merchantId(MERCHANT_ID).appId("wx0000000000000088")
            .channel(io.github.wxmc.domain.channel.ChannelType.WECHAT_PAY)
            .payMethod(io.github.wxmc.domain.channel.PayMethod.JSAPI)
            .amount(Money.ofCents(5_000L)).paidAmount(Money.ofCents(5_000L)).feeRateBp(60)
            .transactionId("42000C61").status(OrderStatus.PAID)
            .paidAt(Instant.parse("2026-12-05T02:00:00Z"))
            .createdAt(Instant.parse("2026-12-05T01:50:00Z")).build());
        fixture.reconcile.seedLocalOrders(MERCHANT_ID, new LocalOrderSnapshot(61L, "WXMC_CLEAN_0601", "42000C61",
            Money.ofCents(5_000L), Money.ZERO, "PAID", "SUCCESS"));
        billFile(List.of(tradeRow(1, "WXMC_CLEAN_0601", 5_000L, "42000C61")),
            new BillSummary(1L, Money.ofCents(5_000L), 0L, Money.ZERO, Money.ZERO));

        var outcome = fixture.reconcileService.runOne(merchant, BillType.TRADE, BILL_DATE, CONTEXT).orElseThrow();

        assertThat(outcome.diffCount()).isZero();
        assertThat(outcome.riskCount()).isZero();
        assertThat(fixture.reconcile.allDiffs()).isEmpty();
        assertThat(fixture.reconcile.findBatches(BILL_DATE).get(0).status())
            .isEqualTo(ReconcileRepository.ReconcileBatch.STATUS_SUCCESS);
    }

    @Test
    @DisplayName("资金账单：当日手续费合计与本地不一致 → D06（费率配置错），计入差异数与资损风险")
    void fundBillFeeMismatchProducesD06() {
        fixture.seed(PaymentOrder.builder()
            .id(62L).outTradeNo("WXMC_FEE_0601").merchantId(MERCHANT_ID).appId("wx0000000000000088")
            .channel(io.github.wxmc.domain.channel.ChannelType.WECHAT_PAY)
            .payMethod(io.github.wxmc.domain.channel.PayMethod.JSAPI)
            .amount(Money.ofCents(10_000L)).paidAmount(Money.ofCents(10_000L)).feeRateBp(60)
            .transactionId("42000F62").status(OrderStatus.PAID)
            .paidAt(Instant.parse("2026-12-05T02:00:00Z"))
            .createdAt(Instant.parse("2026-12-05T01:50:00Z")).build());
        fixture.channel.billFile = new ChannelBillFile(BillType.FUND, "fundbill.csv",
            "csv".getBytes(StandardCharsets.UTF_8), "text/csv",
            new BillSummary(1L, Money.ofCents(10_000L), 0L, Money.ZERO, Money.ofCents(30L)),
            List.of(new BillRow(1, BillType.FUND, "WXMC_FEE_0601", null, "42000F62", Money.ofCents(10_000L),
                Money.ZERO, Money.ofCents(30L), "SUCCESS", "2026-12-05 10:00:00")));

        var outcome = fixture.reconcileService.runOne(merchant, BillType.FUND, BILL_DATE, CONTEXT).orElseThrow();

        assertThat(outcome.diffCount()).as("差异数按实际落库条数计（监控口径）").isEqualTo(1);
        assertThat(outcome.riskCount()).as("手续费差异是资损风险").isEqualTo(1);
        long batchId = fixture.reconcile.findBatches(BILL_DATE).get(0).id();
        assertThat(fixture.reconcile.listDiffs(batchId, DiffCode.D06, true)).hasSize(1);
    }

    @Test
    @DisplayName("IGNORE（结案）必须填写理由，空理由一律拒绝")
    void ignoreRequiresReason() {
        long batchId = seedBatchWithDiff(ReconcileDiff.of(DiffCode.D03, "WXMC_GAP_0002", "42000GAP2",
            Money.ofCents(4_000L), Money.ofCents(5_000L), "金额不一致"));
        long diffId = onlyDiffId();

        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> fixture.reconcileService.handleDiff(batchId, diffId,
            ReconcileDiffAction.IGNORE, "   ", DataScope.all(), CONTEXT));

        fixture.reconcileService.handleDiff(batchId, diffId, ReconcileDiffAction.IGNORE, "已与微信核对，属手续费口径差异",
            DataScope.all(), CONTEXT);
        assertThat(fixture.reconcile.findDiff(diffId).orElseThrow().status()).isEqualTo("IGNORED");
        assertThat(fixture.reconcile.findDiff(diffId).orElseThrow().handledNote()).contains("手续费口径");
    }

    @Test
    @DisplayName("已关闭的差异不能重复处理（50006）；批次/差异不存在给出明确错误码")
    void closedDiffAndMissingRecordsAreRejected() {
        long batchId = seedBatchWithDiff(ReconcileDiff.of(DiffCode.D07, "WXMC_DUP_0001", "42000D1",
            Money.ofCents(5_000L), Money.ofCents(5_000L), "重复记录"));
        long diffId = onlyDiffId();
        fixture.reconcileService.handleDiff(batchId, diffId, ReconcileDiffAction.MARK_DUPLICATE, "保留最早",
            DataScope.all(), CONTEXT);

        TestErrors.assertCode(ErrorCodes.RECONCILE_ALREADY_CLOSED, () -> fixture.reconcileService.handleDiff(
            batchId, diffId, ReconcileDiffAction.IGNORE, "再结一次", DataScope.all(), CONTEXT));
        TestErrors.assertCode(ErrorCodes.RECONCILE_BATCH_NOT_FOUND,
            () -> fixture.reconcileService.handleDiff(404L, diffId, ReconcileDiffAction.IGNORE, "x",
                DataScope.all(), CONTEXT));
        TestErrors.assertCode(ErrorCodes.RECONCILE_DIFF_NOT_FOUND, () -> fixture.reconcileService.handleDiff(
            batchId, 404L, ReconcileDiffAction.IGNORE, "x", DataScope.all(), CONTEXT));
    }

    @Test
    @DisplayName("D01 但本地单号已存在：拒绝重复补录（30002），避免一个单号两条账")
    void rebuildRejectsDuplicatedOrderNo() {
        fixture.seed(AppFixture.paidOrder(1L, "WXMC_LONG_0002", MERCHANT_ID, 5_000L));
        long batchId = seedBatchWithDiff(ReconcileDiff.of(DiffCode.D01, "WXMC_LONG_0002", "42000ROW2",
            Money.ZERO, Money.ofCents(5_000L), "渠道有本地无"));
        int before = fixture.orders.size();

        TestErrors.assertCode(ErrorCodes.ORDER_DUPLICATED, () -> fixture.reconcileService.handleDiff(batchId,
            onlyDiffId(), ReconcileDiffAction.REBUILD_ORDER, "补录", DataScope.all(), CONTEXT));
        assertThat(fixture.orders.size()).isEqualTo(before);
    }

    @Test
    @DisplayName("D04 状态不符 + SYNC_STATUS：以渠道为准把本地 PAYING 修正为 PAID（记对账来源）")
    void statusMismatchIsSyncedFromChannel() {
        PaymentOrder local = fixture.seed(AppFixture.payingOrder(31L, "WXMC_STATE_0001", MERCHANT_ID, 5_000L));
        fixture.reconcile.seedLocalOrders(MERCHANT_ID, new LocalOrderSnapshot(local.id(), "WXMC_STATE_0001",
            null, Money.ZERO, Money.ZERO, "PAYING", "NOTPAY"));
        billFile(List.of(tradeRow(1, "WXMC_STATE_0001", 5_000L, "42000SYNC1")),
            new BillSummary(1L, Money.ofCents(5_000L), 0L, Money.ZERO, Money.ZERO));

        fixture.reconcileService.runOne(merchant, BillType.TRADE, BILL_DATE, CONTEXT);
        long batchId = fixture.reconcile.findBatches(BILL_DATE).get(0).id();
        var d04 = fixture.reconcile.listDiffs(batchId, DiffCode.D04, true).get(0);

        fixture.reconcileService.handleDiff(batchId, d04.id(), ReconcileDiffAction.SYNC_STATUS, "以渠道为准",
            DataScope.all(), CONTEXT);

        PaymentOrder fixed = fixture.orders.stored("WXMC_STATE_0001").orElseThrow();
        assertThat(fixed.status()).isEqualTo(OrderStatus.PAID);
        assertThat(fixed.transactionId()).isEqualTo("42000SYNC1");
        assertThat(fixture.orders.findStateLogs(fixed.id()).get(0).source()).isEqualTo(OrderSource.RECONCILE);
    }

    @Test
    @DisplayName("runDaily：按商户 × 三类账单跑，成功/失败分别计数（单商户失败不影响其它商户）")
    void runDailyAggregatesBatchesAndFailures() {
        billFile(List.of(), new BillSummary(0L, Money.ZERO, 0L, Money.ZERO, Money.ZERO));

        ReconcileRunResult result = fixture.reconcileService.runDaily(BILL_DATE, CONTEXT);

        assertThat(result.batchesCreated()).isEqualTo(3);
        assertThat(result.batchesSucceeded()).isEqualTo(3);
        assertThat(result.batchesFailed()).isZero();
        assertThat(fixture.reconcile.findBatches(BILL_DATE)).hasSize(3);

        fixture.channel.downloadBillError = io.github.wxmc.application.fake.FakeChannel.fatalError();
        LocalDate nextDay = BILL_DATE.plusDays(1);
        ReconcileRunResult failed = fixture.reconcileService.runDaily(nextDay, CONTEXT);
        assertThat(failed.batchesFailed()).isEqualTo(3);
        assertThat(failed.failures()).hasSize(3);
        assertThat(failed.failures().get(0)).contains("MCH");
    }

    @Test
    @DisplayName("已成功的批次不重复下载（账单接口有频率限制，重复下载还会产生重复批次）")
    void successfulBatchIsNotDownloadedTwice() {
        billFile(List.of(), new BillSummary(0L, Money.ZERO, 0L, Money.ZERO, Money.ZERO));
        fixture.reconcileService.runOne(merchant, BillType.TRADE, BILL_DATE, CONTEXT);
        int downloads = fixture.channel.downloadBillCalls;

        assertThat(fixture.reconcileService.runOne(merchant, BillType.TRADE, BILL_DATE, CONTEXT)).isEmpty();
        assertThat(fixture.channel.downloadBillCalls).isEqualTo(downloads);
    }

    @Test
    @DisplayName("失败批次允许重跑（重下账单，不是复用半份文件）")
    void failedBatchCanBeRerun() {
        billFile(List.of(tradeRow(1, "WXMC_ROW_0009", 5_000L, "42000ROW9")),
            new BillSummary(9L, Money.ofCents(9_000L), 0L, Money.ZERO, Money.ZERO));
        TestErrors.assertCode(ErrorCodes.BILL_SUMMARY_MISMATCH,
            () -> fixture.reconcileService.runOne(merchant, BillType.TRADE, BILL_DATE, CONTEXT));

        billFile(List.of(tradeRow(1, "WXMC_ROW_0009", 5_000L, "42000ROW9")),
            new BillSummary(1L, Money.ofCents(5_000L), 0L, Money.ZERO, Money.ZERO));
        var outcome = fixture.reconcileService.runOne(merchant, BillType.TRADE, BILL_DATE, CONTEXT);

        assertThat(outcome).isPresent();
        assertThat(fixture.channel.downloadBillCalls).isEqualTo(2);
    }

    @Test
    @DisplayName("批次详情 / 差异列表 / 待处理差异数：口径与数据范围都要对")
    void batchDetailAndDiffQueries() {
        long batchId = seedBatchWithDiff(ReconcileDiff.of(DiffCode.D03, "WXMC_GAP_0003", "42000GAP3",
            Money.ofCents(4_000L), Money.ofCents(5_000L), "金额不一致"));

        BatchDetailView detail = fixture.reconcileService.batchDetail(batchId, DataScope.all());
        assertThat(detail.diffTotal()).isEqualTo(1);
        assertThat(detail.diffOpen()).isEqualTo(1);
        assertThat(detail.assetLossRiskCount()).isEqualTo(1);

        List<ReconcileDiffView> views = fixture.reconcileService.listDiffs(batchId, "d03", true, DataScope.all());
        assertThat(views).hasSize(1);
        assertThat(views.get(0).diffCodeLabel()).isEqualTo("金额不符");
        assertThat(views.get(0).assetLossRisk()).isTrue();
        assertThat(views.get(0).autoFixable()).isFalse();
        assertThat(fixture.reconcileService.listDiffs(batchId, "D01", true, DataScope.all())).isEmpty();
        assertThat(fixture.reconcileService.openDiffCount()).isEqualTo(1);
        assertThat(fixture.reconcileService.listBatches(BILL_DATE, DataScope.all())).hasSize(1);

        DataScope otherScope = DataScope.ofMerchants(Set.of(999L));
        assertThat(fixture.reconcileService.listBatches(BILL_DATE, otherScope)).isEmpty();
        TestErrors.assertCode(ErrorCodes.DATA_SCOPE_DENIED,
            () -> fixture.reconcileService.batchDetail(batchId, otherScope));
        TestErrors.assertCode(ErrorCodes.RECONCILE_BATCH_NOT_FOUND,
            () -> fixture.reconcileService.batchDetail(404L, DataScope.all()));
    }

    @Test
    @DisplayName("退款账单：本地退款单在渠道账单中不存在 → D05（可能资损），允许冻结结案")
    void refundBillProducesRefundDiff() {
        fixture.reconcile.seedLocalRefunds(MERCHANT_ID,
            new io.github.wxmc.domain.reconcile.LocalRefundSnapshot(1L, "WXRFTEST_0001", "WXMC_REF_0001",
                Money.ofCents(2_000L), "SUCCESS"));
        fixture.channel.billFile = new ChannelBillFile(BillType.REFUND, "refundbill.csv", "csv".getBytes(
            StandardCharsets.UTF_8), "text/csv", new BillSummary(0L, Money.ZERO, 0L, Money.ZERO, Money.ZERO),
            List.of());

        var outcome = fixture.reconcileService.runOne(merchant, BillType.REFUND, BILL_DATE, CONTEXT).orElseThrow();

        assertThat(outcome.diffCount()).isEqualTo(1);
        assertThat(outcome.riskCount()).isEqualTo(1);
        long batchId = fixture.reconcile.findBatches(BILL_DATE).get(0).id();
        assertThat(fixture.reconcile.listDiffs(batchId, DiffCode.D05, true)).hasSize(1);
    }

    @Test
    @DisplayName("资金账单：本 MVP 只做完整性与留存，不起差异（手续费核算在 P1）")
    void fundBillOnlyChecksCompleteness() {
        fixture.channel.billFile = new ChannelBillFile(BillType.FUND, "fundbill.csv",
            "csv".getBytes(StandardCharsets.UTF_8), "text/csv",
            new BillSummary(0L, Money.ZERO, 0L, Money.ZERO, Money.ZERO), List.of());

        var outcome = fixture.reconcileService.runOne(merchant, BillType.FUND, BILL_DATE, CONTEXT);

        assertThat(outcome).isPresent();
        assertThat(outcome.orElseThrow().diffCount()).isZero();
        assertThat(Instant.now()).isNotNull();
    }
}
