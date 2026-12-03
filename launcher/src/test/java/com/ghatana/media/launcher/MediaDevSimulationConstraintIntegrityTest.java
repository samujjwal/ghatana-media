package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MediaDevSimulationConstraintIntegrityTest {
    @Test
    void storedCompletedAndAbstainedEvidenceMustAgreeWithTheExactConstraintAndVerdict() {
        var canonical = Map.of("constraints", List.of(evidence("id", "speed-cap", 2.0, 0.0)));
        assertThat(MediaDevSimulationRuntime.hasConsistentConstraintEvidence(completed("speed-cap", 2, 2), canonical))
                .isTrue();
        assertThat(MediaDevSimulationRuntime.hasConsistentConstraintEvidence(completed("speed-cap", 2, 3), canonical))
                .isFalse();
        assertThat(MediaDevSimulationRuntime.hasConsistentConstraintEvidence(completed("speed-cap", 4, 3), canonical))
                .isFalse();
        assertThat(MediaDevSimulationRuntime.hasConsistentConstraintEvidence(completed("other-cap", 2, 1), canonical))
                .isFalse();

        assertThat(MediaDevSimulationRuntime.hasConsistentConstraintEvidence(abstained("$.constraints[0]", 3), canonical))
                .isTrue();
        assertThat(MediaDevSimulationRuntime.hasConsistentConstraintEvidence(abstained("$.constraints[0]", 1), canonical))
                .isFalse();
        assertThat(MediaDevSimulationRuntime.hasConsistentConstraintEvidence(abstained("$.constraints[1]", 3), canonical))
                .isFalse();
        assertThat(MediaDevSimulationRuntime.hasConsistentConstraintEvidence(Map.of("outcome", "ABSTAINED",
                "reasons", List.of(Map.of("code", "STEP_BUDGET_EXHAUSTED"))), canonical)).isTrue();
    }

    private static Map<String, Object> completed(String id, double limit, double observed) {
        var measured = new java.util.LinkedHashMap<>(evidence("id", id, limit, observed));
        measured.put("satisfied", true);
        return Map.of("outcome", "COMPLETED", "verification", Map.of("constraints", List.of(measured)));
    }

    private static Map<String, Object> abstained(String path, double observed) {
        return Map.of("outcome", "ABSTAINED", "reasons", List.of(Map.of(
                "code", "CONSTRAINT_VIOLATED", "path", path, "details", evidence("constraintId", "speed-cap", 2, observed))));
    }

    private static Map<String, Object> evidence(String idKey, String id, double limit, double observed) {
        return Map.of(idKey, id, "observable", "SPEED", "aggregate", "MAX", "op", "LE",
                "limitSi", limit, "observedSi", observed);
    }
}
