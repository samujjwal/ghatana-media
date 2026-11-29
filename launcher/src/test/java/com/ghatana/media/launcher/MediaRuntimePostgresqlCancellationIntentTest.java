package com.ghatana.media.launcher;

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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** End-to-end request replay coverage through the PostgreSQL-backed Media job store. */
@Testcontainers(disabledWithoutDocker = true)
class MediaRuntimePostgresqlCancellationIntentTest {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));

    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void sameCancellationRequestReplayAgainstPostgresqlWritesOneNativeIntent(@TempDir Path tempDir)
            throws Exception {
        String runId = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-cancel-intent-" + runId;
        createBucket(bucket);
        String tenantId = "tenant-cancel-intent-" + runId;
        String jobId = "job-cancel-intent-" + runId;
        String requestId = "cancel-intent-" + runId;
        Map<String, String> environment = environment(bucket);
        Path marker = tempDir.resolve("cancel-intent.marker");
        Path log = tempDir.resolve("cancel-intent-worker.log");
        Process worker = startWorker(environment, marker, tenantId, jobId, requestId, log);
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
            while (System.nanoTime() < deadline) {
                if (Files.exists(marker)) break;
                if (!worker.isAlive()) {
                    throw new AssertionError("cancellation replay worker exited early: " + logText(log));
                }
                Thread.sleep(25);
            }
            assertThat(Files.exists(marker)).as(logText(log)).isTrue();
            assertThat(worker.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(worker.exitValue()).as(logText(log)).isZero();
            assertThat(Files.readString(marker)).contains("NATIVE_CANCELLATION_REPLAY_PASS");
        } finally {
            if (worker.isAlive()) worker.destroyForcibly().waitFor(15, TimeUnit.SECONDS);
        }
    }

    private static Process startWorker(
            Map<String, String> environment, Path marker, String tenantId, String jobId,
            String cancellationRequestId, Path log) throws Exception {
        String classpath = System.getProperty("media.child.classpath", "");
        if (classpath.isBlank()) throw new IllegalStateException("Gradle did not provide media.child.classpath");
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        ProcessBuilder builder = new ProcessBuilder(java.toString(), "-cp", classpath,
                MediaRuntimePostgresqlCancellationIntentWorker.class.getName(), marker.toString(),
                tenantId, jobId, cancellationRequestId);
        builder.environment().putAll(environment);
        builder.redirectErrorStream(true);
        builder.redirectOutput(log.toFile());
        return builder.start();
    }

    private static void createBucket(String bucket) {
        try (S3Client client = S3Client.builder()
                .endpointOverride(LOCALSTACK.getEndpointOverride(S3))
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
    }

    private static Map<String, String> environment(String bucket) {
        Map<String, String> values = new HashMap<>();
        values.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        values.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        values.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        values.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_CANCEL_TEST_DB_PASSWORD");
        values.put("MEDIA_CANCEL_TEST_DB_PASSWORD", POSTGRES.getPassword());
        values.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        values.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        values.put("MEDIA_S3_BUCKET", bucket);
        values.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpointOverride(S3).toString());
        values.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        values.put("MEDIA_S3_PATH_STYLE", "true");
        values.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
        values.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_CANCEL_TEST_S3_ACCESS");
        values.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_CANCEL_TEST_S3_SECRET");
        values.put("MEDIA_CANCEL_TEST_S3_ACCESS", LOCALSTACK.getAccessKey());
        values.put("MEDIA_CANCEL_TEST_S3_SECRET", LOCALSTACK.getSecretKey());
        return values;
    }

    private static String logText(Path log) throws Exception {
        return Files.exists(log) ? Files.readString(log, StandardCharsets.UTF_8) : "<no child output>";
    }
}
