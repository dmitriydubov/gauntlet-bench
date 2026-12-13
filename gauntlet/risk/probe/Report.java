package gauntlet.risk.probe;

import gauntlet.risk.probe.Endpoints.Endpoint;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * What the probe found: findings by risk class (red), the endpoints it did not reach the write of, the owner's
 * exclusions and the error handler's answers. The kit's Gradle task prints probes.txt; probes.md is for the PR. In a
 * run over all the code a finding the owner's baseline names (gauntlet/config/risk-baseline.txt) is the old code's debt:
 * listed, not red; risk-debt.txt carries every finding for risk_map.py --baseline.
 */
final class Report {
    private static final String HANDLER = "error handler";

    /**
     * A red outcome: the class of gauntlet/risks.md, where, which input, what came back - and the unit of the probe the
     * owner's baseline names: an endpoint's method and path, or "handler" and the controller's class.
     */
    record Finding(String riskClass, String where, String input, String outcome, String unit) {
        /** The finding as the baseline names it: the class and the unit of the probe. */
        String entry() {
            return riskClass + " " + unit;
        }

        /** The finding as a line of risk-debt.txt: the fields of its entry separated by a tab. */
        String debtLine() {
            return riskClass + "\t" + unit.replaceFirst(" ", "\t");
        }
    }

    private final List<Finding> findings = new ArrayList<>();
    private final Map<String, String> baseline = new TreeMap<>();
    private String baselineFile;
    private String baselineCommand;
    private final Set<String> endpoints = new TreeSet<>();
    private final Map<String, String> unreached = new LinkedHashMap<>();
    private final Map<String, String> unmet = new LinkedHashMap<>();
    private final Map<String, String> excluded = new LinkedHashMap<>();
    private final Set<String> excludedRoutes = new TreeSet<>();
    private final Set<String> excludedHandlers = new TreeSet<>();
    private final Set<String> handlerExceptions = new LinkedHashSet<>();
    private final Set<String> handlerControllers = new TreeSet<>();
    private String handlerSkipped;
    private int requests;

    void request(String endpoint) {
        endpoints.add(endpoint);
        requests++;
    }

    /** A finding of an endpoint: the output names it with the conditions of its mapping, the baseline by its route. */
    void finding(String riskClass, Endpoint endpoint, String input, String outcome) {
        findings.add(new Finding(riskClass, endpoint.label(), input, outcome, endpoint.route()));
    }

    void unreached(String endpoint, int status) {
        unreached.put(endpoint, String.valueOf(status));
    }

    /** An endpoint the probe sends nothing to: its request cannot meet a condition of the mapping, for the reason. */
    void unmet(String endpoint, String reason) {
        unmet.put(endpoint, reason);
    }

    void excluded(Endpoint endpoint, String reason) {
        excluded.put(endpoint.label(), reason);
        excludedRoutes.add(endpoint.route());
    }

    void handlerExcluded(String controller) {
        excludedHandlers.add("handler " + controller);
    }

    /**
     * The answer of a controller's error handler to one exception of the handler probe: null when it passes, otherwise
     * the finding. The baseline names the controller: one entry for the three exceptions of its probe.
     */
    void handler(String controller, String exception, String verdict) {
        handlerExceptions.add(exception);
        handlerControllers.add(controller);
        if (verdict != null) {
            findings.add(new Finding("risk-infra-errors", HANDLER + " " + controller, exception, verdict,
                    "handler " + controller));
        }
    }

    /**
     * The riskProbes entries of the owner's baseline, {entry, line} each, and the owner's command that drops closed or
     * gone entries; the map gives them at scope=all only.
     */
    void baseline(String file, String command, Collection<?> entries) {
        baselineFile = file;
        baselineCommand = command;
        for (Object item : entries) {
            Map<?, ?> entry = (Map<?, ?>) item;
            baseline.putIfAbsent(String.valueOf(entry.get("entry")), file + ":" + entry.get("line"));
        }
    }

    void handlerSkipped(String reason) {
        handlerSkipped = reason;
    }

    boolean failed() {
        return !outside().isEmpty();
    }

    private List<Finding> outside() {
        return findings.stream().filter(f -> !baseline.containsKey(f.entry())).toList();
    }

    String headline(String where) {
        return "riskProbes: FAILED - " + outside().size() + " finding(s) in " + endpoints.size() + " endpoint(s), "
                + requests + " request(s)" + (baselineFile == null ? "" : ", outside the baseline " + baselineFile)
                + " (" + where + ")";
    }

    /** The lines the build prints. */
    List<String> lines(String where, long budget, boolean fixtures) {
        List<String> lines = new ArrayList<>();
        if (failed()) {
            lines.add(headline(where) + ":");
            for (Finding f : outside()) {
                lines.add("  " + described(f));
            }
        } else if (findings.isEmpty()) {
            lines.add("riskProbes: OK - " + endpoints.size() + " endpoint(s), " + requests + " request(s), none 5xx, each "
                    + "within " + budget + " ms; error handler: " + handlerSummary() + " (" + where + ")");
        } else {
            lines.add("riskProbes: OK - " + endpoints.size() + " endpoint(s), " + requests + " request(s); "
                    + findings.size() + " finding(s), each in the baseline " + baselineFile + " (" + where + ")");
        }
        if (baselineFile != null) {
            lines.addAll(baselineLines());
        }
        if (!unreached.isEmpty()) {
            lines.add("riskProbes: the probe did not reach the write (4xx on the correct request): "
                    + join(unreached) + " - query parameters get neutral values" + (fixtures ? ""
                    : ", RiskProbeFixtures gives path variables and a correct body (gauntlet/risks.md, \"Пробы\")"));
        }
        if (!unmet.isEmpty()) {
            lines.add("riskProbes: not probed - the request cannot meet a condition of the mapping: " + join(unmet));
        }
        if (!excluded.isEmpty()) {
            lines.add("riskProbes: excluded by the owner (risk.probe.exclude): " + join(excluded));
        }
        lines.add("riskProbes: " + (fixtures ? "RiskProbeFixtures in use" : "no RiskProbeFixtures - path variables get a "
                + "random UUID, the body neutral values; the duplicate probe is skipped"));
        return lines;
    }

