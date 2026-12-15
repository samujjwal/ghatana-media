package com.ghatana.media.integration;

import com.ghatana.media.production.AnimationSpecCompiler;
import com.ghatana.media.production.animation.AnimationRenderer;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import tools.jackson.databind.JsonNode;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.node.ObjectNode;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.ffmpeg;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.ffprobe;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/**
 * J-12 {@code media.dev.outcome-two-dimensional-animation} against REAL processes: the real launcher with the durable
 * PostgreSQL + S3 artifact store and request ledger (Testcontainers) and real FFmpeg/ffprobe.
 *
 * <p>A keyframed scene (rectangle, ellipse, fading rectangle and an uploaded image asset with a PROCESSING rights
 * statement) is rendered through {@code POST /dev/v1/animations/renders}. The stored MP4 is then verified independently
 * of the launcher: ffprobe (exact frame count, rational frame rate, per-frame PTS ticks), a full FFmpeg decode compared
 * with golden frames rasterized by this test from its own easing math (measured PSNR), motion-curve positions measured
 * in the decoded frames against the easing math, and the manifest's per-frame digests compared with the same scene
 * rendered in-process by the renderer (so determinism is shown across processes and across a launcher restart).
 * Fault suite: invalid spec, over budget, missing and revoked asset rights, wrong tenant, idempotent replay, a changed
 * body under the same requestId, the real encoder killed mid-render, and the launcher killed mid-render.
 * Missing runtime prerequisites FAIL the test.
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevAnimationIT {
    // Generated assets in disposable stores only. This exercises the explorer client
    // boundary without asserting real owner consent or provider qualification.
    private static final List<String> EXPLORER = List.of("media:project:dev:create", "media:project:dev:read",
            "media:project:dev:write", "media:artifact:create", "media:artifact:write", "media:artifact:read");
    private static final String RENDERS = "/dev/v1/animations/renders";
    private static final int W = 320;
    private static final int H = 180;
    private static final int FRAMES = 48;
    private static final int BG = 0xFF101828;

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void canonicalCompositedVideoJobPersistsExactResultAndOutputAcrossLauncherRestart() throws Exception {
        assertThat(ffmpeg()).as("MEDIA_DEV_RENDER_FFMPEG").isNotBlank();
        assertThat(ffprobe()).as("MEDIA_DEV_RENDER_FFPROBE").isNotBlank();
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-anim-job-" + run;
        String subject = "media-dev-anim-job-" + run;
        String bucket = "media-dev-anim-job-" + run.substring(0, 16);
        String schema = "media_dev_anim_job_" + run.substring(0, 28);
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-anim-job-services-");
        Path log = Files.createTempFile("media-dev-anim-job-process-", ".log");
        Process launcher = null;
        boolean passed = false;
        try (var auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, services, run, tenant, subject,
                java.util.Set.of("media.operation-slice.create-project.v1", "media.operation.project-timeline.read.v1",
                        "media.operation.project-timeline.write.v1", "media.operation.job.submit.v1",
                        "media.operation.artifact.derive.v1", "media.operation.action.submit-render.v1"))) {
            String principal = auth.principal();
            try (var s3 = s3(LOCALSTACK)) { s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build()); }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = new HashMap<>(environment(POSTGRES, LOCALSTACK, bucket, port, schema));
            auth.configure(environment);
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            environment.put("MEDIA_DEV_RENDER_FFMPEG", ffmpeg());
            environment.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe());
            environment.put("MEDIA_ANIMATION_OUTPUT_PROFILE_ID", "media.dev.animation.j12-h264-320x180-24fps-48f");
            environment.put("MEDIA_ANIMATION_OUTPUT_PROFILE_VERSION", "1");
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            String token = auth.syntheticHumanExplorerToken(EXPLORER, 600);
            auth.selectWorkspaceContext(port, token);

            Map<String, Object> scene = new LinkedHashMap<>();
            scene.put("width", W);
            scene.put("height", H);
            scene.put("background", "#101828");
            scene.put("fps", Map.of("numerator", 24, "denominator", 1));
            scene.put("frameCount", FRAMES);
            scene.put("assets", List.of());
            scene.put("shapes", List.of(shapeJson("moving-box", "RECTANGLE", 20, 64, 42, 36, "#FFB020",
                    List.of(new K(0, 0, 0, 1, 1, 1, "LINEAR"),
                            new K(47, 180, 12, 1, 1, 1, "LINEAR")))));
            byte[] sceneBytes = JSON.writeValueAsBytes(scene);
            String sceneArtifactId = upload(port, tenant, principal, token, run + "-scene",
                    "j12-canonical-scene-" + run + ".json", "application/json", sceneBytes);
            MediaDevLiveFixtures.StoredArtifact sceneRow = storedArtifact(POSTGRES, tenant, principal, sceneArtifactId);
            String sceneVersion = sceneRow.versionId();
            String sceneRef = sceneArtifactId + "@" + sceneVersion;
            String testProcessingAttestation = attest(port, tenant, token, sceneArtifactId, sceneVersion,
                    "canonical generated scene");
            assertThat(testProcessingAttestation).as("explicit TEST-only PROCESSING statement").isNotBlank();

            String workspaceId = get(port, tenant, token, "/dev/v1/context", 200)
                    .path("selectedAuthorizedWorkspaceId").asString();
            JsonNode createdProject = post(port, tenant, token, "/dev/v1/projects", Map.of(
                    "selectedAuthorizedWorkspaceId", workspaceId,
                    "title", "J12 canonical animation " + run,
                    "requestId", "j12-project-" + run), 201);
            String projectId = createdProject.path("project").path("projectId").asString();
            String initialRevisionId = createdProject.path("initialRevision").path("revisionId").asString();
            assertThat(projectId).isNotBlank();
            assertThat(initialRevisionId).isNotBlank();

            JsonNode timelineCreated = post(port, tenant, token,
                    "/dev/v1/projects/" + projectId + "/timelines", Map.of(
                            "expectedHeadRevisionId", initialRevisionId,
                            "timelineId", "timeline-main",
                            "requestId", "j12-timeline-" + run), 201);
            String timelineRevisionId = timelineCreated.path("revision").path("revisionId").asString();
            Map<String, Object> sourceIn = Map.of("ticks", "0", "rateNumerator", "24",
                    "rateDenominator", "1", "clock", "SOURCE_PRESENTATION");
            Map<String, Object> sourceOut = Map.of("ticks", "48", "rateNumerator", "24",
                    "rateDenominator", "1", "clock", "SOURCE_PRESENTATION");
            JsonNode scaffold = post(port, tenant, token,
                    "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits", Map.of(
                            "expectedHeadRevisionId", timelineRevisionId,
                            "requestId", "j12-scaffold-scene-" + run,
                            "edits", List.of(
                                    Map.of("type", "addScene", "sceneId", "scene-main", "order", 0),
                                    Map.of("type", "addTrack", "trackId", "video-main", "sceneId", "scene-main",
                                            "trackKind", "VIDEO", "order", 0))), 201);
            String baselineRevisionId = scaffold.path("revision").path("revisionId").asString();
            JsonNode baselineRevision = get(port, tenant, token,
                    "/dev/v1/projects/" + projectId + "/revisions/" + baselineRevisionId, 200).path("revision");
            String timelineSemanticVersionId = baselineRevision.path("timelines").get(0)
                    .path("semanticVersionId").asString();
            String sceneWorkspaceId = artifactWorkspaceId(tenant, principal, sceneArtifactId, sceneVersion);
            assertThat(sceneWorkspaceId).isEqualTo(workspaceId);
            String sourceClockRef = "TEST_FIXTURE:j12-generated-scene-clock:" + run;
            String provenanceRef = "TEST_FIXTURE:j12-generated-scene-provenance:" + run;
            insertTestOnlySceneSourceRecord(tenant, principal, workspaceId, sceneArtifactId, sceneVersion,
                    sceneRow.sha256(), sourceClockRef, provenanceRef);
            Path policySnapshot = services.resolve("j12-test-only-exact-attach-policy.json");
            writeJ12TestOnlyAttachPolicy(policySnapshot, environment, run, tenant, principal, workspaceId,
                    sceneArtifactId, sceneVersion, sceneRow.sha256(), provenanceRef,
                    projectId, baselineRevisionId, "timeline-main", timelineSemanticVersionId);

            // The test-only exact policy/source fixture is local to this disposable Testcontainers run. The live
            // Media source authority performs its normal exact lookup; no production policy or owner grant is changed.
            stopLauncher(launcher);
            launcher = null;
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            token = auth.syntheticHumanExplorerToken(EXPLORER, 600);
            auth.selectWorkspaceContext(port, token);

            Map<String, Object> clip = Map.of(
                    "clipId", "scene-source", "sceneId", "scene-main", "trackId", "video-main",
                    "source", Map.of("artifactId", sceneArtifactId, "artifactVersionId", sceneVersion),
                    "sourceIn", sourceIn, "sourceOut", sourceOut,
                    "storyStart", Map.of("ticks", "0", "rateNumerator", "24", "rateDenominator", "1", "clock", "STORY"),
                    "storyDuration", Map.of("ticks", "48", "rateNumerator", "24", "rateDenominator", "1", "clock", "STORY"));
            JsonNode authored = post(port, tenant, token,
                    "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits", Map.of(
                            "expectedHeadRevisionId", baselineRevisionId,
                            "requestId", "j12-bind-scene-" + run,
                            "edits", List.of(Map.of("type", "putClip", "clip", clip))), 201);
            String projectRevisionId = authored.path("revision").path("revisionId").asString();
            assertThat(projectRevisionId).isNotBlank();
            JsonNode projectRevision = get(port, tenant, token,
                    "/dev/v1/projects/" + projectId + "/revisions/" + projectRevisionId, 200).path("revision");
            assertThat(projectRevision.path("timelines").get(0).path("graph").path("clips").get(0)
                    .path("source").path("artifactId").asString()).isEqualTo(sceneArtifactId);
            assertThat(projectRevision.path("timelines").get(0).path("graph").path("clips").get(0)
                    .path("source").path("artifactVersionId").asString()).isEqualTo(sceneVersion);

            String requestId = "j12-composited-video-" + run;
            String profileId = "media.dev.animation.j12-h264-320x180-24fps-48f";
            String operationPath = "/dev/v1/projects/" + projectId + "/revisions/" + projectRevisionId
                    + "/animation-output";
            Map<String, Object> operationRequest = Map.of(
                    "requestId", requestId,
                    "input1", Map.of("artifactType", "versioned-animation-scene", "payload", Map.of(
                            "artifactId", sceneArtifactId, "versionId", sceneVersion, "sourceRef", sceneRef,
                            "declaredMediaType", "application/json", "declaredByteLength", sceneBytes.length)),
                    "input2", Map.of("artifactType", "requested-output-profile", "payload", Map.of(
                            "profileId", profileId, "profileVersion", "1")),
                    "parameters", Map.of());
            JsonNode created = post(port, tenant, token, operationPath, operationRequest, 201);
            JsonNode job = created.path("job");
            JsonNode result = created.path("result");
            assertThat(job.path("requestId").asString()).isEqualTo(requestId);
            assertThat(job.path("operationRef").asString())
                    .isEqualTo("media.operation.capability.media-animation-output-output-composited-video");
            assertThat(job.path("operationVersion").asInt()).isEqualTo(1);
            assertThat(job.path("status").asString()).isEqualTo("COMPLETED");
            assertThat(result.path("outcome").asString()).isEqualTo("SUCCEEDED");
            assertThat(result.path("implementationState").asString()).isEqualTo("UNKNOWN");
            assertThat(result.path("qualificationState").asString()).isEqualTo("NOT_EVALUATED");
            assertThat(result.path("runtimeAvailability").asString()).isEqualTo("UNKNOWN");
            assertThat(result.path("provenance").path("profileRef").asString()).isEqualTo(profileId + "@1");
            assertThat(result.path("provenance").path("sourceRefs").get(0).asString()).isEqualTo(sceneRef);
            JsonNode output = result.path("outputs").get(0).path("payload");
            String outputArtifactId = output.path("artifactId").asString();
            String outputVersionId = output.path("versionId").asString();
            String outputDigest = result.path("provenance").path("outputDigest").asString();
            assertThat(output.path("declaredMediaType").asString()).isEqualTo("video/mp4");
            assertThat(output.path("declaredByteLength").asLong()).isPositive();
            assertThat(outputArtifactId).isNotBlank();
            assertThat(outputVersionId).isNotBlank();
            assertThat(outputDigest).matches("sha256:[0-9a-f]{64}");

            String jobId = job.path("jobId").asString();
            String resultPath = "/dev/v1/animation-jobs/" + jobId + "/result";
            JsonNode firstReadback = get(port, tenant, token, resultPath, 200);
            assertThat(firstReadback.path("job").path("jobId").asString()).isEqualTo(jobId);
            assertThat(firstReadback.path("result").path("outputs").get(0).path("payload").path("artifactId").asString())
                    .isEqualTo(outputArtifactId);
            assertThat(firstReadback.path("result").path("outputs").get(0).path("payload").path("versionId").asString())
                    .isEqualTo(outputVersionId);

            stopLauncher(launcher);
            launcher = null;
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            token = auth.syntheticHumanExplorerToken(EXPLORER, 600);
            auth.selectWorkspaceContext(port, token);
            JsonNode reopened = get(port, tenant, token, resultPath, 200);
            assertThat(reopened.path("job").path("jobId").asString()).isEqualTo(jobId);
            assertThat(reopened.path("job").path("status").asString()).isEqualTo("COMPLETED");
            assertThat(reopened.path("result").path("outputs").get(0).path("payload").path("artifactId").asString())
                    .isEqualTo(outputArtifactId);
            assertThat(reopened.path("result").path("outputs").get(0).path("payload").path("versionId").asString())
                    .isEqualTo(outputVersionId);
            assertThat(reopened.path("result").path("provenance").path("outputDigest").asString())
                    .isEqualTo(outputDigest);
            JsonNode replay = post(port, tenant, token, operationPath, operationRequest, 200);
            assertThat(replay.path("job").path("jobId").asString()).isEqualTo(jobId);
            assertThat(replay.path("result").path("outputs").get(0).path("payload").path("versionId").asString())
                    .isEqualTo(outputVersionId);

            MediaDevLiveFixtures.StoredArtifact outputRow = storedArtifact(
                    POSTGRES, tenant, principal, outputArtifactId);
            assertThat(outputRow.versionId()).isEqualTo(outputVersionId);
            assertThat("sha256:" + outputRow.sha256()).isEqualTo(outputDigest);
            byte[] outputBytes = s3Bytes(LOCALSTACK, bucket, outputRow);
            assertThat(outputBytes).hasSize(Math.toIntExact(output.path("declaredByteLength").asLong()));
            assertThat(sha256(outputBytes)).isEqualTo(outputRow.sha256());
            assertThat(rows(tenant, principal, "video/mp4")).isEqualTo(1);
            passed = true;
        } finally {
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            dropSchema(POSTGRES, schema);
            deleteBucket(LOCALSTACK, bucket);
            if (passed) Files.deleteIfExists(log);
            else System.err.println("J-12 canonical animation job IT failure log retained at " + log);
            deleteTree(services);
        }
    }

    @Test
    void realLauncherRendersDecodableMp4WithGoldenFramesAndCurvesAndSurvivesTheFaultSuite() throws Exception {
        assertThat(ffmpeg()).as("MEDIA_DEV_RENDER_FFMPEG").isNotBlank();
        assertThat(ffprobe()).as("MEDIA_DEV_RENDER_FFPROBE").isNotBlank();
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-anim-" + run;
        String otherTenant = "tenant-dev-anim-other-" + run;
        String subject = "media-dev-anim-" + run;
        String bucket = "media-dev-anim-" + run.substring(0, 16);
        String schema = "media_dev_anim_" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-anim-services-");
        Path work = Files.createTempDirectory("media-dev-anim-work-");
        Path log = Files.createTempFile("media-dev-anim-process-", ".log");
        Process launcher = null;
        boolean passed = false;
        try (var auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, services, run, tenant, subject,
                java.util.Set.of("media.operation-slice.create-project.v1", "media.operation.project-timeline.read.v1",
                        "media.operation.project-timeline.write.v1", "media.operation.job.submit.v1",
                        "media.operation.artifact.derive.v1", "media.operation.action.submit-render.v1"))) {
            String principal = auth.principal();
            try (var s3 = s3(LOCALSTACK)) { s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build()); }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            // The launcher gets a wrapper that execs the real FFmpeg unless a mode file asks for a fault on an encode.
            MediaDevFaultInjector.ModeScript wrapper = MediaDevFaultInjector.ModeScript.ffmpeg(work, Path.of(ffmpeg()));
            Map<String, String> environment = new HashMap<>(environment(POSTGRES, LOCALSTACK, bucket, port, schema));
            // This DEV_ONLY journey requires core execution readiness while full-product feed/policy readiness stays false.
            auth.configure(environment);
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            environment.put("MEDIA_DEV_RENDER_FFMPEG", wrapper.path().toString());
            environment.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe());
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            String token = auth.syntheticHumanExplorerToken(EXPLORER, 600);
            auth.selectWorkspaceContext(port, token);

            JsonNode status = get(port, tenant, token, "/dev/v1/animations/status", 200);
            assertThat(status.path("ready").asBoolean()).isTrue();
            assertThat(status.path("limits").path("maxFrames").asInt()).isEqualTo(240);
            assertThat(status.path("text").asString()).isEqualTo("NOT_SUPPORTED");

            // ---- inputs: two lawful-image candidates; A is attested, B is not ----
            byte[] stickerA = sticker(0xFFFFD000, 0xFF2060FF);
            byte[] stickerB = sticker(0xFFFF00FF, 0xFF00FFFF);
            String assetA = upload(port, tenant, principal, token, run + "-a", "sticker-a.png", "image/png", stickerA);
            String assetB = upload(port, tenant, principal, token, run + "-b", "sticker-b.png", "image/png", stickerB);
            String versionA = storedArtifact(POSTGRES, tenant, principal, assetA).versionId();
            String versionB = storedArtifact(POSTGRES, tenant, principal, assetB).versionId();
            int videosAtStart = rows(tenant, principal, "video/mp4");
            assertThat(videosAtStart).isZero();

            // ---- fault: invalid spec (typed 422 with the JSON path) and over budget; nothing registered ----
            Map<String, Object> invalid = goldenSpec(assetA, versionA);
            ((Map<String, Object>) ((List<?>) invalid.get("shapes")).get(1)).put("primitive", "TRIANGLE");
            JsonNode invalidError = expect(port, tenant, token, request("bad-" + run, invalid, 14), 422, "ANIMATION_SPEC_INVALID");
            assertThat(invalidError.path("error").path("details").path("path").asString()).isEqualTo("$.shapes[1].primitive");
            Map<String, Object> badKey = goldenSpec(assetA, versionA);
            ((Map<String, Object>) ((List<?>) ((Map<String, Object>) ((List<?>) badKey.get("shapes")).get(0)).get("keyframes")).get(1))
                    .put("frame", 0);
            assertThat(expect(port, tenant, token, request("bad2-" + run, badKey, 14), 422, "ANIMATION_SPEC_INVALID")
                    .path("error").path("details").path("path").asString()).isEqualTo("$.shapes[0].keyframes[1].frame");
            Map<String, Object> tooMany = goldenSpec(assetA, versionA);
            tooMany.put("frameCount", 241);
            JsonNode budget = expect(port, tenant, token, request("budget-" + run, tooMany, 14), 422, "ANIMATION_BUDGET_EXCEEDED");
            assertThat(budget.path("error").path("details").path("requested").asInt()).isEqualTo(241);
            Map<String, Object> tooBig = goldenSpec(assetA, versionA);
            tooBig.put("width", 1280);
            tooBig.put("height", 720);
            tooBig.put("frameCount", 60);
            assertThat(expect(port, tenant, token, request("budget2-" + run, tooBig, 14), 422, "ANIMATION_BUDGET_EXCEEDED")
                    .path("error").path("details").path("limit").asString()).contains("total animation pixels");
            assertThat(rows(tenant, principal, "video/mp4")).isZero();
            assertThat(rows(tenant, principal, "application/json")).isZero();

            // ---- fault: image asset without a rights statement is a typed 403; no render, nothing registered ----
            Map<String, Object> goldenWithA = goldenSpec(assetA, versionA);
            JsonNode denied = expect(port, tenant, token, request("golden-" + run, goldenWithA, 14), 403, "RIGHTS_NOT_ADMITTED");
            assertThat(denied.path("error").path("details").path("verdict").asString()).isEqualTo("DENIED");
            assertThat(denied.path("error").path("details").path("artifactId").asString()).isEqualTo(assetA);
            assertThat(rows(tenant, principal, "video/mp4")).isZero();

            String attestationA = attest(port, tenant, token, assetA, versionA, "A");

            // ---- the render: stored MP4 + manifest ----
            long started = System.nanoTime();
            JsonNode created = render(port, tenant, token, request("golden-" + run, goldenWithA, 14), 201);
            long renderMillis = (System.nanoTime() - started) / 1_000_000;
            assertThat(created.path("replayed").asBoolean()).isFalse();
            String renderId = created.path("renderId").asString();
            String videoId = created.path("video").path("artifactId").asString();
            assertThat(created.path("video").path("contentType").asString()).isEqualTo("video/mp4");
            assertThat(rows(tenant, principal, "video/mp4")).isEqualTo(1);
            JsonNode manifest = created.path("manifest");
            assertThat(manifest.path("frames")).hasSize(FRAMES);
            assertThat(manifest.path("assets")).hasSize(1);
            assertThat(manifest.path("assets").path(0).path("rights").path("verdict").asString()).isEqualTo("ADMITTED");
            String assetSha = sha256(stickerA);
            JsonNode manifestAsset = manifest.path("assets").path(0);
            assertThat(manifestAsset.path("artifactId").asString()).isEqualTo(assetA);
            assertThat(manifestAsset.path("artifactVersionId").asString()).isEqualTo(versionA);
            assertThat(manifestAsset.path("sha256").asString()).isEqualTo(assetSha);
            JsonNode sourceLineage = created.path("videoLineage").path("sources").path(0);
            assertThat(sourceLineage.path("artifactId").asString()).isEqualTo(assetA);
            assertThat(sourceLineage.path("artifactVersionId").asString()).isEqualTo(versionA);
            assertThat(sourceLineage.path("sha256").asString()).isEqualTo(assetSha);
            JsonNode parentLineage = created.path("videoLineage").path("parent");
            assertThat(parentLineage.path("artifactId").asString()).isEqualTo(assetA);
            assertThat(parentLineage.path("artifactVersionId").asString()).isEqualTo(versionA);
            assertThat(parentLineage.path("sha256").asString()).isEqualTo(assetSha);

            // ---- independent verification of the STORED bytes ----
            byte[] mp4 = s3Bytes(LOCALSTACK, bucket, storedArtifact(POSTGRES, tenant, principal, videoId));
            assertThat(sha256(mp4)).isEqualTo(created.path("video").path("sha256").asString());
            Path file = work.resolve("render.mp4");
            Files.write(file, mp4);
            Probe probe = probe(file);
            assertThat(probe.codec).isEqualTo("h264");
            assertThat(probe.pixFmt).isEqualTo("yuv420p");
            assertThat(probe.width).isEqualTo(W);
            assertThat(probe.height).isEqualTo(H);
            assertThat(probe.avgFrameRate).isEqualTo("24/1");
            assertThat(probe.timeBase).isEqualTo("1/12816");
            assertThat(probe.pts).as("exact frame count and PTS ticks (534 ticks of 1/12816 s = 1/24 s)").hasSize(FRAMES);
            for (int i = 0; i < FRAMES; i++) assertThat(probe.pts.get(i)).isEqualTo(i * 534L);
            assertThat(probe.readFrames).as("decoder-counted frames").isEqualTo(FRAMES);
            System.out.printf("J12-IT-ENCODE renderMillis=%d mp4Bytes=%d codec=%s fps=%s frames=%d lastPtsSeconds=%d/24 profile=%s%n",
                    renderMillis, mp4.length, probe.codec, probe.avgFrameRate, probe.pts.size(), FRAMES - 1, probe.profile);

            byte[] decoded = decodeRgb(file);
            assertThat(decoded).hasSize(FRAMES * W * H * 3);

            // golden frames from this test's own curve math and rasterizer (no renderer code)
            byte[] sticker = decodeSticker(stickerA);
            double minPsnr = Double.MAX_VALUE;
            double sumPsnr = 0;
            int worstFrame = -1;
            for (int f = 0; f < FRAMES; f++) {
                byte[] golden = goldenFrame(f, sticker);
                double psnr = psnr(golden, 0, decoded, f * W * H * 3, W * H * 3);
                sumPsnr += psnr;
                if (psnr < minPsnr) { minPsnr = psnr; worstFrame = f; }
            }
            System.out.printf("J12-IT-PSNR golden-vs-decoded frames=%d minPsnrDb=%.2f (frame %d) meanPsnrDb=%.2f%n",
                    FRAMES, minPsnr, worstFrame, sumPsnr / FRAMES);
            assertThat(minPsnr).as("YUV420 H.264 CRF 14 keeps every frame close to the golden frame").isGreaterThan(30.0);

            // motion curves measured in the DECODED frames against the easing math
            double maxBoxError = 0;
            double maxBallError = 0;
            StringBuilder table = new StringBuilder();
            for (int f : new int[] {0, 6, 12, 18, 24, 30, 36, 42, 47}) {
                double[] box = at(BOX_KEYS, f);
                int expectedLeft = (int) Math.ceil(20 + box[0] - 0.5);
                int measuredLeft = leftmost(decoded, f);
                double ballExpected = 92 + at(BALL_KEYS, f)[1];
                double ballMeasured = centroidY(decoded, f);
                maxBoxError = Math.max(maxBoxError, Math.abs(measuredLeft - expectedLeft));
                maxBallError = Math.max(maxBallError, Math.abs(ballMeasured - ballExpected));
                table.append(String.format("f%d(t=%.4fs):boxLeft exp=%d got=%d,ballCenterY exp=%.2f got=%.2f; ",
                        f, f / 24.0, expectedLeft, measuredLeft, ballExpected, ballMeasured));
            }
            System.out.println("J12-IT-CURVES " + table);
            System.out.printf("J12-IT-CURVES maxBoxLeftErrorPx=%.2f maxBallCenterYErrorPx=%.2f%n", maxBoxError, maxBallError);
            assertThat(maxBoxError).isLessThanOrEqualTo(1.0);
            assertThat(maxBallError).isLessThanOrEqualTo(1.0);

            // pre-encode frames: this test renders the same scene in-process; digests must equal the launcher's manifest
            List<AnimationRenderer.Frame> local = new AnimationRenderer().render(localSpec(), goldenScene(stickerA),
                    new AnimationRenderer.Profile(24, 1, FRAMES)).frames();
            assertThat(local).hasSize(FRAMES);
            int pngMatches = 0;
            long goldenMismatchPixels = 0;
            for (int f = 0; f < FRAMES; f++) {
                JsonNode entry = manifest.path("frames").path(f);
                assertThat(entry.path("index").asInt()).isEqualTo(f);
                assertThat(entry.path("pixelSha256").asString()).as("frame " + f + " pre-encode pixel digest")
                        .isEqualTo(pixelDigest(local.get(f).png()));
                if (entry.path("pngSha256").asString().equals(sha256(local.get(f).png()))) pngMatches++;
                assertThat(entry.path("ptsNumerator").asString() + "/" + entry.path("ptsDenominator").asString())
                        .isEqualTo(local.get(f).ptsNumerator() + "/" + local.get(f).ptsDenominator());
                assertThat(entry.path("ptsTicks").asLong()).isEqualTo(f * 534L);
                // the renderer's own frame vs this test's independent golden rasterization
                BufferedImage image = ImageIO.read(new ByteArrayInputStream(local.get(f).png()));
                byte[] golden = goldenFrame(f, sticker);
                for (int y = 0; y < H; y++) {
                    for (int x = 0; x < W; x++) {
                        int argb = image.getRGB(x, y);
                        int i = (y * W + x) * 3;
                        int d = Math.max(Math.abs(((argb >> 16) & 0xff) - (golden[i] & 0xff)),
                                Math.max(Math.abs(((argb >> 8) & 0xff) - (golden[i + 1] & 0xff)),
                                        Math.abs((argb & 0xff) - (golden[i + 2] & 0xff))));
                        if (d > 3) goldenMismatchPixels++;
                    }
                }
            }
            System.out.printf("J12-IT-GOLDEN renderer-vs-independent-golden mismatchedPixels(>3 levels)=%d of %d (%.4f%%); "
                    + "launcher-vs-local pixel digests equal for %d/%d frames, PNG bytes equal for %d/%d%n",
                    goldenMismatchPixels, (long) FRAMES * W * H, 100.0 * goldenMismatchPixels / ((long) FRAMES * W * H),
                    FRAMES, FRAMES, pngMatches, FRAMES);
            assertThat(goldenMismatchPixels).as("independent golden raster agrees with the renderer except edge pixels")
                    .isLessThan((long) FRAMES * W * H / 200);

            // ---- selected geometry-animation-v1 input through the durable launcher path ----
            Path mediaRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath();
            while (!Files.isRegularFile(mediaRoot.resolve("scripts/media-dev-identity-token.mjs"))) {
                mediaRoot = mediaRoot.getParent();
                if (mediaRoot == null) throw new AssertionError("Could not locate the Media repository root");
            }
            Path geometryPack = mediaRoot.resolve("examples/media-reference-pack/geometry-animation-v1");
            JsonNode geometryManifest = JSON.readTree(Files.readAllBytes(geometryPack.resolve("manifest.json")));
            assertThat(geometryManifest.path("provenance").path("sourceRightsStatus").asString())
                    .isEqualTo("NOT_PROVISIONED");
            JsonNode observatoryEntry = geometryManifest.path("artifacts").get(0);
            assertThat(observatoryEntry.path("path").asString()).isEqualTo("j12-observatory-scene.png");
            byte[] observatoryPng = Files.readAllBytes(geometryPack.resolve("j12-observatory-scene.png"));
            assertThat(observatoryPng).hasSize(observatoryEntry.path("bytes").asInt());
            String observatorySha = sha256(observatoryPng);
            assertThat(observatorySha).isEqualTo(observatoryEntry.path("sha256").asString());
            BufferedImage observatoryImage = ImageIO.read(new ByteArrayInputStream(observatoryPng));
            assertThat(observatoryImage).isNotNull();

            String observatoryAssetId = upload(port, tenant, principal, token, run + "-geometry-pack",
                    "j12-observatory-scene.png", "image/png", observatoryPng);
            MediaDevLiveFixtures.StoredArtifact observatorySource = storedArtifact(
                    POSTGRES, tenant, principal, observatoryAssetId);
            assertThat(observatorySource.sha256()).isEqualTo(observatorySha);
            assertThat(s3Bytes(LOCALSTACK, bucket, observatorySource)).as("exact pack PNG durably stored")
                    .isEqualTo(observatoryPng);

            ObjectNode geometryRequest = (ObjectNode) JSON.readTree(
                    Files.readAllBytes(geometryPack.resolve("j12-animation-request.template.json")));
            String geometryRequestId = "geometry-pack-" + run;
            geometryRequest.put("requestId", geometryRequestId);
            ObjectNode geometrySpec = (ObjectNode) geometryRequest.path("spec");
            ObjectNode geometryAsset = (ObjectNode) geometrySpec.path("assets").get(0);
            assertThat(geometryAsset.path("artifactId").asString())
                    .isEqualTo("REPLACE_WITH_OWNER_REGISTERED_ARTIFACT_ID");
            geometryAsset.put("artifactId", observatoryAssetId);
            geometryAsset.put("artifactVersionId", observatorySource.versionId());
            String geometryRequestBody = JSON.writeValueAsString(geometryRequest);
            JsonNode missingPackRights = expect(port, tenant, token, geometryRequestBody, 403, "RIGHTS_NOT_ADMITTED");
            assertThat(missingPackRights.path("error").path("details").path("artifactId").asString())
                    .isEqualTo(observatoryAssetId);
            assertThat(rows(tenant, principal, geometryRequestId)).isZero();
            JsonNode packAttestation = post(port, tenant, token, "/dev/v1/rights/attestations", Map.of(
                    "artifactId", observatoryAssetId, "artifactVersionId", observatorySource.versionId(),
                    "statementKind", "MEDIA_RIGHTS", "scopes", List.of("PROCESSING"),
                    "basis", "TEST: geometry-animation-v1 tracked PNG candidate; its manifest states "
                            + "sourceRightsStatus=NOT_PROVISIONED; isolated test decision only, no owner authorization or legal determination"), 201);
            String geometryAttestationId = packAttestation.path("attestationId").asString();
            JsonNode geometryRender = render(port, tenant, token, geometryRequestBody, 201);
            String geometryRenderId = geometryRender.path("renderId").asString();
            String geometryVideoId = geometryRender.path("video").path("artifactId").asString();
            JsonNode geometryRenderManifest = geometryRender.path("manifest");
            assertThat(geometryRenderManifest.path("frames")).hasSize(FRAMES);
            assertThat(geometryRenderManifest.path("assets")).hasSize(1);
            JsonNode geometryManifestAsset = geometryRenderManifest.path("assets").get(0);
            assertThat(geometryManifestAsset.path("artifactId").asString()).isEqualTo(observatoryAssetId);
            assertThat(geometryManifestAsset.path("artifactVersionId").asString()).isEqualTo(observatorySource.versionId());
            assertThat(geometryManifestAsset.path("sha256").asString()).isEqualTo(observatorySha);
            assertThat(geometryManifestAsset.path("rights").path("verdict").asString()).isEqualTo("ADMITTED");
            assertThat(geometryManifestAsset.path("rights").path("attestationIds").toString())
                    .contains(geometryAttestationId);
            assertThat(geometryRenderManifest.path("rightsDecision").path("productionGrant").asBoolean()).isFalse();
            assertThat(geometryRender.path("videoLineage").path("sources")).hasSize(1);
            assertThat(geometryRender.path("videoLineage").path("sources").get(0).path("artifactId").asString())
                    .isEqualTo(observatoryAssetId);
            assertThat(geometryRender.path("videoLineage").path("sources").get(0).path("artifactVersionId").asString())
                    .isEqualTo(observatorySource.versionId());
            assertThat(geometryRender.path("videoLineage").path("sources").get(0).path("sha256").asString())
                    .isEqualTo(observatorySha);
            assertThat(geometryRender.path("videoLineage").path("parent").path("artifactId").asString())
                    .isEqualTo(observatoryAssetId);
            assertThat(geometryRender.path("videoLineage").path("parent").path("artifactVersionId").asString())
                    .isEqualTo(observatorySource.versionId());
            assertThat(geometryRender.path("videoLineage").path("parent").path("sha256").asString())
                    .isEqualTo(observatorySha);

            MediaDevLiveFixtures.StoredArtifact geometryVideoRow = storedArtifact(
                    POSTGRES, tenant, principal, geometryVideoId);
            assertThat(geometryVideoRow.versionId()).isEqualTo(geometryRender.path("video").path("artifactVersionId").asString());
            assertThat(geometryVideoRow.sha256()).isEqualTo(geometryRender.path("video").path("sha256").asString());
            byte[] geometryVideo = s3Bytes(LOCALSTACK, bucket, geometryVideoRow);
            assertThat(sha256(geometryVideo)).isEqualTo(geometryRender.path("video").path("sha256").asString());
            Path geometryVideoFile = work.resolve("geometry-animation-pack.mp4");
            Files.write(geometryVideoFile, geometryVideo);
            Probe geometryProbe = probe(geometryVideoFile);
            assertThat(geometryProbe.codec).isEqualTo("h264");
            assertThat(geometryProbe.width).isEqualTo(W);
            assertThat(geometryProbe.height).isEqualTo(H);
            assertThat(geometryProbe.avgFrameRate).isEqualTo("24/1");
            assertThat(geometryProbe.pts).hasSize(FRAMES);
            for (int frame = 0; frame < FRAMES; frame++) assertThat(geometryProbe.pts.get(frame)).isEqualTo(frame * 534L);
            assertThat(geometryProbe.readFrames).isEqualTo(FRAMES);
            assertThat(decodeRgb(geometryVideoFile)).hasSize(FRAMES * W * H * 3);
            MediaDevLiveFixtures.StoredArtifact geometryManifestRow = storedArtifact(POSTGRES, tenant, principal,
                    geometryRender.path("manifestArtifact").path("artifactId").asString());
            byte[] geometryManifestBytes = s3Bytes(LOCALSTACK, bucket, geometryManifestRow);
            assertThat(geometryManifestRow.versionId())
                    .isEqualTo(geometryRender.path("manifestArtifact").path("artifactVersionId").asString());
            assertThat(geometryManifestRow.sha256())
                    .isEqualTo(geometryRender.path("manifestArtifact").path("sha256").asString());
            assertThat(JSON.readTree(geometryManifestBytes)).isEqualTo(geometryRenderManifest);
            assertThat(rows(tenant, principal, geometryRequestId)).isEqualTo(2);

            // ---- determinism: the same spec under a new requestId has an identical pre-encode frame set ----
            JsonNode second = render(port, tenant, token, request("golden-b-" + run, goldenWithA, 14), 201);
            assertThat(second.path("manifest").path("frameSetSha256").asString()).isEqualTo(manifest.path("frameSetSha256").asString());
            assertThat(second.path("manifest").path("frames").toString()).isEqualTo(manifest.path("frames").toString());
            assertThat(second.path("video").path("sha256").asString()).as("the container comment carries the request id")
                    .isNotEqualTo(created.path("video").path("sha256").asString());

            // ---- idempotent replay and a changed body under the same requestId ----
            int rowsBefore = rows(tenant, principal, "video/mp4");
            JsonNode replay = render(port, tenant, token, request("golden-" + run, goldenWithA, 14), 200);
            assertThat(replay.path("replayed").asBoolean()).isTrue();
            assertThat(replay.path("renderId").asString()).isEqualTo(renderId);
            assertThat(replay.path("video").path("sha256").asString()).isEqualTo(created.path("video").path("sha256").asString());
            Map<String, Object> changed = goldenSpec(assetA, versionA);
            ((Map<String, Object>) ((List<?>) changed.get("shapes")).get(0)).put("color", "#00FF00");
            expect(port, tenant, token, request("golden-" + run, changed, 14), 409, "ANIMATION_REQUEST_ID_REUSED");
            expect(port, tenant, token, request("golden-" + run, goldenWithA, 20), 409, "ANIMATION_REQUEST_ID_REUSED");
            assertThat(rows(tenant, principal, "video/mp4")).isEqualTo(rowsBefore);

            // ---- wrong tenant: the exact asset and the render are invisible; nothing is registered there ----
            var otherMember = auth.addMember(otherTenant, subject, java.util.Set.of(
                    "media.operation.artifact.derive.v1", "media.operation.action.submit-render.v1"));
            String otherToken = auth.syntheticHumanExplorerToken(otherTenant, subject, EXPLORER, 600);
            auth.selectWorkspaceContext(port, otherToken, otherTenant, otherMember.workspace());
            expect(port, otherTenant, otherToken, request("foreign-" + run, goldenWithA, 14), 404,
                    "SOURCE_VERSION_NOT_FOUND");
            assertThat(send(port, otherTenant, otherToken, "GET", RENDERS + "/" + renderId, null).statusCode()).isEqualTo(404);
            assertThat(rows(otherTenant, principal, "video/mp4")).isZero();
            var otherActor = auth.addMember(tenant, "someone-else-" + run, java.util.Set.of(
                    "media.operation.artifact.derive.v1", "media.operation.action.submit-render.v1"));
            String otherPrincipalToken = auth.syntheticHumanExplorerToken(tenant, "someone-else-" + run, EXPLORER, 600);
            auth.selectWorkspaceContext(port, otherPrincipalToken, tenant, otherActor.workspace());
            assertThat(send(port, tenant, otherPrincipalToken, "GET", RENDERS + "/" + renderId, null).statusCode()).isEqualTo(404);

            // ---- revoked rights: a NEW request and a REPLAY of the stored render are both refused ----
            JsonNode revokedAttestation = post(port, tenant, token, "/dev/v1/rights/attestations/" + attestationA + "/revoke",
                    Map.of("reason", "TEST: revoked to prove fail-closed"), 200);
            assertThat(revokedAttestation.path("status").asString()).isEqualTo("REVOKED");
            JsonNode afterRevoke = expect(port, tenant, token, request("golden2-" + run, goldenWithA, 14), 403, "RIGHTS_NOT_ADMITTED");
            assertThat(afterRevoke.path("error").path("details").path("verdict").asString()).isEqualTo("REVOKED");
            expect(port, tenant, token, request("golden-" + run, goldenWithA, 14), 403, "RIGHTS_NOT_ADMITTED");
            assertThat(rows(tenant, principal, "video/mp4")).isEqualTo(rowsBefore);
            // B has its own statement; re-admit the scene through B to continue the journey
            String attestationB = attest(port, tenant, token, assetB, versionB, "B");
            Map<String, Object> goldenWithB = goldenSpec(assetB, versionB);

            // ---- explicit cancellation before registration; the same requestId can then complete exactly once ----
            String cancelRequestId = "cancel-animation-" + run;
            String cancelBody = request(cancelRequestId, goldenWithB, 14);
            String cancelToken = auth.syntheticHumanExplorerToken(java.util.stream.Stream.concat(EXPLORER.stream(), java.util.stream.Stream.of("media:job:cancel")).toList(), 600);
            assertThat(rows(tenant, principal, cancelRequestId)).isZero();
            wrapper.mode("hang");
            CompletableFuture<HttpResponse<String>> cancellable = sendAsync(port, tenant, token, cancelBody);
            try {
                MediaDevFaultInjector.awaitDescendant(launcher, "sleep 3600", Duration.ofSeconds(120));
                HttpResponse<String> cancelAccepted = send(port, tenant, cancelToken, "POST",
                        RENDERS + "/" + cancelRequestId + "/cancel", "{}");
                assertThat(cancelAccepted.statusCode()).as(cancelAccepted.body()).isEqualTo(200);
                JsonNode cancelView = JSON.readTree(cancelAccepted.body());
                assertThat(cancelView.path("requestId").asString()).isEqualTo(cancelRequestId);
                assertThat(cancelView.path("cancelRequested").asBoolean()).isTrue();
                HttpResponse<String> cancelled = cancellable.get(2, TimeUnit.MINUTES);
                assertThat(cancelled.statusCode()).as(cancelled.body()).isEqualTo(409);
                assertThat(cancelled.body()).contains("ANIMATION_RENDER_CANCELLED", "CANCELLED");
                assertThat(rows(tenant, principal, cancelRequestId)).as("cancelled render registered no outputs").isZero();
                HttpResponse<String> cancelAgain = send(port, tenant, cancelToken, "POST",
                        RENDERS + "/" + cancelRequestId + "/cancel", "{}");
                assertThat(cancelAgain.statusCode()).as("completed cancellation is no longer in flight").isEqualTo(404);
            } finally {
                wrapper.mode("ok");
                if (!cancellable.isDone()) {
                    for (ProcessHandle child : MediaDevFaultInjector.descendants(launcher)) {
                        if (child.isAlive()) child.destroyForcibly();
                    }
                }
            }
            JsonNode cancelRetry = render(port, tenant, token, cancelBody, 201);
            assertThat(cancelRetry.path("replayed").asBoolean()).isFalse();
            assertThat(rows(tenant, principal, cancelRequestId)).as("retry registered exactly a video and manifest").isEqualTo(2);
            JsonNode cancelReplay = render(port, tenant, token, cancelBody, 200);
            assertThat(cancelReplay.path("renderId").asString()).isEqualTo(cancelRetry.path("renderId").asString());
            assertThat(rows(tenant, principal, cancelRequestId)).as("replay created no extra artifacts").isEqualTo(2);

            // ---- the real encoder killed mid-render: UNKNOWN, nothing registered, then exactly one registration on retry ----
            Map<String, Object> killSpec = goldenSpec(assetB, versionB);
            wrapper.mode("hang");
            String killBody = request("kill-encoder-" + run, killSpec, 14);
            CompletableFuture<HttpResponse<String>> inFlight = sendAsync(port, tenant, token, killBody);
            ProcessHandle encoder = MediaDevFaultInjector.awaitDescendant(launcher, "sleep 3600", Duration.ofSeconds(120));
            assertThat(inFlight.isDone()).isFalse();
            MediaDevFaultInjector.signal(encoder, "KILL");
            HttpResponse<String> unknown = inFlight.get(2, TimeUnit.MINUTES);
            assertThat(unknown.statusCode()).as(unknown.body()).isEqualTo(503);
            assertThat(unknown.body()).contains("ANIMATION_OUTCOME_UNKNOWN").contains("\"outcome\":\"UNKNOWN\"");
            assertThat(rows(tenant, principal, "kill-encoder-" + run)).as("the killed run registered nothing").isZero();
            wrapper.mode("ok");
            JsonNode retried = render(port, tenant, token, killBody, 201);
            assertThat(retried.path("replayed").asBoolean()).isFalse();
            assertThat(render(port, tenant, token, killBody, 200).path("renderId").asString())
                    .isEqualTo(retried.path("renderId").asString());
            assertThat(rows(tenant, principal, "kill-encoder-" + run)).as("one video and one manifest").isEqualTo(2);

            // ---- the launcher killed mid-render: restart, retry the same requestId, exactly one registration ----
            wrapper.mode("hang");
            String crashBody = request("kill-launcher-" + run, killSpec, 14);
            CompletableFuture<HttpResponse<String>> doomed = sendAsync(port, tenant, token, crashBody);
            MediaDevFaultInjector.awaitDescendant(launcher, "sleep 3600", Duration.ofSeconds(120));
            List<ProcessHandle> orphans = MediaDevFaultInjector.descendants(launcher);
            launcher.destroyForcibly();
            for (ProcessHandle orphan : orphans) orphan.destroyForcibly();
            assertThat(launcher.waitFor(30, TimeUnit.SECONDS)).isTrue();
            try {
                doomed.get(1, TimeUnit.MINUTES);
                throw new AssertionError("the in-flight request of a killed launcher cannot complete");
            } catch (java.util.concurrent.ExecutionException expected) {
                // the connection died with the launcher
            }
            assertThat(rows(tenant, principal, "kill-launcher-" + run)).as("nothing registered by the killed launcher").isZero();
            wrapper.mode("ok");
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            token = auth.syntheticHumanExplorerToken(EXPLORER, 600);
            auth.selectWorkspaceContext(port, token);
            JsonNode afterCrash = render(port, tenant, token, crashBody, 201);
            assertThat(afterCrash.path("replayed").asBoolean()).isFalse();
            assertThat(render(port, tenant, token, crashBody, 200).path("renderId").asString())
                    .isEqualTo(afterCrash.path("renderId").asString());
            assertThat(rows(tenant, principal, "kill-launcher-" + run)).as("exactly one video and one manifest").isEqualTo(2);
            JsonNode reopenedCrash = get(port, tenant, token, RENDERS + "/" + afterCrash.path("renderId").asString(), 200);
            assertThat(reopenedCrash.path("manifest").path("frameSetSha256").asString())
                    .isEqualTo(afterCrash.path("manifest").path("frameSetSha256").asString());
            assertThat(reopenedCrash.path("video")).isEqualTo(afterCrash.path("video"));
            assertThat(reopenedCrash.path("manifestArtifact")).isEqualTo(afterCrash.path("manifestArtifact"));
            assertThat(reopenedCrash.path("videoLineage")).isEqualTo(afterCrash.path("videoLineage"));
            MediaDevLiveFixtures.StoredArtifact reopenedCrashVideo = storedArtifact(POSTGRES, tenant, principal,
                    reopenedCrash.path("video").path("artifactId").asString());
            assertThat(reopenedCrashVideo.versionId()).isEqualTo(reopenedCrash.path("video").path("artifactVersionId").asString());
            assertThat(reopenedCrashVideo.sha256()).isEqualTo(reopenedCrash.path("video").path("sha256").asString());
            assertThat(sha256(s3Bytes(LOCALSTACK, bucket, reopenedCrashVideo)))
                    .isEqualTo(reopenedCrash.path("video").path("sha256").asString());
            MediaDevLiveFixtures.StoredArtifact reopenedCrashManifest = storedArtifact(POSTGRES, tenant, principal,
                    reopenedCrash.path("manifestArtifact").path("artifactId").asString());
            assertThat(reopenedCrashManifest.versionId())
                    .isEqualTo(reopenedCrash.path("manifestArtifact").path("artifactVersionId").asString());
            assertThat(reopenedCrashManifest.sha256()).isEqualTo(reopenedCrash.path("manifestArtifact").path("sha256").asString());
            assertThat(sha256(s3Bytes(LOCALSTACK, bucket, reopenedCrashManifest)))
                    .isEqualTo(reopenedCrash.path("manifestArtifact").path("sha256").asString());

            // The selected source pack's real launcher output and exact input remain readable after this restart.
            JsonNode geometryReplayAfterRestart = render(port, tenant, token, geometryRequestBody, 200);
            assertThat(geometryReplayAfterRestart.path("replayed").asBoolean()).isTrue();
            assertThat(geometryReplayAfterRestart.path("renderId").asString()).isEqualTo(geometryRenderId);
            assertThat(geometryReplayAfterRestart.path("video")).isEqualTo(geometryRender.path("video"));
            assertThat(geometryReplayAfterRestart.path("manifestArtifact"))
                    .isEqualTo(geometryRender.path("manifestArtifact"));
            assertThat(geometryReplayAfterRestart.path("videoLineage"))
                    .isEqualTo(geometryRender.path("videoLineage"));
            JsonNode geometryReopenAfterRestart = get(port, tenant, token, RENDERS + "/" + geometryRenderId, 200);
            assertThat(geometryReopenAfterRestart.path("manifest")).isEqualTo(geometryRenderManifest);
            MediaDevLiveFixtures.StoredArtifact geometrySourceAfterRestart = storedArtifact(
                    POSTGRES, tenant, principal, observatoryAssetId);
            assertThat(geometrySourceAfterRestart.versionId()).isEqualTo(observatorySource.versionId());
            assertThat(geometrySourceAfterRestart.sha256()).isEqualTo(observatorySha);
            assertThat(s3Bytes(LOCALSTACK, bucket, geometrySourceAfterRestart)).isEqualTo(observatoryPng);
            MediaDevLiveFixtures.StoredArtifact geometryVideoAfterRestart = storedArtifact(
                    POSTGRES, tenant, principal, geometryVideoId);
            assertThat(geometryVideoAfterRestart.versionId()).isEqualTo(geometryVideoRow.versionId());
            assertThat(geometryVideoAfterRestart.sha256()).isEqualTo(geometryVideoRow.sha256());
            assertThat(s3Bytes(LOCALSTACK, bucket, geometryVideoAfterRestart)).isEqualTo(geometryVideo);
            MediaDevLiveFixtures.StoredArtifact geometryManifestAfterRestart = storedArtifact(
                    POSTGRES, tenant, principal, geometryRender.path("manifestArtifact").path("artifactId").asString());
            assertThat(geometryManifestAfterRestart.versionId()).isEqualTo(geometryManifestRow.versionId());
            assertThat(geometryManifestAfterRestart.sha256()).isEqualTo(geometryManifestRow.sha256());
            assertThat(s3Bytes(LOCALSTACK, bucket, geometryManifestAfterRestart)).isEqualTo(geometryManifestBytes);
            assertThat(rows(tenant, principal, geometryRequestId)).isEqualTo(2);

            // ---- restart: replay of the first render and determinism across the restart ----
            JsonNode replayAfterRestart = render(port, tenant, token, request("kill-encoder-" + run, killSpec, 14), 200);
            assertThat(replayAfterRestart.path("renderId").asString()).isEqualTo(retried.path("renderId").asString());
            // A's rights are revoked; the unchanged golden spec over B is the same scene with a different asset digest.
            JsonNode again = render(port, tenant, token, request("golden-restart-" + run, goldenWithB, 14), 201);
            JsonNode afterWithB = render(port, tenant, token, request("golden-restart-2-" + run, goldenWithB, 14), 201);
            assertThat(afterWithB.path("manifest").path("frameSetSha256").asString())
                    .as("same spec, new requestId, after a restart: identical pre-encode frame set")
                    .isEqualTo(again.path("manifest").path("frameSetSha256").asString())
                    .isEqualTo(retried.path("manifest").path("frameSetSha256").asString());
            assertThat(afterWithB.path("video").path("sha256").asString()).as("container comment carries the request id")
                    .isNotEqualTo(again.path("video").path("sha256").asString());
            assertThat(afterWithB.path("manifest").path("frames").toString())
                    .isEqualTo(again.path("manifest").path("frames").toString());

            // revoke B: replay of its stored render is refused too, and a reopen by id still reads the registered manifest
            post(port, tenant, token, "/dev/v1/rights/attestations/" + attestationB + "/revoke", Map.of("reason", "TEST: revoke B"), 200);
            expect(port, tenant, token, request("golden-restart-" + run, goldenWithB, 14), 403, "RIGHTS_NOT_ADMITTED");
            JsonNode reopened = get(port, tenant, token, RENDERS + "/" + renderId, 200);
            assertThat(reopened.path("manifest").path("frameSetSha256").asString())
                    .isEqualTo(manifest.path("frameSetSha256").asString());
            System.out.println("J12-IT-DETERMINISM frameSetSha256=" + manifest.path("frameSetSha256").asString()
                    + " (asset A) identical across two requests and the in-process renderer; asset B's frame set identical across "
                    + "three requests and a launcher kill+restart");
            passed = true;
        } finally {
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            dropSchema(POSTGRES, schema);
            deleteBucket(LOCALSTACK, bucket);
            if (passed) Files.deleteIfExists(log);
            else System.err.println("J-12 animation IT failure log retained at " + log);
            deleteTree(services);
            deleteTree(work);
        }
    }

    // ------------------------------------------------------------------------------------------ spec and curves

    private record K(int frame, double x, double y, double sx, double sy, double opacity, String easing) { }

    private static final List<K> BOX_KEYS = List.of(
            new K(0, 0, 0, 1, 1, 1, "EASE_IN_OUT"), new K(24, 200, 0, 1, 1, 1, "EASE_OUT"), new K(47, 100, 0, 1, 1, 1, "LINEAR"));
    private static final List<K> BALL_KEYS = List.of(
            new K(0, 0, 0, 1, 1, 1, "EASE_IN"), new K(30, 0, 60, 1.5, 1.5, 1, "LINEAR"), new K(47, 0, 60, 1.5, 1.5, 1, "LINEAR"));
    private static final List<K> FADE_KEYS = List.of(
            new K(0, 0, 0, 1, 1, 0, "LINEAR"), new K(47, 0, 0, 1, 1, 1, "LINEAR"));

    private static Map<String, Object> keyJson(K key) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("frame", key.frame());
        json.put("x", key.x());
        json.put("y", key.y());
        json.put("scaleX", key.sx());
        json.put("scaleY", key.sy());
        json.put("opacity", key.opacity());
        json.put("easing", key.easing());
        return json;
    }

    private static Map<String, Object> shapeJson(String id, String primitive, int x, int y, int w, int h, String color, List<K> keys) {
        Map<String, Object> shape = new LinkedHashMap<>();
        shape.put("id", id);
        shape.put("primitive", primitive);
        shape.put("x", x);
        shape.put("y", y);
        shape.put("width", w);
        shape.put("height", h);
        if (color != null) shape.put("color", color);
        List<Object> list = new ArrayList<>();
        for (K key : keys) list.add(keyJson(key));
        shape.put("keyframes", list);
        return shape;
    }

    /** Box (ease in-out, ease out), ball (ease in, scale up), fading rectangle, and the uploaded sticker at 2x. */
    private static Map<String, Object> goldenSpec(String assetId, String assetVersion) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("width", W);
        spec.put("height", H);
        spec.put("background", "#101828");
        spec.put("fps", new LinkedHashMap<>(Map.of("numerator", 24, "denominator", 1)));
        spec.put("frameCount", FRAMES);
        List<Object> shapes = new ArrayList<>();
        shapes.add(shapeJson("box", "RECTANGLE", 20, 20, 40, 40, "#FF4040", BOX_KEYS));
        shapes.add(shapeJson("ball", "ELLIPSE", 140, 80, 24, 24, "#40FF80", BALL_KEYS));
        shapes.add(shapeJson("fade", "RECTANGLE", 240, 110, 60, 40, "#FFFFFF", FADE_KEYS));
        Map<String, Object> pic = shapeJson("pic", "RASTER_ASSET", 24, 110, 32, 32, null, List.of());
        pic.put("assetId", "sticker");
        shapes.add(pic);
        spec.put("shapes", shapes);
        spec.put("assets", new ArrayList<>(List.of(new LinkedHashMap<>(Map.of("id", "sticker", "artifactId", assetId,
                "artifactVersionId", assetVersion)))));
        return spec;
    }

    private static String request(String requestId, Map<String, Object> spec, int crf) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestId", requestId);
        body.put("spec", spec);
        body.put("encoder", Map.of("crf", crf));
        return JSON.writeValueAsString(body);
    }

    private static AnimationRenderer.Scene goldenScene(byte[] stickerRgbaPixelsPng) throws Exception {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(stickerRgbaPixelsPng));
        int[] argb = image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
        List<AnimationRenderer.Shape> shapes = List.of(
                shape("box", AnimationRenderer.Primitive.RECTANGLE, 20, 20, 40, 40, 0xFFFF4040, BOX_KEYS, null),
                shape("ball", AnimationRenderer.Primitive.ELLIPSE, 140, 80, 24, 24, 0xFF40FF80, BALL_KEYS, null),
                shape("fade", AnimationRenderer.Primitive.RECTANGLE, 240, 110, 60, 40, 0xFFFFFFFF, FADE_KEYS, null),
                shape("pic", AnimationRenderer.Primitive.RASTER_ASSET, 24, 110, 32, 32, 0xFFFFFFFF, List.of(), "sticker"));
        return new AnimationRenderer.Scene(W, H, BG, shapes, List.of(),
                List.of(new AnimationRenderer.RasterAsset("sticker", image.getWidth(), image.getHeight(), argb)));
    }

    private static AnimationRenderer.Shape shape(String id, AnimationRenderer.Primitive primitive, int x, int y, int w, int h,
                                                 int argb, List<K> keys, String assetId) {
        List<AnimationRenderer.Keyframe> frames = new ArrayList<>();
        for (K key : keys) {
            frames.add(new AnimationRenderer.Keyframe(key.frame(), key.x(), key.y(), key.sx(), key.sy(), 0, key.opacity(),
                    AnimationRenderer.Easing.valueOf(key.easing())));
        }
        return new AnimationRenderer.Shape(id, primitive, x, y, w, h, 0, argb, frames, assetId);
    }

    private static AnimationSpecCompiler.AnimationSpec localSpec() {
        return new AnimationSpecCompiler.AnimationSpec("media.declarative.value.animation-spec.v1", "scene:x", "animation:x",
                "operators:none", "assets:1", List.of("curve:a"),
                new AnimationSpecCompiler.StoryTime("story", "dev-animation", "main", "origin:start", "0",
                        new AnimationSpecCompiler.PositiveRational("1", "1000")), "rendering:x");
    }

    // ---- the test's own easing math and rasterizer (independent of the renderer) ----

    private static double ease(String easing, double t) {
        return switch (easing) {
            case "EASE_IN" -> t * t;
            case "EASE_OUT" -> 1 - (1 - t) * (1 - t);
            case "EASE_IN_OUT" -> t < 0.5 ? 2 * t * t : 1 - Math.pow(-2 * t + 2, 2) / 2;
            default -> t;
        };
    }

    /** {x, y, scaleX, scaleY, opacity} of the curve at a frame. */
    private static double[] at(List<K> keys, int frame) {
        K left = keys.getFirst();
        if (frame <= left.frame()) return new double[] {left.x(), left.y(), left.sx(), left.sy(), left.opacity()};
        for (int i = 1; i < keys.size(); i++) {
            K right = keys.get(i);
            if (frame <= right.frame()) {
                double t = ease(left.easing(), (double) (frame - left.frame()) / (right.frame() - left.frame()));
                return new double[] {left.x() + (right.x() - left.x()) * t, left.y() + (right.y() - left.y()) * t,
                        left.sx() + (right.sx() - left.sx()) * t, left.sy() + (right.sy() - left.sy()) * t,
                        left.opacity() + (right.opacity() - left.opacity()) * t};
            }
            left = right;
        }
        return new double[] {left.x(), left.y(), left.sx(), left.sy(), left.opacity()};
    }

    private static byte[] goldenFrame(int frame, byte[] sticker) {
        byte[] out = new byte[W * H * 3];
        for (int i = 0; i < W * H; i++) {
            out[i * 3] = (byte) ((BG >> 16) & 0xff);
            out[i * 3 + 1] = (byte) ((BG >> 8) & 0xff);
            out[i * 3 + 2] = (byte) (BG & 0xff);
        }
        double[] box = at(BOX_KEYS, frame);
        fill(out, 20, 20, 40, 40, box, false, 0xFF4040);
        double[] ball = at(BALL_KEYS, frame);
        fill(out, 140, 80, 24, 24, ball, true, 0x40FF80);
        double[] fade = at(FADE_KEYS, frame);
        fill(out, 240, 110, 60, 40, fade, false, 0xFFFFFF);
        // asset at integer position, 2x nearest-neighbour
        for (int y = 110; y < 142; y++) {
            for (int x = 24; x < 56; x++) {
                int s = ((y - 110) / 2 * 16 + (x - 24) / 2) * 3;
                int i = (y * W + x) * 3;
                out[i] = sticker[s];
                out[i + 1] = sticker[s + 1];
                out[i + 2] = sticker[s + 2];
            }
        }
        return out;
    }

    /** Pixel-centre rule; opacity blends over the destination with alpha rounded to 8 bits like the renderer. */
    private static void fill(byte[] out, int x, int y, int w, int h, double[] curve, boolean ellipse, int rgb) {
        double cx = x + w / 2.0 + curve[0];
        double cy = y + h / 2.0 + curve[1];
        double hw = w / 2.0 * curve[2];
        double hh = h / 2.0 * curve[3];
        int alpha = (int) Math.round(255 * curve[4]);
        if (alpha == 0 || hw == 0 || hh == 0) return;
        for (int py = Math.max(0, (int) Math.floor(cy - hh) - 1); py < Math.min(H, (int) Math.ceil(cy + hh) + 1); py++) {
            for (int px = Math.max(0, (int) Math.floor(cx - hw) - 1); px < Math.min(W, (int) Math.ceil(cx + hw) + 1); px++) {
                double dx = px + 0.5 - cx;
                double dy = py + 0.5 - cy;
                boolean inside = ellipse ? (dx * dx) / (hw * hw) + (dy * dy) / (hh * hh) <= 1.0
                        : dx >= -hw && dx < hw && dy >= -hh && dy < hh;
                if (!inside) continue;
                int i = (py * W + px) * 3;
                int[] src = {(rgb >> 16) & 0xff, (rgb >> 8) & 0xff, rgb & 0xff};
                for (int c = 0; c < 3; c++) {
                    out[i + c] = (byte) Math.round((src[c] * alpha + (out[i + c] & 0xff) * (255.0 - alpha)) / 255.0);
                }
            }
        }
    }

    private static byte[] decodeSticker(byte[] png) throws Exception {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        byte[] rgb = new byte[16 * 16 * 3];
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                int argb = image.getRGB(x, y);
                int i = (y * 16 + x) * 3;
                rgb[i] = (byte) (argb >> 16);
                rgb[i + 1] = (byte) (argb >> 8);
                rgb[i + 2] = (byte) argb;
            }
        }
        return rgb;
    }

    private static byte[] sticker(int first, int second) throws Exception {
        BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) image.setRGB(x, y, ((x / 4 + y / 4) % 2 == 0) ? first : second);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    // ---- measurements on decoded frames ----

    private static double psnr(byte[] a, int aOffset, byte[] b, int bOffset, int length) {
        double sum = 0;
        for (int i = 0; i < length; i++) {
            double d = (a[aOffset + i] & 0xff) - (b[bOffset + i] & 0xff);
            sum += d * d;
        }
        double mse = sum / length;
        return mse == 0 ? 99.0 : 10 * Math.log10(255.0 * 255.0 / mse);
    }

    /** Leftmost pixel of the red box (r high, g and b low) in a band of rows 20..60. */
    private static int leftmost(byte[] rgb, int frame) {
        for (int x = 0; x < W; x++) {
            int hits = 0;
            for (int y = 20; y < 60; y++) {
                int i = frame * W * H * 3 + (y * W + x) * 3;
                if ((rgb[i] & 0xff) > 170 && (rgb[i + 1] & 0xff) < 120 && (rgb[i + 2] & 0xff) < 120) hits++;
            }
            if (hits >= 20) return x;
        }
        return -1;
    }

    /** Mean row of green ball pixels (low red, high green) below the box band. */
    private static double centroidY(byte[] rgb, int frame) {
        double sum = 0;
        int count = 0;
        for (int y = 64; y < H; y++) {
            for (int x = 100; x < 220; x++) {
                int i = frame * W * H * 3 + (y * W + x) * 3;
                if ((rgb[i] & 0xff) < 140 && (rgb[i + 1] & 0xff) > 170 && (rgb[i + 2] & 0xff) < 190) {
                    sum += y + 0.5;
                    count++;
                }
            }
        }
        return count == 0 ? -1 : sum / count;
    }

    private static String pixelDigest(byte[] png) throws Exception {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        int[] argb = image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
        ByteBuffer buffer = ByteBuffer.allocate(argb.length * 4);
        for (int value : argb) buffer.putInt(value);
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(buffer.array()));
    }

    // ---- ffprobe / ffmpeg ----

    private record Probe(String codec, String profile, String pixFmt, int width, int height, String avgFrameRate,
                         String timeBase, List<Long> pts, int readFrames) { }

    private static Probe probe(Path file) throws Exception {
        String streams = exec(List.of(ffprobe(), "-v", "error", "-select_streams", "v:0", "-count_frames", "-show_entries",
                "stream=codec_name,profile,pix_fmt,width,height,avg_frame_rate,time_base,nb_read_frames", "-of", "json", file.toString()));
        JsonNode stream = JSON.readTree(streams).path("streams").path(0);
        String frames = exec(List.of(ffprobe(), "-v", "error", "-select_streams", "v:0", "-show_entries", "frame=pts", "-of", "csv=p=0",
                file.toString()));
        List<Long> pts = new ArrayList<>();
        for (String line : frames.strip().split("\n")) if (!line.isBlank()) pts.add(Long.parseLong(line.strip().split(",")[0]));
        return new Probe(stream.path("codec_name").asString(), stream.path("profile").asString(), stream.path("pix_fmt").asString(),
                stream.path("width").asInt(), stream.path("height").asInt(), stream.path("avg_frame_rate").asString(),
                stream.path("time_base").asString(), pts, Integer.parseInt(stream.path("nb_read_frames").asString()));
    }

    private static byte[] decodeRgb(Path file) throws Exception {
        Process process = new ProcessBuilder(ffmpeg(), "-nostdin", "-v", "error", "-i", file.toString(), "-f", "rawvideo",
                "-pix_fmt", "rgb24", "-").redirectErrorStream(false).start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        process.getInputStream().transferTo(out);
        byte[] err = process.getErrorStream().readAllBytes();
        assertThat(process.waitFor(2, TimeUnit.MINUTES)).isTrue();
        assertThat(process.exitValue()).as(new String(err)).isZero();
        return out.toByteArray();
    }

    private static String exec(List<String> command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(false).start();
        byte[] out = process.getInputStream().readAllBytes();
        byte[] err = process.getErrorStream().readAllBytes();
        assertThat(process.waitFor(2, TimeUnit.MINUTES)).isTrue();
        assertThat(process.exitValue()).as(new String(err)).isZero();
        return new String(out);
    }

    // ---- HTTP and database helpers ----

    private static JsonNode expect(int port, String tenant, String token, String body, int status, String code) throws Exception {
        HttpResponse<String> response = send(port, tenant, token, "POST", RENDERS, body);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        JsonNode parsed = JSON.readTree(response.body());
        assertThat(parsed.path("error").path("code").asString()).as(response.body()).isEqualTo(code);
        return parsed;
    }

    private static JsonNode render(int port, String tenant, String token, String body, int status) throws Exception {
        HttpResponse<String> response = send(port, tenant, token, "POST", RENDERS, body);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }

    private static CompletableFuture<HttpResponse<String>> sendAsync(int port, String tenant, String token, String body) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return send(port, tenant, token, "POST", RENDERS, body);
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
    }

    private static String attest(int port, String tenant, String token, String artifactId, String version, String label) throws Exception {
        JsonNode attested = post(port, tenant, token, "/dev/v1/rights/attestations", Map.of("artifactId", artifactId,
                "artifactVersionId", version, "statementKind", "MEDIA_RIGHTS", "scopes", List.of("PROCESSING"),
                "basis", "TEST: sticker " + label + " is a synthetic image generated inside an automated test; a statement by a "
                        + "synthetic test principal, not a legal determination"), 201);
        return attested.path("attestationId").asString();
    }

    /** Inserts only a disposable adapter fixture; this is not an owner attestation or production rights record. */
    private static void insertTestOnlySceneSourceRecord(
            String tenant, String principal, String workspace, String artifactId, String versionId,
            String sha256, String sourceClockRef, String provenanceRef) throws Exception {
        try (var connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement("""
                     INSERT INTO media_source_records
                       (tenant_id,artifact_id,source_version,source_sha256,principal_id,source_owner_id,
                        source_workspace_id,source_kind,human_consent_disposition,consent_decision_id,
                        allowed_operations_csv,allowed_purposes_csv,allowed_regions_csv,
                        allowed_provider_retentions_csv,source_clock_evidence_ref,provenance_ref,
                        registered_by,registered_at,expires_at,revocation_epoch,revoked_at)
                     VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,NULL)
                     """)) {
            long registeredAt = Instant.now().toEpochMilli();
            statement.setString(1, tenant);
            statement.setString(2, artifactId);
            statement.setString(3, versionId);
            statement.setString(4, sha256);
            statement.setString(5, principal);
            statement.setString(6, principal);
            statement.setString(7, workspace);
            statement.setString(8, MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN.name());
            statement.setString(9,
                    MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT.name());
            statement.setString(10, "");
            statement.setString(11, MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION);
            statement.setString(12, MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE);
            statement.setString(13, "local");
            statement.setString(14, "NONE");
            statement.setString(15, sourceClockRef);
            statement.setString(16, provenanceRef);
            statement.setString(17, principal);
            statement.setLong(18, registeredAt);
            statement.setLong(19, registeredAt + Duration.ofMinutes(20).toMillis());
            statement.setLong(20, 0);
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    /** Exact, local test policy only; the file lives under this Testcontainers run's temporary directory. */
    private static void writeJ12TestOnlyAttachPolicy(
            Path snapshotPath, Map<String, String> environment, String run, String tenant, String principal,
            String workspace, String sourceArtifactId, String sourceVersionId, String sourceSha256,
            String provenanceRef, String projectId, String baselineRevisionId,
            String timelineId, String timelineSemanticVersionId) throws Exception {
        Map<String, Object> sourceConditions = j12AttachConditions(
                "MEDIA_SOURCE_ARTIFACT", sourceArtifactId, principal, workspace, sourceVersionId, sourceSha256,
                provenanceRef, projectId, baselineRevisionId, timelineId, timelineSemanticVersionId);
        Map<String, Object> projectConditions = j12AttachConditions(
                "MEDIA_PROJECT", projectId, principal, workspace, sourceVersionId, sourceSha256,
                provenanceRef, projectId, baselineRevisionId, timelineId, timelineSemanticVersionId);
        byte[] snapshot = JSON.writeValueAsBytes(Map.of(
                "schemaVersion", "media.policy-snapshot.v1",
                "source", "test-fixture:j12-canonical-animation",
                "version", "j12-test-only-exact-attach-" + run,
                "rules", List.of(
                        j12PolicyRule("j12-source-read-" + run, "READ", tenant, sourceConditions),
                        j12PolicyRule("j12-project-write-" + run, "WRITE_REVERSIBLE", tenant, projectConditions))));
        Files.write(snapshotPath, snapshot);
        environment.put("MEDIA_POLICY_SNAPSHOT_PATH", snapshotPath.toAbsolutePath().toString());
        environment.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(snapshot));
    }

    private static Map<String, Object> j12AttachConditions(
            String targetType, String targetId, String principal, String workspace,
            String sourceVersionId, String sourceSha256, String provenanceRef, String projectId,
            String baselineRevisionId, String timelineId, String timelineSemanticVersionId) {
        Map<String, Object> conditions = new LinkedHashMap<>();
        conditions.put("actorPrincipalId", principal);
        conditions.put("operation", MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION);
        conditions.put("policyTargetType", targetType);
        conditions.put("policyTargetId", targetId);
        conditions.put("sourceVersion", sourceVersionId);
        conditions.put("sourceSha256", sourceSha256);
        conditions.put("purpose", MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE);
        conditions.put("processingRegion", "local");
        conditions.put("providerRetention", "NONE");
        conditions.put("processingBoundary", "LOCAL");
        conditions.put("provenanceRef", provenanceRef);
        conditions.put("effectMode", "LOCAL_METADATA_REFERENCE");
        conditions.put("workspaceId", workspace);
        conditions.put("sourceWorkspaceId", workspace);
        conditions.put("projectWorkspaceId", workspace);
        conditions.put("projectId", projectId);
        conditions.put("expectedHeadRevisionId", baselineRevisionId);
        conditions.put("projectRevisionId", baselineRevisionId);
        conditions.put("timelineId", timelineId);
        conditions.put("timelineSemanticVersionId", timelineSemanticVersionId);
        conditions.put("consentDisposition",
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT.name());
        conditions.put("revocationEpoch", "0");
        return conditions;
    }

    private static Map<String, Object> j12PolicyRule(
            String id, String actionClass, String tenant, Map<String, Object> conditions) {
        return Map.of(
                "id", id,
                "name", "J12 TEST fixture exact source attach " + actionClass,
                "priority", 1,
                "applicableActionClasses", List.of(actionClass),
                "applicableCriticalities", List.of("HIGH"),
                "tenantScopes", List.of(tenant),
                "decision", "ALLOW",
                "conditions", conditions,
                "enabled", true);
    }

    private static String artifactWorkspaceId(String tenant, String principal, String artifactId, String versionId)
            throws Exception {
        try (var connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement("""
                     SELECT workspace_id FROM media_artifacts
                      WHERE tenant_id=? AND principal_id=? AND artifact_id=? AND version_id=?
                     """)) {
            statement.setString(1, tenant);
            statement.setString(2, principal);
            statement.setString(3, artifactId);
            statement.setString(4, versionId);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).as("exact uploaded scene workspace row").isTrue();
                String workspace = row.getString(1);
                assertThat(row.next()).isFalse();
                return workspace;
            }
        }
    }

    /** Durable artifact rows of the principal whose content type or metadata mentions {@code needle}. */
    private static int rows(String tenant, String principal, String needle) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement("SELECT count(*) FROM media_artifacts WHERE tenant_id=? AND principal_id=? "
                     + "AND (content_type=? OR metadata_json LIKE ?)")) {
            statement.setString(1, tenant);
            statement.setString(2, principal);
            statement.setString(3, needle);
            statement.setString(4, "%" + needle + "%");
            try (var row = statement.executeQuery()) {
                row.next();
                return row.getInt(1);
            }
        }
    }
}
