# Plan and apply

Plan and apply lets a client preview a risky operation before running it. The client sends the request with `Prefer: dry-run` and gets back what would happen plus a signed, single-use token. It then repeats the same request with `X-Confirm-Token` to run it for real. A human or an agent can read the preview in between.

Use it for operations that are hard to undo: transfers, deletes, bulk updates, deployments.

## A minimal example

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.PlanApply;
import in.jolt.PlanContext;
import java.util.Map;

public class Main {
    record Transfer(String to, int amount) {}

    public static void main(String[] args) {
        App app = Jolt.create();

        // Secret must be at least 32 UTF-8 bytes. Load it from config, never hard-code it.
        app.use(PlanApply.hmacSha256("0123456789abcdef0123456789abcdef"));

        app.post("/transfers", (req, res) -> {
                    PlanContext plan = PlanApply.of(req);
                    Transfer t = req.body(Transfer.class);

                    plan.effect("ledger.debit", Map.of("to", t.to(), "amount", t.amount()));
                    if (!plan.isDryRun()) {
                        // commit the transfer here
                    }
                    res.json(Map.of("to", t.to(), "amount", t.amount(), "committed", !plan.isDryRun()));
                })
                .previewable()
                .tool("Transfer funds");

        app.listen(8080).closeOnShutdown();
    }
}
```

Two things make this work: the `PlanApply` middleware, and `.previewable()` on the route. Routes that are not marked previewable are untouched by the middleware.

## Step 1: preview

```bash
curl -s -X POST localhost:8080/transfers \
  -H 'Prefer: dry-run' -H 'Content-Type: application/json' \
  -d '{"to":"alice","amount":50}'
```

```http
HTTP/1.1 200 OK
Content-Type: application/json; charset=utf-8

{
  "dryRun": true,
  "previewStatus": 200,
  "preview": {"to": "alice", "amount": 50, "committed": false},
  "effects": [{"kind": "ledger.debit", "detail": {"to": "alice", "amount": 50}}],
  "confirmToken": "5b0c...e1.1796476800.9d3f...a2",
  "expiresAt": "2026-12-05T12:05:00Z"
}
```

| Field | Meaning |
|-------|---------|
| `dryRun` | Always `true`. |
| `previewStatus` | The status your handler would have answered (here `200`; a create might be `201`). |
| `preview` | The body your handler produced, parsed as JSON when it is JSON, or text. `null` for an empty body. |
| `effects` | The side effects your handler recorded with `PlanContext.effect(kind, detail)`. |
| `confirmToken` | Signed token for step 2. |
| `expiresAt` | When the token stops being valid. |

The handler really runs during a preview, with `PlanApply.of(req).isDryRun()` returning `true`. It is your job to skip the writes (or use [`db.inDryRunTransaction`](#previewing-sql-with-a-rolled-back-transaction)). The preview response always has status `200`, whatever the route would return.

If the handler fails or returns a non-2xx status during a preview, that response is returned as is and no token is issued.

`Prefer` is parsed as a comma-separated list of preferences, case-insensitively, ignoring parameters: `return=minimal, DRY-RUN; level=full` still counts as `dry-run`.

## Step 2: confirm

Send the identical request (same method, path, query string, body and caller) with the token:

```bash
curl -s -X POST localhost:8080/transfers \
  -H 'X-Confirm-Token: 5b0c...e1.1796476800.9d3f...a2' -H 'Content-Type: application/json' \
  -d '{"to":"alice","amount":50}'
```

```json
{"to":"alice","amount":50,"committed":true}
```

The handler now runs with `isDryRun()` equal to `false`.

### What the token binds

The token is an HMAC-SHA256 over a random nonce, the HTTP method, the path, the raw query string, a SHA-256 hash of the request body, the caller scope and the expiry. Changing any of them invalidates it. The token is also single-use: the nonce is consumed on first use.

The **caller scope** defaults to the `user` request attribute if set, else a hash of the `Authorization` header, else the client address, else `anon`. Set `.scope(req -> ...)` to use something explicit such as a tenant id. Register `PlanApply` after your auth middleware so the scope reflects the authenticated caller.

### Error codes

| Status | When |
|--------|------|
| `422` | The token is malformed, or its signature does not match this request (different path, query, body or caller). The token is not consumed. |
| `409` | The token has expired, or it was already used (or is unknown, for example after a restart). |
| `428` | No `X-Confirm-Token` was sent and `.requireConfirmation()` is on. The message says to send `Prefer: dry-run` first. |
| `400` | `Prefer: dry-run` and `X-Confirm-Token` in the same request, or `Prefer: dry-run` on a `HEAD` request. |
| `503` | Too many pending tokens (see `maxTokens`). |

Without `requireConfirmation()`, a request to a previewable route that carries neither header simply runs live. Turn on `requireConfirmation()` when the route must never run without a preview.

## Options

| Method | Default | Meaning |
|--------|---------|---------|
| `PlanApply.hmacSha256(secret)` | required | Secret of at least 32 UTF-8 bytes, otherwise `IllegalArgumentException`. |
| `.ttl(Duration)` | 5 minutes | How long a token stays valid. Must be positive. |
| `.maxTokens(int)` | 10,000 | Maximum pending, unused tokens held in memory. Must be positive. |
| `.requireConfirmation()` | off | Reject direct calls to previewable routes with `428`. |
| `.scope(Function<Request, String>)` | see above | The caller identity bound into each token. |
| `.clock(Clock)` | system UTC | Clock for issuing and expiry. Use a fixed or mutable clock in tests. |

```java
app.use(PlanApply.hmacSha256(secret)
        .ttl(java.time.Duration.ofMinutes(2))
        .requireConfirmation()
        .scope(req -> String.valueOf(req.attr("tenant"))));
