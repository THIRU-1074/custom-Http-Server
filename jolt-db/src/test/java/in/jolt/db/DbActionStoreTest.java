package in.jolt.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.ActionStore.StoredAction;
import in.jolt.ActionStore.StoredStep;
import in.jolt.App;
import in.jolt.AsyncAction;
import in.jolt.AsyncActionOptions;
import in.jolt.Jolt;
import in.jolt.test.JoltTest;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(20)
class DbActionStoreTest {

    record Payload(String job) {}

    @TempDir Path tempDir;

    @Test
    void survivesDbCloseAndReopenAndSkipsCompletedStepOnResume() {
        Path dbFile = tempDir.resolve("actions.db");
        String jdbcUrl = "jdbc:sqlite:" + dbFile.toAbsolutePath();

        AtomicInteger step1Calls = new AtomicInteger();
        AtomicInteger step2Calls = new AtomicInteger();
        String actionId;

        try (Db db1 = Db.open(jdbcUrl)) {
            DbActionStore store1 = DbActionStore.open(db1);
            AsyncAction<Payload, Map<String, Object>> action1 =
                    AsyncAction.create(
                            "/pipeline",
                            Payload.class,
                            AsyncActionOptions.defaults().store(store1),
                            (in, ctx) -> {
                                String s1 =
                                        ctx.step(
                                                "step1",
                                                String.class,
                                                () -> {
                                                    step1Calls.incrementAndGet();
                                                    return "prepared:" + in.job();
                                                });
                                String s2 =
                                        ctx.step(
                                                "step2",
                                                String.class,
                                                () -> {
                                                    step2Calls.incrementAndGet();
                                                    throw new IllegalStateException("step2 boom");
                                                });
                                return Map.of("out", s1 + ":" + s2);
                            });
            App app1 = Jolt.create().action(action1);
            var failed =
                    JoltTest.of(app1).post("/pipeline?wait=5").json(new Payload("etl")).expect(200);
            failed.jsonEquals("status", "failed");
            actionId = (String) failed.jsonField("id");
            assertEquals(1, step1Calls.get());
            assertEquals(1, step2Calls.get());
        }

        try (Db db2 = Db.open(jdbcUrl)) {
            DbActionStore store2 = DbActionStore.open(db2);
            assertEquals(List.of("step1"), store2.completedSteps(actionId));

            AsyncAction<Payload, Map<String, Object>> action2 =
                    AsyncAction.create(
                            "/pipeline",
                            Payload.class,
                            AsyncActionOptions.defaults().store(store2),
                            (in, ctx) -> {
                                String s1 =
                                        ctx.step(
                                                "step1",
                                                String.class,
                                                () -> {
                                                    step1Calls.incrementAndGet();
                                                    return "should-not-run";
                                                });
                                String s2 =
                                        ctx.step(
                                                "step2",
                                                String.class,
                                                () -> {
                                                    step2Calls.incrementAndGet();
                                                    return "committed";
                                                });
                                return Map.of("out", s1 + "+" + s2);
                            });
            App app2 = Jolt.create().action(action2);

            assertTrue(action2.resume(actionId));
            var done = JoltTest.of(app2).get("/pipeline/" + actionId + "?wait=5").expect(200);
            done.jsonEquals("status", "done").jsonEquals("result.out", "prepared:etl+committed");
            assertEquals(List.of("step1", "step2"), done.jsonField("steps"));
            assertEquals(1, step1Calls.get());
            assertEquals(2, step2Calls.get());
        }
    }

