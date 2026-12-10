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
import static gauntlet.tools.gherkin.GherkinStreams.*;
import static gauntlet.tools.gherkin.GherkinSlowest.*;
import static gauntlet.tools.gherkin.GherkinShardRunner.*;
import static gauntlet.tools.gherkin.GherkinGlue.*;
import static gauntlet.tools.gherkin.GherkinCensus.*;
import static gauntlet.tools.gherkin.GherkinBytecode.*;
import static gauntlet.tools.gherkin.GherkinGlueImpact.*;

@SuppressWarnings("unused")
final class GherkinVerdict {
    private GherkinVerdict() {
    }

    // ---------------------------------------------------------------- verdict

    static int verdict(Path mutantsDir, Path resultsDir, Glue glue, Path messages, PrintStream out) throws IOException {
        return verdict(mutantsDir, resultsDir, glue, messages, null, 10, out);
    }

    static int verdict(Path mutantsDir, Path resultsDir, Glue glue, Path messages, Path verifiedCacheFile,
                       PrintStream out) throws IOException {
        return verdict(mutantsDir, resultsDir, glue, messages, verifiedCacheFile, 10, out);
    }

    static int verdict(Path mutantsDir, Path resultsDir, Glue glue, Path messages, Path verifiedCacheFile,
                       int slowTop, PrintStream out) throws IOException {
        return verdict(mutantsDir, resultsDir, glue, messages, verifiedCacheFile, slowTop, null, out);
    }

    static final class ColumnKills {
        final String feature;
        final int outline;
        final String scenario;
        final String column;
        int killed;
        int lookupKilled;
        int line;
        final Set<String> types = new LinkedHashSet<>();

        ColumnKills(String feature, int outline, String scenario, String column) {
            this.feature = feature;
            this.outline = outline;
            this.scenario = scenario;
            this.column = column;
        }
    }

    static int verdict(Path mutantsDir, Path resultsDir, Glue glue, Path messages, Path verifiedCacheFile,
                       int slowTop, Path featureTimingsFile, PrintStream out) throws IOException {
        return verdict(mutantsDir, resultsDir, glue, messages, verifiedCacheFile, slowTop, featureTimingsFile,
                Path.of("."), null, out);
    }

