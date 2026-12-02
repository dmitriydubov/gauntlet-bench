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

@SuppressWarnings("unused")
final class GherkinGlueImpact {
    private GherkinGlueImpact() {
    }

    static final Set<String> GLOBAL_CLASS_ANNOTATIONS = Set.of(
            "Lio/cucumber/spring/CucumberContextConfiguration;",
            "Lorg/springframework/context/annotation/Configuration;",
            "Lorg/springframework/boot/test/context/TestConfiguration;",
            "Lorg/springframework/boot/test/context/SpringBootTest;",
            "Lorg/springframework/test/context/ContextConfiguration;",
            "Lorg/springframework/context/annotation/Primary;",
            "Lorg/aspectj/lang/annotation/Aspect;");
    static final Set<String> GLOBAL_INTERFACES = Set.of(
            "org/springframework/beans/factory/config/BeanPostProcessor",
            "org/springframework/beans/factory/config/BeanFactoryPostProcessor",
            "org/springframework/context/ApplicationListener",
            "org/springframework/context/SmartLifecycle",
            "org/springframework/beans/factory/InitializingBean",
            "org/springframework/beans/factory/DisposableBean");
    static final Set<String> GLOBAL_METHOD_ANNOTATIONS = Set.of(
            "Lorg/springframework/context/annotation/Bean;",
            "Lorg/springframework/context/event/EventListener;",
            "Lorg/springframework/amqp/rabbit/annotation/RabbitListener;",
            "Lorg/springframework/scheduling/annotation/Scheduled;",
            "Ljakarta/annotation/PostConstruct;",
            "Ljakarta/annotation/PreDestroy;",
            "Ljavax/annotation/PostConstruct;",
            "Ljavax/annotation/PreDestroy;",
            "Lio/cucumber/java/BeforeAll;",
            "Lio/cucumber/java/AfterAll;",
            "Lio/cucumber/java/DocStringType;",
            "Lio/cucumber/java/DefaultParameterTransformer;",
            "Lio/cucumber/java/DefaultDataTableEntryTransformer;",
            "Lio/cucumber/java/DefaultDataTableCellTransformer;");
    static final Set<String> SCENARIO_HOOK_ANNOTATIONS = Set.of(
            "Lio/cucumber/java/Before;",
            "Lio/cucumber/java/After;",
            "Lio/cucumber/java/BeforeStep;",
            "Lio/cucumber/java/AfterStep;");
    static final String PARAMETER_TYPE = "Lio/cucumber/java/ParameterType;";
    static final String DATA_TABLE_TYPE = "Lio/cucumber/java/DataTableType;";

    static List<String> narrow(List<Path> featureFiles, List<String> changedFeatures, List<String> spec,
                               PrintStream out) {
        try {
            return narrowChecked(featureFiles, changedFeatures, spec, out);
        } catch (IOException | RuntimeException e) {
            out.println("Gherkin mutation: glue impact fallback (" + e.getMessage() + ") - every feature is mutated");
            return null;
        }
    }

