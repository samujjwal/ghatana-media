package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaCaptionContracts.CaptionSegment;
import com.ghatana.media.runtime.MediaCaptionContracts.CaptionVersionSnapshot;
import com.ghatana.media.runtime.MediaCaptionContracts.LanguageDisposition;
import com.ghatana.media.runtime.MediaCaptionContracts.ParentVersionKind;
import com.ghatana.media.runtime.MediaCaptionContracts.SegmentOrigin;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaRecorderCaptionSourceTest {
    @Test
    void preservesPlainTextAndExactTiming() {
        var caption = caption(1_000, new CaptionSegment("cue", "Hello & café", 125, 1_250,
                SegmentOrigin.USER_EDITED, Optional.empty()));
        assertThat(MediaDevWebVtt.parse(MediaRecorderCaptionSource.encodeCaption(caption)))
                .containsExactly(new MediaDevWebVtt.Cue(125, 1_250, "Hello & café"));
    }

    @Test
    void refusesToSilentlyDiscardSpeakerIdentity() {
        var caption = caption(1_000, new CaptionSegment("cue", "Hello", 0, 1_000,
                SegmentOrigin.USER_EDITED, Optional.of("Speaker A")));
        assertThatThrownBy(() -> MediaRecorderCaptionSource.encodeCaption(caption))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Speaker labels");
    }

    @Test
    void refusesTimingThatCannotBeRepresentedExactlyInWebVtt() {
        var caption = caption(48_000, CaptionSegment.of("cue", "Hello", 1, 48_000, SegmentOrigin.USER_EDITED));
        assertThatThrownBy(() -> MediaRecorderCaptionSource.encodeCaption(caption))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("exact in milliseconds");
    }

    private static CaptionVersionSnapshot caption(long rate, CaptionSegment segment) {
        return new CaptionVersionSnapshot("request", "a".repeat(64), "caption-v1", "receipt", "artifact",
                "version", ParentVersionKind.TRANSCRIPT_VERSION, "parent", "clock", rate, rate * 2,
                LanguageDisposition.DECLARED_BY_USER, Optional.of("en-US"), List.of(segment),
                Optional.of("purpose"), 1);
    }
}
