package com.ghatana.multimodal.engine;

import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator.ClaimDisposition;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator.EvidenceDisposition;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator.ValidatedArtifact;
import java.util.HashSet;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.Set;

/**
 * Exact-reference precision and recall against independently annotated observations.
 * This measures evidence correspondence only. It does not establish semantic correctness,
 * confidence calibration, rights, or model qualification.
 */
public final class SourceGroundedCrossModalQualityEvaluator {
    private SourceGroundedCrossModalQualityEvaluator() { }

    public record Observation(String claimRef, String dimension, String sourceRef, String evidenceRef) {
        public Observation {
            requireRef(claimRef); requireRef(dimension); requireRef(sourceRef); requireRef(evidenceRef);
        }
    }

    /** The caller supplies a separately authored, immutable annotation set. */
    public record Gold(String annotationVersion, Set<String> sourceRefs, Set<String> dimensions,
                       Set<Observation> observations) {
        public Gold {
            requireRef(annotationVersion);
            sourceRefs = Set.copyOf(sourceRefs);
            dimensions = Set.copyOf(dimensions);
            observations = Set.copyOf(observations);
            if (sourceRefs.isEmpty() || dimensions.size() < 2) {
                throw new IllegalArgumentException("gold observations must bind the selected sources and dimensions");
            }
            for (Observation observation : observations) {
                if (!sourceRefs.contains(observation.sourceRef()) || !dimensions.contains(observation.dimension())) {
                    throw new IllegalArgumentException("gold observation is outside the selected sources or dimensions");
                }
            }
        }
    }

    public record Score(Set<Observation> matched, Set<Observation> unexpected, Set<Observation> missing,
                        int unreportedClaims) {
        public Score {
            matched = Set.copyOf(matched);
            unexpected = Set.copyOf(unexpected);
            missing = Set.copyOf(missing);
            if (unreportedClaims < 0) throw new IllegalArgumentException("negative claim count");
        }
        public OptionalDouble precision() {
            int denominator = matched.size() + unexpected.size();
            return denominator == 0 ? OptionalDouble.empty() : OptionalDouble.of((double) matched.size() / denominator);
        }
        public OptionalDouble recall() {
            int denominator = matched.size() + missing.size();
            return denominator == 0 ? OptionalDouble.empty() : OptionalDouble.of((double) matched.size() / denominator);
        }
        public boolean meets(double minimumPrecision, double minimumRecall) {
            if (!Double.isFinite(minimumPrecision) || !Double.isFinite(minimumRecall)
                    || minimumPrecision < 0 || minimumPrecision > 1 || minimumRecall < 0 || minimumRecall > 1) {
                throw new IllegalArgumentException("thresholds must be finite values in [0,1]");
            }
            return precision().isPresent() && recall().isPresent()
                    && precision().getAsDouble() >= minimumPrecision && recall().getAsDouble() >= minimumRecall;
        }
    }

    public static Score evaluate(ValidatedArtifact result, Gold gold) {
        Objects.requireNonNull(result, "result");
        Objects.requireNonNull(gold, "gold");
        var content = result.content();
        if (!Set.copyOf(content.sourceRefs()).equals(gold.sourceRefs())) {
            throw new IllegalArgumentException("result and gold must bind the same source versions");
        }
        // An abstained result can contain no claims. Retain the request's dimensions so
        // even that result cannot be scored against a different evaluation task.
        if (!result.requestedDimensions().equals(gold.dimensions())) {
            throw new IllegalArgumentException("result and gold must bind the same requested dimensions");
        }
        Set<Observation> predicted = new HashSet<>();
        Set<String> claimIds = new HashSet<>();
        int unreported = 0;
        for (var claim : content.claims()) {
            if (!claimIds.add(claim.claimRef()) || !claim.dimensionEvidence().keySet().equals(gold.dimensions())) {
                throw new IllegalArgumentException("duplicate claim or mismatched dimensions");
            }
            if (claim.disposition() != ClaimDisposition.REPORTED) {
                unreported++;
                continue;
            }
            if (content.resultDisposition() != SourceGroundedCrossModalResultValidator.ResultDisposition.REPORTED) {
                throw new IllegalArgumentException("an unreported result cannot contain reported claims");
            }
            claim.dimensionEvidence().forEach((dimension, evidence) -> {
                if (evidence.evidenceDisposition() != EvidenceDisposition.PRESENT
                        || !gold.sourceRefs().contains(evidence.sourceRef())) {
                    throw new IllegalArgumentException("reported evidence is not bound to a selected source");
                }
                for (String ref : evidence.evidenceRefs()) {
                    predicted.add(new Observation(claim.claimRef(), dimension, evidence.sourceRef(), ref));
                }
            });
        }
        Set<Observation> matched = new HashSet<>(predicted);
        matched.retainAll(gold.observations());
        Set<Observation> unexpected = new HashSet<>(predicted);
        unexpected.removeAll(gold.observations());
        Set<Observation> missing = new HashSet<>(gold.observations());
        missing.removeAll(predicted);
        return new Score(matched, unexpected, missing, unreported);
    }

    private static void requireRef(String value) {
        if (value == null || value.isBlank() || value.length() > 384
                || value.codePoints().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("invalid reference");
        }
    }
}
