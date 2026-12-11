package com.ghatana.media.integration;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.OperationPurposePair;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.provider.aws.PostgresqlMediaSourceRightsAdministration;
import com.ghatana.media.provider.aws.TestAwsStateInstall;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import com.ghatana.media.integration.MediaDevLiveFixtures.StoredArtifact;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/**
 * J-19 `media.dev.outcome-bounded-quality-improvement` against REAL processes: the real launcher with the durable
 * PostgreSQL + S3 artifact store, the durable request ledger and the V041 head ledger (Testcontainers), real FFmpeg
 * encodes of an FFmpeg-generated noisy video, real Chromium on the Explorer page. Covers: every reported attempt
 * re-encoded independently (byte-identical) and measured with FFmpeg's own ssim/psnr filters, stable measurements
 * and video packets across independent requests, byte-identical same-request report and candidate replay across a
 * launcher restart, a typed abstention, undo that restores the previous head across a restart, wrong tenant/principal
 * 404, missing and revoked rights 403 (replay
 * included), invalid bounds 422, a concurrent duplicate request, cancellation of the real FFmpeg child mid-search, a
 * SIGKILLed encode (UNKNOWN, then exactly one registration), and the durable head rows read back from PostgreSQL.
 * It also applies the exact selected candidate through an isolated TEST-only project timeline fixture, replays both
 * apply and undo after launcher restarts, and refuses stale heads and revoked rights. Those checks cover local route
 * and revision mechanics with fixture-scoped rights and policy; they do not qualify owner rights admission. Missing
 * runtime prerequisites FAIL the test.
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevQualityOptimizationIT {
    private static final String OPTIMIZATIONS = "/dev/v1/quality/optimizations";
    private static final String LINEAGES = "/dev/v1/quality/lineages/";
    private static String referenceArtifactId;
    private static String referenceArtifactVersion;

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void realLauncherSearchesQualityBoundsDeterministicallyAndUndoesAcrossRestartWithBrowserCancellationAndKilledEncode()
            throws Exception {
        String ffmpegEnv = System.getenv("MEDIA_DEV_RENDER_FFMPEG");
        String ffprobeEnv = System.getenv("MEDIA_DEV_RENDER_FFPROBE");
        assertThat(ffmpegEnv).as("MEDIA_DEV_RENDER_FFMPEG").isNotBlank();
        assertThat(ffprobeEnv).as("MEDIA_DEV_RENDER_FFPROBE").isNotBlank();
        Path ffmpeg = Path.of(ffmpegEnv);
        Path ffprobe = Path.of(ffprobeEnv);

        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-quality-" + run;
        String bucket = "media-dev-quality-" + run;
        String schema = "media_dev_quality_" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        int vitePort;
        try (var socket = new java.net.ServerSocket(0)) { vitePort = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-quality-services-");
        Path work = Files.createTempDirectory("media-dev-quality-work-");
        Path log = Files.createTempFile("media-dev-quality-process-", ".log");
        String subject = "media-dev-quality-" + run;
        RSAKey sourceRightsSigningKey = new RSAKeyGenerator(2048).keyID("media-dev-quality-rights-" + run)
                .algorithm(JWSAlgorithm.RS256).generate();
        HttpServer sourceRightsIdp = null;
        MediaSharedAuthGatewayFixture sourceRightsAuthGateway = null;
        String sourceRightsIssuer = null;
        String sourceRightsAuthSchema = "media_auth_" + run;
        String projectWorkspace = null;
        String principal = null;
        Process launcher = null;
        Process browser = null;
        boolean passed = false;
        try {
            sourceRightsIdp = MediaDevProjectTimelineRestartIT.oidcJwksServer(sourceRightsSigningKey);
            sourceRightsIssuer = "http://127.0.0.1:" + sourceRightsIdp.getAddress().getPort() + "/issuer";
            principal = MediaVerifiedIdentityContracts.oidcPrincipalId(sourceRightsIssuer, subject);
            projectWorkspace = com.ghatana.media.launcher.MediaDevProjectTimelineRuntime
                    .developmentWorkspaceId(tenant, principal);
            try (var s3 = s3(LOCALSTACK)) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = new HashMap<>(environment(POSTGRES, LOCALSTACK, bucket, port, schema));
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            environment.put("MEDIA_OIDC_ISSUER", sourceRightsIssuer);
            environment.put("MEDIA_OIDC_AUDIENCE", "ghatana-media");
            environment.put("MEDIA_OIDC_JWKS_URI", sourceRightsIssuer.replaceFirst("/issuer$", "/jwks"));
            environment.put("MEDIA_OIDC_TENANT_CLAIM", "tenant_id");
            environment.put("MEDIA_OIDC_PERMISSION_CLAIMS", "permissions");
            environment.put("MEDIA_OIDC_CLOCK_SKEW_SECONDS", "0");
            environment.put("MEDIA_OIDC_REQUIRED", "true");
            environment.put("MEDIA_DEV_IDENTITY_ENABLED", "false");
            environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            environment.put("MEDIA_DEV_TIMELINE_EDIT_RECEIPT_ENABLED", "true");
            environment.put("MEDIA_DEV_ERASURE_ENABLED", "true");
            environment.put("MEDIA_DEV_RENDER_FFMPEG", ffmpeg.toString());
            environment.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe.toString());
            environment.put("MEDIA_MAX_BODY_BYTES", Integer.toString(16 * 1024 * 1024));
            environment.put("MEDIA_MAX_CHUNK_BYTES", Integer.toString(16 * 1024 * 1024));
            createQualityAuthSchema(sourceRightsAuthSchema);
            String authJdbcUrl = qualityAuthSchemaJdbcUrl(sourceRightsAuthSchema);
            MediaSharedAuthGatewayFixture.migrate(authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
            Instant membershipIssuedAt = Instant.now().minusSeconds(1);
            MediaSharedAuthGatewayFixture.insertMembershipRevision(authJdbcUrl, POSTGRES.getUsername(),
                    POSTGRES.getPassword(), tenant, principal, projectWorkspace, UUID.randomUUID().toString(), 1,
                    "ACTIVE", membershipIssuedAt, membershipIssuedAt.plus(Duration.ofHours(2)), null,
                    Set.of("media.operation-slice.list-projects.v1", "media.operation-slice.create-project.v1",
                            "media.operation-slice.begin-upload.v1", "media.operation-slice.append-upload-chunk.v1",
                            "media.operation-slice.complete-upload.v1", "media.operation.project-timeline.read.v1",
                            "media.operation.project-timeline.write.v1", "media.operation.artifact.derive.v1"));
            sourceRightsAuthGateway = MediaSharedAuthGatewayFixture.start(services.resolve("shared-auth"),
                    authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword(), MediaDevProjectTimelineRestartIT.freePort(),
                    sourceRightsIssuer, sourceRightsIssuer.replaceFirst("/issuer$", "/jwks"),
                    "ghatana-media", "workspace-membership");
            environment.put("AUTH_GATEWAY_URL", sourceRightsAuthGateway.baseUrl());
            environment.put("JAVA_TOOL_OPTIONS", sourceRightsAuthGateway.javaToolOptions());
            String token = issueQualityOidcToken(sourceRightsSigningKey, sourceRightsIssuer, tenant, subject);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            MediaDevProjectTimelineRestartIT.selectWorkspaceContext(port, tenant, token, projectWorkspace);

            // ---- real input: an FFmpeg-generated noisy source so CRF changes quality and size a lot ----
            byte[] source = QualityOptimizationFixture.noisySource(ffmpeg, work);
            byte[] losslessReference = QualityOptimizationFixture.losslessReference(ffmpeg, work);
            Path sourceFile = work.resolve("p-source.mp4");
            Files.write(sourceFile, source);
            Path referenceFile = work.resolve("p-reference.mkv");
            Files.write(referenceFile, losslessReference);
            String sourceId = upload(port, tenant, principal, token, run + "-src", "source.mp4", "video/mp4", source);
            String sourceVersion = storedArtifact(POSTGRES, tenant, principal, sourceId).versionId();
            referenceArtifactId = upload(port, tenant, principal, token, run + "-reference", "reference.mkv",
                    "video/x-matroska", losslessReference);
            referenceArtifactVersion = storedArtifact(POSTGRES, tenant, principal, referenceArtifactId).versionId();
            int uploadedVideos = countArtifacts(tenant, principal, "video/mp4");
            assertThat(uploadedVideos).isEqualTo(1);

            // ---- rights missing: refused, nothing read, encoded or registered ----
            Map<String, Object> request = request("opt-" + run, "lin-" + run, sourceId, sourceVersion,
                    minBytes("ssim", 0.90), 16, 40, 6);
            HttpResponse<String> noRights = send(port, tenant, token, "POST", OPTIMIZATIONS, JSON.writeValueAsString(request));
            assertThat(noRights.statusCode()).as(noRights.body()).isEqualTo(403);
            assertThat(noRights.body()).contains("RIGHTS_DENIED");
            assertThat(countArtifacts(tenant, principal, "video/mp4")).isEqualTo(uploadedVideos);

            // ---- invalid bounds: 422 before the source is even looked up ----
            List<Map<String, Object>> invalid = List.of(
                    request("bad-1", "lin-bad", "x", sourceVersion, minBytes("ssim", 1.5), 16, 40, 6),
                    request("bad-2", "lin-bad", "x", sourceVersion, minBytes("psnr", 5.0), 16, 40, 6),
                    request("bad-3", "lin-bad", "x", sourceVersion, maxBytes("psnr", 10), 16, 40, 6),
                    request("bad-4", "lin-bad", "x", sourceVersion, minBytes("ssim", 0.9), 5, 40, 6),
                    request("bad-5", "lin-bad", "x", sourceVersion, minBytes("ssim", 0.9), 30, 20, 6),
                    request("bad-6", "lin-bad", "x", sourceVersion, minBytes("ssim", 0.9), 16, 40, 0),
                    request("bad-7", "lin-bad", "x", sourceVersion, minBytes("ssim", 0.9), 16, 40, 9),
                    request("bad-8", "lin bad", "x", sourceVersion, minBytes("ssim", 0.9), 16, 40, 6));
            for (Map<String, Object> bad : invalid) {
                HttpResponse<String> refused = send(port, tenant, token, "POST", OPTIMIZATIONS, JSON.writeValueAsString(bad));
                assertThat(refused.statusCode()).as(bad + " " + refused.body()).isEqualTo(422);
                assertThat(refused.body()).contains("QUALITY_PARAMETER_OUT_OF_RANGE");
            }

            // ---- rights granted for the exact version; stale, foreign principal and foreign tenant are 404 ----
            String attestation = attest(port, tenant, token, sourceId, sourceVersion);
            HttpResponse<String> missingReferenceRights = send(port, tenant, token, "POST", OPTIMIZATIONS,
                    JSON.writeValueAsString(request));
            assertThat(missingReferenceRights.statusCode()).as(missingReferenceRights.body()).isEqualTo(403);
            assertThat(missingReferenceRights.body()).contains("RIGHTS_DENIED").contains(referenceArtifactId);
            assertThat(countArtifacts(tenant, principal, "video/mp4")).isEqualTo(uploadedVideos);
            String referenceAttestation = attest(port, tenant, token, referenceArtifactId, referenceArtifactVersion);
            assertThat(referenceAttestation).isNotBlank();
            HttpResponse<String> stale = send(port, tenant, token, "POST", OPTIMIZATIONS, JSON.writeValueAsString(
                    request("stale-" + run, "lin-stale", sourceId, "av1-stale-source-version", minBytes("ssim", 0.9), 16, 40, 4)));
            assertThat(stale.statusCode()).as(stale.body()).isEqualTo(404);
            assertThat(stale.body()).contains("SOURCE_VERSION_NOT_FOUND");
            String otherPrincipalToken = issueQualityOidcToken(
                    sourceRightsSigningKey, sourceRightsIssuer, tenant, "someone-else-" + run);
            String otherPrincipal = MediaVerifiedIdentityContracts.oidcPrincipalId(
                    sourceRightsIssuer, "someone-else-" + run);
            String otherPrincipalWorkspace = com.ghatana.media.launcher.MediaDevProjectTimelineRuntime
                    .developmentWorkspaceId(tenant, otherPrincipal);
            insertQualityMembership(authJdbcUrl, tenant, otherPrincipal, otherPrincipalWorkspace);
            MediaDevProjectTimelineRestartIT.selectWorkspaceContext(
                    port, tenant, otherPrincipalToken, otherPrincipalWorkspace);
            assertThat(send(port, tenant, otherPrincipalToken, "POST", OPTIMIZATIONS, JSON.writeValueAsString(request)).statusCode())
                    .isEqualTo(404);
            String otherTenant = tenant + "-other";
            String otherTenantToken = issueQualityOidcToken(sourceRightsSigningKey, sourceRightsIssuer, otherTenant, subject);
            String otherTenantWorkspace = com.ghatana.media.launcher.MediaDevProjectTimelineRuntime
                    .developmentWorkspaceId(otherTenant, principal);
            insertQualityMembership(authJdbcUrl, otherTenant, principal, otherTenantWorkspace);
            MediaDevProjectTimelineRestartIT.selectWorkspaceContext(
                    port, otherTenant, otherTenantToken, otherTenantWorkspace);
            HttpResponse<String> foreignTenant = send(port, otherTenant, otherTenantToken, "POST", OPTIMIZATIONS,
                    JSON.writeValueAsString(request));
            assertThat(foreignTenant.statusCode()).as(foreignTenant.body()).isEqualTo(404);
            assertThat(foreignTenant.body()).contains("SOURCE_VERSION_NOT_FOUND");
            assertThat(send(port, otherTenant, otherTenantToken, "GET", LINEAGES + "lin-" + run, null).statusCode()).isEqualTo(404);
            assertThat(countArtifacts(tenant, principal, "video/mp4")).isEqualTo(uploadedVideos);

            // ---- the optimization: real encodes, measured, a NEW immutable version, source untouched ----
            long started = System.nanoTime();
            JsonNode created = post(port, tenant, token, OPTIMIZATIONS, request, 201);
            long searchMillis = (System.nanoTime() - started) / 1_000_000;
            System.out.println("J19-IT-SEARCH millis=" + searchMillis + " attempts=" + created.path("report").path("attempts").size());
            assertThat(created.path("outcome").asString()).isEqualTo("SELECTED");
            JsonNode report = created.path("report");
            assertThat(report.path("reference").path("artifactId").asString()).isEqualTo(referenceArtifactId);
            assertThat(report.path("reference").path("artifactVersionId").asString()).isEqualTo(referenceArtifactVersion);
            assertThat(report.path("objective").path("source").path("artifactVersionId").asString()).isEqualTo(sourceVersion);
            assertThat(report.path("objective").path("reference").path("artifactVersionId").asString())
                    .isEqualTo(referenceArtifactVersion);
            assertThat(report.path("presentationClock").path("exactPresentationInstants").size()).isGreaterThan(0);
            JsonNode originalMeasurement = report.path("originalMeasurement");
            assertThat(originalMeasurement.path("metric").asString()).isEqualTo("ssim");
            assertThat(originalMeasurement.path("status").asString()).isEqualTo("OBSERVED");
            assertThat(originalMeasurement.path("currentness").asString()).isEqualTo("CURRENT");
            assertThat(originalMeasurement.path("meanSsimY").asDouble()).isCloseTo(
                    VideoEnhancementFixture.ffmpegSsimY(ffmpeg, sourceFile, referenceFile), offset(0.02));
            assertThat(originalMeasurement.path("globalPsnrY").asDouble()).isCloseTo(
                    VideoEnhancementFixture.ffmpegPsnrY(ffmpeg, sourceFile, referenceFile), offset(0.3));
            JsonNode attempts = report.path("attempts");
            assertThat(attempts.size()).isBetween(2, 6);
            int chosenIndex = report.path("chosenAttempt").asInt();
            JsonNode chosenAttempt = attempts.get(chosenIndex - 1);
            assertThat(chosenAttempt.path("feasible").asBoolean()).isTrue();
            assertThat(chosenAttempt.path("meanSsimY").asDouble()).isGreaterThanOrEqualTo(0.90);
            assertThat(chosenAttempt.path("bytes").asLong()).isLessThan(source.length);
            for (JsonNode attempt : attempts) {
                if (attempt.path("feasible").asBoolean()) {
                    assertThat(attempt.path("bytes").asLong()).isGreaterThanOrEqualTo(chosenAttempt.path("bytes").asLong());
                } else {
                    assertThat(attempt.path("meanSsimY").asDouble() < 0.90 || attempt.path("bytes").asLong() >= source.length).isTrue();
                }
            }
            // Independent verification of every attempt against the real encoder and FFmpeg's own metrics.
            String comment = QualityOptimizationFixture.containerComment(tenant, principal, "opt-" + run);
            Map<Integer, byte[]> independentByCrf = new HashMap<>();
            for (JsonNode attempt : attempts) {
                int crf = attempt.path("crf").asInt();
                byte[] independent = QualityOptimizationFixture.independentEncode(ffmpeg, work, sourceFile, crf, comment);
                independentByCrf.put(crf, independent);
                Path encoded = work.resolve("p-attempt-" + crf + ".mp4");
                Files.write(encoded, independent);
                assertThat(QualityOptimizationFixture.streamSha256(ffmpeg, encoded))
                        .as("attempt crf %d is a real reproducible encode", crf).isEqualTo(attempt.path("videoStreamSha256").asString());
                assertThat((long) independent.length).isEqualTo(attempt.path("bytes").asLong());
                assertThat(attempt.path("globalPsnrY").asDouble()).isCloseTo(
                        VideoEnhancementFixture.ffmpegPsnrY(ffmpeg, encoded, referenceFile), offset(0.3));
                assertThat(attempt.path("meanSsimY").asDouble()).isCloseTo(
                        VideoEnhancementFixture.ffmpegSsimY(ffmpeg, encoded, referenceFile), offset(0.02));
            }
            String chosenId = created.path("chosen").path("artifactId").asString();
            String chosenVersion = created.path("chosen").path("artifactVersionId").asString();
            String reportId = created.path("reportArtifact").path("artifactId").asString();
            String reportVersion = created.path("reportArtifact").path("artifactVersionId").asString();
            String reportRef = new MediaArtifactVersionReference(reportId, reportVersion).canonicalRef();
            String reportSha = created.path("reportSha256").asString();
            String chosenSha = created.path("chosen").path("sha256").asString();
            String chosenStream = chosenAttempt.path("videoStreamSha256").asString();
            assertThat(chosenSha).as("the registered file is exactly the independent encode")
                    .isEqualTo(sha256(independentByCrf.get(chosenAttempt.path("crf").asInt())));
            assertThat(chosenId).isNotEqualTo(sourceId);
            StoredArtifact chosenRow = storedArtifact(POSTGRES, tenant, principal, chosenId);
            assertThat(chosenRow.contentType()).isEqualTo("video/mp4");
            assertThat(sha256(s3Bytes(LOCALSTACK, bucket, chosenRow))).isEqualTo(chosenSha);
            Path storedChosen = work.resolve("p-stored-chosen.mp4");
            Files.write(storedChosen, s3Bytes(LOCALSTACK, bucket, chosenRow));
            assertThat(QualityOptimizationFixture.streamSha256(ffmpeg, storedChosen))
                    .as("the stored bytes carry exactly the measured video packets").isEqualTo(chosenStream);
            assertThat(s3Bytes(LOCALSTACK, bucket, storedArtifact(POSTGRES, tenant, principal, sourceId)))
                    .as("the source is untouched").isEqualTo(source);
            int mp4sBeforeCandidateAsSource = countArtifacts(tenant, principal, "video/mp4");
            HttpResponse<String> candidateWithoutRights = send(port, tenant, token, "POST", OPTIMIZATIONS,
                    JSON.writeValueAsString(request("candidate-rights-" + run, "lin-candidate-rights-" + run,
                            chosenId, chosenVersion, minBytes("ssim", 0.9), 16, 40, 4)));
            assertThat(candidateWithoutRights.statusCode()).as(candidateWithoutRights.body()).isEqualTo(403);
            assertThat(candidateWithoutRights.body()).contains("RIGHTS_DENIED").contains(chosenId);
            assertThat(countArtifacts(tenant, principal, "video/mp4"))
                    .as("a derived candidate receives no inherited PROCESSING admission and registers no new output")
                    .isEqualTo(mp4sBeforeCandidateAsSource);
            // The registered report record carries exactly the report in the response and its canonical digest.
            JsonNode record = JSON.readTree(s3Bytes(LOCALSTACK, bucket, storedArtifact(POSTGRES, tenant, principal, reportId)));
            assertThat(record.path("report")).isEqualTo(report);
            assertThat(record.path("reportSha256").asString()).isEqualTo(reportSha);
            assertThat(sha256(JSON.writeValueAsBytes(report))).as("the digest is of the canonical report bytes").isEqualTo(reportSha);
            assertThat(record.path("requestId").asString()).isEqualTo("opt-" + run);
            assertThat(headKinds(tenant, "lin-" + run)).containsExactly("BASE", "APPLY");
            assertThat(created.path("lineage").path("head").path("artifactVersionId").asString()).isEqualTo(chosenVersion);

            // ---- replay and conflict ----
            JsonNode replay = post(port, tenant, token, OPTIMIZATIONS, request, 200);
            assertThat(replay.path("replayed").asBoolean()).isTrue();
            assertThat(replay.path("reportArtifact").path("artifactId").asString()).isEqualTo(reportId);
            assertThat(replay.path("report")).isEqualTo(report);
            Map<String, Object> reused = new HashMap<>(request);
            reused.put("target", minBytes("ssim", 0.92));
            HttpResponse<String> reusedResponse = send(port, tenant, token, "POST", OPTIMIZATIONS, JSON.writeValueAsString(reused));
            assertThat(reusedResponse.statusCode()).as(reusedResponse.body()).isEqualTo(409);
            assertThat(reusedResponse.body()).contains("QUALITY_REQUEST_ID_REUSED");
            HttpResponse<String> moved = send(port, tenant, token, "POST", OPTIMIZATIONS, JSON.writeValueAsString(
                    request("moved-" + run, "lin-" + run, sourceId, sourceVersion, minBytes("ssim", 0.90), 16, 40, 6)));
            assertThat(moved.statusCode()).as(moved.body()).isEqualTo(409);
            assertThat(moved.body()).contains("LINEAGE_HEAD_MOVED").contains(chosenVersion);

            // ---- a concurrent duplicate: exactly one search registers, the other replays or waits ----
            Map<String, Object> dup = request("dup-" + run, "lin-dup-" + run, sourceId, sourceVersion,
                    minBytes("ssim", 0.90), 16, 40, 4);
            int mp4sBeforeDup = countArtifacts(tenant, principal, "video/mp4");
            final String dupToken = token;
            final int dupPort = port;
            List<CompletableFuture<HttpResponse<String>>> pair = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                pair.add(CompletableFuture.supplyAsync(() -> {
                    try { return send(dupPort, tenant, dupToken, "POST", OPTIMIZATIONS, JSON.writeValueAsString(dup)); }
                    catch (Exception failure) { throw new IllegalStateException(failure); }
                }));
            }
            List<Integer> statuses = new ArrayList<>();
            for (var future : pair) {
                HttpResponse<String> response = future.get(10, TimeUnit.MINUTES);
                statuses.add(response.statusCode());
                assertThat(response.statusCode()).as(response.body()).isIn(200, 201, 409);
                if (response.statusCode() == 409) assertThat(response.body()).contains("REQUEST_IN_PROGRESS");
            }
            assertThat(statuses).contains(201);
            assertThat(countArtifacts(tenant, principal, "video/mp4")).as("one chosen video for the duplicated request")
                    .isEqualTo(mp4sBeforeDup + 1);
            assertThat(headKinds(tenant, "lin-dup-" + run)).containsExactly("BASE", "APPLY");
            JsonNode dupReplay = post(port, tenant, token, OPTIMIZATIONS, dup, 200);
            assertThat(dupReplay.path("replayed").asBoolean()).isTrue();

            // ---- undo restores the exact previous head ----
            Map<String, Object> staleUndo = Map.of("requestId", "undo-stale-" + run, "expectedHeadArtifactVersionId", sourceVersion);
            HttpResponse<String> staleUndoResponse = send(port, tenant, token, "POST", LINEAGES + "lin-" + run + "/undo",
                    JSON.writeValueAsString(staleUndo));
            assertThat(staleUndoResponse.statusCode()).as(staleUndoResponse.body()).isEqualTo(409);
            String undoPath = LINEAGES + "lin-" + run + "/undo";
            Map<String, Object> undoRequest = Map.of("requestId", "undo-" + run,
                    "expectedHeadArtifactVersionId", chosenVersion);
            JsonNode undone = post(port, tenant, token, undoPath, undoRequest, 201);
            assertThat(undone.path("head").path("artifactId").asString()).isEqualTo(sourceId);
            assertThat(undone.path("head").path("artifactVersionId").asString()).isEqualTo(sourceVersion);
            assertThat(headKinds(tenant, "lin-" + run)).containsExactly("BASE", "APPLY", "UNDO");
            assertThat(s3Bytes(LOCALSTACK, bucket, storedArtifact(POSTGRES, tenant, principal, chosenId)))
                    .as("the undone version is kept, immutable").hasSize(chosenAttempt.path("bytes").asInt());

            // ---- abstention: a typed outcome, no chosen version, no lineage ----
            int mp4sBeforeAbstain = countArtifacts(tenant, principal, "video/mp4");
            JsonNode abstained = post(port, tenant, token, OPTIMIZATIONS, request("abstain-" + run, "lin-abstain-" + run,
                    sourceId, sourceVersion, minBytes("ssim", 0.9999), 30, 40, 6), 201);
            assertThat(abstained.path("outcome").asString()).isEqualTo("ABSTAINED");
            assertThat(abstained.path("chosen").isNull()).isTrue();
            assertThat(abstained.path("report").path("abstainReason").asString()).isEqualTo("NO_ATTEMPT_MET_TARGET");
            for (JsonNode attempt : abstained.path("report").path("attempts")) {
                assertThat(attempt.path("feasible").asBoolean()).isFalse();
            }
            assertThat(countArtifacts(tenant, principal, "video/mp4")).as("an abstention registers no video").isEqualTo(mp4sBeforeAbstain);
            assertThat(headKinds(tenant, "lin-abstain-" + run)).isEmpty();
            assertThat(send(port, tenant, token, "GET", LINEAGES + "lin-abstain-" + run, null).statusCode()).isEqualTo(404);

            // ---- cancellation mid-search: the real FFmpeg child is killed, nothing registered ----
            int mp4sBeforeCancel = countArtifacts(tenant, principal, "video/mp4");
            int jsonBeforeCancel = countArtifacts(tenant, principal, "application/json");
            Map<String, Object> cancelRequest = request("cancel-" + run, "lin-cancel-" + run, sourceId, sourceVersion,
                    minBytes("ssim", 0.90), 16, 40, 6);
            CompletableFuture<HttpResponse<String>> inFlight = background(port, tenant, token, cancelRequest);
            ProcessHandle encoder = awaitEncoder(launcher);
            assertThat(encoder).as("the FFmpeg encode child of the launcher must be observed running").isNotNull();
            assertThat(inFlight.isDone()).isFalse();
            HttpResponse<String> cancel = send(port, tenant, token, "POST", OPTIMIZATIONS + "/cancel-" + run + "/cancel", "{}");
            assertThat(cancel.statusCode()).as(cancel.body()).isEqualTo(200);
            HttpResponse<String> cancelled = inFlight.get(2, TimeUnit.MINUTES);
            assertThat(cancelled.statusCode()).as(cancelled.body()).isEqualTo(409);
            assertThat(cancelled.body()).contains("OPTIMIZATION_CANCELLED");
            Thread.sleep(300);
            assertThat(encoder.isAlive()).as("the cancelled encode process is gone").isFalse();
            assertThat(countArtifacts(tenant, principal, "video/mp4")).isEqualTo(mp4sBeforeCancel);
            assertThat(countArtifacts(tenant, principal, "application/json")).isEqualTo(jsonBeforeCancel);
            assertThat(headKinds(tenant, "lin-cancel-" + run)).isEmpty();
            JsonNode afterCancel = post(port, tenant, token, OPTIMIZATIONS, cancelRequest, 201);
            assertThat(afterCancel.path("outcome").asString()).isEqualTo("SELECTED");
            assertThat(countArtifacts(tenant, principal, "video/mp4")).isEqualTo(mp4sBeforeCancel + 1);

            // ---- the encode is SIGKILLed: UNKNOWN, nothing registered, one registration on retry ----
            int mp4sBeforeKill = countArtifacts(tenant, principal, "video/mp4");
            Map<String, Object> killRequest = request("kill-" + run, "lin-kill-" + run, sourceId, sourceVersion,
                    minBytes("ssim", 0.90), 16, 40, 4);
            inFlight = background(port, tenant, token, killRequest);
            ProcessHandle victim = awaitEncoder(launcher);
            assertThat(victim).isNotNull();
            victim.destroyForcibly();
            HttpResponse<String> unknown = inFlight.get(2, TimeUnit.MINUTES);
            assertThat(unknown.statusCode()).as(unknown.body()).isEqualTo(503);
            assertThat(unknown.body()).contains("OPTIMIZATION_OUTCOME_UNKNOWN").contains("\"outcome\":\"UNKNOWN\"");
            assertThat(countArtifacts(tenant, principal, "video/mp4")).isEqualTo(mp4sBeforeKill);
            assertThat(headKinds(tenant, "lin-kill-" + run)).isEmpty();
            assertThat(post(port, tenant, token, OPTIMIZATIONS, killRequest, 201).path("outcome").asString()).isEqualTo("SELECTED");
            assertThat(post(port, tenant, token, OPTIMIZATIONS, killRequest, 200).path("replayed").asBoolean()).isTrue();
            assertThat(countArtifacts(tenant, principal, "video/mp4")).isEqualTo(mp4sBeforeKill + 1);

            // ---- restart #1: replay without running FFmpeg, the undo survived, and a twin run is byte-identical ----
            stopLauncher(launcher);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            token = issueQualityOidcToken(sourceRightsSigningKey, sourceRightsIssuer, tenant, subject);
            MediaDevProjectTimelineRestartIT.selectWorkspaceContext(port, tenant, token, projectWorkspace);
            long replayStarted = System.nanoTime();
            JsonNode afterRestart = post(port, tenant, token, OPTIMIZATIONS, request, 200);
            System.out.println("J19-IT-REPLAY-AFTER-RESTART millis=" + (System.nanoTime() - replayStarted) / 1_000_000);
            assertThat(afterRestart.path("replayed").asBoolean()).isTrue();
            assertThat(afterRestart.path("reportSha256").asString()).isEqualTo(reportSha);
            assertThat(afterRestart.path("report")).isEqualTo(report);
            JsonNode lineageAfter = get(port, tenant, token, LINEAGES + "lin-" + run, 200);
            assertThat(lineageAfter.path("head").path("artifactVersionId").asString()).isEqualTo(sourceVersion);
            assertThat(lineageAfter.path("events").size()).isEqualTo(3);
            JsonNode recoveredUndo = post(port, tenant, token, undoPath, undoRequest, 200);
            assertThat(recoveredUndo.path("replayed").asBoolean()).isTrue();
            assertThat(recoveredUndo.path("head")).isEqualTo(undone.path("head"));
            assertThat(recoveredUndo.path("undone")).isEqualTo(undone.path("undone"));
            Map<String, Object> reboundUndo = Map.of("requestId", "undo-" + run,
                    "expectedHeadArtifactVersionId", sourceVersion);
            HttpResponse<String> rebound = send(port, tenant, token, "POST", undoPath,
                    JSON.writeValueAsString(reboundUndo));
            assertThat(rebound.statusCode()).as(rebound.body()).isEqualTo(409);
            assertThat(JSON.readTree(rebound.body()).path("error").path("code").asString())
                    .isEqualTo("QUALITY_REQUEST_ID_REUSED");
            assertThat(headKinds(tenant, "lin-" + run)).containsExactly("BASE", "APPLY", "UNDO");
            JsonNode reopened = get(port, tenant, token, OPTIMIZATIONS + "/" + reportId, 200);
            assertThat(reopened.path("report")).isEqualTo(report);
            JsonNode chosenCandidateRef = created.path("chosen").path("lineage").path("optimization")
                    .path("measured").path("candidateArtifactVersionRef");
            assertThat(chosenCandidateRef.path("artifactId").asString()).isEqualTo(chosenId);
            assertThat(chosenCandidateRef.path("artifactVersionId").asString()).isEqualTo(chosenVersion);
            assertThat(chosenCandidateRef.path("sha256").asString()).isEqualTo(chosenSha);
            assertThat(chosenCandidateRef.path("contentType").asString()).isEqualTo("video/mp4");
            assertThat(created.path("report").path("candidateArtifactVersionRef")).isEqualTo(chosenCandidateRef);
            assertThat(reopened.path("chosen").path("lineage").path("optimization").path("measured")
                    .path("candidateArtifactVersionRef")).isEqualTo(chosenCandidateRef);
            assertThat(reopened.path("chosen")).isEqualTo(created.path("chosen"));
            assertThat(reopened.path("reportArtifact")).isEqualTo(created.path("reportArtifact"));
            assertThat(exactContent(port, tenant, token, sourceId, sourceVersion, sha256(source))).isEqualTo(source);
            assertThat(exactContent(port, tenant, token, chosenId, chosenVersion, chosenSha))
                    .isEqualTo(independentByCrf.get(chosenAttempt.path("crf").asInt()));
            JsonNode reopenedReport = reopened.path("reportArtifact");
            assertThat(JSON.readTree(exactContent(port, tenant, token, reportId,
                    reopenedReport.path("artifactVersionId").asString(), reopenedReport.path("sha256").asString())))
                    .isEqualTo(record);
            // A distinct request produces the same stable measurements, with its own exact candidate-version binding.
            JsonNode twin = post(port, tenant, token, OPTIMIZATIONS, request("twin-" + run, "lin-twin-" + run, sourceId,
                    sourceVersion, minBytes("ssim", 0.90), 16, 40, 6), 201);
            assertThat(stableQualityReport(twin.path("report"))).isEqualTo(stableQualityReport(report));
            JsonNode twinCandidateRef = twin.path("report").path("candidateArtifactVersionRef");
            assertThat(twinCandidateRef.path("artifactId").asString())
                    .isEqualTo(twin.path("chosen").path("artifactId").asString());
            assertThat(twinCandidateRef.path("artifactVersionId").asString())
                    .isEqualTo(twin.path("chosen").path("artifactVersionId").asString());
            assertThat(twinCandidateRef.path("sha256").asString())
                    .isEqualTo(twin.path("chosen").path("sha256").asString());
            int twinChosenAttempt = twin.path("report").path("chosenAttempt").asInt();
            assertThat(twin.path("report").path("attempts").get(twinChosenAttempt - 1)
                    .path("candidateArtifactVersionRef")).isEqualTo(twinCandidateRef);
            String twinReportSha = twin.path("reportSha256").asString();
            assertThat(twinReportSha).isNotEqualTo(reportSha);
            assertThat(sha256(JSON.writeValueAsBytes(twin.path("report")))).isEqualTo(twinReportSha);
            String twinCandidateId = twin.path("chosen").path("artifactId").asString();
            String twinCandidateVersion = twin.path("chosen").path("artifactVersionId").asString();
            String twinCandidateSha = twin.path("chosen").path("sha256").asString();
            String twinReportId = twin.path("reportArtifact").path("artifactId").asString();
            String twinReportVersion = twin.path("reportArtifact").path("artifactVersionId").asString();
            String twinReportRef = new MediaArtifactVersionReference(twinReportId, twinReportVersion).canonicalRef();
            Path twinChosen = work.resolve("p-twin-chosen.mp4");
            Files.write(twinChosen, s3Bytes(LOCALSTACK, bucket, storedArtifact(POSTGRES, tenant, principal,
                    twin.path("chosen").path("artifactId").asString())));
            assertThat(QualityOptimizationFixture.streamSha256(ffmpeg, twinChosen))
                    .as("the chosen video packets are byte-identical too").isEqualTo(chosenStream);
            assertThat(twin.path("chosen").path("sha256").asString()).as("distinct stored file, same packets")
                    .isNotEqualTo(chosenSha);
            assertThat(twin.path("reportArtifact").path("artifactId").asString()).isNotEqualTo(reportId);

            // ---- real Chromium on the Explorer page, with a launcher restart in the middle ----
            Path repoRoot = findMediaRepoRoot();
            Path browserScript = repoRoot.resolve("apps/media-experience-explorer/test/dev-quality-optimization-live-browser.mjs");
            assertThat(browserScript).exists();
            Path viteBinary = findViteBinary(repoRoot);
            Path playwrightModule = findPlaywrightModule(repoRoot);
            String viteVersion = packageVersion(viteBinary);
            assertThat(viteVersion).isIn("7.3.1", "8.3.0");
            ProcessBuilder builder = new ProcessBuilder("node", browserScript.toString());
            builder.directory(repoRoot.toFile());
            builder.redirectError(ProcessBuilder.Redirect.appendTo(log.toFile()));
            Map<String, String> env = builder.environment();
            env.put("MEDIA_DEV_QUALITY_BROWSER_TOKEN", token);
            env.put("MEDIA_DEV_QUALITY_BROWSER_SOURCE_ID", sourceId);
            env.put("MEDIA_DEV_QUALITY_BROWSER_SOURCE_VERSION", sourceVersion);
            env.put("MEDIA_DEV_QUALITY_BROWSER_REFERENCE_ID", referenceArtifactId);
            env.put("MEDIA_DEV_QUALITY_BROWSER_REFERENCE_VERSION", referenceArtifactVersion);
            env.put("MEDIA_DEV_QUALITY_BROWSER_REFERENCE_PROVENANCE", "fixture.j19.lossless-reference.v1");
            env.put("MEDIA_DEV_QUALITY_BROWSER_VITE_PORT", Integer.toString(vitePort));
            env.put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(port));
            env.put("MEDIA_DEV_VITE_BINARY", viteBinary.toString());
            env.put("MEDIA_DEV_VITE_VERSION", viteVersion);
            env.put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwrightModule.toString());
            int mp4sBeforeBrowser = countArtifacts(tenant, principal, "video/mp4");
            browser = builder.start();
            String browserLineage;
            try (BufferedReader output = new BufferedReader(new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8));
                    BufferedWriter input = new BufferedWriter(new OutputStreamWriter(browser.getOutputStream(), StandardCharsets.UTF_8))) {
                JsonNode optimized = readBrowserEvent(browser, output, "optimized", log, 900);
                System.out.println("J19-BROWSER-OPTIMIZED " + optimized);
                browserLineage = optimized.path("lineageId").asString();
                JsonNode browserReadback = get(port, tenant, token,
                        OPTIMIZATIONS + "/" + optimized.path("reportArtifactId").asString(), 200);
                assertThat(stableQualityReport(browserReadback.path("report"))).isEqualTo(stableQualityReport(report));
                assertThat(browserReadback.path("reportSha256").asString()).isEqualTo(optimized.path("reportSha").asString());
                assertThat(optimized.path("reportSha").asString()).isNotEqualTo(reportSha);
                assertThat(optimized.path("chosenAttempt").asInt()).isEqualTo(chosenIndex);
                assertThat(headKinds(tenant, browserLineage)).startsWith("BASE", "APPLY");
                StoredArtifact browserChosen = storedArtifact(POSTGRES, tenant, principal, optimized.path("chosenArtifactId").asString());
                JsonNode browserCandidateRef = browserReadback.path("report").path("candidateArtifactVersionRef");
                assertThat(browserCandidateRef.path("artifactId").asString()).isEqualTo(optimized.path("chosenArtifactId").asString());
                assertThat(browserCandidateRef.path("artifactVersionId").asString()).isEqualTo(browserChosen.versionId());
                assertThat(browserCandidateRef.path("sha256").asString()).isEqualTo(browserChosen.sha256());
                int browserChosenAttempt = browserReadback.path("report").path("chosenAttempt").asInt();
                assertThat(browserReadback.path("report").path("attempts").get(browserChosenAttempt - 1)
                        .path("candidateArtifactVersionRef")).isEqualTo(browserCandidateRef);
                Path browserFile = work.resolve("p-browser-chosen.mp4");
                Files.write(browserFile, s3Bytes(LOCALSTACK, bucket, browserChosen));
                assertThat(QualityOptimizationFixture.streamSha256(ffmpeg, browserFile)).isEqualTo(chosenStream);
                readBrowserEvent(browser, output, "undone", log, 120);
                assertThat(headKinds(tenant, browserLineage)).containsExactly("BASE", "APPLY", "UNDO");
                JsonNode abstainedByPage = readBrowserEvent(browser, output, "abstained", log, 900);
                assertThat(abstainedByPage.path("attempts").asInt()).isPositive();
                JsonNode cancelledByPage = readBrowserEvent(browser, output, "cancelled", log, 900);
                assertThat(headKinds(tenant, cancelledByPage.path("lineageId").asString())).isEmpty();
                assertThat(countArtifacts(tenant, principal, "video/mp4")).as("only the page's chosen video was added")
                        .isEqualTo(mp4sBeforeBrowser + 1);

                stopLauncher(launcher);
                launcher = startLauncher(classpath, environment, log);
                awaitReady(launcher, port);
                token = issueQualityOidcToken(sourceRightsSigningKey, sourceRightsIssuer, tenant, subject);
                MediaDevProjectTimelineRestartIT.selectWorkspaceContext(port, tenant, token, projectWorkspace);
                input.write("host-restarted " + token + "\n");
                input.flush();
                readBrowserEvent(browser, output, "readback", log, 180);
                assertThat(browser.waitFor(120, TimeUnit.SECONDS)).isTrue();
                assertThat(browser.exitValue()).as("live browser script must pass; see " + log).isZero();
            }
            browser = null;

            // ---- TEST-only project timeline apply and undo: scoped fixture rights, policy, and durable receipts ----
            projectWorkspace = get(port, tenant, token, "/dev/v1/context", 200)
                    .path("selectedAuthorizedWorkspaceId").asString();
            assertThat(projectWorkspace).isEqualTo(com.ghatana.media.launcher.MediaDevProjectTimelineRuntime
                    .developmentWorkspaceId(tenant, principal));
            String sourceWorkspace = artifactWorkspace(tenant, principal, sourceId, sourceVersion);
            String candidateWorkspace = artifactWorkspace(tenant, principal, chosenId, chosenVersion);
            String twinCandidateWorkspace = artifactWorkspace(
                    tenant, principal, twinCandidateId, twinCandidateVersion);
            assertThat(sourceWorkspace).as("original source is owned by the selected project workspace")
                    .isEqualTo(projectWorkspace);
            assertThat(candidateWorkspace).as("derived candidate is registered in the project workspace")
                    .isEqualTo(projectWorkspace);
            assertThat(twinCandidateWorkspace).as("second derived candidate is registered in the project workspace")
                    .isEqualTo(projectWorkspace);

            JsonNode projectCreated = post(port, tenant, token, "/dev/v1/projects", Map.of(
                    "selectedAuthorizedWorkspaceId", projectWorkspace,
                    "title", "J-19 quality apply " + run,
                    "requestId", "j19-quality-project-" + run), 201);
            String projectId = projectCreated.path("project").path("projectId").asString();
            String head = projectCreated.path("initialRevision").path("revisionId").asString();
            JsonNode timelineCreated = post(port, tenant, token, "/dev/v1/projects/" + projectId + "/timelines", Map.of(
                    "expectedHeadRevisionId", head, "timelineId", "timeline-quality",
                    "requestId", "j19-quality-timeline-" + run), 201);
            JsonNode emptyTimelineRevision = timelineCreated.path("revision");
            String timelineRevisionId = emptyTimelineRevision.path("revisionId").asString();
            String emptyTimelineSemanticId = emptyTimelineRevision.path("timelines").get(0)
                    .path("semanticVersionId").asString();
            String editsPath = "/dev/v1/projects/" + projectId + "/timelines/timeline-quality/edits";
            String applyPath = "/dev/v1/quality/projects/" + projectId
                    + "/timelines/timeline-quality/clips/clip-quality/apply";
            String projectUndoPath = "/dev/v1/quality/projects/" + projectId
                    + "/timelines/timeline-quality/clips/clip-quality/undo";
            QualitySourceUseRef originalRef = new QualitySourceUseRef(sourceId, sourceVersion,
                    storedArtifact(POSTGRES, tenant, principal, sourceId).sha256(),
                    "test-fixture:j19-quality-original-input.v1." + run);
            QualitySourceUseRef candidateRef = new QualitySourceUseRef(chosenId, chosenVersion, chosenSha, reportRef);
            QualitySourceUseRef twinProjectCandidateRights = new QualitySourceUseRef(
                    twinCandidateId, twinCandidateVersion, twinCandidateSha, twinReportRef);
            assertThat(originalRef.provenanceRef()).isNotEqualTo(candidateRef.provenanceRef());
            assertThat(twinProjectCandidateRights.provenanceRef()).isNotEqualTo(candidateRef.provenanceRef());
            List<Map<String, Object>> sourceUseRules = new ArrayList<>();
            stopLauncher(launcher);
            launcher = null;
            provisionQualityProjectSourceRights(environment, tenant, principal, projectWorkspace,
                    List.of(originalRef, candidateRef, twinProjectCandidateRights), run);
            addQualityProjectSourceUseRules(sourceUseRules, run, tenant, principal, projectWorkspace, projectId,
                    "timeline-quality", timelineRevisionId, timelineRevisionId, emptyTimelineSemanticId,
                    List.of(originalRef));
            Path policySnapshot = work.resolve("j19-quality-source-use-seed.json");
            writeQualityProjectSourceUseSnapshot(policySnapshot, environment, run, "seed", sourceUseRules);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            token = issueQualityOidcToken(sourceRightsSigningKey, sourceRightsIssuer, tenant, subject);
            MediaDevProjectTimelineRestartIT.selectWorkspaceContext(port, tenant, token, projectWorkspace);

            Map<String, Object> time0 = Map.of("ticks", "0", "rateNumerator", "25", "rateDenominator", "1",
                    "clock", "SOURCE_PRESENTATION");
            Map<String, Object> time1 = Map.of("ticks", "25", "rateNumerator", "25", "rateDenominator", "1",
                    "clock", "SOURCE_PRESENTATION");
            Map<String, Object> story0 = Map.of("ticks", "0", "rateNumerator", "25", "rateDenominator", "1",
                    "clock", "STORY");
            Map<String, Object> story1 = Map.of("ticks", "25", "rateNumerator", "25", "rateDenominator", "1",
                    "clock", "STORY");
            Map<String, Object> originalClip = Map.of("clipId", "clip-quality", "sceneId", "scene-quality",
                    "trackId", "track-quality", "source", Map.of("artifactId", sourceId,
                            "artifactVersionId", sourceVersion),
                    "sourceIn", time0, "sourceOut", time1, "storyStart", story0, "storyDuration", story1);
            HttpResponse<String> seedResponse = send(port, tenant, token, "POST", editsPath,
                    JSON.writeValueAsString(Map.of(
                            "expectedHeadRevisionId", timelineRevisionId, "requestId", "j19-quality-seed-" + run,
                            "edits", List.of(
                                    Map.of("type", "addScene", "sceneId", "scene-quality", "order", 0),
                                    Map.of("type", "addTrack", "trackId", "track-quality", "sceneId", "scene-quality",
                                            "trackKind", "VIDEO", "order", 0),
                                    Map.of("type", "putClip", "clip", originalClip)))));
            assertThat(seedResponse.statusCode()).as(seedResponse.body() + "\nJ19 source-use policy audit: %s",
                    qualitySourceUsePolicyAudit(tenant, principal, sourceVersion)).isEqualTo(201);
            JsonNode seeded = JSON.readTree(seedResponse.body());
            String seedRevisionId = seeded.path("revision").path("revisionId").asString();
            String seedTimelineSemanticId = seeded.path("revision").path("timelines").get(0)
                    .path("semanticVersionId").asString();
            JsonNode seededClip = seeded.path("revision").path("timelines").get(0).path("graph")
                    .path("clips").get(0);

            addQualityProjectSourceUseRules(sourceUseRules, run, tenant, principal, projectWorkspace, projectId,
                    "timeline-quality", seedRevisionId, seedRevisionId, seedTimelineSemanticId,
                    List.of(originalRef, candidateRef));
            policySnapshot = work.resolve("j19-quality-source-use-apply.json");
            writeQualityProjectSourceUseSnapshot(policySnapshot, environment, run, "apply", sourceUseRules);
            stopLauncher(launcher);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            token = issueQualityOidcToken(sourceRightsSigningKey, sourceRightsIssuer, tenant, subject);
            MediaDevProjectTimelineRestartIT.selectWorkspaceContext(port, tenant, token, projectWorkspace);

            String choicePath = OPTIMIZATIONS + "/" + reportId + "/local-choice";
            JsonNode localChoice = post(port, tenant, token, choicePath, Map.of(
                    "reportArtifactVersionId", created.path("reportArtifact").path("artifactVersionId").asString(),
                    "choice", "SELECT_SUCCESSOR"), 200);
            assertThat(localChoice.path("effect").asString())
                    .isEqualTo("LOCAL_ONLY_NO_PROJECT_OR_VERSIONED_OBJECT_MUTATION");
            assertThat(localChoice.path("originalArtifactVersionRef").path("artifactVersionId").asString())
                    .isEqualTo(sourceVersion);
            assertThat(localChoice.path("referenceArtifactVersionRef").path("artifactVersionId").asString())
                    .isEqualTo(referenceArtifactVersion);
            assertThat(localChoice.path("candidateArtifactVersionRef").path("artifactVersionId").asString())
                    .isEqualTo(chosenVersion);
            assertThat(localChoice.path("reportArtifactVersionRef").path("artifactId").asString()).isEqualTo(reportId);
            assertThat(localChoice.path("reportArtifactVersionRef").path("sha256").asString())
                    .isEqualTo(created.path("reportArtifact").path("sha256").asString());
            assertThat(localChoice.path("originalArtifactVersionRef").path("sha256").asString())
                    .isEqualTo(report.path("source").path("sha256").asString());
            assertThat(localChoice.path("referenceArtifactVersionRef").path("sha256").asString())
                    .isEqualTo(report.path("reference").path("sha256").asString());
            assertThat(localChoice.path("candidateArtifactVersionRef").path("sha256").asString())
                    .isEqualTo(chosenSha);
            assertThat(localChoice.path("objectiveSha256").asString())
                    .isEqualTo(report.path("objectiveSha256").asString());
            JsonNode pairedMetric = localChoice.path("metricResults").get(0);
            assertThat(pairedMetric.path("originalArtifactVersionRef"))
                    .isEqualTo(localChoice.path("originalArtifactVersionRef"));
            assertThat(pairedMetric.path("candidateArtifactVersionRef"))
                    .isEqualTo(localChoice.path("candidateArtifactVersionRef"));
            assertThat(pairedMetric.path("referenceArtifactVersionRef"))
                    .isEqualTo(localChoice.path("referenceArtifactVersionRef"));
            assertThat(pairedMetric.path("metric").asString())
                    .isEqualTo(report.path("objective").path("target").path("metric").asString());
            assertThat(pairedMetric.path("scope").asString()).isEqualTo("LUMA_FRAME_SEQUENCE");
            assertThat(pairedMetric.path("methodRef").asString())
                    .isEqualTo("media.dev.quality-measurement.luma.v1");
            assertThat(pairedMetric.path("methodVersion").asString()).isEqualTo("1");
            assertThat(pairedMetric.path("original").path("rawValue").asDouble()).isEqualTo(
                    report.path("originalMeasurement").path("meanSsimY").asDouble());
            assertThat(pairedMetric.path("candidate").path("rawValue").asDouble()).isEqualTo(
                    chosenAttempt.path("qualityValue").asDouble());
            assertThat(pairedMetric.path("presentationClock"))
                    .isEqualTo(report.path("presentationClock"));

            String applyRequestId = "j19-quality-apply-" + run;
            Map<String, Object> applyRequest = Map.of("requestId", applyRequestId,
                    "expectedHeadRevisionId", seedRevisionId, "choiceReceipt", JSON.readTree(localChoice.toString()));
            String noProjectWriteToken = issueQualityOidcToken(sourceRightsSigningKey, sourceRightsIssuer, tenant,
                    subject, List.of("media:project:dev:create", "media:project:dev:read",
                            "media:artifact:create", "media:artifact:read"));
            HttpResponse<String> applyWithoutProjectWrite = send(port, tenant, noProjectWriteToken, "POST", applyPath,
                    JSON.writeValueAsString(applyRequest));
            assertThat(applyWithoutProjectWrite.statusCode()).as(applyWithoutProjectWrite.body()).isEqualTo(403);
            assertThat(get(port, tenant, token, "/dev/v1/projects/" + projectId, 200)
                    .path("currentRevision").path("revisionId").asString()).isEqualTo(seedRevisionId);
            HttpResponse<String> applyWithoutCandidateRights = send(port, tenant, token, "POST", applyPath,
                    JSON.writeValueAsString(applyRequest));
            assertThat(applyWithoutCandidateRights.statusCode()).as(applyWithoutCandidateRights.body()).isEqualTo(403);
            assertThat(applyWithoutCandidateRights.body()).contains("RIGHTS_DENIED").contains(chosenId);
            assertThat(get(port, tenant, token, "/dev/v1/projects/" + projectId, 200)
                    .path("currentRevision").path("revisionId").asString()).isEqualTo(seedRevisionId);

            attest(port, tenant, token, chosenId, chosenVersion);
            JsonNode applied = post(port, tenant, token, applyPath, applyRequest, 201);
            assertThat(applied.path("scope").asString()).isEqualTo("DEV_ONLY");
            assertThat(applied.path("requestId").asString()).isEqualTo(applyRequestId);
            assertThat(applied.path("projectId").asString()).isEqualTo(projectId);
            assertThat(applied.path("timelineId").asString()).isEqualTo("timeline-quality");
            assertThat(applied.path("clipId").asString()).isEqualTo("clip-quality");
            assertThat(applied.path("ownerRequestId").asString()).isNotBlank();
            assertThat(applied.path("choiceDigest").asString()).isEqualTo(localChoice.path("receiptDigest").asString());
            String applyRevisionId = applied.path("applyRevisionId").asString();
            assertThat(applied.path("previousRevisionId").asString()).isEqualTo(seedRevisionId);
            JsonNode appliedProject = get(port, tenant, token, "/dev/v1/projects/" + projectId, 200);
            JsonNode appliedClip = appliedProject.path("currentRevision").path("timelines").get(0)
                    .path("graph").path("clips").get(0);
            assertThat(appliedProject.path("currentRevision").path("revisionId").asString()).isEqualTo(applyRevisionId);
            assertThat(appliedProject.path("currentRevision").path("parentRevisionId").asString()).isEqualTo(seedRevisionId);
            assertThat(appliedClip.path("source").path("artifactId").asString()).isEqualTo(chosenId);
            assertThat(appliedClip.path("source").path("artifactVersionId").asString()).isEqualTo(chosenVersion);
            for (String field : List.of("clipId", "sceneId", "trackId", "sourceIn", "sourceOut", "storyStart",
                    "storyDuration")) {
                assertThat(appliedClip.path(field)).as("only the clip source changes: %s", field)
                        .isEqualTo(seededClip.path(field));
            }
            Map<String, Object> staleApply = Map.of("requestId", "j19-quality-stale-apply-" + run,
                    "expectedHeadRevisionId", seedRevisionId, "choiceReceipt", JSON.readTree(localChoice.toString()));
            HttpResponse<String> staleProjectApply = send(port, tenant, token, "POST", applyPath,
                    JSON.writeValueAsString(staleApply));
            assertThat(staleProjectApply.statusCode()).as(staleProjectApply.body()).isEqualTo(409);
            assertThat(staleProjectApply.body()).contains("QUALITY_APPLY_HEAD_MOVED");

            // TEST-only candidate ATTACH_SOURCE authority is revoked after commit. The exact replay below reads the
            // durable receipt; undo removes the candidate while restoring the still-authorized original source.
            revokeQualityProjectSourceRight(environment, tenant, principal, candidateRef, run);
            addQualityProjectSourceUseRules(sourceUseRules, run, tenant, principal, projectWorkspace, projectId,
                    "timeline-quality", applyRevisionId, seedRevisionId, seedTimelineSemanticId,
                    List.of(originalRef));
            policySnapshot = work.resolve("j19-quality-source-use-undo.json");
            writeQualityProjectSourceUseSnapshot(policySnapshot, environment, run, "undo", sourceUseRules);
            stopLauncher(launcher);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            token = issueQualityOidcToken(sourceRightsSigningKey, sourceRightsIssuer, tenant, subject);
            MediaDevProjectTimelineRestartIT.selectWorkspaceContext(port, tenant, token, projectWorkspace);

            JsonNode applyReplay = post(port, tenant, token, applyPath, applyRequest, 200);
            assertThat(applyReplay.path("replayed").asBoolean()).isTrue();
            assertThat(applyReplay.path("applyRevisionId").asString()).isEqualTo(applyRevisionId);
            Map<String, Object> projectUndoRequest = Map.of("requestId", "j19-quality-undo-" + run,
                    "expectedHeadRevisionId", applyRevisionId, "applyRevisionId", applyRevisionId,
                    "previousRevisionId", seedRevisionId, "applyRequestId", applyRequestId,
                    "choiceReceipt", JSON.readTree(localChoice.toString()));
            HttpResponse<String> revokeOriginal = send(port, tenant, token, "POST",
                    "/dev/v1/rights/attestations/" + attestation + "/revoke",
                    JSON.writeValueAsString(Map.of("reason", "TEST: original PROCESSING attestation revoked before undo")));
            assertThat(revokeOriginal.statusCode()).as(revokeOriginal.body()).isEqualTo(200);
            HttpResponse<String> undoWithoutOriginalRights = send(port, tenant, token, "POST", projectUndoPath,
                    JSON.writeValueAsString(projectUndoRequest));
            assertThat(undoWithoutOriginalRights.statusCode()).as(undoWithoutOriginalRights.body()).isEqualTo(403);
            assertThat(undoWithoutOriginalRights.body()).contains("RIGHTS_REVOKED");
            assertThat(get(port, tenant, token, "/dev/v1/projects/" + projectId, 200)
                    .path("currentRevision").path("revisionId").asString()).isEqualTo(applyRevisionId);

            attestation = attest(port, tenant, token, sourceId, sourceVersion);
            JsonNode undoneProject = post(port, tenant, token, projectUndoPath, projectUndoRequest, 201);
            String restoredRevisionId = undoneProject.path("restoredRevisionId").asString();
            JsonNode restoredProject = get(port, tenant, token, "/dev/v1/projects/" + projectId, 200);
            assertThat(restoredProject.path("currentRevision").path("revisionId").asString()).isEqualTo(restoredRevisionId);
            assertThat(restoredProject.path("currentRevision").path("parentRevisionId").asString()).isEqualTo(applyRevisionId);
            JsonNode restoredClip = restoredProject.path("currentRevision").path("timelines").get(0)
                    .path("graph").path("clips").get(0);
            assertThat(restoredClip).isEqualTo(seededClip);

            HttpResponse<String> revokeRestoredSource = send(port, tenant, token, "POST",
                    "/dev/v1/rights/attestations/" + attestation + "/revoke",
                    JSON.writeValueAsString(Map.of("reason", "TEST: exact undo replay must use its durable receipt")));
            assertThat(revokeRestoredSource.statusCode()).as(revokeRestoredSource.body()).isEqualTo(200);
            stopLauncher(launcher);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            token = issueQualityOidcToken(sourceRightsSigningKey, sourceRightsIssuer, tenant, subject);
            MediaDevProjectTimelineRestartIT.selectWorkspaceContext(port, tenant, token, projectWorkspace);
            JsonNode undoReplay = post(port, tenant, token, projectUndoPath, projectUndoRequest, 200);
            assertThat(undoReplay.path("replayed").asBoolean()).isTrue();
            assertThat(undoReplay.path("restoredRevisionId").asString()).isEqualTo(restoredRevisionId);
            assertThat(undoReplay.path("applyOwnerRequestId").asString())
                    .isEqualTo(applied.path("ownerRequestId").asString());
            HttpResponse<String> staleProjectUndo = send(port, tenant, token, "POST", projectUndoPath,
                    JSON.writeValueAsString(Map.of("requestId", "j19-quality-stale-undo-" + run,
                            "expectedHeadRevisionId", applyRevisionId, "applyRevisionId", applyRevisionId,
                            "previousRevisionId", seedRevisionId, "applyRequestId", applyRequestId,
                            "choiceReceipt", JSON.readTree(localChoice.toString()))));
            assertThat(staleProjectUndo.statusCode()).as(staleProjectUndo.body()).isEqualTo(409);

            // Restore current source rights for the existing reference-revocation case below; it then isolates the
            // lossless-reference admission failure rather than being masked by a source denial.
            attestation = attest(port, tenant, token, sourceId, sourceVersion);

            // A fresh TEST-fixture apply followed by an unrelated project edit must make its pending undo stale.
            attest(port, tenant, token, twinCandidateId, twinCandidateVersion);
            JsonNode twinLocalChoice = post(port, tenant, token,
                    OPTIMIZATIONS + "/" + twinReportId + "/local-choice", Map.of(
                            "reportArtifactVersionId", twinReportVersion, "choice", "SELECT_SUCCESSOR"), 200);
            JsonNode restoredHead = get(port, tenant, token, "/dev/v1/projects/" + projectId, 200)
                    .path("currentRevision");
            String restoredTimelineSemanticId = restoredHead.path("timelines").get(0)
                    .path("semanticVersionId").asString();
            addQualityProjectSourceUseRules(sourceUseRules, run, tenant, principal, projectWorkspace, projectId,
                    "timeline-quality", restoredRevisionId, restoredRevisionId, restoredTimelineSemanticId,
                    List.of(originalRef, twinProjectCandidateRights));
            policySnapshot = work.resolve("j19-quality-source-use-intervening.json");
            writeQualityProjectSourceUseSnapshot(policySnapshot, environment, run, "intervening", sourceUseRules);
            stopLauncher(launcher);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            token = issueQualityOidcToken(sourceRightsSigningKey, sourceRightsIssuer, tenant, subject);
            MediaDevProjectTimelineRestartIT.selectWorkspaceContext(port, tenant, token, projectWorkspace);
            String secondApplyRequestId = "j19-quality-apply-intervening-" + run;
            JsonNode secondApply = post(port, tenant, token, applyPath, Map.of(
                    "requestId", secondApplyRequestId, "expectedHeadRevisionId", restoredRevisionId,
                    "choiceReceipt", JSON.readTree(twinLocalChoice.toString())), 201);
            String secondApplyRevisionId = secondApply.path("applyRevisionId").asString();
            JsonNode interveningEdit = post(port, tenant, token, editsPath, Map.of(
                    "expectedHeadRevisionId", secondApplyRevisionId,
                    "requestId", "j19-quality-intervening-edit-" + run,
                    "edits", List.of(Map.of("type", "addScene", "sceneId", "scene-after-quality-apply", "order", 1))), 201);
            String interveningRevisionId = interveningEdit.path("revision").path("revisionId").asString();
            Map<String, Object> staleUndoAfterEdit = Map.of("requestId", "j19-quality-undo-after-edit-" + run,
                    "expectedHeadRevisionId", secondApplyRevisionId, "applyRevisionId", secondApplyRevisionId,
                    "previousRevisionId", restoredRevisionId, "applyRequestId", secondApplyRequestId,
                    "choiceReceipt", JSON.readTree(twinLocalChoice.toString()));
            HttpResponse<String> undoAfterInterveningEdit = send(port, tenant, token, "POST", projectUndoPath,
                    JSON.writeValueAsString(staleUndoAfterEdit));
            assertThat(undoAfterInterveningEdit.statusCode()).as(undoAfterInterveningEdit.body()).isEqualTo(409);
            assertThat(undoAfterInterveningEdit.body()).contains("QUALITY_UNDO_HEAD_MOVED");
            JsonNode headAfterRefusedUndo = get(port, tenant, token, "/dev/v1/projects/" + projectId, 200)
                    .path("currentRevision");
            assertThat(headAfterRefusedUndo.path("revisionId").asString()).isEqualTo(interveningRevisionId);
            boolean keptInterveningScene = false;
            for (JsonNode scene : headAfterRefusedUndo.path("timelines").get(0).path("graph").path("scenes")) {
                if ("scene-after-quality-apply".equals(scene.path("sceneId").asString())) {
                    keptInterveningScene = true;
                    break;
                }
            }
            assertThat(keptInterveningScene)
                    .as("a refused stale undo preserves the intervening project edit").isTrue();

            // ---- reference PROCESSING revocation blocks both a fresh search and an exact request replay ----
            token = issueQualityOidcToken(sourceRightsSigningKey, sourceRightsIssuer, tenant, subject);
            HttpResponse<String> revokeReference = send(port, tenant, token, "POST",
                    "/dev/v1/rights/attestations/" + referenceAttestation + "/revoke",
                    JSON.writeValueAsString(Map.of("reason", "TEST: revoked reference to prove fail-closed")));
            assertThat(revokeReference.statusCode()).as(revokeReference.body()).isEqualTo(200);
            HttpResponse<String> referenceRevokedFresh = send(port, tenant, token, "POST", OPTIMIZATIONS,
                    JSON.writeValueAsString(request("reference-revoked-" + run, "lin-reference-revoked-" + run,
                            sourceId, sourceVersion, minBytes("ssim", 0.9), 16, 40, 4)));
            assertThat(referenceRevokedFresh.statusCode()).as(referenceRevokedFresh.body()).isEqualTo(403);
            assertThat(referenceRevokedFresh.body()).contains("RIGHTS_REVOKED").contains(referenceArtifactId);
            HttpResponse<String> replayReferenceRevoked = send(port, tenant, token, "POST", OPTIMIZATIONS,
                    JSON.writeValueAsString(request));
            assertThat(replayReferenceRevoked.statusCode()).as(replayReferenceRevoked.body()).isEqualTo(403);
            assertThat(replayReferenceRevoked.body()).contains("RIGHTS_REVOKED").contains(referenceArtifactId);
            referenceAttestation = attest(port, tenant, token, referenceArtifactId, referenceArtifactVersion);

            // ---- rights revoked on the exact source: a new search and a replay are both refused ----
            HttpResponse<String> revoke = send(port, tenant, token, "POST", "/dev/v1/rights/attestations/" + attestation + "/revoke",
                    JSON.writeValueAsString(Map.of("reason", "TEST: revoked to prove fail-closed")));
            assertThat(revoke.statusCode()).as(revoke.body()).isEqualTo(200);
            HttpResponse<String> afterRevoke = send(port, tenant, token, "POST", OPTIMIZATIONS, JSON.writeValueAsString(
                    request("after-revoke-" + run, "lin-revoked-" + run, sourceId, sourceVersion, minBytes("ssim", 0.9), 16, 40, 4)));
            assertThat(afterRevoke.statusCode()).as(afterRevoke.body()).isEqualTo(403);
            assertThat(afterRevoke.body()).contains("RIGHTS_REVOKED");
            HttpResponse<String> replayRevoked = send(port, tenant, token, "POST", OPTIMIZATIONS, JSON.writeValueAsString(request));
            assertThat(replayRevoked.statusCode()).as(replayRevoked.body()).isEqualTo(403);
            // Reading the recorded lineage and undoing are not processing: they stay available to the owner.
            assertThat(get(port, tenant, token, LINEAGES + browserLineage, 200).path("head").path("artifactVersionId").asString())
                    .isEqualTo(sourceVersion);

            // ---- erasure of the source drops every derived version, report and head lineage with it ----
            JsonNode plan = get(port, tenant, token, "/dev/v1/erasure-plans/" + sourceId, 200);
            assertThat(plan.path("erasable").asBoolean()).isTrue();
            int treeSize = plan.path("artifacts").size();
            assertThat(treeSize).as("the source plus every chosen video and report").isGreaterThan(8);
            assertThat(headKinds(tenant, "lin-" + run)).isNotEmpty();
            assertThat(headKinds(tenant, browserLineage)).isNotEmpty();
            post(port, tenant, token, "/dev/v1/erasures", Map.of("erasureId", "erase-" + run, "artifactId", sourceId,
                    "confirm", true, "expectedArtifactCount", treeSize), 201);
            for (String lineage : List.of("lin-" + run, "lin-twin-" + run, "lin-dup-" + run, "lin-cancel-" + run,
                    "lin-kill-" + run, browserLineage)) {
                assertThat(headKinds(tenant, lineage)).as("head log of %s is erased with its artifacts", lineage).isEmpty();
                assertThat(send(port, tenant, token, "GET", LINEAGES + lineage, null).statusCode()).isEqualTo(404);
            }
            assertThat(get(port, tenant, token, OPTIMIZATIONS + "/" + reportId, 404).path("error").path("code").asString())
                    .isNotEmpty();
            passed = true;
        } finally {
            if (browser != null && browser.isAlive()) stopProcessTree(browser);
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            if (sourceRightsAuthGateway != null) sourceRightsAuthGateway.close();
            if (sourceRightsIdp != null) sourceRightsIdp.stop(0);
            dropSchema(POSTGRES, schema);
            dropSchema(POSTGRES, sourceRightsAuthSchema);
            deleteBucket(LOCALSTACK, bucket);
            deleteTree(services);
            deleteTree(work);
            if (passed) Files.deleteIfExists(log);
            else System.err.println("Quality optimization live failure log retained at " + log);
        }
    }

    private static CompletableFuture<HttpResponse<String>> background(int port, String tenant, String token,
                                                                      Map<String, Object> body) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return send(port, tenant, token, "POST", OPTIMIZATIONS, JSON.writeValueAsString(body));
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
    }

    private static JsonNode stableQualityReport(JsonNode report) {
        ObjectNode stable = (ObjectNode) report.deepCopy();
        stable.remove("candidateArtifactVersionRef");
        JsonNode attempts = stable.path("attempts");
        if (attempts.isArray()) {
            for (JsonNode attempt : attempts) {
                if (attempt instanceof ObjectNode row) row.remove("candidateArtifactVersionRef");
            }
        }
        return stable;
    }

    /** The libx264 encode child of the launcher, once observed running (the search runs encodes strictly one at a time). */
    private static ProcessHandle awaitEncoder(Process launcher) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        while (System.nanoTime() < deadline) {
            ProcessHandle encoder = launcher.toHandle().descendants()
                    .filter(handle -> handle.info().arguments().map(args -> List.of(args).contains("libx264")).orElse(false))
                    .findFirst().orElse(null);
            if (encoder != null) return encoder;
            Thread.sleep(20);
        }
        return null;
    }

    private static Map<String, Object> minBytes(String metric, double minQuality) {
        return Map.of("type", "MIN_BYTES_AT_QUALITY", "metric", metric, "minQuality", minQuality);
    }

    private static Map<String, Object> maxBytes(String metric, long maxBytes) {
        return Map.of("type", "MAX_QUALITY_UNDER_BYTES", "metric", metric, "maxBytes", maxBytes);
    }

    private static Map<String, Object> request(String requestId, String lineageId, String artifactId, String version,
                                               Map<String, Object> target, int crfMin, int crfMax, int attempts) {
        Map<String, Object> body = new HashMap<>();
        body.put("requestId", requestId);
        body.put("lineageId", lineageId);
        body.put("artifactId", artifactId);
        body.put("artifactVersionId", version);
        body.put("reference", Map.of("artifactId", referenceArtifactId,
                "artifactVersionId", referenceArtifactVersion, "provenanceRef", "fixture.j19.lossless-reference.v1"));
        body.put("target", target);
        body.put("search", Map.of("crfMin", crfMin, "crfMax", crfMax, "maxAttempts", attempts));
        return body;
    }

    private static byte[] exactContent(int port, String tenant, String token, String id, String version, String sha)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/dev/v1/artifacts/"
                        + id + "/content?versionId=" + version))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenant)
                .header("If-Match", "sha256:" + sha)
                .timeout(Duration.ofSeconds(20))
                .GET().build();
        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).as("exact artifact content for %s", id).isEqualTo(200);
        assertThat(sha256(response.body())).isEqualTo(sha);
        return response.body();
    }

    private static String attest(int port, String tenant, String token, String artifactId, String version) throws Exception {
        HttpResponse<String> attested = send(port, tenant, token, "POST", "/dev/v1/rights/attestations",
                JSON.writeValueAsString(Map.of("artifactId", artifactId, "artifactVersionId", version,
                        "statementKind", "MEDIA_RIGHTS", "scopes", List.of("PROCESSING"),
                        "basis", "TEST: synthetic video generated by the integration test (a statement by a synthetic test principal)")));
        assertThat(attested.statusCode()).as(attested.body()).isEqualTo(201);
        return JSON.readTree(attested.body()).path("attestationId").asString();
    }

    private static String artifactWorkspace(String tenant, String principal, String artifactId, String versionId)
            throws Exception {
        try (var connection = java.sql.DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.prepareStatement(
                        "SELECT workspace_id FROM media_artifacts WHERE tenant_id=? AND principal_id=? "
                                + "AND artifact_id=? AND version_id=?")) {
            statement.setString(1, tenant);
            statement.setString(2, principal);
            statement.setString(3, artifactId);
            statement.setString(4, versionId);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).as("workspace attribution for exact artifact version %s", artifactId).isTrue();
                String workspaceId = row.getString("workspace_id");
                assertThat(row.next()).as("one exact version row for %s", artifactId).isFalse();
                return workspaceId;
            }
        }
    }

    private static String issueQualityOidcToken(RSAKey signingKey, String issuer, String tenant, String subject)
            throws Exception {
        return issueQualityOidcToken(signingKey, issuer, tenant, subject,
                List.of("media:project:dev:create", "media:project:dev:read", "media:project:dev:write",
                        "media:artifact:create", "media:artifact:write", "media:artifact:read"));
    }

    private static String issueQualityOidcToken(
            RSAKey signingKey, String issuer, String tenant, String subject, List<String> permissions)
            throws Exception {
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(issuer).audience("ghatana-media").subject(subject)
                .issueTime(java.util.Date.from(now)).expirationTime(java.util.Date.from(now.plus(Duration.ofMinutes(14))))
                .notBeforeTime(java.util.Date.from(now.minusSeconds(1)))
                .claim("typ", "Bearer").claim("tenant_id", tenant).claim("tenantId", tenant)
                .claim("media_tenant", List.of(tenant)).claim("purpose", "workspace-membership")
                .claim("jti", UUID.randomUUID().toString()).claim("permissions", permissions).build();
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256)
                .type(JOSEObjectType.JWT).keyID(signingKey.getKeyID()).build(), claims);
        signed.sign(new RSASSASigner(signingKey));
        return signed.serialize();
    }

    private static void createQualityAuthSchema(String schema) throws Exception {
        if (schema == null || !schema.matches("media_auth_[a-f0-9]{32}")) {
            throw new IllegalArgumentException("Invalid Media auth-gateway schema");
        }
        try (var connection = java.sql.DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA \"" + schema + "\"");
        }
    }

    private static String qualityAuthSchemaJdbcUrl(String schema) {
        if (schema == null || !schema.matches("media_auth_[a-f0-9]{32}")) {
            throw new IllegalArgumentException("Invalid Media auth-gateway schema");
        }
        return POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + schema;
    }

    private static void insertQualityMembership(String authJdbcUrl, String tenant, String principal, String workspace)
            throws Exception {
        Instant issuedAt = Instant.now().minusSeconds(1);
        MediaSharedAuthGatewayFixture.insertMembershipRevision(authJdbcUrl, POSTGRES.getUsername(),
                POSTGRES.getPassword(), tenant, principal, workspace, UUID.randomUUID().toString(), 1,
                "ACTIVE", issuedAt, issuedAt.plus(Duration.ofHours(2)), null,
                Set.of("media.operation-slice.list-projects.v1", "media.operation.artifact.derive.v1"));
    }

    private static void addQualityProjectSourceUseRules(
            List<Map<String, Object>> rules, String run, String tenant, String principal, String workspaceId,
            String projectId, String timelineId, String expectedHeadRevisionId, String projectRevisionId,
            String timelineSemanticVersionId, List<QualitySourceUseRef> sources) {
        for (QualitySourceUseRef source : sources) {
            Map<String, Object> sourceConditions = qualityProjectSourceUseConditions(
                    principal, workspaceId, projectId, timelineId, expectedHeadRevisionId, projectRevisionId,
                    timelineSemanticVersionId, source, "MEDIA_SOURCE_ARTIFACT", source.artifactId());
            Map<String, Object> projectConditions = qualityProjectSourceUseConditions(
                    principal, workspaceId, projectId, timelineId, expectedHeadRevisionId, projectRevisionId,
                    timelineSemanticVersionId, source, "MEDIA_PROJECT", projectId);
            rules.add(qualityProjectSourceUseRule("j19-source-use-" + run + "-" + (rules.size() + 1), tenant,
                    "MEDIA_SOURCE_ARTIFACT", source.artifactId(), "READ", sourceConditions));
            rules.add(qualityProjectSourceUseRule("j19-source-use-" + run + "-" + (rules.size() + 1), tenant,
                    "MEDIA_PROJECT", projectId, "WRITE_REVERSIBLE", projectConditions));
        }
    }

    private static Map<String, Object> qualityProjectSourceUseConditions(
            String principal, String workspaceId, String projectId, String timelineId,
            String expectedHeadRevisionId, String projectRevisionId, String timelineSemanticVersionId,
            QualitySourceUseRef source, String targetType, String targetId) {
        Map<String, Object> conditions = new LinkedHashMap<>();
        conditions.put("actorPrincipalId", principal);
        conditions.put("workspaceId", workspaceId);
        conditions.put("operation", MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION);
        conditions.put("policyTargetType", targetType);
        conditions.put("policyTargetId", targetId);
        conditions.put("effectMode", "LOCAL_METADATA_REFERENCE");
        conditions.put("sourceWorkspaceId", workspaceId);
        conditions.put("projectWorkspaceId", workspaceId);
        conditions.put("projectId", projectId);
        conditions.put("expectedHeadRevisionId", expectedHeadRevisionId);
        conditions.put("projectRevisionId", projectRevisionId);
        conditions.put("timelineId", timelineId);
        conditions.put("timelineSemanticVersionId", timelineSemanticVersionId);
        conditions.put("sourceVersion", source.versionId());
        conditions.put("sourceSha256", source.sha256());
        conditions.put("processingBoundary", "LOCAL");
        conditions.put("purpose", MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE);
        conditions.put("processingRegion", "local");
        conditions.put("providerRetention", "NONE");
        conditions.put("provenanceRef", source.provenanceRef());
        conditions.put("consentDisposition", "NOT_APPLICABLE_HUMAN_CONSENT");
        conditions.put("revocationEpoch", "0");
        return Map.copyOf(conditions);
    }

    private static void provisionQualityProjectSourceRights(
            Map<String, String> environment, String tenant, String principal, String workspaceId,
            List<QualitySourceUseRef> sources, String run) throws Exception {
        // These records support a real PostgreSQL-backed route journey over repository-generated fixtures. They are
        // deliberately installed only in this Testcontainers database and are marked as test evidence; this is not
        // the owner provisioning command and makes no claim that fixture markers establish production rights.
        Instant expiresAt = Instant.now().plus(Duration.ofHours(1)).truncatedTo(ChronoUnit.MICROS);
        var authenticatedFixtureOwner = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                tenant, principal, Instant.now());
        var attachPair = new OperationPurposePair(MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION,
                MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE);
        try (AutoCloseable installed = TestAwsStateInstall.install(environment);
             PostgresqlMediaSourceRightsAdministration rights = new PostgresqlMediaSourceRightsAdministration()) {
            int ordinal = 0;
            for (QualitySourceUseRef source : sources) {
                var record = rights.register(new MediaSourceRightsAdministration.RegisterRequest(
                        tenant, principal, source.artifactId(), source.versionId(), source.sha256(), principal,
                        MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                        MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                        "", Set.of(attachPair.operation()), Set.of(attachPair.purpose()), Set.of(attachPair),
                        Set.of("local"), Set.of(ProviderDataRetention.NONE), qualitySourceClockRef(run),
                        source.provenanceRef(),
                        expiresAt, "test-fixture:j19-quality-source-rights." + run + "." + (++ordinal), workspaceId),
                        authenticatedFixtureOwner);
                assertThat(record.tenantId()).isEqualTo(tenant);
                assertThat(record.artifactId()).isEqualTo(source.artifactId());
                assertThat(record.sourceVersion()).isEqualTo(source.versionId());
                assertThat(record.sourceSha256()).isEqualTo(source.sha256());
                assertThat(record.principalId()).isEqualTo(principal);
                assertThat(record.sourceOwnerId()).isEqualTo(principal);
                assertThat(record.sourceWorkspaceId()).isEqualTo(workspaceId);
                assertThat(record.allowedOperationPurposePairs()).containsExactly(attachPair);
                assertThat(record.sourceClockEvidenceRef()).isEqualTo(qualitySourceClockRef(run));
                assertThat(record.provenanceRef()).isEqualTo(source.provenanceRef());
                assertThat(record.registeredBy()).isEqualTo(principal);
                assertThat(record.expiresAt()).isEqualTo(expiresAt);
                assertThat(record.revoked()).isFalse();
                assertQualityProjectSourceRights(tenant, principal, workspaceId, source.provenanceRef(),
                        qualitySourceClockRef(run), expiresAt, source);
            }
        }
    }

    private static void revokeQualityProjectSourceRight(
            Map<String, String> environment, String tenant, String principal, QualitySourceUseRef source, String run)
            throws Exception {
        try (AutoCloseable installed = TestAwsStateInstall.install(environment);
             PostgresqlMediaSourceRightsAdministration rights = new PostgresqlMediaSourceRightsAdministration()) {
            var revoked = rights.revoke(tenant, source.artifactId(), source.versionId(),
                    new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(tenant, principal, Instant.now()),
                    "TEST:j19-quality-candidate-source-use-revoke." + run);
            assertThat(revoked).as("TEST candidate ATTACH_SOURCE right for %s", source.artifactId()).isPresent();
            assertThat(revoked.orElseThrow().revoked()).isTrue();
        }
    }

    private static String qualitySourceClockRef(String run) {
        return "test-fixture:j19-quality-source-clock.v1." + run;
    }

    private static void assertQualityProjectSourceRights(
            String tenant, String principal, String workspaceId, String provenanceRef, String sourceClockRef,
            Instant expiresAt,
            QualitySourceUseRef source)
            throws Exception {
        try (var connection = java.sql.DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.prepareStatement("""
                        SELECT source_sha256,principal_id,source_owner_id,source_workspace_id,source_kind,
                               human_consent_disposition,consent_decision_id,allowed_operations_csv,
                               allowed_purposes_csv,allowed_operation_purpose_pairs_csv,allowed_regions_csv,
                               allowed_provider_retentions_csv,source_clock_evidence_ref,provenance_ref,
                               registered_by,registered_at,expires_at,revocation_epoch,revoked_at
                          FROM media_source_records
                         WHERE tenant_id=? AND artifact_id=? AND source_version=?
                        """)) {
            statement.setString(1, tenant);
            statement.setString(2, source.artifactId());
            statement.setString(3, source.versionId());
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).as("exact project-reference rights record for %s", source.artifactId()).isTrue();
                assertThat(row.getString("source_sha256")).isEqualTo(source.sha256());
                assertThat(row.getString("principal_id")).isEqualTo(principal);
                assertThat(row.getString("source_owner_id")).isEqualTo(principal);
                assertThat(row.getString("source_workspace_id")).isEqualTo(workspaceId);
                assertThat(row.getString("source_kind")).isEqualTo("ORIGINAL_NONHUMAN");
                assertThat(row.getString("human_consent_disposition")).isEqualTo("NOT_APPLICABLE_HUMAN_CONSENT");
                assertThat(row.getString("consent_decision_id")).isEmpty();
                assertThat(row.getString("allowed_operations_csv")).isEqualTo(
                        MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION);
                assertThat(row.getString("allowed_purposes_csv")).isEqualTo(
                        MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE);
                assertThat(row.getString("allowed_operation_purpose_pairs_csv")).isEqualTo(
                        "PAIR_V1:" + MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION + "="
                                + MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE);
                assertThat(row.getString("allowed_regions_csv")).isEqualTo("local");
                assertThat(row.getString("allowed_provider_retentions_csv")).isEqualTo("NONE");
                assertThat(row.getString("source_clock_evidence_ref")).isEqualTo(sourceClockRef);
                assertThat(row.getString("provenance_ref")).isEqualTo(provenanceRef);
                assertThat(row.getString("registered_by")).isEqualTo(principal);
                assertThat(row.getLong("registered_at")).isPositive();
                assertThat(Instant.ofEpochMilli(row.getLong("expires_at")))
                        .isEqualTo(Instant.ofEpochMilli(expiresAt.toEpochMilli()));
                assertThat(row.getLong("revocation_epoch")).isZero();
                assertThat(row.getObject("revoked_at")).isNull();
                assertThat(row.next()).isFalse();
            }
        }
    }

    private static String qualitySourceUsePolicyAudit(String tenant, String principal, String sourceVersion)
            throws Exception {
        List<Map<String, Object>> decisions = new ArrayList<>();
        try (var connection = java.sql.DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.prepareStatement("""
                        SELECT outcome,policy_version,operation_id,source_version,purpose,workspace_id,
                               action_class,target_type,matched_rules_json,reason_codes_json,identity_verified
                          FROM media_policy_decision_audit
                         WHERE tenant_id=? AND principal_id=? AND source_version=?
                           AND purpose=? AND operation_id=?
                         ORDER BY decided_at DESC
                         LIMIT 8
                        """)) {
            statement.setString(1, tenant);
            statement.setString(2, principal);
            statement.setString(3, sourceVersion);
            statement.setString(4, MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE);
            statement.setString(5, MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    decisions.add(Map.ofEntries(
                            Map.entry("outcome", rows.getString("outcome")),
                            Map.entry("policyVersion", rows.getString("policy_version")),
                            Map.entry("operation", rows.getString("operation_id")),
                            Map.entry("sourceVersion", rows.getString("source_version")),
                            Map.entry("purpose", rows.getString("purpose")),
                            Map.entry("workspaceId", rows.getString("workspace_id")),
                            Map.entry("actionClass", rows.getString("action_class")),
                            Map.entry("targetType", rows.getString("target_type")),
                            Map.entry("matchedRules", rows.getString("matched_rules_json")),
                            Map.entry("reasonCodes", rows.getString("reason_codes_json")),
                            Map.entry("identityVerified", rows.getBoolean("identity_verified"))));
                }
            }
        }
        return JSON.writeValueAsString(decisions);
    }

    private static Map<String, Object> qualityProjectSourceUseRule(
            String id, String tenant, String targetType, String targetId, String actionClass,
            Map<String, Object> conditions) {
        return Map.of("id", id, "name", "J-19 exact project source-use " + targetType,
                "priority", 1, "applicableActionClasses", List.of(actionClass),
                "applicableCriticalities", List.of("HIGH"), "tenantScopes", List.of(tenant),
                "decision", "ALLOW", "conditions", conditions, "enabled", true);
    }

    private static void writeQualityProjectSourceUseSnapshot(
            Path path, Map<String, String> environment, String run, String phase,
            List<Map<String, Object>> rules) throws Exception {
        byte[] bytes = JSON.writeValueAsBytes(Map.of("schemaVersion", "media.policy-snapshot.v1",
                "source", "test-fixture:j19-project-revision-source-use",
                "version", "j19-quality-source-use-" + run + "-" + phase,
                "rules", List.copyOf(rules)));
        Files.write(path, bytes);
        environment.put("MEDIA_POLICY_SNAPSHOT_PATH", path.toAbsolutePath().toString());
        environment.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(bytes));
    }

    private record QualitySourceUseRef(String artifactId, String versionId, String sha256, String provenanceRef) { }

    private static List<String> headKinds(String tenant, String lineage) throws Exception {
        List<String> kinds = new ArrayList<>();
        try (var connection = java.sql.DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.prepareStatement(
                        "SELECT kind FROM media_dev_head_events WHERE tenant_id=? AND lineage_id=? ORDER BY seq")) {
            statement.setString(1, tenant);
            statement.setString(2, lineage);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) kinds.add(rows.getString(1));
            }
        }
        return kinds;
    }

    private static int countArtifacts(String tenant, String principal, String contentType) throws Exception {
        try (var connection = java.sql.DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.prepareStatement(
                        "SELECT count(*) FROM media_artifacts WHERE tenant_id=? AND principal_id=? AND content_type=?")) {
            statement.setString(1, tenant);
            statement.setString(2, principal);
            statement.setString(3, contentType);
            try (var row = statement.executeQuery()) {
                row.next();
                return row.getInt(1);
            }
        }
    }

    private static JsonNode readBrowserEvent(Process browser, BufferedReader output, String expectedEvent, Path log,
                                             int seconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (true) {
            FutureTask<String> lineTask = new FutureTask<>(output::readLine);
            Thread reader = new Thread(lineTask, "media-dev-quality-live-browser-output");
            reader.setDaemon(true);
            reader.start();
            String line;
            try {
                line = lineTask.get(Math.max(1, TimeUnit.NANOSECONDS.toSeconds(deadline - System.nanoTime())), TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException timeout) {
                stopProcessTree(browser);
                throw new AssertionError("Timed out waiting for browser event " + expectedEvent + "; log="
                        + (Files.exists(log) ? Files.readString(log) : "<no log>"), timeout);
            }
            String state = browser.isAlive() ? "still-running" : "exit=" + browser.exitValue();
            assertThat(line).as("browser event " + expectedEvent + "; process=" + state + "; log="
                    + (Files.exists(log) ? Files.readString(log) : "<no log>")).isNotNull();
            JsonNode event = JSON.readTree(line);
            if ("browser-noise".equals(event.path("event").asString()) && !"browser-noise".equals(expectedEvent)) {
                System.out.println("J19-BROWSER-NOISE " + event);
                continue;
            }
            assertThat(event.path("event").asString()).isEqualTo(expectedEvent);
            return event;
        }
    }

    private static void stopProcessTree(Process process) throws InterruptedException {
        if (process == null) return;
        var descendants = process.toHandle().descendants().toList();
        for (int index = descendants.size() - 1; index >= 0; index--) descendants.get(index).destroy();
        process.destroy();
        if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly();
        for (ProcessHandle descendant : descendants) if (descendant.isAlive()) descendant.destroyForcibly();
    }

    private static Path findMediaRepoRoot() {
        Path repoRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (!Files.isRegularFile(repoRoot.resolve("scripts/media-dev-identity-token.mjs"))) {
            repoRoot = repoRoot.getParent();
            if (repoRoot == null) throw new AssertionError("Could not locate the Media repository root");
        }
        return repoRoot;
    }

    private static Path findViteBinary(Path repoRoot) throws Exception {
        Path local = repoRoot.resolve("apps/media-experience-explorer/node_modules/vite/bin/vite.js");
        if (Files.isRegularFile(local)) return local;
        Path localPnpm = findPnpmPackageBinary(repoRoot, "vite@7.3.1", "vite/bin/vite.js");
        if (localPnpm != null) return localPnpm;
        Path globalVite = globalNodeModules().resolve("vitest/node_modules/vite/bin/vite.js");
        assertThat(Files.isRegularFile(globalVite)).as("a Vite installation is required").isTrue();
        return globalVite;
    }

    private static Path findPlaywrightModule(Path repoRoot) throws Exception {
        Path local = repoRoot.resolve("node_modules/playwright/index.mjs");
        if (Files.isRegularFile(local)) return local;
        Path appLocal = repoRoot.resolve("apps/media-experience-explorer/node_modules/playwright/index.mjs");
        if (Files.isRegularFile(appLocal)) return appLocal;
        Path localPnpm = findPnpmPackageBinary(repoRoot, "playwright@1.63.0", "playwright/index.mjs");
        if (localPnpm != null) return localPnpm;
        Path global = globalNodeModules().resolve("@playwright/test/index.mjs");
        assertThat(Files.isRegularFile(global)).as("Playwright 1.63.0 is required").isTrue();
        return global;
    }

    private static Path findPnpmPackageBinary(Path repoRoot, String packagePrefix, String relativeBinary) throws Exception {
        Path pnpmStore = repoRoot.resolve("node_modules/.pnpm");
        if (!Files.isDirectory(pnpmStore)) return null;
        try (var entries = Files.list(pnpmStore)) {
            return entries.filter(path -> path.getFileName().toString().startsWith(packagePrefix))
                    .map(path -> path.resolve("node_modules").resolve(relativeBinary))
                    .filter(Files::isRegularFile).findFirst().orElse(null);
        }
    }

    private static String packageVersion(Path executable) throws Exception {
        Path packageJson = executable.toRealPath().getParent().getParent().resolve("package.json");
        return JSON.readTree(Files.readString(packageJson)).path("version").asString();
    }

    private static Path globalNodeModules() throws Exception {
        Process npm = new ProcessBuilder("npm", "root", "-g").redirectErrorStream(true).start();
        byte[] output = npm.getInputStream().readAllBytes();
        assertThat(npm.waitFor(10, TimeUnit.SECONDS)).isTrue();
        return Path.of(new String(output, StandardCharsets.UTF_8).trim());
    }
}
