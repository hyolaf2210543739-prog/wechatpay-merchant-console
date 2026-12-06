package io.github.wxmc.adapter.wechat.bill;

import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.reconcile.BillSummary;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 账单表头 → 字段的映射表（中英文列名兼容，未知列忽略）。
 *
 * <p><b>为什么要做别名表而不是按列序号取</b>：微信账单有中文版和英文版，且不同年份
 * 会增删列（例如新增"充值券退款金额"）。按序号取会在微信加一列之后整体错位，
 * 结果是"金额列读到了手续费"，对账全线告警而人还以为是资损。按列名匹配时，
 * 未知列自然被忽略（企划书要求"未知列忽略不报错"），微信加列不会破坏解析。</p>
 *
 * <p>别名比较时对表头做归一化（小写、去下划线、去空格、去 BOM），
 * 因此 {@code trade_time}、{@code Trade Time}、{@code tradeTime} 视为同一列。</p>
 */
final class BillColumns {

    static final List<String> TRADE_TIME = List.of("交易时间", "trade_time", "记账时间", "fund_flow_time", "支付时间");
    static final List<String> OUT_TRADE_NO = List.of("商户订单号", "out_trade_no", "商户单号");
    static final List<String> TRANSACTION_ID = List.of(
        "微信订单号", "transaction_id", "微信支付业务单号", "微信退款单号", "refund_id");
    static final List<String> OUT_REFUND_NO = List.of("商户退款单号", "out_refund_no");
    static final List<String> AMOUNT = List.of(
        "订单金额", "total_fee", "交易金额", "支付金额", "收支金额", "fund_amount", "金额");
    static final List<String> SETTLEMENT_AMOUNT = List.of(
        "应结订单金额", "settlement_total_fee", "应结金额", "结算金额");
    static final List<String> REFUND_AMOUNT = List.of("退款金额", "refund_fee", "申请退款金额", "refund_amount");
    static final List<String> FEE_AMOUNT = List.of("手续费", "fee_fee", "手续费金额", "fee", "商户手续费");
    static final List<String> TRADE_STATE = List.of("交易状态", "trade_state", "退款状态", "refund_status");

    static final List<String> SUMMARY_COUNT = List.of(
        "总交易单数", "总退款单数", "总笔数", "total_transaction_count", "total_transactions", "total_count");
    static final List<String> SUMMARY_REFUND_COUNT = List.of("总退款单数", "退款笔数", "refund_count", "total_refund_count");
    static final List<String> SUMMARY_SETTLEMENT = List.of(
        "应结订单总金额", "settlement_total_amount", "total_settlement_amount", "应结总金额", "订单总金额", "total_amount");
    static final List<String> SUMMARY_REFUND = List.of("退款总金额", "refund_total_amount", "total_refund_amount");
    static final List<String> SUMMARY_FEE = List.of("手续费总金额", "total_fee", "total_fee_amount", "手续费总额");
    static final List<String> SUMMARY_MARKERS = List.of("汇总", "总计", "合计", "summary", "total");

    private static final int SUMMARY_MIN_MATCHES = 2;

    private BillColumns() {
    }

    /** 表头归一化：去修饰、小写、去下划线/空格/连字符。 */
    static String normalize(String raw) {
        String value = BillAmounts.clean(raw).toLowerCase(Locale.ROOT);
        return value.replace("_", "").replace(" ", "").replace("-", "").replace("(", "").replace(")", "");
    }

    private static int indexOf(List<String> header, List<String> aliases) {
        for (String alias : aliases) {
            String normalizedAlias = normalize(alias);
            for (int index = 0; index < header.size(); index++) {
                if (normalizedAlias.equals(normalize(header.get(index)))) {
                    return index;
                }
            }
        }
        return -1;
    }

