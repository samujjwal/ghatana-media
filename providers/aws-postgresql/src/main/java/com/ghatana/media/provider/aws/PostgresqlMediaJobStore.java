package com.ghatana.media.provider.aws;

import tools.jackson.core.type.TypeReference;
import com.ghatana.media.runtime.MediaRuntimeContracts;
import com.ghatana.media.runtime.MediaJobResultSanitizer;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobLease;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobAttemptStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.StartedJobAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStoreConflictException;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobFinalizationDeadlineExceededException;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobListUnavailableException;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobListSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.SttSubmissionSnapshot;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot.DispatchAuthority;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot.ReservationFacts;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.media.runtime.MediaRuntimeContracts.ChildCleanupContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptStart;
import com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeActivation;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptIdentity;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptObservation;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptExecutionKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeOperationSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifactKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.RecoveryCursor;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaAttemptId;
import com.ghatana.media.runtime.MediaUploadRequestFingerprint;
import com.ghatana.media.runtime.MediaRecorderRenderContracts;
import com.ghatana.media.runtime.MediaJ18RenderContracts;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.CurrentRightsReadback;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.CompanionArtifactFinalizationEvidence;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.CompanionArtifactResult;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.CompanionRegistrationReceiptRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.DecoderProbeEvidence;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.FinalizationEvidence;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.JobRevisionRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.PlanIdentityRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RecorderRenderResult;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RegistrationReceiptRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RenderPurposeBinding;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.ResultAuthorityRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.SourceRightsDecisionRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.UploadReceiptIdentity;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.VerifiedCaptionWebVttCompanion;
import com.ghatana.media.provider.aws.PostgresqlMediaReconciliationLedger.Claim;
import com.ghatana.media.provider.aws.PostgresqlMediaReconciliationLedger.ClaimRequest;
import com.ghatana.media.provider.aws.PostgresqlMediaReconciliationLedger.CompletedReceipt;
import com.ghatana.media.provider.aws.PostgresqlMediaReconciliationLedger.TerminalPackage;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * PostgreSQL-backed idempotent and optimistic Media processing job store.
 *
 * @doc.type class
 * @doc.purpose Provide Postgresql Media Job Store behavior
 * @doc.layer product
 * @doc.pattern Repository
 */
public final class PostgresqlMediaJobStore implements MediaJobStore {
    private static final String LEGACY_REQUEST_IDENTITY_SCOPE = "TENANT_REQUEST";
    private static final String CANONICAL_RENDER_REQUEST_IDENTITY_SCOPE = "TENANT_PRINCIPAL";
    private static final int REQUEST_IDENTITY_VERSION = 1;
    private static final int JOB_LIST_QUERY_DEADLINE_MS = 5_000;
    private static final String JOB_LIST_SNAPSHOT_SQL =
            "WITH observation AS MATERIALIZED ("
                    + "SELECT txid_current_snapshot()::text AS read_snapshot, clock_timestamp() AS observed_at), "
                    + "scoped_jobs AS MATERIALIZED (SELECT job_id,request_id,principal_id,artifact_id,job_type,"
                    + "provider_id,status,created_at,started_at,completed_at,result_json,failure_code,version,"
                    + "expected_artifact_version,COALESCE(NULLIF(request_fingerprint,''),submission_digest) "
                    + "AS job_fingerprint,canonical_target_operation_ref,canonical_target_operation_version,"
                    + "render_submission_snapshot FROM media_processing_jobs WHERE tenant_id=? AND principal_id=? "
                    + "ORDER BY created_at DESC,job_id LIMIT ?) "
                    + "SELECT observation.read_snapshot,observation.observed_at,scoped_jobs.* FROM observation "
                    + "LEFT JOIN scoped_jobs ON TRUE ORDER BY scoped_jobs.created_at DESC,scoped_jobs.job_id";
    private static final String ABSOLUTE_EXPIRY_METADATA_KEY = "__mediaRuntimeAbsoluteExpiresAtEpochMillis";
    private static final String UNKNOWN_RENDER_RECONCILIATION_OWNER_PREFIX = "media-recorder-render-reconcile-";
    private static final String SCENE_TEXT_OBSERVATION_CREATE_V1 =
            "media.operation.capability.media-vision-scene-text-observation-create";
    private static final String SCENE_TEXT_REGION_TRACK_V1 =
            "media.operation.capability.media-vision-scene-text-region-track";
    private static final String SCENE_TEXT_OBSERVATION_MEDIA_TYPE =
            "application/vnd.ghatana.media.scene-text-observation+json";
    private static final long SCENE_TEXT_OBSERVATION_MAX_BYTES = 65_536L;
    private static final String MULTIMODAL_RESULT_ARTIFACT_TYPE =
            "source-grounded-cross-modal-result-with-provenance-and-uncertainty";
    private static final String MULTIMODAL_RESULT_CONTENT_SCHEMA_REF =
            "media.multimodal.result-content.cross-modal.v1";
    private static final String MULTIMODAL_RESULT_MEDIA_TYPE = "application/json";
    private static final Set<String> VISION_V1_TYPED_INLINE_EMPTY_OUTPUT_OPERATION_REFS = Set.of(
            "media.operation.capability.media-vision-detect",
            "media.operation.capability.media-vision-classify",
            "media.operation.capability.media-vision-segment-image",
            "media.operation.capability.media-vision-segment-video",
            "media.operation.capability.media-vision-track-object",
            "media.operation.capability.media-vision-track-point",
            "media.operation.capability.media-vision-estimate-optical-flow",
            "media.operation.capability.media-vision-estimate-depth",
            "media.operation.capability.media-vision-estimate-surface-normals",
            "media.operation.capability.media-vision-estimate-human-pose",
            "media.operation.capability.media-vision-estimate-hand-pose",
            "media.operation.capability.media-vision-estimate-face-landmarks",
            "media.operation.capability.media-vision-analyze-expression",
            "media.operation.capability.media-vision-analyze-gaze",
            "media.operation.capability.media-vision-matte-foreground-background",
            "media.operation.capability.media-vision-segment-motion",
            "media.operation.capability.media-vision-estimate-saliency",
            "media.operation.capability.media-vision-classify-scene",
            "media.operation.capability.media-vision-detect-shot-boundary",
            "media.operation.capability.media-vision-estimate-camera-motion");
    private static final Set<String> VISION_V1_MAPPED_OUTPUT_OPERATION_REFS = Set.of(
            "media.operation.capability.media-vision-detect",
            "media.operation.capability.media-vision-classify",
            "media.operation.capability.media-vision-segment-image",
            "media.operation.capability.media-vision-segment-video",
            "media.operation.capability.media-vision-track-object",
            "media.operation.capability.media-vision-track-point",
            "media.operation.capability.media-vision-estimate-optical-flow",
            "media.operation.capability.media-vision-estimate-depth",
            "media.operation.capability.media-vision-estimate-surface-normals",
            "media.operation.capability.media-vision-estimate-human-pose",
            "media.operation.capability.media-vision-estimate-hand-pose",
            "media.operation.capability.media-vision-estimate-face-landmarks",
            "media.operation.capability.media-vision-analyze-expression",
            "media.operation.capability.media-vision-analyze-gaze",
            "media.operation.capability.media-vision-matte-foreground-background",
            "media.operation.capability.media-vision-segment-motion",
            "media.operation.capability.media-vision-estimate-saliency",
            "media.operation.capability.media-vision-classify-scene",
            "media.operation.capability.media-vision-detect-shot-boundary",
            "media.operation.capability.media-vision-estimate-camera-motion",
            "media.operation.capability.media-vision-scene-text-region-track",
            "media.operation.capability.media-vision-scene-text-observation-create");
    private static final Set<String> VISION_V1_ARTIFACT_OUTPUT_OPERATION_REFS = Set.of(
            SCENE_TEXT_REGION_TRACK_V1, SCENE_TEXT_OBSERVATION_CREATE_V1);
    private static final Set<String> MULTIMODAL_V1_MAPPED_OUTPUT_OPERATION_REFS = Set.of(
            "media.operation.capability.media-multimodal-analyze-cross-modal",
            "media.operation.capability.media-multimodal-describe",
            "media.operation.capability.media-multimodal-summarize",
            "media.operation.capability.media-multimodal-extract-structured",
            "media.operation.capability.media-multimodal-associate-speaker-face",
            "media.operation.capability.media-multimodal-relate-scene-audio",
            "media.operation.capability.media-multimodal-observe-source-grounded");

    private record PersistedJobOperationBinding(JobType jobType, String operationRef, Long operationVersion) { }

    private record RecorderRenderDeadline(Instant absoluteDeadline, Timestamp databaseDeadline) { }

    private record RecorderRenderFinalizationFence(
            Instant leaseExpiresAt, Instant renderDeadline, Timestamp databaseDeadline) { }

    private final MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    @Override public String storeId() { return "postgresql"; }

    @Override public boolean supportsAtomicAcceptedLifecycleEvent() { return true; }

    @Override
    public ProcessingJob create(ProcessingJob job, String submissionDigest) {
        return create(job, submissionDigest, (String) null);
    }

    @Override
    public ProcessingJob create(ProcessingJob job, String submissionDigest, String workspaceId) {
        return createInternal(job, submissionDigest, null, null, null, null, null, null, workspaceId, null);
    }

    @Override
    public ProcessingJob create(ProcessingJob job, String submissionDigest, SttSubmissionSnapshot sttSnapshot) {
        return create(job, submissionDigest, sttSnapshot, null);
    }

    @Override
    public ProcessingJob create(ProcessingJob job, String submissionDigest,
            SttSubmissionSnapshot sttSnapshot, MultimodalOperationSnapshot mmSnapshot) {
        return create(job, submissionDigest, sttSnapshot, mmSnapshot, null);
    }

    @Override
    public ProcessingJob create(ProcessingJob job, String submissionDigest,
            SttSubmissionSnapshot sttSnapshot, MultimodalOperationSnapshot mmSnapshot,
            MediaLifecycleEvent acceptedEvent) {
        return create(job, submissionDigest, sttSnapshot, mmSnapshot, acceptedEvent, null);
    }

    @Override
    public ProcessingJob create(ProcessingJob job, String submissionDigest,
            SttSubmissionSnapshot sttSnapshot, MultimodalOperationSnapshot mmSnapshot,
            MediaLifecycleEvent acceptedEvent, String workspaceId) {
        return createInternal(job, submissionDigest, sttSnapshot, mmSnapshot, null, null, null, acceptedEvent,
                workspaceId, null);
    }

    @Override
    public ProcessingJob createRenderJob(
            ProcessingJob job, String submissionDigest, RenderSubmissionSnapshot renderSnapshot) {
        return createRenderJob(job, submissionDigest, renderSnapshot, acceptedRenderEvent(job, "RESTRICTED"));
    }

    @Override
    public ProcessingJob createRenderJob(
            ProcessingJob job, String submissionDigest, RenderSubmissionSnapshot renderSnapshot,
            MediaLifecycleEvent acceptedEvent) {
        return createRenderJob(job, submissionDigest, renderSnapshot, acceptedEvent, null);
    }

    @Override
    public ProcessingJob createRenderJob(
            ProcessingJob job, String submissionDigest, RenderSubmissionSnapshot renderSnapshot,
            MediaLifecycleEvent acceptedEvent, String workspaceId) {
        validateRenderSubmissionIdentity(job, renderSnapshot);
        validateAcceptedEventMatchesJob(job, acceptedEvent);
        return createInternal(job, submissionDigest, null, null, renderSnapshot, null, null, acceptedEvent,
                workspaceId, null);
    }

    @Override
    public ProcessingJob createRenderJob(
            ProcessingJob job, String submissionDigest, RenderSubmissionSnapshot renderSnapshot,
            String workspaceId) {
        validateRenderSubmissionIdentity(job, renderSnapshot);
        return createInternal(job, submissionDigest, null, null, renderSnapshot, null, null, null, workspaceId, null);
    }

    @Override
    public ProcessingJob createCreativeOperationJob(
            ProcessingJob job, String submissionDigest, CreativeOperationSubmissionSnapshot snapshot,
            MediaLifecycleEvent acceptedEvent, String workspaceId) {
        validateCreativeOperationSubmissionIdentity(job, snapshot);
        validateAcceptedEventMatchesJob(job, acceptedEvent);
        if (acceptedEvent == null) throw new IllegalArgumentException("creative operation requires an atomic accepted event");
        if (workspaceId == null || !workspaceId.equals(snapshot.workspaceId())) {
            throw new IllegalArgumentException("creative job workspace must match its immutable operation snapshot");
        }
        return createInternal(job, submissionDigest, null, null, null, null, null, acceptedEvent,
                workspaceId, snapshot);
    }

    @Override
    public Optional<CreativeOperationSubmissionSnapshot> findCreativeOperationSubmissionSnapshot(
            String tenantId, String jobId) {
        ensureOpen();
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT creative_operation_snapshot,request_id,request_fingerprint,principal_id,workspace_id,"
                             + "canonical_target_operation_ref,canonical_target_operation_version "
                             + "FROM media_processing_jobs WHERE tenant_id=? AND job_id=?")) {
            statement.setString(1, tenantId);
            statement.setString(2, jobId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                String encoded = result.getString("creative_operation_snapshot");
                CreativeOperationSubmissionSnapshot snapshot = decodeCreativeOperationSnapshot(encoded);
                if (snapshot == null) return Optional.empty();
                Long operationVersion = nullableLongValue(result, "canonical_target_operation_version");
                if (!snapshot.requestId().equals(result.getString("request_id"))
                        || !snapshot.requestFingerprint().equals(result.getString("request_fingerprint"))
                        || !snapshot.principalId().equals(result.getString("principal_id"))
                        || !snapshot.workspaceId().equals(result.getString("workspace_id"))
                        || !snapshot.operationRef().equals(result.getString("canonical_target_operation_ref"))
                        || operationVersion == null || operationVersion != snapshot.operationVersion()) {
                    throw new IllegalStateException("Stored creative snapshot does not match its canonical Media job row");
                }
                return Optional.of(snapshot);
            }
        } catch (SQLException failure) {
            throw databaseFailure("read creative operation submission snapshot", failure);
        }
    }

    @Override
    public ProcessingJob createTranscodeJob(
            ProcessingJob job, String submissionDigest, MediaTranscodeSubmissionSnapshot snapshot,
            MediaLifecycleEvent acceptedEvent) {
        return createTranscodeJob(job, submissionDigest, snapshot, acceptedEvent, null);
    }

    @Override
    public ProcessingJob createTranscodeJob(
            ProcessingJob job, String submissionDigest, MediaTranscodeSubmissionSnapshot snapshot,
            MediaLifecycleEvent acceptedEvent, String workspaceId) {
        return createTranscodeAcceptance(job, submissionDigest, snapshot, null, acceptedEvent, workspaceId);
    }

    @Override
    public ProcessingJob createTranscodeJob(
            ProcessingJob job, String submissionDigest, MediaTranscodeSubmissionSnapshot snapshot,
            ReservationFacts reservation, MediaLifecycleEvent acceptedEvent) {
        return createTranscodeJob(job, submissionDigest, snapshot, reservation, acceptedEvent, null);
    }

    @Override
    public ProcessingJob createTranscodeJob(
            ProcessingJob job, String submissionDigest, MediaTranscodeSubmissionSnapshot snapshot,
            ReservationFacts reservation, MediaLifecycleEvent acceptedEvent, String workspaceId) {
        Objects.requireNonNull(reservation, "reservation");
        if (job.providerId().isBlank()) {
            throw new IllegalArgumentException("Reserved transcode acceptance requires the selected provider reference");
        }
        return createTranscodeAcceptance(job, submissionDigest, snapshot, reservation, acceptedEvent, workspaceId);
    }

    private ProcessingJob createTranscodeAcceptance(
            ProcessingJob job, String submissionDigest, MediaTranscodeSubmissionSnapshot snapshot,
            ReservationFacts reservation, MediaLifecycleEvent acceptedEvent, String workspaceId) {
        Objects.requireNonNull(snapshot, "snapshot").requireJobBinding(job);
        Objects.requireNonNull(acceptedEvent, "acceptedEvent");
        if (job.status() != JobStatus.ACCEPTED || job.version() != 1) {
            throw new IllegalArgumentException("Typed transcode snapshot requires the initial accepted job");
        }
        return createInternal(job, submissionDigest, null, null, null, snapshot, reservation, acceptedEvent,
                workspaceId, null);
    }

    private static MediaLifecycleEvent acceptedRenderEvent(ProcessingJob job, String classification) {
        return new MediaLifecycleEvent(
                "media:media.job.accepted:" + job.jobId() + ":" + job.version(),
                "media.job.accepted", job.tenantId(), job.principalId(), job.requestId(), job.requestId(),
                "processing-job", job.jobId(), job.version(), classification, job.createdAt(),
                Map.of("jobId", job.jobId(), "operationRef", "media.operation-slice.submit-job",
                        "admissionState", "ACCEPTED"));
    }

    private ProcessingJob createInternal(
            ProcessingJob job, String submissionDigest, SttSubmissionSnapshot sttSnapshot,
            MultimodalOperationSnapshot mmSnapshot, RenderSubmissionSnapshot renderSnapshot,
            MediaTranscodeSubmissionSnapshot transcodeSnapshot, ReservationFacts reservation,
            MediaLifecycleEvent acceptedEvent, String workspaceId,
            CreativeOperationSubmissionSnapshot creativeSnapshot) {
        ensureOpen();
        java.util.Objects.requireNonNull(job, "job");
        if (acceptedEvent != null) validateAcceptedEventMatchesJob(job, acceptedEvent);
        if (submissionDigest == null || !submissionDigest.isBlank()
                && !submissionDigest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Media submission digest must be a lowercase SHA-256 value");
        }
        ProcessingJob persistable = sanitizeForPersistence(job);
        if (persistable.jobType() == JobType.SPEECH_TO_TEXT && sttSnapshot == null) {
            throw new IllegalArgumentException("New speech-to-text jobs require a retained request snapshot");
        }
        if (persistable.jobType() != JobType.SPEECH_TO_TEXT && sttSnapshot != null)
            throw new IllegalArgumentException("STT request snapshot is only valid for speech-to-text jobs");
        if (persistable.jobType() == JobType.MULTIMODAL && mmSnapshot == null) {
            throw new IllegalArgumentException("New multimodal jobs require a retained operation snapshot");
        }
        if (persistable.jobType() != JobType.MULTIMODAL && mmSnapshot != null) {
            throw new IllegalArgumentException(
                    "Multimodal operation snapshot is only valid for multimodal jobs");
        }
        if (persistable.jobType() == JobType.RENDER
                && (renderSnapshot == null) == (creativeSnapshot == null)) {
            throw new IllegalArgumentException("New render jobs require exactly one retained typed render snapshot");
        }
        if (persistable.jobType() != JobType.RENDER && (renderSnapshot != null || creativeSnapshot != null)) {
            throw new IllegalArgumentException("Render snapshots are only valid for RENDER jobs");
        }
        if (creativeSnapshot != null) validateCreativeOperationSubmissionIdentity(persistable, creativeSnapshot);
        boolean typedTranscode = persistable.jobType() == JobType.TRANSCODE
                && persistable.canonicalTargetOperationRef() != null;
        if (typedTranscode != (transcodeSnapshot != null)) {
            throw new IllegalArgumentException("Typed transcode jobs require a bound acceptance snapshot");
        }
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                if (acceptedEvent != null && transcodeSnapshot == null) {
                    if (renderSnapshot == null && creativeSnapshot == null) {
                        validateAcceptedEventClassification(connection, persistable, acceptedEvent);
                    } else if (renderSnapshot != null) {
                        validateAcceptedRenderEventClassification(
                                connection, persistable, acceptedEvent, renderSnapshot);
                    } else {
                        validateAcceptedCreativeOperationEventClassification(
                                connection, persistable, acceptedEvent, creativeSnapshot);
                    }
                }
                ProcessingJob existing = byRequest(connection, persistable, true);
                if (existing != null) {
                    verifyWorkspaceReplay(connection, existing, workspaceId);
                    verifyRequestIdentity(existing, persistable,
                            submissionDigest(connection, persistable), submissionDigest);
                    verifySttRequestSnapshot(connection, persistable, sttSnapshot);
                    verifyMmOperationSnapshot(connection, persistable, mmSnapshot);
                    verifyRenderSubmissionSnapshot(connection, persistable, renderSnapshot);
                    verifyCreativeOperationSubmissionSnapshot(connection, persistable, creativeSnapshot);
                    verifyTranscodeSnapshot(connection, existing, transcodeSnapshot);
                    verifyTranscodeReservation(connection, existing, reservation);
                    connection.commit();
                    return existing;
                }
                if (transcodeSnapshot != null) {
                    validateAcceptedEventClassification(connection, persistable, acceptedEvent, transcodeSnapshot);
                }
                try (PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO media_processing_jobs "
                                + "(tenant_id,job_id,request_id,principal_id,artifact_id,job_type,provider_id,status,created_at,"
                                + "started_at,completed_at,result_json,failure_code,version,expected_artifact_version,"
                                + "submission_digest,request_fingerprint,stt_request_snapshot,mm_operation_snapshot,"
                                + "canonical_target_operation_ref,canonical_target_operation_version,render_submission_snapshot,transcode_submission_snapshot,lease_token,workspace_id,creative_operation_snapshot,"
                                + "request_identity_scope,request_identity_version,request_identity_principal_id) "
                                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                    bind(statement, persistable);
                    statement.setString(16, submissionDigest.isBlank()
                            ? persistable.requestFingerprint() : submissionDigest);
                    statement.setString(17, persistable.requestFingerprint());
                    statement.setString(18, encodeSttSnapshot(sttSnapshot));
                    statement.setString(19, encodeMmSnapshot(mmSnapshot));
                    statement.setString(20, persistable.canonicalTargetOperationRef());
                    if (persistable.canonicalTargetOperationVersion() == null) {
                        statement.setNull(21, java.sql.Types.BIGINT);
                    } else {
                        statement.setLong(21, persistable.canonicalTargetOperationVersion());
                    }
                    statement.setString(22, encodeRenderSubmissionSnapshot(renderSnapshot));
                    statement.setString(23, transcodeSnapshot == null ? null : json(transcodeSnapshot));
                    statement.setLong(24, reservation == null ? 0 : FIRST_TRANSCODE_RESERVATION_FENCE);
                    statement.setString(25, workspaceId);
                    statement.setString(26, encodeCreativeOperationSnapshot(creativeSnapshot));
                    bindRequestIdentity(statement, 27, persistable);
                    statement.executeUpdate();
                }
                if (reservation != null) insertTranscodeReservation(connection, persistable, reservation);
                PostgresqlMediaOutboxPublicationSource.append(connection,
                        new PostgresqlMediaOutboxPublicationSource.MediaLifecycleEventRow(
                                acceptedJobEventId(persistable),
                                persistable.tenantId(), persistable.principalId(), "MEDIA_JOB_ACCEPTED",
                                jobLifecyclePayload(persistable, false),
                                persistable.createdAt(), persistable.requestId()), state);
                if (acceptedEvent != null) {
                    PostgresqlMediaLifecycleOutboxWriter.insert(
                            connection, state.mapper(), acceptedEvent, state.lifecycleIdentifierRedactor());
                }
                connection.commit();
                return persistable;
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof SQLException sql && "23505".equals(sql.getSQLState())) {
                    ProcessingJob existing = findByRequestInternal(persistable);
                    if (existing != null) {
                        try (Connection readback = state.connection()) {
                            verifyWorkspaceReplay(readback, existing, workspaceId);
                        } catch (SQLException unreadable) {
                            throw databaseFailure("verify replayed Media job workspace", unreadable);
                        }
                        verifyRequestIdentity(existing, persistable,
                                findSubmissionDigest(persistable), submissionDigest);
                        verifySttRequestSnapshot(persistable, sttSnapshot);
                        verifyMmOperationSnapshot(persistable, mmSnapshot);
                        verifyRenderSubmissionSnapshot(persistable, renderSnapshot);
                        verifyCreativeOperationSubmissionSnapshot(persistable, creativeSnapshot);
                        if (transcodeSnapshot != null) {
                            try (Connection readback = state.connection()) {
                                verifyTranscodeSnapshot(readback, existing, transcodeSnapshot);
                                verifyTranscodeReservation(readback, existing, reservation);
                            } catch (SQLException unreadable) {
                                throw databaseFailure("verify replayed Media transcode submission snapshot", unreadable);
                            }
                        }
                        return existing;
                    }
                }
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("create Media job", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open Media job transaction", failure);
        }
    }

    private static void verifyWorkspaceReplay(Connection connection, ProcessingJob job, String suppliedWorkspaceId)
            throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT workspace_id FROM media_processing_jobs WHERE tenant_id=? AND job_id=?")) {
            query.setString(1, job.tenantId());
            query.setString(2, job.jobId());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) throw new SQLException("replayed Media job owner disappeared");
                String persisted = row.getString(1);
                if (!java.util.Objects.equals(persisted, suppliedWorkspaceId)) {
                    throw new IllegalArgumentException("job replay workspace does not match immutable source owner");
                }
            }
        }
    }

    @Override
    public ProcessingJob update(ProcessingJob expected, ProcessingJob updated) {
        return updateInternal(expected, updated, null);
    }

    @Override
    public boolean supportsAtomicCancellationRequestLifecycleIntent() {
        return true;
    }

    @Override
    public ProcessingJob updateWithCancellationRequestIntent(
            ProcessingJob expected, ProcessingJob updated, MediaLifecycleEventIntent event) {
        java.util.Objects.requireNonNull(event, "event");
        return updateInternal(expected, updated, event);
    }

    @Override public boolean supportsAtomicReservedTranscodeCancellation() { return true; }

    @Override
    public ProcessingJob cancelReservedTranscode(ProcessingJob expected, ProcessingJob requested,
            ProcessingJob cancelled, MediaLifecycleEventIntent intent, MediaLifecycleEvent event) {
        validateUpdate(expected, requested);
        requireMutableTransition(expected, requested);
        if (expected.status() != JobStatus.ACCEPTED || requested.status() != JobStatus.ACCEPTED
                || cancelled.status() != JobStatus.CANCELLED
                || expected.jobType() != JobType.TRANSCODE
                || !MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(expected.canonicalTargetOperationRef())
                || !Long.valueOf(MediaTranscodeSubmissionSnapshot.OPERATION_VERSION)
                        .equals(expected.canonicalTargetOperationVersion())
                || !sameTranscodeIdentity(expected, requested)
                || !Objects.equals(expected.completedAt(), requested.completedAt())
                || !Objects.equals(expected.failureCode(), requested.failureCode())
                || expected.result().containsKey("cancellationRequest") || !hasNoDispatchCancellationRequest(requested)) {
            throw new IllegalArgumentException("reserved transcode cancellation request is invalid");
        }
        Map<String, Object> originalResult = new java.util.LinkedHashMap<>(requested.result());
        originalResult.remove("cancellationRequest");
        if (!originalResult.equals(expected.result()) || intent == null
                || !Long.valueOf(expected.version()).equals(cancellationRequest(requested).get("expectedJobVersion"))) {
            throw new IllegalArgumentException("reserved transcode cancellation request differs from its job");
        }
        validateCancellationRequestIntent(requested, intent);
        return commitUnmarkedTranscode(requested, cancelled, event, null, null, null, null, expected, intent);
    }

    @Override
    public ProcessingJob failUnclaimedJob(ProcessingJob expected, ProcessingJob failed) {
        if (expected.status() != JobStatus.ACCEPTED || failed.status() != JobStatus.FAILED) {
            throw new IllegalArgumentException("unclaimed job failure requires an ACCEPTED to FAILED transition");
        }
        return updateInternal(expected, failed, null, true);
    }

    @Override
    public ProcessingJob failReservedTranscode(
            ProcessingJob expected, ProcessingJob failed, MediaLifecycleEvent lifecycleEvent) {
        if (expected.status() != JobStatus.ACCEPTED || expected.jobType() != JobType.TRANSCODE
                || !MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(expected.canonicalTargetOperationRef())
                || !Long.valueOf(MediaTranscodeSubmissionSnapshot.OPERATION_VERSION)
                        .equals(expected.canonicalTargetOperationVersion())
                || failed.status() != JobStatus.FAILED
                || !java.util.Set.of("WORKLOAD_DELEGATION_DENIED", "WORKLOAD_DELEGATION_CONFLICT",
                        "WORKLOAD_USER_BEARER_REQUIRED", "WORKLOAD_WORKSPACE_BINDING_CONFLICT")
                        .contains(failed.failureCode())
                || !failed.result().equals(Map.of("providerOutcome", "NO_EFFECT_PROVEN", "workloadDecision", "DENIED"))
                || expected.result().containsKey("cancellationRequest")
                || lifecycleEvent == null || !"media.job.failed".equals(lifecycleEvent.eventType())) {
            throw new IllegalArgumentException("reserved transcode failure identity is invalid");
        }
        return commitUnmarkedTranscode(expected, failed, lifecycleEvent, null, null, null);
    }

    @Override
    public Optional<ProcessingJob> cancelUnclaimedMultimodalChild(ProcessingJob child, ChildCleanupContext cleanup) {
        var attempt = cleanup.parentAttempt();
        if (attempt == null || child.status() != JobStatus.ACCEPTED
                || !attempt.tenantId().equals(child.tenantId()) || !cleanup.childJobId().equals(child.jobId())
                || !cleanup.childRequestId().equals(child.requestId())
                || !cleanup.childFingerprint().equals(child.requestFingerprint())
                || child.result().containsKey("cancellationRequest") || child.result().containsKey("devOnlyCancellation")) {
            return Optional.empty();
        }

        var snapshot = findMultimodalOperationSnapshot(child.tenantId(), attempt.jobId()).orElse(null);
        if (snapshot == null || snapshot.operationSpec().children().stream().noneMatch(declared ->
                cleanup.childRequestId().equals(com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec
                        .childRequestId(attempt.requestId(), declared.childKey()))
                        && child.jobType() == declared.jobType() && child.artifactId().equals(declared.artifactId())
                        && child.expectedArtifactVersion().equals(declared.artifactVersion())
                        && (declared.providerHint().isBlank() || declared.providerHint().equals(child.providerId())))) {
            return Optional.empty();
        }

        Map<String, Object> result = new java.util.LinkedHashMap<>(child.result());
        result.put(ChildCleanupContext.NO_DISPATCH_RESULT_KEY, Map.of(
                "disposition", "NO_DISPATCH", "trigger", cleanup.trigger().name(),
                "parentJobId", attempt.jobId(), "parentRequestId", attempt.requestId(),
                "parentAttemptNumber", attempt.attemptNumber(), "parentFencingToken", attempt.fencingToken(),
                "parentRequestFingerprint", attempt.requestFingerprint(),
                "triggerChildRequestId", cleanup.triggerChildRequestId()));
        ProcessingJob cancelled = new ProcessingJob(child.jobId(), child.requestId(), child.tenantId(),
                child.principalId(), child.artifactId(), child.jobType(), child.providerId(), JobStatus.CANCELLED,
                child.createdAt(), child.startedAt(), Instant.now(), result, "CANCELLED", child.version() + 1,
                child.expectedArtifactVersion(), child.requestFingerprint(), child.canonicalTargetOperationRef(),
                child.canonicalTargetOperationVersion());
        try {
            return Optional.of(updateInternal(child, cancelled, null, true, cleanup));
        } catch (MediaJobStoreConflictException changed) {
            return Optional.empty();
        }
    }

    private ProcessingJob updateInternal(
            ProcessingJob expected, ProcessingJob updated, MediaLifecycleEventIntent event) {
        return updateInternal(expected, updated, event, false);
    }

    private ProcessingJob updateInternal(
            ProcessingJob expected, ProcessingJob updated, MediaLifecycleEventIntent event, boolean unclaimedOnly) {
        return updateInternal(expected, updated, event, unclaimedOnly, null);
    }

    private ProcessingJob updateInternal(
            ProcessingJob expected, ProcessingJob updated, MediaLifecycleEventIntent event, boolean unclaimedOnly,
            ChildCleanupContext cleanup) {
        ensureOpen();
        validateUpdate(expected, updated);
        requireMutableTransition(expected, updated);
        ProcessingJob persistable = sanitizeForPersistence(updated);
        if (event != null) validateCancellationRequestIntent(persistable, event);
        String sql = "UPDATE media_processing_jobs SET provider_id=?,status=?,started_at=?,completed_at=?,"
                + "result_json=?,failure_code=?,version=? WHERE tenant_id=? AND job_id=? AND version=? "
                + "AND COALESCE(expected_artifact_version,'')=?"
                + (unclaimedOnly ? " AND status='ACCEPTED' AND lease_owner IS NULL AND lease_token=0"
                        + " AND lease_expires_at IS NULL AND NOT EXISTS (SELECT 1 FROM media_processing_attempts a"
                        + " WHERE a.tenant_id=media_processing_jobs.tenant_id"
                        + " AND a.job_id=media_processing_jobs.job_id)" : "")
                + (cleanup == null ? "" : """
                        AND request_id=? AND request_fingerprint=?
                        AND EXISTS (SELECT 1 FROM media_processing_jobs p JOIN media_processing_attempts a
                            ON a.tenant_id=p.tenant_id AND a.job_id=p.job_id AND a.request_id=p.request_id
                          WHERE p.tenant_id=media_processing_jobs.tenant_id AND p.job_id=? AND p.request_id=?
                            AND p.principal_id=media_processing_jobs.principal_id AND p.job_type='MULTIMODAL'
                            AND p.lease_token=a.fencing_token AND a.attempt_number=? AND a.fencing_token=?
                            AND a.request_fingerprint=? AND a.execution_kind='PROVIDER')
                        """);
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    setProviderId(statement, 1, persistable);
                    statement.setString(2, persistable.status().name());
                    nullableLong(statement, 3, persistable.startedAt());
                    nullableLong(statement, 4, persistable.completedAt());
                    statement.setString(5, json(persistable.result()));
                    statement.setString(6, persistable.failureCode());
                    statement.setLong(7, persistable.version());
                    statement.setString(8, expected.tenantId());
                    statement.setString(9, expected.jobId());
                    statement.setLong(10, expected.version());
                    statement.setString(11, expected.expectedArtifactVersion());
                    if (cleanup != null) {
                        var attempt = cleanup.parentAttempt();
                        statement.setString(12, cleanup.childRequestId());
                        statement.setString(13, cleanup.childFingerprint());
                        statement.setString(14, attempt.jobId());
                        statement.setString(15, attempt.requestId());
                        statement.setInt(16, attempt.attemptNumber());
                        statement.setLong(17, attempt.fencingToken());
                        statement.setString(18, attempt.requestFingerprint());
                    }
                    if (statement.executeUpdate() != 1) {
                        throw new MediaJobStoreConflictException("Media job version changed concurrently");
                    }
                }
                if (terminal(persistable.status())) {
                    Instant occurredAt = persistable.completedAt() == null ? Instant.now() : persistable.completedAt();
                    PostgresqlMediaOutboxPublicationSource.append(connection,
                            new PostgresqlMediaOutboxPublicationSource.MediaLifecycleEventRow(
                                    stableEventId("media.job." + persistable.status().name(), persistable.tenantId(),
                                            persistable.jobId() + ":" + persistable.version()),
                                    persistable.tenantId(), persistable.principalId(),
                                    "MEDIA_JOB_" + persistable.status().name(),
                                    jobLifecyclePayload(persistable, true), occurredAt, persistable.requestId()), state);
                    if (expected.status() == JobStatus.ACCEPTED && persistable.status() == JobStatus.FAILED
                            && PostgresqlMediaLifecycleOutboxWriter.findOrigin(connection, state.mapper(),
                                    persistable.tenantId(), "media.job.accepted", "processing-job",
                                    persistable.jobId()) != null) {
                        MediaLifecycleEvent failedEvent = new MediaLifecycleEvent(
                                "media:media.job.failed:" + persistable.jobId() + ":" + persistable.version(),
                                "media.job.failed", persistable.tenantId(), persistable.principalId(),
                                persistable.requestId(), persistable.requestId(), "processing-job",
                                persistable.jobId(), persistable.version(), "INTERNAL", occurredAt, Map.of());
                        PostgresqlMediaLifecycleOutboxWriter.insert(connection, state.mapper(), failedEvent,
                                state.lifecycleIdentifierRedactor(), 0);
                    }
                }
                if (event != null) {
                    PostgresqlMediaLifecycleOutboxWriter.insertIntent(
                            connection, state.mapper(), event.withOccurredAt(currentDatabaseTime(connection)),
                            state.lifecycleIdentifierRedactor());
                }
                connection.commit();
                return persistable;
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("update Media job", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open Media job update transaction", failure);
        }
    }

    private static void validateCancellationRequestIntent(
            ProcessingJob job, MediaLifecycleEventIntent event) {
        Map<?, ?> cancellation = cancellationRequest(job);
        Object requestId = cancellation == null ? null : cancellation.get("requestId");
        Object originCorrelationId = cancellation == null ? null : cancellation.get("originCorrelationId");
        Object causeValue = cancellation == null ? null : cancellation.get("parentCancellationCause");
        String expectedCausationId = "";
        if (causeValue instanceof Map<?, ?> cause) {
            Object parentEventId = cause.get("parentCancellationEventId");
            if (parentEventId instanceof String text) expectedCausationId = text;
        }
        Map<String, Object> payload = event.payload();
        if (terminal(job.status())
                || !"media.job.cancel_requested".equals(event.eventType())
                || !job.tenantId().equals(event.tenantId())
                || !job.principalId().equals(event.principalRef())
                || !(originCorrelationId instanceof String canonicalCorrelationId)
                || !canonicalCorrelationId.equals(event.correlationId())
                || !expectedCausationId.equals(event.causationId())
                || !"processing-job".equals(event.aggregateType())
                || !job.jobId().equals(event.aggregateId())
                || job.version() != event.aggregateVersion()
                || !(requestId instanceof String canonicalRequestId)
                || !canonicalCancellationRequestEventId(
                        job.tenantId(), job.jobId(), canonicalRequestId).equals(event.eventId())
                || !payload.keySet().equals(java.util.Set.of(
                        "jobId", "cancellationRequestId", "cancellationDisposition"))
                || !job.jobId().equals(payload.get("jobId"))
                || !canonicalRequestId.equals(payload.get("cancellationRequestId"))
                || !"REQUESTED_NOT_FINAL".equals(payload.get("cancellationDisposition"))) {
            throw new IllegalArgumentException(
                    "Media cancellation-request intent must exactly match the persisted P1 request transition");
        }
    }

    private static String canonicalCancellationRequestEventId(
            String tenantId, String jobId, String cancellationRequestId) {
        return "media:media.job.cancel_requested:" + stableEventId(
                "media.job.cancel_requested", tenantId, jobId + ":" + cancellationRequestId);
    }

    private static Instant currentDatabaseTime(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT clock_timestamp()")) {
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) throw new SQLException("database did not return cancellation-request clock");
                return row.getTimestamp(1).toInstant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            }
        }
    }

    @Override
    public ProcessingJob update(JobLease lease, ProcessingJob expected, ProcessingJob updated) {
        ensureOpen();
        java.util.Objects.requireNonNull(lease, "lease");
        validateUpdate(expected, updated);
        requireMutableTransition(expected, updated);
        if (!lease.tenantId().equals(expected.tenantId()) || !lease.jobId().equals(expected.jobId())) {
            throw new IllegalArgumentException("Media job lease identity is invalid");
        }
        ProcessingJob persistable = sanitizeForPersistence(updated);
        String sql = "UPDATE media_processing_jobs SET provider_id=?,status=?,started_at=?,completed_at=?,"
                + "result_json=?,failure_code=?,version=? WHERE tenant_id=? AND job_id=? AND version=? "
                + "AND COALESCE(expected_artifact_version,'')=? "
                + "AND lease_owner=? AND lease_token=? AND lease_expires_at>?";
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    setProviderId(statement, 1, persistable);
                    statement.setString(2, persistable.status().name());
                    nullableLong(statement, 3, persistable.startedAt());
                    nullableLong(statement, 4, persistable.completedAt());
                    statement.setString(5, json(persistable.result()));
                    statement.setString(6, persistable.failureCode());
                    statement.setLong(7, persistable.version());
                    statement.setString(8, expected.tenantId());
                    statement.setString(9, expected.jobId());
                    statement.setLong(10, expected.version());
                    statement.setString(11, expected.expectedArtifactVersion());
                    statement.setString(12, lease.ownerId());
                    statement.setLong(13, lease.fencingToken());
                    statement.setLong(14, System.currentTimeMillis());
                    if (statement.executeUpdate() != 1) {
                        throw new MediaJobStoreConflictException("Media job lease fence or version changed concurrently");
                    }
                }
                if (terminal(persistable.status())) {
                    Instant occurredAt = persistable.completedAt() == null ? Instant.now() : persistable.completedAt();
                    PostgresqlMediaOutboxPublicationSource.append(connection,
                            new PostgresqlMediaOutboxPublicationSource.MediaLifecycleEventRow(
                                    stableEventId("media.job." + persistable.status().name(), persistable.tenantId(),
                                            persistable.jobId() + ":" + persistable.version()),
                                    persistable.tenantId(), persistable.principalId(),
                                    "MEDIA_JOB_" + persistable.status().name(),
                                    jobLifecyclePayload(persistable, true), occurredAt, persistable.requestId()), state);
                }
                connection.commit();
                return persistable;
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("update fenced Media job", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open fenced Media job update transaction", failure);
        }
    }

    @Override
    public Optional<ProcessingJob> find(String tenantId, String jobId) {
        return readJobAndLease(tenantId, jobId, null).job();
    }

    @Override
    public FinalizationRead readForFinalization(JobLease lease) {
        return readJobAndLease(lease.tenantId(), lease.jobId(), lease);
    }

    private FinalizationRead readJobAndLease(String tenantId, String jobId, JobLease lease) {
        ensureOpen();
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT request_id,principal_id,artifact_id,job_type,provider_id,status,created_at,started_at,completed_at,"
                             + "result_json,failure_code,version,expected_artifact_version,COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                             + "canonical_target_operation_ref,canonical_target_operation_version,render_submission_snapshot "
                             + (lease == null ? "" : ",lease_owner,lease_token,lease_expires_at ")
                             + "FROM media_processing_jobs "
                             + "WHERE tenant_id=? AND job_id=?")) {
            statement.setString(1, tenantId);
            statement.setString(2, jobId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return new FinalizationRead(Optional.empty(), false);
                ProcessingJob job = withholdUnverifiedJ18Projection(
                        read(tenantId, jobId, result), result.getString("render_submission_snapshot"));
                boolean valid = lease != null && !terminal(job.status())
                        && lease.ownerId().equals(result.getString("lease_owner"))
                        && lease.fencingToken() == result.getLong("lease_token")
                        && lease.expiresAt().isAfter(Instant.now())
                        && result.getLong("lease_expires_at") > System.currentTimeMillis();
                return new FinalizationRead(Optional.of(job), valid);
            }
        } catch (SQLException failure) {
            throw databaseFailure("find Media job", failure);
        }
    }

    /** Generic job reads never disclose J18 output projections; callers use the typed verifier/readback API. */
    private ProcessingJob withholdUnverifiedJ18Projection(ProcessingJob job, String acceptedSnapshotJson) {
        if (job.result().isEmpty()) return job;
        boolean j18 = job.result().containsKey("j18MultitrackRenderResult");
        if (job.jobType() == JobType.RENDER
                && RenderSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())) {
            try {
                RenderSubmissionSnapshot snapshot = decodeRenderSubmissionSnapshot(acceptedSnapshotJson);
                j18 |= snapshot == null || MediaJ18RenderContracts.isMultitrackProfile(snapshot.renderProfile().profileRef());
            } catch (RuntimeException malformedSnapshot) {
                j18 = true;
            }
        }
        if (!j18) return job;
        Map<String, Object> safeControlResult = new java.util.LinkedHashMap<>();
        Object cancellation = job.result().get("cancellationRequest");
        if (cancellation instanceof Map<?, ?> cancellationRequest) {
            Map<String, Object> safeCancellationRequest = new java.util.LinkedHashMap<>();
            cancellationRequest.forEach((key, value) -> {
                if (key instanceof String name) safeCancellationRequest.put(name, value);
            });
            if (!safeCancellationRequest.isEmpty()) {
                safeControlResult.put("cancellationRequest", Map.copyOf(safeCancellationRequest));
            }
        }
        return new ProcessingJob(job.jobId(), job.requestId(), job.tenantId(), job.principalId(), job.artifactId(),
                job.jobType(), job.providerId(), job.status(), job.createdAt(), job.startedAt(), job.completedAt(),
                Map.copyOf(safeControlResult), job.failureCode(), job.version(), job.expectedArtifactVersion(), job.requestFingerprint(),
                job.canonicalTargetOperationRef(), job.canonicalTargetOperationVersion());
    }

    @Override
    public Optional<ProcessingAttempt> findProcessingAttempt(String tenantId, String jobId, int attemptNumber) {
        ensureOpen();
        if (tenantId == null || tenantId.isBlank() || jobId == null || jobId.isBlank() || attemptNumber < 1) {
            throw new IllegalArgumentException("tenant, job, and positive attempt number are required");
        }
        String sql = "SELECT request_id,attempt_number,fencing_token,request_fingerprint,provider_id,"
                + "provider_operation_id,provider_receipt_id,state,result_digest,provenance_json,observed_at,"
                + "execution_kind,output_slot_id "
                + "FROM media_processing_attempts WHERE tenant_id=? AND job_id=? AND attempt_number=?";
        try (Connection connection = state.connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, jobId);
            statement.setInt(3, attemptNumber);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                return Optional.of(readProcessingAttempt(tenantId, jobId, result));
            }
        } catch (SQLException failure) {
            throw databaseFailure("read exact Media processing attempt", failure);
        }
    }

    private ProcessingAttempt readProcessingAttempt(String tenantId, String jobId, ResultSet result) throws SQLException {
        AttemptFinality finality = switch (result.getString("state")) {
            case "SUCCEEDED" -> AttemptFinality.SUCCEEDED;
            case "FAILED" -> AttemptFinality.FAILED;
            case "NO_EFFECT_PROVEN" -> AttemptFinality.NO_EFFECT_PROVEN;
            case "DISPATCH_INTENDED", "DISPATCHED", "OUTCOME_UNKNOWN" -> AttemptFinality.UNKNOWN;
            default -> throw new IllegalStateException("Stored Media attempt has an unknown finality state");
        };
        Object provenanceValue = objectMap(result.getString("provenance_json")).get("provenanceDigest");
        String provenanceDigest = provenanceValue instanceof String value ? value : "";
        Long observedAtMillis = result.getObject("observed_at") == null ? null : result.getLong("observed_at");
        return new ProcessingAttempt(tenantId, jobId, result.getString("request_id"),
                result.getInt("attempt_number"), result.getLong("fencing_token"),
                result.getString("request_fingerprint"), result.getString("provider_id"),
                result.getString("provider_operation_id"), result.getString("provider_receipt_id"),
                finality, result.getString("result_digest"), provenanceDigest,
                observedAtMillis == null ? null : Instant.ofEpochMilli(observedAtMillis),
                AttemptExecutionKind.valueOf(result.getString("execution_kind")), result.getString("output_slot_id"));
    }

    @Override
    public List<ProcessingJob> list(String tenantId, int limit) {
        ensureOpen();
        if (limit < 1 || limit > 1_000) throw new IllegalArgumentException("limit must be between 1 and 1000");
        List<ProcessingJob> values = new ArrayList<>();
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT job_id,request_id,principal_id,artifact_id,job_type,provider_id,status,created_at,started_at,"
                             + "completed_at,result_json,failure_code,version,expected_artifact_version,"
                             + "COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                             + "canonical_target_operation_ref,canonical_target_operation_version,render_submission_snapshot "
                + "FROM media_processing_jobs "
                             + "WHERE tenant_id=? ORDER BY created_at DESC,job_id LIMIT ?")) {
            statement.setString(1, tenantId);
            statement.setInt(2, limit);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) values.add(withholdUnverifiedJ18Projection(
                        read(tenantId, result.getString("job_id"), result),
                        result.getString("render_submission_snapshot")));
            }
            return List.copyOf(values);
        } catch (SQLException failure) {
            throw databaseFailure("list Media jobs", failure);
        }
    }

    @Override
    public JobListSnapshot listSnapshot(String tenantId, String principalId, int limit) {
        if (tenantId == null || tenantId.isBlank() || principalId == null || principalId.isBlank()) {
            throw new IllegalArgumentException("Job-list tenant and principal are required");
        }
        if (limit < 1 || limit > 1_000) throw new IllegalArgumentException("limit must be between 1 and 1000");
        try {
            ensureOpen();
        } catch (RuntimeException unavailable) {
            throw new MediaJobListUnavailableException("Media job-list store is unavailable", unavailable);
        }
        try (Connection connection = state.connection()) {
            connection.setReadOnly(true);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
            try {
                try (Statement timeout = connection.createStatement()) {
                    timeout.execute("SET LOCAL statement_timeout = '" + JOB_LIST_QUERY_DEADLINE_MS + "ms'");
                }
                String snapshotId = null;
                Instant observedAt = null;
                List<ProcessingJob> values = new ArrayList<>();
                try (PreparedStatement statement = connection.prepareStatement(JOB_LIST_SNAPSHOT_SQL)) {
                    statement.setString(1, tenantId);
                    statement.setString(2, principalId);
                    statement.setInt(3, limit);
                    try (ResultSet result = statement.executeQuery()) {
                        while (result.next()) {
                            if (snapshotId == null) {
                                snapshotId = result.getString("read_snapshot");
                                Timestamp timestamp = result.getTimestamp("observed_at");
                                observedAt = timestamp == null ? null : timestamp.toInstant();
                            }
                            String jobId = result.getString("job_id");
                            if (jobId != null) values.add(withholdUnverifiedJ18Projection(
                                    read(tenantId, jobId, result),
                                    result.getString("render_submission_snapshot")));
                        }
                    }
                }
                if (snapshotId == null || snapshotId.isBlank() || observedAt == null) {
                    connection.rollback();
                    return JobListSnapshot.unknown();
                }

                String readVersion;
                try {
                    String identity = "media-job-list-v1\u0000" + snapshotId + "\u0000"
                            + tenantId + "\u0000" + principalId + "\u0000" + limit;
                    byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                            .digest(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    readVersion = java.util.HexFormat.of().formatHex(digest);
                } catch (java.security.NoSuchAlgorithmException unavailable) {
                    connection.rollback();
                    return JobListSnapshot.unknown();
                }
                connection.commit();
                return new JobListSnapshot(values, readVersion, observedAt);
            } catch (Exception failure) {
                rollback(connection, failure);
                if (isJobListQueryCanceled(failure)) return JobListSnapshot.unknown();
                if (failure instanceof RuntimeException runtimeFailure) throw runtimeFailure;
                if (failure instanceof SQLException sqlFailure) throw sqlFailure;
                throw new SQLException("Media job-list snapshot failed", failure);
            }
        } catch (Exception failure) {
            if (failure instanceof MediaJobListUnavailableException unavailable) throw unavailable;
            if (isJobListQueryCanceled(failure)) return JobListSnapshot.unknown();
            throw new MediaJobListUnavailableException("Unable to read a coherent Media job-list snapshot", failure);
        }
    }

    private static boolean isJobListQueryCanceled(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof SQLException sqlFailure && "57014".equals(sqlFailure.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public JobLease claim(ProcessingJob expected, String ownerId, Instant expiresAt) {
        ensureOpen();
        java.util.Objects.requireNonNull(expected, "expected");
        if (ownerId == null || ownerId.isBlank()) throw new IllegalArgumentException("ownerId is required");
        if (expiresAt == null) {
            throw new IllegalArgumentException("lease expiry must be in the future");
        }
        // The durable fence stores epoch milliseconds. Return the exact same instant to
        // callers so the lease object cannot claim a nanosecond tail beyond persisted expiry.
        Instant persistedExpiry = Instant.ofEpochMilli(expiresAt.toEpochMilli());
        if (!persistedExpiry.isAfter(Instant.now())) {
            throw new IllegalArgumentException("lease expiry must be in the future");
        }
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT status,version,lease_owner,lease_token,lease_expires_at, "
                            + "EXISTS (SELECT 1 FROM media_processing_attempts a WHERE a.tenant_id=j.tenant_id "
                            + "AND a.job_id=j.job_id AND a.transcode_reservation IS NOT NULL) "
                            + "AS reserved_transcode FROM media_processing_jobs j WHERE tenant_id=? AND job_id=? FOR UPDATE")) {
                select.setString(1, expected.tenantId());
                select.setString(2, expected.jobId());
                long token;
                try (ResultSet result = select.executeQuery()) {
                    if (!result.next()
                            || result.getLong("version") != expected.version()
                            || terminal(JobStatus.valueOf(result.getString("status")))) {
                        throw new IllegalStateException("Media job cannot be leased from stale state");
                    }
                    if (result.getBoolean("reserved_transcode")) {
                        throw new IllegalStateException("Reserved typed transcode requires its owner activation");
                    }
                    Long priorExpiry = result.getObject("lease_expires_at") == null
                            ? null : result.getLong("lease_expires_at");
                    String priorOwner = result.getString("lease_owner");
                    if (priorExpiry != null && priorExpiry > System.currentTimeMillis()
                            && priorOwner != null && !ownerId.equals(priorOwner)) {
                        throw new IllegalStateException("Media job is leased by another worker");
                    }
                    token = Math.addExact(result.getLong("lease_token"), 1L);
                }
                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE media_processing_jobs SET lease_owner=?,lease_token=?,lease_expires_at=? "
                                + "WHERE tenant_id=? AND job_id=? AND version=?")) {
                    update.setString(1, ownerId);
                    update.setLong(2, token);
                    update.setLong(3, persistedExpiry.toEpochMilli());
                    update.setString(4, expected.tenantId());
                    update.setString(5, expected.jobId());
                    update.setLong(6, expected.version());
                    if (update.executeUpdate() != 1) {
                        throw new IllegalStateException("Media job changed while claiming its worker lease");
                    }
                }
                connection.commit();
                return new JobLease(expected.tenantId(), expected.jobId(), ownerId, token, persistedExpiry);
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("claim Media job worker lease", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open Media job lease transaction", failure);
        }
    }

    @Override
    public JobLease claimUnknownRecorderRenderReconciliation(
            ProcessingJob expectedUnknown, String ownerId, Instant expiresAt) {
        ensureOpen();
        Objects.requireNonNull(expectedUnknown, "expectedUnknown");
        if (expectedUnknown.jobType() != JobType.RENDER
                || expectedUnknown.status() != JobStatus.OUTCOME_UNKNOWN
                || !RenderSubmissionSnapshot.OPERATION_REF.equals(expectedUnknown.canonicalTargetOperationRef())
                || !Long.valueOf(1L).equals(expectedUnknown.canonicalTargetOperationVersion())) {
            throw new IllegalArgumentException("reconciliation requires the exact UNKNOWN canonical render job");
        }
        if (ownerId == null || ownerId.isBlank() || ownerId.length() > 128) {
            throw new IllegalArgumentException("reconciliation owner must be 1-128 characters");
        }
        if (expiresAt == null) throw new IllegalArgumentException("reconciliation lease expiry is required");
        Instant persistedExpiry = Instant.ofEpochMilli(expiresAt.toEpochMilli());
        long now = System.currentTimeMillis();
        if (!persistedExpiry.isAfter(Instant.ofEpochMilli(now))) {
            throw new IllegalArgumentException("reconciliation lease expiry must be in the future");
        }

        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                String priorOwner;
                Long priorExpiry;
                long priorFence;
                RenderSubmissionSnapshot persistedSnapshot;
                try (PreparedStatement select = connection.prepareStatement(
                        "SELECT request_id,principal_id,job_type,status,version,lease_owner,lease_token,lease_expires_at,"
                                + "COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                                + "canonical_target_operation_ref,canonical_target_operation_version,render_submission_snapshot "
                                + "FROM media_processing_jobs WHERE tenant_id=? AND job_id=? FOR UPDATE")) {
                    select.setString(1, expectedUnknown.tenantId());
                    select.setString(2, expectedUnknown.jobId());
                    try (ResultSet row = select.executeQuery()) {
                        if (!row.next() || !expectedUnknown.requestId().equals(row.getString("request_id"))
                                || !expectedUnknown.principalId().equals(row.getString("principal_id"))
                                || !"RENDER".equals(row.getString("job_type"))
                                || !"OUTCOME_UNKNOWN".equals(row.getString("status"))
                                || row.getLong("version") != expectedUnknown.version()
                                || !expectedUnknown.requestFingerprint().equals(row.getString("job_fingerprint"))
                                || !RenderSubmissionSnapshot.OPERATION_REF.equals(
                                        row.getString("canonical_target_operation_ref"))
                                || row.getLong("canonical_target_operation_version") != 1L) {
                            throw new IllegalStateException("UNKNOWN recorder render changed before reconciliation claim");
                        }
                        priorOwner = row.getString("lease_owner");
                        priorExpiry = row.getObject("lease_expires_at", Long.class);
                        priorFence = row.getLong("lease_token");
                        // Clean shutdown releases owner/expiry while keeping the original monotonic fence.
                        if (priorFence < 1 || (priorOwner == null) != (priorExpiry == null)
                                || priorOwner != null && priorOwner.isBlank()) {
                            throw new IllegalStateException("UNKNOWN recorder render has no coherent prior effect lease fence");
                        }
                        if (priorExpiry != null && priorExpiry > now) {
                            throw new IllegalStateException("UNKNOWN recorder render still has a live job lease");
                        }
                        persistedSnapshot = decodeRenderSubmissionSnapshot(
                                row.getString("render_submission_snapshot"));
                    }
                }
                if (!expectedUnknown.tenantId().equals(persistedSnapshot.resolvedPlan().tenantId())
                        || !expectedUnknown.requestId().equals(persistedSnapshot.requestId())
                        || !expectedUnknown.requestFingerprint().equals(persistedSnapshot.requestFingerprint())) {
                    throw new IllegalStateException("UNKNOWN recorder render accepted snapshot changed");
                }
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT attempt_number,request_id,request_fingerprint,lease_owner,fencing_token,state,"
                                + "execution_kind,output_slot_id,provider_operation_id,provider_receipt_id "
                                + "FROM media_processing_attempts WHERE tenant_id=? AND job_id=? "
                                + "ORDER BY attempt_number DESC LIMIT 1 FOR UPDATE")) {
                    query.setString(1, expectedUnknown.tenantId());
                    query.setString(2, expectedUnknown.jobId());
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next() || !expectedUnknown.requestId().equals(row.getString("request_id"))
                                || !expectedUnknown.requestFingerprint().equals(row.getString("request_fingerprint"))
                                || row.getLong("fencing_token") < 1
                                || row.getLong("fencing_token") > priorFence
                                || !("DISPATCH_INTENDED".equals(row.getString("state"))
                                        || "DISPATCHED".equals(row.getString("state"))
                                        || "OUTCOME_UNKNOWN".equals(row.getString("state")))
                                || !AttemptExecutionKind.LOCAL_RENDER.name().equals(row.getString("execution_kind"))
                                || !persistedSnapshot.outputSlotId().equals(row.getString("output_slot_id"))
                                || row.getString("provider_operation_id") != null
                                || row.getString("provider_receipt_id") != null) {
                            throw new IllegalStateException("UNKNOWN recorder render attempt is not reconcilable");
                        }
                    }
                }
                long reconciliationFence = Math.addExact(priorFence, 1L);
                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE media_processing_jobs SET lease_owner=?,lease_token=?,lease_expires_at=? "
                                + "WHERE tenant_id=? AND job_id=? AND status='OUTCOME_UNKNOWN' AND version=? "
                                + "AND lease_owner IS NOT DISTINCT FROM ? AND lease_token=? "
                                + "AND lease_expires_at IS NOT DISTINCT FROM ?")) {
                    update.setString(1, ownerId);
                    update.setLong(2, reconciliationFence);
                    update.setLong(3, persistedExpiry.toEpochMilli());
                    update.setString(4, expectedUnknown.tenantId());
                    update.setString(5, expectedUnknown.jobId());
                    update.setLong(6, expectedUnknown.version());
                    update.setString(7, priorOwner);
                    update.setLong(8, priorFence);
                    update.setObject(9, priorExpiry, java.sql.Types.BIGINT);
                    if (update.executeUpdate() != 1) {
                        throw new IllegalStateException("UNKNOWN recorder render reconciliation lease changed");
                    }
                }
                connection.commit();
                return new JobLease(expectedUnknown.tenantId(), expectedUnknown.jobId(), ownerId,
                        reconciliationFence, persistedExpiry);
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("claim UNKNOWN recorder render reconciliation", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open UNKNOWN recorder render reconciliation claim", failure);
        }
    }

    @Override
    public boolean leaseValid(JobLease lease) {
        ensureOpen();
        if (lease == null || !lease.expiresAt().isAfter(Instant.now())) return false;
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT status FROM media_processing_jobs WHERE tenant_id=? AND job_id=? "
                             + "AND lease_owner=? AND lease_token=? AND lease_expires_at>?")) {
            statement.setString(1, lease.tenantId());
            statement.setString(2, lease.jobId());
            statement.setString(3, lease.ownerId());
            statement.setLong(4, lease.fencingToken());
            statement.setLong(5, System.currentTimeMillis());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() && !terminal(JobStatus.valueOf(result.getString("status")));
            }
        } catch (SQLException failure) {
            throw databaseFailure("verify Media job worker lease", failure);
        }
    }

    @Override
    public boolean unknownRecorderRenderReconciliationLeaseValid(JobLease lease) {
        ensureOpen();
        if (lease == null || !lease.ownerId().startsWith(UNKNOWN_RENDER_RECONCILIATION_OWNER_PREFIX)
                || !lease.expiresAt().isAfter(Instant.now())) {
            return false;
        }
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT 1 FROM media_processing_jobs WHERE tenant_id=? AND job_id=? "
                             + "AND job_type='RENDER' AND status='OUTCOME_UNKNOWN' "
                             + "AND canonical_target_operation_ref=? AND canonical_target_operation_version=1 "
                             + "AND lease_owner=? AND lease_token=? AND lease_expires_at>?")) {
            statement.setString(1, lease.tenantId());
            statement.setString(2, lease.jobId());
            statement.setString(3, RenderSubmissionSnapshot.OPERATION_REF);
            statement.setString(4, lease.ownerId());
            statement.setLong(5, lease.fencingToken());
            statement.setLong(6, System.currentTimeMillis());
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        } catch (SQLException failure) {
            throw databaseFailure("verify UNKNOWN recorder render reconciliation lease", failure);
        }
    }

    @Override
    public void release(JobLease lease) {
        ensureOpen();
        if (lease == null) return;
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE media_processing_jobs SET lease_owner=NULL,lease_expires_at=NULL "
                             + "WHERE tenant_id=? AND job_id=? AND lease_owner=? AND lease_token=?")) {
            statement.setString(1, lease.tenantId());
            statement.setString(2, lease.jobId());
            statement.setString(3, lease.ownerId());
            statement.setLong(4, lease.fencingToken());
            statement.executeUpdate();
        } catch (SQLException failure) {
            throw databaseFailure("release Media job worker lease", failure);
        }
    }

    @Override
    public List<ProcessingJob> recoverable(int limit) {
        return recoverableAfter(limit, null);
    }

    @Override
    public List<ProcessingJob> recoverableAfter(int limit, RecoveryCursor cursor) {
        ensureOpen();
        if (limit < 1 || limit > 1_000) throw new IllegalArgumentException("limit must be between 1 and 1000");
        List<ProcessingJob> values = new ArrayList<>();
        String after = cursor == null ? "" : "AND (created_at>? OR (created_at=? AND tenant_id>?) "
                + "OR (created_at=? AND tenant_id=? AND job_id>?)) ";
        // A reserved transcode is normally preserved for authenticated delegation replay. An
        // authenticated cancellation before dispatch must instead reach startup reconciliation.
        // PostgreSQL inspects the exact nested object. H2 stores the same compact JSON text.
        String cancellation = state.postgresqlConfigured()
                ? "CAST(j.result_json AS jsonb) #>> '{cancellationRequest,operationRef}' = 'media.operation-slice.cancel-job' "
                    + "AND CAST(j.result_json AS jsonb) #>> '{cancellationRequest,state}' = 'CANCEL_REQUESTED' "
                    + "AND CAST(j.result_json AS jsonb) #>> '{cancellationRequest,providerOutcome}' = 'NO_DISPATCH' "
                : "j.result_json LIKE '%\"cancellationRequest\"%' "
                    + "AND j.result_json LIKE '%\"operationRef\":\"media.operation-slice.cancel-job\"%' "
                    + "AND j.result_json LIKE '%\"state\":\"CANCEL_REQUESTED\"%' "
                    + "AND j.result_json LIKE '%\"providerOutcome\":\"NO_DISPATCH\"%' ";
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT tenant_id,job_id,request_id,principal_id,artifact_id,job_type,provider_id,status,"
                             + "created_at,started_at,completed_at,result_json,failure_code,version,expected_artifact_version,"
                             + "COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                             + "canonical_target_operation_ref,canonical_target_operation_version "
                             + "FROM media_processing_jobs j WHERE status IN ('ACCEPTED','RUNNING') "
                             + "AND (lease_expires_at IS NULL OR lease_expires_at<=?) "
                             + "AND NOT EXISTS (SELECT 1 FROM media_processing_attempts a WHERE a.tenant_id=j.tenant_id "
                             + "AND a.job_id=j.job_id AND a.transcode_reservation IS NOT NULL "
                             + "AND a.state='DISPATCH_INTENDED' AND a.transcode_effect_started IS NULL AND j.status='ACCEPTED' "
                             + "AND NOT COALESCE((j.status='ACCEPTED' AND j.job_type='TRANSCODE' "
                             + "AND j.canonical_target_operation_ref='media.operation.capability.media-deliver-transcode' "
                             + "AND j.canonical_target_operation_version=1 AND a.provider_operation_id IS NULL "
                             + "AND a.provider_receipt_id IS NULL AND COALESCE((" + cancellation + "), FALSE)), FALSE)) "
                             + after + "ORDER BY created_at,tenant_id,job_id LIMIT ?")) {
            int parameter = 1;
            statement.setLong(parameter++, System.currentTimeMillis());
            if (cursor != null) {
                long createdAt = cursor.createdAt().toEpochMilli();
                statement.setLong(parameter++, createdAt);
                statement.setLong(parameter++, createdAt);
                statement.setString(parameter++, cursor.tenantId());
                statement.setLong(parameter++, createdAt);
                statement.setString(parameter++, cursor.tenantId());
                statement.setString(parameter++, cursor.jobId());
            }
            statement.setInt(parameter, limit);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    values.add(read(result.getString("tenant_id"), result.getString("job_id"), result));
                }
            }
            return List.copyOf(values);
        } catch (SQLException failure) {
            throw databaseFailure("list recoverable Media jobs", failure);
        }
    }

    @Override
    public AttemptStart startAttempt(
            ProcessingJob accepted, ProcessingJob running, JobLease lease,
            int attemptNumber, String requestFingerprint) {
        if (accepted == null || accepted.jobType() == JobType.RENDER) {
            throw new IllegalArgumentException("provider attempt start cannot execute a render job");
        }
        if (MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(accepted.canonicalTargetOperationRef())) {
            throw new IllegalArgumentException("typed transcode requires its reserved attempt activation");
        }
        return startAttemptInternal(accepted, running, lease, attemptNumber, requestFingerprint,
                AttemptExecutionKind.PROVIDER, "");
    }

    @Override
    public JobLease activateTranscodeReservation(
            ProcessingJob expected, MediaTranscodeSubmissionSnapshot snapshot, ReservationFacts reservation,
            DispatchAuthority authority, String ownerId, Instant expiresAt) {
        return activateTranscodeReservationWithReadback(expected, snapshot, reservation, authority, ownerId, expiresAt).lease();
    }

    @Override
    public TranscodeActivation activateTranscodeReservationWithReadback(
            ProcessingJob expected, MediaTranscodeSubmissionSnapshot snapshot, ReservationFacts reservation,
            DispatchAuthority authority, String ownerId, Instant expiresAt) {
        ensureOpen();
        if (ownerId == null || ownerId.isBlank() || expiresAt == null) {
            throw new IllegalArgumentException("Transcode worker owner and expiry are required");
        }
        Instant expiry = Instant.ofEpochMilli(expiresAt.toEpochMilli());
        return mutateTranscodeReservation(expected, snapshot, reservation, authority, (connection, row, now) -> {
            if (!expiry.isAfter(now) || row.leaseExpiresAt() != null && row.leaseExpiresAt() > now.toEpochMilli()) {
                throw new IllegalStateException("Transcode activation requires an available worker lease");
            }
            if (row.job().status() == JobStatus.ACCEPTED && row.leaseOwner() != null
                    || row.job().status() == JobStatus.RUNNING && row.leaseOwner() == null) {
                throw new IllegalStateException("Transcode reservation worker state is inconsistent");
            }
            long nextFence = Math.addExact(row.fence(), 1);
            ProcessingJob running;
            ProcessingAttempt activated;
            try (PreparedStatement job = connection.prepareStatement("""
                    UPDATE media_processing_jobs
                    SET status='RUNNING', version=?, started_at=COALESCE(started_at,?),
                        lease_owner=?, lease_token=?, lease_expires_at=?
                    WHERE tenant_id=? AND job_id=? RETURNING *, request_fingerprint AS job_fingerprint
                    """);
                 PreparedStatement attempt = connection.prepareStatement("""
                    UPDATE media_processing_attempts
                    SET lease_owner=?, fencing_token=?, updated_at=?, observation_json=?
                    WHERE tenant_id=? AND job_id=? AND attempt_number=? RETURNING *
                    """)) {
                job.setLong(1, Math.addExact(row.job().version(), 1L));
                job.setLong(2, now.toEpochMilli());
                job.setString(3, ownerId);
                job.setLong(4, nextFence);
                job.setLong(5, expiry.toEpochMilli());
                job.setString(6, expected.tenantId());
                job.setString(7, expected.jobId());
                try (ResultSet result = job.executeQuery()) {
                    if (!result.next()) throw new IllegalStateException("Transcode activation job changed");
                    running = read(expected.tenantId(), expected.jobId(), result);
                }

                attempt.setString(1, ownerId);
                attempt.setLong(2, nextFence);
                attempt.setLong(3, now.toEpochMilli());
                attempt.setString(4, json(Map.of("activationAuthorityDecisionRefs", authority.decisionRefs(),
                        "activatedAt", now.toString())));
                attempt.setString(5, expected.tenantId());
                attempt.setString(6, expected.jobId());
                attempt.setInt(7, FIRST_TRANSCODE_ATTEMPT);
                try (ResultSet result = attempt.executeQuery()) {
                    if (!result.next()) throw new IllegalStateException("Transcode activation attempt changed");
                    activated = readProcessingAttempt(expected.tenantId(), expected.jobId(), result);
                }
            }
            return new TranscodeActivation(new JobLease(expected.tenantId(), expected.jobId(), ownerId, nextFence, expiry),
                    running, activated);
        });
    }

    @Override
    public void markTranscodeEffectStarted(
            ProcessingJob running, MediaTranscodeSubmissionSnapshot snapshot, ReservationFacts reservation,
            DispatchAuthority authority, JobLease lease) {
        persistTranscodeEffect(running, snapshot, reservation, authority, lease, null);
    }

    @Override
    public ProcessingAttempt markTranscodeEffectStartedWithReceipt(
            TranscodeActivation activation, MediaTranscodeSubmissionSnapshot snapshot, ReservationFacts reservation,
            DispatchAuthority authority, ProviderAttemptIdentity identity) {
        return persistTranscodeEffect(activation.running(), snapshot, reservation, authority,
                activation.lease(), Objects.requireNonNull(identity, "identity"));
    }

    private ProcessingAttempt persistTranscodeEffect(
            ProcessingJob running, MediaTranscodeSubmissionSnapshot snapshot, ReservationFacts reservation,
            DispatchAuthority authority, JobLease lease, ProviderAttemptIdentity identity) {
        ensureOpen();
        Objects.requireNonNull(lease, "lease");
        if (running.status() != JobStatus.RUNNING || !running.tenantId().equals(lease.tenantId())
                || !running.jobId().equals(lease.jobId())) {
            throw new IllegalArgumentException("Transcode marker requires the exact running job lease");
        }
        return mutateTranscodeReservation(running, snapshot, reservation, authority, (connection, row, now) -> {
            if (!lease.ownerId().equals(row.leaseOwner()) || lease.fencingToken() != row.fence()
                    || row.leaseExpiresAt() == null || row.leaseExpiresAt() <= now.toEpochMilli()
                    || row.leaseExpiresAt() != lease.expiresAt().toEpochMilli()) {
                throw new IllegalStateException("Transcode marker lease is stale");
            }
            String digest = authority.dispatchIntentId().substring("media-dispatch-intent-v1:".length());
            Map<String, Object> receipt = Map.of("receiptId", "media-effect-started-v1:" + digest,
                    "attemptId", MediaAttemptId.fromPersistedKey(running.tenantId(), running.jobId(), FIRST_TRANSCODE_ATTEMPT),
                    "fencingToken", row.fence(), "providerRef", running.providerId(),
                    "requestFingerprint", running.requestFingerprint(), "recordedAt", now.toString(),
                    "authorityDecisionRefs", authority.decisionRefs());
            try (PreparedStatement marker = connection.prepareStatement("""
                    UPDATE media_processing_attempts
                    SET state='DISPATCHED', updated_at=?, transcode_effect_started=CAST(? AS jsonb),
                        provider_operation_id=?, provider_receipt_id=?
                    WHERE tenant_id=? AND job_id=? AND attempt_number=? AND transcode_effect_started IS NULL
                      AND lease_owner=? AND fencing_token=? AND state='DISPATCH_INTENDED'
                      AND execution_kind='PROVIDER' AND provider_operation_id IS NULL AND provider_receipt_id IS NULL
                      AND ? > clock_timestamp() AND ? > clock_timestamp()
                    RETURNING *
                    """)) {
                marker.setLong(1, now.toEpochMilli());
                marker.setString(2, json(receipt));
                marker.setString(3, identity == null ? null : identity.providerOperationId());
                marker.setString(4, identity == null ? null : identity.providerReceiptId());
                marker.setString(5, running.tenantId());
                marker.setString(6, running.jobId());
                marker.setInt(7, FIRST_TRANSCODE_ATTEMPT);
                marker.setString(8, lease.ownerId());
                marker.setLong(9, lease.fencingToken());
                marker.setTimestamp(10, new Timestamp(row.leaseExpiresAt()));
                marker.setTimestamp(11, Timestamp.from(authority.validUntil()));
                try (ResultSet result = marker.executeQuery()) {
                    if (!result.next()) throw new IllegalStateException("Transcode effect marker fence is stale");
                    ProcessingAttempt stored = readProcessingAttempt(running.tenantId(), running.jobId(), result);
                    if (identity != null && (!identity.providerOperationId().equals(stored.providerOperationId())
                            || !identity.providerReceiptId().equals(stored.providerReceiptId()))) {
                        throw new IllegalStateException("Transcode attempt identity changed");
                    }
                    return stored;
                }
            }
        });
    }

    private record ReservedTranscodeJob(ProcessingJob job, long fence, String leaseOwner, Long leaseExpiresAt,
            String submissionSnapshot) { }

    @FunctionalInterface
    private interface TranscodeReservationMutation<T> {
        T apply(Connection connection, ReservedTranscodeJob row, Instant now) throws SQLException;
    }

    private <T> T mutateTranscodeReservation(ProcessingJob expected, MediaTranscodeSubmissionSnapshot snapshot,
            ReservationFacts reservation, DispatchAuthority authority, TranscodeReservationMutation<T> mutation) {
        Objects.requireNonNull(snapshot, "snapshot").requireJobBinding(expected);
        Objects.requireNonNull(reservation, "reservation");
        Objects.requireNonNull(authority, "authority");
        if (!expected.tenantId().equals(authority.tenantId())
                || !expected.principalId().equals(authority.principalId())
                || !expected.jobId().equals(authority.jobId())
                || !expected.requestFingerprint().equals(authority.requestFingerprint())
                || !transcodeReservation(expected, reservation).dispatchIntentId().equals(authority.dispatchIntentId())
                || expected.version() != authority.jobVersion()) {
            throw new IllegalArgumentException("Transcode authority does not bind the exact reservation");
        }
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                ReservedTranscodeJob row = lockReservedTranscodeJob(connection, expected);
                if (row.fence() != authority.executionFence() || hasCancellationRequest(row.job())) {
                    throw new IllegalStateException("Transcode reservation fence changed or cancellation was requested");
                }
                verifyTranscodeSnapshot(row.submissionSnapshot(), row.job(), snapshot);
                lockUnmarkedTranscodeAttempt(connection, row, reservation);
                Instant now = currentDatabaseTime(connection);
                if (authority.checkedAt().isAfter(now) || !authority.validUntil().isAfter(now)) {
                    throw new IllegalStateException("Transcode dispatch authority is stale");
                }
                T result = mutation.apply(connection, row, now);
                connection.commit();
                return result;
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("mutate reserved transcode attempt", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open reserved transcode transaction", failure);
        }
    }

    private ReservedTranscodeJob lockReservedTranscodeJob(Connection connection, ProcessingJob expected)
            throws SQLException {
        ReservedTranscodeJob locked = readLockedTranscodeJob(connection, expected.tenantId(), expected.jobId());
        if (!expected.equals(locked.job())) throw new MediaJobStoreConflictException("Transcode reservation job changed");
        if (locked.job().status() != JobStatus.ACCEPTED && locked.job().status() != JobStatus.RUNNING)
            throw new IllegalStateException("Transcode reservation job is not active");
        return locked;
    }

    private ReservedTranscodeJob readLockedTranscodeJob(Connection connection, String tenantId, String jobId)
            throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT *, request_fingerprint AS job_fingerprint FROM media_processing_jobs
                WHERE tenant_id=? AND job_id=? FOR UPDATE
                """)) {
            query.setString(1, tenantId);
            query.setString(2, jobId);
            try (ResultSet result = query.executeQuery()) {
                if (!result.next()) throw new IllegalStateException("Transcode reservation job is unavailable");
                ProcessingJob actual = read(tenantId, jobId, result);
                return new ReservedTranscodeJob(actual, result.getLong("lease_token"),
                        result.getString("lease_owner"), nullableLongValue(result, "lease_expires_at"),
                        result.getString("transcode_submission_snapshot"));
            }
        }
    }

    private void lockUnmarkedTranscodeAttempt(Connection connection, ReservedTranscodeJob row,
            ReservationFacts reservation)
            throws SQLException {
        lockUnmarkedTranscodeAttempt(connection, row, reservation, false);
    }

    private void lockUnmarkedTranscodeAttempt(Connection connection, ReservedTranscodeJob row,
            ReservationFacts reservation, boolean releasedOwnerAllowed) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT lease_owner, fencing_token, state, transcode_effect_started IS NOT NULL AS marked,
                       provider_operation_id, provider_receipt_id, result_digest, outputs_recorded,
                       transcode_reservation::text AS transcode_reservation, request_fingerprint, request_id, provider_id,
                       NOT EXISTS (SELECT 1 FROM media_processing_attempt_outputs o
                           WHERE o.tenant_id=a.tenant_id AND o.job_id=a.job_id) AS no_outputs,
                       NOT EXISTS (SELECT 1 FROM media_processing_attempts b
                           WHERE b.tenant_id=a.tenant_id AND b.job_id=a.job_id
                             AND b.attempt_number<>a.attempt_number) AS sole_attempt
                FROM media_processing_attempts a WHERE tenant_id=? AND job_id=? AND attempt_number=? FOR UPDATE
                """)) {
            query.setString(1, row.job().tenantId());
            query.setString(2, row.job().jobId());
            query.setInt(3, FIRST_TRANSCODE_ATTEMPT);
            try (ResultSet result = query.executeQuery()) {
                if (!result.next() || !"DISPATCH_INTENDED".equals(result.getString("state"))
                        || result.getBoolean("marked") || result.getLong("fencing_token") != row.fence()
                        || !(Objects.equals(row.leaseOwner(), result.getString("lease_owner"))
                            || releasedOwnerAllowed && row.leaseOwner() == null
                            && result.getString("lease_owner") != null && !result.getString("lease_owner").isBlank())
                        || result.getString("provider_operation_id") != null
                        || result.getString("provider_receipt_id") != null
                        || result.getString("result_digest") != null || result.getBoolean("outputs_recorded")
                        || !result.getBoolean("no_outputs") || !result.getBoolean("sole_attempt")) {
                    throw new IllegalStateException("Transcode attempt cannot prove that its effect is unstarted");
                }
                verifyTranscodeReservation(result, row.job(), reservation);
            }
        }
    }

    @Override
    public AttemptStart startRenderAttempt(
            ProcessingJob accepted, ProcessingJob running, JobLease lease,
            int attemptNumber, String requestFingerprint, String outputSlotId) {
        Objects.requireNonNull(accepted, "accepted");
        String slot = Objects.requireNonNull(outputSlotId, "outputSlotId");
        RenderSubmissionSnapshot snapshot = findRenderSubmissionSnapshot(
                accepted.tenantId(), accepted.jobId()).orElseThrow(() ->
                        new IllegalStateException("render job has no durable accepted submission snapshot"));
        if (accepted.jobType() != JobType.RENDER || !accepted.requestFingerprint().equals(requestFingerprint)
                || !snapshot.requestFingerprint().equals(requestFingerprint)
                || !snapshot.outputSlotId().equals(slot)) {
            throw new IllegalArgumentException("local render attempt does not match its accepted job and output slot");
        }
        return startAttemptInternal(accepted, running, lease, attemptNumber, requestFingerprint,
                AttemptExecutionKind.LOCAL_RENDER, slot);
    }

    @Override
    public void markRenderDispatched(ProcessingJob running, ProcessingAttempt attempt, JobLease lease) {
        ensureOpen();
        Objects.requireNonNull(running, "running");
        Objects.requireNonNull(attempt, "attempt");
        Objects.requireNonNull(lease, "lease");
        if (running.status() != JobStatus.RUNNING || running.jobType() != JobType.RENDER
                || !RenderSubmissionSnapshot.OPERATION_REF.equals(running.canonicalTargetOperationRef())
                || !Long.valueOf(1L).equals(running.canonicalTargetOperationVersion())
                || attempt.executionKind() != AttemptExecutionKind.LOCAL_RENDER
                || !attempt.tenantId().equals(running.tenantId()) || !attempt.jobId().equals(running.jobId())
                || !attempt.requestId().equals(running.requestId())
                || !attempt.requestFingerprint().equals(running.requestFingerprint())
                || attempt.fencingToken() != lease.fencingToken()
                || !lease.tenantId().equals(running.tenantId()) || !lease.jobId().equals(running.jobId())) {
            throw new IllegalArgumentException("render dispatch marker identity does not match its exact job fence");
        }
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                String snapshotJson;
                String leaseOwner;
                long leaseToken;
                long leaseExpiresAt;
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT principal_id,status,version,request_id,"
                                + "COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                                + "canonical_target_operation_ref,"
                                + "canonical_target_operation_version,render_submission_snapshot,lease_owner,lease_token,"
                                + "lease_expires_at FROM media_processing_jobs WHERE tenant_id=? AND job_id=? FOR UPDATE")) {
                    query.setString(1, running.tenantId());
                    query.setString(2, running.jobId());
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next() || !"RUNNING".equals(row.getString("status"))
                                || row.getLong("version") != running.version()
                                || !running.requestId().equals(row.getString("request_id"))
                                || !running.requestFingerprint().equals(row.getString("job_fingerprint"))
                                || !RenderSubmissionSnapshot.OPERATION_REF.equals(
                                        row.getString("canonical_target_operation_ref"))
                                || row.getLong("canonical_target_operation_version") != 1L) {
                            throw new IllegalStateException("render dispatch job fence changed");
                        }
                        snapshotJson = row.getString("render_submission_snapshot");
                        leaseOwner = row.getString("lease_owner");
                        leaseToken = row.getLong("lease_token");
                        leaseExpiresAt = row.getLong("lease_expires_at");
                    }
                }
                Instant databaseNow = currentDatabaseTime(connection);
                if (!lease.ownerId().equals(leaseOwner) || lease.fencingToken() != leaseToken
                        || leaseExpiresAt <= databaseNow.toEpochMilli()) {
                    throw new IllegalStateException("render dispatch marker lease is stale");
                }
                RenderSubmissionSnapshot snapshot = decodeRenderSubmissionSnapshot(snapshotJson);
                if (snapshot == null || !snapshot.requestId().equals(running.requestId())
                        || !snapshot.requestFingerprint().equals(running.requestFingerprint())
                        || !snapshot.outputSlotId().equals(attempt.outputSlotId())
                        || !snapshot.resolvedPlan().tenantId().equals(running.tenantId())) {
                    throw new IllegalStateException("render dispatch marker snapshot changed");
                }
                try (PreparedStatement attemptFence = connection.prepareStatement(
                        "SELECT state,observation_json,request_id,request_fingerprint,lease_owner,fencing_token,"
                                + "output_slot_id,provider_operation_id,provider_receipt_id,outputs_recorded "
                                + "FROM media_processing_attempts WHERE tenant_id=? AND job_id=? AND attempt_number=? FOR UPDATE")) {
                    attemptFence.setString(1, attempt.tenantId());
                    attemptFence.setString(2, attempt.jobId());
                    attemptFence.setInt(3, attempt.attemptNumber());
                    try (ResultSet row = attemptFence.executeQuery()) {
                        if (!row.next() || !"DISPATCH_INTENDED".equals(row.getString("state"))
                                || !running.requestId().equals(row.getString("request_id"))
                                || !running.requestFingerprint().equals(row.getString("request_fingerprint"))
                                || !lease.ownerId().equals(row.getString("lease_owner"))
                                || lease.fencingToken() != row.getLong("fencing_token")
                                || !snapshot.outputSlotId().equals(row.getString("output_slot_id"))
                                || row.getString("provider_operation_id") != null
                                || row.getString("provider_receipt_id") != null
                                || row.getBoolean("outputs_recorded")) {
                            throw new IllegalStateException("render dispatch attempt marker fence changed");
                        }
                        Map<String, Object> observation = objectMap(row.getString("observation_json"));
                        if (!MediaRuntimeContracts.LOCAL_RENDER_DISPATCH_PROTOCOL_REF.equals(
                                        observation.get("dispatchProtocolRef"))
                                || !"DISPATCH_INTENDED".equals(observation.get("dispatchState"))) {
                            throw new IllegalStateException("render attempt has no current dispatch protocol intent");
                        }
                    }
                }
                try (PreparedStatement updateAttempt = connection.prepareStatement(
                        "UPDATE media_processing_attempts SET state='DISPATCHED',observation_json=?,updated_at=? "
                                + "WHERE tenant_id=? AND job_id=? AND attempt_number=? AND request_id=? "
                                + "AND request_fingerprint=? AND lease_owner=? AND fencing_token=? "
                                + "AND execution_kind='LOCAL_RENDER' AND output_slot_id=? "
                                + "AND provider_operation_id IS NULL AND provider_receipt_id IS NULL "
                                + "AND outputs_recorded=FALSE AND state='DISPATCH_INTENDED'")) {
                    updateAttempt.setString(1, json(Map.of(
                            "dispatchProtocolRef", MediaRuntimeContracts.LOCAL_RENDER_DISPATCH_PROTOCOL_REF,
                            "dispatchState", "DISPATCHED",
                            "boundary", "first-mutating-local-ffmpeg-process",
                            "markedAt", databaseNow.toString())));
                    updateAttempt.setLong(2, databaseNow.toEpochMilli());
                    updateAttempt.setString(3, attempt.tenantId());
                    updateAttempt.setString(4, attempt.jobId());
                    updateAttempt.setInt(5, attempt.attemptNumber());
                    updateAttempt.setString(6, attempt.requestId());
                    updateAttempt.setString(7, attempt.requestFingerprint());
                    updateAttempt.setString(8, lease.ownerId());
                    updateAttempt.setLong(9, lease.fencingToken());
                    updateAttempt.setString(10, attempt.outputSlotId());
                    if (updateAttempt.executeUpdate() != 1) {
                        throw new IllegalStateException("render dispatch attempt marker fence changed");
                    }
                }
                connection.commit();
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("persist local render dispatch marker", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open local render dispatch marker transaction", failure);
        }
    }

    private AttemptStart startAttemptInternal(
            ProcessingJob accepted, ProcessingJob running, JobLease lease,
            int attemptNumber, String requestFingerprint,
            AttemptExecutionKind executionKind, String outputSlotId) {
        ensureOpen();
        java.util.Objects.requireNonNull(accepted, "accepted");
        java.util.Objects.requireNonNull(running, "running");
        java.util.Objects.requireNonNull(lease, "lease");
        if (!accepted.tenantId().equals(lease.tenantId()) || !accepted.jobId().equals(lease.jobId())
                || running.status() != JobStatus.RUNNING || running.version() != accepted.version() + 1
                || !running.tenantId().equals(accepted.tenantId()) || !running.jobId().equals(accepted.jobId())
                || !running.requestId().equals(accepted.requestId())
                || !running.principalId().equals(accepted.principalId())
                || !Objects.equals(running.artifactId(), accepted.artifactId())
                || running.jobType() != accepted.jobType()
                || !Objects.equals(running.providerId(), accepted.providerId())
                || !running.expectedArtifactVersion().equals(accepted.expectedArtifactVersion())) {
            throw new IllegalArgumentException("attempt lease identity does not match job");
        }
        if ((executionKind == AttemptExecutionKind.LOCAL_RENDER) != (accepted.jobType() == JobType.RENDER)
                || (executionKind == AttemptExecutionKind.PROVIDER && accepted.providerId().isBlank())
                || (executionKind == AttemptExecutionKind.LOCAL_RENDER
                    && (!accepted.providerId().isBlank() || outputSlotId.isBlank()))) {
            throw new IllegalArgumentException("attempt execution kind does not match the accepted job");
        }
        if (attemptNumber < 1 || requestFingerprint == null || !requestFingerprint.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("attempt number and canonical request fingerprint are required");
        }
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement lock = connection.prepareStatement(
                        "SELECT status,version,lease_owner,lease_token,lease_expires_at FROM media_processing_jobs "
                                + "WHERE tenant_id=? AND job_id=? FOR UPDATE")) {
                    lock.setString(1, accepted.tenantId());
                    lock.setString(2, accepted.jobId());
                    try (ResultSet row = lock.executeQuery()) {
                        if (!row.next() || row.getLong("version") != accepted.version()
                                || !"ACCEPTED".equals(row.getString("status"))
                                || !lease.ownerId().equals(row.getString("lease_owner"))
                                || lease.fencingToken() != row.getLong("lease_token")
                                || row.getLong("lease_expires_at") <= System.currentTimeMillis()) {
                            throw new IllegalStateException("stale Media attempt fence");
                        }
                    }
                }
                try (PreparedStatement updateJob = connection.prepareStatement(
                        "UPDATE media_processing_jobs SET status='RUNNING',started_at=?,completed_at=NULL,"
                                + "result_json='{}',failure_code='',version=? WHERE tenant_id=? AND job_id=? "
                                + "AND status='ACCEPTED' AND version=? AND lease_owner=? AND lease_token=? AND lease_expires_at>?")) {
                    updateJob.setLong(1, running.startedAt() == null ? System.currentTimeMillis() : running.startedAt().toEpochMilli());
                    updateJob.setLong(2, running.version());
                    updateJob.setString(3, accepted.tenantId());
                    updateJob.setString(4, accepted.jobId());
                    updateJob.setLong(5, accepted.version());
                    updateJob.setString(6, lease.ownerId());
                    updateJob.setLong(7, lease.fencingToken());
                    updateJob.setLong(8, System.currentTimeMillis());
                    if (updateJob.executeUpdate() != 1) throw new IllegalStateException("stale Media start-attempt job fence");
                }
                ProcessingAttempt attempt = new ProcessingAttempt(
                        accepted.tenantId(), accepted.jobId(), accepted.requestId(), attemptNumber,
                        lease.fencingToken(), requestFingerprint, accepted.providerId(), "", "",
                        AttemptFinality.UNKNOWN, "", "", null, executionKind, outputSlotId);
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO media_processing_attempts (tenant_id,job_id,attempt_number,request_id,provider_id,"
                                + "request_fingerprint,lease_owner,fencing_token,state,provider_operation_id,provider_receipt_id,"
                                + "result_json,result_digest,provenance_json,observation_json,created_at,updated_at,observed_at,"
                                + "execution_kind,output_slot_id) "
                                + "VALUES (?,?,?,?,?,?,?,?,'DISPATCH_INTENDED',NULL,NULL,'{}',NULL,'{}',?,?,?,NULL,?,?)")) {
                    insert.setString(1, attempt.tenantId());
                    insert.setString(2, attempt.jobId());
                    insert.setInt(3, attempt.attemptNumber());
                    insert.setString(4, attempt.requestId());
                    if (attempt.providerId().isBlank()) insert.setNull(5, java.sql.Types.VARCHAR);
                    else insert.setString(5, attempt.providerId());
                    insert.setString(6, attempt.requestFingerprint());
                    insert.setString(7, lease.ownerId());
                    insert.setLong(8, lease.fencingToken());
                    Map<String, Object> observation = executionKind == AttemptExecutionKind.LOCAL_RENDER
                            ? Map.of("dispatchProtocolRef", MediaRuntimeContracts.LOCAL_RENDER_DISPATCH_PROTOCOL_REF,
                                    "dispatchState", "DISPATCH_INTENDED")
                            : Map.of();
                    insert.setString(9, json(observation));
                    insert.setLong(10, System.currentTimeMillis());
                    insert.setLong(11, System.currentTimeMillis());
                    insert.setString(12, executionKind.name());
                    if (outputSlotId.isBlank()) insert.setNull(13, java.sql.Types.VARCHAR);
                    else insert.setString(13, outputSlotId);
                    insert.executeUpdate();
                }
                Map<String, Object> payload = new java.util.LinkedHashMap<>();
                payload.put("jobId", attempt.jobId());
                payload.put("requestId", attempt.requestId());
                payload.put("attemptNumber", attempt.attemptNumber());
                payload.put("fencingToken", attempt.fencingToken());
                payload.put("executionKind", attempt.executionKind().name());
                payload.put("state", "DISPATCH_INTENDED");
                if (!attempt.providerId().isBlank()) payload.put("providerId", attempt.providerId());
                if (!attempt.outputSlotId().isBlank()) payload.put("outputSlotId", attempt.outputSlotId());
                PostgresqlMediaLifecycleOutboxWriter.insert(connection, state.mapper(), new MediaLifecycleEvent(
                        "media:attempt-dispatch:" + attempt.jobId() + ":" + attempt.attemptNumber(),
                        "media.job.attempt.dispatch_intended", attempt.tenantId(), accepted.principalId(),
                        attempt.requestId(), attempt.requestId(), "job", attempt.jobId(), running.version(),
                        "INTERNAL", Instant.now(), payload), state.lifecycleIdentifierRedactor());
                connection.commit();
                return new AttemptStart(running, attempt);
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("atomically start fenced Media attempt", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open atomic Media attempt transaction", failure);
        }
    }

    @Override
    public long countByStatus(JobStatus status) {
        ensureOpen();
        java.util.Objects.requireNonNull(status, "status");
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_processing_jobs WHERE status=?")) {
            statement.setString(1, status.name());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getLong(1) : 0L;
            }
        } catch (SQLException failure) {
            throw databaseFailure("count Media jobs by status", failure);
        }
    }

    @Override
    public long countOverdueLeases(Instant now) {
        ensureOpen();
        java.util.Objects.requireNonNull(now, "now");
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_processing_jobs "
                             + "WHERE status='RUNNING' AND lease_expires_at IS NOT NULL AND lease_expires_at<=?")) {
            statement.setLong(1, now.toEpochMilli());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getLong(1) : 0L;
            }
        } catch (SQLException failure) {
            throw databaseFailure("count overdue Media job leases", failure);
        }
    }

    @Override
    @Deprecated(forRemoval = false)
    public StartedJobAttempt startAttempt(ProcessingJob expected, String ownerId, Instant expiresAt, String providerId) {
        throw new UnsupportedOperationException(
                "Legacy JobAttempt writes are disabled; use the canonical ProcessingAttempt API");
    }

    @Override
    public ProcessingAttempt recordProviderReceipt(
            ProcessingAttempt attempt, JobLease lease, String providerOperationId, String providerReceiptId) {
        ensureOpen();
        java.util.Objects.requireNonNull(attempt, "attempt");
        java.util.Objects.requireNonNull(lease, "lease");
        if (!attempt.tenantId().equals(lease.tenantId()) || !attempt.jobId().equals(lease.jobId())
                || attempt.fencingToken() != lease.fencingToken()) {
            throw new IllegalArgumentException("provider receipt lease identity does not match attempt");
        }
        if (providerOperationId == null || providerOperationId.isBlank()
                || providerReceiptId == null || providerReceiptId.isBlank()) {
            throw new IllegalArgumentException("provider operation and receipt IDs are required");
        }
        String sql = "UPDATE media_processing_attempts a SET provider_operation_id=?,provider_receipt_id=?,updated_at=? "
                + "FROM media_processing_jobs j WHERE a.tenant_id=? AND a.job_id=? AND a.attempt_number=? "
                + "AND a.fencing_token=? AND a.request_id=? AND a.provider_id=? AND a.request_fingerprint=? "
                + "AND a.lease_owner=? AND ((a.transcode_reservation IS NULL AND a.state='DISPATCH_INTENDED') "
                + "OR (a.transcode_effect_started IS NOT NULL AND a.state='DISPATCHED')) "
                + "AND a.provider_operation_id IS NULL AND a.provider_receipt_id IS NULL "
                + "AND j.tenant_id=a.tenant_id AND j.job_id=a.job_id "
                + "AND j.lease_owner=? AND j.lease_token=? AND j.lease_expires_at>?";
        try (Connection connection = state.connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, providerOperationId);
            statement.setString(2, providerReceiptId);
            statement.setLong(3, System.currentTimeMillis());
            statement.setString(4, attempt.tenantId());
            statement.setString(5, attempt.jobId());
            statement.setInt(6, attempt.attemptNumber());
            statement.setLong(7, attempt.fencingToken());
            statement.setString(8, attempt.requestId());
            statement.setString(9, attempt.providerId());
            statement.setString(10, attempt.requestFingerprint());
            statement.setString(11, lease.ownerId());
            statement.setString(12, lease.ownerId());
            statement.setLong(13, lease.fencingToken());
            statement.setLong(14, System.currentTimeMillis());
            if (statement.executeUpdate() != 1) throw new IllegalStateException("stale Media attempt receipt fence");
            return new ProcessingAttempt(attempt.tenantId(), attempt.jobId(), attempt.requestId(),
                    attempt.attemptNumber(), attempt.fencingToken(), attempt.requestFingerprint(), attempt.providerId(),
                    providerOperationId, providerReceiptId, AttemptFinality.UNKNOWN, "", "", null);
        } catch (SQLException failure) {
            throw databaseFailure("persist provider attempt receipt", failure);
        }
    }

    @Override
    public ProcessingJob commitFinalOutcome(
            ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob terminal,
            ProviderAttemptObservation observation, MediaLifecycleEvent lifecycleEvent) {
        return commitFinalOutcomeInternal(expected, attempt, terminal, observation, lifecycleEvent,
                null, null, null, null);
    }

    @Override
    public ProcessingJob commitFinalOutcome(
            ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob terminal,
            ProviderAttemptObservation observation, MediaLifecycleEvent lifecycleEvent,
            com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext.MonotonicDeadline jobDeadline) {
        java.util.Objects.requireNonNull(jobDeadline, "jobDeadline");
        return commitFinalOutcomeInternal(expected, attempt, terminal, observation, lifecycleEvent,
                null, null, null, jobDeadline);
    }

    /** The caller supplies real current operation/source authority through this transaction participant. */
    @FunctionalInterface
    interface TranscodeReconciliationAuthorization {
        String requireCurrent(Connection connection, ClaimRequest request, Claim claim,
                              String packageSha256, long packageBytes) throws SQLException;
    }

    /**
     * Applies only an existing T04 fence. Private provider staging takes place before this call.
     * The caller still owns commit. Any failure rolls back every T05 write to the entry savepoint.
     */
    CompletedReceipt finalizeReconciledTranscode(Connection connection, ClaimRequest request, Claim claim,
            ProviderAttemptObservation observation, S3PostgresqlMediaArtifactStore artifacts,
            S3PostgresqlMediaArtifactStore.StagedArtifact stagedPackage, String uploadId, String correlationId,
            TranscodeReconciliationAuthorization authorization) throws SQLException {
        ensureOpen();
        Objects.requireNonNull(observation, "observation");
        Objects.requireNonNull(artifacts, "artifacts");
        Objects.requireNonNull(stagedPackage, "stagedPackage");
        Objects.requireNonNull(authorization, "authorization");
        if (connection.getAutoCommit()) {
            throw new IllegalArgumentException("Transcode T05 requires a caller-owned transaction");
        }
        ProcessingAttempt attempt = request.recoveredAttempt();
        Map<String, Object> reportedOutput = observation.result();
        Object reportedContentType = reportedOutput.get("outputContentType");
        if (observation.finality() != AttemptFinality.SUCCEEDED || !attempt.query().equals(observation.query())
                || !attempt.providerReceiptId().equals(observation.providerReceiptId())
                || !attempt.providerOperationId().equals(reportedOutput.get("operationId"))
                || !stagedPackage.digest().equals(reportedOutput.get("outputSha256"))
                || !exactPackageByteCount(reportedOutput.get("outputBytes"), stagedPackage.size())
                || !(reportedContentType instanceof String contentType) || contentType.isBlank()
                || uploadId == null || uploadId.isBlank() || uploadId.length() > 255
                || correlationId == null || correlationId.isBlank() || correlationId.length() > 255) {
            throw new IllegalArgumentException("Exact successful provider and staged package evidence are required");
        }

        var savepoint = connection.setSavepoint();
        try {
            ProcessingJob reconciling = lockTranscodeFinalizationJob(connection, request, claim);
            Claim current = PostgresqlMediaReconciliationLedger.claim(connection, state.mapper(), request);
            if (!current.current() || !current.replayed() || current.fenceEpoch() != claim.fenceEpoch()
                    || !current.fenceRef().equals(claim.fenceRef()) || !current.receiptRef().equals(claim.receiptRef())
                    || !current.requestFingerprint().equals(claim.requestFingerprint())
                    || !current.acceptedSnapshotRef().equals(claim.acceptedSnapshotRef())
                    || !current.resolvedAttemptId().equals(claim.resolvedAttemptId())
                    || current.expectedJobVersion() != claim.expectedJobVersion()
                    || current.reconcilingJobVersion() != claim.reconcilingJobVersion()) {
                throw new IllegalStateException("Exact current T04 reconciliation fence is required");
            }
            ensureNoAttemptOutputs(connection, attempt);
            Instant now = currentDatabaseTime(connection);
            if (observation.observedAt().isAfter(now.plusMillis(1))
                    || observation.observedAt().isBefore(reconciling.createdAt())) {
                throw new IllegalArgumentException("Provider finality observation is outside the exact job lifetime");
            }
            ReconciledTranscodeSource source = lockReconciledTranscodeSource(connection, request, reconciling, now);
            if (!source.sha256().equals(reportedOutput.get("sourceSha256"))) {
                throw new IllegalStateException("Transcode provider output does not bind the accepted source digest");
            }
            String rightsRef = requireTranscodeReconciliationAuthority(
                    authorization, connection, request, current, stagedPackage);
            var registered = artifacts.registerReconciledDeliveryPackage(connection, stagedPackage);
            if (!registered.tenantId().equals(request.tenantId()) || !registered.principalId().equals(request.principalId())
                    || !registered.sha256().equals(stagedPackage.digest()) || registered.sizeBytes() != stagedPackage.size()
                    || !registered.contentType().equals(contentType) || registered.expiresAt().isAfter(source.expiresAt())
                    || !DataClassification.valueOf(registered.classification()).isAtLeast(source.classification())) {
                throw new IllegalStateException("Registered transcode package does not match the exact staged output");
            }

            var artifactRef = MediaArtifactVersionReference.from(registered);
            long terminalVersion = Math.incrementExact(reconciling.version());
            var terminalResult = Map.<String, Object>of(
                    "outputVersionRefs", List.of(artifactRef.canonicalRef()),
                    "transcodeResult", Map.of("operationRef", "media.deliver.transcode", "artifactType", "DELIVERY_PACKAGE",
                            "result", Map.of("kind", "DELIVERY_PACKAGE", "artifactVersionRef", artifactRef.canonicalRef())));
            ProcessingJob terminal = new ProcessingJob(reconciling.jobId(), reconciling.requestId(),
                    reconciling.tenantId(), reconciling.principalId(), reconciling.artifactId(), reconciling.jobType(),
                    reconciling.providerId(), JobStatus.COMPLETED, reconciling.createdAt(), reconciling.startedAt(),
                    now, terminalResult, "", terminalVersion, reconciling.expectedArtifactVersion(),
                    reconciling.requestFingerprint(), reconciling.canonicalTargetOperationRef(),
                    reconciling.canonicalTargetOperationVersion());
            Map<String, Object> verifiedObservation = Map.of("operationId", attempt.providerOperationId(),
                    "sourceSha256", source.sha256(), "outputSha256", registered.sha256(),
                    "outputBytes", registered.sizeBytes(), "outputContentType", registered.contentType());
            var retainedObservation = new ProviderAttemptObservation(observation.query(), observation.finality(),
                    observation.providerReceiptId(), verifiedObservation, observation.provenanceDigest(), observation.observedAt());
            recordReconciledTranscodeAttempt(connection, attempt, retainedObservation, now);
            recordCompletedAttemptOutputs(connection, attempt, terminal.principalId(), List.of(artifactRef),
                    now.toEpochMilli(), terminal);
            updateReconciledTranscodeJob(connection, terminal, current);
            String eventType = "media.job.completed";
            var sourceClassification = source.classification();
            String eventClassification = sourceClassification.isAtLeast(DataClassification.INTERNAL)
                    ? sourceClassification.name() : DataClassification.INTERNAL.name();
            var event = new MediaLifecycleEvent("media:" + eventType + ":" + terminal.jobId() + ":" + terminalVersion,
                    eventType, terminal.tenantId(), terminal.principalId(), correlationId, request.requestId(),
                    "processing-job", terminal.jobId(), terminalVersion, eventClassification, now, Map.of());
            PostgresqlMediaLifecycleOutboxWriter.insert(
                    connection, state.mapper(), event, state.lifecycleIdentifierRedactor(), attempt.attemptNumber());

            String finalRightsRef = requireTranscodeReconciliationAuthority(
                    authorization, connection, request, current, stagedPackage);
            if (!rightsRef.equals(finalRightsRef)) {
                throw new IllegalStateException("Transcode reconciliation authority changed before terminal commit");
            }
            Instant finalCheckAt = currentDatabaseTime(connection);
            if (!registered.expiresAt().isAfter(finalCheckAt) || !source.expiresAt().isAfter(finalCheckAt)) {
                throw new IllegalStateException("Exact transcode source or output expired before terminal commit");
            }
            var exactPackage = new TerminalPackage(uploadId, artifactRef, registered.sha256(), rightsRef);
            CompletedReceipt completed = PostgresqlMediaReconciliationLedger.recordCompleted(
                    connection, state.mapper(), request, current, exactPackage);
            connection.releaseSavepoint(savepoint);
            return completed;
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                connection.rollback(savepoint);
                connection.releaseSavepoint(savepoint);
            } catch (SQLException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            throw failure;
        }
    }

    @Override
    public Optional<com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationReceipt>
            findCompletedTranscodeReconciliation(
                    com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationCommand command,
                    MediaTranscodeSubmissionSnapshot snapshot, ProcessingAttempt attempt) {
        ensureOpen();
        ClaimRequest request = transcodeReconciliationClaimRequest(command, snapshot, attempt);
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                Optional<CompletedReceipt> completed = PostgresqlMediaReconciliationLedger.readCompleted(
                        connection, state.mapper(), request);
                connection.commit();
                return completed.map(value -> transcodeReconciliationReceipt(value, command, snapshot));
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("read completed transcode reconciliation", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open transcode reconciliation receipt readback", failure);
        }
    }

    @Override
    public Optional<com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationReceipt>
            findCurrentTranscodeReconciliation(
                    com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationCommand command,
                    MediaTranscodeSubmissionSnapshot snapshot, ProcessingAttempt attempt) {
        ensureOpen();
        ClaimRequest request = transcodeReconciliationClaimRequest(command, snapshot, attempt);
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                Optional<com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationReceipt> completed =
                        PostgresqlMediaReconciliationLedger.readCompleted(connection, state.mapper(), request)
                                .map(value -> transcodeReconciliationReceipt(value, command, snapshot));
                if (completed.isPresent()) {
                    connection.commit();
                    return completed;
                }
                Optional<com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationReceipt> current =
                        PostgresqlMediaReconciliationLedger.readCurrent(connection, state.mapper(), request)
                                .map(value -> unresolvedTranscodeReconciliation(command, snapshot, value));
                connection.commit();
                return current;
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("read current transcode reconciliation", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open current transcode reconciliation receipt readback", failure);
        }
    }

    @Override
    public com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationReceipt finalizeReconciledTranscode(
            com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationCommand command,
            MediaTranscodeSubmissionSnapshot snapshot, ProcessingAttempt attempt,
            ProviderAttemptObservation observation, MediaArtifactStore artifactStore,
            com.ghatana.media.runtime.MediaRuntimeContracts.StagedTranscodePackage stagedPackage,
            String correlationId,
            com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationAuthorization authorization) {
        ensureOpen();
        Objects.requireNonNull(observation, "observation");
        Objects.requireNonNull(artifactStore, "artifactStore");
        Objects.requireNonNull(stagedPackage, "stagedPackage");
        Objects.requireNonNull(authorization, "authorization");
        if (!(artifactStore instanceof S3PostgresqlMediaArtifactStore artifacts)
                || !(stagedPackage instanceof S3PostgresqlMediaArtifactStore.StagedArtifact staged)) {
            throw new UnsupportedOperationException(
                    "Atomic T05 reconciliation requires the installed PostgreSQL/S3 artifact owner");
        }
        ClaimRequest request = transcodeReconciliationClaimRequest(command, snapshot, attempt);
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            Claim claim = null;
            try {
                claim = PostgresqlMediaReconciliationLedger.claim(connection, state.mapper(), request);
                if ("COMPLETED".equals(claim.outcome())) {
                    Optional<CompletedReceipt> completed = PostgresqlMediaReconciliationLedger.readCompleted(
                            connection, state.mapper(), request);
                    if (completed.isEmpty()) {
                        throw new IllegalStateException("Completed reconciliation receipt is unavailable");
                    }
                    connection.commit();
                    return transcodeReconciliationReceipt(completed.orElseThrow(), command, snapshot);
                }
                var fence = transcodeReconciliationFence(claim);
                var context = new com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationContext(
                        command, snapshot, attempt, fence);
                CompletedReceipt completed = finalizeReconciledTranscode(connection, request, claim,
                        observation, artifacts, staged, stagedPackage.uploadId(), correlationId,
                        (transaction, exactRequest, exactClaim, digest, bytes) ->
                                authorization.requireCurrent(context, digest, bytes));
                connection.commit();
                return transcodeReconciliationReceipt(completed, command, snapshot);
            } catch (RuntimeException deniedOrUnavailable) {
                if (claim == null) {
                    rollback(connection, deniedOrUnavailable);
                    throw deniedOrUnavailable;
                }
                // The finalizer rolls only its savepoint back. Persist its already-claimed T04 fence so the
                // same command may resume, while keeping the output package private and unregistered.
                connection.commit();
                return unresolvedTranscodeReconciliation(command, snapshot, claim);
            } catch (SQLException failure) {
                rollback(connection, failure);
                throw databaseFailure("finalize reconciled transcode", failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open transcode reconciliation finalization", failure);
        }
    }

    private static ClaimRequest transcodeReconciliationClaimRequest(
            com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationCommand command,
            MediaTranscodeSubmissionSnapshot snapshot, ProcessingAttempt attempt) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(attempt, "attempt");
        return new ClaimRequest(command.tenantId(), command.principalId(), command.jobId(), command.requestId(),
                command.expectedJobVersion(), snapshot, attempt);
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationFence
            transcodeReconciliationFence(Claim claim) {
        return new com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationFence(
                claim.requestFingerprint(), claim.acceptedSnapshotRef(), claim.resolvedAttemptId(),
                claim.receiptRef(), claim.fenceRef(), claim.fenceEpoch(), claim.expectedJobVersion(),
                claim.reconcilingJobVersion());
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationReceipt
            unresolvedTranscodeReconciliation(
                    com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationCommand command,
                    MediaTranscodeSubmissionSnapshot snapshot,
                    Claim claim) {
        return new com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationReceipt(
                "UNKNOWN_OUTCOME", "media.operation-slice.reconcile-job-outcome", command.requestId(),
                claim.requestFingerprint(), claim.receiptRef(), claim.acceptedSnapshotRef(),
                snapshot.originalSubmissionFingerprint(), claim.resolvedAttemptId(),
                claim.reconcilingJobVersion(), "", "", "", "", "", "", "");
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationReceipt
            transcodeReconciliationReceipt(CompletedReceipt completed,
                    com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationCommand command,
                    MediaTranscodeSubmissionSnapshot snapshot) {
        var output = completed.output();
        return new com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationReceipt(
                "SUCCEEDED", "media.operation-slice.reconcile-job-outcome",
                command.requestId(), completed.claim().requestFingerprint(),
                completed.claim().receiptRef(), completed.claim().acceptedSnapshotRef(),
                snapshot.originalSubmissionFingerprint(), completed.claim().resolvedAttemptId(),
                completed.terminalJobVersion(), output.artifact().canonicalRef(),
                completed.packageRegistrationReceiptRef(), completed.outputManifestRef(),
                completed.outputManifestDigest(), completed.t05TransitionRef(),
                completed.terminalJobRevisionRef(), completed.terminalReadbackRef());
    }

    private ProcessingJob lockTranscodeFinalizationJob(Connection connection, ClaimRequest request, Claim claim)
            throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT j.*, j.request_fingerprint AS job_fingerprint FROM media_processing_jobs j
                JOIN media_job_reconciliation_ledger r
                  ON r.tenant_id=j.tenant_id AND r.job_id=j.job_id AND r.principal_id=j.principal_id
                  AND r.fence_epoch=j.reconciliation_fence_epoch
                WHERE j.tenant_id=? AND j.principal_id=? AND j.job_id=? AND j.job_type='TRANSCODE'
                  AND j.status='OUTCOME_UNKNOWN' AND j.version=? AND j.reconciliation_fence_epoch=?
                  AND r.reconciliation_request_id=? AND r.reconciliation_fence_ref=? AND r.reconciliation_receipt_ref=?
                  AND r.outcome IN ('RECONCILING','UNKNOWN_OUTCOME')
                FOR UPDATE OF j,r
                """)) {
            statement.setString(1, request.tenantId());
            statement.setString(2, request.principalId());
            statement.setString(3, request.jobId());
            statement.setLong(4, claim.reconcilingJobVersion());
            statement.setLong(5, claim.fenceEpoch());
            statement.setString(6, request.requestId());
            statement.setString(7, claim.fenceRef());
            statement.setString(8, claim.receiptRef());
            try (var row = statement.executeQuery()) {
                if (!row.next()) throw new IllegalStateException("Exact current T04 reconciliation claim is unavailable");
                ProcessingJob job = read(request.tenantId(), request.jobId(), row);
                request.acceptedSnapshot().requireJobBinding(job);
                return job;
            }
        }
    }

    private record ReconciledTranscodeSource(String sha256, Instant expiresAt, DataClassification classification) { }

    private static ReconciledTranscodeSource lockReconciledTranscodeSource(
            Connection connection, ClaimRequest request, ProcessingJob job, Instant now) throws SQLException {
        var source = request.acceptedSnapshot().inputs().source();
        try (var statement = connection.prepareStatement("""
                SELECT sha256, expires_at, classification FROM media_artifacts
                WHERE tenant_id=? AND principal_id=? AND artifact_id=? AND version_id=?
                  AND expires_at>? AND scan_status='CLEAN' FOR UPDATE
                """)) {
            statement.setString(1, request.tenantId());
            statement.setString(2, request.principalId());
            statement.setString(3, source.artifactId());
            statement.setString(4, source.versionId());
            statement.setLong(5, now.toEpochMilli());
            try (var row = statement.executeQuery()) {
                if (row.next()) {
                    String sha256 = row.getString("sha256");
                    if (job.expectedArtifactVersion().isBlank()
                            || job.expectedArtifactVersion().equals("sha256:" + sha256)) {
                        return new ReconciledTranscodeSource(sha256, Instant.ofEpochMilli(row.getLong("expires_at")),
                                DataClassification.valueOf(row.getString("classification")));
                    }
                }
            }
        }
        throw new IllegalStateException("Exact owned transcode source version is no longer available");
    }

    private static boolean exactPackageByteCount(Object reportedBytes, long stagedBytes) {
        if (!(reportedBytes instanceof Number number) || stagedBytes < 1) return false;
        try {
            return new java.math.BigDecimal(number.toString()).longValueExact() == stagedBytes;
        } catch (ArithmeticException | NumberFormatException invalidCount) {
            return false;
        }
    }

    private static String requireTranscodeReconciliationAuthority(TranscodeReconciliationAuthorization authorization,
            Connection connection, ClaimRequest request, Claim claim, S3PostgresqlMediaArtifactStore.StagedArtifact staged)
            throws SQLException {
        String decisionRef = authorization.requireCurrent(connection, request, claim, staged.digest(), staged.size());
        if (decisionRef == null || decisionRef.isBlank() || decisionRef.length() > 512
                || decisionRef.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalStateException("Current exact transcode reconciliation authority is unavailable");
        }
        return decisionRef;
    }

    private void recordReconciledTranscodeAttempt(Connection connection, ProcessingAttempt attempt,
            ProviderAttemptObservation observation, Instant now) throws SQLException {
        String result = json(observation.result());
        String digest = sha256(result);
        try (var update = connection.prepareStatement("""
                UPDATE media_processing_attempts SET state='SUCCEEDED', result_json=?, result_digest=?,
                    provenance_json=?, observation_json=?, observed_at=?, updated_at=?
                WHERE tenant_id=? AND job_id=? AND attempt_number=? AND fencing_token=? AND state='OUTCOME_UNKNOWN'
                    AND provider_operation_id=? AND provider_receipt_id=? AND transcode_effect_started IS NOT NULL
                    AND outputs_recorded=FALSE
                """)) {
            update.setString(1, result);
            update.setString(2, digest);
            update.setString(3, json(Map.of("providerId", attempt.providerId(), "requestFingerprint",
                    attempt.requestFingerprint(), "resultDigest", digest, "provenanceDigest", observation.provenanceDigest())));
            update.setString(4, json(observation));
            update.setLong(5, observation.observedAt().toEpochMilli());
            update.setLong(6, now.toEpochMilli());
            update.setString(7, attempt.tenantId());
            update.setString(8, attempt.jobId());
            update.setInt(9, attempt.attemptNumber());
            update.setLong(10, attempt.fencingToken());
            update.setString(11, attempt.providerOperationId());
            update.setString(12, attempt.providerReceiptId());
            if (update.executeUpdate() != 1) throw new IllegalStateException("Recovered transcode attempt changed");
        }
    }

    private void updateReconciledTranscodeJob(Connection connection, ProcessingJob terminal, Claim current) throws SQLException {
        try (var update = connection.prepareStatement("""
                UPDATE media_processing_jobs SET status='COMPLETED',completed_at=?,result_json=?,failure_code='',
                    version=?,lease_owner=NULL,lease_expires_at=NULL
                WHERE tenant_id=? AND job_id=? AND principal_id=? AND status='OUTCOME_UNKNOWN' AND version=?
                    AND reconciliation_fence_epoch=? AND request_fingerprint=?
                """)) {
            update.setLong(1, terminal.completedAt().toEpochMilli());
            update.setString(2, json(terminal.result()));
            update.setLong(3, terminal.version());
            update.setString(4, terminal.tenantId());
            update.setString(5, terminal.jobId());
            update.setString(6, terminal.principalId());
            update.setLong(7, current.reconcilingJobVersion());
            update.setLong(8, current.fenceEpoch());
            update.setString(9, terminal.requestFingerprint());
            if (update.executeUpdate() != 1) throw new IllegalStateException("Reconciled transcode job fence changed");
        }
    }

    @Override
    public ProcessingJob commitRecorderRenderFinalOutcome(
            ProcessingJob expected, ProcessingAttempt attempt, JobLease lease,
            FinalizationEvidence evidence, MediaLifecycleEvent lifecycleEvent) {
        ensureOpen();
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(attempt, "attempt");
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(evidence, "evidence");
        Objects.requireNonNull(lifecycleEvent, "lifecycleEvent");

        Optional<RecorderRenderResult> priorResult = findRecorderRenderResult(expected.tenantId(), expected.jobId());
        if (priorResult.isPresent()) {
            RecorderRenderResult prior = priorResult.orElseThrow();
            if (sameRenderFinalization(prior, evidence)
                    && prior.requestId().equals(expected.requestId())
                    && prior.requestFingerprint().equals(expected.requestFingerprint())
                    && prior.jobRevisionRef().tenantId().equals(expected.tenantId())
                    && prior.registrationReceiptRef().attemptNumber() == attempt.attemptNumber()
                    && prior.resultAuthorityRef().attemptNumber() == attempt.attemptNumber()
                    && prior.resultAuthorityRef().fencingToken() == attempt.fencingToken()
                    && attempt.executionKind() == AttemptExecutionKind.LOCAL_RENDER
                    && attempt.tenantId().equals(expected.tenantId()) && attempt.jobId().equals(expected.jobId())
                    && attempt.requestId().equals(expected.requestId())
                    && attempt.requestFingerprint().equals(expected.requestFingerprint())
                    && lease.tenantId().equals(expected.tenantId()) && lease.jobId().equals(expected.jobId())
                    && lease.fencingToken() == attempt.fencingToken()) {
                ProcessingJob replay = find(expected.tenantId(), expected.jobId()).orElseThrow(() ->
                        new IllegalStateException("completed recorder job disappeared during idempotent readback"));
                if (!replay.principalId().equals(expected.principalId())) {
                    throw new IllegalStateException("completed recorder job principal does not match the replay");
                }
                return replay;
            }
            throw new IllegalStateException("recorder render job already has a different durable final result");
        }

        RenderSubmissionSnapshot snapshot = findRenderSubmissionSnapshot(expected.tenantId(), expected.jobId())
                .orElseThrow(() -> new IllegalStateException("render job has no durable accepted submission snapshot"));
        Instant now = Instant.now();
        evidence.validateAgainst(expected, attempt, lease, snapshot, now);
        long terminalVersion = expected.version() + 1;
        RecorderRenderResult result = recorderRenderResult(expected, attempt, snapshot, evidence, terminalVersion);
        requireRenderCompletionEvent(expected, lifecycleEvent, terminalVersion, "recorder");
        return commitRenderFinalOutcome(expected, attempt, lease, snapshot, evidence, lifecycleEvent,
                "recorderRenderResult", result.toPdpV2JsonValue(), result, false);
    }

    @Override
    public ProcessingJob commitReconciledRecorderRenderFinalOutcome(
            ProcessingJob expectedUnknown, ProcessingAttempt originalAttempt, JobLease reconciliationLease,
            FinalizationEvidence evidence, MediaLifecycleEvent lifecycleEvent) {
        ensureOpen();
        Objects.requireNonNull(expectedUnknown, "expectedUnknown");
        Objects.requireNonNull(originalAttempt, "originalAttempt");
        Objects.requireNonNull(reconciliationLease, "reconciliationLease");
        Objects.requireNonNull(evidence, "evidence");
        Objects.requireNonNull(lifecycleEvent, "lifecycleEvent");
        if (originalAttempt.finality() != AttemptFinality.UNKNOWN) {
            throw new IllegalArgumentException("recorder reconciliation requires the original UNKNOWN effect attempt");
        }
        if (findRecorderRenderResult(expectedUnknown.tenantId(), expectedUnknown.jobId()).isPresent()) {
            throw new IllegalStateException("UNKNOWN recorder render unexpectedly already has a terminal result");
        }

        RenderSubmissionSnapshot snapshot = findRenderSubmissionSnapshot(
                expectedUnknown.tenantId(), expectedUnknown.jobId()).orElseThrow(() ->
                        new IllegalStateException("render job has no durable accepted submission snapshot"));
        Instant now = Instant.now();
        evidence.validateForReconciliation(expectedUnknown, originalAttempt, reconciliationLease, snapshot, now);
        long terminalVersion = expectedUnknown.version() + 1;
        RecorderRenderResult result = recorderRenderResult(
                expectedUnknown, originalAttempt, snapshot, evidence, terminalVersion);
        requireRenderCompletionEvent(expectedUnknown, lifecycleEvent, terminalVersion, "recorder reconciliation");
        return commitRenderFinalOutcome(expectedUnknown, originalAttempt, reconciliationLease, snapshot, evidence,
                lifecycleEvent, "recorderRenderResult", result.toPdpV2JsonValue(), result, true);
    }

    @Override
    public ProcessingJob commitJ18MultitrackRenderFinalOutcome(
            ProcessingJob expected, ProcessingAttempt attempt, JobLease lease,
            FinalizationEvidence evidence, MediaLifecycleEvent lifecycleEvent) {
        ensureOpen();
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(attempt, "attempt");
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(evidence, "evidence");
        Objects.requireNonNull(lifecycleEvent, "lifecycleEvent");

        Optional<com.ghatana.media.runtime.MediaJ18RenderContracts.J18MultitrackRenderResult> priorResult =
                findJ18MultitrackRenderResult(expected.tenantId(), expected.jobId());
        if (priorResult.isPresent()) {
            var prior = priorResult.orElseThrow();
            if (com.ghatana.media.runtime.MediaJ18RenderContracts.sameFinalization(prior, evidence)
                    && prior.requestId().equals(expected.requestId())
                    && prior.requestFingerprint().equals(expected.requestFingerprint())
                    && prior.jobRevisionRef().tenantId().equals(expected.tenantId())
                    && prior.registrationReceiptRef().attemptNumber() == attempt.attemptNumber()
                    && prior.resultAuthorityRef().attemptNumber() == attempt.attemptNumber()
                    && prior.resultAuthorityRef().fencingToken() == attempt.fencingToken()
                    && attempt.executionKind() == AttemptExecutionKind.LOCAL_RENDER
                    && attempt.tenantId().equals(expected.tenantId()) && attempt.jobId().equals(expected.jobId())
                    && attempt.requestId().equals(expected.requestId())
                    && attempt.requestFingerprint().equals(expected.requestFingerprint())
                    && lease.tenantId().equals(expected.tenantId()) && lease.jobId().equals(expected.jobId())
                    && lease.fencingToken() == attempt.fencingToken()) {
                ProcessingJob replay = find(expected.tenantId(), expected.jobId()).orElseThrow(() ->
                        new IllegalStateException("completed J18 render job disappeared during idempotent readback"));
                if (!replay.principalId().equals(expected.principalId())) {
                    throw new IllegalStateException("completed J18 render principal does not match the replay");
                }
                return replay;
            }
            throw new IllegalStateException("J18 render job already has a different durable final result");
        }

        RenderSubmissionSnapshot snapshot = findRenderSubmissionSnapshot(expected.tenantId(), expected.jobId())
                .orElseThrow(() -> new IllegalStateException("render job has no durable accepted submission snapshot"));
        com.ghatana.media.runtime.MediaJ18RenderContracts.validateAcceptedSnapshot(expected, snapshot);
        Instant now = Instant.now();
        evidence.validateAgainst(expected, attempt, lease, snapshot, now);
        long terminalVersion = expected.version() + 1;
        var result = com.ghatana.media.runtime.MediaJ18RenderContracts.fromAcceptedSnapshot(
                expected, attempt, snapshot, evidence, terminalVersion);
        requireRenderCompletionEvent(expected, lifecycleEvent, terminalVersion, "J18");
        return withholdUnverifiedJ18Projection(commitRenderFinalOutcome(
                expected, attempt, lease, snapshot, evidence, lifecycleEvent,
                "j18MultitrackRenderResult", result.toJsonValue(), result, false), null);
    }

    @Override
    public ProcessingJob commitReconciledJ18MultitrackRenderFinalOutcome(
            ProcessingJob expectedUnknown, ProcessingAttempt originalAttempt, JobLease reconciliationLease,
            FinalizationEvidence evidence, MediaLifecycleEvent lifecycleEvent) {
        ensureOpen();
        Objects.requireNonNull(expectedUnknown, "expectedUnknown");
        Objects.requireNonNull(originalAttempt, "originalAttempt");
        Objects.requireNonNull(reconciliationLease, "reconciliationLease");
        Objects.requireNonNull(evidence, "evidence");
        Objects.requireNonNull(lifecycleEvent, "lifecycleEvent");
        if (originalAttempt.finality() != AttemptFinality.UNKNOWN) {
            throw new IllegalArgumentException("J18 reconciliation requires the original UNKNOWN effect attempt");
        }
        if (findJ18MultitrackRenderResult(expectedUnknown.tenantId(), expectedUnknown.jobId()).isPresent()) {
            throw new IllegalStateException("UNKNOWN J18 render unexpectedly already has a terminal result");
        }

        RenderSubmissionSnapshot snapshot = findRenderSubmissionSnapshot(
                expectedUnknown.tenantId(), expectedUnknown.jobId()).orElseThrow(() ->
                        new IllegalStateException("render job has no durable accepted submission snapshot"));
        com.ghatana.media.runtime.MediaJ18RenderContracts.validateAcceptedSnapshot(expectedUnknown, snapshot);
        evidence.validateForReconciliation(
                expectedUnknown, originalAttempt, reconciliationLease, snapshot, Instant.now());
        long terminalVersion = expectedUnknown.version() + 1;
        var result = com.ghatana.media.runtime.MediaJ18RenderContracts.fromAcceptedSnapshot(
                expectedUnknown, originalAttempt, snapshot, evidence, terminalVersion);
        requireRenderCompletionEvent(expectedUnknown, lifecycleEvent, terminalVersion, "J18 reconciliation");
        return withholdUnverifiedJ18Projection(commitRenderFinalOutcome(
                expectedUnknown, originalAttempt, reconciliationLease, snapshot, evidence,
                lifecycleEvent, "j18MultitrackRenderResult", result.toJsonValue(), result, true), null);
    }

    private static void requireRenderCompletionEvent(
            ProcessingJob expected, MediaLifecycleEvent lifecycleEvent, long terminalVersion, String family) {
        if (!"media.job.completed".equals(lifecycleEvent.eventType())
                || !lifecycleEvent.tenantId().equals(expected.tenantId())
                || !lifecycleEvent.aggregateId().equals(expected.jobId())
                || lifecycleEvent.aggregateVersion() != terminalVersion
                || !Set.of("job", "processing-job").contains(lifecycleEvent.aggregateType())) {
            throw new IllegalArgumentException(family + " completion event does not match the exact job revision");
        }
    }

    /**
     * Shared atomic terminal path for the recorder and J18 result projections. Both projections use the same
     * accepted snapshot, attempt fence, output receipts, attempt-output manifest, lifecycle event, and deadline
     * checks; only their exact typed job/attempt result values differ.
     */
    private ProcessingJob commitRenderFinalOutcome(
            ProcessingJob expected, ProcessingAttempt attempt, JobLease lease, RenderSubmissionSnapshot snapshot,
            FinalizationEvidence evidence, MediaLifecycleEvent lifecycleEvent, String resultProperty,
            Map<String, Object> typedResultProjection, Object internalAttemptResult, boolean reconciliation) {
        Instant now = Instant.now();
        long terminalVersion = expected.version() + 1;
        Map<String, Object> persistedResult = new java.util.LinkedHashMap<>();
        persistedResult.put("outputVersionRefs", List.of(evidence.artifactVersionRef().canonicalRef()));
        persistedResult.put(resultProperty, typedResultProjection);
        ProcessingJob completed = new ProcessingJob(expected.jobId(), expected.requestId(),
                expected.tenantId(), expected.principalId(), null, JobType.RENDER, null,
                JobStatus.COMPLETED, expected.createdAt(), expected.startedAt(), now,
                persistedResult, "", terminalVersion, expected.expectedArtifactVersion(),
                expected.requestFingerprint(), expected.canonicalTargetOperationRef(),
                expected.canonicalTargetOperationVersion());
        ProcessingJob persistable = sanitizeForPersistence(completed);
        String resultJson = json(persistable.result());
        String attemptResultJson = internalAttemptResult
                instanceof MediaJ18RenderContracts.J18MultitrackRenderResult j18Result
                        ? json(j18Result.toAttemptJsonValue())
                        : json(internalAttemptResult);
        String resultDigest = sha256(attemptResultJson);
        Map<String, Object> provenance = new java.util.LinkedHashMap<>();
        provenance.put("executionKind", AttemptExecutionKind.LOCAL_RENDER.name());
        provenance.put("requestFingerprint", attempt.requestFingerprint());
        provenance.put("sourceSnapshotDigest", snapshot.sourceSnapshot().snapshotDigest());
        provenance.put("resultDigest", resultDigest);
        if (reconciliation) provenance.put("reconciled", true);
        String provenanceJson = json(provenance);
        Map<String, Object> observation = new java.util.LinkedHashMap<>();
        observation.put("decoderProbeEvidence", evidence.decoderProbeEvidence());
        observation.put("currentRightsReadback", evidence.currentRightsReadback());
        if (reconciliation) {
            observation.put("reconciliation", Map.of(
                    "jobLeaseFence", lease.fencingToken(),
                    "effectAttemptFence", attempt.fencingToken()));
        }
        String observationJson = json(observation);
        long committedAt = System.currentTimeMillis();

        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                RecorderRenderFinalizationFence finalizationFence = reconciliation
                        ? verifyUnknownRecorderRenderReconciliationFence(
                                connection, expected, attempt, lease, snapshot)
                        : verifyRecorderRenderFinalizationFence(connection, expected, attempt, lease, snapshot);
                Instant leaseExpiresAt = finalizationFence.leaseExpiresAt();
                Instant renderDeadline = finalizationFence.renderDeadline();
                Timestamp databaseRenderDeadline = finalizationFence.databaseDeadline();
                RecorderArtifactRegistrationPolicy outputPolicy = verifyRecorderRenderArtifactRegistrationPolicy(
                        connection, expected.tenantId(), snapshot, evidence.currentRightsReadback(),
                        Instant.ofEpochMilli(committedAt), true);
                Instant outputExpiresAt = "j18MultitrackRenderResult".equals(resultProperty)
                        ? verifyJ18PlayableUploadReceipt(
                                connection, expected.tenantId(), expected.principalId(), expected.jobId(),
                                expected.requestId(), expected.requestFingerprint(), attempt.attemptNumber(),
                                attempt.fencingToken(), snapshot.outputSlotId(), evidence.artifactVersionRef(),
                                evidence.contentDigest(), evidence.uploadReceiptIdentity(),
                                Instant.ofEpochMilli(committedAt), true,
                                reconciliation ? evidence.decoderProbeEvidence().observedAt() : null,
                                outputPolicy.classification().name(), outputPolicy.maximumExpiresAt())
                        : verifyRecorderRenderUploadReceipt(
                        connection, expected.tenantId(), expected.principalId(), expected.jobId(),
                        expected.requestId(), expected.requestFingerprint(), attempt.attemptNumber(),
                        attempt.fencingToken(), snapshot.outputSlotId(), evidence.artifactVersionRef(),
                        evidence.contentDigest(), evidence.uploadReceiptIdentity(),
                        Instant.ofEpochMilli(committedAt), true,
                        reconciliation ? evidence.decoderProbeEvidence().observedAt() : null,
                        outputPolicy.classification().name(), outputPolicy.maximumExpiresAt());
                List<VerifiedAttemptOutput> verifiedOutputs = new ArrayList<>();
                verifiedOutputs.add(new VerifiedAttemptOutput(evidence.artifactVersionRef(), evidence.contentDigest()));
                outputExpiresAt = verifyAndCollectCompanionOutputs(
                        connection, expected.tenantId(), expected.principalId(), expected.jobId(),
                        expected.requestId(), expected.requestFingerprint(), attempt.attemptNumber(),
                        attempt.fencingToken(), snapshot, evidence.companionArtifacts(),
                        Instant.ofEpochMilli(committedAt), true,
                        reconciliation ? evidence.decoderProbeEvidence().observedAt() : null,
                        outputPolicy, outputExpiresAt, verifiedOutputs);
                ensureNoAttemptOutputs(connection, attempt);

                if (reconciliation) {
                    try (PreparedStatement updateAttempt = connection.prepareStatement(
                            "UPDATE media_processing_attempts SET state='SUCCEEDED',result_json=?,result_digest=?,"
                                    + "provenance_json=?,observation_json=?,observed_at=?,updated_at=? "
                                    + "WHERE tenant_id=? AND job_id=? AND attempt_number=? AND request_id=? "
                                    + "AND request_fingerprint=? AND fencing_token=? AND execution_kind='LOCAL_RENDER' "
                                    + "AND output_slot_id=? AND provider_operation_id IS NULL AND provider_receipt_id IS NULL "
                                    + "AND state IN ('DISPATCH_INTENDED','DISPATCHED','OUTCOME_UNKNOWN')")) {
                        updateAttempt.setString(1, attemptResultJson);
                        updateAttempt.setString(2, resultDigest);
                        updateAttempt.setString(3, provenanceJson);
                        updateAttempt.setString(4, observationJson);
                        updateAttempt.setLong(5, committedAt);
                        updateAttempt.setLong(6, committedAt);
                        updateAttempt.setString(7, attempt.tenantId());
                        updateAttempt.setString(8, attempt.jobId());
                        updateAttempt.setInt(9, attempt.attemptNumber());
                        updateAttempt.setString(10, attempt.requestId());
                        updateAttempt.setString(11, attempt.requestFingerprint());
                        updateAttempt.setLong(12, attempt.fencingToken());
                        updateAttempt.setString(13, attempt.outputSlotId());
                        if (updateAttempt.executeUpdate() != 1) {
                            throw new IllegalStateException("original render effect fence changed during reconciliation");
                        }
                    }
                } else {
                    try (PreparedStatement updateAttempt = connection.prepareStatement(
                            "UPDATE media_processing_attempts SET state='SUCCEEDED',result_json=?,result_digest=?,"
                                    + "provenance_json=?,observation_json=?,observed_at=?,updated_at=? "
                                    + "WHERE tenant_id=? AND job_id=? AND attempt_number=? AND request_id=? "
                                    + "AND request_fingerprint=? AND lease_owner=? AND fencing_token=? "
                                    + "AND execution_kind='LOCAL_RENDER' AND output_slot_id=? "
                                    + "AND provider_operation_id IS NULL AND provider_receipt_id IS NULL "
                                    + "AND state IN ('DISPATCH_INTENDED','DISPATCHED','OUTCOME_UNKNOWN')")) {
                        updateAttempt.setString(1, attemptResultJson);
                        updateAttempt.setString(2, resultDigest);
                        updateAttempt.setString(3, provenanceJson);
                        updateAttempt.setString(4, observationJson);
                        updateAttempt.setLong(5, committedAt);
                        updateAttempt.setLong(6, committedAt);
                        updateAttempt.setString(7, attempt.tenantId());
                        updateAttempt.setString(8, attempt.jobId());
                        updateAttempt.setInt(9, attempt.attemptNumber());
                        updateAttempt.setString(10, attempt.requestId());
                        updateAttempt.setString(11, attempt.requestFingerprint());
                        updateAttempt.setString(12, lease.ownerId());
                        updateAttempt.setLong(13, lease.fencingToken());
                        updateAttempt.setString(14, attempt.outputSlotId());
                        if (updateAttempt.executeUpdate() != 1) {
                            throw new IllegalStateException("render attempt finality fence changed");
                        }
                    }
                }
                recordVerifiedRecorderRenderAttemptOutputs(connection, attempt, verifiedOutputs, committedAt);

                long jobUpdateAt = System.currentTimeMillis();
                String expectedStatus = reconciliation ? "OUTCOME_UNKNOWN" : "RUNNING";
                String jobUpdateSql = "UPDATE media_processing_jobs SET status='COMPLETED',completed_at=?,result_json=?,"
                        + "failure_code='',version=? WHERE tenant_id=? AND job_id=? AND request_id=? "
                        + "AND principal_id=? AND job_type='RENDER' AND status=? AND version=? "
                        + "AND COALESCE(expected_artifact_version,'')=? AND lease_owner=? AND lease_token=? "
                        + "AND lease_expires_at>? AND ? > clock_timestamp() AND canonical_target_operation_ref=? "
                        + "AND canonical_target_operation_version=1 AND render_submission_snapshot IS NOT NULL";
                try (PreparedStatement updateJob = connection.prepareStatement(jobUpdateSql)) {
                    updateJob.setLong(1, Objects.requireNonNull(persistable.completedAt(), "completedAt").toEpochMilli());
                    updateJob.setString(2, resultJson);
                    updateJob.setLong(3, terminalVersion);
                    updateJob.setString(4, expected.tenantId());
                    updateJob.setString(5, expected.jobId());
                    updateJob.setString(6, expected.requestId());
                    updateJob.setString(7, expected.principalId());
                    updateJob.setString(8, expectedStatus);
                    updateJob.setLong(9, expected.version());
                    updateJob.setString(10, expected.expectedArtifactVersion());
                    updateJob.setString(11, lease.ownerId());
                    updateJob.setLong(12, lease.fencingToken());
                    updateJob.setLong(13, jobUpdateAt);
                    updateJob.setTimestamp(14, databaseRenderDeadline);
                    updateJob.setString(15, RenderSubmissionSnapshot.OPERATION_REF);
                    if (updateJob.executeUpdate() != 1) {
                        if (deadlineElapsed(connection, databaseRenderDeadline)) {
                            throw new MediaJobFinalizationDeadlineExceededException(
                                    "Canonical render deadline elapsed before durable finalization");
                        }
                        throw new IllegalStateException("canonical render job finality fence changed");
                    }
                }

                PostgresqlMediaLifecycleOutboxWriter.insert(
                        connection, state.mapper(), lifecycleEvent, state.lifecycleIdentifierRedactor(),
                        attempt.attemptNumber());
                verifyRecorderRenderCommitWindow(
                        connection, expected.principalId(), leaseExpiresAt, databaseRenderDeadline,
                        outputExpiresAt, evidence.currentRightsReadback());
                commitRecorderRenderBeforeDeadline(connection, renderDeadline, databaseRenderDeadline);
                return persistable;
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("commit canonical render finality", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open canonical render finality transaction", failure);
        }
    }

    @Override
    public Optional<RecorderRenderResult> findRecorderRenderResult(String tenantId, String jobId) {
        ensureOpen();
        if (tenantId == null || tenantId.isBlank() || jobId == null || jobId.isBlank()) {
            throw new IllegalArgumentException("tenant and job are required for recorder result readback");
        }
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            try {
                ProcessingJob job;
                RenderSubmissionSnapshot snapshot;
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT job_id,request_id,principal_id,artifact_id,job_type,provider_id,status,created_at,"
                                + "started_at,completed_at,result_json,failure_code,version,expected_artifact_version,"
                                + "COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                                + "canonical_target_operation_ref,canonical_target_operation_version,"
                                + "render_submission_snapshot FROM media_processing_jobs WHERE tenant_id=? AND job_id=?")) {
                    query.setString(1, tenantId);
                    query.setString(2, jobId);
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next()) {
                            connection.commit();
                            return Optional.empty();
                        }
                        job = read(tenantId, jobId, row);
                        snapshot = decodeRenderSubmissionSnapshot(row.getString("render_submission_snapshot"));
                    }
                }
                if (job.jobType() != JobType.RENDER || job.status() != JobStatus.COMPLETED
                        || job.completedAt() == null
                        || !RenderSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                        || !Long.valueOf(1L).equals(job.canonicalTargetOperationVersion()) || snapshot == null) {
                    connection.commit();
                    return Optional.empty();
                }
                Object rawResult = job.result().get("recorderRenderResult");
                if (!(rawResult instanceof Map<?, ?> persistedResult)) {
                    throw new SQLException("completed recorder job has no typed terminal result");
                }
                RecorderRenderResult result;
                try {
                    result = readPersistedRecorderAttemptResult(connection, job, persistedResult);
                    if (!com.ghatana.media.runtime.MediaJobRequestFingerprint.canonicalJson(
                                    result.toPdpV2JsonValue())
                            .equals(com.ghatana.media.runtime.MediaJobRequestFingerprint.canonicalJson(
                                    persistedResult))) {
                        throw new IllegalArgumentException(
                                "persisted recorder job result is not the exact P1 v2 projection of its attempt evidence");
                    }
                    validateRecorderResultJoin(job, snapshot, result);
                } catch (RuntimeException invalid) {
                    throw new SQLException("completed recorder result does not match its accepted snapshot", invalid);
                }
                List<String> outputRefs = parseCompletedOutputManifest(job).stream()
                        .map(MediaArtifactVersionReference::canonicalRef).toList();
                if (!outputRefs.equals(List.of(result.artifactVersionRef().canonicalRef()))) {
                    throw new SQLException("completed recorder result is not the exact one-slot job output manifest");
                }
                if (hasErasedRecorderOutput(connection, tenantId, result)) {
                    // Erasure is a known loss of publication, not an unavailable database read. Keep the durable
                    // job observable while withholding the no-longer-current result from callers.
                    connection.commit();
                    return Optional.empty();
                }
                verifyRecorderRenderReadback(connection, job, snapshot, result);
                connection.commit();
                return Optional.of(result);
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("read canonical recorder render result", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open recorder render result readback", failure);
        }
    }

    @Override
    public Optional<MediaJ18RenderContracts.J18MultitrackRenderResult> findJ18MultitrackRenderResult(
            String tenantId, String jobId) {
        ensureOpen();
        if (tenantId == null || tenantId.isBlank() || jobId == null || jobId.isBlank()) {
            throw new IllegalArgumentException("tenant and job are required for J18 result readback");
        }
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            try {
                ProcessingJob job;
                RenderSubmissionSnapshot snapshot;
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT job_id,request_id,principal_id,artifact_id,job_type,provider_id,status,created_at,"
                                + "started_at,completed_at,result_json,failure_code,version,expected_artifact_version,"
                                + "COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                                + "canonical_target_operation_ref,canonical_target_operation_version,"
                                + "render_submission_snapshot FROM media_processing_jobs WHERE tenant_id=? AND job_id=?")) {
                    query.setString(1, tenantId);
                    query.setString(2, jobId);
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next()) {
                            connection.commit();
                            return Optional.empty();
                        }
                        job = read(tenantId, jobId, row);
                        snapshot = decodeRenderSubmissionSnapshot(row.getString("render_submission_snapshot"));
                    }
                }
                if (job.jobType() != JobType.RENDER || job.status() != JobStatus.COMPLETED
                        || job.completedAt() == null
                        || !RenderSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                        || !Long.valueOf(1L).equals(job.canonicalTargetOperationVersion()) || snapshot == null) {
                    connection.commit();
                    return Optional.empty();
                }
                try {
                    MediaJ18RenderContracts.validateAcceptedSnapshot(job, snapshot);
                } catch (IllegalArgumentException notJ18) {
                    connection.commit();
                    return Optional.empty();
                }
                Object rawResult = job.result().get("j18MultitrackRenderResult");
                if (!(rawResult instanceof Map<?, ?> persistedResult)) {
                    throw new SQLException("completed J18 job has no typed terminal result");
                }
                if (job.result().containsKey("recorderRenderResult")) {
                    throw new SQLException("J18 job must not expose the recorder sibling result projection");
                }
                MediaJ18RenderContracts.J18MultitrackRenderResult result;
                try {
                    result = readPersistedJ18AttemptResult(connection, job, persistedResult);
                    if (!com.ghatana.media.runtime.MediaJobRequestFingerprint.canonicalJson(result.toJsonValue())
                            .equals(com.ghatana.media.runtime.MediaJobRequestFingerprint.canonicalJson(persistedResult))) {
                        throw new IllegalArgumentException(
                                "persisted J18 job result is not the exact accepted J18 projection");
                    }
                    validateJ18ResultJoin(job, snapshot, result);
                } catch (RuntimeException invalid) {
                    throw new SQLException("completed J18 result does not match its accepted snapshot", invalid);
                }
                List<String> outputRefs = parseCompletedOutputManifest(job).stream()
                        .map(MediaArtifactVersionReference::canonicalRef).toList();
                if (!outputRefs.equals(List.of(result.artifactVersionRef().canonicalRef()))) {
                    throw new SQLException("completed J18 result is not the exact one-slot playable output manifest");
                }
                if (hasErasedJ18Output(connection, tenantId, result)) {
                    connection.commit();
                    return Optional.empty();
                }
                verifyJ18MultitrackRenderReadback(connection, job, snapshot, result);
                connection.commit();
                return Optional.of(result);
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("read canonical J18 multitrack render result", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open J18 multitrack result readback", failure);
        }
    }

    private MediaJ18RenderContracts.J18MultitrackRenderResult readPersistedJ18AttemptResult(
            Connection connection, ProcessingJob job, Map<?, ?> persistedResult) throws SQLException {
        Object authorityValue = persistedResult.get("resultAuthorityRef");
        if (!(authorityValue instanceof Map<?, ?> authority)) {
            throw new SQLException("persisted J18 result has no canonical result-authority reference");
        }
        int attemptNumber = exactPositiveInt(authority.get("attemptNumber"), "attemptNumber");
        long fencingToken = exactPositiveLong(authority.get("fencingToken"), "fencingToken");
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT request_id,request_fingerprint,fencing_token,state,execution_kind,output_slot_id,"
                        + "result_json,result_digest FROM media_processing_attempts "
                        + "WHERE tenant_id=? AND job_id=? AND attempt_number=?")) {
            query.setString(1, job.tenantId());
            query.setString(2, job.jobId());
            query.setInt(3, attemptNumber);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()
                        || !job.requestId().equals(row.getString("request_id"))
                        || !job.requestFingerprint().equals(row.getString("request_fingerprint"))
                        || fencingToken != row.getLong("fencing_token")
                        || !"SUCCEEDED".equals(row.getString("state"))
                        || !AttemptExecutionKind.LOCAL_RENDER.name().equals(row.getString("execution_kind"))) {
                    throw new SQLException("J18 result does not identify its exact successful local-render attempt");
                }
                String internalResultJson = row.getString("result_json");
                String recordedDigest = row.getString("result_digest");
                if (internalResultJson == null || recordedDigest == null
                        || !recordedDigest.equals(sha256(internalResultJson))) {
                    throw new SQLException("internal J18 attempt result digest is absent or mismatched");
                }
                Map<String, Object> internalResult = objectMap(internalResultJson);
                MediaJ18RenderContracts.J18MultitrackRenderResult decoded;
                try {
                    decoded = state.mapper().convertValue(
                            internalResult, MediaJ18RenderContracts.J18MultitrackRenderResult.class);
                } catch (RuntimeException malformed) {
                    throw new SQLException("internal J18 attempt result is malformed", malformed);
                }
                if (decoded.resultAuthorityRef().attemptNumber() != attemptNumber
                        || decoded.resultAuthorityRef().fencingToken() != fencingToken
                        || !decoded.expectedOutputSlotRef().equals(row.getString("output_slot_id"))) {
                    throw new SQLException("internal J18 attempt evidence does not match its persisted attempt row");
                }
                if (row.next()) throw new SQLException("J18 attempt identity resolved more than once");
                return decoded;
            }
        }
    }

    private void validateJ18ResultJoin(
            ProcessingJob job, RenderSubmissionSnapshot snapshot,
            MediaJ18RenderContracts.J18MultitrackRenderResult result) {
        MediaJ18RenderContracts.validateAcceptedSnapshot(job, snapshot);
        if (!snapshot.requestId().equals(job.requestId())
                || !snapshot.requestFingerprint().equals(job.requestFingerprint())
                || !result.requestId().equals(job.requestId())
                || !result.requestFingerprint().equals(job.requestFingerprint())
                || !result.logicalJobId().equals(job.jobId())
                || !result.jobRevisionRef().tenantId().equals(job.tenantId())
                || !result.jobRevisionRef().jobId().equals(job.jobId())
                || result.jobRevisionRef().revision() != job.version()
                || !result.sourceSnapshotId().equals(snapshot.sourceSnapshot().snapshotId())
                || !result.sourceSnapshotDigest().equals(snapshot.sourceSnapshot().snapshotDigest())
                || !result.exactSourceVersionRefs().equals(snapshot.sourceSnapshot().artifactVersionRefs())
                || !result.projectRevisionRef().equals(MediaJ18RenderContracts.projectRevisionFromSnapshot(snapshot))
                || !result.timelineRef().equals(MediaJ18RenderContracts.timelineFromSnapshot(snapshot))
                || !result.purposeBinding().equals(RenderPurposeBinding.fromSnapshot(snapshot))
                || !result.sourceRightsDecisionRefs().stream()
                        .map(SourceRightsDecisionRef::exactSourceArtifactVersionRef).toList()
                        .equals(snapshot.sourceSnapshot().artifactVersionRefs())
                || !result.resolvedPlanRef().tenantId().equals(snapshot.resolvedPlan().tenantId())
                || !result.resolvedPlanRef().planId().equals(snapshot.resolvedPlan().planId())
                || !result.resolvedPlanVersionRef().equals(snapshot.resolvedPlan())
                || !result.renderProfileRef().equals(snapshot.renderProfile().profileRef())
                || !result.renderProfileVersionRef().equals(snapshot.renderProfile())
                || !result.expectedOutputSlotRef().equals(snapshot.outputSlotId())
                || !"media_processing_attempt_outputs".equals(result.registrationReceiptRef().owner())
                || !job.tenantId().equals(result.registrationReceiptRef().tenantId())
                || !job.jobId().equals(result.registrationReceiptRef().jobId())
                || !result.registrationReceiptRef().artifactVersionRef().equals(result.artifactVersionRef())
                || !"media_processing_jobs".equals(result.resultAuthorityRef().owner())
                || !job.tenantId().equals(result.resultAuthorityRef().tenantId())
                || !job.jobId().equals(result.resultAuthorityRef().jobId())
                || result.resultAuthorityRef().revision() != job.version()) {
            throw new IllegalArgumentException("J18 result does not join its exact accepted job snapshot");
        }
        List<RequiredCompanionArtifact> required = snapshot.requiredCompanionArtifacts();
        List<MediaJ18RenderContracts.J18CompanionArtifact> companions = result.companionArtifacts();
        if (required.size() != companions.size()) {
            throw new IllegalArgumentException("J18 companion set differs from the accepted snapshot");
        }
        for (int index = 0; index < required.size(); index++) {
            RequiredCompanionArtifact expected = required.get(index);
            MediaJ18RenderContracts.J18CompanionArtifact actual = companions.get(index);
            VerifiedCaptionWebVttCompanion verified = actual.verifiedCompanion();
            CompanionRegistrationReceiptRef receipt = actual.registrationReceiptRef();
            if (verified.kind() != expected.kind()
                    || !verified.expectedOutputSlotRef().equals(expected.expectedOutputSlotRef())
                    || !verified.exactOrderedCaptionSourceVersionRefs().equals(
                            expected.exactOrderedCaptionSourceVersionRefs())
                    || !verified.timingBinding().equals(expected.timingBinding())
                    || !verified.playableOutputSha256().equals(result.contentDigest())
                    || !verified.sha256().equals(actual.contentDigest())
                    || !actual.artifactVersionRef().equals(receipt.artifactVersionRef())
                    || !"media_processing_attempt_outputs".equals(receipt.owner())
                    || !job.tenantId().equals(receipt.tenantId())
                    || !job.jobId().equals(receipt.jobId())
                    || receipt.attemptNumber() != result.resultAuthorityRef().attemptNumber()
                    || receipt.kind() != expected.kind()
                    || !receipt.expectedOutputSlotRef().equals(snapshot.outputSlotId())) {
                throw new IllegalArgumentException("J18 companion result does not match its exact plan or registration receipt");
            }
        }
    }

    private void verifyJ18MultitrackRenderReadback(
            Connection connection, ProcessingJob job, RenderSubmissionSnapshot snapshot,
            MediaJ18RenderContracts.J18MultitrackRenderResult result) throws SQLException {
        validateJ18ResultJoin(job, snapshot, result);
        RegistrationReceiptRef receipt = result.registrationReceiptRef();
        ResultAuthorityRef authority = result.resultAuthorityRef();
        if (authority.attemptNumber() != receipt.attemptNumber()) {
            throw new SQLException("J18 result authority and playable receipt attempt keys differ");
        }
        RecorderArtifactRegistrationPolicy outputPolicy;
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT request_id,request_fingerprint,fencing_token,state,execution_kind,output_slot_id,"
                        + "outputs_recorded,observation_json FROM media_processing_attempts "
                        + "WHERE tenant_id=? AND job_id=? AND attempt_number=?")) {
            query.setString(1, job.tenantId());
            query.setString(2, job.jobId());
            query.setInt(3, receipt.attemptNumber());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next() || !job.requestId().equals(row.getString("request_id"))
                        || !job.requestFingerprint().equals(row.getString("request_fingerprint"))
                        || authority.fencingToken() != row.getLong("fencing_token")
                        || !"SUCCEEDED".equals(row.getString("state"))
                        || !AttemptExecutionKind.LOCAL_RENDER.name().equals(row.getString("execution_kind"))
                        || !snapshot.outputSlotId().equals(row.getString("output_slot_id"))
                        || !row.getBoolean("outputs_recorded")) {
                    throw new SQLException("J18 result has no exact successful fenced local-render attempt");
                }
                Map<String, Object> observation = objectMap(row.getString("observation_json"));
                DecoderProbeEvidence probe = state.mapper().convertValue(
                        observation.get("decoderProbeEvidence"), DecoderProbeEvidence.class);
                CurrentRightsReadback rights = state.mapper().convertValue(
                        observation.get("currentRightsReadback"), CurrentRightsReadback.class);
                Instant now = Instant.now();
                if (!probe.evidenceRef().equals(result.decoderProbeEvidenceRef())
                        || !probe.requestId().equals(job.requestId())
                        || !probe.requestFingerprint().equals(job.requestFingerprint())
                        || !probe.logicalJobId().equals(job.jobId())
                        || probe.attemptNumber() != receipt.attemptNumber()
                        || probe.fencingToken() != authority.fencingToken()
                        || !probe.sourceSnapshotId().equals(snapshot.sourceSnapshot().snapshotId())
                        || !probe.sourceSnapshotDigest().equals(snapshot.sourceSnapshot().snapshotDigest())
                        || !probe.exactSourceVersionRefs().equals(snapshot.sourceSnapshot().artifactVersionRefs())
                        || !probe.resolvedPlanVersionRef().equals(snapshot.resolvedPlan())
                        || !probe.renderProfileRef().equals(snapshot.renderProfile().profileRef())
                        || !probe.renderProfileVersionRef().equals(snapshot.renderProfile().profileVersionRef())
                        || !probe.expectedOutputSlotRef().equals(snapshot.outputSlotId())
                        || !probe.artifactVersionRef().equals(result.artifactVersionRef())
                        || !probe.contentDigest().equals(result.contentDigest())
                        || !probe.independentDecodePassed() || !probe.profileProbePassed()
                        || probe.observedAt().isAfter(now)
                        || !rights.requestId().equals(job.requestId())
                        || !rights.requestFingerprint().equals(job.requestFingerprint())
                        || !rights.logicalJobId().equals(job.jobId())
                        || rights.attemptNumber() != receipt.attemptNumber()
                        || rights.fencingToken() != authority.fencingToken()
                        || !rights.sourceSnapshotId().equals(snapshot.sourceSnapshot().snapshotId())
                        || !rights.sourceSnapshotDigest().equals(snapshot.sourceSnapshot().snapshotDigest())
                        || !rights.exactSourceVersionRefs().equals(snapshot.sourceSnapshot().artifactVersionRefs())
                        || !rights.purposeBinding().equals(RenderPurposeBinding.fromSnapshot(snapshot))
                        || !rights.sourceRightsDecisionRefs().equals(result.sourceRightsDecisionRefs())
                        || !rights.resolvedPlanVersionRef().equals(snapshot.resolvedPlan())
                        || !rights.renderProfileRef().equals(snapshot.renderProfile().profileRef())
                        || !rights.renderProfileVersionRef().equals(snapshot.renderProfile().profileVersionRef())
                        || !rights.expectedOutputSlotRef().equals(snapshot.outputSlotId())
                        || !rights.currentAt(now)) {
                    throw new SQLException("J18 probe or current-rights evidence is stale or mismatched");
                }
                outputPolicy = verifyRecorderRenderArtifactRegistrationPolicy(
                        connection, job.tenantId(), snapshot, rights, now, false);
            }
        }

        Map<String, String> expectedOutputDigests = new java.util.LinkedHashMap<>();
        expectedOutputDigests.put(result.artifactVersionRef().canonicalRef(), result.contentDigest());
        for (MediaJ18RenderContracts.J18CompanionArtifact companion : result.companionArtifacts()) {
            if (expectedOutputDigests.put(
                    companion.artifactVersionRef().canonicalRef(), companion.contentDigest()) != null) {
                throw new SQLException("J18 playable and companion artifacts must be distinct versions");
            }
        }
        int outputCount = 0;
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT artifact_id,artifact_version_id,artifact_sha256 FROM media_processing_attempt_outputs "
                        + "WHERE tenant_id=? AND job_id=? AND attempt_number=?")) {
            query.setString(1, job.tenantId());
            query.setString(2, job.jobId());
            query.setInt(3, receipt.attemptNumber());
            try (ResultSet row = query.executeQuery()) {
                while (row.next()) {
                    outputCount++;
                    String canonicalRef = new MediaArtifactVersionReference(
                            row.getString("artifact_id"), row.getString("artifact_version_id")).canonicalRef();
                    String expectedDigest = expectedOutputDigests.remove(canonicalRef);
                    if (expectedDigest == null || !expectedDigest.equals(row.getString("artifact_sha256"))) {
                        throw new SQLException("J18 attempt output registration differs from the exact result artifact set");
                    }
                }
            }
        }
        if (outputCount != 1 + result.companionArtifacts().size() || !expectedOutputDigests.isEmpty()) {
            throw new SQLException("J18 result must have the exact playable and required companion registrations");
        }
        verifyJ18PlayableUploadReceipt(connection, job.tenantId(), job.principalId(), job.jobId(),
                job.requestId(), job.requestFingerprint(), authority.attemptNumber(), authority.fencingToken(),
                snapshot.outputSlotId(), result.artifactVersionRef(), result.contentDigest(),
                result.uploadReceiptIdentity(), Instant.now(), false, null,
                outputPolicy.classification().name(), outputPolicy.maximumExpiresAt());
        for (int index = 0; index < result.companionArtifacts().size(); index++) {
            RequiredCompanionArtifact required = snapshot.requiredCompanionArtifacts().get(index);
            MediaJ18RenderContracts.J18CompanionArtifact companion = result.companionArtifacts().get(index);
            verifyRecorderRenderCompanionUploadReceipt(
                    connection, job.tenantId(), job.principalId(), job.jobId(), job.requestId(),
                    job.requestFingerprint(), authority.attemptNumber(), authority.fencingToken(),
                    snapshot.outputSlotId(), required, companion.verifiedCompanion(),
                    companion.artifactVersionRef(), companion.contentDigest(), companion.uploadReceiptIdentity(),
                    Instant.now(), false, null, outputPolicy);
        }
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT COUNT(*) FROM media_processing_lifecycle_outbox WHERE tenant_id=? "
                        + "AND aggregate_type='processing-job' AND aggregate_id=? AND aggregate_version=? "
                        + "AND event_type='media.job.completed'")) {
            query.setString(1, job.tenantId());
            query.setString(2, job.jobId());
            query.setLong(3, job.version());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next() || row.getLong(1) != 1) {
                    throw new SQLException("J18 terminal result has no unique canonical completion event");
                }
            }
        }
    }

    private static boolean hasErasedJ18Output(
            Connection connection, String tenantId,
            MediaJ18RenderContracts.J18MultitrackRenderResult result) throws SQLException {
        List<Map.Entry<String, String>> outputs = new ArrayList<>();
        outputs.add(Map.entry(result.artifactVersionRef().artifactId(), result.contentDigest()));
        for (MediaJ18RenderContracts.J18CompanionArtifact companion : result.companionArtifacts()) {
            outputs.add(Map.entry(companion.artifactVersionRef().artifactId(), companion.contentDigest()));
        }
        boolean erased = false;
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT sha256 FROM media_erasure_tombstones WHERE tenant_id=? AND artifact_id=?")) {
            for (Map.Entry<String, String> output : outputs) {
                query.setString(1, tenantId);
                query.setString(2, output.getKey());
                try (ResultSet row = query.executeQuery()) {
                    if (!row.next()) continue;
                    if (!output.getValue().equals(row.getString("sha256")) || row.next()) {
                        throw new SQLException("J18 output erasure tombstone does not match its exact digest");
                    }
                    erased = true;
                }
            }
        }
        return erased;
    }

    private static boolean hasErasedRecorderOutput(
            Connection connection, String tenantId, RecorderRenderResult result) throws SQLException {
        List<Map.Entry<String, String>> outputs = new ArrayList<>();
        outputs.add(Map.entry(result.artifactVersionRef().artifactId(), result.contentDigest()));
        for (CompanionArtifactResult companion : result.companionArtifacts()) {
            outputs.add(Map.entry(companion.artifactVersionRef().artifactId(), companion.contentDigest()));
        }
        boolean erased = false;
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT sha256 FROM media_erasure_tombstones WHERE tenant_id=? AND artifact_id=?")) {
            for (Map.Entry<String, String> output : outputs) {
                query.setString(1, tenantId);
                query.setString(2, output.getKey());
                try (ResultSet row = query.executeQuery()) {
                    if (!row.next()) continue;
                    if (!output.getValue().equals(row.getString("sha256")) || row.next()) {
                        throw new SQLException("recorder output erasure tombstone does not match its exact digest");
                    }
                    erased = true;
                }
            }
        }
        return erased;
    }

    private RecorderRenderResult readPersistedRecorderAttemptResult(
            Connection connection, ProcessingJob job, Map<?, ?> persistedResult) throws SQLException {
        Object authorityValue = persistedResult.get("resultAuthorityRef");
        if (!(authorityValue instanceof Map<?, ?> authority)) {
            throw new SQLException("persisted recorder result has no P1 result authority reference");
        }
        int attemptNumber = exactPositiveInt(authority.get("attemptNumber"), "attemptNumber");
        long fencingToken = exactPositiveLong(authority.get("fencingToken"), "fencingToken");
        String sql = "SELECT request_id,request_fingerprint,fencing_token,state,execution_kind,output_slot_id,"
                + "result_json,result_digest FROM media_processing_attempts "
                + "WHERE tenant_id=? AND job_id=? AND attempt_number=?";
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setString(1, job.tenantId());
            query.setString(2, job.jobId());
            query.setInt(3, attemptNumber);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()
                        || !job.requestId().equals(row.getString("request_id"))
                        || !job.requestFingerprint().equals(row.getString("request_fingerprint"))
                        || fencingToken != row.getLong("fencing_token")
                        || !"SUCCEEDED".equals(row.getString("state"))
                        || !AttemptExecutionKind.LOCAL_RENDER.name().equals(row.getString("execution_kind"))) {
                    throw new SQLException("P1 recorder result does not identify its exact successful local-render attempt");
                }
                String internalResultJson = row.getString("result_json");
                String recordedDigest = row.getString("result_digest");
                if (internalResultJson == null || recordedDigest == null
                        || !recordedDigest.equals(sha256(internalResultJson))) {
                    throw new SQLException("internal recorder attempt result digest is absent or mismatched");
                }
                Map<String, Object> internalResult = objectMap(internalResultJson);
                RecorderRenderResult decoded;
                try {
                    decoded = state.mapper().convertValue(internalResult, RecorderRenderResult.class);
                } catch (RuntimeException malformed) {
                    throw new SQLException("internal recorder attempt result is malformed", malformed);
                }
                if (decoded.resultAuthorityRef().attemptNumber() != attemptNumber
                        || decoded.resultAuthorityRef().fencingToken() != fencingToken
                        || !decoded.expectedOutputSlotRef().equals(row.getString("output_slot_id"))) {
                    throw new SQLException("internal recorder attempt evidence does not match its persisted attempt row");
                }
                if (row.next()) throw new SQLException("recorder attempt identity resolved more than once");
                return decoded;
            }
        }
    }

    private static int exactPositiveInt(Object value, String field) throws SQLException {
        long exact = exactPositiveLong(value, field);
        if (exact > Integer.MAX_VALUE) throw new SQLException("persisted recorder " + field + " is out of range");
        return (int) exact;
    }

    private static long exactPositiveLong(Object value, String field) throws SQLException {
        if (!(value instanceof Number number)) {
            throw new SQLException("persisted recorder " + field + " is malformed");
        }
        try {
            long exact = new java.math.BigDecimal(number.toString()).longValueExact();
            if (exact < 1) throw new SQLException("persisted recorder " + field + " is not positive");
            return exact;
        } catch (NumberFormatException | ArithmeticException malformed) {
            throw new SQLException("persisted recorder " + field + " is malformed", malformed);
        }
    }

    @Override
    public ProcessingJob commitFinalOutcomeWithTranscript(
            ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob terminal,
            ProviderAttemptObservation observation, MediaLifecycleEvent lifecycleEvent,
            com.ghatana.media.runtime.MediaTranscriptContracts.MediaTranscriptStore transcriptStore,
            com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptDraft transcriptDraft,
            String transcriptVersionRef) {
        if (!(transcriptStore instanceof PostgresqlMediaTranscriptStore postgresTranscriptStore)
                || !postgresTranscriptStore.sharesState(state)) {
            throw new UnsupportedOperationException(
                    "successful STT and transcript must share the canonical PostgreSQL runtime state");
        }
        if (attempt == null || transcriptDraft == null || transcriptVersionRef == null || transcriptVersionRef.isBlank()
                || expected.jobType() != JobType.SPEECH_TO_TEXT || terminal.status() != JobStatus.COMPLETED
                || observation == null || observation.finality() != AttemptFinality.SUCCEEDED
                || !expected.tenantId().equals(transcriptDraft.tenantId())
                || !expected.principalId().equals(transcriptDraft.principalId())
                || !expected.jobId().equals(transcriptDraft.jobId())
                || !expected.artifactId().equals(transcriptDraft.sourceArtifactId())
                || !expected.expectedArtifactVersion().equals(transcriptDraft.sourceVersion())
                || !attempt.providerId().equals(transcriptDraft.providerId())) {
            throw new IllegalArgumentException("atomic STT transcript finalization identity is invalid");
        }
        return commitFinalOutcomeInternal(expected, attempt, terminal, observation, lifecycleEvent,
                postgresTranscriptStore, transcriptDraft, transcriptVersionRef, null);
    }

    @Override
    public ProcessingJob commitFinalOutcomeWithTranscript(
            ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob terminal,
            ProviderAttemptObservation observation, MediaLifecycleEvent lifecycleEvent,
            com.ghatana.media.runtime.MediaTranscriptContracts.MediaTranscriptStore transcriptStore,
            com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptDraft transcriptDraft,
            String transcriptVersionRef,
            com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext.MonotonicDeadline jobDeadline) {
        java.util.Objects.requireNonNull(jobDeadline, "jobDeadline");
        if (!(transcriptStore instanceof PostgresqlMediaTranscriptStore postgresTranscriptStore)
                || !postgresTranscriptStore.sharesState(state)) {
            throw new UnsupportedOperationException(
                    "successful STT and transcript must share the canonical PostgreSQL runtime state");
        }
        if (attempt == null || transcriptDraft == null || transcriptVersionRef == null || transcriptVersionRef.isBlank()
                || expected.jobType() != JobType.SPEECH_TO_TEXT || terminal.status() != JobStatus.COMPLETED
                || observation == null || observation.finality() != AttemptFinality.SUCCEEDED
                || !expected.tenantId().equals(transcriptDraft.tenantId())
                || !expected.principalId().equals(transcriptDraft.principalId())
                || !expected.jobId().equals(transcriptDraft.jobId())
                || !expected.artifactId().equals(transcriptDraft.sourceArtifactId())
                || !expected.expectedArtifactVersion().equals(transcriptDraft.sourceVersion())
                || !attempt.providerId().equals(transcriptDraft.providerId())) {
            throw new IllegalArgumentException("atomic STT transcript finalization identity is invalid");
        }
        return commitFinalOutcomeInternal(expected, attempt, terminal, observation, lifecycleEvent,
                postgresTranscriptStore, transcriptDraft, transcriptVersionRef, jobDeadline);
    }

    private ProcessingJob commitFinalOutcomeInternal(
            ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob terminal,
            ProviderAttemptObservation observation, MediaLifecycleEvent lifecycleEvent,
            PostgresqlMediaTranscriptStore transcriptStore,
            com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptDraft transcriptDraft,
            String transcriptVersionRef,
            com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext.MonotonicDeadline jobDeadline) {
        ensureOpen();
        validateUpdate(expected, terminal);
        if (!terminal(terminal.status())) throw new IllegalArgumentException("final outcome requires a terminal job state");
        if (observation == null || attempt == null || lifecycleEvent == null
                || !observation.query().equals(attempt.query())
                || !lifecycleEvent.tenantId().equals(expected.tenantId())
                || !lifecycleEvent.aggregateId().equals(expected.jobId())
                || lifecycleEvent.aggregateVersion() != terminal.version()) {
            throw new IllegalArgumentException("Media final outcome identity does not match job attempt");
        }
        boolean compatible = switch (observation.finality()) {
            case SUCCEEDED -> terminal.status() == JobStatus.COMPLETED
                    || (terminal.status() == JobStatus.FAILED
                    && providerSuccessFinalizationFailure(terminal.failureCode()));
            case FAILED -> terminal.status() == JobStatus.FAILED;
            case NO_EFFECT_PROVEN -> terminal.status() == JobStatus.FAILED
                    || terminal.status() == JobStatus.CANCELLED
                    && hasCancellationRequest(expected) && confirmedCancellation(terminal);
            case UNKNOWN -> terminal.status() == JobStatus.OUTCOME_UNKNOWN;
        };
        if (!compatible) throw new IllegalArgumentException("provider finality is incompatible with terminal job status");
        ProcessingJob persistable = sanitizeForPersistence(terminal);
        boolean completedEvent = "media.job.completed".equals(lifecycleEvent.eventType());
        boolean deferMultimodalOutputValidation = completedEvent && persistable.jobType() == JobType.MULTIMODAL;
        boolean deferVisionOutputValidation = completedEvent && persistable.jobType() == JobType.VISION;
        boolean suppressUnmappedCompletionEvent = !deferMultimodalOutputValidation
                && !deferVisionOutputValidation
                && suppressUnmappedCompletionEvent(persistable, observation, lifecycleEvent, null);
        List<MediaArtifactVersionReference> completedOutputs = completedEvent && !deferMultimodalOutputValidation
                && !deferVisionOutputValidation
                && !suppressUnmappedCompletionEvent
                ? parseCompletedOutputManifest(persistable) : List.of();
        if (completedEvent && !deferMultimodalOutputValidation && !deferVisionOutputValidation
                && !suppressUnmappedCompletionEvent) {
            validateCompletedOutputMapping(persistable, completedOutputs,
                    transcriptStore != null && transcriptDraft != null && transcriptVersionRef != null
                            && !transcriptVersionRef.isBlank(), attempt, null);
        }
        String resultJson = json(persistable.result());
        String resultJsonFromObservation = json(observation.result());
        String resultDigest = sha256(resultJsonFromObservation);
        long now = System.currentTimeMillis();
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            Timestamp databaseDeadline = null;
            try {
                boolean exactMappedMultimodalOutputBinding = false;
                boolean exactVisionOperationBinding = false;
                PersistedJobOperationBinding visionBindingForFence = null;
                if (deferMultimodalOutputValidation) {
                    PersistedJobOperationBinding persistedBinding = lockPersistedJobOperationBinding(
                            connection, expected);
                    requirePersistedOperationBinding(expected, persistedBinding);
                    suppressUnmappedCompletionEvent = suppressUnmappedCompletionEvent(
                            persistable, observation, lifecycleEvent, persistedBinding);
                    if (!suppressUnmappedCompletionEvent) {
                        completedOutputs = parseCompletedOutputManifest(persistable);
                        validateCompletedOutputMapping(
                                persistable, completedOutputs, false, attempt, persistedBinding);
                        exactMappedMultimodalOutputBinding = isMappedMultimodalArtifactOutputBinding(persistedBinding);
                    }
                }
                if (deferVisionOutputValidation) {
                    PersistedJobOperationBinding persistedBinding = lockPersistedJobOperationBinding(
                            connection, expected);
                    requirePersistedOperationBinding(expected, persistedBinding);
                    visionBindingForFence = persistedBinding;
                    exactVisionOperationBinding = true;
                    suppressUnmappedCompletionEvent = suppressUnmappedCompletionEvent(
                            persistable, observation, lifecycleEvent, persistedBinding);
                    if (!suppressUnmappedCompletionEvent) {
                        completedOutputs = parseCompletedOutputManifest(persistable);
                        validateCompletedOutputMapping(
                                persistable, completedOutputs, false, attempt, persistedBinding);
                        if (isTypedInlineVisionV1(persistedBinding)) {
                            validateTypedInlineVisionValueIsNotPersisted(persistable, observation);
                        }
                    }
                }
                databaseDeadline = jobDeadline == null
                        ? null : databaseDeadline(connection, jobDeadline);
                String stateName = switch (observation.finality()) {
                    case SUCCEEDED -> "SUCCEEDED";
                    case FAILED -> "FAILED";
                    case NO_EFFECT_PROVEN -> "NO_EFFECT_PROVEN";
                    case UNKNOWN -> "OUTCOME_UNKNOWN";
                };
                try (PreparedStatement updateAttempt = connection.prepareStatement(
                        "UPDATE media_processing_attempts SET state=?,result_json=?,result_digest=?,provenance_json=?,"
                                + "observation_json=?,observed_at=?,updated_at=? WHERE tenant_id=? AND job_id=? "
                                + "AND attempt_number=? AND fencing_token=? AND provider_operation_id=? AND provider_receipt_id=? "
                                + PROVIDER_OBSERVATION_ALLOWED)) {
                    updateAttempt.setString(1, stateName);
                    updateAttempt.setString(2, resultJsonFromObservation);
                    updateAttempt.setString(3, observation.result().isEmpty() ? null : resultDigest);
                    updateAttempt.setString(4, json(Map.of("providerId", attempt.providerId(),
                            "requestFingerprint", attempt.requestFingerprint(), "resultDigest", resultDigest,
                            "provenanceDigest", observation.provenanceDigest())));
                    updateAttempt.setString(5, json(observation));
                    updateAttempt.setLong(6, observation.observedAt().toEpochMilli());
                    updateAttempt.setLong(7, now);
                    updateAttempt.setString(8, attempt.tenantId());
                    updateAttempt.setString(9, attempt.jobId());
                    updateAttempt.setInt(10, attempt.attemptNumber());
                    updateAttempt.setLong(11, attempt.fencingToken());
                    updateAttempt.setString(12, observation.query().providerOperationId());
                    updateAttempt.setString(13, observation.query().providerReceiptId());
                    if (updateAttempt.executeUpdate() != 1) throw new IllegalStateException("Media attempt finality fence changed");
                }
                if (completedEvent && !suppressUnmappedCompletionEvent) {
                    recordCompletedAttemptOutputs(
                            connection, attempt, expected.principalId(), completedOutputs, now, persistable);
                }
                // A proven terminal result ends the worker lease in this same fenced commit.
                // Keep its token for provenance. A subsequent release is idempotent, and
                // a rollback (including outbox failure) preserves the original lease.
                String jobSql = "UPDATE media_processing_jobs SET provider_id=?,status=?,started_at=?,completed_at=?,"
                        + "result_json=?,failure_code=?,version=?"
                        + (terminal.status() == JobStatus.OUTCOME_UNKNOWN ? "" : ",lease_owner=NULL,lease_expires_at=NULL")
                        + " WHERE tenant_id=? AND job_id=? AND version=? "
                        + "AND COALESCE(expected_artifact_version,'')=? AND lease_owner=? AND lease_token=? AND lease_expires_at>?"
                        + (databaseDeadline == null ? "" : " AND ? > clock_timestamp()")
                        + (exactMappedMultimodalOutputBinding || exactVisionOperationBinding
                                ? " AND canonical_target_operation_ref IS NOT DISTINCT FROM ?"
                                        + " AND canonical_target_operation_version IS NOT DISTINCT FROM ?"
                                : "");
                try (PreparedStatement updateJob = connection.prepareStatement(jobSql)) {
                    setProviderId(updateJob, 1, persistable);
                    updateJob.setString(2, persistable.status().name());
                    nullableLong(updateJob, 3, persistable.startedAt());
                    nullableLong(updateJob, 4, persistable.completedAt());
                    updateJob.setString(5, resultJson);
                    updateJob.setString(6, persistable.failureCode());
                    updateJob.setLong(7, persistable.version());
                    updateJob.setString(8, expected.tenantId());
                    updateJob.setString(9, expected.jobId());
                    updateJob.setLong(10, expected.version());
                    updateJob.setString(11, expected.expectedArtifactVersion());
                    updateJob.setString(12, attemptLeaseOwner(connection, attempt));
                    updateJob.setLong(13, attempt.fencingToken());
                    updateJob.setLong(14, System.currentTimeMillis());
                    int nextParameter = 15;
                    if (databaseDeadline != null) updateJob.setTimestamp(nextParameter++, databaseDeadline);
                    if (exactMappedMultimodalOutputBinding || exactVisionOperationBinding) {
                        PersistedJobOperationBinding fencedBinding = exactVisionOperationBinding
                                ? visionBindingForFence : binding(persistable);
                        updateJob.setString(nextParameter++, fencedBinding.operationRef());
                        nullableLong(updateJob, nextParameter, fencedBinding.operationVersion());
                    }
                    if (updateJob.executeUpdate() != 1) {
                        if (databaseDeadline != null && deadlineElapsed(connection, databaseDeadline)) {
                            throw new MediaJobFinalizationDeadlineExceededException(
                                    "Media job processing deadline elapsed before durable finalization");
                        }
                        throw new IllegalStateException("Media job finality fence changed");
                    }
                }
                // PostgreSQL may evaluate volatile predicates before a row-lock wait. Recheck
                // after acquiring/updating the job row so a blocked transaction cannot continue
                // into transcript/outbox writes after the processing budget has elapsed.
                if (databaseDeadline != null && deadlineElapsed(connection, databaseDeadline)) {
                    throw new MediaJobFinalizationDeadlineExceededException(
                            "Media job processing deadline elapsed after acquiring the finalization fence");
                }
                if (transcriptStore != null) {
                    transcriptStore.appendFromSuccessfulAttemptInTransaction(connection, transcriptDraft, 0,
                            attempt.attemptNumber(), attempt.fencingToken(), attempt.requestFingerprint(),
                            transcriptVersionRef);
                }
                if (!suppressUnmappedCompletionEvent) {
                    PostgresqlMediaLifecycleOutboxWriter.insert(
                            connection, state.mapper(), lifecycleEvent, state.lifecycleIdentifierRedactor(),
                            attempt.attemptNumber());
                }
                if (databaseDeadline != null && deadlineElapsed(connection, databaseDeadline)) {
                    throw new MediaJobFinalizationDeadlineExceededException(
                            "Media job processing deadline elapsed before durable commit");
                }
                if (databaseDeadline != null) {
                    applyFinalizationIdleTimeout(connection, databaseDeadline);
                }
                int priorNetworkTimeoutMillis = 0;
                boolean networkTimeoutChanged = false;
                if (databaseDeadline != null) {
                    try {
                        priorNetworkTimeoutMillis = connection.getNetworkTimeout();
                        long remainingNanos = jobDeadline.remainingNanos();
                        long remainingMillis = remainingNanos <= 0 ? 1
                                : Math.max(1, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remainingNanos)
                                        + (remainingNanos % 1_000_000 == 0 ? 0 : 1));
                        connection.setNetworkTimeout(Runnable::run,
                                (int) Math.min(Integer.MAX_VALUE, remainingMillis));
                        networkTimeoutChanged = true;
                    } catch (SQLException | RuntimeException unsupportedNetworkTimeout) {
                        throw new IllegalStateException(
                                "Unable to bound Media finalization commit wait with the active JDBC driver",
                                unsupportedNetworkTimeout);
                    }
                }
                long cancelDelayNanos = jobDeadline == null ? Long.MAX_VALUE : jobDeadline.remainingNanos();
                if (jobDeadline != null) {
                    cancelDelayNanos = Math.max(0, cancelDelayNanos
                            - java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(25));
                }
                MediaAwsPostgresqlRuntimeState.CommitCancelTask cancellation = databaseDeadline == null
                        ? null : state.scheduleCommitCancel(connection, cancelDelayNanos);
                boolean commitAcknowledged = false;
                try {
                    connection.commit();
                    commitAcknowledged = true;
                    return persistable;
                } catch (SQLException failure) {
                    rollback(connection, failure);
                    if (databaseDeadline != null && isFinalizationDeadlineCancellation(failure)) {
                        throw new MediaJobFinalizationDeadlineExceededException(
                                "PostgreSQL canceled Media job finalization at its deadline", failure);
                    }
                    if (cancellation != null && cancellation.requested() && isStatementCancellation(failure)) {
                        throw new MediaJobFinalizationDeadlineExceededException(
                                "PostgreSQL canceled active Media job COMMIT at its deadline", failure);
                    }
                    if (isConnectionFailure(failure)) state.evictConnection(connection);
                    throw databaseFailure("commit atomic Media final outcome", failure);
                } finally {
                    if (cancellation != null) cancellation.finish(connection);
                    if (commitAcknowledged && networkTimeoutChanged
                            && (cancellation == null || !cancellation.requested())) {
                        try {
                            connection.setNetworkTimeout(Runnable::run, priorNetworkTimeoutMillis);
                        } catch (SQLException | RuntimeException restoreFailure) {
                            state.evictConnection(connection);
                        }
                    }
                }
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                if (databaseDeadline != null && isFinalizationDeadlineCancellation((SQLException) failure)) {
                    throw new MediaJobFinalizationDeadlineExceededException(
                            "PostgreSQL canceled Media job finalization at its deadline", failure);
                }
                throw databaseFailure("commit atomic Media final outcome", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open Media final outcome transaction", failure);
        }
    }

    /** Uses PostgreSQL wall clock (not transaction-start time) so lock waits consume the budget. */
    private static Timestamp databaseDeadline(Connection connection,
            com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext.MonotonicDeadline jobDeadline)
            throws SQLException {
        Timestamp databaseNow;
        try (PreparedStatement statement = connection.prepareStatement("SELECT clock_timestamp()")) {
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) throw new SQLException("database did not return finalization clock");
                databaseNow = row.getTimestamp(1);
            }
        }
        // Translate the monotonic local budget to PostgreSQL's own clock. Read DB time first,
        // then compute the remaining budget after the response; this makes the mapped cutoff
        // conservative by at least the DB round-trip latency.
        long remainingNanos = jobDeadline.remainingNanos();
        if (remainingNanos == Long.MAX_VALUE) return null;
        if (remainingNanos <= 0) {
            throw new MediaJobFinalizationDeadlineExceededException(
                    "Media job processing deadline elapsed before durable finalization");
        }
        return Timestamp.from(databaseNow.toInstant().plusNanos(remainingNanos));
    }

    /** Maps the persisted acceptedAt+maximumDurationMs cutoff onto PostgreSQL's wall clock. */
    private static RecorderRenderDeadline databaseDeadline(
            Connection connection, long acceptedAtMillis, RenderSubmissionSnapshot snapshot) throws SQLException {
        long maximumDurationMillis = recorderRenderMaximumDurationMillis(snapshot);
        final Instant absoluteDeadline;
        try {
            absoluteDeadline = Instant.ofEpochMilli(Math.addExact(acceptedAtMillis, maximumDurationMillis));
        } catch (ArithmeticException | java.time.DateTimeException malformed) {
            throw new IllegalStateException("persisted recorder render deadline is invalid", malformed);
        }

        Timestamp databaseNow;
        try (PreparedStatement statement = connection.prepareStatement("SELECT clock_timestamp()")) {
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) throw new SQLException("database did not return recorder render finalization clock");
                databaseNow = row.getTimestamp(1);
            }
        }
        long remainingNanos;
        try {
            // Measure after reading the database clock so this translation includes the query round trip.
            remainingNanos = Duration.between(Instant.now(), absoluteDeadline).toNanos();
        } catch (ArithmeticException tooFar) {
            throw new IllegalStateException("persisted recorder render deadline is outside the supported range", tooFar);
        }
        if (remainingNanos <= 0) {
            throw new MediaJobFinalizationDeadlineExceededException(
                    "Recorder render deadline elapsed before durable finalization");
        }
        return new RecorderRenderDeadline(
                absoluteDeadline, Timestamp.from(databaseNow.toInstant().plusNanos(remainingNanos)));
    }

    private static long recorderRenderMaximumDurationMillis(RenderSubmissionSnapshot snapshot) {
        Object rawBounds = snapshot.resolvedPurposeAndRightsDecisionRefs().get("renderExecutionBounds");
        if (!(rawBounds instanceof Map<?, ?> bounds)) {
            throw new IllegalStateException("accepted recorder render snapshot has no execution bounds");
        }
        Object rawDuration = bounds.get("maximumDurationMs");
        if (!(rawDuration instanceof Number durationNumber)) {
            throw new IllegalStateException("accepted recorder render snapshot has no maximumDurationMs");
        }
        final long durationMillis;
        try {
            durationMillis = new java.math.BigDecimal(durationNumber.toString()).longValueExact();
        } catch (NumberFormatException | ArithmeticException malformed) {
            throw new IllegalStateException("accepted recorder render maximumDurationMs is not an integer", malformed);
        }
        if (durationMillis < 1 || durationMillis > 600_000) {
            throw new IllegalStateException("accepted recorder render maximumDurationMs is outside its source bound");
        }
        return durationMillis;
    }

    private void commitRecorderRenderBeforeDeadline(
            Connection connection, Instant renderDeadline, Timestamp databaseRenderDeadline) throws SQLException {
        boolean postgres = "PostgreSQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName());
        int priorNetworkTimeoutMillis = 0;
        boolean networkTimeoutChanged = false;
        MediaAwsPostgresqlRuntimeState.CommitCancelTask cancellation = null;
        boolean commitAcknowledged = false;
        try {
            if (postgres) applyFinalizationIdleTimeout(connection, databaseRenderDeadline);
            long remainingNanos = recorderRenderRemainingNanos(renderDeadline);
            if (postgres) {
                try {
                    priorNetworkTimeoutMillis = connection.getNetworkTimeout();
                    long remainingMillis = Math.max(1,
                            java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remainingNanos)
                                    + (remainingNanos % 1_000_000 == 0 ? 0 : 1));
                    connection.setNetworkTimeout(Runnable::run,
                            (int) Math.min(Integer.MAX_VALUE, remainingMillis));
                    networkTimeoutChanged = true;
                } catch (SQLException | RuntimeException unsupportedNetworkTimeout) {
                    throw new IllegalStateException(
                            "Unable to bound recorder render finalization commit wait with the active JDBC driver",
                            unsupportedNetworkTimeout);
                }
            }
            long cancelDelayNanos = Math.max(0, recorderRenderRemainingNanos(renderDeadline)
                    - java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(25));
            cancellation = state.scheduleCommitCancel(connection, cancelDelayNanos);
            try {
                connection.commit();
                commitAcknowledged = true;
            } catch (SQLException failure) {
                if (cancellation != null && cancellation.requested() && isStatementCancellation(failure)) {
                    throw new MediaJobFinalizationDeadlineExceededException(
                            "PostgreSQL canceled recorder finalization at its accepted render deadline", failure);
                }
                if (isConnectionFailure(failure)) state.evictConnection(connection);
                throw failure;
            }
        } finally {
            if (cancellation != null) cancellation.finish(connection);
            if (commitAcknowledged && networkTimeoutChanged
                    && (cancellation == null || !cancellation.requested())) {
                try {
                    connection.setNetworkTimeout(Runnable::run, priorNetworkTimeoutMillis);
                } catch (SQLException | RuntimeException restoreFailure) {
                    state.evictConnection(connection);
                }
            } else if (networkTimeoutChanged) {
                state.evictConnection(connection);
            }
        }
    }

    private static long recorderRenderRemainingNanos(Instant renderDeadline) {
        final long remainingNanos;
        try {
            remainingNanos = Duration.between(Instant.now(), renderDeadline).toNanos();
        } catch (ArithmeticException tooFar) {
            throw new IllegalStateException("persisted recorder render deadline is outside the supported range", tooFar);
        }
        if (remainingNanos <= 0) {
            throw new MediaJobFinalizationDeadlineExceededException(
                    "Recorder render deadline elapsed before durable commit");
        }
        return remainingNanos;
    }

    private static boolean deadlineElapsed(Connection connection, Timestamp deadline) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT clock_timestamp() >= ?")) {
            statement.setTimestamp(1, deadline);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) throw new SQLException("database did not return deadline comparison");
                return row.getBoolean(1);
            }
        }
    }

    /**
     * Bound the client-idle gap before commit from the same mapped absolute cutoff
     * as the job-row fence. This does not bound active COMMIT processing or a lost
     * commit acknowledgement; those cases still require durable readback.
     */
    private static void applyFinalizationIdleTimeout(Connection connection, Timestamp deadline) throws SQLException {
        String sql = """
                WITH cutoff AS (
                    SELECT ?::timestamptz AS deadline, clock_timestamp() AS sampled_at
                ), remaining AS (
                    SELECT CASE WHEN deadline <= sampled_at THEN 0::bigint
                        ELSE LEAST(2147483647::numeric,
                            GREATEST(0::numeric,
                                FLOOR(EXTRACT(EPOCH FROM (deadline - sampled_at)) * 1000) - 25))::bigint
                        END AS timeout_ms
                    FROM cutoff
                )
                SELECT timeout_ms,
                    set_config('idle_in_transaction_session_timeout', timeout_ms::text || 'ms', true)
                FROM remaining
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setTimestamp(1, deadline);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) throw new SQLException("database did not return finalization timeout budget");
                long timeoutMillis = row.getLong(1);
                if (timeoutMillis <= 0) {
                    throw new MediaJobFinalizationDeadlineExceededException(
                            "Media job processing deadline elapsed before durable commit");
                }
            }
        }
    }

    private static boolean isFinalizationDeadlineCancellation(SQLException failure) {
        for (SQLException current = failure; current != null; current = current.getNextException()) {
            // PostgreSQL 25P03 is an idle transaction session terminated by
            // idle_in_transaction_session_timeout.
            if ("25P03".equals(current.getSQLState())) return true;
        }
        return false;
    }

    private static boolean isStatementCancellation(SQLException failure) {
        for (SQLException current = failure; current != null; current = current.getNextException()) {
            if ("57014".equals(current.getSQLState())) return true;
        }
        return false;
    }

    private static boolean isConnectionFailure(SQLException failure) {
        for (SQLException current = failure; current != null; current = current.getNextException()) {
            String state = current.getSQLState();
            if (state != null && state.startsWith("08")) return true;
        }
        return false;
    }

    @Override
    @Deprecated(forRemoval = false)
    public JobAttempt beginAttempt(JobAttempt attempt) {
        throw new UnsupportedOperationException(
                "Legacy JobAttempt writes are disabled; use the canonical ProcessingAttempt API");
    }

    @Override
    @Deprecated(forRemoval = false)
    public void finishAttempt(JobAttempt attempt, JobAttemptStatus status, Instant completedAt, String outcomeCode) {
        throw new UnsupportedOperationException(
                "Legacy JobAttempt writes are disabled; use the canonical ProcessingAttempt API");
    }

    @Override
    public ProcessingJob markOutcomeUnknown(
            ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob unknown,
            Map<String, Object> observation, MediaLifecycleEvent lifecycleEvent) {
        ensureOpen();
        validateUpdate(expected, unknown);
        if (unknown.status() != JobStatus.OUTCOME_UNKNOWN || attempt == null || lifecycleEvent == null) {
            throw new IllegalArgumentException("unknown outcome requires an attempt and OUTCOME_UNKNOWN job");
        }
        if (!expected.tenantId().equals(attempt.tenantId()) || !expected.jobId().equals(attempt.jobId())
                || !expected.requestId().equals(attempt.requestId())
                || lifecycleEvent.aggregateVersion() != unknown.version()) {
            throw new IllegalArgumentException("unknown outcome identity does not match job attempt");
        }
        ProcessingJob persistable = sanitizeForPersistence(unknown);
        long now = System.currentTimeMillis();
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement updateAttempt = connection.prepareStatement(
                        "UPDATE media_processing_attempts SET state='OUTCOME_UNKNOWN',observation_json=?,observed_at=?,updated_at=? "
                                + "WHERE tenant_id=? AND job_id=? AND attempt_number=? AND fencing_token=? "
                                + "AND execution_kind=? AND COALESCE(output_slot_id,'')=? "
                                + "AND state IN ('DISPATCH_INTENDED','DISPATCHED','OUTCOME_UNKNOWN')")) {
                    updateAttempt.setString(1, json(observation == null ? Map.of() : observation));
                    updateAttempt.setLong(2, now);
                    updateAttempt.setLong(3, now);
                    updateAttempt.setString(4, attempt.tenantId());
                    updateAttempt.setString(5, attempt.jobId());
                    updateAttempt.setInt(6, attempt.attemptNumber());
                    updateAttempt.setLong(7, attempt.fencingToken());
                    updateAttempt.setString(8, attempt.executionKind().name());
                    updateAttempt.setString(9, attempt.outputSlotId());
                    if (updateAttempt.executeUpdate() != 1) throw new IllegalStateException("Media attempt fence changed");
                }
                try (PreparedStatement updateJob = connection.prepareStatement(
                        "UPDATE media_processing_jobs SET provider_id=?,status=?,started_at=?,completed_at=?,result_json=?,"
                                + "failure_code=?,version=? WHERE tenant_id=? AND job_id=? AND version=? "
                                + "AND COALESCE(expected_artifact_version,'')=? AND lease_owner=? AND lease_token=? "
                                + "AND lease_expires_at>?")) {
                    setProviderId(updateJob, 1, persistable);
                    updateJob.setString(2, persistable.status().name());
                    nullableLong(updateJob, 3, persistable.startedAt());
                    nullableLong(updateJob, 4, persistable.completedAt());
                    updateJob.setString(5, json(persistable.result()));
                    updateJob.setString(6, persistable.failureCode());
                    updateJob.setLong(7, persistable.version());
                    updateJob.setString(8, expected.tenantId());
                    updateJob.setString(9, expected.jobId());
                    updateJob.setLong(10, expected.version());
                    updateJob.setString(11, expected.expectedArtifactVersion());
                    updateJob.setString(12, attemptLeaseOwner(connection, attempt));
                    updateJob.setLong(13, attempt.fencingToken());
                    updateJob.setLong(14, now);
                    if (updateJob.executeUpdate() != 1) throw new IllegalStateException("Media job fence changed");
                }
                PostgresqlMediaLifecycleOutboxWriter.insert(
                        connection, state.mapper(), lifecycleEvent, state.lifecycleIdentifierRedactor());
                connection.commit();
                return persistable;
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("persist unknown Media provider outcome", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open unknown Media outcome transaction", failure);
        }
    }

    @Override
    public ProcessingJob recordProviderSuccessWithUnknownJob(
            ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob unknown,
            ProviderAttemptObservation successfulObservation, MediaLifecycleEvent lifecycleEvent) {
        ensureOpen();
        validateUpdate(expected, unknown);
        if (unknown.status() != JobStatus.OUTCOME_UNKNOWN || !unknown.result().isEmpty()
                || attempt == null || successfulObservation == null
                || successfulObservation.finality() != AttemptFinality.SUCCEEDED
                || lifecycleEvent == null || !"MEDIA_JOB_OUTCOME_UNKNOWN".equals(lifecycleEvent.eventType())
                || !lifecycleEvent.attributes().isEmpty()
                || !successfulObservation.query().equals(attempt.query())
                || !expected.tenantId().equals(attempt.tenantId())
                || !expected.jobId().equals(attempt.jobId())
                || !expected.requestId().equals(attempt.requestId())
                || !lifecycleEvent.tenantId().equals(expected.tenantId())
                || !lifecycleEvent.aggregateId().equals(expected.jobId())
                || lifecycleEvent.aggregateVersion() != unknown.version()) {
            throw new IllegalArgumentException(
                    "provider success with unknown job outcome requires exact success evidence and a content-free unknown job");
        }
        ProcessingJob persistable = sanitizeForPersistence(unknown);
        String resultJson = json(successfulObservation.result());
        String resultDigest = sha256(resultJson);
        long now = System.currentTimeMillis();
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement updateAttempt = connection.prepareStatement(
                        "UPDATE media_processing_attempts SET state='SUCCEEDED',result_json=?,result_digest=?,"
                                + "provenance_json=?,observation_json=?,observed_at=?,updated_at=? "
                                + "WHERE tenant_id=? AND job_id=? AND attempt_number=? AND fencing_token=? "
                                + "AND provider_operation_id=? AND provider_receipt_id=? "
                                + PROVIDER_OBSERVATION_ALLOWED)) {
                    updateAttempt.setString(1, resultJson);
                    updateAttempt.setString(2, successfulObservation.result().isEmpty() ? null : resultDigest);
                    updateAttempt.setString(3, json(Map.of("providerId", attempt.providerId(),
                            "requestFingerprint", attempt.requestFingerprint(), "resultDigest", resultDigest,
                            "provenanceDigest", successfulObservation.provenanceDigest())));
                    updateAttempt.setString(4, json(successfulObservation));
                    updateAttempt.setLong(5, successfulObservation.observedAt().toEpochMilli());
                    updateAttempt.setLong(6, now);
                    updateAttempt.setString(7, attempt.tenantId());
                    updateAttempt.setString(8, attempt.jobId());
                    updateAttempt.setInt(9, attempt.attemptNumber());
                    updateAttempt.setLong(10, attempt.fencingToken());
                    updateAttempt.setString(11, successfulObservation.query().providerOperationId());
                    updateAttempt.setString(12, successfulObservation.query().providerReceiptId());
                    if (updateAttempt.executeUpdate() != 1) {
                        throw new IllegalStateException("Media successful provider evidence fence changed");
                    }
                }
                try (PreparedStatement updateJob = connection.prepareStatement(
                        "UPDATE media_processing_jobs SET provider_id=?,status='OUTCOME_UNKNOWN',started_at=?,"
                                + "completed_at=?,result_json='{}',failure_code=?,version=? "
                                + "WHERE tenant_id=? AND job_id=? AND version=? "
                                + "AND COALESCE(expected_artifact_version,'')=? AND lease_owner=? AND lease_token=? "
                                + "AND lease_expires_at>?")) {
                    setProviderId(updateJob, 1, persistable);
                    nullableLong(updateJob, 2, persistable.startedAt());
                    nullableLong(updateJob, 3, persistable.completedAt());
                    updateJob.setString(4, persistable.failureCode());
                    updateJob.setLong(5, persistable.version());
                    updateJob.setString(6, expected.tenantId());
                    updateJob.setString(7, expected.jobId());
                    updateJob.setLong(8, expected.version());
                    updateJob.setString(9, expected.expectedArtifactVersion());
                    updateJob.setString(10, attemptLeaseOwner(connection, attempt));
                    updateJob.setLong(11, attempt.fencingToken());
                    updateJob.setLong(12, now);
                    if (updateJob.executeUpdate() != 1) {
                        throw new IllegalStateException("Media unknown-job finality fence changed");
                    }
                }
                PostgresqlMediaLifecycleOutboxWriter.insert(
                        connection, state.mapper(), lifecycleEvent, state.lifecycleIdentifierRedactor());
                connection.commit();
                return persistable;
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("persist provider success with unknown Media job outcome", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open provider success with unknown Media job transaction", failure);
        }
    }

    @Override
    public ProcessingJob markPreDispatchNoEffect(
            ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob failed,
            MediaLifecycleEvent lifecycleEvent) {
        ensureOpen();
        validateUpdate(expected, failed);
        boolean confirmedCancel = failed.status() == JobStatus.CANCELLED
                && hasCancellationRequest(expected) && confirmedCancellation(failed);
        if ((failed.status() != JobStatus.FAILED && !confirmedCancel) || attempt == null || lifecycleEvent == null
                || !lifecycleEvent.tenantId().equals(expected.tenantId())
                || !lifecycleEvent.aggregateId().equals(expected.jobId())
                || lifecycleEvent.aggregateVersion() != failed.version()) {
            throw new IllegalArgumentException("pre-dispatch finality identity does not match job attempt");
        }
        long now = System.currentTimeMillis();
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement updateAttempt = connection.prepareStatement(
                        "UPDATE media_processing_attempts SET state='NO_EFFECT_PROVEN',"
                                + "observation_json=?,observed_at=?,updated_at=? WHERE tenant_id=? AND job_id=? "
                                + "AND attempt_number=? AND fencing_token=? AND state='DISPATCH_INTENDED' "
                                + "AND execution_kind=? AND COALESCE(output_slot_id,'')=? "
                                + "AND provider_operation_id IS NULL AND provider_receipt_id IS NULL")) {
                    updateAttempt.setString(1, json(Map.of(
                            "finality", "NO_EFFECT_PROVEN",
                            "reason", "PRE_DISPATCH_NO_EFFECT",
                            "failureCode", failed.failureCode())));
                    updateAttempt.setLong(2, now);
                    updateAttempt.setLong(3, now);
                    updateAttempt.setString(4, attempt.tenantId());
                    updateAttempt.setString(5, attempt.jobId());
                    updateAttempt.setInt(6, attempt.attemptNumber());
                    updateAttempt.setLong(7, attempt.fencingToken());
                    updateAttempt.setString(8, attempt.executionKind().name());
                    updateAttempt.setString(9, attempt.outputSlotId());
                    if (updateAttempt.executeUpdate() != 1) throw new IllegalStateException("Media pre-dispatch attempt fence changed");
                }
                ProcessingJob persistable = sanitizeForPersistence(failed);
                try (PreparedStatement updateJob = connection.prepareStatement(
                        "UPDATE media_processing_jobs SET status=?,started_at=?,completed_at=?,result_json=?,failure_code=?,version=? "
                                + "WHERE tenant_id=? AND job_id=? AND version=? AND lease_owner=? AND lease_token=? AND lease_expires_at>?")) {
                    updateJob.setString(1, persistable.status().name());
                    nullableLong(updateJob, 2, persistable.startedAt());
                    nullableLong(updateJob, 3, persistable.completedAt());
                    updateJob.setString(4, json(persistable.result()));
                    updateJob.setString(5, persistable.failureCode());
                    updateJob.setLong(6, persistable.version());
                    updateJob.setString(7, expected.tenantId());
                    updateJob.setString(8, expected.jobId());
                    updateJob.setLong(9, expected.version());
                    updateJob.setString(10, attemptLeaseOwner(connection, attempt));
                    updateJob.setLong(11, attempt.fencingToken());
                    updateJob.setLong(12, now);
                    if (updateJob.executeUpdate() != 1) throw new IllegalStateException("Media pre-dispatch job fence changed");
                }
                PostgresqlMediaLifecycleOutboxWriter.insert(
                        connection, state.mapper(), lifecycleEvent, state.lifecycleIdentifierRedactor(),
                        attempt.attemptNumber());
                connection.commit();
                return persistable;
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("persist pre-dispatch Media denial", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open pre-dispatch Media denial transaction", failure);
        }
    }

    @Override
    public ProcessingJob markLocalRenderCancelledNoEffect(
            ProcessingJob expected, ProcessingAttempt attempt, JobLease lease,
            ProcessingJob cancelled, MediaLifecycleEvent lifecycleEvent) {
        ensureOpen();
        validateUpdate(expected, cancelled);
        Map<?, ?> cancellation = cancellationRequest(expected);
        if (expected.status() != JobStatus.RUNNING || expected.jobType() != JobType.RENDER
                || !RenderSubmissionSnapshot.OPERATION_REF.equals(expected.canonicalTargetOperationRef())
                || !Long.valueOf(1L).equals(expected.canonicalTargetOperationVersion())
                || !hasCancellationRequest(expected) || cancellation == null
                || !"CANCEL_REQUESTED".equals(cancellation.get("state"))
                || !confirmedCancellation(cancelled)
                || !sameCancellationRequest(cancellation, cancellationRequest(cancelled))
                || attempt == null || attempt.executionKind() != AttemptExecutionKind.LOCAL_RENDER
                || !attempt.tenantId().equals(expected.tenantId()) || !attempt.jobId().equals(expected.jobId())
                || !attempt.requestId().equals(expected.requestId())
                || !attempt.requestFingerprint().equals(expected.requestFingerprint())
                || !lease.tenantId().equals(expected.tenantId()) || !lease.jobId().equals(expected.jobId())
                || attempt.fencingToken() != lease.fencingToken()
                || !"media.job.cancelled".equals(lifecycleEvent.eventType())
                || !Objects.equals(cancellation.get("requestId"), lifecycleEvent.correlationId())
                || !lifecycleEvent.tenantId().equals(expected.tenantId())
                || !lifecycleEvent.aggregateId().equals(expected.jobId())
                || lifecycleEvent.aggregateVersion() != cancelled.version()) {
            throw new IllegalArgumentException("local-render cancellation finality identity is invalid");
        }
        if (expected.result().containsKey("recorderRenderResult")
                || expected.result().containsKey("j18MultitrackRenderResult")) {
            throw new IllegalArgumentException("local-render cancellation cannot follow a typed output result");
        }

        ProcessingJob persistable = sanitizeForPersistence(cancelled);
        long now = System.currentTimeMillis();
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                String snapshotJson;
                String leaseOwner;
                long leaseToken;
                long leaseExpiresAt;
                String persistedResultJson;
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT request_id,principal_id,status,version,"
                                + "COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                                + "canonical_target_operation_ref,canonical_target_operation_version,"
                                + "render_submission_snapshot,lease_owner,lease_token,lease_expires_at,result_json "
                                + "FROM media_processing_jobs WHERE tenant_id=? AND job_id=? FOR UPDATE")) {
                    query.setString(1, expected.tenantId());
                    query.setString(2, expected.jobId());
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next() || !expected.requestId().equals(row.getString("request_id"))
                                || !expected.principalId().equals(row.getString("principal_id"))
                                || !"RUNNING".equals(row.getString("status"))
                                || expected.version() != row.getLong("version")
                                || !expected.requestFingerprint().equals(row.getString("job_fingerprint"))
                                || !RenderSubmissionSnapshot.OPERATION_REF.equals(
                                        row.getString("canonical_target_operation_ref"))
                                || row.getLong("canonical_target_operation_version") != 1L) {
                            throw new IllegalStateException("local-render cancellation job fence changed");
                        }
                        snapshotJson = row.getString("render_submission_snapshot");
                        leaseOwner = row.getString("lease_owner");
                        leaseToken = row.getLong("lease_token");
                        leaseExpiresAt = row.getLong("lease_expires_at");
                        persistedResultJson = row.getString("result_json");
                    }
                }
                Instant databaseNow = currentDatabaseTime(connection);
                if (!lease.ownerId().equals(leaseOwner) || lease.fencingToken() != leaseToken
                        || leaseExpiresAt <= databaseNow.toEpochMilli()) {
                    throw new IllegalStateException("local-render cancellation lease is stale");
                }
                RenderSubmissionSnapshot snapshot = decodeRenderSubmissionSnapshot(snapshotJson);
                if (snapshot == null || !snapshot.requestId().equals(expected.requestId())
                        || !snapshot.requestFingerprint().equals(expected.requestFingerprint())
                        || !snapshot.outputSlotId().equals(attempt.outputSlotId())) {
                    throw new IllegalStateException("local-render cancellation snapshot or output slot changed");
                }
                Map<String, Object> persistedResult = objectMap(persistedResultJson);
                if (!Objects.equals(persistedResult.get("cancellationRequest"),
                        expected.result().get("cancellationRequest"))
                        || persistedResult.containsKey("recorderRenderResult")
                        || persistedResult.containsKey("j18MultitrackRenderResult")) {
                    throw new IllegalStateException("local-render cancellation request changed");
                }
                try (PreparedStatement attemptQuery = connection.prepareStatement(
                        "SELECT request_id,request_fingerprint,lease_owner,fencing_token,state,execution_kind,"
                                + "output_slot_id,provider_operation_id,provider_receipt_id,outputs_recorded,"
                                + "result_json,result_digest,observation_json FROM media_processing_attempts "
                                + "WHERE tenant_id=? AND job_id=? AND attempt_number=? FOR UPDATE")) {
                    attemptQuery.setString(1, attempt.tenantId());
                    attemptQuery.setString(2, attempt.jobId());
                    attemptQuery.setInt(3, attempt.attemptNumber());
                    try (ResultSet row = attemptQuery.executeQuery()) {
                        if (!row.next() || !expected.requestId().equals(row.getString("request_id"))
                                || !expected.requestFingerprint().equals(row.getString("request_fingerprint"))
                                || !lease.ownerId().equals(row.getString("lease_owner"))
                                || lease.fencingToken() != row.getLong("fencing_token")
                                || !("DISPATCH_INTENDED".equals(row.getString("state"))
                                        || "DISPATCHED".equals(row.getString("state")))
                                || !AttemptExecutionKind.LOCAL_RENDER.name().equals(row.getString("execution_kind"))
                                || !snapshot.outputSlotId().equals(row.getString("output_slot_id"))
                                || row.getString("provider_operation_id") != null
                                || row.getString("provider_receipt_id") != null
                                || row.getBoolean("outputs_recorded")
                                || !"{}".equals(row.getString("result_json"))
                                || row.getString("result_digest") != null) {
                            throw new IllegalStateException("local-render cancellation attempt fence changed");
                        }
                        if ("DISPATCHED".equals(row.getString("state"))) {
                            Map<String, Object> observation = objectMap(row.getString("observation_json"));
                            if (!MediaRuntimeContracts.LOCAL_RENDER_DISPATCH_PROTOCOL_REF.equals(
                                            observation.get("dispatchProtocolRef"))
                                    || !"DISPATCHED".equals(observation.get("dispatchState"))) {
                                throw new IllegalStateException("local-render cancellation has no durable dispatch marker");
                            }
                        }
                    }
                }
                ensureNoAttemptOutputs(connection, attempt);
                if (hasExactRenderOutputSession(connection, expected, snapshot, attempt)) {
                    throw new IllegalStateException(
                            "local-render cancellation cannot finalize after an exact output upload was created");
                }
                try (PreparedStatement updateAttempt = connection.prepareStatement(
                        "UPDATE media_processing_attempts SET state='NO_EFFECT_PROVEN',observation_json=?,"
                                + "observed_at=?,updated_at=? WHERE tenant_id=? AND job_id=? AND attempt_number=? "
                                + "AND request_id=? AND request_fingerprint=? AND lease_owner=? AND fencing_token=? "
                                + "AND execution_kind='LOCAL_RENDER' AND output_slot_id=? "
                                + "AND provider_operation_id IS NULL AND provider_receipt_id IS NULL "
                                + "AND outputs_recorded=FALSE AND state IN ('DISPATCH_INTENDED','DISPATCHED')")) {
                    updateAttempt.setString(1, json(Map.of(
                            "finality", "NO_EFFECT_PROVEN", "reason", "EXPLICIT_RENDER_CANCELLED",
                            "cancellationRequestId", cancellation.get("requestId"))));
                    updateAttempt.setLong(2, databaseNow.toEpochMilli());
                    updateAttempt.setLong(3, databaseNow.toEpochMilli());
                    updateAttempt.setString(4, attempt.tenantId());
                    updateAttempt.setString(5, attempt.jobId());
                    updateAttempt.setInt(6, attempt.attemptNumber());
                    updateAttempt.setString(7, expected.requestId());
                    updateAttempt.setString(8, expected.requestFingerprint());
                    updateAttempt.setString(9, lease.ownerId());
                    updateAttempt.setLong(10, lease.fencingToken());
                    updateAttempt.setString(11, snapshot.outputSlotId());
                    if (updateAttempt.executeUpdate() != 1) {
                        throw new IllegalStateException("local-render cancellation attempt fence changed");
                    }
                }
                try (PreparedStatement updateJob = connection.prepareStatement(
                        "UPDATE media_processing_jobs SET status='CANCELLED',started_at=?,completed_at=?,"
                                + "result_json=?,failure_code='CANCELLED',version=? WHERE tenant_id=? AND job_id=? "
                                + "AND request_id=? AND principal_id=? AND status='RUNNING' AND version=? "
                                + "AND COALESCE(NULLIF(request_fingerprint,''),submission_digest)=? "
                                + "AND lease_owner=? AND lease_token=? AND lease_expires_at>? "
                                + "AND canonical_target_operation_ref=? AND canonical_target_operation_version=1")) {
                    nullableLong(updateJob, 1, persistable.startedAt());
                    nullableLong(updateJob, 2, persistable.completedAt());
                    updateJob.setString(3, json(persistable.result()));
                    updateJob.setLong(4, persistable.version());
                    updateJob.setString(5, expected.tenantId());
                    updateJob.setString(6, expected.jobId());
                    updateJob.setString(7, expected.requestId());
                    updateJob.setString(8, expected.principalId());
                    updateJob.setLong(9, expected.version());
                    updateJob.setString(10, expected.requestFingerprint());
                    updateJob.setString(11, lease.ownerId());
                    updateJob.setLong(12, lease.fencingToken());
                    updateJob.setLong(13, databaseNow.toEpochMilli());
                    updateJob.setString(14, RenderSubmissionSnapshot.OPERATION_REF);
                    if (updateJob.executeUpdate() != 1) {
                        throw new IllegalStateException("local-render cancellation job fence changed");
                    }
                }
                PostgresqlMediaLifecycleOutboxWriter.insert(
                        connection, state.mapper(), lifecycleEvent, state.lifecycleIdentifierRedactor(),
                        attempt.attemptNumber());
                connection.commit();
                return persistable;
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("persist canonical local-render cancellation", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open canonical local-render cancellation transaction", failure);
        }
    }

    @Override
    public ProcessingJob markCanonicalRenderCancelledBeforeAttemptNoEffect(
            ProcessingJob expected, JobLease lease, ProcessingJob cancelled, MediaLifecycleEvent lifecycleEvent) {
        ensureOpen();
        validateUpdate(expected, cancelled);
        Map<?, ?> cancellation = cancellationRequest(expected);
        if (expected.status() != JobStatus.ACCEPTED || expected.jobType() != JobType.RENDER
                || !RenderSubmissionSnapshot.OPERATION_REF.equals(expected.canonicalTargetOperationRef())
                || !Long.valueOf(1L).equals(expected.canonicalTargetOperationVersion())
                || !hasCancellationRequest(expected) || cancellation == null
                || !"CANCEL_REQUESTED".equals(cancellation.get("state"))
                || !confirmedCancellation(cancelled)
                || !sameCancellationRequest(cancellation, cancellationRequest(cancelled))
                || lease != null && (!lease.tenantId().equals(expected.tenantId())
                        || !lease.jobId().equals(expected.jobId()))
                || !"media.job.cancelled".equals(lifecycleEvent.eventType())
                || !Objects.equals(cancellation.get("requestId"), lifecycleEvent.correlationId())
                || !lifecycleEvent.tenantId().equals(expected.tenantId())
                || !lifecycleEvent.aggregateId().equals(expected.jobId())
                || lifecycleEvent.aggregateVersion() != cancelled.version()) {
            throw new IllegalArgumentException("pre-attempt render cancellation identity is invalid");
        }
        if (expected.result().containsKey("recorderRenderResult")
                || expected.result().containsKey("j18MultitrackRenderResult")) {
            throw new IllegalArgumentException("pre-attempt render cancellation cannot contain output results");
        }

        ProcessingJob persistable = sanitizeForPersistence(cancelled);
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                String snapshotJson;
                String leaseOwner;
                long leaseToken;
                long leaseExpiresAt;
                String persistedResultJson;
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT request_id,principal_id,status,version,"
                                + "COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                                + "canonical_target_operation_ref,canonical_target_operation_version,"
                                + "render_submission_snapshot,lease_owner,lease_token,lease_expires_at,result_json "
                                + "FROM media_processing_jobs WHERE tenant_id=? AND job_id=? FOR UPDATE")) {
                    query.setString(1, expected.tenantId());
                    query.setString(2, expected.jobId());
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next() || !expected.requestId().equals(row.getString("request_id"))
                                || !expected.principalId().equals(row.getString("principal_id"))
                                || !"ACCEPTED".equals(row.getString("status"))
                                || expected.version() != row.getLong("version")
                                || !expected.requestFingerprint().equals(row.getString("job_fingerprint"))
                                || !RenderSubmissionSnapshot.OPERATION_REF.equals(
                                        row.getString("canonical_target_operation_ref"))
                                || row.getLong("canonical_target_operation_version") != 1L) {
                            throw new IllegalStateException("pre-attempt render cancellation job fence changed");
                        }
                        snapshotJson = row.getString("render_submission_snapshot");
                        leaseOwner = row.getString("lease_owner");
                        leaseToken = row.getLong("lease_token");
                        leaseExpiresAt = row.getLong("lease_expires_at");
                        persistedResultJson = row.getString("result_json");
                    }
                }
                RenderSubmissionSnapshot snapshot = decodeRenderSubmissionSnapshot(snapshotJson);
                if (snapshot == null || !snapshot.requestId().equals(expected.requestId())
                        || !snapshot.requestFingerprint().equals(expected.requestFingerprint())) {
                    throw new IllegalStateException("pre-attempt render cancellation snapshot changed");
                }
                Map<String, Object> persistedResult = objectMap(persistedResultJson);
                if (!Objects.equals(persistedResult.get("cancellationRequest"),
                        expected.result().get("cancellationRequest"))
                        || persistedResult.containsKey("recorderRenderResult")
                        || persistedResult.containsKey("j18MultitrackRenderResult")) {
                    throw new IllegalStateException("pre-attempt render cancellation request changed");
                }
                if (lease == null) {
                    if (leaseOwner != null || leaseToken != 0L) {
                        throw new IllegalStateException("pre-attempt render cancellation has an unowned lease");
                    }
                } else {
                    Instant databaseNow = currentDatabaseTime(connection);
                    if (!lease.ownerId().equals(leaseOwner) || lease.fencingToken() != leaseToken
                            || leaseExpiresAt <= databaseNow.toEpochMilli()) {
                        throw new IllegalStateException("pre-attempt render cancellation lease is stale");
                    }
                }
                try (PreparedStatement attemptQuery = connection.prepareStatement(
                        "SELECT 1 FROM media_processing_attempts WHERE tenant_id=? AND job_id=? LIMIT 1")) {
                    attemptQuery.setString(1, expected.tenantId());
                    attemptQuery.setString(2, expected.jobId());
                    try (ResultSet row = attemptQuery.executeQuery()) {
                        if (row.next()) {
                            throw new IllegalStateException("pre-attempt render cancellation found an existing attempt");
                        }
                    }
                }
                try (PreparedStatement outputQuery = connection.prepareStatement(
                        "SELECT 1 FROM media_processing_attempt_outputs WHERE tenant_id=? AND job_id=? LIMIT 1")) {
                    outputQuery.setString(1, expected.tenantId());
                    outputQuery.setString(2, expected.jobId());
                    try (ResultSet row = outputQuery.executeQuery()) {
                        if (row.next()) {
                            throw new IllegalStateException("pre-attempt render cancellation found output associations");
                        }
                    }
                }
                String leasePredicate = lease == null
                        ? "AND lease_owner IS NULL AND lease_token=0"
                        : "AND lease_owner=? AND lease_token=? AND lease_expires_at>?";
                try (PreparedStatement updateJob = connection.prepareStatement(
                        "UPDATE media_processing_jobs SET status='CANCELLED',started_at=?,completed_at=?,"
                                + "result_json=?,failure_code='CANCELLED',version=? WHERE tenant_id=? AND job_id=? "
                                + "AND request_id=? AND principal_id=? AND status='ACCEPTED' AND version=? "
                                + "AND COALESCE(NULLIF(request_fingerprint,''),submission_digest)=? "
                                + "AND canonical_target_operation_ref=? AND canonical_target_operation_version=1 "
                                + leasePredicate)) {
                    nullableLong(updateJob, 1, persistable.startedAt());
                    nullableLong(updateJob, 2, persistable.completedAt());
                    updateJob.setString(3, json(persistable.result()));
                    updateJob.setLong(4, persistable.version());
                    updateJob.setString(5, expected.tenantId());
                    updateJob.setString(6, expected.jobId());
                    updateJob.setString(7, expected.requestId());
                    updateJob.setString(8, expected.principalId());
                    updateJob.setLong(9, expected.version());
                    updateJob.setString(10, expected.requestFingerprint());
                    updateJob.setString(11, RenderSubmissionSnapshot.OPERATION_REF);
                    if (lease != null) {
                        updateJob.setString(12, lease.ownerId());
                        updateJob.setLong(13, lease.fencingToken());
                        updateJob.setLong(14, currentDatabaseTime(connection).toEpochMilli());
                    }
                    if (updateJob.executeUpdate() != 1) {
                        throw new IllegalStateException("pre-attempt render cancellation job fence changed");
                    }
                }
                PostgresqlMediaLifecycleOutboxWriter.insert(
                        connection, state.mapper(), lifecycleEvent, state.lifecycleIdentifierRedactor());
                connection.commit();
                return persistable;
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("persist pre-attempt canonical render cancellation", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open pre-attempt canonical render cancellation transaction", failure);
        }
    }

    @Override
    public Optional<ProcessingJob> classifyExpiredUnmarkedRenderNoEffect(
            ProcessingJob expectedRunning, ProcessingAttempt staleAttempt,
            ProcessingJob failed, MediaLifecycleEvent lifecycleEvent) {
        ensureOpen();
        Objects.requireNonNull(expectedRunning, "expectedRunning");
        Objects.requireNonNull(staleAttempt, "staleAttempt");
        Objects.requireNonNull(failed, "failed");
        Objects.requireNonNull(lifecycleEvent, "lifecycleEvent");
        validateUpdate(expectedRunning, failed);
        if (expectedRunning.status() != JobStatus.RUNNING || expectedRunning.jobType() != JobType.RENDER
                || !RenderSubmissionSnapshot.OPERATION_REF.equals(expectedRunning.canonicalTargetOperationRef())
                || !Long.valueOf(1L).equals(expectedRunning.canonicalTargetOperationVersion())
                || failed.status() != JobStatus.FAILED || !failed.failureCode().equals("RENDER_NO_EFFECT_PROVEN")
                || !failed.result().isEmpty() || !failed.providerId().isBlank()
                || failed.version() != expectedRunning.version() + 1
                || staleAttempt.executionKind() != AttemptExecutionKind.LOCAL_RENDER
                || staleAttempt.finality() != AttemptFinality.UNKNOWN
                || !staleAttempt.tenantId().equals(expectedRunning.tenantId())
                || !staleAttempt.jobId().equals(expectedRunning.jobId())
                || !staleAttempt.requestId().equals(expectedRunning.requestId())
                || !staleAttempt.requestFingerprint().equals(expectedRunning.requestFingerprint())
                || !failed.jobId().equals(expectedRunning.jobId())
                || !failed.requestId().equals(expectedRunning.requestId())
                || !failed.tenantId().equals(expectedRunning.tenantId())
                || !failed.principalId().equals(expectedRunning.principalId())
                || !failed.requestFingerprint().equals(expectedRunning.requestFingerprint())
                || !lifecycleEvent.eventId().equals(
                        "media:media.job.failed:" + expectedRunning.jobId() + ":" + failed.version())
                || !"media.job.failed".equals(lifecycleEvent.eventType())
                || !lifecycleEvent.tenantId().equals(expectedRunning.tenantId())
                || !lifecycleEvent.principalId().equals(expectedRunning.principalId())
                || !lifecycleEvent.aggregateId().equals(expectedRunning.jobId())
                || !"job".equals(lifecycleEvent.aggregateType())
                || lifecycleEvent.aggregateVersion() != failed.version()) {
            throw new IllegalArgumentException("unmarked render no-effect classification identity is invalid");
        }
        ProcessingJob persistable = sanitizeForPersistence(failed);
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                String principalId;
                String persistedFingerprint;
                String persistedSnapshotJson;
                String persistedResultJson;
                String leaseOwner;
                long leaseToken;
                long leaseExpiresAt;
                long version;
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT principal_id,request_id,job_type,status,version,"
                                + "COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                                + "canonical_target_operation_ref,canonical_target_operation_version,"
                                + "render_submission_snapshot,result_json,lease_owner,lease_token,lease_expires_at "
                                + "FROM media_processing_jobs WHERE tenant_id=? AND job_id=? FOR UPDATE")) {
                    query.setString(1, expectedRunning.tenantId());
                    query.setString(2, expectedRunning.jobId());
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next() || !expectedRunning.requestId().equals(row.getString("request_id"))
                                || !expectedRunning.principalId().equals(row.getString("principal_id"))
                                || !JobType.RENDER.name().equals(row.getString("job_type"))
                                || !JobStatus.RUNNING.name().equals(row.getString("status"))
                                || row.getLong("version") != expectedRunning.version()
                                || !expectedRunning.requestFingerprint().equals(row.getString("job_fingerprint"))
                                || !RenderSubmissionSnapshot.OPERATION_REF.equals(
                                        row.getString("canonical_target_operation_ref"))
                                || row.getLong("canonical_target_operation_version") != 1L) {
                            connection.commit();
                            return Optional.empty();
                        }
                        principalId = row.getString("principal_id");
                        persistedFingerprint = row.getString("job_fingerprint");
                        persistedSnapshotJson = row.getString("render_submission_snapshot");
                        persistedResultJson = row.getString("result_json");
                        leaseOwner = row.getString("lease_owner");
                        leaseToken = row.getLong("lease_token");
                        leaseExpiresAt = row.getLong("lease_expires_at");
                        version = row.getLong("version");
                    }
                }
                Instant databaseNow = currentDatabaseTime(connection);
                if (leaseOwner == null || leaseOwner.isBlank()
                        || leaseExpiresAt > databaseNow.toEpochMilli()) {
                    connection.commit();
                    return Optional.empty();
                }
                RenderSubmissionSnapshot snapshot = decodeRenderSubmissionSnapshot(persistedSnapshotJson);
                if (snapshot == null || !snapshot.requestId().equals(expectedRunning.requestId())
                        || !snapshot.requestFingerprint().equals(persistedFingerprint)
                        || !snapshot.requestFingerprint().equals(staleAttempt.requestFingerprint())
                        || !snapshot.resolvedPlan().tenantId().equals(expectedRunning.tenantId())
                        || !snapshot.outputSlotId().equals(staleAttempt.outputSlotId())) {
                    connection.commit();
                    return Optional.empty();
                }
                if (!objectMap(persistedResultJson).isEmpty()) {
                    connection.commit();
                    return Optional.empty();
                }

                String attemptState;
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT state,observation_json,execution_kind,request_id,request_fingerprint,lease_owner,fencing_token,"
                                + "output_slot_id,provider_operation_id,provider_receipt_id,outputs_recorded "
                                + "FROM media_processing_attempts WHERE tenant_id=? AND job_id=? AND attempt_number=? FOR UPDATE")) {
                    query.setString(1, expectedRunning.tenantId());
                    query.setString(2, expectedRunning.jobId());
                    query.setInt(3, staleAttempt.attemptNumber());
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next() || !"DISPATCH_INTENDED".equals(row.getString("state"))
                                || !AttemptExecutionKind.LOCAL_RENDER.name().equals(row.getString("execution_kind"))
                                || !expectedRunning.requestId().equals(row.getString("request_id"))
                                || !expectedRunning.requestFingerprint().equals(row.getString("request_fingerprint"))
                                || !leaseOwner.equals(row.getString("lease_owner"))
                                || staleAttempt.fencingToken() != row.getLong("fencing_token")
                                || !snapshot.outputSlotId().equals(row.getString("output_slot_id"))
                                || row.getString("provider_operation_id") != null
                                || row.getString("provider_receipt_id") != null
                                || row.getBoolean("outputs_recorded")) {
                            connection.commit();
                            return Optional.empty();
                        }
                        attemptState = row.getString("state");
                        Map<String, Object> observation = objectMap(row.getString("observation_json"));
                        if (!MediaRuntimeContracts.LOCAL_RENDER_DISPATCH_PROTOCOL_REF.equals(
                                        observation.get("dispatchProtocolRef"))
                                || !"DISPATCH_INTENDED".equals(observation.get("dispatchState"))) {
                            connection.commit();
                            return Optional.empty();
                        }
                    }
                }
                if (!"DISPATCH_INTENDED".equals(attemptState)
                        || hasExactRenderOutputSession(connection, expectedRunning, snapshot, staleAttempt)
                        || hasRecorderAttemptOutput(connection, staleAttempt)) {
                    connection.commit();
                    return Optional.empty();
                }
                try (PreparedStatement latest = connection.prepareStatement(
                        "SELECT MAX(attempt_number) FROM media_processing_attempts WHERE tenant_id=? AND job_id=?")) {
                    latest.setString(1, expectedRunning.tenantId());
                    latest.setString(2, expectedRunning.jobId());
                    try (ResultSet row = latest.executeQuery()) {
                        if (!row.next() || row.getInt(1) != staleAttempt.attemptNumber()) {
                            connection.commit();
                            return Optional.empty();
                        }
                    }
                }
                long observedAt = databaseNow.toEpochMilli();
                try (PreparedStatement updateAttempt = connection.prepareStatement(
                        "UPDATE media_processing_attempts SET state='NO_EFFECT_PROVEN',observation_json=?,"
                                + "observed_at=?,updated_at=? WHERE tenant_id=? AND job_id=? AND attempt_number=? "
                                + "AND request_id=? AND request_fingerprint=? AND lease_owner=? AND fencing_token=? "
                                + "AND execution_kind='LOCAL_RENDER' AND output_slot_id=? "
                                + "AND provider_operation_id IS NULL AND provider_receipt_id IS NULL "
                                + "AND outputs_recorded=FALSE AND state='DISPATCH_INTENDED'")) {
                    updateAttempt.setString(1, json(Map.of(
                            "finality", "NO_EFFECT_PROVEN",
                            "dispatchProtocolRef", MediaRuntimeContracts.LOCAL_RENDER_DISPATCH_PROTOCOL_REF,
                            "dispatchState", "DISPATCH_INTENDED",
                            "source", "expired-local-render-attempt",
                            "dispatchMarker", "DISPATCHED was not committed",
                            "exactOutputReceipts", "absent",
                            "classifiedAt", databaseNow.toString())));
                    updateAttempt.setLong(2, observedAt);
                    updateAttempt.setLong(3, observedAt);
                    updateAttempt.setString(4, staleAttempt.tenantId());
                    updateAttempt.setString(5, staleAttempt.jobId());
                    updateAttempt.setInt(6, staleAttempt.attemptNumber());
                    updateAttempt.setString(7, staleAttempt.requestId());
                    updateAttempt.setString(8, staleAttempt.requestFingerprint());
                    updateAttempt.setString(9, leaseOwner);
                    updateAttempt.setLong(10, staleAttempt.fencingToken());
                    updateAttempt.setString(11, snapshot.outputSlotId());
                    if (updateAttempt.executeUpdate() != 1) {
                        throw new IllegalStateException("unmarked render attempt changed during no-effect classification");
                    }
                }
                try (PreparedStatement updateJob = connection.prepareStatement(
                        "UPDATE media_processing_jobs SET status='FAILED',started_at=?,completed_at=?,result_json=?,"
                                + "failure_code=?,version=?,lease_owner=NULL,lease_expires_at=NULL "
                                + "WHERE tenant_id=? AND job_id=? AND request_id=? AND principal_id=? "
                                + "AND job_type='RENDER' AND status='RUNNING' AND version=? "
                                + "AND request_fingerprint=? AND lease_owner=? AND lease_token=? AND lease_expires_at<=? "
                                + "AND canonical_target_operation_ref=? AND canonical_target_operation_version=1 "
                                + "AND render_submission_snapshot IS NOT NULL")) {
                    updateJob.setLong(1, expectedRunning.startedAt() == null
                            ? observedAt : expectedRunning.startedAt().toEpochMilli());
                    updateJob.setLong(2, observedAt);
                    updateJob.setString(3, json(persistable.result()));
                    updateJob.setString(4, persistable.failureCode());
                    updateJob.setLong(5, persistable.version());
                    updateJob.setString(6, expectedRunning.tenantId());
                    updateJob.setString(7, expectedRunning.jobId());
                    updateJob.setString(8, expectedRunning.requestId());
                    updateJob.setString(9, principalId);
                    updateJob.setLong(10, version);
                    updateJob.setString(11, persistedFingerprint);
                    updateJob.setString(12, leaseOwner);
                    updateJob.setLong(13, leaseToken);
                    updateJob.setLong(14, observedAt);
                    updateJob.setString(15, RenderSubmissionSnapshot.OPERATION_REF);
                    if (updateJob.executeUpdate() != 1) {
                        throw new IllegalStateException("unmarked render job changed during no-effect classification");
                    }
                }
                PostgresqlMediaLifecycleOutboxWriter.insert(
                        connection, state.mapper(), lifecycleEvent, state.lifecycleIdentifierRedactor(),
                        staleAttempt.attemptNumber());
                connection.commit();
                return Optional.of(persistable);
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("classify expired unmarked recorder render as no effect", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open unmarked recorder render classification transaction", failure);
        }
    }

    private static boolean hasExactRenderOutputSession(
            Connection connection, ProcessingJob job, RenderSubmissionSnapshot snapshot,
            ProcessingAttempt attempt) throws SQLException {
        List<String> exactKeys = new ArrayList<>();
        exactKeys.add(MediaRecorderRenderContracts.renderOutputUploadIdempotencyKey(
                job.tenantId(), job.jobId(), job.requestId(), job.requestFingerprint(),
                attempt.attemptNumber(), attempt.fencingToken(), snapshot.outputSlotId()));
        for (RequiredCompanionArtifact companion : snapshot.requiredCompanionArtifacts()) {
            exactKeys.add(MediaRecorderRenderContracts.renderCompanionUploadIdempotencyKey(
                    job.tenantId(), job.jobId(), job.requestId(), job.requestFingerprint(),
                    attempt.attemptNumber(), attempt.fencingToken(), snapshot.outputSlotId(), companion.kind()));
        }
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT 1 FROM media_upload_sessions WHERE tenant_id=? AND idempotency_key=? LIMIT 1")) {
            for (String key : exactKeys) {
                query.setString(1, job.tenantId());
                query.setString(2, key);
                try (ResultSet row = query.executeQuery()) {
                    if (row.next()) return true;
                }
            }
        }
        return false;
    }

    private static boolean hasRecorderAttemptOutput(Connection connection, ProcessingAttempt attempt)
            throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT 1 FROM media_processing_attempt_outputs WHERE tenant_id=? AND job_id=? "
                        + "AND attempt_number=? LIMIT 1")) {
            query.setString(1, attempt.tenantId());
            query.setString(2, attempt.jobId());
            query.setInt(3, attempt.attemptNumber());
            try (ResultSet row = query.executeQuery()) {
                return row.next();
            }
        }
    }

    @Override
    public ProcessingJob reconcileExpired(
            ProcessingJob expected, ProcessingJob terminal, MediaLifecycleEvent lifecycleEvent) {
        return reconcileExpired(expected, terminal, null, lifecycleEvent);
    }

    @Override
    public boolean reconcileExpiredSingleChildNoDispatch(ProcessingJob parent, ProcessingJob failed,
                                                         ProcessingJob child, MediaLifecycleEvent event) {
        if (parent.jobType() != JobType.MULTIMODAL
                || !MultimodalOperationSpec.LOCAL_DELEGATING_PROVIDER_ID.equals(parent.providerId())
                || !MultimodalOperationSpec.SOURCE_GROUNDED_OPERATION_REF.equals(parent.canonicalTargetOperationRef())
                || !Long.valueOf(1L).equals(parent.canonicalTargetOperationVersion())
                || child.status() != JobStatus.CANCELLED || !parent.tenantId().equals(child.tenantId())
                || !parent.principalId().equals(child.principalId())
                || failed.status() != JobStatus.FAILED || !event.eventType().equals("media.job.failed")
                || !"MULTIMODAL_CHILD_FAILED".equals(failed.failureCode())
                || !"NO_EFFECT_PROVEN".equals(failed.result().get("providerOutcome"))) return false;
        var stored = findMultimodalOperationSnapshot(parent.tenantId(), parent.jobId()).orElse(null);
        if (stored == null) return false;
        var spec = stored.operationSpec();
        if (!spec.operationRef().equals(parent.canonicalTargetOperationRef())
                || !spec.sourceArtifactId().equals(parent.artifactId())
                || !spec.sourceVersion().equals(parent.expectedArtifactVersion()) || spec.children().size() != 1) {
            return false;
        }
        var declared = spec.children().getFirst();
        if (!MultimodalOperationSpec.childRequestId(parent.requestId(), declared.childKey()).equals(child.requestId())
                || child.jobType() != declared.jobType() || !declared.artifactId().equals(child.artifactId())
                || !declared.artifactVersion().equals(child.expectedArtifactVersion())
                || (!declared.providerHint().isBlank() && !declared.providerHint().equals(child.providerId()))) return false;
        reconcileExpired(parent, failed, child, event);
        return true;
    }

    private ProcessingJob reconcileExpired(ProcessingJob expected, ProcessingJob terminal, ProcessingJob noDispatchChild,
                                           MediaLifecycleEvent lifecycleEvent) {
        ensureOpen();
        validateUpdate(expected, terminal);
        if (!terminal(terminal.status()) || lifecycleEvent == null
                || !expected.tenantId().equals(lifecycleEvent.tenantId())
                || !expected.jobId().equals(lifecycleEvent.aggregateId())
                || lifecycleEvent.aggregateVersion() != terminal.version()) {
            throw new IllegalArgumentException("expired-job reconciliation event does not match terminal job");
        }
        boolean validRecoveryTransition = switch (expected.status()) {
            case ACCEPTED -> terminal.status() == JobStatus.FAILED
                    || terminal.status() == JobStatus.CANCELLED
                    && hasNoDispatchCancellationRequest(expected) && confirmedCancellation(terminal);
            case RUNNING -> noDispatchChild == null ? terminal.status() == JobStatus.OUTCOME_UNKNOWN
                    : terminal.status() == JobStatus.FAILED;
            default -> false;
        };
        if (!validRecoveryTransition) {
            throw new IllegalArgumentException(
                    "expired-job recovery may only fail undispatched jobs or mark dispatched jobs unknown");
        }
        if (expected.status() == JobStatus.ACCEPTED && expected.jobType() == JobType.TRANSCODE
                && MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(expected.canonicalTargetOperationRef())
                && Long.valueOf(MediaTranscodeSubmissionSnapshot.OPERATION_VERSION)
                        .equals(expected.canonicalTargetOperationVersion())) {
            if (terminal.status() == JobStatus.FAILED) {
                return failReservedTranscode(expected, terminal, lifecycleEvent);
            }
            return commitUnmarkedTranscode(expected, terminal, lifecycleEvent, null, null, null);
        }
        ProcessingJob persistable = sanitizeForPersistence(terminal);
        long now = System.currentTimeMillis();
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement attemptLock = connection.prepareStatement(
                        "SELECT attempt_number,state,execution_kind,fencing_token,request_fingerprint,provider_id,"
                                + "transcode_reservation IS NOT NULL "
                                + "AND transcode_effect_started IS NULL AND state='DISPATCH_INTENDED' AS unmarked_transcode "
                                + "FROM media_processing_attempts "
                                + "WHERE tenant_id=? AND job_id=? "
                                + "ORDER BY attempt_number DESC LIMIT 1 FOR UPDATE")) {
                    attemptLock.setString(1, expected.tenantId());
                    attemptLock.setString(2, expected.jobId());
                    try (ResultSet row = attemptLock.executeQuery()) {
                        if (row.next()) {
                            if (row.getBoolean("unmarked_transcode")) {
                                throw new IllegalStateException("Unmarked typed transcode requires owner activation or reclaim");
                            }
                            if (expected.status() != JobStatus.RUNNING) {
                                throw new IllegalStateException("accepted Media job cannot have a provider attempt");
                            }
                            String attemptState = row.getString("state");
                            if ("SUCCEEDED".equals(attemptState) || "FAILED".equals(attemptState)
                                    || "NO_EFFECT_PROVEN".equals(attemptState)) {
                                throw new IllegalStateException("durable provider finality requires exact job reconciliation");
                            }
                            boolean noEffect = noDispatchChild != null;
                            int attemptNumber = row.getInt("attempt_number");
                            if (noDispatchChild != null) {
                                if (!"PROVIDER".equals(row.getString("execution_kind"))
                                        || !expected.providerId().equals(row.getString("provider_id"))) {
                                    throw new IllegalStateException("multimodal parent attempt provider changed");
                                }
                                verifySingleChildNoDispatch(connection, expected, noDispatchChild, attemptNumber,
                                        row.getLong("fencing_token"), row.getString("request_fingerprint"));
                            }
                            try (PreparedStatement updateAttempt = connection.prepareStatement(
                                    "UPDATE media_processing_attempts SET state=?,"
                                            + "observation_json=?,observed_at=?,updated_at=? WHERE tenant_id=? AND job_id=? "
                                            + "AND attempt_number=? AND state IN ('DISPATCH_INTENDED','DISPATCHED','OUTCOME_UNKNOWN')")) {
                                String finality = noEffect ? "NO_EFFECT_PROVEN" : "UNKNOWN";
                                updateAttempt.setString(1, noEffect ? finality : "OUTCOME_UNKNOWN");
                                updateAttempt.setString(2, json(Map.of(
                                        "finality", finality, "source", noEffect ? "owner-child-no-dispatch" : "recovery",
                                        "observedAt", now)));
                                updateAttempt.setLong(3, now);
                                updateAttempt.setLong(4, now);
                                updateAttempt.setString(5, expected.tenantId());
                                updateAttempt.setString(6, expected.jobId());
                                updateAttempt.setInt(7, attemptNumber);
                                if (updateAttempt.executeUpdate() != 1) {
                                    throw new IllegalStateException("Media attempt recovery state changed");
                                }
                            }
                        } else if (noDispatchChild != null) {
                            throw new IllegalStateException("multimodal parent attempt is unavailable");
                        }
                    }
                }
                try (PreparedStatement updateJob = connection.prepareStatement(
                        "UPDATE media_processing_jobs SET provider_id=?,status=?,started_at=?,completed_at=?,result_json=?,"
                                + "failure_code=?,version=? WHERE tenant_id=? AND job_id=? AND version=? "
                                + "AND COALESCE(expected_artifact_version,'')=? "
                                + "AND (lease_expires_at IS NULL OR lease_expires_at<=?)")) {
                    setProviderId(updateJob, 1, persistable);
                    updateJob.setString(2, persistable.status().name());
                    nullableLong(updateJob, 3, persistable.startedAt());
                    nullableLong(updateJob, 4, persistable.completedAt());
                    updateJob.setString(5, json(persistable.result()));
                    updateJob.setString(6, persistable.failureCode());
                    updateJob.setLong(7, persistable.version());
                    updateJob.setString(8, expected.tenantId());
                    updateJob.setString(9, expected.jobId());
                    updateJob.setLong(10, expected.version());
                    updateJob.setString(11, expected.expectedArtifactVersion());
                    updateJob.setLong(12, now);
                    if (updateJob.executeUpdate() != 1) throw new IllegalStateException("Media recovery job fence changed");
                }
                PostgresqlMediaLifecycleOutboxWriter.insert(
                        connection, state.mapper(), lifecycleEvent, state.lifecycleIdentifierRedactor());
                connection.commit();
                return persistable;
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("reconcile expired Media job", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open expired Media reconciliation transaction", failure);
        }
    }

    @Override
    public ProcessingJob finalizeUnmarkedTranscode(TranscodeActivation activation,
            MediaTranscodeSubmissionSnapshot snapshot, ReservationFacts reservation, ProcessingJob expected,
            ProcessingJob terminal, MediaLifecycleEvent lifecycleEvent) {
        ProcessingJob running = Objects.requireNonNull(activation, "activation").running();
        Objects.requireNonNull(snapshot, "snapshot").requireJobBinding(running);
        snapshot.requireJobBinding(expected);
        Objects.requireNonNull(reservation, "reservation");
        if (expected.status() != JobStatus.RUNNING || !sameTranscodeIdentity(running, expected)
                || !running.expectedArtifactVersion().equals(expected.expectedArtifactVersion())) {
            throw new IllegalArgumentException("unmarked transcode does not match the activated job");
        }
        if (terminal.status() == JobStatus.CANCELLED) {
            Map<?, ?> request = cancellationRequest(expected);
            Object version = request == null ? null : request.get("expectedJobVersion");
            if (expected.version() <= running.version() || !(version instanceof Integer || version instanceof Long)
                    || ((Number) version).longValue() != running.version()) {
                throw new IllegalArgumentException("unmarked cancellation does not bind the activated version");
            }
        } else if (terminal.status() != JobStatus.FAILED || !expected.equals(running)
                || expected.result().containsKey("cancellationRequest")
                || !"TRANSCODE_NOT_DISPATCHED".equals(terminal.failureCode())
                || !terminal.result().equals(Map.of("providerOutcome", "NO_EFFECT_PROVEN"))) {
            throw new IllegalArgumentException("unmarked transcode failure is not a no-dispatch outcome");
        }
        return commitUnmarkedTranscode(expected, terminal, lifecycleEvent, activation.lease(), snapshot, reservation);
    }

    @Override
    public Optional<ProcessingJob> classifyExpiredUnmarkedTranscodeNoEffect(
            ProcessingJob running, ProcessingAttempt attempt, ProcessingJob terminal, MediaLifecycleEvent event) {
        Objects.requireNonNull(running, "running");
        Objects.requireNonNull(attempt, "attempt");
        if (running.status() != JobStatus.RUNNING || running.jobType() != JobType.TRANSCODE
                || !MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(running.canonicalTargetOperationRef())
                || !Long.valueOf(MediaTranscodeSubmissionSnapshot.OPERATION_VERSION)
                        .equals(running.canonicalTargetOperationVersion())
                || !attempt.tenantId().equals(running.tenantId()) || !attempt.jobId().equals(running.jobId())
                || !attempt.requestId().equals(running.requestId())
                || !("sha256:" + attempt.requestFingerprint()).equals(running.requestFingerprint())
                || !attempt.providerId().equals(running.providerId()) || attempt.attemptNumber() != FIRST_TRANSCODE_ATTEMPT
                || attempt.executionKind() != AttemptExecutionKind.PROVIDER || attempt.finality() != AttemptFinality.UNKNOWN
                || !attempt.providerOperationId().isBlank() || !attempt.providerReceiptId().isBlank()
                || !attempt.resultDigest().isBlank() || !attempt.provenanceDigest().isBlank()) return Optional.empty();
        if (terminal.status() == JobStatus.FAILED && (!"TRANSCODE_NOT_DISPATCHED".equals(terminal.failureCode())
                || running.result().containsKey("cancellationRequest")
                || !terminal.result().equals(Map.of("providerOutcome", "NO_EFFECT_PROVEN")))) return Optional.empty();
        if (terminal.status() != JobStatus.FAILED && terminal.status() != JobStatus.CANCELLED) return Optional.empty();
        return Optional.of(commitUnmarkedTranscode(running, terminal, event, null, null, null, attempt));
    }

    private static boolean sameTranscodeIdentity(ProcessingJob original, ProcessingJob next) {
        return original.providerId().equals(next.providerId())
                && original.requestFingerprint().equals(next.requestFingerprint())
                && original.createdAt().equals(next.createdAt())
                && Objects.equals(original.startedAt(), next.startedAt());
    }

    private static boolean exactUnmarkedCancellation(ProcessingJob expected, ProcessingJob terminal) {
        if (!hasCancellationRequest(expected) || !confirmedCancellation(terminal)) return false;
        Map<?, ?> original = cancellationRequest(expected);
        if (!"CANCEL_REQUESTED".equals(original.get("state"))) return false;
        Map<Object, Object> confirmed = new java.util.LinkedHashMap<>(original);
        confirmed.put("state", "CANCELLED");
        confirmed.put("providerOutcome", "NO_DISPATCH_PROVEN");
        Map<?, ?> actual = cancellationRequest(terminal);
        if (actual.containsKey("finalizedAt")) {
            if (!(actual.get("finalizedAt") instanceof String timestamp)) return false;
            Instant.parse(timestamp);
            confirmed.put("finalizedAt", timestamp);
        }
        Map<String, Object> result = new java.util.LinkedHashMap<>(expected.result());
        result.put("cancellationRequest", confirmed);
        return result.equals(terminal.result());
    }

    /** The accepted reservation or its exact live owner can prove that no provider effect began. */
    private ProcessingJob commitUnmarkedTranscode(ProcessingJob expected, ProcessingJob terminal,
            MediaLifecycleEvent event, JobLease lease, MediaTranscodeSubmissionSnapshot snapshot,
            ReservationFacts reservation) {
        return commitUnmarkedTranscode(expected, terminal, event, lease, snapshot, reservation, null);
    }

    private ProcessingJob commitUnmarkedTranscode(ProcessingJob expected, ProcessingJob terminal,
            MediaLifecycleEvent event, JobLease lease, MediaTranscodeSubmissionSnapshot snapshot,
            ReservationFacts reservation, ProcessingAttempt expiredAttempt) {
        return commitUnmarkedTranscode(expected, terminal, event, lease, snapshot, reservation, expiredAttempt, null, null);
    }

    private ProcessingJob commitUnmarkedTranscode(ProcessingJob expected, ProcessingJob terminal,
            MediaLifecycleEvent event, JobLease lease, MediaTranscodeSubmissionSnapshot snapshot,
            ReservationFacts reservation, ProcessingAttempt expiredAttempt,
            ProcessingJob beforeCancellation, MediaLifecycleEventIntent cancellationIntent) {
        ensureOpen();
        validateUpdate(expected, terminal);
        boolean cancelled = terminal.status() == JobStatus.CANCELLED;
        if (!sameTranscodeIdentity(expected, terminal) || terminal.completedAt() == null
                || event == null || !expected.tenantId().equals(event.tenantId())
                || !expected.principalId().equals(event.principalId()) || !expected.jobId().equals(event.aggregateId())
                || event.aggregateVersion() != terminal.version()
                || !(cancelled ? "media.job.cancelled" : "media.job.failed").equals(event.eventType())
                || cancelled && !exactUnmarkedCancellation(expected, terminal)) {
            throw new IllegalArgumentException("unmarked transcode terminal identity is invalid");
        }
        ProcessingJob persistable = sanitizeForPersistence(terminal);
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                if (beforeCancellation != null) {
                    ReservedTranscodeJob original = lockReservedTranscodeJob(connection, beforeCancellation);
                    if (original.leaseOwner() != null || original.leaseExpiresAt() != null
                            || original.fence() != FIRST_TRANSCODE_RESERVATION_FENCE) {
                        throw new MediaJobStoreConflictException("reserved transcode acquired a lease");
                    }
                    ProcessingJob requested = sanitizeForPersistence(expected);
                    try (PreparedStatement update = connection.prepareStatement("""
                            UPDATE media_processing_jobs SET result_json=?, version=?
                             WHERE tenant_id=? AND job_id=? AND version=? AND status='ACCEPTED'
                               AND lease_owner IS NULL AND lease_expires_at IS NULL AND lease_token=?
                            """)) {
                        update.setString(1, json(requested.result()));
                        update.setLong(2, requested.version());
                        update.setString(3, beforeCancellation.tenantId());
                        update.setString(4, beforeCancellation.jobId());
                        update.setLong(5, beforeCancellation.version());
                        update.setLong(6, original.fence());
                        if (update.executeUpdate() != 1) throw new MediaJobStoreConflictException("reserved transcode changed");
                    }
                    PostgresqlMediaLifecycleOutboxWriter.insertIntent(connection, state.mapper(),
                            cancellationIntent.withOccurredAt(currentDatabaseTime(connection)), state.lifecycleIdentifierRedactor());
                    // JSON numeric values are normalized by the database mapper on readback.
                    // This row is already locked and was updated by this transaction.
                    expected = readLockedTranscodeJob(connection, expected.tenantId(), expected.jobId()).job();
                }
                // Lock in activation order. Never infer no effect from an expired lease or a missing receipt.
                ReservedTranscodeJob locked = lockReservedTranscodeJob(connection, expected);
                if (expiredAttempt != null) {
                    Instant dbNow = currentDatabaseTime(connection);
                    if (expected.status() != JobStatus.RUNNING || locked.fence() != expiredAttempt.fencingToken()
                            || locked.fence() <= FIRST_TRANSCODE_RESERVATION_FENCE
                            || (locked.leaseOwner() == null) != (locked.leaseExpiresAt() == null)
                            || locked.leaseOwner() != null && (locked.leaseOwner().isBlank()
                                || locked.leaseExpiresAt() > dbNow.toEpochMilli())) {
                        throw new IllegalStateException("transcode recovery lease is still live or changed");
                    }
                    decodeTranscodeSnapshot(locked.submissionSnapshot()).requireJobBinding(expected);
                } else if (lease == null) {
                    if (locked.leaseOwner() != null || locked.leaseExpiresAt() != null
                            || locked.fence() != FIRST_TRANSCODE_RESERVATION_FENCE) {
                        throw new IllegalStateException("unowned transcode reservation fence changed");
                    }
                    decodeTranscodeSnapshot(locked.submissionSnapshot()).requireJobBinding(expected);
                } else {
                    if (!lease.ownerId().equals(locked.leaseOwner()) || lease.fencingToken() != locked.fence()
                            || locked.leaseExpiresAt() == null
                            || !lease.expiresAt().equals(Instant.ofEpochMilli(locked.leaseExpiresAt()))) {
                        throw new IllegalStateException("unmarked transcode lease changed");
                    }
                    verifyTranscodeSnapshot(locked.submissionSnapshot(), expected, snapshot);
                }
                lockUnmarkedTranscodeAttempt(connection, locked, reservation, expiredAttempt != null);
                long now = currentDatabaseTime(connection).toEpochMilli();
                Map<String, Object> observation = cancelled
                        ? Map.of("finality", "NO_EFFECT_PROVEN", "source", "cancelled-unmarked-transcode",
                                "cancellationRequestId", cancellationRequest(expected).get("requestId"), "observedAt", now)
                        : Map.of("finality", "NO_EFFECT_PROVEN", "source", "failed-unmarked-transcode",
                                "failureCode", terminal.failureCode(), "observedAt", now);
                try (PreparedStatement attempt = connection.prepareStatement("""
                        UPDATE media_processing_attempts a
                           SET state='NO_EFFECT_PROVEN', observation_json=?, observed_at=?, updated_at=?
                         WHERE a.tenant_id=? AND a.job_id=? AND a.attempt_number=? AND a.fencing_token=?
                           AND a.execution_kind='PROVIDER' AND a.state='DISPATCH_INTENDED'
                           AND a.transcode_effect_started IS NULL
                           AND NOT EXISTS (SELECT 1 FROM media_processing_attempt_outputs o
                                 WHERE o.tenant_id=a.tenant_id AND o.job_id=a.job_id)
                           AND NOT EXISTS (SELECT 1 FROM media_processing_attempts b
                                 WHERE b.tenant_id=a.tenant_id AND b.job_id=a.job_id
                                   AND b.attempt_number<>a.attempt_number)
                        """)) {
                    attempt.setString(1, json(observation));
                    attempt.setLong(2, now);
                    attempt.setLong(3, now);
                    attempt.setString(4, expected.tenantId());
                    attempt.setString(5, expected.jobId());
                    attempt.setInt(6, FIRST_TRANSCODE_ATTEMPT);
                    attempt.setLong(7, locked.fence());
                    if (attempt.executeUpdate() != 1) throw new IllegalStateException("unmarked transcode proof changed");
                }
                try (PreparedStatement job = connection.prepareStatement("""
                        UPDATE media_processing_jobs
                           SET status=?, completed_at=?, result_json=?, failure_code=?, version=?,
                               lease_owner=NULL, lease_expires_at=NULL
                         WHERE tenant_id=? AND job_id=? AND version=? AND lease_token=?
                        """ + (expiredAttempt != null && locked.leaseOwner() != null
                            ? " AND lease_owner=? AND lease_expires_at=? AND ? <= clock_timestamp()"
                            : lease == null ? " AND lease_owner IS NULL AND lease_expires_at IS NULL"
                        : " AND lease_owner=? AND lease_expires_at=? AND ? > clock_timestamp()"))) {
                    job.setString(1, persistable.status().name());
                    job.setLong(2, persistable.completedAt().toEpochMilli());
                    job.setString(3, json(persistable.result()));
                    job.setString(4, persistable.failureCode());
                    job.setLong(5, persistable.version());
                    job.setString(6, expected.tenantId());
                    job.setString(7, expected.jobId());
                    job.setLong(8, expected.version());
                    job.setLong(9, locked.fence());
                    if (expiredAttempt != null && locked.leaseOwner() != null) {
                        job.setString(10, locked.leaseOwner());
                        job.setLong(11, locked.leaseExpiresAt());
                        job.setTimestamp(12, Timestamp.from(Instant.ofEpochMilli(locked.leaseExpiresAt())));
                    } else if (lease != null) {
                        job.setString(10, lease.ownerId());
                        job.setLong(11, lease.expiresAt().toEpochMilli());
                        job.setTimestamp(12, Timestamp.from(lease.expiresAt()));
                    }
                    if (job.executeUpdate() != 1) throw new IllegalStateException("unmarked transcode job fence changed");
                }
                PostgresqlMediaLifecycleOutboxWriter.insert(
                        connection, state.mapper(), event, state.lifecycleIdentifierRedactor(), FIRST_TRANSCODE_ATTEMPT);
                connection.commit();
                return persistable;
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("finalize unmarked transcode", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open unmarked transcode transaction", failure);
        }
    }

    private void verifySingleChildNoDispatch(Connection connection, ProcessingJob parent, ProcessingJob child,
            int attemptNumber, long fence, String attemptFingerprint) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT c.result_json FROM media_processing_jobs c
                  JOIN media_processing_jobs p ON p.tenant_id=c.tenant_id AND p.principal_id=c.principal_id
                 WHERE c.tenant_id=? AND c.job_id=? AND c.request_id=? AND c.request_fingerprint=?
                   AND c.version=? AND c.status='CANCELLED' AND c.lease_token=0
                   AND c.artifact_id=? AND c.expected_artifact_version=? AND c.job_type=? AND c.provider_id=?
                   AND p.job_id=? AND p.request_id=? AND p.lease_token=? AND p.status='RUNNING'
                   AND p.provider_id=? AND p.version=?
                   AND NOT EXISTS (SELECT 1 FROM media_processing_attempts a
                                    WHERE a.tenant_id=c.tenant_id AND a.job_id=c.job_id)
                   AND NOT EXISTS (SELECT 1 FROM media_processing_attempt_outputs o
                                    WHERE o.tenant_id=p.tenant_id AND o.job_id=p.job_id)
                 FOR UPDATE OF p, c
                """)) {
            query.setString(1, child.tenantId());
            query.setString(2, child.jobId());
            query.setString(3, child.requestId());
            query.setString(4, child.requestFingerprint());
            query.setLong(5, child.version());
            query.setString(6, child.artifactId());
            query.setString(7, child.expectedArtifactVersion());
            query.setString(8, child.jobType().name());
            query.setString(9, child.providerId());
            query.setString(10, parent.jobId());
            query.setString(11, parent.requestId());
            query.setLong(12, fence);
            query.setString(13, parent.providerId());
            query.setLong(14, parent.version());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next() || !(objectMap(row.getString(1))
                        .get(ChildCleanupContext.NO_DISPATCH_RESULT_KEY) instanceof Map<?, ?> proof)
                        || !"NO_DISPATCH".equals(proof.get("disposition"))
                        || !parent.jobId().equals(proof.get("parentJobId"))
                        || !parent.requestId().equals(proof.get("parentRequestId"))
                        || !attemptFingerprint.equals(proof.get("parentRequestFingerprint"))
                        || !(proof.get("parentAttemptNumber") instanceof Number number)
                        || number.longValue() != attemptNumber
                        || !(proof.get("parentFencingToken") instanceof Number token)
                        || token.longValue() != fence) {
                    throw new IllegalStateException("exact owner child no-dispatch proof is unavailable");
                }
            }
        }
    }

    @Override
    public ProcessingJob resolveExpiredAttempt(
            ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob terminal,
            ProviderAttemptObservation observation, MediaLifecycleEvent lifecycleEvent) {
        ensureOpen();
        validateUpdate(expected, terminal);
        if (expected.status() != JobStatus.RUNNING || !terminal(terminal.status())
                || terminal.status() == JobStatus.OUTCOME_UNKNOWN
                || observation == null || attempt == null || lifecycleEvent == null
                || !attempt.tenantId().equals(expected.tenantId())
                || !attempt.jobId().equals(expected.jobId())
                || !attempt.requestId().equals(expected.requestId())
                || !observation.query().equals(attempt.query())
                || !observation.providerReceiptId().equals(attempt.providerReceiptId())
                || !lifecycleEvent.tenantId().equals(expected.tenantId())
                || !lifecycleEvent.aggregateId().equals(expected.jobId())
                || lifecycleEvent.aggregateVersion() != terminal.version()) {
            throw new IllegalArgumentException("expired-attempt resolution identity does not match the running job");
        }
        boolean compatible = switch (observation.finality()) {
            case SUCCEEDED -> terminal.status() == JobStatus.COMPLETED;
            case FAILED -> terminal.status() == JobStatus.FAILED;
            case NO_EFFECT_PROVEN -> terminal.status() == JobStatus.FAILED
                    || terminal.status() == JobStatus.CANCELLED
                    && hasCancellationRequest(expected) && confirmedCancellation(terminal);
            case UNKNOWN -> false;
        };
        if (!compatible) throw new IllegalArgumentException("provider finality is incompatible with terminal job status");
        ProcessingJob persistable = sanitizeForPersistence(terminal);
        boolean completedEvent = "media.job.completed".equals(lifecycleEvent.eventType());
        boolean deferMultimodalOutputValidation = completedEvent && persistable.jobType() == JobType.MULTIMODAL;
        boolean deferVisionOutputValidation = completedEvent && persistable.jobType() == JobType.VISION;
        boolean suppressUnmappedCompletionEvent = !deferMultimodalOutputValidation
                && !deferVisionOutputValidation
                && suppressUnmappedCompletionEvent(persistable, observation, lifecycleEvent, null);
        List<MediaArtifactVersionReference> completedOutputs = completedEvent && !deferMultimodalOutputValidation
                && !deferVisionOutputValidation
                && !suppressUnmappedCompletionEvent
                ? parseCompletedOutputManifest(persistable) : List.of();
        if (completedEvent && !deferMultimodalOutputValidation && !deferVisionOutputValidation
                && !suppressUnmappedCompletionEvent) {
            validateCompletedOutputMapping(persistable, completedOutputs, false, attempt, null);
        }
        String resultJsonFromObservation = json(observation.result());
        String resultDigest = sha256(resultJsonFromObservation);
        String stateName = switch (observation.finality()) {
            case SUCCEEDED -> "SUCCEEDED";
            case FAILED -> "FAILED";
            default -> "NO_EFFECT_PROVEN";
        };
        long now = System.currentTimeMillis();
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                boolean exactMappedMultimodalOutputBinding = false;
                boolean exactVisionOperationBinding = false;
                PersistedJobOperationBinding visionBindingForFence = null;
                if (deferMultimodalOutputValidation) {
                    PersistedJobOperationBinding persistedBinding = lockPersistedJobOperationBinding(
                            connection, expected);
                    requirePersistedOperationBinding(expected, persistedBinding);
                    suppressUnmappedCompletionEvent = suppressUnmappedCompletionEvent(
                            persistable, observation, lifecycleEvent, persistedBinding);
                    if (!suppressUnmappedCompletionEvent) {
                        completedOutputs = parseCompletedOutputManifest(persistable);
                        validateCompletedOutputMapping(
                                persistable, completedOutputs, false, attempt, persistedBinding);
                        exactMappedMultimodalOutputBinding = isMappedMultimodalArtifactOutputBinding(persistedBinding);
                    }
                }
                if (deferVisionOutputValidation) {
                    PersistedJobOperationBinding persistedBinding = lockPersistedJobOperationBinding(
                            connection, expected);
                    requirePersistedOperationBinding(expected, persistedBinding);
                    visionBindingForFence = persistedBinding;
                    exactVisionOperationBinding = true;
                    suppressUnmappedCompletionEvent = suppressUnmappedCompletionEvent(
                            persistable, observation, lifecycleEvent, persistedBinding);
                    if (!suppressUnmappedCompletionEvent) {
                        completedOutputs = parseCompletedOutputManifest(persistable);
                        validateCompletedOutputMapping(
                                persistable, completedOutputs, false, attempt, persistedBinding);
                        if (isTypedInlineVisionV1(persistedBinding)) {
                            validateTypedInlineVisionValueIsNotPersisted(persistable, observation);
                        }
                    }
                }
                try (PreparedStatement updateAttempt = connection.prepareStatement(
                        "UPDATE media_processing_attempts SET state=?,result_json=?,result_digest=?,provenance_json=?,"
                                + "observation_json=?,observed_at=?,updated_at=? WHERE tenant_id=? AND job_id=? "
                                + "AND attempt_number=? AND fencing_token=? AND provider_operation_id=? AND provider_receipt_id=? "
                                + "AND request_id=? AND request_fingerprint=? "
                                + PROVIDER_OBSERVATION_ALLOWED)) {
                    updateAttempt.setString(1, stateName);
                    updateAttempt.setString(2, resultJsonFromObservation);
                    updateAttempt.setString(3, observation.result().isEmpty() ? null : resultDigest);
                    updateAttempt.setString(4, json(Map.of("providerId", attempt.providerId(),
                            "requestFingerprint", attempt.requestFingerprint(), "resultDigest", resultDigest,
                            "provenanceDigest", observation.provenanceDigest(), "source", "restart-reconciliation")));
                    updateAttempt.setString(5, json(observation));
                    updateAttempt.setLong(6, observation.observedAt().toEpochMilli());
                    updateAttempt.setLong(7, now);
                    updateAttempt.setString(8, attempt.tenantId());
                    updateAttempt.setString(9, attempt.jobId());
                    updateAttempt.setInt(10, attempt.attemptNumber());
                    updateAttempt.setLong(11, attempt.fencingToken());
                    updateAttempt.setString(12, observation.query().providerOperationId());
                    updateAttempt.setString(13, observation.providerReceiptId());
                    updateAttempt.setString(14, expected.requestId());
                    updateAttempt.setString(15, attempt.requestFingerprint());
                    if (updateAttempt.executeUpdate() != 1) throw new IllegalStateException("Media attempt finality fence changed");
                }
                if (completedEvent && !suppressUnmappedCompletionEvent) {
                    recordCompletedAttemptOutputs(
                            connection, attempt, expected.principalId(), completedOutputs, now, persistable);
                }
                try (PreparedStatement updateJob = connection.prepareStatement(
                        "UPDATE media_processing_jobs SET provider_id=?,status=?,started_at=?,completed_at=?,result_json=?,"
                                + "failure_code=?,version=? WHERE tenant_id=? AND job_id=? AND version=? AND status='RUNNING' "
                                + "AND COALESCE(expected_artifact_version,'')=? "
                                + "AND (lease_expires_at IS NULL OR lease_expires_at<=?) AND request_id=? "
                                + "AND COALESCE(NULLIF(request_fingerprint,''),submission_digest)=?"
                                + (exactMappedMultimodalOutputBinding || exactVisionOperationBinding
                                        ? " AND canonical_target_operation_ref IS NOT DISTINCT FROM ?"
                                                + " AND canonical_target_operation_version IS NOT DISTINCT FROM ?"
                                        : ""))) {
                    setProviderId(updateJob, 1, persistable);
                    updateJob.setString(2, persistable.status().name());
                    nullableLong(updateJob, 3, persistable.startedAt());
                    nullableLong(updateJob, 4, persistable.completedAt());
                    updateJob.setString(5, json(persistable.result()));
                    updateJob.setString(6, persistable.failureCode());
                    updateJob.setLong(7, persistable.version());
                    updateJob.setString(8, expected.tenantId());
                    updateJob.setString(9, expected.jobId());
                    updateJob.setLong(10, expected.version());
                    updateJob.setString(11, expected.expectedArtifactVersion());
                    updateJob.setLong(12, now);
                    updateJob.setString(13, expected.requestId());
                    updateJob.setString(14, expected.requestFingerprint());
                    if (exactMappedMultimodalOutputBinding || exactVisionOperationBinding) {
                        PersistedJobOperationBinding fencedBinding = exactVisionOperationBinding
                                ? visionBindingForFence : binding(persistable);
                        updateJob.setString(15, fencedBinding.operationRef());
                        nullableLong(updateJob, 16, fencedBinding.operationVersion());
                    }
                    if (updateJob.executeUpdate() != 1) throw new IllegalStateException("Media recovery job fence changed");
                }
                if (!suppressUnmappedCompletionEvent) {
                    PostgresqlMediaLifecycleOutboxWriter.insert(
                            connection, state.mapper(), lifecycleEvent, state.lifecycleIdentifierRedactor(),
                            attempt.attemptNumber());
                }
                connection.commit();
                return persistable;
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("resolve expired Media attempt", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open expired Media attempt resolution transaction", failure);
        }
    }

    private String attemptLeaseOwner(Connection connection, ProcessingAttempt attempt) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT lease_owner FROM media_processing_attempts WHERE tenant_id=? AND job_id=? "
                        + "AND attempt_number=? AND fencing_token=?")) {
            statement.setString(1, attempt.tenantId());
            statement.setString(2, attempt.jobId());
            statement.setInt(3, attempt.attemptNumber());
            statement.setLong(4, attempt.fencingToken());
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) throw new IllegalStateException("Media attempt is missing");
                return row.getString("lease_owner");
            }
        }
    }

    private static void validateAcceptedEventMatchesJob(ProcessingJob job, MediaLifecycleEvent event) {
        String expectedEventId = "media:media.job.accepted:" + job.jobId() + ":" + job.version();
        Map<String, Object> expectedPayload = Map.of(
                "jobId", job.jobId(),
                "operationRef", "media.operation-slice.submit-job",
                "admissionState", "ACCEPTED");
        if (job.status() != JobStatus.ACCEPTED
                || !event.eventId().equals(expectedEventId)
                || !event.eventType().equals("media.job.accepted")
                || !event.tenantId().equals(job.tenantId())
                || !event.principalId().equals(job.principalId())
                || !event.causationId().equals(job.requestId())
                || !event.aggregateType().equals("processing-job")
                || !event.aggregateId().equals(job.jobId())
                || event.aggregateVersion() != job.version()
                || !event.occurredAt().equals(job.createdAt())
                || !java.util.Set.of("INTERNAL", "CONFIDENTIAL", "RESTRICTED")
                        .contains(event.classification())
                || !event.attributes().equals(expectedPayload)) {
            throw new IllegalArgumentException(
                    "Canonical accepted event must exactly match the committed Media job identity and payload");
        }
    }

    private static void validateAcceptedEventClassification(
            Connection connection, ProcessingJob job, MediaLifecycleEvent event) throws SQLException {
        validateAcceptedEventClassification(connection, job, event, null);
    }

    private static void validateAcceptedEventClassification(Connection connection, ProcessingJob job,
            MediaLifecycleEvent event, MediaTranscodeSubmissionSnapshot transcode) throws SQLException {
        if (transcode != null && !"accepted-media-artifact".equals(transcode.inputs().sourceKind())) {
            throw new IllegalArgumentException("Typed transcode acceptance has no composition-to-artifact binding");
        }
        String sourceClassification;
        String sql = "SELECT classification,principal_id,version_id,sha256 FROM media_artifacts "
                + "WHERE tenant_id=? AND artifact_id=? FOR UPDATE";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, job.tenantId());
            statement.setString(2, job.artifactId());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new IllegalStateException(
                            "Canonical accepted event requires its retained source artifact classification");
                }
                if (transcode != null && (!job.principalId().equals(result.getString("principal_id"))
                        || !transcode.inputs().source().versionId().equals(result.getString("version_id"))
                        || (!job.expectedArtifactVersion().isBlank()
                            && !job.expectedArtifactVersion().equals("sha256:" + result.getString("sha256"))))) {
                    throw new IllegalArgumentException("Typed transcode acceptance requires the exact owned source version");
                }
                sourceClassification = result.getString("classification");
            }
        }
        if (sourceClassification == null || sourceClassification.isBlank()) {
            throw new IllegalStateException("Source artifact classification is missing for accepted event");
        }
        DataClassification source;
        try {
            source = DataClassification.valueOf(sourceClassification);
        } catch (IllegalArgumentException invalidClassification) {
            throw new IllegalStateException(
                    "Source artifact classification is unrecognized for accepted event", invalidClassification);
        }
        String requiredClassification = source.isAtLeast(DataClassification.INTERNAL)
                ? source.name() : DataClassification.INTERNAL.name();
        if (!requiredClassification.equals(event.classification())) {
            throw new IllegalArgumentException(
                    "Canonical accepted event classification must match the source artifact classification floor");
        }
    }

    private static void validateAcceptedRenderEventClassification(
            Connection connection, ProcessingJob job, MediaLifecycleEvent event,
            RenderSubmissionSnapshot snapshot) throws SQLException {
        List<RenderSourceArtifactVersionRef> sourceRefs = snapshot.sourceSnapshot().artifactVersionRefs();
        if (sourceRefs.isEmpty()) {
            throw new IllegalStateException("Canonical render accepted event requires exact source versions");
        }
        DataClassification sourceFloor = DataClassification.PUBLIC;
        String sourceSql = "SELECT version_id,classification,scan_status FROM media_artifacts "
                + "WHERE tenant_id=? AND artifact_id=? AND version_id=? FOR UPDATE";
        for (RenderSourceArtifactVersionRef source : sourceRefs) {
            if (!job.tenantId().equals(source.tenantId())) {
                throw new IllegalStateException("Canonical render accepted event contains a cross-tenant source");
            }
            try (PreparedStatement statement = connection.prepareStatement(sourceSql)) {
                statement.setString(1, job.tenantId());
                statement.setString(2, source.artifactId());
                statement.setString(3, source.versionId());
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next() || !source.versionId().equals(result.getString("version_id"))
                            || !"CLEAN".equals(result.getString("scan_status"))) {
                        throw new IllegalStateException(
                                "Canonical render accepted event requires retained exact clean source versions");
                    }
                    DataClassification classification;
                    try {
                        classification = DataClassification.valueOf(result.getString("classification"));
                    } catch (RuntimeException invalidClassification) {
                        throw new IllegalStateException(
                                "Canonical render source classification is missing or unrecognized",
                                invalidClassification);
                    }
                    if (classification.ordinal() > sourceFloor.ordinal()) sourceFloor = classification;
                    if (result.next()) {
                        throw new IllegalStateException("Canonical render source version is ambiguous");
                    }
                }
            }
        }
        DataClassification requiredFloor = sourceFloor.isAtLeast(DataClassification.INTERNAL)
                ? sourceFloor : DataClassification.INTERNAL;
        DataClassification acceptedClassification = DataClassification.valueOf(event.classification());
        if (!acceptedClassification.isAtLeast(requiredFloor)) {
            throw new IllegalArgumentException(
                    "Canonical render accepted event classification must not understate the exact source version floor");
        }
    }

    private static void validateAcceptedCreativeOperationEventClassification(
            Connection connection, ProcessingJob job, MediaLifecycleEvent event,
            CreativeOperationSubmissionSnapshot snapshot) throws SQLException {
        if (!job.tenantId().equals(snapshot.tenantId()) || !job.principalId().equals(snapshot.principalId())) {
            throw new IllegalArgumentException("Creative operation snapshot is outside its accepted job identity");
        }
        DataClassification sourceFloor = DataClassification.PUBLIC;
        String sql = "SELECT version_id,sha256,principal_id,classification,scan_status,content_type FROM media_artifacts "
                + "WHERE tenant_id=? AND artifact_id=? FOR UPDATE";
        for (var stage : snapshot.stages()) {
            for (var input : stage.inputs()) {
                if (input.artifactId().isBlank()) continue;
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setString(1, job.tenantId());
                    statement.setString(2, input.artifactId());
                    try (ResultSet result = statement.executeQuery()) {
                        if (!result.next() || !job.principalId().equals(result.getString("principal_id"))
                                || !input.versionId().equals(result.getString("version_id"))
                                || !input.sha256().equals("sha256:" + result.getString("sha256"))
                                || !input.mediaType().equalsIgnoreCase(result.getString("content_type"))
                                || !"CLEAN".equals(result.getString("scan_status"))) {
                            throw new IllegalArgumentException(
                                    "Creative operation input must be the exact clean owner artifact version");
                        }
                        DataClassification classification = DataClassification.valueOf(result.getString("classification"));
                        if (classification.ordinal() > sourceFloor.ordinal()) sourceFloor = classification;
                    }
                }
            }
        }
        String requiredClassification = sourceFloor.isAtLeast(DataClassification.INTERNAL)
                ? sourceFloor.name() : DataClassification.INTERNAL.name();
        if (!requiredClassification.equals(event.classification())) {
            throw new IllegalArgumentException("Creative accepted event classification must match exact source classification");
        }
    }

    private static List<MediaArtifactVersionReference> parseCompletedOutputManifest(ProcessingJob terminal) {
        if (!terminal.result().containsKey("outputVersionRefs")) {
            throw new IllegalArgumentException(
                    "completed Media finality requires an explicit outputVersionRefs manifest");
        }
        Object raw = terminal.result().get("outputVersionRefs");
        if (!(raw instanceof List<?> values) || values.size() > 64) {
            throw new IllegalArgumentException("completed Media outputVersionRefs must be a bounded list");
        }
        List<MediaArtifactVersionReference> references = new ArrayList<>(values.size());
        String previous = null;
        for (Object value : values) {
            if (!(value instanceof String canonical)) {
                throw new IllegalArgumentException("completed Media outputVersionRefs must contain canonical strings");
            }
            MediaArtifactVersionReference reference;
            try {
                reference = MediaArtifactVersionReference.parse(canonical);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("completed Media outputVersionRefs contains an invalid reference", invalid);
            }
            if (previous != null && previous.compareTo(canonical) >= 0) {
                throw new IllegalArgumentException(
                        "completed Media outputVersionRefs must be unique and lexically ordered");
            }
            references.add(reference);
            previous = canonical;
        }
        return List.copyOf(references);
    }

    private static void validateCompletedOutputMapping(
            ProcessingJob terminal,
            List<MediaArtifactVersionReference> outputs,
            boolean transcriptCommitReady,
            ProcessingAttempt attempt,
            PersistedJobOperationBinding persistedBinding) {
        boolean valid = switch (terminal.jobType()) {
            case TRANSCODE -> validTranscodeResult(terminal, outputs, attempt);
            case TEXT_TO_SPEECH -> outputs.size() == 1;
            case SPEECH_TO_TEXT -> outputs.isEmpty() && transcriptCommitReady;
            case VISION -> validVisionArtifactManifest(terminal, outputs, persistedBinding)
                    || validTypedInlineVisionManifest(persistedBinding, outputs);
            case MULTIMODAL -> validMultimodalArtifactManifest(terminal, outputs, persistedBinding);
            case RENDER -> false; // Local render finality has a dedicated owner path; provider completion is rejected.
        };
        if (!valid) {
            throw new IllegalArgumentException(
                    "completed Media artifact manifest does not match the source-defined operation output mapping");
        }
    }

    private static boolean validMultimodalArtifactManifest(
            ProcessingJob terminal,
            List<MediaArtifactVersionReference> outputs,
            PersistedJobOperationBinding persistedBinding) {
        if (!isMappedMultimodalArtifactOutputBinding(persistedBinding) || outputs.size() != 1
                || !Objects.equals(terminal.canonicalTargetOperationRef(), persistedBinding.operationRef())
                || !Objects.equals(terminal.canonicalTargetOperationVersion(), persistedBinding.operationVersion())) {
            return false;
        }
        MultimodalArtifactOutputPointer pointer = multimodalArtifactOutputPointer(terminal);
        if (pointer == null) return false;
        MediaArtifactVersionReference output = outputs.getFirst();
        return pointer.artifactId().equals(output.artifactId())
                && pointer.versionId().equals(output.versionId());
    }

    /**
     * Reads the closed operation-defined output pointer from the terminal result. This checks identity and
     * schema binding only; runtime finalization remains responsible for validating the stored JSON bytes.
     */
    private static MultimodalArtifactOutputPointer multimodalArtifactOutputPointer(ProcessingJob terminal) {
        Object rawOutputs = terminal.result().get("outputs");
        if (!(rawOutputs instanceof List<?> outputs) || outputs.size() != 1
                || !(outputs.getFirst() instanceof Map<?, ?> output)
                || !output.keySet().equals(Set.of("artifactType", "payload"))
                || !MULTIMODAL_RESULT_ARTIFACT_TYPE.equals(output.get("artifactType"))
                || !(output.get("payload") instanceof Map<?, ?> payload)) {
            return null;
        }
        Set<String> required = Set.of("artifactId", "versionId", "contentSchemaRef");
        Set<String> allowed = Set.of("artifactId", "versionId", "contentSchemaRef", "sourceRef",
                "declaredMediaType", "declaredByteLength");
        if (!payload.keySet().containsAll(required)
                || payload.keySet().stream().anyMatch(key -> !(key instanceof String text) || !allowed.contains(text))
                || !MULTIMODAL_RESULT_CONTENT_SCHEMA_REF.equals(payload.get("contentSchemaRef"))) {
            return null;
        }
        if (!(payload.get("artifactId") instanceof String artifactId)
                || !(payload.get("versionId") instanceof String versionId)) {
            return null;
        }
        try {
            new MediaArtifactVersionReference(artifactId, versionId);
        } catch (IllegalArgumentException invalidReference) {
            return null;
        }
        Object rawMediaType = payload.get("declaredMediaType");
        if (rawMediaType != null && !MULTIMODAL_RESULT_MEDIA_TYPE.equals(rawMediaType)) return null;
        Long declaredByteLength = null;
        Object rawByteLength = payload.get("declaredByteLength");
        if (rawByteLength != null) {
            if (!(rawByteLength instanceof Number number)) return null;
            long exactByteLength;
            try {
                exactByteLength = new BigDecimal(number.toString()).longValueExact();
            } catch (NumberFormatException | ArithmeticException invalidByteLength) {
                return null;
            }
            if (exactByteLength < 1 || exactByteLength > MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES) {
                return null;
            }
            declaredByteLength = exactByteLength;
        }
        Object rawSourceRef = payload.get("sourceRef");
        if (rawSourceRef != null && (!(rawSourceRef instanceof String sourceRef)
                || sourceRef.isBlank() || sourceRef.length() > 384)) {
            return null;
        }
        return new MultimodalArtifactOutputPointer(artifactId, versionId, declaredByteLength);
    }

    private record MultimodalArtifactOutputPointer(String artifactId, String versionId, Long declaredByteLength) { }

    private static boolean isMappedMultimodalArtifactOutputBinding(PersistedJobOperationBinding binding) {
        return binding != null && binding.jobType() == JobType.MULTIMODAL
                && Long.valueOf(1L).equals(binding.operationVersion())
                && MULTIMODAL_V1_MAPPED_OUTPUT_OPERATION_REFS.contains(binding.operationRef());
    }

    private static boolean validVisionArtifactManifest(
            ProcessingJob terminal, List<MediaArtifactVersionReference> outputs,
            PersistedJobOperationBinding persistedBinding) {
        return isVisionArtifactOutputBinding(persistedBinding)
                && Objects.equals(terminal.canonicalTargetOperationRef(), persistedBinding.operationRef())
                && Objects.equals(terminal.canonicalTargetOperationVersion(), persistedBinding.operationVersion())
                && outputs.size() == 1;
    }

    private static boolean isVisionArtifactOutputBinding(PersistedJobOperationBinding binding) {
        return binding != null && binding.jobType() == JobType.VISION
                && Long.valueOf(1L).equals(binding.operationVersion())
                && VISION_V1_ARTIFACT_OUTPUT_OPERATION_REFS.contains(binding.operationRef());
    }

    private static boolean isMappedVisionOutputBinding(PersistedJobOperationBinding binding) {
        return binding != null && binding.jobType() == JobType.VISION
                && Long.valueOf(1L).equals(binding.operationVersion())
                && VISION_V1_MAPPED_OUTPUT_OPERATION_REFS.contains(binding.operationRef());
    }

    private static PersistedJobOperationBinding binding(ProcessingJob job) {
        return new PersistedJobOperationBinding(
                job.jobType(), job.canonicalTargetOperationRef(), job.canonicalTargetOperationVersion());
    }

    private static PersistedJobOperationBinding lockPersistedJobOperationBinding(
            Connection connection, ProcessingJob expected) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT job_type,canonical_target_operation_ref,canonical_target_operation_version "
                        + "FROM media_processing_jobs WHERE tenant_id=? AND job_id=? FOR UPDATE")) {
            statement.setString(1, expected.tenantId());
            statement.setString(2, expected.jobId());
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) {
                    throw new IllegalStateException("Media job disappeared while resolving its persisted operation binding");
                }
                long version = row.getLong("canonical_target_operation_version");
                Long operationVersion = row.wasNull() ? null : version;
                return new PersistedJobOperationBinding(
                        JobType.valueOf(row.getString("job_type")),
                        row.getString("canonical_target_operation_ref"), operationVersion);
            }
        }
    }

    private static void requirePersistedOperationBinding(
            ProcessingJob expected, PersistedJobOperationBinding persistedBinding) {
        if (persistedBinding.jobType() != expected.jobType()
                || !java.util.Objects.equals(
                        persistedBinding.operationRef(), expected.canonicalTargetOperationRef())
                || !java.util.Objects.equals(
                        persistedBinding.operationVersion(), expected.canonicalTargetOperationVersion())) {
            throw new IllegalStateException("Media job persisted operation binding changed before finalization");
        }
    }

    /**
     * The local typed-inline VISION mappings cover all 20 PDP-1 v1 inline operations: their results are
     * nonpersistent and create no MediaArtifact output. Keep this keyed to the exact job binding; the locally
     * supported artifact-backed operations are validated by validVisionArtifactManifest instead.
     */
    private static boolean validTypedInlineVisionManifest(
            PersistedJobOperationBinding persistedBinding, List<MediaArtifactVersionReference> outputs) {
        return isTypedInlineVisionV1(persistedBinding) && outputs.isEmpty();
    }

    private static boolean isTypedInlineVisionV1(PersistedJobOperationBinding binding) {
        return binding != null && binding.jobType() == JobType.VISION
                && Long.valueOf(1L).equals(binding.operationVersion())
                && VISION_V1_TYPED_INLINE_EMPTY_OUTPUT_OPERATION_REFS.contains(
                        binding.operationRef());
    }

    private static void validateTypedInlineVisionValueIsNotPersisted(
            ProcessingJob terminal, ProviderAttemptObservation observation) {
        if (!terminal.result().keySet().equals(Set.of("outputVersionRefs"))
                || !observation.result().isEmpty()) {
            throw new IllegalArgumentException(
                    "typed-inline Vision result values are nonpersistent; only the empty output manifest may be stored");
        }
    }

    private static boolean validTranscodeResult(
            ProcessingJob terminal, List<MediaArtifactVersionReference> outputs, ProcessingAttempt attempt) {
        if (attempt == null) return false;
        Map<String, Object> terminalResult = terminal.result();
        Object raw = terminalResult.get("transcodeResult");
        if (!(raw instanceof Map<?, ?> transcode)
                || !transcode.keySet().equals(java.util.Set.of("operationRef", "artifactType", "result"))
                || !"media.deliver.transcode".equals(transcode.get("operationRef"))) {
            return false;
        }
        Object rawResult = transcode.get("result");
        if (!(rawResult instanceof Map<?, ?> result)) {
            return false;
        }
        if ("DELIVERY_PACKAGE".equals(transcode.get("artifactType"))) {
            return outputs.size() == 1
                    && result.keySet().equals(java.util.Set.of("kind", "artifactVersionRef"))
                    && "DELIVERY_PACKAGE".equals(result.get("kind"))
                    && outputs.getFirst().canonicalRef().equals(result.get("artifactVersionRef"));
        }
        if ("EXPLICIT_DELIVERY_OUTCOME".equals(transcode.get("artifactType"))) {
            String attemptId = com.ghatana.media.runtime.MediaAttemptId.fromPersistedKey(
                    attempt.tenantId(), attempt.jobId(), attempt.attemptNumber());
            return outputs.isEmpty()
                    && result.keySet().equals(java.util.Set.of("kind", "reference", "disposition"))
                    && "EXPLICIT_DELIVERY_OUTCOME".equals(result.get("kind"))
                    && ("media-transcode-no-package:v1:" + attemptId).equals(result.get("reference"))
                    && "NO_RECONSTRUCTION_OR_INFERENCE".equals(result.get("disposition"));
        }
        return false;
    }

    private static boolean providerSuccessFinalizationFailure(String failureCode) {
        return java.util.Set.of("RESULT_GOVERNANCE_FAILED", "TTS_OUTPUT_REGISTRATION_FAILED",
                "DELIVERY_PACKAGE_REGISTRATION_FAILED").contains(failureCode);
    }

    /**
     * A successful provider outcome remains core job truth when its operation has no source-bound artifact output
     * mapping. In that case persist the attempt/job finality but suppress the completed native event. Operations with
     * a defined mapping must supply a complete manifest; their missing manifest is rejected by the required parser.
     * Never turn an absent manifest into an explicit empty output set.
     */
    private static boolean suppressUnmappedCompletionEvent(
            ProcessingJob terminal, ProviderAttemptObservation observation, MediaLifecycleEvent lifecycleEvent,
            PersistedJobOperationBinding persistedBinding) {
        boolean hasMappedOutput = persistedBinding == null
                ? hasMappedTerminalOutputOperation(terminal)
                : isMappedMultimodalArtifactOutputBinding(persistedBinding)
                        || isMappedVisionOutputBinding(persistedBinding);
        return "media.job.completed".equals(lifecycleEvent.eventType())
                && terminal.status() == JobStatus.COMPLETED
                && observation.finality() == AttemptFinality.SUCCEEDED
                && (terminal.jobType() == JobType.VISION || terminal.jobType() == JobType.MULTIMODAL)
                && !hasMappedOutput
                && !terminal.result().containsKey("outputVersionRefs");
    }

    private static boolean hasMappedTerminalOutputOperation(ProcessingJob terminal) {
        Long operationVersion = terminal.canonicalTargetOperationVersion();
        if (operationVersion == null || operationVersion != 1L) return false;
        return mappedTerminalOutputOperationRefs(terminal.jobType())
                .contains(terminal.canonicalTargetOperationRef());
    }

    /** Exact v1 operation refs currently bound to terminal-output mappings in PDP-1. */
    static Set<String> mappedTerminalOutputOperationRefs(JobType jobType) {
        return switch (jobType) {
            case VISION -> VISION_V1_MAPPED_OUTPUT_OPERATION_REFS;
            case MULTIMODAL -> MULTIMODAL_V1_MAPPED_OUTPUT_OPERATION_REFS;
            default -> Set.of();
        };
    }

    /** Exact PDP-1 typed-inline VISION refs implemented by the local empty-manifest persistence boundary. */
    static Set<String> locallyImplementedTypedInlineVisionOutputOperationRefs() {
        return VISION_V1_TYPED_INLINE_EMPTY_OUTPUT_OPERATION_REFS;
    }

    /** Exact PDP-1 artifact-backed VISION refs implemented by the local output boundary. */
    static Set<String> locallyImplementedVisionArtifactOutputOperationRefs() {
        return VISION_V1_ARTIFACT_OUTPUT_OPERATION_REFS;
    }

    /** An output whose upload session and artifact were verified and locked in this transaction. */
    private record VerifiedAttemptOutput(MediaArtifactVersionReference artifactVersionRef, String contentDigest) {
        private VerifiedAttemptOutput {
            Objects.requireNonNull(artifactVersionRef, "artifactVersionRef");
            if (contentDigest == null || !contentDigest.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("verified attempt output digest must be lowercase SHA-256");
            }
        }
    }

    private record RecorderArtifactRegistrationPolicy(DataClassification classification, Instant maximumExpiresAt) {
        private RecorderArtifactRegistrationPolicy {
            Objects.requireNonNull(classification, "classification");
            Objects.requireNonNull(maximumExpiresAt, "maximumExpiresAt");
        }
    }

    /**
     * Registers the single playable output and optional caption companion only after all of their upload sessions
     * and artifact rows have been verified and locked in the same transaction. The attempt output marker is
     * flipped once after the exact one-or-two row set is complete.
     */
    private static void recordVerifiedRecorderRenderAttemptOutputs(
            Connection connection, ProcessingAttempt attempt, List<VerifiedAttemptOutput> outputs,
            long createdAt) throws SQLException {
        List<VerifiedAttemptOutput> exactOutputs = List.copyOf(Objects.requireNonNull(outputs, "outputs"));
        if (exactOutputs.isEmpty() || exactOutputs.size() > 2
                || exactOutputs.stream().map(output -> output.artifactVersionRef()).distinct().count()
                        != exactOutputs.size()) {
            throw new IllegalArgumentException("recorder finalization requires one playable output and at most one companion");
        }
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO media_processing_attempt_outputs "
                        + "(tenant_id,job_id,attempt_number,artifact_id,artifact_sha256,artifact_version_id,created_at) "
                        + "VALUES (?,?,?,?,?,?,?)")) {
            for (VerifiedAttemptOutput output : exactOutputs) {
                insert.setString(1, attempt.tenantId());
                insert.setString(2, attempt.jobId());
                insert.setInt(3, attempt.attemptNumber());
                insert.setString(4, output.artifactVersionRef().artifactId());
                insert.setString(5, output.contentDigest());
                insert.setString(6, output.artifactVersionRef().versionId());
                insert.setLong(7, createdAt);
                insert.addBatch();
            }
            int[] insertCounts = insert.executeBatch();
            if (insertCounts.length != exactOutputs.size()
                    || java.util.Arrays.stream(insertCounts).anyMatch(count -> count != 1
                            && count != java.sql.Statement.SUCCESS_NO_INFO)) {
                throw new SQLException("recorder attempt output set was not durably recorded exactly once");
            }
        }
        markAttemptOutputsRecorded(connection, attempt);
    }

    private static void recordCompletedAttemptOutputs(
            Connection connection, ProcessingAttempt attempt, String expectedPrincipalId,
            List<MediaArtifactVersionReference> outputs, long createdAt, ProcessingJob terminal) throws SQLException {
        String principalId;
        try (PreparedStatement job = connection.prepareStatement(
                "SELECT principal_id FROM media_processing_jobs WHERE tenant_id=? AND job_id=?")) {
            job.setString(1, attempt.tenantId());
            job.setString(2, attempt.jobId());
            try (ResultSet row = job.executeQuery()) {
                if (!row.next()) throw new SQLException("completed Media output manifest has no persisted job");
                principalId = row.getString("principal_id");
            }
        }
        if (!expectedPrincipalId.equals(principalId)) {
            throw new SQLException("completed Media output manifest principal does not match the persisted job");
        }

        for (MediaArtifactVersionReference output : outputs) {
            String persistedVersionId;
            String persistedSha256;
            String contentType;
            long sizeBytes;
            try (PreparedStatement artifact = connection.prepareStatement(
                    "SELECT version_id,sha256,content_type,size_bytes FROM media_artifacts WHERE tenant_id=? AND artifact_id=? "
                            + "AND principal_id=? AND expires_at>? AND scan_status='CLEAN' FOR UPDATE")) {
                artifact.setString(1, attempt.tenantId());
                artifact.setString(2, output.artifactId());
                artifact.setString(3, principalId);
                artifact.setLong(4, createdAt);
                try (ResultSet row = artifact.executeQuery()) {
                    if (!row.next()) {
                        throw new SQLException(
                                "completed Media output artifact is absent, expired, unclean, or has a different tenant/principal");
                    }
                    persistedVersionId = row.getString("version_id");
                    persistedSha256 = row.getString("sha256");
                    contentType = row.getString("content_type");
                    sizeBytes = row.getLong("size_bytes");
                }
            }
            if (persistedVersionId == null || !persistedVersionId.equals(output.versionId())
                    || persistedSha256 == null || !persistedSha256.matches("[0-9a-f]{64}")) {
                throw new SQLException("completed Media output artifact version does not match committed artifact state");
            }
            if (isSceneTextObservationCreateOutputBinding(binding(terminal))
                    && (!SCENE_TEXT_OBSERVATION_MEDIA_TYPE.equals(contentType)
                            || sizeBytes < 1 || sizeBytes > SCENE_TEXT_OBSERVATION_MAX_BYTES)) {
                throw new SQLException(
                        "scene-text observation output must match its source-defined media type and byte bound");
            }
            if (isMappedMultimodalArtifactOutputBinding(binding(terminal))) {
                MultimodalArtifactOutputPointer pointer = multimodalArtifactOutputPointer(terminal);
                if (pointer == null || !pointer.artifactId().equals(output.artifactId())
                        || !pointer.versionId().equals(output.versionId())
                        || !MULTIMODAL_RESULT_MEDIA_TYPE.equals(contentType)
                        || sizeBytes < 1 || sizeBytes > MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES
                        || (pointer.declaredByteLength() != null && pointer.declaredByteLength() != sizeBytes)) {
                    throw new SQLException(
                            "multimodal output must match its typed JSON artifact pointer and exact version");
                }
            }
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO media_processing_attempt_outputs "
                            + "(tenant_id,job_id,attempt_number,artifact_id,artifact_sha256,artifact_version_id,created_at) "
                            + "VALUES (?,?,?,?,?,?,?)")) {
                insert.setString(1, attempt.tenantId());
                insert.setString(2, attempt.jobId());
                insert.setInt(3, attempt.attemptNumber());
                insert.setString(4, output.artifactId());
                insert.setString(5, persistedSha256);
                insert.setString(6, persistedVersionId);
                insert.setLong(7, createdAt);
                insert.executeUpdate();
            }
        }
        markAttemptOutputsRecorded(connection, attempt);
    }

    private static void markAttemptOutputsRecorded(Connection connection, ProcessingAttempt attempt)
            throws SQLException {
        try (PreparedStatement marker = connection.prepareStatement(
                "UPDATE media_processing_attempts SET outputs_recorded=TRUE WHERE tenant_id=? AND job_id=? "
                        + "AND attempt_number=? AND state='SUCCEEDED' AND outputs_recorded=FALSE")) {
            marker.setString(1, attempt.tenantId());
            marker.setString(2, attempt.jobId());
            marker.setInt(3, attempt.attemptNumber());
            if (marker.executeUpdate() != 1) {
                throw new SQLException("completed Media attempt output manifest could not be marked authoritative");
            }
        }
    }

    private static boolean isSceneTextObservationCreateOutputBinding(PersistedJobOperationBinding binding) {
        return binding != null && binding.jobType() == JobType.VISION
                && Long.valueOf(1L).equals(binding.operationVersion())
                && SCENE_TEXT_OBSERVATION_CREATE_V1.equals(binding.operationRef());
    }

    private RecorderRenderResult recorderRenderResult(
            ProcessingJob job, ProcessingAttempt attempt, RenderSubmissionSnapshot snapshot,
            FinalizationEvidence evidence, long terminalVersion) {
        List<CompanionArtifactResult> companionResults = evidence.companionArtifacts().stream()
                .map(companion -> new CompanionArtifactResult(
                        companion.verifiedCompanion(), companion.artifactVersionRef(), companion.contentDigest(),
                        new CompanionRegistrationReceiptRef(
                                "media_processing_attempt_outputs", job.tenantId(), job.jobId(),
                                attempt.attemptNumber(), companion.verifiedCompanion().kind(),
                                companion.verifiedCompanion().expectedOutputSlotRef(), companion.artifactVersionRef()),
                        companion.uploadReceiptIdentity()))
                .toList();
        return new RecorderRenderResult(
                MediaRecorderRenderContracts.RECORDER_RENDER_RESULT_VERSION,
                job.requestId(), job.requestFingerprint(), job.jobId(),
                new JobRevisionRef(job.tenantId(), job.jobId(), terminalVersion),
                snapshot.sourceSnapshot().snapshotId(), snapshot.sourceSnapshot().snapshotDigest(),
                snapshot.sourceSnapshot().artifactVersionRefs(),
                new PlanIdentityRef(snapshot.resolvedPlan().tenantId(), snapshot.resolvedPlan().planId()),
                snapshot.resolvedPlan(), snapshot.renderProfile().profileRef(), snapshot.renderProfile(),
                snapshot.outputSlotId(), evidence.artifactVersionRef(), evidence.contentDigest(),
                new RegistrationReceiptRef("media_processing_attempt_outputs", job.tenantId(), job.jobId(),
                        attempt.attemptNumber(), evidence.artifactVersionRef()),
                evidence.uploadReceiptIdentity(),
                evidence.decoderProbeEvidence().evidenceRef(), evidence.currentRightsReadback().purposeBinding(),
                evidence.currentRightsReadback().sourceRightsDecisionRefs(),
                new ResultAuthorityRef("media_processing_jobs", job.tenantId(), job.jobId(), terminalVersion,
                        attempt.attemptNumber(), attempt.fencingToken()),
                companionResults);
    }

    private static boolean sameRenderFinalization(RecorderRenderResult prior, FinalizationEvidence evidence) {
        return prior.artifactVersionRef().equals(evidence.artifactVersionRef())
                && prior.contentDigest().equals(evidence.contentDigest())
                && prior.uploadReceiptIdentity().equals(evidence.uploadReceiptIdentity())
                && prior.decoderProbeEvidenceRef().equals(evidence.decoderProbeEvidence().evidenceRef())
                && prior.companionArtifacts().stream().map(companion -> List.of(
                                companion.verifiedCompanion(), companion.artifactVersionRef(), companion.contentDigest(),
                                companion.uploadReceiptIdentity()))
                        .toList()
                        .equals(evidence.companionArtifacts().stream().map(companion -> List.of(
                                companion.verifiedCompanion(), companion.artifactVersionRef(), companion.contentDigest(),
                                companion.uploadReceiptIdentity())).toList())
                && prior.purposeBinding().equals(evidence.currentRightsReadback().purposeBinding())
                && prior.sourceRightsDecisionRefs().equals(
                        evidence.currentRightsReadback().sourceRightsDecisionRefs());
    }

    private RecorderRenderFinalizationFence verifyRecorderRenderFinalizationFence(
            Connection connection, ProcessingJob expected, ProcessingAttempt attempt, JobLease lease,
            RenderSubmissionSnapshot expectedSnapshot) throws SQLException {
        long leaseExpiresAt;
        long acceptedAtMillis;
        RenderSubmissionSnapshot persistedSnapshot;
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT request_id,principal_id,job_type,status,version,created_at,lease_owner,lease_token,lease_expires_at,"
                        + "COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                        + "canonical_target_operation_ref,canonical_target_operation_version,render_submission_snapshot "
                        + "FROM media_processing_jobs WHERE tenant_id=? AND job_id=? FOR UPDATE")) {
            query.setString(1, expected.tenantId());
            query.setString(2, expected.jobId());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) {
                    throw new IllegalStateException("recorder render job finality fence changed");
                }
                acceptedAtMillis = row.getLong("created_at");
                leaseExpiresAt = row.getLong("lease_expires_at");
                if (!expected.requestId().equals(row.getString("request_id"))
                        || !expected.principalId().equals(row.getString("principal_id"))
                        || !"RENDER".equals(row.getString("job_type"))
                        || !"RUNNING".equals(row.getString("status"))
                        || row.getLong("version") != expected.version()
                        || acceptedAtMillis != Objects.requireNonNull(expected.createdAt(), "expected.createdAt")
                                .toEpochMilli()
                        || !lease.ownerId().equals(row.getString("lease_owner"))
                        || lease.fencingToken() != row.getLong("lease_token")
                        || leaseExpiresAt <= System.currentTimeMillis()
                        || !attempt.requestFingerprint().equals(row.getString("job_fingerprint"))
                        || !RenderSubmissionSnapshot.OPERATION_REF.equals(
                                row.getString("canonical_target_operation_ref"))
                        || row.getLong("canonical_target_operation_version") != 1L) {
                    throw new IllegalStateException("recorder render job finality fence changed");
                }
                persistedSnapshot = decodeRenderSubmissionSnapshot(
                        row.getString("render_submission_snapshot"));
                if (!expectedSnapshot.equals(persistedSnapshot)) {
                    throw new IllegalStateException("recorder render accepted snapshot changed before finalization");
                }
            }
        }
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT request_id,request_fingerprint,lease_owner,fencing_token,state,execution_kind,output_slot_id,"
                        + "provider_operation_id,provider_receipt_id FROM media_processing_attempts "
                        + "WHERE tenant_id=? AND job_id=? AND attempt_number=? FOR UPDATE")) {
            query.setString(1, attempt.tenantId());
            query.setString(2, attempt.jobId());
            query.setInt(3, attempt.attemptNumber());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next() || !attempt.requestId().equals(row.getString("request_id"))
                        || !attempt.requestFingerprint().equals(row.getString("request_fingerprint"))
                        || !lease.ownerId().equals(row.getString("lease_owner"))
                        || lease.fencingToken() != row.getLong("fencing_token")
                        || !AttemptExecutionKind.LOCAL_RENDER.name().equals(row.getString("execution_kind"))
                        || !attempt.outputSlotId().equals(row.getString("output_slot_id"))
                        || row.getString("provider_operation_id") != null
                        || row.getString("provider_receipt_id") != null
                        || !("DISPATCH_INTENDED".equals(row.getString("state"))
                                || "DISPATCHED".equals(row.getString("state"))
                                || "OUTCOME_UNKNOWN".equals(row.getString("state")))) {
                    throw new IllegalStateException("recorder render attempt identity or finality fence changed");
                }
            }
        }
        RecorderRenderDeadline renderDeadline = databaseDeadline(connection, acceptedAtMillis, persistedSnapshot);
        return new RecorderRenderFinalizationFence(
                Instant.ofEpochMilli(leaseExpiresAt), renderDeadline.absoluteDeadline(),
                renderDeadline.databaseDeadline());
    }

    private RecorderRenderFinalizationFence verifyUnknownRecorderRenderReconciliationFence(
            Connection connection, ProcessingJob expectedUnknown, ProcessingAttempt originalAttempt,
            JobLease reconciliationLease, RenderSubmissionSnapshot expectedSnapshot) throws SQLException {
        long now = System.currentTimeMillis();
        long leaseExpiresAt;
        long acceptedAtMillis;
        RenderSubmissionSnapshot persistedSnapshot;
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT request_id,principal_id,job_type,status,version,created_at,lease_owner,lease_token,lease_expires_at,"
                        + "COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                        + "canonical_target_operation_ref,canonical_target_operation_version,render_submission_snapshot "
                        + "FROM media_processing_jobs WHERE tenant_id=? AND job_id=? FOR UPDATE")) {
            query.setString(1, expectedUnknown.tenantId());
            query.setString(2, expectedUnknown.jobId());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) throw new IllegalStateException("UNKNOWN recorder render reconciliation job disappeared");
                acceptedAtMillis = row.getLong("created_at");
                leaseExpiresAt = row.getLong("lease_expires_at");
                if (!expectedUnknown.requestId().equals(row.getString("request_id"))
                        || !expectedUnknown.principalId().equals(row.getString("principal_id"))
                        || !"RENDER".equals(row.getString("job_type"))
                        || !"OUTCOME_UNKNOWN".equals(row.getString("status"))
                        || row.getLong("version") != expectedUnknown.version()
                        || acceptedAtMillis != Objects.requireNonNull(
                                expectedUnknown.createdAt(), "expectedUnknown.createdAt").toEpochMilli()
                        || !expectedUnknown.requestFingerprint().equals(row.getString("job_fingerprint"))
                        || !reconciliationLease.ownerId().equals(row.getString("lease_owner"))
                        || reconciliationLease.fencingToken() != row.getLong("lease_token")
                        || reconciliationLease.fencingToken() <= originalAttempt.fencingToken()
                        || leaseExpiresAt <= now
                        || !RenderSubmissionSnapshot.OPERATION_REF.equals(
                                row.getString("canonical_target_operation_ref"))
                        || row.getLong("canonical_target_operation_version") != 1L) {
                    throw new IllegalStateException("UNKNOWN recorder render reconciliation lease fence changed");
                }
                persistedSnapshot = decodeRenderSubmissionSnapshot(
                        row.getString("render_submission_snapshot"));
                if (!expectedSnapshot.equals(persistedSnapshot)) {
                    throw new IllegalStateException("UNKNOWN recorder render accepted snapshot changed before reconciliation");
                }
            }
        }
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT request_id,request_fingerprint,fencing_token,state,execution_kind,output_slot_id,"
                        + "provider_operation_id,provider_receipt_id,outputs_recorded FROM media_processing_attempts "
                        + "WHERE tenant_id=? AND job_id=? AND attempt_number=? FOR UPDATE")) {
            query.setString(1, originalAttempt.tenantId());
            query.setString(2, originalAttempt.jobId());
            query.setInt(3, originalAttempt.attemptNumber());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next() || !originalAttempt.requestId().equals(row.getString("request_id"))
                        || !originalAttempt.requestFingerprint().equals(row.getString("request_fingerprint"))
                        || originalAttempt.fencingToken() != row.getLong("fencing_token")
                        || !AttemptExecutionKind.LOCAL_RENDER.name().equals(row.getString("execution_kind"))
                        || !expectedSnapshot.outputSlotId().equals(row.getString("output_slot_id"))
                        || row.getString("provider_operation_id") != null
                        || row.getString("provider_receipt_id") != null
                        || !("DISPATCH_INTENDED".equals(row.getString("state"))
                                || "DISPATCHED".equals(row.getString("state"))
                                || "OUTCOME_UNKNOWN".equals(row.getString("state")))
                        || row.getBoolean("outputs_recorded")) {
                    throw new IllegalStateException("original recorder render attempt changed before reconciliation");
                }
            }
        }
        RecorderRenderDeadline renderDeadline = databaseDeadline(connection, acceptedAtMillis, persistedSnapshot);
        return new RecorderRenderFinalizationFence(
                Instant.ofEpochMilli(leaseExpiresAt), renderDeadline.absoluteDeadline(),
                renderDeadline.databaseDeadline());
    }

    /**
     * Joins the persisted upload session to the exact render attempt and output artifact. The upload request
     * fingerprint is recomputed from persisted canonical fields; evidence-supplied values are only compared
     * against that recomputation. Finalization locks both rows, while readback uses its repeatable-read snapshot.
     */
    private Instant verifyRecorderRenderUploadReceipt(
            Connection connection, String tenantId, String principalId, String jobId,
            String requestId, String requestFingerprint, int attemptNumber, long fencingToken,
            String outputSlotId, MediaArtifactVersionReference output, String contentDigest,
            UploadReceiptIdentity receipt, Instant now, boolean lockRows) throws SQLException {
        return verifyRecorderRenderUploadReceipt(connection, tenantId, principalId, jobId, requestId,
                requestFingerprint, attemptNumber, fencingToken, outputSlotId, output, contentDigest,
                receipt, now, lockRows, null, null, null);
    }

    private Instant verifyRecorderRenderUploadReceipt(
            Connection connection, String tenantId, String principalId, String jobId,
            String requestId, String requestFingerprint, int attemptNumber, long fencingToken,
            String outputSlotId, MediaArtifactVersionReference output, String contentDigest,
            UploadReceiptIdentity receipt, Instant now, boolean lockRows,
            Instant probeObservedAt) throws SQLException {
        String expectedIdempotencyKey = MediaRecorderRenderContracts.renderOutputUploadIdempotencyKey(
                tenantId, jobId, requestId, requestFingerprint, attemptNumber, fencingToken, outputSlotId);
        return verifyRecorderRenderUploadReceiptByIdempotencyKey(
                connection, tenantId, principalId, jobId, requestId, requestFingerprint, attemptNumber,
                fencingToken, outputSlotId, output, contentDigest, receipt, expectedIdempotencyKey,
                null, null, null, now, lockRows, probeObservedAt, null, null);
    }

    private Instant verifyRecorderRenderUploadReceipt(
            Connection connection, String tenantId, String principalId, String jobId,
            String requestId, String requestFingerprint, int attemptNumber, long fencingToken,
            String outputSlotId, MediaArtifactVersionReference output, String contentDigest,
            UploadReceiptIdentity receipt, Instant now, boolean lockRows,
            Instant probeObservedAt, String expectedClassification, Instant maximumExpiresAt) throws SQLException {
        String expectedIdempotencyKey = MediaRecorderRenderContracts.renderOutputUploadIdempotencyKey(
                tenantId, jobId, requestId, requestFingerprint, attemptNumber, fencingToken, outputSlotId);
        return verifyRecorderRenderUploadReceiptByIdempotencyKey(
                connection, tenantId, principalId, jobId, requestId, requestFingerprint, attemptNumber,
                fencingToken, outputSlotId, output, contentDigest, receipt, expectedIdempotencyKey,
                null, null, null, now, lockRows, probeObservedAt, expectedClassification, maximumExpiresAt);
    }

    private Instant verifyJ18PlayableUploadReceipt(
            Connection connection, String tenantId, String principalId, String jobId,
            String requestId, String requestFingerprint, int attemptNumber, long fencingToken,
            String outputSlotId, MediaArtifactVersionReference output, String contentDigest,
            UploadReceiptIdentity receipt, Instant now, boolean lockRows, Instant probeObservedAt,
            String expectedClassification, Instant maximumExpiresAt) throws SQLException {
        String expectedIdempotencyKey = MediaRecorderRenderContracts.renderOutputUploadIdempotencyKey(
                tenantId, jobId, requestId, requestFingerprint, attemptNumber, fencingToken, outputSlotId);
        return verifyRecorderRenderUploadReceiptByIdempotencyKey(
                connection, tenantId, principalId, jobId, requestId, requestFingerprint, attemptNumber,
                fencingToken, outputSlotId, output, contentDigest, receipt, expectedIdempotencyKey,
                null, "video/mp4", null, now, lockRows, probeObservedAt,
                expectedClassification, maximumExpiresAt);
    }

    private Instant verifyRecorderRenderUploadReceiptByIdempotencyKey(
            Connection connection, String tenantId, String principalId, String jobId,
            String requestId, String requestFingerprint, int attemptNumber, long fencingToken,
            String outputSlotId, MediaArtifactVersionReference output, String contentDigest,
            UploadReceiptIdentity receipt, String expectedIdempotencyKey, String expectedCompanionKind,
            String expectedContentType, Long expectedSizeBytes, Instant now, boolean lockRows,
            Instant probeObservedAt, String expectedClassification, Instant maximumExpiresAt) throws SQLException {
        if (!receipt.idempotencyKey().equals(expectedIdempotencyKey)) {
            throw new SQLException("recorder upload receipt key is not bound to the exact request attempt fence and output slot");
        }

        String uploadSql = "SELECT tenant_id,upload_id,principal_id,file_name,content_type,expected_size_bytes,created_at,"
                + "expected_sha256,classification,retention_millis,bytes_received,status,scan_status,expires_at,metadata_json,artifact_id,"
                + "idempotency_key,request_fingerprint FROM media_upload_sessions WHERE tenant_id=? AND upload_id=?"
                + (lockRows ? " FOR UPDATE" : "");
        String artifactId;
        String fileName;
        String contentType;
        String classification;
        String expectedSha256;
        long expectedSize;
        long uploadCreatedAt;
        long uploadExpiresAt;
        long artifactExpiresAt;
        Instant maximumAllowedExpiresAt;
        Long fixedExpiryEpochMillis;
        Map<String, Object> requestMetadata;
        try (PreparedStatement query = connection.prepareStatement(uploadSql)) {
            query.setString(1, tenantId);
            query.setString(2, receipt.uploadSessionId());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()
                        || !tenantId.equals(row.getString("tenant_id"))
                        || !receipt.uploadSessionId().equals(row.getString("upload_id"))
                        || !principalId.equals(row.getString("principal_id"))
                        || !"COMPLETED".equals(row.getString("status"))
                        || !"CLEAN".equals(row.getString("scan_status"))
                        || row.getLong("expires_at") <= now.toEpochMilli()
                        || row.getString("artifact_id") == null
                        || row.getString("artifact_id").isBlank()
                        || !expectedIdempotencyKey.equals(row.getString("idempotency_key"))
                        || !receipt.requestFingerprint().equals(row.getString("request_fingerprint"))) {
                    throw new SQLException("recorder output upload session is absent, incomplete, or has a mismatched identity");
                }
                artifactId = row.getString("artifact_id");
                fileName = row.getString("file_name");
                contentType = row.getString("content_type");
                expectedSize = row.getLong("expected_size_bytes");
                expectedSha256 = row.getString("expected_sha256");
                classification = row.getString("classification");
                uploadCreatedAt = row.getLong("created_at");
                uploadExpiresAt = row.getLong("expires_at");
                Instant registrationCap;
                try {
                    registrationCap = Instant.ofEpochMilli(uploadCreatedAt).plus(Duration.ofDays(30));
                } catch (RuntimeException malformedCreatedAt) {
                    throw new SQLException("recorder upload registration time is malformed", malformedCreatedAt);
                }
                maximumAllowedExpiresAt = maximumExpiresAt == null || maximumExpiresAt.isAfter(registrationCap)
                        ? registrationCap : maximumExpiresAt;
                if (row.getLong("bytes_received") != expectedSize || expectedSize < 1
                        || !contentDigest.equals(expectedSha256) || !output.artifactId().equals(artifactId)
                        || expectedContentType != null && !expectedContentType.equals(contentType)
                        || expectedSizeBytes != null && expectedSizeBytes.longValue() != expectedSize
                        || expectedClassification != null && !expectedClassification.equals(classification)
                        || !maximumAllowedExpiresAt.isAfter(now)
                        || uploadExpiresAt > maximumAllowedExpiresAt.toEpochMilli()) {
                    throw new SQLException("recorder output upload session does not describe the exact registered artifact");
                }

                Map<String, Object> persistedMetadata = new java.util.LinkedHashMap<>(
                        objectMap(row.getString("metadata_json")));
                Instant absoluteExpiresAt = persistedUploadAbsoluteExpiry(persistedMetadata);
                fixedExpiryEpochMillis = absoluteExpiresAt == null ? null : absoluteExpiresAt.toEpochMilli();
                requestMetadata = Map.copyOf(persistedMetadata);
                try {
                    UploadRequest canonicalRequest = new UploadRequest(
                            tenantId, principalId, fileName, contentType, expectedSize, expectedSha256,
                            classification, Duration.ofMillis(row.getLong("retention_millis")),
                            requestMetadata, absoluteExpiresAt);
                    String recomputed = MediaUploadRequestFingerprint.compute(canonicalRequest);
                    if (!recomputed.equals(row.getString("request_fingerprint"))
                            || !recomputed.equals(receipt.requestFingerprint())) {
                        throw new SQLException("persisted recorder upload fingerprint does not match its canonical request fields");
                    }
                } catch (RuntimeException malformed) {
                    throw new SQLException("persisted recorder upload request fields are malformed", malformed);
                }

                String expectedAttemptId = MediaAttemptId.fromPersistedKey(tenantId, jobId, attemptNumber);
                requireUploadMetadataEquals(requestMetadata, "jobId", jobId);
                requireUploadMetadataEquals(requestMetadata, "requestId", requestId);
                requireUploadMetadataEquals(requestMetadata, "requestFingerprint", requestFingerprint);
                requireUploadMetadataEquals(requestMetadata, "attemptId", expectedAttemptId);
                requireUploadMetadataInteger(requestMetadata, "attemptNumber", attemptNumber);
                requireUploadMetadataInteger(requestMetadata, "fencingToken", fencingToken);
                requireUploadMetadataEquals(requestMetadata, "outputSlotId", outputSlotId);
                requireUploadMetadataEquals(requestMetadata, "outputSha256", contentDigest);
                if (expectedCompanionKind == null) {
                    if (requestMetadata.containsKey("companionKind")) {
                        throw new SQLException("playable output upload session must not assert a companion kind");
                    }
                } else {
                    requireUploadMetadataEquals(requestMetadata, "companionKind", expectedCompanionKind);
                }
                if (row.next()) throw new SQLException("recorder output upload session resolved more than once");
            }
        } catch (RuntimeException malformed) {
            throw new SQLException("persisted recorder output upload receipt is malformed", malformed);
        }

        String artifactSql = "SELECT principal_id,file_name,content_type,size_bytes,version_id,sha256,classification,"
                + "created_at,expires_at,metadata_json,scan_status FROM media_artifacts WHERE tenant_id=? AND artifact_id=?"
                + (lockRows ? " FOR UPDATE" : "");
        try (PreparedStatement query = connection.prepareStatement(artifactSql)) {
            query.setString(1, tenantId);
            query.setString(2, artifactId);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) throw new SQLException("recorder upload receipt has no persisted artifact");
                long artifactCreatedAt = row.getLong("created_at");
                artifactExpiresAt = row.getLong("expires_at");
                Map<String, Object> artifactMetadata = new java.util.LinkedHashMap<>(
                        objectMap(row.getString("metadata_json")));
                if (artifactMetadata.containsKey(ABSOLUTE_EXPIRY_METADATA_KEY)) {
                    throw new SQLException("registered recorder artifact contains a private upload-only metadata field");
                }
                if (!principalId.equals(row.getString("principal_id"))
                        || !fileName.equals(row.getString("file_name"))
                        || !contentType.equals(row.getString("content_type"))
                        || expectedSize != row.getLong("size_bytes")
                        || !output.versionId().equals(row.getString("version_id"))
                        || !expectedSha256.equals(row.getString("sha256"))
                        || !contentDigest.equals(row.getString("sha256"))
                        || !classification.equals(row.getString("classification"))
                        || expectedClassification != null && !expectedClassification.equals(row.getString("classification"))
                        || !requestMetadata.equals(artifactMetadata)
                        || !"CLEAN".equals(row.getString("scan_status"))
                        || probeObservedAt != null && probeObservedAt.isBefore(Instant.ofEpochMilli(artifactCreatedAt))
                        || artifactExpiresAt <= now.toEpochMilli()
                        || artifactExpiresAt != uploadExpiresAt
                        || artifactExpiresAt > maximumAllowedExpiresAt.toEpochMilli()) {
                    throw new SQLException(probeObservedAt != null
                            && probeObservedAt.isBefore(Instant.ofEpochMilli(artifactCreatedAt))
                            ? "decoder/probe evidence predates the exact persisted output artifact"
                            : "recorder upload receipt does not match the exact current clean artifact version");
                }
                if (fixedExpiryEpochMillis != null && fixedExpiryEpochMillis != artifactExpiresAt) {
                    throw new SQLException("recorder artifact expiry does not match its immutable upload receipt");
                }
                if (row.next()) throw new SQLException("recorder upload receipt resolved to multiple artifact rows");
            }
        }
        return Instant.ofEpochMilli(artifactExpiresAt);
    }

    private Instant verifyAndCollectCompanionOutputs(
            Connection connection, String tenantId, String principalId, String jobId,
            String requestId, String requestFingerprint, int attemptNumber, long fencingToken,
            RenderSubmissionSnapshot snapshot,
            List<CompanionArtifactFinalizationEvidence> companionArtifacts,
            Instant now, boolean lockRows, Instant probeObservedAt,
            RecorderArtifactRegistrationPolicy outputPolicy, Instant outputExpiresAt,
            List<VerifiedAttemptOutput> verifiedOutputs) throws SQLException {
        List<RequiredCompanionArtifact> requirements = snapshot.requiredCompanionArtifacts();
        if (requirements.size() != companionArtifacts.size()) {
            throw new SQLException("recorder finalization companion set does not satisfy the immutable snapshot");
        }
        Instant earliestExpiry = outputExpiresAt;
        for (int index = 0; index < requirements.size(); index++) {
            RequiredCompanionArtifact required = requirements.get(index);
            CompanionArtifactFinalizationEvidence supplied = companionArtifacts.get(index);
            VerifiedCaptionWebVttCompanion verified = supplied.verifiedCompanion();
            if (verified.kind() != required.kind()
                    || !verified.expectedOutputSlotRef().equals(required.expectedOutputSlotRef())
                    || !verified.expectedOutputSlotRef().equals(snapshot.outputSlotId())
                    || !verified.exactOrderedCaptionSourceVersionRefs().equals(
                            required.exactOrderedCaptionSourceVersionRefs())
                    || !verified.timingBinding().equals(required.timingBinding())
                    || !verified.playableOutputSha256().equals(
                            verifiedOutputs.getFirst().contentDigest())
                    || !verified.sha256().equals(supplied.contentDigest())
                    || verified.sizeBytes() < 1
                    || required.exactOrderedCaptionSourceVersionRefs().stream()
                            .anyMatch(source -> !tenantId.equals(source.tenantId()))) {
                throw new SQLException("caption sidecar proof does not match its immutable companion requirement or MP4");
            }
            Instant companionExpiry = verifyRecorderRenderCompanionUploadReceipt(
                    connection, tenantId, principalId, jobId, requestId, requestFingerprint,
                    attemptNumber, fencingToken, snapshot.outputSlotId(), required, verified,
                    supplied.artifactVersionRef(), supplied.contentDigest(), supplied.uploadReceiptIdentity(),
                    now, lockRows, probeObservedAt, outputPolicy);
            if (companionExpiry.isBefore(earliestExpiry)) earliestExpiry = companionExpiry;
            verifiedOutputs.add(new VerifiedAttemptOutput(supplied.artifactVersionRef(), supplied.contentDigest()));
        }
        return earliestExpiry;
    }

    private Instant verifyRecorderRenderCompanionUploadReceipt(
            Connection connection, String tenantId, String principalId, String jobId,
            String requestId, String requestFingerprint, int attemptNumber, long fencingToken,
            String outputSlotId, RequiredCompanionArtifact required,
            VerifiedCaptionWebVttCompanion verified,
            MediaArtifactVersionReference artifactVersionRef, String contentDigest,
            UploadReceiptIdentity uploadReceiptIdentity, Instant now, boolean lockRows,
            Instant probeObservedAt, RecorderArtifactRegistrationPolicy outputPolicy) throws SQLException {
        if (required.kind() != verified.kind()
                || !required.expectedOutputSlotRef().equals(outputSlotId)
                || !required.expectedOutputSlotRef().equals(verified.expectedOutputSlotRef())
                || !required.exactOrderedCaptionSourceVersionRefs().equals(
                        verified.exactOrderedCaptionSourceVersionRefs())
                || !required.timingBinding().equals(verified.timingBinding())
                || !verified.sha256().equals(contentDigest)
                || !"text/vtt".equals(verified.contentType())
                || verified.sizeBytes() < 1) {
            throw new SQLException("caption companion upload does not match the exact accepted requirement");
        }
        String expectedIdempotencyKey = MediaRecorderRenderContracts.renderCompanionUploadIdempotencyKey(
                tenantId, jobId, requestId, requestFingerprint, attemptNumber, fencingToken,
                outputSlotId, required.kind());
        return verifyRecorderRenderUploadReceiptByIdempotencyKey(
                connection, tenantId, principalId, jobId, requestId, requestFingerprint,
                attemptNumber, fencingToken, outputSlotId, artifactVersionRef, contentDigest,
                uploadReceiptIdentity, expectedIdempotencyKey, required.kind().name(),
                verified.contentType(), verified.sizeBytes(), now, lockRows, probeObservedAt,
                outputPolicy.classification().name(), outputPolicy.maximumExpiresAt());
    }

    private static Instant persistedUploadAbsoluteExpiry(Map<String, Object> metadata) throws SQLException {
        if (!metadata.containsKey(ABSOLUTE_EXPIRY_METADATA_KEY)) return null;
        Object value = metadata.remove(ABSOLUTE_EXPIRY_METADATA_KEY);
        if (!(value instanceof Number number)) {
            throw new SQLException("persisted recorder upload absolute expiry is malformed");
        }
        try {
            return Instant.ofEpochMilli(new java.math.BigDecimal(number.toString()).longValueExact());
        } catch (RuntimeException malformed) {
            throw new SQLException("persisted recorder upload absolute expiry is malformed", malformed);
        }
    }

    private static void requireUploadMetadataEquals(Map<String, Object> metadata, String key, String expected)
            throws SQLException {
        if (!expected.equals(metadata.get(key))) {
            throw new SQLException("recorder upload metadata does not bind exact " + key);
        }
    }

    private static void requireUploadMetadataInteger(Map<String, Object> metadata, String key, long expected)
            throws SQLException {
        Object value = metadata.get(key);
        if (!(value instanceof Number number)) {
            throw new SQLException("recorder upload metadata does not bind exact " + key);
        }
        try {
            if (new java.math.BigDecimal(number.toString()).longValueExact() != expected) {
                throw new SQLException("recorder upload metadata does not bind exact " + key);
            }
        } catch (NumberFormatException | ArithmeticException malformed) {
            throw new SQLException("recorder upload metadata does not bind exact " + key, malformed);
        }
    }

    private static void ensureNoAttemptOutputs(Connection connection, ProcessingAttempt attempt) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT COUNT(*) FROM media_processing_attempt_outputs WHERE tenant_id=? AND job_id=? "
                        + "AND attempt_number=?")) {
            query.setString(1, attempt.tenantId());
            query.setString(2, attempt.jobId());
            query.setInt(3, attempt.attemptNumber());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next() || row.getLong(1) != 0) {
                    throw new IllegalStateException("recorder render attempt already has an output association");
                }
            }
        }
    }

    private static void verifyRecorderRenderCommitWindow(
            Connection connection, String principalId, Instant leaseExpiresAt, Timestamp databaseDeadline,
            Instant outputExpiresAt, CurrentRightsReadback rightsReadback) throws SQLException {
        Instant sourceExpiresAt = Instant.MAX;
        for (var decision : rightsReadback.sourceRightsDecisionRefs()) {
            Instant expiry = PostgresqlMediaSourceAuthorizationAuthority.lockRecorderSourceEpoch(
                    connection, principalId, decision);
            if (expiry.isBefore(sourceExpiresAt)) sourceExpiresAt = expiry;
        }
        if (deadlineElapsed(connection, databaseDeadline)) {
            throw new MediaJobFinalizationDeadlineExceededException(
                    "Recorder render deadline elapsed before durable commit");
        }
        Instant now = Instant.now();
        if (!leaseExpiresAt.isAfter(now)) {
            throw new IllegalStateException("recorder render lease expired before finality commit");
        }
        if (!rightsReadback.currentAt(now) || !sourceExpiresAt.isAfter(now)) {
            throw new IllegalStateException("a per-source current-rights decision expired before finality commit");
        }
        // The job, attempt, upload session, and artifact rows were locked and joined earlier in this transaction.
        // Their remaining time bounds can be checked in memory while those locks remain held through commit.
        if (!outputExpiresAt.isAfter(now)) {
            throw new IllegalStateException("recorder output upload or artifact expired before finality commit");
        }
    }

    /**
     * Resolves output registration policy only from exact persisted source versions and the accepted current-rights
     * readback. This is a bounded artifact-row join; it does not re-resolve a project, timeline, or profile owner.
     */
    private RecorderArtifactRegistrationPolicy verifyRecorderRenderArtifactRegistrationPolicy(
            Connection connection, String tenantId, RenderSubmissionSnapshot snapshot,
            CurrentRightsReadback rightsReadback, Instant now, boolean lockRows) throws SQLException {
        List<RenderSourceArtifactVersionRef> sourceRefs = snapshot.sourceSnapshot().artifactVersionRefs();
        if (sourceRefs.isEmpty()
                || !rightsReadback.exactSourceVersionRefs().equals(sourceRefs)
                || !rightsReadback.sourceRightsDecisionRefs().stream()
                        .map(SourceRightsDecisionRef::exactSourceArtifactVersionRef).toList().equals(sourceRefs)) {
            throw new SQLException("recorder output policy does not cover the exact ordered source and rights refs");
        }
        DataClassification outputClassification = DataClassification.INTERNAL;
        Instant maximumExpiresAt = Instant.MAX;
        String sourceSql = "SELECT version_id,classification,expires_at,scan_status FROM media_artifacts "
                + "WHERE tenant_id=? AND artifact_id=? AND version_id=?" + (lockRows ? " FOR UPDATE" : "");
        for (var source : sourceRefs) {
            if (!tenantId.equals(source.tenantId())) {
                throw new SQLException("recorder output policy source tenant does not match the accepted job");
            }
            try (PreparedStatement query = connection.prepareStatement(sourceSql)) {
                query.setString(1, tenantId);
                query.setString(2, source.artifactId());
                query.setString(3, source.versionId());
                try (ResultSet row = query.executeQuery()) {
                    if (!row.next() || !source.versionId().equals(row.getString("version_id"))
                            || !"CLEAN".equals(row.getString("scan_status"))) {
                        throw new SQLException("exact recorder source artifact version is absent or not clean");
                    }
                    DataClassification sourceClassification;
                    try {
                        sourceClassification = DataClassification.valueOf(row.getString("classification"));
                    } catch (RuntimeException malformed) {
                        throw new SQLException("exact recorder source artifact classification is absent or malformed", malformed);
                    }
                    if (sourceClassification.ordinal() > outputClassification.ordinal()) {
                        outputClassification = sourceClassification;
                    }
                    Instant sourceExpiresAt = Instant.ofEpochMilli(row.getLong("expires_at"));
                    if (!sourceExpiresAt.isAfter(now)) {
                        throw new SQLException("exact recorder source artifact version has expired");
                    }
                    if (sourceExpiresAt.isBefore(maximumExpiresAt)) maximumExpiresAt = sourceExpiresAt;
                    if (row.next()) throw new SQLException("exact recorder source artifact version resolved more than once");
                }
            }
        }
        for (SourceRightsDecisionRef decision : rightsReadback.sourceRightsDecisionRefs()) {
            if (!decision.exactSourceArtifactVersionRef().tenantId().equals(tenantId)
                    || !decision.expiresAt().isAfter(now)) {
                throw new SQLException("accepted recorder source-rights decision is cross-tenant or expired");
            }
            if (decision.expiresAt().isBefore(maximumExpiresAt)) maximumExpiresAt = decision.expiresAt();
        }
        if (!maximumExpiresAt.isAfter(now)) {
            throw new SQLException("recorder output policy has no positive remaining storage lifetime");
        }
        return new RecorderArtifactRegistrationPolicy(outputClassification, maximumExpiresAt);
    }

    private void validateRecorderResultJoin(
            ProcessingJob job, RenderSubmissionSnapshot snapshot, RecorderRenderResult result) {
        if (!snapshot.requestId().equals(job.requestId())
                || !snapshot.requestFingerprint().equals(job.requestFingerprint())
                || !RenderSubmissionSnapshot.OPERATION_REF.equals(snapshot.targetOperationRef())
                || snapshot.targetOperationVersion() != 1L
                || !snapshot.resolvedPlan().tenantId().equals(job.tenantId())
                || snapshot.sourceSnapshot().artifactVersionRefs().stream()
                        .anyMatch(source -> !job.tenantId().equals(source.tenantId()))
                || !result.requestId().equals(job.requestId())
                || !result.requestFingerprint().equals(job.requestFingerprint())
                || !result.logicalJobId().equals(job.jobId())
                || !result.jobRevisionRef().tenantId().equals(job.tenantId())
                || !result.jobRevisionRef().jobId().equals(job.jobId())
                || result.jobRevisionRef().revision() != job.version()
                || !result.sourceSnapshotId().equals(snapshot.sourceSnapshot().snapshotId())
                || !result.sourceSnapshotDigest().equals(snapshot.sourceSnapshot().snapshotDigest())
                || !result.exactSourceVersionRefs().equals(snapshot.sourceSnapshot().artifactVersionRefs())
                || !result.purposeBinding().equals(RenderPurposeBinding.fromSnapshot(snapshot))
                || !result.sourceRightsDecisionRefs().stream()
                        .map(decision -> decision.exactSourceArtifactVersionRef()).toList()
                        .equals(snapshot.sourceSnapshot().artifactVersionRefs())
                || !result.resolvedPlanRef().tenantId().equals(snapshot.resolvedPlan().tenantId())
                || !result.resolvedPlanRef().planId().equals(snapshot.resolvedPlan().planId())
                || !result.resolvedPlanVersionRef().equals(snapshot.resolvedPlan())
                || !result.renderProfileRef().equals(snapshot.renderProfile().profileRef())
                || !result.renderProfileVersionRef().equals(snapshot.renderProfile())
                || !result.expectedOutputSlotRef().equals(snapshot.outputSlotId())
                || !result.registrationReceiptRef().owner().equals("media_processing_attempt_outputs")
                || !result.registrationReceiptRef().tenantId().equals(job.tenantId())
                || !result.registrationReceiptRef().jobId().equals(job.jobId())
                || !result.registrationReceiptRef().artifactVersionRef().equals(result.artifactVersionRef())
                || !result.resultAuthorityRef().owner().equals("media_processing_jobs")
                || !result.resultAuthorityRef().tenantId().equals(job.tenantId())
                || !result.resultAuthorityRef().jobId().equals(job.jobId())
                || result.resultAuthorityRef().revision() != job.version()) {
            throw new IllegalArgumentException("recorder render result does not match the exact accepted job snapshot");
        }
        List<RequiredCompanionArtifact> requiredCompanions = snapshot.requiredCompanionArtifacts();
        List<CompanionArtifactResult> resultCompanions = result.companionArtifacts();
        if (requiredCompanions.size() != resultCompanions.size()) {
            throw new IllegalArgumentException("recorder result companion set does not satisfy the immutable snapshot");
        }
        for (int index = 0; index < requiredCompanions.size(); index++) {
            RequiredCompanionArtifact required = requiredCompanions.get(index);
            CompanionArtifactResult companion = resultCompanions.get(index);
            VerifiedCaptionWebVttCompanion verified = companion.verifiedCompanion();
            CompanionRegistrationReceiptRef companionReceipt = companion.registrationReceiptRef();
            if (verified.kind() != required.kind()
                    || !verified.expectedOutputSlotRef().equals(required.expectedOutputSlotRef())
                    || !verified.expectedOutputSlotRef().equals(snapshot.outputSlotId())
                    || !verified.exactOrderedCaptionSourceVersionRefs().equals(
                            required.exactOrderedCaptionSourceVersionRefs())
                    || !verified.timingBinding().equals(required.timingBinding())
                    || !verified.playableOutputSha256().equals(result.contentDigest())
                    || !verified.sha256().equals(companion.contentDigest())
                    || !companion.artifactVersionRef().equals(companionReceipt.artifactVersionRef())
                    || !"media_processing_attempt_outputs".equals(companionReceipt.owner())
                    || !job.tenantId().equals(companionReceipt.tenantId())
                    || !job.jobId().equals(companionReceipt.jobId())
                    || companionReceipt.attemptNumber() != result.resultAuthorityRef().attemptNumber()
                    || companionReceipt.kind() != required.kind()
                    || !companionReceipt.expectedOutputSlotRef().equals(snapshot.outputSlotId())
                    || required.exactOrderedCaptionSourceVersionRefs().stream()
                            .anyMatch(source -> !job.tenantId().equals(source.tenantId()))) {
                throw new IllegalArgumentException(
                        "recorder companion result does not match its exact snapshot, artifact, or registration receipt");
            }
        }
    }

    private void verifyRecorderRenderReadback(
            Connection connection, ProcessingJob job, RenderSubmissionSnapshot snapshot,
            RecorderRenderResult result) throws SQLException {
        validateRecorderResultJoin(job, snapshot, result);
        RegistrationReceiptRef receipt = result.registrationReceiptRef();
        ResultAuthorityRef authority = result.resultAuthorityRef();
        if (authority.attemptNumber() != receipt.attemptNumber()) {
            throw new SQLException("recorder result authority and output receipt attempt keys differ");
        }
        RecorderArtifactRegistrationPolicy outputPolicy;

        try (PreparedStatement query = connection.prepareStatement(
                "SELECT request_id,request_fingerprint,fencing_token,state,execution_kind,output_slot_id,"
                        + "outputs_recorded,observation_json FROM media_processing_attempts "
                        + "WHERE tenant_id=? AND job_id=? AND attempt_number=?")) {
            query.setString(1, job.tenantId());
            query.setString(2, job.jobId());
            query.setInt(3, receipt.attemptNumber());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next() || !job.requestId().equals(row.getString("request_id"))
                        || !job.requestFingerprint().equals(row.getString("request_fingerprint"))
                        || authority.fencingToken() != row.getLong("fencing_token")
                        || !"SUCCEEDED".equals(row.getString("state"))
                        || !AttemptExecutionKind.LOCAL_RENDER.name().equals(row.getString("execution_kind"))
                        || !snapshot.outputSlotId().equals(row.getString("output_slot_id"))
                        || !row.getBoolean("outputs_recorded")) {
                    throw new SQLException("recorder result has no exact successful fenced local-render attempt");
                }
                Map<String, Object> observation = objectMap(row.getString("observation_json"));
                DecoderProbeEvidence probe = state.mapper().convertValue(
                        observation.get("decoderProbeEvidence"), DecoderProbeEvidence.class);
                CurrentRightsReadback rights = state.mapper().convertValue(
                        observation.get("currentRightsReadback"), CurrentRightsReadback.class);
                Instant now = Instant.now();
                if (!probe.evidenceRef().equals(result.decoderProbeEvidenceRef())
                        || !probe.requestId().equals(job.requestId())
                        || !probe.requestFingerprint().equals(job.requestFingerprint())
                        || !probe.logicalJobId().equals(job.jobId())
                        || probe.attemptNumber() != receipt.attemptNumber()
                        || probe.fencingToken() != authority.fencingToken()
                        || !probe.sourceSnapshotId().equals(snapshot.sourceSnapshot().snapshotId())
                        || !probe.sourceSnapshotDigest().equals(snapshot.sourceSnapshot().snapshotDigest())
                        || !probe.exactSourceVersionRefs().equals(snapshot.sourceSnapshot().artifactVersionRefs())
                        || !probe.resolvedPlanVersionRef().equals(snapshot.resolvedPlan())
                        || !probe.renderProfileRef().equals(snapshot.renderProfile().profileRef())
                        || !probe.renderProfileVersionRef().equals(snapshot.renderProfile().profileVersionRef())
                        || !probe.expectedOutputSlotRef().equals(snapshot.outputSlotId())
                        || !probe.artifactVersionRef().equals(result.artifactVersionRef())
                        || !probe.contentDigest().equals(result.contentDigest())
                        || !probe.independentDecodePassed() || !probe.profileProbePassed()
                        || probe.observedAt().isAfter(now)
                        || !rights.requestId().equals(job.requestId())
                        || !rights.requestFingerprint().equals(job.requestFingerprint())
                        || !rights.logicalJobId().equals(job.jobId())
                        || rights.attemptNumber() != receipt.attemptNumber()
                        || rights.fencingToken() != authority.fencingToken()
                        || !rights.sourceSnapshotId().equals(snapshot.sourceSnapshot().snapshotId())
                        || !rights.sourceSnapshotDigest().equals(snapshot.sourceSnapshot().snapshotDigest())
                        || !rights.exactSourceVersionRefs().equals(snapshot.sourceSnapshot().artifactVersionRefs())
                        || !rights.purposeBinding().equals(RenderPurposeBinding.fromSnapshot(snapshot))
                        || !rights.sourceRightsDecisionRefs().equals(result.sourceRightsDecisionRefs())
                        || !rights.resolvedPlanVersionRef().equals(snapshot.resolvedPlan())
                        || !rights.renderProfileRef().equals(snapshot.renderProfile().profileRef())
                        || !rights.renderProfileVersionRef().equals(snapshot.renderProfile().profileVersionRef())
                        || !rights.expectedOutputSlotRef().equals(snapshot.outputSlotId())
                        || !rights.currentAt(now)) {
                    throw new SQLException("recorder result probe or current-rights readback is stale or mismatched");
                }
                outputPolicy = verifyRecorderRenderArtifactRegistrationPolicy(
                        connection, job.tenantId(), snapshot, rights, now, false);
            }
        }

        Map<String, String> expectedOutputDigests = new java.util.LinkedHashMap<>();
        expectedOutputDigests.put(result.artifactVersionRef().canonicalRef(), result.contentDigest());
        for (CompanionArtifactResult companion : result.companionArtifacts()) {
            if (expectedOutputDigests.put(
                    companion.artifactVersionRef().canonicalRef(), companion.contentDigest()) != null) {
                throw new SQLException("recorder playable and companion artifacts must be distinct versions");
            }
        }
        int outputCount = 0;
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT artifact_id,artifact_version_id,artifact_sha256 FROM media_processing_attempt_outputs "
                        + "WHERE tenant_id=? AND job_id=? AND attempt_number=?")) {
            query.setString(1, job.tenantId());
            query.setString(2, job.jobId());
            query.setInt(3, receipt.attemptNumber());
            try (ResultSet row = query.executeQuery()) {
                while (row.next()) {
                    outputCount++;
                    String canonicalRef = new MediaArtifactVersionReference(
                            row.getString("artifact_id"), row.getString("artifact_version_id")).canonicalRef();
                    String expectedDigest = expectedOutputDigests.remove(canonicalRef);
                    if (expectedDigest == null || !expectedDigest.equals(row.getString("artifact_sha256"))) {
                        throw new SQLException("recorder output association does not match the exact result artifact set");
                    }
                }
            }
        }
        if (outputCount != 1 + result.companionArtifacts().size() || !expectedOutputDigests.isEmpty()) {
            throw new SQLException("recorder result must have the exact playable and required companion registrations");
        }

        verifyRecorderRenderUploadReceipt(connection, job.tenantId(), job.principalId(), job.jobId(),
                job.requestId(), job.requestFingerprint(), authority.attemptNumber(), authority.fencingToken(),
                snapshot.outputSlotId(), result.artifactVersionRef(), result.contentDigest(),
                result.uploadReceiptIdentity(), Instant.now(), false, null,
                outputPolicy.classification().name(), outputPolicy.maximumExpiresAt());

        for (int index = 0; index < result.companionArtifacts().size(); index++) {
            RequiredCompanionArtifact required = snapshot.requiredCompanionArtifacts().get(index);
            CompanionArtifactResult companion = result.companionArtifacts().get(index);
            verifyRecorderRenderCompanionUploadReceipt(
                    connection, job.tenantId(), job.principalId(), job.jobId(),
                    job.requestId(), job.requestFingerprint(), authority.attemptNumber(),
                    authority.fencingToken(), snapshot.outputSlotId(), required,
                    companion.verifiedCompanion(), companion.artifactVersionRef(), companion.contentDigest(),
                    companion.uploadReceiptIdentity(), Instant.now(), false, null, outputPolicy);
        }

        try (PreparedStatement query = connection.prepareStatement(
                "SELECT COUNT(*) FROM media_processing_lifecycle_outbox WHERE tenant_id=? "
                        + "AND aggregate_type='processing-job' AND aggregate_id=? AND aggregate_version=? "
                        + "AND event_type='media.job.completed'")) {
            query.setString(1, job.tenantId());
            query.setString(2, job.jobId());
            query.setLong(3, job.version());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next() || row.getLong(1) != 1) {
                    throw new SQLException("recorder terminal result has no unique canonical completion event");
                }
            }
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    @Override
    public Optional<JobAttempt> latestAttempt(String tenantId, String jobId) {
        ensureOpen();
        try (Connection connection = state.connection(); PreparedStatement statement = connection.prepareStatement(
                "SELECT attempt_number,provider_id,request_id,fencing_token,state,created_at,observed_at,execution_kind "
                        + "FROM media_processing_attempts WHERE tenant_id=? AND job_id=? "
                        + "ORDER BY attempt_number DESC LIMIT 1")) {
            statement.setString(1, tenantId);
            statement.setString(2, jobId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                String stateName = result.getString("state");
                JobAttemptStatus status = switch (stateName) {
                    case "DISPATCH_INTENDED" -> JobAttemptStatus.DISPATCH_INTENT;
                    case "DISPATCHED" -> JobAttemptStatus.DISPATCHED;
                    case "OUTCOME_UNKNOWN" -> JobAttemptStatus.OUTCOME_UNKNOWN;
                    case "SUCCEEDED" -> JobAttemptStatus.COMPLETED;
                    case "FAILED", "NO_EFFECT_PROVEN" -> JobAttemptStatus.FAILED;
                    default -> throw new IllegalStateException(
                            "Stored Media attempt has an unknown reconciliation state");
                };
                Long observed = result.getObject("observed_at") == null ? null : result.getLong("observed_at");
                AttemptExecutionKind executionKind = AttemptExecutionKind.valueOf(result.getString("execution_kind"));
                return Optional.of(new JobAttempt(tenantId, jobId, result.getInt("attempt_number"),
                        result.getString("provider_id"), result.getString("request_id"),
                        result.getLong("fencing_token"), status,
                        Instant.ofEpochMilli(result.getLong("created_at")),
                        observed == null ? null : Instant.ofEpochMilli(observed), "", executionKind));
            }
        } catch (SQLException failure) {
            throw databaseFailure("read exact Media provider attempt", failure);
        }
    }

    @Override public boolean durable() { return true; }
    @Override public boolean productionEligible() { return state.productionEligible(); }
    @Override public boolean ready() { return !closed.get() && state.ready(); }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) state.release();
    }

    private ProcessingJob byRequest(Connection connection, ProcessingJob request, boolean lock)
            throws SQLException {
        String sql = "SELECT job_id,request_id,principal_id,artifact_id,job_type,provider_id,status,created_at,started_at,"
                + "completed_at,result_json,failure_code,version,expected_artifact_version,"
                + "COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                + "canonical_target_operation_ref,canonical_target_operation_version,render_submission_snapshot "
                + "FROM media_processing_jobs "
                + "WHERE tenant_id=? AND request_id=? AND request_identity_scope=? "
                + "AND request_identity_version=? AND request_identity_principal_id=?"
                + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, request.tenantId());
            statement.setString(2, request.requestId());
            bindRequestIdentity(statement, 3, request);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? withholdUnverifiedJ18Projection(
                        read(request.tenantId(), result.getString("job_id"), result),
                        result.getString("render_submission_snapshot")) : null;
            }
        }
    }

    private ProcessingJob byRequest(Connection connection, String tenantId, String requestId,
            RequestIdentity identity, boolean lock) throws SQLException {
        String sql = "SELECT job_id,request_id,principal_id,artifact_id,job_type,provider_id,status,created_at,started_at,"
                + "completed_at,result_json,failure_code,version,expected_artifact_version,"
                + "COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                + "canonical_target_operation_ref,canonical_target_operation_version,render_submission_snapshot "
                + "FROM media_processing_jobs "
                + "WHERE tenant_id=? AND request_id=? AND request_identity_scope=? "
                + "AND request_identity_version=? AND request_identity_principal_id=?"
                + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, requestId);
            bindRequestIdentity(statement, 3, identity);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? withholdUnverifiedJ18Projection(
                        read(tenantId, result.getString("job_id"), result),
                        result.getString("render_submission_snapshot")) : null;
            }
        }
    }

    @Override
    public Optional<ProcessingJob> findByRequest(String tenantId, String requestId) {
        ensureOpen();
        return Optional.ofNullable(findByRequestInternal(tenantId, requestId));
    }

    @Override
    public Optional<ProcessingJob> findCanonicalRenderByRequest(
            String tenantId, String principalId, String requestId) {
        ensureOpen();
        if (tenantId == null || principalId == null || requestId == null) return Optional.empty();
        RequestIdentity identity = RequestIdentity.canonicalRender(principalId);
        try (Connection connection = state.connection()) {
            ProcessingJob job = byRequest(connection, tenantId, requestId, identity, false);
            return job != null
                    && RenderSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                    && Long.valueOf(1L).equals(job.canonicalTargetOperationVersion())
                    ? Optional.of(job) : Optional.empty();
        } catch (SQLException failure) {
            throw databaseFailure("reconcile canonical render request", failure);
        }
    }

    @Override
    public Optional<String> lifecycleWorkspaceId(String tenantId, String jobId) {
        ensureOpen();
        try (Connection connection = state.connection();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT workspace_id FROM media_processing_jobs WHERE tenant_id=? AND job_id=?")) {
            query.setString(1, tenantId);
            query.setString(2, jobId);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return Optional.empty();
                return Optional.ofNullable(row.getString(1));
            }
        } catch (SQLException failure) {
            throw databaseFailure("read Media job lifecycle workspace", failure);
        }
    }

    @Override
    public boolean supportsWorkloadDelegationReferences() {
        return true;
    }

    @Override
    public Optional<String> workloadDelegationReference(String tenantId, String jobId, int attemptNumber) {
        ensureOpen();
        if (attemptNumber < 1) throw new IllegalArgumentException("attemptNumber must be positive");
        try (Connection connection = state.connection();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT delegation_ref FROM media_job_workload_delegation_refs "
                             + "WHERE tenant_id=? AND job_id=? AND attempt_number=?")) {
            query.setString(1, tenantId);
            query.setString(2, jobId);
            query.setInt(3, attemptNumber);
            try (ResultSet row = query.executeQuery()) {
                return row.next() ? Optional.of(row.getString("delegation_ref")) : Optional.empty();
            }
        } catch (SQLException failure) {
            throw databaseFailure("read Media workload delegation reference", failure);
        }
    }

    @Override
    public Optional<WorkloadDelegationBinding> workloadDelegationBinding(
            String tenantId, String jobId, int attemptNumber) {
        ensureOpen();
        if (attemptNumber < 1) throw new IllegalArgumentException("attemptNumber must be positive");
        try (Connection connection = state.connection();
             PreparedStatement query = connection.prepareStatement("""
                     SELECT d.delegation_ref, j.workspace_id
                     FROM media_job_workload_delegation_refs d
                     JOIN media_processing_jobs j ON j.tenant_id=d.tenant_id AND j.job_id=d.job_id
                     WHERE d.tenant_id=? AND d.job_id=? AND d.attempt_number=?
                     """)) {
            query.setString(1, tenantId);
            query.setString(2, jobId);
            query.setInt(3, attemptNumber);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return Optional.empty();
                String ref = row.getString("delegation_ref"), workspace = row.getString("workspace_id");
                if (ref == null || ref.isBlank() || workspace == null || workspace.isBlank()) return Optional.empty();
                return Optional.of(new WorkloadDelegationBinding(ref, workspace));
            }
        } catch (SQLException failure) {
            throw databaseFailure("read Media workload delegation binding", failure);
        }
    }

    @Override
    public void persistWorkloadDelegationReference(
            String tenantId, String jobId, int attemptNumber, String delegationRef) {
        persistWorkloadDelegationBinding(tenantId, jobId, attemptNumber, delegationRef);
    }

    @Override
    public Optional<WorkloadDelegationBinding> persistWorkloadDelegationBinding(
            String tenantId, String jobId, int attemptNumber, String delegationRef) {
        ensureOpen();
        if (tenantId == null || tenantId.isBlank() || jobId == null || jobId.isBlank()
                || attemptNumber < 1 || delegationRef == null
                || !delegationRef.matches("[A-Za-z0-9._~-]{16,512}")) {
            throw new IllegalArgumentException("Invalid Media workload delegation reference binding");
        }
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                String workspaceId;
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT workspace_id,status FROM media_processing_jobs "
                                + "WHERE tenant_id=? AND job_id=? FOR UPDATE")) {
                    query.setString(1, tenantId);
                    query.setString(2, jobId);
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next()) throw new IllegalArgumentException("Media workload job does not exist");
                        workspaceId = row.getString("workspace_id");
                        JobStatus status = JobStatus.valueOf(row.getString("status"));
                        if (workspaceId == null || workspaceId.isBlank() || terminal(status)) {
                            throw new IllegalStateException(
                                    "Media workload delegation requires a nonterminal workspace-bound job");
                        }
                    }
                }
                // The job lock serializes writers. On PostgreSQL the common first binding
                // needs no preliminary reference lookup. Only an exact attempt conflict
                // permits the replay read below. Other unique violations still abort.
                boolean postgres = state.postgresqlConfigured();
                if (postgres && insertDelegationReference(connection, tenantId, jobId, attemptNumber,
                        delegationRef, true)) {
                    connection.commit();
                    return Optional.of(new WorkloadDelegationBinding(delegationRef, workspaceId));
                }
                try (PreparedStatement existing = connection.prepareStatement(
                        "SELECT delegation_ref FROM media_job_workload_delegation_refs "
                                + "WHERE tenant_id=? AND job_id=? AND attempt_number=? FOR UPDATE")) {
                    existing.setString(1, tenantId);
                    existing.setString(2, jobId);
                    existing.setInt(3, attemptNumber);
                    try (ResultSet row = existing.executeQuery()) {
                        if (row.next()) {
                            if (!delegationRef.equals(row.getString("delegation_ref"))) {
                                throw new IllegalStateException(
                                        "Media workload delegation reference cannot change for a job attempt");
                            }
                            connection.commit();
                            return Optional.of(new WorkloadDelegationBinding(delegationRef, workspaceId));
                        }
                    }
                }
                if (postgres || !insertDelegationReference(connection, tenantId, jobId, attemptNumber,
                        delegationRef, false)) {
                    throw new IllegalStateException("Media workload delegation binding could not be verified");
                }
                // Verify the non-PostgreSQL insert on this same connection before commit.
                try (PreparedStatement query = connection.prepareStatement("""
                        SELECT delegation_ref FROM media_job_workload_delegation_refs
                        WHERE tenant_id=? AND job_id=? AND attempt_number=?
                        """)) {
                    query.setString(1, tenantId);
                    query.setString(2, jobId);
                    query.setInt(3, attemptNumber);
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next() || !delegationRef.equals(row.getString(1)) || row.next()) {
                            throw new IllegalStateException("Persisted Media workload delegation binding differs");
                        }
                    }
                }
                connection.commit();
                return Optional.of(new WorkloadDelegationBinding(delegationRef, workspaceId));
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("persist Media workload delegation reference", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open Media workload delegation transaction", failure);
        }
    }

    private static boolean insertDelegationReference(Connection connection, String tenantId,
            String jobId, int attemptNumber, String delegationRef, boolean acceptExistingAttempt)
            throws SQLException {
        String sql = "INSERT INTO media_job_workload_delegation_refs "
                + "(tenant_id,job_id,attempt_number,delegation_ref,created_at) VALUES (?,?,?,?,?)"
                + (acceptExistingAttempt ? " ON CONFLICT (tenant_id,job_id,attempt_number) DO NOTHING"
                        + " RETURNING tenant_id,job_id,attempt_number,delegation_ref" : "");
        try (PreparedStatement insert = connection.prepareStatement(sql)) {
            insert.setString(1, tenantId);
            insert.setString(2, jobId);
            insert.setInt(3, attemptNumber);
            insert.setString(4, delegationRef);
            insert.setLong(5, System.currentTimeMillis());
            if (!acceptExistingAttempt) return insert.executeUpdate() == 1;
            try (ResultSet row = insert.executeQuery()) {
                if (!row.next()) return false;
                if (!tenantId.equals(row.getString("tenant_id")) || !jobId.equals(row.getString("job_id"))
                        || attemptNumber != row.getInt("attempt_number")
                        || !delegationRef.equals(row.getString("delegation_ref")) || row.next()) {
                    throw new IllegalStateException("Persisted Media workload delegation binding differs");
                }
                return true;
            }
        }
    }

    @Override
    public Optional<MultimodalOperationSnapshot> findMultimodalOperationSnapshot(
            String tenantId, String jobId) {
        ensureOpen();
        String sql = "SELECT mm_operation_snapshot FROM media_processing_jobs WHERE tenant_id=? AND job_id=?";
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, jobId);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) return Optional.empty();
                return Optional.ofNullable(decodeMmSnapshot(row.getString(1)));
            }
        } catch (SQLException failure) {
            throw databaseFailure("read Media multimodal operation snapshot", failure);
        }
    }

    @Override
    public Optional<RenderSubmissionSnapshot> findRenderSubmissionSnapshot(String tenantId, String jobId) {
        ensureOpen();
        String sql = "SELECT render_submission_snapshot FROM media_processing_jobs WHERE tenant_id=? AND job_id=?";
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, jobId);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) return Optional.empty();
                return Optional.ofNullable(decodeRenderSubmissionSnapshot(row.getString(1)));
            }
        } catch (SQLException failure) {
            throw databaseFailure("read Media render submission snapshot", failure);
        }
    }

    @Override
    public Optional<MediaTranscodeSubmissionSnapshot> findTranscodeSubmissionSnapshot(String tenantId, String jobId) {
        ensureOpen();
        String sql = "SELECT *, request_fingerprint AS job_fingerprint FROM media_processing_jobs "
                + "WHERE tenant_id=? AND job_id=? AND transcode_submission_snapshot IS NOT NULL";
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, jobId);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) return Optional.empty();
                MediaTranscodeSubmissionSnapshot retained = decodeTranscodeSnapshot(row.getString("transcode_submission_snapshot"));
                retained.requireJobBinding(read(tenantId, jobId, row));
                return Optional.of(retained);
            }
        } catch (SQLException failure) {
            throw databaseFailure("read Media transcode submission snapshot", failure);
        }
    }

    @Override
    public Optional<ReservationFacts> findTranscodeReservationFacts(String tenantId, String jobId) {
        ensureOpen();
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT transcode_reservation::text FROM media_processing_attempts
                     WHERE tenant_id=? AND job_id=? AND attempt_number=? AND transcode_reservation IS NOT NULL
                     """)) {
            statement.setString(1, tenantId);
            statement.setString(2, jobId);
            statement.setInt(3, FIRST_TRANSCODE_ATTEMPT);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) return Optional.empty();
                TranscodeReservation retained = state.mapper().readValue(
                        row.getString(1), TranscodeReservation.class);
                return Optional.of(retained.facts());
            } catch (Exception malformed) {
                if (malformed instanceof SQLException sql) throw sql;
                throw new IllegalStateException("Accepted Media transcode reservation is malformed", malformed);
            }
        } catch (SQLException failure) {
            throw databaseFailure("read Media transcode reservation facts", failure);
        }
    }

    private void verifyTranscodeSnapshot(Connection connection, ProcessingJob existing,
            MediaTranscodeSubmissionSnapshot requested) throws SQLException {
        // Generic and typed jobs with the same key already conflict on their exact target operation binding.
        if (requested == null) return;
        String sql = "SELECT transcode_submission_snapshot FROM media_processing_jobs WHERE tenant_id=? AND job_id=?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, existing.tenantId());
            statement.setString(2, existing.jobId());
            try (ResultSet row = statement.executeQuery()) {
                verifyTranscodeSnapshot(row.next() ? row.getString(1) : null, existing, requested);
            }
        }
    }

    private void verifyTranscodeSnapshot(String value, ProcessingJob existing,
            MediaTranscodeSubmissionSnapshot requested) {
        if (value == null) throw new IllegalStateException("Accepted Media transcode snapshot is unavailable");
        MediaTranscodeSubmissionSnapshot retained = decodeTranscodeSnapshot(value);
        retained.requireJobBinding(existing);
        if (!retained.sameSubmission(requested)) {
            throw new IllegalStateException("Media request ID was reused with a different transcode submission snapshot");
        }
    }

    private static final int FIRST_TRANSCODE_ATTEMPT = MediaTranscodeSubmissionSnapshot.FIRST_ATTEMPT;
    private static final long FIRST_TRANSCODE_RESERVATION_FENCE = MediaTranscodeSubmissionSnapshot.INITIAL_RESERVATION_FENCE;
    // Legacy providers collect receipts while intended. A reserved transcode must cross its durable effect fence.
    private static final String PROVIDER_OBSERVATION_ALLOWED =
            " AND ((transcode_reservation IS NULL AND state IN ('DISPATCH_INTENDED','OUTCOME_UNKNOWN')) "
                    + "OR (transcode_effect_started IS NOT NULL AND state IN ('DISPATCHED','OUTCOME_UNKNOWN')))";

    private record TranscodeReservation(String attemptId, String dispatchIntentId, ReservationFacts facts) { }

    private static TranscodeReservation transcodeReservation(ProcessingJob job, ReservationFacts facts) {
        String attemptId = MediaAttemptId.fromPersistedKey(job.tenantId(), job.jobId(), FIRST_TRANSCODE_ATTEMPT);
        String intentId = "media-dispatch-intent-v1:" + attemptId.substring("media-attempt-v1:".length());
        return new TranscodeReservation(attemptId, intentId, facts);
    }

    private void insertTranscodeReservation(Connection connection, ProcessingJob job, ReservationFacts facts)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO media_processing_attempts
                    (tenant_id, job_id, attempt_number, request_id, provider_id, request_fingerprint,
                     fencing_token, state, result_json, provenance_json, observation_json,
                     created_at, updated_at, transcode_reservation)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'DISPATCH_INTENDED', '{}', '{}', '{}', ?, ?, CAST(? AS jsonb))
                """)) {
            insert.setString(1, job.tenantId());
            insert.setString(2, job.jobId());
            insert.setInt(3, FIRST_TRANSCODE_ATTEMPT);
            insert.setString(4, job.requestId());
            insert.setString(5, job.providerId());
            insert.setString(6, job.requestFingerprint().substring("sha256:".length()));
            insert.setLong(7, FIRST_TRANSCODE_RESERVATION_FENCE);
            insert.setLong(8, job.createdAt().toEpochMilli());
            insert.setLong(9, job.createdAt().toEpochMilli());
            insert.setString(10, json(transcodeReservation(job, facts)));
            insert.executeUpdate();
        }
    }

    private void verifyTranscodeReservation(Connection connection, ProcessingJob job, ReservationFacts requested)
            throws SQLException {
        if (requested == null) return;
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT transcode_reservation::text AS transcode_reservation, request_fingerprint, request_id, provider_id, fencing_token
                FROM media_processing_attempts WHERE tenant_id=? AND job_id=? AND attempt_number=?
                """)) {
            statement.setString(1, job.tenantId());
            statement.setString(2, job.jobId());
            statement.setInt(3, FIRST_TRANSCODE_ATTEMPT);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) throw new IllegalStateException("Accepted Media transcode reservation is unavailable");
                verifyTranscodeReservation(row, job, requested);
            }
        }
    }

    private void verifyTranscodeReservation(ResultSet row, ProcessingJob job, ReservationFacts requested)
            throws SQLException {
        String value = row.getString("transcode_reservation");
        if (value == null) throw new IllegalStateException("Accepted Media transcode reservation is unavailable");
        TranscodeReservation retained;
        try {
            retained = state.mapper().readValue(value, TranscodeReservation.class);
        } catch (Exception malformed) {
            throw new IllegalStateException("Accepted Media transcode reservation is malformed", malformed);
        }
        // An unowned cancellation or refusal has no live request to supply the budget.
        // Still require a well-formed reservation and rederive both IDs from the locked job.
        if (retained == null || retained.facts() == null
                || !transcodeReservation(job, requested == null ? retained.facts() : requested).equals(retained)
                || !job.requestId().equals(row.getString("request_id"))
                || !job.requestFingerprint().substring("sha256:".length()).equals(row.getString("request_fingerprint"))
                || !job.providerId().equals(row.getString("provider_id"))
                || row.getLong("fencing_token") < FIRST_TRANSCODE_RESERVATION_FENCE) {
            throw new IllegalStateException("Media request ID was reused with a different transcode reservation");
        }
    }

    private MediaTranscodeSubmissionSnapshot decodeTranscodeSnapshot(String value) {
        try {
            return state.mapper().readValue(value, MediaTranscodeSubmissionSnapshot.class);
        } catch (Exception failure) {
            throw new IllegalStateException("Stored Media transcode submission snapshot is malformed", failure);
        }
    }

    private void verifyRenderSubmissionSnapshot(
            Connection connection, ProcessingJob requested, RenderSubmissionSnapshot requestedSnapshot)
            throws SQLException {
        String sql = "SELECT render_submission_snapshot FROM media_processing_jobs WHERE tenant_id=? AND request_id=? "
                + "AND request_identity_scope=? AND request_identity_version=? AND request_identity_principal_id=?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, requested.tenantId());
            statement.setString(2, requested.requestId());
            bindRequestIdentity(statement, 3, requested);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new MediaJobStoreConflictException(
                            "Media request disappeared while checking its render submission snapshot");
                }
                RenderSubmissionSnapshot retained = decodeRenderSubmissionSnapshot(result.getString(1));
                if (!sameRenderSubmissionSnapshotExceptConfirmationObservedAt(retained, requestedSnapshot)) {
                    throw new IllegalStateException(
                            "Media request ID was reused with a different render submission snapshot");
                }
            }
        }
    }

    private static boolean sameRenderSubmissionSnapshotExceptConfirmationObservedAt(
            RenderSubmissionSnapshot retained, RenderSubmissionSnapshot requested) {
        if (retained == null || requested == null) return Objects.equals(retained, requested);
        return Objects.equals(retained.version(), requested.version())
                && Objects.equals(retained.requestId(), requested.requestId())
                && Objects.equals(retained.requestFingerprint(), requested.requestFingerprint())
                && Objects.equals(retained.targetOperationRef(), requested.targetOperationRef())
                && retained.targetOperationVersion() == requested.targetOperationVersion()
                && Objects.equals(retained.resolvedPlan(), requested.resolvedPlan())
                && Objects.equals(retained.sourceSnapshot(), requested.sourceSnapshot())
                && sameConfirmationExceptObservedAt(retained.explicitConfirmation(), requested.explicitConfirmation())
                && Objects.equals(retained.renderProfile(), requested.renderProfile())
                && sameJsonValue(retained.typedInputs(), requested.typedInputs())
                && sameJsonValue(retained.destinationOptions(), requested.destinationOptions())
                && sameJsonValue(retained.resolvedPurposeAndRightsDecisionRefs(),
                        requested.resolvedPurposeAndRightsDecisionRefs())
                && Objects.equals(retained.outputSlotId(), requested.outputSlotId())
                && Objects.equals(retained.requiredCompanionArtifacts(), requested.requiredCompanionArtifacts());
    }

    private static boolean sameConfirmationExceptObservedAt(
            Map<String, Object> retained, Map<String, Object> requested) {
        if (Objects.equals(retained, requested)) return true;
        if (retained == null || requested == null || !retained.keySet().equals(requested.keySet())) return false;
        if (!retained.containsKey("observedAt")) return false;
        Map<String, Object> retainedWithoutTimestamp = new java.util.LinkedHashMap<>(retained);
        Map<String, Object> requestedWithoutTimestamp = new java.util.LinkedHashMap<>(requested);
        retainedWithoutTimestamp.remove("observedAt");
        requestedWithoutTimestamp.remove("observedAt");
        return sameJsonValue(retainedWithoutTimestamp, requestedWithoutTimestamp);
    }

    /**
     * Compare values stored in JSON snapshots by JSON value semantics. Jackson may
     * decode the same integral JSON number into Integer where the original caller
     * supplied Long, so raw Java Map equality can reject an otherwise exact replay.
     */
    private static boolean sameJsonValue(Object left, Object right) {
        if (left == right) return true;
        if (left == null || right == null) return false;
        if (left instanceof Number leftNumber && right instanceof Number rightNumber) {
            try {
                return new java.math.BigDecimal(leftNumber.toString())
                        .compareTo(new java.math.BigDecimal(rightNumber.toString())) == 0;
            } catch (NumberFormatException malformedNumber) {
                return false;
            }
        }
        if (left instanceof Map<?, ?> leftMap && right instanceof Map<?, ?> rightMap) {
            if (!leftMap.keySet().equals(rightMap.keySet())) return false;
            for (Object key : leftMap.keySet()) {
                if (!sameJsonValue(leftMap.get(key), rightMap.get(key))) return false;
            }
            return true;
        }
        if (left instanceof List<?> leftList && right instanceof List<?> rightList) {
            if (leftList.size() != rightList.size()) return false;
            for (int index = 0; index < leftList.size(); index++) {
                if (!sameJsonValue(leftList.get(index), rightList.get(index))) return false;
            }
            return true;
        }
        return left.equals(right);
    }

    private void verifyRenderSubmissionSnapshot(
            ProcessingJob requested, RenderSubmissionSnapshot requestedSnapshot) {
        try (Connection connection = state.connection()) {
            verifyRenderSubmissionSnapshot(connection, requested, requestedSnapshot);
        } catch (SQLException failure) {
            throw databaseFailure("verify replayed render submission snapshot", failure);
        }
    }

    private String encodeRenderSubmissionSnapshot(RenderSubmissionSnapshot snapshot) {
        return snapshot == null ? null : json(snapshot);
    }

    private String encodeCreativeOperationSnapshot(CreativeOperationSubmissionSnapshot snapshot) {
        return snapshot == null ? null : json(snapshot);
    }

    private RenderSubmissionSnapshot decodeRenderSubmissionSnapshot(String value) {
        if (value == null) return null;
        try {
            return state.mapper().readValue(value, RenderSubmissionSnapshot.class);
        } catch (Exception failure) {
            throw new IllegalStateException("Stored Media render submission snapshot is malformed", failure);
        }
    }

    private CreativeOperationSubmissionSnapshot decodeCreativeOperationSnapshot(String value) {
        if (value == null) return null;
        if (value.isBlank()) throw new IllegalStateException("Stored creative operation snapshot is blank");
        try {
            return state.mapper().readValue(value, CreativeOperationSubmissionSnapshot.class);
        } catch (Exception failure) {
            throw new IllegalStateException("Stored Media creative operation snapshot is malformed", failure);
        }
    }

    private static void validateCreativeOperationSubmissionIdentity(
            ProcessingJob job, CreativeOperationSubmissionSnapshot snapshot) {
        Objects.requireNonNull(job, "job");
        Objects.requireNonNull(snapshot, "creative operation snapshot");
        if (job.jobType() != JobType.RENDER || job.status() != JobStatus.ACCEPTED
                || !job.artifactId().isBlank() || !job.providerId().isBlank()
                || !job.expectedArtifactVersion().isBlank()
                || !job.requestId().equals(snapshot.requestId())
                || !job.requestFingerprint().equals(snapshot.requestFingerprint())
                || !job.tenantId().equals(snapshot.tenantId())
                || !job.principalId().equals(snapshot.principalId())
                || !snapshot.operationRef().equals(job.canonicalTargetOperationRef())
                || !Long.valueOf(snapshot.operationVersion()).equals(job.canonicalTargetOperationVersion())) {
            throw new IllegalArgumentException("creative operation job and exact accepted snapshot identity do not match");
        }
    }

    private void verifyCreativeOperationSubmissionSnapshot(
            ProcessingJob requested, CreativeOperationSubmissionSnapshot requestedSnapshot) {
        try (Connection connection = state.connection()) {
            verifyCreativeOperationSubmissionSnapshot(connection, requested, requestedSnapshot);
        } catch (SQLException failure) {
            throw databaseFailure("verify replayed creative operation snapshot", failure);
        }
    }

    private void verifyCreativeOperationSubmissionSnapshot(
            Connection connection, ProcessingJob requested,
            CreativeOperationSubmissionSnapshot requestedSnapshot) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT creative_operation_snapshot FROM media_processing_jobs WHERE tenant_id=? AND request_id=? "
                        + "AND request_identity_scope=? AND request_identity_version=? "
                        + "AND request_identity_principal_id=?")) {
            statement.setString(1, requested.tenantId());
            statement.setString(2, requested.requestId());
            bindRequestIdentity(statement, 3, requested);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new MediaJobStoreConflictException(
                        "Media request disappeared while checking its creative operation snapshot");
                CreativeOperationSubmissionSnapshot retained = decodeCreativeOperationSnapshot(result.getString(1));
                boolean matches = requestedSnapshot == null
                        ? retained == null
                        : retained != null && retained.samePersistedValue(requestedSnapshot);
                if (!matches) {
                    throw new IllegalStateException(
                            "Media request ID was reused with a different creative operation snapshot");
                }
            }
        }
    }

    private static void validateRenderSubmissionIdentity(ProcessingJob job, RenderSubmissionSnapshot snapshot) {
        Objects.requireNonNull(job, "job");
        Objects.requireNonNull(snapshot, "renderSnapshot");
        if (job.jobType() != JobType.RENDER || job.status() != JobStatus.ACCEPTED
                || !job.artifactId().isBlank() || !job.providerId().isBlank()
                || !job.expectedArtifactVersion().isBlank()
                || !job.requestId().equals(snapshot.requestId())
                || !job.requestFingerprint().equals(snapshot.requestFingerprint())
                || !RenderSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                || !Long.valueOf(1L).equals(job.canonicalTargetOperationVersion())
                || !job.tenantId().equals(snapshot.resolvedPlan().tenantId())
                || snapshot.sourceSnapshot().artifactVersionRefs().stream()
                        .anyMatch(source -> !job.tenantId().equals(source.tenantId()))) {
            throw new IllegalArgumentException(
                    "render job and exact accepted render submission snapshot identity do not match");
        }
    }

    private void verifyMmOperationSnapshot(
            ProcessingJob requested, MultimodalOperationSnapshot requestedSnapshot) {
        try (Connection connection = state.connection()) {
            verifyMmOperationSnapshot(connection, requested, requestedSnapshot);
        } catch (SQLException failure) {
            throw databaseFailure("verify replayed multimodal operation snapshot", failure);
        }
    }

    private void verifyMmOperationSnapshot(
            Connection connection, ProcessingJob requested,
            MultimodalOperationSnapshot requestedSnapshot) throws SQLException {
        String sql = "SELECT mm_operation_snapshot FROM media_processing_jobs WHERE tenant_id=? AND request_id=? "
                + "AND request_identity_scope=? AND request_identity_version=? AND request_identity_principal_id=?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, requested.tenantId());
            statement.setString(2, requested.requestId());
            bindRequestIdentity(statement, 3, requested);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new MediaJobStoreConflictException(
                            "Media request disappeared while checking its multimodal operation snapshot");
                }
                MultimodalOperationSnapshot retained = decodeMmSnapshot(result.getString(1));
                // The caller resolves current rights before replay. Keep the original decision
                // evidence while comparing the immutable operation and source-clock binding.
                boolean sameIntent = retained == null ? requestedSnapshot == null : retained.sameIntent(requestedSnapshot);
                if (!sameIntent) {
                    throw new IllegalStateException(
                            "Media request ID was reused with a different multimodal operation spec");
                }
            }
        }
    }

    private String encodeMmSnapshot(MultimodalOperationSnapshot snapshot) {
        if (snapshot == null) return null;
        Map<String, Object> encoded = new java.util.LinkedHashMap<>();
        encoded.put("version", snapshot.version());
        encoded.put("spec", snapshot.spec());
        encoded.put("rightsDecisionId", snapshot.rightsDecisionId());
        encoded.put("policyDecisionId", snapshot.policyDecisionId());
        encoded.put("policyVersion", snapshot.policyVersion());
        encoded.put("consentDecisionId", snapshot.consentDecisionId());
        encoded.put("sourceClockEvidenceRef", snapshot.sourceClockEvidenceRef());
        encoded.put("revocationEpoch", snapshot.revocationEpoch());
        return json(encoded);
    }

    @SuppressWarnings("unchecked")
    private MultimodalOperationSnapshot decodeMmSnapshot(String value) {
        if (value == null) return null;
        Map<String, Object> decoded = objectMap(value);
        Object spec = decoded.get("spec");
        if (!(spec instanceof Map<?, ?> specMap)) {
            throw new IllegalStateException("Stored Media multimodal snapshot is malformed");
        }
        Map<String, Object> specTyped = new java.util.LinkedHashMap<>();
        specMap.forEach((key, item) -> specTyped.put(String.valueOf(key), item));
        Object epoch = decoded.get("revocationEpoch");
        return new MultimodalOperationSnapshot(
                String.valueOf(decoded.get("version")), specTyped,
                String.valueOf(decoded.get("rightsDecisionId")),
                String.valueOf(decoded.get("policyDecisionId")),
                String.valueOf(decoded.get("policyVersion")),
                String.valueOf(decoded.get("consentDecisionId")),
                String.valueOf(decoded.get("sourceClockEvidenceRef")),
                epoch instanceof Number number ? number.longValue() : null);
    }

    private ProcessingJob findByRequestInternal(String tenantId, String requestId) {
        return findByRequestInternal(tenantId, requestId, RequestIdentity.legacy());
    }

    private ProcessingJob findByRequestInternal(ProcessingJob request) {
        return findByRequestInternal(request.tenantId(), request.requestId(), requestIdentity(request));
    }

    private ProcessingJob findByRequestInternal(
            String tenantId, String requestId, RequestIdentity identity) {
        try (Connection connection = state.connection()) {
            return byRequest(connection, tenantId, requestId, identity, false);
        } catch (SQLException failure) {
            throw databaseFailure("reconcile Media job request", failure);
        }
    }

    private String submissionDigest(Connection connection, ProcessingJob request) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT submission_digest FROM media_processing_jobs WHERE tenant_id=? AND request_id=? "
                        + "AND request_identity_scope=? AND request_identity_version=? "
                        + "AND request_identity_principal_id=?")) {
            statement.setString(1, request.tenantId());
            statement.setString(2, request.requestId());
            bindRequestIdentity(statement, 3, request);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new IllegalStateException("Media request digest row disappeared");
                return result.getString("submission_digest");
            }
        }
    }

    private String findSubmissionDigest(ProcessingJob request) {
        try (Connection connection = state.connection()) {
            return submissionDigest(connection, request);
        } catch (SQLException failure) {
            throw databaseFailure("reconcile Media request digest", failure);
        }
    }

    private ProcessingJob read(String tenantId, String jobId, ResultSet result) throws SQLException {
        Long started = result.getObject("started_at") == null ? null : result.getLong("started_at");
        Long completed = result.getObject("completed_at") == null ? null : result.getLong("completed_at");
        return new ProcessingJob(
                jobId,
                result.getString("request_id"),
                tenantId,
                result.getString("principal_id"),
                result.getString("artifact_id"),
                JobType.valueOf(result.getString("job_type")),
                result.getString("provider_id"),
                JobStatus.valueOf(result.getString("status")),
                Instant.ofEpochMilli(result.getLong("created_at")),
                started == null ? null : Instant.ofEpochMilli(started),
                completed == null ? null : Instant.ofEpochMilli(completed),
                objectMap(result.getString("result_json")),
                result.getString("failure_code"),
                result.getLong("version"),
                result.getString("expected_artifact_version"),
                result.getString("job_fingerprint"),
                result.getString("canonical_target_operation_ref"),
                nullableLongValue(result, "canonical_target_operation_version"));
    }

    private void bind(PreparedStatement statement, ProcessingJob job) throws SQLException {
        statement.setString(1, job.tenantId());
        statement.setString(2, job.jobId());
        statement.setString(3, job.requestId());
        statement.setString(4, job.principalId());
        if (job.jobType() == JobType.RENDER) statement.setNull(5, java.sql.Types.VARCHAR);
        else statement.setString(5, job.artifactId());
        statement.setString(6, job.jobType().name());
        setProviderId(statement, 7, job);
        statement.setString(8, job.status().name());
        statement.setLong(9, job.createdAt().toEpochMilli());
        nullableLong(statement, 10, job.startedAt());
        nullableLong(statement, 11, job.completedAt());
        statement.setString(12, json(job.result()));
        statement.setString(13, job.failureCode());
        statement.setLong(14, job.version());
        statement.setString(15, job.expectedArtifactVersion());
    }

    private static void setProviderId(PreparedStatement statement, int index, ProcessingJob job) throws SQLException {
        if (job.jobType() == JobType.RENDER) statement.setNull(index, java.sql.Types.VARCHAR);
        else statement.setString(index, job.providerId());
    }

    private static java.util.UUID stableEventId(String kind, String tenantId, String identity) {
        return java.util.UUID.nameUUIDFromBytes((kind + ":" + tenantId + ":" + identity)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static java.util.UUID acceptedJobEventId(ProcessingJob job) {
        // Historical outbox rows keep their original tenant/request UUIDs. New rows use
        // identity-family namespaces so a legacy request cannot collide with a migrated
        // canonical row whose accepted event was written by the pre-discriminator runtime.
        String identity = isCanonicalRenderRequest(job)
                ? "media.job.accepted\u0000" + job.tenantId()
                        + "\u0000submit-render-v1\u0000" + job.principalId() + "\u0000" + job.requestId()
                : "media.job.accepted\u0000" + job.tenantId()
                        + "\u0000tenant-request-v1\u0000" + job.requestId();
        return java.util.UUID.nameUUIDFromBytes(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static RequestIdentity requestIdentity(ProcessingJob job) {
        if (isCanonicalRenderRequest(job)) return RequestIdentity.canonicalRender(job.principalId());
        return RequestIdentity.legacy();
    }

    private static boolean isCanonicalRenderRequest(ProcessingJob job) {
        return job.jobType() == JobType.RENDER
                && RenderSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                && Long.valueOf(REQUEST_IDENTITY_VERSION).equals(job.canonicalTargetOperationVersion());
    }

    private static void bindRequestIdentity(
            PreparedStatement statement, int index, ProcessingJob job) throws SQLException {
        bindRequestIdentity(statement, index, requestIdentity(job));
    }

    private static void bindRequestIdentity(
            PreparedStatement statement, int index, RequestIdentity identity) throws SQLException {
        statement.setString(index, identity.scope());
        statement.setInt(index + 1, identity.version());
        statement.setString(index + 2, identity.principalIdKey());
    }

    private record RequestIdentity(String scope, int version, String principalIdKey) {
        private static RequestIdentity legacy() {
            return new RequestIdentity(LEGACY_REQUEST_IDENTITY_SCOPE, REQUEST_IDENTITY_VERSION, "");
        }

        private static RequestIdentity canonicalRender(String principalId) {
            return new RequestIdentity(CANONICAL_RENDER_REQUEST_IDENTITY_SCOPE,
                    REQUEST_IDENTITY_VERSION, Objects.requireNonNull(principalId, "principalId"));
        }
    }

    private static Map<String, Object> jobLifecyclePayload(ProcessingJob job, boolean includeFailureCode) {
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("jobId", job.jobId());
        payload.put("requestId", job.requestId());
        if (!job.artifactId().isBlank()) payload.put("artifactId", job.artifactId());
        payload.put("jobType", job.jobType().name());
        if (!job.providerId().isBlank()) payload.put("providerId", job.providerId());
        payload.put("status", job.status().name());
        if (includeFailureCode) payload.put("failureCode", job.failureCode());
        return payload;
    }

    private static ProcessingJob sanitizeForPersistence(ProcessingJob job) {
        Map<String, Object> sanitized = MediaJobResultSanitizer.sanitize(job.result());
        Instant createdAt = millisecondPrecision(job.createdAt());
        Instant startedAt = millisecondPrecision(job.startedAt());
        Instant completedAt = millisecondPrecision(job.completedAt());
        if (sanitized.equals(job.result())
                && createdAt.equals(job.createdAt())
                && java.util.Objects.equals(startedAt, job.startedAt())
                && java.util.Objects.equals(completedAt, job.completedAt())) {
            return job;
        }
        return new ProcessingJob(
                job.jobId(),
                job.requestId(),
                job.tenantId(),
                job.principalId(),
                job.artifactId(),
                job.jobType(),
                job.providerId(),
                job.status(),
                createdAt,
                startedAt,
                completedAt,
                sanitized,
                job.failureCode(),
                job.version(),
                job.expectedArtifactVersion(),
                job.requestFingerprint(),
                job.canonicalTargetOperationRef(),
                job.canonicalTargetOperationVersion());
    }

    private static Instant millisecondPrecision(Instant value) {
        return value == null ? null : Instant.ofEpochMilli(value.toEpochMilli());
    }

    private static void validateUpdate(ProcessingJob expected, ProcessingJob updated) {
        java.util.Objects.requireNonNull(expected, "expected");
        java.util.Objects.requireNonNull(updated, "updated");
        if (!expected.tenantId().equals(updated.tenantId())
                || !expected.jobId().equals(updated.jobId())
                || !expected.requestId().equals(updated.requestId())
                || !expected.principalId().equals(updated.principalId())
                || !expected.artifactId().equals(updated.artifactId())
                || !expected.expectedArtifactVersion().equals(updated.expectedArtifactVersion())
                || expected.jobType() != updated.jobType()
                || !java.util.Objects.equals(
                        expected.canonicalTargetOperationRef(), updated.canonicalTargetOperationRef())
                || !java.util.Objects.equals(
                        expected.canonicalTargetOperationVersion(), updated.canonicalTargetOperationVersion())
                || updated.version() != expected.version() + 1) {
            throw new IllegalArgumentException("Media job identity/version is invalid");
        }
    }

    private static boolean hasCancellationRequest(ProcessingJob job) {
        Map<?, ?> request = cancellationRequest(job);
        return request != null
                && "media.operation-slice.cancel-job".equals(request.get("operationRef"))
                && request.get("requestId") instanceof String requestId && !requestId.isBlank()
                && request.get("requestFingerprint") instanceof String fingerprint
                && fingerprint.matches("[0-9a-f]{64}");
    }

    private static boolean hasNoDispatchCancellationRequest(ProcessingJob job) {
        Map<?, ?> request = cancellationRequest(job);
        return job.status() == JobStatus.ACCEPTED && hasCancellationRequest(job)
                && request != null && "CANCEL_REQUESTED".equals(request.get("state"))
                && "NO_DISPATCH".equals(request.get("providerOutcome"));
    }

    private static boolean confirmedCancellation(ProcessingJob job) {
        Map<?, ?> request = cancellationRequest(job);
        return job.status() == JobStatus.CANCELLED && "CANCELLED".equals(job.failureCode())
                && hasCancellationRequest(job) && request != null
                && "CANCELLED".equals(request.get("state"));
    }

    private static boolean sameCancellationRequest(Map<?, ?> expected, Map<?, ?> terminal) {
        return terminal != null
                && Objects.equals(expected.get("operationRef"), terminal.get("operationRef"))
                && Objects.equals(expected.get("requestId"), terminal.get("requestId"))
                && Objects.equals(expected.get("requestFingerprint"), terminal.get("requestFingerprint"));
    }

    private static Map<?, ?> cancellationRequest(ProcessingJob job) {
        Object request = job.result().get("cancellationRequest");
        return request instanceof Map<?, ?> map ? map : null;
    }

    /**
     * A terminal durable job state is a recorded fact and must not be rewritten through an
     * unconditional update. Leaving {@code OUTCOME_UNKNOWN} — or proving a different terminal
     * truth — requires the evidence-bound paths ({@code commitFinalOutcome},
     * {@code reconcileExpired}) so provider/attempt evidence is checked and recorded.
     */
    private static void requireMutableTransition(ProcessingJob expected, ProcessingJob updated) {
        if (terminal(expected.status()) && expected.status() != updated.status()) {
            throw new IllegalStateException(
                    "Media terminal job state " + expected.status() + " cannot be rewritten to "
                            + updated.status() + " through an unconditional update");
        }
    }

    private static void verifyRequestIdentity(
            ProcessingJob existing, ProcessingJob requested,
            String existingDigest, String requestedDigest) {
        if (requested.requestFingerprint().isBlank()
                || ((existingDigest == null || existingDigest.isBlank())
                        && existing.requestFingerprint().isBlank())) {
            throw new IllegalStateException(
                    "Media request has no semantic fingerprint; replay safety cannot be established");
        }
        if (!existing.principalId().equals(requested.principalId())
                || !existing.artifactId().equals(requested.artifactId())
                || !existing.expectedArtifactVersion().equals(requested.expectedArtifactVersion())
                || existing.jobType() != requested.jobType()
                || !java.util.Objects.equals(
                        existing.canonicalTargetOperationRef(), requested.canonicalTargetOperationRef())
                || !java.util.Objects.equals(
                        existing.canonicalTargetOperationVersion(), requested.canonicalTargetOperationVersion())
                || !java.util.Objects.equals(existingDigest, requestedDigest)) {
            throw new IllegalStateException("Media request ID was reused for a different submission");
        }
    }

    private void verifySttRequestSnapshot(ProcessingJob requested, SttSubmissionSnapshot requestedSnapshot) {
        try (Connection connection = state.connection()) {
            verifySttRequestSnapshot(connection, requested, requestedSnapshot);
        } catch (SQLException failure) {
            throw databaseFailure("verify replayed STT request snapshot", failure);
        }
    }

    private void verifySttRequestSnapshot(
            Connection connection, ProcessingJob requested, SttSubmissionSnapshot requestedSnapshot) throws SQLException {
        String sql = "SELECT stt_request_snapshot FROM media_processing_jobs WHERE tenant_id=? AND request_id=? "
                + "AND request_identity_scope=? AND request_identity_version=? AND request_identity_principal_id=?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, requested.tenantId());
            statement.setString(2, requested.requestId());
            bindRequestIdentity(statement, 3, requested);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new MediaJobStoreConflictException("Media request disappeared while checking its STT snapshot");
                }
                String retained = result.getString(1);
                SttSubmissionSnapshot retainedSnapshot = decodeSttSnapshot(retained);
                // Authorization evidence is re-evaluated by MediaRuntime before create().
                // Its proof identifiers and revocation epoch may legitimately change on a
                // same-intent replay; keep the original evidence as the durable audit record
                // and use the canonical submission digest to bind replay identity. The
                // snapshot's user-selected STT options still need a defensive store check.
                if (!sameSttOptions(retainedSnapshot, requestedSnapshot)) {
                    throw new IllegalStateException("Media request ID was reused with a different STT request snapshot");
                }
            }
        }
    }

    private SttSubmissionSnapshot decodeSttSnapshot(String encoded) {
        if (encoded == null) return null;
        if (encoded.isBlank()) throw new IllegalStateException("Stored STT snapshot is blank");
        Map<String, Object> decoded = objectMap(encoded);
        Object versionValue = decoded.get("version");
        if (!(versionValue instanceof String version)) {
            throw new IllegalStateException("Stored STT snapshot version is malformed");
        }
        String glossary = nullableSnapshotString(decoded, "customGlossaryRef");
        Boolean filler = nullableSnapshotBoolean(decoded, "fillerRetakeCandidates");
        if (SttSubmissionSnapshot.VERSION.equals(version)) {
            if (decoded.containsKey("rightsDecisionId") || decoded.containsKey("policyDecisionId")
                    || decoded.containsKey("policyVersion") || decoded.containsKey("consentDecisionId")
                    || decoded.containsKey("sourceClockEvidenceRef") || decoded.containsKey("revocationEpoch")) {
                throw new IllegalStateException("Stored legacy STT snapshot contains authorization evidence");
            }
            return new SttSubmissionSnapshot(version, glossary, filler);
        }
        if (!SttSubmissionSnapshot.AUTHORIZED_VERSION.equals(version)) {
            throw new IllegalStateException("Stored STT snapshot version is unsupported");
        }
        Long epoch = exactNonnegativeEpoch(decoded.get("revocationEpoch"));
        return new SttSubmissionSnapshot(version, glossary, filler,
                requiredSnapshotString(decoded, "rightsDecisionId"),
                requiredSnapshotString(decoded, "policyDecisionId"),
                requiredSnapshotString(decoded, "policyVersion"),
                requiredSnapshotString(decoded, "consentDecisionId"),
                requiredSnapshotString(decoded, "sourceClockEvidenceRef"), epoch);
    }

    private static String nullableSnapshotString(Map<String, Object> snapshot, String field) {
        if (!snapshot.containsKey(field)) {
            throw new IllegalStateException("Stored STT snapshot is missing " + field);
        }
        Object value = snapshot.get(field);
        if (value != null && !(value instanceof String)) {
            throw new IllegalStateException("Stored STT snapshot field is malformed: " + field);
        }
        return (String) value;
    }

    private static Boolean nullableSnapshotBoolean(Map<String, Object> snapshot, String field) {
        if (!snapshot.containsKey(field)) {
            throw new IllegalStateException("Stored STT snapshot is missing " + field);
        }
        Object value = snapshot.get(field);
        if (value != null && !(value instanceof Boolean)) {
            throw new IllegalStateException("Stored STT snapshot field is malformed: " + field);
        }
        return (Boolean) value;
    }

    private static String requiredSnapshotString(Map<String, Object> snapshot, String field) {
        Object value = snapshot.get(field);
        if (!(value instanceof String text) || text.isBlank()) {
            throw new IllegalStateException("Stored STT snapshot field is malformed: " + field);
        }
        return text;
    }

    private static Long exactNonnegativeEpoch(Object value) {
        if (!(value instanceof Number number)) {
            throw new IllegalStateException("Stored STT snapshot revocationEpoch is malformed");
        }
        try {
            long epoch = new java.math.BigDecimal(number.toString()).longValueExact();
            if (epoch < 0) throw new IllegalStateException("Stored STT snapshot revocationEpoch is malformed");
            return epoch;
        } catch (NumberFormatException | ArithmeticException malformed) {
            throw new IllegalStateException("Stored STT snapshot revocationEpoch is malformed", malformed);
        }
    }

    private static boolean sameSttOptions(SttSubmissionSnapshot retained, SttSubmissionSnapshot replayed) {
        if (retained == null || replayed == null) return retained == replayed;
        // Schema version is an internal persisted representation, not request intent. A valid
        // legacy v1 request can replay after current authorization upgrades its snapshot to v2.
        return java.util.Objects.equals(retained.customGlossaryRef(), replayed.customGlossaryRef())
                && java.util.Objects.equals(retained.fillerRetakeCandidates(), replayed.fillerRetakeCandidates());
    }

    private static boolean terminal(JobStatus status) {
        return status == JobStatus.COMPLETED || status == JobStatus.FAILED
                || status == JobStatus.CANCELLED || status == JobStatus.OUTCOME_UNKNOWN;
    }

    private String json(Object value) {
        try { return state.mapper().writeValueAsString(value); }
        catch (Exception failure) { throw new IllegalArgumentException("Media job result is not serializable", failure); }
    }

    private String encodeSttSnapshot(SttSubmissionSnapshot snapshot) {
        if (snapshot == null) return null;
        Map<String, Object> encoded = new java.util.LinkedHashMap<>();
        encoded.put("version", snapshot.version());
        encoded.put("customGlossaryRef", snapshot.customGlossaryRef());
        encoded.put("fillerRetakeCandidates", snapshot.fillerRetakeCandidates());
        if (SttSubmissionSnapshot.AUTHORIZED_VERSION.equals(snapshot.version())) {
            encoded.put("rightsDecisionId", snapshot.rightsDecisionId());
            encoded.put("policyDecisionId", snapshot.policyDecisionId());
            encoded.put("policyVersion", snapshot.policyVersion());
            encoded.put("consentDecisionId", snapshot.consentDecisionId());
            encoded.put("sourceClockEvidenceRef", snapshot.sourceClockEvidenceRef());
            encoded.put("revocationEpoch", snapshot.revocationEpoch());
        }
        return json(encoded);
    }

    private Map<String, Object> objectMap(String json) {
        try { return state.mapper().readValue(json, new TypeReference<>() { }); }
        catch (Exception failure) { throw new IllegalStateException("Stored Media job result is malformed", failure); }
    }

    private static void nullableLong(PreparedStatement statement, int index, Instant value) throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.BIGINT);
        else statement.setLong(index, value.toEpochMilli());
    }

    private static void nullableLong(PreparedStatement statement, int index, Long value) throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.BIGINT);
        else statement.setLong(index, value);
    }

    private static Long nullableLongValue(ResultSet result, String column) throws SQLException {
        long value = result.getLong(column);
        return result.wasNull() ? null : value;
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("Media job store is closed");
        if (!state.configured()) throw new IllegalStateException("Media AWS/PostgreSQL providers are not configured");
    }

    private static void rollback(Connection connection, Exception failure) {
        try { connection.rollback(); } catch (SQLException rollbackFailure) { failure.addSuppressed(rollbackFailure); }
    }

    private static IllegalStateException databaseFailure(String operation, SQLException failure) {
        return new IllegalStateException("Unable to " + operation, failure);
    }
}
