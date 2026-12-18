package com.ghatana.media.launcher;

import com.ghatana.tts.local.LocalKokoroTtsProvider;
import com.ghatana.stt.local.PcmWav;
import com.ghatana.stt.local.WhisperWordAlignment;
import com.ghatana.stt.provider.LocalWhisperCppSttProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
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

    @Test void realSpanishWordSegmentsBindExactStockAudioAndItsResampling() throws Exception {
        String root = System.getenv("MEDIA_DEV_KOKORO_TIMING_ROOT");
        String shared = System.getenv("MEDIA_DEV_KOKORO_SHARED_ROOT");
        assumeTrue(root != null && !root.isBlank() && shared != null && !shared.isBlank(),
                "isolated current-worker manifest and shared Whisper installation not configured");
        Path repo = repository(), modelRoot = Path.of(root).toAbsolutePath(), sharedRoot = Path.of(shared).toAbsolutePath();
        var tts = LocalKokoroTtsProvider.fromEnvironment(Map.of(
                "MEDIA_LOCAL_MODEL_ROOT", modelRoot.toString(),
                "MEDIA_KOKORO_PYTHON", modelRoot.resolve("runtimes/kokoro-venv/bin/python").toString(),
                "MEDIA_KOKORO_SCRIPT", repo.resolve("tools/model-runtimes/kokoro_synth.py").toString(),
                "MEDIA_KOKORO_WORKER_SCRIPT", repo.resolve("tools/model-runtimes/kokoro_worker.py").toString(),
                "MEDIA_KOKORO_WORKER", "true"));
        try (var stt = LocalWhisperCppSttProvider.fromEnvironment(Map.of(
                "MEDIA_WHISPER_MODEL_ROOT", sharedRoot.toString(),
                "MEDIA_WHISPER_CPP_BIN", sharedRoot.resolve("runtimes/whisper.cpp-src/build-vulkan/bin/whisper-cli").toString(),
                "MEDIA_WHISPER_CPP_THREADS", "8"))) {
            assertTrue(tts.ready(), "explicitly configured Kokoro must verify");
            assertTrue(stt.ready(), "explicitly configured Whisper must verify");
            var synthesizer = tts.synthesizer();
            assertNotNull(synthesizer);
            try {
                // A fresh stock-voice phrase, independent of the J16 quality holdout.
                String text = "La casa es azul.";
                var speech = synthesizer.synthesize(text, "ef_dora", 1.0, Duration.ofMinutes(2), () -> false);
                var samples = MediaDevDubTiming.decodeWav(speech.wav());
                var placed = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("s1", 0, 10000, samples), null);
                byte[] registered = MediaDevDubTiming.encodeWav(samples);
                byte[] input = PcmWav.toMono16k(registered);
                var result = stt.runner().alignWords(input, "es", text, Duration.ofMinutes(3), () -> false)
                        .orElseThrow(() -> new AssertionError("Whisper did not provide exact, confident word segments"));
                assertEquals("WHISPER_WORD_SPLIT_SEGMENTS", result.timingBasis());
                assertEquals(WhisperWordAlignment.sha256(text.getBytes(StandardCharsets.UTF_8)), result.textSha256());
                assertEquals(WhisperWordAlignment.sha256(input), result.inputWavSha256());
                assertEquals(WhisperWordAlignment.normalizedWords(text), result.words().stream().map(WhisperWordAlignment.Word::text).toList());
                var segments = List.of(new MediaDevTranslationRuntime.Segment("s1", 0, 10000, "The house is blue", text));
                var audioRef = Map.<String, Object>of("sha256", WhisperWordAlignment.sha256(registered));
                var projection = MediaDevDubWordTiming.view(List.of(placed), segments, audioRef, Map.of(),
                        registered, input, result, "TEST_ONLY:stock-voice");
                assertEquals("ASR_ESTIMATED_EXACT_TEXT_MATCH", projection.get("status"));
                assertEquals("WHISPER_WORD_SPLIT_SEGMENTS", projection.get("timingBasis"));
                byte[] changed = input.clone();
                changed[changed.length - 1] ^= 1;
                assertEquals("INPUT_BINDING_MISMATCH", MediaDevDubWordTiming.view(List.of(placed), segments, audioRef,
                        Map.of(), registered, changed, result, "TEST_ONLY:stock-voice").get("status"));
            } finally {
                synthesizer.worker().close();
            }
        }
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
            assertEquals(List.of("Hola", "mundo"), es.timing().words().stream()
                    .map(com.ghatana.tts.local.KokoroPhonemeTiming.Word::text).toList());
            var samples = MediaDevDubTiming.decodeWav(es.wav());
            var placed = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("s1", 0, 6500, samples), null);
            assertEquals(1.0, placed.tempoFactor(), "the test requires exact unmodified PCM placement");
            var track = MediaDevDubTiming.encodeWav(java.util.Arrays.copyOf(
                    MediaDevDubTiming.assemble(List.of(placed), 6500), 156_000));
            String trackSha = MediaDevProjectRenderRuntime.sha256Hex(track);
            var words = MediaDevDubWordTiming.kokoro(List.of(placed),
                    List.of(new MediaDevDubbingRuntime.Synthesized(samples, es.modelSha256(), es.timing())),
                    List.of(new MediaDevTranslationRuntime.Segment("s1", 0, 6500, "Hello", spanish)),
                    Map.of("sha256", trackSha), Map.of());
            assertEquals("KOKORO_PREDICTED_TOKEN_WORD_BOUNDARIES", words.get("status"));
            assertEquals(24_000, words.get("ticksPerSecond"));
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
            byte[] activity = MediaDevDubVideoMuxer.run(List.of("/usr/bin/python3",
                    repo.resolve("scripts/qualification/measure-j16-visual-activity.py").toString(),
                    "--activity-only", "--ffmpeg", ffmpeg.toString(), "--ffprobe", ffprobe.toString(), output.toString()),
                    work, () -> {}, null, 0, 8192);
            var activityResult = MediaDevDubSupport.JSON.readTree(activity);
            assertEquals("NOT_ESTABLISHED", activityResult.path("visualSyncQualification").asString());
            var activityMeasure = activityResult.path("measurement");
            assertEquals(130, activityMeasure.path("frames").asInt());
            var lag = activityMeasure.path("laggedActivity");
            assertTrue(lag.path("zeroLagCorrelation").isNumber());
            assertTrue(Math.abs(lag.path("bestLagFrames").asInt(100)) <= 10);
            System.out.println("J16_DECODED_ACTIVITY_DIAGNOSTIC " + lag);
        } finally {
            synthesizer.worker().close();
        }
    }
}
