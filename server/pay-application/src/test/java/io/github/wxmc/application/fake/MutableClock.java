package io.github.wxmc.application.fake;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;

/**
 * 可拨动的测试时钟：风控的 22:00–08:00 边界、令牌过期、对账日切都依赖它。
 */
public final class MutableClock extends Clock {

    private final ZoneId zone;
    private Instant now;

    public MutableClock(Instant now) {
        this(now, ZoneId.of("Asia/Shanghai"));
    }

    public MutableClock(Instant now, ZoneId zone) {
        this.now = now;
        this.zone = zone;
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId newZone) {
        return new MutableClock(now, newZone);
    }

    @Override
    public Instant instant() {
        return now;
    }

    public void set(Instant value) {
        this.now = value;
    }

    public void advance(Duration duration) {
        this.now = now.plus(duration);
    }
}
