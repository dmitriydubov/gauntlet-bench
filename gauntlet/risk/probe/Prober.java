package gauntlet.risk.probe;

import gauntlet.risk.probe.Endpoints.Endpoint;
import gauntlet.risk.probe.Shapes.Part;
import gauntlet.risk.probe.Shapes.Shape;
import gauntlet.risk.probe.Shapes.Value;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.HandlerMapping;

/**
 * The boundary input probe of one endpoint (gauntlet/risks.md, "Пробы"). First the correct request - the project's
 * RiskProbeFixtures, or neutral values and a random UUID for each path variable, and what the params, headers,
 * consumes and produces conditions of the endpoint's mapping ask for; then one part at a time gets a boundary value,
 * the cheap values of every part before the costly ones. A request that cannot reach this endpoint's handler (fails a
 * mapping condition or routes to another handler) is not sent: for the correct request the output names the endpoint
 * and the reason, and a boundary variant intercepted by another handler is skipped. Each request takes a correct body
 * of its own from RiskProbeFixtures, so a body with an idempotency key reaches the write with a new key instead of
 * replaying the key of the first request. A 5xx is a risk-storage finding; an answer slower than the budget, the
 * correct request's too, is a risk-input-cost finding and ends the endpoint's probe. Each request runs in a daemon
 * thread of its own with the test's security context (RequestThreads), and the probe waits for its answer no longer
 * than the budget and 1 s: a request without an answer by then is a finding too, and it is left running while the
 * probe goes on. The test's transaction is not theirs: a request sees only committed data.
 */
final class Prober {
    private static final Set<String> READS = Set.of("GET", "HEAD", "OPTIONS");
    /** How long past the budget the probe waits for an answer before it goes on without one. */
    private static final long GRACE_MS = 1000;
    private static final String FURTHER = "; the endpoint is not probed further";

    /** An answer: its status (500 for an exception no resolver took) and how long it took; status 0 is none. */
    record Outcome(int status, long millis, String error) {
        /** No answer within the wait of the given milliseconds. */
        static Outcome none(long waited) {
            return new Outcome(0, waited, null);
        }

        boolean answered() {
            return status != 0;
        }

        boolean serverError() {
            return status >= 500;
        }

        String describe() {
            return status + (error == null ? "" : " " + error);
        }

        /** How the answer broke the budget: it came late, or none came within the wait. */
        String late(long budget) {
            return answered() ? millis + " ms over the budget of " + budget + " ms"
                    : "no answer within " + millis + " ms (the budget and 1 s), the request is left running";
        }
    }

    /** One request: the path, its parameters and its body document. */
    private record Request(String uri, Map<String, String> parameters, Object body, String label) {
    }

    private final MockMvc mvc;
    private final WebApplicationContext context;
    private final List<HandlerMapping> mappings;
    private final List<MediaType> contextMediaTypes;
    private final Fixtures fixtures;
    private final RequestThreads threads;
    private final long budget;
    private final long wait;
    private final int digits;
    private final Report report;

    Prober(MockMvc mvc, WebApplicationContext context, Fixtures fixtures, Limits limits, Report report)
            throws NoSuchMethodException {
        this.mvc = mvc;
        this.context = context;
        this.mappings = Endpoints.handlerMappings(context);
        this.contextMediaTypes = Endpoints.contextMediaTypes(context);
        this.fixtures = fixtures;
        this.threads = RequestThreads.of(Thread.currentThread().getContextClassLoader());
        this.budget = limits.budgetMs();
        this.wait = budget + GRACE_MS;
        this.digits = limits.digits();
        this.report = report;
    }

    /** The budget of one request and the integer digits of the long number (the "probe" part of the risk map). */
    record Limits(long budgetMs, int digits) {
    }

