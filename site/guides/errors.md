# Validation and errors

Handlers report problems by throwing. Jolt turns the exception into an HTTP response: `HttpException` keeps its status, validation failures become `422` with per-field messages, domain exceptions can be mapped to any status you choose, and anything else becomes a generic `500` that leaks nothing.

```java
import in.jolt.App;
import in.jolt.HttpException;
import in.jolt.Jolt;
import in.jolt.JoltConfig;

public class Main {
    public static void main(String[] args) {
        App app = Jolt.create(JoltConfig.defaults().problemJson(true));

        app.get("/todos/:id", (req, res) -> {
            throw new HttpException(404, "Todo " + req.param("id") + " not found");
        });

        app.listen(8080);
    }
}
```

```bash
curl -i http://127.0.0.1:8080/todos/7
```

```http
HTTP/1.1 404 Not Found
Content-Type: application/problem+json; charset=utf-8

{"type":"about:blank","title":"Not Found","status":404,"detail":"Todo 7 not found"}
```

## HttpException

`new HttpException(int status, String message)` (or with an `HttpStatus` constant such as `HttpStatus.NOT_FOUND`) stops the handler and answers with that status. The message is sent to the client, so keep it free of secrets and internals. Without problem+json the body is the message as plain text.

Jolt itself throws `HttpException` for protocol errors: `400` for malformed JSON or parameters, `404` for an unknown route, `413` and `431` for oversized requests, `415` and `406` for content negotiation, `429` from `RateLimit`.

## Validation

Collect every problem in one pass and report them together.

### Inside a handler: Validate.check

```java
import in.jolt.Validate;

app.post("/users", (req, res) -> {
    NewUser in = req.body(NewUser.class);
    Validate.check(r -> {
        r.notBlank("name", in.name());
        if (in.age() < 18) {
            r.error("age", "must be an adult");
        }
    });
    res.status(201).json(in);
});
```

`Validate.check` runs your rules and, if any recorded an error, throws a `ValidationException`: status `422`, every error in insertion order, available as `errors()` (a read-only `Map<String, String>`).

### Around a typed handler: Validate.with

```java
import in.jolt.Reply;
import java.util.regex.Pattern;

record NewUser(String name, String email, int age) {}

app.post("/users", NewUser.class, Validate.with(
        (in, r) -> r.notBlank("name", in.name())
                .matches("email", in.email(), Pattern.compile(".+@.+"))
                .range("age", in.age(), 0, 150),
        (p, in) -> Reply.created(in)));
```

`Validate.with(validator, handler)` validates the body first. A missing body is a `400` (`Body is required`); rule failures are a `422`; otherwise your handler runs.

### The rules

`Rules` methods return the rules object, so you can chain them. Each takes the field name first.

| Rule | Fails when | Message |
|---|---|---|
| `notBlank(field, String)` | `null`, empty or whitespace | `must not be blank` |
| `range(field, Number, min, max)` | outside the inclusive bounds (also `null`) | `must be between 0 and 150` |
| `size(field, String, min, max)` | length out of bounds | `size must be between 1 and 80` |
| `size(field, Collection, min, max)` | element count out of bounds | `size must be between 1 and 80` |
| `matches(field, String, Pattern)` | the whole value does not match | `has an invalid format` |
| `oneOf(field, value, allowed...)` | not equal to any allowed value | `must be one of: a, b` |
| `error(field, message)` | always: records your own message | yours |
| `nested(field, value, validator)` | applies a validator to a sub-object; keys become `field.sub` | `is required` for `null` |
| `each(field, collection, validator)` | applies a validator per element; keys like `seats[2].row` | `is required` for `null` |

A `null` value for `range`, `size`, `matches` and `oneOf` is reported as `is required`. Each field keeps its first error: later rules on the same field do not overwrite it.

### The response

With the default plain-text mode a validation failure is:

```json
{"errors":{"name":"must not be blank","email":"has an invalid format","age":"must be between 0 and 150"}}
```

with status `422` and `Content-Type: application/json`. With problem+json it is the document shown next.

## Problem+json

