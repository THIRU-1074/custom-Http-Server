package in.jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.ActionStore.StoredAction;
import in.jolt.test.JoltTest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
class AsyncActionTest {

    record JobInput(String name) {}

    record StepOut(String value) {}

    record JobResult(String summary) {}

    @Test
    void postReturnsAcceptedAndGetWithWaitReturnsDone() {
        App app = Jolt.create();
        app.action(
                "/jobs",
                JobInput.class,
                (in, ctx) -> {
                    ctx.progress("init", 10);
                    StepOut s1 =
                            ctx.step("fetch", StepOut.class, () -> new StepOut("ok:" + in.name()));
                    ctx.progress("finish", 90);
                    return new JobResult(s1.value());
                });

        var client = JoltTest.of(app);
        var post = client.post("/jobs").json(new JobInput("alpha")).expect(202);
        String id = (String) post.jsonField("id");
        assertNotNull(id);
        post.header("Location", "/jobs/" + id)
                .jsonEquals("status", "running")
                .jsonEquals("href", "/jobs/" + id)
                .jsonEquals("eventsHref", "/jobs/" + id + "/events");

        var done = client.get("/jobs/" + id + "?wait=5").expect(200);
        done.jsonEquals("id", id)
                .jsonEquals("status", "done")
                .jsonEquals("percent", 100)
                .jsonEquals("result.summary", "ok:alpha")
                .jsonEquals("error", null);
        assertEquals(List.of("fetch"), done.jsonField("steps"));
    }

    @Test
    void postWithWaitCompletesInOneRequest() {
        App app = Jolt.create();
        app.action("/quick", ctx -> Map.of("ok", true));

        var client = JoltTest.of(app);
        var res = client.post("/quick?wait=5").expect(200);
        String id = (String) res.jsonField("id");
        res.header("Location", "/quick/" + id)
                .jsonEquals("status", "done")
                .jsonEquals("result.ok", true);

        client.post("/quick?wait=-1").expect(400);
        client.post("/quick?wait=31").expect(400);
        client.post("/quick?wait=abc").expect(400);
    }

    @Test
    void idempotencyKeyReplaysExistingAndRejectsInvalidKeys() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch gate = new CountDownLatch(1);
        App app = Jolt.create();
        app.action(
                "/imports",
                JobInput.class,
                (in, ctx) -> {
                    runs.incrementAndGet();
                    gate.await(5, TimeUnit.SECONDS);
                    return Map.of("name", in.name());
                });

        var client = JoltTest.of(app);
        client.post("/imports").header("Idempotency-Key", "").json(new JobInput("a")).expect(400);
        client.post("/imports")
                .header("Idempotency-Key", "bad key with spaces")
                .json(new JobInput("a"))
                .expect(400);
        client.post("/imports")
                .header("Idempotency-Key", "x".repeat(129))
                .json(new JobInput("a"))
                .expect(400);

        var first =
                client.post("/imports")
                        .header("Idempotency-Key", "key-1")
                        .json(new JobInput("a"))
                        .expect(202);
        String id = (String) first.jsonField("id");
        assertNull(first.header("Idempotency-Replayed"));

        var whileRunning =
                client.post("/imports")
                        .header("Idempotency-Key", "key-1")
                        .json(new JobInput("a"))
                        .expect(202);
        whileRunning
                .header("Location", "/imports/" + id)
                .header("Idempotency-Replayed", "true")
                .jsonEquals("id", id)
                .jsonEquals("status", "running");

        gate.countDown();
        client.get("/imports/" + id + "?wait=5").expect(200).jsonEquals("status", "done");

