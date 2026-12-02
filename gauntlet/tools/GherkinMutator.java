import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import java.util.Set;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

/**
 * Gherkin acceptance mutation for Cucumber-JVM projects.
 *
 * <p>Follows the idea of unclebob/Acceptance-Pipeline-Specification: mutate one Examples value
 * at a time and expect the acceptance tests to fail. A mutant that still passes ("survives")
 * means the step that consumes that value does not really check it - the classic hollow step
 * definition. Only Examples values are mutated, never step text or literals, so every value
 * that matters must be an Examples parameter.
 *
 * <pre>
 * java GherkinMutator.java generate --features src/acceptanceTest/resources/features \
 *      --out build/gherkin-mutation/mutants [--only-file changed-features] [--glue-impact glue-impact] [--shards K]
 * java GherkinMutator.java verdict --mutants build/gherkin-mutation/mutants \
 *      --results build/gherkin-mutation/results [--glue build/classes/java/acceptanceTest --glue lib.jar ...]
 *      [--glue-file glue-classpath] [--messages build/gherkin-mutation/messages] [--slow-top N]
 * java GherkinMutator.java no-skipped --results build/test-results/acceptanceTest \
 *      --features src/acceptanceTest/resources/features [--messages build/cucumber-messages/acceptanceTest \
 *      --root . --allowlist gauntlet/config/integrity-allowlist.txt] [--slow-top N]
 * java GherkinMutator.java run-shard --shard s1 --xml build/gherkin-mutation/results/TEST-gherkin-shard-s1.xml
 * </pre>
 * {@code --only-file} limits {@code generate} to the feature files it lists: each path ended by a NUL character, the
 * form {@code git diff --name-only -z} and {@code find -print0} write - a comma, a quote or a line break stays part
 * of its name. An empty file puts no feature in scope; a listed path that names no feature file under
 * {@code --features} is an error (exit 2), never a run over nothing. With {@code --glue-impact} (Cucumber's acceptance
 * message stream plus compiled {@code base} and {@code head} glue class directories), {@code generate} widens
 * {@code --only-file} by every feature whose step definitions, hooks or parameter types changed transitively in
 * bytecode, falling back to all features when global glue or context configuration changed. {@code --glue} names one entry of the classpath
 * of the mutant run each time (a class directory or a jar, never split at a separator); {@code --glue-file} lists
 * the entries the same way as {@code --only-file}.
 * {@code generate} writes one feature file per mutant: the original Scenario Outline with its
 * {@code <placeholders>} and Background intact, and a single Examples row whose one target cell is
 * mutated - Cucumber interpolates every other value exactly as in the original run, so a non-mutated
 * column (e.g. an address holding a newline) is never distorted. For every Examples row that yields a
 * mutant it also writes two CONTROL features: the same rendering with the row left exactly as written, one that
 * runs before every mutant ({@code cN.feature}) and one that runs after them ({@code zN.feature}) - Cucumber
 * runs the files in the order of their names. Plus manifest.tsv (mutant rows {@code mN} with the line of the
 * first step that uses the mutated column, then control rows with the key {@code (control)}). Run them with
 * Cucumber, then {@code verdict} reads the JUnit XML results. Where a failure happened decides, not the
 * exception type: a kill is a failure thrown by the step DEFINITION (Cucumber cuts the stack right after its
 * frame and appends the step's own frame "at ✽.<step text>(feature:line)"), whatever was thrown - an assertion
 * library's own error, Cucumber's TableDiffException, a Mockito or WireMock verification, a timeout waiting for
 * a condition - on the first step that uses the mutated column or a later one. Not a kill: a step that failed
 * before that line (the changed value cannot have caused it); a value Cucumber rejected before any step
 * definition ran it (argument conversion, a {@code @ParameterType}/{@code @DataTableType}/{@code @DocStringType}
 * transformer - read from the compiled glue, {@code --glue} = the classpath of the mutant run -, the glue object,
 * an ambiguous step); a failure without a step frame (a hook, a fixture, the context); skipped/aborted or missing.
 * All of these are errors.
 * A kill by an undefined step for the new value and a kill by a non-assertion exception are counted
 * separately in the summary. Passed = survived.
 * A scenario that ran more than once (a retry plugin, a rerun) is judged on every attempt by these rules, whether
 * Gradle reported the attempts separately or merged ({@code reports.junitXml.mergeReruns}): the same verdict on
 * every attempt is that verdict, different verdicts are an error - for a mutant and for a control.
 * Every control must pass: it is the original row run in the mutant harness with nothing changed. A control
 * that does not pass means the mutant run itself is broken (the environment or a fixture is down, the scenario
 * depends on other scenarios or on its own name/position - or, for the control after the mutants, the row
 * cannot be repeated in one run), so failing mutants prove nothing and the verdict fails.
 * The controls prove the harness only for mutants that ran between them, one scenario at a time: with
 * {@code --messages} (Cucumber's message stream of the mutant run - NDJSON, a file or a directory of one file per
 * test JVM) the verdict checks what the run did, not how it was configured: every attempt of a mutant or a
 * control has a test case that started and finished in the stream, as many as the JUnit XML reports, no two test
 * cases of a stream overlap in time, and every mutant ran after the control before its row (cN) had finished and
 * before the control after it (zN) started, in the same stream. A missing or unreadable stream is an error.
 * {@code no-skipped} fails when the {@code --features} directory is missing, when a normal acceptance run
 * skipped scenarios, or ran none although {@code --features} holds feature files; an existing directory
 * without feature files passes without reading any results. With {@code --messages} (the acceptance run's stream)
 * it also takes a census: every scenario the feature files define - each Scenario and each Examples row of an
 * outline, in Rules too; a Background defines none - must have run; one that did not is finding F2 of its feature
 * file, which only a line {@code <path glob> F2} of {@code --allowlist} (the integrity allowlist, paths relative
 * to {@code --root}) accepts.
 * {@code generate} fails when the configured features directory does not exist (a misconfigured
 * {@code acceptance.features}; the install creates it empty), or when a scenario in scope has steps but no
 * Examples value to mutate: gherkinMutation would otherwise pass it without having checked anything.
 * A scenario with no steps of its own (empty or description-only) runs nothing under Cucumber, so it
 * yields no mutant and is not flagged vacuous.
 * Supports English and Russian keywords ("# language: ru").
 * Exit codes: 0 = OK / all killed, 1 = survivors or errors, 2 = usage or IO error.
 */