    @Test
    void pruneAndIdempotencyAndStepOrderingWorkInSqlite() {
        Path dbFile = tempDir.resolve("prune.db");
        try (Db db = Db.open("jdbc:sqlite:" + dbFile.toAbsolutePath())) {
            DbActionStore store = DbActionStore.open(db);

            store.save(
                    new StoredAction(
                            "old-done",
                            "/jobs",
                            "done",
                            100,
                            null,
                            null,
                            "k-null-owner",
                            null,
                            "{}",
                            null,
                            1000L));
            store.saveStep(new StoredStep("old-done", "b", "\"2\""));
            store.saveStep(new StoredStep("old-done", "a", "\"1\""));
            assertEquals(List.of("b", "a"), store.completedSteps("old-done"));
            assertTrue(store.findByIdempotencyKey("/jobs", null, "k-null-owner").isPresent());
            assertFalse(store.findByIdempotencyKey("/jobs", "alice", "k-null-owner").isPresent());

            store.save(
                    new StoredAction(
                            "mid-done",
                            "/jobs",
                            "done",
                            100,
                            null,
                            "alice",
                            "k-alice",
                            null,
                            "{}",
                            null,
                            5000L));
            store.saveStep(new StoredStep("mid-done", "s1", "\"x\""));
            assertTrue(store.findByIdempotencyKey("/jobs", "alice", "k-alice").isPresent());

            store.save(
                    new StoredAction(
                            "new-done",
                            "/jobs",
                            "done",
                            100,
                            null,
                            "alice",
                            null,
                            null,
                            "{}",
                            null,
                            6000L));
            store.save(
                    new StoredAction(
                            "still-running",
                            "/jobs",
                            "running",
                            20,
                            "working",
                            null,
                            null,
                            null,
                            null,
                            null,
                            500L));
            store.saveStep(new StoredStep("still-running", "s0", "\"ok\""));

            store.prune(2000L, 1);

            assertTrue(store.find("old-done").isEmpty());
            assertTrue(store.completedSteps("old-done").isEmpty());
            assertTrue(store.find("mid-done").isEmpty());
            assertTrue(store.completedSteps("mid-done").isEmpty());
            assertTrue(store.find("new-done").isPresent());
            assertTrue(store.find("still-running").isPresent());
            assertEquals(List.of("s0"), store.completedSteps("still-running"));
            assertEquals(1, store.findRunning("/jobs").size());
        }
    }

    @Test
    void nullStepValueReplaysWithoutReexecutionAndEndpointsAreIsolatedInSqlite() {
        Path dbFile = tempDir.resolve("null-and-iso.db");
        String jdbcUrl = "jdbc:sqlite:" + dbFile.toAbsolutePath();
        AtomicInteger nullStepCalls = new AtomicInteger();
        String alphaId;

        try (Db db1 = Db.open(jdbcUrl)) {
            DbActionStore store1 = DbActionStore.open(db1);
            AsyncAction<Void, String> alpha1 =
                    AsyncAction.create(
                            "/alpha",
                            AsyncActionOptions.defaults().store(store1),
                            ctx -> {
                                String n =
                                        ctx.step(
                                                "nullable",
                                                String.class,
                                                () -> {
                                                    nullStepCalls.incrementAndGet();
                                                    return null;
                                                });
                                ctx.step(
                                        "fail-next",
                                        String.class,
                                        () -> {
                                            throw new IllegalStateException("stop");
                                        });
                                return String.valueOf(n);
                            });
            App app1 =
                    Jolt.create()
                            .action(alpha1)
                            .action(
                                    "/beta",
                                    AsyncActionOptions.defaults().store(store1),
                                    ctx -> "b");
            var client1 = JoltTest.of(app1);
            alphaId = (String) client1.post("/alpha?wait=5").expect(200).jsonField("id");
            client1.get("/beta/" + alphaId).expect(404);
            client1.get("/beta/" + alphaId + "/events").expect(404);
            client1.delete("/beta/" + alphaId).expect(404);
            assertEquals(1, nullStepCalls.get());
        }

        try (Db db2 = Db.open(jdbcUrl)) {
            DbActionStore store2 = DbActionStore.open(db2);
            AsyncAction<Void, Map<String, Object>> alpha2 =
                    AsyncAction.create(
                            "/alpha",
                            AsyncActionOptions.defaults().store(store2),
                            ctx -> {
                                String n =
                                        ctx.step(
                                                "nullable",
                                                String.class,
                                                () -> {
                                                    nullStepCalls.incrementAndGet();
                                                    return "unexpected";
                                                });
                                return Map.of("wasNull", n == null);
                            });
            App app2 = Jolt.create().action(alpha2);
            assertTrue(alpha2.resume(alphaId));
            JoltTest.of(app2)
                    .get("/alpha/" + alphaId + "?wait=5")
                    .expect(200)
                    .jsonEquals("status", "done")
                    .jsonEquals("result.wasNull", true);
            assertEquals(1, nullStepCalls.get());
        }
    }
}
