package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;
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

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** Exercises startup readiness through the registered persistent Media providers. */
@Testcontainers(disabledWithoutDocker = true)
class MediaRuntimeComposeReadinessTest {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));

    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void isolatedDevelopmentCompositionStartsCoreWithRealPersistentStoresAndUnavailableFeedAuthorization()
            throws Exception {
        String runId = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-readiness-" + runId;
        createBucket(bucket);

        Path directory = Files.createTempDirectory("media-runtime-compose-readiness-");
        Path marker = directory.resolve("compose-readiness.txt");
        Path log = directory.resolve("compose-readiness.log");
        String classpath = System.getProperty("media.child.classpath", "");
        assertThat(classpath).as("Gradle test runtime classpath for provider ServiceLoader").isNotBlank();
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        ProcessBuilder builder = new ProcessBuilder(java.toString(), "-cp", classpath,
                MediaRuntimeComposeReadinessWorker.class.getName(), marker.toString());
        builder.environment().putAll(environment(bucket));
        builder.redirectErrorStream(true);
        builder.redirectOutput(log.toFile());
        Process worker = builder.start();
        try {
            assertThat(worker.waitFor(120, TimeUnit.SECONDS)).as(logText(log)).isTrue();
            assertThat(worker.exitValue()).as(logText(log)).isZero();
            assertThat(Files.readString(marker)).contains(
                    "COMPOSE_READINESS_PASS",
                    "coreExecutionReady=true",
                    "fullProductReady=false",
                    "isolatedDevelopmentExecution=true",
                    "artifactStoreId=s3-postgresql",
                    "jobStoreId=postgresql",
                    "streamStoreId=postgresql",
                    "feedStoreReady=false",
                    "policyEngineReady=false",
                    "workspaceAuthorizationReady=false");
        } finally {
            if (worker.isAlive()) worker.destroyForcibly().waitFor(15, TimeUnit.SECONDS);
        }
    }

    private static String logText(Path log) {
        try { return Files.exists(log) ? Files.readString(log) : "compose readiness child produced no log"; }
        catch (Exception failure) { return "unable to read compose readiness child log: " + failure.getMessage(); }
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
        values.put("MEDIA_RUNTIME_ENABLED", "true");
        values.put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        values.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
        values.put("MEDIA_LOCAL_STORES_ENABLED", "false");
        values.put("MEDIA_LOCAL_PROVIDER_ENABLED", "true");
        values.put("MEDIA_ARTIFACT_STORE_ID", "s3-postgresql");
        values.put("MEDIA_JOB_STORE_ID", "postgresql");
        values.put("MEDIA_STREAM_STORE_ID", "postgresql");
        values.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        values.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        values.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_READINESS_DB_PASSWORD");
        values.put("MEDIA_READINESS_DB_PASSWORD", POSTGRES.getPassword());
        values.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        values.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        values.put("MEDIA_S3_BUCKET", bucket);
        values.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpointOverride(S3).toString());
        values.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        values.put("MEDIA_S3_PATH_STYLE", "true");
        values.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
        values.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_READINESS_S3_ACCESS");
        values.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_READINESS_S3_SECRET");
        values.put("MEDIA_READINESS_S3_ACCESS", LOCALSTACK.getAccessKey());
        values.put("MEDIA_READINESS_S3_SECRET", LOCALSTACK.getSecretKey());
        return values;
    }
}
