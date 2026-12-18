package com.ghatana.stt.provider;

import com.ghatana.media.common.AudioData;
import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderSubmission;
import com.ghatana.media.runtime.MediaSpeechToTextAdmission;
import com.ghatana.media.runtime.localmodel.LocalModelInstall;
import com.ghatana.media.runtime.localmodel.LocalModelManifest;
import com.ghatana.stt.local.LocalMediaAudioExtractor;
import com.ghatana.stt.local.LocalSpeechException;
import com.ghatana.stt.local.LocalWhisperCppRunner;
import com.ghatana.stt.service.SttAudioInputDecoder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Local speech-to-text provider: Whisper large-v3-turbo (MIT) via whisper.cpp on this host, per the owner decision
 * recorded in {@link LocalModelManifest#OWNER_DECISION_QUOTE}.
 *
 * <p>The provider exposes an STT profile only while the server-owned manifest verified every file digest on disk
 * ({@link LocalModelInstall#usable()}) and the whisper.cpp executable is present. Verification supplies
 * artifact identity and licence provenance; it is not quality evidence, so {@link #productionEligible()} stays
 * false unless the manifest's own admission block is flipped by the owner. Rights, consent, source clock and
 * transcript-store gates are evaluated by the Media runtime and are not weakened here.</p>
 */
public final class LocalWhisperCppSttProvider implements MediaProcessingProvider {
    public static final String PROVIDER_ID = "whisper-cpp-local";
    public static final String PROFILE_ID = "whisper-large-v3-turbo-cpp-local";
    public static final String MODEL_KEY = "whisper-large-v3-turbo";
    public static final String DEV_TINY_PROFILE_ID = "whisper-tiny-cpp-local";
    public static final String DEV_SMALL_PROFILE_ID = "whisper-small-cpp-local";
    public static final String ENV_DEV_MODEL_KEY = "MEDIA_WHISPER_DEV_MODEL_KEY";
    public static final String ENV_WHISPER_MODEL_ROOT = "MEDIA_WHISPER_MODEL_ROOT";
    public static final String ENV_MODEL_ROOT = "MEDIA_LOCAL_MODEL_ROOT";
    public static final String ENV_WHISPER_BIN = "MEDIA_WHISPER_CPP_BIN";
    public static final String ENV_THREADS = "MEDIA_WHISPER_CPP_THREADS";
    /**
     * Optional absolute FFmpeg path. When set, a source that is not a RIFF WAV (for example an MP4) has its first audio
     * stream extracted as mono 16 kHz PCM16 WAV before inference, so a transcription child can run over the same
     * source version as a visual child. Without it only WAV sources are accepted.
     */
    public static final String ENV_FFMPEG = "MEDIA_FFMPEG";
    public static final String ENV_FFPROBE = "MEDIA_FFPROBE";
    /** {@code true} starts a background warm-up transcription when the provider is constructed. */
    public static final String ENV_PRELOAD = "MEDIA_LOCAL_MODEL_PRELOAD";
    private static final String DECODING = "beam=5,temperature=0+fallback,language=explicit,timestamps=segment";
    private static final Duration MAX_RUN = Duration.ofMinutes(5);

    private final LocalModelInstall install;
    private final Path executable;
    private final int threads;
    private final boolean requireReadOnly;
    private final LocalMediaAudioExtractor extractor;
    private final Path ffprobe;
    private volatile LocalWhisperCppRunner runner;
    private final ThreadPoolExecutor execution = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(4), task -> {
                Thread thread = new Thread(task, "media-whisper-cpp-local");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    /** ServiceLoader entry: server-owned environment composition. An absent pin leaves the provider unready. */
    public LocalWhisperCppSttProvider() {
        this(System.getenv());
    }

    LocalWhisperCppSttProvider(Map<String, String> environment) {
        this(installFrom(environment), path(environment.get(ENV_WHISPER_BIN)), threads(environment),
                path(environment.get(ENV_FFMPEG)), path(environment.get(ENV_FFPROBE)),
                "true".equalsIgnoreCase(environment.get("MEDIA_WHISPER_TINY_REQUIRE_READ_ONLY")));
        if ("true".equalsIgnoreCase(environment.get(ENV_PRELOAD))) warmUp();
    }

    /**
     * Transcribes one second of silence on the provider's own worker so the 1.6 GB ggml weights are already in the
     * operating-system page cache and the runtime has run once when the first real call arrives. The result is
     * discarded; it is never a transcript, a quality statement or evidence. Never throws: the returned future completes
     * with the elapsed milliseconds, or -1 when the profile is not ready or the warm-up could not run.
     */
    public CompletableFuture<Long> warmUp() {
        LocalWhisperCppRunner active = runner;
        if (active == null || !install.stillCurrent()) return CompletableFuture.completedFuture(-1L);
        try {
            return CompletableFuture.supplyAsync(() -> {
                long started = System.nanoTime();
                try {
                    byte[] silence = com.ghatana.stt.local.PcmWav.encode(
                            new com.ghatana.stt.local.PcmWav.Pcm(new short[16_000], 16_000));
                    active.transcribe(silence, "en", MAX_RUN, () -> false);
                    return Duration.ofNanos(System.nanoTime() - started).toMillis();
                } catch (LocalSpeechException | RuntimeException failure) {
                    return -1L;
                }
            }, execution);
        } catch (RejectedExecutionException saturated) {
            return CompletableFuture.completedFuture(-1L);
        }
    }

    public LocalWhisperCppSttProvider(LocalModelInstall install, Path executable, int threads) {
        this(install, executable, threads, null);
    }

    public LocalWhisperCppSttProvider(LocalModelInstall install, Path executable, int threads, Path ffmpeg) {
        this(install, executable, threads, ffmpeg, null, false);
    }

    private LocalWhisperCppSttProvider(LocalModelInstall install, Path executable, int threads, Path ffmpeg,
                                       Path ffprobe, boolean requireReadOnly) {
        this.install = java.util.Objects.requireNonNull(install, "install");
        this.executable = executable;
        this.threads = threads;
        this.requireReadOnly = requireReadOnly;
        this.extractor = LocalMediaAudioExtractor.forExecutable(ffmpeg, MAX_RUN);
        this.ffprobe = ffprobe;
        this.runner = buildRunner();
    }

    private LocalWhisperCppRunner buildRunner() {
        if (!install.usable()) return null;
        LocalModelManifest manifest = install.manifest();
        return LocalWhisperCppRunner.forVerified(manifest,
                install.verification().path(manifest.first(LocalModelManifest.FileRole.WEIGHTS).path()),
                executable, threads, MAX_RUN, requireReadOnly);
    }

    private static LocalModelInstall installFrom(Map<String, String> environment) {
        String root = environment.getOrDefault(ENV_WHISPER_MODEL_ROOT, environment.get(ENV_MODEL_ROOT));
        if (root == null || root.isBlank()) return LocalModelInstall.absent(ENV_MODEL_ROOT + " is not set");
        String key = environment.getOrDefault(ENV_DEV_MODEL_KEY, MODEL_KEY);
        if (!MODEL_KEY.equals(key) && !((LocalModelManifest.DEV_TINY_MODEL_KEY.equals(key)
                || LocalModelManifest.DEV_SMALL_MODEL_KEY.equals(key))
                && "dev".equalsIgnoreCase(environment.getOrDefault("MEDIA_RUNTIME_ENVIRONMENT",
                        environment.getOrDefault("MEDIA_PROFILE", ""))))) {
            return LocalModelInstall.absent("unknown or non-development Whisper model selection");
        }
        return LocalModelInstall.inspectShared(Path.of(root).resolve("models").resolve(key), key,
                LocalModelManifest.Modality.SPEECH_TO_TEXT);
    }

    /** The verified runner, or null while the provider is not ready. Used by DEV_ONLY lanes that register artifacts. */
    public LocalWhisperCppRunner runner() { return ready() ? runner : null; }

    public LocalModelInstall install() { return install; }

    public String modelKey() { return install.usable() ? install.manifest().modelKey() : "unavailable"; }

    private boolean devCandidate() {
        return LocalModelManifest.DEV_TINY_MODEL_KEY.equals(modelKey()) || LocalModelManifest.DEV_SMALL_MODEL_KEY.equals(modelKey());
    }

    private String profileId() {
        return switch (modelKey()) {
            case LocalModelManifest.DEV_TINY_MODEL_KEY -> DEV_TINY_PROFILE_ID;
            case LocalModelManifest.DEV_SMALL_MODEL_KEY -> DEV_SMALL_PROFILE_ID;
            default -> PROFILE_ID;
        };
    }

    /** Binds a DEV stream to the verified manifest, decoder settings and execution configuration. */
    public String streamConfigurationDigest() {
        if (!ready()) return "";
        String binding = "media-dev-whisper-stream-v1\n" + install.manifestSha256() + "\n"
                + install.manifest().configurationDigest(DECODING) + "\nthreads=" + threads + "\n";
        return sha256(binding.getBytes(StandardCharsets.UTF_8));
    }

    /** Server-owned composition from an explicit environment map (shares the verified install with ServiceLoader). */
    public static LocalWhisperCppSttProvider fromEnvironment(Map<String, String> environment) {
        return new LocalWhisperCppSttProvider(environment);
    }

    private static boolean isRiffWave(byte[] bytes) {
        return bytes.length >= 12 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'A' && bytes[10] == 'V' && bytes[11] == 'E';
    }

    private static Path path(String value) { return value == null || value.isBlank() ? null : Path.of(value); }

    private static int threads(Map<String, String> environment) {
        try {
            int configured = Integer.parseInt(environment.getOrDefault(ENV_THREADS, "0"));
            if (configured >= 1 && configured <= 64) return configured;
        } catch (NumberFormatException ignored) { }
        return Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors() / 2));
    }

    @Override public String providerId() { return PROVIDER_ID; }

    @Override public String providerVersion() {
        return install.usable() && install.manifest().runtime() != null ? install.manifest().runtime().version()
                : "unavailable";
    }

    @Override public String modelVersion(JobType modality) {
        return modality == JobType.SPEECH_TO_TEXT && install.usable() ? install.manifest().source().revision()
                : providerVersion();
    }

    @Override public Set<JobType> capabilities() { return Set.of(JobType.SPEECH_TO_TEXT); }
    @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
    @Override public String processingRegion() { return "local"; }
    @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }
    @Override public int priority() { return 7; }

    @Override public boolean ready() {
        return runner != null && runner.executableMatchesPin() && install.stillCurrent();
    }

    /** Production use needs the owner to flip the manifest's own admission switch after real quality evidence. */
    @Override public boolean productionEligible() {
        return ready() && install.manifest().admission().productionEligible();
    }

    @Override public Optional<MediaSpeechToTextAdmission.Profile> speechToTextProfile() {
        if (!ready()) return Optional.empty();
        LocalModelManifest manifest = install.manifest();
        return Optional.of(new MediaSpeechToTextAdmission.Profile(PROVIDER_ID, providerVersion(), profileId(),
                manifest.source().revision(), "sha256:" + manifest.configurationDigest(DECODING),
                // Manifest verification establishes identity and licence only. Neither a warm-up nor an
                // installed checkpoint establishes independent language or timing qualification.
                MediaSpeechToTextAdmission.ProfileQualification.NOT_QUALIFIED, manifest.verifiedLanguages(), false,
                MediaSpeechToTextAdmission.TimingDisposition.PROVIDER_TIME_UNQUALIFIED, ""));
    }

    @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                "local whisper.cpp STT requires a durable Media provider attempt"));
    }

    @Override public CompletableFuture<ProviderSubmission> processAttempt(
            ProcessingContext context, ProviderAttemptContext attempt) {
        if (devCandidate()) return CompletableFuture.failedFuture(new IllegalStateException(
                "DEV candidate is not qualified for canonical provider effects"));
        try {
            return CompletableFuture.supplyAsync(() -> {
                try { return run(context, attempt); }
                catch (LocalSpeechException | java.io.IOException failure) { throw new IllegalStateException(failure); }
            }, execution);
        } catch (RejectedExecutionException saturated) {
            return CompletableFuture.completedFuture(ProviderSubmission.unknown());
        }
    }

    private ProviderSubmission run(ProcessingContext context, ProviderAttemptContext attempt)
            throws LocalSpeechException, java.io.IOException {
        context.cancellation().throwIfCancelled();
        LocalWhisperCppRunner active = runner;
        if (active == null || !install.stillCurrent()) {
            throw new IllegalStateException("local whisper.cpp profile is no longer verified");
        }
        if (context.sourceAuthorization() == null) {
            throw new IllegalStateException("STT provider invoked without admitted source authorization");
        }
        if (context.request().parameters().get("customGlossaryRef") != null) {
            throw new IllegalArgumentException("custom glossary application is not supported by this provider profile");
        }
        byte[] source = WhisperOnnxSttProvider.readVerifiedSourceContent(context,
                Math.min(4L * 1024 * 1024, SttAudioInputDecoder.MAX_INPUT_BYTES),
                context.cancellation()::throwIfCancelled).bytes();
        byte[] wav = source;
        var span = Optional.<LocalMediaAudioExtractor.AudioSpan>empty();
        if (!isRiffWave(source)) {
            if (extractor == null) {
                throw new IllegalArgumentException(
                        "source is not a PCM WAV and no audio extractor (" + ENV_FFMPEG + ") is configured");
            }
            long extractBudget = context.deadlineBudget().remainingBudgetMillis();
            if (extractBudget <= 0) throw new IllegalStateException("provider deadline elapsed before extraction");
            try {
                var extracted = extractor.extract(source, Duration.ofMillis(extractBudget),
                        () -> context.cancellation().cancelled(),
                        SourceClockAudioObservation.authorized(context, providerVersion()) ? ffprobe : null);
                wav = extracted.wav();
                span = extracted.span();
            } catch (LocalSpeechException invalid) {
                if (invalid.code() == LocalSpeechException.Code.INVALID_INPUT) {
                    throw new IllegalArgumentException(invalid.getMessage());
                }
                throw invalid;
            }
            context.cancellation().throwIfCancelled();
        }
        AudioData audio = WhisperOnnxSttProvider.wavPcm16Mono16k(wav);
        String language = language(context);
        if (!install.manifest().verifiedLanguages().contains(language)) {
            throw new IllegalArgumentException("language is not verified for this local profile");
        }
        long remaining = context.deadlineBudget().remainingBudgetMillis();
        if (remaining <= 0) throw new IllegalStateException("provider deadline elapsed before dispatch");
        BoundedProcessRunner.CancellationToken token = () -> context.cancellation().cancelled();
        LocalWhisperCppRunner.Transcription result =
                active.transcribe(wav, language, Duration.ofMillis(remaining), token);
        context.cancellation().throwIfCancelled();
        if (!install.stillCurrent()) {
            throw new IllegalStateException("local whisper.cpp model changed during inference");
        }
        String text = result.text();
        String outputSha = sha256(text.getBytes(StandardCharsets.UTF_8));
        String operationId = "whisper-cpp-local:" + attempt.jobId() + ":" + attempt.attemptNumber();
        String receiptId = "whisper-cpp-receipt:" + sha256(
                (operationId + "|" + attempt.requestFingerprint()).getBytes(StandardCharsets.UTF_8));
        String provenance = sha256((modelKey() + "|" + result.modelSha256() + "|" + sha256(source) + "|" + outputSha)
                .getBytes(StandardCharsets.UTF_8));

        Map<String, Object> transcriptResponse = new LinkedHashMap<>();
        transcriptResponse.put("sourceArtifactVersionRef", context.artifact().version().value());
        transcriptResponse.put("requestFingerprint", attempt.requestFingerprint());
        transcriptResponse.put("transcriptVersionRef", "transcript:v1:sha256:" + outputSha);
        transcriptResponse.put("glossaryDisposition", "NOT_REQUESTED");
        transcriptResponse.put("transcriptText", text);
        Map<String, Object> observations = new LinkedHashMap<>();
        observations.put("requestFingerprint", attempt.requestFingerprint());
        observations.put("glossaryApplication", Map.of("disposition", "NOT_REQUESTED"));
        observations.put("transcriptResponse", transcriptResponse);
        Map<String, Object> submission = new LinkedHashMap<>();
        submission.put("text", text);
        submission.put("language", language);
        submission.put("semanticObservations", observations);
        // Recognizer segment timings relative to the start of the decoded audio; supplementary, unqualified.
        List<Map<String, Object>> cues = new ArrayList<>();
        for (LocalWhisperCppRunner.Segment segment : result.segments()) {
            cues.add(Map.of("startMillis", segment.startMillis(), "endMillis", segment.endMillis(),
                    "text", segment.text()));
        }
        submission.put("cues", List.copyOf(cues));
        submission.put("modelSha256", result.modelSha256());
        // Recheck current authorization after inference. Only a measured whole-stream span can be
        // mapped to the source clock. Recognizer cues above remain relative and unqualified.
        List<Map<String, Object>> timed = isRiffWave(source)
                ? WhisperOnnxSttProvider.sourceTickObservations(audio.getSampleCount(), audio.sampleRate(), context)
                : SourceClockAudioObservation.observations(context, providerVersion(), span.orElse(null),
                        audio.getSampleCount(), audio.sampleRate());
        if (!timed.isEmpty()) {
            submission.put("timedObservations", timed);
            submission.put("timingAvailable", true);
        }
        context.cancellation().throwIfCancelled();
        return new ProviderSubmission(AttemptFinality.SUCCEEDED, operationId, receiptId, submission,
                provenance, Instant.now());
    }

    private static String language(ProcessingContext context) {
        Object intent = context.request().parameters().get("languageIntent");
        if (intent instanceof Map<?, ?> map && map.get("languageTag") instanceof String tag) {
            return Locale.forLanguageTag(tag).getLanguage();
        }
        return "en";
    }

    private static String sha256(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    @Override public void close() { execution.shutdownNow(); }
}
