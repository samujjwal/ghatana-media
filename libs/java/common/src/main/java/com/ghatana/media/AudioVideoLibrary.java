package com.ghatana.media;

import com.ghatana.media.common.EngineStatus;
import com.ghatana.media.common.ModelLoadingError;
import com.ghatana.media.capability.MediaCapabilityInventory;
import com.ghatana.media.config.SttConfig;
import com.ghatana.media.config.TtsConfig;
import com.ghatana.media.config.VisionConfig;
import com.ghatana.media.stt.api.StreamingSession;
import com.ghatana.media.stt.api.SttEngine;
import com.ghatana.media.stt.api.SttEngineFactory;
import com.ghatana.media.tts.api.TtsEngine;
import com.ghatana.media.tts.api.TtsEngineFactory;
import com.ghatana.media.vision.api.VisionEngine;
import com.ghatana.media.vision.api.VisionEngineFactory;
import io.activej.promise.Promise;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Objects;
import java.util.EnumMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

/**
 * Unified embeddable Audio/Video library for STT, TTS, and Vision engines.
 *
 * <p>The library owns every cached engine. Getter methods return borrowed non-closing interface
 * views so HTTP/gRPC request handlers and try-with-resources callers cannot close the shared engine
 * after one request. Closing the library closes each underlying engine exactly once in reverse order.
 *
 * <pre>{@code
 * try (AudioVideoLibrary library = AudioVideoLibrary.builder()
 *         .withTtsConfig(ttsConfig)
 *         .build()) {
 *     TtsEngine tts = library.getTtsEngine();
 *     AudioData audio = tts.synthesize("Hello");
 * }
 * }</pre>
 *
 * @doc.type library-root
 * @doc.purpose Lifecycle-owning unified Audio/Video processing facade
 * @doc.layer platform
 * @doc.pattern Facade
 */
