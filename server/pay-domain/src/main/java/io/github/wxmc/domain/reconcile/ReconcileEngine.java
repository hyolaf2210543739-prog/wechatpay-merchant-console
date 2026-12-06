package io.github.wxmc.domain.reconcile;

import io.github.wxmc.domain.money.Money;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 三方比对引擎：渠道账单 ↔ 本地单据（企划书 13.2 第 5~6 步）。
 *
 * <p><b>算法选择</b>：两侧都按单号升序的流式归并（sort-merge join）。</p>
 * <ul>
 *   <li>内存只保留"当前分组"的渠道行，100 万行账单内存占用与行数无关；</li>
 *   <li>不做 {@code SELECT *} 全表加载，也不做 Java 侧 HashMap 全量对齐；</li>
 *   <li>有序性由调用方保证：本地侧走 {@code idx_out_trade_no} 游标，
 *       渠道侧先写 staging 表再 {@code ORDER BY out_trade_no} 读回。</li>
 * </ul>
 *
 * <p><b>绝不自动改单</b>：本类只产出差异，修正动作（补录/冲正/冻结）由应用层按差异码执行，
 * 并逐条留痕（企划书 13.3 原则）。</p>
 */
public final class ReconcileEngine {

    /** 渠道账单中表示"已收款"的交易状态。 */
    private static final Set<String> CHANNEL_PAID_STATES = Set.of("SUCCESS", "REFUND");

    /** 差异回调：由调用方决定落库（批量写）、告警或生成工单。 */
    @FunctionalInterface
    public interface DiffSink {
        void accept(ReconcileDiff diff);
    }

    /**
     * 比对统计。
     *
     * @param matched        两侧都存在的笔数
     * @param channelOnly    渠道有本地无（长款）
     * @param localOnly      本地有渠道无（短款）
     * @param amountMismatch 金额不符笔数
     * @param statusMismatch 状态不符笔数
     * @param duplicates     重复记录笔数
     */
    public record CompareResult(long matched, long channelOnly, long localOnly,
                                long amountMismatch, long statusMismatch, long duplicates) {

        public long totalDiffs() {
            return channelOnly + localOnly + amountMismatch + statusMismatch + duplicates;
        }

        public boolean clean() {
            return totalDiffs() == 0L;
        }
    }

    /**
     * 支付单比对。
     *
     * @param local   本地支付单快照，按 out_trade_no 升序
     * @param channel 渠道交易账单行，按 out_trade_no 升序
     * @param sink    差异输出
     */
    public CompareResult comparePayments(Iterator<LocalOrderSnapshot> local, Iterator<BillRow> channel,
                                         DiffSink sink) {
        Objects.requireNonNull(local, "local");
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(sink, "sink");
        Counters counters = new Counters();
        LocalOrderSnapshot currentLocal = nextOrNull(local);
        BillRow currentChannel = nextOrNull(channel);

        while (currentLocal != null || currentChannel != null) {
            if (currentLocal == null) {
                emitChannelOnly(sink, currentChannel);
                counters.channelOnly++;
                currentChannel = nextOrNull(channel);
                continue;
            }
            if (currentChannel == null) {
                emitLocalOnly(sink, currentLocal);
                counters.localOnly++;
                currentLocal = nextOrNull(local);
                continue;
            }
            int cmp = currentLocal.outTradeNo().compareTo(currentChannel.key());
            if (cmp < 0) {
                emitLocalOnly(sink, currentLocal);
                counters.localOnly++;
                currentLocal = nextOrNull(local);
            } else if (cmp > 0) {
                emitChannelOnly(sink, currentChannel);
                counters.channelOnly++;
                currentChannel = nextOrNull(channel);
            } else {
                ChannelGroup group = drainChannelGroup(currentChannel, channel);
                currentChannel = group.next();
                counters.record(compareMatchedGroup(currentLocal, group, sink));
                currentLocal = nextOrNull(local);
                while (currentLocal != null && group.key().equals(currentLocal.outTradeNo())) {
                    emitLocalDuplicate(sink, currentLocal, group.primary());
                    counters.duplicates++;
                    currentLocal = nextOrNull(local);
                }
            }
        }
        return counters.toResult();
    }

