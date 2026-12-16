package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaDevGroundedSpeechFramesTest {
    private static MediaDevGroundedClock clock(long denominator) {
        return new MediaDevGroundedClock("clock", 0, 1_000_000,
                new MediaDevGroundedClock.Stream(0, 1, denominator, 0, 0, 320, 180, 0),
                new MediaDevGroundedClock.Stream(1, 1, 16000, 0, 0, 0, 0, 16000));
    }

    private static MediaDevGroundedEvidence.Item speech(String id, long start, long end) {
        return new MediaDevGroundedEvidence.Item(id, MediaDevGroundedEvidence.Kind.TRANSCRIPT_SEGMENT,
                start, end, null, null, "observed speech", "fixture");
    }

    @Test
    void selectsOnlyExactDecodedPtsWithinIntervalsAndBoundsTheSample() {
        var selected = MediaDevGroundedSpeechFrames.select(new long[] {0, 1, 192, 384, 576, 768}, clock(12288),
                List.of(speech("T3", 62000, 63000), speech("T0", 15000, 17000),
                        speech("T2", 46000, 48000), speech("T1", 30000, 32000)));
        assertThat(selected).containsExactly(new MediaDevGroundedSpeechFrames.Selection(2, 192),
                new MediaDevGroundedSpeechFrames.Selection(4, 576), new MediaDevGroundedSpeechFrames.Selection(5, 768));
    }

    @Test
    void doesNotSubstituteNearbyFramesOutsideSpeechOrUnrepresentableTimes() {
        assertThat(MediaDevGroundedSpeechFrames.select(new long[] {0, 1, 192}, clock(12288),
                List.of(speech("T0", 1, 100), speech("T1", 20000, 30000), speech("T2", 50000, 40000)))).isEmpty();
        assertThat(MediaDevGroundedSpeechFrames.select(new long[] {192, 192}, clock(12288),
                List.of(speech("T0", 15000, 16000), speech("T1", 15000, 16000)))).hasSize(1);
        assertThatThrownBy(() -> MediaDevGroundedSpeechFrames.select(new long[200001], clock(12288), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
