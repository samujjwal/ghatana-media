/**
 * @doc.type adapter
 * @doc.purpose Native Whisper.cpp adapter for STT
 * @doc.layer platform
 * @doc.pattern Adapter
 *
 * <p>This adapter loads the Media JNI bridge over the native whisper.cpp
 * shared library for high-performance local speech recognition.
 *
 * <p>Requires:
 * <ul>
 *   <li>libghatana_whisper_jni.so (Linux) / libghatana_whisper_jni.dylib (macOS) / ghatana_whisper_jni.dll (Windows)</li>
 *   <li>the compatible whisper.cpp shared library and its runtime dependencies</li>
 *   <li>Native model files in GGML format (.bin)</li>
 * </ul>
 */
package com.ghatana.media.stt.engine.native_whisper;

import com.ghatana.media.AudioVideoLibrary;
import com.ghatana.media.common.*;
import com.ghatana.media.config.SttConfig;
import com.ghatana.media.stt.api.*;
import io.activej.promise.Promise;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Native Whisper.cpp adapter implementing SttEngine.
 *
 * <p>Provides high-performance speech recognition using the native whisper.cpp
 * library via JNI. Supports multiple model sizes and hardware acceleration.
 */
public final class WhisperCppAdapter implements SttEngine {

    private static final Logger LOG = Logger.getLogger(WhisperCppAdapter.class.getName());

    // Native library name
    // Keep the JNI bridge distinct from upstream libwhisper, which has the same
    // historical basename but does not export this adapter's native methods.
    private static final String LIBRARY_NAME = "ghatana_whisper_jni";

    // Model parameters
    private static final int SAMPLE_RATE = 16000;
    private static final int N_SAMPLES = 30 * SAMPLE_RATE; // 30 seconds max

    private final SttConfig config;
    private final WhisperNativeModel model;
    private final Semaphore concurrencyLimiter;
    private final ExecutorService executor;
    private final AtomicLong requestCount = new AtomicLong(0);
    private final AtomicLong errorCount = new AtomicLong(0);
    private final AtomicReference<EngineStatus.State> state;

    /**
     * Load the native whisper library.
     */
    static {
        try {
            // Try to load from system library path first
            System.loadLibrary(LIBRARY_NAME);
            LOG.info("Loaded native whisper library from system path");
        } catch (UnsatisfiedLinkError e) {
            // Fall back to loading from bundled resources or specified path
            loadNativeLibraryFromPath();
        }
    }

    /**
     * Attempt to load native library from a custom path.
     */
    private static void loadNativeLibraryFromPath() {
        String[] possiblePaths = {
            "native/libghatana_whisper_jni.so",
            "native/libghatana_whisper_jni.dylib",
            "native/ghatana_whisper_jni.dll",
            System.getProperty("user.dir") + "/libghatana_whisper_jni.so",
            System.getProperty("user.dir") + "/libghatana_whisper_jni.dylib"
        };

        for (String path : possiblePaths) {
            File libFile = new File(path);
            if (libFile.exists()) {
                try {
                    System.load(libFile.getAbsolutePath());
                    LOG.info("Loaded native whisper library from: " + path);
                    return;
                } catch (UnsatisfiedLinkError e) {
                    LOG.warning("Failed to load from " + path + ": " + e.getMessage());
                }
            }
        }

        throw new UnsatisfiedLinkError(
            "Could not load the Media whisper.cpp JNI bridge. " +
            "Please ensure libghatana_whisper_jni.so/dylib/dll is available in the library path."
        );
    }

    public WhisperCppAdapter(SttConfig config, AudioVideoLibrary.LibraryState libraryState) throws ModelLoadingError {
        this.config = config;
        this.state = new AtomicReference<>(EngineStatus.State.INITIALIZING);
        this.concurrencyLimiter = new Semaphore(config.maxConcurrentRequests());
        this.executor = Executors.newVirtualThreadPerTaskExecutor();

        try {
            LOG.info("Loading Whisper model from: " + config.modelPath());

            // Load the GGML model file
            String modelPath = config.modelPath().toString();
            long modelPtr = whisper_init_from_file(modelPath);

            if (modelPtr == 0) {
                throw new ModelLoadingError("Failed to initialize Whisper model: " + modelPath);
            }
            this.model = new WhisperNativeModel(modelPtr, WhisperCppAdapter::whisper_free);

            LOG.info("Whisper model loaded successfully");
            state.set(EngineStatus.State.READY);

        } catch (Exception e) {
            state.set(EngineStatus.State.ERROR);
            throw new ModelLoadingError("Failed to load Whisper model", e);
        }
    }

