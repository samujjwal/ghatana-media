package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderPlanVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderProfileVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Store-level contract checks for legacy and canonical submit-render request identity. */
class PostgresqlMediaJobRequestIdentityTest {
    private static final String TENANT = "tenant-request-identity";
    private static final String FINGERPRINT_A = "a".repeat(64);
    private static final String FINGERPRINT_B = "b".repeat(64);
    private static final String SNAPSHOT_DIGEST = "sha256:" + "c".repeat(64);
    private static final String OUTPUT_SLOT = "final-playable-recording-v1";
    private static final String WORKSPACE_ID = "workspace-request-identity-test";

    @Test
    void sameIdIsPrincipalScopedForCanonicalRenderReplayAndAcceptedEventsSurviveRestart() throws Exception {
        HttpServer s3 = fakeS3();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        String requestId = "shared-render-id";
        ProcessingJob principalA = renderJob("principal-a", requestId, FINGERPRINT_A);
        ProcessingJob principalB = renderJob("principal-b", requestId, FINGERPRINT_B);
        RenderSubmissionSnapshot snapshotA = snapshot(requestId, FINGERPRINT_A);
        RenderSubmissionSnapshot snapshotB = snapshot(requestId, FINGERPRINT_B);

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment)) {
            insertSourceVersion(environment, snapshotA);
            try (PostgresqlMediaJobStore initial = new PostgresqlMediaJobStore()) {
                ProcessingJob acceptedA = createRender(initial, principalA, snapshotA);
                ProcessingJob acceptedB = createRender(initial, principalB, snapshotB);
                assertThat(acceptedA.jobId()).isEqualTo(principalA.jobId());
                assertThat(acceptedB.jobId()).isEqualTo(principalB.jobId());
                assertThat(initial.findCanonicalRenderByRequest(TENANT, "principal-a", requestId))
                        .contains(acceptedA);
                assertThat(initial.findCanonicalRenderByRequest(TENANT, "principal-b", requestId))
                        .contains(acceptedB);
                assertThat(initial.findRenderSubmissionSnapshot(TENANT, acceptedA.jobId())).contains(snapshotA);
                assertThat(initial.findRenderSubmissionSnapshot(TENANT, acceptedB.jobId())).contains(snapshotB);
                assertThat(initial.findByRequest(TENANT, requestId)).isEmpty();
                insertReconciliationReadback(environment, acceptedA, "principal-a");
                insertReconciliationReadback(environment, acceptedB, "principal-b");
                assertThat(reconciliationOwners(environment, requestId))
                        .containsExactlyInAnyOrder("principal-a:" + acceptedA.jobId(),
                                "principal-b:" + acceptedB.jobId());

                ProcessingJob replay = renderJob("principal-a", requestId, FINGERPRINT_A);
                assertThat(createRender(initial, replay, snapshotA).jobId())
                        .isEqualTo(acceptedA.jobId());
                assertThat(createRender(initial,
                        renderJob("principal-b", requestId, FINGERPRINT_B), snapshotB).jobId())
                        .isEqualTo(acceptedB.jobId());

                ProcessingJob changed = renderJob("principal-a", requestId, FINGERPRINT_B);
                assertThatThrownBy(() -> createRender(
                        initial, changed, snapshot(requestId, FINGERPRINT_B)))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("request ID was reused");

                assertThat(outboxEventIds(environment, requestId)).hasSize(2).doesNotHaveDuplicates();
            }

            try (AutoCloseable restartedConfigured = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
                 PostgresqlMediaJobStore restarted = new PostgresqlMediaJobStore()) {
                ProcessingJob recovered = restarted.findCanonicalRenderByRequest(TENANT, "principal-a", requestId)
                        .orElseThrow();
                assertThat(recovered.jobId()).isEqualTo(principalA.jobId());
                assertThat(createRender(
                        restarted, renderJob("principal-a", requestId, FINGERPRINT_A), snapshotA).jobId())
                        .isEqualTo(principalA.jobId());
            }
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void legacyTenantCollisionRemainsAndCanShareLiteralIdWithCanonicalRender() throws Exception {
        HttpServer s3 = fakeS3();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        String requestId = "cross-family-id";

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            ProcessingJob render = renderJob("principal-render", requestId, FINGERPRINT_A);
            ProcessingJob legacy = legacyJob("principal-legacy", requestId, FINGERPRINT_B);
            RenderSubmissionSnapshot snapshot = snapshot(requestId, FINGERPRINT_A);
            insertSourceVersion(environment, snapshot);
            createRender(store, render, snapshot);
            store.create(legacy, FINGERPRINT_B);

            assertThat(store.findCanonicalRenderByRequest(TENANT, "principal-render", requestId))
                    .hasValueSatisfying(found -> assertThat(found.jobId()).isEqualTo(render.jobId()));
            assertThat(store.findByRequest(TENANT, requestId))
                    .hasValueSatisfying(found -> assertThat(found.jobId()).isEqualTo(legacy.jobId()));
            assertThat(outboxEventIds(environment, requestId)).hasSize(2).doesNotHaveDuplicates();

            ProcessingJob otherLegacyOwner = legacyJob("principal-other", requestId, FINGERPRINT_B);
            assertThatThrownBy(() -> store.create(otherLegacyOwner, FINGERPRINT_B))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("request ID was reused");
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void newLegacyAcceptedEventDoesNotCollideWithHistoricalCanonicalEventId() throws Exception {
        HttpServer s3 = fakeS3();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        String requestId = "historical-cross-family-id";

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            RenderSubmissionSnapshot snapshot = snapshot(requestId, FINGERPRINT_A);
            insertSourceVersion(environment, snapshot);
            ProcessingJob canonical = renderJob("principal-historical", requestId, FINGERPRINT_A);
            createRender(store, canonical, snapshot);

            // Before the identity migration, submit-render accepted events used this tenant/request UUID.
            UUID historicalEventId = UUID.nameUUIDFromBytes(("media.job.accepted:" + TENANT + ":" + requestId)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            UUID currentEventId = UUID.fromString(outboxEventIds(environment, requestId).getFirst());
            try (var connection = DriverManager.getConnection(
                         environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var update = connection.prepareStatement(
                         "UPDATE media_lifecycle_outbox SET event_id=? WHERE event_id=?")) {
                update.setObject(1, historicalEventId);
                update.setObject(2, currentEventId);
                assertThat(update.executeUpdate()).isEqualTo(1);
            }

            ProcessingJob legacy = legacyJob("principal-legacy", requestId, FINGERPRINT_B);
            store.create(legacy, FINGERPRINT_B);

            assertThat(store.findByRequest(TENANT, requestId)).hasValueSatisfying(found ->
                    assertThat(found.jobId()).isEqualTo(legacy.jobId()));
            assertThat(store.findCanonicalRenderByRequest(TENANT, "principal-historical", requestId))
                    .hasValueSatisfying(found -> assertThat(found.jobId()).isEqualTo(canonical.jobId()));
            assertThat(outboxEventIds(environment, requestId)).hasSize(2).doesNotHaveDuplicates()
                    .contains(historicalEventId.toString());
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void concurrentSamePrincipalSubmitConvergesToOneJobAndOneAcceptedEvent() throws Exception {
        HttpServer s3 = fakeS3();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        String requestId = "concurrent-render-id";

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore first = new PostgresqlMediaJobStore();
             PostgresqlMediaJobStore second = new PostgresqlMediaJobStore()) {
            ProcessingJob candidateA = renderJob("principal-concurrent", requestId, FINGERPRINT_A);
            ProcessingJob candidateB = renderJob("principal-concurrent", requestId, FINGERPRINT_A);
            RenderSubmissionSnapshot snapshot = snapshot(requestId, FINGERPRINT_A);
            insertSourceVersion(environment, snapshot);
            CountDownLatch start = new CountDownLatch(1);
            var executor = Executors.newFixedThreadPool(2);
            try {
                var a = executor.submit(() -> {
                    start.await();
                    return createRender(first, candidateA, snapshot);
                });
                var b = executor.submit(() -> {
                    start.await();
                    return createRender(second, candidateB, snapshot);
                });
                start.countDown();
                ProcessingJob acceptedA = a.get(10, TimeUnit.SECONDS);
                ProcessingJob acceptedB = b.get(10, TimeUnit.SECONDS);
                assertThat(acceptedA.jobId()).isEqualTo(acceptedB.jobId());
                assertThat(first.findCanonicalRenderByRequest(TENANT, "principal-concurrent", requestId))
                        .contains(acceptedA);
                assertThat(countJobs(environment, requestId)).isEqualTo(1);
                assertThat(outboxEventIds(environment, requestId)).hasSize(1);
            } finally {
                executor.shutdownNow();
            }
        } finally {
            s3.stop(0);
        }
    }

    private static ProcessingJob renderJob(String principalId, String requestId, String fingerprint) {
        return new ProcessingJob("render-job-" + UUID.randomUUID(), requestId, TENANT, principalId,
                null, JobType.RENDER, null, JobStatus.ACCEPTED, Instant.now(), null, null,
                Map.of(), "", 1, "", fingerprint, RenderSubmissionSnapshot.OPERATION_REF, 1L);
    }

    private static ProcessingJob legacyJob(String principalId, String requestId, String fingerprint) {
        return new ProcessingJob("legacy-job-" + UUID.randomUUID(), requestId, TENANT, principalId,
                "artifact-legacy", JobType.VISION, "provider-legacy", JobStatus.ACCEPTED,
                Instant.now(), null, null, Map.of(), "", 1, "sha256:" + "f".repeat(64), fingerprint);
    }

    private static ProcessingJob createRender(
            PostgresqlMediaJobStore store, ProcessingJob job, RenderSubmissionSnapshot snapshot) {
        MediaLifecycleEvent acceptedEvent = new MediaLifecycleEvent(
                "media:media.job.accepted:" + job.jobId() + ":" + job.version(),
                "media.job.accepted", job.tenantId(), job.principalId(), job.requestId(), job.requestId(),
                "processing-job", job.jobId(), job.version(), "RESTRICTED", job.createdAt(),
                Map.of("jobId", job.jobId(), "operationRef", "media.operation-slice.submit-job",
                        "admissionState", "ACCEPTED"));
        return store.createRenderJob(job, job.requestFingerprint(), snapshot, acceptedEvent, WORKSPACE_ID);
    }

    private static void insertSourceVersion(
            Map<String, String> environment, RenderSubmissionSnapshot snapshot) throws Exception {
        long now = System.currentTimeMillis();
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
             var insert = connection.prepareStatement(
                     "INSERT INTO media_artifacts (tenant_id,artifact_id,principal_id,file_name,content_type,size_bytes,"
                             + "version_id,sha256,object_reference,classification,created_at,expires_at,metadata_json,"
                             + "scan_status,workspace_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            for (RenderSourceArtifactVersionRef source : snapshot.sourceSnapshot().artifactVersionRefs().stream()
                    .distinct().toList()) {
                insert.setString(1, source.tenantId());
                insert.setString(2, source.artifactId());
                insert.setString(3, "source-principal");
                insert.setString(4, "source-" + source.artifactId() + ".bin");
                insert.setString(5, "application/octet-stream");
                insert.setLong(6, 128);
                insert.setString(7, source.versionId());
                insert.setString(8, "d".repeat(64));
                insert.setString(9, "s3://media-request-identity-test/" + source.artifactId());
                insert.setString(10, "INTERNAL");
                insert.setLong(11, now);
                insert.setLong(12, now + 86_400_000L);
                insert.setString(13, "{}");
                insert.setString(14, "CLEAN");
                insert.setString(15, WORKSPACE_ID);
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    private static RenderSubmissionSnapshot snapshot(String requestId, String fingerprint) {
        return new RenderSubmissionSnapshot(
                RenderSubmissionSnapshot.VERSION, requestId, fingerprint,
                RenderSubmissionSnapshot.OPERATION_REF, 1,
                new RenderPlanVersionRef(TENANT, "plan-request-identity", SNAPSHOT_DIGEST),
                new RenderSourceSnapshot("source-request-identity",
                        List.of(new RenderSourceArtifactVersionRef(TENANT, "source-artifact", "source-version")),
                        SNAPSHOT_DIGEST, false, ""),
                Map.of("confirmationReceiptRef", "confirmed-request-identity"),
                new RenderProfileVersionRef("profile-request-identity", "1", "profile-version-request-identity",
                        SNAPSHOT_DIGEST),
                List.of(Map.of("objectType", "media.domain.artifact-version",
                        "identity", Map.of("tenantId", TENANT, "artifactId", "source-artifact",
                                "versionId", "source-version"))),
                List.of(), Map.of("purpose", "media.recording.render", "purposeRef", "purpose-request-identity",
                        "rightsDecisionRef", "rights-request-identity"), OUTPUT_SLOT);
    }

    private static HttpServer fakeS3() throws Exception {
        HttpServer s3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s3.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        s3.start();
        return s3;
    }

    private static Map<String, String> environment(int s3Port) {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        environment.put("MEDIA_POSTGRES_JDBC_URL", "jdbc:h2:mem:request_identity_"
                + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;"
                + "INIT=CREATE ALIAS IF NOT EXISTS clock_timestamp FOR "
                + "'com.ghatana.media.provider.aws.MediaRenderH2Functions.clockTimestamp'");
        environment.put("MEDIA_POSTGRES_USER", "sa");
        environment.put("MEDIA_POSTGRES_DRIVER", "org.h2.Driver");
        environment.put("MEDIA_S3_BUCKET", "media-request-identity-test");
        environment.put("MEDIA_S3_ENDPOINT", "http://127.0.0.1:" + s3Port);
        environment.put("MEDIA_S3_REGION", "us-east-1");
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:REQUEST_IDENTITY_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:REQUEST_IDENTITY_SECRET");
        environment.put("REQUEST_IDENTITY_ACCESS", "test-access");
        environment.put("REQUEST_IDENTITY_SECRET", "test-secret");
        return environment;
    }

    private static List<String> outboxEventIds(Map<String, String> environment, String requestId) throws Exception {
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
             var query = connection.prepareStatement(
                     "SELECT event_id FROM media_lifecycle_outbox WHERE tenant_id=? AND correlation_id=?")) {
            query.setString(1, TENANT);
            query.setString(2, requestId);
            try (var rows = query.executeQuery()) {
                java.util.ArrayList<String> ids = new java.util.ArrayList<>();
                while (rows.next()) ids.add(rows.getString(1));
                return ids;
            }
        }
    }

    private static int countJobs(Map<String, String> environment, String requestId) throws Exception {
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
             var query = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id=?")) {
            query.setString(1, TENANT);
            query.setString(2, requestId);
            try (var row = query.executeQuery()) {
                row.next();
                return row.getInt(1);
            }
        }
    }

    private static void insertReconciliationReadback(
            Map<String, String> environment, ProcessingJob job, String principalId) throws Exception {
        long now = System.currentTimeMillis();
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "")) {
            try (var attempt = connection.prepareStatement("""
                    INSERT INTO media_processing_attempts
                        (tenant_id,job_id,attempt_number,request_id,provider_id,request_fingerprint,lease_owner,
                         fencing_token,state,result_json,provenance_json,observation_json,created_at,updated_at)
                    VALUES (?,?,1,?,'local-render',?,'request-identity-test',1,'OUTCOME_UNKNOWN','{}','{}','{}',?,?)
                    """)) {
                attempt.setString(1, job.tenantId());
                attempt.setString(2, job.jobId());
                attempt.setString(3, job.requestId());
                attempt.setString(4, job.requestFingerprint());
                attempt.setLong(5, now);
                attempt.setLong(6, now);
                attempt.executeUpdate();
            }
            String reconciliationId = "reconcile:" + job.jobId();
            try (var ledger = connection.prepareStatement("""
                    INSERT INTO media_job_reconciliation_ledger
                        (tenant_id,principal_id,job_id,reconciliation_request_id,reconciliation_request_fingerprint,
                         expected_job_version,accepted_request_snapshot_ref,original_submit_request_id,
                         original_submission_fingerprint,resolved_attempt_id,attempt_number,reconciliation_fence_ref,
                         fence_epoch,reconciling_job_revision_ref,reconciliation_receipt_ref,outcome,
                         t04_transition_ref,created_at,updated_at)
                    VALUES (?,?,?,?,?,1,?,?,?, ?,1,?,1,?,?,'RECONCILING',?,?,?)
                    """)) {
                ledger.setString(1, job.tenantId());
                ledger.setString(2, principalId);
                ledger.setString(3, job.jobId());
                ledger.setString(4, reconciliationId);
                ledger.setString(5, "sha256:" + "d".repeat(64));
                ledger.setString(6, "accepted-snapshot:" + job.jobId());
                ledger.setString(7, job.requestId());
                ledger.setString(8, "sha256:" + job.requestFingerprint());
                ledger.setString(9, "attempt:" + job.jobId() + ":1");
                ledger.setString(10, "fence:" + job.jobId());
                ledger.setString(11, "revision:" + job.jobId());
                ledger.setString(12, "receipt:" + job.jobId());
                ledger.setString(13, "t04:" + job.jobId());
                ledger.setLong(14, now);
                ledger.setLong(15, now);
                ledger.executeUpdate();
            }
        }
    }

    private static List<String> reconciliationOwners(Map<String, String> environment, String requestId)
            throws Exception {
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
             var query = connection.prepareStatement("""
                     SELECT principal_id,job_id FROM media_job_reconciliation_ledger
                     WHERE tenant_id=? AND original_submit_request_id=?
                     """)) {
            query.setString(1, TENANT);
            query.setString(2, requestId);
            try (var rows = query.executeQuery()) {
                java.util.ArrayList<String> owners = new java.util.ArrayList<>();
                while (rows.next()) owners.add(rows.getString(1) + ":" + rows.getString(2));
                return owners;
            }
        }
    }
}