    /**
     * 同号分组比对：渠道重复行、金额、状态三件事各自独立产出差异。
     */
    private GroupOutcome compareMatchedGroup(LocalOrderSnapshot local, ChannelGroup group, DiffSink sink) {
        BillRow primary = group.primary();
        long duplicates = 0;
        for (int i = 1; i < group.rows().size(); i++) {
            BillRow duplicate = group.rows().get(i);
            sink.accept(ReconcileDiff.of(DiffCode.D07, group.key(), duplicate.transactionId(),
                primary.amount(), duplicate.amount(),
                "渠道账单同一单号出现多条记录（行 " + primary.lineNo() + " 与 " + duplicate.lineNo() + "）"));
            duplicates++;
        }
        ReconcileDiff amountDiff = compareAmount(local, primary);
        if (amountDiff != null) {
            sink.accept(amountDiff);
        }
        ReconcileDiff statusDiff = compareStatus(local, primary);
        if (statusDiff != null) {
            sink.accept(statusDiff);
        }
        return new GroupOutcome(amountDiff != null ? 1 : 0, statusDiff != null ? 1 : 0, duplicates);
    }

    private ChannelGroup drainChannelGroup(BillRow head, Iterator<BillRow> rest) {
        List<BillRow> rows = new ArrayList<>();
        rows.add(head);
        String key = head.key();
        BillRow next = nextOrNull(rest);
        while (next != null && key.equals(next.key())) {
            rows.add(next);
            next = nextOrNull(rest);
        }
        return new ChannelGroup(key, rows, next);
    }

    private void emitChannelOnly(DiffSink sink, BillRow row) {
        sink.accept(ReconcileDiff.of(DiffCode.D01, row.key(), row.transactionId(),
            Money.ZERO, row.amount(), "渠道有交易记录、本地无订单（第 " + row.lineNo() + " 行）"));
    }

    private void emitLocalOnly(DiffSink sink, LocalOrderSnapshot row) {
        sink.accept(ReconcileDiff.of(DiffCode.D02, row.outTradeNo(), row.transactionId(),
            row.paidAmount(), Money.ZERO, "本地订单在渠道账单中不存在"));
    }

    private void emitLocalDuplicate(DiffSink sink, LocalOrderSnapshot row, BillRow primary) {
        sink.accept(ReconcileDiff.of(DiffCode.D07, row.outTradeNo(), row.transactionId(),
            row.paidAmount(), primary.amount(), "本地订单号重复，保留最早记录"));
    }

    private static <T> T nextOrNull(Iterator<T> iterator) {
        return iterator.hasNext() ? iterator.next() : null;
    }

    private record ChannelGroup(String key, List<BillRow> rows, BillRow next) {
        BillRow primary() {
            return rows.get(0);
        }
    }

    private record GroupOutcome(long amountMismatch, long statusMismatch, long duplicates) {
    }

    /** 归并过程中的累加器（局部可变，避免长参数列表）。 */
    private static final class Counters {
        private long matched;
        private long channelOnly;
        private long localOnly;
        private long amountMismatch;
        private long statusMismatch;
        private long duplicates;

        void record(GroupOutcome outcome) {
            matched++;
            amountMismatch += outcome.amountMismatch();
            statusMismatch += outcome.statusMismatch();
            duplicates += outcome.duplicates();
        }

        CompareResult toResult() {
            return new CompareResult(matched, channelOnly, localOnly, amountMismatch, statusMismatch, duplicates);
        }
    }

