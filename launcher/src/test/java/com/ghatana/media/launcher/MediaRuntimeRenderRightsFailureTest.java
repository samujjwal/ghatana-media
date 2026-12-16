package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class MediaRuntimeRenderRightsFailureTest {
    @Test
    void recognizesOnlyTypedRightsFailures() {
        var denied = new MediaDevSpeechRuntime.SpeechRefusedException(403, "RIGHTS_DECISION_DENIED", "denied");
        assertThat(MediaRuntime.canonicalRenderPreDispatchRightsFailure(new IllegalStateException(denied)))
                .isEqualTo("RIGHTS_DECISION_DENIED");
        var unavailable = new MediaDevSpeechRuntime.SpeechRefusedException(
                422, "RIGHTS_AUTHORITY_UNAVAILABLE", "unavailable");
        assertThat(MediaRuntime.canonicalRenderPreDispatchRightsFailure(unavailable))
                .isEqualTo("RIGHTS_AUTHORITY_UNAVAILABLE");
        var ambiguous = new MediaDevSpeechRuntime.SpeechRefusedException(503, "SPEECH_OUTCOME_UNKNOWN", "unknown");
        assertThat(MediaRuntime.canonicalRenderPreDispatchRightsFailure(ambiguous)).isNull();
        assertThat(MediaRuntime.canonicalRenderPreDispatchRightsFailure(new IllegalStateException("denied"))).isNull();
    }
}