By default errors are plain text. Turn on [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem details with one setting:

```java
App app = Jolt.create(JoltConfig.defaults().problemJson(true));
```

Every response with status `400` or above then has `Content-Type: application/problem+json; charset=utf-8` and this shape:

| Member | Meaning |
|---|---|
| `type` | `about:blank` unless you supply one |
| `title` | The standard reason phrase for the status (`Not Found`, `Unprocessable Entity`) |
| `status` | The HTTP status |
| `detail` | The exception message (when there is one) |
| `errors` | Validation errors by field (only for `ValidationException`) |
| `requestId` | The request id, when [`RequestId.middleware()`](middleware.md) is installed |

```json
{
  "type": "about:blank",
  "title": "Unprocessable Entity",
  "status": 422,
  "detail": "Validation failed",
  "errors": {
    "name": "must not be blank",
    "email": "has an invalid format"
  },
  "requestId": "6a21f0c5f5f51433"
}
```

The `requestId` lets a user quote one value that matches your logs. It is added to problem documents only; plain-text and non-problem JSON errors do not carry it.

## Mapping domain exceptions

Register a mapper for each exception type your code throws. This keeps services free of HTTP types.

```java
class TodoNotFound extends RuntimeException {
    final int id;
    TodoNotFound(int id) {
        super("Todo " + id + " not found");
        this.id = id;
    }
}

app.onError(TodoNotFound.class,
        e -> Reply.status(404, Map.of("error", e.getMessage(), "id", e.id)));

app.onError(Conflict.class,
        (e, req) -> Reply.status(409, Map.of("path", req.path())));
```

A mapper returns a `Reply` (a status plus an optional body). The two-argument form also receives the failed `Request`.

How the body is used:

- Without problem+json, the body is written as JSON as is.
- With problem+json, a `Map` or a record is merged into the problem document: its members appear beside `status`. If the map sets `type`, `title` or `detail`, those replace the defaults.

```json
{"type":"about:blank","title":"Not Found","status":404,"id":7,"error":"Todo 7 not found","requestId":"e5e948db4072fd8a"}
```

Lookup rules:

- The mapper whose type is closest to the exception's class wins, counting superclass and interface steps. Ties go to the first registered.
- You can register a mapper for an interface, such as a sealed domain-error interface.
- An `HttpException` is mapped only by a mapper registered for `HttpException` or one of its subclasses, never by a broader type such as `RuntimeException`, so framework errors keep their status unless you opt in.
- If a mapper itself throws an `HttpException`, that response is used. Any other failure inside a mapper is logged and answered with a generic `500`.
- Extending `HttpException` for your own exceptions is optional. A plain `RuntimeException` with a mapper works the same, and request logging reports the status that was actually sent.

For sealed result types, [`OutcomeMap`](features.md) maps each case to a status without exceptions.

## Unmapped exceptions

An exception that is not an `HttpException` and has no mapper becomes:

```http
HTTP/1.1 500 Internal Server Error
Content-Type: text/plain; charset=utf-8

Internal Server Error
```

(with problem+json, `{"type":"about:blank","title":"Internal Server Error","status":500,"detail":"Internal Server Error", ...}`). The exception message and stack trace are never sent to the client. If a handler throws `new IllegalStateException("db password is hunter2")`, the client sees only `Internal Server Error`.

!!! warning
    Messages of `HttpException`, and bodies you return from mappers, are sent to the client. Only the exceptions you do not handle are hidden.

## What gets logged

Errors are logged on the `in.jolt` logger (`System.Logger`) so you can see what clients cannot:

| Situation | Level | Includes |
|---|---|---|
| Unmapped exception (generic `500`) | `ERROR` | `Unhandled exception on GET /path` and the stack trace |
| Mapped non-HTTP exception with status 500 or above | `WARNING` | `Mapped exception on GET /path` and the stack trace |
| Mapped non-HTTP exception with status below 500 | `DEBUG` | one line with the exception class and the status |
| `HttpException` (any status) | not logged by the error handler | |
| A mapper that fails | `ERROR` | `Error mapper failed` and the stack trace |

So an ordinary `404` or `422` does not fill your logs. Per-request access logging is separate: [`Logger.requests()` and `Logger.json()`](middleware.md#built-in-middleware) log every response with the status that was actually sent, plus (for JSON logs) an `errorType` for 5xx results. See [Observability](observability.md).

## Testing it

```java
import in.jolt.test.JoltTest;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ErrorTest {

    private final JoltTest http = JoltTest.of(Main.create());

    @Test
    void validationReportsEveryField() {
        http.post("/users")
                .json(Map.of("name", " ", "email", "nope", "age", 200))
                .expect(422)
                .problemError("name", "must not be blank")
                .problemError("email");
    }

    @Test
    void domainExceptionIsMapped() {
        http.get("/todos/7").expect(404).jsonEquals("error", "Todo 7 not found");
    }

    @Test
    void internalDetailsStayPrivate() {
        http.get("/unmapped").expect(500).body("Internal Server Error");
    }
}
```

`problemError(field)` asserts that `errors.<field>` exists in the JSON error body; the two-argument form also checks that the message contains a fragment. A failed `expect(status)` includes the `requestId` and a bounded excerpt of the body in the failure message.

## See also

- [Error format reference](../reference/errors.md)
- [Routing](routing.md)
- [Middleware](middleware.md)
- [Features and capabilities](features.md)
- [Observability](observability.md)
