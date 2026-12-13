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
import static gauntlet.tools.gherkin.GherkinJson.*;
import static gauntlet.tools.gherkin.GherkinStreams.*;
import static gauntlet.tools.gherkin.GherkinSlowest.*;
import static gauntlet.tools.gherkin.GherkinShardRunner.*;
import static gauntlet.tools.gherkin.GherkinGlue.*;
import static gauntlet.tools.gherkin.GherkinVerdict.*;
import static gauntlet.tools.gherkin.GherkinCensus.*;
import static gauntlet.tools.gherkin.GherkinBytecode.*;
import static gauntlet.tools.gherkin.GherkinGlueImpact.*;

@SuppressWarnings("unused")
final class GherkinGenerator {
    private GherkinGenerator() {
    }

    static int generate(Path featuresDir, Path outDir, List<String> only, PrintStream out) throws IOException {
        return generate(featuresDir, outDir, only, null, null, 1, Path.of("."), null, out);
    }

    static int generate(Path featuresDir, Path outDir, List<String> only, Path glueImpactFile, PrintStream out)
            throws IOException {
        return generate(featuresDir, outDir, only, glueImpactFile, null, 1, Path.of("."), null, out);
    }

    static int generate(Path featuresDir, Path outDir, List<String> only, Path glueImpactFile, Path verifiedCacheFile,
                        PrintStream out) throws IOException {
        return generate(featuresDir, outDir, only, glueImpactFile, verifiedCacheFile, 1, Path.of("."), null, out);
    }

    static int generate(Path featuresDir, Path outDir, List<String> only, Path glueImpactFile, Path verifiedCacheFile,
                        int shards, PrintStream out) throws IOException {
        return generate(featuresDir, outDir, only, glueImpactFile, verifiedCacheFile, shards, Path.of("."), null, out);
    }

    static int generate(Path featuresDir, Path outDir, List<String> only, Path glueImpactFile, Path verifiedCacheFile,
                        int shards, Path root, Path allowlistFile, PrintStream out) throws IOException {
        return generate(featuresDir, outDir, only, glueImpactFile, verifiedCacheFile, shards, root, allowlistFile,
                null, null, out);
    }

