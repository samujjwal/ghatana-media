package com.ghatana.media.production.rendering;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RecorderToolchainMeasurementTest {
    private static final String PROFILE = "a".repeat(64);
    @TempDir Path workingDirectory;

    @Test
    void exactProfileAndFreshExecutableBytesDetermineTheObservation() throws Exception {
        Path ffmpeg = executable("ffmpeg", true, "");
        Path ffprobe = executable("ffprobe", true, "");
        var measurement = measurement(ffmpeg, ffprobe);
        var initial = measurement.observe(PROFILE, true, true);
        assertThat(measurement.observe(PROFILE, true, true)).isEqualTo(initial);
        assertThat(initial.ffmpeg().executableSha256()).matches("[0-9a-f]{64}");
        assertThat(initial.ffprobe().buildIdentitySha256()).matches("[0-9a-f]{64}");

        var differentProfile = measurement.observe("b".repeat(64), true, true);
        assertThat(differentProfile.ffmpeg().capabilityEvidenceSha256())
                .isNotEqualTo(initial.ffmpeg().capabilityEvidenceSha256());
        assertThat(differentProfile.ffprobe().capabilityEvidenceSha256())
                .isNotEqualTo(initial.ffprobe().capabilityEvidenceSha256());

        executable("ffmpeg", true, "# different bytes, same build and capabilities");
        var changed = measurement.observe(PROFILE, true, true);
        assertThat(changed.ffmpeg().executableSha256()).isNotEqualTo(initial.ffmpeg().executableSha256());
        assertThat(changed.ffmpeg().buildIdentitySha256()).isEqualTo(initial.ffmpeg().buildIdentitySha256());
        assertThat(changed.ffprobe()).isEqualTo(initial.ffprobe());
    }

    @Test
    void refusesMissingRequiredProbeCapabilityAndUnavailableExecutable() throws Exception {
        Path ffmpeg = executable("ffmpeg", true, "");
        Path ffprobe = executable("ffprobe", false, "");
        var measurement = measurement(ffmpeg, ffprobe);
        assertThat(measurement.observe(PROFILE, true, false).ffprobe().capabilityEvidenceSha256())
                .matches("[0-9a-f]{64}");
        assertThatThrownBy(() -> measurement.observe(PROFILE, true, true))
                .isInstanceOf(IOException.class).hasMessage("ffprobe is missing a required recorder capability");
        Files.delete(ffprobe);
        assertThatThrownBy(() -> measurement.observe(PROFILE, true, false)).isInstanceOf(IOException.class);
    }

    @Test
    void refusesFfmpegWithoutZscaleFilter() throws Exception {
        Path ffmpeg = executable("ffmpeg", true, false, "");
        Path ffprobe = executable("ffprobe", true, true, "");

        assertThatThrownBy(() -> measurement(ffmpeg, ffprobe).observe(PROFILE, true, true))
                .isInstanceOf(IOException.class)
                .hasMessage("ffmpeg is missing a required recorder capability");
    }

    private RecorderToolchainMeasurement measurement(Path ffmpeg, Path ffprobe) {
        return new RecorderToolchainMeasurement(ffmpeg, ffprobe, workingDirectory, Map.of(), Duration.ofSeconds(2));
    }

    private Path executable(String name, boolean captions, String trailingComment) throws IOException {
        return executable(name, captions, true, trailingComment);
    }

    private Path executable(String name, boolean captions, boolean zscale, String trailingComment) throws IOException {
        Path path = workingDirectory.resolve(name);
        String codec = "ffmpeg".equals(name) ? "libx264" : "h264";
        String subtitle = captions ? "S..... mov_text subtitle" : "";
        String filter = zscale ? ".S zscale V->V Apply resizing, colorspace and bit depth conversion" : "";
        Files.writeString(path, """
                #!/bin/sh
                case "$1 $2" in
                  '-version ') printf '%%s\\n' '%s version 1' 'configuration: test' 'libavcodec 1' 'libavformat 1';;
                  '-hide_banner -encoders'|'-hide_banner -decoders')
                    printf '%%s\\n' 'V..... %s video' 'A..... aac audio' '%s';;
                  '-hide_banner -muxers') printf ' E  mp4 MP4\\n';;
                  '-hide_banner -demuxers') printf ' D  mov,mp4,m4a QuickTime\\n';;
                  '-hide_banner -filters') printf '%%s\\n' '%s';;
                  *) exit 1;;
                esac
                %s
                """.formatted(name, codec, subtitle, filter, trailingComment));
        assertThat(path.toFile().setExecutable(true, true)).isTrue();
        return path;
    }
}
