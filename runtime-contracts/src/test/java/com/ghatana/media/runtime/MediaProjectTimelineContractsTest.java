package com.ghatana.media.runtime;

import static com.ghatana.media.runtime.MediaProjectTimelineContracts.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class MediaProjectTimelineContractsTest {
    @Test
    void projectListRecordsRequireCurrentPdpProjectStateIds() {
        for (String state : List.of("ACTIVE", "ARCHIVED")) {
            assertThat(new ProjectListRecord("project-1", "workspace-1", "Project", state, "revision-1")
                    .projectState()).isEqualTo(state);
        }

        for (String invalid : List.of("active", " ARCHIVED", "ARCHIVED ", "PAUSED")) {
            assertThatThrownBy(() -> new ProjectListRecord("project-1", "workspace-1", "Project", invalid,
                    "revision-1"))
                    .as("project state %s", invalid)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("projectState");
        }
    }

    @Test
    void canonicalProjectListContextCarriesExactIdentityMembershipAndObservationTimes() {
        Instant checkedAt = Instant.parse("2026-12-04T12:00:00Z");
        CanonicalProjectListContext context = new CanonicalProjectListContext(
                "tenant-1", "principal-1", "workspace-1", 1_796_486_400L,
                CanonicalProjectListContext.DIRECT_DELEGATION_REF,
                CanonicalProjectListContext.LIST_PROJECTS_SCOPE, "membership-revision-7",
                checkedAt, checkedAt.plusSeconds(300));

        assertThat(context.actor()).isEqualTo(new Actor("tenant-1", "principal-1"));
        assertThat(context.workspaceId()).isEqualTo("workspace-1");
        assertThat(context.membershipRevision()).isEqualTo("membership-revision-7");
        assertThatThrownBy(() -> new CanonicalProjectListContext(
                "tenant-1", "principal-1", "workspace-1", -1,
                CanonicalProjectListContext.DIRECT_DELEGATION_REF,
                CanonicalProjectListContext.LIST_PROJECTS_SCOPE, "membership-revision-7",
                checkedAt, checkedAt.plusSeconds(300)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("identityEpoch");
        assertThatThrownBy(() -> new CanonicalProjectListContext(
                "tenant-1", "principal-1", "workspace-1", 1,
                CanonicalProjectListContext.DIRECT_DELEGATION_REF,
                CanonicalProjectListContext.LIST_PROJECTS_SCOPE, " ",
                checkedAt, checkedAt.plusSeconds(300)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("membershipRevision");
        assertThatThrownBy(() -> new CanonicalProjectListContext(
                "tenant-1", "principal-1", "workspace-1", 1,
                CanonicalProjectListContext.DIRECT_DELEGATION_REF,
                CanonicalProjectListContext.LIST_PROJECTS_SCOPE, "membership-revision-7",
                checkedAt, checkedAt))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("membershipExpiresAt");
    }

    @Test
    void exactTimelineIdentitiesRejectSurroundingWhitespace() {
        assertThatThrownBy(() -> new SourceVersion(" artifact", "version"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("artifactId");
        assertThatThrownBy(() -> new SourceVersion("artifact", "version "))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("artifactVersionId");
        assertThatThrownBy(() -> new Scene(" scene", 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("sceneId");
        assertThatThrownBy(() -> new Actor("tenant", " principal"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("principalId");
        assertThatThrownBy(() -> new Graph("timeline ", List.of(), List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("timelineId");
    }

    @Test
    void typedIdentitiesEnforcePdpOpaqueIdAndVersionIdScalars() {
        String maxId = "A" + "a".repeat(127);
        assertThat(new Actor(maxId, "principal:1").tenantId()).isEqualTo(maxId);
        assertThat(new SourceVersion("artifact_1", "version+1").artifactVersionId()).isEqualTo("version+1");

        for (String invalid : List.of("", "_first", "has space", "é", "a".repeat(129))) {
            assertThatThrownBy(() -> new Actor(invalid, "principal"))
                    .as("tenant opaque id %s", invalid)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new Graph(invalid, List.of(), List.of(), List.of()))
                    .as("timeline opaque id %s", invalid)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new SourceVersion("artifact", "_version"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("artifactVersionId");
        assertThatThrownBy(() -> new SourceVersion("artifact", "v".repeat(129)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("artifactVersionId");
        assertThatThrownBy(() -> new SourceVersion("artifact/1", "version"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("artifactId");
    }

    @Test
    void rationalTimesNormalizeAndCompareExactlyAtLongDurations() {
        RationalTime ntsc = new RationalTime(30_000L * 60L * 60L * 24L, 30_000, 1_001, Clock.STORY);
        RationalTime sameInstant = new RationalTime(24L * 60L * 60L * 24L, 24, 1, Clock.STORY);

        assertThat(ntsc.rateNumerator()).isEqualTo(30_000);
        assertThat(ntsc.rateDenominator()).isEqualTo(1_001);
        assertThat(ntsc.compareTo(sameInstant)).isPositive();
        RationalTime frame = new RationalTime(1_001, 30_000, 1, Clock.STORY);
        RationalTime accumulated = new RationalTime(0, 1, 1, Clock.STORY);
        for (int i = 0; i < 100_000; i++) accumulated = accumulated.plus(frame);
        assertThat(accumulated.compareTo(new RationalTime(100_100_000L, 30_000, 1, Clock.STORY))).isZero();
        RationalTime framePair = new RationalTime(1, 24, 1, Clock.STORY)
                .plus(new RationalTime(1, 24, 1, Clock.STORY));
        assertThat(framePair.ticks()).isEqualTo(2);
        assertThat(framePair.rateNumerator()).isEqualTo(24);
        assertThat(framePair.rateDenominator()).isEqualTo(1);
        assertThatThrownBy(() -> new RationalTime(Long.MAX_VALUE, 24, 1, Clock.STORY)
                .plus(new RationalTime(1, 24, 1, Clock.STORY)))
                .isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> ntsc.compareTo(new RationalTime(0, 1, 1, Clock.SOURCE_PRESENTATION)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ntsc.plus(new RationalTime(1, 1, 1, Clock.SOURCE_PRESENTATION)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rationalTimesRejectNegativeTicksAndNonPositiveRates() {
        assertThatThrownBy(() -> new RationalTime(-1, 24, 1, Clock.STORY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RationalTime(0, 0, 1, Clock.STORY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RationalTime(0, 24, 0, Clock.STORY))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rationalTimeValueEqualityIgnoresEquivalentTickRateRepresentations() {
        RationalTime halfSecondAtTwoTicksPerSecond = new RationalTime(1, 2, 1, Clock.STORY);
        RationalTime halfSecondAtFourTicksPerSecond = new RationalTime(2, 4, 1, Clock.STORY);

        assertThat(halfSecondAtTwoTicksPerSecond.compareTo(halfSecondAtFourTicksPerSecond)).isZero();
        assertThat(halfSecondAtTwoTicksPerSecond).isEqualTo(halfSecondAtFourTicksPerSecond);
        assertThat(halfSecondAtTwoTicksPerSecond.hashCode()).isEqualTo(halfSecondAtFourTicksPerSecond.hashCode());
        assertThat(new RationalTime(0, Long.MAX_VALUE, 1, Clock.STORY))
                .isEqualTo(new RationalTime(0, 1, 1, Clock.STORY));
    }

    @Test
    void graphRejectsDetachedOrCrossSceneNodesAndSourceStoryClockMixing() {
        Scene scene = new Scene("scene-1", 0);
        Track track = new Track("track-1", scene.sceneId(), TrackKind.VIDEO, 0);
        Clip clip = clip("clip-1", scene.sceneId(), track.trackId());

        assertThatThrownBy(() -> new Graph("timeline", List.of(scene), List.of(track),
                List.of(new Clip(clip.clipId(), "other-scene", track.trackId(), clip.source(), clip.sourceIn(),
                        clip.sourceOut(), clip.storyStart(), clip.storyDuration()))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("same graph scene");
        assertThatThrownBy(() -> new Clip("bad", "scene-1", "track-1", clip.source(),
                new RationalTime(0, 24, 1, Clock.STORY), clip.sourceOut(), clip.storyStart(), clip.storyDuration()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("clock domains");
    }

    @Test
    void creditSemanticRoleIsOnlyValidForOverlayTracks() {
        Track credit = new Track("credit-track", "scene", TrackKind.OVERLAY, 0, TrackSemanticRole.CREDIT);
        Track genericOverlay = new Track("generic-overlay", "scene", TrackKind.OVERLAY, 1);

        assertThat(credit.semanticRole()).isEqualTo(TrackSemanticRole.CREDIT);
        assertThat(genericOverlay.semanticRole()).isNull();
        assertThatThrownBy(() -> new Track("audio-track", "scene", TrackKind.AUDIO, 0, TrackSemanticRole.CREDIT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("track semanticRole is supported only on OVERLAY tracks");
    }

    @Test
    void graphEnforcesUniqueNodeIdsAndDeclaredOrderScopes() {
        Scene first = new Scene("scene-1", 0);
        Scene second = new Scene("scene-2", 1);
        Track firstTrack = new Track("track-1", first.sceneId(), TrackKind.VIDEO, 0);
        Track secondTrack = new Track("track-2", second.sceneId(), TrackKind.AUDIO, 0);
        Clip firstClip = clip("clip-1", first.sceneId(), firstTrack.trackId());

        assertThatThrownBy(() -> new Graph("timeline", List.of(first, new Scene("scene-1", 1)), List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("duplicate sceneId");
        assertThatThrownBy(() -> new Graph("timeline", List.of(first, new Scene("scene-2", 0)), List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("duplicate scene order");
        assertThatThrownBy(() -> new Graph("timeline", List.of(first, second),
                List.of(firstTrack, new Track("track-1", second.sceneId(), TrackKind.AUDIO, 0)), List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("duplicate trackId");
        assertThatThrownBy(() -> new Graph("timeline", List.of(first),
                List.of(firstTrack, new Track("track-2", first.sceneId(), TrackKind.AUDIO, 0)), List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("duplicate track order within scene");
        assertThatThrownBy(() -> new Graph("timeline", List.of(first), List.of(firstTrack),
                List.of(firstClip, clip("clip-1", first.sceneId(), firstTrack.trackId()))))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("duplicate clipId");

        Graph graph = new Graph("timeline", List.of(first, second), List.of(firstTrack, secondTrack), List.of());
        assertThat(graph.tracks()).containsExactly(firstTrack, secondTrack);
    }

    @Test
    void graphRejectsDetachedTracksAndClips() {
        Scene scene = new Scene("scene-1", 0);
        Track track = new Track("track-1", scene.sceneId(), TrackKind.VIDEO, 0);
        Clip clip = clip("clip-1", scene.sceneId(), track.trackId());

        assertThatThrownBy(() -> new Graph("timeline", List.of(scene),
                List.of(new Track("detached-track", "missing-scene", TrackKind.VIDEO, 0)), List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("track references a missing scene");
        assertThatThrownBy(() -> new Graph("timeline", List.of(scene), List.of(), List.of(clip)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("clip scene and track must belong to the same graph scene");
    }

    @Test
    void clipSourceIntervalAndStoryDurationMustBePositive() {
        SourceVersion source = new SourceVersion("artifact", "version");
        RationalTime sourceStart = new RationalTime(0, 24, 1, Clock.SOURCE_PRESENTATION);
        RationalTime sourceEnd = new RationalTime(24, 24, 1, Clock.SOURCE_PRESENTATION);
        RationalTime storyStart = new RationalTime(0, 24, 1, Clock.STORY);
        RationalTime storyDuration = new RationalTime(24, 24, 1, Clock.STORY);

        assertThatThrownBy(() -> new Clip("equal-source", "scene", "track", source,
                sourceStart, sourceStart, storyStart, storyDuration))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("clip source interval and story duration must be positive");
        assertThatThrownBy(() -> new Clip("reversed-source", "scene", "track", source,
                sourceEnd, sourceStart, storyStart, storyDuration))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("clip source interval and story duration must be positive");
        assertThatThrownBy(() -> new Clip("zero-story", "scene", "track", source,
                sourceStart, sourceEnd, storyStart, new RationalTime(0, 24, 1, Clock.STORY)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("clip source interval and story duration must be positive");
    }


    @Test
    void clipStoryEndUsesExactRationalAdditionAndRejectsUnrepresentableOverflow() {
        Scene scene = new Scene("scene", 0);
        Track track = new Track("track", scene.sceneId(), TrackKind.VIDEO, 0);
        Clip fractional = new Clip("fractional", scene.sceneId(), track.trackId(),
                new SourceVersion("artifact", "version"),
                new RationalTime(0, 24, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(24, 24, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(1, 3, 1, Clock.STORY),
                new RationalTime(1, 6, 1, Clock.STORY));
        assertThat(fractional.storyEnd()).isEqualTo(new RationalTime(1, 2, 1, Clock.STORY));

        assertThatThrownBy(() -> new Clip("overflow", scene.sceneId(), track.trackId(),
                new SourceVersion("artifact", "version"),
                new RationalTime(0, 24, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(24, 24, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(Long.MAX_VALUE, 1, 1, Clock.STORY),
                new RationalTime(1, 1, 1, Clock.STORY)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("story interval end is not representable");
    }

    @Test
    void graphSnapshotsAreImmutableAndCanonicalizedByDeclaredOrder() {
        Scene later = new Scene("a-scene", 1);
        Scene earlier = new Scene("z-scene", 0);
        Track laterTrack = new Track("a-track-later", later.sceneId(), TrackKind.VIDEO, 0);
        Track earlierSecondTrack = new Track("a-track-second", earlier.sceneId(), TrackKind.VIDEO, 1);
        Track earlierFirstTrack = new Track("z-track-first", earlier.sceneId(), TrackKind.AUDIO, 0);
        Clip laterClip = clip("a-clip-later", later.sceneId(), laterTrack.trackId());
        Clip earlierSecondClip = clip("a-clip-second", earlier.sceneId(), earlierSecondTrack.trackId());
        Clip earlierFirstClip = clip("z-clip-first", earlier.sceneId(), earlierFirstTrack.trackId());
        Graph graph = new Graph("timeline", List.of(later, earlier),
                List.of(laterTrack, earlierSecondTrack, earlierFirstTrack),
                List.of(laterClip, earlierSecondClip, earlierFirstClip));

        assertThat(graph.scenes()).extracting(Scene::sceneId).containsExactly("z-scene", "a-scene");
        assertThat(graph.tracks()).extracting(Track::trackId)
                .containsExactly("z-track-first", "a-track-second", "a-track-later");
        assertThat(graph.clips()).extracting(Clip::clipId)
                .containsExactly("z-clip-first", "a-clip-second", "a-clip-later");
        assertThatThrownBy(() -> graph.scenes().add(new Scene("scene-third", 2)))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    static Clip clip(String id, String sceneId, String trackId) {
        return new Clip(id, sceneId, trackId, new SourceVersion("artifact-1", "version-7"),
                new RationalTime(0, 30_000, 1_001, Clock.SOURCE_PRESENTATION),
                new RationalTime(30_000, 30_000, 1_001, Clock.SOURCE_PRESENTATION),
                new RationalTime(86_400L * 24, 24, 1, Clock.STORY),
                new RationalTime(24, 24, 1, Clock.STORY));
    }
}
