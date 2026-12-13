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
import static gauntlet.tools.gherkin.GherkinShardRunner.*;
import static gauntlet.tools.gherkin.GherkinGlue.*;
import static gauntlet.tools.gherkin.GherkinVerdict.*;
import static gauntlet.tools.gherkin.GherkinCensus.*;
import static gauntlet.tools.gherkin.GherkinBytecode.*;
import static gauntlet.tools.gherkin.GherkinGlueImpact.*;

@SuppressWarnings("unused")
final class GherkinSlowest {
    private GherkinSlowest() {
    }

    // ---------------------------------------------------------------- slowest top-N from Cucumber NDJSON

    record TimedStepEntry(String feature, int stepLine, String status, String text, String context, long durationNanos) {
    }

    static String displayUri(Path root, String uri) {
        Path file = featureFile(uri);
        if (file != null && root != null) {
            return relative(root, file);
        }
        return uri == null ? "" : tsv(uri);
    }

    static long caseDurationNanos(CaseRun run) {
        long wall = Math.max(0L, run.finished() - run.started());
        long stepSum = 0L;
        for (StepRun st : run.steps()) {
            stepSum += Math.max(0L, st.durationNanos());
        }
        return Math.max(wall, stepSum);
    }

    static List<String> formatSlowAcceptance(List<MessageStream> streams, Path root, int slowTop) {
        if (slowTop <= 0 || streams.isEmpty()) {
            return List.of();
        }
        List<CaseRun> completed = new ArrayList<>();
        List<TimedStepEntry> steps = new ArrayList<>();
        for (MessageStream stream : streams) {
            for (CaseRun run : stream.runs) {
                if (run.finished() >= 0 && run.started() >= 0) {
                    completed.add(run);
                    String feat = displayUri(root, run.uri());
                    String ctx = "\"" + tsv(run.name()) + "\"" + (run.line() > 0 ? ":" + run.line() : "");
                    for (StepRun st : run.steps()) {
                        steps.add(new TimedStepEntry(feat, st.line(), st.status(), st.text(), ctx, st.durationNanos()));
                    }
                }
            }
        }
        if (completed.isEmpty()) {
            return List.of();
        }
        completed.sort((a, b) -> {
            int cmp = Long.compare(caseDurationNanos(b), caseDurationNanos(a));
            return cmp != 0 ? cmp : Integer.compare(a.line(), b.line());
        });
        List<String> out = new ArrayList<>();
        int scLimit = Math.min(slowTop, completed.size());
        out.add("Acceptance slowest scenario(s) (top " + scLimit + " of " + completed.size() + "):");
        for (int i = 0; i < scLimit; i++) {
            CaseRun run = completed.get(i);
            String feat = displayUri(root, run.uri());
            String loc = feat + (run.line() > 0 ? ":" + run.line() : "");
            StepRun slowest = slowestStepOf(run.steps());
            String stepSuffix = slowest == null ? ""
                    : " | step" + (slowest.line() > 0 ? " :" + slowest.line() : "")
                    + " [" + slowest.status() + " " + slowMillis(slowest.durationNanos()) + " ms] " + tsv(slowest.text());
            out.add("  " + slowMillis(caseDurationNanos(run)) + " ms  " + loc + " \"" + tsv(run.name()) + "\"" + stepSuffix);
        }
        if (!steps.isEmpty()) {
            steps.sort((a, b) -> Long.compare(b.durationNanos(), a.durationNanos()));
            int stLimit = Math.min(slowTop, steps.size());
            out.add("Acceptance slowest step(s) (top " + stLimit + " of " + steps.size() + "):");
            for (int i = 0; i < stLimit; i++) {
                TimedStepEntry s = steps.get(i);
                String loc = s.feature() + (s.stepLine() > 0 ? ":" + s.stepLine() : "");
                out.add("  " + slowMillis(s.durationNanos()) + " ms  " + loc + " [" + s.status() + "] "
                        + tsv(s.text()) + " (" + s.context() + ")");
            }
        }
        return out;
    }

    static List<String> formatSlowMutants(List<MessageStream> streams, Map<String, String[]> manifest,
                                          Map<String, String[]> controls, int slowTop) {
        return formatSlowMutants(streams, manifest, controls, null, slowTop);
    }

