package com.ghatana.media.stt.engine.native_whisper;

import java.util.Locale;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WhisperLanguageTest {
    @Test
    void mapsUndeterminedLocalesToAutomaticTranscriptionAndPreservesExplicitLocale() {
        assertThat(WhisperLanguage.code(Locale.ROOT)).isEqualTo("auto");
        assertThat(WhisperLanguage.code(Locale.forLanguageTag("und"))).isEqualTo("auto");
        assertThat(WhisperLanguage.code(Locale.forLanguageTag("auto"))).isEqualTo("auto");
        assertThat(WhisperLanguage.code(Locale.forLanguageTag("es-MX"))).isEqualTo("es-MX");
    }
}
