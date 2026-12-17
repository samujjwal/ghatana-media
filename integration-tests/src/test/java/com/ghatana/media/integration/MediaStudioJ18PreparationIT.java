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

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** Live launcher coverage for the read-only, exact-revision J18 Studio preparation query. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaStudioJ18PreparationIT {
    private static final String LICENSE_CATALOG = "config/development/verified-source-license-catalog.json";
    private static final String J18_VIDEO_A = "media.verified-license.j18.video-a.v1";

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void licensedUploadRegistersExactProcessingRightsButTimelineAttachFailsClosedWithoutPolicy() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-studio-j18-" + run;
        String subject = "studio-j18-preparation-" + run;
        String bucket = "studio-j18-" + run;
        String schema = "media_dev_j18preparation_" + run;
        Path services = Files.createTempDirectory("media-studio-j18-services-");
        Path log = Files.createTempFile("media-studio-j18-launcher-", ".log");
        Path repo = mediaRepositoryRoot();
        Path catalogFile = repo.resolve(LICENSE_CATALOG);
        Path videoFile = repo.resolve("examples/media-reference-pack/j18-licensed-v1/prepared/video-a.mp4");
        Path preparationManifestFile = repo.resolve(
                "examples/media-reference-pack/j18-licensed-v1/prepared/manifest.json");
        int port = MediaDevProjectTimelineRestartIT.freePort();
        Process launcher = null;

        try (MediaDevIssuerHeadlessAuthFixture auth = new MediaDevIssuerHeadlessAuthFixture(
                POSTGRES, services.resolve("shared-auth"), run, tenant, subject, Set.of(
                        "media.operation-slice.create-project.v1",
                        "media.operation.project-timeline.read.v1",
                        "media.operation.project-timeline.write.v1"))) {
            String token;
            assertThat(catalogFile).isRegularFile();
            assertThat(videoFile).isRegularFile();
            assertThat(preparationManifestFile).isRegularFile();
            JsonNode catalog = JSON.readTree(Files.readAllBytes(catalogFile));
            JsonNode catalogEntry = findCatalogEntry(catalog, J18_VIDEO_A);
            String preparationManifestSha256 = sha256(Files.readAllBytes(preparationManifestFile));
            assertThat(catalogEntry.path("preparationManifestRef").asString())
                    .isEqualTo("repo:examples/media-reference-pack/j18-licensed-v1/prepared/manifest.json");
            assertThat(catalogEntry.path("preparationManifestSha256").asString())
                    .isEqualTo(preparationManifestSha256);
            byte[] videoBytes = Files.readAllBytes(videoFile);
            String videoSha256 = sha256(videoBytes);
            assertThat(catalogEntry.path("preparedArtifactSha256").asString()).isEqualTo(videoSha256);
            assertThat(catalogEntry.path("scope").asString()).isEqualTo("PROCESSING");
            assertThat(catalogEntry.path("allowedProcessingPurposes").toString())
                    .contains("media.project.source-asset.attach", "media.recording.render");

            try (var s3 = s3(LOCALSTACK)) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }

            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = new HashMap<>(environment(
                    POSTGRES, LOCALSTACK, bucket, port, schema));
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            environment.put("MEDIA_DEV_ERASURE_ENABLED", "true");
            environment.put("MEDIA_DEV_ERASURE_REQUIRE_OIDC", "true");
            environment.put("MEDIA_PROJECT_TIMELINE_DEV_ENABLED", "true");
            environment.put("MEDIA_DEV_TIMELINE_EDIT_RECEIPT_ENABLED", "true");
            environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            environment.put("MEDIA_RIGHTS_AUTHORITY", "postgresql");
            environment.put("MEDIA_SOURCE_AUTHORIZATION_AUTHORITY_ID",
                    "postgresql-media-source-authorization");
            auth.configure(environment);
            environment.put("MEDIA_LICENSE_SOURCE_CATALOG_FILE", catalogFile.toAbsolutePath().toString());
            environment.put("MEDIA_LICENSE_EVIDENCE_ROOT", repo.toAbsolutePath().normalize().toString());
            String registrarSubject = "studio-j18-license-registrar-" + run;
            Path registrarSecret = services.resolve("product-license-registrar.secret");
            auth.configureProductLicenseRegistrar(environment, registrarSubject, registrarSecret);
            token = auth.syntheticHumanExplorerToken(List.of(
                    "media:artifact:create", "media:artifact:write", "media:artifact:read",
                    "media:project:dev:create", "media:project:dev:read", "media:project:dev:write"), 840);
            launcher = startProductLauncher(classpath, environment, log);
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, token);

            JsonNode projectContext = get(port, tenant, token, "/dev/v1/context", 200);
            String workspaceId = projectContext.path("selectedAuthorizedWorkspaceId").asString();
            assertThat(workspaceId).isEqualTo(auth.workspace());

            JsonNode created = post(port, tenant, token, "/dev/v1/projects", Map.of(
                    "selectedAuthorizedWorkspaceId", workspaceId,
                    "title", "J18 licensed video preparation fixture",
                    "requestId", "studio-j18-project-" + run), 201);
            String projectId = created.path("project").path("projectId").asString();
            String initialRevisionId = created.path("initialRevision").path("revisionId").asString();
            assertThat(projectId).isNotBlank();
            assertThat(initialRevisionId).isNotBlank();

            JsonNode timeline = post(port, tenant, token,
                    "/dev/v1/projects/" + projectId + "/timelines", Map.of(
                            "expectedHeadRevisionId", initialRevisionId,
                            "timelineId", "timeline-main",
                            "requestId", "studio-j18-timeline-" + run), 201);
            String exactRevisionId = timeline.path("revision").path("revisionId").asString();
            assertThat(exactRevisionId).isNotBlank();
            JsonNode projectReadback = get(port, tenant, token, "/dev/v1/projects/" + projectId, 200);
            assertThat(projectReadback.path("currentRevision").path("revisionId").asString())
                    .isEqualTo(exactRevisionId);

            String requestId = "studio-j18-prepare-" + run;
            String preparationPath = "/dev/v1/projects/" + projectId + "/revisions/" + exactRevisionId
                    + "?prepareRender=j18&requestId=" + requestId + "&purposeRef=purpose-render";
            HttpResponse<String> denied = send(port, tenant, token, "GET", preparationPath, null);
            assertThat(denied.statusCode()).as(denied.body()).isEqualTo(422);
            JsonNode deniedBody = JSON.readTree(denied.body());
            assertThat(deniedBody.path("error").path("code").asString())
                    .isEqualTo("SOURCE_UNAVAILABLE");
            assertThat(denied.headers().firstValue("Cache-Control").orElse(""))
                    .isEqualTo("private, no-store");

            JsonNode after = get(port, tenant, token, "/dev/v1/projects/" + projectId, 200);
            assertThat(after.path("currentRevision").path("revisionId").asString())
                    .as("read-only preparation denial must not advance the exact project head")
                    .isEqualTo(exactRevisionId);

            String videoArtifactId = upload(port, tenant, auth.principal(), token,
                    "studio-j18-video-" + run, "video-a.mp4", "video/mp4", videoBytes);
            StoredArtifact video = storedArtifact(POSTGRES, tenant, auth.principal(), videoArtifactId);
            assertThat(video.sha256()).isEqualTo(videoSha256);
            JsonNode sourceRights = get(port, tenant, token,
                    "/dev/v1/rights/artifacts/" + videoArtifactId + "/versions/" + video.versionId()
                            + "/attestations", 200);
            JsonNode attestations = sourceRights.path("attestations");
            assertThat(attestations).hasSize(1);
            JsonNode attestation = attestations.get(0);
            assertThat(attestation.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
            assertThat(attestation.path("artifactId").asString()).isEqualTo(videoArtifactId);
            assertThat(attestation.path("artifactVersionId").asString()).isEqualTo(video.versionId());
            assertThat(attestation.path("contentSha256").asString()).isEqualTo(videoSha256);
            assertThat(attestation.path("attestingPrincipalId").asString()).isEqualTo(
                    com.ghatana.media.runtime.MediaVerifiedIdentityContracts.oidcPrincipalId(
                            auth.issuer(), registrarSubject));
            assertThat(attestation.path("licenseProvenance").path("catalogEntryId").asString())
                    .isEqualTo(J18_VIDEO_A);
            assertThat(attestation.path("licenseProvenance").path("preparedArtifactSha256").asString())
                    .isEqualTo(videoSha256);
            assertThat(attestation.path("licenseProvenance").path("preparationManifestRef").asString())
                    .isEqualTo(catalogEntry.path("preparationManifestRef").asString());
            assertThat(attestation.path("licenseProvenance").path("preparationManifestSha256").asString())
                    .isEqualTo(preparationManifestSha256);
            assertThat(attestation.path("licenseProvenance").path("artifactOwnerPrincipalId").asString())
                    .isEqualTo(auth.principal());
            assertThat(sourceRights.path("processingAdmissionByPurpose")
                    .path("media.project.source-asset.attach").path("verdict").asString()).isEqualTo("ADMITTED");
            assertThat(sourceRights.path("processingAdmissionByPurpose")
                    .path("media.recording.render").path("verdict").asString()).isEqualTo("ADMITTED");

            Map<String, Object> timelineEdit = Map.of(
                    "expectedHeadRevisionId", exactRevisionId,
                    "requestId", "studio-j18-video-edit-" + run,
                    "edits", List.of(
                            Map.of("type", "addScene", "sceneId", "scene-video", "order", 0),
                            Map.of("type", "addTrack", "trackId", "track-video", "sceneId", "scene-video",
                                    "trackKind", "VIDEO", "order", 0),
                            videoClip("clip-video", videoArtifactId, video.versionId())));
            String timelineEditPath = "/dev/v1/projects/" + projectId
                    + "/timelines/timeline-main/edits";
            HttpResponse<String> rejectedEdit = send(port, tenant, token, "POST", timelineEditPath,
                    JSON.writeValueAsString(timelineEdit));
            assertThat(rejectedEdit.statusCode()).as(rejectedEdit.body()).isEqualTo(503);
            JsonNode rejectedBody = JSON.readTree(rejectedEdit.body());
            assertThat(rejectedBody.path("error").path("code").asString())
                    .isEqualTo("SOURCE_USE_AUTHORITY_UNAVAILABLE");

            JsonNode afterRejectedEdit = get(port, tenant, token, "/dev/v1/projects/" + projectId, 200);
            assertThat(afterRejectedEdit.path("currentRevision").path("revisionId").asString())
                    .as("unavailable source-use authority must not commit a timeline revision")
                    .isEqualTo(exactRevisionId);
            assertThat(afterRejectedEdit.path("currentRevision").path("timelines").get(0)
                    .path("graph").path("clips")).isEmpty();
            JsonNode originalRevision = get(port, tenant, token,
                    "/dev/v1/projects/" + projectId + "/revisions/" + exactRevisionId, 200)
                    .path("revision");
            assertThat(originalRevision.path("revisionId").asString()).isEqualTo(exactRevisionId);
            assertThat(originalRevision.path("timelines").get(0).path("graph").path("clips")).isEmpty();

            // The hosted browser must read this exact revision without submitting a render.
            Process studio = MediaDevIssuerHeadlessRestartIT.startJ18StudioBrowser(auth, tenant, auth.principal(),
                    port, projectId, exactRevisionId, auth.token(List.of(
                            "media:artifact:create", "media:artifact:write", "media:artifact:read",
                            "media:project:dev:create", "media:project:dev:read", "media:project:dev:write")),
                    services, true);
            try (BufferedReader events = new BufferedReader(new InputStreamReader(
                    studio.getInputStream(), StandardCharsets.UTF_8))) {
                JsonNode opened = MediaDevIssuerHeadlessRestartIT.readJ18StudioEvent(
                        events, studio, "studio-j18-project-opened", services);
                assertThat(opened.path("projectId").asString()).isEqualTo(projectId);
                assertThat(opened.path("revisionId").asString()).isEqualTo(exactRevisionId);
                assertThat(studio.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(studio.exitValue()).isZero();
            } finally {
                if (studio.isAlive()) studio.destroyForcibly();
            }
        } finally {
            if (launcher != null) stopLauncher(launcher);
            deleteBucket(LOCALSTACK, bucket);
            dropSchema(POSTGRES, schema);
            deleteTree(services);
            Files.deleteIfExists(log);
        }
    }

    private static Map<String, Object> videoClip(String clipId, String artifactId, String artifactVersionId) {
        Map<String, Object> sourceStart = Map.of("ticks", "0", "rateNumerator", "25", "rateDenominator", "1",
                "clock", "SOURCE_PRESENTATION");
        Map<String, Object> sourceEnd = Map.of("ticks", "100", "rateNumerator", "25", "rateDenominator", "1",
                "clock", "SOURCE_PRESENTATION");
        return Map.of("type", "putClip", "clip", Map.of(
                "clipId", clipId, "sceneId", "scene-video", "trackId", "track-video",
                "source", Map.of("artifactId", artifactId, "artifactVersionId", artifactVersionId),
                "sourceIn", sourceStart, "sourceOut", sourceEnd,
                "storyStart", Map.of("ticks", "0", "rateNumerator", "25", "rateDenominator", "1",
                        "clock", "STORY"),
                "storyDuration", Map.of("ticks", "100", "rateNumerator", "25", "rateDenominator", "1",
                        "clock", "STORY")));
    }

    private static JsonNode findCatalogEntry(JsonNode catalog, String entryId) {
        for (JsonNode entry : catalog.path("entries")) {
            if (entryId.equals(entry.path("id").asString())) return entry;
        }
        throw new AssertionError("verified-source license catalog lacks expected J18 video entry");
    }

    private static Path mediaRepositoryRoot() {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (!Files.isRegularFile(root.resolve(LICENSE_CATALOG))) {
            root = root.getParent();
            if (root == null) throw new AssertionError("Could not locate the Media repository root");
        }
        return root;
    }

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
}
