package com.ghatana.media.provider.aws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaRecorderRenderContracts;
import com.ghatana.media.runtime.MediaJ18RenderContracts;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.CurrentRightsReadback;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.CompanionArtifactFinalizationEvidence;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.DecoderProbeEvidence;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.FinalizationEvidence;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.JobRevisionRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.PlanIdentityRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RegistrationReceiptRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RenderPurposeBinding;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.ResultAuthorityRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.SourceRightsDecisionRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.UploadReceiptIdentity;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.VerifiedCaptionWebVttCompanion;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus;
import com.ghatana.media.runtime.MediaUploadRequestFingerprint;
import com.ghatana.media.runtime.MediaJobRequestFingerprint;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobLease;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderPlanVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderProfileVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.CaptionTimingBinding;
import com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifactKind;
import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import tools.jackson.databind.json.JsonMapper;
import org.postgresql.PGConnection;
import org.junit.jupiter.api.Test;

/** Adverse-case coverage for the canonical local-render terminal store boundary. */
class PostgresqlMediaRenderFinalizationTest {
    private static final String FINGERPRINT = "a".repeat(64);
    private static final String DIGEST = "b".repeat(64);
    private static final String SOURCE_DIGEST = "sha256:" + "c".repeat(64);
    private static final String CUE_DIGEST = "sha256:" + "d".repeat(64);
    private static final String VTT_DIGEST = "e".repeat(64);
    private static final String SLOT = "final-playable-recording-v1";
    private static final String TEST_WORKSPACE_ID = "workspace-render-finalization-test";

    @Test
    void staleFenceCannotFinalizeOrChangeTheRunningJob() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            ProcessingJob accepted = renderJob("request-stale-" + UUID.randomUUID());
            RenderSubmissionSnapshot snapshot = snapshot(accepted.requestId());
            createRenderJobWithSources(store, environment, accepted, FINGERPRINT, snapshot);
            JobLease lease = store.claim(accepted, "render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = running(accepted);
            var started = store.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);
            JobLease stale = new JobLease(lease.tenantId(), lease.jobId(), lease.ownerId(),
                    lease.fencingToken() + 1, lease.expiresAt());

