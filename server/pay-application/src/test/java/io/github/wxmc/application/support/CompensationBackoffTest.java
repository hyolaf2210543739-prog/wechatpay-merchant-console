package io.github.wxmc.application.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 主动查单的退避时间表（企划书 13.1：PAYING 超 60s 查一次，指数退避）。
 *
 * <p>为什么必须退避：刚下单 1 分钟内的订单本来就是"用户还在付"，密集查单既浪费渠道配额，
 * 又会在支付高峰把自己的线程池和微信接口一起打满。</p>
 *
 * <p>取点：60s / 3m / 7m / 15m / 30m，之后按 30 分钟网格（60m、90m…），每档带 ±10s 容差。</p>
 */
class CompensationBackoffTest {

    @Test
    @DisplayName("第一个取点 60 秒：59 秒不查，60 秒查")
    void firstPointIsSixtySeconds() {
        assertThat(CompensationBackoff.due(Duration.ofSeconds(59)))
            .as("刚下单 1 分钟内是“用户还在付”，不该打渠道").isFalse();
        assertThat(CompensationBackoff.due(Duration.ofSeconds(60))).isTrue();
    }

    @Test
    @DisplayName("容差 ±10 秒：70 秒仍是第一个取点，71 秒就落到取点之外")
    void toleranceIsTenSeconds() {
        assertThat(CompensationBackoff.due(Duration.ofSeconds(70))).isTrue();
        assertThat(CompensationBackoff.due(Duration.ofSeconds(71))).isFalse();
        assertThat(CompensationBackoff.due(Duration.ofSeconds(170)))
            .as("2m50s 还没到 3 分钟取点").isFalse();
    }

    @Test
    @DisplayName("第二个取点 3 分钟：120 秒不查，180 秒查")
    void thirdMinutePoint() {
        assertThat(CompensationBackoff.due(Duration.ofSeconds(120))).isFalse();
        assertThat(CompensationBackoff.due(Duration.ofSeconds(180))).isTrue();
    }

    @Test
    @DisplayName("完整取点序列 60s / 3m / 7m / 15m / 30m 全部命中，中间空档一律跳过")
    void everyScheduledPointIsDue() {
        for (Duration point : CompensationBackoff.SCHEDULE) {
            assertThat(CompensationBackoff.due(point)).as("取点 %s 必须查单", point).isTrue();
        }
        assertThat(CompensationBackoff.SCHEDULE).containsExactly(Duration.ofSeconds(60),
            Duration.ofMinutes(3), Duration.ofMinutes(7), Duration.ofMinutes(15), Duration.ofMinutes(30));
        assertThat(CompensationBackoff.due(Duration.ofSeconds(240))).as("4 分钟不是取点").isFalse();
        assertThat(CompensationBackoff.due(Duration.ofMinutes(10))).as("10 分钟不是取点").isFalse();
        assertThat(CompensationBackoff.due(Duration.ofMinutes(20))).as("20 分钟不是取点").isFalse();
    }

    @Test
    @DisplayName("长尾：30 分钟后按 30 分钟网格查（60m、90m…），45m 这种半格不在取点上")
    void longTailFollowsThirtyMinuteGrid() {
        assertThat(CompensationBackoff.due(Duration.ofMinutes(31))).isFalse();
        assertThat(CompensationBackoff.due(Duration.ofMinutes(60))).as("60 分钟在网格上").isTrue();
        // 网格 = floor(分钟数 / 30) * 30，因此 45 分钟既不等于 30 也不是 60 → 不查
        assertThat(CompensationBackoff.due(Duration.ofMinutes(45))).isFalse();
        assertThat(CompensationBackoff.due(Duration.ofMinutes(90))).isTrue();
    }

    @Test
    @DisplayName("时钟回拨（负的 elapsed）一律不查，避免把未来时间的单当成卡单刷")
    void negativeElapsedIsNeverDue() {
        assertThat(CompensationBackoff.due(Duration.ofSeconds(-1))).isFalse();
        assertThat(CompensationBackoff.due(Duration.ofMinutes(-5))).isFalse();
    }
}
