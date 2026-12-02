package in.jolt.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.db.Migrations.Applied;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NamespacedMigrationsTest {

    @TempDir Path dir;
    Db db;

    @BeforeEach
    void open() {
        db = Db.open("jdbc:sqlite:" + dir.resolve("ns.db") + "?busy_timeout=10000");
    }

    @AfterEach
    void close() {
        db.close();
    }

    @Test
    void classpathNamespacesShareVersionNumbersIndependentlyAndCoexistWithLegacyRun() {
        List<Applied> legacy = Migrations.runClasspath(db, "db/migrations");
        assertEquals(List.of(new Applied(1, "movie"), new Applied(2, "seat")), legacy);

        List<Applied> billing =
                Migrations.runClasspathNamespace(db, "billing", "db/features/billing");
        List<Applied> booking =
                Migrations.runClasspathNamespace(db, "booking", "/db/features/booking/");

        assertEquals(List.of(new Applied(1, "init")), billing);
        assertEquals(List.of(new Applied(1, "init")), booking);
        assertEquals(
                List.of(), Migrations.runClasspathNamespace(db, "billing", "db/features/billing"));
        assertEquals(
                List.of(), Migrations.runClasspathNamespace(db, "booking", "db/features/booking"));

        assertEquals(
                500,
                db.queryOne(
                                "select amount from feature_billing_invoice where id = 1",
                                rs -> rs.getInt(1))
                        .orElseThrow());
        assertEquals(
                "A1",
                db.queryOne(
                                "select seat from feature_booking_order where id = 1",
                                rs -> rs.getString(1))
                        .orElseThrow());
        assertEquals(
                2,
                db.queryOne("select count(*) from jolt_schema_history", rs -> rs.getInt(1))
                        .orElseThrow());
        assertEquals(
                List.of("billing:1", "booking:1"),
                db.query(
                        "select namespace, version from jolt_feature_schema_history order by"
                                + " namespace, version",
                        rs -> rs.getString(1) + ":" + rs.getLong(2)));
    }

    @Test
    void directoryNamespacesTrackIndependentVersionsChecksumsAndFailures() throws IOException {
        Path billingDir = Files.createDirectories(dir.resolve("billing"));
        Path bookingDir = Files.createDirectories(dir.resolve("booking"));

        Files.writeString(billingDir.resolve("V1__init.sql"), "create table b1(id integer);");
        Files.writeString(billingDir.resolve("V2__more.sql"), "create table b2(id integer);");
        Files.writeString(bookingDir.resolve("V1__init.sql"), "create table k1(id integer);");

        assertEquals(
                List.of(new Applied(1, "init"), new Applied(2, "more")),
                Migrations.runNamespace(db, "billing-v1", billingDir));
        assertEquals(
                List.of(new Applied(1, "init")),
                Migrations.runNamespace(db, "booking_v1", bookingDir));

        // Out-of-order check is scoped per namespace
        Files.writeString(billingDir.resolve("V0__early.sql"), "create table b0(id integer);");
        var outOfOrder =
                assertThrows(
                        DbException.class,
                        () -> Migrations.runNamespace(db, "billing-v1", billingDir));
        assertTrue(outOfOrder.getMessage().contains("out of order"), outOfOrder.getMessage());
        Files.delete(billingDir.resolve("V0__early.sql"));

        // Checksum drift check is scoped per namespace
        Files.writeString(
                billingDir.resolve("V1__init.sql"), "create table b1(id integer, extra text);");
        var changed =
                assertThrows(
                        DbException.class,
                        () -> Migrations.runNamespace(db, "billing-v1", billingDir));
        assertTrue(changed.getMessage().contains("V1__init.sql"), changed.getMessage());
        assertTrue(changed.getMessage().contains("changed"), changed.getMessage());

        // Partial failure in one namespace does not block another namespace
        Path brokenDir = Files.createDirectories(dir.resolve("broken"));
        Files.writeString(
                brokenDir.resolve("V1__bad.sql"),
                "create table br(id integer); commit; insert into missing_tbl values (1);");
        assertThrows(
                DbException.class,
                () -> Migrations.runNamespace(db, "broken", brokenDir, Duration.ofSeconds(5)));

        Files.writeString(bookingDir.resolve("V2__next.sql"), "create table k2(id integer);");
        assertEquals(
                List.of(new Applied(2, "next")),
                Migrations.runNamespace(db, "booking_v1", bookingDir, Duration.ofSeconds(5)));
    }

    @Test
    void validatesNamespaces() {
        for (String bad : List.of("", "Billing", "1abc", "bad.ns", "bad ns", "a".repeat(65))) {
            assertThrows(
                    IllegalArgumentException.class, () -> Migrations.runNamespace(db, bad, dir));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> Migrations.runClasspathNamespace(db, bad, "db/features/billing"));
        }
        assertThrows(IllegalArgumentException.class, () -> Migrations.runNamespace(db, null, dir));
        assertThrows(
                IllegalArgumentException.class,
                () -> Migrations.runClasspathNamespace(db, null, "db/features/billing"));
    }

    @Test
    void concurrentNamespacedRunnersApplyEachVersionOnce() throws Exception {
        Path sqlDir = Files.createDirectories(dir.resolve("conc"));
        Files.writeString(
                sqlDir.resolve("V1__init.sql"),
                "create table c_items(id integer); insert into c_items values (1);");
        Files.writeString(sqlDir.resolve("V2__more.sql"), "insert into c_items values (2);");

        String url = "jdbc:sqlite:" + dir.resolve("ns.db") + "?busy_timeout=10000";
        db.query("select 1", rs -> 1);
        CyclicBarrier start = new CyclicBarrier(2);
        List<Db> dbs =
                List.of(
                        Db.open(url, 2, Duration.ofSeconds(5)),
                        Db.open(url, 2, Duration.ofSeconds(5)));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<List<Applied>>> runs = new ArrayList<>();
            for (Db d : dbs) {
                runs.add(
                        pool.submit(
                                () -> {
                                    start.await();
                                    return Migrations.runNamespace(d, "billing", sqlDir);
                                }));
            }
            int applied = 0;
            for (var f : runs) applied += f.get().size();
            assertEquals(2, applied);
            assertEquals(
                    2,
                    db.queryOne("select count(*) from c_items", rs -> rs.getInt(1)).orElseThrow());
            assertEquals(
                    2,
                    db.queryOne(
                                    "select count(*) from jolt_feature_schema_history where"
                                            + " namespace = 'billing'",
                                    rs -> rs.getInt(1))
                            .orElseThrow());
        } finally {
            pool.shutdownNow();
            dbs.forEach(Db::close);
        }
    }
}
