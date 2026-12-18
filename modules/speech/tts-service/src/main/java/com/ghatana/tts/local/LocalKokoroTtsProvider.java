package com.ghatana.tts.local;

import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderSubmission;
import com.ghatana.media.runtime.localmodel.LocalModelInstall;
import com.ghatana.media.runtime.localmodel.LocalModelManifest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Local text-to-speech provider: Kokoro-82M (Apache-2.0, no voice cloning) on this host, per the owner decision
 * recorded in {@link LocalModelManifest#OWNER_DECISION_QUOTE}. Ready only while the server-owned manifest verified
 * every file digest (weights, config, voice packs, licence) and the sidecar runtime is present. Verification is
 * artifact identity and licence provenance, not voice/quality qualification, so {@link #productionEligible()}
 * stays false unless the manifest's own admission switch is flipped. In production-like profiles the runtime
 * additionally requires source-rights evidence for TEXT_TO_SPEECH, which this provider cannot supply.
 *
 * <p>Job results carry the audio inline only up to {@link #MAX_JOB_AUDIO_BYTES}; longer synthesis belongs to a
 * lane that registers an immutable artifact (for example the DEV_ONLY speech lane).</p>
 */
public final class LocalKokoroTtsProvider implements MediaProcessingProvider {
    public static final String PROVIDER_ID = "kokoro-local";
    public static final String MODEL_KEY = "kokoro-82m";
    public static final String DEFAULT_VOICE = "af_heart";
    public static final String ENV_MODEL_ROOT = "MEDIA_LOCAL_MODEL_ROOT";
    public static final String ENV_PYTHON = "MEDIA_KOKORO_PYTHON";
    public static final String ENV_SCRIPT = "MEDIA_KOKORO_SCRIPT";
    /** Absolute path of an FFmpeg binary used to encode MP3 / OGG_OPUS output; absent means WAV/LINEAR16 only. */
    public static final String ENV_FFMPEG = "MEDIA_FFMPEG";
    /** {@code true} starts a background warm-up synthesis when the provider is constructed. */
    public static final String ENV_PRELOAD = "MEDIA_LOCAL_MODEL_PRELOAD";
    /** {@code true} serves synthesis through a persistent supervised loopback worker instead of one process per call. */
    public static final String ENV_WORKER = "MEDIA_KOKORO_WORKER";
    /** Worker script; defaults to {@code kokoro_worker.py} beside {@link #ENV_SCRIPT}. */
    public static final String ENV_WORKER_SCRIPT = "MEDIA_KOKORO_WORKER_SCRIPT";
    /** {@code auto} (default, CUDA when torch reports it), {@code cpu} or {@code cuda}. */
    public static final String ENV_DEVICE = "MEDIA_KOKORO_DEVICE";
    /** Per-worker OpenMP CPU threads, within 1–4. Defaults to 4. */
    public static final String ENV_CPU_THREADS = "MEDIA_KOKORO_CPU_THREADS";
    /** Optional comma-separated subset of manifest-listed stock voices. Invalid selections disable the profile. */
    public static final String ENV_VOICES = "MEDIA_KOKORO_VOICES";
    public static final int MAX_JOB_TEXT_CHARS = 400;
    public static final int MAX_JOB_AUDIO_BYTES = 1_572_864;
    private static final Duration MAX_RUN = Duration.ofMinutes(3);

    private final LocalModelInstall install;
    private final LocalKokoroSynthesizer synthesizer;
    private final LocalAudioEncoder encoder;
    private final ThreadPoolExecutor execution = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(4), task -> {
                Thread thread = new Thread(task, "media-kokoro-local");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    /** ServiceLoader entry: server-owned environment composition. An absent pin leaves the provider unready. */
    public LocalKokoroTtsProvider() {
        this(System.getenv());
    }

    LocalKokoroTtsProvider(Map<String, String> environment) {
        this(installFrom(environment), path(environment.get(ENV_PYTHON)), path(environment.get(ENV_SCRIPT)),
                path(environment.get(ENV_FFMPEG)), workerSettings(environment), selectedVoices(environment),
                cpuThreadsFrom(environment));
        if ("true".equalsIgnoreCase(environment.get(ENV_PRELOAD))) warmUp();
    }

    public LocalKokoroTtsProvider(LocalModelInstall install, Path python, Path script) {
        this(install, python, script, null);
    }

    public LocalKokoroTtsProvider(LocalModelInstall install, Path python, Path script, Path ffmpeg) {
        this(install, python, script, ffmpeg, null);
    }

    /** Worker request: a worker script, device and whether the worker is wanted at all (null means per-call mode). */
    public record WorkerSettings(Path workerScript, String device) { }

    private static WorkerSettings workerSettings(Map<String, String> environment) {
        if (!"true".equalsIgnoreCase(environment.get(ENV_WORKER))) return null;
        Path explicit = path(environment.get(ENV_WORKER_SCRIPT));
        Path script = path(environment.get(ENV_SCRIPT));
        Path worker = explicit != null ? explicit
                : script == null || script.getParent() == null ? null : script.resolveSibling("kokoro_worker.py");
        String device = environment.getOrDefault(ENV_DEVICE, "auto");
        return new WorkerSettings(worker, device == null || device.isBlank() ? "auto" : device);
    }

    static int cpuThreadsFrom(Map<String, String> environment) {
        String raw = environment.get(ENV_CPU_THREADS);
        if (raw == null || raw.isBlank()) return LocalKokoroWorker.DEFAULT_CPU_THREADS;
        if (!raw.matches("[1-4]")) throw new IllegalArgumentException(ENV_CPU_THREADS + " must be 1, 2, 3 or 4");
        return Integer.parseInt(raw);
    }

    /**
     * With {@code worker} non-null the provider serves through the persistent worker and is ready only while that
     * worker is verifiable (manifest pins the worker script digest, script matches, interpreter present); it never
     * silently falls back to the per-call process, so a missing or withdrawn worker is a refusal, not a slow success.
     */
    public LocalKokoroTtsProvider(LocalModelInstall install, Path python, Path script, Path ffmpeg,
                                  WorkerSettings worker) {
        this(install, python, script, ffmpeg, worker, null);
    }

    private static Set<String> selectedVoices(Map<String, String> environment) {
        if (!environment.containsKey(ENV_VOICES)) return null;
        String raw = environment.get(ENV_VOICES);
        if (raw == null || raw.isBlank()) return Set.of();
        Set<String> selected = new java.util.HashSet<>();
        for (String voice : raw.split(",", -1)) {
            if (!voice.matches("[a-z]{2}_[a-z]{2,16}") || !selected.add(voice)) return Set.of();
        }
        return Set.copyOf(selected);
    }

    private LocalKokoroTtsProvider(LocalModelInstall install, Path python, Path script, Path ffmpeg,
                                   WorkerSettings worker, Set<String> selected) {
        this(install, python, script, ffmpeg, worker, selected, LocalKokoroWorker.DEFAULT_CPU_THREADS);
    }

    private LocalKokoroTtsProvider(LocalModelInstall install, Path python, Path script, Path ffmpeg,
                                   WorkerSettings worker, Set<String> selected, int cpuThreads) {
        this.install = java.util.Objects.requireNonNull(install, "install");
        LocalKokoroSynthesizer built = null;
        if (install.usable()) {
            if (worker == null) {
                built = LocalKokoroSynthesizer.forVerified(install.manifest(), install.modelDir(), python, script,
                        MAX_RUN);
            } else if (python != null && worker.workerScript() != null && python.isAbsolute()
                    && worker.workerScript().isAbsolute()) {
                try {
                    LocalKokoroWorker.Config config = LocalKokoroWorker.Config.of(python, worker.workerScript(),
                            install.modelDir(), install.modelDir().resolve("manifest.json"))
                            .withDevice(worker.device());
                    LocalKokoroWorker shared = LocalKokoroWorker.shared(install.manifest(),
                            install.modelDir().resolve("manifest.json"), config, install::stillCurrent, cpuThreads);
                    if (shared != null) {
                        built = LocalKokoroSynthesizer.forVerified(install.manifest(), install.modelDir(), python,
                                script, MAX_RUN, shared);
                    }
                } catch (IllegalArgumentException invalid) {
                    built = null;
                }
            }
        }
        this.synthesizer = built == null || selected == null ? built : built.restrictedTo(selected);
        this.encoder = LocalAudioEncoder.forExecutable(ffmpeg, MAX_RUN);
    }

    /**
     * Delivery encodings this profile can honour right now: PCM16 WAV always (while ready), plus MP3 / OGG_OPUS when a
     * configured FFmpeg build has the codec. A host uses this to refuse an unsupported encoding before submitting a job.
     */
    public Set<String> supportedEncodings() {
        if (!ready()) return Set.of();
        Set<String> out = new java.util.TreeSet<>(Set.of("LINEAR16", "WAV"));
        if (encoder != null) {
            for (LocalAudioEncoder.Encoding encoding : encoder.verifyCodecs()) out.add(encoding.name());
        }
        return Set.copyOf(out);
    }

    /**
     * Starts one short synthesis on the provider's own worker so the Kokoro model and its Python runtime are already
     * loaded (and the weights are in the page cache) when the first real call arrives. Never throws; a failed warm-up
     * leaves the provider exactly as ready as before. The returned future completes with the elapsed milliseconds,
     * or -1 when the profile is not ready or the warm-up could not run.
     */
    public CompletableFuture<Long> warmUp() {
        if (!ready()) return CompletableFuture.completedFuture(-1L);
        try {
            return CompletableFuture.supplyAsync(() -> {
                long started = System.nanoTime();
                try {
                    synthesizer.synthesize("Warm up.", defaultVoice(), 1.0, MAX_RUN, () -> false);
                    return Duration.ofNanos(System.nanoTime() - started).toMillis();
                } catch (LocalTtsException | RuntimeException failure) {
                    return -1L;
                }
            }, execution);
        } catch (RejectedExecutionException saturated) {
            return CompletableFuture.completedFuture(-1L);
        }
    }

    private static LocalModelInstall installFrom(Map<String, String> environment) {
        String root = environment.get(ENV_MODEL_ROOT);
        if (root == null || root.isBlank()) return LocalModelInstall.absent(ENV_MODEL_ROOT + " is not set");
        return LocalModelInstall.inspectShared(Path.of(root).resolve("models").resolve(MODEL_KEY), MODEL_KEY,
                LocalModelManifest.Modality.TEXT_TO_SPEECH);
    }

    private static Path path(String value) { return value == null || value.isBlank() ? null : Path.of(value); }

    @Override public String providerId() { return PROVIDER_ID; }

    @Override public String providerVersion() {
        return install.usable() && install.manifest().runtime() != null ? install.manifest().runtime().version()
                : "unavailable";
    }

    @Override public String modelVersion(JobType modality) {
        return modality == JobType.TEXT_TO_SPEECH && install.usable() ? install.manifest().source().revision()
                : providerVersion();
    }

    @Override public Set<JobType> capabilities() { return Set.of(JobType.TEXT_TO_SPEECH); }
    @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
    @Override public String processingRegion() { return "local"; }
    @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }
    @Override public int priority() { return 7; }

    @Override public boolean ready() {
        return synthesizer != null && install.stillCurrent() && synthesizer.workerCurrent();
    }

    @Override public boolean productionEligible() {
        return ready() && install.manifest().admission().productionEligible();
    }

    /** The verified, manifest-listed voices; empty while not ready. */
    public Set<String> voices() { return ready() ? synthesizer.voices() : Set.of(); }

    private String defaultVoice() {
        return synthesizer.voices().contains(DEFAULT_VOICE) ? DEFAULT_VOICE
                : synthesizer.voices().stream().sorted().findFirst().orElseThrow();
    }

    public LocalModelInstall install() { return install; }

    /** The verified synthesizer, or null while the provider is not ready. */
    public LocalKokoroSynthesizer synthesizer() { return ready() ? synthesizer : null; }

    /** Server-owned composition from an explicit environment map (shares the verified install with ServiceLoader). */
    public static LocalKokoroTtsProvider fromEnvironment(Map<String, String> environment) {
        return new LocalKokoroTtsProvider(environment);
    }

    @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                "local Kokoro TTS requires a durable Media provider attempt"));
    }

    @Override public CompletableFuture<ProviderSubmission> processAttempt(
            ProcessingContext context, ProviderAttemptContext attempt) {
        try {
            return CompletableFuture.supplyAsync(() -> {
                try { return run(context, attempt); }
                catch (IllegalArgumentException refused) { return refusal(attempt, refused.getMessage()); }
                catch (LocalTtsException failure) {
                    // Input the profile can prove it never acted on is a definitive, typed no-effect refusal.
                    if (failure.code() == LocalTtsException.Code.INVALID_INPUT
                            || failure.code() == LocalTtsException.Code.VOICE_NOT_ADMITTED
                            || failure.code() == LocalTtsException.Code.ENCODING_NOT_SUPPORTED) {
                        return refusal(attempt, "TTS_" + failure.code().name() + ": " + failure.getMessage());
                    }
                    throw new IllegalStateException(failure);
                }
            }, execution);
        } catch (RejectedExecutionException saturated) {
            return CompletableFuture.completedFuture(ProviderSubmission.unknown());
        }
    }

    private ProviderSubmission run(ProcessingContext context, ProviderAttemptContext attempt)
            throws LocalTtsException {
        context.cancellation().throwIfCancelled();
        if (!ready()) throw new IllegalStateException("local Kokoro profile is no longer verified");
        Object textValue = context.request().parameters().get("text");
        if (!(textValue instanceof String text) || text.isBlank() || text.length() > MAX_JOB_TEXT_CHARS) {
            throw new IllegalArgumentException("TTS_JOB_TEXT_INVALID: text must be 1-" + MAX_JOB_TEXT_CHARS
                    + " characters for the job lane");
        }
        Map<String, Object> parameters = context.request().parameters();
        Object voiceValue = parameters.get("voice");
        if (parameters.containsKey("voice") && (!(voiceValue instanceof String v) || v.isBlank())) {
            throw new IllegalArgumentException("TTS_VOICE_INVALID: an explicit voice must be a nonblank stock voice ID");
        }
        // The agent tool's literal default is not a voice pack; it means "the profile's default voice".
        String voice = voiceValue instanceof String v && !"en-US-default".equals(v) ? v : defaultVoice();
        Object rateValue = parameters.get("speakingRate");
        if (parameters.containsKey("speakingRate") && (!(rateValue instanceof Number n)
                || !Double.isFinite(n.doubleValue()) || n.doubleValue() < 0.5 || n.doubleValue() > 2.0)) {
            throw new IllegalArgumentException("TTS_RATE_INVALID: speakingRate must be within [0.5, 2.0]");
        }
        double speed = rateValue instanceof Number n ? n.doubleValue() : 1.0;
        Object encodingValue = parameters.get("audioEncoding");
        LocalAudioEncoder.Encoding encoding = !parameters.containsKey("audioEncoding") ? LocalAudioEncoder.Encoding.LINEAR16
                : encodingValue instanceof String e ? LocalAudioEncoder.Encoding.parse(e).orElse(null) : null;
        if (encoding == null || (encoding.transcoded()
                && (encoder == null || !encoder.verifyCodecs().contains(encoding)))) {
            throw new IllegalArgumentException("TTS_AUDIO_ENCODING_NOT_SUPPORTED: this local profile produces "
                    + supportedEncodings() + " only");
        }
        Object pitch = parameters.get("pitch");
        if (parameters.containsKey("pitch") && !(pitch instanceof Number n && n.doubleValue() == 0.0)) {
            throw new IllegalArgumentException("TTS_PITCH_NOT_SUPPORTED: this local profile has no pitch control");
        }
        long remaining = context.deadlineBudget().remainingBudgetMillis();
        if (remaining <= 0) throw new IllegalStateException("provider deadline elapsed before dispatch");
        BoundedProcessRunner.CancellationToken token = () -> context.cancellation().cancelled();
        LocalKokoroSynthesizer.Synthesis result =
                synthesizer.synthesize(text, voice, speed, Duration.ofMillis(remaining), token);
        context.cancellation().throwIfCancelled();
        if (!install.stillCurrent()) throw new IllegalStateException("local Kokoro model changed during synthesis");
        long encodeBudget = context.deadlineBudget().remainingBudgetMillis();
        if (encodeBudget <= 0) throw new IllegalStateException("provider deadline elapsed before encoding");
        byte[] wav = encoding.transcoded()
                ? encoder.encode(result.wav(), encoding, Duration.ofMillis(encodeBudget), token).bytes()
                : result.wav();
        context.cancellation().throwIfCancelled();
        if (wav.length > MAX_JOB_AUDIO_BYTES) {
            throw new IllegalArgumentException("TTS_JOB_OUTPUT_TOO_LARGE: text is too long for the job lane");
        }
        String audioSha = sha256(wav);
        String operationId = "kokoro-local:" + attempt.jobId() + ":" + attempt.attemptNumber();
        String receiptId = "kokoro-receipt:" + sha256(
                (operationId + "|" + attempt.requestFingerprint()).getBytes(StandardCharsets.UTF_8));
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("audioContentType", encoding.contentType());
        value.put("audioEncoding", encoding.name());
        value.put("sampleRate", result.sampleRate());
        value.put("durationMillis", result.durationMillis());
        value.put("sizeBytes", wav.length);
        value.put("audioSha256", audioSha);
        value.put("audioBytes", wav);
        value.put("voice", result.voice());
        value.put("modelId", install.manifest().modelId());
        value.put("modelSha256", result.modelSha256());
        value.put("modelKey", MODEL_KEY);
        value.put("textSha256", sha256(text.getBytes(StandardCharsets.UTF_8)));
        value.put("voiceCloning", "NOT_SUPPORTED");
        String provenance = sha256((MODEL_KEY + "|" + result.modelSha256() + "|" + sha256(
                text.getBytes(StandardCharsets.UTF_8)) + "|" + audioSha).getBytes(StandardCharsets.UTF_8));
        return new ProviderSubmission(AttemptFinality.SUCCEEDED, operationId, receiptId, value, provenance,
                Instant.now());
    }

    /** Definitive no-effect refusal: nothing was synthesized, so the job fails typed instead of staying unknown. */
    private static ProviderSubmission refusal(ProviderAttemptContext attempt, String reason) {
        String code = reason == null ? "TTS_INPUT_INVALID" : reason.split(":", 2)[0].trim();
        String operationId = "kokoro-local:" + attempt.jobId() + ":" + attempt.attemptNumber();
        String receiptId = "kokoro-refusal:" + sha256(
                (operationId + "|" + attempt.requestFingerprint() + "|" + code).getBytes(StandardCharsets.UTF_8));
        return new ProviderSubmission(AttemptFinality.NO_EFFECT_PROVEN, operationId, receiptId, Map.of(),
                sha256((MODEL_KEY + "|refused|" + code + "|" + attempt.requestFingerprint())
                        .getBytes(StandardCharsets.UTF_8)), Instant.now());
    }

    private static String sha256(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    @Override public void close() { execution.shutdownNow(); }
}
