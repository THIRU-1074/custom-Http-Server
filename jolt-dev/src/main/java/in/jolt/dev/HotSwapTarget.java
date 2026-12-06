package in.jolt.dev;

import in.jolt.App;
import java.util.Objects;

/** An application and optional resource owned by one hot-swap generation. */
public record HotSwapTarget(App app, AutoCloseable resource) {
    public HotSwapTarget {
        Objects.requireNonNull(app, "app");
    }

    public static HotSwapTarget of(App app, AutoCloseable resource) {
        return new HotSwapTarget(app, resource);
    }
}
