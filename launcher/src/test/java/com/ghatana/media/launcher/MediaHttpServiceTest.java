package com.ghatana.media.launcher;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaHttpServiceTest {
    @Test
    void recordsExecutorDelayOnlyWithinTheDispatchedTaskAndClearsOnFailure() {
        var clock = new AtomicLong(100);
        var queued = new AtomicReference<Runnable>();
        var dispatch = MediaHttpService.timedDispatch(queued::set, clock::get);
        dispatch.execute(() -> {
            assertThat(MediaHttpService.dispatchDelayNanos()).isEqualTo(45L);
            throw new IllegalStateException("failed");
        });
        assertThat(MediaHttpService.dispatchDelayNanos()).isNull();
        clock.set(145);
        assertThatThrownBy(() -> queued.get().run()).isInstanceOf(IllegalStateException.class);
        assertThat(MediaHttpService.dispatchDelayNanos()).isNull();
    }

    @Test
    void recordsDispatchInItsOwnBoundedAdmissionStage() {
        var registry = new SimpleMeterRegistry();
        try {
            var metrics = new MediaTranscodeAdmissionMetrics(registry);
            metrics.record(MediaTranscodeAdmissionMetrics.Stage.GATEWAY_QUEUE, 2_000_000);
            metrics.record(MediaTranscodeAdmissionMetrics.Stage.GATEWAY_QUEUE, -1);
            var timer = registry.get("media.transcode.admission.duration").tag("stage", "gateway_queue").timer();
            assertThat(timer.count()).isEqualTo(1);
            assertThat(timer.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS)).isEqualTo(2);
        } finally {
            registry.close();
        }
    }
}