public class GherkinMutator {

    public record XmlCase(String name, String className, long durationNanos, String kind, String failureType,
                          String failureMessage, String stackTrace) {
    }

    private static volatile ClassLoader cachedModuleLoader;

    public static void main(String[] args) {
        System.exit(run(args, utf8(FileDescriptor.out), utf8(FileDescriptor.err)));
    }

    static PrintStream utf8(FileDescriptor fd) {
        return new PrintStream(new FileOutputStream(fd), true, StandardCharsets.UTF_8);
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        try {
            Class<?> cli = loadModule("gauntlet.tools.gherkin.GherkinCli");
            Method m = cli.getMethod("run", String[].class, PrintStream.class, PrintStream.class);
            return (int) m.invoke(null, args, out, err);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            err.println("GherkinMutator: " + cause);
            return 2;
        } catch (ReflectiveOperationException | IOException e) {
            err.println("GherkinMutator: " + e);
            return 2;
        }
    }

    public static void writeShardXml(Path xmlFile, String shardName, List<XmlCase> cases, long suiteElapsedNanos,
                                     String sysOut, String sysErr) throws IOException {
        try {
            Class<?> runner = loadModule("gauntlet.tools.gherkin.GherkinShardRunner");
            Class<?> targetCase = loadModule("gauntlet.tools.gherkin.GherkinShardRunner$XmlCase");
            var ctor = targetCase.getDeclaredConstructor(String.class, String.class, long.class, String.class,
                    String.class, String.class, String.class);
            List<Object> mapped = new ArrayList<>(cases.size());
            for (XmlCase c : cases) {
                mapped.add(ctor.newInstance(c.name(), c.className(), c.durationNanos(), c.kind(), c.failureType(),
                        c.failureMessage(), c.stackTrace()));
            }
            Method m = runner.getMethod("writeShardXml", Path.class, String.class, List.class, long.class,
                    String.class, String.class);
            m.invoke(null, xmlFile, shardName, mapped, suiteElapsedNanos, sysOut, sysErr);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof IOException io) {
                throw io;
            }
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new IOException(e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IOException(e);
        }
    }

    private static boolean isSelfSourceLaunch() {
        CodeSource cs = GherkinMutator.class.getProtectionDomain().getCodeSource();
        URL loc = cs != null ? cs.getLocation() : null;
        if (loc != null) {
            return loc.getPath().endsWith(".java");
        }
        String prop = System.getProperty("jdk.launcher.sourcefile");
        if (prop == null || prop.isBlank()) {
            return false;
        }
        try {
            Path real = Path.of(prop).toRealPath();
            return Files.isRegularFile(real) && Files.isDirectory(real.getParent().resolve("gherkin"));
        } catch (IOException ignored) {
            return false;
        }
    }

    private static Class<?> loadModule(String binaryName) throws ClassNotFoundException, IOException {
        ClassLoader base = GherkinMutator.class.getClassLoader();
        if (isSelfSourceLaunch()) {
            return Class.forName(binaryName, true, inMemoryLoader(base));
        }
        try {
            return Class.forName(binaryName, true, base);
        } catch (ClassNotFoundException notPrecompiled) {
            return Class.forName(binaryName, true, inMemoryLoader(base));
        }
    }

