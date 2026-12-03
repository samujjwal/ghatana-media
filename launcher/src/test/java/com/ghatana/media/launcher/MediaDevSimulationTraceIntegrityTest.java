package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MediaDevSimulationTraceIntegrityTest {
    private static final List<String> COLUMNS = List.of("timeSeconds", "positionXMeters", "positionYMeters",
            "velocityXMetersPerSecond", "velocityYMetersPerSecond", "accelerationXMetersPerSecondSquared",
            "accelerationYMetersPerSecondSquared", "speedMetersPerSecond", "totalEnergyJoules");

    @Test
    void completedTraceMustRetainEveryFiniteClockedAcceptedStep() {
        List<?> first = row(0.0, 0.0);
        List<?> last = row(1.0, 2.0);
        assertThat(MediaDevSimulationRuntime.hasExactTraceSummary(completed(List.of(first, row(0.5, 1.0), last), 2, last)))
                .isTrue();

        for (List<?> invalid : List.of(
                List.of(first, row(0.5, "not an SI number"), last),
                List.of(first, row(0.5, Double.POSITIVE_INFINITY), last),
                List.of(first, List.of(0.5), last),
                List.of(first, row(1.0, 1.0), last),
                List.of(first, row(1.5, 1.0), last),
                List.of(row(0.25, 0.0), row(0.5, 1.0), last))) {
            assertThat(MediaDevSimulationRuntime.hasExactTraceSummary(completed(invalid, 2, last))).isFalse();
        }
        assertThat(MediaDevSimulationRuntime.hasExactTraceSummary(completed(List.of(first, last), 2, last))).isFalse();
    }

    private static List<?> row(double time, Object position) {
        return List.of(time, position, 0.0, 2.0, 0.0, 0.0, 0.0, 2.0, 4.0);
    }

    private static Map<String, Object> completed(List<?> rows, int steps, List<?> last) {
        var observables = new LinkedHashMap<String, Object>();
        for (int index = 0; index < COLUMNS.size(); index++) {
            observables.put(COLUMNS.get(index), last.get(index));
        }
        return Map.of("outcome", "COMPLETED", "trace", Map.of("columns", COLUMNS, "units", "SI", "rows", rows),
                "verification", Map.of("acceptedSteps", steps), "observables", observables);
    }
}