    static int verdict(Path mutantsDir, Path resultsDir, Glue glue, Path messages, Path verifiedCacheFile,
                       int slowTop, Path featureTimingsFile, Path root, Path allowlistFile, PrintStream out)
            throws IOException {
        Path manifestFile = mutantsDir.resolve("manifest.tsv");
        if (!Files.isRegularFile(manifestFile)) {
            out.println("Gherkin mutation: no manifest at " + manifestFile + " - nothing to judge.");
            return 0;
        }
        Map<String, String[]> manifest = new LinkedHashMap<>();
        Map<String, String[]> controls = new LinkedHashMap<>();   // none in a manifest written before controls existed
        List<String> lines = Files.readAllLines(manifestFile, StandardCharsets.UTF_8);
        for (String line : lines.subList(1, lines.size())) {
            String[] f = line.split("\t", -1);
            (CONTROL_ID.matcher(f[0]).matches() ? controls : manifest).put(f[0], f);
        }
        if (manifest.isEmpty()) {
            Path allCached = mutantsDir.resolve("all-cached.tsv");
            if (Files.isRegularFile(allCached)) {
                String[] counts = Files.readString(allCached, StandardCharsets.UTF_8).trim().split("\t");
                if (counts.length >= 2) {
                    out.println("Gherkin mutation: " + counts[0] + " mutant(s) + " + counts[1]
                            + " control(s) already verified on current runtime - OK");
                    out.println("Gherkin mutation: OK");
                    return 0;
                }
            }
            out.println("Gherkin mutation: no mutants (no Examples values in scope) - OK.");
            return 0;
        }
        List<String> order = new ArrayList<>();
        List<MessageStream> streams = messages == null ? List.of()
                : readStreams(messages, "MUTANT ERROR    run order: ", order);
        Map<String, List<Outcome>> attempts = readResults(resultsDir, glue, stepFailuresByScenario(streams));
        int killed = 0;
        int byUndefinedStep = 0;
        int byOtherException = 0;
        List<String> survived = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        Set<String> failedFeatures = new HashSet<>();
        Map<ColumnId, ColumnKills> columns = new LinkedHashMap<>();
        Path normRoot = (root == null ? Path.of(".") : root).toAbsolutePath().normalize();
        Map<String, FeatureDoc> parsedDocs = new HashMap<>();
        Map<String, Map<Integer, Integer>> rowMaps = new HashMap<>();
        for (Map.Entry<String, String[]> e : manifest.entrySet()) {
            String[] f = e.getValue();
            String what = f[1] + ":" + f[2] + " \"" + f[3] + "\" " + f[4] + ": " + f[5] + " -> " + f[6];
            int uses = firstUseLine(f);
            Outcome o = combine(attempts.get(e.getKey()), attempt -> mutantVerdict(attempt, uses));
            if (o == null) {
                failedFeatures.add(f[1]);
                errors.add("MUTANT ERROR    " + e.getKey() + " not executed  " + what);
            } else if (o.kind().equals("passed")) {
                failedFeatures.add(f[1]);
                survived.add("MUTANT SURVIVED " + e.getKey() + "  " + what);
            } else if (o.kind().equals("aborted")) {
                failedFeatures.add(f[1]);
                errors.add("MUTANT ERROR    " + e.getKey() + " skipped/aborted, not a kill  " + what);
            } else if (o.kind().equals("error")) {
                failedFeatures.add(f[1]);
                errors.add("MUTANT ERROR    " + e.getKey() + " failed outside a step (" + thrown(o)
                        + " - hook, fixture or context), not a kill  " + what);
            } else if (o.kind().equals("inconsistent")) {
                failedFeatures.add(f[1]);
                errors.add("MUTANT ERROR    " + e.getKey() + " ran more than once with different results (a retry or a"
                        + " rerun) - the detection is not stable, not a kill  " + what);
            } else if (o.kind().equals("rejected")) {
                failedFeatures.add(f[1]);
                errors.add("MUTANT ERROR    " + e.getKey() + " the value never reached a step definition (" + thrown(o)
                        + ": Cucumber could not convert it, a transformer rejected it, the glue object failed or the step"
                        + " is ambiguous), not a kill  " + what);
            } else if (mutantVerdict(o, uses).equals("unused")) {
                failedFeatures.add(f[1]);
                errors.add("MUTANT ERROR    " + e.getKey() + " failed, but no step uses <" + f[4] + "> (the scenario title"
                        + " at most) - the changed value did not cause it, not a kill  " + what);
            } else if (mutantVerdict(o, uses).equals("early")) {
                failedFeatures.add(f[1]);
                errors.add("MUTANT ERROR    " + e.getKey() + " failed on line " + o.line() + ", before the first step that"
                        + " uses <" + f[4] + "> (line " + uses + ") - the changed value did not cause it, not a"
                        + " kill  " + what);
            } else {
                killed++;
                if (o.kind().equals("undefined")) {
                    byUndefinedStep++;
                } else if (!assertionType(o.type(), glue)) {
                    byOtherException++;
                }
                if (f.length > 9 && f[8].matches("\\d+")) {
                    int outlineLine = Integer.parseInt(f[8]);
                    ColumnKills ck = columns.computeIfAbsent(new ColumnId(f[1], outlineLine, f[4]),
                            k -> new ColumnKills(f[1], outlineLine, f[3], f[4]));
                    ck.killed++;
                    List<Outcome> runAttempts = attempts.getOrDefault(e.getKey(), List.of());
                    boolean allLookup = !runAttempts.isEmpty() && (f[9].equals("context") || f[9].equals("action"))
                            && uses > 0;
                    for (Outcome a : runAttempts) {
                        if (!allLookup) {
                            break;
                        }
                        allLookup = !a.kind().equals("undefined") && !assertionType(a.type(), glue)
                                && a.line() == uses && a.thrownInGlue();
                    }
                    if (allLookup) {
                        ck.lookupKilled++;
                        ck.types.add(thrown(o));
                        if (ck.line <= 0) {
                            ck.line = sourceLineMap(f, normRoot, parsedDocs, rowMaps).getOrDefault(uses, uses);
                        }
                    }
                }
            }
        }
        int controlsPassed = 0;
        List<String> brokenControls = new ArrayList<>();
        for (Map.Entry<String, String[]> e : controls.entrySet()) {
            String[] f = e.getValue();
            Outcome o = combine(attempts.get(e.getKey()), Outcome::kind);
            if (o != null && o.kind().equals("passed")) {
                controlsPassed++;
            } else {
                failedFeatures.add(f[1]);
                // "MUTANT ERROR" on purpose: the Stop hook hands lines with that prefix back to the agent
                brokenControls.add("MUTANT ERROR    " + e.getKey() + " control (unmutated scenario"
                        + (e.getKey().startsWith("z") ? ", after the mutants" : "") + ") " + controlProblem(o)
                        + "  " + f[1] + ":" + f[2] + " \"" + f[3] + "\"");
            }
        }
        Path resolvedAllow = allowlistFile == null ? null
                : (allowlistFile.isAbsolute() ? allowlistFile : normRoot.resolve(allowlistFile));
        List<Allow> allows = readAllowlist(resolvedAllow);
        List<String> lookups = new ArrayList<>();
        int lookupAllowed = 0;
        for (ColumnKills ck : columns.values()) {
            if (ck.killed > 0 && ck.lookupKilled == ck.killed) {
                Path fp = Path.of(ck.feature);
                Path resolvedFp = fp.isAbsolute() || Files.exists(fp, LinkOption.NOFOLLOW_LINKS)
                        ? fp : normRoot.resolve(fp);
                String relFeature = relative(normRoot, resolvedFp);
                if (allowed(relFeature, ck.outline, "F4", allows)) {
                    lookupAllowed++;
                } else {
                    failedFeatures.add(ck.feature);
                    lookups.add("GHERKIN LOOKUP " + ck.feature + ":" + ck.outline + " \"" + ck.scenario + "\" "
                            + ck.column + ": " + ck.killed + " of " + ck.killed + " mutant(s) killed by "
                            + String.join(", ", ck.types) + " thrown in glue code at the step that first uses it (line "
                            + ck.line + ") - step code rejects the changed value before the service");
                }
            }
        }
        if (messages != null) {
            order.addAll(runOrder(streams, manifest, controls, attempts, readShardPlan(mutantsDir, manifest, controls)));
            if (errors.isEmpty() && brokenControls.isEmpty() && order.isEmpty()) {
                Path resolvedTimings = featureTimingsFile != null ? featureTimingsFile : defaultTimingsPath(mutantsDir);
                updateFeatureTimings(resolvedTimings, streams, manifest, controls);
            }
        }
        if (verifiedCacheFile != null && order.isEmpty()) {
            updateVerifiedCache(verifiedCacheFile, Path.of(verifiedCacheFile + ".pending"), failedFeatures);
        }
        out.println("Gherkin mutation: " + manifest.size() + " mutant(s) - " + killed + " killed"
                + (byUndefinedStep > 0 ? " (" + byUndefinedStep + " only because no step definition matched the new value)" : "")
                + (byOtherException > 0 ? " (" + byOtherException + " by a non-assertion exception thrown in a step)" : "")
                + ", " + survived.size() + " survived, " + errors.size() + " error(s)"
                + (controls.isEmpty() ? "" : "; " + controls.size() + " control(s) - " + controlsPassed + " passed")
                + (lookups.isEmpty() ? "" : "; " + lookups.size() + " lookup column(s)")
                + (lookupAllowed > 0 ? "; " + lookupAllowed + " lookup column(s) accepted by F4" : ""));
        formatSlowMutants(streams, manifest, controls, mutantsDir, slowTop).forEach(out::println);
        survived.forEach(out::println);
        lookups.forEach(out::println);
        errors.forEach(out::println);
        brokenControls.forEach(out::println);
        order.forEach(out::println);
        if (survived.isEmpty() && lookups.isEmpty() && errors.isEmpty() && brokenControls.isEmpty() && order.isEmpty()) {
            out.println("Gherkin mutation: OK");
            return 0;
        }
        if (!survived.isEmpty()) {
            out.println("  A survivor means the scenario still passes after that Examples value changed: the step");
            out.println("  that receives the value ignores it or asserts too weakly. Fix the step definition or the");
            out.println("  production code - not the feature file. If the column truly does not matter, the");
            out.println("  specifier should remove it from the Examples (human approval required).");
        }
        if (!lookups.isEmpty()) {
            out.println("  Lookup column: every killed mutant of the column failed at the first step that uses it with a");
            out.println("  non-assertion exception thrown in glue code, so step code rejects the changed value before it");
            out.println("  reaches the service. Put the actual values the step sends into Examples (the specifier");
            out.println("  rewrites the feature, human approval required), pass them into the request and assert the");
            out.println("  outcome. Only the human can accept a lookup column in gauntlet/config/integrity-allowlist.txt");
            out.println("  with <feature path glob>:<outline line> F4 (F4 requires :<outline line>; an entry without a line is ignored).");
        }
        if (!errors.isEmpty()) {
            out.println("  Errors: the mutant scenario did not run to a verdict - it failed outside every step (a hook, a");
            out.println("  fixture, the context), before the step that uses the changed value, or before any step");
            out.println("  definition ran (the value could not be converted or a transformer rejected it); or it was");
            out.println("  skipped, did not parse, crashed or timed out. A failure the changed value did not cause proves");
            out.println("  nothing. A rejected value: give the column a value the step can receive and check it, e.g.");
            out.println("  convert it in the step definition. See the test report.");
        }
        if (!brokenControls.isEmpty()) {
            out.println("  Controls: a control is the original Examples row run in the mutant harness with nothing changed.");
            out.println("  If it does not pass, the mutant run itself is broken (the environment or a fixture is down, or the");
            out.println("  scenario depends on other scenarios or on its own name/position), so failing mutants prove nothing.");
            out.println("  A control that runs after the mutants and fails: the row cannot be repeated in one run - what the");
            out.println("  earlier scenarios left behind (data, a shared context) decides, not the changed value. Give every");
            out.println("  scenario its own set-up (a @Before hook that resets the state, unique data per row).");
        }
        if (!order.isEmpty()) {
            out.println("  Run order: the controls prove the harness only for the mutants that ran between them, one scenario at");
            out.println("  a time - cN before the mutants of its row, zN after them. Cucumber's message stream of this run shows");
            out.println("  otherwise (or is missing), so its kills prove nothing. Something ran gherkinMutantsRun in parallel, in");
            out.println("  another order or in several JVMs: _JAVA_OPTIONS or JAVA_TOOL_OPTIONS in its environment, an argument");
            out.println("  file, a JVM argument provider, a doFirst or doLast of the project. Keep them off gherkinMutantsRun.");
        }
        return 1;
    }

