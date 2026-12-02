package gauntlet.tools.pit;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class PitImpact {
    private static final int CLASS_FLAGS_MASK = 0x7631;
    private static final int FIELD_FLAGS_MASK = 0x50DF;
    private static final int METHOD_FLAGS_MASK = 0x1DFF;
    private static final Set<String> IMMUTABLE_VALUE_TYPES = Set.of(
            "java/lang/String",
            "java/lang/Boolean", "java/lang/Byte", "java/lang/Short", "java/lang/Character",
            "java/lang/Integer", "java/lang/Long", "java/lang/Float", "java/lang/Double",
            "java/math/BigInteger", "java/math/BigDecimal",
            "java/util/UUID",
            "java/time/Instant", "java/time/LocalDate", "java/time/LocalTime", "java/time/LocalDateTime",
            "java/time/OffsetDateTime", "java/time/OffsetTime", "java/time/ZonedDateTime",
            "java/time/Duration", "java/time/Period", "java/time/Year", "java/time/YearMonth",
            "java/time/MonthDay", "java/time/ZoneId", "java/time/ZoneOffset"
    );

    private static boolean isDeeplyImmutableField(String desc) {
        if (desc == null || desc.isEmpty()) {
            return false;
        }
        if (desc.length() == 1) {
            return "BCDFIJSZ".indexOf(desc.charAt(0)) >= 0;
        }
        if (desc.startsWith("L") && desc.endsWith(";")) {
            return IMMUTABLE_VALUE_TYPES.contains(desc.substring(1, desc.length() - 1));
        }
        return false;
    }

    private static String returnDesc(String methodDesc) {
        int rp = methodDesc.lastIndexOf(')');
        return rp >= 0 && rp + 1 < methodDesc.length() ? methodDesc.substring(rp + 1) : "V";
    }

    private static boolean returnsMutableRef(String methodDesc) {
        String ret = returnDesc(methodDesc);
        return !"V".equals(ret) && !isDeeplyImmutableField(ret);
    }

    private PitImpact() {
    }

    public static void main(String[] args) throws Exception {
        Path baseClasses = null;
        List<Path> headClasses = new ArrayList<>();
        String basePackage = "";
        Path outFile = null;
        Path targetGlobsFile = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--base-classes" -> baseClasses = Path.of(requireArg(args, ++i, "--base-classes"));
                case "--head-classes" -> headClasses.add(Path.of(requireArg(args, ++i, "--head-classes")));
                case "--base-package" -> basePackage = requireArg(args, ++i, "--base-package");
                case "--out" -> outFile = Path.of(requireArg(args, ++i, "--out"));
                case "--target-globs" -> targetGlobsFile = Path.of(requireArg(args, ++i, "--target-globs"));
                default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
            }
        }
        if (baseClasses == null || headClasses.isEmpty() || outFile == null) {
            throw new IllegalArgumentException(
                    "usage: PitImpact --base-classes <dir> --head-classes <dir>... --base-package <pkg> --out <file>");
        }
        List<Pattern> targetPatterns = loadTargetPatterns(targetGlobsFile);
        List<String> unchanged = computeUnchanged(baseClasses, headClasses, basePackage, targetPatterns);
        Path parent = outFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        StringBuilder sb = new StringBuilder();
        for (String line : unchanged) {
            sb.append(line).append('\n');
        }
        Files.writeString(outFile, sb.toString(), StandardCharsets.UTF_8);
    }

    private static String requireArg(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("missing value for " + flag);
        }
        return args[idx];
    }

    private static List<Pattern> loadTargetPatterns(Path file) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            return List.of();
        }
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        List<Pattern> patterns = new ArrayList<>();
        for (String glob : raw.split("\u0000")) {
            if (!glob.isEmpty()) {
                patterns.add(globToRegex(glob));
            }
        }
        return patterns;
    }

    private static Pattern globToRegex(String glob) {
        StringBuilder re = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') {
                re.append(".*");
            } else if (c == '?') {
                re.append('.');
            } else {
                re.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(re.append('$').toString());
    }

    private static boolean matchesTarget(String internalName, List<Pattern> patterns) {
        if (patterns.isEmpty()) {
            return true;
        }
        String dotted = internalName.replace('/', '.');
        for (Pattern p : patterns) {
            if (p.matcher(dotted).matches()) {
                return true;
            }
        }
        return false;
    }
    private static String outerOf(String internalName) {
        int dollar = internalName.indexOf('$');
        return dollar >= 0 ? internalName.substring(0, dollar) : internalName;
    }

    static List<String> computeUnchanged(Path baseClasses, List<Path> headClasses, String basePackage,
                                         List<Pattern> targetPatterns) throws IOException {
        String pkgPrefix = basePackage == null || basePackage.isBlank()
                ? "" : basePackage.replace('.', '/') + "/";
        MethodGraph baseGraph = MethodGraph.load(List.of(baseClasses), pkgPrefix);
        MethodGraph headGraph = MethodGraph.load(headClasses, pkgPrefix);

        Map<String, Map<String, ClassInfo>> baseByOuter = groupByOuter(baseGraph.classes);
        Map<String, Map<String, ClassInfo>> headByOuter = groupByOuter(headGraph.classes);
        Set<String> impactedOuters = new HashSet<>();
        Set<String> allOuters = new TreeSet<>();
        allOuters.addAll(baseByOuter.keySet());
        allOuters.addAll(headByOuter.keySet());

        for (String outer : allOuters) {
            Map<String, ClassInfo> bm = baseByOuter.get(outer);
            Map<String, ClassInfo> hm = headByOuter.get(outer);
            if (bm == null || hm == null || !bm.keySet().equals(hm.keySet()) || familyCoreChanged(bm, hm)) {
                impactedOuters.add(outer);
            }
        }

        // Fixed-point: if any <init> or <clinit> of an outer family has a changed transitive signature or reaches a
        // whole-class-impacted outer, the whole outer family is impacted.
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String outer : allOuters) {
                if (impactedOuters.contains(outer)) {
                    continue;
                }
                Map<String, ClassInfo> hm = headByOuter.get(outer);
                if (hm == null) {
                    continue;
                }
                if (familyInitTransitivelyImpacted(hm, baseGraph, headGraph, impactedOuters)) {
                    impactedOuters.add(outer);
                    changed = true;
                }
            }
        }

        Set<MethodKey> candidates = new HashSet<>();
        Deque<MethodKey> downQueue = new ArrayDeque<>();
        Set<MethodKey> downImpacted = new HashSet<>();
        for (ClassInfo hc : headGraph.classes.values()) {
            ClassInfo bc = baseGraph.classes.get(hc.name);
            boolean outerImpacted = impactedOuters.contains(outerOf(hc.name)) || bc == null;
            for (MethodInfo hm : hc.methods.values()) {
                MethodKey mk = new MethodKey(hc.name, hm.name, hm.desc);
                if (!hm.hasCode) {
                    continue;
                }
                boolean isUnchanged = false;
                if (!outerImpacted) {
                    MethodInfo bm = bc.methods.get(hm.name + hm.desc);
                    if (bm != null && bm.hasCode && bm.ownHash.equals(hm.ownHash)) {
                        MethodSig headSig = headGraph.methodSignature(mk);
                        MethodSig baseSig = baseGraph.methodSignature(mk);
                        if (headSig != null && baseSig != null && headSig.hash.equals(baseSig.hash)
                                && !reachesImpactedOuter(headSig.visitedClasses, impactedOuters)
                                && !reachesImpactedOuter(baseSig.visitedClasses, impactedOuters)) {
                            isUnchanged = true;
                        }
                    }
                }
                if (isUnchanged) {
                    if (matchesTarget(hc.name, targetPatterns)) {
                        candidates.add(mk);
                    }
                } else if (downImpacted.add(mk)) {
                    downQueue.add(mk);
                }
            }
        }
        for (ClassInfo bc : baseGraph.classes.values()) {
            ClassInfo hc = headGraph.classes.get(bc.name);
            for (MethodInfo bm : bc.methods.values()) {
                if (bm.hasCode && (hc == null || !hc.methods.containsKey(bm.name + bm.desc))) {
                    MethodKey mk = new MethodKey(bc.name, bm.name, bm.desc);
                    if (downImpacted.add(mk)) {
                        downQueue.add(mk);
                    }
                }
            }
        }
        while (!downQueue.isEmpty()) {
            MethodKey mk = downQueue.removeFirst();
            propagateDownwardFrom(mk, headGraph, downImpacted, downQueue);
            propagateDownwardFrom(mk, baseGraph, downImpacted, downQueue);
        }
        List<String> unchanged = new ArrayList<>();
        for (MethodKey mk : candidates) {
            if (!downImpacted.contains(mk)) {
                unchanged.add(mk.owner + "\t" + mk.name + "\t" + mk.desc);
            }
        }
        unchanged.sort(String::compareTo);
        return unchanged;
    }

    private static void propagateDownwardFrom(MethodKey mk, MethodGraph graph,
                                              Set<MethodKey> downImpacted, Deque<MethodKey> downQueue) {
        ClassInfo ci = graph.classes.get(mk.owner);
        if (ci == null) {
            return;
        }
        MethodInfo mi = ci.methods.get(mk.name + mk.desc);
        if (mi == null) {
            return;
        }
        for (MethodKey call : mi.calls) {
            for (MethodKey resolved : graph.resolveMethods(call)) {
                if (downImpacted.add(resolved)) {
                    downQueue.add(resolved);
                }
            }
        }
        for (FieldKey rf : mi.fieldReads) {
            FieldKey target = graph.resolveField(rf);
            if (target == null) {
                continue;
            }
            for (MethodKey writer : graph.fieldWriters.getOrDefault(target, Set.of())) {
                if ("<init>".equals(writer.name) || "<clinit>".equals(writer.name)) {
                    continue;
                }
                if (downImpacted.add(writer)) {
                    downQueue.add(writer);
                }
            }
        }
    }

    private static Map<String, Map<String, ClassInfo>> groupByOuter(Map<String, ClassInfo> classes) {
        Map<String, Map<String, ClassInfo>> grouped = new TreeMap<>();
        for (ClassInfo ci : classes.values()) {
            grouped.computeIfAbsent(outerOf(ci.name), k -> new TreeMap<>()).put(ci.name, ci);
        }
        return grouped;
    }

    private static boolean familyCoreChanged(Map<String, ClassInfo> bm, Map<String, ClassInfo> hm) {
        for (Map.Entry<String, ClassInfo> entry : hm.entrySet()) {
            ClassInfo hc = entry.getValue();
            ClassInfo bc = bm.get(entry.getKey());
            if (bc == null || !bc.headerHash.equals(hc.headerHash) || !bc.fieldsHash.equals(hc.fieldsHash)) {
                return true;
            }
            Set<String> baseInits = initSignatures(bc);
            Set<String> headInits = initSignatures(hc);
            if (!baseInits.equals(headInits)) {
                return true;
            }
            for (String sig : headInits) {
                if (!bc.methods.get(sig).ownHash.equals(hc.methods.get(sig).ownHash)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Set<String> initSignatures(ClassInfo ci) {
        Set<String> sigs = new TreeSet<>();
        for (Map.Entry<String, MethodInfo> e : ci.methods.entrySet()) {
            String name = e.getValue().name;
            if ("<init>".equals(name) || "<clinit>".equals(name)) {
                sigs.add(e.getKey());
            }
        }
        return sigs;
    }

    private static boolean familyInitTransitivelyImpacted(Map<String, ClassInfo> hm, MethodGraph baseGraph,
                                                          MethodGraph headGraph, Set<String> impactedOuters) {
        for (ClassInfo hc : hm.values()) {
            for (MethodInfo mi : hc.methods.values()) {
                if (!"<init>".equals(mi.name) && !"<clinit>".equals(mi.name)) {
                    continue;
                }
                MethodKey mk = new MethodKey(hc.name, mi.name, mi.desc);
                MethodSig hSig = headGraph.methodSignature(mk);
                MethodSig bSig = baseGraph.methodSignature(mk);
                if (hSig == null || bSig == null || !hSig.hash.equals(bSig.hash)
                        || reachesImpactedOuter(hSig.visitedClasses, impactedOuters)
                        || reachesImpactedOuter(bSig.visitedClasses, impactedOuters)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean reachesImpactedOuter(Set<String> visitedClasses, Set<String> impactedOuters) {
        for (String cls : visitedClasses) {
            if (impactedOuters.contains(outerOf(cls))) {
                return true;
            }
        }
        return false;
    }
    record MethodKey(String owner, String name, String desc) implements Comparable<MethodKey> {
        @Override
        public int compareTo(MethodKey o) {
            int c = owner.compareTo(o.owner);
            if (c != 0) {
                return c;
            }
            c = name.compareTo(o.name);
            return c != 0 ? c : desc.compareTo(o.desc);
        }
    }

    record FieldKey(String owner, String name, String desc) implements Comparable<FieldKey> {
        @Override
        public int compareTo(FieldKey o) {
            int c = owner.compareTo(o.owner);
            if (c != 0) {
                return c;
            }
            c = name.compareTo(o.name);
            return c != 0 ? c : desc.compareTo(o.desc);
        }
    }

    record MethodSig(String hash, Set<String> visitedClasses) {
    }

    static final class MethodGraph {
        final Map<String, ClassInfo> classes;
        final Map<String, Set<String>> directSubtypes = new HashMap<>();
        final Map<FieldKey, Set<MethodKey>> fieldWriters = new HashMap<>();
        final Map<MethodKey, List<MethodKey>> resolvedMethodsCache = new HashMap<>();
        final Map<MethodKey, MethodSig> sigCache = new HashMap<>();
        final String allClassesDigest;

        MethodGraph(Map<String, ClassInfo> classes) {
            this.classes = classes;
            for (ClassInfo c : classes.values()) {
                if (c.superName != null) {
                    directSubtypes.computeIfAbsent(c.superName, k -> new TreeSet<>()).add(c.name);
                }
                for (String itf : c.interfaces) {
                    directSubtypes.computeIfAbsent(itf, k -> new TreeSet<>()).add(c.name);
                }
            }
            Map<MethodKey, Set<MethodKey>> callersOf = new HashMap<>();
            Map<MethodKey, Set<FieldKey>> exposedMutableFields = new HashMap<>();
            Map<FieldKey, Set<MethodKey>> explicitWriters = new HashMap<>();
            for (ClassInfo c : classes.values()) {
                for (MethodInfo m : c.methods.values()) {
                    MethodKey writer = new MethodKey(c.name, m.name, m.desc);
                    boolean isInit = "<init>".equals(m.name) || "<clinit>".equals(m.name);
                    for (MethodKey call : m.calls) {
                        for (MethodKey target : resolveMethods(call)) {
                            callersOf.computeIfAbsent(target, k -> new TreeSet<>()).add(writer);
                        }
                    }
                    for (FieldKey wf : m.fieldWrites) {
                        FieldKey target = resolveField(wf);
                        if (target != null) {
                            fieldWriters.computeIfAbsent(target, k -> new TreeSet<>()).add(writer);
                            if (!isInit) {
                                explicitWriters.computeIfAbsent(target, k -> new TreeSet<>()).add(writer);
                            }
                        }
                    }
                    boolean hasMutatingCall = m.calls.stream().anyMatch(call -> !isPureScalarJdkQuery(call));
                    if (hasMutatingCall || m.hasArrayStore || !m.fieldWrites.isEmpty()) {
                        for (FieldKey rf : m.fieldReads) {
                            if (!isDeeplyImmutableField(rf.desc)) {
                                FieldKey target = resolveField(rf);
                                if (target != null) {
                                    fieldWriters.computeIfAbsent(target, k -> new TreeSet<>()).add(writer);
                                    if (!isInit && (m.hasArrayStore || !m.fieldWrites.isEmpty())) {
                                        explicitWriters.computeIfAbsent(target, k -> new TreeSet<>()).add(writer);
                                    }
                                }
                            }
                        }
                    }
                    if (returnsMutableRef(m.desc)) {
                        for (FieldKey rf : m.fieldReads) {
                            if (!isDeeplyImmutableField(rf.desc)) {
                                FieldKey target = resolveField(rf);
                                if (target != null) {
                                    exposedMutableFields.computeIfAbsent(writer, k -> new TreeSet<>()).add(target);
                                }
                            }
                        }
                    }
                }
            }
            for (Map.Entry<FieldKey, Set<MethodKey>> e : explicitWriters.entrySet()) {
                FieldKey field = e.getKey();
                Set<MethodKey> visited = new HashSet<>(e.getValue());
                Deque<MethodKey> queue = new ArrayDeque<>(e.getValue());
                while (!queue.isEmpty()) {
                    MethodKey cur = queue.removeFirst();
                    for (MethodKey caller : callersOf.getOrDefault(cur, Set.of())) {
                        if (visited.add(caller)) {
                            fieldWriters.computeIfAbsent(field, k -> new TreeSet<>()).add(caller);
                            queue.add(caller);
                        }
                    }
                }
            }
            boolean propagated = true;
            while (propagated) {
                propagated = false;
                for (Map.Entry<MethodKey, Set<FieldKey>> e : new ArrayList<>(exposedMutableFields.entrySet())) {
                    for (MethodKey caller : callersOf.getOrDefault(e.getKey(), Set.of())) {
                        if (returnsMutableRef(caller.desc)) {
                            Set<FieldKey> dst = exposedMutableFields.computeIfAbsent(caller, k -> new TreeSet<>());
                            if (dst.addAll(e.getValue())) {
                                propagated = true;
                            }
                        }
                    }
                }
            }
            Map<FieldKey, Set<MethodKey>> gettersByField = new HashMap<>();
            for (Map.Entry<MethodKey, Set<FieldKey>> e : exposedMutableFields.entrySet()) {
                for (FieldKey f : e.getValue()) {
                    gettersByField.computeIfAbsent(f, k -> new TreeSet<>()).add(e.getKey());
                }
            }
            for (Map.Entry<FieldKey, Set<MethodKey>> e : gettersByField.entrySet()) {
                FieldKey field = e.getKey();
                Set<MethodKey> getters = e.getValue();
                Set<MethodKey> pureGetters = computePureGetters(getters);
                Set<MethodKey> visitedCallers = new HashSet<>();
                Deque<MethodKey> queue = new ArrayDeque<>();
                for (MethodKey g : getters) {
                    for (MethodKey caller : callersOf.getOrDefault(g, Set.of())) {
                        if (visitedCallers.add(caller)) {
                            queue.add(caller);
                        }
                    }
                }
                while (!queue.isEmpty()) {
                    MethodKey caller = queue.removeFirst();
                    ClassInfo cc = classes.get(caller.owner);
                    MethodInfo cm = cc == null ? null : cc.methods.get(caller.name + caller.desc);
                    if (cm != null && (cm.hasArrayStore || !cm.fieldWrites.isEmpty() || hasNonGetterCall(cm, pureGetters))) {
                        fieldWriters.computeIfAbsent(field, k -> new TreeSet<>()).add(caller);
                    }
                    for (MethodKey next : callersOf.getOrDefault(caller, Set.of())) {
                        if (visitedCallers.add(next)) {
                            queue.add(next);
                        }
                    }
                }
            }
            this.allClassesDigest = computeAllClassesDigest(classes);
        }

        private Set<MethodKey> computePureGetters(Set<MethodKey> getters) {
            Set<MethodKey> pure = new HashSet<>();
            for (MethodKey g : getters) {
                ClassInfo gc = classes.get(g.owner);
                MethodInfo gm = gc == null ? null : gc.methods.get(g.name + g.desc);
                if (gm != null && !gm.hasArrayStore && gm.fieldWrites.isEmpty()) {
                    pure.add(g);
                }
            }
            boolean changed = true;
            while (changed) {
                changed = false;
                for (MethodKey g : new ArrayList<>(pure)) {
                    MethodInfo gm = classes.get(g.owner).methods.get(g.name + g.desc);
                    if (hasNonGetterCall(gm, pure)) {
                        pure.remove(g);
                        changed = true;
                    }
                }
            }
            return pure;
        }

        private static String computeAllClassesDigest(Map<String, ClassInfo> classes) {
            MessageDigest md = sha256();
            for (ClassInfo c : classes.values()) {
                update(md, "C:" + c.name + "=" + c.headerHash + "|" + c.fieldsHash + "\n");
                for (FieldInfo f : c.fields.values()) {
                    update(md, "F:" + f.name + ":" + f.desc + "=" + f.ownHash + "\n");
                }
                for (MethodInfo m : c.methods.values()) {
                    update(md, "M:" + m.name + m.desc + "=" + m.ownHash + "\n");
                }
            }
            return hex(md);
        }

        private static boolean isReflectiveCall(MethodKey call) {
            if (call.owner.startsWith("java/lang/reflect/")
                    || call.owner.startsWith("java/lang/invoke/MethodHandle")
                    || "java/lang/invoke/VarHandle".equals(call.owner)) {
                return true;
            }
            return "java/lang/Class".equals(call.owner) && switch (call.name) {
                case "forName", "getMethod", "getDeclaredMethod", "getMethods", "getDeclaredMethods",
                        "getConstructor", "getDeclaredConstructor", "getConstructors", "getDeclaredConstructors",
                        "getField", "getDeclaredField", "getFields", "getDeclaredFields", "newInstance" -> true;
                default -> false;
            };
        }

        private static boolean isPureScalarJdkQuery(MethodKey call) {
            if ("java/lang/Object".equals(call.owner) && "<init>".equals(call.name)) {
                return true;
            }
            return switch (call.owner) {
                case "java/util/Collection", "java/util/List", "java/util/Set", "java/util/Map" ->
                        ("size".equals(call.name) && "()I".equals(call.desc))
                                || ("isEmpty".equals(call.name) && "()Z".equals(call.desc));
                case "java/util/concurrent/atomic/AtomicInteger" -> "get".equals(call.name) && "()I".equals(call.desc);
                case "java/util/concurrent/atomic/AtomicLong" -> "get".equals(call.name) && "()J".equals(call.desc);
                case "java/util/concurrent/atomic/AtomicBoolean" -> "get".equals(call.name) && "()Z".equals(call.desc);
                default -> false;
            };
        }

        private boolean hasNonGetterCall(MethodInfo m, Set<MethodKey> getters) {
            for (MethodKey call : m.calls) {
                List<MethodKey> resolved = resolveMethods(call);
                if (resolved.isEmpty()) {
                    return true;
                }
                for (MethodKey target : resolved) {
                    if (!getters.contains(target)) {
                        return true;
                    }
                }
            }
            return false;
        }

        static MethodGraph load(List<Path> dirs, String pkgPrefix) throws IOException {
            Map<String, ClassInfo> map = new TreeMap<>();
            for (Path dir : dirs) {
                if (!Files.isDirectory(dir)) {
                    continue;
                }
                List<Path> classFiles;
                try (Stream<Path> s = Files.walk(dir)) {
                    classFiles = s.filter(p -> p.toString().endsWith(".class") && Files.isRegularFile(p))
                            .sorted().toList();
                }
                for (Path cf : classFiles) {
                    ClassInfo info = parseClass(Files.readAllBytes(cf), cf.toString());
                    if (pkgPrefix.isEmpty() || info.name.startsWith(pkgPrefix)) {
                        map.putIfAbsent(info.name, info);
                    }
                }
            }
            return new MethodGraph(map);
        }

        MethodSig methodSignature(MethodKey root) {
            MethodSig cached = sigCache.get(root);
            if (cached != null) {
                return cached;
            }
            ClassInfo rootClass = classes.get(root.owner);
            if (rootClass == null || !rootClass.methods.containsKey(root.name + root.desc)) {
                return null;
            }
            MessageDigest md = sha256();
            Set<MethodKey> seenMethods = new HashSet<>();
            Set<FieldKey> seenFields = new HashSet<>();
            Set<String> seenTypes = new TreeSet<>();
            Deque<MethodKey> mQueue = new ArrayDeque<>();
            Deque<FieldKey> fQueue = new ArrayDeque<>();
            Set<String> objectHooksChecked = new HashSet<>();
            boolean hasExternalCall = false;
            boolean hasReflectiveCall = false;
            mQueue.add(root);
            while (!mQueue.isEmpty() || !fQueue.isEmpty()) {
                while (!mQueue.isEmpty()) {
                    MethodKey mk = mQueue.removeFirst();
                    for (MethodKey resolved : resolveMethods(mk)) {
                        if (!seenMethods.add(resolved)) {
                            continue;
                        }
                        ClassInfo ci = classes.get(resolved.owner);
                        MethodInfo mi = ci.methods.get(resolved.name + resolved.desc);
                        addClassAndSigTypes(ci.name, seenTypes);
                        update(md, "M:" + ci.name + "." + mi.name + mi.desc + "=" + mi.ownHash + "\n");
                        for (MethodKey call : mi.calls) {
                            if (isReflectiveCall(call)) {
                                hasReflectiveCall = true;
                            }
                            if (!classes.containsKey(call.owner)
                                    && !("java/lang/Object".equals(call.owner) && "<init>".equals(call.name))) {
                                hasExternalCall = true;
                            }
                        }
                        mQueue.addAll(mi.calls);
                        fQueue.addAll(mi.fieldReads);
                        for (FieldKey wf : mi.fieldWrites) {
                            FieldKey target = resolveField(wf);
                            if (target != null) {
                                addClassAndSigTypes(target.owner, seenTypes);
                                FieldInfo fi = classes.get(target.owner).fields.get(target.name + ":" + target.desc);
                                addTypeSet(fi.types, seenTypes);
                            }
                        }
                        addTypeSet(mi.types, seenTypes);
                    }
                }
                while (!fQueue.isEmpty()) {
                    FieldKey fk = fQueue.removeFirst();
                    FieldKey resolved = resolveField(fk);
                    if (resolved == null || !seenFields.add(resolved)) {
                        continue;
                    }
                    ClassInfo ci = classes.get(resolved.owner);
                    FieldInfo fi = ci.fields.get(resolved.name + ":" + resolved.desc);
                    addClassAndSigTypes(ci.name, seenTypes);
                    addTypeSet(fi.types, seenTypes);
                    update(md, "F:" + ci.name + "." + fi.name + ":" + fi.desc + "=" + fi.ownHash + "\n");
                    mQueue.addAll(fieldWriters.getOrDefault(resolved, Set.of()));
                }
                if (hasExternalCall) {
                    for (String t : new ArrayList<>(seenTypes)) {
                        if (!objectHooksChecked.add(t)) {
                            continue;
                        }
                        Set<String> family = new TreeSet<>();
                        family.add(t);
                        collectSubtypes(t, family);
                        for (String member : family) {
                            ClassInfo mc = classes.get(member);
                            if (mc == null) {
                                continue;
                            }
                            boolean includeAll = hasExternalCallbackContract(member) || !member.equals(root.owner);
                            for (MethodInfo hm : mc.methods.values()) {
                                if (hm.isStatic() || (hm.flags & 0x0002) != 0
                                        || "<init>".equals(hm.name) || "<clinit>".equals(hm.name)) {
                                    continue;
                                }
                                if (includeAll || hm.hasAnnotations || isObjectHook(hm.name, hm.desc)) {
                                    mQueue.add(new MethodKey(member, hm.name, hm.desc));
                                }
                            }
                        }
                    }
                }
            }
            for (String t : seenTypes) {
                ClassInfo tc = classes.get(t);
                update(md, "C:" + t + "=" + tc.headerHash + "|" + tc.fieldsHash + "\n");
            }
            if (hasReflectiveCall) {
                update(md, "REFLECT:" + allClassesDigest + "\n");
            }
            MethodSig sig = new MethodSig(hex(md), Set.copyOf(seenTypes));
            sigCache.put(root, sig);
            return sig;
        }
        void addClassAndSigTypes(String typeName, Set<String> out) {
            ClassInfo ci = classes.get(typeName);
            if (ci == null) {
                return;
            }
            if (out.add(typeName)) {
                addSupertypes(typeName, out);
                addTypeSet(ci.sigTypes, out);
            }
        }

        void addTypeSet(Set<String> types, Set<String> out) {
            for (String t : types) {
                if (classes.containsKey(t)) {
                    addClassAndSigTypes(t, out);
                }
            }
        }

        static boolean isObjectHook(String name, String desc) {
            return ("equals".equals(name) && "(Ljava/lang/Object;)Z".equals(desc))
                    || ("hashCode".equals(name) && "()I".equals(desc))
                    || ("toString".equals(name) && "()Ljava/lang/String;".equals(desc));
        }

        boolean hasExternalCallbackContract(String typeName) {
            return hasExternalCallbackContract(typeName, new HashSet<>());
        }

        boolean hasExternalCallbackContract(String typeName, Set<String> visited) {
            if (typeName == null || !visited.add(typeName)) {
                return false;
            }
            ClassInfo ci = classes.get(typeName);
            if (ci == null) {
                return false;
            }
            if (ci.superName != null && !"java/lang/Object".equals(ci.superName)) {
                if (!classes.containsKey(ci.superName) || hasExternalCallbackContract(ci.superName, visited)) {
                    return true;
                }
            }
            for (String itf : ci.interfaces) {
                if (!classes.containsKey(itf) || hasExternalCallbackContract(itf, visited)) {
                    return true;
                }
            }
            return false;
        }

        void addSupertypes(String typeName, Set<String> out) {
            ClassInfo ci = classes.get(typeName);
            if (ci == null) {
                return;
            }
            if (ci.superName != null && classes.containsKey(ci.superName) && out.add(ci.superName)) {
                addSupertypes(ci.superName, out);
                addTypeSet(classes.get(ci.superName).sigTypes, out);
            }
            for (String itf : ci.interfaces) {
                if (classes.containsKey(itf) && out.add(itf)) {
                    addSupertypes(itf, out);
                    addTypeSet(classes.get(itf).sigTypes, out);
                }
            }
        }

        List<MethodKey> resolveMethods(MethodKey ref) {
            List<MethodKey> cached = resolvedMethodsCache.get(ref);
            if (cached != null) {
                return cached;
            }
            List<MethodKey> computed = computeResolveMethods(ref);
            resolvedMethodsCache.put(ref, computed);
            return computed;
        }

        private List<MethodKey> computeResolveMethods(MethodKey ref) {
            Set<MethodKey> found = new TreeSet<>();
            if (!classes.containsKey(ref.owner)) {
                if ("<init>".equals(ref.name) || "<clinit>".equals(ref.name)) {
                    return List.of();
                }
                Set<String> candidates = new TreeSet<>();
                collectSubtypes(ref.owner, candidates);
                for (String sub : candidates) {
                    List<MethodKey> subFound = new ArrayList<>();
                    collectSuperMethods(sub, ref.name, ref.desc, new HashSet<>(), subFound);
                    for (MethodKey mk : subFound) {
                        ClassInfo sc = classes.get(mk.owner);
                        MethodInfo sm = sc == null ? null : sc.methods.get(mk.name + mk.desc);
                        if (sm != null && !sm.isStatic() && (sm.flags & 0x0002) == 0) {
                            found.add(mk);
                        }
                    }
                }
                return new ArrayList<>(found);
            }
            List<MethodKey> decls = new ArrayList<>();
            collectSuperMethods(ref.owner, ref.name, ref.desc, new HashSet<>(), decls);
            found.addAll(decls);
            if (!"<init>".equals(ref.name) && !"<clinit>".equals(ref.name)) {
                boolean anyNonStatic = decls.isEmpty() || decls.stream().anyMatch(d -> {
                    MethodInfo dm = classes.get(d.owner).methods.get(d.name + d.desc);
                    return dm == null || !dm.isStatic();
                });
                if (anyNonStatic) {
                    Set<String> subs = new TreeSet<>();
                    collectSubtypes(ref.owner, subs);
                    for (String sub : subs) {
                        List<MethodKey> subFound = new ArrayList<>();
                        collectSuperMethods(sub, ref.name, ref.desc, new HashSet<>(), subFound);
                        found.addAll(subFound);
                    }
                }
            }
            return new ArrayList<>(found);
        }

        void collectSuperMethods(String owner, String name, String desc, Set<String> visited, List<MethodKey> out) {
            if (owner == null || !visited.add(owner)) {
                return;
            }
            ClassInfo ci = classes.get(owner);
            if (ci == null) {
                return;
            }
            if (ci.methods.containsKey(name + desc)) {
                out.add(new MethodKey(owner, name, desc));
            }
            collectSuperMethods(ci.superName, name, desc, visited, out);
            for (String itf : ci.interfaces) {
                collectSuperMethods(itf, name, desc, visited, out);
            }
        }

        void collectSubtypes(String owner, Set<String> out) {
            for (String sub : directSubtypes.getOrDefault(owner, Set.of())) {
                if (out.add(sub)) {
                    collectSubtypes(sub, out);
                }
            }
        }

        FieldKey resolveField(FieldKey ref) {
            return findSuperField(ref.owner, ref.name, ref.desc, new HashSet<>());
        }

        FieldKey findSuperField(String owner, String name, String desc, Set<String> visited) {
            if (owner == null || !visited.add(owner)) {
                return null;
            }
            ClassInfo ci = classes.get(owner);
            if (ci == null) {
                return null;
            }
            if (ci.fields.containsKey(name + ":" + desc)) {
                return new FieldKey(owner, name, desc);
            }
            FieldKey sup = findSuperField(ci.superName, name, desc, visited);
            if (sup != null) {
                return sup;
            }
            for (String itf : ci.interfaces) {
                FieldKey f = findSuperField(itf, name, desc, visited);
                if (f != null) {
                    return f;
                }
            }
            return null;
        }
    }
    record RawMember(int flags, String name, String desc, List<AttrBytes> attrs) {
    }

    record AttrBytes(String name, byte[] data) {
    }

    record CpClass(int nameIdx) {
    }

    record CpString(int utf8Idx) {
    }

    record CpRef(int tag, int classIdx, int natIdx) {
    }

    record CpNat(int nameIdx, int descIdx) {
    }

    record CpHandle(int kind, int refIdx) {
    }

    record CpMethodType(int descIdx) {
    }

    record CpIndy(int tag, int bsmIdx, int natIdx) {
    }

    record Bsm(int mhIdx, List<Integer> args) {
    }

    record CodeDigest(String hash, List<MethodKey> calls, List<FieldKey> fieldReads, List<FieldKey> fieldWrites,
                      Set<String> types, boolean hasTypeAnnotations, boolean hasArrayStore) {
    }

    record FieldInfo(int flags, String name, String desc, String ownHash, Set<String> types) {
    }

    record MethodInfo(int flags, String name, String desc, boolean hasCode, boolean hasAnnotations, String ownHash,
                      List<MethodKey> calls, List<FieldKey> fieldReads, List<FieldKey> fieldWrites, Set<String> types,
                      boolean hasArrayStore) {
        boolean isStatic() {
            return (flags & 0x0008) != 0;
        }
    }

    record ClassInfo(String name, String superName, List<String> interfaces, String headerHash, String fieldsHash,
                     Set<String> sigTypes, Map<String, FieldInfo> fields, Map<String, MethodInfo> methods) {
    }

    static ClassInfo parseClass(byte[] bytes, String where) throws IOException {
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
            if (in.readInt() != 0xCAFEBABE) {
                throw new IOException("not a class file");
            }
            skip(in, 4);
            Object[] cp = new Object[in.readUnsignedShort()];
            for (int i = 1; i < cp.length; i++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> cp[i] = in.readUTF();
                    case 3 -> cp[i] = in.readInt();
                    case 4 -> cp[i] = Float.floatToRawIntBits(in.readFloat());
                    case 5 -> {
                        cp[i] = in.readLong();
                        i++;
                    }
                    case 6 -> {
                        cp[i] = Double.doubleToRawLongBits(in.readDouble());
                        i++;
                    }
                    case 7, 19, 20 -> cp[i] = new CpClass(in.readUnsignedShort());
                    case 8 -> cp[i] = new CpString(in.readUnsignedShort());
                    case 9, 10, 11 -> cp[i] = new CpRef(tag, in.readUnsignedShort(), in.readUnsignedShort());
                    case 12 -> cp[i] = new CpNat(in.readUnsignedShort(), in.readUnsignedShort());
                    case 15 -> cp[i] = new CpHandle(in.readUnsignedByte(), in.readUnsignedShort());
                    case 16 -> cp[i] = new CpMethodType(in.readUnsignedShort());
                    case 17, 18 -> cp[i] = new CpIndy(tag, in.readUnsignedShort(), in.readUnsignedShort());
                    default -> throw new IOException("unknown constant pool tag " + tag);
                }
            }
            int classFlags = in.readUnsignedShort();
            String thisClass = cpClass(cp, in.readUnsignedShort());
            int superIdx = in.readUnsignedShort();
            String superClass = superIdx == 0 ? null : cpClass(cp, superIdx);
            List<String> interfaces = new ArrayList<>();
            for (int n = in.readUnsignedShort(); n > 0; n--) {
                interfaces.add(cpClass(cp, in.readUnsignedShort()));
            }
            List<RawMember> rawFields = readRawMembers(in, cp);
            List<RawMember> rawMethods = readRawMembers(in, cp);
            List<AttrBytes> classAttrs = readRawAttrs(in, cp);
            List<Bsm> bsms = new ArrayList<>();
            Map<String, String> classAnns = new TreeMap<>();
            List<String> classTypeAnns = new ArrayList<>();
            List<String> extraClassAttrs = new ArrayList<>();
            String classSig = "";
            Set<String> classSigTypes = new TreeSet<>();
            for (AttrBytes attr : classAttrs) {
                switch (attr.name) {
                    case "BootstrapMethods" -> {
                        DataInputStream a = new DataInputStream(new ByteArrayInputStream(attr.data));
                        for (int n = a.readUnsignedShort(); n > 0; n--) {
                            int mh = a.readUnsignedShort();
                            List<Integer> bsmArgs = new ArrayList<>();
                            for (int k = a.readUnsignedShort(); k > 0; k--) {
                                bsmArgs.add(a.readUnsignedShort());
                            }
                            bsms.add(new Bsm(mh, bsmArgs));
                        }
                    }
                    case "Signature" -> {
                        classSig = readSignatureAttr(attr.data, cp);
                        addDescriptorTypes(classSig, classSigTypes);
                    }
                    case "RuntimeVisibleAnnotations", "RuntimeInvisibleAnnotations" ->
                            readAnnotations(attr.data, cp, classAnns);
                    case "RuntimeVisibleTypeAnnotations", "RuntimeInvisibleTypeAnnotations" ->
                            readTypeAnnotations(attr.data, cp, classTypeAnns, classSigTypes);
                    case "Record" -> extraClassAttrs.add("Record:" + readRecordAttr(attr.data, cp, classSigTypes));
                    case "PermittedSubclasses" ->
                            extraClassAttrs.add("Permitted:" + readClassListAttr(attr.data, cp));
                    case "NestHost" -> {
                        DataInputStream a = new DataInputStream(new ByteArrayInputStream(attr.data));
                        extraClassAttrs.add("NestHost:" + cpClass(cp, a.readUnsignedShort()));
                    }
                    case "NestMembers" -> extraClassAttrs.add("NestMembers:" + readClassListAttr(attr.data, cp));
                    default -> {
                    }
                }
            }
            classTypeAnns.sort(String::compareTo);
            extraClassAttrs.sort(String::compareTo);
            Map<String, FieldInfo> fields = new LinkedHashMap<>();
            MessageDigest fieldsMd = sha256();
            List<String> fieldEntries = new ArrayList<>();
            for (RawMember rf : rawFields) {
                Map<String, String> anns = new TreeMap<>();
                List<String> typeAnns = new ArrayList<>();
                String sig = "";
                String constVal = "";
                Set<String> fTypes = new TreeSet<>();
                addDescriptorTypes(rf.desc, fTypes);
                for (AttrBytes attr : rf.attrs) {
                    switch (attr.name) {
                        case "RuntimeVisibleAnnotations", "RuntimeInvisibleAnnotations" ->
                                readAnnotations(attr.data, cp, anns);
                        case "RuntimeVisibleTypeAnnotations", "RuntimeInvisibleTypeAnnotations" ->
                                readTypeAnnotations(attr.data, cp, typeAnns, fTypes);
                        case "Signature" -> {
                            sig = readSignatureAttr(attr.data, cp);
                            addDescriptorTypes(sig, fTypes);
                        }
                        case "ConstantValue" -> {
                            DataInputStream a = new DataInputStream(new ByteArrayInputStream(attr.data));
                            constVal = cpSymbolic(cp, bsms, a.readUnsignedShort(), new ArrayList<>(),
                                    new ArrayList<>(), new ArrayList<>(), new TreeSet<>());
                        }
                        default -> {
                        }
                    }
                }
                typeAnns.sort(String::compareTo);
                MessageDigest fmd = sha256();
                update(fmd, (rf.flags & FIELD_FLAGS_MASK) + "|" + rf.name + "|" + rf.desc + "|" + sig
                        + "|" + anns + "|" + typeAnns + "|" + constVal);
                String fHash = hex(fmd);
                fields.put(rf.name + ":" + rf.desc, new FieldInfo(rf.flags, rf.name, rf.desc, fHash, fTypes));
                fieldEntries.add(rf.name + ":" + rf.desc + "=" + fHash);
            }
            fieldEntries.sort(String::compareTo);
            for (String fe : fieldEntries) {
                update(fieldsMd, fe + "\n");
            }
            Map<String, MethodInfo> methods = new LinkedHashMap<>();
            for (RawMember rm : rawMethods) {
                Map<String, String> anns = new TreeMap<>();
                List<String> paramAnns = new ArrayList<>();
                List<String> typeAnns = new ArrayList<>();
                List<String> exceptions = new ArrayList<>();
                String sig = "";
                String annDefault = "";
                String methodParams = "";
                byte[] codeAttr = null;
                boolean hasParamAnns = false;
                Set<String> mTypes = new TreeSet<>();
                addDescriptorTypes(rm.desc, mTypes);
                for (AttrBytes attr : rm.attrs) {
                    switch (attr.name) {
                        case "RuntimeVisibleAnnotations", "RuntimeInvisibleAnnotations" ->
                                readAnnotations(attr.data, cp, anns);
                        case "RuntimeVisibleParameterAnnotations", "RuntimeInvisibleParameterAnnotations" -> {
                            String pa = readParameterAnnotations(attr.data, cp);
                            paramAnns.add(pa);
                            if (pa.contains("=")) {
                                hasParamAnns = true;
                            }
                        }
                        case "RuntimeVisibleTypeAnnotations", "RuntimeInvisibleTypeAnnotations" ->
                                readTypeAnnotations(attr.data, cp, typeAnns, mTypes);
                        case "Signature" -> {
                            sig = readSignatureAttr(attr.data, cp);
                            addDescriptorTypes(sig, mTypes);
                        }
                        case "Exceptions" -> exceptions = readClassListAttr(attr.data, cp);
                        case "AnnotationDefault" ->
                                annDefault = readElementValue(new DataInputStream(new ByteArrayInputStream(attr.data)), cp);
                        case "MethodParameters" -> methodParams = readMethodParameters(attr.data, cp);
                        case "Code" -> codeAttr = attr.data;
                        default -> {
                        }
                    }
                }
                typeAnns.sort(String::compareTo);
                CodeDigest cd = codeAttr == null
                        ? new CodeDigest("NO_CODE", List.of(), List.of(), List.of(), new TreeSet<>(), false, false)
                        : decodeMethodCode(codeAttr, cp, bsms);
                mTypes.addAll(cd.types);
                boolean hasAnns = !anns.isEmpty() || hasParamAnns || !typeAnns.isEmpty() || cd.hasTypeAnnotations;
                MessageDigest mmd = sha256();
                update(mmd, (rm.flags & METHOD_FLAGS_MASK) + "|" + rm.name + "|" + rm.desc + "|" + sig + "|" + anns
                        + "|" + paramAnns + "|" + typeAnns + "|" + exceptions + "|" + annDefault + "|" + methodParams
                        + "|" + cd.hash);
                methods.put(rm.name + rm.desc, new MethodInfo(rm.flags, rm.name, rm.desc, codeAttr != null, hasAnns,
                        hex(mmd), cd.calls, cd.fieldReads, cd.fieldWrites, mTypes, cd.hasArrayStore));
            }
            MessageDigest hmd = sha256();
            update(hmd, (classFlags & CLASS_FLAGS_MASK) + "|" + thisClass + "|" + Objects.toString(superClass, "")
                    + "|" + interfaces + "|" + classSig + "|" + classAnns + "|" + classTypeAnns + "|" + extraClassAttrs);
            return new ClassInfo(thisClass, superClass, interfaces, hex(hmd), hex(fieldsMd),
                    classSigTypes, fields, methods);
        } catch (IOException | RuntimeException e) {
            throw new IOException("cannot parse class " + where + ": " + e.getMessage(), e);
        }
    }
    private static CodeDigest decodeMethodCode(byte[] codeAttr, Object[] cp, List<Bsm> bsms) throws IOException {
        DataInputStream a = new DataInputStream(new ByteArrayInputStream(codeAttr));
        skip(a, 4);
        byte[] code = readBytes(a, a.readInt());
        int[] pcToInsn = new int[code.length + 1];
        java.util.Arrays.fill(pcToInsn, -1);
        int insnCount = 0;
        for (int pc = 0; pc < code.length; ) {
            pcToInsn[pc] = insnCount++;
            pc += instructionLength(code, pc);
        }
        pcToInsn[code.length] = insnCount;

        MessageDigest md = sha256();
        List<MethodKey> calls = new ArrayList<>();
        List<FieldKey> fieldReads = new ArrayList<>();
        List<FieldKey> fieldWrites = new ArrayList<>();
        Set<String> types = new TreeSet<>();
        boolean hasArrayStore = false;
        int idx = 0;
        for (int pc = 0; pc < code.length; ) {
            int op = code[pc] & 0xFF;
            int len = instructionLength(code, pc);
            if (op >= 0x4F && op <= 0x56) {
                hasArrayStore = true;
            }
            switch (op) {
                case 0x12 -> update(md, idx + ":ldc:"
                        + cpSymbolic(cp, bsms, code[pc + 1] & 0xFF, calls, fieldReads, fieldWrites, types) + ";");
                case 0x13, 0x14 -> update(md, idx + ":ldc:"
                        + cpSymbolic(cp, bsms, u2(code, pc + 1), calls, fieldReads, fieldWrites, types) + ";");
                case 0x99, 0x9A, 0x9B, 0x9C, 0x9D, 0x9E, 0x9F, 0xA0, 0xA1, 0xA2, 0xA3, 0xA4, 0xA5, 0xA6, 0xA7, 0xA8,
                        0xC6, 0xC7 -> update(md, idx + ":br" + op + ":" + targetInsn(pcToInsn, pc + s2(code, pc + 1)) + ";");
                case 0xC8, 0xC9 -> update(md, idx + ":brw" + op + ":"
                        + targetInsn(pcToInsn, pc + s4(code, pc + 1)) + ";");
                case 0xAA -> {
                    int p = pc + 1 + ((4 - ((pc + 1) & 3)) & 3);
                    int def = targetInsn(pcToInsn, pc + s4(code, p));
                    int low = s4(code, p + 4);
                    int high = s4(code, p + 8);
                    update(md, idx + ":tsw:" + def + ":" + low + ":" + high);
                    int count = high - low + 1;
                    for (int i = 0; i < count; i++) {
                        update(md, "," + targetInsn(pcToInsn, pc + s4(code, p + 12 + i * 4)));
                    }
                    update(md, ";");
                }
                case 0xAB -> {
                    int p = pc + 1 + ((4 - ((pc + 1) & 3)) & 3);
                    int def = targetInsn(pcToInsn, pc + s4(code, p));
                    int npairs = s4(code, p + 4);
                    update(md, idx + ":lsw:" + def + ":" + npairs);
                    for (int i = 0; i < npairs; i++) {
                        update(md, "," + s4(code, p + 8 + i * 8) + "->"
                                + targetInsn(pcToInsn, pc + s4(code, p + 12 + i * 8)));
                    }
                    update(md, ";");
                }
                case 0xB2, 0xB3, 0xB4, 0xB5 -> {
                    CpRef ref = (CpRef) cp[u2(code, pc + 1)];
                    String owner = cpClass(cp, ref.classIdx);
                    CpNat nat = (CpNat) cp[ref.natIdx];
                    String name = cpUtf8(cp, nat.nameIdx);
                    String desc = cpUtf8(cp, nat.descIdx);
                    FieldKey fk = new FieldKey(owner, name, desc);
                    if (op == 0xB2 || op == 0xB4) {
                        fieldReads.add(fk);
                    } else {
                        fieldWrites.add(fk);
                    }
                    addDescriptorTypes(desc, types);
                    update(md, idx + ":f" + op + ":" + owner + "." + name + ":" + desc + ";");
                }
                case 0xB6, 0xB7, 0xB8, 0xB9 -> {
                    CpRef ref = (CpRef) cp[u2(code, pc + 1)];
                    String owner = cpClass(cp, ref.classIdx);
                    CpNat nat = (CpNat) cp[ref.natIdx];
                    String name = cpUtf8(cp, nat.nameIdx);
                    String desc = cpUtf8(cp, nat.descIdx);
                    calls.add(new MethodKey(owner, name, desc));
                    addDescriptorTypes(desc, types);
                    update(md, idx + ":m" + op + ":" + owner + "." + name + desc + ";");
                }
                case 0xBA -> {
                    CpIndy indy = (CpIndy) cp[u2(code, pc + 1)];
                    CpNat nat = (CpNat) cp[indy.natIdx];
                    String name = cpUtf8(cp, nat.nameIdx);
                    String desc = cpUtf8(cp, nat.descIdx);
                    addDescriptorTypes(desc, types);
                    Bsm bsm = bsms.get(indy.bsmIdx);
                    StringBuilder sb = new StringBuilder();
                    sb.append(idx).append(":indy:").append(name).append(desc).append(':')
                            .append(cpSymbolic(cp, bsms, bsm.mhIdx, calls, fieldReads, fieldWrites, types)).append('[');
                    for (int argIdx : bsm.args) {
                        sb.append(cpSymbolic(cp, bsms, argIdx, calls, fieldReads, fieldWrites, types)).append(',');
                    }
                    sb.append("];");
                    update(md, sb.toString());
                }
                case 0xBB, 0xBD, 0xC0, 0xC1 -> {
                    String cls = cpClass(cp, u2(code, pc + 1));
                    addInternalType(cls, types);
                    update(md, idx + ":t" + op + ":" + cls + ";");
                }
                case 0xC5 -> {
                    String cls = cpClass(cp, u2(code, pc + 1));
                    addInternalType(cls, types);
                    update(md, idx + ":multi:" + cls + ":" + (code[pc + 3] & 0xFF) + ";");
                }
                default -> {
                    update(md, idx + ":raw:");
                    md.update(code, pc, len);
                    update(md, ";");
                }
            }
            pc += len;
            idx++;
        }
        update(md, "|exc:");
        for (int n = a.readUnsignedShort(); n > 0; n--) {
            int spc = targetInsn(pcToInsn, a.readUnsignedShort());
            int epc = targetInsn(pcToInsn, a.readUnsignedShort());
            int hpc = targetInsn(pcToInsn, a.readUnsignedShort());
            int ctype = a.readUnsignedShort();
            String cname = ctype == 0 ? "*" : cpClass(cp, ctype);
            if (ctype != 0) {
                types.add(cname);
            }
            update(md, spc + "-" + epc + "->" + hpc + ":" + cname + ";");
        }
        List<String> codeTypeAnns = new ArrayList<>();
        for (AttrBytes attr : readRawAttrs(a, cp)) {
            switch (attr.name) {
                case "LocalVariableTable", "LocalVariableTypeTable" -> readLocalVarTypes(attr.data, cp, types);
                case "RuntimeVisibleTypeAnnotations", "RuntimeInvisibleTypeAnnotations" ->
                        readTypeAnnotations(attr.data, cp, codeTypeAnns, types);
                default -> {
                }
            }
        }
        codeTypeAnns.sort(String::compareTo);
        if (!codeTypeAnns.isEmpty()) {
            update(md, "|tann:" + codeTypeAnns);
        }
        return new CodeDigest(hex(md), calls, fieldReads, fieldWrites, types, !codeTypeAnns.isEmpty(), hasArrayStore);
    }

    private static int targetInsn(int[] pcToInsn, int pc) {
        return (pc >= 0 && pc < pcToInsn.length && pcToInsn[pc] >= 0) ? pcToInsn[pc] : -1000 - pc;
    }
    private static int instructionLength(byte[] code, int pc) throws IOException {
        int op = code[pc] & 0xFF;
        return switch (op) {
            case 0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F,
                    0x1A, 0x1B, 0x1C, 0x1D, 0x1E, 0x1F, 0x20, 0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28, 0x29,
                    0x2A, 0x2B, 0x2C, 0x2D, 0x2E, 0x2F, 0x30, 0x31, 0x32, 0x33, 0x34, 0x35,
                    0x3B, 0x3C, 0x3D, 0x3E, 0x3F, 0x40, 0x41, 0x42, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49, 0x4A,
                    0x4B, 0x4C, 0x4D, 0x4E, 0x4F, 0x50, 0x51, 0x52, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A,
                    0x5B, 0x5C, 0x5D, 0x5E, 0x5F, 0x60, 0x61, 0x62, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6A,
                    0x6B, 0x6C, 0x6D, 0x6E, 0x6F, 0x70, 0x71, 0x72, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7A,
                    0x7B, 0x7C, 0x7D, 0x7E, 0x7F, 0x80, 0x81, 0x82, 0x83,
                    0x85, 0x86, 0x87, 0x88, 0x89, 0x8A, 0x8B, 0x8C, 0x8D, 0x8E, 0x8F, 0x90, 0x91, 0x92, 0x93, 0x94,
                    0x95, 0x96, 0x97, 0x98, 0xAC, 0xAD, 0xAE, 0xAF, 0xB0, 0xB1, 0xBE, 0xBF, 0xC2, 0xC3 -> 1;
            case 0x10, 0x12, 0x15, 0x16, 0x17, 0x18, 0x19, 0x36, 0x37, 0x38, 0x39, 0x3A, 0xA9, 0xBC -> 2;
            case 0x11, 0x13, 0x14, 0x84, 0x99, 0x9A, 0x9B, 0x9C, 0x9D, 0x9E, 0x9F, 0xA0, 0xA1, 0xA2, 0xA3, 0xA4,
                    0xA5, 0xA6, 0xA7, 0xA8, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6, 0xB7, 0xB8, 0xBB, 0xBD, 0xC0, 0xC1,
                    0xC6, 0xC7 -> 3;
            case 0xC5 -> 4;
            case 0xB9, 0xBA, 0xC8, 0xC9 -> 5;
            case 0xC4 -> (code[pc + 1] & 0xFF) == 0x84 ? 6 : 4;
            case 0xAA -> {
                int pad = (4 - ((pc + 1) & 3)) & 3;
                int p = pc + 1 + pad;
                long count = (long) s4(code, p + 8) - (long) s4(code, p + 4) + 1L;
                yield 1 + pad + 12 + Math.toIntExact(count * 4L);
            }
            case 0xAB -> {
                int pad = (4 - ((pc + 1) & 3)) & 3;
                int p = pc + 1 + pad;
                long npairs = s4(code, p + 4);
                yield 1 + pad + 8 + Math.toIntExact(npairs * 8L);
            }
            default -> throw new IOException("unknown JVM opcode 0x" + Integer.toHexString(op));
        };
    }

    private static String cpSymbolic(Object[] cp, List<Bsm> bsms, int idx, List<MethodKey> calls,
                                     List<FieldKey> fieldReads, List<FieldKey> fieldWrites,
                                     Set<String> types) throws IOException {
        Object entry = cp[idx];
        if (entry instanceof String s) {
            return "U:" + s;
        }
        if (entry instanceof Integer n) {
            return "I:" + n;
        }
        if (entry instanceof Long l) {
            return "J:" + l;
        }
        if (entry instanceof CpString s) {
            return "S:" + cpUtf8(cp, s.utf8Idx);
        }
        if (entry instanceof CpClass c) {
            String cls = cpUtf8(cp, c.nameIdx);
            addInternalType(cls, types);
            return "C:" + cls;
        }
        if (entry instanceof CpMethodType mt) {
            String desc = cpUtf8(cp, mt.descIdx);
            addDescriptorTypes(desc, types);
            return "MT:" + desc;
        }
        if (entry instanceof CpHandle mh) {
            CpRef ref = (CpRef) cp[mh.refIdx];
            String owner = cpClass(cp, ref.classIdx);
            CpNat nat = (CpNat) cp[ref.natIdx];
            String name = cpUtf8(cp, nat.nameIdx);
            String desc = cpUtf8(cp, nat.descIdx);
            addDescriptorTypes(desc, types);
            if (mh.kind == 1 || mh.kind == 2) {
                fieldReads.add(new FieldKey(owner, name, desc));
            } else if (mh.kind == 3 || mh.kind == 4) {
                fieldWrites.add(new FieldKey(owner, name, desc));
            } else {
                calls.add(new MethodKey(owner, name, desc));
            }
            return "MH:" + mh.kind + ":" + owner + "." + name + desc;
        }
        if (entry instanceof CpIndy dyn) {
            CpNat nat = (CpNat) cp[dyn.natIdx];
            Bsm bsm = bsms.get(dyn.bsmIdx);
            StringBuilder sb = new StringBuilder("DYN:").append(cpUtf8(cp, nat.nameIdx))
                    .append(cpUtf8(cp, nat.descIdx)).append(':')
                    .append(cpSymbolic(cp, bsms, bsm.mhIdx, calls, fieldReads, fieldWrites, types)).append('[');
            for (int a : bsm.args) {
                sb.append(cpSymbolic(cp, bsms, a, calls, fieldReads, fieldWrites, types)).append(',');
            }
            return sb.append(']').toString();
        }
        throw new IOException("unexpected constant pool entry at " + idx + ": " + entry);
    }
    private static List<RawMember> readRawMembers(DataInputStream in, Object[] cp) throws IOException {
        List<RawMember> list = new ArrayList<>();
        for (int count = in.readUnsignedShort(); count > 0; count--) {
            int flags = in.readUnsignedShort();
            String name = cpUtf8(cp, in.readUnsignedShort());
            String desc = cpUtf8(cp, in.readUnsignedShort());
            list.add(new RawMember(flags, name, desc, readRawAttrs(in, cp)));
        }
        return list;
    }

    private static List<AttrBytes> readRawAttrs(DataInputStream in, Object[] cp) throws IOException {
        List<AttrBytes> attrs = new ArrayList<>();
        for (int count = in.readUnsignedShort(); count > 0; count--) {
            String name = cpUtf8(cp, in.readUnsignedShort());
            byte[] data = readBytes(in, in.readInt());
            attrs.add(new AttrBytes(name, data));
        }
        return attrs;
    }

    private static List<String> readClassListAttr(byte[] data, Object[] cp) throws IOException {
        DataInputStream a = new DataInputStream(new ByteArrayInputStream(data));
        List<String> names = new ArrayList<>();
        for (int n = a.readUnsignedShort(); n > 0; n--) {
            names.add(cpClass(cp, a.readUnsignedShort()));
        }
        names.sort(String::compareTo);
        return names;
    }

    private static String readSignatureAttr(byte[] data, Object[] cp) throws IOException {
        DataInputStream a = new DataInputStream(new ByteArrayInputStream(data));
        return cpUtf8(cp, a.readUnsignedShort());
    }

    private static String readMethodParameters(byte[] data, Object[] cp) throws IOException {
        DataInputStream a = new DataInputStream(new ByteArrayInputStream(data));
        int count = a.readUnsignedByte();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            int nameIdx = a.readUnsignedShort();
            int accessFlags = a.readUnsignedShort();
            String name = nameIdx == 0 ? "" : cpUtf8(cp, nameIdx);
            sb.append(i).append(':').append(name).append(':').append(accessFlags).append(';');
        }
        return sb.toString();
    }

    private static void readLocalVarTypes(byte[] data, Object[] cp, Set<String> types) throws IOException {
        DataInputStream a = new DataInputStream(new ByteArrayInputStream(data));
        for (int n = a.readUnsignedShort(); n > 0; n--) {
            skip(a, 6); // start_pc, length, name_index
            addDescriptorTypes(cpUtf8(cp, a.readUnsignedShort()), types);
            skip(a, 2); // index
        }
    }

    private static void readTypeAnnotations(byte[] data, Object[] cp, List<String> out,
                                            Set<String> types) throws IOException {
        DataInputStream a = new DataInputStream(new ByteArrayInputStream(data));
        for (int n = a.readUnsignedShort(); n > 0; n--) {
            int tt = a.readUnsignedByte();
            String targetNorm = switch (tt) {
                case 0x00, 0x01, 0x16 -> String.valueOf(a.readUnsignedByte());
                case 0x10, 0x17, 0x42 -> String.valueOf(a.readUnsignedShort());
                case 0x11, 0x12 -> a.readUnsignedByte() + "," + a.readUnsignedByte();
                case 0x13, 0x14, 0x15 -> "";
                case 0x40, 0x41 -> {
                    int cnt = a.readUnsignedShort();
                    for (int k = 0; k < cnt; k++) {
                        skip(a, 6); // start_pc, length, index (PC-independent normalization)
                    }
                    yield "lv";
                }
                case 0x43, 0x44, 0x45, 0x46 -> {
                    skip(a, 2); // offset (PC-independent normalization)
                    yield "off";
                }
                case 0x47, 0x48, 0x49, 0x4A, 0x4B -> {
                    skip(a, 2); // offset
                    yield "ta" + a.readUnsignedByte();
                }
                default -> throw new IOException("unknown type annotation target_type 0x" + Integer.toHexString(tt));
            };
            int pathLen = a.readUnsignedByte();
            StringBuilder tp = new StringBuilder();
            for (int k = 0; k < pathLen; k++) {
                tp.append(a.readUnsignedByte()).append(':').append(a.readUnsignedByte()).append(';');
            }
            String annType = cpUtf8(cp, a.readUnsignedShort());
            addDescriptorTypes(annType, types);
            String pairs = readElementValuePairs(a, cp);
            out.add(tt + ":" + targetNorm + "|" + tp + "|" + annType + pairs);
        }
    }

    private static String readRecordAttr(byte[] data, Object[] cp, Set<String> types) throws IOException {
        DataInputStream a = new DataInputStream(new ByteArrayInputStream(data));
        StringBuilder sb = new StringBuilder();
        for (int n = a.readUnsignedShort(); n > 0; n--) {
            String name = cpUtf8(cp, a.readUnsignedShort());
            String desc = cpUtf8(cp, a.readUnsignedShort());
            addDescriptorTypes(desc, types);
            Map<String, String> anns = new TreeMap<>();
            List<String> typeAnns = new ArrayList<>();
            String sig = "";
            for (AttrBytes attr : readRawAttrs(a, cp)) {
                switch (attr.name) {
                    case "RuntimeVisibleAnnotations", "RuntimeInvisibleAnnotations" ->
                            readAnnotations(attr.data, cp, anns);
                    case "RuntimeVisibleTypeAnnotations", "RuntimeInvisibleTypeAnnotations" ->
                            readTypeAnnotations(attr.data, cp, typeAnns, types);
                    case "Signature" -> {
                        sig = readSignatureAttr(attr.data, cp);
                        addDescriptorTypes(sig, types);
                    }
                    default -> {
                    }
                }
            }
            typeAnns.sort(String::compareTo);
            sb.append(name).append(':').append(desc).append('|').append(sig)
                    .append(anns).append(typeAnns).append(';');
        }
        return sb.toString();
    }

    private static void readAnnotations(byte[] data, Object[] cp, Map<String, String> out) throws IOException {
        DataInputStream a = new DataInputStream(new ByteArrayInputStream(data));
        for (int n = a.readUnsignedShort(); n > 0; n--) {
            String type = cpUtf8(cp, a.readUnsignedShort());
            out.put(type, readElementValuePairs(a, cp));
        }
    }

    private static String readParameterAnnotations(byte[] data, Object[] cp) throws IOException {
        DataInputStream a = new DataInputStream(new ByteArrayInputStream(data));
        int params = a.readUnsignedByte();
        StringBuilder sb = new StringBuilder();
        for (int p = 0; p < params; p++) {
            Map<String, String> map = new TreeMap<>();
            for (int n = a.readUnsignedShort(); n > 0; n--) {
                map.put(cpUtf8(cp, a.readUnsignedShort()), readElementValuePairs(a, cp));
            }
            sb.append(p).append(':').append(map).append(';');
        }
        return sb.toString();
    }

    private static String readElementValuePairs(DataInputStream a, Object[] cp) throws IOException {
        Map<String, String> pairs = new TreeMap<>();
        for (int count = a.readUnsignedShort(); count > 0; count--) {
            String name = cpUtf8(cp, a.readUnsignedShort());
            pairs.put(name, readElementValue(a, cp));
        }
        return pairs.toString();
    }

    private static String readElementValue(DataInputStream a, Object[] cp) throws IOException {
        int tag = a.readUnsignedByte();
        return switch (tag) {
            case 'B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z', 's', 'c' ->
                    (char) tag + ":" + cpConstValue(cp, a.readUnsignedShort());
            case 'e' -> "e:" + cpUtf8(cp, a.readUnsignedShort()) + "." + cpUtf8(cp, a.readUnsignedShort());
            case '@' -> "@" + cpUtf8(cp, a.readUnsignedShort()) + readElementValuePairs(a, cp);
            case '[' -> {
                List<String> items = new ArrayList<>();
                for (int n = a.readUnsignedShort(); n > 0; n--) {
                    items.add(readElementValue(a, cp));
                }
                yield items.toString();
            }
            default -> throw new IOException("unknown annotation element tag " + tag);
        };
    }
    private static String cpConstValue(Object[] cp, int idx) throws IOException {
        Object entry = cp[idx];
        if (entry instanceof String || entry instanceof Integer || entry instanceof Long) {
            return entry.toString();
        }
        if (entry instanceof CpString s) {
            return cpUtf8(cp, s.utf8Idx);
        }
        if (entry instanceof CpClass c) {
            return cpUtf8(cp, c.nameIdx);
        }
        throw new IOException("unexpected annotation constant at " + idx);
    }

    private static String cpUtf8(Object[] cp, int idx) throws IOException {
        if (idx > 0 && idx < cp.length && cp[idx] instanceof String s) {
            return s;
        }
        throw new IOException("expected UTF-8 at cp[" + idx + "]");
    }

    private static String cpClass(Object[] cp, int idx) throws IOException {
        if (idx > 0 && idx < cp.length && cp[idx] instanceof CpClass c) {
            return cpUtf8(cp, c.nameIdx);
        }
        throw new IOException("expected Class at cp[" + idx + "]");
    }

    private static void addInternalType(String internal, Set<String> types) {
        if (internal.startsWith("[")) {
            addDescriptorTypes(internal, types);
        } else {
            types.add(internal);
        }
    }

    private static void addDescriptorTypes(String desc, Set<String> types) {
        if (desc == null || desc.isEmpty()) {
            return;
        }
        int len = desc.length();
        Deque<String> outerStack = new ArrayDeque<>();
        int i = 0;
        while (i < len) {
            char c = desc.charAt(i);
            if (c == 'L') {
                int j = i + 1;
                while (j < len) {
                    char ch = desc.charAt(j);
                    if (ch == ';' || ch == '<' || ch == ':' || ch == '>' || ch == '(' || ch == ')') {
                        break;
                    }
                    j++;
                }
                if (j > i + 1 && j < len && (desc.charAt(j) == ';' || desc.charAt(j) == '<')) {
                    String name = desc.substring(i + 1, j);
                    types.add(name);
                    if (desc.charAt(j) == '<') {
                        outerStack.push(name);
                    }
                    i = j + 1;
                    continue;
                }
            } else if (c == '>' && !outerStack.isEmpty()) {
                String outer = outerStack.pop();
                if (i + 1 < len && desc.charAt(i + 1) == '.') {
                    int j = i + 2;
                    while (j < len) {
                        char ch = desc.charAt(j);
                        if (ch == ';' || ch == '<' || ch == ':' || ch == '>' || ch == '(' || ch == ')') {
                            break;
                        }
                        j++;
                    }
                    if (j > i + 2 && j < len && (desc.charAt(j) == ';' || desc.charAt(j) == '<')) {
                        String inner = outer + "$" + desc.substring(i + 2, j);
                        types.add(inner);
                        if (desc.charAt(j) == '<') {
                            outerStack.push(inner);
                        }
                        i = j + 1;
                        continue;
                    }
                }
            } else if (c == 'T') {
                int j = i + 1;
                while (j < len) {
                    char ch = desc.charAt(j);
                    if (ch == ';' || ch == ':' || ch == '<' || ch == '>' || ch == '(' || ch == ')' || ch == '/') {
                        break;
                    }
                    j++;
                }
                if (j > i + 1 && j < len && desc.charAt(j) == ';') {
                    i = j + 1;
                    continue;
                }
            }
            i++;
        }
    }

    private static void skip(DataInputStream in, int n) throws IOException {
        int remaining = n;
        while (remaining > 0) {
            int skipped = in.skipBytes(remaining);
            if (skipped <= 0) {
                throw new EOFException("unexpected EOF skipping " + remaining + " bytes");
            }
            remaining -= skipped;
        }
    }

    private static byte[] readBytes(DataInputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        in.readFully(buf);
        return buf;
    }

    private static int u2(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static int s2(byte[] b, int off) {
        return (short) (((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF));
    }

    private static int s4(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void update(MessageDigest md, String text) {
        md.update(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String hex(MessageDigest md) {
        return HexFormat.of().formatHex(md.digest());
    }
}
