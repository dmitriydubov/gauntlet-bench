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
import static gauntlet.tools.gherkin.GherkinVerdict.*;
import static gauntlet.tools.gherkin.GherkinBytecode.*;
import static gauntlet.tools.gherkin.GherkinGlueImpact.*;

@SuppressWarnings("unused")
final class GherkinCensus {
    private GherkinCensus() {
    }

    /** Cucumber reports undefined steps as aborted, which Gradle shows as skipped - not as failed. */
    static int noSkipped(Path resultsDir, Path featuresDir, Census census, PrintStream out) throws IOException {
        return noSkipped(resultsDir, featuresDir, census, 10, out);
    }

    static int noSkipped(Path resultsDir, Path featuresDir, Census census, int slowTop, PrintStream out) throws IOException {
        if (featuresDir != null) {
            if (!Files.isDirectory(featuresDir)) {
                out.println("Acceptance: FAILED - features directory " + featuresDir + " does not exist - acceptance.features"
                        + " is misconfigured (the install creates it empty with a .gitkeep); a missing dir is not an empty run");
                return 1;
            }
            if (!hasFeatureFiles(featuresDir)) {
                out.println("Acceptance: no feature files in " + featuresDir + " - nothing to check (older results ignored)");
                return 0;
            }
        }
        List<String> skipped = new ArrayList<>();
        int total = 0;
        for (Element tc : testcases(resultsDir)) {
            total++;
            for (Node n = tc.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (n instanceof Element e && e.getTagName().equals("skipped")) {
                    skipped.add("ACCEPTANCE SKIPPED " + tc.getAttribute("classname") + " > " + tc.getAttribute("name"));
                }
            }
        }
        if (total == 0 && featuresDir != null) {
            out.println("Acceptance: FAILED - feature files exist in " + featuresDir + ", but no scenario ran (no results in "
                    + resultsDir + "). An empty run proves nothing: check cucumber.features, the glue and the engine.");
            return 1;
        }
        List<String> notRun = new ArrayList<>();
        List<MessageStream> streams = new ArrayList<>();
        String counted = census.messages() == null || featuresDir == null
                ? null
                : census(featuresDir, census, notRun, streams);
        if (counted == null && slowTop > 0 && census.messages() != null && Files.exists(census.messages()) && notRun.isEmpty()) {
            List<String> ignored = new ArrayList<>();
            streams.addAll(readStreams(census.messages(), "", ignored));
        }
        skipped.forEach(out::println);
        notRun.forEach(out::println);
        if (counted != null) {
            out.println(counted);
        }
        formatSlowAcceptance(streams, census.root(), slowTop).forEach(out::println);
        if (skipped.isEmpty() && notRun.isEmpty()) {
            out.println("Acceptance: " + total + " scenario(s), none skipped - OK");
            return 0;
        }
        if (!skipped.isEmpty()) {
            out.println("Acceptance: FAILED - " + skipped.size() + " scenario(s) skipped. Cucumber reports undefined or");
            out.println("  pending steps as skipped, so they would otherwise pass silently. Implement the missing step");
            out.println("  definitions (run with -Dcucumber.plugin=pretty to see the snippets).");
        }
        if (notRun.stream().anyMatch(line -> line.startsWith("ACCEPTANCE F2 "))) {
            out.println("Acceptance: FAILED - scenarios the feature files define did not run (finding F2). Something left them");
            out.println("  out of the acceptance run: a tag or name filter (cucumber.filter.tags/name in junit-platform.properties");
            out.println("  or as -D, includeTags/excludeTags of the test platform), a filter of the task, a narrower");
            out.println("  cucumber.features. Remove it. Only the human can accept one that must stay, per feature file, in");
            out.println("  gauntlet/config/integrity-allowlist.txt: <feature file path glob> F2.");
        }
        if (notRun.stream().anyMatch(line -> line.startsWith("ACCEPTANCE ERROR "))) {
            out.println("Acceptance: FAILED - which scenarios ran is unknown without Cucumber's message stream of this run.");
        }
        return 1;
    }

