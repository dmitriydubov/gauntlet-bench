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
import static gauntlet.tools.gherkin.GherkinCensus.*;
import static gauntlet.tools.gherkin.GherkinBytecode.*;
import static gauntlet.tools.gherkin.GherkinGlueImpact.*;

@SuppressWarnings("unused")
public final class GherkinCli {
    private GherkinCli() {
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 0) {
            err.println("usage: java GherkinMutator.java generate|verdict [options]");
            return 2;
        }
        Map<String, String> opts = new LinkedHashMap<>();
        List<String> glue = new ArrayList<>();
        for (int i = 1; i + 1 < args.length; i += 2) {
            if (args[i].equals("--glue")) {
                glue.add(args[i + 1]);          // one classpath entry per --glue: a separator could be part of its path
            } else {
                opts.put(args[i], args[i + 1]);
            }
        }
        try {
            return switch (args[0]) {
                case "generate" -> generate(Path.of(opts.getOrDefault("--features", "src/acceptanceTest/resources/features")),
                        Path.of(opts.getOrDefault("--out", "build/gherkin-mutation/mutants")),
                        opts.containsKey("--only-file") ? pathList(Path.of(opts.get("--only-file"))) : null,
                        optionalPath(opts, "--glue-impact"), optionalPath(opts, "--verified-cache"),
                        parseOptionInt(opts, "--shards", 1, 1),
                        Path.of(opts.getOrDefault("--root", ".")), optionalPath(opts, "--allowlist"),
                        optionalPath(opts, "--feature-timings"), optionalPath(opts, "--acceptance-messages"), out);
                case "verdict" -> verdict(Path.of(opts.getOrDefault("--mutants", "build/gherkin-mutation/mutants")),
                        Path.of(opts.getOrDefault("--results", "build/gherkin-mutation/results")),
                        glue(glue, opts.get("--glue-file")), optionalPath(opts, "--messages"),
                        optionalPath(opts, "--verified-cache"), parseOptionInt(opts, "--slow-top", 10, 0),
                        optionalPath(opts, "--feature-timings"),
                        Path.of(opts.getOrDefault("--root", ".")), optionalPath(opts, "--allowlist"), out);
                case "no-skipped" -> noSkipped(Path.of(opts.getOrDefault("--results", "build/test-results/acceptanceTest")),
                        optionalPath(opts, "--features"), new Census(optionalPath(opts, "--messages"),
                                Path.of(opts.getOrDefault("--root", ".")), optionalPath(opts, "--allowlist")),
                        parseOptionInt(opts, "--slow-top", 10, 0), out);
                case "run-shard" -> runShard(opts.getOrDefault("--shard", "s1"),
                        Path.of(Objects.requireNonNull(opts.get("--xml"), "--xml is required for run-shard")));
                default -> {
                    err.println("GherkinMutator: unknown command " + args[0]);
                    yield 2;
                }
            };
        } catch (IOException | RuntimeException e) {
            err.println("GherkinMutator: " + e);
            return 2;
        }
    }

    static Path optionalPath(Map<String, String> opts, String option) {
        return opts.containsKey(option) ? Path.of(opts.get(option)) : null;
    }

    static int parseOptionInt(Map<String, String> opts, String option, int defaultValue, int minValue) {
        String raw = opts.get(option);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(raw.trim());
        } catch (NumberFormatException bad) {
            throw new IllegalArgumentException(option + " '" + raw + "' must be an integer >= " + minValue, bad);
        }
        if (parsed < minValue) {
            throw new IllegalArgumentException(option + " '" + raw + "' must be >= " + minValue);
        }
        return parsed;
    }
}
