package com.ghatana.media.integration;

import com.ghatana.media.provider.aws.PostgresqlMediaSourceRightsAdministration;
import com.ghatana.media.provider.aws.TestAwsStateInstall;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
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

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.ghatana.media.integration.MediaLauncherProcessFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** Source-free HTTP journey using the local DEV_ONLY issuer and isolated PostgreSQL/S3. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevIssuerHeadlessRestartIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DEV_SECRET = "media-dev-issuer-headless-restart-secret";
    private static final int MAX_CONTAINER_CPUS = 4;
    private static final Pattern CPU_SET_ENTRY = Pattern.compile("^([0-9]+)(?:-([0-9]+))?$");
    private static final String CONTAINER_CPU_SET = configuredContainerCpuSet();
    private static final String SDK_HTTP_TRACE_WRAPPER = """
            const originalFetch = globalThis.fetch;
            globalThis.fetch = async (input, init = {}) => {
              const response = await originalFetch(input, init);
              const url = new URL(typeof input === "string" ? input : input.url);
              let responseCode = null;
              if (!response.ok) {
                const body = await response.clone().json().catch(() => null);
                responseCode = body?.error?.code ?? body?.code ?? null;
              }
              process.stdout.write(JSON.stringify({
                method: init.method ?? "GET", path: url.pathname, status: response.status, responseCode,
              }) + "\\n");
              return response;
            };
            const { runHeadlessApiExample } = await import("./examples/media-headless-api/index.mjs");
            try {
              await runHeadlessApiExample();
            } catch (error) {
              process.stderr.write(JSON.stringify({ sdkError: {
                code: error?.detail?.code ?? null,
                category: error?.detail?.category ?? null,
                statusCode: error?.statusCode ?? null,
                message: error instanceof Error ? error.message : "unknown error",
              } }) + "\\n");
              process.exitCode = 1;
            }
            """;

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"))
            .withCreateContainerCmdModifier(command -> command.withCpusetCpus(CONTAINER_CPU_SET));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3)
            .withCreateContainerCmdModifier(command -> command.withCpusetCpus(CONTAINER_CPU_SET));

    private static String configuredContainerCpuSet() {
        String configured = System.getenv("GHATANA_CPUSET");
        return validatedContainerCpuSet(configured == null || configured.isEmpty() ? "0-3" : configured);
    }

    private static String validatedContainerCpuSet(String cpuSet) {
        int selectedCpuCount = 0;
        for (String entry : cpuSet.split(",", -1)) {
            Matcher matcher = CPU_SET_ENTRY.matcher(entry);
            if (!matcher.matches()) {
                throw new IllegalArgumentException("Invalid CPU selection in GHATANA_CPUSET: " + entry);
            }
            long first;
            long last;
            try {
                first = Long.parseLong(matcher.group(1));
                last = matcher.group(2) == null ? first : Long.parseLong(matcher.group(2));
            } catch (NumberFormatException invalidCpuId) {
                throw new IllegalArgumentException("Invalid CPU selection in GHATANA_CPUSET: " + entry,
                        invalidCpuId);
            }
            if (first > last) {
                throw new IllegalArgumentException("Invalid CPU range in GHATANA_CPUSET: " + entry);
            }
            long rangeDifference = last - first;
            if (rangeDifference >= MAX_CONTAINER_CPUS - selectedCpuCount) {
                throw new IllegalArgumentException("GHATANA_CPUSET may select at most " + MAX_CONTAINER_CPUS
                        + " CPUs for PostgreSQL and LocalStack containers");
            }
            selectedCpuCount += (int) (rangeDifference + 1);
        }
        return cpuSet;
    }

    @Test
    void ownerIssuedDevIdentityCompletesAndReadsBackUploadAndTranscodeAcrossRestart() throws Exception {
        String ffmpegValue = System.getenv("GHATANA_MEDIA_FFMPEG");
        String ffprobeValue = System.getenv("GHATANA_MEDIA_FFPROBE");
        Assumptions.assumeTrue(ffmpegValue != null && !ffmpegValue.isBlank()
                        && ffprobeValue != null && !ffprobeValue.isBlank(),
                "Set GHATANA_MEDIA_FFMPEG and GHATANA_MEDIA_FFPROBE for the real DEV_ONLY transcode provider");
        Path ffmpeg = Path.of(ffmpegValue).toRealPath();
        Path ffprobe = Path.of(ffprobeValue).toRealPath();
        assertThat(ffmpeg).isAbsolute();
        assertThat(ffprobe).isAbsolute();

        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-headless-" + run;
        String principal = "media-dev-owner-" + run;
        String bucket = "media-dev-headless-" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-headless-services-");
        Path log = Files.createTempFile("media-dev-headless-process-", ".log");
        Path sdkInput = Files.createTempFile("media-dev-headless-sdk-input-", ".wav");
        Path cliInput = Files.createTempFile("media-dev-headless-cli-input-", ".wav");
        Process launcher = null;
        try {
            try (S3Client s3 = s3()) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = environment(bucket, port);
            environment.put("MEDIA_DEV_RENDER_FFMPEG", ffmpeg.toString());
            environment.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe.toString());
            environment.put("MEDIA_DEV_FFMPEG_JOB_SPOOL", services.resolve("ffmpeg-job-spool").toString());
            String devTimelineSchema = "media_dev_headless_" + run;
            environment.put("MEDIA_PROJECT_TIMELINE_DEV_ENABLED", "true");
            environment.put("MEDIA_PROJECT_TIMELINE_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
            environment.put("MEDIA_PROJECT_TIMELINE_SCHEMA", devTimelineSchema);
            environment.put("MEDIA_PROJECT_TIMELINE_POSTGRES_USER", POSTGRES.getUsername());
            environment.put("MEDIA_PROJECT_TIMELINE_POSTGRES_PASSWORD_REFERENCE",
                    "secret:env:MEDIA_PROJECT_TIMELINE_DB_PASSWORD");
            environment.put("MEDIA_PROJECT_TIMELINE_DB_PASSWORD", POSTGRES.getPassword());
            String token = issueDevToken(tenant, principal);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port, log);

            byte[] bytes = syntheticWav();
            List<byte[]> chunks = List.of(Arrays.copyOfRange(bytes, 0, 128),
                    Arrays.copyOfRange(bytes, 128, 256), Arrays.copyOfRange(bytes, 256, bytes.length));
            String digest = sha256(bytes);
            String uploadRequest = """
                    {"tenantId":"%s","principalId":"%s","fileName":"synthetic.wav",
                     "contentType":"audio/wav","expectedSizeBytes":%d,"expectedSha256":"%s",
                     "classification":"CONFIDENTIAL","retention":"P30D",
                     "metadata":{"sourceClockId":"fixture-clock",
                     "sourceClockMappingEvidenceRef":"fixture-clock-evidence",
                     "sourceClockTicksPerSecond":16000,"sourceDurationTicks":16000}}
                    """.formatted(tenant, principal, bytes.length, digest);
            HttpResponse<String> begin = send(port, tenant, token, "POST", "/api/v1/artifacts/uploads",
                    uploadRequest, "application/json", "dev-headless-" + run);
            assertThat(begin.statusCode()).as(begin.body()).isEqualTo(201);
            String uploadId = JSON.readTree(begin.body()).path("uploadId").asString();
            assertThat(uploadId).isNotBlank();
            int sent = 0;
            for (int index = 0; index < 2; index++) {
                sent += chunks.get(index).length;
                HttpResponse<String> ack = sendBytes(port, tenant, token, "PUT",
                        "/api/v1/artifacts/uploads/" + uploadId + "/chunks/" + index, chunks.get(index));
                assertThat(ack.statusCode()).as(ack.body()).isEqualTo(200);
                assertThat(JSON.readTree(ack.body()).path("bytesReceived").asLong()).isEqualTo(sent);
            }

            stopLauncher(launcher);
            launcher = null;
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port, log);
            HttpResponse<String> resumed = send(port, tenant, token, "GET",
                    "/api/v1/artifacts/uploads/" + uploadId, "", "application/json", null);
            assertThat(resumed.statusCode()).as(resumed.body()).isEqualTo(200);
            JsonNode resumedSession = JSON.readTree(resumed.body());
            assertThat(resumedSession.path("tenantId").asString()).isEqualTo(tenant);
            assertThat(resumedSession.path("principalId").asString()).isEqualTo(principal);
            assertThat(resumedSession.path("bytesReceived").asLong()).isEqualTo(sent);
            assertThat(resumedSession.path("nextChunkIndex").asInt()).isEqualTo(2);

            HttpResponse<String> lastAck = sendBytes(port, tenant, token, "PUT",
                    "/api/v1/artifacts/uploads/" + uploadId + "/chunks/2", chunks.get(2));
            assertThat(lastAck.statusCode()).as(lastAck.body()).isEqualTo(200);
            HttpResponse<String> complete = send(port, tenant, token, "POST",
                    "/api/v1/artifacts/uploads/" + uploadId + "/complete", "", "application/json", null);
            assertThat(complete.statusCode()).as(complete.body()).isEqualTo(201);
            JsonNode artifact = JSON.readTree(complete.body());
            String artifactId = artifact.path("artifactId").asString();
            assertThat(artifact.path("sha256").asString()).isEqualTo(digest);
            assertThat(artifact.path("sizeBytes").asLong()).isEqualTo(bytes.length);

            HttpResponse<String> inspected = send(port, tenant, token, "GET",
                    "/api/v1/artifacts/" + artifactId, "", "application/json", null);
            assertThat(inspected.statusCode()).as(inspected.body()).isEqualTo(200);
            assertThat(JSON.readTree(inspected.body()).path("sha256").asString()).isEqualTo(digest);
            String objectReference = JSON.readTree(inspected.body()).path("objectReference").asString();
            String objectKey = URI.create(objectReference).getPath().substring(1);
            try (S3Client s3 = s3()) {
                assertThat(s3.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(objectKey).build())
                        .asByteArray()).containsExactly(bytes);
            }
            assertThat(countRows("SELECT COUNT(*) FROM media_artifacts WHERE tenant_id=? AND artifact_id=?",
                    tenant, artifactId)).isEqualTo(1L);

            String requestId = "dev-headless-diagnostic-" + run;
            String jobRequest = """
                    {"requestId":"%s","tenantId":"%s","principalId":"%s",
                     "correlationId":"dev-headless-correlation-%s","artifactId":"%s",
                     "expectedArtifactVersion":"sha256:%s","jobType":"TRANSCODE",
                     "providerHint":"local-ffmpeg-transcode","parameters":{}}
                    """.formatted(requestId, tenant, principal, run, artifactId, digest);
            HttpResponse<String> submitted = send(port, tenant, token, "POST", "/api/v1/jobs",
                    jobRequest, "application/json", null);
            assertThat(submitted.statusCode()).as(submitted.body()).isEqualTo(202);
            String jobId = JSON.readTree(submitted.body()).path("jobId").asString();
            JsonNode beforeRestart = awaitCompletedJob(port, tenant, token, jobId, requestId);
            assertObservedTranscodeJob(beforeRestart, tenant, principal, artifactId, jobId, requestId);
            String jobReadToken = issueJobReadOnlyDevToken(tenant, principal);
            assertJobReadOnlyToken(jobReadToken, tenant, principal);
            assertRealHostCliJobGet(tenant, principal, jobId, requestId, port, jobReadToken, beforeRestart);

            stopLauncher(launcher);
            launcher = null;
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            HttpResponse<String> recoveredArtifact = send(port, tenant, token, "GET",
                    "/api/v1/artifacts/" + artifactId, "", "application/json", null);
            assertThat(recoveredArtifact.statusCode()).as(recoveredArtifact.body()).isEqualTo(200);
            JsonNode recoveredJob = awaitCompletedJob(port, tenant, token, jobId, requestId);
            assertObservedTranscodeJob(recoveredJob, tenant, principal, artifactId, jobId, requestId);
            assertThat(recoveredJob.path("status").asString()).isEqualTo("COMPLETED");
            assertThat(recoveredJob.path("version")).isEqualTo(beforeRestart.path("version"));
            assertThat(recoveredJob.path("result")).isEqualTo(beforeRestart.path("result"));
            assertThat(recoveredJob.path("result").path("transcodeResult").path("artifactType").asString())
                    .isEqualTo("DELIVERY_PACKAGE");
            assertRealHostCliJobGet(tenant, principal, jobId, requestId, port, jobReadToken, recoveredJob);

            // Run the public package consumer against the same authenticated host and
            // identity as the raw HTTP journey above. Its mock contract test is not
            // used here: this child executes the built SDK against Testcontainers.
            // Use different bytes from the raw HTTP scenario. The store correctly
            // rejects identical bytes when immutable artifact metadata differs.
            byte[] sdkBytes = syntheticWav(1);
            Files.write(sdkInput, sdkBytes, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            JsonNode sdkCheckpoint = runHeadlessSdkExample(
                    tenant, principal, token, port, sdkInput, "audio/wav", null, 128, 1);
            assertThat(sdkCheckpoint.path("interrupted").asBoolean()).isTrue();
            String sdkUploadId = sdkCheckpoint.path("upload").path("uploadId").asString();
            assertThat(sdkUploadId).isNotBlank();
            assertThat(sdkCheckpoint.path("upload").path("bytesReceived").asLong()).isEqualTo(128);
            List<byte[]> sdkChunks = List.of(
                    Arrays.copyOfRange(sdkBytes, 0, 128),
                    Arrays.copyOfRange(sdkBytes, 128, 256),
                    Arrays.copyOfRange(sdkBytes, 256, sdkBytes.length));
            assertUploadSessionAndChunks(tenant, sdkUploadId, "OPEN", 128L, 1,
                    sha256(sdkBytes), sdkChunks.subList(0, 1));

            // The public SDK is deliberately stopped after one confirmed chunk. The
            // Media process is recreated before the same source-free consumer resumes
            // the exact upload ID from durable session readback.
            stopLauncher(launcher);
            launcher = null;
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            String readOnlyArtifactToken = issueArtifactReadOnlyDevToken(tenant, principal);
            assertReadOnlyBrowserToken(readOnlyArtifactToken, tenant, principal, List.of("media:artifact:read"));
            HttpResponse<String> readOnlySession = send(port, tenant, readOnlyArtifactToken, "GET",
                    "/api/v1/artifacts/uploads/" + sdkUploadId, "", "application/json", null);
            assertThat(readOnlySession.statusCode()).as(readOnlySession.body()).isEqualTo(200);
            assertThat(JSON.readTree(readOnlySession.body()).path("uploadId").asString()).isEqualTo(sdkUploadId);
            assertThat(JSON.readTree(readOnlySession.body()).path("bytesReceived").asLong()).isEqualTo(128L);
            String deniedSdkOutput = runHeadlessSdkExampleExpectingFailure(
                    tenant, principal, readOnlyArtifactToken, port, sdkInput, "audio/wav", sdkUploadId, 128);
            assertThat(deniedSdkOutput)
                    .contains("\"method\":\"GET\",\"path\":\"/api/v1/artifacts/uploads/" + sdkUploadId
                            + "\",\"status\":200")
                    .contains("\"method\":\"PUT\",\"path\":\"/api/v1/artifacts/uploads/" + sdkUploadId
                            + "/chunks/1\",\"status\":403")
                    .contains("\"status\":403,\"responseCode\":\"FORBIDDEN\"")
                    .contains("\"code\":\"HTTP_403\"")
                    .contains("\"category\":\"AUTHORIZATION\"")
                    .contains("\"statusCode\":403")
                    .doesNotContain(readOnlyArtifactToken);

            HttpResponse<String> unchangedUpload = send(port, tenant, token, "GET",
                    "/api/v1/artifacts/uploads/" + sdkUploadId, "", "application/json", null);
            assertThat(unchangedUpload.statusCode()).as(unchangedUpload.body()).isEqualTo(200);
            JsonNode unchangedSession = JSON.readTree(unchangedUpload.body());
            assertThat(unchangedSession.path("status").asString()).isEqualTo("OPEN");
            assertThat(unchangedSession.path("bytesReceived").asLong()).isEqualTo(128L);
            assertThat(unchangedSession.path("nextChunkIndex").asInt()).isEqualTo(1);
            assertUploadSessionAndChunks(tenant, sdkUploadId, "OPEN", 128L, 1,
                    sha256(sdkBytes), sdkChunks.subList(0, 1));

            JsonNode sdkRun = runHeadlessSdkExample(
                    tenant, principal, token, port, sdkInput, "audio/wav", sdkUploadId, 128, null);
            JsonNode sdkArtifactSummary = sdkRun.path("artifact");
            String sdkArtifactId = sdkArtifactSummary.path("artifactId").asString();
            String sdkRequestId = sdkRun.path("job").path("requestId").asString();
            String sdkJobId = sdkRun.path("job").path("jobId").asString();
            assertThat(sdkArtifactId).isNotBlank();
            assertThat(sdkRequestId).isNotBlank();
            assertThat(sdkJobId).isNotBlank();
            assertThat(sdkArtifactSummary.path("sha256").asString()).isEqualTo(sha256(sdkBytes));
            assertThat(sdkArtifactSummary.path("sizeBytes").asLong()).isEqualTo(sdkBytes.length);
            assertUploadSessionAndChunks(tenant, sdkUploadId, "COMPLETED", sdkBytes.length,
                    sdkChunks.size(), sha256(sdkBytes), sdkChunks);
            assertS3ArtifactBytes(bucket, sdkArtifactSummary.path("artifactId").asString(), sdkBytes,
                    port, tenant, principal, token);
            JsonNode sdkJobBeforeRestart = awaitCompletedJob(port, tenant, token, sdkJobId, sdkRequestId);
            assertThat(sdkJobBeforeRestart.path("providerId").asString()).isEqualTo("local-ffmpeg-transcode");
            assertThat(sdkJobBeforeRestart.path("result").path("transcodeResult").path("artifactType").asString())
                    .isEqualTo("DELIVERY_PACKAGE");
            assertThat(sdkJobBeforeRestart.path("result").path("outputVersionRefs").isArray()).isTrue();
            assertThat(sdkJobBeforeRestart.path("result").path("outputVersionRefs").size()).isEqualTo(1);

            stopLauncher(launcher);
            launcher = null;
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            HttpResponse<String> sdkArtifactAfterRestart = send(port, tenant, token, "GET",
                    "/api/v1/artifacts/" + sdkArtifactId, "", "application/json", null);
            assertThat(sdkArtifactAfterRestart.statusCode()).as(sdkArtifactAfterRestart.body()).isEqualTo(200);
            JsonNode sdkArtifactReadback = JSON.readTree(sdkArtifactAfterRestart.body());
            assertThat(sdkArtifactReadback.path("tenantId").asString()).isEqualTo(tenant);
            assertThat(sdkArtifactReadback.path("principalId").asString()).isEqualTo(principal);
            assertThat(sdkArtifactReadback.path("sizeBytes").asLong()).isEqualTo(sdkBytes.length);
            assertThat(sdkArtifactReadback.path("sha256").asString()).isEqualTo(sha256(sdkBytes));
            assertS3ArtifactBytes(bucket, sdkArtifactId, sdkBytes, port, tenant, principal, token);
            JsonNode sdkJobAfterRestart = awaitCompletedJob(port, tenant, token, sdkJobId, sdkRequestId);
            assertThat(sdkJobAfterRestart.path("tenantId").asString()).isEqualTo(tenant);
            assertThat(sdkJobAfterRestart.path("principalId").asString()).isEqualTo(principal);
            assertThat(sdkJobAfterRestart.path("artifactId").asString()).isEqualTo(sdkArtifactId);
            assertThat(sdkJobAfterRestart.path("requestId").asString()).isEqualTo(sdkRequestId);
            assertThat(sdkJobAfterRestart.path("status").asString()).isEqualTo("COMPLETED");
            assertThat(sdkJobAfterRestart.path("result")).isEqualTo(sdkJobBeforeRestart.path("result"));
            assertThat(sdkJobAfterRestart.path("result").path("transcodeResult").path("artifactType").asString())
                    .isEqualTo("DELIVERY_PACKAGE");
            assertThat(sdkJobAfterRestart.path("result").path("outputVersionRefs").size()).isEqualTo(1);

            // Exercise the installed DEV_ONLY CLI binary itself against the real
            // signed local host. This complements, rather than replaces, the SDK
            // upload/restart path above and uses a distinct synthetic source.
            byte[] cliBytes = syntheticWav(2);
            Files.write(cliInput, cliBytes, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            String cliUploadToken = issueDevToken(tenant, principal);
            JsonNode cliUpload = runRealHostDevCli(tenant, principal, port, cliUploadToken,
                    List.of("artifact", "upload",
                            "--file", cliInput.toString(),
                            "--content-type", "audio/wav",
                            "--classification", "INTERNAL",
                            "--retention", "P30D",
                            "--idempotency-key", "cli-upload-" + run),
                    "media.cli.local-development.artifact.upload", "artifact");
            JsonNode cliArtifact = cliUpload.path("artifact");
            String cliArtifactId = cliArtifact.path("artifactId").asString();
            String cliDigest = sha256(cliBytes);
            assertThat(cliArtifactId).isNotBlank();
            assertThat(cliArtifact.path("tenantId").asString()).isEqualTo(tenant);
            assertThat(cliArtifact.path("principalId").asString()).isEqualTo(principal);
            assertThat(cliArtifact.path("sha256").asString()).isEqualTo(cliDigest);
            assertThat(cliArtifact.path("sizeBytes").asLong()).isEqualTo(cliBytes.length);

            String artifactReadOnlyToken = issueArtifactReadOnlyDevToken(tenant, principal);
            assertReadOnlyBrowserToken(artifactReadOnlyToken, tenant, principal,
                    List.of("media:artifact:read"));
            JsonNode cliInspect = runRealHostDevCli(tenant, principal, port, artifactReadOnlyToken,
                    List.of("artifact", "inspect", "--artifact", cliArtifactId),
                    "media.cli.local-development.artifact.inspect", "artifact");
            JsonNode inspectedCliArtifact = cliInspect.path("artifact");
            assertThat(inspectedCliArtifact.path("artifactId").asString()).isEqualTo(cliArtifactId);
            assertThat(inspectedCliArtifact.path("tenantId").asString()).isEqualTo(tenant);
            assertThat(inspectedCliArtifact.path("principalId").asString()).isEqualTo(principal);
            assertThat(inspectedCliArtifact.path("sha256").asString()).isEqualTo(cliDigest);
            assertThat(inspectedCliArtifact.path("sizeBytes").asLong()).isEqualTo(cliBytes.length);

            HttpResponse<String> cliArtifactAfterRead = send(port, tenant, artifactReadOnlyToken, "GET",
                    "/api/v1/artifacts/" + cliArtifactId, "", "application/json", null);
            assertThat(cliArtifactAfterRead.statusCode()).as(cliArtifactAfterRead.body()).isEqualTo(200);
            JsonNode cliDurableReadback = JSON.readTree(cliArtifactAfterRead.body());
            assertThat(cliDurableReadback.path("artifactId").asString()).isEqualTo(cliArtifactId);
            assertThat(cliDurableReadback.path("tenantId").asString()).isEqualTo(tenant);
            assertThat(cliDurableReadback.path("principalId").asString()).isEqualTo(principal);
            assertThat(cliDurableReadback.path("sha256").asString()).isEqualTo(cliDigest);
            assertThat(cliDurableReadback.path("sizeBytes").asLong()).isEqualTo(cliBytes.length);
            assertThat(countRows("SELECT COUNT(*) FROM media_artifacts WHERE tenant_id=? AND artifact_id=?",
                    tenant, cliArtifactId)).isEqualTo(1L);
            assertS3ArtifactBytes(bucket, cliArtifactId, cliBytes, port, tenant, principal,
                    artifactReadOnlyToken);
            runJobRecoveryBrowser(tenant, principal, port, sdkJobAfterRestart);
        } finally {
            try {
                if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            } finally {
                try { Files.deleteIfExists(log); }
                finally {
                    try { Files.deleteIfExists(sdkInput); }
                    finally {
                        try { Files.deleteIfExists(cliInput); }
                        finally {
                            try { deleteBucket(bucket); }
                            finally {
                                if (Files.exists(services)) try (var paths = Files.walk(services)) {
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
    }

    @Test
    void ownerResolvedCanonicalRenderPublishesReplaysAndRevalidatesRightsAcrossLauncherRestart() throws Exception {
        String ffmpegValue = System.getenv("GHATANA_MEDIA_FFMPEG");
        String ffprobeValue = System.getenv("GHATANA_MEDIA_FFPROBE");
        Assumptions.assumeTrue(ffmpegValue != null && !ffmpegValue.isBlank()
                        && ffprobeValue != null && !ffprobeValue.isBlank(),
                "Set GHATANA_MEDIA_FFMPEG and GHATANA_MEDIA_FFPROBE for the real DEV_ONLY recorder provider");
        Path ffmpeg = Path.of(ffmpegValue).toRealPath();
        Path ffprobe = Path.of(ffprobeValue).toRealPath();
        String run = UUID.randomUUID().toString().replace("-", "");
        String uploadAckGateRequestId = "render-vtt-ack-gate-" + run;
        String tenant = "tenant-dev-recorder-" + run;
        String principal = "media-dev-recorder-owner-" + run;
        String bucket = "media-dev-recorder-" + run;
        String schema = "media_dev_recorder_" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-recorder-services-");
        Path work = Files.createTempDirectory("media-dev-recorder-sources-");
        Path uploadAckGateMarker = work.resolve("caption-upload-committed.marker");
        Path log = Files.createTempFile("media-dev-recorder-process-", ".log");
        CanonicalRenderMuxGate muxGate = installCanonicalRenderMuxGate(work, ffmpeg);
        CanonicalRenderProbeGate probeGate = installCanonicalRenderProbeGate(work, ffprobe);
        Process launcher = null;
        try {
            try (S3Client s3 = s3()) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = environment(bucket, port);
            environment.put("MEDIA_DEV_ERASURE_ENABLED", "true");
            environment.put("MEDIA_PROJECT_TIMELINE_DEV_ENABLED", "true");
            environment.put("MEDIA_PROJECT_TIMELINE_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
            environment.put("MEDIA_PROJECT_TIMELINE_SCHEMA", schema);
            environment.put("MEDIA_PROJECT_TIMELINE_POSTGRES_USER", POSTGRES.getUsername());
            environment.put("MEDIA_PROJECT_TIMELINE_POSTGRES_PASSWORD_REFERENCE",
                    "secret:env:MEDIA_PROJECT_TIMELINE_DB_PASSWORD");
            environment.put("MEDIA_PROJECT_TIMELINE_DB_PASSWORD", POSTGRES.getPassword());
            environment.put("MEDIA_DEV_RENDER_FFMPEG", muxGate.ffmpeg().toString());
            environment.put("MEDIA_DEV_RENDER_FFPROBE", probeGate.ffprobe().toString());
            environment.put("MEDIA_DEV_FFMPEG_JOB_SPOOL", services.resolve("ffmpeg-job-spool").toString());
            environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            environment.put("MEDIA_RIGHTS_AUTHORITY", "postgresql");
            environment.put("MEDIA_SOURCE_AUTHORIZATION_AUTHORITY_ID",
                    "postgresql-media-source-authorization");
            String token = issueRecorderRenderDevToken(tenant, principal);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port, log);

            Path captureFile = work.resolve("capture.mp4");
            runCommand(ffmpeg.toString(), "-hide_banner", "-loglevel", "error", "-y",
                    "-f", "lavfi", "-i", "color=c=0x365b74:s=640x360:r=30:d=6",
                    "-an", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                    "-movflags", "+faststart", captureFile.toString());
            Path narrationFile = work.resolve("narration.wav");
            runCommand(ffmpeg.toString(), "-hide_banner", "-loglevel", "error", "-y",
                    "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=6",
                    "-ac", "1", "-c:a", "pcm_s16le", narrationFile.toString());
            Path deniedNarrationFile = work.resolve("unattested-narration.wav");
            runCommand(ffmpeg.toString(), "-hide_banner", "-loglevel", "error", "-y",
                    "-f", "lavfi", "-i", "sine=frequency=660:sample_rate=48000:duration=6",
                    "-ac", "1", "-c:a", "pcm_s16le", deniedNarrationFile.toString());
            byte[] creditBytes = opaqueCreditPng();
            byte[] captionBytes = ("WEBVTT\n\n00:00:00.500 --> 00:00:01.500\n"
                    + "Synthetic opening caption\n\n00:00:03.000 --> 00:00:04.000\nSynthetic closing caption\n")
                    .getBytes(StandardCharsets.UTF_8);

            Map<String, RecorderSource> sources = new java.util.LinkedHashMap<>();
            sources.put("capture", uploadRecorderSource(port, tenant, principal, token, run,
                    "capture.mp4", "video/mp4", Files.readAllBytes(captureFile), 6_000));
            sources.put("narration", uploadRecorderSource(port, tenant, principal, token, run,
                    "narration.wav", "audio/wav", Files.readAllBytes(narrationFile), 6_000));
            sources.put("caption", uploadRecorderSource(port, tenant, principal, token, run,
                    "captions.vtt", "text/vtt", captionBytes, 6_000));
            sources.put("credit", uploadRecorderSource(port, tenant, principal, token, run,
                    "credit.png", "image/png", creditBytes, 5_000));
            RecorderSource deniedNarration = uploadRecorderSource(port, tenant, principal, token, run,
                    "unattested-narration.wav", "audio/wav", Files.readAllBytes(deniedNarrationFile), 6_000);

            String validProject = createRecorderProject(port, tenant, token, run, "approved", sources);
            String deniedProject = createRecorderProject(port, tenant, token, run, "unattested",
                    withNarration(sources, deniedNarration));
            Map<String, RecorderSource> wrongRoleSources = withNarration(sources, sources.get("caption"));
            wrongRoleSources.put("caption", sources.get("narration"));
            String wrongRoleProject = createRecorderProject(port, tenant, token, run, "wrong-role", wrongRoleSources);
            for (RecorderSource source : sources.values()) {
                HttpResponse<String> attested = send(port, tenant, token, "POST", "/dev/v1/rights/attestations",
                        JSON.writeValueAsString(Map.of(
                                "artifactId", source.artifactId(),
                                "artifactVersionId", source.versionId(),
                                "statementKind", "MEDIA_RIGHTS",
                                "scopes", List.of("PROCESSING"),
                                "basis", "TEST: exact repository-generated synthetic recorder fixture; "
                                        + "no recording, identifiable person, or third-party source")),
                        "application/json", null);
                assertThat(attested.statusCode()).as(attested.body()).isEqualTo(201);
                assertThat(JSON.readTree(attested.body()).path("contentSha256").asString())
                        .isEqualTo(source.sha256());
            }

            stopLauncher(launcher);
            launcher = null;
            try (AutoCloseable installed = TestAwsStateInstall.install(environment);
                 PostgresqlMediaSourceRightsAdministration rights = new PostgresqlMediaSourceRightsAdministration()) {
                var authenticatedOwner = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                        tenant, principal, Instant.now());
                for (Map.Entry<String, RecorderSource> entry : sources.entrySet()) {
                    RecorderSource source = entry.getValue();
                    rights.register(new MediaSourceRightsAdministration.RegisterRequest(
                            tenant, principal, source.artifactId(), source.versionId(), source.sha256(), principal,
                            MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                            MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                            "", Set.of("media.operation.action.submit-render"), Set.of("media.recording.render"),
                            Set.of("local"), Set.of(ProviderDataRetention.NONE),
                            "fixture-clock-evidence-" + run, "fixture:canonical-render-r8",
                            Instant.now().plusSeconds(7_200), "canonical-render-rights-" + run), authenticatedOwner);
                }
            }
            Map<String, Object> policyBinding = Map.of(
                    "schemaId", "media.test.canonical-render-policy-binding.v1",
                    "tenantId", tenant,
                    "principalId", principal,
                    "operation", "media.operation.action.submit-render",
                    "purpose", "media.recording.render",
                    "provenanceRef", "fixture:canonical-render-r8",
                    "consentDisposition", "NOT_APPLICABLE_HUMAN_CONSENT",
                    "sourceVersions", sources.values().stream().map(source -> Map.of(
                            "artifactId", source.artifactId(),
                            "versionId", source.versionId(),
                            "sha256", source.sha256())).toList());
            environment.put("MEDIA_FIXTURE_CANONICAL_RENDER_BINDING_JSON",
                    JSON.writeValueAsString(policyBinding));
            Files.deleteIfExists(uploadAckGateMarker);
            environment.put("MEDIA_POSTGRES_DRIVER", MediaRenderUploadAckGateDriver.class.getName());
            environment.put("MEDIA_RENDER_UPLOAD_ACK_GATE_MARKER", uploadAckGateMarker.toString());
            environment.put("MEDIA_RENDER_UPLOAD_ACK_GATE_REQUEST_ID", uploadAckGateRequestId);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port, log);

            Map<String, Object> deniedRequest = com.ghatana.media.launcher.MediaCanonicalRenderRequestFixture.resolve(
                    environment, tenant, principal, deniedProject, projectRevision(port, tenant, token, deniedProject),
                    "render-denied-" + run);
            HttpResponse<String> denied = send(port, tenant, token, "POST", "/api/v2/jobs",
                    JSON.writeValueAsString(deniedRequest), "application/json", null);
            assertThat(denied.statusCode()).as(denied.body()).isEqualTo(422);
            JsonNode deniedBody = JSON.readTree(denied.body());
            assertThat(deniedBody.path("outcome").asString()).isEqualTo("REJECTED");
            assertThat(deniedBody.path("error").path("code").asString())
                    .isEqualTo("SOURCE_RIGHTS_NOT_ADMITTED");
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id=?",
                    tenant, "render-denied-" + run)).isZero();

            String wrongRoleRequestId = "render-wrong-role-" + run;
            Map<String, Object> wrongRoleRequest = com.ghatana.media.launcher.MediaCanonicalRenderRequestFixture.resolve(
                    environment, tenant, principal, wrongRoleProject,
                    projectRevision(port, tenant, token, wrongRoleProject), wrongRoleRequestId);
            HttpResponse<String> wrongRole = send(port, tenant, token, "POST", "/api/v2/jobs",
                    JSON.writeValueAsString(wrongRoleRequest), "application/json", null);
            assertThat(wrongRole.statusCode()).as(wrongRole.body()).isEqualTo(422);
            JsonNode wrongRoleError = JSON.readTree(wrongRole.body()).path("error");
            assertThat(wrongRoleError.path("code").asString()).isEqualTo("UNSUPPORTED");
            assertThat(wrongRoleError.path("message").asString()).contains("NARRATION");
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id=?",
                    tenant, wrongRoleRequestId)).isZero();

            String revisionId = projectRevision(port, tenant, token, validProject);
            String renderRequestId = "render-approved-" + run;
            Map<String, Object> requestBody = com.ghatana.media.launcher.MediaCanonicalRenderRequestFixture.resolve(
                    environment, tenant, principal, validProject, revisionId, renderRequestId);
            String requestJson = JSON.writeValueAsString(requestBody);
            HttpClient client = HttpClient.newHttpClient();
            HttpRequest concurrentRequest = HttpRequest.newBuilder(URI.create(
                            "http://127.0.0.1:" + port + "/api/v2/jobs"))
                    .header("X-Tenant-Id", tenant)
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(requestJson))
                    .build();
            int parallelSubmitMuxCountBefore = Files.exists(muxGate.dispatchLog())
                    ? Files.readAllLines(muxGate.dispatchLog(), StandardCharsets.UTF_8).size() : 0;
            CompletableFuture<HttpResponse<String>> concurrentA = client.sendAsync(
                    concurrentRequest, HttpResponse.BodyHandlers.ofString());
            CompletableFuture<HttpResponse<String>> concurrentB = client.sendAsync(
                    concurrentRequest, HttpResponse.BodyHandlers.ofString());
            HttpResponse<String> acceptedA = concurrentA.get(30, TimeUnit.SECONDS);
            HttpResponse<String> acceptedB = concurrentB.get(30, TimeUnit.SECONDS);
            assertThat(acceptedA.statusCode()).as(acceptedA.body()).isEqualTo(202);
            assertThat(acceptedB.statusCode()).as(acceptedB.body()).isEqualTo(202);
            JsonNode acknowledgmentA = JSON.readTree(acceptedA.body());
            JsonNode acknowledgmentB = JSON.readTree(acceptedB.body());
            String jobId = acknowledgmentA.path("durableAdmissionReceipt").path("jobId").asString();
            assertThat(jobId).isNotBlank();
            assertThat(acknowledgmentB.path("durableAdmissionReceipt").path("jobId").asString())
                    .isEqualTo(jobId);
            assertThat(acknowledgmentA.path("requestFingerprint").asString())
                    .isEqualTo(acknowledgmentB.path("requestFingerprint").asString());
            assertThat(List.of(
                    acknowledgmentA.path("durableAdmissionReceipt").path("replayDisposition").asString(),
                    acknowledgmentB.path("durableAdmissionReceipt").path("replayDisposition").asString()))
                    .contains("NEW_LOGICAL_REQUEST", "SAME_REQUEST_REPLAY");

            JsonNode publishedBeforeRestart;
            try {
                publishedBeforeRestart = awaitCanonicalPublished(port, tenant, token, jobId);
            } catch (AssertionError failure) {
                throw new AssertionError(failure.getMessage() + "\nPersisted render diagnostics:\n"
                        + canonicalRenderAttemptDiagnostics(tenant, jobId)
                        + "\nLauncher log:\n" + Files.readString(log), failure);
            }
            assertThat(Files.readAllLines(muxGate.dispatchLog(), StandardCharsets.UTF_8))
                    .hasSize(parallelSubmitMuxCountBefore + 1);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=?",
                    tenant, jobId)).isEqualTo(1L);
            assertCanonicalRenderOutput(bucket, port, tenant, principal, token, ffprobe, work,
                    publishedBeforeRestart, sources);

            stopLauncher(launcher);
            launcher = null;
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port, log);
            JsonNode publishedAfterRestart = awaitCanonicalPublished(port, tenant, token, jobId);
            assertThat(publishedAfterRestart.path("job").path("result"))
                    .isEqualTo(publishedBeforeRestart.path("job").path("result"));
            assertRecorderSdkDownload(port, tenant, principal, acknowledgmentA, ffmpeg, work);
            HttpResponse<String> replay = send(port, tenant, token, "POST", "/api/v2/jobs",
                    requestJson, "application/json", null);
            assertThat(replay.statusCode()).as(replay.body()).isEqualTo(202);
            JsonNode replayBody = JSON.readTree(replay.body());
            assertThat(replayBody.path("durableAdmissionReceipt").path("jobId").asString()).isEqualTo(jobId);
            assertThat(replayBody.path("durableAdmissionReceipt").path("replayDisposition").asString())
                    .isEqualTo("SAME_REQUEST_REPLAY");

            // Lose a successful submit response after the durable row is visible, then recover by exact replay.
            String lostAckRequestId = "render-lost-ack-" + run;
            Map<String, Object> lostAckRequest = com.ghatana.media.launcher.MediaCanonicalRenderRequestFixture.resolve(
                    environment, tenant, principal, validProject, revisionId, lostAckRequestId);
            String lostAckRequestJson = JSON.writeValueAsString(lostAckRequest);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id=?",
                    tenant, lostAckRequestId)).isZero();
            postCanonicalRenderAndDropAcknowledgment(
                    port, tenant, token, lostAckRequestId, lostAckRequestJson);

            HttpResponse<String> lostAckReplay = send(port, tenant, token, "POST", "/api/v2/jobs",
                    lostAckRequestJson, "application/json", null);
            assertThat(lostAckReplay.statusCode()).as(lostAckReplay.body()).isEqualTo(202);
            JsonNode lostAckReplayBody = JSON.readTree(lostAckReplay.body());
            JsonNode lostAckReceipt = lostAckReplayBody.path("durableAdmissionReceipt");
            String lostAckJobId = lostAckReceipt.path("jobId").asString();
            assertThat(lostAckJobId).isNotBlank();
            assertThat(lostAckReplayBody.path("outcome").asString()).isEqualTo("REQUEST_ACKNOWLEDGED");
            assertThat(lostAckReplayBody.path("logicalJobId").asString()).isEqualTo(lostAckJobId);
            assertThat(lostAckReceipt.path("requestId").asString()).isEqualTo(lostAckRequestId);
            assertThat(lostAckReceipt.path("requestFingerprint").asString())
                    .isEqualTo(lostAckReplayBody.path("requestFingerprint").asString());
            assertThat(lostAckReceipt.path("replayDisposition").asString()).isEqualTo("SAME_REQUEST_REPLAY");
            JsonNode lostAckPublished;
            try {
                lostAckPublished = awaitCanonicalPublished(port, tenant, token, lostAckJobId);
            } catch (AssertionError failure) {
                throw new AssertionError(failure.getMessage() + "\nPersisted render diagnostics:\n"
                        + canonicalRenderAttemptDiagnostics(tenant, lostAckJobId)
                        + "\nLauncher log:\n" + Files.readString(log), failure);
            }
            JsonNode lostAckJob = lostAckPublished.path("job");
            JsonNode lostAckResult = lostAckJob.path("result").path("recorderRenderResult");
            assertThat(lostAckJob.path("requestId").asString()).isEqualTo(lostAckRequestId);
            assertThat(lostAckJob.path("status").asString()).isEqualTo("COMPLETED");
            assertThat(lostAckJob.path("result").path("outputVersionRefs").size()).isEqualTo(1);
            assertThat(lostAckResult.path("companionArtifacts").size()).isEqualTo(1);
            assertThat(lostAckJob.path("requestFingerprint").asString())
                    .isEqualTo(lostAckReplayBody.path("requestFingerprint").asString());
            assertThat(Instant.parse(lostAckReceipt.path("acceptedAt").asString()))
                    .isEqualTo(Instant.parse(lostAckJob.path("createdAt").asString()));
            assertThat(Instant.parse(lostAckReceipt.path("observationLocation").path("observedAt").asString()))
                    .isEqualTo(Instant.parse(lostAckJob.path("createdAt").asString()));
            assertThat(lostAckReceipt.path("observationLocation").path("jobId").asString())
                    .isEqualTo(lostAckJobId);
            assertThat(lostAckReplayBody.path("sourceSnapshotDigest").asString())
                    .isEqualTo(lostAckResult.path("sourceSnapshotDigest").asString());
            assertThat(lostAckReplayBody.path("renderProfileRef").asString())
                    .isEqualTo(lostAckResult.path("renderProfileRef").asString());
            assertThat(lostAckReplayBody.path("renderProfileVersionRef").asString())
                    .isEqualTo(lostAckResult.path("renderProfileVersionRef").path("profileVersionRef").asString());
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id=?",
                    tenant, lostAckRequestId)).isEqualTo(1L);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=?",
                    tenant, lostAckJobId)).isEqualTo(1L);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempt_outputs WHERE tenant_id=? AND job_id=?",
                    tenant, lostAckJobId)).isEqualTo(2L);

            // Erase the exact published output tree(s) through the owner-reviewed plans, then prove an exact replay
            // preserves the original logical job and cannot regenerate its erased playable or caption artifact.
            String lostAckPlayableId = lostAckResult.path("artifactVersionRef").path("artifactId").asString();
            String lostAckPlayableDigest = lostAckResult.path("contentDigest").asString();
            JsonNode lostAckCaption = lostAckResult.path("companionArtifacts").get(0);
            String lostAckCaptionId = lostAckCaption.path("artifactVersionRef").path("artifactId").asString();
            String lostAckCaptionDigest = lostAckCaption.path("contentDigest").asString();
            assertThat(lostAckPlayableId).isNotBlank();
            assertThat(lostAckCaptionId).isNotBlank().isNotEqualTo(lostAckPlayableId);

            Set<String> erasedArtifactIds = new java.util.LinkedHashSet<>(eraseRecorderArtifactTree(
                    port, tenant, principal, token, lostAckPlayableId, lostAckPlayableDigest,
                    "erase-lost-ack-playable-" + run));
            if (!erasedArtifactIds.contains(lostAckCaptionId)) {
                erasedArtifactIds.addAll(eraseRecorderArtifactTree(
                        port, tenant, principal, token, lostAckCaptionId, lostAckCaptionDigest,
                        "erase-lost-ack-caption-" + run));
            }
            assertThat(erasedArtifactIds).contains(lostAckPlayableId, lostAckCaptionId);
            for (String erasedArtifactId : List.of(lostAckPlayableId, lostAckCaptionId)) {
                HttpResponse<String> erasedContent = send(port, tenant, token, "GET",
                        "/dev/v1/artifacts/" + erasedArtifactId + "/content", "", null, null);
                assertThat(erasedContent.statusCode()).as(erasedContent.body()).isEqualTo(410);
                assertThat(erasedContent.body()).contains("ARTIFACT_ERASED");
            }

            int muxCountBeforeErasedReplay = Files.readAllLines(muxGate.dispatchLog(), StandardCharsets.UTF_8).size();
            HttpResponse<String> erasedOutputReplay = send(port, tenant, token, "POST", "/api/v2/jobs",
                    lostAckRequestJson, "application/json", null);
            assertThat(erasedOutputReplay.statusCode()).as(erasedOutputReplay.body()).isEqualTo(202);
            JsonNode erasedOutputReplayBody = JSON.readTree(erasedOutputReplay.body());
            JsonNode erasedOutputReplayReceipt = erasedOutputReplayBody.path("durableAdmissionReceipt");
            assertThat(erasedOutputReplayReceipt.path("jobId").asString()).isEqualTo(lostAckJobId);
            assertThat(erasedOutputReplayReceipt.path("requestId").asString()).isEqualTo(lostAckRequestId);
            assertThat(erasedOutputReplayReceipt.path("requestFingerprint").asString())
                    .isEqualTo(lostAckReceipt.path("requestFingerprint").asString());
            assertThat(erasedOutputReplayReceipt.path("acceptedAt").asString())
                    .isEqualTo(lostAckReceipt.path("acceptedAt").asString());
            assertThat(erasedOutputReplayReceipt.path("observationLocation"))
                    .isEqualTo(lostAckReceipt.path("observationLocation"));
            assertThat(erasedOutputReplayReceipt.path("replayDisposition").asString()).isEqualTo("SAME_REQUEST_REPLAY");
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id=?",
                    tenant, lostAckRequestId)).isEqualTo(1L);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=?",
                    tenant, lostAckJobId)).isEqualTo(1L);
            HttpResponse<String> erasedOutputReadback = send(port, tenant, token, "GET",
                    "/api/v2/jobs/" + lostAckJobId, "", "application/json", null);
            assertThat(erasedOutputReadback.statusCode()).as(erasedOutputReadback.body()).isEqualTo(200);
            JsonNode erasedOutputObservation = JSON.readTree(erasedOutputReadback.body());
            assertThat(erasedOutputObservation.path("outcome").asString()).isEqualTo("OBSERVED");
            assertThat(erasedOutputObservation.path("job").path("requestId").asString()).isEqualTo(lostAckRequestId);
            assertThat(erasedOutputObservation.path("job").path("requestFingerprint").asString())
                    .isEqualTo(lostAckReceipt.path("requestFingerprint").asString());
            assertThat(erasedOutputObservation.path("job").path("status").asString()).isEqualTo("COMPLETED");
            assertThat(erasedOutputObservation.path("job").path("result").path("disposition").asString())
                    .isEqualTo("RENDER_RESULT_WITHHELD");
            assertThat(erasedOutputObservation.path("job").path("result").has("recorderRenderResult")).isFalse();
            assertThat(erasedOutputObservation.path("job").path("result").has("outputVersionRefs")).isFalse();
            assertThat(erasedOutputObservation.path("readObservation").path("effectFinality").asString())
                    .isEqualTo("OUTPUT_REGISTRATION_UNVERIFIED");
            assertNoAdditionalMuxInvocation(muxGate.dispatchLog(), muxCountBeforeErasedReplay, 3);

            // Commit the required VTT upload, then lose the acknowledgment before result finalization. Restart must
            // reconcile the exact durable MP4/VTT receipts under the same attempt fence without invoking FFmpeg.
            Map<String, Object> uploadAckGateRequest =
                    com.ghatana.media.launcher.MediaCanonicalRenderRequestFixture.resolve(
                            environment, tenant, principal, validProject, revisionId, uploadAckGateRequestId);
            String uploadAckGateRequestJson = JSON.writeValueAsString(uploadAckGateRequest);
            int muxCountBeforeUploadAckGate = Files.readAllLines(muxGate.dispatchLog(), StandardCharsets.UTF_8).size();
            HttpResponse<String> uploadAckGateSubmit = send(port, tenant, token, "POST", "/api/v2/jobs",
                    uploadAckGateRequestJson, "application/json", null);
            assertThat(uploadAckGateSubmit.statusCode()).as(uploadAckGateSubmit.body()).isEqualTo(202);
            JsonNode uploadAckGateAcknowledgment = JSON.readTree(uploadAckGateSubmit.body());
            JsonNode uploadAckGateReceipt = uploadAckGateAcknowledgment.path("durableAdmissionReceipt");
            String uploadAckGateJobId = uploadAckGateReceipt.path("jobId").asString();
            assertThat(uploadAckGateJobId).isNotBlank();
            awaitFileExists(uploadAckGateMarker, launcher, "committed caption upload", 60);
            JsonNode uploadAckGateMarkerValue = JSON.readTree(Files.readString(uploadAckGateMarker));
            assertThat(uploadAckGateMarkerValue.path("state").asString()).isEqualTo("POSTGRES_COMMITTED_RETURNED");
            assertThat(uploadAckGateMarkerValue.path("requestId").asString()).isEqualTo(uploadAckGateRequestId);
            assertThat(uploadAckGateMarkerValue.path("tenantId").asString()).isEqualTo(tenant);

            Map<String, CanonicalOutputUpload> uploadAckGateUploads = assertCanonicalOutputUploadSessions(
                    tenant, principal, uploadAckGateRequestId, uploadAckGateJobId,
                    uploadAckGateAcknowledgment.path("requestFingerprint").asString());
            CanonicalOutputUpload captionUpload = uploadAckGateUploads.get("text/vtt");
            CanonicalOutputUpload playableUpload = uploadAckGateUploads.get("video/mp4");
            assertThat(uploadAckGateMarkerValue.path("uploadId").asString()).isEqualTo(captionUpload.uploadId());
            assertThat(uploadAckGateMarkerValue.path("artifactId").asString()).isEqualTo(captionUpload.artifactId());
            assertThat(playableUpload.artifactId()).isNotBlank();
            assertThat(Files.readAllLines(muxGate.dispatchLog(), StandardCharsets.UTF_8))
                    .hasSize(muxCountBeforeUploadAckGate + 1);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND job_id=? "
                            + "AND status='RUNNING' AND result_json NOT LIKE '%recorderRenderResult%'",
                    tenant, uploadAckGateJobId)).isEqualTo(1L);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=? "
                            + "AND attempt_number=1 AND state='DISPATCHED'", tenant, uploadAckGateJobId))
                    .isEqualTo(1L);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempt_outputs WHERE tenant_id=? AND job_id=?",
                    tenant, uploadAckGateJobId)).isZero();
            HttpResponse<String> uploadAckGateRead = send(port, tenant, token, "GET",
                    "/api/v2/jobs/" + uploadAckGateJobId, "", "application/json", null);
            assertThat(uploadAckGateRead.statusCode()).as(uploadAckGateRead.body()).isEqualTo(200);
            JsonNode uploadAckGateJob = JSON.readTree(uploadAckGateRead.body()).path("job");
            assertThat(uploadAckGateJob.path("status").asString()).isEqualTo("RUNNING");
            assertThat(uploadAckGateJob.path("result").has("recorderRenderResult")).isFalse();
            assertThat(uploadAckGateJob.path("result").has("outputVersionRefs")).isFalse();

            forceKillLauncherAndMuxWrapper(
                    launcher, work.resolve("upload-ack-gate-no-child-wrapper.pid"));
            launcher = null;
            environment.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
            environment.remove("MEDIA_RENDER_UPLOAD_ACK_GATE_MARKER");
            environment.remove("MEDIA_RENDER_UPLOAD_ACK_GATE_REQUEST_ID");
            try (var connection = DriverManager.getConnection(
                         POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var expire = connection.prepareStatement(
                         "UPDATE media_processing_jobs SET lease_expires_at=? "
                                 + "WHERE tenant_id=? AND job_id=? AND status='RUNNING'")) {
                expire.setLong(1, System.currentTimeMillis() - 1);
                expire.setString(2, tenant);
                expire.setString(3, uploadAckGateJobId);
                assertThat(expire.executeUpdate()).isEqualTo(1);
            }

            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port, log);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND job_id=? "
                            + "AND status='OUTCOME_UNKNOWN'", tenant, uploadAckGateJobId))
                    .isEqualTo(1L);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=? "
                            + "AND attempt_number=1 AND state='OUTCOME_UNKNOWN'", tenant, uploadAckGateJobId))
                    .isEqualTo(1L);
            HttpResponse<String> uploadAckGateReplay = send(port, tenant, token, "POST", "/api/v2/jobs",
                    uploadAckGateRequestJson, "application/json", null);
            assertThat(uploadAckGateReplay.statusCode()).as(uploadAckGateReplay.body()).isEqualTo(202);
            JsonNode uploadAckGateReplayBody = JSON.readTree(uploadAckGateReplay.body());
            JsonNode uploadAckGateReplayReceipt = uploadAckGateReplayBody.path("durableAdmissionReceipt");
            assertThat(uploadAckGateReplayReceipt.path("jobId").asString()).isEqualTo(uploadAckGateJobId);
            assertThat(uploadAckGateReplayReceipt.path("requestId").asString()).isEqualTo(uploadAckGateRequestId);
            assertThat(uploadAckGateReplayReceipt.path("requestFingerprint").asString())
                    .isEqualTo(uploadAckGateReceipt.path("requestFingerprint").asString());
            assertThat(uploadAckGateReplayReceipt.path("acceptedAt").asString())
                    .isEqualTo(uploadAckGateReceipt.path("acceptedAt").asString());
            assertThat(uploadAckGateReplayReceipt.path("observationLocation"))
                    .isEqualTo(uploadAckGateReceipt.path("observationLocation"));
            assertThat(uploadAckGateReplayReceipt.path("replayDisposition").asString())
                    .isEqualTo("SAME_REQUEST_REPLAY");
            JsonNode uploadAckGatePublished;
            try {
                uploadAckGatePublished = awaitCanonicalPublished(port, tenant, token, uploadAckGateJobId);
            } catch (AssertionError failure) {
                throw new AssertionError(failure.getMessage() + "\nPersisted render diagnostics:\n"
                        + canonicalRenderAttemptDiagnostics(tenant, uploadAckGateJobId)
                        + "\nLauncher log tail:\n" + boundedLogTail(log), failure);
            }
            assertCanonicalRenderOutput(bucket, port, tenant, principal, token, ffprobe, work,
                    uploadAckGatePublished, sources);
            assertThat(uploadAckGatePublished.path("job").path("jobId").asString()).isEqualTo(uploadAckGateJobId);
            assertThat(uploadAckGatePublished.path("job").path("status").asString()).isEqualTo("COMPLETED");
            assertThat(uploadAckGatePublished.path("job").path("result").path("outputVersionRefs").size())
                    .isEqualTo(1);
            assertThat(uploadAckGatePublished.path("job").path("result").path("recorderRenderResult")
                    .path("companionArtifacts").size()).isEqualTo(1);
            assertCanonicalOutputUploadSessions(tenant, principal, uploadAckGateRequestId, uploadAckGateJobId,
                    uploadAckGateAcknowledgment.path("requestFingerprint").asString());
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=?",
                    tenant, uploadAckGateJobId)).isEqualTo(1L);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempt_outputs WHERE tenant_id=? AND job_id=?",
                    tenant, uploadAckGateJobId)).isEqualTo(2L);
            assertThat(Files.readAllLines(muxGate.dispatchLog(), StandardCharsets.UTF_8))
                    .hasSize(muxCountBeforeUploadAckGate + 1);

            assertThat(countRows("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id=?",
                    tenant, uploadAckGateRequestId)).isEqualTo(1L);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=?",
                    tenant, uploadAckGateJobId)).isEqualTo(1L);
            assertNoAdditionalMuxInvocation(muxGate.dispatchLog(), muxCountBeforeUploadAckGate + 1, 3);

            // A killed encoder after durable dispatch stays UNKNOWN even when the same provider is usable again.
            String encoderOutageRequestId = "render-encoder-outage-" + run;
            Map<String, Object> encoderOutageRequest =
                    com.ghatana.media.launcher.MediaCanonicalRenderRequestFixture.resolve(
                            environment, tenant, principal, validProject, revisionId, encoderOutageRequestId);
            String encoderOutageJson = JSON.writeValueAsString(encoderOutageRequest);
            int muxCountBeforeEncoderOutage = Files.readAllLines(muxGate.dispatchLog(), StandardCharsets.UTF_8).size();
            Files.writeString(muxGate.armed(), "kill-encoder", StandardCharsets.UTF_8);
            HttpResponse<String> encoderOutageSubmit = send(port, tenant, token, "POST", "/api/v2/jobs",
                    encoderOutageJson, "application/json", null);
            assertThat(encoderOutageSubmit.statusCode()).as(encoderOutageSubmit.body()).isEqualTo(202);
            JsonNode encoderOutageReceipt = JSON.readTree(encoderOutageSubmit.body()).path("durableAdmissionReceipt");
            String encoderOutageJobId = encoderOutageReceipt.path("jobId").asString();
            assertThat(encoderOutageJobId).isNotBlank();
            Path encoderKilled = work.resolve("canonical-render-encoder-killed");
            awaitFileExists(encoderKilled, launcher, "encoder termination", 15);
            assertThat(Files.readString(encoderKilled)).isEqualTo("137");
            long encoderOutageDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            JsonNode encoderOutageJob;
            do {
                HttpResponse<String> observed = send(port, tenant, token, "GET",
                        "/api/v2/jobs/" + encoderOutageJobId, "", "application/json", null);
                assertThat(observed.statusCode()).as(observed.body()).isEqualTo(200);
                encoderOutageJob = JSON.readTree(observed.body()).path("job");
                if ("OUTCOME_UNKNOWN".equals(encoderOutageJob.path("status").asString())) break;
                Thread.sleep(50);
            } while (System.nanoTime() < encoderOutageDeadline);
            assertThat(encoderOutageJob.path("status").asString()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(encoderOutageJob.path("failureCode").asString()).isEqualTo("RENDER_OUTCOME_UNKNOWN");
            assertThat(encoderOutageJob.path("result").has("outputVersionRefs")).isFalse();

            Files.delete(muxGate.armed());
            HttpResponse<String> encoderOutageReplay = send(port, tenant, token, "POST", "/api/v2/jobs",
                    encoderOutageJson, "application/json", null);
            assertThat(encoderOutageReplay.statusCode()).as(encoderOutageReplay.body()).isEqualTo(202);
            JsonNode replayedEncoderReceipt = JSON.readTree(encoderOutageReplay.body()).path("durableAdmissionReceipt");
            assertThat(replayedEncoderReceipt.path("jobId").asString()).isEqualTo(encoderOutageJobId);
            assertThat(replayedEncoderReceipt.path("requestFingerprint"))
                    .isEqualTo(encoderOutageReceipt.path("requestFingerprint"));
            assertThat(replayedEncoderReceipt.path("replayDisposition").asString()).isEqualTo("SAME_REQUEST_REPLAY");
            assertNoAdditionalMuxInvocation(muxGate.dispatchLog(), muxCountBeforeEncoderOutage + 1, 3);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=? "
                            + "AND attempt_number=1 AND state='OUTCOME_UNKNOWN'", tenant, encoderOutageJobId))
                    .isEqualTo(1L);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=?",
                    tenant, encoderOutageJobId)).isEqualTo(1L);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempt_outputs "
                    + "WHERE tenant_id=? AND job_id=?", tenant, encoderOutageJobId)).isZero();

            // Crash after the final local mux returns successfully but before the launcher can inspect/upload it.
            String crashRequestId = "render-crash-after-mux-" + run;
            Map<String, Object> crashRequest = com.ghatana.media.launcher.MediaCanonicalRenderRequestFixture.resolve(
                    environment, tenant, principal, validProject, revisionId, crashRequestId);
            String crashRequestJson = JSON.writeValueAsString(crashRequest);
            int priorMuxInvocationCount = Files.exists(muxGate.dispatchLog())
                    ? Files.readAllLines(muxGate.dispatchLog(), StandardCharsets.UTF_8).size() : 0;
            Files.writeString(muxGate.armed(), "hold", StandardCharsets.UTF_8);
            HttpResponse<String> crashSubmit = send(port, tenant, token, "POST", "/api/v2/jobs",
                    crashRequestJson, "application/json", null);
            assertThat(crashSubmit.statusCode()).as(crashSubmit.body()).isEqualTo(202);
            JsonNode crashAck = JSON.readTree(crashSubmit.body());
            JsonNode crashReceipt = crashAck.path("durableAdmissionReceipt");
            String crashJobId = crashReceipt.path("jobId").asString();
            assertThat(crashJobId).isNotBlank();
            awaitFileExists(muxGate.afterMuxMarker(), launcher, "final MP4 mux", 60);
            assertThat(Files.readAllLines(muxGate.dispatchLog(), StandardCharsets.UTF_8))
                    .hasSize(priorMuxInvocationCount + 1);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND job_id=? "
                            + "AND status='RUNNING'", tenant, crashJobId))
                    .isEqualTo(1L);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=? "
                            + "AND attempt_number=1 AND state='DISPATCHED'", tenant, crashJobId))
                    .isEqualTo(1L);
            int crashAttemptNumber;
            long crashAttemptFence;
            try (var connection = DriverManager.getConnection(
                         POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var query = connection.prepareStatement(
                         "SELECT attempt_number,fencing_token FROM media_processing_attempts "
                                 + "WHERE tenant_id=? AND job_id=?")) {
                query.setString(1, tenant);
                query.setString(2, crashJobId);
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    crashAttemptNumber = row.getInt("attempt_number");
                    crashAttemptFence = row.getLong("fencing_token");
                    assertThat(row.next()).isFalse();
                }
            }
            assertThat(crashAttemptNumber).isEqualTo(1);
            String crashFingerprint = crashAck.path("requestFingerprint").asString();
            assertThat(crashFingerprint).startsWith("sha256:");
            String crashFingerprintHex = crashFingerprint.substring("sha256:".length());
            assertThat(crashFingerprintHex).matches("[0-9a-f]{64}");
            String playableUploadKey = com.ghatana.media.runtime.MediaRecorderRenderContracts
                    .renderOutputUploadIdempotencyKey(tenant, crashJobId, crashRequestId, crashFingerprintHex,
                            crashAttemptNumber, crashAttemptFence, "final-playable-recording");
            String captionUploadKey = com.ghatana.media.runtime.MediaRecorderRenderContracts
                    .renderCompanionUploadIdempotencyKey(tenant, crashJobId, crashRequestId, crashFingerprintHex,
                            crashAttemptNumber, crashAttemptFence, "final-playable-recording",
                            com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifactKind
                                    .CAPTION_WEBVTT_SIDECAR);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempt_outputs "
                            + "WHERE tenant_id=? AND job_id=?", tenant, crashJobId))
                    .isZero();
            assertThat(countRows("SELECT COUNT(*) FROM media_upload_sessions WHERE tenant_id=? AND idempotency_key=?",
                    tenant, playableUploadKey)).isZero();
            assertThat(countRows("SELECT COUNT(*) FROM media_upload_sessions WHERE tenant_id=? AND idempotency_key=?",
                    tenant, captionUploadKey)).isZero();

            forceKillLauncherAndMuxWrapper(launcher, muxGate.wrapperPid());
            launcher = null;
            try (var connection = DriverManager.getConnection(
                         POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var expire = connection.prepareStatement(
                         "UPDATE media_processing_jobs SET lease_expires_at=? "
                                 + "WHERE tenant_id=? AND job_id=? AND status='RUNNING'")) {
                expire.setLong(1, System.currentTimeMillis() - 1);
                expire.setString(2, tenant);
                expire.setString(3, crashJobId);
                assertThat(expire.executeUpdate()).isEqualTo(1);
            }

            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port, log);
            HttpResponse<String> unknownResponse = send(port, tenant, token, "GET",
                    "/api/v2/jobs/" + crashJobId, "", "application/json", null);
            assertThat(unknownResponse.statusCode()).as(unknownResponse.body()).isEqualTo(200);
            JsonNode unknownReadback = JSON.readTree(unknownResponse.body());
            assertThat(unknownReadback.path("job").path("status").asString()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(unknownReadback.path("job").path("result").has("recorderRenderResult")).isFalse();
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=? "
                            + "AND attempt_number=1 AND state='OUTCOME_UNKNOWN'", tenant, crashJobId))
                    .isEqualTo(1L);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempt_outputs "
                            + "WHERE tenant_id=? AND job_id=?", tenant, crashJobId))
                    .isZero();
            assertThat(countRows("SELECT COUNT(*) FROM media_upload_sessions WHERE tenant_id=? AND idempotency_key=?",
                    tenant, playableUploadKey)).isZero();
            assertThat(countRows("SELECT COUNT(*) FROM media_upload_sessions WHERE tenant_id=? AND idempotency_key=?",
                    tenant, captionUploadKey)).isZero();

            HttpResponse<String> crashReplay = send(port, tenant, token, "POST", "/api/v2/jobs",
                    crashRequestJson, "application/json", null);
            assertThat(crashReplay.statusCode()).as(crashReplay.body()).isEqualTo(202);
            JsonNode crashReplayBody = JSON.readTree(crashReplay.body());
            JsonNode crashReplayReceipt = crashReplayBody.path("durableAdmissionReceipt");
            assertThat(crashReplayReceipt.path("jobId").asString()).isEqualTo(crashJobId);
            assertThat(crashReplayReceipt.path("requestId").asString()).isEqualTo(crashRequestId);
            assertThat(crashReplayReceipt.path("requestFingerprint").asString())
                    .isEqualTo(crashReceipt.path("requestFingerprint").asString());
            assertThat(crashReplayReceipt.path("acceptedAt").asString())
                    .isEqualTo(crashReceipt.path("acceptedAt").asString());
            assertThat(crashReplayReceipt.path("observationLocation"))
                    .isEqualTo(crashReceipt.path("observationLocation"));
            assertThat(crashReplayReceipt.path("replayDisposition").asString()).isEqualTo("SAME_REQUEST_REPLAY");
            HttpResponse<String> crashReplayRead = send(port, tenant, token, "GET",
                    "/api/v2/jobs/" + crashJobId, "", "application/json", null);
            assertThat(crashReplayRead.statusCode()).as(crashReplayRead.body()).isEqualTo(200);
            JsonNode crashReplayObservation = JSON.readTree(crashReplayRead.body());
            assertThat(crashReplayObservation.path("job").path("status").asString())
                    .isEqualTo("OUTCOME_UNKNOWN");
            assertThat(crashReplayObservation.path("job").path("result").has("recorderRenderResult")).isFalse();
            assertThat(crashReplayObservation.path("job").path("result").has("outputVersionRefs")).isFalse();
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND job_id=? "
                            + "AND status='OUTCOME_UNKNOWN'", tenant, crashJobId))
                    .isEqualTo(1L);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=?",
                    tenant, crashJobId)).isEqualTo(1L);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempt_outputs "
                            + "WHERE tenant_id=? AND job_id=?", tenant, crashJobId))
                    .isZero();
            assertThat(countRows("SELECT COUNT(*) FROM media_upload_sessions WHERE tenant_id=? AND idempotency_key=?",
                    tenant, playableUploadKey)).isZero();
            assertThat(countRows("SELECT COUNT(*) FROM media_upload_sessions WHERE tenant_id=? AND idempotency_key=?",
                    tenant, captionUploadKey)).isZero();
            assertNoAdditionalMuxInvocation(muxGate.dispatchLog(), priorMuxInvocationCount + 1, 3);
            Files.deleteIfExists(muxGate.armed());

            // Crash after durable LOCAL_RENDER attempt start but while the first read-only source probe is blocked.
            String preDispatchRequestId = "render-crash-before-dispatch-" + run;
            Map<String, Object> preDispatchRequest =
                    com.ghatana.media.launcher.MediaCanonicalRenderRequestFixture.resolve(
                            environment, tenant, principal, validProject, revisionId, preDispatchRequestId);
            assertThat(JSON.valueToTree(preDispatchRequest).path("resourceBudget").path("maximumAttempts").asInt())
                    .isEqualTo(1);
            String preDispatchRequestJson = JSON.writeValueAsString(preDispatchRequest);
            int preDispatchProbeCountBefore = Files.exists(probeGate.invocationLog())
                    ? Files.readAllLines(probeGate.invocationLog(), StandardCharsets.UTF_8).size() : 0;
            int preDispatchMuxCountBefore = Files.readAllLines(muxGate.dispatchLog(), StandardCharsets.UTF_8).size();
            Files.writeString(probeGate.armed(), "hold", StandardCharsets.UTF_8);
            HttpResponse<String> preDispatchSubmit = send(port, tenant, token, "POST", "/api/v2/jobs",
                    preDispatchRequestJson, "application/json", null);
            assertThat(preDispatchSubmit.statusCode()).as(preDispatchSubmit.body()).isEqualTo(202);
            JsonNode preDispatchAck = JSON.readTree(preDispatchSubmit.body());
            JsonNode preDispatchReceipt = preDispatchAck.path("durableAdmissionReceipt");
            String preDispatchJobId = preDispatchReceipt.path("jobId").asString();
            assertThat(preDispatchJobId).isNotBlank();
            awaitFileExists(probeGate.startedMarker(), launcher, "render source probe", 60);
            assertThat(Files.readAllLines(probeGate.invocationLog(), StandardCharsets.UTF_8))
                    .hasSize(preDispatchProbeCountBefore + 1);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND job_id=? "
                            + "AND status='RUNNING'", tenant, preDispatchJobId))
                    .isEqualTo(1L);
            HttpResponse<String> preDispatchRead = send(port, tenant, token, "GET",
                    "/api/v2/jobs/" + preDispatchJobId, "", "application/json", null);
            assertThat(preDispatchRead.statusCode()).as(preDispatchRead.body()).isEqualTo(200);
            JsonNode preDispatchJob = JSON.readTree(preDispatchRead.body()).path("job");
            assertThat(preDispatchJob.path("status").asString()).isEqualTo("RUNNING");
            assertThat(preDispatchJob.path("result").has("recorderRenderResult")).isFalse();
            assertThat(preDispatchJob.path("result").has("outputVersionRefs")).isFalse();
            int preDispatchAttemptNumber;
            long preDispatchAttemptFence;
            try (var connection = DriverManager.getConnection(
                         POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var query = connection.prepareStatement(
                         "SELECT attempt_number,fencing_token,state,observation_json FROM media_processing_attempts "
                                 + "WHERE tenant_id=? AND job_id=?")) {
                query.setString(1, tenant);
                query.setString(2, preDispatchJobId);
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    preDispatchAttemptNumber = row.getInt("attempt_number");
                    preDispatchAttemptFence = row.getLong("fencing_token");
                    assertThat(row.getString("state")).isEqualTo("DISPATCH_INTENDED");
                    assertThat(row.getString("observation_json"))
                            .contains("media.recorder.local-render-dispatch.v1")
                            .contains("DISPATCH_INTENDED");
                    assertThat(row.next()).isFalse();
                }
            }
            assertThat(preDispatchAttemptNumber).isEqualTo(1);
            String preDispatchFingerprint = preDispatchAck.path("requestFingerprint").asString();
            assertThat(preDispatchFingerprint).startsWith("sha256:");
            String preDispatchFingerprintHex = preDispatchFingerprint.substring("sha256:".length());
            assertThat(preDispatchFingerprintHex).matches("[0-9a-f]{64}");
            String preDispatchPlayableKey = com.ghatana.media.runtime.MediaRecorderRenderContracts
                    .renderOutputUploadIdempotencyKey(tenant, preDispatchJobId, preDispatchRequestId,
                            preDispatchFingerprintHex, preDispatchAttemptNumber, preDispatchAttemptFence,
                            "final-playable-recording");
            String preDispatchCaptionKey = com.ghatana.media.runtime.MediaRecorderRenderContracts
                    .renderCompanionUploadIdempotencyKey(tenant, preDispatchJobId, preDispatchRequestId,
                            preDispatchFingerprintHex, preDispatchAttemptNumber, preDispatchAttemptFence,
                            "final-playable-recording",
                            com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifactKind
                                    .CAPTION_WEBVTT_SIDECAR);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempt_outputs "
                            + "WHERE tenant_id=? AND job_id=?", tenant, preDispatchJobId))
                    .isZero();
            assertThat(countRows("SELECT COUNT(*) FROM media_upload_sessions WHERE tenant_id=? AND idempotency_key=?",
                    tenant, preDispatchPlayableKey)).isZero();
            assertThat(countRows("SELECT COUNT(*) FROM media_upload_sessions WHERE tenant_id=? AND idempotency_key=?",
                    tenant, preDispatchCaptionKey)).isZero();
            assertThat(Files.readAllLines(muxGate.dispatchLog(), StandardCharsets.UTF_8))
                    .hasSize(preDispatchMuxCountBefore);

            forceKillLauncherAndMuxWrapper(launcher, probeGate.wrapperPid());
            launcher = null;
            try (var connection = DriverManager.getConnection(
                         POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var expire = connection.prepareStatement(
                         "UPDATE media_processing_jobs SET lease_expires_at=? "
                                 + "WHERE tenant_id=? AND job_id=? AND status='RUNNING'")) {
                expire.setLong(1, System.currentTimeMillis() - 1);
                expire.setString(2, tenant);
                expire.setString(3, preDispatchJobId);
                assertThat(expire.executeUpdate()).isEqualTo(1);
            }

            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port, log);
            HttpResponse<String> noEffectRead = send(port, tenant, token, "GET",
                    "/api/v2/jobs/" + preDispatchJobId, "", "application/json", null);
            assertThat(noEffectRead.statusCode()).as(noEffectRead.body()).isEqualTo(200);
            JsonNode noEffectJob = JSON.readTree(noEffectRead.body()).path("job");
            assertThat(noEffectJob.path("status").asString()).isEqualTo("FAILED");
            assertThat(noEffectJob.path("failureCode").asString()).isEqualTo("RENDER_NO_EFFECT_PROVEN");
            assertThat(noEffectJob.path("result").has("recorderRenderResult")).isFalse();
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=? "
                            + "AND attempt_number=1 AND state='NO_EFFECT_PROVEN'", tenant, preDispatchJobId))
                    .isEqualTo(1L);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempt_outputs "
                            + "WHERE tenant_id=? AND job_id=?", tenant, preDispatchJobId))
                    .isZero();
            assertThat(countRows("SELECT COUNT(*) FROM media_upload_sessions WHERE tenant_id=? AND idempotency_key=?",
                    tenant, preDispatchPlayableKey)).isZero();
            assertThat(countRows("SELECT COUNT(*) FROM media_upload_sessions WHERE tenant_id=? AND idempotency_key=?",
                    tenant, preDispatchCaptionKey)).isZero();

            HttpResponse<String> noEffectReplay = send(port, tenant, token, "POST", "/api/v2/jobs",
                    preDispatchRequestJson, "application/json", null);
            assertThat(noEffectReplay.statusCode()).as(noEffectReplay.body()).isEqualTo(202);
            JsonNode noEffectReplayReceipt = JSON.readTree(noEffectReplay.body()).path("durableAdmissionReceipt");
            assertThat(noEffectReplayReceipt.path("jobId").asString()).isEqualTo(preDispatchJobId);
            assertThat(noEffectReplayReceipt.path("replayDisposition").asString()).isEqualTo("SAME_REQUEST_REPLAY");
            HttpResponse<String> noEffectReplayRead = send(port, tenant, token, "GET",
                    "/api/v2/jobs/" + preDispatchJobId, "", "application/json", null);
            assertThat(noEffectReplayRead.statusCode()).as(noEffectReplayRead.body()).isEqualTo(200);
            JsonNode noEffectReplayJob = JSON.readTree(noEffectReplayRead.body()).path("job");
            assertThat(noEffectReplayJob.path("status").asString()).isEqualTo("FAILED");
            assertThat(noEffectReplayJob.path("failureCode").asString()).isEqualTo("RENDER_NO_EFFECT_PROVEN");
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=?",
                    tenant, preDispatchJobId)).isEqualTo(1L);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempt_outputs "
                            + "WHERE tenant_id=? AND job_id=?", tenant, preDispatchJobId))
                    .isZero();
            assertThat(countRows("SELECT COUNT(*) FROM media_upload_sessions WHERE tenant_id=? AND idempotency_key=?",
                    tenant, preDispatchPlayableKey)).isZero();
            assertThat(countRows("SELECT COUNT(*) FROM media_upload_sessions WHERE tenant_id=? AND idempotency_key=?",
                    tenant, preDispatchCaptionKey)).isZero();
            assertThat(Files.readAllLines(muxGate.dispatchLog(), StandardCharsets.UTF_8))
                    .hasSize(preDispatchMuxCountBefore);
            assertNoAdditionalMuxInvocation(muxGate.dispatchLog(), preDispatchMuxCountBefore, 3);
            assertThat(Files.readAllLines(probeGate.invocationLog(), StandardCharsets.UTF_8))
                    .hasSize(preDispatchProbeCountBefore + 1);
            Files.deleteIfExists(probeGate.armed());

            Map<String, Object> conflictingBody = new LinkedHashMap<>(requestBody);
            conflictingBody.put("purposeRef", "purpose-render-conflict-" + run);
            HttpResponse<String> conflict = send(port, tenant, token, "POST", "/api/v2/jobs",
                    JSON.writeValueAsString(conflictingBody), "application/json", null);
            assertThat(conflict.statusCode()).as(conflict.body()).isEqualTo(422);
            assertThat(JSON.readTree(conflict.body()).path("error").path("code").asString())
                    .isEqualTo("IDEMPOTENCY_CONFLICT");

            try (AutoCloseable installed = TestAwsStateInstall.install(environment);
                 PostgresqlMediaSourceRightsAdministration rights = new PostgresqlMediaSourceRightsAdministration()) {
                RecorderSource revoked = sources.get("narration");
                assertThat(rights.revoke(tenant, revoked.artifactId(), revoked.versionId(),
                        new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(tenant, principal, Instant.now()),
                        "canonical-render-revoke-" + run)).isPresent();
            }
            HttpResponse<String> withheldResponse = send(port, tenant, token, "GET",
                    "/api/v2/jobs/" + jobId, "", "application/json", null);
            assertThat(withheldResponse.statusCode()).as(withheldResponse.body()).isEqualTo(200);
            JsonNode withheld = JSON.readTree(withheldResponse.body());
            assertThat(withheld.path("job").path("result").path("disposition").asString())
                    .isEqualTo("RENDER_RESULT_WITHHELD");
            assertThat(withheld.path("job").path("result").has("recorderRenderResult")).isFalse();
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=?",
                    tenant, jobId)).isEqualTo(1L);

            HttpResponse<String> revokedReplay = send(port, tenant, token, "POST", "/api/v2/jobs",
                    requestJson, "application/json", null);
            assertThat(revokedReplay.statusCode()).as(revokedReplay.body()).isEqualTo(422);
            assertThat(JSON.readTree(revokedReplay.body()).path("error").path("code").asString())
                    .isEqualTo("SOURCE_RIGHTS_NOT_ADMITTED");
            HttpResponse<String> lostAckRevokedReplay = send(port, tenant, token, "POST", "/api/v2/jobs",
                    lostAckRequestJson, "application/json", null);
            assertThat(lostAckRevokedReplay.statusCode()).as(lostAckRevokedReplay.body()).isEqualTo(422);
            assertThat(JSON.readTree(lostAckRevokedReplay.body()).path("error").path("code").asString())
                    .isEqualTo("SOURCE_RIGHTS_NOT_ADMITTED");
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=?",
                    tenant, jobId)).isEqualTo(1L);
            assertThat(countRows("SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=?",
                    tenant, lostAckJobId)).isEqualTo(1L);
            assertNoAdditionalMuxInvocation(muxGate.dispatchLog(), priorMuxInvocationCount + 1, 3);
        } finally {
            try {
                try {
                    if (launcher != null && Files.exists(probeGate.armed())) {
                        forceKillLauncherAndMuxWrapper(launcher, probeGate.wrapperPid());
                    } else if (launcher != null && Files.exists(muxGate.armed())) {
                        forceKillLauncherAndMuxWrapper(launcher, muxGate.wrapperPid());
                    } else if (launcher != null && launcher.isAlive()) {
                        stopLauncher(launcher);
                    }
                } finally {
                    Files.deleteIfExists(probeGate.armed());
                    Files.deleteIfExists(muxGate.armed());
                }
            } finally {
                try { dropSchema(schema); }
                finally {
                    try { deleteBucket(bucket); }
                    finally {
                        try { Files.deleteIfExists(log); }
                        finally {
                            try { deleteTree(work); }
                            finally { deleteTree(services); }
                        }
                    }
                }
            }
        }
    }

    @Test
    void devOnlyCliResumesPartialOpenUploadFromSameIdempotencyKeyAfterLauncherRestart() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-cli-resume-" + run;
        String principal = "media-dev-owner-" + run;
        String bucket = "media-cli-resume-" + run;
        String uploadKey = "cli-resume-" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-cli-resume-services-");
        Path log = Files.createTempFile("media-cli-resume-process-", ".log");
        Path source = Files.createTempFile("media-cli-resume-source-", ".wav");
        Path trace = Files.createTempFile("media-cli-resume-trace-", ".jsonl");
        Path preload = Files.createTempFile("media-cli-resume-fetch-trace-", ".mjs");
        Process launcher = null;
        try {
            try (S3Client s3 = s3()) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = environment(bucket, port);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);

            byte[] bytes = syntheticWav(3);
            Files.write(source, bytes, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            String fileName = source.getFileName().toString();
            String digest = sha256(bytes);
            String token = issueDevToken(tenant, principal);
            String beginRequest = """
                    {"tenantId":"%s","principalId":"%s","fileName":"%s",
                     "contentType":"audio/wav","expectedSizeBytes":%d,"expectedSha256":"%s",
                     "classification":"INTERNAL","retention":"P30D","metadata":{}}
                    """.formatted(tenant, principal, fileName, bytes.length, digest);
            HttpResponse<String> begin = send(port, tenant, token, "POST", "/api/v1/artifacts/uploads",
                    beginRequest, "application/json", uploadKey);
            assertThat(begin.statusCode()).as(begin.body()).isEqualTo(201);
            JsonNode begun = JSON.readTree(begin.body());
            String uploadId = begun.path("uploadId").asString();
            assertThat(uploadId).isNotBlank();

            int prefixBytes = 128;
            List<byte[]> prefixChunks = List.of(
                    Arrays.copyOfRange(bytes, 0, 64), Arrays.copyOfRange(bytes, 64, prefixBytes));
            int received = 0;
            for (int index = 0; index < prefixChunks.size(); index++) {
                byte[] chunk = prefixChunks.get(index);
                HttpResponse<String> ack = sendBytes(port, tenant, token, "PUT",
                        "/api/v1/artifacts/uploads/" + uploadId + "/chunks/" + index, chunk);
                assertThat(ack.statusCode()).as(ack.body()).isEqualTo(200);
                received += chunk.length;
                assertThat(JSON.readTree(ack.body()).path("bytesReceived").asLong()).isEqualTo(received);
            }
            assertThat(received).isEqualTo(prefixBytes);

            stopLauncher(launcher);
            launcher = null;
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            HttpResponse<String> recoveredOpenSession = send(port, tenant, token, "GET",
                    "/api/v1/artifacts/uploads/" + uploadId, "", "application/json", null);
            assertThat(recoveredOpenSession.statusCode()).as(recoveredOpenSession.body()).isEqualTo(200);
            JsonNode recoveredOpen = JSON.readTree(recoveredOpenSession.body());
            assertThat(recoveredOpen.path("uploadId").asString()).isEqualTo(uploadId);
            assertThat(recoveredOpen.path("status").asString()).isEqualTo("OPEN");
            assertThat(recoveredOpen.path("bytesReceived").asLong()).isEqualTo(prefixBytes);
            assertThat(recoveredOpen.path("nextChunkIndex").asInt()).isEqualTo(2);

            Files.writeString(preload, """
                    import { appendFileSync } from 'node:fs';
                    const originalFetch = globalThis.fetch;
                    globalThis.fetch = async (input, init = {}) => {
                      const response = await originalFetch(input, init);
                      const url = new URL(typeof input === 'string' ? input : input.url);
                      const headers = new Headers(init.headers);
                      appendFileSync(process.env.MEDIA_CLI_UPLOAD_TRACE, JSON.stringify({
                        method: init.method ?? 'GET', path: url.pathname,
                        idempotencyKey: headers.get('idempotency-key'), status: response.status,
                      }) + '\\n');
                      return response;
                    };
                    """);
            JsonNode output = runRealHostDevCliWithTrace(tenant, principal, port, token,
                    List.of("artifact", "upload", "--file", source.toString(),
                            "--content-type", "audio/wav", "--classification", "INTERNAL",
                            "--retention", "P30D", "--idempotency-key", uploadKey),
                    preload, trace);
            JsonNode artifact = output.path("artifact");
            String artifactId = artifact.path("artifactId").asString();
            assertThat(artifactId).isNotBlank();
            assertThat(artifact.path("tenantId").asString()).isEqualTo(tenant);
            assertThat(artifact.path("principalId").asString()).isEqualTo(principal);
            assertThat(artifact.path("sizeBytes").asLong()).isEqualTo(bytes.length);
            assertThat(artifact.path("sha256").asString()).isEqualTo(digest);

            List<JsonNode> traceEntries = Files.readAllLines(trace, StandardCharsets.UTF_8).stream()
                    .map(line -> {
                        try { return JSON.readTree(line); }
                        catch (Exception error) { throw new AssertionError("Invalid CLI HTTP trace", error); }
                    }).toList();
            assertThat(traceEntries.stream().map(entry -> entry.path("method").asString() + " "
                    + entry.path("path").asString()).toList()).containsExactly(
                    "GET /dev/v1/artifact-upload-policy",
                    "POST /api/v1/artifacts/uploads",
                    "PUT /api/v1/artifacts/uploads/" + uploadId + "/chunks/2",
                    "GET /api/v1/artifacts/uploads/" + uploadId,
                    "POST /api/v1/artifacts/uploads/" + uploadId + "/complete",
                    // The CLI reads the completed artifact back and compares it with the completion
                    // result before reporting success (cli.ts durable readback).
                    "GET /api/v1/artifacts/" + artifactId);
            assertThat(traceEntries.get(1).path("idempotencyKey").asString()).isEqualTo(uploadKey);
            assertThat(traceEntries.stream().filter(entry -> entry.path("path").asString().endsWith("/complete")))
                    .hasSize(1);

            HttpResponse<String> completedSessionRead = send(port, tenant, token, "GET",
                    "/api/v1/artifacts/uploads/" + uploadId, "", "application/json", null);
            assertThat(completedSessionRead.statusCode()).as(completedSessionRead.body()).isEqualTo(200);
            JsonNode completedSession = JSON.readTree(completedSessionRead.body());
            assertThat(completedSession.path("status").asString()).isEqualTo("COMPLETED");
            assertThat(completedSession.path("bytesReceived").asLong()).isEqualTo(bytes.length);
            assertThat(completedSession.path("nextChunkIndex").asInt()).isEqualTo(3);
            assertThat(countRows("SELECT COUNT(*) FROM media_artifacts WHERE tenant_id=? AND artifact_id=?",
                    tenant, artifactId)).isEqualTo(1L);
            assertS3ArtifactBytes(bucket, artifactId, bytes, port, tenant, principal, token);
        } finally {
            try {
                if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            } finally {
                Files.deleteIfExists(log);
                Files.deleteIfExists(source);
                Files.deleteIfExists(trace);
                Files.deleteIfExists(preload);
                deleteBucket(bucket);
                deleteTree(services);
            }
        }
    }

    @Test
    void pinnedRecorderMuxPreviewUploadsThroughPublicSdkAndSurvivesHostRestart() throws Exception {
        String ffmpegValue = System.getenv("GHATANA_MEDIA_FFMPEG");
        String ffprobeValue = System.getenv("GHATANA_MEDIA_FFPROBE");
        Assumptions.assumeTrue(ffmpegValue != null && !ffmpegValue.isBlank()
                        && ffprobeValue != null && !ffprobeValue.isBlank(),
                "Provision the source-pinned FFmpeg 8.1.2 test pair and set GHATANA_MEDIA_FFMPEG/FFPROBE");

        Path repoRoot = mediaRepoRoot();
        Path ffmpeg = Path.of(ffmpegValue).toRealPath();
        Path ffprobe = Path.of(ffprobeValue).toRealPath();
        assertThat(ffmpeg.getParent()).as("FFmpeg and FFprobe must come from one verified release").isEqualTo(ffprobe.getParent());
        JsonNode codecProvision = JSON.readTree(Files.readString(ffmpeg.getParent().resolve("PROVISION.json")));
        assertThat(codecProvision.path("schemaVersion").asString()).isEqualTo("ghatana.media.test-codecs.v1");
        assertThat(codecProvision.path("release").asString()).isEqualTo("v8.1.2-27");
        assertThat(codecProvision.path("disposition").asString())
                .isEqualTo("DEVELOPMENT_TEST_ONLY_NOT_RUNTIME_OR_RELEASE");
        assertThat(codecProvision.path("archiveSha256").asString()).isEqualTo(expectedCodecArchiveDigest());
        assertThat(codecProvision.path("binarySha256").path("ffmpeg").asString()).isEqualTo(sha256(Files.readAllBytes(ffmpeg)));
        assertThat(codecProvision.path("binarySha256").path("ffprobe").asString()).isEqualTo(sha256(Files.readAllBytes(ffprobe)));

        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-recorder-" + run;
        String principal = "media-dev-owner-" + run;
        String bucket = "media-dev-recorder-" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-recorder-services-");
        Path recorderOutput = Files.createTempDirectory("media-dev-recorder-output-");
        Path log = Files.createTempFile("media-dev-recorder-process-", ".log");
        Process launcher = null;
        try {
            RecorderPreview preview = createRecorderPreview(repoRoot, recorderOutput, ffmpeg, ffprobe);
            byte[] previewBytes = Files.readAllBytes(preview.video());
            assertThat(sha256(previewBytes)).isEqualTo(preview.manifest().path("output").path("sha256").asString());
            assertThat(preview.manifest().path("kind").asString()).isEqualTo("LOCAL_PREVIEW_ONLY");
            assertThat(preview.manifest().path("source").path("kind").asString()).isEqualTo("SYNTHETIC_FIXTURE");
            assertThat(preview.manifest().path("output").path("contentType").asString()).isEqualTo("video/mp4");
            assertThat(preview.manifest().path("output").path("ffprobe").path("independentlyDecoded").asBoolean()).isTrue();
            assertThat(preview.manifest().path("output").path("ffprobe").path("videoFrames").asInt()).isEqualTo(30);
            assertThat(preview.manifest().path("output").path("ffprobe").path("subtitleTrackCount").asInt()).isEqualTo(1);

            try (S3Client s3 = s3()) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = environment(bucket, port);
            environment.put("MEDIA_DEV_RENDER_FFMPEG", ffmpeg.toString());
            environment.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe.toString());
            environment.put("MEDIA_DEV_FFMPEG_JOB_SPOOL", services.resolve("ffmpeg-job-spool").toString());
            String token = issueDevToken(tenant, principal);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);

            // The same public Node SDK consumer used by the runnable example uploads
            // the actual muxed MP4; its mock contract test is not used here.
            JsonNode sdkRun = runHeadlessSdkExample(
                    tenant, principal, token, port, preview.video(), "video/mp4", null, null, null);
            JsonNode artifactSummary = sdkRun.path("artifact");
            String artifactId = artifactSummary.path("artifactId").asString();
            String requestId = sdkRun.path("job").path("requestId").asString();
            String jobId = sdkRun.path("job").path("jobId").asString();
            assertThat(artifactId).isNotBlank();
            assertThat(requestId).isNotBlank();
            assertThat(jobId).isNotBlank();
            assertThat(artifactSummary.path("contentType").asString()).isEqualTo("video/mp4");
            assertThat(artifactSummary.path("sizeBytes").asLong()).isEqualTo(previewBytes.length);
            assertThat(artifactSummary.path("sha256").asString()).isEqualTo(sha256(previewBytes));
            assertS3ArtifactBytes(bucket, artifactId, previewBytes, port, tenant, principal, token);

            JsonNode jobBeforeRestart = awaitCompletedJob(port, tenant, token, jobId, requestId);
            assertThat(jobBeforeRestart.path("artifactId").asString()).isEqualTo(artifactId);
            assertThat(jobBeforeRestart.path("requestId").asString()).isEqualTo(requestId);
            assertThat(jobBeforeRestart.path("providerId").asString()).isEqualTo("local-ffmpeg-transcode");
            assertThat(jobBeforeRestart.path("result").path("transcodeResult").path("artifactType").asString())
                    .isEqualTo("DELIVERY_PACKAGE");

            stopLauncher(launcher);
            launcher = null;
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);

            HttpResponse<String> artifactAfterRestart = send(port, tenant, token, "GET",
                    "/api/v1/artifacts/" + artifactId, "", "application/json", null);
            assertThat(artifactAfterRestart.statusCode()).as(artifactAfterRestart.body()).isEqualTo(200);
            JsonNode artifactReadback = JSON.readTree(artifactAfterRestart.body());
            assertThat(artifactReadback.path("tenantId").asString()).isEqualTo(tenant);
            assertThat(artifactReadback.path("principalId").asString()).isEqualTo(principal);
            assertThat(artifactReadback.path("sizeBytes").asLong()).isEqualTo(previewBytes.length);
            assertThat(artifactReadback.path("sha256").asString()).isEqualTo(sha256(previewBytes));
            assertS3ArtifactBytes(bucket, artifactId, previewBytes, port, tenant, principal, token);

            JsonNode jobAfterRestart = awaitCompletedJob(port, tenant, token, jobId, requestId);
            assertThat(jobAfterRestart.path("tenantId").asString()).isEqualTo(tenant);
            assertThat(jobAfterRestart.path("principalId").asString()).isEqualTo(principal);
            assertThat(jobAfterRestart.path("artifactId").asString()).isEqualTo(artifactId);
            assertThat(jobAfterRestart.path("requestId").asString()).isEqualTo(requestId);
            assertThat(jobAfterRestart.path("status").asString()).isEqualTo("COMPLETED");
            assertThat(jobAfterRestart.path("result")).isEqualTo(jobBeforeRestart.path("result"));
            assertThat(jobAfterRestart.path("result").path("transcodeResult").path("artifactType").asString())
                    .isEqualTo("DELIVERY_PACKAGE");
        } finally {
            try {
                if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            } finally {
                try { Files.deleteIfExists(log); }
                finally {
                    try { deleteBucket(bucket); }
                    finally {
                        deleteTree(services);
                        deleteTree(recorderOutput);
                    }
                }
            }
        }
    }

    private static String issueDevToken(String tenant, String principal) throws Exception {
        Path repoRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (!Files.isRegularFile(repoRoot.resolve("scripts/media-dev-identity-token.mjs"))) {
            repoRoot = repoRoot.getParent();
            if (repoRoot == null) throw new AssertionError("Could not locate the Media DEV_ONLY token issuer");
        }
        List<String> permissions = new ArrayList<>(List.of(
                "media:artifact:create", "media:artifact:write", "media:artifact:read",
                "media:job:create", "media:job:read", "media:project:dev:read"));
        return mintDevToken(repoRoot, tenant, principal, permissions, 120);
    }

    private static String issueReadOnlyDevToken(String tenant, String principal, boolean jobRead) throws Exception {
        Path repoRoot = mediaRepoRoot();
        List<String> permissions = jobRead
                ? List.of("media:project:dev:read", "media:job:read")
                : List.of("media:project:dev:read");
        return mintDevToken(repoRoot, tenant, principal, permissions, 300);
    }

    private static String issueArtifactReadOnlyDevToken(String tenant, String principal) throws Exception {
        return mintDevToken(mediaRepoRoot(), tenant, principal, List.of("media:artifact:read"), 300);
    }

    private static String issueJobReadOnlyDevToken(String tenant, String principal) throws Exception {
        return mintDevToken(mediaRepoRoot(), tenant, principal, List.of("media:job:read"), 300);
    }

    private static String issueRecorderRenderDevToken(String tenant, String principal) throws Exception {
        return mintDevToken(mediaRepoRoot(), tenant, principal, List.of(
                "media:artifact:create", "media:artifact:write", "media:artifact:read",
                "media:job:create", "media:job:read", "media:project:dev:create",
                "media:project:dev:read", "media:project:dev:write"), 300);
    }

    private static RecorderSource uploadRecorderSource(
            int port, String tenant, String principal, String token, String run,
            String fileName, String contentType, byte[] bytes, long durationTicks) throws Exception {
        String digest = sha256(bytes);
        String clockEvidence = "fixture-clock-evidence-" + run + "-" + fileName.replaceAll("[^A-Za-z0-9._-]", "_");
        Map<String, Object> metadata = Map.of(
                "sourceClockId", "fixture-clock-" + run + "-" + fileName.replaceAll("[^A-Za-z0-9._-]", "_"),
                "sourceClockMappingEvidenceRef", clockEvidence,
                "sourceClockTicksPerSecond", 1_000,
                "sourceDurationTicks", durationTicks);
        String beginBody = JSON.writeValueAsString(Map.of(
                "tenantId", tenant,
                "principalId", principal,
                "fileName", fileName,
                "contentType", contentType,
                "expectedSizeBytes", bytes.length,
                "expectedSha256", digest,
                "classification", "INTERNAL",
                "retention", "P30D",
                "metadata", metadata));
        HttpResponse<String> begun = send(port, tenant, token, "POST", "/api/v1/artifacts/uploads",
                beginBody, "application/json", "canonical-render-upload-" + run + "-" + fileName);
        assertThat(begun.statusCode()).as(begun.body()).isEqualTo(201);
        String uploadId = JSON.readTree(begun.body()).path("uploadId").asString();
        HttpResponse<String> chunk = sendBytes(port, tenant, token, "PUT",
                "/api/v1/artifacts/uploads/" + uploadId + "/chunks/0", bytes);
        assertThat(chunk.statusCode()).as(chunk.body()).isEqualTo(200);
        HttpResponse<String> completed = send(port, tenant, token, "POST",
                "/api/v1/artifacts/uploads/" + uploadId + "/complete", "", "application/json", null);
        assertThat(completed.statusCode()).as(completed.body()).isEqualTo(201);
        String artifactId = JSON.readTree(completed.body()).path("artifactId").asString();
        try (var connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement("""
                     SELECT version_id,sha256,content_type FROM media_artifacts
                      WHERE tenant_id=? AND artifact_id=? AND principal_id=?
                     """)) {
            statement.setString(1, tenant);
            statement.setString(2, artifactId);
            statement.setString(3, principal);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).as("durable source artifact row for " + fileName).isTrue();
                assertThat(row.getString("sha256")).isEqualTo(digest);
                assertThat(row.getString("content_type")).isEqualTo(contentType);
                RecorderSource stored = new RecorderSource(
                        artifactId, row.getString("version_id"), digest, contentType, clockEvidence);
                assertThat(row.next()).isFalse();
                return stored;
            }
        }
    }

    private static String createRecorderProject(
            int port, String tenant, String token, String run, String suffix,
            Map<String, RecorderSource> sources) throws Exception {
        HttpResponse<String> context = send(port, tenant, token, "GET", "/dev/v1/context",
                "", "application/json", null);
        assertThat(context.statusCode()).as(context.body()).isEqualTo(200);
        String workspaceId = JSON.readTree(context.body()).path("selectedAuthorizedWorkspaceId").asString();
        HttpResponse<String> project = send(port, tenant, token, "POST", "/dev/v1/projects",
                JSON.writeValueAsString(Map.of("selectedAuthorizedWorkspaceId", workspaceId,
                        "title", "Canonical recorder " + suffix,
                        "requestId", "recorder-project-" + suffix + "-" + run)),
                "application/json", null);
        assertThat(project.statusCode()).as(project.body()).isEqualTo(201);
        JsonNode created = JSON.readTree(project.body());
        String projectId = created.path("project").path("projectId").asString();
        String head = created.path("initialRevision").path("revisionId").asString();

        HttpResponse<String> timeline = send(port, tenant, token, "POST",
                "/dev/v1/projects/" + projectId + "/timelines",
                JSON.writeValueAsString(Map.of("expectedHeadRevisionId", head,
                        "timelineId", "timeline-main", "requestId", "recorder-timeline-" + suffix + "-" + run)),
                "application/json", null);
        assertThat(timeline.statusCode()).as(timeline.body()).isEqualTo(201);
        head = JSON.readTree(timeline.body()).path("revision").path("revisionId").asString();

        List<Map<String, Object>> structure = List.of(
                Map.of("type", "addScene", "sceneId", "scene-main", "order", 0),
                recorderTrack("video-main", "VIDEO", 0),
                recorderTrack("narration-main", "AUDIO", 1),
                recorderTrack("caption-main", "CAPTION", 2),
                Map.of("type", "addTrack", "trackId", "credit-main", "sceneId", "scene-main",
                        "trackKind", "OVERLAY", "order", 3, "semanticRole", "CREDIT"));
        head = editRecorderTimeline(port, tenant, token, projectId, head,
                "recorder-structure-" + suffix + "-" + run, structure);
        List<Map<String, Object>> clips = List.of(
                recorderClip("capture-main", "video-main", sources.get("capture"), 0, 6_000, 0, 6_000),
                recorderClip("narration-main-clip", "narration-main", sources.get("narration"), 0, 6_000, 0, 6_000),
                recorderClip("caption-main-clip", "caption-main", sources.get("caption"), 0, 6_000, 0, 6_000),
                recorderClip("credit-slate", "credit-main", sources.get("credit"), 0, 5_000, 1_000, 5_000));
        head = editRecorderTimeline(port, tenant, token, projectId, head,
                "recorder-sources-" + suffix + "-" + run, clips);
        assertThat(head).isNotBlank();
        return projectId;
    }

    private static String editRecorderTimeline(int port, String tenant, String token, String projectId,
            String expectedHead, String requestId, List<Map<String, Object>> edits) throws Exception {
        HttpResponse<String> response = send(port, tenant, token, "POST",
                "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits",
                JSON.writeValueAsString(Map.of("expectedHeadRevisionId", expectedHead,
                        "requestId", requestId, "edits", edits)), "application/json", null);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body()).path("revision").path("revisionId").asString();
    }

    private static Map<String, Object> recorderTrack(String trackId, String kind, int order) {
        return Map.of("type", "addTrack", "trackId", trackId, "sceneId", "scene-main",
                "trackKind", kind, "order", order);
    }

    private static Map<String, Object> recorderClip(String clipId, String trackId, RecorderSource source,
            long sourceInMs, long sourceOutMs, long storyStartMs, long storyDurationMs) {
        return Map.of("type", "putClip", "clip", Map.of(
                "clipId", clipId,
                "sceneId", "scene-main",
                "trackId", trackId,
                "source", Map.of("artifactId", source.artifactId(), "artifactVersionId", source.versionId()),
                "sourceIn", recorderTime(sourceInMs, "SOURCE_PRESENTATION"),
                "sourceOut", recorderTime(sourceOutMs, "SOURCE_PRESENTATION"),
                "storyStart", recorderTime(storyStartMs, "STORY"),
                "storyDuration", recorderTime(storyDurationMs, "STORY")));
    }

    private static Map<String, Object> recorderTime(long ticks, String clock) {
        return Map.of("ticks", Long.toString(ticks), "rateNumerator", "1000",
                "rateDenominator", "1", "clock", clock);
    }

    private static Map<String, RecorderSource> withNarration(
            Map<String, RecorderSource> sources, RecorderSource narration) {
        Map<String, RecorderSource> changed = new LinkedHashMap<>(sources);
        changed.put("narration", narration);
        return changed;
    }

    private static String projectRevision(int port, String tenant, String token, String projectId) throws Exception {
        HttpResponse<String> response = send(port, tenant, token, "GET",
                "/dev/v1/projects/" + projectId, "", "application/json", null);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        String revisionId = JSON.readTree(response.body()).path("currentRevision").path("revisionId").asString();
        assertThat(revisionId).isNotBlank();
        return revisionId;
    }

    private static JsonNode awaitCanonicalPublished(int port, String tenant, String token, String jobId)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        JsonNode latest = null;
        while (System.nanoTime() < deadline) {
            HttpResponse<String> response = send(port, tenant, token, "GET",
                    "/api/v2/jobs/" + jobId, "", "application/json", null);
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            latest = JSON.readTree(response.body());
            if ("PUBLISHED".equals(latest.path("readObservation").path("effectFinality").asString())) {
                return latest;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for canonical recorder publication: "
                + (latest == null ? "no inspect response" : latest.toString()));
    }

    private static void assertRecorderSdkDownload(int port, String tenant, String principal,
            JsonNode acknowledgment, Path ffmpeg, Path work) throws Exception {
        Path repoRoot = mediaRepoRoot();
        Path script = repoRoot.resolve("integration-tests/src/test/resources/media-dev-recorder-download.mjs");
        Path acknowledgmentFile = work.resolve("recorder-acknowledgment.json");
        Path downloaded = work.resolve("recorder-sdk-download.mp4");
        Path log = work.resolve("recorder-sdk-download.log");
        Files.writeString(acknowledgmentFile, acknowledgment.toString(), StandardCharsets.UTF_8);
        assertThat(Files.isRegularFile(repoRoot.resolve("libs/audio-video-client/dist/recorder-orchestrator.js")))
                .as("build @audio-video/client before running the recorder integration test").isTrue();
        String token = mintDevToken(repoRoot, tenant, principal,
                List.of("media:job:read", "media:project:dev:read", "media:artifact:read"), 300);
        ProcessBuilder builder = new ProcessBuilder("node", script.toString(), Integer.toString(port), tenant,
                principal, acknowledgmentFile.toString(), downloaded.toString());
        builder.directory(repoRoot.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("GHATANA_MEDIA_BEARER_TOKEN", token);
        Process consumer = builder.start();
        if (!consumer.waitFor(30, TimeUnit.SECONDS)) {
            consumer.destroyForcibly();
            assertThat(consumer.waitFor(10, TimeUnit.SECONDS)).isTrue();
            throw new AssertionError("Recorder SDK readback and download exceeded 30 seconds");
        }
        String output = Files.readString(log, StandardCharsets.UTF_8);
        if (output.contains(token)) {
            throw new AssertionError("Recorder SDK emitted credential material");
        }
        assertThat(consumer.exitValue()).as("Recorder SDK download: " + output).isZero();
        runCommand(ffmpeg.toString(), "-v", "error", "-xerror", "-i", downloaded.toString(),
                "-map", "0:v:0", "-map", "0:a:0", "-f", "null", "-");
    }

    private static void assertCanonicalRenderOutput(
            String bucket, int port, String tenant, String principal, String token, Path ffprobe, Path work,
            JsonNode observed, Map<String, RecorderSource> sources) throws Exception {
        assertThat(observed.path("outcome").asString()).isEqualTo("OBSERVED");
        assertThat(observed.path("readObservation").path("effectFinality").asString()).isEqualTo("PUBLISHED");
        JsonNode job = observed.path("job");
        assertThat(job.path("jobType").asString()).isEqualTo("RENDER");
        assertThat(job.path("status").asString()).isEqualTo("COMPLETED");
        JsonNode projected = job.path("result");
        assertThat(projected.path("outputVersionRefs").size()).isEqualTo(1);
        JsonNode result = projected.path("recorderRenderResult");
        assertThat(result.path("schemaVersion").asString()).isEqualTo("media.recorder.render-result.v2");
        assertThat(result.path("requestId").asString()).isEqualTo(job.path("requestId").asString());
        assertThat(result.path("exactSourceVersionRefs").size()).isEqualTo(4);
        assertThat(result.path("sourceRightsDecisionRefs").size()).isEqualTo(4);
        List<String> exactSourceIds = new ArrayList<>();
        for (JsonNode source : result.path("exactSourceVersionRefs")) {
            exactSourceIds.add(source.path("artifactId").asString());
        }
        assertThat(exactSourceIds).containsExactlyInAnyOrderElementsOf(sources.values().stream()
                .map(RecorderSource::artifactId).toList());
        assertThat(result.path("companionArtifacts").size()).isEqualTo(1);
        assertThat(result.path("companionArtifacts").get(0).path("kind").asString())
                .isEqualTo("CAPTION_WEBVTT_SIDECAR");

        JsonNode outputRef = result.path("artifactVersionRef");
        String outputId = outputRef.path("artifactId").asString();
        String outputVersion = outputRef.path("versionId").asString();
        RecorderSource output = readRecorderArtifact(tenant, principal, outputId, -1, "");
        assertThat(output.versionId()).isEqualTo(outputVersion);
        assertThat(output.sha256()).isEqualTo(result.path("contentDigest").asString());
        HttpResponse<String> outputReadback = send(port, tenant, token, "GET",
                "/api/v1/artifacts/" + outputId, "", "application/json", null);
        assertThat(outputReadback.statusCode()).as(outputReadback.body()).isEqualTo(200);
        assertThat(JSON.readTree(outputReadback.body()).path("sha256").asString()).isEqualTo(output.sha256());
        byte[] outputBytes = readS3Object(bucket, output.objectReference());
        assertThat(sha256(outputBytes)).isEqualTo(result.path("contentDigest").asString());
        Path playable = work.resolve("published-render.mp4");
        Files.write(playable, outputBytes);
        JsonNode probe = JSON.readTree(runCommand(ffprobe.toString(), "-v", "error", "-show_entries",
                "format=duration:stream=codec_name,codec_type,width,height,r_frame_rate", "-of", "json",
                playable.toString()));
        List<String> codecs = new ArrayList<>();
        JsonNode video = null;
        boolean audioPresent = false;
        for (JsonNode stream : probe.path("streams")) {
            codecs.add(stream.path("codec_name").asString());
            if ("video".equals(stream.path("codec_type").asString())) video = stream;
            if ("audio".equals(stream.path("codec_type").asString())) audioPresent = true;
        }
        assertThat(codecs).contains("h264", "aac");
        assertThat(audioPresent).isTrue();
        assertThat(video).isNotNull();
        assertThat(video.path("width").asInt()).isEqualTo(640);
        assertThat(video.path("height").asInt()).isEqualTo(360);
        assertThat(video.path("r_frame_rate").asString()).isEqualTo("30/1");
        assertThat(Double.parseDouble(probe.path("format").path("duration").asString()))
                .isBetween(5.9, 6.1);
        assertThat(result.path("decoderProbeEvidenceRef").asString()).isNotBlank();

        JsonNode companionRef = result.path("companionArtifacts").get(0).path("artifactVersionRef");
        String companionId = companionRef.path("artifactId").asString();
        RecorderSource companion = readRecorderArtifact(tenant, principal, companionId, -1, "");
        assertThat(companion.versionId()).isEqualTo(companionRef.path("versionId").asString());
        JsonNode companionMetadata = result.path("companionArtifacts").get(0);
        assertThat(companion.sha256()).isEqualTo(companionMetadata.path("contentDigest").asString());
        byte[] companionBytes = readS3Object(bucket, companion.objectReference());
        assertThat(sha256(companionBytes)).isEqualTo(companionMetadata.path("contentDigest").asString());
        String companionText = new String(companionBytes, StandardCharsets.UTF_8);
        assertThat(companionText).startsWith("WEBVTT").contains("Synthetic opening caption", "Synthetic closing caption");
        assertThat(companionMetadata.path("exactCaptionSourceVersionRefs").get(0).path("artifactId").asString())
                .isEqualTo(sources.get("caption").artifactId());
    }

    private static RecorderSource readRecorderArtifact(
            String tenant, String principal, String artifactId, long durationTicks, String clockEvidence) throws Exception {
        try (var connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement("""
                     SELECT version_id,sha256,content_type,object_reference FROM media_artifacts
                      WHERE tenant_id=? AND artifact_id=? AND principal_id=?
                     """)) {
            statement.setString(1, tenant);
            statement.setString(2, artifactId);
            statement.setString(3, principal);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).as("durable artifact row for " + artifactId).isTrue();
                RecorderSource stored = new RecorderSource(artifactId, row.getString("version_id"),
                        row.getString("sha256"), row.getString("content_type"), clockEvidence,
                        row.getString("object_reference"), durationTicks);
                assertThat(row.next()).isFalse();
                return stored;
            }
        }
    }

    private static byte[] readS3Object(String bucket, String objectReference) throws Exception {
        String objectKey = URI.create(objectReference).getPath().substring(1);
        try (S3Client s3 = s3()) {
            return s3.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(objectKey).build())
                    .asByteArray();
        }
    }

    private static byte[] opaqueCreditPng() throws Exception {
        BufferedImage image = new BufferedImage(640, 360, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) image.setRGB(x, y, 0xff2a4863);
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        assertThat(ImageIO.write(image, "png", bytes)).isTrue();
        return bytes.toByteArray();
    }

    private static String runCommand(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
            throw new AssertionError("Command timed out: " + String.join(" ", command));
        }
        String text = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.exitValue()).as("Command output: " + text).isZero();
        return text;
    }

    private static void dropSchema(String schema) {
        if (schema == null || !schema.matches("media_dev_recorder_[a-z0-9]{1,40}")) return;
        try (var connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        } catch (Exception ignored) { }
    }

    private record RecorderSource(String artifactId, String versionId, String sha256, String contentType,
            String clockEvidence, String objectReference, long durationTicks) {
        private RecorderSource(String artifactId, String versionId, String sha256, String contentType,
                String clockEvidence) {
            this(artifactId, versionId, sha256, contentType, clockEvidence, "", -1);
        }
    }

    private static void assertJobReadOnlyToken(String token, String tenant, String principal) throws Exception {
        String[] jwtParts = token.split("\\.");
        assertThat(jwtParts).hasSize(3);
        JsonNode claims = JSON.readTree(java.util.Base64.getUrlDecoder().decode(jwtParts[1]));
        assertThat(claims.path("tenant_id").asString()).isEqualTo(tenant);
        assertThat(claims.path("sub").asString()).isEqualTo(principal);
        assertThat(claims.path("permissions").valueStream().map(JsonNode::asString).toList())
                .containsExactly("media:job:read");
        assertThat(claims.path("exp").asLong() - claims.path("iat").asLong()).isEqualTo(300L);
    }

    private static void assertObservedTranscodeJob(JsonNode job, String tenant, String principal,
            String artifactId, String jobId, String requestId) {
        assertThat(job.path("jobId").asString()).isEqualTo(jobId);
        assertThat(job.path("requestId").asString()).isEqualTo(requestId);
        assertThat(job.path("tenantId").asString()).isEqualTo(tenant);
        assertThat(job.path("principalId").asString()).isEqualTo(principal);
        assertThat(job.path("artifactId").asString()).isEqualTo(artifactId);
        assertThat(job.path("jobType").asString()).isEqualTo("TRANSCODE");
        assertThat(job.path("providerId").asString()).isEqualTo("local-ffmpeg-transcode");
        assertThat(job.path("status").asString()).isEqualTo("COMPLETED");
        assertThat(job.path("version").isNumber()).isTrue();
        assertThat(job.path("version").asLong()).isPositive();
        assertThat(job.path("result").path("transcodeResult").path("artifactType").asString())
                .isEqualTo("DELIVERY_PACKAGE");
        assertThat(job.path("result").path("outputVersionRefs").isArray()).isTrue();
        assertThat(job.path("result").path("outputVersionRefs").size()).isEqualTo(1);
    }

    private static void assertRealHostCliJobGet(String tenant, String principal, String jobId,
            String requestId, int port, String token, JsonNode rawObservation) throws Exception {
        Path repoRoot = mediaRepoRoot();
        Path packageJson = repoRoot.resolve("libs/audio-video-client/package.json");
        JsonNode packageMetadata = JSON.readTree(Files.readString(packageJson));
        String entrypoint = packageMetadata.path("bin").path("ghatanamedia-api-dev").asString();
        assertThat(entrypoint).isEqualTo("./dist/cli-dev.js");
        Path cli = packageJson.getParent().resolve(entrypoint).normalize();
        assertThat(Files.isRegularFile(cli)).as("build @audio-video/client before running the DEV_ONLY integration test")
                .isTrue();

        Path stdoutCapture = Files.createTempFile("media-dev-job-get-stdout-", ".capture");
        Path stderrCapture = Files.createTempFile("media-dev-job-get-stderr-", ".capture");
        try {
            ProcessBuilder builder = new ProcessBuilder("node", cli.toString(), "job", "get",
                    "--endpoint", "http://127.0.0.1:" + port,
                    "--tenant", tenant,
                    "--principal", principal,
                    "--job", jobId,
                    "--request-id", requestId);
            builder.directory(repoRoot.toFile());
            builder.redirectOutput(stdoutCapture.toFile());
            builder.redirectError(stderrCapture.toFile());
            builder.environment().put("MEDIA_PROFILE", "dev");
            builder.environment().put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
            builder.environment().put("GHATANA_MEDIA_REQUEST_TIMEOUT_MS", "10000");
            builder.environment().put("GHATANA_MEDIA_BEARER_TOKEN", token);
            Process cliProcess = builder.start();
            if (!cliProcess.waitFor(30, TimeUnit.SECONDS)) {
                cliProcess.destroyForcibly();
                assertThat(cliProcess.waitFor(10, TimeUnit.SECONDS)).isTrue();
                throw new AssertionError("Real-host DEV_ONLY CLI job get exceeded 30 seconds");
            }
            String stdout = Files.readString(stdoutCapture, StandardCharsets.UTF_8);
            String stderr = Files.readString(stderrCapture, StandardCharsets.UTF_8);
            if (stdout.contains(token) || stderr.contains(token)) {
                throw new AssertionError("Real-host DEV_ONLY CLI emitted credential material");
            }
            assertThat(cliProcess.exitValue()).as("CLI stdout: " + stdout.replace(token, "[REDACTED]")
                    + " stderr: " + stderr.replace(token, "[REDACTED]")).isZero();
            assertThat(stderr).isEmpty();
            String[] outputLines = stdout.strip().split("\\R");
            assertThat(outputLines).hasSize(1);
            JsonNode output = JSON.readTree(outputLines[0]);
            assertThat(output.isObject()).isTrue();
            assertThat(output.size()).isEqualTo(3);
            assertThat(output.path("schemaVersion").asString()).isEqualTo("media.cli-result.v1");
            assertThat(output.path("commandId").asString()).isEqualTo("media.cli.local-development.job.get");
            JsonNode job = output.path("job");
            assertThat(job.path("jobId").asString()).isEqualTo(jobId);
            assertThat(job.path("requestId").asString()).isEqualTo(requestId);
            assertThat(job.path("tenantId").asString()).isEqualTo(tenant);
            assertThat(job.path("principalId").asString()).isEqualTo(principal);
            assertThat(job.path("artifactId").asString()).isEqualTo(rawObservation.path("artifactId").asString());
            assertThat(job.path("jobType").asString())
                    .isEqualTo(rawObservation.path("jobType").asString());
            assertThat(job.path("providerId").asString())
                    .isEqualTo(rawObservation.path("providerId").asString());
            assertThat(job.path("status").asString()).isEqualTo("COMPLETED");
            assertThat(job.path("version").isNumber()).isTrue();
            assertThat(job.path("version")).isEqualTo(rawObservation.path("version"));
            assertThat(job.path("result")).isEqualTo(rawObservation.path("result"));
            assertThat(job.path("result").path("transcodeResult").path("artifactType").asString())
                    .isEqualTo("DELIVERY_PACKAGE");
        } finally {
            Files.deleteIfExists(stdoutCapture);
            Files.deleteIfExists(stderrCapture);
        }
    }

    private static JsonNode runRealHostDevCliWithTrace(String tenant, String principal, int port, String token,
            List<String> commandArguments, Path preload, Path trace) throws Exception {
        Path repoRoot = mediaRepoRoot();
        Path packageJson = repoRoot.resolve("libs/audio-video-client/package.json");
        JsonNode packageMetadata = JSON.readTree(Files.readString(packageJson));
        String entrypoint = packageMetadata.path("bin").path("ghatanamedia-api-dev").asString();
        assertThat(entrypoint).isEqualTo("./dist/cli-dev.js");
        Path cli = packageJson.getParent().resolve(entrypoint).normalize();
        assertThat(Files.isRegularFile(cli)).as("build @audio-video/client before running the DEV_ONLY integration test")
                .isTrue();

        List<String> command = new ArrayList<>(List.of("node", "--import", preload.toString(), cli.toString(),
                commandArguments.get(0), commandArguments.get(1),
                "--endpoint", "http://127.0.0.1:" + port,
                "--tenant", tenant,
                "--principal", principal));
        command.addAll(commandArguments.subList(2, commandArguments.size()));
        Path stdoutCapture = Files.createTempFile("media-cli-resume-stdout-", ".capture");
        Path stderrCapture = Files.createTempFile("media-cli-resume-stderr-", ".capture");
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(repoRoot.toFile());
            builder.redirectOutput(stdoutCapture.toFile());
            builder.redirectError(stderrCapture.toFile());
            builder.environment().put("MEDIA_PROFILE", "dev");
            builder.environment().put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
            builder.environment().put("GHATANA_MEDIA_REQUEST_TIMEOUT_MS", "10000");
            builder.environment().put("GHATANA_MEDIA_BEARER_TOKEN", token);
            builder.environment().put("MEDIA_CLI_UPLOAD_TRACE", trace.toString());
            Process cliProcess = builder.start();
            if (!cliProcess.waitFor(45, TimeUnit.SECONDS)) {
                cliProcess.destroyForcibly();
                assertThat(cliProcess.waitFor(10, TimeUnit.SECONDS)).isTrue();
                throw new AssertionError("Real-host DEV_ONLY CLI artifact upload exceeded 45 seconds");
            }
            String stdout = Files.readString(stdoutCapture, StandardCharsets.UTF_8);
            String stderr = Files.readString(stderrCapture, StandardCharsets.UTF_8);
            if (stdout.contains(token) || stderr.contains(token)) {
                throw new AssertionError("Real-host DEV_ONLY CLI emitted credential material");
            }
            assertThat(cliProcess.exitValue()).as("CLI stdout: " + stdout + " stderr: " + stderr).isZero();
            assertThat(stderr).isEmpty();
            String[] outputLines = stdout.strip().split("\\R");
            assertThat(outputLines).hasSize(1);
            JsonNode output = JSON.readTree(outputLines[0]);
            assertThat(output.path("schemaVersion").asString()).isEqualTo("media.cli-result.v1");
            assertThat(output.path("commandId").asString()).isEqualTo("media.cli.local-development.artifact.upload");
            assertThat(output.has("artifact")).isTrue();
            return output;
        } finally {
            Files.deleteIfExists(stdoutCapture);
            Files.deleteIfExists(stderrCapture);
        }
    }

    private static JsonNode runRealHostDevCli(String tenant, String principal, int port, String token,
            List<String> commandArguments, String expectedCommandId, String resultField) throws Exception {
        Path repoRoot = mediaRepoRoot();
        Path packageJson = repoRoot.resolve("libs/audio-video-client/package.json");
        JsonNode packageMetadata = JSON.readTree(Files.readString(packageJson));
        String entrypoint = packageMetadata.path("bin").path("ghatanamedia-api-dev").asString();
        assertThat(entrypoint).isEqualTo("./dist/cli-dev.js");
        Path cli = packageJson.getParent().resolve(entrypoint).normalize();
        assertThat(Files.isRegularFile(cli)).as("build @audio-video/client before running the DEV_ONLY integration test")
                .isTrue();

        List<String> command = new ArrayList<>(List.of("node", cli.toString(),
                commandArguments.get(0), commandArguments.get(1),
                "--endpoint", "http://127.0.0.1:" + port,
                "--tenant", tenant,
                "--principal", principal));
        command.addAll(commandArguments.subList(2, commandArguments.size()));
        Path stdoutCapture = Files.createTempFile("media-dev-cli-stdout-", ".capture");
        Path stderrCapture = Files.createTempFile("media-dev-cli-stderr-", ".capture");
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(repoRoot.toFile());
            builder.redirectOutput(stdoutCapture.toFile());
            builder.redirectError(stderrCapture.toFile());
            builder.environment().put("MEDIA_PROFILE", "dev");
            builder.environment().put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
            builder.environment().put("GHATANA_MEDIA_REQUEST_TIMEOUT_MS", "10000");
            builder.environment().put("GHATANA_MEDIA_BEARER_TOKEN", token);
            Process cliProcess = builder.start();
            if (!cliProcess.waitFor(45, TimeUnit.SECONDS)) {
                cliProcess.destroyForcibly();
                assertThat(cliProcess.waitFor(10, TimeUnit.SECONDS)).isTrue();
                throw new AssertionError("Real-host DEV_ONLY CLI " + String.join(" ", commandArguments)
                        + " exceeded 45 seconds");
            }
            String stdout = Files.readString(stdoutCapture, StandardCharsets.UTF_8);
            String stderr = Files.readString(stderrCapture, StandardCharsets.UTF_8);
            if (stdout.contains(token) || stderr.contains(token)) {
                throw new AssertionError("Real-host DEV_ONLY CLI emitted credential material");
            }
            assertThat(cliProcess.exitValue()).as("CLI stdout: " + stdout
                    + " stderr: " + stderr).isZero();
            assertThat(stderr).isEmpty();
            String[] outputLines = stdout.strip().split("\\R");
            assertThat(outputLines).hasSize(1);
            JsonNode output = JSON.readTree(outputLines[0]);
            assertThat(output.isObject()).isTrue();
            assertThat(output.path("schemaVersion").asString()).isEqualTo("media.cli-result.v1");
            assertThat(output.path("commandId").asString()).isEqualTo(expectedCommandId);
            assertThat(output.has(resultField)).isTrue();
            return output;
        } finally {
            Files.deleteIfExists(stdoutCapture);
            Files.deleteIfExists(stderrCapture);
        }
    }

    private static String mintDevToken(Path repoRoot, String tenant, String principal,
            List<String> permissions, int expiresInSeconds) throws Exception {
        List<String> command = new ArrayList<>(List.of("node", "scripts/media-dev-identity-token.mjs",
                "--tenant", tenant, "--subject", principal,
                "--expires-in", Integer.toString(expiresInSeconds)));
        for (String permission : permissions) {
            command.add("--permission");
            command.add(permission);
        }
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(repoRoot.toFile());
        builder.redirectErrorStream(true);
        builder.environment().put("MEDIA_PROFILE", "dev");
        builder.environment().put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        builder.environment().put("MEDIA_DEV_IDENTITY_ENABLED", "true");
        builder.environment().put("MEDIA_DEV_JWT_HMAC_SECRET", DEV_SECRET);
        Process issuer = builder.start();
        byte[] token = issuer.getInputStream().readAllBytes();
        if (!issuer.waitFor(10, TimeUnit.SECONDS)) {
            issuer.destroyForcibly();
            throw new AssertionError("DEV_ONLY issuer did not exit");
        }
        String output = new String(token, StandardCharsets.US_ASCII).trim();
        assertThat(issuer.exitValue()).as("DEV_ONLY issuer output: " + output).isZero();
        return output;
    }

    private static void runJobRecoveryBrowser(String tenant, String principal,
            int hostPort, JsonNode observedJob) throws Exception {
        Path repoRoot = mediaRepoRoot();
        String deniedToken = issueReadOnlyDevToken(tenant, principal, false);
        String otherOwner = "media-dev-other-owner-" + UUID.randomUUID().toString().replace("-", "");
        String otherOwnerToken = issueReadOnlyDevToken(tenant, otherOwner, true);
        String jobId = observedJob.path("jobId").asString();
        String status = observedJob.path("status").asString();
        String version = observedJob.path("version").asString();
        assertThat(jobId).isNotBlank();
        assertThat(status).isEqualTo("COMPLETED");
        assertThat(version).isNotBlank();
        String ownerToken = issueReadOnlyDevToken(tenant, principal, true);
        assertReadOnlyBrowserToken(ownerToken, tenant, principal, List.of("media:project:dev:read", "media:job:read"));
        assertReadOnlyBrowserToken(deniedToken, tenant, principal, List.of("media:project:dev:read"));
        assertReadOnlyBrowserToken(otherOwnerToken, tenant, otherOwner,
                List.of("media:project:dev:read", "media:job:read"));
        ProcessBuilder builder = new ProcessBuilder("node",
                "apps/media-experience-explorer/test/dev-job-recovery-live-browser.mjs");
        builder.directory(repoRoot.toFile());
        builder.redirectErrorStream(true);
        Map<String, String> environment = builder.environment();
        environment.put("MEDIA_DEV_JOB_RECOVERY_BROWSER_TOKEN", ownerToken);
        environment.put("MEDIA_DEV_JOB_RECOVERY_BROWSER_DENIED_TOKEN", deniedToken);
        environment.put("MEDIA_DEV_JOB_RECOVERY_BROWSER_OTHER_OWNER_TOKEN", otherOwnerToken);
        environment.put("MEDIA_DEV_JOB_RECOVERY_BROWSER_TENANT", tenant);
        environment.put("MEDIA_DEV_JOB_RECOVERY_BROWSER_PRINCIPAL", principal);
        environment.put("MEDIA_DEV_JOB_RECOVERY_BROWSER_JOB_ID", jobId);
        environment.put("MEDIA_DEV_JOB_RECOVERY_BROWSER_STATUS", status);
        environment.put("MEDIA_DEV_JOB_RECOVERY_BROWSER_VERSION", version);
        environment.put("MEDIA_DEV_JOB_RECOVERY_BROWSER_HOST_PORT", Integer.toString(hostPort));
        Process browser = builder.start();
        if (!browser.waitFor(120, TimeUnit.SECONDS)) {
            browser.destroyForcibly();
            assertThat(browser.waitFor(10, TimeUnit.SECONDS)).isTrue();
            throw new AssertionError("DEV_ONLY Job Recovery browser verification exceeded 120 seconds");
        }
        String output = new String(browser.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertThat(browser.exitValue()).as("Job Recovery browser output: " + output).isZero();
        assertThat(output).contains("\"result\":\"PASS\"")
                .contains("\"denied\":true")
                .contains("\"unknown\":true")
                .contains("\"mutationRequests\":0");
    }

    private static void assertReadOnlyBrowserToken(String token, String tenant, String principal,
            List<String> permissions) throws Exception {
        String[] jwtParts = token.split("\\.");
        assertThat(jwtParts).hasSize(3);
        JsonNode claims = JSON.readTree(java.util.Base64.getUrlDecoder().decode(jwtParts[1]));
        assertThat(claims.path("tenant_id").asString()).isEqualTo(tenant);
        assertThat(claims.path("sub").asString()).isEqualTo(principal);
        assertThat(claims.path("permissions").valueStream().map(JsonNode::asString).toList())
                .containsExactlyInAnyOrderElementsOf(permissions);
        assertThat(claims.path("exp").asLong() - claims.path("iat").asLong()).isEqualTo(300L);
    }

    private static JsonNode runHeadlessSdkExample(
            String tenant, String principal, String token, int port, Path input, String contentType,
            String uploadId, Integer chunkBytes, Integer maxChunksThisRun) throws Exception {
        SdkConsumerResult result = executeHeadlessSdkExample(
                tenant, principal, token, port, input, contentType, uploadId, chunkBytes, maxChunksThisRun, false);
        String reconciliation = result.exitCode() == 0 ? ""
                : reconcileUploadFromFailure(tenant, result.output());
        assertThat(result.exitCode()).as("Headless SDK consumer output: " + result.output() + reconciliation).isZero();
        return JSON.readTree(result.output());
    }

    private static String runHeadlessSdkExampleExpectingFailure(
            String tenant, String principal, String token, int port, Path input, String contentType,
            String uploadId, Integer chunkBytes) throws Exception {
        SdkConsumerResult result = executeHeadlessSdkExample(
                tenant, principal, token, port, input, contentType, uploadId, chunkBytes, null, true);
        assertThat(result.exitCode()).as("Headless SDK consumer output: " + result.output()).isNotZero();
        return result.output();
    }

    private record SdkConsumerResult(int exitCode, String output) { }

    private static SdkConsumerResult executeHeadlessSdkExample(
            String tenant, String principal, String token, int port, Path input, String contentType,
            String uploadId, Integer chunkBytes, Integer maxChunksThisRun, boolean traceHttp) throws Exception {
        Path repoRoot = mediaRepoRoot();
        Path packageLink = repoRoot.resolve("examples/media-headless-api/node_modules/@audio-video/client");
        assertThat(Files.exists(packageLink))
                .as("run pnpm install so the example resolves the workspace @audio-video/client package")
                .isTrue();
        assertThat(Files.isRegularFile(repoRoot.resolve("libs/audio-video-client/dist/operations.js")))
                .as("build @audio-video/client before running the DEV_ONLY integration test")
                .isTrue();

        ProcessBuilder builder = traceHttp
                ? new ProcessBuilder("node", "--input-type=module", "-e", SDK_HTTP_TRACE_WRAPPER)
                : new ProcessBuilder("node", "examples/media-headless-api/index.mjs");
        builder.directory(repoRoot.toFile());
        builder.redirectErrorStream(true);
        builder.environment().put("GHATANA_MEDIA_BASE_URL", "http://127.0.0.1:" + port);
        builder.environment().put("GHATANA_MEDIA_TENANT_ID", tenant);
        builder.environment().put("GHATANA_MEDIA_PRINCIPAL_ID", principal);
        builder.environment().put("GHATANA_MEDIA_BEARER_TOKEN", token);
        builder.environment().put("GHATANA_MEDIA_INPUT_FILE", input.toString());
        builder.environment().put("GHATANA_MEDIA_CONTENT_TYPE", contentType);
        if (uploadId != null) builder.environment().put("GHATANA_MEDIA_UPLOAD_ID", uploadId);
        if (chunkBytes != null) builder.environment().put("GHATANA_MEDIA_CHUNK_BYTES", chunkBytes.toString());
        if (maxChunksThisRun != null) builder.environment().put("GHATANA_MEDIA_MAX_CHUNKS_THIS_RUN", maxChunksThisRun.toString());
        Process child = builder.start();
        if (!child.waitFor(45, TimeUnit.SECONDS)) {
            child.destroyForcibly();
            assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
            throw new AssertionError("Headless SDK consumer did not finish within 45 seconds");
        }
        String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        return new SdkConsumerResult(child.exitValue(), output);
    }

    private static void assertUploadSessionAndChunks(String tenant, String uploadId, String expectedStatus,
            long expectedBytesReceived, int expectedNextChunkIndex, String expectedSha256,
            List<byte[]> expectedChunks) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                        POSTGRES.getPassword());
                var statement = connection.prepareStatement(
                        "SELECT status,bytes_received,next_chunk_index,expected_sha256,artifact_id "
                                + "FROM media_upload_sessions "
                                + "WHERE tenant_id=? AND upload_id=?")) {
            statement.setString(1, tenant);
            statement.setString(2, uploadId);
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).as("durable upload session exists").isTrue();
                assertThat(result.getString("status")).isEqualTo(expectedStatus);
                assertThat(result.getLong("bytes_received")).isEqualTo(expectedBytesReceived);
                assertThat(result.getInt("next_chunk_index")).isEqualTo(expectedNextChunkIndex);
                assertThat(result.getString("expected_sha256")).isEqualTo(expectedSha256);
                if ("OPEN".equals(expectedStatus)) assertThat(result.getString("artifact_id")).isNull();
                assertThat(result.next()).isFalse();
            }
        }
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                        POSTGRES.getPassword());
                var statement = connection.prepareStatement(
                        "SELECT chunk_index,size_bytes,sha256 FROM media_upload_chunks "
                                + "WHERE tenant_id=? AND upload_id=? ORDER BY chunk_index")) {
            statement.setString(1, tenant);
            statement.setString(2, uploadId);
            try (var result = statement.executeQuery()) {
                for (int expectedIndex = 0; expectedIndex < expectedChunks.size(); expectedIndex++) {
                    assertThat(result.next()).as("persisted upload chunk %s exists", expectedIndex).isTrue();
                    byte[] expectedChunk = expectedChunks.get(expectedIndex);
                    assertThat(result.getInt("chunk_index")).isEqualTo(expectedIndex);
                    assertThat(result.getLong("size_bytes")).isEqualTo(expectedChunk.length);
                    assertThat(result.getString("sha256")).isEqualTo(sha256(expectedChunk));
                }
                assertThat(result.next()).as("no unacknowledged upload chunk is persisted").isFalse();
            }
        }
        if ("OPEN".equals(expectedStatus)) {
            try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                            POSTGRES.getPassword());
                    var statement = connection.prepareStatement(
                            "SELECT COUNT(*) FROM media_artifacts WHERE tenant_id=? AND sha256=?")) {
                statement.setString(1, tenant);
                statement.setString(2, expectedSha256);
                try (var result = statement.executeQuery()) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getLong(1)).as("open upload has not produced an artifact").isZero();
                }
            }
        }
    }

    private static RecorderPreview createRecorderPreview(
            Path repoRoot, Path output, Path ffmpeg, Path ffprobe) throws Exception {
        ProcessBuilder builder = new ProcessBuilder("node", "examples/recorder-mux-preview/preview.mjs", output.toString());
        builder.directory(repoRoot.toFile());
        builder.redirectErrorStream(true);
        builder.environment().put("GHATANA_MEDIA_FFMPEG", ffmpeg.toString());
        builder.environment().put("GHATANA_MEDIA_FFPROBE", ffprobe.toString());
        Process child = builder.start();
        if (!child.waitFor(60, TimeUnit.SECONDS)) {
            child.destroyForcibly();
            assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
            throw new AssertionError("Recorder mux preview did not finish within 60 seconds");
        }
        String outputText = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertThat(child.exitValue()).as("Recorder mux preview output: " + outputText).isZero();
        Path manifestPath = output.resolve("preview-manifest.json");
        JsonNode manifest = JSON.readTree(Files.readString(manifestPath));
        Path video = output.resolve(manifest.path("output").path("file").asString());
        assertThat(Files.isRegularFile(video)).isTrue();
        return new RecorderPreview(video, manifest);
    }

    private static String expectedCodecArchiveDigest() {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(java.util.Locale.ROOT);
        if (os.contains("mac") && (arch.equals("aarch64") || arch.equals("arm64"))) {
            return "ac0babf65798bf681da1dc81c4fe4ae049d0d26e161410174b0e120e3e783332";
        }
        if (os.contains("linux") && (arch.equals("aarch64") || arch.equals("arm64"))) {
            return "ead92446d2d51015500843fa70a3ead35391898fe9850b7471c042f11d533586";
        }
        if (os.contains("linux") && (arch.equals("x86_64") || arch.equals("amd64"))) {
            return "233ba61cec5c7056698c963b67b2a4a04f1bfe67783948eb9f68b2ec9b0e2199";
        }
        throw new AssertionError("No source-pinned recorder codec profile for " + os + "/" + arch);
    }

    private static Path mediaRepoRoot() {
        Path repoRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (!Files.isRegularFile(repoRoot.resolve("scripts/media-dev-identity-token.mjs"))) {
            repoRoot = repoRoot.getParent();
            if (repoRoot == null) throw new AssertionError("Could not locate the Media repository root");
        }
        return repoRoot;
    }

    private static void deleteTree(Path root) throws Exception {
        if (root != null && Files.exists(root)) try (var paths = Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (Exception ignored) { }
            });
        }
    }

    private record RecorderPreview(Path video, JsonNode manifest) { }

    private record CanonicalRenderMuxGate(
            Path ffmpeg, Path armed, Path afterMuxMarker, Path wrapperPid, Path dispatchLog) { }

    private record CanonicalRenderProbeGate(
            Path ffprobe, Path armed, Path startedMarker, Path wrapperPid, Path invocationLog) { }

    private static String reconcileUploadFromFailure(String tenant, String output) throws Exception {
        String marker = "/api/v1/artifacts/uploads/";
        int start = output.indexOf(marker);
        if (start < 0) return "";
        start += marker.length();
        int end = output.indexOf('/', start);
        if (end <= start || !output.startsWith("/complete", end)) return "";
        String uploadId = output.substring(start, end);
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
                var statement = connection.prepareStatement(
                        "SELECT status,bytes_received,expected_size_bytes,scan_status "
                                + "FROM media_upload_sessions WHERE tenant_id=? AND upload_id=?")) {
            statement.setString(1, tenant);
            statement.setString(2, uploadId);
            try (var result = statement.executeQuery()) {
                if (!result.next()) return "; upload reconciliation: no matching durable session";
                return "; upload reconciliation: status=" + result.getString("status")
                        + ", bytesReceived=" + result.getLong("bytes_received")
                        + ", expectedSizeBytes=" + result.getLong("expected_size_bytes")
                        + ", scanStatus=" + result.getString("scan_status");
            }
        }
    }

    private static void assertS3ArtifactBytes(
            String bucket, String artifactId, byte[] expected, int port,
            String tenant, String principal, String token) throws Exception {
        HttpResponse<String> observation = send(port, tenant, token, "GET",
                "/api/v1/artifacts/" + artifactId, "", "application/json", null);
        assertThat(observation.statusCode()).as(observation.body()).isEqualTo(200);
        JsonNode artifact = JSON.readTree(observation.body());
        assertThat(artifact.path("tenantId").asString()).isEqualTo(tenant);
        assertThat(artifact.path("principalId").asString()).isEqualTo(principal);
        assertThat(artifact.path("sizeBytes").asLong()).isEqualTo(expected.length);
        assertThat(artifact.path("sha256").asString()).isEqualTo(sha256(expected));
        String objectReference = artifact.path("objectReference").asString();
        String objectKey = URI.create(objectReference).getPath().substring(1);
        try (S3Client s3 = s3()) {
            byte[] storedBytes = s3.getObjectAsBytes(
                    GetObjectRequest.builder().bucket(bucket).key(objectKey).build()).asByteArray();
            assertThat(storedBytes).containsExactly(expected);
            assertThat(sha256(storedBytes)).isEqualTo(sha256(expected));
        }
    }

    private static Map<String, String> environment(String bucket, int port) {
        Map<String, String> env = new HashMap<>();
        env.put("MEDIA_RUNTIME_ENABLED", "true");
        env.put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        env.put("MEDIA_PROFILE", "dev");
        env.put("MEDIA_DEV_IDENTITY_ENABLED", "true");
        env.put("MEDIA_DEV_JWT_HMAC_SECRET", DEV_SECRET);
        env.put("MEDIA_HTTP_PORT", Integer.toString(port));
        env.put("MEDIA_LOCAL_PROVIDER_ENABLED", "true");
        env.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        env.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        env.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_LAUNCHER_DB_PASSWORD");
        env.put("MEDIA_LAUNCHER_DB_PASSWORD", POSTGRES.getPassword());
        env.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        env.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        env.put("MEDIA_S3_BUCKET", bucket);
        env.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpointOverride(S3).toString());
        env.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        env.put("MEDIA_S3_PATH_STYLE", "true");
        env.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
        env.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_LAUNCHER_ACCESS");
        env.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_LAUNCHER_SECRET");
        env.put("MEDIA_LAUNCHER_ACCESS", LOCALSTACK.getAccessKey());
        env.put("MEDIA_LAUNCHER_SECRET", LOCALSTACK.getSecretKey());
        env.put("MEDIA_LIFECYCLE_FEED_TOKEN_KEY_REFERENCE",
                "secret:env:MEDIA_DEV_HEADLESS_FEED_TOKEN_KEY");
        env.put("MEDIA_DEV_HEADLESS_FEED_TOKEN_KEY", DEV_SECRET + "-native-feed-token");
        env.put("MEDIA_LIFECYCLE_REDACTION_KEY_REFERENCE",
                "secret:env:MEDIA_DEV_HEADLESS_REDACTION_KEY");
        env.put("MEDIA_DEV_HEADLESS_REDACTION_KEY", DEV_SECRET + "-native-feed-redaction");
        return env;
    }

    private static void installDescriptors(Path root) throws Exception {
        Path services = root.resolve("META-INF/services");
        Files.createDirectories(services);
        Files.writeString(services.resolve("com.ghatana.governance.PolicyEngine"),
                MediaLauncherProcessFixtures.Policy.class.getName() + "\n");
        Files.writeString(services.resolve(
                "com.ghatana.media.runtime.MediaRuntimeContracts$MediaProcessingProvider"),
                MediaLauncherProcessFixtures.Stt.class.getName() + "\n");
    }

    private static Process startLauncher(String classpath, Map<String, String> env, Path log) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder builder = new ProcessBuilder(java, "-cp", classpath,
                "com.ghatana.media.launcher.MediaLauncher");
        builder.environment().putAll(env);
        builder.redirectErrorStream(true);
        builder.redirectOutput(log.toFile());
        return builder.start();
    }

    private static void awaitReady(Process process, int port) throws Exception {
        awaitReady(process, port, null);
    }

    private static void awaitReady(Process process, int port, Path processLog) throws Exception {
        long deadline = System.nanoTime() + java.time.Duration.ofMinutes(2).toNanos();
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) {
                String output = processLog != null && Files.exists(processLog)
                        ? "\nLauncher output:\n" + Files.readString(processLog)
                        : "";
                throw new AssertionError("MediaLauncher exited: " + process.exitValue() + output);
            }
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

    private static HttpResponse<String> send(int port, String tenant, String token, String method,
            String path, String body, String contentType, String idempotencyKey) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Tenant-Id", tenant).header("Authorization", "Bearer " + token);
        if (contentType != null) request.header("Content-Type", contentType);
        if (idempotencyKey != null) request.header("Idempotency-Key", idempotencyKey);
        if ("POST".equals(method)) request.POST(HttpRequest.BodyPublishers.ofString(body));
        else if ("GET".equals(method)) request.GET();
        else throw new IllegalArgumentException("Unsupported HTTP method " + method);
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static Set<String> eraseRecorderArtifactTree(
            int port, String tenant, String principal, String token, String artifactId,
            String expectedSha256, String erasureId) throws Exception {
        HttpResponse<String> planResponse = send(port, tenant, token, "GET",
                "/dev/v1/erasure-plans/" + artifactId, "", null, null);
        assertThat(planResponse.statusCode()).as(planResponse.body()).isEqualTo(200);
        JsonNode plan = JSON.readTree(planResponse.body());
        assertThat(plan.path("scope").asString()).isEqualTo("DEV_ONLY");
        assertThat(plan.path("rootArtifactId").asString()).isEqualTo(artifactId);
        assertThat(plan.path("erasable").asBoolean()).isTrue();
        assertThat(plan.path("blockingHolds").size()).isZero();
        Set<String> artifactIds = new java.util.LinkedHashSet<>();
        String rootSha256 = null;
        for (JsonNode artifact : plan.path("artifacts")) {
            String plannedArtifactId = artifact.path("artifactId").asString();
            artifactIds.add(plannedArtifactId);
            if (artifactId.equals(plannedArtifactId)) rootSha256 = artifact.path("sha256").asString();
        }
        assertThat(artifactIds).contains(artifactId);
        assertThat(plan.path("artifactCount").asInt()).isEqualTo(artifactIds.size());
        assertThat(rootSha256).isEqualTo(expectedSha256);

        int expectedArtifactCount = plan.path("artifactCount").asInt();
        HttpResponse<String> eraseResponse = send(port, tenant, token, "POST", "/dev/v1/erasures",
                JSON.writeValueAsString(Map.of("erasureId", erasureId, "artifactId", artifactId,
                        "confirm", true, "expectedArtifactCount", expectedArtifactCount)),
                "application/json", null);
        assertThat(eraseResponse.statusCode()).as(eraseResponse.body()).isEqualTo(201);
        JsonNode completed = JSON.readTree(eraseResponse.body());
        assertThat(completed.path("erasureId").asString()).isEqualTo(erasureId);
        assertThat(completed.path("rootArtifactId").asString()).isEqualTo(artifactId);
        assertThat(completed.path("requestedBy").asString()).isEqualTo(principal);
        assertThat(completed.path("phase").asString()).isEqualTo("COMPLETED");
        assertThat(completed.path("complete").asBoolean()).isTrue();
        assertThat(completed.path("contentDisclosed").asString()).isEqualTo("none");

        HttpResponse<String> receiptResponse = send(port, tenant, token, "GET",
                "/dev/v1/erasures/" + erasureId, "", null, null);
        assertThat(receiptResponse.statusCode()).as(receiptResponse.body()).isEqualTo(200);
        JsonNode receipt = JSON.readTree(receiptResponse.body());
        assertThat(receipt.path("erasureId")).isEqualTo(completed.path("erasureId"));
        assertThat(receipt.path("rootArtifactId")).isEqualTo(completed.path("rootArtifactId"));
        assertThat(receipt.path("requestedBy")).isEqualTo(completed.path("requestedBy"));
        assertThat(receipt.path("phase").asString()).isEqualTo("COMPLETED");
        assertThat(receipt.path("complete").asBoolean()).isTrue();
        return Set.copyOf(artifactIds);
    }

    private static Map<String, CanonicalOutputUpload> assertCanonicalOutputUploadSessions(
            String tenant, String principal, String requestId, String jobId, String requestFingerprint)
            throws Exception {
        assertThat(requestFingerprint).matches("sha256:[0-9a-f]{64}");
        String persistedRequestFingerprint = requestFingerprint.substring("sha256:".length());
        String outputSlotId;
        int attemptNumber;
        long fencingToken;
        try (var connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "SELECT job.request_fingerprint,job.render_submission_snapshot,render_attempt.attempt_number,"
                             + "render_attempt.fencing_token FROM media_processing_jobs job "
                             + "JOIN media_processing_attempts render_attempt ON render_attempt.tenant_id=job.tenant_id "
                             + "AND render_attempt.job_id=job.job_id WHERE job.tenant_id=? AND job.job_id=?")) {
            statement.setString(1, tenant);
            statement.setString(2, jobId);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).as("durable canonical render attempt and accepted snapshot").isTrue();
                assertThat(rows.getString("request_fingerprint")).isEqualTo(persistedRequestFingerprint);
                JsonNode snapshot = JSON.readTree(rows.getString("render_submission_snapshot"));
                outputSlotId = snapshot.path("outputSlotId").asString();
                attemptNumber = rows.getInt("attempt_number");
                fencingToken = rows.getLong("fencing_token");
                assertThat(outputSlotId).isNotBlank();
                assertThat(rows.next()).as("canonical render has one durable attempt").isFalse();
            }
        }

        Map<String, CanonicalOutputUpload> uploads = new HashMap<>();
        try (var connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "SELECT upload.upload_id,upload.content_type,upload.status,upload.artifact_id,"
                             + "upload.expected_sha256,upload.idempotency_key,upload.request_fingerprint,"
                             + "upload.metadata_json,artifact.artifact_id AS registered_artifact_id,"
                             + "artifact.sha256 AS registered_sha256,artifact.content_type AS registered_content_type "
                             + "FROM media_upload_sessions upload LEFT JOIN media_artifacts artifact "
                             + "ON artifact.tenant_id=upload.tenant_id AND artifact.artifact_id=upload.artifact_id "
                             + "AND artifact.principal_id=upload.principal_id "
                             + "WHERE upload.tenant_id=? AND upload.principal_id=? AND upload.status='COMPLETED' "
                             + "AND upload.content_type IN ('video/mp4','text/vtt') AND upload.metadata_json LIKE ? "
                             + "ORDER BY upload.content_type")) {
            statement.setString(1, tenant);
            statement.setString(2, principal);
            statement.setString(3, "%" + requestId + "%");
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    JsonNode metadata = JSON.readTree(rows.getString("metadata_json"));
                    if (!requestId.equals(metadata.path("requestId").asString())) continue;
                    String contentType = rows.getString("content_type");
                    assertThat(metadata.path("renderSchema").asString())
                            .isEqualTo("media.recorder.canonical-render-output.v1");
                    assertThat(metadata.path("jobId").asString()).isEqualTo(jobId);
                    assertThat(metadata.path("requestFingerprint").asString())
                            .isEqualTo(persistedRequestFingerprint);
                    assertThat(metadata.path("outputSlotRef").asString()).isEqualTo(outputSlotId);
                    assertThat(rows.getString("status")).isEqualTo("COMPLETED");
                    assertThat(rows.getString("artifact_id")).isNotBlank()
                            .isEqualTo(rows.getString("registered_artifact_id"));
                    assertThat(rows.getString("expected_sha256"))
                            .isEqualTo(rows.getString("registered_sha256"))
                            .isEqualTo(metadata.path("outputSha256").asString());
                    assertThat(rows.getString("content_type")).isEqualTo(rows.getString("registered_content_type"));
                    assertThat(rows.getString("request_fingerprint")).matches("sha256:[0-9a-f]{64}");
                    String expectedIdempotencyKey;
                    if ("video/mp4".equals(contentType)) {
                        expectedIdempotencyKey = com.ghatana.media.runtime.MediaRecorderRenderContracts
                                .renderOutputUploadIdempotencyKey(tenant, jobId, requestId, persistedRequestFingerprint,
                                        attemptNumber, fencingToken, outputSlotId);
                    } else {
                        assertThat(contentType).isEqualTo("text/vtt");
                        expectedIdempotencyKey = com.ghatana.media.runtime.MediaRecorderRenderContracts
                                .renderCompanionUploadIdempotencyKey(tenant, jobId, requestId, persistedRequestFingerprint,
                                        attemptNumber, fencingToken, outputSlotId,
                                        com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifactKind
                                                .CAPTION_WEBVTT_SIDECAR);
                    }
                    String uploadId = rows.getString("upload_id");
                    String artifactId = rows.getString("artifact_id");
                    assertThat(rows.getString("idempotency_key")).isEqualTo(expectedIdempotencyKey);
                    CanonicalOutputUpload prior = uploads.putIfAbsent(
                            contentType, new CanonicalOutputUpload(uploadId, artifactId));
                    assertThat(prior).as("one canonical upload receipt per output kind").isNull();
                }
            }
        }
        assertThat(uploads.keySet()).containsExactlyInAnyOrder("video/mp4", "text/vtt");
        return Map.copyOf(uploads);
    }

    private record CanonicalOutputUpload(String uploadId, String artifactId) { }

    private static String canonicalRenderAttemptDiagnostics(String tenant, String jobId) throws Exception {
        StringBuilder diagnostic = new StringBuilder();
        try (var connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "SELECT job.status,job.failure_code,attempt.state,"
                             + "attempt.provider_operation_id,attempt.provider_receipt_id "
                             + "FROM media_processing_jobs job JOIN media_processing_attempts attempt "
                             + "ON attempt.tenant_id=job.tenant_id AND attempt.job_id=job.job_id "
                             + "WHERE job.tenant_id=? AND job.job_id=? ORDER BY attempt.attempt_number")) {
            statement.setString(1, tenant);
            statement.setString(2, jobId);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    diagnostic.append("jobStatus=").append(rows.getString("status"))
                            .append(" failureCode=").append(rows.getString("failure_code"))
                            .append(" attemptState=").append(rows.getString("state"))
                            .append(" providerOperationId=").append(rows.getString("provider_operation_id"))
                            .append(" providerReceiptId=").append(rows.getString("provider_receipt_id"));
                }
            }
        }
        try (var connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "SELECT upload_id,content_type,status,artifact_id,expected_size_bytes,bytes_received,metadata_json "
                             + "FROM media_upload_sessions WHERE tenant_id=? AND metadata_json LIKE ? "
                             + "ORDER BY created_at")) {
            statement.setString(1, tenant);
            statement.setString(2, "%" + jobId + "%");
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    JsonNode metadata = JSON.readTree(rows.getString("metadata_json"));
                    diagnostic.append(" uploadId=").append(rows.getString("upload_id"))
                            .append(" contentType=").append(rows.getString("content_type"))
                            .append(" status=").append(rows.getString("status"))
                            .append(" artifactId=").append(rows.getString("artifact_id"))
                            .append(" bytes=").append(rows.getLong("bytes_received"))
                            .append('/').append(rows.getLong("expected_size_bytes"))
                            .append(" requestId=").append(metadata.path("requestId").asString())
                            .append(" attemptId=").append(metadata.path("attemptId").asString())
                            .append(" attemptNumber=").append(metadata.path("attemptNumber").asString())
                            .append(" fencingToken=").append(metadata.path("fencingToken").asString())
                            .append(" outputSlotId=").append(metadata.path("outputSlotId").asString())
                            .append(" outputSha256=").append(metadata.path("outputSha256").asString())
                            .append(" companionKind=").append(metadata.path("companionKind").asString());
                }
            }
        }
        return diagnostic.toString();
    }

    private static String boundedLogTail(Path log) throws Exception {
        String value = Files.readString(log);
        return value.substring(Math.max(0, value.length() - 8_000));
    }

    /** Sends one canonical submit request but deliberately never reads its HTTP acknowledgment. */
    private static void postCanonicalRenderAndDropAcknowledgment(
            int port, String tenant, String token, String requestId, String body) throws Exception {
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", port)) {
            String headers = "POST /api/v2/jobs HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + port + "\r\n"
                    + "X-Tenant-Id: " + tenant + "\r\n"
                    + "Authorization: Bearer " + token + "\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + bodyBytes.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().write(bodyBytes);
            socket.getOutputStream().flush();
            socket.shutdownOutput();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (System.nanoTime() < deadline) {
                if (countRows("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id=?",
                        tenant, requestId) == 1) {
                    // Closing without reading discards the response from this caller's point of view.
                    return;
                }
                Thread.sleep(25);
            }
            throw new AssertionError("Timed out waiting for the lost-ack render request to persist");
        }
    }

    private static CanonicalRenderMuxGate installCanonicalRenderMuxGate(Path root, Path realFfmpeg)
            throws Exception {
        Path wrapper = root.resolve("canonical-render-ffmpeg-wrapper.sh");
        Path armed = root.resolve("hold-after-canonical-mux");
        Path afterMux = root.resolve("canonical-mux-complete.marker");
        Path wrapperPid = root.resolve("canonical-render-wrapper.pid");
        Path dispatchLog = root.resolve("canonical-render-mux-dispatches.log");
        String script = """
                #!/bin/sh
                real=%s
                armed=%s
                after_mux=%s
                wrapper_pid=%s
                dispatch_log=%s
                encoder_killed=%s
                if [ "$1" = "-version" ]; then exec "$real" "$@"; fi
                last=
                for argument in "$@"; do last="$argument"; done
                case "$last" in */out.mp4) ;; *) exec "$real" "$@" ;; esac
                printf '%%s\\n' "$$" >> "$dispatch_log"
                if [ ! -f "$armed" ]; then exec "$real" "$@"; fi
                if [ "$(cat "$armed")" = "kill-encoder" ]; then
                    "$real" -re "$@" &
                    encoder=$!
                    sleep 0.2
                    kill -KILL "$encoder" || exit 1
                    wait "$encoder"
                    result=$?
                    printf '%%s' "$result" > "$encoder_killed.tmp"
                    mv "$encoder_killed.tmp" "$encoder_killed"
                    exit "$result"
                fi
                "$real" "$@"
                result=$?
                if [ "$result" -ne 0 ]; then exit "$result"; fi
                printf '%%s\\n' "$$" > "$wrapper_pid"
                : > "$after_mux"
                while [ -f "$armed" ]; do sleep 0.1; done
                exit 0
                """.formatted(shellQuote(realFfmpeg.toString()), shellQuote(armed.toString()),
                shellQuote(afterMux.toString()), shellQuote(wrapperPid.toString()), shellQuote(dispatchLog.toString()),
                shellQuote(root.resolve("canonical-render-encoder-killed").toString()));
        Files.writeString(wrapper, script, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(wrapper,
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        return new CanonicalRenderMuxGate(wrapper, armed, afterMux, wrapperPid, dispatchLog);
    }

    private static CanonicalRenderProbeGate installCanonicalRenderProbeGate(Path root, Path realFfprobe)
            throws Exception {
        Path wrapper = root.resolve("canonical-render-ffprobe-wrapper.sh");
        Path armed = root.resolve("hold-before-canonical-source-probe");
        Path started = root.resolve("canonical-source-probe-started.marker");
        Path wrapperPid = root.resolve("canonical-render-ffprobe-wrapper.pid");
        Path invocationLog = root.resolve("canonical-render-ffprobe-invocations.log");
        String script = """
                #!/bin/sh
                real=%s
                armed=%s
                started=%s
                wrapper_pid=%s
                invocation_log=%s
                if [ "$1" = "-version" ]; then exec "$real" "$@"; fi
                if [ ! -f "$armed" ]; then exec "$real" "$@"; fi
                printf '%%s\\n' "$$" >> "$invocation_log"
                printf '%%s\\n' "$$" > "$wrapper_pid"
                : > "$started"
                while [ -f "$armed" ]; do sleep 0.1; done
                exec "$real" "$@"
                """.formatted(shellQuote(realFfprobe.toString()), shellQuote(armed.toString()),
                shellQuote(started.toString()), shellQuote(wrapperPid.toString()),
                shellQuote(invocationLog.toString()));
        Files.writeString(wrapper, script, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(wrapper,
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        return new CanonicalRenderProbeGate(wrapper, armed, started, wrapperPid, invocationLog);
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static void awaitFileExists(Path marker, Process launcher, String phase, int timeoutSeconds)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (System.nanoTime() < deadline) {
            if (Files.isRegularFile(marker)) return;
            if (!launcher.isAlive()) {
                throw new AssertionError("Launcher exited before the " + phase + " marker");
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for the " + phase + " marker");
    }

    private static void forceKillLauncherAndMuxWrapper(Process launcher, Path wrapperPidFile) throws Exception {
        List<ProcessHandle> descendants = new ArrayList<>(launcher.toHandle().descendants().toList());
        ProcessHandle wrapper = null;
        if (Files.isRegularFile(wrapperPidFile)) {
            try {
                wrapper = ProcessHandle.of(Long.parseLong(
                        Files.readString(wrapperPidFile, StandardCharsets.UTF_8).strip())).orElse(null);
            } catch (NumberFormatException ignored) { }
        }
        if (wrapper != null) {
            boolean wrapperIsDescendant = false;
            for (ProcessHandle descendant : descendants) {
                if (descendant.pid() == wrapper.pid()) {
                    wrapperIsDescendant = true;
                    break;
                }
            }
            if (!wrapperIsDescendant) descendants.add(wrapper);
        }
        descendants.forEach(handle -> {
            if (handle.isAlive()) handle.destroyForcibly();
        });
        launcher.destroyForcibly();
        assertThat(launcher.waitFor(10, TimeUnit.SECONDS)).isTrue();
        for (ProcessHandle descendant : descendants) {
            if (descendant.isAlive()) descendant.onExit().get(10, TimeUnit.SECONDS);
            assertThat(descendant.isAlive()).as("child process %s has exited", descendant.pid()).isFalse();
        }
        if (wrapper != null) {
            assertThat(wrapper.isAlive()).as("mux wrapper has exited").isFalse();
        }
    }

    private static void assertNoAdditionalMuxInvocation(Path dispatchLog, int expected, int observationSeconds)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(observationSeconds);
        while (System.nanoTime() < deadline) {
            int observed = Files.readAllLines(dispatchLog, StandardCharsets.UTF_8).size();
            assertThat(observed).isLessThanOrEqualTo(expected);
            Thread.sleep(50);
        }
        assertThat(Files.readAllLines(dispatchLog, StandardCharsets.UTF_8)).hasSize(expected);
    }

    private static HttpResponse<String> sendBytes(int port, String tenant, String token, String method,
            String path, byte[] bytes) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Tenant-Id", tenant).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/octet-stream")
                .method(method, HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode awaitCompletedJob(int port, String tenant, String token,
            String jobId, String requestId) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            HttpResponse<String> response = send(port, tenant, token, "GET",
                    "/api/v1/jobs/" + jobId + "?requestId=" + requestId, "", "application/json", null);
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            JsonNode job = JSON.readTree(response.body());
            if ("COMPLETED".equals(job.path("status").asString())) return job;
            assertThat(job.path("status").asString()).as(job.toString()).isIn("ACCEPTED", "RUNNING");
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for diagnostic job readback");
    }

    private static S3Client s3() {
        return S3Client.builder().endpointOverride(LOCALSTACK.getEndpointOverride(S3))
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build();
    }

    private static void stopLauncher(Process process) throws Exception {
        process.destroy();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void deleteBucket(String bucket) {
        try (S3Client s3 = s3()) {
            var objects = s3.listObjectsV2(builder -> builder.bucket(bucket));
            objects.contents().forEach(object -> s3.deleteObject(builder -> builder.bucket(bucket).key(object.key())));
            s3.deleteBucket(builder -> builder.bucket(bucket));
        } catch (Exception ignored) { }
    }

    private static long countRows(String sql, String tenant, String artifactId) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                        POSTGRES.getPassword());
                var statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenant);
            statement.setString(2, artifactId);
            try (var result = statement.executeQuery()) { result.next(); return result.getLong(1); }
        }
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static byte[] syntheticWav() {
        return syntheticWav(0);
    }

    private static byte[] syntheticWav(int sampleSeed) {
        byte[] bytes = new byte[320];
        putAscii(bytes, 0, "RIFF"); putInt(bytes, 4, bytes.length - 8); putAscii(bytes, 8, "WAVE");
        putAscii(bytes, 12, "fmt "); putInt(bytes, 16, 16); putShort(bytes, 20, 1);
        putShort(bytes, 22, 1); putInt(bytes, 24, 16000); putInt(bytes, 28, 32000);
        putShort(bytes, 32, 2); putShort(bytes, 34, 16); putAscii(bytes, 36, "data");
        putInt(bytes, 40, bytes.length - 44);
        for (int offset = 44; offset < bytes.length; offset += 2) putShort(bytes, offset, offset + sampleSeed);
        return bytes;
    }

    private static void putAscii(byte[] bytes, int offset, String value) {
        System.arraycopy(value.getBytes(StandardCharsets.US_ASCII), 0, bytes, offset, value.length());
    }
    private static void putInt(byte[] bytes, int offset, int value) {
        for (int index = 0; index < 4; index++) bytes[offset + index] = (byte) (value >>> (8 * index));
    }
    private static void putShort(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) value; bytes[offset + 1] = (byte) (value >>> 8);
    }
}
