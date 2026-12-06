package io.github.wxmc.domain.money;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;

/**
 * 百分比值对象，同样以基点为整数单位，保证"退款率"等派生指标可复现、可对账。
 *
 * <p>报表里的比率如果各自用 double 算，同一份数据在不同页面会显示不同的小数位，
 * 财务会立刻质疑报表不可信（企划书 13.7）。这里统一：整数万分比 + HALF_UP。</p>
 */
public final class Percent {

    private static final long SCALE = 10_000L;

    public static final Percent ZERO = new Percent(0);

    private final int basisPoints;

    private Percent(int basisPoints) {
        this.basisPoints = basisPoints;
    }

    public static Percent ofBasisPoints(int basisPoints) {
        if (basisPoints < 0) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "百分比不能为负");
        }
        return new Percent(basisPoints);
    }

    /**
     * 计算 {@code numerator / denominator} 的万分比，HALF_UP。
     * 分母为 0 时返回 0（"无交易"的退款率按 0 处理，报表口径显式声明）。
     */
    public static Percent ratio(Money numerator, Money denominator) {
        if (denominator.isZero()) {
            return ZERO;
        }
        if (numerator.isNegative() || denominator.isNegative()) {
            throw new DomainException(ErrorCodes.REPORT_RANGE_INVALID, "比率不接受负数");
        }
        long scaled;
        try {
            scaled = Math.multiplyExact(numerator.cents(), SCALE);
        } catch (ArithmeticException ex) {
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "比率计算溢出");
        }
        long value = (scaled + denominator.cents() / 2) / denominator.cents();
        if (value > 100_000_000L) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "比率超出可表示范围");
        }
        return new Percent((int) value);
    }

    public int basisPoints() {
        return basisPoints;
    }

    /** 形如 {@code 12.34%}。 */
    @Override
    public String toString() {
        long whole = basisPoints / 100L;
        long fraction = basisPoints % 100L;
        return whole + "." + String.format("%02d", fraction) + "%";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Percent percent)) {
            return false;
        }
        return basisPoints == percent.basisPoints;
    }

    @Override
    public int hashCode() {
        return Integer.hashCode(basisPoints);
    }
}
