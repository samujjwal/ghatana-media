package com.ghatana.multimodal.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.multimodal.engine.SourceGroundedCrossModalQualityEvaluator.Gold;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalQualityEvaluator.Observation;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SourceGroundedCrossModalQualityEvaluatorTest {
    private static final Set<String> DIMENSIONS = Set.of("dim.stt", "dim.vision");
    private static final Map<String, Object> POINTER = Map.of("artifactType",
            SourceGroundedCrossModalResultValidator.ARTIFACT_TYPE, "payload", Map.of(
                    "artifactId", "result", "versionId", "av1_result",
                    "contentSchemaRef", SourceGroundedCrossModalResultValidator.CONTENT_SCHEMA_REF));

    private static Map<String, Object> evidence(String ref) {
        return Map.of("sourceRef", "source-v1", "evidenceDisposition", "PRESENT",
                "evidenceRefs", List.of(ref), "reasonRefs", List.of());
    }

    @Test
    void scoresExactIndependentObservationsAndRejectsDifferentSources() {
        var claim = Map.of("claimRef", "claim-v1", "disposition", "REPORTED",
                "dimensionEvidence", Map.of("dim.stt", evidence("speech-v1"), "dim.vision", evidence("frame-v1")),
                "uncertainty", Map.of("scopeRef", "claim-v1", "disposition", "QUALITATIVE",
                        "evidenceDisposition", "PRESENT", "evidenceRefs", List.of("uncertainty-v1"),
                        "limitationRefs", List.of(), "reasonRefs", List.of()));
        var content = Map.of("resultDisposition", "REPORTED", "sourceRefs", List.of("source-v1"),
                "claims", List.of(claim), "reasonRefs", List.of());
        var result = SourceGroundedCrossModalResultValidator.validate(POINTER, content, DIMENSIONS);
        var correct = new Observation("claim-v1", "dim.stt", "source-v1", "speech-v1");
        var missing = new Observation("claim-v1", "dim.vision", "source-v1", "frame-v2");
        var gold = new Gold("annotation-v1", Set.of("source-v1"), DIMENSIONS, Set.of(correct, missing));
        var score = SourceGroundedCrossModalQualityEvaluator.evaluate(result, gold);
        assertThat(score.matched()).containsExactly(correct);
        assertThat(score.missing()).containsExactly(missing);
        assertThat(score.unexpected()).hasSize(1);
        assertThat(score.precision().orElseThrow()).isEqualTo(.5);
        assertThat(score.recall().orElseThrow()).isEqualTo(.5);
        assertThat(score.meets(.5, .5)).isTrue();
        assertThat(score.meets(.6, .5)).isFalse();
        assertThatThrownBy(() -> score.meets(Double.NaN, .5)).isInstanceOf(IllegalArgumentException.class);
        var foreign = new Gold("annotation-v2", Set.of("source-v2"), DIMENSIONS, Set.of());
        assertThatThrownBy(() -> SourceGroundedCrossModalQualityEvaluator.evaluate(result, foreign))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void abstentionDoesNotBecomePerfectPrecisionOrRecall() {
        var result = SourceGroundedCrossModalResultValidator.validate(POINTER,
                Map.of("resultDisposition", "ABSTAINED", "sourceRefs", List.of("source-v1"),
                        "claims", List.of(), "reasonRefs", List.of("reason-unresolved")), DIMENSIONS);
        var gold = new Gold("annotation-v1", Set.of("source-v1"), DIMENSIONS,
                Set.of(new Observation("claim-v1", "dim.stt", "source-v1", "speech-v1")));
        var score = SourceGroundedCrossModalQualityEvaluator.evaluate(result, gold);
        assertThat(score.precision().isEmpty()).isTrue();
        assertThat(score.recall().orElseThrow()).isZero();
        assertThat(score.meets(0, 0)).isFalse();
    }
}
