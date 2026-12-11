package com.ghatana.media.provider.aws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaJ18RenderContracts;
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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
    private static final String TEST_WORKSPACE_ID = "workspace-render-attempt-test";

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
            assertThat(createRenderJobWithSources(store, accepted, snapshot).jobId()).isEqualTo(accepted.jobId());
            assertThat(store.findRenderSubmissionSnapshot(accepted.tenantId(), accepted.jobId()))
                    .contains(snapshot);
            assertThat(store.createRenderJob(accepted, FINGERPRINT, snapshot,
                    acceptedRenderEvent(accepted), TEST_WORKSPACE_ID).jobId()).isEqualTo(accepted.jobId());
            assertThatThrownBy(() -> store.createRenderJob(accepted, FINGERPRINT,
                    snapshot(requestId, "other-slot"), acceptedRenderEvent(accepted), TEST_WORKSPACE_ID))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("different render submission snapshot");

            JobLease lease = store.claim(accepted, "local-render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = withStatus(accepted, JobStatus.RUNNING, accepted.version() + 1, Instant.now());
            JobLease staleLease = new JobLease(lease.tenantId(), lease.jobId(), "stale-render-worker",
                    lease.fencingToken(), lease.expiresAt());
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
            createRenderJobWithSources(store, accepted, snapshot(requestId, SLOT));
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
    void explicitCancellationAfterRenderDispatchFinalizesNoEffectUnderTheSameLease() throws Exception {
        HttpServer s3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s3.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String requestId = "request-render-cancelled-" + UUID.randomUUID();
            String cancellationId = "cancel-render-" + UUID.randomUUID();
            ProcessingJob accepted = renderJob(requestId);
            createRenderJobWithSources(store, accepted, snapshot(requestId, SLOT));
            JobLease lease = store.claim(accepted, "local-render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = withStatus(accepted, JobStatus.RUNNING, accepted.version() + 1, Instant.now());
            var started = store.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);
            store.markRenderDispatched(started.running(), started.attempt(), lease);

            Map<String, Object> cancellationRequest = cancellationRequest(
                    started.running(), cancellationId, "REQUESTED_UNCONFIRMED");
            ProcessingJob cancellationRequested = new ProcessingJob(
                    started.running().jobId(), started.running().requestId(), started.running().tenantId(),
                    started.running().principalId(), "", JobType.RENDER, "", JobStatus.RUNNING,
                    started.running().createdAt(), started.running().startedAt(), null,
                    Map.of("cancellationRequest", cancellationRequest), "", started.running().version() + 1,
                    "", FINGERPRINT, RenderSubmissionSnapshot.OPERATION_REF, 1L);
            cancellationRequested = persistCancellationRequest(store, started.running(), cancellationRequested);
            cancellationRequested = store.find(accepted.tenantId(), accepted.jobId()).orElseThrow();
            Map<String, Object> confirmedRequest = Map.of(
                    "operationRef", "media.operation-slice.cancel-job",
                    "requestId", cancellationId,
                    "requestFingerprint", "f".repeat(64),
                    "state", "CANCELLED",
                    "providerOutcome", "NO_EFFECT_PROVEN");
            ProcessingJob cancelled = new ProcessingJob(
                    cancellationRequested.jobId(), cancellationRequested.requestId(),
                    cancellationRequested.tenantId(), cancellationRequested.principalId(), "", JobType.RENDER, "",
                    JobStatus.CANCELLED, cancellationRequested.createdAt(), cancellationRequested.startedAt(),
                    Instant.now(), Map.of("cancellationRequest", confirmedRequest), "CANCELLED",
                    cancellationRequested.version() + 1, "", FINGERPRINT,
                    RenderSubmissionSnapshot.OPERATION_REF, 1L);
            MediaLifecycleEvent cancelledEvent = new MediaLifecycleEvent(
                    "media:media.job.cancelled:" + cancelled.jobId() + ":" + cancelled.version(),
                    "media.job.cancelled", cancelled.tenantId(), cancelled.principalId(), cancellationId,
                    cancellationId, "job", cancelled.jobId(), cancelled.version(), "INTERNAL", Instant.now(),
                    Map.of("cancellationRequestId", cancellationId, "cancellationDisposition", "NO_EFFECT_PROVEN"));
            JobLease staleLease = new JobLease(lease.tenantId(), lease.jobId(), lease.ownerId(),
                    lease.fencingToken() + 1, lease.expiresAt());
            ProcessingJob expectedRequest = cancellationRequested;
            assertThatThrownBy(() -> store.markLocalRenderCancelledNoEffect(
                    expectedRequest, started.attempt(), staleLease, cancelled, cancelledEvent))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("identity is invalid");
            assertThat(store.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.RUNNING);

            ProcessingJob terminal = store.markLocalRenderCancelledNoEffect(
                    cancellationRequested, started.attempt(), lease, cancelled, cancelledEvent);
            assertThat(terminal.status()).isEqualTo(JobStatus.CANCELLED);
            assertThat(terminal.result().get("cancellationRequest")).isEqualTo(confirmedRequest);
            assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> {
                        assertThat(attempt.finality()).isEqualTo(AttemptFinality.NO_EFFECT_PROVEN);
                        assertThat(attempt.executionKind()).isEqualTo(AttemptExecutionKind.LOCAL_RENDER);
                        assertThat(attempt.outputSlotId()).isEqualTo(SLOT);
                    });
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void genericJ18JobReadRetainsCancellationRequestButWithholdsOutputProjection() throws Exception {
        HttpServer s3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s3.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String requestId = "request-j18-cancel-read-" + UUID.randomUUID();
            String cancellationId = "cancel-j18-read-" + UUID.randomUUID();
            ProcessingJob accepted = renderJob(requestId);
            createRenderJobWithSources(store, accepted,
                    snapshot(requestId, SLOT, MediaJ18RenderContracts.J18_MULTITRACK_PROFILE_REF));
            JobLease lease = store.claim(accepted, "local-render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = withStatus(accepted, JobStatus.RUNNING, accepted.version() + 1, Instant.now());
            var started = store.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);
            Map<String, Object> cancellationRequest = cancellationRequest(
                    started.running(), cancellationId, "DISPATCH_STARTED");
            ProcessingJob requested = new ProcessingJob(
                    started.running().jobId(), started.running().requestId(), started.running().tenantId(),
                    started.running().principalId(), "", JobType.RENDER, "", JobStatus.RUNNING,
                    started.running().createdAt(), started.running().startedAt(), null,
                    Map.of("cancellationRequest", cancellationRequest), "", started.running().version() + 1,
                    "", FINGERPRINT, RenderSubmissionSnapshot.OPERATION_REF, 1L);
            persistCancellationRequest(store, started.running(), requested);

            ProcessingJob observed = store.find(accepted.tenantId(), accepted.jobId()).orElseThrow();
            assertThat(observed.result()).containsOnlyKeys("cancellationRequest");
            Map<?, ?> observedCancellation = (Map<?, ?>) observed.result().get("cancellationRequest");
            assertThat(observedCancellation.get("requestId")).isEqualTo(cancellationId);
            assertThat(observedCancellation.get("state")).isEqualTo("CANCEL_REQUESTED");
            assertThat(observedCancellation.get("providerOutcome")).isEqualTo("DISPATCH_STARTED");
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void cancellationBeforeAttemptFinalizesBothUnclaimedAndClaimedAcceptedRender() throws Exception {
        HttpServer s3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s3.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            for (boolean acquireLease : List.of(false, true)) {
                String requestId = "request-render-pre-attempt-cancel-" + UUID.randomUUID();
                String cancellationId = "cancel-render-pre-attempt-" + UUID.randomUUID();
                ProcessingJob accepted = renderJob(requestId);
                createRenderJobWithSources(store, accepted, snapshot(requestId, SLOT));
                JobLease lease = acquireLease
                        ? store.claim(accepted, "local-render-worker", Instant.now().plusSeconds(90)) : null;
                Map<String, Object> request = cancellationRequest(
                        accepted, cancellationId, acquireLease ? "DISPATCH_STARTED" : "NO_DISPATCH");
                ProcessingJob cancellationRequested = new ProcessingJob(
                        accepted.jobId(), accepted.requestId(), accepted.tenantId(), accepted.principalId(), "",
                        JobType.RENDER, "", JobStatus.ACCEPTED, accepted.createdAt(), null, null,
                        Map.of("cancellationRequest", request), "", accepted.version() + 1, "", FINGERPRINT,
                        RenderSubmissionSnapshot.OPERATION_REF, 1L);
                cancellationRequested = persistCancellationRequest(store, accepted, cancellationRequested);
                cancellationRequested = store.find(accepted.tenantId(), accepted.jobId()).orElseThrow();
                Map<String, Object> confirmedRequest = Map.of(
                        "operationRef", "media.operation-slice.cancel-job",
                        "requestId", cancellationId,
                        "requestFingerprint", "f".repeat(64),
                        "state", "CANCELLED",
                        "providerOutcome", "NO_EFFECT_PROVEN");
                ProcessingJob cancelled = new ProcessingJob(
                        cancellationRequested.jobId(), cancellationRequested.requestId(),
                        cancellationRequested.tenantId(), cancellationRequested.principalId(), "", JobType.RENDER, "",
                        JobStatus.CANCELLED, cancellationRequested.createdAt(), null, Instant.now(),
                        Map.of("cancellationRequest", confirmedRequest), "CANCELLED",
                        cancellationRequested.version() + 1, "", FINGERPRINT,
                        RenderSubmissionSnapshot.OPERATION_REF, 1L);
                MediaLifecycleEvent event = new MediaLifecycleEvent(
                        "media:media.job.cancelled:" + cancelled.jobId() + ":" + cancelled.version(),
                        "media.job.cancelled", cancelled.tenantId(), cancelled.principalId(), cancellationId,
                        cancellationId, "job", cancelled.jobId(), cancelled.version(), "INTERNAL", Instant.now(),
                        Map.of("cancellationRequestId", cancellationId, "cancellationDisposition", "NO_EFFECT_PROVEN"));

                assertThat(store.markCanonicalRenderCancelledBeforeAttemptNoEffect(
                        cancellationRequested, lease, cancelled, event).status()).isEqualTo(JobStatus.CANCELLED);
                assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1)).isEmpty();
            }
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
            createRenderJobWithSources(workerA, accepted, snapshot(requestId, SLOT));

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
            createRenderJobWithSources(workerA, accepted, snapshot(requestId, SLOT));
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
            createRenderJobWithSources(store, legacy, snapshot(legacyRequestId, SLOT));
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
            createRenderJobWithSources(store, receiptJob, snapshot(receiptRequestId, SLOT));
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

    private static RenderSubmissionSnapshot snapshot(String requestId, String outputSlotId) {
        return snapshot(requestId, outputSlotId, "profile-render");
    }

    private static RenderSubmissionSnapshot snapshot(
            String requestId, String outputSlotId, String profileRef) {
        String sourceSuffix = requestId.replaceAll("[^A-Za-z0-9-]", "-");
        String sourceArtifactId = "artifact-source-" + sourceSuffix;
        String sourceVersionId = "version-source-" + sourceSuffix;
        return new RenderSubmissionSnapshot(
                RenderSubmissionSnapshot.VERSION, requestId, FINGERPRINT,
                RenderSubmissionSnapshot.OPERATION_REF, 1,
                new RenderPlanVersionRef("tenant-render", "plan-render", DIGEST),
                new RenderSourceSnapshot("snapshot-render",
                        List.of(new RenderSourceArtifactVersionRef(
                                "tenant-render", sourceArtifactId, sourceVersionId)),
                        DIGEST, false, ""),
                Map.of("confirmationReceiptRef", "confirmation-render"),
                new RenderProfileVersionRef(profileRef, "1", "profile-version-render", DIGEST),
                List.of(Map.of("objectType", "media.domain.artifact-version",
                        "identity", Map.of("tenantId", "tenant-render", "artifactId", sourceArtifactId,
                                "versionId", sourceVersionId))),
                List.of(), Map.of("purpose", "media.recording.render", "purposeRef", "purpose-render",
                        "rightsDecisionRef", "rights-render"),
                outputSlotId);
    }

    private static ProcessingJob createRenderJobWithSources(
            PostgresqlMediaJobStore store, ProcessingJob job, RenderSubmissionSnapshot snapshot) throws Exception {
        insertSnapshotSources(snapshot);
        return store.createRenderJob(job, FINGERPRINT, snapshot, acceptedRenderEvent(job), TEST_WORKSPACE_ID);
    }

    private static MediaLifecycleEvent acceptedRenderEvent(ProcessingJob job) {
        return new MediaLifecycleEvent(
                "media:media.job.accepted:" + job.jobId() + ":" + job.version(),
                "media.job.accepted", job.tenantId(), job.principalId(), job.requestId(), job.requestId(),
                "processing-job", job.jobId(), job.version(), "RESTRICTED", job.createdAt(),
                Map.of("jobId", job.jobId(), "operationRef", "media.operation-slice.submit-job",
                        "admissionState", "ACCEPTED"));
    }

    private static Map<String, Object> cancellationRequest(
            ProcessingJob expected, String requestId, String providerOutcome) {
        Instant requestedAt = Instant.now();
        return Map.of(
                "operationRef", "media.operation-slice.cancel-job",
                "requestId", requestId,
                "requestFingerprint", "f".repeat(64),
                "originCorrelationId", "cancel-origin-" + UUID.randomUUID(),
                "expectedJobVersion", expected.version(),
                "reason", "USER_REQUEST",
                "state", "CANCEL_REQUESTED",
                "providerOutcome", providerOutcome,
                "requestedAt", requestedAt.toString());
    }

    private static ProcessingJob persistCancellationRequest(
            PostgresqlMediaJobStore store, ProcessingJob expected, ProcessingJob updated) {
        Map<?, ?> cancellation = (Map<?, ?>) updated.result().get("cancellationRequest");
        String requestId = (String) cancellation.get("requestId");
        String originCorrelationId = (String) cancellation.get("originCorrelationId");
        Instant occurredAt = Instant.parse((String) cancellation.get("requestedAt"));
        String eventId = "media:media.job.cancel_requested:" + UUID.nameUUIDFromBytes((
                "media.job.cancel_requested:" + updated.tenantId() + ":" + updated.jobId() + ":" + requestId)
                .getBytes(StandardCharsets.UTF_8));
        MediaLifecycleEventIntent event = new MediaLifecycleEventIntent(
                eventId, "media.job.cancel_requested", MediaLifecycleEventIntent.EVENT_VERSION,
                updated.tenantId(), updated.principalId(), originCorrelationId, "", "processing-job",
                updated.jobId(), updated.version(), occurredAt, "RESTRICTED",
                Map.of("jobId", updated.jobId(), "cancellationRequestId", requestId,
                        "cancellationDisposition", "REQUESTED_NOT_FINAL"));
        return store.updateWithCancellationRequestIntent(expected, updated, event);
    }

    private static void insertSnapshotSources(RenderSubmissionSnapshot snapshot) throws Exception {
        long createdAt = System.currentTimeMillis();
        long expiresAt = createdAt + java.time.Duration.ofDays(2).toMillis();
        MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
        try (var connection = state.connection()) {
            for (var source : snapshot.sourceSnapshot().artifactVersionRefs().stream().distinct().toList()) {
                try (var query = connection.prepareStatement(
                        "SELECT scan_status FROM media_artifacts "
                                + "WHERE tenant_id=? AND artifact_id=? AND version_id=?")) {
                    query.setString(1, source.tenantId());
                    query.setString(2, source.artifactId());
                    query.setString(3, source.versionId());
                    try (var row = query.executeQuery()) {
                        if (row.next()) {
                            assertThat(row.getString("scan_status")).isEqualTo("CLEAN");
                            continue;
                        }
                    }
                }
                try (var insert = connection.prepareStatement(
                        "INSERT INTO media_artifacts (tenant_id,artifact_id,principal_id,file_name,content_type,size_bytes,"
                                + "version_id,sha256,object_reference,classification,created_at,expires_at,metadata_json,scan_status,workspace_id) "
                                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                    insert.setString(1, source.tenantId());
                    insert.setString(2, source.artifactId());
                    insert.setString(3, "source-principal");
                    insert.setString(4, "source-" + source.artifactId() + ".bin");
                    insert.setString(5, "application/octet-stream");
                    insert.setLong(6, sourceFixtureSizeBytes(source));
                    insert.setString(7, source.versionId());
                    insert.setString(8, DIGEST.startsWith("sha256:") ? DIGEST.substring("sha256:".length()) : DIGEST);
                    insert.setString(9, "s3://media-render-attempt-test/source-" + source.artifactId());
                    insert.setString(10, "INTERNAL");
                    insert.setLong(11, createdAt);
                    insert.setLong(12, expiresAt);
                    insert.setString(13, "{}");
                    insert.setString(14, "CLEAN");
                    insert.setString(15, TEST_WORKSPACE_ID);
                    assertThat(insert.executeUpdate()).isEqualTo(1);
                }
            }
        } finally {
            state.release();
        }
    }

    private static long sourceFixtureSizeBytes(
            com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef source) {
        String identity = source.tenantId() + "\n" + source.artifactId() + "\n" + source.versionId();
        try {
            String digest = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(identity.getBytes(StandardCharsets.UTF_8)));
            long hashPrefix = Long.parseLong(digest.substring(0, 12), 16);
            return 64L + hashPrefix % (256L * 1024 * 1024 - 64L);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable in the test runtime", impossible);
        }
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