    @Override
    public TranscriptionResult transcribe(AudioData audio, TranscriptionOptions options) {
        try (WhisperNativeModel.Use modelUse = model.acquire()) {
            ensureReady();
            validateAudio(audio);

            long startTime = System.currentTimeMillis();
            requestCount.incrementAndGet();

            try {
                concurrencyLimiter.acquire();
                try {
                    // Convert audio to float samples
                    float[] samples = bytesToFloats(audio.data(), audio.bitsPerSample());

                    // Resample if needed
                    if (audio.sampleRate() != SAMPLE_RATE) {
                        samples = resample(samples, audio.sampleRate(), SAMPLE_RATE);
                    }

                    // Truncate/pad to max length
                    if (samples.length > N_SAMPLES) {
                        samples = Arrays.copyOf(samples, N_SAMPLES);
                    }

                    // Run native inference
                    String text = whisper_full(modelUse.pointer(), samples, options.language().toLanguageTag());

                    long latency = System.currentTimeMillis() - startTime;

                    List<WordTiming> words = options.enableTimestamps()
                        ? extractWordTimings(modelUse.pointer())
                        : List.of();

                    return TranscriptionResult.withoutConfidence(
                        text,
                        words,
                        List.of(),
                        java.time.Duration.ofMillis(latency),
                        options.language().toLanguageTag(),
                        config.modelId()
                    );

                } finally {
                    concurrencyLimiter.release();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                errorCount.incrementAndGet();
                throw new InferenceError("Transcription interrupted", e, true);
            } catch (Exception e) {
                errorCount.incrementAndGet();
                throw new InferenceError("Transcription failed", e, false);
            }
        }
    }

    @Override
    public Promise<TranscriptionResult> transcribeAsync(AudioData audio, TranscriptionOptions options) {
        return Promise.ofBlocking(executor, () -> transcribe(audio, options));
    }

    @Override
    public StreamingSession createStreamingSession() {
        return createStreamingSession(null);
    }

    @Override
    public StreamingSession createStreamingSession(UserProfile profile) {
        ensureReady();
        return new WhisperStreamingSession(profile, config, this);
    }

    @Override
    public UserProfile createProfile(String profileId, java.util.List<com.ghatana.media.common.AudioData> enrollmentAudio) {
        return new UserProfile(profileId, "User " + profileId, Locale.getDefault(), List.of(), new byte[0]);
    }

    @Override
    public Optional<UserProfile> loadProfile(String profileId) {
        return Optional.of(createProfile(profileId, List.of()));
    }

    @Override
    public void saveProfile(UserProfile profile) {
        // Persist to storage
    }

    @Override
    public boolean deleteProfile(String profileId) {
        return true;
    }

    @Override
    public List<String> listProfiles() {
        return List.of();
    }

    @Override
    public List<ModelInfo> getAvailableModels() {
        return List.of(
            new ModelInfo("whisper-tiny", "Whisper Tiny", "1.0", new Locale[]{Locale.ENGLISH}, 39000000L, false),
            new ModelInfo("whisper-base", "Whisper Base", "1.0", new Locale[]{Locale.ENGLISH}, 74000000L, true),
            new ModelInfo("whisper-small", "Whisper Small", "1.0", new Locale[]{Locale.ENGLISH}, 244000000L, true),
            new ModelInfo("whisper-medium", "Whisper Medium", "1.0", new Locale[]{Locale.ENGLISH}, 769000000L, true),
            new ModelInfo("whisper-large", "Whisper Large", "1.0", new Locale[]{Locale.ENGLISH}, 1550000000L, true)
        );
    }

    @Override
    public void loadModel(String modelId) {
        ConfiguredModelId.require(modelId, config.modelId());
    }

    @Override
    public ModelInfo getActiveModel() {
        return new ModelInfo(config.modelId(), config.modelId(), "1.0", new Locale[]{Locale.ENGLISH}, 0L, false);
    }

    @Override
    public void warmup() {
        try (WhisperNativeModel.Use modelUse = model.acquire()) {
            ensureReady();
            LOG.info("Warming up Whisper engine...");
            try {
                float[] dummy = new float[SAMPLE_RATE]; // 1 second
                whisper_full(modelUse.pointer(), dummy, "en");
                LOG.info("Warmup complete");
            } catch (Exception e) {
                LOG.warning("Warmup failed: " + e.getMessage());
            }
        }
    }

    @Override
    public void close() {
        LOG.info("Closing Whisper.cpp adapter...");
        try {
            model.close(() -> state.set(EngineStatus.State.CLOSED));
        } finally {
            executor.shutdown();
        }
    }

    @Override
    public EngineStatus getStatus() {
        return new EngineStatus(state.get(), config.modelId(), "0.0.1", 0L, null);
    }

    @Override
    public EngineMetrics getMetrics() {
        long requests = requestCount.get();
        long errors = errorCount.get();

        return new EngineMetrics(requests, errors, 100.0, 0, 0L);
    }

    // ====================================================================================
    // Private Implementation
    // ====================================================================================

    private void ensureReady() {
        if (state.get() != EngineStatus.State.READY) {
            throw new IllegalStateException("Whisper engine not ready. State: " + state.get());
        }
    }

    private void validateAudio(AudioData audio) {
        if (audio == null) {
            throw new ValidationError("Audio data cannot be null");
        }
        if (audio.sampleRate() <= 0) {
            throw new ValidationError("Invalid sample rate: " + audio.sampleRate());
        }
    }

    private float[] bytesToFloats(byte[] data, int bitsPerSample) {
        return AudioConverter.pcmToFloatSamples(data, bitsPerSample);
    }

    private float[] resample(float[] samples, int fromRate, int toRate) {
        if (fromRate == toRate) return samples;

        double ratio = (double) toRate / fromRate;
        int newLength = (int) (samples.length * ratio);
        float[] resampled = new float[newLength];

        for (int i = 0; i < newLength; i++) {
            double srcIdx = i / ratio;
            int idx = (int) srcIdx;
            double frac = srcIdx - idx;

            if (idx + 1 < samples.length) {
                resampled[i] = (float) (samples[idx] * (1 - frac) + samples[idx + 1] * frac);
            } else {
                resampled[i] = samples[idx];
            }
        }

        return resampled;
    }

    private List<WordTiming> extractWordTimings(long modelPtr) {
        // Would call native method to get word-level timestamps
        // Fallback implementation
        return List.of();
    }

    // ====================================================================================
    // Native Methods
    // ====================================================================================

    /**
     * Initialize whisper context from model file.
     */
    private static native long whisper_init_from_file(String path);

    /**
     * Free whisper context.
     */
    private static native void whisper_free(long ctx);

    /**
     * Run full transcription.
     */
    private static native String whisper_full(long ctx, float[] samples, String language);

    // ====================================================================================
    // Streaming Session
    // ====================================================================================

    private static class WhisperStreamingSession implements StreamingSession {
        private final UserProfile profile;
        private final SttConfig config;
        private final WhisperCppAdapter adapter;
        private final AtomicReference<Consumer<StreamingTranscription>> transcriptionCallback = new AtomicReference<>();
        private final AtomicReference<java.util.function.Consumer<ProcessingError>> errorCallback = new AtomicReference<>();
        private final AtomicBoolean active = new AtomicBoolean(true);
        private final List<AudioChunk> buffer = new ArrayList<>();

        WhisperStreamingSession(UserProfile profile, SttConfig config, WhisperCppAdapter adapter) {
            this.profile = profile;
            this.config = config;
            this.adapter = adapter;
        }

        @Override
        public synchronized void feedAudio(AudioChunk chunk) {
            if (!active.get()) {
                throw new IllegalStateException("Session not active");
            }

            buffer.add(chunk);

            // Process when buffer is full or last chunk
            if (chunk.isLast() || buffer.size() >= 30) {
                processBuffer();
            }
        }

        @Override
        public synchronized void onTranscription(Consumer<StreamingTranscription> callback) {
            if (active.get()) transcriptionCallback.set(callback);
        }

        @Override
        public synchronized void onError(java.util.function.Consumer<com.ghatana.media.common.ProcessingError> callback) {
            if (active.get()) errorCallback.set(callback);
        }

        @Override
        public synchronized void endStream() {
            active.set(false);
            processBuffer();
        }

        @Override
        public boolean isActive() {
            return active.get();
        }

        @Override
        public synchronized void close() {
            active.set(false);
            // Abandoned sessions must not keep buffered audio or callbacks alive.
            buffer.clear();
            transcriptionCallback.set(null);
            errorCallback.set(null);
        }

        private synchronized void processBuffer() {
            if (buffer.isEmpty()) return;

            // Combine chunks
            int totalLen = buffer.stream().mapToInt(c -> c.data().length).sum();
            byte[] combined = new byte[totalLen];
            int offset = 0;
            for (AudioChunk chunk : buffer) {
                System.arraycopy(chunk.data(), 0, combined, offset, chunk.data().length);
                offset += chunk.data().length;
            }
            buffer.clear();

            AudioData audio = AudioData.builder()
                .data(combined)
                .sampleRate(SAMPLE_RATE)
                .channels(1)
                .bitsPerSample(16)
                .build();

            try {
                TranscriptionResult result = adapter.transcribe(audio, TranscriptionOptions.defaults());

                var cb = transcriptionCallback.get();
                if (cb != null) {
                    cb.accept(new StreamingTranscription(result.getText(), !active.get(), result.confidence(),
                            result.words(), result.confidenceAvailability()));
                }
            } catch (Exception e) {
                var cb = errorCallback.get();
                if (cb != null) {
                    cb.accept(new InferenceError("Streaming failed", e, true));
                }
            }
        }
    }
}
