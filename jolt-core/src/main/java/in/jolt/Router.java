package in.jolt;

import in.jolt.internal.http.Replies;
import in.jolt.internal.routing.RouteTrie;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.function.Consumer;

/**
 * Collects routes, middleware and mounted sub-routers. Register everything before the server
 * starts; registration is not thread-safe.
 */
public class Router {

    private record Layer(String prefix, Middleware middleware) {}

    private record Mount(String prefix, Router router, String feature) {}

    private record Bound(Handler handler, int specIndex) {}

    private final List<Layer> layers = new ArrayList<>();
    private final List<Mount> mounts = new ArrayList<>();
    private final Map<String, RouteTrie<Bound>> routes = new HashMap<>();
    private final List<Route> defs = new ArrayList<>();
    private final List<RouteSpec> specs = new ArrayList<>();

    /** All registered routes, including those of mounted routers, in registration order. */
    public List<Route> routes() {
        List<Route> all = new ArrayList<>(defs);
        for (Mount m : mounts) {
            for (Route r : m.router.routes()) {
                all.add(new Route(r.method(), joinPath(m.prefix, r.path()), r.tool()));
            }
        }
        return List.copyOf(all);
    }

    /** All registered route specifications, including those of mounted routers, in order. */
    public List<RouteSpec> routeSpecs() {
        List<RouteSpec> all = new ArrayList<>(specs);
        for (Mount m : mounts) {
            for (RouteSpec s : m.router.routeSpecs()) {
                all.add(s.withPath(joinPath(m.prefix, s.path())));
            }
        }
        return List.copyOf(all);
    }

    static String joinPath(String prefix, String path) {
        return prefix.isEmpty() ? path : (path.equals("/") ? prefix : prefix + path);
    }

    void stampFeature(String featureName) {
        for (int i = 0; i < specs.size(); i++) {
            specs.set(i, specs.get(i).withFeature(featureName));
        }
        for (Mount m : mounts) {
            m.router.stampFeature(featureName);
        }
    }

    public Router get(String path, Handler h) {
        return route("GET", path, h);
    }

    public Router post(String path, Handler h) {
        return route("POST", path, h);
    }

    public Router put(String path, Handler h) {
        return route("PUT", path, h);
    }

    public Router delete(String path, Handler h) {
        return route("DELETE", path, h);
    }

    public Router patch(String path, Handler h) {
        return route("PATCH", path, h);
    }

    public Router head(String path, Handler h) {
        return route("HEAD", path, h);
    }

    public Router options(String path, Handler h) {
        return route("OPTIONS", path, h);
    }

    /** Typed GET: the result is written as JSON, {@code null} gives 204. */
    public <O> Router get(String path, Typed.Read<O> fn) {
        return get(path, read(fn));
    }

    /** Bodiless typed POST, PUT and PATCH: params and query only, replies like {@link #get}. */
    public <O> Router post(String path, Typed.Read<O> fn) {
        return post(path, read(fn));
    }

    public <O> Router put(String path, Typed.Read<O> fn) {
        return put(path, read(fn));
    }

    public <O> Router patch(String path, Typed.Read<O> fn) {
        return patch(path, read(fn));
    }

    /** Typed POST: binds the JSON body to {@code in} (400 if invalid), then writes the result. */
    public <I, O> Router post(String path, Class<I> in, Typed.Write<I, O> fn) {
        return route("POST", path, write(in, fn), null, in, null);
    }

    public <I, O> Router put(String path, Class<I> in, Typed.Write<I, O> fn) {
        return route("PUT", path, write(in, fn), null, in, null);
    }

    public <I, O> Router patch(String path, Class<I> in, Typed.Write<I, O> fn) {
        return route("PATCH", path, write(in, fn), null, in, null);
    }

    /** Typed DELETE: runs {@code fn} and answers 204. */
    public Router delete(String path, Typed.Run fn) {
        return delete(path, run(fn));
    }

