package in.jolt.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.ToIntFunction;

/**
 * Small bounded JDBC connection pool with parameterized queries only. Callers wait on the pool, not
 * on a pinned carrier, but a driver that synchronizes internally can still pin virtual threads.
 * Close it to release every connection.
 */
public final class Db implements Sql, AutoCloseable {

    public static final int DEFAULT_SIZE = 8;
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration DEFAULT_QUERY_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration DEFAULT_BUSY_TIMEOUT = Duration.ofSeconds(5);
    public static final int DEFAULT_BATCH_CHUNK = 500;
    private static final long BACKOFF_START_MS = 10;
    private static final long BACKOFF_MAX_MS = 250;
    private static final System.Logger LOG = System.getLogger("in.jolt.db");

    @FunctionalInterface
    interface Factory {
        Connection open() throws SQLException;
    }

    private final Factory factory;
    private final Duration timeout;
    private final Semaphore permits;
    private final ConcurrentLinkedQueue<Connection> idle = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final int size;
    private volatile int queryTimeoutSeconds = (int) DEFAULT_QUERY_TIMEOUT.toSeconds();
    private volatile Duration busyTimeout = DEFAULT_BUSY_TIMEOUT;
    private volatile Boolean sqlite;
    private volatile QueryListener queryListener;
    LongSupplier queryClock = System::nanoTime;

    private Db(Factory factory, int size, Duration timeout) {
        if (size < 1) throw new IllegalArgumentException("pool size must be at least 1");
        this.factory = factory;
        this.size = size;
        this.timeout = timeout;
        this.permits = new Semaphore(size, true);
    }

    /** Opens a pool of up to 8 connections that waits up to 5 seconds for a free one. */
    public static Db open(String jdbcUrl) {
        return open(jdbcUrl, DEFAULT_SIZE, DEFAULT_TIMEOUT);
    }

    /**
     * Opens a pool of at most {@code size} connections; acquiring one waits up to {@code timeout}.
     */
    public static Db open(String jdbcUrl, int size, Duration timeout) {
        return new Db(() -> DriverManager.getConnection(jdbcUrl), size, timeout);
    }

    static Db open(Factory factory, int size, Duration timeout) {
        return new Db(factory, size, timeout);
    }

    /** Sets the per-statement timeout, 30 seconds by default. Zero disables it. */
    public Db queryTimeout(Duration limit) {
        if (limit.isNegative()) throw new IllegalArgumentException("timeout must not be negative");
        this.queryTimeoutSeconds =
                (int)
                        Math.min(
                                Integer.MAX_VALUE,
                                Math.max(limit.toSeconds(), limit.isZero() ? 0 : 1));
        return this;
    }

    /**
     * Sets an opt-in query timing listener, or {@code null} to clear it. Events describe statements
     * as executed, before any enclosing transaction commits or rolls back.
     */
    public Db onQuery(QueryListener listener) {
        this.queryListener = listener;
        return this;
    }

