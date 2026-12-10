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
import static gauntlet.tools.gherkin.GherkinParser.*;
import static gauntlet.tools.gherkin.GherkinValues.*;
import static gauntlet.tools.gherkin.GherkinGenerator.*;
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
final class GherkinIo {
    private GherkinIo() {
    }

    static ShardPlan readShardPlan(Path mutantsDir, Map<String, String[]> mutants, Map<String, String[]> controls)
            throws IOException {
        if (mutantsDir == null) {
            return new ShardPlan(List.of(), Map.of());
        }
        Path shardsFile = mutantsDir.resolve("shards.txt");
        if (!Files.isRegularFile(shardsFile)) {
            return new ShardPlan(List.of(), Map.of());
        }
        List<String> declared = new ArrayList<>();
        for (String line : Files.readAllLines(shardsFile, StandardCharsets.UTF_8)) {
            String t = line.trim();
            if (!t.isEmpty()) {
                declared.add(t);
            }
        }
        Map<String, String> shardById = new HashMap<>();
        List<String> active = new ArrayList<>();
        for (String shard : declared) {
            Path dir = mutantsDir.resolve(shard);
            boolean hasAny = false;
            if (Files.isDirectory(dir)) {
                try (Stream<Path> s = Files.list(dir)) {
                    for (Path f : s.toList()) {
                        String name = f.getFileName().toString();
                        if (name.endsWith(".feature")) {
                            String id = name.substring(0, name.length() - ".feature".length());
                            if (mutants.containsKey(id) || controls.containsKey(id)) {
                                shardById.put(id, shard);
                                hasAny = true;
                            }
                        }
                    }
                }
            }
            if (hasAny) {
                active.add(shard);
            }
        }
        return new ShardPlan(active.isEmpty() ? declared : active, shardById);
    }

    static String sha256Hex(byte[] bytes) {
        MessageDigest md = GherkinBytecode.sha256();
        md.update(bytes);
        return GherkinBytecode.hex(md);
    }

    static Map<String, CachedFeature> readVerifiedCache(Path cacheFile) throws IOException {
        Map<String, CachedFeature> map = new LinkedHashMap<>();
        if (cacheFile == null || !Files.isRegularFile(cacheFile)) {
            return map;
        }
        for (String line : Files.readAllLines(cacheFile, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] p = line.split("\t", -1);
            if (p.length >= 4) {
                try {
                    map.put(p[0], new CachedFeature(p[1], Integer.parseInt(p[2]), Integer.parseInt(p[3])));
                } catch (NumberFormatException ignored) {
                    // ignore malformed entry
                }
            }
        }
        return map;
    }

