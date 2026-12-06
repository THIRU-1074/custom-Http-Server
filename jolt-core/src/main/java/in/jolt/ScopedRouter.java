package in.jolt;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * Route builder scoped to a {@link Capability}; every route runs the capability's guard(s),
 * extracts {@code C}, and passes it to the handler.
 */
public final class ScopedRouter<C> {

    private final Router router;
    private final String prefix;
    private final Capability<C> capability;
    private final Middleware outerGuard;
    private final String capabilityName;
    private boolean hasOwnRoute;

    ScopedRouter(
            Router router,
            String prefix,
            Capability<C> capability,
            Middleware outerGuard,
            String capabilityName) {
        this.router = router;
        this.prefix = prefix;
        this.capability = capability;
        this.outerGuard = outerGuard;
        this.capabilityName = capabilityName;
    }

    public <O> ScopedRouter<C> get(String path, ScopedHandler.Read<C, O> fn) {
        return register("GET", path, read(fn), null, null);
    }

    public <O> ScopedRouter<C> post(String path, ScopedHandler.Read<C, O> fn) {
        return register("POST", path, read(fn), null, null);
    }

    public <O> ScopedRouter<C> put(String path, ScopedHandler.Read<C, O> fn) {
        return register("PUT", path, read(fn), null, null);
    }

    public <O> ScopedRouter<C> patch(String path, ScopedHandler.Read<C, O> fn) {
        return register("PATCH", path, read(fn), null, null);
    }

    public <I, O> ScopedRouter<C> post(String path, Class<I> in, ScopedHandler.Write<C, I, O> fn) {
        return register("POST", path, write(in, fn), in, null);
    }

    public <I, O> ScopedRouter<C> put(String path, Class<I> in, ScopedHandler.Write<C, I, O> fn) {
        return register("PUT", path, write(in, fn), in, null);
    }

    public <I, O> ScopedRouter<C> patch(String path, Class<I> in, ScopedHandler.Write<C, I, O> fn) {
        return register("PATCH", path, write(in, fn), in, null);
    }

    public ScopedRouter<C> delete(String path, ScopedHandler.Run<C> fn) {
        return register("DELETE", path, run(fn), null, null);
    }

    public ScopedRouter<C> get(String path, ScopedHandler.Raw<C> fn) {
        return register("GET", path, raw(fn), null, null);
    }

    public ScopedRouter<C> post(String path, ScopedHandler.Raw<C> fn) {
        return register("POST", path, raw(fn), null, null);
    }

    public ScopedRouter<C> put(String path, ScopedHandler.Raw<C> fn) {
        return register("PUT", path, raw(fn), null, null);
    }

    public ScopedRouter<C> patch(String path, ScopedHandler.Raw<C> fn) {
        return register("PATCH", path, raw(fn), null, null);
    }

    public ScopedRouter<C> delete(String path, ScopedHandler.Raw<C> fn) {
        return register("DELETE", path, raw(fn), null, null);
    }

    public <O> ScopedRouter<C> get(
            String path, OutcomeMap<O> outcomes, ScopedHandler.Read<C, O> fn) {
        return register("GET", path, readOutcome(outcomes, fn), null, outcomes);
    }

    public <O> ScopedRouter<C> post(
            String path, OutcomeMap<O> outcomes, ScopedHandler.Read<C, O> fn) {
        return register("POST", path, readOutcome(outcomes, fn), null, outcomes);
    }

    public <O> ScopedRouter<C> put(
            String path, OutcomeMap<O> outcomes, ScopedHandler.Read<C, O> fn) {
        return register("PUT", path, readOutcome(outcomes, fn), null, outcomes);
    }

    public <O> ScopedRouter<C> patch(
            String path, OutcomeMap<O> outcomes, ScopedHandler.Read<C, O> fn) {
        return register("PATCH", path, readOutcome(outcomes, fn), null, outcomes);
    }

    public <O> ScopedRouter<C> delete(
            String path, OutcomeMap<O> outcomes, ScopedHandler.Read<C, O> fn) {
        return register("DELETE", path, readOutcome(outcomes, fn), null, outcomes);
    }

    public <I, O> ScopedRouter<C> post(
            String path, Class<I> in, OutcomeMap<O> outcomes, ScopedHandler.Write<C, I, O> fn) {
        return register("POST", path, writeOutcome(in, outcomes, fn), in, outcomes);
    }

    public <I, O> ScopedRouter<C> put(
            String path, Class<I> in, OutcomeMap<O> outcomes, ScopedHandler.Write<C, I, O> fn) {
        return register("PUT", path, writeOutcome(in, outcomes, fn), in, outcomes);
    }

