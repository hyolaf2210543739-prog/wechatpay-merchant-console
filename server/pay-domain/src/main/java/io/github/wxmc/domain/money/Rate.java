package io.github.wxmc.domain.money;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.util.Objects;

/**
 * 费率值对象，以「基点」（万分之一，1bp = 0.01%）为整数单位存储。
 *
 * <p>用整数承载费率的理由与金额一致：费率参与的是资金计算，
 * {@code 0.006} 这种 double 在累加 10 万笔后必然产生对不上的手续费，
 * 而手续费对不上就是对账差异 D06。</p>
 *
 * <p>手续费口径（企划书 13.7）：<b>按商户费率逐笔计算后求和，不用总额乘费率。</b>
 * 本类只提供"单笔"计算，逐笔求和由调用方（{@link Money#sum}）完成。</p>
 */
public final class Rate {

    /** 100%，即万分之 10000。 */
    public static final int FULL_BASIS_POINTS = 10_000;

    /** 四舍五入所需的半个单位。 */
    private static final long HALF = 5_000L;

    /** 百分数文本：整数部分 0~100，可选 1~2 位小数。 */
    private static final java.util.regex.Pattern PERCENT_PATTERN =
        java.util.regex.Pattern.compile("^(0|[1-9][0-9]{0,2})(\\.[0-9]{1,2})?$");

    public static final Rate ZERO = new Rate(0);

    private final int basisPoints;

    private Rate(int basisPoints) {
        this.basisPoints = basisPoints;
    }

    public static Rate ofBasisPoints(int basisPoints) {
        if (basisPoints < 0 || basisPoints > FULL_BASIS_POINTS) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "费率必须在 0~10000 基点之间");
        }
        return new Rate(basisPoints);
    }

    /**
     * 按"百分之几"构造，例如 {@code ofPercent("0.6")} → 60bp。
     *
     * <p>百分数最多两位小数，因此"百分数 × 100 = 基点"永远不会丢失精度：</p>
     * <pre>0.6%  → 60bp；0.06% → 6bp；6% → 600bp；100% → 10000bp</pre>
     */
    public static Rate ofPercent(String percent) {
        Objects.requireNonNull(percent, "percent");
        String trimmed = percent.trim();
        var matcher = PERCENT_PATTERN.matcher(trimmed);
        if (!matcher.matches()) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "费率格式不合法: " + trimmed);
        }
        long whole = Long.parseLong(matcher.group(1));
        String fraction = matcher.group(2) == null ? "" : matcher.group(2).substring(1);
        String padded = (fraction + "00").substring(0, 2);
        long bp = whole * 100L + Long.parseLong(padded);
        if (bp > FULL_BASIS_POINTS) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "费率不能超过 100%");
        }
        return ofBasisPoints((int) bp);
    }

    public int basisPoints() {
        return basisPoints;
    }

    /**
     * 计算单笔手续费，整数分，四舍五入（HALF_UP）。
     *
     * <p>推导：{@code fee = round(cents * bp / 10000)}，
     * 对非负整数而言等价于 {@code (cents * bp + 5000) / 10000}。</p>
     */
    public Money feeFor(Money amount) {
        Objects.requireNonNull(amount, "amount");
        long product;
        try {
            product = Math.multiplyExact(amount.cents(), (long) basisPoints);
        } catch (ArithmeticException ex) {
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "手续费计算溢出");
        }
        return Money.ofCents(Math.floorDiv(product + HALF, (long) FULL_BASIS_POINTS));
    }

    public String toPercentString() {
        return Percent.ofBasisPoints(basisPoints).toString();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Rate rate)) {
            return false;
        }
        return basisPoints == rate.basisPoints;
    }

    @Override
    public int hashCode() {
        return Integer.hashCode(basisPoints);
    }

    @Override
    public String toString() {
        return toPercentString();
    }
}