    /**
     * 退款单比对：本地有退款、渠道无 → D05；渠道有退款、本地无 → D05（补录）。
     */
    public CompareResult compareRefunds(Iterator<LocalRefundSnapshot> local, Iterator<BillRow> channel,
                                        DiffSink sink) {
        Objects.requireNonNull(local, "local");
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(sink, "sink");
        long matched = 0;
        long channelOnly = 0;
        long localOnly = 0;
        long amountMismatch = 0;
        long duplicates = 0;

        LocalRefundSnapshot currentLocal = local.hasNext() ? local.next() : null;
        BillRow currentChannel = channel.hasNext() ? channel.next() : null;

        while (currentLocal != null || currentChannel != null) {
            if (currentLocal == null) {
                sink.accept(ReconcileDiff.of(DiffCode.D05, currentChannel.outTradeNo(), currentChannel.transactionId(),
                    Money.ZERO, currentChannel.refundAmount(),
                    "渠道有退款记录、本地无退款单（行 " + currentChannel.lineNo() + "，退款单号 " + currentChannel.outRefundNo() + "）"));
                channelOnly++;
                currentChannel = channel.hasNext() ? channel.next() : null;
                continue;
            }
            if (currentChannel == null) {
                sink.accept(ReconcileDiff.of(DiffCode.D05, currentLocal.outTradeNo(), null,
                    currentLocal.amount(), Money.ZERO, "本地退款单在渠道退款账单中不存在: " + currentLocal.outRefundNo()));
                localOnly++;
                currentLocal = local.hasNext() ? local.next() : null;
                continue;
            }
            int cmp = currentLocal.outRefundNo().compareTo(currentChannel.key());
            if (cmp < 0) {
                sink.accept(ReconcileDiff.of(DiffCode.D05, currentLocal.outTradeNo(), null,
                    currentLocal.amount(), Money.ZERO, "本地退款单在渠道退款账单中不存在: " + currentLocal.outRefundNo()));
                localOnly++;
                currentLocal = local.hasNext() ? local.next() : null;
            } else if (cmp > 0) {
                sink.accept(ReconcileDiff.of(DiffCode.D05, currentChannel.outTradeNo(), currentChannel.transactionId(),
                    Money.ZERO, currentChannel.refundAmount(),
                    "渠道有退款记录、本地无退款单（行 " + currentChannel.lineNo() + "）"));
                channelOnly++;
                currentChannel = channel.hasNext() ? channel.next() : null;
            } else {
                if (!currentLocal.amount().equals(currentChannel.refundAmount())) {
                    sink.accept(ReconcileDiff.of(DiffCode.D03, currentLocal.outTradeNo(), currentChannel.transactionId(),
                        currentLocal.amount(), currentChannel.refundAmount(),
                        "退款金额不一致（退款单 " + currentLocal.outRefundNo() + "）"));
                    amountMismatch++;
                } else {
                    matched++;
                }
                currentLocal = local.hasNext() ? local.next() : null;
                currentChannel = channel.hasNext() ? channel.next() : null;
            }
        }
        return new CompareResult(matched, channelOnly, localOnly, amountMismatch, 0, duplicates);
    }

    private ReconcileDiff compareAmount(LocalOrderSnapshot local, BillRow channelRow) {
        if (local.paidAmount().equals(channelRow.amount())) {
            return null;
        }
        return ReconcileDiff.of(DiffCode.D03, local.outTradeNo(), channelRow.transactionId(),
            local.paidAmount(), channelRow.amount(),
            "金额不一致：本地 " + local.paidAmount().toYuanString() + "，渠道 " + channelRow.amount().toYuanString());
    }

    private ReconcileDiff compareStatus(LocalOrderSnapshot local, BillRow channelRow) {
        boolean channelPaid = CHANNEL_PAID_STATES.contains(channelRow.tradeState());
        boolean localPaidLike = "PAID".equals(local.status())
            || "REFUNDING".equals(local.status())
            || "PARTIAL_REFUNDED".equals(local.status())
            || "REFUNDED".equals(local.status());
        if (channelPaid == localPaidLike) {
            return null;
        }
        return ReconcileDiff.of(DiffCode.D04, local.outTradeNo(), channelRow.transactionId(),
            local.paidAmount(), channelRow.amount(),
            "状态不一致：本地 " + local.status() + "，渠道 " + channelRow.tradeState());
    }

    /**
     * 账单完整性校验：文件自带汇总行 vs 解析结果（企划书 13.2 第 2 步）。
     *
     * <p>不一致意味着文件被截断或格式变更，必须整批重下，绝不能拿半份账单去生成差异工单。</p>
     */
    public Optional<ReconcileDiff> verifyBillCompleteness(BillSummary summary, long parsedCount, Money parsedAmount) {
        Objects.requireNonNull(summary, "summary");
        if (summary.matches(parsedCount, parsedAmount)) {
            return Optional.empty();
        }
        return Optional.of(ReconcileDiff.of(DiffCode.D03, "", null,
            summary.totalAmount(), parsedAmount,
            "账单汇总行与解析结果不一致：汇总 " + summary.totalCount() + " 笔/" + summary.totalAmount().toYuanString()
                + "，解析 " + parsedCount + " 笔/" + parsedAmount.toYuanString() + "，需整批重下"));
    }
}
