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
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** PostgreSQL-backed MediaRuntime recovery for a synthetic ambiguous MM child after JVM death. */
@Testcontainers(disabledWithoutDocker = true)
class MediaRuntimePostgresqlMultimodalRestartTest {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));

    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    private record Identity(String tenantId, String parentJobId, String childJobId, String parentRequestId) { }

    @Test
    void qualifiedCrossModalUsesDurableAttemptsAndTypedReadback(@TempDir Path tempDir) throws Exception {
        String runId = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-mm-qualified-" + runId;
        createBucket(bucket);
        Path marker = tempDir.resolve("qualified.marker");
        Path log = tempDir.resolve("qualified.log");
        // The durable production admission boundary requires an HTTPS S3 endpoint.
        // The proxy terminates test TLS and forwards to the actual isolated LocalStack S3.
        try (var proxy = new LocalTlsS3Proxy(tempDir, LOCALSTACK.getEndpointOverride(S3))) {
            Map<String, String> env = environment(bucket);
            env.put("MEDIA_S3_ENDPOINT", proxy.endpoint());
            env.put("MEDIA_MM_TEST_TRUSTSTORE", proxy.trustStore().toString());
            Process worker = startWorker(env, "qualified-cross-modal", marker,
                    new Identity("unused", "unused", "unused", "unused"), log);
            try {
                awaitMarker(worker, marker, "QUALIFIED_CROSS_MODAL_TYPED_READBACK", log);
                assertThat(worker.waitFor(15, TimeUnit.SECONDS)).isTrue();
                assertThat(worker.exitValue()).isZero();
            } finally {
                if (worker.isAlive()) worker.destroyForcibly().waitFor(15, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void restartedLocalSingleChildProvesNoEffectOnlyFromExactCleanup(@TempDir Path tempDir) throws Exception {
        String runId = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-mm-no-dispatch-" + runId;
        createBucket(bucket);
        Identity identity = new Identity("tenant-mm-cleanup-" + runId, "job-mm-cleanup-" + runId,
                "job-mm-cleanup-child-" + runId, "request-mm-cleanup-" + runId);
        Map<String, String> environment = environment(bucket);
        Path seedMarker = tempDir.resolve("no-dispatch-seed.marker");
        Path seedLog = tempDir.resolve("no-dispatch-seed.log");
        Process seed = startWorker(environment, "seed-no-dispatch", seedMarker, identity, seedLog);
        try {
            awaitMarker(seed, seedMarker, "CHILD_NO_DISPATCH_COMMITTED", seedLog);
            seed.destroyForcibly();
            assertThat(seed.waitFor(15, TimeUnit.SECONDS)).isTrue();
        } finally {
            if (seed.isAlive()) seed.destroyForcibly().waitFor(15, TimeUnit.SECONDS);
        }
        Path observed = tempDir.resolve("no-dispatch-recovery.marker");
        Path recoveryLog = tempDir.resolve("no-dispatch-recovery.log");
        Process recovery = startWorker(environment, "recover-no-dispatch", observed, identity, recoveryLog);
        try {
            awaitMarker(recovery, observed, "PARENT_NO_EFFECT_PROVEN", recoveryLog);
            assertThat(recovery.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(recovery.exitValue()).isZero();
        } finally {
            if (recovery.isAlive()) recovery.destroyForcibly().waitFor(15, TimeUnit.SECONDS);
        }
    }

    @Test
    void restartedRuntimeKeepsParentUnknownAndDoesNotReplaySyntheticUnknownChild(@TempDir Path tempDir)
            throws Exception {
        String runId = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-mm-runtime-" + runId;
        createBucket(bucket);
        Identity identity = new Identity("tenant-mm-runtime-" + runId,
                "job-mm-runtime-" + runId, "job-mm-runtime-vision-" + runId,
                "request-mm-runtime-" + runId);
        Map<String, String> environment = environment(bucket);
        Path seedMarker = tempDir.resolve("seed-committed.marker");
        Path seedLog = tempDir.resolve("seed-worker.log");

        Process seed = startWorker(environment, "seed", seedMarker, identity, seedLog);
        try {
            awaitMarker(seed, seedMarker, "CHILD_UNKNOWN_COMMITTED", seedLog);
            seed.destroyForcibly();
            assertThat(seed.waitFor(15, TimeUnit.SECONDS)).isTrue();
        } finally {
            if (seed.isAlive()) seed.destroyForcibly().waitFor(15, TimeUnit.SECONDS);
        }

        Path recoveryMarker = tempDir.resolve("runtime-recovered.marker");
        Path recoveryLog = tempDir.resolve("recovery-worker.log");
        Process recovery = startWorker(environment, "recover", recoveryMarker, identity, recoveryLog);
        try {
            awaitMarker(recovery, recoveryMarker, "PARENT_OUTCOME_UNKNOWN", recoveryLog);
            assertThat(recovery.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(recovery.exitValue()).isZero();
        } finally {
            if (recovery.isAlive()) recovery.destroyForcibly().waitFor(15, TimeUnit.SECONDS);
        }
    }

    @Test
    void restartedRuntimeKeepsSyntheticPreReceiptAndPostReceiptCutsUnknownWithoutRedispatch(@TempDir Path tempDir)
            throws Exception {
        for (String checkpoint : new String[] {"pre-receipt", "post-receipt"}) {
            String runId = UUID.randomUUID().toString().replace("-", "");
            String bucket = "media-mm-cut-" + runId;
            createBucket(bucket);
            Identity identity = new Identity("tenant-mm-cut-" + runId,
                    "job-mm-cut-" + runId, "job-mm-cut-child-" + runId,
                    "request-mm-cut-" + runId);
            Map<String, String> environment = environment(bucket);
            Path seedMarker = tempDir.resolve(checkpoint + "-seed-" + runId + ".marker");
            Path seedLog = tempDir.resolve(checkpoint + "-seed-" + runId + ".log");

            Process seed = startWorker(environment, "seed-" + checkpoint, seedMarker, identity, seedLog);
            try {
                awaitMarker(seed, seedMarker, "CHILD_" + checkpoint.toUpperCase().replace('-', '_'), seedLog);
                seed.destroyForcibly();
                assertThat(seed.waitFor(15, TimeUnit.SECONDS)).isTrue();
            } finally {
                if (seed.isAlive()) seed.destroyForcibly().waitFor(15, TimeUnit.SECONDS);
            }

            Path recoveryMarker = tempDir.resolve(checkpoint + "-recovery-" + runId + ".marker");
            Path recoveryLog = tempDir.resolve(checkpoint + "-recovery-" + runId + ".log");
            Process recovery = startWorker(environment, "recover-" + checkpoint,
                    recoveryMarker, identity, recoveryLog);
            try {
                awaitMarker(recovery, recoveryMarker, "CHILD_CUT_OUTCOME_UNKNOWN", recoveryLog);
                assertThat(recovery.waitFor(15, TimeUnit.SECONDS)).isTrue();
                assertThat(recovery.exitValue()).isZero();
            } finally {
                if (recovery.isAlive()) recovery.destroyForcibly().waitFor(15, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void staleParentAcknowledgementCannotOverwritePersistedCompareAndSet(@TempDir Path tempDir)
            throws Exception {
        String runId = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-mm-parent-cas-" + runId;
        createBucket(bucket);
        Identity identity = new Identity("tenant-mm-parent-cas-" + runId,
                "job-mm-parent-cas-" + runId, "job-mm-parent-cas-child-" + runId,
                "request-mm-parent-cas-" + runId);
        Path marker = tempDir.resolve("parent-cas.marker");
        Path log = tempDir.resolve("parent-cas-worker.log");

        Process worker = startWorker(environment(bucket),
                "parent-cas", marker, identity, log);
        try {
            awaitMarker(worker, marker, "STALE_PARENT_WRITE_REJECTED", log);
            assertThat(worker.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(worker.exitValue()).isZero();
        } finally {
            if (worker.isAlive()) worker.destroyForcibly().waitFor(15, TimeUnit.SECONDS);
        }
    }

    private static Process startWorker(
            Map<String, String> environment, String mode, Path marker, Identity identity, Path log)
            throws Exception {
        String classpath = System.getProperty("media.child.classpath", "");
        if (classpath.isBlank()) throw new IllegalStateException("Gradle did not provide media.child.classpath");
        Path javaExecutable = Path.of(System.getProperty("java.home"), "bin", "java");
        var command = new java.util.ArrayList<String>();
        command.add(javaExecutable.toString());
        if (environment.containsKey("MEDIA_MM_TEST_TRUSTSTORE")) {
            command.add("-Djavax.net.ssl.trustStore=" + environment.get("MEDIA_MM_TEST_TRUSTSTORE"));
            command.add("-Djavax.net.ssl.trustStoreType=PKCS12");
            command.add("-Djavax.net.ssl.trustStorePassword=" + LocalTlsS3Proxy.PASSWORD);
        }
        command.addAll(java.util.List.of("-cp", classpath,
                MediaRuntimePostgresqlMultimodalRestartWorker.class.getName(), mode,
                marker.toString(), identity.tenantId(), identity.parentJobId(),
                identity.childJobId(), identity.parentRequestId()));
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment().putAll(environment);
        builder.redirectErrorStream(true);
        builder.redirectOutput(log.toFile());
        return builder.start();
    }

    private static void awaitMarker(Process process, Path marker, String expected, Path log) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            if (Files.exists(marker) && Files.readString(marker, StandardCharsets.UTF_8).contains(expected)) return;
            if (!process.isAlive()) {
                throw new AssertionError("worker exited before " + expected + ": " + logText(log));
            }
            Thread.sleep(25);
        }
        throw new AssertionError("timed out waiting for " + expected + ": " + logText(log));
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
        Map<String, String> environment = new HashMap<>();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        environment.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        environment.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        environment.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_MM_RUNTIME_DB_PASSWORD");
        environment.put("MEDIA_MM_RUNTIME_DB_PASSWORD", POSTGRES.getPassword());
        environment.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        environment.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        environment.put("MEDIA_S3_BUCKET", bucket);
        environment.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpointOverride(S3).toString());
        environment.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_MM_RUNTIME_S3_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_MM_RUNTIME_S3_SECRET");
        environment.put("MEDIA_MM_RUNTIME_S3_ACCESS", LOCALSTACK.getAccessKey());
        environment.put("MEDIA_MM_RUNTIME_S3_SECRET", LOCALSTACK.getSecretKey());
        return environment;
    }

    private static String logText(Path log) throws Exception {
        return Files.exists(log) ? Files.readString(log, StandardCharsets.UTF_8) : "<no child output>";
    }
}
