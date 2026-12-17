package com.ghatana.media.launcher;

import com.ghatana.tts.local.KokoroPhonemeTiming;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaDevDubPhoneticTimingTest {
    private static final short[] SAMPLES = new short[2400];
    private static final MediaDevTranslationRuntime.Segment TEXT =
            new MediaDevTranslationRuntime.Segment("s", 100, 300, "hello", "hola");

    private static MediaDevDubbingRuntime.Synthesized synthesis(String text) {
        var timing = new KokoroPhonemeTiming(MediaDevProjectRenderRuntime.sha256Hex(text.getBytes(StandardCharsets.UTF_8)),
                MediaDevProjectRenderRuntime.sha256Hex(MediaDevDubTiming.encodeWav(SAMPLES)),
                List.of(new KokoroPhonemeTiming.Span("h", 600, 1200),
                        new KokoroPhonemeTiming.Span("o", 1200, 1800),
                        new KokoroPhonemeTiming.Span("ɾ", 1800, 2400)));
        return new MediaDevDubbingRuntime.Synthesized(SAMPLES, "weights", timing);
    }

    @Test
    void bindsPredictedSpansToExactTextAudioAndPlacement() throws Exception {
        var placed = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("s", 100, 300, SAMPLES), null);
        var view = MediaDevDubPhoneticTiming.view(List.of(placed), List.of(synthesis("hola")), List.of(TEXT),
                Map.of("version", "v1"), "track");
        var segment = (Map<?, ?>) ((List<?>) view.get("segments")).getFirst();
        assertThat(segment.get("status")).isEqualTo("PARTIALLY_MAPPED");
        var spans = (List<?>) segment.get("spans");
        assertThat(((Map<?, ?>) spans.getFirst()).get("startTick")).isEqualTo(3000L);
        assertThat(((Map<?, ?>) spans.get(1)).get("visemeId")).isEqualTo(8);
        assertThat(((Map<?, ?>) spans.get(2)).containsKey("visemeId")).isFalse();
        assertThatThrownBy(() -> MediaDevDubPhoneticTiming.view(List.of(placed), List.of(synthesis("wrong")),
                List.of(TEXT), Map.of(), "track")).isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
    }

    @Test
    void tempoAdjustedAudioDoesNotReceiveUnverifiedVisemeTimes() {
        var placed = new MediaDevDubTiming.Placed("s", 100, 300, 200, 100, 1.1, 90, 100, 190,
                MediaDevDubTiming.Fit.TEMPO_ADJUSTED, 0, new short[2160]);
        var view = MediaDevDubPhoneticTiming.view(List.of(placed), List.of(synthesis("hola")), List.of(TEXT),
                Map.of(), "track");
        var segment = (Map<?, ?>) ((List<?>) view.get("segments")).getFirst();
        assertThat(segment.get("status")).isEqualTo("TEMPO_MAPPING_UNAVAILABLE");
        assertThat(segment.containsKey("spans")).isFalse();
    }
}
