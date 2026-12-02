package gauntlet.tools.gherkin;

import java.io.*;
import java.lang.reflect.*;
import java.math.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.*;
import java.util.stream.Stream;
import java.util.zip.*;
import javax.xml.parsers.*;
import org.w3c.dom.*;

import static gauntlet.tools.gherkin.GherkinModel.*;
import static gauntlet.tools.gherkin.GherkinIo.*;
import static gauntlet.tools.gherkin.GherkinParser.*;
import static gauntlet.tools.gherkin.GherkinValues.*;
import static gauntlet.tools.gherkin.GherkinGenerator.*;
import static gauntlet.tools.gherkin.GherkinJson.*;
import static gauntlet.tools.gherkin.GherkinSlowest.*;
import static gauntlet.tools.gherkin.GherkinShardRunner.*;
import static gauntlet.tools.gherkin.GherkinGlue.*;
import static gauntlet.tools.gherkin.GherkinVerdict.*;
import static gauntlet.tools.gherkin.GherkinCensus.*;
import static gauntlet.tools.gherkin.GherkinBytecode.*;
import static gauntlet.tools.gherkin.GherkinGlueImpact.*;

@SuppressWarnings("unused")
final class GherkinStreams {
    private GherkinStreams() {
    }

    // ---------------------------------------------------------------- run order (Cucumber's message stream)

    /**
     * What the mutant run did, judged by Cucumber's message stream rather than by the settings it was started with:
     * a JVM reads options the build never lists (_JAVA_OPTIONS in the task's environment, an argument file, a provider
     * that answers differently when asked again), so a check of the arguments cannot see every way to run the
     * scenarios in parallel or in another order. Every attempt the JUnit XML reports needs a test case in the stream;
     * a stream (one test JVM: a retry round runs in a JVM of its own) must hold no two test cases at the same time;
     * every mutant of a row must have started after the control before it (cN) finished and finished before the
     * control after it (zN) started, in the same stream. Returns the errors ("MUTANT ERROR" lines: the Stop hook hands
     * them back to the agent); a missing or unreadable stream is one.
     */
    static List<String> runOrder(List<MessageStream> streams, Map<String, String[]> mutants, Map<String, String[]> controls,
                                 Map<String, List<Outcome>> attempts) {
        return runOrder(streams, mutants, controls, attempts, new ShardPlan(List.of(), Map.of()));
    }

    static List<String> runOrder(List<MessageStream> streams, Map<String, String[]> mutants, Map<String, String[]> controls,
                                 Map<String, List<Outcome>> attempts, int expectedShards) {
        List<String> dummy = new ArrayList<>();
        if (expectedShards > 1) {
            for (int i = 1; i <= expectedShards; i++) {
                dummy.add("s" + i);
            }
        }
        return runOrder(streams, mutants, controls, attempts, new ShardPlan(dummy, Map.of()));
    }

