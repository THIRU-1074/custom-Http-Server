package in.jolt.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DryRunTransactionTest {

    @TempDir Path dir;
    Db db;

    @BeforeEach
    void open() {
        db = Db.open("jdbc:sqlite:" + dir.resolve("dry.db") + "?busy_timeout=5000");
        db.update("create table items(id integer primary key, name text, qty integer)");
        db.update("insert into items(id, name, qty) values (1, 'alpha', 10)");
        db.update("insert into items(id, name, qty) values (2, 'beta', 20)");
    }

    @AfterEach
    void close() {
        db.close();
    }

    @Test
    void dryRunSeesInsertUpdateDeleteInsideTransactionThenRollsBackAllChanges() {
        List<String> preview =
                db.inDryRunTransaction(
                        tx -> {
                            tx.insert("insert into items(id, name, qty) values (3, 'gamma', 30)");
                            tx.update("update items set qty = 99 where id = 1");
                            tx.update("delete from items where id = 2");
                            return tx.query(
                                    "select name || ':' || qty from items order by id",
                                    rs -> rs.getString(1));
                        });

        assertEquals(List.of("alpha:99", "gamma:30"), preview);
        assertEquals(0, db.inUse());

        List<String> persisted =
                db.query("select name || ':' || qty from items order by id", rs -> rs.getString(1));
        assertEquals(List.of("alpha:10", "beta:20"), persisted);
    }

    @Test
    void dryRunImmediateModeRollsBackAndReleasesConnection() {
        int countInside =
                db.inDryRunTransaction(
                        TxMode.IMMEDIATE,
                        tx -> {
                            tx.update("insert into items(id, name, qty) values (4, 'delta', 40)");
                            return tx.queryOne("select count(*) from items", rs -> rs.getInt(1))
                                    .orElse(0);
                        });

        assertEquals(3, countInside);
        assertEquals(0, db.inUse());
        assertEquals(2, db.queryOne("select count(*) from items", rs -> rs.getInt(1)).orElse(0));
    }

    @Test
    void dryRunRollsBackOnException() {
        assertThrows(
                IllegalStateException.class,
                () ->
                        db.inDryRunTransaction(
                                TxMode.IMMEDIATE,
                                tx -> {
                                    tx.update(
                                            "insert into items(id, name, qty) values (5, 'eps', 50)");
                                    throw new IllegalStateException("preview aborted");
                                }));

        assertEquals(0, db.inUse());
        assertEquals(2, db.queryOne("select count(*) from items", rs -> rs.getInt(1)).orElse(0));
    }

    @Test
    void escapedSqlThrowsAndPoolRestoresAutoCommitForSubsequentCommit() {
        Sql[] escaped = new Sql[1];
        try (Db single =
                Db.open(
                        "jdbc:sqlite:" + dir.resolve("single.db") + "?busy_timeout=5000",
                        1,
                        Duration.ofSeconds(1))) {
            single.update("create table items(id integer primary key, name text)");
            single.inDryRunTransaction(
                    tx -> {
                        escaped[0] = tx;
                        tx.insert("insert into items(name) values (?)", "ghost");
                        return null;
                    });
            assertThrows(
                    IllegalStateException.class,
                    () -> escaped[0].query("select name from items", rs -> rs.getString(1)));

            single.insert("insert into items(name) values (?)", "real");
            assertEquals(
                    List.of("real"), single.query("select name from items", rs -> rs.getString(1)));
        }
    }

    @Test
    void failedRollbackDiscardsBrokenConnectionInsteadOfReturningItDirty() {
        AtomicInteger opened = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        AtomicBoolean failRollback = new AtomicBoolean();

        Db.Factory factory =
                () -> {
                    opened.incrementAndGet();
                    Connection real =
                            DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("broken.db"));
                    return (Connection)
                            Proxy.newProxyInstance(
                                    getClass().getClassLoader(),
                                    new Class<?>[] {Connection.class},
                                    (p, m, a) -> {
                                        if (m.getName().equals("rollback") && failRollback.get()) {
                                            throw new SQLException("rollback failed");
                                        }
                                        if (m.getName().equals("close")) {
                                            closes.incrementAndGet();
                                        }
                                        try {
                                            return m.invoke(real, a);
                                        } catch (InvocationTargetException e) {
                                            throw e.getCause();
                                        }
                                    });
                };

        try (Db pool = Db.open(factory, 1, Duration.ofSeconds(1))) {
            pool.update("create table if not exists items(id integer primary key, name text)");
            failRollback.set(true);
            assertThrows(
                    DbException.class,
                    () ->
                            pool.inDryRunTransaction(
                                    tx -> {
                                        tx.update("insert into items(name) values (?)", "bad");
                                        return null;
                                    }));
            assertTrue(closes.get() >= 1);
            assertEquals(0, pool.inUse());

            failRollback.set(false);
            pool.insert("insert into items(name) values (?)", "clean");
            assertEquals(2, opened.get());
            assertEquals(
                    List.of("clean"), pool.query("select name from items", rs -> rs.getString(1)));
        }
    }
}
