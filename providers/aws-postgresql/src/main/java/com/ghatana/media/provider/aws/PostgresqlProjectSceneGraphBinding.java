package com.ghatana.media.provider.aws;

import com.ghatana.media.production.timeline.ProjectSceneGraphBinding;
import com.ghatana.media.production.timeline.ProjectSceneGraphBinding.GraphDraft;
import com.ghatana.media.production.timeline.ProjectSceneGraphBinding.Request;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RevisionConflictException;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Atomic owner append. V007 graph and membership rows remain immutable after insertion. */
final class PostgresqlProjectSceneGraphBinding {
    static final String OPERATION = "media.operation.dev.project-scene-graph.bind";
    private final ProjectTimelinePersistenceState state;
    private final PostgresqlProjectTimelineStore projects;

    PostgresqlProjectSceneGraphBinding(ProjectTimelinePersistenceState state, PostgresqlProjectTimelineStore projects) {
        this.state = state;
        this.projects = projects;
    }

    Revision bind(Actor actor, Request request, ProjectSceneGraphBinding.CurrentSourceAuthority rights) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(rights, "rights");
        String fingerprint = fingerprint(request);
        try (Connection c = state.connection()) {
            c.setAutoCommit(false);
            try {
                // Serialize all graph writes with the canonical project head and replays.
                try (PreparedStatement lock = c.prepareStatement("""
                        SELECT project_id FROM media_timeline_projects
                        WHERE tenant_id=? AND project_id=? AND owner_principal_id=? FOR UPDATE
                        """)) {
                    lock.setString(1, actor.tenantId()); lock.setString(2, request.projectId());
                    lock.setString(3, actor.principalId());
                    try (ResultSet ignored = lock.executeQuery()) { ignored.next(); }
                }
                var project = projects.ownedProject(c, actor, request.projectId());
                Revision replay = projects.replayCommand(c, actor, request.projectId(), OPERATION,
                        request.requestId(), fingerprint);
                if (replay != null) {
                    c.rollback();
                    return replay;
                }
                if (!project.headRevisionId().equals(request.expectedHeadRevisionId())) {
                    throw new RevisionConflictException(request.expectedHeadRevisionId(), project.headRevisionId());
                }
                Revision base = projects.readRevision(c, actor.tenantId(), request.projectId(),
                        request.expectedHeadRevisionId());
                var timeline = base.timelines().stream().filter(t -> t.timelineId().equals(request.timelineId()))
                        .findFirst().orElseThrow(() -> new IllegalArgumentException("timeline is absent from the exact revision"));
                var timelineSources = new LinkedHashSet<SourceVersion>();
                timeline.graph().clips().forEach(clip -> timelineSources.add(clip.source()));
                for (GraphDraft graph : request.graphs()) {
                    if (!timelineSources.containsAll(graph.sources())) {
                        throw new IllegalArgumentException("graph source is absent from the selected timeline");
                    }
                }

                // Preserve proven previous membership. For a revision without membership, explicitly
                // establish its successor's asset set from the actual immutable timeline clips.
                Map<SourceVersion, String> members = readMembers(c, actor, request.projectId(), base.revisionId());
                var assetIds = new LinkedHashSet<>(members.values());
                var sources = new LinkedHashSet<SourceVersion>();
                base.timelines().forEach(t -> t.graph().clips().forEach(clip -> sources.add(clip.source())));
                for (SourceVersion source : sources) {
                    if (!members.containsKey(source)) {
                        String asset = assetId(actor.tenantId(), request.projectId(), source);
                        if (!assetIds.add(asset)) throw new IllegalStateException("project asset identity collision");
                        members.put(source, asset);
                    }
                }
                if (members.isEmpty()) throw new IllegalArgumentException("project has no exact asset sources");
                // Revalidate even retained members. A missing or unavailable authority fails closed.
                for (SourceVersion source : members.keySet()) {
                    if (!rights.allows(actor, request.projectId(), source)) {
                        throw new SecurityException("current exact project source rights are required");
                    }
                }
                String revisionId = "rev-" + java.util.UUID.randomUUID();
                Revision next = new Revision(actor.tenantId(), request.projectId(), revisionId,
                        base.revisionId(), base.timelines());
                projects.insertRevision(c, next);
                insertMembership(c, actor.tenantId(), request.projectId(), revisionId, members);
                for (GraphDraft graph : request.graphs()) {
                    insertGraph(c, actor.tenantId(), request.projectId(), graph, members);
                }
                try (PreparedStatement update = c.prepareStatement("""
                        UPDATE media_timeline_projects SET head_revision_id=?
                        WHERE tenant_id=? AND project_id=? AND owner_principal_id=? AND head_revision_id=?
                        """)) {
                    update.setString(1, revisionId); update.setString(2, actor.tenantId());
                    update.setString(3, request.projectId()); update.setString(4, actor.principalId());
                    update.setString(5, base.revisionId());
                    if (update.executeUpdate() != 1) throw new IllegalStateException("project head changed");
                }
                try (PreparedStatement receipt = c.prepareStatement("""
                        INSERT INTO media_timeline_command_receipts
                        (tenant_id,principal_id,canonical_operation_ref,request_id,request_fingerprint,project_id,revision_id)
                        VALUES (?,?,?,?,?,?,?)
                        """)) {
                    receipt.setString(1, actor.tenantId()); receipt.setString(2, actor.principalId());
                    receipt.setString(3, OPERATION); receipt.setString(4, request.requestId());
                    receipt.setString(5, fingerprint); receipt.setString(6, request.projectId());
                    receipt.setString(7, revisionId); receipt.executeUpdate();
                }
                c.commit();
                return next;
            } catch (SQLException | RuntimeException failure) {
                try { c.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                throw failure;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("project SceneGraph binding persistence failed", failure);
        }
    }

    private Map<SourceVersion, String> readMembers(Connection c, Actor actor, String project, String revision)
            throws SQLException {
        Map<SourceVersion, String> members = new LinkedHashMap<>();
        try (PreparedStatement query = c.prepareStatement("""
                SELECT evidence_state FROM media_project_revision_asset_memberships
                WHERE tenant_id=? AND project_id=? AND revision_id=?
                """)) {
            query.setString(1, actor.tenantId()); query.setString(2, project); query.setString(3, revision);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return members;
                if (!"EXACT".equals(row.getString(1))) throw new IllegalStateException("prior asset membership is unknown");
            }
        }
        try (PreparedStatement query = c.prepareStatement("""
                SELECT media_asset_id,artifact_id,artifact_version_id FROM media_project_revision_asset_version_refs
                WHERE tenant_id=? AND project_id=? AND revision_id=? ORDER BY ref_order
                """)) {
            query.setString(1, actor.tenantId()); query.setString(2, project); query.setString(3, revision);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    SourceVersion source = new SourceVersion(rows.getString(2), rows.getString(3));
                    if (members.putIfAbsent(source, rows.getString(1)) != null) {
                        throw new IllegalStateException("duplicate prior source membership");
                    }
                }
            }
        }
        return members;
    }

    private static void insertMembership(Connection c, String tenant, String project, String revision,
                                         Map<SourceVersion, String> members) throws SQLException {
        try (PreparedStatement marker = c.prepareStatement("""
                INSERT INTO media_project_revision_asset_memberships
                (tenant_id,project_id,revision_id,evidence_state) VALUES (?,?,?,'EXACT')
                """)) {
            marker.setString(1, tenant); marker.setString(2, project); marker.setString(3, revision);
            marker.executeUpdate();
        }
        try (PreparedStatement insert = c.prepareStatement("""
                INSERT INTO media_project_revision_asset_version_refs
                (tenant_id,project_id,revision_id,ref_order,media_asset_id,artifact_id,artifact_version_id)
                VALUES (?,?,?,?,?,?,?)
                """)) {
            int i = 0;
            for (var member : members.entrySet()) {
                insert.setString(1, tenant); insert.setString(2, project); insert.setString(3, revision);
                insert.setInt(4, i++); insert.setString(5, member.getValue());
                insert.setString(6, member.getKey().artifactId());
                insert.setString(7, member.getKey().artifactVersionId()); insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    private static void insertGraph(Connection c, String tenant, String project, GraphDraft graph,
                                    Map<SourceVersion, String> members) throws SQLException {
        byte[] content = graph.content();
        try (PreparedStatement insert = c.prepareStatement("""
                INSERT INTO media_scene_graph_versions
                (tenant_id,project_id,scene_graph_id,semantic_version,content_bytes,content_sha256)
                VALUES (?,?,?,?,?,?)
                """)) {
            insert.setString(1, tenant); insert.setString(2, project); insert.setString(3, graph.sceneGraphId());
            insert.setString(4, graph.semanticVersion()); insert.setBytes(5, content);
            insert.setString(6, digest(content)); insert.executeUpdate();
        }
        try (PreparedStatement insert = c.prepareStatement("""
                INSERT INTO media_scene_graph_asset_version_refs
                (tenant_id,project_id,scene_graph_id,semantic_version,ref_order,media_asset_id,artifact_id,artifact_version_id)
                VALUES (?,?,?,?,?,?,?,?)
                """)) {
            int i = 0;
            for (SourceVersion source : graph.sources()) {
                insert.setString(1, tenant); insert.setString(2, project); insert.setString(3, graph.sceneGraphId());
                insert.setString(4, graph.semanticVersion()); insert.setInt(5, i++);
                insert.setString(6, Objects.requireNonNull(members.get(source)));
                insert.setString(7, source.artifactId()); insert.setString(8, source.artifactVersionId());
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    private static String assetId(String tenant, String project, SourceVersion source) {
        // A project-local asset identity is allocated for this exact version on first attachment.
        return "asset-" + digest(fields(tenant, project, source.artifactId(), source.artifactVersionId())
                .getBytes(StandardCharsets.UTF_8));
    }

    private static String fingerprint(Request request) {
        StringBuilder canonical = new StringBuilder(fields(request.projectId(), request.expectedHeadRevisionId(),
                request.timelineId()));
        for (GraphDraft graph : request.graphs()) {
            canonical.append(fields(graph.sceneGraphId(), graph.semanticVersion(), digest(graph.content()),
                    Integer.toString(graph.sources().size())));
            for (SourceVersion source : graph.sources()) {
                canonical.append(fields(source.artifactId(), source.artifactVersionId()));
            }
        }
        return digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String fields(String... values) {
        StringBuilder out = new StringBuilder();
        for (String value : values) out.append(value.length()).append(':').append(value);
        return out.toString();
    }

    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
