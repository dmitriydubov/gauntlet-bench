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

@SuppressWarnings("unused")
final class GherkinModel {
    private GherkinModel() {
    }

    // ---------------------------------------------------------------- keywords

    record Keywords(List<String> feature, List<String> background, List<String> rule, List<String> scenario,
                    List<String> outline, List<String> examples, List<String> step) {
    }

    // Step keywords carry their trailing space (Gherkin dialect form); "* " is the universal step keyword.
    static final Map<String, Keywords> LANGUAGES = Map.of(
            "en", new Keywords(List.of("Feature", "Business Need", "Ability"), List.of("Background"), List.of("Rule"),
                    List.of("Example", "Scenario"), List.of("Scenario Outline", "Scenario Template"),
                    List.of("Examples", "Scenarios"),
                    List.of("Given ", "When ", "Then ", "And ", "But ", "* ")),
            "ru", new Keywords(List.of("Функция", "Функциональность", "Функционал", "Свойство", "Фича"),
                    List.of("Предыстория", "Контекст"), List.of("Правило"), List.of("Пример", "Сценарий"),
                    List.of("Структура сценария", "Шаблон сценария"), List.of("Примеры", "Значения"),
                    List.of("Дано ", "Допустим ", "Пусть ", "Если ", "Когда ", "То ", "Тогда ", "Затем ",
                            "И ", "А ", "Но ", "Иначе ", "Также ", "К тому же ", "* ")));

    record StepKinds(List<String> context, List<String> action, List<String> outcome) {
    }

    static final Map<String, StepKinds> STEP_KINDS = Map.of(
            "en", new StepKinds(List.of("Given "), List.of("When "), List.of("Then ")),
            "ru", new StepKinds(List.of("Дано ", "Допустим ", "Пусть "), List.of("Когда ", "Если "),
                    List.of("Тогда ", "То ", "Затем ")));

    record FirstUse(int line, String kind) {
    }

    record ColumnId(String feature, int outline, String column) {
    }

    enum Kw { FEATURE, BACKGROUND, RULE, SCENARIO, EXAMPLES }

    // ---------------------------------------------------------------- model

    static final class Examples {
        final List<String> tags;
        final int line;
        List<String> headerRaw;
        final List<List<String>> rowsRaw = new ArrayList<>();
        final List<Integer> rowLines = new ArrayList<>();

        Examples(List<String> tags, int line) {
            this.tags = tags;
            this.line = line;
        }
    }

    static final class Rule {
        final List<String> tags;
        final String header;
        final List<String> background = new ArrayList<>();
        final List<Integer> backgroundLines = new ArrayList<>();

        Rule(List<String> tags, String header) {
            this.tags = tags;
            this.header = header;
        }
    }

    static final class Scenario {
        final List<String> tags;
        final String name;
        final int line;
        final Rule rule;
        final List<String> body = new ArrayList<>();
        final List<Integer> bodyLines = new ArrayList<>();
        final List<Examples> examples = new ArrayList<>();

        Scenario(List<String> tags, String name, int line, Rule rule) {
            this.tags = tags;
            this.name = name;
            this.line = line;
            this.rule = rule;
        }
    }

    static final class FeatureDoc {
        String path;
        String language = "en";
        String languageLine;
        List<String> tags = new ArrayList<>();
        String header;
        String name = "";
        final List<String> background = new ArrayList<>();
        final List<Integer> backgroundLines = new ArrayList<>();
        final List<Scenario> scenarios = new ArrayList<>();
    }

    record Mutant(String id, FeatureDoc feature, Scenario scenario, Examples examples, int row, int column, String key,
                  String original, String mutated) {
    }

    /** The unmutated Examples row behind one or more mutants, run in the same harness as they are: before every
     *  mutant (cN) and after them (zN). A row that cannot be repeated in one run - the first run leaves data or
     *  state the next one trips over - fails the second control, and then its mutants' failures prove nothing. */
    record Control(String id, FeatureDoc feature, Scenario scenario, Examples examples, int row, boolean after) {
    }

    /** What one attempt of a generated scenario did: kind = passed | aborted | undefined | failed (thrown by a step
     *  definition) | rejected (Cucumber failed before a step definition ran: argument conversion, a transformer,
     *  the glue object, an ambiguous step) | error (a failure outside every step) - or inconsistent (attempts with
     *  different verdicts, see combine); type = the exception class the runner reported, or ""; line = the line of
     *  the generated feature with the failing step, or -1. */
    record Outcome(String kind, String type, int line, boolean thrownInGlue) {
        Outcome(String kind, String type) {
            this(kind, type, -1, false);
        }

        Outcome(String kind, String type, int line) {
            this(kind, type, line, false);
        }
    }

    /** Key column of a control row in manifest.tsv (its original/mutated columns stay empty). */
    static final String CONTROL_KEY = "(control)";
    static final Pattern CONTROL_ID = Pattern.compile("[cz]\\d+");
    /** Mutants and controls are told apart by the id their feature and scenario titles start with. */
    static final Pattern RESULT_ID = Pattern.compile("(?:MUTANT (m\\d+)|CONTROL ([cz]\\d+))\\b");


    record CachedFeature(String sha256, int mutants, int controls) {
    }

    record FeaturePlan(FeatureDoc doc, String key, String sha256, int mutants, int controls) {
    }

    record FeatureTiming(double totalSeconds, long runCount) {
    }

    record WeightedPlan(FeaturePlan plan, double weight) {
    }


    record ShardPlan(List<String> shards, Map<String, String> shardById) {
    }


    record Census(Path messages, Path root, Path allowlist) {
    }

    record Allow(PathMatcher matcher, int line, String ruleId) {
    }

    static final Pattern ALLOW_LINE_SUFFIX = Pattern.compile("^(.+):(\\d+)$");
    static final Pattern ALLOW_RULE = Pattern.compile("[A-Z]\\d+");
}