    @Override
    public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
        int t = queryTimeoutSeconds;
        QueryListener listener = queryListener;
        return withConnection(
                c ->
                        runTimed(
                                listener,
                                sql,
                                () -> Jdbc.query(c, t, sql, mapper, args),
                                List::size));
    }

    @Override
    public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... args) {
        int t = queryTimeoutSeconds;
        QueryListener listener = queryListener;
        return withConnection(
                c ->
                        runTimed(
                                listener,
                                sql,
                                () -> Jdbc.queryOne(c, t, sql, mapper, args),
                                Db::optionalRowsAffected));
    }

    @Override
    public int update(String sql, Object... args) {
        int t = queryTimeoutSeconds;
        QueryListener listener = queryListener;
        return withConnection(
                c -> runTimed(listener, sql, () -> Jdbc.update(c, t, sql, args), n -> n));
    }

    @Override
    public Optional<Long> insert(String sql, Object... args) {
        int t = queryTimeoutSeconds;
        QueryListener listener = queryListener;
        return withConnection(
                c ->
                        runTimed(
                                listener,
                                sql,
                                () -> Jdbc.insert(c, t, sql, args),
                                Db::optionalRowsAffected));
    }

    /** Runs the batch in one transaction, so it is all or nothing. */
    @Override
    public int[] batch(String sql, List<Object[]> rows) {
        return batch(sql, rows, DEFAULT_BATCH_CHUNK);
    }

    /** Like {@link #batch(String, List)}, sending {@code chunk} rows per round trip. */
    public int[] batch(String sql, List<Object[]> rows, int chunk) {
        int t = queryTimeoutSeconds;
        QueryListener listener = queryListener;
        return transact(
                TxMode.DEFERRED,
                busyTimeout,
                c ->
                        runTimed(
                                listener,
                                sql,
                                () -> Jdbc.batch(c, t, sql, rows, chunk),
                                Db::batchRowsAffected));
    }

    /** Runs in its own transaction and rolls back when the count differs. */
    @Override
    public void updateExpecting(String sql, int expectedRows, Object... args) {
        inTransaction(
                tx -> {
                    tx.updateExpecting(sql, expectedRows, args);
                    return null;
                });
    }

    /** Sets how long an IMMEDIATE transaction waits for a busy write lock, 5 seconds by default. */
    public Db busyTimeout(Duration limit) {
        if (limit.isNegative()) throw new IllegalArgumentException("timeout must not be negative");
        this.busyTimeout = limit;
        return this;
    }

    /**
     * Runs {@code tx} on one connection and commits. Any throwable rolls back and is rethrown;
     * checked exceptions are wrapped in {@link DbException}. Do not call this pool from inside
     * {@code tx}.
     */
    public <T> T inTransaction(Tx<T> tx) {
        return inTransaction(TxMode.DEFERRED, tx);
    }

    /**
     * Like {@link #inTransaction(Tx)}. {@link TxMode#IMMEDIATE} takes the write lock at begin on
     * SQLite, retrying with backoff while it is busy, then fails with a {@link DbException}. Other
     * databases behave as DEFERRED.
     */
    public <T> T inTransaction(TxMode mode, Tx<T> tx) {
        return runTx(mode, true, tx);
    }

    /**
     * Runs {@code tx} on one connection and always rolls back (never commits), returning the
     * computed preview. Any throwable also rolls back and is rethrown; checked exceptions are
     * wrapped in {@link DbException}. Do not call this pool from inside {@code tx}.
     */
    public <T> T inDryRunTransaction(Tx<T> tx) {
        return inDryRunTransaction(TxMode.DEFERRED, tx);
    }

    /** Like {@link #inDryRunTransaction(Tx)} with an explicit {@link TxMode}. */
    public <T> T inDryRunTransaction(TxMode mode, Tx<T> tx) {
        return runTx(mode, false, tx);
    }

    private <T> T runTx(TxMode mode, boolean commit, Tx<T> tx) {
        int t = queryTimeoutSeconds;
        return transact(
                mode,
                busyTimeout,
                commit,
                c -> {
                    ConnectionSql view = new ConnectionSql(c, t);
                    try {
                        return tx.run(view);
                    } finally {
                        view.end();
                    }
                });
    }

    <T> T transact(TxMode mode, Duration wait, ConnWork<T> work) {
        return transact(mode, wait, true, work);
    }

    <T> T transact(TxMode mode, Duration wait, boolean commit, ConnWork<T> work) {
        Connection c = acquire();
        boolean broken = false;
        boolean manual = false;
        boolean begun = false;
        try {
            manual = mode == TxMode.IMMEDIATE && isSqlite(c);
            if (manual) beginImmediate(c, wait);
            else c.setAutoCommit(false);
            begun = true;
            T result = work.run(c);
            if (commit) {
                if (manual) exec(c, "COMMIT");
                else c.commit();
            } else {
                if (manual) exec(c, "ROLLBACK");
                else c.rollback();
            }
            return result;
        } catch (Throwable e) {
            broken = ((!manual || begun) && !rollback(c, manual, e)) || connectionLost(c, e);
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            if (e instanceof RuntimeException re) throw re;
            if (e instanceof Error err) throw err;
            throw new DbException("transaction failed: " + e.getMessage(), e);
        } finally {
            release(c, broken);
        }
    }

    /** Number of connections currently checked out. */
    public int inUse() {
        return size - permits.availablePermits();
    }

    boolean tableExists(String tableName) {
        return withConnection(
                c -> {
                    try (var rs =
                            c.getMetaData().getTables(null, null, null, new String[] {"TABLE"})) {
                        while (rs.next()) {
                            String name = rs.getString("TABLE_NAME");
                            if (name != null && name.equalsIgnoreCase(tableName)) {
                                return true;
                            }
                        }
                        return false;
                    }
                });
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        Connection c;
        while ((c = idle.poll()) != null) closeQuietly(c);
    }

    private <T> T withConnection(SqlFunction<T> fn) {
        Connection c = acquire();
        boolean broken = false;
        try {
            return fn.apply(c);
        } catch (SQLException e) {
            broken = connectionLost(c, e);
            throw new DbException(e.getMessage(), e);
        } finally {
            release(c, broken);
        }
    }

    private Connection acquire() {
        if (closed.get()) throw new DbException("pool is closed");
        try {
            if (!permits.tryAcquire(timeout.toNanos(), TimeUnit.NANOSECONDS)) {
                throw new DbException("timed out after " + timeout + " waiting for a connection");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DbException("interrupted waiting for a connection", e);
        }
        try {
            Connection c;
            while ((c = idle.poll()) != null) {
                if (isUsable(c)) return c;
                closeQuietly(c);
            }
            return factory.open();
        } catch (SQLException | RuntimeException e) {
            permits.release();
            throw e instanceof DbException de
                    ? de
                    : new DbException("cannot open connection: " + e.getMessage(), e);
        }
    }

    private static boolean isUsable(Connection c) {
        try {
            return !c.isClosed() && c.isValid(1);
        } catch (SQLException e) {
            return false;
        }
    }

    private static boolean connectionLost(Connection c, Throwable e) {
        boolean sql = false;
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException s) {
                String state = s.getSQLState();
                if (state != null && state.startsWith("08")) return true;
                sql = true;
            }
        }
        return sql && !isUsable(c);
    }

    private void release(Connection c, boolean broken) {
        try {
            if (!broken && !c.getAutoCommit()) {
                c.rollback();
                c.setAutoCommit(true);
            }
            if (broken || closed.get()) closeQuietly(c);
            else idle.add(c);
        } catch (SQLException e) {
            closeQuietly(c);
        } finally {
            permits.release();
        }
        if (closed.get()) {
            Connection stale;
            while ((stale = idle.poll()) != null) closeQuietly(stale);
        }
    }

    private boolean isSqlite(Connection c) throws SQLException {
        Boolean known = sqlite;
        if (known == null) {
            String product = c.getMetaData().getDatabaseProductName();
            known = product != null && product.toLowerCase(Locale.ROOT).contains("sqlite");
            sqlite = known;
        }
        return known;
    }

    private static void beginImmediate(Connection c, Duration wait) throws SQLException {
        long start = System.nanoTime();
        long delay = BACKOFF_START_MS;
        while (true) {
            try {
                exec(c, "BEGIN IMMEDIATE");
                return;
            } catch (SQLException e) {
                if (!isBusy(e)) throw e;
                long left = wait.toMillis() - (System.nanoTime() - start) / 1_000_000;
                if (left <= 0) {
                    throw new DbException(
                            "database busy: waited "
                                    + (System.nanoTime() - start) / 1_000_000
                                    + " ms for the write lock",
                            e);
                }
                try {
                    Thread.sleep(Math.min(delay, left));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new DbException("interrupted waiting for the write lock", ie);
                }
                delay = Math.min(delay * 2, BACKOFF_MAX_MS);
            }
        }
    }

    static boolean isBusy(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException s) {
                int code = s.getErrorCode() & 0xFF;
                String m = s.getMessage() == null ? "" : s.getMessage();
                if (code == 5
                        || code == 6
                        || m.contains("SQLITE_BUSY")
                        || m.contains("SQLITE_LOCKED")
                        || m.contains("database is locked")
                        || m.contains("table is locked")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void exec(Connection c, String sql) throws SQLException {
        Jdbc.execute(c, sql);
    }

    private static boolean rollback(Connection c, boolean manual, Throwable cause) {
        try {
            if (manual) exec(c, "ROLLBACK");
            else c.rollback();
            return true;
        } catch (SQLException e) {
            cause.addSuppressed(e);
            return false;
        }
    }

    private static void closeQuietly(Connection c) {
        try {
            c.close();
        } catch (SQLException ignored) {
            // nothing left to release
        }
    }

    private <T> T runTimed(
            QueryListener listener, String sql, TimedCall<T> call, ToIntFunction<T> rowCounter)
            throws SQLException {
        if (listener == null) return call.run();
        long start = queryClock.getAsLong();
        try {
            T result = call.run();
            long durationMs = Math.max(0L, (queryClock.getAsLong() - start) / 1_000_000L);
            notifyListener(
                    listener, new QueryEvent(sql, durationMs, rowCounter.applyAsInt(result), null));
            return result;
        } catch (SQLException | RuntimeException e) {
            long durationMs = Math.max(0L, (queryClock.getAsLong() - start) / 1_000_000L);
            notifyListener(
                    listener, new QueryEvent(sql, durationMs, -1, e.getClass().getSimpleName()));
            throw e;
        }
    }

    private static void notifyListener(QueryListener listener, QueryEvent event) {
        try {
            listener.onQuery(event);
        } catch (Throwable t) {
            LOG.log(System.Logger.Level.WARNING, "query listener failed", t);
        }
    }

    private static int optionalRowsAffected(Optional<?> opt) {
        return opt.isPresent() ? 1 : 0;
    }

    private static int batchRowsAffected(int[] counts) {
        int sum = 0;
        for (int n : counts) {
            if (n == Statement.SUCCESS_NO_INFO) return counts.length;
            if (n > 0) sum += n;
        }
        return sum;
    }

    @FunctionalInterface
    private interface SqlFunction<T> {
        T apply(Connection c) throws SQLException;
    }

    @FunctionalInterface
    interface ConnWork<T> {
        T run(Connection c) throws Exception;
    }

    @FunctionalInterface
    private interface TimedCall<T> {
        T run() throws SQLException;
    }

    private final class ConnectionSql implements Sql {
        private final Connection c;
        private final int timeout;
        private volatile boolean ended;

        ConnectionSql(Connection c, int timeout) {
            this.c = c;
            this.timeout = timeout;
        }

        void end() {
            ended = true;
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            return wrap(sql, () -> Jdbc.query(c, timeout, sql, mapper, args), List::size);
        }

        @Override
        public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... args) {
            return wrap(
                    sql,
                    () -> Jdbc.queryOne(c, timeout, sql, mapper, args),
                    Db::optionalRowsAffected);
        }

        @Override
        public int update(String sql, Object... args) {
            return wrap(sql, () -> Jdbc.update(c, timeout, sql, args), n -> n);
        }

        @Override
        public Optional<Long> insert(String sql, Object... args) {
            return wrap(sql, () -> Jdbc.insert(c, timeout, sql, args), Db::optionalRowsAffected);
        }

        @Override
        public int[] batch(String sql, List<Object[]> rows) {
            return wrap(
                    sql,
                    () -> Jdbc.batch(c, timeout, sql, rows, DEFAULT_BATCH_CHUNK),
                    Db::batchRowsAffected);
        }

        private <T> T wrap(String sql, TimedCall<T> call, ToIntFunction<T> rowCounter) {
            if (ended) throw new IllegalStateException("transaction already ended");
            try {
                return runTimed(queryListener, sql, call, rowCounter);
            } catch (SQLException e) {
                throw new DbException(e.getMessage(), e);
            }
        }
    }
}
