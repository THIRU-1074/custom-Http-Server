# Migrations

`Migrations` in `jolt-db` applies versioned SQL files to your database, in order, once each, and records what ran. It supports a classpath folder or a directory, per-feature namespaces so slices can own their schema, adopting an existing database, and read-only checks you can use in health endpoints and CI.

It is forward-only: there are no down migrations. To change the schema, add a new version.

## A minimal example

Put SQL files in `src/main/resources/db/migrations`:

```text
src/main/resources/db/migrations/
  V1__create_notes.sql
  V2__add_note_index.sql
```

```sql
-- V1__create_notes.sql
create table notes (
  id integer primary key,
  text text not null
);
```

```sql
-- V2__add_note_index.sql
create index idx_notes_text on notes(text);
```

Run them at startup, before you listen:

```java
import in.jolt.App;
import in.jolt.Jolt;
import in.jolt.db.Db;
import in.jolt.db.Migrations;

public class Main {
    public static void main(String[] args) {
        Db db = Db.open("jdbc:sqlite:notes.db?busy_timeout=5000");

        var applied = Migrations.runClasspath(db, "db/migrations");
        applied.forEach(m -> System.out.println("applied V" + m.version() + " " + m.name()));

        App app = Jolt.create();
        app.onStop(db::close);
        app.listen(8080).closeOnShutdown();
    }
}
```

`run` returns the migrations it applied this time, in order (`List<Migrations.Applied>` with `version` and `name`). On the second start the list is empty.

## File naming

Files must be named `V<number>__<name>.sql`: a capital `V`, a version number, two underscores, a name, `.sql`. Examples: `V1__init.sql`, `V12__add_orders.sql`. Files without a `.sql` extension are ignored; a `.sql` file with any other name fails with `bad migration name`. Two files with the same version and different content fail with `duplicate version`.

- Versions are ordered numerically, so `V10` comes after `V2`.
- A version lower than one already applied is rejected as **out of order**. Always add new migrations with a higher number than the latest applied.
- Each file runs in its own transaction and may contain several statements separated by semicolons. Semicolons inside quotes, comments and `$$ ... $$` bodies are respected.
- For triggers and procedures that need a different separator, put `-- jolt:delimiter //` on its own line; the delimiter changes from that point.
- Migration files are trusted static SQL. A literal `?` is not treated as a parameter.

## Sources

| Method | Source |
|--------|--------|
| `Migrations.run(db, Path dir)` | A directory on disk. |
| `Migrations.runClasspath(db, "db/migrations")` | A classpath folder, whether a directory or inside a jar. Fails with `DbException` if the folder has no migrations. |
| `Migrations.runNamespace(db, namespace, Path dir)` | A directory, scoped to a namespace. |
| `Migrations.runClasspathNamespace(db, namespace, folder)` | A classpath folder, scoped to a namespace. |

Each also takes a trailing `Duration lockTimeout` (default 30 seconds).

## Checksums and immutability

When a migration is applied, Jolt stores its SHA-256 checksum, computed after normalising line endings to `\n`, removing a leading byte-order mark and trailing whitespace. On every later run it compares the stored checksum with the file.

If a file changed after it was applied, the run fails with `migration V3__x.sql changed after it was applied; add a new version instead`. Never edit an applied migration; add `V4` instead. Because line endings are normalised, checking out the repository on Windows does not cause false mismatches.

If a migration fails partway, its history row records the failure. The failed script's transaction is rolled back. On databases with transactional DDL nothing is left behind. Where DDL commits implicitly (MySQL, for example), later runs report `failed earlier and left a partial state`; repair the schema by hand and delete that history row.

## Locking

Each migration is applied in an `IMMEDIATE` transaction with the lock timeout. If several instances start at once, one applies a migration while the others wait up to `lockTimeout`; when they get the lock they see it is already recorded and skip it. A runner that cannot get the lock in time fails with `DbException`. History is stored in `jolt_schema_history`.

## Namespaced migrations (feature-owned)

A [Feature](features.md) can own its schema. Namespaced migrations keep their history separately in `jolt_feature_schema_history(namespace, version, ...)`, so two features can both have a `V1`.

```java
import in.jolt.Feature;
import in.jolt.FeatureContext;

public final class TodoFeature implements Feature {
    @Override public String name() { return "todos"; }
    @Override public String basePath() { return "/todos"; }

    @Override
    public String migrationsPath() {
        return "db/features/todos";   // documentation only: Jolt does not run it for you
    }

    @Override
    public void register(FeatureContext ctx) { /* routes */ }
}
```

