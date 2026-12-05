package in.jolt.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.db.DbSnapshots.Diff;
import in.jolt.db.DbSnapshots.TableDiff;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DbSnapshotsTest {

    @TempDir Path dir;
    Db db;
    DbSnapshots snaps;

    @BeforeEach
    void open() {
        String url = "jdbc:sqlite:" + dir.resolve("app.db") + "?busy_timeout=10000";
        db = Db.open(url);
        db.update("create table users(id integer primary key, name text)");
        db.update("insert into users values (1, 'ann'), (2, 'bob'), (3, 'cy')");
        snaps = DbSnapshots.open(url, dir.resolve("snaps"));
    }

    @AfterEach
    void close() {
        snaps.close();
        db.close();
    }

    private TableDiff only(Diff d) {
        assertEquals(1, d.tables().size());
        return d.tables().get(0);
    }

    @Test
    void diffCountsAddedRemovedUpdatedWithSamples() {
        snaps.snapshot("base");
        db.update("insert into users values (4, 'dee')");
        db.update("delete from users where id = 1");
        db.update("update users set name = 'bobby' where id = 2");

        TableDiff t = only(snaps.diff("base"));
        assertEquals("users", t.table());
        assertEquals(1, t.added());
        assertEquals(1, t.removed());
        assertEquals(1, t.updated());
        assertEquals(3, t.samples().size());
        assertEquals("added", t.samples().get(0).get("op"));
        assertEquals(Map.of("id", 4, "name", "dee"), t.samples().get(0).get("row"));
        assertEquals(Map.of("id", 1, "name", "ann"), t.samples().get(1).get("row"));
        assertEquals(Map.of("id", 2, "name", "bobby"), t.samples().get(2).get("row"));
    }

    @Test
    void unchangedDatabaseDiffsEmpty() {
        snaps.snapshot("base");
        Diff d = snaps.diff("base");
        assertTrue(d.isEmpty());
        assertEquals(List.of(), d.toMap().get("tables"));
    }

    @Test
    void samplesAreCappedAtThree() {
        snaps.snapshot("base");
        for (int i = 10; i < 20; i++) {
            db.update("insert into users values (?, 'x')", i);
        }
        TableDiff t = only(snaps.diff("base"));
        assertEquals(10, t.added());
        assertEquals(3, t.samples().size());
    }

    @Test
    void restoreBringsDataBackAndDiffIsEmpty() {
        snaps.snapshot("base");
        db.update("insert into users values (4, 'dee')");
        db.update("delete from users where id = 1");
        db.update("update users set name = 'zed' where id = 2");

        snaps.restore("base");

        assertEquals(
                List.of("ann", "bob", "cy"),
                db.query("select name from users order by id", rs -> rs.getString(1)));
        assertTrue(snaps.diff("base").isEmpty());
        db.update("insert into users values (9, 'after')");
        assertEquals(1, only(snaps.diff("base")).added());
    }

    @Test
    void restoreIgnoresForeignKeyOrderAndKeepsPragma() {
        db.update("create table posts(id integer primary key, uid integer references users(id))");
        db.update("insert into posts values (1, 1)");
        snaps.snapshot("base");
        db.update("delete from posts");
        db.update("delete from users");

        snaps.restore("base");

        assertEquals(
                3, db.queryOne("select count(*) from users", rs -> rs.getInt(1)).orElseThrow());
        assertEquals(
                1, db.queryOne("select count(*) from posts", rs -> rs.getInt(1)).orElseThrow());
        assertTrue(snaps.diff("base").isEmpty());
    }

    @Test
    void historyAndSqliteTablesAreExcluded() {
        db.update("create table jolt_schema_history(version integer)");
        db.update("create table jolt_feature_schema_history(version integer)");
        db.update("create table seq(id integer primary key autoincrement, v text)");
        snaps.snapshot("base");
        db.update("insert into jolt_schema_history values (1)");
        db.update("insert into jolt_feature_schema_history values (1)");
        db.update("insert into seq(v) values ('a')");

        TableDiff t = only(snaps.diff("base"));
        assertEquals("seq", t.table());

        snaps.restore("base");
        assertEquals(
                1,
                db.queryOne("select count(*) from jolt_schema_history", rs -> rs.getInt(1))
                        .orElseThrow());
    }

    @Test
    void tableWithoutPrimaryKeyDiffsByRowid() {
        db.update("create table logs(msg text)");
        db.update("insert into logs values ('a'), ('b')");
        snaps.snapshot("base");
        db.update("update logs set msg = 'B' where msg = 'b'");
        db.update("insert into logs values ('c')");

        TableDiff t = only(snaps.diff("base"));
        assertEquals("logs", t.table());
        assertEquals(1, t.added());
        assertEquals(0, t.removed());
        assertEquals(1, t.updated());
    }

    @Test
    void tablesPresentOnOneSideCountAllRows() {
        snaps.snapshot("base");
        db.update("create table extra(id integer primary key)");
        db.update("insert into extra values (1), (2)");
        db.update("drop table users");

        Diff d = snaps.diff("base");
        assertEquals(2, d.tables().size());
        assertEquals("extra", d.tables().get(0).table());
        assertEquals(2, d.tables().get(0).added());
        assertEquals("users", d.tables().get(1).table());
        assertEquals(3, d.tables().get(1).removed());

        snaps.restore("base");
        assertEquals(
                2, db.queryOne("select count(*) from extra", rs -> rs.getInt(1)).orElseThrow());
    }

    @Test
    void snapshotOverwritesSameName() {
        snaps.snapshot("base");
        db.update("insert into users values (4, 'dee')");
        snaps.snapshot("base");
        assertTrue(snaps.diff("base").isEmpty());
        assertEquals(List.of("base"), snaps.names());
    }

    @Test
    void namesAreSorted() {
        snaps.snapshot("b");
        snaps.snapshot("a-1");
        assertEquals(List.of("a-1", "b"), snaps.names());
    }

    @Test
    void unsafeNamesAreRejected() {
        for (String bad : new String[] {"../evil", "a b", "", "x".repeat(65), null}) {
            assertThrows(IllegalArgumentException.class, () -> snaps.snapshot(bad));
            assertThrows(IllegalArgumentException.class, () -> snaps.diff(bad));
            assertThrows(IllegalArgumentException.class, () -> snaps.restore(bad));
        }
        assertFalse(dir.resolve("snaps").toFile().exists());
    }

    @Test
    void unknownNameIsRejected() {
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> snaps.diff("missing"));
        assertTrue(e.getMessage().contains("missing"));
        assertThrows(IllegalArgumentException.class, () -> snaps.restore("missing"));
    }

    @Test
    void nonSqliteUrlIsRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> DbSnapshots.open("jdbc:postgresql://localhost/x", dir));
    }

    @Test
    void longStringsAreTruncatedInSamples() {
        snaps.snapshot("base");
        db.update("insert into users values (4, ?)", "y".repeat(500));

        Object row = only(snaps.diff("base")).samples().get(0).get("row");
        String name = (String) ((Map<?, ?>) row).get("name");
        assertEquals(203, name.length());
        assertTrue(name.endsWith("..."));
    }

    @Test
    void restorePreservesRowidsOfKeylessTables() {
        db.update("create table log(msg text)");
        db.update("insert into log values ('a'), ('b'), ('c')");
        db.update("delete from log where msg = 'a'");
        snaps.snapshot("s");
        snaps.restore("s");
        assertTrue(snaps.diff("s").isEmpty());
    }

    @Test
    void restoreDoesNotFireUserTriggers() {
        db.update("create table orders(id integer primary key)");
        db.update("create table audit_log(id integer primary key autoincrement, oid integer)");
        db.update(
                "create trigger orders_audit after insert on orders begin insert into audit_log(oid)"
                        + " values (new.id); end");
        db.update("insert into orders values (1)");
        snaps.snapshot("s");
        db.update("insert into orders values (2)");

        snaps.restore("s");

        assertEquals(
                1, db.queryOne("select count(*) from audit_log", rs -> rs.getInt(1)).orElseThrow());
        assertEquals(
                1,
                db.queryOne(
                                "select count(*) from sqlite_master where type = 'trigger'",
                                rs -> rs.getInt(1))
                        .orElseThrow());
        db.update("insert into orders values (3)");
        assertEquals(
                2, db.queryOne("select count(*) from audit_log", rs -> rs.getInt(1)).orElseThrow());
    }

    @Test
    void failedResnapshotKeepsOldSnapshotAndLeavesNoTempFiles() throws Exception {
        snaps.snapshot("s");
        Path file = dir.resolve("snaps").resolve("s.db");
        byte[] before = java.nio.file.Files.readAllBytes(file);
        snaps.close();
        assertThrows(IllegalStateException.class, () -> snaps.snapshot("s"));
        assertTrue(java.util.Arrays.equals(before, java.nio.file.Files.readAllBytes(file)));
        try (var files = java.nio.file.Files.list(dir.resolve("snaps"))) {
            assertEquals(1, files.count());
        }
    }

    @Test
    void inMemoryUrlsAreRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> DbSnapshots.open("jdbc:sqlite::memory:", dir));
        assertThrows(
                IllegalArgumentException.class,
                () -> DbSnapshots.open("jdbc:sqlite:file:x?mode=memory&cache=shared", dir));
    }
}