            assertThatThrownBy(() -> store.commitRecorderRenderFinalOutcome(
                    started.running(), started.attempt(), stale,
                    evidence(accepted, started.attempt(), snapshot, "not-registered"), completedEvent(running)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("attempt fence");
            assertThat(store.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.RUNNING);
            assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> assertThat(attempt.finality()).isEqualTo(AttemptFinality.UNKNOWN));
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void ordinaryRecorderFinalizationRejectsDeadlineAfterAcceptedAtAndRollsBack() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            ProcessingJob accepted = renderJob("request-render-expired-finalization-" + UUID.randomUUID(),
                    Instant.now().minusSeconds(5));
            RenderSubmissionSnapshot snapshot = withMaximumDuration(snapshot(accepted.requestId()), 1_000);
            createRenderJobWithSources(store, environment, accepted, FINGERPRINT, snapshot);
            insertAcceptedEvent(accepted);
            JobLease lease = store.claim(accepted, "render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = running(accepted);
            var started = store.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);

            FinalizationEvidence evidence = evidence(
                    accepted, started.attempt(), snapshot, "registered-expired-output-" + UUID.randomUUID());
            insertCleanArtifact(environment, accepted, started.attempt(),
                    evidence.artifactVersionRef().artifactId(), evidence.artifactVersionRef().versionId(),
                    DIGEST, evidence.uploadReceiptIdentity());

            assertThatThrownBy(() -> store.commitRecorderRenderFinalOutcome(
                    started.running(), started.attempt(), lease, evidence, completedEvent(running)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("deadline");
            assertThat(store.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.RUNNING);
            assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> assertThat(attempt.finality()).isEqualTo(AttemptFinality.UNKNOWN));
            assertThat(store.findRecorderRenderResult(accepted.tenantId(), accepted.jobId())).isEmpty();
            assertAttemptOutputCount(environment, accepted, 1, 0);
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void recorderFinalizationCommitWaitIsCancelledAtAcceptedDeadline() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        AtomicBoolean pauseNextCommit = new AtomicBoolean();
        AtomicBoolean cancellationObserved = new AtomicBoolean();
        AtomicBoolean commitWaitStarted = new AtomicBoolean();
        AtomicInteger armedCommitCount = new AtomicInteger();
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(
                     environment, null, cancelAtCommitDeadlineDecorator(
                             pauseNextCommit, cancellationObserved, commitWaitStarted, armedCommitCount));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            // Leave a bounded interval for the finalization transaction to reach COMMIT,
            // then let the actual accepted deadline trigger the cancellation callback.
            ProcessingJob accepted = renderJob(
                    "request-render-commit-deadline-" + UUID.randomUUID(), Instant.now().minusSeconds(7));
            RenderSubmissionSnapshot snapshot = withMaximumDuration(snapshot(accepted.requestId()), 10_000);
            createRenderJobWithSources(store, environment, accepted, FINGERPRINT, snapshot);
            insertAcceptedEvent(accepted);
            JobLease lease = store.claim(accepted, "render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = running(accepted);
            var started = store.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);
            FinalizationEvidence evidence = evidence(
                    accepted, started.attempt(), snapshot, "registered-commit-deadline-output-" + UUID.randomUUID());
            insertCleanArtifact(environment, accepted, started.attempt(),
                    evidence.artifactVersionRef().artifactId(), evidence.artifactVersionRef().versionId(),
                    DIGEST, evidence.uploadReceiptIdentity());

            pauseNextCommit.set(true);
            assertThatThrownBy(() -> store.commitRecorderRenderFinalOutcome(
                    started.running(), started.attempt(), lease, evidence, completedEvent(running)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("deadline");
            assertThat(commitWaitStarted).isTrue();
            assertThat(cancellationObserved).isTrue();
            assertThat(store.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.RUNNING);
            assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> assertThat(attempt.finality()).isEqualTo(AttemptFinality.UNKNOWN));
            assertThat(store.findRecorderRenderResult(accepted.tenantId(), accepted.jobId())).isEmpty();
            assertAttemptOutputCount(environment, accepted, 1, 0);
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void replayKeepsFirstConfirmationReceiptWhenOnlyHostObservedAtDiffers() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String requestId = "request-render-replay-observed-at-" + UUID.randomUUID();
            RenderSubmissionSnapshot firstSnapshot = snapshotWithObservedAt(requestId, Instant.now(), "principal-render");
            insertSnapshotSources(firstSnapshot);
            ProcessingJob firstCandidate = renderJob(requestId);
            ProcessingJob accepted = store.createRenderJob(firstCandidate, FINGERPRINT, firstSnapshot,
                    acceptedRenderEvent(firstCandidate), TEST_WORKSPACE_ID);

            RenderSubmissionSnapshot replaySnapshot = snapshotWithObservedAt(
                    requestId, Instant.now().plusMillis(1), "principal-render");
            ProcessingJob replayCandidate = renderJob(requestId);
            ProcessingJob replay = store.createRenderJob(replayCandidate, FINGERPRINT, replaySnapshot,
                    acceptedRenderEvent(replayCandidate), TEST_WORKSPACE_ID);

            assertThat(replay.jobId()).isEqualTo(accepted.jobId());
            assertThat(store.findRenderSubmissionSnapshot(accepted.tenantId(), accepted.jobId()))
                    .hasValueSatisfying(persisted -> {
                        assertThat(persisted.explicitConfirmation())
                                .isEqualTo(firstSnapshot.explicitConfirmation());
                        assertThat(persisted.requestFingerprint()).isEqualTo(firstSnapshot.requestFingerprint());
                        assertThat(persisted.sourceSnapshot()).isEqualTo(firstSnapshot.sourceSnapshot());
                    });
            assertThat(store.find(accepted.tenantId(), replayCandidate.jobId())).isEmpty();

            RenderSubmissionSnapshot wrongActorSnapshot = snapshotWithObservedAt(
                    requestId, Instant.now().plusMillis(2), "different-principal");
            ProcessingJob wrongActor = renderJob(requestId);
            assertThatThrownBy(() -> store.createRenderJob(
                    wrongActor, FINGERPRINT, wrongActorSnapshot, acceptedRenderEvent(wrongActor), TEST_WORKSPACE_ID))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("different render submission snapshot");
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void probeEvidenceBoundToAnotherJobCannotFinalize() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            ProcessingJob accepted = renderJob("request-probe-join-" + UUID.randomUUID());
            RenderSubmissionSnapshot snapshot = snapshot(accepted.requestId());
            createRenderJobWithSources(store, environment, accepted, FINGERPRINT, snapshot);
            JobLease lease = store.claim(accepted, "render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = running(accepted);
            var started = store.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);

            FinalizationEvidence validShape = evidence(accepted, started.attempt(), snapshot, "not-registered");
            DecoderProbeEvidence probe = validShape.decoderProbeEvidence();
            DecoderProbeEvidence crossJobProbe = new DecoderProbeEvidence(
                    probe.evidenceRef(), probe.requestId(), probe.requestFingerprint(), "another-job",
                    probe.attemptNumber(), probe.fencingToken(), probe.sourceSnapshotId(),
                    probe.sourceSnapshotDigest(), probe.exactSourceVersionRefs(), probe.resolvedPlanVersionRef(),
                    probe.renderProfileRef(), probe.renderProfileVersionRef(), probe.expectedOutputSlotRef(),
                    probe.artifactVersionRef(), probe.contentDigest(), true, true, probe.observedAt());
            FinalizationEvidence mismatched = new FinalizationEvidence(
                    validShape.artifactVersionRef(), validShape.contentDigest(),
                    validShape.uploadReceiptIdentity(), crossJobProbe,
                    validShape.currentRightsReadback());

            assertThatThrownBy(() -> store.commitRecorderRenderFinalOutcome(
                    started.running(), started.attempt(), lease, mismatched, completedEvent(running)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("joined to this render attempt");
            assertThat(store.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.RUNNING);
            assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> assertThat(attempt.finality()).isEqualTo(AttemptFinality.UNKNOWN));
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void absentExactArtifactCannotFinalizeAndLeavesNoOutputReceipt() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            ProcessingJob accepted = renderJob("request-artifact-" + UUID.randomUUID());
            RenderSubmissionSnapshot snapshot = snapshot(accepted.requestId());
            createRenderJobWithSources(store, environment, accepted, FINGERPRINT, snapshot);
            JobLease lease = store.claim(accepted, "render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = running(accepted);
            var started = store.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);

            assertThatThrownBy(() -> store.commitRecorderRenderFinalOutcome(
                    started.running(), started.attempt(), lease,
                    evidence(accepted, started.attempt(), snapshot, "missing-artifact"), completedEvent(running)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("canonical render finality")
                    .hasRootCauseMessage("recorder output upload session is absent, incomplete, or has a mismatched identity");
            assertThat(store.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.RUNNING);
            assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> assertThat(attempt.finality()).isEqualTo(AttemptFinality.UNKNOWN));
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var query = connection.prepareStatement(
                         "SELECT COUNT(*) FROM media_processing_attempt_outputs WHERE tenant_id=? AND job_id=?")) {
                query.setString(1, accepted.tenantId());
                query.setString(2, accepted.jobId());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isZero();
                }
            }
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void uploadReceiptFingerprintMustRecomputeFromPersistedRequestAndRollBackFinalization() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            ProcessingJob accepted = renderJob("request-upload-fingerprint-" + UUID.randomUUID());
            RenderSubmissionSnapshot snapshot = snapshot(accepted.requestId());
            createRenderJobWithSources(store, environment, accepted, FINGERPRINT, snapshot);
            JobLease lease = store.claim(accepted, "render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = running(accepted);
            var started = store.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);

            String artifactId = "registered-output-" + UUID.randomUUID();
            String artifactVersionId = "av1_" + UUID.randomUUID().toString().replace("-", "");
            FinalizationEvidence valid = evidence(accepted, started.attempt(), snapshot, artifactId, artifactVersionId);
            insertCleanArtifact(environment, accepted, started.attempt(), artifactId, artifactVersionId,
                    DIGEST, valid.uploadReceiptIdentity());

            String forgedFingerprint = "sha256:" + "d".repeat(64);
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var update = connection.prepareStatement(
                         "UPDATE media_upload_sessions SET request_fingerprint=? WHERE tenant_id=? AND upload_id=?")) {
                update.setString(1, forgedFingerprint);
                update.setString(2, accepted.tenantId());
                update.setString(3, valid.uploadReceiptIdentity().uploadSessionId());
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            UploadReceiptIdentity forgedReceipt = new UploadReceiptIdentity(
                    valid.uploadReceiptIdentity().uploadSessionId(),
                    valid.uploadReceiptIdentity().idempotencyKey(), forgedFingerprint);
            FinalizationEvidence forged = new FinalizationEvidence(
                    valid.artifactVersionRef(), valid.contentDigest(), forgedReceipt,
                    valid.decoderProbeEvidence(), valid.currentRightsReadback());

            assertThatThrownBy(() -> store.commitRecorderRenderFinalOutcome(
                    started.running(), started.attempt(), lease, forged, completedEvent(running)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage("persisted recorder upload fingerprint does not match its canonical request fields");
            assertThat(store.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.RUNNING);
            assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> assertThat(attempt.finality()).isEqualTo(AttemptFinality.UNKNOWN));
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var query = connection.prepareStatement(
                         "SELECT COUNT(*) FROM media_processing_attempt_outputs WHERE tenant_id=? AND job_id=?")) {
                query.setString(1, accepted.tenantId());
                query.setString(2, accepted.jobId());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isZero();
                }
            }
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void committedRecorderResultReadsBackOnlyAfterExactPersistedJoins() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            ProcessingJob accepted = renderJob("request-result-readback-" + UUID.randomUUID());
            RenderSubmissionSnapshot snapshot = snapshot(accepted.requestId());
            createRenderJobWithSources(store, environment, accepted, FINGERPRINT, snapshot);
            insertAcceptedEvent(accepted);
            JobLease lease = store.claim(accepted, "render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = running(accepted);
            var started = store.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);
            store.markRenderDispatched(started.running(), started.attempt(), lease);

            String artifactId = "registered-output-" + UUID.randomUUID();
            String artifactVersionId = "av1_" + UUID.randomUUID().toString().replace("-", "");
            FinalizationEvidence evidence = evidence(
                    accepted, started.attempt(), snapshot, artifactId, artifactVersionId);
            insertCleanArtifact(environment, accepted, started.attempt(), artifactId, artifactVersionId,
                    DIGEST, evidence.uploadReceiptIdentity());

            ProcessingJob completed = store.commitRecorderRenderFinalOutcome(
                    started.running(), started.attempt(), lease, evidence, completedEvent(running));

            assertThat(completed.status()).isEqualTo(JobStatus.COMPLETED);
            assertThat(completed.version()).isEqualTo(running.version() + 1);
            Map<?, ?> persistedRecorderResult = (Map<?, ?>) completed.result().get("recorderRenderResult");
            assertThat(persistedRecorderResult.get("schemaVersion"))
                    .isEqualTo("media.recorder.render-result.v2");
            assertThat(persistedRecorderResult.containsKey("companionArtifacts")).isTrue();
            assertThat(persistedRecorderResult.containsKey("uploadReceiptIdentity")).isFalse();
            java.util.Set<String> persistedResultKeys = new java.util.HashSet<>();
            for (Object key : persistedRecorderResult.keySet()) {
                persistedResultKeys.add(String.valueOf(key));
            }
            assertThat(persistedResultKeys).isEqualTo(java.util.Set.of(
                    "schemaVersion", "requestId", "requestFingerprint", "logicalJobId",
                    "jobRevisionRef", "sourceSnapshotId", "sourceSnapshotDigest", "exactSourceVersionRefs",
                    "resolvedPlanRef", "resolvedPlanVersionRef", "renderProfileRef",
                    "renderProfileVersionRef", "expectedOutputSlotRef", "artifactVersionRef", "contentDigest",
                    "registrationReceiptRef", "decoderProbeEvidenceRef", "purposeBinding",
                    "sourceRightsDecisionRefs", "resultAuthorityRef", "companionArtifacts"));
            assertThat((List<?>) persistedRecorderResult.get("companionArtifacts")).isEmpty();
            var expected = new MediaRecorderRenderContracts.RecorderRenderResult(
                    MediaRecorderRenderContracts.RECORDER_RENDER_RESULT_VERSION,
                    accepted.requestId(), FINGERPRINT, accepted.jobId(),
                    new JobRevisionRef(accepted.tenantId(), accepted.jobId(), completed.version()),
                    snapshot.sourceSnapshot().snapshotId(), snapshot.sourceSnapshot().snapshotDigest(),
                    snapshot.sourceSnapshot().artifactVersionRefs(),
                    new PlanIdentityRef(snapshot.resolvedPlan().tenantId(), snapshot.resolvedPlan().planId()),
                    snapshot.resolvedPlan(), snapshot.renderProfile().profileRef(), snapshot.renderProfile(),
                    snapshot.outputSlotId(), evidence.artifactVersionRef(), evidence.contentDigest(),
                    new RegistrationReceiptRef("media_processing_attempt_outputs", accepted.tenantId(),
                            accepted.jobId(), started.attempt().attemptNumber(), evidence.artifactVersionRef()),
                    evidence.uploadReceiptIdentity(),
                    evidence.decoderProbeEvidence().evidenceRef(),
                    evidence.currentRightsReadback().purposeBinding(),
                    evidence.currentRightsReadback().sourceRightsDecisionRefs(),
                    new ResultAuthorityRef("media_processing_jobs", accepted.tenantId(), accepted.jobId(),
                            completed.version(), started.attempt().attemptNumber(),
                            started.attempt().fencingToken()));

            assertThat(store.findRecorderRenderResult(accepted.tenantId(), accepted.jobId()))
                    .contains(expected);
            assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> assertThat(attempt.finality())
                            .isEqualTo(AttemptFinality.SUCCEEDED));
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var update = connection.prepareStatement(
                         "UPDATE media_upload_sessions SET metadata_json='{}' WHERE tenant_id=? AND upload_id=?")) {
                update.setString(1, accepted.tenantId());
                update.setString(2, evidence.uploadReceiptIdentity().uploadSessionId());
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            assertThatThrownBy(() -> store.findRecorderRenderResult(accepted.tenantId(), accepted.jobId()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage("persisted recorder upload fingerprint does not match its canonical request fields");
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void j18FinalizationPersistsAndReadsBackOnlyItsExactTypedProjection() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            ProcessingJob accepted = renderJob("request-j18-result-" + UUID.randomUUID());
            RenderSubmissionSnapshot snapshot = j18Snapshot(accepted.requestId(), true, true);
            createRenderJobWithSources(store, environment, accepted, FINGERPRINT, snapshot);
            insertAcceptedEvent(accepted);
            JobLease lease = store.claim(accepted, "j18-render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = running(accepted);
            var started = store.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);
            store.markRenderDispatched(started.running(), started.attempt(), lease);

            FinalizationEvidence evidence = evidenceWithCompanion(
                    accepted, started.attempt(), snapshot, "registered-j18-caption-" + UUID.randomUUID());
            insertCleanArtifact(environment, accepted, started.attempt(),
                    evidence.artifactVersionRef().artifactId(), evidence.artifactVersionRef().versionId(),
                    DIGEST, evidence.uploadReceiptIdentity());
            insertCleanCompanionArtifact(environment, accepted, started.attempt(),
                    evidence.companionArtifacts().getFirst(), "CAPTION_WEBVTT_SIDECAR");

            ProcessingJob completed = store.commitJ18MultitrackRenderFinalOutcome(
                    started.running(), started.attempt(), lease, evidence, completedEvent(running));

            assertThat(completed.status()).isEqualTo(JobStatus.COMPLETED);
            assertThat(completed.result()).isEmpty();
            assertThat(store.find(accepted.tenantId(), accepted.jobId()).orElseThrow().result()).isEmpty();
            var result = store.findJ18MultitrackRenderResult(accepted.tenantId(), accepted.jobId()).orElseThrow();
            Map<String, Object> projection = result.toJsonValue();
            assertThat(projection.get("schemaVersion"))
                    .isEqualTo(MediaJ18RenderContracts.J18_MULTITRACK_RENDER_RESULT_VERSION);
            assertThat(projection.keySet()).containsExactlyInAnyOrderElementsOf(List.of(
                    "schemaVersion", "requestId", "requestFingerprint", "logicalJobId", "jobRevisionRef",
                    "sourceSnapshotId", "sourceSnapshotDigest", "exactSourceVersionRefs", "projectRevisionRef",
                    "timelineRef", "resolvedPlanRef", "resolvedPlanVersionRef", "renderProfileRef",
                    "renderProfileVersionRef", "expectedOutputSlotRef", "artifactVersionRef", "contentDigest",
                    "registrationReceiptRef", "decoderProbeEvidenceRef", "purposeBinding",
                    "sourceRightsDecisionRefs", "resultAuthorityRef", "companionArtifacts"));
            assertThat(projection).doesNotContainKey("uploadReceiptIdentity");
            assertThat(projection.get("projectRevisionRef")).isEqualTo(Map.of(
                    "tenantId", "tenant-render", "projectId", "project-j18", "revisionId", "revision-j18"));
            assertThat(projection.get("timelineRef")).isEqualTo(Map.of(
                    "tenantId", "tenant-render", "projectId", "project-j18", "timelineId", "timeline-j18",
                    "semanticVersionId", "timeline-version-j18"));
            Map<?, ?> companionProjection = (Map<?, ?>) ((List<?>) projection.get("companionArtifacts")).getFirst();
            assertThat(companionProjection.keySet().stream().map(Object::toString).toList()).containsExactlyInAnyOrder(
                    "kind", "expectedOutputSlotRef", "tenantId", "artifactVersionRef", "contentDigest",
                    "exactCaptionSourceVersionRefs", "captionCueTimingDigest", "registrationReceiptRef");
            assertThat(companionProjection.containsKey("timingBinding")).isFalse();
            assertThat(companionProjection.get("kind")).isEqualTo("CAPTION_WEBVTT_SIDECAR");
            assertThat(companionProjection.get("tenantId")).isEqualTo("tenant-render");
            assertThat(companionProjection.get("exactCaptionSourceVersionRefs")).isEqualTo(List.of(Map.of(
                    "tenantId", "tenant-render", "artifactId", "artifact-j18-caption",
                    "versionId", "version-j18-caption")));
            assertThat(companionProjection.get("captionCueTimingDigest")).isEqualTo(CUE_DIGEST);

            assertThat(result.requestId()).isEqualTo(accepted.requestId());
            assertThat(result.requestFingerprint()).isEqualTo(FINGERPRINT);
            assertThat(result.resultAuthorityRef().attemptNumber()).isEqualTo(started.attempt().attemptNumber());
            assertThat(result.resultAuthorityRef().fencingToken()).isEqualTo(started.attempt().fencingToken());
            assertThat(result.projectRevisionRef().revisionId()).isEqualTo("revision-j18");
            assertThat(result.timelineRef().semanticVersionId()).isEqualTo("timeline-version-j18");
            assertThat(result.companionArtifacts()).hasSize(1);
            assertThat(result.companionArtifacts().getFirst().verifiedCompanion()
                    .exactOrderedCaptionSourceVersionRefs()).isEqualTo(
                            snapshot.requiredCompanionArtifacts().getFirst().exactOrderedCaptionSourceVersionRefs());
            assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> assertThat(attempt.finality()).isEqualTo(AttemptFinality.SUCCEEDED));
            assertThat(attemptOutputCount(environment, accepted, 1)).isEqualTo(2);
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var query = connection.prepareStatement(
                         "SELECT result_json FROM media_processing_attempts "
                                 + "WHERE tenant_id=? AND job_id=? AND attempt_number=?")) {
                query.setString(1, accepted.tenantId());
                query.setString(2, accepted.jobId());
                query.setInt(3, 1);
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    Map<?, ?> attemptResult = JsonMapper.builder().build().readValue(row.getString(1), Map.class);
                    assertThat(attemptResult.containsKey("uploadReceiptIdentity")).isTrue();
                    Map<?, ?> internalCompanion = (Map<?, ?>) ((List<?>) attemptResult.get("companionArtifacts")).getFirst();
                    assertThat(internalCompanion.keySet().stream().map(Object::toString).toList())
                            .contains("verifiedCompanion", "registrationReceiptRef", "uploadReceiptIdentity");
                }
            }
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void j18FinalizationRejectsMissingIndependentProbeWithoutCommittingAnyOwnerState() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            ProcessingJob accepted = renderJob("request-j18-probe-reject-" + UUID.randomUUID());
            RenderSubmissionSnapshot snapshot = j18Snapshot(accepted.requestId(), true, false);
            createRenderJobWithSources(store, environment, accepted, FINGERPRINT, snapshot);
            JobLease lease = store.claim(accepted, "j18-render-worker", Instant.now().plusSeconds(90));
            var started = store.startRenderAttempt(accepted, running(accepted), lease, 1, FINGERPRINT, SLOT);
            FinalizationEvidence valid = evidence(
                    accepted, started.attempt(), snapshot, "unregistered-j18-output-" + UUID.randomUUID());
            DecoderProbeEvidence failedProbe = new DecoderProbeEvidence(
                    valid.decoderProbeEvidence().evidenceRef(), valid.decoderProbeEvidence().requestId(),
                    valid.decoderProbeEvidence().requestFingerprint(), valid.decoderProbeEvidence().logicalJobId(),
                    valid.decoderProbeEvidence().attemptNumber(), valid.decoderProbeEvidence().fencingToken(),
                    valid.decoderProbeEvidence().sourceSnapshotId(), valid.decoderProbeEvidence().sourceSnapshotDigest(),
                    valid.decoderProbeEvidence().exactSourceVersionRefs(), valid.decoderProbeEvidence().resolvedPlanVersionRef(),
                    valid.decoderProbeEvidence().renderProfileRef(), valid.decoderProbeEvidence().renderProfileVersionRef(),
                    valid.decoderProbeEvidence().expectedOutputSlotRef(), valid.decoderProbeEvidence().artifactVersionRef(),
                    valid.decoderProbeEvidence().contentDigest(), true, false, valid.decoderProbeEvidence().observedAt());
            FinalizationEvidence evidence = new FinalizationEvidence(
                    valid.artifactVersionRef(), valid.contentDigest(), valid.uploadReceiptIdentity(), failedProbe,
                    valid.currentRightsReadback(), valid.companionArtifacts());

