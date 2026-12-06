package io.github.wxmc.domain.money;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.domain.common.DomainException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PercentTest {

    @Test
    @DisplayName("退款率 = 退款金额 / 交易金额，万分比 HALF_UP")
    void ratio() {
        assertThat(Percent.ratio(Money.ofCents(1), Money.ofCents(3)).basisPoints()).isEqualTo(3333);
        assertThat(Percent.ratio(Money.ofCents(1), Money.ofCents(2)).basisPoints()).isEqualTo(5000);
        assertThat(Percent.ratio(Money.ofCents(1), Money.ofCents(4)).basisPoints()).isEqualTo(2500);
        assertThat(Percent.ratio(Money.ZERO, Money.ofCents(100))).isEqualTo(Percent.ZERO);
    }

    @Test
    @DisplayName("分母为 0 时退款率按 0 处理（报表口径显式声明）")
    void zeroDenominator() {
        assertThat(Percent.ratio(Money.ofCents(10), Money.ZERO)).isEqualTo(Percent.ZERO);
    }

    @Test
    @DisplayName("展示为两位小数百分数")
    void display() {
        assertThat(Percent.ofBasisPoints(1234).toString()).isEqualTo("12.34%");
        assertThat(Percent.ofBasisPoints(6).toString()).isEqualTo("0.06%");
        assertThat(Percent.ofBasisPoints(10000).toString()).isEqualTo("100.00%");
    }

    @Test
    @DisplayName("负数百分比与越界拒绝")
    void rejectsInvalid() {
        assertThatThrownBy(() -> Percent.ofBasisPoints(-1)).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> Percent.ratio(Money.ofCents(Long.MAX_VALUE), Money.ofCents(1)))
            .isInstanceOf(DomainException.class);
    }
}
