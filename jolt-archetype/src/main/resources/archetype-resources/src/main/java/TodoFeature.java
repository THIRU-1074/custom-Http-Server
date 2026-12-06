package ${package};

import in.jolt.Capability;
import in.jolt.Feature;
import in.jolt.FeatureContext;
import in.jolt.OutcomeMap;
import in.jolt.Reply;
import in.jolt.Validate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class TodoFeature implements Feature {

    public record NewTodo(String title) {}

    public record Todo(int id, String title) {}

    public record TodoList(List<Todo> items) {}

    public sealed interface DeleteOutcome permits DeleteOutcome.Deleted, DeleteOutcome.NotFound {
        record Deleted() implements DeleteOutcome {}

        record NotFound(String error) implements DeleteOutcome {}
    }

    private final ConcurrentHashMap<Integer, Todo> todos = new ConcurrentHashMap<>();
    private final AtomicInteger ids = new AtomicInteger();

    @Override
    public String name() {
        return "todos";
    }

    @Override
    public String basePath() {
        return "/todos";
    }

    @Override
    public void register(FeatureContext ctx) {
        // Replace with JwtAuth.create(...).capability() in production.
        Capability<String> writeCap =
                Capability.of(
                        "todos.write",
                        req ->
                                Optional.ofNullable(req.header("X-Actor"))
                                        .filter(s -> !s.isBlank())
                                        .orElse("local"));

        OutcomeMap<DeleteOutcome> deleteOutcomes =
                OutcomeMap.of(DeleteOutcome.class)
                        .onNoContent(DeleteOutcome.Deleted.class)
                        .on(DeleteOutcome.NotFound.class, 404)
                        .build();

        var routes = ctx.routes();
        routes.get("/", p -> new TodoList(List.copyOf(todos.values())))
                .returns(TodoList.class)
                .tool("List all todos");

        routes.scoped(
                writeCap,
                sr -> {
                    sr.post(
                                    "/",
                                    NewTodo.class,
                                    (actor, p, body) -> {
                                        Validate.check(
                                                rules ->
                                                        rules.notBlank(
                                                                "title",
                                                                body == null
                                                                        ? null
                                                                        : body.title()));
                                        var todo = new Todo(ids.incrementAndGet(), body.title());
                                        todos.put(todo.id(), todo);
                                        return Reply.created(todo);
                                    })
                            .returns(Todo.class)
                            .tool("Create a todo");

                    sr.delete(
                                    "/:id",
                                    deleteOutcomes,
                                    (actor, p) -> {
                                        int id = p.param("id", int.class);
                                        if (todos.remove(id) == null) {
                                            return new DeleteOutcome.NotFound(
                                                    "Todo " + id + " not found");
                                        }
                                        return new DeleteOutcome.Deleted();
                                    })
                            .tool("Delete a todo by id");
                });
    }
}
