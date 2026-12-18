package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MediaDevFfmpegFrameExtractorTest {
    @Test void decoderReportsTheExactSourcePresentationSpan() throws Exception {
        Path ffmpeg = Path.of("/usr/bin/ffmpeg");
        Path root = Path.of("").toAbsolutePath();
        String relative = "examples/media-reference-pack/j06-generated-grounded-v1/prepared/j06-grounded-geometry.mp4";
        while (root != null && !Files.isRegularFile(root.resolve(relative))) root = root.getParent();
        assumeTrue(Files.isExecutable(ffmpeg) && root != null, "local FFmpeg and frozen J06 source required");
        var decoded = new MediaDevFfmpegFrameExtractor(ffmpeg, Duration.ofSeconds(30))
                .extractTimedPng(Files.readAllBytes(root.resolve(relative)), 1000);
        assertThat(decoded.png()).isNotEmpty();
        assertThat(decoded.pts()).isEqualTo(12_288);
        assertThat(decoded.durationPts()).isEqualTo(512);
        assertThat(decoded.timeBaseNum()).isEqualTo(1);
        assertThat(decoded.timeBaseDen()).isEqualTo(12_288);
    }

    @Test void missingOrAmbiguousDecoderTimingIsRefused() throws Exception {
        String base = "config in time_base: 1/12288, frame_rate: 24/1\n";
        String frame = "n: 0 pts: 12288 pts_time:1 duration: 512 duration_time:0.0416667\n";
        assertThat(MediaDevFfmpegFrameExtractor.parseDecodedSpan(base + frame))
                .containsExactly(12_288, 512, 1, 12_288);
        for (String invalid : new String[] {base, frame, base + base + frame, base + frame + frame,
                base + frame.replace("duration: 512", "duration: 0")}) {
            assertThatThrownBy(() -> MediaDevFfmpegFrameExtractor.parseDecodedSpan(invalid))
                    .isInstanceOf(IOException.class);
        }
    }
}
