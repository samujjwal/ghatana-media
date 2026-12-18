package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaSourceAuthorizationMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.util.EnumMap;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Exports bounded stage timings from the authority used by this runtime. */
final class MediaSourceAuthorizationMeters implements AutoCloseable {
    private final MediaSourceAuthorizationMetrics.Binding binding;

    MediaSourceAuthorizationMeters(MeterRegistry registry, Object authority) {
        var metrics = MediaRightsConsentComposition.metricsFor(authority);
        if (metrics == null) {
            binding = () -> { };
            return;
        }
        var timers = new EnumMap<MediaSourceAuthorizationMetrics.Stage, Timer>(MediaSourceAuthorizationMetrics.Stage.class);
        for (var stage : MediaSourceAuthorizationMetrics.Stage.values()) {
            timers.put(stage, Timer.builder("media.source.authorization.duration")
                    .description("Source authorization provider stage duration")
                    .tag("stage", stage.name().toLowerCase(Locale.ROOT))
                    .publishPercentileHistogram().register(registry));
        }
        binding = metrics.bind((stage, nanos) -> {
            if (stage != null && nanos >= 0) timers.get(stage).record(nanos, TimeUnit.NANOSECONDS);
        });
    }

    @Override public void close() { binding.close(); }
}