    /**
     * Route-level middleware, run in order before the handler; not calling {@code next.run()} stops
     * the chain. Typed handlers take one; combine more with {@link Middleware#then}.
     */
    public Router get(String path, Middleware mw, Handler h) {
        return get(path, chain(h, mw));
    }

    public Router get(String path, Middleware a, Middleware b, Handler h) {
        return get(path, chain(h, a, b));
    }

    public Router post(String path, Middleware mw, Handler h) {
        return post(path, chain(h, mw));
    }

    public Router post(String path, Middleware a, Middleware b, Handler h) {
        return post(path, chain(h, a, b));
    }

    public Router put(String path, Middleware mw, Handler h) {
        return put(path, chain(h, mw));
    }

    public Router put(String path, Middleware a, Middleware b, Handler h) {
        return put(path, chain(h, a, b));
    }

    public Router patch(String path, Middleware mw, Handler h) {
        return patch(path, chain(h, mw));
    }

    public Router patch(String path, Middleware a, Middleware b, Handler h) {
        return patch(path, chain(h, a, b));
    }

    public Router delete(String path, Middleware mw, Handler h) {
        return delete(path, chain(h, mw));
    }

    public Router delete(String path, Middleware a, Middleware b, Handler h) {
        return delete(path, chain(h, a, b));
    }

    public <O> Router get(String path, Middleware mw, Typed.Read<O> fn) {
        return get(path, chain(read(fn), mw));
    }

    public <O> Router post(String path, Middleware mw, Typed.Read<O> fn) {
        return post(path, chain(read(fn), mw));
    }

    public <O> Router put(String path, Middleware mw, Typed.Read<O> fn) {
        return put(path, chain(read(fn), mw));
    }

    public <O> Router patch(String path, Middleware mw, Typed.Read<O> fn) {
        return patch(path, chain(read(fn), mw));
    }

    public <I, O> Router post(String path, Middleware mw, Class<I> in, Typed.Write<I, O> fn) {
        return route("POST", path, chain(write(in, fn), mw), null, in, null);
    }

    public <I, O> Router put(String path, Middleware mw, Class<I> in, Typed.Write<I, O> fn) {
        return route("PUT", path, chain(write(in, fn), mw), null, in, null);
    }

    public <I, O> Router patch(String path, Middleware mw, Class<I> in, Typed.Write<I, O> fn) {
        return route("PATCH", path, chain(write(in, fn), mw), null, in, null);
    }

    public Router delete(String path, Middleware mw, Typed.Run fn) {
        return delete(path, chain(run(fn), mw));
    }

    /** Typed routes with exhaustive sealed {@link OutcomeMap} status mapping. */
    public <O> Router get(String path, OutcomeMap<O> outcomes, Typed.Read<O> fn) {
        return route("GET", path, readOutcome(outcomes, fn), null, null, outcomes);
    }

    public <O> Router post(String path, OutcomeMap<O> outcomes, Typed.Read<O> fn) {
        return route("POST", path, readOutcome(outcomes, fn), null, null, outcomes);
    }

    public <O> Router put(String path, OutcomeMap<O> outcomes, Typed.Read<O> fn) {
        return route("PUT", path, readOutcome(outcomes, fn), null, null, outcomes);
    }

    public <O> Router patch(String path, OutcomeMap<O> outcomes, Typed.Read<O> fn) {
        return route("PATCH", path, readOutcome(outcomes, fn), null, null, outcomes);
    }

    public <O> Router delete(String path, OutcomeMap<O> outcomes, Typed.Read<O> fn) {
        return route("DELETE", path, readOutcome(outcomes, fn), null, null, outcomes);
    }

    public <I, O> Router post(
            String path, Class<I> in, OutcomeMap<O> outcomes, Typed.Write<I, O> fn) {
        return route("POST", path, writeOutcome(in, outcomes, fn), null, in, outcomes);
    }

    public <I, O> Router put(
            String path, Class<I> in, OutcomeMap<O> outcomes, Typed.Write<I, O> fn) {
        return route("PUT", path, writeOutcome(in, outcomes, fn), null, in, outcomes);
    }

