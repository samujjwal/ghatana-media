package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaDevPcmSourceClockTest {
    private static byte[] wav(int rate, int channels) {
        return MediaDevAudioWav.write(new MediaDevAudioWav.Pcm(rate, channels, new short[rate * channels]));
    }

    private static MediaArtifact source(byte[] wav, String version) {
        return new MediaArtifact("tenant", "owner", "source", version, "source.wav", "audio/wav", wav.length,
                MediaDevProjectRenderRuntime.sha256Hex(wav), "local://source", "INTERNAL", Instant.EPOCH,
                Instant.parse("2099-01-01T00:00:00Z"), Map.of());
    }

    @Test
    void measuresExactPcmFramesAndBindsTheOpaqueSourceVersion() {
        byte[] wav = wav(24_000, 2);
        var first = MediaDevSourceClockEvidence.pcmReceipt(source(wav, "av1_first"), wav).orElseThrow();
        var second = MediaDevSourceClockEvidence.pcmReceipt(source(wav, "av1_second"), wav).orElseThrow();
        assertThat(first).containsEntry("ticksPerSecond", 24_000).containsEntry("durationTicks", 24_000L)
                .containsEntry("channels", 2).containsEntry("bitsPerSample", 16);
        assertThat(first.get("clockId")).isEqualTo(second.get("clockId"));
        assertThat(first.get("evidenceRef")).isNotEqualTo(second.get("evidenceRef"));
        assertThat(first.get("source")).isNotEqualTo(second.get("source"));
    }

    @Test
    void rejectsChangedBytesAndDoesNotMeasureMalformedOrNoncanonicalWav() {
        byte[] wav = wav(16_000, 1);
        var source = source(wav, "av1_first");
        wav[44] = 1;
        assertThatThrownBy(() -> MediaDevSourceClockEvidence.pcmReceipt(source, wav))
                .isInstanceOf(IllegalArgumentException.class);
        byte[] malformed = wav(16_000, 1);
        malformed[32] = 1; // invalid block alignment
        assertThat(MediaDevSourceClockEvidence.pcmReceipt(source(malformed, "av1_bad"), malformed)).isEmpty();
        byte[] truncated = java.util.Arrays.copyOf(malformed, malformed.length - 1);
        assertThat(MediaDevSourceClockEvidence.pcmReceipt(source(truncated, "av1_short"), truncated)).isEmpty();
    }
}
