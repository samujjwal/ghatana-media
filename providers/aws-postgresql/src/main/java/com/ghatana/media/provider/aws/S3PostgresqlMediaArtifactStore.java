package com.ghatana.media.provider.aws;

import tools.jackson.core.type.TypeReference;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaOperationDeadline;
import com.ghatana.media.runtime.MediaRuntimeContracts;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactContentReadReceipt;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.LiveSessionOutputParent;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactLineage;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactScanDecision;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactScanVerdict;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactScanner;
import com.ghatana.media.runtime.MediaRuntimeContracts.ScanAttestationVerifier;
import com.ghatana.media.runtime.MediaRuntimeContracts.QuarantinedArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadBeginResult;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadCompletionResult;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactCompletionResult;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaRecorderCreditRegistration;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.AuthoredTextKind;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Graph;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Track;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadReceipt;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.StagedTranscodePackage;
import com.ghatana.media.runtime.MediaUploadRequestFingerprint;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.ResponseTransformer;
import software.amazon.awssdk.awscore.AwsRequest;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Durable resumable Media artifact store using PostgreSQL metadata and S3 bytes.
 *
 * @doc.type class
 * @doc.purpose Provide S3 Postgresql Media Artifact Store behavior
 * @doc.layer product
 * @doc.pattern Repository
 */
public final class S3PostgresqlMediaArtifactStore implements MediaArtifactStore {
    private static final String CREDIT_UPLOAD_PREFIX = "recorder-credit-output:";
    private static final String CROSS_MODAL_UPLOAD_PREFIX = "mm-result:";
    private static final String ABSOLUTE_EXPIRY_METADATA_KEY = "__mediaRuntimeAbsoluteExpiresAtEpochMillis";
    private static final int MIN_MULTIPART_PART_BYTES = 5 * 1024 * 1024;
    private static final int MAX_MULTIPART_PARTS = 10_000;
    private static final long FINALIZATION_STALE_MILLIS = Duration.ofMinutes(15).toMillis();
    private static final long DEDUP_RETENTION_TOLERANCE_MILLIS = Duration.ofMinutes(1).toMillis();
    private static final String FORMAT_ADMISSION_PREDICATE =
            "AND (EXISTS (SELECT 1 FROM media_artifact_format_verifications verification "
                    + "WHERE verification.tenant_id=media_artifacts.tenant_id "
                    + "AND verification.artifact_id=media_artifacts.artifact_id "
                    + "AND verification.state='SIGNATURE_MATCH') "
                    + "OR EXISTS (SELECT 1 FROM media_artifact_lineage lineage "
                    + "WHERE lineage.tenant_id=media_artifacts.tenant_id "
                    + "AND lineage.derived_artifact_id=media_artifacts.artifact_id "
                    + "AND lineage.derived_version='sha256:' || media_artifacts.sha256 "
                    + "AND lineage.admission_status='CANDIDATE'))";

    private final MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
    private final MediaArtifactScanner scannerOverride;
    private final List<MediaArtifactScanner> discoveredScanners;
    private final ScanAttestationVerifier attestationVerifier;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public S3PostgresqlMediaArtifactStore() { this(null, discoverVerifier()); }

    S3PostgresqlMediaArtifactStore(MediaArtifactScanner scannerOverride) {
        this(scannerOverride, discoverVerifier());
    }

    /** Host-injected signed-release verifier; {@code null} keeps every production-grade release quarantined. */
    S3PostgresqlMediaArtifactStore(MediaArtifactScanner scannerOverride, ScanAttestationVerifier verifier) {
        this.scannerOverride = scannerOverride;
        this.discoveredScanners = scannerOverride == null
                ? ServiceLoader.load(MediaArtifactScanner.class).stream().map(ServiceLoader.Provider::get).toList()
                : List.of();
        this.attestationVerifier = verifier;
    }

    /** At most one host verifier may be published through ServiceLoader; zero or several => none (fail closed). */
    private static ScanAttestationVerifier discoverVerifier() {
        List<ScanAttestationVerifier> found = ServiceLoader.load(ScanAttestationVerifier.class).stream()
                .map(ServiceLoader.Provider::get).toList();
        return found.size() == 1 ? found.getFirst() : null;
    }

    /**
     * MED-06 release gate. A production-eligible store or scanner admits only a signed, verifier-affirmed
     * CLEAN decision; an absent verifier or unsigned decision stays quarantined. Only the explicitly
     * non-production development scanner in a non-production store keeps the legacy identity check.
     */
    private boolean releaseAdmitted(
            ArtifactScanDecision decision, QuarantinedArtifact artifact, boolean scannerProductionEligible) {
        return releaseAdmitted(decision, artifact, Instant.now(),
                state.productionEligible() || scannerProductionEligible, attestationVerifier);
    }

    static boolean releaseAdmitted(
            ArtifactScanDecision decision, QuarantinedArtifact artifact, Instant now,
            boolean signedReleaseRequired, ScanAttestationVerifier verifier) {
        if (decision == null) return false;
        if (signedReleaseRequired) {
            return ArtifactScanDecision.admitsSignedRelease(decision, artifact, now, verifier)
                    || (decision.verdict() != ArtifactScanVerdict.CLEAN && decision.matches(artifact, now));
        }
        return decision.matches(artifact, now);
    }

    @Override public String storeId() { return "s3-postgresql"; }
    @Override public boolean supportsAtomicUploadStartedLifecycleEvent() { return true; }
    @Override public boolean supportsAtomicArtifactCompletedLifecycleEvent() { return true; }

    @Override
    public UploadSession begin(UploadRequest request, String idempotencyKey) {
        return beginWithDisposition(request, idempotencyKey).session();
    }

    @Override
    public UploadSession begin(UploadRequest request, String idempotencyKey, String workspaceId) {
        rejectReservedOwnerUpload(idempotencyKey);
        return beginInternal(request, idempotencyKey, null, null, false, workspaceId).session();
    }

    @Override
    public UploadBeginResult beginWithDisposition(UploadRequest request, String idempotencyKey) {
        rejectReservedOwnerUpload(idempotencyKey);
        return beginInternal(request, idempotencyKey, null, null, false, null);
    }

    @Override
    public UploadBeginResult beginWithLifecycleIntent(
            UploadRequest request, String idempotencyKey, String eventClassification,
            String originCorrelationId) {
        return beginWithLifecycleIntent(request, idempotencyKey, eventClassification, originCorrelationId, null);
    }

    @Override
    public UploadBeginResult beginWithLifecycleIntent(
            UploadRequest request, String idempotencyKey, String eventClassification,
            String originCorrelationId, String workspaceId) {
        rejectReservedOwnerUpload(idempotencyKey);
        validateUploadLifecycle(eventClassification, originCorrelationId);
        return beginInternal(request, idempotencyKey, eventClassification, originCorrelationId.trim(), false,
                workspaceId);
    }

    @Override
    public UploadBeginResult beginWithLifecycleIntent(UploadRequest request, String idempotencyKey,
            String eventClassification, String originCorrelationId, String workspaceId,
            MediaOperationDeadline deadline) {
        rejectReservedOwnerUpload(idempotencyKey);
        validateUploadLifecycle(eventClassification, originCorrelationId);
        deadline.requireRemainingNanos();
        return beginInternal(request, idempotencyKey, eventClassification, originCorrelationId.trim(), false,
                workspaceId, deadline);
    }

    @Override
    public UploadBeginResult beginDeliveryPackage(
            UploadRequest request, String idempotencyKey, String eventClassification, String originCorrelationId) {
        return beginDeliveryPackage(request, idempotencyKey, eventClassification, originCorrelationId, null);
    }

    @Override
    public UploadBeginResult beginDeliveryPackage(
            UploadRequest request, String idempotencyKey, String eventClassification, String originCorrelationId,
            String workspaceId) {
        validateUploadLifecycle(eventClassification, originCorrelationId);
        if (request.absoluteExpiresAt() == null || idempotencyKey == null
                || !idempotencyKey.matches("transcode-output:[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Exact delivery package idempotency and expiry are required");
        }
        return beginInternal(request, idempotencyKey, eventClassification, originCorrelationId.trim(), true,
                workspaceId);
    }

    @Override
    public UploadBeginResult beginCrossModalResult(UploadRequest request, String idempotencyKey,
            String eventClassification, String originCorrelationId, String workspaceId, ProviderAttemptContext attempt) {
        validateUploadLifecycle(eventClassification, originCorrelationId);
        validateCrossModalBinding(request.tenantId(), request.contentType(), request.metadata(),
                idempotencyKey, workspaceId, attempt);
        if (!"cross-modal-result.json".equals(request.fileName())) {
            throw new SecurityException("Cross-modal result file name does not match its dispatch");
        }
        return beginInternal(request, idempotencyKey, eventClassification, originCorrelationId.trim(), false, workspaceId);
    }

