package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Checkpoint;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.CheckpointAck;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedException;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedPage;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedRecord;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Failure;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.JobReadback;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Store;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.StoreFactory;
import com.ghatana.media.runtime.HmacMediaLifecycleIdentifierRedactor;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedRecord;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** V016-backed native pull feed and principal-scoped checkpoint store. */
public final class PostgresqlMediaNativeLifecycleStoreFactory implements StoreFactory {
    private static final String FAMILY = "media.lifecycle.v1";
    private static final String REVISION = "media-native-feed-record-v1";
    private static final java.util.Set<String> READABLE_JOB_STATES = java.util.Set.of(
            "ACCEPTED", "RUNNING", "OUTCOME_UNKNOWN", "COMPLETED", "FAILED", "CANCELLED");
    private static final java.util.Set<String> TERMINAL_JOB_STATES = java.util.Set.of(
            "COMPLETED", "FAILED", "CANCELLED");
    private static final Duration TOKEN_LIFETIME = Duration.ofMinutes(15);
    private static final java.util.Set<String> P1_TYPES = java.util.Set.of(
            "media.upload.started", "media.artifact.completed", "media.job.accepted",
            "media.job.cancelled", "media.job.cancel_requested", "media.stream.opened",
            "media.stream.closed", "media.job.completed", "media.job.failed");
    private static final String P1_TYPE_SQL = "'media.upload.started','media.artifact.completed','media.job.accepted',"
            + "'media.job.cancelled','media.job.cancel_requested','media.stream.opened','media.stream.closed',"
            + "'media.job.completed','media.job.failed'";
    private static final String OWNER_JOIN_SQL = " LEFT JOIN media_processing_jobs workspace_job "
            + "ON o.aggregate_type IN ('processing-job','job') AND workspace_job.tenant_id=o.tenant_id "
            + "AND workspace_job.job_id=o.aggregate_id LEFT JOIN media_upload_sessions workspace_upload "
            + "ON o.aggregate_type='upload' AND workspace_upload.tenant_id=o.tenant_id "
            + "AND workspace_upload.upload_id=o.aggregate_id LEFT JOIN media_artifacts workspace_artifact "
            + "ON o.aggregate_type='artifact' AND workspace_artifact.tenant_id=o.tenant_id "
            + "AND workspace_artifact.artifact_id=o.aggregate_id LEFT JOIN media_stream_sessions workspace_stream "
            + "ON o.aggregate_type IN ('stream-session','stream') AND workspace_stream.tenant_id=o.tenant_id "
            + "AND workspace_stream.session_id=o.aggregate_id ";
    private static final String OWNER_SELECT_SQL = ",CASE WHEN o.aggregate_type IN ('processing-job','job') "
            + "THEN workspace_job.workspace_id WHEN o.aggregate_type='upload' THEN workspace_upload.workspace_id "
            + "WHEN o.aggregate_type='artifact' THEN workspace_artifact.workspace_id "
            + "WHEN o.aggregate_type IN ('stream-session','stream') THEN workspace_stream.workspace_id END AS source_workspace_id,"
            + "CASE WHEN o.aggregate_type IN ('processing-job','job') THEN workspace_job.job_id IS NOT NULL "
            + "WHEN o.aggregate_type='upload' THEN workspace_upload.upload_id IS NOT NULL "
            + "WHEN o.aggregate_type='artifact' THEN workspace_artifact.artifact_id IS NOT NULL "
            + "WHEN o.aggregate_type IN ('stream-session','stream') THEN workspace_stream.session_id IS NOT NULL "
            + "ELSE FALSE END AS source_owner_present";

    @Override public String factoryId() { return "postgresql-media-native-lifecycle-feed"; }

    @Override
    public Store create(Map<String, String> environment) {
        if (environment.getOrDefault("MEDIA_POSTGRES_JDBC_URL", "").isBlank()
                || environment.getOrDefault("MEDIA_S3_BUCKET", "").isBlank()) return new UnavailableStore();
        MediaAwsPostgresqlRuntimeState state = null;
        try {
            state = MediaAwsPostgresqlRuntimeState.acquire();
            byte[] tokenKey = state.resolveRequiredSecret(
                    environment.get("MEDIA_LIFECYCLE_FEED_TOKEN_KEY_REFERENCE"), "Media lifecycle feed token key")
                    .getBytes(StandardCharsets.UTF_8);
            byte[] redactionKey = state.resolveRequiredSecret(
                    environment.get("MEDIA_LIFECYCLE_REDACTION_KEY_REFERENCE"), "Media lifecycle redaction key")
                    .getBytes(StandardCharsets.UTF_8);
            return new PostgresqlStore(state, tokenKey, redactionKey);
        } catch (RuntimeException unavailable) {
            if (state != null) state.release();
            return new UnavailableStore();
        }
    }

    private static final class UnavailableStore implements Store {
        private FeedException unavailable() { return new FeedException(Failure.UNAVAILABLE, "native lifecycle feed unavailable"); }
        @Override public FeedPage pull(Scope scope, int limit, String cursor) { throw unavailable(); }
        @Override public Checkpoint readCheckpoint(Scope scope) { throw unavailable(); }
        @Override public Checkpoint acknowledge(Scope scope, CheckpointAck ack) { throw unavailable(); }
        @Override public String resolveTerminalJobPolicyTarget(Scope scope, String ref) { throw unavailable(); }
        @Override public JobReadback readTerminalJob(Scope scope, String ref, String jobId) { throw unavailable(); }
        @Override public boolean ready() { return false; }
    }

    private static final class PostgresqlStore implements Store {
        private final MediaAwsPostgresqlRuntimeState state;
        private final byte[] tokenKey;
        private final HmacMediaLifecycleIdentifierRedactor redactor;
        private final AtomicBoolean closed = new AtomicBoolean();

        private PostgresqlStore(MediaAwsPostgresqlRuntimeState state, byte[] tokenKey, byte[] redactionKey) {
            this.state = Objects.requireNonNull(state, "state");
            if (tokenKey.length < 32) throw new IllegalArgumentException("feed token key must contain at least 256 bits");
            if (redactionKey.length < 32) throw new IllegalArgumentException("feed redaction key must contain at least 256 bits");
            this.tokenKey = tokenKey.clone();
            this.redactor = new HmacMediaLifecycleIdentifierRedactor(redactionKey);
        }

