# ADR 0046: SQLite writer queue and READ_ONLY transactions

## Status
Accepted. Amends ADR 0014.

## Context
Constitution rule 6 requires an ADR to grow the public API. Reviewing an application built on 0.6.0 showed two problems in `jolt-db` (#145, #146).

1. SQLite allows one writer. Waiting `IMMEDIATE` transactions each held a pooled connection and waited in the driver's `busy_timeout`, which blocks in native code and so holds the virtual thread's carrier. With 16 writers and 2 carriers, an unrelated `/ping` had a p50 of 51 ms and a p99 of 2,468 ms. Writers could starve and fail, and `busyTimeout(200ms)` waited about 5 s because the driver's own wait ran inside each attempt.
2. Applications used `TxMode.DEFERRED` to read several queries from one snapshot. Nothing stopped a write there, and a deferred transaction that turns into a writer fails under contention.

## Decision
- On SQLite, a `Db` lets one writer in at a time through a fair semaphore taken before a connection. It covers `IMMEDIATE` transactions, `update`, `insert`, `batch` and `updateExpecting` on `Db`. Waiting writers park, in order, without a connection.
- `busyTimeout` bounds the queue wait plus the lock wait of an `IMMEDIATE` transaction. While it takes the lock the driver's `busy_timeout` is 0 and Jolt retries with a parked backoff from 1 ms to 250 ms; the driver's value is restored before user code runs. A single statement queues for at most `queryTimeout`, or `busyTimeout` when no query timeout is set.
- Add `TxMode.READ_ONLY`. On SQLite it uses `PRAGMA query_only` with a deferred `BEGIN`, and resets the pragma before the connection returns to the pool; a connection that cannot be reset is dropped. Other databases use `Connection.setReadOnly`, and their isolation level decides whether queries share a snapshot.
- Other databases do not queue.

## Consequences
- Same test after the change, 2 carriers: p50 0.23 ms, p99 1.31 ms. With a single carrier there is no gain (54 ms before, 60 ms after), because the transactions themselves use that carrier.
- The queue is per `Db`. Two pools or two processes on one file still meet at SQLite's lock, where `IMMEDIATE` retries with backoff.
- A `DEFERRED` transaction that writes does not queue and can still wait in the driver. Use `IMMEDIATE` for transactions that write.
- The SQL itself still runs in native code and holds its carrier while it runs.
- `TxMode` has a new constant, so an exhaustive `switch` over it needs a new case.
