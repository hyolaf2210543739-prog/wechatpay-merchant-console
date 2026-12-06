package io.github.wxmc.domain.money;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.util.Collection;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 金额值对象：内部只保存「分」（{@code long}），全链路禁止浮点（企划书 5.3 第 2 条）。
 *
 * <p>为什么不是 BigDecimal：
 * 支付金额的最小单位是分，微信 APIv3 的下单/退款字段同样是整数分。
 * 用 long 承载可以让"累加、比对、入库"三处语义完全一致，
 * 不存在 scale 不一致导致的"差一分"事故；需要展示时只在边界做整数除法。</p>
 *
 * <p>不变式：</p>
 * <ul>
 *   <li>交易金额 ∈ [0, 100 万元]，由 {@link #ofAmount(long)} 守住；</li>
 *   <li>累加/汇总允许更大范围，用 {@link #ofCents(long)}；</li>
 *   <li>任何溢出都抛 {@link DomainException}，绝不静默回绕。</li>
 * </ul>
 */
public final class Money implements Comparable<Money> {

    /** 单笔金额上限：100 万元（企划书 11.7 参数校验）。 */
    public static final long MAX_TRANSACTION_CENTS = 100_000_000L;

    /** 分 → 元的除数。 */
    private static final long CENTS_PER_YUAN = 100L;

    private static final Pattern YUAN_PATTERN = Pattern.compile("^(0|[1-9][0-9]{0,15})(\\.[0-9]{1,2})?$");

    public static final Money ZERO = new Money(0L);

    private final long cents;

    private Money(long cents) {
        this.cents = cents;
    }

    /**
     * 以「分」构造，不做上下限校验，用于累计值、汇总值、差值。
     */
    public static Money ofCents(long cents) {
        return new Money(cents);
    }

    /**
     * 以「分」构造交易金额，必须落在 [0, 100 万元] 区间。
     */
    public static Money ofAmount(long cents) {
        if (cents < 0) {
            throw new DomainException(ErrorCodes.ORDER_AMOUNT_INVALID, "金额不能为负数");
        }
        if (cents > MAX_TRANSACTION_CENTS) {
            throw new DomainException(ErrorCodes.ORDER_AMOUNT_INVALID, "单笔金额超过上限 100 万元");
        }
        return new Money(cents);
    }

    /**
     * 严格解析"元"字符串（最多两位小数），例如 {@code "0.01"}、{@code "1234.5"}。
     * 拒绝科学计数法、拒绝对 {@code 1.005} 这类三位小数做静默四舍五入。
     */
    public static Money ofYuan(String yuan) {
        Objects.requireNonNull(yuan, "yuan");
        String trimmed = yuan.trim();
        var matcher = YUAN_PATTERN.matcher(trimmed);
        if (!matcher.matches()) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "金额格式不合法: " + trimmed);
        }
        String integerPart = matcher.group(1);
        String fractionPart = matcher.group(2) == null ? "" : matcher.group(2).substring(1);
        String padded = (fractionPart + "00").substring(0, 2);
        long whole;
        try {
            whole = Long.parseLong(integerPart) * CENTS_PER_YUAN;
        } catch (NumberFormatException ex) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "金额超出可解析范围: " + trimmed);
        }
        return new Money(Math.addExact(whole, Long.parseLong(padded)));
    }

    public long cents() {
        return cents;
    }

    public static Money sum(Collection<Money> items) {
        long total = 0L;
        for (Money item : items) {
            total = Math.addExact(total, item.cents);
        }
        return new Money(total);
    }

    public Money plus(Money other) {
        Objects.requireNonNull(other, "other");
        try {
            return new Money(Math.addExact(this.cents, other.cents));
        } catch (ArithmeticException ex) {
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "金额累加溢出");
        }
    }

    public Money minus(Money other) {
        Objects.requireNonNull(other, "other");
        try {
            return new Money(Math.subtractExact(this.cents, other.cents));
        } catch (ArithmeticException ex) {
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "金额相减溢出");
        }
    }

    public Money times(long factor) {
        try {
            return new Money(Math.multiplyExact(this.cents, factor));
        } catch (ArithmeticException ex) {
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "金额乘法溢出");
        }
    }

    public Money negate() {
        try {
            return new Money(Math.negateExact(this.cents));
        } catch (ArithmeticException ex) {
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "金额取反溢出");
        }
    }

    public Money abs() {
        return cents < 0 ? negate() : this;
    }

    public boolean isZero() {
        return cents == 0L;
    }

    public boolean isPositive() {
        return cents > 0L;
    }

    public boolean isNegative() {
        return cents < 0L;
    }

    public boolean isGreaterThan(Money other) {
        return compareTo(other) > 0;
    }

    public boolean isLessThan(Money other) {
        return compareTo(other) < 0;
    }

    /** 元的小数展示，恒定两位：{@code 123456 → "1234.56"}。 */
    public String toYuanString() {
        long absValue = Math.abs(cents);
        String sign = cents < 0 ? "-" : "";
        return sign + (absValue / CENTS_PER_YUAN) + "." + String.format("%02d", absValue % CENTS_PER_YUAN);
    }

    @Override
    public int compareTo(Money other) {
        return Long.compare(this.cents, other.cents);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Money money)) {
            return false;
        }
        return cents == money.cents;
    }

    @Override
    public int hashCode() {
        return Long.hashCode(cents);
    }

    @Override
    public String toString() {
        return "CNY " + toYuanString();
    }
}
