package gauntlet.risk;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.TestTag;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.ClasspathResourceSource;
import org.junit.platform.engine.support.descriptor.FilePosition;
import org.junit.platform.engine.support.descriptor.FileSource;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;

/**
 * Records every test that riskTest and riskAcceptanceTest run: its outcome, its risk-* tags (its own and those of
 * its containers - a tagged class tags its methods, a tagged feature its scenarios) and where it comes from.
 * riskCensus (gauntlet/tools/risk_map.py --census) reads the records.
 *
 * <p>The kit puts it on the classpath of those two tasks only; the JUnit Platform launcher finds it through
 * ServiceLoader (META-INF/services/org.junit.platform.launcher.TestExecutionListener). Without the system property
 * gauntlet.risk.results - the directory of the records - it records nothing. Each test JVM writes a file of its own,
 * one line per test: status, tags (comma-separated), source, display name, separated by tabs. The source of a test
 * method is class#method, of a scenario its feature file from the project directory with the line.
 */
public final class GauntletRiskListener implements TestExecutionListener {
    static final String RESULTS = "gauntlet.risk.results";
    private static final String TAG_PREFIX = "risk-";

    private TestPlan plan;
    private BufferedWriter out;

    @Override
    public synchronized void testPlanExecutionStarted(TestPlan testPlan) {
        String dir = System.getProperty(RESULTS);
        if (dir == null || dir.isBlank()) {
            return;
        }
        plan = testPlan;
        try {
            Path folder = Paths.get(dir);
            Files.createDirectories(folder);
            out = Files.newBufferedWriter(Files.createTempFile(folder, "tests-", ".tsv"), StandardCharsets.UTF_8);
            out.flush();
        } catch (IOException e) {
            throw new UncheckedIOException("gauntlet: cannot write the records of the risk-* tests into " + dir, e);
        }
    }

    @Override
    public synchronized void executionSkipped(TestIdentifier test, String reason) {
        if (test.isTest()) {
            record("SKIPPED", test);
        }
    }

    @Override
    public synchronized void executionFinished(TestIdentifier test, TestExecutionResult result) {
        if (test.isTest()) {
            record(result.getStatus().name(), test);
        }
    }

    @Override
    public synchronized void testPlanExecutionFinished(TestPlan testPlan) {
        if (out == null) {
            return;
        }
        try {
            out.close();
        } catch (IOException e) {
            throw new UncheckedIOException("gauntlet: cannot finish the records of the risk-* tests", e);
        } finally {
            out = null;
            plan = null;
        }
    }

    private void record(String status, TestIdentifier test) {
        if (out == null) {
            return;
        }
        Set<String> tags = new TreeSet<>();
        for (Optional<TestIdentifier> at = Optional.of(test); at.isPresent(); at = plan.getParent(at.get())) {
            for (TestTag tag : at.get().getTags()) {
                if (tag.getName().startsWith(TAG_PREFIX)) {
                    tags.add(tag.getName());
                }
            }
        }
        String source = test.getSource().map(GauntletRiskListener::describe).orElse(test.getUniqueId());
        try {
            out.write(String.join("\t", status, String.join(",", tags), flat(source), flat(test.getDisplayName())));
            out.newLine();
            out.flush();
        } catch (IOException e) {
            throw new UncheckedIOException("gauntlet: cannot write the records of the risk-* tests", e);
        }
    }

    private static String describe(TestSource source) {
        if (source instanceof MethodSource method) {
            return method.getClassName() + "#" + method.getMethodName();
        }
        if (source instanceof ClassSource type) {
            return type.getClassName();
        }
        if (source instanceof FileSource file) {
            return fromProject(file.getFile().toPath()) + line(file.getPosition());
        }
        if (source instanceof ClasspathResourceSource resource) {
            return resource.getClasspathResourceName() + line(resource.getPosition());
        }
        return source.toString();
    }

    /**
     * A file of the project by its path from the project directory, the working directory of the Gradle test JVM: the
     * census table goes into the PR description, where the runner's absolute path says nothing.
     */
    private static String fromProject(Path file) {
        Path project = Path.of("").toAbsolutePath();
        Path path = file.toAbsolutePath().normalize();
        return (path.startsWith(project) ? project.relativize(path) : path).toString().replace('\\', '/');
    }

    private static String line(Optional<FilePosition> position) {
        return position.map(p -> ":" + p.getLine()).orElse("");
    }

    private static String flat(String text) {
        return text.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ');
    }
}
