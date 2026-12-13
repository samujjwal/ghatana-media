package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaDevQualityOutputIntegrityTest {
    @Test
    void onlyTheExactMeasuredCandidateBytesCanBeSubmittedForRegistration(@TempDir Path directory) throws Exception {
        Path candidate = directory.resolve("chosen.mp4");
        byte[] measured = {1, 2, 3};
        String digest = MediaDevProjectRenderRuntime.sha256Hex(measured);
        Files.write(candidate, measured);
        assertThat(MediaDevQualityOptimizationRuntime.verifiedChosenBytes(candidate, measured.length, digest))
                .containsExactly(measured);

        for (byte[] changed : List.of(new byte[] {1, 2, 4}, new byte[] {1, 2}, new byte[] {1, 2, 3, 4})) {
            Files.write(candidate, changed);
            assertThatThrownBy(() ->
                    MediaDevQualityOptimizationRuntime.verifiedChosenBytes(candidate, measured.length, digest))
                    .isInstanceOfSatisfying(MediaDevQualityOptimizationRuntime.QualityRefusedException.class,
                            failure -> assertThat(failure.code()).isEqualTo("QUALITY_CANDIDATE_INTEGRITY_FAILED"));
        }

        byte[] largeCandidate = new byte[128 * 1024];
        Files.write(candidate, largeCandidate);
        AtomicInteger checks = new AtomicInteger();
        assertThatThrownBy(() -> MediaDevQualityOptimizationRuntime.verifiedChosenBytes(candidate,
                largeCandidate.length, MediaDevProjectRenderRuntime.sha256Hex(largeCandidate),
                () -> checks.getAndIncrement() < 2 ? 10L : 0L))
                .isInstanceOf(com.ghatana.media.runtime.MediaOperationDeadline.DeadlineExceededException.class);
        assertThat(checks.get()).isEqualTo(3);
    }
}
