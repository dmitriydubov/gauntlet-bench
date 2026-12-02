package gauntlet.tools.pit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.pitest.bytecode.analysis.ClassTree;
import org.pitest.mutationtest.build.InterceptorParameters;
import org.pitest.mutationtest.build.InterceptorType;
import org.pitest.mutationtest.build.MutationInterceptor;
import org.pitest.mutationtest.build.MutationInterceptorFactory;
import org.pitest.mutationtest.engine.Location;
import org.pitest.mutationtest.engine.Mutater;
import org.pitest.mutationtest.engine.MutationDetails;
import org.pitest.plugin.Feature;
import org.pitest.plugin.FeatureParameter;

public final class GauntletPitImpactInterceptorFactory implements MutationInterceptorFactory {
    private static final FeatureParameter FILE_PARAM = FeatureParameter.named("file")
            .withDescription("Path to unchanged-methods.tsv produced by PitImpact");
    private static final FeatureParameter FILE_B64_PARAM = FeatureParameter.named("fileB64")
            .withDescription("Base64URL-encoded UTF-8 path to unchanged-methods.tsv");

    @Override
    public String description() {
        return "Gauntlet method-level bytecode impact filter";
    }

    @Override
    public Feature provides() {
        return Feature.named("GAUNTLET_IMPACT")
                .withOnByDefault(false)
                .withDescription("Skips mutations in methods proven unchanged by bytecode impact analysis")
                .withParameter(FILE_PARAM)
                .withParameter(FILE_B64_PARAM);
    }

    @Override
    public MutationInterceptor createInterceptor(InterceptorParameters params) {
        String rawPath = params.getString(FILE_PARAM).orElse(null);
        if (rawPath == null || rawPath.isBlank()) {
            rawPath = params.getString(FILE_B64_PARAM)
                    .map(v -> new String(Base64.getUrlDecoder().decode(v), StandardCharsets.UTF_8))
                    .orElse(null);
        }
        return new ImpactFilter(loadUnchangedMethods(rawPath));
    }

    private static Set<String> loadUnchangedMethods(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return Set.of();
        }
        Path path = Path.of(rawPath);
        if (!Files.isRegularFile(path)) {
            System.err.println("gauntlet: GAUNTLET_IMPACT list not found at " + rawPath + " - mutating all methods");
            return Set.of();
        }
        try {
            Set<String> unchanged = new HashSet<>();
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                int first = trimmed.indexOf('\t');
                int second = first > 0 ? trimmed.indexOf('\t', first + 1) : -1;
                if (second > first + 1 && trimmed.indexOf('\t', second + 1) < 0) {
                    unchanged.add(trimmed);
                }
            }
            return unchanged;
        } catch (IOException e) {
            System.err.println("gauntlet: failed to read GAUNTLET_IMPACT list " + rawPath + ": " + e.getMessage());
            return Set.of();
        }
    }

    private static final class ImpactFilter implements MutationInterceptor {
        private final Set<String> unchangedMethods;

        ImpactFilter(Set<String> unchangedMethods) {
            this.unchangedMethods = unchangedMethods;
        }

        @Override
        public InterceptorType type() {
            return InterceptorType.FILTER;
        }

        @Override
        public void begin(ClassTree clazz) {
        }

        @Override
        public Collection<MutationDetails> intercept(Collection<MutationDetails> mutations, Mutater m) {
            if (unchangedMethods.isEmpty()) {
                return mutations;
            }
            List<MutationDetails> kept = new ArrayList<>(mutations.size());
            for (MutationDetails detail : mutations) {
                Location loc = detail.getId().getLocation();
                String key = loc.getClassName().asInternalName() + "\t"
                        + loc.getMethodName() + "\t" + loc.getMethodDesc();
                if (!unchangedMethods.contains(key)) {
                    kept.add(detail);
                }
            }
            return kept;
        }

        @Override
        public void end() {
        }
    }
}
