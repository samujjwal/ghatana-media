package com.ghatana.media.integration;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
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
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** Real upload path for product license ingestion using an isolated TEST OIDC workload and durable rights stores. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaProductVerifiedLicenseIngestionIT {
    private static final String LICENSE_CATALOG = "config/development/verified-source-license-catalog.json";
    private static final String J18_VIDEO_A = "media.verified-license.j18.video-a.v1";
    private static final String J18_VIDEO_B = "media.verified-license.j18.video-b.v1";
    private static final String J07_DEGRADED = "kenney-music-jingles-j07-degraded-source";
    private static final String J07_CLEAN = "kenney-music-jingles-j07-clean-reference";
    private static final String J17_MASTER_PURPOSE = "master.mix";
    private static final String J17_TRANSCODE_PURPOSE = "media.deliver.transcode";
    private static final String ATTACH_SOURCE_PURPOSE = "media.project.source-asset.attach";
    private static final String RECORDING_RENDER_PURPOSE = "media.recording.render";
    private static final String AUDIO_RESTORE_PURPOSE = "audio.restore";
    private static final String AUDIO_RESTORATIONS = "/dev/v1/audio/restorations";
    private static final String MASTERS = "/dev/v1/masters";

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));

    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    private record Upload(String uploadId, String artifactId, String versionId, String sha256) { }

    private record J17ProductStem(
            String catalogEntryId, String role, double gainDb, Upload upload) { }

    private record LicensedSourceRights(
            String sha256,
            String principalId,
            String sourceOwnerId,
            String workspaceId,
            String sourceKind,
            String allowedOperationPurposePairs,
            String registeredBy,
            String provenanceRef,
            String licenseAttestationId) { }

    @Test
    void exactLicensedUploadAutomaticallyRegistersPostgresqlRightsAndReplaysAfterRestart() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-product-license-" + run.substring(0, 12);
        String ownerSubject = "product-license-owner-" + run;
        String bucket = "media-product-license-" + run.substring(0, 12);
        String schema = "media_dev_product_license_" + run.substring(0, 12);
        int port = MediaDevProjectTimelineRestartIT.freePort();
        Path work = Files.createTempDirectory("media-product-license-ingestion-");
        Path log = Files.createTempFile("media-product-license-ingestion-", ".log");
        Path repo = mediaRepositoryRoot();
        Path catalogFile = repo.resolve(LICENSE_CATALOG);
        Path licensedAssetFile = repo.resolve("examples/media-reference-pack/j18-licensed-v1/prepared/video-a.mp4");
        Path retryAssetFile = repo.resolve("examples/media-reference-pack/j18-licensed-v1/prepared/video-b.mp4");
        Path j07DegradedFile = repo.resolve("examples/media-reference-pack/j07-licensed-kenney-v1/degraded-source.wav");
        Path j07CleanFile = repo.resolve("examples/media-reference-pack/j07-licensed-kenney-v1/clean-reference.wav");
        Path evidenceRoot = repo;
        Path registrarSecret = work.resolve("product-license-registrar.secret");
        Process launcher = null;
        MediaDevIssuerHeadlessAuthFixture auth = null;
        boolean passed = false;
        try {
            assertThat(catalogFile).isRegularFile();
            assertThat(licensedAssetFile).isRegularFile();
            assertThat(retryAssetFile).isRegularFile();
            assertThat(j07DegradedFile).isRegularFile();
            assertThat(j07CleanFile).isRegularFile();
            JsonNode catalog = JSON.readTree(Files.readAllBytes(catalogFile));
            JsonNode catalogEntry = findCatalogEntry(catalog, J18_VIDEO_A);
            JsonNode retryCatalogEntry = findCatalogEntry(catalog, J18_VIDEO_B);
            JsonNode degradedEntry = findCatalogEntry(catalog, J07_DEGRADED);
            JsonNode cleanEntry = findCatalogEntry(catalog, J07_CLEAN);
            byte[] licensedBytes = Files.readAllBytes(licensedAssetFile);
            String licensedSha256 = sha256(licensedBytes);
            assertThat(catalogEntry.path("preparedArtifactSha256").asString()).isEqualTo(licensedSha256);
            byte[] retryBytes = Files.readAllBytes(retryAssetFile);
            String retrySha256 = sha256(retryBytes);
            assertThat(retryCatalogEntry.path("preparedArtifactSha256").asString()).isEqualTo(retrySha256);
            assertThat(retrySha256).isNotEqualTo(licensedSha256);
            byte[] degradedBytes = Files.readAllBytes(j07DegradedFile);
            byte[] cleanBytes = Files.readAllBytes(j07CleanFile);
            String degradedSha256 = sha256(degradedBytes);
            String cleanSha256 = sha256(cleanBytes);
            assertThat(degradedEntry.path("preparedArtifactSha256").asString()).isEqualTo(degradedSha256);
            assertThat(cleanEntry.path("preparedArtifactSha256").asString()).isEqualTo(cleanSha256);

            byte[] unmatchedBytes = licensedBytes.clone();
            unmatchedBytes[unmatchedBytes.length / 2] ^= 0x01;
            String unmatchedSha256 = sha256(unmatchedBytes);
            assertThat(catalogPreparedDigests(catalog)).doesNotContain(unmatchedSha256);

            try (var s3 = s3(LOCALSTACK)) {
                s3.createBucket(builder -> builder.bucket(bucket));
            }
            installDescriptors(work);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = work + java.io.File.pathSeparator + childClasspath;

            auth = new MediaDevIssuerHeadlessAuthFixture(
                    POSTGRES, work.resolve("shared-auth"), run, tenant, ownerSubject,
                    Set.of("media.operation.artifact.derive.v1"));
            Map<String, String> environment = new HashMap<>(
                    environment(POSTGRES, LOCALSTACK, bucket, port, schema));
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            environment.put("MEDIA_RIGHTS_AUTHORITY", "postgresql");
            environment.put("MEDIA_SOURCE_AUTHORIZATION_AUTHORITY_ID",
                    "postgresql-media-source-authorization");
            environment.put("MEDIA_LICENSE_SOURCE_CATALOG_FILE", catalogFile.toAbsolutePath().toString());
            environment.put("MEDIA_LICENSE_EVIDENCE_ROOT", evidenceRoot.toAbsolutePath().toString());
            environment.put("MEDIA_DEV_RENDER_FFMPEG", executable("MEDIA_DEV_RENDER_FFMPEG", "ffmpeg"));
            environment.put("MEDIA_DEV_RENDER_FFPROBE", executable("MEDIA_DEV_RENDER_FFPROBE", "ffprobe"));
            auth.configure(environment);
            String registrarSubject = "product-license-registrar-" + run;
            String derivedRegistrarSubject = "derived-output-rights-registrar-" + run;
            assertThat(derivedRegistrarSubject).isNotEqualTo(registrarSubject);
            assertThat(derivedRegistrarSubject).isNotEqualTo(ownerSubject);
            assertThat(registrarSubject).isNotEqualTo(ownerSubject);
            String derivedRegistrarPrincipal =
                    com.ghatana.media.runtime.MediaVerifiedIdentityContracts.oidcPrincipalId(
                            auth.issuer(), derivedRegistrarSubject);
            String productRegistrarPrincipal =
                    com.ghatana.media.runtime.MediaVerifiedIdentityContracts.oidcPrincipalId(
                            auth.issuer(), registrarSubject);
            assertThat(derivedRegistrarPrincipal).isNotEqualTo(productRegistrarPrincipal);
            assertThat(derivedRegistrarPrincipal).isNotEqualTo(auth.principal());
            auth.configureLicenseRegistrar(environment, derivedRegistrarSubject,
                    work.resolve("derived-license-registrar.secret"));
            auth.configureProductLicenseRegistrar(environment, registrarSubject, registrarSecret);
            assertThat(environment.get("MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_ID"))
                    .isEqualTo("media-license-source-registrar");
            assertThat(environment.get("MEDIA_LICENSE_REGISTRAR_CLIENT_ID"))
                    .isEqualTo("media-license-registrar");
            assertThat(environment.get("MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT"))
                    .isEqualTo(derivedRegistrarSubject);
            assertThat(environment.get("MEDIA_LICENSE_REGISTRAR_SUBJECT")).isEqualTo(registrarSubject);
            assertThat(environment.get("MEDIA_LICENSE_REGISTRAR_TOKEN_URL")).startsWith("http://127.0.0.1:");
            assertThat(environment.get("MEDIA_LICENSE_REGISTRAR_CLIENT_SECRET_FILE"))
                    .isEqualTo(registrarSecret.toAbsolutePath().toString());
            assertThat(environment.get("MEDIA_LICENSE_SOURCE_CATALOG_FILE"))
                    .isEqualTo(catalogFile.toAbsolutePath().toString());
            assertThat(environment.get("MEDIA_LICENSE_EVIDENCE_ROOT"))
                    .isEqualTo(evidenceRoot.toAbsolutePath().toString());
            assertThat(environment.get("MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_SECRET_FILE"))
                    .isNotEqualTo(environment.get("MEDIA_LICENSE_REGISTRAR_CLIENT_SECRET_FILE"));
            assertThat(environment).doesNotContainKey("MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE");

            String ownerToken = auth.syntheticHumanExplorerToken(List.of(
                    "media:artifact:create", "media:artifact:write", "media:artifact:read",
                    "media:job:create", "media:job:read", "media:project:dev:create",
                    "media:project:dev:read", "media:project:dev:write"), 840);
            launcher = startProductLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            auth.selectWorkspaceContext(port, ownerToken);

            Upload licensed = upload(port, tenant, auth.principal(), ownerToken, "licensed-" + run,
                    "video-a.mp4", "video/mp4", licensedBytes);
            StoredArtifact licensedRow = storedArtifact(POSTGRES, tenant, auth.principal(), licensed.artifactId());
            assertThat(licensedRow.versionId()).isEqualTo(licensed.versionId());
            assertThat(licensedRow.sha256()).isEqualTo(licensedSha256);
            assertThat(s3Bytes(LOCALSTACK, bucket, licensedRow)).isEqualTo(licensedBytes);

            JsonNode rights = rightsList(port, tenant, ownerToken, licensed.artifactId(), licensed.versionId());
            String attestationId = assertLicensedRegistration(
                    rights, licensed, catalogEntry, auth, registrarSubject);
            LicensedSourceRights sourceRights = readSourceRights(
                    POSTGRES, tenant, licensed.artifactId(), licensed.versionId());
            assertSourceRights(sourceRights, licensed, auth, catalogEntry, attestationId, registrarSubject);

            String failureUploadId = stageUpload(port, tenant, auth.principal(), ownerToken,
                    "source-rights-retry-" + run, "video-b.mp4", "video/mp4", retryBytes);
            HttpResponse<String> incompleteRegistration;
            try {
                installSourceRightsInsertFailure(POSTGRES, tenant, run);
                incompleteRegistration = completeUpload(port, tenant, ownerToken, failureUploadId);
            } finally {
                removeSourceRightsInsertFailure(POSTGRES, run);
            }
            assertThat(incompleteRegistration.statusCode()).as(incompleteRegistration.body()).isEqualTo(503);
            assertThat(JSON.readTree(incompleteRegistration.body()).path("error").path("code").asString())
                    .isEqualTo("LICENSE_REGISTRATION_UNAVAILABLE");
            String retryArtifactId = completedUploadArtifactId(POSTGRES, tenant, failureUploadId);
            StoredArtifact retryStored = storedArtifact(POSTGRES, tenant, auth.principal(), retryArtifactId);
            assertThat(retryStored.sha256()).isEqualTo(retrySha256);
            assertThat(s3Bytes(LOCALSTACK, bucket, retryStored)).isEqualTo(retryBytes);
            Upload partiallyRegistered = new Upload(
                    failureUploadId, retryArtifactId, retryStored.versionId(), retrySha256);
            JsonNode partialRights = rightsList(port, tenant, ownerToken, retryArtifactId, retryStored.versionId());
            String partialAttestationId = assertLicensedRegistration(
                    partialRights, partiallyRegistered, retryCatalogEntry, auth, registrarSubject);
            assertThat(sourceRightsCount(POSTGRES, tenant, retryArtifactId, retryStored.versionId()))
                    .as("the injected source-rights failure leaves no project-use registration")
                    .isZero();

            HttpResponse<String> registrationRetry = completeUpload(port, tenant, ownerToken, failureUploadId);
            assertThat(registrationRetry.statusCode()).as(registrationRetry.body()).isEqualTo(201);
            assertThat(JSON.readTree(registrationRetry.body()).path("artifactId").asString())
                    .isEqualTo(retryArtifactId);
            Upload retried = new Upload(failureUploadId, retryArtifactId, retryStored.versionId(), retrySha256);
            JsonNode retriedRights = rightsList(port, tenant, ownerToken, retryArtifactId, retryStored.versionId());
            String retriedAttestationId = assertLicensedRegistration(
                    retriedRights, retried, retryCatalogEntry, auth, registrarSubject);
            assertThat(retriedAttestationId).isEqualTo(partialAttestationId);
            assertThat(sourceRightsCount(POSTGRES, tenant, retryArtifactId, retryStored.versionId())).isEqualTo(1);
            assertSourceRights(readSourceRights(POSTGRES, tenant, retryArtifactId, retryStored.versionId()),
                    retried, auth, retryCatalogEntry, retriedAttestationId, registrarSubject);

            Upload clean = upload(port, tenant, auth.principal(), ownerToken, "j07-clean-" + run,
                    "clean-reference.wav", "audio/wav", cleanBytes);
            Upload degraded = upload(port, tenant, auth.principal(), ownerToken, "j07-degraded-" + run,
                    "degraded-source.wav", "audio/wav", degradedBytes);
            assertThat(clean.sha256()).as("quality reference is the exact catalogued clean upload")
                    .isEqualTo(cleanSha256);
            assertThat(degraded.sha256()).as("quality input is the exact catalogued degraded upload")
                    .isEqualTo(degradedSha256);
            JsonNode degradedRights = rightsList(port, tenant, ownerToken, degraded.artifactId(), degraded.versionId());
            assertThat(degradedRights.path("attestations")).hasSize(1);
            assertThat(degradedRights.path("attestations").get(0).path("origin").asString())
                    .isEqualTo("VERIFIED_LICENSE");
            assertThat(degradedRights.path("attestations").get(0).path("artifactVersionId").asString())
                    .isEqualTo(degraded.versionId());
            assertThat(degradedRights.path("attestations").get(0).path("contentSha256").asString())
                    .isEqualTo(degraded.sha256());
            assertPreparationManifestBinding(degradedRights.path("attestations").get(0), degradedEntry);
            assertThat(degradedRights.path("processingAdmissionByPurpose").path(AUDIO_RESTORE_PURPOSE)
                    .path("verdict").asString()).isEqualTo("ADMITTED");
            JsonNode cleanRights = rightsList(port, tenant, ownerToken, clean.artifactId(), clean.versionId());
            assertThat(cleanRights.path("attestations")).hasSize(1);
            assertThat(cleanRights.path("attestations").get(0).path("origin").asString())
                    .isEqualTo("VERIFIED_LICENSE");
            assertThat(cleanRights.path("attestations").get(0).path("artifactVersionId").asString())
                    .isEqualTo(clean.versionId());
            assertThat(cleanRights.path("attestations").get(0).path("contentSha256").asString())
                    .isEqualTo(clean.sha256());
            assertPreparationManifestBinding(cleanRights.path("attestations").get(0), cleanEntry);
            assertThat(cleanRights.path("processingAdmissionByPurpose").path(AUDIO_RESTORE_PURPOSE)
                    .path("verdict").asString()).isEqualTo("ADMITTED");
            Map<String, Object> restorationRequest = Map.of(
                    "requestId", "product-license-j07-restoration-" + run,
                    "artifactId", degraded.artifactId(),
                    "artifactVersionId", degraded.versionId(),
                    "operations", Map.of(
                            "declip", Map.of("threshold", 10),
                            "dehum", Map.of("frequencyHz", 50),
                            "denoise", Map.of("reductionDb", 20, "noiseFloorDb", -40, "trackNoise", true)));
            JsonNode restored = post(port, tenant, ownerToken, AUDIO_RESTORATIONS, restorationRequest, 201);
            assertThat(restored.path("lineage").path("source").path("artifactVersionId").asString())
                    .isEqualTo(degraded.versionId());
            assertThat(restored.path("lineage").path("source").path("sha256").asString())
                    .isEqualTo(degraded.sha256());
            String restoredArtifactId = restored.path("outputId").asString();
            String restoredVersionId = restored.path("artifact").path("artifactVersionId").asString();
            String restoredSha256 = restored.path("artifact").path("sha256").asString();
            StoredArtifact restoredRow = storedArtifact(POSTGRES, tenant, auth.principal(), restoredArtifactId);
            byte[] restoredBytes = s3Bytes(LOCALSTACK, bucket, restoredRow);
            assertThat(restoredRow.versionId()).isEqualTo(restoredVersionId);
            assertThat(restoredRow.sha256()).isEqualTo(restoredSha256);
            assertThat(restoredBytes).isNotEmpty();
            assertThat(sha256(restoredBytes)).as("quality candidate is the exact output version returned by Media")
                    .isEqualTo(restoredSha256);
            verifyDecodableAudio(environment.get("MEDIA_DEV_RENDER_FFMPEG"), restoredBytes);
            MediaDevAudioSupport.Wav cleanWav = MediaDevAudioSupport.decodeWithFfmpeg(cleanBytes);
            MediaDevAudioSupport.Wav degradedWav = MediaDevAudioSupport.decodeWithFfmpeg(degradedBytes);
            MediaDevAudioSupport.Wav restoredWav = MediaDevAudioSupport.decodeWithFfmpeg(restoredBytes);
            assertThat(cleanWav.sampleRate()).isEqualTo(24_000);
            assertThat(degradedWav.sampleRate()).isEqualTo(cleanWav.sampleRate());
            assertThat(restoredWav.sampleRate()).isEqualTo(cleanWav.sampleRate());
            assertThat(degradedWav.samples()).hasSameSizeAs(cleanWav.samples());
            assertThat(restoredWav.samples()).hasSameSizeAs(cleanWav.samples());

            JsonNode j07Manifest = JSON.readTree(Files.readString(repo.resolve(
                    "examples/media-reference-pack/j07-licensed-kenney-v1/manifest.json")));
            JsonNode measuredInput = j07Manifest.path("measuredInput");
            double sourceSnr = MediaDevAudioSupport.snrDb(degradedWav.samples(), cleanWav.samples());
            double restoredSnr = MediaDevAudioSupport.snrDb(restoredWav.samples(), cleanWav.samples());
            int sourceClipped = MediaDevAudioSupport.clippedSamples(degradedWav.samples());
            int restoredClipped = MediaDevAudioSupport.clippedSamples(restoredWav.samples());
            assertThat(sourceSnr).as("independent SNR matches the deterministic degradation manifest")
                    .isCloseTo(measuredInput.path("degradedSnrAgainstCleanDb").asDouble(),
                            org.assertj.core.data.Offset.offset(0.01));
            assertThat(sourceClipped).as("independent clipping matches the degradation manifest")
                    .isEqualTo(measuredInput.path("degradedClippedPlateauSamples").asInt());
            assertThat(Double.isFinite(restoredSnr)).isTrue();
            assertThat(restoredSnr).as("automatic-registration restoration improves SNR against clean upload")
                    .isGreaterThanOrEqualTo(sourceSnr + 1.0);
            assertThat(restoredClipped).as("automatic-registration restoration reduces clipped samples by 90 percent")
                    .isLessThanOrEqualTo(sourceClipped / 10);
            System.out.printf("J07-PRODUCT-LICENSED clean=%s@%s sha256=%s degraded=%s@%s sha256=%s "
                            + "output=%s@%s sha256=%s SNR %.2f -> %.2f dB clippedSamples %d -> %d%n",
                    clean.artifactId(), clean.versionId(), clean.sha256(), degraded.artifactId(),
                    degraded.versionId(), degraded.sha256(), restoredArtifactId, restoredVersionId,
                    restoredSha256, sourceSnr, restoredSnr, sourceClipped, restoredClipped);
            assertDerivedOutputRights(port, tenant, ownerToken,
                    com.ghatana.media.runtime.MediaVerifiedIdentityContracts.oidcPrincipalId(
                            auth.issuer(), derivedRegistrarSubject),
                    restoredArtifactId, restoredVersionId, restoredSha256,
                    List.of(degraded),
                    Set.of(AUDIO_RESTORE_PURPOSE), "audio.restore");

            List<J17ProductStem> j17Stems = uploadJ17ProductStems(
                    repo, catalog, port, tenant, auth.principal(), ownerToken, auth, registrarSubject,
                    bucket, POSTGRES, LOCALSTACK, run);
            Map<String, Object> j17MasterRequest = j17MasterRequest(run, j17Stems);
            JsonNode j17Master = post(port, tenant, ownerToken, MASTERS, j17MasterRequest, 201);
            verifyJ17MasterArtifacts(port, tenant, auth.principal(), ownerToken, bucket,
                    environment.get("MEDIA_DEV_RENDER_FFMPEG"), environment.get("MEDIA_DEV_RENDER_FFPROBE"),
                    j17Stems, j17Master);
            String j17MasterId = j17Master.path("masterId").asString();
            assertThat(j17MasterId).isNotBlank();
            List<Upload> j17Inputs = j17Stems.stream().map(J17ProductStem::upload).toList();
            for (String outputName : List.of("wav", "flac", "reportArtifact")) {
                JsonNode output = j17Master.path(outputName);
                assertDerivedOutputRights(port, tenant, ownerToken, derivedRegistrarPrincipal,
                        output.path("artifactId").asString(), output.path("artifactVersionId").asString(),
                        output.path("sha256").asString(), j17Inputs,
                        Set.of(J17_MASTER_PURPOSE, J17_TRANSCODE_PURPOSE), "master.mix");
            }

            stopLauncher(launcher);
            launcher = null;
            launcher = startProductLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            auth.selectWorkspaceContext(port, ownerToken);

            HttpResponse<String> completionReplay = completeUpload(port, tenant, ownerToken, licensed.uploadId());
            assertThat(completionReplay.statusCode()).as(completionReplay.body()).isEqualTo(201);
            assertThat(JSON.readTree(completionReplay.body()).path("artifactId").asString())
                    .isEqualTo(licensed.artifactId());
            JsonNode replayedRights = rightsList(port, tenant, ownerToken, licensed.artifactId(), licensed.versionId());
            assertThat(replayedRights.path("attestations")).hasSize(1);
            assertThat(replayedRights.path("attestations").get(0).path("attestationId").asString())
                    .isEqualTo(attestationId);
            assertPreparationManifestBinding(replayedRights.path("attestations").get(0), catalogEntry);
            assertThat(readSourceRights(POSTGRES, tenant, licensed.artifactId(), licensed.versionId()))
                    .isEqualTo(sourceRights);
            JsonNode restoredReplay = post(port, tenant, ownerToken, AUDIO_RESTORATIONS, restorationRequest, 200);
            assertThat(restoredReplay.path("outputId").asString()).isEqualTo(restoredArtifactId);
            assertDerivedOutputRights(port, tenant, ownerToken, derivedRegistrarPrincipal,
                    restoredArtifactId, restoredVersionId, restoredSha256, List.of(degraded),
                    Set.of(AUDIO_RESTORE_PURPOSE), "audio.restore");
            assertThat(artifactCount(POSTGRES, tenant, auth.principal())).isEqualTo(12);
            assertThat(rightsList(port, tenant, ownerToken, degraded.artifactId(), degraded.versionId())
                    .path("processingAdmissionByPurpose").path(AUDIO_RESTORE_PURPOSE).path("verdict").asString())
                    .isEqualTo("ADMITTED");
            assertPreparationManifestBinding(
                    rightsList(port, tenant, ownerToken, clean.artifactId(), clean.versionId())
                            .path("attestations").get(0), cleanEntry);
            assertPreparationManifestBinding(
                    rightsList(port, tenant, ownerToken, degraded.artifactId(), degraded.versionId())
                            .path("attestations").get(0), degradedEntry);
            for (J17ProductStem stem : j17Stems) {
                JsonNode persisted = rightsList(port, tenant, ownerToken,
                        stem.upload().artifactId(), stem.upload().versionId());
                assertJ17ProductLicenseRegistration(persisted, stem, catalog, auth, registrarSubject);
            }
            JsonNode reopenedJ17Master = get(port, tenant, ownerToken,
                    MASTERS + "/" + encodePath(j17MasterId), 200);
            assertThat(reopenedJ17Master.path("wav")).isEqualTo(j17Master.path("wav"));
            assertThat(reopenedJ17Master.path("flac")).isEqualTo(j17Master.path("flac"));
            assertThat(reopenedJ17Master.path("reportArtifact")).isEqualTo(j17Master.path("reportArtifact"));
            verifyJ17ProductMasterPlaybackInChromium(repo, port, ownerToken, reopenedJ17Master);
            for (String outputName : List.of("wav", "flac", "reportArtifact")) {
                JsonNode output = reopenedJ17Master.path(outputName);
                assertDerivedOutputRights(port, tenant, ownerToken, derivedRegistrarPrincipal,
                        output.path("artifactId").asString(), output.path("artifactVersionId").asString(),
                        output.path("sha256").asString(), j17Inputs,
                        Set.of(J17_MASTER_PURPOSE, J17_TRANSCODE_PURPOSE), "master.mix");
            }
            assertPersistedExactArtifact(port, tenant, auth.principal(), ownerToken, bucket,
                    reopenedJ17Master.path("wav"), "audio/wav", POSTGRES, LOCALSTACK);
            assertPersistedExactArtifact(port, tenant, auth.principal(), ownerToken, bucket,
                    reopenedJ17Master.path("flac"), "audio/flac", POSTGRES, LOCALSTACK);
            assertPersistedExactArtifact(port, tenant, auth.principal(), ownerToken, bucket,
                    reopenedJ17Master.path("reportArtifact"), "application/json", POSTGRES, LOCALSTACK);
            JsonNode j17MasterReplay = post(port, tenant, ownerToken, MASTERS, j17MasterRequest, 200);
            assertThat(j17MasterReplay.path("masterId").asString()).isEqualTo(j17MasterId);
            assertThat(artifactCount(POSTGRES, tenant, auth.principal())).isEqualTo(12);

            Upload unmatched = upload(port, tenant, auth.principal(), ownerToken, "unmatched-" + run,
                    "unmatched.mp4", "video/mp4", unmatchedBytes);
            assertThat(unmatched.sha256()).isEqualTo(unmatchedSha256);
            assertThat(rightsList(port, tenant, ownerToken, unmatched.artifactId(), unmatched.versionId())
                    .path("attestations").isEmpty()).isTrue();
            assertThat(sourceRightsCount(POSTGRES, tenant, unmatched.artifactId(), unmatched.versionId())).isZero();

            byte[] unmatchedAudioBytes = degradedBytes.clone();
            unmatchedAudioBytes[unmatchedAudioBytes.length / 2] ^= 0x01;
            String unmatchedAudioSha256 = sha256(unmatchedAudioBytes);
            assertThat(catalogPreparedDigests(catalog)).doesNotContain(unmatchedAudioSha256);
            Upload unmatchedAudio = upload(port, tenant, auth.principal(), ownerToken,
                    "unmatched-j07-" + run, "unmatched-degraded-source.wav", "audio/wav", unmatchedAudioBytes);
            assertThat(unmatchedAudio.sha256()).isEqualTo(unmatchedAudioSha256);
            JsonNode unmatchedAudioRights = rightsList(
                    port, tenant, ownerToken, unmatchedAudio.artifactId(), unmatchedAudio.versionId());
            assertThat(unmatchedAudioRights.path("attestations").isEmpty()).isTrue();
            assertThat(sourceRightsCount(
                    POSTGRES, tenant, unmatchedAudio.artifactId(), unmatchedAudio.versionId())).isZero();
            Map<String, Object> unmatchedRestorationRequest = Map.of(
                    "requestId", "product-license-j07-unmatched-restoration-" + run,
                    "artifactId", unmatchedAudio.artifactId(),
                    "artifactVersionId", unmatchedAudio.versionId(),
                    "operations", Map.of(
                            "declip", Map.of("threshold", 10),
                            "dehum", Map.of("frequencyHz", 50),
                            "denoise", Map.of("reductionDb", 20, "noiseFloorDb", -40, "trackNoise", true)));
            long artifactsBeforeDeniedRestoration = artifactCount(POSTGRES, tenant, auth.principal());
            HttpResponse<String> deniedRestoration = send(port, tenant, ownerToken,
                    "POST", AUDIO_RESTORATIONS, JSON.writeValueAsString(unmatchedRestorationRequest));
            assertThat(deniedRestoration.statusCode()).as(deniedRestoration.body()).isEqualTo(403);
            assertThat(JSON.readTree(deniedRestoration.body()).path("error").path("code").asString())
                    .isEqualTo("RIGHTS_DECISION_DENIED");
            assertThat(artifactCount(POSTGRES, tenant, auth.principal()))
                    .as("a J07 source without a matching licensed digest creates no restoration output")
                    .isEqualTo(artifactsBeforeDeniedRestoration);
            assertThat(rightsList(port, tenant, ownerToken, unmatchedAudio.artifactId(), unmatchedAudio.versionId())
                    .path("attestations").isEmpty()).isTrue();
            passed = true;
        } finally {
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            if (auth != null) auth.close();
            dropSchema(POSTGRES, schema);
            deleteBucket(LOCALSTACK, bucket);
            if (passed) Files.deleteIfExists(log);
            else System.err.println("Product verified-license integration failed; local launcher log: " + log);
            deleteTree(work);
        }
    }

    private static Upload upload(int port, String tenant, String principal, String token, String key,
            String fileName, String contentType, byte[] bytes) throws Exception {
        String digest = sha256(bytes);
        String uploadId = stageUpload(port, tenant, principal, token, key, fileName, contentType, bytes);
        HttpResponse<String> completed = completeUpload(port, tenant, token, uploadId);
        assertThat(completed.statusCode()).as("complete upload: %s", completed.body()).isEqualTo(201);
        JsonNode artifact = JSON.readTree(completed.body());
        assertThat(artifact.path("sha256").asString()).isEqualTo(digest);
        String artifactId = artifact.path("artifactId").asString();
        StoredArtifact stored = storedArtifact(POSTGRES, tenant, principal, artifactId);
        assertThat(stored.sha256()).isEqualTo(digest);
        return new Upload(uploadId, artifactId, stored.versionId(), digest);
    }

    private static void verifyJ17ProductMasterPlaybackInChromium(
            Path repo, int port, String ownerToken, JsonNode master) throws Exception {
        Path script = repo.resolve("apps/media-experience-explorer/test/dev-licensed-master-playback.mjs");
        assertThat(script).isRegularFile();
        Path viteBinary = MediaDevExplorerMasterLiveIT.findViteBinary(repo);
        Path playwrightModule = MediaDevExplorerMasterLiveIT.findPlaywrightModule(repo);
        String masterId = master.path("masterId").asString();
        JsonNode wav = master.path("wav");
        String wavId = wav.path("artifactId").asString();
        String wavVersionId = wav.path("artifactVersionId").asString();
        String wavSha256 = wav.path("sha256").asString();
        assertThat(masterId).isNotBlank();
        assertThat(wavId).isNotBlank();
        assertThat(wavVersionId).isNotBlank();
        assertThat(wavSha256).matches("[0-9a-f]{64}");

        Path log = Files.createTempFile("media-product-j17-browser-playback-", ".log");
        Process browser = null;
        boolean passed = false;
        try {
            ProcessBuilder builder = new ProcessBuilder("node", script.toString());
            builder.directory(repo.toFile());
            builder.redirectError(ProcessBuilder.Redirect.appendTo(log.toFile()));
            Map<String, String> environment = builder.environment();
            environment.put("MEDIA_J17_PLAYBACK_TOKEN", ownerToken);
            environment.put("MEDIA_J17_PLAYBACK_MASTER_ID", masterId);
            environment.put("MEDIA_J17_PLAYBACK_WAV_ID", wavId);
            environment.put("MEDIA_J17_PLAYBACK_WAV_VERSION_ID", wavVersionId);
            environment.put("MEDIA_J17_PLAYBACK_WAV_SHA256", wavSha256);
            environment.put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(port));
            environment.put("MEDIA_DEV_VITE_BINARY", viteBinary.toString());
            environment.put("MEDIA_DEV_VITE_VERSION", MediaDevExplorerMasterLiveIT.packageVersion(viteBinary));
            environment.put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwrightModule.toString());
            browser = builder.start();

            String line;
            try (BufferedReader output = new BufferedReader(
                    new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8))) {
                FutureTask<String> lineTask = new FutureTask<>(output::readLine);
                Thread reader = new Thread(lineTask, "media-product-j17-browser-playback-output");
                reader.setDaemon(true);
                reader.start();
                line = lineTask.get(120, TimeUnit.SECONDS);
            }
            assertThat(line).as("automatic-license J-17 browser event; log=" + Files.readString(log)).isNotNull();
            JsonNode event = JSON.readTree(line);
            assertThat(browser.waitFor(60, TimeUnit.SECONDS))
                    .as("automatic-license J-17 browser script exits").isTrue();
            assertThat(browser.exitValue()).as("automatic-license J-17 browser playback must pass; see " + log)
                    .isZero();
            assertThat(event.path("event").asString()).isEqualTo("licensed-master-playback-verified");
            assertThat(event.path("masterId").asString()).isEqualTo(masterId);
            assertThat(event.path("wavArtifactId").asString()).isEqualTo(wavId);
            assertThat(event.path("wavArtifactVersionId").asString()).isEqualTo(wavVersionId);
            assertThat(event.path("wavSha256").asString()).isEqualTo(wavSha256);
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
            System.out.println("J17_PRODUCT_LICENSED_BROWSER_PLAYBACK " + event);
            passed = true;
        } finally {
            if (browser != null && browser.isAlive()) stopProcessTree(browser);
            if (passed) Files.deleteIfExists(log);
            else System.err.println("Automatic-license J-17 browser playback failure log retained at " + log);
        }
    }

    private static void stopProcessTree(Process process) throws InterruptedException {
        var descendants = process.toHandle().descendants().toList();
        for (int index = descendants.size() - 1; index >= 0; index--) descendants.get(index).destroy();
        process.destroy();
        if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly();
        for (ProcessHandle descendant : descendants) if (descendant.isAlive()) descendant.destroyForcibly();
    }

    private static List<J17ProductStem> uploadJ17ProductStems(
            Path repo, JsonNode catalog, int port, String tenant, String principal, String ownerToken,
            MediaDevIssuerHeadlessAuthFixture auth, String registrarSubject, String bucket,
            PostgreSQLContainer<?> postgres, LocalStackContainer localstack, String run) throws Exception {
        Path directory = repo.resolve("examples/media-reference-pack/j17-licensed-kenney-v1");
        JsonNode manifest = JSON.readTree(Files.readString(directory.resolve("manifest.json")));
        assertThat(manifest.path("provenance").path("publisher").asString())
                .isEqualTo("Kenney (Kenney Vleugels)");
        assertThat(manifest.path("format").path("sampleRateHz").asInt()).isEqualTo(48_000);
        assertThat(manifest.path("format").path("channels").asInt()).isEqualTo(2);
        assertThat(manifest.path("format").path("frames").asInt()).isEqualTo(192_000);
        assertThat(manifest.path("masteringProfile").path("integratedLoudnessLufs").asDouble()).isEqualTo(-16.0);
        assertThat(manifest.path("masteringProfile").path("truePeakCeilingDbtp").asDouble()).isEqualTo(-1.0);
        assertThat(manifest.path("stems")).hasSize(4);

        List<J17ProductStem> uploaded = new ArrayList<>();
        for (JsonNode stem : manifest.path("stems")) {
            String role = stem.path("role").asString();
            String fileName = stem.path("path").asString();
            String pack = stem.path("source").path("pack").asString();
            String catalogEntryId = "kenney-" + pack + "-j17-" + role;
            JsonNode entry = findCatalogEntry(catalog, catalogEntryId);
            byte[] bytes = Files.readAllBytes(directory.resolve(fileName));
            String digest = sha256(bytes);
            assertThat(digest).as("manifest digest for J-17 %s", fileName)
                    .isEqualTo(stem.path("sha256").asString());
            assertThat(digest).as("product catalog digest for J-17 %s", fileName)
                    .isEqualTo(entry.path("preparedArtifactSha256").asString());

            Upload source = upload(port, tenant, principal, ownerToken,
                    "j17-product-" + run + "-" + role, fileName, "audio/wav", bytes);
            assertThat(source.sha256()).isEqualTo(digest);
            StoredArtifact stored = storedArtifact(postgres, tenant, principal, source.artifactId());
            assertThat(stored.versionId()).isEqualTo(source.versionId());
            assertThat(stored.contentType()).isEqualTo("audio/wav");
            assertThat(s3Bytes(localstack, bucket, stored)).isEqualTo(bytes);

            JsonNode rights = rightsList(port, tenant, ownerToken, source.artifactId(), source.versionId());
            J17ProductStem productStem = new J17ProductStem(
                    catalogEntryId, role, stem.path("gainDb").asDouble(), source);
            assertJ17ProductLicenseRegistration(rights, productStem, catalog, auth, registrarSubject);
            uploaded.add(productStem);
        }
        return List.copyOf(uploaded);
    }

    private static void assertJ17ProductLicenseRegistration(
            JsonNode rights, J17ProductStem stem, JsonNode catalog,
            MediaDevIssuerHeadlessAuthFixture auth, String registrarSubject) throws Exception {
        JsonNode entry = findCatalogEntry(catalog, stem.catalogEntryId());
        assertThat(rights.path("attestations")).hasSize(1);
        JsonNode attestation = rights.path("attestations").get(0);
        assertThat(attestation.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
        assertThat(attestation.path("artifactId").asString()).isEqualTo(stem.upload().artifactId());
        assertThat(attestation.path("artifactVersionId").asString()).isEqualTo(stem.upload().versionId());
        assertThat(attestation.path("contentSha256").asString()).isEqualTo(stem.upload().sha256());
        String registrarPrincipal = com.ghatana.media.runtime.MediaVerifiedIdentityContracts.oidcPrincipalId(
                auth.issuer(), registrarSubject);
        assertThat(attestation.path("attestingPrincipalId").asString()).isEqualTo(registrarPrincipal);
        assertThat(attestation.path("attestingPrincipalId").asString()).isNotEqualTo(auth.principal());

        JsonNode provenance = attestation.path("licenseProvenance");
        assertThat(provenance.path("catalogEntryId").asString()).isEqualTo(stem.catalogEntryId());
        assertThat(provenance.path("artifactOwnerPrincipalId").asString()).isEqualTo(auth.principal());
        assertThat(provenance.path("workspaceId").asString()).isEqualTo(auth.workspace());
        assertThat(provenance.path("publisher").asString()).isEqualTo("Kenney");
        assertThat(provenance.path("sourceOwner").asString()).isEqualTo("Kenney Vleugels");
        assertThat(provenance.path("sourceOwner").asString()).isNotEqualTo(auth.principal());
        assertThat(provenance.path("licenseId").asString()).isEqualTo("CC0-1.0");
        assertThat(provenance.path("licenseVersion").asString()).isEqualTo("1.0");
        assertThat(provenance.path("sourceUrl").asString())
                .isEqualTo(stem.role().equals("kick")
                        ? "https://kenney.nl/assets/impact-sounds"
                        : "https://kenney.nl/assets/digital-audio");
        assertThat(provenance.path("preparedArtifactSha256").asString()).isEqualTo(stem.upload().sha256());
        assertThat(provenance.path("verificationEvidenceRef").asString())
                .isEqualTo(entry.path("verificationEvidenceRef").asString());
        assertPreparationManifestBinding(attestation, entry);
        assertThat(stringValues(provenance.path("allowedProcessingPurposes")))
                .containsExactlyInAnyOrder(J17_MASTER_PURPOSE, J17_TRANSCODE_PURPOSE);
        assertThat(rights.path("processingAdmissionByPurpose").path(J17_MASTER_PURPOSE)
                .path("verdict").asString()).isEqualTo("ADMITTED");
        assertThat(rights.path("processingAdmissionByPurpose").path(J17_TRANSCODE_PURPOSE)
                .path("verdict").asString()).isEqualTo("ADMITTED");
    }

    private static void assertDerivedOutputRights(
            int port, String tenant, String ownerToken, String registrarPrincipal,
            String artifactId, String versionId, String sha256, List<Upload> inputs,
            Set<String> allowedPurposes, String operation) throws Exception {
        JsonNode rights = rightsList(port, tenant, ownerToken, artifactId, versionId);
        assertThat(rights.path("attestations")).hasSize(1);
        JsonNode attestation = rights.path("attestations").get(0);
        assertThat(attestation.path("origin").asString()).isEqualTo("DERIVED_LICENSE");
        assertThat(attestation.path("attestingPrincipalId").asString()).isEqualTo(registrarPrincipal);
        assertThat(attestation.path("artifactId").asString()).isEqualTo(artifactId);
        assertThat(attestation.path("artifactVersionId").asString()).isEqualTo(versionId);
        assertThat(attestation.path("contentSha256").asString()).isEqualTo(sha256);
        assertThat(stringValues(attestation.path("scopes"))).containsExactly("PROCESSING");
        assertThat(attestation.path("licenseProvenance").isNull()).isTrue();

        JsonNode provenance = attestation.path("derivedLicenseProvenance");
        assertThat(provenance.path("transformOperation").asString()).isEqualTo(operation);
        assertThat(stringValues(provenance.path("allowedProcessingPurposes")))
                .containsExactlyInAnyOrderElementsOf(allowedPurposes);
        assertThat(provenance.path("parents")).hasSize(inputs.size());
        List<String> expectedParents = inputs.stream()
                .map(input -> input.artifactId() + "@" + input.versionId() + "#sha256:" + input.sha256())
                .toList();
        List<String> actualParents = new ArrayList<>();
        for (JsonNode parent : provenance.path("parents")) {
            assertThat(parent.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
            assertThat(parent.path("licenseProvenance").path("licenseId").asString()).isEqualTo("CC0-1.0");
            actualParents.add(parent.path("artifactVersionRef").asString());
        }
        assertThat(actualParents).containsExactlyInAnyOrderElementsOf(expectedParents);
        JsonNode admissions = rights.path("processingAdmissionByPurpose");
        assertThat(admissions.size()).isEqualTo(allowedPurposes.size());
        for (String purpose : allowedPurposes) {
            assertThat(admissions.path(purpose).path("verdict").asString()).isEqualTo("ADMITTED");
        }
    }

    private static Map<String, Object> j17MasterRequest(String run, List<J17ProductStem> stems) {
        List<Map<String, Object>> placements = new ArrayList<>();
        for (J17ProductStem stem : stems) {
            placements.add(Map.of(
                    "artifactId", stem.upload().artifactId(),
                    "artifactVersionId", stem.upload().versionId(),
                    "gainDb", stem.gainDb(),
                    "pan", 0.0,
                    "startFrame", 0,
                    "fadeInFrames", 0,
                    "fadeOutFrames", 0));
        }
        return Map.of(
                "requestId", "product-license-j17-master-" + run,
                "stems", placements,
                "durationFrames", 192_000,
                "target", Map.of("integratedLufs", -16.0, "truePeakDbtp", -1.0));
    }

    private static void verifyJ17MasterArtifacts(
            int port, String tenant, String principal, String ownerToken, String bucket,
            String ffmpeg, String ffprobe, List<J17ProductStem> stems, JsonNode master) throws Exception {
        assertThat(master.path("report").path("measurement").path("targetMet").asBoolean()).isTrue();
        assertThat(master.path("report").path("stems")).hasSize(4);
        assertThat(master.path("report").path("rightsDecision").path("uploadedStems").asInt()).isEqualTo(4);
        for (int index = 0; index < stems.size(); index++) {
            J17ProductStem expected = stems.get(index);
            JsonNode actual = master.path("report").path("stems").get(index);
            assertThat(actual.path("origin").asString()).isEqualTo("UPLOADED_WITH_PROCESSING_RIGHTS");
            assertThat(actual.path("artifactId").asString()).isEqualTo(expected.upload().artifactId());
            assertThat(actual.path("artifactVersionId").asString()).isEqualTo(expected.upload().versionId());
            assertThat(actual.path("gainDb").asDouble()).isEqualTo(expected.gainDb());
        }

        JsonNode wav = master.path("wav");
        JsonNode flac = master.path("flac");
        JsonNode report = master.path("reportArtifact");
        String wavId = wav.path("artifactId").asString();
        String wavVersion = wav.path("artifactVersionId").asString();
        String wavSha = wav.path("sha256").asString();
        String flacId = flac.path("artifactId").asString();
        String flacVersion = flac.path("artifactVersionId").asString();
        String flacSha = flac.path("sha256").asString();
        String reportId = report.path("artifactId").asString();
        String reportVersion = report.path("artifactVersionId").asString();
        String reportSha = report.path("sha256").asString();

        StoredArtifact wavRow = storedArtifact(POSTGRES, tenant, principal, wavId);
        StoredArtifact flacRow = storedArtifact(POSTGRES, tenant, principal, flacId);
        StoredArtifact reportRow = storedArtifact(POSTGRES, tenant, principal, reportId);
        assertThat(wavRow.versionId()).isEqualTo(wavVersion);
        assertThat(flacRow.versionId()).isEqualTo(flacVersion);
        assertThat(reportRow.versionId()).isEqualTo(reportVersion);
        assertThat(wavRow.contentType()).isEqualTo("audio/wav");
        assertThat(flacRow.contentType()).isEqualTo("audio/flac");
        assertThat(reportRow.contentType()).isEqualTo("application/json");
        byte[] wavBytes = s3Bytes(LOCALSTACK, bucket, wavRow);
        byte[] flacBytes = s3Bytes(LOCALSTACK, bucket, flacRow);
        byte[] reportBytes = s3Bytes(LOCALSTACK, bucket, reportRow);
        assertThat(wavRow.sha256()).isEqualTo(wavSha);
        assertThat(flacRow.sha256()).isEqualTo(flacSha);
        assertThat(reportRow.sha256()).isEqualTo(reportSha);
        assertThat(sha256(wavBytes)).isEqualTo(wavSha);
        assertThat(sha256(flacBytes)).isEqualTo(flacSha);
        assertThat(sha256(reportBytes)).isEqualTo(reportSha);
        assertThat(JSON.readTree(reportBytes)).isEqualTo(master.path("report"));
        assertThat(exactContent(port, tenant, ownerToken, wavId, wavVersion, wavSha, "audio/wav"))
                .isEqualTo(wavBytes);
        assertThat(exactContent(port, tenant, ownerToken, flacId, flacVersion, flacSha, "audio/flac"))
                .isEqualTo(flacBytes);
        assertThat(exactContent(port, tenant, ownerToken, reportId, reportVersion, reportSha, "application/json"))
                .isEqualTo(reportBytes);

        Path wavPath = Files.createTempFile("media-product-j17-master-", ".wav");
        Path flacPath = Files.createTempFile("media-product-j17-master-", ".flac");
        double[] independent;
        try {
            Files.write(wavPath, wavBytes);
            Files.write(flacPath, flacBytes);
            JsonNode wavAudio = probeAudio(ffprobe, wavBytes, "wav");
            assertThat(wavAudio.path("codec_name").asString()).isEqualTo("pcm_s16le");
            assertThat(wavAudio.path("sample_fmt").asString()).isEqualTo("s16");
            assertThat(wavAudio.path("bits_per_sample").asInt()).isEqualTo(16);
            assertThat(wavAudio.path("sample_rate").asString()).isEqualTo("48000");
            assertThat(wavAudio.path("channels").asInt()).isEqualTo(2);
            assertThat(wavAudio.path("time_base").asString()).isEqualTo("1/48000");
            assertThat(wavAudio.path("duration_ts").asLong()).isEqualTo(192_000L);
            JsonNode flacAudio = probeAudio(ffprobe, flacBytes, "flac");
            assertThat(flacAudio.path("codec_name").asString()).isEqualTo("flac");
            assertThat(flacAudio.path("bits_per_raw_sample").asString()).isEqualTo("16");
            assertThat(flacAudio.path("sample_rate")).isEqualTo(wavAudio.path("sample_rate"));
            assertThat(flacAudio.path("channels")).isEqualTo(wavAudio.path("channels"));
            assertThat(flacAudio.path("duration_ts")).isEqualTo(wavAudio.path("duration_ts"));
            independent = ebur128(ffmpeg, wavPath);
            assertThat(decodePcm(ffmpeg, wavPath)).isEqualTo(decodePcm(ffmpeg, flacPath));
        } finally {
            Files.deleteIfExists(wavPath);
            Files.deleteIfExists(flacPath);
        }
        double reportLufs = master.path("report").path("measurement").path("integratedLufs").asDouble();
        double reportPeak = master.path("report").path("measurement").path("truePeakDbtp").asDouble();
        assertThat(independent[0]).as("independent FFmpeg EBU R128 reading")
                .isBetween(-16.25, -15.75);
        assertThat(reportLufs).as("mastering report LUFS is within the selected ±0.25 LU profile")
                .isBetween(-16.25, -15.75);
        assertThat(reportPeak).as("mastering report true peak respects -1 dBTP")
                .isLessThanOrEqualTo(-1.0);
        assertThat(independent[1]).as("independent FFmpeg true peak respects -1 dBTP")
                .isLessThanOrEqualTo(-1.0);
        assertThat(independent[0]).isCloseTo(reportLufs, org.assertj.core.data.Offset.offset(0.5));
        assertThat(independent[1]).isCloseTo(reportPeak, org.assertj.core.data.Offset.offset(0.5));
        assertThat(fullScaleSamples(wavBytes)).as("mastered WAV has no full-scale samples").isZero();
    }

    private static void assertPersistedExactArtifact(
            int port, String tenant, String principal, String ownerToken, String bucket, JsonNode artifact,
            String contentType, PostgreSQLContainer<?> postgres, LocalStackContainer localstack) throws Exception {
        String artifactId = artifact.path("artifactId").asString();
        String versionId = artifact.path("artifactVersionId").asString();
        String sha = artifact.path("sha256").asString();
        StoredArtifact row = storedArtifact(postgres, tenant, principal, artifactId);
        assertThat(row.versionId()).isEqualTo(versionId);
        assertThat(row.contentType()).isEqualTo(contentType);
        assertThat(row.sha256()).isEqualTo(sha);
        byte[] stored = s3Bytes(localstack, bucket, row);
        assertThat(sha256(stored)).isEqualTo(sha);
        assertThat(exactContent(port, tenant, ownerToken, artifactId, versionId, sha, contentType)).isEqualTo(stored);
    }

    private static JsonNode probeAudio(String ffprobe, byte[] bytes, String extension) throws Exception {
        Path file = Files.createTempFile("media-product-j17-probe-", "." + extension);
        try {
            Files.write(file, bytes);
            Process process = new ProcessBuilder(ffprobe, "-v", "error", "-show_streams", "-show_format",
                    "-of", "json", file.toString()).redirectErrorStream(false).start();
            byte[] output = process.getInputStream().readAllBytes();
            byte[] error = process.getErrorStream().readAllBytes();
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as(new String(error, StandardCharsets.UTF_8)).isZero();
            JsonNode probe = JSON.readTree(new String(output, StandardCharsets.UTF_8));
            JsonNode audio = null;
            for (JsonNode stream : probe.path("streams")) {
                if ("audio".equals(stream.path("codec_type").asString())) audio = stream;
            }
            assertThat(audio).as("independent FFprobe audio stream").isNotNull();
            return audio;
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static double[] ebur128(String ffmpeg, Path file) throws Exception {
        Process process = new ProcessBuilder(ffmpeg, "-nostdin", "-nostats", "-hide_banner", "-i",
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

    private static byte[] decodePcm(String ffmpeg, Path file) throws Exception {
        Process process = new ProcessBuilder(ffmpeg, "-nostdin", "-v", "error", "-i", file.toString(),
                "-f", "s16le", "-acodec", "pcm_s16le", "-").start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        process.getInputStream().transferTo(output);
        String error = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(error).isZero();
        return output.toByteArray();
    }

    private static long fullScaleSamples(byte[] wav) {
        int dataLength = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN).getInt(40);
        ByteBuffer samples = ByteBuffer.wrap(wav, 44, dataLength).order(ByteOrder.LITTLE_ENDIAN);
        long count = 0;
        while (samples.remaining() >= 2) {
            if (Math.abs(samples.getShort()) >= Short.MAX_VALUE) count++;
        }
        return count;
    }

    private static byte[] exactContent(
            int port, String tenant, String token, String artifactId, String version, String sha, String contentType)
            throws Exception {
        String path = "/dev/v1/artifacts/" + encodePath(artifactId) + "/content?versionId="
                + encodeQuery(version) + "&version=" + encodeQuery("sha256:" + sha);
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenant)
                .timeout(Duration.ofSeconds(20))
                .GET()
                .build();
        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).as("version-pinned artifact read: %s", path).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).contains(contentType);
        assertThat(sha256(response.body())).isEqualTo(sha);
        return response.body();
    }

    private static List<String> stringValues(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(value.asString()));
        return values;
    }

    private static String encodePath(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String encodeQuery(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String stageUpload(int port, String tenant, String principal, String token, String key,
            String fileName, String contentType, byte[] bytes) throws Exception {
        String digest = sha256(bytes);
        Map<String, Object> beginBody = Map.of(
                "tenantId", tenant,
                "principalId", principal,
                "fileName", fileName,
                "contentType", contentType,
                "expectedSizeBytes", bytes.length,
                "expectedSha256", digest,
                "classification", "INTERNAL",
                "retention", "P30D",
                "metadata", Map.of("fixture", "licensed-product-ingestion-integration"));
        HttpResponse<String> begin = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/api/v1/artifacts/uploads"))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenant)
                .header("Idempotency-Key", "product-license-upload-" + key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(beginBody), StandardCharsets.UTF_8))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(begin.statusCode()).as("begin upload: %s", begin.body()).isEqualTo(201);
        String uploadId = JSON.readTree(begin.body()).path("uploadId").asString();
        assertThat(uploadId).isNotBlank();

        HttpResponse<String> chunk = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + port + "/api/v1/artifacts/uploads/" + uploadId + "/chunks/0"))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenant)
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(chunk.statusCode()).as("append upload chunk: %s", chunk.body()).isEqualTo(200);
        assertThat(JSON.readTree(chunk.body()).path("bytesReceived").asLong()).isEqualTo(bytes.length);
        return uploadId;
    }

    private static String completedUploadArtifactId(
            PostgreSQLContainer<?> postgres, String tenant, String uploadId) throws Exception {
        try (var connection = DriverManager.getConnection(
                     postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                var statement = connection.prepareStatement(
                        "SELECT artifact_id FROM media_upload_sessions "
                                + "WHERE tenant_id=? AND upload_id=? AND status='COMPLETED'")) {
            statement.setString(1, tenant);
            statement.setString(2, uploadId);
            try (var row = statement.executeQuery()) {
                assertThat(row.next())
                        .as("completed upload remains durable after rights registration failure")
                        .isTrue();
                String artifactId = row.getString("artifact_id");
                assertThat(artifactId).isNotBlank();
                assertThat(row.next()).isFalse();
                return artifactId;
            }
        }
    }

    private static void installSourceRightsInsertFailure(
            PostgreSQLContainer<?> postgres, String tenant, String run) throws Exception {
        String function = "lic_src_block_" + run;
        String trigger = "lic_src_block_tr_" + run;
        // `run` is generated from lowercase hex, so it is safe as an identifier suffix; tenant is likewise
        // generated locally and contains no SQL quoting characters.
        try (var connection = DriverManager.getConnection(
                     postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                var statement = connection.createStatement()) {
            statement.execute("CREATE FUNCTION " + function + "() RETURNS trigger LANGUAGE plpgsql AS $$ "
                    + "BEGIN IF NEW.tenant_id = '" + tenant + "' "
                    + "THEN RAISE EXCEPTION 'injected license source-rights failure'; "
                    + "END IF; RETURN NEW; END $$");
            statement.execute("CREATE TRIGGER " + trigger
                    + " BEFORE INSERT ON media_source_records FOR EACH ROW EXECUTE FUNCTION " + function + "()");
        }
    }

    private static void removeSourceRightsInsertFailure(PostgreSQLContainer<?> postgres, String run) {
        String function = "lic_src_block_" + run;
        String trigger = "lic_src_block_tr_" + run;
        try (var connection = DriverManager.getConnection(
                     postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                var statement = connection.createStatement()) {
            statement.execute("DROP TRIGGER IF EXISTS " + trigger + " ON media_source_records");
            statement.execute("DROP FUNCTION IF EXISTS " + function + "()");
        } catch (Exception unavailable) {
            throw new IllegalStateException("test source-rights failure trigger could not be removed", unavailable);
        }
    }

    private static HttpResponse<String> completeUpload(int port, String tenant, String token, String uploadId)
            throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/api/v1/artifacts/uploads/" + uploadId + "/complete"))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenant)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("", StandardCharsets.UTF_8))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String assertLicensedRegistration(JsonNode rights, Upload upload, JsonNode catalogEntry,
            MediaDevIssuerHeadlessAuthFixture auth, String registrarSubject) throws Exception {
        assertThat(rights.path("attestations")).hasSize(1);
        JsonNode attestation = rights.path("attestations").get(0);
        assertThat(attestation.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
        assertThat(attestation.path("artifactId").asString()).isEqualTo(upload.artifactId());
        assertThat(attestation.path("artifactVersionId").asString()).isEqualTo(upload.versionId());
        assertThat(attestation.path("contentSha256").asString()).isEqualTo(upload.sha256());
        String registrarPrincipal = com.ghatana.media.runtime.MediaVerifiedIdentityContracts.oidcPrincipalId(
                auth.issuer(), registrarSubject);
        assertThat(attestation.path("attestingPrincipalId").asString()).isEqualTo(registrarPrincipal);

        JsonNode provenance = attestation.path("licenseProvenance");
        assertThat(provenance.path("catalogEntryId").asString()).isEqualTo(catalogEntry.path("id").asString());
        assertThat(provenance.path("catalogVersion").asString()).isEqualTo(catalogEntry.path("catalogVersion").asString());
        assertThat(provenance.path("artifactOwnerPrincipalId").asString()).isEqualTo(auth.principal());
        assertThat(provenance.path("workspaceId").asString()).isEqualTo(auth.workspace());
        assertThat(provenance.path("sourceOwner").asString()).isEqualTo(catalogEntry.path("sourceOwner").asString());
        assertThat(provenance.path("licenseId").asString()).isEqualTo(catalogEntry.path("licenseId").asString());
        assertThat(provenance.path("verificationEvidenceRef").asString())
                .isEqualTo(catalogEntry.path("verificationEvidenceRef").asString());
        assertThat(provenance.path("preparedArtifactSha256").asString()).isEqualTo(upload.sha256());
        assertPreparationManifestBinding(attestation, catalogEntry);

        assertThat(rights.path("processingAdmissionByPurpose").path(ATTACH_SOURCE_PURPOSE)
                .path("verdict").asString()).isEqualTo("ADMITTED");
        assertThat(rights.path("processingAdmissionByPurpose").path(RECORDING_RENDER_PURPOSE)
                .path("verdict").asString()).isEqualTo("ADMITTED");
        return attestation.path("attestationId").asString();
    }

    private static void assertPreparationManifestBinding(JsonNode attestation, JsonNode catalogEntry) {
        JsonNode provenance = attestation.path("licenseProvenance");
        assertThat(provenance.path("preparationManifestRef").asString())
                .isEqualTo(catalogEntry.path("preparationManifestRef").asString());
        assertThat(provenance.path("preparationManifestSha256").asString())
                .isEqualTo(catalogEntry.path("preparationManifestSha256").asString());
    }

    private static void assertSourceRights(LicensedSourceRights sourceRights, Upload upload,
            MediaDevIssuerHeadlessAuthFixture auth, JsonNode catalogEntry, String attestationId,
            String registrarSubject) {
        String registrarPrincipal = com.ghatana.media.runtime.MediaVerifiedIdentityContracts.oidcPrincipalId(
                auth.issuer(), registrarSubject);
        assertThat(sourceRights.sha256()).isEqualTo(upload.sha256());
        assertThat(sourceRights.principalId()).isEqualTo(auth.principal());
        assertThat(sourceRights.sourceOwnerId()).isEqualTo(catalogEntry.path("sourceOwner").asString());
        assertThat(sourceRights.sourceOwnerId()).isNotEqualTo(auth.principal());
        assertThat(sourceRights.workspaceId()).isEqualTo(auth.workspace());
        assertThat(sourceRights.sourceKind()).isEqualTo("LICENSED_NONHUMAN");
        assertThat(sourceRights.allowedOperationPurposePairs()).isEqualTo(
                "PAIR_V1:media.operation-slice.attach-source-asset=media.project.source-asset.attach"
                        + ",media.operation.action.submit-render=media.recording.render");
        assertThat(sourceRights.registeredBy()).isEqualTo(registrarPrincipal);
        assertThat(sourceRights.provenanceRef()).isEqualTo("verified-license:" + attestationId);
        assertThat(sourceRights.licenseAttestationId()).isEqualTo(attestationId);
    }

    private static LicensedSourceRights readSourceRights(
            PostgreSQLContainer<?> postgres, String tenant, String artifactId, String versionId) throws Exception {
        try (var connection = DriverManager.getConnection(
                     postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                var statement = connection.prepareStatement("""
                        SELECT source_sha256,principal_id,source_owner_id,source_workspace_id,source_kind,
                               allowed_operation_purpose_pairs_csv,registered_by,provenance_ref,license_attestation_id
                          FROM media_source_records
                         WHERE tenant_id=? AND artifact_id=? AND source_version=?
                        """)) {
            statement.setString(1, tenant);
            statement.setString(2, artifactId);
            statement.setString(3, versionId);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).as("durable product-registered source-rights row").isTrue();
                LicensedSourceRights result = new LicensedSourceRights(
                        row.getString("source_sha256"), row.getString("principal_id"),
                        row.getString("source_owner_id"), row.getString("source_workspace_id"),
                        row.getString("source_kind"), row.getString("allowed_operation_purpose_pairs_csv"),
                        row.getString("registered_by"), row.getString("provenance_ref"),
                        row.getString("license_attestation_id"));
                assertThat(row.next()).as("only one source-rights row per exact licensed version").isFalse();
                return result;
            }
        }
    }

    private static long sourceRightsCount(
            PostgreSQLContainer<?> postgres, String tenant, String artifactId, String versionId) throws Exception {
        try (var connection = DriverManager.getConnection(
                     postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                var statement = connection.prepareStatement("""
                        SELECT COUNT(*) FROM media_source_records
                         WHERE tenant_id=? AND artifact_id=? AND source_version=?
                        """)) {
            statement.setString(1, tenant);
            statement.setString(2, artifactId);
            statement.setString(3, versionId);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getLong(1);
            }
        }
    }

    private static long artifactCount(
            PostgreSQLContainer<?> postgres, String tenant, String principal) throws Exception {
        try (var connection = DriverManager.getConnection(
                     postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                var statement = connection.prepareStatement(
                        "SELECT COUNT(*) FROM media_artifacts WHERE tenant_id=? AND principal_id=?")) {
            statement.setString(1, tenant);
            statement.setString(2, principal);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getLong(1);
            }
        }
    }

    private static JsonNode rightsList(int port, String tenant, String token, String artifactId, String versionId)
            throws Exception {
        return get(port, tenant, token, "/dev/v1/rights/artifacts/" + artifactId + "/versions/" + versionId
                + "/attestations", 200);
    }

    private static String executable(String environmentKey, String binary) {
        String configured = System.getenv(environmentKey);
        if (configured != null && !configured.isBlank()) return configured;
        String path = System.getenv().getOrDefault("PATH", "");
        for (String directory : path.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
            Path candidate = Path.of(directory).resolve(binary);
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return candidate.toAbsolutePath().toString();
        }
        throw new AssertionError("Required local integration executable is unavailable: " + binary);
    }

    private static void verifyDecodableAudio(String ffmpeg, byte[] bytes) throws Exception {
        Path input = Files.createTempFile("media-product-license-audio-output-", ".wav");
        try {
            Files.write(input, bytes);
            Process process = new ProcessBuilder(ffmpeg, "-nostdin", "-v", "error", "-i", input.toString(),
                    "-f", "null", "-").redirectErrorStream(true).start();
            byte[] diagnostics = process.getInputStream().readAllBytes();
            assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("FFmpeg output decode finishes").isTrue();
            assertThat(process.exitValue()).as("FFmpeg independently decodes product-path output: %s",
                    new String(diagnostics, StandardCharsets.UTF_8)).isZero();
        } finally {
            Files.deleteIfExists(input);
        }
    }

    private static JsonNode findCatalogEntry(JsonNode catalog, String entryId) {
        for (JsonNode entry : catalog.path("entries")) {
            if (entryId.equals(entry.path("id").asString())) return entry;
        }
        throw new AssertionError("product source catalog lacks expected entry " + entryId);
    }

    private static List<String> catalogPreparedDigests(JsonNode catalog) {
        List<String> digests = new ArrayList<>();
        for (JsonNode entry : catalog.path("entries")) {
            digests.add(entry.path("preparedArtifactSha256").asString());
        }
        return List.copyOf(digests);
    }

    /** Isolates the product journey from ambient license credentials while retaining explicit test credentials. */
    private static Process startProductLauncher(String classpath, Map<String, String> environment, Path log)
            throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder builder = new ProcessBuilder(java, "-cp", classpath,
                "com.ghatana.media.launcher.MediaLauncher");
        builder.environment().keySet().removeIf(name -> name.startsWith("MEDIA_DEV_LICENSE_")
                || name.startsWith("MEDIA_LICENSE_"));
        builder.environment().putAll(environment);
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        return builder.start();
    }

    private static Path mediaRepositoryRoot() {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (!Files.isRegularFile(root.resolve(LICENSE_CATALOG))) {
            root = root.getParent();
            if (root == null) throw new AssertionError("Could not locate the Media repository root");
        }
        return root;
    }
}
