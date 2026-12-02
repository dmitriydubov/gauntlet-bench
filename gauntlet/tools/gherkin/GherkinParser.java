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
final class GherkinParser {
    private GherkinParser() {
    }

    static String featureKeyword(FeatureDoc doc) {
        String t = gherkinStrip(doc.header);
        return t.substring(0, t.indexOf(':'));
    }

    // ---------------------------------------------------------------- parser

    static FeatureDoc parse(Path file, List<String> lines) {
        FeatureDoc doc = new FeatureDoc();
        doc.path = file.toString().replace('\\', '/');
        for (String l : lines) {
            String t = gherkinStrip(l);
            if (t.isEmpty()) {
                continue;
            }
            Matcher lang = Pattern.compile("^#\\s*language\\s*:\\s*([\\w-]+)").matcher(t);
            if (lang.find()) {
                doc.language = lang.group(1);
                doc.languageLine = l;
            }
            if (!t.startsWith("#")) {
                break;
            }
        }
        Keywords kw = LANGUAGES.get(doc.language);
        if (kw == null) {
            return doc;
        }
        List<String> pendingTags = new ArrayList<>();
        List<String> block = null;
        List<Integer> blockLines = null;
        Scenario scenario = null;
        Examples examples = null;
        Rule rule = null;
        String docStringFence = null;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String t = gherkinStrip(line);
            if (docStringFence != null) {
                if (block != null) {
                    block.add(line);
                    blockLines.add(i + 1);
                }
                if (t.startsWith(docStringFence)) {
                    docStringFence = null;
                }
                continue;
            }
            if (t.isEmpty() || t.startsWith("#")) {
                continue;
            }
            if (t.startsWith("\"\"\"") || t.startsWith("```")) {
                docStringFence = t.startsWith("```") ? "```" : "\"\"\"";
                if (block != null) {
                    block.add(line);
                    blockLines.add(i + 1);
                }
                continue;
            }
            if (t.startsWith("@")) {
                pendingTags.add(line);
                continue;
            }
            Kw k = keyword(t, kw);
            if (k != null) {
                String name = gherkinStrip(t.substring(t.indexOf(':') + 1));
                switch (k) {
                    case FEATURE -> {
                        doc.tags = pendingTags;
                        doc.header = line;
                        doc.name = name;
                        block = null;
                        blockLines = null;
                    }
                    case BACKGROUND -> {
                        block = rule != null ? rule.background : doc.background;
                        blockLines = rule != null ? rule.backgroundLines : doc.backgroundLines;
                        block.add(line);
                        blockLines.add(i + 1);
                    }
                    case RULE -> {
                        rule = new Rule(pendingTags, line);
                        block = null;
                        blockLines = null;
                    }
                    case SCENARIO -> {
                        scenario = new Scenario(pendingTags, name, i + 1, rule);
                        doc.scenarios.add(scenario);
                        block = scenario.body;
                        blockLines = scenario.bodyLines;
                    }
                    case EXAMPLES -> {
                        if (scenario != null) {
                            examples = new Examples(pendingTags, i + 1);
                            scenario.examples.add(examples);
                        }
                        block = null;
                        blockLines = null;
                    }
                    default -> throw new IllegalStateException();
                }
                pendingTags = new ArrayList<>();
                continue;
            }
            if (t.startsWith("|") && block == null && examples != null && scenario != null
                    && !scenario.examples.isEmpty() && scenario.examples.get(scenario.examples.size() - 1) == examples) {
                List<String> cells = cells(t);
                if (examples.headerRaw == null) {
                    examples.headerRaw = cells;
                } else {
                    examples.rowsRaw.add(cells);
                    examples.rowLines.add(i + 1);
                }
                continue;
            }
            if (block != null) {
                block.add(line);
                blockLines.add(i + 1);
            }
        }
        return doc;
    }

    static Kw keyword(String trimmed, Keywords kw) {
        if (startsWithAny(trimmed, kw.feature())) {
            return Kw.FEATURE;
        }
        if (startsWithAny(trimmed, kw.background())) {
            return Kw.BACKGROUND;
        }
        if (startsWithAny(trimmed, kw.rule())) {
            return Kw.RULE;
        }
        if (startsWithAny(trimmed, kw.outline()) || startsWithAny(trimmed, kw.scenario())) {
            return Kw.SCENARIO;
        }
        if (startsWithAny(trimmed, kw.examples())) {
            return Kw.EXAMPLES;
        }
        return null;
    }

    static boolean startsWithAny(String trimmed, List<String> keywords) {
        for (String k : keywords) {
            if (trimmed.startsWith(k + ":")) {
                return true;
            }
        }
        return false;
    }

    /** A body line is a step when it starts with a Gherkin step keyword (which carries its trailing space).
     *  Free-text description lines are not steps; data tables and docstrings always follow a real step. */
    static boolean isStepLine(String trimmed, Keywords kw) {
        for (String s : kw.step()) {
            if (trimmed.startsWith(s)) {
                return true;
            }
        }
        return false;
    }

    static int stepCount(Scenario sc, Keywords kw) {
        int n = 0;
        for (String line : sc.body) {
            if (isStepLine(gherkinStrip(line), kw)) {
                n++;
            }
        }
        return n;
    }

    /** Gherkin's lexer treats Unicode space separators (incl. U+00A0 NBSP) as indentation, but String.trim()
     *  only strips chars <= U+0020 and keeps NBSP - a step indented with NBSP would otherwise vanish from
     *  stepCount and the scenario would be wrongly treated as having no steps (zero mutants, vacuous pass). */
    static String gherkinStrip(String line) {
        int start = 0;
        int end = line.length();
        while (start < end && isGherkinSpace(line.charAt(start))) {
            start++;
        }
        while (end > start && isGherkinSpace(line.charAt(end - 1))) {
            end--;
        }
        return line.substring(start, end);
    }

    static boolean isGherkinSpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }

    static List<String> cells(String row) {
        List<String> cells = new ArrayList<>();
        StringBuilder cur = null;
        for (int i = 0; i < row.length(); i++) {
            char c = row.charAt(i);
            if (c == '\\' && i + 1 < row.length()) {
                if (cur != null) {
                    cur.append(c).append(row.charAt(i + 1));
                }
                i++;
            } else if (c == '|') {
                if (cur != null) {
                    cells.add(gherkinStrip(cur.toString()));
                }
                cur = new StringBuilder();
            } else if (cur != null) {
                cur.append(c);
            }
        }
        return cells;
    }

    static String unescape(String cell) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cell.length(); i++) {
            char c = cell.charAt(i);
            if (c == '\\' && i + 1 < cell.length()) {
                char n = cell.charAt(i + 1);
                if (n == '\\' || n == 'n' || n == '|') {
                    sb.append(n == 'n' ? '\n' : n);
                    i++;
                    continue;
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    static String escapeCell(String value) {
        return value.replace("\\", "\\\\").replace("|", "\\|").replace("\n", "\\n");
    }

    /** The scenarios a feature file defines, by this tool's reading: the line of each Scenario, or of each Examples row
     *  of one with Examples, and its name. null when the tool cannot read the file (a language it has no keywords of). */
    static Map<Integer, String> scenarios(Path file) {
        List<String> lines;
        try {
            lines = new ArrayList<>(Files.readAllLines(file, StandardCharsets.UTF_8));
        } catch (IOException unreadable) {
            return null;
        }
        if (!lines.isEmpty() && lines.get(0).startsWith("﻿")) {
            lines.set(0, lines.get(0).substring(1));
        }
        FeatureDoc doc = parse(file, lines);
        if (doc.header == null) {
            return null;
        }
        Map<Integer, String> scenarios = new TreeMap<>();
        for (Scenario sc : doc.scenarios) {
            if (sc.examples.isEmpty()) {
                scenarios.put(sc.line, sc.name);    // Gherkin compiles an outline without Examples as one scenario
            }
            for (Examples ex : sc.examples) {
                for (int row : ex.rowLines) {
                    scenarios.put(row, sc.name);
                }
            }
        }
        return scenarios;
    }


    static boolean hasFeatureFiles(Path featuresDir) throws IOException {
        if (!Files.isDirectory(featuresDir)) {
            return false;
        }
        try (Stream<Path> s = Files.walk(featuresDir)) {
            return s.filter(p -> p.toString().endsWith(".feature")).anyMatch(GherkinParser::hasGherkin);
        }
    }

    /** Empty and comment-only feature files are valid for Cucumber but hold no specification. */
    static boolean hasGherkin(Path featureFile) {
        try {
            return Files.readAllLines(featureFile, StandardCharsets.UTF_8).stream()
                    .map(l -> gherkinStrip(l.replace("\uFEFF", ""))).anyMatch(l -> !l.isEmpty() && !l.startsWith("#"));
        } catch (IOException unreadable) {
            return true;   // unreadable is not proof of emptiness
        }
    }
}
