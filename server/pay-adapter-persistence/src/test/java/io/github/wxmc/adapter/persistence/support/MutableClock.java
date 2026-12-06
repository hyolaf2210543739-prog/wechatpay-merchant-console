package io.github.wxmc.adapter.persistence.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * 可推进的测试时钟：用于验证 TTL / 可见性超时 / 固定窗口计数这类"时间会走"的语义。
 *
 * <p>用真实的 {@code Thread.sleep} 去等 TTL 会让测试变慢且偶发失败；
 * 把时间变成可控输入，才能既快又稳定地断言"过期之后行为如何"。</p>
 */
public final class MutableClock extends Clock {

    private Instant instant;
    private final ZoneId zone;

    public MutableClock(Instant start) {
        this(start, ZoneOffset.UTC);
    }

    private MutableClock(Instant start, ZoneId zone) {
        this.instant = start;
        this.zone = zone;
    }

    public MutableClock advance(Duration duration) {
        this.instant = instant.plus(duration);
        return this;
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId newZone) {
        return new MutableClock(instant, newZone);
    }

    @Override
    public Instant instant() {
        return instant;
    }
}
