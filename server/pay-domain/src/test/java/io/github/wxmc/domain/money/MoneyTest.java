package io.github.wxmc.domain.money;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class MoneyTest {

    @Test
    @DisplayName("以元解析：拒绝科学计数法、三位小数与空串")
    void parseYuanStrictly() {
        assertThat(Money.ofYuan("0.01").cents()).isEqualTo(1L);
        assertThat(Money.ofYuan("1234.5").cents()).isEqualTo(123450L);
        assertThat(Money.ofYuan("1234.56").cents()).isEqualTo(123456L);
        assertThat(Money.ofYuan("0").cents()).isZero();

        assertThatThrownBy(() -> Money.ofYuan("1.005")).isInstanceOf(DomainException.class)
            .hasMessageContaining("金额格式");
        assertThatThrownBy(() -> Money.ofYuan("1e3")).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> Money.ofYuan("")).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> Money.ofYuan("-1.00")).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> Money.ofYuan("1,000.00")).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> Money.ofYuan("01.00")).isInstanceOf(DomainException.class);
    }

    @Test
    @DisplayName("交易金额必须在 [0, 100万元]，超限抛 30004")
    void enforceTransactionBounds() {
        assertThat(Money.ofAmount(Money.MAX_TRANSACTION_CENTS).cents()).isEqualTo(Money.MAX_TRANSACTION_CENTS);
        assertThatThrownBy(() -> Money.ofAmount(-1)).isInstanceOf(DomainException.class)
            .extracting(ex -> ((DomainException) ex).code()).isEqualTo(ErrorCodes.ORDER_AMOUNT_INVALID);
        assertThatThrownBy(() -> Money.ofAmount(Money.MAX_TRANSACTION_CENTS + 1))
            .isInstanceOf(DomainException.class);
    }

    @Test
    @DisplayName("加、减、乘、取反均做溢出检查")
    void arithmeticGuardsOverflow() {
        assertThat(Money.ofCents(100).plus(Money.ofCents(50)).cents()).isEqualTo(150L);
        assertThat(Money.ofCents(100).minus(Money.ofCents(150)).cents()).isEqualTo(-50L);
        assertThat(Money.ofCents(100).times(3).cents()).isEqualTo(300L);
        assertThat(Money.ofCents(-5).abs().cents()).isEqualTo(5L);
        assertThat(Money.ofCents(5).negate().cents()).isEqualTo(-5L);

        assertThatThrownBy(() -> Money.ofCents(Long.MAX_VALUE).plus(Money.ofCents(1)))
            .isInstanceOf(DomainException.class).hasMessageContaining("溢出");
        assertThatThrownBy(() -> Money.ofCents(Long.MIN_VALUE).minus(Money.ofCents(1)))
            .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> Money.ofCents(Long.MAX_VALUE).times(2))
            .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> Money.ofCents(Long.MIN_VALUE).negate())
            .isInstanceOf(DomainException.class);
    }

    @Test
    @DisplayName("汇总与展示：分转元恒两位小数")
    void sumsAndFormats() {
        Money total = Money.sum(List.of(Money.ofCents(1), Money.ofCents(999), Money.ofCents(10000)));
        assertThat(total.cents()).isEqualTo(11000L);
        assertThat(total.toYuanString()).isEqualTo("110.00");
        assertThat(Money.ofCents(1).toYuanString()).isEqualTo("0.01");
        assertThat(Money.ofCents(-250).toYuanString()).isEqualTo("-2.50");
        assertThat(Money.ofCents(1000001).toYuanString()).isEqualTo("10000.01");
        assertThat(total.toString()).isEqualTo("CNY 110.00");
    }

    @Test
    @DisplayName("值语义：equals / hashCode / compareTo 只依赖分值")
    void valueSemantics() {
        assertThat(Money.ofCents(7)).isEqualTo(Money.ofCents(7)).hasSameHashCodeAs(Money.ofCents(7));
        assertThat(Money.ofCents(7)).isNotEqualTo(Money.ofCents(8));
        assertThat(Money.ofCents(7)).isLessThan(Money.ofCents(8));
        assertThat(Money.ofCents(9).isGreaterThan(Money.ofCents(8))).isTrue();
        assertThat(Money.ZERO.isZero()).isTrue();
        assertThat(Money.ofCents(-1).isNegative()).isTrue();
        assertThat(Money.ofCents(1).isPositive()).isTrue();
    }
}
