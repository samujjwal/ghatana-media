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
 *   <li>the pinned Linux x86_64 libghatana_whisper_jni.so build</li>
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
import java.time.Duration;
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
    private static final int SAMPLE_RATE = WhisperPcmPreprocessor.TARGET_SAMPLE_RATE;
    private static final int N_SAMPLES = WhisperPcmPreprocessor.MAX_DURATION_SECONDS * SAMPLE_RATE;
    private static final Duration DEFAULT_TRANSCRIPTION_TIMEOUT = Duration.ofSeconds(30);
    private static final ScheduledExecutorService TIMEOUT_EXECUTOR = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "whisper-native-timeouts");
        thread.setDaemon(true);
        return thread;
    });

    private final SttConfig config;
    private final WhisperNativeModel model;
    private final Semaphore concurrencyLimiter;
    private final ExecutorService executor;
    private final Set<NativeCancellation> activeCancellations = ConcurrentHashMap.newKeySet();
    private final Object cancellationLock = new Object();
    private boolean closing;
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
        if (options == null) throw new ValidationError("Transcription options cannot be null");
        Duration timeout = options.timeout() == null ? DEFAULT_TRANSCRIPTION_TIMEOUT : options.timeout();
        long timeoutNanos = timeoutNanos(timeout);
        long startNanos = System.nanoTime();
        long startTime = System.currentTimeMillis();
        NativeCancellation cancellation = registerCancellation();
        ScheduledFuture<?> timeoutTask = null;
        ScheduledFuture<?> interruptMonitor = null;
        boolean permitAcquired = false;
        try {
            if (timeoutNanos != Long.MAX_VALUE) {
                timeoutTask = TIMEOUT_EXECUTOR.schedule(
                        cancellation::timeout, timeoutNanos, TimeUnit.NANOSECONDS);
            }
            Thread invocationThread = Thread.currentThread();
            interruptMonitor = TIMEOUT_EXECUTOR.scheduleWithFixedDelay(() -> {
                if (invocationThread.isInterrupted()) cancellation.interrupt();
            }, 10L, 10L, TimeUnit.MILLISECONDS);
            Runnable checkpoint = () -> checkDeadline(cancellation, startNanos, timeoutNanos);
            try {
                acquireCapacity(cancellation, startNanos, timeoutNanos);
                permitAcquired = true;
                requestCount.incrementAndGet();
                checkpoint.run();
                try (WhisperNativeModel.Use modelUse = model.acquire()) {
                    ensureReady();
                    checkpoint.run();
                    float[] samples = WhisperPcmPreprocessor.prepare(audio, checkpoint);
                    checkpoint.run();
                    WhisperNativeResult nativeResult = whisper_full(
                            modelUse.pointer(), samples, WhisperLanguage.code(options.language()),
                            cancellation.handle(), options.enableTimestamps());
                    checkpoint.run();
                    List<WordTiming> words = options.enableTimestamps()
                            ? WhisperTimestampMapper.toWords(nativeResult) : List.of();
                    checkpoint.run();
                    if (options.enableTimestamps() && !nativeResult.text.isBlank() && words.isEmpty()) {
                        throw new InferenceError("Native Whisper did not return usable word timestamps", null, false);
                    }
                    long latency = System.currentTimeMillis() - startTime;
                    TranscriptionResult result = TranscriptionResult.withoutConfidence(
                            nativeResult.text, words, List.of(), Duration.ofMillis(latency),
                            nativeResult.language, config.modelId());
                    checkpoint.run();
                    int outcome = cancellation.finish();
                    if ((outcome & NativeCancellation.TIMED_OUT) != 0) {
                        throw new InferenceError("Transcription timed out", null, true);
                    }
                    if ((outcome & NativeCancellation.INTERRUPTED) != 0) {
                        Thread.currentThread().interrupt();
                        throw new InferenceError("Transcription interrupted", null, true);
                    }
                    if ((outcome & NativeCancellation.CANCELLED) != 0) {
                        throw new InferenceError("Native transcription was cancelled", null, true);
                    }
                    return result;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancellation.interrupt();
                errorCount.incrementAndGet();
                throw new InferenceError("Transcription interrupted", e, true);
            } catch (Exception e) {
                checkExpired(cancellation, startNanos, timeoutNanos);
                int outcome = cancellation.finish();
                errorCount.incrementAndGet();
                if ((outcome & NativeCancellation.TIMED_OUT) != 0) {
                    throw new InferenceError("Transcription timed out", e, true);
                }
                if ((outcome & NativeCancellation.INTERRUPTED) != 0) {
                    Thread.currentThread().interrupt();
                    throw new InferenceError("Transcription interrupted", e, true);
                }
                if ((outcome & NativeCancellation.CANCELLED) != 0) {
                    throw new InferenceError("Native transcription was cancelled", e, true);
                }
                if (e instanceof InferenceError inferenceError) throw inferenceError;
                throw new InferenceError("Transcription failed", e, false);
            }
        } finally {
            if (timeoutTask != null) timeoutTask.cancel(false);
            if (interruptMonitor != null) interruptMonitor.cancel(false);
            if (permitAcquired) concurrencyLimiter.release();
            activeCancellations.remove(cancellation);
            cancellation.finish();
            cancellation.close();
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
        throw new UnsupportedOperationException("Native Whisper does not support speaker profile creation");
    }

    @Override
    public Optional<UserProfile> loadProfile(String profileId) {
        return Optional.empty();
    }

    @Override
    public void saveProfile(UserProfile profile) {
        throw new UnsupportedOperationException("Native Whisper does not support speaker profile persistence");
    }

    @Override
    public boolean deleteProfile(String profileId) {
        return false;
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
            try (NativeCancellation cancellation = new NativeCancellation()) {
                float[] dummy = new float[SAMPLE_RATE]; // 1 second
                whisper_full(modelUse.pointer(), dummy, "en", cancellation.handle(), false);
                LOG.info("Warmup complete");
            } catch (Exception e) {
                LOG.warning("Warmup failed: " + e.getMessage());
            }
        }
    }

    @Override
    public void close() {
        LOG.info("Closing Whisper.cpp adapter...");
        synchronized (cancellationLock) {
            closing = true;
            activeCancellations.forEach(NativeCancellation::cancel);
        }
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

    private static long timeoutNanos(Duration timeout) {
        try {
            return Math.max(1L, timeout.toNanos());
        } catch (ArithmeticException tooLarge) {
            return Long.MAX_VALUE;
        }
    }

    private void acquireCapacity(NativeCancellation cancellation, long startNanos, long timeoutNanos)
            throws InterruptedException {
        while (true) {
            checkDeadline(cancellation, startNanos, timeoutNanos);
            long remainingNanos = remainingNanos(startNanos, timeoutNanos);
            if (remainingNanos <= 0L) {
                cancellation.timeout();
                cancellation.check();
            }
            long waitNanos = Math.min(remainingNanos, TimeUnit.MILLISECONDS.toNanos(10));
            if (concurrencyLimiter.tryAcquire(waitNanos, TimeUnit.NANOSECONDS)) return;
        }
    }

    private static void checkDeadline(NativeCancellation cancellation, long startNanos, long timeoutNanos) {
        checkExpired(cancellation, startNanos, timeoutNanos);
        cancellation.check();
    }

    private static void checkExpired(NativeCancellation cancellation, long startNanos, long timeoutNanos) {
        if (timeoutNanos != Long.MAX_VALUE && remainingNanos(startNanos, timeoutNanos) <= 0L) {
            cancellation.timeout();
        }
    }

    private static long remainingNanos(long startNanos, long timeoutNanos) {
        if (timeoutNanos == Long.MAX_VALUE) return Long.MAX_VALUE;
        long elapsedNanos = System.nanoTime() - startNanos;
        return elapsedNanos <= 0L ? timeoutNanos : Math.max(0L, timeoutNanos - elapsedNanos);
    }

    private NativeCancellation registerCancellation() {
        synchronized (cancellationLock) {
            if (closing) throw new IllegalStateException("Whisper engine is closing");
            NativeCancellation cancellation = new NativeCancellation();
            activeCancellations.add(cancellation);
            return cancellation;
        }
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
    private static native WhisperNativeResult whisper_full(
            long ctx, float[] samples, String language, long cancellationHandle, boolean tokenTimestamps);

    private static native long whisper_new_cancellation();

    private static native void whisper_cancel(long cancellationHandle);

    private static native void whisper_free_cancellation(long cancellationHandle);

    private final class NativeCancellation implements AutoCloseable {
        private static final int TIMED_OUT = 1;
        private static final int CANCELLED = 1 << 1;
        private static final int INTERRUPTED = 1 << 2;

        private long handle = whisper_new_cancellation();
        private boolean finished;
        private boolean cancelled;
        private boolean timedOut;
        private boolean interrupted;

        synchronized long handle() {
            if (handle == 0) throw new IllegalStateException("Native Whisper cancellation token is closed");
            return handle;
        }

        synchronized void timeout() {
            if (finished || handle == 0) return;
            timedOut = true;
            whisper_cancel(handle);
        }

        synchronized void cancel() {
            if (finished || handle == 0) return;
            cancelled = true;
            whisper_cancel(handle);
        }

        synchronized void interrupt() {
            if (finished || handle == 0) return;
            interrupted = true;
            cancelled = true;
            whisper_cancel(handle);
        }

        synchronized void check() {
            if (Thread.currentThread().isInterrupted()) interrupt();
            if (timedOut || cancelled || interrupted) {
                throw new CancellationException("Native transcription is no longer active");
            }
        }

        synchronized int finish() {
            finished = true;
            return (timedOut ? TIMED_OUT : 0)
                    | (cancelled ? CANCELLED : 0)
                    | (interrupted ? INTERRUPTED : 0);
        }

        @Override
        public synchronized void close() {
            if (handle == 0) return;
            whisper_free_cancellation(handle);
            handle = 0;
        }
    }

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
        private static final int MAX_STREAM_BYTES = N_SAMPLES * Short.BYTES;
        private int bufferedBytes;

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
            if (chunk == null || chunk.data() == null) {
                throw new ValidationError("Audio chunk cannot be null");
            }
            int chunkBytes = chunk.data().length;
            if (chunkBytes > MAX_STREAM_BYTES - bufferedBytes) {
                throw new ValidationError("Streaming audio exceeds the 30-second Whisper buffer limit");
            }

            buffer.add(chunk);
            bufferedBytes += chunkBytes;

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
            bufferedBytes = 0;
            transcriptionCallback.set(null);
            errorCallback.set(null);
        }

        private synchronized void processBuffer() {
            if (buffer.isEmpty()) return;

            // Combine chunks
            int totalLen = bufferedBytes;
            byte[] combined = new byte[totalLen];
            int offset = 0;
            for (AudioChunk chunk : buffer) {
                System.arraycopy(chunk.data(), 0, combined, offset, chunk.data().length);
                offset += chunk.data().length;
            }
            buffer.clear();
            bufferedBytes = 0;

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
