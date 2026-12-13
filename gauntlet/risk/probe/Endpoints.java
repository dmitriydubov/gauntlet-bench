package gauntlet.risk.probe;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.springframework.beans.factory.BeanFactoryUtils;
import org.springframework.context.ApplicationContext;
import org.springframework.core.MethodParameter;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.condition.MediaTypeExpression;
import org.springframework.web.servlet.mvc.condition.NameValueExpression;
import org.springframework.web.servlet.mvc.condition.RequestCondition;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;

/** The endpoints of the application's own controllers (RequestMappingHandlerMapping) and the scope of the probe. */
final class Endpoints {
    private static final List<MediaType> DEFAULT_MEDIA_TYPES = List.of(
            MediaType.APPLICATION_JSON, MediaType.TEXT_PLAIN, MediaType.TEXT_HTML,
            MediaType.APPLICATION_XML, MediaType.APPLICATION_OCTET_STREAM);

    /**
     * One HTTP method and one path pattern of a mapping of a controller method: a handler of the same route with other
     * params, headers, consumes or produces is an endpoint of its own.
     */
    record Endpoint(String method, String pattern, HandlerMethod handler, RequestMappingInfo info) {
        /** The route, as the owner's exclusions and baseline name it: the method and the path pattern. */
        String route() {
            return method + " " + pattern;
        }

        /** The route and the conditions of its mapping in the output: GET /report [params v=2]. */
        String label() {
            String conditions = conditions(this);
            return conditions.isEmpty() ? route() : route() + " [" + conditions + "]";
        }
    }

    private Endpoints() {
    }

    /** The RequestMappingHandlerMapping beans of the context in Spring MVC dispatch order. */
    static List<RequestMappingHandlerMapping> requestMappings(ApplicationContext context) {
        List<RequestMappingHandlerMapping> mappings = new ArrayList<>(
                BeanFactoryUtils.beansOfTypeIncludingAncestors(context, RequestMappingHandlerMapping.class, true, false)
                        .values());
        AnnotationAwareOrderComparator.sort(mappings);
        return mappings;
    }

    /** Every HandlerMapping of the context in DispatcherServlet dispatch order (including RouterFunctionMapping). */
    static List<HandlerMapping> handlerMappings(ApplicationContext context) {
        List<HandlerMapping> mappings = new ArrayList<>(
                BeanFactoryUtils.beansOfTypeIncludingAncestors(context, HandlerMapping.class, true, false).values());
        AnnotationAwareOrderComparator.sort(mappings);
        return mappings;
    }

    /** Every concrete MediaType mentioned in produces expressions of the context (including negated ones). */
    static List<MediaType> contextMediaTypes(ApplicationContext context) {
        Set<MediaType> found = new LinkedHashSet<>();
        for (RequestMappingHandlerMapping mapping : requestMappings(context)) {
            for (RequestMappingInfo info : mapping.getHandlerMethods().keySet()) {
                for (MediaTypeExpression expression : info.getProducesCondition().getExpressions()) {
                    MediaType type = expression.getMediaType();
                    if (!type.isWildcardType() && !type.isWildcardSubtype()) {
                        found.add(type);
                    }
                }
            }
        }
        return new ArrayList<>(found);
    }

    /** Every endpoint of the application's controllers, ordered by its label. */
    static List<Endpoint> all(ApplicationContext context) {
        Map<String, Endpoint> found = new TreeMap<>();
        for (RequestMappingHandlerMapping mapping : requestMappings(context)) {
            for (Map.Entry<RequestMappingInfo, HandlerMethod> entry : mapping.getHandlerMethods().entrySet()) {
                HandlerMethod handler = entry.getValue();
                if (framework(handler.getBeanType())) {
                    continue;
                }
                for (String pattern : entry.getKey().getPatternValues()) {
                    for (String method : methods(entry.getKey())) {
                        Endpoint endpoint = new Endpoint(method, pattern, handler, entry.getKey());
                        found.putIfAbsent(endpoint.label() + " " + handler, endpoint);
                    }
                }
            }
        }
        return new ArrayList<>(found.values());
    }

    /**
     * The request parameters or headers a params or headers condition of a mapping asks for: a name with its value
     * (v=2), or with null when it asks only for the name (v). A negated expression (!v, v!=2) asks for nothing.
     */
    static Map<String, String> asked(Collection<? extends NameValueExpression<String>> expressions) {
        Map<String, String> asked = new LinkedHashMap<>();
        for (NameValueExpression<String> expression : expressions) {
            if (!expression.isNegated()) {
                asked.put(expression.getName(), expression.getValue());
            }
        }
        return asked;
    }

    /**
     * Ordered concrete Accept candidates for an endpoint: its own concrete producible types, concrete expansions of
     * its wildcard producible types, concrete types declared across the context (covering negated and vendor types),
     * and standard defaults.
     */
    static List<MediaType> acceptable(Endpoint endpoint, List<MediaType> contextTypes) {
        Set<MediaType> candidates = new LinkedHashSet<>();
        List<MediaType> wildcards = new ArrayList<>();
        for (MediaType mediaType : endpoint.info().getProducesCondition().getProducibleMediaTypes()) {
            if (mediaType.isWildcardType() || mediaType.isWildcardSubtype()) {
                wildcards.add(mediaType);
            } else {
                candidates.add(mediaType);
            }
        }
        for (MediaType wildcard : wildcards) {
            for (MediaType known : DEFAULT_MEDIA_TYPES) {
                if (wildcard.includes(known)) {
                    candidates.add(known);
                }
            }
            for (MediaType known : contextTypes) {
                if (wildcard.includes(known)) {
                    candidates.add(known);
                }
            }
        }
        candidates.addAll(contextTypes);
        candidates.addAll(DEFAULT_MEDIA_TYPES);
        return new ArrayList<>(candidates);
    }