    static List<String> runOrder(List<MessageStream> streams, Map<String, String[]> mutants, Map<String, String[]> controls,
                                 Map<String, List<Outcome>> attempts, ShardPlan shardPlan) {
        List<String> errors = new ArrayList<>();
        Map<String, Integer> records = new HashMap<>();
        Set<String> seenShards = new TreeSet<>();
        Map<String, List<String>> streamsByShard = new LinkedHashMap<>();
        Map<String, Set<String>> streamsByScenario = new HashMap<>();
        List<String> unassignedStreams = new ArrayList<>();
        for (MessageStream stream : streams) {
            Map<String, List<CaseRun>> byId = new LinkedHashMap<>();
            Set<String> streamShards = new TreeSet<>();
            for (CaseRun run : stream.runs) {
                String id = generatedId(run.uri());
                if (run.finished() < 0) {
                    errors.add("MUTANT ERROR    run order: " + (id != null ? id : "\"" + run.name() + "\"")
                            + " started and never finished (" + stream.name + ")");
                }
                if (id != null && (mutants.containsKey(id) || controls.containsKey(id))) {
                    byId.computeIfAbsent(id, k -> new ArrayList<>()).add(run);
                    records.merge(id, 1, Integer::sum);
                    streamsByScenario.computeIfAbsent(id, k -> new HashSet<>()).add(stream.name);
                    String assignedShard = shardPlan.shardById().get(id);
                    if (assignedShard != null) {
                        streamShards.add(assignedShard);
                        seenShards.add(assignedShard);
                    }
                }
            }
            if (streamShards.size() > 1) {
                errors.add("MUTANT ERROR    run order: Cucumber message stream " + stream.name
                        + " mixed scenarios from multiple shards (" + String.join(", ", streamShards)
                        + ") - each shard must run in its own isolated JVM stream");
            } else if (streamShards.size() == 1) {
                streamsByShard.computeIfAbsent(streamShards.iterator().next(), k -> new ArrayList<>()).add(stream.name);
            } else if (!shardPlan.shardById().isEmpty()) {
                unassignedStreams.add(stream.name);
            }
            overlaps(stream, errors);
            for (Map.Entry<String, String[]> c : controls.entrySet()) {
                String after = "z" + c.getKey().substring(1);        // generate writes the pair: cN before, zN after
                if (c.getKey().startsWith("c") && controls.containsKey(after)) {
                    bracket(stream, byId, c.getKey(), after, c.getValue(), mutants, errors);
                }
            }
        }
        if (shardPlan.shards().size() > 1 && !streams.isEmpty()) {
            if (streams.size() < shardPlan.shards().size()) {
                errors.add("MUTANT ERROR    run order: shards.txt declares " + shardPlan.shards().size()
                        + " shards (" + String.join(", ", shardPlan.shards()) + "), but only " + streams.size()
                        + " Cucumber message stream(s) were recorded");
            }
            if (!shardPlan.shardById().isEmpty()) {
                for (String shard : shardPlan.shards()) {
                    if (!seenShards.contains(shard)) {
                        errors.add("MUTANT ERROR    run order: expected a dedicated Cucumber message stream for shard "
                                + shard + " (from shards.txt), but none was recorded");
                    }
                }
            }
        }
        // Every attempt the JUnit XML reports (a retry round, a merged rerun) has its test case in a stream: an attempt
        // without one ran in an order nobody knows. Neither of them: "not executed" says it already.
        List<String> ids = new ArrayList<>(mutants.keySet());
        ids.addAll(controls.keySet());
        for (String id : ids) {
            int reported = attempts.getOrDefault(id, List.of()).size();
            int recorded = records.getOrDefault(id, 0);
            if (recorded != reported && !streams.isEmpty()) {
                errors.add("MUTANT ERROR    run order: " + id + " ran " + reported + " time(s) by the JUnit XML and "
                        + recorded + " by the message stream - " + (recorded < reported
                        ? "the order of an attempt is unknown" : "the stream is not of the run the XML reports"));
            }
        }
        if (shardPlan.shards().size() > 1 && !shardPlan.shardById().isEmpty()) {
            for (int si = shardPlan.shards().size() - 1; si >= 0; si--) {
                String shard = shardPlan.shards().get(si);
                int shardMaxAttempts = 1;
                int maxDistinctStreams = 1;
                for (Map.Entry<String, String> entry : shardPlan.shardById().entrySet()) {
                    if (shard.equals(entry.getValue())) {
                        String id = entry.getKey();
                        shardMaxAttempts = Math.max(shardMaxAttempts, attempts.getOrDefault(id, List.of()).size());
                        maxDistinctStreams = Math.max(maxDistinctStreams,
                                streamsByScenario.getOrDefault(id, Set.of()).size());
                    }
                }
                int allowed = Math.min(shardMaxAttempts, maxDistinctStreams);
                List<String> shardStreams = streamsByShard.getOrDefault(shard, List.of());
                if (shardStreams.size() > allowed) {
                    errors.add(0, "MUTANT ERROR    run order: worker JVM restarted or split shard " + shard + " across "
                            + shardStreams.size() + " Cucumber message streams (" + String.join(", ", shardStreams)
                            + ") - check OutOfMemoryError / gherkin.maxHeapSize in gauntlet.properties, forkEvery, or maxParallelForks");
                }
            }
            if (!unassignedStreams.isEmpty()) {
                errors.add(0, "MUTANT ERROR    run order: worker JVM restarted or wrote unexpected Cucumber message stream(s) ("
                        + String.join(", ", unassignedStreams)
                        + ") outside the planned shards - check OutOfMemoryError / gherkin.maxHeapSize in gauntlet.properties, forkEvery, or maxParallelForks");
            }
        } else {
            int expectedShards = Math.max(1, shardPlan.shards().size());
            int maxAttempts = Math.max(1, attempts.values().stream().mapToInt(List::size).max().orElse(1));
            if (streams.size() > expectedShards * maxAttempts) {
                List<String> streamNames = streams.stream().map(s -> s.name).toList();
                errors.add(0, "MUTANT ERROR    run order: worker JVM restarted or split scenarios across "
                        + streams.size() + " Cucumber message streams (" + String.join(", ", streamNames)
                        + ") - check OutOfMemoryError / gherkin.maxHeapSize in gauntlet.properties, forkEvery, or maxParallelForks");
            }
        }
        return errors;
    }

