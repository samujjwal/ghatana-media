package com.ghatana.media.launcher;

import com.ghatana.stt.local.WhisperWordAlignment;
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
}