    void probe(Endpoint endpoint) throws Exception {
        Shape shape = Shapes.of(endpoint);
        Map<String, String> variables = fixtures.pathVariables(endpoint);
        Optional<Object> given = shape.body() == null ? Optional.empty() : fixtures.body(endpoint);
        Object body = shape.body() == null ? null : given.orElseGet(() -> Shapes.neutral(shape.body()));
        Map<String, String> parameters = new LinkedHashMap<>();
        for (Part part : shape.parameters()) {
            if (shape.required().contains(part.path().get(0))) {
                parameters.put(part.path().get(0), Shapes.parameterText(Shapes.neutral(part.type())));
            }
        }
        // the params condition of the mapping: v=2 fixes the value, v asks for any - the neutral one when there is one
        Endpoints.asked(endpoint.info().getParamsCondition().getExpressions()).forEach((name, value) -> {
            if (value == null) {
                parameters.putIfAbsent(name, "probe");
            } else {
                parameters.put(name, value);
            }
        });
        Request correct = new Request(Shapes.expand(endpoint.pattern(), variables), parameters, body, "the correct request");
        MediaType accept = chooseAccept(endpoint, correct);
        String unmet = Endpoints.mismatch(endpoint, mappings, buildRequest(endpoint, correct, accept));
        if (unmet != null) {
            report.unmet(endpoint.label(), unmet);
            return;
        }
        Outcome first = send(endpoint, correct, accept);
        boolean late = !first.answered() || first.millis() > budget;
        if (first.serverError()) {
            report.finding("risk-storage", endpoint, correct.label(), first.describe() + (late ? "" : FURTHER));
        }
        if (late) {
            report.finding("risk-input-cost", endpoint, correct.label(), first.late(budget) + FURTHER);
        }
        if (late || first.serverError()) {
            return;
        }
        if (first.status() >= 400) {
            report.unreached(endpoint.label(), first.status());
        }
        if (!boundaries(endpoint, shape, correct, given.isPresent(), accept)) {
            return;
        }
        if (fixtures.present() && !READS.contains(endpoint.method()) && (given.isPresent() || !variables.isEmpty())) {
            duplicate(endpoint, renewed(endpoint, correct, given.isPresent()), accept);
        }
    }

