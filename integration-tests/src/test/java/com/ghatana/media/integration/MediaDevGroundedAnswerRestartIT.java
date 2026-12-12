package com.ghatana.media.integration;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/**
 * J-06 fail-closed real-process slice: a real launcher process (Testcontainers PostgreSQL + LocalStack S3) receives
 * an exact-version video request while no Document Intelligence v1 gateway is configured. It verifies rights denial
 * before child dispatch, then typed DI UNAVAILABLE without local model dispatch or answer registration, including
 * after launcher restart. Rights come from real attestations through the DEV rights routes by a synthetic TEST
 * principal. This negative slice does not establish the J-06 positive DI journey or production qualification.
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevGroundedAnswerRestartIT {
    private static final String ANSWERS = "/dev/v1/grounded-answers";
    private static final String QUESTION = "What title is printed on the slide?";

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void missingDocumentIntelligenceFailsClosedAcrossLauncherRestart() throws Exception {
        String ffmpeg = System.getenv("MEDIA_DEV_RENDER_FFMPEG");
        String ffprobe = System.getenv("MEDIA_DEV_RENDER_FFPROBE");
        Assumptions.assumeTrue(ffmpeg != null && !ffmpeg.isBlank() && ffprobe != null && !ffprobe.isBlank(),
                "SKIPPED: MEDIA_DEV_RENDER_FFMPEG/FFPROBE absent");

        // No local model or sidecar is needed: missing DI must stop the request before local model dispatch.
        Path work = Files.createTempDirectory("media-grounded-di-unavailable-it-");
        writeSceneFrame(work.resolve("frame.png"));
        byte[] mp4 = videoOnly(ffmpeg, work, "a.mp4");
        assertThat(mp4.length).as("source must fit one upload chunk").isLessThan(1_000_000);

        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-grounded-" + run;
        String principal = "media-dev-grounded-" + run;
        String bucket = "media-dev-grounded-" + run;
        String schema = "media_dev_grounded_" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-grounded-services-");
        Path log = Files.createTempFile("media-dev-grounded-process-", ".log");
        Process launcher = null;
        try {
            try (var s3 = s3(LOCALSTACK)) { s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build()); }

            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = new HashMap<>(environment(POSTGRES, LOCALSTACK, bucket, port, schema));
            environment.put("MEDIA_LOCAL_VISION_MODELS_ROOT",
                    work.resolve("unavailable-models").toAbsolutePath().toString());
            environment.put("MEDIA_LOCAL_VISION_SIDECAR_URL", "http://127.0.0.1:1");
            environment.put("MEDIA_LOCAL_VISION_SIDECAR_TOKEN", "unused-test-token-for-local-guard");
            environment.put("MEDIA_LOCAL_VISION_TIMEOUT_SECONDS", "480");
            environment.put("MEDIA_LOCAL_MODEL_ROOT", work.resolve("unavailable-stt-models").toAbsolutePath().toString());
            environment.put("MEDIA_WHISPER_CPP_BIN", work.resolve("unavailable-whisper").toAbsolutePath().toString());
            environment.put("MEDIA_DEV_RENDER_FFMPEG", ffmpeg);
            environment.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe);
            environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            launcher = startLauncher(classpath, environment, log);
            awaitLauncher(launcher, port, log);
            String token = issueDevToken(tenant, principal);

            String sourceId = upload(port, tenant, principal, token, run + "-a", "report.mp4", "video/mp4", mp4);
            String version = storedArtifact(POSTGRES, tenant, principal, sourceId).versionId();
            String requestId = "grounded-" + run;
            Map<String, Object> body = Map.of("requestId", requestId, "artifactId", sourceId,
                    "artifactVersionId", version, "question", QUESTION);

            // Rights denial remains earlier than the DI/local-model path and produces no answer artifact.
            HttpResponse<String> noRights = send(port, tenant, token, "POST", ANSWERS, JSON.writeValueAsString(body));
            assertThat(noRights.statusCode()).as(noRights.body()).isEqualTo(403);
            assertThat(noRights.body()).contains("RIGHTS_DENIED");
            assertThat(groundedRows(tenant)).isZero();

            attest(port, tenant, token, sourceId, version, "report");
            HttpResponse<String> unavailable = send(port, tenant, token, "POST", ANSWERS,
                    JSON.writeValueAsString(body));
            assertThat(unavailable.statusCode()).as(unavailable.body()).isEqualTo(503);
            assertThat(unavailable.body()).contains("GROUNDED_UNAVAILABLE", "DOCUMENT_INTELLIGENCE",
                    "UNAVAILABLE", "no local OCR fallback");
            assertThat(groundedRows(tenant)).as("missing DI never registers a grounded answer").isZero();

            // A restart does not add the absent DI binding; the same request remains retryable.
            stopLauncher(launcher);
            launcher = startLauncher(classpath, environment, log);
            awaitLauncher(launcher, port, log);
            token = issueDevToken(tenant, principal);
            HttpResponse<String> retried = send(port, tenant, token, "POST", ANSWERS, JSON.writeValueAsString(body));
            assertThat(retried.statusCode()).as(retried.body()).isEqualTo(503);
            assertThat(retried.body()).contains("GROUNDED_UNAVAILABLE", "DOCUMENT_INTELLIGENCE", "UNAVAILABLE");
            assertThat(groundedRows(tenant)).as("retry after restart still has no answer side effect").isZero();
        } finally {
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            dropSchema(POSTGRES, schema);
            deleteBucket(LOCALSTACK, bucket);
            deleteTree(services);
            deleteTree(work);
            Files.deleteIfExists(log);
        }
    }

    // ---- helpers ----

    private static String attest(int port, String tenant, String token, String artifactId, String version, String label)
            throws Exception {
        return post(port, tenant, token, "/dev/v1/rights/attestations", Map.of("artifactId", artifactId,
                "artifactVersionId", version, "statementKind", "MEDIA_RIGHTS", "scopes", List.of("PROCESSING"),
                "basis", "TEST: synthetic source generated by the integration test (" + label + ")"), 201)
                .path("attestationId").asString();
    }

    private static int groundedRows(String tenant) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "SELECT count(*) FROM media_artifacts WHERE tenant_id=? AND metadata_json LIKE '%groundedSchema%'")) {
            statement.setString(1, tenant);
            try (var rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private static byte[] videoOnly(String ffmpeg, Path work, String name) throws Exception {
        Path output = work.resolve(name);
        Process process = new ProcessBuilder(ffmpeg, "-nostdin", "-v", "error", "-y", "-loop", "1",
                "-framerate", "5", "-i", work.resolve("frame.png").toString(), "-t", "2", "-c:v", "libx264",
                "-pix_fmt", "yuv420p", output.toString()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertThat(process.waitFor(2, TimeUnit.MINUTES)).isTrue();
        assertThat(process.exitValue()).as("ffmpeg must build the video fixture").isZero();
        return Files.readAllBytes(output);
    }

    /** A title in text plus a red square and a blue circle, rendered with Java2D. */
    private static void writeSceneFrame(Path out) throws Exception {
        var image = new java.awt.image.BufferedImage(640, 360, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics();
        try {
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, 640, 360);
            g.setColor(new java.awt.Color(220, 30, 30));
            g.fillRect(50, 150, 200, 170);
            g.setColor(new java.awt.Color(30, 60, 220));
            g.fillOval(360, 150, 200, 170);
            g.setColor(java.awt.Color.BLACK);
            g.setFont(new java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.BOLD, 54));
            g.drawString("QUARTERLY REPORT", 50, 90);
        } finally {
            g.dispose();
        }
        javax.imageio.ImageIO.write(image, "png", out.toFile());
    }

    /** Bounded launcher startup wait with a log tail on failure. */
    private static void awaitLauncher(Process process, int port, Path log) throws Exception {
        long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) break;
            try {
                HttpResponse<String> response = HttpClient.newHttpClient().send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health/ready")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) return;
            } catch (java.io.IOException ignored) { }
            Thread.sleep(500);
        }
        List<String> lines = Files.readAllLines(log);
        System.out.println("GROUNDED-IT launcher not ready (alive=" + process.isAlive() + "); log tail:\n"
                + String.join("\n", lines.subList(Math.max(0, lines.size() - 60), lines.size())));
        throw new AssertionError("MediaLauncher did not become ready");
    }


}
