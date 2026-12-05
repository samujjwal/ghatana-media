package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.Approval;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.Record;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.Revocation;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.Store;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalReader;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalReader.DispatchBinding;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalReader.CurrentDispatchCheck;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalReader.ProcessStarter;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.List;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicBoolean;

/** PostgreSQL implementation of the durable FILE narration approval owner. */
public final class PostgresqlMediaRecorderFileNarrationApprovalStore
        implements Store, MediaRecorderFileNarrationApprovalReader {
    private static final String COLUMNS = """
            tenant_id,performance_approval_ref,workspace_id,project_id,revision_id,timeline_version,clip_id,narration_id,
            script_artifact_id,script_version_id,script_sha256,audio_artifact_id,audio_version_id,audio_sha256,
            locale,purpose_ref,voice_rights_ref,time_map_ref,approved_by_principal_id,approved_at,expires_at
            """;

    private final MediaAwsPostgresqlRuntimeState state;
    private final AtomicBoolean closed = new AtomicBoolean();

    public PostgresqlMediaRecorderFileNarrationApprovalStore() {
        this(MediaAwsPostgresqlRuntimeState.acquire());
    }

    PostgresqlMediaRecorderFileNarrationApprovalStore(MediaAwsPostgresqlRuntimeState state) {
        this.state = Objects.requireNonNull(state, "state");
    }

    @Override public boolean ready() { return !closed.get() && state.postgresqlConfigured() && state.ready(); }

    @Override public void append(Approval approval) {
        ensureOpen();
        Objects.requireNonNull(approval, "approval");
        String sql = "INSERT INTO media_recorder_file_narration_approvals (" + COLUMNS + ") VALUES ("
                + "?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
        try (Connection connection = state.connection(); PreparedStatement insert = connection.prepareStatement(sql)) {
            bind(insert, approval);
            insert.executeUpdate();
        } catch (SQLException failure) {
            if ("23505".equals(failure.getSQLState())) {
                throw new IllegalStateException("FILE narration performance approval reference already exists", failure);
            }
            throw persistence("approval append", failure);
        }
    }

    @Override public Optional<Record> find(String tenantId, String performanceApprovalRef) {
        ensureOpen();
        try (Connection connection = state.connection()) {
            return find(connection, tenantId, performanceApprovalRef);
        } catch (SQLException failure) {
            throw persistence("approval read", failure);
        }
    }

    private static Optional<Record> find(Connection connection, String tenantId, String reference) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("SELECT " + COLUMNS
                + " FROM media_recorder_file_narration_approvals WHERE tenant_id=? AND performance_approval_ref=?")) {
            select.setString(1, tenantId);
            select.setString(2, reference);
            try (ResultSet row = select.executeQuery()) {
                if (!row.next()) return Optional.empty();
                Approval approval = approval(row);
                Revocation revocation = revocation(connection, tenantId, reference);
                return Optional.of(new Record(approval, revocation));
            }
        }
    }

    @Override public Revocation revoke(String tenantId, String reference, String principalId,
            Instant revokedAt, String reason) {
        ensureOpen();
        Revocation revocation = new Revocation(principalId, revokedAt, reason);
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                String issuer;
                try (PreparedStatement select = connection.prepareStatement("""
                        SELECT approved_by_principal_id FROM media_recorder_file_narration_approvals
                         WHERE tenant_id=? AND performance_approval_ref=? FOR UPDATE
                        """)) {
                    select.setString(1, tenantId);
                    select.setString(2, reference);
                    try (ResultSet row = select.executeQuery()) {
                        if (!row.next()) throw new IllegalArgumentException("FILE narration approval not found");
                        issuer = row.getString(1);
                    }
                }
                if (!issuer.equals(principalId)) {
                    throw new SecurityException("only the authenticated FILE narration approval issuer may revoke it");
                }
                if (revocation(connection, tenantId, reference) != null) {
                    throw new IllegalStateException("FILE narration approval is already revoked");
                }
                try (PreparedStatement insert = connection.prepareStatement("""
                        INSERT INTO media_recorder_file_narration_approval_events
                            (tenant_id,performance_approval_ref,event_kind,principal_id,occurred_at,detail)
                        VALUES (?,?,'REVOKED',?,?,?)
                        """)) {
                    insert.setString(1, tenantId);
                    insert.setString(2, reference);
                    insert.setString(3, principalId);
                    insert.setTimestamp(4, Timestamp.from(revokedAt));
                    insert.setString(5, reason);
                    insert.executeUpdate();
                }
                connection.commit();
                return revocation;
            } catch (SQLException | RuntimeException failure) {
                rollbackQuietly(connection);
                throw failure;
            }
        } catch (SQLException failure) {
            throw persistence("approval revoke", failure);
        }
    }

    @Override public boolean permits(AuthenticatedPrincipal actor, String workspaceId, String projectId, String revisionId,
            String timelineVersion, String purpose, Clip clip, MediaArtifact script, MediaArtifact audio,
            Instant observedAt) {
        if (!ready() || actor == null || clip == null || clip.fileNarrationSource() == null || observedAt == null) {
            return false;
        }
        try {
            String reference = clip.fileNarrationSource().performanceApprovalRef();
            return find(actor.tenantId(), reference)
                    .filter(record -> record.activeAt(observedAt))
                    .map(record -> record.approval().matches(actor, workspaceId, projectId, revisionId, timelineVersion,
                            purpose, clip, script, audio, observedAt))
                    .orElse(false);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    @Override public Process startWithPermit(List<DispatchBinding> bindings, CurrentDispatchCheck currentCheck,
            ProcessStarter starter) throws java.io.IOException {
        if (!ready() || bindings == null || bindings.isEmpty() || currentCheck == null || starter == null) {
            throw new SecurityException("FILE narration dispatch permit is unavailable");
        }
        List<DispatchBinding> ordered = bindings.stream()
                .sorted(Comparator.comparing(binding -> binding.clip().fileNarrationSource().performanceApprovalRef()))
                .toList();
        List<Record> lockedApprovals = new java.util.ArrayList<>(ordered.size());
        Process process = null;
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                for (DispatchBinding binding : ordered) {
                    String reference = binding.clip().fileNarrationSource().performanceApprovalRef();
                    Optional<Record> locked = findForUpdate(connection, binding.actor().tenantId(), reference);
                    boolean allowed = locked.filter(record -> record.activeAt(binding.observedAt()))
                            .map(record -> record.approval().matches(binding.actor(), binding.workspaceId(),
                                    binding.projectId(), binding.revisionId(), binding.timelineVersion(),
                                    binding.purpose(), binding.clip(), binding.script(), binding.audio(),
                                    binding.observedAt()))
                            .orElse(false);
                    if (!allowed) throw new SecurityException("FILE narration dispatch permit refused");
                    lockedApprovals.add(locked.orElseThrow());
                }
                if (!currentCheck.stillCurrent()) {
                    throw new SecurityException("current FILE narration source rights refused encoder dispatch");
                }
                Instant dispatchAt = Instant.now();
                if (lockedApprovals.stream().anyMatch(record -> !record.activeAt(dispatchAt))) {
                    throw new SecurityException("FILE narration approval expired before encoder dispatch");
                }
                process = Objects.requireNonNull(starter.start(), "process starter returned null");
                connection.commit();
                return process;
            } catch (SQLException | RuntimeException | java.io.IOException failure) {
                rollbackQuietly(connection);
                if (process != null) terminate(process);
                if (failure instanceof SQLException sql) throw persistence("approval dispatch permit", sql);
                throw failure;
            }
        } catch (SQLException failure) {
            if (process != null) terminate(process);
            throw persistence("approval dispatch permit", failure);
        }
    }

    private static Optional<Record> findForUpdate(Connection connection, String tenantId, String reference)
            throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("SELECT " + COLUMNS
                + " FROM media_recorder_file_narration_approvals WHERE tenant_id=? AND performance_approval_ref=? FOR UPDATE")) {
            select.setString(1, tenantId);
            select.setString(2, reference);
            try (ResultSet row = select.executeQuery()) {
                if (!row.next()) return Optional.empty();
                Approval approval = approval(row);
                Revocation revocation = revocation(connection, tenantId, reference);
                return Optional.of(new Record(approval, revocation));
            }
        }
    }

    private static void terminate(Process process) {
        process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try { process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
    }

    private static Revocation revocation(Connection connection, String tenantId, String reference) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                SELECT principal_id,occurred_at,detail FROM media_recorder_file_narration_approval_events
                 WHERE tenant_id=? AND performance_approval_ref=? AND event_kind='REVOKED'
                """)) {
            select.setString(1, tenantId);
            select.setString(2, reference);
            try (ResultSet row = select.executeQuery()) {
                return row.next() ? new Revocation(row.getString(1), row.getTimestamp(2).toInstant(), row.getString(3)) : null;
            }
        }
    }

    private static Approval approval(ResultSet row) throws SQLException {
        return new Approval(row.getString("tenant_id"), row.getString("performance_approval_ref"),
                row.getString("workspace_id"), row.getString("project_id"), row.getString("revision_id"),
                row.getString("timeline_version"),
                row.getString("clip_id"), row.getString("narration_id"), row.getString("script_artifact_id"),
                row.getString("script_version_id"), row.getString("script_sha256"), row.getString("audio_artifact_id"),
                row.getString("audio_version_id"), row.getString("audio_sha256"), row.getString("locale"),
                row.getString("purpose_ref"), row.getString("voice_rights_ref"), row.getString("time_map_ref"),
                row.getString("approved_by_principal_id"), row.getTimestamp("approved_at").toInstant(),
                row.getTimestamp("expires_at").toInstant());
    }

    private static void bind(PreparedStatement statement, Approval approval) throws SQLException {
        statement.setString(1, approval.tenantId());
        statement.setString(2, approval.performanceApprovalRef());
        statement.setString(3, approval.workspaceId());
        statement.setString(4, approval.projectId());
        statement.setString(5, approval.revisionId());
        statement.setString(6, approval.timelineVersion());
        statement.setString(7, approval.clipId());
        statement.setString(8, approval.narrationId());
        statement.setString(9, approval.scriptArtifactId());
        statement.setString(10, approval.scriptVersionId());
        statement.setString(11, approval.scriptSha256());
        statement.setString(12, approval.audioArtifactId());
        statement.setString(13, approval.audioVersionId());
        statement.setString(14, approval.audioSha256());
        statement.setString(15, approval.locale());
        statement.setString(16, approval.purposeRef());
        statement.setString(17, approval.voiceRightsRef());
        statement.setString(18, approval.timeMapRef());
        statement.setString(19, approval.approvedByPrincipalId());
        statement.setTimestamp(20, Timestamp.from(approval.approvedAt()));
        statement.setTimestamp(21, Timestamp.from(approval.expiresAt()));
    }

    private static void rollbackQuietly(Connection connection) {
        try { connection.rollback(); } catch (SQLException ignored) { }
    }

    private static IllegalStateException persistence(String operation, SQLException failure) {
        return new IllegalStateException("FILE narration approval " + operation + " failed", failure);
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("FILE narration approval store is closed");
    }

    @Override public void close() {
        if (closed.compareAndSet(false, true)) state.release();
    }
}
