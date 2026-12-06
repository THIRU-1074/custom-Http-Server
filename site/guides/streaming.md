# Streaming, SSE and WebSockets

Jolt can stream a response body, push Server-Sent Events (SSE) and serve WebSockets. A small publish/subscribe `Hub` fans messages out to many connected clients by topic. Use SSE for one-way updates (live feeds, progress, notifications) and WebSockets when the client also sends messages.

## Minimal example

```java
import in.jolt.App;
import in.jolt.EventStream;
import in.jolt.Jolt;

public class Main {
    public static void main(String[] args) {
        App app = Jolt.create();
        app.get("/ticks", (req, res) -> {
            EventStream s = res.sse();
            for (int i = 0; i < 5; i++) {
                s.event("tick", String.valueOf(i));
                Thread.sleep(1000);
            }
        });
        app.listen(8080).closeOnShutdown();
    }
}
```

```bash
curl -N http://127.0.0.1:8080/ticks
```

```text
event: tick
data: 0

event: tick
data: 1
```

## The thread model

Each connection is served on its own virtual thread, so a handler may block. For `res.sse()`, `res.stream()` and WebSocket routes the handler runs for the whole life of the stream:

- The response ends when the handler **returns**. There is no separate "close" step needed.
- If the client has gone, the next write throws `IOException`. Let it propagate, or catch it and return.
- If the handler throws after the stream started, the output already sent stays and the stream is truncated. Before the first write, an exception is an ordinary error response.
- `HEAD` requests get the headers and the writes are discarded. HTTP/1.0 clients get a close-delimited body.

Because the handler holds a connection while it streams, long-lived streams count toward `maxConnections` (default 1000).

## Server-Sent Events

`res.sse()` commits the status and headers (`Content-Type: text/event-stream`, `Cache-Control: no-cache`, `X-Accel-Buffering: no`) and returns an `EventStream`:

| Method | Sends |
| --- | --- |
| `event(data)` | an unnamed event |
| `event(name, data)` | an event with `event:` (name may be `null`) |
| `event(id, name, data)` | an event with `id:`; the client returns it as `Last-Event-ID` when it reconnects |
| `comment(text)` | a comment line, ignored by clients; use it as a keep-alive |
| `retry(Duration)` | tells the client how long to wait before reconnecting |
| `close()` | ends the stream |

Line breaks in `data` become separate `data:` lines. An id containing CR, LF or NUL, or a name containing a line break, throws `IllegalArgumentException`. `req.lastEventId()` returns the `Last-Event-ID` header.

```java
app.get("/progress", (req, res) -> {
    EventStream s = res.sse();
    s.retry(java.time.Duration.ofSeconds(3));
    for (int pct = 0; pct <= 100; pct += 25) {
        s.event(Integer.toString(pct), "progress", "{\"pct\":" + pct + "}");
        Thread.sleep(500);
    }
});
```

Browser side:

```javascript
const es = new EventSource("/progress");
es.addEventListener("progress", (e) => console.log(JSON.parse(e.data)));
```

!!! note "EventSource and headers"
    The browser `EventSource` cannot set an `Authorization` header. Use a cookie (with a same-site app) or a short-lived token in the query string, and keep CSRF in mind for cookies.

## Raw streaming

`res.stream()` returns a `ResponseStream` for any chunked body:

```java
app.get("/export.csv", (req, res) -> {
    res.header("Content-Type", "text/csv; charset=utf-8");
    ResponseStream out = res.stream();
    out.write("id,name\n");
    for (int i = 1; i <= 1000; i++) {
        out.write(i + ",row" + i + "\n");
    }
    out.close();
});
```

`write(String)` and `write(byte[])` send a chunk; `flush()` and `close()` are also available. Set the status and headers before the first call to `stream()`. `stream()` throws `IllegalStateException` if a body was already set or the status cannot have a body (1xx, 204, 304).

## Fan-out with Hub

A `Hub<T>` is publish/subscribe by topic. Publishing never blocks: each subscriber has a bounded queue drained on its own virtual thread, and a subscriber that falls behind is dropped with a warning.