    static String thrown(Outcome o) {
        return o.type().isEmpty() ? "unknown exception" : o.type();
    }

    /** Why a control did not pass ({@code null} = no result for it at all). */
    static String controlProblem(Outcome o) {
        if (o == null) {
            return "was not executed";
        }
        return switch (o.kind()) {
            case "aborted" -> "was skipped/aborted";
            case "undefined" -> "has a step without a matching step definition";
            case "failed" -> "failed in a step with " + thrown(o);
            case "rejected" -> "failed before a step definition ran (" + thrown(o) + ")";
            case "inconsistent" -> "ran more than once with different results";
            default -> "failed outside a step (" + thrown(o) + " - hook, fixture or context)";
        };
    }

    static List<Element> testcases(Path resultsDir) throws IOException {
        List<Element> list = new ArrayList<>();
        if (!Files.isDirectory(resultsDir)) {
            return list;
        }
        List<Path> xmls;
        try (Stream<Path> s = Files.walk(resultsDir)) {
            xmls = s.filter(p -> p.toString().endsWith(".xml")).sorted().toList();
        }
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(false);
        try {
            // Gradle's JUnit XML declares no DOCTYPE. One that does is no report of Gradle's, and an external entity in
            // it would read any file the build can read into the verdict (XXE): such a file is not read at all.
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        } catch (ParserConfigurationException e) {
            throw new IOException("the XML parser cannot refuse a DOCTYPE: " + e.getMessage(), e);
        }
        // JDK 24 and newer count every reference to a built-in entity (&lt;, &quot;) against
        // jdk.xml.maxGeneralEntitySizeLimit, 100,000 per document: a large result file full of escaped names stopped
        // the tool. No entity of the file's own can exist (a DOCTYPE is refused), so the size limits are lifted.
        for (String limit : List.of("maxGeneralEntitySizeLimit", "totalEntitySizeLimit")) {
            try {
                f.setAttribute("http://www.oracle.com/xml/jaxp/properties/" + limit, "0");
            } catch (IllegalArgumentException olderParser) {   // a parser without the limit needs no lifting
            }
        }
        for (Path xml : xmls) {
            try {
                Document doc = f.newDocumentBuilder().parse(xml.toFile());
                NodeList cases = doc.getElementsByTagName("testcase");
                for (int i = 0; i < cases.getLength(); i++) {
                    list.add((Element) cases.item(i));
                }
            } catch (Exception unreadable) {
                // Gradle writes every TEST-*.xml itself: one that does not read (a DOCTYPE, cut off) would drop its
                // scenarios from the verdict silently. Another XML file in the directory is no report - ignored.
                if (xml.getFileName().toString().startsWith("TEST-")) {
                    throw new IOException("cannot read the test results " + xml + ": " + unreadable.getMessage(), unreadable);
                }
            }
        }
        return list;
    }