    /** Where acceptanceCheck learns what the acceptance run ran, and who may accept a scenario that did not run:
     *  {@code messages} = Cucumber's message stream of the run (null: no census), {@code root} = the directory the

    static String census(Path featuresDir, Census census, List<String> notRun) throws IOException {
        return census(featuresDir, census, notRun, new ArrayList<>());
    }

    /**
     * The census of an acceptance run: every scenario the feature files define must have run. Defined is what Cucumber
     * compiles a feature file into - a Scenario is one, a Scenario Outline one per Examples row (none without rows), in
     * Rules too, a Background none -, by this tool's own reading of every feature file under {@code featuresDir} and
     * by the pickles Cucumber's message stream lists for the files the run loaded: a filter of tags, of names or of the
     * test platform drops pickles of a file Cucumber parsed, a narrower cucumber.features never loads the file at all.
     * Ran is a test case that started and finished in a stream of the run. A defined scenario that did not run is
     * finding F2 of its feature file, unless the allowlist accepts that file for F2. Adds the findings - or, when a
     * stream is missing or cannot be read, that problem - to {@code notRun}; returns the census line (null without one).
     */
    static String census(Path featuresDir, Census census, List<String> notRun, List<MessageStream> streamsOut) throws IOException {
        List<String> problems = new ArrayList<>();
        List<MessageStream> streams = readStreams(census.messages(), "ACCEPTANCE ERROR ", problems);
        if (!problems.isEmpty()) {
            notRun.addAll(problems);
            return null;
        }
        streamsOut.addAll(streams);
        Map<Path, Map<Integer, String>> compiled = new HashMap<>();      // feature file -> line -> name, by Cucumber
        Map<Path, Set<Integer>> ran = new HashMap<>();
        for (MessageStream stream : streams) {
            for (Map.Entry<String, Map<Integer, String>> e : stream.pickles.entrySet()) {
                Path file = featureFile(e.getKey());
                if (file != null) {
                    compiled.computeIfAbsent(file, k -> new TreeMap<>()).putAll(e.getValue());
                }
            }
            for (CaseRun run : stream.runs) {
                Path file = featureFile(run.uri());
                if (file != null && run.finished() >= 0) {
                    ran.computeIfAbsent(file, k -> new HashSet<>()).add(run.line());
                }
            }
        }
        List<Allow> allows = readAllowlist(census.allowlist());
        List<Path> files;
        try (Stream<Path> s = Files.walk(featuresDir)) {
            files = s.filter(p -> p.toString().endsWith(".feature") && Files.isRegularFile(p)).sorted().toList();
        }
        int defined = 0;
        int done = 0;
        int counted = 0;
        int accepted = 0;
        for (Path file : files) {
            if (!hasGherkin(file)) {
                continue;
            }
            counted++;
            Path key = realPath(file);
            Map<Integer, String> own = scenarios(file);
            Map<Integer, String> scenarios = new TreeMap<>(own == null ? Map.of() : own);
            scenarios.putAll(compiled.getOrDefault(key, Map.of()));     // Cucumber's own names
            Set<Integer> fileRan = ran.getOrDefault(key, Set.of());
            List<Map.Entry<Integer, String>> missing = scenarios.entrySet().stream()
                    .filter(e -> !fileRan.contains(e.getKey())).toList();
            defined += scenarios.size();
            done += scenarios.size() - missing.size();
            boolean unknown = own == null && !compiled.containsKey(key);  // neither this tool nor Cucumber read it
            if (missing.isEmpty() && !unknown) {
                continue;
            }
            String rel = relative(census.root(), file);
            if (allowed(rel, "F2", allows)) {
                accepted += missing.size();
                continue;
            }
            // Cucumber lists nothing of a file without scenarios either: a German draft with only a Funktionalität
            notRun.add("ACCEPTANCE F2 " + rel + "  " + (unknown ? "Cucumber listed no scenario of it (it did not load"
                    + " the file, or the file defines none), and its language is not one GherkinMutator reads: which"
                    + " scenarios it defines is unknown"
                    : (scenarios.size() - missing.size()) + " of " + scenarios.size() + " scenario(s) ran"
                    + (compiled.containsKey(key) ? "" : " - Cucumber did not load the file")));
            for (int i = 0; i < missing.size() && i < 20; i++) {
                notRun.add("ACCEPTANCE F2 " + rel + ":" + missing.get(i).getKey() + "  did not run  |  "
                        + missing.get(i).getValue());
            }
            if (missing.size() > 20) {
                notRun.add("ACCEPTANCE F2 " + rel + "  ... and " + (missing.size() - 20) + " more");
            }
        }
        return "Acceptance census: " + done + " of " + defined + " scenario(s) in " + counted + " feature file(s) ran"
                + (accepted > 0 ? "; " + accepted + " did not run, accepted by the integrity allowlist (F2)" : "");
    }
}