    static Map<String, List<StepFailure>> stepFailuresByScenario(List<MessageStream> streams) {
        Map<String, List<StepFailure>> map = new HashMap<>();
        for (MessageStream stream : streams) {
            for (CaseRun run : stream.runs) {
                String id = generatedId(run.uri());
                if (id != null) {
                    map.computeIfAbsent(id, k -> new ArrayList<>()).add(run.stepFailure());
                }
            }
        }
        return map;
    }

    /** Test cases of one stream that ran at the same time: sorted by start, each must start once every one before it
     *  has finished (at the same instant is not at the same time: a coarse clock gives that). */
    static void overlaps(MessageStream stream, List<String> errors) {
        List<CaseRun> runs = new ArrayList<>(stream.runs);
        runs.removeIf(run -> run.finished() < 0);
        runs.sort((a, b) -> Long.compare(a.started(), b.started()));
        int overlapping = 0;
        CaseRun latest = null;                                  // of the runs so far, the one that finished last
        for (CaseRun next : runs) {
            if (latest != null && next.started() < latest.finished() && overlapping++ < 10) {
                errors.add("MUTANT ERROR    run order: " + label(latest) + " and " + label(next) + " ran at the same time ("
                        + stream.name + ": " + label(next) + " started " + millis(latest.finished() - next.started())
                        + " ms before " + label(latest) + " finished)");
            }
            if (latest == null || next.finished() > latest.finished()) {
                latest = next;
            }
        }
        if (overlapping > 10) {
            errors.add("MUTANT ERROR    run order: " + (overlapping - 10) + " more test case(s) of " + stream.name
                    + " started before the ones before them had finished");
        }
    }

    /** The mutants of the row of control pair (cN, zN) that ran in this stream lie between cN and zN of the stream. */
    static void bracket(MessageStream stream, Map<String, List<CaseRun>> byId, String before, String after,
                        String[] row, Map<String, String[]> mutants, List<String> errors) {
        List<CaseRun> befores = byId.getOrDefault(before, List.of());
        List<CaseRun> afters = byId.getOrDefault(after, List.of());
        long beforeFinished = Long.MIN_VALUE;
        for (CaseRun run : befores) {
            beforeFinished = Math.max(beforeFinished, run.finished() < 0 ? Long.MAX_VALUE : run.finished());
        }
        long afterStarted = Long.MAX_VALUE;
        for (CaseRun run : afters) {
            afterStarted = Math.min(afterStarted, run.started());
        }
        for (Map.Entry<String, String[]> m : mutants.entrySet()) {
            if (!m.getValue()[1].equals(row[1]) || !m.getValue()[2].equals(row[2])) {
                continue;                                       // a mutant of another Examples row
            }
            for (CaseRun run : byId.getOrDefault(m.getKey(), List.of())) {
                String problem = befores.isEmpty() ? before + " did not run in the same test JVM"
                        : afters.isEmpty() ? after + " did not run in the same test JVM"
                        : run.started() < beforeFinished ? "it started before " + before + " finished"
                        : run.finished() < 0 || run.finished() > afterStarted ? after + " started before it finished"
                        : null;
                if (problem != null) {
                    errors.add("MUTANT ERROR    run order: " + m.getKey() + " did not run between its controls " + before
                            + " and " + after + " - " + problem + " (" + stream.name + ")");
                }
            }
        }
    }