    private static ClassLoader inMemoryLoader(ClassLoader parent) throws IOException {
        ClassLoader existing = cachedModuleLoader;
        if (existing != null) {
            return existing;
        }
        synchronized (GherkinMutator.class) {
            if (cachedModuleLoader != null) {
                return cachedModuleLoader;
            }
            Path selfSource = locateSelfSource();
            Path pkgDir = selfSource.getParent().resolve("gherkin");
            if (!Files.isDirectory(pkgDir)) {
                throw new IOException("missing module directory " + pkgDir);
            }
            JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
            if (compiler == null) {
                throw new IOException("JavaCompiler unavailable for source launch");
            }
            List<Path> sources;
            try (Stream<Path> s = Files.list(pkgDir)) {
                sources = s.filter(p -> p.getFileName().toString().endsWith(".java")).sorted().toList();
            }
            Map<String, ByteArrayOutputStream> compiled = new HashMap<>();
            try (StandardJavaFileManager std = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
                JavaFileManager mem = new ForwardingJavaFileManager<>(std) {
                    private boolean isGherkinPkg(String name) {
                        return "gauntlet.tools.gherkin".equals(name) || name.startsWith("gauntlet.tools.gherkin.");
                    }

                    @Override
                    public Iterable<JavaFileObject> list(Location location, String packageName,
                                                         Set<JavaFileObject.Kind> kinds, boolean recurse)
                            throws IOException {
                        if (isGherkinPkg(packageName) && kinds.contains(JavaFileObject.Kind.CLASS)) {
                            Set<JavaFileObject.Kind> withoutClass = new java.util.HashSet<>(kinds);
                            withoutClass.remove(JavaFileObject.Kind.CLASS);
                            if (withoutClass.isEmpty()) {
                                return List.of();
                            }
                            return super.list(location, packageName, withoutClass, recurse);
                        }
                        return super.list(location, packageName, kinds, recurse);
                    }

                    @Override
                    public JavaFileObject getJavaFileForInput(Location location, String className,
                                                              JavaFileObject.Kind kind) throws IOException {
                        if (kind == JavaFileObject.Kind.CLASS && isGherkinPkg(className)) {
                            return null;
                        }
                        return super.getJavaFileForInput(location, className, kind);
                    }

                    @Override
                    public JavaFileObject getJavaFileForOutput(Location location, String className,
                                                               JavaFileObject.Kind kind, FileObject sibling) {
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        compiled.put(className, baos);
                        return new SimpleJavaFileObject(
                                URI.create("mem:///" + className.replace('.', '/') + kind.extension), kind) {
                            @Override
                            public OutputStream openOutputStream() {
                                return baos;
                            }
                        };
                    }
                };
                Iterable<? extends JavaFileObject> units = std.getJavaFileObjectsFromPaths(sources);
                if (!Boolean.TRUE.equals(compiler.getTask(null, mem, null, List.of("-nowarn", "-Xprefer:source", "-implicit:none"), null, units).call())) {
                    throw new IOException("failed to compile " + pkgDir);
                }
            }
            ClassLoader loader = new ClassLoader(parent) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    synchronized (getClassLoadingLock(name)) {
                        Class<?> c = findLoadedClass(name);
                        if (c == null) {
                            if (compiled.containsKey(name) || name.startsWith("gauntlet.tools.gherkin.")) {
                                c = findClass(name);
                            } else {
                                c = super.loadClass(name, false);
                            }
                        }
                        if (resolve) {
                            resolveClass(c);
                        }
                        return c;
                    }
                }

                @Override
                protected Class<?> findClass(String name) throws ClassNotFoundException {
                    ByteArrayOutputStream bytes = compiled.get(name);
                    if (bytes == null) {
                        throw new ClassNotFoundException(name);
                    }
                    byte[] arr = bytes.toByteArray();
                    return defineClass(name, arr, 0, arr.length);
                }
            };
            cachedModuleLoader = loader;
            return loader;
        }
    }

    private static Path locateSelfSource() throws IOException {
        CodeSource cs = GherkinMutator.class.getProtectionDomain().getCodeSource();
        URL loc = cs != null ? cs.getLocation() : null;
        if (loc != null && loc.getPath().endsWith(".java")) {
            try {
                return Path.of(loc.toURI()).toRealPath();
            } catch (Exception ignored) {
            }
        }
        String prop = System.getProperty("jdk.launcher.sourcefile");
        if (prop != null && !prop.isBlank()) {
            Path real = Path.of(prop).toRealPath();
            if (Files.isDirectory(real.getParent().resolve("gherkin"))) {
                return real;
            }
        }
        if (loc != null) {
            try {
                Path real = Path.of(loc.toURI()).toRealPath();
                if (Files.isDirectory(real.resolve("gherkin"))) {
                    return real.resolve("GherkinMutator.java");
                }
                if (real.getParent() != null && Files.isDirectory(real.getParent().resolve("gherkin"))) {
                    return real;
                }
            } catch (Exception ignored) {
            }
        }
        throw new IOException("cannot locate GherkinMutator.java source directory");
    }
}
