package com.ghatana.media.integration;

import com.ghatana.media.launcher.MediaDevProjectTimelineRuntime;

import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import tools.jackson.databind.JsonNode;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.ffmpeg;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/**
 * Licensed-source integration journeys through the real Media launcher, durable PostgreSQL/S3 stores, and the
 * authenticated license-registration endpoint. The root-provisioned catalog is matched against checked-in source
 * manifests and license evidence, and every registration is pinned to an uploaded immutable version.
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevLicensedAudioJourneyIT {
    private static final String LICENSE_REGISTRATIONS = "/dev/v1/rights/license-registrations";
    private static final String RESTORATIONS = "/dev/v1/audio/restorations";
    private static final String MASTERS = "/dev/v1/masters";
    private static final String REFERENCE_SETS = "/dev/v1/reference-scenes/reference-sets";
    private static final String REFERENCE_RUNS = "/dev/v1/reference-scenes/runs";
    private static final String RESTORATION_PURPOSE = "audio.restore";
    private static final String MASTER_PURPOSE = "master.mix";
    private static final String TRANSCODE_PURPOSE = "media.deliver.transcode";
    private static final String J18_RENDER_PURPOSE = MediaSourceAuthorizationContracts.RECORDING_RENDER_PURPOSE;
    private static final String J18_ATTACH_PURPOSE = "media.project.source-asset.attach";
    private static final String REFERENCE_SET_PURPOSE = "reference-scene.set";
    private static final String REFERENCE_RUN_PURPOSE = "reference-scene.run";
    private static final String BBB_J10_ATTRIBUTION = "Big Buck Bunny frame 02401; © copyright 2008, Blender Foundation / www.bigbuckbunny.org. "
            + "Source frame from Xiph.org: https://media.xiph.org/BBB/BBB-360-png/. "
            + "Licensed under CC BY 3.0: https://creativecommons.org/licenses/by/3.0/legalcode. "
            + "Changes made: source PNG was resized and composited into deterministic authored-template scenes; "
            + "the template/version and seed are recorded in the scene-run provenance.";
    private static final String CATALOG_FILE_ENV = "MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE";
    private static final String REGISTRAR_SECRET_FILE_ENV = "MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_SECRET_FILE";
    private static final String INPUT_SECRET_FILE_ENV = "MEDIA_DEV_LICENSE_INPUT_CLIENT_SECRET_FILE";
    private static final String PRODUCT_CATALOG_FILE_ENV = "MEDIA_LICENSE_SOURCE_CATALOG_FILE";
    private static final String PRODUCT_EVIDENCE_ROOT_ENV = "MEDIA_LICENSE_EVIDENCE_ROOT";
    private static final String PRODUCT_REGISTRAR_SUBJECT_ENV = "MEDIA_LICENSE_REGISTRAR_SUBJECT";
    private static final String PRODUCT_REGISTRAR_CLIENT_ID_ENV = "MEDIA_LICENSE_REGISTRAR_CLIENT_ID";
    private static final String PRODUCT_REGISTRAR_TOKEN_URL_ENV = "MEDIA_LICENSE_REGISTRAR_TOKEN_URL";
    private static final String PRODUCT_REGISTRAR_SECRET_FILE_ENV = "MEDIA_LICENSE_REGISTRAR_CLIENT_SECRET_FILE";

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    private record LicensedInput(String catalogEntryId, String catalogVersion, String purpose,
                                 String pack, String path, String fileName,
                                 String preparedSha256, String upstreamAssetSha256, String upstreamFileSha256,
                                 String upstreamArchiveSha256, String sourceOwner, String publisher, String sourceUrl,
                                 String licenseId, String licenseVersion, String evidenceRef,
                                 String requiredAttribution, double gainDb, String evidenceSha256, byte[] bytes) { }

    private record LicensedVersion(String catalogEntryId, String artifactId, String versionId, String sha256) { }

    private record Uploaded(LicensedInput input, String artifactId, String versionId, String sha256) { }

    private record J07Result(String requestId, Map<String, Object> request, String revokedArtifactId,
                             String revokedVersionId, String sourceArtifactId,
                             String sourceVersionId, String sourceSha256, String outputId,
                             String outputVersionId, String outputSha256, double sourceSnr,
                             double restoredSnr, int sourceClipped, int restoredClipped) { }

    private record J17Result(String requestId, Map<String, Object> request, String masterId,
                             String wavArtifactId, String wavVersionId, String wavSha256,
                             String flacArtifactId, String flacVersionId, String flacSha256,
                             String reportArtifactId, String reportVersionId, String reportSha256,
                             double reportLufs, double reportTruePeak, List<LicensedVersion> sources) { }

    private record J10Result(String referenceSetId, Uploaded source, Map<String, Object> runRequest,
                             String runId, List<LicensedVersion> scenes) { }

    @Test
    void kenneyCc0J07RestorationUsesExactLicenseRegistrationAndSurvivesRestart() throws Exception {
        runLicensedJourney(true, false, false, false);
    }

    @Test
    void kenneyCc0J17MasteringUsesExactLicenseRegistrationsAndSurvivesRestart() throws Exception {
        runLicensedJourney(false, true, false, false);
    }

    @Test
    void blenderCcByJ10ReferenceScenePreservesExactLicenseLineageAcrossRestart() throws Exception {
        runLicensedJourney(false, false, true, false);
    }

    @Test
    void j18LicensedCandidatesRegisterExactProcessingRightsAndSurviveRestart() throws Exception {
        // This verifies publisher-license registration and durable source-use pairs only. It does not attach or
        // render a J18 project and does not supply the owner-authored ov-1 or a truthful narration source.
        runLicensedJourney(false, false, false, true);
    }

    private void runLicensedJourney(boolean includeJ07, boolean includeJ17, boolean includeJ10, boolean includeJ18)
            throws Exception {
        if ((includeJ07 ? 1 : 0) + (includeJ17 ? 1 : 0) + (includeJ10 ? 1 : 0) + (includeJ18 ? 1 : 0) != 1) {
            throw new IllegalArgumentException("run exactly one licensed journey");
        }
        assumeTrue(hasLicensedTestInputs(),
                "the licensed journey selector supplies the root catalog, two Keycloak client secret paths and local OIDC trust settings");
        if (includeJ07 || includeJ17) {
            assertThat(ffmpeg()).as("MEDIA_DEV_RENDER_FFMPEG / independent FFmpeg").isNotBlank();
            assertThat(MediaDevVoiceJourneySupport.ffprobe())
                    .as("MEDIA_DEV_RENDER_FFPROBE / independent FFprobe").isNotBlank();
        }
        String run = UUID.randomUUID().toString().replace("-", "");
        String journey = includeJ07 ? "J-07" : includeJ17 ? "J-17" : includeJ10 ? "J-10" : "J-18";
        String tenant = "media-local";
        String bucket = "media-licensed-" + run.substring(0, 16);
        String schema = "media_dev_licensed_" + run;
        String authSchema = "media_auth_" + run;
        int port = MediaDevProjectTimelineRestartIT.freePort();
        Path repo = repoRoot();
        boolean productAutoIngestion = includeJ07 || includeJ17;
        Path services = Files.createTempDirectory("media-dev-licensed-audio-services-");
        Path log = Files.createTempFile("media-dev-licensed-audio-process-", ".log");
        Path devCatalogPath = requiredPath(CATALOG_FILE_ENV);
        Path productCatalogPath = productAutoIngestion ? requiredPath(PRODUCT_CATALOG_FILE_ENV) : null;
        Path catalogPath = productAutoIngestion ? productCatalogPath : devCatalogPath;
        String issuer = requiredEnvironment("MEDIA_OIDC_ISSUER");
        String jwksUri = requiredEnvironment("MEDIA_OIDC_JWKS_URI");
        String oidcAudience = requiredEnvironment("MEDIA_OIDC_AUDIENCE");
        String tenantClaim = requiredEnvironment("MEDIA_OIDC_TENANT_CLAIM");
        String permissionClaims = requiredEnvironment("MEDIA_OIDC_PERMISSION_CLAIMS");
        String registrarSubject = requiredEnvironment("MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT");
        String inputSubject = requiredEnvironment("MEDIA_DEV_LICENSE_INPUT_SUBJECT");
        String registrarTokenUrl = requiredEnvironment("MEDIA_DEV_LICENSE_REGISTRAR_TOKEN_URL");
        String inputTokenUrl = requiredEnvironment("MEDIA_DEV_LICENSE_INPUT_TOKEN_URL");
        Path registrarSecretFile = requiredPath(REGISTRAR_SECRET_FILE_ENV);
        String registrarClientId = System.getenv().getOrDefault(
                "MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_ID", "media-license-source-registrar");
        String inputClientId = System.getenv().getOrDefault(
                "MEDIA_DEV_LICENSE_INPUT_CLIENT_ID", "media-licensed-source-ingester");
        String productRegistrarSubject = productAutoIngestion
                ? requiredEnvironment(PRODUCT_REGISTRAR_SUBJECT_ENV) : null;
        String productRegistrarTokenUrl = productAutoIngestion
                ? requiredEnvironment(PRODUCT_REGISTRAR_TOKEN_URL_ENV) : null;
        Path productRegistrarSecretFile = productAutoIngestion
                ? requiredPath(PRODUCT_REGISTRAR_SECRET_FILE_ENV) : null;
        Path productEvidenceRoot = productAutoIngestion ? requiredDirectoryPath(PRODUCT_EVIDENCE_ROOT_ENV) : null;
        String productRegistrarClientId = productAutoIngestion
                ? requiredEnvironment(PRODUCT_REGISTRAR_CLIENT_ID_ENV) : null;
        Process launcher = null;
        MediaSharedAuthGatewayFixture sharedAuth = null;
        boolean passed = false;

        try {
            validateCatalogPath(catalogPath);
            validateCatalogPath(devCatalogPath);
            validateLocalTokenEndpoint(registrarTokenUrl);
            if (productAutoIngestion) {
                validateLocalTokenEndpoint(productRegistrarTokenUrl);
                assertThat(productRegistrarClientId).isEqualTo("media-license-registrar");
                assertThat(productEvidenceRoot.toAbsolutePath().normalize())
                        .isEqualTo(repo.toAbsolutePath().normalize());
            }
            try (var s3 = s3(LOCALSTACK)) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;

            String ownerToken = clientCredentialsToken(requiredPath(INPUT_SECRET_FILE_ENV), inputClientId,
                    inputTokenUrl);
            String devRegistrarToken = clientCredentialsToken(registrarSecretFile, registrarClientId,
                    registrarTokenUrl);
            String productRegistrarToken = includeJ07
                    ? clientCredentialsToken(productRegistrarSecretFile, productRegistrarClientId,
                            productRegistrarTokenUrl)
                    : null;
            String principal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, inputSubject);
            String workspaceId = MediaDevProjectTimelineRuntime.developmentWorkspaceId(tenant, principal);

            List<LicensedInput> j07Inputs = includeJ07 ? j07Inputs(repo) : List.of();
            List<LicensedInput> j17Inputs = includeJ17 ? j17Inputs(repo) : List.of();
            List<LicensedInput> j10Inputs = includeJ10 ? j10Inputs(repo) : List.of();
            List<LicensedInput> j18Inputs = includeJ18 ? j18Inputs(repo) : List.of();
            if (includeJ07) assertThat(j07Inputs).hasSize(2);
            if (includeJ17) assertThat(j17Inputs).hasSize(4);
            if (includeJ10) assertThat(j10Inputs).hasSize(1);
            if (includeJ18) assertThat(j18Inputs).hasSize(5);
            List<LicensedInput> allInputs = new ArrayList<>(j07Inputs);
            allInputs.addAll(j17Inputs);
            allInputs.addAll(j10Inputs);
            allInputs.addAll(j18Inputs);
            allInputs = bindCatalogEntries(catalogPath, allInputs);
            j07Inputs = allInputs.stream().filter(input -> input.purpose().equals(RESTORATION_PURPOSE)).toList();
            j17Inputs = allInputs.stream().filter(input -> input.purpose().equals(MASTER_PURPOSE)).toList();
            j10Inputs = allInputs.stream().filter(input -> input.purpose().equals(REFERENCE_RUN_PURPOSE)).toList();
            j18Inputs = allInputs.stream().filter(input -> input.purpose().equals(J18_RENDER_PURPOSE)).toList();
            if (includeJ18) assertJ07AndJ17CatalogScopes(catalogPath);

            createAuthSchema(authSchema);
            String authJdbcUrl = schemaJdbcUrl(authSchema);
            MediaSharedAuthGatewayFixture.migrate(authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
            Set<String> membershipScopes = Set.of(
                    "media.operation-slice.list-projects.v1",
                    "media.operation-slice.create-project.v1",
                    "media.operation-slice.begin-upload.v1",
                    "media.operation-slice.append-upload-chunk.v1",
                    "media.operation-slice.complete-upload.v1",
                    "media.operation.artifact.derive.v1",
                    "media.operation.project-timeline.read.v1",
                    "media.operation.project-timeline.write.v1");
            Instant membershipIssuedAt = Instant.now().minusSeconds(1);
            MediaSharedAuthGatewayFixture.insertMembershipRevision(authJdbcUrl,
                    POSTGRES.getUsername(), POSTGRES.getPassword(), tenant, principal, workspaceId,
                    UUID.nameUUIDFromBytes(("licensed-audio:" + journey + ":" + run)
                            .getBytes(StandardCharsets.UTF_8)).toString(),
                    1, "ACTIVE", membershipIssuedAt, membershipIssuedAt.plusSeconds(3_600), null, membershipScopes);
            sharedAuth = MediaSharedAuthGatewayFixture.start(services.resolve("shared-auth"), authJdbcUrl,
                    POSTGRES.getUsername(), POSTGRES.getPassword(), MediaDevProjectTimelineRestartIT.freePort(),
                    issuer, jwksUri, oidcAudience, "workspace-membership");
            HttpResponse<String> membership = sharedAuth.resolveMembership(ownerToken, tenant, workspaceId,
                    "media.operation.project-timeline.write.v1");
            assertThat(membership.statusCode()).as("isolated Shared Auth membership: HTTP %s", membership.statusCode())
                    .isEqualTo(200);

            Map<String, String> environment = new HashMap<>(
                    environment(POSTGRES, LOCALSTACK, bucket, port, schema));
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            environment.put("MEDIA_DEV_IDENTITY_ENABLED", "false");
            environment.remove("MEDIA_DEV_JWT_HMAC_SECRET");
            environment.put("MEDIA_OIDC_ISSUER", issuer);
            environment.put("MEDIA_OIDC_AUDIENCE", oidcAudience);
            environment.put("MEDIA_OIDC_JWKS_URI", jwksUri);
            environment.put("MEDIA_OIDC_TENANT_CLAIM", tenantClaim);
            environment.put("MEDIA_OIDC_PERMISSION_CLAIMS", permissionClaims);
            environment.put("MEDIA_OIDC_CLOCK_SKEW_SECONDS", System.getenv().getOrDefault(
                    "MEDIA_OIDC_CLOCK_SKEW_SECONDS", "30"));
            environment.put("MEDIA_OIDC_REQUIRED", "true");
            environment.put("MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT", registrarSubject);
            environment.put("MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_ID", registrarClientId);
            environment.put("MEDIA_DEV_LICENSE_REGISTRAR_TOKEN_URL", registrarTokenUrl);
            environment.put(REGISTRAR_SECRET_FILE_ENV, registrarSecretFile.toAbsolutePath().normalize().toString());
            environment.put("MEDIA_DEV_LICENSE_INPUT_SUBJECT", inputSubject);
            environment.put("MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE", devCatalogPath.toAbsolutePath().toString());
            environment.put("MEDIA_DEV_LICENSE_EVIDENCE_ROOT", repo.toAbsolutePath().normalize().toString());
            if (productAutoIngestion) {
                environment.put(PRODUCT_REGISTRAR_SUBJECT_ENV, productRegistrarSubject);
                environment.put(PRODUCT_REGISTRAR_CLIENT_ID_ENV, productRegistrarClientId);
                environment.put(PRODUCT_REGISTRAR_TOKEN_URL_ENV, productRegistrarTokenUrl);
                environment.put(PRODUCT_REGISTRAR_SECRET_FILE_ENV,
                        productRegistrarSecretFile.toAbsolutePath().normalize().toString());
                environment.put(PRODUCT_CATALOG_FILE_ENV, productCatalogPath.toAbsolutePath().toString());
                environment.put(PRODUCT_EVIDENCE_ROOT_ENV, productEvidenceRoot.toAbsolutePath().normalize().toString());
            }
            environment.put("MEDIA_FIXTURE_EXPECTED_WORKSPACE_ID", workspaceId);
            environment.put("MEDIA_MAX_BODY_BYTES", Integer.toString(16 * 1024 * 1024));
            environment.put("MEDIA_MAX_CHUNK_BYTES", Integer.toString(16 * 1024 * 1024));
            environment.put("MEDIA_DEV_RENDER_FFMPEG", ffmpeg());
            environment.put("MEDIA_DEV_RENDER_FFPROBE", MediaDevVoiceJourneySupport.ffprobe());
            environment.put("AUTH_GATEWAY_URL", sharedAuth.baseUrl());
            environment.put("JAVA_TOOL_OPTIONS", sharedAuth.javaToolOptions());

            launcher = startIsolatedLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            MediaDevProjectTimelineRestartIT.selectWorkspaceContext(port, tenant, ownerToken, workspaceId);

            J07Result j07 = includeJ07
                    ? runJ07(run, port, tenant, principal, ownerToken, productRegistrarToken, devRegistrarToken,
                            productRegistrarSubject, bucket, j07Inputs) : null;
            J17Result j17 = includeJ17
                    ? runJ17(run, port, tenant, principal, ownerToken,
                            productRegistrarSubject, devRegistrarToken, bucket, j17Inputs) : null;
            J10Result j10 = includeJ10
                    ? runJ10(run, port, tenant, principal, ownerToken, devRegistrarToken,
                            bucket, j10Inputs.getFirst()) : null;
            List<Uploaded> j18Uploaded = includeJ18
                    ? registerJ18Candidates(run, port, tenant, principal, ownerToken, devRegistrarToken,
                            bucket, j18Inputs)
                    : List.of();

            // One real launcher restart exercises durable license attestations, request ledgers, output metadata,
            // and exact-byte reads from the persisted S3 artifact store.
            stopLauncher(launcher);
            launcher = null;
            ownerToken = clientCredentialsToken(requiredPath(INPUT_SECRET_FILE_ENV), inputClientId, inputTokenUrl);
            launcher = startIsolatedLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            MediaDevProjectTimelineRestartIT.selectWorkspaceContext(port, tenant, ownerToken, workspaceId);

            if (includeJ07) verifyJ07AfterRestart(port, tenant, principal, ownerToken, bucket, j07, j07Inputs,
                    productRegistrarSubject);
            if (includeJ17) verifyJ17AfterRestart(port, tenant, principal, ownerToken, bucket, j17, j17Inputs,
                    productRegistrarSubject);
            if (includeJ10) verifyJ10AfterRestart(port, tenant, principal, ownerToken, bucket, j10, j10Inputs.getFirst());
            if (includeJ18) {
                String j18RegistrarToken = clientCredentialsToken(
                        registrarSecretFile, registrarClientId, registrarTokenUrl);
                verifyJ18AfterRestart(port, tenant, principal, ownerToken, j18RegistrarToken, bucket, j18Uploaded);
            }
            passed = true;
        } finally {
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            if (sharedAuth != null) sharedAuth.close();
            dropSchema(POSTGRES, schema);
            dropAuthSchema(authSchema);
            deleteBucket(LOCALSTACK, bucket);
            if (passed) Files.deleteIfExists(log);
            else System.err.println(journey + " licensed audio IT failure log retained at " + log);
            deleteTree(services);
        }
    }

    private static void verifyJ07AfterRestart(int port, String tenant, String principal, String ownerToken,
                                              String bucket, J07Result j07, List<LicensedInput> inputs,
                                              String productRegistrarSubject)
            throws Exception {
        JsonNode rights = rightsList(port, tenant, ownerToken, j07.sourceArtifactId(), j07.sourceVersionId());
        LicensedInput sourceInput = inputs.stream().filter(input -> input.fileName().equals("degraded-source.wav"))
                .findFirst().orElseThrow();
        assertProductAutoIngestionRights(rights, sourceInput,
                new Uploaded(sourceInput, j07.sourceArtifactId(), j07.sourceVersionId(), j07.sourceSha256()),
                principal, productRegistrarSubject);
        assertThat(rights.path("processingAdmissionByPurpose").path(RESTORATION_PURPOSE)
                .path("verdict").asString()).isEqualTo("ADMITTED");
        assertJ07SourceRights(rights);

        JsonNode revokedRights = rightsList(port, tenant, ownerToken, j07.revokedArtifactId(), j07.revokedVersionId());
        LicensedInput cleanInput = inputs.stream().filter(input -> input.fileName().equals("clean-reference.wav"))
                .findFirst().orElseThrow();
        assertProductRevokedReadback(revokedRights, cleanInput, j07.revokedArtifactId(), j07.revokedVersionId(),
                cleanInput.preparedSha256(), principal, productRegistrarSubject);
        assertThat(revokedRights.path("attestations").get(0).path("status").asString()).isEqualTo("REVOKED");
        assertThat(revokedRights.path("processingAdmissionByPurpose").path(RESTORATION_PURPOSE)
                .path("verdict").asString()).isEqualTo("REVOKED");

        JsonNode reopened = get(port, tenant, ownerToken,
                "/dev/v1/audio/outputs/" + encodePath(j07.outputId()), 200);
        assertThat(reopened.path("artifact").path("artifactVersionId").asString()).isEqualTo(j07.outputVersionId());
        assertThat(reopened.path("artifact").path("sha256").asString()).isEqualTo(j07.outputSha256());
        JsonNode replay = post(port, tenant, ownerToken, RESTORATIONS, j07.request(), 200);
        assertThat(replay.path("outputId").asString()).isEqualTo(j07.outputId());
        byte[] restored = exactContent(port, tenant, ownerToken, j07.outputId(), j07.outputVersionId(),
                j07.outputSha256(), "audio/wav");
        assertThat(sha256(restored)).isEqualTo(j07.outputSha256());
        assertDerivedLicenseRights(port, tenant, ownerToken, j07.outputId(), j07.outputVersionId(),
                j07.outputSha256(), List.of(new LicensedVersion("j07-degraded-source", j07.sourceArtifactId(),
                        j07.sourceVersionId(), j07.sourceSha256())), Set.of(RESTORATION_PURPOSE), "audio.restore");

        assertThat(s3Bytes(LOCALSTACK, bucket,
                storedArtifact(POSTGRES, tenant, principal, j07.sourceArtifactId()))).isEqualTo(sourceInput.bytes());
        assertThat(exactContent(port, tenant, ownerToken, j07.sourceArtifactId(), j07.sourceVersionId(),
                j07.sourceSha256(), "audio/wav")).isEqualTo(sourceInput.bytes());
        System.out.printf("J07-LICENSED source=%s@%s sha256=%s SNR %.2f -> %.2f dB clippedSamples %d -> %d%n",
                j07.sourceArtifactId(), j07.sourceVersionId(), j07.sourceSha256(), j07.sourceSnr(),
                j07.restoredSnr(), j07.sourceClipped(), j07.restoredClipped());
    }

    private static void verifyJ17AfterRestart(int port, String tenant, String principal, String ownerToken,
                                              String bucket, J17Result j17, List<LicensedInput> inputs,
                                              String productRegistrarSubject)
            throws Exception {
        for (LicensedVersion source : j17.sources()) {
            JsonNode rights = rightsList(port, tenant, ownerToken, source.artifactId(), source.versionId());
            assertJ17SourceRights(rights);
            assertThat(rights.path("attestations").get(0).path("origin").asString())
                    .as("J-17 source license survives restart: %s", source.catalogEntryId())
                    .isEqualTo("VERIFIED_LICENSE");
            assertThat(rights.path("attestations").get(0).path("contentSha256").asString())
                    .isEqualTo(source.sha256());
            assertThat(rights.path("processingAdmissionByPurpose").path(MASTER_PURPOSE)
                    .path("verdict").asString()).isEqualTo("ADMITTED");
            LicensedInput sourceInput = inputs.stream()
                    .filter(input -> input.catalogEntryId().equals(source.catalogEntryId()))
                    .findFirst().orElseThrow();
            assertProductAutoIngestionRights(rights, sourceInput,
                    new Uploaded(sourceInput, source.artifactId(), source.versionId(), source.sha256()),
                    principal, productRegistrarSubject);
            assertThat(s3Bytes(LOCALSTACK, bucket,
                    storedArtifact(POSTGRES, tenant, principal, source.artifactId()))).isEqualTo(sourceInput.bytes());
            assertThat(exactContent(port, tenant, ownerToken, source.artifactId(), source.versionId(),
                    source.sha256(), "audio/wav")).isEqualTo(sourceInput.bytes());
        }

        JsonNode reopened = get(port, tenant, ownerToken, MASTERS + "/" + encodePath(j17.masterId()), 200);
        assertThat(reopened.path("wav").path("artifactId").asString()).isEqualTo(j17.wavArtifactId());
        assertThat(reopened.path("wav").path("artifactVersionId").asString()).isEqualTo(j17.wavVersionId());
        assertThat(reopened.path("wav").path("sha256").asString()).isEqualTo(j17.wavSha256());
        assertThat(reopened.path("flac").path("artifactId").asString()).isEqualTo(j17.flacArtifactId());
        assertThat(reopened.path("flac").path("artifactVersionId").asString()).isEqualTo(j17.flacVersionId());
        assertThat(reopened.path("flac").path("sha256").asString()).isEqualTo(j17.flacSha256());
        assertThat(reopened.path("reportArtifact").path("artifactId").asString()).isEqualTo(j17.reportArtifactId());
        assertThat(reopened.path("reportArtifact").path("artifactVersionId").asString()).isEqualTo(j17.reportVersionId());
        assertThat(reopened.path("reportArtifact").path("sha256").asString()).isEqualTo(j17.reportSha256());
        long artifactsBeforeReplay = artifactCount(POSTGRES, tenant, principal);
        JsonNode replay = post(port, tenant, ownerToken, MASTERS, j17.request(), 200);
        assertThat(replay.path("masterId").asString()).isEqualTo(j17.masterId());
        assertThat(artifactCount(POSTGRES, tenant, principal))
                .as("replaying the exact master request creates no duplicate master artifacts")
                .isEqualTo(artifactsBeforeReplay);
        byte[] wav = exactContent(port, tenant, ownerToken, j17.wavArtifactId(), j17.wavVersionId(),
                j17.wavSha256(), "audio/wav");
        byte[] flac = exactContent(port, tenant, ownerToken, j17.flacArtifactId(), j17.flacVersionId(),
                j17.flacSha256(), "audio/flac");
        assertThat(sha256(wav)).isEqualTo(j17.wavSha256());
        assertThat(sha256(flac)).isEqualTo(j17.flacSha256());
        assertDerivedLicenseRights(port, tenant, ownerToken, j17.wavArtifactId(), j17.wavVersionId(),
                j17.wavSha256(), j17.sources(), Set.of(MASTER_PURPOSE, TRANSCODE_PURPOSE), "master.mix");
        assertDerivedLicenseRights(port, tenant, ownerToken, j17.flacArtifactId(), j17.flacVersionId(),
                j17.flacSha256(), j17.sources(), Set.of(MASTER_PURPOSE, TRANSCODE_PURPOSE), "master.mix");
        assertDerivedLicenseRights(port, tenant, ownerToken, j17.reportArtifactId(), j17.reportVersionId(),
                j17.reportSha256(), j17.sources(), Set.of(MASTER_PURPOSE, TRANSCODE_PURPOSE), "master.mix");

        verifyJ17LicensedOutputPlaybackInChromium(port, ownerToken, j17);

        // Exercise the shared mastering rights adapter with a prior derived output as its exact input. This
        // proves it carries the existing DERIVED_LICENSE node forward; the authority revalidates its complete
        // source-license ancestry, operation scope, currentness and revocation state before the new grant.
        List<Map<String, Object>> chainedStems = new ArrayList<>();
        double[] chainGainsDb = {-12.0, -10.0, -14.0, -8.0};
        for (int index = 0; index < 4; index++) {
            chainedStems.add(Map.of("artifactId", j17.wavArtifactId(), "artifactVersionId", j17.wavVersionId(),
                    "gainDb", chainGainsDb[index], "pan", (index - 1.5) / 2.0, "startFrame", 0,
                    "fadeInFrames", 0, "fadeOutFrames", 0));
        }
        Map<String, Object> chainedRequest = new LinkedHashMap<>();
        chainedRequest.put("requestId", "j17-licensed-derived-chain-" + j17.masterId());
        chainedRequest.put("stems", chainedStems);
        chainedRequest.put("durationFrames", 192_000);
        // Keep the prescribed J17 profile. Unequal gains and pans change the stereo mix even though every
        // placement references the same exact derived parent, avoiding byte-identical output deduplication.
        chainedRequest.put("target", Map.of("integratedLufs", -16.0, "truePeakDbtp", -1.0));
        JsonNode chained = post(port, tenant, ownerToken, MASTERS, chainedRequest, 201);
        assertThat(chained.path("wav").path("sha256").asString())
                .as("the second mastering target produces distinct bytes for a new immutable output")
                .isNotEqualTo(j17.wavSha256());
        assertDerivedOfDerivedMasterOutput(port, tenant, ownerToken, chained.path("wav"),
                j17.wavArtifactId(), j17.wavVersionId(), j17.wavSha256());
        assertDerivedOfDerivedMasterOutput(port, tenant, ownerToken, chained.path("flac"),
                j17.wavArtifactId(), j17.wavVersionId(), j17.wavSha256());
        assertDerivedOfDerivedMasterOutput(port, tenant, ownerToken, chained.path("reportArtifact"),
                j17.wavArtifactId(), j17.wavVersionId(), j17.wavSha256());
        long artifactsBeforeChainedReplay = artifactCount(POSTGRES, tenant, principal);
        JsonNode chainedReplay = post(port, tenant, ownerToken, MASTERS, chainedRequest, 200);
        assertThat(chainedReplay.path("masterId").asString()).isEqualTo(chained.path("masterId").asString());
        assertThat(artifactCount(POSTGRES, tenant, principal))
                .as("replaying a chained license-derived master creates no duplicate outputs")
                .isEqualTo(artifactsBeforeChainedReplay);
        System.out.printf("J17-LICENSED master=%s LUFS report=%.2f/independent verified; truePeak report=%.2f dBTP%n",
                j17.masterId(), j17.reportLufs(), j17.reportTruePeak());
    }

    private static void verifyJ17LicensedOutputPlaybackInChromium(int port, String ownerToken, J17Result j17)
            throws Exception {
        Path repo = repoRoot();
        Path script = repo.resolve("apps/media-experience-explorer/test/dev-licensed-master-playback.mjs");
        assertThat(script).isRegularFile();
        Path viteBinary = MediaDevExplorerMasterLiveIT.findViteBinary(repo);
        Path playwrightModule = MediaDevExplorerMasterLiveIT.findPlaywrightModule(repo);
        Path log = Files.createTempFile("media-j17-licensed-browser-playback-", ".log");
        Process browser = null;
        boolean passed = false;
        try {
            ProcessBuilder builder = new ProcessBuilder("node", script.toString());
            builder.directory(repo.toFile());
            builder.redirectError(ProcessBuilder.Redirect.appendTo(log.toFile()));
            Map<String, String> environment = builder.environment();
            environment.put("MEDIA_J17_PLAYBACK_TOKEN", ownerToken);
            environment.put("MEDIA_J17_PLAYBACK_MASTER_ID", j17.masterId());
            environment.put("MEDIA_J17_PLAYBACK_WAV_ID", j17.wavArtifactId());
            environment.put("MEDIA_J17_PLAYBACK_WAV_VERSION_ID", j17.wavVersionId());
            environment.put("MEDIA_J17_PLAYBACK_WAV_SHA256", j17.wavSha256());
            environment.put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(port));
            environment.put("MEDIA_DEV_VITE_BINARY", viteBinary.toString());
            environment.put("MEDIA_DEV_VITE_VERSION", MediaDevExplorerMasterLiveIT.packageVersion(viteBinary));
            environment.put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwrightModule.toString());
            browser = builder.start();

            String line;
            try (BufferedReader output = new BufferedReader(
                    new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8))) {
                FutureTask<String> lineTask = new FutureTask<>(output::readLine);
                Thread reader = new Thread(lineTask, "media-j17-licensed-playback-browser-output");
                reader.setDaemon(true);
                reader.start();
                line = lineTask.get(120, TimeUnit.SECONDS);
            }
            assertThat(line).as("licensed J-17 browser event; log=" + Files.readString(log)).isNotNull();
            JsonNode event = JSON.readTree(line);
            assertThat(browser.waitFor(60, TimeUnit.SECONDS)).as("licensed J-17 browser script exits").isTrue();
            assertThat(browser.exitValue()).as("licensed J-17 browser playback must pass; see " + log).isZero();
            assertThat(event.path("event").asString()).isEqualTo("licensed-master-playback-verified");
            assertThat(event.path("masterId").asString()).isEqualTo(j17.masterId());
            assertThat(event.path("wavArtifactId").asString()).isEqualTo(j17.wavArtifactId());
            assertThat(event.path("wavArtifactVersionId").asString()).isEqualTo(j17.wavVersionId());
            assertThat(event.path("wavSha256").asString()).isEqualTo(j17.wavSha256());
            assertThat(event.path("masterReadCount").asInt()).isEqualTo(1);
            assertThat(event.path("masterReadAuthorizedAsOwner").asBoolean()).isTrue();
            assertThat(event.path("mastersResourceGetCount").asInt()).isEqualTo(2);
            assertThat(event.path("exactVersionReadCount").asInt()).isEqualTo(1);
            assertThat(event.path("exactContentReadAuthorizedAsOwner").asBoolean()).isTrue();
            assertThat(event.path("exactContentResponseStatus").asInt()).isEqualTo(200);
            assertThat(event.path("masterWriteCount").asInt()).isZero();
            assertThat(event.path("durationSeconds").asDouble()).isCloseTo(4.0,
                    org.assertj.core.data.Offset.offset(0.02));
            assertThat(event.path("advancedSeconds").asDouble()).isGreaterThan(0.3);
            System.out.println("J17_LICENSED_BROWSER_PLAYBACK " + event);
            passed = true;
        } finally {
            if (browser != null && browser.isAlive()) stopProcessTree(browser);
            if (passed) Files.deleteIfExists(log);
            else System.err.println("J-17 licensed browser playback failure log retained at " + log);
        }
    }

    private static void stopProcessTree(Process process) throws InterruptedException {
        var descendants = process.toHandle().descendants().toList();
        for (int index = descendants.size() - 1; index >= 0; index--) descendants.get(index).destroy();
        process.destroy();
        if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly();
        for (ProcessHandle descendant : descendants) if (descendant.isAlive()) descendant.destroyForcibly();
    }

    private static void assertDerivedOfDerivedMasterOutput(int port, String tenant, String ownerToken,
            JsonNode output, String parentArtifactId, String parentVersionId, String parentSha256) throws Exception {
        String outputId = output.path("artifactId").asString();
        String outputVersion = output.path("artifactVersionId").asString();
        String outputSha256 = output.path("sha256").asString();
        JsonNode parentRights = rightsList(port, tenant, ownerToken, parentArtifactId, parentVersionId);
        assertThat(parentRights.path("attestations")).hasSize(1);
        JsonNode parentAttestation = parentRights.path("attestations").get(0);
        assertThat(parentAttestation.path("origin").asString()).isEqualTo("DERIVED_LICENSE");
        assertThat(parentAttestation.path("contentSha256").asString()).isEqualTo(parentSha256);

        JsonNode outputRights = rightsList(port, tenant, ownerToken, outputId, outputVersion);
        assertThat(outputRights.path("attestations")).hasSize(1);
        JsonNode outputAttestation = outputRights.path("attestations").get(0);
        assertThat(outputAttestation.path("origin").asString()).isEqualTo("DERIVED_LICENSE");
        assertThat(outputAttestation.path("contentSha256").asString()).isEqualTo(outputSha256);
        assertThat(outputAttestation.path("licenseProvenance").isNull()).isTrue();
        JsonNode provenance = outputAttestation.path("derivedLicenseProvenance");
        assertThat(provenance.path("parents")).hasSize(1);
        JsonNode exactParent = provenance.path("parents").get(0);
        assertThat(exactParent.path("attestationId").asString())
                .isEqualTo(parentAttestation.path("attestationId").asString());
        assertThat(exactParent.path("origin").asString()).isEqualTo("DERIVED_LICENSE");
        assertThat(exactParent.path("artifactId").asString()).isEqualTo(parentArtifactId);
        assertThat(exactParent.path("artifactVersionId").asString()).isEqualTo(parentVersionId);
        assertThat(exactParent.path("contentSha256").asString()).isEqualTo(parentSha256);
        assertThat(exactParent.path("parentProvenanceSha256").asString())
                .isEqualTo(parentAttestation.path("derivedLicenseProvenance").path("bindingSha256").asString());
        assertThat(exactParent.path("licenseProvenance").isNull()).isTrue();
        assertThat(exactParent.path("requiredAttribution"))
                .isEqualTo(parentAttestation.path("derivedLicenseProvenance").path("requiredAttribution"));
        assertThat(exactParent.path("allowedProcessingPurposes"))
                .isEqualTo(parentAttestation.path("derivedLicenseProvenance").path("allowedProcessingPurposes"));
        assertThat(provenance.path("requiredAttribution"))
                .isEqualTo(parentAttestation.path("derivedLicenseProvenance").path("requiredAttribution"));
        assertThat(provenance.path("allowedProcessingPurposes"))
                .isEqualTo(parentAttestation.path("derivedLicenseProvenance").path("allowedProcessingPurposes"));
        assertThat(stringValues(provenance.path("allowedProcessingPurposes")))
                .containsExactlyInAnyOrder(MASTER_PURPOSE, TRANSCODE_PURPOSE);
        JsonNode admissions = outputRights.path("processingAdmissionByPurpose");
        assertThat(admissions.size()).isEqualTo(2);
        assertThat(admissions.path(MASTER_PURPOSE).path("verdict").asString()).isEqualTo("ADMITTED");
        assertThat(admissions.path(TRANSCODE_PURPOSE).path("verdict").asString()).isEqualTo("ADMITTED");
    }

    private static void assertDerivedLicenseRights(int port, String tenant, String ownerToken,
            String outputArtifactId, String outputVersionId, String outputSha256,
            List<LicensedVersion> contentInputs, Set<String> expectedAllowedPurposes, String operation)
            throws Exception {
        JsonNode outputRights = rightsList(port, tenant, ownerToken, outputArtifactId, outputVersionId);
        assertThat(outputRights.path("attestations")).hasSize(1);
        JsonNode derived = outputRights.path("attestations").get(0);
        assertThat(derived.path("origin").asString()).isEqualTo("DERIVED_LICENSE");
        assertThat(derived.path("attestingPrincipalId").asString()).isEqualTo(
                MediaVerifiedIdentityContracts.oidcPrincipalId(requiredEnvironment("MEDIA_OIDC_ISSUER"),
                        requiredEnvironment("MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT")));
        assertThat(derived.path("artifactId").asString()).isEqualTo(outputArtifactId);
        assertThat(derived.path("artifactVersionId").asString()).isEqualTo(outputVersionId);
        assertThat(derived.path("contentSha256").asString()).isEqualTo(outputSha256);
        assertThat(derived.path("scopes")).hasSize(1);
        assertThat(derived.path("scopes").get(0).asString()).isEqualTo("PROCESSING");
        assertThat(derived.path("licenseProvenance").isNull()).isTrue();
        JsonNode outputAdmissions = outputRights.path("processingAdmissionByPurpose");
        assertThat(outputAdmissions.size()).isEqualTo(expectedAllowedPurposes.size());
        for (String purpose : expectedAllowedPurposes) {
            assertThat(outputAdmissions.path(purpose).path("verdict").asString())
                    .as("derived output retains licensed purpose %s", purpose)
                    .isEqualTo("ADMITTED");
        }

        JsonNode provenance = derived.path("derivedLicenseProvenance");
        JsonNode parents = provenance.path("parents");
        assertThat(parents).hasSize(contentInputs.size());
        List<String> expectedParentIds = new ArrayList<>();
        List<String> expectedInputRefs = new ArrayList<>();
        for (LicensedVersion input : contentInputs) {
            JsonNode sourceRights = rightsList(port, tenant, ownerToken, input.artifactId(), input.versionId());
            assertThat(sourceRights.path("attestations")).hasSize(1);
            JsonNode direct = sourceRights.path("attestations").get(0);
            assertThat(direct.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
            assertThat(direct.path("contentSha256").asString()).isEqualTo(input.sha256());
            expectedParentIds.add(direct.path("attestationId").asString());
            expectedInputRefs.add(input.artifactId() + "@" + input.versionId() + "#sha256:" + input.sha256());
        }
        List<String> actualParentIds = new ArrayList<>();
        List<String> actualInputRefs = new ArrayList<>();
        for (JsonNode parent : parents) {
            actualParentIds.add(parent.path("attestationId").asString());
            actualInputRefs.add(parent.path("artifactVersionRef").asString());
            assertThat(parent.path("licenseProvenance").path("licenseId").asString()).isEqualTo("CC0-1.0");
        }
        assertThat(actualParentIds).containsExactlyInAnyOrderElementsOf(expectedParentIds);
        assertThat(actualInputRefs).containsExactlyInAnyOrderElementsOf(expectedInputRefs);
        assertThat(provenance.path("transformOperation").asString()).isEqualTo(operation);
        assertThat(stringValues(provenance.path("allowedProcessingPurposes")))
                .containsExactlyInAnyOrderElementsOf(expectedAllowedPurposes);
        assertThat(provenance.path("requiredAttribution").asString()).isEmpty();
        String parametersJson = provenance.path("parametersJson").asString();
        JsonNode parameters = JSON.readTree(parametersJson);
        assertThat(parameters.path("operation").asString()).isEqualTo(operation);
        assertThat(parameters.path("output").path("artifactId").asString()).isEqualTo(outputArtifactId);
        assertThat(parameters.path("output").path("artifactVersionId").asString()).isEqualTo(outputVersionId);
        assertThat(parameters.path("output").path("sha256").asString()).isEqualTo(outputSha256);
        assertThat(provenance.path("provenanceSha256").asString())
                .isEqualTo(sha256(parametersJson.getBytes(StandardCharsets.UTF_8)));
        assertThat(provenance.path("provenanceRef").asString())
                .isEqualTo("sha256:" + provenance.path("provenanceSha256").asString());
    }

    private static void assertJ07SourceRights(JsonNode rights) {
        assertThat(rights.path("attestations")).hasSize(1);
        assertThat(rights.path("attestations").get(0).path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
        assertThat(stringValues(rights.path("attestations").get(0)
                .path("licenseProvenance").path("allowedProcessingPurposes")))
                .containsExactly(RESTORATION_PURPOSE);
        JsonNode admissions = rights.path("processingAdmissionByPurpose");
        assertThat(admissions.size()).isEqualTo(1);
        assertThat(admissions.path(RESTORATION_PURPOSE).path("verdict").asString()).isEqualTo("ADMITTED");
    }

    private static void assertJ17SourceRights(JsonNode rights) {
        assertThat(rights.path("attestations")).hasSize(1);
        assertThat(rights.path("attestations").get(0).path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
        assertThat(stringValues(rights.path("attestations").get(0)
                .path("licenseProvenance").path("allowedProcessingPurposes")))
                .containsExactlyInAnyOrder(MASTER_PURPOSE, TRANSCODE_PURPOSE);
        JsonNode admissions = rights.path("processingAdmissionByPurpose");
        assertThat(admissions.size()).isEqualTo(2);
        assertThat(admissions.path(MASTER_PURPOSE).path("verdict").asString()).isEqualTo("ADMITTED");
        assertThat(admissions.path(TRANSCODE_PURPOSE).path("verdict").asString()).isEqualTo("ADMITTED");
    }

    private static List<String> stringValues(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(value.asString()));
        return values;
    }

    private static J07Result runJ07(String run, int port, String tenant, String principal, String ownerToken,
                                    String productRegistrarToken, String devRegistrarToken,
                                    String productRegistrarSubject, String bucket, List<LicensedInput> inputs)
            throws Exception {
        LicensedInput cleanInput = inputs.stream().filter(input -> input.fileName().equals("clean-reference.wav"))
                .findFirst().orElseThrow();
        LicensedInput degradedInput = inputs.stream().filter(input -> input.fileName().equals("degraded-source.wav"))
                .findFirst().orElseThrow();
        Uploaded clean = uploadAndAssertProductRegistration(port, tenant, principal, ownerToken,
                productRegistrarSubject, run, cleanInput, "audio/wav");
        Uploaded degraded = uploadAndAssertProductRegistration(port, tenant, principal, ownerToken,
                productRegistrarSubject, run, degradedInput, "audio/wav");
        assertJ07SourceRights(rightsList(port, tenant, ownerToken, clean.artifactId(), clean.versionId()));
        assertJ07SourceRights(rightsList(port, tenant, ownerToken, degraded.artifactId(), degraded.versionId()));
        assertThat(clean.sha256()).isEqualTo(cleanInput.preparedSha256());
        assertThat(degraded.sha256()).isEqualTo(degradedInput.preparedSha256());
        assertThat(s3Bytes(LOCALSTACK, bucket, storedArtifact(POSTGRES, tenant, principal, degraded.artifactId())))
                .as("the exact generated, licensed J-07 input bytes were uploaded")
                .isEqualTo(degradedInput.bytes());

        // Revocation is an append-only rights transition. A previously registered clean reference must no longer
        // pass PROCESSING, and a refused attempt must not register any output.
        JsonNode cleanRights = rightsList(port, tenant, ownerToken, clean.artifactId(), clean.versionId());
        String cleanAttestationId = cleanRights.path("attestations").get(0).path("attestationId").asString();
        String revocationReason = "Integration journey verifies revocation blocks subsequent PROCESSING";
        JsonNode revoked = post(port, tenant, productRegistrarToken,
                "/api/v1/rights/verified-license-registrations/" + encodePath(cleanAttestationId) + "/revoke",
                Map.of("catalogEntryId", cleanInput.catalogEntryId(),
                        "artifactId", clean.artifactId(),
                        "artifactVersionId", clean.versionId(),
                        "reason", revocationReason), 200);
        assertThat(revoked.path("attestationId").asString()).isEqualTo(cleanAttestationId);
        assertThat(revoked.path("artifactId").asString()).isEqualTo(clean.artifactId());
        assertThat(revoked.path("artifactVersionId").asString()).isEqualTo(clean.versionId());
        assertThat(revoked.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
        assertThat(revoked.path("status").asString()).isEqualTo("REVOKED");
        assertThat(revoked.path("reason").asString()).isEqualTo(revocationReason);
        assertThat(revoked.path("revokedByPrincipalId").asString()).isEqualTo(
                MediaVerifiedIdentityContracts.oidcPrincipalId(requiredEnvironment("MEDIA_OIDC_ISSUER"),
                        productRegistrarSubject));
        assertThat(revoked.path("replayed").asBoolean()).isFalse();
        JsonNode revokedList = rightsList(port, tenant, ownerToken, clean.artifactId(), clean.versionId());
        assertThat(revokedList.path("attestations").get(0).path("status").asString()).isEqualTo("REVOKED");
        assertThat(revokedList.path("attestations").get(0).path("revocation").path("reason").asString())
                .isEqualTo(revocationReason);
        assertThat(revokedList.path("processingAdmissionByPurpose").path(RESTORATION_PURPOSE)
                .path("verdict").asString()).isEqualTo("REVOKED");
        Map<String, Object> revokedSourceRequest = Map.of("requestId", "j07-revoked-" + run,
                "artifactId", clean.artifactId(), "artifactVersionId", clean.versionId(),
                "operations", Map.of("declip", Map.of("threshold", 10)));
        long artifactsBeforeRevokedAttempt = artifactCount(POSTGRES, tenant, principal);
        HttpResponse<String> revokedAttempt = send(port, tenant, ownerToken, "POST", RESTORATIONS,
                JSON.writeValueAsString(revokedSourceRequest));
        assertThat(revokedAttempt.statusCode()).as(revokedAttempt.body()).isEqualTo(403);
        assertThat(JSON.readTree(revokedAttempt.body()).path("error").path("code").asString())
                .isEqualTo("RIGHTS_DECISION_REVOKED");
        assertThat(artifactCount(POSTGRES, tenant, principal))
                .as("a revoked license produces no restoration output")
                .isEqualTo(artifactsBeforeRevokedAttempt);

        // A byte-changed copy cannot borrow the catalog entry, and an unregistered exact version cannot produce output.
        byte[] mismatch = degradedInput.bytes().clone();
        mismatch[48] = (byte) (mismatch[48] ^ 0x01);
        Uploaded unlicensed = uploadRaw(port, tenant, principal, ownerToken,
                run, "j07-mismatch", "mismatched.wav", mismatch);
        assertThat(rightsList(port, tenant, ownerToken, unlicensed.artifactId(), unlicensed.versionId())
                .path("attestations")).as("a byte-changed catalog upload is not auto-registered").hasSize(0);
        HttpResponse<String> mismatchResponse = send(port, tenant, devRegistrarToken, "POST", LICENSE_REGISTRATIONS,
                JSON.writeValueAsString(registrationBody(degradedInput, unlicensed)));
        assertThat(mismatchResponse.statusCode()).as(mismatchResponse.body()).isEqualTo(409);
        assertThat(JSON.readTree(mismatchResponse.body()).path("error").path("code").asString())
                .isEqualTo("ARTIFACT_DIGEST_MISMATCH");

        Map<String, Object> operations = Map.of(
                "declip", Map.of("threshold", 10),
                "dehum", Map.of("frequencyHz", 50),
                "denoise", Map.of("reductionDb", 20, "noiseFloorDb", -40, "trackNoise", true));
        Map<String, Object> deniedRequest = Map.of("requestId", "j07-unlicensed-" + run,
                "artifactId", unlicensed.artifactId(), "artifactVersionId", unlicensed.versionId(),
                "operations", operations);
        long artifactsBefore = artifactCount(POSTGRES, tenant, principal);
        HttpResponse<String> denied = send(port, tenant, ownerToken, "POST", RESTORATIONS,
                JSON.writeValueAsString(deniedRequest));
        assertThat(denied.statusCode()).as(denied.body()).isEqualTo(403);
        assertThat(JSON.readTree(denied.body()).path("error").path("code").asString())
                .isEqualTo("RIGHTS_DECISION_DENIED");
        assertThat(artifactCount(POSTGRES, tenant, principal))
                .as("a denied rights check creates no restoration output")
                .isEqualTo(artifactsBefore);

        Map<String, Object> restorationRequest = Map.of("requestId", "j07-restoration-" + run,
                "artifactId", degraded.artifactId(), "artifactVersionId", degraded.versionId(),
                "operations", operations);
        JsonNode restored = post(port, tenant, ownerToken, RESTORATIONS, restorationRequest, 201);
        assertThat(restored.path("lineage").path("rightsDecision").asString()).startsWith("rights-attestation:");
        assertThat(restored.path("lineage").path("source").path("artifactVersionId").asString())
                .isEqualTo(degraded.versionId());
        assertThat(restored.path("lineage").path("source").path("sha256").asString())
                .isEqualTo(degraded.sha256());
        String outputId = restored.path("outputId").asString();
        String outputVersion = restored.path("artifact").path("artifactVersionId").asString();
        String outputSha = restored.path("artifact").path("sha256").asString();
        byte[] restoredBytes = s3Bytes(LOCALSTACK, bucket, storedArtifact(POSTGRES, tenant, principal, outputId));
        assertThat(sha256(restoredBytes)).isEqualTo(outputSha);
        assertThat(exactContent(port, tenant, ownerToken, outputId, outputVersion, outputSha, "audio/wav"))
                .as("read the exact J-07 output version through the version-pinned content API")
                .isEqualTo(restoredBytes);

        MediaDevAudioSupport.Wav cleanWav = MediaDevAudioSupport.decodeWithFfmpeg(cleanInput.bytes());
        MediaDevAudioSupport.Wav degradedWav = MediaDevAudioSupport.decodeWithFfmpeg(degradedInput.bytes());
        MediaDevAudioSupport.Wav restoredWav = MediaDevAudioSupport.decodeWithFfmpeg(restoredBytes);
        assertThat(degradedWav.sampleRate()).isEqualTo(cleanWav.sampleRate());
        assertThat(restoredWav.sampleRate()).isEqualTo(cleanWav.sampleRate());
        assertThat(degradedWav.samples()).hasSameSizeAs(cleanWav.samples());
        assertThat(restoredWav.samples()).hasSameSizeAs(cleanWav.samples());
        double sourceSnr = MediaDevAudioSupport.snrDb(degradedWav.samples(), cleanWav.samples());
        double restoredSnr = MediaDevAudioSupport.snrDb(restoredWav.samples(), cleanWav.samples());
        int sourceClipped = MediaDevAudioSupport.clippedSamples(degradedWav.samples());
        int restoredClipped = MediaDevAudioSupport.clippedSamples(restoredWav.samples());
        JsonNode inputMeasurements = JSON.readTree(Files.readString(repoRoot()
                .resolve("examples/media-reference-pack/j07-licensed-kenney-v1/manifest.json")))
                .path("measuredInput");
        assertThat(sourceSnr).as("independent SNR matches the deterministic degradation manifest")
                .isCloseTo(inputMeasurements.path("degradedSnrAgainstCleanDb").asDouble(),
                        org.assertj.core.data.Offset.offset(0.01));
        assertThat(sourceClipped).as("independent clipping plateau matches the degradation manifest")
                .isEqualTo(inputMeasurements.path("degradedClippedPlateauSamples").asInt());
        assertThat(Double.isFinite(restoredSnr)).isTrue();
        assertThat(restoredSnr).as("restoration improves SNR against the exact clean reference")
                .isGreaterThanOrEqualTo(sourceSnr + 1.0);
        assertThat(restoredClipped).as("restoration reduces the clipped plateau by at least 90 percent")
                .isLessThanOrEqualTo(sourceClipped / 10);
        JsonNode restoredRights = rightsList(port, tenant, ownerToken, degraded.artifactId(), degraded.versionId());
        assertThat(restoredRights.path("processingAdmissionByPurpose").path(RESTORATION_PURPOSE)
                .path("verdict").asString()).isEqualTo("ADMITTED");

        Map<String, Object> wrongPurposeStem = new LinkedHashMap<>();
        wrongPurposeStem.put("artifactId", degraded.artifactId());
        wrongPurposeStem.put("artifactVersionId", degraded.versionId());
        wrongPurposeStem.put("gainDb", 0.0);
        wrongPurposeStem.put("pan", 0.0);
        wrongPurposeStem.put("startFrame", 0);
        wrongPurposeStem.put("fadeInFrames", 0);
        wrongPurposeStem.put("fadeOutFrames", 0);
        Map<String, Object> wrongPurposeMaster = new LinkedHashMap<>();
        wrongPurposeMaster.put("requestId", "j07-wrong-purpose-master-" + run);
        wrongPurposeMaster.put("stems", List.of(wrongPurposeStem));
        wrongPurposeMaster.put("durationFrames", 192_000);
        wrongPurposeMaster.put("target", Map.of("integratedLufs", -16.0, "truePeakDbtp", -1.0));
        long artifactsBeforeWrongPurpose = artifactCount(POSTGRES, tenant, principal);
        HttpResponse<String> wrongPurpose = send(port, tenant, ownerToken, "POST", MASTERS,
                JSON.writeValueAsString(wrongPurposeMaster));
        assertThat(wrongPurpose.statusCode()).as(wrongPurpose.body()).isEqualTo(403);
        JsonNode wrongPurposeBody = JSON.readTree(wrongPurpose.body());
        assertThat(wrongPurposeBody.path("error").path("code").asString()).isEqualTo("RIGHTS_NOT_ADMITTED");
        assertThat(wrongPurposeBody.path("error").path("details").path("reasons").toString())
                .contains("LICENSE_PURPOSE_NOT_ALLOWED");
        assertThat(artifactCount(POSTGRES, tenant, principal))
                .as("an audio.restore registration cannot authorize master.mix")
                .isEqualTo(artifactsBeforeWrongPurpose);
        return new J07Result(restorationRequest.get("requestId").toString(), restorationRequest,
                clean.artifactId(), clean.versionId(),
                degraded.artifactId(), degraded.versionId(), degraded.sha256(), outputId,
                outputVersion, outputSha, sourceSnr, restoredSnr, sourceClipped, restoredClipped);
    }

    private static J17Result runJ17(String run, int port, String tenant, String principal, String ownerToken,
                                    String productRegistrarSubject, String devRegistrarToken,
                                    String bucket, List<LicensedInput> inputs)
            throws Exception {
        Map<String, Uploaded> uploaded = new LinkedHashMap<>();
        for (LicensedInput input : inputs) {
            Uploaded source = uploadAndAssertProductRegistration(port, tenant, principal, ownerToken,
                    productRegistrarSubject, run, input, "audio/wav");
            uploaded.put(input.catalogEntryId(), source);
            assertJ17SourceRights(rightsList(port, tenant, ownerToken, source.artifactId(), source.versionId()));
            assertThat(s3Bytes(LOCALSTACK, bucket, storedArtifact(POSTGRES, tenant, principal, source.artifactId())))
                    .as("exact Kenney source-derived J-17 stem bytes: " + input.fileName())
                    .isEqualTo(input.bytes());
        }

        LicensedInput exactCatalogInput = inputs.getFirst();
        byte[] mismatchBytes = exactCatalogInput.bytes().clone();
        mismatchBytes[48] = (byte) (mismatchBytes[48] ^ 0x01);
        Uploaded unlicensed = uploadRaw(port, tenant, principal, ownerToken,
                run, "j17-unmatched", "unmatched.wav", mismatchBytes);
        assertThat(rightsList(port, tenant, ownerToken, unlicensed.artifactId(), unlicensed.versionId())
                .path("attestations")).as("an unmatched J-17 upload is not auto-registered").hasSize(0);
        HttpResponse<String> mismatchRegistration = send(port, tenant, devRegistrarToken, "POST",
                LICENSE_REGISTRATIONS,
                JSON.writeValueAsString(registrationBody(exactCatalogInput, unlicensed)));
        assertThat(mismatchRegistration.statusCode()).as(mismatchRegistration.body()).isEqualTo(409);
        assertThat(JSON.readTree(mismatchRegistration.body()).path("error").path("code").asString())
                .isEqualTo("ARTIFACT_DIGEST_MISMATCH");
        assertThat(rightsList(port, tenant, ownerToken, unlicensed.artifactId(), unlicensed.versionId())
                .path("attestations")).hasSize(0);

        Uploaded purposeMismatchSource = uploaded.get(inputs.getFirst().catalogEntryId());
        Map<String, Object> wrongPurposeRestoration = Map.of("requestId", "j17-wrong-purpose-" + run,
                "artifactId", purposeMismatchSource.artifactId(),
                "artifactVersionId", purposeMismatchSource.versionId(),
                "operations", Map.of("declip", Map.of("threshold", 10)));
        long artifactsBeforeWrongPurpose = artifactCount(POSTGRES, tenant, principal);
        HttpResponse<String> wrongPurpose = send(port, tenant, ownerToken, "POST", RESTORATIONS,
                JSON.writeValueAsString(wrongPurposeRestoration));
        assertThat(wrongPurpose.statusCode()).as(wrongPurpose.body()).isEqualTo(403);
        assertThat(JSON.readTree(wrongPurpose.body()).path("error").path("code").asString())
                .isEqualTo("RIGHTS_DECISION_DENIED");
        assertThat(artifactCount(POSTGRES, tenant, principal))
                .as("a PROCESSING grant for master.mix cannot authorize audio.restore")
                .isEqualTo(artifactsBeforeWrongPurpose);

        List<Map<String, Object>> stems = new ArrayList<>();
        for (LicensedInput input : inputs) {
            Uploaded stem = uploaded.get(input.catalogEntryId());
            Map<String, Object> placement = new LinkedHashMap<>();
            placement.put("artifactId", stem.artifactId());
            placement.put("artifactVersionId", stem.versionId());
            placement.put("gainDb", input.gainDb());
            placement.put("pan", 0.0);
            placement.put("startFrame", 0);
            placement.put("fadeInFrames", 0);
            placement.put("fadeOutFrames", 0);
            stems.add(placement);
        }
        Map<String, Object> masterRequest = new LinkedHashMap<>();
        masterRequest.put("requestId", "j17-licensed-master-" + run);
        masterRequest.put("stems", stems);
        masterRequest.put("durationFrames", 192_000);
        masterRequest.put("target", Map.of("integratedLufs", -16.0, "truePeakDbtp", -1.0));
        JsonNode master = post(port, tenant, ownerToken, MASTERS, masterRequest, 201);
        assertThat(master.path("report").path("measurement").path("targetMet").asBoolean()).isTrue();
        assertThat(master.path("report").path("stems")).hasSize(4);
        assertThat(master.path("report").path("rightsDecision").path("uploadedStems").asInt()).isEqualTo(4);
        for (int i = 0; i < 4; i++) {
            JsonNode reportStem = master.path("report").path("stems").get(i);
            assertThat(reportStem.path("origin").asString()).isEqualTo("UPLOADED_WITH_PROCESSING_RIGHTS");
            assertThat(reportStem.path("artifactId").asString())
                    .isEqualTo(uploaded.get(inputs.get(i).catalogEntryId()).artifactId());
            assertThat(reportStem.path("artifactVersionId").asString())
                    .isEqualTo(uploaded.get(inputs.get(i).catalogEntryId()).versionId());
            assertThat(reportStem.path("gainDb").asDouble())
                    .as("the selected J-17 manifest gain is applied to stem %s", inputs.get(i).fileName())
                    .isEqualTo(inputs.get(i).gainDb());
        }

        String masterId = master.path("masterId").asString();
        JsonNode wav = master.path("wav");
        JsonNode flac = master.path("flac");
        String wavId = wav.path("artifactId").asString();
        String wavVersion = wav.path("artifactVersionId").asString();
        String wavSha = wav.path("sha256").asString();
        String flacId = flac.path("artifactId").asString();
        String flacVersion = flac.path("artifactVersionId").asString();
        String flacSha = flac.path("sha256").asString();
        JsonNode reportArtifact = master.path("reportArtifact");
        String reportId = reportArtifact.path("artifactId").asString();
        String reportVersion = reportArtifact.path("artifactVersionId").asString();
        String reportSha = reportArtifact.path("sha256").asString();
        byte[] wavBytes = s3Bytes(LOCALSTACK, bucket, storedArtifact(POSTGRES, tenant, principal, wavId));
        byte[] flacBytes = s3Bytes(LOCALSTACK, bucket, storedArtifact(POSTGRES, tenant, principal, flacId));
        assertThat(sha256(wavBytes)).isEqualTo(wavSha);
        assertThat(sha256(flacBytes)).isEqualTo(flacSha);
        assertThat(exactContent(port, tenant, ownerToken, wavId, wavVersion, wavSha, "audio/wav")).isEqualTo(wavBytes);
        assertThat(exactContent(port, tenant, ownerToken, flacId, flacVersion, flacSha, "audio/flac"))
                .isEqualTo(flacBytes);

        Path wavPath = Files.createTempFile("media-j17-licensed-master-", ".wav");
        Path flacPath = Files.createTempFile("media-j17-licensed-master-", ".flac");
        double[] independent;
        try {
            Files.write(wavPath, wavBytes);
            Files.write(flacPath, flacBytes);
            JsonNode wavProbe = MediaDevVoiceJourneySupport.probe(wavBytes, "wav");
            JsonNode wavStream = MediaDevVoiceJourneySupport.stream(wavProbe, "audio");
            assertThat(wavStream.path("codec_name").asString()).isEqualTo("pcm_s16le");
            assertThat(wavStream.path("sample_fmt").asString()).isEqualTo("s16");
            assertThat(wavStream.path("bits_per_sample").asInt()).isEqualTo(16);
            assertThat(wavStream.path("sample_rate").asString()).isEqualTo("48000");
            assertThat(wavStream.path("channels").asInt()).isEqualTo(2);
            assertThat(wavStream.path("time_base").asString()).isEqualTo("1/48000");
            assertThat(wavStream.path("duration_ts").asLong()).isEqualTo(192_000L);

            JsonNode flacProbe = MediaDevVoiceJourneySupport.probe(flacBytes, "flac");
            JsonNode flacStream = MediaDevVoiceJourneySupport.stream(flacProbe, "audio");
            assertThat(flacStream.path("codec_name").asString()).isEqualTo("flac");
            assertThat(flacStream.path("bits_per_raw_sample").asString()).isEqualTo("16");
            assertThat(flacStream.path("sample_rate")).isEqualTo(wavStream.path("sample_rate"));
            assertThat(flacStream.path("channels")).isEqualTo(wavStream.path("channels"));
            assertThat(flacStream.path("duration_ts")).isEqualTo(wavStream.path("duration_ts"));
            independent = ebur128(wavPath);
            assertThat(decodePcm(wavPath)).isEqualTo(decodePcm(flacPath));
        } finally {
            Files.deleteIfExists(wavPath);
            Files.deleteIfExists(flacPath);
        }
        double reportLufs = master.path("report").path("measurement").path("integratedLufs").asDouble();
        double reportPeak = master.path("report").path("measurement").path("truePeakDbtp").asDouble();
        assertThat(independent[0]).as("independent FFmpeg EBU R128 reading matches report")
                .isBetween(-16.25, -15.75);
        assertThat(reportLufs).as("Media's measured loudness is within the selected ±0.25 LU profile")
                .isBetween(-16.25, -15.75);
        assertThat(reportPeak).as("Media's measured true peak respects the selected ceiling")
                .isLessThanOrEqualTo(-1.0);
        assertThat(independent[1]).as("independent true peak respects the -1 dBTP ceiling")
                .isLessThanOrEqualTo(-1.0);
        assertThat(independent[0]).isCloseTo(reportLufs, org.assertj.core.data.Offset.offset(0.5));
        assertThat(independent[1]).isCloseTo(reportPeak, org.assertj.core.data.Offset.offset(0.5));
        assertThat(fullScaleSamples(wavBytes)).as("the mastered WAV has no full-scale samples").isZero();
        for (LicensedInput input : inputs) {
            Uploaded source = uploaded.get(input.catalogEntryId());
            JsonNode persistedRights = rightsList(port, tenant, ownerToken, source.artifactId(), source.versionId());
            assertThat(persistedRights.path("processingAdmissionByPurpose").path(MASTER_PURPOSE)
                    .path("verdict").asString()).isEqualTo("ADMITTED");
        }
        List<LicensedVersion> sourceVersions = inputs.stream().map(input -> {
            Uploaded source = uploaded.get(input.catalogEntryId());
            return new LicensedVersion(input.catalogEntryId(), source.artifactId(), source.versionId(), source.sha256());
        }).toList();
        return new J17Result(masterRequest.get("requestId").toString(), masterRequest, masterId,
                wavId, wavVersion, wavSha, flacId, flacVersion, flacSha,
                reportId, reportVersion, reportSha, reportLufs, reportPeak, sourceVersions);
    }

    private static Uploaded uploadAndAssertProductRegistration(int port, String tenant, String principal,
            String ownerToken, String productRegistrarSubject, String run, LicensedInput input, String contentType)
            throws Exception {
        Uploaded uploaded = uploadRaw(port, tenant, principal, ownerToken, run, input.catalogEntryId(),
                input.fileName(), input.bytes(), input, contentType);
        assertThat(uploaded.sha256()).isEqualTo(input.preparedSha256());
        JsonNode rights = rightsList(port, tenant, ownerToken, uploaded.artifactId(), uploaded.versionId());
        assertProductAutoIngestionRights(rights, input, uploaded, principal, productRegistrarSubject);
        return uploaded;
    }

    private static void assertProductAutoIngestionRights(JsonNode rights, LicensedInput input,
            Uploaded uploaded, String ownerPrincipal, String productRegistrarSubject) {
        assertThat(rights.path("attestations")).as("upload completion records the exact catalog grant").hasSize(1);
        JsonNode attestation = rights.path("attestations").get(0);
        assertVerifiedLicense(attestation, input, uploaded, ownerPrincipal, false, productRegistrarSubject);
        assertThat(rights.path("processingAdmissionByPurpose").path(input.purpose()).path("verdict").asString())
                .as("the exact product license admits %s", input.purpose()).isEqualTo("ADMITTED");
    }

    private static void assertProductRevokedReadback(JsonNode rights, LicensedInput input,
            String artifactId, String versionId, String sha256, String ownerPrincipal,
            String productRegistrarSubject) {
        assertThat(rights.path("attestations")).hasSize(1);
        JsonNode attestation = rights.path("attestations").get(0);
        assertThat(attestation.path("attestationId").asString()).isNotBlank();
        assertThat(attestation.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
        assertThat(attestation.path("attestingPrincipalId").asString()).isEqualTo(
                MediaVerifiedIdentityContracts.oidcPrincipalId(requiredEnvironment("MEDIA_OIDC_ISSUER"),
                        productRegistrarSubject));
        assertThat(attestation.path("attestingPrincipalId").asString()).isNotEqualTo(ownerPrincipal);
        assertThat(attestation.path("artifactId").asString()).isEqualTo(artifactId);
        assertThat(attestation.path("artifactVersionId").asString()).isEqualTo(versionId);
        assertThat(attestation.path("contentSha256").asString()).isEqualTo(sha256);
        assertThat(attestation.path("status").asString()).isEqualTo("REVOKED");
        assertThat(attestation.path("licenseProvenance").path("catalogEntryId").asString())
                .isEqualTo(input.catalogEntryId());
        assertThat(attestation.path("licenseProvenance").path("catalogVersion").asString())
                .isEqualTo(input.catalogVersion());
    }

    private static Uploaded uploadAndRegister(int port, String tenant, String principal, String ownerToken,
                                              String registrarToken, String run, LicensedInput input) throws Exception {
        return uploadAndRegister(port, tenant, principal, ownerToken, registrarToken, run, input, "audio/wav");
    }

    private static Uploaded uploadAndRegister(int port, String tenant, String principal, String ownerToken,
                                              String registrarToken, String run, LicensedInput input,
                                              String contentType) throws Exception {
        Uploaded uploaded = uploadRaw(port, tenant, principal, ownerToken, run, input.catalogEntryId(),
                input.fileName(), input.bytes(), input, contentType);
        assertThat(uploaded.sha256()).isEqualTo(input.preparedSha256());
        HttpResponse<String> humanAttestation = send(port, tenant, ownerToken, "POST",
                "/dev/v1/rights/attestations", JSON.writeValueAsString(Map.of(
                        "artifactId", uploaded.artifactId(),
                        "artifactVersionId", uploaded.versionId(),
                        "statementKind", "MEDIA_RIGHTS",
                        "scopes", List.of("PROCESSING"),
                        "basis", "TEST: ingester must not create a human rights declaration")));
        assertThat(humanAttestation.statusCode())
                .as("the licensed-source ingester cannot create a human PROCESSING declaration")
                .isEqualTo(403);
        assertThat(JSON.readTree(humanAttestation.body()).path("error").path("code").asString())
                .as("the request is rejected by the ingester/human-attester boundary")
                .isEqualTo("HUMAN_ATTESTER_REQUIRED");
        assertThat(rightsList(port, tenant, ownerToken, uploaded.artifactId(), uploaded.versionId())
                .path("attestations").size())
                .as("a denied human attestation attempt creates no rights row")
                .isZero();
        HttpResponse<String> inputRegistration = send(port, tenant, ownerToken, "POST", LICENSE_REGISTRATIONS,
                JSON.writeValueAsString(registrationBody(input, uploaded)));
        assertThat(inputRegistration.statusCode()).as("the ingester cannot register its own license").isEqualTo(403);
        assertThat(rightsList(port, tenant, ownerToken, uploaded.artifactId(), uploaded.versionId())
                .path("attestations").size())
                .as("a denied registration by the ingester creates no rights row")
                .isZero();
        JsonNode attestation = post(port, tenant, registrarToken, LICENSE_REGISTRATIONS,
                registrationBody(input, uploaded), 201);
        assertVerifiedLicense(attestation, input, uploaded, principal, false);
        JsonNode replay = post(port, tenant, registrarToken, LICENSE_REGISTRATIONS,
                registrationBody(input, uploaded), 200);
        assertVerifiedLicense(replay, input, uploaded, principal, true);
        JsonNode persisted = rightsList(port, tenant, ownerToken, uploaded.artifactId(), uploaded.versionId());
        assertThat(persisted.path("attestations")).hasSize(1);
        assertThat(persisted.path("attestations").get(0).path("attestationId").asString())
                .isEqualTo(attestation.path("attestationId").asString());
        assertThat(persisted.path("processingAdmissionByPurpose").path(input.purpose()).path("verdict").asString())
                .isEqualTo("ADMITTED");
        return uploaded;
    }

    private static void assertVerifiedLicense(JsonNode attestation, LicensedInput input,
            Uploaded uploaded, String ownerPrincipal, boolean replay) {
        assertVerifiedLicense(attestation, input, uploaded, ownerPrincipal, replay,
                requiredEnvironment("MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT"));
    }

    private static void assertVerifiedLicense(JsonNode attestation, LicensedInput input,
            Uploaded uploaded, String ownerPrincipal, boolean replay, String registrarSubject) {
        assertThat(attestation.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
        assertThat(attestation.path("replayed").asBoolean()).isEqualTo(replay);
        assertThat(attestation.path("attestationId").asString()).isNotBlank();
        assertThat(attestation.path("attestingPrincipalId").asString()).isEqualTo(
                MediaVerifiedIdentityContracts.oidcPrincipalId(requiredEnvironment("MEDIA_OIDC_ISSUER"),
                        registrarSubject));
        assertThat(attestation.path("attestingPrincipalId").asString()).isNotEqualTo(ownerPrincipal);
        assertThat(attestation.path("artifactId").asString()).isEqualTo(uploaded.artifactId());
        assertThat(attestation.path("artifactVersionId").asString()).isEqualTo(uploaded.versionId());
        assertThat(attestation.path("contentSha256").asString()).isEqualTo(input.preparedSha256());
        assertThat(attestation.path("scopes").toString()).contains("PROCESSING");
        assertThat(attestation.path("status").asString()).isEqualTo("NOT_REQUIRED_TO_CONFIRM");
        assertThat(attestation.path("confirmation").isNull()).isTrue();
        assertThat(attestation.path("revocation").isNull()).isTrue();
        assertThat(attestation.path("requiresSecondPersonConfirmation").asBoolean()).isFalse();
        JsonNode provenance = attestation.path("licenseProvenance");
        assertThat(provenance.path("catalogEntryId").asString()).isEqualTo(input.catalogEntryId());
        assertThat(provenance.path("catalogVersion").asString()).isEqualTo(input.catalogVersion());
        assertThat(provenance.path("artifactOwnerPrincipalId").asString()).isEqualTo(ownerPrincipal);
        assertThat(provenance.path("workspaceId").asString())
                .isEqualTo(MediaDevProjectTimelineRuntime.developmentWorkspaceId("media-local", ownerPrincipal));
        assertThat(provenance.path("sourceOwner").asString()).isEqualTo(input.sourceOwner());
        assertThat(provenance.path("sourceUrl").asString()).isEqualTo(input.sourceUrl());
        assertThat(provenance.path("publisher").asString()).isEqualTo(input.publisher());
        assertThat(provenance.path("licenseId").asString()).isEqualTo(input.licenseId());
        assertThat(provenance.path("licenseVersion").asString()).isEqualTo(input.licenseVersion());
        assertThat(provenance.path("allowedProcessingPurposes").toString()).contains(input.purpose());
        assertThat(provenance.path("upstreamAssetSha256").asString()).isEqualTo(input.upstreamAssetSha256());
        assertThat(provenance.path("upstreamArchiveSha256").asString()).isEqualTo(input.upstreamArchiveSha256());
        assertThat(provenance.path("upstreamFileSha256s").toString()).contains(input.upstreamFileSha256());
        assertThat(provenance.path("preparedArtifactSha256").asString()).isEqualTo(input.preparedSha256());
        assertThat(provenance.path("verificationEvidenceRef").asString()).isEqualTo(input.evidenceRef());
        assertThat(provenance.path("verificationEvidenceSha256").asString()).isEqualTo(input.evidenceSha256());
        assertThat(provenance.path("requiredAttribution").asString()).isEqualTo(input.requiredAttribution());
    }

    private static Map<String, Object> registrationBody(LicensedInput input, Uploaded uploaded) {
        return Map.of("catalogEntryId", input.catalogEntryId(), "artifactId", uploaded.artifactId(),
                "artifactVersionId", uploaded.versionId());
    }

    private static J10Result runJ10(String run, int port, String tenant, String principal, String ownerToken,
                                    String registrarToken, String bucket, LicensedInput input) throws Exception {
        Uploaded source = uploadAndRegister(port, tenant, principal, ownerToken, registrarToken, run, input, "image/png");
        assertThat(source.sha256()).isEqualTo(input.preparedSha256());
        assertThat(s3Bytes(LOCALSTACK, bucket, storedArtifact(POSTGRES, tenant, principal, source.artifactId())))
                .as("the exact published BBB source frame is in S3").isEqualTo(input.bytes());
        JsonNode sourceRights = rightsList(port, tenant, ownerToken, source.artifactId(), source.versionId());
        assertThat(sourceRights.path("processingAdmissionByPurpose").path(REFERENCE_SET_PURPOSE)
                .path("verdict").asString()).isEqualTo("ADMITTED");
        assertThat(sourceRights.path("processingAdmissionByPurpose").path(REFERENCE_RUN_PURPOSE)
                .path("verdict").asString()).isEqualTo("ADMITTED");
        assertThat(sourceRights.path("processingAdmissionByPurpose").size())
                .as("the source grant is limited to reference-set creation and reference-scene execution")
                .isEqualTo(2);

        long beforeWrongPurpose = artifactCount(POSTGRES, tenant, principal);
        Map<String, Object> wrongPurposeRequest = new LinkedHashMap<>();
        wrongPurposeRequest.put("requestId", "j10-wrong-purpose-" + run);
        wrongPurposeRequest.put("lineageId", "j10-wrong-purpose-" + run);
        wrongPurposeRequest.put("artifactId", source.artifactId());
        wrongPurposeRequest.put("artifactVersionId", source.versionId());
        wrongPurposeRequest.put("comparisonBasis", "SOURCE_RELATIVE_ENCODING_FIDELITY");
        wrongPurposeRequest.put("target", Map.of("type", "MIN_BYTES_AT_QUALITY", "metric", "ssim", "minQuality", 0.95));
        wrongPurposeRequest.put("search", Map.of("crfMin", 12, "crfMax", 45, "maxAttempts", 1));
        HttpResponse<String> wrongPurpose = send(port, tenant, ownerToken, "POST", "/dev/v1/quality/optimizations",
                JSON.writeValueAsString(wrongPurposeRequest));
        assertThat(wrongPurpose.statusCode()).as(wrongPurpose.body()).isEqualTo(403);
        JsonNode wrongPurposeError = JSON.readTree(wrongPurpose.body()).path("error");
        assertThat(wrongPurposeError.path("code").asString()).isEqualTo("RIGHTS_DENIED");
        assertThat(wrongPurposeError.path("details").path("reasons").toString())
                .contains("LICENSE_PURPOSE_NOT_ALLOWED");
        assertThat(artifactCount(POSTGRES, tenant, principal)).isEqualTo(beforeWrongPurpose);

        String referenceSetRequestId = "j10-bbb-reference-set-" + run;
        Map<String, Object> reference = Map.of("referenceId", "bbb-frame-02401",
                "artifactId", source.artifactId(), "artifactVersionId", source.versionId());
        Map<String, Object> setRequest = new LinkedHashMap<>();
        setRequest.put("requestId", referenceSetRequestId);
        setRequest.put("name", "Big Buck Bunny licensed reference frame");
        setRequest.put("references", List.of(reference));
        JsonNode set = post(port, tenant, ownerToken, REFERENCE_SETS, setRequest, 201);
        String setId = set.path("referenceSetId").asString();
        assertThat(set.path("document").path("references").get(0).path("rights").path("verdict").asString())
                .isEqualTo("ADMITTED");

        long beforeModel = artifactCount(POSTGRES, tenant, principal);
        Map<String, Object> modelRequest = Map.of("requestId", "j10-model-" + run, "mode", "MODEL",
                "seed", 20261213L, "prompt", "a rabbit in a forest");
        HttpResponse<String> model = send(port, tenant, ownerToken, "POST", REFERENCE_RUNS,
                JSON.writeValueAsString(modelRequest));
        assertThat(model.statusCode()).as(model.body()).isEqualTo(503);
        JsonNode modelError = JSON.readTree(model.body()).path("error");
        assertThat(modelError.path("code").asString()).isEqualTo("MODEL_UNAVAILABLE");
        assertThat(modelError.path("details").path("artifactsCreated").asInt()).isZero();
        assertThat(modelError.path("details").path("fallback").asString()).isEqualTo("NONE");
        assertThat(artifactCount(POSTGRES, tenant, principal)).isEqualTo(beforeModel);

        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("palette", List.of("#101828", "#334155", "#FACC15"));
        parameters.put("subject", Map.of("referenceId", "bbb-frame-02401", "height", 0.5));
        parameters.put("sparkles", 12);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("requestId", "j10-bbb-template-" + run);
        request.put("mode", "TEMPLATE");
        request.put("referenceSetId", setId);
        request.put("template", Map.of("id", "product-spotlight", "version", 1));
        request.put("seed", 20261213L);
        request.put("sceneCount", 2);
        request.put("parameters", parameters);
        JsonNode created = post(port, tenant, ownerToken, REFERENCE_RUNS, request, 201);
        assertThat(created.path("outcome").asString()).isEqualTo("CONTINUITY_PASSED");
        assertThat(created.path("manifest").path("generator").path("kind").asString()).isEqualTo("AUTHORED_TEMPLATE");
        assertThat(created.path("manifest").path("generator").path("seed").asLong()).isEqualTo(20261213L);
        assertThat(created.path("manifest").path("references").get(0).path("artifactId").asString())
                .isEqualTo(source.artifactId());
        assertThat(created.path("manifest").path("references").get(0).path("artifactVersionId").asString())
                .isEqualTo(source.versionId());
        assertThat(created.path("scenes")).hasSize(2);

        List<LicensedVersion> outputs = new ArrayList<>();
        for (int index = 0; index < created.path("scenes").size(); index++) {
            JsonNode scene = created.path("scenes").get(index);
            String artifactId = scene.path("artifactId").asString();
            String versionId = scene.path("artifactVersionId").asString();
            String sha = scene.path("sha256").asString();
            assertThat(scene.path("contentType").asString()).isEqualTo("image/png");
            JsonNode manifestScene = created.path("manifest").path("scenes").get(index);
            byte[] stored = s3Bytes(LOCALSTACK, bucket, storedArtifact(POSTGRES, tenant, principal, artifactId));
            assertThat(sha256(stored)).isEqualTo(sha);
            BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(stored));
            assertThat(decoded).isNotNull();
            assertThat(decoded.getWidth()).isEqualTo(320);
            assertThat(decoded.getHeight()).isEqualTo(180);
            assertThat(exactContent(port, tenant, ownerToken, artifactId, versionId, sha, "image/png"))
                    .isEqualTo(stored);
            assertJ10DerivedLicenseRights(port, tenant, ownerToken, artifactId, versionId, sha,
                    manifestScene.path("canonicalPngSha256").asString(), source, input);
            assertThat(manifestScene.path("derivedLicense").path("status").asString()).isEqualTo("ADMITTED");
            assertThat(manifestScene.path("derivedLicense").path("requiredAttribution").asString())
                    .isEqualTo(BBB_J10_ATTRIBUTION);
            outputs.add(new LicensedVersion("j10-scene-" + index, artifactId, versionId, sha));
        }

        long afterRun = artifactCount(POSTGRES, tenant, principal);
        JsonNode replay = post(port, tenant, ownerToken, REFERENCE_RUNS, request, 200);
        assertThat(replay.path("runId").asString()).isEqualTo(created.path("runId").asString());
        assertThat(replay.path("replayed").asBoolean()).isTrue();
        assertThat(artifactCount(POSTGRES, tenant, principal)).isEqualTo(afterRun);
        JsonNode regenerated = post(port, tenant, ownerToken,
                REFERENCE_RUNS + "/" + encodePath(created.path("runId").asString()) + "/regenerations", Map.of(), 200);
        assertThat(regenerated.path("byteIdentical").asBoolean()).isTrue();
        assertThat(regenerated.path("artifactsCreated").asInt()).isZero();
        assertThat(artifactCount(POSTGRES, tenant, principal)).isEqualTo(afterRun);
        return new J10Result(setId, source, request, created.path("runId").asString(), List.copyOf(outputs));
    }

    private static void verifyJ10AfterRestart(int port, String tenant, String principal, String ownerToken,
                                              String bucket, J10Result j10, LicensedInput input) throws Exception {
        JsonNode sourceRights = rightsList(port, tenant, ownerToken, j10.source().artifactId(), j10.source().versionId());
        assertThat(sourceRights.path("attestations")).hasSize(1);
        JsonNode direct = sourceRights.path("attestations").get(0);
        assertThat(direct.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
        assertThat(direct.path("licenseProvenance").path("requiredAttribution").asString())
                .isEqualTo(BBB_J10_ATTRIBUTION);
        for (String purpose : List.of(REFERENCE_SET_PURPOSE, REFERENCE_RUN_PURPOSE)) {
            assertThat(sourceRights.path("processingAdmissionByPurpose").path(purpose).path("verdict").asString())
                    .isEqualTo("ADMITTED");
        }
        byte[] inputBytes = s3Bytes(LOCALSTACK, bucket,
                storedArtifact(POSTGRES, tenant, principal, j10.source().artifactId()));
        assertThat(inputBytes).isEqualTo(input.bytes());
        assertThat(exactContent(port, tenant, ownerToken, j10.source().artifactId(), j10.source().versionId(),
                j10.source().sha256(), "image/png")).isEqualTo(input.bytes());
        get(port, tenant, ownerToken, REFERENCE_SETS + "/" + encodePath(j10.referenceSetId()), 200);
        long beforeReplay = artifactCount(POSTGRES, tenant, principal);
        JsonNode replay = post(port, tenant, ownerToken, REFERENCE_RUNS, j10.runRequest(), 200);
        assertThat(replay.path("runId").asString()).isEqualTo(j10.runId());
        assertThat(replay.path("replayed").asBoolean()).isTrue();
        assertThat(artifactCount(POSTGRES, tenant, principal))
                .as("the same run request after launcher restart adds no scene or manifest artifacts")
                .isEqualTo(beforeReplay);
        JsonNode reopened = get(port, tenant, ownerToken, REFERENCE_RUNS + "/" + encodePath(j10.runId()), 200);
        assertThat(reopened.path("manifest").path("generator").path("seed").asLong()).isEqualTo(20261213L);
        for (int index = 0; index < j10.scenes().size(); index++) {
            LicensedVersion output = j10.scenes().get(index);
            byte[] stored = s3Bytes(LOCALSTACK, bucket,
                    storedArtifact(POSTGRES, tenant, principal, output.artifactId()));
            assertThat(sha256(stored)).isEqualTo(output.sha256());
            assertThat(exactContent(port, tenant, ownerToken, output.artifactId(), output.versionId(),
                    output.sha256(), "image/png")).isEqualTo(stored);
            assertJ10DerivedLicenseRights(port, tenant, ownerToken, output.artifactId(), output.versionId(),
                    output.sha256(), reopened.path("manifest").path("scenes").get(index)
                            .path("canonicalPngSha256").asString(), j10.source(), input);
        }
    }

    private static void assertJ10DerivedLicenseRights(int port, String tenant, String ownerToken,
            String outputArtifactId, String outputVersionId, String outputSha, String canonicalSha, Uploaded source,
            LicensedInput input) throws Exception {
        JsonNode rights = rightsList(port, tenant, ownerToken, outputArtifactId, outputVersionId);
        assertThat(rights.path("attestations")).hasSize(1);
        JsonNode derived = rights.path("attestations").get(0);
        assertThat(derived.path("origin").asString()).isEqualTo("DERIVED_LICENSE");
        assertThat(derived.path("artifactId").asString()).isEqualTo(outputArtifactId);
        assertThat(derived.path("artifactVersionId").asString()).isEqualTo(outputVersionId);
        assertThat(derived.path("contentSha256").asString()).isEqualTo(outputSha);
        JsonNode provenance = derived.path("derivedLicenseProvenance");
        assertThat(provenance.path("transformOperation").asString()).isEqualTo(REFERENCE_RUN_PURPOSE);
        assertThat(provenance.path("requiredAttribution").asString()).isEqualTo(BBB_J10_ATTRIBUTION);
        assertThat(provenance.path("allowedProcessingPurposes")).hasSize(2);
        assertThat(provenance.path("allowedProcessingPurposes").toString())
                .contains(REFERENCE_SET_PURPOSE).contains(REFERENCE_RUN_PURPOSE);
        assertThat(rights.path("processingAdmissionByPurpose").path(REFERENCE_RUN_PURPOSE)
                .path("verdict").asString()).isEqualTo("ADMITTED");
        JsonNode parents = provenance.path("parents");
        assertThat(parents).hasSize(1);
        JsonNode parent = parents.get(0);
        assertThat(parent.path("artifactId").asString()).isEqualTo(source.artifactId());
        assertThat(parent.path("artifactVersionId").asString()).isEqualTo(source.versionId());
        assertThat(parent.path("contentSha256").asString()).isEqualTo(input.preparedSha256());
        assertThat(parent.path("licenseProvenance").path("catalogEntryId").asString())
                .isEqualTo(input.catalogEntryId());
        assertThat(parent.path("licenseProvenance").path("sourceOwner").asString()).isEqualTo("Blender Foundation");
        assertThat(parent.path("licenseProvenance").path("publisher").asString()).isEqualTo("Xiph.org");
        assertThat(parent.path("licenseProvenance").path("licenseId").asString()).isEqualTo("CC-BY-3.0");
        assertThat(parent.path("requiredAttribution").asString()).isEqualTo(BBB_J10_ATTRIBUTION);
        JsonNode parameters = JSON.readTree(provenance.path("parametersJson").asString());
        assertThat(parameters.path("operation").asString()).isEqualTo(REFERENCE_RUN_PURPOSE);
        assertThat(parameters.path("seed").asLong()).isEqualTo(20261213L);
        assertThat(parameters.path("templateId").asString()).isEqualTo("product-spotlight");
        assertThat(parameters.path("templateVersion").asInt()).isEqualTo(1);
        assertThat(parameters.path("canonicalPngSha256").asString()).isEqualTo(canonicalSha);
        assertThat(parameters.path("output").path("sha256").asString()).isEqualTo(outputSha);
        assertThat(provenance.path("provenanceSha256").asString())
                .isEqualTo(sha256(provenance.path("parametersJson").asString().getBytes(StandardCharsets.UTF_8)));
    }

    private static Uploaded uploadRaw(int port, String tenant, String principal, String token, String run,
                                      String key, String fileName, byte[] bytes) throws Exception {
        return uploadRaw(port, tenant, principal, token, run, key, fileName, bytes, null);
    }

    private static Uploaded uploadRaw(int port, String tenant, String principal, String token, String run,
                                      String key, String fileName, byte[] bytes, LicensedInput input) throws Exception {
        return uploadRaw(port, tenant, principal, token, run, key, fileName, bytes, input, "audio/wav");
    }

    private static Uploaded uploadRaw(int port, String tenant, String principal, String token, String run,
                                      String key, String fileName, byte[] bytes, LicensedInput input,
                                      String contentType) throws Exception {
        String sha = sha256(bytes);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("scope", "DEV_ONLY");
        metadata.put("fixture", "licensed-source-journey-input");
        metadata.put("fixtureRun", run);
        metadata.put("preparedSha256", sha);
        if (input != null) {
            metadata.put("sourcePack", input.pack());
            metadata.put("catalogEntryId", input.catalogEntryId());
            metadata.put("sourceUrl", input.sourceUrl());
            metadata.put("sourceFileSha256", input.upstreamFileSha256());
            metadata.put("upstreamArchiveSha256", input.upstreamArchiveSha256());
            metadata.put("licenseId", input.licenseId());
            metadata.put("licenseVersion", input.licenseVersion());
        }
        Map<String, Object> request = Map.of(
                "tenantId", tenant,
                "principalId", principal,
                "fileName", fileName,
                "contentType", contentType,
                "expectedSizeBytes", bytes.length,
                "expectedSha256", sha,
                "classification", "INTERNAL",
                "retention", "P30D",
                "metadata", metadata);
        HttpResponse<String> begun = sendUploadRequest(port, tenant, token, "/api/v1/artifacts/uploads",
                "POST", JSON.writeValueAsString(request), "licensed-audio-" + run + "-" + key);
        assertThat(begun.statusCode()).as("begin upload: %s", begun.body()).isEqualTo(201);
        String uploadId = JSON.readTree(begun.body()).path("uploadId").asString();
        HttpResponse<String> chunk = sendUploadRequest(port, tenant, token,
                "/api/v1/artifacts/uploads/" + encodePath(uploadId) + "/chunks/0", "PUT", bytes, null);
        assertThat(chunk.statusCode()).as("append upload chunk: %s", chunk.body()).isEqualTo(200);
        HttpResponse<String> completed = sendUploadRequest(port, tenant, token,
                "/api/v1/artifacts/uploads/" + encodePath(uploadId) + "/complete", "POST", "", null);
        assertThat(completed.statusCode()).as("complete upload: %s", completed.body()).isEqualTo(201);
        String artifactId = JSON.readTree(completed.body()).path("artifactId").asString();
        StoredArtifact stored = storedArtifact(POSTGRES, tenant, principal, artifactId);
        assertThat(stored.sha256()).isEqualTo(sha);
        assertThat(stored.contentType()).isEqualTo(contentType);
        return new Uploaded(input, artifactId, stored.versionId(), sha);
    }

    private static HttpResponse<String> sendUploadRequest(int port, String tenant, String token, String path,
                                                          String method, Object body, String idempotencyKey)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token).header("X-Tenant-Id", tenant);
        if (body instanceof byte[] bytes) {
            request.header("Content-Type", "application/octet-stream")
                    .method(method, HttpRequest.BodyPublishers.ofByteArray(bytes));
        } else if (body != null) {
            request.header("Content-Type", "application/json");
            if (idempotencyKey != null) request.header("Idempotency-Key", idempotencyKey);
            request.method(method, HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
        } else {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode rightsList(int port, String tenant, String token, String artifactId, String version)
            throws Exception {
        return get(port, tenant, token, "/dev/v1/rights/artifacts/" + encodePath(artifactId) + "/versions/"
                + encodePath(version) + "/attestations", 200);
    }

    private static byte[] exactContent(int port, String tenant, String token, String artifactId, String version,
                                       String sha, String contentType) throws Exception {
        String path = "/dev/v1/artifacts/" + encodePath(artifactId) + "/content?versionId="
                + encodeQuery(version) + "&version=" + encodeQuery("sha256:" + sha);
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token).header("X-Tenant-Id", tenant)
                .timeout(Duration.ofSeconds(20)).GET().build();
        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).as("version-pinned content read: %s", path).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).contains(contentType);
        assertThat(sha256(response.body())).isEqualTo(sha);
        return response.body();
    }

    private static List<LicensedInput> j07Inputs(Path repo) throws Exception {
        Path directory = repo.resolve("examples/media-reference-pack/j07-licensed-kenney-v1");
        JsonNode manifest = JSON.readTree(Files.readString(directory.resolve("manifest.json")));
        JsonNode license = manifest.path("license");
        JsonNode upstream = manifest.path("upstream");
        String evidenceRef = "examples/media-reference-pack/j07-licensed-kenney-v1/"
                + license.path("licenseTextPath").asString();
        String evidenceSha = license.path("licenseTextSha256").asString();
        verifyDigest(repo.resolve(evidenceRef), evidenceSha);
        String sourceSha = upstream.path("upstreamFileSha256").asString();
        String sourcePath = "examples/media-reference-pack/j07-licensed-kenney-v1/sources/music-jingles-preview.ogg";
        verifyDigest(repo.resolve(sourcePath), sourceSha);
        assertThat(manifest.path("provenance").path("sourceFileSha256").asString()).isEqualTo(sourceSha);
        List<LicensedInput> inputs = new ArrayList<>();
        for (JsonNode file : manifest.path("files")) {
            String role = file.path("path").asString();
            String catalogId = "kenney-music-jingles-j07-" + role.replace(".wav", "");
            Path relative = Path.of("examples/media-reference-pack/j07-licensed-kenney-v1").resolve(role);
            byte[] bytes = Files.readAllBytes(repo.resolve(relative));
            String preparedSha = file.path("sha256").asString();
            assertThat(sha256(bytes)).as("prepared J-07 bytes %s", role).isEqualTo(preparedSha);
            String sourceOwner = sourceOwnerFromPublisher(upstream.path("publisher").asString());
            inputs.add(new LicensedInput(catalogId, licenseCatalogVersion(catalogId), RESTORATION_PURPOSE,
                    "music-jingles", relative.toString(), role, preparedSha,
                    upstream.path("upstreamFileSha256").asString(),
                    upstream.path("upstreamFileSha256").asString(), upstream.path("archiveSha256").asString(),
                    sourceOwner, "Kenney", upstream.path("url").asString(),
                    license.path("id").asString(), license.path("version").asString(), evidenceRef,
                    "", 0.0, evidenceSha, bytes));
        }
        return inputs;
    }

    private static List<LicensedInput> j17Inputs(Path repo) throws Exception {
        Path directory = repo.resolve("examples/media-reference-pack/j17-licensed-kenney-v1");
        JsonNode manifest = JSON.readTree(Files.readString(directory.resolve("manifest.json")));
        JsonNode provenance = manifest.path("provenance");
        List<LicensedInput> inputs = new ArrayList<>();
        for (JsonNode stem : manifest.path("stems")) {
            JsonNode source = stem.path("source");
            String pack = source.path("pack").asString();
            JsonNode license = null;
            for (JsonNode candidate : manifest.path("licenses")) {
                if (candidate.path("pack").asString().equals(pack)) { license = candidate; break; }
            }
            assertThat(license).as("license evidence entry for J-17 pack %s", pack).isNotNull();
            String fileName = stem.path("path").asString();
            Path relative = Path.of("examples/media-reference-pack/j17-licensed-kenney-v1").resolve(fileName);
            byte[] bytes = Files.readAllBytes(repo.resolve(relative));
            String preparedSha = stem.path("sha256").asString();
            assertThat(sha256(bytes)).as("prepared J-17 bytes %s", fileName).isEqualTo(preparedSha);
            String sourcePath = "examples/media-reference-pack/j17-licensed-kenney-v1/sources/"
                    + source.path("asset").asString();
            verifyDigest(repo.resolve(sourcePath), source.path("fileSha256").asString());
            String evidenceRef = "examples/media-reference-pack/j17-licensed-kenney-v1/"
                    + license.path("licenseTextPath").asString();
            String evidenceSha = license.path("licenseTextSha256").asString();
            verifyDigest(repo.resolve(evidenceRef), evidenceSha);
            String catalogId = "kenney-" + pack + "-j17-" + stem.path("role").asString();
            String sourceOwner = sourceOwnerFromPublisher(provenance.path("publisher").asString());
            inputs.add(new LicensedInput(catalogId, licenseCatalogVersion(catalogId), MASTER_PURPOSE, pack,
                    relative.toString(), fileName,
                    preparedSha, source.path("fileSha256").asString(), source.path("fileSha256").asString(),
                    source.path("archiveSha256").asString(), sourceOwner, "Kenney",
                    source.path("sourceUrl").asString(), license.path("id").asString(),
                    license.path("version").asString(), evidenceRef, "", stem.path("gainDb").asDouble(),
                    evidenceSha, bytes));
        }
        return inputs;
    }

    private static List<LicensedInput> j18Inputs(Path repo) throws Exception {
        Path directory = repo.resolve("examples/media-reference-pack/j18-licensed-v1/prepared");
        JsonNode manifest = JSON.readTree(Files.readString(directory.resolve("manifest.json")));
        assertThat(manifest.path("acceptance").asString()).startsWith("PREPARED_ONLY;");
        assertThat(manifest.path("sourceRightsStatus").asString())
                .isEqualTo("PUBLISHER_LICENSE_BASIS_VERIFIED; EXACT_MEDIA_REGISTRATION_NOT_PERFORMED");
        assertThat(manifest.path("ownerAuthoredOverlay").path("status").asString()).isEqualTo("NOT_PROVIDED");
        assertThat(manifest.path("humanVoiceOrRecording").asString()).isEqualTo("NONE");
        Set<String> expected = Set.of(
                "video-a.mp4", "video-b.mp4", "music-jingle.wav", "digital-tone.wav", "captions.vtt");
        List<LicensedInput> inputs = new ArrayList<>();
        for (JsonNode file : manifest.path("files")) {
            String fileName = file.path("path").asString();
            assertThat(expected).contains(fileName);
            assertThat(file.path("registration").asString()).isEqualTo("NOT_PERFORMED");
            Path prepared = directory.resolve(fileName);
            byte[] bytes = Files.readAllBytes(prepared);
            String preparedSha = sha256(bytes);
            assertThat(preparedSha).as("exact prepared J-18 bytes %s", fileName)
                    .isEqualTo(file.path("sha256").asString());

            JsonNode license = file.path("license");
            String upstreamAssetSha = license.has("sourceSha256")
                    ? license.path("sourceSha256").asString()
                    : license.has("sourceChecksumManifestSha256")
                            ? license.path("sourceChecksumManifestSha256").asString()
                            : license.path("upstreamAssetSha256").asString();
            JsonNode upstreamFiles = license.has("frameSha256s") ? license.path("frameSha256s")
                    : license.has("upstreamFrameSha256s") ? license.path("upstreamFrameSha256s") : null;
            String upstreamFileSha = upstreamFiles != null
                    ? upstreamFiles.get(0).asString() : license.path("sourceSha256").asString();
            String evidenceSha = license.has("licenseEvidenceSha256")
                    ? license.path("licenseEvidenceSha256").asString()
                    : license.has("evidenceSha256") ? license.path("evidenceSha256").asString()
                    : manifest.path("attributionFileSha256").asString();
            String evidenceRef = license.has("licenseEvidencePath")
                    ? "repo:" + license.path("licenseEvidencePath").asString()
                    : license.has("evidence")
                            ? license.path("creatorLicenseStatementUrl").asString() + ";repo:"
                                    + license.path("evidence").asString()
                            : "https://peach.blender.org/about/;repo:"
                                    + "examples/media-reference-pack/j18-licensed-v1/prepared/ATTRIBUTION.txt";
            String sourceUrl = license.has("sourceUrl") ? license.path("sourceUrl").asString()
                    : license.has("sourceSequenceUrl") ? license.path("sourceSequenceUrl").asString()
                    : license.path("sourceUrls").get(0).asString();
            String attribution = license.has("attribution") ? license.path("attribution").asString()
                    : license.path("requiredAttribution").asString();
            inputs.add(new LicensedInput(file.path("proposedCatalogEntryId").asString(),
                    licenseCatalogVersion(file.path("proposedCatalogEntryId").asString()), J18_RENDER_PURPOSE,
                    "j18-licensed-v1", "examples/media-reference-pack/j18-licensed-v1/prepared/" + fileName,
                    fileName, preparedSha, upstreamAssetSha, upstreamFileSha, "",
                    license.path("sourceOwner").asString(), license.path("publisher").asString(), sourceUrl,
                    license.path("licenseId").asString(), license.path("licenseVersion").asString(), evidenceRef,
                    attribution, 0.0, evidenceSha, bytes));
        }
        assertThat(inputs).hasSize(expected.size());
        assertThat(inputs.stream().map(LicensedInput::fileName).toList())
                .containsExactlyInAnyOrderElementsOf(expected);
        return List.copyOf(inputs);
    }

    private static List<Uploaded> registerJ18Candidates(String run, int port, String tenant, String principal,
            String ownerToken, String registrarToken, String bucket, List<LicensedInput> inputs) throws Exception {
        List<Uploaded> uploaded = new ArrayList<>();
        for (LicensedInput input : inputs) {
            Uploaded source = uploadAndRegister(port, tenant, principal, ownerToken, registrarToken, run, input,
                    j18ContentType(input.fileName()));
            assertThat(s3Bytes(LOCALSTACK, bucket,
                    storedArtifact(POSTGRES, tenant, principal, source.artifactId()))).isEqualTo(input.bytes());
            JsonNode rights = rightsList(port, tenant, ownerToken, source.artifactId(), source.versionId());
            assertJ18LicensedRights(rights, input, source);
            assertJ18LicensedSourceRecord(POSTGRES, tenant, principal, source, workspaceFor(tenant, principal),
                    rights.path("attestations").get(0).path("attestationId").asString());
            uploaded.add(source);
        }
        return List.copyOf(uploaded);
    }

    private static void verifyJ18AfterRestart(int port, String tenant, String principal, String ownerToken,
            String registrarToken, String bucket, List<Uploaded> uploaded) throws Exception {
        for (Uploaded source : uploaded) {
            LicensedInput input = source.input();
            JsonNode rights = rightsList(port, tenant, ownerToken, source.artifactId(), source.versionId());
            assertJ18LicensedRights(rights, input, source);
            String attestationId = rights.path("attestations").get(0).path("attestationId").asString();
            assertJ18LicensedSourceRecord(POSTGRES, tenant, principal, source,
                    workspaceFor(tenant, principal), attestationId);
            assertThat(s3Bytes(LOCALSTACK, bucket,
                    storedArtifact(POSTGRES, tenant, principal, source.artifactId()))).isEqualTo(input.bytes());
            assertThat(exactContent(port, tenant, ownerToken, source.artifactId(), source.versionId(), source.sha256(),
                    j18ContentType(input.fileName()))).isEqualTo(input.bytes());

            JsonNode replay = post(port, tenant, registrarToken, LICENSE_REGISTRATIONS,
                    registrationBody(input, source), 200);
            assertVerifiedLicense(replay, input, source, principal, true);
            assertThat(replay.path("attestationId").asString()).isEqualTo(attestationId);
            assertThat(rightsList(port, tenant, ownerToken, source.artifactId(), source.versionId())
                    .path("attestations")).hasSize(1);
        }
    }

    private static void assertJ18LicensedRights(JsonNode rights, LicensedInput input, Uploaded uploaded) {
        assertThat(rights.path("attestations")).hasSize(1);
        JsonNode attestation = rights.path("attestations").get(0);
        assertThat(attestation.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
        assertThat(attestation.path("artifactId").asString()).isEqualTo(uploaded.artifactId());
        assertThat(attestation.path("artifactVersionId").asString()).isEqualTo(uploaded.versionId());
        assertThat(attestation.path("contentSha256").asString()).isEqualTo(input.preparedSha256());
        JsonNode provenance = attestation.path("licenseProvenance");
        assertThat(stringValues(provenance.path("allowedProcessingPurposes")))
                .containsExactlyInAnyOrder(J18_ATTACH_PURPOSE, J18_RENDER_PURPOSE);
        assertThat(provenance.path("requiredAttribution").asString()).isEqualTo(input.requiredAttribution());
        JsonNode admissions = rights.path("processingAdmissionByPurpose");
        assertThat(admissions.size()).isEqualTo(2);
        assertThat(admissions.path(J18_ATTACH_PURPOSE).path("verdict").asString()).isEqualTo("ADMITTED");
        assertThat(admissions.path(J18_RENDER_PURPOSE).path("verdict").asString()).isEqualTo("ADMITTED");
    }

    private static void assertJ18LicensedSourceRecord(PostgreSQLContainer<?> postgres, String tenant,
            String principal, Uploaded source, String workspaceId, String expectedAttestationId) throws Exception {
        String expectedPairs = "PAIR_V1:media.operation-slice.attach-source-asset=" + J18_ATTACH_PURPOSE
                + ",media.operation.action.submit-render=" + J18_RENDER_PURPOSE;
        try (Connection connection = DriverManager.getConnection(
                     postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            connection.setSchema("public");
            try (var query = connection.prepareStatement("""
                    SELECT source_kind,source_owner_id,principal_id,source_version,source_sha256,
                           license_attestation_id,allowed_operation_purpose_pairs_csv,provenance_ref,
                           source_workspace_id,revocation_epoch,revoked_at
                      FROM media_source_records
                     WHERE tenant_id=? AND artifact_id=? AND source_version=?
                    """)) {
                query.setString(1, tenant);
                query.setString(2, source.artifactId());
                query.setString(3, source.versionId());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).as("durable exact J18 licensed source-use row exists").isTrue();
                    assertThat(row.getString("source_kind")).isEqualTo("LICENSED_NONHUMAN");
                    assertThat(row.getString("source_owner_id")).isEqualTo(source.input().sourceOwner());
                    assertThat(row.getString("principal_id")).isEqualTo(principal);
                    assertThat(row.getString("source_version")).isEqualTo(source.versionId());
                    assertThat(row.getString("source_sha256")).isEqualTo(source.sha256());
                    String licenseAttestationId = row.getString("license_attestation_id");
                    assertThat(licenseAttestationId).matches("att-license-[0-9a-f]{64}");
                    assertThat(licenseAttestationId).isEqualTo(expectedAttestationId);
                    assertThat(row.getString("allowed_operation_purpose_pairs_csv")).isEqualTo(expectedPairs);
                    assertThat(row.getString("provenance_ref")).isEqualTo("verified-license:" + licenseAttestationId);
                    assertThat(row.getString("source_workspace_id")).isEqualTo(workspaceId);
                    assertThat(row.getLong("revocation_epoch")).isZero();
                    assertThat(row.getObject("revoked_at")).isNull();
                    assertThat(row.next()).as("one exact source version has one source-use row").isFalse();
                }
            }
        }
    }

    private static String workspaceFor(String tenant, String principal) {
        return MediaDevProjectTimelineRuntime.developmentWorkspaceId(tenant, principal);
    }

    private static String j18ContentType(String fileName) {
        if (fileName.endsWith(".mp4")) return "video/mp4";
        if (fileName.endsWith(".vtt")) return "text/vtt";
        if (fileName.endsWith(".wav")) return "audio/wav";
        throw new IllegalArgumentException("unsupported J18 candidate content type: " + fileName);
    }

    private static void assertJ07AndJ17CatalogScopes(Path catalogPath) throws Exception {
        JsonNode catalog = JSON.readTree(Files.readAllBytes(catalogPath));
        assertCatalogPurposeSet(catalog, "kenney-music-jingles-j07-clean-reference", Set.of(RESTORATION_PURPOSE));
        assertCatalogPurposeSet(catalog, "kenney-music-jingles-j07-degraded-source", Set.of(RESTORATION_PURPOSE));
        for (String id : List.of("kenney-impact-sounds-j17-kick", "kenney-digital-audio-j17-bass",
                "kenney-digital-audio-j17-pad", "kenney-digital-audio-j17-texture")) {
            assertCatalogPurposeSet(catalog, id, Set.of(MASTER_PURPOSE, TRANSCODE_PURPOSE));
        }
    }

    private static void assertCatalogPurposeSet(JsonNode catalog, String id, Set<String> expected) {
        List<JsonNode> matching = new ArrayList<>();
        for (JsonNode entry : catalog.path("entries")) {
            if (id.equals(entry.path("id").asString())) matching.add(entry);
        }
        assertThat(matching).as("one unchanged catalog entry for %s", id).hasSize(1);
        assertThat(stringValues(matching.getFirst().path("allowedProcessingPurposes")))
                .containsExactlyInAnyOrderElementsOf(expected);
    }

    private static List<LicensedInput> j10Inputs(Path repo) throws Exception {
        Path directory = repo.resolve("test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448");
        JsonNode manifest = JSON.readTree(Files.readString(directory.resolve("provenance.json")));
        JsonNode source = manifest.path("source");
        JsonNode license = source.path("license");
        JsonNode frame = null;
        for (JsonNode candidate : source.path("frames")) {
            if (candidate.path("sourceFrameNumber").asInt() == 2401) { frame = candidate; break; }
        }
        assertThat(frame).as("the independently published frame 02401 is in the pinned J-19 source manifest")
                .isNotNull();
        String relative = "test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448/"
                + frame.path("file").asString();
        Path prepared = repo.resolve(relative);
        String frameSha = frame.path("sha256").asString();
        verifyDigest(prepared, frameSha);
        String evidenceRef = "test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448/ATTRIBUTION.txt";
        String evidenceSha = sha256(Files.readAllBytes(repo.resolve(evidenceRef)));
        Path sourceChecksums = directory.resolve("SOURCE_SHA256SUMS");
        String sourceManifestSha = sha256(Files.readAllBytes(sourceChecksums));
        assertThat(source.path("sourceSequenceUrl").asString())
                .isEqualTo("https://media.xiph.org/BBB/BBB-360-png/");
        assertThat(license.path("shortName").asString()).isEqualTo("CC BY 3.0");
        byte[] bytes = Files.readAllBytes(prepared);
        assertThat(sha256(bytes)).isEqualTo(frameSha);
        return List.of(new LicensedInput(
                "blender-big-buck-bunny-j10-reference-frame-02401", "", REFERENCE_RUN_PURPOSE,
                "big-buck-bunny-360p-png", relative, "big_buck_bunny_02401.png", frameSha,
                sourceManifestSha, frameSha, "", "Blender Foundation", "Xiph.org",
                source.path("sourceSequenceUrl").asString(), "CC-BY-3.0", "3.0 Unported",
                license.path("creatorLicenseStatementUrl").asString() + ";repo:" + evidenceRef,
                BBB_J10_ATTRIBUTION, 0.0, evidenceSha, bytes));
    }

    private static List<LicensedInput> bindCatalogEntries(Path catalogPath, List<LicensedInput> inputs)
            throws Exception {
        JsonNode catalog = JSON.readTree(Files.readString(catalogPath));
        assertThat(catalog.path("schemaVersion").asInt())
                .as("catalog version supported by the runtime")
                .isIn(1, 2);
        assertThat(catalog.path("entries").isArray()).isTrue();
        List<LicensedInput> bound = new ArrayList<>();
        for (LicensedInput input : inputs) {
            List<JsonNode> matching = new ArrayList<>();
            for (JsonNode entry : catalog.path("entries")) {
                if (entry.path("preparedArtifactSha256").asString().equals(input.preparedSha256())
                        && entry.path("upstreamAssetSha256").asString().equals(input.upstreamAssetSha256())
                        && jsonArrayContains(entry.path("upstreamFileSha256s"), input.upstreamFileSha256())
                        && entry.path("sourceUrl").asString().equals(input.sourceUrl())
                        && entry.path("sourceOwner").asString().equals(input.sourceOwner())
                        && entry.path("publisher").asString().equals(input.publisher())
                        && entry.path("licenseId").asString().equals(input.licenseId())
                        && entry.path("licenseVersion").asString().equals(input.licenseVersion())
                        && entry.path("verificationEvidenceSha256").asString().equals(input.evidenceSha256())
                        && entry.path("scope").asString().equals("PROCESSING")
                        && jsonArrayContains(entry.path("allowedProcessingPurposes"), input.purpose())) {
                    matching.add(entry);
                }
            }
            assertThat(matching).as("one root-provisioned catalog entry for exact input %s", input.fileName())
                    .hasSize(1);
            JsonNode entry = matching.getFirst();
            String pinnedTenant = optionalCatalogText(entry, "tenantId");
            String pinnedWorkspace = optionalCatalogText(entry, "workspaceId");
            assertThat(pinnedTenant).isIn("", "media-local");
            assertThat(pinnedWorkspace).as("the isolated upload workspace is generated per test run").isEmpty();
            assertThat(entry.path("sourceOwner").asString()).isNotBlank();
            assertThat(entry.path("upstreamArchiveSha256").asString()).isEqualTo(input.upstreamArchiveSha256());
            assertThat(entry.path("requiredAttribution").asString()).isEqualTo(input.requiredAttribution());
            assertThat(Instant.parse(entry.path("expiresAt").asString())).isAfter(Instant.now());
            if (input.purpose().equals(REFERENCE_RUN_PURPOSE)) {
                Set<String> exactScenePurposes = new java.util.LinkedHashSet<>();
                for (JsonNode purpose : entry.path("allowedProcessingPurposes")) {
                    exactScenePurposes.add(purpose.asString());
                }
                assertThat(exactScenePurposes).containsExactlyInAnyOrder(REFERENCE_SET_PURPOSE, REFERENCE_RUN_PURPOSE);
            }
            String evidenceRef = entry.path("verificationEvidenceRef").asString();
            assertThat(evidenceRef).isNotBlank();
            bound.add(new LicensedInput(entry.path("id").asString(), entry.path("catalogVersion").asString(),
                    input.purpose(), input.pack(), input.path(),
                    input.fileName(), input.preparedSha256(), input.upstreamAssetSha256(), input.upstreamFileSha256(),
                    input.upstreamArchiveSha256(), input.sourceOwner(), input.publisher(), input.sourceUrl(), input.licenseId(),
                    input.licenseVersion(), evidenceRef, input.requiredAttribution(), input.gainDb(),
                    input.evidenceSha256(), input.bytes()));
        }
        return List.copyOf(bound);
    }

    private static boolean jsonArrayContains(JsonNode array, String expected) {
        if (!array.isArray()) return false;
        for (JsonNode value : array) if (expected.equals(value.asString())) return true;
        return false;
    }

    private static String optionalCatalogText(JsonNode entry, String field) {
        JsonNode value = entry.path(field);
        return value.isMissingNode() || value.isNull() ? "" : value.asString();
    }

    private static String sourceOwnerFromPublisher(String publisher) {
        Matcher match = Pattern.compile("^Kenney \\(([^)]+)\\)$").matcher(publisher);
        assertThat(match.matches()).as("manifest identifies the Kenney source owner").isTrue();
        return match.group(1);
    }

    private static void verifyDigest(Path path, String expectedSha) throws Exception {
        assertThat(Files.isRegularFile(path)).as("source/license evidence file %s", path).isTrue();
        assertThat(sha256(Files.readAllBytes(path))).as("exact source/license evidence digest %s", path)
                .isEqualTo(expectedSha);
    }

    private static double[] ebur128(Path file) throws Exception {
        Process process = new ProcessBuilder(ffmpeg(), "-nostdin", "-nostats", "-hide_banner", "-i",
                file.toString(), "-af", "ebur128=peak=true", "-f", "null", "-")
                .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(2, TimeUnit.MINUTES)).isTrue();
        assertThat(process.exitValue()).as(output).isZero();
        String summary = output.substring(output.lastIndexOf("Summary:"));
        Matcher integrated = Pattern.compile("I:\\s+(-?[0-9.]+) LUFS").matcher(summary);
        Matcher peak = Pattern.compile("True peak:\\s+Peak:\\s+(-?[0-9.]+) dBFS").matcher(summary);
        assertThat(integrated.find()).as(summary).isTrue();
        assertThat(peak.find()).as(summary).isTrue();
        return new double[] {Double.parseDouble(integrated.group(1)), Double.parseDouble(peak.group(1))};
    }

    private static byte[] decodePcm(Path file) throws Exception {
        Process process = new ProcessBuilder(ffmpeg(), "-nostdin", "-v", "error", "-i", file.toString(),
                "-f", "s16le", "-acodec", "pcm_s16le", "-").start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        process.getInputStream().transferTo(out);
        String error = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(error).isZero();
        return out.toByteArray();
    }

    private static long fullScaleSamples(byte[] wav) {
        int dataLength = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN).getInt(40);
        ByteBuffer samples = ByteBuffer.wrap(wav, 44, dataLength).order(ByteOrder.LITTLE_ENDIAN);
        long count = 0;
        while (samples.remaining() >= 2) {
            int value = samples.getShort();
            if (Math.abs(value) >= Short.MAX_VALUE) count++;
        }
        return count;
    }

    private static long artifactCount(PostgreSQLContainer<?> postgres, String tenant, String principal)
            throws Exception {
        try (Connection connection = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var query = connection.prepareStatement(
                     "SELECT count(*) FROM media_artifacts WHERE tenant_id=? AND principal_id=?")) {
            query.setString(1, tenant);
            query.setString(2, principal);
            try (var rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getLong(1);
            }
        }
    }

    private static boolean hasLicensedTestInputs() {
        for (String name : List.of(CATALOG_FILE_ENV, REGISTRAR_SECRET_FILE_ENV, INPUT_SECRET_FILE_ENV,
                "MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_ID", "MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT",
                "MEDIA_DEV_LICENSE_REGISTRAR_TOKEN_URL", "MEDIA_DEV_LICENSE_INPUT_CLIENT_ID",
                "MEDIA_DEV_LICENSE_INPUT_SUBJECT", "MEDIA_DEV_LICENSE_INPUT_TOKEN_URL", "MEDIA_OIDC_ISSUER",
                "MEDIA_OIDC_JWKS_URI", "MEDIA_OIDC_AUDIENCE", "MEDIA_OIDC_TENANT_CLAIM",
                "MEDIA_OIDC_PERMISSION_CLAIMS")) {
            String value = System.getenv(name);
            if (value == null || value.isBlank()) return false;
        }
        try {
            Path catalog = Path.of(System.getenv(CATALOG_FILE_ENV));
            Path registrarSecret = Path.of(System.getenv(REGISTRAR_SECRET_FILE_ENV));
            Path inputSecret = Path.of(System.getenv(INPUT_SECRET_FILE_ENV));
            return catalog.isAbsolute() && Files.isRegularFile(catalog) && !Files.isSymbolicLink(catalog)
                    && registrarSecret.isAbsolute() && Files.isRegularFile(registrarSecret)
                    && !Files.isSymbolicLink(registrarSecret)
                    && inputSecret.isAbsolute() && Files.isRegularFile(inputSecret)
                    && !Files.isSymbolicLink(inputSecret);
        } catch (RuntimeException invalidPath) {
            return false;
        }
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank() || !value.equals(value.strip())) {
            throw new IllegalStateException("required licensed integration input is unavailable: " + name);
        }
        return value;
    }

    private static Path requiredPath(String variable) {
        String value = requiredEnvironment(variable);
        Path path = Path.of(value);
        if (!path.isAbsolute() || Files.isSymbolicLink(path) || !Files.isRegularFile(path)) {
            throw new IllegalStateException("required licensed integration path is not an absolute regular file: "
                    + variable);
        }
        return path;
    }

    private static Path requiredDirectoryPath(String variable) {
        String value = requiredEnvironment(variable);
        Path path = Path.of(value);
        if (!path.isAbsolute() || Files.isSymbolicLink(path) || !Files.isDirectory(path)) {
            throw new IllegalStateException("required licensed integration path is not an absolute directory: "
                    + variable);
        }
        return path;
    }

    private static String licenseCatalogVersion(String catalogEntryId) throws Exception {
        JsonNode catalog = JSON.readTree(Files.readString(requiredPath(CATALOG_FILE_ENV)));
        for (JsonNode entry : catalog.path("entries")) {
            if (catalogEntryId.equals(entry.path("id").asString())) {
                return entry.path("catalogVersion").asString();
            }
        }
        throw new IllegalStateException("licensed integration input has no catalog entry: " + catalogEntryId);
    }

    private static void validateCatalogPath(Path catalog) throws Exception {
        if (!catalog.isAbsolute() || Files.isSymbolicLink(catalog) || !Files.isRegularFile(catalog)) {
            throw new IllegalStateException("the root-provisioned source-license catalog is unavailable");
        }
        long size = Files.size(catalog);
        if (size < 2 || size > 2 * 1024 * 1024) {
            throw new IllegalStateException("the root-provisioned source-license catalog has an invalid size");
        }
    }

    private static void validateLocalTokenEndpoint(String tokenUrl) {
        URI endpoint = URI.create(tokenUrl);
        if (!"http".equalsIgnoreCase(endpoint.getScheme())
                || !("127.0.0.1".equals(endpoint.getHost()) || "localhost".equalsIgnoreCase(endpoint.getHost()))
                || !endpoint.getPath().endsWith("/protocol/openid-connect/token")) {
            throw new IllegalArgumentException("Keycloak client credentials are accepted only at the local token endpoint");
        }
    }

    /** Retrieves a short-lived Keycloak client_credentials token without writing its secret or token to output. */
    private static String clientCredentialsToken(Path clientSecretFile, String clientId, String tokenUrl)
            throws Exception {
        validateLocalTokenEndpoint(tokenUrl);
        if (!clientSecretFile.isAbsolute() || Files.isSymbolicLink(clientSecretFile)
                || !Files.isRegularFile(clientSecretFile)) {
            throw new IllegalStateException("Keycloak client secret file is unavailable");
        }
        String secret = Files.readString(clientSecretFile, StandardCharsets.UTF_8).strip();
        if (secret.isBlank()) throw new IllegalStateException("Keycloak client secret file is empty");
        String basic = Base64.getEncoder().encodeToString(
                (clientId + ":" + secret).getBytes(StandardCharsets.UTF_8));
        HttpRequest request = HttpRequest.newBuilder(URI.create(tokenUrl))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Basic " + basic)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials", StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
                .send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw new AssertionError("local Keycloak client_credentials request failed with HTTP "
                    + response.statusCode());
        }
        final JsonNode responseBody;
        try {
            responseBody = JSON.readTree(response.body());
        } catch (RuntimeException invalidJson) {
            throw new AssertionError("local Keycloak client_credentials response was malformed");
        }
        JsonNode token = responseBody.path("access_token");
        String accessToken = token.isNull() || token.isMissingNode() ? "" : token.asString();
        if (accessToken.isBlank()) throw new AssertionError("local Keycloak did not issue an access token");
        return accessToken;
    }

    private static Process startIsolatedLauncher(String classpath, Map<String, String> environment, Path log)
            throws Exception {
        ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, "com.ghatana.media.launcher.MediaLauncher");
        builder.environment().putAll(environment);
        for (String sensitiveInput : List.of(INPUT_SECRET_FILE_ENV,
                "MEDIA_DEV_LICENSE_INPUT_CLIENT_ID", "MEDIA_DEV_LICENSE_INPUT_TOKEN_URL",
                "MEDIA_DEV_JWT_HMAC_SECRET",
                "MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_SECRET", "MEDIA_DEV_LICENSE_INPUT_CLIENT_SECRET",
                "MEDIA_DEV_LICENSE_REGISTRAR_ACCESS_TOKEN", "MEDIA_DEV_LICENSE_INPUT_ACCESS_TOKEN")) {
            builder.environment().remove(sensitiveInput);
        }
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        return builder.start();
    }

    private static Path repoRoot() throws Exception {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (!Files.isRegularFile(root.resolve("examples/media-reference-pack/prepare-licensed-audio-packs.py"))) {
            root = root.getParent();
            if (root == null) throw new AssertionError("Could not find the ghatana-media repository root");
        }
        return root;
    }

    private static void createAuthSchema(String schema) throws Exception {
        if (!schema.matches("media_auth_[a-f0-9]{32}")) throw new IllegalArgumentException("invalid auth schema");
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA \"" + schema + "\"");
        }
    }

    private static String schemaJdbcUrl(String schema) {
        if (!schema.matches("media_auth_[a-f0-9]{32}")) throw new IllegalArgumentException("invalid auth schema");
        return POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?") + "currentSchema=" + schema;
    }

    private static void dropAuthSchema(String schema) {
        if (schema == null || !schema.matches("media_auth_[a-f0-9]{32}")) return;
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        } catch (Exception ignored) { }
    }

    private static String encodePath(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String encodeQuery(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
