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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** Exercises the mounted Studio simulation panel against the real DEV_ONLY runtime and storage. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaStudioCreativeOutputsLiveIT {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void studioSimulatesAndReadsVerifiedArtifactForAuthorizedWorkspace() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-studio-creative-" + run;
        String bucket = "studio-creative-" + run;
        String schema = "media_dev_creative_" + run;
        Path repo = repositoryRoot();
        Path services = Files.createTempDirectory("studio-creative-services-");
        Path log = Files.createTempFile("studio-creative-launcher-", ".log");
        int port = MediaDevProjectTimelineRestartIT.freePort();
        Process launcher = null;
        Process browser = null;
        boolean passed = false;
        try (var auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, services, run, tenant, "studio-creative-" + run,
                Set.of("media.operation-slice.create-project.v1", "media.operation.project-timeline.read.v1",
                        "media.operation.project-timeline.write.v1", "media.operation.artifact.derive.v1"))) {
            try (var s3 = s3(LOCALSTACK)) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String classpath = services + java.io.File.pathSeparator + System.getProperty("media.child.classpath", "");
            assertThat(System.getProperty("media.child.classpath", "")).isNotBlank();
            Map<String, String> environment = new HashMap<>(environment(POSTGRES, LOCALSTACK, bucket, port, schema));
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            auth.configure(environment);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port, log);
            String token = auth.syntheticHumanExplorerToken(List.of("media:artifact:create", "media:artifact:write",
                    "media:artifact:read", "media:project:dev:create", "media:project:dev:read", "media:project:dev:write"), 840);
            auth.selectWorkspaceContext(port, token);
            JsonNode project = post(port, tenant, token, "/dev/v1/projects", Map.of(
                    "selectedAuthorizedWorkspaceId", auth.workspace(), "title", "Studio creative fixture",
                    "requestId", "creative-project-" + run), 201);
            String projectId = project.path("project").path("projectId").asString();
            assertThat(projectId).isNotBlank();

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
            ProcessBuilder builder = new ProcessBuilder("node", repo.resolve(
                    "apps/media-studio/test/media-studio-creative-outputs-browser.mjs").toString());
            builder.directory(repo.toFile());
            builder.redirectError(ProcessBuilder.Redirect.appendTo(log.toFile()));
            Map<String, String> env = builder.environment();
            env.put("MEDIA_STUDIO_CREATIVE_TEST_TOKEN", token);
            env.put("MEDIA_STUDIO_CREATIVE_TENANT", tenant);
            env.put("MEDIA_STUDIO_CREATIVE_PRINCIPAL", auth.principal());
            env.put("MEDIA_STUDIO_CREATIVE_WORKSPACE", auth.workspace());
            env.put("MEDIA_STUDIO_CREATIVE_PROJECT", projectId);
            env.put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(port));
            env.put("MEDIA_J01_STUDIO_PORT", Integer.toString(MediaDevProjectTimelineRestartIT.freePort()));
            env.put("VITE_MEDIA_OIDC_ISSUER", auth.issuer());
            env.put("VITE_MEDIA_OIDC_CLIENT_ID", "ghatana-media-explorer");
            env.put("MEDIA_DEV_VITE_BINARY", vite.toString());
            env.put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwright.toString());
            browser = builder.start();
            JsonNode result;
            try (var output = new BufferedReader(new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8))) {
                FutureTask<String> line = new FutureTask<>(output::readLine);
                Thread thread = new Thread(line, "studio-creative-browser-output");
                thread.setDaemon(true);
                thread.start();
                String value = line.get(180, TimeUnit.SECONDS);
                assertThat(value).as("Studio browser output; see " + log).isNotNull();
                result = JSON.readTree(value);
            }
            assertThat(browser.waitFor(60, TimeUnit.SECONDS)).isTrue();
            assertThat(browser.exitValue()).as("Studio browser log: " + log).isZero();
            browser = null;
            String outputId = result.path("outputId").asString();
            String digest = result.path("artifact").path("sha256").asString();
            StoredArtifact stored = storedArtifact(POSTGRES, tenant, auth.principal(), outputId);
            assertThat(stored.versionId()).isEqualTo(result.path("artifact").path("artifactVersionId").asString());
            assertThat(stored.contentType()).isEqualTo("application/json");
            assertThat(stored.sha256()).isEqualTo(digest);
            byte[] bytes = s3Bytes(LOCALSTACK, bucket, stored);
            assertThat(sha256(bytes)).isEqualTo(digest);
            JsonNode document = JSON.readTree(new String(bytes, StandardCharsets.UTF_8));
            assertThat(document.path("outputKind").asString()).isEqualTo("SIMULATED_OUTPUT_NOT_MEASUREMENT");
            JsonNode observations = document.path("observations");
            assertThat(observations.size()).isGreaterThan(1);
            assertThat(observations.get(observations.size() - 1).path("position").asDouble())
                    .isEqualTo(6.0, org.assertj.core.data.Offset.offset(1e-8));
            String limited = auth.syntheticHumanExplorerToken(List.of("media:project:dev:read"), 300);
            var denied = send(port, tenant, limited, "GET", "/dev/v1/artifacts/" + outputId + "/content?versionId="
                    + stored.versionId(), null);
            assertThat(denied.statusCode()).as(denied.body()).isEqualTo(403);
            assertThat(JSON.readTree(denied.body()).path("error").path("code").asString())
                    .isEqualTo("ARTIFACT_PERMISSION_REQUIRED");
            passed = true;
        } finally {
            if (browser != null && browser.isAlive()) {
                var descendants = browser.toHandle().descendants().toList();
                for (ProcessHandle child : descendants) child.destroyForcibly();
                browser.destroyForcibly();
            }
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            dropSchema(POSTGRES, schema);
            deleteBucket(LOCALSTACK, bucket);
            deleteTree(services);
            if (passed) Files.deleteIfExists(log);
            else System.err.println("Studio creative failure log retained at " + log);
        }
    }

    private static Path repositoryRoot() {
        Path path = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (path != null && !Files.isRegularFile(path.resolve(
                "apps/media-studio/test/media-studio-creative-outputs-browser.mjs"))) path = path.getParent();
        if (path == null) throw new AssertionError("Media repository not found");
        return path;
    }
}
