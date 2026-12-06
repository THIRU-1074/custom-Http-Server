# ADR 0041: Dev State Snapshots, Row Diffs, and Restore

## Status
Accepted.

## Context
Agents iterating on persistence code spend turns writing SQL fixture setup and verification queries, and they leave local SQLite dev databases dirty between runs. Constitution rule 6 requires an ADR for the new public API (#121).

## Decision
1. **`DbSnapshots` in `jolt-db`**: `DbSnapshots.open(jdbcUrl, snapshotDir)` (SQLite URLs only) holds one dedicated JDBC connection.
   - `snapshot(name)` writes `VACUUM INTO <snapshotDir>/<name>.db`, replacing a snapshot of the same name.
   - `diff(since)` attaches the snapshot and compares every user table by primary key (by `rowid` when none is declared). It returns `Diff(since, tables)` of `TableDiff(table, added, removed, updated, samples)` with at most 3 sample rows per table; strings over 200 characters are truncated and blobs are shown as `<blob N bytes>`. `toMap()` is deterministic and JSON-ready.
   - `snapshot(name)` writes to a temp file and moves it into place, so a failed re-snapshot keeps the previous snapshot.
   - `restore(name)` replaces the rows of every table present on both sides in one transaction. Foreign keys are switched off for the duration and their previous setting is restored. User triggers are dropped and recreated inside the transaction, so they do not fire. Rowids of key-less tables are preserved, so a diff right after a restore is empty.
   - In-memory URLs are rejected, because a second connection would see a different, empty database.
   - `names()` lists snapshots; `close()` closes the connection and keeps the files.
   - `sqlite_*`, `jolt_schema_history` and `jolt_feature_schema_history` are always excluded.
   - Names must match `[A-Za-z0-9_-]{1,64}` and are checked before the filesystem is touched; unknown names throw `IllegalArgumentException`.
2. **Opt-in loopback endpoints in `HotSwapServer`**: `HotSwapOptions.stateDatabase(jdbcUrl)` exposes `GET /_jolt/dev/state`, `POST /_jolt/dev/state/snapshot?name=`, `GET /_jolt/dev/state/diff?since=` and `POST /_jolt/dev/state/restore?name=`. Snapshots live in a server-owned temp directory that is deleted on `close()`. Bad names return 400 and unknown snapshots 404.
3. `jolt-dev` depends on `jolt-db` as an **optional** dependency, and all `jolt-db` references sit in one class that loads only when state is configured, so `jolt-dev` keeps working without `jolt-db` at runtime. Optional dependencies are not transitive, so applications that use `jolt-dev` still gain no new dependency; this keeps the intent of #115's zero-new-dependency criterion.

## Consequences
- Diff samples never include bind values. They can include row data, so they are only served on the loopback dev plane and only when enabled.
- Snapshot and restore cost a full copy of the database, which suits local dev databases but not production data.
