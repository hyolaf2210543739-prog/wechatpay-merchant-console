package io.github.wxmc.application.service;

import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.dto.BatchDetailView;
import io.github.wxmc.application.dto.ReconcileDiffView;
import io.github.wxmc.application.dto.ReconcileRunResult;
import io.github.wxmc.application.port.BillStorage;
import io.github.wxmc.application.port.ChannelRegistry;
import io.github.wxmc.application.port.PaymentOrderRepository;
import io.github.wxmc.application.port.ReconcileRepository;
import io.github.wxmc.application.port.RefundOrderRepository;
import io.github.wxmc.application.support.ReconcileDiffAction;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.channel.BillQuery;
import io.github.wxmc.domain.channel.ChannelBillFile;
import io.github.wxmc.domain.channel.PayChannel;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.OrderEvent;
import io.github.wxmc.domain.order.OrderSource;
import io.github.wxmc.domain.order.OrderStateTransition;
import io.github.wxmc.domain.order.OrderStatus;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.reconcile.BillRow;
import io.github.wxmc.domain.reconcile.BillSummary;
import io.github.wxmc.domain.reconcile.BillType;
import io.github.wxmc.domain.reconcile.DiffCode;
import io.github.wxmc.domain.reconcile.ReconcileDiff;
import io.github.wxmc.domain.reconcile.ReconcileEngine;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 对账中心用例（P0 模块四 · 企划书 13.2 / 13.3）。
 *
 * <p>流程严格按九步走，其中两处最容易被"优化"掉、但绝不能省：</p>
 * <ol>
 *   <li><b>完整性校验</b>：先用文件末尾汇总行校验解析结果，不一致就整批重下。
 *       否则拿半份账单去比，会把几十笔订单误判成"短款"，财务当天就得加班；</li>
 *   <li><b>原文件留存</b>：存对象存储 + 记 SHA256，事后复核靠它，而不是靠"当时是什么样"。</li>
 * </ol>
 */
public class ReconcileApplicationService {

    private static final Logger LOG = LoggerFactory.getLogger(ReconcileApplicationService.class);
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final int DIFF_BATCH_SIZE = 1000;

    private final ReconcileRepository reconcile;
    private final MerchantApplicationService merchants;
    private final ChannelRegistry channels;
    private final BillStorage billStorage;
    private final PaymentOrderRepository orders;
    private final RefundOrderRepository refunds;
    private final OrderApplicationService orderService;
    private final RefundApplicationService refundService;
    private final PaymentStateRecorder recorder;
    private final AuditService audit;
    private final ReconcileEngine engine = new ReconcileEngine();
    private final TransactionTemplate tx;
    private final Clock clock;

    public ReconcileApplicationService(ReconcileRepository reconcile, MerchantApplicationService merchants,
                                       ChannelRegistry channels, BillStorage billStorage,
                                       PaymentOrderRepository orders, RefundOrderRepository refunds,
                                       OrderApplicationService orderService,
                                       RefundApplicationService refundService,
                                       PaymentStateRecorder recorder, AuditService audit,
                                       TransactionTemplate tx, Clock clock) {
        this.reconcile = reconcile;
        this.merchants = merchants;
        this.channels = channels;
        this.billStorage = billStorage;
        this.orders = orders;
        this.refunds = refunds;
        this.orderService = orderService;
        this.refundService = refundService;
        this.recorder = recorder;
        this.audit = audit;
        this.tx = tx;
        this.clock = clock;
    }

    /**
     * 跑某一天的日终对账（T+1）。
     */
    public ReconcileRunResult runDaily(LocalDate billDate, AuditContext context) {
        List<String> failures = new ArrayList<>();
        int created = 0;
        int succeeded = 0;
        int failed = 0;
        long diffCount = 0;
        long riskCount = 0;
        for (Merchant merchant : merchants.allActive()) {
            for (BillType billType : BillType.values()) {
                try {
                    Optional<BatchOutcome> outcome = runOne(merchant, billType, billDate, context);
                    if (outcome.isEmpty()) {
                        continue;
                    }
                    created++;
                    succeeded++;
                    diffCount += outcome.orElseThrow().diffCount();
                    riskCount += outcome.orElseThrow().riskCount();
                } catch (DomainException ex) {
                    failed++;
                    failures.add(merchant.merchantNo() + "/" + billType + ": " + ex.getMessage());
                    LOG.warn("对账失败 merchant={} type={} date={} reason={}", merchant.merchantNo(), billType,
                        billDate, ex.getMessage());
                } catch (RuntimeException ex) {
                    failed++;
                    failures.add(merchant.merchantNo() + "/" + billType + ": 未预期异常");
                    LOG.error("对账异常 merchant={} type={} date={}", merchant.merchantNo(), billType, billDate, ex);
                }
            }
        }
        return new ReconcileRunResult(created, succeeded, failed, diffCount, riskCount, List.copyOf(failures));
    }

