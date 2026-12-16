package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaDevRegionCancellationTest {
    @TempDir Path directory;

    @Test
    void cancellationStopsBothRealProcessesBeforeRegistration() throws Exception {
        var active = new MediaDevRegionEditRuntime.ActiveEdit();
        Process decoder = new ProcessBuilder("/bin/sleep", "30").start();
        Process encoder = new ProcessBuilder("/bin/sleep", "30").start();
        var watchdog = new MediaDevRegionEditRuntime.Watchdog(List.of(decoder, encoder), directory.resolve("out"),
                1024, Duration.ofSeconds(15), active);
        try {
            watchdog.start();
            assertThat(active.cancel()).isTrue();
            watchdog.join(3000);
            assertThat(watchdog.isAlive()).isFalse();
            assertThat(decoder.waitFor(2, TimeUnit.SECONDS)).isTrue();
            assertThat(encoder.waitFor(2, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(active::beginCommit)
                    .isInstanceOf(MediaDevRegionEditRuntime.RegionEditRefusedException.class)
                    .hasMessageContaining("cancelled before registration");
        } finally {
            decoder.destroyForcibly();
            encoder.destroyForcibly();
        }
    }

    @Test
    void cancellationCannotClaimSuccessAfterCommitStarts() {
        var active = new MediaDevRegionEditRuntime.ActiveEdit();
        active.beginCommit();
        assertThat(active.cancel()).isFalse();
        assertThat(active.isCancelled()).isFalse();
    }
}
