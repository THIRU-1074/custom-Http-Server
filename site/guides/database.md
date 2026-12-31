# Database (jolt-db)

`jolt-db` is a small bounded JDBC connection pool with parameterised queries, transactions, SQL migrations, dry-run transactions and a durable store for [async actions](async-actions.md). It depends only on the JDK and the JDBC driver you choose.

There is no ORM and no query builder. You write SQL, bind values with `?`, and map rows with a function. Values are always bound as parameters, never concatenated into the SQL.

## Install

`jolt-db` does not bundle a JDBC driver, and it treats `jolt-core` as an optional dependency, so add both yourself. The examples here use SQLite.

=== "Maven"

    ```xml
    <dependency>
      <groupId>io.github.thiru-1074</groupId>
      <artifactId>jolt-db</artifactId>
      <version>0.7.0</version>
    </dependency>
    <dependency>
      <groupId>io.github.thiru-1074</groupId>
      <artifactId>jolt-core</artifactId>
      <version>0.7.0</version>
    </dependency>
    <dependency>
      <groupId>org.xerial</groupId>
      <artifactId>sqlite-jdbc</artifactId>
      <version>3.45.2.0</version>
    </dependency>
    ```

=== "Gradle"

    ```kotlin
    implementation("io.github.thiru-1074:jolt-db:0.7.0")
    implementation("io.github.thiru-1074:jolt-core:0.7.0")
    implementation("org.xerial:sqlite-jdbc:3.45.2.0")
    ```

## A minimal example

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.Reply;
import in.jolt.db.Db;
import java.util.List;
import java.util.Map;

public class Main {
    record Note(long id, String text) {}

    public static void main(String[] args) {
        Db db = Db.open("jdbc:sqlite:notes.db?busy_timeout=5000");
        db.update("create table if not exists notes(id integer primary key, text text not null)");

        App app = Jolt.create();
        app.onStop(db::close);

        app.get("/notes", (req, res) -> res.json(
                db.query("select id, text from notes order by id",
                        rs -> new Note(rs.getLong(1), rs.getString(2)))));

        app.post("/notes", (req, res) -> {
            String text = (String) req.body(Map.class).get("text");
            long id = db.insert("insert into notes(text) values (?)", text).orElseThrow();
            res.status(201).json(new Note(id, text));
        });

        app.listen(8080).closeOnShutdown();
    }
}
```

## Opening a pool

| Call | Meaning |
|------|---------|
| `Db.open(url)` | Pool of up to 8 connections. Waiting for a free connection times out after 5 seconds. |
| `Db.open(url, size, timeout)` | Pool of at most `size` connections (at least 1); `timeout` is the wait for a free one. |

Connections are opened lazily and reused. When the pool is exhausted for longer than the timeout, the call throws `DbException` (`timed out after ... waiting for a connection`). `db.inUse()` returns how many connections are checked out. `close()` releases the idle connections; closing twice is fine. Calling the pool after close throws `DbException`.

| Setter | Default | Meaning |
|--------|---------|---------|
| `queryTimeout(Duration)` | 30 seconds | Per-statement timeout. `Duration.ZERO` disables it. Applied in whole seconds (a non-zero value under one second counts as 1 second). |
| `busyTimeout(Duration)` | 5 seconds | How long an `IMMEDIATE` transaction waits for a busy SQLite write lock. |
| `onQuery(QueryListener)` | none | Statement timing hook. See [below](#timing-queries). |

Each setter returns the `Db`, so you can chain them.

## Queries and updates

```java
import in.jolt.db.RowMapper;

RowMapper<Note> toNote = rs -> new Note(rs.getLong(1), rs.getString(2));

List<Note> all = db.query("select id, text from notes where id > ?", toNote, 10);
Optional<Note> one = db.queryOne("select id, text from notes where id = ?", toNote, 7);
int changed = db.update("update notes set text = ? where id = ?", "edited", 7);
Optional<Long> newId = db.insert("insert into notes(text) values (?)", "hello");
int[] counts = db.batch("insert into notes(text) values (?)",
        List.of(new Object[] {"a"}, new Object[] {"b"}));
