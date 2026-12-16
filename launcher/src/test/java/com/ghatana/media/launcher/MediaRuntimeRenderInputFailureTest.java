package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MediaRuntimeRenderInputFailureTest {
    @Test
    void classifiesOnlyKnownInputRefusals() {
        var invalid = new MediaDevSpeechRuntime.SpeechRefusedException(422, "SOURCE_NOT_DECODABLE", "invalid");
        var ambiguous = new MediaDevSpeechRuntime.SpeechRefusedException(422, "AUDIO_PEAK_CEILING_UNREACHABLE", "unknown");
        assertThat(MediaRuntime.canonicalRenderPreDispatchInputFailure(new IllegalStateException(invalid)))
                .isEqualTo("SOURCE_NOT_DECODABLE");
        assertThat(MediaRuntime.canonicalRenderPreDispatchInputFailure(ambiguous)).isNull();
        assertThat(MediaRuntime.canonicalRenderPreDispatchInputFailure(new IllegalStateException("SOURCE_NOT_DECODABLE")))
                .isNull();
    }
}