            assertThatThrownBy(() -> store.commitJ18MultitrackRenderFinalOutcome(
                    started.running(), started.attempt(), lease, evidence, completedEvent(started.running())))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("decode/probe");
            assertThat(store.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.RUNNING);
            assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> assertThat(attempt.finality()).isEqualTo(AttemptFinality.UNKNOWN));
            assertThat(store.findJ18MultitrackRenderResult(accepted.tenantId(), accepted.jobId())).isEmpty();
            assertThat(attemptOutputCount(environment, accepted, 1)).isZero();
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void captionRequiredFinalizationPersistsCompanionWithoutAddingPlayableOutput() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            ProcessingJob accepted = renderJob("request-caption-companion-" + UUID.randomUUID());
            RenderSubmissionSnapshot snapshot = snapshotWithCaption(accepted.requestId());
            createRenderJobWithSources(store, environment, accepted, FINGERPRINT, snapshot);
            insertAcceptedEvent(accepted);
            JobLease lease = store.claim(accepted, "render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = running(accepted);
            var started = store.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);

            FinalizationEvidence evidence = evidenceWithCompanion(
                    accepted, started.attempt(), snapshot, "registered-caption-output-" + UUID.randomUUID());
            insertCleanArtifact(environment, accepted, started.attempt(), evidence.artifactVersionRef().artifactId(),
                    evidence.artifactVersionRef().versionId(), DIGEST, evidence.uploadReceiptIdentity());
            CompanionArtifactFinalizationEvidence companion = evidence.companionArtifacts().getFirst();
            insertCleanCompanionArtifact(environment, accepted, started.attempt(), companion, "CAPTION_WEBVTT_SIDECAR");

            ProcessingJob completed = store.commitRecorderRenderFinalOutcome(
                    started.running(), started.attempt(), lease, evidence, completedEvent(running));

            assertThat(completed.status()).isEqualTo(JobStatus.COMPLETED);
            assertThat(completed.result().get("outputVersionRefs"))
                    .isEqualTo(List.of(evidence.artifactVersionRef().canonicalRef()));
            var result = store.findRecorderRenderResult(accepted.tenantId(), accepted.jobId()).orElseThrow();
            assertThat(result.companionArtifacts()).hasSize(1);
            assertThat(result.companionArtifacts().getFirst().artifactVersionRef())
                    .isEqualTo(companion.artifactVersionRef());
            assertThat(result.companionArtifacts().getFirst().verifiedCompanion().playableOutputSha256())
                    .isEqualTo(DIGEST);
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var query = connection.prepareStatement(
                         "SELECT COUNT(*) FROM media_processing_attempt_outputs WHERE tenant_id=? AND job_id=? AND attempt_number=?")) {
                query.setString(1, accepted.tenantId());
                query.setString(2, accepted.jobId());
                query.setInt(3, started.attempt().attemptNumber());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isEqualTo(2);
                }
            }

            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var delete = connection.prepareStatement(
                         "DELETE FROM media_processing_attempt_outputs WHERE tenant_id=? AND job_id=? AND attempt_number=? AND artifact_id=?")) {
                delete.setString(1, accepted.tenantId());
                delete.setString(2, accepted.jobId());
                delete.setInt(3, started.attempt().attemptNumber());
                delete.setString(4, companion.artifactVersionRef().artifactId());
                assertThat(delete.executeUpdate()).isEqualTo(1);
            }
            assertThatThrownBy(() -> store.findRecorderRenderResult(accepted.tenantId(), accepted.jobId()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage(
                            "recorder result must have the exact playable and required companion registrations");
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void requiredCaptionCompanionCannotBeOmittedOrJoinedToWrongUploadMetadata() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            ProcessingJob accepted = renderJob("request-caption-companion-required-" + UUID.randomUUID());
            RenderSubmissionSnapshot snapshot = snapshotWithCaption(accepted.requestId());
            createRenderJobWithSources(store, environment, accepted, FINGERPRINT, snapshot);
            JobLease lease = store.claim(accepted, "render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = running(accepted);
            var started = store.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);

            assertThatThrownBy(() -> store.commitRecorderRenderFinalOutcome(
                    started.running(), started.attempt(), lease,
                    evidence(accepted, started.attempt(), snapshot, "no-caption-sidecar"), completedEvent(running)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("exactly satisfy the accepted snapshot requirement");
            assertThat(store.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.RUNNING);

            FinalizationEvidence evidence = evidenceWithCompanion(
                    accepted, started.attempt(), snapshot,
                    "wrong-caption-sidecar-kind-" + UUID.randomUUID(), "WRONG_COMPANION_KIND");
            insertCleanArtifact(environment, accepted, started.attempt(), evidence.artifactVersionRef().artifactId(),
                    evidence.artifactVersionRef().versionId(), DIGEST, evidence.uploadReceiptIdentity());
            insertCleanCompanionArtifact(environment, accepted, started.attempt(),
                    evidence.companionArtifacts().getFirst(), "WRONG_COMPANION_KIND");
            assertThatThrownBy(() -> store.commitRecorderRenderFinalOutcome(
                    started.running(), started.attempt(), lease, evidence, completedEvent(running)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage("recorder upload metadata does not bind exact companionKind");
            assertThat(store.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.RUNNING);
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var query = connection.prepareStatement(
                         "SELECT COUNT(*) FROM media_processing_attempt_outputs WHERE tenant_id=? AND job_id=? AND attempt_number=?")) {
                query.setString(1, accepted.tenantId());
                query.setString(2, accepted.jobId());
                query.setInt(3, started.attempt().attemptNumber());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isZero();
                }
            }
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void outputPolicyRejectsClassificationDowngradeAndOverlongExpiry() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            ProcessingJob classificationJob = renderJob("request-output-classification-" + UUID.randomUUID());
            RenderSubmissionSnapshot classificationSnapshot = snapshot(
                    classificationJob.requestId(), "source-confidential-" + UUID.randomUUID());
            createRenderJobWithSources(store, environment, classificationJob, FINGERPRINT, classificationSnapshot);
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var update = connection.prepareStatement(
                         "UPDATE media_artifacts SET classification='CONFIDENTIAL' WHERE tenant_id=? AND artifact_id=?")) {
                update.setString(1, classificationJob.tenantId());
                update.setString(2, classificationSnapshot.sourceSnapshot().artifactVersionRefs().getFirst().artifactId());
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            JobLease classificationLease = store.claim(
                    classificationJob, "render-worker", Instant.now().plusSeconds(90));
            ProcessingJob classificationRunning = running(classificationJob);
            var classificationAttempt = store.startRenderAttempt(
                    classificationJob, classificationRunning, classificationLease, 1, FINGERPRINT, SLOT);
            FinalizationEvidence downgradedOutput = evidence(
                    classificationJob, classificationAttempt.attempt(), classificationSnapshot,
                    "downgraded-output-" + UUID.randomUUID());
            insertCleanArtifact(environment, classificationJob, classificationAttempt.attempt(),
                    downgradedOutput.artifactVersionRef().artifactId(), downgradedOutput.artifactVersionRef().versionId(),
                    DIGEST, downgradedOutput.uploadReceiptIdentity());
            assertThatThrownBy(() -> store.commitRecorderRenderFinalOutcome(
                    classificationAttempt.running(), classificationAttempt.attempt(), classificationLease,
                    downgradedOutput, completedEvent(classificationRunning)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage("recorder output upload session does not describe the exact registered artifact");

            ProcessingJob expiryJob = renderJob("request-output-expiry-" + UUID.randomUUID());
            RenderSubmissionSnapshot expirySnapshot = snapshot(
                    expiryJob.requestId(), "source-short-lived-" + UUID.randomUUID());
            createRenderJobWithSources(store, environment, expiryJob, FINGERPRINT, expirySnapshot);
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var update = connection.prepareStatement(
                         "UPDATE media_artifacts SET expires_at=? WHERE tenant_id=? AND artifact_id=?")) {
                update.setLong(1, Instant.now().plus(Duration.ofHours(1)).toEpochMilli());
                update.setString(2, expiryJob.tenantId());
                update.setString(3, expirySnapshot.sourceSnapshot().artifactVersionRefs().getFirst().artifactId());
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            JobLease expiryLease = store.claim(expiryJob, "render-worker", Instant.now().plusSeconds(90));
            ProcessingJob expiryRunning = running(expiryJob);
            var expiryAttempt = store.startRenderAttempt(expiryJob, expiryRunning, expiryLease, 1, FINGERPRINT, SLOT);
            FinalizationEvidence overlongOutput = evidence(
                    expiryJob, expiryAttempt.attempt(), expirySnapshot,
                    "overlong-output-" + UUID.randomUUID(), "opaque-output-version-1", "f".repeat(64));
            insertCleanArtifact(environment, expiryJob, expiryAttempt.attempt(),
                    overlongOutput.artifactVersionRef().artifactId(), overlongOutput.artifactVersionRef().versionId(),
                    "f".repeat(64), overlongOutput.uploadReceiptIdentity());
            assertThatThrownBy(() -> store.commitRecorderRenderFinalOutcome(
                    expiryAttempt.running(), expiryAttempt.attempt(), expiryLease,
                    overlongOutput, completedEvent(expiryRunning)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage("recorder output upload session does not describe the exact registered artifact");
            assertThat(store.find(classificationJob.tenantId(), classificationJob.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.RUNNING);
            assertThat(store.find(expiryJob.tenantId(), expiryJob.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.RUNNING);
            assertThat(attemptOutputCount(
                    environment, classificationJob, classificationAttempt.attempt().attemptNumber())).isZero();
            assertThat(attemptOutputCount(environment, expiryJob, expiryAttempt.attempt().attemptNumber())).isZero();
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void exactCompletedUploadReceiptDoesNotPromoteUnknownRenderOutcome() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore jobs = new PostgresqlMediaJobStore();
             S3PostgresqlMediaArtifactStore artifacts = new S3PostgresqlMediaArtifactStore()) {
            ProcessingJob accepted = renderJob("request-unknown-upload-receipt-" + UUID.randomUUID());
            RenderSubmissionSnapshot snapshot = snapshot(accepted.requestId());
            createRenderJobWithSources(jobs, environment, accepted, FINGERPRINT, snapshot);
            JobLease lease = jobs.claim(accepted, "render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = running(accepted);
            var started = jobs.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);

            String artifactId = "registered-output-" + UUID.randomUUID();
            String artifactVersionId = "av1_" + UUID.randomUUID().toString().replace("-", "");
            FinalizationEvidence evidence = evidence(
                    accepted, started.attempt(), snapshot, artifactId, artifactVersionId);
            insertCleanArtifact(environment, accepted, started.attempt(), artifactId, artifactVersionId,
                    DIGEST, evidence.uploadReceiptIdentity());
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var insert = connection.prepareStatement(
                         "INSERT INTO media_artifact_format_verifications "
                                 + "(tenant_id,upload_id,artifact_id,policy_version,state,claimed_file_name,"
                                 + "claimed_content_type,detected_format,detail,checked_at) VALUES (?,?,?,?,?,?,?,?,?,?)")) {
                insert.setString(1, accepted.tenantId());
                insert.setString(2, evidence.uploadReceiptIdentity().uploadSessionId());
                insert.setString(3, artifactId);
                insert.setString(4, "test-fixture-v1");
                insert.setString(5, "SIGNATURE_MATCH");
                insert.setString(6, artifactId + ".mp4");
                insert.setString(7, "video/mp4");
                insert.setString(8, "video/mp4");
                insert.setString(9, "fixture represents an already admitted upload");
                insert.setLong(10, System.currentTimeMillis());
                assertThat(insert.executeUpdate()).isEqualTo(1);
            }

            ProcessingJob unknown = new ProcessingJob(
                    started.running().jobId(), started.running().requestId(), started.running().tenantId(),
                    started.running().principalId(), null, JobType.RENDER, null, JobStatus.OUTCOME_UNKNOWN,
                    started.running().createdAt(), started.running().startedAt(), null, Map.of(),
                    "RENDER_OUTCOME_UNKNOWN", started.running().version() + 1, "", FINGERPRINT,
                    RenderSubmissionSnapshot.OPERATION_REF, 1L);
            MediaLifecycleEvent unknownEvent = new MediaLifecycleEvent(
                    "media:render-attempt:unknown:" + unknown.jobId(), "MEDIA_JOB_OUTCOME_UNKNOWN",
                    unknown.tenantId(), unknown.principalId(), unknown.requestId(), unknown.requestId(),
                    "job", unknown.jobId(), unknown.version(), "INTERNAL", Instant.now(), Map.of());
            jobs.markOutcomeUnknown(started.running(), started.attempt(), unknown,
                    Map.of("possibleEffect", true), unknownEvent);

            var uploadReceipt = artifacts.findUploadReceipt(
                    accepted.tenantId(), accepted.principalId(), evidence.uploadReceiptIdentity().idempotencyKey());
            assertThat(uploadReceipt).isPresent();
            assertThat(uploadReceipt.orElseThrow().session().status()).isEqualTo(UploadStatus.COMPLETED);
            assertThat(uploadReceipt.orElseThrow().artifact()).isPresent();
            assertThat(jobs.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(jobs.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> assertThat(attempt.finality()).isEqualTo(AttemptFinality.UNKNOWN));
            assertThat(jobs.findRecorderRenderResult(accepted.tenantId(), accepted.jobId())).isEmpty();
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void unknownRenderReconciliationUsesANewJobFenceAndPreservesTheOriginalEffectFence() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore jobs = new PostgresqlMediaJobStore();
             PostgresqlMediaJobStore reconcilerA = new PostgresqlMediaJobStore();
             PostgresqlMediaJobStore reconcilerB = new PostgresqlMediaJobStore();
             S3PostgresqlMediaArtifactStore artifacts = new S3PostgresqlMediaArtifactStore()) {
            ProcessingJob accepted = renderJob("request-reconcile-unknown-" + UUID.randomUUID());
            RenderSubmissionSnapshot snapshot = snapshotWithCaption(accepted.requestId());
            createRenderJobWithSources(jobs, environment, accepted, FINGERPRINT, snapshot);
            insertAcceptedEvent(accepted);
            JobLease originalLease = jobs.claim(accepted, "render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = running(accepted);
            var started = jobs.startRenderAttempt(accepted, running, originalLease, 1, FINGERPRINT, SLOT);

            String artifactId = "registered-output-" + UUID.randomUUID();
            String artifactVersionId = "av1_" + UUID.randomUUID().toString().replace("-", "");
            FinalizationEvidence uploadIdentity = evidenceWithCompanionForPlayable(
                    accepted, started.attempt(), snapshot, artifactId, artifactVersionId,
                    "registered-companion-output-" + UUID.randomUUID(), "CAPTION_WEBVTT_SIDECAR");
            insertCleanArtifact(environment, accepted, started.attempt(), artifactId, artifactVersionId,
                    DIGEST, uploadIdentity.uploadReceiptIdentity());
            insertCleanCompanionArtifact(environment, accepted, started.attempt(),
                    uploadIdentity.companionArtifacts().getFirst(), "CAPTION_WEBVTT_SIDECAR");
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var insert = connection.prepareStatement(
                         "INSERT INTO media_artifact_format_verifications "
                                 + "(tenant_id,upload_id,artifact_id,policy_version,state,claimed_file_name,"
                                 + "claimed_content_type,detected_format,detail,checked_at) VALUES (?,?,?,?,?,?,?,?,?,?)")) {
                insert.setString(1, accepted.tenantId());
                insert.setString(2, uploadIdentity.uploadReceiptIdentity().uploadSessionId());
                insert.setString(3, artifactId);
                insert.setString(4, "test-fixture-v1");
                insert.setString(5, "SIGNATURE_MATCH");
                insert.setString(6, artifactId + ".mp4");
                insert.setString(7, "video/mp4");
                insert.setString(8, "video/mp4");
                insert.setString(9, "fixture represents an already admitted upload");
                insert.setLong(10, System.currentTimeMillis());
                assertThat(insert.executeUpdate()).isEqualTo(1);
            }
            // Probe after artifact registration and re-resolve rights only after the ambiguous outcome.
            FinalizationEvidence evidence = refreshedEvidenceWithCompanion(
                    accepted, started.attempt(), snapshot, uploadIdentity);
            assertThat(evidence.decoderProbeEvidence().observedAt())
                    .isAfterOrEqualTo(Instant.now().minusSeconds(1));
            assertThat(artifacts.findUploadReceipt(
                    accepted.tenantId(), accepted.principalId(), evidence.uploadReceiptIdentity().idempotencyKey()))
                    .isPresent();

            ProcessingJob unknown = new ProcessingJob(
                    started.running().jobId(), started.running().requestId(), started.running().tenantId(),
                    started.running().principalId(), null, JobType.RENDER, null, JobStatus.OUTCOME_UNKNOWN,
                    started.running().createdAt(), started.running().startedAt(), null, Map.of(),
                    "RENDER_OUTCOME_UNKNOWN", started.running().version() + 1, "", FINGERPRINT,
                    RenderSubmissionSnapshot.OPERATION_REF, 1L);
            MediaLifecycleEvent unknownEvent = new MediaLifecycleEvent(
                    "media:render-attempt:unknown:" + unknown.jobId(), "MEDIA_JOB_OUTCOME_UNKNOWN",
                    unknown.tenantId(), unknown.principalId(), unknown.requestId(), unknown.requestId(),
                    "job", unknown.jobId(), unknown.version(), "INTERNAL", Instant.now(), Map.of());
            jobs.markOutcomeUnknown(started.running(), started.attempt(), unknown,
                    Map.of("possibleEffect", true), unknownEvent);
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var expire = connection.prepareStatement(
                         "UPDATE media_processing_jobs SET lease_expires_at=? WHERE tenant_id=? AND job_id=?")) {
                expire.setLong(1, System.currentTimeMillis() - 1);
                expire.setString(2, accepted.tenantId());
                expire.setString(3, accepted.jobId());
                assertThat(expire.executeUpdate()).isEqualTo(1);
            }

            assertThatThrownBy(() -> jobs.commitRecorderRenderFinalOutcome(
                    started.running(), started.attempt(), originalLease, evidence, completedEvent(running)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("finality fence changed");

            JobLease firstReconciliationLease = reconcilerA.claimUnknownRecorderRenderReconciliation(
                    unknown, "media-recorder-render-reconcile-test-a", Instant.now().plusSeconds(90));
            assertThat(reconcilerA.unknownRecorderRenderReconciliationLeaseValid(firstReconciliationLease)).isTrue();
            assertThat(reconcilerA.leaseValid(firstReconciliationLease)).isFalse();
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var expire = connection.prepareStatement(
                         "UPDATE media_processing_jobs SET lease_expires_at=? WHERE tenant_id=? AND job_id=?")) {
                expire.setLong(1, System.currentTimeMillis() - 1);
                expire.setString(2, accepted.tenantId());
                expire.setString(3, accepted.jobId());
                assertThat(expire.executeUpdate()).isEqualTo(1);
            }
            JobLease currentReconciliationLease = reconcilerB.claimUnknownRecorderRenderReconciliation(
                    unknown, "media-recorder-render-reconcile-test-b", Instant.now().plusSeconds(90));
            assertThat(currentReconciliationLease.fencingToken())
                    .isGreaterThan(firstReconciliationLease.fencingToken())
                    .isGreaterThan(started.attempt().fencingToken());
            assertThat(reconcilerA.unknownRecorderRenderReconciliationLeaseValid(firstReconciliationLease)).isFalse();
            assertThat(reconcilerB.unknownRecorderRenderReconciliationLeaseValid(currentReconciliationLease)).isTrue();

            assertThatThrownBy(() -> reconcilerA.commitReconciledRecorderRenderFinalOutcome(
                    unknown, started.attempt(), firstReconciliationLease, evidence, completedEvent(unknown)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("reconciliation lease fence changed");
            assertThat(reconcilerB.findRecorderRenderResult(accepted.tenantId(), accepted.jobId())).isEmpty();

            UploadReceiptIdentity mismatchedReceipt = new UploadReceiptIdentity(
                    evidence.uploadReceiptIdentity().uploadSessionId(),
                    evidence.uploadReceiptIdentity().idempotencyKey(), "sha256:" + "0".repeat(64));
            FinalizationEvidence mismatchedEvidence = new FinalizationEvidence(
                    evidence.artifactVersionRef(), evidence.contentDigest(), mismatchedReceipt,
                    evidence.decoderProbeEvidence(), evidence.currentRightsReadback(),
                    evidence.companionArtifacts());
            setUploadRequestFingerprint(environment, accepted.tenantId(),
                    mismatchedReceipt.uploadSessionId(), mismatchedReceipt.requestFingerprint());
            assertThatThrownBy(() -> reconcilerB.commitReconciledRecorderRenderFinalOutcome(
                    unknown, started.attempt(), currentReconciliationLease, mismatchedEvidence,
                    completedEvent(unknown)))
                    .hasRootCauseMessage(
                            "persisted recorder upload fingerprint does not match its canonical request fields");
            setUploadRequestFingerprint(environment, accepted.tenantId(),
                    evidence.uploadReceiptIdentity().uploadSessionId(),
                    evidence.uploadReceiptIdentity().requestFingerprint());
            assertThat(reconcilerB.findRecorderRenderResult(accepted.tenantId(), accepted.jobId())).isEmpty();

            ProcessingJob completed = reconcilerB.commitReconciledRecorderRenderFinalOutcome(
                    unknown, started.attempt(), currentReconciliationLease, evidence, completedEvent(unknown));
            assertThat(completed.status()).isEqualTo(JobStatus.COMPLETED);
            assertThat(completed.version()).isEqualTo(unknown.version() + 1);
            assertThat(reconcilerB.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> {
                        assertThat(attempt.finality()).isEqualTo(AttemptFinality.SUCCEEDED);
                        assertThat(attempt.fencingToken()).isEqualTo(started.attempt().fencingToken());
                    });
            var result = reconcilerB.findRecorderRenderResult(accepted.tenantId(), accepted.jobId()).orElseThrow();
            assertThat(result.artifactVersionRef()).isEqualTo(evidence.artifactVersionRef());
            assertThat(result.expectedOutputSlotRef()).isEqualTo(snapshot.outputSlotId());
            assertThat(result.uploadReceiptIdentity()).isEqualTo(evidence.uploadReceiptIdentity());
            assertThat(result.companionArtifacts()).hasSize(1);
            assertThat(result.resultAuthorityRef().fencingToken()).isEqualTo(started.attempt().fencingToken());
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var query = connection.prepareStatement(
                         "SELECT lease_owner,lease_token FROM media_processing_jobs WHERE tenant_id=? AND job_id=?")) {
                query.setString(1, accepted.tenantId());
                query.setString(2, accepted.jobId());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString("lease_owner")).isEqualTo(currentReconciliationLease.ownerId());
                    assertThat(row.getLong("lease_token")).isEqualTo(currentReconciliationLease.fencingToken());
                }
            }
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void reconciledRecorderFinalizationRejectsDeadlineAfterOriginalAcceptedAt() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore jobs = new PostgresqlMediaJobStore()) {
            ProcessingJob accepted = renderJob("request-reconcile-expired-deadline-" + UUID.randomUUID(),
                    Instant.now().minusSeconds(5));
            RenderSubmissionSnapshot snapshot = withMaximumDuration(snapshot(accepted.requestId()), 1_000);
            createRenderJobWithSources(jobs, environment, accepted, FINGERPRINT, snapshot);
            insertAcceptedEvent(accepted);
            JobLease originalLease = jobs.claim(accepted, "render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = running(accepted);
            var started = jobs.startRenderAttempt(accepted, running, originalLease, 1, FINGERPRINT, SLOT);

            FinalizationEvidence registered = evidence(
                    accepted, started.attempt(), snapshot, "registered-expired-reconciled-output-" + UUID.randomUUID());
            insertCleanArtifact(environment, accepted, started.attempt(),
                    registered.artifactVersionRef().artifactId(), registered.artifactVersionRef().versionId(),
                    DIGEST, registered.uploadReceiptIdentity());
            FinalizationEvidence evidence = evidence(
                    accepted, started.attempt(), snapshot,
                    registered.artifactVersionRef().artifactId(), registered.artifactVersionRef().versionId());

            ProcessingJob unknown = new ProcessingJob(
                    started.running().jobId(), started.running().requestId(), started.running().tenantId(),
                    started.running().principalId(), null, JobType.RENDER, null, JobStatus.OUTCOME_UNKNOWN,
                    started.running().createdAt(), started.running().startedAt(), null, Map.of(),
                    "RENDER_OUTCOME_UNKNOWN", started.running().version() + 1, "", FINGERPRINT,
                    RenderSubmissionSnapshot.OPERATION_REF, 1L);
            MediaLifecycleEvent unknownEvent = new MediaLifecycleEvent(
                    "media:render-deadline-unknown:" + unknown.jobId(), "MEDIA_JOB_OUTCOME_UNKNOWN",
                    unknown.tenantId(), unknown.principalId(), unknown.requestId(), unknown.requestId(),
                    "job", unknown.jobId(), unknown.version(), "INTERNAL", Instant.now(), Map.of());
            jobs.markOutcomeUnknown(started.running(), started.attempt(), unknown,
                    Map.of("possibleEffect", true), unknownEvent);
            expireJobLease(environment, accepted);
            JobLease reconciliationLease = jobs.claimUnknownRecorderRenderReconciliation(
                    unknown, "render-deadline-reconciler", Instant.now().plusSeconds(90));

            assertThatThrownBy(() -> jobs.commitReconciledRecorderRenderFinalOutcome(
                    unknown, started.attempt(), reconciliationLease, evidence, completedEvent(unknown)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("deadline");
            assertThat(jobs.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(jobs.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> assertThat(attempt.finality()).isEqualTo(AttemptFinality.UNKNOWN));
            assertThat(jobs.findRecorderRenderResult(accepted.tenantId(), accepted.jobId())).isEmpty();
            assertAttemptOutputCount(environment, accepted, 1, 0);
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void currentRightsReadbackRejectsReorderedPerSourceOwnerDecisions() {
        Instant now = Instant.now();
        RenderSourceArtifactVersionRef sourceA = new RenderSourceArtifactVersionRef(
                "tenant-render", "artifact-a", "version-a");
        RenderSourceArtifactVersionRef sourceB = new RenderSourceArtifactVersionRef(
                "tenant-render", "artifact-b", "version-b");
        RenderPurposeBinding purpose = new RenderPurposeBinding("media.recording.render", "purpose-render");

        assertThatThrownBy(() -> new CurrentRightsReadback(
                MediaRecorderRenderContracts.CURRENT_RIGHTS_READBACK_VERSION,
                purpose, "request-render", FINGERPRINT, "job-render", 1, 1,
                "snapshot-render", SOURCE_DIGEST, List.of(sourceA, sourceB),
                List.of(
                        new SourceRightsDecisionRef("owner-authority", "decision-b", sourceB,
                                purpose.purpose(), now, now.plusSeconds(60), 3),
                        new SourceRightsDecisionRef("owner-authority", "decision-a", sourceA,
                                purpose.purpose(), now, now.plusSeconds(60), 2)),
                new RenderPlanVersionRef("tenant-render", "plan-render", SOURCE_DIGEST),
                "profile-render", "profile-version-render", SLOT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exact snapshot source order");
    }

    private static HttpServer server() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        return server;
    }

    private static ProcessingJob renderJob(String requestId) {
        return renderJob(requestId, Instant.now());
    }

    private static ProcessingJob renderJob(String requestId, Instant createdAt) {
        return new ProcessingJob("job-render-" + UUID.randomUUID(), requestId,
                "tenant-render", "principal-render", null, JobType.RENDER, null, JobStatus.ACCEPTED,
                createdAt, null, null, Map.of(), "", 1, "", FINGERPRINT,
                RenderSubmissionSnapshot.OPERATION_REF, 1L);
    }

    private static void expireJobLease(Map<String, String> environment, ProcessingJob job) throws Exception {
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
             var update = connection.prepareStatement(
                     "UPDATE media_processing_jobs SET lease_expires_at=? WHERE tenant_id=? AND job_id=?")) {
            update.setLong(1, System.currentTimeMillis() - 1);
            update.setString(2, job.tenantId());
            update.setString(3, job.jobId());
            assertThat(update.executeUpdate()).isEqualTo(1);
        }
    }

    private static void assertAttemptOutputCount(
            Map<String, String> environment, ProcessingJob job, int attemptNumber, long expected) throws Exception {
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
             var query = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_processing_attempt_outputs "
                             + "WHERE tenant_id=? AND job_id=? AND attempt_number=?")) {
            query.setString(1, job.tenantId());
            query.setString(2, job.jobId());
            query.setInt(3, attemptNumber);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getLong(1)).isEqualTo(expected);
            }
        }
    }

    private static UnaryOperator<Connection> cancelAtCommitDeadlineDecorator(
            AtomicBoolean pauseNextCommit, AtomicBoolean cancellationObserved, AtomicBoolean commitWaitStarted,
            AtomicInteger armedCommitCount) {
        return connection -> (Connection) Proxy.newProxyInstance(
                PostgresqlMediaRenderFinalizationTest.class.getClassLoader(),
                new Class<?>[] {Connection.class, PGConnection.class},
                (proxy, method, arguments) -> {
                    if ("unwrap".equals(method.getName()) && arguments != null && arguments.length == 1
                            && arguments[0] == PGConnection.class) {
                        return proxy;
                    }
                    if ("isWrapperFor".equals(method.getName()) && arguments != null && arguments.length == 1
                            && arguments[0] == PGConnection.class) {
                        return true;
                    }
                    if ("cancelQuery".equals(method.getName())) {
                        cancellationObserved.set(true);
                        return null;
                    }
                    if ("commit".equals(method.getName()) && pauseNextCommit.get()
                            && armedCommitCount.incrementAndGet() >= 2
                            && pauseNextCommit.compareAndSet(true, false)) {
                        commitWaitStarted.set(true);
                        long timeoutNanos = java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
                        long stopAt = System.nanoTime() + timeoutNanos;
                        while (!cancellationObserved.get() && System.nanoTime() < stopAt) {
                            Thread.sleep(5);
                        }
                        if (!cancellationObserved.get()) {
                            throw new SQLException("test commit was not canceled by its deadline", "HYT00");
                        }
                        throw new SQLException("test commit canceled by its deadline", "57014");
                    }
                    try {
                        return method.invoke(connection, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private static ProcessingJob createRenderJobWithSources(
            PostgresqlMediaJobStore store, Map<String, String> environment, ProcessingJob job,
            String submissionDigest, RenderSubmissionSnapshot snapshot) throws Exception {
        insertSnapshotSources(snapshot);
        return store.createRenderJob(job, submissionDigest, snapshot, acceptedRenderEvent(job), TEST_WORKSPACE_ID);
    }

    private static void insertSnapshotSources(RenderSubmissionSnapshot snapshot) throws Exception {
        long createdAt = System.currentTimeMillis();
        long expiresAt = createdAt + Duration.ofDays(2).toMillis();
        MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
        try (var connection = state.connection();
             var insert = connection.prepareStatement(
                     "INSERT INTO media_artifacts (tenant_id,artifact_id,principal_id,file_name,content_type,size_bytes,"
                             + "version_id,sha256,object_reference,classification,created_at,expires_at,metadata_json,scan_status,workspace_id) "
                             + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            for (RenderSourceArtifactVersionRef source : snapshot.sourceSnapshot().artifactVersionRefs().stream()
                    .distinct().toList()) {
                insert.setString(1, source.tenantId());
                insert.setString(2, source.artifactId());
                insert.setString(3, "source-principal");
                insert.setString(4, "source-" + source.artifactId() + ".bin");
                insert.setString(5, "application/octet-stream");
                // Preserve the source SHA used by these fixtures while satisfying the
                // tenant/hash/size deduplication constraint for distinct source rows.
                insert.setLong(6, sourceFixtureSizeBytes(source));
                insert.setString(7, source.versionId());
                insert.setString(8, DIGEST);
                insert.setString(9, "s3://media-render-finalization-test/source-" + source.artifactId());
                insert.setString(10, "INTERNAL");
                insert.setLong(11, createdAt);
                insert.setLong(12, expiresAt);
                insert.setString(13, "{}");
                insert.setString(14, "CLEAN");
                insert.setString(15, TEST_WORKSPACE_ID);
                insert.addBatch();
            }
            int[] counts = insert.executeBatch();
            assertThat(counts).hasSize(snapshot.sourceSnapshot().artifactVersionRefs().stream().distinct().toList().size());
            for (int count : counts) {
                assertThat(count == 1 || count == java.sql.Statement.SUCCESS_NO_INFO).isTrue();
            }
        } finally {
            state.release();
        }
    }

    private static MediaLifecycleEvent acceptedRenderEvent(ProcessingJob job) {
        return new MediaLifecycleEvent(
                "media:media.job.accepted:" + job.jobId() + ":" + job.version(),
                "media.job.accepted", job.tenantId(), job.principalId(), job.requestId(), job.requestId(),
                "processing-job", job.jobId(), job.version(), "RESTRICTED", job.createdAt(),
                Map.of("jobId", job.jobId(), "operationRef", "media.operation-slice.submit-job",
                        "admissionState", "ACCEPTED"));
    }

    private static long sourceFixtureSizeBytes(RenderSourceArtifactVersionRef source) {
        String identity = source.tenantId() + "\n" + source.artifactId() + "\n" + source.versionId();
        try {
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(identity.getBytes(StandardCharsets.UTF_8)));
            long hashPrefix = Long.parseLong(digest.substring(0, 12), 16);
            return 64L + hashPrefix % (256L * 1024 * 1024 - 64L);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable in the test runtime", impossible);
        }
    }

    private static long attemptOutputCount(
            Map<String, String> environment, ProcessingJob job, int attemptNumber) throws Exception {
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
             var query = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_processing_attempt_outputs WHERE tenant_id=? AND job_id=? AND attempt_number=?")) {
            query.setString(1, job.tenantId());
            query.setString(2, job.jobId());
            query.setInt(3, attemptNumber);
            try (var row = query.executeQuery()) {
                if (!row.next()) throw new IllegalStateException("attempt output count query returned no row");
                return row.getLong(1);
            }
        }
    }

    private static ProcessingJob running(ProcessingJob accepted) {
        return new ProcessingJob(accepted.jobId(), accepted.requestId(), accepted.tenantId(),
                accepted.principalId(), null, JobType.RENDER, null, JobStatus.RUNNING,
                accepted.createdAt(), Instant.now(), null, Map.of(), "", accepted.version() + 1, "", FINGERPRINT,
                RenderSubmissionSnapshot.OPERATION_REF, 1L);
    }

    private static FinalizationEvidence evidence(
            ProcessingJob job, ProcessingAttempt attempt, RenderSubmissionSnapshot snapshot, String artifactId) {
        return evidence(job, attempt, snapshot, artifactId, "opaque-output-version-1");
    }

    private static FinalizationEvidence evidence(
            ProcessingJob job, ProcessingAttempt attempt, RenderSubmissionSnapshot snapshot, String artifactId,
            String artifactVersionId) {
        return evidence(job, attempt, snapshot, artifactId, artifactVersionId, DIGEST);
    }

    private static FinalizationEvidence evidence(
            ProcessingJob job, ProcessingAttempt attempt, RenderSubmissionSnapshot snapshot, String artifactId,
            String artifactVersionId, String contentDigest) {
        Instant now = Instant.now();
        MediaArtifactVersionReference output = new MediaArtifactVersionReference(artifactId, artifactVersionId);
        DecoderProbeEvidence probe = new DecoderProbeEvidence(
                "decoder-probe-ref", attempt.requestId(), FINGERPRINT, attempt.jobId(),
                attempt.attemptNumber(), attempt.fencingToken(),
                snapshot.sourceSnapshot().snapshotId(), snapshot.sourceSnapshot().snapshotDigest(),
                snapshot.sourceSnapshot().artifactVersionRefs(), snapshot.resolvedPlan(),
                snapshot.renderProfile().profileRef(), snapshot.renderProfile().profileVersionRef(),
                snapshot.outputSlotId(), output, contentDigest, true, true, now);
        var exactSourceRefs = snapshot.sourceSnapshot().artifactVersionRefs();
        List<SourceRightsDecisionRef> sourceDecisions = java.util.stream.IntStream.range(0, exactSourceRefs.size())
                .mapToObj(index -> new SourceRightsDecisionRef(
                        "source-rights-authority", "source-decision-" + index, exactSourceRefs.get(index),
                        "media.recording.render", now, now.plus(Duration.ofDays(2)), 4 + index))
                .toList();
        CurrentRightsReadback rights = new CurrentRightsReadback(
                MediaRecorderRenderContracts.CURRENT_RIGHTS_READBACK_VERSION,
                new RenderPurposeBinding("media.recording.render", "purpose-render"),
                attempt.requestId(), FINGERPRINT, attempt.jobId(),
                attempt.attemptNumber(), attempt.fencingToken(),
                snapshot.sourceSnapshot().snapshotId(), snapshot.sourceSnapshot().snapshotDigest(),
                exactSourceRefs, sourceDecisions, snapshot.resolvedPlan(),
                snapshot.renderProfile().profileRef(), snapshot.renderProfile().profileVersionRef(),
                snapshot.outputSlotId());
        Map<String, Object> uploadMetadata = uploadMetadata(job, attempt, contentDigest);
        UploadRequest uploadRequest = new UploadRequest(
                job.tenantId(), job.principalId(), artifactId + ".mp4", "video/mp4", 128, contentDigest,
                "INTERNAL", Duration.ofDays(1), uploadMetadata);
        UploadReceiptIdentity uploadReceiptIdentity = new UploadReceiptIdentity(
                uploadSessionId(attempt), MediaRecorderRenderContracts.renderOutputUploadIdempotencyKey(
                        job.tenantId(), job.jobId(), job.requestId(), job.requestFingerprint(),
                        attempt.attemptNumber(), attempt.fencingToken(), snapshot.outputSlotId()),
                MediaUploadRequestFingerprint.compute(uploadRequest));
        return new FinalizationEvidence(output, contentDigest, uploadReceiptIdentity, probe, rights);
    }

    private static FinalizationEvidence evidenceWithCompanion(
            ProcessingJob job, ProcessingAttempt attempt, RenderSubmissionSnapshot snapshot, String artifactId) {
        return evidenceWithCompanion(job, attempt, snapshot, artifactId, "CAPTION_WEBVTT_SIDECAR");
    }

    private static FinalizationEvidence evidenceWithCompanion(
            ProcessingJob job, ProcessingAttempt attempt, RenderSubmissionSnapshot snapshot,
            String artifactId, String storedCompanionKind) {
        FinalizationEvidence playable = evidence(job, attempt, snapshot,
                "registered-playable-output-" + UUID.randomUUID());
        return evidenceWithCompanion(job, attempt, snapshot, playable, artifactId, storedCompanionKind);
    }

    private static FinalizationEvidence evidenceWithCompanionForPlayable(
            ProcessingJob job, ProcessingAttempt attempt, RenderSubmissionSnapshot snapshot,
            String playableArtifactId, String playableVersionId, String companionArtifactId,
            String storedCompanionKind) {
        FinalizationEvidence playable = evidence(
                job, attempt, snapshot, playableArtifactId, playableVersionId);
        return evidenceWithCompanion(
                job, attempt, snapshot, playable, companionArtifactId, storedCompanionKind);
    }

    private static FinalizationEvidence evidenceWithCompanion(
            ProcessingJob job, ProcessingAttempt attempt, RenderSubmissionSnapshot snapshot,
            FinalizationEvidence playable, String artifactId, String storedCompanionKind) {
        var requirement = snapshot.requiredCompanionArtifacts().getFirst();
        var verified = new MediaRecorderRenderContracts.VerifiedCaptionWebVttCompanion(
                requirement.kind(), requirement.expectedOutputSlotRef(),
                requirement.exactOrderedCaptionSourceVersionRefs(), requirement.timingBinding(),
                MediaRecorderRenderContracts.CAPTION_CUE_TIMING_SCHEMA_ID, CUE_DIGEST, 2,
                "text/vtt", VTT_DIGEST, DIGEST, 64);
        String versionId = "av1_" + UUID.randomUUID().toString().replace("-", "");
        MediaArtifactVersionReference sidecar = new MediaArtifactVersionReference(artifactId, versionId);
        Map<String, Object> metadata = companionUploadMetadata(job, attempt, storedCompanionKind, verified);
        UploadRequest uploadRequest = new UploadRequest(
                job.tenantId(), job.principalId(), artifactId + ".vtt", "text/vtt", verified.sizeBytes(),
                VTT_DIGEST, "INTERNAL", Duration.ofDays(1), metadata);
        UploadReceiptIdentity uploadReceipt = new UploadReceiptIdentity(
                companionUploadSessionId(attempt),
                MediaRecorderRenderContracts.renderCompanionUploadIdempotencyKey(
                        job.tenantId(), job.jobId(), job.requestId(), job.requestFingerprint(),
                        attempt.attemptNumber(), attempt.fencingToken(), snapshot.outputSlotId(), requirement.kind()),
                MediaUploadRequestFingerprint.compute(uploadRequest));
        CompanionArtifactFinalizationEvidence companion = new CompanionArtifactFinalizationEvidence(
                verified, sidecar, VTT_DIGEST, uploadReceipt);
        return new FinalizationEvidence(
                playable.artifactVersionRef(), playable.contentDigest(), playable.uploadReceiptIdentity(),
                playable.decoderProbeEvidence(), playable.currentRightsReadback(), List.of(companion));
    }

    private static FinalizationEvidence refreshedEvidenceWithCompanion(
            ProcessingJob job, ProcessingAttempt attempt, RenderSubmissionSnapshot snapshot,
            FinalizationEvidence registeredEvidence) {
        FinalizationEvidence refreshedPlayable = evidence(
                job, attempt, snapshot, registeredEvidence.artifactVersionRef().artifactId(),
                registeredEvidence.artifactVersionRef().versionId());
        return new FinalizationEvidence(
                refreshedPlayable.artifactVersionRef(), refreshedPlayable.contentDigest(),
                refreshedPlayable.uploadReceiptIdentity(), refreshedPlayable.decoderProbeEvidence(),
                refreshedPlayable.currentRightsReadback(), registeredEvidence.companionArtifacts());
    }

    private static void insertCleanArtifact(
            Map<String, String> environment, ProcessingJob job, ProcessingAttempt attempt,
            String artifactId, String versionId, String digest, UploadReceiptIdentity uploadReceiptIdentity)
            throws Exception {
        long createdAt = System.currentTimeMillis();
        long expiresAt = createdAt + Duration.ofDays(1).toMillis();
        Map<String, Object> uploadMetadata = uploadMetadata(job, attempt, digest);
        String uploadRequestFingerprint = MediaUploadRequestFingerprint.compute(new UploadRequest(
                job.tenantId(), job.principalId(), artifactId + ".mp4", "video/mp4", 128, digest,
                "INTERNAL", Duration.ofDays(1), uploadMetadata));
        assertThat(uploadReceiptIdentity.requestFingerprint()).isEqualTo(uploadRequestFingerprint);
        String uploadMetadataJson = JsonMapper.builder().build().writeValueAsString(uploadMetadata);
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
             var insert = connection.prepareStatement(
                     "INSERT INTO media_artifacts (tenant_id,artifact_id,principal_id,file_name,content_type,size_bytes,"
                             + "version_id,sha256,object_reference,classification,created_at,expires_at,metadata_json,scan_status,workspace_id) "
                             + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            insert.setString(1, job.tenantId());
            insert.setString(2, artifactId);
            insert.setString(3, job.principalId());
            insert.setString(4, artifactId + ".mp4");
            insert.setString(5, "video/mp4");
            insert.setLong(6, 128);
            insert.setString(7, versionId);
            insert.setString(8, digest);
            insert.setString(9, "s3://media-render-finalization-test/" + artifactId);
            insert.setString(10, "INTERNAL");
            insert.setLong(11, createdAt);
            insert.setLong(12, createdAt + 86_400_000L);
            insert.setString(13, JsonMapper.builder().build().writeValueAsString(uploadMetadata(job, attempt, digest)));
            insert.setString(14, "CLEAN");
            insert.setString(15, TEST_WORKSPACE_ID);
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
             var insert = connection.prepareStatement(
                     "INSERT INTO media_upload_sessions (tenant_id,upload_id,principal_id,file_name,content_type,"
                             + "expected_size_bytes,expected_sha256,classification,retention_millis,created_at,expires_at,"
                             + "bytes_received,next_chunk_index,status,metadata_json,artifact_id,updated_at,"
                             + "idempotency_key,request_fingerprint,scan_status) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            insert.setString(1, job.tenantId());
            insert.setString(2, uploadReceiptIdentity.uploadSessionId());
            insert.setString(3, job.principalId());
            insert.setString(4, artifactId + ".mp4");
            insert.setString(5, "video/mp4");
            insert.setLong(6, 128);
            insert.setString(7, digest);
            insert.setString(8, "INTERNAL");
            insert.setLong(9, Duration.ofDays(1).toMillis());
            insert.setLong(10, createdAt);
            insert.setLong(11, expiresAt);
            insert.setLong(12, 128);
            insert.setInt(13, 1);
            insert.setString(14, "COMPLETED");
            insert.setString(15, uploadMetadataJson);
            insert.setString(16, artifactId);
            insert.setLong(17, createdAt);
            insert.setString(18, uploadReceiptIdentity.idempotencyKey());
            insert.setString(19, uploadReceiptIdentity.requestFingerprint());
            insert.setString(20, "CLEAN");
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
    }

    private static void setUploadRequestFingerprint(
            Map<String, String> environment, String tenantId, String uploadSessionId, String fingerprint)
            throws Exception {
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
             var update = connection.prepareStatement(
                     "UPDATE media_upload_sessions SET request_fingerprint=? WHERE tenant_id=? AND upload_id=?")) {
            update.setString(1, fingerprint);
            update.setString(2, tenantId);
            update.setString(3, uploadSessionId);
            assertThat(update.executeUpdate()).isEqualTo(1);
        }
    }

    private static void insertCleanCompanionArtifact(
            Map<String, String> environment, ProcessingJob job, ProcessingAttempt attempt,
            CompanionArtifactFinalizationEvidence companion, String storedCompanionKind) throws Exception {
        String artifactId = companion.artifactVersionRef().artifactId();
        String versionId = companion.artifactVersionRef().versionId();
        VerifiedCaptionWebVttCompanion verified = companion.verifiedCompanion();
        long createdAt = System.currentTimeMillis();
        long expiresAt = createdAt + Duration.ofDays(1).toMillis();
        Map<String, Object> metadata = companionUploadMetadata(job, attempt, storedCompanionKind, verified);
        UploadRequest uploadRequest = new UploadRequest(
                job.tenantId(), job.principalId(), artifactId + ".vtt", verified.contentType(),
                verified.sizeBytes(), companion.contentDigest(), "INTERNAL", Duration.ofDays(1), metadata);
        String recomputedFingerprint = MediaUploadRequestFingerprint.compute(uploadRequest);
        assertThat(companion.uploadReceiptIdentity().requestFingerprint()).isEqualTo(recomputedFingerprint);
        String metadataJson = JsonMapper.builder().build().writeValueAsString(metadata);
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
             var insert = connection.prepareStatement(
                     "INSERT INTO media_artifacts (tenant_id,artifact_id,principal_id,file_name,content_type,size_bytes,"
                             + "version_id,sha256,object_reference,classification,created_at,expires_at,metadata_json,scan_status,workspace_id) "
                             + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            insert.setString(1, job.tenantId());
            insert.setString(2, artifactId);
            insert.setString(3, job.principalId());
            insert.setString(4, artifactId + ".vtt");
            insert.setString(5, verified.contentType());
            insert.setLong(6, verified.sizeBytes());
            insert.setString(7, versionId);
            insert.setString(8, companion.contentDigest());
            insert.setString(9, "s3://media-render-finalization-test/" + artifactId);
            insert.setString(10, "INTERNAL");
            insert.setLong(11, createdAt);
            insert.setLong(12, expiresAt);
            insert.setString(13, metadataJson);
            insert.setString(14, "CLEAN");
            insert.setString(15, TEST_WORKSPACE_ID);
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
             var insert = connection.prepareStatement(
                     "INSERT INTO media_upload_sessions (tenant_id,upload_id,principal_id,file_name,content_type,"
                             + "expected_size_bytes,expected_sha256,classification,retention_millis,created_at,expires_at,"
                             + "bytes_received,next_chunk_index,status,metadata_json,artifact_id,updated_at,"
                             + "idempotency_key,request_fingerprint,scan_status) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            insert.setString(1, job.tenantId());
            insert.setString(2, companion.uploadReceiptIdentity().uploadSessionId());
            insert.setString(3, job.principalId());
            insert.setString(4, artifactId + ".vtt");
            insert.setString(5, verified.contentType());
            insert.setLong(6, verified.sizeBytes());
            insert.setString(7, companion.contentDigest());
            insert.setString(8, "INTERNAL");
            insert.setLong(9, Duration.ofDays(1).toMillis());
            insert.setLong(10, createdAt);
            insert.setLong(11, expiresAt);
            insert.setLong(12, verified.sizeBytes());
            insert.setInt(13, 1);
            insert.setString(14, "COMPLETED");
            insert.setString(15, metadataJson);
            insert.setString(16, artifactId);
            insert.setLong(17, createdAt);
            insert.setString(18, companion.uploadReceiptIdentity().idempotencyKey());
            insert.setString(19, companion.uploadReceiptIdentity().requestFingerprint());
            insert.setString(20, "CLEAN");
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
    }

    private static Map<String, Object> companionUploadMetadata(
            ProcessingJob job, ProcessingAttempt attempt, String companionKind,
            VerifiedCaptionWebVttCompanion verified) {
        Map<String, Object> metadata = new LinkedHashMap<>(uploadMetadata(job, attempt, verified.sha256()));
        metadata.put("companionKind", companionKind);
        metadata.put("companionArtifact", verified.toJsonValue());
        metadata.put("playableOutputSha256", verified.playableOutputSha256());
        return metadata;
    }

    private static Map<String, Object> uploadMetadata(
            ProcessingJob job, ProcessingAttempt attempt, String outputSha256) {
        return Map.of(
                "jobId", job.jobId(),
                "requestId", job.requestId(),
                "requestFingerprint", job.requestFingerprint(),
                "attemptId", com.ghatana.media.runtime.MediaAttemptId.fromPersistedKey(
                        job.tenantId(), job.jobId(), attempt.attemptNumber()),
                "attemptNumber", attempt.attemptNumber(),
                "fencingToken", attempt.fencingToken(),
                "outputSlotId", attempt.outputSlotId(),
                "outputSha256", outputSha256);
    }

    private static String uploadSessionId(ProcessingAttempt attempt) {
        return "upload-" + attempt.jobId() + "-" + attempt.attemptNumber();
    }

    private static String companionUploadSessionId(ProcessingAttempt attempt) {
        return "upload-companion-" + attempt.jobId() + "-" + attempt.attemptNumber();
    }

    private static void insertAcceptedEvent(ProcessingJob job) throws Exception {
        MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
        try (var connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                String eventId = "media:media.job.accepted:" + job.jobId() + ":1";
                try (var existing = connection.prepareStatement(
                        "SELECT 1 FROM media_processing_lifecycle_outbox WHERE event_id=?")) {
                    existing.setString(1, eventId);
                    try (var row = existing.executeQuery()) {
                        if (row.next()) {
                            connection.commit();
                            return;
                        }
                    }
                }
                PostgresqlMediaLifecycleOutboxWriter.insert(connection, state.mapper(),
                        new MediaLifecycleEvent(eventId,
                                "media.job.accepted", job.tenantId(), job.principalId(),
                                "correlation-accepted", job.requestId(), "processing-job", job.jobId(), 1,
                                "INTERNAL", job.createdAt(), Map.of("jobId", job.jobId(),
                                        "operationRef", "media.operation-slice.submit-job",
                                        "admissionState", "ACCEPTED")));
                connection.commit();
            } catch (Exception failure) {
                connection.rollback();
                throw failure;
            }
        } finally {
            state.release();
        }
    }

    private static MediaLifecycleEvent completedEvent(ProcessingJob running) {
        return new MediaLifecycleEvent("media:render-complete:" + running.jobId(), "media.job.completed",
                running.tenantId(), running.principalId(), running.requestId(), running.requestId(),
                "processing-job", running.jobId(), running.version() + 1, "INTERNAL", Instant.now(), Map.of());
    }

    private static RenderSubmissionSnapshot snapshot(String requestId) {
        return snapshot(requestId, "artifact-source");
    }

    private static RenderSubmissionSnapshot snapshot(String requestId, String sourceArtifactId) {
        RenderSourceArtifactVersionRef source = new RenderSourceArtifactVersionRef(
                "tenant-render", sourceArtifactId, "version-source");
        return new RenderSubmissionSnapshot(
                RenderSubmissionSnapshot.VERSION, requestId, FINGERPRINT,
                RenderSubmissionSnapshot.OPERATION_REF, 1,
                new RenderPlanVersionRef("tenant-render", "plan-render", SOURCE_DIGEST),
                new RenderSourceSnapshot(sourceArtifactId.equals("artifact-source")
                                ? "snapshot-render" : "snapshot-render-" + sourceArtifactId,
                        List.of(source),
                        SOURCE_DIGEST, false, ""),
                Map.of("confirmationReceiptRef", "confirmation-render"),
                new RenderProfileVersionRef("profile-render", "1", "profile-version-render", SOURCE_DIGEST),
                List.of(typedInput(source)),
                List.of(), resolvedPurposeAndRights(600_000), SLOT);
    }

    private static RenderSubmissionSnapshot snapshotWithObservedAt(
            String requestId, Instant observedAt, String actorPrincipalId) {
        RenderSubmissionSnapshot base = snapshot(requestId);
        Map<String, Object> confirmation = Map.of(
                "schemaId", "media.operation.action.submit-render.confirmation-receipt.v1",
                "actorPrincipalId", actorPrincipalId,
                "requestId", requestId,
                "operationRef", RenderSubmissionSnapshot.OPERATION_REF,
                "operationVersion", 1,
                "planIdentity", Map.of("tenantId", "tenant-render", "planId", "plan-render"),
                "planVersion", Map.of("planId", "plan-render", "fingerprint", SOURCE_DIGEST),
                "immutableInputFingerprint", "f".repeat(64),
                "effectDigest", "e".repeat(64),
                "observedAt", observedAt.toString());
        return new RenderSubmissionSnapshot(
                base.version(), base.requestId(), base.requestFingerprint(), base.targetOperationRef(),
                base.targetOperationVersion(), base.resolvedPlan(), base.sourceSnapshot(), confirmation,
                base.renderProfile(), base.typedInputs(), base.destinationOptions(),
                base.resolvedPurposeAndRightsDecisionRefs(), base.outputSlotId(),
                base.requiredCompanionArtifacts());
    }

    private static RenderSubmissionSnapshot snapshotWithCaption(String requestId) {
        List<RenderSourceArtifactVersionRef> sourceRefs = List.of(
                new RenderSourceArtifactVersionRef("tenant-render", "artifact-video", "version-video"),
                new RenderSourceArtifactVersionRef("tenant-render", "artifact-caption", "version-caption"));
        List<Map<String, Object>> typedInputs = sourceRefs.stream().map(PostgresqlMediaRenderFinalizationTest::typedInput)
                .toList();
        CaptionTimingBinding timingBinding = new CaptionTimingBinding(
                CaptionTimingBinding.SCHEMA_ID, SOURCE_DIGEST, CaptionTimingBinding.COMPARISON_RULE);
        RequiredCompanionArtifact companion = new RequiredCompanionArtifact(
                RequiredCompanionArtifactKind.CAPTION_WEBVTT_SIDECAR, SLOT, List.of(sourceRefs.get(1)), timingBinding);
        return new RenderSubmissionSnapshot(
                RenderSubmissionSnapshot.VERSION, requestId, FINGERPRINT,
                RenderSubmissionSnapshot.OPERATION_REF, 1,
                new RenderPlanVersionRef("tenant-render", "plan-render", SOURCE_DIGEST),
                new RenderSourceSnapshot("snapshot-render-with-caption", sourceRefs,
                        SOURCE_DIGEST, false, ""),
                Map.of("confirmationReceiptRef", "confirmation-render"),
                new RenderProfileVersionRef("profile-render", "1", "profile-version-render", SOURCE_DIGEST),
                typedInputs, List.of(), resolvedPurposeAndRights(600_000),
                SLOT, List.of(companion));
    }

    private static RenderSubmissionSnapshot j18Snapshot(
            String requestId, boolean includeTimelineRef, boolean includeCaption) {
        RenderSourceArtifactVersionRef source = new RenderSourceArtifactVersionRef(
                "tenant-render", "artifact-j18-video", "version-j18-video");
        RenderSourceArtifactVersionRef caption = new RenderSourceArtifactVersionRef(
                "tenant-render", "artifact-j18-caption", "version-j18-caption");
        List<RenderSourceArtifactVersionRef> sourceRefs = includeCaption ? List.of(source, caption) : List.of(source);
        Map<String, Object> projectIdentity = Map.of(
                "tenantId", "tenant-render", "projectId", "project-j18", "revisionId", "revision-j18");
        String projectRevisionSnapshotRef = MediaJobRequestFingerprint.canonicalJson(Map.of(
                "objectType", "media.domain.project-revision", "identity", projectIdentity));
        Map<String, Object> resolved = new LinkedHashMap<>(resolvedPurposeAndRights(600_000));
        resolved.put("projectRevisionRef", projectIdentity);
        if (includeTimelineRef) {
            resolved.put("timelineRef", Map.of(
                    "tenantId", "tenant-render", "projectId", "project-j18", "timelineId", "timeline-j18",
                    "semanticVersionId", "timeline-version-j18"));
        }
        List<RequiredCompanionArtifact> companions = includeCaption
                ? List.of(new RequiredCompanionArtifact(
                        RequiredCompanionArtifactKind.CAPTION_WEBVTT_SIDECAR, SLOT, List.of(caption),
                        new CaptionTimingBinding(
                                CaptionTimingBinding.SCHEMA_ID, SOURCE_DIGEST, CaptionTimingBinding.COMPARISON_RULE)))
                : List.of();
        return new RenderSubmissionSnapshot(
                RenderSubmissionSnapshot.VERSION, requestId, FINGERPRINT,
                RenderSubmissionSnapshot.OPERATION_REF, 1,
                new RenderPlanVersionRef("tenant-render", "plan-j18", SOURCE_DIGEST),
                new RenderSourceSnapshot("snapshot-j18" + (includeCaption ? "-caption" : ""),
                        sourceRefs, SOURCE_DIGEST, true,
                        projectRevisionSnapshotRef),
                Map.of("confirmationReceiptRef", "confirmation-j18"),
                new RenderProfileVersionRef(
                        MediaJ18RenderContracts.J18_MULTITRACK_PROFILE_REF,
                        MediaJ18RenderContracts.J18_MULTITRACK_PROFILE_VERSION,
                        "profile-version-j18", SOURCE_DIGEST),
                sourceRefs.stream().map(PostgresqlMediaRenderFinalizationTest::typedInput).toList(),
                List.of(), resolved, SLOT, companions);
    }

    private static RenderSubmissionSnapshot withMaximumDuration(
            RenderSubmissionSnapshot snapshot, long maximumDurationMillis) {
        return new RenderSubmissionSnapshot(
                snapshot.version(), snapshot.requestId(), snapshot.requestFingerprint(),
                snapshot.targetOperationRef(), snapshot.targetOperationVersion(), snapshot.resolvedPlan(),
                snapshot.sourceSnapshot(), snapshot.explicitConfirmation(), snapshot.renderProfile(),
                snapshot.typedInputs(), snapshot.destinationOptions(),
                resolvedPurposeAndRights(maximumDurationMillis), snapshot.outputSlotId(),
                snapshot.requiredCompanionArtifacts());
    }

    private static Map<String, Object> resolvedPurposeAndRights(long maximumDurationMillis) {
        return Map.of(
                "purpose", "media.recording.render",
                "purposeRef", "purpose-render",
                "renderExecutionBounds", Map.of("maximumDurationMs", maximumDurationMillis));
    }

    private static Map<String, Object> typedInput(RenderSourceArtifactVersionRef reference) {
        return Map.of("objectType", "media.domain.artifact-version",
                "identity", Map.of("tenantId", reference.tenantId(), "artifactId", reference.artifactId(),
                        "versionId", reference.versionId()));
    }

    private static Map<String, String> environment(int s3Port) {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        environment.put("MEDIA_POSTGRES_JDBC_URL", "jdbc:h2:mem:render_finalization_"
                + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;"
                + "INIT=CREATE ALIAS IF NOT EXISTS clock_timestamp FOR "
                + "'com.ghatana.media.provider.aws.MediaRenderH2Functions.clockTimestamp'");
        environment.put("MEDIA_POSTGRES_USER", "sa");
        environment.put("MEDIA_POSTGRES_DRIVER", "org.h2.Driver");
        environment.put("MEDIA_S3_BUCKET", "media-render-finalization-test");
        environment.put("MEDIA_S3_ENDPOINT", "http://127.0.0.1:" + s3Port);
        environment.put("MEDIA_S3_REGION", "us-east-1");
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:RENDER_FINAL_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:RENDER_FINAL_SECRET");
        environment.put("RENDER_FINAL_ACCESS", "test-access");
        environment.put("RENDER_FINAL_SECRET", "test-secret");
        return environment;
    }
}