```java
import in.jolt.App;
import in.jolt.Hub;
import in.jolt.Jolt;
import java.util.Map;

public class Main {
    public static void main(String[] args) {
        Hub<Map<String, Object>> hub = Hub.create();
        App app = Jolt.create();

        app.get("/rooms/:id/events", (req, res) -> hub.sse("room:" + req.param("id"), req, res));
        app.post("/rooms/:id/say", (req, res) -> {
            int delivered = hub.publish("room:" + req.param("id"), Map.of("text", req.text()));
            res.status(202).json(Map.of("delivered", delivered));
        });

        app.listen(8080).closeOnShutdown();
    }
}
```

`hub.sse(topic, req, res)` subscribes, sends each message as one event with an `id:` (a `String` goes out as text, anything else as JSON), sends a keep-alive comment every 15 seconds, and returns when the client leaves or is dropped.

### Sizes and limits

| Factory | Meaning |
| --- | --- |
| `Hub.create()` | queue 64 per subscriber, at most 10000 subscribers, no replay |
| `Hub.create(queueSize, maxSubscribers, replay)` | keep the last `replay` messages per topic |
| `Hub.create(queueSize, maxSubscribers, replay, replayTtl)` | also set how long an idle topic keeps its buffer |

You need `queueSize >= 1`, `maxSubscribers >= 1` and `0 <= replay <= queueSize`, otherwise `IllegalArgumentException`. When the hub already has `maxSubscribers`, a new subscriber gets `503`. `hub.subscribers()` and `hub.subscribers(topic)` report current counts.

### Event names and an initial snapshot

Pass an event-name function and a supplier for an initial event. The initial event is sent first, before replayed or live events:

```java
Hub<Map<String, Object>> hub = Hub.create(64, 10_000, 100);

app.get("/live", (req, res) -> hub.sse(
        "room:1", req, res,
        msg -> (String) msg.get("type"),                      // event name per message
        () -> new Hub.SseEvent("snapshot", Map.of("count", 0)))); // sent first; may return null
```

`Hub.SseEvent(name, data)` is a record. A hub of `SseEvent` messages uses each message's own name unless you pass an event-name function, which then wins. The `data` of an `SseEvent` must not be null.

### Publishing and ids

`publish(topic, msg)` returns the number of subscribers that took the message. `publishWithId(topic, msg)` returns `Hub.Published(id, delivered)`: the message id (increasing within a topic) and the delivery count. Use the id to tell a client "your write is event N".

### Replay and Last-Event-ID resume

With `replay > 0` the hub keeps the last messages of each topic. A client that reconnects sends `Last-Event-ID`, and `hub.sse` first replays the buffered messages with a greater id. Browsers do this automatically with `EventSource`.

```java
Hub<String> hub = Hub.create(64, 10_000, 50, java.time.Duration.ofMinutes(10));
```

A topic with no subscribers drops its buffer after the replay TTL (default 5 minutes, `Hub.DEFAULT_REPLAY_TTL`). Messages older than the buffer, or an unknown id, are simply not replayed; the client continues with live events. For lower-level control use `hub.subscribe(topic, lastEventId, (id, msg) -> ...)`, which delivers on a virtual thread and returns a `Subscription` you can `close()`.

### Closing topics

`hub.close(topic)` ends every stream on that topic and drops its replay buffer. It returns how many subscriptions it closed. `hub.closeAll()` does the same for all topics. Use them to cut off a revoked device, which works best when each device or session has its own topic:

```java
app.get("/devices/:id/events", (req, res) -> hub.sse("device:" + req.param("id"), req, res));
// on revoke:
hub.close("device:" + deviceId);
```

Also call `hub.closeAll()` in `app.onDraining(...)` so streams do not hold up a graceful shutdown (see [Lifecycle](lifecycle.md)).

### Metrics

`hub.metrics(app.metrics(), "chat")` registers `chat_subscribers` and `chat_dropped_total` for the [metrics endpoint](observability.md).

## WebSockets

Register a `WebSocketHandler` with `app.ws(path, handler)`. All callbacks are optional and run on the connection's thread, one at a time. An exception from a callback closes the connection with code 1011.

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.WebSocketHandler;

