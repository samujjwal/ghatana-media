package com.ghatana.media.provider.aws;

import com.ghatana.media.production.timeline.ProjectSceneGraphBinding;
import com.ghatana.media.production.timeline.ProjectTimelineEngine;
import com.ghatana.media.runtime.MediaProjectTimelineContracts;

import static com.ghatana.media.runtime.MediaProjectTimelineContracts.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.production.timeline.ProjectTimelineEngine;
import com.ghatana.media.production.timeline.StoryboardSceneGraphResolver;
import com.ghatana.media.production.timeline.StoryboardPlanner;
import com.ghatana.media.runtime.MediaArtifactVersionLedgerContracts.ExpectedHead;
import com.ghatana.media.runtime.MediaArtifactVersionLedgerContracts.Registration;
import com.ghatana.media.runtime.MediaArtifactVersionLedgerContracts.StaleHeadException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

@Testcontainers(disabledWithoutDocker = true)
@ResourceLock("MediaAwsPostgresqlRuntimeState")
class PostgresqlStoryboardPlanAuthorityTest {
    private static final Actor OWNER = new Actor("tenant-storyboard", "principal-storyboard");

    @Test
    void bindsOnlyCurrentOwnedTimelineSourcesAndPreservesThePriorRevision() throws Exception {
        try (Fixture fixture = openFixture()) {
            ProjectFixture created = fixture.createProject(OWNER, "graph-bind-project");
            String project = created.project().projectId();
            var source = new MediaProjectTimelineContracts.SourceVersion("artifact-1", "version-1");
            var storyZero = new MediaProjectTimelineContracts.RationalTime(0, 1000, 1,
                    MediaProjectTimelineContracts.Clock.STORY);
            var duration = new MediaProjectTimelineContracts.RationalTime(1000, 1000, 1,
                    MediaProjectTimelineContracts.Clock.STORY);
            var sourceZero = new MediaProjectTimelineContracts.RationalTime(0, 1000, 1,
                    MediaProjectTimelineContracts.Clock.SOURCE_PRESENTATION);
            var sourceEnd = new MediaProjectTimelineContracts.RationalTime(1000, 1000, 1,
                    MediaProjectTimelineContracts.Clock.SOURCE_PRESENTATION);
            var clip = new MediaProjectTimelineContracts.Clip("clip-1", "scene-1", "track-1", source,
                    sourceZero, sourceEnd, storyZero, duration);
            var base = fixture.timelineEngine.edit(OWNER, project, "timeline-storyboard", created.revision().revisionId(),
                    List.of(new ProjectTimelineEngine.AddScene(new MediaProjectTimelineContracts.Scene("scene-1", 0)),
                            new ProjectTimelineEngine.AddTrack(new MediaProjectTimelineContracts.Track("track-1", "scene-1",
                                    MediaProjectTimelineContracts.TrackKind.VIDEO, 0)), new ProjectTimelineEngine.PutClip(clip)),
                    "graph-bind-timeline");
            var graph = new ProjectSceneGraphBinding.GraphDraft("graph-1", "v1", new byte[] {1, 2, 3}, List.of(source));
            var request = new ProjectSceneGraphBinding.Request(project, base.revisionId(), "timeline-storyboard",
                    "graph-bind-request", List.of(graph));

            org.assertj.core.api.Assertions.assertThatThrownBy(() -> fixture.projects.bind(
                    new Actor("other-tenant", OWNER.principalId()), request, (a, p, s) -> true))
                    .isInstanceOf(MediaProjectTimelineContracts.ProjectNotFoundException.class);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> fixture.projects.bind(
                    new Actor(OWNER.tenantId(), "other-principal"), request, (a, p, s) -> true))
                    .isInstanceOf(MediaProjectTimelineContracts.ProjectAccessDeniedException.class);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> fixture.projects.bind(OWNER, request, (a, p, s) -> false))
                    .isInstanceOf(SecurityException.class);
            var missing = new ProjectSceneGraphBinding.Request(project, base.revisionId(), "timeline-storyboard",
                    "graph-bind-missing", List.of(new ProjectSceneGraphBinding.GraphDraft("graph-2", "v1", new byte[] {4},
                    List.of(new MediaProjectTimelineContracts.SourceVersion("artifact-2", "version-2")))));
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> fixture.projects.bind(OWNER, missing, (a, p, s) -> true))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(fixture.sqlLong("SELECT count(*) FROM media_scene_graph_versions")).isZero();
            assertThat(fixture.sqlLong("SELECT count(*) FROM media_project_revision_asset_memberships")).isZero();

            var next = fixture.projects.bind(OWNER, request, (a, p, s) -> a.equals(OWNER) && p.equals(project) && s.equals(source));
            assertThat(next.parentRevisionId()).isEqualTo(base.revisionId());
            assertThat(next.timelines()).isEqualTo(base.timelines());
            assertThat(fixture.projects.bind(OWNER, request, (a, p, s) -> false)).isEqualTo(next);
            assertThat(fixture.sqlLong("SELECT count(*) FROM media_project_revision_asset_memberships WHERE revision_id='"
                    + base.revisionId() + "'")).isZero();
            assertThat(fixture.sqlLong("SELECT count(*) FROM media_project_revision_asset_version_refs WHERE revision_id='"
                    + next.revisionId() + "'")).isEqualTo(1);
            var resolution = fixture.projects.resolveCandidate(OWNER, new StoryboardSceneGraphResolver.CandidateRequest(
                    project, next.revisionId(), List.of(new StoryboardSceneGraphResolver.SceneGraphSelector(project, "graph-1", "v1"))));
            assertThat(resolution.resolution()).isEqualTo(StoryboardSceneGraphResolver.Resolution.RESOLVED_EXACT);
            var stale = new ProjectSceneGraphBinding.Request(project, base.revisionId(), "timeline-storyboard",
                    "graph-bind-stale", List.of(graph));
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> fixture.projects.bind(OWNER, stale, (a, p, s) -> true))
                    .isInstanceOf(MediaProjectTimelineContracts.RevisionConflictException.class);
        }
    }

    @Test
    void resolvesOnlyTheExactOrderedSceneGraphsAndKeepsRightsReviewAndRenderUnadmitted() throws Exception {
        try (Fixture fixture = openFixture()) {
            ProjectFixture created = fixture.createProject(OWNER, "scenegraph-create-exact");
            StoryboardPlanner.ScenePlan plan = planWithSceneCount(fixture, created, "scenegraph-plan", "v1", 2);
            fixture.authority.append(OWNER, plan, plan.expectedProjectRevisionId(), null, "scenegraph-save-exact");
            StoryboardSceneGraphResolver.Request request = inspectionRequest(plan);
            List<StoryboardPlanner.SceneGraphRef> refs = plan.binding().sceneRefs();
            byte[] firstBytes = "opaque-engine-payload-1".getBytes(StandardCharsets.UTF_8);
            byte[] secondBytes = "opaque-engine-payload-2".getBytes(StandardCharsets.UTF_8);

            seedExactMembership(fixture, created, List.of(new AssetVersionFixture(
                    "asset-1", "artifact-1", "artifact-version-1")));
            seedSceneGraph(fixture, refs.get(0), firstBytes, List.of(new AssetVersionFixture(
                    "asset-1", "artifact-1", "artifact-version-1")));
            seedSceneGraph(fixture, refs.get(1), secondBytes, List.of());

            StoryboardSceneGraphResolver.Result result = fixture.authority.resolveSceneGraphs(OWNER, request);

            assertThat(result.resolution()).isEqualTo(StoryboardSceneGraphResolver.Resolution.RESOLVED_EXACT);
            assertThat(result.sceneGraphs()).extracting(snapshot -> snapshot.sceneGraphRef().sceneGraphId())
                    .containsExactly(refs.get(0).sceneGraphId(), refs.get(1).sceneGraphId());
            assertThat(result.sceneGraphs().get(0).contentDigest()).isEqualTo("sha256:" + sha256(firstBytes));
            assertThat(result.sceneGraphs().get(0).assetVersionRefs()).containsExactly(
                    new StoryboardSceneGraphResolver.AssetVersionRef(
                            new StoryboardSceneGraphResolver.MediaAssetRef(OWNER.tenantId(),
                                    created.project().projectId(), "asset-1"),
                            new StoryboardSceneGraphResolver.ArtifactVersionRef(OWNER.tenantId(),
                                    "artifact-1", "artifact-version-1")));
            assertThat(result.sourceRightsDisposition())
                    .isEqualTo(StoryboardSceneGraphResolver.EvidenceDisposition.UNKNOWN);
            assertThat(result.reviewDisposition())
                    .isEqualTo(StoryboardSceneGraphResolver.EvidenceDisposition.UNKNOWN);
            assertThat(result.contentBytesReturned()).isFalse();
            assertThat(result.renderAdmission()).isEqualTo(StoryboardSceneGraphResolver.RenderAdmission.NOT_ADMITTED);

            StoryboardSceneGraphResolver.Result outsideCallerScope = fixture.authority.resolveSceneGraphs(
                    new Actor("other-tenant", "other-principal"), request);
            assertThat(outsideCallerScope.resolution())
                    .isEqualTo(StoryboardSceneGraphResolver.Resolution.NOT_FOUND_IN_CALLER_SCOPE);
            assertThat(outsideCallerScope.sceneGraphs()).isEmpty();

            StoryboardSceneGraphResolver.Result sameTenantOutsideOwnerScope = fixture.authority.resolveSceneGraphs(
                    new Actor(OWNER.tenantId(), "other-principal"), request);
            assertThat(sameTenantOutsideOwnerScope.resolution())
                    .isEqualTo(StoryboardSceneGraphResolver.Resolution.NOT_FOUND_IN_CALLER_SCOPE);
            assertThat(sameTenantOutsideOwnerScope.sceneGraphs()).isEmpty();
        }
    }

    @Test
    void absentMembershipOrCorruptIntegrityReturnsUnknownWithoutPartialGraphs() throws Exception {
        try (Fixture fixture = openFixture()) {
            ProjectFixture created = fixture.createProject(OWNER, "scenegraph-create-unknown");
            StoryboardPlanner.ScenePlan plan = planWithSceneCount(fixture, created, "scenegraph-plan", "v1", 2);
            fixture.authority.append(OWNER, plan, plan.expectedProjectRevisionId(), null, "scenegraph-save-unknown");
            List<StoryboardPlanner.SceneGraphRef> refs = plan.binding().sceneRefs();
            byte[] firstBytes = "opaque-engine-payload-1".getBytes(StandardCharsets.UTF_8);
            byte[] corruptBytes = "opaque-engine-payload-2".getBytes(StandardCharsets.UTF_8);
            seedSceneGraph(fixture, refs.get(0), firstBytes, List.of());
            seedSceneGraph(fixture, refs.get(1), corruptBytes, List.of());

            StoryboardSceneGraphResolver.Result unknownMembership = fixture.authority.resolveSceneGraphs(
                    OWNER, inspectionRequest(plan));
            assertThat(unknownMembership.resolution()).isEqualTo(StoryboardSceneGraphResolver.Resolution.UNKNOWN);
            assertThat(unknownMembership.sceneGraphs()).isEmpty();
        }
        try (Fixture fixture = openFixture()) {
            ProjectFixture created = fixture.createProject(OWNER, "scenegraph-create-corrupt");
            StoryboardPlanner.ScenePlan plan = planWithSceneCount(fixture, created, "scenegraph-plan", "v1", 2);
            fixture.authority.append(OWNER, plan, plan.expectedProjectRevisionId(), null, "scenegraph-save-corrupt");
            List<StoryboardPlanner.SceneGraphRef> refs = plan.binding().sceneRefs();
            byte[] firstBytes = "opaque-engine-payload-1".getBytes(StandardCharsets.UTF_8);
            byte[] corruptBytes = "opaque-engine-payload-2".getBytes(StandardCharsets.UTF_8);
            seedExactMembership(fixture, created, List.of());
            seedSceneGraph(fixture, refs.get(0), firstBytes, List.of());
            seedSceneGraph(fixture, refs.get(1), corruptBytes, List.of(), "0".repeat(64));

            StoryboardSceneGraphResolver.Result corruptIntegrity = fixture.authority.resolveSceneGraphs(
                    OWNER, inspectionRequest(plan));
            assertThat(corruptIntegrity.resolution()).isEqualTo(StoryboardSceneGraphResolver.Resolution.UNKNOWN);
            assertThat(corruptIntegrity.sceneGraphs()).isEmpty();
        }
    }

    @Test
    void missingExactSceneGraphReturnsNotFoundAndStaleProjectHeadReturnsStale() throws Exception {
        try (Fixture fixture = openFixture()) {
            ProjectFixture created = fixture.createProject(OWNER, "scenegraph-create-negative");
            StoryboardPlanner.ScenePlan plan = planWithSceneCount(fixture, created, "scenegraph-plan", "v1", 2);
            fixture.authority.append(OWNER, plan, plan.expectedProjectRevisionId(), null, "scenegraph-save-negative");
            seedExactMembership(fixture, created, List.of());
            byte[] bytes = "opaque-engine-payload".getBytes(StandardCharsets.UTF_8);
            seedSceneGraph(fixture, plan.binding().sceneRefs().get(0), bytes, List.of());

            StoryboardSceneGraphResolver.Result missing = fixture.authority.resolveSceneGraphs(
                    OWNER, inspectionRequest(plan));
            assertThat(missing.resolution())
                    .isEqualTo(StoryboardSceneGraphResolver.Resolution.NOT_FOUND_IN_CALLER_SCOPE);
            assertThat(missing.sceneGraphs()).isEmpty();

            fixture.timelineEngine.createTimeline(OWNER, created.project().projectId(),
                    created.project().headRevisionId(), "scenegraph-move-head", "scenegraph-move-head-request");
            StoryboardSceneGraphResolver.Result stale = fixture.authority.resolveSceneGraphs(
                    OWNER, inspectionRequest(plan));
            assertThat(stale.resolution()).isEqualTo(StoryboardSceneGraphResolver.Resolution.STALE);
            assertThat(stale.sceneGraphs()).isEmpty();
        }
    }

    @Test
    void graphAssetVersionOutsideTheExactProjectRevisionReturnsStaleWithoutPartialGraphs() throws Exception {
        try (Fixture fixture = openFixture()) {
            ProjectFixture created = fixture.createProject(OWNER, "scenegraph-create-membership-stale");
            StoryboardPlanner.ScenePlan plan = planWithSceneCount(fixture, created,
                    "scenegraph-plan-membership", "v1", 2);
            fixture.authority.append(OWNER, plan, plan.expectedProjectRevisionId(), null,
                    "scenegraph-save-membership-stale");
            seedExactMembership(fixture, created, List.of(new AssetVersionFixture(
                    "asset-1", "artifact-1", "artifact-version-1")));
            List<StoryboardPlanner.SceneGraphRef> refs = plan.binding().sceneRefs();
            seedSceneGraph(fixture, refs.get(0), "graph-one".getBytes(StandardCharsets.UTF_8),
                    List.of(new AssetVersionFixture("asset-1", "artifact-1", "artifact-version-2")));
            seedSceneGraph(fixture, refs.get(1), "graph-two".getBytes(StandardCharsets.UTF_8), List.of());

            StoryboardSceneGraphResolver.Result result = fixture.authority.resolveSceneGraphs(
                    OWNER, inspectionRequest(plan));

            assertThat(result.resolution()).isEqualTo(StoryboardSceneGraphResolver.Resolution.STALE);
            assertThat(result.sceneGraphs()).isEmpty();
        }
    }

    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices("s3");

    @Test
    void exactReplaySurvivesProjectHeadMovementAndAuthorityRestart() throws Exception {
        try (Fixture fixture = openFixture()) {
            ProjectFixture created = fixture.createProject(OWNER, "project-create-1");
            StoryboardPlanner planner = planner();
            StoryboardPlanner.ScenePlan plan = plan(fixture, created, "plan-a", "v1", "An authored story");
            StoryboardPlanner.SavedPlan saved = planner.save(OWNER, plan, null, "save-story-1", fixture.authority);
            assertThat(saved.acceptedAt()).isNotNull();

            fixture.projects.commit(OWNER, created.project().projectId(), created.project().headRevisionId(),
                    "revision-moved", created.revision().timelines());
            fixture.authority.close();
            fixture.reopenAuthority();

            StoryboardPlanner.SavedPlan replay = planner.save(
                    OWNER, plan, null, "save-story-1", fixture.authority);
            assertThat(replay).isEqualTo(saved);
            assertThat(fixture.authority.read(OWNER, created.project().projectId(), "plan-a", "v1"))
                    .isEqualTo(saved);
            assertThat(fixture.projects.project(OWNER, created.project().projectId()).headRevisionId())
                    .isEqualTo("revision-moved");
            assertThat(fixture.authority.findExactReplay(OWNER, plan, plan.expectedProjectRevisionId(), null,
                    "save-story-1")).isEqualTo(saved);
        }
    }

    @Test
    void resolvesUnpersistedCandidateGraphsOnlyWhenExactCurrentRevisionMembershipIsKnown() throws Exception {
        try (Fixture fixture = openFixture()) {
            ProjectFixture created = fixture.createProject(OWNER, "scenegraph-candidate-create");
            StoryboardPlanner.ScenePlan plan = planWithSceneCount(fixture, created,
                    "scenegraph-candidate-plan", "v1", 2);
            List<StoryboardPlanner.SceneGraphRef> refs = plan.binding().sceneRefs();
            seedExactMembership(fixture, created, List.of(new AssetVersionFixture(
                    "asset-1", "artifact-1", "artifact-version-1")));
            byte[] first = "candidate-graph-one".getBytes(StandardCharsets.UTF_8);
            byte[] second = "candidate-graph-two".getBytes(StandardCharsets.UTF_8);
            seedSceneGraph(fixture, refs.get(0), first, List.of(new AssetVersionFixture(
                    "asset-1", "artifact-1", "artifact-version-1")));
            seedSceneGraph(fixture, refs.get(1), second, List.of());
            var request = new StoryboardSceneGraphResolver.CandidateRequest(created.project().projectId(),
                    created.project().headRevisionId(), refs.stream().map(ref ->
                            new StoryboardSceneGraphResolver.SceneGraphSelector(ref.projectId(), ref.sceneGraphId(),
                                    ref.semanticVersion())).toList());

            var result = fixture.authority.resolveCandidate(OWNER, request);
            assertThat(result.resolution()).isEqualTo(StoryboardSceneGraphResolver.Resolution.RESOLVED_EXACT);
            assertThat(result.sceneGraphs()).extracting(graph -> graph.sceneGraphRef().sceneGraphId())
                    .containsExactly(refs.getFirst().sceneGraphId(), refs.getLast().sceneGraphId());
            assertThat(result.sceneGraphs().getFirst().contentDigest()).isEqualTo("sha256:" + sha256(first));
            assertThat(result.sceneGraphs().getFirst().assetVersionRefs()).hasSize(1);

            fixture.timelineEngine.createTimeline(OWNER, created.project().projectId(),
                    created.project().headRevisionId(), "scenegraph-candidate-moved", "scenegraph-candidate-move-request");
            var stale = fixture.authority.resolveCandidate(OWNER, request);
            assertThat(stale.resolution()).isEqualTo(StoryboardSceneGraphResolver.Resolution.STALE);
            assertThat(stale.sceneGraphs()).isEmpty();
        }
    }

    @Test
    void changedPayloadUnderSameRequestIdConflictsWithoutChangingPersistedDraft() throws Exception {
        try (Fixture fixture = openFixture()) {
            ProjectFixture created = fixture.createProject(OWNER, "project-create-2");
            StoryboardPlanner planner = planner();
            StoryboardPlanner.ScenePlan original = plan(fixture, created, "plan-a", "v1", "Original brief");
            StoryboardPlanner.SavedPlan saved = planner.save(OWNER, original, null, "save-story-2", fixture.authority);
            StoryboardPlanner.ScenePlan changed = plan(fixture, created, "plan-a", "v1", "Changed brief");

            assertThatThrownBy(() -> planner.save(OWNER, changed, null, "save-story-2", fixture.authority))
                    .isInstanceOf(StoryboardPlanner.ScenePlanConflictException.class)
                    .hasMessageContaining("different payload");
            assertThat(fixture.authority.read(OWNER, created.project().projectId(), "plan-a", "v1"))
                    .isEqualTo(saved);
        }
    }

    @Test
    void staleProjectHeadHasNoPartialEdition() throws Exception {
        try (Fixture fixture = openFixture()) {
            ProjectFixture created = fixture.createProject(OWNER, "project-create-3");
            StoryboardPlanner planner = planner();
            StoryboardPlanner.ScenePlan staleHead = plan(fixture, created, "plan-stale", "v1", "A story");
            fixture.timelineEngine.createTimeline(OWNER, created.project().projectId(),
                    created.project().headRevisionId(), "timeline-moved", "move-project-head");

            assertThatThrownBy(() -> planner.save(OWNER, staleHead, null, "save-stale-head", fixture.authority))
                    .isInstanceOf(StoryboardPlanner.ScenePlanConflictException.class)
                    .hasMessageContaining("project head changed");
            assertThat(fixture.sqlLong("SELECT count(*) FROM media_storyboard_plan_editions")).isZero();
            assertThat(fixture.sqlLong("SELECT count(*) FROM media_storyboard_plan_save_receipts")).isZero();
        }
    }

    @Test
    void parentVersionCasFailureHasNoPartialEdition() throws Exception {
        try (Fixture fixture = openFixture()) {
            ProjectFixture created = fixture.createProject(OWNER, "project-create-parent-cas");
            StoryboardPlanner planner = planner();
            StoryboardPlanner.ScenePlan initial = plan(fixture, created, "plan-a", "v1", "A story");
            planner.save(OWNER, initial, null, "save-story-3a", fixture.authority);
            StoryboardPlanner.ScenePlan next = plan(fixture, created, "plan-a", "v2", "A revised story");
            assertThatThrownBy(() -> planner.save(OWNER, next, "wrong-parent", "save-story-3b", fixture.authority))
                    .isInstanceOf(StoryboardPlanner.ScenePlanConflictException.class)
                    .hasMessageContaining("parent semantic version");
            assertThatThrownBy(() -> fixture.authority.read(OWNER, created.project().projectId(), "plan-a", "v2"))
                    .isInstanceOf(ProjectNotFoundException.class);
            assertThat(fixture.authority.read(OWNER, created.project().projectId(), "plan-a", "v1").plan())
                    .isEqualTo(initial);
            assertThat(fixture.sqlLong("SELECT count(*) FROM media_storyboard_plan_editions")).isEqualTo(1);
            assertThat(fixture.sqlLong("SELECT count(*) FROM media_storyboard_plan_save_receipts")).isEqualTo(1);
        }
    }

    @Test
    void historicalSemanticVersionCannotBeRecreatedWithAnotherRequest() throws Exception {
        try (Fixture fixture = openFixture()) {
            ProjectFixture created = fixture.createProject(OWNER, "project-create-duplicate-version");
            StoryboardPlanner planner = planner();
            StoryboardPlanner.ScenePlan first = plan(fixture, created, "plan-a", "v1", "Original v1");
            StoryboardPlanner.SavedPlan savedFirst = planner.save(
                    OWNER, first, null, "save-version-v1", fixture.authority);
            StoryboardPlanner.ScenePlan second = plan(fixture, created, "plan-a", "v2", "New v2");
            StoryboardPlanner.SavedPlan savedSecond = planner.save(
                    OWNER, second, "v1", "save-version-v2", fixture.authority);

            assertThatThrownBy(() -> planner.save(
                    OWNER, first, "v2", "save-version-v1-again", fixture.authority))
                    .isInstanceOf(StoryboardPlanner.DuplicateScenePlanVersionException.class);

            assertThat(fixture.authority.read(OWNER, created.project().projectId(), "plan-a", "v1"))
                    .isEqualTo(savedFirst);
            assertThat(fixture.authority.read(OWNER, created.project().projectId(), "plan-a", "v2"))
                    .isEqualTo(savedSecond);
            assertThat(fixture.sqlLong("SELECT count(*) FROM media_storyboard_plan_editions")).isEqualTo(2);
            assertThat(fixture.sqlLong("SELECT count(*) FROM media_storyboard_plan_save_receipts")).isEqualTo(2);
            assertThat(fixture.sqlText("""
                    SELECT current_semantic_version FROM media_storyboard_plan_heads
                    WHERE tenant_id='tenant-storyboard' AND project_id='%s' AND scene_plan_id='plan-a'
                    """.formatted(created.project().projectId()))).isEqualTo("v2");
        }
    }

    @Test
    void databaseRejectsDirectMutationOfEditionsAndSaveReceipts() throws Exception {
        try (Fixture fixture = openFixture()) {
            ProjectFixture created = fixture.createProject(OWNER, "project-create-immutable-trigger");
            StoryboardPlanner planner = planner();
            StoryboardPlanner.ScenePlan plan = plan(fixture, created, "plan-a", "v1", "Immutable authored plan");
            StoryboardPlanner.SavedPlan saved = planner.save(
                    OWNER, plan, null, "save-immutable-trigger", fixture.authority);

            assertThatThrownBy(() -> fixture.sqlUpdate("""
                    INSERT INTO media_storyboard_plan_save_receipts
                      (tenant_id,principal_id,request_id,request_fingerprint,project_id,scene_plan_id,
                       semantic_version,owner_receipt)
                    SELECT tenant_id,principal_id,'duplicate-owner-receipt',request_fingerprint,project_id,
                           scene_plan_id,semantic_version,owner_receipt
                    FROM media_storyboard_plan_save_receipts
                    WHERE tenant_id='tenant-storyboard' AND principal_id='principal-storyboard'
                      AND request_id='save-immutable-trigger'
                    """))
                    .isInstanceOf(java.sql.SQLException.class)
                    .hasMessageContaining("duplicate key");

            assertThatThrownBy(() -> fixture.sqlUpdate("""
                    UPDATE media_storyboard_plan_editions SET plan_snapshot='{}'::jsonb
                    WHERE tenant_id='tenant-storyboard' AND project_id='%s'
                      AND scene_plan_id='plan-a' AND semantic_version='v1'
                    """.formatted(created.project().projectId())))
                    .isInstanceOf(java.sql.SQLException.class)
                    .hasMessageContaining("immutable");
            assertThatThrownBy(() -> fixture.sqlUpdate("""
                    DELETE FROM media_storyboard_plan_editions
                    WHERE tenant_id='tenant-storyboard' AND project_id='%s'
                      AND scene_plan_id='plan-a' AND semantic_version='v1'
                    """.formatted(created.project().projectId())))
                    .isInstanceOf(java.sql.SQLException.class)
                    .hasMessageContaining("immutable");
            assertThatThrownBy(() -> fixture.sqlUpdate("""
                    UPDATE media_storyboard_plan_save_receipts SET owner_receipt='changed'
                    WHERE tenant_id='tenant-storyboard' AND principal_id='principal-storyboard'
                      AND request_id='save-immutable-trigger'
                    """))
                    .isInstanceOf(java.sql.SQLException.class)
                    .hasMessageContaining("immutable");
            assertThatThrownBy(() -> fixture.sqlUpdate("""
                    DELETE FROM media_storyboard_plan_save_receipts
                    WHERE tenant_id='tenant-storyboard' AND principal_id='principal-storyboard'
                      AND request_id='save-immutable-trigger'
                    """))
                    .isInstanceOf(java.sql.SQLException.class)
                    .hasMessageContaining("immutable");

            assertThat(fixture.authority.read(OWNER, created.project().projectId(), "plan-a", "v1"))
                    .isEqualTo(saved);
            assertThat(planner.save(OWNER, plan, null, "save-immutable-trigger", fixture.authority))
                    .isEqualTo(saved);
            assertThat(fixture.sqlLong("SELECT count(*) FROM media_storyboard_plan_editions")).isEqualTo(1);
            assertThat(fixture.sqlLong("SELECT count(*) FROM media_storyboard_plan_save_receipts")).isEqualTo(1);
        }
    }

    @Test
    void tenantAndPrincipalScopeAreCheckedOnPersistedReadback() throws Exception {
        try (Fixture fixture = openFixture()) {
            ProjectFixture created = fixture.createProject(OWNER, "project-create-4");
            StoryboardPlanner.ScenePlan plan = plan(fixture, created, "plan-a", "v1", "A story");
            fixture.authority.append(OWNER, plan, created.project().headRevisionId(), null, "save-story-4");

            assertThatThrownBy(() -> fixture.authority.read(
                    new Actor("other-tenant", OWNER.principalId()), created.project().projectId(), "plan-a", "v1"))
                    .isInstanceOf(ProjectNotFoundException.class);
            assertThatThrownBy(() -> fixture.authority.read(
                    new Actor(OWNER.tenantId(), "other-principal"), created.project().projectId(), "plan-a", "v1"))
                    .isInstanceOf(ProjectAccessDeniedException.class);
        }
    }

    @Test
    void concurrentInitialAppendsHaveOneParentCasWinnerAndNoLosingEdition() throws Exception {
        try (Fixture fixture = openFixture(); var executor = Executors.newFixedThreadPool(2)) {
            ProjectFixture created = fixture.createProject(OWNER, "project-create-5");
            StoryboardPlanner planner = planner();
            StoryboardPlanner.ScenePlan first = plan(fixture, created, "plan-a", "v1", "First authored story");
            StoryboardPlanner.ScenePlan second = plan(fixture, created, "plan-a", "v2", "Second authored story");
            CountDownLatch start = new CountDownLatch(1);
            var firstResult = executor.submit(() -> appendAfter(start, planner, first, "save-race-1", fixture.authority));
            var secondResult = executor.submit(() -> appendAfter(start, planner, second, "save-race-2", fixture.authority));
            start.countDown();
            RaceResult one = firstResult.get(30, TimeUnit.SECONDS);
            RaceResult two = secondResult.get(30, TimeUnit.SECONDS);

            assertThat(List.of(one, two).stream().filter(result -> result.failure() == null)).hasSize(1);
            assertThat(List.of(one, two).stream().filter(result -> result.failure() instanceof StoryboardPlanner.ScenePlanConflictException))
                    .hasSize(1);
            String winnerVersion = one.saved() == null ? two.saved().plan().semanticVersion() : one.saved().plan().semanticVersion();
            assertThat(fixture.authority.read(OWNER, created.project().projectId(), "plan-a", winnerVersion).plan())
                    .isIn(first, second);
            String loserVersion = winnerVersion.equals("v1") ? "v2" : "v1";
            assertThatThrownBy(() -> fixture.authority.read(OWNER, created.project().projectId(), "plan-a", loserVersion))
                    .isInstanceOf(ProjectNotFoundException.class);
        }
    }

    @Test
    void competingStoryboardEditsCannotAppendAgainstTheSameImmutableHead() throws Exception {
        try (var fixture = openFixture();
             var left = new PostgresqlMediaArtifactVersionLedger();
             var right = new PostgresqlMediaArtifactVersionLedger();
             var executor = Executors.newFixedThreadPool(2)) {
            String tenant = OWNER.tenantId();
            String principal = OWNER.principalId();
            String lineage = "immutable-storyboard-edit";
            String digest = "a".repeat(64);
            left.registerAtHead(tenant, principal, lineage, "draft", "version-draft", digest, 1, "{}",
                    new ExpectedHead(0, null));
            ExpectedHead draft = new ExpectedHead(1, "version-draft");
            CountDownLatch start = new CountDownLatch(1);
            var first = executor.submit(competingStoryboardEdit(start, left, tenant, principal, lineage, "one", digest, draft));
            var second = executor.submit(competingStoryboardEdit(start, right, tenant, principal, lineage, "two", digest, draft));
            start.countDown();
            var outcomes = List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
            assertThat(outcomes.stream().filter(Optional::isEmpty)).hasSize(1);

            var winner = outcomes.stream().flatMap(Optional::stream).findFirst().orElseThrow().version();
            assertThat(winner.versionNumber()).isEqualTo(2);
            assertThat(winner.parentArtifactVersionId()).isEqualTo(draft.artifactVersionId());
            var committed = right.versions(tenant, principal, lineage);
            assertThat(committed).hasSize(2);
            assertThat(committed.getLast().artifactVersionId()).isEqualTo(winner.artifactVersionId());
            var replay = right.registerAtHead(tenant, principal, lineage, winner.artifactId(),
                    winner.artifactVersionId(), digest, 1, "{}", draft);
            assertThat(replay.deduplicated()).isTrue();
            assertThat(replay.version()).isEqualTo(committed.getLast());
            assertThatThrownBy(() -> left.registerAtHead(tenant, principal, lineage, "wrong-parent",
                    "version-wrong-parent", digest, 1, "{}", new ExpectedHead(2, "version-different")))
                    .isInstanceOf(StaleHeadException.class);
            assertThat(left.versions(tenant, principal, lineage)).hasSize(2);
        }
    }

    private static Callable<Optional<Registration>> competingStoryboardEdit(CountDownLatch start,
            PostgresqlMediaArtifactVersionLedger ledger, String tenant, String principal, String lineage,
            String candidate, String digest, ExpectedHead draft) {
        return () -> {
            if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("race start timed out");
            try {
                return Optional.of(ledger.registerAtHead(tenant, principal, lineage, candidate,
                        "version-" + candidate, digest, 1, "{}", draft));
            } catch (StaleHeadException stale) {
                assertThat(stale.currentVersionNumber()).isEqualTo(2);
                return Optional.empty();
            }
        };
    }

    private static RaceResult appendAfter(CountDownLatch start, StoryboardPlanner planner,
            StoryboardPlanner.ScenePlan plan, String requestId, PostgresqlStoryboardPlanAuthority authority) {
        try {
            if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("race start timed out");
            return new RaceResult(planner.save(OWNER, plan, null, requestId, authority), null);
        } catch (RuntimeException | InterruptedException failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return new RaceResult(null, failure);
        }
    }

    private static StoryboardPlanner planner() {
        return new StoryboardPlanner((actor, source, purpose) -> StoryboardPlanner.SourceDecision.ELIGIBLE);
    }

    private static StoryboardPlanner.ScenePlan plan(Fixture fixture, ProjectFixture created, String planId,
            String version, String narrative) {
        return planWithSceneCount(fixture, created, planId, version, narrative, 1);
    }

    private static StoryboardPlanner.ScenePlan planWithSceneCount(Fixture fixture, ProjectFixture created,
            String planId, String version, int sceneCount) {
        return planWithSceneCount(fixture, created, planId, version, "A storyboard test brief", sceneCount);
    }

    private static StoryboardPlanner.ScenePlan planWithSceneCount(Fixture fixture, ProjectFixture created,
            String planId, String version, String narrative, int sceneCount) {
        StoryboardPlanner planner = new StoryboardPlanner(
                (actor, source, purpose) -> StoryboardPlanner.SourceDecision.ELIGIBLE, fixture.timelineEngine);
        StoryboardPlanner.ScenePlan draft = planner.prepare(OWNER, created.project().projectId(),
                created.project().headRevisionId(), planId, version,
                new StoryboardPlanner.AuthoredBrief("brief-" + version, "b1", "personal-project",
                        narrative, List.of()),
                java.util.stream.IntStream.range(0, sceneCount).mapToObj(index ->
                        new StoryboardPlanner.AuthoredScene("scene-" + version + "-" + index, index,
                                "scene intent " + index, story(index * 30L), story(index * 30L + 20),
                                List.of(new StoryboardPlanner.ShotInput("shot-" + version + "-" + index,
                                        0, "shot intent " + index, story(index * 30L),
                                        story(index * 30L + 1), List.of())))).toList());
        StoryboardPlanner.ScenePlanRef scenePlanRef = new StoryboardPlanner.ScenePlanRef(
                OWNER.tenantId(), created.project().projectId(), planId, version);
        List<StoryboardPlanner.SceneGraphRef> sceneRefs = java.util.stream.IntStream.range(0, draft.scenes().size())
                .mapToObj(index -> new StoryboardPlanner.SceneGraphRef(OWNER.tenantId(), created.project().projectId(),
                        "test-graph-" + planId + "-" + index, "test-graph-version-" + version + "-" + index))
                .toList();
        StoryboardPlanner.TimelineRef timelineRef = new StoryboardPlanner.TimelineRef(OWNER.tenantId(),
                created.project().projectId(), created.timeline().timelineId(), created.timeline().semanticVersionId());
        return planner.bind(OWNER, draft, created.revision().revisionId(), scenePlanRef, sceneRefs, timelineRef);
    }

    private static StoryboardSceneGraphResolver.Request inspectionRequest(StoryboardPlanner.ScenePlan plan) {
        StoryboardPlanner.StoryboardBinding binding = plan.binding();
        return new StoryboardSceneGraphResolver.Request(plan.projectId(),
                new StoryboardSceneGraphResolver.ScenePlanSelector(plan.projectId(), plan.scenePlanId(),
                        plan.semanticVersion()),
                new StoryboardSceneGraphResolver.ProjectRevisionSelector(plan.projectId(),
                        binding.expectedProjectRevisionId()),
                new StoryboardSceneGraphResolver.TimelineSelector(plan.projectId(),
                        binding.timelineRef().timelineId(), binding.timelineSnapshotSemanticVersionId()),
                binding.sceneRefs().stream().map(ref -> new StoryboardSceneGraphResolver.SceneGraphSelector(
                        ref.projectId(), ref.sceneGraphId(), ref.semanticVersion())).toList());
    }

    private static void seedExactMembership(Fixture fixture, ProjectFixture created,
            List<AssetVersionFixture> refs) throws Exception {
        fixture.sqlUpdate("""
                INSERT INTO media_project_revision_asset_memberships
                  (tenant_id,project_id,revision_id,evidence_state) VALUES (?,?,?,'EXACT')
                """, OWNER.tenantId(), created.project().projectId(), created.revision().revisionId());
        for (int index = 0; index < refs.size(); index++) {
            AssetVersionFixture ref = refs.get(index);
            fixture.sqlUpdate("""
                    INSERT INTO media_project_revision_asset_version_refs
                      (tenant_id,project_id,revision_id,ref_order,media_asset_id,artifact_id,artifact_version_id)
                    VALUES (?,?,?,?,?,?,?)
                    """, OWNER.tenantId(), created.project().projectId(), created.revision().revisionId(), index,
                    ref.mediaAssetId(), ref.artifactId(), ref.artifactVersionId());
        }
    }

    private static void seedSceneGraph(Fixture fixture, StoryboardPlanner.SceneGraphRef ref,
            byte[] contentBytes, List<AssetVersionFixture> assetRefs) throws Exception {
        seedSceneGraph(fixture, ref, contentBytes, assetRefs, sha256(contentBytes));
    }

    private static void seedSceneGraph(Fixture fixture, StoryboardPlanner.SceneGraphRef ref,
            byte[] contentBytes, List<AssetVersionFixture> assetRefs, String storedDigest) throws Exception {
        fixture.sqlUpdate("""
                INSERT INTO media_scene_graph_versions
                  (tenant_id,project_id,scene_graph_id,semantic_version,content_bytes,content_sha256)
                VALUES (?,?,?,?,?,?)
                """, ref.tenantId(), ref.projectId(), ref.sceneGraphId(), ref.semanticVersion(),
                contentBytes, storedDigest);
        for (int index = 0; index < assetRefs.size(); index++) {
            AssetVersionFixture asset = assetRefs.get(index);
            fixture.sqlUpdate("""
                    INSERT INTO media_scene_graph_asset_version_refs
                      (tenant_id,project_id,scene_graph_id,semantic_version,ref_order,
                       media_asset_id,artifact_id,artifact_version_id)
                    VALUES (?,?,?,?,?,?,?,?)
                    """, ref.tenantId(), ref.projectId(), ref.sceneGraphId(), ref.semanticVersion(), index,
                    asset.mediaAssetId(), asset.artifactId(), asset.artifactVersionId());
        }
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static RationalTime story(long seconds) {
        return new RationalTime(seconds * 24, 24, 1, Clock.STORY);
    }

    private static Fixture openFixture() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-storyboard-" + suffix;
        String schema = "media_storyboard_" + suffix;
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var create = connection.createStatement()) {
            create.execute("CREATE SCHEMA " + schema);
        }
        try (S3Client client = S3Client.builder().endpointOverride(LOCALSTACK.getEndpoint())
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
        AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket, schema));
        try {
            Flyway.configure().dataSource(scopedJdbcUrl(schema), POSTGRES.getUsername(), POSTGRES.getPassword())
                    .schemas(schema).defaultSchema(schema).createSchemas(false)
                    .table("media_project_timeline_test_flyway_history")
                    .baselineOnMigrate(true).baselineVersion("29")
                    .locations("classpath:db/media-project-timeline")
                    .load().migrate();
            // Runtime V033 owns shared review tables; V030 supplies only the isolated project graph fixture.
            // Baseline the DEV timeline history at V004 so this test applies the real V005 storyboard schema
            // without replaying the isolated review tables from V002 into the already-migrated runtime schema.
            Flyway.configure().dataSource(scopedJdbcUrl(schema), POSTGRES.getUsername(), POSTGRES.getPassword())
                    .schemas(schema).defaultSchema(schema).createSchemas(false)
                    .table("media_project_timeline_dev_flyway_history")
                    .baselineOnMigrate(true).baselineVersion("4")
                    .locations("classpath:db/media-project-timeline-dev")
                    .load().migrate();
            return new Fixture(installed, schema);
        } catch (RuntimeException failure) {
            installed.close();
            dropSchema(schema);
            throw failure;
        }
    }

    private static Map<String, String> environment(String bucket, String schema) {
        Map<String, String> env = new HashMap<>();
        env.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        env.put("MEDIA_POSTGRES_JDBC_URL", scopedJdbcUrl(schema));
        env.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        env.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_TIMELINE_DB_PASSWORD");
        env.put("MEDIA_TIMELINE_DB_PASSWORD", POSTGRES.getPassword());
        env.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        env.put("MEDIA_S3_BUCKET", bucket);
        env.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        env.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpoint().toString());
        env.put("MEDIA_S3_PATH_STYLE", "true");
        env.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_TIMELINE_ACCESS");
        env.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_TIMELINE_SECRET");
        env.put("MEDIA_TIMELINE_ACCESS", LOCALSTACK.getAccessKey());
        env.put("MEDIA_TIMELINE_SECRET", LOCALSTACK.getSecretKey());
        return env;
    }

    private static String scopedJdbcUrl(String schema) {
        String base = POSTGRES.getJdbcUrl();
        return base + (base.contains("?") ? "&" : "?") + "currentSchema=" + schema;
    }

    private static void dropSchema(String schema) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var drop = connection.createStatement()) {
            drop.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final AutoCloseable installed;
        private final String schema;
        private final PostgresqlProjectTimelineStore projects;
        private final ProjectTimelineEngine timelineEngine;
        private PostgresqlStoryboardPlanAuthority authority;

        Fixture(AutoCloseable installed, String schema) {
            this.installed = installed;
            this.schema = schema;
            this.projects = new PostgresqlProjectTimelineStore();
            this.timelineEngine = new ProjectTimelineEngine(projects);
            this.authority = new PostgresqlStoryboardPlanAuthority();
        }

        ProjectFixture createProject(Actor actor, String requestId) {
            Created created = timelineEngine
                    .createProject(actor, "workspace-storyboard", "Storyboard project", requestId);
            assertThat(created.initialRevision().timelines()).isEmpty();
            Revision revision = timelineEngine.createTimeline(actor, created.project().projectId(),
                    created.initialRevision().revisionId(), "timeline-storyboard", requestId + "-timeline");
            Project project = timelineEngine.project(actor, created.project().projectId());
            return new ProjectFixture(project, revision, revision.timelines().getFirst());
        }

        long sqlLong(String sql) throws Exception {
            try (var connection = DriverManager.getConnection(
                    scopedJdbcUrl(schema), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var statement = connection.createStatement();
                 var result = statement.executeQuery(sql)) {
                if (!result.next()) throw new AssertionError("query returned no rows");
                return result.getLong(1);
            }
        }

        String sqlText(String sql) throws Exception {
            try (var connection = DriverManager.getConnection(
                    scopedJdbcUrl(schema), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var statement = connection.createStatement();
                 var result = statement.executeQuery(sql)) {
                if (!result.next()) throw new AssertionError("query returned no rows");
                return result.getString(1);
            }
        }

        void sqlUpdate(String sql) throws Exception {
            try (var connection = DriverManager.getConnection(
                    scopedJdbcUrl(schema), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var statement = connection.createStatement()) {
                statement.executeUpdate(sql);
            }
        }

        void sqlUpdate(String sql, Object... values) throws Exception {
            try (var connection = DriverManager.getConnection(
                    scopedJdbcUrl(schema), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var statement = connection.prepareStatement(sql)) {
                for (int index = 0; index < values.length; index++) statement.setObject(index + 1, values[index]);
                statement.executeUpdate();
            }
        }

        void reopenAuthority() {
            authority.close();
            authority = new PostgresqlStoryboardPlanAuthority();
        }

        @Override public void close() throws Exception {
            try { authority.close(); } finally {
                try { projects.close(); } finally {
                    try { installed.close(); } finally { dropSchema(schema); }
                }
            }
        }
    }

    private record ProjectFixture(Project project, Revision revision, TimelineSnapshot timeline) { }
    private record RaceResult(StoryboardPlanner.SavedPlan saved, Throwable failure) { }
    private record AssetVersionFixture(String mediaAssetId, String artifactId, String artifactVersionId) { }
}
