package gauntlet.risk.probe;

import gauntlet.risk.probe.Endpoints.Endpoint;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.springframework.context.ApplicationContext;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.method.ControllerAdviceBean;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.method.annotation.ExceptionHandlerMethodResolver;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.handler.HandlerExceptionResolverComposite;
import org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver;

/**
 * The error handler probe (gauntlet/risks.md, risk-infra-errors). A transient data access error - a lock timeout, a
 * deadlock, an optimistic conflict: ConcurrencyFailureException and its kinds - goes through the application's own
 * HandlerExceptionResolvers with a real HandlerMethod, as DispatcherServlet sends it: one endpoint of each controller in
 * scope, since a controller's own handlers and the advice that applies to it (assignableTypes, basePackages,
 * annotations) are the controller's. A narrow {@code @ExceptionHandler} (up to DataAccessException inclusive) passes
 * when it answers 409 or 503. A wider handler passes when it answers 409 or 503 to transient data access errors and
 * another status (neither 409 nor 503) to a control RuntimeException of the probe engine; answering 409 or 503 to the
 * control exception too hides the code's errors.
 */
final class HandlerProbe {
    private static final String DATA_ACCESS = "org.springframework.dao.DataAccessException";
    private static final List<String> TRANSIENT = List.of("org.springframework.dao.ConcurrencyFailureException",
            "org.springframework.dao.PessimisticLockingFailureException",
            "org.springframework.dao.OptimisticLockingFailureException");

    /** An ordinary RuntimeException no project handler names, used to check whether a wide handler hides code errors. */
    private static final class ControlError extends RuntimeException {
        private static final long serialVersionUID = 1L;

        ControlError() {
            super("gauntlet risk probe control error");
        }
    }

    /** The @ExceptionHandler method that takes an exception, and the type it took it as. */
    private record Handler(Class<?> owner, Method method, Class<?> type) {
        String label() {
            return owner.getSimpleName() + "#" + method.getName() + "(" + (type == null ? "?" : type.getSimpleName()) + ")";
        }
    }

    private HandlerProbe() {
    }

    static void probe(ApplicationContext context, List<Endpoint> endpoints, Report report)
            throws ReflectiveOperationException {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (context.getBeanNamesForType(DataSource.class).length == 0) {
            report.handlerSkipped("the context has no DataSource");
            return;
        }
        Class<?> dataAccess = Class.forName(DATA_ACCESS, false, loader);
        List<HandlerExceptionResolver> resolvers = new ArrayList<>(
                context.getBeansOfType(HandlerExceptionResolver.class).values());
        AnnotationAwareOrderComparator.sort(resolvers);
        for (Endpoint endpoint : oneOfEachController(endpoints)) {
            // a HandlerMethod of the mapping holds the bean's name: the resolver calls the controller's own
            // @ExceptionHandler on the bean, as DispatcherServlet does after the lookup
            HandlerMethod handler = endpoint.handler().createWithResolvedBean();
            int ordinaryStatus = answer(resolvers, endpoint, handler, new ControlError());
            for (String name : TRANSIENT) {
                Exception error = (Exception) Class.forName(name, true, loader).getConstructor(String.class)
                        .newInstance("gauntlet risk probe");
                String verdict = verdict(answer(resolvers, endpoint, handler, error), find(resolvers, handler, error),
                        dataAccess, ordinaryStatus);
                report.handler(handler.getBeanType().getName(), error.getClass().getSimpleName(), verdict);
            }
        }
    }

    /** The first endpoint of each controller, by the controller's class name (getBeanType: the class, not a proxy). */
    private static Collection<Endpoint> oneOfEachController(List<Endpoint> endpoints) {
        Map<String, Endpoint> first = new TreeMap<>();
        for (Endpoint endpoint : endpoints) {
            first.putIfAbsent(endpoint.handler().getBeanType().getName(), endpoint);
        }
        return first.values();
    }