public class Main {
    public static void main(String[] args) {
        App app = Jolt.create();
        app.ws("/echo", WebSocketHandler.text((session, text) -> session.send("echo: " + text)))
                .origins("https://app.example");
        app.listen(8080).closeOnShutdown();
    }
}
```

The full interface has `onOpen(session)`, `onText(session, text)`, `onBinary(session, bytes)` and `onClose(session, code, reason)`. `onClose` receives code `1006` if the connection ended abnormally.

A `WebSocketSession` offers `request()` (the upgrade request, with path params, headers and attributes), `isOpen()`, `send(String)`, `send(byte[])`, `ping()`, `close()` and `close(code, reason)`. Sending is thread-safe; a failed send throws `IOException`.

Middleware runs before the upgrade, so `app.use("/ws", jwt.middleware())` protects a socket. Without `.origins(...)`, a request that has an `Origin` header must match its `Host` header; non-browser clients without `Origin` are accepted. With `.origins("https://app.example")`, only those origins are accepted, and anything else gets `403`.

To broadcast through a hub, `hub.ws(req -> topic)` returns a handler that subscribes each session on open and unsubscribes on close. Messages go out as text (JSON unless a `String`):

```java
app.ws("/rooms/:id/ws", hub.ws(req -> "room:" + req.param("id")));
```

!!! note
    `Hub.ws` only sends. If clients also send messages, write your own `WebSocketHandler`, or handle input with a normal `POST` route and publish to the hub.

### Limits

`JoltConfig.wsLimits(maxFrameBytes, maxMessageBytes)` caps frames and reassembled messages (defaults 64 KB and 1 MB); larger ones close the connection with code 1009.

## Timeouts and keep-alives

`JoltConfig.streamTimeouts(idle, max)` governs streams and WebSockets:

```java
JoltConfig cfg = JoltConfig.defaults()
        .streamTimeouts(java.time.Duration.ofSeconds(90), java.time.Duration.ofHours(2));
App app = Jolt.create(cfg);
```

- `idle` must be positive (default 60 s). A stream with no write for `idle` is closed. A WebSocket is pinged after `idle` without a frame and dropped after twice that.
- `max` caps the total age of a connection (default one hour). `Duration.ZERO` means no cap on total age. It does not disable the idle timeout.

!!! warning "Behind a proxy"
    Reverse proxies and platforms (nginx, Render, Heroku) close connections that are silent for their own idle timeout, often 30 to 60 seconds. Send a keep-alive more often than **both** the proxy's idle timeout and Jolt's `idle`. `Hub.sse` sends a comment every 15 seconds. In a hand-written `res.sse()` loop, call `s.comment("")` on a timer. `res.sse()` already sends `X-Accel-Buffering: no` so nginx does not buffer the stream. See [TLS and proxies](tls-proxies.md).

## Testing it

`JoltTest` runs the handler without a socket and captures what it streams. An endless handler needs a bound: `maxEvents(n)` disconnects after `n` events, and `timeout(Duration)` ends a handler that blocks between events. `result.events()` returns `JoltTest.Event(name, data, id)` records; `text()` and `bytes()` give the raw body.

```java
import in.jolt.App;
import in.jolt.Hub;
import in.jolt.Jolt;
import in.jolt.test.JoltTest;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FeedTest {
    @Test
    void sendsSnapshotFirst() {
        Hub<String> hub = Hub.create();
        App app = Jolt.create();
        app.get("/feed", (req, res) -> hub.sse(
                "t", req, res, null, () -> new Hub.SseEvent("snapshot", "ready")));

        var result = JoltTest.of(app).get("/feed").maxEvents(1).expect(200);
        assertEquals(List.of(new JoltTest.Event("snapshot", "ready", null)), result.events());
    }
}
```

`maxEvents` throws `IOException` in the handler on event `n + 1`, as a gone client would. If a handler throws after the stream started, the status and output are kept and the exception is in `result.streamError()`. WebSocket routes are not available in `JoltTest` (they answer 501); test those with a real server and a client.

## See also

- [Lifecycle and scheduled tasks](lifecycle.md)
- [TLS and proxies](tls-proxies.md)
- [Observability](observability.md)
- [Testing with JoltTest](testing.md)
