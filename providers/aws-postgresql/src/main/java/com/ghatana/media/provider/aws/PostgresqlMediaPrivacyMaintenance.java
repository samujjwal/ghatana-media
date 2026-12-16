package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaPrivacyMaintenance;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * PostgreSQL/S3 physical retention authority for the canonical Media Runtime state provider.
 *
 * <p>Each cycle is bounded. Blob deletion occurs before metadata deletion so a database row never
 * disappears while its referenced object is knowingly retained. Failed object deletion fails the
 * cycle closed and leaves metadata available for retry/audit.
 *
 * @doc.type class
 * @doc.purpose Delete expired Media blobs, upload chunks, and terminal runtime metadata
 * @doc.layer product
 * @doc.pattern Provider, Maintenance
 */
public final class PostgresqlMediaPrivacyMaintenance implements MediaPrivacyMaintenance {
    private static final int DEFAULT_BATCH_SIZE = 250;
    private static final Duration DEFAULT_JOB_RETENTION = Duration.ofDays(90);
    private static final Duration DEFAULT_STREAM_RETENTION = Duration.ofDays(90);
    private static final Duration STALE_FINALIZATION_GRACE = Duration.ofMinutes(15);

    private final MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
    private final int batchSize;
    private final Duration jobRetention;
    private final Duration streamRetention;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    // Owner legal holds (V039) cover derived artifacts that the lineage table alone cannot see; expiry must honor them.
    private final PostgresqlMediaErasureAuthority holds =
            new PostgresqlMediaErasureAuthority(state, null, java.time.Clock.systemUTC(), false);

    public PostgresqlMediaPrivacyMaintenance() {
        this(System.getenv());
    }

    PostgresqlMediaPrivacyMaintenance(Map<String, String> environment) {
        batchSize = integer(environment, "MEDIA_PRIVACY_PURGE_BATCH_SIZE", DEFAULT_BATCH_SIZE, 1, 10_000);
        jobRetention = durationDays(environment, "MEDIA_JOB_RETENTION_DAYS", DEFAULT_JOB_RETENTION, 1, 3650);
        streamRetention = durationDays(environment, "MEDIA_STREAM_RETENTION_DAYS", DEFAULT_STREAM_RETENTION, 1, 3650);
    }

    @Override public String maintenanceId() { return "postgresql-s3-privacy-maintenance"; }
    @Override public boolean ready() { return !closed.get() && state.ready(); }
    @Override public boolean productionEligible() { return ready() && state.productionEligible(); }

    @Override
    public PurgeReport purgeExpired(Instant now) {
        ensureOpen();
        Instant effectiveNow = java.util.Objects.requireNonNull(now, "now");
        int artifacts = purgeArtifacts(effectiveNow);
        UploadPurge uploads = purgeUploads(effectiveNow);
        int jobs = purgeJobs(effectiveNow.minus(jobRetention));
        int streams = purgeStreams(effectiveNow.minus(streamRetention));
        return new PurgeReport(
                artifacts,
                uploads.uploads(),
                uploads.chunks(),
                jobs,
                streams,
                Map.of(
                        "maintenanceId", maintenanceId(),
                        "boundedBatchSize", batchSize,
                        "executedAt", effectiveNow.toString()));
    }