    static List<String> narrowChecked(List<Path> featureFiles, List<String> changedFeatures, List<String> spec,
                                      PrintStream out) throws IOException {
        if (spec.size() < 3) {
            return fallback(out, "incomplete --glue-impact specification");
        }
        Path messagesPath = Path.of(spec.get(0));
        List<Path> baseDirs = new ArrayList<>();
        List<Path> headDirs = new ArrayList<>();
        List<Path> current = null;
        for (int i = 1; i < spec.size(); i++) {
            String token = spec.get(i);
            if ("--base".equals(token)) {
                current = baseDirs;
            } else if ("--head".equals(token)) {
                current = headDirs;
            } else if (current != null) {
                current.add(Path.of(token));
            }
        }
        GlueGraph base = GlueGraph.load(baseDirs);
        GlueGraph head = GlueGraph.load(headDirs);
        String globalReason = globalChangeReason(base, head);
        if (globalReason != null) {
            return fallback(out, globalReason);
        }
        List<Path> streamFiles = listStreams(messagesPath);
        if (streamFiles.isEmpty()) {
            return fallback(out, "no Cucumber acceptance message stream");
        }
        Map<String, JavaTarget> stepDefs = new HashMap<>();
        Map<String, JavaTarget> hooks = new HashMap<>();
        Map<String, JavaTarget> paramTypes = new HashMap<>();
        Set<String> runHookIds = new HashSet<>();
        Map<String, Path> pickleFiles = new HashMap<>();
        Set<Path> compiledFiles = new HashSet<>();
        List<Map<String, Object>> testCases = new ArrayList<>();
        for (Path sf : streamFiles) {
            readAcceptanceStream(sf, stepDefs, hooks, paramTypes, runHookIds, pickleFiles,
                    compiledFiles, testCases);
        }
        for (String hookId : runHookIds) {
            JavaTarget target = hooks.get(hookId);
            if (target == null || targetChanged(base, head, target)) {
                return fallback(out, "changed run-level hook");
            }
        }
        Set<String> changedStepIds = new HashSet<>();
        for (Map.Entry<String, JavaTarget> e : stepDefs.entrySet()) {
            if (e.getValue() == null || targetChanged(base, head, e.getValue())) {
                changedStepIds.add(e.getKey());
            }
        }
        Set<String> changedHookIds = new HashSet<>();
        for (Map.Entry<String, JavaTarget> e : hooks.entrySet()) {
            if (e.getValue() == null || targetChanged(base, head, e.getValue())) {
                changedHookIds.add(e.getKey());
            }
        }
        Set<String> changedParamNames = new HashSet<>();
        for (Map.Entry<String, JavaTarget> e : paramTypes.entrySet()) {
            if (e.getValue() == null || targetChanged(base, head, e.getValue())) {
                changedParamNames.add(e.getKey());
            }
        }
        Set<Path> impactedRealPaths = new HashSet<>();
        for (Map<String, Object> tc : testCases) {
            Path feature = pickleFiles.get(Json.text(tc, "pickleId"));
            if (feature == null || impactedRealPaths.contains(feature)) {
                continue;
            }
            if (testCaseImpacted(tc, hooks.keySet(), changedStepIds, changedHookIds, changedParamNames)) {
                impactedRealPaths.add(feature);
            }
        }
        List<String> scoped = new ArrayList<>();
        for (Path file : featureFiles) {
            boolean directlyChanged = changedFeatures != null && matchesAny(file, changedFeatures);
            Path real = realPath(file);
            boolean unloaded = hasGherkin(file) && !compiledFiles.contains(real);
            if (directlyChanged || impactedRealPaths.contains(real) || unloaded) {
                scoped.add(file.toString());
            }
        }
        out.println("Gherkin mutation: glue impact narrowed scope to " + scoped.size() + " of "
                + featureFiles.size() + " feature file(s)");
        return scoped;
    }

    static List<String> fallback(PrintStream out, String reason) {
        out.println("Gherkin mutation: glue impact affects global glue (" + reason + ") - every feature is mutated");
        return null;
    }

