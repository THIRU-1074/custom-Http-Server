package in.jolt.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(60)
class WriterGateTest {

    @TempDir Path dir;
    String url;
    Db db;
    Thread holder;
    final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void open() {
        url = "jdbc:sqlite:" + dir.resolve("w.db") + "?journal_mode=WAL&busy_timeout=8000";
        db = Db.open(url, 2, Duration.ofSeconds(5)).busyTimeout(Duration.ofSeconds(20));
        db.update("create table t(id integer primary key, name text)");
    }

    @AfterEach
    void close() throws InterruptedException {
        release.countDown();
        if (holder != null) holder.join();
        db.close();
    }

    int rows() {
        return db.queryOne("select count(*) from t", rs -> rs.getInt(1)).orElseThrow();
    }

    int pragma(Db on, String name) {
        return on.queryOne("pragma " + name, rs -> rs.getInt(1)).orElseThrow();
    }

    void holdWriteLock(Db on) throws InterruptedException {
        CountDownLatch held = new CountDownLatch(1);
        holder =
                Thread.ofVirtual()
                        .start(
                                () ->
                                        on.inTransaction(
                                                TxMode.IMMEDIATE,
                                                tx -> {
                                                    held.countDown();
                                                    return release.await(30, TimeUnit.SECONDS);
                                                }));
        held.await();
    }

