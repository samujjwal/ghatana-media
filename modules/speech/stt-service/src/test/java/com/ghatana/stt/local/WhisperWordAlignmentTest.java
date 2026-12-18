package com.ghatana.stt.local;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class WhisperWordAlignmentTest {
    @Test void wordSplitAcceptsOnlyEmptyZeroDurationSpecialSegments() {
        byte[] valid = segments(segment("", 0, 0, token("[_BEG_]", 50365, 0, 0, 0.7)),
                segment(" Hello", 0, 300, token(" Hello", 100, 0, 300, 0.9)));
        assertThat(WhisperWordAlignment.parseWordSegments(valid, "Hello", 16_000, WAV, "m", "r")).isPresent();
        byte[] invalid = segments(segment(" Hello", 0, 0, token(" Hello", 100, 0, 0, 0.9)));
        assertThat(WhisperWordAlignment.parseWordSegments(invalid, "Hello", 16_000, WAV, "m", "r")).isEmpty();
    }
    private static byte[] json(String tokens, String text) {
        return ("{\"transcription\":[{\"text\":\"" + text + "\",\"tokens\":[" + tokens + "]}]}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static String token(String text, int id, int from, int to, double probability) {
        return "{\"text\":\"" + text + "\",\"id\":" + id + ",\"offsets\":{\"from\":" + from
                + ",\"to\":" + to + "},\"p\":" + probability + "}";
    }

    private static String segment(String text, int from, int to, String tokens) {
        return "{\"text\":\"" + text + "\",\"offsets\":{\"from\":" + from + ",\"to\":" + to
                + "},\"tokens\":[" + tokens + "]}";
    }

    private static byte[] segments(String... segments) {
        return ("{\"transcription\":[" + String.join(",", segments) + "]}").getBytes(StandardCharsets.UTF_8);
    }

    @Test void wordSplitUsesOnlyPositiveDirectSegmentBoundsAndConfidentExactWords() {
        String silence = segment("", 0, 160, token("[_BEG_]", 50365, 0, 0, 0.7));
        String la = segment(" La", 160, 180, token(" La", 100, 160, 160, 0.89));
        String casa = segment(" casa.", 180, 490, token(" casa", 101, 180, 490, 0.96)
                + "," + token(".", 102, 490, 490, 0.9));
        var result = WhisperWordAlignment.parseWordSegments(segments(silence, la, casa), "La casa.", 16_000, WAV, "m", "r");
        assertThat(result).isPresent();
        assertThat(result.orElseThrow().timingBasis()).isEqualTo("WHISPER_WORD_SPLIT_SEGMENTS");
        assertThat(result.orElseThrow().words()).containsExactly(new WhisperWordAlignment.Word("la", 160, 180, 0.89),
                new WhisperWordAlignment.Word("casa", 180, 490, 0.96));
        assertThat(WhisperWordAlignment.parseWordSegments(segments(silence, la, casa), "La cosa.", 16_000, WAV, "m", "r")).isEmpty();
        assertThat(WhisperWordAlignment.parseWordSegments(segments(la, casa), "La casa.", 4_000, WAV, "m", "r")).isEmpty();
        for (String invalid : new String[] {
                segment(" La", 160, 160, token(" La", 100, 160, 160, 0.89)),
                segment(" La", 160, 180, token(" La", 100, 160, 160, 0.49)),
                segment(" La casa", 160, 490, token(" La casa", 100, 160, 490, 0.9)),
                segment(" La", 160, 200, token(" La", 100, 160, 160, 0.89))}) {
            assertThat(WhisperWordAlignment.parseWordSegments(segments(invalid, casa), "La casa.", 16_000, WAV, "m", "r"))
                    .isEmpty();
        }
        // The older token-boundary path still refuses a zero-duration word.
        assertThat(WhisperWordAlignment.parse(json(token(" La", 100, 160, 160, 0.89), " La"),
                "La", 16_000, WAV, "m", "r")).isEmpty();
    }

    private static final byte[] WAV = {1, 2, 3};

    @Test
    void groupsActualSubwordOffsetsAndRejectsUnmatchedOrUncertainText() {
        String tokens = token("[_BEG_]", 50365, 0, 0, 0.9) + "," + token(" El", 100, 10, 90, 0.9) + ","
                + token(" tren", 101, 100, 200, 0.8) + "," + token(" llega", 102, 210, 300, 0.9) + ","
                + token(" a", 103, 310, 340, 0.9) + "," + token(" la", 104, 350, 390, 0.9) + ","
                + token(" esta", 105, 400, 470, 0.8) + "," + token("ción", 106, 470, 550, 0.7) + ","
                + token(".", 107, 550, 560, 0.8);
        byte[] json = json(tokens, " El tren llega a la estación.");
        var result = WhisperWordAlignment.parse(json, "El tren llega a la estación.", 16_000, WAV, "model", "runtime");
        assertThat(result).isPresent();
        var last = result.orElseThrow().words().getLast();
        assertThat(last.text()).isEqualTo("estación");
        assertThat(last.startMillis()).isEqualTo(400);
        assertThat(last.endMillis()).isEqualTo(550);
        assertThat(last.minimumTokenProbability()).isEqualTo(0.7);
        assertThat(WhisperWordAlignment.parse(json, "El tren llega a la estación norte.", 16_000, WAV, "m", "r")).isEmpty();
        assertThat(WhisperWordAlignment.parse(json, "El tren llega a la estación.", 8_000, WAV, "m", "r")).isEmpty();
        assertThat(WhisperWordAlignment.parse(json(tokens.replace("\"p\":0.7", "\"p\":0.2"),
                " El tren llega a la estación."), "El tren llega a la estación.", 16_000, WAV, "m", "r")).isEmpty();
    }

    @Test
    void rejectsTokensThatSpanMultipleWordsOrOverlap() {
        assertThat(WhisperWordAlignment.parse(json(token(" two words", 100, 10, 200, 0.9), " two words"),
                "two words", 16_000, WAV, "m", "r")).isEmpty();
        String overlap = token(" two", 100, 10, 200, 0.9) + "," + token(" words", 101, 190, 300, 0.9);
        assertThat(WhisperWordAlignment.parse(json(overlap, " two words"), "two words", 16_000, WAV, "m", "r")).isEmpty();
    }

    @Test
    void acceptsQuantizedSubwordsOnlyWithinAPositiveOrderedWordInterval() {
        String tokens = token(" esta", 100, 100, 100, 0.9) + "," + token("ci", 101, 100, 210, 0.8)
                + "," + token("ón", 102, 210, 210, 0.7);
        var result = WhisperWordAlignment.parse(json(tokens, " estación"), "estación", 16_000, WAV, "m", "r");
        assertThat(result).isPresent();
        assertThat(result.orElseThrow().words()).containsExactly(new WhisperWordAlignment.Word("estación", 100, 210, 0.7));

        String pointsOnly = token(" esta", 100, 100, 100, 0.9) + "," + token("ción", 101, 200, 200, 0.9);
        String overlap = token(" esta", 100, 100, 200, 0.9) + "," + token("ción", 101, 190, 250, 0.9);
        String backwards = token(" esta", 100, 100, 200, 0.9) + "," + token("ción", 101, 210, 205, 0.9);
        for (String invalid : new String[] {pointsOnly, overlap, backwards}) {
            assertThat(WhisperWordAlignment.parse(json(invalid, " estación"), "estación", 16_000, WAV, "m", "r"))
                    .isEmpty();
        }
    }

    @Test
    void ignoresWhisperTimestampTokensWithoutDiscardingOrdinaryText() {
        String tokens = token("[_TT_0]", 50364, 0, 0, 0.9) + ","
                + token(" Hola", 100, 10, 150, 0.9) + "," + token("[_TT_15]", 50379, 150, 150, 0.9);
        var result = WhisperWordAlignment.parse(json(tokens, " Hola"), "Hola", 16_000, WAV, "m", "r");
        assertThat(result).isPresent();
        assertThat(result.orElseThrow().words()).containsExactly(new WhisperWordAlignment.Word("hola", 10, 150, 0.9));
        String ordinary = tokens.replace("\"id\":50364", "\"id\":100");
        assertThat(WhisperWordAlignment.parse(json(ordinary, " Hola"), "Hola", 16_000, WAV, "m", "r")).isEmpty();
    }
}
