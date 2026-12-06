# Error format

What a client receives when a request fails, which status codes Jolt emits itself and when, and what the server logs. For how to raise, map and validate errors in your code, see [Validation and errors](../guides/errors.md).

## Two formats

`JoltConfig.problemJson(boolean)` chooses the format for every response of status 400 or above. It is `false` by default.

| | Plain (default) | `application/problem+json` |
|---|---|---|
| Switch | `problemJson(false)` | `problemJson(true)` |
| Content type | `text/plain; charset=utf-8` | `application/problem+json; charset=utf-8` |
| Body | the message text | a JSON document, see below |
| Validation errors | JSON `{"errors":{...}}` (`application/json`) | `errors` member of the document |
| Statuses below 400 | unchanged | unchanged |

### Plain format

```bash
curl -i localhost:8080/nope
```

```http
HTTP/1.1 404 Not Found
Content-Type: text/plain; charset=utf-8

No route GET /nope
```

The 404 message names the method and path and may end with a suggestion: `No route GET /user, did you mean GET /users?`.

### Problem document

```http
HTTP/1.1 422 Unprocessable Entity
Content-Type: application/problem+json; charset=utf-8

{"type":"about:blank","title":"Unprocessable Entity","status":422,"detail":"Validation failed","errors":{"title":"must not be blank"},"requestId":"3f9c2a1b7d4e8a01"}
```

The wording of `detail` is the exception's message and varies per case.

| Member | Value |
|---|---|
| `type` | `"about:blank"`, unless a mapped reply supplies its own `type`. |
| `title` | The standard reason phrase for the status (`"Not Found"`), unless a mapped reply supplies its own `title`. |
| `status` | The status actually sent. A `status` member in a mapped reply body is ignored. |
| `detail` | The error message, or the `detail` member of a mapped reply body. Omitted when there is none. |
| `errors` | Object mapping field name to message. Present for validation failures (422). |
| other members | Every extra field of a mapped reply body, kept as is. |
| `requestId` | The request id, when the `RequestId` middleware set one and the body does not already have a `requestId`. Last member. |

How a mapped reply body (from `app.onError(Type.class, e -> Reply...)`) becomes a problem document:

| Reply body | Result |
|---|---|
| `Map` | Its entries become members; `type`, `title` and `detail` take their documented places. |
| Text (`CharSequence`) | Becomes `detail`. |
| Any other object | Serialised with the configured `JsonMapper` and merged as a map; if that is not possible, `detail` is its string form. |
| none | Only `type`, `title` and `status`. |

Headers set by middleware (including `Set-Cookie`) are kept on an error response, except `Content-Type`, `Content-Length` and `Transfer-Encoding`.

!!! note
    Errors found while parsing the request, before routing (status codes marked "parse" below), are written directly and then the connection is closed. In problem mode they carry only `type`, `title`, `status` and `detail`, with no `requestId`.

### Validation (422)

A `ValidationException` (raised by `Validate` and `Validator`) answers `422` with every field error, in insertion order.

=== "Plain"

    ```http
    HTTP/1.1 422 Unprocessable Entity
    Content-Type: application/json; charset=utf-8

    {"errors":{"title":"must not be blank"}}
    ```

=== "problemJson(true)"

    ```http
    HTTP/1.1 422 Unprocessable Entity
    Content-Type: application/problem+json; charset=utf-8

    {"type":"about:blank","title":"Unprocessable Entity","status":422,"detail":"Validation failed","errors":{"title":"must not be blank"}}
    ```

A missing body for `Validate` is `400` ("Body is required"), not `422`.

## Status codes Jolt emits

Parse means the error is found while reading the request, before routing and middleware. Limits are the `JoltConfig` settings in [Configuration](configuration.md).

