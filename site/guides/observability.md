# Observability

Jolt gives you request ids, request logs, an in-memory flight recorder, Prometheus metrics and health checks. Everything is opt-in, and none of it records query strings, headers, cookies or bodies.

## Minimal example

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.Logger;
import in.jolt.RequestId;

public class Main {
    public static void main(String[] args) {
        App app = Jolt.create();
        app.use(RequestId.middleware());     // first, so later middleware can read req.id()
        app.use(Logger.requests());
        app.exposeMetrics();                 // /_jolt/health and /_jolt/metrics

        app.get("/hello", (req, res) -> res.text("hi"));
        app.listen(8080).closeOnShutdown();
    }
}
```

```bash
curl -i http://127.0.0.1:8080/hello
```

```http
HTTP/1.1 200 OK
X-Request-Id: 3f9a1c0b7d2e4a55
```

Log line (INFO, logger `in.jolt.requests`):

```text
GET /hello 200 2ms id=3f9a1c0b7d2e4a55
```

## Request ids

`RequestId.middleware()` gives every request an id and echoes it as the `X-Request-Id` response header. An incoming `X-Request-Id` is kept only if it matches `[A-Za-z0-9._-]{1,64}`; otherwise a random 16-hex-character id is generated. Read it with `req.id()` (null if the middleware is not installed). Register it before the logger so the id shows up in log lines. With `problemJson(true)` the id is also added to error bodies.

## Request logging

Both loggers write to the `System.Logger` named `in.jolt.requests` at INFO, so your logging backend (JUL by default, or a bridge to SLF4J or Log4j) decides where lines go.

### `Logger.requests()`

One line per request: `METHOD /path STATUS NNms`, plus ` id=...` when `RequestId` is installed. The status is the one actually sent, after error mappers.

### `Logger.json()`

One JSON object per line (NDJSON), ready for log shippers:

```java
app.use(RequestId.middleware());
app.use(Logger.json());
```

```json
{"ts":"2026-12-05T10:15:30.123Z","method":"GET","path":"/todos/7","route":"/todos/:id","status":404,"durationMs":3,"requestId":"3f9a1c0b7d2e4a55"}
```

| Field | Meaning |
| --- | --- |
| `ts` | request start time (ISO-8601, UTC) |
| `method`, `path` | as received, without the query string |
| `route` | the matched route pattern, when one matched (low-cardinality, good for grouping) |
| `feature` | the feature that owns the route, when set |
| `status` | the status actually sent |
| `durationMs` | handler time in milliseconds |
| `requestId` | from `RequestId`, when installed |
| `errorType` | simple class name of the exception, for 5xx and unmapped errors |

!!! note "What is never logged"
    Query strings, request and response headers, cookies, request bodies and exception messages are never written. Control and non-printable characters in the method, path and ids are replaced with `?` so a client cannot forge log lines.

Use a custom `onError` mapping for domain exceptions; the log reports the status it produces. See [Validation and errors](errors.md).

## Flight recorder

`FlightRecorder` keeps the most recent request summaries in a bounded ring buffer, so you can ask "what just failed?" without a log pipeline.

```java
import in.jolt.FlightRecorder;
import in.jolt.Middleware;
import in.jolt.RequestTrace;

FlightRecorder recorder = FlightRecorder.bounded(500);   // create() holds 200
app.use(RequestId.middleware());
app.use(recorder.middleware());