```

| Method | Returns |
|--------|---------|
| `query(sql, mapper, args...)` | `List<T>`, one entry per row. |
| `queryOne(sql, mapper, args...)` | `Optional<T>` for the first row. |
| `update(sql, args...)` | Affected row count (insert, update, delete, DDL). |
| `insert(sql, args...)` | The first generated numeric key as `Optional<Long>`, empty if none. |
| `batch(sql, List<Object[]>[, chunk])` | Per-row counts. Runs in **one transaction**, all or nothing. `chunk` rows are sent per round trip (default 500). |

A `RowMapper<T>` is `T map(ResultSet rs) throws SQLException`. It is called for the current row; do not advance the cursor. SQL errors surface as the unchecked `DbException`.

## Transactions

`inTransaction` runs your function on one connection, commits when it returns, and rolls back on any throwable (which is rethrown; checked exceptions are wrapped in `DbException`). Inside, use the `tx` argument, which has the same query and update methods as `Db`.

```java
long orderId = db.inTransaction(tx -> {
    long id = tx.insert("insert into orders(customer) values (?)", "alice").orElseThrow();
    tx.update("update stock set qty = qty - 1 where sku = ?", "A-1");
    return id;
});
```

!!! warning
    Never call the pool (`db.query(...)`, `db.update(...)`) from inside the transaction function. It would take a second connection, see uncommitted data differently, and can exhaust a small pool. Use `tx`.

### Race-free writes with TxMode.IMMEDIATE

By default a transaction starts in `DEFERRED` mode: on SQLite the write lock is taken on the first write, so two transactions that both read and then write can interleave. `TxMode.IMMEDIATE` takes the write lock when the transaction begins:

```java
import in.jolt.db.TxMode;

boolean booked = db.inTransaction(TxMode.IMMEDIATE, tx -> {
    String status = tx.queryOne("select status from seats where id = ?",
            rs -> rs.getString(1), 1).orElseThrow();
    if (!status.equals("FREE")) {
        return false;
    }
    tx.update("update seats set status = 'HELD' where id = ?", 1);
    return true;
});
```

With `IMMEDIATE` on SQLite, a transaction that finds the lock busy waits until the busy timeout (5 seconds by default, change it with `busyTimeout`), then fails with `DbException`. On other databases `IMMEDIATE` behaves like `DEFERRED`.

SQLite allows one writer at a time, so `IMMEDIATE` transactions and single writes on one `Db` queue in order, without holding a connection while they wait. Keep write transactions short: the next writer starts only when the current one ends. A `DEFERRED` transaction does not queue, so use `IMMEDIATE` for any transaction that writes.

For SQLite, also set the driver's own timeout in the URL (`?busy_timeout=5000`). It covers writers the queue cannot see: other processes, a second `Db` on the same file, and `DEFERRED` transactions that write.

### Consistent reads with TxMode.READ_ONLY

Use `READ_ONLY` when several queries must agree with each other. On SQLite they read one snapshot, do not wait for a writer (in WAL mode), and a write fails with `DbException`:

```java
int[] totals = db.inTransaction(TxMode.READ_ONLY, tx -> new int[] {
    tx.queryOne("select count(*) from seats", rs -> rs.getInt(1)).orElseThrow(),
    tx.queryOne("select count(*) from seats where status = 'SOLD'", rs -> rs.getInt(1)).orElseThrow()
});
```

On other databases it sets the JDBC read-only flag, and the isolation level decides whether the queries share a snapshot.

## Optimistic locking

`updateExpecting(sql, expectedRows, args...)` runs an update and throws `OptimisticLockException` (a `DbException`) unless it touched exactly `expectedRows`. Use it with a version column so a concurrent change fails loudly:

```java
try {
    db.updateExpecting(
            "update seats set status = 'SOLD', version = version + 1 where id = ? and version = ?",
            1, seatId, seenVersion);
} catch (OptimisticLockException e) {
    // someone else changed the row; reload and retry, or report a conflict
}
```

`db.updateExpecting` runs in its own transaction. Inside `inTransaction`, call `tx.updateExpecting(...)` and the throw rolls back everything the transaction did. Map the exception to a `409` with `app.onError(OptimisticLockException.class, e -> Reply.status(409, "Conflict"))`.

## Dry-run transactions

`inDryRunTransaction(tx -> ...)` and `inDryRunTransaction(TxMode, tx -> ...)` run your function in a transaction that is **always rolled back**, and return what the function computed. Use them to preview SQL effects in a [plan and apply](plan-apply.md) flow:

```java
int refund = plan.isDryRun()
        ? db.inDryRunTransaction(tx -> cancelOrder(tx, id))
        : db.inTransaction(tx -> cancelOrder(tx, id));