    /**
     * Every attempt of every generated scenario, in report order: one per scenario in an ordinary run. A retry (the
     * test-retry plugin, a rerun) runs a scenario again, and Gradle reports the attempts in one of two shapes: each
     * attempt as a {@code <testcase>} of its own, or - with {@code reports.junitXml.mergeReruns}, Surefire's shape -
     * the attempts of a test that failed merged into one {@code <testcase>}. A merged test that passed in the end
     * holds a {@code <flakyFailure>}/{@code <flakyError>} per failed attempt and no element for the passing one
     * ({@code <skipped>} when the last attempt was skipped); one that failed every time holds {@code <failure>} or
     * {@code <error>} for the first attempt and {@code <rerunFailure>}/{@code <rerunError>} for each later one.
     * Reading only {@code <failure>} took a control that failed and then passed for a passed control.
     */
    static Map<String, List<Outcome>> readResults(Path resultsDir, Glue glue,
                                                  Map<String, List<StepFailure>> streamFailures) throws IOException {
        Map<String, List<Outcome>> attempts = new LinkedHashMap<>();
        for (Element tc : testcases(resultsDir)) {
            Matcher m = RESULT_ID.matcher(tc.getAttribute("name") + " " + tc.getAttribute("classname"));
            if (!m.find()) {
                continue;
            }
            String id = m.group(1) != null ? m.group(1) : m.group(2);
            List<Outcome> list = attempts.computeIfAbsent(id, k -> new ArrayList<>());
            List<StepFailure> sfs = streamFailures.getOrDefault(id, List.of());
            boolean passedLast = true;              // no element stands for the last attempt: it passed
            for (Node n = tc.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (n instanceof Element e) {
                    switch (e.getTagName()) {
                        // The stage decides, not the element name: Gradle writes every failed scenario as
                        // <failure>, Surefire-style writers use <error> for a non-assertion exception.
                        case "failure", "error", "rerunFailure", "rerunError" -> {
                            StepFailure sf = list.size() < sfs.size() ? sfs.get(list.size()) : null;
                            list.add(failureOutcome(e, glue, id, sf));
                            passedLast = false;
                        }
                        case "flakyFailure", "flakyError" -> {
                            StepFailure sf = list.size() < sfs.size() ? sfs.get(list.size()) : null;
                            list.add(failureOutcome(e, glue, id, sf));
                        }
                        case "skipped" -> {
                            list.add(new Outcome("aborted", ""));
                            passedLast = false;
                        }
                        default -> {
                        }
                    }
                }
            }
            if (passedLast) {
                list.add(new Outcome("passed", ""));
            }
        }
        return attempts;
    }

