package gauntlet.risk.probe;

import gauntlet.risk.probe.Prober.Outcome;
import java.lang.reflect.Method;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The threads of the probe's requests (gauntlet/risks.md, "Пробы"). Each request runs in a daemon thread of its own,
 * so the probe waits for an answer only until its deadline and goes on: a request without an answer by then keeps
 * running until it ends or the gate's JVM does. The thread takes the Spring Security context of the thread that
 * starts it, so the user of {@code @WithMockUser} on the test reaches {@code @PreAuthorize} as in the test's own
 * thread; without Spring Security on the test classpath there is no context to take.
 */
final class RequestThreads {
    private static final String HOLDER = "org.springframework.security.core.context.SecurityContextHolder";

    private final Method getContext;
    private final Method setContext;

    private RequestThreads(Method getContext, Method setContext) {
        this.getContext = getContext;
        this.setContext = setContext;
    }

    static RequestThreads of(ClassLoader loader) throws NoSuchMethodException {
        Class<?> holder;
        try {
            holder = Class.forName(HOLDER, true, loader);
        } catch (ClassNotFoundException absent) {
            return new RequestThreads(null, null);
        }
        Method get = holder.getMethod("getContext");
        return new RequestThreads(get, holder.getMethod("setContext", get.getReturnType()));
    }

    /** Starts the request in a daemon thread with the security context of the calling thread. */
    FutureTask<Outcome> start(Callable<Outcome> request) throws ReflectiveOperationException {
        Object context = getContext == null ? null : getContext.invoke(null);
        FutureTask<Outcome> answer = new FutureTask<>(() -> {
            if (context != null) {
                setContext.invoke(null, context);
            }
            return request.call();
        });
        Thread thread = new Thread(answer, "gauntlet-risk-probe-request");
        thread.setDaemon(true);
        thread.start();
        return answer;
    }

    /** The answer by the deadline of System.nanoTime(), or none: then the request is left running in its thread. */
    static Optional<Outcome> await(FutureTask<Outcome> answer, long deadline) throws InterruptedException {
        try {
            return Optional.of(answer.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
        } catch (TimeoutException late) {
            return Optional.empty();
        } catch (ExecutionException failed) {
            // a request turns the application's exceptions into a 500: what comes here is a failure of the probe
            throw new IllegalStateException("a request of the probe failed", failed.getCause());
        }
    }
}