    public <I, O> Router patch(
            String path, Class<I> in, OutcomeMap<O> outcomes, Typed.Write<I, O> fn) {
        return route("PATCH", path, writeOutcome(in, outcomes, fn), null, in, outcomes);
    }

    public <O> Router get(String path, Middleware mw, OutcomeMap<O> outcomes, Typed.Read<O> fn) {
        Objects.requireNonNull(mw, "mw");
        return route("GET", path, chain(readOutcome(outcomes, fn), mw), null, null, outcomes);
    }

    public <O> Router post(String path, Middleware mw, OutcomeMap<O> outcomes, Typed.Read<O> fn) {
        Objects.requireNonNull(mw, "mw");
        return route("POST", path, chain(readOutcome(outcomes, fn), mw), null, null, outcomes);
    }

    public <O> Router put(String path, Middleware mw, OutcomeMap<O> outcomes, Typed.Read<O> fn) {
        Objects.requireNonNull(mw, "mw");
        return route("PUT", path, chain(readOutcome(outcomes, fn), mw), null, null, outcomes);
    }

    public <O> Router patch(String path, Middleware mw, OutcomeMap<O> outcomes, Typed.Read<O> fn) {
        Objects.requireNonNull(mw, "mw");
        return route("PATCH", path, chain(readOutcome(outcomes, fn), mw), null, null, outcomes);
    }

    public <O> Router delete(String path, Middleware mw, OutcomeMap<O> outcomes, Typed.Read<O> fn) {
        Objects.requireNonNull(mw, "mw");
        return route("DELETE", path, chain(readOutcome(outcomes, fn), mw), null, null, outcomes);
    }

    public <I, O> Router post(
            String path, Middleware mw, Class<I> in, OutcomeMap<O> outcomes, Typed.Write<I, O> fn) {
        Objects.requireNonNull(mw, "mw");
        return route("POST", path, chain(writeOutcome(in, outcomes, fn), mw), null, in, outcomes);
    }

    public <I, O> Router put(
            String path, Middleware mw, Class<I> in, OutcomeMap<O> outcomes, Typed.Write<I, O> fn) {
        Objects.requireNonNull(mw, "mw");
        return route("PUT", path, chain(writeOutcome(in, outcomes, fn), mw), null, in, outcomes);
    }

    public <I, O> Router patch(
            String path, Middleware mw, Class<I> in, OutcomeMap<O> outcomes, Typed.Write<I, O> fn) {
        Objects.requireNonNull(mw, "mw");
        return route("PATCH", path, chain(writeOutcome(in, outcomes, fn), mw), null, in, outcomes);
    }

    /** Registers capability-scoped routes whose handlers receive the extracted {@code C}. */
    public <C> Router scoped(Capability<C> capability, Consumer<ScopedRouter<C>> routes) {
        Objects.requireNonNull(capability, "capability");
        Objects.requireNonNull(routes, "routes");
        routes.accept(new ScopedRouter<>(this, "", capability, null, capability.name()));
        return this;
    }

    /** Registers capability-scoped routes directly on this router under {@code prefix}. */
    public <C> Router scoped(
            String prefix, Capability<C> capability, Consumer<ScopedRouter<C>> routes) {
        Objects.requireNonNull(prefix, "prefix");
        Objects.requireNonNull(capability, "capability");
        Objects.requireNonNull(routes, "routes");
        routes.accept(
                new ScopedRouter<>(this, normalize(prefix), capability, null, capability.name()));
        return this;
    }

    private static Handler chain(Handler h, Middleware... mws) {
        Handler out = h;
        for (int i = mws.length - 1; i >= 0; i--) {
            Middleware mw = mws[i];
            Handler inner = out;
            out = (req, res) -> mw.handle(req, res, () -> inner.handle(req, res));
        }
        return out;
    }

    private static <O> Handler read(Typed.Read<O> fn) {
        return (req, res) -> reply(res, fn.apply(req));
    }

    private static <I, O> Handler write(Class<I> in, Typed.Write<I, O> fn) {
        return (req, res) -> reply(res, fn.apply(req, req.body(in)));
    }

