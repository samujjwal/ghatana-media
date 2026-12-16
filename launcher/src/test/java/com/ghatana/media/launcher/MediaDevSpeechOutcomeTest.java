package com.ghatana.media.launcher;

import com.ghatana.stt.local.LocalSpeechException;
import com.ghatana.tts.local.LocalTtsException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MediaDevSpeechOutcomeTest {
    @Test void dispatchedRecognitionFailuresCannotAdvertiseSafeRetry() {
        for (var code : List.of(LocalSpeechException.Code.TIMEOUT, LocalSpeechException.Code.CANCELLED,
                LocalSpeechException.Code.OUTPUT_TOO_LARGE, LocalSpeechException.Code.PROCESS_FAILED)) {
            var result = MediaDevSpeechRuntime.speechFailure(new LocalSpeechException(code, "failed"), "request");
            assertThat(result.code()).isEqualTo("SPEECH_OUTCOME_UNKNOWN");
            assertThat(result.details()).containsEntry("retrySafe", false).containsEntry("requestId", "request")
                    .containsKey("causeStatus").containsKey("causeCode");
            assertThat(result.noEffect()).isFalse();
        }
        assertThat(MediaDevSpeechRuntime.speechFailure(
                new LocalSpeechException(LocalSpeechException.Code.INVALID_INPUT, "invalid"), "request").noEffect()).isTrue();
    }

    @Test void dispatchedSynthesisFailuresRetainTheirCauseAndExplicitRefusalsRemainNoEffect() {
        for (var code : List.of(LocalTtsException.Code.TIMEOUT, LocalTtsException.Code.CANCELLED,
                LocalTtsException.Code.OUTPUT_TOO_LARGE, LocalTtsException.Code.PROCESS_FAILED)) {
            var result = MediaDevSpeechRuntime.speechFailure(new LocalTtsException(code, "failed"), "request");
            assertThat(result.code()).isEqualTo("SPEECH_OUTCOME_UNKNOWN");
            assertThat(result.details()).containsEntry("retrySafe", false).containsEntry("requestId", "request")
                    .containsKey("causeStatus").containsKey("causeCode");
            assertThat(result.noEffect()).isFalse();
        }
        assertThat(MediaDevSpeechRuntime.speechFailure(
                new LocalTtsException(LocalTtsException.Code.WORKER_BUSY, "busy"), "request").noEffect()).isTrue();
    }
}
