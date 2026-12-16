package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MediaDevOutageTest {
    @Test
    void fencedSpeechReplayIsReportedAsUnknownForTheRequestedLane() {
        for (var entry : java.util.Map.of(
                "/dev/v1/speech/syntheses", "SPEECH_SYNTHESIZE",
                "/dev/v1/speech/transcriptions", "SPEECH_TRANSCRIBE").entrySet()) {
            var classified = MediaDevOutage.classify(entry.getKey(), "REQUEST_OUTCOME_UNKNOWN").orElseThrow();
            assertThat(classified.lane().name()).isEqualTo(entry.getValue());
            assertThat(classified.outcome().name()).isEqualTo("UNKNOWN");
            assertThat(MediaDevOutage.enrich(classified, java.util.Map.of())).containsEntry("fallback", "NONE");
        }
        assertThat(MediaDevOutage.classify("/other", "REQUEST_OUTCOME_UNKNOWN")).isEmpty();
    }
}
