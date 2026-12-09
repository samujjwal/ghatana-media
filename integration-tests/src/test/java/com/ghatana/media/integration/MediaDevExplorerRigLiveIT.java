package com.ghatana.media.integration;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import tools.jackson.databind.JsonNode;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.ffmpeg;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.ffprobe;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.probe;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.stream;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real Chromium drives the Explorer "3D rig" page against a real launcher process (PostgreSQL + S3) and real FFmpeg.
 * The browser receives the host's typed refusals (unparseable spec is never sent; joint limit with its JSON path;
 * left-handed frame; over budget; a floor texture without a rights statement), renders with an attested texture,
 * shows the per-frame joint angles by keyboard, plays the stored MP4 in a real {@code <video>} element after the
 * registered SHA-256 matches, finds the end-effector marker in the browser's own decode at the host-projected pixel, and
 * verifies the GLB export. The Java side then reads the stored bytes back independently. TEST identities only; the rights
 * statement is a synthetic test principal's, not a real approval.
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevExplorerRigLiveIT {
    private static final String S3_IMAGE =
            "docker.io/pgsty/silo@sha256:c20d112390b9a9ce8c11b8af95ad35bcaa62f4759663c09c936cd8d2b511f329";
    private static final String S3_ACCESS_KEY = "j13-test-root";
    private static final String S3_SECRET_KEY = "j13-test-root-secret-0123456789";
    private static final String S3_KMS_SECRET_KEY = testKmsSecretKey();
    private static final int S3_API_PORT = 9000;

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final GenericContainer<?> SILO = new GenericContainer<>(DockerImageName.parse(S3_IMAGE))
            .withEnv("MINIO_ROOT_USER", S3_ACCESS_KEY)
            .withEnv("MINIO_ROOT_PASSWORD", S3_SECRET_KEY)
            .withEnv("MINIO_KMS_SECRET_KEY", S3_KMS_SECRET_KEY)
            .withCommand("server", "/data", "--console-address", ":9001")
            .withExposedPorts(S3_API_PORT)
            .waitingFor(Wait.forHttp("/minio/health/ready").forPort(S3_API_PORT).forStatusCode(200)
                    .withStartupTimeout(Duration.ofSeconds(90)));

    @Test
    void explorerAuthorsRigRendersPlaysTheVerifiedMp4InChromiumAndShowsJointAnglesAndTypedRefusals() throws Exception {
        assertThat(ffmpeg()).as("MEDIA_DEV_RENDER_FFMPEG").isNotBlank();
        assertThat(ffprobe()).as("MEDIA_DEV_RENDER_FFPROBE").isNotBlank();
        Path repoRoot = findMediaRepoRoot();
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-explorer-rig-" + run;
        String principal = "test-principal-rig-" + run;
        String bucket = "media-dev-explorer-rig-" + run.substring(0, 12);
        String schema = "media_dev_explorer_rig_" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-explorer-rig-services-");
        Path log = Files.createTempFile("media-dev-explorer-rig-process-", ".log");
        Process launcher = null;
        Process browser = null;
        boolean passed = false;
        try {
            try (var s3 = siloS3()) { s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build()); }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            Map<String, String> environment = new HashMap<>(environmentWithS3Endpoint(
                    POSTGRES, siloEndpoint(), "us-east-1", S3_ACCESS_KEY, S3_SECRET_KEY, bucket, port, schema));
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            environment.put("MEDIA_DEV_RENDER_FFMPEG", ffmpeg());
            environment.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe());
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            String token = issueDevToken(tenant, principal);

            // two lawful-image candidates: one attested by the (test) uploader, one without any statement
            byte[] okPng = sticker(0xFF9AA5B8, 0xFF6E7A90);
            byte[] deniedPng = sticker(0xFFFF00FF, 0xFF00FFFF);
            String okId = upload(port, tenant, principal, token, run + "-ok", "floor-ok.png", "image/png", okPng);
            String deniedId = upload(port, tenant, principal, token, run + "-denied", "floor-denied.png", "image/png", deniedPng);
            String okVersion = storedArtifact(POSTGRES, tenant, principal, okId).versionId();
            String deniedVersion = storedArtifact(POSTGRES, tenant, principal, deniedId).versionId();
            post(port, tenant, token, "/dev/v1/rights/attestations", Map.of("artifactId", okId, "artifactVersionId", okVersion,
                    "statementKind", "MEDIA_RIGHTS", "scopes", List.of("PROCESSING"),
                    "basis", "TEST: a synthetic image generated inside an automated test; a statement by a synthetic test principal, "
                            + "not a legal determination"), 201);
            int videosBefore = countArtifacts(tenant, principal, "video/mp4");

            Path script = repoRoot.resolve("apps/media-experience-explorer/test/dev-rig-live-browser.mjs");
            assertThat(script).isRegularFile();
            Path viteBinary = findViteBinary(repoRoot);
            Path playwrightModule = findPlaywrightModule(repoRoot);
            ProcessBuilder builder = new ProcessBuilder("node", script.toString());
            builder.directory(repoRoot.toFile());
            builder.redirectError(ProcessBuilder.Redirect.appendTo(log.toFile()));
            Map<String, String> env = builder.environment();
            env.put("MEDIA_DEV_RIG_BROWSER_TOKEN", issueDevToken(tenant, principal));
            env.put("MEDIA_DEV_RIG_ASSET_OK_ID", okId);
            env.put("MEDIA_DEV_RIG_ASSET_OK_VERSION", okVersion);
            env.put("MEDIA_DEV_RIG_ASSET_DENIED_ID", deniedId);
            env.put("MEDIA_DEV_RIG_ASSET_DENIED_VERSION", deniedVersion);
            env.put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(port));
            env.put("MEDIA_DEV_VITE_BINARY", viteBinary.toString());
            env.put("MEDIA_DEV_VITE_VERSION", packageVersion(viteBinary));
            env.put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwrightModule.toString());
            browser = builder.start();

            JsonNode event;
            try (BufferedReader output = new BufferedReader(new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8))) {
                FutureTask<String> lineTask = new FutureTask<>(output::readLine);
                Thread reader = new Thread(lineTask, "media-dev-rig-browser-output");
                reader.setDaemon(true);
                reader.start();
                String line = lineTask.get(300, TimeUnit.SECONDS);
                assertThat(line).as("browser event; log=" + Files.readString(log)).isNotNull();
                event = JSON.readTree(line);
            }
            assertThat(browser.waitFor(60, TimeUnit.SECONDS)).isTrue();
            assertThat(browser.exitValue()).as("live browser script must pass; see " + log).isZero();
            System.out.println("J13_UI_BROWSER_EVENT " + event);
            assertThat(event.path("event").asString()).isEqualTo("rigged");
            assertThat(event.path("playbackAdvancedSeconds").asDouble()).as("the browser <video> advanced").isGreaterThan(0.3);
            assertThat(event.path("videoWidth").asInt()).isEqualTo(320);
            assertThat(event.path("videoHeight").asInt()).isEqualTo(240);
            for (JsonNode seek : event.path("seeks")) {
                assertThat(seek.path("errorPx").asDouble()).as("browser-decoded marker vs host projection at frame " + seek.path("frame")).isLessThanOrEqualTo(2.0);
            }

            stopLauncher(launcher);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            token = issueDevToken(tenant, principal);

            // ---- independent readback of what the UI produced, after restart ----
            assertThat(countArtifacts(tenant, principal, "video/mp4")).as("exactly one registered video: every refusal registered nothing")
                    .isEqualTo(videosBefore + 1);
            JsonNode reopened = get(port, tenant, token, "/dev/v1/rigs/renders/" + event.path("renderId").asString(), 200);
            assertThat(reopened.path("manifest").path("frameSetSha256").asString()).isEqualTo(event.path("frameSetSha256").asString());
            String videoId = event.path("videoId").asString();
            StoredArtifact storedVideo = storedArtifact(POSTGRES, tenant, principal, videoId);
            assertThat(reopened.path("video").path("artifactVersionId").asString()).isEqualTo(storedVideo.versionId());
            byte[] mp4 = downloadExact(port, tenant, token, videoId, storedVideo, "video/mp4");
            assertThat(mp4).isEqualTo(s3Bytes(bucket, storedVideo));
            assertThat(sha256(mp4)).isEqualTo(event.path("videoSha256").asString());
            JsonNode videoProbe = probe(mp4, "mp4");
            assertThat(stream(videoProbe, "video").path("codec_name").asString()).isEqualTo("h264");
            assertThat(stream(videoProbe, "video").path("avg_frame_rate").asString()).isEqualTo("24/1");
            assertThat(stream(videoProbe, "video").path("width").asInt()).isEqualTo(320);
            assertThat(countArtifacts(tenant, principal, "model/gltf-binary")).as("exactly one registered GLB").isEqualTo(1);
            String glbId = event.path("glbId").asString();
            String glbVersion = event.path("glbVersion").asString();
            StoredArtifact storedGlb = storedArtifact(POSTGRES, tenant, principal, glbId);
            assertThat(storedGlb.versionId()).isEqualTo(glbVersion);
            assertThat(reopened.path("glb").path("artifactVersionId").asString()).isEqualTo(glbVersion);
            byte[] glb = downloadExact(port, tenant, token, glbId, storedGlb, "model/gltf-binary");
            assertThat(glb).isEqualTo(s3Bytes(bucket, storedGlb));
            assertThat(sha256(glb)).isEqualTo(event.path("glbSha256").asString());
            assertThat(java.nio.ByteBuffer.wrap(glb).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(0)).isEqualTo(0x46546c67);
            String manifestId = reopened.path("renderId").asString();
            StoredArtifact storedManifest = storedArtifact(POSTGRES, tenant, principal, manifestId);
            assertThat(reopened.path("manifestArtifact").path("artifactVersionId").asString()).isEqualTo(storedManifest.versionId());
            byte[] manifest = downloadExact(port, tenant, token, manifestId, storedManifest, "application/json");
            assertThat(manifest).isEqualTo(s3Bytes(bucket, storedManifest));
            assertThat(JSON.readTree(manifest)).isEqualTo(reopened.path("manifest"));
            passed = true;
        } finally {
            if (browser != null && browser.isAlive()) stopProcessTree(browser);
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            dropSchema(POSTGRES, schema);
            deleteBucket(bucket);
            if (passed) Files.deleteIfExists(log);
            else System.err.println("Explorer rig live failure log retained at " + log);
            deleteTree(services);
        }
    }

    private static URI siloEndpoint() {
        return URI.create("http://" + SILO.getHost() + ":" + SILO.getMappedPort(S3_API_PORT));
    }

    private static String testKmsSecretKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return "media-j13-test:" + Base64.getEncoder().encodeToString(key);
    }

    private static S3Client siloS3() {
        return S3Client.builder().endpointOverride(siloEndpoint()).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(S3_ACCESS_KEY, S3_SECRET_KEY)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build();
    }

    private static byte[] s3Bytes(String bucket, StoredArtifact stored) {
        String key = stored.objectReference().substring(("s3://" + bucket + "/").length());
        try (S3Client s3 = siloS3()) {
            return s3.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(key).build()).asByteArray();
        }
    }

    private static void deleteBucket(String bucket) {
        try (S3Client s3 = siloS3()) {
            s3.listObjectsV2(builder -> builder.bucket(bucket)).contents().forEach(object ->
                    s3.deleteObject(builder -> builder.bucket(bucket).key(object.key())));
            s3.deleteBucket(builder -> builder.bucket(bucket));
        } catch (Exception ignored) { }
    }

    private static byte[] downloadExact(int port, String tenant, String token, String id,
                                        StoredArtifact artifact, String mime) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/dev/v1/artifacts/" + id + "/content?versionId=" + artifact.versionId()))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenant)
                .header("If-Match", "sha256:" + artifact.sha256())
                .timeout(Duration.ofSeconds(20)).GET().build();
        HttpResponse<byte[]> downloaded = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());
        assertThat(downloaded.statusCode()).isEqualTo(200);
        assertThat(downloaded.headers().firstValue("Content-Type")).contains(mime);
        assertThat(sha256(downloaded.body())).isEqualTo(artifact.sha256());
        return downloaded.body();
    }

    private static int countArtifacts(String tenant, String principal, String contentType) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement("SELECT count(*) FROM media_artifacts WHERE tenant_id=? AND principal_id=? AND content_type=?")) {
            statement.setString(1, tenant);
            statement.setString(2, principal);
            statement.setString(3, contentType);
            try (var row = statement.executeQuery()) {
                row.next();
                return row.getInt(1);
            }
        }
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
