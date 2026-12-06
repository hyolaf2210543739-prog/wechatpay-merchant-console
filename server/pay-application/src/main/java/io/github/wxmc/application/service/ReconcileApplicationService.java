package io.github.wxmc.application.service;

import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.dto.BatchDetailView;
import io.github.wxmc.application.dto.ReconcileDiffView;
import io.github.wxmc.application.dto.ReconcileRunResult;
import io.github.wxmc.application.port.BillStorage;
import io.github.wxmc.application.port.ChannelRegistry;
import io.github.wxmc.application.port.PaymentOrderRepository;
import io.github.wxmc.application.port.ReconcileRepository;
import io.github.wxmc.application.support.ReconcileDiffAction;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.audit.AuditHasher;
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

    private static final Logger log = LoggerFactory.getLogger(ReconcileApplicationService.class);
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final int DIFF_BATCH_SIZE = 1000;

    private final ReconcileRepository reconcile;
    private final MerchantApplicationService merchants;
    private final ChannelRegistry channels;
    private final BillStorage billStorage;
    private final PaymentOrderRepository orders;
    private final PaymentStateRecorder recorder;
    private final AuditService audit;
    private final ReconcileEngine engine = new ReconcileEngine();
    private final TransactionTemplate tx;
    private final Clock clock;

    public ReconcileApplicationService(ReconcileRepository reconcile, MerchantApplicationService merchants,
                                       ChannelRegistry channels, BillStorage billStorage,
                                       PaymentOrderRepository orders, PaymentStateRecorder recorder,
                                       AuditService audit, TransactionTemplate tx, Clock clock) {
        this.reconcile = reconcile;
        this.merchants = merchants;
        this.channels = channels;
        this.billStorage = billStorage;
        this.orders = orders;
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
                    log.warn("对账失败 merchant={} type={} date={} reason={}", merchant.merchantNo(), billType,
                        billDate, ex.getMessage());
                } catch (RuntimeException ex) {
                    failed++;
                    failures.add(merchant.merchantNo() + "/" + billType + ": 未预期异常");
                    log.error("对账异常 merchant={} type={} date={}", merchant.merchantNo(), billType, billDate, ex);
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
        String sha256 = AuditHasher.sha256Hex(new String(billFile.content(), java.nio.charset.StandardCharsets.ISO_8859_1));
        Instant now = clock.instant();

        long batchId = tx.execute(status -> {
            long id = reconcile.createBatch(new ReconcileRepository.ReconcileBatch(0L, merchant.id(), billType,
                billDate, sha256, billFile.summary().totalCount(), billFile.summary().totalAmount().cents(),
                ReconcileRepository.ReconcileBatch.STATUS_RUNNING, null, now, null));
            String path = billStorage.store(billFile.fileName(), billFile.content(), billFile.contentType());
            reconcile.saveBillFile(id, new ReconcileRepository.BillFileRecord(billFile.fileName(), path, sha256,
                billFile.content().length, billFile.contentType()));
            reconcile.saveStagingRows(id, billFile.rows());
            return id;
        });
        if (batchId <= 0L) {
            return Optional.empty();
        }

        // 完整性校验：文件说自己有多少笔/多少钱，必须与解析结果一致
        Optional<ReconcileDiff> completeness = engine.verifyBillCompleteness(billFile.summary(),
            billFile.rows().size(), sumRows(billFile.rows(), billType));
        if (completeness.isPresent()) {
            failBatch(merchant, billType, billDate, batchId, completeness.orElseThrow().detail(), context);
            throw new DomainException(ErrorCodes.BILL_SUMMARY_MISMATCH, completeness.orElseThrow().detail());
        }

        CompareOutcome compare = compare(batchId, merchant, billType, billDate);
        tx.executeWithoutResult(status -> reconcile.updateBatch(new ReconcileRepository.ReconcileBatch(batchId,
            merchant.id(), billType, billDate, sha256, billFile.summary().totalCount(),
            billFile.summary().totalAmount().cents(), ReconcileRepository.ReconcileBatch.STATUS_SUCCESS,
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
        ReconcileEngine.CompareResult result;
        if (billType == BillType.REFUND) {
            result = engine.compareRefunds(reconcile.streamLocalRefunds(merchant.id(), dayStart, dayEnd),
                reconcile.streamStagingRows(batchId), sink);
        } else if (billType == BillType.TRADE) {
            result = engine.comparePayments(reconcile.streamLocalOrders(merchant.id(), dayStart, dayEnd),
                reconcile.streamStagingRows(batchId), sink);
        } else {
            // 资金账单：本 MVP 只做完整性校验与留存，手续费差异核算在 P1 打开
            result = new ReconcileEngine.CompareResult(0, 0, 0, 0, 0, 0);
        }
        for (int from = 0; from < buffer.size(); from += DIFF_BATCH_SIZE) {
            List<ReconcileDiff> slice = buffer.subList(from, Math.min(from + DIFF_BATCH_SIZE, buffer.size()));
            reconcile.saveDiffs(batchId, List.copyOf(slice));
        }
        return new CompareOutcome(result.totalDiffs(), risk[0]);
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
            case D02 -> java.util.Set.of(ReconcileDiffAction.FREEZE, ReconcileDiffAction.IGNORE);
            case D03 -> java.util.Set.of(ReconcileDiffAction.FREEZE, ReconcileDiffAction.IGNORE);
            case D04 -> java.util.Set.of(ReconcileDiffAction.SYNC_STATUS, ReconcileDiffAction.IGNORE);
            case D05 -> java.util.Set.of(ReconcileDiffAction.FREEZE, ReconcileDiffAction.IGNORE);
            case D06 -> java.util.Set.of(ReconcileDiffAction.FREEZE, ReconcileDiffAction.IGNORE);
            case D07 -> java.util.Set.of(ReconcileDiffAction.MARK_DUPLICATE, ReconcileDiffAction.IGNORE);
        };
    }

    private void applyFix(long merchantId, ReconcileDiff diff, ReconcileDiffAction action, AuditContext context) {
        switch (action) {
            case REBUILD_ORDER -> rebuildOrder(merchantId, diff, context);
            case SYNC_STATUS -> syncStatus(diff, context);
            case MARK_DUPLICATE, FREEZE, IGNORE -> { }
            default -> throw new DomainException(ErrorCodes.PARAM_INVALID, "不支持的差异处理动作");
        }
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
            PaymentOrder order = PaymentOrder.builder()
                .outTradeNo(diff.outTradeNo())
                .merchantId(merchantId)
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
