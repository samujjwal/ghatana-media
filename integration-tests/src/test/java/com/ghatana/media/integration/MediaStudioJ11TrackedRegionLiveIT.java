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
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.ghatana.media.integration.MediaDevExplorerRegionEditLiveIT.*;
import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** Hosted Studio J-11, using the same real video, detector and source policy fixtures as the Explorer test. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaStudioJ11TrackedRegionLiveIT {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void studioEditsAppliesRejectsWrongSourceAndRestoresAfterRestart() throws Exception {
        Path home = Path.of(System.getProperty("user.home"));
        Path models = Path.of(System.getenv().getOrDefault("MEDIA_LOCAL_VISION_MODELS_ROOT", home.resolve(".local/share/ghatana-media/models").toString()));
        Path python = Path.of(System.getenv().getOrDefault("MEDIA_LOCAL_VISION_PYTHON", home.resolve(".local/share/ghatana-media/runtimes/vision-venv/bin/python").toString()));
        Path script = locate("tools/model-runtimes/vision/vision_sidecar.py");
        assertThat(script).isNotNull();
        assertThat(Files.isExecutable(python)).isTrue();
        assertThat(models.resolve("florence-2-large/ghatana-model-manifest.json")).exists();
        assertThat(models.resolve("qwen2.5-vl-7b-instruct/ghatana-model-manifest.json")).exists();
        Path ffmpeg = Path.of(System.getenv().getOrDefault("MEDIA_DEV_RENDER_FFMPEG", "/usr/bin/ffmpeg"));
        Path ffprobe = Path.of(System.getenv().getOrDefault("MEDIA_DEV_RENDER_FFPROBE", "/usr/bin/ffprobe"));
        Path digestCache = Path.of(System.getenv().getOrDefault("MEDIA_LOCAL_MODEL_DIGEST_CACHE",
                Path.of(System.getProperty("java.io.tmpdir"), "ghatana-media-vision-model-digests.json").toString()));
        Path repo = findMediaRepoRoot();
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-studio-j11-" + run, bucket = "studio-j11-" + run.substring(0, 12), schema = "media_dev_studio_j11_" + run;
        int port = MediaDevProjectTimelineRestartIT.freePort(), sidecarPort = MediaDevProjectTimelineRestartIT.freePort();
        byte[] tokenBytes = new byte[24]; new SecureRandom().nextBytes(tokenBytes);
        String sidecarToken = HexFormat.of().formatHex(tokenBytes), lineage = "studio-j11-" + run;
        Path services = Files.createTempDirectory("studio-j11-services-"), work = Files.createTempDirectory("studio-j11-work-");
        Path log = Files.createTempFile("studio-j11-process-", ".log");
        Process sidecar = null, launcher = null, browser = null;
        boolean passed = false;
        var scopes = Set.of("media.operation-slice.create-project.v1", "media.operation.project-timeline.read.v1",
                "media.operation.project-timeline.write.v1", "media.operation.artifact.derive.v1", "media.operation.vision-analysis.v1");
        var permissions = List.of("media:artifact:create", "media:artifact:write", "media:artifact:read", "media:project:dev:create",
                "media:project:dev:read", "media:project:dev:write", "media:artifact:derive");
        try (var auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, services.resolve("shared-auth"), run, tenant,
                "studio-j11-" + run, scopes)) {
            String principal = auth.principal();
            try (var s3 = s3(LOCALSTACK)) { s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build()); }
            sidecar = startSidecar(python, script, models, home, sidecarPort, sidecarToken, digestCache);
            awaitSidecar(sidecar, sidecarPort, sidecarToken);
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> env = new HashMap<>(environment(POSTGRES, LOCALSTACK, bucket, port, schema));
            env.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            env.put("MEDIA_LOCAL_VISION_MODELS_ROOT", models.toString());
            env.put("MEDIA_LOCAL_VISION_SIDECAR_URL", "http://127.0.0.1:" + sidecarPort);
            env.put("MEDIA_LOCAL_VISION_SIDECAR_TOKEN", sidecarToken);
            env.put("MEDIA_LOCAL_VISION_TIMEOUT_SECONDS", "480");
            env.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            env.put("MEDIA_DEV_REGION_EDIT_ENABLED", "true");
            env.put("MEDIA_DEV_TIMELINE_EDIT_RECEIPT_ENABLED", "true");
            env.put("MEDIA_LOCAL_MODEL_DIGEST_CACHE", digestCache.toString());
            env.put("MEDIA_DEV_RENDER_FFMPEG", ffmpeg.toString());
            env.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe.toString());
            env.put("MEDIA_RIGHTS_AUTHORITY", "postgresql");
            auth.configure(env);
            String token = auth.syntheticHumanExplorerToken(permissions, 600);
            launcher = startLauncher(classpath, env, log); awaitReadyPatiently(launcher, port); auth.selectWorkspaceContext(port, token);
            byte[] video = TrackingVideoFixture.generate(ffmpeg, work, true);
            Path videoFile = work.resolve("source.mp4"); Files.write(videoFile, video);
            var probe = TrackingVideoFixture.probe(ffprobe, videoFile);
            assertThat(irregular(probe.pts().stream().mapToLong(Long::longValue).toArray())).isTrue();
            String videoId = upload(port, tenant, principal, token, run + "-video", "motion.mp4", "video/mp4", video);
            String version = storedArtifact(POSTGRES, tenant, principal, videoId).versionId();
            attest(port, tenant, token, videoId, version, "studio-source");
            JsonNode tracks = postRetrying(port, tenant, token, "/dev/v1/vision/tracks", Map.of("requestId", "track-" + run,
                    "artifactId", videoId, "artifactVersionId", version, "maxFrames", 12), 201);
            String tracksId = tracks.path("outputId").asString(), tracksVersion = tracks.path("artifact").path("artifactVersionId").asString();
            JsonNode tracksDoc = JSON.readTree(new String(s3Bytes(LOCALSTACK, bucket,
                    storedArtifact(POSTGRES, tenant, principal, tracksId)), StandardCharsets.UTF_8));
            String track = carTrackId(tracksDoc, probe); assertThat(track).as("real Florence track").isNotNull();
            JsonNode empty = emptyTimeline(port, tenant, token);
            stopLauncher(launcher); launcher = null;
            var source = new ProjectSource(videoId, version, sha256(video), "test-fixture:region-video:" + run);
            MediaDevProjectTimelineRestartIT.provisionTimelineSourceRights(env, tenant, principal, auth.workspace(),
                    source.id(), source.version(), source.sha(), source.provenance(), source.id());
            Path policy = services.resolve("region-policy.json");
            projectPolicy(policy, env, tenant, principal, auth.workspace(), empty, empty, List.of(source));
            launcher = startLauncher(classpath, env, log); awaitReadyPatiently(launcher, port); auth.selectWorkspaceContext(port, token);
            JsonNode before = projectClip(port, tenant, token, videoId, version, empty);
            String projectId = before.path("projectId").asString(), projectPath = "/dev/v1/projects/" + projectId;

            Path vite = repo.resolve("apps/media-studio/node_modules/vite/bin/vite.js"); assertThat(vite).isRegularFile();
            ProcessBuilder builder = new ProcessBuilder("node", repo.resolve("apps/media-studio/test/media-studio-j11-browser.mjs").toString());
            builder.directory(repo.toFile()); builder.redirectError(ProcessBuilder.Redirect.appendTo(log.toFile()));
            Map<String, String> browserEnv = builder.environment();
            browserEnv.put("MEDIA_J11_STUDIO_TEST_ACCESS_TOKEN", token); browserEnv.put("MEDIA_J11_STUDIO_PROJECT_ID", projectId);
            browserEnv.put("MEDIA_J11_STUDIO_LINEAGE_ID", lineage); browserEnv.put("MEDIA_J11_STUDIO_SOURCE_ID", videoId);
            browserEnv.put("MEDIA_J11_STUDIO_SOURCE_VERSION", version); browserEnv.put("MEDIA_J11_STUDIO_TRACKS_ID", tracksId);
            browserEnv.put("MEDIA_J11_STUDIO_TRACKS_VERSION", tracksVersion); browserEnv.put("MEDIA_J11_STUDIO_TRACK_ID", track);
            browserEnv.put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(port));
            browserEnv.put("MEDIA_J01_STUDIO_PORT", Integer.toString(MediaDevProjectTimelineRestartIT.freePort()));
            browserEnv.put("MEDIA_J01_OWNER_TENANT", tenant); browserEnv.put("VITE_MEDIA_OIDC_ISSUER", auth.issuer());
            browserEnv.put("VITE_MEDIA_OIDC_CLIENT_ID", "ghatana-media-explorer");
            browserEnv.put("MEDIA_DEV_VITE_BINARY", vite.toString()); browserEnv.put("MEDIA_DEV_PLAYWRIGHT_MODULE", findPlaywrightModule(repo).toString());
            browser = builder.start();
            try (var output = new BufferedReader(new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8));
                 var input = new BufferedWriter(new OutputStreamWriter(browser.getOutputStream(), StandardCharsets.UTF_8))) {
                JsonNode rendered = readEvent(browser, output, "rendered", log, 600);
                JsonNode artifact = rendered.path("artifact");
                String renderedId = artifact.path("artifactId").asString();
                StoredArtifact row = storedArtifact(POSTGRES, tenant, principal, renderedId);
                assertThat(row.versionId()).isEqualTo(artifact.path("artifactVersionId").asString());
                assertThat(row.sha256()).isEqualTo(artifact.path("sha256").asString());
                attest(port, tenant, token, renderedId, row.versionId(), "studio-rendered");
                var derivative = new ProjectSource(renderedId, row.versionId(), row.sha256(), "test-fixture:region-derivative:" + run);
                MediaDevProjectTimelineRestartIT.provisionTimelineSourceRights(env, tenant, principal, auth.workspace(),
                        derivative.id(), derivative.version(), derivative.sha(), derivative.provenance(), derivative.id());
                stopLauncher(launcher); launcher = null;
                projectPolicy(policy, env, tenant, principal, auth.workspace(), before, before, List.of(source, derivative));
                launcher = startLauncher(classpath, env, log); awaitReadyPatiently(launcher, port);
                token = auth.syntheticHumanExplorerToken(permissions, 600); auth.selectWorkspaceContext(port, token);
                input.write("RESTARTED " + token + "\n"); input.flush();
                JsonNode applied = readEvent(browser, output, "applied", log, 300).path("receipt");
                JsonNode appliedHead = get(port, tenant, token, projectPath, 200).path("currentRevision");
                assertThat(appliedHead.path("revisionId")).isEqualTo(applied.path("revisionId"));
                assertThat(appliedHead.path("parentRevisionId")).isEqualTo(before.path("revisionId"));
                assertThat(appliedHead.path("timelines").get(0).path("graph").path("clips").get(0).path("source").path("artifactVersionId").asString())
                        .isEqualTo(row.versionId());
                stopLauncher(launcher); launcher = null;
                projectPolicy(policy, env, tenant, principal, auth.workspace(), appliedHead, before, List.of(source));
                launcher = startLauncher(classpath, env, log); awaitReadyPatiently(launcher, port);
                token = auth.syntheticHumanExplorerToken(permissions, 600); auth.selectWorkspaceContext(port, token);
                input.write("RESTARTED " + token + "\n"); input.flush();
                JsonNode restored = readEvent(browser, output, "restored", log, 300).path("receipt");
                JsonNode restoredHead = get(port, tenant, token, projectPath, 200).path("currentRevision");
                assertThat(restoredHead.path("revisionId")).isEqualTo(restored.path("revisionId"));
                assertThat(restoredHead.path("parentRevisionId")).isEqualTo(appliedHead.path("revisionId"));
                assertThat(restoredHead.path("timelines").get(0).path("graph")).isEqualTo(before.path("timelines").get(0).path("graph"));
                assertThat(s3Bytes(LOCALSTACK, bucket, storedArtifact(POSTGRES, tenant, principal, videoId))).isEqualTo(video);
            }
            assertThat(browser.waitFor(60, TimeUnit.SECONDS)).isTrue();
            assertThat(browser.exitValue()).as("Studio browser log: " + log).isZero(); browser = null; passed = true;
        } finally {
            if (browser != null && browser.isAlive()) stopProcessTree(browser);
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            if (sidecar != null) sidecar.destroyForcibly();
            dropSchema(POSTGRES, schema); deleteBucket(LOCALSTACK, bucket); deleteTree(services); deleteTree(work);
            if (passed) Files.deleteIfExists(log); else System.err.println("Studio J11 failure log retained at " + log);
        }
    }
}
