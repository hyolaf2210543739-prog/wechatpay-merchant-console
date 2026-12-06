package io.github.wxmc.application.support;

import java.time.Duration;
import java.util.List;

/**
 * 主动查单的指数退避时间表（企划书 13.1：{@code PAYING} 超 60s 查一次，指数退避至 10min）。
 *
 * <p>为什么必须退避：刚下单 1 分钟内的订单本来就是"用户还在付"，密集查单既浪费渠道配额，
 * 又会在支付高峰把自己的线程池和微信接口一起打满；而拖到 10 分钟再查又会让用户
 * 在"已付款但页面显示处理中"的状态里干等。</p>
 *
 * <p>时间表：60s、3min、7min、15min、30min，之后每 30 分钟一次，1 小时后由超时关单兜底。
 * 每个取点带 ±10s 容差（调度器是 60s 粒度，不可能精确命中）。</p>
 */
public final class CompensationBackoff {

    /** 各次查单的时间点（自建单起算）。 */
    public static final List<Duration> SCHEDULE = List.of(
        Duration.ofSeconds(60),
        Duration.ofMinutes(3),
        Duration.ofMinutes(7),
        Duration.ofMinutes(15),
        Duration.ofMinutes(30));

    /** 容差：调度粒度 60s，取 ±10s 足够覆盖抖动且不会重复命中同一档。 */
    private static final Duration TOLERANCE = Duration.ofSeconds(10);

    /** 超过该时长后每 30 分钟查一次（直到超时关单）。 */
    private static final Duration LONG_TAIL = Duration.ofMinutes(30);
    private static final Duration LONG_TAIL_INTERVAL = Duration.ofMinutes(30);

    private CompensationBackoff() {
    }

    /**
     * 是否到了该查单的时刻。
     *
     * @param elapsedSinceCreated 订单创建至今的时长
     */
    public static boolean due(Duration elapsedSinceCreated) {
        if (elapsedSinceCreated.isNegative()) {
            return false;
        }
        for (Duration point : SCHEDULE) {
            if (within(elapsedSinceCreated, point)) {
                return true;
            }
        }
        if (elapsedSinceCreated.compareTo(LONG_TAIL) > 0) {
            long minutes = elapsedSinceCreated.toMinutes();
            long interval = LONG_TAIL_INTERVAL.toMinutes();
            return within(elapsedSinceCreated, Duration.ofMinutes(minutes / interval * interval));
        }
        return false;
    }

    private static boolean within(Duration actual, Duration point) {
        return actual.compareTo(point) >= 0 && actual.minus(point).compareTo(TOLERANCE) <= 0;
    }
}
