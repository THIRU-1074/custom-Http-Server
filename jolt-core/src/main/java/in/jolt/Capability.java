package in.jolt;

import java.util.Objects;

/**
 * Named guard-and-extractor pair used by {@link ScopedRouter} to authorize a route and supply a
 * typed capability value to its handler.
 */
public final class Capability<C> {

    /** Extracts a capability value from an authorized request. */
    @FunctionalInterface
    public interface Extractor<C> {
        C extract(Request req) throws Exception;
    }

    private static final Middleware NO_OP = (req, res, next) -> next.run();

    private final String name;
    private final Middleware guard;
    private final Extractor<C> extractor;

    private Capability(String name, Middleware guard, Extractor<C> extractor) {
        this.name = requireNonBlank(name, "Capability name");
        this.guard = Objects.requireNonNull(guard, "guard");
        this.extractor = Objects.requireNonNull(extractor, "extractor");
    }

    public static <C> Capability<C> of(String name, Middleware guard, Extractor<C> extractor) {
        return new Capability<>(name, guard, extractor);
    }

    public static <C> Capability<C> of(String name, Extractor<C> extractor) {
        return new Capability<>(name, NO_OP, extractor);
    }

    public String name() {
        return name;
    }

    public Middleware guard() {
        return guard;
    }

    public Extractor<C> extractor() {
        return extractor;
    }

    /** Returns a refined capability running {@code extraGuard} after this capability's guard. */
    public Capability<C> refine(String subName, Middleware extraGuard) {
        String sub = requireNonBlank(subName, "Sub-capability name");
        Objects.requireNonNull(extraGuard, "extraGuard");
        return new Capability<>(name + ":" + sub, guard.then(extraGuard), extractor);
    }

    private static String requireNonBlank(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
        return value;
    }
}
