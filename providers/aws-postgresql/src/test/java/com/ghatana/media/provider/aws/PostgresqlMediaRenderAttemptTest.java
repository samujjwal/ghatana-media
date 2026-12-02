package com.ghatana.media.provider.aws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaRecorderRenderContracts;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptExecutionKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobAttemptStatus;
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
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** H2-backed contract regression for the canonical render job/attempt owner; not PostgreSQL qualification. */
class PostgresqlMediaRenderAttemptTest {
    private static final String FINGERPRINT = "a".repeat(64);
    private static final String DIGEST = "sha256:" + "b".repeat(64);
    private static final String SLOT = "final-playable-recording-v1";

    @Test
    void persistsOneAcceptedRenderSnapshotAndFencesPreMuxAttemptAndUnknownOutcome() throws Exception {
        HttpServer s3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s3.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String requestId = "request-render-" + UUID.randomUUID();
            ProcessingJob accepted = renderJob(requestId);
            RenderSubmissionSnapshot snapshot = snapshot(requestId, SLOT);
            assertThat(store.createRenderJob(accepted, FINGERPRINT, snapshot).jobId()).isEqualTo(accepted.jobId());
            assertThat(store.findRenderSubmissionSnapshot(accepted.tenantId(), accepted.jobId()))
                    .contains(snapshot);
            assertThat(store.createRenderJob(accepted, FINGERPRINT, snapshot).jobId()).isEqualTo(accepted.jobId());
            assertThatThrownBy(() -> store.createRenderJob(accepted, FINGERPRINT, snapshot(requestId, "other-slot")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("different render submission snapshot");

            JobLease lease = store.claim(accepted, "local-render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = withStatus(accepted, JobStatus.RUNNING, accepted.version() + 1, Instant.now());
            JobLease staleLease = new JobLease(lease.tenantId(), lease.jobId(), lease.ownerId(),
                    lease.fencingToken() + 1, lease.expiresAt());
            assertThatThrownBy(() -> store.startRenderAttempt(
                    accepted, running, staleLease, 1, FINGERPRINT, SLOT))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("stale Media attempt fence");
            assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1)).isEmpty();

            var start = store.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);
            assertThat(start.attempt().executionKind()).isEqualTo(AttemptExecutionKind.LOCAL_RENDER);
            assertThat(start.attempt().providerId()).isEmpty();
            assertThat(start.attempt().outputSlotId()).isEqualTo(SLOT);
            assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .contains(start.attempt());
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var query = connection.prepareStatement(
                         "SELECT provider_id,execution_kind,output_slot_id,state FROM media_processing_attempts "
                                 + "WHERE tenant_id=? AND job_id=? AND attempt_number=1")) {
                query.setString(1, accepted.tenantId());
                query.setString(2, accepted.jobId());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString("provider_id")).isNull();
                    assertThat(row.getString("execution_kind")).isEqualTo("LOCAL_RENDER");
                    assertThat(row.getString("output_slot_id")).isEqualTo(SLOT);
                    assertThat(row.getString("state")).isEqualTo("DISPATCH_INTENDED");
                }
            }

            ProcessingJob unknown = withStatus(start.running(), JobStatus.OUTCOME_UNKNOWN,
                    start.running().version() + 1, null);
            MediaLifecycleEvent unknownEvent = event(unknown);
            ProcessingAttempt staleAttempt = new ProcessingAttempt(
                    start.attempt().tenantId(), start.attempt().jobId(), start.attempt().requestId(),
                    start.attempt().attemptNumber(), start.attempt().fencingToken() + 1,
                    start.attempt().requestFingerprint(), null, "", "", AttemptFinality.UNKNOWN,
                    "", "", null, AttemptExecutionKind.LOCAL_RENDER, SLOT);
            assertThatThrownBy(() -> store.markOutcomeUnknown(
                    start.running(), staleAttempt, unknown, Map.of("possibleEffect", true), unknownEvent))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("attempt fence changed");
            assertThat(store.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.RUNNING);

            store.markOutcomeUnknown(start.running(), start.attempt(), unknown,
                    Map.of("possibleEffect", true), unknownEvent);
            assertThat(store.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> {
                        assertThat(attempt.finality()).isEqualTo(AttemptFinality.UNKNOWN);
                        assertThat(attempt.executionKind()).isEqualTo(AttemptExecutionKind.LOCAL_RENDER);
                        assertThat(attempt.outputSlotId()).isEqualTo(SLOT);
                    });
            assertThatThrownBy(() -> store.startRenderAttempt(
                    accepted, running, lease, 2, FINGERPRINT, SLOT))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("stale Media attempt fence");
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void aRenderRefusedBeforeEncoderDispatchPersistsNoEffectAndCannotBeRecoveredAsUnknown() throws Exception {
        HttpServer s3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s3.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String requestId = "request-render-no-effect-" + UUID.randomUUID();
            ProcessingJob accepted = renderJob(requestId);
            store.createRenderJob(accepted, FINGERPRINT, snapshot(requestId, SLOT));
            JobLease lease = store.claim(accepted, "local-render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = withStatus(accepted, JobStatus.RUNNING, accepted.version() + 1, Instant.now());
            var started = store.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);

            ProcessingJob refused = withStatus(running, JobStatus.FAILED, running.version() + 1, null);
            refused = new ProcessingJob(refused.jobId(), refused.requestId(), refused.tenantId(),
                    refused.principalId(), null, JobType.RENDER, null, JobStatus.FAILED, refused.createdAt(),
                    refused.startedAt(), refused.completedAt(), Map.of(), "SOURCE_RIGHTS_REVOKED_BEFORE_ENCODER",
                    refused.version(), "", FINGERPRINT, RenderSubmissionSnapshot.OPERATION_REF, 1L);
            MediaLifecycleEvent noEffectEvent = new MediaLifecycleEvent(
                    "media:render-attempt:no-effect:" + refused.jobId(), "MEDIA_JOB_FAILED",
                    refused.tenantId(), refused.principalId(), refused.requestId(), refused.requestId(),
                    "job", refused.jobId(), refused.version(), "INTERNAL", Instant.now(),
                    Map.of("attemptNumber", started.attempt().attemptNumber(),
                            "fencingToken", started.attempt().fencingToken(),
                            "providerOutcome", "NO_EFFECT_PROVEN",
                            "failureCode", refused.failureCode()));
            store.markPreDispatchNoEffect(started.running(), started.attempt(), refused, noEffectEvent);

            assertThat(store.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.FAILED);
            assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> {
                        assertThat(attempt.executionKind()).isEqualTo(AttemptExecutionKind.LOCAL_RENDER);
                        assertThat(attempt.outputSlotId()).isEqualTo(SLOT);
                        assertThat(attempt.finality()).isEqualTo(AttemptFinality.NO_EFFECT_PROVEN);
                        assertThat(attempt.providerId()).isEmpty();
                        assertThat(attempt.providerOperationId()).isEmpty();
                        assertThat(attempt.providerReceiptId()).isEmpty();
                        assertThat(attempt.resultDigest()).isEmpty();
                    });
            assertThat(store.recoverableAfter(10, null)).isEmpty();
            assertThatThrownBy(() -> store.startRenderAttempt(
                    accepted, running, lease, 2, FINGERPRINT, SLOT))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("stale Media attempt fence");
            assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 2)).isEmpty();
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void markedRenderDispatchReconcilesUnknownWithoutRetry() throws Exception {
        HttpServer s3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s3.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore workerA = new PostgresqlMediaJobStore();
             PostgresqlMediaJobStore workerB = new PostgresqlMediaJobStore()) {
            String requestId = "request-render-exclusive-" + UUID.randomUUID();
            ProcessingJob accepted = renderJob(requestId);
            workerA.createRenderJob(accepted, FINGERPRINT, snapshot(requestId, SLOT));

            JobLease leaseA = workerA.claim(accepted, "render-worker-a", Instant.now().plusSeconds(90));
            assertThatThrownBy(() -> workerB.claim(
                    accepted, "render-worker-b", Instant.now().plusSeconds(90)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("leased by another worker");
            assertThat(workerB.recoverableAfter(10, null)).isEmpty();

            ProcessingJob running = withStatus(accepted, JobStatus.RUNNING,
                    accepted.version() + 1, Instant.now());
            var started = workerA.startRenderAttempt(accepted, running, leaseA, 1, FINGERPRINT, SLOT);
            JobLease staleMarkerLease = new JobLease(
                    leaseA.tenantId(), leaseA.jobId(), leaseA.ownerId(),
                    leaseA.fencingToken() + 1, leaseA.expiresAt());
            assertThatThrownBy(() -> workerA.markRenderDispatched(
                    started.running(), started.attempt(), staleMarkerLease))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("render dispatch marker identity");
            workerA.markRenderDispatched(started.running(), started.attempt(), leaseA);
            try (var connection = DriverManager.getConnection(
                    environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var query = connection.prepareStatement(
                         "SELECT state,observation_json FROM media_processing_attempts WHERE tenant_id=? AND job_id=? "
                                 + "AND attempt_number=1")) {
                query.setString(1, accepted.tenantId());
                query.setString(2, accepted.jobId());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString("state")).isEqualTo("DISPATCHED");
                    assertThat(row.getString("observation_json"))
                            .contains("media.recorder.local-render-dispatch.v1")
                            .contains("DISPATCHED");
                }
            }
            var latest = workerA.latestAttempt(accepted.tenantId(), accepted.jobId()).orElseThrow();
            assertThat(latest.status()).isEqualTo(JobAttemptStatus.DISPATCHED);
            assertThat(latest.executionKind()).isEqualTo(AttemptExecutionKind.LOCAL_RENDER);
            assertThat(latest.providerId()).isEmpty();
            assertThatThrownBy(() -> new JobAttempt(
                    accepted.tenantId(), accepted.jobId(), latest.attemptNumber(), "", accepted.requestId(),
                    latest.fencingToken(), JobAttemptStatus.DISPATCHED, latest.createdAt(), null, ""))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("providerId is required");

            try (var connection = DriverManager.getConnection(
                    environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var expire = connection.prepareStatement(
                         "UPDATE media_processing_jobs SET lease_expires_at=? WHERE tenant_id=? AND job_id=?")) {
                expire.setLong(1, System.currentTimeMillis() - 1);
                expire.setString(2, accepted.tenantId());
                expire.setString(3, accepted.jobId());
                assertThat(expire.executeUpdate()).isEqualTo(1);
            }

            ProcessingJob expiredRunning = workerB.recoverableAfter(10, null).stream()
                    .filter(job -> job.jobId().equals(accepted.jobId()))
                    .findFirst().orElseThrow();
            ProcessingAttempt staleAttempt = workerB.findProcessingAttempt(
                    accepted.tenantId(), accepted.jobId(), 1).orElseThrow();
            ProcessingJob noEffectCandidate = failedNoEffect(expiredRunning);
            assertThat(workerB.classifyExpiredUnmarkedRenderNoEffect(
                    expiredRunning, staleAttempt, noEffectCandidate, noEffectEvent(expiredRunning, noEffectCandidate)))
                    .isEmpty();
            ProcessingJob unknown = withStatus(expiredRunning, JobStatus.OUTCOME_UNKNOWN,
                    expiredRunning.version() + 1, null);
            workerB.reconcileExpired(expiredRunning, unknown, event(unknown));

            assertThat(workerB.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(workerB.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> {
                        assertThat(attempt.executionKind()).isEqualTo(AttemptExecutionKind.LOCAL_RENDER);
                        assertThat(attempt.finality()).isEqualTo(AttemptFinality.UNKNOWN);
                        assertThat(attempt.fencingToken()).isEqualTo(started.attempt().fencingToken());
                    });
            try (var connection = DriverManager.getConnection(
                    environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var query = connection.prepareStatement(
                         "SELECT state FROM media_processing_attempts WHERE tenant_id=? AND job_id=? "
                                 + "AND attempt_number=1")) {
                query.setString(1, accepted.tenantId());
                query.setString(2, accepted.jobId());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString("state")).isEqualTo("OUTCOME_UNKNOWN");
                }
            }
            assertThat(workerB.recoverableAfter(10, null)).isEmpty();
            assertThatThrownBy(() -> workerA.startRenderAttempt(
                    accepted, running, leaseA, 2, FINGERPRINT, SLOT))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("stale Media attempt fence");
            assertThat(workerB.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 2)).isEmpty();
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void currentUnmarkedIntentClassifiesExpiredRunningJobAsTerminalNoEffect() throws Exception {
        HttpServer s3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s3.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore workerA = new PostgresqlMediaJobStore();
             PostgresqlMediaJobStore workerB = new PostgresqlMediaJobStore()) {
            String requestId = "request-render-predispatch-" + UUID.randomUUID();
            ProcessingJob accepted = renderJob(requestId);
            workerA.createRenderJob(accepted, FINGERPRINT, snapshot(requestId, SLOT));
            insertAcceptedEvent(accepted);
            JobLease lease = workerA.claim(accepted, "render-predispatch-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = withStatus(accepted, JobStatus.RUNNING, accepted.version() + 1, Instant.now());
            var started = workerA.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var query = connection.prepareStatement(
                         "SELECT observation_json FROM media_processing_attempts WHERE tenant_id=? AND job_id=? "
                                 + "AND attempt_number=1")) {
                query.setString(1, accepted.tenantId());
                query.setString(2, accepted.jobId());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString("observation_json"))
                            .contains("media.recorder.local-render-dispatch.v1")
                            .contains("DISPATCH_INTENDED");
                }
            }
            expireJobLease(environment, accepted);
            ProcessingJob expired = recover(workerB, accepted);
            ProcessingAttempt stale = workerB.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1)
                    .orElseThrow();
            ProcessingJob failed = failedNoEffect(expired);
            MediaLifecycleEvent failedEvent = noEffectEvent(expired, failed);

            assertThat(workerB.classifyExpiredUnmarkedRenderNoEffect(expired, stale, failed, failedEvent))
                    .hasValueSatisfying(classified -> {
                        assertThat(classified.jobId()).isEqualTo(failed.jobId());
                        assertThat(classified.requestId()).isEqualTo(failed.requestId());
                        assertThat(classified.status()).isEqualTo(JobStatus.FAILED);
                        assertThat(classified.failureCode()).isEqualTo("RENDER_NO_EFFECT_PROVEN");
                        assertThat(classified.version()).isEqualTo(failed.version());
                    });
            assertThat(workerB.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.FAILED);
            assertThat(workerB.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> assertThat(attempt.finality())
                            .isEqualTo(AttemptFinality.NO_EFFECT_PROVEN));
            assertThat(workerA.classifyExpiredUnmarkedRenderNoEffect(expired, stale, failed, failedEvent))
                    .isEmpty();
            assertThat(workerB.recoverableAfter(10, null)).isEmpty();
            assertThat(workerB.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 2)).isEmpty();
            assertThatThrownBy(() -> workerA.startRenderAttempt(
                    accepted, running, lease, 2, FINGERPRINT, SLOT))
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void legacyUnstampedIntentAndExactUploadSessionRemainUnknown() throws Exception {
        HttpServer s3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s3.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String legacyRequestId = "request-render-legacy-" + UUID.randomUUID();
            ProcessingJob legacy = renderJob(legacyRequestId);
            store.createRenderJob(legacy, FINGERPRINT, snapshot(legacyRequestId, SLOT));
            JobLease legacyLease = store.claim(legacy, "legacy-worker", Instant.now().plusSeconds(90));
            ProcessingJob legacyRunning = withStatus(legacy, JobStatus.RUNNING, legacy.version() + 1, Instant.now());
            store.startRenderAttempt(legacy, legacyRunning, legacyLease, 1, FINGERPRINT, SLOT);
            setObservation(environment, legacy, "{}");
            expireJobLease(environment, legacy);
            ProcessingJob expiredLegacy = recover(store, legacy);
            ProcessingAttempt legacyAttempt = store.findProcessingAttempt(legacy.tenantId(), legacy.jobId(), 1)
                    .orElseThrow();
            ProcessingJob legacyFailed = failedNoEffect(expiredLegacy);
            assertThat(store.classifyExpiredUnmarkedRenderNoEffect(
                    expiredLegacy, legacyAttempt, legacyFailed, noEffectEvent(expiredLegacy, legacyFailed)))
                    .isEmpty();
            store.reconcileExpired(expiredLegacy,
                    withStatus(expiredLegacy, JobStatus.OUTCOME_UNKNOWN, expiredLegacy.version() + 1, null),
                    event(withStatus(expiredLegacy, JobStatus.OUTCOME_UNKNOWN, expiredLegacy.version() + 1, null)));
            assertThat(store.findProcessingAttempt(legacy.tenantId(), legacy.jobId(), 1))
                    .hasValueSatisfying(attempt -> assertThat(attempt.finality())
                            .isEqualTo(AttemptFinality.UNKNOWN));

            String receiptRequestId = "request-render-receipt-" + UUID.randomUUID();
            ProcessingJob receiptJob = renderJob(receiptRequestId);
            store.createRenderJob(receiptJob, FINGERPRINT, snapshot(receiptRequestId, SLOT));
            JobLease receiptLease = store.claim(receiptJob, "receipt-worker", Instant.now().plusSeconds(90));
            ProcessingJob receiptRunning = withStatus(
                    receiptJob, JobStatus.RUNNING, receiptJob.version() + 1, Instant.now());
            var receiptAttempt = store.startRenderAttempt(
                    receiptJob, receiptRunning, receiptLease, 1, FINGERPRINT, SLOT).attempt();
            String uploadKey = MediaRecorderRenderContracts.renderOutputUploadIdempotencyKey(
                    receiptJob.tenantId(), receiptJob.jobId(), receiptJob.requestId(),
                    receiptJob.requestFingerprint(), receiptAttempt.attemptNumber(),
                    receiptAttempt.fencingToken(), SLOT);
            persistOpenExactUploadSession(environment, receiptJob, uploadKey);
            expireJobLease(environment, receiptJob);
            ProcessingJob expiredReceipt = recover(store, receiptJob);
            ProcessingAttempt staleReceiptAttempt = store.findProcessingAttempt(
                    receiptJob.tenantId(), receiptJob.jobId(), 1).orElseThrow();
            ProcessingJob receiptFailed = failedNoEffect(expiredReceipt);
            assertThat(store.classifyExpiredUnmarkedRenderNoEffect(
                    expiredReceipt, staleReceiptAttempt, receiptFailed,
                    noEffectEvent(expiredReceipt, receiptFailed))).isEmpty();
            ProcessingJob unknown = withStatus(
                    expiredReceipt, JobStatus.OUTCOME_UNKNOWN, expiredReceipt.version() + 1, null);
            store.reconcileExpired(expiredReceipt, unknown, event(unknown));
            assertThat(store.findProcessingAttempt(receiptJob.tenantId(), receiptJob.jobId(), 1))
                    .hasValueSatisfying(attempt -> assertThat(attempt.finality())
                            .isEqualTo(AttemptFinality.UNKNOWN));
        } finally {
            s3.stop(0);
        }
    }

    private static ProcessingJob renderJob(String requestId) {
        return new ProcessingJob("job-render-" + UUID.randomUUID(), requestId,
                "tenant-render", "principal-render", null, JobType.RENDER, null, JobStatus.ACCEPTED,
                Instant.now(), null, null, Map.of(), "", 1, "", FINGERPRINT,
                RenderSubmissionSnapshot.OPERATION_REF, 1L);
    }

    private static ProcessingJob withStatus(ProcessingJob source, JobStatus status, long version, Instant startedAt) {
        return new ProcessingJob(source.jobId(), source.requestId(), source.tenantId(), source.principalId(),
                null, JobType.RENDER, null, status, source.createdAt(), startedAt, null, Map.of(),
                status == JobStatus.OUTCOME_UNKNOWN ? "RENDER_OUTCOME_UNKNOWN" : "", version, "", FINGERPRINT,
                RenderSubmissionSnapshot.OPERATION_REF, 1L);
    }

    private static ProcessingJob failedNoEffect(ProcessingJob running) {
        return new ProcessingJob(running.jobId(), running.requestId(), running.tenantId(), running.principalId(),
                null, JobType.RENDER, null, JobStatus.FAILED, running.createdAt(), running.startedAt(),
                Instant.now(), Map.of(), "RENDER_NO_EFFECT_PROVEN", running.version() + 1, "", FINGERPRINT,
                RenderSubmissionSnapshot.OPERATION_REF, 1L);
    }

    private static MediaLifecycleEvent noEffectEvent(ProcessingJob running, ProcessingJob failed) {
        return new MediaLifecycleEvent(
                "media:media.job.failed:" + failed.jobId() + ":" + failed.version(), "media.job.failed",
                failed.tenantId(), failed.principalId(), failed.requestId(), failed.requestId(), "job",
                failed.jobId(), failed.version(), "INTERNAL", Instant.now(),
                Map.of("jobId", failed.jobId(), "jobType", "RENDER", "status", "FAILED",
                        "failureCode", failed.failureCode(), "priorVersion", running.version()));
    }

    private static void expireJobLease(Map<String, String> environment, ProcessingJob job) throws Exception {
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
             var expire = connection.prepareStatement(
                     "UPDATE media_processing_jobs SET lease_expires_at=? WHERE tenant_id=? AND job_id=?")) {
            expire.setLong(1, System.currentTimeMillis() - 1);
            expire.setString(2, job.tenantId());
            expire.setString(3, job.jobId());
            assertThat(expire.executeUpdate()).isEqualTo(1);
        }
    }

    private static ProcessingJob recover(PostgresqlMediaJobStore store, ProcessingJob expected) {
        return store.recoverableAfter(10, null).stream()
                .filter(job -> job.jobId().equals(expected.jobId()))
                .findFirst().orElseThrow();
    }

    private static void setObservation(Map<String, String> environment, ProcessingJob job, String observation)
            throws Exception {
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
             var update = connection.prepareStatement(
                     "UPDATE media_processing_attempts SET observation_json=? WHERE tenant_id=? AND job_id=? "
                             + "AND attempt_number=1")) {
            update.setString(1, observation);
            update.setString(2, job.tenantId());
            update.setString(3, job.jobId());
            assertThat(update.executeUpdate()).isEqualTo(1);
        }
    }

    private static void persistOpenExactUploadSession(
            Map<String, String> environment, ProcessingJob job, String idempotencyKey) throws Exception {
        long now = System.currentTimeMillis();
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
             var insert = connection.prepareStatement(
                     "INSERT INTO media_upload_sessions (tenant_id,upload_id,principal_id,file_name,content_type,"
                             + "expected_size_bytes,expected_sha256,classification,retention_millis,created_at,expires_at,"
                             + "bytes_received,next_chunk_index,status,metadata_json,updated_at,idempotency_key,request_fingerprint) "
                             + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            insert.setString(1, job.tenantId());
            insert.setString(2, "upload-receipt-present-" + UUID.randomUUID());
            insert.setString(3, job.principalId());
            insert.setString(4, "output.mp4");
            insert.setString(5, "video/mp4");
            insert.setLong(6, 128L);
            insert.setString(7, "c".repeat(64));
            insert.setString(8, "INTERNAL");
            insert.setLong(9, 86_400_000L);
            insert.setLong(10, now);
            insert.setLong(11, now + 86_400_000L);
            insert.setLong(12, 0L);
            insert.setInt(13, 0);
            insert.setString(14, "OPEN");
            insert.setString(15, "{}");
            insert.setLong(16, now);
            insert.setString(17, idempotencyKey);
            insert.setString(18, "sha256:" + "d".repeat(64));
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
    }

    private static MediaLifecycleEvent event(ProcessingJob job) {
        return new MediaLifecycleEvent("media:render-attempt:unknown:" + job.jobId(), "MEDIA_JOB_OUTCOME_UNKNOWN",
                job.tenantId(), job.principalId(), job.requestId(), job.requestId(), "job", job.jobId(),
                job.version(), "INTERNAL", Instant.now(), Map.of());
    }

    private static void insertAcceptedEvent(ProcessingJob job) throws Exception {
        MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
        try (var connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                PostgresqlMediaLifecycleOutboxWriter.insert(connection, state.mapper(),
                        new MediaLifecycleEvent("media:media.job.accepted:" + job.jobId() + ":1",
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

    private static RenderSubmissionSnapshot snapshot(String requestId, String outputSlotId) {
        return new RenderSubmissionSnapshot(
                RenderSubmissionSnapshot.VERSION, requestId, FINGERPRINT,
                RenderSubmissionSnapshot.OPERATION_REF, 1,
                new RenderPlanVersionRef("tenant-render", "plan-render", DIGEST),
                new RenderSourceSnapshot("snapshot-render",
                        List.of(new RenderSourceArtifactVersionRef("tenant-render", "artifact-source", "version-source")),
                        DIGEST, false, ""),
                Map.of("confirmationReceiptRef", "confirmation-render"),
                new RenderProfileVersionRef("profile-render", "1", "profile-version-render", DIGEST),
                List.of(Map.of("objectType", "media.domain.artifact-version",
                        "identity", Map.of("tenantId", "tenant-render", "artifactId", "artifact-source",
                                "versionId", "version-source"))),
                List.of(), Map.of("purpose", "media.recording.render", "purposeRef", "purpose-render",
                        "rightsDecisionRef", "rights-render"),
                outputSlotId);
    }

    private static Map<String, String> environment(int s3Port) {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        environment.put("MEDIA_POSTGRES_JDBC_URL", "jdbc:h2:mem:render_attempt_"
                + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;"
                + "INIT=CREATE ALIAS IF NOT EXISTS clock_timestamp FOR "
                + "'com.ghatana.media.provider.aws.MediaRenderH2Functions.clockTimestamp'");
        environment.put("MEDIA_POSTGRES_USER", "sa");
        environment.put("MEDIA_POSTGRES_DRIVER", "org.h2.Driver");
        environment.put("MEDIA_S3_BUCKET", "media-render-attempt-test");
        environment.put("MEDIA_S3_ENDPOINT", "http://127.0.0.1:" + s3Port);
        environment.put("MEDIA_S3_REGION", "us-east-1");
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:RENDER_ATTEMPT_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:RENDER_ATTEMPT_SECRET");
        environment.put("RENDER_ATTEMPT_ACCESS", "test-access");
        environment.put("RENDER_ATTEMPT_SECRET", "test-secret");
        return environment;
    }
}