    static int generate(Path featuresDir, Path outDir, List<String> only, Path glueImpactFile, Path verifiedCacheFile,
                        int shards, Path root, Path allowlistFile, Path featureTimingsFile, Path acceptanceMessages,
                        PrintStream out) throws IOException {
        if (shards < 1) {
            throw new IllegalArgumentException("--shards must be >= 1, got " + shards);
        }
        deleteRecursively(outDir);
        Files.createDirectories(outDir);
        if (!Files.isDirectory(featuresDir)) {
            out.println("GHERKIN ERROR features directory " + featuresDir + " does not exist - acceptance.features is"
                    + " misconfigured (the install creates it empty with a .gitkeep); gherkinMutation cannot run");
            return 1;
        }
        Path normRoot = (root == null ? Path.of(".") : root).toAbsolutePath().normalize();
        Path resolvedAllow = allowlistFile == null ? null
                : (allowlistFile.isAbsolute() ? allowlistFile : normRoot.resolve(allowlistFile));
        List<Allow> allows = readAllowlist(resolvedAllow);
        List<Path> files = new ArrayList<>();
        try (Stream<Path> s = Files.walk(featuresDir)) {
            files = s.filter(p -> p.toString().endsWith(".feature")).sorted().toList();
        }
        if (only != null) {
            // A listed path that names no feature file means the list lost its paths on the way (joined with commas,
            // "Скидка, рубли.feature" came apart into two names of nothing): mutating nothing would pass on nothing.
            List<String> unknown = new ArrayList<>();
            for (String listed : only) {
                boolean found = false;
                for (Path file : files) {
                    found = found || matchesAny(file, List.of(listed));
                }
                if (!found) {
                    unknown.add(listed);
                }
            }
            if (!unknown.isEmpty()) {
                out.println("GHERKIN ERROR the scope names no feature file under " + featuresDir + ": " + unknown);
                return 2;
            }
        }
        if (glueImpactFile != null) {
            only = GherkinGlueImpact.narrow(files, only, pathList(glueImpactFile), out);
        }
        List<FeaturePlan> mutatablePlans = new ArrayList<>();
        int inScope = 0;
        int unreadable = 0;
        int vacuous = 0;
        int vacuousAllowed = 0;
        for (Path file : files) {
            if (only != null && !matchesAny(file, only)) {
                continue;
            }
            byte[] rawBytes = Files.readAllBytes(file);
            List<String> lines = new ArrayList<>(Files.readAllLines(file, StandardCharsets.UTF_8));
            if (!lines.isEmpty() && lines.get(0).startsWith("\uFEFF")) {
                lines.set(0, lines.get(0).substring(1));   // UTF-8 byte order mark
            }
            if (lines.stream().map(GherkinParser::gherkinStrip).allMatch(l -> l.isEmpty() || l.startsWith("#"))) {
                continue;   // empty or comment-only feature file: valid for Cucumber, nothing to mutate
            }
            inScope++;
            FeatureDoc doc = parse(file, lines);
            if (doc.header == null) {
                unreadable++;
                out.println("GHERKIN ERROR " + file + ": no recognised Feature keyword (language '" + doc.language
                        + "'; supported: " + LANGUAGES.keySet() + " - add the keywords to GherkinMutator.LANGUAGES)");
                continue;
            }
            List<Mutant> probeMutants = new ArrayList<>();
            List<Control> probeControls = new ArrayList<>();
            collectMutants(doc, probeMutants, probeControls);
            Keywords kw = LANGUAGES.get(doc.language);
            String relFeature = relative(normRoot, file);
            for (Scenario sc : doc.scenarios) {
                if (stepCount(sc, kw) == 0) {
                    continue;                              // no steps of its own (empty or description-only): Cucumber
                                                           // executes nothing. Gherkin's PickleCompiler.compilePickleSteps
                                                           // returns an empty step list when the scenario has no steps,
                                                           // before prepending Background - so no step definition runs.
                }
                boolean checked = false;
                for (Mutant m : probeMutants) {
                    if (m.scenario() == sc) {
                        checked = true;
                        break;
                    }
                }
                if (!checked) {
                    if (allowed(relFeature, sc.line, "F3", allows)) {
                        vacuousAllowed++;
                    } else {
                        vacuous++;
                        out.println("GHERKIN VACUOUS " + file + ":" + sc.line + " scenario \"" + sc.name + "\" has no Examples"
                                + " value to mutate - gherkinMutation cannot check its step definitions");
                    }
                }
            }
            if (!probeMutants.isEmpty()) {
                mutatablePlans.add(new FeaturePlan(doc, tsv(doc.path), sha256Hex(rawBytes),
                        probeMutants.size(), probeControls.size()));
            }
        }
        Map<String, CachedFeature> cache = unreadable == 0 && vacuous == 0
                ? readVerifiedCache(verifiedCacheFile)
                : Map.of();
        List<FeaturePlan> cachedPlans = new ArrayList<>();
        List<FeaturePlan> emitPlans = new ArrayList<>();
        for (FeaturePlan plan : mutatablePlans) {
            CachedFeature hit = cache.get(plan.key());
            if (hit != null && hit.sha256().equals(plan.sha256())) {
                cachedPlans.add(plan);
            } else {
                emitPlans.add(plan);
            }
        }
        if (!cachedPlans.isEmpty() && emitPlans.isEmpty()) {
            int cachedMutants = cachedPlans.stream().mapToInt(FeaturePlan::mutants).sum();
            int cachedControls = cachedPlans.stream().mapToInt(FeaturePlan::controls).sum();
            Files.writeString(outDir.resolve("all-cached.tsv"),
                    cachedMutants + "\t" + cachedControls + "\n", StandardCharsets.UTF_8);
            Files.write(outDir.resolve("manifest.tsv"),
                    List.of("id\tfeature\tline\tscenario\tkey\toriginal\tmutated\tuses\toutline\tuses_kind"),
                    StandardCharsets.UTF_8);
            out.println("Gherkin mutation: verified cache matched all " + cachedPlans.size()
                    + " feature file(s) in scope (" + cachedMutants + " mutant(s) + " + cachedControls
                    + " control(s) already verified on current runtime) - 0 remaining"
                    + (vacuousAllowed > 0 ? "; " + vacuousAllowed + " vacuous scenario(s) accepted by F3" : ""));
            return 0;
        }
        if (!cachedPlans.isEmpty()) {
            int cachedMutants = cachedPlans.stream().mapToInt(FeaturePlan::mutants).sum();
            int cachedControls = cachedPlans.stream().mapToInt(FeaturePlan::controls).sum();
            out.println("Gherkin mutation: verified cache matched " + cachedPlans.size() + " of "
                    + mutatablePlans.size() + " feature file(s) in scope (" + cachedMutants + " mutant(s) + "
                    + cachedControls + " control(s) already verified on current runtime) - mutating "
                    + emitPlans.size() + " remaining");
        }
        int effectiveShards = emitPlans.isEmpty() ? 1 : Math.min(shards, emitPlans.size());
        Map<FeatureDoc, Path> shardDirOfDoc = new IdentityHashMap<>();
        int[] shardCounts = new int[effectiveShards];
        double[] shardLoads = new double[effectiveShards];
        String weightSource = "cold-start";
        if (effectiveShards > 1) {
            Path resolvedTimings = featureTimingsFile != null
                    ? featureTimingsFile
                    : defaultTimingsPath(outDir, normRoot);
            Map<String, FeatureTiming> timings = readFeatureTimings(resolvedTimings);
            Double[] histRates = new Double[emitPlans.size()];
            boolean usedHistory = false;
            boolean allHaveHistory = true;
            for (int i = 0; i < emitPlans.size(); i++) {
                histRates[i] = lookupHistoryRate(emitPlans.get(i), normRoot, timings);
                if (histRates[i] != null) {
                    usedHistory = true;
                } else {
                    allHaveHistory = false;
                }
            }
            double[] perScenarioRates = new double[emitPlans.size()];
            List<Double> knownRates = new ArrayList<>(emitPlans.size());
            boolean usedAcceptance = false;
            if (allHaveHistory) {
                for (int i = 0; i < emitPlans.size(); i++) {
                    perScenarioRates[i] = histRates[i];
                    knownRates.add(histRates[i]);
                }
            } else {
                AcceptanceTimings accTimings = AcceptanceTimings.load(acceptanceMessages, normRoot);
                Double[] accRates = new Double[emitPlans.size()];
                List<Double> scaleRatios = new ArrayList<>();
                for (int i = 0; i < emitPlans.size(); i++) {
                    accRates[i] = accTimings.avgSeconds(emitPlans.get(i), normRoot);
                    if (usedHistory && histRates[i] != null && histRates[i] > 0.0
                            && accRates[i] != null && accRates[i] > 0.0) {
                        scaleRatios.add(histRates[i] / accRates[i]);
                    }
                }
                double accScale = (usedHistory && !scaleRatios.isEmpty()) ? medianOf(scaleRatios) : 1.0;
                for (int i = 0; i < emitPlans.size(); i++) {
                    if (histRates[i] != null) {
                        perScenarioRates[i] = histRates[i];
                        knownRates.add(histRates[i]);
                    } else if (accRates[i] != null) {
                        double scaled = accRates[i] * accScale;
                        perScenarioRates[i] = scaled;
                        knownRates.add(scaled);
                        usedAcceptance = true;
                    } else {
                        perScenarioRates[i] = -1.0;
                    }
                }
            }
            if (usedHistory && usedAcceptance) {
                weightSource = "history+acceptance";
            } else if (usedHistory) {
                weightSource = "history";
            } else if (usedAcceptance) {
                weightSource = "acceptance";
            }
            double fallbackRate = knownRates.isEmpty() ? 1.0 : medianOf(knownRates);
            List<WeightedPlan> byWeight = new ArrayList<>(emitPlans.size());
            for (int i = 0; i < emitPlans.size(); i++) {
                FeaturePlan plan = emitPlans.get(i);
                double rate = perScenarioRates[i] > 0.0 ? perScenarioRates[i] : fallbackRate;
                byWeight.add(new WeightedPlan(plan, rate * (plan.mutants() + plan.controls())));
            }
            byWeight.sort((a, b) -> {
                int cmp = Double.compare(b.weight(), a.weight());
                if (cmp != 0) {
                    return cmp;
                }
                String ka = tsv(relative(normRoot, resolvePlanFile(a.plan().doc().path, normRoot)));
                String kb = tsv(relative(normRoot, resolvePlanFile(b.plan().doc().path, normRoot)));
                return ka.compareTo(kb);
            });
            List<String> shardNames = new ArrayList<>();
            for (int i = 0; i < effectiveShards; i++) {
                String shardName = "s" + (i + 1);
                shardNames.add(shardName);
                Files.createDirectories(outDir.resolve(shardName));
            }
            for (WeightedPlan wp : byWeight) {
                int lightest = 0;
                for (int i = 1; i < effectiveShards; i++) {
                    if (shardLoads[i] < shardLoads[lightest]) {
                        lightest = i;
                    }
                }
                shardLoads[lightest] += wp.weight();
                shardCounts[lightest] += wp.plan().mutants() + wp.plan().controls();
                shardDirOfDoc.put(wp.plan().doc(), outDir.resolve("s" + (lightest + 1)));
            }
            Files.write(outDir.resolve("shards.txt"), shardNames, StandardCharsets.UTF_8);
        } else {
            for (FeaturePlan plan : emitPlans) {
                shardDirOfDoc.put(plan.doc(), outDir);
            }
        }
        List<Mutant> mutants = new ArrayList<>();
        List<Control> controls = new ArrayList<>();
        List<String> featureDigests = new ArrayList<>();
        for (FeaturePlan plan : emitPlans) {
            collectMutants(plan.doc(), mutants, controls);
            featureDigests.add(String.join("\t", plan.key(), plan.sha256(),
                    String.valueOf(plan.mutants()), String.valueOf(plan.controls())));
        }
        List<String> manifest = new ArrayList<>();
        manifest.add("id\tfeature\tline\tscenario\tkey\toriginal\tmutated\tuses\toutline\tuses_kind");
        for (Mutant m : mutants) {
            List<String> text = render(m);
            Files.write(shardDirOfDoc.getOrDefault(m.feature(), outDir).resolve(m.id() + ".feature"),
                    text, StandardCharsets.UTF_8);
            FirstUse use = firstUseInfo(m, text);
            manifest.add(String.join("\t", m.id(), tsv(m.feature().path), String.valueOf(m.examples().rowLines.get(m.row())),
                    tsv(m.scenario().name), tsv(m.key()), tsv(m.original()), tsv(m.mutated()),
                    String.valueOf(use.line()), String.valueOf(m.scenario().line), use.kind()));
        }
        for (Control c : controls) {
            Files.write(shardDirOfDoc.getOrDefault(c.feature(), outDir).resolve(c.id() + ".feature"),
                    render(c), StandardCharsets.UTF_8);
            manifest.add(String.join("\t", c.id(), tsv(c.feature().path), String.valueOf(c.examples().rowLines.get(c.row())),
                    tsv(c.scenario().name), CONTROL_KEY, "", "", "", "", ""));
        }
        Files.write(outDir.resolve("manifest.tsv"), manifest, StandardCharsets.UTF_8);
        if (verifiedCacheFile != null) {
            Path pending = Path.of(verifiedCacheFile + ".pending");
            if (featureDigests.isEmpty()) {
                Files.deleteIfExists(pending);
            } else {
                if (pending.getParent() != null) {
                    Files.createDirectories(pending.getParent());
                }
                Files.write(pending, featureDigests, StandardCharsets.UTF_8);
            }
        }
        String shardNote = "";
        if (effectiveShards > 1) {
            List<String> parts = new ArrayList<>();
            for (int i = 0; i < effectiveShards; i++) {
                parts.add("s" + (i + 1) + "=" + shardCounts[i]);
            }
            shardNote = " (" + effectiveShards + " shards: " + String.join(", ", parts) + ") [weights: " + weightSource + "]";
        }
        out.println("Gherkin mutation: " + mutants.size() + " mutant(s) + " + controls.size() + " control(s) from "
                + (cachedPlans.isEmpty() ? inScope : emitPlans.size()) + " feature file(s) in scope -> " + outDir + shardNote
                + (vacuousAllowed > 0 ? "; " + vacuousAllowed + " vacuous scenario(s) accepted by F3" : ""));
        if (vacuous > 0) {
            out.println("  Every value a scenario depends on must be an Examples parameter (Scenario Outline), so that");
            out.println("  a hollow step definition shows up as a surviving mutant. The specifier rewrites the feature;");
            out.println("  the human approves it (or accepts a parameterless scenario in gauntlet/config/integrity-allowlist.txt");
            out.println("  with <feature path glob>[:<line>] F3).");
        }
        return unreadable == 0 && vacuous == 0 ? 0 : 1;
    }