    /** false when the budget ran out and the endpoint's probe ended. */
    private boolean boundaries(Endpoint endpoint, Shape shape, Request correct, boolean given, MediaType accept)
            throws Exception {
        // a parameter the mapping fixes (params v=2) keeps its value: another one leads to another handler or to none
        Map<String, String> asked = Endpoints.asked(endpoint.info().getParamsCondition().getExpressions());
        List<Part> parts = new ArrayList<>();
        for (Part part : shape.parameters()) {
            if (asked.get(part.path().get(0)) == null) {
                parts.add(part);
            }
        }
        if (shape.body() != null) {
            parts.addAll(given && Shapes.untyped(shape.body()) ? Shapes.documentParts(correct.body(), List.of())
                    : Shapes.bodyParts(shape.body(), given ? correct.body() : null));
        }
        for (boolean costly : new boolean[] {false, true}) {
            for (Part part : parts) {
                for (Value value : Shapes.values(part, digits)) {
                    if (value.costly() != costly) {
                        continue;
                    }
                    Request request = variant(renewed(endpoint, correct, given), part, value);
                    if (request == null
                            || Endpoints.mismatch(endpoint, mappings, buildRequest(endpoint, request, accept)) != null) {
                        continue;
                    }
                    Outcome outcome = send(endpoint, request, accept);
                    if (outcome.serverError()) {
                        report.finding("risk-storage", endpoint, request.label(), outcome.describe());
                    }
                    if (!outcome.answered() || outcome.millis() > budget) {
                        report.finding("risk-input-cost", endpoint, request.label(), outcome.late(budget) + FURTHER);
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /**
     * Picks a concrete Accept media type that routes the correct request to this endpoint (handling positive, wildcard,
     * negated and shadowed produces conditions), unless Accept is already fixed by an explicit headers condition.
     */
    private MediaType chooseAccept(Endpoint endpoint, Request correct) {
        Map<String, String> headers = Endpoints.asked(endpoint.info().getHeadersCondition().getExpressions());
        boolean acceptRequired = false;
        for (Map.Entry<String, String> header : headers.entrySet()) {
            if ("Accept".equalsIgnoreCase(header.getKey())) {
                if (header.getValue() != null) {
                    return null;
                }
                acceptRequired = true;
            }
        }
        if (!acceptRequired && endpoint.info().getProducesCondition().isEmpty()
                && Endpoints.mismatch(endpoint, mappings, buildRequest(endpoint, correct, null)) == null) {
            return null;
        }
        for (MediaType candidate : Endpoints.acceptable(endpoint, contextMediaTypes)) {
            if (Endpoints.mismatch(endpoint, mappings, buildRequest(endpoint, correct, candidate)) == null) {
                return candidate;
            }
        }
        return null;
    }

    private MockHttpServletRequest buildRequest(Endpoint endpoint, Request request, MediaType accept) {
        var servletContext = context.getServletContext();
        return builder(endpoint, request, accept)
                .buildRequest(servletContext != null ? servletContext : new MockServletContext());
    }

    /**
     * The correct request with a body of its own: RiskProbeFixtures gives a new correct body for every request (a new
     * idempotency key, say), its first body when it gives none; without the project's body the neutral body stays.
     */
    private Request renewed(Endpoint endpoint, Request correct, boolean given) throws ReflectiveOperationException {
        if (!given) {
            return correct;
        }
        Object body = fixtures.body(endpoint).orElseGet(() -> Json.copy(correct.body()));
        return new Request(correct.uri(), correct.parameters(), body, correct.label());
    }

    /** The correct request with one part replaced, or null when the correct request has no such part. */
    private static Request variant(Request correct, Part part, Value value) {
        String label = part.label() + "=" + value.label();
        if (part.parameter()) {
            String text = Shapes.parameterText(value.json());
            if (text == null) {
                return null;
            }
            Map<String, String> parameters = new LinkedHashMap<>(correct.parameters());
            parameters.put(part.path().get(0), text);
            return new Request(correct.uri(), parameters, correct.body(), label);
        }
        if (part.path().isEmpty()) {
            return new Request(correct.uri(), correct.parameters(), value.json(), label);
        }
        Object body = Json.copy(correct.body());
        Object at = body;
        for (String key : part.path().subList(0, part.path().size() - 1)) {
            at = at instanceof Map<?, ?> map ? map.get(key) : null;
        }
        String last = part.path().get(part.path().size() - 1);
        if (!(at instanceof Map<?, ?> parent) || !parent.containsKey(last)) {
            return null;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> object = (Map<String, Object>) parent;
        object.put(last, value.json());
        return new Request(correct.uri(), correct.parameters(), body, label);
    }

    /**
     * The same correct request, with a body of its own, twice at once (risk-replay): both answer within the budget and
     * 1 s, neither 5xx.
     */
    private void duplicate(Endpoint endpoint, Request correct, MediaType accept) throws Exception {
        CountDownLatch together = new CountDownLatch(1);
        List<FutureTask<Outcome>> both = List.of(start(endpoint, correct, accept, together),
                start(endpoint, correct, accept, together));
        together.countDown();
        long deadline = deadline();
        for (FutureTask<Outcome> answer : both) {
            Outcome outcome = RequestThreads.await(answer, deadline).orElseGet(() -> Outcome.none(wait));
            if (!outcome.answered() || outcome.serverError()) {
                report.finding("risk-replay", endpoint, "the correct request twice at once",
                        outcome.answered() ? outcome.describe() : outcome.late(budget));
                return;
            }
        }
    }

    /** One request: its answer, or none when it took longer than the budget and 1 s. */
    private Outcome send(Endpoint endpoint, Request request, MediaType accept) throws Exception {
        FutureTask<Outcome> answer = start(endpoint, request, accept, new CountDownLatch(0));
        return RequestThreads.await(answer, deadline()).orElseGet(() -> Outcome.none(wait));
    }

    private long deadline() {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(wait);
    }

    /** Starts one request in a thread of its own: it waits for the latch, then goes through MockMvc. */
    private FutureTask<Outcome> start(Endpoint endpoint, Request request, MediaType accept, CountDownLatch together)
            throws ReflectiveOperationException {
        var builder = builder(endpoint, request, accept);
        report.request(endpoint.label());
        return threads.start(() -> {
            together.await();
            return perform(builder);
        });
    }

    /**
     * The request as MockMvc sends it: its parameters and JSON body, the headers the headers condition of the
     * endpoint's mapping asks for, and the Accept header of its produces condition. A body, or a consumes condition,
     * gives it the content type application/json.
     */
    private static MockHttpServletRequestBuilder builder(Endpoint endpoint, Request request, MediaType accept) {
        var builder = MockMvcRequestBuilders.request(HttpMethod.valueOf(endpoint.method()), URI.create(request.uri()));
        request.parameters().forEach(builder::param);
        Endpoints.asked(endpoint.info().getHeadersCondition().getExpressions()).forEach((name, value) -> {
            if ("Accept".equalsIgnoreCase(name) && value == null) {
                if (accept == null) {
                    builder.accept(MediaType.ALL);
                }
            } else {
                builder.header(name, value == null ? "probe" : value);
            }
        });
        if (accept != null) {
            builder.accept(accept);
        }
        if (request.body() != null || !endpoint.info().getConsumesCondition().isEmpty()) {
            builder.contentType(MediaType.APPLICATION_JSON);
        }
        if (request.body() != null) {
            builder.content(Json.write(request.body()));
        }
        return builder;
    }

    private Outcome perform(RequestBuilder builder) {
        long start = System.nanoTime();
        try {
            MvcResult result = mvc.perform(builder).andReturn();
            if (result.getRequest().isAsyncStarted()) {
                result = mvc.perform(MockMvcRequestBuilders.asyncDispatch(result)).andReturn();
            }
            return new Outcome(result.getResponse().getStatus(), millis(start), null);
        } catch (Exception unhandled) {
            // no resolver took it: the servlet container answers 500
            return new Outcome(500, millis(start), rootCause(unhandled));
        }
    }

    private static long millis(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    private static String rootCause(Throwable error) {
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName();
    }
}