        var afterDone =
                client.post("/imports")
                        .header("Idempotency-Key", "key-1")
                        .json(new JobInput("a"))
                        .expect(200);
        afterDone
                .header("Location", "/imports/" + id)
                .header("Idempotency-Replayed", "true")
                .jsonEquals("id", id)
                .jsonEquals("status", "done")
                .jsonEquals("result.name", "a");
        assertEquals(1, runs.get());
    }

    @Test
    void postWithEventStreamAcceptHeaderStreamsProgressAndTerminatesCleanly() {
        App app = Jolt.create();
        app.action(
                "/stream",
                JobInput.class,
                (in, ctx) -> {
                    ctx.progress("loading", -10);
                    ctx.step("parse", String.class, () -> in.name());
                    ctx.progress("saving", 150);
                    return Map.of("done", in.name());
                });

        var res =
                JoltTest.of(app)
                        .post("/stream")
                        .header("Accept", "text/event-stream")
                        .json(new JobInput("batch"))
                        .expect(200);
        res.header("Content-Type", "text/event-stream");
        List<JoltTest.Event> events = res.events();
        List<String> names = events.stream().map(JoltTest.Event::name).toList();
        assertEquals(List.of("progress", "step_done", "progress", "done"), names);
        assertTrue(events.get(0).data().contains("\"percent\":0"), events.get(0).data());
        assertTrue(events.get(2).data().contains("\"percent\":100"), events.get(2).data());
        assertTrue(events.get(3).data().contains("\"status\":\"done\""), events.get(3).data());
        assertNull(res.streamError());
    }

    @Test
    void eventsEndpointReplaysMissedEventsFromLastEventIdAndTerminates() {
        App app = Jolt.create();
        app.action(
                "/replay",
                ctx -> {
                    ctx.progress("s1", 25);
                    ctx.step("one", String.class, () -> "v1");
                    ctx.progress("s2", 75);
                    return Map.of("ok", 1);
                });

        var client = JoltTest.of(app);
        String id = (String) client.post("/replay?wait=5").expect(200).jsonField("id");

        var all = client.get("/replay/" + id + "/events").expect(200).events();
        assertEquals(
                List.of("progress", "step_done", "progress", "done"),
                all.stream().map(JoltTest.Event::name).toList());

        String firstEventId = all.get(0).id();
        var missed =
                client.get("/replay/" + id + "/events")
                        .header("Last-Event-ID", firstEventId)
                        .expect(200)
                        .events();
        assertEquals(
                List.of("step_done", "progress", "done"),
                missed.stream().map(JoltTest.Event::name).toList());

        String lastEventId = all.get(all.size() - 1).id();
        var afterTerminal =
                client.get("/replay/" + id + "/events")
                        .header("Last-Event-ID", lastEventId)
                        .expect(200)
                        .events();
        assertEquals(1, afterTerminal.size());
        assertEquals("done", afterTerminal.get(0).name());
    }

    @Test
    void deleteCooperativelyCancelsBlockedAction() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean sawCancelled = new AtomicBoolean();
        App app = Jolt.create();
        app.action(
                "/long",
                ctx -> {
                    started.countDown();
                    try {
                        Thread.sleep(10_000);
                    } catch (InterruptedException e) {
                        sawCancelled.set(ctx.isCancelled());
                        throw e;
                    }
                    return "never";
                });

        var client = JoltTest.of(app);
        String id = (String) client.post("/long").expect(202).jsonField("id");
        assertTrue(started.await(5, TimeUnit.SECONDS));

        client.delete("/long/" + id)
                .expect(200)
                .jsonEquals("id", id)
                .jsonEquals("status", "cancelled");

        client.get("/long/" + id).expect(200).jsonEquals("status", "cancelled");
        client.get("/long/" + id + "/events").expect(200);
        // Wait briefly for the virtual thread to observe interrupt
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!sawCancelled.get() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(sawCancelled.get());
    }

    @Test
    void failureHidesRawExceptionMessage() {
        App app = Jolt.create();
        app.action(
                "/boom",
                ctx -> {
                    throw new IllegalStateException("secret-db-password-leak");
                });

        var client = JoltTest.of(app);
        var res = client.post("/boom?wait=5").expect(200);
        res.jsonEquals("status", "failed").jsonEquals("error", "Action failed");
        assertFalse(res.text().contains("secret-db-password-leak"));

        String id = (String) res.jsonField("id");
        var events = client.get("/boom/" + id + "/events").expect(200).events();
        assertEquals("failed", events.get(events.size() - 1).name());
        assertFalse(events.get(events.size() - 1).data().contains("secret-db-password-leak"));
    }

    @Test
    void ownerIsolationEnforces401WhenMissingAnd404ForWrongOwner() {
        App app = Jolt.create();
        AsyncActionOptions opts = AsyncActionOptions.defaults().owner(req -> req.header("X-User"));
        app.action("/owned", opts, ctx -> Map.of("owner", ctx.owner()));

        var client = JoltTest.of(app);
        client.post("/owned").expect(401);

        String id =
                (String)
                        client.post("/owned?wait=5")
                                .header("X-User", "alice")
                                .expect(200)
                                .jsonField("id");

        client.get("/owned/" + id).expect(401);
        client.get("/owned/" + id).header("X-User", "bob").expect(404);
        client.get("/owned/" + id + "/events").header("X-User", "bob").expect(404);
        client.delete("/owned/" + id).header("X-User", "bob").expect(404);
        client.get("/owned/" + id)
                .header("X-User", "alice")
                .expect(200)
                .jsonEquals("result.owner", "alice");
    }

    @Test
    void capacityBoundReturns503WithRetryAfter() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        App app = Jolt.create();
        app.action(
                "/bounded",
                AsyncActionOptions.defaults().maxRunning(1),
                ctx -> {
                    started.countDown();
                    release.await(5, TimeUnit.SECONDS);
                    return "ok";
                });

        var client = JoltTest.of(app);
        String id = (String) client.post("/bounded").expect(202).jsonField("id");
        assertTrue(started.await(5, TimeUnit.SECONDS));

        client.post("/bounded").expect(503).header("Retry-After", "1");

        release.countDown();
        client.get("/bounded/" + id + "?wait=5").expect(200).jsonEquals("status", "done");
        client.post("/bounded?wait=5").expect(200).jsonEquals("status", "done");
    }

    @Test
    void inMemoryStepCheckpointingAndResumeSkipsCompletedSteps() {
        ActionStore store = ActionStore.inMemory();
        AtomicInteger step1Calls = new AtomicInteger();
        AtomicInteger nullStepCalls = new AtomicInteger();
        AtomicBoolean failStep2 = new AtomicBoolean(true);

        AsyncAction<JobInput, JobResult> action =
                AsyncAction.create(
                        "/resumable",
                        JobInput.class,
                        AsyncActionOptions.defaults().store(store),
                        (in, ctx) -> {
                            String s1 =
                                    ctx.step(
                                            "step1",
                                            String.class,
                                            () -> {
                                                step1Calls.incrementAndGet();
                                                return "first:" + in.name();
                                            });
                            ctx.step(
                                    "null-step",
                                    Void.class,
                                    () -> {
                                        nullStepCalls.incrementAndGet();
                                        return null;
                                    });
                            String s2 =
                                    ctx.step(
                                            "step2",
                                            String.class,
                                            () -> {
                                                if (failStep2.get()) {
                                                    throw new IllegalStateException("transient");
                                                }
                                                return s1 + "+second";
                                            });
                            return new JobResult(s2);
                        });

        App app = Jolt.create().action(action);
        var client = JoltTest.of(app);
        var failed = client.post("/resumable?wait=5").json(new JobInput("item")).expect(200);
        String id = (String) failed.jsonField("id");
        failed.jsonEquals("status", "failed");
        assertEquals(1, step1Calls.get());
        assertEquals(1, nullStepCalls.get());

        failStep2.set(false);
        assertTrue(action.resume(id));

        var done = client.get("/resumable/" + id + "?wait=5").expect(200);
        done.jsonEquals("status", "done").jsonEquals("result.summary", "first:item+second");
        assertEquals(1, step1Calls.get());
        assertEquals(1, nullStepCalls.get());
        assertFalse(action.resume(id));
        assertFalse(action.resume("missing"));
    }

    @Test
    void shutdownInterruptsRunningActionsWithoutMarkingCancelledAndResumePendingRecovers()
            throws Exception {
        ActionStore store = ActionStore.inMemory();
        CountDownLatch entered = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();

        AsyncAction<Void, String> firstAction =
                AsyncAction.create(
                        "/jobs",
                        AsyncActionOptions.defaults().store(store),
                        ctx -> {
                            attempts.incrementAndGet();
                            entered.countDown();
                            Thread.sleep(Duration.ofSeconds(30));
                            return "done";
                        });

        App app1 = Jolt.create().action(firstAction);
        try (Server server = app1.listen(0)) {
            var res =
                    java.net.http.HttpClient.newHttpClient()
                            .send(
                                    java.net.http.HttpRequest.newBuilder(
                                                    java.net.URI.create(
                                                            "http://127.0.0.1:"
                                                                    + server.port()
                                                                    + "/jobs"))
                                            .POST(java.net.http.HttpRequest.BodyPublishers.noBody())
                                            .build(),
                                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(202, res.statusCode());
            assertTrue(entered.await(5, TimeUnit.SECONDS));
        }

        List<StoredAction> pending = store.findRunning("/jobs");
        assertEquals(1, pending.size());
        String id = pending.get(0).id();

        AsyncAction<Void, String> secondAction =
                AsyncAction.create(
                        "/jobs",
                        AsyncActionOptions.defaults().store(store),
                        ctx -> "recovered-" + attempts.incrementAndGet());
        App app2 = Jolt.create().action(secondAction);
        assertEquals(1, secondAction.resumePending());

        JoltTest.of(app2)
                .get("/jobs/" + id + "?wait=5")
                .expect(200)
                .jsonEquals("status", "done")
                .jsonEquals("result", "recovered-2");
    }

    @Test
    void sharedStoreIsolatesDifferentActionEndpoints() {
        ActionStore store = ActionStore.inMemory();
        AsyncActionOptions opts = AsyncActionOptions.defaults().store(store);
        App app =
                Jolt.create()
                        .action("/alpha", opts, ctx -> Map.of("from", "alpha"))
                        .action("/beta", opts, ctx -> Map.of("from", "beta"));

        var client = JoltTest.of(app);
        String alphaId = (String) client.post("/alpha?wait=5").expect(200).jsonField("id");

        client.get("/alpha/" + alphaId).expect(200).jsonEquals("result.from", "alpha");
        client.get("/beta/" + alphaId).expect(404);
        client.get("/beta/" + alphaId + "/events").expect(404);
        client.delete("/beta/" + alphaId).expect(404);
    }

    @Test
    void deleteOnDoneActionPreservesStatusAndResult() {
        App app = Jolt.create().action("/done-job", ctx -> Map.of("answer", 42));
        var client = JoltTest.of(app);
        String id = (String) client.post("/done-job?wait=5").expect(200).jsonField("id");

        client.delete("/done-job/" + id)
                .expect(200)
                .jsonEquals("id", id)
                .jsonEquals("status", "done");

        client.get("/done-job/" + id)
                .expect(200)
                .jsonEquals("status", "done")
                .jsonEquals("result.answer", 42);
    }

    @Test
    void resumeAfterFailureClearsStaleFailedEventForSseSubscribers() throws Exception {
        AtomicBoolean fail = new AtomicBoolean(true);
        CountDownLatch resumedEntered = new CountDownLatch(1);
        CountDownLatch releaseResumed = new CountDownLatch(1);

        AsyncAction<Void, Map<String, Object>> action =
                AsyncAction.create(
                        "/retry-sse",
                        ctx -> {
                            if (fail.get()) {
                                ctx.progress("first-try", 10);
                                throw new IllegalStateException("fail-once");
                            }
                            resumedEntered.countDown();
                            releaseResumed.await(5, TimeUnit.SECONDS);
                            ctx.progress("retrying", 60);
                            return Map.of("ok", true);
                        });
        App app = Jolt.create().action(action);
        var client = JoltTest.of(app);

        String id =
                (String)
                        client.post("/retry-sse?wait=5")
                                .expect(200)
                                .jsonEquals("status", "failed")
                                .jsonField("id");

        fail.set(false);
        assertTrue(action.resume(id));
        assertTrue(resumedEntered.await(5, TimeUnit.SECONDS));

        Thread.ofVirtual()
                .start(
                        () -> {
                            try {
                                Thread.sleep(30);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                            }
                            releaseResumed.countDown();
                        });

        var events = client.get("/retry-sse/" + id + "/events").expect(200).events();
        List<String> names = events.stream().map(JoltTest.Event::name).toList();
        assertEquals(List.of("progress", "done"), names);
        assertTrue(events.get(0).data().contains("\"retrying\""), events.get(0).data());
        assertTrue(events.get(1).data().contains("\"status\":\"done\""), events.get(1).data());
    }
}