    static Double lookupHistoryRate(FeaturePlan plan, Path normRoot, Map<String, FeatureTiming> timings) {
        if (timings.isEmpty()) {
            return null;
        }
        Path real = resolvePlanFile(plan.doc().path, normRoot);
        FeatureTiming ft = timings.get(tsv(relative(normRoot, real)));
        if (ft == null) {
            ft = timings.get(plan.key());
        }
        if (ft != null && Double.isFinite(ft.totalSeconds()) && ft.totalSeconds() > 0.0 && ft.runCount() > 0L) {
            double perScenario = ft.totalSeconds() / ft.runCount();
            if (Double.isFinite(perScenario) && perScenario > 0.0) {
                return perScenario;
            }
        }
        return null;
    }

    static void collectMutants(FeatureDoc doc, List<Mutant> mutants, List<Control> controls) {
        Keywords kw = LANGUAGES.get(doc.language);
        for (int s = 0; s < doc.scenarios.size(); s++) {
            Scenario sc = doc.scenarios.get(s);
            if (stepCount(sc, kw) == 0) {
                continue;   // no steps: Cucumber executes nothing, so mutating its Examples proves nothing
            }
            for (int e = 0; e < sc.examples.size(); e++) {
                Examples ex = sc.examples.get(e);
                if (ex.headerRaw == null) {
                    continue;
                }
                for (int r = 0; r < ex.rowsRaw.size(); r++) {
                    List<String> row = ex.rowsRaw.get(r);
                    int before = mutants.size();
                    for (int k = 0; k < ex.headerRaw.size() && k < row.size(); k++) {
                        String key = unescape(ex.headerRaw.get(k));
                        String original = unescape(row.get(k));
                        String seed = doc.path + "|" + s + "|" + e + "|" + r + "|" + key + "|" + original;
                        String mutated = mutate(original, new Random(seed.hashCode()));
                        if (!mutated.equals(original)) {
                            mutants.add(new Mutant("m" + (mutants.size() + 1), doc, sc, ex, r, k, key, original, mutated));
                        }
                    }
                    if (mutants.size() > before) {
                        // the same row, unchanged, judged in the same run: before every mutant and after them
                        int n = controls.size() / 2 + 1;
                        controls.add(new Control("c" + n, doc, sc, ex, r, false));
                        controls.add(new Control("z" + n, doc, sc, ex, r, true));
                    }
                }
            }
        }
    }

