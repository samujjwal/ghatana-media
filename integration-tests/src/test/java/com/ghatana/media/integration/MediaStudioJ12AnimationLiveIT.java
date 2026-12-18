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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.ffmpeg;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.ffprobe;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.probe;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.stream;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** Studio J12 uses a real launcher, PostgreSQL, S3 and FFmpeg. Identity and media are synthetic test fixtures. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaStudioJ12AnimationLiveIT {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void studioRendersVerifiesAndReopensExactAnimationAfterRestart() throws Exception {
        assertThat(ffmpeg()).as("MEDIA_DEV_RENDER_FFMPEG").isNotBlank();
        assertThat(ffprobe()).as("MEDIA_DEV_RENDER_FFPROBE").isNotBlank();
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-studio-j12-" + run;
        String bucket = "studio-j12-" + run;
        String schema = "media_dev_j12_" + run;
        Path repo = repositoryRoot();
        Path services = Files.createTempDirectory("studio-j12-services-");
        Path log = Files.createTempFile("studio-j12-launcher-", ".log");
        int port = MediaDevProjectTimelineRestartIT.freePort();
        Process launcher = null;
        Process browser = null;
        boolean passed = false;
        try (var auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, services, run, tenant, "studio-j12-" + run,
                Set.of("media.operation-slice.create-project.v1", "media.operation.project-timeline.read.v1",
                        "media.operation.project-timeline.write.v1", "media.operation.artifact.derive.v1"))) {
            try (var s3 = s3(LOCALSTACK)) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = new HashMap<>(environment(POSTGRES, LOCALSTACK, bucket, port, schema));
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            environment.put("MEDIA_DEV_RENDER_FFMPEG", ffmpeg());
            environment.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe());
            auth.configure(environment);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port, log);
            List<String> permissions = List.of("media:artifact:create", "media:artifact:write", "media:artifact:read",
                    "media:project:dev:create", "media:project:dev:read", "media:project:dev:write");
            String token = auth.syntheticHumanExplorerToken(permissions, 840);
            auth.selectWorkspaceContext(port, token);
            JsonNode status = get(port, tenant, token, "/dev/v1/animations/status", 200);
            assertThat(status.path("encoder").path("defaultCrf").asInt()).isEqualTo(14);
            assertThat(status.path("encoder").path("minCrf").asInt()).isEqualTo(10);
            assertThat(status.path("encoder").path("maxCrf").asInt()).isEqualTo(30);
            JsonNode project = post(port, tenant, token, "/dev/v1/projects", Map.of(
                    "selectedAuthorizedWorkspaceId", auth.workspace(), "title", "Studio J12 animation fixture",
                    "requestId", "j12-project-" + run), 201);
            String projectId = project.path("project").path("projectId").asString();
            String initialRevision = project.path("initialRevision").path("revisionId").asString();
            assertThat(projectId).isNotBlank();
            assertThat(initialRevision).isNotBlank();
            JsonNode timeline = post(port, tenant, token, "/dev/v1/projects/" + projectId + "/timelines", Map.of(
                    "expectedHeadRevisionId", initialRevision, "timelineId", "timeline-main",
                    "requestId", "j12-timeline-" + run), 201);
            String revision = timeline.path("revision").path("revisionId").asString();
            assertThat(revision).isNotBlank();

            Path vite = repo.resolve("apps/media-studio/node_modules/vite/bin/vite.js");
            assertThat(vite).isRegularFile();
            Path playwright = repo.resolve("node_modules/playwright/index.mjs");
            if (!Files.isRegularFile(playwright)) {
                try (var entries = Files.list(repo.resolve("node_modules/.pnpm"))) {
                    playwright = entries.filter(p -> p.getFileName().toString().startsWith("playwright@1.63.0"))
                            .map(p -> p.resolve("node_modules/playwright/index.mjs"))
                            .filter(Files::isRegularFile).findFirst().orElseThrow();
                }
            }
            ProcessBuilder builder = new ProcessBuilder("node", repo.resolve("apps/media-studio/test/media-studio-j12-browser.mjs").toString());
            builder.directory(repo.toFile());
            builder.redirectError(ProcessBuilder.Redirect.appendTo(log.toFile()));
            Map<String, String> env = builder.environment();
            env.put("MEDIA_J12_STUDIO_TEST_ACCESS_TOKEN", token);
            env.put("MEDIA_J12_STUDIO_PROJECT_ID", projectId);
            env.put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(port));
            env.put("MEDIA_J01_STUDIO_PORT", Integer.toString(MediaDevProjectTimelineRestartIT.freePort()));
            env.put("MEDIA_J01_OWNER_TENANT", tenant);
            env.put("VITE_MEDIA_OIDC_ISSUER", auth.issuer());
            env.put("VITE_MEDIA_OIDC_CLIENT_ID", "ghatana-media-explorer");
            env.put("MEDIA_DEV_VITE_BINARY", vite.toString());
            env.put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwright.toString());
            browser = builder.start();
            JsonNode rendered;
            JsonNode browserReopened;
            try (var output = new BufferedReader(new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8));
                 var input = new BufferedWriter(new OutputStreamWriter(browser.getOutputStream(), StandardCharsets.UTF_8))) {
                rendered = event(browser, output, "rendered", log);
                stopLauncher(launcher);
                launcher = startLauncher(classpath, environment, log);
                awaitReady(launcher, port, log);
                auth.selectWorkspaceContext(port, token);
                input.write("RESTARTED\n");
                input.flush();
                browserReopened = event(browser, output, "reopened", log);
                assertThat(browserReopened.path("renderId").asString()).isEqualTo(rendered.path("renderId").asString());
            }
            assertThat(browser.waitFor(60, TimeUnit.SECONDS)).isTrue();
            assertThat(browser.exitValue()).as("Studio browser log: " + log).isZero();
            browser = null;
            String renderId = rendered.path("renderId").asString();
            JsonNode reopened = get(port, tenant, token, "/dev/v1/animations/renders/" + renderId, 200);
            assertThat(reopened.path("manifest").path("frameSetSha256").asString())
                    .isEqualTo(rendered.path("frameSetSha256").asString());
            JsonNode video = reopened.path("video");
            String videoId = video.path("artifactId").asString();
            StoredArtifact storedVideo = storedArtifact(POSTGRES, tenant, auth.principal(), videoId);
            assertThat(storedVideo.versionId()).isEqualTo(video.path("artifactVersionId").asString());
            assertThat(storedVideo.sha256()).isEqualTo(video.path("sha256").asString());
            byte[] videoBytes = exactContent(port, tenant, token, videoId, storedVideo);
            assertThat(videoBytes).isEqualTo(s3Bytes(LOCALSTACK, bucket, storedVideo));
            JsonNode stream = stream(probe(videoBytes, "mp4"), "video");
            assertThat(stream.path("codec_name").asString()).isEqualTo("h264");
            assertThat(stream.path("width").asInt()).isEqualTo(320);
            assertThat(stream.path("avg_frame_rate").asString()).isEqualTo("24/1");

            StoredArtifact manifest = storedArtifact(POSTGRES, tenant, auth.principal(), renderId);
            assertThat(manifest.versionId()).isEqualTo(reopened.path("manifestArtifact").path("artifactVersionId").asString());
            byte[] manifestBytes = exactContent(port, tenant, token, renderId, manifest);
            assertThat(manifestBytes).isEqualTo(s3Bytes(LOCALSTACK, bucket, manifest));
            assertThat(JSON.readTree(manifestBytes)).isEqualTo(reopened.path("manifest"));
            String limited = auth.syntheticHumanExplorerToken(List.of("media:project:dev:read"), 300);
            HttpResponse<String> denied = send(port, tenant, limited, "GET", "/dev/v1/animations/renders/" + renderId, null);
            assertThat(denied.statusCode()).as(denied.body()).isEqualTo(403);
            assertThat(JSON.readTree(denied.body()).path("error").path("code").asString())
                    .isEqualTo("ARTIFACT_PERMISSION_REQUIRED");
            assertThat(browserReopened.path("visualDifference").isNull())
                    .as(browserReopened.path("visualDifference").asString(""))
                    .isTrue();
            passed = true;
        } finally {
            if (browser != null && browser.isAlive()) stopProcessTree(browser);
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            dropSchema(POSTGRES, schema);
            deleteBucket(LOCALSTACK, bucket);
            deleteTree(services);
            if (passed) Files.deleteIfExists(log);
            else System.err.println("Studio J12 failure log retained at " + log);
        }
    }

    private static Path repositoryRoot() {
        Path path = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (path != null && !Files.isRegularFile(path.resolve("apps/media-studio/test/media-studio-j12-browser.mjs"))) {
            path = path.getParent();
        }
        if (path == null) throw new AssertionError("Media repository not found");
        return path;
    }

    private static JsonNode event(Process browser, BufferedReader output, String expected, Path log) throws Exception {
        FutureTask<String> line = new FutureTask<>(output::readLine);
        Thread thread = new Thread(line, "studio-j12-browser-output");
        thread.setDaemon(true);
        thread.start();
        String value = line.get(180, TimeUnit.SECONDS);
        assertThat(value).as("Expected %s; see %s", expected, log).isNotNull();
        JsonNode event = JSON.readTree(value);
        assertThat(event.path("event").asString()).isEqualTo(expected);
        return event;
    }

    private static void stopProcessTree(Process process) throws InterruptedException {
        var descendants = process.toHandle().descendants().toList();
        for (int i = descendants.size() - 1; i >= 0; i--) descendants.get(i).destroy();
        process.destroy();
        if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly();
        for (ProcessHandle descendant : descendants) if (descendant.isAlive()) descendant.destroyForcibly();
    }

    private static byte[] exactContent(int port, String tenant, String token, String id, StoredArtifact artifact)
            throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/dev/v1/artifacts/" + id + "/content?versionId=" + artifact.versionId()))
                .header("Authorization", "Bearer " + token).header("X-Tenant-Id", tenant)
                .header("If-Match", "sha256:" + artifact.sha256()).timeout(Duration.ofSeconds(20)).GET().build();
        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(sha256(response.body())).isEqualTo(artifact.sha256());
        return response.body();
    }
}
