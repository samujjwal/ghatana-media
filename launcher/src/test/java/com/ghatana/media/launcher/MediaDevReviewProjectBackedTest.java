package com.ghatana.media.launcher;

import com.ghatana.media.production.review.InMemoryReviewStore;
import com.ghatana.media.production.review.ManagedReviewStore;
import com.ghatana.media.production.review.ReviewAssignmentStore;
import com.ghatana.media.production.review.ReviewContracts;
import com.ghatana.media.production.review.ReviewContracts.*;
import com.ghatana.media.production.timeline.InMemoryProjectTimelineStore;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddScene;
import com.ghatana.media.runtime.ManagedProjectTimelineStore;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Created;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Project;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Scene;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TimelineSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaDevReviewProjectBackedTest {
    private static final String TENANT = "tenant-review-project-bound";
    private static final String OWNER = "owner-review-project-bound";
    private static final String REVIEWER = "reviewer-review-project-bound";
    private static final String ARTIFACT = "render-output";
    private static final String VERSION = "render-output-v1";
    private static final String JOB = "canonical-render-job";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-03T12:00:00Z"), ZoneOffset.UTC);

    @Test
    void canonicalRecorderDecisionUsesProducingHeadAndReplaysAsStaleAfterHeadMoves() {
        var projectStore = new InMemoryManagedTimelineStore();
        var projects = new MediaDevProjectTimelineRuntime(projectStore);
        var project = projects.createProject(TENANT, OWNER, projects.workspaceId(TENANT, OWNER),
                "Review project", "create-review-project");
        Revision initial = projects.createTimeline(TENANT, OWNER, project.project().projectId(),
                project.initialRevision().revisionId(), "timeline-main");
        String producingRevision = initial.revisionId();

        var currentProjectHead = new AtomicReference<>(producingRevision);
        var reviewStore = new ProjectBoundReviewStore(currentProjectHead);
        MediaRuntime runtime = mock(MediaRuntime.class);
        var outputRef = new MediaArtifactVersionReference(ARTIFACT, VERSION);
        MediaArtifact output = new MediaArtifact(TENANT, OWNER, ARTIFACT, VERSION, "final.mp4", "video/mp4", 100,
                "a".repeat(64), "object-ref", "INTERNAL", CLOCK.instant().minusSeconds(1),
                CLOCK.instant().plusSeconds(3600), Map.of(
                        "renderSchema", "media.recorder.canonical-render-output.v1",
                        "jobId", JOB, "projectId", project.project().projectId(), "revisionId", producingRevision));
        when(runtime.artifact(TENANT, OWNER, ARTIFACT)).thenReturn(Optional.of(output));
        when(runtime.artifact(TENANT, OWNER, outputRef)).thenReturn(Optional.of(output));
        doReturn(Optional.of(new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(
                TENANT, project.project().projectId(), producingRevision)))
                .when(runtime).readRecorderOutputProducingRevision(eq(outputRef), any(AuthenticatedPrincipal.class));

        try (projects; var reviews = new MediaDevReviewRuntime(reviewStore, runtime, projects, CLOCK)) {
            var opened = reviews.open(TENANT, OWNER, SubjectKind.ARTIFACT_VERSION, ARTIFACT, VERSION);
            var reviewCase = opened.reviewCase();
            reviews.assign(TENANT, OWNER, reviewCase, 0, "assign-reviewer", REVIEWER,
                    Set.of(ReviewAssignmentStore.ReviewScope.APPROVAL), CLOCK.instant().plusSeconds(600));
            var decision = new DecisionRecord(Decision.ACCEPT, "Exact canonical output reviewed");
            var accepted = reviews.decide(TENANT, REVIEWER, reviewCase, 0, "decision-1", decision,
                    ReviewAssignmentStore.ReviewScope.APPROVAL, true);

            assertThat(accepted.receipt().currentness()).isEqualTo(Currentness.CURRENT);
            assertThat(accepted.receipt().establishesApproval()).isFalse();
            assertThat(reviewStore.projectBackedAppendCount).isEqualTo(1);
            assertThat(reviewStore.lastProducingRevision).isEqualTo(producingRevision);

            Revision edited = projects.editTimeline(TENANT, OWNER, project.project().projectId(), "timeline-main",
                    producingRevision, List.of(new AddScene(new Scene("new-scene", 0))), "edit-project-after-render");
            currentProjectHead.set(edited.revisionId());

            ReviewSnapshot snapshot = reviews.inspect(TENANT, REVIEWER, reviewCase);
            assertThat(snapshot.currentness()).isEqualTo(Currentness.STALE);
            assertThat(snapshot.records()).singleElement().satisfies(record ->
                    assertThat(record.currentness()).isEqualTo(Currentness.STALE));

            var replay = reviews.decide(TENANT, REVIEWER, reviewCase, 0, "decision-1", decision,
                    ReviewAssignmentStore.ReviewScope.APPROVAL, true);
            assertThat(replay.replayed()).isTrue();
            assertThat(replay.receipt().currentness()).isEqualTo(Currentness.STALE);
            assertThat(replay.receipt().appendRecordId()).isEqualTo(accepted.receipt().appendRecordId());

            assertThatThrownBy(() -> reviews.decide(TENANT, REVIEWER, reviewCase, 1, "decision-2",
                    new DecisionRecord(Decision.ACCEPT, "A fresh stale decision"),
                    ReviewAssignmentStore.ReviewScope.APPROVAL, true))
                    .isInstanceOf(ReviewContracts.StaleReviewException.class);
            assertThat(reviewStore.projectBackedAppendCount).isEqualTo(1);
        }
    }

    @Test
    void projectRenderDecisionUsesVerifiedReceiptAndFencesChangedHead() {
        var projectStore = new InMemoryManagedTimelineStore();
        var projects = new MediaDevProjectTimelineRuntime(projectStore);
        var project = projects.createProject(TENANT, OWNER, projects.workspaceId(TENANT, OWNER),
                "Review project", "create-review-project");
        Revision initial = projects.createTimeline(TENANT, OWNER, project.project().projectId(),
                project.initialRevision().revisionId(), "timeline-main");
        String producingRevision = initial.revisionId();

        var currentProjectHead = new AtomicReference<>(producingRevision);
        var reviewStore = new ProjectBoundReviewStore(currentProjectHead);
        MediaRuntime runtime = mock(MediaRuntime.class);
        var outputRef = new MediaArtifactVersionReference(ARTIFACT, VERSION);
        MediaArtifact output = new MediaArtifact(TENANT, OWNER, ARTIFACT, VERSION, "final.mp4", "video/mp4", 100,
                "a".repeat(64), "object-ref", "INTERNAL", CLOCK.instant().minusSeconds(1),
                CLOCK.instant().plusSeconds(3600), Map.of(
                        "renderSchema", MediaDevProjectRenderRuntime.RENDER_SCHEMA,
                        "requestId", "render-request", "projectId", project.project().projectId(), "revisionId", producingRevision));
        when(runtime.artifact(TENANT, OWNER, ARTIFACT)).thenReturn(Optional.of(output));
        when(runtime.artifact(TENANT, OWNER, outputRef)).thenReturn(Optional.of(output));
        var receipt = mock(com.ghatana.media.runtime.MediaRuntimeContracts.UploadReceipt.class);
        when(receipt.artifact()).thenReturn(Optional.of(output));
        when(runtime.creativeUploadReceipt(eq(TENANT), eq(OWNER), eq(projects.workspaceId(TENANT, OWNER)), any()))
                .thenReturn(Optional.empty(), Optional.of(receipt));

        try (projects; var reviews = new MediaDevReviewRuntime(reviewStore, runtime, projects, CLOCK)) {
            assertThatThrownBy(() -> reviews.open(TENANT, OWNER, SubjectKind.ARTIFACT_VERSION, ARTIFACT, VERSION))
                    .isInstanceOf(ReviewContracts.ReviewUnavailableException.class);
            var opened = reviews.open(TENANT, OWNER, SubjectKind.ARTIFACT_VERSION, ARTIFACT, VERSION);
            var reviewCase = opened.reviewCase();
            reviews.assign(TENANT, OWNER, reviewCase, 0, "assign-reviewer", REVIEWER,
                    Set.of(ReviewAssignmentStore.ReviewScope.APPROVAL), CLOCK.instant().plusSeconds(600));
            var decision = new DecisionRecord(Decision.ACCEPT, "Exact canonical output reviewed");
            var accepted = reviews.decide(TENANT, REVIEWER, reviewCase, 0, "decision-1", decision,
                    ReviewAssignmentStore.ReviewScope.APPROVAL, true);

            assertThat(accepted.receipt().currentness()).isEqualTo(Currentness.CURRENT);
            assertThat(accepted.receipt().establishesApproval()).isFalse();
            assertThat(reviewStore.projectBackedAppendCount).isEqualTo(1);
            assertThat(reviewStore.lastProducingRevision).isEqualTo(producingRevision);

            Revision edited = projects.editTimeline(TENANT, OWNER, project.project().projectId(), "timeline-main",
                    producingRevision, List.of(new AddScene(new Scene("new-scene", 0))), "edit-project-after-render");
            currentProjectHead.set(edited.revisionId());

            ReviewSnapshot snapshot = reviews.inspect(TENANT, REVIEWER, reviewCase);
            assertThat(snapshot.currentness()).isEqualTo(Currentness.STALE);
            assertThat(snapshot.records()).singleElement().satisfies(record ->
                    assertThat(record.currentness()).isEqualTo(Currentness.STALE));

            var replay = reviews.decide(TENANT, REVIEWER, reviewCase, 0, "decision-1", decision,
                    ReviewAssignmentStore.ReviewScope.APPROVAL, true);
            assertThat(replay.replayed()).isTrue();
            assertThat(replay.receipt().currentness()).isEqualTo(Currentness.STALE);
            assertThat(replay.receipt().appendRecordId()).isEqualTo(accepted.receipt().appendRecordId());

            assertThatThrownBy(() -> reviews.decide(TENANT, REVIEWER, reviewCase, 1, "decision-2",
                    new DecisionRecord(Decision.ACCEPT, "A fresh stale decision"),
                    ReviewAssignmentStore.ReviewScope.APPROVAL, true))
                    .isInstanceOf(ReviewContracts.StaleReviewException.class);
            assertThat(reviewStore.projectBackedAppendCount).isEqualTo(1);
        }
    }

    private static final class ProjectBoundReviewStore implements ManagedReviewStore, ReviewAssignmentStore {
        private final InMemoryReviewStore delegate = new InMemoryReviewStore(List.of());
        private final AtomicReference<String> projectHead;
        private int projectBackedAppendCount;
        private String lastProducingRevision;

        private ProjectBoundReviewStore(AtomicReference<String> projectHead) {
            this.projectHead = projectHead;
        }

        @Override public void registerCase(ReviewCaseRef reviewCase) { delegate.registerCase(reviewCase); }
        @Override public Optional<ReviewCaseRef> findCase(String tenantId, String reviewCaseId) {
            return delegate.findCase(tenantId, reviewCaseId);
        }
        @Override public ReviewRecord append(ReviewContracts.Actor actor, ReviewCaseRef reviewCase, long expectedCaseRevision,
                String requestId, String fingerprint, String appendRecordId, String authorityVersion,
                Payload payload, Instant createdAt) {
            return delegate.append(actor, reviewCase, expectedCaseRevision, requestId, fingerprint,
                    appendRecordId, authorityVersion, payload, createdAt);
        }
        @Override public StoreAppendResult appendWithReplayAndLazyId(ReviewContracts.Actor actor, ReviewCaseRef reviewCase,
                long expectedCaseRevision, String requestId, String fingerprint, java.util.function.Supplier<String> appendRecordId,
                String authorityVersion, Payload payload, Instant createdAt) {
            return delegate.appendWithReplayAndLazyId(actor, reviewCase, expectedCaseRevision, requestId,
                    fingerprint, appendRecordId, authorityVersion, payload, createdAt);
        }
        @Override public StoreAppendResult appendProjectBackedDecision(ReviewContracts.Actor actor, ReviewCaseRef reviewCase,
                long expectedRevision, String requestId, String fingerprint, java.util.function.Supplier<String> appendRecordId,
                String authorityVersion, DecisionRecord decision, Instant createdAt, ProducingProjectRevision producing) {
            if (!actor.tenantId().equals(producing.tenantId())
                    || !reviewCase.reviewSubjectRef().equals(producing.exactOutput())) {
                throw new ReviewContracts.ReviewCaseMismatchException();
            }
            if (!projectHead.get().equals(producing.revisionId())) throw new ReviewContracts.StaleReviewException();
            projectBackedAppendCount++;
            lastProducingRevision = producing.revisionId();
            return delegate.appendWithReplayAndLazyId(actor, reviewCase, expectedRevision, requestId, fingerprint,
                    appendRecordId, authorityVersion, decision, createdAt);
        }
        @Override public Currentness observeProjectBackedHead(ReviewContracts.Actor actor, ReviewCaseRef reviewCase,
                ProducingProjectRevision producing) {
            if (!actor.tenantId().equals(producing.tenantId())
                    || !reviewCase.reviewSubjectRef().equals(producing.exactOutput())) {
                throw new ReviewContracts.ReviewCaseMismatchException();
            }
            return projectHead.get().equals(producing.revisionId()) ? Currentness.CURRENT : Currentness.STALE;
        }
        @Override public List<ReviewRecord> read(ReviewContracts.Actor actor, ReviewCaseRef reviewCase) {
            return delegate.read(actor, reviewCase);
        }
        @Override public AssignmentChange assign(ReviewCaseRef reviewCase, String ownerPrincipalId,
                String reviewerPrincipalId, Set<ReviewScope> scopes, Instant expiresAt, long expectedCaseRevision,
                String requestId, String fingerprint, java.util.function.Supplier<String> assignmentId, Instant now) {
            return delegate.assign(reviewCase, ownerPrincipalId, reviewerPrincipalId, scopes, expiresAt,
                    expectedCaseRevision, requestId, fingerprint, assignmentId, now);
        }
        @Override public AssignmentChange revoke(ReviewCaseRef reviewCase, String ownerPrincipalId,
                String assignmentId, long expectedCaseRevision, String requestId, String fingerprint, Instant now) {
            return delegate.revoke(reviewCase, ownerPrincipalId, assignmentId, expectedCaseRevision,
                    requestId, fingerprint, now);
        }
        @Override public List<ReviewAssignment> assignments(ReviewCaseRef reviewCase) {
            return delegate.assignments(reviewCase);
        }
        @Override public List<String> casesAssignedTo(String tenantId, String reviewerPrincipalId) {
            return delegate.casesAssignedTo(tenantId, reviewerPrincipalId);
        }
        @Override public void close() { delegate.close(); }
    }

    private static final class InMemoryManagedTimelineStore implements ManagedProjectTimelineStore {
        private final InMemoryProjectTimelineStore delegate = new InMemoryProjectTimelineStore();
        @Override public Created create(com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor actor,
                String workspaceId, String title, String requestId,
                String projectId, String initialRevisionId) {
            return delegate.create(actor, workspaceId, title, requestId, projectId, initialRevisionId);
        }
        @Override public Project project(com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor actor, String projectId) {
            return delegate.project(actor, projectId);
        }
        @Override public Revision revision(com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor actor,
                String projectId, String revisionId) {
            return delegate.revision(actor, projectId, revisionId);
        }
        @Override public Revision commit(com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor actor,
                String projectId, String expectedHeadRevisionId,
                String newRevisionId, List<TimelineSnapshot> timelines) {
            return delegate.commit(actor, projectId, expectedHeadRevisionId, newRevisionId, timelines);
        }
        @Override public Revision replayCommand(com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor actor,
                String projectId, String operationRef,
                String requestId, String requestFingerprint) {
            return delegate.replayCommand(actor, projectId, operationRef, requestId, requestFingerprint);
        }
        @Override public Revision commitCommand(com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor actor,
                String projectId, String expectedHeadRevisionId,
                String operationRef, String requestId, String requestFingerprint, String newRevisionId,
                List<TimelineSnapshot> timelines) {
            return delegate.commitCommand(actor, projectId, expectedHeadRevisionId, operationRef, requestId,
                    requestFingerprint, newRevisionId, timelines);
        }
        @Override public void close() { }
    }
}
