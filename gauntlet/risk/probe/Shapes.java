package gauntlet.risk.probe;

import gauntlet.risk.probe.Endpoints.Endpoint;
import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.YearMonth;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ValueConstants;
import org.springframework.web.util.UriUtils;

/** What a request of an endpoint is made of, its neutral values and the boundary values of gauntlet/risks.md. */
final class Shapes {
    static final int MANY = 10_000;
    private static final int DEPTH = 3;

    enum Kind { DECIMAL, BIG_INTEGER, INTEGER, TEXT, DATE, DATE_TIME, INSTANT, TIME, YEAR_MONTH, ID, BOOLEAN, ENUM,
        COLLECTION, MAP, OBJECT, OTHER }

    /** A boundary value with its label in the report; a costly one is sent after the cheap ones of every field. */
    record Value(Object json, String label, boolean costly) {
    }

    /** A field of the body (the path of its JSON keys; empty: the body itself) or a request parameter. */
    record Part(List<String> path, Type type, boolean parameter, Object sample) {
        Part(List<String> path, Type type, boolean parameter) {
            this(path, type, parameter, null);
        }

        String label() {
            return path.isEmpty() ? "body" : String.join(".", path);
        }
    }

    /** The parts of an endpoint's request: the body type (or null), the request parameters, the path variables. */
    record Shape(Type body, List<Part> parameters, List<String> required, List<String> pathVariables) {
    }

    private Shapes() {
    }

    static Shape of(Endpoint endpoint) {
        Type body = null;
        List<Part> parameters = new ArrayList<>();
        List<String> required = new ArrayList<>();
        for (MethodParameter parameter : endpoint.handler().getMethodParameters()) {
            if (parameter.hasParameterAnnotation(RequestBody.class)) {
                body = parameter.getGenericParameterType();
            }
            RequestParam param = parameter.getParameterAnnotation(RequestParam.class);
            String name = param == null ? null : name(param.name(), param.value(), parameter);
            if (name != null && kind(raw(parameter.getGenericParameterType())) != Kind.OBJECT) {
                parameters.add(new Part(List.of(name), parameter.getGenericParameterType(), true));
                if (param.required() && ValueConstants.DEFAULT_NONE.equals(param.defaultValue())) {
                    required.add(name);
                }
            }
        }
        return new Shape(body, parameters, required, pathVariables(endpoint.pattern()));
    }

    /** The fields of a body type; the body itself when it is not an object (a list, a string). */
    static List<Part> bodyParts(Type type) {
        List<Part> parts = new ArrayList<>();
        if (kind(raw(type)) == Kind.OBJECT) {
            collect(type, new ArrayList<>(), parts, new ArrayDeque<>());
        } else {
            parts.add(new Part(List.of(), type, false));
        }
        return parts;
    }

    /** The fields of a body type, enriching collection parts with a non-null element sample from the fixture body. */
    static List<Part> bodyParts(Type type, Object document) {
        List<Part> rawParts = bodyParts(type);
        if (document == null) {
            return rawParts;
        }
        List<Part> enriched = new ArrayList<>(rawParts.size());
        for (Part part : rawParts) {
            Object sample = kind(raw(part.type())) == Kind.COLLECTION ? sampleAt(document, part.path()) : part.sample();
            enriched.add(sample == part.sample() ? part : new Part(part.path(), part.type(), part.parameter(), sample));
        }
        return enriched;
    }

    private static Object sampleAt(Object document, List<String> path) {
        Object at = document;
        for (String key : path) {
            at = at instanceof Map<?, ?> map ? map.get(key) : null;
        }
        return at instanceof List<?> list && !list.isEmpty() && list.get(0) != null ? list.get(0) : null;
    }

    /**
     * A body type that tells nothing of its fields - Object, a Map, a JsonNode: the probe takes its parts from the
     * correct body the project gave (documentParts). A typed collection or a scalar keeps the body itself as its part.
     */
    static boolean untyped(Type type) {
        Class<?> raw = raw(type);
        if (raw == Object.class || Map.class.isAssignableFrom(raw)) {
            return true;
        }
        for (Class<?> c = raw; c != null; c = c.getSuperclass()) {
            // Jackson 2 (com.fasterxml.jackson.databind) and Jackson 3 (tools.jackson.databind)
            if (c.getName().endsWith(".databind.JsonNode")) {
                return true;
            }
        }
        return false;
    }