    static String globalChangeReason(GlueGraph base, GlueGraph head) {
        Set<String> allClasses = new TreeSet<>(base.classes.keySet());
        allClasses.addAll(head.classes.keySet());
        for (String cls : allClasses) {
            ClassInfo b = base.classes.get(cls);
            ClassInfo h = head.classes.get(cls);
            if ((b != null && b.isGlobalClass()) || (h != null && h.isGlobalClass())) {
                if (b == null || h == null || !b.wholeClassHash.equals(h.wholeClassHash)) {
                    return "context configuration " + cls;
                }
            }
        }
        Set<MethodKey> globalMethods = new TreeSet<>();
        collectAnnotatedMethods(base, GLOBAL_METHOD_ANNOTATIONS, globalMethods);
        collectAnnotatedMethods(head, GLOBAL_METHOD_ANNOTATIONS, globalMethods);
        for (MethodKey key : globalMethods) {
            String bSig = base.globalBeanSignature(key);
            String hSig = head.globalBeanSignature(key);
            if (!Objects.equals(bSig, hSig)) {
                return "global method " + key.owner() + "#" + key.name();
            }
        }
        for (Map.Entry<String, ClassInfo> ce : base.classes.entrySet()) {
            ClassInfo hClass = head.classes.get(ce.getKey());
            for (MethodInfo bm : ce.getValue().methods.values()) {
                MethodKey key = new MethodKey(ce.getKey(), bm.name(), bm.desc());
                MethodInfo hm = hClass == null ? null : hClass.methods.get(bm.name() + bm.desc());
                if (hasAnyAnnotation(bm.annotations(), SCENARIO_HOOK_ANNOTATIONS)) {
                    if (hm == null || !sameSubsetAnnotations(bm.annotations(), hm.annotations(), SCENARIO_HOOK_ANNOTATIONS)) {
                        return "removed or re-scoped hook " + key.owner() + "#" + key.name();
                    }
                }
                if (bm.annotations().containsKey(PARAMETER_TYPE)) {
                    if (hm == null || !Objects.equals(bm.annotations().get(PARAMETER_TYPE),
                            hm.annotations().get(PARAMETER_TYPE))) {
                        return "removed or re-scoped @ParameterType " + key.owner() + "#" + key.name();
                    }
                }
                if (bm.annotations().containsKey(DATA_TABLE_TYPE)) {
                    if (hm == null || !Objects.equals(base.methodSignature(key), head.methodSignature(key))) {
                        return "changed @DataTableType " + key.owner() + "#" + key.name();
                    }
                }
                if (hasStepAnnotation(bm.annotations()) && (hm == null || !hasStepAnnotation(hm.annotations()))) {
                    return "removed step definition " + key.owner() + "#" + key.name();
                }
            }
        }
        for (Map.Entry<String, ClassInfo> ce : head.classes.entrySet()) {
            ClassInfo bClass = base.classes.get(ce.getKey());
            for (MethodInfo hm : ce.getValue().methods.values()) {
                MethodInfo bm = bClass == null ? null : bClass.methods.get(hm.name() + hm.desc());
                if (bm == null && hm.annotations().containsKey(PARAMETER_TYPE)
                        && hm.annotations().get(PARAMETER_TYPE).contains("preferForRegexpMatch=true")) {
                    return "preferForRegexpMatch @ParameterType " + ce.getKey() + "#" + hm.name();
                }
                if (bm == null && hm.annotations().containsKey(DATA_TABLE_TYPE)) {
                    String ret = returnInternalName(hm.desc());
                    if (ret == null || !head.classes.containsKey(ret) || base.classes.containsKey(ret)) {
                        return "added @DataTableType for existing type " + ce.getKey() + "#" + hm.name();
                    }
                }
            }
        }
        return changedExternalOverride(base, head);
    }

    /**
     * Fail-closed rule (owner decision 2026-11-28): code outside the glue - {@code Objects.hashCode}, a
     * {@code HashMap}, a library callback, {@code ServiceLoader} - calls a glue method that overrides a method of a
     * type outside the glue without any call site in the glue bytecode. A changed, added or removed instance method
     * of an existing glue class that may override such a method therefore mutates every feature.
     */
    static String changedExternalOverride(GlueGraph base, GlueGraph head) {
        for (Map.Entry<String, ClassInfo> ce : new TreeMap<>(base.classes).entrySet()) {
            ClassInfo b = ce.getValue();
            ClassInfo h = head.classes.get(ce.getKey());
            if (h == null) {
                continue;
            }
            Set<String> keys = new TreeSet<>(b.methods.keySet());
            keys.addAll(h.methods.keySet());
            for (String key : keys) {
                MethodInfo bm = b.methods.get(key);
                MethodInfo hm = h.methods.get(key);
                if (bm != null && hm != null && bm.ownHash().equals(hm.ownHash())) {
                    continue;
                }
                if ((bm != null && base.mayOverrideExternal(b, bm)) || (hm != null && head.mayOverrideExternal(h, hm))) {
                    return "changed override of a method outside the glue " + ce.getKey() + "#"
                            + (bm != null ? bm.name() : hm.name());
                }
            }
        }
        return null;
    }