public final class AudioVideoLibrary implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(AudioVideoLibrary.class.getName());

    private final LibraryConfig config;
    private final LibraryState state = new LibraryState();
    private final AtomicBoolean closed = new AtomicBoolean();

    private volatile SttEngine ownedSttEngine;
    private volatile TtsEngine ownedTtsEngine;
    private volatile VisionEngine ownedVisionEngine;

    private volatile SttEngine borrowedSttEngine;
    private volatile TtsEngine borrowedTtsEngine;
    private volatile VisionEngine borrowedVisionEngine;

    private boolean sttUnloaded;
    private boolean retirementFailed;
    private int sttUses;
    private int openSttSessions;

    /** Live library-owned stream leases, excluding unary requests and queued work. */
    public synchronized int openSttSessions() {
        return openSttSessions;
    }

    private synchronized void releaseSttSession() {
        openSttSessions--;
        releaseSttUse();
    }

    private AudioVideoLibrary(LibraryConfig config) {
        this.config = Objects.requireNonNull(config, "config");
        LOG.info("AudioVideoLibrary initialized");
    }

    public static Builder builder() {
        return new Builder();
    }

    public enum SttUnloadResult { UNLOADED, NOT_LOADED, BUSY }

    public synchronized SttEngine getSttEngine() {
        ensureNotClosed();
        if (config.sttConfig() == null) {
            throw new IllegalStateException("STT not configured. Use builder.withSttConfig()");
        }
        if (sttUnloaded) throw new ModelLoadingError("STT requires an explicit model load");
        if (borrowedSttEngine == null) {
            ownedSttEngine = SttEngineFactory.create(config.sttConfig(), state);
            borrowedSttEngine = borrowedView(SttEngine.class, ownedSttEngine);
        }
        return borrowedSttEngine;
    }

    public synchronized boolean isSttModelUnloaded() {
        return sttUnloaded;
    }

    /** Retire the configured generation without lazy initialization or closing borrowed handles. */
    public synchronized SttUnloadResult unloadSttModel(String modelId) {
        ensureNotClosed();
        if (retirementFailed) throw new IllegalStateException("STT retirement failed");
        if (ownedSttEngine == null || !config.sttConfig().modelId().equals(modelId)) {
            return SttUnloadResult.NOT_LOADED;
        }
        if (sttUses != 0) return SttUnloadResult.BUSY;
        if (!modelId.equals(ownedSttEngine.getActiveModel().modelId())) return SttUnloadResult.NOT_LOADED;
        sttUnloaded = true;
        borrowedSttEngine = null;
        retirementFailed = true;
        SttEngine retired = ownedSttEngine;
        ownedSttEngine = null;
        retired.close();
        retirementFailed = false;
        return SttUnloadResult.UNLOADED;
    }

    /** Only an explicit load may replace a retired generation. Never publish a failed replacement. */
    public synchronized SttEngine reloadSttModel(String modelId) {
        ensureNotClosed();
        if (!sttUnloaded || retirementFailed || !config.sttConfig().modelId().equals(modelId)) {
            throw new ModelLoadingError("STT model cannot be reloaded");
        }
        SttEngine candidate = SttEngineFactory.create(config.sttConfig(), state);
        try {
            candidate.loadModel(modelId);
            if (!modelId.equals(candidate.getActiveModel().modelId())) {
                throw new ModelLoadingError("STT model identity mismatch");
            }
            borrowedSttEngine = borrowedView(SttEngine.class, candidate);
            ownedSttEngine = candidate;
            sttUnloaded = false;
            return borrowedSttEngine;
        } catch (RuntimeException | Error failure) {
            retirementFailed = true;
            candidate.close();
            retirementFailed = false;
            throw failure;
        }
    }

    public TtsEngine getTtsEngine() {
        ensureNotClosed();
        if (config.ttsConfig() == null) {
            throw new IllegalStateException("TTS not configured. Use builder.withTtsConfig()");
        }
        synchronized (this) {
            ensureNotClosed();
            if (borrowedTtsEngine == null) {
                ownedTtsEngine = TtsEngineFactory.create(config.ttsConfig(), state);
                borrowedTtsEngine = borrowedView(TtsEngine.class, ownedTtsEngine);
            }
        }
        return borrowedTtsEngine;
    }

    public VisionEngine getVisionEngine() {
        ensureNotClosed();
        if (config.visionConfig() == null) {
            throw new IllegalStateException("Vision not configured. Use builder.withVisionConfig()");
        }
        synchronized (this) {
            ensureNotClosed();
            if (borrowedVisionEngine == null) {
                ownedVisionEngine = VisionEngineFactory.create(config.visionConfig(), state);
                borrowedVisionEngine = borrowedView(VisionEngine.class, ownedVisionEngine);
            }
        }
        return borrowedVisionEngine;
    }

    public boolean isSttEnabled() {
        return config.sttConfig() != null;
    }

    public boolean isTtsEnabled() {
        return config.ttsConfig() != null;
    }

    public boolean isVisionEnabled() {
        return config.visionConfig() != null;
    }

    /**
     * Returns the conservative capability inventory for this composed library graph. Engine
     * health is diagnostic only; this legacy facade has no operation/profile admission evidence,
     * so an initialized and healthy engine is not enough to advertise runtime availability.
     */
    public MediaCapabilityInventory capabilityInventory() {
        EnumMap<MediaCapabilityInventory.Capability, MediaCapabilityInventory.Status> values =
                new EnumMap<>(MediaCapabilityInventory.Capability.class);
        values.put(MediaCapabilityInventory.Capability.STT,
                MediaCapabilityInventory.Status.PROVIDER_OPTIONAL);
        values.put(MediaCapabilityInventory.Capability.TTS,
                MediaCapabilityInventory.Status.PROVIDER_OPTIONAL);
        values.put(MediaCapabilityInventory.Capability.OBJECT_DETECTION,
                MediaCapabilityInventory.Status.PROVIDER_OPTIONAL);
        values.put(MediaCapabilityInventory.Capability.CLASSIFICATION,
                MediaCapabilityInventory.Status.PROVIDER_OPTIONAL);
        values.put(MediaCapabilityInventory.Capability.CAPTION,
                MediaCapabilityInventory.Status.NOT_IMPLEMENTED);
        values.put(MediaCapabilityInventory.Capability.SEGMENTATION,
                MediaCapabilityInventory.Status.NOT_IMPLEMENTED);
        values.put(MediaCapabilityInventory.Capability.TRACKING,
                MediaCapabilityInventory.Status.NOT_IMPLEMENTED);
        values.put(MediaCapabilityInventory.Capability.AUDIO,
                MediaCapabilityInventory.Status.LIBRARY_ONLY);
        values.put(MediaCapabilityInventory.Capability.VIDEO,
                MediaCapabilityInventory.Status.LIBRARY_ONLY);
        values.put(MediaCapabilityInventory.Capability.TRANSCODING,
                MediaCapabilityInventory.Status.LIBRARY_ONLY);
        values.put(MediaCapabilityInventory.Capability.MULTIMODAL,
                MediaCapabilityInventory.Status.PROVIDER_OPTIONAL);
        return new MediaCapabilityInventory(values);
    }

    public synchronized LibraryStatus getStatus() {
        return new LibraryStatus(
                state.isHealthy(),
                ownedSttEngine == null ? null : ownedSttEngine.getStatus(),
                ownedTtsEngine == null ? null : ownedTtsEngine.getStatus(),
                ownedVisionEngine == null ? null : ownedVisionEngine.getStatus(),
                state.getMetrics());
    }

    public Promise<LibraryStatus> initializeAsync() {
        ensureNotClosed();
        if (isSttEnabled()) getSttEngine().warmup();
        if (isTtsEnabled()) getTtsEngine().warmup();
        if (isVisionEnabled()) getVisionEngine().warmup();
        return Promise.of(getStatus());
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        synchronized (this) {
            LOG.info("Shutting down AudioVideoLibrary");
            closeOwned(ownedVisionEngine, "VisionEngine");
            closeOwned(ownedTtsEngine, "TtsEngine");
            closeOwned(ownedSttEngine, "SttEngine");
            borrowedVisionEngine = null;
            borrowedTtsEngine = null;
            borrowedSttEngine = null;
            state.shutdown();
        }
    }

    private static void closeOwned(AutoCloseable resource, String name) {
        if (resource == null) return;
        try {
            resource.close();
        } catch (Exception exception) {
            LOG.warning("Error closing " + name + ": " + exception.getMessage());
        }
    }

    private void ensureNotClosed() {
        if (closed.get()) {
            throw new IllegalStateException("AudioVideoLibrary has been closed");
        }
    }

    @SuppressWarnings("unchecked")
    private <T> T borrowedView(Class<T> contract, T ownedDelegate) {
        return (T) Proxy.newProxyInstance(
                contract.getClassLoader(),
                new Class<?>[] {contract},
                (proxy, method, args) -> {
                    if (method.getName().equals("close") && method.getParameterCount() == 0) {
                        return null;
                    }
                    boolean stt = contract == SttEngine.class;
                    if (stt) {
                        synchronized (this) {
                            ensureNotClosed();
                            if (borrowedSttEngine != proxy) throw new IllegalStateException("Retired STT engine");
                            sttUses++;
                        }
                    }
                    boolean transferred = false;
                    try {
                        Object result = method.invoke(ownedDelegate, args);
                        if (stt && result instanceof Promise<?> promise) {
                            promise.whenComplete((value, error) -> releaseSttUse());
                            transferred = true;
                        } else if (stt && result instanceof StreamingSession session) {
                            result = leasedSession(session);
                            synchronized (this) { openSttSessions++; }
                            transferred = true;
                        }
                        return result;
                    } catch (InvocationTargetException exception) {
                        throw exception.getCause();
                    } finally {
                        if (stt && !transferred) releaseSttUse();
                    }
                });
    }

    private synchronized void releaseSttUse() {
        sttUses--;
    }

    private StreamingSession leasedSession(StreamingSession session) {
        return (StreamingSession) Proxy.newProxyInstance(StreamingSession.class.getClassLoader(),
                new Class<?>[] {StreamingSession.class}, new InvocationHandler() {
                    private boolean ended;
                    private int calls;

                    @Override
                    public synchronized Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        if (method.getName().equals("close")) {
                            if (!ended) {
                                ended = true;
                                try {
                                    session.close();
                                } finally {
                                    // A callback can close its own session reentrantly.
                                    if (calls == 0) releaseSttSession();
                                }
                            }
                            return null;
                        }
                        if (ended) {
                            if (method.getName().equals("isActive")) return false;
                            throw new IllegalStateException("Closed STT session");
                        }
                        calls++;
                        try {
                            return method.invoke(session, args);
                        } catch (InvocationTargetException exception) {
                            throw exception.getCause();
                        } finally {
                            if (--calls == 0 && ended) releaseSttSession();
                        }
                    }
                });
    }

    /** Builder for one library-owned engine graph. */
    public static final class Builder {
        private SttConfig sttConfig;
        private TtsConfig ttsConfig;
        private VisionConfig visionConfig;
        private boolean enableMetrics = true;
        private boolean enableTracing;

        private Builder() {}

        public Builder withSttConfig(SttConfig config) {
            this.sttConfig = Objects.requireNonNull(config, "config");
            return this;
        }

        public Builder withTtsConfig(TtsConfig config) {
            this.ttsConfig = Objects.requireNonNull(config, "config");
            return this;
        }

        public Builder withVisionConfig(VisionConfig config) {
            this.visionConfig = Objects.requireNonNull(config, "config");
            return this;
        }

        public Builder withMetrics(boolean enable) {
            this.enableMetrics = enable;
            return this;
        }

        public Builder withTracing(boolean enable) {
            this.enableTracing = enable;
            return this;
        }

        public AudioVideoLibrary build() {
            if (sttConfig == null && ttsConfig == null && visionConfig == null) {
                throw new IllegalStateException(
                        "At least one engine must be configured. Use withSttConfig(), "
                                + "withTtsConfig(), or withVisionConfig()");
            }
            return new AudioVideoLibrary(new LibraryConfig(
                    sttConfig,
                    ttsConfig,
                    visionConfig,
                    enableMetrics,
                    enableTracing));
        }
    }

    private record LibraryConfig(
            SttConfig sttConfig,
            TtsConfig ttsConfig,
            VisionConfig visionConfig,
            boolean enableMetrics,
            boolean enableTracing) {}

    /** Shared health/cache state for the owned engine graph. */
    public static final class LibraryState {
        private final ConcurrentHashMap<String, Object> sharedCache = new ConcurrentHashMap<>();
        private final AtomicBoolean healthy = new AtomicBoolean(true);
        private final AtomicReference<String> healthIssue = new AtomicReference<>();

        public void markUnhealthy(String reason) {
            healthy.set(false);
            healthIssue.set(reason == null ? "unspecified" : reason);
        }

        public boolean isHealthy() {
            return healthy.get();
        }

        public String healthIssue() {
            return healthIssue.get();
        }

        public LibraryMetrics getMetrics() {
            return new LibraryMetrics(
                    sharedCache.size(),
                    Runtime.getRuntime().freeMemory());
        }

        public void shutdown() {
            sharedCache.clear();
            healthIssue.set("closed");
            healthy.set(false);
        }
    }

    public record LibraryStatus(
            boolean healthy,
            EngineStatus sttStatus,
            EngineStatus ttsStatus,
            EngineStatus visionStatus,
            LibraryMetrics metrics) {}

    public record LibraryMetrics(int cacheEntries, long freeMemory) {}
}
