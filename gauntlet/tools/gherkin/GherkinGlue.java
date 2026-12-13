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
import static gauntlet.tools.gherkin.GherkinVerdict.*;
import static gauntlet.tools.gherkin.GherkinCensus.*;
import static gauntlet.tools.gherkin.GherkinBytecode.*;
import static gauntlet.tools.gherkin.GherkinGlueImpact.*;

@SuppressWarnings("unused")
final class GherkinGlue {
    private GherkinGlue() {
    }

    /**
     * The compiled glue the mutant run loaded: its classpath (class directories and jars, in its order), searched the
     * way its class loader searches it. Cucumber cuts a step's stack right behind the glue method it called and knows
     * that method by the binary name of its class and its name (AbstractGlueDefinition.isDefinedAt). The verdict
     * looks up exactly that class and reads whether that method carries one of Cucumber's transformer annotations -
     * whatever the language of the glue (a Kotlin top-level function is a method of its FileKt class, a nested class
     * is Outer$Inner) and whatever the encoding of its sources.
     */
    static final class Glue {
        final List<String> classpath;
        /** class -> the names of its transformer methods -> their lines */
        final Map<String, Map<String, Lines>> classes = new HashMap<>();
        /** class -> normalized classpath entry (directory or jar) where its .class file was found */
        final Map<String, Optional<String>> entryByClass = new HashMap<>();
        /** exception binary name -> whether its superclass chain reaches java.lang.AssertionError */
        final Map<String, Boolean> assertionTypes = new HashMap<>();

        Glue(List<String> classpath) {
            this.classpath = classpath;
        }

        boolean extendsAssertionError(String binaryName) throws IOException {
            if (binaryName == null || binaryName.isEmpty()) {
                return false;
            }
            Boolean cached = assertionTypes.get(binaryName);
            if (cached != null) {
                return cached;
            }
            boolean result = walkSuperclassesForAssertion(binaryName);
            assertionTypes.put(binaryName, result);
            return result;
        }

        boolean walkSuperclassesForAssertion(String startBinaryName) throws IOException {
            String current = startBinaryName;
            Set<String> seen = new HashSet<>();
            while (current != null && !current.isEmpty() && !"java.lang.Object".equals(current) && seen.add(current)) {
                if ("java.lang.AssertionError".equals(current)) {
                    return true;
                }
                ClassInfo info = findClassInfo(current);
                if (info != null) {
                    current = info.superName == null ? null : info.superName.replace('/', '.');
                    continue;
                }
                String resource = current.replace('.', '/') + ".class";
                if (ClassLoader.getPlatformClassLoader().getResource(resource) != null) {
                    try {
                        Class<?> jdkCls = Class.forName(current, false, ClassLoader.getPlatformClassLoader());
                        return AssertionError.class.isAssignableFrom(jdkCls);
                    } catch (ClassNotFoundException | SecurityException | LinkageError ignored) {
                        return false;
                    }
                }
                return false;
            }
            return false;
        }

        ClassInfo findClassInfo(String className) throws IOException {
            String resource = className.replace('.', '/') + ".class";
            for (String entry : classpath) {
                Path root = Path.of(entry);
                if (Files.isDirectory(root)) {
                    Path file = root.resolve(resource);
                    if (Files.isRegularFile(file)) {
                        return parseClass(Files.readAllBytes(file), file.toString());
                    }
                } else if (Files.isRegularFile(root)) {
                    try (ZipFile jar = new ZipFile(root.toFile())) {
                        ZipEntry e = jar.getEntry(resource);
                        if (e != null) {
                            try (InputStream in = jar.getInputStream(e)) {
                                return parseClass(in.readAllBytes(), root + "!/" + resource);
                            }
                        }
                    } catch (ZipException ignored) {
                    }
                }
            }
            return null;
        }

