package in.jolt.internal.contract;

import in.jolt.OutcomeMap;
import in.jolt.RouteSpec;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.List;
import java.util.Map;

/** Emits a compact, deterministic Markdown route and schema map for AI agents. */
public final class AgentMapEmitter {

    private AgentMapEmitter() {}

    public static String emit(List<RouteSpec> specs, String title) {
        String heading = title == null || title.isBlank() ? "Jolt App" : title.strip();
        Map<Class<?>, String> names = Schemas.collectAndNameTypes(specs);

        StringBuilder sb = new StringBuilder(512);
        sb.append("# ").append(heading).append("\n\n## Routes\n");

        boolean anyRoute = false;
        for (RouteSpec spec : specs) {
            if (Schemas.isInternalPath(spec.path())) {
                continue;
            }
            anyRoute = true;
            sb.append("- ").append(spec.method()).append(' ').append(spec.path());
            if (spec.feature() != null) {
                sb.append(" [feature:").append(spec.feature()).append(']');
            }
            if (spec.capability() != null) {
                sb.append(" [auth:").append(spec.capability()).append(']');
            }
            if (spec.inputType() != null) {
                sb.append(" [in:").append(Schemas.compactType(spec.inputType(), names)).append(']');
            }
            OutcomeMap<?> outcomes = spec.outcomes();
            if (outcomes != null) {
                sb.append(" [outcomes:");
                boolean first = true;
                for (Map.Entry<? extends Class<?>, Integer> e : outcomes.statuses().entrySet()) {
                    if (!first) {
                        sb.append(',');
                    }
                    first = false;
                    sb.append(e.getValue())
                            .append(':')
                            .append(Schemas.compactType(e.getKey(), names));
                }
                sb.append(']');
            } else if (spec.outputType() != null) {
                sb.append(" [out:")
                        .append(Schemas.compactType(spec.outputType(), names))
                        .append(']');
            }
            if (spec.previewable()) {
                sb.append(" [previewable]");
            }
            if (spec.tool() != null && !spec.tool().isBlank()) {
                sb.append(" - ").append(spec.tool());
            }
            sb.append('\n');
        }
        if (!anyRoute) {
            sb.append("- (none)\n");
        }

        if (!names.isEmpty()) {
            sb.append("\n## Types\n");
            for (Map.Entry<Class<?>, String> entry : names.entrySet()) {
                appendType(sb, entry.getKey(), entry.getValue(), names);
            }
        }
        return sb.toString();
    }

    private static void appendType(
            StringBuilder sb, Class<?> c, String name, Map<Class<?>, String> names) {
        sb.append("- ").append(name);
        if (c.isEnum()) {
            sb.append(" = ");
            Object[] constants = c.getEnumConstants();
            for (int i = 0; i < constants.length; i++) {
                if (i > 0) {
                    sb.append(" | ");
                }
                sb.append(((Enum<?>) constants[i]).name());
            }
            sb.append('\n');
        } else if (c.isRecord()) {
            RecordComponent[] comps = c.getRecordComponents();
            if (comps.length == 0) {
                sb.append(" {}\n");
                return;
            }
            sb.append(" { ");
            for (int i = 0; i < comps.length; i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                RecordComponent comp = comps[i];
                Type fieldType = comp.getGenericType();
                boolean optional = Schemas.isOptional(fieldType);
                Type rendered = optional ? Schemas.unwrapOptional(fieldType) : fieldType;
                sb.append(comp.getName())
                        .append(optional ? "?: " : ": ")
                        .append(Schemas.compactType(rendered, names));
            }
            sb.append(" }\n");
        } else if (c.isSealed()) {
            List<Class<?>> leaves = Schemas.sealedLeaves(c);
            sb.append(" = ");
            for (int i = 0; i < leaves.size(); i++) {
                if (i > 0) {
                    sb.append(" | ");
                }
                sb.append(Schemas.compactType(leaves.get(i), names));
            }
            sb.append('\n');
        }
    }
}
