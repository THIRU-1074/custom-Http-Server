package in.jolt;

import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.function.Function;

/** Immutable configuration for {@link AsyncAction} endpoints. */
public final class AsyncActionOptions {

    private final ActionStore store;
    private final int maxRunning;
    private final int maxRetained;
    private final Duration ttl;
    private final Function<Request, String> owner;
    private final Clock clock;
    private final int replayEvents;

    private AsyncActionOptions(
            ActionStore store,
            int maxRunning,
            int maxRetained,
            Duration ttl,
            Function<Request, String> owner,
            Clock clock,
            int replayEvents) {
        this.store = store;
        this.maxRunning = maxRunning;
        this.maxRetained = maxRetained;
        this.ttl = ttl;
        this.owner = owner;
        this.clock = clock;
        this.replayEvents = replayEvents;
    }

    /**
     * Default options: in-memory store, 64 max running, 1000 retained, 15m TTL, 64 replay events.
     */
    public static AsyncActionOptions defaults() {
        return new AsyncActionOptions(
                ActionStore.inMemory(),
                64,
                1000,
                Duration.ofMinutes(15),
                null,
                Clock.systemUTC(),
                64);
    }

    public AsyncActionOptions store(ActionStore store) {
        Objects.requireNonNull(store, "store");
        return new AsyncActionOptions(
                store, maxRunning, maxRetained, ttl, owner, clock, replayEvents);
    }

    public AsyncActionOptions maxRunning(int maxRunning) {
        if (maxRunning <= 0) {
            throw new IllegalArgumentException("maxRunning must be positive");
        }
        return new AsyncActionOptions(
                store, maxRunning, maxRetained, ttl, owner, clock, replayEvents);
    }

    public AsyncActionOptions maxRetained(int maxRetained) {
        if (maxRetained <= 0) {
            throw new IllegalArgumentException("maxRetained must be positive");
        }
        return new AsyncActionOptions(
                store, maxRunning, maxRetained, ttl, owner, clock, replayEvents);
    }

    public AsyncActionOptions ttl(Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        return new AsyncActionOptions(
                store, maxRunning, maxRetained, ttl, owner, clock, replayEvents);
    }

    public AsyncActionOptions owner(Function<Request, String> owner) {
        return new AsyncActionOptions(
                store, maxRunning, maxRetained, ttl, owner, clock, replayEvents);
    }

    public AsyncActionOptions clock(Clock clock) {
        Objects.requireNonNull(clock, "clock");
        return new AsyncActionOptions(
                store, maxRunning, maxRetained, ttl, owner, clock, replayEvents);
    }

    public AsyncActionOptions replayEvents(int replayEvents) {
        if (replayEvents < 0) {
            throw new IllegalArgumentException("replayEvents must not be negative");
        }
        return new AsyncActionOptions(
                store, maxRunning, maxRetained, ttl, owner, clock, replayEvents);
    }

    public ActionStore store() {
        return store;
    }

    public int maxRunning() {
        return maxRunning;
    }

    public int maxRetained() {
        return maxRetained;
    }

    public Duration ttl() {
        return ttl;
    }

    public Function<Request, String> owner() {
        return owner;
    }

    public Clock clock() {
        return clock;
    }

    public int replayEvents() {
        return replayEvents;
    }
}