    /**
     * One outcome from all attempts of a scenario ({@code null} = none ran). Each attempt is judged on its own by
     * {@code verdictOf} - the rules of a single run -, then the same verdict on every attempt is that verdict (a
     * mutant killed on each attempt stays killed; the first attempt stands for it), and different verdicts are
     * "inconsistent": a detection that does not repeat is no kill, a control that does not repeat is broken.
     * Comparing kinds is not enough: two failures in a step are a kill and no kill when only one of them is on or
     * after the first step that uses the changed value - keeping either one made the verdict depend on the order.
     */
    static Outcome combine(List<Outcome> attempts, Function<Outcome, String> verdictOf) {
        if (attempts == null || attempts.isEmpty()) {
            return null;
        }
        Outcome first = attempts.get(0);
        for (Outcome o : attempts) {
            if (!verdictOf.apply(o).equals(verdictOf.apply(first))) {
                return new Outcome("inconsistent", first.type().isEmpty() ? o.type() : first.type());
            }
        }
        return first;
    }

    /** The verdict one attempt of a mutant gives: "killed" (a failure thrown by a step definition on or after the
     *  first step that uses the changed value, or an undefined step), "early" (thrown by a step before that one),
     *  "unused" (a failure, while no step uses the changed column: the value cannot have caused it), or its kind -
     *  "passed" (survived), "aborted", "error", "rejected". firstUse is -1 when the manifest does not say. */
    static String mutantVerdict(Outcome o, int firstUse) {
        return switch (o.kind()) {
            case "failed" -> firstUse == 0 ? "unused"
                    : firstUse > 0 && o.line() > 0 && o.line() < firstUse ? "early" : "killed";
            case "undefined" -> "killed";
            default -> o.kind();
        };
    }

