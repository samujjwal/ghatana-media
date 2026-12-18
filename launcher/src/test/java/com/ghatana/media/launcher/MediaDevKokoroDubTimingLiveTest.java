package com.ghatana.media.launcher;

import com.ghatana.tts.local.LocalKokoroTtsProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Opt-in real-worker check. The isolated model manifest must pin the current repository worker. */
class MediaDevKokoroDubTimingLiveTest {
    @TempDir Path work;

    private static Path repository() {
        Path root = Path.of("").toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve("tools/model-runtimes/kokoro_worker.py"))) {
            root = root.getParent();
        }
        return java.util.Objects.requireNonNull(root, "media repository root");
    }

    @Test void realWorkerProjectsEnglishWordsAndRendersSpanishPredictedMouths() throws Exception {
        String root = System.getenv("MEDIA_DEV_KOKORO_TIMING_ROOT");
        assumeTrue(root != null && !root.isBlank(), "isolated current-worker manifest not configured");
        Path repo = repository(), modelRoot = Path.of(root).toAbsolutePath();
        var provider = LocalKokoroTtsProvider.fromEnvironment(Map.of(
                "MEDIA_LOCAL_MODEL_ROOT", modelRoot.toString(),
                "MEDIA_KOKORO_PYTHON", modelRoot.resolve("runtimes/kokoro-venv/bin/python").toString(),
                "MEDIA_KOKORO_SCRIPT", repo.resolve("tools/model-runtimes/kokoro_synth.py").toString(),
                "MEDIA_KOKORO_WORKER_SCRIPT", repo.resolve("tools/model-runtimes/kokoro_worker.py").toString(),
                "MEDIA_KOKORO_WORKER", "true"));
        assertTrue(provider.ready(), "the explicitly configured worker and model must verify");
        var synthesizer = provider.synthesizer();
        assertNotNull(synthesizer);
        try {
            String english = "Hello world.";
            var en = synthesizer.synthesizeWithTiming(english, "af_heart", 1.0, Duration.ofMinutes(2), () -> false);
            assertNotNull(en.timing(), "real English synthesis returns model timing");
            assertFalse(en.timing().words().isEmpty(), "real English G2P supplies word token ranges");
            var enSamples = MediaDevDubTiming.decodeWav(en.wav());
            var enPlaced = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("s1", 0, 6500, enSamples), null);
            var enWords = MediaDevDubWordTiming.kokoro(List.of(enPlaced),
                    List.of(new MediaDevDubbingRuntime.Synthesized(enSamples, en.modelSha256(), en.timing())),
                    List.of(new MediaDevTranslationRuntime.Segment("s1", 0, 6500, "Hello", english)),
                    Map.of("sha256", MediaDevProjectRenderRuntime.sha256Hex(en.wav())), Map.of());
            assertEquals("KOKORO_PREDICTED_TOKEN_WORD_BOUNDARIES", enWords.get("status"));

            String spanish = "Hola mundo.";
            var es = synthesizer.synthesizeWithTiming(spanish, "ef_dora", 1.0, Duration.ofMinutes(2), () -> false);
            assertNotNull(es.timing(), "real Spanish synthesis returns phonetic timing");
            var samples = MediaDevDubTiming.decodeWav(es.wav());
            var placed = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("s1", 0, 6500, samples), null);
            assertEquals(1.0, placed.tempoFactor(), "the test requires exact unmodified PCM placement");
            var track = MediaDevDubTiming.encodeWav(java.util.Arrays.copyOf(
                    MediaDevDubTiming.assemble(List.of(placed), 6500), 156_000));
            String trackSha = MediaDevProjectRenderRuntime.sha256Hex(track);
            var phonetic = MediaDevDubPhoneticTiming.view(List.of(placed),
                    List.of(new MediaDevDubbingRuntime.Synthesized(samples, es.modelSha256(), es.timing())),
                    List.of(new MediaDevTranslationRuntime.Segment("s1", 0, 6500, "Hello", spanish)), Map.of(), trackSha, "es");
            var timing = MediaDevDubSupport.JSON.readTree(MediaDevDubSupport.json(Map.of(
                    "targetLanguage", "es", "sourceClock", Map.of("sampleRate", 24000, "sampleFrames", 156000,
                            "source", Map.of("sha256", MediaDevDubFaceRenderer.SOURCE_PCM_SHA)), "phoneticTiming", phonetic)));
            assertEquals(130, MediaDevDubFaceRenderer.poses(timing, trackSha).length);
            Path pack = repo.resolve("examples/media-reference-pack/j16-animated-stock-v4");
            Path face = pack.resolve("source.mp4"), source = pack.resolve("stock-speech.wav");
            Path dub = Files.write(work.resolve("dub.wav"), track);
            Path captions = Files.writeString(work.resolve("captions.vtt"), "WEBVTT\n\n00:00:00.000 --> 00:00:06.000\nHola mundo.\n\n");
            Path ffmpeg = Path.of("/usr/bin/ffmpeg"), ffprobe = Path.of("/usr/bin/ffprobe");
            Path baseline = work.resolve("baseline.mp4"), output = work.resolve("animated.mp4");
            MediaDevDubVideoMuxer.muxVerified(ffmpeg, ffprobe, face, source, dub, captions, baseline, "0".repeat(64), () -> {});
            var measured = MediaDevDubFaceRenderer.renderVerified(ffmpeg, ffprobe, face, baseline, dub, timing,
                    output, () -> {}, "1".repeat(64));
            assertEquals("MATCHED", measured.get("authoredMouthPixelReadback"));
            assertEquals("MATCHED", measured.get("audioReadback"));
            assertEquals("MATCHED", measured.get("captionReadback"));
            assertEquals("NOT_ESTABLISHED", measured.get("visualSyncQualification"));
        } finally {
            synthesizer.worker().close();
        }
    }
}