    private static Handler run(Typed.Run fn) {
        return (req, res) -> {
            fn.run(req);
            res.status(HttpStatus.NO_CONTENT);
        };
    }

    private static <O> Handler readOutcome(OutcomeMap<O> outcomes, Typed.Read<O> fn) {
        Objects.requireNonNull(outcomes, "outcomes");
        Objects.requireNonNull(fn, "fn");
        return (req, res) -> outcomes.write(req, res, fn.apply(req));
    }

    private static <I, O> Handler writeOutcome(
            Class<I> in, OutcomeMap<O> outcomes, Typed.Write<I, O> fn) {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(outcomes, "outcomes");
        Objects.requireNonNull(fn, "fn");
        return (req, res) -> outcomes.write(req, res, fn.apply(req, req.body(in)));
    }

    static void reply(Response res, Object out) {
        if (out == null) {
            res.status(HttpStatus.NO_CONTENT);
        } else if (out instanceof Reply<?> r) {
            Replies.write(res, r);
        } else {
            res.json(out);
        }
    }

    /** Tags the most recently registered route as an MCP tool with this description. */
    public Router tool(String description) {
        if (defs.isEmpty()) {
            throw new IllegalStateException("tool() must follow a route registration");
        }
        int last = defs.size() - 1;
        Route r = defs.get(last);
        defs.set(last, new Route(r.method(), r.path(), description));
        specs.set(last, specs.get(last).withTool(description));
        return this;
    }

    /** Records the response body type for the most recently registered route. */
    public Router returns(Class<?> outputType) {
        Objects.requireNonNull(outputType, "outputType");
        if (specs.isEmpty()) {
            throw new IllegalStateException("returns() must follow a route registration");
        }
        int last = specs.size() - 1;
        specs.set(last, specs.get(last).withOutputType(outputType));
        return this;
    }

    /** Marks the most recently registered route as previewable for {@link PlanApply}. */
    public Router previewable() {
        if (specs.isEmpty()) {
            throw new IllegalStateException("previewable() must follow a route registration");
        }
        int last = specs.size() - 1;
        specs.set(last, specs.get(last).withPreviewable(true));
        return this;
    }

    /**
     * Serves WebSocket connections at {@code path} (a GET route, so middleware such as
     * authentication runs before the upgrade). Needs a live server, not {@code JoltTest}.
     */
    public WebSocketRoute ws(String path, WebSocketHandler handler) {
        WebSocketRoute route = new WebSocketRoute(handler);
        get(path, route::handshake);
        return route;
    }

    /** Runs {@code mw} for every request, in registration order. */
    public Router use(Middleware mw) {
        return use("/", mw);
    }

    /** Runs {@code mw} for requests at or under {@code prefix}, in registration order. */
    public Router use(String prefix, Middleware mw) {
        layers.add(new Layer(normalize(prefix), mw));
        return this;
    }

    /** Mounts {@code router} under {@code prefix}. The longest matching prefix wins. */
    public Router use(String prefix, Router router) {
        return useFeature(prefix, router, null);
    }

    Router useFeature(String prefix, Router router, String feature) {
        mounts.add(new Mount(normalize(prefix), router, feature));
        mounts.sort(Comparator.comparingInt((Mount m) -> m.prefix.length()).reversed());
        return this;
    }

    /** Registers {@code module}'s routes on this router. */
    public Router module(RouteModule module) {
        module.register(this);
        return this;
    }

    /** Registers {@code module}'s routes on a new router mounted under {@code prefix}. */
    public Router module(String prefix, RouteModule module) {
        Router sub = new Router();
        module.register(sub);
        return use(prefix, sub);
    }

    private Router route(String method, String path, Handler h) {
        return route(method, path, h, null, null, null);
    }

