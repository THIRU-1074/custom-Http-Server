package in.jolt.internal.contract;

import in.jolt.OutcomeMap;
import in.jolt.RouteSpec;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Pure-JDK JSON Schema 2020-12 and TypeScript/compact type renderer with cycle protection. */
public final class Schemas {

    private static final Set<Class<?>> INTEGER_TYPES =
            Set.of(
                    int.class,
                    Integer.class,
                    long.class,
                    Long.class,
                    short.class,
                    Short.class,
                    byte.class,
                    Byte.class,
                    BigInteger.class);

    private static final Set<Class<?>> NUMBER_TYPES =
            Set.of(double.class, Double.class, float.class, Float.class, BigDecimal.class);

    private static final Set<Class<?>> STRING_TYPES =
            Set.of(String.class, CharSequence.class, char.class, Character.class);

    private static final Set<Class<?>> DATE_TIME_TYPES =
            Set.of(Instant.class, OffsetDateTime.class, ZonedDateTime.class);

    private static final Set<String> TS_RESERVED =
            Set.of(
                    "break",
                    "case",
                    "catch",
                    "class",
                    "const",
                    "continue",
                    "debugger",
                    "default",
                    "delete",
                    "do",
                    "else",
                    "enum",
                    "export",
                    "extends",
                    "false",
                    "finally",
                    "for",
                    "function",
                    "if",
                    "import",
                    "in",
                    "instanceof",
                    "new",
                    "null",
                    "return",
                    "super",
                    "switch",
                    "this",
                    "throw",
                    "true",
                    "try",
                    "typeof",
                    "var",
                    "void",
                    "while",
                    "with",
                    "as",
                    "implements",
                    "interface",
                    "let",
                    "package",
                    "private",
                    "protected",
                    "public",
                    "static",
                    "yield",
                    "any",
                    "boolean",
                    "number",
                    "string",
                    "symbol",
                    "unknown",
                    "never",
                    "object",
                    "undefined");

    private Schemas() {}

    public record Segment(String literal, String paramName, boolean optional, boolean wildcard) {}

    public static List<Segment> parsePath(String path) {
        if (path == null || path.isEmpty()) {
            return List.of();
        }
        List<Segment> segments = new ArrayList<>();
        for (String seg : path.split("/")) {
            if (seg.isEmpty()) {
                continue;
            }
            if (seg.equals("*")) {
                segments.add(new Segment(null, "path", false, true));
            } else if (seg.startsWith(":")) {
                int n = seg.length();
                boolean optional =
                        seg.endsWith("?") && (seg.indexOf('(') < 0 || seg.charAt(n - 2) == ')');
                String body = optional ? seg.substring(1, n - 1) : seg.substring(1);
                int paren = body.indexOf('(');
                String name = paren < 0 ? body : body.substring(0, paren);
                segments.add(new Segment(null, name, optional, false));
            } else {
                segments.add(new Segment(seg, null, false, false));
            }
        }
        return segments;
    }

    public static boolean isInternalPath(String path) {
        return path != null && (path.startsWith("/_jolt/") || path.startsWith("/.well-known/"));
    }

    public static Map<String, Object> jsonSchema(Type type) {
        return jsonSchema(type, new HashSet<>());
    }

