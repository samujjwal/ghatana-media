package com.ghatana.audio.video.vision.grpc;

import com.ghatana.audio.video.common.observability.MediaProcessingMetrics;
import com.ghatana.audio.video.vision.model.VisionCapabilityProfile;
import com.ghatana.audio.video.vision.model.VisionModelProfile;
import com.ghatana.audio.video.vision.model.VisionProviderAdmission;
import com.ghatana.audio.video.vision.scenetext.DocumentIntelligenceSceneTextFactory;
import com.ghatana.audio.video.vision.scenetext.MediaRuntimeSceneTextSource;
import com.ghatana.audio.video.vision.scenetext.SceneTextRecognitionService;
import com.ghatana.audio.video.vision.video.VideoFrameExtractor;
import com.ghatana.audio.video.vision.yolo.YoloV8Adapter;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Production composition gated by trusted model/license provider admission.
 *
 * <p>Two explicit capability profiles exist. {@code FULL_VISION} (default) preserves the
 * existing contract: an admitted YOLO detector is required before the server binds, and a
 * Document Intelligence scene-text binding is optional alongside it. {@code OCR_ONLY} composes
 * no detector at all; it requires a qualified DI binding and the canonical Media runtime port
 * that supplies source authorization and trusted frame pixels. Detector RPCs under
 * {@code OCR_ONLY} remain unavailable through the normal NOT_ADMITTED gate — never through a
 * dummy provider.
 */
public final class ProductionVisionGrpcService extends VisionGrpcService implements AutoCloseable {
    private final YoloV8Adapter detector;
    private final VisionCapabilityProfile capabilityProfile;
    private final SceneTextBinding sceneText;
    private final MediaProcessingRuntimePort mediaRuntimePort;
    private final ExecutorService inferenceWorkers;
    private AutoCloseable ownedRuntimePort;
    private final AtomicBoolean closed = new AtomicBoolean();

    public ProductionVisionGrpcService(MediaProcessingMetrics metrics) {
        this(metrics, Metrics.globalRegistry, null);
    }

    /** Runtime integration seam; it does not qualify a model or authorize source processing. */
    public ProductionVisionGrpcService(MediaProcessingMetrics metrics, MediaProcessingRuntimePort mediaRuntimePort) {
        this(compose(System.getenv(), mediaRuntimePort), metrics, Metrics.globalRegistry, mediaRuntimePort);
    }

    ProductionVisionGrpcService(MediaProcessingMetrics metrics, MeterRegistry providerMetrics) {
        this(compose(System.getenv()), metrics, providerMetrics, null);
    }

    ProductionVisionGrpcService(MediaProcessingMetrics metrics, MeterRegistry providerMetrics,
                                MediaProcessingRuntimePort mediaRuntimePort) {
        this(compose(System.getenv(), mediaRuntimePort), metrics, providerMetrics, mediaRuntimePort);
    }

    ProductionVisionGrpcService(Composition composition, MediaProcessingMetrics metrics) {
        this(composition, metrics, Metrics.globalRegistry);
    }

    ProductionVisionGrpcService(Composition composition, MediaProcessingMetrics metrics,
                                MeterRegistry providerMetrics) {
        this(composition, metrics, providerMetrics, null);
    }

