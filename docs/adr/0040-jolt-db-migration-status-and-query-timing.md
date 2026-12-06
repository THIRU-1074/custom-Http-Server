# ADR 0040: Jolt DB Migration Baseline, Status/Validation, and Opt-In Query Timing

## Status
Accepted.

## Context
Constitution rule 6 requires an ADR for new public API. Existing `jolt-db` migrations support forward-only `run*` and `runNamespace*` execution, but adopting `jolt-db` on an existing database lacks a way to record already-applied schema versions without re-running their SQL (#86), and startup health checks or CI pipelines lack read-only status inspection and pre-flight validation (#118). Additionally, application observability needs per-statement SQL execution timing and row counts without adding allocation overhead when disabled or leaking SQL bind parameter values.

## Decision
- Add `Migrations.baseline*` (`baseline`, `baselineClasspath`, `baselineNamespace`, `baselineClasspathNamespace`, each with optional `Duration lockTimeout`) to adopt existing schemas (#86):
  - Rejects `maxVersion < 0` with `IllegalArgumentException`.
  - Ensures `jolt_schema_history` or `jolt_feature_schema_history` exists and acquires an `IMMEDIATE` transaction lock.
  - Fails on any `success = false` history row, verifies checksums for already-recorded scripts with `version <= maxVersion`, and inserts `success = true` rows without executing SQL for unrecorded scripts up to `maxVersion`, leaving versions above `maxVersion` untouched.
- Add read-only `Migrations.status*` and `Migrations.validate*` (#118) along with `AppliedMigration`, `PendingMigration`, `ChecksumMismatch`, and `MigrationStatus` (`isUpToDate()`, `isValid()`):
  - `status*` checks `Db.tableExists(...)` before querying so unmigrated databases remain untouched (no history table creation).
  - `validate*` checks script naming, duplicate versions, SQL quote/comment/dollar-block structure (`validateSqlSyntax`), `success = false` partial rows, checksum drift, and out-of-order pending versions without mutating database state.
- Add opt-in query timing on `Db`:
  - `QueryEvent(String sql, long durationMs, int rowsAffected, String errorClass)` and `@FunctionalInterface QueryListener`.
  - `Db.onQuery(QueryListener)` registers or clears (`null`) a listener on both direct `Db` operations and transactional `Sql` operations (`inTransaction`, `inDryRunTransaction`).
  - When no listener is registered, queries take a zero-overhead fast path with no `System.nanoTime()` calls or event allocations.
  - Events never include SQL bind arguments or exception messages; `rowsAffected` is `-1` on failure (`Statement.SUCCESS_NO_INFO` batch entries fall back to batch row count), and listener exceptions are logged via `System.Logger` at `WARNING` without aborting SQL execution or transactions.

## Consequences
- `jolt-db` remains zero-runtime-dependency beyond the JDK and JDBC driver.
- Callers can adopt existing databases, inspect migration state safely in read-only checks, and wire slow-query logging or metrics without exposing sensitive bind values.
