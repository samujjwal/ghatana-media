package com.ghatana.media.launcher;

import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddScene;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddTrack;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.PutClip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Scene;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Track;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackKind;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaCanonicalRenderProjectSourceResolverTest {
    private static final String TENANT = "tenant-plan";
    private static final String PRINCIPAL = "principal-plan";

    @Test
    void resolvesExactProjectRevisionAndOrderedTimelineSourceSubset() {
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(
                new MediaDevProjectRenderHttpTest.InMemoryManagedStore());
        try {
            String workspace = projects.workspaceId(TENANT, PRINCIPAL);
            var created = projects.createProject(TENANT, PRINCIPAL, workspace, "Recorder plan", "project-create-1");
            var project = created.project();
            var initial = created.initialRevision();
            var withTimeline = projects.createTimeline(
                    TENANT, PRINCIPAL, project.projectId(), initial.revisionId(), "timeline-main");
            var withSource = projects.editTimeline(
                    TENANT,
                    PRINCIPAL,
                    project.projectId(),
                    "timeline-main",
                    withTimeline.revisionId(),
                    List.of(
                            new AddScene(new Scene("scene-main", 0)),
                            new AddTrack(new Track("video-main", "scene-main", TrackKind.VIDEO, 0)),
                            new PutClip(new Clip(
                                    "clip-late", "scene-main", "video-main",
                                    new SourceVersion("capture-late", "capture-version-late"),
                                    new RationalTime(0, 24, 1, Clock.SOURCE_PRESENTATION),
                                    new RationalTime(24, 24, 1, Clock.SOURCE_PRESENTATION),
                                    new RationalTime(24, 24, 1, Clock.STORY),
                                    new RationalTime(24, 24, 1, Clock.STORY))),
                            new PutClip(new Clip(
                                    "clip-early", "scene-main", "video-main",
                                    new SourceVersion("capture-early", "capture-version-early"),
                                    new RationalTime(0, 24, 1, Clock.SOURCE_PRESENTATION),
                                    new RationalTime(24, 24, 1, Clock.SOURCE_PRESENTATION),
                                    new RationalTime(0, 24, 1, Clock.STORY),
                                    new RationalTime(24, 24, 1, Clock.STORY))),
                            new PutClip(new Clip(
                                    "clip-late-repeat", "scene-main", "video-main",
                                    new SourceVersion("capture-late", "capture-version-late"),
                                    new RationalTime(0, 24, 1, Clock.SOURCE_PRESENTATION),
                                    new RationalTime(24, 24, 1, Clock.SOURCE_PRESENTATION),
                                    new RationalTime(48, 24, 1, Clock.STORY),
                                    new RationalTime(24, 24, 1, Clock.STORY)))));
            var requestRef = new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(
                    TENANT, project.projectId(), withSource.revisionId());

            var sourceSubset = MediaCanonicalRenderProjectSourceResolver.resolve(
                    requestRef,
                    new AuthenticatedPrincipal(TENANT, PRINCIPAL, java.time.Instant.EPOCH),
                    projects);
            var revision = sourceSubset.revision();

            assertThat(revision.tenantId()).isEqualTo(TENANT);
            assertThat(revision.projectId()).isEqualTo(project.projectId());
            assertThat(revision.revisionId()).isEqualTo(withSource.revisionId());
            assertThat(revision.timelines()).hasSize(1);
            assertThat(sourceSubset.timelineSnapshot().timelineId()).isEqualTo("timeline-main");
            assertThat(sourceSubset.orderedArtifactVersionRefs()).containsExactly(
                    new RenderSourceArtifactVersionRef(TENANT, "capture-early", "capture-version-early"),
                    new RenderSourceArtifactVersionRef(TENANT, "capture-late", "capture-version-late"),
                    new RenderSourceArtifactVersionRef(TENANT, "capture-late", "capture-version-late"));
        } finally {
            projects.close();
        }
    }

    @Test
    void refusesForeignOrMissingProjectRevisionWithoutSubstitutingTheHead() {
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(
                new MediaDevProjectRenderHttpTest.InMemoryManagedStore());
        try {
            String workspace = projects.workspaceId(TENANT, PRINCIPAL);
            var created = projects.createProject(TENANT, PRINCIPAL, workspace, "Recorder plan", "project-create-2");
            var principal = new AuthenticatedPrincipal(TENANT, PRINCIPAL, java.time.Instant.EPOCH);

            assertThatThrownBy(() -> MediaCanonicalRenderProjectSourceResolver.resolve(
                    new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(
                            "tenant-other", created.project().projectId(), created.initialRevision().revisionId()),
                    principal,
                    projects))
                    .isInstanceOf(MediaCanonicalRenderProjectSourceResolver.ResolutionFailure.class)
                    .satisfies(failure -> assertThat(
                            ((MediaCanonicalRenderProjectSourceResolver.ResolutionFailure) failure).errorCode())
                            .isEqualTo("SOURCE_NOT_FOUND_OR_NOT_VISIBLE"))
                    .hasMessageContaining("not visible");
            assertThatThrownBy(() -> MediaCanonicalRenderProjectSourceResolver.resolve(
                    new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(
                            TENANT, created.project().projectId(), "revision-not-present"),
                    principal,
                    projects))
                    .isInstanceOf(MediaCanonicalRenderProjectSourceResolver.ResolutionFailure.class)
                    .satisfies(failure -> assertThat(
                            ((MediaCanonicalRenderProjectSourceResolver.ResolutionFailure) failure).errorCode())
                            .isEqualTo("SOURCE_NOT_FOUND_OR_NOT_VISIBLE"))
                    .hasMessageContaining("not available");
        } finally {
            projects.close();
        }
    }

    @Test
    void refusesAmbiguousTimelineSelectionAndEmptyTimelineSources() {
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(
                new MediaDevProjectRenderHttpTest.InMemoryManagedStore());
        try {
            String workspace = projects.workspaceId(TENANT, PRINCIPAL);
            var created = projects.createProject(TENANT, PRINCIPAL, workspace, "Recorder plan", "project-create-3");
            var principal = new AuthenticatedPrincipal(TENANT, PRINCIPAL, java.time.Instant.EPOCH);
            var firstTimeline = projects.createTimeline(
                    TENANT, PRINCIPAL, created.project().projectId(), created.initialRevision().revisionId(),
                    "timeline-one");
            var twoTimelines = projects.createTimeline(
                    TENANT, PRINCIPAL, created.project().projectId(), firstTimeline.revisionId(), "timeline-two");

            assertThatThrownBy(() -> MediaCanonicalRenderProjectSourceResolver.resolve(
                    new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(
                            TENANT, created.project().projectId(), twoTimelines.revisionId()),
                    principal,
                    projects))
                    .isInstanceOf(MediaCanonicalRenderProjectSourceResolver.ResolutionFailure.class)
                    .satisfies(failure -> assertThat(
                            ((MediaCanonicalRenderProjectSourceResolver.ResolutionFailure) failure).errorCode())
                            .isEqualTo("SOURCE_UNAVAILABLE"))
                    .hasMessageContaining("exactly one timeline");

            assertThatThrownBy(() -> MediaCanonicalRenderProjectSourceResolver.resolve(
                    new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(
                            TENANT, created.project().projectId(), firstTimeline.revisionId()),
                    principal,
                    projects))
                    .isInstanceOf(MediaCanonicalRenderProjectSourceResolver.ResolutionFailure.class)
                    .satisfies(failure -> assertThat(
                            ((MediaCanonicalRenderProjectSourceResolver.ResolutionFailure) failure).errorCode())
                            .isEqualTo("SOURCE_UNAVAILABLE"))
                    .hasMessageContaining("no source artifact versions");
        } finally {
            projects.close();
        }
    }

    @Test
    void reportsUnavailableOwnerAsUnknownSourceInsteadOfAssertingMissingRevision() {
        var principal = new AuthenticatedPrincipal(TENANT, PRINCIPAL, java.time.Instant.EPOCH);
        assertThatThrownBy(() -> MediaCanonicalRenderProjectSourceResolver.resolve(
                new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(TENANT, "project-one", "revision-one"),
                principal,
                null))
                .isInstanceOf(MediaCanonicalRenderProjectSourceResolver.ResolutionFailure.class)
                .satisfies(failure -> assertThat(
                        ((MediaCanonicalRenderProjectSourceResolver.ResolutionFailure) failure).errorCode())
                        .isEqualTo("SOURCE_UNAVAILABLE"))
                .hasMessageContaining("owner is unavailable");
    }
}