    record RenderedFeature(List<String> lines, String lineMapSpec) {
    }

    static List<String> render(Mutant m) {
        return renderWithLineMap(m).lines();
    }

    static RenderedFeature renderWithLineMap(Mutant m) {
        // the mutant's own column, not the first header with the same text: with a repeated header Cucumber
        // feeds the FIRST column to the steps, and mutating that one would "kill" a mutant of the dead column
        return render(m.feature(), m.scenario(), m.examples(), m.row(), "mutant " + m.id(), "MUTANT " + m.id(),
                " | " + m.key() + ": " + tsv(m.original()) + " -> " + tsv(m.mutated()), m.column(), m.mutated());
    }

    /** The control of a mutated row: exactly what a mutant of that row looks like, with no cell changed. */
    static List<String> render(Control c) {
        return renderWithLineMap(c).lines();
    }

    static RenderedFeature renderWithLineMap(Control c) {
        return render(c.feature(), c.scenario(), c.examples(), c.row(),
                "control " + c.id() + (c.after() ? " (runs after the mutants)" : ""), "CONTROL " + c.id(), "", -1, null);
    }

    /**
     * Line of the generated feature that holds the first step using the mutated column - in its text, its data
     * table or its doc string -, or 0 when no step uses it. Cucumber puts the line of the failing step into its
     * step frame; a step that failed on an earlier line failed for a reason the changed value cannot have caused.
     */
    static int firstUse(Mutant m, List<String> lines) {
        return firstUseInfo(m, lines).line();
    }