        @Override public boolean ready() { return !closed.get() && state.ready(); }

        @Override
        public FeedPage pull(Scope scope, int limit, String cursor) {
            ensureReady();
            if (limit < 1 || limit > 100) throw invalid("limit must be between 1 and 100");
            requireScope(scope, Operation.FEED_READ);
            try (Connection connection = state.connection();
                 AuthorityNetworkTimeout deadline = boundByAuthorityDeadline(
                         connection, scope, Operation.FEED_READ)) {
                CheckpointRow checkpoint = readCheckpoint(connection, scope);
                FeedHead head = feedHead(connection, scope);
                ensureCheckpointWithinHead(checkpoint, head);
                ensureNoUnmappedP1(connection, scope.tenantId());
                long after = checkpoint.position() == 0
                        ? Math.max(0, head.retainedFromPosition() - 1) : checkpoint.position();
                long snapshot = head.lastPosition();
                if (cursor != null && !cursor.isBlank()) {
                    CursorClaims claims = verify(cursor, CursorClaims.class);
                    validateCursor(claims, scope, Operation.FEED_READ, limit, head);
                    after = claims.after();
                    snapshot = claims.snapshot();
                } else if (after < head.retainedFromPosition() - 1) {
                    throw reset("checkpoint is below the retained native feed floor");
                }
                if (after < head.retainedFromPosition() - 1) throw reset("cursor is below the retained native feed floor");
                List<RawRecord> raw = readRows(connection, scope, after, snapshot, limit + 1);
                // The pinned head defines how many positions must be present, including the lookahead.
                if (raw.size() != Math.min(limit + 1L, snapshot - after)) {
                    throw unavailable("native feed position gap detected");
                }
                for (int index = 0; index < raw.size(); index++) {
                    if (raw.get(index).position() != after + index + 1) {
                        throw unavailable("native feed position gap detected");
                    }
                }
                boolean more = raw.size() > limit;
                if (more) raw = raw.subList(0, limit);
                List<FeedRecord> records = new ArrayList<>(raw.size());
                List<String> fingerprints = new ArrayList<>(raw.size());
                for (RawRecord row : raw) {
                    MediaLifecycleEvent event = validatedEvent(connection, scope, row);
                    MediaNativeLifecycleFeedRecord record = MediaNativeLifecycleFeedRecord.fromInternal(event, redactor);
                    records.add(new FeedRecord(row.position(), record));
                    fingerprints.add(sha256(row.payload()));
                }
                if (records.isEmpty()) {
                    requireScope(scope, Operation.FEED_READ);
                    return new FeedPage(List.of(), checkpoint.version(), "", "");
                }
                String next = more ? sign(new CursorClaims(
                        "C", scope.tenantId(), scope.principalId(), scope.workspaceId(), scope.operationScope(),
                        scope.membershipRevision(), scope.identityEpoch(), FAMILY, limit, REVISION,
                        records.getLast().nativePosition(), snapshot, expiresAt(scope))) : "";
                String receipt = sign(new ReceiptClaims(
                        "R", scope.tenantId(), scope.principalId(), scope.workspaceId(),
                        Operation.FEED_READ.membershipScope(), Operation.CHECKPOINT_ACK.membershipScope(),
                        scope.membershipRevision(), scope.identityEpoch(), FAMILY,
                        records.getFirst().nativePosition(), records.getLast().nativePosition(),
                        checkpoint.version(), REVISION, expiresAt(scope), String.join(",", fingerprints)));
                requireScope(scope, Operation.FEED_READ);
                return new FeedPage(records, checkpoint.version(), next, receipt);
            } catch (FeedException failure) {
                throw failure;
            } catch (SQLException | RuntimeException failure) {
                if (failure instanceof FeedException feed) throw feed;
                throw new FeedException(Failure.UNAVAILABLE, "native lifecycle feed read failed closed", failure);
            }
        }

        @Override
        public Checkpoint readCheckpoint(Scope scope) {
            ensureReady();
            requireScope(scope, Operation.CHECKPOINT_READ);
            try (Connection connection = state.connection();
                 AuthorityNetworkTimeout deadline = boundByAuthorityDeadline(
                         connection, scope, Operation.CHECKPOINT_READ)) {
                ensureNoUnmappedP1(connection, scope.tenantId());
                CheckpointRow checkpoint = readCheckpoint(connection, scope);
                FeedHead head = feedHead(connection, scope);
                ensureCheckpointWithinHead(checkpoint, head);
                if (checkpoint.position() < head.retainedFromPosition() - 1) {
                    if (checkpoint.version() != 0 || checkpoint.position() != 0) {
                        throw reset("checkpoint is below the retained native feed floor");
                    }
                }
                String cursor = checkpoint.position() == 0 ? "" : sign(new CursorClaims(
                        "C", scope.tenantId(), scope.principalId(), scope.workspaceId(),
                        Operation.FEED_READ.membershipScope(),
                        scope.membershipRevision(), scope.identityEpoch(), FAMILY, 50, REVISION,
                        checkpoint.position(), head.lastPosition(), expiresAt(scope)));
                requireScope(scope, Operation.CHECKPOINT_READ);
                return new Checkpoint(FAMILY, checkpoint.version(), checkpoint.position(), cursor);
            } catch (FeedException failure) {
                throw failure;
            } catch (SQLException failure) {
                throw new FeedException(Failure.UNAVAILABLE, "native lifecycle checkpoint read failed", failure);
            }
        }