    /** 某张账单的列位置映射；没有的列为 {@code -1}。 */
    record ColumnMap(int tradeTime, int outTradeNo, int transactionId, int outRefundNo,
                     int amount, int settlementAmount, int refundAmount, int feeAmount, int tradeState) {

        static ColumnMap of(List<String> header) {
            return new ColumnMap(
                indexOf(header, TRADE_TIME),
                indexOf(header, OUT_TRADE_NO),
                indexOf(header, TRANSACTION_ID),
                indexOf(header, OUT_REFUND_NO),
                indexOf(header, AMOUNT),
                indexOf(header, SETTLEMENT_AMOUNT),
                indexOf(header, REFUND_AMOUNT),
                indexOf(header, FEE_AMOUNT),
                indexOf(header, TRADE_STATE));
        }

        /**
         * 关键列校验：一笔钱必须能定位到单号，否则对账无法进行。
         *
         * <p>不做这个校验的后果：列名整体改名后，所有行的单号都是 null，
         * 解析"成功"但每一行都匹配不到本地单——对账会生成上千条虚假长款。</p>
         */
        void requireIdentifiable(String billType) {
            if (outTradeNo < 0 && outRefundNo < 0 && transactionId < 0) {
                throw new BillParseException(ErrorCodes.BILL_FORMAT_INVALID,
                    "账单表头里找不到任何可用的单号列（商户订单号/微信订单号/商户退款单号）: " + billType);
            }
            if (amount < 0 && settlementAmount < 0) {
                throw new BillParseException(ErrorCodes.BILL_FORMAT_INVALID,
                    "账单表头里找不到金额列: " + billType);
            }
        }

        String text(List<String> cells, int index) {
            if (index < 0 || index >= cells.size()) {
                return null;
            }
            String value = BillAmounts.clean(cells.get(index));
            return value.isEmpty() ? null : value;
        }

        Money money(List<String> cells, int index) {
            if (index < 0 || index >= cells.size()) {
                return Money.ZERO;
            }
            return BillAmounts.parseYuanToCents(cells.get(index));
        }

        /** 与汇总行同口径的金额：优先"应结订单金额"，否则"订单金额"。 */
        Money summaryBaseAmount(List<String> cells) {
            return settlementAmount >= 0 ? money(cells, settlementAmount) : money(cells, amount);
        }
    }

    /** 是否是汇总行的表头（"总交易单数,应结订单总金额,退款总金额,..."）。 */
    static boolean isSummaryHeader(List<String> row) {
        int matches = 0;
        for (String cell : row) {
            String normalized = normalize(cell);
            if (normalized.isEmpty()) {
                continue;
            }
            if (containsAlias(SUMMARY_COUNT, normalized) || containsAlias(SUMMARY_SETTLEMENT, normalized)
                || containsAlias(SUMMARY_REFUND, normalized) || containsAlias(SUMMARY_FEE, normalized)) {
                matches++;
            }
        }
        if (matches >= SUMMARY_MIN_MATCHES) {
            return true;
        }
        String first = row.isEmpty() ? "" : normalize(row.get(0));
        return row.size() <= 2 && containsAlias(SUMMARY_MARKERS, first);
    }

    private static boolean containsAlias(List<String> aliases, String normalizedCell) {
        for (String alias : aliases) {
            if (normalize(alias).equals(normalizedCell)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 解析汇总行。
     *
     * <p>汇总行只有"笔数 + 几类总额"，缺少的字段按 0 处理：这种"缺省即 0"是安全的，
     * 因为完整性校验只依赖 {@code totalCount} 与 {@code totalAmount}，
     * 其余字段仅用于报表与告警文案。</p>
     */
    static BillSummary parseSummary(List<String> header, List<String> values) {
        Map<String, String> cells = new LinkedHashMap<>();
        for (int index = 0; index < header.size(); index++) {
            String key = normalize(header.get(index));
            if (key.isEmpty() || cells.containsKey(key)) {
                continue;
            }
            cells.put(key, index < values.size() ? values.get(index) : "");
        }
        long totalCount = firstCount(cells, SUMMARY_COUNT);
        Money totalAmount = firstMoney(cells, SUMMARY_SETTLEMENT);
        long refundCount = firstCount(cells, SUMMARY_REFUND_COUNT);
        Money refundAmount = firstMoney(cells, SUMMARY_REFUND);
        Money fee = firstMoney(cells, SUMMARY_FEE);
        return new BillSummary(totalCount, totalAmount, refundCount, refundAmount, fee);
    }

    private static long firstCount(Map<String, String> cells, List<String> aliases) {
        for (String alias : aliases) {
            String value = cells.get(normalize(alias));
            if (value != null && !value.isBlank()) {
                return BillAmounts.parseCount(value);
            }
        }
        return 0L;
    }

    private static Money firstMoney(Map<String, String> cells, List<String> aliases) {
        for (String alias : aliases) {
            String value = cells.get(normalize(alias));
            if (value != null && !value.isBlank()) {
                return BillAmounts.parseYuanToCents(value);
            }
        }
        return Money.ZERO;
    }
}