    /**
     * Why the request cannot reach the endpoint's handler: the first of its params, headers, consumes and produces
     * conditions the request does not meet (Spring's own matching of the mapping), or null when it meets them all.
     */
    static String unmet(Endpoint endpoint, MockHttpServletRequest request) {
        Map<String, RequestCondition<?>> conditions = new LinkedHashMap<>();
        conditions.put("params", endpoint.info().getParamsCondition());
        conditions.put("headers", endpoint.info().getHeadersCondition());
        conditions.put("consumes", endpoint.info().getConsumesCondition());
        conditions.put("produces", endpoint.info().getProducesCondition());
        for (Map.Entry<String, RequestCondition<?>> condition : conditions.entrySet()) {
            if (condition.getValue().getMatchingCondition(request) == null) {
                return condition.getKey() + " " + expressions(condition.getKey(), endpoint)
                        + ("consumes".equals(condition.getKey()) ? " - the probe sends JSON" : "");
            }
        }
        return null;
    }

    /**
     * Why the built request does not select this endpoint's handler in Spring MVC: first its own mapping conditions,
     * then which handler DispatcherServlet's ordered HandlerMappings actually pick for the request (so a boundary
     * value or negated condition intercepted by another controller or RouterFunction is caught before MockMvc runs).
     */
    static String mismatch(Endpoint endpoint, List<HandlerMapping> mappings, MockHttpServletRequest request) {
        String unmet = unmet(endpoint, request);
        if (unmet != null) {
            return unmet;
        }
        if (!ServletRequestPathUtils.hasCachedPath(request)) {
            ServletRequestPathUtils.parseAndCache(request);
        }
        for (HandlerMapping mapping : mappings) {
            HandlerExecutionChain chain;
            try {
                chain = mapping.getHandler(request);
            } catch (Exception noMatch) {
                return "no matching handler (" + noMatch.getClass().getSimpleName() + ")";
            }
            if (chain == null) {
                continue;
            }
            Object handler = chain.getHandler();
            if (handler instanceof HandlerMethod selected) {
                if (sameHandler(selected, endpoint.handler())) {
                    return null;
                }
                return "routes to " + selected.getBeanType().getSimpleName() + "#" + selected.getMethod().getName();
            }
            String name = handler.getClass().getSimpleName();
            return "routes to " + (name.isEmpty() ? handler.getClass().getName() : name);
        }
        return "no matching handler";
    }

    private static boolean sameHandler(HandlerMethod selected, HandlerMethod expected) {
        return selected.getBeanType().equals(expected.getBeanType())
                && selected.getMethod().equals(expected.getMethod());
    }

    /** The params, headers, consumes and produces conditions of the endpoint's mapping as the output names them. */
    private static String conditions(Endpoint endpoint) {
        List<String> parts = new ArrayList<>();
        for (String name : List.of("params", "headers", "consumes", "produces")) {
            String expressions = expressions(name, endpoint);
            if (!expressions.isEmpty()) {
                parts.add(name + " " + expressions);
            }
        }
        return String.join("; ", parts);
    }

    private static String expressions(String condition, Endpoint endpoint) {
        Collection<?> expressions = switch (condition) {
            case "params" -> endpoint.info().getParamsCondition().getExpressions();
            case "headers" -> endpoint.info().getHeadersCondition().getExpressions();
            case "consumes" -> endpoint.info().getConsumesCondition().getExpressions();
            default -> endpoint.info().getProducesCondition().getExpressions();
        };
        return expressions.stream().map(String::valueOf).sorted().collect(Collectors.joining(", "));
    }

    /**
     * Whether the scope of the risk map takes the endpoint: "all", the endpoint's controller method, or the type of
     * its request body (gauntlet/tools/risk_map.py writes "method <class>#<name>" and "type <class>").
     */
    static boolean inScope(Endpoint endpoint, Set<String> scope) {
        if (scope.contains("all")) {
            return true;
        }
        Method method = endpoint.handler().getMethod();
        for (Class<?> owner : List.of(endpoint.handler().getBeanType(), method.getDeclaringClass())) {
            if (scope.contains("method " + owner.getName() + "#" + method.getName())) {
                return true;
            }
        }
        for (MethodParameter parameter : endpoint.handler().getMethodParameters()) {
            if (parameter.hasParameterAnnotation(RequestBody.class)) {
                for (Class<?> type : Shapes.classesOf(parameter.getGenericParameterType())) {
                    if (scope.contains("type " + type.getName())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** The owner's exclusion of the endpoint's route (risk.probe.exclude.*), or null. */
    static String excluded(Endpoint endpoint, Collection<?> exclusions) {
        for (Object item : exclusions) {
            if (item instanceof Map<?, ?> exclusion && endpoint.method().equalsIgnoreCase(String.valueOf(exclusion.get("method")))
                    && endpoint.pattern().equals(String.valueOf(exclusion.get("path")))) {
                return String.valueOf(exclusion.get("reason"));
            }
        }
        return null;
    }

    private static List<String> methods(RequestMappingInfo info) {
        Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
        if (methods.isEmpty()) {
            return List.of("GET");
        }
        return methods.stream().map(Enum::name).sorted().toList();
    }

    private static boolean framework(Class<?> type) {
        String name = type.getName();
        return name.startsWith("org.springframework.") || name.startsWith("org.springdoc.");
    }
}