    static FirstUse firstUseInfo(Mutant m, List<String> lines) {
        Keywords kw = LANGUAGES.get(m.feature().language);
        StepKinds kinds = STEP_KINDS.get(m.feature().language);
        String outline = "  " + kw.outline().get(0) + ": MUTANT " + m.id() + " | ";
        String examplesHeader = kw.examples().get(0) + ":";
        String placeholder = "<" + m.key() + ">";
        int start = 0;
        while (start < lines.size() && !lines.get(start).startsWith(outline)) {
            start++;
        }
        int step = 0;
        String kind = null;
        String docString = null;
        for (int i = start + 1; i < lines.size(); i++) {
            String t = gherkinStrip(lines.get(i));
            if (docString != null) {
                if (t.startsWith(docString)) {
                    docString = null;
                }
            } else if (t.startsWith("\"\"\"") || t.startsWith("```")) {
                docString = t.substring(0, 3);
            } else if (t.startsWith(examplesHeader)) {
                break;
            } else if (isStepLine(t, kw)) {
                step = i + 1;
                String own = stepOwnKind(t, kinds);
                kind = own != null ? own : (kind != null ? kind : "context");
            }
            if (step > 0 && lines.get(i).contains(placeholder)) {
                return new FirstUse(step, kind);
            }
        }
        return new FirstUse(0, "");
    }