        @Override
        public Checkpoint acknowledge(Scope scope, CheckpointAck ack) {
            ensureReady();
            requireScope(scope, Operation.CHECKPOINT_ACK);
            Objects.requireNonNull(ack, "ack");
            ReceiptClaims receipt = verify(ack.deliveryReceipt(), ReceiptClaims.class);
            validateReceipt(receipt, scope);
            String receiptHash = sha256(ack.deliveryReceipt());
            try (Connection connection = state.connection();
                 AuthorityNetworkTimeout deadline = boundByAuthorityDeadline(
                         connection, scope, Operation.CHECKPOINT_ACK)) {
                connection.setAutoCommit(false);
                try {
                    CheckpointRow checkpoint = lockCheckpoint(connection, scope);
                    FeedHead head = feedHead(connection, scope);
                    ensureCheckpointWithinHead(checkpoint, head);
                    if (checkpoint.position() < head.retainedFromPosition() - 1) {
                        if (checkpoint.version() != 0 || checkpoint.position() != 0) {
                            throw reset("checkpoint is below the retained native feed floor");
                        }
                    }
                    validateReceiptRows(connection, scope, receipt);
                    long applied = appliedReceiptVersion(connection, scope, receiptHash, receipt.from(), receipt.to());
                    if (applied > 0) {
                        if (ack.expectedVersion() != receipt.checkpointVersion()) {
                            throw new FeedException(Failure.CONFLICT, "replayed receipt expectedVersion does not match its page");
                        }
                        if (applied - 1 != receipt.checkpointVersion() || checkpoint.version() < applied
                                || checkpoint.position() < receipt.to()
                                || (checkpoint.version() == applied && checkpoint.position() != receipt.to())
                                || checkpoint.position() - receipt.to() < checkpoint.version() - applied) {
                            throw unavailable("applied delivery receipt is inconsistent with the durable checkpoint");
                        }
                        requireScope(scope, Operation.CHECKPOINT_ACK);
                        connection.commit();
                        return checkpoint(scope, checkpoint.version(), checkpoint.position(), head.lastPosition());
                    }
                    // A legacy writer can still append an unpositioned V016 P1 row after pull.
                    // Recheck inside the ACK transaction before moving this principal's cursor.
                    ensureNoUnmappedP1(connection, scope.tenantId());
                    if (ack.expectedVersion() != checkpoint.version()
                            || ack.expectedVersion() != receipt.checkpointVersion()) {
                        throw new FeedException(Failure.CONFLICT, "checkpoint expectedVersion is stale");
                    }
                    long expectedFrom = checkpoint.version() == 0 && checkpoint.position() == 0
                            ? head.retainedFromPosition() : checkpoint.position() + 1;
                    if (receipt.from() != expectedFrom || receipt.to() < receipt.from()) {
                        throw new FeedException(Failure.CONFLICT, "delivery receipt is not the next contiguous range");
                    }
                    // This check occurs after the checkpoint lock and receipt-row reads. A request
                    // that waited past its bounded Shared membership observation cannot mutate it.
                    requireScope(scope, Operation.CHECKPOINT_ACK);
                    long version = Math.addExact(checkpoint.version(), 1);
                    try (PreparedStatement update = connection.prepareStatement(
                            "UPDATE media_lifecycle_workspace_checkpoints SET checkpoint_version=?,native_position=?,"
                                    + "membership_revision=?,last_receipt_hash=?,updated_at=? WHERE tenant_id=? "
                                    + "AND principal_id=? AND workspace_id=? AND family_key=?")) {
                        update.setLong(1, version);
                        update.setLong(2, receipt.to());
                        update.setString(3, scope.membershipRevision());
                        update.setString(4, receiptHash);
                        update.setLong(5, System.currentTimeMillis());
                        update.setString(6, scope.tenantId());
                        update.setString(7, scope.principalId());
                        update.setString(8, scope.workspaceId());
                        update.setString(9, FAMILY);
                        if (update.executeUpdate() != 1) throw new SQLException("checkpoint row disappeared");
                    }
                    try (PreparedStatement insert = connection.prepareStatement(
                            "INSERT INTO media_lifecycle_workspace_ack_receipts (tenant_id,principal_id,workspace_id,"
                                    + "family_key,receipt_hash,membership_revision,operation_scope,from_position,to_position,"
                                    + "applied_checkpoint_version) VALUES (?,?,?,?,?,?,?,?,?,?)")) {
                        insert.setString(1, scope.tenantId());
                        insert.setString(2, scope.principalId());
                        insert.setString(3, scope.workspaceId());
                        insert.setString(4, FAMILY);
                        insert.setString(5, receiptHash);
                        insert.setString(6, scope.membershipRevision());
                        insert.setString(7, scope.operationScope());
                        insert.setLong(8, receipt.from());
                        insert.setLong(9, receipt.to());
                        insert.setLong(10, version);
                        insert.executeUpdate();
                    }
                    requireScope(scope, Operation.CHECKPOINT_ACK);
                    commitWithinAuthorityDeadline(connection, scope);
                    return checkpoint(scope, version, receipt.to(), head.lastPosition());
                } catch (RuntimeException | SQLException failure) {
                    rollback(connection, failure);
                    if (failure instanceof RuntimeException runtime) throw runtime;
                    throw failure;
                }
            } catch (FeedException failure) {
                throw failure;
            } catch (SQLException failure) {
                throw new FeedException(Failure.UNAVAILABLE, "native lifecycle checkpoint ACK failed", failure);
            }
        }

