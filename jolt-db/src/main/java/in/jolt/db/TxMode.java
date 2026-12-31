package in.jolt.db;

/** How {@link Db#inTransaction(TxMode, Tx)} begins a transaction. */
public enum TxMode {
    /** The driver default: locks are taken on first use. */
    DEFERRED,
    /** Takes the write lock at begin (SQLite BEGIN IMMEDIATE); other databases use DEFERRED. */
    IMMEDIATE,
    /**
     * Several queries over one snapshot; a write fails with a {@link DbException}. Uses {@code
     * PRAGMA query_only} on SQLite and {@link java.sql.Connection#setReadOnly} elsewhere, where the
     * isolation level decides whether the queries share a snapshot.
     */
    READ_ONLY
}
