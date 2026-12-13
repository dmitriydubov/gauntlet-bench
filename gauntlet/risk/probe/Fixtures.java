package gauntlet.risk.probe;

import gauntlet.risk.probe.Endpoints.Endpoint;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.ApplicationContext;

/**
 * The project's RiskProbeFixtures (gauntlet/risks.md, "Пробы"): a class of its tests with either method or both,
 * <pre>
 *   Map&lt;String, ?&gt; pathVariables(String method, String pathPattern)   existing identifiers for the path variables
 *   Object body(String method, String pathPattern)                     a correct body: JSON text, a Map or a List
 * </pre>
 * null (or an empty Optional) means none for that endpoint. The probe asks for a body before every request it sends,
 * so a body with an idempotency key can carry a new key each time; the duplicate probe sends one body twice. The probe
 * takes the bean of that class from the test context, or creates one with its dependencies autowired.
 */
final class Fixtures {
    static final Fixtures NONE = new Fixtures(null, null, null);

    private final Object bean;
    private final Method pathVariables;
    private final Method body;

    private Fixtures(Object bean, Method pathVariables, Method body) {
        this.bean = bean;
        this.pathVariables = pathVariables;
        this.body = body;
    }

    static Fixtures of(ApplicationContext context, String className) throws ClassNotFoundException {
        if (className == null || className.isBlank()) {
            return NONE;
        }
        Class<?> type = Class.forName(className, true, Thread.currentThread().getContextClassLoader());
        Object bean = context.getBeanProvider(type).orderedStream().findFirst().map(Object.class::cast)
                .orElseGet(() -> context.getAutowireCapableBeanFactory().createBean(type));
        Method variables = method(type, "pathVariables");
        Method body = method(type, "body");
        if (variables == null && body == null) {
            throw new IllegalStateException(className + " has neither pathVariables(String method, String path) nor "
                    + "body(String method, String path) - gauntlet/risks.md, \"Пробы\"");
        }
        return new Fixtures(bean, variables, body);
    }

    boolean present() {
        return bean != null;
    }

    Map<String, String> pathVariables(Endpoint endpoint) throws ReflectiveOperationException {
        Map<String, String> values = new LinkedHashMap<>();
        if (unwrap(call(pathVariables, endpoint)) instanceof Map<?, ?> given) {
            given.forEach((name, value) -> values.put(String.valueOf(name), String.valueOf(value)));
        }
        return values;
    }

    Optional<Object> body(Endpoint endpoint) throws ReflectiveOperationException {
        Object given = unwrap(call(body, endpoint));
        if (given == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(given instanceof CharSequence text ? Json.parse(text.toString()) : Json.copy(given));
    }

    private Object call(Method method, Endpoint endpoint) throws ReflectiveOperationException {
        if (method == null) {
            return null;
        }
        try {
            return method.invoke(bean, endpoint.method(), endpoint.pattern());
        } catch (InvocationTargetException e) {
            throw new IllegalStateException("RiskProbeFixtures." + method.getName() + " failed for " + endpoint.label(),
                    e.getCause());
        }
    }

    private static Object unwrap(Object value) {
        return value instanceof Optional<?> optional ? optional.orElse(null) : value;
    }

    private static Method method(Class<?> type, String name) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method method = c.getDeclaredMethod(name, String.class, String.class);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException absent) {
                // a superclass may declare it
            }
        }
        return null;
    }
}
