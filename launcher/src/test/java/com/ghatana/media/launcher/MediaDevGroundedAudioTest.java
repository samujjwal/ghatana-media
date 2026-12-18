package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.stt.local.LocalMediaAudioExtractor.AudioSpan;
import com.ghatana.stt.local.LocalWhisperCppRunner.Segment;
import com.ghatana.stt.local.PcmWav;
import com.ghatana.stt.provider.LocalWhisperCppSttProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MediaDevGroundedAudioTest {
    @Test void exactDecodedExtentAndOriginAreRequiredBeforeGrounding() {
        var clock = new MediaDevGroundedClock.Stream(1, 1, 24_000, 12_000, 500_000, 0, 0, 24_000);
        var span = new AudioSpan(12_000, 24_000, 24_000);
        var decoded = new PcmWav.Pcm(new short[16_000], 16_000);
        assertThat(MediaDevGroundedLocalChildren.matchesAudioClock(clock, span, decoded)).isTrue();
        for (var invalid : new AudioSpan[]{null, new AudioSpan(12_001, 24_000, 24_000),
                new AudioSpan(12_000, 24_001, 24_000), new AudioSpan(12_000, 48_000, 48_000)}) {
            assertThat(MediaDevGroundedLocalChildren.matchesAudioClock(clock, invalid, decoded)).isFalse();
        }
        assertThat(MediaDevGroundedLocalChildren.matchesAudioClock(clock, span,
                new PcmWav.Pcm(new short[16_001], 16_000))).isFalse();
        assertThat(MediaDevGroundedLocalChildren.withinAudio(new Segment(0, 1000, "test"), 16_000)).isTrue();
        for (var invalid : new Segment[]{new Segment(-1, 10, "test"), new Segment(10, 10, "test"),
                new Segment(1, 1001, "test"), new Segment(1, Long.MAX_VALUE, "test")}) {
            assertThat(MediaDevGroundedLocalChildren.withinAudio(invalid, 16_000)).isFalse();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MEDIA_WHISPER_TINY_ROOT", matches = ".+")
    void cataloguedAacGroundsOnlyOnItsOwnClockAndVersion() throws Exception {
        Path tiny = Path.of(System.getenv("MEDIA_WHISPER_TINY_ROOT")).toRealPath();
        String relative = "examples/media-reference-pack/j06-generated-grounded-v1/prepared/j06-grounded-geometry.mp4";
        Path root = Path.of("").toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve(relative))) root = root.getParent();
        assertThat(root).isNotNull();
        Path video = root.resolve(relative);
        String digest = MediaDevProjectRenderRuntime.sha256Hex(Files.readAllBytes(video));
        assertThat(digest).isEqualTo("7c8b7066110f514a359a542e7747ffaeb66542e965281f3fad1599a9ee8b2e08");
        Instant now = Instant.now();
        var artifact = new MediaArtifact("tenant", "owner", "generated", MediaArtifact.issueVersionId(), "video.mp4",
                "video/mp4", Files.size(video), digest, "test:generated", "INTERNAL", now, now.plusSeconds(600), Map.of());
        var source = new MediaDevGroundedAnswerRuntime.Source(artifact, video,
                new AuthenticatedPrincipal("tenant", "owner", now), "j06-grounded-clock");
        try (var provider = LocalWhisperCppSttProvider.fromEnvironment(Map.of(
                "MEDIA_RUNTIME_ENVIRONMENT", "dev", "MEDIA_WHISPER_MODEL_ROOT", tiny.toString(),
                "MEDIA_WHISPER_CPP_BIN", tiny.resolve("runtimes/whisper-tiny-v1/whisper-cli").toString(),
                "MEDIA_WHISPER_DEV_MODEL_KEY", "whisper-tiny-multilingual", "MEDIA_WHISPER_CPP_THREADS", "4"))) {
            assertThat(provider.ready()).isTrue();
            var children = new MediaDevGroundedLocalChildren(Path.of("/usr/bin/ffmpeg"), Path.of("/usr/bin/ffprobe"), provider, null);
            var clock = children.probe(source);
            var pin = clock.pin(artifact.versionId(), digest);
            assertThat(children.speech(source, clock, clock.pin("another-version", digest), "en").reason())
                    .isEqualTo("SOURCE_CLOCK_MISMATCH");
            var speech = children.speech(source, clock, pin, "en");
            assertThat(speech.status()).as(speech.reason()).isEqualTo(MediaDevGroundedAnswerRuntime.ChildStatus.COMPLETED);
            assertThat(speech.pin()).isEqualTo(pin);
            assertThat(speech.items()).isNotEmpty().allSatisfy(item -> {
                assertThat(item.startMicros()).isGreaterThanOrEqualTo(clock.audio().startMicros());
                assertThat(item.endMicros()).isGreaterThan(item.startMicros()).isLessThanOrEqualTo(15_000_000);
            });
        }
    }
}
