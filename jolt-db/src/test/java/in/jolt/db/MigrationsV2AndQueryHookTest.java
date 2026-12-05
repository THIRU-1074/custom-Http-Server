package in.jolt.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.db.Migrations.Applied;
import in.jolt.db.Migrations.ChecksumMismatch;
import in.jolt.db.Migrations.MigrationStatus;
import in.jolt.db.Migrations.PendingMigration;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MigrationsV2AndQueryHookTest {

    @TempDir Path dir;
    Path sql;
    Db db;

    @BeforeEach
    void open() throws IOException {
        sql = Files.createDirectory(dir.resolve("sql"));
        db = Db.open("jdbc:sqlite:" + dir.resolve("test.db") + "?busy_timeout=10000");
    }

    @AfterEach
    void close() {
        db.close();
    }

    private void file(String name, String body) throws IOException {
        Files.writeString(sql.resolve(name), body);
    }

    @Test
    void baselineDirectoryPreservesExistingSchemaAndSkipsOnSubsequentRun() throws IOException {
        db.update("create table users(id integer primary key, name text)");
        db.update("insert into users(id, name) values (1, 'legacy')");

        file(
                "V1__init.sql",
                "create table users(id integer primary key, name text);"
                        + " insert into users(id, name) values (2, 'from-v1');");
        file("V2__roles.sql", "create table roles(id integer primary key, name text);");

        List<Applied> baselined = Migrations.baseline(db, sql, 1);
        assertEquals(List.of(new Applied(1, "init")), baselined);
        assertEquals(
                List.of("legacy"),
                db.query("select name from users order by id", rs -> rs.getString(1)));
        assertFalse(db.tableExists("roles"));

        assertEquals(List.of(), Migrations.baseline(db, sql, 1, Duration.ofSeconds(5)));

        List<Applied> ran = Migrations.run(db, sql);
        assertEquals(List.of(new Applied(2, "roles")), ran);
        assertTrue(db.tableExists("roles"));
        assertEquals(
                List.of("legacy"),
                db.query("select name from users order by id", rs -> rs.getString(1)));
    }

    @Test
    void baselineRejectsNegativeMaxVersionAndChecksumDrift() throws IOException {
        assertThrows(IllegalArgumentException.class, () -> Migrations.baseline(db, sql, -1));
        assertThrows(
                IllegalArgumentException.class,
                () -> Migrations.baselineClasspath(db, "db/migrations", -1));
        assertThrows(
                IllegalArgumentException.class,
                () -> Migrations.baselineNamespace(db, "billing", sql, -1));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        Migrations.baselineClasspathNamespace(
                                db, "billing", "db/features/billing", -1));

        file("V1__init.sql", "create table a(id integer);");
        Migrations.baseline(db, sql, 1);

        file("V1__init.sql", "create table a(id integer, extra text);");
        var drifted = assertThrows(DbException.class, () -> Migrations.baseline(db, sql, 1));
        assertTrue(drifted.getMessage().contains("V1__init.sql"), drifted.getMessage());
        assertTrue(drifted.getMessage().contains("changed"), drifted.getMessage());
    }

    @Test
    void baselineClasspathAndNamespacesOperateIndependently() throws IOException {
        db.update("create table movie(id integer primary key, title text)");
        db.update("insert into movie(title) values ('legacy')");

        assertEquals(
                List.of(new Applied(1, "movie")),
                Migrations.baselineClasspath(db, "db/migrations", 1, Duration.ofSeconds(5)));
        assertFalse(db.tableExists("seat"));
        assertEquals(List.of(new Applied(2, "seat")), Migrations.runClasspath(db, "db/migrations"));
        assertEquals(
                List.of("legacy"),
                db.query("select title from movie order by id", rs -> rs.getString(1)));

        db.update("create table feature_billing_invoice(id integer primary key, amount integer)");
        db.update("insert into feature_billing_invoice(id, amount) values (1, 999)");
        assertEquals(
                List.of(new Applied(1, "init")),
                Migrations.baselineClasspathNamespace(
                        db, "billing", "db/features/billing", 1, Duration.ofSeconds(5)));
        assertEquals(
                List.of(), Migrations.runClasspathNamespace(db, "billing", "db/features/billing"));
        assertEquals(
                999,
                db.queryOne(
                                "select amount from feature_billing_invoice where id = 1",
                                rs -> rs.getInt(1))
                        .orElseThrow());

        Path nsDir = Files.createDirectories(dir.resolve("ns"));
        Files.writeString(nsDir.resolve("V1__a.sql"), "create table ns_a(id integer);");
        Files.writeString(nsDir.resolve("V2__b.sql"), "create table ns_b(id integer);");
        assertEquals(
                List.of(new Applied(1, "a")), Migrations.baselineNamespace(db, "orders", nsDir, 1));
        assertFalse(db.tableExists("ns_a"));
        assertEquals(List.of(new Applied(2, "b")), Migrations.runNamespace(db, "orders", nsDir));
        assertTrue(db.tableExists("ns_b"));

        MigrationStatus bookingStatus =
                Migrations.statusClasspathNamespace(db, "booking", "db/features/booking");
        assertTrue(bookingStatus.applied().isEmpty());
        assertEquals(
                List.of(new PendingMigration(1, "init", "V1__init.sql")), bookingStatus.pending());
    }

    @Test
    void statusIsReadOnlyAndReportsFreshPartialFullMismatchAndFailedRows() throws IOException {
        file("V1__a.sql", "create table a(id integer);");
        file("V2__b.sql", "create table b(id integer);");

        MigrationStatus fresh = Migrations.status(db, sql);
        assertFalse(db.tableExists("jolt_schema_history"));
        assertTrue(fresh.applied().isEmpty());
        assertEquals(2, fresh.pending().size());
        assertTrue(fresh.mismatches().isEmpty());
        assertTrue(fresh.isValid());
        assertFalse(fresh.isUpToDate());

        Migrations.baseline(db, sql, 1);
        MigrationStatus partial = Migrations.status(db, sql);
        assertEquals(1, partial.applied().size());
        assertEquals(List.of(new PendingMigration(2, "b", "V2__b.sql")), partial.pending());
        assertTrue(partial.isValid());
        assertFalse(partial.isUpToDate());

        Migrations.run(db, sql);
        MigrationStatus upToDate = Migrations.status(db, sql);
        assertEquals(2, upToDate.applied().size());
        assertTrue(upToDate.pending().isEmpty());
        assertTrue(upToDate.mismatches().isEmpty());
        assertTrue(upToDate.isValid());
        assertTrue(upToDate.isUpToDate());

        String oldChecksum = upToDate.applied().getFirst().checksum();
        String modifiedSql = "create table a(id integer, extra text);";
        file("V1__a.sql", modifiedSql);
        MigrationStatus drifted = Migrations.status(db, sql);
        assertFalse(drifted.isValid());
        assertFalse(drifted.isUpToDate());
        assertEquals(
                List.of(
                        new ChecksumMismatch(
                                1,
                                "a",
                                oldChecksum,
                                Migrations.checksum(Migrations.normalize(modifiedSql)))),
                drifted.mismatches());

        Path brokenDir = Files.createDirectories(dir.resolve("broken"));
        Files.writeString(
                brokenDir.resolve("V1__bad.sql"),
                "create table br(id integer); commit; insert into missing_tbl values (1);");
        MigrationStatus nsFresh = Migrations.statusNamespace(db, "broken", brokenDir);
        assertFalse(db.tableExists("jolt_feature_schema_history"));
        assertFalse(nsFresh.isUpToDate());

        assertThrows(DbException.class, () -> Migrations.runNamespace(db, "broken", brokenDir));
        MigrationStatus nsFailed = Migrations.statusNamespace(db, "broken", brokenDir);
        assertFalse(nsFailed.isValid());
        assertEquals(1, nsFailed.mismatches().size());
        assertEquals("FAILED", nsFailed.mismatches().getFirst().actualChecksum());

        try (Db cpDb =
                Db.open("jdbc:sqlite:" + dir.resolve("cp-status.db") + "?busy_timeout=10000")) {
            MigrationStatus cpStatus = Migrations.statusClasspath(cpDb, "db/migrations");
            assertEquals(2, cpStatus.pending().size());
            assertFalse(cpDb.tableExists("jolt_schema_history"));
            assertFalse(cpDb.tableExists("movie"));
        }
    }

    @Test
    void validateAcceptsValidStatesAndRejectsDriftOutOfOrderSyntaxAndFailedRows()
            throws IOException {
        file("V1__a.sql", "create table a(id integer);");
        file(
                "V2__b.sql",
                "create table b(v text);\n"
                        + "insert into b values ('ok;''still ok');\n"
                        + "/* block comment */ select $body$ x; $body$;");

        MigrationStatus freshValid = Migrations.validate(db, sql);
        assertFalse(db.tableExists("jolt_schema_history"));
        assertEquals(2, freshValid.pending().size());

        Migrations.run(db, sql);
        MigrationStatus appliedValid = Migrations.validate(db, sql);
        assertTrue(appliedValid.isUpToDate());

        try (Db cpDb =
                Db.open("jdbc:sqlite:" + dir.resolve("cp-validate.db") + "?busy_timeout=10000")) {
            assertTrue(Migrations.validateClasspath(cpDb, "db/migrations").isValid());
            assertTrue(
                    Migrations.validateClasspathNamespace(cpDb, "billing", "db/features/billing")
                            .isValid());
        }

        file("V1__a.sql", "create table a(id integer, changed integer);");
        var mismatch = assertThrows(DbException.class, () -> Migrations.validate(db, sql));
        assertTrue(mismatch.getMessage().contains("mismatch"), mismatch.getMessage());
        file("V1__a.sql", "create table a(id integer);");

        file("V0__early.sql", "create table z(id integer);");
        var outOfOrder = assertThrows(DbException.class, () -> Migrations.validate(db, sql));
        assertTrue(outOfOrder.getMessage().contains("out of order"), outOfOrder.getMessage());
        Files.delete(sql.resolve("V0__early.sql"));

        Path nsDir = Files.createDirectories(dir.resolve("nsval"));
        Files.writeString(nsDir.resolve("V1__unclosed_quote.sql"), "insert into a values ('oops);");
        var badQuote =
                assertThrows(
                        DbException.class, () -> Migrations.validateNamespace(db, "nsval", nsDir));
        assertTrue(badQuote.getMessage().contains("V1__unclosed_quote.sql"));

        Files.writeString(nsDir.resolve("V1__unclosed_quote.sql"), "create table x(id integer);");
        Files.writeString(nsDir.resolve("V2__unclosed_comment.sql"), "/* not closed");
        var badComment =
                assertThrows(
                        DbException.class, () -> Migrations.validateNamespace(db, "nsval", nsDir));
        assertTrue(badComment.getMessage().contains("V2__unclosed_comment.sql"));

        Files.writeString(nsDir.resolve("V2__unclosed_comment.sql"), "create table y(id integer);");
        Files.writeString(nsDir.resolve("V3__unclosed_dollar.sql"), "select $$ unclosed;");
        var badDollar =
                assertThrows(
                        DbException.class, () -> Migrations.validateNamespace(db, "nsval", nsDir));
        assertTrue(badDollar.getMessage().contains("V3__unclosed_dollar.sql"));

        Path failDir = Files.createDirectories(dir.resolve("failval"));
        Files.writeString(
                failDir.resolve("V1__bad.sql"),
                "create table f(id integer); commit; insert into nope values (1);");
        assertThrows(DbException.class, () -> Migrations.runNamespace(db, "failns", failDir));
        var partialErr =
                assertThrows(
                        DbException.class,
                        () -> Migrations.validateNamespace(db, "failns", failDir));
        assertTrue(partialErr.getMessage().contains("partial state"), partialErr.getMessage());
    }

    @Test
    void queryListenerRecordsTimingRowCountsErrorsAndNeverExposesBindParams() {
        db.update("create table items(id integer primary key, secret text not null)");
        List<QueryEvent> events = new ArrayList<>();
        db.onQuery(events::add);

        String secret = "s3cr3t-p@ss-999";
        long id1 = db.insert("insert into items(secret) values (?)", secret).orElseThrow();
        assertEquals(1L, id1);
        assertEquals(1, db.update("update items set secret = ? where id = ?", secret, id1));
        assertEquals(
                1,
                db.query("select id from items where secret = ?", rs -> rs.getInt(1), secret)
                        .size());
        assertTrue(
                db.queryOne("select id from items where id = ?", rs -> rs.getInt(1), 999)
                        .isEmpty());
        db.batch(
                "insert into items(secret) values (?)",
                List.of(new Object[] {secret}, new Object[] {secret}));

        db.inTransaction(
                tx -> {
                    tx.query("select id from items", rs -> rs.getInt(1));
                    tx.update("delete from items where id = ?", id1);
                    return null;
                });

        db.inDryRunTransaction(
                tx -> {
                    tx.insert("insert into items(secret) values (?)", secret);
                    return null;
                });

        assertEquals(8, events.size());
        assertEquals(1, events.get(0).rowsAffected());
        assertEquals(1, events.get(1).rowsAffected());
        assertEquals(1, events.get(2).rowsAffected());
        assertEquals(0, events.get(3).rowsAffected());
        assertEquals(2, events.get(4).rowsAffected());
        assertEquals(3, events.get(5).rowsAffected());
        assertEquals(1, events.get(6).rowsAffected());
        assertEquals(1, events.get(7).rowsAffected());
        for (QueryEvent e : events) {
            assertTrue(e.durationMs() >= 0);
            assertNull(e.errorClass());
            assertFalse(e.toString().contains(secret));
            assertFalse(e.sql().contains(secret));
        }

        events.clear();
        assertThrows(
                DbException.class,
                () -> db.update("insert into missing_tbl(secret) values (?)", secret));
        assertThrows(
                DbException.class,
                () ->
                        db.inTransaction(
                                tx ->
                                        tx.query(
                                                "select * from missing_tbl where secret = ?",
                                                rs -> 1,
                                                secret)));
        assertEquals(2, events.size());
        for (QueryEvent e : events) {
            assertEquals(-1, e.rowsAffected());
            assertNotNull(e.errorClass());
            assertFalse(e.toString().contains(secret));
            assertFalse(e.sql().contains(secret));
        }

        events.clear();
        db.onQuery(null);
        db.query("select count(*) from items", rs -> rs.getInt(1));
        assertTrue(events.isEmpty());
    }

    @Test
    void unsetOrClearedListenerSkipsTimingAndEventsOnEveryQueryPath() {
        AtomicInteger clockReads = new AtomicInteger();
        db.queryClock =
                () -> {
                    clockReads.incrementAndGet();
                    return System.nanoTime();
                };
        db.update("create table items(id integer primary key, name text)");
        exerciseEveryQueryPath();
        assertEquals(0, clockReads.get());

        List<QueryEvent> events = new ArrayList<>();
        db.onQuery(events::add);
        db.query("select id from items", rs -> rs.getInt(1));
        assertEquals(1, events.size());
        assertEquals(2, clockReads.get());

        db.onQuery(null);
        events.clear();
        clockReads.set(0);
        exerciseEveryQueryPath();
        assertEquals(0, clockReads.get());
        assertTrue(events.isEmpty());
    }

    private void exerciseEveryQueryPath() {
        long id = db.insert("insert into items(name) values (?)", "a").orElseThrow();
        db.update("update items set name = ? where id = ?", "b", id);
        db.query("select id from items", rs -> rs.getInt(1));
        db.queryOne("select id from items where id = ?", rs -> rs.getInt(1), id);
        db.batch("insert into items(name) values (?)", List.<Object[]>of(new Object[] {"c"}));
        db.inTransaction(
                tx -> {
                    tx.insert("insert into items(name) values (?)", "d");
                    tx.update("update items set name = ? where id = ?", "e", id);
                    tx.query("select id from items", rs -> rs.getInt(1));
                    tx.queryOne("select id from items where id = ?", rs -> rs.getInt(1), id);
                    tx.batch(
                            "insert into items(name) values (?)",
                            List.<Object[]>of(new Object[] {"f"}));
                    return null;
                });
        assertThrows(DbException.class, () -> db.query("select * from missing_tbl", rs -> 1));
    }

    @Test
    void throwingQueryListenerDoesNotBreakQueriesOrTransactions() {
        db.update("create table items(id integer primary key, name text)");
        db.onQuery(
                e -> {
                    throw new RuntimeException("listener failure");
                });

        db.insert("insert into items(name) values (?)", "alpha");
        int updated =
                db.inTransaction(
                        tx ->
                                tx.update(
                                        "update items set name = ? where name = ?",
                                        "beta",
                                        "alpha"));
        assertEquals(1, updated);
        assertEquals(
                List.of("beta"),
                db.query("select name from items order by id", rs -> rs.getString(1)));
        assertThrows(DbException.class, () -> db.query("select * from missing_tbl", rs -> 1));
    }
}
