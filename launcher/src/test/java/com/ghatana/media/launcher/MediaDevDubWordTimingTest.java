package com.ghatana.media.launcher;

import com.ghatana.stt.local.WhisperWordAlignment;
import com.ghatana.tts.local.KokoroPhonemeTiming;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MediaDevDubWordTimingTest {
    private static final byte[] INPUT = {1, 2, 3};
    private static final List<MediaDevTranslationRuntime.Segment> TEXT =
            List.of(new MediaDevTranslationRuntime.Segment("s", 100, 1200, "hello", "Hola mundo."));

    private static WhisperWordAlignment.Result result(List<WhisperWordAlignment.Word> words) {
        return new WhisperWordAlignment.Result(
                WhisperWordAlignment.sha256("Hola mundo.".getBytes(StandardCharsets.UTF_8)),
                WhisperWordAlignment.sha256(INPUT), "model", "runtime", words);
    }

    @Test
    void projectsOnlyExactBoundWordsWithinThePlacedAudio() throws Exception {
        var placed = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("s", 100, 1200, new short[24_000]), null);
        var words = List.of(new WhisperWordAlignment.Word("hola", 120, 400, .9),
                new WhisperWordAlignment.Word("mundo", 410, 900, .8));
        var view = MediaDevDubWordTiming.view(List.of(placed), TEXT, Map.of("id", "audio"),
                Map.of("id", "transcript"), INPUT, result(words), "decision");
        assertThat(view.get("status")).isEqualTo("ASR_ESTIMATED_EXACT_TEXT_MATCH");
        var segment = (Map<?, ?>) ((List<?>) view.get("segments")).getFirst();
        var first = (Map<?, ?>) ((List<?>) segment.get("words")).getFirst();
        assertThat(first.get("startTick")).isEqualTo(2880L);
        assertThat(MediaDevDubWordTiming.view(List.of(placed), TEXT, Map.of(), Map.of(), new byte[]{4},
                result(words), "decision").get("status")).isEqualTo("INPUT_BINDING_MISMATCH");
        var outside = List.of(new WhisperWordAlignment.Word("hola", 0, 400, .9), words.getLast());
        assertThat(MediaDevDubWordTiming.view(List.of(placed), TEXT, Map.of(), Map.of(), INPUT,
                result(outside), "decision").get("status")).isEqualTo("OUTSIDE_PLACED_SEGMENT");
    }

    @Test
    void projectsOnlyExactUnmodifiedKokoroTokenDurations() throws Exception {
        short[] samples = new short[2400];
        var text = List.of(new MediaDevTranslationRuntime.Segment("s", 100, 300, "source", "Hello world."));
        var placed = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("s", 100, 300, samples), null);
        var timing = new KokoroPhonemeTiming(
                MediaDevProjectRenderRuntime.sha256Hex("Hello world.".getBytes(StandardCharsets.UTF_8)),
                MediaDevProjectRenderRuntime.sha256Hex(MediaDevDubTiming.encodeWav(samples)),
                List.of(new KokoroPhonemeTiming.Span("h", 0, 600),
                        new KokoroPhonemeTiming.Span("ə", 600, 1200),
                        new KokoroPhonemeTiming.Span(" ", 1200, 1800),
                        new KokoroPhonemeTiming.Span("w", 1800, 2400)),
                List.of(new KokoroPhonemeTiming.Word("Hello", 0, 2),
                        new KokoroPhonemeTiming.Word("world", 3, 4)));
        var synthesized = new MediaDevDubbingRuntime.Synthesized(samples, "weights", timing);
        var view = MediaDevDubWordTiming.kokoro(List.of(placed), List.of(synthesized), text,
                Map.of("id", "audio"), Map.of("id", "transcript"));
        assertThat(view.get("status")).isEqualTo("KOKORO_PREDICTED_TOKEN_WORD_BOUNDARIES");
        var segment = (Map<?, ?>) ((List<?>) view.get("segments")).getFirst();
        var words = (List<?>) segment.get("words");
        assertThat(((Map<?, ?>) words.getFirst()).get("startTick")).isEqualTo(2400L);
        assertThat(((Map<?, ?>) words.getLast()).get("endTickExclusive")).isEqualTo(4800L);
        var changed = List.of(new MediaDevTranslationRuntime.Segment("s", 100, 300, "source", "Hello earth."));
        assertThat(MediaDevDubWordTiming.kokoro(List.of(placed), List.of(synthesized), changed, Map.of(), Map.of())
                .get("status")).isEqualTo("INPUT_BINDING_MISMATCH");
        var changedSamples = samples.clone();
        changedSamples[0] = 10;
        var modified = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("s", 100, 300, changedSamples), null);
        assertThat(MediaDevDubWordTiming.kokoro(List.of(modified), List.of(synthesized), text, Map.of(), Map.of())
                .get("status")).isEqualTo("TEMPO_MAPPING_UNAVAILABLE");
    }
}