| Status | When | Source |
|---|---|---|
| `400` | Malformed request line; target not starting with `/`; bad percent-encoding in the path; malformed header line, obsolete line folding, whitespace before the header colon, control character in a header value, bare CR or LF; invalid `Content-Length`; `Content-Length` together with `Transfer-Encoding`; invalid or malformed chunked framing | parse |
| `400` | Path, query or header parameter that does not convert to the requested type, or a missing primitive: `Invalid query parameter 'x': expected Integer`, `Missing parameter x` | `Params`, `Request` |
| `400` | Body empty or invalid for the requested type (`Request.body(Class)`); malformed form encoding; malformed multipart; `Page` values below 1; `Idempotency-Key` problems | handlers |
| `401` | Missing or invalid credentials (`JwtAuth`, `BasicAuth`, `RefreshTokens`), invalid webhook signature | jolt-auth, `Webhooks` |
| `403` | Role check failed (`Auth`); CSRF check failed; path escapes the static root; WebSocket `Origin` not allowed; MCP `Origin` not allowed; dev plane `Origin`/`Host` not loopback | middleware, handlers |
| `404` | No route matches (`No route GET /x`); static or `sendFile` target missing, not a regular file or a dotfile; unknown AsyncAction id | router, static |
| `405` | The path exists for other methods. Empty body, with an `Allow` header listing them. An `OPTIONS` request to such a path gets `204` with `Allow` instead | router |
| `406` | Content negotiation finds no acceptable representation | `Response` |
| `408` | The request was not received within `readTimeout` | parse |
| `409` | Plan/apply confirm token expired or already used; idempotent request still in flight | `PlanApply`, `Idempotency` |
| `413` | Request body over `maxBodyBytes` (parse); multipart part over `maxPartBytes`, more than `maxParts` parts; file over `maxStaticFileBytes` | parse, `Multipart`, `Response` |
| `414` | Request line longer than `maxRequestLineBytes` | parse |
| `415` | Body type not accepted once a codec is registered; `multipart/form-data` expected; unsupported charset | `Request` |
| `416` | Unsatisfiable `Range` on a file response | `Response` |
| `417` | `Expect` other than `100-continue` on an HTTP/1.1 request | parse |
| `422` | Validation failed; idempotency key reused with a different request; invalid plan confirm token | `Validate`, `Idempotency`, `PlanApply` |
| `426` | WebSocket upgrade required or unsupported `Sec-WebSocket-Version` | `WebSocketRoute` |
| `428` | A previewable route called without `X-Confirm-Token` when confirmation is required | `PlanApply` |
| `429` | Rate limit exceeded; sets `Retry-After` first | `RateLimit` |
| `431` | Header block over `maxHeaderBytes`; more than `maxHeaderCount` header lines; trailers too large | parse |
| `500` | Unhandled exception (body `Internal Server Error`); an error mapper that itself throws; unreadable file | server |
| `501` | HTTP method other than GET, POST, PUT, DELETE, PATCH, HEAD, OPTIONS; `Transfer-Encoding` other than `chunked` | parse |
| `503` | Connection limit reached and every connection has a request in flight (plain text `Server busy`, connection closed; with TLS the socket is just closed) | server |
| `503` | A `Hub` is at its subscriber limit (`Too many subscribers`); too many idempotent requests in progress; too many pending plans; too many running async actions (plain text); dev plane has no active application | handlers |
| `505` | HTTP version other than 1.0 and 1.1 | parse |

Any handler can also throw `new HttpException(status, message)` for any other status, or return a `Reply`.

## Which handler answers

Exceptions thrown by handlers and middleware are handled in this order:

1. A mapper registered with `app.onError(Type.class, ...)` for the exception (the closest registered type wins). An `HttpException` is mapped only by a mapper for `HttpException` or a subclass, never by a broader type such as `RuntimeException`.
2. Otherwise an `HttpException` is answered with its own status and message.
3. Otherwise `500` with `Internal Server Error`; the exception message is never sent to the client.

Request logging and metrics record the status actually sent, after mapping.

## Logging

The error handler logs to the `System.Logger` named `in.jolt`.

| Case | Level | Content |
|---|---|---|
| Exception mapped to a 4xx (or other status below 500) | `DEBUG` | One line: `Mapped <class> to <status> on <method> <path>`. No stack trace. |
| Exception mapped to 500 or above | `WARNING` | `Mapped exception on <method> <path>` with the stack trace. |
| Unmapped exception | `ERROR` | `Unhandled exception on <method> <path>` with the stack trace; the client gets 500. |
| Error mapper throws | `ERROR` | `Error mapper failed` with the stack trace; the client gets 500. |
| `HttpException` (mapped or not) | not logged | By design: it is an intended answer, not a fault. |
| Handler fails after streaming began | `WARNING` | `Handler failed after streaming began on <method> <path>` with the stack trace (`DEBUG` for an `IOException`, such as a client that left). |

Access lines come from the `Logger.requests()` and `Logger.json()` middleware, which log `METHOD /path STATUS NNms` at `INFO` to the `in.jolt.requests` logger; query strings, headers, cookies and bodies are never logged. See [Observability](../guides/observability.md).

## See also

- [Validation and errors](../guides/errors.md)
- [Configuration](configuration.md)
- [Built-in endpoints](endpoints.md)
