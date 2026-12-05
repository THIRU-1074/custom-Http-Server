package ${package};

import static org.junit.jupiter.api.Assertions.assertEquals;

import in.jolt.Contracts;
import in.jolt.test.JoltTest;
import in.jolt.test.RouteAudit;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TodoAppTest {

    private final JoltTest http = JoltTest.of(Main.create());

    @Test
    void startsEmpty() {
        http.get("/todos").expect(200).jsonEquals("items", List.of());
    }

    @Test
    void createsAndListsTodos() {
        var created = http.post("/todos").json(Map.of("title", "learn Jolt")).expect(201);
        assertEquals(new TodoFeature.Todo(1, "learn Jolt"), created.json(TodoFeature.Todo.class));
        http.get("/todos").expect(200).bodyContains("learn Jolt");
    }

    @Test
    void rejectsBlankTitleWithProblemJson() {
        http.post("/todos").json(Map.of("title", "  ")).expect(422).problemError("title");
    }

    @Test
    void deletesTodoAndRejectsMissingOrInvalidId() {
        http.post("/todos").json(Map.of("title", "x")).expect(201);
        http.delete("/todos/1").expect(204);
        http.delete("/todos/1").expect(404);
        http.delete("/todos/abc").expect(400);
    }

    @Test
    void passesRouteAudit() {
        RouteAudit.of(Main.create())
                .requireCapabilityOnMutations()
                .requireTypedContracts()
                .requireFeatureOwnership()
                .requireProblemJson()
                .assertClean();
    }

    @Test
    void verifiesContractsWithoutDrift(@TempDir Path dir) {
        var app = Main.create();
        var ts = dir.resolve("api.d.ts");
        var llms = dir.resolve("llms.txt");
        Contracts.write(app, ts, llms);
        Contracts.verify(app, ts, llms);
    }
}