    private static void validateCrossModalBinding(String tenantId, String contentType, Map<String, Object> metadata,
            String key, String workspaceId, ProviderAttemptContext attempt) {
        if (attempt == null || !attempt.tenantId().equals(tenantId) || workspaceId == null || workspaceId.isBlank()
                || attempt.providerOperationId().isBlank() || attempt.providerReceiptId().isBlank()
                || !(CROSS_MODAL_UPLOAD_PREFIX + sha256((attempt.jobId() + "\u0000" + attempt.requestFingerprint())
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8))).equals(key)
                || !"application/json".equals(contentType) || !"multimodal-result".equals(metadata.get("purpose"))
                || !"media.multimodal.result-content.cross-modal.v1".equals(metadata.get("contentSchemaRef"))
                || !attempt.jobId().equals(metadata.get("parentJobId"))
                || !attempt.requestFingerprint().equals(metadata.get("attemptRequestFingerprint"))
                || !(metadata.get("requestFingerprint") instanceof String fingerprint && fingerprint.matches("sha256:[0-9a-f]{64}"))
                || !(metadata.get("sourceRef") instanceof String source && !source.isBlank())
                || !(metadata.get("specDigest") instanceof String digest && !digest.isBlank())
                || !(metadata.get("requestedDimensions") instanceof List<?> dimensions && !dimensions.isEmpty())) {
            throw new SecurityException("Cross-modal result does not match its exact dispatch");
        }
    }

    @Override
    public boolean abortDeliveryPackage(
            String tenantId, String principalId, String uploadId, String attemptId) {
        ensureOpen();
        require(tenantId, "tenantId");
        require(principalId, "principalId");
        require(uploadId, "uploadId");
        if (attemptId == null || !attemptId.matches("media-attempt-v1:[a-f0-9]{64}")) return false;
        String idempotencyKey = "transcode-output:" + sha256(
                attemptId.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        List<ChunkRow> stagedChunks;
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                UploadRow current = lockUpload(connection, tenantId, uploadId);
                if (!matchesDeliveryPackageAttempt(current, principalId, idempotencyKey, attemptId)
                        || current.artifactId() != null) {
                    connection.commit();
                    return false;
                }
                if (current.status() == UploadStatus.OPEN) {
                    try (PreparedStatement abort = connection.prepareStatement(
                            "UPDATE media_upload_sessions SET status='ABORTED',finalization_token=NULL,"
                                    + "finalization_started_at=NULL,updated_at=? WHERE tenant_id=? AND upload_id=? "
                                    + "AND principal_id=? AND idempotency_key=? AND delivery_package_registration=TRUE "
                                    + "AND artifact_id IS NULL AND status='OPEN'")) {
                        abort.setLong(1, System.currentTimeMillis());
                        abort.setString(2, tenantId);
                        abort.setString(3, uploadId);
                        abort.setString(4, principalId);
                        abort.setString(5, idempotencyKey);
                        if (abort.executeUpdate() != 1) {
                            throw new IllegalStateException("Exact delivery upload changed before abort");
                        }
                    }
                } else if (current.status() != UploadStatus.ABORTED) {
                    connection.commit();
                    return false;
                }
                stagedChunks = chunks(connection, tenantId, uploadId);
                connection.commit();
            } catch (SQLException | RuntimeException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("abort staged Media delivery package", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open staged Media delivery abort", failure);
        }

        // The committed ABORTED state fences new append and finalization calls. Keep the exact
        // chunk manifest until object deletion succeeds so an idempotent retry can finish cleanup.
        for (ChunkRow chunk : stagedChunks) {
            state.s3().deleteObject(DeleteObjectRequest.builder().bucket(state.bucket())
                    .key(chunk.objectKey()).build());
        }
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                UploadRow current = lockUpload(connection, tenantId, uploadId);
                if (matchesDeliveryPackageAttempt(current, principalId, idempotencyKey, attemptId)
                        && current.status() == UploadStatus.ABORTED) {
                    try (PreparedStatement remove = connection.prepareStatement(
                            "DELETE FROM media_upload_chunks WHERE tenant_id=? AND upload_id=?")) {
                        remove.setString(1, tenantId);
                        remove.setString(2, uploadId);
                        remove.executeUpdate();
                    }
                }
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("finish staged Media delivery abort", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open staged Media delivery cleanup", failure);
        }
    }

    @Override
    public UploadSession beginReconciledDeliveryPackage(UploadRequest request, String attemptId) {
        return beginReconciledDeliveryPackage(request, attemptId, null);
    }

    @Override
    public UploadSession beginReconciledDeliveryPackage(UploadRequest request, String attemptId, String workspaceId) {
        if (attemptId == null || !attemptId.matches("media-attempt-v1:[a-f0-9]{64}")
                || !attemptId.equals(request.metadata().get("attemptId"))
                || !"TRANSCODE".equals(request.metadata().get("derivation"))
                || request.absoluteExpiresAt() == null) {
            throw new IllegalArgumentException("Exact reconciled delivery package identity and expiry are required");
        }
        String key = "reconciliation-output:" + attemptId.substring("media-attempt-v1:".length());
        return beginInternal(request, key, null, null, true, workspaceId).session();
    }

    @Override
    public StagedTranscodePackage stageReconciledDeliveryPackage(
            String tenantId, String principalId, String uploadId) {
        try (Connection connection = state.connection()) {
            UploadRow row = readUpload(connection, tenantId, uploadId, false);
            if (row == null || !principalId.equals(row.principalId()) || !isReconciliationUpload(row)) {
                throw new IllegalArgumentException("Reconciliation upload is unavailable");
            }
            if (row.status() == UploadStatus.COMPLETED) {
                throw new IllegalStateException("Completed reconciliation must be resolved through its receipt");
            }
        } catch (SQLException failure) {
            throw databaseFailure("read reconciled delivery package upload", failure);
        }
        List<StagedArtifact> staged = new ArrayList<>(1);
        completeInternal(tenantId, principalId, uploadId, null, staged);
        if (staged.size() != 1) {
            throw new IllegalStateException("Reconciliation must resolve one exact private staged output");
        }
        return staged.getFirst();
    }

    MediaArtifact registerReconciledDeliveryPackage(Connection connection, StagedArtifact staged) throws SQLException {
        if (connection.getAutoCommit() || !isReconciliationUpload(staged.claim().row())) {
            throw new IllegalArgumentException("Reconciled delivery registration requires its owning transaction and upload");
        }
        var registered = persistArtifact(connection, staged.claim(), staged.finalKey(), staged.size(),
                staged.digest(), staged.scan(), staged.verification(), null);
        if (!registered.inserted()) {
            throw new IllegalStateException("Reconciliation must register its exact attempt-scoped artifact");
        }
        return registered.artifact();
    }

    private static boolean isReconciliationUpload(UploadRow row) {
        return row.deliveryPackage() && row.idempotencyKey() != null
                && row.idempotencyKey().matches("reconciliation-output:[a-f0-9]{64}");
    }

    private static boolean matchesDeliveryPackageAttempt(
            UploadRow row, String principalId, String idempotencyKey, String attemptId) {
        return row != null && row.deliveryPackage() && row.principalId().equals(principalId)
                && idempotencyKey.equals(row.idempotencyKey())
                && attemptId.equals(row.metadata().get("attemptId"));
    }

    @Override
    public UploadBeginResult beginLiveSessionOutput(
            UploadRequest request, String idempotencyKey, String eventClassification, String originCorrelationId) {
        return beginLiveSessionOutput(request, idempotencyKey, eventClassification, originCorrelationId, (String) null);
    }

    @Override
    public UploadBeginResult beginLiveSessionOutput(
            UploadRequest request, String idempotencyKey, String eventClassification, String originCorrelationId,
            String workspaceId) {
        var metadata = request.metadata();
        if (!(metadata.get("sessionId") instanceof String sessionId) || !sessionId.matches("ls-[0-9a-f]{24}")
                || !"INTERNAL".equals(eventClassification) || !"INTERNAL".equals(request.classification())
                || !"live-session-output".equals(metadata.get("purpose"))
                || !"media.dev.live-session.v1".equals(metadata.get("liveSessionSchema"))
                || !"DEV_ONLY".equals(metadata.get("scope"))
                || !(metadata.get("consentArtifactId") instanceof String artifactId) || artifactId.isBlank()
                || !(metadata.get("consentArtifactVersionId") instanceof String versionId) || versionId.isBlank()
                || !(metadata.get("consentScope") instanceof String scope) || scope.isBlank()
                || !(metadata.get("consentAttestationIds") instanceof List<?> ids) || ids.isEmpty()) {
            throw new IllegalArgumentException("Exact DEV live-session output metadata is required");
        }
        boolean wav = ("dev-live:" + sessionId + ":wav").equals(idempotencyKey)
                && "LIVE_SESSION_WAV".equals(metadata.get("kind")) && "audio/wav".equals(request.contentType());
        boolean index = ("dev-live:" + sessionId + ":index").equals(idempotencyKey)
                && "LIVE_SESSION_PTS_INDEX".equals(metadata.get("kind")) && "application/json".equals(request.contentType())
                && metadata.get("wavSha256") instanceof String wavSha256 && wavSha256.matches("[0-9a-f]{64}");
        if (!wav && !index) {
            throw new IllegalArgumentException("Live-session output role, key, and media type must match");
        }
        validateUploadLifecycle(eventClassification, originCorrelationId);
        String ownerWorkspace = liveSessionWorkspace(request.tenantId(), request.principalId(), sessionId, workspaceId);
        return beginInternal(request, idempotencyKey, eventClassification, originCorrelationId.trim(), false,
                ownerWorkspace);
    }

    @Override
    public UploadBeginResult beginLiveSessionOutput(
            UploadRequest request, String idempotencyKey, String eventClassification, String originCorrelationId,
            LiveSessionOutputParent parent) {
        if (parent == null || !parent.tenantId().equals(request.tenantId())
                || !parent.principalId().equals(request.principalId())) {
            throw new SecurityException("Live-session output parent owner does not match the upload request");
        }
        var metadata = request.metadata();
        if (!parent.sessionId().equals(metadata.get("sessionId"))
                || !parent.consentArtifactId().equals(metadata.get("consentArtifactId"))
                || !parent.consentArtifactVersionId().equals(metadata.get("consentArtifactVersionId"))
                || !parent.consentSha256().equals(metadata.get("consentSha256"))
                || !parent.consentScope().equals(metadata.get("consentScope"))) {
            throw new SecurityException("Live-session output metadata does not match its exact parent capability");
        }
        requireExactConsentWorkspace(parent);
        validateLiveSessionOutputMetadata(request, idempotencyKey, eventClassification, originCorrelationId,
                parent.sessionId());
        if (!parent.sessionId().equals(originCorrelationId)) {
            throw new IllegalArgumentException("Live-session output correlation must match its exact parent session");
        }
        return beginInternal(request, idempotencyKey, eventClassification, originCorrelationId.trim(), false,
                parent.workspaceId());
    }

    private void validateLiveSessionOutputMetadata(UploadRequest request, String idempotencyKey,
            String eventClassification, String originCorrelationId, String expectedSessionId) {
        var metadata = request.metadata();
        if (!(metadata.get("sessionId") instanceof String sessionId) || !expectedSessionId.equals(sessionId)
                || !sessionId.matches("ls-[0-9a-f]{24}")
                || !(metadata.get("consentArtifactId") instanceof String artifactId) || artifactId.isBlank()
                || !(metadata.get("consentArtifactVersionId") instanceof String versionId) || versionId.isBlank()
                || !(metadata.get("consentSha256") instanceof String sha256) || !sha256.matches("[0-9a-f]{64}")
                || !(metadata.get("consentScope") instanceof String scope) || scope.isBlank()
                || !(metadata.get("consentAttestationIds") instanceof List<?> ids) || ids.isEmpty()
                || !"INTERNAL".equals(eventClassification) || !"INTERNAL".equals(request.classification())
                || !"live-session-output".equals(metadata.get("purpose"))
                || !"media.dev.live-session.v1".equals(metadata.get("liveSessionSchema"))
                || !"DEV_ONLY".equals(metadata.get("scope"))) {
            throw new IllegalArgumentException("Exact DEV live-session output metadata is required");
        }
        boolean wav = ("dev-live:" + sessionId + ":wav").equals(idempotencyKey)
                && "LIVE_SESSION_WAV".equals(metadata.get("kind")) && "audio/wav".equals(request.contentType());
        boolean index = ("dev-live:" + sessionId + ":index").equals(idempotencyKey)
                && "LIVE_SESSION_PTS_INDEX".equals(metadata.get("kind")) && "application/json".equals(request.contentType())
                && metadata.get("wavSha256") instanceof String wavSha256 && wavSha256.matches("[0-9a-f]{64}");
        if (!wav && !index) throw new IllegalArgumentException("Live-session output role, key, and media type must match");
        validateUploadLifecycle(eventClassification, originCorrelationId);
    }

    private String liveSessionWorkspace(String tenantId, String principalId, String sessionId, String suppliedWorkspaceId) {
        try (Connection connection = state.connection();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT principal_id,workspace_id FROM media_stream_sessions WHERE tenant_id=? AND session_id=?")) {
            query.setString(1, tenantId);
            query.setString(2, sessionId);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) throw new IllegalArgumentException("Live-session output parent is unavailable");
                String persistedPrincipal = row.getString(1);
                String persisted = row.getString(2);
                if (row.next() || !principalId.equals(persistedPrincipal)
                        || !java.util.Objects.equals(persisted, suppliedWorkspaceId)) {
                    throw new IllegalArgumentException("Live-session output workspace does not match its parent owner");
                }
                return persisted;
            }
        } catch (SQLException failure) {
            throw databaseFailure("read live-session output parent workspace", failure);
        }
    }

    private void requireExactConsentWorkspace(LiveSessionOutputParent parent) {
        try (Connection connection = state.connection();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT workspace_id FROM media_artifacts WHERE tenant_id=? AND principal_id=? AND artifact_id=? "
                             + "AND version_id=? AND sha256=?")) {
            query.setString(1, parent.tenantId());
            query.setString(2, parent.principalId());
            query.setString(3, parent.consentArtifactId());
            query.setString(4, parent.consentArtifactVersionId());
            query.setString(5, parent.consentSha256());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) {
                    throw new SecurityException("Exact live-session consent source owner is unavailable");
                }
                String persistedWorkspace = row.getString(1);
                if (row.next() || !java.util.Objects.equals(persistedWorkspace, parent.workspaceId())) {
                    throw new SecurityException("Live-session parent workspace does not match its exact consent source");
                }
            }
        } catch (SQLException failure) {
            throw databaseFailure("read exact live-session consent source workspace", failure);
        }
    }

    private static void rejectReservedOwnerUpload(String key) {
        if (key != null && key.strip().startsWith(CROSS_MODAL_UPLOAD_PREFIX)) {
            throw new SecurityException("Cross-modal result upload is private to the dispatched parent");
        }
        if (key != null && key.strip().startsWith(CREDIT_UPLOAD_PREFIX)) {
            throw new SecurityException("Recorder credit upload is private to the artifact owner");
        }
        if (key != null && key.strip().startsWith("dev-live:")) {
            throw new SecurityException("Live-session output upload is private to the artifact owner");
        }
        if (key != null && key.strip().startsWith("reconciliation-output:")) {
            throw new SecurityException("Reconciled delivery output is private to the artifact owner");
        }
    }

    private static void validateUploadLifecycle(String eventClassification, String originCorrelationId) {
        if (!java.util.Set.of("INTERNAL", "CONFIDENTIAL", "RESTRICTED").contains(eventClassification)) {
            throw new IllegalArgumentException("eventClassification is not admitted by the Media event contract");
        }
        if (originCorrelationId == null || originCorrelationId.isBlank() || originCorrelationId.length() > 255
                || originCorrelationId.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("upload-started origin correlation must be bounded and nonblank");
        }
    }

    private UploadBeginResult beginInternal(
            UploadRequest request, String idempotencyKey, String eventClassification, String originCorrelationId,
            boolean deliveryPackage, String workspaceId) {
        return beginInternal(request, idempotencyKey, eventClassification, originCorrelationId,
                deliveryPackage, workspaceId, null);
    }

    private UploadBeginResult beginInternal(
            UploadRequest request, String idempotencyKey, String eventClassification, String originCorrelationId,
            boolean deliveryPackage, String workspaceId, MediaOperationDeadline deadline) {
        ensureOpen();
        java.util.Objects.requireNonNull(request, "request");
        require(idempotencyKey, "Idempotency-Key");
        if (idempotencyKey.length() > 255) throw new IllegalArgumentException("Idempotency-Key must not exceed 255 characters");
        UploadRequest canonicalRequest = new UploadRequest(
                request.tenantId(), request.principalId(), safeFileName(request.fileName()), request.contentType(),
                request.expectedSizeBytes(), request.expectedSha256(), request.classification(), request.retention(),
                request.metadata(), request.absoluteExpiresAt());
        String fingerprint = MediaUploadRequestFingerprint.compute(canonicalRequest);
        if (request.expectedSizeBytes() > MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES) {
            throw new IllegalArgumentException("Upload exceeds the Media artifact size limit");
        }
        String uploadId = UUID.randomUUID().toString();
        try (Connection connection = deadline == null ? state.connection() : state.connection(deadline)) {
            connection.setAutoCommit(false);
            try {
                UploadRow existing = readUploadByIdempotencyKey(
                        connection, request.tenantId(), request.principalId(), idempotencyKey, true);
                if (existing != null) {
                    verifyUploadReplay(connection, existing, fingerprint, deliveryPackage, workspaceId);
                    connection.commit();
                    return new UploadBeginResult(existing.session(), false);
                }
                Instant now = eventClassification == null
                        ? Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
                        : currentDatabaseTime(connection);
                Instant expiresAt = request.absoluteExpiresAt() == null
                        ? now.plus(Duration.ofHours(1)) : request.absoluteExpiresAt();
                if (!expiresAt.isAfter(now)) {
                    throw new IllegalArgumentException("absolute upload expiry must be in the future");
                }
                Map<String, Object> persistedMetadata = persistedUploadMetadata(request);
                try (PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO media_upload_sessions "
                                + "(tenant_id,upload_id,principal_id,file_name,content_type,expected_size_bytes,expected_sha256,"
                                + "classification,retention_millis,created_at,expires_at,bytes_received,next_chunk_index,"
                                + "status,metadata_json,artifact_id,updated_at,finalization_token,finalization_started_at,"
                                + "idempotency_key,request_fingerprint,delivery_package_registration,workspace_id) "
                                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                    statement.setString(1, request.tenantId());
                    statement.setString(2, uploadId);
                    statement.setString(3, request.principalId());
                    statement.setString(4, safeFileName(request.fileName()));
                    statement.setString(5, request.contentType());
                    statement.setLong(6, request.expectedSizeBytes());
                    statement.setString(7, request.expectedSha256());
                    statement.setString(8, request.classification());
                    statement.setLong(9, request.retention().toMillis());
                    statement.setLong(10, now.toEpochMilli());
                    statement.setLong(11, expiresAt.toEpochMilli());
                    statement.setLong(12, 0L);
                    statement.setInt(13, 0);
                    statement.setString(14, UploadStatus.OPEN.name());
                    statement.setString(15, json(persistedMetadata));
                    statement.setNull(16, java.sql.Types.VARCHAR);
                    statement.setLong(17, now.toEpochMilli());
                    statement.setNull(18, java.sql.Types.VARCHAR);
                    statement.setNull(19, java.sql.Types.BIGINT);
                    statement.setString(20, idempotencyKey);
                    statement.setString(21, fingerprint);
                    statement.setBoolean(22, deliveryPackage);
                    statement.setString(23, workspaceId);
                    statement.executeUpdate();
                }
                UploadRow persisted = readUpload(connection, request.tenantId(), uploadId, false);
                if (persisted == null) throw new SQLException("inserted Media upload is missing its persisted row");
                if (eventClassification != null) {
                    UploadSession session = persisted.session();
                    MediaLifecycleEventIntent intent = new MediaLifecycleEventIntent(
                            "media:media.upload.started:" + session.uploadId() + ":1",
                            "media.upload.started", MediaLifecycleEventIntent.EVENT_VERSION,
                            request.tenantId(), session.principalId(), originCorrelationId, "",
                            "upload", session.uploadId(), 1L,
                            session.createdAt(), eventClassification, Map.of(
                                    "uploadId", session.uploadId(),
                                    "expectedByteLength", session.expectedSizeBytes()));
                    PostgresqlMediaLifecycleOutboxWriter.insertIntent(
                            connection, state.mapper(), intent, state.lifecycleIdentifierRedactor(), workspaceId);
                }
                connection.commit();
                return new UploadBeginResult(persisted.session(), true);
            } catch (SQLException | RuntimeException failure) {
                rollback(connection, failure);
                if (failure instanceof SQLException sql && duplicateKey(sql)) {
                    return new UploadBeginResult(
                            findConcurrentUploadReplay(
                                    request, idempotencyKey, fingerprint, deliveryPackage, workspaceId, sql,
                                    deadline), false);
                }
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("begin Media upload", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open Media upload transaction", failure);
        }
    }

    static Instant currentDatabaseTime(Connection connection) throws SQLException {
        if (connection.getMetaData().getDatabaseProductName().toLowerCase(java.util.Locale.ROOT)
                .contains("postgresql")) {
            try (PreparedStatement statement = connection.prepareStatement("SELECT clock_timestamp()");
                 ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new SQLException("PostgreSQL clock query returned no row");
                return result.getTimestamp(1).toInstant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            }
        }
        return Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
    }

    private UploadSession findConcurrentUploadReplay(
            UploadRequest request, String idempotencyKey, String fingerprint, boolean deliveryPackage,
            String workspaceId,
            SQLException conflict, MediaOperationDeadline deadline) {
        if (deadline != null) deadline.requireRemainingNanos();
        try (Connection connection = deadline == null ? state.connection() : state.connection(deadline)) {
            connection.setAutoCommit(false);
            UploadRow existing = readUploadByIdempotencyKey(
                    connection, request.tenantId(), request.principalId(), idempotencyKey, true);
            if (existing == null) throw conflict;
            verifyUploadReplay(connection, existing, fingerprint, deliveryPackage, workspaceId);
            if (deadline != null) deadline.requireRemainingNanos();
            connection.commit();
            return existing.session();
        } catch (SQLException failure) {
            if (deadline != null) deadline.requireRemainingNanos();
            if (failure != conflict) failure.addSuppressed(conflict);
            throw databaseFailure("resolve concurrent Media upload replay", failure);
        }
    }

    private static void verifyUploadReplay(Connection connection, UploadRow existing, String fingerprint,
                                           boolean deliveryPackage, String workspaceId) throws SQLException {
        if (existing.requestFingerprint() == null || existing.requestFingerprint().isBlank()) {
            throw new IllegalStateException("Legacy Media upload idempotency state has no request fingerprint");
        }
        if (!existing.requestFingerprint().equals(fingerprint)) {
            throw new IllegalArgumentException("Idempotency-Key was already used with a different upload request");
        }
        if (!java.util.Objects.equals(existing.workspaceId(), workspaceId)) {
            throw new IllegalArgumentException("upload replay workspace does not match immutable source owner");
        }
        if (existing.deliveryPackage() == deliveryPackage) return;
        if (!deliveryPackage || absoluteExpiry(existing.metadata()) == null) {
            throw new IllegalArgumentException("Idempotency-Key was already used in a different registration scope");
        }
        // Pre-migration delivery registrations have the old exact fingerprint and internal fixed expiry.
        // Completed uploads retain their original artifact and object. An uncompleted upload can resume
        // with its own registration scope because the locked row still has no artifact identity.
        if (existing.status() == UploadStatus.OPEN && existing.artifactId() == null
                && existing.finalizationToken() == null) {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE media_upload_sessions SET delivery_package_registration=TRUE "
                            + "WHERE tenant_id=? AND upload_id=?")) {
                update.setString(1, existing.tenantId());
                update.setString(2, existing.uploadId());
                update.executeUpdate();
            }
        }
    }

    @Override
    public UploadSession append(String tenantId, String principalId, String uploadId, int chunkIndex, byte[] bytes) {
        return append(tenantId, principalId, uploadId, chunkIndex, bytes,
                MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES);
    }

    @Override
    public UploadSession append(
            String tenantId, String principalId, String uploadId, int chunkIndex, byte[] bytes,
            long maximumArtifactBytes) {
        return append(tenantId, principalId, uploadId, chunkIndex, bytes, maximumArtifactBytes, null);
    }

    @Override
    public UploadSession append(String tenantId, String principalId, String uploadId, int chunkIndex,
            byte[] bytes, long maximumArtifactBytes, MediaOperationDeadline deadline) {
        if (deadline != null) deadline.requireRemainingNanos();
        ensureOpen();
        require(tenantId, "tenantId");
        require(principalId, "principalId");
        require(uploadId, "uploadId");
        if (maximumArtifactBytes < 1
                || maximumArtifactBytes > MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES) {
            throw new IllegalArgumentException("maximumArtifactBytes is outside the Media service limit");
        }
        if (chunkIndex < 0) throw new IllegalArgumentException("chunkIndex must not be negative");
        if (bytes == null || bytes.length == 0) throw new IllegalArgumentException("chunk bytes are required");
        byte[] chunkBytes = snapshotChunk(bytes);
        String digest = sha256(chunkBytes);
        String objectKey = chunkKey(tenantId, uploadId, chunkIndex);
        // S3 may persist the object and lose the response. Treat the write as potentially
        // durable from the moment it is dispatched so a failed acknowledgement still triggers
        // PostgreSQL reconciliation and exact-key orphan cleanup.
        boolean objectWriteAttempted = false;

        try (Connection connection = deadline == null ? state.connection() : state.connection(deadline)) {
            connection.setAutoCommit(false);
            try {
                UploadRow current = lockUpload(connection, tenantId, uploadId);
                if (current == null || !current.principalId().equals(principalId)) {
                    throw new IllegalArgumentException("Open upload session not found");
                }
                if (current.status() != UploadStatus.OPEN) {
                    throw new IllegalStateException("Upload session is not open");
                }
                if (current.expectedSizeBytes() > maximumArtifactBytes) {
                    throw new IllegalArgumentException("Media artifact exceeds MEDIA_MAX_ARTIFACT_BYTES");
                }
                if (current.expiresAt() <= System.currentTimeMillis()) {
                    markStatus(connection, tenantId, uploadId, UploadStatus.EXPIRED);
                    connection.commit();
                    throw new IllegalStateException("Upload session expired");
                }
                ChunkRow existing = chunk(connection, tenantId, uploadId, chunkIndex);
                if (existing != null) {
                    if (existing.sizeBytes() != chunkBytes.length || !existing.sha256().equals(digest)) {
                        throw new IllegalStateException("Upload chunk index already exists with different content");
                    }
                    if (!objectKey.equals(existing.objectKey())
                            || !checkpointCoversChunk(current, chunkIndex, existing.sizeBytes())) {
                        throw new IllegalStateException("Stored upload checkpoint does not cover the exact chunk");
                    }
                    connection.commit();
                    return current.session();
                }
                if (chunkIndex != current.nextChunkIndex()) {
                    throw new IllegalArgumentException("Expected chunk index " + current.nextChunkIndex());
                }
                long total = Math.addExact(current.bytesReceived(), chunkBytes.length);
                if (total > current.expectedSizeBytes()) {
                    throw new IllegalArgumentException("Upload exceeds expected size");
                }

                objectWriteAttempted = true;
                PutObjectRequest put = PutObjectRequest.builder()
                                .bucket(state.bucket())
                                .key(objectKey)
                                .contentLength((long) chunkBytes.length)
                                .serverSideEncryption(ServerSideEncryption.AES256)
                                .metadata(Map.of("sha256", digest))
                                .build();
                state.s3().putObject(deadline == null ? put : withDeadline(put, deadline),
                        RequestBody.fromBytes(chunkBytes));
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO media_upload_chunks "
                                + "(tenant_id,upload_id,chunk_index,object_key,size_bytes,sha256,created_at) "
                                + "VALUES (?,?,?,?,?,?,?)")) {
                    insert.setString(1, tenantId);
                    insert.setString(2, uploadId);
                    insert.setInt(3, chunkIndex);
                    insert.setString(4, objectKey);
                    insert.setLong(5, chunkBytes.length);
                    insert.setString(6, digest);
                    insert.setLong(7, System.currentTimeMillis());
                    insert.executeUpdate();
                }
                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE media_upload_sessions SET bytes_received=?,next_chunk_index=?,updated_at=? "
                                + "WHERE tenant_id=? AND upload_id=? AND status='OPEN'")) {
                    update.setLong(1, total);
                    update.setInt(2, chunkIndex + 1);
                    update.setLong(3, System.currentTimeMillis());
                    update.setString(4, tenantId);
                    update.setString(5, uploadId);
                    if (update.executeUpdate() != 1) {
                        throw new IllegalStateException("Media upload changed concurrently");
                    }
                }
                connection.commit();
                return current.withProgress(total, chunkIndex + 1).session();
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (objectWriteAttempted) {
                    Optional<UploadSession> reconciled = reconcileFailedChunkWrite(
                            tenantId, uploadId, chunkIndex, objectKey, chunkBytes.length, digest, failure, deadline);
                    if (reconciled.isPresent()) return reconciled.orElseThrow();
                }
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("append Media upload chunk", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open Media upload transaction", failure);
        }
    }

    static byte[] snapshotChunk(byte[] bytes) {
        return bytes.clone();
    }

    @Override
    public MediaArtifact complete(String tenantId, String principalId, String uploadId) {
        return completeWithDisposition(tenantId, principalId, uploadId).artifact();
    }

    @Override
    public UploadCompletionResult completeWithDisposition(String tenantId, String principalId, String uploadId) {
        ArtifactCompletionResult completion = completeInternal(tenantId, principalId, uploadId, null);
        return new UploadCompletionResult(completion.artifact(), completion.completedNow());
    }

    @Override
    public UploadCompletionResult completeWithDisposition(String tenantId, String principalId, String uploadId,
            MediaOperationDeadline deadline) {
        ArtifactCompletionResult completion = completeInternal(tenantId, principalId, uploadId, null, null, deadline);
        return new UploadCompletionResult(completion.artifact(), completion.completedNow());
    }

    @Override
    public ArtifactCompletionResult completeWithLifecycleIntent(
            String tenantId, String principalId, String uploadId, String eventClassification) {
        if (!java.util.Set.of("INTERNAL", "CONFIDENTIAL", "RESTRICTED").contains(eventClassification)) {
            throw new IllegalArgumentException("eventClassification is not admitted by the Media event contract");
        }
        return completeInternal(tenantId, principalId, uploadId, eventClassification);
    }

    @Override
    public ArtifactCompletionResult completeWithLifecycleIntent(String tenantId, String principalId, String uploadId,
            String eventClassification, MediaOperationDeadline deadline) {
        if (!java.util.Set.of("INTERNAL", "CONFIDENTIAL", "RESTRICTED").contains(eventClassification)) {
            throw new IllegalArgumentException("eventClassification is not admitted by the Media event contract");
        }
        return completeInternal(tenantId, principalId, uploadId, eventClassification, null, deadline);
    }

    @Override
    public ArtifactCompletionResult completeCrossModalResult(String tenantId, String principalId, String uploadId,
            String eventClassification, String workspaceId, ProviderAttemptContext attempt) {
        if (!java.util.Set.of("INTERNAL", "CONFIDENTIAL", "RESTRICTED").contains(eventClassification)
                || attempt == null || workspaceId == null || workspaceId.isBlank()) {
            throw new SecurityException("Exact cross-modal completion authority is required");
        }
        return completeInternal(tenantId, principalId, uploadId, eventClassification, null, null, attempt, workspaceId);
    }

    @Override
    public List<MediaArtifact> completeLiveSessionOutputs(
            String principalId, String sessionId, String wavUploadId, String indexUploadId,
            com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest consent, List<String> attestationIds) {
        return completeLiveSessionOutputsInternal(principalId, sessionId, wavUploadId, indexUploadId,
                consent, attestationIds, null);
    }

    @Override
    public List<MediaArtifact> completeLiveSessionOutputs(
            LiveSessionOutputParent parent, String wavUploadId, String indexUploadId,
            com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest consent, List<String> attestationIds) {
        if (parent == null || !parent.tenantId().equals(consent.tenantId())
                || !parent.consentArtifactId().equals(consent.artifactId())
                || !parent.consentArtifactVersionId().equals(consent.artifactVersion())
                || !parent.consentSha256().equals(consent.contentSha256())
                || !parent.consentScope().equals(consent.scope().name())) {
            throw new SecurityException("Live-session completion does not match its exact parent capability");
        }
        requireExactConsentWorkspace(parent);
        return completeLiveSessionOutputsInternal(parent.principalId(), parent.sessionId(), wavUploadId,
                indexUploadId, consent, attestationIds, parent);
    }

    private List<MediaArtifact> completeLiveSessionOutputsInternal(
            String principalId, String sessionId, String wavUploadId, String indexUploadId,
            com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest consent, List<String> attestationIds,
            LiveSessionOutputParent parent) {
        ensureOpen();
        List<String> attestations = List.copyOf(attestationIds);
        String tenant = consent.tenantId();
        if (parent == null) {
            String stagedWorkspace = lifecycleWorkspaceId(tenant, principalId, wavUploadId).orElse(null);
            liveSessionWorkspace(tenant, principalId, sessionId, stagedWorkspace);
        }
        var wavSession = requireLiveUpload(tenant, principalId, sessionId, wavUploadId, "wav",
                "LIVE_SESSION_WAV", "audio/wav", consent, attestations, parent);
        var indexSession = requireLiveUpload(tenant, principalId, sessionId, indexUploadId, "index",
                "LIVE_SESSION_PTS_INDEX", "application/json", consent, attestations, parent);
        if (parent != null && (!java.util.Objects.equals(parent.workspaceId(),
                lifecycleWorkspaceId(tenant, principalId, wavUploadId).orElse(null))
                || !java.util.Objects.equals(parent.workspaceId(),
                lifecycleWorkspaceId(tenant, principalId, indexUploadId).orElse(null)))) {
            throw new SecurityException("Live-session output workspaces do not match their exact parent context");
        }
        if (!wavSession.expectedSha256().equals(indexSession.metadata().get("wavSha256"))) {
            throw new IllegalArgumentException("The timing index does not bind the paired WAV digest");
        }
        List<StagedArtifact> staged = new ArrayList<>(2);
        List<MediaArtifact> artifacts = new ArrayList<>(2);
        try {
            var wav = completeInternal(tenant, principalId, wavUploadId, null, staged);
            var index = completeInternal(tenant, principalId, indexUploadId, null, staged);
            if (staged.size() == 1) {
                throw new IllegalStateException("An existing partial live-session publication requires owner reconciliation");
            }
            try (Connection connection = state.connection()) {
                connection.setAutoCommit(false);
                try {
                    for (var output : staged) {
                        artifacts.add(persistArtifact(connection, output.claim(), output.finalKey(), output.size(),
                                output.digest(), output.scan(), output.verification(), "INTERNAL").artifact());
                    }
                    // The registrations above are still private. Lock the current consent immediately before commit.
                    long sourceExpiresAt = lockExactConsentSource(connection, principalId, consent);
                    if (sourceExpiresAt == 0 || !PostgresqlMediaRightsAttestationStore.allAdmitInTransaction(
                            connection, consent, attestations, sourceExpiresAt)) {
                        throw new MediaRuntimeContracts.LiveOutputConsentRefusedException();
                    }
                    connection.commit();
                } catch (RuntimeException | SQLException failure) {
                    rollback(connection, failure);
                    throw failure;
                }
            }
            if (staged.isEmpty()) return List.of(wav.artifact(), index.artifact());
        } catch (RuntimeException | SQLException failure) {
            for (var output : staged) {
                try {
                    String uploadId = output.claim().row().uploadId();
                    if (failure instanceof MediaRuntimeContracts.LiveOutputConsentRefusedException) {
                        markAborted(tenant, uploadId, output.claim().token());
                        deleteFinalObjectBestEffort(output.finalKey());
                        deleteChunks(tenant, uploadId, output.chunks());
                    } else {
                        releaseFinalization(tenant, uploadId, output.claim().token());
                    }
                } catch (RuntimeException releaseFailure) {
                    failure.addSuppressed(releaseFailure);
                }
            }
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw databaseFailure("publish consent-bound live-session outputs", (SQLException) failure);
        }
        for (int i = 0; i < staged.size(); i++) {
            var output = staged.get(i);
            if (!artifacts.get(i).objectReference().equals("s3://" + state.bucket() + "/" + output.finalKey())) {
                deleteFinalObjectBestEffort(output.finalKey());
            }
            try {
                deleteChunks(tenant, output.claim().row().uploadId(), output.chunks());
            } catch (RuntimeException ignored) {
                // Cleanup cannot make the durable publication ambiguous.
            }
        }
        return List.copyOf(artifacts);
    }

    @Override
    public MediaRecorderCreditRegistration.Receipt registerRecorderCredit(
            MediaRecorderCreditRegistration.Request request, byte[] png,
            MediaRecorderCreditRegistration.Authority authority) {
        ensureOpen();
        String timelineSchema = state.recorderCreditTimelineSchema();
        byte[] bytes = png.clone();
        if (bytes.length != request.byteLength() || !request.digest().equals(sha256(bytes))) {
            throw new IllegalArgumentException("Recorder credit bytes do not match the verified candidate");
        }
        String requestBody = creditRequestBody(request);
        String fingerprint = sha256(requestBody.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String key = CREDIT_UPLOAD_PREFIX + sha256(request.requestId().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try (Connection read = state.connection()) {
            Instant now = currentDatabaseTime(read);
            requireCreditAuthorization(request, authority, now);
            var previous = readCreditReceipt(read, request, fingerprint);
            if (previous.isPresent()) return previous.orElseThrow();
            lockCreditHead(read, timelineSchema, request);
        } catch (SQLException failure) {
            throw databaseFailure("read recorder credit registration", failure);
        }

        UploadRequest upload = new UploadRequest(request.tenantId(), request.principalId(), "recorder-credits.png",
                "image/png", request.byteLength(), request.digest(), request.classification(), Duration.ofHours(1),
                Map.of("derivedFromRecorderCredit", request.candidateRef(), "recorderCreditFingerprint", fingerprint),
                request.artifactExpiresAt());
        var session = beginInternal(upload, key, null, null, false, null).session();
        if (session.status() != UploadStatus.OPEN) {
            try (Connection read = state.connection()) {
                requireCreditAuthorization(request, authority, currentDatabaseTime(read));
                return readCreditReceipt(read, request, fingerprint).orElseThrow(
                        () -> new IllegalStateException("Recorder credit registration outcome requires owner reconciliation"));
            } catch (SQLException failure) {
                throw databaseFailure("reconcile recorder credit registration", failure);
            }
        }
        append(request.tenantId(), request.principalId(), session.uploadId(), 0, bytes);
        List<StagedArtifact> staged = new ArrayList<>(1);
        completeInternal(request.tenantId(), request.principalId(), session.uploadId(), null, staged);
        if (staged.size() != 1) throw new IllegalStateException("Recorder credit registration requires exact staged output");
        StagedArtifact output = staged.getFirst();

        MediaRecorderCreditRegistration.Receipt receipt;
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                lockCreditHead(connection, timelineSchema, request);
                Instant now = currentDatabaseTime(connection);
                requireCreditAuthorization(request, authority, now);
                var artifactRow = persistArtifact(connection, output.claim(), output.finalKey(), output.size(),
                        output.digest(), output.scan(), output.verification(), null);
                if (!artifactRow.inserted()) throw new IllegalStateException("Recorder credit must own its exact artifact version");
                MediaArtifact artifact = artifactRow.artifact();
                receipt = new MediaRecorderCreditRegistration.Receipt("credit-receipt:" + UUID.randomUUID(), request,
                        new MediaArtifactVersionReference(artifact.artifactId(), artifact.versionId()), now);
                insertCreditReceipt(connection, receipt, fingerprint, requestBody);
                connection.commit();
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                // Preserve staged bytes on an indeterminate commit. A repeat reads the exact receipt first.
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("commit recorder credit registration", (SQLException) failure);
            }
        } catch (SecurityException refused) {
            if (refused.getSuppressed().length == 0) {
                try {
                    markAborted(request.tenantId(), session.uploadId(), output.claim().token());
                    deleteFinalObjectBestEffort(output.finalKey());
                    deleteChunks(request.tenantId(), session.uploadId(), output.chunks());
                } catch (RuntimeException cleanupFailure) {
                    refused.addSuppressed(cleanupFailure);
                }
            }
            throw refused;
        } catch (SQLException failure) {
            throw databaseFailure("open recorder credit registration transaction", failure);
        }
        try {
            deleteChunks(request.tenantId(), session.uploadId(), output.chunks());
        } catch (RuntimeException ignored) {
            // The receipt and artifact are already committed.
        }
        return receipt;
    }

    @Override
    public Optional<MediaRecorderCreditRegistration.Receipt> findRecorderCreditRegistration(
            MediaRecorderCreditRegistration.Request request, MediaRecorderCreditRegistration.Authority authority) {
        ensureOpen();
        state.recorderCreditTimelineSchema();
        String fingerprint = sha256(creditRequestBody(request).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try (Connection read = state.connection()) {
            requireCreditAuthorization(request, authority, currentDatabaseTime(read));
            return readCreditReceipt(read, request, fingerprint);
        } catch (SQLException failure) {
            throw databaseFailure("read exact recorder credit registration", failure);
        }
    }

    @Override
    public Optional<MediaRecorderCreditRegistration.Receipt> findRecorderCreditRegistrationByTimelineSelectors(
            String tenantId, String principalId,
            com.ghatana.media.runtime.MediaProjectTimelineContracts.RegisteredCreditSource selectors,
            MediaRecorderCreditRegistration.Authority authority) {
        ensureOpen();
        if (tenantId == null || tenantId.isBlank() || principalId == null || principalId.isBlank()
                || selectors == null) {
            return Optional.empty();
        }
        state.recorderCreditTimelineSchema();

        PersistedCreditRegistration persisted;
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT request_fingerprint, request_body, receipt_ref
                     FROM media_recorder_credit_registration_receipts
                     WHERE tenant_id=? AND principal_id=? AND request_id=?
                     """)) {
            statement.setString(1, tenantId);
            statement.setString(2, principalId);
            statement.setString(3, selectors.registrationRequestId());
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) return Optional.empty();
                String storedFingerprint = row.getString(1);
                String storedBody = row.getString(2);
                String storedReceiptRef = row.getString(3);
                MediaRecorderCreditRegistration.Request request;
                try {
                    request = state.mapper().readValue(storedBody, MediaRecorderCreditRegistration.Request.class);
                } catch (Exception malformed) {
                    throw new IllegalStateException("Recorder credit request readback is malformed", malformed);
                }
                String canonicalBody = creditRequestBody(request);
                String actualFingerprint = sha256(storedBody.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                if (!actualFingerprint.equals(storedFingerprint) || !canonicalBody.equals(storedBody)
                        || !tenantId.equals(request.tenantId()) || !principalId.equals(request.principalId())
                        || !selectors.registrationRequestId().equals(request.requestId())) {
                    throw new IllegalStateException("Recorder credit request readback does not match its stored identity");
                }
                if (!selectors.authoredRevisionId().equals(request.revisionId())
                        || !selectors.candidateSha256().equals("sha256:" + request.digest())) {
                    return Optional.empty();
                }
                if (!selectors.registrationReceiptRef().equals(storedReceiptRef)) return Optional.empty();
                persisted = new PersistedCreditRegistration(request, storedReceiptRef);
            }
        } catch (SQLException failure) {
            throw databaseFailure("read recorder credit registration selectors", failure);
        }

        // Reuse the full-request path so expiry and the caller's current exact owner authorization are checked
        // against the authoritative database clock before the immutable receipt can be returned.
        return findRecorderCreditRegistration(persisted.request(), authority)
                .filter(receipt -> receipt.request().equals(persisted.request())
                        && receipt.receiptRef().equals(persisted.receiptRef()));
    }

    private record PersistedCreditRegistration(MediaRecorderCreditRegistration.Request request, String receiptRef) { }

    private String creditRequestBody(MediaRecorderCreditRegistration.Request request) {
        try {
            return state.mapper().writeValueAsString(request);
        } catch (Exception failure) {
            throw new IllegalArgumentException("Recorder credit request cannot be serialized", failure);
        }
    }

    private static void requireCreditAuthorization(MediaRecorderCreditRegistration.Request request,
            MediaRecorderCreditRegistration.Authority authority, Instant now) {
        if (authority == null || !request.artifactExpiresAt().isAfter(now) || !authority.permits(request, now)) {
            throw new SecurityException("Recorder credit registration owner authorization is unavailable or expired");
        }
    }

    private void lockCreditHead(Connection connection, String schema, MediaRecorderCreditRegistration.Request request)
            throws SQLException {
        String query = """
                SELECT (t.value->'graph')::text FROM "%1$s".media_timeline_projects p
                JOIN "%1$s".media_timeline_revisions r ON r.tenant_id=p.tenant_id AND r.project_id=p.project_id
                    AND r.revision_id=p.head_revision_id
                CROSS JOIN LATERAL jsonb_array_elements(r.timeline_snapshots) t(value)
                WHERE p.tenant_id=? AND p.owner_principal_id=? AND p.workspace_id=? AND p.project_id=?
                    AND p.head_revision_id=? AND t.value->'graph'->>'timelineId'=?
                    AND t.value->>'semanticVersionId'=?
                FOR UPDATE OF p
                """.formatted(schema);
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setString(1, request.tenantId());
            statement.setString(2, request.principalId());
            statement.setString(3, request.workspaceId());
            statement.setString(4, request.projectId());
            statement.setString(5, request.revisionId());
            statement.setString(6, request.timelineId());
            statement.setString(7, request.timelineVersion());
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) throw new SecurityException("Recorder credit target is not the exact current owner revision");
                requireCommittedCreditInputs(row.getString(1), request);
            }
        }
    }

    private void requireCommittedCreditInputs(String graphJson, MediaRecorderCreditRegistration.Request request) {
        Graph graph = state.mapper().readValue(graphJson, Graph.class);
        Map<String, Track> tracks = new java.util.HashMap<>();
        graph.tracks().forEach(track -> tracks.put(track.trackId(), track));
        int previousOrder = -1;
        for (var text : request.textInputs()) {
            var segment = graph.authoredTextSegments().stream()
                    .filter(value -> value.editOperationId().equals(text.editId())).findFirst().orElseThrow(
                            () -> new SecurityException("Recorder credit text edit is absent from the committed timeline"));
            Track track = tracks.get(segment.layerRef());
            if (segment.kind() != AuthoredTextKind.CREDITS || !segment.layerRef().equals(text.layerRef())
                    || !segment.approvedTextVersionRef().equals(text.versionRef())
                    || !segment.layoutRef().equals(request.layoutRef())
                    || !segment.typographyRef().equals(request.typographyRef())
                    || !request.rightsRefs().containsAll(segment.sourceRightsDecisionRefs())
                    || track == null || track.order() <= previousOrder) {
                throw new SecurityException("Recorder credit text order or origin differs from the committed timeline");
            }
            previousOrder = track.order();
        }
    }

    private Optional<MediaRecorderCreditRegistration.Receipt> readCreditReceipt(Connection connection,
            MediaRecorderCreditRegistration.Request request, String fingerprint) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT request_fingerprint,receipt_ref,artifact_id,artifact_version_id,committed_at
                FROM media_recorder_credit_registration_receipts
                WHERE tenant_id=? AND principal_id=? AND request_id=?
                """)) {
            statement.setString(1, request.tenantId());
            statement.setString(2, request.principalId());
            statement.setString(3, request.requestId());
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) return Optional.empty();
                if (!fingerprint.equals(row.getString(1))) {
                    throw new IllegalArgumentException("Recorder credit request identity conflicts with its committed payload");
                }
                var artifactRef = new MediaArtifactVersionReference(row.getString(3), row.getString(4));
                var artifact = artifactForUpdate(connection, request.tenantId(), artifactRef.artifactId());
                if (artifact == null || !request.principalId().equals(artifact.principalId())
                        || !artifactRef.versionId().equals(artifact.versionId())
                        || !request.digest().equals(artifact.sha256()) || request.byteLength() != artifact.sizeBytes()) {
                    throw new SecurityException("Recorder credit receipt no longer resolves its exact artifact");
                }
                return Optional.of(new MediaRecorderCreditRegistration.Receipt(
                        row.getString(2), request, artifactRef, Instant.ofEpochMilli(row.getLong(5))));
            }
        }
    }

    private static void insertCreditReceipt(Connection connection, MediaRecorderCreditRegistration.Receipt receipt,
            String fingerprint, String requestBody) throws SQLException {
        var request = receipt.request();
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO media_recorder_credit_registration_receipts
                    (tenant_id, principal_id, request_id, request_fingerprint, request_body, receipt_ref,
                     candidate_ref, artifact_id, artifact_version_id, committed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            statement.setString(1, request.tenantId());
            statement.setString(2, request.principalId());
            statement.setString(3, request.requestId());
            statement.setString(4, fingerprint);
            statement.setString(5, requestBody);
            statement.setString(6, receipt.receiptRef());
            statement.setString(7, request.candidateRef());
            statement.setString(8, receipt.artifact().artifactId());
            statement.setString(9, receipt.artifact().versionId());
            statement.setLong(10, receipt.committedAt().toEpochMilli());
            statement.executeUpdate();
        }
    }

    private UploadSession requireLiveUpload(String tenant, String principal, String sessionId, String uploadId,
            String role, String kind, String contentType,
            com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest consent, List<String> attestations,
            LiveSessionOutputParent parent) {
        var upload = findUploadReceipt(tenant, principal, "dev-live:" + sessionId + ":" + role)
                .orElseThrow().session();
        var metadata = upload.metadata();
        if (!upload.uploadId().equals(uploadId) || !upload.principalId().equals(principal) || !upload.contentType().equals(contentType)
                || !"INTERNAL".equals(upload.classification()) || !"live-session-output".equals(metadata.get("purpose"))
                || !"media.dev.live-session.v1".equals(metadata.get("liveSessionSchema"))
                || !"DEV_ONLY".equals(metadata.get("scope")) || !sessionId.equals(metadata.get("sessionId"))
                || !kind.equals(metadata.get("kind")) || !consent.artifactId().equals(metadata.get("consentArtifactId"))
                || !consent.artifactVersion().equals(metadata.get("consentArtifactVersionId"))
                || !consent.scope().name().equals(metadata.get("consentScope"))
                || !attestations.equals(metadata.get("consentAttestationIds"))
                || parent != null && (!parent.tenantId().equals(tenant) || !parent.principalId().equals(principal)
                        || !parent.sessionId().equals(sessionId)
                        || !parent.consentArtifactId().equals(metadata.get("consentArtifactId"))
                        || !parent.consentArtifactVersionId().equals(metadata.get("consentArtifactVersionId"))
                        || !parent.consentSha256().equals(metadata.get("consentSha256"))
                        || !parent.consentScope().equals(metadata.get("consentScope")))) {
            throw new IllegalArgumentException("The upload does not belong to the exact DEV live-session output pair");
        }
        return upload;
    }

    private long lockExactConsentSource(Connection connection, String principalId,
            com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest consent) throws SQLException {
        try (var select = connection.prepareStatement("SELECT expires_at FROM media_artifacts WHERE tenant_id=? AND artifact_id=?"
                + " AND version_id=? AND sha256=? AND principal_id=? AND scan_status='CLEAN' "
                + FORMAT_ADMISSION_PREDICATE + " FOR SHARE")) {
            select.setString(1, consent.tenantId());
            select.setString(2, consent.artifactId());
            select.setString(3, consent.artifactVersion());
            select.setString(4, consent.contentSha256());
            select.setString(5, principalId);
            try (var rows = select.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0;
            }
        }
    }

    private ArtifactCompletionResult completeInternal(
            String tenantId, String principalId, String uploadId, String eventClassification) {
        return completeInternal(tenantId, principalId, uploadId, eventClassification, null, null);
    }

    private ArtifactCompletionResult completeInternal(
            String tenantId, String principalId, String uploadId, String eventClassification, List<StagedArtifact> staged) {
        return completeInternal(tenantId, principalId, uploadId, eventClassification, staged, null);
    }

    private ArtifactCompletionResult completeInternal(
            String tenantId, String principalId, String uploadId, String eventClassification,
            List<StagedArtifact> staged, MediaOperationDeadline deadline) {
        return completeInternal(tenantId, principalId, uploadId, eventClassification, staged, deadline, null, null);
    }

    private ArtifactCompletionResult completeInternal(
            String tenantId, String principalId, String uploadId, String eventClassification,
            List<StagedArtifact> staged, MediaOperationDeadline deadline,
            ProviderAttemptContext crossModalAttempt, String crossModalWorkspace) {
        ensureOpen();
        require(principalId, "principalId");
        if (deadline != null) {
            deadline.requireRemainingNanos();
            requireDeadlineScannerAvailable(deadline);
            deadline.requireRemainingNanos();
        }
        FinalizationClaim claim = claimFinalization(tenantId, principalId, uploadId, staged != null, deadline,
                crossModalAttempt, crossModalWorkspace);
        if (claim.existingArtifact() != null) {
            String uploadFinalKey = artifactKey(tenantId, uploadId, claim.row().expectedSha256());
            if (!claim.existingArtifact().objectReference().equals("s3://" + state.bucket() + "/" + uploadFinalKey)) {
                deleteFinalObjectBestEffort(uploadFinalKey, deadline);
            }
            // Artifact metadata is already durable. Chunk-object removal is best effort after
            // commit, so a lost delete acknowledgement or transient S3 failure can leave staged
            // objects behind. The committed chunk manifest remains the ownership record and lets
            // an idempotent completion retry remove only this upload's staged keys.
            try {
                deleteChunks(tenantId, uploadId, chunks(tenantId, uploadId, deadline), deadline);
            } catch (RuntimeException ignored) {
                // Cleanup must not turn a completed upload into a failed/ambiguous completion.
            }
            return new ArtifactCompletionResult(claim.existingArtifact(), false, false);
        }

        // A durable REJECTED verdict is terminal for admission. A retry after a lost S3 delete
        // acknowledgement must finish cleanup only; it must never ask a later scanner instance
        // to reinterpret the same bytes as CLEAN.
        if ("REJECTED".equals(claim.row().scanStatus())) {
            String rejectedFinalKey = artifactKey(tenantId, uploadId, claim.row().expectedSha256());
            cleanupRejectedFinalization(tenantId, uploadId, claim.token(), rejectedFinalKey, deadline);
            throw new IllegalStateException("Media artifact scan did not return a clean verdict: REJECT");
        }

        String finalKey = artifactKey(tenantId, uploadId, claim.row().expectedSha256());
        String multipartId = null;
        boolean objectCompleted = false;
        boolean scanRejected = false;
        boolean scanCompleted = false;
        try {
            if (claim.row().expectedSizeBytes() > MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES) {
                throw new IllegalArgumentException("Artifact exceeds the Media artifact size limit");
            }
            // Read and validate the complete manifest before starting any multipart S3 operation.
            // Every later GET uses this immutable local snapshot of deterministic owned keys.
            List<ChunkRow> chunks = chunks(tenantId, uploadId, deadline);
            if (chunks.isEmpty()) throw new IllegalStateException("Upload has no chunks");
            if (deadline != null) deadline.requireRemainingNanos();
            CreateMultipartUploadRequest createRequest = CreateMultipartUploadRequest.builder()
                    .bucket(state.bucket())
                    .key(finalKey)
                    .contentType(claim.row().contentType())
                    .serverSideEncryption(ServerSideEncryption.AES256)
                    .metadata(Map.of(
                            "sha256", claim.row().expectedSha256(),
                            "classification", claim.row().classification()))
                    .build();
            var create = state.s3().createMultipartUpload(
                    deadline == null ? createRequest : withDeadline(createRequest, deadline));
            multipartId = create.uploadId();
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            List<CompletedPart> completedParts = new ArrayList<>();
            ByteArrayOutputStream partBuffer = new ByteArrayOutputStream(MIN_MULTIPART_PART_BYTES * 2);
            ByteArrayOutputStream signaturePrefix = new ByteArrayOutputStream(32);
            long totalBytes = 0L;
            int partNumber = 1;
            for (ChunkRow chunk : chunks) {
                if (deadline != null) deadline.requireRemainingNanos();
                GetObjectRequest getChunk = GetObjectRequest.builder()
                        .bucket(state.bucket()).key(chunk.objectKey()).build();
                ResponseBytes<GetObjectResponse> object = state.s3().getObjectAsBytes(
                        deadline == null ? getChunk : withDeadline(getChunk, deadline));
                byte[] data = object.asByteArray();
                if (data.length != chunk.sizeBytes() || !sha256(data).equals(chunk.sha256())) {
                    throw new IllegalStateException("Stored upload chunk failed integrity verification");
                }
                digest.update(data);
                if (signaturePrefix.size() < 32) {
                    signaturePrefix.write(data, 0, Math.min(32 - signaturePrefix.size(), data.length));
                }
                totalBytes = Math.addExact(totalBytes, data.length);
                if (totalBytes > claim.row().expectedSizeBytes()) {
                    throw new IllegalStateException("Upload size exceeds expected size");
                }
                partBuffer.write(data);
                if (partBuffer.size() >= MIN_MULTIPART_PART_BYTES) {
                    completedParts.add(uploadPart(finalKey, multipartId, partNumber++, partBuffer.toByteArray(), deadline));
                    partBuffer.reset();
                }
            }
            if (partBuffer.size() > 0) {
                completedParts.add(uploadPart(finalKey, multipartId, partNumber, partBuffer.toByteArray(), deadline));
            }
            String actualDigest = HexFormat.of().formatHex(digest.digest());
            if (totalBytes != claim.row().expectedSizeBytes()) {
                throw new IllegalStateException("Upload size does not match expected size");
            }
            if (!actualDigest.equals(claim.row().expectedSha256())) {
                markAborted(tenantId, uploadId, claim.token(), deadline);
                throw new IllegalStateException("Upload checksum does not match expected SHA-256");
            }
            MediaArtifactFormatVerifier.Verification verification = MediaArtifactFormatVerifier.verify(
                    claim.row().fileName(), claim.row().contentType(), signaturePrefix.toByteArray());
            if (!"SIGNATURE_MATCH".equals(verification.state())) {
                rejectFormatClaim(tenantId, uploadId, claim.token(), claim.row(), verification, deadline);
                throw new IllegalStateException("Uploaded format is not admitted: " + verification.state());
            }
            if (deadline != null) deadline.requireRemainingNanos();
            CompleteMultipartUploadRequest complete = CompleteMultipartUploadRequest.builder()
                    .bucket(state.bucket())
                    .key(finalKey)
                    .uploadId(multipartId)
                    .multipartUpload(CompletedMultipartUpload.builder().parts(completedParts).build())
                    .build();
            state.s3().completeMultipartUpload(deadline == null ? complete : withDeadline(complete, deadline));
            objectCompleted = true;
            QuarantinedArtifact quarantined = new QuarantinedArtifact(
                    tenantId, claim.row().principalId(), uploadId, actualDigest, totalBytes,
                    claim.row().contentType(), "s3://" + state.bucket() + "/" + finalKey);
            ArtifactScanDecision scan = deadline == null ? scan(quarantined) : scan(quarantined, deadline);
            scanCompleted = true;
            if (scan.verdict() != ArtifactScanVerdict.CLEAN) {
                scanRejected = scan.verdict() == ArtifactScanVerdict.REJECT;
                recordScanStatus(tenantId, uploadId, claim.token(), scan,
                        scan.verdict() == ArtifactScanVerdict.REJECT ? "REJECTED" : "UNAVAILABLE", deadline);
                if (scanRejected) {
                    cleanupRejectedFinalization(tenantId, uploadId, claim.token(), finalKey, deadline);
                }
                throw new IllegalStateException("Media artifact scan did not return a clean verdict: " + scan.verdict());
            }
            // Persist the attestation before artifact registration. If registration later fails
            // (for example, byte-identical content has conflicting immutable metadata), retain
            // the actual CLEAN scanner result instead of misreporting scanner unavailability.
            recordScanStatus(tenantId, uploadId, claim.token(), scan, "CLEAN", deadline);
            if (staged != null) {
                staged.add(new StagedArtifact(claim, finalKey, totalBytes, actualDigest, scan, verification, chunks));
                return null;
            }
            ArtifactRowResolution persisted = persistArtifact(
                    claim, finalKey, totalBytes, actualDigest, scan, verification, eventClassification, deadline);
            MediaArtifact artifact = persisted.artifact();
            if (!artifact.objectReference().equals("s3://" + state.bucket() + "/" + finalKey)) {
                deleteFinalObjectBestEffort(finalKey, deadline);
            }
            try {
                deleteChunks(tenantId, uploadId, chunks, deadline);
            } catch (RuntimeException ignored) {
                // The artifact transaction is already committed. Preserve its successful result;
                // the exact-key validation prevents malformed manifest rows from deleting other data.
            }
            return new ArtifactCompletionResult(artifact, true, persisted.inserted());
        } catch (RuntimeException failure) {
            if (objectCompleted && !scanRejected && !scanCompleted && canContinue(deadline)) {
                try {
                    recordScanStatus(tenantId, uploadId, claim.token(), null, "UNAVAILABLE", deadline);
                } catch (RuntimeException statusFailure) {
                    failure.addSuppressed(statusFailure);
                }
            }
            if (multipartId != null && canContinue(deadline)) {
                try {
                    AbortMultipartUploadRequest abort = AbortMultipartUploadRequest.builder()
                            .bucket(state.bucket()).key(finalKey).uploadId(multipartId).build();
                    state.s3().abortMultipartUpload(deadline == null ? abort : withDeadline(abort, deadline));
                } catch (RuntimeException abortFailure) {
                    failure.addSuppressed(abortFailure);
                }
            }
            if (!scanRejected && canContinue(deadline)) releaseFinalization(tenantId, uploadId, claim.token(), deadline);
            throw failure;
        } catch (Exception failure) {
            RuntimeException wrapped = new IllegalStateException("Unable to finalize Media upload", failure);
            if (multipartId != null && canContinue(deadline)) {
                try {
                    AbortMultipartUploadRequest abort = AbortMultipartUploadRequest.builder()
                            .bucket(state.bucket()).key(finalKey).uploadId(multipartId).build();
                    state.s3().abortMultipartUpload(deadline == null ? abort : withDeadline(abort, deadline));
                } catch (RuntimeException abortFailure) {
                    wrapped.addSuppressed(abortFailure);
                }
            }
            if (objectCompleted && !scanRejected && !scanCompleted && canContinue(deadline)) {
                try {
                    recordScanStatus(tenantId, uploadId, claim.token(), null, "UNAVAILABLE", deadline);
                } catch (RuntimeException statusFailure) {
                    wrapped.addSuppressed(statusFailure);
                }
            }
            if (!scanRejected && canContinue(deadline)) releaseFinalization(tenantId, uploadId, claim.token(), deadline);
            throw wrapped;
        }
    }

    @Override
    public Optional<UploadSession> upload(String tenantId, String uploadId) {
        ensureOpen();
        try (Connection connection = state.connection()) {
            UploadRow row = readUpload(connection, tenantId, uploadId, false);
            return row == null ? Optional.empty() : Optional.of(row.session());
        } catch (SQLException failure) {
            throw databaseFailure("read Media upload", failure);
        }
    }

    @Override
    public Optional<UploadSession> upload(String tenantId, String uploadId, MediaOperationDeadline deadline) {
        ensureOpen();
        deadline.requireRemainingNanos();
        try (Connection connection = state.connection(deadline)) {
            UploadRow row = readUpload(connection, tenantId, uploadId, false);
            return row == null ? Optional.empty() : Optional.of(row.session());
        } catch (SQLException failure) {
            throw databaseFailure("read Media upload", failure);
        }
    }

    @Override
    public Optional<String> lifecycleWorkspaceId(String tenantId, String principalId, String uploadId) {
        ensureOpen();
        require(tenantId, "tenantId");
        require(principalId, "principalId");
        require(uploadId, "uploadId");
        try (Connection connection = state.connection();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT workspace_id FROM media_upload_sessions "
                             + "WHERE tenant_id=? AND principal_id=? AND upload_id=?")) {
            query.setString(1, tenantId);
            query.setString(2, principalId);
            query.setString(3, uploadId);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return Optional.empty();
                String workspaceId = row.getString(1);
                if (row.next()) throw new SQLException("Media upload owner attribution is ambiguous");
                return workspaceId == null || workspaceId.isBlank() ? Optional.empty() : Optional.of(workspaceId);
            }
        } catch (SQLException failure) {
            throw databaseFailure("read Media upload owner workspace", failure);
        }
    }

    @Override
    public Optional<String> lifecycleWorkspaceId(String tenantId, String principalId, String uploadId,
                                                 MediaOperationDeadline deadline) {
        deadline.requireRemainingNanos();
        return lifecycleWorkspaceIdUpload(tenantId, principalId, uploadId, deadline);
    }

    private Optional<String> lifecycleWorkspaceIdUpload(String tenantId, String principalId, String uploadId,
                                                        MediaOperationDeadline deadline) {
        ensureOpen();
        require(tenantId, "tenantId");
        require(principalId, "principalId");
        require(uploadId, "uploadId");
        try (Connection connection = state.connection(deadline);
             PreparedStatement query = connection.prepareStatement(
                     "SELECT workspace_id FROM media_upload_sessions WHERE tenant_id=? AND principal_id=? AND upload_id=?")) {
            query.setString(1, tenantId);
            query.setString(2, principalId);
            query.setString(3, uploadId);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return Optional.empty();
                String workspaceId = row.getString(1);
                if (row.next()) throw new SQLException("Media upload owner attribution is ambiguous");
                return workspaceId == null || workspaceId.isBlank() ? Optional.empty() : Optional.of(workspaceId);
            }
        } catch (SQLException failure) {
            throw databaseFailure("read Media upload owner workspace", failure);
        }
    }

    /**
     * Reconciles a persisted upload by its tenant/principal scoped idempotency key. An empty result is a complete
     * readback of the upload table for this key only; the caller must still reconcile the durable job attempt before
     * deciding whether another render may run.
     */
    @Override
    public Optional<UploadReceipt> findUploadReceipt(String tenantId, String principalId, String idempotencyKey) {
        ensureOpen();
        require(tenantId, "tenantId");
        require(principalId, "principalId");
        require(idempotencyKey, "Idempotency-Key");
        if (idempotencyKey.length() > 255) {
            throw new IllegalArgumentException("Idempotency-Key must not exceed 255 characters");
        }
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                Optional<UploadReceipt> receipt = readUploadReceiptInTransaction(
                        connection, tenantId, principalId, idempotencyKey, false);
                connection.commit();
                return receipt;
            } catch (SQLException | RuntimeException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("read Media upload receipt", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open Media upload receipt transaction", failure);
        }
    }

    @Override
    public Optional<UploadReceipt> findUploadReceipt(String tenantId, String principalId, String idempotencyKey,
                                                     MediaOperationDeadline deadline) {
        ensureOpen();
        deadline.requireRemainingNanos();
        require(tenantId, "tenantId");
        require(principalId, "principalId");
        require(idempotencyKey, "Idempotency-Key");
        if (idempotencyKey.length() > 255) {
            throw new IllegalArgumentException("Idempotency-Key must not exceed 255 characters");
        }
        try (Connection connection = state.connection(deadline)) {
            connection.setAutoCommit(false);
            try {
                Optional<UploadReceipt> receipt = readUploadReceiptInTransaction(
                        connection, tenantId, principalId, idempotencyKey, false);
                connection.commit();
                return receipt;
            } catch (SQLException | RuntimeException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("read Media upload receipt", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open Media upload receipt transaction", failure);
        }
    }

    /** Holds the exact upload and artifact rows until the caller's owner-side receipt commit. */
    Optional<UploadReceipt> readUploadReceiptInTransaction(Connection connection, String tenantId,
            String principalId, String idempotencyKey, boolean lockArtifact) throws SQLException {
        ensureOpen();
        UploadRow row = readUploadByIdempotencyKey(
                connection, tenantId, principalId, idempotencyKey, true);
        if (row == null) {
            return Optional.empty();
        }
        if (!tenantId.equals(row.tenantId()) || !principalId.equals(row.principalId())
                || !idempotencyKey.equals(row.idempotencyKey())) {
            throw new IllegalStateException("Persisted Media upload key resolved outside its authenticated scope");
        }
        verifyPersistedUploadRequestFingerprint(row);
        Optional<MediaArtifact> artifact = Optional.empty();
        if (row.status() == UploadStatus.COMPLETED) {
            if (row.scanStatus() == null || !row.scanStatus().equals("CLEAN")) {
                throw new IllegalStateException("Completed Media upload has no clean scan readback");
            }
            artifact = Optional.of(readReceiptArtifact(connection, row, lockArtifact));
        } else if (row.artifactId() != null && !row.artifactId().isBlank()) {
            throw new IllegalStateException("Incomplete Media upload unexpectedly references a registered artifact");
        }
        UploadReceipt receipt = new UploadReceipt(
                row.session(), row.idempotencyKey(), row.requestFingerprint(), row.artifactId(), artifact);
        return Optional.of(receipt);
    }

    private MediaArtifact readReceiptArtifact(Connection connection, UploadRow upload, boolean lockArtifact) throws SQLException {
        String sql = "SELECT principal_id,version_id,file_name,content_type,size_bytes,sha256,object_reference,classification,"
                + "created_at,expires_at,metadata_json FROM media_artifacts "
                + "WHERE tenant_id=? AND artifact_id=? AND principal_id=? AND expires_at>? AND scan_status='CLEAN' "
                + FORMAT_ADMISSION_PREDICATE + (lockArtifact ? " FOR SHARE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, upload.tenantId());
            statement.setString(2, upload.artifactId());
            statement.setString(3, upload.principalId());
            statement.setLong(4, System.currentTimeMillis());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new IllegalStateException("Completed Media upload has no current exact artifact row");
                }
                MediaArtifact artifact = readArtifact(upload.tenantId(), upload.artifactId(), result);
                if (result.next()) throw new IllegalStateException("Completed Media upload resolved to multiple artifact rows");
                if (upload.expectedSizeBytes() != artifact.sizeBytes()
                        || !upload.expectedSha256().equals(artifact.sha256())
                        || !upload.fileName().equals(artifact.fileName())
                        || !upload.contentType().equals(artifact.contentType())
                        || !upload.classification().equals(artifact.classification())
                        || !artifactMetadata(upload.metadata()).equals(artifact.metadata())) {
                    throw new IllegalStateException("Completed Media artifact does not match its immutable upload receipt");
                }
                Instant fixedExpiry = absoluteExpiry(upload.metadata());
                if (fixedExpiry != null && !fixedExpiry.equals(artifact.expiresAt())) {
                    throw new IllegalStateException("Completed Media artifact expiry does not match its upload receipt");
                }
                return artifact;
            }
        }
    }

    private static void verifyPersistedUploadRequestFingerprint(UploadRow upload) {
        if (upload.idempotencyKey() == null || upload.idempotencyKey().isBlank()
                || upload.requestFingerprint() == null
                || !upload.requestFingerprint().matches("sha256:[0-9a-f]{64}")) {
            throw new IllegalStateException("Persisted Media upload receipt has no valid key/request fingerprint");
        }
        UploadRequest persistedRequest = new UploadRequest(
                upload.tenantId(), upload.principalId(), upload.fileName(), upload.contentType(),
                upload.expectedSizeBytes(), upload.expectedSha256(), upload.classification(),
                Duration.ofMillis(upload.retentionMillis()), publicUploadMetadata(upload.metadata()),
                absoluteExpiry(upload.metadata()));
        if (!upload.requestFingerprint().equals(MediaUploadRequestFingerprint.compute(persistedRequest))) {
            throw new IllegalStateException("Persisted Media upload request fingerprint does not match its exact request fields");
        }
    }

    @Override
    public Optional<MediaArtifact> artifact(String tenantId, String artifactId) {
        ensureOpen();
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT principal_id,version_id,file_name,content_type,size_bytes,sha256,object_reference,classification,"
                             + "created_at,expires_at,metadata_json FROM media_artifacts "
                             + "WHERE tenant_id=? AND artifact_id=? AND expires_at>? AND scan_status='CLEAN' "
                             + FORMAT_ADMISSION_PREDICATE)) {
            statement.setString(1, tenantId);
            statement.setString(2, artifactId);
            statement.setLong(3, System.currentTimeMillis());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(readArtifact(tenantId, artifactId, result)) : Optional.empty();
            }
        } catch (SQLException failure) {
            throw databaseFailure("read Media artifact", failure);
        }
    }

    @Override
    public Optional<MediaArtifact> artifact(String tenantId, String artifactId, MediaOperationDeadline deadline) {
        ensureOpen();
        deadline.requireRemainingNanos();
        try (Connection connection = state.connection(deadline);
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT principal_id,version_id,file_name,content_type,size_bytes,sha256,object_reference,classification,"
                             + "created_at,expires_at,metadata_json FROM media_artifacts "
                             + "WHERE tenant_id=? AND artifact_id=? AND expires_at>? AND scan_status='CLEAN' "
                             + FORMAT_ADMISSION_PREDICATE)) {
            statement.setString(1, tenantId);
            statement.setString(2, artifactId);
            statement.setLong(3, System.currentTimeMillis());
            try (ResultSet result = statement.executeQuery()) {
                deadline.requireRemainingNanos();
                Optional<MediaArtifact> artifact = result.next()
                        ? Optional.of(readArtifact(tenantId, artifactId, result)) : Optional.empty();
                deadline.requireRemainingNanos();
                return artifact;
            }
        } catch (SQLException failure) {
            deadline.requireRemainingNanos();
            throw databaseFailure("deadline-bound Media artifact read", failure);
        }
    }

    /**
     * Resolves the current tenant-scoped artifact version row only; this does not authorize rights, consent, or
     * disclosure and does not read artifact bytes.
     */
    @Override
    public Optional<MediaArtifact> artifact(String tenantId, MediaArtifactVersionReference reference) {
        java.util.Objects.requireNonNull(reference, "reference");
        ensureOpen();
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT principal_id,version_id,file_name,content_type,size_bytes,sha256,object_reference,classification,"
                             + "created_at,expires_at,metadata_json FROM media_artifacts "
                             + "WHERE tenant_id=? AND artifact_id=? AND version_id=? AND expires_at>? "
                             + "AND scan_status='CLEAN' " + FORMAT_ADMISSION_PREDICATE)) {
            statement.setString(1, tenantId);
            statement.setString(2, reference.artifactId());
            statement.setString(3, reference.versionId());
            statement.setLong(4, System.currentTimeMillis());
            try (ResultSet result = statement.executeQuery()) {
                return result.next()
                        ? Optional.of(readArtifact(tenantId, reference.artifactId(), result))
                        : Optional.empty();
            }
        } catch (SQLException failure) {
            throw databaseFailure("resolve Media artifact version reference", failure);
        }
    }

    @Override
    public Optional<MediaArtifact> artifact(String tenantId, MediaArtifactVersionReference reference,
                                            MediaOperationDeadline deadline) {
        deadline.requireRemainingNanos();
        java.util.Objects.requireNonNull(reference, "reference");
        ensureOpen();
        try (Connection connection = state.connection(deadline);
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT principal_id,version_id,file_name,content_type,size_bytes,sha256,object_reference,classification,"
                             + "created_at,expires_at,metadata_json FROM media_artifacts "
                             + "WHERE tenant_id=? AND artifact_id=? AND version_id=? AND expires_at>? "
                             + "AND scan_status='CLEAN' " + FORMAT_ADMISSION_PREDICATE)) {
            statement.setString(1, tenantId);
            statement.setString(2, reference.artifactId());
            statement.setString(3, reference.versionId());
            statement.setLong(4, System.currentTimeMillis());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(readArtifact(tenantId, reference.artifactId(), result))
                        : Optional.empty();
            }
        } catch (SQLException failure) {
            throw databaseFailure("resolve Media artifact version reference", failure);
        }
    }

    @Override
    public Optional<String> lifecycleWorkspaceId(
            String tenantId, String principalId, String artifactId, String artifactVersionId) {
        ensureOpen();
        require(tenantId, "tenantId");
        require(principalId, "principalId");
        require(artifactId, "artifactId");
        require(artifactVersionId, "artifactVersionId");
        try (Connection connection = state.connection();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT workspace_id FROM media_artifacts "
                             + "WHERE tenant_id=? AND principal_id=? AND artifact_id=? AND version_id=?")) {
            query.setString(1, tenantId);
            query.setString(2, principalId);
            query.setString(3, artifactId);
            query.setString(4, artifactVersionId);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return Optional.empty();
                String workspaceId = row.getString(1);
                if (row.next()) throw new SQLException("Media artifact version owner attribution is ambiguous");
                return workspaceId == null || workspaceId.isBlank() ? Optional.empty() : Optional.of(workspaceId);
            }
        } catch (SQLException failure) {
            throw databaseFailure("read Media artifact version owner workspace", failure);
        }
    }

    @Override
    public Optional<String> lifecycleWorkspaceId(String tenantId, String principalId, String artifactId,
            String artifactVersionId, MediaOperationDeadline deadline) {
        deadline.requireRemainingNanos();
        ensureOpen();
        require(tenantId, "tenantId");
        require(principalId, "principalId");
        require(artifactId, "artifactId");
        require(artifactVersionId, "artifactVersionId");
        try (Connection connection = state.connection(deadline);
             PreparedStatement query = connection.prepareStatement(
                     "SELECT workspace_id FROM media_artifacts "
                             + "WHERE tenant_id=? AND principal_id=? AND artifact_id=? AND version_id=?")) {
            query.setString(1, tenantId);
            query.setString(2, principalId);
            query.setString(3, artifactId);
            query.setString(4, artifactVersionId);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return Optional.empty();
                String workspaceId = row.getString(1);
                if (row.next()) throw new SQLException("Media artifact workspace attribution is ambiguous");
                return workspaceId == null || workspaceId.isBlank() ? Optional.empty() : Optional.of(workspaceId);
            }
        } catch (SQLException failure) {
            throw databaseFailure("read Media artifact workspace", failure);
        }
    }

    @Override
    public Optional<String> lifecycleWorkspaceId(
            String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion) {
        ensureOpen();
        require(tenantId, "tenantId");
        require(principalId, "principalId");
        require(artifactId, "artifactId");
        java.util.Objects.requireNonNull(expectedVersion, "expectedVersion");
        try (Connection connection = state.connection();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT workspace_id FROM media_artifacts "
                             + "WHERE tenant_id=? AND principal_id=? AND artifact_id=? AND sha256=?")) {
            query.setString(1, tenantId);
            query.setString(2, principalId);
            query.setString(3, artifactId);
            query.setString(4, expectedVersion.value().substring("sha256:".length()));
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return Optional.empty();
                String workspaceId = row.getString(1);
                if (row.next()) throw new SQLException("Media digest-selected owner attribution is ambiguous");
                return workspaceId == null || workspaceId.isBlank() ? Optional.empty() : Optional.of(workspaceId);
            }
        } catch (SQLException failure) {
            throw databaseFailure("read digest-selected Media artifact owner workspace", failure);
        }
    }

    @Override
    public MediaArtifact registerDerived(MediaArtifact derivedArtifact, ArtifactLineage lineage) {
        ensureOpen();
        java.util.Objects.requireNonNull(derivedArtifact, "derivedArtifact");
        java.util.Objects.requireNonNull(lineage, "lineage");
        if (!derivedArtifact.tenantId().equals(lineage.tenantId())) {
            throw new IllegalArgumentException("Derived artifact identity does not match lineage tenant");
        }
        // Current checks establish live source/job/consent state, but there is no authoritative
        // rights-decision/policy-version lookup yet. Persist provenance as a candidate only and
        // keep production derived-artifact admission closed until that authority is wired.
        if (state.productionEligible()) {
            throw new UnsupportedOperationException(
                    "Derived artifact rights and policy authority admission is pending");
        }
        long now = System.currentTimeMillis();
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                MediaArtifactObjectOwnership.lockTenantMutation(connection, lineage.tenantId());
                validateLineage(connection, derivedArtifact, lineage, false);
                ownedObjectKey(derivedArtifact.tenantId(), derivedArtifact.artifactId(),
                        derivedArtifact.sha256(), derivedArtifact.objectReference());
                requireUnreferencedDerivedObject(connection, derivedArtifact.objectReference());
                verifyStoredObject(derivedArtifact.objectReference(), derivedArtifact.sizeBytes(), derivedArtifact.sha256());
                QuarantinedArtifact quarantined = new QuarantinedArtifact(
                        derivedArtifact.tenantId(), derivedArtifact.principalId(), derivedArtifact.artifactId(),
                        derivedArtifact.sha256(), derivedArtifact.sizeBytes(), derivedArtifact.contentType(),
                        derivedArtifact.objectReference());
                ArtifactScanDecision scan = scan(quarantined);
                if (scan.verdict() != ArtifactScanVerdict.CLEAN) {
                    throw new IllegalStateException(
                            "Derived Media artifact scan did not return CLEAN: " + scan.verdict());
                }
                validateLineage(connection, derivedArtifact, lineage, true);
                requireUnreferencedDerivedObject(connection, derivedArtifact.objectReference());
                String workspaceId = jobWorkspace(connection, lineage.tenantId(), lineage.jobId());
                insertArtifact(connection, derivedArtifact, scan, "", workspaceId);
                try (PreparedStatement lineageInsert = connection.prepareStatement(
                        "INSERT INTO media_artifact_lineage (tenant_id,derived_artifact_id,derived_version,"
                                + "source_artifact_id,source_version,job_id,processing_profile,rights_decision_id,"
                                + "consent_decision_id,policy_version,admission_status,created_at) "
                                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)")) {
                    lineageInsert.setString(1, lineage.tenantId());
                    lineageInsert.setString(2, derivedArtifact.artifactId());
                    lineageInsert.setString(3, derivedArtifact.version().value());
                    lineageInsert.setString(4, lineage.sourceArtifactId());
                    lineageInsert.setString(5, lineage.sourceVersion().value());
                    lineageInsert.setString(6, lineage.jobId());
                    lineageInsert.setString(7, lineage.profileId());
                    lineageInsert.setString(8, lineage.rightsDecisionId());
                    lineageInsert.setString(9, lineage.consentDecisionId());
                    lineageInsert.setString(10, lineage.policyVersion());
                    lineageInsert.setString(11, "CANDIDATE");
                    lineageInsert.setLong(12, now);
                    lineageInsert.executeUpdate();
                }
                connection.commit();
                return derivedArtifact;
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                RuntimeException operationFailure = failure instanceof RuntimeException runtime
                        ? runtime : databaseFailure("register derived Media artifact", (SQLException) failure);
                cleanupDerivedQuarantineObject(derivedArtifact, operationFailure);
                throw operationFailure;
            }
        } catch (SQLException failure) {
            RuntimeException operationFailure = databaseFailure("open derived Media artifact transaction", failure);
            cleanupDerivedQuarantineObject(derivedArtifact, operationFailure);
            throw operationFailure;
        }
    }

    private void validateLineage(
            Connection connection, MediaArtifact derived, ArtifactLineage lineage, boolean lock) throws SQLException {
        MediaArtifact source = artifactForUpdate(connection, lineage.tenantId(), lineage.sourceArtifactId());
        if (source == null || !source.version().equals(lineage.sourceVersion())) {
            throw new IllegalStateException("Derived artifact source version is missing or stale");
        }
        if (!source.principalId().equals(derived.principalId())) {
            throw new SecurityException("Derived artifact principal does not match its source artifact");
        }
        String suffix = lock ? " FOR UPDATE" : "";
        try (PreparedStatement job = connection.prepareStatement(
                "SELECT artifact_id,expected_artifact_version,provider_id,status FROM media_processing_jobs "
                        + "WHERE tenant_id=? AND job_id=?" + suffix)) {
            job.setString(1, lineage.tenantId());
            job.setString(2, lineage.jobId());
            try (ResultSet result = job.executeQuery()) {
                if (!result.next() || !lineage.sourceArtifactId().equals(result.getString(1))
                        || !lineage.sourceVersion().value().equals(result.getString(2))
                        || !lineage.profileId().equals(result.getString(3))
                        || !("RUNNING".equals(result.getString(4)) || "COMPLETED".equals(result.getString(4)))) {
                    throw new IllegalStateException("Derived artifact lineage does not match a current governed job");
                }
            }
        }
        try (PreparedStatement consent = connection.prepareStatement(
                "SELECT 1 FROM media_consents WHERE tenant_id=? AND consent_id=? AND principal_id=? "
                        + "AND revoked_at IS NULL AND (expires_at IS NULL OR expires_at>?)" + suffix)) {
            consent.setString(1, lineage.tenantId());
            consent.setString(2, lineage.consentDecisionId());
            consent.setString(3, derived.principalId());
            consent.setLong(4, System.currentTimeMillis());
            try (ResultSet result = consent.executeQuery()) {
                if (!result.next()) throw new SecurityException("Derived artifact consent is missing, revoked, or expired");
            }
        }
    }

    private void verifyStoredObject(String reference, long expectedSize, String expectedDigest) {
        String prefix = "s3://" + state.bucket() + "/";
        if (reference == null || !reference.startsWith(prefix) || reference.length() == prefix.length()) {
            throw new SecurityException("Artifact object reference is outside the configured Media bucket");
        }
        String key = reference.substring(prefix.length());
        try (ResponseInputStream<?> object = state.s3().getObject(GetObjectRequest.builder()
                .bucket(state.bucket()).key(key).build())) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            long total = 0;
            int read;
            while (true) {
                if (total > expectedSize) {
                    throw new SecurityException(
                            "Artifact object bytes exceed the declared immutable version size");
                }
                long remaining = expectedSize - total;
                int readLimit = remaining >= buffer.length ? buffer.length : (int) remaining + 1;
                read = object.read(buffer, 0, readLimit);
                if (read == -1) break;
                total = Math.addExact(total, read);
                if (total > expectedSize) {
                    throw new SecurityException(
                            "Artifact object bytes exceed the declared immutable version size");
                }
                digest.update(buffer, 0, read);
            }
            String actual = HexFormat.of().formatHex(digest.digest());
            if (total != expectedSize || !actual.equals(expectedDigest)) {
                throw new SecurityException("Artifact object bytes do not match the declared immutable version");
            }
        } catch (SecurityException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException("Unable to verify exact Media artifact object bytes", failure);
        }
    }

    /** Remove only private, store-owned derived quarantine objects; other keys remain caller-owned. */
    private void cleanupDerivedQuarantineObject(MediaArtifact derivedArtifact, RuntimeException primaryFailure) {
        String key;
        try {
            key = ownedObjectKey(derivedArtifact.tenantId(), derivedArtifact.artifactId(),
                    derivedArtifact.sha256(), derivedArtifact.objectReference());
        } catch (RuntimeException invalidOrUnowned) {
            return;
        }
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                MediaArtifactObjectOwnership.lockTenantMutation(connection, derivedArtifact.tenantId());
                if (!isDerivedObjectReferenced(connection, derivedArtifact.objectReference())) {
                    state.s3().deleteObject(DeleteObjectRequest.builder()
                            .bucket(state.bucket()).key(key).build());
                }
                connection.commit();
            } catch (SQLException | RuntimeException cleanupFailure) {
                rollback(connection, cleanupFailure);
                primaryFailure.addSuppressed(cleanupFailure);
            }
        } catch (SQLException failure) {
            primaryFailure.addSuppressed(databaseFailure("check derived quarantine object ownership", failure));
        } catch (RuntimeException cleanupFailure) {
            primaryFailure.addSuppressed(cleanupFailure);
        }
    }

    private void requireUnreferencedDerivedObject(Connection connection, String reference) throws SQLException {
        if (isDerivedObjectReferenced(connection, reference)) {
            throw new IllegalStateException("Derived Media object key is already referenced by an artifact");
        }
    }

    private static boolean isDerivedObjectReferenced(Connection connection, String reference) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM media_artifacts WHERE object_reference=? LIMIT 1")) {
            statement.setString(1, reference);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    /**
     * Resolve the tenant-scoped artifact only when its stored digest is the caller's captured
     * version. Keep the comparison in SQL so the identity and version check share one read.
     */
    @Override
    public Optional<MediaArtifact> artifact(
            String tenantId, String artifactId, ArtifactVersion expectedVersion) {
        ensureOpen();
        require(tenantId, "tenantId");
        require(artifactId, "artifactId");
        java.util.Objects.requireNonNull(expectedVersion, "expectedVersion");
        try (Connection connection = state.connection()) {
            return readVersionArtifact(connection, tenantId, artifactId, expectedVersion);
        } catch (SQLException failure) {
            throw databaseFailure("read version-pinned Media artifact", failure);
        }
    }

    @Override
    public Optional<MediaArtifact> artifact(String tenantId, String artifactId, ArtifactVersion expectedVersion,
                                           MediaOperationDeadline deadline) {
        deadline.requireRemainingNanos();
        ensureOpen();
        require(tenantId, "tenantId");
        require(artifactId, "artifactId");
        java.util.Objects.requireNonNull(expectedVersion, "expectedVersion");
        try (Connection connection = state.connection(deadline)) {
            deadline.requireRemainingNanos();
            var artifact = readVersionArtifact(connection, tenantId, artifactId, expectedVersion);
            deadline.requireRemainingNanos();
            return artifact;
        } catch (SQLException failure) {
            deadline.requireRemainingNanos();
            throw databaseFailure("read version-pinned Media artifact", failure);
        }
    }

    /** Reads on the caller's connection so a fenced read never needs a second pool slot. */
    private Optional<MediaArtifact> readVersionArtifact(Connection connection, String tenantId, String artifactId,
                                                        ArtifactVersion expectedVersion) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                     "SELECT principal_id,version_id,file_name,content_type,size_bytes,sha256,object_reference,classification,"
                             + "created_at,expires_at,metadata_json FROM media_artifacts "
                             + "WHERE tenant_id=? AND artifact_id=? AND sha256=? AND expires_at>? AND scan_status='CLEAN' "
                             + FORMAT_ADMISSION_PREDICATE)) {
            statement.setString(1, tenantId);
            statement.setString(2, artifactId);
            statement.setString(3, expectedVersion.value().substring("sha256:".length()));
            statement.setLong(4, System.currentTimeMillis());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(readArtifact(tenantId, artifactId, result)) : Optional.empty();
            }
        }
    }

    @Override
    public Optional<ArtifactContentReadReceipt> copyContent(
            String tenantId, String principalId, MediaArtifactVersionReference reference,
            OutputStream target, long maxBytes) throws IOException {
        ensureOpen();
        require(tenantId, "tenantId");
        require(principalId, "principalId");
        java.util.Objects.requireNonNull(reference, "reference");
        java.util.Objects.requireNonNull(target, "target");
        if (maxBytes < 1) throw new IllegalArgumentException("maxBytes must be positive");
        // The same tenant fence protects exact-version bytes from concurrent retention erasure.
        try (Connection fence = state.connection()) {
            fence.setAutoCommit(false);
            try {
                MediaArtifact artifact;
                MediaArtifactObjectOwnership.lockTenantRead(fence, tenantId);
                try (PreparedStatement statement = fence.prepareStatement(
                        "SELECT principal_id,version_id,file_name,content_type,size_bytes,sha256,object_reference,classification,"
                                + "created_at,expires_at,metadata_json FROM media_artifacts "
                                + "WHERE tenant_id=? AND artifact_id=? AND version_id=? AND expires_at>? "
                                + "AND scan_status='CLEAN' " + FORMAT_ADMISSION_PREDICATE)) {
                    statement.setString(1, tenantId);
                    statement.setString(2, reference.artifactId());
                    statement.setString(3, reference.versionId());
                    statement.setLong(4, System.currentTimeMillis());
                    try (ResultSet rows = statement.executeQuery()) {
                        artifact = rows.next() ? readArtifact(tenantId, reference.artifactId(), rows) : null;
                    }
                }
                var receipt = copyArtifactUnderTenantFence(artifact, principalId, target, maxBytes);
                fence.commit();
                return receipt;
            } catch (IOException | RuntimeException failure) {
                try { fence.rollback(); } catch (SQLException rollbackFailure) { failure.addSuppressed(rollbackFailure); }
                throw failure;
            } catch (SQLException failure) {
                try { fence.rollback(); } catch (SQLException rollbackFailure) { failure.addSuppressed(rollbackFailure); }
                throw new IOException("Unable to fence exact Media artifact content read against erasure", failure);
            }
        } catch (SQLException failure) {
            throw new IOException("Unable to open exact Media artifact read fence", failure);
        }
    }

    @Override
    public Optional<ArtifactContentReadReceipt> copyContent(
            String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
            OutputStream target, long maxBytes) throws IOException {
        ensureOpen();
        require(tenantId, "tenantId");
        // Fence publication of verified bytes against retention erasure. Without this fence,
        // a reader can stage an artifact, lose the race to purge (which removes its row and S3
        // object), then publish the staged bytes after purge has returned successfully.
        try (Connection fence = state.connection()) {
            fence.setAutoCommit(false);
            try {
                MediaArtifactObjectOwnership.lockTenantRead(fence, tenantId);
                Optional<ArtifactContentReadReceipt> receipt = copyContentUnderTenantFence(
                        fence, tenantId, principalId, artifactId, expectedVersion, target, maxBytes);
                fence.commit();
                return receipt;
            } catch (IOException | RuntimeException failure) {
                try { fence.rollback(); } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            } catch (SQLException failure) {
                try { fence.rollback(); } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw new IOException("Unable to fence Media artifact content read against erasure", failure);
            }
        } catch (SQLException failure) {
            throw new IOException("Unable to open Media artifact read fence", failure);
        }
    }

    @Override
    public Optional<ArtifactContentReadReceipt> copyContent(
            String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
            OutputStream target, long maxBytes, MediaOperationDeadline deadline) throws IOException {
        deadline.requireRemainingNanos();
        ensureOpen();
        require(tenantId, "tenantId");
        // Fence byte publication against retention erasure while bounding the JDBC lock and every S3 read.
        try (Connection fence = state.connection(deadline)) {
            fence.setAutoCommit(false);
            try {
                MediaArtifactObjectOwnership.lockTenantRead(fence, tenantId);
                Optional<ArtifactContentReadReceipt> receipt = copyContentUnderTenantFence(
                        fence, tenantId, principalId, artifactId, expectedVersion, target, maxBytes, deadline);
                deadline.requireRemainingNanos();
                fence.commit();
                deadline.requireRemainingNanos();
                return receipt;
            } catch (IOException | RuntimeException failure) {
                try { fence.rollback(); } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            } catch (SQLException failure) {
                try { fence.rollback(); } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                deadline.requireRemainingNanos();
                throw new IOException("Unable to fence Media artifact content read against erasure", failure);
            }
        } catch (SQLException failure) {
            deadline.requireRemainingNanos();
            throw new IOException("Unable to open Media artifact read fence", failure);
        }
    }

    private Optional<ArtifactContentReadReceipt> copyContentUnderTenantFence(
            Connection fence, String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
            OutputStream target, long maxBytes) throws IOException, SQLException {
        require(tenantId, "tenantId");
        require(principalId, "principalId");
        require(artifactId, "artifactId");
        java.util.Objects.requireNonNull(expectedVersion, "expectedVersion");
        java.util.Objects.requireNonNull(target, "target");
        if (maxBytes < 1) throw new IllegalArgumentException("maxBytes must be positive");

        MediaArtifact artifact = readVersionArtifact(fence, tenantId, artifactId, expectedVersion).orElse(null);
        return copyArtifactUnderTenantFence(artifact, principalId, target, maxBytes);
    }

    private Optional<ArtifactContentReadReceipt> copyArtifactUnderTenantFence(
            MediaArtifact artifact, String principalId, OutputStream target, long maxBytes) throws IOException {
        if (artifact == null || !artifact.principalId().equals(principalId)) return Optional.empty();
        if (artifact.sizeBytes() > maxBytes) {
            throw new IllegalArgumentException("MEDIA_ARTIFACT_READ_LIMIT: source exceeds the requested byte ceiling");
        }

        String bucketPrefix = "s3://" + state.bucket() + "/";
        if (!artifact.objectReference().startsWith(bucketPrefix)
                || artifact.objectReference().length() == bucketPrefix.length()) {
            throw new SecurityException("Artifact object reference is outside the configured Media bucket");
        }
        String objectKey = artifact.objectReference().substring(bucketPrefix.length());
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
        Path staged = privateStagingFile();
        try {
            long copied = 0;
            byte[] buffer = new byte[64 * 1024];
            try (ResponseInputStream<GetObjectResponse> object = state.s3().getObject(GetObjectRequest.builder()
                    .bucket(state.bucket()).key(objectKey).build());
                 OutputStream staging = Files.newOutputStream(staged, StandardOpenOption.WRITE,
                         StandardOpenOption.TRUNCATE_EXISTING)) {
                int read;
                while ((read = object.read(buffer)) != -1) {
                    copied = Math.addExact(copied, read);
                    if (copied > maxBytes || copied > artifact.sizeBytes()) {
                        throw new IOException("Stored Media artifact exceeded its immutable byte ceiling");
                    }
                    digest.update(buffer, 0, read);
                    staging.write(buffer, 0, read);
                }
            } catch (ArithmeticException overflow) {
                throw new IOException("Media artifact byte count overflow", overflow);
            } catch (RuntimeException failure) {
                throw new IOException("Unable to read exact Media artifact source bytes", failure);
            }
            String actualSha256 = HexFormat.of().formatHex(digest.digest());
            if (copied != artifact.sizeBytes() || !actualSha256.equals(artifact.sha256())) {
                throw new SecurityException("Artifact object bytes do not match the requested immutable version");
            }

            // Only verified bytes are published to the caller. The private staging file also
            // prevents an S3 mutation during the read from leaking an unverified prefix.
            try (InputStream verified = Files.newInputStream(staged)) {
                int read;
                while ((read = verified.read(buffer)) != -1) {
                    target.write(buffer, 0, read);
                }
            }
            return Optional.of(new ArtifactContentReadReceipt(artifact.version(), actualSha256, copied));
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private Optional<ArtifactContentReadReceipt> copyContentUnderTenantFence(
            Connection fence, String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
            OutputStream target, long maxBytes, MediaOperationDeadline deadline) throws IOException, SQLException {
        deadline.requireRemainingNanos();
        require(tenantId, "tenantId");
        require(principalId, "principalId");
        require(artifactId, "artifactId");
        java.util.Objects.requireNonNull(expectedVersion, "expectedVersion");
        java.util.Objects.requireNonNull(target, "target");
        if (maxBytes < 1) throw new IllegalArgumentException("maxBytes must be positive");

        deadline.requireRemainingNanos();
        MediaArtifact artifact = readVersionArtifact(fence, tenantId, artifactId, expectedVersion).orElse(null);
        deadline.requireRemainingNanos();
        if (artifact == null || !artifact.principalId().equals(principalId)) return Optional.empty();
        if (artifact.sizeBytes() > maxBytes) {
            throw new IllegalArgumentException("MEDIA_ARTIFACT_READ_LIMIT: source exceeds the requested byte ceiling");
        }
        String bucketPrefix = "s3://" + state.bucket() + "/";
        if (!artifact.objectReference().startsWith(bucketPrefix)
                || artifact.objectReference().length() == bucketPrefix.length()) {
            throw new SecurityException("Artifact object reference is outside the configured Media bucket");
        }
        String objectKey = artifact.objectReference().substring(bucketPrefix.length());
        Path staged = privateStagingFile();
        try {
            GetObjectRequest request = GetObjectRequest.builder().bucket(state.bucket()).key(objectKey).build();
            StagedObjectRead read = state.s3().getObject(withDeadline(request, deadline),
                    boundedStagingTransformer(staged, artifact.sizeBytes(), maxBytes, deadline));
            deadline.requireRemainingNanos();
            long stagedBytes = Files.size(staged);
            if (stagedBytes != read.bytesCopied() || stagedBytes != artifact.sizeBytes()
                    || !read.sha256().equals(artifact.sha256())) {
                throw new SecurityException("Artifact object bytes do not match the requested immutable version");
            }
            byte[] buffer = new byte[64 * 1024];
            try (InputStream verified = Files.newInputStream(staged)) {
                int count;
                while ((count = verified.read(buffer)) != -1) {
                    deadline.requireRemainingNanos();
                    target.write(buffer, 0, count);
                    deadline.requireRemainingNanos();
                }
            }
            deadline.requireRemainingNanos();
            return Optional.of(new ArtifactContentReadReceipt(expectedVersion, read.sha256(), read.bytesCopied()));
        } catch (ArithmeticException overflow) {
            throw new IOException("Media artifact byte count overflow", overflow);
        } catch (RuntimeException failure) {
            if (failure instanceof MediaOperationDeadline.DeadlineExceededException) throw failure;
            deadline.requireRemainingNanos();
            throw new IOException("Unable to read exact Media artifact source bytes", failure);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private record StagedObjectRead(long bytesCopied, String sha256) { }

    /** Runs the body copy and digest inside the SDK call, where apiCallTimeout also bounds body consumption. */
    private static ResponseTransformer<GetObjectResponse, StagedObjectRead> boundedStagingTransformer(
            Path staged, long expectedBytes, long maxBytes, MediaOperationDeadline deadline) {
        return (response, body) -> {
            deadline.requireRemainingNanos();
            Long contentLength = response.contentLength();
            if (contentLength != null && (contentLength != expectedBytes || contentLength > maxBytes)) {
                throw new IOException("Stored Media artifact response length differs from immutable metadata");
            }
            MessageDigest digest;
            try { digest = MessageDigest.getInstance("SHA-256"); }
            catch (java.security.NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("SHA-256 is unavailable", impossible);
            }
            long copied = 0;
            byte[] buffer = new byte[64 * 1024];
            try (OutputStream output = Files.newOutputStream(staged, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                int count;
                while (true) {
                    deadline.requireRemainingNanos();
                    count = body.read(buffer);
                    if (count == -1) break;
                    copied = Math.addExact(copied, count);
                    if (copied > maxBytes || copied > expectedBytes) {
                        throw new IOException("Stored Media artifact exceeded its immutable byte ceiling");
                    }
                    digest.update(buffer, 0, count);
                    output.write(buffer, 0, count);
                    deadline.requireRemainingNanos();
                }
            }
            if (copied != expectedBytes) {
                throw new IOException("Stored Media artifact byte count differs from immutable metadata");
            }
            return new StagedObjectRead(copied, HexFormat.of().formatHex(digest.digest()));
        };
    }

    @Override public boolean durable() { return true; }
    @Override public boolean productionEligible() { return state.productionEligible(); }
    @Override public boolean ready() { return !closed.get() && state.ready(); }

    private static Path privateStagingFile() throws IOException {
        try {
            return Files.createTempFile("media-artifact-read-", ".tmp",
                    java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                            java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException unsupportedPosixPermissions) {
            return Files.createTempFile("media-artifact-read-", ".tmp");
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            try {
                if (scannerOverride != null) scannerOverride.close();
                for (MediaArtifactScanner scanner : discoveredScanners) scanner.close();
            } finally {
                state.release();
            }
        }
    }

    private static boolean checkpointCoversChunk(UploadRow upload, int chunkIndex, long sizeBytes) {
        return upload.nextChunkIndex() > chunkIndex && upload.bytesReceived() >= sizeBytes;
    }

    private Optional<UploadSession> reconcileFailedChunkWrite(
            String tenantId,
            String uploadId,
            int chunkIndex,
            String objectKey,
            long sizeBytes,
            String digest,
            Exception primaryFailure,
            MediaOperationDeadline deadline) {
        if (deadline != null && deadline.remainingNanos() <= 0) return Optional.empty();
        try (Connection connection = deadline == null ? state.connection() : state.connection(deadline)) {
            connection.setAutoCommit(false);
            try {
                // Serialize ownership reconciliation with a retry of the same deterministic
                // chunk key. Without this row lock, a retry can commit its manifest between
                // our empty-manifest read and DELETE, leaving committed metadata for missing
                // bytes. Keep the lock through exact-key cleanup so the next append either
                // observes the winning manifest or writes after the orphan has been removed.
                UploadRow upload = lockUpload(connection, tenantId, uploadId);
                ChunkRow persisted = chunk(connection, tenantId, uploadId, chunkIndex);
                if (persisted != null) {
                    boolean identityMatches = objectKey.equals(persisted.objectKey())
                            && sizeBytes == persisted.sizeBytes()
                            && digest.equals(persisted.sha256());
                    boolean progressMatches = upload != null && checkpointCoversChunk(upload, chunkIndex, sizeBytes);
                    if (identityMatches && progressMatches) {
                        connection.commit();
                        return Optional.of(upload.session());
                    }
                    primaryFailure.addSuppressed(new IllegalStateException(
                            "Media chunk write outcome is inconsistent after database failure"));
                    connection.commit();
                    return Optional.empty();
                }
                if (upload != null && upload.nextChunkIndex() > chunkIndex) {
                    primaryFailure.addSuppressed(new IllegalStateException(
                            "Media upload progress advanced without persisted chunk metadata"));
                    connection.commit();
                    return Optional.empty();
                }

                try {
                    DeleteObjectRequest delete = DeleteObjectRequest.builder()
                            .bucket(state.bucket())
                            .key(objectKey)
                            .build();
                    state.s3().deleteObject(deadline == null ? delete : withDeadline(delete, deadline));
                } catch (RuntimeException cleanupFailure) {
                    primaryFailure.addSuppressed(new IllegalStateException(
                            "Unable to remove unowned Media chunk after database rollback",
                            cleanupFailure));
                }
                connection.commit();
                return Optional.empty();
            } catch (SQLException | RuntimeException reconciliationFailure) {
                rollback(connection, reconciliationFailure);
                primaryFailure.addSuppressed(new IllegalStateException(
                        "Unable to reconcile Media chunk ownership after database rollback",
                        reconciliationFailure));
                return Optional.empty();
            }
        } catch (SQLException | RuntimeException reconciliationFailure) {
            primaryFailure.addSuppressed(new IllegalStateException(
                    "Unable to reconcile Media chunk ownership after database rollback",
                    reconciliationFailure));
            return Optional.empty();
        }
    }

    private FinalizationClaim claimFinalization(String tenantId, String principalId, String uploadId, boolean privateStage) {
        return claimFinalization(tenantId, principalId, uploadId, privateStage, null, null, null);
    }

    private FinalizationClaim claimFinalization(String tenantId, String principalId, String uploadId,
            boolean privateStage, MediaOperationDeadline deadline, ProviderAttemptContext crossModalAttempt,
            String crossModalWorkspace) {
        String token = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        try (Connection connection = deadline == null ? state.connection() : state.connection(deadline)) {
            connection.setAutoCommit(false);
            try {
                UploadRow row = lockUpload(connection, tenantId, uploadId);
                if (row == null || !row.principalId().equals(principalId)) {
                    throw new IllegalArgumentException("Upload session not found");
                }
                if (crossModalAttempt != null) {
                    validateCrossModalBinding(tenantId, row.contentType(), row.metadata(), row.idempotencyKey(),
                            crossModalWorkspace, crossModalAttempt);
                    if (!java.util.Objects.equals(crossModalWorkspace, row.workspaceId())) {
                        throw new SecurityException("Cross-modal completion workspace does not match its upload");
                    }
                } else if (!privateStage) {
                    rejectReservedOwnerUpload(row.idempotencyKey());
                }
                if (row.status() == UploadStatus.COMPLETED && row.artifactId() != null) {
                    MediaArtifact artifact = artifactForUpdate(connection, tenantId, row.artifactId());
                    if (artifact == null) {
                        throw new IllegalStateException("Completed Media artifact lacks an admitted signature state");
                    }
                    connection.commit();
                    return new FinalizationClaim(row, token, artifact);
                }
                boolean stale = row.status() == UploadStatus.FINALIZING
                        && row.finalizationStartedAt() != null
                        && row.finalizationStartedAt() < now - FINALIZATION_STALE_MILLIS;
                if (row.status() != UploadStatus.OPEN && !stale) {
                    throw new IllegalStateException("Upload is not available for finalization: " + row.status());
                }
                if (row.expiresAt() <= now) {
                    markStatus(connection, tenantId, uploadId, UploadStatus.EXPIRED);
                    connection.commit();
                    throw new IllegalStateException("Upload session expired");
                }
                if (row.bytesReceived() != row.expectedSizeBytes()) {
                    throw new IllegalStateException("Upload size does not match expected size");
                }
                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE media_upload_sessions SET status='FINALIZING',finalization_token=?,"
                                + "finalization_started_at=?,updated_at=? WHERE tenant_id=? AND upload_id=?")) {
                    update.setString(1, token);
                    update.setLong(2, now);
                    update.setLong(3, now);
                    update.setString(4, tenantId);
                    update.setString(5, uploadId);
                    update.executeUpdate();
                }
                connection.commit();
                return new FinalizationClaim(row, token, null);
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("claim Media upload finalization", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open Media finalization transaction", failure);
        }
    }

    record StagedArtifact(FinalizationClaim claim, String finalKey, long size, String digest,
                          ArtifactScanDecision scan, MediaArtifactFormatVerifier.Verification verification,
                          List<ChunkRow> chunks) implements StagedTranscodePackage {
        @Override public String tenantId() { return claim.row().session().tenantId(); }
        @Override public String principalId() { return claim.row().session().principalId(); }
        @Override public String uploadId() { return claim.row().session().uploadId(); }
        @Override public String sha256() { return digest; }
        @Override public long sizeBytes() { return size; }
        @Override public String contentType() { return claim.row().session().contentType(); }
    }

    private ArtifactRowResolution persistArtifact(
            FinalizationClaim claim, String finalKey, long totalBytes, String digest,
            ArtifactScanDecision scan, MediaArtifactFormatVerifier.Verification verification,
            String eventClassification) {
        return persistArtifact(claim, finalKey, totalBytes, digest, scan, verification, eventClassification, null);
    }

    private ArtifactRowResolution persistArtifact(
            FinalizationClaim claim, String finalKey, long totalBytes, String digest,
            ArtifactScanDecision scan, MediaArtifactFormatVerifier.Verification verification,
            String eventClassification, MediaOperationDeadline deadline) {
        try (Connection connection = deadline == null ? state.connection() : state.connection(deadline)) {
            connection.setAutoCommit(false);
            try {
                ArtifactRowResolution result = persistArtifact(connection, claim, finalKey, totalBytes, digest,
                        scan, verification, eventClassification);
                connection.commit();
                return result;
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("persist Media artifact", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open Media artifact transaction", failure);
        }
    }

    private ArtifactRowResolution persistArtifact(
            Connection connection, FinalizationClaim claim, String finalKey, long totalBytes, String digest,
            ArtifactScanDecision scan, MediaArtifactFormatVerifier.Verification verification,
            String eventClassification) throws SQLException {
        String tenantId = claim.row().tenantId();
        String uploadId = claim.row().uploadId();
        String reference = "s3://" + state.bucket() + "/" + finalKey;
        UploadRow current = lockUpload(connection, tenantId, uploadId);
        if (current == null || current.status() != UploadStatus.FINALIZING
                || !claim.token().equals(current.finalizationToken())) {
            throw new IllegalStateException("Media upload finalization ownership changed");
        }
        long now = eventClassification == null
                ? System.currentTimeMillis() : currentDatabaseTime(connection).toEpochMilli();
        Instant fixedExpiry = absoluteExpiry(current.metadata());
        long expiresAt = fixedExpiry == null
                ? Math.addExact(now, current.retentionMillis()) : fixedExpiry.toEpochMilli();
        if (expiresAt <= now) {
            throw new IllegalStateException("Absolute Media artifact expiry elapsed before finalization");
        }
        ArtifactRowResolution artifactRow = resolveOrInsertArtifact(
                connection, current, reference, totalBytes, digest, now, expiresAt, scan);
        MediaArtifact artifact = artifactRow.artifact();
        recordFormatVerification(connection, tenantId, uploadId, artifact.artifactId(), current,
                verification, now);
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE media_upload_sessions SET status='COMPLETED',artifact_id=?,scan_status='CLEAN',"
                        + "scan_policy_version=?,scanner_id=?,scanned_at=?,updated_at=?,"
                        + "finalization_token=NULL,finalization_started_at=NULL "
                        + "WHERE tenant_id=? AND upload_id=? AND finalization_token=?")) {
            update.setString(1, artifact.artifactId());
            update.setString(2, scan.policyId() + "/" + scan.policyVersion());
            update.setString(3, scan.scannerId() + "/" + scan.scannerVersion());
            update.setLong(4, scan.evaluatedAt().toEpochMilli());
            update.setLong(5, now);
            update.setString(6, tenantId);
            update.setString(7, uploadId);
            update.setString(8, claim.token());
            if (update.executeUpdate() != 1) {
                throw new IllegalStateException("Media upload finalization ownership changed");
            }
        }
        if (eventClassification != null && artifactRow.inserted()) {
            MediaLifecycleEvent origin = PostgresqlMediaLifecycleOutboxWriter.findOrigin(
                    connection, state.mapper(), tenantId, "media.upload.started", "upload", uploadId);
            if (origin == null || !current.principalId().equals(origin.principalId())
                    || origin.correlationId().isBlank()) {
                throw new SQLException("persisted upload origin identity is unavailable for artifact completion");
            }
            MediaLifecycleEventIntent intent = new MediaLifecycleEventIntent(
                    "media:media.artifact.completed:" + artifact.artifactId() + ":1",
                    "media.artifact.completed", MediaLifecycleEventIntent.EVENT_VERSION,
                    artifact.tenantId(), current.principalId(), origin.correlationId(), origin.eventId(),
                    "artifact", artifact.artifactId(), 1L,
                    Instant.ofEpochMilli(now), eventClassification, Map.of(
                            "artifactId", artifact.artifactId(),
                            "artifactVersionId", artifact.versionId(),
                            "byteLength", artifact.sizeBytes()));
            PostgresqlMediaLifecycleOutboxWriter.insertIntent(
                    connection, state.mapper(), intent, state.lifecycleIdentifierRedactor());
        }
        return artifactRow;
    }

    private ArtifactScanDecision scan(QuarantinedArtifact artifact) {
        return scan(artifact, null);
    }

    /** Reject a scanner without explicit deadline support before starting durable finalization or S3 work. */
    private void requireDeadlineScannerAvailable(MediaOperationDeadline deadline) {
        deadline.requireRemainingNanos();
        List<MediaArtifactScanner> scanners = configuredScanners();
        if (scanners.size() != 1) {
            throw new IllegalStateException(scanners.isEmpty()
                    ? "No ready Media artifact scanner is admitted"
                    : "Multiple ready Media artifact scanners are ambiguous");
        }
        MediaArtifactScanner selected = scanners.getFirst();
        if (!selected.supportsOperationDeadline()) {
            throw new UnsupportedOperationException(
                    "Selected Media artifact scanner cannot honor the operation deadline");
        }
        if (!selected.ready(deadline)
                || state.productionEligible() && !selected.productionEligible()) {
            throw new IllegalStateException("Selected Media artifact scanner is not admitted");
        }
        deadline.requireRemainingNanos();
    }

    private ArtifactScanDecision scan(QuarantinedArtifact artifact, MediaOperationDeadline deadline) {
        List<MediaArtifactScanner> scanners = configuredScanners();
        if (scanners.size() != 1) {
            throw new IllegalStateException(scanners.isEmpty()
                    ? "No ready Media artifact scanner is admitted"
                    : "Multiple ready Media artifact scanners are ambiguous");
        }
        MediaArtifactScanner scanner = scanners.getFirst();
        if (deadline != null && !scanner.supportsOperationDeadline()) {
            throw new UnsupportedOperationException("Selected Media artifact scanner cannot honor the operation deadline");
        }
        if (!(deadline == null ? scanner.ready() : scanner.ready(deadline))
                || state.productionEligible() && !scanner.productionEligible()) {
            throw new IllegalStateException("Selected Media artifact scanner is not production eligible");
        }
        deadlineSafeCheck(deadline);
        ArtifactScanDecision decision = deadline == null ? scanner.scan(artifact) : scanner.scan(artifact, deadline);
        deadlineSafeCheck(deadline);
        if (!releaseAdmitted(decision, artifact, scanner.productionEligible())) {
            throw new SecurityException("Media artifact scanner returned an expired, mismatched or unverified attestation");
        }
        return decision;
    }

    private static void deadlineSafeCheck(MediaOperationDeadline deadline) {
        if (deadline != null) deadline.requireRemainingNanos();
    }

    private List<MediaArtifactScanner> configuredScanners() {
        return scannerOverride == null ? discoveredScanners : List.of(scannerOverride);
    }

    private void recordScanStatus(
            String tenantId, String uploadId, String token, ArtifactScanDecision scan, String status) {
        recordScanStatus(tenantId, uploadId, token, scan, status, null);
    }

    private void recordScanStatus(String tenantId, String uploadId, String token, ArtifactScanDecision scan,
                                  String status, MediaOperationDeadline deadline) {
        String policy = scan == null ? null : scan.policyId() + "/" + scan.policyVersion();
        String scanner = scan == null ? null : scan.scannerId() + "/" + scan.scannerVersion();
        Long scannedAt = scan == null ? null : scan.evaluatedAt().toEpochMilli();
        try (Connection connection = deadline == null ? state.connection() : state.connection(deadline);
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE media_upload_sessions SET scan_status=?,scan_policy_version=?,scanner_id=?,scanned_at=?,updated_at=? "
                             + "WHERE tenant_id=? AND upload_id=? AND finalization_token=?")) {
            statement.setString(1, status);
            statement.setString(2, policy);
            statement.setString(3, scanner);
            if (scannedAt == null) statement.setNull(4, java.sql.Types.BIGINT);
            else statement.setLong(4, scannedAt);
            statement.setLong(5, System.currentTimeMillis());
            statement.setString(6, tenantId);
            statement.setString(7, uploadId);
            statement.setString(8, token);
            if (statement.executeUpdate() != 1) {
                throw new IllegalStateException(
                        "Media upload finalization ownership changed before scanner status was recorded");
            }
        } catch (SQLException failure) {
            throw databaseFailure("record Media artifact scan status", failure);
        }
    }

    /** Persist a deterministic signature rejection and abort the upload under the finalization token. */
    private void rejectFormatClaim(
            String tenantId, String uploadId, String token, UploadRow upload,
            MediaArtifactFormatVerifier.Verification verification) {
        rejectFormatClaim(tenantId, uploadId, token, upload, verification, null);
    }

    private void rejectFormatClaim(String tenantId, String uploadId, String token, UploadRow upload,
            MediaArtifactFormatVerifier.Verification verification, MediaOperationDeadline deadline) {
        if (deadline != null) deadline.requireRemainingNanos();
        try (Connection connection = deadline == null ? state.connection() : state.connection(deadline)) {
            connection.setAutoCommit(false);
            try {
                UploadRow current = lockUpload(connection, tenantId, uploadId);
                if (current == null || current.status() != UploadStatus.FINALIZING
                        || !token.equals(current.finalizationToken())) {
                    throw new IllegalStateException("Media upload finalization ownership changed");
                }
                long now = System.currentTimeMillis();
                recordFormatVerification(connection, tenantId, uploadId, null, upload, verification, now);
                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE media_upload_sessions SET status='ABORTED',finalization_token=NULL,"
                                + "finalization_started_at=NULL,updated_at=? "
                                + "WHERE tenant_id=? AND upload_id=? AND finalization_token=?")) {
                    update.setLong(1, now);
                    update.setString(2, tenantId);
                    update.setString(3, uploadId);
                    update.setString(4, token);
                    if (update.executeUpdate() != 1) {
                        throw new IllegalStateException("Media upload finalization ownership changed");
                    }
                }
                connection.commit();
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("persist Media format rejection", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open Media format rejection transaction", failure);
        }
    }

    private void recordFormatVerification(
            Connection connection, String tenantId, String uploadId, String artifactId, UploadRow upload,
            MediaArtifactFormatVerifier.Verification verification, long checkedAt) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO media_artifact_format_verifications "
                        + "(tenant_id,upload_id,artifact_id,policy_version,state,claimed_file_name,"
                        + "claimed_content_type,detected_format,detail,checked_at) VALUES (?,?,?,?,?,?,?,?,?,?)")) {
            statement.setString(1, tenantId);
            statement.setString(2, uploadId);
            statement.setString(3, artifactId);
            statement.setString(4, MediaArtifactFormatVerifier.POLICY_VERSION);
            statement.setString(5, verification.state());
            statement.setString(6, upload.fileName());
            statement.setString(7, upload.contentType());
            statement.setString(8, verification.detectedFormat());
            statement.setString(9, verification.detail());
            statement.setLong(10, checkedAt);
            statement.executeUpdate();
        }
    }

    private ArtifactRowResolution resolveOrInsertArtifact(
            Connection connection,
            UploadRow current,
            String reference,
            long totalBytes,
            String digest,
            long now,
            long expiresAt,
            ArtifactScanDecision scan) throws SQLException {
        MediaArtifact existing = artifactByHash(
                connection, current.tenantId(), digest, totalBytes, current, expiresAt);
        if (existing != null) return new ArtifactRowResolution(existing, false);

        MediaArtifact candidate = new MediaArtifact(
                current.tenantId(), current.principalId(), UUID.randomUUID().toString(), MediaArtifact.issueVersionId(),
                current.fileName(), current.contentType(),
                totalBytes, digest, reference, current.classification(), Instant.ofEpochMilli(now),
                Instant.ofEpochMilli(expiresAt), artifactMetadata(current.metadata()));
        Savepoint deduplicationSavepoint = connection.setSavepoint("media_artifact_deduplication");
        try {
            insertArtifact(connection, candidate, scan, current.registrationScope(), current.workspaceId());
            return new ArtifactRowResolution(candidate, true);
        } catch (SQLException failure) {
            if (!duplicateKey(failure)) throw failure;
            connection.rollback(deduplicationSavepoint);
            MediaArtifact concurrent = artifactByHash(
                    connection, current.tenantId(), digest, totalBytes, current, expiresAt);
            if (concurrent == null) throw failure;
            return new ArtifactRowResolution(concurrent, false);
        }
    }

    private CompletedPart uploadPart(String key, String uploadId, int partNumber, byte[] bytes) {
        return uploadPart(key, uploadId, partNumber, bytes, null);
    }

    private CompletedPart uploadPart(String key, String uploadId, int partNumber, byte[] bytes,
                                     MediaOperationDeadline deadline) {
        if (partNumber < 1 || partNumber > MAX_MULTIPART_PARTS) {
            throw new IllegalStateException("Artifact exceeds the S3 multipart part-count limit");
        }
        UploadPartRequest part = UploadPartRequest.builder()
                        .bucket(state.bucket()).key(key).uploadId(uploadId).partNumber(partNumber)
                        .contentLength((long) bytes.length).build();
        var response = state.s3().uploadPart(deadline == null ? part : withDeadline(part, deadline),
                RequestBody.fromBytes(bytes));
        return CompletedPart.builder().partNumber(partNumber).eTag(response.eTag()).build();
    }

    @SuppressWarnings("unchecked")
    private static <T extends AwsRequest> T withDeadline(T request, MediaOperationDeadline deadline) {
        Duration timeout = deadline.requireRemainingDuration();
        return (T) request.toBuilder().overrideConfiguration(configuration ->
                configuration.apiCallTimeout(timeout)).build();
    }

    static <T extends AwsRequest> T withDeadlineForScanner(T request, MediaOperationDeadline deadline) {
        return withDeadline(request, deadline);
    }

    private static boolean canContinue(MediaOperationDeadline deadline) {
        return deadline == null || deadline.remainingNanos() > 0;
    }

    private List<ChunkRow> chunks(String tenantId, String uploadId) {
        return chunks(tenantId, uploadId, null);
    }

    private List<ChunkRow> chunks(String tenantId, String uploadId, MediaOperationDeadline deadline) {
        try (Connection connection = deadline == null ? state.connection() : state.connection(deadline)) {
            return chunks(connection, tenantId, uploadId);
        } catch (SQLException failure) {
            throw databaseFailure("open Media upload chunk read", failure);
        }
    }

    private List<ChunkRow> chunks(Connection connection, String tenantId, String uploadId) throws SQLException {
        List<ChunkRow> values = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT chunk_index,object_key,size_bytes,sha256 FROM media_upload_chunks "
                        + "WHERE tenant_id=? AND upload_id=? ORDER BY chunk_index")) {
            statement.setString(1, tenantId);
            statement.setString(2, uploadId);
            try (ResultSet result = statement.executeQuery()) {
                int expected = 0;
                while (result.next()) {
                    int index = result.getInt(1);
                    if (index != expected++) throw new IllegalStateException("Media upload chunk manifest is not contiguous");
                    String objectKey = result.getString(2);
                    if (!chunkKey(tenantId, uploadId, index).equals(objectKey)) {
                        throw new IllegalStateException("Media upload chunk manifest contains an unexpected object key");
                    }
                    values.add(new ChunkRow(index, objectKey, result.getLong(3), result.getString(4)));
                }
            }
            return List.copyOf(values);
        }
    }

    private void deleteChunks(String tenantId, String uploadId, List<ChunkRow> chunks) {
        deleteChunks(tenantId, uploadId, chunks, null);
    }

    private void deleteChunks(String tenantId, String uploadId, List<ChunkRow> chunks,
                              MediaOperationDeadline deadline) {
        // Validate the complete manifest before issuing any S3 deletes. The database row is the
        // ownership record, but its key must still match this tenant/upload/index to prevent a
        // malformed row from directing cleanup at another object's key in the shared bucket.
        for (ChunkRow chunk : chunks) {
            if (!chunkKey(tenantId, uploadId, chunk.index()).equals(chunk.objectKey())) {
                throw new IllegalStateException("Media upload chunk manifest contains an unexpected object key");
            }
        }
        for (ChunkRow chunk : chunks) {
            if (deadline != null && deadline.remainingNanos() <= 0) return;
            try {
                DeleteObjectRequest delete = DeleteObjectRequest.builder()
                        .bucket(state.bucket()).key(chunk.objectKey()).build();
                state.s3().deleteObject(deadline == null ? delete : withDeadline(delete, deadline));
            } catch (RuntimeException ignored) {
                // Final artifact and metadata are already durable; lifecycle cleanup may retry orphan removal.
            }
        }
    }

    /**
     * Physically remove staged bytes for a rejected upload, then remove their ownership manifest.
     * If any S3 deletion fails, the manifest remains available to expiration maintenance for retry.
     */
    private void cleanupRejectedFinalization(String tenantId, String uploadId, String token, String finalKey) {
        cleanupRejectedFinalization(tenantId, uploadId, token, finalKey, null);
    }

    private void cleanupRejectedFinalization(String tenantId, String uploadId, String token, String finalKey,
                                             MediaOperationDeadline deadline) {
        if (deadline != null) deadline.requireRemainingNanos();
        try (Connection connection = deadline == null ? state.connection() : state.connection(deadline)) {
            connection.setAutoCommit(false);
            try {
                UploadRow current = lockUpload(connection, tenantId, uploadId);
                if (current == null || current.status() != UploadStatus.FINALIZING
                        || !token.equals(current.finalizationToken())
                        || !"REJECTED".equals(current.scanStatus())) {
                    throw new IllegalStateException(
                            "Media upload finalization ownership changed before rejected-object cleanup");
                }
                List<ChunkRow> stagedChunks = chunks(connection, tenantId, uploadId);
                for (ChunkRow chunk : stagedChunks) {
                    if (!chunkKey(tenantId, uploadId, chunk.index()).equals(chunk.objectKey())) {
                        throw new IllegalStateException("Media upload chunk manifest contains an unexpected object key");
                    }
                }
                // Keep the row lock through external deletes. A newer finalizer cannot replace
                // this token and publish bytes while this rejected cleanup is in flight.
                DeleteObjectRequest finalDelete = DeleteObjectRequest.builder()
                        .bucket(state.bucket()).key(finalKey).build();
                state.s3().deleteObject(deadline == null ? finalDelete : withDeadline(finalDelete, deadline));
                for (ChunkRow chunk : stagedChunks) {
                    DeleteObjectRequest chunkDelete = DeleteObjectRequest.builder()
                            .bucket(state.bucket()).key(chunk.objectKey()).build();
                    state.s3().deleteObject(deadline == null ? chunkDelete : withDeadline(chunkDelete, deadline));
                }
                try (PreparedStatement deleteChunks = connection.prepareStatement(
                        "DELETE FROM media_upload_chunks WHERE tenant_id=? AND upload_id=?")) {
                    deleteChunks.setString(1, tenantId);
                    deleteChunks.setString(2, uploadId);
                    deleteChunks.executeUpdate();
                }
                try (PreparedStatement abort = connection.prepareStatement(
                        "UPDATE media_upload_sessions SET status='ABORTED',finalization_token=NULL,"
                                + "finalization_started_at=NULL,updated_at=? WHERE tenant_id=? AND upload_id=? "
                                + "AND status='FINALIZING' AND finalization_token=? AND scan_status='REJECTED'")) {
                    abort.setLong(1, System.currentTimeMillis());
                    abort.setString(2, tenantId);
                    abort.setString(3, uploadId);
                    abort.setString(4, token);
                    if (abort.executeUpdate() != 1) {
                        throw new IllegalStateException(
                                "Media upload finalization ownership changed before rejected cleanup commit");
                    }
                }
                connection.commit();
            } catch (SQLException | RuntimeException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("clean rejected Media upload finalization", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open rejected Media finalization cleanup transaction", failure);
        }
    }

    private void deleteFinalObjectBestEffort(String objectKey) {
        try {
            state.s3().deleteObject(DeleteObjectRequest.builder().bucket(state.bucket()).key(objectKey).build());
        } catch (RuntimeException ignored) {
            // The database's existing artifact reference is already durable. Replays derive this
            // exact upload-owned key and retry cleanup without changing the committed result.
        }
    }

    private void deleteFinalObjectBestEffort(String objectKey, MediaOperationDeadline deadline) {
        if (deadline != null && deadline.remainingNanos() <= 0) return;
        try {
            DeleteObjectRequest request = DeleteObjectRequest.builder().bucket(state.bucket()).key(objectKey).build();
            state.s3().deleteObject(deadline == null ? request : withDeadline(request, deadline));
        } catch (RuntimeException ignored) {
            // The database's existing artifact reference is already durable. Replays derive this
            // exact upload-owned key and retry cleanup without changing the committed result.
        }
    }

    private String ownedObjectKey(String tenantId, String artifactId, String sha256, String reference) {
        return MediaArtifactObjectOwnership.tenantOwnedDerivedKey(
                reference, state.bucket(), state.key("quarantine/derived/"), tenantId, artifactId, sha256);
    }

    private UploadRow lockUpload(Connection connection, String tenantId, String uploadId) throws SQLException {
        return readUpload(connection, tenantId, uploadId, true);
    }

    private UploadRow readUploadByIdempotencyKey(
            Connection connection, String tenantId, String principalId, String idempotencyKey, boolean lock)
            throws SQLException {
        String sql = "SELECT upload_id FROM media_upload_sessions "
                + "WHERE tenant_id=? AND principal_id=? AND idempotency_key=?"
                + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, principalId);
            statement.setString(3, idempotencyKey);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? readUpload(connection, tenantId, result.getString(1), false) : null;
            }
        }
    }

    private UploadRow readUpload(Connection connection, String tenantId, String uploadId, boolean lock)
            throws SQLException {
        String sql = "SELECT principal_id,file_name,content_type,expected_size_bytes,expected_sha256,classification,"
                + "retention_millis,created_at,expires_at,bytes_received,next_chunk_index,status,metadata_json,"
                + "artifact_id,finalization_token,finalization_started_at,idempotency_key,request_fingerprint,scan_status,"
                + "delivery_package_registration,workspace_id "
                + "FROM media_upload_sessions "
                + "WHERE tenant_id=? AND upload_id=?" + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, uploadId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return null;
                Long finalizationStarted = result.getObject("finalization_started_at") == null
                        ? null : result.getLong("finalization_started_at");
                return new UploadRow(
                        tenantId, uploadId, result.getString("principal_id"), result.getString("file_name"), result.getString("content_type"),
                        result.getLong("expected_size_bytes"), result.getString("expected_sha256"),
                        result.getString("classification"), result.getLong("retention_millis"),
                        result.getLong("created_at"), result.getLong("expires_at"),
                        result.getLong("bytes_received"), result.getInt("next_chunk_index"),
                        UploadStatus.valueOf(result.getString("status")),
                        objectMap(result.getString("metadata_json")), result.getString("artifact_id"),
                        result.getString("finalization_token"), finalizationStarted,
                        result.getString("idempotency_key"), result.getString("request_fingerprint"),
                        result.getString("scan_status"), result.getBoolean("delivery_package_registration"),
                        result.getString("workspace_id"));
            }
        }
    }

    private ChunkRow chunk(Connection connection, String tenantId, String uploadId, int index)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT object_key,size_bytes,sha256 FROM media_upload_chunks "
                        + "WHERE tenant_id=? AND upload_id=? AND chunk_index=?")) {
            statement.setString(1, tenantId);
            statement.setString(2, uploadId);
            statement.setInt(3, index);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? new ChunkRow(index, result.getString(1), result.getLong(2), result.getString(3)) : null;
            }
        }
    }

    private void insertArtifact(
            Connection connection, MediaArtifact artifact, ArtifactScanDecision scan) throws SQLException {
        insertArtifact(connection, artifact, scan, "");
    }

    private void insertArtifact(
            Connection connection, MediaArtifact artifact, ArtifactScanDecision scan, String registrationScope)
            throws SQLException {
        insertArtifact(connection, artifact, scan, registrationScope, null);
    }

    private void insertArtifact(
            Connection connection, MediaArtifact artifact, ArtifactScanDecision scan, String registrationScope,
            String workspaceId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO media_artifacts "
                        + "(tenant_id,artifact_id,principal_id,version_id,file_name,content_type,size_bytes,sha256,object_reference,"
                        + "classification,created_at,expires_at,metadata_json,scan_status,scan_policy_version,scanner_id,scanned_at,"
                        + "registration_scope,workspace_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,'CLEAN',?,?,?,?,?)")) {
            statement.setString(1, artifact.tenantId());
            statement.setString(2, artifact.artifactId());
            statement.setString(3, artifact.principalId());
            statement.setString(4, artifact.versionId());
            statement.setString(5, artifact.fileName());
            statement.setString(6, artifact.contentType());
            statement.setLong(7, artifact.sizeBytes());
            statement.setString(8, artifact.sha256());
            statement.setString(9, artifact.objectReference());
            statement.setString(10, artifact.classification());
            statement.setLong(11, artifact.createdAt().toEpochMilli());
            statement.setLong(12, artifact.expiresAt().toEpochMilli());
            statement.setString(13, json(artifact.metadata()));
            statement.setString(14, scan.policyId() + "/" + scan.policyVersion());
            statement.setString(15, scan.scannerId() + "/" + scan.scannerVersion());
            statement.setLong(16, scan.evaluatedAt().toEpochMilli());
            statement.setString(17, registrationScope);
            statement.setString(18, workspaceId);
            statement.executeUpdate();
        }
    }

    private static String jobWorkspace(Connection connection, String tenantId, String jobId) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT workspace_id FROM media_processing_jobs WHERE tenant_id=? AND job_id=?")) {
            query.setString(1, tenantId);
            query.setString(2, jobId);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) throw new SQLException("derived artifact parent job is unavailable");
                String workspaceId = row.getString(1);
                if (row.next()) throw new SQLException("derived artifact parent job identity is ambiguous");
                return workspaceId;
            }
        }
    }

    private MediaArtifact artifactByHash(
            Connection connection,
            String tenantId,
            String digest,
            long size,
            UploadRow requested,
            long requiredExpiresAt) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT artifact_id,file_name,content_type,object_reference,classification,created_at,expires_at,"
                        + "metadata_json,scan_status,version_id FROM media_artifacts "
                        + "WHERE tenant_id=? AND principal_id=? AND sha256=? AND size_bytes=? AND registration_scope=? FOR UPDATE")) {
            statement.setString(1, tenantId);
            statement.setString(2, requested.principalId());
            statement.setString(3, digest);
            statement.setLong(4, size);
            statement.setString(5, requested.registrationScope());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return null;
                if (!"CLEAN".equals(result.getString("scan_status"))) {
                    throw new IllegalStateException("Existing byte-identical Media artifact is not currently scan-verified");
                }
                MediaArtifact existing = new MediaArtifact(
                        tenantId, requested.principalId(), result.getString("artifact_id"), result.getString("version_id"),
                        result.getString("file_name"),
                        result.getString("content_type"), size, digest, result.getString("object_reference"),
                        result.getString("classification"), Instant.ofEpochMilli(result.getLong("created_at")),
                        Instant.ofEpochMilli(result.getLong("expires_at")),
                        objectMap(result.getString("metadata_json")));
                List<String> conflicts = new ArrayList<>();
                if (!existing.fileName().equals(requested.fileName())) conflicts.add("fileName");
                if (!existing.contentType().equals(requested.contentType())) conflicts.add("contentType");
                if (!existing.classification().equals(requested.classification())) conflicts.add("classification");
                if (!existing.purpose().equals(requested.session().purpose())) conflicts.add("purpose");
                if (!existing.metadata().equals(artifactMetadata(requested.metadata()))) conflicts.add("metadata");
                Instant fixedExpiry = absoluteExpiry(requested.metadata());
                if (fixedExpiry != null) {
                    if (!existing.expiresAt().equals(fixedExpiry)) conflicts.add("absoluteExpiry");
                } else if (existing.expiresAt().toEpochMilli() + DEDUP_RETENTION_TOLERANCE_MILLIS
                        < requiredExpiresAt) conflicts.add("retention");
                if (!conflicts.isEmpty()) {
                    throw new IllegalStateException(
                            "Media artifact byte identity conflicts with governed metadata: "
                                    + String.join(",", conflicts));
                }
                return existing;
            }
        }
    }

    private MediaArtifact artifactForUpdate(Connection connection, String tenantId, String artifactId)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT principal_id,version_id,file_name,content_type,size_bytes,sha256,object_reference,classification,created_at,"
                        + "expires_at,metadata_json,scan_status FROM media_artifacts WHERE tenant_id=? AND artifact_id=? "
                        + FORMAT_ADMISSION_PREDICATE + " FOR UPDATE")) {
            statement.setString(1, tenantId);
            statement.setString(2, artifactId);
            try (ResultSet result = statement.executeQuery()) {
                if (result.next()) {
                    if (!"CLEAN".equals(result.getString("scan_status"))) {
                        throw new IllegalStateException("Media source artifact has no clean scan attestation");
                    }
                    return Optional.of(readArtifact(tenantId, artifactId, result)).orElse(null);
                }
                return null;
            }
        }
    }

    private MediaArtifact readArtifact(String tenantId, String artifactId, ResultSet result) throws SQLException {
        long sizeBytes = result.getLong("size_bytes");
        if (sizeBytes < 1 || sizeBytes > MediaRuntimeContracts.MAX_ARTIFACT_READBACK_SIZE_BYTES) {
            throw new IllegalStateException("Persisted Media artifact size exceeds the readback contract");
        }
        return new MediaArtifact(
                tenantId, result.getString("principal_id"), artifactId, result.getString("version_id"),
                result.getString("file_name"), result.getString("content_type"),
                sizeBytes, result.getString("sha256"), result.getString("object_reference"),
                result.getString("classification"), Instant.ofEpochMilli(result.getLong("created_at")),
                Instant.ofEpochMilli(result.getLong("expires_at")), objectMap(result.getString("metadata_json")));
    }

    private void markStatus(Connection connection, String tenantId, String uploadId, UploadStatus status)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE media_upload_sessions SET status=?,updated_at=? WHERE tenant_id=? AND upload_id=?")) {
            statement.setString(1, status.name());
            statement.setLong(2, System.currentTimeMillis());
            statement.setString(3, tenantId);
            statement.setString(4, uploadId);
            statement.executeUpdate();
        }
    }

    private void markAborted(String tenantId, String uploadId, String token) {
        updateFinalizationState(tenantId, uploadId, token, UploadStatus.ABORTED);
    }

    private void markAborted(String tenantId, String uploadId, String token, MediaOperationDeadline deadline) {
        updateFinalizationState(tenantId, uploadId, token, UploadStatus.ABORTED, deadline);
    }

    private void releaseFinalization(String tenantId, String uploadId, String token) {
        releaseFinalization(tenantId, uploadId, token, null);
    }

    private void releaseFinalization(String tenantId, String uploadId, String token, MediaOperationDeadline deadline) {
        updateFinalizationState(tenantId, uploadId, token, UploadStatus.OPEN, deadline);
    }

    private void updateFinalizationState(
            String tenantId, String uploadId, String token, UploadStatus status) {
        updateFinalizationState(tenantId, uploadId, token, status, null);
    }

    private void updateFinalizationState(String tenantId, String uploadId, String token, UploadStatus status,
                                         MediaOperationDeadline deadline) {
        try (Connection connection = deadline == null ? state.connection() : state.connection(deadline);
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE media_upload_sessions SET status=?,finalization_token=NULL,"
                             + "finalization_started_at=NULL,updated_at=? "
                             + "WHERE tenant_id=? AND upload_id=? AND finalization_token=?")) {
            statement.setString(1, status.name());
            statement.setLong(2, System.currentTimeMillis());
            statement.setString(3, tenantId);
            statement.setString(4, uploadId);
            statement.setString(5, token);
            statement.executeUpdate();
        } catch (SQLException failure) {
            throw databaseFailure("release Media upload finalization", failure);
        }
    }

    private String chunkKey(String tenantId, String uploadId, int index) {
        return state.key("uploads/" + opaque(tenantId) + "/" + uploadId + "/chunks/" + index);
    }

    private String artifactKey(String tenantId, String uploadId, String digest) {
        // DB registration is the only publication boundary. Scanner-unavailable objects remain
        // under a private quarantine prefix and cannot be reached through artifact lookup.
        return state.key("quarantine/finalized/" + opaque(tenantId) + "/" + uploadId + "/" + digest);
    }

    private static String opaque(String value) {
        return MediaArtifactObjectOwnership.opaque(value);
    }

    static String safeFileName(String value) {
        require(value, "fileName");
        // A display name is never a path. Reject both separator styles so this rule is stable
        // across hosts and does not turn traversal input into an apparently valid name.
        if (value.indexOf('/') >= 0 || value.indexOf('\\') >= 0 || value.equals(".") || value.equals("..")
                || value.indexOf('\0') >= 0 || value.indexOf(':') >= 0) {
            throw new IllegalArgumentException("fileName must be a plain file name without path components");
        }
        String normalized = value.replaceAll("[\\r\\n]", "_").trim();
        if (normalized.isBlank() || normalized.equals(".") || normalized.equals("..")) {
            throw new IllegalArgumentException("fileName is invalid");
        }
        return normalized;
    }

    private String json(Object value) {
        try { return state.mapper().writeValueAsString(value); }
        catch (Exception failure) { throw new IllegalArgumentException("Media metadata is not serializable", failure); }
    }

    private Map<String, Object> objectMap(String json) {
        try { return state.mapper().readValue(json, new TypeReference<>() { }); }
        catch (Exception failure) { throw new IllegalStateException("Stored Media metadata is malformed", failure); }
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("Media artifact store is closed");
        if (!state.configured()) throw new IllegalStateException("Media AWS/PostgreSQL providers are not configured");
    }

    private static boolean duplicateKey(SQLException failure) {
        return "23505".equals(failure.getSQLState());
    }

    private static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception failure) { throw new IllegalStateException("SHA-256 is unavailable", failure); }
    }

    private static void require(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
    }

    private static void rollback(Connection connection, Exception failure) {
        try { connection.rollback(); } catch (SQLException rollbackFailure) { failure.addSuppressed(rollbackFailure); }
    }

    private static IllegalStateException databaseFailure(String operation, SQLException failure) {
        return new IllegalStateException("Unable to " + operation, failure);
    }

    private record ChunkRow(int index, String objectKey, long sizeBytes, String sha256) { }
    private record FinalizationClaim(UploadRow row, String token, MediaArtifact existingArtifact) { }
    private record ArtifactRowResolution(MediaArtifact artifact, boolean inserted) { }
    private record UploadRow(
            String tenantId, String uploadId, String principalId, String fileName, String contentType,
            long expectedSizeBytes, String expectedSha256, String classification, long retentionMillis,
            long createdAt, long expiresAt, long bytesReceived, int nextChunkIndex, UploadStatus status,
            Map<String, Object> metadata, String artifactId, String finalizationToken,
            Long finalizationStartedAt, String idempotencyKey, String requestFingerprint, String scanStatus,
            boolean deliveryPackage, String workspaceId) {
        String registrationScope() {
            return deliveryPackage || idempotencyKey != null && (idempotencyKey.startsWith(CREDIT_UPLOAD_PREFIX)
                    || idempotencyKey.startsWith(CROSS_MODAL_UPLOAD_PREFIX))
                    ? uploadId : "";
        }
        UploadSession session() {
            return new UploadSession(uploadId, tenantId, principalId, fileName, contentType, expectedSizeBytes,
                    expectedSha256, classification, java.time.Duration.ofMillis(retentionMillis), Instant.ofEpochMilli(createdAt),
                    Instant.ofEpochMilli(expiresAt), bytesReceived, nextChunkIndex, status,
                    publicUploadMetadata(metadata));
        }
        UploadRow withProgress(long bytes, int next) {
            return new UploadRow(tenantId, uploadId, principalId, fileName, contentType, expectedSizeBytes,
                    expectedSha256, classification, retentionMillis, createdAt, expiresAt, bytes, next,
                    status, metadata, artifactId, finalizationToken, finalizationStartedAt,
                    idempotencyKey, requestFingerprint, scanStatus, deliveryPackage, workspaceId);
        }
    }

    private static Map<String, Object> persistedUploadMetadata(UploadRequest request) {
        Map<String, Object> metadata = new LinkedHashMap<>(request.metadata());
        if (request.absoluteExpiresAt() != null) {
            if (metadata.containsKey(ABSOLUTE_EXPIRY_METADATA_KEY)) {
                throw new IllegalArgumentException("upload metadata contains a reserved runtime field");
            }
            metadata.put(ABSOLUTE_EXPIRY_METADATA_KEY, request.absoluteExpiresAt().toEpochMilli());
        }
        return Map.copyOf(metadata);
    }

    private static Instant absoluteExpiry(Map<String, Object> metadata) {
        Object value = metadata.get(ABSOLUTE_EXPIRY_METADATA_KEY);
        if (value == null) return null;
        if (!(value instanceof Number number)) {
            throw new IllegalStateException("Persisted absolute Media expiry is malformed");
        }
        try {
            return Instant.ofEpochMilli(new java.math.BigDecimal(number.toString()).longValueExact());
        } catch (RuntimeException malformed) {
            throw new IllegalStateException("Persisted absolute Media expiry is malformed", malformed);
        }
    }

    private static Map<String, Object> publicUploadMetadata(Map<String, Object> metadata) {
        if (!metadata.containsKey(ABSOLUTE_EXPIRY_METADATA_KEY)) return metadata;
        Map<String, Object> publicMetadata = new LinkedHashMap<>(metadata);
        publicMetadata.remove(ABSOLUTE_EXPIRY_METADATA_KEY);
        return Map.copyOf(publicMetadata);
    }

    private static Map<String, Object> artifactMetadata(Map<String, Object> metadata) {
        return publicUploadMetadata(metadata);
    }
}