    /**
     * A failed scenario counts as "failed" (a kill for a mutant) only with positive evidence that a step DEFINITION
     * threw - whatever its type: a hard-coded list of assertion classes can never be complete (Cucumber's own
     * TableDiffException, Mockito and WireMock verifications, Awaitility timeouts are none of
     * java.lang.AssertionError's usual names). Primary evidence is the step frame "at ✽.<step text>(feature:line)"
     * that Cucumber appends after cutting the stack right behind the frame of the definition that threw. Two runtime
     * paths strip "✽." from JUnit XML even when a Gherkin step failed: (1) Awaitility.untilAsserted (or another pool)
     * builds an AssertionError on a worker thread whose stack lacks the step method, so Cucumber's StackManipulation
     * appends no "✽."; (2) Gradle 8.14's DefaultThrowableToTestFailureMapper walks getCause() and unwraps an outer
     * step exception (e.g. ConditionTimeoutException with "✽.") to its inner AssertionError cause. When XML has no
     * "✽." and no runner frame, Cucumber's own NDJSON stream (testStepFinished on a pickleStepId with no hook failure)
     * proves whether a Gherkin step failed and on which feature line, while transformer and runner checks still reject
     * conversions that failed before the step body ran.
     */
    static Outcome failureOutcome(Element failure, Glue glue, String id, StepFailure sf) throws IOException {
        String type = failure.getAttribute("type");
        if (undefinedStep(failure)) {
            return new Outcome("undefined", type);
        }
        String trace = trace(failure);
        int step = trace.indexOf("✽.");
        if (step >= 0) {
            String before = trace.substring(0, step);
            Frame stepMethod = lastFrame(before);
            if (before.contains(RUNNER) || glue != null && glue.isTransformer(stepMethod)) {
                return new Outcome("rejected", type);
            }
            Matcher line = stepLine(id).matcher(trace);
            boolean inGlue = glue != null && glue.thrownInGlueCode(before, stepMethod);
            return new Outcome("failed", type, line.find(step) ? Integer.parseInt(line.group(1)) : -1, inGlue);
        }
        if (trace.contains(RUNNER)) {
            return new Outcome("rejected", type);
        }
        if (sf != null && !sf.inHook()) {
            int sfStep = sf.trace().indexOf("✽.");
            if (sfStep >= 0) {
                String before = sf.trace().substring(0, sfStep);
                Frame stepMethod = lastFrame(before);
                if (before.contains(RUNNER) || glue != null && glue.isTransformer(stepMethod)) {
                    return new Outcome("rejected", type);
                }
                Matcher line = stepLine(id).matcher(sf.trace());
                boolean inGlue = glue != null && glue.thrownInGlueCode(before, stepMethod);
                return new Outcome("failed", type, line.find(sfStep) ? Integer.parseInt(line.group(1)) : sf.line(), inGlue);
            }
            if (sf.trace().contains(RUNNER) || glue != null && glue.hasTransformerFrame(trace + "\n" + sf.trace())) {
                return new Outcome("rejected", type);
            }
            return new Outcome("failed", type, sf.line());
        }
        return new Outcome("error", type);
    }