    ProductionVisionGrpcService(Composition composition, MediaProcessingMetrics metrics,
                                MeterRegistry providerMetrics, MediaProcessingRuntimePort mediaRuntimePort) {
        super(composition, metrics, null, providerMetrics);
        this.detector = composition.detector();
        this.capabilityProfile = composition.capabilityProfile();
        this.sceneText = composition.sceneText();
        this.mediaRuntimePort = mediaRuntimePort;
        int inferenceConcurrency = (int) boundedLong(System.getenv(),
                "VISION_INFERENCE_MAX_CONCURRENT", 2L, 1L, 16L);
        int inferenceQueueCapacity = (int) boundedLong(System.getenv(),
                "VISION_INFERENCE_QUEUE_CAPACITY", 16L, 1L, 256L);
        this.inferenceWorkers = new ThreadPoolExecutor(inferenceConcurrency, inferenceConcurrency, 0L,
                TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(inferenceQueueCapacity), runnable -> {
                    Thread thread = new Thread(runnable, "vision-inference-worker");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        bindProviderExecutor(inferenceWorkers);
        if (sceneText != null) {
            bindMediaRuntimeSceneTextSource(sceneText.sourceResolver());
            bindSceneTextService(sceneText.service(), sceneText.workers());
        }
    }

    MediaProcessingRuntimePort mediaRuntimePort() { return mediaRuntimePort; }

    void ownRuntimePort(MediaProcessingRuntimePort runtimePort) {
        if (runtimePort == null) return;
        if (runtimePort != mediaRuntimePort) {
            throw new IllegalArgumentException("owned runtime port must be the composed service port");
        }
        if (ownedRuntimePort != null) throw new IllegalStateException("runtime port ownership already assigned");
        ownedRuntimePort = runtimePort instanceof AutoCloseable closeable ? closeable : null;
    }

    @Override
    protected boolean isProviderReady() {
        if (closed.get()) return false;
        return switch (capabilityProfile) {
            case FULL_VISION -> detector.isInitialized();
            case OCR_ONLY -> sceneText != null && sceneText.service().providerCurrentlyAdmitted();
        };
    }

    @Override
    protected boolean isInferenceProviderAdmitted() {
        return capabilityProfile == VisionCapabilityProfile.FULL_VISION && isProviderReady();
    }

    static Composition compose(Map<String, String> environment) {
        return compose(environment, null);
    }

    static Composition compose(Map<String, String> environment, MediaProcessingRuntimePort mediaRuntimePort) {
        return compose(environment, mediaRuntimePort, ServiceLoader.load(DocumentIntelligenceSceneTextFactory.class));
    }

    static Composition compose(Map<String, String> environment, MediaProcessingRuntimePort mediaRuntimePort,
                               Iterable<DocumentIntelligenceSceneTextFactory> discoveredFactories) {
        Objects.requireNonNull(environment, "environment");
        Objects.requireNonNull(discoveredFactories, "discoveredFactories");
        VisionCapabilityProfile capability = VisionCapabilityProfile.fromEnvironment(environment);
        boolean productionLike = com.ghatana.media.runtime.MediaDeploymentProfiles.productionLike(environment.getOrDefault(
                "MEDIA_RUNTIME_ENVIRONMENT", environment.getOrDefault("MEDIA_PROFILE", "local")));
        if (capability == VisionCapabilityProfile.OCR_ONLY) {
            if (mediaRuntimePort == null) {
                throw new IllegalStateException(
                        "OCR_ONLY requires the canonical Media runtime port for source authority and trusted frame access");
            }
            return new Composition(null, new VideoFrameExtractor(productionLike), null, capability,
                    composeSceneText(environment, mediaRuntimePort, true, discoveredFactories));
        }
        VisionModelProfile profile = VisionModelProfile.fromEnvironment(environment);
        YoloV8Adapter.validateProfileMetadata(profile, profile.modelDirectory());
        VisionProviderAdmission.requireAdmitted(profile);
        double confidence = boundedDouble(environment, "VISION_CONFIDENCE_THRESHOLD", 0.5);
        double nms = boundedDouble(environment, "VISION_NMS_THRESHOLD", 0.4);
        YoloV8Adapter detector = new YoloV8Adapter(profile.modelDirectory(), confidence, nms);
        SceneTextBinding sceneText = null;
        try {
            detector.initialize(profile);
            if (!detector.isInitialized()) {
                throw new VisionModelProfile.VisionProviderUnavailableException(
                        VisionModelProfile.UnavailableReason.NATIVE_INITIALIZATION_FAILED,
                        "Vision detector did not become initialized");
            }
            sceneText = composeSceneText(environment, mediaRuntimePort, false, discoveredFactories);
            return new Composition(detector, new VideoFrameExtractor(productionLike), profile, capability, sceneText);
        } catch (LinkageError | RuntimeException failure) {
            if (sceneText != null) sceneText.close();
            detector.close();
            if (failure instanceof VisionModelProfile.VisionProviderUnavailableException unavailable) {
                throw unavailable;
            }
            throw new VisionModelProfile.VisionProviderUnavailableException(
                    VisionModelProfile.UnavailableReason.NATIVE_INITIALIZATION_FAILED,
                    "Vision detector initialization is unavailable", failure);
        }
    }

    /** Compose only the installed source-free public client; a missing binding never falls back to Media HTTP. */
    private static SceneTextBinding composeSceneText(
            Map<String, String> environment, MediaProcessingRuntimePort mediaRuntimePort, boolean required,
            Iterable<DocumentIntelligenceSceneTextFactory> discoveredFactories) {
        String endpoint = environment.getOrDefault("MEDIA_DOCUMENT_INTELLIGENCE_ENDPOINT", "").trim();
        if (endpoint.isEmpty()) {
            if (!environment.getOrDefault("DI_ENDPOINT", "").isBlank()) {
                throw new IllegalStateException(
                        "DI_ENDPOINT is unsupported; install and configure the source-free Media Document Intelligence client");
            }
            if (required) {
                throw new IllegalStateException(
                        "OCR_ONLY requires MEDIA_DOCUMENT_INTELLIGENCE_ENDPOINT for the supported client binding");
            }
            return null;
        }
        if (mediaRuntimePort == null) {
            throw new IllegalStateException("Document Intelligence requires the canonical Media runtime port");
        }
        List<DocumentIntelligenceSceneTextFactory> factories = new ArrayList<>();
        discoveredFactories.forEach(factories::add);
        if (factories.size() != 1) {
            throw new IllegalStateException(factories.isEmpty()
                    ? "The source-free Document Intelligence client is not installed"
                    : "Exactly one source-free Document Intelligence client factory must be installed");
        }
        var binding = factories.getFirst().compose(environment, mediaRuntimePort, Optional.empty())
                .orElseThrow(() -> new IllegalStateException("Document Intelligence client factory declined composition"));
        int maxConcurrent = (int) boundedLong(environment,
                "MEDIA_DOCUMENT_INTELLIGENCE_MAX_CONCURRENT", 4L, 1L, 64L);
        ExecutorService workers = new ThreadPoolExecutor(maxConcurrent, maxConcurrent, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(maxConcurrent * 8), runnable -> {
                    Thread thread = new Thread(runnable, "vision-scene-text-worker");
                    thread.setDaemon(true);
                    return thread;
                });
        try {
            return new SceneTextBinding(binding.recognitionService(), binding.sourceResolver(), workers);
        } catch (RuntimeException failure) {
            workers.shutdown();
            throw failure;
        }
    }

    @Override public void close() {
        if (closed.compareAndSet(false, true)) {
            cancelProviderDispatch();
            inferenceWorkers.shutdown();
            boolean workersStopped = awaitInferenceWorkers();
            if (!workersStopped) {
                inferenceWorkers.shutdownNow();
                workersStopped = awaitInferenceWorkers();
            }
            try {
                if (detector != null && workersStopped) {
                    detector.close();
                } else if (detector != null) {
                    org.slf4j.LoggerFactory.getLogger(ProductionVisionGrpcService.class)
                            .error("Vision detector remains open because an inference worker did not stop during shutdown");
                    Thread deferredClose = new Thread(() -> {
                        try {
                            inferenceWorkers.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
                            detector.close();
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }, "vision-detector-deferred-close");
                    deferredClose.setDaemon(true);
                    deferredClose.start();
                }
            } finally {
                try {
                    if (sceneText != null) sceneText.close();
                } finally {
                    if (ownedRuntimePort != null) {
                        try { ownedRuntimePort.close(); }
                        catch (Exception closeFailure) {
                            org.slf4j.LoggerFactory.getLogger(ProductionVisionGrpcService.class)
                                    .error("Media runtime port shutdown failed", closeFailure);
                        }
                    }
                }
            }
        }
    }

    private boolean awaitInferenceWorkers() {
        try {
            return inferenceWorkers.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static double boundedDouble(Map<String, String> environment, String key, double fallback) {
        String raw = environment.get(key);
        double value;
        try { value = raw == null || raw.isBlank() ? fallback : Double.parseDouble(raw.trim()); }
        catch (NumberFormatException failure) { throw new IllegalArgumentException(key + " must be numeric", failure); }
        if (!Double.isFinite(value) || value < 0 || value > 1) {
            throw new IllegalArgumentException(key + " must be between 0 and 1");
        }
        return value;
    }

    private static long boundedLong(Map<String, String> environment, String key, long fallback, long min, long max) {
        String raw = environment.get(key);
        long value;
        try { value = raw == null || raw.isBlank() ? fallback : Long.parseLong(raw.trim()); }
        catch (NumberFormatException failure) { throw new IllegalArgumentException(key + " must be an integer", failure); }
        if (value < min || value > max) {
            throw new IllegalArgumentException(key + " must be between " + min + " and " + max);
        }
        return value;
    }

    /** Bounded DI scene-text workers and the trusted runtime source resolver. */
    record SceneTextBinding(SceneTextRecognitionService service, MediaRuntimeSceneTextSource sourceResolver,
                            ExecutorService workers)
            implements AutoCloseable {
        SceneTextBinding {
            Objects.requireNonNull(service, "service");
            Objects.requireNonNull(sourceResolver, "sourceResolver");
            Objects.requireNonNull(workers, "workers");
        }

        @Override public void close() {
            workers.shutdown();
        }
    }

    record Composition(YoloV8Adapter detector, VideoFrameExtractor frameExtractor, VisionModelProfile profile,
                       VisionCapabilityProfile capabilityProfile, SceneTextBinding sceneText) {
        Composition(YoloV8Adapter detector, VideoFrameExtractor frameExtractor, VisionModelProfile profile) {
            this(detector, frameExtractor, profile, VisionCapabilityProfile.FULL_VISION, null);
        }

        Composition {
            Objects.requireNonNull(frameExtractor, "frameExtractor");
            Objects.requireNonNull(capabilityProfile, "capabilityProfile");
            switch (capabilityProfile) {
                case FULL_VISION -> {
                    Objects.requireNonNull(detector, "detector");
                    Objects.requireNonNull(profile, "profile");
                }
                case OCR_ONLY -> Objects.requireNonNull(
                        sceneText, "OCR_ONLY requires a composed DI scene-text binding");
            }
        }
    }
}