    static String stepOwnKind(String trimmed, StepKinds kinds) {
        if (kinds == null) {
            return null;
        }
        for (String s : kinds.context()) {
            if (trimmed.startsWith(s)) {
                return "context";
            }
        }
        for (String s : kinds.action()) {
            if (trimmed.startsWith(s)) {
                return "action";
            }
        }
        for (String s : kinds.outcome()) {
            if (trimmed.startsWith(s)) {
                return "outcome";
            }
        }
        return null;
    }

    /**
     * One generated feature: the scenario as a single-row Scenario Outline. {@code what} names it in the header
     * comment, {@code label} starts the feature and scenario titles (verdict finds the id there), {@code change}
     * is appended to the scenario title; {@code keyIndex < 0} leaves every cell of the row as written.
     */
    static RenderedFeature render(FeatureDoc doc, Scenario scenario, Examples ex, int rowIndex, String what, String label,
                                  String change, int keyIndex, String mutated) {
        Keywords kw = LANGUAGES.get(doc.language);
        List<String> lines = new ArrayList<>();
        List<String> lineMapPairs = new ArrayList<>();
        if (doc.languageLine != null) {
            lines.add(doc.languageLine);
        }
        // the path on one line: a line break in a file name would end the comment and start a line of Gherkin
        lines.add("# Gherkin " + what + " of " + tsv(doc.path) + " - generated, do not edit");
        lines.addAll(doc.tags);
        lines.add(featureKeyword(doc) + ": " + label + " | " + doc.name);
        appendMappedLines(lines, doc.background, doc.backgroundLines, lineMapPairs);
        Rule rule = scenario.rule;
        if (rule != null) {
            lines.addAll(rule.tags);
            lines.add(rule.header);
            appendMappedLines(lines, rule.background, rule.backgroundLines, lineMapPairs);
        }
        List<String> tags = new ArrayList<>(scenario.tags);
        tags.addAll(ex.tags);
        lines.addAll(tags);
        // Keep the Scenario Outline and its <placeholders> verbatim: Cucumber interpolates the Examples
        // values itself, exactly as in the original run. Flattening to a plain Scenario and re-escaping the
        // substituted values would distort every other column (a real newline in an address cell becomes a
        // literal \n in step text, failing an unrelated check and falsely "killing" this mutant). Only the
        // single target cell of the single target row changes; all other cells stay byte-for-byte as written.
        lines.add("  " + kw.outline().get(0) + ": " + label + " | " + scenario.name + change);
        lineMapPairs.add(lines.size() + ":" + scenario.line);
        appendMappedLines(lines, scenario.body, scenario.bodyLines, lineMapPairs);
        lines.add("    " + kw.examples().get(0) + ":");
        lineMapPairs.add(lines.size() + ":" + ex.line);
        lines.add("      | " + String.join(" | ", ex.headerRaw) + " |");
        List<String> row = new ArrayList<>(ex.rowsRaw.get(rowIndex));
        if (keyIndex >= 0 && keyIndex < row.size()) {
            row.set(keyIndex, escapeCell(mutated));
        }
        lines.add("      | " + String.join(" | ", row) + " |");
        lineMapPairs.add(lines.size() + ":" + ex.rowLines.get(rowIndex));
        return new RenderedFeature(lines, String.join(",", lineMapPairs));
    }

    static void appendMappedLines(List<String> out, List<String> srcLines, List<Integer> origLineNumbers,
                                  List<String> lineMapPairs) {
        for (int i = 0; i < srcLines.size(); i++) {
            out.add(srcLines.get(i));
            if (i < origLineNumbers.size()) {
                lineMapPairs.add(out.size() + ":" + origLineNumbers.get(i));
            }
        }
    }
}
