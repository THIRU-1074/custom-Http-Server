package in.jolt;

/** Handler shapes for capability-scoped routes. */
public interface ScopedHandler {

    /** Reads the capability and params, returning a result, a {@link Reply}, or {@code null}. */
    @FunctionalInterface
    interface Read<C, O> {
        O apply(C cap, Params params) throws Exception;
    }

    /** Takes the capability, params, and bound JSON body, returning a result like {@link Read}. */
    @FunctionalInterface
    interface Write<C, I, O> {
        O apply(C cap, Params params, I body) throws Exception;
    }

    /** Takes the capability and params and returns nothing; the route answers 204. */
    @FunctionalInterface
    interface Run<C> {
        void run(C cap, Params params) throws Exception;
    }

    /**
     * Raw handler receiving the extracted capability alongside {@link Request} and {@link
     * Response}.
     */
    @FunctionalInterface
    interface Raw<C> {
        void handle(C cap, Request req, Response res) throws Exception;
    }
}
