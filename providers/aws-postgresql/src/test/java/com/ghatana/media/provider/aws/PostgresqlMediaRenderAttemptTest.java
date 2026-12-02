package com.ghatana.media.provider.aws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptExecutionKind;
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
    void renderClaimIsExclusiveAndExpiredDispatchIntentReconcilesUnknownWithoutRetry() throws Exception {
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
            try (var connection = DriverManager.getConnection(
                    environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var query = connection.prepareStatement(
                         "SELECT state FROM media_processing_attempts WHERE tenant_id=? AND job_id=? "
                                 + "AND attempt_number=1")) {
                query.setString(1, accepted.tenantId());
                query.setString(2, accepted.jobId());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString("state")).isEqualTo("DISPATCH_INTENDED");
                }
            }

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

    private static MediaLifecycleEvent event(ProcessingJob job) {
        return new MediaLifecycleEvent("media:render-attempt:unknown:" + job.jobId(), "MEDIA_JOB_OUTCOME_UNKNOWN",
                job.tenantId(), job.principalId(), job.requestId(), job.requestId(), "job", job.jobId(),
                job.version(), "INTERNAL", Instant.now(), Map.of());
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
                List.of(Map.of("slotId", "input1"), Map.of("slotId", "input2")),
                List.of(), Map.of("purposeRef", "purpose-render", "rightsDecisionRef", "rights-render"),
                outputSlotId);
    }

    private static Map<String, String> environment(int s3Port) {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        environment.put("MEDIA_POSTGRES_JDBC_URL", "jdbc:h2:mem:render_attempt_"
                + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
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
