package io.github.wxmc.adapter.wechat.bill;

import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Money;
import java.util.regex.Pattern;

/**
 * 账单里的"元"字符串 → 分（整数）的严格转换。
 *
 * <p><b>为什么不用 {@code Double.parseDouble} / {@code BigDecimal(double)}</b>：
 * 账单金额是十进制小数，浮点表示会引入 {@code 0.1 + 0.2 = 0.30000000000000004} 这类误差；
 * 对账要的是"一分不差"，任何浮点参与都会让"差额 > 0.01 元告警"这条规则变成随机触发。
 * 因此这里用字符串直接切整数位与小数位，全程 {@code long}（企划书 5.3 第 2 条）。</p>
 *
 * <p>与 {@code domain} 的 {@code Money.ofYuan} 的区别：账单里会出现负数（资金账单的支出）、
 * 前导反引号（防 Excel 公式注入）、以及 {@code +} 号，这些都属于账单格式而非领域金额规则，
 * 所以放在适配层处理，处理完仍返回 domain 的 {@link Money}。</p>
 */
public final class BillAmounts {

    /** 最多 15 位整数 + 最多 2 位小数；显式拒绝科学计数法。 */
    private static final Pattern YUAN_PATTERN = Pattern.compile("^[+-]?\\d{1,15}(\\.\\d{1,2})?$");
    private static final Pattern COUNT_PATTERN = Pattern.compile("^\\d{1,18}$");
    private static final long CENTS_PER_YUAN = 100L;

    private BillAmounts() {
    }

    /**
     * 解析"元"字符串为 {@link Money}（分）。
     *
     * <p>空值按 0 处理：微信账单在没有退款/没有手续费时会留空而不是写 {@code 0.00}，
     * 这属于格式约定而不是错误；但<b>写错的金额</b>（三位小数、指数形式、货币符号）
     * 一律抛异常，绝不猜。</p>
     */
    public static Money parseYuanToCents(String raw) {
        String value = clean(raw);
        if (value.isEmpty()) {
            return Money.ZERO;
        }
        String normalized = value.endsWith("元") ? value.substring(0, value.length() - 1).trim() : value;
        if (!YUAN_PATTERN.matcher(normalized).matches()) {
            throw new BillParseException(ErrorCodes.BILL_FORMAT_INVALID, "金额格式非法: " + raw);
        }
        boolean negative = normalized.charAt(0) == '-';
        String digits = normalized.charAt(0) == '-' || normalized.charAt(0) == '+'
            ? normalized.substring(1) : normalized;
        int dot = digits.indexOf('.');
        String integerPart = dot < 0 ? digits : digits.substring(0, dot);
        String fractionPart = dot < 0 ? "" : digits.substring(dot + 1);
        String paddedFraction = (fractionPart + "00").substring(0, 2);
        try {
            long whole = Math.multiplyExact(Long.parseLong(integerPart), CENTS_PER_YUAN);
            long cents = Math.addExact(whole, Long.parseLong(paddedFraction));
            return Money.ofCents(negative ? -cents : cents);
        } catch (ArithmeticException | NumberFormatException ex) {
            throw new BillParseException(ErrorCodes.BILL_FORMAT_INVALID, "金额超出可解析范围: " + raw, 0, ex);
        }
    }

    /** 解析笔数（汇总行的"总交易单数"）。 */
    public static long parseCount(String raw) {
        String value = clean(raw);
        if (value.isEmpty()) {
            return 0L;
        }
        if (!COUNT_PATTERN.matcher(value).matches()) {
            throw new BillParseException(ErrorCodes.BILL_FORMAT_INVALID, "笔数格式非法: " + raw);
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            throw new BillParseException(ErrorCodes.BILL_FORMAT_INVALID, "笔数超出范围: " + raw, 0, ex);
        }
    }

    /** 去掉 BOM、反引号、引号、空白；这些是账单的"展示层修饰"，不是数据。 */
    static String clean(String raw) {
        if (raw == null) {
            return "";
        }
        String value = raw.replace("\uFEFF", "").trim();
        while (!value.isEmpty() && (value.charAt(0) == '`' || value.charAt(0) == '\'' || value.charAt(0) == '=')) {
            value = value.substring(1);
        }
        if (value.length() >= 2 && value.charAt(0) == '"' && value.charAt(value.length() - 1) == '"') {
            value = value.substring(1, value.length() - 1);
        }
        return value.replace("\u00A0", " ").trim();
    }
}
