# Requests and responses

Handlers receive a `Request` and a `Response`. You read what the client sent from the first and describe what to send back on the second. Typed handlers hide both behind `Params` and return values; this page covers the lower-level API underneath.

```java
import in.jolt.App;
import in.jolt.Jolt;

public class Main {

    record NewTodo(String title) {}

    record Todo(int id, String title) {}

    public static void main(String[] args) {
        App app = Jolt.create();

        app.post("/todos", (req, res) -> {
            NewTodo in = req.body(NewTodo.class);           // JSON into a record; 400 on bad input
            String id = req.id();                           // null unless RequestId is installed
            res.status(201)
               .header("Location", "/todos/1")
               .json(new Todo(1, in.title()));
        });

        app.listen(8080);
    }
}
```

## Request

### Line and headers

| Method | Returns |
|---|---|
| `req.method()` | `"GET"`, `"POST"`, ... |
| `req.path()` | The decoded path, without the query string |
| `req.header("X-Name")` | One header value, matched case-insensitively; `null` if absent |
| `req.headers()` | All headers, case-insensitive map |
| `req.host()` | The forwarded host from a trusted proxy, else the `Host` header |
| `req.scheme()` | `"http"` or `"https"` (the forwarded scheme from a trusted proxy, else `http`) |
| `req.remoteAddress()` | IP address of the connected peer, or `null` when unknown |
| `req.id()` | The request id set by `RequestId.middleware()`, or `null` |
| `req.lastEventId()` | The `Last-Event-ID` header an SSE client sends when it reconnects |

!!! warning
    `remoteAddress()` is the direct peer. Behind a reverse proxy it is the proxy. Configure `JoltConfig.trustProxy(...)` to have `remoteAddress()`, `scheme()` and `host()` use `X-Forwarded-For`, `-Proto` and `-Host` from trusted peers only. See [TLS and proxies](tls-proxies.md).

### Path and query

```java
String id = req.param("id");                       // path parameter, null if absent
long n = req.param("id", Long.class);              // converted; 400 if malformed
String q = req.query("q");                         // first value, null if absent
int page = req.query("page", int.class, 1);        // converted, with a fallback
List<String> tags = req.queryAll("tag");           // every value, in order
Map<String, String> all = req.query();             // first value of each parameter
String raw = req.rawQuery();                       // "a=1&b=2", no leading "?"; "" if none
```

