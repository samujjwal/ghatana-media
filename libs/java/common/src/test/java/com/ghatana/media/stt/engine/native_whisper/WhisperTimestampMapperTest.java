package com.ghatana.media.stt.engine.native_whisper;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WhisperTimestampMapperTest {
    @Test
    void combinesSubwordPiecesIntoWordTimingsUsingNativeTokenBounds() {
        WhisperNativeResult result = new WhisperNativeResult(
                "Hello world!", "en",
                new String[] {"Hel", "lo", " ", "world", "!"},
                new long[] {0, 5, 10, 11, 18},
                new long[] {5, 10, 11, 18, 19},
                new float[] {0.8f, 0.9f, 1.0f, 0.7f, 1.0f});

        var words = WhisperTimestampMapper.toWords(result);

        assertThat(words).hasSize(2);
        assertThat(words.get(0).word()).isEqualTo("Hello");
        assertThat(words.get(0).startSec()).isZero();
        assertThat(words.get(0).endSec()).isEqualTo(0.1);
        assertThat(words.get(0).confidence()).isCloseTo(0.85, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(words.get(1).word()).isEqualTo("world");
        assertThat(words.get(1).startSec()).isEqualTo(0.11);
        assertThat(words.get(1).endSec()).isEqualTo(0.18);
    }

    @Test
    void refusesToFabricateSeparateWordTimesWhenOneTokenCoversTwoWords() {
        WhisperNativeResult result = new WhisperNativeResult(
                "two words", "en", new String[] {"two words"},
                new long[] {0}, new long[] {12}, new float[] {0.8f});

        assertThatThrownBy(() -> WhisperTimestampMapper.toWords(result))
                .isInstanceOf(com.ghatana.media.common.InferenceError.class)
                .hasMessageContaining("cannot separate multiple words");
    }
}
