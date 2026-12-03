package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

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
    }
}