See [Routing](routing.md#path-and-query-parameters) for the supported conversion types. `rawQuery()` is the undecoded query string: use it when you need to sign or forward the query exactly as sent.

### Cookies

```java
String session = req.cookie("sid");   // null if the cookie is absent
```

### Body

```java
byte[] bytes = req.body();                     // raw bytes
String text = req.text();                      // UTF-8 text
NewTodo todo = req.body(NewTodo.class);        // JSON bound to a record
Map<String, String> form = req.form();         // application/x-www-form-urlencoded
List<Part> parts = req.parts();                // multipart/form-data, in memory
```

- `req.body(Class)` binds JSON to records, maps and lists. `byte[].class` and `String.class` return the raw body. An empty body is a `400` (`Body is empty`); invalid JSON is a `400` (`Body is not valid JSON at char 14`).
- `req.form()` returns an empty map for any other content type, and a `400` for a malformed percent-escape.
- `req.parts()` gives `Part` objects with `name()`, `filename()` (sanitized, `null` for plain fields), `contentType()`, `bytes()` and `text()`. It answers `415` for another content type and `413` over the limits `maxParts` (default 10) and `maxPartBytes` (default 1 MB).

### Per-request values

Middleware can pass values to handlers:

```java
req.attr("user", "alice");       // set (returns the Request)
Object user = req.attr("user");  // read, null if absent
```

## Response

`Response` is fluent: each setter returns the response, and the terminal call (`json`, `text`, ...) fills in the body.

### Status

```java
res.status(201);
res.status(HttpStatus.NO_CONTENT);
```

If you never set one, the status is `200`.

### Bodies

```java
res.json(new Todo(1, "write docs"));   // JSON; records, Map, List, String, numbers, enums
res.text("plain text");                // text/plain; charset=utf-8
res.html("<h1>Hello</h1>");            // text/html; charset=utf-8
res.send(new byte[] {1, 2, 3});        // application/octet-stream unless you set Content-Type
res.sendFile(Path.of("logo.png"));     // typed by extension; 404 if missing, 413 if over the cap
```

Set a different content type with a header after the body call, for example `res.send(bytes).header("Content-Type", "image/png")`.

`sendFile(Path root, String relative)` resolves a client-supplied name safely under `root` (403 if it escapes, 404 for missing files and dotfiles). For whole directories, use [`Static`](static-files.md).

### Headers

```java
res.header("X-Version", "1");   // replaces any earlier value for that name
```

Names and values are validated; a CR or LF in either is rejected.

### Cookies

```java
res.cookie("sid", token);                                      // Path=/; HttpOnly; SameSite=Lax
res.cookie("theme", "dark", "Path=/; Max-Age=31536000; SameSite=Lax");
res.cookie("sid", "", "Path=/; Max-Age=0");                    // delete
```

The default attributes are `Path=/; HttpOnly; SameSite=Lax`, plus `Secure` when you configure `JoltConfig.secureCookies(true)`. The three-argument form takes exactly the attributes you give it, limited to `Path`, `Domain`, `Max-Age`, `Expires`, `SameSite`, `Secure` and `HttpOnly`, separated by `"; "`. Anything else throws `IllegalArgumentException`.

!!! note
    The three-argument form does not add `Secure` for you. Include it yourself when you serve HTTPS.

### Redirects

```java
res.redirect("/login");                       // 302 Found
res.redirect(301, "https://example.com/new"); // 301, 302, 303, 307 or 308
```

Any other status, or a URL containing a line break, throws `IllegalArgumentException`. The body is empty.

### Caching

```java
res.json(data).etag();               // weak ETag; 304 if If-None-Match matches
res.cache(Duration.ofMinutes(5));    // Cache-Control: max-age=300
res.noStore();                       // Cache-Control: no-store
```

### Templates and streams

`res.render(name, model)` renders an HTML template after `app.views(...)`. `res.sse()` and `res.stream()` stream a response; see [Streaming, SSE and WebSockets](streaming.md).

## Typed replies

Typed handlers return a value instead of writing to `Response`. Wrap it in a `Reply` to choose the status:

```java
app.post("/todos", NewTodo.class, (p, in) -> Reply.created(new Todo(1, in.title())));   // 201
app.get("/old", p -> Reply.status(410, Map.of("error", "gone")));                         // any status
```

`Reply.status(code, body)` accepts 100 to 599. Statuses `1xx`, `204` and `304` cannot carry a body, and the constructor rejects one. A `null` result is `204`.

## JSON mapping

Jolt includes a JSON mapper. It writes records, maps, lists, strings, numbers, booleans and enums (by name), and reads JSON into records, maps and lists. It also binds `Instant`, `LocalDate`, `LocalTime`, `LocalDateTime`, `OffsetDateTime`, `ZonedDateTime`, `Duration` (ISO-8601), `UUID`, `BigDecimal` and `Optional`. A value that does not fit the target type is a `400`.

Swap it by implementing `JsonMapper` (two methods, `write` and `read`) and passing it to the config:

```java
JoltConfig config = JoltConfig.defaults().jsonMapper(myMapper);
App app = Jolt.create(config);
```

## Content negotiation and codecs

JSON is the default. To support another media type, implement `BodyCodec` (`mediaType()`, `read`, `write`) and register it:

```java
app.codec(new CsvCodec());
```

After that, `req.body(Type.class)` picks the codec by `Content-Type`, and `res.send(obj)` picks one by the request's `Accept` header (JSON when nothing better matches). Once any codec is registered, a `Content-Type` that is neither JSON nor registered gets `415`, and an `Accept` that nothing satisfies gets `406`. Responses add `Vary: Accept`.

`res.json(obj)` always sends JSON, regardless of `Accept`.

## Size limits

The server enforces limits before your handler runs. Defaults:

| Limit | Default | Config | Over the limit |
|---|---|---|---|
| Request body | 1 MiB | `maxBodyBytes` | `413` |
| Header block | 16 KiB | `maxHeaderBytes` | `431` |
| Request line | 8 KiB | `maxRequestLineBytes` | `414` |
| Header count | 100 | `maxHeaderCount` | `431` |
| Multipart part / parts | 1 MB / 10 | `maxPartBytes`, `maxParts` | `413` |
| File sent with `sendFile` | 10 MB | `maxStaticFileBytes` | `413` |

Raise a limit explicitly, for example `JoltConfig.defaults().maxBodyBytes(5 * 1024 * 1024)`. A request that announces a `Content-Length` over the limit is answered with `413` before its body is read. See [Configuration](../reference/configuration.md) for every option.

## Testing it

```java
import in.jolt.test.JoltTest;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TodoEndpointTest {

    private final JoltTest http = JoltTest.of(Main.create());

    @Test
    void createsATodo() {
        http.post("/todos")
                .header("X-Request-Id", "t-1")
                .json(Map.of("title", "write docs"))
                .expect(201)
                .header("Location", "/todos/1")
                .jsonEquals("title", "write docs");
    }

    @Test
    void badJsonIs400() {
        http.post("/todos")
                .header("Content-Type", "application/json")
                .text("{nope")
                .expect(400);
    }
}
```

## See also

- [Routing](routing.md)
- [Middleware](middleware.md)
- [Validation and errors](errors.md)
- [Static files and SPAs](static-files.md)
- [Streaming, SSE and WebSockets](streaming.md)
