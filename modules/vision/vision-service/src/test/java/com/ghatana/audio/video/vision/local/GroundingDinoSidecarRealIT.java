package com.ghatana.audio.video.vision.local;

import com.ghatana.audio.video.vision.model.DetectionOptions;
import com.ghatana.media.runtime.MediaRuntimeContracts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Explicit DEV-only smoke using one licensed development image. Never reads the holdout. */
@EnabledIfEnvironmentVariable(named = "MEDIA_DINO_SMOKE_MODEL_DIR", matches = ".+")
class GroundingDinoSidecarRealIT {
    @Test
    void authenticatedWorkerRunsFrozenCandidateAndFailsClosed() throws Exception {
        Path root = Path.of(System.getenv("MEDIA_DINO_SMOKE_REPO")).toAbsolutePath();
        Path python = Path.of(System.getenv("MEDIA_DINO_SMOKE_PYTHON")).toAbsolutePath();
        Path model = Path.of(System.getenv("MEDIA_DINO_SMOKE_MODEL_DIR")).toAbsolutePath();
        Path script = root.resolve("tools/model-runtimes/vision/grounding_dino_sidecar.py");
        Path source = root.resolve("examples/media-reference-pack/open-images-vision-development-v1/bc7b4740914995e2.jpg");
        byte[] image = Files.readAllBytes(source);
        assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(image)))
                .isEqualTo("ecbba88e599071e1f1ef7d8bc63800a533eb6aead4befe88d3b87f2344751f71");

        long started = System.nanoTime();
        ProcessHandle process;
        try (var worker = LocalVisionSidecarProcess.start(python, script, model, Duration.ofMinutes(3))) {
            long startupMs = Duration.ofNanos(System.nanoTime() - started).toMillis();
            process = worker.processHandleForTesting();
            Path proc = Path.of("/proc", Long.toString(process.pid()));
            String addressLimit = Files.readAllLines(proc.resolve("limits")).stream()
                    .filter(line -> line.startsWith("Max address space")).findFirst().orElseThrow();
            String[] limitFields = addressLimit.trim().split("\\s{2,}");
            assertThat(Long.parseLong(limitFields[1])).isPositive().isLessThanOrEqualTo(16L * 1024 * 1024 * 1024);
            assertThat(Long.parseLong(limitFields[2])).isEqualTo(Long.parseLong(limitFields[1]));
            var client = worker.client(Duration.ofMinutes(2));
            var detector = new GroundingDinoDetector(client, "table");
            assertThat(detector.isInitialized()).isTrue();
            assertThat(detector.developmentProvider().productionEligible()).isFalse();
            var unauthorized = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(worker.baseUri() + "/v1/health"))
                            .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.discarding());
            assertThat(unauthorized.statusCode()).isEqualTo(401);
            assertThatThrownBy(() -> client.groundingDino(image, "person"))
                    .isInstanceOfSatisfying(LocalVisionSidecarClient.SidecarRejectedException.class,
                            error -> assertThat(error.status()).isEqualTo(400));
            assertThatThrownBy(() -> client.groundingDino(new byte[]{1, 2, 3}, "table"))
                    .isInstanceOfSatisfying(LocalVisionSidecarClient.SidecarRejectedException.class,
                            error -> assertThat(error.status()).isEqualTo(400));

            long inferenceStarted = System.nanoTime();
            // Exercise the typed canonical adapter with the actual pinned image and worker.
            // The source reader is an isolated test fixture, not a deployed artifact authority.
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(image));
            var request = new MediaRuntimeContracts.ProcessingJobRequest("req-1", "tenant-a", "principal-a", "corr-1",
                    "artifact-1", "sha256:" + sha, MediaRuntimeContracts.JobType.VISION, "", Map.of());
            var artifact = new MediaRuntimeContracts.MediaArtifact("tenant-a", "principal-a", "artifact-1", "image.jpg",
                    "image/jpeg", image.length, sha, "s3://test/image", "INTERNAL", Instant.now(),
                    Instant.now().plusSeconds(3600), Map.of());
            var context = new MediaRuntimeContracts.ProcessingContext(request, artifact, new MediaRuntimeContracts.Cancellation(),
                    null, (output, limit) -> {
                        output.write(image);
                        return new MediaRuntimeContracts.ArtifactContentReadReceipt(
                                MediaRuntimeContracts.ArtifactVersion.fromSha256(sha), sha, image.length);
                    });
            var attempt = new MediaRuntimeContracts.ProviderAttemptContext("tenant-a", "job-1", "req-1", 1, 1, "a".repeat(64));
            var submission = detector.developmentProvider().processAttempt(context, attempt).get();
            assertThat(submission.finality()).isEqualTo(MediaRuntimeContracts.AttemptFinality.SUCCEEDED);
            assertThat(submission.provenanceDigest()).isEqualTo(sha);
            var detections = (List<?>) submission.result().get("detections");
            long inferenceMs = Duration.ofNanos(System.nanoTime() - inferenceStarted).toMillis();
            assertThat(detections).isNotEmpty().hasSizeLessThanOrEqualTo(2);
            assertThat(detections).allSatisfy(detection -> {
                var entry = (Map<?, ?>) detection;
                assertThat(entry.get("label")).isEqualTo("table");
                assertThat((Double) entry.get("confidence")).isGreaterThan(0.2).isLessThanOrEqualTo(1.0);
                var box = (Map<?, ?>) entry.get("boundingBox");
                assertThat((Double) box.get("width")).isPositive();
                assertThat((Double) box.get("height")).isPositive();
            });
            String highWater = Files.readAllLines(proc.resolve("status")).stream()
                    .filter(line -> line.startsWith("VmHWM:")).findFirst().orElseThrow();
            long peakRssKiB = Long.parseLong(highWater.trim().split("\\s+")[1]);
            assertThat(peakRssKiB).isPositive();
            System.out.printf("DINO_DEV_SIDECAR startup_ms=%d inference_ms=%d detections=%d pid=%d peak_rss_kib=%d%n",
                    startupMs, inferenceMs, detections.size(), process.pid(), peakRssKiB);
            // Loss of the owned worker must fail closed before another inference is dispatched.
            assertThat(process.destroyForcibly()).isTrue();
            process.onExit().get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(detector.isInitialized()).isFalse();
            assertThatThrownBy(() -> detector.detectObjects(image, DetectionOptions.builder().build()))
                    .isInstanceOf(com.ghatana.audio.video.vision.detection.VisionDetector.DetectionException.class);
        }
        assertThat(process.isAlive()).as("owned worker exited after close").isFalse();
        try (var recovered = LocalVisionSidecarProcess.start(python, script, model, Duration.ofMinutes(3))) {
            assertThat(new GroundingDinoDetector(recovered.client(Duration.ofSeconds(5)), "table").isInitialized())
                    .as("replacement worker verifies the same pinned model").isTrue();
        }
    }
}