    void awaitQueuedWriters(int n) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (db.queuedWriters() < n) {
            assertTrue(System.nanoTime() < deadline, "writers never queued");
            Thread.onSpinWait();
        }
    }

    @Test
    void waitingWritersLeaveConnectionsForReaders() throws Exception {
        holdWriteLock(db);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> writers = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                writers.add(
                        pool.submit(
                                () ->
                                        db.inTransaction(
                                                TxMode.IMMEDIATE,
                                                tx ->
                                                        tx.update(
                                                                "insert into t(name) values('i')"))));
            }
            writers.add(pool.submit(() -> db.update("insert into t(name) values('u')")));
            writers.add(pool.submit(() -> db.insert("insert into t(name) values('k')")));
            writers.add(
                    pool.submit(
                            () ->
                                    db.batch(
                                            "insert into t(name) values(?)",
                                            List.<Object[]>of(new Object[] {"b"}))));
            awaitQueuedWriters(6);
            assertEquals(1, db.inUse());
            assertEquals(0, rows());
            release.countDown();
            for (Future<?> w : writers) w.get();
        }
        assertEquals(6, rows());
        assertEquals(0, db.inUse());
    }

    @Test
    void busyTimeoutBoundsTheWaitInsideOnePool() throws Exception {
        db.busyTimeout(Duration.ofMillis(100));
        holdWriteLock(db);
        assertBusyWithin(db);
    }

    @Test
    void busyTimeoutOverridesTheDriversOwnWait() throws Exception {
        holdWriteLock(db);
        try (Db other = Db.open(url, 1, Duration.ofSeconds(2))) {
            other.busyTimeout(Duration.ofMillis(100));
            assertBusyWithin(other);
            assertEquals(8000, pragma(other, "busy_timeout"));
        }
    }

    private static void assertBusyWithin(Db on) {
        long start = System.nanoTime();
        var e =
                assertThrows(
                        DbException.class, () -> on.inTransaction(TxMode.IMMEDIATE, tx -> "never"));
        long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(waited >= 100 && waited < 5000, "waited " + waited + " ms");
        assertTrue(e.getMessage().startsWith("database busy: waited"), e.getMessage());
    }

    @Test
    void driverWaitIsRestoredAfterImmediateTransactions() {
        assertEquals("ok", db.inTransaction(TxMode.IMMEDIATE, tx -> "ok"));
        assertEquals(8000, pragma(db, "busy_timeout"));
        int inside =
                db.inTransaction(
                        TxMode.IMMEDIATE,
                        tx -> tx.queryOne("pragma busy_timeout", rs -> rs.getInt(1)).get());
        assertEquals(8000, inside);
    }

    @Test
    void interruptedWriterLeavesTheQueue() throws Exception {
        holdWriteLock(db);
        var failure = new java.util.concurrent.CompletableFuture<Throwable>();
        Thread waiter =
                Thread.ofVirtual()
                        .start(
                                () -> {
                                    try {
                                        db.update("insert into t(name) values('x')");
                                        failure.complete(null);
                                    } catch (Throwable t) {
                                        failure.complete(t);
                                    }
                                });
        awaitQueuedWriters(1);
        waiter.interrupt();
        assertTrue(failure.get(10, TimeUnit.SECONDS) instanceof DbException);
        assertEquals(0, db.queuedWriters());
    }

    @Test
    void failedWritesReleaseTheGate() {
        for (int i = 0; i < 3; i++) {
            assertThrows(DbException.class, () -> db.update("insert into missing values(1)"));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            db.inTransaction(
                                    TxMode.IMMEDIATE,
                                    tx -> {
                                        throw new IllegalStateException("boom");
                                    }));
        }
        assertEquals(1, db.update("insert into t(name) values('after')"));
    }

    @Test
    void readOnlySeesOneSnapshotAcrossQueries() throws Exception {
        db.update("insert into t(name) values('a')");
        int[] seen =
                db.inTransaction(
                        TxMode.READ_ONLY,
                        tx -> {
                            int before =
                                    tx.queryOne("select count(*) from t", rs -> rs.getInt(1)).get();
                            Thread.ofVirtual()
                                    .start(() -> db.update("insert into t(name) values('b')"))
                                    .join();
                            int after =
                                    tx.queryOne("select count(*) from t", rs -> rs.getInt(1)).get();
                            return new int[] {before, after};
                        });
        assertEquals(1, seen[0]);
        assertEquals(1, seen[1]);
        assertEquals(2, rows());
    }

    @Test
    void readOnlyRejectsWritesAndLeavesTheConnectionWritable() {
        try (Db one = Db.open(url, 1, Duration.ofSeconds(2))) {
            var e =
                    assertThrows(
                            DbException.class,
                            () ->
                                    one.inTransaction(
                                            TxMode.READ_ONLY,
                                            tx -> tx.update("insert into t(name) values('no')")));
            assertTrue(e.getMessage().contains("readonly"), e.getMessage());
            assertEquals("ok", one.inTransaction(TxMode.READ_ONLY, tx -> "ok"));
            assertEquals(0, pragma(one, "query_only"));
            assertEquals(1, one.update("insert into t(name) values('yes')"));
        }
        assertEquals(1, rows());
    }

    @Test
    void readOnlyDoesNotWaitForAWriter() throws Exception {
        holdWriteLock(db);
        int count =
                db.inTransaction(
                        TxMode.READ_ONLY,
                        tx -> tx.queryOne("select count(*) from t", rs -> rs.getInt(1)).get());
        assertEquals(0, count);
    }

    @Test
    void readOnlyUsesTheJdbcFlagOnOtherDatabases() throws Exception {
        List<String> calls = new ArrayList<>();
        try (Db fake = Db.open(() -> otherDb(calls), 1, Duration.ofSeconds(1))) {
            assertEquals("ok", fake.inTransaction(TxMode.READ_ONLY, tx -> "ok"));
            assertNull(fake.inTransaction(TxMode.DEFERRED, tx -> null));
        }
        assertEquals(List.of("setReadOnly true", "commit", "setReadOnly false", "commit"), calls);
    }

    @Test
    void otherDatabasesDoNotQueueWriters() throws Exception {
        Path a = dir.resolve("other.db");
        try (Db fake =
                Db.open(
                        () -> asOtherDb(DriverManager.getConnection("jdbc:sqlite:" + a), null),
                        2,
                        Duration.ofSeconds(1))) {
            CountDownLatch both = new CountDownLatch(2);
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<Boolean>> txs = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    txs.add(
                            pool.submit(
                                    () ->
                                            fake.inTransaction(
                                                    TxMode.IMMEDIATE,
                                                    tx -> {
                                                        both.countDown();
                                                        return both.await(10, TimeUnit.SECONDS);
                                                    })));
                }
                for (Future<Boolean> f : txs) assertTrue(f.get());
            }
            assertFalse(fake.queuedWriters() > 0);
        }
    }

    private java.sql.Connection otherDb(List<String> calls) throws java.sql.SQLException {
        return asOtherDb(DriverManager.getConnection(url), calls);
    }

    private java.sql.Connection asOtherDb(java.sql.Connection real, List<String> calls) {
        return (java.sql.Connection)
                java.lang.reflect.Proxy.newProxyInstance(
                        getClass().getClassLoader(),
                        new Class<?>[] {java.sql.Connection.class},
                        (p, m, args) ->
                                switch (m.getName()) {
                                    case "getMetaData" ->
                                            java.lang.reflect.Proxy.newProxyInstance(
                                                    getClass().getClassLoader(),
                                                    new Class<?>[] {
                                                        java.sql.DatabaseMetaData.class
                                                    },
                                                    (p2, m2, a2) -> "OtherDb");
                                    case "setReadOnly" -> {
                                        calls.add("setReadOnly " + args[0]);
                                        yield null;
                                    }
                                    case "commit" -> {
                                        if (calls != null) calls.add("commit");
                                        yield DbResilienceTest.call(real, m, args);
                                    }
                                    default -> DbResilienceTest.call(real, m, args);
                                });
    }
}
