package in.jolt;

import in.jolt.internal.http.Replies;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Exhaustive mapping from every permitted leaf subtype of a sealed type {@code T} to an HTTP status
 * code. Verified at {@link Builder#build()}.
 */
public final class OutcomeMap<T> {

    private final Class<T> type;
    private final Map<Class<? extends T>, Integer> statuses;
    private final Map<Class<?>, Integer> order;

    private OutcomeMap(Class<T> type, Map<Class<? extends T>, Integer> statuses) {
        this.type = type;
        this.statuses = Collections.unmodifiableMap(new LinkedHashMap<>(statuses));
        Map<Class<?>, Integer> ord = new LinkedHashMap<>();
        int index = 0;
        for (Class<? extends T> key : statuses.keySet()) {
            ord.put(key, index++);
        }
        this.order = ord;
    }

    /** Starts building an exhaustive mapping for {@code sealedType}. */
    public static <T> Builder<T> of(Class<T> sealedType) {
        if (sealedType == null || !sealedType.isSealed()) {
            throw new IllegalArgumentException(
                    "OutcomeMap requires a sealed type, got: "
                            + (sealedType == null ? "null" : sealedType.getName()));
        }
        return new Builder<>(sealedType);
    }

    public Class<T> type() {
        return type;
    }

    public Map<Class<? extends T>, Integer> statuses() {
        return statuses;
    }

    /** Returns the mapped HTTP status for {@code outcome}, choosing the closest supertype. */
    public int statusOf(T outcome) {
        Objects.requireNonNull(outcome, "outcome");
        Class<?> actual = outcome.getClass();
        Integer exact = statuses.get(actual);
        if (exact != null) {
            return exact;
        }
        Set<Class<?>> seen = new HashSet<>();
        List<Class<?>> level = List.of(actual);
        while (!level.isEmpty()) {
            Class<?> best = null;
            int bestOrder = Integer.MAX_VALUE;
            for (Class<?> c : level) {
                if (statuses.containsKey(c)) {
                    int ord = order.get(c);
                    if (ord < bestOrder) {
                        best = c;
                        bestOrder = ord;
                    }
                }
            }
            if (best != null) {
                return statuses.get(best);
            }
            List<Class<?>> next = new ArrayList<>();
            for (Class<?> c : level) {
                Class<?> sup = c.getSuperclass();
                if (sup != null && seen.add(sup)) {
                    next.add(sup);
                }
                for (Class<?> i : c.getInterfaces()) {
                    if (seen.add(i)) {
                        next.add(i);
                    }
                }
            }
            level = next;
        }
        throw new IllegalStateException(
                "No status mapped for outcome " + actual.getName() + " in " + type.getSimpleName());
    }

    void write(Request req, Response res, T outcome) {
        if (outcome == null) {
            res.status(HttpStatus.NO_CONTENT);
            return;
        }
        int status = statusOf(outcome);
        if (status < 200 || status == 204 || status == 304) {
            res.status(status);
            return;
        }
        Replies.writeOutcome(req, res, status, outcome, req.joltConfig());
    }

    /**
     * Fluent builder that verifies every permitted concrete subtype is covered on {@link #build()}.
     */
    public static final class Builder<T> {

        private final Class<T> sealedType;
        private final Map<Class<? extends T>, Integer> statuses = new LinkedHashMap<>();

        private Builder(Class<T> sealedType) {
            this.sealedType = sealedType;
        }

        /** Maps {@code type} to {@code status} (200-599, excluding 204 and 304). */
        public <S extends T> Builder<T> on(Class<S> type, int status) {
            checkType(type);
            if (status < 100 || status > 599) {
                throw new IllegalArgumentException("Status must be 100-599, got " + status);
            }
            if (status < 200 || status == 204 || status == 304) {
                throw new IllegalArgumentException(
                        "Bodyless status "
                                + status
                                + " cannot be mapped with on(); use onNoContent() for 204");
            }
            statuses.put(type, status);
            return this;
        }

        /** Maps {@code type} to HTTP 204 No Content without serialising a body. */
        public <S extends T> Builder<T> onNoContent(Class<S> type) {
            checkType(type);
            statuses.put(type, HttpStatus.NO_CONTENT.code());
            return this;
        }

        /** Verifies all permitted leaf subclasses of {@code sealedType} are covered and builds. */
        public OutcomeMap<T> build() {
            List<Class<?>> leaves = new ArrayList<>();
            Set<Class<?>> visited = new HashSet<>();
            visited.add(sealedType);
            if (!Modifier.isAbstract(sealedType.getModifiers())) {
                leaves.add(sealedType);
            }
            collectLeaves(sealedType, leaves, visited);
            List<String> missing = new ArrayList<>();
            for (Class<?> leaf : leaves) {
                if (!isCovered(leaf)) {
                    missing.add(leaf.getSimpleName());
                }
            }
            if (!missing.isEmpty()) {
                throw new IllegalStateException(
                        "Unmapped outcome(s) for "
                                + sealedType.getSimpleName()
                                + ": "
                                + String.join(", ", missing));
            }
            return new OutcomeMap<>(sealedType, statuses);
        }

        private <S extends T> void checkType(Class<S> type) {
            Objects.requireNonNull(type, "type");
            if (!sealedType.isAssignableFrom(type)) {
                throw new IllegalArgumentException(
                        type.getName() + " is not a subtype of " + sealedType.getName());
            }
            if (statuses.containsKey(type)) {
                throw new IllegalArgumentException("Duplicate mapping for " + type.getName());
            }
        }

        private boolean isCovered(Class<?> leaf) {
            if (statuses.containsKey(leaf)) {
                return true;
            }
            for (Class<? extends T> mapped : statuses.keySet()) {
                if (mapped.isAssignableFrom(leaf)) {
                    return true;
                }
            }
            return false;
        }

        private static void collectLeaves(
                Class<?> current, List<Class<?>> leaves, Set<Class<?>> visited) {
            Class<?>[] permitted = current.getPermittedSubclasses();
            if (permitted == null) {
                return;
            }
            for (Class<?> sub : permitted) {
                if (!visited.add(sub)) {
                    continue;
                }
                if (!Modifier.isAbstract(sub.getModifiers()) || !sub.isSealed()) {
                    leaves.add(sub);
                }
                if (sub.isSealed()) {
                    collectLeaves(sub, leaves, visited);
                }
            }
        }
    }
}