    /**
     * 单商户单类型账单的对账。
     */
    public Optional<BatchOutcome> runOne(Merchant merchant, BillType billType, LocalDate billDate,
                                         AuditContext context) {
        Optional<ReconcileRepository.ReconcileBatch> existing =
            reconcile.findBatchByDate(merchant.id(), billType, billDate);
        if (existing.isPresent() && !ReconcileRepository.ReconcileBatch.STATUS_FAILED
            .equals(existing.orElseThrow().status())) {
            // 已成功或正在跑：不重复下载（账单接口有频率限制，重复下载还会产生重复批次）
            return Optional.empty();
        }
        PayChannel channel = channels.resolve(io.github.wxmc.domain.channel.ChannelType.WECHAT_PAY,
            merchant.id(), merchant.appId(), merchant.subAppId());
        ChannelBillFile billFile = channel.downloadBill(
            new BillQuery(merchants.channelContext(merchant), billType, billDate));
        // 缺汇总行 = 文件不完整（被截断或格式变了），必须整批失败重下，绝不拿它生成差异工单
        BillSummary summary = billFile.summary();
        if (summary == null) {
            throw new DomainException(ErrorCodes.BILL_FORMAT_INVALID,
                "账单缺少汇总行，无法做完整性校验，请重新下载");
        }
        long channelCount = summary.totalCount();
        Money channelTotal = Objects.requireNonNull(summary.totalAmount(), "账单汇总金额缺失");
        // 对原始字节取哈希，而不是对解码后的字符串：否则编码差异会让"事后复核"失效
        String sha256 = billFile.sha256();
        Instant now = clock.instant();

        Long createdBatchId = tx.execute(status -> {
            long id = reconcile.createBatch(new ReconcileRepository.ReconcileBatch(0L, merchant.id(), billType,
                billDate, sha256, channelCount, channelTotal.cents(),
                ReconcileRepository.ReconcileBatch.STATUS_RUNNING, null, now, null));
            String path = billStorage.store(billFile.fileName(), billFile.content(), billFile.contentType());
            reconcile.saveBillFile(id, new ReconcileRepository.BillFileRecord(billFile.fileName(), path, sha256,
                billFile.content().length, billFile.contentType()));
            reconcile.saveStagingRows(id, billFile.rows());
            return id;
        });
        // TransactionTemplate#execute 的返回值是可空的（回调里返回 null 或事务管理器不带返回值）
        if (createdBatchId == null || createdBatchId <= 0L) {
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "对账批次创建失败");
        }
        long batchId = createdBatchId;

        // 完整性校验：文件说自己有多少笔/多少钱，必须与解析结果一致
        Optional<ReconcileDiff> completeness = engine.verifyBillCompleteness(summary,
            billFile.rows().size(), sumRows(billFile.rows(), billType));
        if (completeness.isPresent()) {
            failBatch(merchant, billType, billDate, batchId, completeness.orElseThrow().detail(), context);
            throw new DomainException(ErrorCodes.BILL_SUMMARY_MISMATCH, completeness.orElseThrow().detail());
        }