    /** The parts of a correct body the project gave, when its Java type tells nothing (untyped). */
    static List<Part> documentParts(Object document, List<String> path) {
        List<Part> parts = new ArrayList<>();
        if (document instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                List<String> at = new ArrayList<>(path);
                at.add(String.valueOf(entry.getKey()));
                parts.addAll(documentParts(entry.getValue(), at));
            }
        } else if (document != null) {
            Class<?> type = document instanceof Json.Literal || document instanceof Number ? BigDecimal.class
                    : document instanceof List<?> ? List.class : document instanceof String ? String.class : Boolean.class;
            Object sample = document instanceof List<?> list && !list.isEmpty() ? list.get(0) : null;
            parts.add(new Part(path, type, false, sample));
        }
        return parts;
    }

    static Object neutral(Type type) {
        return neutral(type, 0);
    }

    /** Boundary values for a part, repeating a non-null element sample for untyped lists from fixtures. */
    static List<Value> values(Part part, int digits) {
        if (kind(raw(part.type())) == Kind.COLLECTION) {
            Object item = part.sample() != null ? Json.copy(part.sample()) : neutralOrText(element(part.type()), 1);
            return List.of(costly(Collections.nCopies(MANY, item), MANY + " elements"));
        }
        return values(part.type(), digits);
    }

    /**
     * The boundary values of a type (gauntlet/risks.md, risk-storage and risk-input-cost). {@code digits}: the integer
     * digits of the long number, more than any NUMERIC column of the project takes (gauntlet/tools/risk_map.py).
     */
    static List<Value> values(Type type, int digits) {
        Class<?> raw = raw(type);
        String integer = "9".repeat(digits);
        String label = "a number of " + digits + " integer digits";
        return switch (kind(raw)) {
            case DECIMAL -> List.of(literal("-0.00"), literal(integer + ".99", label),
                    costly(new Json.Literal("1E+20000000"), "1E+20000000"),
                    costly(new Json.Literal("1E-20000000"), "1E-20000000"));
            case BIG_INTEGER -> List.of(literal(integer, label), costly(new Json.Literal("1E+20000000"), "1E+20000000"));
            case INTEGER -> integers(raw);
            case TEXT -> texts(integer + ".99", label);
            case DATE -> dates("not-a-date", "0001-01-01", "9999-12-31");
            case DATE_TIME -> dates("not-a-date-time", "0001-01-01T00:00:00", "9999-12-31T23:59:59");
            case INSTANT -> dates("not-an-instant", "0001-01-01T00:00:00Z", "9999-12-31T23:59:59Z");
            case TIME -> dates("25:61");
            case YEAR_MONTH -> dates("not-a-month", "0001-01", "9999-12");
            case ID -> dates("not-a-uuid");
            case COLLECTION -> List.of(costly(Collections.nCopies(MANY, neutralOrText(element(type), 1)), MANY + " elements"));
            default -> List.of();
        };
    }

    /** The same boundary values for a request parameter: its text; a boolean is "true" or "false". */
    static String parameterText(Object json) {
        return json instanceof Json.Literal || json instanceof String || json instanceof Boolean ? json.toString() : null;
    }

    static List<String> pathVariables(String pattern) {
        List<String> names = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '{' && depth++ == 0) {
                start = i + 1;
            } else if (c == '}' && depth > 0 && --depth == 0) {
                names.add(variable(pattern.substring(start, i)));
            }
        }
        return names;
    }

    /** The path of a pattern with its variables filled in; a variable without a value gets {@link #anyValue}. */
    static String expand(String pattern, Map<String, String> values) {
        StringBuilder out = new StringBuilder();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '{') {
                start = depth++ == 0 ? i + 1 : start;
            } else if (c == '}' && depth > 0) {
                if (--depth == 0) {
                    String declaration = pattern.substring(start, i);
                    String value = values.get(variable(declaration));
                    out.append(UriUtils.encodePathSegment(value == null ? anyValue(declaration) : value,
                            StandardCharsets.UTF_8));
                }
            } else if (depth == 0) {
                out.append(c);
            }
        }
        return out.toString().replace("**", "probe").replace("*", "probe");
    }

    /** The raw class of a type and of its type arguments: List<CreditRequest> gives List and CreditRequest. */
    static List<Class<?>> classesOf(Type type) {
        List<Class<?>> classes = new ArrayList<>();
        classes.add(raw(type));
        if (type instanceof ParameterizedType parameterized) {
            for (Type argument : parameterized.getActualTypeArguments()) {
                classes.addAll(classesOf(argument));
            }
        } else if (type instanceof GenericArrayType array) {
            classes.addAll(classesOf(array.getGenericComponentType()));
        }
        return classes;
    }

    static Kind kind(Class<?> type) {
        if (type == BigDecimal.class || type == double.class || type == Double.class || type == float.class
                || type == Float.class) {
            return Kind.DECIMAL;
        }
        if (type == BigInteger.class) {
            return Kind.BIG_INTEGER;
        }
        if (List.of(int.class, Integer.class, long.class, Long.class, short.class, Short.class, byte.class, Byte.class)
                .contains(type)) {
            return Kind.INTEGER;
        }
        if (CharSequence.class.isAssignableFrom(type) || type == char.class || type == Character.class) {
            return Kind.TEXT;
        }
        return timeOrOther(type);
    }

    static Class<?> raw(Type type) {
        if (type instanceof Class<?> c) {
            return c;
        }
        if (type instanceof ParameterizedType parameterized) {
            return raw(parameterized.getRawType());
        }
        if (type instanceof GenericArrayType array) {
            return java.lang.reflect.Array.newInstance(raw(array.getGenericComponentType()), 0).getClass();
        }
        if (type instanceof WildcardType wildcard && wildcard.getUpperBounds().length > 0) {
            return raw(wildcard.getUpperBounds()[0]);
        }
        return Object.class;
    }

    static Type element(Type type) {
        if (type instanceof ParameterizedType parameterized && parameterized.getActualTypeArguments().length > 0) {
            return parameterized.getActualTypeArguments()[0];
        }
        if (type instanceof GenericArrayType array) {
            return array.getGenericComponentType();
        }
        Class<?> raw = raw(type);
        return raw.isArray() ? raw.getComponentType() : Object.class;
    }

    private static Kind timeOrOther(Class<?> type) {
        if (type == LocalDate.class) {
            return Kind.DATE;
        }
        if (type == LocalDateTime.class) {
            return Kind.DATE_TIME;
        }
        if (type == Instant.class || type == OffsetDateTime.class || type == ZonedDateTime.class || type == Date.class) {
            return Kind.INSTANT;
        }
        if (type == LocalTime.class || type == OffsetTime.class) {
            return Kind.TIME;
        }
        if (type == YearMonth.class) {
            return Kind.YEAR_MONTH;
        }
        if (type == UUID.class) {
            return Kind.ID;
        }
        return otherKind(type);
    }

    private static Kind otherKind(Class<?> type) {
        if (type == boolean.class || type == Boolean.class) {
            return Kind.BOOLEAN;
        }
        if (type.isEnum()) {
            return Kind.ENUM;
        }
        if (type.isArray() && type != byte[].class || Collection.class.isAssignableFrom(type)) {
            return Kind.COLLECTION;
        }
        if (Map.class.isAssignableFrom(type)) {
            return Kind.MAP;
        }
        boolean plain = !type.isPrimitive() && !type.isInterface() && !type.isArray()
                && !Modifier.isAbstract(type.getModifiers()) && !type.getName().startsWith("java.");
        return plain ? Kind.OBJECT : Kind.OTHER;
    }

    private static Object neutral(Type type, int depth) {
        Class<?> raw = raw(type);
        return switch (kind(raw)) {
            case DECIMAL -> new Json.Literal("1.00");
            case BIG_INTEGER, INTEGER -> new Json.Literal("1");
            case TEXT -> "probe";
            case DATE -> LocalDate.now().toString();
            case DATE_TIME -> LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS).toString();
            case INSTANT -> Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
            case TIME -> "12:00:00";
            case YEAR_MONTH -> YearMonth.now().toString();
            case ID -> UUID.randomUUID().toString();
            case BOOLEAN -> Boolean.FALSE;
            case ENUM -> raw.getEnumConstants().length == 0 ? null : ((Enum<?>) raw.getEnumConstants()[0]).name();
            case COLLECTION -> depth >= DEPTH ? new ArrayList<>() : new ArrayList<>(List.of(neutralOrText(element(type), depth)));
            case MAP -> new LinkedHashMap<>();
            case OBJECT -> depth >= DEPTH ? null : object(raw, depth);
            case OTHER -> null;
        };
    }

    private static Object neutralOrText(Type type, int depth) {
        Object value = neutral(type, depth + 1);
        return value == null ? "probe" : value;
    }

    private static Map<String, Object> object(Class<?> type, int depth) {
        Map<String, Object> object = new LinkedHashMap<>();
        for (Property property : properties(type)) {
            object.put(property.name(), neutral(property.type(), depth + 1));
        }
        return object;
    }

    private static void collect(Type type, List<String> path, List<Part> out, Deque<Class<?>> open) {
        Class<?> raw = raw(type);
        if (open.contains(raw)) {
            return;
        }
        open.push(raw);
        for (Property property : properties(raw)) {
            List<String> at = new ArrayList<>(path);
            at.add(property.name());
            if (kind(raw(property.type())) == Kind.OBJECT && at.size() < DEPTH) {
                collect(property.type(), at, out, open);
            } else {
                out.add(new Part(at, property.type(), false));
            }
        }
        open.pop();
    }

    /** A JSON property of a request type: a record component or a field, named as Jackson names it by default. */
    private record Property(String name, Type type) {
    }

    private static List<Property> properties(Class<?> type) {
        List<Property> found = new ArrayList<>();
        if (type.isRecord()) {
            for (RecordComponent component : type.getRecordComponents()) {
                AnnotatedElement[] places = {component, component.getAccessor(), field(type, component.getName())};
                property(component.getName(), component.getGenericType(), places, found);
            }
            return found;
        }
        Deque<Class<?>> chain = new ArrayDeque<>();
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            chain.push(c);
        }
        for (Class<?> c : chain) {
            for (Field field : c.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) && !Modifier.isTransient(field.getModifiers())
                        && !field.isSynthetic()) {
                    property(field.getName(), field.getGenericType(), new AnnotatedElement[] {field}, found);
                }
            }
        }
        return found;
    }

    private static void property(String name, Type type, AnnotatedElement[] places, List<Property> found) {
        String json = name;
        for (AnnotatedElement place : places) {
            if (place == null) {
                continue;
            }
            for (Annotation annotation : place.getAnnotations()) {
                String kind = annotation.annotationType().getSimpleName();
                if ("JsonIgnore".equals(kind) && Boolean.TRUE.equals(attribute(annotation, "value"))) {
                    return;
                }
                Object value = "JsonProperty".equals(kind) ? attribute(annotation, "value") : null;
                if (value instanceof String text && !text.isEmpty()) {
                    json = text;
                }
            }
        }
        found.add(new Property(json, type));
    }

    private static Object attribute(Annotation annotation, String name) {
        try {
            Method method = annotation.annotationType().getMethod(name);
            return method.invoke(annotation);
        } catch (ReflectiveOperationException absent) {
            return null;
        }
    }

    private static Field field(Class<?> type, String name) {
        try {
            return type.getDeclaredField(name);
        } catch (NoSuchFieldException absent) {
            return null;
        }
    }

    private static String name(String name, String value, MethodParameter parameter) {
        if (!name.isEmpty()) {
            return name;
        }
        if (!value.isEmpty()) {
            return value;
        }
        parameter.initParameterNameDiscovery(new org.springframework.core.DefaultParameterNameDiscoverer());
        return parameter.getParameterName();
    }

    /** A path variable the project gave no value for: the first word of {action:suspend|activate}, else a UUID. */
    private static String anyValue(String declaration) {
        int colon = declaration.indexOf(':');
        String regex = colon < 0 ? "" : declaration.substring(colon + 1).trim();
        if (regex.matches("[\\w-]+(\\|[\\w-]+)*")) {
            return regex.split("\\|", 2)[0];
        }
        return UUID.randomUUID().toString();
    }

    private static String variable(String declaration) {
        int colon = declaration.indexOf(':');
        return (colon < 0 ? declaration : declaration.substring(0, colon)).replace("*", "").trim();
    }

    private static List<Value> integers(Class<?> type) {
        String min;
        String max;
        if (type == long.class || type == Long.class) {
            min = String.valueOf(Long.MIN_VALUE);
            max = String.valueOf(Long.MAX_VALUE);
        } else if (type == short.class || type == Short.class) {
            min = String.valueOf(Short.MIN_VALUE);
            max = String.valueOf(Short.MAX_VALUE);
        } else if (type == byte.class || type == Byte.class) {
            min = String.valueOf(Byte.MIN_VALUE);
            max = String.valueOf(Byte.MAX_VALUE);
        } else {
            min = String.valueOf(Integer.MIN_VALUE);
            max = String.valueOf(Integer.MAX_VALUE);
        }
        return List.of(literal(min), literal(max));
    }

    /** Strings: empty and long, and the numbers and dates of contract answer 14.1 as text. */
    private static List<Value> texts(String longNumber, String longNumberLabel) {
        List<Value> values = new ArrayList<>();
        values.add(new Value("", "\"\"", false));
        values.add(new Value("x".repeat(MANY), MANY + " characters", false));
        values.add(new Value(longNumber, "\"" + longNumberLabel + "\"", false));
        values.add(new Value("-0.00", "\"-0.00\"", false));
        for (String date : List.of("2026-02-30", "0001-01-01", "9999-12-31")) {
            values.add(new Value(date, "\"" + date + "\"", false));
        }
        values.add(new Value("1E+20000000", "\"1E+20000000\"", true));
        values.add(new Value("1E-20000000", "\"1E-20000000\"", true));
        return values;
    }

    private static List<Value> dates(String... texts) {
        List<Value> values = new ArrayList<>();
        for (String text : texts) {
            values.add(new Value(text, "\"" + text + "\"", false));
        }
        return values;
    }

    private static Value literal(String text) {
        return literal(text, text);
    }

    private static Value literal(String text, String label) {
        return new Value(new Json.Literal(text), label, false);
    }

    private static Value costly(Object json, String label) {
        return new Value(json, label, true);
    }
}