    /** The stack trace of one failed attempt: the text of {@code <failure>}/{@code <error>}; a flaky or rerun
     *  element keeps it in a {@code <stackTrace>} child (next to that attempt's output, which is no trace). */
    static String trace(Element failure) {
        for (Node n = failure.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && e.getTagName().equals("stackTrace")) {
                return e.getTextContent();
            }
        }
        return failure.getTextContent();
    }

    /** Frames of Cucumber's own runner: in a step's stack they are cut away, unless no step definition ran. */
    static final String RUNNER = "io.cucumber.core.runner.";
    static final Pattern LAMBDA_METHOD = Pattern.compile("^lambda\\$(.+)\\$\\d+$");
    /** The line of the step frame "✽.<step text>(file:///.../m1.feature:12)" of scenario {@code id}: the first
     *  "/<id>.feature:<line>)" after "✽." that ends a line of the trace. The step text is the step as it ran - an
     *  Examples value brings its colons, parentheses, line breaks and even a "see a.feature:3)" of its own into it -,
     *  so the frame is known by the name of the file generated for the scenario, not by the end of the line it
     *  starts on; what follows the frame varies ("Caused by:", "Suppressed:", Gradle's "Cause 1:"). */
    static Pattern stepLine(String id) {
        return Pattern.compile("/" + Pattern.quote(id) + "\\.feature:(\\d{1,9})\\)(?=[ \\t]*(?:\\R|\\z))");
    }
    /** A stack frame line "at [loader/[module]/]pkg.Class.method(File.java:12)". The location is its last parenthesized
     *  part: a JVM name can hold spaces and parentheses (Kotlin `the total (EUR) is`, a Groovy "string" method). */
    static final Pattern FRAME = Pattern.compile("(?m)^\\s*at ([^\\n]*\\))");

    /** Where a frame points: the binary name of its class ("pkg.Outer$Inner", "pkg.FileKt"), the method, the line
     *  (-1 when the class has no line numbers). */
    record Frame(String className, String method, int line) {
    }

    static Frame parseFrame(String frame) {
        int open = frame.length() - 1;                          // the "(" that the final ")" closes
        for (int depth = 0; open > 0; open--) {
            depth += frame.charAt(open) == ')' ? 1 : frame.charAt(open) == '(' ? -1 : 0;
            if (depth == 0) {
                break;
            }
        }
        if (open <= 0) {
            return null;
        }
        String name = frame.substring(0, open).substring(frame.substring(0, open).lastIndexOf('/') + 1); // without "app//"
        String location = frame.substring(open + 1, frame.length() - 1);
        String line = location.substring(location.lastIndexOf(':') + 1);
        int dot = name.lastIndexOf('.');
        return new Frame(dot < 0 ? "" : name.substring(0, dot), name.substring(dot + 1),
                line.matches("\\d+") ? Integer.parseInt(line) : -1);
    }

    /** The last frame in this part of a trace, or null. */
    static Frame lastFrame(String trace) {
        Frame last = null;
        Matcher m = FRAME.matcher(trace);
        while (m.find()) {
            Frame parsed = parseFrame(m.group(1));
            if (parsed != null) {
                last = parsed;
            }
        }
        return last;
    }

    /** The manifest's line of the first step that uses the mutated column; 0 when no step uses it (generate writes 0
     *  then), -1 when the manifest does not say (an older one): a failure is then a kill, as it was. Reading both as 0
     *  counted any failure of a mutant of an unused column as a kill (review of 7061885). */
    static int firstUseLine(String[] manifestRow) {
        return manifestRow.length > 7 && manifestRow[7].matches("\\d+") ? Integer.parseInt(manifestRow[7]) : -1;
    }
}