        CompareOutcome compare = compare(batchId, merchant, billType, billDate);
        tx.executeWithoutResult(status -> reconcile.updateBatch(new ReconcileRepository.ReconcileBatch(batchId,
            merchant.id(), billType, billDate, sha256, channelCount, channelTotal.cents(),
            ReconcileRepository.ReconcileBatch.STATUS_SUCCESS,
            null, now, clock.instant())));
        audit.success(context, AuditAction.RECONCILE_DOWNLOAD, "RECONCILE_BATCH", String.valueOf(batchId),
            Map.of("billType", billType.name(), "billDate", billDate.toString()),
            Map.of("diffCount", compare.diffCount(), "assetLossRisk", compare.riskCount()));
        return Optional.of(new BatchOutcome(compare.diffCount(), compare.riskCount()));
    }

    private CompareOutcome compare(long batchId, Merchant merchant, BillType billType, LocalDate billDate) {
        Instant dayStart = billDate.atStartOfDay(BUSINESS_ZONE).toInstant();
        Instant dayEnd = dayStart.plus(Duration.ofDays(1));
        List<ReconcileDiff> buffer = new ArrayList<>();
        long[] risk = {0L};
        ReconcileEngine.DiffSink sink = diff -> {
            buffer.add(diff);
            if (diff.assetLossRisk()) {
                risk[0]++;
            }
        };
        if (billType == BillType.REFUND) {
            engine.compareRefunds(reconcile.streamLocalRefunds(merchant.id(), dayStart, dayEnd),
                reconcile.streamStagingRows(batchId), sink);
        } else if (billType == BillType.TRADE) {
            engine.comparePayments(reconcile.streamLocalOrders(merchant.id(), dayStart, dayEnd),
                reconcile.streamStagingRows(batchId), sink);
        } else {
            // 资金账单：核对当日手续费总额（D06）。逐笔比对需要手续费明细挂到订单上，
            // 目前先用"总额口径"发现费率配置错误——这是 D06 最常见、也最影响对账的成因。
            compareFundFees(batchId, merchant, dayStart, dayEnd, sink);
        }
        ReconcileDiff totalsDiff = verifyAggregateTotals(batchId, merchant, billType, billDate, dayStart, dayEnd,
            buffer);
        if (totalsDiff != null) {
            buffer.add(totalsDiff);
            if (totalsDiff.assetLossRisk()) {
                risk[0]++;
            }
        }
        for (int from = 0; from < buffer.size(); from += DIFF_BATCH_SIZE) {
            List<ReconcileDiff> slice = buffer.subList(from, Math.min(from + DIFF_BATCH_SIZE, buffer.size()));
            reconcile.saveDiffs(batchId, List.copyOf(slice));
        }
        // 差异数以"实际落库条数"为准：引擎的 totalDiffs 不含资金账单的手续费差异与汇总层差异，
        // 用它做监控口径会漏报（企划书 13.8：每日对账差异数非零即告警）。
        return new CompareOutcome(buffer.size(), risk[0]);
    }

    /**
     * 资金账单：本地手续费合计 vs 账单手续费合计（差异码 D06）。
     */
    private void compareFundFees(long batchId, Merchant merchant, Instant dayStart,
                                 Instant dayEnd, ReconcileEngine.DiffSink sink) {
        Money localFee = Money.ZERO;
        java.util.Iterator<PaymentOrder> paidOrders = orders.streamPaidOrdersOfDay(merchant.id(), dayStart, dayEnd);
        while (paidOrders.hasNext()) {
            localFee = localFee.plus(paidOrders.next().feeAmount());
        }
        Money channelFee = Money.ZERO;
        java.util.Iterator<BillRow> rows = reconcile.streamStagingRows(batchId);
        while (rows.hasNext()) {
            channelFee = channelFee.plus(rows.next().feeAmount());
        }
        if (localFee.equals(channelFee)) {
            return;
        }
        sink.accept(ReconcileDiff.of(DiffCode.D06, "", null, localFee, channelFee,
            "当日手续费合计不一致：本地 " + localFee.toYuanString() + "，资金账单 " + channelFee.toYuanString()
                + "（多为费率配置错误，请核对商户费率表并追溯历史）"));
    }

    /**
     * 汇总层校验（企划书 13.2 第 5 步）：本地当日合计 vs 账单汇总行。
     *
     * <p>逐笔都对上但总额对不上，通常意味着"有订单没进账单比对范围"（例如跨日支付、
     * 时区边界）。这一层能在逐笔差异之外再多抓一类问题。</p>
     */
    private ReconcileDiff verifyAggregateTotals(long batchId, Merchant merchant, BillType billType,
                                                LocalDate billDate, Instant dayStart, Instant dayEnd,
                                                List<ReconcileDiff> alreadyFound) {
        if (billType == BillType.FUND) {
            return null;
        }
        // 逐笔比对已经发现差异时，总额天然不等，这里不重复报（否则一条差异会变成两条工单）
        if (!alreadyFound.isEmpty()) {
            return null;
        }
        Money localSum = Money.ZERO;
        if (billType == BillType.TRADE) {
            java.util.Iterator<PaymentOrder> paidOrders = orders.streamPaidOrdersOfDay(merchant.id(), dayStart,
                dayEnd);
            while (paidOrders.hasNext()) {
                localSum = localSum.plus(paidOrders.next().paidAmount());
            }
        } else {
            java.util.Iterator<io.github.wxmc.domain.reconcile.LocalRefundSnapshot> localRefunds =
                reconcile.streamLocalRefunds(merchant.id(), dayStart, dayEnd);
            while (localRefunds.hasNext()) {
                localSum = localSum.plus(localRefunds.next().amount());
            }
        }
        // 对照方必须是渠道账单（staging 行）的合计，不能用"差异列表"求和：
        // 无差异时差异列表恒为空，那样比较的永远是"本地 vs 0"，干净的一天也会被报成 D03 资损。
        Money channelSum = Money.ZERO;
        java.util.Iterator<BillRow> channelRows = reconcile.streamStagingRows(batchId);
        while (channelRows.hasNext()) {
            BillRow row = channelRows.next();
            channelSum = channelSum.plus(billType == BillType.TRADE ? row.amount() : row.refundAmount());
        }
        if (!localSum.equals(channelSum)) {
            return ReconcileDiff.of(DiffCode.D03, "", null, localSum, channelSum,
                "汇总层不一致（" + billDate + "）：本地合计 " + localSum.toYuanString() + "，账单合计 "
                    + channelSum.toYuanString() + "，差额 " + channelSum.minus(localSum).toYuanString());
        }
        return null;
    }

    private Money sumRows(List<BillRow> rows, BillType billType) {
        long total = 0L;
        for (BillRow row : rows) {
            total = Math.addExact(total,
                billType == BillType.REFUND ? row.refundAmount().cents() : row.amount().cents());
        }
        return Money.ofCents(total);
    }

    private void failBatch(Merchant merchant, BillType billType, LocalDate billDate, long batchId, String reason,
                           AuditContext context) {
        tx.executeWithoutResult(status -> reconcile.updateBatch(new ReconcileRepository.ReconcileBatch(batchId,
            merchant.id(), billType, billDate, null, 0, 0,
            ReconcileRepository.ReconcileBatch.STATUS_FAILED, reason, clock.instant(), clock.instant())));
        audit.failure(context, AuditAction.RECONCILE_DOWNLOAD, "RECONCILE_BATCH", String.valueOf(batchId),
            null, Map.of("reason", reason));
    }

    public List<ReconcileRepository.ReconcileBatch> listBatches(LocalDate billDate, DataScope scope) {
        return reconcile.findBatches(billDate).stream()
            .filter(batch -> scope.allowsMerchant(batch.merchantId()))
            .toList();
    }

    public BatchDetailView batchDetail(long batchId, DataScope scope) {
        ReconcileRepository.ReconcileBatch batch = reconcile.findBatch(batchId)
            .orElseThrow(() -> new DomainException(ErrorCodes.RECONCILE_BATCH_NOT_FOUND, "对账批次不存在"));
        scope.requireMerchantAccess(batch.merchantId());
        return BatchDetailView.of(batch, reconcile.summarize(batchId), reconcile.findBillFile(batchId).orElse(null));
    }

    public List<ReconcileDiffView> listDiffs(long batchId, String diffCode, boolean onlyOpen, DataScope scope) {
        ReconcileRepository.ReconcileBatch batch = reconcile.findBatch(batchId)
            .orElseThrow(() -> new DomainException(ErrorCodes.RECONCILE_BATCH_NOT_FOUND, "对账批次不存在"));
        scope.requireMerchantAccess(batch.merchantId());
        DiffCode code = diffCode == null || diffCode.isBlank() ? null
            : DiffCode.valueOf(diffCode.toUpperCase(Locale.ROOT));
        List<ReconcileRepository.ReconcileDiffRecord> records = reconcile.listDiffs(batchId, code, onlyOpen);
        List<ReconcileDiffView> views = new ArrayList<>(records.size());
        for (ReconcileRepository.ReconcileDiffRecord record : records) {
            views.add(ReconcileDiffView.of(record.id(), batchId, record.diff(), record.status(),
                record.handledBy(), record.handlingAction(), record.handledNote()));
        }
        return views;
    }

    /**
     * 差异处理（分类 → 工单 → 处理 → 留痕 → 关闭）。
     */
    public void handleDiff(long batchId, long diffId, ReconcileDiffAction action, String note, DataScope scope,
                           AuditContext context) {
        ReconcileRepository.ReconcileBatch batch = reconcile.findBatch(batchId)
            .orElseThrow(() -> new DomainException(ErrorCodes.RECONCILE_BATCH_NOT_FOUND, "对账批次不存在"));
        scope.requireMerchantAccess(batch.merchantId());
        ReconcileRepository.ReconcileDiffRecord stored = reconcile.findDiff(diffId)
            .orElseThrow(() -> new DomainException(ErrorCodes.RECONCILE_DIFF_NOT_FOUND, "差异记录不存在"));
        Objects.requireNonNull(action, "action");
        if (!"OPEN".equals(stored.status())) {
            throw new DomainException(ErrorCodes.RECONCILE_ALREADY_CLOSED, "该差异已处理，不能重复处理");
        }
        if (action == ReconcileDiffAction.IGNORE && (note == null || note.isBlank())) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "结案（IGNORE）必须填写理由");
        }
        if (!allowedActions(stored.diff().diffCode()).contains(action)) {
            throw new DomainException(ErrorCodes.PARAM_INVALID,
                "差异码 " + stored.diff().diffCode() + " 不允许该处理动作：" + action
                    + "（金额不符等资损类差异必须人工核查，禁止自动修正）");
        }
        applyFix(batch.merchantId(), stored.diff(), action, context);
        String status = action == ReconcileDiffAction.IGNORE ? "IGNORED" : "HANDLED";
        reconcile.handleDiff(new ReconcileRepository.DiffRecord(diffId, action.name(), context.actorId(), note,
            null, status, clock.instant()));
        audit.success(context, AuditAction.RECONCILE_HANDLE, "RECONCILE_DIFF", String.valueOf(diffId),
            Map.of("diffCode", stored.diff().diffCode().name()),
            Map.of("action", action.name(), "note", String.valueOf(note)));
    }

    /**
     * 每个差异码允许的处理动作（企划书 13.3 处理矩阵的代码化）。
     *
     * <p>D03（金额不符）只允许冻结 + 人工结案：任何"自动修正金额"的路径
     * 都会让对账从"找钱"退化成"改账"。</p>
     */
    static java.util.Set<ReconcileDiffAction> allowedActions(DiffCode code) {
        return switch (code) {
            case D01 -> java.util.Set.of(ReconcileDiffAction.REBUILD_ORDER, ReconcileDiffAction.FREEZE,
                ReconcileDiffAction.IGNORE);
            case D02 -> java.util.Set.of(ReconcileDiffAction.CLOSE_ORDER, ReconcileDiffAction.FREEZE,
                ReconcileDiffAction.IGNORE);
            // 金额不符与手续费不符都必须人工核查，系统不得自动修正（企划书 13.3）
            case D03, D06 -> java.util.Set.of(ReconcileDiffAction.FREEZE, ReconcileDiffAction.IGNORE);
            case D04 -> java.util.Set.of(ReconcileDiffAction.SYNC_STATUS, ReconcileDiffAction.IGNORE);
            case D05 -> java.util.Set.of(ReconcileDiffAction.RESEND_REFUND, ReconcileDiffAction.FREEZE,
                ReconcileDiffAction.IGNORE);
            case D07 -> java.util.Set.of(ReconcileDiffAction.MARK_DUPLICATE, ReconcileDiffAction.IGNORE);
        };
    }

    private void applyFix(long merchantId, ReconcileDiff diff, ReconcileDiffAction action, AuditContext context) {
        switch (action) {
            case REBUILD_ORDER -> rebuildOrder(merchantId, diff, context);
            case SYNC_STATUS -> syncStatus(diff, context);
            case CLOSE_ORDER -> closePhantomOrder(diff, context);
            case RESEND_REFUND -> resendRefund(diff, context);
            case MARK_DUPLICATE, FREEZE, IGNORE -> { }
            default -> throw new DomainException(ErrorCodes.PARAM_INVALID, "不支持的差异处理动作");
        }
    }

    /**
     * D02 短款：本地有单、渠道无记录 → 主动查单确认后关单（标 PHANTOM，不删原记录）。
     */
    private void closePhantomOrder(ReconcileDiff diff, AuditContext context) {
        if (diff.diffCode() != DiffCode.D02) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "只有短款（D02）允许关单");
        }
        orderService.syncFromChannel(diff.outTradeNo(), DataScope.all(), context);
        PaymentOrder order = orders.findByOutTradeNo(diff.outTradeNo())
            .orElseThrow(() -> new DomainException(ErrorCodes.ORDER_NOT_FOUND, "本地订单不存在"));
        if (order.status().isPaidLike()) {
            throw new DomainException(ErrorCodes.ORDER_ALREADY_PAID,
                "查单后发现该订单实际上已支付，不能按短款关单（请按 D04 状态不符处理）");
        }
        orderService.close(diff.outTradeNo(), "对账短款：渠道无记录（PHANTOM）", DataScope.all(), context);
    }

    /**
     * D05 退款差异：本地有退款、渠道无 → 用同一 {@code out_refund_no} 重发（渠道侧幂等）。
     */
    private void resendRefund(ReconcileDiff diff, AuditContext context) {
        if (diff.diffCode() != DiffCode.D05 || diff.outRefundNo() == null) {
            throw new DomainException(ErrorCodes.PARAM_INVALID,
                "只有退款差异（D05）允许重发退款，且必须带退款单号");
        }
        var refund = refunds.findByOutRefundNo(diff.outRefundNo())
            .orElseThrow(() -> new DomainException(ErrorCodes.REFUND_NOT_FOUND, "本地退款单不存在"));
        refundService.submitToChannel(refund.id(), context);
    }

    /**
     * D01 长款：按渠道账单补录订单，来源标 RECONCILE（绝不修改任何已有记录）。
     */
    private void rebuildOrder(long merchantId, ReconcileDiff diff, AuditContext context) {
        if (diff.diffCode() != DiffCode.D01) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "只有长款（D01）允许补录订单");
        }
        tx.executeWithoutResult(status -> {
            if (orders.findByOutTradeNo(diff.outTradeNo()).isPresent()) {
                throw new DomainException(ErrorCodes.ORDER_DUPLICATED, "该单号已存在，不能重复补录");
            }
            // appid/sub_appid 必须从商户主档带出：PaymentOrder 的构建不变式要求它们非空，
            // 缺了会让整条"长款补录"路径直接 NPE —— 而长款正是最需要当天补回来的一类差异。
            Merchant merchant = merchants.get(merchantId, DataScope.all());
            PaymentOrder order = PaymentOrder.builder()
                .outTradeNo(diff.outTradeNo())
                .merchantId(merchantId)
                .appId(merchant.appId())
                .subAppId(merchant.subAppId())
                .channel(io.github.wxmc.domain.channel.ChannelType.WECHAT_PAY)
                .payMethod(io.github.wxmc.domain.channel.PayMethod.JSAPI)
                .amount(diff.channelAmount())
                .paidAmount(diff.channelAmount())
                .feeRateBp(0)
                .description("对账补录（渠道有、本地无）")
                .transactionId(diff.channelTxnId())
                .status(OrderStatus.PAID)
                .paidAt(clock.instant())
                .createdAt(clock.instant())
                .build();
            long orderId = orders.insert(order);
            orders.appendStateLog(new OrderStateTransition(orderId, OrderStatus.CREATED, OrderStatus.PAID,
                OrderEvent.PAY_SUCCEEDED, OrderSource.RECONCILE, clock.instant(), "对账长款补录"), context.actorId(),
                context.traceId());
            audit.success(context, AuditAction.RECONCILE_HANDLE, "PAYMENT_ORDER", diff.outTradeNo(),
                null, Map.of("rebuilt", true, "amount", diff.channelAmount().cents()));
        });
    }

    /**
     * D04 状态不符：以渠道为准修正本地状态（记修正审计）。
     */
    private void syncStatus(ReconcileDiff diff, AuditContext context) {
        PaymentOrder order = orders.findByOutTradeNo(diff.outTradeNo())
            .orElseThrow(() -> new DomainException(ErrorCodes.ORDER_NOT_FOUND, "本地订单不存在，无法同步状态"));
        if (order.status().isPaidLike()) {
            return;
        }
        recorder.apply(order, order.markPaid(diff.channelAmount(), diff.channelTxnId(), OrderSource.RECONCILE,
            clock.instant()), OrderSource.RECONCILE, context);
    }

    public long openDiffCount() {
        return reconcile.countOpenDiffs();
    }

    /**
     * 单次对账结果。
     */
    public record BatchOutcome(long diffCount, long riskCount) {
    }

    private record CompareOutcome(long diffCount, long riskCount) {
    }
}
