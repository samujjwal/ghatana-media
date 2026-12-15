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
import java.net.URLEncoder;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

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
    private static final String LICENSE_REGISTRATIONS = "/dev/v1/rights/license-registrations";
    private static final String J19_FROZEN_EVALUATION_CONFIG_SHA256 =
            "de771424509fd7d9ef601b7f7226c8c8d1120402c56677fcca4cc32552e51f68";
    private static final String J19_FROZEN_CALIBRATION_RESULTS_SHA256 =
            "1071a680910152a39cd2ea3cf2ae0855ed10de922075fb9709c3582d93c2fb7f";
    private static String referenceArtifactId;
    private static String referenceArtifactVersion;

    private record J19OptimizerProfile(
            String objective,
            String metric,
            String comparisonBasis,
            double minimumQuality,
            int crfMin,
            int crfMax,
            int maxAttempts,
            long maxSearchDurationMillis,
            int encoderConcurrency,
            long maxCandidateStorageBytes,
            String candidateEncoder,
            String selection,
            String noEligibleCandidate,
            String secondaryMetric,
            String secondaryMetricRole,
            int width,
            int height,
            int frameCount,
            String heldOutFixtureId) { }

    private record J19MeasuredQuality(double ssimY, double psnrY) { }

    private record J08RestorationResult(
            Map<String, Object> enhancementRequest,
            String enhancedId,
            String enhancedVersion,
            String enhancedSha,
            Map<String, Object> comparisonRequest,
            String comparisonId,
            String comparisonVersion,
            String comparisonSha) { }

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void licensedBbbSearchAbstainsAndRecoversAfterCancellationAndKilledEncode()
            throws Exception {
        runLicensedBbbJourney(true);
    }

    @Test
    void licensedBigBuckBunnySearchUsesFrozenBoundsAndReplaysFromPostgresAndS3() throws Exception {
        runLicensedBbbJourney(false);
    }

    @Test
    void licensedBbbRestorationUsesNoiseBlurColorSourceAndMeasuresAgainstIndependentReference() throws Exception {
        runLicensedBbbJourney(false, true);
    }

    @Test
    void licensedBbbRestorationFaultsFailClosedAndRecoverAcrossRestartAndKilledFfmpeg() throws Exception {
        runLicensedBbbJourney(false, true, true);
    }

    @Test
    void licensedBbbExplorerComparisonReadsBackAfterRestartAndDeniesAfterRegistrarRevocation() throws Exception {
        runLicensedBbbJourney(false, true, false, true);
    }

    private void runLicensedBbbJourney(boolean includeFaultScenarios) throws Exception {
        runLicensedBbbJourney(includeFaultScenarios, false);
    }

    private void runLicensedBbbJourney(boolean includeFaultScenarios, boolean restorationOnly) throws Exception {
        runLicensedBbbJourney(includeFaultScenarios, restorationOnly, false);
    }

    private void runLicensedBbbJourney(boolean includeFaultScenarios, boolean restorationOnly,
            boolean restorationFaultScenarios) throws Exception {
        runLicensedBbbJourney(includeFaultScenarios, restorationOnly, restorationFaultScenarios, false);
    }

    private void runLicensedBbbJourney(boolean includeFaultScenarios, boolean restorationOnly,
            boolean restorationFaultScenarios, boolean restorationBrowserJourney) throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "media-local";
        String bucket = "media-j19-" + run.substring(0, 16);
        String schema = "media_dev_j19_" + run;
        String mediaSchema = "media_dev_store_j19_" + run;
        String authSchema = "media_auth_" + run;
        String subject = requiredQualityEnvironment("MEDIA_DEV_LICENSE_INPUT_SUBJECT");
        String devRegistrarSubject = requiredQualityEnvironment("MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT");
        String registrarSubject = restorationOnly ? devRegistrarSubject
                : requiredQualityEnvironment("MEDIA_LICENSE_REGISTRAR_SUBJECT");
        String issuer = requiredQualityEnvironment("MEDIA_OIDC_ISSUER");
        String jwksUri = requiredQualityEnvironment("MEDIA_OIDC_JWKS_URI");
        String audience = requiredQualityEnvironment("MEDIA_OIDC_AUDIENCE");
        String tenantClaim = requiredQualityEnvironment("MEDIA_OIDC_TENANT_CLAIM");
        String permissionClaims = requiredQualityEnvironment("MEDIA_OIDC_PERMISSION_CLAIMS");
        String inputClientId = requiredQualityEnvironment("MEDIA_DEV_LICENSE_INPUT_CLIENT_ID");
        String inputTokenUrl = requiredQualityEnvironment("MEDIA_DEV_LICENSE_INPUT_TOKEN_URL");
        Path inputSecretFile = requiredQualityPath("MEDIA_DEV_LICENSE_INPUT_CLIENT_SECRET_FILE");
        String devRegistrarClientId = requiredQualityEnvironment("MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_ID");
        String devRegistrarTokenUrl = requiredQualityEnvironment("MEDIA_DEV_LICENSE_REGISTRAR_TOKEN_URL");
        Path devRegistrarSecretFile = requiredQualityPath("MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_SECRET_FILE");
        String registrarClientId = restorationOnly ? devRegistrarClientId
                : requiredQualityEnvironment("MEDIA_LICENSE_REGISTRAR_CLIENT_ID");
        String registrarTokenUrl = restorationOnly ? devRegistrarTokenUrl
                : requiredQualityEnvironment("MEDIA_LICENSE_REGISTRAR_TOKEN_URL");
        Path registrarSecretFile = restorationOnly ? devRegistrarSecretFile
                : requiredQualityPath("MEDIA_LICENSE_REGISTRAR_CLIENT_SECRET_FILE");
        Path catalogPath = requiredQualityPath(restorationOnly
                ? "MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE" : "MEDIA_LICENSE_SOURCE_CATALOG_FILE");
        String ffmpegValue = requiredQualityEnvironment("MEDIA_DEV_RENDER_FFMPEG");
        String ffprobeValue = requiredQualityEnvironment("MEDIA_DEV_RENDER_FFPROBE");
        Path ffmpeg = Path.of(ffmpegValue);
        Path ffprobe = Path.of(ffprobeValue);
        int port = MediaDevProjectTimelineRestartIT.freePort();
        Path repo = findMediaRepoRoot();
        Path fixture = repo.resolve("test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448");
        Path calibrationFixture = repo.resolve(
                "test-fixtures/journeys/J-19/calibration-big-buck-bunny-360p-04801-04848");
        J19OptimizerProfile optimizerProfile = readJ19OptimizerProfile(calibrationFixture);
        Path restorationFixture = repo.resolve(
                "test-fixtures/journeys/J-08/big-buck-bunny-360p-02401-02448-restoration");
        Path services = Files.createTempDirectory("media-dev-j19-bbb-services-");
        Path work = Files.createTempDirectory("media-dev-j19-bbb-work-");
        Path log = Files.createTempFile("media-dev-j19-bbb-process-", ".log");
        Process launcher = null;
        MediaSharedAuthGatewayFixture sharedAuth = null;
        boolean passed = false;

        try {
            assertThat(Files.isRegularFile(inputSecretFile)).as("input workload secret file is available").isTrue();
            assertThat(Files.isSymbolicLink(inputSecretFile)).as("input workload secret is a direct file").isFalse();
            assertThat(Files.isRegularFile(registrarSecretFile)).as("registrar secret file is available").isTrue();
            assertThat(Files.isSymbolicLink(registrarSecretFile)).as("registrar secret is a direct file").isFalse();
            assertThat(Files.isRegularFile(catalogPath)).as("the selected license catalog is available").isTrue();
            assertThat(Files.isSymbolicLink(catalogPath)).as("the selected license catalog is a direct file").isFalse();
            assertThat(tenant).isEqualTo("media-local");
            assertThat(inputClientId).isEqualTo("media-licensed-source-ingester");
            assertThat(devRegistrarClientId).isEqualTo("media-license-source-registrar");
            assertThat(registrarClientId).isEqualTo(restorationOnly
                    ? "media-license-source-registrar" : "media-license-registrar");

            Path provenancePath = fixture.resolve("provenance.json");
            JsonNode provenance = JSON.readTree(Files.readAllBytes(provenancePath));
            String preparationManifestSha = sha256(Files.readAllBytes(provenancePath));
            assertThat(provenance.path("fixtureId").asString()).isEqualTo("J-19-BBB-360p-frames-02401-02448");
            assertThat(provenance.path("fixtureId").asString())
                    .as("the measured sequence is distinct from the frozen held-out calibration range")
                    .isNotEqualTo(optimizerProfile.heldOutFixtureId());
            assertThat(provenance.path("source").path("selectedFrameNumbersInclusive").get(0).asInt()).isEqualTo(2401);
            assertThat(provenance.path("source").path("selectedFrameNumbersInclusive").get(1).asInt()).isEqualTo(2448);
            String expectedAttribution = provenance.path("source").path("license").path("attribution").asString();
            String expectedLicense = provenance.path("source").path("license").path("name").asString();
            String expectedLicenseUrl = provenance.path("source").path("license").path("url").asString();
            String sourceSequenceUrl = provenance.path("source").path("sourceSequenceUrl").asString();
            Path attributionPath = fixture.resolve("ATTRIBUTION.txt");
            Path checksumManifestPath = fixture.resolve("SOURCE_SHA256SUMS");
            assertThat(Files.isRegularFile(attributionPath) && !Files.isSymbolicLink(attributionPath)).isTrue();
            assertThat(Files.isRegularFile(checksumManifestPath) && !Files.isSymbolicLink(checksumManifestPath))
                    .isTrue();
            byte[] attributionBytes = Files.readAllBytes(attributionPath);
            byte[] checksumManifestBytes = Files.readAllBytes(checksumManifestPath);
            String attributionFile = new String(attributionBytes, StandardCharsets.UTF_8);
            String attributionSha = sha256(attributionBytes);
            String checksumManifestSha = sha256(checksumManifestBytes);
            assertThat(attributionFile).contains(expectedAttribution, expectedLicense, expectedLicenseUrl,
                    sourceSequenceUrl);
            assertThat(expectedLicense).isEqualTo("Creative Commons Attribution 3.0 Unported");
            assertThat(provenance.path("source").path("license").path("shortName").asString()).isEqualTo("CC BY 3.0");

            JsonNode referenceManifest = provenance.path("preparedInputs").path("losslessReference");
            JsonNode degradedManifest = provenance.path("preparedInputs").path("degradedSource");
            Path referenceFile = fixture.resolve(referenceManifest.path("file").asString()).normalize();
            JsonNode restorationProvenance = restorationOnly
                    ? JSON.readTree(Files.readAllBytes(restorationFixture.resolve("provenance.json"))) : null;
            JsonNode selectedSourceManifest = restorationOnly
                    ? restorationProvenance.path("preparedInputs").path("degradedSource") : degradedManifest;
            Path sourceRoot = restorationOnly ? restorationFixture : fixture;
            Path sourceFile = sourceRoot.resolve(selectedSourceManifest.path("file").asString()).normalize();
            assertThat(referenceFile.startsWith(fixture)).isTrue();
            assertThat(sourceFile.startsWith(sourceRoot)).isTrue();
            byte[] referenceBytes = Files.readAllBytes(referenceFile);
            byte[] sourceBytes = Files.readAllBytes(sourceFile);
            String referenceSha = referenceManifest.path("sha256").asString();
            String sourceSha = selectedSourceManifest.path("sha256").asString();
            assertThat(sha256(referenceBytes)).isEqualTo(referenceSha);
            assertThat(sha256(sourceBytes)).isEqualTo(sourceSha);
            assertThat(referenceBytes).isNotEqualTo(sourceBytes);
            if (restorationOnly) {
                assertThat(restorationProvenance.path("fixtureId").asString())
                        .isEqualTo("J-08-BBB-360p-frames-02401-02448-noise-blur-color");
                assertThat(restorationProvenance.path("transformations").path("noise").asString())
                        .isEqualTo("noise=alls=18:allf=t+u:all_seed=424242");
                assertThat(restorationProvenance.path("transformations").path("blur").asString())
                        .isEqualTo("boxblur=2:1");
                assertThat(restorationProvenance.path("transformations").path("color").asString())
                        .isEqualTo("eq=brightness=0.06:contrast=0.84:saturation=0.62");
            }

            Set<String> frameShas = new LinkedHashSet<>();
            JsonNode frameRows = provenance.path("source").path("frames");
            assertThat(frameRows).hasSize(48);
            Path sourceFrameDirectory = fixture.resolve("source/png").toAbsolutePath().normalize();
            assertThat(sourceFrameDirectory.startsWith(fixture.toAbsolutePath().normalize())).isTrue();
            assertThat(Files.isDirectory(sourceFrameDirectory) && !Files.isSymbolicLink(sourceFrameDirectory))
                    .isTrue();
            for (int index = 0; index < frameRows.size(); index++) {
                JsonNode frame = frameRows.get(index);
                int sourceFrameNumber = 2401 + index;
                String expectedFileName = String.format(java.util.Locale.ROOT,
                        "big_buck_bunny_%05d.png", sourceFrameNumber);
                String expectedRelativePath = "source/png/" + expectedFileName;
                assertThat(frame.path("file").asString()).isEqualTo(expectedRelativePath);
                assertThat(frame.path("sourceFrameNumber").asInt()).isEqualTo(sourceFrameNumber);
                assertThat(frame.path("sequenceIndex").asInt()).isEqualTo(index);
                assertThat(frame.path("assignedPresentationTime").path("numerator").asInt()).isEqualTo(index);
                assertThat(frame.path("assignedPresentationTime").path("denominator").asInt()).isEqualTo(24);
                Path sourceFrame = fixture.resolve(frame.path("file").asString()).toAbsolutePath().normalize();
                assertThat(sourceFrame.startsWith(sourceFrameDirectory)).isTrue();
                assertThat(Files.isRegularFile(sourceFrame) && !Files.isSymbolicLink(sourceFrame))
                        .as("checked-in source frame %s is a direct regular file", expectedFileName).isTrue();
                byte[] sourceFrameBytes = Files.readAllBytes(sourceFrame);
                assertThat(sourceFrameBytes.length).isEqualTo(frame.path("byteLength").asInt());
                assertThat(sha256(sourceFrameBytes)).as("source frame %s sha256", expectedFileName)
                        .isEqualTo(frame.path("sha256").asString());
                assertThat(frameShas.add(frame.path("sha256").asString())).isTrue();
            }
            assertThat(frameShas).hasSize(48);
            if (restorationOnly) {
                assertThat(restorationProvenance.path("source").path("license").path("shortName").asString())
                        .isEqualTo("CC BY 3.0");
                assertThat(restorationProvenance.path("source").path("upstreamManifest").path("sha256").asString())
                        .isEqualTo(checksumManifestSha);
                Set<String> restorationFrameShas = new LinkedHashSet<>();
                for (JsonNode sha : restorationProvenance.path("source").path("upstreamFrameSha256s")) {
                    restorationFrameShas.add(sha.asString());
                }
                assertThat(restorationFrameShas).containsExactlyInAnyOrderElementsOf(frameShas);
                assertThat(restorationProvenance.path("transformations").path("inputSha256").asString())
                        .isEqualTo(referenceSha);
                assertThat(selectedSourceManifest.path("byteLength").asLong()).isEqualTo(sourceBytes.length);
                assertThat(selectedSourceManifest.path("width").asInt()).isEqualTo(640);
                assertThat(selectedSourceManifest.path("height").asInt()).isEqualTo(360);
                assertThat(selectedSourceManifest.path("frameCount").asInt()).isEqualTo(48);
                assertThat(selectedSourceManifest.path("frameRate").asString()).isEqualTo("24/1");
                assertThat(selectedSourceManifest.path("audioStreams").asInt()).isZero();
            }
            JsonNode catalog = JSON.readTree(Files.readAllBytes(catalogPath));
            JsonNode referenceEntry = qualityLicenseCatalogEntry(catalog, "blender-big-buck-bunny-j19-reference");
            JsonNode degradedEntry = qualityLicenseCatalogEntry(catalog, restorationOnly
                    ? "blender-big-buck-bunny-j08-restoration-source"
                    : "blender-big-buck-bunny-j19-degraded-source");
            assertCatalogPreparationManifest(referenceEntry, provenancePath, repo);
            assertCatalogPreparationManifest(degradedEntry,
                    restorationOnly ? restorationFixture.resolve("provenance.json") : provenancePath, repo);
            assertThat(referenceEntry.path("preparationManifestSha256").asString())
                    .isEqualTo(preparationManifestSha);
            if (!restorationOnly) {
                assertThat(degradedEntry.path("preparationManifestSha256").asString())
                        .isEqualTo(preparationManifestSha);
            }
            assertBigBuckBunnyCatalogEntry(referenceEntry, referenceSha, frameShas, expectedAttribution,
                    sourceSequenceUrl, checksumManifestSha, attributionSha,
                    Set.of("video.optimize", "video.enhance", "video.compare"));
            assertBigBuckBunnyCatalogEntry(degradedEntry, sourceSha, frameShas, expectedAttribution,
                    sourceSequenceUrl, checksumManifestSha,
                    restorationOnly ? sha256(Files.readAllBytes(restorationFixture.resolve("ATTRIBUTION.txt")))
                            : attributionSha,
                    restorationOnly ? Set.of("video.enhance", "video.compare")
                            : Set.of("video.optimize", "video.enhance", "video.compare"));

            VideoEnhancementFixture.Probe sourceProbe = VideoEnhancementFixture.probe(ffprobe, sourceFile);
            VideoEnhancementFixture.Probe referenceProbe = VideoEnhancementFixture.probe(ffprobe, referenceFile);
            assertJ19VideoGeometry(ffprobe, sourceFile);
            assertJ19VideoGeometry(ffprobe, referenceFile);
            assertThat(sourceProbe.pts()).hasSize(48);
            assertThat(referenceProbe.pts()).hasSize(48);
            assertThat(sourceProbe.timeBaseNum()).isEqualTo(referenceProbe.timeBaseNum());
            assertThat(sourceProbe.timeBaseDen()).isEqualTo(referenceProbe.timeBaseDen());
            assertThat(sourceProbe.pts()).as("the 48 source/reference frame timestamps are exactly paired")
                    .containsExactlyElementsOf(referenceProbe.pts());
            assertThat(sourceProbe.audioStreams()).isZero();
            assertThat(referenceProbe.audioStreams()).isZero();
            assertThat(sourceProbe.durationSeconds()).isCloseTo(2.0, offset(0.01));
            assertThat(referenceProbe.durationSeconds()).isCloseTo(2.0, offset(0.01));

            String principal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject);
            String workspaceId = com.ghatana.media.launcher.MediaDevProjectTimelineRuntime
                    .developmentWorkspaceId(tenant, principal);
            String ownerToken = licensedQualityClientCredentialsToken(inputTokenUrl, inputClientId, inputSecretFile);
            String registrarToken = licensedQualityClientCredentialsToken(
                    registrarTokenUrl, registrarClientId, registrarSecretFile);

            try (var s3 = s3(LOCALSTACK)) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;

            createQualityAuthSchema(authSchema);
            String authJdbcUrl = qualityAuthSchemaJdbcUrl(authSchema);
            MediaSharedAuthGatewayFixture.migrate(authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
            Instant membershipIssuedAt = Instant.now().minusSeconds(1);
            MediaSharedAuthGatewayFixture.insertMembershipRevision(authJdbcUrl, POSTGRES.getUsername(),
                    POSTGRES.getPassword(), tenant, principal, workspaceId, UUID.randomUUID().toString(), 1,
                    "ACTIVE", membershipIssuedAt, membershipIssuedAt.plus(Duration.ofHours(2)), null,
                    Set.of("media.operation-slice.list-projects.v1", "media.operation-slice.create-project.v1",
                            "media.operation-slice.begin-upload.v1", "media.operation-slice.append-upload-chunk.v1",
                            "media.operation-slice.complete-upload.v1", "media.operation.project-timeline.read.v1",
                            "media.operation.project-timeline.write.v1", "media.operation.artifact.derive.v1"));
            sharedAuth = MediaSharedAuthGatewayFixture.start(services.resolve("shared-auth"), authJdbcUrl,
                    POSTGRES.getUsername(), POSTGRES.getPassword(), MediaDevProjectTimelineRestartIT.freePort(),
                    issuer, jwksUri, audience, "workspace-membership");
            HttpResponse<String> membership = sharedAuth.resolveMembership(ownerToken, tenant, workspaceId,
                    "media.operation.artifact.derive.v1");
            assertThat(membership.statusCode()).as("isolated Shared Auth membership: HTTP %s", membership.statusCode())
                    .isEqualTo(200);

            Map<String, String> environment = new HashMap<>(environment(POSTGRES, LOCALSTACK, bucket, port, schema));
            if (restorationOnly) {
                createQualityMediaSchema(mediaSchema);
                environment.put("MEDIA_POSTGRES_JDBC_URL", qualityMediaSchemaJdbcUrl(mediaSchema));
            }
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            environment.put("MEDIA_DEV_IDENTITY_ENABLED", "false");
            environment.put("MEDIA_OIDC_ISSUER", issuer);
            environment.put("MEDIA_OIDC_AUDIENCE", audience);
            environment.put("MEDIA_OIDC_JWKS_URI", jwksUri);
            environment.put("MEDIA_OIDC_TENANT_CLAIM", tenantClaim);
            environment.put("MEDIA_OIDC_PERMISSION_CLAIMS", permissionClaims);
            environment.put("MEDIA_OIDC_CLOCK_SKEW_SECONDS", requiredQualityEnvironment("MEDIA_OIDC_CLOCK_SKEW_SECONDS"));
            environment.put("MEDIA_OIDC_REQUIRED", "true");
            environment.put("MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT", devRegistrarSubject);
            environment.put("MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_ID", devRegistrarClientId);
            environment.put("MEDIA_DEV_LICENSE_REGISTRAR_TOKEN_URL", devRegistrarTokenUrl);
            environment.put("MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_SECRET_FILE",
                    devRegistrarSecretFile.toAbsolutePath().normalize().toString());
            environment.put("MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE", requiredQualityPath(
                    "MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE").toAbsolutePath().toString());
            environment.put("MEDIA_DEV_LICENSE_EVIDENCE_ROOT", requiredQualityPath(
                    "MEDIA_DEV_LICENSE_EVIDENCE_ROOT").toAbsolutePath().normalize().toString());
            if (!restorationOnly) {
                environment.put("MEDIA_LICENSE_REGISTRAR_SUBJECT", registrarSubject);
                environment.put("MEDIA_LICENSE_REGISTRAR_CLIENT_ID", registrarClientId);
                environment.put("MEDIA_LICENSE_REGISTRAR_TOKEN_URL", registrarTokenUrl);
                environment.put("MEDIA_LICENSE_REGISTRAR_CLIENT_SECRET_FILE",
                        registrarSecretFile.toAbsolutePath().normalize().toString());
                environment.put("MEDIA_LICENSE_SOURCE_CATALOG_FILE", catalogPath.toAbsolutePath().toString());
                environment.put("MEDIA_LICENSE_EVIDENCE_ROOT", requiredQualityPath(
                        "MEDIA_LICENSE_EVIDENCE_ROOT").toAbsolutePath().normalize().toString());
            }
            environment.put("MEDIA_FIXTURE_EXPECTED_WORKSPACE_ID", workspaceId);
            environment.put("MEDIA_MAX_BODY_BYTES", Integer.toString(16 * 1024 * 1024));
            environment.put("MEDIA_MAX_CHUNK_BYTES", Integer.toString(16 * 1024 * 1024));
            environment.put("MEDIA_DEV_RENDER_FFMPEG", ffmpeg.toString());
            environment.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe.toString());
            environment.put("AUTH_GATEWAY_URL", sharedAuth.baseUrl());
            environment.put("JAVA_TOOL_OPTIONS", sharedAuth.javaToolOptions());

            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            MediaDevProjectTimelineRestartIT.selectWorkspaceContext(port, tenant, ownerToken, workspaceId);

            String sourceId = upload(port, tenant, principal, ownerToken, run + "-source", sourceFile.getFileName().toString(),
                    "video/mp4", sourceBytes, restorationOnly ? POSTGRES : null,
                    restorationOnly ? mediaSchema : null);
            StoredArtifact sourceRow = storedArtifact(POSTGRES, tenant, principal, sourceId,
                    restorationOnly ? mediaSchema : null);
            assertThat(sourceRow.sha256()).isEqualTo(sourceSha);
            assertThat(s3Bytes(LOCALSTACK, bucket, sourceRow)).isEqualTo(sourceBytes);
            String referenceId = upload(port, tenant, principal, ownerToken, run + "-reference",
                    referenceFile.getFileName().toString(), "video/x-matroska", referenceBytes,
                    restorationOnly ? POSTGRES : null, restorationOnly ? mediaSchema : null);
            StoredArtifact referenceRow = storedArtifact(POSTGRES, tenant, principal, referenceId,
                    restorationOnly ? mediaSchema : null);
            assertThat(referenceRow.sha256()).isEqualTo(referenceSha);
            assertThat(s3Bytes(LOCALSTACK, bucket, referenceRow)).isEqualTo(referenceBytes);
            String sourceVersion = sourceRow.versionId();
            String referenceVersion = referenceRow.versionId();
            JsonNode referenceRegistration = null;
            JsonNode degradedRegistration = null;
            if (!restorationOnly) {
                JsonNode referenceRightsAfterUpload = get(port, tenant, ownerToken,
                        "/dev/v1/rights/artifacts/" + referenceId + "/versions/" + referenceVersion
                                + "/attestations", 200);
                JsonNode sourceRightsAfterUpload = get(port, tenant, ownerToken,
                        "/dev/v1/rights/artifacts/" + sourceId + "/versions/" + sourceVersion
                                + "/attestations", 200);
                referenceRegistration = assertBigBuckBunnyAutoIngestion(referenceRightsAfterUpload, referenceEntry,
                        referenceId, referenceVersion, referenceSha, principal, workspaceId,
                        MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, registrarSubject),
                        frameShas, expectedAttribution);
                degradedRegistration = assertBigBuckBunnyAutoIngestion(sourceRightsAfterUpload, degradedEntry,
                        sourceId, sourceVersion, sourceSha, principal, workspaceId,
                        MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, registrarSubject),
                        frameShas, expectedAttribution);
            }

            Map<String, Object> request = licensedBbbOptimizationRequest(
                    "j19-bbb-opt-" + run, "j19-bbb-lineage-" + run,
                    sourceId, sourceVersion, referenceId, referenceVersion, optimizerProfile);
            String artifactSchema = restorationOnly ? mediaSchema : null;
            int videoCountBeforeRights = countArtifacts(tenant, principal, "video/mp4", artifactSchema);
            int reportCountBeforeRights = countArtifacts(tenant, principal, "application/json", artifactSchema);
            if (restorationOnly) {
                Map<String, Object> deniedEnhancement = licensedBbbEnhancementRequest(
                        "j08-no-rights-enhance-" + run, sourceId, sourceVersion);
                Map<String, Object> deniedComparison = Map.of("requestId", "j08-no-rights-compare-" + run,
                        "reference", Map.of("artifactId", referenceId, "artifactVersionId", referenceVersion),
                        "subjects", List.of(Map.of("label", "degraded", "artifactId", sourceId,
                                "artifactVersionId", sourceVersion)));
                HttpResponse<String> deniedEnhancementResponse = send(port, tenant, ownerToken, "POST",
                        "/dev/v1/video/enhancements", JSON.writeValueAsString(deniedEnhancement));
                HttpResponse<String> deniedComparisonResponse = send(port, tenant, ownerToken, "POST",
                        "/dev/v1/video/comparisons", JSON.writeValueAsString(deniedComparison));
                assertThat(deniedEnhancementResponse.statusCode()).as(deniedEnhancementResponse.body()).isEqualTo(403);
                assertThat(deniedEnhancementResponse.body()).contains("RIGHTS_DENIED");
                assertThat(deniedComparisonResponse.statusCode()).as(deniedComparisonResponse.body()).isEqualTo(403);
                assertThat(deniedComparisonResponse.body()).contains("RIGHTS_DENIED");
            }
            assertThat(countArtifacts(tenant, principal, "video/mp4", artifactSchema)).isEqualTo(videoCountBeforeRights);
            assertThat(countArtifacts(tenant, principal, "application/json", artifactSchema)).isEqualTo(reportCountBeforeRights);

            if (restorationFaultScenarios) {
                Map<String, Object> invalidParameters = new LinkedHashMap<>(
                        licensedBbbEnhancementRequest("j08-invalid-parameters-" + run, sourceId, sourceVersion));
                invalidParameters.put("operations", List.of(Map.of("type", "sharpen", "amount", 99.0)));
                HttpResponse<String> invalid = send(port, tenant, ownerToken, "POST", "/dev/v1/video/enhancements",
                        JSON.writeValueAsString(invalidParameters));
                assertThat(invalid.statusCode()).as(invalid.body()).isEqualTo(422);
                assertThat(invalid.body()).contains("VIDEO_PARAMETER_OUT_OF_RANGE");
                assertThat(countArtifacts(tenant, principal, "video/mp4", artifactSchema))
                        .as("invalid enhancement parameters are refused before output registration")
                        .isEqualTo(videoCountBeforeRights);
                assertThat(countArtifacts(tenant, principal, "application/json", artifactSchema))
                        .as("invalid enhancement parameters register no report")
                        .isEqualTo(reportCountBeforeRights);

                Map<String, Object> staleVersion = licensedBbbEnhancementRequest(
                        "j08-stale-version-" + run, sourceId, "missing-video-version");
                HttpResponse<String> stale = send(port, tenant, ownerToken, "POST", "/dev/v1/video/enhancements",
                        JSON.writeValueAsString(staleVersion));
                assertThat(stale.statusCode()).as(stale.body()).isEqualTo(404);
                assertThat(stale.body()).contains("SOURCE_VERSION_NOT_FOUND");
                assertThat(countArtifacts(tenant, principal, "video/mp4", artifactSchema))
                        .as("a stale exact source version registers no output")
                        .isEqualTo(videoCountBeforeRights);
                assertThat(countArtifacts(tenant, principal, "application/json", artifactSchema))
                        .as("a stale exact source version registers no report")
                        .isEqualTo(reportCountBeforeRights);
            }

            if (restorationOnly) {
                referenceRegistration = post(port, tenant, registrarToken, LICENSE_REGISTRATIONS,
                        Map.of("catalogEntryId", "blender-big-buck-bunny-j19-reference", "artifactId", referenceId,
                                "artifactVersionId", referenceVersion), 201);
                assertBigBuckBunnyRegistration(referenceRegistration, referenceEntry, referenceId,
                        referenceVersion, referenceSha, frameShas, expectedAttribution, false);
                degradedRegistration = post(port, tenant, registrarToken, LICENSE_REGISTRATIONS,
                        Map.of("catalogEntryId", "blender-big-buck-bunny-j08-restoration-source", "artifactId", sourceId,
                                "artifactVersionId", sourceVersion), 201);
                assertBigBuckBunnyRegistration(degradedRegistration, degradedEntry, sourceId,
                        sourceVersion, sourceSha, frameShas, expectedAttribution, false);
                JsonNode referenceRegistrationReplay = post(port, tenant, registrarToken, LICENSE_REGISTRATIONS,
                        Map.of("catalogEntryId", "blender-big-buck-bunny-j19-reference", "artifactId", referenceId,
                                "artifactVersionId", referenceVersion), 200);
                assertThat(referenceRegistrationReplay.path("attestationId").asString())
                        .isEqualTo(referenceRegistration.path("attestationId").asString());
                assertThat(referenceRegistrationReplay.path("replayed").asBoolean()).isTrue();
                JsonNode degradedRegistrationReplay = post(port, tenant, registrarToken, LICENSE_REGISTRATIONS,
                        Map.of("catalogEntryId", "blender-big-buck-bunny-j08-restoration-source", "artifactId", sourceId,
                                "artifactVersionId", sourceVersion), 200);
                assertThat(degradedRegistrationReplay.path("attestationId").asString())
                        .isEqualTo(degradedRegistration.path("attestationId").asString());
                assertThat(degradedRegistrationReplay.path("replayed").asBoolean()).isTrue();
            }

            if (restorationOnly) {
                HttpResponse<String> purposeDenied = send(port, tenant, ownerToken, "POST", OPTIMIZATIONS,
                        JSON.writeValueAsString(request));
                assertThat(purposeDenied.statusCode()).as(purposeDenied.body()).isEqualTo(403);
                assertThat(purposeDenied.body()).contains("RIGHTS_DENIED");
                assertThat(countArtifacts(tenant, principal, "video/mp4", artifactSchema))
                        .as("the restoration-only license does not authorize optimizer execution")
                        .isEqualTo(videoCountBeforeRights);
                assertThat(countArtifacts(tenant, principal, "application/json", artifactSchema))
                        .as("a denied out-of-scope optimization registers no report")
                        .isEqualTo(reportCountBeforeRights);
            }

            for (String[] exact : List.of(new String[] {sourceId, sourceVersion},
                    new String[] {referenceId, referenceVersion})) {
                JsonNode rights = get(port, tenant, ownerToken, "/dev/v1/rights/artifacts/" + exact[0]
                        + "/versions/" + exact[1] + "/attestations", 200);
                assertThat(rights.path("attestations")).hasSize(1);
                assertThat(rights.path("attestations").get(0).path("origin").asString())
                        .isEqualTo("VERIFIED_LICENSE");
                assertPreparationManifestReadback(rights,
                        exact[0].equals(referenceId) ? referenceEntry : degradedEntry);
                for (String purpose : restorationOnly ? List.of("video.enhance", "video.compare")
                        : List.of("video.optimize")) {
                    assertThat(rights.path("processingAdmissionByPurpose").path(purpose).path("verdict").asString())
                            .as("exact licensed source is admitted for %s", purpose).isEqualTo("ADMITTED");
                }
            }

            if (restorationOnly) {
                J08RestorationResult restoration = exerciseLicensedBbbRestoration(
                        port, tenant, principal, bucket, ownerToken, run, mediaSchema, sourceId, sourceVersion,
                        sourceSha, sourceBytes, sourceProbe, referenceId, referenceVersion, referenceSha,
                        referenceBytes, ffmpeg, ffprobe, work, degradedRegistration,
                        degradedEntry, referenceRegistration, referenceEntry, expectedAttribution);
                if (restorationBrowserJourney) {
                    int videosBeforeBrowser = countArtifacts(tenant, principal, "video/mp4", artifactSchema);
                    int reportsBeforeBrowser = countArtifacts(tenant, principal, "application/json", artifactSchema);
                    Path browserScript = repo.resolve("apps/media-experience-explorer/test/dev-video-comparison-live-browser.mjs");
                    assertThat(Files.isRegularFile(browserScript)).isTrue();
                    Path viteBinary = findViteBinary(repo);
                    Path playwrightModule = findPlaywrightModule(repo);
                    String viteVersion = packageVersion(viteBinary);
                    assertThat(viteVersion).isIn("7.3.1", "8.3.0");
                    int vitePort = MediaDevProjectTimelineRestartIT.freePort();
                    ProcessBuilder browserBuilder = new ProcessBuilder("node", browserScript.toString());
                    browserBuilder.directory(repo.toFile());
                    browserBuilder.redirectError(ProcessBuilder.Redirect.appendTo(log.toFile()));
                    Map<String, String> browserEnvironment = browserBuilder.environment();
                    browserEnvironment.put("MEDIA_DEV_VIDEO_BROWSER_TOKEN", ownerToken);
                    browserEnvironment.put("MEDIA_DEV_VIDEO_BROWSER_REFERENCE_ID", referenceId);
                    browserEnvironment.put("MEDIA_DEV_VIDEO_BROWSER_REFERENCE_VERSION", referenceVersion);
                    browserEnvironment.put("MEDIA_DEV_VIDEO_BROWSER_REFERENCE_SHA256", referenceSha);
                    browserEnvironment.put("MEDIA_DEV_VIDEO_BROWSER_DEGRADED_ID", sourceId);
                    browserEnvironment.put("MEDIA_DEV_VIDEO_BROWSER_DEGRADED_VERSION", sourceVersion);
                    browserEnvironment.put("MEDIA_DEV_VIDEO_BROWSER_DEGRADED_SHA256", sourceSha);
                    browserEnvironment.put("MEDIA_DEV_VIDEO_BROWSER_ENHANCED_ID", restoration.enhancedId());
                    browserEnvironment.put("MEDIA_DEV_VIDEO_BROWSER_ENHANCED_VERSION", restoration.enhancedVersion());
                    browserEnvironment.put("MEDIA_DEV_VIDEO_BROWSER_ENHANCED_SHA256", restoration.enhancedSha());
                    browserEnvironment.put("MEDIA_DEV_VIDEO_BROWSER_VITE_PORT", Integer.toString(vitePort));
                    browserEnvironment.put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(port));
                    browserEnvironment.put("MEDIA_DEV_VITE_BINARY", viteBinary.toString());
                    browserEnvironment.put("MEDIA_DEV_VITE_VERSION", viteVersion);
                    browserEnvironment.put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwrightModule.toString());
                    Process browser = browserBuilder.start();
                    try (BufferedReader browserOutput = new BufferedReader(new InputStreamReader(
                            browser.getInputStream(), StandardCharsets.UTF_8));
                            BufferedWriter browserInput = new BufferedWriter(new OutputStreamWriter(
                                    browser.getOutputStream(), StandardCharsets.UTF_8))) {
                        JsonNode created = readBrowserEvent(browser, browserOutput, "created", log, 900);
                        String browserComparisonId = created.path("outputId").asString();
                        String browserComparisonSha = created.path("outputSha").asString();
                        StoredArtifact browserComparison = storedArtifact(
                                POSTGRES, tenant, principal, browserComparisonId, artifactSchema);
                        assertThat(browserComparison.contentType()).isEqualTo("application/json");
                        assertThat(browserComparison.sha256()).isEqualTo(browserComparisonSha);
                        assertThat(sha256(s3Bytes(LOCALSTACK, bucket, browserComparison)))
                                .isEqualTo(browserComparisonSha);
                        assertThat(countArtifacts(tenant, principal, "application/json", artifactSchema))
                                .as("the Explorer registered exactly one licensed comparison")
                                .isEqualTo(reportsBeforeBrowser + 1);
                        assertThat(countArtifacts(tenant, principal, "video/mp4", artifactSchema))
                                .isEqualTo(videosBeforeBrowser);

                        stopLauncher(launcher);
                        launcher = null;
                        ownerToken = licensedQualityClientCredentialsToken(inputTokenUrl, inputClientId, inputSecretFile);
                        registrarToken = licensedQualityClientCredentialsToken(
                                registrarTokenUrl, registrarClientId, registrarSecretFile);
                        launcher = startLauncher(classpath, environment, log);
                        awaitReady(launcher, port);
                        MediaDevProjectTimelineRestartIT.selectWorkspaceContext(port, tenant, ownerToken, workspaceId);
                        browserInput.write("host-restarted " + ownerToken + "\n");
                        browserInput.flush();
                        JsonNode readback = readBrowserEvent(browser, browserOutput, "readback", log, 180);
                        assertThat(readback.path("outputId").asString()).isEqualTo(browserComparisonId);
                        assertThat(readback.path("outputSha").asString()).isEqualTo(browserComparisonSha);

                        String sourceAttestationId = degradedRegistration.path("attestationId").asString();
                        HttpResponse<String> revoked = send(port, tenant, registrarToken, "POST",
                                LICENSE_REGISTRATIONS + "/" + sourceAttestationId + "/revoke",
                                JSON.writeValueAsString(Map.of("reason",
                                        "J-08 browser journey verifies catalog license revocation fails closed")));
                        assertThat(revoked.statusCode()).as(revoked.body()).isEqualTo(200);
                        JsonNode revokedBody = JSON.readTree(revoked.body());
                        assertThat(revokedBody.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
                        assertThat(revokedBody.path("status").asString()).isEqualTo("REVOKED");
                        JsonNode sourceRightsAfterRevoke = get(port, tenant, ownerToken,
                                "/dev/v1/rights/artifacts/" + sourceId + "/versions/" + sourceVersion
                                        + "/attestations", 200);
                        assertThat(sourceRightsAfterRevoke.path("attestations").get(0).path("status").asString())
                                .isEqualTo("REVOKED");
                        browserInput.write("rights-revoked\n");
                        browserInput.flush();
                        readBrowserEvent(browser, browserOutput, "denied", log, 180);
                        assertThat(browser.waitFor(120, TimeUnit.SECONDS)).isTrue();
                        assertThat(browser.exitValue()).as("licensed Explorer comparison journey; diagnostics at "
                                + log.toAbsolutePath().normalize()).isZero();
                        assertThat(countArtifacts(tenant, principal, "application/json", artifactSchema))
                                .as("revoked source rights deny a new browser comparison without registration")
                                .isEqualTo(reportsBeforeBrowser + 1);
                    } finally {
                        if (browser.isAlive()) stopProcessTree(browser);
                    }
                }
                if (restorationFaultScenarios) {
                    stopLauncher(launcher);
                    launcher = null;
                    ownerToken = licensedQualityClientCredentialsToken(inputTokenUrl, inputClientId, inputSecretFile);
                    registrarToken = licensedQualityClientCredentialsToken(
                            registrarTokenUrl, registrarClientId, registrarSecretFile);
                    launcher = startLauncher(classpath, environment, log);
                    awaitReady(launcher, port);
                    MediaDevProjectTimelineRestartIT.selectWorkspaceContext(port, tenant, ownerToken, workspaceId);
                    exerciseLicensedJ08Faults(port, tenant, principal, bucket, ownerToken, registrarToken,
                            launcher, run, mediaSchema, sourceId, sourceVersion, referenceId, referenceVersion,
                            degradedRegistration, referenceRegistration, degradedEntry, referenceEntry, restoration);
                }
                passed = true;
                return;
            }

            long searchStarted = System.nanoTime();
            AtomicBoolean observeEncoders = new AtomicBoolean(true);
            AtomicInteger maximumEncoders = new AtomicInteger();
            Process observedLauncher = launcher;
            Thread encoderObserver = new Thread(() -> {
                while (observeEncoders.get()) {
                    int active = (int) observedLauncher.toHandle().descendants()
                            .filter(handle -> handle.info().arguments()
                                    .map(arguments -> List.of(arguments).contains("libx264")).orElse(false))
                            .count();
                    maximumEncoders.accumulateAndGet(active, Math::max);
                    try { Thread.sleep(5); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
                }
            }, "media-dev-j19-encoder-observer");
            encoderObserver.setDaemon(true);
            encoderObserver.start();
            CompletableFuture<HttpResponse<String>> searchFuture = background(port, tenant, ownerToken, request);
            HttpResponse<String> searchResponse;
            try {
                searchResponse = searchFuture.get(optimizerProfile.maxSearchDurationMillis(), TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException timeout) {
                send(port, tenant, ownerToken, "POST", OPTIMIZATIONS + "/"
                        + request.get("requestId") + "/cancel", "{}");
                try { searchFuture.get(30, TimeUnit.SECONDS); }
                catch (Exception ignored) { }
                throw new AssertionError("the frozen J-19 quality search exceeded its configured bound", timeout);
            } finally {
                observeEncoders.set(false);
                encoderObserver.join(2_000);
            }
            long searchElapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - searchStarted);
            assertThat(searchResponse.statusCode()).as(searchResponse.body()).isEqualTo(201);
            assertThat(searchElapsedMillis).as("J-19 bounded search wall clock")
                    .isLessThanOrEqualTo(optimizerProfile.maxSearchDurationMillis());
            assertThat(maximumEncoders.get()).as("at most one real libx264 encoder runs at once")
                    .isLessThanOrEqualTo(optimizerProfile.encoderConcurrency());
            JsonNode created = JSON.readTree(searchResponse.body());
            assertThat(created.path("replayed").asBoolean()).isFalse();
            JsonNode report = created.path("report");
            assertThat(report.path("method").path("lumaNormalization").asText())
                    .contains("BT.709 limited-range YUV");
            assertThat(report.path("bounds").path("maxSearchDurationMillis").asLong())
                    .isEqualTo(optimizerProfile.maxSearchDurationMillis());
            assertThat(report.path("bounds").path("maxConcurrentSearches").asInt())
                    .isEqualTo(optimizerProfile.encoderConcurrency());
            assertThat(created.path("resourceConsumption").path("totalSearchElapsedMillis").asLong())
                    .isBetween(0L, optimizerProfile.maxSearchDurationMillis());
            assertThat(created.path("resourceConsumption").path("maxSearchDurationMillis").asLong())
                    .isEqualTo(optimizerProfile.maxSearchDurationMillis());
            assertThat(report.path("comparisonBasis").asString()).isEqualTo(optimizerProfile.comparisonBasis());
            assertThat(report.path("source").path("artifactId").asString()).isEqualTo(sourceId);
            assertThat(report.path("source").path("artifactVersionId").asString()).isEqualTo(sourceVersion);
            assertThat(report.path("reference").path("artifactId").asString()).isEqualTo(referenceId);
            assertThat(report.path("reference").path("artifactVersionId").asString()).isEqualTo(referenceVersion);
            assertThat(report.path("source").path("sha256").asString()).isEqualTo(sourceSha);
            assertThat(report.path("reference").path("sha256").asString()).isEqualTo(referenceSha);
            assertThat(report.path("source").path("width").asInt()).isEqualTo(optimizerProfile.width());
            assertThat(report.path("source").path("height").asInt()).isEqualTo(optimizerProfile.height());
            assertThat(report.path("source").path("frameCount").asInt()).isEqualTo(optimizerProfile.frameCount());
            assertThat(report.path("reference").path("width").asInt()).isEqualTo(optimizerProfile.width());
            assertThat(report.path("reference").path("height").asInt()).isEqualTo(optimizerProfile.height());
            assertThat(report.path("reference").path("frameCount").asInt()).isEqualTo(optimizerProfile.frameCount());
            assertThat(report.path("sourceProcessingAdmission").path("scope").asString()).isEqualTo("PROCESSING");
            assertThat(report.path("sourceProcessingAdmission").path("status").asString()).isEqualTo("ADMITTED");
            assertThat(report.path("referenceProcessingAdmission").path("scope").asString()).isEqualTo("PROCESSING");
            assertThat(report.path("referenceProcessingAdmission").path("status").asString()).isEqualTo("ADMITTED");
            assertBigBuckBunnyOptimizerRightsProvenance(report, sourceRow, referenceRow,
                    degradedEntry, referenceEntry, degradedRegistration, referenceRegistration,
                    frameShas, expectedAttribution);
            assertThat(report.path("target").path("type").asString()).isEqualTo(optimizerProfile.objective());
            assertThat(report.path("target").path("metric").asString()).isEqualTo(optimizerProfile.metric());
            assertThat(report.path("target").path("minQuality").asDouble())
                    .isEqualTo(optimizerProfile.minimumQuality());
            assertThat(report.path("bounds").path("crfMin").asInt()).isEqualTo(optimizerProfile.crfMin());
            assertThat(report.path("bounds").path("crfMax").asInt()).isEqualTo(optimizerProfile.crfMax());
            assertThat(report.path("bounds").path("maxAttempts").asInt()).isEqualTo(optimizerProfile.maxAttempts());
            assertThat(report.path("bounds").path("maxCandidateStorageBytes").asLong())
                    .isEqualTo(optimizerProfile.maxCandidateStorageBytes());
            assertThat(report.path("method").path("encoder").path("videoCodec").asString())
                    .isEqualTo(optimizerProfile.candidateEncoder());
            assertThat(report.path("method").path("encoder").path("threads").asInt())
                    .isEqualTo(optimizerProfile.encoderConcurrency());
            assertThat(report.path("method").path("encoder").path("frameRateMode").asString())
                    .isEqualTo("PASSTHROUGH_SOURCE_PTS");
            JsonNode attempts = report.path("attempts");
            assertThat(attempts.size()).isBetween(1, optimizerProfile.maxAttempts());
            long maxCandidateBytes = optimizerProfile.maxCandidateStorageBytes();
            JsonNode smallestEligible = null;
            List<String> attemptSummary = new ArrayList<>();
            Map<Integer, J19MeasuredQuality> independentlyMeasuredAttempts = new HashMap<>();
            for (JsonNode attempt : attempts) {
                int crf = attempt.path("crf").asInt();
                long candidateBytes = attempt.path("bytes").asLong();
                double ssim = attempt.path("meanSsimY").asDouble(Double.NaN);
                assertThat(crf).isBetween(optimizerProfile.crfMin(), optimizerProfile.crfMax());
                assertThat(candidateBytes).isBetween(1L, maxCandidateBytes);
                assertThat(attempt.path("globalPsnrY").isNumber())
                        .as("%s remains a %s metric", optimizerProfile.secondaryMetric(),
                                optimizerProfile.secondaryMetricRole())
                        .isTrue();
                assertThat(attempt.path("meanSsimY").isNumber()).isTrue();
                boolean expectedEligible = ssim >= optimizerProfile.minimumQuality()
                        && candidateBytes < sourceBytes.length;
                assertThat(attempt.path("feasible").asBoolean()).isEqualTo(expectedEligible);
                if (expectedEligible && (smallestEligible == null
                        || candidateBytes < smallestEligible.path("bytes").asLong()
                        || (candidateBytes == smallestEligible.path("bytes").asLong()
                        && crf < smallestEligible.path("crf").asInt()))) {
                    smallestEligible = attempt;
                }
                byte[] independentlyEncoded = independentBbbEncode(ffmpeg, work, sourceFile, crf,
                        QualityOptimizationFixture.containerComment(tenant, principal,
                                request.get("requestId").toString()), sourceProbe);
                assertThat((long) independentlyEncoded.length).as("independent CRF %d byte count", crf)
                        .isEqualTo(candidateBytes);
                Path independentPath = work.resolve("bbb-attempt-" + attempt.path("attempt").asInt() + ".mp4");
                Files.write(independentPath, independentlyEncoded);
                assertThat(QualityOptimizationFixture.streamSha256(ffmpeg, independentPath))
                        .as("independent CRF %d video stream digest", crf)
                        .isEqualTo(attempt.path("videoStreamSha256").asString());
                double independentSsim = VideoEnhancementFixture.ffmpegSsimYForQualityOptimization(
                        ffmpeg, ffprobe, independentPath, referenceFile);
                assertThat(independentSsim)
                        .as("independent CRF %d luma SSIM", crf)
                        .isCloseTo(ssim, offset(0.02));
                double independentPsnr = VideoEnhancementFixture.ffmpegPsnrYForQualityOptimization(
                        ffmpeg, ffprobe, independentPath, referenceFile);
                assertThat(independentPsnr)
                        .as("independent CRF %d luma PSNR", crf)
                        .isCloseTo(attempt.path("globalPsnrY").asDouble(), offset(0.3));
                independentlyMeasuredAttempts.put(attempt.path("attempt").asInt(),
                        new J19MeasuredQuality(independentSsim, independentPsnr));
                VideoEnhancementFixture.Probe independentProbe = VideoEnhancementFixture.probe(ffprobe, independentPath);
                assertThat(independentProbe.pts()).containsExactlyElementsOf(sourceProbe.pts());
                assertThat(independentProbe.audioStreams()).isZero();
                attemptSummary.add("crf=" + crf + ",bytes=" + candidateBytes + ",ssim="
                        + attempt.path("meanSsimY").asText() + ",psnr="
                        + attempt.path("globalPsnrY").asText() + ",eligible=" + attempt.path("feasible").asBoolean());
            }
            assertThat(created.path("resourceConsumption").path("totalCandidateOutputBytes").asLong())
                    .isLessThanOrEqualTo(optimizerProfile.maxCandidateStorageBytes());
            double sourceSsim = VideoEnhancementFixture.ffmpegSsimYForQualityOptimization(
                    ffmpeg, ffprobe, sourceFile, referenceFile);
            double sourcePsnr = VideoEnhancementFixture.ffmpegPsnrYForQualityOptimization(
                    ffmpeg, ffprobe, sourceFile, referenceFile);
            JsonNode originalMeasurement = report.path("originalMeasurement");
            assertThat(originalMeasurement.path("globalPsnrY").isNumber()).isTrue();
            assertThat(originalMeasurement.path("meanSsimY").isNumber()).isTrue();
            assertThat(sourceSsim).isCloseTo(originalMeasurement.path("meanSsimY").asDouble(), offset(0.02));
            assertThat(sourcePsnr).isCloseTo(originalMeasurement.path("globalPsnrY").asDouble(), offset(0.3));
            int comparisonAttempt = "SELECTED".equals(report.path("outcome").asString())
                    ? report.path("chosenAttempt").asInt() : report.path("declineCandidateAttempt").asInt();
            JsonNode comparedCandidate = attempts.get(comparisonAttempt - 1);
            J19MeasuredQuality independentlyMeasuredCandidate = independentlyMeasuredAttempts.get(comparisonAttempt);
            assertThat(independentlyMeasuredCandidate)
                    .as("the compared candidate was independently re-encoded and measured")
                    .isNotNull();
            JsonNode referenceImprovement = report.path("referenceImprovement");
            boolean independentlyMeasuredImprovement = independentlyMeasuredCandidate.psnrY() > sourcePsnr
                    && independentlyMeasuredCandidate.ssimY() > sourceSsim;
            assertThat(referenceImprovement.path("status").asString())
                    .isEqualTo(independentlyMeasuredImprovement ? "IMPROVED" : "NOT_IMPROVED");
            assertThat(referenceImprovement.path("sourceGlobalPsnrY").asDouble())
                    .isCloseTo(sourcePsnr, offset(0.3));
            assertThat(referenceImprovement.path("sourceMeanSsimY").asDouble())
                    .isCloseTo(sourceSsim, offset(0.02));
            assertThat(referenceImprovement.path("candidateGlobalPsnrY").asDouble())
                    .isCloseTo(comparedCandidate.path("globalPsnrY").asDouble(), offset(0.0001));
            assertThat(referenceImprovement.path("candidateMeanSsimY").asDouble())
                    .isCloseTo(comparedCandidate.path("meanSsimY").asDouble(), offset(0.0001));
            assertThat(referenceImprovement.path("candidateGlobalPsnrY").asDouble())
                    .as("improvement report agrees with independent FFmpeg PSNR")
                    .isCloseTo(independentlyMeasuredCandidate.psnrY(), offset(0.3));
            assertThat(referenceImprovement.path("candidateMeanSsimY").asDouble())
                    .as("improvement report agrees with independent FFmpeg SSIM")
                    .isCloseTo(independentlyMeasuredCandidate.ssimY(), offset(0.02));

            int videoCountAfterSearch = countArtifacts(tenant, principal, "video/mp4");
            int reportCountAfterSearch = countArtifacts(tenant, principal, "application/json");
            assertThat(reportCountAfterSearch).isEqualTo(reportCountBeforeRights + 1);
            assertThat(videoCountAfterSearch).as("one exact measured candidate is retained for review")
                    .isEqualTo(videoCountBeforeRights + 1);
            String reportId = created.path("reportArtifact").path("artifactId").asString();
            String reportVersion = created.path("reportArtifact").path("artifactVersionId").asString();
            String reportSha = created.path("reportSha256").asString();
            if ("SELECTED".equals(report.path("outcome").asString())) {
                assertThat(smallestEligible).as("the search chose its smallest eligible real encode").isNotNull();
                int chosenIndex = report.path("chosenAttempt").asInt();
                assertThat(chosenIndex).as("frozen selection policy: %s", optimizerProfile.selection())
                        .isEqualTo(smallestEligible.path("attempt").asInt());
                assertThat(created.path("chosen").path("artifactId").asString()).isNotEqualTo(sourceId);
                assertThat(report.path("attempts").get(chosenIndex - 1)
                        .path("candidateArtifactVersionRef").path("artifactId").asString())
                        .isEqualTo(created.path("chosen").path("artifactId").asString());
                String chosenId = created.path("chosen").path("artifactId").asString();
                String chosenVersion = created.path("chosen").path("artifactVersionId").asString();
                String chosenSha = created.path("chosen").path("sha256").asString();
                StoredArtifact chosenRow = storedArtifact(POSTGRES, tenant, principal, chosenId);
                byte[] chosenBytes = s3Bytes(LOCALSTACK, bucket, chosenRow);
                assertThat(sha256(chosenBytes)).isEqualTo(chosenSha);
                assertThat(exactContent(port, tenant, ownerToken, chosenId, chosenVersion, chosenSha))
                        .isEqualTo(chosenBytes);
                assertThat(report.path("candidateProcessingAdmission").path("status").asString())
                        .isEqualTo("ADMITTED");
                assertDerivedCandidateRights(port, tenant, ownerToken, chosenId, chosenVersion, chosenSha,
                        sourceId, sourceVersion, sourceSha, degradedRegistration, referenceId, referenceVersion,
                        expectedAttribution);
                JsonNode chosenMetadata = qualityArtifactMetadata(POSTGRES, tenant, principal, chosenId);
                assertThat(chosenMetadata.path("inputRightsProvenance"))
                        .as("the immutable chosen-output lineage preserves exact input license provenance")
                        .isEqualTo(report.path("inputRightsProvenance"));
                assertThat(chosenMetadata.path("candidateProcessingAdmission").isMissingNode())
                        .as("candidate lineage does not claim inherited rights before the derived record is appended")
                        .isTrue();
            } else {
                assertThat(report.path("outcome").asString()).isEqualTo("ABSTAINED");
                assertThat(smallestEligible).as("no attempt met both the SSIM threshold and source-size limit").isNull();
                assertThat(created.path("chosen").isNull()).isTrue();
                assertThat(report.path("abstainReason").asString()).isEqualTo("NO_ATTEMPT_MET_TARGET");
                assertThat(report.path("candidateDisposition").asString()).isEqualTo("INELIGIBLE_DECLINE_REVIEW_ONLY");
                int declineCandidateAttempt = report.path("declineCandidateAttempt").asInt();
                JsonNode declineAttempt = attempts.get(declineCandidateAttempt - 1);
                assertThat(declineAttempt.path("feasible").asBoolean()).isFalse();
                String candidateId = created.path("declineCandidate").path("artifactId").asString();
                String candidateVersion = created.path("declineCandidate").path("artifactVersionId").asString();
                String candidateSha = created.path("declineCandidate").path("sha256").asString();
                assertThat(report.path("candidateArtifactVersionRef").path("artifactId").asString())
                        .isEqualTo(candidateId);
                assertThat(report.path("candidateArtifactVersionRef").path("artifactVersionId").asString())
                        .isEqualTo(candidateVersion);
                assertThat(declineAttempt.path("candidateArtifactVersionRef").path("artifactId").asString())
                        .isEqualTo(candidateId);
                StoredArtifact candidateRow = storedArtifact(POSTGRES, tenant, principal, candidateId);
                byte[] candidateBytes = s3Bytes(LOCALSTACK, bucket, candidateRow);
                assertThat(sha256(candidateBytes)).isEqualTo(candidateSha);
                Path independentlyEncoded = work.resolve("bbb-attempt-" + declineCandidateAttempt + ".mp4");
                assertThat(candidateBytes).isEqualTo(Files.readAllBytes(independentlyEncoded));
                assertThat(exactContent(port, tenant, ownerToken, candidateId, candidateVersion, candidateSha))
                        .isEqualTo(candidateBytes);
                JsonNode candidateMetadata = qualityArtifactMetadata(POSTGRES, tenant, principal, candidateId);
                assertThat(candidateMetadata.path("candidateDisposition").asText())
                        .isEqualTo("INELIGIBLE_DECLINE_REVIEW_ONLY");
                assertThat(candidateMetadata.path("inputRightsProvenance"))
                        .isEqualTo(report.path("inputRightsProvenance"));
                assertThat(candidateMetadata.path("candidateProcessingAdmission").isMissingNode())
                        .as("decline candidate lineage does not claim inherited rights")
                        .isTrue();
                assertDerivedCandidateRights(port, tenant, ownerToken, candidateId, candidateVersion, candidateSha,
                        sourceId, sourceVersion, sourceSha, degradedRegistration, referenceId, referenceVersion,
                        expectedAttribution);
            }
            String derivedInputId = "SELECTED".equals(report.path("outcome").asString())
                    ? created.path("chosen").path("artifactId").asString()
                    : created.path("declineCandidate").path("artifactId").asString();
            String derivedInputVersion = "SELECTED".equals(report.path("outcome").asString())
                    ? created.path("chosen").path("artifactVersionId").asString()
                    : created.path("declineCandidate").path("artifactVersionId").asString();
            String derivedInputSha = "SELECTED".equals(report.path("outcome").asString())
                    ? created.path("chosen").path("sha256").asString()
                    : created.path("declineCandidate").path("sha256").asString();
            Map<String, Object> chainedDerivedInputRequest = licensedBbbOptimizationRequest(
                    "j19-derived-input-" + run, "j19-derived-lineage-" + run, derivedInputId,
                    derivedInputVersion, referenceId, referenceVersion, optimizerProfile);
            chainedDerivedInputRequest = new LinkedHashMap<>(chainedDerivedInputRequest);
            chainedDerivedInputRequest.put("search", Map.of("crfMin", 30, "crfMax", 30, "maxAttempts", 1));
            int videoCountBeforeDerivedInput = countArtifacts(tenant, principal, "video/mp4");
            int reportCountBeforeDerivedInput = countArtifacts(tenant, principal, "application/json");
            HttpResponse<String> chainedResponse = background(port, tenant, ownerToken,
                    chainedDerivedInputRequest).get(300, TimeUnit.SECONDS);
            assertThat(chainedResponse.statusCode()).as(chainedResponse.body()).isEqualTo(201);
            JsonNode chainedCreated = JSON.readTree(chainedResponse.body());
            assertThat(chainedCreated.path("replayed").asBoolean()).isFalse();
            assertThat(chainedCreated.path("report").path("sourceProcessingAdmission").path("status").asString())
                    .isEqualTo("ADMITTED");
            assertThat(chainedCreated.path("report").path("candidateProcessingAdmission").path("status").asString())
                    .isEqualTo("ADMITTED");
            assertThat(countArtifacts(tenant, principal, "video/mp4"))
                    .as("the exact derived input produces one successor candidate")
                    .isEqualTo(videoCountBeforeDerivedInput + 1);
            assertThat(countArtifacts(tenant, principal, "application/json"))
                    .as("the exact derived input produces one successor report")
                    .isEqualTo(reportCountBeforeDerivedInput + 1);
            int videoCountAfterDerivedInput = countArtifacts(tenant, principal, "video/mp4");
            int reportCountAfterDerivedInput = countArtifacts(tenant, principal, "application/json");
            String chainedCandidateId = "SELECTED".equals(chainedCreated.path("report").path("outcome").asString())
                    ? chainedCreated.path("chosen").path("artifactId").asString()
                    : chainedCreated.path("declineCandidate").path("artifactId").asString();
            String chainedCandidateVersion = "SELECTED".equals(
                    chainedCreated.path("report").path("outcome").asString())
                    ? chainedCreated.path("chosen").path("artifactVersionId").asString()
                    : chainedCreated.path("declineCandidate").path("artifactVersionId").asString();
            String chainedCandidateSha = "SELECTED".equals(
                    chainedCreated.path("report").path("outcome").asString())
                    ? chainedCreated.path("chosen").path("sha256").asString()
                    : chainedCreated.path("declineCandidate").path("sha256").asString();
            StoredArtifact chainedCandidateRow = storedArtifact(POSTGRES, tenant, principal, chainedCandidateId);
            byte[] chainedCandidateBytes = s3Bytes(LOCALSTACK, bucket, chainedCandidateRow);
            assertThat(sha256(chainedCandidateBytes)).isEqualTo(chainedCandidateSha);
            assertThat(exactContent(port, tenant, ownerToken, chainedCandidateId, chainedCandidateVersion,
                    chainedCandidateSha)).isEqualTo(chainedCandidateBytes);
            assertDerivedOfDerivedCandidateRights(port, tenant, ownerToken, chainedCandidateId,
                    chainedCandidateVersion, chainedCandidateSha, derivedInputId, derivedInputVersion,
                    derivedInputSha, degradedRegistration, referenceId, referenceVersion, expectedAttribution);
            assertThat(report.path("referenceImprovement").path("status").asString())
                    .isIn("IMPROVED", "NOT_IMPROVED", "NOT_EVALUATED");
            JsonNode reportRecord = JSON.readTree(s3Bytes(LOCALSTACK, bucket,
                    storedArtifact(POSTGRES, tenant, principal, reportId)));
            assertThat(reportRecord.path("report")).isEqualTo(report);
            assertThat(reportRecord.path("reportSha256").asString()).isEqualTo(reportSha);
            assertThat(sha256(JSON.writeValueAsBytes(report))).isEqualTo(reportSha);
            JsonNode reportMetadata = qualityArtifactMetadata(POSTGRES, tenant, principal, reportId);
            assertThat(reportMetadata.path("inputRightsProvenance"))
                    .as("the durable PostgreSQL report lineage preserves exact input license provenance")
                    .isEqualTo(report.path("inputRightsProvenance"));

            stopLauncher(launcher);
            launcher = null;
            ownerToken = licensedQualityClientCredentialsToken(inputTokenUrl, inputClientId, inputSecretFile);
            registrarToken = licensedQualityClientCredentialsToken(registrarTokenUrl, registrarClientId, registrarSecretFile);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            MediaDevProjectTimelineRestartIT.selectWorkspaceContext(port, tenant, ownerToken, workspaceId);
            JsonNode reportAfterRestart = get(port, tenant, ownerToken,
                    OPTIMIZATIONS + "/" + reportId, 200);
            assertThat(reportAfterRestart.path("report")).isEqualTo(report);
            assertThat(reportAfterRestart.path("reportSha256").asString()).isEqualTo(reportSha);
            if ("ABSTAINED".equals(report.path("outcome").asString())) {
                assertThat(reportAfterRestart.path("declineCandidate").path("artifactId").asString())
                        .isEqualTo(created.path("declineCandidate").path("artifactId").asString());
                assertThat(reportAfterRestart.path("declineCandidate").path("artifactVersionId").asString())
                        .isEqualTo(created.path("declineCandidate").path("artifactVersionId").asString());
            }
            JsonNode referenceRightsAfterRestart = get(port, tenant, ownerToken,
                    "/dev/v1/rights/artifacts/" + referenceId + "/versions/" + referenceVersion + "/attestations", 200);
            JsonNode sourceRightsAfterRestart = get(port, tenant, ownerToken,
                    "/dev/v1/rights/artifacts/" + sourceId + "/versions/" + sourceVersion + "/attestations", 200);
            assertThat(referenceRightsAfterRestart.path("processingAdmissionByPurpose").path("video.optimize")
                    .path("verdict").asString())
                    .isEqualTo("ADMITTED");
            assertThat(sourceRightsAfterRestart.path("processingAdmissionByPurpose").path("video.optimize")
                    .path("verdict").asString())
                    .isEqualTo("ADMITTED");
            assertThat(sourceRightsAfterRestart.path("attestations")).hasSize(1);
            assertThat(referenceRightsAfterRestart.path("attestations")).hasSize(1);
            assertPreparationManifestReadback(referenceRightsAfterRestart, referenceEntry);
            assertPreparationManifestReadback(sourceRightsAfterRestart, degradedEntry);
            JsonNode sourceRegistrationAfterRestart = assertBigBuckBunnyAutoIngestion(sourceRightsAfterRestart,
                    degradedEntry, sourceId, sourceVersion, sourceSha, principal, workspaceId,
                    MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, registrarSubject),
                    frameShas, expectedAttribution);
            assertThat(sourceRegistrationAfterRestart.path("attestationId").asString())
                    .isEqualTo(degradedRegistration.path("attestationId").asString());
            JsonNode referenceRegistrationAfterRestart = assertBigBuckBunnyAutoIngestion(
                    referenceRightsAfterRestart, referenceEntry, referenceId, referenceVersion,
                    referenceSha, principal, workspaceId,
                    MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, registrarSubject),
                    frameShas, expectedAttribution);
            assertThat(referenceRegistrationAfterRestart.path("attestationId").asString())
                    .isEqualTo(referenceRegistration.path("attestationId").asString());
            JsonNode replay = post(port, tenant, ownerToken, OPTIMIZATIONS, request, 200);
            assertThat(replay.path("replayed").asBoolean()).isTrue();
            assertThat(replay.path("reportArtifact").path("artifactId").asString()).isEqualTo(reportId);
            assertThat(replay.path("reportArtifact").path("artifactVersionId").asString()).isEqualTo(reportVersion);
            assertThat(replay.path("reportSha256").asString()).isEqualTo(reportSha);
            assertThat(replay.path("report")).isEqualTo(report);
            if ("ABSTAINED".equals(report.path("outcome").asString())) {
                assertThat(replay.path("declineCandidate").path("artifactId").asString())
                        .isEqualTo(created.path("declineCandidate").path("artifactId").asString());
                assertThat(replay.path("declineCandidate").path("artifactVersionId").asString())
                        .isEqualTo(created.path("declineCandidate").path("artifactVersionId").asString());
            }
            assertThat(countArtifacts(tenant, principal, "video/mp4")).isEqualTo(videoCountAfterDerivedInput);
            assertThat(countArtifacts(tenant, principal, "application/json")).isEqualTo(reportCountAfterDerivedInput);
            assertThat(exactContent(port, tenant, ownerToken, reportId, reportVersion,
                    reportAfterRestart.path("reportArtifact").path("sha256").asString()))
                    .isEqualTo(s3Bytes(LOCALSTACK, bucket, storedArtifact(POSTGRES, tenant, principal, reportId)));
            if ("ABSTAINED".equals(report.path("outcome").asString())) {
                String candidateId = created.path("declineCandidate").path("artifactId").asString();
                String candidateVersion = created.path("declineCandidate").path("artifactVersionId").asString();
                String candidateSha = created.path("declineCandidate").path("sha256").asString();
                assertThat(exactContent(port, tenant, ownerToken, candidateId, candidateVersion, candidateSha))
                        .isEqualTo(s3Bytes(LOCALSTACK, bucket, storedArtifact(POSTGRES, tenant, principal, candidateId)));
                JsonNode declined = post(port, tenant, ownerToken,
                        OPTIMIZATIONS + "/" + reportId + "/local-choice",
                        Map.of("reportArtifactVersionId", reportVersion,
                                "choice", optimizerProfile.noEligibleCandidate()), 200);
                assertThat(declined.path("choice").asString()).isEqualTo(optimizerProfile.noEligibleCandidate());
                assertThat(declined.path("effect").asString())
                        .isEqualTo("LOCAL_ONLY_NO_PROJECT_OR_VERSIONED_OBJECT_MUTATION");
                assertThat(declined.path("selectedArtifactVersionRef").isNull()).isTrue();
                assertThat(declined.path("originalArtifactVersionRef").path("artifactVersionId").asString())
                        .isEqualTo(sourceVersion);
                assertThat(declined.path("candidateArtifactVersionRef").path("artifactId").asString())
                        .isEqualTo(candidateId);
                assertThat(declined.path("declinedCandidateArtifactVersionRef").path("artifactVersionId").asString())
                        .isEqualTo(candidateVersion);
                JsonNode declinedMetric = declined.path("metricResults").get(0);
                assertThat(declinedMetric.path("candidateArtifactVersionRef").path("artifactId").asString())
                        .isEqualTo(candidateId);
                assertThat(declinedMetric.path("candidate").path("rawValue").asDouble())
                        .isEqualTo(report.path("attempts").get(report.path("declineCandidateAttempt").asInt() - 1)
                                .path("qualityValue").asDouble());
            }
            String lineageId = request.get("lineageId").toString();
            if ("SELECTED".equals(report.path("outcome").asString())) {
                String chosenVersion = created.path("chosen").path("artifactVersionId").asString();
                String undoPath = "/dev/v1/quality/lineages/" + lineageId + "/undo";
                Map<String, Object> undoRequest = Map.of("requestId", "j19-bbb-undo-" + run,
                        "expectedHeadArtifactVersionId", chosenVersion);
                JsonNode undone = post(port, tenant, ownerToken, undoPath, undoRequest, 201);
                assertThat(undone.path("head").path("artifactId").asString()).isEqualTo(sourceId);
                assertThat(undone.path("head").path("artifactVersionId").asString()).isEqualTo(sourceVersion);
                JsonNode lineageAfterUndo = get(port, tenant, ownerToken,
                        "/dev/v1/quality/lineages/" + lineageId, 200);
                assertThat(lineageAfterUndo.path("events").toString()).contains("BASE", "APPLY", "UNDO");
                JsonNode undoReplay = post(port, tenant, ownerToken, undoPath, undoRequest, 200);
                assertThat(undoReplay.path("replayed").asBoolean()).isTrue();
                assertThat(undoReplay.path("head")).isEqualTo(undone.path("head"));
            } else {
                assertThat(report.path("outcome").asString()).isEqualTo("ABSTAINED");
                assertThat(get(port, tenant, ownerToken, "/dev/v1/quality/lineages/" + lineageId, 404)
                        .path("error").path("code").asString()).isNotBlank();
            }
            if (includeFaultScenarios) {
                exerciseLicensedJ19FaultScenarios(port, tenant, principal, ownerToken, launcher, sourceId,
                        sourceVersion, referenceId, referenceVersion, optimizerProfile, run);
            }
            int videosBeforeEncodeTimeRevocation = countArtifacts(tenant, principal, "video/mp4");
            int reportsBeforeEncodeTimeRevocation = countArtifacts(tenant, principal, "application/json");
            Map<String, Object> encodeTimeRevocationRequest = new LinkedHashMap<>(licensedBbbOptimizationRequest(
                    "j19-encode-time-revoke-" + run, "j19-encode-time-revoke-lineage-" + run,
                    sourceId, sourceVersion, referenceId, referenceVersion, optimizerProfile));
            encodeTimeRevocationRequest.put("search", Map.of("crfMin", 30, "crfMax", 30, "maxAttempts", 1));
            CompletableFuture<HttpResponse<String>> encodeTimeRevocationSearch = background(
                    port, tenant, ownerToken, encodeTimeRevocationRequest);
            ProcessHandle revocationBarrierEncoder = awaitEncoder(launcher);
            assertThat(revocationBarrierEncoder)
                    .as("the licensed encoder is active before its source grant is revoked")
                    .isNotNull();
            String revocationReason = "J19 test revokes a source during the encode barrier";
            JsonNode productRevocation = post(port, tenant, registrarToken,
                    "/api/v1/rights/verified-license-registrations/"
                            + degradedRegistration.path("attestationId").asString() + "/revoke",
                    Map.of("catalogEntryId", degradedEntry.path("id").asString(),
                            "artifactId", sourceId,
                            "artifactVersionId", sourceVersion,
                            "reason", revocationReason), 200);
            assertThat(productRevocation.path("attestationId").asString())
                    .isEqualTo(degradedRegistration.path("attestationId").asString());
            assertThat(productRevocation.path("artifactId").asString()).isEqualTo(sourceId);
            assertThat(productRevocation.path("artifactVersionId").asString()).isEqualTo(sourceVersion);
            assertThat(productRevocation.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
            assertThat(productRevocation.path("status").asString()).isEqualTo("REVOKED");
            assertThat(productRevocation.path("reason").asString()).isEqualTo(revocationReason);
            assertThat(productRevocation.path("revokedByPrincipalId").asString())
                    .isEqualTo(MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, registrarSubject));
            assertThat(productRevocation.path("replayed").asBoolean()).isFalse();
            JsonNode revokedSourceRights = get(port, tenant, ownerToken,
                    "/dev/v1/rights/artifacts/" + sourceId + "/versions/" + sourceVersion + "/attestations", 200);
            JsonNode revokedSourceAttestation = revokedSourceRights.path("attestations").get(0);
            assertThat(revokedSourceAttestation.path("attestationId").asString())
                    .isEqualTo(degradedRegistration.path("attestationId").asString());
            assertThat(revokedSourceAttestation.path("status").asString()).isEqualTo("REVOKED");
            assertThat(revokedSourceAttestation.path("revocation").path("reason").asString())
                    .isEqualTo(revocationReason);
            HttpResponse<String> encodeTimeRevocation = encodeTimeRevocationSearch.get(2, TimeUnit.MINUTES);
            assertThat(encodeTimeRevocation.statusCode()).as(encodeTimeRevocation.body()).isEqualTo(409);
            assertThat(JSON.readTree(encodeTimeRevocation.body()).path("error").path("code").asString())
                    .isEqualTo("RIGHTS_DECISION_CHANGED");
            assertThat(revocationBarrierEncoder.isAlive())
                    .as("the encode finishes before the pre-publication currentness fence")
                    .isFalse();
            assertThat(countArtifacts(tenant, principal, "video/mp4"))
                    .as("a source revoked during encoding is rejected before candidate publication")
                    .isEqualTo(videosBeforeEncodeTimeRevocation);
            assertThat(countArtifacts(tenant, principal, "application/json"))
                    .as("a source revoked during encoding is rejected before report publication")
                    .isEqualTo(reportsBeforeEncodeTimeRevocation);
            int videosBeforeRevokedDerivedInput = countArtifacts(tenant, principal, "video/mp4");
            int reportsBeforeRevokedDerivedInput = countArtifacts(tenant, principal, "application/json");
            Map<String, Object> revokedDerivedInputRequest = licensedBbbOptimizationRequest(
                    "j19-revoked-derived-input-" + run, "j19-revoked-derived-lineage-" + run,
                    derivedInputId, derivedInputVersion, referenceId, referenceVersion, optimizerProfile);
            JsonNode revokedDerivedInput = post(port, tenant, ownerToken, OPTIMIZATIONS,
                    revokedDerivedInputRequest, 403);
            assertThat(revokedDerivedInput.path("error").path("code").asString()).isEqualTo("RIGHTS_REVOKED");
            assertThat(countArtifacts(tenant, principal, "video/mp4"))
                    .as("revoked direct ancestry blocks a derived input before another encode is published")
                    .isEqualTo(videosBeforeRevokedDerivedInput);
            assertThat(countArtifacts(tenant, principal, "application/json"))
                    .as("revoked direct ancestry blocks a derived input before another report is published")
                    .isEqualTo(reportsBeforeRevokedDerivedInput);
            System.out.printf("J19-BBB outcome=%s attempts=%d elapsedMs=%d baselineSSIM=%s baselinePSNR=%s "
                            + "attemptsMeasured=%s referenceImprovement=%s candidate=%s source=%s reference=%s "
                            + "report=%s sha256=%s%n",
                    report.path("outcome").asString(), attempts.size(), searchElapsedMillis,
                    originalMeasurement.path("meanSsimY").asText(), originalMeasurement.path("globalPsnrY").asText(),
                    attemptSummary, referenceImprovement, report.path("candidateArtifactVersionRef"),
                    sourceId + "@" + sourceVersion, referenceId + "@" + referenceVersion, reportId, reportSha);
            passed = true;
        } finally {
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            if (sharedAuth != null) sharedAuth.close();
            dropSchema(POSTGRES, schema);
            dropSchema(POSTGRES, mediaSchema);
            dropSchema(POSTGRES, authSchema);
            deleteBucket(LOCALSTACK, bucket);
            deleteTree(services);
            deleteTree(work);
            if (passed) Files.deleteIfExists(log);
            else System.err.println("J-19 BBB licensed quality IT failure log retained at " + log);
        }
    }

    private static void exerciseLicensedJ19FaultScenarios(int port, String tenant, String principal, String token,
            Process launcher, String sourceId, String sourceVersion, String referenceId, String referenceVersion,
            J19OptimizerProfile optimizerProfile, String run) throws Exception {
        int videosBeforeCancel = countArtifacts(tenant, principal, "video/mp4");
        int reportsBeforeCancel = countArtifacts(tenant, principal, "application/json");
        String cancelRequestId = "j19-cancel-" + run;
        String cancelLineageId = "j19-cancel-lineage-" + run;
        Map<String, Object> cancelRequest = licensedBbbOptimizationRequest(cancelRequestId, cancelLineageId,
                sourceId, sourceVersion, referenceId, referenceVersion, optimizerProfile);
        CompletableFuture<HttpResponse<String>> cancelledSearch = background(port, tenant, token, cancelRequest);
        ProcessHandle cancelledEncoder = awaitEncoder(launcher);
        assertThat(cancelledEncoder).as("licensed J-19 FFmpeg child is running before cancellation").isNotNull();
        assertThat(cancelledSearch.isDone()).isFalse();
        HttpResponse<String> cancel = send(port, tenant, token, "POST",
                OPTIMIZATIONS + "/" + cancelRequestId + "/cancel", "{}");
        assertThat(cancel.statusCode()).as(cancel.body()).isEqualTo(200);
        HttpResponse<String> cancelled = cancelledSearch.get(2, TimeUnit.MINUTES);
        assertThat(cancelled.statusCode()).as(cancelled.body()).isEqualTo(409);
        assertThat(cancelled.body()).contains("OPTIMIZATION_CANCELLED");
        Thread.sleep(300);
        assertThat(cancelledEncoder.isAlive()).as("cancelled licensed FFmpeg child exited").isFalse();
        assertThat(countArtifacts(tenant, principal, "video/mp4")).isEqualTo(videosBeforeCancel);
        assertThat(countArtifacts(tenant, principal, "application/json")).isEqualTo(reportsBeforeCancel);
        assertThat(headKinds(tenant, cancelLineageId)).isEmpty();

        JsonNode afterCancelRetry = post(port, tenant, token, OPTIMIZATIONS, cancelRequest, 201);
        assertDeclinedJ19Result(port, tenant, token, sourceVersion, optimizerProfile, afterCancelRetry);
        assertThat(countArtifacts(tenant, principal, "video/mp4")).isEqualTo(videosBeforeCancel + 1);
        assertThat(countArtifacts(tenant, principal, "application/json")).isEqualTo(reportsBeforeCancel + 1);
        assertThat(headKinds(tenant, cancelLineageId)).isEmpty();

        int videosBeforeKill = countArtifacts(tenant, principal, "video/mp4");
        int reportsBeforeKill = countArtifacts(tenant, principal, "application/json");
        String killRequestId = "j19-kill-" + run;
        String killLineageId = "j19-kill-lineage-" + run;
        Map<String, Object> killRequest = licensedBbbOptimizationRequest(killRequestId, killLineageId,
                sourceId, sourceVersion, referenceId, referenceVersion, optimizerProfile);
        CompletableFuture<HttpResponse<String>> killedSearch = background(port, tenant, token, killRequest);
        ProcessHandle killedEncoder = awaitEncoder(launcher);
        assertThat(killedEncoder).as("licensed J-19 FFmpeg child is running before SIGKILL").isNotNull();
        killedEncoder.destroyForcibly();
        HttpResponse<String> unknown = killedSearch.get(2, TimeUnit.MINUTES);
        assertThat(unknown.statusCode()).as(unknown.body()).isEqualTo(503);
        assertThat(unknown.body()).contains("OPTIMIZATION_OUTCOME_UNKNOWN").contains("\"outcome\":\"UNKNOWN\"");
        assertThat(killedEncoder.isAlive()).as("SIGKILLed licensed FFmpeg child exited before retry").isFalse();
        assertThat(countArtifacts(tenant, principal, "video/mp4")).isEqualTo(videosBeforeKill);
        assertThat(countArtifacts(tenant, principal, "application/json")).isEqualTo(reportsBeforeKill);
        assertThat(headKinds(tenant, killLineageId)).isEmpty();

        JsonNode afterKillRetry = post(port, tenant, token, OPTIMIZATIONS, killRequest, 201);
        assertDeclinedJ19Result(port, tenant, token, sourceVersion, optimizerProfile, afterKillRetry);
        JsonNode replay = post(port, tenant, token, OPTIMIZATIONS, killRequest, 200);
        assertThat(replay.path("replayed").asBoolean()).isTrue();
        assertThat(replay.path("reportArtifact")).isEqualTo(afterKillRetry.path("reportArtifact"));
        assertThat(replay.path("reportSha256").asString()).isEqualTo(afterKillRetry.path("reportSha256").asString());
        assertThat(countArtifacts(tenant, principal, "video/mp4")).isEqualTo(videosBeforeKill + 1);
        assertThat(countArtifacts(tenant, principal, "application/json")).isEqualTo(reportsBeforeKill + 1);
        assertThat(headKinds(tenant, killLineageId)).isEmpty();
    }

    private static void assertDeclinedJ19Result(int port, String tenant, String token, String sourceVersion,
            J19OptimizerProfile optimizerProfile, JsonNode created) throws Exception {
        assertThat(created.path("replayed").asBoolean()).isFalse();
        JsonNode report = created.path("report");
        assertThat(report.path("outcome").asString()).isEqualTo("ABSTAINED");
        assertThat(report.path("abstainReason").asString()).isEqualTo("NO_ATTEMPT_MET_TARGET");
        assertThat(report.path("candidateDisposition").asString()).isEqualTo("INELIGIBLE_DECLINE_REVIEW_ONLY");
        String candidateId = created.path("declineCandidate").path("artifactId").asString();
        String candidateVersion = created.path("declineCandidate").path("artifactVersionId").asString();
        String reportId = created.path("reportArtifact").path("artifactId").asString();
        String reportVersion = created.path("reportArtifact").path("artifactVersionId").asString();
        JsonNode declined = post(port, tenant, token, OPTIMIZATIONS + "/" + reportId + "/local-choice",
                Map.of("reportArtifactVersionId", reportVersion,
                        "choice", optimizerProfile.noEligibleCandidate()), 200);
        assertThat(declined.path("choice").asString()).isEqualTo(optimizerProfile.noEligibleCandidate());
        assertThat(declined.path("selectedArtifactVersionRef").isNull()).isTrue();
        assertThat(declined.path("originalArtifactVersionRef").path("artifactVersionId").asString())
                .isEqualTo(sourceVersion);
        assertThat(declined.path("declinedCandidateArtifactVersionRef").path("artifactId").asString())
                .isEqualTo(candidateId);
        assertThat(declined.path("declinedCandidateArtifactVersionRef").path("artifactVersionId").asString())
                .isEqualTo(candidateVersion);
        assertThat(declined.path("effect").asString())
                .isEqualTo("LOCAL_ONLY_NO_PROJECT_OR_VERSIONED_OBJECT_MUTATION");
    }

    private static J19OptimizerProfile readJ19OptimizerProfile(Path calibrationFixture) throws Exception {
        byte[] configBytes = Files.readAllBytes(calibrationFixture.resolve("evaluation-config.json"));
        byte[] calibrationBytes = Files.readAllBytes(calibrationFixture.resolve("calibration-results.json"));
        JsonNode config = JSON.readTree(configBytes);
        JsonNode calibration = JSON.readTree(calibrationBytes);
        String configSha256 = sha256(configBytes);
        String calibrationResultsSha256 = sha256(calibrationBytes);

        assertThat(config.path("schema").asString()).isEqualTo("media.j19.held-out-calibration-config.v1");
        assertThat(config.path("status").asString()).isEqualTo("FROZEN_BEFORE_MEASUREMENT");
        assertThat(config.path("thresholdChangeAfterMeasurement").asString()).isEqualTo("prohibited");
        assertThat(configSha256)
                .as("the checked-in held-out evaluation config remains the reviewed frozen input")
                .isEqualTo(J19_FROZEN_EVALUATION_CONFIG_SHA256);
        assertThat(calibration.path("schema").asString()).isEqualTo("media.j19.held-out-calibration-result.v2");
        assertThat(calibrationResultsSha256)
                .as("the checked-in held-out calibration results remain the reviewed frozen artifact")
                .isEqualTo(J19_FROZEN_CALIBRATION_RESULTS_SHA256);
        assertThat(calibration.path("status").asString())
                .isEqualTo("OBJECTIVE_RESPONSE_CURVE_MEASURED_NO_SELECTION");
        assertThat(calibration.path("evaluationConfigSha256").asString()).isEqualTo(configSha256);
        assertThat(calibration.path("fixtureId").asString()).isEqualTo(config.path("heldOutFixtureId").asString());
        assertThat(calibration.path("purpose").asString())
                .contains("no optimizer search", "perceptual claim");
        assertThat(calibration.path("execution").path("optimizerInvoked").asBoolean()).isFalse();
        assertThat(calibration.path("execution").path("optimizerCandidatesGenerated").asInt()).isZero();
        assertThat(calibration.path("execution").path("selectedEvaluationSequenceExamined").asBoolean()).isFalse();
        assertThat(calibration.path("measurements").path("optimizerSearchInvoked").asBoolean()).isFalse();
        assertThat(calibration.path("measurements").path("candidateSelection").asString()).isEqualTo("NONE");
        assertThat(calibration.path("measurements").path("perceptualThresholdCalibration").asString())
                .startsWith("NOT_ESTABLISHED");

        JsonNode measurement = config.path("measurement");
        String qualityMetric = measurement.path("qualityMetric").asString();
        String metric = switch (qualityMetric) {
            case "mean luma SSIM (8x8 windows, stride 4)" -> "ssim";
            default -> throw new AssertionError("unsupported frozen J-19 quality metric: " + qualityMetric);
        };
        String secondaryMetric = measurement.path("secondaryMetric").asString();
        String secondaryMetricRole = measurement.path("secondaryMetricRole").asString();
        assertThat(qualityMetric).isEqualTo("mean luma SSIM (8x8 windows, stride 4)");
        assertThat(secondaryMetric).isEqualTo("global luma PSNR");
        assertThat(secondaryMetricRole).isEqualTo("report-only");
        assertThat(calibration.path("measurementMethod").path("methodRef").asString())
                .isEqualTo(measurement.path("methodRef").asString());
        assertThat(calibration.path("measurementMethod").path("methodVersion").asString())
                .isEqualTo(measurement.path("methodVersion").asString());
        double minimumQuality = measurement.path("threshold").asDouble(Double.NaN);
        assertThat(calibration.path("measurements").path("threshold").asDouble(Double.NaN))
                .isEqualTo(minimumQuality);
        assertThat(calibration.path("priorFixedInputCheck").path("measurements").path("threshold").asDouble())
                .isEqualTo(minimumQuality);
        assertThat(minimumQuality).isEqualTo(0.95);

        JsonNode optimizer = config.path("optimizerPolicy");
        String objective = optimizer.path("goal").asString();
        int crfMin = optimizer.path("crfMin").asInt();
        int crfMax = optimizer.path("crfMax").asInt();
        int maxAttempts = optimizer.path("maxAttempts").asInt();
        long maxSearchDurationMillis = Math.multiplyExact(optimizer.path("deadlineSeconds").asLong(), 1_000L);
        int encoderConcurrency = optimizer.path("encoderConcurrency").asInt();
        long maxCandidateStorageBytes = optimizer.path("maxCumulativeCandidateBytes").asLong();
        String candidateEncoder = optimizer.path("candidateEncoder").asString();
        String selection = optimizer.path("selection").asString();
        String noEligibleCandidate = optimizer.path("noEligibleCandidate").asString();
        assertThat(objective).isEqualTo("MIN_BYTES_AT_QUALITY");
        assertThat(crfMin).isEqualTo(12);
        assertThat(crfMax).isEqualTo(45);
        assertThat(maxAttempts).isEqualTo(8);
        assertThat(maxSearchDurationMillis).isEqualTo(300_000L);
        assertThat(encoderConcurrency).isEqualTo(1);
        assertThat(maxCandidateStorageBytes).isEqualTo(64L * 1024L * 1024L);
        assertThat(candidateEncoder).isEqualTo("libx264");
        assertThat(selection).isEqualTo("smallest valid eligible candidate");
        assertThat(noEligibleCandidate).isEqualTo("DECLINE_SUCCESSOR");

        JsonNode probes = config.path("heldOutCalibrationProbes");
        assertThat(calibration.path("execution").path("maxProbeEncodes").asInt())
                .isEqualTo(probes.path("maxProbeEncodes").asInt());
        assertThat(calibration.path("execution").path("fixedCalibrationProbesGenerated").asInt())
                .isEqualTo(probes.path("maxProbeEncodes").asInt());
        assertThat(calibration.path("execution").path("maxTotalExecutionSeconds").asInt())
                .isEqualTo(probes.path("maxTotalExecutionSeconds").asInt());
        assertThat(calibration.path("execution").path("maxCumulativeEncodedBytes").asLong())
                .isEqualTo(probes.path("maxCumulativeEncodedBytes").asLong());
        assertThat(calibration.path("execution").path("encoderConcurrency").asInt())
                .isEqualTo(probes.path("encoderConcurrency").asInt());
        assertThat(calibration.path("execution").path("cumulativeEncodedBytes").asLong())
                .isLessThanOrEqualTo(probes.path("maxCumulativeEncodedBytes").asLong());
        assertThat(calibration.path("measurements").path("probeGrid")).hasSize(probes.path("maxProbeEncodes").asInt());

        JsonNode comparison = config.path("comparison");
        JsonNode comparisonReference = config.path("comparisonReferenceProfile");
        assertThat(comparisonReference.path("lossless").asBoolean()).isTrue();
        String comparisonBasis = "INDEPENDENT_REFERENCE";
        JsonNode alignment = calibration.path("alignment");
        int width = comparison.path("width").asInt();
        int height = comparison.path("height").asInt();
        String framesPerSecond = comparison.path("framesPerSecond").asString();
        int frameCount = comparison.path("frameCount").asInt();
        String audio = comparison.path("audio").asString();
        assertThat(width).isEqualTo(640);
        assertThat(height).isEqualTo(360);
        assertThat(framesPerSecond).isEqualTo("24/1");
        assertThat(frameCount).isEqualTo(48);
        assertThat(audio).isEqualTo("none");
        assertThat(alignment.path("width").asInt()).isEqualTo(width);
        assertThat(alignment.path("height").asInt()).isEqualTo(height);
        assertThat(alignment.path("framesPerSecond").asString()).isEqualTo(framesPerSecond);
        assertThat(alignment.path("alignedFrames").asInt()).isEqualTo(frameCount);
        assertThat(alignment.path("audio").asString()).isEqualTo(audio);
        assertThat(alignment.path("presentationTimesMatch").asBoolean()).isTrue();

        return new J19OptimizerProfile(objective, metric, comparisonBasis, minimumQuality, crfMin, crfMax, maxAttempts,
                maxSearchDurationMillis, encoderConcurrency, maxCandidateStorageBytes, candidateEncoder, selection,
                noEligibleCandidate, secondaryMetric, secondaryMetricRole, width, height, frameCount,
                config.path("heldOutFixtureId").asString());
    }

    private static String requiredQualityEnvironment(String name) {
        String value = System.getenv(name);
        assertThat(value).as("%s supplied by the selected J-19 licensed selector", name).isNotBlank();
        return value;
    }

    private static Path requiredQualityPath(String name) {
        String value = requiredQualityEnvironment(name);
        Path path = Path.of(value);
        assertThat(path.isAbsolute()).as("%s names an absolute file", name).isTrue();
        return path;
    }

    /** Obtains a short-lived real client_credentials token; never includes the secret or token in assertion text. */
    private static String licensedQualityClientCredentialsToken(String tokenUrl, String clientId, Path secretFile)
            throws Exception {
        String clientSecret = Files.readString(secretFile, StandardCharsets.UTF_8).strip();
        assertThat(clientSecret).as("the protected client secret file contains a value").isNotBlank();
        String form = "grant_type=client_credentials&client_id=" + URLEncoder.encode(clientId, StandardCharsets.UTF_8)
                + "&client_secret=" + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8);
        HttpRequest request = HttpRequest.newBuilder(URI.create(tokenUrl))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .timeout(Duration.ofSeconds(20))
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8)).build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("client_credentials issuance for %s", clientId).isEqualTo(200);
        String token = JSON.readTree(response.body()).path("access_token").asString();
        assertThat(token).as("the identity provider returned an access token for %s", clientId).isNotBlank();
        return token;
    }

    private static JsonNode qualityLicenseCatalogEntry(JsonNode catalog, String id) {
        for (JsonNode entry : catalog.path("entries")) {
            if (id.equals(entry.path("id").asString())) return entry;
        }
        throw new AssertionError("J-19 source-license catalog entry is missing: " + id);
    }

    private J08RestorationResult exerciseLicensedBbbRestoration(int port, String tenant, String principal, String bucket,
            String token, String run, String schema,
            String sourceId, String sourceVersion, String sourceSha, byte[] sourceBytes,
            VideoEnhancementFixture.Probe sourceProbe, String referenceId, String referenceVersion,
            String referenceSha, byte[] referenceBytes,
            Path ffmpeg, Path ffprobe, Path work, JsonNode sourceRegistration, JsonNode sourceEntry,
            JsonNode referenceRegistration, JsonNode referenceEntry, String expectedAttribution) throws Exception {
        Map<String, Object> enhanceRequest = licensedBbbEnhancementRequest(
                "j08-bbb-enhance-" + run, sourceId, sourceVersion);
        int videosBeforeEnhance = countArtifacts(tenant, principal, "video/mp4", schema);
        long enhancementStarted = System.nanoTime();
        JsonNode enhanced = post(port, tenant, token, "/dev/v1/video/enhancements", enhanceRequest, 201);
        long enhancementMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - enhancementStarted);
        assertThat(enhanced.path("replayed").asBoolean()).isFalse();
        String enhancedId = enhanced.path("outputId").asString();
        String enhancedVersion = enhanced.path("artifact").path("artifactVersionId").asString();
        String enhancedSha = enhanced.path("artifact").path("sha256").asString();
        assertThat(enhancedId).isNotEqualTo(sourceId);
        JsonNode enhancementLineage = enhanced.path("lineage");
        assertThat(enhancementLineage.path("source").path("artifactId").asString()).isEqualTo(sourceId);
        assertThat(enhancementLineage.path("source").path("artifactVersionId").asString()).isEqualTo(sourceVersion);
        assertThat(enhancementLineage.path("source").path("sha256").asString()).isEqualTo(sourceSha);
        assertThat(enhancementLineage.path("timeline").path("frameCount").asInt()).isEqualTo(48);
        assertThat(enhancementLineage.path("timeline").path("width").asInt()).isEqualTo(640);
        assertThat(enhancementLineage.path("timeline").path("height").asInt()).isEqualTo(360);
        assertThat(enhancementLineage.path("timeline").path("ptsEqualInstants").asBoolean()).isTrue();
        assertThat(enhancementLineage.path("audio").path("mode").asString()).isEqualTo("NONE");
        assertThat(enhancementLineage.path("claims").path("quality").asString()).isEqualTo("NONE");
        assertThat(enhancementLineage.path("filterGraph").asString())
                .contains("hqdn3d", "deblock", "unsharp", "eq=");

        StoredArtifact enhancedRow = storedArtifact(POSTGRES, tenant, principal, enhancedId, schema);
        assertThat(enhancedRow.versionId()).isEqualTo(enhancedVersion);
        assertThat(enhancedRow.sha256()).isEqualTo(enhancedSha);
        byte[] enhancedBytes = s3Bytes(LOCALSTACK, bucket, enhancedRow);
        assertThat(sha256(enhancedBytes)).isEqualTo(enhancedSha);
        assertThat(exactContent(port, tenant, token, enhancedId, enhancedVersion, enhancedSha)).isEqualTo(enhancedBytes);
        assertThat(s3Bytes(LOCALSTACK, bucket, storedArtifact(POSTGRES, tenant, principal, sourceId, schema)))
                .as("enhancement never mutates the licensed degraded source").isEqualTo(sourceBytes);
        Path enhancedFile = work.resolve("j08-bbb-enhanced.mp4");
        Files.write(enhancedFile, enhancedBytes);
        VideoEnhancementFixture.Probe enhancedProbe = VideoEnhancementFixture.probe(ffprobe, enhancedFile);
        assertThat(enhancedProbe.pts()).as("all enhanced frame instants match the source")
                .containsExactlyElementsOf(sourceProbe.pts());
        assertThat(enhancedProbe.timeBaseNum()).isEqualTo(sourceProbe.timeBaseNum());
        assertThat(enhancedProbe.timeBaseDen()).isEqualTo(sourceProbe.timeBaseDen());
        assertThat(enhancedProbe.audioStreams()).isZero();
        assertThat(enhancedProbe.durationSeconds()).isCloseTo(sourceProbe.durationSeconds(), offset(0.001));

        JsonNode enhancedRights = get(port, tenant, token, "/dev/v1/rights/artifacts/" + enhancedId
                + "/versions/" + enhancedVersion + "/attestations", 200);
        assertThat(enhancedRights.path("attestations")).hasSize(1);
        JsonNode derived = enhancedRights.path("attestations").get(0);
        assertThat(derived.path("origin").asString()).isEqualTo("DERIVED_LICENSE");
        assertThat(derived.path("contentSha256").asString()).isEqualTo(enhancedSha);
        JsonNode derivedProvenance = derived.path("derivedLicenseProvenance");
        assertThat(derivedProvenance.path("transformOperation").asString()).isEqualTo("video.enhance");
        assertThat(derivedProvenance.path("outputSha256").asString()).isEqualTo(enhancedSha);
        assertThat(derivedProvenance.path("parents")).hasSize(1);
        JsonNode parent = derivedProvenance.path("parents").get(0);
        assertThat(parent.path("attestationId").asString())
                .isEqualTo(sourceRegistration.path("attestationId").asString());
        assertThat(parent.path("artifactId").asString()).isEqualTo(sourceId);
        assertThat(parent.path("artifactVersionId").asString()).isEqualTo(sourceVersion);
        assertThat(derivedProvenance.path("requiredAttribution").asString())
                .isEqualTo(sourceEntry.path("requiredAttribution").asString())
                .contains(expectedAttribution);
        assertThat(derivedProvenance.path("allowedProcessingPurposes").toString())
                .contains("video.enhance", "video.compare");
        assertThat(enhancedRights.path("processingAdmissionByPurpose").path("video.compare")
                .path("verdict").asString()).isEqualTo("ADMITTED");
        JsonNode referenceRights = get(port, tenant, token, "/dev/v1/rights/artifacts/" + referenceId
                + "/versions/" + referenceVersion + "/attestations", 200);
        assertThat(referenceRights.path("attestations").get(0).path("attestationId").asString())
                .isEqualTo(referenceRegistration.path("attestationId").asString());
        assertThat(referenceRights.path("processingAdmissionByPurpose").path("video.compare")
                .path("verdict").asString()).isEqualTo("ADMITTED");
        assertThat(referenceEntry.path("allowedProcessingPurposes").toString()).contains("video.compare");

        JsonNode replayedEnhancement = post(port, tenant, token, "/dev/v1/video/enhancements", enhanceRequest, 200);
        assertThat(replayedEnhancement.path("replayed").asBoolean()).isTrue();
        assertThat(replayedEnhancement.path("outputId").asString()).isEqualTo(enhancedId);
        assertThat(countArtifacts(tenant, principal, "video/mp4", schema)).isEqualTo(videosBeforeEnhance + 1);

        Map<String, Object> comparisonRequest = licensedBbbComparisonRequest("j08-bbb-compare-" + run,
                referenceId, referenceVersion, sourceId, sourceVersion, enhancedId, enhancedVersion);
        int reportsBeforeCompare = countArtifacts(tenant, principal, "application/json", schema);
        JsonNode compared = post(port, tenant, token, "/dev/v1/video/comparisons", comparisonRequest, 201);
        String comparisonId = compared.path("outputId").asString();
        String comparisonVersion = compared.path("artifact").path("artifactVersionId").asString();
        String comparisonSha = compared.path("artifact").path("sha256").asString();
        assertThat(compared.path("admission").path("scope").asString()).isEqualTo("PROCESSING");
        assertThat(compared.path("admission").path("verdict").asString()).isEqualTo("ADMITTED");
        StoredArtifact comparisonRow = storedArtifact(POSTGRES, tenant, principal, comparisonId, schema);
        assertThat(comparisonRow.versionId()).isEqualTo(comparisonVersion);
        assertThat(comparisonRow.contentType()).isEqualTo("application/json");
        byte[] comparisonBytes = s3Bytes(LOCALSTACK, bucket, comparisonRow);
        assertThat(sha256(comparisonBytes)).isEqualTo(comparisonSha).isEqualTo(comparisonRow.sha256());
        assertThat(exactContent(port, tenant, token, comparisonId, comparisonVersion, comparisonSha))
                .isEqualTo(comparisonBytes);
        JsonNode report = JSON.readTree(comparisonBytes);
        assertThat(report.path("schema").asString()).isEqualTo("media.dev.video-comparison.v1");
        assertThat(report.path("claims").path("quality").asString()).isEqualTo("MEASURED_LUMA_ONLY");
        assertThat(report.path("reference").path("artifactId").asString()).isEqualTo(referenceId);
        assertThat(report.path("reference").path("artifactVersionId").asString()).isEqualTo(referenceVersion);
        assertThat(report.path("subjects")).hasSize(2);
        JsonNode degraded = report.path("subjects").get(0);
        JsonNode enhancedSubject = report.path("subjects").get(1);
        assertThat(degraded.path("source").path("artifactId").asString()).isEqualTo(sourceId);
        assertThat(degraded.path("source").path("artifactVersionId").asString()).isEqualTo(sourceVersion);
        assertThat(enhancedSubject.path("source").path("artifactId").asString()).isEqualTo(enhancedId);
        assertThat(enhancedSubject.path("source").path("artifactVersionId").asString()).isEqualTo(enhancedVersion);
        for (JsonNode subject : List.of(degraded, enhancedSubject)) {
            JsonNode againstReference = subject.path("againstReference");
            assertThat(againstReference.path("fullyAligned").asBoolean()).isTrue();
            assertThat(subject.path("frames")).hasSize(48);
            assertThat(againstReference.path("meanPsnrY").isNumber()).isTrue();
            assertThat(againstReference.path("meanSsimY").isNumber()).isTrue();
            assertThat(Double.isFinite(againstReference.path("meanPsnrY").asDouble())).isTrue();
            assertThat(Double.isFinite(againstReference.path("meanSsimY").asDouble())).isTrue();
        }
        assertThat(degraded.path("frames").get(0).path("pts").asLong()).isEqualTo(sourceProbe.pts().get(0));
        assertThat(enhancedSubject.path("frames").get(0).path("pts").asLong()).isEqualTo(enhancedProbe.pts().get(0));
        JsonNode delta = report.path("comparisons").get(0);
        assertThat(delta.path("comparedFrames").asInt()).isEqualTo(48);
        assertThat(delta.path("verdict").asString()).isIn("IMPROVED", "REGRESSED", "MIXED");

        Path sourceFile = work.resolve("j08-bbb-degraded.mp4");
        Path referenceFile = work.resolve("j08-bbb-reference.mkv");
        Files.write(sourceFile, sourceBytes);
        Files.write(referenceFile, referenceBytes);
        double independentDegradedPsnr = VideoEnhancementFixture.ffmpegPsnrYForQualityOptimization(
                ffmpeg, ffprobe, sourceFile, referenceFile);
        double independentEnhancedPsnr = VideoEnhancementFixture.ffmpegPsnrYForQualityOptimization(
                ffmpeg, ffprobe, enhancedFile, referenceFile);
        double independentDegradedSsim = VideoEnhancementFixture.ffmpegSsimYForQualityOptimization(
                ffmpeg, ffprobe, sourceFile, referenceFile);
        double independentEnhancedSsim = VideoEnhancementFixture.ffmpegSsimYForQualityOptimization(
                ffmpeg, ffprobe, enhancedFile, referenceFile);
        System.out.println("J08-BBB-METRICS degraded(meanPsnrY="
                + degraded.path("againstReference").path("meanPsnrY").asDouble() + ", meanSsimY="
                + degraded.path("againstReference").path("meanSsimY").asDouble() + "; ffmpegPsnrY="
                + independentDegradedPsnr + ", ffmpegSsimY=" + independentDegradedSsim + ") enhanced(meanPsnrY="
                + enhancedSubject.path("againstReference").path("meanPsnrY").asDouble() + ", meanSsimY="
                + enhancedSubject.path("againstReference").path("meanSsimY").asDouble() + "; ffmpegPsnrY="
                + independentEnhancedPsnr + ", ffmpegSsimY=" + independentEnhancedSsim + ") verdict="
                + delta.path("verdict").asString());
        assertThat(degraded.path("againstReference").path("meanPsnrY").asDouble())
                .isCloseTo(independentDegradedPsnr, offset(0.25));
        assertThat(enhancedSubject.path("againstReference").path("meanPsnrY").asDouble())
                .isCloseTo(independentEnhancedPsnr, offset(0.25));
        assertThat(degraded.path("againstReference").path("meanSsimY").asDouble())
                .isCloseTo(independentDegradedSsim, offset(0.02));
        assertThat(enhancedSubject.path("againstReference").path("meanSsimY").asDouble())
                .isCloseTo(independentEnhancedSsim, offset(0.02));

        JsonNode comparisonReadback = get(port, tenant, token, "/dev/v1/video/comparisons/" + comparisonId, 200);
        assertThat(comparisonReadback.path("outputId").asString()).isEqualTo(comparisonId);
        assertThat(comparisonReadback.path("artifact").path("artifactVersionId").asString()).isEqualTo(comparisonVersion);
        assertThat(comparisonReadback.path("artifact").path("sha256").asString()).isEqualTo(comparisonSha);
        assertThat(comparisonReadback.path("lineage").path("resultSha256").asString()).isEqualTo(comparisonSha);
        JsonNode replayedComparison = post(port, tenant, token, "/dev/v1/video/comparisons", comparisonRequest, 200);
        assertThat(replayedComparison.path("replayed").asBoolean()).isTrue();
        assertThat(replayedComparison.path("outputId").asString()).isEqualTo(comparisonId);
        assertThat(countArtifacts(tenant, principal, "application/json", schema)).isEqualTo(reportsBeforeCompare + 1);
        System.out.println("J08-BBB-RESTORATION elapsedMs=" + enhancementMillis + " sourceSha=" + sourceSha
                + " enhancedSha=" + enhancedSha + " comparisonSha=" + comparisonSha
                + " degradedLumaPsnr=" + independentDegradedPsnr + " enhancedLumaPsnr=" + independentEnhancedPsnr
                + " degradedLumaSsim=" + independentDegradedSsim + " enhancedLumaSsim=" + independentEnhancedSsim
                + " measuredVerdict=" + delta.path("verdict").asString());
        return new J08RestorationResult(enhanceRequest, enhancedId, enhancedVersion, enhancedSha,
                comparisonRequest, comparisonId, comparisonVersion, comparisonSha);
    }

    /**
     * Exercises J-08 recovery only with the exact catalog-registered source/reference pair. The foreign-principal
     * exact-version case remains covered by MediaDevVideoHttpTest, whose isolated rights fixture can represent a
     * second principal without minting a synthetic OIDC identity in this licensed integration journey.
     */
    private void exerciseLicensedJ08Faults(int port, String tenant, String principal, String bucket,
            String ownerToken, String registrarToken, Process launcher, String run, String schema,
            String sourceId, String sourceVersion, String referenceId, String referenceVersion,
            JsonNode sourceRegistration, JsonNode referenceRegistration, JsonNode sourceEntry, JsonNode referenceEntry,
            J08RestorationResult restoration) throws Exception {
        int videosAfterPositive = countArtifacts(tenant, principal, "video/mp4", schema);
        int reportsAfterPositive = countArtifacts(tenant, principal, "application/json", schema);

        JsonNode sourceRightsAfterRestart = get(port, tenant, ownerToken,
                "/dev/v1/rights/artifacts/" + sourceId + "/versions/" + sourceVersion + "/attestations", 200);
        JsonNode referenceRightsAfterRestart = get(port, tenant, ownerToken,
                "/dev/v1/rights/artifacts/" + referenceId + "/versions/" + referenceVersion + "/attestations", 200);
        assertThat(sourceRightsAfterRestart.path("attestations")).hasSize(1);
        assertThat(sourceRightsAfterRestart.path("attestations").get(0).path("origin").asString())
                .isEqualTo("VERIFIED_LICENSE");
        assertThat(sourceRightsAfterRestart.path("attestations").get(0).path("attestationId").asString())
                .isEqualTo(sourceRegistration.path("attestationId").asString());
        assertPreparationManifestReadback(sourceRightsAfterRestart, sourceEntry);
        assertThat(sourceRightsAfterRestart.path("processingAdmissionByPurpose").path("video.enhance")
                .path("verdict").asString()).isEqualTo("ADMITTED");
        assertThat(referenceRightsAfterRestart.path("attestations")).hasSize(1);
        assertThat(referenceRightsAfterRestart.path("attestations").get(0).path("origin").asString())
                .isEqualTo("VERIFIED_LICENSE");
        assertThat(referenceRightsAfterRestart.path("attestations").get(0).path("attestationId").asString())
                .isEqualTo(referenceRegistration.path("attestationId").asString());
        assertPreparationManifestReadback(referenceRightsAfterRestart, referenceEntry);
        assertThat(referenceRightsAfterRestart.path("processingAdmissionByPurpose").path("video.compare")
                .path("verdict").asString()).isEqualTo("ADMITTED");

        JsonNode sourceRegistrationReplay = post(port, tenant, registrarToken, LICENSE_REGISTRATIONS,
                Map.of("catalogEntryId", "blender-big-buck-bunny-j08-restoration-source",
                        "artifactId", sourceId, "artifactVersionId", sourceVersion), 200);
        assertThat(sourceRegistrationReplay.path("replayed").asBoolean()).isTrue();
        assertThat(sourceRegistrationReplay.path("attestationId").asString())
                .isEqualTo(sourceRegistration.path("attestationId").asString());
        JsonNode referenceRegistrationReplay = post(port, tenant, registrarToken, LICENSE_REGISTRATIONS,
                Map.of("catalogEntryId", "blender-big-buck-bunny-j19-reference",
                        "artifactId", referenceId, "artifactVersionId", referenceVersion), 200);
        assertThat(referenceRegistrationReplay.path("replayed").asBoolean()).isTrue();
        assertThat(referenceRegistrationReplay.path("attestationId").asString())
                .isEqualTo(referenceRegistration.path("attestationId").asString());

        JsonNode enhancedRightsAfterRestart = get(port, tenant, ownerToken,
                "/dev/v1/rights/artifacts/" + restoration.enhancedId() + "/versions/"
                        + restoration.enhancedVersion() + "/attestations", 200);
        assertDerivedLicense(enhancedRightsAfterRestart, restoration.enhancedSha(), sourceRegistration,
                sourceId, sourceVersion, "video.enhance");
        StoredArtifact enhancedRowAfterRestart = storedArtifact(
                POSTGRES, tenant, principal, restoration.enhancedId(), schema);
        assertThat(enhancedRowAfterRestart.versionId()).isEqualTo(restoration.enhancedVersion());
        assertThat(enhancedRowAfterRestart.sha256()).isEqualTo(restoration.enhancedSha());
        byte[] enhancedBytesAfterRestart = s3Bytes(LOCALSTACK, bucket, enhancedRowAfterRestart);
        assertThat(sha256(enhancedBytesAfterRestart)).isEqualTo(restoration.enhancedSha());
        assertThat(exactContent(port, tenant, ownerToken, restoration.enhancedId(), restoration.enhancedVersion(),
                restoration.enhancedSha())).isEqualTo(enhancedBytesAfterRestart);
        StoredArtifact comparisonRowAfterRestart = storedArtifact(
                POSTGRES, tenant, principal, restoration.comparisonId(), schema);
        assertThat(comparisonRowAfterRestart.versionId()).isEqualTo(restoration.comparisonVersion());
        assertThat(comparisonRowAfterRestart.sha256()).isEqualTo(restoration.comparisonSha());
        byte[] comparisonBytesAfterRestart = s3Bytes(LOCALSTACK, bucket, comparisonRowAfterRestart);
        assertThat(sha256(comparisonBytesAfterRestart)).isEqualTo(restoration.comparisonSha());
        assertThat(exactContent(port, tenant, ownerToken, restoration.comparisonId(),
                restoration.comparisonVersion(), restoration.comparisonSha())).isEqualTo(comparisonBytesAfterRestart);
        JsonNode enhancementReplay = post(port, tenant, ownerToken, "/dev/v1/video/enhancements",
                restoration.enhancementRequest(), 200);
        assertThat(enhancementReplay.path("replayed").asBoolean()).isTrue();
        assertThat(enhancementReplay.path("outputId").asString()).isEqualTo(restoration.enhancedId());
        assertThat(enhancementReplay.path("artifact").path("artifactVersionId").asString())
                .isEqualTo(restoration.enhancedVersion());
        assertThat(enhancementReplay.path("artifact").path("sha256").asString())
                .isEqualTo(restoration.enhancedSha());
        JsonNode comparisonReplay = post(port, tenant, ownerToken, "/dev/v1/video/comparisons",
                restoration.comparisonRequest(), 200);
        assertThat(comparisonReplay.path("replayed").asBoolean()).isTrue();
        assertThat(comparisonReplay.path("outputId").asString()).isEqualTo(restoration.comparisonId());
        assertThat(comparisonReplay.path("artifact").path("artifactVersionId").asString())
                .isEqualTo(restoration.comparisonVersion());
        assertThat(comparisonReplay.path("artifact").path("sha256").asString())
                .isEqualTo(restoration.comparisonSha());
        assertThat(countArtifacts(tenant, principal, "video/mp4", schema)).isEqualTo(videosAfterPositive);
        assertThat(countArtifacts(tenant, principal, "application/json", schema)).isEqualTo(reportsAfterPositive);

        Map<String, Object> killRequest = new LinkedHashMap<>(
                licensedBbbEnhancementRequest("j08-killed-ffmpeg-" + run, sourceId, sourceVersion));
        killRequest.put("operations", List.of(Map.of("type", "denoise", "method", "nlmeans", "strength", 6.0)));
        CompletableFuture<HttpResponse<String>> killedEnhancement = CompletableFuture.supplyAsync(() -> {
            try {
                return send(port, tenant, ownerToken, "POST", "/dev/v1/video/enhancements",
                        JSON.writeValueAsString(killRequest));
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
        ProcessHandle killedEncoder = awaitEncoder(launcher);
        assertThat(killedEncoder).as("licensed J-08 FFmpeg encoder is running before SIGKILL").isNotNull();
        killedEncoder.destroyForcibly();
        HttpResponse<String> unknown = killedEnhancement.get(2, TimeUnit.MINUTES);
        assertThat(unknown.statusCode()).as(unknown.body()).isEqualTo(503);
        assertThat(unknown.body()).contains("VIDEO_OUTCOME_UNKNOWN").contains("\"outcome\":\"UNKNOWN\"");
        assertThat(killedEncoder.isAlive()).as("SIGKILLed J-08 FFmpeg child exited before retry").isFalse();
        assertThat(countArtifacts(tenant, principal, "video/mp4", schema))
                .as("a killed authorized encode registered no output")
                .isEqualTo(videosAfterPositive);
        assertThat(countArtifacts(tenant, principal, "application/json", schema))
                .as("a killed authorized encode registered no comparison report")
                .isEqualTo(reportsAfterPositive);

        JsonNode killRetry = post(port, tenant, ownerToken, "/dev/v1/video/enhancements", killRequest, 201);
        assertThat(killRetry.path("replayed").asBoolean()).isFalse();
        String killOutputId = killRetry.path("outputId").asString();
        String killOutputVersion = killRetry.path("artifact").path("artifactVersionId").asString();
        String killOutputSha = killRetry.path("artifact").path("sha256").asString();
        assertThat(killRetry.path("lineage").path("source").path("artifactVersionId").asString())
                .isEqualTo(sourceVersion);
        JsonNode killOutputRights = get(port, tenant, ownerToken,
                "/dev/v1/rights/artifacts/" + killOutputId + "/versions/" + killOutputVersion + "/attestations", 200);
        assertDerivedLicense(killOutputRights, killOutputSha, sourceRegistration,
                sourceId, sourceVersion, "video.enhance");
        assertThat(countArtifacts(tenant, principal, "video/mp4", schema)).isEqualTo(videosAfterPositive + 1);
        JsonNode killReplay = post(port, tenant, ownerToken, "/dev/v1/video/enhancements", killRequest, 200);
        assertThat(killReplay.path("replayed").asBoolean()).isTrue();
        assertThat(killReplay.path("outputId").asString()).isEqualTo(killOutputId);
        assertThat(killReplay.path("artifact").path("artifactVersionId").asString()).isEqualTo(killOutputVersion);
        assertThat(killReplay.path("artifact").path("sha256").asString()).isEqualTo(killOutputSha);
        assertThat(countArtifacts(tenant, principal, "video/mp4", schema)).isEqualTo(videosAfterPositive + 1);

        String sourceAttestationId = sourceRegistration.path("attestationId").asString();
        JsonNode revoked = post(port, tenant, registrarToken,
                LICENSE_REGISTRATIONS + "/" + sourceAttestationId + "/revoke",
                Map.of("reason", "Integration test verifies a revoked local source grant denies new processing"), 200);
        assertThat(revoked.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
        assertThat(revoked.path("status").asString()).isEqualTo("REVOKED");
        JsonNode revokedSourceRights = get(port, tenant, ownerToken,
                "/dev/v1/rights/artifacts/" + sourceId + "/versions/" + sourceVersion + "/attestations", 200);
        assertThat(revokedSourceRights.path("attestations").get(0).path("status").asString())
                .isEqualTo("REVOKED");
        assertThat(revokedSourceRights.path("processingAdmissionByPurpose").path("video.enhance")
                .path("verdict").asString()).isEqualTo("REVOKED");
        int videosBeforeRevokedAttempt = countArtifacts(tenant, principal, "video/mp4", schema);
        Map<String, Object> revokedSourceRequest = licensedBbbEnhancementRequest(
                "j08-revoked-source-" + run, sourceId, sourceVersion);
        HttpResponse<String> revokedAttempt = send(port, tenant, ownerToken, "POST", "/dev/v1/video/enhancements",
                JSON.writeValueAsString(revokedSourceRequest));
        assertThat(revokedAttempt.statusCode()).as(revokedAttempt.body()).isEqualTo(403);
        assertThat(JSON.readTree(revokedAttempt.body()).path("error").path("code").asString())
                .isEqualTo("RIGHTS_REVOKED");
        assertThat(countArtifacts(tenant, principal, "video/mp4", schema))
                .as("revoking the exact registered source grant blocks new enhancement output")
                .isEqualTo(videosBeforeRevokedAttempt);

        HttpResponse<String> revokedEnhancementReplay = send(port, tenant, ownerToken, "POST",
                "/dev/v1/video/enhancements", JSON.writeValueAsString(restoration.enhancementRequest()));
        assertThat(revokedEnhancementReplay.statusCode()).as(revokedEnhancementReplay.body()).isEqualTo(403);
        assertThat(revokedEnhancementReplay.body()).contains("RIGHTS_REVOKED");
        HttpResponse<String> revokedComparisonReplay = send(port, tenant, ownerToken, "POST",
                "/dev/v1/video/comparisons", JSON.writeValueAsString(restoration.comparisonRequest()));
        assertThat(revokedComparisonReplay.statusCode()).as(revokedComparisonReplay.body()).isEqualTo(403);
        assertThat(revokedComparisonReplay.body()).contains("RIGHTS_REVOKED");
        assertThat(countArtifacts(tenant, principal, "video/mp4", schema))
                .as("revoked rights block enhancement replay without duplicate outputs")
                .isEqualTo(videosBeforeRevokedAttempt);
        assertThat(countArtifacts(tenant, principal, "application/json", schema)).isEqualTo(reportsAfterPositive);
    }

    private static void assertDerivedLicense(JsonNode rights, String outputSha, JsonNode sourceRegistration,
            String sourceId, String sourceVersion, String transformOperation) {
        assertThat(rights.path("attestations")).hasSize(1);
        JsonNode derived = rights.path("attestations").get(0);
        assertThat(derived.path("origin").asString()).isEqualTo("DERIVED_LICENSE");
        assertThat(derived.path("contentSha256").asString()).isEqualTo(outputSha);
        JsonNode provenance = derived.path("derivedLicenseProvenance");
        assertThat(provenance.path("transformOperation").asString()).isEqualTo(transformOperation);
        assertThat(provenance.path("outputSha256").asString()).isEqualTo(outputSha);
        assertThat(provenance.path("parents")).hasSize(1);
        JsonNode parent = provenance.path("parents").get(0);
        assertThat(parent.path("attestationId").asString())
                .isEqualTo(sourceRegistration.path("attestationId").asString());
        assertThat(parent.path("artifactId").asString()).isEqualTo(sourceId);
        assertThat(parent.path("artifactVersionId").asString()).isEqualTo(sourceVersion);
    }

    private static Map<String, Object> licensedBbbEnhancementRequest(String requestId, String sourceId,
            String sourceVersion) {
        return Map.of("requestId", requestId, "artifactId", sourceId, "artifactVersionId", sourceVersion,
                "operations", List.of(Map.of("type", "denoise", "method", "hqdn3d", "strength", 4.0),
                        Map.of("type", "deblock", "strength", 0.12),
                        Map.of("type", "sharpen", "amount", 0.3),
                        Map.of("type", "colourCorrection", "brightness", -0.06, "contrast", 1.15,
                                "saturation", 1.6, "gamma", 1.0)),
                "encoder", Map.of("crf", 18));
    }

    private static Map<String, Object> licensedBbbComparisonRequest(String requestId, String referenceId,
            String referenceVersion, String sourceId, String sourceVersion, String enhancedId, String enhancedVersion) {
        return Map.of("requestId", requestId,
                "reference", Map.of("artifactId", referenceId, "artifactVersionId", referenceVersion),
                "subjects", List.of(Map.of("label", "degraded", "artifactId", sourceId,
                                "artifactVersionId", sourceVersion),
                        Map.of("label", "enhanced", "artifactId", enhancedId,
                                "artifactVersionId", enhancedVersion)));
    }

    private static void assertBigBuckBunnyCatalogEntry(JsonNode entry, String preparedSha,
            Set<String> frameShas, String expectedAttribution, String sourceSequenceUrl,
            String checksumManifestSha, String attributionSha, Set<String> allowedPurposes) {
        assertThat(entry.path("scope").asString()).isEqualTo("PROCESSING");
        assertThat(entry.path("preparedArtifactSha256").asString()).isEqualTo(preparedSha);
        assertThat(entry.path("sourceUrl").asString()).isEqualTo(sourceSequenceUrl);
        assertThat(entry.path("upstreamAssetSha256").asString()).isEqualTo(checksumManifestSha);
        assertThat(entry.path("verificationEvidenceSha256").asString()).isEqualTo(attributionSha);
        assertThat(entry.path("licenseId").asString()).isEqualTo("CC-BY-3.0");
        assertThat(entry.path("licenseVersion").asString()).isEqualTo("3.0 Unported");
        assertThat(entry.path("sourceOwner").asString()).contains("Blender Foundation");
        assertThat(entry.path("publisher").asString()).isEqualTo("Xiph.org");
        Set<String> catalogPurposes = new LinkedHashSet<>();
        for (JsonNode purpose : entry.path("allowedProcessingPurposes")) catalogPurposes.add(purpose.asString());
        assertThat(catalogPurposes).containsExactlyInAnyOrderElementsOf(allowedPurposes);
        assertThat(entry.path("requiredAttribution").asString()).contains(expectedAttribution,
                "https://creativecommons.org/licenses/by/3.0/legalcode", "02401", "02448", "FFV1", "H.264");
        Set<String> catalogFrameShas = new LinkedHashSet<>();
        for (JsonNode sha : entry.path("upstreamFileSha256s")) catalogFrameShas.add(sha.asString());
        assertThat(catalogFrameShas).as("the catalog binds the exact 48 upstream PNG hashes")
                .containsExactlyInAnyOrderElementsOf(frameShas);
    }

    private static void assertBigBuckBunnyRegistration(JsonNode registration, JsonNode catalogEntry,
                                                        String artifactId, String version, String preparedSha,
                                                        Set<String> frameShas, String expectedAttribution,
                                                        boolean replayed) {
        assertThat(registration.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
        assertThat(registration.path("replayed").asBoolean()).isEqualTo(replayed);
        assertThat(registration.path("artifactId").asString()).isEqualTo(artifactId);
        assertThat(registration.path("artifactVersionId").asString()).isEqualTo(version);
        assertThat(registration.path("contentSha256").asString()).isEqualTo(preparedSha);
        assertThat(registration.path("scopes").toString()).contains("PROCESSING");
        assertThat(registration.path("status").asString()).isEqualTo("NOT_REQUIRED_TO_CONFIRM");
        assertThat(registration.path("confirmation").isNull()).isTrue();
        assertThat(registration.path("revocation").isNull()).isTrue();
        JsonNode provenance = registration.path("licenseProvenance");
        assertThat(provenance.path("catalogEntryId").asString()).isEqualTo(catalogEntry.path("id").asString());
        assertThat(provenance.path("licenseId").asString()).isEqualTo("CC-BY-3.0");
        assertThat(provenance.path("licenseVersion").asString()).isEqualTo("3.0 Unported");
        assertThat(provenance.path("preparedArtifactSha256").asString()).isEqualTo(preparedSha);
        assertThat(provenance.path("preparationManifestRef").asString())
                .isEqualTo(catalogEntry.path("preparationManifestRef").asString());
        assertThat(provenance.path("preparationManifestSha256").asString())
                .isEqualTo(catalogEntry.path("preparationManifestSha256").asString());
        Set<String> registeredPurposes = new LinkedHashSet<>();
        for (JsonNode purpose : provenance.path("allowedProcessingPurposes")) {
            registeredPurposes.add(purpose.asString());
        }
        Set<String> catalogPurposes = new LinkedHashSet<>();
        for (JsonNode purpose : catalogEntry.path("allowedProcessingPurposes")) {
            catalogPurposes.add(purpose.asString());
        }
        assertThat(registeredPurposes).containsExactlyInAnyOrderElementsOf(catalogPurposes);
        String requiredAttribution = catalogEntry.path("requiredAttribution").asString();
        assertThat(provenance.path("requiredAttribution").asString()).isEqualTo(requiredAttribution);
        assertThat(requiredAttribution).contains(expectedAttribution,
                "https://creativecommons.org/licenses/by/3.0/legalcode", "02401", "02448", "FFV1", "H.264");
        Set<String> registeredFrameShas = new LinkedHashSet<>();
        for (JsonNode sha : provenance.path("upstreamFileSha256s")) registeredFrameShas.add(sha.asString());
        assertThat(registeredFrameShas).as("registered license provenance preserves all source frame hashes")
                .containsExactlyInAnyOrderElementsOf(frameShas);
    }

    private static JsonNode assertBigBuckBunnyAutoIngestion(JsonNode rightsPayload, JsonNode catalogEntry,
            String artifactId, String version, String preparedSha, String artifactOwnerPrincipalId,
            String workspaceId, String registrarPrincipalId, Set<String> frameShas, String expectedAttribution) {
        assertThat(rightsPayload.path("attestations")).as("upload completion auto-registers one exact license grant")
                .hasSize(1);
        JsonNode attestation = rightsPayload.path("attestations").get(0);
        assertThat(attestation.path("attestationId").asString()).isNotBlank();
        assertThat(attestation.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
        assertThat(attestation.path("attestingPrincipalId").asString()).isEqualTo(registrarPrincipalId);
        assertThat(attestation.path("attestingPrincipalId").asString()).isNotEqualTo(artifactOwnerPrincipalId);
        assertThat(attestation.path("artifactId").asString()).isEqualTo(artifactId);
        assertThat(attestation.path("artifactVersionId").asString()).isEqualTo(version);
        assertThat(attestation.path("contentSha256").asString()).isEqualTo(preparedSha);
        List<String> scopes = new ArrayList<>();
        for (JsonNode scope : attestation.path("scopes")) scopes.add(scope.asString());
        assertThat(scopes).containsExactly("PROCESSING");
        assertThat(attestation.path("status").asString()).isEqualTo("NOT_REQUIRED_TO_CONFIRM");
        assertThat(attestation.path("confirmation").isNull()).isTrue();
        assertThat(attestation.path("revocation").isNull()).isTrue();

        JsonNode provenance = attestation.path("licenseProvenance");
        assertThat(provenance.path("catalogEntryId").asString()).isEqualTo(catalogEntry.path("id").asString());
        assertThat(provenance.path("catalogVersion").asString())
                .isEqualTo(catalogEntry.path("catalogVersion").asString());
        assertThat(provenance.path("artifactOwnerPrincipalId").asString()).isEqualTo(artifactOwnerPrincipalId);
        assertThat(provenance.path("workspaceId").asString()).isEqualTo(workspaceId);
        assertThat(provenance.path("sourceOwner").asString()).isEqualTo(catalogEntry.path("sourceOwner").asString());
        assertThat(provenance.path("publisher").asString()).isEqualTo(catalogEntry.path("publisher").asString());
        assertThat(provenance.path("licenseId").asString()).isEqualTo(catalogEntry.path("licenseId").asString());
        assertThat(provenance.path("licenseVersion").asString())
                .isEqualTo(catalogEntry.path("licenseVersion").asString());
        assertThat(provenance.path("sourceUrl").asString()).isEqualTo(catalogEntry.path("sourceUrl").asString());
        assertThat(provenance.path("preparedArtifactSha256").asString()).isEqualTo(preparedSha);
        assertThat(provenance.path("verificationEvidenceRef").asString())
                .isEqualTo(catalogEntry.path("verificationEvidenceRef").asString());
        assertThat(provenance.path("verificationEvidenceSha256").asString())
                .isEqualTo(catalogEntry.path("verificationEvidenceSha256").asString());
        assertThat(provenance.path("preparationManifestRef").asString())
                .isEqualTo(catalogEntry.path("preparationManifestRef").asString());
        assertThat(provenance.path("preparationManifestSha256").asString())
                .isEqualTo(catalogEntry.path("preparationManifestSha256").asString());
        assertThat(provenance.path("requiredAttribution").asString())
                .isEqualTo(catalogEntry.path("requiredAttribution").asString())
                .contains(expectedAttribution, "https://creativecommons.org/licenses/by/3.0/legalcode",
                        "02401", "02448", "FFV1", "H.264");
        Set<String> registeredPurposes = new LinkedHashSet<>();
        for (JsonNode purpose : provenance.path("allowedProcessingPurposes")) {
            registeredPurposes.add(purpose.asString());
        }
        Set<String> catalogPurposes = new LinkedHashSet<>();
        for (JsonNode purpose : catalogEntry.path("allowedProcessingPurposes")) {
            catalogPurposes.add(purpose.asString());
        }
        assertThat(registeredPurposes).containsExactlyInAnyOrderElementsOf(catalogPurposes);
        Set<String> registeredFrameShas = new LinkedHashSet<>();
        for (JsonNode sha : provenance.path("upstreamFileSha256s")) registeredFrameShas.add(sha.asString());
        assertThat(registeredFrameShas).containsExactlyInAnyOrderElementsOf(frameShas);
        assertThat(rightsPayload.path("processingAdmissionByPurpose").path("video.optimize")
                .path("verdict").asString()).isEqualTo("ADMITTED");
        return attestation;
    }

    private static void assertJ19VideoGeometry(Path ffprobe, Path video) throws Exception {
        Process process = new ProcessBuilder(ffprobe.toString(), "-v", "error", "-count_frames",
                "-select_streams", "v:0", "-show_entries",
                "stream=width,height,avg_frame_rate,nb_read_frames", "-of", "json", video.toString()).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String error = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("ffprobe geometry completes for %s", video).isTrue();
        assertThat(process.exitValue()).as("ffprobe geometry: %s", error).isZero();
        JsonNode streams = JSON.readTree(output).path("streams");
        assertThat(streams).as("the exact J-19 asset exposes one video stream: %s", video).hasSize(1);
        JsonNode stream = streams.get(0);
        assertThat(stream.path("width").asInt()).as("J-19 video width: %s", video).isEqualTo(640);
        assertThat(stream.path("height").asInt()).as("J-19 video height: %s", video).isEqualTo(360);
        assertThat(stream.path("avg_frame_rate").asString()).as("J-19 video rate: %s", video).isEqualTo("24/1");
        assertThat(stream.path("nb_read_frames").asString()).as("J-19 decoded frame count: %s", video)
                .isEqualTo("48");
    }

    private static void assertCatalogPreparationManifest(JsonNode catalogEntry, Path manifestPath, Path repo)
            throws Exception {
        Path normalized = manifestPath.toAbsolutePath().normalize();
        assertThat(Files.isRegularFile(normalized) && !Files.isSymbolicLink(normalized)).isTrue();
        String expectedRef = "repo:" + repo.toAbsolutePath().normalize().relativize(normalized)
                .toString().replace(java.io.File.separatorChar, '/');
        assertThat(catalogEntry.path("preparationManifestRef").asString()).isEqualTo(expectedRef);
        assertThat(catalogEntry.path("preparationManifestSha256").asString())
                .isEqualTo(sha256(Files.readAllBytes(normalized)));
    }

    private static void assertPreparationManifestReadback(JsonNode rightsPayload, JsonNode catalogEntry) {
        JsonNode attestations = rightsPayload.path("attestations");
        assertThat(attestations).hasSize(1);
        JsonNode provenance = attestations.get(0).path("licenseProvenance");
        assertThat(provenance.path("preparationManifestRef").asString())
                .isEqualTo(catalogEntry.path("preparationManifestRef").asString());
        assertThat(provenance.path("preparationManifestSha256").asString())
                .isEqualTo(catalogEntry.path("preparationManifestSha256").asString());
    }

    private static void assertBigBuckBunnyOptimizerRightsProvenance(JsonNode report,
            StoredArtifact source, StoredArtifact reference, JsonNode sourceEntry, JsonNode referenceEntry,
            JsonNode sourceRegistration, JsonNode referenceRegistration, Set<String> frameShas,
            String expectedAttribution) {
        JsonNode rights = report.path("inputRightsProvenance");
        assertThat(rights.path("schema").asString())
                .isEqualTo("media.dev.quality-input-rights-provenance.v1");
        assertThat(rights.path("tenantId").asString()).isEqualTo("media-local");
        assertThat(rights.path("scope").asString()).isEqualTo("PROCESSING");
        assertThat(rights.path("purpose").asString()).isEqualTo("video.optimize");
        assertThat(rights.path("derivedOutputRights").asString()).isEqualTo("NOT_INHERITED");
        assertBigBuckBunnyInputEvidence(rights.path("source"), source, sourceEntry, sourceRegistration,
                frameShas, expectedAttribution);
        assertBigBuckBunnyInputEvidence(rights.path("reference"), reference, referenceEntry,
                referenceRegistration, frameShas, expectedAttribution);
    }

    private static void assertDerivedCandidateRights(int port, String tenant, String ownerToken,
            String candidateId, String candidateVersion, String candidateSha,
            String sourceId, String sourceVersion, String sourceSha, JsonNode sourceRegistration,
            String measurementOnlyReferenceId, String measurementOnlyReferenceVersion,
            String expectedAttribution) throws Exception {
        JsonNode rights = get(port, tenant, ownerToken, "/dev/v1/rights/artifacts/" + candidateId
                + "/versions/" + candidateVersion + "/attestations", 200);
        assertThat(rights.path("attestations")).hasSize(1);
        JsonNode derived = rights.path("attestations").get(0);
        assertThat(derived.path("origin").asString()).isEqualTo("DERIVED_LICENSE");
        assertThat(derived.path("contentSha256").asString()).isEqualTo(candidateSha);
        JsonNode provenance = derived.path("derivedLicenseProvenance");
        assertThat(provenance.path("outputSha256").asString()).isEqualTo(candidateSha);
        assertThat(provenance.path("parents")).hasSize(1);
        JsonNode parent = provenance.path("parents").get(0);
        assertThat(parent.path("attestationId").asString())
                .isEqualTo(sourceRegistration.path("attestationId").asString());
        assertThat(parent.path("artifactId").asString()).isEqualTo(sourceId);
        assertThat(parent.path("artifactVersionId").asString()).isEqualTo(sourceVersion);
        assertThat(parent.path("contentSha256").asString()).isEqualTo(sourceSha);
        assertThat(parent.path("artifactVersionRef").asString())
                .isEqualTo(sourceId + "@" + sourceVersion + "#sha256:" + sourceSha);
        assertThat(parent.path("artifactId").asString()).isNotEqualTo(measurementOnlyReferenceId);
        assertThat(parent.path("artifactVersionId").asString()).isNotEqualTo(measurementOnlyReferenceVersion);
        assertThat(provenance.path("transformOperation").asString()).isEqualTo("video.optimize");
        assertThat(provenance.path("engine").asString()).isEqualTo("ffmpeg/libx264");
        assertThat(provenance.path("engineVersion").asString()).isNotBlank();
        assertThat(provenance.path("parametersJson").asString()).contains("measurementOnlyReference", "video.optimize");
        String parametersSha = sha256(provenance.path("parametersJson").asString().getBytes(StandardCharsets.UTF_8));
        assertThat(provenance.path("provenanceSha256").asString()).isEqualTo(parametersSha);
        assertThat(provenance.path("provenanceRef").asString()).isEqualTo("sha256:" + parametersSha);
        assertThat(provenance.path("requiredAttribution").asString())
                .contains(expectedAttribution, "02401", "02448", "FFV1", "H.264");
        assertThat(provenance.path("allowedProcessingPurposes").toString()).contains("video.optimize");
        assertThat(rights.path("processingAdmissionByPurpose").path("video.optimize").path("verdict").asString())
                .isEqualTo("ADMITTED");
    }

    private static void assertDerivedOfDerivedCandidateRights(int port, String tenant, String ownerToken,
            String candidateId, String candidateVersion, String candidateSha,
            String sourceId, String sourceVersion, String sourceSha, JsonNode rootSourceRegistration,
            String measurementOnlyReferenceId, String measurementOnlyReferenceVersion,
            String expectedAttribution) throws Exception {
        JsonNode sourceRights = get(port, tenant, ownerToken, "/dev/v1/rights/artifacts/" + sourceId
                + "/versions/" + sourceVersion + "/attestations", 200);
        assertThat(sourceRights.path("attestations")).hasSize(1);
        JsonNode sourceDerived = sourceRights.path("attestations").get(0);
        assertThat(sourceDerived.path("origin").asString()).isEqualTo("DERIVED_LICENSE");
        assertThat(sourceDerived.path("contentSha256").asString()).isEqualTo(sourceSha);
        JsonNode sourceProvenance = sourceDerived.path("derivedLicenseProvenance");
        assertThat(sourceProvenance.path("parents")).hasSize(1);
        assertThat(sourceProvenance.path("parents").get(0).path("attestationId").asString())
                .isEqualTo(rootSourceRegistration.path("attestationId").asString());

        JsonNode rights = get(port, tenant, ownerToken, "/dev/v1/rights/artifacts/" + candidateId
                + "/versions/" + candidateVersion + "/attestations", 200);
        assertThat(rights.path("attestations")).hasSize(1);
        JsonNode derived = rights.path("attestations").get(0);
        assertThat(derived.path("origin").asString()).isEqualTo("DERIVED_LICENSE");
        assertThat(derived.path("contentSha256").asString()).isEqualTo(candidateSha);
        JsonNode provenance = derived.path("derivedLicenseProvenance");
        assertThat(provenance.path("outputSha256").asString()).isEqualTo(candidateSha);
        assertThat(provenance.path("parents")).hasSize(1);
        JsonNode parent = provenance.path("parents").get(0);
        assertThat(parent.path("attestationId").asString())
                .isEqualTo(sourceDerived.path("attestationId").asString());
        assertThat(parent.path("artifactId").asString()).isEqualTo(sourceId);
        assertThat(parent.path("artifactVersionId").asString()).isEqualTo(sourceVersion);
        assertThat(parent.path("contentSha256").asString()).isEqualTo(sourceSha);
        assertThat(parent.path("artifactVersionRef").asString())
                .isEqualTo(sourceId + "@" + sourceVersion + "#sha256:" + sourceSha);
        assertThat(parent.path("licenseProvenance").isNull())
                .as("a derived parent is represented by its exact derived record, not relabeled as a direct license")
                .isTrue();
        assertThat(parent.path("artifactId").asString()).isNotEqualTo(measurementOnlyReferenceId);
        assertThat(parent.path("artifactVersionId").asString()).isNotEqualTo(measurementOnlyReferenceVersion);
        assertThat(provenance.path("transformOperation").asString()).isEqualTo("video.optimize");
        assertThat(provenance.path("requiredAttribution").asString())
                .contains(expectedAttribution, "02401", "02448", "FFV1", "H.264");
        assertThat(provenance.path("allowedProcessingPurposes").toString()).contains("video.optimize");
        assertThat(provenance.path("requiredAttribution").asString())
                .isEqualTo(sourceProvenance.path("requiredAttribution").asString());
        assertThat(provenance.path("allowedProcessingPurposes"))
                .isEqualTo(sourceProvenance.path("allowedProcessingPurposes"));
        JsonNode transformParameters = JSON.readTree(provenance.path("parametersJson").asString());
        JsonNode sourceParentBinding = transformParameters.path("sourceRightsParents").get(0);
        assertThat(sourceParentBinding.path("attestationId").asString())
                .isEqualTo(sourceDerived.path("attestationId").asString());
        assertThat(sourceParentBinding.path("origin").asString()).isEqualTo("DERIVED_LICENSE");
        assertThat(sourceParentBinding.path("artifactVersionRef").asString())
                .isEqualTo(sourceId + "@" + sourceVersion + "#sha256:" + sourceSha);
        assertThat(sourceParentBinding.path("parentProvenanceSha256").asString()).isNotBlank();
        assertThat(rights.path("processingAdmissionByPurpose").path("video.optimize").path("verdict").asString())
                .isEqualTo("ADMITTED");
    }

    private static void assertBigBuckBunnyInputEvidence(JsonNode input, StoredArtifact artifact,
            JsonNode catalogEntry, JsonNode registration, Set<String> frameShas, String expectedAttribution) {
        JsonNode ref = input.path("artifactVersionRef");
        assertThat(ref.path("artifactId").asString()).isEqualTo(registration.path("artifactId").asString());
        assertThat(ref.path("artifactVersionId").asString())
                .isEqualTo(registration.path("artifactVersionId").asString());
        assertThat(ref.path("sha256").asString()).isEqualTo(registration.path("contentSha256").asString());
        assertThat(ref.path("artifactVersionId").asString()).isEqualTo(artifact.versionId());
        assertThat(ref.path("sha256").asString()).isEqualTo(artifact.sha256());
        assertThat(input.path("scope").asString()).isEqualTo("PROCESSING");
        assertThat(input.path("purpose").asString()).isEqualTo("video.optimize");
        assertThat(input.path("admittingAttestationIds").toString())
                .contains(registration.path("attestationId").asString());
        JsonNode evidenceRows = input.path("verifiedLicenseProvenance");
        assertThat(evidenceRows).hasSize(1);
        JsonNode evidence = evidenceRows.get(0);
        assertThat(evidence.path("catalogEntryId").asString()).isEqualTo(catalogEntry.path("id").asString());
        assertThat(evidence.path("catalogVersion").asString())
                .isEqualTo(catalogEntry.path("catalogVersion").asString());
        assertThat(evidence.path("sourceOwner").asString()).isEqualTo(catalogEntry.path("sourceOwner").asString());
        assertThat(evidence.path("publisher").asString()).isEqualTo(catalogEntry.path("publisher").asString());
        assertThat(evidence.path("licenseId").asString()).isEqualTo("CC-BY-3.0");
        assertThat(evidence.path("licenseVersion").asString()).isEqualTo("3.0 Unported");
        assertThat(evidence.path("sourceUrl").asString()).isEqualTo(catalogEntry.path("sourceUrl").asString());
        assertThat(evidence.path("upstreamAssetSha256").asString())
                .isEqualTo(catalogEntry.path("upstreamAssetSha256").asString());
        assertThat(evidence.path("preparedArtifactSha256").asString()).isEqualTo(artifact.sha256());
        assertThat(evidence.path("verificationEvidenceRef").asString())
                .isEqualTo(catalogEntry.path("verificationEvidenceRef").asString());
        assertThat(evidence.path("verificationEvidenceSha256").asString())
                .isEqualTo(catalogEntry.path("verificationEvidenceSha256").asString());
        assertThat(evidence.path("requiredAttribution").asString())
                .isEqualTo(catalogEntry.path("requiredAttribution").asString())
                .contains(expectedAttribution, "https://creativecommons.org/licenses/by/3.0/legalcode",
                        "02401", "02448", "FFV1", "H.264");
        assertThat(evidence.path("allowedProcessingPurposes").toString()).contains("video.optimize");
        Set<String> persistedFrames = new LinkedHashSet<>();
        for (JsonNode sha : evidence.path("upstreamFileSha256s")) persistedFrames.add(sha.asString());
        assertThat(persistedFrames).containsExactlyInAnyOrderElementsOf(frameShas);
        assertThat(evidence.path("artifactOwnerPrincipalId").asString()).isNotBlank();
        assertThat(evidence.path("workspaceId").asString()).isNotBlank();
    }

    private static JsonNode qualityArtifactMetadata(PostgreSQLContainer<?> postgres, String tenant,
            String principal, String artifactId) throws Exception {
        try (var connection = java.sql.DriverManager.getConnection(
                     postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                var statement = connection.prepareStatement(
                        "SELECT metadata_json FROM media_artifacts WHERE tenant_id=? AND principal_id=? AND artifact_id=?")) {
            statement.setString(1, tenant);
            statement.setString(2, principal);
            statement.setString(3, artifactId);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).as("durable metadata for %s", artifactId).isTrue();
                JsonNode metadata = JSON.readTree(rows.getString("metadata_json"));
                assertThat(rows.next()).as("one durable metadata row for %s", artifactId).isFalse();
                return metadata;
            }
        }
    }

    private static Map<String, Object> licensedBbbOptimizationRequest(String requestId, String lineageId,
            String sourceId, String sourceVersion, String referenceId, String referenceVersion,
            J19OptimizerProfile profile) {
        return Map.of("requestId", requestId, "lineageId", lineageId,
                "artifactId", sourceId, "artifactVersionId", sourceVersion,
                "comparisonBasis", profile.comparisonBasis(),
                "reference", Map.of("artifactId", referenceId, "artifactVersionId", referenceVersion,
                        "provenanceRef", "j19-bbb-02401-02448-lossless-reference-v1"),
                "target", minBytes(profile.metric(), profile.minimumQuality()),
                "search", Map.of("crfMin", profile.crfMin(), "crfMax", profile.crfMax(),
                        "maxAttempts", profile.maxAttempts()));
    }

    /** Independently replays the runtime's exact single-threaded libx264 command for one measured attempt. */
    private static byte[] independentBbbEncode(Path ffmpeg, Path work, Path source, int crf, String comment,
                                               VideoEnhancementFixture.Probe sourceProbe) throws Exception {
        Path output = work.resolve("independent-bbb-crf-" + crf + ".mp4");
        List<String> command = new ArrayList<>(List.of(ffmpeg.toString(), "-nostdin", "-hide_banner", "-v", "error",
                "-xerror", "-i", source.toString(), "-map", "0:v:0", "-map", "0:a?", "-sn", "-dn",
                "-c:v", "libx264", "-preset", "medium", "-crf", Integer.toString(crf), "-pix_fmt", "yuv420p",
                "-threads", "1", "-fps_mode", "passthrough", "-fflags", "+bitexact", "-flags:v", "+bitexact",
                "-map_metadata", "-1", "-metadata", "comment=" + comment, "-c:a", "copy"));
        if (sourceProbe.timeBaseNum() == 1) {
            command.addAll(List.of("-video_track_timescale", Long.toString(sourceProbe.timeBaseDen())));
        }
        command.addAll(List.of("-y", output.toString()));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        byte[] outputLog = process.getInputStream().readAllBytes();
        assertThat(process.waitFor(2, TimeUnit.MINUTES)).as("independent FFmpeg encode completed").isTrue();
        assertThat(process.exitValue()).as("independent FFmpeg encode log: "
                + new String(outputLog, StandardCharsets.UTF_8)).isZero();
        return Files.readAllBytes(output);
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

    private static void createQualityMediaSchema(String mediaSchema) throws Exception {
        if (mediaSchema == null || !mediaSchema.matches("media_dev_store_j19_[a-f0-9]{32}")) {
            throw new IllegalArgumentException("Invalid Media development schema");
        }
        try (var connection = java.sql.DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA \"" + mediaSchema + "\"");
        }
    }

    private static String qualityMediaSchemaJdbcUrl(String mediaSchema) {
        if (mediaSchema == null || !mediaSchema.matches("media_dev_store_j19_[a-f0-9]{32}")) {
            throw new IllegalArgumentException("Invalid Media development schema");
        }
        String base = POSTGRES.getJdbcUrl();
        return base + (base.contains("?") ? "&" : "?") + "currentSchema=" + mediaSchema;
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
        return countArtifacts(tenant, principal, contentType, null);
    }

    private static int countArtifacts(String tenant, String principal, String contentType, String mediaSchema)
            throws Exception {
        String jdbcUrl = mediaSchema == null ? POSTGRES.getJdbcUrl() : qualityMediaSchemaJdbcUrl(mediaSchema);
        try (var connection = java.sql.DriverManager.getConnection(
                     jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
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
                throw new AssertionError("Timed out waiting for browser event " + expectedEvent
                        + "; diagnostics at " + log.toAbsolutePath().normalize(), timeout);
            }
            String state = browser.isAlive() ? "still-running" : "exit=" + browser.exitValue();
            assertThat(line).as("browser event " + expectedEvent + "; process=" + state
                    + "; diagnostics at " + log.toAbsolutePath().normalize()).isNotNull();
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
