package com.ghatana.media.provider.aws;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.ghatana.media.production.timeline.StoryboardSceneGraphResolver;
import com.ghatana.media.production.timeline.StoryboardPlanner;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectAccessDeniedException;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectNotFoundException;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TimelineSnapshot;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Append-only draft persistence for typed storyboard plans.
 *
 * <p>This adapter is wired only through the DEV_ONLY project timeline provider. It stores the immutable
 * planner projection without mutating a project timeline graph or
 * establishing reviewer, source-rights, or production authority.</p>
 */
final class PostgresqlStoryboardPlanAuthority implements StoryboardPlanner.ScenePlanAuthority,
        StoryboardPlanner.ScenePlanReplayReadAuthority, StoryboardSceneGraphResolver.CandidateAuthority, AutoCloseable {
    private final ProjectTimelinePersistenceState state;
    private final boolean ownsState;
    private final ObjectMapper mapper;
    private final AtomicBoolean closed = new AtomicBoolean();

    PostgresqlStoryboardPlanAuthority() {
        this(MediaAwsPostgresqlRuntimeState.acquire(), true);
    }

    PostgresqlStoryboardPlanAuthority(ProjectTimelinePersistenceState state) {
        this(state, false);
    }

    private PostgresqlStoryboardPlanAuthority(ProjectTimelinePersistenceState state, boolean ownsState) {
        this.state = Objects.requireNonNull(state, "state");
        this.ownsState = ownsState;
        this.mapper = storyboardMapper(state.mapper());
    }

    @Override
    public StoryboardPlanner.SavedPlan append(Actor actor, StoryboardPlanner.ScenePlan plan,
            String expectedProjectHeadRevisionId, String expectedParentSemanticVersion, String requestId) {
        ensureOpen();
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(plan, "plan");
        if (!actor.tenantId().equals(plan.tenantId())) throw new ProjectNotFoundException();
        if (!actor.principalId().equals(plan.ownerPrincipalId())) throw new ProjectAccessDeniedException();
        String expectedHead = requiredOpaqueId(expectedProjectHeadRevisionId, "expectedProjectHeadRevisionId");
        String parentVersion = expectedParentSemanticVersion == null
                ? null : requiredSemanticVersion(expectedParentSemanticVersion, "expectedParentSemanticVersion");
        if (!expectedHead.equals(plan.expectedProjectRevisionId())) {
            throw new StoryboardPlanner.ScenePlanAuthorityProtocolException(
                    "append expected project head differs from the prepared plan");
        }
        String request = requiredRequestId(requestId);
        String snapshot = serialize(plan);
        String fingerprint = fingerprint(actor, plan, expectedHead, parentVersion, snapshot);

        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                ProjectRow project = lockProject(connection, actor, plan.projectId());
                ReceiptRow prior = receipt(connection, actor, request);
                if (prior != null) {
                    if (!prior.fingerprint().equals(fingerprint)) {
                        throw new StoryboardPlanner.ScenePlanConflictException(
                                "storyboard save requestId was already used with a different payload");
                    }
                    StoryboardPlanner.SavedPlan replay = readSaved(connection, actor, plan.projectId(),
                            prior.scenePlanId(), prior.semanticVersion());
                    connection.commit();
                    return replay;
                }
                if (!project.headRevisionId().equals(expectedHead)) {
                    throw new StoryboardPlanner.ScenePlanConflictException(
                            "project head changed before the storyboard draft append");
                }

                String currentParent = currentPlanHead(connection, plan);
                if (!Objects.equals(currentParent, parentVersion)) {
                    throw new StoryboardPlanner.ScenePlanConflictException(
                            "expected storyboard parent semantic version is not current");
                }
                if (Objects.equals(currentParent, plan.semanticVersion())) {
                    throw new StoryboardPlanner.DuplicateScenePlanVersionException();
                }
                if (editionExists(connection, actor, plan)) {
                    throw new StoryboardPlanner.DuplicateScenePlanVersionException();
                }

                String ownerReceipt = "storyboard-plan-receipt:" + UUID.randomUUID();
                Instant acceptedAt = insertEdition(connection, actor, plan, parentVersion, fingerprint, snapshot, ownerReceipt);
                updatePlanHead(connection, plan, currentParent);
                insertReceipt(connection, actor, request, fingerprint, plan, ownerReceipt);
                connection.commit();
                return new StoryboardPlanner.SavedPlan(plan, ownerReceipt,
                        StoryboardPlanner.EditionState.PERSISTED_DRAFT, acceptedAt);
            } catch (SQLException | RuntimeException failure) {
                rollback(connection, failure);
                throw failure;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("storyboard draft append failed", failure);
        }
    }

    /** Read an immutable persisted draft by its exact identity; this is local store evidence only. */
    public StoryboardPlanner.SavedPlan read(Actor actor, String projectId, String scenePlanId,
            String semanticVersion) {
        ensureOpen();
        Objects.requireNonNull(actor, "actor");
        projectId = requiredOpaqueId(projectId, "projectId");
        scenePlanId = requiredOpaqueId(scenePlanId, "scenePlanId");
        semanticVersion = requiredSemanticVersion(semanticVersion, "semanticVersion");
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                lockProject(connection, actor, projectId);
                StoryboardPlanner.SavedPlan saved = readSaved(connection, actor, projectId, scenePlanId, semanticVersion);
                connection.commit();
                return saved;
            } catch (SQLException | RuntimeException failure) {
                rollback(connection, failure);
                throw failure;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("storyboard draft read failed", failure);
        }
    }

    /** Exact request reconciliation has no write or source-rights effect and is scoped to the authenticated owner. */
    @Override
    public StoryboardPlanner.SavedPlan findExactReplay(Actor actor, StoryboardPlanner.ScenePlan plan,
            String expectedProjectHeadRevisionId, String expectedParentSemanticVersion, String requestId) {
        ensureOpen();
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(plan, "plan");
        if (!actor.tenantId().equals(plan.tenantId())) throw new ProjectNotFoundException();
        if (!actor.principalId().equals(plan.ownerPrincipalId())) throw new ProjectAccessDeniedException();
        String expectedHead = requiredOpaqueId(expectedProjectHeadRevisionId, "expectedProjectHeadRevisionId");
        String parentVersion = expectedParentSemanticVersion == null ? null
                : requiredSemanticVersion(expectedParentSemanticVersion, "expectedParentSemanticVersion");
        String request = requiredRequestId(requestId);
        String snapshot = serialize(plan);
        String exactFingerprint = fingerprint(actor, plan, expectedHead, parentVersion, snapshot);
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                lockProject(connection, actor, plan.projectId());
                ReceiptRow prior = receipt(connection, actor, request);
                if (prior == null) {
                    connection.commit();
                    return null;
                }
                if (!prior.fingerprint().equals(exactFingerprint)
                        || !prior.scenePlanId().equals(plan.scenePlanId())
                        || !prior.semanticVersion().equals(plan.semanticVersion())) {
                    throw new StoryboardPlanner.ScenePlanConflictException(
                            "storyboard save requestId was already used with a different payload");
                }
                StoryboardPlanner.SavedPlan exact = readSaved(connection, actor, plan.projectId(),
                        prior.scenePlanId(), prior.semanticVersion());
                connection.commit();
                return exact;
            } catch (SQLException | RuntimeException failure) {
                rollback(connection, failure);
                throw failure;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("storyboard request receipt lookup failed", failure);
        }
    }

    /**
     * Reads only the exact ordered SceneGraph versions already bound to a saved plan.
     * Missing membership evidence and corrupt integrity evidence stay UNKNOWN; this
     * method returns no content bytes, rights, review, or render authority. It reads
     * the stored serialization only to verify its integrity digest.
     * The DEV_ONLY host must check current project-read and artifact-metadata-read
     * permissions before invoking this local persistence adapter.
     */
    public StoryboardSceneGraphResolver.Result resolveSceneGraphs(Actor actor,
            StoryboardSceneGraphResolver.Request request) {
        ensureOpen();
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(request, "request");
        Instant observedAt = Instant.now();
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                ProjectRow project;
                try {
                    project = lockProject(connection, actor, request.projectId());
                } catch (ProjectNotFoundException | ProjectAccessDeniedException absentOrNotVisibleProject) {
                    connection.rollback();
                    return StoryboardSceneGraphResolver.negative(
                            StoryboardSceneGraphResolver.Resolution.NOT_FOUND_IN_CALLER_SCOPE, observedAt);
                }
                if (!project.headRevisionId().equals(request.projectRevisionRef().revisionId())) {
                    connection.rollback();
                    return StoryboardSceneGraphResolver.negative(
                            StoryboardSceneGraphResolver.Resolution.STALE, observedAt);
                }

                StoryboardPlanner.SavedPlan saved;
                try {
                    StoryboardSceneGraphResolver.ScenePlanSelector selector = request.scenePlanRef();
                    saved = readSaved(connection, actor, request.projectId(), selector.scenePlanId(),
                            selector.semanticVersion());
                } catch (ProjectNotFoundException | ProjectAccessDeniedException absentOrNotVisible) {
                    connection.rollback();
                    return StoryboardSceneGraphResolver.negative(
                            StoryboardSceneGraphResolver.Resolution.NOT_FOUND_IN_CALLER_SCOPE, observedAt);
                } catch (IllegalStateException unestablishedPlanRecord) {
                    connection.rollback();
                    return StoryboardSceneGraphResolver.negative(
                            StoryboardSceneGraphResolver.Resolution.UNKNOWN, observedAt);
                }

                StoryboardPlanner.ScenePlan plan = saved.plan();
                StoryboardPlanner.StoryboardBinding binding = plan.binding();
                if (binding == null || !requestMatchesPlan(request, plan, binding)) {
                    connection.rollback();
                    return StoryboardSceneGraphResolver.negative(
                            StoryboardSceneGraphResolver.Resolution.STALE, observedAt);
                }

                List<TimelineSnapshot> revisionSnapshots = readRevisionSnapshots(connection, actor,
                        request.projectId(), request.projectRevisionRef().revisionId());
                if (revisionSnapshots == null) {
                    connection.rollback();
                    return StoryboardSceneGraphResolver.negative(
                            StoryboardSceneGraphResolver.Resolution.UNKNOWN, observedAt);
                }
                boolean exactTimelineMember = revisionSnapshots.stream().anyMatch(snapshot ->
                        snapshot.timelineId().equals(request.timelineRef().timelineId())
                                && snapshot.semanticVersionId().equals(request.timelineRef().semanticVersionId()));
                if (!exactTimelineMember) {
                    connection.rollback();
                    return StoryboardSceneGraphResolver.negative(
                            StoryboardSceneGraphResolver.Resolution.STALE, observedAt);
                }

                MembershipEvidence membership = readMembership(connection, actor,
                        request.projectId(), request.projectRevisionRef().revisionId());
                if (membership == null || !membership.exact()) {
                    connection.rollback();
                    return StoryboardSceneGraphResolver.negative(
                            StoryboardSceneGraphResolver.Resolution.UNKNOWN, observedAt);
                }

                List<StoryboardSceneGraphResolver.SceneGraphSnapshot> sceneGraphs = new ArrayList<>();
                for (StoryboardSceneGraphResolver.SceneGraphSelector selector : request.sceneRefs()) {
                    GraphEvidence graph = readGraph(connection, actor, selector);
                    if (graph == null) {
                        connection.rollback();
                        return StoryboardSceneGraphResolver.negative(
                                StoryboardSceneGraphResolver.Resolution.NOT_FOUND_IN_CALLER_SCOPE, observedAt);
                    }
                    String actualDigest = sha256(graph.contentBytes());
                    if (!actualDigest.equals(graph.contentSha256())) {
                        connection.rollback();
                        return StoryboardSceneGraphResolver.negative(
                                StoryboardSceneGraphResolver.Resolution.UNKNOWN, observedAt);
                    }
                    if (!graphAssetsBelongToRevision(connection, actor, selector,
                            request.projectRevisionRef().revisionId())) {
                        connection.rollback();
                        return StoryboardSceneGraphResolver.negative(
                                StoryboardSceneGraphResolver.Resolution.STALE, observedAt);
                    }
                    StoryboardSceneGraphResolver.SceneGraphRef exactRef = new StoryboardSceneGraphResolver.SceneGraphRef(
                            actor.tenantId(), selector.projectId(), selector.sceneGraphId(), selector.semanticVersion());
                    List<StoryboardSceneGraphResolver.AssetVersionRef> exactAssetRefs = graph.assetVersionRefs().stream()
                            .map(asset -> new StoryboardSceneGraphResolver.AssetVersionRef(
                                    new StoryboardSceneGraphResolver.MediaAssetRef(actor.tenantId(),
                                            selector.projectId(), asset.mediaAssetId()),
                                    new StoryboardSceneGraphResolver.ArtifactVersionRef(actor.tenantId(),
                                            asset.artifactId(), asset.artifactVersionId())))
                            .toList();
                    sceneGraphs.add(new StoryboardSceneGraphResolver.SceneGraphSnapshot(
                            exactRef, "sha256:" + actualDigest, exactAssetRefs));
                }

                connection.commit();
                return StoryboardSceneGraphResolver.resolved(observedAt,
                        new StoryboardSceneGraphResolver.ScenePlanRef(actor.tenantId(), plan.projectId(),
                                plan.scenePlanId(), plan.semanticVersion()),
                        new StoryboardSceneGraphResolver.ProjectRevisionRef(actor.tenantId(), plan.projectId(),
                                binding.expectedProjectRevisionId()),
                        new StoryboardSceneGraphResolver.TimelineRef(actor.tenantId(), plan.projectId(),
                                binding.timelineRef().timelineId(), binding.timelineSnapshotSemanticVersionId()),
                        sceneGraphs);
            } catch (SQLException | RuntimeException failure) {
                rollback(connection, failure);
                throw failure;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("storyboard SceneGraph metadata read failed", failure);
        }
    }

    /**
     * Resolves the exact ordered candidate graph versions against the current immutable project revision.
     * This is metadata-only: it returns integrity digests and exact artifact references, never graph bytes,
     * rights decisions, review decisions, or renderer admission.
     */
    @Override
    public StoryboardSceneGraphResolver.CandidateResult resolveCandidate(Actor actor,
            StoryboardSceneGraphResolver.CandidateRequest request) {
        ensureOpen();
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(request, "request");
        Instant observedAt = Instant.now();
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                ProjectRow project;
                try {
                    project = lockProject(connection, actor, request.projectId());
                } catch (ProjectNotFoundException | ProjectAccessDeniedException invisible) {
                    connection.rollback();
                    return StoryboardSceneGraphResolver.negativeCandidate(
                            StoryboardSceneGraphResolver.Resolution.NOT_FOUND_IN_CALLER_SCOPE, observedAt);
                }
                if (!project.headRevisionId().equals(request.projectRevisionId())) {
                    connection.rollback();
                    return StoryboardSceneGraphResolver.negativeCandidate(
                            StoryboardSceneGraphResolver.Resolution.STALE, observedAt);
                }
                List<TimelineSnapshot> revisionSnapshots = readRevisionSnapshots(connection, actor,
                        request.projectId(), request.projectRevisionId());
                MembershipEvidence membership = readMembership(connection, actor,
                        request.projectId(), request.projectRevisionId());
                if (revisionSnapshots == null || membership == null || !membership.exact()) {
                    connection.rollback();
                    return StoryboardSceneGraphResolver.negativeCandidate(
                            StoryboardSceneGraphResolver.Resolution.UNKNOWN, observedAt);
                }

                List<StoryboardSceneGraphResolver.SceneGraphSnapshot> sceneGraphs = new ArrayList<>();
                for (StoryboardSceneGraphResolver.SceneGraphSelector selector : request.sceneRefs()) {
                    GraphEvidence graph = readGraph(connection, actor, selector);
                    if (graph == null) {
                        connection.rollback();
                        return StoryboardSceneGraphResolver.negativeCandidate(
                                StoryboardSceneGraphResolver.Resolution.NOT_FOUND_IN_CALLER_SCOPE, observedAt);
                    }
                    String actualDigest = sha256(graph.contentBytes());
                    if (graph.contentBytes() == null || graph.contentSha256() == null
                            || !actualDigest.equals(graph.contentSha256())) {
                        connection.rollback();
                        return StoryboardSceneGraphResolver.negativeCandidate(
                                StoryboardSceneGraphResolver.Resolution.UNKNOWN, observedAt);
                    }
                    if (!graphAssetsBelongToRevision(connection, actor, selector,
                            request.projectRevisionId())) {
                        connection.rollback();
                        return StoryboardSceneGraphResolver.negativeCandidate(
                                StoryboardSceneGraphResolver.Resolution.STALE, observedAt);
                    }
                    StoryboardSceneGraphResolver.SceneGraphRef exactRef =
                            new StoryboardSceneGraphResolver.SceneGraphRef(actor.tenantId(), selector.projectId(),
                                    selector.sceneGraphId(), selector.semanticVersion());
                    List<StoryboardSceneGraphResolver.AssetVersionRef> assets = graph.assetVersionRefs().stream()
                            .map(asset -> new StoryboardSceneGraphResolver.AssetVersionRef(
                                    new StoryboardSceneGraphResolver.MediaAssetRef(actor.tenantId(),
                                            selector.projectId(), asset.mediaAssetId()),
                                    new StoryboardSceneGraphResolver.ArtifactVersionRef(actor.tenantId(),
                                            asset.artifactId(), asset.artifactVersionId())))
                            .toList();
                    sceneGraphs.add(new StoryboardSceneGraphResolver.SceneGraphSnapshot(
                            exactRef, "sha256:" + actualDigest, assets));
                }
                connection.commit();
                return StoryboardSceneGraphResolver.candidate(observedAt,
                        new StoryboardSceneGraphResolver.ProjectRevisionRef(actor.tenantId(), request.projectId(),
                                request.projectRevisionId()), sceneGraphs);
            } catch (SQLException | RuntimeException failure) {
                rollback(connection, failure);
                throw failure;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("storyboard candidate metadata read failed", failure);
        }
    }

    private boolean requestMatchesPlan(StoryboardSceneGraphResolver.Request request,
            StoryboardPlanner.ScenePlan plan, StoryboardPlanner.StoryboardBinding binding) {
        StoryboardSceneGraphResolver.ScenePlanSelector planSelector = request.scenePlanRef();
        StoryboardSceneGraphResolver.ProjectRevisionSelector revisionSelector = request.projectRevisionRef();
        StoryboardSceneGraphResolver.TimelineSelector timelineSelector = request.timelineRef();
        if (!plan.tenantId().equals(binding.scenePlanRef().tenantId())
                || !plan.projectId().equals(planSelector.projectId())
                || !plan.scenePlanId().equals(planSelector.scenePlanId())
                || !plan.semanticVersion().equals(planSelector.semanticVersion())
                || !plan.projectId().equals(revisionSelector.projectId())
                || !plan.expectedProjectRevisionId().equals(revisionSelector.revisionId())
                || !binding.expectedProjectRevisionId().equals(revisionSelector.revisionId())
                || !plan.projectId().equals(timelineSelector.projectId())
                || !binding.timelineRef().timelineId().equals(timelineSelector.timelineId())
                || !binding.timelineSnapshotSemanticVersionId().equals(timelineSelector.semanticVersionId())
                || binding.sceneRefs().size() != request.sceneRefs().size()) {
            return false;
        }
        for (int index = 0; index < request.sceneRefs().size(); index++) {
            StoryboardPlanner.SceneGraphRef expected = binding.sceneRefs().get(index);
            StoryboardSceneGraphResolver.SceneGraphSelector actual = request.sceneRefs().get(index);
            if (!expected.projectId().equals(actual.projectId())
                    || !expected.sceneGraphId().equals(actual.sceneGraphId())
                    || !expected.semanticVersion().equals(actual.semanticVersion())) {
                return false;
            }
        }
        return true;
    }

    private List<TimelineSnapshot> readRevisionSnapshots(Connection connection, Actor actor,
            String projectId, String revisionId) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                SELECT timeline_snapshots::text FROM media_timeline_revisions
                WHERE tenant_id=? AND project_id=? AND revision_id=?
                """)) {
            select.setString(1, actor.tenantId());
            select.setString(2, projectId);
            select.setString(3, revisionId);
            try (ResultSet row = select.executeQuery()) {
                if (!row.next()) return null;
                try {
                    return List.of(mapper.readValue(row.getString(1), TimelineSnapshot[].class));
                } catch (Exception corruptSnapshot) {
                    return null;
                }
            }
        }
    }

    private MembershipEvidence readMembership(Connection connection, Actor actor,
            String projectId, String revisionId) throws SQLException {
        String stateValue;
        try (PreparedStatement select = connection.prepareStatement("""
                SELECT evidence_state FROM media_project_revision_asset_memberships
                WHERE tenant_id=? AND project_id=? AND revision_id=?
                """)) {
            select.setString(1, actor.tenantId());
            select.setString(2, projectId);
            select.setString(3, revisionId);
            try (ResultSet row = select.executeQuery()) {
                if (!row.next()) return null;
                stateValue = row.getString(1);
            }
        }
        return new MembershipEvidence("EXACT".equals(stateValue));
    }

    private boolean graphAssetsBelongToRevision(Connection connection, Actor actor,
            StoryboardSceneGraphResolver.SceneGraphSelector selector, String revisionId) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                SELECT 1
                FROM media_scene_graph_asset_version_refs graph_ref
                LEFT JOIN media_project_revision_asset_version_refs revision_ref
                  ON revision_ref.tenant_id=graph_ref.tenant_id
                 AND revision_ref.project_id=graph_ref.project_id
                 AND revision_ref.revision_id=?
                 AND revision_ref.media_asset_id=graph_ref.media_asset_id
                 AND revision_ref.artifact_id=graph_ref.artifact_id
                 AND revision_ref.artifact_version_id=graph_ref.artifact_version_id
                WHERE graph_ref.tenant_id=? AND graph_ref.project_id=?
                  AND graph_ref.scene_graph_id=? AND graph_ref.semantic_version=?
                  AND revision_ref.ref_order IS NULL
                LIMIT 1
                """)) {
            select.setString(1, revisionId);
            select.setString(2, actor.tenantId());
            select.setString(3, selector.projectId());
            select.setString(4, selector.sceneGraphId());
            select.setString(5, selector.semanticVersion());
            try (ResultSet row = select.executeQuery()) {
                return !row.next();
            }
        }
    }

    private GraphEvidence readGraph(Connection connection, Actor actor,
            StoryboardSceneGraphResolver.SceneGraphSelector selector) throws SQLException {
        byte[] contentBytes;
        String contentSha256;
        try (PreparedStatement select = connection.prepareStatement("""
                SELECT content_bytes,content_sha256 FROM media_scene_graph_versions
                WHERE tenant_id=? AND project_id=? AND scene_graph_id=? AND semantic_version=?
                """)) {
            select.setString(1, actor.tenantId());
            select.setString(2, selector.projectId());
            select.setString(3, selector.sceneGraphId());
            select.setString(4, selector.semanticVersion());
            try (ResultSet row = select.executeQuery()) {
                if (!row.next()) return null;
                contentBytes = row.getBytes(1);
                String storedDigest = row.getString(2);
                contentSha256 = storedDigest == null ? null : storedDigest.trim();
            }
        }
        if (contentBytes == null || contentSha256 == null) return new GraphEvidence(null, null, List.of());
        List<AssetVersion> refs = new ArrayList<>();
        try (PreparedStatement select = connection.prepareStatement("""
                SELECT media_asset_id,artifact_id,artifact_version_id
                FROM media_scene_graph_asset_version_refs
                WHERE tenant_id=? AND project_id=? AND scene_graph_id=? AND semantic_version=?
                ORDER BY ref_order
                """)) {
            select.setString(1, actor.tenantId());
            select.setString(2, selector.projectId());
            select.setString(3, selector.sceneGraphId());
            select.setString(4, selector.semanticVersion());
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) refs.add(new AssetVersion(rows.getString(1), rows.getString(2), rows.getString(3)));
            }
        }
        return new GraphEvidence(contentBytes, contentSha256, List.copyOf(refs));
    }

    private static String sha256(byte[] bytes) {
        if (bytes == null) return "";
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private ProjectRow lockProject(Connection connection, Actor actor, String projectId) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                SELECT owner_principal_id,head_revision_id FROM media_timeline_projects
                WHERE tenant_id=? AND project_id=? FOR UPDATE
                """)) {
            select.setString(1, actor.tenantId());
            select.setString(2, projectId);
            try (ResultSet row = select.executeQuery()) {
                if (!row.next()) throw new ProjectNotFoundException();
                if (!actor.principalId().equals(row.getString(1))) throw new ProjectAccessDeniedException();
                return new ProjectRow(row.getString(2));
            }
        }
    }

    private ReceiptRow receipt(Connection connection, Actor actor, String requestId) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                SELECT request_fingerprint,scene_plan_id,semantic_version
                FROM media_storyboard_plan_save_receipts
                WHERE tenant_id=? AND principal_id=? AND request_id=?
                """)) {
            select.setString(1, actor.tenantId());
            select.setString(2, actor.principalId());
            select.setString(3, requestId);
            try (ResultSet row = select.executeQuery()) {
                return row.next() ? new ReceiptRow(row.getString(1).trim(), row.getString(2), row.getString(3)) : null;
            }
        }
    }

    private String currentPlanHead(Connection connection, StoryboardPlanner.ScenePlan plan) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                SELECT current_semantic_version FROM media_storyboard_plan_heads
                WHERE tenant_id=? AND project_id=? AND scene_plan_id=? FOR UPDATE
                """)) {
            select.setString(1, plan.tenantId());
            select.setString(2, plan.projectId());
            select.setString(3, plan.scenePlanId());
            try (ResultSet row = select.executeQuery()) {
                return row.next() ? row.getString(1) : null;
            }
        }
    }

    private boolean editionExists(Connection connection, Actor actor, StoryboardPlanner.ScenePlan plan)
            throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                SELECT 1 FROM media_storyboard_plan_editions
                WHERE tenant_id=? AND project_id=? AND scene_plan_id=? AND semantic_version=?
                """)) {
            select.setString(1, actor.tenantId());
            select.setString(2, plan.projectId());
            select.setString(3, plan.scenePlanId());
            select.setString(4, plan.semanticVersion());
            try (ResultSet row = select.executeQuery()) {
                return row.next();
            }
        }
    }

    private Instant insertEdition(Connection connection, Actor actor, StoryboardPlanner.ScenePlan plan,
            String parentVersion, String fingerprint, String snapshot, String ownerReceipt) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO media_storyboard_plan_editions
                  (tenant_id,project_id,scene_plan_id,semantic_version,owner_principal_id,
                   expected_project_revision_id,parent_semantic_version,plan_fingerprint,plan_snapshot,owner_receipt)
                VALUES (?,?,?,?,?,?,?,?,?::jsonb,?)
                RETURNING accepted_at
                """)) {
            insert.setString(1, actor.tenantId());
            insert.setString(2, plan.projectId());
            insert.setString(3, plan.scenePlanId());
            insert.setString(4, plan.semanticVersion());
            insert.setString(5, actor.principalId());
            insert.setString(6, plan.expectedProjectRevisionId());
            insert.setString(7, parentVersion);
            insert.setString(8, fingerprint);
            insert.setString(9, snapshot);
            insert.setString(10, ownerReceipt);
            try (ResultSet row = insert.executeQuery()) {
                if (!row.next()) throw new SQLException("storyboard append did not return its durable acceptance time");
                return row.getTimestamp(1).toInstant();
            }
        }
    }

    private void updatePlanHead(Connection connection, StoryboardPlanner.ScenePlan plan,
            String expectedParent) throws SQLException {
        if (expectedParent == null) {
            try (PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO media_storyboard_plan_heads
                      (tenant_id,project_id,scene_plan_id,current_semantic_version)
                    VALUES (?,?,?,?)
                    """)) {
                insert.setString(1, plan.tenantId());
                insert.setString(2, plan.projectId());
                insert.setString(3, plan.scenePlanId());
                insert.setString(4, plan.semanticVersion());
                insert.executeUpdate();
            }
        } else {
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE media_storyboard_plan_heads SET current_semantic_version=?
                    WHERE tenant_id=? AND project_id=? AND scene_plan_id=? AND current_semantic_version=?
                    """)) {
                update.setString(1, plan.semanticVersion());
                update.setString(2, plan.tenantId());
                update.setString(3, plan.projectId());
                update.setString(4, plan.scenePlanId());
                update.setString(5, expectedParent);
                if (update.executeUpdate() != 1) {
                    throw new StoryboardPlanner.ScenePlanConflictException(
                            "storyboard parent semantic version changed during append");
                }
            }
        }
    }

    private void insertReceipt(Connection connection, Actor actor, String requestId,
            String fingerprint, StoryboardPlanner.ScenePlan plan, String ownerReceipt) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO media_storyboard_plan_save_receipts
                  (tenant_id,principal_id,request_id,request_fingerprint,project_id,scene_plan_id,
                   semantic_version,owner_receipt)
                VALUES (?,?,?,?,?,?,?,?)
                """)) {
            insert.setString(1, actor.tenantId());
            insert.setString(2, actor.principalId());
            insert.setString(3, requestId);
            insert.setString(4, fingerprint);
            insert.setString(5, plan.projectId());
            insert.setString(6, plan.scenePlanId());
            insert.setString(7, plan.semanticVersion());
            insert.setString(8, ownerReceipt);
            insert.executeUpdate();
        }
    }

    private StoryboardPlanner.SavedPlan readSaved(Connection connection, Actor actor, String projectId,
            String scenePlanId, String semanticVersion) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                SELECT owner_principal_id,plan_snapshot::text,owner_receipt,accepted_at
                FROM media_storyboard_plan_editions
                WHERE tenant_id=? AND project_id=? AND scene_plan_id=? AND semantic_version=?
                """)) {
            select.setString(1, actor.tenantId());
            select.setString(2, projectId);
            select.setString(3, scenePlanId);
            select.setString(4, semanticVersion);
            try (ResultSet row = select.executeQuery()) {
                if (!row.next()) throw new ProjectNotFoundException();
                if (!actor.principalId().equals(row.getString(1))) throw new ProjectAccessDeniedException();
                StoryboardPlanner.ScenePlan plan = deserialize(row.getString(2));
                if (!plan.tenantId().equals(actor.tenantId()) || !plan.ownerPrincipalId().equals(actor.principalId())
                        || !plan.projectId().equals(projectId) || !plan.scenePlanId().equals(scenePlanId)
                        || !plan.semanticVersion().equals(semanticVersion)) {
                    throw new IllegalStateException("persisted storyboard plan identity does not match its key");
                }
                return new StoryboardPlanner.SavedPlan(plan, row.getString(3),
                        StoryboardPlanner.EditionState.PERSISTED_DRAFT, row.getTimestamp(4).toInstant());
            }
        }
    }

    private String serialize(StoryboardPlanner.ScenePlan plan) {
        try {
            return mapper.writeValueAsString(plan);
        } catch (Exception failure) {
            throw new IllegalArgumentException("storyboard plan cannot be serialized", failure);
        }
    }

    private StoryboardPlanner.ScenePlan deserialize(String json) {
        try {
            return mapper.readValue(json, StoryboardPlanner.ScenePlan.class);
        } catch (Exception failure) {
            throw new IllegalStateException("persisted storyboard plan cannot be read", failure);
        }
    }

    private static ObjectMapper storyboardMapper(ObjectMapper source) {
        return source.rebuild()
                .addMixIn(StoryboardPlanner.StoryboardBinding.class, StoryboardBindingMixin.class)
                .build();
    }

    /** Storage-specific Jackson mapping keeps serialization details out of the timeline contract. */
    private abstract static class StoryboardBindingMixin {
        @JsonCreator
        StoryboardBindingMixin(
                @JsonProperty("scenePlanRef") StoryboardPlanner.ScenePlanRef scenePlanRef,
                @JsonProperty("sceneRefs") List<StoryboardPlanner.SceneGraphRef> sceneRefs,
                @JsonProperty("timelineRef") StoryboardPlanner.TimelineRef timelineRef,
                @JsonProperty("expectedProjectRevisionId") String expectedProjectRevisionId,
                @JsonProperty("timelineSnapshotSemanticVersionId") String timelineSnapshotSemanticVersionId,
                @JsonProperty("planSnapshot") StoryboardPlanner.ScenePlan planSnapshot) {}

        @JsonProperty("scenePlanRef") private StoryboardPlanner.ScenePlanRef scenePlanRef;
        @JsonProperty("sceneRefs") private List<StoryboardPlanner.SceneGraphRef> sceneRefs;
        @JsonProperty("timelineRef") private StoryboardPlanner.TimelineRef timelineRef;
        @JsonProperty("expectedProjectRevisionId") private String expectedProjectRevisionId;
        @JsonProperty("timelineSnapshotSemanticVersionId") private String timelineSnapshotSemanticVersionId;
        @JsonProperty("planSnapshot") private StoryboardPlanner.ScenePlan planSnapshot;
    }

    private String fingerprint(Actor actor, StoryboardPlanner.ScenePlan plan, String expectedHead,
            String parentVersion, String snapshot) {
        try {
            byte[] payload = snapshot.getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream output = new DataOutputStream(bytes)) {
                write(output, actor.tenantId());
                write(output, actor.principalId());
                write(output, plan.projectId());
                write(output, plan.scenePlanId());
                write(output, plan.semanticVersion());
                write(output, expectedHead);
                write(output, parentVersion == null ? "" : parentVersion);
                output.writeInt(payload.length);
                output.write(payload);
            }
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        } catch (IOException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("storyboard plan fingerprint failed", failure);
        }
    }

    private static void write(DataOutputStream output, String value) throws IOException {
        byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
        output.writeInt(encoded.length);
        output.write(encoded);
    }

    private static String requiredOpaqueId(String value, String field) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new IllegalArgumentException(field + " is invalid");
        }
        return value;
    }

    private static String requiredSemanticVersion(String value, String field) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9.+:-]{0,127}")) {
            throw new IllegalArgumentException(field + " is invalid");
        }
        return value;
    }

    private static String requiredRequestId(String value) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new IllegalArgumentException("requestId is invalid");
        }
        return value;
    }

    private static void rollback(Connection connection, Throwable failure) {
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("PostgreSQL storyboard plan authority is closed");
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true) && ownsState) state.release();
    }

    private record ProjectRow(String headRevisionId) { }
    private record ReceiptRow(String fingerprint, String scenePlanId, String semanticVersion) { }
    private record AssetVersion(String mediaAssetId, String artifactId, String artifactVersionId) { }
    private record MembershipEvidence(boolean exact) { }
    private record GraphEvidence(byte[] contentBytes, String contentSha256, List<AssetVersion> assetVersionRefs) { }
}
