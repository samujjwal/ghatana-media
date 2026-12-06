package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** PostgreSQL and S3-compatible lost-ACK test with a real publisher JVM restart. */
@Testcontainers(disabledWithoutDocker = true)
class PostgresqlMediaOutboxPublisherCrashProcessTest {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));

    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8"))
            .withServices(LocalStackContainer.Service.S3);

    @Test
    void publisherProcessDiesAfterDurableDestinationAcceptsBeforeAckAndReplaysSameEvent(@TempDir Path tempDir)
            throws Exception {
        String bucket = "media-outbox-crash-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        Map<String, String> environment = runtimeEnvironment(bucket);
        Path destinationAttempts = tempDir.resolve("destination-attempts.log");
        Path acceptedMarker = tempDir.resolve("first-acceptance.marker");
        Path firstLog = tempDir.resolve("publisher-before-crash.log");
        Path restartLog = tempDir.resolve("publisher-after-restart.log");
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        String tenantId = "tenant-outbox-crash-" + UUID.randomUUID().toString().replace("-", "");
        ProcessingJob job = new ProcessingJob("job-outbox-crash", "request-outbox-crash", tenantId,
                "principal-a", "artifact-outbox-crash", JobType.TRANSCODE, "local", JobStatus.ACCEPTED,
                now, null, null, Map.of(), "", 1, "sha256:" + "b".repeat(64), "c".repeat(64));
        MediaLifecycleEvent accepted = new MediaLifecycleEvent(
                "media:media.job.accepted:" + job.jobId() + ":" + job.version(),
                "media.job.accepted", job.tenantId(), job.principalId(), job.requestId(), job.requestId(),
                "processing-job", job.jobId(), job.version(), "INTERNAL", job.createdAt(), Map.of(
                        "jobId", job.jobId(), "operationRef", "media.operation-slice.submit-job",
                        "admissionState", "ACCEPTED"));

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaOutboxPublicationSource keeper = new PostgresqlMediaOutboxPublicationSource()) {
            seedSourceArtifact(job);
            try (PostgresqlMediaJobStore jobs = new PostgresqlMediaJobStore()) {
                assertThat(jobs.create(job, "d".repeat(64), null, null, accepted,
                        "workspace-" + tenantId)).isEqualTo(job);
                assertThat(jobs.find(tenantId, job.jobId())).contains(job);
            }
            UUID eventId = eventForCorrelation(job.requestId());
            assertThat(publishedAt(eventId)).isNull();

            Process firstPublisher = startPublisher(environment, bucket, destinationAttempts, acceptedMarker,
                    firstLog, "publisher-before-crash", now, true);
            try {
                awaitAcceptance(firstPublisher, acceptedMarker, firstLog, eventId.toString());
                assertThat(publishedAt(eventId)).isNull();
                assertThat(attemptStatuses(eventId)).containsExactly("CLAIMED");
                assertThat(firstPublisher.isAlive())
                        .as("publisher remains blocked after destination acceptance and before PostgreSQL ACK")
                        .isTrue();
                firstPublisher.destroyForcibly();
                assertThat(firstPublisher.waitFor(15, TimeUnit.SECONDS)).isTrue();
            } finally {
                if (firstPublisher.isAlive()) firstPublisher.destroyForcibly().waitFor(15, TimeUnit.SECONDS);
            }

            Process restartedPublisher = startPublisher(environment, bucket, destinationAttempts,
                    tempDir.resolve("restart-acceptance.marker"), restartLog, "publisher-after-restart",
                    now.plusSeconds(6), false);
            try {
                assertThat(restartedPublisher.waitFor(30, TimeUnit.SECONDS)).isTrue();
                assertThat(restartedPublisher.exitValue()).withFailMessage(
                        "publisher restart failed: %s", Files.readString(restartLog)).isZero();
            } finally {
                if (restartedPublisher.isAlive()) restartedPublisher.destroyForcibly().waitFor(15, TimeUnit.SECONDS);
            }

            String objectKey = MediaOutboxPublisherCrashWorker.objectKey(eventId.toString());
            try (S3Client client = s3Client()) {
                var object = client.headObject(HeadObjectRequest.builder().bucket(bucket).key(objectKey).build());
                assertThat(object.metadata()).containsEntry("event-id", eventId.toString());
                assertThat(object.metadata().get("payload-sha256")).matches("[0-9a-f]{64}");
                String payload = client.getObjectAsBytes(GetObjectRequest.builder()
                        .bucket(bucket).key(objectKey).build()).asUtf8String();
                assertThat(payload).contains("job-outbox-crash", "ACCEPTED");
                assertThat(client.listObjectsV2(ListObjectsV2Request.builder()
                        .bucket(bucket).prefix("media-lifecycle/outbox/").build()).contents())
                        .hasSize(1);
            }
            assertThat(Files.readAllLines(destinationAttempts)).containsExactly(eventId.toString(), eventId.toString());
            assertThat(attemptStatuses(eventId)).containsExactly("OUTCOME_UNKNOWN", "PUBLISHED");
            assertThat(attemptFingerprints(eventId)).hasSize(2);
            assertThat(attemptFingerprints(eventId).getFirst()).isEqualTo(attemptFingerprints(eventId).get(1));
            assertThat(publishedAt(eventId)).isNotNull();
            try (PostgresqlMediaJobStore jobs = new PostgresqlMediaJobStore()) {
                assertThat(jobs.find(tenantId, job.jobId())).contains(job);
            }
        }
    }

    private static Process startPublisher(Map<String, String> environment, String bucket, Path attempts,
            Path acceptedMarker, Path log, String owner, Instant observedAt, boolean blockAfterAccept)
            throws Exception {
        String classpath = System.getProperty("media.child.classpath", "");
        if (classpath.isBlank()) throw new IllegalStateException("Gradle did not provide media.child.classpath");
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        ProcessBuilder builder = new ProcessBuilder(java.toString(), "-cp", classpath,
                MediaOutboxPublisherCrashWorker.class.getName(), attempts.toString(), acceptedMarker.toString(),
                owner, Long.toString(observedAt.toEpochMilli()), Boolean.toString(blockAfterAccept));
        builder.environment().putAll(environment);
        builder.environment().put("MEDIA_OUTBOX_DESTINATION_BUCKET", bucket);
        builder.redirectErrorStream(true);
        builder.redirectOutput(log.toFile());
        return builder.start();
    }

    private static void awaitAcceptance(Process child, Path marker, Path log, String eventId) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            if (Files.exists(marker) && Files.readString(marker).contains(eventId)) return;
            if (!child.isAlive()) {
                throw new AssertionError("publisher exited before durable S3 acceptance: " + Files.readString(log));
            }
            Thread.sleep(25);
        }
        throw new AssertionError("timed out waiting for durable S3 acceptance: " + Files.readString(log));
    }

    private static Map<String, String> runtimeEnvironment(String bucket) {
        return Map.ofEntries(
                Map.entry("MEDIA_RUNTIME_ENVIRONMENT", "test"),
                Map.entry("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl()),
                Map.entry("MEDIA_POSTGRES_USER", POSTGRES.getUsername()),
                Map.entry("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_OUTBOX_PG_PASSWORD"),
                Map.entry("MEDIA_OUTBOX_PG_PASSWORD", POSTGRES.getPassword()),
                Map.entry("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver"),
                Map.entry("MEDIA_POSTGRES_POOL_SIZE", "4"),
                Map.entry("MEDIA_S3_BUCKET", bucket),
                Map.entry("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpointOverride(LocalStackContainer.Service.S3).toString()),
                Map.entry("MEDIA_S3_REGION", LOCALSTACK.getRegion()),
                Map.entry("MEDIA_S3_PATH_STYLE", "true"),
                Map.entry("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_OUTBOX_ACCESS"),
                Map.entry("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_OUTBOX_SECRET"),
                Map.entry("MEDIA_OUTBOX_ACCESS", LOCALSTACK.getAccessKey()),
                Map.entry("MEDIA_OUTBOX_SECRET", LOCALSTACK.getSecretKey()));
    }

    private static void createBucket(String bucket) {
        try (S3Client client = s3Client()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
    }

    private static S3Client s3Client() {
        return S3Client.builder()
                .endpointOverride(LOCALSTACK.getEndpointOverride(LocalStackContainer.Service.S3))
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
    }

    private static void seedSourceArtifact(ProcessingJob job) throws Exception {
        MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
        try (Connection connection = state.connection(); PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO media_artifacts (tenant_id,artifact_id,principal_id,file_name,content_type,size_bytes,"
                        + "sha256,object_reference,classification,created_at,expires_at,metadata_json) "
                        + "VALUES (?,?,?,'source.bin','application/octet-stream',1,?,?,?,1,2,'{}')")) {
            insert.setString(1, job.tenantId());
            insert.setString(2, job.artifactId());
            insert.setString(3, job.principalId());
            insert.setString(4, "a".repeat(64));
            insert.setString(5, "object:" + job.artifactId());
            insert.setString(6, "PUBLIC");
            insert.executeUpdate();
        } finally {
            state.release();
        }
    }

    private static UUID eventForCorrelation(String correlationId) throws Exception {
        MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
        try (Connection connection = state.connection(); PreparedStatement query = connection.prepareStatement(
                "SELECT event_id FROM media_lifecycle_outbox WHERE correlation_id=?")) {
            query.setString(1, correlationId);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) throw new AssertionError("business transition did not append an outbox event");
                UUID eventId = UUID.fromString(row.getString(1));
                if (row.next()) throw new AssertionError("business transition appended duplicate outbox events");
                return eventId;
            }
        } finally {
            state.release();
        }
    }

    private static Long publishedAt(UUID eventId) throws Exception {
        MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
        try (Connection connection = state.connection(); PreparedStatement query = connection.prepareStatement(
                "SELECT published_at FROM media_lifecycle_outbox WHERE event_id=?")) {
            query.setObject(1, eventId);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) throw new AssertionError("outbox event is missing");
                long value = row.getLong(1);
                return row.wasNull() ? null : value;
            }
        } finally {
            state.release();
        }
    }

    private static java.util.List<String> attemptStatuses(UUID eventId) throws Exception {
        return attemptValues(eventId, "status");
    }

    private static java.util.List<String> attemptFingerprints(UUID eventId) throws Exception {
        return attemptValues(eventId, "payload_fingerprint");
    }

    private static java.util.List<String> attemptValues(UUID eventId, String column) throws Exception {
        if (!"status".equals(column) && !"payload_fingerprint".equals(column)) {
            throw new IllegalArgumentException("unsupported attempt column");
        }
        MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
        try (Connection connection = state.connection(); PreparedStatement query = connection.prepareStatement(
                "SELECT " + column + " FROM media_lifecycle_outbox_delivery_attempts WHERE event_id=? ORDER BY attempt_number")) {
            query.setObject(1, eventId);
            try (ResultSet rows = query.executeQuery()) {
                java.util.ArrayList<String> values = new java.util.ArrayList<>();
                while (rows.next()) values.add(rows.getString(1));
                return values;
            }
        } finally {
            state.release();
        }
    }
}
