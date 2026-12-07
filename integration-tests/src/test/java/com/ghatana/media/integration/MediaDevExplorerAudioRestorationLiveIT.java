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
import java.net.URI;
import java.net.URLEncoder;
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
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static com.ghatana.media.integration.MediaDevAudioSupport.*;
import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/**
 * Real Chromium drives the Explorer "Audio restoration A/B" page against a real launcher process (PostgreSQL + S3)
 * with deterministic synthetic WAV fixtures, known degradations and real FFmpeg restoration. The browser checks the
 * host's numbers on screen, plays verified source and restored clips through one player that switches at the same
 * position (mouse, then keyboard only), and checks focus, labels and the phone layout. The Java side then re-derives the
 * improvement and restarts the launcher to verify the exact stored artifacts and receipts. The principal and statements
 * are clearly synthetic TEST identities; transcript diff is intentionally not requested for these non-speech fixtures.
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevExplorerAudioRestorationLiveIT {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void explorerRestoresMeasuresAndSwitchesAbPlaybackOverVerifiedBytes() throws Exception {
        assumeTrue(ffmpeg() != null && ffprobe() != null, "FFmpeg/FFprobe tool paths are required");
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-explorer-audio-" + run;
        String principal = "test-principal-audio-" + run;
        String bucket = "media-dev-explorer-audio-" + run.substring(0, 12);
        String schema = "media_dev_explorer_audio_" + run.substring(0, 12);
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-explorer-audio-services-");
        Path log = Files.createTempFile("media-dev-explorer-audio-process-", ".log");
        Process launcher = null;
        Process browser = null;
        boolean passed = false;
        try {
            try (var s3 = s3(LOCALSTACK)) { s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build()); }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = new HashMap<>(environment(POSTGRES, LOCALSTACK, bucket, port, schema));
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            environment.put("MEDIA_DEV_RENDER_FFMPEG", ffmpeg());
            environment.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe());
            String token = issueDevToken(tenant, principal);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);

            // Deterministic multi-tone TEST reference and seeded degradation, registered through the real upload route.
            int sampleRate = 24_000;
            short[] cleanSamples = deterministicReference(sampleRate, 8);
            byte[] cleanFixtureBytes = wav(sampleRate, cleanSamples);
            String cleanId = upload(port, tenant, principal, token, "j07-ui-reference-" + run,
                    "reference.wav", "audio/wav", cleanFixtureBytes);
            var cleanArtifact = storedArtifact(POSTGRES, tenant, principal, cleanId);
            String cleanVersion = cleanArtifact.versionId();
            byte[] cleanBytes = s3Bytes(LOCALSTACK, bucket, cleanArtifact);
            Wav clean = decodeWithFfmpeg(cleanBytes);
            assertThat(clean.sampleRate()).isEqualTo(sampleRate);
            assertThat(clean.samples()).containsExactly(cleanSamples);
            byte[] degradedBytes = wav(clean.sampleRate(), degrade(clean.samples(), clean.sampleRate(), 12.0, 330.0, 0.6, 20261114L));
            String sourceId = upload(port, tenant, principal, token, "j07-ui-degraded-" + run, "degraded.wav", "audio/wav", degradedBytes);
            var sourceArtifact = storedArtifact(POSTGRES, tenant, principal, sourceId);
            String sourceVersion = sourceArtifact.versionId();
            Map<String, String> attestations = new HashMap<>();
            for (String[] target : new String[][] {{sourceId, sourceVersion}, {cleanId, cleanVersion}}) {
                JsonNode attestation = post(port, tenant, token, "/dev/v1/rights/attestations",
                        Map.of("artifactId", target[0], "artifactVersionId", target[1],
                                "statementKind", "MEDIA_RIGHTS", "scopes", List.of("PROCESSING"),
                                "basis", "TEST: deterministic synthetic PCM reference and its seeded test degradation; no real person or rights"), 201);
                attestations.put(target[0], attestation.path("attestationId").asString());
            }

            Path repoRoot = findMediaRepoRoot();
            Path script = repoRoot.resolve("apps/media-experience-explorer/test/dev-audio-restoration-live-browser.mjs");
            assertThat(Files.isRegularFile(script)).isTrue();
            Path viteBinary = findViteBinary(repoRoot);
            Path playwrightModule = findPlaywrightModule(repoRoot);
            ProcessBuilder builder = new ProcessBuilder("node", script.toString());
            builder.directory(repoRoot.toFile());
            builder.redirectError(ProcessBuilder.Redirect.appendTo(log.toFile()));
            Map<String, String> env = builder.environment();
            env.put("MEDIA_DEV_AUDIO_BROWSER_TOKEN", token);
            env.put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(port));
            env.put("MEDIA_DEV_VITE_BINARY", viteBinary.toString());
            env.put("MEDIA_DEV_VITE_VERSION", packageVersion(viteBinary));
            env.put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwrightModule.toString());
            env.put("MEDIA_DEV_AUDIO_SOURCE_ID", sourceId);
            env.put("MEDIA_DEV_AUDIO_SOURCE_VERSION", sourceVersion);
            env.put("MEDIA_DEV_AUDIO_REFERENCE_ID", cleanId);
            env.put("MEDIA_DEV_AUDIO_REFERENCE_VERSION", cleanVersion);
            browser = builder.start();

            JsonNode event;
            try (BufferedReader output = new BufferedReader(new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8))) {
                FutureTask<String> lineTask = new FutureTask<>(output::readLine);
                Thread reader = new Thread(lineTask, "media-dev-audio-browser-output");
                reader.setDaemon(true);
                reader.start();
                String line = lineTask.get(600, TimeUnit.SECONDS);
                assertThat(line).as("browser event; log=" + Files.readString(log)).isNotNull();
                event = JSON.readTree(line);
            }
            assertThat(browser.waitFor(60, TimeUnit.SECONDS)).isTrue();
            assertThat(browser.exitValue()).as("live browser script must pass; see " + log).isZero();
            assertThat(event.path("event").asString()).isEqualTo("restored");
            assertThat(event.path("verdict").asString()).isEqualTo("IMPROVED");
            assertThat(event.path("playbackSeconds").asDouble()).as("the browser audio element advanced").isGreaterThan(1.4);

            // Independently re-derive the improvement from the registered bytes; the source is unchanged.
            String restoredId = event.path("restored").path("artifactId").asString();
            var restoredArtifact = storedArtifact(POSTGRES, tenant, principal, restoredId);
            assertThat(restoredArtifact.versionId()).isEqualTo(event.path("restored").path("artifactVersionId").asString());
            assertThat(restoredArtifact.sha256()).isEqualTo(event.path("restored").path("sha256").asString());
            byte[] restoredBytes = s3Bytes(LOCALSTACK, bucket, restoredArtifact);
            assertThat(sha256(restoredBytes)).isEqualTo(restoredArtifact.sha256());
            Wav restored = decodeWithFfmpeg(restoredBytes);
            Wav degraded = decodeWithFfmpeg(degradedBytes);
            double before = snrDb(degraded.samples(), clean.samples());
            double after = snrDb(restored.samples(), clean.samples());
            System.out.printf("J07_UI snrVsClean %.2f dB -> %.2f dB (browser reported %.2f -> %.2f); clipped %d -> %d%n", before, after,
                    event.path("snrSource").asDouble(), event.path("snrRestored").asDouble(),
                    clippedSamples(degraded.samples()), clippedSamples(restored.samples()));
            assertThat(after).as("restored is closer to the clean reference").isGreaterThan(before + 1.0);
            assertThat(event.path("snrRestored").asDouble()).isCloseTo(after, org.assertj.core.data.Offset.offset(0.01));
            assertThat(clippedSamples(restored.samples())).isLessThanOrEqualTo(clippedSamples(degraded.samples()) / 10);
            String comparisonPath = "/dev/v1/audio/outputs/" + event.path("comparisonId").asString();
            JsonNode comparison = get(port, tenant, token, comparisonPath, 200);
            JsonNode report = comparison.path("report");
            assertThat(report.path("verdict").path("overall").asString()).isEqualTo("IMPROVED");
            assertThat(report.path("transcript").path("status").asString()).isEqualTo("NOT_REQUESTED");
            assertThat(event.path("comparisonRequest").has("transcript")).isFalse();

            // Reopen the browser-produced evidence using the same durable stores and a fresh launcher.
            stopLauncher(launcher);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            token = issueDevToken(tenant, principal);
            JsonNode reopened = get(port, tenant, token, comparisonPath, 200);
            assertThat(reopened.path("artifact")).isEqualTo(comparison.path("artifact"));
            assertThat(reopened.path("report")).isEqualTo(report);
            String reportId = reopened.path("artifact").path("artifactId").asString();
            var storedReport = storedArtifact(POSTGRES, tenant, principal, reportId);
            assertReportArtifact(reopened.path("artifact"), reportId, storedReport);
            String exactReportPath = "/dev/v1/artifacts/" + reportId + "/content?versionId="
                    + URLEncoder.encode(storedReport.versionId(), StandardCharsets.UTF_8);
            HttpRequest exactReport = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + exactReportPath))
                    .header("Authorization", "Bearer " + token).header("X-Tenant-Id", tenant)
                    .header("If-Match", "sha256:" + storedReport.sha256())
                    .timeout(Duration.ofSeconds(20)).GET().build();
            var download = HttpClient.newHttpClient().send(exactReport, HttpResponse.BodyHandlers.ofByteArray());
            assertThat(download.statusCode()).isEqualTo(200);
            assertThat(download.body()).isEqualTo(s3Bytes(LOCALSTACK, bucket, storedReport));
            assertThat(sha256(download.body())).isEqualTo(storedReport.sha256());
            assertThat(JSON.readTree(download.body())).isEqualTo(report);

            assertReportArtifact(report.path("source"), sourceId, sourceArtifact);
            assertReportArtifact(report.path("reference"), cleanId, cleanArtifact);
            assertReportArtifact(report.path("restored"), restoredId, restoredArtifact);
            JsonNode reopenedRestoration = get(port, tenant, token, "/dev/v1/audio/outputs/" + restoredId, 200);
            JsonNode reopenedOutput = reopenedRestoration.path("artifact");
            assertThat(reopenedOutput.path("artifactId").asString()).isEqualTo(restoredId);
            assertThat(reopenedOutput.path("artifactVersionId").asString()).isEqualTo(restoredArtifact.versionId());
            assertThat(reopenedOutput.path("sha256").asString()).isEqualTo(restoredArtifact.sha256());
            JsonNode reopenedSource = reopenedRestoration.path("lineage").path("source");
            assertThat(reopenedSource.path("artifactId").asString()).isEqualTo(sourceId);
            assertThat(reopenedSource.path("artifactVersionId").asString()).isEqualTo(sourceVersion);
            assertThat(reopenedSource.path("sha256").asString()).isEqualTo(sha256(degradedBytes));

            assertArtifactReadback(tenant, principal, bucket, sourceId, sourceArtifact, degradedBytes);
            assertArtifactReadback(tenant, principal, bucket, cleanId, cleanArtifact, cleanBytes);
            assertArtifactReadback(tenant, principal, bucket, restoredId, restoredArtifact, restoredBytes);
            assertThat(countArtifacts(POSTGRES, tenant, principal, "audio/wav")).as("clean + source + one restoration").isEqualTo(3);
            String comparisonRequest = event.path("comparisonRequest").toString();
            String submitPath = "/dev/v1/audio/comparisons";
            var allowedReplay = send(port, tenant, token, "POST", submitPath, comparisonRequest);
            assertThat(allowedReplay.statusCode()).as(allowedReplay.body()).isEqualTo(200);
            assertThat(JSON.readTree(allowedReplay.body()).path("artifact")).isEqualTo(comparison.path("artifact"));
            int reportsBefore = countArtifacts(POSTGRES, tenant, principal, "application/json");
            assertThat(attestations.get(sourceId)).isNotBlank();
            post(port, tenant, token, "/dev/v1/rights/attestations/" + attestations.get(sourceId) + "/revoke",
                    Map.of("reason", "TEST: revoke processing rights before replaying the exact A/B request"), 200);
            var deniedReplay = send(port, tenant, token, "POST", submitPath, comparisonRequest);
            assertThat(deniedReplay.statusCode()).as(deniedReplay.body()).isEqualTo(403);
            assertThat(JSON.readTree(deniedReplay.body()).path("error").path("code").asString())
                    .isEqualTo("RIGHTS_DECISION_REVOKED");
            assertThat(countArtifacts(POSTGRES, tenant, principal, "application/json")).isEqualTo(reportsBefore);
            browser = null;
            passed = true;
        } finally {
            if (browser != null && browser.isAlive()) stopProcessTree(browser);
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            dropSchema(POSTGRES, schema);
            deleteBucket(LOCALSTACK, bucket);
            if (passed) Files.deleteIfExists(log);
            else System.err.println("Explorer audio restoration live failure log retained at " + log);
            deleteTree(services);
        }
    }

    private static short[] deterministicReference(int sampleRate, int seconds) {
        short[] samples = new short[sampleRate * seconds];
        for (int i = 0; i < samples.length; i++) {
            double t = i / (double) sampleRate;
            double envelope = 0.62 + 0.24 * Math.sin(2 * Math.PI * 0.41 * t)
                    + 0.1 * Math.sin(2 * Math.PI * 0.17 * t);
            double signal = 7_800 * Math.sin(2 * Math.PI * 223 * t)
                    + 3_200 * Math.sin(2 * Math.PI * 617 * t)
                    + 1_400 * Math.sin(2 * Math.PI * 1_319 * t);
            samples[i] = (short) Math.round(envelope * signal);
        }
        return samples;
    }

    private static void assertReportArtifact(JsonNode reference, String artifactId, StoredArtifact expected) {
        assertThat(reference.path("artifactId").asString()).isEqualTo(artifactId);
        assertThat(reference.path("artifactVersionId").asString()).isEqualTo(expected.versionId());
        assertThat(reference.path("sha256").asString()).isEqualTo(expected.sha256());
    }

    private static void assertArtifactReadback(String tenant, String principal, String bucket, String artifactId,
            StoredArtifact expected, byte[] expectedBytes) throws Exception {
        var stored = storedArtifact(POSTGRES, tenant, principal, artifactId);
        assertThat(stored).as("stored identity for %s", artifactId).isEqualTo(expected);
        assertThat(s3Bytes(LOCALSTACK, bucket, stored)).as("stored bytes for %s", artifactId).isEqualTo(expectedBytes);
    }

    private static void stopProcessTree(Process process) throws InterruptedException {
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
        Path pnpm = findPnpmPackageBinary(repoRoot, "vite@", "vite/bin/vite.js");
        if (pnpm != null) return pnpm;
        Path global = globalNodeModules().resolve("vitest/node_modules/vite/bin/vite.js");
        assertThat(Files.isRegularFile(global)).as("a Vite installation is required").isTrue();
        return global;
    }

    private static Path findPlaywrightModule(Path repoRoot) throws Exception {
        for (String candidate : List.of("node_modules/playwright/index.mjs",
                "apps/media-experience-explorer/node_modules/playwright/index.mjs")) {
            Path path = repoRoot.resolve(candidate);
            if (Files.isRegularFile(path)) return path;
        }
        Path pnpm = findPnpmPackageBinary(repoRoot, "playwright@1.63.0", "playwright/index.mjs");
        if (pnpm != null) return pnpm;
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