    /** The size of the baseline, the findings it names and each entry that names no finding of this run. */
    private List<String> baselineLines() {
        List<String> lines = new ArrayList<>();
        Set<String> found = new TreeSet<>();
        for (Finding f : findings) {
            if (baseline.containsKey(f.entry())) {
                found.add(f.entry());
            }
        }
        Set<String> unchecked = new TreeSet<>();
        baseline.forEach((entry, place) -> {
            if (!found.contains(entry) && isUnchecked(entry)) {
                unchecked.add(entry);
            }
        });
        int stale = baseline.size() - found.size() - unchecked.size();
        lines.add("riskProbes: baseline " + baselineFile + " - " + baseline.size() + " entr(ies) of riskProbes: "
                + (findings.size() - outside().size()) + " finding(s) of this run in " + found.size()
                + (unchecked.isEmpty() ? "" : ", " + unchecked.size() + " excluded or not probed")
                + ", " + stale + " closed or gone");
        for (Finding f : findings) {
            if (baseline.containsKey(f.entry())) {
                lines.add("  in the baseline (" + baseline.get(f.entry()) + "): " + described(f));
            }
        }
        baseline.forEach((entry, place) -> {
            if (!found.contains(entry) && !unchecked.contains(entry)) {
                lines.add("riskProbes: warning - " + place + " names no finding of this run (" + entry + "): closed or "
                        + "gone - the owner drops closed entries with " + baselineCommand);
            }
        });
        return lines;
    }

    private boolean isUnchecked(String entry) {
        int space = entry.indexOf(' ');
        String unit = space < 0 ? "" : entry.substring(space + 1);
        return excludedRoutes.contains(unit) || excludedHandlers.contains(unit)
                || (handlerSkipped != null && unit.startsWith("handler "));
    }

    private static String described(Finding f) {
        return f.riskClass() + " " + f.where() + " " + f.input() + " - " + f.outcome();
    }

    void write(Path dir, String where, long budget, boolean fixtures) throws IOException {
        Files.createDirectories(dir);
        Files.write(dir.resolve("probes.txt"), lines(where, budget, fixtures), StandardCharsets.UTF_8);
        StringBuilder md = new StringBuilder("| Класс | Где | Вход | Итог |\n|---|---|---|---|\n");
        for (Finding f : findings) {
            String debt = baseline.containsKey(f.entry()) ? " (долг, базовый список `" + baseline.get(f.entry()) + "`)" : "";
            md.append("| `").append(f.riskClass()).append("` | ").append(cell(f.where())).append(" | ")
                    .append(cell(f.input())).append(" | ").append(cell(f.outcome() + debt)).append(" |\n");
        }
        if (findings.isEmpty()) {
            md.append("| — | ").append(endpoints.size()).append(" эндпоинт(ов), ").append(requests)
                    .append(" запрос(ов) | — | без 5xx, в бюджете ").append(budget).append(" мс |\n");
        }
        Files.writeString(dir.resolve("probes.md"), md, StandardCharsets.UTF_8);
    }

    /** risk-debt.txt of a run over all the code: every finding as the baseline names it, for risk_map.py --baseline. */
    void writeDebt(Path dir, String header) throws IOException {
        Set<String> entries = new TreeSet<>();
        findings.forEach(f -> entries.add(f.debtLine()));
        Set<String> skippedUnits = new TreeSet<>(excludedRoutes);
        skippedUnits.addAll(excludedHandlers);
        List<String> lines = new ArrayList<>();
        lines.add(header);
        for (String unit : skippedUnits) {
            lines.add("# excluded=" + unit);
        }
        if (handlerSkipped != null) {
            lines.add("# handlerProbe=skipped");
        }
        lines.addAll(entries);
        Files.createDirectories(dir);
        Files.write(dir.resolve("risk-debt.txt"), lines, StandardCharsets.UTF_8);
    }

    private String handlerSummary() {
        if (handlerSkipped != null) {
            return "not probed - " + handlerSkipped;
        }
        if (handlerControllers.isEmpty()) {
            return "not probed - no endpoint in scope";
        }
        return "409 or 503 for " + String.join(", ", handlerExceptions) + " in " + handlerControllers.size()
                + " controller(s)";
    }

    private static String join(Map<String, String> items) {
        List<String> parts = new ArrayList<>();
        items.forEach((key, value) -> parts.add(key + " (" + value + ")"));
        return String.join("; ", parts);
    }

    private static String cell(String text) {
        return text.replace("|", "/").replace("\n", " ");
    }
}