        /** Whether the topmost non-JDK frame of a step failure trace lies in the same glue classpath entry as the
         *  step definition's own class (the last frame before "✽."). */
        boolean thrownInGlueCode(String beforeStepTrace, Frame stepFrame) throws IOException {
            if (stepFrame == null || stepFrame.className().isEmpty()) {
                return false;
            }
            Frame topNonJdk = null;
            Matcher m = FRAME.matcher(beforeStepTrace);
            while (m.find()) {
                Frame parsed = parseFrame(m.group(1));
                if (parsed == null || parsed.className().isEmpty()) {
                    continue;
                }
                String resource = parsed.className().replace('.', '/') + ".class";
                if (ClassLoader.getPlatformClassLoader().getResource(resource) != null) {
                    continue;
                }
                topNonJdk = parsed;
                break;
            }
            if (topNonJdk == null) {
                return false;
            }
            String topEntry = classpathEntryOf(topNonJdk.className());
            return topEntry != null && topEntry.equals(classpathEntryOf(stepFrame.className()));
        }

        String classpathEntryOf(String className) throws IOException {
            Optional<String> cached = entryByClass.get(className);
            if (cached != null) {
                return cached.orElse(null);
            }
            String found = findClasspathEntryOf(className);
            entryByClass.put(className, Optional.ofNullable(found));
            return found;
        }

        String findClasspathEntryOf(String className) throws IOException {
            String resource = className.replace('.', '/') + ".class";
            for (String entry : classpath) {
                Path root = Path.of(entry);
                if (Files.isDirectory(root)) {
                    if (Files.isRegularFile(root.resolve(resource))) {
                        return root.toAbsolutePath().normalize().toString();
                    }
                } else if (Files.isRegularFile(root)) {
                    try (ZipFile jar = new ZipFile(root.toFile())) {
                        if (jar.getEntry(resource) != null) {
                            return root.toAbsolutePath().normalize().toString();
                        }
                    } catch (ZipException ignored) {
                    }
                }
            }
            return null;
        }

        /**
         * Whether the frame is a transformer method's: the same class and method name. A step definition can overload
         * a transformer's name in the same class; its frame is told apart only by positive evidence - a line of the
         * same-named method without a transformer annotation that is no transformer's line. Without that evidence
         * (no line numbers, a line no table names) the frame is the transformer's, and the failure is no kill.
         */
        boolean isTransformer(Frame frame) throws IOException {
            if (frame == null) {
                return false;
            }
            Map<String, Lines> methods = classes.get(frame.className());
            if (methods == null) {
                methods = transformersOf(frame.className());
                classes.put(frame.className(), methods);
            }
            Lines lines = methods.get(frame.method());
            return lines != null && !(lines.other().contains(frame.line()) && !lines.transformer().contains(frame.line()));
        }

        /** Worker-thread trace without "✽.": checks every frame on the glue classpath (including synthetic lambda$
         *  frames inside a transformer). Throws when non-JDK frames exist and none of them are on the glue classpath. */
        boolean hasTransformerFrame(String trace) throws IOException {
            Matcher m = FRAME.matcher(trace);
            boolean sawNonJdk = false;
            boolean sawClasspath = classpath.isEmpty();
            while (m.find()) {
                Frame frame = parseFrame(m.group(1));
                if (frame == null || frame.className().isEmpty()) {
                    continue;
                }
                String resource = frame.className().replace('.', '/') + ".class";
                if (ClassLoader.getPlatformClassLoader().getResource(resource) != null) {
                    continue;
                }
                sawNonJdk = true;
                Map<String, Lines> methods = classes.get(frame.className());
                if (methods == null) {
                    methods = findTransformersOf(frame.className());
                    if (methods == null) {
                        continue;
                    }
                    classes.put(frame.className(), methods);
                }
                sawClasspath = true;
                Lines lines = methods.get(frame.method());
                if (lines != null && !(lines.other().contains(frame.line()) && !lines.transformer().contains(frame.line()))) {
                    return true;
                }
                Matcher syn = LAMBDA_METHOD.matcher(frame.method());
                if (syn.matches() && methods.containsKey(syn.group(1))) {
                    return true;
                }
            }
            if (sawNonJdk && !sawClasspath) {
                throw new IOException("no class of a worker-thread step failure trace is on the glue classpath (--glue)"
                        + " - pass the classpath of the mutant run");
            }
            return false;
        }