    /** The id of a generated scenario (m12, c3, z3): the name of the feature file it ran from (generate writes
     *  {@code <id>.feature}); the title can hold anything the scenario's own name holds. */
    static String generatedId(String uri) {
        Matcher m = GENERATED_URI.matcher(uri == null ? "" : uri);
        return m.find() ? m.group(1) : null;
    }

    static final Pattern GENERATED_URI = Pattern.compile("/([mcz]\\d+)\\.feature$");

    static String label(CaseRun run) {
        String id = generatedId(run.uri());
        return id != null ? id : "\"" + run.name() + "\"";
    }

    static String millis(long nanos) {
        return String.format(Locale.ROOT, "%.3f", nanos / 1e6);
    }

    static String slowMillis(long nanos) {
        return String.format(Locale.ROOT, "%.1f", nanos / 1e6);
    }

    /** What Cucumber's message stream recorded for a failed testCaseStarted: either a hook failed ({@code inHook}),
     *  or a Gherkin step ({@code pickleStepId}) failed at {@code line} with {@code trace}. */
    record StepFailure(int line, boolean inHook, String trace) {
    }

    /** One executed Gherkin step recorded in Cucumber's message stream, with its AST line, interpolated text,
     *  status and duration in nanoseconds. */
    record StepRun(int line, String text, String status, long durationNanos) {
    }

    /** One test case a stream records: the pickle (scenario) it ran - the uri of its feature file, the line of the
     *  scenario or of its Examples row (-1 when the stream does not say), its name -, when it started and finished,
     *  in nanoseconds since the epoch (finished = -1: the stream holds no TestCaseFinished for it), any step
     *  failure recorded by testStepFinished, and timed Gherkin step executions. */
    record CaseRun(String uri, int line, String name, long started, long finished, StepFailure stepFailure,
                   List<StepRun> steps) {
        CaseRun(String uri, int line, String name, long started, long finished, StepFailure stepFailure) {
            this(uri, line, name, started, finished, stepFailure, List.of());
        }
    }

    record PickleDef(String uri, String name, String lastAstNodeId) {
    }

    record StartedRun(String testCaseId, long startedNanos) {
    }

    /** One message stream: one Cucumber run, in one test JVM. */
    static final class MessageStream {
        final String name;
        final List<CaseRun> runs = new ArrayList<>();
        /** feature file (uri) -> line of each pickle the run compiled from it, run or not -> the pickle's name */
        final Map<String, Map<Integer, String>> pickles = new LinkedHashMap<>();

        MessageStream(String name) {
            this.name = name;
        }
    }

    /** The streams under {@code messages}: the file itself, or every *.ndjson under the directory. A missing or
     *  unreadable stream is a problem ({@code prefix} + what is wrong): what is not in a stream cannot be judged. */
    static List<MessageStream> readStreams(Path messages, String prefix, List<String> problems) throws IOException {
        List<Path> files = new ArrayList<>();
        if (Files.isDirectory(messages)) {
            try (Stream<Path> s = Files.walk(messages)) {
                files.addAll(s.filter(p -> p.toString().endsWith(".ndjson") && Files.isRegularFile(p)).sorted().toList());
            }
        } else if (Files.isRegularFile(messages)) {
            files.add(messages);
        }
        if (files.isEmpty()) {
            problems.add(prefix + "no Cucumber message stream in " + messages + " - what the run did is unknown (Cucumber"
                    + " 8 writes it only with Jackson on the acceptanceTest runtime classpath: tools.jackson.core:jackson-databind,"
                    + " or com.fasterxml.jackson.core:jackson-databind with com.fasterxml.jackson.datatype:jackson-datatype-jdk8)");
        }
        List<MessageStream> streams = new ArrayList<>();
        for (Path file : files) {
            String streamName = Files.isDirectory(messages)
                    ? messages.relativize(file).toString().replace('\\', '/')
                    : file.getFileName().toString();
            try {
                streams.add(readStream(file, streamName));
            } catch (IOException | IllegalArgumentException | IllegalStateException | ArithmeticException e) {
                problems.add(prefix + "cannot read the message stream " + file + ": " + e.getMessage());
            }
        }
        return streams;
    }

    static MessageStream readStream(Path file) throws IOException {
        return readStream(file, file.getFileName().toString());
    }

