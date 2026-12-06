package in.jolt;

import java.util.Objects;

/** Immutable metadata describing a registered route, including capability and outcome details. */
public final class RouteSpec {

    private final String method;
    private final String path;
    private final String tool;
    private final String capability;
    private final Class<?> inputType;
    private final OutcomeMap<?> outcomes;
    private final Class<?> outputType;
    private final String feature;
    private final boolean previewable;

    RouteSpec(
            String method,
            String path,
            String tool,
            String capability,
            Class<?> inputType,
            OutcomeMap<?> outcomes) {
        this(method, path, tool, capability, inputType, outcomes, null, null, false);
    }

    RouteSpec(
            String method,
            String path,
            String tool,
            String capability,
            Class<?> inputType,
            OutcomeMap<?> outcomes,
            Class<?> outputType) {
        this(method, path, tool, capability, inputType, outcomes, outputType, null, false);
    }

    RouteSpec(
            String method,
            String path,
            String tool,
            String capability,
            Class<?> inputType,
            OutcomeMap<?> outcomes,
            Class<?> outputType,
            String feature) {
        this(method, path, tool, capability, inputType, outcomes, outputType, feature, false);
    }

    RouteSpec(
            String method,
            String path,
            String tool,
            String capability,
            Class<?> inputType,
            OutcomeMap<?> outcomes,
            Class<?> outputType,
            String feature,
            boolean previewable) {
        this.method = method;
        this.path = path;
        this.tool = tool;
        this.capability = capability;
        this.inputType = inputType;
        this.outcomes = outcomes;
        this.outputType = outputType;
        this.feature = feature;
        this.previewable = previewable;
    }

    public String method() {
        return method;
    }

    public String path() {
        return path;
    }

    public String tool() {
        return tool;
    }

    public String capability() {
        return capability;
    }

    public Class<?> inputType() {
        return inputType;
    }

    public OutcomeMap<?> outcomes() {
        return outcomes;
    }

    public Class<?> outputType() {
        return outputType;
    }

    /** Owning vertical feature slice name, or {@code null} when registered outside a feature. */
    public String feature() {
        return feature;
    }

    /** True when this route supports {@link PlanApply} dry-run preview tokens. */
    public boolean previewable() {
        return previewable;
    }

    RouteSpec withPath(String newPath) {
        return new RouteSpec(
                method,
                newPath,
                tool,
                capability,
                inputType,
                outcomes,
                outputType,
                feature,
                previewable);
    }

    RouteSpec withTool(String newTool) {
        return new RouteSpec(
                method,
                path,
                newTool,
                capability,
                inputType,
                outcomes,
                outputType,
                feature,
                previewable);
    }

    RouteSpec withOutputType(Class<?> newOutputType) {
        return new RouteSpec(
                method,
                path,
                tool,
                capability,
                inputType,
                outcomes,
                newOutputType,
                feature,
                previewable);
    }

    RouteSpec withFeature(String newFeature) {
        return new RouteSpec(
                method,
                path,
                tool,
                capability,
                inputType,
                outcomes,
                outputType,
                newFeature,
                previewable);
    }

    RouteSpec withPreviewable(boolean newPreviewable) {
        return new RouteSpec(
                method,
                path,
                tool,
                capability,
                inputType,
                outcomes,
                outputType,
                feature,
                newPreviewable);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof RouteSpec other)) {
            return false;
        }
        return previewable == other.previewable
                && Objects.equals(method, other.method)
                && Objects.equals(path, other.path)
                && Objects.equals(tool, other.tool)
                && Objects.equals(capability, other.capability)
                && Objects.equals(inputType, other.inputType)
                && Objects.equals(outcomes, other.outcomes)
                && Objects.equals(outputType, other.outputType)
                && Objects.equals(feature, other.feature);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                method,
                path,
                tool,
                capability,
                inputType,
                outcomes,
                outputType,
                feature,
                previewable);
    }

    @Override
    public String toString() {
        return "RouteSpec[method="
                + method
                + ", path="
                + path
                + ", tool="
                + tool
                + ", capability="
                + capability
                + ", inputType="
                + inputType
                + ", outcomes="
                + outcomes
                + ", outputType="
                + outputType
                + ", feature="
                + feature
                + ", previewable="
                + previewable
                + "]";
    }
}
