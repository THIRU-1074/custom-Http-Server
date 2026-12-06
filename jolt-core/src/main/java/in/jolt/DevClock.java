package in.jolt;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A thread-safe {@link Clock} for dev and test wiring that runs at a base clock's pace shifted by a
 * mutable offset; {@link #withZone} views share the offset.
 */
public final class DevClock extends Clock {

    private final Clock base;
    private final AtomicReference<Duration> offset;

    private DevClock(Clock base, AtomicReference<Duration> offset) {
        this.base = base;
        this.offset = offset;
    }

    /** A clock following {@link Clock#systemUTC()} until shifted. */
    public static DevClock system() {
        return of(Clock.systemUTC());
    }

    /** A clock following {@code base} until shifted; pass {@link Clock#fixed} to freeze time. */
    public static DevClock of(Clock base) {
        return new DevClock(
                Objects.requireNonNull(base, "base"), new AtomicReference<>(Duration.ZERO));
    }

    /** Moves time forward by {@code amount} (negative moves it back). */
    public DevClock advance(Duration amount) {
        Objects.requireNonNull(amount, "amount");
        offset.updateAndGet(o -> o.plus(amount));
        return this;
    }

    /** Makes {@link #instant()} return {@code now} at this moment, then keep the base pace. */
    public DevClock set(Instant now) {
        Objects.requireNonNull(now, "now");
        offset.set(Duration.between(base.instant(), now));
        return this;
    }

    /** Drops any shift so the clock matches its base again. */
    public DevClock reset() {
        offset.set(Duration.ZERO);
        return this;
    }

    /** The current shift from the base clock. */
    public Duration offset() {
        return offset.get();
    }

    @Override
    public ZoneId getZone() {
        return base.getZone();
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return new DevClock(base.withZone(zone), offset);
    }

    @Override
    public Instant instant() {
        return base.instant().plus(offset.get());
    }

    @Override
    public String toString() {
        return "DevClock[" + base + ", offset=" + offset.get() + "]";
    }
}
