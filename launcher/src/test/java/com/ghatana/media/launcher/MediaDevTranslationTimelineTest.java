package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

class MediaDevTranslationTimelineTest {
    private static MediaDevTranslationRuntime.Segment segment(String id, long start, long end) {
        return new MediaDevTranslationRuntime.Segment(id, start, end, "source", "translated");
    }

    @Test void rejectsOverlapAndWindowsOutsideTheDecodedSource() {
        var clock = new MediaDevDubSupport.SourceClock(null, 24_000, 24_000);
        MediaDevTranslationRuntime.validateTimeline(List.of(segment("a", 0, 500), segment("b", 500, 1000)), clock);
        assertThatThrownBy(() -> MediaDevTranslationRuntime.validateTimeline(
                List.of(segment("a", 0, 600), segment("b", 500, 1000)), clock))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        assertThatThrownBy(() -> MediaDevTranslationRuntime.validateTimeline(List.of(segment("a", 0, 1001)), clock))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
    }

    @Test void preservesFractionalSourceDurationAtOutputSampleRate() throws Exception {
        var clock = new MediaDevDubSupport.SourceClock(null, 16_000, 16_001);
        var segment = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("a", 0, 1000, new short[10]), null);
        short[] track = MediaDevDubTiming.assembleOnClock(List.of(segment), clock);
        assertThat(track).hasSize(24_002);
    }
}