    private int purgeArtifacts(Instant now) {
        List<ArtifactDelete> expired = new ArrayList<>();
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT tenant_id,artifact_id FROM media_artifacts "
                             + "WHERE expires_at<=? AND legal_hold=FALSE ORDER BY expires_at LIMIT ?")) {
            statement.setLong(1, now.toEpochMilli());
            statement.setInt(2, batchSize);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    expired.add(new ArtifactDelete(
                            result.getString("tenant_id"),
                            result.getString("artifact_id")));
                }
            }
        } catch (SQLException failure) {
            throw databaseFailure("read expired Media artifacts", failure);
        }

        int deleted = 0;
        for (ArtifactDelete artifact : expired) {
            deleted += purgeArtifactTree(artifact.tenantId(), artifact.artifactId(), now.toEpochMilli(), true);
        }
        return deleted;
    }

    /** Deletes derived descendants with their source so no derived bytes outlive their lineage. */
    private int purgeArtifactTree(String tenantId, String rootArtifactId, long now, boolean requireExpiredRoot) {
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                // This tenant lock fences lineage insertion while the tree is collected and
                // deleted. registerDerived uses the same transaction-level lock before it
                // revalidates its source and commits new lineage.
                MediaArtifactObjectOwnership.lockTenantMutation(connection, tenantId);
                LinkedHashMap<String, ArtifactNode> tree = new LinkedHashMap<>();
                collectArtifactTree(connection, tenantId, rootArtifactId, tree);
                ArtifactNode root = tree.get(rootArtifactId);
                if (root == null || root.legalHold()
                        || requireExpiredRoot && root.expiresAt() > now
                        || tree.values().stream().anyMatch(ArtifactNode::legalHold)
                        || holds.heldByActiveHold(connection, tenantId, tree.keySet())) {
                    connection.commit();
                    return 0;
                }

                // Lock every lineage row before touching bytes so retention renewal or legal-hold
                // changes that do not participate in the advisory protocol are rechecked.
                List<ArtifactNode> locked = new ArrayList<>();
                for (ArtifactNode node : tree.values()) {
                    try (PreparedStatement lock = connection.prepareStatement(
                            "SELECT object_reference,legal_hold,expires_at,sha256 FROM media_artifacts "
                                    + "WHERE tenant_id=? AND artifact_id=? FOR UPDATE")) {
                        lock.setString(1, tenantId); lock.setString(2, node.artifactId());
                        try (ResultSet result = lock.executeQuery()) {
                            if (!result.next()) continue;
                            String objectReference = result.getString(1);
                            locked.add(new ArtifactNode(node.artifactId(), objectReference,
                                    objectKey(tenantId, node.artifactId(), result.getString(4), objectReference),
                                    result.getBoolean(2), result.getLong(3), result.getString(4)));
                        }
                    }
                }
                ArtifactNode lockedRoot = locked.stream()
                        .filter(node -> node.artifactId().equals(rootArtifactId)).findFirst().orElse(null);
                if (lockedRoot == null || lockedRoot.legalHold()
                        || requireExpiredRoot && lockedRoot.expiresAt() > now
                        || locked.stream().anyMatch(ArtifactNode::legalHold)) {
                    connection.commit();
                    return 0;
                }
                Map<String, Long> treeReferences = locked.stream().collect(java.util.stream.Collectors.groupingBy(
                        ArtifactNode::objectReference, java.util.LinkedHashMap::new, java.util.stream.Collectors.counting()));
                for (Map.Entry<String, Long> entry : treeReferences.entrySet()) {
                    if (!hasSurvivingArtifactReference(connection, entry.getKey(), entry.getValue())) {
                        ArtifactNode node = locked.stream()
                                .filter(candidate -> candidate.objectReference().equals(entry.getKey()))
                                .findFirst().orElseThrow();
                        deleteObject(node.objectKey());
                    }
                }
                List<ArtifactNode> reverse = new ArrayList<>(locked);
                java.util.Collections.reverse(reverse);
                for (ArtifactNode node : locked) {
                    try (PreparedStatement transcripts = connection.prepareStatement(
                            "DELETE FROM media_transcript_revisions WHERE tenant_id=? AND source_artifact_id=?")) {
                        transcripts.setString(1, tenantId); transcripts.setString(2, node.artifactId());
                        transcripts.executeUpdate();
                    }
                    try (PreparedStatement lineage = connection.prepareStatement(
                            "DELETE FROM media_artifact_lineage WHERE tenant_id=? "
                                    + "AND (source_artifact_id=? OR derived_artifact_id=?)")) {
                        lineage.setString(1, tenantId); lineage.setString(2, node.artifactId());
                        lineage.setString(3, node.artifactId()); lineage.executeUpdate();
                    }
                }
                int removed = 0;
                for (ArtifactNode node : reverse) {
                    try (PreparedStatement attemptOutputs = connection.prepareStatement(
                                 "DELETE FROM media_processing_attempt_outputs WHERE tenant_id=? AND artifact_id=?");
                         PreparedStatement artifact = connection.prepareStatement(
                            "DELETE FROM media_artifacts WHERE tenant_id=? AND artifact_id=? AND legal_hold=FALSE"
                                    + (node.artifactId().equals(rootArtifactId) && requireExpiredRoot
                                            ? " AND expires_at<=?" : ""))) {
                        attemptOutputs.setString(1, tenantId); attemptOutputs.setString(2, node.artifactId());
                        attemptOutputs.executeUpdate();
                        artifact.setString(1, tenantId); artifact.setString(2, node.artifactId());
                        if (node.artifactId().equals(rootArtifactId) && requireExpiredRoot) artifact.setLong(3, now);
                        removed += artifact.executeUpdate();
                    }
                }
                connection.commit();
                return removed;
            } catch (SQLException failure) {
                try { connection.rollback(); } catch (SQLException rollbackFailure) { failure.addSuppressed(rollbackFailure); }
                throw failure;
            } catch (RuntimeException failure) {
                try { connection.rollback(); } catch (SQLException rollbackFailure) { failure.addSuppressed(rollbackFailure); }
                throw failure;
            }
        } catch (SQLException failure) {
            throw databaseFailure("purge expired Media artifact lineage", failure);
        }
    }

    private boolean hasSurvivingArtifactReference(Connection connection, String reference, long treeReferenceCount)
            throws SQLException {
        try (PreparedStatement count = connection.prepareStatement(
                "SELECT COUNT(*) FROM media_artifacts WHERE object_reference=?")) {
            count.setString(1, reference);
            try (ResultSet result = count.executeQuery()) {
                if (!result.next()) throw new SQLException("artifact reference count returned no row");
                return result.getLong(1) > treeReferenceCount;
            }
        }
    }

    private void collectArtifactTree(
            Connection connection, String tenantId, String artifactId, Map<String, ArtifactNode> tree)
            throws SQLException {
        if (tree.containsKey(artifactId)) return;
        try (PreparedStatement artifact = connection.prepareStatement(
                "SELECT object_reference,legal_hold,expires_at,sha256 FROM media_artifacts "
                        + "WHERE tenant_id=? AND artifact_id=?")) {
            artifact.setString(1, tenantId); artifact.setString(2, artifactId);
            try (ResultSet result = artifact.executeQuery()) {
                if (!result.next()) return;
                String reference = result.getString(1);
                tree.put(artifactId, new ArtifactNode(artifactId, reference,
                        objectKey(tenantId, artifactId, result.getString(4), reference),
                        result.getBoolean(2), result.getLong(3), result.getString(4)));
            }
            try (PreparedStatement children = connection.prepareStatement(
                    "SELECT derived_artifact_id FROM media_artifact_lineage WHERE tenant_id=? AND source_artifact_id=?")) {
                children.setString(1, tenantId); children.setString(2, artifactId);
                try (ResultSet rows = children.executeQuery()) {
                    List<String> ids = new ArrayList<>();
                    while (rows.next()) ids.add(rows.getString(1));
                    for (String child : ids) collectArtifactTree(connection, tenantId, child, tree);
                }
            }
        }
    }

    private UploadPurge purgeUploads(Instant now) {
        List<UploadDelete> expired = new ArrayList<>();
        long staleFinalizingBefore = now.minus(STALE_FINALIZATION_GRACE).toEpochMilli();
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT tenant_id,upload_id FROM media_upload_sessions "
                             + "WHERE expires_at<=? AND (status<>'FINALIZING' OR finalization_started_at<=?) "
                             + "ORDER BY expires_at LIMIT ?")) {
            statement.setLong(1, now.toEpochMilli());
            statement.setLong(2, staleFinalizingBefore);
            statement.setInt(3, batchSize);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    expired.add(new UploadDelete(result.getString("tenant_id"), result.getString("upload_id")));
                }
            }
        } catch (SQLException failure) {
            throw databaseFailure("read expired Media uploads", failure);
        }

        int uploadsDeleted = 0;
        int chunksDeleted = 0;
        for (UploadDelete upload : expired) {
            try (Connection connection = state.connection()) {
                try {
                    connection.setAutoCommit(false);
                    long expiresAt;
                    String status;
                    String expectedSha256;
                    Long finalizationStartedAt;
                    try (PreparedStatement lock = connection.prepareStatement(
                            "SELECT expires_at,status,finalization_started_at,expected_sha256 FROM media_upload_sessions "
                                    + "WHERE tenant_id=? AND upload_id=? FOR UPDATE")) {
                        lock.setString(1, upload.tenantId());
                        lock.setString(2, upload.uploadId());
                        try (ResultSet result = lock.executeQuery()) {
                            if (!result.next()) {
                                connection.commit();
                                continue;
                            }
                            expiresAt = result.getLong("expires_at");
                            status = result.getString("status");
                            expectedSha256 = result.getString("expected_sha256");
                            finalizationStartedAt = result.getObject("finalization_started_at") == null
                                    ? null : result.getLong("finalization_started_at");
                        }
                    }
                    boolean staleFinalization = "FINALIZING".equals(status)
                            && finalizationStartedAt != null
                            && finalizationStartedAt <= staleFinalizingBefore;
                    if (expiresAt > now.toEpochMilli()
                            || ("FINALIZING".equals(status) && !staleFinalization)) {
                        connection.commit();
                        continue;
                    }

                    // The row lock fences append/finalization while chunk objects and their
                    // metadata are removed. Renewal or active finalization that wins first is
                    // rechecked above and leaves all chunk bytes intact.
                    List<String> objectKeys = uploadChunkKeys(connection, upload);
                    String finalizedKey = uploadFinalizedObjectKey(upload, expectedSha256);
                    if (!artifactReferenceExists(connection,
                            "s3://" + state.bucket() + "/" + finalizedKey)) {
                        // A failed/retried upload can leave its private finalized object after
                        // scan or immutable metadata persistence. Delete only this canonical
                        // upload-owned key, and preserve it if any committed artifact references it.
                        deleteObject(finalizedKey);
                    }
                    for (String key : objectKeys) deleteObject(key);
                    int removedChunks;
                    try (PreparedStatement chunks = connection.prepareStatement(
                            "DELETE FROM media_upload_chunks WHERE tenant_id=? AND upload_id=?")) {
                        chunks.setString(1, upload.tenantId());
                        chunks.setString(2, upload.uploadId());
                        removedChunks = chunks.executeUpdate();
                    }
                    int removedUpload;
                    try (PreparedStatement remove = connection.prepareStatement(
                            "DELETE FROM media_upload_sessions WHERE tenant_id=? AND upload_id=? "
                                    + "AND expires_at<=? "
                                    + "AND (status<>'FINALIZING' OR finalization_started_at<=?)")) {
                        remove.setString(1, upload.tenantId());
                        remove.setString(2, upload.uploadId());
                        remove.setLong(3, now.toEpochMilli());
                        remove.setLong(4, staleFinalizingBefore);
                        removedUpload = remove.executeUpdate();
                    }
                    if (removedUpload == 1) {
                        // Successful verifications belong to the artifact, whose lifetime may
                        // exceed the upload. Rejections have no artifact and expire with it.
                        try (PreparedStatement rejected = connection.prepareStatement(
                                "DELETE FROM media_artifact_format_verifications "
                                        + "WHERE tenant_id=? AND upload_id=? AND artifact_id IS NULL")) {
                            rejected.setString(1, upload.tenantId());
                            rejected.setString(2, upload.uploadId());
                            rejected.executeUpdate();
                        }
                    }
                    connection.commit();
                    chunksDeleted += removedChunks;
                    uploadsDeleted += removedUpload;
                } catch (SQLException | RuntimeException failure) {
                    try { connection.rollback(); } catch (SQLException rollbackFailure) { failure.addSuppressed(rollbackFailure); }
                    throw failure;
                }
            } catch (SQLException failure) {
                throw databaseFailure("delete expired Media upload", failure);
            }
        }
        return new UploadPurge(uploadsDeleted, chunksDeleted);
    }

    private List<String> uploadChunkKeys(Connection connection, UploadDelete upload) {
        List<String> keys = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                     "SELECT object_key FROM media_upload_chunks WHERE tenant_id=? AND upload_id=? ORDER BY chunk_index")) {
            statement.setString(1, upload.tenantId());
            statement.setString(2, upload.uploadId());
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) keys.add(result.getString("object_key"));
            }
            return List.copyOf(keys);
        } catch (SQLException failure) {
            throw databaseFailure("read expired Media upload chunks", failure);
        }
    }

    private String uploadFinalizedObjectKey(UploadDelete upload, String sha256) {
        if (upload.uploadId() == null || !UUID.fromString(upload.uploadId()).toString().equals(upload.uploadId())) {
            throw new IllegalStateException("Refusing to delete Media quarantine object for a noncanonical upload ID");
        }
        if (sha256 == null || !sha256.matches("[0-9a-f]{64}")) {
            throw new IllegalStateException("Refusing to delete Media quarantine object without a valid SHA-256");
        }
        return state.key("quarantine/finalized/" + MediaArtifactObjectOwnership.opaque(upload.tenantId())
                + "/" + upload.uploadId() + "/" + sha256);
    }

    private boolean artifactReferenceExists(Connection connection, String objectReference) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM media_artifacts WHERE object_reference=? LIMIT 1")) {
            statement.setString(1, objectReference);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    private int purgeJobs(Instant completedBefore) {
        // Preserve OUTCOME_UNKNOWN rows because their request identity still fences replay.
        List<JobDelete> candidates = new ArrayList<>();
        try (Connection connection = state.connection(); PreparedStatement jobs = connection.prepareStatement(
                "SELECT tenant_id,job_id FROM media_processing_jobs WHERE status IN ('COMPLETED','FAILED','CANCELLED') "
                        + "AND completed_at IS NOT NULL AND completed_at<=?")) {
            jobs.setLong(1, completedBefore.toEpochMilli());
            try (ResultSet rows = jobs.executeQuery()) {
                while (rows.next()) candidates.add(new JobDelete(rows.getString(1), rows.getString(2)));
            }
        } catch (SQLException failure) {
            throw databaseFailure("purge terminal Media jobs", failure);
        }
        int deleted = 0;
        for (JobDelete job : candidates) {
            List<String> derivedRoots = new ArrayList<>();
            try (Connection connection = state.connection(); PreparedStatement lineage = connection.prepareStatement(
                    "SELECT derived_artifact_id FROM media_artifact_lineage WHERE tenant_id=? AND job_id=?")) {
                lineage.setString(1, job.tenantId()); lineage.setString(2, job.jobId());
                try (ResultSet rows = lineage.executeQuery()) {
                    while (rows.next()) derivedRoots.add(rows.getString(1));
                }
            } catch (SQLException failure) {
                throw databaseFailure("read job-derived Media artifacts", failure);
            }
            for (String derived : derivedRoots) purgeArtifactTree(job.tenantId(), derived, Long.MAX_VALUE, false);
            try (Connection connection = state.connection()) {
                connection.setAutoCommit(false);
                try {
                    // A legal-held derived artifact preserves its job/lineage until the hold is released.
                    try (PreparedStatement check = connection.prepareStatement(
                            "SELECT 1 FROM media_artifact_lineage WHERE tenant_id=? AND job_id=?")) {
                        check.setString(1, job.tenantId()); check.setString(2, job.jobId());
                        try (ResultSet row = check.executeQuery()) {
                            if (row.next()) { connection.rollback(); continue; }
                        }
                    }
                    try (PreparedStatement transcripts = connection.prepareStatement(
                            "DELETE FROM media_transcript_revisions WHERE tenant_id=? AND job_id=?");
                         PreparedStatement lineage = connection.prepareStatement(
                                 "DELETE FROM media_artifact_lineage WHERE tenant_id=? AND job_id=?");
                         PreparedStatement outputs = connection.prepareStatement(
                                 "DELETE FROM media_processing_attempt_outputs WHERE tenant_id=? AND job_id=?");
                         PreparedStatement attempts = connection.prepareStatement(
                                 "DELETE FROM media_processing_attempts WHERE tenant_id=? AND job_id=?");
                         PreparedStatement delete = connection.prepareStatement(
                                 "DELETE FROM media_processing_jobs WHERE tenant_id=? AND job_id=? "
                                         + "AND status IN ('COMPLETED','FAILED','CANCELLED') AND completed_at<=?")) {
                        transcripts.setString(1, job.tenantId()); transcripts.setString(2, job.jobId());
                        transcripts.executeUpdate();
                        lineage.setString(1, job.tenantId()); lineage.setString(2, job.jobId());
                        lineage.executeUpdate();
                        outputs.setString(1, job.tenantId()); outputs.setString(2, job.jobId());
                        outputs.executeUpdate();
                        attempts.setString(1, job.tenantId()); attempts.setString(2, job.jobId());
                        attempts.executeUpdate();
                        delete.setString(1, job.tenantId()); delete.setString(2, job.jobId());
                        delete.setLong(3, completedBefore.toEpochMilli()); deleted += delete.executeUpdate();
                    }
                    connection.commit();
                } catch (SQLException failure) {
                    try { connection.rollback(); } catch (SQLException rollbackFailure) { failure.addSuppressed(rollbackFailure); }
                    throw failure;
                }
            } catch (SQLException failure) {
                throw databaseFailure("purge terminal Media job children", failure);
            }
        }
        return deleted;
    }

    private int purgeStreams(Instant closedBefore) {
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "DELETE FROM media_stream_sessions WHERE state IN ('CLOSED','FAILED') "
                             + "AND closed_at IS NOT NULL AND closed_at<=?")) {
            statement.setLong(1, closedBefore.toEpochMilli());
            return statement.executeUpdate();
        } catch (SQLException failure) {
            throw databaseFailure("purge terminal Media stream sessions", failure);
        }
    }

    private void deleteObject(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            // A missing key is not evidence that there are no bytes to remove. In particular,
            // do not let a malformed upload-chunk row fall through to metadata deletion.
            throw new IllegalStateException("Refusing to delete Media object without a valid object key");
        }
        state.s3().deleteObject(DeleteObjectRequest.builder()
                .bucket(state.bucket())
                .key(objectKey)
                .build());
    }

    private String objectKey(String tenantId, String artifactId, String sha256, String objectReference) {
        try {
            return MediaArtifactObjectOwnership.tenantOwnedArtifactKey(objectReference, state.bucket(),
                    state.key("quarantine/finalized/"), state.key("quarantine/derived/"),
                    tenantId, artifactId, sha256);
        } catch (SecurityException unowned) {
            throw new IllegalStateException(unowned.getMessage(), unowned);
        }
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("Media privacy maintenance is closed");
        if (!state.ready()) throw new IllegalStateException("Media privacy maintenance state is unavailable");
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) state.release();
    }

    private static int integer(Map<String, String> environment, String key, int fallback, int min, int max) {
        try {
            int value = Integer.parseInt(environment.getOrDefault(key, Integer.toString(fallback)).trim());
            if (value < min || value > max) throw new IllegalArgumentException(key + " must be between " + min + " and " + max);
            return value;
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException(key + " must be an integer", failure);
        }
    }

    private static Duration durationDays(
            Map<String, String> environment, String key, Duration fallback, int minDays, int maxDays) {
        String raw = environment.get(key);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            int days = Integer.parseInt(raw.trim());
            if (days < minDays || days > maxDays) {
                throw new IllegalArgumentException(key + " must be between " + minDays + " and " + maxDays + " days");
            }
            return Duration.ofDays(days);
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException(key + " must be an integer number of days", failure);
        }
    }

    private static IllegalStateException databaseFailure(String operation, SQLException failure) {
        return new IllegalStateException("Unable to " + operation, failure);
    }

    private record ArtifactDelete(String tenantId, String artifactId) { }
    private record ArtifactNode(
            String artifactId, String objectReference, String objectKey,
            boolean legalHold, long expiresAt, String sha256) { }
    private record JobDelete(String tenantId, String jobId) { }
    private record UploadDelete(String tenantId, String uploadId) { }
    private record UploadPurge(int uploads, int chunks) { }
}