```java
Migrations.runClasspathNamespace(db, "todos", "db/features/todos");
Migrations.runClasspathNamespace(db, "billing", "db/features/billing");
```

`Feature.migrationsPath()` is metadata exposed through `app.features()`; you still call a `run*Namespace` method yourself, usually in `main` before `app.feature(...)`. Namespaces must match `[a-z][a-z0-9_-]{0,63}`, the same rule as feature names. Pick table names that include the feature, such as `todos_item`, because all features share one database schema.

You can mix plain `run*` (namespace-less) migrations and namespaced ones in the same database.

## Adopting an existing database

When you add `jolt-db` migrations to a database that already has its schema, use `baseline*` to record versions as applied without running their SQL:

```java
// the database already contains everything up to V3
Migrations.baselineClasspath(db, "db/migrations", 3);
// from now on, run() applies V4 and later
Migrations.runClasspath(db, "db/migrations");
```

| Method | Source |
|--------|--------|
| `baseline(db, Path dir, maxVersion)` | Directory. |
| `baselineClasspath(db, folder, maxVersion)` | Classpath. |
| `baselineNamespace(db, namespace, Path dir, maxVersion)` | Namespaced directory. |
| `baselineClasspathNamespace(db, namespace, folder, maxVersion)` | Namespaced classpath. |

`baseline` records every script up to and including `maxVersion` that is not yet in history, leaves higher versions untouched, and verifies checksums of the ones already recorded. A negative `maxVersion` throws `IllegalArgumentException`. It returns the list it recorded and does nothing on a second call. Make sure the baseline files really match your live schema; Jolt cannot check that.

## Read-only checks: status and validate

Two families inspect without changing anything:

| Method | What it does |
|--------|--------------|
| `status(db, dir)`, `statusClasspath`, `statusNamespace`, `statusClasspathNamespace` | Returns a `MigrationStatus` snapshot. It never creates the history table; on an unmigrated database everything is pending. |
| `validate(db, dir)`, `validateClasspath`, `validateNamespace`, `validateClasspathNamespace` | Checks file names, duplicate versions, SQL quote, comment and `$$` structure, failed history rows, checksum drift, and out-of-order pending versions. Throws `DbException` on the first problem, otherwise returns the `MigrationStatus`. |

`MigrationStatus` has `applied()` (`version`, `name`, `checksum`, `appliedAt`), `pending()` (`version`, `name`, `file`) and `mismatches()` (`version`, `name`, `expectedChecksum`, `actualChecksum`; the actual value is `FAILED` for an incomplete history row). Two helpers summarise it:

| Method | `true` when |
|--------|-------------|
| `isUpToDate()` | Nothing pending and no mismatches. |
| `isValid()` | No checksum mismatches or failed rows (pending migrations are fine). |

### In a health check

A feature can report schema health under `<feature>.schema`:

```java
@Override
public void register(FeatureContext ctx) {
    ctx.health("schema", () ->
            Migrations.statusClasspathNamespace(db, "todos", "db/features/todos").isUpToDate());
}
```

For a whole app, `app.health("schema", () -> Migrations.statusClasspath(db, "db/migrations").isUpToDate())`. Health checks run with a timeout (2 seconds by default) and report `UP` or `DOWN` without details. See [Observability](observability.md).

### In CI

Fail the build when scripts are invalid or when an applied migration was edited. Run `validate` against a database restored from production-like state, or a fresh one:

```java
import in.jolt.db.Db;
import in.jolt.db.Migrations;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertTrue;

class MigrationsTest {
    @TempDir Path dir;

    @Test
    void migrationsApplyCleanlyAndAreValid() {
        try (Db db = Db.open("jdbc:sqlite:" + dir.resolve("ci.db") + "?busy_timeout=5000")) {
            Migrations.runClasspath(db, "db/migrations");
            var status = Migrations.validateClasspath(db, "db/migrations");
            assertTrue(status.isUpToDate(), () -> "pending: " + status.pending());
        }
    }
}
```

## Testing it

The test above applies every migration to a throwaway database, which catches syntax errors, naming mistakes and bad ordering before they reach a real environment. Pair it with a test that boots your `App` against that database. See [Testing](testing.md).

## See also

- [Database](database.md): `Db`, transactions, snapshots.
- [Features and capabilities](features.md): `migrationsPath()` and feature ownership.
- [Observability](observability.md): health checks.