    static List<String> formatSlowMutants(List<MessageStream> streams, Map<String, String[]> manifest,
                                          Map<String, String[]> controls, Path mutantsDir, int slowTop) {
        if (slowTop <= 0 || streams.isEmpty()) {
            return List.of();
        }
        Map<String, FeatureDoc> parsedDocs = new HashMap<>();
        Map<String, Map<Integer, Integer>> rowMaps = new HashMap<>();
        List<CaseRun> completed = new ArrayList<>();
        List<TimedStepEntry> steps = new ArrayList<>();
        for (MessageStream stream : streams) {
            for (CaseRun run : stream.runs) {
                String id = generatedId(run.uri());
                if (id == null || run.finished() < 0 || run.started() < 0) {
                    continue;
                }
                String[] row = manifest.getOrDefault(id, controls.get(id));
                if (row == null) {
                    continue;
                }
                completed.add(run);
                Map<Integer, Integer> lineMap = sourceLineMap(row, parsedDocs, rowMaps);
                String mutInfo = manifest.containsKey(id)
                        ? id + " " + row[4] + ": " + row[5] + " -> " + row[6]
                        : id + " (control)";
                for (StepRun st : run.steps()) {
                    int origLine = st.line() > 0 ? lineMap.getOrDefault(st.line(), st.line()) : st.line();
                    steps.add(new TimedStepEntry(row[1], origLine, st.status(), st.text(),
                            "\"" + row[3] + "\":" + row[2] + " | " + mutInfo, st.durationNanos()));
                }
            }
        }
        if (completed.isEmpty()) {
            return List.of();
        }
        completed.sort((a, b) -> Long.compare(caseDurationNanos(b), caseDurationNanos(a)));
        List<String> out = new ArrayList<>();
        int scLimit = Math.min(slowTop, completed.size());
        out.add("Gherkin mutation slowest scenario(s) (top " + scLimit + " of " + completed.size() + "):");
        for (int i = 0; i < scLimit; i++) {
            CaseRun run = completed.get(i);
            String id = generatedId(run.uri());
            String[] row = manifest.getOrDefault(id, controls.get(id));
            Map<Integer, Integer> lineMap = sourceLineMap(row, parsedDocs, rowMaps);
            String desc = manifest.containsKey(id)
                    ? row[1] + ":" + row[2] + " \"" + row[3] + "\" " + row[4] + ": " + row[5] + " -> " + row[6]
                    : row[1] + ":" + row[2] + " \"" + row[3] + "\" (control)";
            StepRun slowest = slowestStepOf(run.steps());
            int slowestOrigLine = slowest != null && slowest.line() > 0
                    ? lineMap.getOrDefault(slowest.line(), slowest.line())
                    : (slowest != null ? slowest.line() : -1);
            int failOrigLine = run.stepFailure() != null && run.stepFailure().line() > 0
                    ? lineMap.getOrDefault(run.stepFailure().line(), run.stepFailure().line())
                    : -1;
            String stepSuffix = slowest != null
                    ? " | step" + (slowestOrigLine > 0 ? " :" + slowestOrigLine : "")
                    + " [" + slowest.status() + " " + slowMillis(slowest.durationNanos()) + " ms] " + tsv(slowest.text())
                    : failOrigLine > 0
                    ? " | failed at line " + failOrigLine
                    : "";
            out.add("  " + slowMillis(caseDurationNanos(run)) + " ms  " + id + "  " + desc + stepSuffix);
        }
        if (!steps.isEmpty()) {
            steps.sort((a, b) -> Long.compare(b.durationNanos(), a.durationNanos()));
            int stLimit = Math.min(slowTop, steps.size());
            out.add("Gherkin mutation slowest step(s) (top " + stLimit + " of " + steps.size() + "):");
            for (int i = 0; i < stLimit; i++) {
                TimedStepEntry s = steps.get(i);
                String loc = s.feature() + (s.stepLine() > 0 ? ":" + s.stepLine() : "");
                out.add("  " + slowMillis(s.durationNanos()) + " ms  " + loc + " [" + s.status() + "] "
                        + tsv(s.text()) + " (" + s.context() + ")");
            }
        }
        return out;
    }

    static Map<Integer, Integer> sourceLineMap(String[] row, Map<String, FeatureDoc> parsedDocs,
                                               Map<String, Map<Integer, Integer>> rowMaps) {
        return sourceLineMap(row, null, parsedDocs, rowMaps);
    }

    static Map<Integer, Integer> sourceLineMap(String[] row, Path root, Map<String, FeatureDoc> parsedDocs,
                                               Map<String, Map<Integer, Integer>> rowMaps) {
        if (row == null || row.length < 3) {
            return Map.of();
        }
        String cacheKey = row[1] + ":" + row[2];
        Map<Integer, Integer> cached = rowMaps.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        Map<Integer, Integer> map = new HashMap<>();
        try {
            int rowLine = Integer.parseInt(row[2]);
            FeatureDoc doc = parsedDocs.get(row[1]);
            if (doc == null && !parsedDocs.containsKey(row[1])) {
                Path src = Path.of(row[1]);
                if (!Files.isRegularFile(src) && root != null && !src.isAbsolute()) {
                    src = root.resolve(src);
                }
                if (Files.isRegularFile(src)) {
                    List<String> lines = new ArrayList<>(Files.readAllLines(src, StandardCharsets.UTF_8));
                    if (!lines.isEmpty() && lines.get(0).startsWith("\uFEFF")) {
                        lines.set(0, lines.get(0).substring(1));
                    }
                    doc = parse(src, lines);
                }
                parsedDocs.put(row[1], doc);
            }
            if (doc != null && doc.header != null && LANGUAGES.containsKey(doc.language)) {
                outer:
                for (Scenario sc : doc.scenarios) {
                    for (Examples ex : sc.examples) {
                        for (int r = 0; r < ex.rowLines.size(); r++) {
                            if (ex.rowLines.get(r) == rowLine) {
                                RenderedFeature rf = render(doc, sc, ex, r, "control c1", "CONTROL c1", "", -1, null);
                                for (String pair : rf.lineMapSpec().split(",")) {
                                    int colon = pair.indexOf(':');
                                    if (colon > 0 && colon + 1 < pair.length()) {
                                        map.put(Integer.parseInt(pair.substring(0, colon)),
                                                Integer.parseInt(pair.substring(colon + 1)));
                                    }
                                }
                                break outer;
                            }
                        }
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // fallback to identity line numbers
        }
        rowMaps.put(cacheKey, map);
        return map;
    }

    static StepRun slowestStepOf(List<StepRun> steps) {
        StepRun best = null;
        for (StepRun st : steps) {
            if (best == null || st.durationNanos() > best.durationNanos()) {
                best = st;
            }
        }
        return best;
    }
}