    private static Map<String, Object> jsonSchema(Type type, Set<Class<?>> seen) {
        if (type == null) {
            return Map.of("type", "object");
        }
        if (type instanceof WildcardType w) {
            Type[] upper = w.getUpperBounds();
            return jsonSchema(upper.length > 0 ? upper[0] : Object.class, seen);
        }
        if (type instanceof TypeVariable<?> tv) {
            Type[] bounds = tv.getBounds();
            return jsonSchema(bounds.length > 0 ? bounds[0] : Object.class, seen);
        }
        if (type instanceof GenericArrayType ga) {
            return arraySchema(ga.getGenericComponentType(), seen);
        }
        if (type instanceof ParameterizedType pt) {
            Type rawType = pt.getRawType();
            if (!(rawType instanceof Class<?> raw)) {
                return Map.of("type", "object");
            }
            Type[] args = pt.getActualTypeArguments();
            if (raw == Optional.class) {
                return jsonSchema(args.length > 0 ? args[0] : Object.class, seen);
            }
            if (Collection.class.isAssignableFrom(raw) || Iterable.class.isAssignableFrom(raw)) {
                return arraySchema(args.length > 0 ? args[0] : Object.class, seen);
            }
            if (Map.class.isAssignableFrom(raw)) {
                Type valueType = args.length > 1 ? args[1] : Object.class;
                return Map.of(
                        "type", "object", "additionalProperties", jsonSchema(valueType, seen));
            }
            return jsonSchema(raw, seen);
        }
        if (!(type instanceof Class<?> c)) {
            return Map.of("type", "object");
        }
        if (STRING_TYPES.contains(c) || c == LocalDateTime.class || c == Duration.class) {
            return Map.of("type", "string");
        }
        if (c == UUID.class) {
            return Map.of("type", "string", "format", "uuid");
        }
        if (DATE_TIME_TYPES.contains(c)) {
            return Map.of("type", "string", "format", "date-time");
        }
        if (c == LocalDate.class) {
            return Map.of("type", "string", "format", "date");
        }
        if (c == LocalTime.class) {
            return Map.of("type", "string", "format", "time");
        }
        if (INTEGER_TYPES.contains(c)) {
            return Map.of("type", "integer");
        }
        if (NUMBER_TYPES.contains(c)) {
            return Map.of("type", "number");
        }
        if (c == boolean.class || c == Boolean.class) {
            return Map.of("type", "boolean");
        }
        if (c.isArray()) {
            return arraySchema(c.getComponentType(), seen);
        }
        if (Collection.class.isAssignableFrom(c) || Iterable.class.isAssignableFrom(c)) {
            return arraySchema(Object.class, seen);
        }
        if (c.isEnum()) {
            Object[] constants = c.getEnumConstants();
            List<String> names = new ArrayList<>(constants.length);
            for (Object constant : constants) {
                names.add(((Enum<?>) constant).name());
            }
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "string");
            schema.put("enum", names);
            return schema;
        }
        if (c.isRecord()) {
            if (!seen.add(c)) {
                return Map.of();
            }
            try {
                Map<String, Object> props = new LinkedHashMap<>();
                List<String> required = new ArrayList<>();
                for (RecordComponent comp : c.getRecordComponents()) {
                    Type fieldType = comp.getGenericType();
                    props.put(comp.getName(), jsonSchema(fieldType, seen));
                    if (!isOptional(fieldType)) {
                        required.add(comp.getName());
                    }
                }
                Map<String, Object> schema = new LinkedHashMap<>();
                schema.put("type", "object");
                schema.put("properties", props);
                if (!required.isEmpty()) {
                    schema.put("required", required);
                }
                return schema;
            } finally {
                seen.remove(c);
            }
        }
        if (c.isSealed() && Modifier.isAbstract(c.getModifiers())) {
            if (!seen.add(c)) {
                return Map.of();
            }
            try {
                List<Class<?>> leaves = sealedLeaves(c);
                List<Map<String, Object>> variants = new ArrayList<>(leaves.size());
                for (Class<?> leaf : leaves) {
                    variants.add(jsonSchema(leaf, seen));
                }
                return variants.isEmpty() ? Map.of("type", "object") : Map.of("oneOf", variants);
            } finally {
                seen.remove(c);
            }
        }
        return Map.of("type", "object");
    }

    private static Map<String, Object> arraySchema(Type itemType, Set<Class<?>> seen) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "array");
        schema.put("items", jsonSchema(itemType, seen));
        return schema;
    }

    public static boolean isOptional(Type type) {
        return type == Optional.class
                || (type instanceof ParameterizedType pt && pt.getRawType() == Optional.class);
    }

    public static Type unwrapOptional(Type type) {
        if (type instanceof ParameterizedType pt && pt.getRawType() == Optional.class) {
            Type[] args = pt.getActualTypeArguments();
            return args.length > 0 ? args[0] : Object.class;
        }
        return type == Optional.class ? Object.class : type;
    }

    public static List<Class<?>> sealedLeaves(Class<?> sealedType) {
        List<Class<?>> leaves = new ArrayList<>();
        Set<Class<?>> visited = new HashSet<>();
        visited.add(sealedType);
        if (!Modifier.isAbstract(sealedType.getModifiers()) || !sealedType.isSealed()) {
            leaves.add(sealedType);
            return leaves;
        }
        collectSealedLeaves(sealedType, leaves, visited);
        return leaves;
    }

    private static void collectSealedLeaves(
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
                collectSealedLeaves(sub, leaves, visited);
            }
        }
    }

    public static Map<Class<?>, String> collectAndNameTypes(List<RouteSpec> specs) {
        Set<Class<?>> discovered = new LinkedHashSet<>();
        for (RouteSpec spec : specs) {
            if (isInternalPath(spec.path())) {
                continue;
            }
            collectType(spec.inputType(), discovered);
            collectType(spec.outputType(), discovered);
            OutcomeMap<?> outcomes = spec.outcomes();
            if (outcomes != null) {
                collectType(outcomes.type(), discovered);
                for (Class<?> sub : outcomes.statuses().keySet()) {
                    collectType(sub, discovered);
                }
            }
        }
        return assignUniqueNames(discovered);
    }

    private static void collectType(Type type, Set<Class<?>> discovered) {
        if (type == null) {
            return;
        }
        if (type instanceof WildcardType w) {
            for (Type b : w.getUpperBounds()) {
                collectType(b, discovered);
            }
            return;
        }
        if (type instanceof TypeVariable<?> tv) {
            for (Type b : tv.getBounds()) {
                collectType(b, discovered);
            }
            return;
        }
        if (type instanceof GenericArrayType ga) {
            collectType(ga.getGenericComponentType(), discovered);
            return;
        }
        if (type instanceof ParameterizedType pt) {
            collectType(pt.getRawType(), discovered);
            for (Type arg : pt.getActualTypeArguments()) {
                collectType(arg, discovered);
            }
            return;
        }
        if (!(type instanceof Class<?> c)) {
            return;
        }
        if (c.isArray()) {
            collectType(c.getComponentType(), discovered);
            return;
        }
        if (!isNamedContractType(c)) {
            return;
        }
        if (!discovered.add(c)) {
            return;
        }
        if (c.isSealed()) {
            Class<?>[] permitted = c.getPermittedSubclasses();
            if (permitted != null) {
                for (Class<?> sub : permitted) {
                    collectType(sub, discovered);
                }
            }
        }
        if (c.isRecord()) {
            for (RecordComponent comp : c.getRecordComponents()) {
                collectType(comp.getGenericType(), discovered);
            }
        }
    }

    private static boolean isNamedContractType(Class<?> c) {
        return c.isRecord()
                || c.isEnum()
                || (c.isSealed() && Modifier.isAbstract(c.getModifiers()));
    }

    private static Map<Class<?>, String> assignUniqueNames(Set<Class<?>> types) {
        Map<String, List<Class<?>>> bySimple = new LinkedHashMap<>();
        for (Class<?> c : types) {
            bySimple.computeIfAbsent(c.getSimpleName(), k -> new ArrayList<>()).add(c);
        }
        Map<Class<?>, String> result = new LinkedHashMap<>();
        Set<String> used =
                new HashSet<>(Set.of("ApiError", "ClientOptions", "RequestOptions", "Record"));
        for (Map.Entry<String, List<Class<?>>> e : bySimple.entrySet()) {
            if (e.getValue().size() == 1) {
                String name = sanitizeIdentifier(e.getKey());
                if (!used.contains(name)) {
                    result.put(e.getValue().get(0), name);
                    used.add(name);
                }
            }
        }
        for (Class<?> c : types) {
            if (!result.containsKey(c)) {
                String candidate = disambiguateName(c, used);
                result.put(c, candidate);
                used.add(candidate);
            }
        }
        Map<Class<?>, String> ordered = new LinkedHashMap<>();
        for (Class<?> c : types) {
            ordered.put(c, result.get(c));
        }
        return ordered;
    }

    private static String disambiguateName(Class<?> c, Set<String> used) {
        String simple = c.getSimpleName();
        Class<?> enclosing = c.getEnclosingClass();
        if (enclosing != null) {
            String prefix = enclosingChain(enclosing);
            String candidate = sanitizeIdentifier(prefix + "_" + simple);
            if (!used.contains(candidate)) {
                return candidate;
            }
        }
        String pkg = c.getPackageName();
        if (!pkg.isEmpty()) {
            String[] parts = pkg.split("\\.");
            StringBuilder prefix = new StringBuilder();
            for (int i = parts.length - 1; i >= 0; i--) {
                if (prefix.length() > 0) {
                    prefix.insert(0, '_');
                }
                prefix.insert(0, parts[i]);
                String candidate = sanitizeIdentifier(prefix + "_" + simple);
                if (!used.contains(candidate)) {
                    return candidate;
                }
            }
        }
        String base = sanitizeIdentifier(simple);
        int idx = 2;
        while (used.contains(base + "_" + idx)) {
            idx++;
        }
        return base + "_" + idx;
    }

    private static String enclosingChain(Class<?> c) {
        List<String> parts = new ArrayList<>();
        Class<?> cur = c;
        while (cur != null) {
            parts.add(0, cur.getSimpleName());
            cur = cur.getEnclosingClass();
        }
        return String.join("_", parts);
    }

    public static String sanitizeIdentifier(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "_param";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            boolean valid =
                    (ch >= 'a' && ch <= 'z')
                            || (ch >= 'A' && ch <= 'Z')
                            || (ch >= '0' && ch <= '9')
                            || ch == '_'
                            || ch == '$';
            sb.append(valid ? ch : '_');
        }
        if (sb.charAt(0) >= '0' && sb.charAt(0) <= '9') {
            sb.insert(0, '_');
        }
        String id = sb.toString();
        return TS_RESERVED.contains(id) ? id + "_" : id;
    }

    public static String tsType(Type type, Map<Class<?>, String> names) {
        if (type == null) {
            return "unknown";
        }
        if (type instanceof WildcardType w) {
            Type[] upper = w.getUpperBounds();
            return tsType(upper.length > 0 ? upper[0] : Object.class, names);
        }
        if (type instanceof TypeVariable<?> tv) {
            Type[] bounds = tv.getBounds();
            return tsType(bounds.length > 0 ? bounds[0] : Object.class, names);
        }
        if (type instanceof GenericArrayType ga) {
            return tsArray(ga.getGenericComponentType(), names);
        }
        if (type instanceof ParameterizedType pt) {
            Type rawType = pt.getRawType();
            if (!(rawType instanceof Class<?> raw)) {
                return "unknown";
            }
            Type[] args = pt.getActualTypeArguments();
            if (raw == Optional.class) {
                Type inner = args.length > 0 ? args[0] : Object.class;
                return tsType(inner, names) + " | null";
            }
            if (Collection.class.isAssignableFrom(raw) || Iterable.class.isAssignableFrom(raw)) {
                return tsArray(args.length > 0 ? args[0] : Object.class, names);
            }
            if (Map.class.isAssignableFrom(raw)) {
                Type val = args.length > 1 ? args[1] : Object.class;
                return "Record<string, " + tsType(val, names) + ">";
            }
            return tsType(raw, names);
        }
        if (!(type instanceof Class<?> c)) {
            return "unknown";
        }
        String named = names.get(c);
        if (named != null) {
            return named;
        }
        if (STRING_TYPES.contains(c)
                || c == UUID.class
                || DATE_TIME_TYPES.contains(c)
                || c == LocalDate.class
                || c == LocalTime.class
                || c == LocalDateTime.class
                || c == Duration.class) {
            return "string";
        }
        if (INTEGER_TYPES.contains(c) || NUMBER_TYPES.contains(c)) {
            return "number";
        }
        if (c == boolean.class || c == Boolean.class) {
            return "boolean";
        }
        if (c.isArray()) {
            return tsArray(c.getComponentType(), names);
        }
        if (Collection.class.isAssignableFrom(c) || Iterable.class.isAssignableFrom(c)) {
            return "unknown[]";
        }
        if (Map.class.isAssignableFrom(c)
                || (c.isSealed() && !Modifier.isAbstract(c.getModifiers()))) {
            return "Record<string, unknown>";
        }
        return "unknown";
    }

    private static String tsArray(Type elementType, Map<Class<?>, String> names) {
        String elem = tsType(elementType, names);
        return elem.contains(" | ") ? "(" + elem + ")[]" : elem + "[]";
    }

    public static String compactType(Type type, Map<Class<?>, String> names) {
        if (type == null) {
            return "unknown";
        }
        if (type instanceof WildcardType w) {
            Type[] upper = w.getUpperBounds();
            return compactType(upper.length > 0 ? upper[0] : Object.class, names);
        }
        if (type instanceof TypeVariable<?> tv) {
            Type[] bounds = tv.getBounds();
            return compactType(bounds.length > 0 ? bounds[0] : Object.class, names);
        }
        if (type instanceof GenericArrayType ga) {
            return compactType(ga.getGenericComponentType(), names) + "[]";
        }
        if (type instanceof ParameterizedType pt) {
            Type rawType = pt.getRawType();
            if (!(rawType instanceof Class<?> raw)) {
                return "object";
            }
            Type[] args = pt.getActualTypeArguments();
            if (raw == Optional.class) {
                return compactType(args.length > 0 ? args[0] : Object.class, names) + "?";
            }
            if (Collection.class.isAssignableFrom(raw) || Iterable.class.isAssignableFrom(raw)) {
                return compactType(args.length > 0 ? args[0] : Object.class, names) + "[]";
            }
            if (Map.class.isAssignableFrom(raw)) {
                Type val = args.length > 1 ? args[1] : Object.class;
                return "map<string," + compactType(val, names) + ">";
            }
            return compactType(raw, names);
        }
        if (!(type instanceof Class<?> c)) {
            return "object";
        }
        String named = names.get(c);
        if (named != null) {
            return named;
        }
        if (STRING_TYPES.contains(c)) {
            return "string";
        }
        if (c == UUID.class) {
            return "uuid";
        }
        if (DATE_TIME_TYPES.contains(c)) {
            return "datetime";
        }
        if (c == LocalDate.class) {
            return "date";
        }
        if (c == LocalTime.class) {
            return "time";
        }
        if (c == LocalDateTime.class || c == Duration.class) {
            return "string";
        }
        if (c == int.class || c == Integer.class) {
            return "int";
        }
        if (c == long.class || c == Long.class) {
            return "long";
        }
        if (c == short.class || c == Short.class) {
            return "short";
        }
        if (c == byte.class || c == Byte.class) {
            return "byte";
        }
        if (c == BigInteger.class) {
            return "bigint";
        }
        if (c == double.class || c == Double.class) {
            return "double";
        }
        if (c == float.class || c == Float.class) {
            return "float";
        }
        if (c == BigDecimal.class) {
            return "decimal";
        }
        if (c == boolean.class || c == Boolean.class) {
            return "boolean";
        }
        if (c.isArray()) {
            return compactType(c.getComponentType(), names) + "[]";
        }
        if (Collection.class.isAssignableFrom(c) || Iterable.class.isAssignableFrom(c)) {
            return "object[]";
        }
        if (Map.class.isAssignableFrom(c)) {
            return "map<string,object>";
        }
        return "object";
    }
}
