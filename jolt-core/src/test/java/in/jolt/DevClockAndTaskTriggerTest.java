package in.jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DevClockAndTaskTriggerTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void advanceSetAndResetShiftTheBaseClock() {
        DevClock clock = DevClock.of(Clock.fixed(T0, ZoneOffset.UTC));
        assertEquals(T0, clock.instant());
        clock.advance(Duration.ofMinutes(15));
        assertEquals(T0.plusSeconds(900), clock.instant());
        assertEquals(Duration.ofMinutes(15), clock.offset());
        clock.advance(Duration.ofMinutes(-5));
        assertEquals(T0.plusSeconds(600), clock.instant());
        Instant target = Instant.parse("2030-06-01T12:00:00Z");
        clock.set(target);
        assertEquals(target, clock.instant());
        clock.reset();
        assertEquals(T0, clock.instant());
        assertEquals(Duration.ZERO, clock.offset());
    }

    @Test
    void zoneViewsShareTheOffset() {
        DevClock clock = DevClock.of(Clock.fixed(T0, ZoneOffset.UTC));
        Clock kolkata = clock.withZone(ZoneId.of("Asia/Kolkata"));
        clock.advance(Duration.ofHours(1));
        assertEquals(T0.plusSeconds(3600), kolkata.instant());
        assertEquals(ZoneId.of("Asia/Kolkata"), kolkata.getZone());
        assertEquals(ZoneOffset.UTC, clock.getZone());
    }

    @Test
    void systemClockFollowsWallTime() {
        DevClock clock = DevClock.system();
        Instant before = Instant.now();
        Instant now = clock.instant();
        assertFalse(now.isBefore(before.minusSeconds(1)));
        assertThrows(NullPointerException.class, () -> clock.advance(null));
        assertThrows(NullPointerException.class, () -> clock.set(null));
        assertThrows(NullPointerException.class, () -> DevClock.of(null));
    }

    @Test
    void concurrentAdvancesAreNotLost() throws Exception {
        DevClock clock = DevClock.of(Clock.fixed(T0, ZoneOffset.UTC));
        int threads = 8;
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            Thread.ofVirtual()
                    .start(
                            () -> {
                                try {
                                    go.await();
                                    for (int j = 0; j < 1000; j++) {
                                        clock.advance(Duration.ofMillis(1));
                                    }
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                } finally {
                                    done.countDown();
                                }
                            });
        }
        go.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS));
        assertEquals(Duration.ofMillis(8000), clock.offset());
    }

    @Test
    void taskNamesListRegisteredTasksSorted() {
        App app = Jolt.create();
        app.every("sweep", Duration.ofHours(1), () -> {});
        app.after("warm", Duration.ofHours(1), () -> {});
        assertEquals(List.of("sweep", "warm"), app.taskNames());
        assertEquals(List.of(), Jolt.create().taskNames());
    }

    @Test
    void runTaskRunsOnCallerThreadWithoutListening() {
        App app = Jolt.create();
        AtomicInteger runs = new AtomicInteger();
        Thread[] ranOn = new Thread[1];
        app.every(
                "sweep",
                Duration.ofHours(1),
                () -> {
                    runs.incrementAndGet();
                    ranOn[0] = Thread.currentThread();
                });
        app.runTask("sweep");
        app.runTask("sweep");
        assertEquals(2, runs.get());
        assertSame(Thread.currentThread(), ranOn[0]);
    }

    @Test
    void runTaskRejectsUnknownNamesAndRethrowsFailures() {
        App app = Jolt.create();
        app.after(
                "boom",
                Duration.ofHours(1),
                () -> {
                    throw new IllegalStateException("kaput");
                });
        IllegalArgumentException unknown =
                assertThrows(IllegalArgumentException.class, () -> app.runTask("nope"));
        assertTrue(unknown.getMessage().contains("nope"));
        IllegalStateException failed =
                assertThrows(IllegalStateException.class, () -> app.runTask("boom"));
        assertEquals("kaput", failed.getMessage());
        assertThrows(NullPointerException.class, () -> app.runTask(null));
    }

    @Test
    void runTaskRefusesWhileTheSameTaskIsRunning() throws Exception {
        App app = Jolt.create();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        app.every(
                "slow",
                Duration.ofHours(1),
                () -> {
                    entered.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
        Thread first = Thread.ofVirtual().start(() -> app.runTask("slow"));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        IllegalStateException busy =
                assertThrows(IllegalStateException.class, () -> app.runTask("slow"));
        assertTrue(busy.getMessage().contains("already running"));
        release.countDown();
        first.join(5_000);
        assertFalse(first.isAlive());
    }

    @Test
    void manualRunsAreCountedInTaskMetrics() {
        App app = Jolt.create().exposeMetrics();
        app.after(
                "boom",
                Duration.ofHours(1),
                () -> {
                    throw new IllegalStateException("x");
                });
        app.every("ok", Duration.ofHours(1), () -> {});
        app.runTask("ok");
        assertThrows(IllegalStateException.class, () -> app.runTask("boom"));
        String metrics = in.jolt.test.JoltTest.of(app).get("/_jolt/metrics").expect(200).text();
        assertTrue(metrics.contains("jolt_task_runs_total{task=\"ok\"} 1"), metrics);
        assertTrue(metrics.contains("jolt_task_failures_total{task=\"boom\"} 1"), metrics);
    }
}
