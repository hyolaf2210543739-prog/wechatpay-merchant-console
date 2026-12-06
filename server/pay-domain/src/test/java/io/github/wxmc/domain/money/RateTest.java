package io.github.wxmc.domain.money;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.domain.common.DomainException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RateTest {

    @Test
    @DisplayName("费率区间 0~10000bp，越界拒绝")
    void bounds() {
        assertThat(Rate.ofBasisPoints(60).basisPoints()).isEqualTo(60);
        assertThat(Rate.ofBasisPoints(10000).basisPoints()).isEqualTo(10000);
        assertThatThrownBy(() -> Rate.ofBasisPoints(-1)).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> Rate.ofBasisPoints(10001)).isInstanceOf(DomainException.class);
    }

    @Test
    @DisplayName("百分数文本转基点：0.6% → 60bp，支持两位小数")
    void parsePercent() {
        assertThat(Rate.ofPercent("0.6").basisPoints()).isEqualTo(60);
        assertThat(Rate.ofPercent("0.06").basisPoints()).isEqualTo(6);
        assertThat(Rate.ofPercent("6").basisPoints()).isEqualTo(600);
        assertThat(Rate.ofPercent("100").basisPoints()).isEqualTo(10000);
        assertThat(Rate.ofPercent("0").basisPoints()).isZero();
        assertThatThrownBy(() -> Rate.ofPercent("100.01")).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> Rate.ofPercent("abc")).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> Rate.ofPercent("0.001")).isInstanceOf(DomainException.class);
    }

    @Test
    @DisplayName("手续费逐笔四舍五入（HALF_UP），绝不出现浮点误差")
    void feeRounding() {
        Rate rate = Rate.ofPercent("0.6");
        assertThat(rate.feeFor(Money.ofCents(100)).cents()).isEqualTo(1L);          // 0.6 分 → 1 分
        assertThat(rate.feeFor(Money.ofCents(99)).cents()).isEqualTo(1L);          // 0.594 分 → 1 分
        assertThat(rate.feeFor(Money.ofCents(10000)).cents()).isEqualTo(60L);       // 100 元 → 0.60 元
        assertThat(rate.feeFor(Money.ofCents(1)).cents()).isZero();
        assertThat(rate.feeFor(Money.ofCents(84)).cents()).isEqualTo(1L);           // 0.504 → 1
        assertThat(rate.feeFor(Money.ofCents(83)).cents()).isZero();                // 0.498 → 0
    }

    @Test
    @DisplayName("逐笔手续费求和 ≠ 总额乘费率：这正是 D06 的来源，必须按逐笔")
    void perTransactionFeeDiffersFromTotalRate() {
        Rate rate = Rate.ofPercent("0.6");
        Money feePerTransaction = Money.ZERO;
        for (int i = 0; i < 100; i++) {
            feePerTransaction = feePerTransaction.plus(rate.feeFor(Money.ofCents(1)));
        }
        Money feeOnTotal = rate.feeFor(Money.ofCents(100));
        assertThat(feePerTransaction.cents()).isZero();
        assertThat(feeOnTotal.cents()).isEqualTo(1L);
    }

    @Test
    @DisplayName("费率展示为百分数")
    void display() {
        assertThat(Rate.ofBasisPoints(60).toPercentString()).isEqualTo("0.60%");
        assertThat(Rate.ofBasisPoints(6000).toPercentString()).isEqualTo("60.00%");
        assertThat(Rate.ofBasisPoints(6).toPercentString()).isEqualTo("0.06%");
    }
}
