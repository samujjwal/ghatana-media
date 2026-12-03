package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Graph;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Scene;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TimelineSnapshot;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Track;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackKind;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackSemanticRole;
import com.ghatana.media.runtime.MediaTimebase;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaDevCompositePlanTest {
    private static final MediaDevCompositePlan.Spec SPEC = new MediaDevCompositePlan.Spec(
            320, 240, 30, MediaDevCompositePlan.GapPolicy.REFUSE, MediaDevCompositePlan.CaptionMode.NONE,
            MediaDevCompositePlan.Color.NEUTRAL, List.of(), List.of());
    private static final MediaDevCompositePlan.Limits LIMITS = new MediaDevCompositePlan.Limits(64, 120);

    @Test
    void sourceTrimPreservesHalfOpenBoundariesAnExactNanosecondPastNativeTicks() {
        MediaTimebase clock = new MediaTimebase(15_360, 1);
        long elapsedSeconds = 86_399;
        long tick = elapsedSeconds * clock.numerator();
        RationalTime onTick = new RationalTime(elapsedSeconds, 1, 1, Clock.SOURCE_PRESENTATION);
        RationalTime justAfter = new RationalTime(
                elapsedSeconds * 1_000_000_000L + 1, 1_000_000_000L, 1, Clock.SOURCE_PRESENTATION);
        assertThat(MediaDevCompositePlan.firstSourceTickAtOrAfter(onTick, clock, "sourceIn")).isEqualTo(tick);
        assertThat(MediaDevCompositePlan.firstSourceTickAtOrAfter(justAfter, clock, "sourceIn")).isEqualTo(tick + 1);
        RationalTime nextSecond = justAfter.plus(new RationalTime(1, 1, 1, Clock.SOURCE_PRESENTATION));
        assertThat(MediaDevCompositePlan.firstSourceTickAtOrAfter(nextSecond, clock, "sourceOut"))
                .isEqualTo(tick + clock.numerator() + 1);
    }

    @Test
    void canonicalFinalPlayableRequiresOneExactFinalFiveSecondCreditClip() {
        MediaDevCompositePlan.Planned planned = MediaDevCompositePlan.planCanonicalFinalPlayable(
                timeline(true, 5_000, 5_000, 1, false), SPEC, LIMITS);

        assertThat(planned.totalFrames()).isEqualTo(300);
        assertThat(planned.creditSlate()).isNotNull();
        assertThat(planned.creditSlate().startFrame()).isEqualTo(150);
        assertThat(planned.creditSlate().frames()).isEqualTo(150);
        assertThat(planned.overlays()).isEmpty();
    }

    @Test
    void canonicalFinalPlayableRejectsMissingOrWrongRoleCreditBeforeSourceResolution() {
        assertPlanRefused(timeline(false, 0, 0, 0, false), "CREDIT_SLATE_REQUIRED");
        assertPlanRefused(timeline(false, 5_000, 5_000, 1, true), "CREDIT_SLATE_REQUIRED");
    }

    @Test
    void canonicalFinalPlayableRejectsDuplicateCreditTracksOrClipsBeforeSourceResolution() {
        assertPlanRefused(timeline(true, 5_000, 5_000, 1, false, true), "CREDIT_SLATE_DUPLICATE");
        assertPlanRefused(timeline(true, 5_000, 5_000, 2, false), "CREDIT_SLATE_CLIP_REQUIRED");
    }

    @Test
    void canonicalFinalPlayableRejectsCreditOutsideTheExactFinalFiveSeconds() {
        assertPlanRefused(timeline(true, 4_000, 5_000, 1, false), "CREDIT_SLATE_INTERVAL_INVALID");
        assertPlanRefused(timeline(true, 5_000, 4_000, 1, false), "CREDIT_SLATE_INTERVAL_INVALID");
        assertPlanRefused(timeline(true, 5_001, 4_999, 1, false), "TIME_NOT_FRAME_ALIGNED");
    }

    @Test
    void canonicalFinalPlayableRejectsVideoSequenceShorterThanFiveSeconds() {
        assertPlanRefused(timeline(true, 0, 5_000, 1, false, false, 4_000), "CREDIT_SLATE_INTERVAL_INVALID");
    }

    @Test
    void ordinaryCompositeKeepsGenericOverlayPlacementBehavior() {
        TimelineSnapshot timeline = timeline(false, 2_000, 2_000, 1, true);
        MediaDevCompositePlan.Spec withPlacement = new MediaDevCompositePlan.Spec(
                320, 240, 30, MediaDevCompositePlan.GapPolicy.REFUSE, MediaDevCompositePlan.CaptionMode.NONE,
                MediaDevCompositePlan.Color.NEUTRAL,
                List.of(new MediaDevCompositePlan.Overlay("credit-clip-0", 12, 20, 0.5)), List.of());

        MediaDevCompositePlan.Planned planned = MediaDevCompositePlan.plan(timeline, withPlacement, LIMITS);

        assertThat(planned.creditSlate()).isNull();
        assertThat(planned.overlays()).hasSize(1);
        assertThat(planned.overlays().getFirst().clip().clipId()).isEqualTo("credit-clip-0");
    }

    private static void assertPlanRefused(TimelineSnapshot timeline, String code) {
        assertThatThrownBy(() -> MediaDevCompositePlan.planCanonicalFinalPlayable(timeline, SPEC, LIMITS))
                .isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class,
                        refusal -> assertThat(refusal.code()).isEqualTo(code));
    }

    private static TimelineSnapshot timeline(boolean creditRole, long creditStartMs, long creditDurationMs,
                                             int creditClipCount, boolean genericOverlay) {
        return timeline(creditRole, creditStartMs, creditDurationMs, creditClipCount, genericOverlay, false);
    }

    private static TimelineSnapshot timeline(boolean creditRole, long creditStartMs, long creditDurationMs,
                                             int creditClipCount, boolean genericOverlay, boolean duplicateCreditTrack) {
        return timeline(creditRole, creditStartMs, creditDurationMs, creditClipCount, genericOverlay,
                duplicateCreditTrack, 10_000);
    }

    private static TimelineSnapshot timeline(boolean creditRole, long creditStartMs, long creditDurationMs,
                                             int creditClipCount, boolean genericOverlay, boolean duplicateCreditTrack,
                                             long videoDurationMs) {
        Scene scene = new Scene("scene-main", 0);
        List<Track> tracks = new ArrayList<>();
        tracks.add(new Track("video-main", scene.sceneId(), TrackKind.VIDEO, 0));
        if (creditRole || genericOverlay) {
            tracks.add(new Track("credit-main", scene.sceneId(), TrackKind.OVERLAY, 1,
                    creditRole ? TrackSemanticRole.CREDIT : null));
        }
        if (duplicateCreditTrack) {
            tracks.add(new Track("credit-extra", scene.sceneId(), TrackKind.OVERLAY, 2, TrackSemanticRole.CREDIT));
        }
        List<Clip> clips = new ArrayList<>();
        clips.add(clip("video-clip", scene.sceneId(), "video-main", 0, videoDurationMs, 0, videoDurationMs));
        if (genericOverlay && !creditRole) {
            clips.add(clip("credit-clip-0", scene.sceneId(), "credit-main", 0, 2_000, 2_000, 2_000));
        } else {
            for (int index = 0; index < creditClipCount; index++) {
                String trackId = duplicateCreditTrack && index == 1 ? "credit-extra" : "credit-main";
                clips.add(clip("credit-clip-" + index, scene.sceneId(), trackId, 0, creditDurationMs,
                        creditStartMs, creditDurationMs));
            }
        }
        return new TimelineSnapshot("timeline-v1", new Graph("timeline-main", List.of(scene), tracks, clips));
    }

    private static Clip clip(String clipId, String sceneId, String trackId, long sourceInMs, long sourceOutMs,
                             long storyStartMs, long storyDurationMs) {
        return new Clip(clipId, sceneId, trackId, new SourceVersion("artifact-" + clipId, "version-" + clipId),
                time(sourceInMs, Clock.SOURCE_PRESENTATION), time(sourceOutMs, Clock.SOURCE_PRESENTATION),
                time(storyStartMs, Clock.STORY), time(storyDurationMs, Clock.STORY));
    }

    private static RationalTime time(long millis, Clock clock) {
        return new RationalTime(millis, 1000, 1, clock);
    }
}
