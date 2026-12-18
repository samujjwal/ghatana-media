package com.ghatana.media.tts.engine.onnx;

import java.util.Locale;

/** Package-local validation for adapters whose configured voice is already loaded. */
final class ConfiguredVoiceId {
    private ConfiguredVoiceId() { }

    static void require(String requestedId, String configuredId) {
        if (requestedId == null || requestedId.isBlank()) {
            throw new IllegalArgumentException("voiceId must not be blank");
        }
        if (!requestedId.equals(configuredId)) {
            throw new IllegalArgumentException("Voice is not configured for this engine");
        }
    }

    /** A missing selection uses the loaded voice. Explicit selections must match it. */
    static void requireSelection(String requestedId, String configuredId, Locale language) {
        if (requestedId != null) require(requestedId, configuredId);
        // The loaded Piper phonemizer supports generic English and en-US.
        if (language != null && !Locale.ENGLISH.equals(language) && !Locale.US.equals(language)) {
            throw new IllegalArgumentException("Language is not supported by the configured Piper voice");
        }
    }
}
