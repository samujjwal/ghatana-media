package com.ghatana.media.provider.aws;

import static org.assertj.core.api.Assertions.assertThat;

import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Covers canonical cancellation identity while keeping cleanup-only updates outside the V016 event family. */
class PostgresqlMediaCleanupCancellationOutboxTest {
    private static final String REQUEST_FINGERPRINT = "a".repeat(64);
    private static final String ARTIFACT_DIGEST = "b".repeat(64);

    @Test
    void cleanupCancellationWithoutCanonicalRequestKeepsV011AndEmitsNoNativeIntent() throws Exception {
        HttpServer s3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s3.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        s3.start();
        String tenantId = "tenant-cleanup-" + UUID.randomUUID();
        String jobId = "job-cleanup-" + UUID.randomUUID();
        String requestId = "request-cleanup-" + UUID.randomUUID();
        String artifactId = "artifact-cleanup-" + UUID.randomUUID();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            insertArtifact(environment, tenantId, artifactId);
            Instant createdAt = Instant.now();
            ProcessingJob accepted = new ProcessingJob(
                    jobId, requestId, tenantId, "principal-cleanup", artifactId, JobType.TRANSCODE, "local",
                    JobStatus.ACCEPTED, createdAt, null, null, Map.of(), "", 1,
                    "sha256:" + ARTIFACT_DIGEST, REQUEST_FINGERPRINT);
            MediaLifecycleEvent acceptedEvent = new MediaLifecycleEvent(
                    "media:media.job.accepted:" + jobId + ":1", "media.job.accepted", tenantId,
                    accepted.principalId(), "correlation-cleanup", requestId, "processing-job", jobId, 1,
                    "INTERNAL", createdAt, Map.of(
                            "jobId", jobId,
                            "operationRef", "media.operation-slice.submit-job",
                            "admissionState", "ACCEPTED"));
            store.create(accepted, REQUEST_FINGERPRINT, null, null, acceptedEvent,
                    "workspace-" + tenantId);

            Instant startedAt = Instant.now();
            ProcessingJob running = copy(accepted, JobStatus.RUNNING, startedAt, null, Map.of(), "", 2);
            store.update(accepted, running);
            ProcessingJob cleanupCancelled = copy(
                    running, JobStatus.CANCELLED, startedAt, Instant.now(),
                    Map.of("cancellationOutcome", "CONFIRMED"), "CANCELLED", 3);
            store.update(running, cleanupCancelled);

            assertThat(store.find(tenantId, jobId).orElseThrow().status()).isEqualTo(JobStatus.CANCELLED);
            assertThat(countV011(environment, tenantId, "MEDIA_JOB_CANCELLED")).isEqualTo(1);
            assertThat(countNative(environment, tenantId, jobId, "media.job.cancelled")).isZero();
            assertThat(countNative(environment, tenantId, jobId, "media.job.accepted")).isEqualTo(1);
        } finally {
            s3.stop(0);
        }
    }

    private static ProcessingJob copy(
            ProcessingJob source, JobStatus status, Instant startedAt, Instant completedAt,
            Map<String, Object> result, String failureCode, long version) {
        return new ProcessingJob(
                source.jobId(), source.requestId(), source.tenantId(), source.principalId(), source.artifactId(),
                source.jobType(), source.providerId(), status, source.createdAt(), startedAt, completedAt,
                result, failureCode, version, source.expectedArtifactVersion(), source.requestFingerprint(),
                source.canonicalTargetOperationRef(), source.canonicalTargetOperationVersion());
    }

    private static void insertArtifact(Map<String, String> environment, String tenantId, String artifactId)
            throws Exception {
        try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
             var insert = connection.prepareStatement(
                     "INSERT INTO media_artifacts (tenant_id,artifact_id,principal_id,file_name,content_type,size_bytes,"
                             + "sha256,object_reference,classification,created_at,expires_at,metadata_json) "
                             + "VALUES (?,?,?,'source.bin','application/octet-stream',1,?,?,?, ?,?,'{}')")) {
            long now = System.currentTimeMillis();
            insert.setString(1, tenantId);
            insert.setString(2, artifactId);
            insert.setString(3, "principal-cleanup");
            insert.setString(4, ARTIFACT_DIGEST);
            insert.setString(5, "object:" + artifactId);
            insert.setString(6, "INTERNAL");
            insert.setLong(7, now);
            insert.setLong(8, now + 86_400_000L);
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
    }

    private static long countV011(Map<String, String> environment, String tenantId, String eventType)
            throws Exception {
        try (var connection = DriverManager.getConnection(
                     environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
             var query = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_lifecycle_outbox WHERE tenant_id=? AND event_type=?")) {
            query.setString(1, tenantId);
            query.setString(2, eventType);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getLong(1);
            }
        }
    }

    private static long countNative(
            Map<String, String> environment, String tenantId, String jobId, String eventType) throws Exception {
        try (var connection = DriverManager.getConnection(
                     environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
             var query = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_processing_lifecycle_outbox "
                             + "WHERE tenant_id=? AND aggregate_id=? AND event_type=?")) {
            query.setString(1, tenantId);
            query.setString(2, jobId);
            query.setString(3, eventType);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getLong(1);
            }
        }
    }

    private static Map<String, String> environment(int s3Port) {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        environment.put("MEDIA_POSTGRES_JDBC_URL", "jdbc:h2:mem:cleanup_cancel_"
                + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        environment.put("MEDIA_POSTGRES_USER", "sa");
        environment.put("MEDIA_POSTGRES_DRIVER", "org.h2.Driver");
        environment.put("MEDIA_S3_BUCKET", "media-cleanup-cancel-test");
        environment.put("MEDIA_S3_ENDPOINT", "http://127.0.0.1:" + s3Port);
        environment.put("MEDIA_S3_REGION", "us-east-1");
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:CLEANUP_TEST_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:CLEANUP_TEST_SECRET");
        environment.put("CLEANUP_TEST_ACCESS", "test-access");
        environment.put("CLEANUP_TEST_SECRET", "test-secret");
        return environment;
    }
}
