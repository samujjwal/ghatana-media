package com.ghatana.media.provider.aws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.FileNarrationSource;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.Approval;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.Store;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalReader.DispatchBinding;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

/** PostgreSQL persistence and exact current readback for DEV_ONLY FILE narration approvals. */
@Testcontainers(disabledWithoutDocker = true)
class PostgresqlMediaRecorderFileNarrationApprovalStoreTest {
    @Container private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void approvalReadbackIsExactDurableRevocableAndAppendOnly() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "narration-" + suffix.substring(0, 18);
        try (S3Client client = s3()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
        Map<String, String> environment = environment(bucket, suffix);
        Instant now = Instant.now();
        var actor = new AuthenticatedPrincipal("narration-tenant", "narration-issuer", now,
                AssuranceSource.DEV_ISSUED);
        MediaArtifact script = artifact("script", "av1_script_v1", "a".repeat(64), "application/json", now);
        MediaArtifact audio = artifact("audio", "av1_audio_v1", "b".repeat(64), "audio/wav", now);
        var source = new FileNarrationSource("narration", MediaArtifactVersionReference.from(script), "en-US",
                "av1_purpose", audio.sha256(), "av1_approval", "av1_voice_rights", "av1_time_map");
        var clip = new Clip("clip", "scene", "track", new SourceVersion(audio.artifactId(), audio.versionId()),
                new RationalTime(0, 1, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(1, 1, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(0, 1, 1, Clock.STORY), new RationalTime(1, 1, 1, Clock.STORY),
                null, null, source);
        var approval = new Approval(actor.tenantId(), "av1_approval", "workspace", "project", "revision",
                "timeline-v1", "clip", "narration", script.artifactId(), script.versionId(), script.sha256(),
                audio.artifactId(), audio.versionId(), audio.sha256(), "en-US", "av1_purpose",
                "av1_voice_rights", "av1_time_map", actor.principalId(), now, now.plusSeconds(300));
        var factory = new PostgresqlDevFileNarrationApprovalStoreFactory();

        try (Store first = factory.createDevOnly(environment)) {
            first.append(approval);
            assertThat(first.find(actor.tenantId(), approval.performanceApprovalRef())).isPresent();
            var reader = (PostgresqlMediaRecorderFileNarrationApprovalStore) first;
            assertThat(reader.permits(actor, "workspace", "project", "revision", "timeline-v1", "av1_purpose",
                    clip, script, audio, now.plusSeconds(1))).isTrue();
            assertThat(reader.permits(actor, "other-workspace", "project", "revision", "timeline-v1", "av1_purpose",
                    clip, script, audio, now.plusSeconds(1))).isFalse();
            var binding = new DispatchBinding(actor, "workspace", "project", "revision", "timeline-v1",
                    "av1_purpose", clip, script, audio, now.plusSeconds(1));
            java.util.concurrent.atomic.AtomicBoolean finalRightsCheck = new java.util.concurrent.atomic.AtomicBoolean();
            java.util.concurrent.atomic.AtomicBoolean launchedAfterRightsDenial = new java.util.concurrent.atomic.AtomicBoolean();
            assertThatThrownBy(() -> reader.startWithPermit(List.of(binding), () -> {
                finalRightsCheck.set(true);
                return false;
            }, () -> {
                launchedAfterRightsDenial.set(true);
                return new ProcessBuilder("/bin/true").start();
            })).isInstanceOf(SecurityException.class);
            assertThat(finalRightsCheck).isTrue();
            assertThat(launchedAfterRightsDenial).isFalse();

            Instant expiresAt = Instant.now().plusSeconds(3);
            var expiringSource = new FileNarrationSource("narration", MediaArtifactVersionReference.from(script),
                    "en-US", "av1_purpose", audio.sha256(), "av1_expiring_approval", "av1_voice_rights",
                    "av1_time_map");
            var expiringClip = new Clip("clip", "scene", "track",
                    new SourceVersion(audio.artifactId(), audio.versionId()),
                    new RationalTime(0, 1, 1, Clock.SOURCE_PRESENTATION),
                    new RationalTime(1, 1, 1, Clock.SOURCE_PRESENTATION),
                    new RationalTime(0, 1, 1, Clock.STORY), new RationalTime(1, 1, 1, Clock.STORY),
                    null, null, expiringSource);
            var expiringApproval = new Approval(actor.tenantId(), "av1_expiring_approval", "workspace", "project",
                    "revision", "timeline-v1", "clip", "narration", script.artifactId(), script.versionId(),
                    script.sha256(), audio.artifactId(), audio.versionId(), audio.sha256(), "en-US", "av1_purpose",
                    "av1_voice_rights", "av1_time_map", actor.principalId(), Instant.now().minusSeconds(1), expiresAt);
            first.append(expiringApproval);
            var expiryBinding = new DispatchBinding(actor, "workspace", "project", "revision", "timeline-v1",
                    "av1_purpose", expiringClip, script, audio, Instant.now());
            CountDownLatch finalCheckEntered = new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicBoolean launchedAfterExpiry = new java.util.concurrent.atomic.AtomicBoolean();
            java.util.concurrent.atomic.AtomicReference<Process> expiryProcess = new java.util.concurrent.atomic.AtomicReference<>();
            try (var executor = Executors.newSingleThreadExecutor()) {
                var dispatch = executor.submit(() -> reader.startWithPermit(List.of(expiryBinding), () -> {
                    finalCheckEntered.countDown();
                    while (Instant.now().isBefore(expiresAt)) {
                        try { Thread.sleep(10); }
                        catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            return false;
                        }
                    }
                    return true;
                }, () -> {
                    launchedAfterExpiry.set(true);
                    Process process = new ProcessBuilder("/bin/sleep", "10").start();
                    expiryProcess.set(process);
                    return process;
                }));
                assertThat(finalCheckEntered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> dispatch.get(5, TimeUnit.SECONDS))
                        .isInstanceOf(java.util.concurrent.ExecutionException.class)
                        .hasCauseInstanceOf(SecurityException.class);
                assertThat(launchedAfterExpiry).isFalse();
                Process unexpected = expiryProcess.get();
                if (unexpected != null) unexpected.destroyForcibly();
            }
            assertThatThrownBy(() -> first.revoke(actor.tenantId(), approval.performanceApprovalRef(),
                    "different-issuer", now.plusSeconds(2), "withdrawn"))
                    .isInstanceOf(SecurityException.class);
        }

        try (Store restarted = factory.createDevOnly(environment)) {
            assertThat(restarted.find(actor.tenantId(), approval.performanceApprovalRef())).isPresent();
            var reader = (PostgresqlMediaRecorderFileNarrationApprovalStore) restarted;
            var binding = new DispatchBinding(actor, "workspace", "project", "revision", "timeline-v1",
                    "av1_purpose", clip, script, audio, now.plusSeconds(4));
            CountDownLatch processStarted = new CountDownLatch(1);
            CountDownLatch releaseStart = new CountDownLatch(1);
            try (var executor = Executors.newFixedThreadPool(2)) {
                var started = executor.submit(() -> reader.startWithPermit(List.of(binding), () -> true, () -> {
                    Process process = new ProcessBuilder("/bin/sleep", "10").start();
                    processStarted.countDown();
                    try {
                        if (!releaseStart.await(5, TimeUnit.SECONDS)) throw new java.io.IOException("test permit wait timed out");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new java.io.IOException("test permit wait interrupted", interrupted);
                    }
                    return process;
                }));
                assertThat(processStarted.await(5, TimeUnit.SECONDS)).isTrue();
                var revoke = executor.submit(() -> restarted.revoke(actor.tenantId(), approval.performanceApprovalRef(),
                        actor.principalId(), now.plusSeconds(5), "owner withdrew performance approval"));
                assertThatThrownBy(() -> revoke.get(200, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                releaseStart.countDown();
                Process dispatched = started.get(5, TimeUnit.SECONDS);
                assertThat(dispatched).isNotNull();
                dispatched.destroyForcibly();
                var revoked = revoke.get(5, TimeUnit.SECONDS);
                assertThat(revoked.revokedByPrincipalId()).isEqualTo(actor.principalId());
            }
        }
        try (Store reopened = factory.createDevOnly(environment)) {
            var record = reopened.find(actor.tenantId(), approval.performanceApprovalRef()).orElseThrow();
            assertThat(record.revocation().reason()).isEqualTo("owner withdrew performance approval");
            var reader = (PostgresqlMediaRecorderFileNarrationApprovalStore) reopened;
            assertThat(reader.permits(actor, "workspace",
                    "project", "revision", "timeline-v1", "av1_purpose", clip, script, audio,
                    now.plusSeconds(4))).isFalse();
            var binding = new DispatchBinding(actor, "workspace", "project", "revision", "timeline-v1",
                    "av1_purpose", clip, script, audio, now.plusSeconds(6));
            java.util.concurrent.atomic.AtomicBoolean launched = new java.util.concurrent.atomic.AtomicBoolean();
            assertThatThrownBy(() -> reader.startWithPermit(List.of(binding), () -> true, () -> {
                launched.set(true);
                return new ProcessBuilder("/bin/true").start();
            })).isInstanceOf(SecurityException.class);
            assertThat(launched).isFalse();
        }

        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
             var update = connection.prepareStatement("""
                     UPDATE media_recorder_file_narration_approvals SET expires_at=CURRENT_TIMESTAMP
                     WHERE tenant_id=? AND performance_approval_ref=?
                     """)) {
            update.setString(1, approval.tenantId());
            update.setString(2, approval.performanceApprovalRef());
            assertThatThrownBy(update::executeUpdate).hasMessageContaining("append-only");
        }
    }

    private static MediaArtifact artifact(String id, String version, String digest, String contentType, Instant now) {
        return new MediaArtifact("narration-tenant", "narration-issuer", id, version, id + ".bin", contentType,
                64, digest, "object-" + id, "INTERNAL", now, now.plusSeconds(600), Map.of());
    }

    private static Map<String, String> environment(String bucket, String suffix) {
        Map<String, String> environment = new HashMap<>();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        environment.put("MEDIA_DEV_IDENTITY_ENABLED", "true");
        environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
        environment.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        environment.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        environment.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_NARRATION_TEST_DB_PASSWORD");
        environment.put("MEDIA_NARRATION_TEST_DB_PASSWORD", POSTGRES.getPassword());
        environment.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        environment.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        environment.put("MEDIA_S3_BUCKET", bucket);
        environment.put("MEDIA_S3_PREFIX", "narration/" + suffix);
        environment.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpointOverride(S3).toString());
        environment.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_NARRATION_TEST_S3_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_NARRATION_TEST_S3_SECRET");
        environment.put("MEDIA_NARRATION_TEST_S3_ACCESS", LOCALSTACK.getAccessKey());
        environment.put("MEDIA_NARRATION_TEST_S3_SECRET", LOCALSTACK.getSecretKey());
        return environment;
    }

    private static S3Client s3() {
        return S3Client.builder().endpointOverride(LOCALSTACK.getEndpointOverride(S3))
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build();
    }
}