    /** The status the application answers with: 500 when no resolver takes the exception. */
    private static int answer(List<HandlerExceptionResolver> resolvers, Endpoint endpoint, HandlerMethod handler,
            Exception error) {
        MockHttpServletRequest request = new MockHttpServletRequest(endpoint.method(), Shapes.expand(endpoint.pattern(), Map.of()));
        request.addHeader("Accept", "application/json");
        MockHttpServletResponse response = new MockHttpServletResponse();
        for (HandlerExceptionResolver resolver : resolvers) {
            ModelAndView view;
            try {
                view = resolver.resolveException(request, response, handler, error);
            } catch (RuntimeException failed) {
                return 500;
            }
            if (view != null) {
                return response.getStatus();
            }
        }
        return 500;
    }

    /** null when the answer passes, otherwise why it does not. */
    private static String verdict(int status, Handler handler, Class<?> dataAccess, int ordinaryStatus) {
        if (handler == null) {
            return status == 409 || status == 503 ? null : status + ": no @ExceptionHandler takes it";
        }
        if (status != 409 && status != 503) {
            return status + " from " + handler.label() + ", not 409 or 503";
        }
        if (handler.type() == null || !dataAccess.isAssignableFrom(handler.type())) {
            if (ordinaryStatus == 409 || ordinaryStatus == 503) {
                return status + " from " + handler.label() + " - a handler wider than DataAccessException answers "
                        + ordinaryStatus + " to an ordinary error too: it hides the code's errors";
            }
        }
        return null;
    }

    /** The handler ExceptionHandlerExceptionResolver takes: the controller's own first, then the advice in order. */
    private static Handler find(List<HandlerExceptionResolver> resolvers, HandlerMethod handlerMethod, Exception error) {
        Class<?> controller = handlerMethod.getBeanType();
        Method own = new ExceptionHandlerMethodResolver(controller).resolveMethodByThrowable(error);
        if (own != null) {
            return new Handler(controller, own, taken(own, error));
        }
        for (ExceptionHandlerExceptionResolver resolver : exceptionHandlerResolvers(resolvers)) {
            for (Map.Entry<ControllerAdviceBean, ExceptionHandlerMethodResolver> advice
                    : resolver.getExceptionHandlerAdviceCache().entrySet()) {
                if (advice.getKey().isApplicableToBeanType(controller)) {
                    Method method = advice.getValue().resolveMethodByThrowable(error);
                    if (method != null) {
                        return new Handler(advice.getKey().getBeanType(), method, taken(method, error));
                    }
                }
            }
        }
        return null;
    }

    private static List<ExceptionHandlerExceptionResolver> exceptionHandlerResolvers(List<HandlerExceptionResolver> resolvers) {
        List<ExceptionHandlerExceptionResolver> found = new ArrayList<>();
        for (HandlerExceptionResolver resolver : resolvers) {
            if (resolver instanceof HandlerExceptionResolverComposite composite) {
                found.addAll(exceptionHandlerResolvers(composite.getExceptionResolvers()));
            } else if (resolver instanceof ExceptionHandlerExceptionResolver exceptionHandler) {
                found.add(exceptionHandler);
            }
        }
        return found;
    }

    /** The closest of the types the handler declares that the exception is an instance of. */
    private static Class<?> taken(Method method, Throwable error) {
        List<Class<?>> declared = new ArrayList<>();
        ExceptionHandler annotation = AnnotatedElementUtils.findMergedAnnotation(method, ExceptionHandler.class);
        if (annotation != null) {
            declared.addAll(Arrays.asList(annotation.value()));
        }
        if (declared.isEmpty()) {
            for (Class<?> parameter : method.getParameterTypes()) {
                if (Throwable.class.isAssignableFrom(parameter)) {
                    declared.add(parameter);
                }
            }
        }
        Class<?> closest = null;
        int best = Integer.MAX_VALUE;
        for (Class<?> type : declared) {
            int depth = 0;
            for (Class<?> c = error.getClass(); c != null && c != type; c = c.getSuperclass()) {
                depth++;
            }
            if (type.isInstance(error) && depth < best) {
                closest = type;
                best = depth;
            }
        }
        return closest;
    }
}
