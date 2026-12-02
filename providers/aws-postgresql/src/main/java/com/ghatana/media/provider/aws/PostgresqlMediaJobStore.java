package com.ghatana.media.provider.aws;

import tools.jackson.core.type.TypeReference;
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
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptStart;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptObservation;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptExecutionKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.RecoveryCursor;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRecorderRenderContracts;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.CurrentRightsReadback;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.DecoderProbeEvidence;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.FinalizationEvidence;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.JobRevisionRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.PlanIdentityRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RecorderRenderResult;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RegistrationReceiptRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RenderPurposeBinding;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.ResultAuthorityRef;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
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
    private static final String SCENE_TEXT_OBSERVATION_CREATE_V1 =
            "media.operation.capability.media-vision-scene-text-observation-create";
    private static final String SCENE_TEXT_REGION_TRACK_V1 =
            "media.operation.capability.media-vision-scene-text-region-track";
    private static final String SCENE_TEXT_OBSERVATION_MEDIA_TYPE =
            "application/vnd.ghatana.media.scene-text-observation+json";
    private static final long SCENE_TEXT_OBSERVATION_MAX_BYTES = 65_536L;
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

    private final MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    @Override public String storeId() { return "postgresql"; }

    @Override public boolean supportsAtomicAcceptedLifecycleEvent() { return true; }

    @Override
    public ProcessingJob create(ProcessingJob job, String submissionDigest) {
        return create(job, submissionDigest, null);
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
        return createInternal(job, submissionDigest, sttSnapshot, mmSnapshot, null, acceptedEvent);
    }

    @Override
    public ProcessingJob createRenderJob(
            ProcessingJob job, String submissionDigest, RenderSubmissionSnapshot renderSnapshot) {
        validateRenderSubmissionIdentity(job, renderSnapshot);
        return createInternal(job, submissionDigest, null, null, renderSnapshot, null);
    }

    private ProcessingJob createInternal(
            ProcessingJob job, String submissionDigest, SttSubmissionSnapshot sttSnapshot,
            MultimodalOperationSnapshot mmSnapshot, RenderSubmissionSnapshot renderSnapshot,
            MediaLifecycleEvent acceptedEvent) {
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
        if (persistable.jobType() == JobType.RENDER && renderSnapshot == null) {
            throw new IllegalArgumentException("New render jobs require a retained validated render submission snapshot");
        }
        if (persistable.jobType() != JobType.RENDER && renderSnapshot != null) {
            throw new IllegalArgumentException("Render submission snapshots are only valid for RENDER jobs");
        }
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                if (acceptedEvent != null) {
                    validateAcceptedEventClassification(connection, persistable, acceptedEvent);
                }
                ProcessingJob existing = byRequest(connection, persistable.tenantId(), persistable.requestId(), true);
                if (existing != null) {
                    verifyRequestIdentity(existing, persistable,
                            submissionDigest(connection, persistable.tenantId(), persistable.requestId()), submissionDigest);
                    verifySttRequestSnapshot(connection, persistable, sttSnapshot);
                    verifyMmOperationSnapshot(connection, persistable, mmSnapshot);
                    verifyRenderSubmissionSnapshot(connection, persistable, renderSnapshot);
                    connection.commit();
                    return existing;
                }
                try (PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO media_processing_jobs "
                                + "(tenant_id,job_id,request_id,principal_id,artifact_id,job_type,provider_id,status,created_at,"
                                + "started_at,completed_at,result_json,failure_code,version,expected_artifact_version,"
                                + "submission_digest,request_fingerprint,stt_request_snapshot,mm_operation_snapshot,"
                                + "canonical_target_operation_ref,canonical_target_operation_version,render_submission_snapshot) "
                                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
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
                    statement.executeUpdate();
                }
                PostgresqlMediaOutboxPublicationSource.append(connection,
                        new PostgresqlMediaOutboxPublicationSource.MediaLifecycleEventRow(
                                stableEventId("media.job.accepted", persistable.tenantId(), persistable.requestId()),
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
                    ProcessingJob existing = findByRequestInternal(persistable.tenantId(), persistable.requestId());
                    if (existing != null) {
                        verifyRequestIdentity(existing, persistable,
                                findSubmissionDigest(persistable.tenantId(), persistable.requestId()), submissionDigest);
                        verifySttRequestSnapshot(persistable, sttSnapshot);
                        verifyMmOperationSnapshot(persistable, mmSnapshot);
                        verifyRenderSubmissionSnapshot(persistable, renderSnapshot);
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

    private ProcessingJob updateInternal(
            ProcessingJob expected, ProcessingJob updated, MediaLifecycleEventIntent event) {
        ensureOpen();
        validateUpdate(expected, updated);
        requireMutableTransition(expected, updated);
        ProcessingJob persistable = sanitizeForPersistence(updated);
        if (event != null) validateCancellationRequestIntent(persistable, event);
        String sql = "UPDATE media_processing_jobs SET provider_id=?,status=?,started_at=?,completed_at=?,"
                + "result_json=?,failure_code=?,version=? WHERE tenant_id=? AND job_id=? AND version=? "
                + "AND COALESCE(expected_artifact_version,'')=?";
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
                || !payload.keySet().equals(java.util.Set.of(
                        "jobId", "cancellationRequestId", "cancellationDisposition"))
                || !job.jobId().equals(payload.get("jobId"))
                || !canonicalRequestId.equals(payload.get("cancellationRequestId"))
                || !"REQUESTED_NOT_FINAL".equals(payload.get("cancellationDisposition"))) {
            throw new IllegalArgumentException(
                    "Media cancellation-request intent must exactly match the persisted P1 request transition");
        }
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
        ensureOpen();
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT request_id,principal_id,artifact_id,job_type,provider_id,status,created_at,started_at,completed_at,"
                             + "result_json,failure_code,version,expected_artifact_version,COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                             + "canonical_target_operation_ref,canonical_target_operation_version "
                             + "FROM media_processing_jobs "
                             + "WHERE tenant_id=? AND job_id=?")) {
            statement.setString(1, tenantId);
            statement.setString(2, jobId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(read(tenantId, jobId, result)) : Optional.empty();
            }
        } catch (SQLException failure) {
            throw databaseFailure("find Media job", failure);
        }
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
                String stateName = result.getString("state");
                AttemptFinality finality = switch (stateName) {
                    case "SUCCEEDED" -> AttemptFinality.SUCCEEDED;
                    case "FAILED" -> AttemptFinality.FAILED;
                    case "NO_EFFECT_PROVEN" -> AttemptFinality.NO_EFFECT_PROVEN;
                    case "DISPATCH_INTENDED", "OUTCOME_UNKNOWN" -> AttemptFinality.UNKNOWN;
                    default -> throw new IllegalStateException("Stored Media attempt has an unknown finality state");
                };
                Map<String, Object> provenance = objectMap(result.getString("provenance_json"));
                Object provenanceValue = provenance.get("provenanceDigest");
                String provenanceDigest = provenanceValue instanceof String value ? value : "";
                Long observedAtMillis = result.getObject("observed_at") == null
                        ? null : result.getLong("observed_at");
                return Optional.of(new ProcessingAttempt(tenantId, jobId, result.getString("request_id"),
                        result.getInt("attempt_number"), result.getLong("fencing_token"),
                        result.getString("request_fingerprint"), result.getString("provider_id"),
                        result.getString("provider_operation_id"), result.getString("provider_receipt_id"),
                        finality, result.getString("result_digest"), provenanceDigest,
                        observedAtMillis == null ? null : Instant.ofEpochMilli(observedAtMillis),
                        AttemptExecutionKind.valueOf(result.getString("execution_kind")),
                        result.getString("output_slot_id")));
            }
        } catch (SQLException failure) {
            throw databaseFailure("read exact Media processing attempt", failure);
        }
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
                             + "canonical_target_operation_ref,canonical_target_operation_version "
                + "FROM media_processing_jobs "
                             + "WHERE tenant_id=? ORDER BY created_at DESC,job_id LIMIT ?")) {
            statement.setString(1, tenantId);
            statement.setInt(2, limit);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) values.add(read(tenantId, result.getString("job_id"), result));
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
                String snapshotId;
                Instant observedAt;
                try (PreparedStatement metadata = connection.prepareStatement(
                        "SELECT txid_current_snapshot()::text AS read_snapshot, clock_timestamp() AS observed_at");
                     ResultSet result = metadata.executeQuery()) {
                    if (!result.next()) {
                        connection.rollback();
                        return JobListSnapshot.unknown();
                    }
                    snapshotId = result.getString("read_snapshot");
                    Timestamp timestamp = result.getTimestamp("observed_at");
                    observedAt = timestamp == null ? null : timestamp.toInstant();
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

                List<ProcessingJob> values = new ArrayList<>();
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT job_id,request_id,principal_id,artifact_id,job_type,provider_id,status,created_at,started_at,"
                                + "completed_at,result_json,failure_code,version,expected_artifact_version,"
                                + "COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                                + "canonical_target_operation_ref,canonical_target_operation_version "
                                + "FROM media_processing_jobs WHERE tenant_id=? AND principal_id=? "
                                + "ORDER BY created_at DESC,job_id LIMIT ?")) {
                    statement.setString(1, tenantId);
                    statement.setString(2, principalId);
                    statement.setInt(3, limit);
                    try (ResultSet result = statement.executeQuery()) {
                        while (result.next()) values.add(read(tenantId, result.getString("job_id"), result));
                    }
                }
                connection.commit();
                return new JobListSnapshot(values, readVersion, observedAt);
            } catch (Exception failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtimeFailure) throw runtimeFailure;
                if (failure instanceof SQLException sqlFailure) throw sqlFailure;
                throw new SQLException("Media job-list snapshot failed", failure);
            }
        } catch (Exception failure) {
            if (failure instanceof MediaJobListUnavailableException unavailable) throw unavailable;
            throw new MediaJobListUnavailableException("Unable to read a coherent Media job-list snapshot", failure);
        }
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
                    "SELECT status,version,lease_owner,lease_token,lease_expires_at "
                            + "FROM media_processing_jobs WHERE tenant_id=? AND job_id=? FOR UPDATE")) {
                select.setString(1, expected.tenantId());
                select.setString(2, expected.jobId());
                long token;
                try (ResultSet result = select.executeQuery()) {
                    if (!result.next()
                            || result.getLong("version") != expected.version()
                            || terminal(JobStatus.valueOf(result.getString("status")))) {
                        throw new IllegalStateException("Media job cannot be leased from stale state");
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
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT tenant_id,job_id,request_id,principal_id,artifact_id,job_type,provider_id,status,"
                             + "created_at,started_at,completed_at,result_json,failure_code,version,expected_artifact_version,"
                             + "COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                             + "canonical_target_operation_ref,canonical_target_operation_version "
                             + "FROM media_processing_jobs WHERE status IN ('ACCEPTED','RUNNING') "
                             + "AND (lease_expires_at IS NULL OR lease_expires_at<=?) "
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
        return startAttemptInternal(accepted, running, lease, attemptNumber, requestFingerprint,
                AttemptExecutionKind.PROVIDER, "");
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
                                + "VALUES (?,?,?,?,?,?,?,?,'DISPATCH_INTENDED',NULL,NULL,'{}',NULL,'{}','{}',?,?,NULL,?,?)")) {
                    insert.setString(1, attempt.tenantId());
                    insert.setString(2, attempt.jobId());
                    insert.setInt(3, attempt.attemptNumber());
                    insert.setString(4, attempt.requestId());
                    if (attempt.providerId().isBlank()) insert.setNull(5, java.sql.Types.VARCHAR);
                    else insert.setString(5, attempt.providerId());
                    insert.setString(6, attempt.requestFingerprint());
                    insert.setString(7, lease.ownerId());
                    insert.setLong(8, lease.fencingToken());
                    insert.setLong(9, System.currentTimeMillis());
                    insert.setLong(10, System.currentTimeMillis());
                    insert.setString(11, executionKind.name());
                    if (outputSlotId.isBlank()) insert.setNull(12, java.sql.Types.VARCHAR);
                    else insert.setString(12, outputSlotId);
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
                + "AND a.lease_owner=? AND a.state='DISPATCH_INTENDED' "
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
        if (!lifecycleEvent.eventType().equals("media.job.completed")
                || !lifecycleEvent.tenantId().equals(expected.tenantId())
                || !lifecycleEvent.aggregateId().equals(expected.jobId())
                || lifecycleEvent.aggregateVersion() != terminalVersion
                || !Set.of("job", "processing-job").contains(lifecycleEvent.aggregateType())) {
            throw new IllegalArgumentException("recorder completion event does not match the exact job revision");
        }

        Map<String, Object> persistedResult = new java.util.LinkedHashMap<>();
        persistedResult.put("outputVersionRefs", List.of(evidence.artifactVersionRef().canonicalRef()));
        persistedResult.put("recorderRenderResult", state.mapper().convertValue(
                result, new TypeReference<Map<String, Object>>() { }));
        ProcessingJob terminal = new ProcessingJob(expected.jobId(), expected.requestId(), expected.tenantId(),
                expected.principalId(), null, JobType.RENDER, null, JobStatus.COMPLETED,
                expected.createdAt(), expected.startedAt(), now, persistedResult, "", terminalVersion,
                expected.expectedArtifactVersion(), expected.requestFingerprint(),
                expected.canonicalTargetOperationRef(), expected.canonicalTargetOperationVersion());
        ProcessingJob persistable = sanitizeForPersistence(terminal);
        String resultJson = json(persistable.result());
        String attemptResultJson = json(result);
        String resultDigest = sha256(attemptResultJson);
        String provenanceJson = json(Map.of(
                "executionKind", AttemptExecutionKind.LOCAL_RENDER.name(),
                "requestFingerprint", attempt.requestFingerprint(),
                "sourceSnapshotDigest", snapshot.sourceSnapshot().snapshotDigest(),
                "resultDigest", resultDigest));
        String observationJson = json(Map.of(
                "decoderProbeEvidence", evidence.decoderProbeEvidence(),
                "currentRightsReadback", evidence.currentRightsReadback()));
        long committedAt = System.currentTimeMillis();

        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                verifyRecorderRenderFinalizationFence(connection, expected, attempt, lease, snapshot);
                verifyRecorderRenderArtifact(connection, expected, evidence, committedAt);
                ensureNoAttemptOutputs(connection, attempt);

                try (PreparedStatement updateAttempt = connection.prepareStatement(
                        "UPDATE media_processing_attempts SET state='SUCCEEDED',result_json=?,result_digest=?,"
                                + "provenance_json=?,observation_json=?,observed_at=?,updated_at=? "
                                + "WHERE tenant_id=? AND job_id=? AND attempt_number=? AND request_id=? "
                                + "AND request_fingerprint=? AND lease_owner=? AND fencing_token=? "
                                + "AND execution_kind='LOCAL_RENDER' AND output_slot_id=? "
                                + "AND provider_operation_id IS NULL AND provider_receipt_id IS NULL "
                                + "AND state IN ('DISPATCH_INTENDED','OUTCOME_UNKNOWN')")) {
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
                        throw new IllegalStateException("recorder render attempt finality fence changed");
                    }
                }

                recordCompletedAttemptOutputs(connection, attempt, expected.principalId(),
                        List.of(evidence.artifactVersionRef()), committedAt, persistable);

                long jobUpdateAt = System.currentTimeMillis();
                try (PreparedStatement updateJob = connection.prepareStatement(
                        "UPDATE media_processing_jobs SET status='COMPLETED',completed_at=?,result_json=?,"
                                + "failure_code='',version=? WHERE tenant_id=? AND job_id=? AND request_id=? "
                                + "AND principal_id=? AND job_type='RENDER' AND status='RUNNING' AND version=? "
                                + "AND COALESCE(expected_artifact_version,'')=? AND lease_owner=? AND lease_token=? "
                                + "AND lease_expires_at>? AND canonical_target_operation_ref=? "
                                + "AND canonical_target_operation_version=1 AND render_submission_snapshot IS NOT NULL")) {
                    updateJob.setLong(1, Objects.requireNonNull(persistable.completedAt(), "completedAt").toEpochMilli());
                    updateJob.setString(2, resultJson);
                    updateJob.setLong(3, terminalVersion);
                    updateJob.setString(4, expected.tenantId());
                    updateJob.setString(5, expected.jobId());
                    updateJob.setString(6, expected.requestId());
                    updateJob.setString(7, expected.principalId());
                    updateJob.setLong(8, expected.version());
                    updateJob.setString(9, expected.expectedArtifactVersion());
                    updateJob.setString(10, lease.ownerId());
                    updateJob.setLong(11, lease.fencingToken());
                    updateJob.setLong(12, jobUpdateAt);
                    updateJob.setString(13, RenderSubmissionSnapshot.OPERATION_REF);
                    if (updateJob.executeUpdate() != 1) {
                        throw new IllegalStateException("recorder render job finality fence changed");
                    }
                }

                PostgresqlMediaLifecycleOutboxWriter.insert(
                        connection, state.mapper(), lifecycleEvent, state.lifecycleIdentifierRedactor(),
                        attempt.attemptNumber());
                verifyRecorderRenderCommitWindow(connection, expected, lease, evidence);
                connection.commit();
                return persistable;
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("commit canonical recorder render finality", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open recorder render finality transaction", failure);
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
                if (!(rawResult instanceof Map<?, ?>)) {
                    throw new SQLException("completed recorder job has no typed terminal result");
                }
                RecorderRenderResult result;
                try {
                    result = state.mapper().convertValue(rawResult, RecorderRenderResult.class);
                    validateRecorderResultJoin(job, snapshot, result);
                } catch (RuntimeException invalid) {
                    throw new SQLException("completed recorder result does not match its accepted snapshot", invalid);
                }
                List<String> outputRefs = parseCompletedOutputManifest(job).stream()
                        .map(MediaArtifactVersionReference::canonicalRef).toList();
                if (!outputRefs.equals(List.of(result.artifactVersionRef().canonicalRef()))) {
                    throw new SQLException("completed recorder result is not the exact one-slot job output manifest");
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
        boolean exactTypedInlineVisionBinding = isTypedInlineVisionV1(persistable);
        boolean completedEvent = "media.job.completed".equals(lifecycleEvent.eventType());
        boolean deferMultimodalOutputValidation = completedEvent && persistable.jobType() == JobType.MULTIMODAL;
        boolean deferVisionArtifactOutputValidation = completedEvent
                && isVisionArtifactOutputBinding(binding(persistable));
        boolean suppressUnmappedCompletionEvent = !deferMultimodalOutputValidation
                && !deferVisionArtifactOutputValidation
                && suppressUnmappedCompletionEvent(persistable, observation, lifecycleEvent, null);
        List<MediaArtifactVersionReference> completedOutputs = completedEvent && !deferMultimodalOutputValidation
                && !deferVisionArtifactOutputValidation
                && !suppressUnmappedCompletionEvent
                ? parseCompletedOutputManifest(persistable) : List.of();
        if (completedEvent && !deferMultimodalOutputValidation && !deferVisionArtifactOutputValidation
                && !suppressUnmappedCompletionEvent) {
            validateCompletedOutputMapping(persistable, completedOutputs,
                    transcriptStore != null && transcriptDraft != null && transcriptVersionRef != null
                            && !transcriptVersionRef.isBlank(), attempt, null);
            if (exactTypedInlineVisionBinding) {
                validateTypedInlineVisionValueIsNotPersisted(persistable, observation);
            }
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
                boolean exactMappedVisionArtifactOutputBinding = false;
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
                if (deferVisionArtifactOutputValidation) {
                    PersistedJobOperationBinding persistedBinding = lockPersistedJobOperationBinding(
                            connection, expected);
                    requirePersistedOperationBinding(expected, persistedBinding);
                    suppressUnmappedCompletionEvent = suppressUnmappedCompletionEvent(
                            persistable, observation, lifecycleEvent, persistedBinding);
                    if (!suppressUnmappedCompletionEvent) {
                        completedOutputs = parseCompletedOutputManifest(persistable);
                        validateCompletedOutputMapping(
                                persistable, completedOutputs, false, attempt, persistedBinding);
                        exactMappedVisionArtifactOutputBinding =
                                isVisionArtifactOutputBinding(persistedBinding);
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
                                + "AND state IN ('DISPATCH_INTENDED','OUTCOME_UNKNOWN')")) {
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
                String jobSql = "UPDATE media_processing_jobs SET provider_id=?,status=?,started_at=?,completed_at=?,"
                        + "result_json=?,failure_code=?,version=? WHERE tenant_id=? AND job_id=? AND version=? "
                        + "AND COALESCE(expected_artifact_version,'')=? AND lease_owner=? AND lease_token=? AND lease_expires_at>?"
                        + (databaseDeadline == null ? "" : " AND ? > clock_timestamp()")
                        + (exactTypedInlineVisionBinding || exactMappedMultimodalOutputBinding
                                || exactMappedVisionArtifactOutputBinding
                                ? " AND canonical_target_operation_ref=? AND canonical_target_operation_version=?"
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
                    if (exactTypedInlineVisionBinding || exactMappedMultimodalOutputBinding
                            || exactMappedVisionArtifactOutputBinding) {
                        updateJob.setString(nextParameter++, persistable.canonicalTargetOperationRef());
                        updateJob.setLong(nextParameter, persistable.canonicalTargetOperationVersion());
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
                                + "AND state IN ('DISPATCH_INTENDED','OUTCOME_UNKNOWN')")) {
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
                                + "AND state IN ('DISPATCH_INTENDED','OUTCOME_UNKNOWN')")) {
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
    public ProcessingJob reconcileExpired(
            ProcessingJob expected, ProcessingJob terminal, MediaLifecycleEvent lifecycleEvent) {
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
            case RUNNING -> terminal.status() == JobStatus.OUTCOME_UNKNOWN;
            default -> false;
        };
        if (!validRecoveryTransition) {
            throw new IllegalArgumentException(
                    "expired-job recovery may only fail undispatched jobs or mark dispatched jobs unknown");
        }
        ProcessingJob persistable = sanitizeForPersistence(terminal);
        long now = System.currentTimeMillis();
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement attemptLock = connection.prepareStatement(
                        "SELECT attempt_number,state FROM media_processing_attempts WHERE tenant_id=? AND job_id=? "
                                + "ORDER BY attempt_number DESC LIMIT 1 FOR UPDATE")) {
                    attemptLock.setString(1, expected.tenantId());
                    attemptLock.setString(2, expected.jobId());
                    try (ResultSet row = attemptLock.executeQuery()) {
                        if (row.next()) {
                            if (expected.status() != JobStatus.RUNNING) {
                                throw new IllegalStateException("accepted Media job cannot have a provider attempt");
                            }
                            String attemptState = row.getString("state");
                            if ("SUCCEEDED".equals(attemptState) || "FAILED".equals(attemptState)
                                    || "NO_EFFECT_PROVEN".equals(attemptState)) {
                                throw new IllegalStateException("durable provider finality requires exact job reconciliation");
                            }
                            try (PreparedStatement updateAttempt = connection.prepareStatement(
                                    "UPDATE media_processing_attempts SET state='OUTCOME_UNKNOWN',"
                                            + "observation_json=?,observed_at=?,updated_at=? WHERE tenant_id=? AND job_id=? "
                                            + "AND attempt_number=? AND state IN ('DISPATCH_INTENDED','OUTCOME_UNKNOWN')")) {
                                updateAttempt.setString(1, json(Map.of(
                                        "finality", "UNKNOWN", "source", "recovery", "observedAt", now)));
                                updateAttempt.setLong(2, now);
                                updateAttempt.setLong(3, now);
                                updateAttempt.setString(4, expected.tenantId());
                                updateAttempt.setString(5, expected.jobId());
                                updateAttempt.setInt(6, row.getInt("attempt_number"));
                                if (updateAttempt.executeUpdate() != 1) {
                                    throw new IllegalStateException("Media attempt recovery state changed");
                                }
                            }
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
    public ProcessingJob resolveExpiredAttempt(
            ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob terminal,
            ProviderAttemptObservation observation, MediaLifecycleEvent lifecycleEvent) {
        ensureOpen();
        validateUpdate(expected, terminal);
        if (expected.status() != JobStatus.RUNNING || !terminal(terminal.status())
                || terminal.status() == JobStatus.OUTCOME_UNKNOWN
                || observation == null || attempt == null || lifecycleEvent == null
                || !observation.query().equals(attempt.query())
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
        boolean deferVisionArtifactOutputValidation = completedEvent
                && isVisionArtifactOutputBinding(binding(persistable));
        boolean suppressUnmappedCompletionEvent = !deferMultimodalOutputValidation
                && !deferVisionArtifactOutputValidation
                && suppressUnmappedCompletionEvent(persistable, observation, lifecycleEvent, null);
        List<MediaArtifactVersionReference> completedOutputs = completedEvent && !deferMultimodalOutputValidation
                && !deferVisionArtifactOutputValidation
                && !suppressUnmappedCompletionEvent
                ? parseCompletedOutputManifest(persistable) : List.of();
        if (completedEvent && !deferMultimodalOutputValidation && !deferVisionArtifactOutputValidation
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
                boolean exactMappedVisionArtifactOutputBinding = false;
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
                if (deferVisionArtifactOutputValidation) {
                    PersistedJobOperationBinding persistedBinding = lockPersistedJobOperationBinding(
                            connection, expected);
                    requirePersistedOperationBinding(expected, persistedBinding);
                    suppressUnmappedCompletionEvent = suppressUnmappedCompletionEvent(
                            persistable, observation, lifecycleEvent, persistedBinding);
                    if (!suppressUnmappedCompletionEvent) {
                        completedOutputs = parseCompletedOutputManifest(persistable);
                        validateCompletedOutputMapping(
                                persistable, completedOutputs, false, attempt, persistedBinding);
                        exactMappedVisionArtifactOutputBinding =
                                isVisionArtifactOutputBinding(persistedBinding);
                    }
                }
                try (PreparedStatement updateAttempt = connection.prepareStatement(
                        "UPDATE media_processing_attempts SET state=?,result_json=?,result_digest=?,provenance_json=?,"
                                + "observation_json=?,observed_at=?,updated_at=? WHERE tenant_id=? AND job_id=? "
                                + "AND attempt_number=? AND fencing_token=? AND provider_operation_id=? AND provider_receipt_id=? "
                                + "AND state IN ('DISPATCH_INTENDED','OUTCOME_UNKNOWN')")) {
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
                    updateAttempt.setString(13, observation.query().providerReceiptId());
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
                                + "AND (lease_expires_at IS NULL OR lease_expires_at<=?)"
                                + (exactMappedMultimodalOutputBinding || exactMappedVisionArtifactOutputBinding
                                        ? " AND canonical_target_operation_ref=? AND canonical_target_operation_version=?"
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
                    if (exactMappedMultimodalOutputBinding || exactMappedVisionArtifactOutputBinding) {
                        updateJob.setString(13, persistable.canonicalTargetOperationRef());
                        updateJob.setLong(14, persistable.canonicalTargetOperationVersion());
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
        String sourceClassification;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT classification FROM media_artifacts WHERE tenant_id=? AND artifact_id=? FOR UPDATE")) {
            statement.setString(1, job.tenantId());
            statement.setString(2, job.artifactId());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new IllegalStateException(
                            "Canonical accepted event requires its retained source artifact classification");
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
                    || validTypedInlineVisionManifest(terminal, outputs);
            case MULTIMODAL -> validMultimodalArtifactManifest(outputs, persistedBinding);
            case RENDER -> false; // Local render finality has a dedicated owner path; provider completion is rejected.
        };
        if (!valid) {
            throw new IllegalArgumentException(
                    "completed Media artifact manifest does not match the source-defined operation output mapping");
        }
    }

    private static boolean validMultimodalArtifactManifest(
            List<MediaArtifactVersionReference> outputs, PersistedJobOperationBinding persistedBinding) {
        return isMappedMultimodalArtifactOutputBinding(persistedBinding) && outputs.size() == 1;
    }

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
            ProcessingJob terminal, List<MediaArtifactVersionReference> outputs) {
        return isTypedInlineVisionV1(terminal) && outputs.isEmpty();
    }

    private static boolean isTypedInlineVisionV1(ProcessingJob job) {
        return job.jobType() == JobType.VISION
                && Long.valueOf(1L).equals(job.canonicalTargetOperationVersion())
                && VISION_V1_TYPED_INLINE_EMPTY_OUTPUT_OPERATION_REFS.contains(
                        job.canonicalTargetOperationRef());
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
                        || terminal.jobType() == JobType.VISION && hasMappedTerminalOutputOperation(terminal);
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
                evidence.decoderProbeEvidence().evidenceRef(), evidence.currentRightsReadback().purposeBinding(),
                evidence.currentRightsReadback().sourceRightsDecisionRefs(),
                new ResultAuthorityRef("media_processing_jobs", job.tenantId(), job.jobId(), terminalVersion,
                        attempt.attemptNumber(), attempt.fencingToken()));
    }

    private static boolean sameRenderFinalization(RecorderRenderResult prior, FinalizationEvidence evidence) {
        return prior.artifactVersionRef().equals(evidence.artifactVersionRef())
                && prior.contentDigest().equals(evidence.contentDigest())
                && prior.decoderProbeEvidenceRef().equals(evidence.decoderProbeEvidence().evidenceRef())
                && prior.purposeBinding().equals(evidence.currentRightsReadback().purposeBinding())
                && prior.sourceRightsDecisionRefs().equals(
                        evidence.currentRightsReadback().sourceRightsDecisionRefs());
    }

    private void verifyRecorderRenderFinalizationFence(
            Connection connection, ProcessingJob expected, ProcessingAttempt attempt, JobLease lease,
            RenderSubmissionSnapshot expectedSnapshot) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT request_id,principal_id,job_type,status,version,lease_owner,lease_token,lease_expires_at,"
                        + "COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                        + "canonical_target_operation_ref,canonical_target_operation_version,render_submission_snapshot "
                        + "FROM media_processing_jobs WHERE tenant_id=? AND job_id=? FOR UPDATE")) {
            query.setString(1, expected.tenantId());
            query.setString(2, expected.jobId());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next() || !expected.requestId().equals(row.getString("request_id"))
                        || !expected.principalId().equals(row.getString("principal_id"))
                        || !"RENDER".equals(row.getString("job_type"))
                        || !"RUNNING".equals(row.getString("status"))
                        || row.getLong("version") != expected.version()
                        || !lease.ownerId().equals(row.getString("lease_owner"))
                        || lease.fencingToken() != row.getLong("lease_token")
                        || row.getLong("lease_expires_at") <= System.currentTimeMillis()
                        || !attempt.requestFingerprint().equals(row.getString("job_fingerprint"))
                        || !RenderSubmissionSnapshot.OPERATION_REF.equals(
                                row.getString("canonical_target_operation_ref"))
                        || row.getLong("canonical_target_operation_version") != 1L) {
                    throw new IllegalStateException("recorder render job finality fence changed");
                }
                RenderSubmissionSnapshot persisted = decodeRenderSubmissionSnapshot(
                        row.getString("render_submission_snapshot"));
                if (!expectedSnapshot.equals(persisted)) {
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
                                || "OUTCOME_UNKNOWN".equals(row.getString("state")))) {
                    throw new IllegalStateException("recorder render attempt identity or finality fence changed");
                }
            }
        }
    }

    private static void verifyRecorderRenderArtifact(
            Connection connection, ProcessingJob job, FinalizationEvidence evidence, long now) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT version_id,sha256,size_bytes FROM media_artifacts WHERE tenant_id=? AND artifact_id=? "
                        + "AND principal_id=? AND expires_at>? AND scan_status='CLEAN' FOR UPDATE")) {
            query.setString(1, job.tenantId());
            query.setString(2, evidence.artifactVersionRef().artifactId());
            query.setString(3, job.principalId());
            query.setLong(4, now);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next() || !evidence.artifactVersionRef().versionId().equals(row.getString("version_id"))
                        || !evidence.contentDigest().equals(row.getString("sha256"))
                        || row.getLong("size_bytes") < 1 || row.next()) {
                    throw new IllegalStateException(
                            "recorder output artifact is absent, unclean, expired, or has a different version/digest");
                }
            }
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
            Connection connection, ProcessingJob job, JobLease lease, FinalizationEvidence evidence)
            throws SQLException {
        long now = System.currentTimeMillis();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT lease_owner,lease_token,lease_expires_at FROM media_processing_jobs "
                        + "WHERE tenant_id=? AND job_id=? FOR UPDATE")) {
            query.setString(1, job.tenantId());
            query.setString(2, job.jobId());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next() || !lease.ownerId().equals(row.getString("lease_owner"))
                        || lease.fencingToken() != row.getLong("lease_token")
                        || row.getLong("lease_expires_at") <= now) {
                    throw new IllegalStateException("recorder render lease expired before finality commit");
                }
            }
        }
        if (!evidence.currentRightsReadback().currentAt(Instant.ofEpochMilli(now))) {
            throw new IllegalStateException("a per-source current-rights decision expired before finality commit");
        }
        // V024 source_records persists only sha256-derived source_version values and has no opaque source-version-ID
        // column. A DB join here cannot truthfully prove these opaque snapshot refs or consent scope; the runtime
        // source-rights authority must freshly revalidate each source and policy before supplying this readback.
        verifyRecorderRenderArtifact(connection, job, evidence, now);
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
            }
        }

        int outputCount = 0;
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT o.artifact_id,o.artifact_version_id,o.artifact_sha256,a.version_id,a.sha256,a.scan_status,"
                        + "a.expires_at,a.size_bytes,a.principal_id FROM media_processing_attempt_outputs o "
                        + "JOIN media_artifacts a ON a.tenant_id=o.tenant_id AND a.artifact_id=o.artifact_id "
                        + "WHERE o.tenant_id=? AND o.job_id=? AND o.attempt_number=?")) {
            query.setString(1, job.tenantId());
            query.setString(2, job.jobId());
            query.setInt(3, receipt.attemptNumber());
            try (ResultSet row = query.executeQuery()) {
                while (row.next()) {
                    outputCount++;
                    if (outputCount != 1
                            || !result.artifactVersionRef().artifactId().equals(row.getString("artifact_id"))
                            || !result.artifactVersionRef().versionId().equals(row.getString("artifact_version_id"))
                            || !result.artifactVersionRef().versionId().equals(row.getString("version_id"))
                            || !result.contentDigest().equals(row.getString("artifact_sha256"))
                            || !result.contentDigest().equals(row.getString("sha256"))
                            || !"CLEAN".equals(row.getString("scan_status"))
                            || !job.principalId().equals(row.getString("principal_id"))
                            || row.getLong("size_bytes") < 1
                            || row.getLong("expires_at") <= System.currentTimeMillis()) {
                        throw new SQLException("recorder output receipt does not match a current registered artifact");
                    }
                }
            }
        }
        if (outputCount != 1) {
            throw new SQLException("recorder result must have exactly one required registered output slot");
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
                "SELECT attempt_number,provider_id,request_id,fencing_token,state,created_at,observed_at "
                        + "FROM media_processing_attempts WHERE tenant_id=? AND job_id=? "
                        + "ORDER BY attempt_number DESC LIMIT 1")) {
            statement.setString(1, tenantId);
            statement.setString(2, jobId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                String stateName = result.getString("state");
                JobAttemptStatus status = switch (stateName) {
                    case "DISPATCH_INTENDED" -> JobAttemptStatus.DISPATCH_INTENT;
                    case "OUTCOME_UNKNOWN" -> JobAttemptStatus.OUTCOME_UNKNOWN;
                    case "SUCCEEDED" -> JobAttemptStatus.COMPLETED;
                    case "FAILED", "NO_EFFECT_PROVEN" -> JobAttemptStatus.FAILED;
                    default -> throw new IllegalStateException(
                            "Stored Media attempt has an unknown reconciliation state");
                };
                Long observed = result.getObject("observed_at") == null ? null : result.getLong("observed_at");
                return Optional.of(new JobAttempt(tenantId, jobId, result.getInt("attempt_number"),
                        result.getString("provider_id"), result.getString("request_id"),
                        result.getLong("fencing_token"), status,
                        Instant.ofEpochMilli(result.getLong("created_at")),
                        observed == null ? null : Instant.ofEpochMilli(observed), ""));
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

    private ProcessingJob byRequest(Connection connection, String tenantId, String requestId, boolean lock)
            throws SQLException {
        String sql = "SELECT job_id,request_id,principal_id,artifact_id,job_type,provider_id,status,created_at,started_at,"
                + "completed_at,result_json,failure_code,version,expected_artifact_version,"
                + "COALESCE(NULLIF(request_fingerprint,''),submission_digest) AS job_fingerprint,"
                + "canonical_target_operation_ref,canonical_target_operation_version "
                + "FROM media_processing_jobs "
                + "WHERE tenant_id=? AND request_id=?" + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, requestId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? read(tenantId, result.getString("job_id"), result) : null;
            }
        }
    }

    @Override
    public Optional<ProcessingJob> findByRequest(String tenantId, String requestId) {
        ensureOpen();
        return Optional.ofNullable(findByRequestInternal(tenantId, requestId));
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

    private void verifyRenderSubmissionSnapshot(
            Connection connection, ProcessingJob requested, RenderSubmissionSnapshot requestedSnapshot)
            throws SQLException {
        String sql = "SELECT render_submission_snapshot FROM media_processing_jobs WHERE tenant_id=? AND request_id=?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, requested.tenantId());
            statement.setString(2, requested.requestId());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new MediaJobStoreConflictException(
                            "Media request disappeared while checking its render submission snapshot");
                }
                RenderSubmissionSnapshot retained = decodeRenderSubmissionSnapshot(result.getString(1));
                if (!Objects.equals(retained, requestedSnapshot)) {
                    throw new IllegalStateException(
                            "Media request ID was reused with a different render submission snapshot");
                }
            }
        }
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

    private RenderSubmissionSnapshot decodeRenderSubmissionSnapshot(String value) {
        if (value == null) return null;
        try {
            return state.mapper().readValue(value, RenderSubmissionSnapshot.class);
        } catch (Exception failure) {
            throw new IllegalStateException("Stored Media render submission snapshot is malformed", failure);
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
        String sql = "SELECT mm_operation_snapshot FROM media_processing_jobs WHERE tenant_id=? AND request_id=?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, requested.tenantId());
            statement.setString(2, requested.requestId());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new MediaJobStoreConflictException(
                            "Media request disappeared while checking its multimodal operation snapshot");
                }
                String retained = result.getString(1);
                String replayed = encodeMmSnapshot(requestedSnapshot);
                if (!java.util.Objects.equals(retained, replayed)) {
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
        try (Connection connection = state.connection()) {
            return byRequest(connection, tenantId, requestId, false);
        } catch (SQLException failure) {
            throw databaseFailure("reconcile Media job request", failure);
        }
    }

    private String submissionDigest(Connection connection, String tenantId, String requestId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT submission_digest FROM media_processing_jobs WHERE tenant_id=? AND request_id=?")) {
            statement.setString(1, tenantId);
            statement.setString(2, requestId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new IllegalStateException("Media request digest row disappeared");
                return result.getString("submission_digest");
            }
        }
    }

    private String findSubmissionDigest(String tenantId, String requestId) {
        try (Connection connection = state.connection()) {
            return submissionDigest(connection, tenantId, requestId);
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
        String sql = "SELECT stt_request_snapshot FROM media_processing_jobs WHERE tenant_id=? AND request_id=?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, requested.tenantId());
            statement.setString(2, requested.requestId());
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
