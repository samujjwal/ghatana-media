package com.ghatana.media.tts.engine.onnx;

import org.junit.jupiter.api.Test;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PiperConfiguredVoiceTest {
    @Test
    void acceptsOnlyTheConfiguredVoice() {
        assertThatCode(() -> ConfiguredVoiceId.require("en_US-lessac-medium", "en_US-lessac-medium"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> ConfiguredVoiceId.require("other-voice", "en_US-lessac-medium"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ConfiguredVoiceId.require(" ", "en_US-lessac-medium"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ConfiguredVoiceId.require(null, "en_US-lessac-medium"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void synthesisSelectionRejectsUnloadedVoicesAndUnsupportedLanguages() {
        String configured = "en_US-ljspeech-medium";
        assertThatCode(() -> ConfiguredVoiceId.requireSelection(null, configured, null)).doesNotThrowAnyException();
        assertThatCode(() -> ConfiguredVoiceId.requireSelection(configured, configured, Locale.US))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> ConfiguredVoiceId.requireSelection("other-voice", configured, Locale.US))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ConfiguredVoiceId.requireSelection(configured, configured, Locale.forLanguageTag("ne")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ConfiguredVoiceId.requireSelection(configured, configured, Locale.UK))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ConfiguredVoiceId.requireSelection(" ", configured, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