    static void updateVerifiedCache(Path cacheFile, Path digestsFile, Set<String> failedFeatures) throws IOException {
        if (!Files.isRegularFile(digestsFile)) {
            return;
        }
        Map<String, CachedFeature> cache = readVerifiedCache(cacheFile);
        for (String line : Files.readAllLines(digestsFile, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            String[] p = line.split("\t", -1);
            if (p.length >= 4) {
                if (failedFeatures.contains(p[0])) {
                    cache.remove(p[0]);
                } else {
                    cache.put(p[0], new CachedFeature(p[1], Integer.parseInt(p[2]), Integer.parseInt(p[3])));
                }
            }
        }
        if (cacheFile.getParent() != null) {
            Files.createDirectories(cacheFile.getParent());
        }
        List<String> outLines = new ArrayList<>();
        for (Map.Entry<String, CachedFeature> e : cache.entrySet()) {
            CachedFeature v = e.getValue();
            outLines.add(String.join("\t", e.getKey(), v.sha256(),
                    String.valueOf(v.mutants()), String.valueOf(v.controls())));
        }
        Files.write(cacheFile, outLines, StandardCharsets.UTF_8);
    }

    static final String DEFAULT_FEATURE_TIMINGS = "build/gauntlet/gherkin-feature-timings.tsv";
    static final String DEFAULT_ACCEPTANCE_NDJSON = "build/cucumber-messages/acceptanceTest/jvm-1.ndjson";

    static Path defaultTimingsPath(Path mutantsDir) {
        if (mutantsDir != null) {
            Path norm = mutantsDir.toAbsolutePath().normalize();
            Path parent = norm.getParent();
            if (parent != null && "mutants".equals(String.valueOf(norm.getFileName()))
                    && "gherkin-mutation".equals(String.valueOf(parent.getFileName()))) {
                Path buildDir = parent.getParent();
                if (buildDir != null) {
                    return buildDir.resolve("gauntlet/gherkin-feature-timings.tsv");
                }
            }
        }
        return null;
    }

    static Path defaultTimingsPath(Path mutantsDir, Path normRoot) {
        Path fromMutants = defaultTimingsPath(mutantsDir);
        if (fromMutants != null) {
            return fromMutants;
        }
        return normRoot != null ? normRoot.resolve(DEFAULT_FEATURE_TIMINGS) : null;
    }

    static Path inferProjectRootFromTimings(Path timingsFile) {
        if (timingsFile == null) {
            return null;
        }
        Path norm = timingsFile.toAbsolutePath().normalize();
        Path gauntletDir = norm.getParent();
        Path buildDir = gauntletDir != null ? gauntletDir.getParent() : null;
        if (gauntletDir != null && buildDir != null
                && "gauntlet".equals(String.valueOf(gauntletDir.getFileName()))
                && "build".equals(String.valueOf(buildDir.getFileName()))) {
            return buildDir.getParent();
        }
        return null;
    }

    static String canonicalFeatureKey(String rawKey, Path projectRoot) {
        if (rawKey == null || rawKey.isBlank() || projectRoot == null) {
            return rawKey;
        }
        try {
            Path p = Path.of(rawKey);
            Path abs = p.isAbsolute() ? p.normalize() : p.toAbsolutePath().normalize();
            Path normProj = projectRoot.toAbsolutePath().normalize();
            if (abs.startsWith(normProj) && Files.exists(abs)) {
                return tsv(relative(normProj, abs));
            }
        } catch (RuntimeException ignored) {
        }
        return rawKey;
    }

    static Path resolvePlanFile(String docPath, Path normRoot) {
        Path raw = Path.of(docPath);
        if (raw.isAbsolute()) {
            return realPath(raw);
        }
        Path fromCwd = raw.toAbsolutePath().normalize();
        if (Files.isRegularFile(fromCwd)) {
            return realPath(fromCwd);
        }
        return realPath(normRoot.resolve(raw).normalize());
    }

    static double medianOf(List<Double> values) {
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int n = sorted.size();
        if (n == 0) {
            return 0.0;
        }
        return (n & 1) == 1 ? sorted.get(n / 2) : 0.5 * (sorted.get(n / 2 - 1) + sorted.get(n / 2));
    }

    static Map<String, FeatureTiming> readFeatureTimings(Path file) {
        Map<String, FeatureTiming> map = new LinkedHashMap<>();
        if (file == null || !Files.isRegularFile(file)) {
            return map;
        }
        try (InputStream in = Files.newInputStream(file);
             BufferedReader reader = new BufferedReader(new InputStreamReader(in,
                     StandardCharsets.UTF_8.newDecoder()
                             .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
                             .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE)))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] p = line.split("\t", -1);
                if (p.length < 3 || p[0].isBlank()) {
                    continue;
                }
                try {
                    double secs = Double.parseDouble(p[1].trim());
                    long runs = Long.parseLong(p[2].trim());
                    if (Double.isFinite(secs) && secs > 0.0 && runs > 0L) {
                        map.put(p[0], new FeatureTiming(secs, runs));
                    }
                } catch (NumberFormatException ignored) {
                    // fail-open on header or corrupt row
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // fail-open
        }
        return map;
    }

