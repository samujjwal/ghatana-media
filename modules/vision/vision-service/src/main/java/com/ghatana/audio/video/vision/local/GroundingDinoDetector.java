package com.ghatana.audio.video.vision.local;

import com.ghatana.audio.video.vision.detection.VisionDetector;
import com.ghatana.audio.video.vision.image.BoundedImageDecoder;
import com.ghatana.audio.video.vision.model.BoundingBox;
import com.ghatana.audio.video.vision.model.DetectedObject;
import com.ghatana.audio.video.vision.model.DetectionOptions;
import com.ghatana.audio.video.vision.provider.CanonicalVisionMediaProcessingProvider;
import com.ghatana.audio.video.vision.video.MediaOciBrokerClient;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Opt-in adapter for one requested class of the frozen DEV Grounding DINO candidate.
 * The authenticated sidecar owns model verification and serialized inference.
 * This adapter grants no production, OCI or general-purpose detector qualification.
 */
public final class GroundingDinoDetector implements VisionDetector {
    /** The pinned capped-query configuration permits at most two detections per frame. */
    public static final int MAX_RESULTS = 2;
    private static final Set<String> CLASSES = Set.of(
            "table", "dog", "flower", "candle", "lamp", "fork", "spoon", "knife", "vase", "guitar", "train", "piano");
    public static final Map<String, String> IDENTITY = Map.of(
            "modelId", "IDEA-Research/grounding-dino-tiny",
            "revision", "a2bb814dd30d776dcf7e30523b00659f4f141c71",
            "fileSetSha256", "e6e9230ddaa1829b440023e999092a72b4dcca17c502e2f54542e521f100f008",
            "candidateConfigSha256", "e3221dfa04e97a77ed39fe7557d37b23b1983ef8e3668747fe7bd43f87bd1875",
            "candidateRuntimeSha256", "17d6e450b088dae2593394a760303fcace61e5d3808b2e6e263bbe3d6dd63453",
            "baseRuntimeSha256", "ace976f48dfcb18d572bfb39278e1c6d34c534bc4012c5855deffb20bd3f7766",
            "qualification", "DEV_ONLY");

    private final LocalVisionSidecarClient client;
    private final MediaOciBrokerClient broker;
    private final String brokerProfile;
    private final String brokerImage;
    private final String targetClass;

    public GroundingDinoDetector(LocalVisionSidecarClient client, String targetClass) {
        this.client = Objects.requireNonNull(client, "client");
        this.broker = null;
        this.brokerProfile = null;
        this.brokerImage = null;
        if (targetClass == null || !CLASSES.contains(targetClass)) {
            throw new IllegalArgumentException("target class is outside the frozen candidate vocabulary");
        }
        this.targetClass = targetClass;
    }

    /** Explicit DEV-only protected-broker binding. */
    public GroundingDinoDetector(MediaOciBrokerClient broker, String profile, String image, String targetClass) {
        this.client = null;
        this.broker = Objects.requireNonNull(broker, "broker");
        if (profile == null || !profile.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || image == null || !image.matches("sha256:[a-f0-9]{64}")
                || targetClass == null || !CLASSES.contains(targetClass)) {
            throw new IllegalArgumentException("invalid DEV broker profile or target class");
        }
        this.brokerProfile = profile;
        this.brokerImage = image;
        this.targetClass = targetClass;
    }

    /** Explicit development-only provider binding. No production admission is inferred. */
    public CanonicalVisionMediaProcessingProvider developmentProvider() {
        return new CanonicalVisionMediaProcessingProvider(this,
                broker == null ? "grounding-dino-tiny-dev" : "grounding-dino-oci-tiny-dev",
                "a2bb814dd30d776dcf7e30523b00659f4f141c71:" + targetClass
                        + (broker == null ? "" : ":" + brokerProfile + ":" + brokerImage), false, MAX_RESULTS);
    }

    @Override
    public boolean isInitialized() {
        var health = health(Duration.ofSeconds(5));
        return health.state() == LocalVisionSidecarClient.Health.State.UP
                && IDENTITY.equals(health.body().get("groundingDino"));
    }