```

A throw also rolls back. Reads inside the function see the uncommitted changes, so the preview reflects what would really happen, including constraint failures. The same caution about not using the pool inside the function applies.

## Timing queries

`onQuery` registers a listener that receives a `QueryEvent(sql, durationMs, rowsAffected, errorClass)` for every statement:

```java
db.onQuery(e -> {
    if (e.durationMs() > 200 || e.errorClass() != null) {
        System.err.println("slow or failed SQL (" + e.durationMs() + " ms): " + e.sql());
    }
});
```

- `sql` is the SQL text with `?` placeholders. Bind values are never included, so secrets in parameters do not leak.
- `rowsAffected` is the row count (rows returned for queries) and `-1` on failure; `errorClass` is the exception class name, or `null` on success.
- Events cover direct `Db` calls and calls through `tx` in `inTransaction` and `inDryRunTransaction`.
- Timing is **per statement, measured when the statement runs**, before the enclosing transaction commits or rolls back. A statement can be reported as successful and its transaction can still roll back later.
- With no listener there is no timing overhead. A listener that throws is logged and ignored; it never fails the query. Pass `null` to remove it.

## SQLite notes

- Use `jdbc:sqlite:path/to/file.db`. Each pooled connection opens the file; for tests, a file in a temp directory is more predictable than `:memory:` because in-memory databases are per connection.
- Add `?busy_timeout=5000` to the URL and use `TxMode.IMMEDIATE` for read-then-write transactions.
- SQLite allows one writer at a time. A pool larger than a handful of connections does not add write throughput.
- `DbSnapshots` (below) and `Db.inTransaction(TxMode.IMMEDIATE, ...)` have SQLite-specific behaviour; other databases are supported by the rest of the API through JDBC.

## Development snapshots

`DbSnapshots` copies, compares and restores a SQLite file database. It is meant for local development, where an agent or a developer wants to reset data between experiments. The dev plane wires it up for you (see [Hot swap and the dev plane](dev-plane.md#database-state)).

```java
import in.jolt.db.DbSnapshots;
import java.nio.file.Path;

try (DbSnapshots snaps = DbSnapshots.open("jdbc:sqlite:notes.db", Path.of(".jolt-snapshots"))) {
    snaps.snapshot("before");          // writes .jolt-snapshots/before.db
    // ... exercise the app ...
    var diff = snaps.diff("before");   // per table: added, removed, updated, up to 3 samples
    diff.tables().forEach(t -> System.out.println(t.table() + " +" + t.added() + " -" + t.removed() + " ~" + t.updated()));
    snaps.restore("before");           // make tables equal the snapshot again
}
```

| Method | Behaviour |
|--------|-----------|
| `DbSnapshots.open(jdbcUrl, snapshotDir)` | Only `jdbc:sqlite:` file URLs; in-memory databases are rejected (`IllegalArgumentException`). |
| `snapshot(name)` | Copies the database to `<dir>/<name>.db`, replacing an existing snapshot of that name. Names match `[A-Za-z0-9_-]{1,64}`. |
| `diff(since)` | A `Diff` with a `TableDiff(table, added, removed, updated, samples)` for each changed table. `isEmpty()` and `toMap()` are available. Large values in samples are truncated. |
| `restore(name)` | Makes every user table present in both the database and the snapshot equal the snapshot's rows. |
| `names()` | Sorted snapshot names. |

The `jolt_schema_history` and `jolt_feature_schema_history` tables are excluded from diffs. Do not use snapshots in production.

## Testing it

Use a temporary SQLite file so tests are isolated and fast:

```java
import in.jolt.db.Db;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NotesDbTest {
    @TempDir Path dir;
    Db db;

    @BeforeEach
    void open() {
        db = Db.open("jdbc:sqlite:" + dir.resolve("t.db") + "?busy_timeout=5000");
        db.update("create table items(id integer primary key, qty integer)");
        db.update("insert into items(id, qty) values (1, 10)");
    }

    @AfterEach
    void close() {
        db.close();
    }

    @Test
    void dryRunDoesNotPersist() {
        int inside = db.inDryRunTransaction(tx -> {
            tx.update("update items set qty = 99 where id = 1");
            return tx.queryOne("select qty from items where id = 1", rs -> rs.getInt(1)).orElse(0);
        });
        assertEquals(99, inside);
        assertEquals(10, db.queryOne("select qty from items where id = 1", rs -> rs.getInt(1)).orElse(0));
    }
}
```

Assert `db.inUse()` is `0` after failures to catch leaked connections. See [Testing](testing.md) for HTTP-level tests.

## See also

- [Migrations](migrations.md): versioned SQL scripts.
- [Plan and apply](plan-apply.md): previews with `inDryRunTransaction`.
- [Async actions](async-actions.md): `DbActionStore`.
- [Hot swap and the dev plane](dev-plane.md): snapshot endpoints.