```

!!! warning
    Pending tokens are kept in memory. They are lost on restart, and they are not shared between instances. Behind a load balancer, a token issued by one instance will answer `409` on another. Keep previewable endpoints on a single instance, or use sticky routing.

## Recording effects

`PlanApply.of(req)` returns a `PlanContext`:

| Method | Description |
|--------|-------------|
| `isDryRun()` | `true` during a `Prefer: dry-run` request. |
| `effect(kind, detail)` | Records a named side effect, returns the context. `kind` must not be blank. `detail` can be any JSON-serialisable value. |
| `effects()` | An immutable snapshot of the recorded effects. |

Effects recorded during a live run are not returned to the client; they are for your own logic. Outside a previewable route, `PlanApply.of(req)` returns a live context.

Typed and scoped handlers receive `Params`, which is the `Request`. Cast it to read the context:

```java
app.scoped(auth, r -> r.post("/charge", (cap, params) -> {
            PlanContext plan = PlanApply.of((Request) params);
            plan.effect("card.charge", Map.of("user", cap));
            return Map.of("dry", plan.isDryRun());
        })
        .previewable()
        .tool("Charge a card"));
```

`.previewable()` exists on `Router` and on `ScopedRouter` and applies to the route registered just before it (otherwise `IllegalStateException`). Previewable routes carry `[previewable]` in `llms.txt` and `x-jolt-previewable` in OpenAPI. See [Contracts](contracts.md).

## Previewing SQL with a rolled-back transaction

With `jolt-db`, run the same SQL for both modes and let a dry run roll back:

```java
import in.jolt.db.Db;
import in.jolt.db.TxMode;

app.post("/orders/:id/cancel", (req, res) -> {
            PlanContext plan = PlanApply.of(req);
            long id = req.param("id", long.class);

            Integer refunded = plan.isDryRun()
                    ? db.inDryRunTransaction(TxMode.IMMEDIATE, tx -> cancel(tx, id))
                    : db.inTransaction(TxMode.IMMEDIATE, tx -> cancel(tx, id));

            plan.effect("order.cancelled", Map.of("id", id, "refundCents", refunded));
            res.json(Map.of("id", id, "refundCents", refunded));
        })
        .previewable()
        .tool("Cancel an order");

static int cancel(in.jolt.db.Sql tx, long id) {
    tx.updateExpecting("update orders set status = 'cancelled' where id = ? and status = 'open'", 1, id);
    return tx.queryOne("select total_cents from orders where id = ?", rs -> rs.getInt(1), id).orElse(0);
}
```

`inDryRunTransaction` always rolls back, never commits, and returns what your function computed, so the preview shows real results (including constraint failures) without changing data. See [Database](database.md).

## Over MCP

Routes that are `.previewable()` and `.tool(...)` gain two extra arguments in their MCP input schema: `dryRun` (boolean) and `confirmToken` (string). The MCP layer turns them into the `Prefer: dry-run` and `X-Confirm-Token` headers on the internal call.

```json
{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"post_transfers","arguments":{"body":{"to":"alice","amount":50},"dryRun":true}}}
```

The result text holds the preview envelope with the `confirmToken`. The agent then calls the tool again with the same `body` and that `confirmToken`. Passing either argument to a tool that is not previewable is an invalid-params error (`Tool is not previewable`). See [MCP tools](mcp.md).

## Testing it

`JoltTest.Call` has `dryRun()` and `confirmToken(token)`, which set the two headers for you.

```java
import in.jolt.test.JoltTest;
import org.junit.jupiter.api.Test;

class TransferPlanTest {
    @Test
    void previewThenConfirm() {
        var http = JoltTest.of(Main.create());

        var preview = http.post("/transfers").json(new Transfer("alice", 50)).dryRun().expect(200);
        preview.jsonEquals("dryRun", true).jsonEquals("preview.committed", false);
        String token = (String) preview.jsonField("confirmToken");

        http.post("/transfers").json(new Transfer("alice", 50)).confirmToken(token)
                .expect(200).jsonEquals("committed", true);

        // the token is single-use
        http.post("/transfers").json(new Transfer("alice", 50)).confirmToken(token).expect(409);
    }
}
```

Use `.clock(...)` with a mutable clock to test expiry without sleeping. See [Testing](testing.md).

## See also

- [MCP tools](mcp.md)
- [Database](database.md): `inDryRunTransaction`.
- [Contracts](contracts.md): the `[previewable]` tag.
- [Async actions](async-actions.md)
