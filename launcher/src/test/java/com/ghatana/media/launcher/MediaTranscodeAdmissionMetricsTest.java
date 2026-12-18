package com.ghatana.media.launcher;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaTranscodeAdmissionMetricsTest {
    @Test
    void measuresSuccessAndFailureWithoutChangingTheOutcome() {
        var registry = new SimpleMeterRegistry();
        try {
            var metrics = new MediaTranscodeAdmissionMetrics(registry);
            assertThat(metrics.measure(MediaTranscodeAdmissionMetrics.Stage.RIGHTS, () -> "allowed"))
                    .isEqualTo("allowed");
            assertThatThrownBy(() -> metrics.measure(MediaTranscodeAdmissionMetrics.Stage.RIGHTS, () -> {
                throw new SecurityException("denied");
            })).isInstanceOf(SecurityException.class).hasMessage("denied");
            assertThat(registry.get("media.transcode.admission.duration").tag("stage", "rights").timer().count())
                    .isEqualTo(2);
            var timers = registry.find("media.transcode.admission.duration").timers();
            assertThat(timers).hasSize(MediaTranscodeAdmissionMetrics.Stage.values().length);
            assertThat(timers).allSatisfy(meter -> assertThat(meter.getId().getTags())
                    .allMatch(tag -> tag.getKey().equals("stage")));
        } finally {
            registry.close();
        }
    }
}