        Map<String, Lines> findTransformersOf(String className) throws IOException {
            String resource = className.replace('.', '/') + ".class";
            for (String entry : classpath) {
                Path root = Path.of(entry);
                if (Files.isDirectory(root)) {
                    Path file = root.resolve(resource);
                    if (Files.isRegularFile(file)) {
                        return transformerMethods(Files.readAllBytes(file), file.toString());
                    }
                } else if (Files.isRegularFile(root)) {
                    ZipFile jar;
                    try {
                        jar = new ZipFile(root.toFile());
                    } catch (ZipException notAJar) {
                        continue;                                       // a class loader skips it as well
                    }
                    try (jar) {
                        ZipEntry e = jar.getEntry(resource);
                        if (e != null) {
                            try (InputStream in = jar.getInputStream(e)) {
                                return transformerMethods(in.readAllBytes(), root + "!/" + resource);
                            }
                        }
                    }
                }
            }
            return null;
        }

        /** The transformer methods of the first class file of that name on the classpath. A class that is not there
         *  fails the verdict: whether its method was a transformer is unknown, and a guess could count a rejected
         *  value as a kill. */
        Map<String, Lines> transformersOf(String className) throws IOException {
            Map<String, Lines> found = findTransformersOf(className);
            if (found != null) {
                return found;
            }
            String resource = className.replace('.', '/') + ".class";
            if (ClassLoader.getPlatformClassLoader().getResource(resource) != null) {
                return Map.of();                                // a class of the JDK itself is never glue
            }
            throw new IOException("class " + className + " of a step frame is not on the glue classpath (--glue), so"
                    + " a transformer cannot be told from a step definition - pass the classpath of the mutant run");
        }
    }

    /** Cucumber's transformer annotations, as a class file names their types. */
    static final Set<String> TRANSFORMER_ANNOTATIONS = Set.of("Lio/cucumber/java/ParameterType;",
            "Lio/cucumber/java/DataTableType;", "Lio/cucumber/java/DocStringType;",
            "Lio/cucumber/java/DefaultParameterTransformer;", "Lio/cucumber/java/DefaultDataTableEntryTransformer;",
            "Lio/cucumber/java/DefaultDataTableCellTransformer;");

    /** The source lines of the methods with one name: of those with a transformer annotation, of the others. */
    record Lines(Set<Integer> transformer, Set<Integer> other) {
    }

