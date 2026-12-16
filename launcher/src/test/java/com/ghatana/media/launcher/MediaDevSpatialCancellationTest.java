package com.ghatana.media.launcher;

import com.ghatana.media.production.rendering.BoundedProcessRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaDevSpatialCancellationTest {
    @TempDir Path directory;

    @Test
    void cancellationStopsTheRealProcessBeforeTheCommitFence() throws Exception {
        var active = new MediaDevSpatialRuntime.ActiveExport();
        var started = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var result = executor.submit(() -> BoundedProcessRunner.run(List.of("/bin/sleep", "30"), directory, Map.of(),
                    Duration.ofSeconds(15), 1024, 1024, active, null, 0, builder -> {
                        Process process = builder.start();
                        started.countDown();
                        return process;
                    }));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(active.cancel()).isTrue();
            assertThat(result.get(5, TimeUnit.SECONDS).end()).isEqualTo(BoundedProcessRunner.End.CANCELLED);
            assertThatThrownBy(active::beginCommit)
                    .isInstanceOf(MediaDevVideoRuntime.VideoRefusedException.class)
                    .hasMessageContaining("cancelled before registration");
        }
    }

    @Test
    void cancellationCannotClaimSuccessAfterCommitStarts() {
        var active = new MediaDevSpatialRuntime.ActiveExport();
        active.beginCommit();
        assertThat(active.cancel()).isFalse();
        assertThat(active.isCancelled()).isFalse();
    }
}
