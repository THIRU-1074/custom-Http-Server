package in.jolt;

import java.util.ArrayList;
import java.util.List;

/** Execution mode and recorded side effects for a {@link PlanApply} request. */
public final class PlanContext {

    /** A recorded planned or executed side effect on a previewable route. */
    public record Effect(String kind, Object detail) {}

    private final boolean dryRun;
    private final List<Effect> effects = new ArrayList<>();

    private PlanContext(boolean dryRun) {
        this.dryRun = dryRun;
    }

    static PlanContext dryRun() {
        return new PlanContext(true);
    }

    static PlanContext live() {
        return new PlanContext(false);
    }

    /** True when the current request is executing a {@code Prefer: dry-run} preview. */
    public boolean isDryRun() {
        return dryRun;
    }

    /** Records a named side effect and returns {@code this}. */
    public synchronized PlanContext effect(String kind, Object detail) {
        if (kind == null || kind.isBlank()) {
            throw new IllegalArgumentException("effect kind must not be blank");
        }
        effects.add(new Effect(kind, detail));
        return this;
    }

    /** Immutable snapshot of effects recorded so far. */
    public synchronized List<Effect> effects() {
        return List.copyOf(effects);
    }
}
