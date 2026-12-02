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
import static gauntlet.tools.gherkin.GherkinGlue.*;
import static gauntlet.tools.gherkin.GherkinVerdict.*;
import static gauntlet.tools.gherkin.GherkinCensus.*;
import static gauntlet.tools.gherkin.GherkinBytecode.*;
import static gauntlet.tools.gherkin.GherkinGlueImpact.*;

@SuppressWarnings("unused")
public final class GherkinShardRunner {
    private GherkinShardRunner() {
    }

    // ---------------------------------------------------------------- JUnit Platform shard runner

    public record XmlCase(String name, String className, long durationNanos, String kind, String failureType,
                   String failureMessage, String stackTrace) {
    }

    static final class BoundedBufferStream extends OutputStream {
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final int maxBytes;

        BoundedBufferStream(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public synchronized void write(int b) {
            if (buffer.size() < maxBytes) {
                buffer.write(b);
            }
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) {
            int room = maxBytes - buffer.size();
            if (room > 0) {
                buffer.write(b, off, Math.min(len, room));
            }
        }

        synchronized String text() {
            return buffer.toString(StandardCharsets.UTF_8);
        }
    }

    /**
     * Executes one Gherkin mutant shard via JUnit Platform's {@code LauncherFactory} on the current JVM's classpath
     * (Cucumber engine, sequential execution in lexical order) and writes a Gradle-compatible JUnit XML report without
     * printing expected mutant failure stack traces to the build console.
     */
    static int runShard(String shardName, Path xmlFile) throws IOException {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        if (cl == null) {
            cl = GherkinShardRunner.class.getClassLoader();
        }
        PrintStream origOut = System.out;
        PrintStream origErr = System.err;
        BoundedBufferStream capturedOut = new BoundedBufferStream(2 * 1024 * 1024);
        BoundedBufferStream capturedErr = new BoundedBufferStream(2 * 1024 * 1024);
        List<XmlCase> cases = Collections.synchronizedList(new ArrayList<>());
        long suiteStart = System.nanoTime();
        try {
            Class<?> launcherFactoryCls = Class.forName("org.junit.platform.launcher.core.LauncherFactory", true, cl);
            Class<?> launcherSessionCls = Class.forName("org.junit.platform.launcher.LauncherSession", true, cl);
            Class<?> launcherCls = Class.forName("org.junit.platform.launcher.Launcher", true, cl);
            Class<?> reqBuilderCls = Class.forName("org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder", true, cl);
            Class<?> reqCls = Class.forName("org.junit.platform.launcher.LauncherDiscoveryRequest", true, cl);
            Class<?> engineFilterCls = Class.forName("org.junit.platform.launcher.EngineFilter", true, cl);
            Class<?> filterCls = Class.forName("org.junit.platform.engine.Filter", true, cl);
            Class<?> listenerCls = Class.forName("org.junit.platform.launcher.TestExecutionListener", true, cl);
            Class<?> planCls = Class.forName("org.junit.platform.launcher.TestPlan", true, cl);
            Class<?> idCls = Class.forName("org.junit.platform.launcher.TestIdentifier", true, cl);
            Class<?> resCls = Class.forName("org.junit.platform.engine.TestExecutionResult", true, cl);

            Method getParent = planCls.getMethod("getParent", idCls);
            Method getUniqueId = idCls.getMethod("getUniqueId");
            Method getDisplayName = idCls.getMethod("getDisplayName");
            Method isTest = idCls.getMethod("isTest");
            Method getStatus = resCls.getMethod("getStatus");
            Method getThrowable = resCls.getMethod("getThrowable");

            AtomicReference<Object> planRef = new AtomicReference<>();
            Map<String, Long> startedAt = Collections.synchronizedMap(new HashMap<>());

            Object listener = Proxy.newProxyInstance(cl, new Class<?>[]{listenerCls}, (proxy, method, mArgs) -> {
                String mName = method.getName();
                return switch (mName) {
                    case "equals" -> proxy == mArgs[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "GherkinShardListener(" + shardName + ")";
                    case "testPlanExecutionStarted" -> {
                        planRef.set(mArgs[0]);
                        yield null;
                    }
                    case "executionStarted" -> {
                        startedAt.put((String) getUniqueId.invoke(mArgs[0]), System.nanoTime());
                        yield null;
                    }
                    case "executionSkipped" -> {
                        Object id = mArgs[0];
                        if (Boolean.TRUE.equals(isTest.invoke(id))) {
                            cases.add(new XmlCase((String) getDisplayName.invoke(id),
                                    suiteDisplayName(planRef.get(), id, getParent, getDisplayName),
                                    0L, "skipped", "", "", ""));
                        }
                        yield null;
                    }
                    case "executionFinished" -> {
                        Object id = mArgs[0];
                        Object res = mArgs[1];
                        String uid = (String) getUniqueId.invoke(id);
                        long started = startedAt.getOrDefault(uid, System.nanoTime());
                        long elapsed = Math.max(0L, System.nanoTime() - started);
                        String status = ((Enum<?>) getStatus.invoke(res)).name();
                        boolean leaf = Boolean.TRUE.equals(isTest.invoke(id));
                        String display = (String) getDisplayName.invoke(id);
                        String clsName = suiteDisplayName(planRef.get(), id, getParent, getDisplayName);
                        if ("ABORTED".equals(status) && leaf) {
                            cases.add(new XmlCase(display, clsName, elapsed, "skipped", "", "", ""));
                        } else if ("FAILED".equals(status)) {
                            Optional<?> opt = (Optional<?>) getThrowable.invoke(res);
                            Throwable t = opt.isPresent() && opt.get() instanceof Throwable th
                                    ? th
                                    : new AssertionError("test failed without reporting an exception");
                            StringWriter sw = new StringWriter();
                            t.printStackTrace(new PrintWriter(sw));
                            cases.add(new XmlCase(display, clsName, elapsed, "failed",
                                    t.getClass().getName(), t.getMessage() == null ? "" : t.getMessage(), sw.toString()));
                        } else if (leaf) {
                            cases.add(new XmlCase(display, clsName, elapsed, "passed", "", "", ""));
                        }
                        yield null;
                    }
                    default -> null;
                };
            });

            Object builder = reqBuilderCls.getMethod("request").invoke(null);
            Object cucumberFilter = engineFilterCls.getMethod("includeEngines", List.class)
                    .invoke(null, List.of("cucumber"));
            Object filterArr = Array.newInstance(filterCls, 1);
            Array.set(filterArr, 0, cucumberFilter);
            reqBuilderCls.getMethod("filters", filterArr.getClass()).invoke(builder, filterArr);
            Object discoveryReq = reqBuilderCls.getMethod("build").invoke(builder);

            Object listenerArr = Array.newInstance(listenerCls, 1);
            Array.set(listenerArr, 0, listener);

            System.setOut(new PrintStream(capturedOut, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(capturedErr, true, StandardCharsets.UTF_8));
            try (AutoCloseable session = (AutoCloseable) launcherFactoryCls.getMethod("openSession").invoke(null)) {
                Object launcher = launcherSessionCls.getMethod("getLauncher").invoke(session);
                launcherCls.getMethod("execute", reqCls, listenerArr.getClass()).invoke(launcher, discoveryReq, listenerArr);
            }
        } catch (InvocationTargetException wrapped) {
            Throwable cause = wrapped.getCause() != null ? wrapped.getCause() : wrapped;
            throw new IOException("shard " + shardName + " failed: " + cause, cause);
        } catch (ReflectiveOperationException | IOException e) {
            throw new IOException("shard " + shardName + " could not launch JUnit Platform: " + e, e);
        } catch (Exception sessionClose) {
            throw new IOException("shard " + shardName + " failed on close: " + sessionClose, sessionClose);
        } finally {
            System.setOut(origOut);
            System.setErr(origErr);
        }
        long suiteElapsed = Math.max(0L, System.nanoTime() - suiteStart);
        writeShardXml(xmlFile, shardName, cases, suiteElapsed, capturedOut.text(), capturedErr.text());
        return 0;
    }

    static String suiteDisplayName(Object plan, Object id, Method getParent, Method getDisplayName)
            throws ReflectiveOperationException {
        if (plan == null) {
            return (String) getDisplayName.invoke(id);
        }
        Object cur = id;
        while (true) {
            Optional<?> parent = (Optional<?>) getParent.invoke(plan, cur);
            if (parent.isEmpty()) {
                return (String) getDisplayName.invoke(cur);
            }
            Optional<?> grandParent = (Optional<?>) getParent.invoke(plan, parent.get());
            if (grandParent.isEmpty()) {
                return (String) getDisplayName.invoke(cur);
            }
            cur = parent.get();
        }
    }

    public static void writeShardXml(Path xmlFile, String shardName, List<XmlCase> cases, long suiteElapsedNanos,
                              String sysOut, String sysErr) throws IOException {
        if (xmlFile.getParent() != null) {
            Files.createDirectories(xmlFile.getParent());
        }
        int skipped = 0;
        int failures = 0;
        for (XmlCase c : cases) {
            if ("skipped".equals(c.kind())) {
                skipped++;
            } else if ("failed".equals(c.kind())) {
                failures++;
            }
        }
        StringBuilder sb = new StringBuilder(Math.max(1024, cases.size() * 256));
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<testsuite name=\"gherkin-shard-").append(xmlAttr(shardName))
                .append("\" tests=\"").append(cases.size())
                .append("\" skipped=\"").append(skipped)
                .append("\" failures=\"").append(failures)
                .append("\" errors=\"0\" time=\"").append(String.format(Locale.ROOT, "%.3f", suiteElapsedNanos / 1e9))
                .append("\">\n");
        for (XmlCase c : cases) {
            sb.append("  <testcase name=\"").append(xmlAttr(c.name()))
                    .append("\" classname=\"").append(xmlAttr(c.className()))
                    .append("\" time=\"").append(String.format(Locale.ROOT, "%.3f", c.durationNanos() / 1e9))
                    .append("\"");
            if ("skipped".equals(c.kind())) {
                sb.append("><skipped/></testcase>\n");
            } else if ("failed".equals(c.kind())) {
                sb.append(">\n    <failure message=\"").append(xmlAttr(c.failureMessage()))
                        .append("\" type=\"").append(xmlAttr(c.failureType()))
                        .append("\">").append(xmlText(c.stackTrace()))
                        .append("</failure>\n  </testcase>\n");
            } else {
                sb.append("/>\n");
            }
        }
        sb.append("  <system-out>").append(xmlText(sysOut)).append("</system-out>\n");
        sb.append("  <system-err>").append(xmlText(sysErr)).append("</system-err>\n");
        sb.append("</testsuite>\n");
        Files.writeString(xmlFile, sb.toString(), StandardCharsets.UTF_8);
    }

    static String xmlClean(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '\t' || cp == '\n' || cp == '\r'
                    || (cp >= 0x20 && cp <= 0xD7FF)
                    || (cp >= 0xE000 && cp <= 0xFFFD)
                    || (cp >= 0x10000 && cp <= 0x10FFFF)) {
                out.appendCodePoint(cp);
            }
        }
        return out.toString();
    }

    static String xmlText(String raw) {
        String s = xmlClean(raw);
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    static String xmlAttr(String raw) {
        return xmlText(raw).replace("\"", "&quot;").replace("'", "&apos;")
                .replace("\n", "&#10;").replace("\r", "&#13;").replace("\t", "&#9;");
    }
}