    static int parameterCount(String desc) {
        int count = 0;
        int i = 1;
        while (i < desc.length() && desc.charAt(i) != ')') {
            while (desc.charAt(i) == '[') {
                i++;
            }
            i = desc.charAt(i) == 'L' ? desc.indexOf(';', i) + 1 : i + 1;
            count++;
        }
        return count;
    }

    static void collectAnnotatedMethods(GlueGraph g, Set<String> targets, Set<MethodKey> out) {
        for (ClassInfo c : g.classes.values()) {
            for (MethodInfo m : c.methods.values()) {
                if (hasAnyAnnotation(m.annotations(), targets)) {
                    out.add(new MethodKey(c.name, m.name(), m.desc()));
                }
            }
        }
    }

    static boolean hasAnyAnnotation(Map<String, String> anns, Set<String> targets) {
        for (String k : anns.keySet()) {
            if (targets.contains(k)) {
                return true;
            }
        }
        return false;
    }

    static boolean sameSubsetAnnotations(Map<String, String> a, Map<String, String> b, Set<String> subset) {
        for (String k : subset) {
            if (!Objects.equals(a.get(k), b.get(k))) {
                return false;
            }
        }
        return true;
    }

    static boolean hasStepAnnotation(Map<String, String> anns) {
        for (String k : anns.keySet()) {
            if (k.startsWith("Lio/cucumber/java/") && k.indexOf('/', "Lio/cucumber/java/".length()) > 0) {
                return true;
            }
        }
        return false;
    }

    static String returnInternalName(String methodDesc) {
        int close = methodDesc.lastIndexOf(')');
        if (close < 0 || close + 2 >= methodDesc.length()) {
            return null;
        }
        String ret = methodDesc.substring(close + 1);
        return ret.startsWith("L") && ret.endsWith(";") ? ret.substring(1, ret.length() - 1) : null;
    }

    static boolean targetChanged(GlueGraph base, GlueGraph head, JavaTarget target) {
        String bSig = base.targetSignature(target);
        String hSig = head.targetSignature(target);
        return bSig == null || hSig == null || !bSig.equals(hSig);
    }

    static boolean testCaseImpacted(Map<String, Object> tc, Set<String> knownHookIds, Set<String> changedStepIds,
                                    Set<String> changedHookIds, Set<String> changedParamNames) {
        if (!(tc.get("testSteps") instanceof List<?> steps)) {
            return false;
        }
        for (Object stepObj : steps) {
            Map<String, Object> ts = Json.object(stepObj, "testCase.testSteps");
            if (ts.get("hookId") instanceof String hookId && !hookId.isEmpty()) {
                if (!knownHookIds.contains(hookId) || changedHookIds.contains(hookId)) {
                    return true;
                }
                continue;
            }
            if (!(ts.get("stepDefinitionIds") instanceof List<?> sdIds) || sdIds.size() != 1) {
                return true;
            }
            if (!(sdIds.get(0) instanceof String sdId) || changedStepIds.contains(sdId)) {
                return true;
            }
            if (ts.get("stepMatchArgumentsLists") instanceof List<?> argLists) {
                for (Object listObj : argLists) {
                    Map<String, Object> listMap = Json.object(listObj, "stepMatchArgumentsLists");
                    if (listMap.get("stepMatchArguments") instanceof List<?> args) {
                        for (Object argObj : args) {
                            Map<String, Object> arg = Json.object(argObj, "stepMatchArguments");
                            if (arg.get("parameterTypeName") instanceof String pName
                                    && changedParamNames.contains(pName)) {
                                return true;
                            }
                        }
                    }
                }
            }
        }
        return false;
    }