    /** Bounded authenticated health observation for the DEV catalog. */
    public LocalVisionSidecarClient.Health health(Duration timeout) {
        if (broker == null) return client.health(timeout);
        long start = System.nanoTime();
        boolean ready = broker.dinoReady(brokerProfile, brokerImage, timeout);
        return new LocalVisionSidecarClient.Health(ready ? LocalVisionSidecarClient.Health.State.UP
                : LocalVisionSidecarClient.Health.State.UNREACHABLE, (System.nanoTime() - start) / 1_000_000,
                ready ? Map.of("status", "UP", "groundingDino", IDENTITY) : Map.of());
    }

    public String targetClass() { return targetClass; }

    public boolean brokerBound() { return broker != null; }

    public String brokerImageId() { return brokerImage; }

    @Override
    public List<DetectedObject> detectObjects(byte[] imageData, DetectionOptions options) {
        Objects.requireNonNull(options, "options");
        if ((options.getTargetClasses() != null && !options.getTargetClasses().equals(Set.of(targetClass)))
                || (options.isConfidenceThresholdSpecified() && options.getConfidenceThreshold() != 0.2)
                || (options.isNmsThresholdSpecified() && options.getNmsThreshold() != 0.5)
                || options.isTrackObjects()) {
            throw new IllegalArgumentException("options do not match the frozen single-query detector");
        }
        if (imageData == null || imageData.length == 0 || imageData.length > 32 * 1024 * 1024) {
            throw new IllegalArgumentException("encoded image is outside the worker limit");
        }
        var decoded = BoundedImageDecoder.decode(imageData);
        if (!isInitialized()) throw new DetectionException("frozen DEV detector identity is unavailable or mismatched");
        try {
            JsonNode response;
            if (broker == null) response = client.groundingDino(imageData, targetClass);
            else {
                try { response = broker.dinoDetect(brokerProfile, brokerImage, targetClass, imageData); }
                catch (java.io.IOException failure) { throw new DetectionException("DEV DINO broker failed", failure); }
            }
            int width = decoded.getWidth(), height = decoded.getHeight();
            if (response.path("imageSize").path("width").asInt() != width
                    || response.path("imageSize").path("height").asInt() != height) {
                throw new IllegalArgumentException("worker image dimensions do not match oriented source");
            }
            JsonNode detections = response.path("results").path("detect");
            if (!detections.isArray() || detections.size() > MAX_RESULTS) {
                throw new IllegalArgumentException("invalid worker detections");
            }
            List<DetectedObject> result = new ArrayList<>();
            double previous = Double.POSITIVE_INFINITY;
            for (JsonNode item : detections) {
                JsonNode box = item.path("box"), score = item.path("score");
                if (!targetClass.equals(item.path("label").asString()) || !score.isNumber()
                        || !box.isArray() || box.size() != 4) {
                    throw new IllegalArgumentException("invalid worker detection");
                }
                double confidence = score.asDouble();
                if (!Double.isFinite(confidence) || confidence <= 0.2 || confidence > 1 || confidence > previous) {
                    throw new IllegalArgumentException("invalid worker confidence");
                }
                double[] coords = new double[4];
                for (int i = 0; i < 4; i++) {
                    if (!box.get(i).isNumber()) throw new IllegalArgumentException("invalid worker coordinate");
                    coords[i] = box.get(i).asDouble();
                    if (!Double.isFinite(coords[i]) || coords[i] < 0 || coords[i] > 1) {
                        throw new IllegalArgumentException("worker coordinate outside source");
                    }
                }
                if (coords[0] >= coords[2] || coords[1] >= coords[3]) {
                    throw new IllegalArgumentException("empty worker bounding box");
                }
                previous = confidence;
                var bounds = BoundingBox.builder().x(coords[0] * width).y(coords[1] * height)
                        .width((coords[2] - coords[0]) * width).height((coords[3] - coords[1]) * height).build();
                result.add(DetectedObject.builder().className(targetClass).confidence(confidence)
                        .boundingBox(bounds).build());
            }
            int max = options.getMaxDetections();
            return List.copyOf(result.subList(0, max > 0 ? Math.min(max, result.size()) : result.size()));
        } catch (RuntimeException failure) {
            throw new DetectionException("frozen DEV detector failed", failure);
        }
    }
}