    public <I, O> ScopedRouter<C> patch(
            String path, Class<I> in, OutcomeMap<O> outcomes, ScopedHandler.Write<C, I, O> fn) {
        return register("PATCH", path, writeOutcome(in, outcomes, fn), in, outcomes);
    }

    /** Opens a nested scope whose routes run this scope's guard before {@code inner}'s guard. */
    public <D> ScopedRouter<C> scoped(Capability<D> inner, Consumer<ScopedRouter<D>> routes) {
        Objects.requireNonNull(inner, "inner");
        Objects.requireNonNull(routes, "routes");
        hasOwnRoute = false;
        routes.accept(
                new ScopedRouter<>(
                        router,
                        prefix,
                        inner,
                        effectiveGuard(),
                        capabilityName + ":" + inner.name()));
        hasOwnRoute = false;
        return this;
    }

    /** Tags the most recently registered route as an MCP tool with this description. */
    public ScopedRouter<C> tool(String description) {
        if (!hasOwnRoute) {
            throw new IllegalStateException("tool() must follow a route registration");
        }
        router.tool(description);
        return this;
    }

    /** Records the response body type for the most recently registered route. */
    public ScopedRouter<C> returns(Class<?> outputType) {
        Objects.requireNonNull(outputType, "outputType");
        if (!hasOwnRoute) {
            throw new IllegalStateException("returns() must follow a route registration");
        }
        router.returns(outputType);
        return this;
    }

    /** Marks the most recently registered route as previewable for {@link PlanApply}. */
    public ScopedRouter<C> previewable() {
        if (!hasOwnRoute) {
            throw new IllegalStateException("previewable() must follow a route registration");
        }
        router.previewable();
        return this;
    }

    private ScopedRouter<C> register(
            String method,
            String path,
            Handler handler,
            Class<?> inputType,
            OutcomeMap<?> outcomes) {
        router.route(method, join(prefix, path), handler, capabilityName, inputType, outcomes);
        hasOwnRoute = true;
        return this;
    }

    private static String join(String prefix, String path) {
        Objects.requireNonNull(path, "path");
        String normalized = path.startsWith("/") ? path : "/" + path;
        if (prefix.isEmpty()) {
            return normalized;
        }
        return normalized.equals("/") ? prefix : prefix + normalized;
    }

    private Middleware effectiveGuard() {
        return outerGuard == null ? capability.guard() : outerGuard.then(capability.guard());
    }

    private Handler wrap(ScopedHandler.Raw<C> fn) {
        Middleware guard = effectiveGuard();
        Capability.Extractor<C> extractor = capability.extractor();
        String capName = capability.name();
        return (req, res) ->
                guard.handle(
                        req,
                        res,
                        () -> {
                            C cap = extractor.extract(req);
                            if (cap == null) {
                                throw new IllegalStateException(
                                        "Capability '" + capName + "' extracted null");
                            }
                            fn.handle(cap, req, res);
                        });
    }

    private <O> Handler read(ScopedHandler.Read<C, O> fn) {
        Objects.requireNonNull(fn, "fn");
        return wrap((cap, req, res) -> Router.reply(res, fn.apply(cap, req)));
    }

    private <I, O> Handler write(Class<I> in, ScopedHandler.Write<C, I, O> fn) {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(fn, "fn");
        return wrap((cap, req, res) -> Router.reply(res, fn.apply(cap, req, req.body(in))));
    }

    private Handler run(ScopedHandler.Run<C> fn) {
        Objects.requireNonNull(fn, "fn");
        return wrap(
                (cap, req, res) -> {
                    fn.run(cap, req);
                    res.status(HttpStatus.NO_CONTENT);
                });
    }

    private Handler raw(ScopedHandler.Raw<C> fn) {
        Objects.requireNonNull(fn, "fn");
        return wrap(fn);
    }

    private <O> Handler readOutcome(OutcomeMap<O> outcomes, ScopedHandler.Read<C, O> fn) {
        Objects.requireNonNull(outcomes, "outcomes");
        Objects.requireNonNull(fn, "fn");
        return wrap((cap, req, res) -> outcomes.write(req, res, fn.apply(cap, req)));
    }

    private <I, O> Handler writeOutcome(
            Class<I> in, OutcomeMap<O> outcomes, ScopedHandler.Write<C, I, O> fn) {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(outcomes, "outcomes");
        Objects.requireNonNull(fn, "fn");
        return wrap((cap, req, res) -> outcomes.write(req, res, fn.apply(cap, req, req.body(in))));
    }
}