        @Override
        public String resolveTerminalJobPolicyTarget(Scope scope, String aggregateRef) {
            ensureReady();
            requireScope(scope, Operation.TERMINAL_JOB_READBACK);
            if (aggregateRef == null || !aggregateRef.matches("r1_[0-9a-f]{64}")) throw invalid("aggregateRef is invalid");
            try (Connection connection = state.connection();
                 AuthorityNetworkTimeout deadline = boundByAuthorityDeadline(
                         connection, scope, Operation.TERMINAL_JOB_READBACK)) {
                FeedHead head = feedHead(connection, scope);
                ensureNoUnmappedP1(connection, scope.tenantId());
                ensureWorkspaceAliasIndexComplete(connection, scope, head.lastPosition());
                String jobId = null;
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT aggregate_id FROM media_lifecycle_native_aliases WHERE tenant_id=? "
                                + "AND aggregate_type='job' AND aggregate_alias=?")) {
                    query.setString(1, scope.tenantId());
                    query.setString(2, aggregateRef);
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next()) throw new FeedException(Failure.NOT_FOUND,
                                "aggregate alias is not available in this tenant");
                        jobId = row.getString(1);
                        if (row.next()) throw unavailable("canonical lifecycle alias index is ambiguous");
                    }
                }
                try (PreparedStatement owner = connection.prepareStatement(
                        "SELECT workspace_id FROM media_processing_jobs WHERE tenant_id=? AND job_id=?")) {
                    owner.setString(1, scope.tenantId()); owner.setString(2, jobId);
                    try (ResultSet row = owner.executeQuery()) {
                        if (!row.next()) throw new FeedException(Failure.NOT_FOUND,
                                "aggregate alias is not available in this tenant");
                        String workspaceId = row.getString(1);
                        if (workspaceId == null || workspaceId.isBlank()) {
                            throw unavailable("terminal job source workspace is unmapped");
                        }
                        if (!scope.workspaceId().equals(workspaceId)) {
                            throw new FeedException(Failure.NOT_FOUND,
                                    "aggregate alias is not available in this workspace");
                        }
                    }
                }
                requireScope(scope, Operation.TERMINAL_JOB_READBACK);
                return jobId;
            } catch (FeedException failure) {
                throw failure;
            } catch (SQLException failure) {
                throw new FeedException(Failure.UNAVAILABLE, "canonical job alias resolution unavailable", failure);
            }
        }

        @Override
        public JobReadback readTerminalJob(Scope scope, String aggregateRef, String canonicalJobId) {
            ensureReady();
            requireScope(scope, Operation.TERMINAL_JOB_READBACK);
            if (aggregateRef == null || !aggregateRef.matches("r1_[0-9a-f]{64}")
                    || canonicalJobId == null || canonicalJobId.isBlank()) throw invalid("job readback target is invalid");
            try (Connection connection = state.connection();
                 AuthorityNetworkTimeout deadline = boundByAuthorityDeadline(
                         connection, scope, Operation.TERMINAL_JOB_READBACK)) {
                String status = null;
                String jobType = null;
                String resultJson = null;
                long version = 0;
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT j.job_type,j.status,j.version,j.result_json,j.workspace_id FROM media_lifecycle_native_aliases a "
                                + "JOIN media_processing_jobs j ON j.tenant_id=a.tenant_id AND j.job_id=a.aggregate_id "
                                + "WHERE a.tenant_id=? AND a.aggregate_type='job' AND a.aggregate_alias=? "
                                + "AND a.aggregate_id=?")) {
                    query.setString(1, scope.tenantId());
                    query.setString(2, aggregateRef);
                    query.setString(3, canonicalJobId);
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next()) throw new FeedException(Failure.NOT_FOUND,
                                "aggregate alias is not available in this tenant");
                        String ownerWorkspace = row.getString("workspace_id");
                        if (ownerWorkspace == null || ownerWorkspace.isBlank()) {
                            throw unavailable("terminal job source workspace is unmapped");
                        }
                        if (!scope.workspaceId().equals(ownerWorkspace)) {
                            throw new FeedException(Failure.NOT_FOUND,
                                    "aggregate alias is not available in this workspace");
                        }
                        status = row.getString("status");
                        jobType = row.getString("job_type");
                        version = row.getLong("version");
                        resultJson = row.getString("result_json");
                        if (row.next()) throw unavailable("canonical lifecycle alias index is ambiguous");
                    }
                }
                if (!READABLE_JOB_STATES.contains(status)) {
                    throw unavailable("canonical job readback has an unsupported status");
                }
                boolean terminal = TERMINAL_JOB_STATES.contains(status);
                Map<String, Object> transcodeResult = "TRANSCODE".equals(jobType) && "COMPLETED".equals(status)
                        ? persistedTranscodeResult(connection, scope.tenantId(), canonicalJobId, resultJson) : Map.of();
                requireScope(scope, Operation.TERMINAL_JOB_READBACK);
                return new JobReadback(aggregateRef, status, version, terminal, transcodeResult);
            } catch (FeedException failure) {
                throw failure;
            } catch (SQLException failure) {
                throw new FeedException(Failure.UNAVAILABLE, "canonical job readback unavailable", failure);
            }
        }

        private Map<String, Object> persistedTranscodeResult(
                Connection connection, String tenantId, String jobId, String resultJson) throws SQLException {
            try {
                @SuppressWarnings("unchecked") Map<String, Object> result =
                        state.mapper().readValue(resultJson, Map.class);
                Object raw = result.get("transcodeResult");
                if (raw == null) return Map.of();
                if (!(raw instanceof Map<?, ?> transcode)
                        || !transcode.keySet().equals(java.util.Set.of("operationRef", "artifactType", "result"))
                        || !"media.deliver.transcode".equals(transcode.get("operationRef"))) {
                    throw new SQLException("persisted TRANSCODE result does not match its typed schema");
                }
                PersistedAttemptOutputManifest manifest = persistedAttemptOutputManifest(connection, tenantId, jobId);
                String artifactType = transcode.get("artifactType") instanceof String text ? text : "";
                Object rawVariant = transcode.get("result");
                if (!(rawVariant instanceof Map<?, ?> variant)) {
                    throw new SQLException("persisted TRANSCODE result has no typed variant");
                }
                if ("DELIVERY_PACKAGE".equals(artifactType)) {
                    if (!variant.keySet().equals(java.util.Set.of("kind", "artifactVersionRef"))
                            || !"DELIVERY_PACKAGE".equals(variant.get("kind"))
                            || !(variant.get("artifactVersionRef") instanceof String reference)) {
                        throw new SQLException("persisted TRANSCODE package result is invalid");
                    }
                    if (manifest.outputVersionRefs().size() != 1
                            || !manifest.outputVersionRefs().getFirst().equals(reference)) {
                        throw new SQLException("persisted TRANSCODE package result does not match its exact attempt output manifest");
                    }
                    try {
                        com.ghatana.media.runtime.MediaArtifactVersionReference.parse(reference);
                    } catch (IllegalArgumentException invalid) {
                        throw new SQLException("persisted TRANSCODE package reference is invalid", invalid);
                    }
                    return Map.of("operationRef", "media.deliver.transcode", "artifactType", artifactType,
                            "result", Map.of("kind", "DELIVERY_PACKAGE", "artifactVersionRef", reference));
                }
                if ("EXPLICIT_DELIVERY_OUTCOME".equals(artifactType)) {
                    if (!variant.keySet().equals(java.util.Set.of("kind", "reference", "disposition"))
                            || !"EXPLICIT_DELIVERY_OUTCOME".equals(variant.get("kind"))
                            || !"NO_RECONSTRUCTION_OR_INFERENCE".equals(variant.get("disposition"))
                            || !(variant.get("reference") instanceof String reference)
                            || !reference.matches("media-transcode-no-package:v1:media-attempt-v1:[0-9a-f]{64}")) {
                        throw new SQLException("persisted TRANSCODE no-package result is invalid");
                    }
                    String expectedReference = "media-transcode-no-package:v1:" + manifest.attemptId();
                    if (!manifest.outputVersionRefs().isEmpty() || !expectedReference.equals(reference)) {
                        throw new SQLException("persisted TRANSCODE no-package result does not match its exact empty attempt manifest");
                    }
                    return Map.of("operationRef", "media.deliver.transcode", "artifactType", artifactType,
                            "result", Map.of("kind", "EXPLICIT_DELIVERY_OUTCOME", "reference", reference,
                                    "disposition", "NO_RECONSTRUCTION_OR_INFERENCE"));
                }
                throw new SQLException("persisted TRANSCODE result has an unknown variant");
            } catch (SQLException invalid) {
                throw invalid;
            } catch (Exception invalid) {
                throw new SQLException("persisted TRANSCODE result could not be read", invalid);
            }
        }

        private PersistedAttemptOutputManifest persistedAttemptOutputManifest(
                Connection connection, String tenantId, String jobId) throws SQLException {
            int attemptNumber = -1;
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT attempt_number,state,outputs_recorded FROM media_processing_attempts "
                            + "WHERE tenant_id=? AND job_id=? ORDER BY attempt_number DESC")) {
                query.setString(1, tenantId);
                query.setString(2, jobId);
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next() || !"SUCCEEDED".equals(rows.getString("state"))
                            || !rows.getBoolean("outputs_recorded")) {
                        throw new SQLException("completed TRANSCODE readback has no exact successful attempt manifest");
                    }
                    attemptNumber = rows.getInt("attempt_number");
                    while (rows.next()) {
                        String priorState = rows.getString("state");
                        if (!"FAILED".equals(priorState) && !"NO_EFFECT_PROVEN".equals(priorState)) {
                            throw new SQLException("completed TRANSCODE attempt history is ambiguous");
                        }
                    }
                }
            }
            List<String> outputRefs = new java.util.ArrayList<>();
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT artifact_id,artifact_version_id FROM media_processing_attempt_outputs "
                            + "WHERE tenant_id=? AND job_id=? AND attempt_number=?")) {
                query.setString(1, tenantId);
                query.setString(2, jobId);
                query.setInt(3, attemptNumber);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        outputRefs.add(new com.ghatana.media.runtime.MediaArtifactVersionReference(
                                rows.getString("artifact_id"), rows.getString("artifact_version_id")).canonicalRef());
                        if (outputRefs.size() > 64) throw new SQLException("completed TRANSCODE output manifest exceeds its bound");
                    }
                }
            }
            outputRefs.sort(String::compareTo);
            String attemptId = com.ghatana.media.runtime.MediaAttemptId.fromPersistedKey(
                    tenantId, jobId, attemptNumber);
            return new PersistedAttemptOutputManifest(attemptId, List.copyOf(outputRefs));
        }

        private record PersistedAttemptOutputManifest(String attemptId, List<String> outputVersionRefs) { }

        /** Read the checkpoint first so a concurrent ACK cannot place it beyond an earlier sampled head. */
        private static void ensureCheckpointWithinHead(CheckpointRow checkpoint, FeedHead head) {
            if (checkpoint.position() > head.lastPosition()) {
                throw unavailable("native lifecycle checkpoint is ahead of the durable feed head");
            }
        }

        private Checkpoint checkpoint(Scope scope, long version, long position, long snapshot) {
            String cursor = position == 0 ? "" : sign(new CursorClaims(
                    "C", scope.tenantId(), scope.principalId(), scope.workspaceId(),
                    Operation.FEED_READ.membershipScope(), scope.membershipRevision(), scope.identityEpoch(),
                    FAMILY, 50, REVISION, position, snapshot, expiresAt(scope)));
            return new Checkpoint(FAMILY, version, position, cursor);
        }

        private CheckpointRow readCheckpoint(Connection connection, Scope scope) throws SQLException {
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT checkpoint_version,native_position FROM media_lifecycle_workspace_checkpoints "
                            + "WHERE tenant_id=? AND principal_id=? AND workspace_id=? AND family_key=?")) {
                bindWorkspaceScope(query, scope, 1);
                try (ResultSet row = query.executeQuery()) {
                    if (!row.next()) return new CheckpointRow(0, 0);
                    return new CheckpointRow(row.getLong(1), row.getLong(2));
                }
            }
        }

        private CheckpointRow lockCheckpoint(Connection connection, Scope scope) throws SQLException {
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT checkpoint_version,native_position FROM media_lifecycle_workspace_checkpoints "
                            + "WHERE tenant_id=? AND principal_id=? AND workspace_id=? AND family_key=? FOR UPDATE")) {
                bindWorkspaceScope(query, scope, 1);
                try (ResultSet row = query.executeQuery()) {
                    if (row.next()) return new CheckpointRow(row.getLong(1), row.getLong(2));
                }
            }
            Savepoint savepoint = connection.setSavepoint();
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO media_lifecycle_workspace_checkpoints (tenant_id,principal_id,workspace_id,family_key,"
                            + "checkpoint_version,native_position,membership_revision,last_receipt_hash,updated_at) "
                            + "VALUES (?,?,?,?,0,0,?,'',?)")) {
                bindWorkspaceScope(insert, scope, 1);
                insert.setString(5, scope.membershipRevision());
                insert.setLong(6, System.currentTimeMillis());
                insert.executeUpdate();
            } catch (SQLException concurrentCreate) {
                connection.rollback(savepoint);
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT checkpoint_version,native_position FROM media_lifecycle_workspace_checkpoints "
                                + "WHERE tenant_id=? AND principal_id=? AND workspace_id=? AND family_key=? FOR UPDATE")) {
                    bindWorkspaceScope(query, scope, 1);
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next()) throw concurrentCreate;
                        return new CheckpointRow(row.getLong(1), row.getLong(2));
                    }
                }
            } finally {
                try { connection.releaseSavepoint(savepoint); } catch (SQLException ignored) { }
            }
            return new CheckpointRow(0, 0);
        }

        private long appliedReceiptVersion(Connection connection, Scope scope, String hash, long from, long to)
                throws SQLException {
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT applied_checkpoint_version,from_position,to_position,membership_revision,operation_scope "
                            + "FROM media_lifecycle_workspace_ack_receipts WHERE tenant_id=? AND principal_id=? "
                            + "AND workspace_id=? AND family_key=? AND receipt_hash=?")) {
                query.setString(1, scope.tenantId()); query.setString(2, scope.principalId());
                query.setString(3, scope.workspaceId()); query.setString(4, FAMILY); query.setString(5, hash);
                try (ResultSet row = query.executeQuery()) {
                    if (!row.next()) return 0;
                    if (row.getLong(2) != from || row.getLong(3) != to) throw invalid("receipt identity conflicts with its applied range");
                    if (!scope.membershipRevision().equals(row.getString(4))
                            || !scope.operationScope().equals(row.getString(5))) {
                        throw new FeedException(Failure.CONFLICT, "receipt was applied under a different workspace membership revision");
                    }
                    return row.getLong(1);
                }
            }
        }

        private void validateReceiptRows(Connection connection, Scope scope, ReceiptClaims receipt) throws SQLException {
            String[] expectedHashes = receipt.hashes().split(",", -1);
            long count = receipt.to() - receipt.from() + 1;
            if (count < 1 || count > 100 || expectedHashes.length != count) throw invalid("receipt range is invalid");
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT o.workspace_native_position AS native_position,o.workspace_id,o.workspace_family_key,"
                            + "o.workspace_native_position,o.payload_json,o.event_id,o.event_type,o.aggregate_type,o.aggregate_id"
                            + OWNER_SELECT_SQL + " FROM media_processing_lifecycle_outbox o" + OWNER_JOIN_SQL
                            + "WHERE o.tenant_id=? AND o.workspace_id=? AND o.workspace_family_key=? "
                            + "AND o.workspace_native_position>=? AND o.workspace_native_position<=? "
                            + "ORDER BY o.workspace_native_position")) {
                query.setString(1, scope.tenantId()); query.setString(2, scope.workspaceId());
                query.setString(3, FAMILY); query.setLong(4, receipt.from()); query.setLong(5, receipt.to());
                try (ResultSet rows = query.executeQuery()) {
                    long position = receipt.from();
                    int index = 0;
                    while (rows.next()) {
                        RawRecord row = rawRecord(rows);
                        validatedEvent(connection, scope, row);
                        if (index >= expectedHashes.length || row.position() != position++
                                || !expectedHashes[index++].equals(sha256(row.payload()))) {
                            throw invalid("receipt does not match immutable native feed rows");
                        }
                    }
                    if (index != expectedHashes.length) throw reset("receipt positions are no longer retained");
                }
            }
        }

        private List<RawRecord> readRows(Connection connection, Scope scope, long after, long snapshot, int limit)
                throws SQLException {
            List<RawRecord> records = new ArrayList<>();
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT o.workspace_native_position AS native_position,o.workspace_id,o.workspace_family_key,"
                            + "o.workspace_native_position,o.payload_json,o.event_id,o.event_type,o.aggregate_type,o.aggregate_id"
                            + OWNER_SELECT_SQL + " FROM media_processing_lifecycle_outbox o" + OWNER_JOIN_SQL
                            + "WHERE o.tenant_id=? AND o.workspace_id=? AND o.workspace_family_key=? "
                            + "AND o.workspace_native_position>? AND o.workspace_native_position<=? "
                            + "ORDER BY o.workspace_native_position LIMIT ?")) {
                query.setString(1, scope.tenantId()); query.setString(2, scope.workspaceId());
                query.setString(3, FAMILY); query.setLong(4, after); query.setLong(5, snapshot);
                query.setInt(6, limit);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        String type = rows.getString("event_type");
                        if (!P1_TYPES.contains(type)) throw unavailable("native position is attached to an unknown event type");
                        records.add(rawRecord(rows));
                    }
                }
            }
            return records;
        }

        private static RawRecord rawRecord(ResultSet row) throws SQLException {
            return new RawRecord(row.getLong("native_position"), row.getString("payload_json"),
                    row.getString("event_id"), row.getString("event_type"), row.getString("workspace_id"),
                    row.getString("workspace_family_key"), row.getLong("workspace_native_position"),
                    row.getString("aggregate_type"), row.getString("aggregate_id"),
                    row.getString("source_workspace_id"), row.getBoolean("source_owner_present"));
        }

        private MediaLifecycleEvent validatedEvent(Connection connection, Scope scope, RawRecord row)
                throws SQLException {
            MediaLifecycleEvent event = deserializeEvent(row.payload());
            if (!scope.tenantId().equals(event.tenantId()) || !event.eventId().equals(row.eventId())
                    || !event.eventType().equals(row.eventType()) || !P1_TYPES.contains(row.eventType())) {
                throw unavailable("native feed event identity does not match its outbox row");
            }
            if (!scope.workspaceId().equals(row.workspaceId()) || !FAMILY.equals(row.workspaceFamily())
                    || row.workspacePosition() != row.position()
                    || !event.aggregateType().equals(row.aggregateType())
                    || !event.aggregateId().equals(row.aggregateId()) || !row.sourceOwnerPresent()
                    || !scope.workspaceId().equals(row.sourceWorkspaceId())) {
                throw unavailable("native feed workspace attribution does not match its outbox row");
            }
            return event;
        }

        private FeedHead feedHead(Connection connection, Scope scope) throws SQLException {
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT last_position,retained_from_position FROM media_lifecycle_workspace_heads "
                            + "WHERE tenant_id=? AND workspace_id=? AND family_key=?")) {
                query.setString(1, scope.tenantId()); query.setString(2, scope.workspaceId());
                query.setString(3, FAMILY);
                try (ResultSet row = query.executeQuery()) {
                    return row.next() ? new FeedHead(row.getLong(1), row.getLong(2)) : new FeedHead(0, 1);
                }
            }
        }

        private void ensureWorkspaceAliasIndexComplete(
                Connection connection, Scope scope, long nativeHead) throws SQLException {
            long indexed = 0;
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT indexed_through_position FROM media_lifecycle_workspace_alias_index_state "
                            + "WHERE tenant_id=? AND workspace_id=? AND family_key=?")) {
                query.setString(1, scope.tenantId());
                query.setString(2, scope.workspaceId());
                query.setString(3, FAMILY);
                try (ResultSet row = query.executeQuery()) {
                    if (row.next()) indexed = row.getLong(1);
                }
            }
            if (indexed < nativeHead) throw unavailable("workspace lifecycle alias index is incomplete");
        }

        private void ensureNoUnmappedP1(Connection connection, String tenant) throws SQLException {
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT 1 FROM media_processing_lifecycle_outbox WHERE tenant_id=? AND event_type IN ("
                            + P1_TYPE_SQL + ") AND (workspace_id IS NULL "
                            + "OR workspace_family_key IS NULL OR workspace_native_position IS NULL) LIMIT 1")) {
                query.setString(1, tenant);
                try (ResultSet row = query.executeQuery()) {
                    if (row.next()) throw unavailable("legacy lifecycle row has no workspace attribution or position");
                }
            }
        }

        private MediaLifecycleEvent deserializeEvent(String payload) {
            try {
                @SuppressWarnings("unchecked") Map<String, Object> root = state.mapper().readValue(payload, Map.class);
                if (root.containsKey("eventVersion")) {
                    @SuppressWarnings("unchecked") Map<String, Object> attributes = (Map<String, Object>) root.get("payload");
                    return new MediaLifecycleEvent(
                            text(root, "eventId"), text(root, "eventType"), text(root, "tenantId"),
                            text(root, "principalRef"), text(root, "correlationId"), optionalText(root, "causationId"),
                            text(root, "aggregateType"), text(root, "aggregateId"), number(root, "aggregateVersion"),
                            text(root, "dataClassification"), Instant.parse(text(root, "occurredAt")), attributes);
                }
                return state.mapper().readValue(payload, MediaLifecycleEvent.class);
            } catch (Exception invalid) {
                throw unavailable("native lifecycle event envelope is unmapped or invalid", invalid);
            }
        }

        private void validateCursor(
                CursorClaims claims, Scope scope, Operation operation, int limit, FeedHead head) {
            // identityEpoch remains in the signed token format, but access-token iat may rotate for the same
            // verified workload principal. Tenant, principal, workspace, operation, and current membership revision
            // are the authority bindings for reuse.
            if (!"C".equals(claims.kind()) || !scope.tenantId().equals(claims.tenant())
                    || !scope.principalId().equals(claims.principal())
                    || !scope.workspaceId().equals(claims.workspace())
                    || !operation.membershipScope().equals(claims.operationScope())
                    || !FAMILY.equals(claims.family())
                    || claims.limit() != limit || !REVISION.equals(claims.revision())
                    || claims.after() < 0 || claims.snapshot() < claims.after()) throw invalid("cursor binding is invalid");
            if (!scope.membershipRevision().equals(claims.membershipRevision())) {
                throw reset("cursor belongs to a stale workspace membership revision");
            }
            if (claims.expiresAt() <= System.currentTimeMillis()) throw reset("cursor expired");
            if (claims.after() < head.retainedFromPosition() - 1) throw reset("cursor is below the retained native feed floor");
            if (claims.snapshot() > head.lastPosition()) throw reset("cursor snapshot is no longer available");
        }

        private void validateReceipt(ReceiptClaims receipt, Scope scope) {
            // As with cursors, retain the signed identityEpoch claim for format compatibility without pinning native
            // progress to one access-token issue time; the current membership revision remains mandatory below.
            if (!"R".equals(receipt.kind()) || !scope.tenantId().equals(receipt.tenant())
                    || !scope.principalId().equals(receipt.principal())
                    || !scope.workspaceId().equals(receipt.workspace())
                    || !Operation.FEED_READ.membershipScope().equals(receipt.issuedOperationScope())
                    || !Operation.CHECKPOINT_ACK.membershipScope().equals(receipt.operationScope())
                    || !scope.operationScope().equals(receipt.operationScope())
                    || !FAMILY.equals(receipt.family())
                    || !REVISION.equals(receipt.revision())
                    || receipt.from() < 1 || receipt.to() < receipt.from()) throw invalid("delivery receipt binding is invalid");
            if (!scope.membershipRevision().equals(receipt.membershipRevision())) {
                throw new FeedException(Failure.CONFLICT,
                        "delivery receipt belongs to a stale workspace membership revision");
            }
            if (receipt.expiresAt() <= System.currentTimeMillis()) throw reset("delivery receipt expired");
        }

        private String sign(Object claims) {
            try {
                String payload = Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(state.mapper().writeValueAsBytes(claims));
                return payload + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(hmac(payload));
            } catch (Exception failure) { throw unavailable("token signing is unavailable", failure); }
        }

        private <T> T verify(String token, Class<T> type) {
            if (token == null || token.length() > 16_384) throw invalid("opaque token is malformed");
            String[] parts = token.split("\\.", -1);
            if (parts.length != 2) throw invalid("opaque token is malformed");
            try {
                byte[] supplied = Base64.getUrlDecoder().decode(parts[1]);
                if (!MessageDigest.isEqual(supplied, hmac(parts[0]))) throw invalid("opaque token signature is invalid");
                byte[] json = Base64.getUrlDecoder().decode(parts[0]);
                return state.mapper().readValue(json, type);
            } catch (FeedException failure) { throw failure; }
            catch (Exception invalid) { throw invalid("opaque token is malformed"); }
        }

        private byte[] hmac(String payload) throws Exception {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(tokenKey, "HmacSHA256"));
            return mac.doFinal(payload.getBytes(StandardCharsets.US_ASCII));
        }

        private long expiresAt(Scope scope) {
            return Math.min(System.currentTimeMillis() + TOKEN_LIFETIME.toMillis(),
                    scope.membershipExpiresAt().toEpochMilli());
        }
        private void ensureReady() { if (!ready()) throw unavailable("native lifecycle feed keys or PostgreSQL state unavailable"); }
        private static void requireScope(Scope scope, Operation operation) {
            Objects.requireNonNull(scope, "scope");
            Objects.requireNonNull(operation, "operation");
            if (!scope.hasWorkspaceEvidence()) throw unavailable("trusted workspace lifecycle scope is unavailable");
            if (!operation.membershipScope().equals(scope.operationScope())) {
                throw new FeedException(Failure.FORBIDDEN, "workspace lifecycle operation scope does not match");
            }
            Instant now = Instant.now();
            if (scope.checkedAt().isAfter(now.plusSeconds(5))
                    || scope.checkedAt().plusSeconds(30).isBefore(now)
                    || !scope.membershipExpiresAt().isAfter(now)) {
                throw unavailable("workspace lifecycle membership evidence is stale or expired");
            }
        }

        private AuthorityNetworkTimeout boundByAuthorityDeadline(
                Connection connection, Scope scope, Operation operation) throws SQLException {
            requireScope(scope, operation);
            int priorTimeout;
            int boundedTimeout = authorityDeadlineMillis(scope);
            try {
                priorTimeout = connection.getNetworkTimeout();
                if (priorTimeout > 0) boundedTimeout = Math.min(priorTimeout, boundedTimeout);
                connection.setNetworkTimeout(Runnable::run, boundedTimeout);
            } catch (SQLException | RuntimeException unsupported) {
                throw unavailable("unable to bound lifecycle database work by membership validity", unsupported);
            }
            return new AuthorityNetworkTimeout(connection, priorTimeout);
        }

        private static int authorityDeadlineMillis(Scope scope) {
            Instant now = Instant.now();
            Instant deadline = scope.membershipExpiresAt();
            Instant currentnessDeadline;
            try {
                currentnessDeadline = scope.checkedAt().plusSeconds(30);
            } catch (RuntimeException overflow) {
                currentnessDeadline = Instant.MAX;
            }
            if (currentnessDeadline.isBefore(deadline)) deadline = currentnessDeadline;
            long remainingMillis;
            try {
                remainingMillis = java.time.Duration.between(now, deadline).toMillis();
            } catch (ArithmeticException overflow) {
                remainingMillis = Integer.MAX_VALUE;
            }
            if (remainingMillis <= 0) {
                throw unavailable("workspace lifecycle authority expired before database work");
            }
            return (int) Math.min(Integer.MAX_VALUE, remainingMillis);
        }

        private void commitWithinAuthorityDeadline(Connection connection, Scope scope) throws SQLException {
            long remainingMillis = authorityDeadlineMillis(scope);
            // A COMMIT that starts too close to expiry cannot be safely canceled before the
            // authority deadline. Leave the transaction uncommitted so the caller can retry
            // after resolving current membership.
            if (remainingMillis <= 50) {
                throw unavailable("workspace lifecycle authority is too close to expiry for checkpoint commit");
            }
            MediaAwsPostgresqlRuntimeState.CommitCancelTask cancellation = state.scheduleCommitCancel(connection,
                    java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(remainingMillis - 25));
            try {
                requireScope(scope, Operation.CHECKPOINT_ACK);
                connection.commit();
            } finally {
                if (cancellation != null) cancellation.finish(connection);
            }
        }

        private final class AuthorityNetworkTimeout implements AutoCloseable {
            private final Connection connection;
            private final int previousTimeoutMillis;

            private AuthorityNetworkTimeout(Connection connection, int previousTimeoutMillis) {
                this.connection = connection;
                this.previousTimeoutMillis = previousTimeoutMillis;
            }

            @Override public void close() {
                try {
                    connection.setNetworkTimeout(Runnable::run, previousTimeoutMillis);
                } catch (SQLException | RuntimeException restoreFailure) {
                    try { state.evictConnection(connection); }
                    catch (RuntimeException ignored) { }
                }
            }
        }

        @Override public void close() {
            if (closed.compareAndSet(false, true)) {
                java.util.Arrays.fill(tokenKey, (byte) 0);
                state.release();
            }
        }
    }

    private static String text(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (!(value instanceof String text) || text.isBlank()) throw new IllegalArgumentException("missing event " + key);
        return text;
    }
    private static String optionalText(Map<String, Object> map, String key) {
        Object value = map.get(key); return value instanceof String text ? text : "";
    }
    private static long number(Map<String, Object> map, String key) {
        Object value = map.get(key); if (!(value instanceof Number number)) throw new IllegalArgumentException("missing event " + key);
        return number.longValue();
    }
    private static void bindWorkspaceScope(PreparedStatement statement, Scope scope, int offset) throws SQLException {
        statement.setString(offset, scope.tenantId()); statement.setString(offset + 1, scope.principalId());
        statement.setString(offset + 2, scope.workspaceId()); statement.setString(offset + 3, FAMILY);
    }
    private static String sha256(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }
    private static FeedException invalid(String message) { return new FeedException(Failure.INVALID_REQUEST, message); }
    private static FeedException reset(String message) { return new FeedException(Failure.RESET_REQUIRED, message); }
    private static FeedException unavailable(String message) { return new FeedException(Failure.UNAVAILABLE, message); }
    private static FeedException unavailable(String message, Throwable cause) { return new FeedException(Failure.UNAVAILABLE, message, cause); }
    private static void rollback(Connection connection, Throwable failure) {
        try { connection.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
    }

    private record FeedHead(long lastPosition, long retainedFromPosition) { }
    private record RawRecord(long position, String payload, String eventId, String eventType, String workspaceId,
                             String workspaceFamily, long workspacePosition, String aggregateType, String aggregateId,
                             String sourceWorkspaceId, boolean sourceOwnerPresent) { }
    private record CheckpointRow(long version, long position) { }
    private record CursorClaims(String kind, String tenant, String principal, String workspace,
                                String operationScope, String membershipRevision, Long identityEpoch,
                                String family, int limit, String revision, long after, long snapshot, long expiresAt) { }
    private record ReceiptClaims(String kind, String tenant, String principal, String workspace,
                                 String issuedOperationScope, String operationScope, String membershipRevision,
                                 Long identityEpoch, String family, long from, long to, long checkpointVersion,
                                 String revision, long expiresAt, String hashes) { }
}
