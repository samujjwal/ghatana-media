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
                Map.of("version", "v1"), "track", "en");
        var segment = (Map<?, ?>) ((List<?>) view.get("segments")).getFirst();
        assertThat(segment.get("status")).isEqualTo("PARTIALLY_MAPPED");
        var spans = (List<?>) segment.get("spans");
        assertThat(((Map<?, ?>) spans.getFirst()).get("startTick")).isEqualTo(3000L);
        assertThat(((Map<?, ?>) spans.get(1)).get("visemeId")).isEqualTo(8);
        assertThat(((Map<?, ?>) spans.get(2)).containsKey("visemeId")).isFalse();
        assertThatThrownBy(() -> MediaDevDubPhoneticTiming.view(List.of(placed), List.of(synthesis("wrong")),
                List.of(TEXT), Map.of(), "track", "en")).isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
    }

    @Test
    void tempoAdjustedAudioDoesNotReceiveUnverifiedVisemeTimes() {
        var placed = new MediaDevDubTiming.Placed("s", 100, 300, 200, 100, 1.1, 90, 100, 190,
                MediaDevDubTiming.Fit.TEMPO_ADJUSTED, 0, new short[2160]);
        var view = MediaDevDubPhoneticTiming.view(List.of(placed), List.of(synthesis("hola")), List.of(TEXT),
                Map.of(), "track", "es");
        var segment = (Map<?, ?>) ((List<?>) view.get("segments")).getFirst();
        assertThat(segment.get("status")).isEqualTo("TEMPO_MAPPING_UNAVAILABLE");
        assertThat(segment.containsKey("spans")).isFalse();
    }

    @Test
    void spanishUsesLocaleVisemesAndLeavesUnknownSymbolsUnmapped() throws Exception {
        short[] samples = new short[3600];
        var placed = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("s", 100, 300, samples), null);
        var timing = new KokoroPhonemeTiming(MediaDevProjectRenderRuntime.sha256Hex("hola".getBytes(StandardCharsets.UTF_8)),
                MediaDevProjectRenderRuntime.sha256Hex(MediaDevDubTiming.encodeWav(samples)), List.of(
                        new KokoroPhonemeTiming.Span("a", 0, 600), new KokoroPhonemeTiming.Span("e", 600, 1200),
                        new KokoroPhonemeTiming.Span("ɾ", 1200, 1800), new KokoroPhonemeTiming.Span("β", 1800, 2400),
                        new KokoroPhonemeTiming.Span("ʝ", 2400, 3000)));
        var synthesized = new MediaDevDubbingRuntime.Synthesized(samples, "weights", timing);
        var view = MediaDevDubPhoneticTiming.view(List.of(placed), List.of(synthesized), List.of(TEXT),
                Map.of(), "track", "es");
        var segment = (Map<?, ?>) ((List<?>) view.get("segments")).getFirst();
        var spans = (List<?>) segment.get("spans");
        assertThat(view.get("targetLanguage")).isEqualTo("es");
        assertThat(view.get("mappingSource").toString()).endsWith("speech-ssml-phonetic-sets");
        assertThat(segment.get("status")).isEqualTo("PARTIALLY_MAPPED");
        assertThat(List.of(((Map<?, ?>) spans.get(0)).get("visemeId"), ((Map<?, ?>) spans.get(1)).get("visemeId"),
                ((Map<?, ?>) spans.get(2)).get("visemeId"), ((Map<?, ?>) spans.get(3)).get("visemeId")))
                .containsExactly(2, 4, 19, 21);
        assertThat(((Map<?, ?>) spans.get(4)).containsKey("visemeId")).isFalse();
        var unsupported = MediaDevDubPhoneticTiming.view(List.of(placed), List.of(synthesized), List.of(TEXT),
                Map.of(), "track", "fr");
        assertThat(unsupported.containsKey("mappingSource")).isFalse();
        assertThat(((Map<?, ?>) ((List<?>) unsupported.get("segments")).getFirst()).get("status")).isEqualTo("UNMAPPED");
    }

    @Test
    void marksKokoroSpanishCompositeOnsetWithoutMappingUnknownSymbols() throws Exception {
        short[] samples = new short[3600];
        var placed = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("s", 0, 200, samples), null);
        var timing = new KokoroPhonemeTiming(MediaDevProjectRenderRuntime.sha256Hex("hola".getBytes(StandardCharsets.UTF_8)),
                MediaDevProjectRenderRuntime.sha256Hex(MediaDevDubTiming.encodeWav(samples)), List.of(
                        new KokoroPhonemeTiming.Span("A", 0, 1200), new KokoroPhonemeTiming.Span("ʝ", 1200, 2400),
                        new KokoroPhonemeTiming.Span("ɛ", 2400, 3600)));
        var view = MediaDevDubPhoneticTiming.view(List.of(placed),
                List.of(new MediaDevDubbingRuntime.Synthesized(samples, "weights", timing)), List.of(TEXT),
                Map.of(), "track", "es");
        var segment = (Map<?, ?>) ((List<?>) view.get("segments")).getFirst();
        var spans = (List<?>) segment.get("spans");
        var composite = (Map<?, ?>) spans.getFirst();
        assertThat(composite.get("visemeId")).isEqualTo(4);
        assertThat(composite.get("visemeBasis")).isEqualTo("KOKORO_COMPOSITE_ONSET_APPROXIMATION");
        assertThat(((Map<?, ?>) spans.get(1)).containsKey("visemeId")).isFalse();
        var openE = (Map<?, ?>) spans.get(2);
        assertThat(openE.get("visemeId")).isEqualTo(4);
        assertThat(openE.get("visemeBasis")).isEqualTo("GENERAL_IPA_VISEME_TABLE");
    }
}