    /** The names of the methods of one class file (JVM specification, chapter 4) that carry a transformer annotation,
     *  with the lines of every method of that name (empty without line numbers). */
    static Map<String, Lines> transformerMethods(byte[] bytes, String where) throws IOException {
        Map<String, Set<Integer>> transformers = new HashMap<>();
        Map<String, Set<Integer>> others = new HashMap<>();
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
            if (in.readInt() != 0xCAFEBABE) {
                throw new IOException("not a class file");
            }
            skip(in, 4);                                                // minor and major version
            String[] utf8 = new String[in.readUnsignedShort()];
            for (int i = 1; i < utf8.length; i++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> utf8[i] = in.readUTF();                   // modified UTF-8, the format of DataInput
                    case 7, 8, 16, 19, 20 -> skip(in, 2);
                    case 15 -> skip(in, 3);
                    case 3, 4, 9, 10, 11, 12, 17, 18 -> skip(in, 4);
                    case 5, 6 -> {
                        skip(in, 8);
                        i++;                                            // a long or a double takes two entries
                    }
                    default -> throw new IOException("unknown constant pool tag " + tag);
                }
            }
            skip(in, 6);                                                // access flags, this class, super class
            skip(in, 2 * in.readUnsignedShort());                       // interfaces
            for (int fields = in.readUnsignedShort(); fields > 0; fields--) {
                skip(in, 6);
                for (int attributes = in.readUnsignedShort(); attributes > 0; attributes--) {
                    skip(in, 2);
                    skip(in, in.readInt());
                }
            }
            for (int methods = in.readUnsignedShort(); methods > 0; methods--) {
                skip(in, 2);                                            // access flags
                String method = utf8[in.readUnsignedShort()];
                skip(in, 2);                                            // descriptor
                boolean transformer = false;
                Set<Integer> lines = new HashSet<>();
                for (int attributes = in.readUnsignedShort(); attributes > 0; attributes--) {
                    String attribute = utf8[in.readUnsignedShort()];
                    DataInputStream a = new DataInputStream(new ByteArrayInputStream(bytes(in, in.readInt())));
                    if ("RuntimeVisibleAnnotations".equals(attribute)) {
                        for (int n = a.readUnsignedShort(); n > 0; n--) {
                            transformer |= TRANSFORMER_ANNOTATIONS.contains(utf8[a.readUnsignedShort()]);
                            skipElementValuePairs(a);
                        }
                    } else if ("Code".equals(attribute)) {
                        skip(a, 4);                                     // max stack, max locals
                        skip(a, a.readInt());                           // the bytecode
                        skip(a, 8 * a.readUnsignedShort());             // the exception table
                        for (int n = a.readUnsignedShort(); n > 0; n--) {
                            String codeAttribute = utf8[a.readUnsignedShort()];
                            int length = a.readInt();
                            if (!"LineNumberTable".equals(codeAttribute)) {
                                skip(a, length);
                                continue;
                            }
                            for (int entries = a.readUnsignedShort(); entries > 0; entries--) {
                                skip(a, 2);                             // start pc
                                lines.add(a.readUnsignedShort());
                            }
                        }
                    }
                }
                (transformer ? transformers : others).computeIfAbsent(method, k -> new HashSet<>()).addAll(lines);
            }
        } catch (IOException | RuntimeException e) {
            throw new IOException("cannot read the glue class " + where + ": " + e, e);
        }
        Map<String, Lines> found = new HashMap<>();
        transformers.forEach((method, lines) -> found.put(method, new Lines(lines, others.getOrDefault(method, Set.of()))));
        return found;
    }

    /** Skips the element-value pairs of an annotation whose type index was just read. */
    static void skipElementValuePairs(DataInputStream a) throws IOException {
        for (int pairs = a.readUnsignedShort(); pairs > 0; pairs--) {
            skip(a, 2);                                                 // the element's name
            skipElementValue(a);
        }
    }

    static void skipElementValue(DataInputStream a) throws IOException {
        int tag = a.readUnsignedByte();
        switch (tag) {
            case 'B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z', 's', 'c' -> skip(a, 2);
            case 'e' -> skip(a, 4);                                     // an enum constant: its type and name
            case '@' -> {                                               // a nested annotation
                skip(a, 2);
                skipElementValuePairs(a);
            }
            case '[' -> {
                for (int n = a.readUnsignedShort(); n > 0; n--) {
                    skipElementValue(a);
                }
            }
            default -> throw new IOException("unknown annotation element tag " + tag);
        }
    }

    /** Skips exactly n bytes of a class file: a length beyond its end is a broken class file, not a shorter one. */
    static void skip(DataInputStream in, int n) throws IOException {
        if (n < 0 || n > in.available()) {
            throw new IOException("truncated class file");
        }
        in.skipNBytes(n);
    }

    static byte[] bytes(DataInputStream in, int n) throws IOException {
        if (n < 0 || n > in.available()) {
            throw new IOException("truncated class file");
        }
        return in.readNBytes(n);
    }

    /** Cucumber reports a step without a matching definition with this specific exception. */
    static boolean undefinedStep(Element failure) {
        String text = failure.getAttribute("type") + " " + trace(failure);
        return text.contains("UndefinedStepException");
    }

    /** Only for the summary note: kills by an exception that is not one of the usual assertion classes are
     *  counted separately so the human can see them. It never decides between kill and error. */
    static boolean assertionType(String type) {
        return type.endsWith("AssertionError") || type.endsWith("AssertionFailedError")
                || type.endsWith("AssertFailedError") || type.endsWith("ComparisonFailure")
                || type.endsWith("ComparisonFailureWithFacts") || type.endsWith("AssertionErrorWithFacts")
                || type.endsWith("MultipleFailuresError");
    }

    static boolean assertionType(String type, Glue glue) throws IOException {
        return assertionType(type) || glue != null && glue.extendsAssertionError(type);
    }

    /** The glue classpath of the verdict: every --glue entry, then the entries of --glue-file; null = none given
     *  (transformers are then not told apart, as without a classpath at all). */
    static Glue glue(List<String> entries, String listFile) throws IOException {
        if (entries.isEmpty() && listFile == null) {
            return null;
        }
        List<String> classpath = new ArrayList<>(entries);
        if (listFile != null) {
            classpath.addAll(pathList(Path.of(listFile)));
        }
        return new Glue(classpath);
    }
}