    /**
     * One NDJSON stream of Cucumber messages (cucumber.plugin message:FILE). The envelopes this reads are those of the
     * protocol Cucumber 7 and 8 write: gherkinDocument (the AST: every node's id and line), pickle (id, uri, name,
     * steps, astNodeIds - the scenario, then the Examples row), testCase (id, pickleId, testSteps), testCaseStarted
     * (id, testCaseId, timestamp), testStepStarted (testCaseStartedId, testStepId, timestamp), testStepFinished
     * (testCaseStartedId, testStepId, testStepResult), testCaseFinished (testCaseStartedId, timestamp). Anything
     * malformed or a reference to nothing throws: a stream that does not hold together is no evidence of an order.
     */
    static MessageStream readStream(Path file, String streamName) throws IOException {
        MessageStream stream = new MessageStream(streamName);
        Map<String, Integer> lines = new HashMap<>();                    // AST node id -> line, of every document
        Map<String, PickleDef> pickles = new LinkedHashMap<>();
        Map<String, String> pickleStepFirstAstId = new HashMap<>();      // pickleStepId -> first astNodeId
        Map<String, String> pickleStepText = new HashMap<>();            // pickleStepId -> step text
        Map<String, String> testCases = new HashMap<>();                 // test case id -> pickle id
        Map<String, String> testStepToPickleStep = new HashMap<>();      // testStepId -> pickleStepId (null for a hook)
        Map<String, StartedRun> started = new LinkedHashMap<>();
        Map<String, Long> stepStarted = new HashMap<>();                 // runId + "\0" + stepId -> started nanos
        Map<String, List<StepRun>> stepRuns = new HashMap<>();           // runId -> timed Gherkin steps
        Map<String, String> firstFailedPickleStep = new HashMap<>();
        Map<String, String> firstFailedTrace = new HashMap<>();
        Set<String> hookFailed = new HashSet<>();
        Map<String, Long> finished = new HashMap<>();
        Set<String> activeCases = new HashSet<>();
        Map<String, Integer> startSeqIfIdle = new HashMap<>();
        Set<String> isolatedCases = new HashSet<>();
        int totalStarts = 0;
        int number = 0;
        int envelopes = 0;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String text;
            while ((text = reader.readLine()) != null) {
                number++;
                if (text.isBlank()) {
                    continue;
                }
                Map<String, Object> envelope;
                try {
                    envelope = Json.object(Json.parse(text), "envelope");
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("line " + number + ": " + e.getMessage() + " (two test JVMs that write"
                            + " one stream at once - forks in parallel - leave it like this)", e);
                }
                envelopes++;
                for (Map.Entry<String, Object> e : envelope.entrySet()) {
                    switch (e.getKey()) {
                        case "gherkinDocument" -> astLines(e.getValue(), lines);
                        case "pickle" -> {
                            Map<String, Object> pickle = Json.object(e.getValue(), "pickle");
                            List<Object> astIds = Json.list(pickle.get("astNodeIds"), "astNodeIds");
                            String lastAst = astIds.isEmpty() ? null : Json.string(astIds.get(astIds.size() - 1), "astNodeIds");
                            pickles.put(Json.text(pickle, "id"),
                                    new PickleDef(Json.text(pickle, "uri"), Json.text(pickle, "name"), lastAst));
                            if (pickle.get("steps") instanceof List<?> steps) {
                                for (Object stepObj : steps) {
                                    Map<String, Object> ps = Json.object(stepObj, "pickle.steps");
                                    if (ps.get("id") instanceof String psId) {
                                        if (ps.get("astNodeIds") instanceof List<?> sIds && !sIds.isEmpty()) {
                                            pickleStepFirstAstId.put(psId, Json.string(sIds.get(0), "astNodeIds"));
                                        }
                                        pickleStepText.put(psId, ps.get("text") instanceof String st ? st : "");
                                    }
                                }
                            }
                        }
                        case "testCase" -> {
                            Map<String, Object> testCase = Json.object(e.getValue(), "testCase");
                            testCases.put(Json.text(testCase, "id"), Json.text(testCase, "pickleId"));
                            if (testCase.get("testSteps") instanceof List<?> steps) {
                                for (Object stepObj : steps) {
                                    Map<String, Object> ts = Json.object(stepObj, "testCase.testSteps");
                                    if (ts.get("id") instanceof String tsId) {
                                        testStepToPickleStep.put(tsId, ts.get("pickleStepId") instanceof String psId ? psId : null);
                                    }
                                }
                            }
                        }
                        case "testCaseStarted" -> {
                            Map<String, Object> start = Json.object(e.getValue(), "testCaseStarted");
                            String runId = Json.text(start, "id");
                            String tcId = Json.text(start, "testCaseId");
                            long stNanos = Json.nanos(start, "timestamp");
                            if (activeCases.isEmpty()) {
                                startSeqIfIdle.put(runId, totalStarts);
                            }
                            totalStarts++;
                            activeCases.add(runId);
                            started.put(runId, new StartedRun(tcId, stNanos));
                        }
                        case "testStepStarted" -> {
                            Map<String, Object> ss = Json.object(e.getValue(), "testStepStarted");
                            if (ss.get("testCaseStartedId") instanceof String rId && ss.get("testStepId") instanceof String sId
                                    && ss.get("timestamp") instanceof Map<?, ?>) {
                                stepStarted.put(rId + "\0" + sId, Json.nanos(ss, "timestamp"));
                            }
                        }
                        case "testStepFinished" -> {
                            Map<String, Object> sf = Json.object(e.getValue(), "testStepFinished");
                            String runId = Json.text(sf, "testCaseStartedId");
                            String stepId = Json.text(sf, "testStepId");
                            Long stepStartNanos = stepStarted.remove(runId + "\0" + stepId);
                            Map<String, Object> res = Json.object(sf.get("testStepResult"), "testStepResult");
                            String psId = testStepToPickleStep.get(stepId);
                            long stepDur = -1L;
                            if (res.get("duration") instanceof Map<?, ?>) {
                                stepDur = Math.max(0L, Json.nanos(res, "duration"));
                            } else if (sf.get("timestamp") instanceof Map<?, ?> && stepStartNanos != null) {
                                stepDur = Math.max(0L, Json.nanos(sf, "timestamp") - stepStartNanos);
                            }
                            if (psId != null && stepDur >= 0) {
                                String astId = pickleStepFirstAstId.get(psId);
                                stepRuns.computeIfAbsent(runId, k -> new ArrayList<>()).add(new StepRun(
                                        astId == null ? -1 : lines.getOrDefault(astId, -1),
                                        pickleStepText.getOrDefault(psId, ""),
                                        res.get("status") instanceof String st ? st : "",
                                        stepDur));
                            }
                            if ("FAILED".equals(res.get("status"))) {
                                if (psId == null) {
                                    hookFailed.add(runId);
                                } else if (!hookFailed.contains(runId) && !firstFailedPickleStep.containsKey(runId)) {
                                    firstFailedPickleStep.put(runId, psId);
                                    String msg = res.get("message") instanceof String m ? m : "";
                                    String excTrace = res.get("exception") instanceof Map<?, ?> exc
                                            && exc.get("stackTrace") instanceof String st ? st : "";
                                    firstFailedTrace.put(runId, msg + (excTrace.isEmpty() ? "" : "\n" + excTrace));
                                }
                            }
                        }
                        case "testCaseFinished" -> {
                            Map<String, Object> finish = Json.object(e.getValue(), "testCaseFinished");
                            String runId = Json.text(finish, "testCaseStartedId");
                            activeCases.remove(runId);
                            if (activeCases.isEmpty() && startSeqIfIdle.getOrDefault(runId, -1) == totalStarts - 1) {
                                isolatedCases.add(runId);
                            }
                            finished.put(runId, Json.nanos(finish, "timestamp"));
                        }
                        default -> {
                        }
                    }
                }
            }
        }
        if (envelopes == 0) {
            // Cucumber opens the file before it creates the plugin: a run that failed to start leaves it empty
            throw new IllegalStateException("it holds no message - Cucumber did not start its run (Cucumber 8 writes the"
                    + " stream only with Jackson on the acceptanceTest runtime classpath: tools.jackson.core:jackson-databind,"
                    + " or com.fasterxml.jackson.core:jackson-databind with com.fasterxml.jackson.datatype:jackson-datatype-jdk8)");
        }
        for (PickleDef pickle : pickles.values()) {
            int pLine = pickle.lastAstNodeId() == null ? -1 : lines.getOrDefault(pickle.lastAstNodeId(), -1);
            stream.pickles.computeIfAbsent(pickle.uri(), k -> new TreeMap<>()).put(pLine, pickle.name());
        }
        boolean absorbWallClockSteps = !testStepToPickleStep.isEmpty();
        long clockFloor = Long.MIN_VALUE;
        long clockShift = 0L;
        for (Map.Entry<String, StartedRun> e : started.entrySet()) {
            String runId = e.getKey();
            String pickleId = testCases.get(e.getValue().testCaseId());
            PickleDef pickle = pickleId == null ? null : pickles.get(pickleId);
            if (pickle == null) {
                throw new IllegalStateException("test case " + runId + " started for a test case or pickle the"
                        + " stream does not define");
            }
            String failedAstId = firstFailedPickleStep.containsKey(runId)
                    ? pickleStepFirstAstId.get(firstFailedPickleStep.get(runId))
                    : null;
            StepFailure sf = hookFailed.contains(runId) ? new StepFailure(-1, true, "")
                    : firstFailedPickleStep.containsKey(runId)
                    ? new StepFailure(failedAstId == null ? -1 : lines.getOrDefault(failedAstId, -1),
                            false, firstFailedTrace.getOrDefault(runId, ""))
                    : null;
            long st = e.getValue().startedNanos();
            long fin = finished.getOrDefault(runId, -1L);
            if (absorbWallClockSteps) {
                st = Math.addExact(st, clockShift);
                if (isolatedCases.contains(runId) && st < clockFloor) {
                    long delta = Math.subtractExact(clockFloor, st);
                    clockShift = Math.addExact(clockShift, delta);
                    st = clockFloor;
                }
                if (fin >= 0) {
                    fin = Math.addExact(fin, clockShift);
                    if (isolatedCases.contains(runId) && fin < st) {
                        long delta = Math.subtractExact(st, fin);
                        clockShift = Math.addExact(clockShift, delta);
                        fin = st;
                    }
                    if (isolatedCases.contains(runId) && fin > clockFloor) {
                        clockFloor = fin;
                    }
                }
            }
            int pLine = pickle.lastAstNodeId() == null ? -1 : lines.getOrDefault(pickle.lastAstNodeId(), -1);
            stream.runs.add(new CaseRun(pickle.uri(), pLine, pickle.name(),
                    st, fin, sf, List.copyOf(stepRuns.getOrDefault(runId, List.of()))));
        }
        return stream;
    }

    /** The line of a pickleStep in its feature file: the first AST node id of the step (PickleCompiler puts the Step
     *  id first and any Examples row id second). */
    static int stepAstLine(Object astNodeIds, Map<String, Integer> lines) {
        if (!(astNodeIds instanceof List<?> ids) || ids.isEmpty()) {
            return -1;
        }
        return lines.getOrDefault(Json.string(ids.get(0), "astNodeIds"), -1);
    }

    /** The line of a pickle: of its Examples row (the last AST node it comes from), else of its scenario; -1 when the
     *  stream holds no document with that node. */
    static int pickleLine(Map<String, Object> pickle, Map<String, Integer> lines) {
        List<Object> ids = Json.list(pickle.get("astNodeIds"), "astNodeIds");
        return ids.isEmpty() ? -1 : lines.getOrDefault(Json.string(ids.get(ids.size() - 1), "astNodeIds"), -1);
    }

    /** Every node of a Gherkin document that has an id and a location: its line. The shape of the tree (feature, rule,
     *  scenario, examples, table rows) is not assumed, so a version that nests it differently loses no node. */
    static void astLines(Object node, Map<String, Integer> lines) {
        if (node instanceof Map<?, ?> map) {
            if (map.get("id") instanceof String id && map.get("location") instanceof Map<?, ?> location
                    && location.get("line") instanceof BigDecimal line) {
                lines.put(id, line.intValueExact());
            }
            map.values().forEach(child -> astLines(child, lines));
        } else if (node instanceof List<?> list) {
            list.forEach(child -> astLines(child, lines));
        }
    }
}