    static List<Path> listStreams(Path messages) throws IOException {
        if (Files.isDirectory(messages)) {
            try (Stream<Path> s = Files.list(messages)) {
                return s.filter(p -> p.toString().endsWith(".ndjson") && Files.isRegularFile(p)).sorted().toList();
            }
        }
        return Files.isRegularFile(messages) ? List.of(messages) : List.of();
    }

    static void readAcceptanceStream(Path file, Map<String, JavaTarget> stepDefs, Map<String, JavaTarget> hooks,
                                     Map<String, JavaTarget> paramTypes,
                                     Set<String> runHookIds, Map<String, Path> pickleFiles,
                                     Set<Path> compiledFiles, List<Map<String, Object>> testCases)
            throws IOException {
        int envelopes = 0;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                Map<String, Object> envelope = Json.object(Json.parse(line), "envelope");
                envelopes++;
                for (Map.Entry<String, Object> e : envelope.entrySet()) {
                    switch (e.getKey()) {
                        case "stepDefinition" -> {
                            Map<String, Object> sd = Json.object(e.getValue(), "stepDefinition");
                            stepDefs.put(Json.text(sd, "id"), parseSourceRef(sd.get("sourceReference")));
                        }
                        case "hook" -> {
                            Map<String, Object> hook = Json.object(e.getValue(), "hook");
                            hooks.put(Json.text(hook, "id"), parseSourceRef(hook.get("sourceReference")));
                        }
                        case "parameterType" -> {
                            Map<String, Object> pt = Json.object(e.getValue(), "parameterType");
                            paramTypes.put(Json.text(pt, "name"), parseSourceRef(pt.get("sourceReference")));
                        }
                        case "testRunHookStarted" -> {
                            Map<String, Object> trh = Json.object(e.getValue(), "testRunHookStarted");
                            runHookIds.add(Json.text(trh, "hookId"));
                        }
                        case "pickle" -> {
                            Map<String, Object> pickle = Json.object(e.getValue(), "pickle");
                            Path f = featureFile(Json.text(pickle, "uri"));
                            if (f != null) {
                                pickleFiles.put(Json.text(pickle, "id"), f);
                                compiledFiles.add(f);
                            }
                        }
                        case "testCase" -> testCases.add(Json.object(e.getValue(), "testCase"));
                        default -> {
                        }
                    }
                }
            }
        }
        if (envelopes == 0) {
            throw new IOException("empty acceptance message stream " + file);
        }
    }

    static JavaTarget parseSourceRef(Object refObj) {
        if (!(refObj instanceof Map<?, ?> map)) {
            return null;
        }
        if (map.get("javaMethod") instanceof Map<?, ?> jmObj) {
            Map<String, Object> jm = Json.object(jmObj, "javaMethod");
            String owner = Json.text(jm, "className").replace('.', '/');
            String method = Json.text(jm, "methodName");
            StringBuilder sb = new StringBuilder("(");
            for (Object p : Json.list(jm.get("methodParameterTypes"), "methodParameterTypes")) {
                sb.append(typeToDescriptor(Json.string(p, "methodParameterTypes")));
            }
            sb.append(")");
            return new JavaTarget(owner, method, sb.toString());
        }
        if (map.get("javaStackTraceElement") instanceof Map<?, ?> steObj) {
            Map<String, Object> ste = Json.object(steObj, "javaStackTraceElement");
            return new JavaTarget(Json.text(ste, "className").replace('.', '/'),
                    Json.text(ste, "methodName"), null);
        }
        return null;
    }

    static String typeToDescriptor(String typeName) {
        return switch (typeName) {
            case "boolean" -> "Z";
            case "byte" -> "B";
            case "char" -> "C";
            case "short" -> "S";
            case "int" -> "I";
            case "long" -> "J";
            case "float" -> "F";
            case "double" -> "D";
            case "void" -> "V";
            default -> {
                if (typeName.startsWith("[")) {
                    yield typeName.replace('.', '/');
                }
                if (typeName.endsWith("[]")) {
                    yield "[" + typeToDescriptor(typeName.substring(0, typeName.length() - 2));
                }
                yield "L" + typeName.replace('.', '/') + ";";
            }
        };
    }
}