    Router route(
            String method,
            String path,
            Handler h,
            String capability,
            Class<?> inputType,
            OutcomeMap<?> outcomes) {
        int idx = specs.size();
        routes.computeIfAbsent(method, k -> new RouteTrie<>()).insert(path, new Bound(h, idx));
        String normalizedPath = path.startsWith("/") ? path : "/" + path;
        defs.add(new Route(method, normalizedPath, null));
        specs.add(new RouteSpec(method, normalizedPath, null, capability, inputType, outcomes));
        return this;
    }

    void run(Request req, Response res, String path, Middleware.Next done) throws Exception {
        run(req, res, path, "", null, done);
    }

    private void run(
            Request req,
            Response res,
            String path,
            String mountPrefix,
            String featureName,
            Middleware.Next done)
            throws Exception {
        List<Middleware> chain =
                layers.stream()
                        .filter(l -> matches(l.prefix, path))
                        .map(Layer::middleware)
                        .toList();
        step(chain, 0, req, res, path, mountPrefix, featureName, done);
    }

    private void step(
            List<Middleware> chain,
            int i,
            Request req,
            Response res,
            String path,
            String mountPrefix,
            String featureName,
            Middleware.Next done)
            throws Exception {
        if (i < chain.size()) {
            chain.get(i)
                    .handle(
                            req,
                            res,
                            () ->
                                    step(
                                            chain,
                                            i + 1,
                                            req,
                                            res,
                                            path,
                                            mountPrefix,
                                            featureName,
                                            done));
        } else {
            mount(0, req, res, path, mountPrefix, featureName, done);
        }
    }

    private void mount(
            int from,
            Request req,
            Response res,
            String path,
            String mountPrefix,
            String featureName,
            Middleware.Next done)
            throws Exception {
        int i = from;
        while (i < mounts.size() && !matches(mounts.get(i).prefix, path)) {
            i++;
        }
        if (i == mounts.size()) {
            invoke(req, res, path, mountPrefix, featureName, done);
            return;
        }
        Mount m = mounts.get(i);
        int next = i + 1;
        String rest = path.substring(m.prefix.length());
        String nextPrefix = joinPath(mountPrefix, m.prefix);
        String nextFeature = m.feature != null ? m.feature : featureName;
        m.router.run(
                req,
                res,
                rest.isEmpty() ? "/" : rest,
                nextPrefix,
                nextFeature,
                () -> mount(next, req, res, path, mountPrefix, featureName, done));
    }

    private void invoke(
            Request req,
            Response res,
            String path,
            String mountPrefix,
            String featureName,
            Middleware.Next done)
            throws Exception {
        String method = req.method();
        RouteTrie.Match<Bound> hit = find(method, path);
        if (hit == null && method.equals("HEAD")) {
            hit = find("GET", path);
        }
        if (hit != null) {
            Bound bound = hit.value();
            RouteSpec spec = specs.get(bound.specIndex());
            String resolvedFeature = spec.feature() != null ? spec.feature() : featureName;
            RouteSpec resolved =
                    spec.withPath(joinPath(mountPrefix, spec.path())).withFeature(resolvedFeature);
            req.matchedRoute(resolved);
            req.params(hit.params());
            bound.handler().handle(req, res);
            return;
        }
        TreeSet<String> allowed = new TreeSet<>();
        routes.forEach(
                (m, trie) -> {
                    if (trie.find(path) != null) {
                        allowed.add(m);
                    }
                });
        if (allowed.isEmpty()) {
            done.run();
            return;
        }
        res.header("Allow", String.join(", ", allowed));
        res.status(
                method.equals("OPTIONS") ? HttpStatus.NO_CONTENT : HttpStatus.METHOD_NOT_ALLOWED);
    }

    private RouteTrie.Match<Bound> find(String method, String path) {
        RouteTrie<Bound> trie = routes.get(method);
        return trie == null ? null : trie.find(path);
    }

    private static String normalize(String prefix) {
        String p = prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
        return p.isEmpty() || p.startsWith("/") ? p : "/" + p;
    }

    private static boolean matches(String prefix, String path) {
        return prefix.isEmpty() || path.equals(prefix) || path.startsWith(prefix + "/");
    }
}
