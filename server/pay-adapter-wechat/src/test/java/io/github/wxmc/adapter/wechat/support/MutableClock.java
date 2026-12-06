package io.github.wxmc.adapter.wechat.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * 可手工推进的时钟（测试专用）。
 *
 * <p>证书过期、token 提前刷新、刷新节流这些逻辑都与时间强相关，
 * 用真实时间测就只能 {@code Thread.sleep}——既慢又不稳定。这里用可控时钟，
 * 让"30 天后证书到期"这种场景在毫秒内可测。</p>
 */
public final class MutableClock extends Clock {

    private Instant instant;
    private final ZoneId zone;

    public MutableClock(Instant instant) {
        this(instant, ZoneOffset.UTC);
    }

    public MutableClock(Instant instant, ZoneId zone) {
        this.instant = instant;
        this.zone = zone;
    }

    public static MutableClock at(String isoInstant) {
        return new MutableClock(Instant.parse(isoInstant));
    }

    public void advance(Duration duration) {
        this.instant = this.instant.plus(duration);
    }

    public void set(Instant value) {
        this.instant = value;
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return new MutableClock(instant, zone);
    }

    @Override
    public Instant instant() {
        return instant;
    }
}
