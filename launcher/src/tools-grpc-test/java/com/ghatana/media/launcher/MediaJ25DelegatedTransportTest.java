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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** The actual mTLS Tools transport over the durable canonical Media runtime. Child providers are fixtures. */
@Testcontainers(disabledWithoutDocker = true)
class MediaJ25DelegatedTransportTest {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test void delegatedCrossModalUsesCanonicalJobsAndRevocableGrant(@TempDir Path root) throws Exception {
        String bucket = "media-j25-" + UUID.randomUUID().toString().replace("-", "");
        try (S3Client client = S3Client.builder().endpointOverride(LOCALSTACK.getEndpointOverride(S3))
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
        try (var proxy = new LocalTlsS3Proxy(root, LOCALSTACK.getEndpointOverride(S3))) {
            String classpath = System.getProperty("media.child.classpath", "");
            assertThat(classpath).isNotBlank();
            Path log = root.resolve("worker.log");
            var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Djavax.net.ssl.trustStore=" + proxy.trustStore(), "-Djavax.net.ssl.trustStoreType=PKCS12",
                    "-Djavax.net.ssl.trustStorePassword=" + LocalTlsS3Proxy.PASSWORD, "-cp", classpath,
                    MediaJ25DelegatedTransportWorker.class.getName(), root.toString());
            var env = builder.environment();
            env.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
            env.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
            env.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
            env.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_J25_DB_PASSWORD");
            env.put("MEDIA_J25_DB_PASSWORD", POSTGRES.getPassword());
            env.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
            env.put("MEDIA_POSTGRES_POOL_SIZE", "4");
            env.put("MEDIA_S3_BUCKET", bucket);
            env.put("MEDIA_S3_ENDPOINT", proxy.endpoint());
            env.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
            env.put("MEDIA_S3_PATH_STYLE", "true");
            env.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
            env.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_J25_S3_ACCESS");
            env.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_J25_S3_SECRET");
            env.put("MEDIA_J25_S3_ACCESS", LOCALSTACK.getAccessKey());
            env.put("MEDIA_J25_S3_SECRET", LOCALSTACK.getSecretKey());
            Process worker = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                assertThat(worker.waitFor(120, TimeUnit.SECONDS)).as("worker finished").isTrue();
                assertThat(worker.exitValue()).as("worker output: %s", Files.readString(log)).isZero();
                assertThat(Files.readString(root.resolve("j25-transport-passed"))).isEqualTo("CANONICAL_TRANSPORT_READBACK");
            } finally {
                if (worker.isAlive()) worker.destroyForcibly().waitFor(15, TimeUnit.SECONDS);
            }
        }
    }
}