    static void updateFeatureTimings(Path file, List<MessageStream> streams, Map<String, String[]> manifest,
                                     Map<String, String[]> controls) {
        if (file == null || streams == null || streams.isEmpty()) {
            return;
        }
        Path projRoot = inferProjectRootFromTimings(file);
        Map<String, double[]> secsByFeature = new LinkedHashMap<>();
        Map<String, Long> runsByFeature = new LinkedHashMap<>();
        for (MessageStream stream : streams) {
            for (CaseRun run : stream.runs) {
                String id = generatedId(run.uri());
                if (id == null || run.finished() < 0 || run.started() < 0) {
                    continue;
                }
                String[] row = manifest.getOrDefault(id, controls.get(id));
                if (row == null || row.length < 2 || row[1].isBlank()) {
                    continue;
                }
                String fKey = canonicalFeatureKey(row[1], projRoot);
                double secs = Math.max(0L, caseDurationNanos(run)) / 1e9d;
                secsByFeature.computeIfAbsent(fKey, k -> new double[1])[0] += secs;
                runsByFeature.merge(fKey, 1L, Long::sum);
            }
        }
        Map<String, FeatureTiming> fresh = new LinkedHashMap<>();
        for (Map.Entry<String, double[]> e : secsByFeature.entrySet()) {
            double totalSecs = e.getValue()[0];
            long runs = runsByFeature.getOrDefault(e.getKey(), 0L);
            if (Double.isFinite(totalSecs) && totalSecs > 0.0 && runs > 0L) {
                fresh.put(e.getKey(), new FeatureTiming(totalSecs, runs));
            }
        }
        if (fresh.isEmpty()) {
            return;
        }
        try {
            Map<String, FeatureTiming> merged = new TreeMap<>(readFeatureTimings(file));
            merged.putAll(fresh);
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            List<String> outLines = new ArrayList<>();
            for (Map.Entry<String, FeatureTiming> e : merged.entrySet()) {
                FeatureTiming ft = e.getValue();
                String secsStr = BigDecimal.valueOf(ft.totalSeconds()).stripTrailingZeros().toPlainString();
                outLines.add(tsv(e.getKey()) + "\t" + secsStr + "\t" + ft.runCount());
            }
            Files.write(file, outLines, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException ignored) {
            // best-effort timing history: never fail the verdict on a read-only build directory
        }
    }

    static final class AcceptanceTimings {
        final Map<Path, Double> byRealPath = new HashMap<>();
        final Map<String, Double> byKey = new HashMap<>();

        private record Sample(Path real, Set<String> keys, double secs, boolean firstInJvm) {
        }

        static AcceptanceTimings load(Path acceptanceMessages, Path normRoot) {
            AcceptanceTimings result = new AcceptanceTimings();
            Path ndjson;
            if (acceptanceMessages == null) {
                Path candidate = normRoot.resolve(DEFAULT_ACCEPTANCE_NDJSON);
                ndjson = Files.isRegularFile(candidate) ? candidate : Path.of(DEFAULT_ACCEPTANCE_NDJSON);
            } else {
                ndjson = Files.isDirectory(acceptanceMessages)
                        ? acceptanceMessages.resolve("jvm-1.ndjson")
                        : acceptanceMessages;
            }
            if (!Files.isRegularFile(ndjson)) {
                return result;
            }
            try {
                MessageStream ms = readStream(ndjson);
                List<Sample> samples = new ArrayList<>();
                List<Double> postWarmupSecs = new ArrayList<>();
                for (CaseRun run : ms.runs) {
                    if (run.finished() < 0 || run.started() < 0) {
                        continue;
                    }
                    boolean isFirst = samples.isEmpty();
                    double secs = Math.max(0L, caseDurationNanos(run)) / 1e9d;
                    if (!isFirst && secs > 0.0) {
                        postWarmupSecs.add(secs);
                    }
                    Path real = featureFile(run.uri());
                    if (real == null && run.uri() != null && !run.uri().isBlank() && !run.uri().startsWith("file:")) {
                        try {
                            Path raw = Path.of(run.uri());
                            Path fromRoot = normRoot.resolve(raw).normalize();
                            Path fromCwd = raw.toAbsolutePath().normalize();
                            real = realPath(raw.isAbsolute() ? raw : (Files.isRegularFile(fromRoot) ? fromRoot : fromCwd));
                        } catch (RuntimeException ignored) {
                            real = null;
                        }
                    }
                    Set<String> keys = new LinkedHashSet<>();
                    if (run.uri() != null && !run.uri().isBlank()) {
                        keys.add(tsv(run.uri().replace('\\', '/')));
                        keys.add(displayUri(normRoot, run.uri()));
                    }
                    if (real != null) {
                        keys.add(tsv(relative(normRoot, real)));
                    }
                    keys.removeIf(String::isBlank);
                    samples.add(new Sample(real, keys, secs, isFirst));
                }
                double postWarmupMedian = medianOf(postWarmupSecs);
                Map<Path, List<Sample>> groupedReal = new LinkedHashMap<>();
                Map<String, List<Sample>> groupedKey = new LinkedHashMap<>();
                for (Sample s : samples) {
                    if (s.real() != null) {
                        groupedReal.computeIfAbsent(s.real(), k -> new ArrayList<>()).add(s);
                    }
                    for (String k : s.keys()) {
                        groupedKey.computeIfAbsent(k, x -> new ArrayList<>()).add(s);
                    }
                }
                for (Map.Entry<Path, List<Sample>> e : groupedReal.entrySet()) {
                    Double est = estimateSamples(e.getValue(), postWarmupMedian);
                    if (est != null) {
                        result.byRealPath.put(e.getKey(), est);
                    }
                }
                for (Map.Entry<String, List<Sample>> e : groupedKey.entrySet()) {
                    Double est = estimateSamples(e.getValue(), postWarmupMedian);
                    if (est != null) {
                        result.byKey.put(e.getKey(), est);
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // fail-open on cold start or malformed stream
            }
            return result;
        }

        private static Double estimateSamples(List<Sample> list, double postWarmupMedian) {
            if (list.isEmpty()) {
                return null;
            }
            List<Double> vals = new ArrayList<>(list.size());
            if (list.size() > 1) {
                for (Sample s : list) {
                    if (!s.firstInJvm() && s.secs() > 0.0 && Double.isFinite(s.secs())) {
                        vals.add(s.secs());
                    }
                }
            }
            if (vals.isEmpty()) {
                for (Sample s : list) {
                    if (s.secs() > 0.0 && Double.isFinite(s.secs())) {
                        double v = s.firstInJvm() && postWarmupMedian > 0.0
                                ? Math.min(s.secs(), 3.0 * postWarmupMedian)
                                : s.secs();
                        vals.add(v);
                    }
                }
            }
            if (vals.isEmpty()) {
                return null;
            }
            double med = medianOf(vals);
            return Double.isFinite(med) && med > 0.0 ? med : null;
        }

        Double avgSeconds(FeaturePlan plan, Path normRoot) {
            Path real = resolvePlanFile(plan.doc().path, normRoot);
            Double val = byRealPath.get(real);
            if (val == null) {
                val = byKey.get(tsv(relative(normRoot, real)));
            }
            if (val == null) {
                val = byKey.get(plan.key());
            }
            return val != null && Double.isFinite(val) && val > 0.0 ? val : null;
        }
    }

    static Path featureFile(String uri) {
        if (uri == null || !uri.startsWith("file:")) {
            return null;
        }
        try {
            return realPath(Path.of(URI.create(uri)));
        } catch (RuntimeException notAFile) {
            return null;
        }
    }

    static Path realPath(Path file) {
        try {
            return file.toRealPath();
        } catch (IOException | RuntimeException gone) {
            return file.toAbsolutePath().normalize();
        }
    }

    static String relative(Path root, Path file) {
        try {
            return root.toAbsolutePath().normalize().relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
        } catch (IllegalArgumentException otherRoot) {
            return file.toAbsolutePath().toString().replace('\\', '/');
        }
    }

    /**
     * One line of the integrity allowlist: a path glob relative to the project, an optional 1-based line, and a rule id,
     * read from the end as IntegrityCheck reads it - the rule id is the last token when it looks like one ([A-Z] and
     * digits) and the glob all before it, so a path may hold spaces; otherwise the first token and the second.
     */
    static List<Allow> readAllowlist(Path file) throws IOException {
        List<Allow> list = new ArrayList<>();
        if (file == null || !Files.isRegularFile(file)) {
            return list;
        }
        // lenient, as IntegrityCheck reads it: a stray byte in a comment must not drop the whole file
        for (String raw : new String(Files.readAllBytes(file), StandardCharsets.UTF_8).lines().toList()) {
            String line = raw.replaceAll("#.*$", "").trim();
            String[] parts = line.split("\\s+");
            if (!line.isEmpty() && parts.length >= 2) {
                String last = parts[parts.length - 1];
                boolean fromEnd = ALLOW_RULE.matcher(last).matches();
                String glob = fromEnd ? line.substring(0, line.length() - last.length()).trim() : parts[0];
                int allowLine = -1;
                Matcher lm = ALLOW_LINE_SUFFIX.matcher(glob);
                if (lm.matches()) {
                    glob = lm.group(1);
                    allowLine = Integer.parseInt(lm.group(2));
                }
                list.add(new Allow(FileSystems.getDefault().getPathMatcher("glob:" + glob), allowLine,
                        fromEnd ? last : parts[1]));
            }
        }
        return list;
    }

    static boolean allowed(String path, String ruleId, List<Allow> allows) {
        return allowed(path, -1, ruleId, allows);
    }

    static boolean allowed(String path, int line, String ruleId, List<Allow> allows) {
        for (Allow a : allows) {
            boolean lineOk = ruleId.equals("F4") ? (line > 0 && a.line() == line) : (a.line() < 0 || a.line() == line);
            if (a.ruleId().equals(ruleId) && lineOk && a.matcher().matches(Path.of(path))) {
                return true;
            }
        }
        return false;
    }

    static boolean matchesAny(Path file, List<String> only) {
        String p = file.toString().replace('\\', '/');
        for (String o : only) {
            String n = o.replace('\\', '/');
            if (p.equals(n) || p.endsWith("/" + n) || n.endsWith("/" + p) || n.endsWith(p)) {
                return true;
            }
        }
        return false;
    }

    /** The paths of a list file, each ended by a NUL character ({@code git diff --name-only -z}), exactly as written. */
    static List<String> pathList(Path file) throws IOException {
        List<String> list = new ArrayList<>();
        for (String path : Files.readString(file, StandardCharsets.UTF_8).split("\0")) {
            if (!path.isEmpty()) {
                list.add(path);
            }
        }
        return list;
    }

    /** One field of a line-based file: a tab, a line feed or a carriage return (in a file name too) ends nothing. */
    static String tsv(String s) {
        return s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList()) {
                Files.delete(p);
            }
        }
    }
}
