package com.ghatana.media.integration;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/**
 * J-03 UI: real Chromium drives the Explorer caption correction page against a real launcher process (PostgreSQL + S3)
 * holding Whisper output for the exact licensed J03 stock recording. The page edits by keyboard,
 * saves new versions, retries an unknown outcome idempotently,
 * meets a stale-base conflict, lets the owner assign a reviewer and a second browser context (the assigned reviewer)
 * accept the exact version, then everything is read back after a launcher restart. Principals are synthetic test
 * principals; no decision is a human approval.
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevExplorerCaptionCorrectionLiveIT {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void explorerCorrectsRealWhisperCaptionsByKeyboardRetriesUnknownMeetsConflictAndAssignedReviewerAcceptsAcrossRestart()
            throws Exception {
        try (var live = MediaDevCaptionJourneyIT.Live.start("browser", POSTGRES, LOCALSTACK)) {
            exerciseBrowser(live);
        }
    }

    private static void exerciseBrowser(MediaDevCaptionJourneyIT.Live live) throws Exception {
        String tenant = live.tenant;
        String owner = live.owner;
        String reviewer = live.reviewer;
        int port = live.port;
        Path log = live.log;
        Process browser = null;
        try {
            String audioId = live.upload("stock-speech.wav", "audio/wav", MediaDevCaptionJourneyIT.stockAudio());
            String audioVersion = storedArtifact(POSTGRES, tenant, owner, audioId).versionId();
            String license = live.attest(audioId, audioVersion);
            JsonNode stt = live.ownerPost("/dev/v1/speech/transcriptions", Map.of(
                    "requestId", "stt-ui-" + live.run, "artifactId", audioId, "artifactVersionId", audioVersion,
                    "language", "en"), 201);
            assertThat(stt.path("text").asString()).isNotBlank();
            assertThat(stt.path("transcript").path("lineage").path("rightsDecision").asString()).contains(license);
            String machineId = stt.path("captions").path("artifact").path("artifactId").asString();
            String machineVersion = stt.path("captions").path("artifact").path("artifactVersionId").asString();

            Path repoRoot = findMediaRepoRoot();
            Path script = repoRoot.resolve("apps/media-experience-explorer/test/dev-caption-correction-live-browser.mjs");
            assertThat(Files.isRegularFile(script)).isTrue();
            Path viteBinary = findViteBinary(repoRoot);
            Path playwrightModule = findPlaywrightModule(repoRoot);
            String viteVersion = packageVersion(viteBinary);
            assertThat(viteVersion).isIn("7.3.1", "8.3.0");
            ProcessBuilder builder = new ProcessBuilder("node", script.toString());
            builder.directory(repoRoot.toFile());
            builder.redirectError(ProcessBuilder.Redirect.appendTo(log.toFile()));
            Map<String, String> env = builder.environment();
            env.put("MEDIA_DEV_CAPTION_BROWSER_TOKEN", live.ownerToken());
            env.put("MEDIA_DEV_CAPTION_BROWSER_PRINCIPAL", owner);
            env.put("MEDIA_DEV_CAPTION_BROWSER_REVIEWER_TOKEN", live.reviewerToken());
            env.put("MEDIA_DEV_CAPTION_BROWSER_REVIEWER_PRINCIPAL", reviewer);
            env.put("MEDIA_DEV_CAPTION_BROWSER_MACHINE_ID", machineId);
            env.put("MEDIA_DEV_CAPTION_BROWSER_MACHINE_VERSION", machineVersion);
            env.put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(port));
            env.put("MEDIA_DEV_VITE_BINARY", viteBinary.toString());
            env.put("MEDIA_DEV_VITE_VERSION", viteVersion);
            env.put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwrightModule.toString());
            browser = builder.start();

            try (BufferedReader output = new BufferedReader(new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8));
                 BufferedWriter input = new BufferedWriter(new OutputStreamWriter(browser.getOutputStream(), StandardCharsets.UTF_8))) {
                JsonNode created = readBrowserEvent(browser, output, "created", log);
                String v1 = created.path("v1").asString();
                String v2 = created.path("v2").asString();
                String caseId = created.path("reviewCaseId").asString();
                assertThat(List.of(machineId, v1, v2)).doesNotHaveDuplicates();

                // Exactly the machine version, v1 and v2 exist as WebVTT: the unknown-outcome retry and the stale
                // conflict created no extra version.
                assertThat(live.artifactCounts().get("text/vtt")).as("machine + v1 + v2").isEqualTo(3);
                JsonNode second = live.ownerGet("/dev/v1/captions/" + v2, 200);
                assertThat(second.path("lineage").path("parent").path("artifactId").asString()).isEqualTo(v1);
                assertThat(second.path("lineage").path("machineVersion").path("artifactId").asString()).isEqualTo(machineId);
                assertThat(second.path("lineage").path("correctedByPrincipalId").asString()).isEqualTo(owner);
                assertThat(second.path("lineage").path("correctionNumber").asInt()).isEqualTo(2);
                assertThat(second.path("lineage").path("source").path("artifactVersionId").asString()).isEqualTo(audioVersion);
                assertThat(second.path("lineage").path("rightsDecision").asString()).contains(license);
                assertThat(second.path("review").path("establishesApproval")).isEqualTo(JSON.readTree("false"));
                assertThat(second.path("review").path("acceptedByAssignedReviewer").asBoolean()).isTrue();
                assertThat(live.ownerGet("/dev/v1/captions/" + v1, 200)
                        .path("review").path("acceptedByAssignedReviewer").asBoolean()).isFalse();
                StoredArtifact machineRow = storedArtifact(POSTGRES, tenant, owner, machineId);
                assertThat(machineRow.versionId()).isEqualTo(machineVersion);
                assertThat(live.ownerGet("/dev/v1/captions/" + machineId, 200)
                        .path("artifact").path("sha256").asString()).isEqualTo(machineRow.sha256());

                live.restart();
                input.write("host-restarted\n");
                input.flush();

                JsonNode readback = readBrowserEvent(browser, output, "readback", log);
                assertThat(readback.path("v2").asString()).isEqualTo(v2);
                assertThat(readback.path("reviewCaseId").asString()).isEqualTo(caseId);
                assertThat(browser.waitFor(90, TimeUnit.SECONDS)).isTrue();
                assertThat(browser.exitValue()).as("live browser script must pass; see " + log).isZero();
                assertThat(live.artifactCounts().get("text/vtt")).as("readback created nothing").isEqualTo(3);
                HttpClient contentClient = HttpClient.newHttpClient();
                String contentToken = live.ownerToken();
                for (String captionId : List.of(machineId, v1, v2)) {
                    StoredArtifact exact = storedArtifact(POSTGRES, tenant, owner, captionId);
                    String uri = "http://127.0.0.1:" + port + "/dev/v1/artifacts/" + captionId
                            + "/content?versionId=" + exact.versionId();
                    HttpRequest read = HttpRequest.newBuilder(URI.create(uri))
                            .header("Authorization", "Bearer " + contentToken)
                            .header("X-Tenant-Id", tenant)
                            .header("If-Match", "sha256:" + exact.sha256())
                            .timeout(Duration.ofSeconds(15))
                            .GET().build();
                    HttpResponse<byte[]> download = contentClient.send(read, HttpResponse.BodyHandlers.ofByteArray());
                    assertThat(download.statusCode()).as(uri).isEqualTo(200);
                    assertThat(download.body()).isEqualTo(s3Bytes(LOCALSTACK, live.bucket, exact));
                    assertThat(sha256(download.body())).isEqualTo(exact.sha256());
                    if (captionId.equals(v2)) {
                        assertThat(new String(download.body(), StandardCharsets.UTF_8))
                                .contains(created.path("humanText2").asString());
                    }
                }

                JsonNode reviewCase = live.ownerGet("/dev/v1/reviews/" + caseId, 200);
                assertThat(reviewCase.path("reviewState").path("status").asString())
                        .isEqualTo("IDP_VERIFIED_REVIEWER_ACCEPT_CURRENT");
                assertThat(reviewCase.path("reviewState").path("identityAssurance").asString()).isEqualTo("OIDC_VERIFIED");
                assertThat(reviewCase.path("reviewState").path("assignmentCurrent")).isEqualTo(JSON.readTree("true"));
                assertThat(reviewCase.path("reviewState").path("humanReviewApproval")).isEqualTo(JSON.readTree("false"));
                assertThat(reviewCase.path("assignments").get(0).path("reviewerPrincipalId").asString()).isEqualTo(reviewer);
            }
        } finally {
            if (browser != null && browser.isAlive()) stopProcessTree(browser);
        }
    }

    private static String browserDiagnostics(Path log) throws Exception {
        // Never attach launcher logs or credentials to a JUnit assertion.
        try (var lines = Files.lines(log)) {
            return lines.filter(line -> line.startsWith("AssertionError") || line.startsWith("Error:")
                    || line.contains("dev-caption-correction-live-browser.mjs:") || line.startsWith("TimeoutError"))
                    .limit(6).map(line -> line.replaceAll("(?i)bearer\\s+[^\\s]+", "<redacted>"))
                    .collect(java.util.stream.Collectors.joining("\n"));
        }
    }

    private static JsonNode readBrowserEvent(Process browser, BufferedReader output, String expectedEvent, Path log)
            throws Exception {
        FutureTask<String> lineTask = new FutureTask<>(output::readLine);
        Thread reader = new Thread(lineTask, "media-dev-j03-browser-output");
        reader.setDaemon(true);
        reader.start();
        String line;
        try {
            line = lineTask.get(170, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException timeout) {
            stopProcessTree(browser);
            throw new AssertionError("Timed out waiting for browser event " + expectedEvent + "; log="
                    + (Files.exists(log) ? browserDiagnostics(log) : "<none>"), timeout);
        }
        String state = browser.isAlive() ? "still-running" : "exit=" + browser.exitValue();
        assertThat(line).as("browser event " + expectedEvent + "; process=" + state + "; log="
                + (Files.exists(log) ? browserDiagnostics(log) : "<none>")).isNotNull();
        JsonNode event = JSON.readTree(line);
        assertThat(event.path("event").asString()).isEqualTo(expectedEvent);
        return event;
    }

    private static void stopProcessTree(Process process) throws InterruptedException {
        if (process == null) return;
        var descendants = process.toHandle().descendants().toList();
        for (int index = descendants.size() - 1; index >= 0; index--) descendants.get(index).destroy();
        process.destroy();
        if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly();
        for (ProcessHandle descendant : descendants) {
            if (descendant.isAlive()) descendant.destroyForcibly();
        }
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
        if (Files.isRegularFile(local)) {
            assertThat(packageVersion(local)).as("workspace Vite pin").isEqualTo("7.3.1");
            return local;
        }
        Path globalVite = globalNodeModules().resolve("vitest/node_modules/vite/bin/vite.js");
        assertThat(Files.isRegularFile(globalVite)).as("a pinned Vite is required").isTrue();
        assertThat(packageVersion(globalVite)).isEqualTo("8.3.0");
        return globalVite;
    }

    private static Path findPlaywrightModule(Path repoRoot) throws Exception {
        for (String candidate : List.of("node_modules/playwright/index.mjs",
                "apps/media-experience-explorer/node_modules/playwright/index.mjs")) {
            Path local = repoRoot.resolve(candidate);
            if (Files.isRegularFile(local)) return local;
        }
        Path global = globalNodeModules().resolve("@playwright/test/index.mjs");
        assertThat(Files.isRegularFile(global)).as("Playwright 1.63.0 is required").isTrue();
        return global;
    }

    private static String packageVersion(Path executable) throws Exception {
        Path resolved = executable.toRealPath();
        Path packageJson = resolved.getParent().getParent().resolve("package.json");
        return JSON.readTree(Files.readString(packageJson)).path("version").asString();
    }

    private static Path globalNodeModules() throws Exception {
        Process npm = new ProcessBuilder("npm", "root", "-g").redirectErrorStream(true).start();
        byte[] output = npm.getInputStream().readAllBytes();
        assertThat(npm.waitFor(10, TimeUnit.SECONDS)).isTrue();
        return Path.of(new String(output, StandardCharsets.UTF_8).trim());
    }
}