Middleware guard = (req, res, next) -> { /* authenticate, then */ next.run(); };
app.get("/debug/failures", guard, (req, res) -> res.json(recorder.failures()));
```

Each `RequestTrace` has `requestId`, `timestamp`, `method`, `path`, `matchedRoute`, `feature`, `capability`, `status`, `durationMs`, `outcome` (`ok`, `redirect`, `client_error`, `server_error`), `errorType` and `errorMessage`.

| Query | Returns |
| --- | --- |
| `recent(limit)` | the newest traces, newest first |
| `failures()` | all buffered traces with status 400 or more |
| `serverErrors(limit)` | traces with status 500 or more |
| `byRequestId(id)` | `Optional<RequestTrace>` for one request |
| `filter(predicate, limit)` | any custom query |
| `size()`, `capacity()`, `clear()` | buffer management |

When the buffer is full the oldest trace is dropped. Redaction: no query string, headers, cookies or bodies are stored, text fields are capped at 200 characters and control characters are stripped, and the message of an unexpected 5xx exception is dropped unless you opt in with `includeErrorMessages(true)`.

!!! warning
    A recorder reachable over HTTP exposes your route structure and error types. Put any endpoint that returns traces behind authentication, or leave it to the [dev plane](dev-plane.md).

## Metrics

`app.exposeMetrics()` registers two routes. A second call has no effect, and you may call it before or after `listen`.

| Route | Content |
| --- | --- |
| `GET /_jolt/metrics` | Prometheus text format |
| `GET /_jolt/health` | `{"status":"UP"}` |

To protect the scrape endpoint pass a guard, which runs before `/_jolt/metrics` only:

```java
app.exposeMetrics((req, res, next) -> {
    if (!"Bearer scrape-token".equals(req.header("Authorization"))) {
        throw new in.jolt.HttpException(401, "Unauthorized");
    }
    next.run();
});
```

Built-in series:

| Series | Type | Notes |
| --- | --- | --- |
| `jolt_http_requests_total{method,class}` | counter | by method and status class, counted from the status the client received |
| `jolt_http_request_duration_seconds` | histogram | latency; streams and WebSockets are excluded |
| `jolt_connections_total`, `jolt_connections_active` | counter, gauge | |
| `jolt_streams_total`, `jolt_streams_active` | counter, gauge | SSE and `res.stream()` responses |
| `jolt_websocket_connections_total`, `jolt_websocket_connections_active` | counter, gauge | |
| `jolt_http_request_body_bytes_total`, `jolt_http_response_body_bytes_total` | counter | |
| `jolt_task_runs_total{task}`, `jolt_task_failures_total{task}`, `jolt_task_skipped_total{task}` | counter | one series per [scheduled task](lifecycle.md) |

Add your own series with `app.metrics()`. Names match `[a-zA-Z_:][a-zA-Z0-9_:]*` and must not start with `jolt_`; a duplicate or clash throws `IllegalStateException`.

```java
import in.jolt.AppMetrics;
import java.util.Map;

AppMetrics.Counter orders = app.metrics().counter("shop_orders_total", "Orders placed.");
app.metrics().counter("shop_orders_by_kind_total", "Orders by kind.", Map.of("kind", "web"));
app.metrics().gauge("shop_queue_depth", "Jobs waiting.", () -> queue.size());

app.post("/orders", (req, res) -> {
    orders.increment();
    res.status(201);
});
```

A gauge supplier that throws is skipped for that scrape. `Hub.metrics(app.metrics(), "chat")` adds subscriber and drop series for a [hub](streaming.md).

A Prometheus scrape job:

```yaml
scrape_configs:
  - job_name: jolt
    metrics_path: /_jolt/metrics
    static_configs:
      - targets: ["app:8080"]
```

## Health checks

By default `/_jolt/health` answers `200 {"status":"UP"}` while the process is serving. Register checks to make it reflect real dependencies:

```java
app.health("database", () -> db.queryOne("SELECT 1", rs -> 1).isPresent());
app.health("cache", () -> cache.ping(), java.time.Duration.ofSeconds(1));   // custom timeout
```

A check passes by returning `true`. `false`, `null`, an exception or exceeding the timeout (2 seconds by default) marks it DOWN. With checks registered:

```bash
curl -i http://127.0.0.1:8080/_jolt/health
```

```http
HTTP/1.1 503 Service Unavailable

{"status":"DOWN","checks":{"database":"UP","cache":"DOWN"}}
```

The body never contains error details. Names are validated (`IllegalArgumentException`) and unique (`IllegalStateException`).

`app.healthReport()` evaluates the checks immediately and returns a `HealthReport(up, checks)` with `status()` and `toMap()`; it works even without `exposeMetrics()`, so you can reuse it in a custom route or a startup check. Use `/_jolt/health` for orchestrator probes; see [Deployment](deployment.md).

## Query timing

With jolt-db, `Db.onQuery(listener)` reports each statement's SQL text, duration, row count and error class (never the bind values), which is enough to feed a slow-query log or a metric:

```java
db.onQuery(e -> {
    if (e.durationMs() > 200) {
        System.getLogger("app.sql").log(System.Logger.Level.WARNING,
                "slow query " + e.durationMs() + "ms: " + e.sql());
    }
});
```

See [Database (jolt-db)](database.md).

## Testing it

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.test.JoltTest;
import org.junit.jupiter.api.Test;

class ObservabilityTest {
    @Test
    void healthReflectsChecks() {
        App app = Jolt.create();
        app.exposeMetrics();
        app.health("always-down", () -> false);

        JoltTest.of(app).get("/_jolt/health").expect(503);
        org.junit.jupiter.api.Assertions.assertEquals("DOWN", app.healthReport().status());
    }
}
```

## See also

- [Lifecycle and scheduled tasks](lifecycle.md)
- [Built-in endpoints](../reference/endpoints.md)
- [Security defaults](security.md)
- [Database (jolt-db)](database.md)
