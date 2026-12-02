package in.jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.jolt.test.JoltTest;
import java.util.List;
import org.junit.jupiter.api.Test;

class OutcomeMapTest {

    sealed interface Result permits Ok, Err {}

    record Ok(String value) implements Result {}

    sealed interface Err extends Result permits NotFound, Conflict, AuthErr {}

    record NotFound(String id) implements Err {}

    record Conflict(String detail) implements Err {}

    sealed interface AuthErr extends Err permits Expired {}

    record Expired(String reason) implements AuthErr {}

    static sealed class ConcreteBase permits ConcreteChild {
        public final String kind;

        ConcreteBase(String kind) {
            this.kind = kind;
        }
    }

    static final class ConcreteChild extends ConcreteBase {
        ConcreteChild(String kind) {
            super(kind);
        }
    }

    sealed interface EmptyResult permits Done, Missing {}

    record Done() implements EmptyResult {}

    record Missing(String reason) implements EmptyResult {}

    record Input(String id) {}

    @Test
    void rejectsNonSealedNullDuplicateAndBodylessStatuses() {
        assertThrows(IllegalArgumentException.class, () -> OutcomeMap.of(null));
        assertThrows(IllegalArgumentException.class, () -> OutcomeMap.of(String.class));

        var b = OutcomeMap.of(Result.class);
        assertThrows(NullPointerException.class, () -> b.on(null, 200));
        assertThrows(IllegalArgumentException.class, () -> b.on(Ok.class, 99));
        assertThrows(IllegalArgumentException.class, () -> b.on(Ok.class, 600));
        var illegalNoBody = assertThrows(IllegalArgumentException.class, () -> b.on(Ok.class, 204));
        assertTrue(illegalNoBody.getMessage().contains("onNoContent"));
        assertThrows(IllegalArgumentException.class, () -> b.on(Ok.class, 100));
        assertThrows(IllegalArgumentException.class, () -> b.on(Ok.class, 304));

        b.on(Ok.class, 200);
        assertThrows(IllegalArgumentException.class, () -> b.on(Ok.class, 201));
        assertThrows(IllegalArgumentException.class, () -> b.onNoContent(Ok.class));
    }

    @Test
    void buildEnforcesExhaustivenessOverNestedSealedHierarchies() {
        IllegalStateException err =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                OutcomeMap.of(Result.class)
                                        .on(Ok.class, 200)
                                        .on(NotFound.class, 404)
                                        .build());
        assertTrue(err.getMessage().contains("Conflict"), err.getMessage());

        OutcomeMap<Result> viaSuper =
                OutcomeMap.of(Result.class).on(Ok.class, 200).on(Err.class, 400).build();
        assertEquals(200, viaSuper.statusOf(new Ok("a")));
        assertEquals(400, viaSuper.statusOf(new NotFound("1")));
        assertEquals(400, viaSuper.statusOf(new Conflict("dup")));
        assertEquals(Result.class, viaSuper.type());
        assertEquals(List.of(Ok.class, Err.class), List.copyOf(viaSuper.statuses().keySet()));

        OutcomeMap<Result> specificOverride =
                OutcomeMap.of(Result.class)
                        .on(Ok.class, 200)
                        .on(NotFound.class, 404)
                        .on(Err.class, 409)
                        .on(AuthErr.class, 401)
                        .build();
        assertEquals(404, specificOverride.statusOf(new NotFound("1")));
        assertEquals(409, specificOverride.statusOf(new Conflict("dup")));
        assertEquals(401, specificOverride.statusOf(new Expired("stale")));
    }

    @Test
    void concreteSealedClassSubtypesAreCheckedForExhaustiveness() {
        IllegalStateException missingBase =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                OutcomeMap.of(ConcreteBase.class)
                                        .on(ConcreteChild.class, 201)
                                        .build());
        assertTrue(missingBase.getMessage().contains("ConcreteBase"), missingBase.getMessage());

        OutcomeMap<ConcreteBase> complete =
                OutcomeMap.of(ConcreteBase.class)
                        .on(ConcreteBase.class, 200)
                        .on(ConcreteChild.class, 201)
                        .build();
        assertEquals(200, complete.statusOf(new ConcreteBase("base")));
        assertEquals(201, complete.statusOf(new ConcreteChild("child")));
    }

    @Test
    void routesWriteJsonNoContentAndProblemJson() {
        OutcomeMap<Result> map =
                OutcomeMap.of(Result.class)
                        .on(Ok.class, 200)
                        .on(NotFound.class, 404)
                        .on(Conflict.class, 409)
                        .on(Expired.class, 401)
                        .build();
        OutcomeMap<EmptyResult> emptyMap =
                OutcomeMap.of(EmptyResult.class)
                        .onNoContent(Done.class)
                        .on(Missing.class, 404)
                        .build();

        App plain = Jolt.create();
        plain.get(
                "/r/:mode",
                map,
                p ->
                        switch (p.param("mode")) {
                            case "ok" -> new Ok("yes");
                            case "missing" -> new NotFound("42");
                            case "null" -> null;
                            default -> new Conflict("already exists");
                        });
        plain.post("/r", Input.class, map, (p, in) -> new Ok(in.id()));
        plain.delete("/e", emptyMap, p -> new Done());

        JoltTest pt = JoltTest.of(plain);
        pt.get("/r/ok").expect(200).body("{\"value\":\"yes\"}");
        pt.get("/r/missing").expect(404).body("{\"id\":\"42\"}");
        pt.get("/r/null").expect(204).body("");
        pt.post("/r").json(new Input("9")).expect(200).body("{\"value\":\"9\"}");
        pt.delete("/e").expect(204).body("");

        assertEquals(Input.class, plain.routeSpecs().get(1).inputType());
        assertEquals(map, plain.routeSpecs().get(1).outcomes());

        App problemApp = Jolt.create(JoltConfig.defaults().problemJson(true));
        problemApp.use(RequestId.middleware());
        problemApp.get("/c", map, p -> new Conflict("seat taken"));
        problemApp.get("/ok", map, p -> new Ok("fine"));
        problemApp.delete("/done", emptyMap, p -> new Done());

        JoltTest pbt = JoltTest.of(problemApp);
        pbt.get("/c")
                .header("X-Request-Id", "req-99")
                .expect(409)
                .header("Content-Type", "application/problem+json; charset=utf-8")
                .bodyContains("\"title\":\"Conflict\"")
                .bodyContains("\"status\":409")
                .bodyContains("\"detail\":\"seat taken\"")
                .bodyContains("\"requestId\":\"req-99\"");
        pbt.get("/ok")
                .expect(200)
                .header("Content-Type", "application/json; charset=utf-8")
                .body("{\"value\":\"fine\"}");
        pbt.delete("/done").expect(204).body("");

        assertThrows(
                NullPointerException.class,
                () -> problemApp.get("/bad-mw", (Middleware) null, map, p -> new Ok("x")));
    }
}
