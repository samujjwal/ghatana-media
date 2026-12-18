package com.ghatana.media.launcher;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.time.Duration;
import java.util.EnumMap;
import java.util.function.Supplier;

/** Bounded observations of the actual canonical transcode admission path. */
final class MediaTranscodeAdmissionMetrics {
    enum Stage { TOTAL, GATEWAY_QUEUE, OIDC_VERIFICATION, SOURCE_WORKSPACE, WORKSPACE_AUTHORITY, AUTH_GATEWAY, AUTH_GATEWAY_ROUND_TRIP, PROFILE, SOURCE, RIGHTS, CONSENT, DURABLE_READ, DURABLE_WRITE, DELEGATION, DISPATCH,
        ACTIVATION_QUEUE, ACTIVATION, EFFECT_AUTHORITY, EFFECT_PERSIST,
        DELEGATION_CREATE, DELEGATION_PERSIST, DELEGATION_BINDING, DELEGATION_RESOLVE }

    private final EnumMap<Stage, Timer> timers = new EnumMap<>(Stage.class);

    MediaTranscodeAdmissionMetrics(MeterRegistry registry) {
        for (Stage stage : Stage.values()) {
            timers.put(stage, Timer.builder("media.transcode.admission.duration")
                    .description("Elapsed canonical transcode admission stage time")
                    .tag("stage", stage.name().toLowerCase(java.util.Locale.ROOT))
                    .publishPercentileHistogram()
                    .serviceLevelObjectives(Duration.ofMillis(500))
                    .register(registry));
        }
    }

    <T> T measure(Stage stage, Supplier<T> operation) {
        Timer.Sample sample = Timer.start();
        try {
            return operation.get();
        } finally {
            try {
                sample.stop(timers.get(stage));
            } catch (RuntimeException ignored) {
                // Metrics must not replace the authorization or admission outcome.
            }
        }
    }

    void record(Stage stage, long nanos) {
        if (nanos < 0) return;
        try {
            timers.get(stage).record(nanos, java.util.concurrent.TimeUnit.NANOSECONDS);
        } catch (RuntimeException ignored) {
            // Observability must not change the admission outcome.
        }
    }
}
