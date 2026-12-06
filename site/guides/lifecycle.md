# Lifecycle and scheduled tasks

A Jolt app has a start, a running phase and an orderly stop. You hook into each phase with `onStart`, `onDraining` and `onStop`, run background work with `every` and `after`, and shut down cleanly on SIGTERM with `closeOnShutdown()`.

Register all hooks and tasks **before** `listen()`. Registering later throws `IllegalStateException`.

## Minimal example

```java
import in.jolt.App;
import in.jolt.Jolt;
import java.time.Duration;

public class Main {
    public static void main(String[] args) {
        App app = Jolt.create();

        app.onStart(() -> System.out.println("warming up"));
        app.every("cleanup", Duration.ofMinutes(5), () -> System.out.println("cleaning"));
        app.onStop(() -> System.out.println("bye"));

        app.get("/", (req, res) -> res.text("ok"));
        app.listen(8080).closeOnShutdown();
    }
}
```

Press Ctrl+C: the JVM shutdown hook closes the server and prints `bye`.

## Starting

`app.listen(port)` binds the port on the configured bind address (default `127.0.0.1`; `0` picks a free port) and returns a `Server` immediately. Use `server.port()` to read the bound port. `listen` throws `IllegalStateException` if the app is already listening.

`app.onStart(Runnable)` hooks run in registration order before the socket is bound, so you can open connection pools or run migrations first. If one throws, `listen` is aborted with `IllegalStateException("onStart hook failed, listen aborted")`, the cause is attached, and the stop hooks of everything that already started run for cleanup.

`app.lifecycle(start, stop)` registers a pair: `start` runs at startup, `stop` at shutdown, and if a later start hook fails, `stop` only runs when its own `start` completed. Use it for resources that must be closed:

```java
Db db = Db.open("jdbc:sqlite:app.db");
app.lifecycle(() -> Migrations.run(db, java.nio.file.Path.of("db/migrations")), db::close);
```

(Features register the same hooks through their `FeatureContext`; see [Features and capabilities](features.md).)

## Graceful shutdown

`server.close()` stops the server in a fixed order:

1. Stop accepting new connections, and close idle keep-alive connections.
2. Run `onDraining` hooks, in **reverse** registration order.
3. Wait up to 5 seconds for in-flight requests to finish, then drop what is left.
4. Run `onStop` hooks (and stop scheduled tasks), in **reverse** registration order.

```mermaid
flowchart LR
    A[SIGTERM or close] --> B[Stop accepting]
    B --> C[onDraining hooks]
    C --> D[Drain in-flight, up to 5 s]
    D --> E[onStop hooks and tasks]
```

Use `onDraining` for work that must happen **while** requests are still finishing, most importantly closing long-lived streams. SSE and WebSocket handlers do not return by themselves, so they would otherwise hold the drain until the 5 second limit:

```java
Hub<String> hub = Hub.create();
app.onDraining(hub::closeAll);
app.onStop(() -> System.out.println("drained"));
```

Use `onStop` for releasing resources after no request can use them: closing a database pool, flushing a queue. A hook that throws is logged and the remaining hooks still run. `close()` is safe to call more than once; later callers wait for the first to finish.

`server.closeOnShutdown()` registers a JVM shutdown hook that calls `close()`, so SIGTERM and Ctrl+C (and `System.exit`) drain cleanly. Calling it twice has no effect, and closing the server manually removes the hook.

!!! note
    The 5 second drain is fixed. If a platform gives you only 10 seconds after SIGTERM before SIGKILL, finish streams in `onDraining` and keep request handlers short. See [Deployment](deployment.md).

## Scheduled tasks

```java
app.every("expire-sessions", Duration.ofMinutes(1), () -> sessions.expire());
app.after("warm-cache", Duration.ofSeconds(5), () -> cache.warm());
```

| Method | Behaviour |
| --- | --- |
| `every([name,] period, task)` | Runs repeatedly. The first run is after one `period`. `period` must be positive. |
| `after([name,] delay, task)` | Runs once, `delay` after `listen`. `delay` may be zero but not negative. |

Behaviour in detail:

- Tasks start when `listen` starts the app and stop when the server closes (after the drain). Before `listen` nothing runs.
- Each run is on a virtual thread. Only one run of a task happens at a time: a tick that finds the previous run still going is **skipped** and counted, not queued.
- A task that throws is logged and the schedule continues.
- On close, the task thread is interrupted and given up to 5 seconds to finish. Make long tasks respond to interruption.
- Names must match `[A-Za-z0-9_.:-]{1,64}` and be unique, or `IllegalArgumentException` is thrown. Unnamed tasks get `task-1`, `task-2` and so on. Prefer explicit names: they are metric labels and the handles used to trigger tasks.

With `app.exposeMetrics()` each task gets `jolt_task_runs_total{task="name"}`, `jolt_task_failures_total{task="name"}` and `jolt_task_skipped_total{task="name"}`. See [Observability](observability.md).

### Listing and triggering tasks

```java
List<String> names = app.taskNames();   // sorted
app.runTask("expire-sessions");         // runs once now on the calling thread
```

`runTask` works whether or not the app is listening, which makes it ideal for tests and admin tools. An unknown name throws `IllegalArgumentException`; if the task is already running it throws `IllegalStateException`; an exception from the task is rethrown (and counted as a failure).

## Running the lifecycle without a socket

`app.startLifecycle()` runs the start hooks, `lifecycle` pairs and scheduled tasks without binding a port. It returns an `AutoCloseable` that stops them in reverse order (drain hooks first). It is for tests and for tools that need an app's background work without a server. It throws `IllegalStateException` if the app is already listening.

```java
try (AutoCloseable running = app.startLifecycle()) {
    app.runTask("expire-sessions");
}
```

## Time-dependent code and DevClock

Code that depends on the current time is hard to test. Take a `java.time.Clock` in your constructors and pass `DevClock` in tests and dev setups. `DevClock` is a thread-safe `Clock` that runs at the pace of a base clock plus a shiftable offset:

```java
import in.jolt.DevClock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

DevClock clock = DevClock.of(Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
clock.advance(Duration.ofHours(2));                    // move forward (negative moves back)
clock.set(Instant.parse("2026-06-01T12:00:00Z"));      // jump to a moment, then keep the base pace
clock.reset();                                         // back to the base clock
Duration shift = clock.offset();
```

`DevClock.system()` follows the system clock until you shift it, and `withZone` views share the same offset. In your code:

```java
final class TrialService {
    private final Clock clock;
    TrialService(Clock clock) { this.clock = clock; }

    boolean expired(Instant started) {
        return clock.instant().isAfter(started.plus(Duration.ofDays(14)));
    }
}
```

Scheduled tasks use real time. In a test, use `app.runTask(name)` to trigger a task and a `DevClock` to control what it sees, instead of waiting for the schedule. In the dev plane, `/_jolt/dev/clock` can shift a `DevClock` while the app runs; see [Hot swap and the dev plane](dev-plane.md).

## Testing it

```java
import static org.junit.jupiter.api.Assertions.assertEquals;

import in.jolt.App;
import in.jolt.Jolt;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class LifecycleTest {
    @Test
    void runsTaskOnDemand() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        App app = Jolt.create();
        app.every("count", Duration.ofHours(1), runs::incrementAndGet);

        try (AutoCloseable lifecycle = app.startLifecycle()) {
            app.runTask("count");
            assertEquals(1, runs.get());
        }
    }
}
```

## See also

- [Observability](observability.md)
- [Streaming, SSE and WebSockets](streaming.md)
- [Deployment](deployment.md)
- [Features and capabilities](features.md)
