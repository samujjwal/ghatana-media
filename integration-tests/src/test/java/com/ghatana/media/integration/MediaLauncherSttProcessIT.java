package com.ghatana.media.integration;

import com.ghatana.media.provider.aws.PostgresqlMediaConsentAdministration;
import com.ghatana.media.provider.aws.PostgresqlMediaSourceRightsAdministration;
import com.ghatana.media.provider.aws.TestAwsStateInstall;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import org.junit.jupiter.api.Tag;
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
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import static com.ghatana.media.integration.MediaLauncherProcessFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** MediaLauncher process restart HTTP path with isolated, synthetic-only test providers. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaLauncherSttProcessIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    @org.junit.jupiter.api.io.TempDir
    Path fixtureDirectory;
    private MediaDevIssuerHeadlessAuthFixture auth;
    private String principal;
    private String fixtureToken;
    private String timelineSchema;
    private MediaTestS3TlsProxy s3TlsProxy;

    @org.junit.jupiter.api.BeforeEach
    void installIdentity() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        timelineSchema = "media_dev_" + run;
        try (var connection = java.sql.DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA \"" + timelineSchema + "\"");
        }
        auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, fixtureDirectory.resolve("shared-auth"),
                run, TENANT, "launcher-stt-fixture");
        principal = auth.principal();
        fixtureToken = auth.token(List.of("media:artifact:create", "media:artifact:write", "media:artifact:read",
                "media:job:create", "media:job:read", "media:job:cancel", "media:provider:read", "media:caption-version:write",
                "media:project:dev:read", "media:project:dev:write"), 840);
        s3TlsProxy = new MediaTestS3TlsProxy(fixtureDirectory, LOCALSTACK.getEndpointOverride(S3), auth);
    }

    @org.junit.jupiter.api.AfterEach
    void closeIdentity() throws Exception {
        try {
            if (s3TlsProxy != null) s3TlsProxy.close();
        } finally {
            try {
                if (auth != null) auth.close();
            } finally {
                if (timelineSchema != null) {
                    try (var connection = java.sql.DriverManager.getConnection(
                            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                         var statement = connection.createStatement()) {
                        statement.execute("DROP SCHEMA IF EXISTS \"" + timelineSchema + "\" CASCADE");
                    }
                }
            }
        }
    }

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void revokedSttSourceIsDeniedWithoutJobOrTranscriptAndSurvivesRestart() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-launcher-stt-" + run;
        Process launcher = null;
        Path serviceRoot = null;
        Path log = null;
        String environmentClasspath = null;
        String objectReference = "";
        try {
            try (S3Client s3 = s3()) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            int port;
            try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
            Map<String, String> env = environment(bucket, port);
            serviceRoot = Files.createTempDirectory("media-launcher-test-services-");
            log = Files.createTempFile("media-launcher-stt-process-", ".log");
            String baseClasspath = System.getProperty("media.child.classpath", "");
            assertThat(baseClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            installChildServiceDescriptors(serviceRoot);
            installProcessPolicy(env, serviceRoot, null, null, null);
            environmentClasspath = serviceRoot + java.io.File.pathSeparator + baseClasspath;
            launcher = startLauncher(environmentClasspath, env, log);
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, fixtureToken);

            byte[] audio = syntheticWav((short) 1);
            String sha = sha256(audio);
            String metadata = "\"sourceClockId\":\"fixture-clock\","
                    + "\"sourceClockMappingEvidenceRef\":\"fixture-clock-evidence\","
                    + "\"sourceClockTicksPerSecond\":16000,\"sourceDurationTicks\":16000";
            String uploadBody = """
                    {"tenantId":"%s","principalId":"%s","fileName":"synthetic.wav",
                     "contentType":"audio/wav","expectedSizeBytes":%d,"expectedSha256":"%s",
                     "classification":"CONFIDENTIAL","retention":"P30D","metadata":{%s}}
                    """.formatted(TENANT, principal, audio.length, sha, metadata);
            HttpResponse<String> begin = send(port, TENANT, "POST", "/api/v1/artifacts/uploads",
                    uploadBody, "application/json", "launcher-fixture-upload-" + run);
            assertThat(begin.statusCode()).as("begin upload HTTP status").isEqualTo(201);
            JsonNode begun = JSON.readTree(begin.body());
            String uploadId = begun.path("uploadId").asText();
            assertThat(uploadId).isNotBlank();
            assertThat(sendBytes(port, TENANT, "PUT", "/api/v1/artifacts/uploads/" + uploadId + "/chunks/0",
                    audio).statusCode()).isEqualTo(200);
            HttpResponse<String> completed = send(port, TENANT, "POST",
                    "/api/v1/artifacts/uploads/" + uploadId + "/complete", "", "application/json", null);
            assertThat(completed.statusCode()).as(completed.body()).isEqualTo(201);
            JsonNode artifact = JSON.readTree(completed.body());
            String artifactId = artifact.path("artifactId").asText();
            objectReference = artifact.path("objectReference").asText();
            assertThat(artifactId).isNotBlank();
            assertThat(objectReference).startsWith("s3://" + bucket + "/");
            String key = URI.create(objectReference).getPath().substring(1);

            stopLauncher(launcher);
            launcher = null;

            String versionId = readOwnedArtifactVersion(artifactId, sha);
            String consentId = registerSyntheticRightsAndRevoke(env, artifactId, versionId, sha, run);
            env.put("MEDIA_FIXTURE_ARTIFACT_ID", artifactId);
            env.put("MEDIA_FIXTURE_SOURCE_VERSION", "sha256:" + sha);
            installProcessPolicy(env, serviceRoot, artifactId, versionId, sha);
            launcher = startLauncher(environmentClasspath, env, log);
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, fixtureToken);
            HttpResponse<String> providers = send(port, TENANT, "GET", "/api/v1/providers",
                    "", "application/json", null);
            assertThat(providers.statusCode()).isEqualTo(200);
            assertThat(providers.body()).contains(PROVIDER_ID);
            EffectCounts before = effectCounts(env);
            String jobBody = """
                    {"requestId":"launcher-stt-%s","tenantId":"%s","principalId":"%s",
                     "correlationId":"launcher-corr-%s","artifactId":"%s","expectedArtifactVersion":"sha256:%s",
                     "jobType":"SPEECH_TO_TEXT","providerHint":"%s",
                     "parameters":{"profileId":"%s","profileVersion":"v1","profileConfigurationDigest":"%s",
                       "languageIntent":{"mode":"EXPLICIT","languageTag":"en-US"}},
                     "governanceContext":{"consentId":"%s","purpose":"transcription",
                       "classification":"CONFIDENTIAL","residency":"local","allowedRegions":["local"],
                       "externalProcessingAllowed":false,"retentionPolicy":"short-lived-media",
                       "providerRetentionAllowed":false,"biometricProcessingAllowed":false,
                       "biometricProcessingBasis":"","biometricSensitivity":"NONE","automationRisk":"ASSISTIVE"}}
                    """.formatted(run, TENANT, principal, run, artifactId, sha, PROVIDER_ID,
                    PROFILE_ID, PROFILE_DIGEST, consentId);
            HttpResponse<String> accepted = send(port, TENANT, "POST", "/api/v1/jobs", jobBody,
                    "application/json", null);
            assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(422);
            assertThat(JSON.readTree(accepted.body()).path("error").path("code").asText())
                    .isEqualTo("MEDIA_CAPABILITY_NOT_ADMITTED");
            EffectCounts afterDenied = effectCounts(env);
            assertThat(afterDenied.jobs()).isEqualTo(before.jobs());
            assertThat(afterDenied.attempts()).isEqualTo(before.attempts());
            assertThat(afterDenied.transcripts()).isEqualTo(before.transcripts());
            assertThat(afterDenied.lifecycleOutbox()).isEqualTo(before.lifecycleOutbox());
            assertThat(afterDenied.sourceRightsDecisions()).isEqualTo(before.sourceRightsDecisions());

            String captionBody = """
                    {"requestId":"revoked-caption-%s","sourceArtifactId":"%s",
                     "sourceArtifactVersionId":"%s","parentVersionKind":"TRANSCRIPT_VERSION",
                     "parentVersionId":"missing-transcript-version","sourceClockId":"fixture-clock",
                     "ticksPerSecond":16000,"sourceDurationTicks":16000,
                     "languageDisposition":"DECLARED_BY_USER","languageTag":"en-US",
                     "captionSegments":[{"segmentId":"seg-1","text":"fixture","startTick":0,
                       "endTick":1,"origin":"USER_EDITED"}],"purpose":"revoked-source negative test"}
                    """.formatted(run, artifactId, versionId);
            HttpResponse<String> captionDenied = send(port, TENANT, "POST", "/api/v1/caption-versions",
                    captionBody, "application/json", null);
            assertThat(captionDenied.statusCode()).as(captionDenied.body()).isEqualTo(403);
            assertThat(JSON.readTree(captionDenied.body()).path("error").path("code").asText())
                    .isEqualTo("VERSION_REGISTRATION_NOT_ALLOWED");
            EffectCounts afterCaptionDenied = effectCounts(env);
            assertThat(afterCaptionDenied.jobs()).isEqualTo(afterDenied.jobs());
            assertThat(afterCaptionDenied.attempts()).isEqualTo(afterDenied.attempts());
            assertThat(afterCaptionDenied.transcripts()).isEqualTo(afterDenied.transcripts());
            assertThat(afterCaptionDenied.captions()).isEqualTo(afterDenied.captions());
            assertThat(afterCaptionDenied.lifecycleOutbox()).isEqualTo(afterDenied.lifecycleOutbox());
            assertThat(afterCaptionDenied.sourceRightsDecisions()).isEqualTo(afterDenied.sourceRightsDecisions());

            stopLauncher(launcher);
            launcher = null;

            launcher = startLauncher(environmentClasspath, env, log);
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, fixtureToken);
            HttpResponse<String> readback = send(port, TENANT, "GET", "/api/v1/artifacts/" + artifactId,
                    "", "application/json", null);
            assertThat(readback.statusCode()).as(readback.body()).isEqualTo(200);
            assertThat(JSON.readTree(readback.body()).path("sha256").asText()).isEqualTo(sha);
            assertThat(JSON.readTree(readback.body()).path("objectReference").asText())
                    .isEqualTo(objectReference);
            EffectCounts afterRestart = effectCounts(env);
            assertThat(afterRestart).isEqualTo(afterCaptionDenied);
            stopLauncher(launcher);
            launcher = null;

            try (S3Client s3 = s3()) {
                assertThat(s3.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(key).build())
                        .asByteArray()).containsExactly(audio);
            }
        } finally {
            try {
                if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            } finally {
                try {
                    if (log != null) Files.deleteIfExists(log);
                } finally {
                    try {
                        deleteBucket(bucket);
                    } finally {
                        if (serviceRoot != null && Files.exists(serviceRoot)) {
                            try (var paths = Files.walk(serviceRoot)) {
                                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                                });
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    void dispatchedJobBecomesUnknownAfterHardProcessRestartWithoutRedispatch() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-launcher-job-recovery-" + run;
        Process launcher = null;
        Path serviceRoot = null;
        Path log = null;
        Path dispatchMarker = null;
        Path fallbackMarker = null;
        String environmentClasspath = null;
        try {
            try (S3Client s3 = s3()) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            int port;
            try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
            Map<String, String> env = environment(bucket, port);
            env.put("MEDIA_JOB_TIMEOUT_MS", "5000");
            serviceRoot = Files.createTempDirectory("media-launcher-job-recovery-services-");
            installProcessPolicy(env, serviceRoot, null, null, null);
            dispatchMarker = Files.createTempFile("media-launcher-provider-dispatch-", ".log");
            Files.deleteIfExists(dispatchMarker);
            env.put("MEDIA_FIXTURE_PROVIDER_DISPATCH_MARKER", dispatchMarker.toString());
            fallbackMarker = Files.createTempFile("media-launcher-fallback-dispatch-", ".log");
            Files.deleteIfExists(fallbackMarker);
            env.put("MEDIA_FIXTURE_FALLBACK_PROVIDER_MARKER", fallbackMarker.toString());
            log = Files.createTempFile("media-launcher-job-recovery-", ".log");
            String baseClasspath = System.getProperty("media.child.classpath", "");
            assertThat(baseClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            installChildServiceDescriptors(serviceRoot, MediaLauncherProcessFixtures.BlockingTranscode.class,
                    MediaLauncherProcessFixtures.AvailableFallbackTranscode.class);
            environmentClasspath = serviceRoot + java.io.File.pathSeparator + baseClasspath;
            String token = fixtureToken;

            launcher = startLauncher(environmentClasspath, env, log);
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, fixtureToken);

            byte[] audio = syntheticWav((short) 2);
            String sha = sha256(audio);
            String metadata = "\"sourceClockId\":\"fixture-clock\","
                    + "\"sourceClockMappingEvidenceRef\":\"fixture-clock-evidence\","
                    + "\"sourceClockTicksPerSecond\":16000,\"sourceDurationTicks\":16000";
            String uploadBody = """
                    {"tenantId":"%s","principalId":"%s","fileName":"synthetic.wav",
                     "contentType":"audio/wav","expectedSizeBytes":%d,"expectedSha256":"%s",
                     "classification":"CONFIDENTIAL","retention":"P30D","metadata":{%s}}
                    """.formatted(TENANT, principal, audio.length, sha, metadata);
            HttpResponse<String> begin = sendAuthenticated(port, TENANT, token, "POST",
                    "/api/v1/artifacts/uploads", uploadBody, "application/json",
                    "launcher-recovery-upload-" + run);
            assertThat(begin.statusCode()).as("begin upload HTTP status").isEqualTo(201);
            JsonNode begun = JSON.readTree(begin.body());
            String uploadId = begun.path("uploadId").asText();
            assertThat(uploadId).isNotBlank();
            assertThat(sendAuthenticatedBytes(port, TENANT, token, "PUT",
                    "/api/v1/artifacts/uploads/" + uploadId + "/chunks/0", audio).statusCode()).isEqualTo(200);
            HttpResponse<String> completed = sendAuthenticated(port, TENANT, token, "POST",
                    "/api/v1/artifacts/uploads/" + uploadId + "/complete", "", "application/json", null);
            assertThat(completed.statusCode()).as(completed.body()).isEqualTo(201);
            JsonNode artifact = JSON.readTree(completed.body());
            String artifactId = artifact.path("artifactId").asText();
            assertThat(artifactId).isNotBlank();

            stopLauncher(launcher);
            launcher = null;

            String versionId = readOwnedArtifactVersion(artifactId, sha);
            registerSyntheticRights(env, artifactId, versionId, sha, run);
            installProcessPolicy(env, serviceRoot, artifactId, versionId, sha);
            launcher = startLauncher(environmentClasspath, env, log);
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, fixtureToken);
            HttpResponse<String> providers = send(port, TENANT, "GET",
                    "/api/v1/providers", "", "application/json", null);
            assertThat(providers.statusCode()).as(providers.body()).isEqualTo(200);
            assertThat(providers.body()).contains(FALLBACK_PROVIDER_ID);
            String requestId = "launcher-recovery-" + run;
            String sourceVersion = "sha256:" + sha;
            String jobBody = """
                    {"requestId":"%s","tenantId":"%s","principalId":"%s",
                     "correlationId":"launcher-recovery-corr-%s","artifactId":"%s",
                     "expectedArtifactVersion":"sha256:%s","jobType":"SPEECH_TO_TEXT",
                     "providerHint":"%s","parameters":{"profileId":"launcher-synthetic-profile",
                       "profileVersion":"v1","profileConfigurationDigest":"%s",
                       "languageIntent":{"mode":"EXPLICIT","languageTag":"en-US"}},
                     "governanceContext":{"consentId":"","purpose":"transcription",
                       "classification":"CONFIDENTIAL","residency":"local","allowedRegions":["local"],
                       "externalProcessingAllowed":false,"retentionPolicy":"short-lived-media",
                       "providerRetentionAllowed":false,"biometricProcessingAllowed":false,
                       "biometricProcessingBasis":"","biometricSensitivity":"NONE","automationRisk":"ASSISTIVE"}}
                    """.formatted(requestId, TENANT, principal, run, artifactId, sha,
                    MediaLauncherProcessFixtures.BLOCKING_PROVIDER_ID, PROFILE_DIGEST);
            HttpResponse<String> accepted = sendAuthenticated(port, TENANT, token, "POST",
                    "/api/v1/jobs", jobBody, "application/json", null);
            assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
            JsonNode acceptedJob = JSON.readTree(accepted.body());
            String jobId = acceptedJob.path("jobId").asText();
            assertThat(jobId).isNotBlank();
            assertThat(acceptedJob.path("requestId").asText()).isEqualTo(requestId);
            assertThat(acceptedJob.path("artifactId").asText()).isEqualTo(artifactId);
            assertThat(acceptedJob.path("expectedArtifactVersion").asText()).isEqualTo(sourceVersion);

            awaitDispatchMarker(launcher, dispatchMarker);
            JsonNode running = JSON.readTree(sendAuthenticated(port, TENANT, token, "GET",
                    "/api/v1/jobs/" + jobId, "", "application/json", null).body());
            assertThat(running.path("status").asText()).isEqualTo("RUNNING");
            assertThat(attemptCount(TENANT, jobId)).isEqualTo(1);
            assertThat(attemptState(TENANT, jobId)).isEqualTo("DISPATCH_INTENDED");

            // This intentionally hard-kills the process while the test-only provider has no
            // final result. Its marker proves dispatch entry only and is not an effect receipt.
            launcher.destroyForcibly();
            assertThat(launcher.waitFor(15, TimeUnit.SECONDS)).isTrue();
            launcher = null;

            // A replacement process must not steal the crashed worker's still-current lease.
            // It reads the same durable RUNNING job and dispatch attempt without replaying it.
            launcher = startLauncher(environmentClasspath, env, log);
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, fixtureToken);
            HttpResponse<String> leaseProtectedRead = sendAuthenticated(port, TENANT, token, "GET",
                    "/api/v1/jobs/" + jobId, "", "application/json", null);
            assertThat(leaseProtectedRead.statusCode()).as(leaseProtectedRead.body()).isEqualTo(200);
            JsonNode leaseProtected = JSON.readTree(leaseProtectedRead.body());
            assertThat(leaseProtected.path("jobId").asText()).isEqualTo(jobId);
            assertThat(leaseProtected.path("requestId").asText()).isEqualTo(requestId);
            assertThat(leaseProtected.path("artifactId").asText()).isEqualTo(artifactId);
            assertThat(leaseProtected.path("expectedArtifactVersion").asText()).isEqualTo(sourceVersion);
            assertThat(leaseProtected.path("status").asText()).isEqualTo("RUNNING");
            assertThat(attemptCount(TENANT, jobId)).isEqualTo(1);
            assertThat(attemptState(TENANT, jobId)).isEqualTo("DISPATCH_INTENDED");
            launcher.destroyForcibly();
            assertThat(launcher.waitFor(15, TimeUnit.SECONDS)).isTrue();
            launcher = null;

            // The test uses a short but valid job budget so the durable lease reaches its
            // natural expiry quickly. A fresh process then performs the normal recovery pass.
            awaitLeaseExpiry(TENANT, jobId);
            launcher = startLauncher(environmentClasspath, env, log);
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, fixtureToken);
            HttpResponse<String> recoveredRead = sendAuthenticated(port, TENANT, token, "GET",
                    "/api/v1/jobs/" + jobId, "", "application/json", null);
            assertThat(recoveredRead.statusCode()).as(recoveredRead.body()).isEqualTo(200);
            JsonNode recovered = JSON.readTree(recoveredRead.body());
            assertThat(recovered.path("jobId").asText()).isEqualTo(jobId);
            assertThat(recovered.path("requestId").asText()).isEqualTo(requestId);
            assertThat(recovered.path("artifactId").asText()).isEqualTo(artifactId);
            assertThat(recovered.path("expectedArtifactVersion").asText()).isEqualTo(sourceVersion);
            assertThat(recovered.path("status").asText()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(recovered.path("logicalStatus").asText()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(recovered.path("failureCode").asText()).isEqualTo("PROCESSING_OUTCOME_UNKNOWN");
            assertThat(attemptCount(TENANT, jobId)).isEqualTo(1);
            assertThat(attemptState(TENANT, jobId)).isEqualTo("OUTCOME_UNKNOWN");

            // An UNKNOWN result without an intervening reconciliation must remain
            // UNKNOWN across another process boundary; startup is not provider truth
            // and must not turn the existing attempt into a redispatch opportunity.
            launcher.destroyForcibly();
            assertThat(launcher.waitFor(15, TimeUnit.SECONDS)).isTrue();
            launcher = startLauncher(environmentClasspath, env, log);
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, fixtureToken);
            HttpResponse<String> unknownAfterRestart = sendAuthenticated(port, TENANT, token, "GET",
                    "/api/v1/jobs/" + jobId, "", "application/json", null);
            assertThat(unknownAfterRestart.statusCode()).as(unknownAfterRestart.body()).isEqualTo(200);
            JsonNode stillUnknownWithoutReconciliation = JSON.readTree(unknownAfterRestart.body());
            assertThat(stillUnknownWithoutReconciliation.path("jobId").asText()).isEqualTo(jobId);
            assertThat(stillUnknownWithoutReconciliation.path("status").asText()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(stillUnknownWithoutReconciliation.path("failureCode").asText())
                    .isEqualTo("PROCESSING_OUTCOME_UNKNOWN");
            assertThat(attemptCount(TENANT, jobId)).isEqualTo(1);
            assertThat(attemptState(TENANT, jobId)).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(Files.readAllLines(dispatchMarker)).containsExactly(requestId + ",1");
            assertThat(Files.exists(fallbackMarker)).isFalse();

            // Cancellation is terminally idempotent here: it cannot turn an ambiguous
            // provider outcome into CANCELLED or create a second dispatch attempt.
            String cancellationId = "launcher-cancel-" + run;
            String cancellation = JSON.writeValueAsString(Map.of(
                    "requestId", cancellationId, "expectedJobVersion",
                    stillUnknownWithoutReconciliation.path("version").longValue(), "reason", "USER_REQUEST"));
            HttpResponse<String> cancelUnknown = sendAuthenticated(port, TENANT, token, "POST",
                    "/api/v1/jobs/" + jobId + "/cancel", cancellation, "application/json", cancellationId);
            assertThat(cancelUnknown.statusCode()).as(cancelUnknown.body()).isEqualTo(200);
            JsonNode stillUnknown = JSON.readTree(cancelUnknown.body());
            assertThat(stillUnknown.path("jobId").asText()).isEqualTo(jobId);
            assertThat(stillUnknown.path("state").asText()).isEqualTo("ALREADY_TERMINAL");
            assertThat(stillUnknown.path("job").path("status").asText()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(stillUnknown.path("job").path("failureCode").asText())
                    .isEqualTo("PROCESSING_OUTCOME_UNKNOWN");
            assertThat(attemptCount(TENANT, jobId)).isEqualTo(1);
            assertThat(attemptState(TENANT, jobId)).isEqualTo("OUTCOME_UNKNOWN");

            // Exact command replay after restart remains the same unknown job and cannot
            // manufacture a second attempt or convert the fixture marker into provider truth.
            HttpResponse<String> replay = sendAuthenticated(port, TENANT, token, "POST",
                    "/api/v1/jobs", jobBody, "application/json", null);
            assertThat(replay.statusCode()).as(replay.body()).isEqualTo(202);
            JsonNode replayed = JSON.readTree(replay.body());
            assertThat(replayed.path("jobId").asText()).isEqualTo(jobId);
            assertThat(replayed.path("requestId").asText()).isEqualTo(requestId);
            assertThat(replayed.path("artifactId").asText()).isEqualTo(artifactId);
            assertThat(replayed.path("expectedArtifactVersion").asText()).isEqualTo(sourceVersion);
            assertThat(replayed.path("status").asText()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(attemptCount(TENANT, jobId)).isEqualTo(1);
            assertThat(Files.readAllLines(dispatchMarker)).containsExactly(requestId + ",1");

            // Reusing the durable request identity with a changed provider selection is a
            // conflict, not a retry or a new chance to dispatch after the ambiguous outcome.
            String changedReplayBody = jobBody.replace(
                    MediaLauncherProcessFixtures.BLOCKING_PROVIDER_ID,
                    MediaLauncherProcessFixtures.FALLBACK_PROVIDER_ID);
            HttpResponse<String> changedReplay = sendAuthenticated(port, TENANT, token, "POST",
                    "/api/v1/jobs", changedReplayBody, "application/json", null);
            assertThat(changedReplay.statusCode()).as(changedReplay.body()).isEqualTo(409);

            JsonNode stillUnknownAfterConflict = JSON.readTree(sendAuthenticated(port, TENANT, token, "GET",
                    "/api/v1/jobs/" + jobId, "", "application/json", null).body());
            assertThat(stillUnknownAfterConflict.path("status").asText()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(stillUnknownAfterConflict.path("failureCode").asText())
                    .isEqualTo("PROCESSING_OUTCOME_UNKNOWN");
            assertThat(attemptCount(TENANT, jobId)).isEqualTo(1);
            assertThat(attemptState(TENANT, jobId)).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(Files.readAllLines(dispatchMarker)).containsExactly(requestId + ",1");
            assertThat(Files.exists(fallbackMarker)).isFalse();

            // An ambiguous outcome remains unknown across another process boundary even
            // after cancellation was requested. Restarting must not interpret cancellation
            // as provider no-effect evidence or reopen dispatch for the same request.
            launcher.destroyForcibly();
            assertThat(launcher.waitFor(15, TimeUnit.SECONDS)).isTrue();
            launcher = startLauncher(environmentClasspath, env, log);
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, fixtureToken);
            HttpResponse<String> afterSecondRestart = sendAuthenticated(port, TENANT, token, "GET",
                    "/api/v1/jobs/" + jobId, "", "application/json", null);
            assertThat(afterSecondRestart.statusCode()).as(afterSecondRestart.body()).isEqualTo(200);
            JsonNode stillUnknownAfterSecondRestart = JSON.readTree(afterSecondRestart.body());
            assertThat(stillUnknownAfterSecondRestart.path("status").asText()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(stillUnknownAfterSecondRestart.path("failureCode").asText())
                    .isEqualTo("PROCESSING_OUTCOME_UNKNOWN");
            assertThat(attemptCount(TENANT, jobId)).isEqualTo(1);
            assertThat(attemptState(TENANT, jobId)).isEqualTo("OUTCOME_UNKNOWN");
            HttpResponse<String> replayAfterSecondRestart = sendAuthenticated(port, TENANT, token, "POST",
                    "/api/v1/jobs", jobBody, "application/json", null);
            assertThat(replayAfterSecondRestart.statusCode()).as(replayAfterSecondRestart.body()).isEqualTo(202);
            assertThat(JSON.readTree(replayAfterSecondRestart.body()).path("jobId").asText()).isEqualTo(jobId);
            assertThat(attemptCount(TENANT, jobId)).isEqualTo(1);
            assertThat(Files.readAllLines(dispatchMarker)).containsExactly(requestId + ",1");
            assertThat(Files.exists(fallbackMarker)).isFalse();
        } finally {
            try {
                if (launcher != null && launcher.isAlive()) launcher.destroyForcibly().waitFor(15, TimeUnit.SECONDS);
            } finally {
                try {
                    if (log != null) Files.deleteIfExists(log);
                    if (dispatchMarker != null) Files.deleteIfExists(dispatchMarker);
                    if (fallbackMarker != null) Files.deleteIfExists(fallbackMarker);
                } finally {
                    try {
                        deleteBucket(bucket);
                    } finally {
                        if (serviceRoot != null && Files.exists(serviceRoot)) {
                            try (var paths = Files.walk(serviceRoot)) {
                                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                                });
                            }
                        }
                    }
                }
            }
        }
    }

    private String readOwnedArtifactVersion(String artifactId, String sha) throws Exception {
        // The public artifact response deliberately omits the owner-issued version ID.
        try (var connection = java.sql.DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = connection.prepareStatement("SELECT version_id FROM media_artifacts "
                    + "WHERE tenant_id=? AND principal_id=? AND artifact_id=? AND sha256=?")) {
            query.setString(1, TENANT);
            query.setString(2, principal);
            query.setString(3, artifactId);
            query.setString(4, sha);
            try (var rows = query.executeQuery()) {
                assertThat(rows.next()).as("exact owned artifact version").isTrue();
                String version = rows.getString(1);
                assertThat(rows.next()).isFalse();
                return new com.ghatana.media.runtime.MediaArtifactVersionReference(artifactId, version).versionId();
            }
        }
    }

    /** Install an exact, isolated policy snapshot for the source used by this process test. */
    private void installProcessPolicy(Map<String, String> env, Path root, String artifactId,
            String versionId, String sha) throws Exception {
        List<Map<String, Object>> rules = new java.util.ArrayList<>();
        if (artifactId == null) {
            rules.add(Map.of("id", "bootstrap-deny", "name", "Bootstrap deny", "priority", 1,
                    "applicableActionClasses", List.of("CALL_EXTERNAL"),
                    "applicableCriticalities", List.of("HIGH"), "tenantScopes", List.of(TENANT),
                    "decision", "DENY", "conditions", Map.of(), "enabled", true));
        } else {
            for (String provider : List.of(PROVIDER_ID, MediaLauncherProcessFixtures.BLOCKING_PROVIDER_ID,
                    MediaLauncherProcessFixtures.FALLBACK_PROVIDER_ID)) {
                String providerVersion = provider.equals(MediaLauncherProcessFixtures.FALLBACK_PROVIDER_ID)
                        ? "fixture-fallback-v1" : "fixture-v1";
                rules.add(Map.of("id", "source-" + provider, "name", "Exact source " + provider, "priority", 1,
                        "applicableActionClasses", List.of("CALL_EXTERNAL"),
                        "applicableCriticalities", List.of("HIGH"), "tenantScopes", List.of(TENANT),
                        "decision", "ALLOW", "conditions", Map.ofEntries(
                                Map.entry("actorPrincipalId", principal),
                                Map.entry("operation", "SPEECH_TO_TEXT"),
                                Map.entry("policyTargetType", "MEDIA_SOURCE_ARTIFACT"),
                                Map.entry("policyTargetId", artifactId),
                                Map.entry("sourceVersion", versionId),
                                Map.entry("sourceSha256", sha),
                                Map.entry("purpose", "transcription"),
                                Map.entry("processingRegion", "local"),
                                Map.entry("providerRetention", "NONE"),
                                Map.entry("providerId", provider),
                                Map.entry("providerVersion", providerVersion),
                                Map.entry("processingBoundary", "LOCAL"),
                                Map.entry("consentDisposition", "NOT_APPLICABLE_HUMAN_CONSENT"),
                                Map.entry("provenanceRef", "fixture:launcher-synthetic-nonhuman")),
                        "enabled", true));
            }
        }
        byte[] bytes = JSON.writeValueAsBytes(Map.of("schemaVersion", "media.policy-snapshot.v1",
                "source", "test-fixture:launcher-stt", "version", "launcher-stt-fixture-v1", "rules", rules));
        Path snapshot = root.resolve("stt-policy.json");
        Files.write(snapshot, bytes);
        env.put("MEDIA_POLICY_SNAPSHOT_PATH", snapshot.toAbsolutePath().toString());
        env.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(bytes));
    }

    private void registerSyntheticRights(Map<String, String> env, String artifactId,
            String versionId, String sha, String run) throws Exception {
        try (AutoCloseable installed = TestAwsStateInstall.install(parentStateEnvironment(env));
             var rightsAdmin = new PostgresqlMediaSourceRightsAdministration()) {
            rightsAdmin.register(new MediaSourceRightsAdministration.RegisterRequest(
                    TENANT, principal, artifactId, versionId, sha, principal,
                    MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                    MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                    "", Set.of("speech_to_text"), Set.of("transcription"), Set.of("local"),
                    Set.of(ProviderDataRetention.NONE), "fixture-clock-evidence",
                    "fixture:launcher-synthetic-nonhuman", Instant.now().plusSeconds(3600),
                    "launcher-process-fixture-" + run, auth.workspace()),
                    new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(TENANT, principal, Instant.now()));
        }
    }

    private String registerSyntheticRightsAndRevoke(Map<String, String> env, String artifactId,
            String versionId, String sha, String run) throws Exception {
        try (AutoCloseable installed = TestAwsStateInstall.install(parentStateEnvironment(env));
             var consentAdmin = new PostgresqlMediaConsentAdministration();
             var rightsAdmin = new PostgresqlMediaSourceRightsAdministration()) {
            var consent = consentAdmin.grant(new com.ghatana.media.runtime.MediaConsentAdministration.GrantRequest(
                    TENANT, principal, "launcher-process-fixture-" + run,
                    "launcher-process-fixture-trace-" + run, "fixture-policy-grant-" + run,
                    Set.of("transcription"), Set.of("local"), false, false,
                    Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).plusSeconds(3600)));
            var source = rightsAdmin.register(new MediaSourceRightsAdministration.RegisterRequest(
                    TENANT, principal, artifactId, versionId, sha, principal,
                    MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                    MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                    "", Set.of("speech_to_text"), Set.of("transcription"), Set.of("local"),
                    Set.of(ProviderDataRetention.NONE), "fixture-clock-evidence",
                    "fixture:launcher-synthetic-nonhuman", Instant.now().plusSeconds(3600),
                    "launcher-process-fixture-" + run, auth.workspace()),
                    new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                            TENANT, principal, Instant.now()));
            assertThat(source.sourceKind()).isEqualTo(MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN);
            assertThat(source.provenanceRef()).isEqualTo("fixture:launcher-synthetic-nonhuman");
            var revoked = rightsAdmin.revoke(TENANT, artifactId, versionId,
                    new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                            TENANT, principal, Instant.now()), "launcher-process-revocation-" + run)
                    .orElseThrow();
            assertThat(revoked.revoked()).isTrue();
            assertThat(revoked.revocationEpoch()).isEqualTo(source.revocationEpoch() + 1);
            return consent.record().consentId();
        }
    }

    private static EffectCounts effectCounts(Map<String, String> env) throws Exception {
        try (AutoCloseable installed = TestAwsStateInstall.install(parentStateEnvironment(env));
             var connection = java.sql.DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            return new EffectCounts(count(connection, "media_processing_jobs"),
                    count(connection, "media_processing_job_attempts"),
                    count(connection, "media_transcript_revisions"),
                    count(connection, "media_caption_registrations"),
                    count(connection, "media_processing_lifecycle_outbox"),
                    count(connection, "media_source_rights_decisions"));
        }
    }

    private static long count(java.sql.Connection connection, String table) throws Exception {
        try (var statement = connection.prepareStatement("SELECT COUNT(*) FROM " + table);
             var result = statement.executeQuery()) {
            assertThat(result.next()).isTrue();
            return result.getLong(1);
        }
    }

    private static long attemptCount(String tenantId, String jobId) throws Exception {
        try (var connection = java.sql.DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=?")) {
            statement.setString(1, tenantId);
            statement.setString(2, jobId);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getLong(1);
            }
        }
    }

    private static String attemptState(String tenantId, String jobId) throws Exception {
        try (var connection = java.sql.DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "SELECT state FROM media_processing_attempts WHERE tenant_id=? AND job_id=?")) {
            statement.setString(1, tenantId);
            statement.setString(2, jobId);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).as("canonical attempt exists for recovered job").isTrue();
                return rows.getString("state");
            }
        }
    }

    private static void awaitLeaseExpiry(String tenantId, String jobId) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            try (var connection = java.sql.DriverManager.getConnection(
                         POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var statement = connection.prepareStatement(
                         "SELECT lease_expires_at FROM media_processing_jobs WHERE tenant_id=? AND job_id=?")) {
                statement.setString(1, tenantId);
                statement.setString(2, jobId);
                try (var rows = statement.executeQuery()) {
                    assertThat(rows.next()).as("durable job lease exists after worker crash").isTrue();
                    if (rows.getLong("lease_expires_at") <= System.currentTimeMillis()) return;
                }
            }
            Thread.sleep(50);
        }
        throw new AssertionError("crashed worker lease did not expire within the bounded recovery window");
    }

    private record EffectCounts(long jobs, long attempts, long transcripts, long captions,
            long lifecycleOutbox, long sourceRightsDecisions) { }

    private Map<String, String> environment(String bucket, int port) {
        Map<String, String> env = new HashMap<>();
        env.put("MEDIA_RUNTIME_ENABLED", "true");
        env.put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        env.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
        env.put("MEDIA_PROFILE", "dev");
        auth.configure(env);
        // Keep DEV timeline composition enabled while using the verified OIDC fixture for requests.
        env.put("MEDIA_DEV_IDENTITY_ENABLED", "true");
        env.put("MEDIA_OIDC_REQUIRED", "false");
        env.put("MEDIA_DEV_JWT_HMAC_SECRET", UUID.randomUUID() + "-unused-test-dev-key");
        env.put("MEDIA_PROJECT_TIMELINE_DEV_ENABLED", "true");
        env.put("MEDIA_PROJECT_TIMELINE_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        env.put("MEDIA_PROJECT_TIMELINE_SCHEMA", timelineSchema);
        env.put("MEDIA_PROJECT_TIMELINE_POSTGRES_USER", POSTGRES.getUsername());
        env.put("MEDIA_PROJECT_TIMELINE_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_TIMELINE_DB_PASSWORD");
        env.put("MEDIA_TIMELINE_DB_PASSWORD", POSTGRES.getPassword());
        env.put("MEDIA_HTTP_PORT", Integer.toString(port));
        env.put("MEDIA_LOCAL_PROVIDER_ENABLED", "true");
        env.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        env.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        env.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_LAUNCHER_DB_PASSWORD");
        env.put("MEDIA_LAUNCHER_DB_PASSWORD", POSTGRES.getPassword());
        env.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        env.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        env.put("MEDIA_S3_BUCKET", bucket);
        env.put("MEDIA_S3_ENDPOINT", s3TlsProxy.endpoint());
        env.put("MEDIA_FIXTURE_SIGNED_SCANNER", "true");
        env.put("MEDIA_FIXTURE_S3_TRUSTSTORE", s3TlsProxy.trustStore().toAbsolutePath().toString());
        env.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        env.put("MEDIA_S3_PATH_STYLE", "true");
        env.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
        env.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_LAUNCHER_ACCESS");
        env.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_LAUNCHER_SECRET");
        env.put("MEDIA_LAUNCHER_ACCESS", LOCALSTACK.getAccessKey());
        env.put("MEDIA_LAUNCHER_SECRET", LOCALSTACK.getSecretKey());
        return env;
    }

    /** Parent-side SQL administration uses the isolated LocalStack endpoint directly. */
    private static Map<String, String> parentStateEnvironment(Map<String, String> childEnvironment) {
        Map<String, String> parent = new HashMap<>(childEnvironment);
        parent.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpointOverride(S3).toString());
        return parent;
    }

    private static void installChildServiceDescriptors(Path root) throws Exception {
        installChildServiceDescriptors(root, MediaLauncherProcessFixtures.Stt.class);
    }

    private static void installChildServiceDescriptors(Path root, Class<?>... providerClasses) throws Exception {
        Path services = root.resolve("META-INF/services");
        Files.createDirectories(services);
        Files.writeString(services.resolve("com.ghatana.governance.PolicyEngine"),
                MediaLauncherProcessFixtures.Policy.class.getName() + "\n");
        Files.writeString(services.resolve("com.ghatana.media.runtime.MediaRuntimeContracts$MediaProcessingProvider"),
                java.util.Arrays.stream(providerClasses).map(Class::getName)
                        .collect(java.util.stream.Collectors.joining("\n", "", "\n")));
    }

    private static Process startLauncher(String classpath, Map<String, String> env, Path log) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder builder = new ProcessBuilder(java,
                "-Djavax.net.ssl.trustStore=" + env.get("MEDIA_FIXTURE_S3_TRUSTSTORE"),
                "-Djavax.net.ssl.trustStorePassword=" + MediaTestS3TlsProxy.PASSWORD,
                "-Djavax.net.ssl.trustStoreType=PKCS12", "-cp",
                MediaLauncherProcessFixtures.childClasspath(classpath),
                "com.ghatana.media.integration.MediaLauncherProcessFixtures");
        builder.environment().putAll(env);
        for (String option : List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")) {
            builder.environment().remove(option);
        }
        builder.redirectErrorStream(true);
        builder.redirectOutput(log.toFile());
        return builder.start();
    }

    private static void awaitReady(Process process, int port, Path log) throws Exception {
        long deadline = System.nanoTime() + java.time.Duration.ofMinutes(2).toNanos();
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) throw new AssertionError("MediaLauncher exited: " + process.exitValue()
                    + "; " + launcherFailureSummary(log));
            try {
                HttpResponse<String> response = HttpClient.newHttpClient().send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health/ready"))
                                .GET().build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) return;
            } catch (java.io.IOException ignored) { }
            Thread.sleep(200);
        }
        throw new AssertionError("MediaLauncher did not become ready");
    }

    private static String launcherFailureSummary(Path log) {
        // Only report exception types and application stack locations. Startup logs may
        // contain credentials or deployment details, so never include arbitrary lines.
        try (var channel = Files.newByteChannel(log)) {
            long length = channel.size();
            channel.position(Math.max(0, length - 65_536));
            var bytes = java.nio.ByteBuffer.allocate((int) Math.min(length, 65_536));
            while (bytes.hasRemaining() && channel.read(bytes) > 0) { }
            bytes.flip();
            String tail = java.nio.charset.StandardCharsets.UTF_8.decode(bytes).toString();
            var exception = java.util.regex.Pattern.compile(
                    "(?:Exception in thread \"[^\"]+\" |Caused by: )([A-Za-z0-9_.$]+)");
            var location = java.util.regex.Pattern.compile("^\\s*at (com\\.ghatana\\.[A-Za-z0-9_.$]+\\([^)]*\\))");
            var details = new java.util.ArrayList<String>();
            for (String line : tail.split("\\R")) {
                var type = exception.matcher(line);
                var site = location.matcher(line);
                if (type.find()) details.add(type.group(1));
                else if (site.find() && !details.isEmpty()) details.add(site.group(1));
                else if (line.startsWith("Error: Could not find or load main class")) details.add("main class unavailable");
                if (details.size() >= 5) break;
            }
            return details.isEmpty() ? "no JVM exception reported" : String.join(" | ", details);
        } catch (java.io.IOException failure) {
            return "startup diagnostics unavailable";
        }
    }

    private HttpResponse<String> send(int port, String tenant, String method, String path,
            String body, String contentType, String idempotencyKey) throws Exception {
        return sendAuthenticated(port, tenant, fixtureToken, method, path, body, contentType, idempotencyKey);
    }

    private static HttpResponse<String> sendAuthenticated(int port, String tenant, String token,
            String method, String path, String body, String contentType, String idempotencyKey)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + port + path))
                .header("X-Tenant-Id", tenant)
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", contentType);
        if (idempotencyKey != null) request.header("Idempotency-Key", idempotencyKey);
        if ("POST".equals(method)) request.POST(HttpRequest.BodyPublishers.ofString(body));
        else if ("GET".equals(method)) request.GET();
        else request.method(method, HttpRequest.BodyPublishers.ofString(body));
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> sendBytes(int port, String tenant, String method,
            String path, byte[] body) throws Exception {
        return sendAuthenticatedBytes(port, tenant, fixtureToken, method, path, body);
    }

    private static HttpResponse<String> sendAuthenticatedBytes(int port, String tenant, String token,
            String method, String path, byte[] body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Tenant-Id", tenant)
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/octet-stream")
                .method(method, HttpRequest.BodyPublishers.ofByteArray(body)).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String authenticatedJwt(String subject, String tenant, String secret) throws Exception {
        String header = base64Url("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
        String permissions = String.join(",", Set.of(
                "media:artifact:create", "media:artifact:write", "media:artifact:read",
                "media:job:create", "media:job:read", "media:job:cancel").stream()
                .sorted().map(permission -> "\"" + permission + "\"").toList());
        String payload = base64Url("{\"sub\":\"" + subject + "\",\"tenant_id\":\"" + tenant
                + "\",\"iss\":\"https://issuer.example\",\"aud\":\"ghatana-runtime\",\"exp\":"
                + Instant.now().plusSeconds(300).getEpochSecond() + ",\"permissions\":[" + permissions + "]}");
        String signingInput = header + "." + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return signingInput + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String base64Url(String value) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static void awaitDispatchMarker(Process process, Path marker) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) throw new AssertionError("MediaLauncher exited before provider dispatch");
            if (Files.exists(marker) && !Files.readAllLines(marker).isEmpty()) return;
            Thread.sleep(50);
        }
        throw new AssertionError("test provider did not enter its dispatch boundary");
    }

    private static void stopLauncher(Process process) throws Exception {
        process.destroy();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(process.isAlive()).isFalse();
    }

    private static S3Client s3() {
        return S3Client.builder().endpointOverride(LOCALSTACK.getEndpointOverride(S3))
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build();
    }

    private static void deleteBucket(String bucket) {
        try (S3Client s3 = s3()) {
            var objects = s3.listObjectsV2Paginator(
                    software.amazon.awssdk.services.s3.model.ListObjectsV2Request.builder()
                            .bucket(bucket).build());
            for (var page : objects) {
                if (!page.contents().isEmpty()) {
                    s3.deleteObjects(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.builder()
                            .bucket(bucket).delete(software.amazon.awssdk.services.s3.model.Delete.builder()
                                    .objects(page.contents().stream().map(object ->
                                            software.amazon.awssdk.services.s3.model.ObjectIdentifier.builder()
                                                    .key(object.key()).build()).toList()).build()).build());
                }
            }
            s3.deleteBucket(software.amazon.awssdk.services.s3.model.DeleteBucketRequest.builder()
                    .bucket(bucket).build());
        } catch (RuntimeException cleanupFailure) {
            // The bucket is unique to this Testcontainers class run and the container is stopped by JUnit.
        }
    }

    private static byte[] syntheticWav(short firstSample) {
        int samples = 16000;
        byte[] wav = new byte[44 + samples * 2];
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(wav).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        buffer.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(wav.length - 8)
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1)
                .putShort((short) 1).putInt(16000).putInt(32000).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(samples * 2);
        buffer.putShort(firstSample);
        return wav;
    }

    private static String sha256(byte[] value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    }
}
