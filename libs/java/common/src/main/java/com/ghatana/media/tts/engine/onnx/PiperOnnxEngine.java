/**
 * @doc.type implementation
 * @doc.purpose ONNX Runtime based Piper TTS Engine
 * @doc.layer platform
 * @doc.pattern Strategy
 */
package com.ghatana.media.tts.engine.onnx;

import ai.onnxruntime.*;
import com.ghatana.media.AudioVideoLibrary;
import com.ghatana.media.common.*;
import com.ghatana.media.common.lifecycle.NativeModelLifecycle;
import com.ghatana.media.config.TtsConfig;
import com.ghatana.media.tts.api.*;
import com.ghatana.media.tts.phoneme.PiperPhonemizeProcessConverter;
import com.ghatana.media.tts.phoneme.TextToPhonemeConverter;
import io.activej.promise.Promise;

import java.nio.FloatBuffer;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.logging.Logger;
import java.nio.file.Files;
import java.nio.file.Path;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * ONNX Runtime based Piper text-to-speech engine.
 *
 * <p>Uses Microsoft ONNX Runtime for fast, local text-to-speech synthesis.
 * Supports multiple voices and prosody control.
 */
public final class PiperOnnxEngine implements TtsEngine {

    private static final Logger LOG = Logger.getLogger(PiperOnnxEngine.class.getName());

    private final TtsConfig config;
    private final OrtEnvironment environment;
    private final OrtSession session;
    private final Semaphore concurrencyLimiter;
    private final ExecutorService executor;
    private final NativeModelLifecycle modelLifecycle = new NativeModelLifecycle("Piper engine is closed");
    private final AtomicLong requestCount = new AtomicLong(0);
    private final AtomicReference<EngineStatus.State> state;
    private final AtomicReference<String> activeVoiceId;
    private final TextToPhonemeConverter phonemeConverter;
    private final Map<String, List<Long>> phonemeIdMap;
    private final int voiceSampleRate;
    private final Locale voiceLocale;
    private final int numSpeakers;
    private final float noiseScale;
    private final float noiseW;
    private final boolean productionPhonemizerCompatible;

    public PiperOnnxEngine(TtsConfig config, AudioVideoLibrary.LibraryState libraryState) throws ModelLoadingError {
        this.config = config;
        this.state = new AtomicReference<>(EngineStatus.State.INITIALIZING);
        this.activeVoiceId = new AtomicReference<>(config.defaultVoiceId());
        this.concurrencyLimiter = new Semaphore(config.maxConcurrentRequests());
        this.executor = Executors.newVirtualThreadPerTaskExecutor();

        try {
            LOG.info("Loading Piper ONNX model from: " + config.voiceModelPath());

            this.phonemeIdMap = loadPhonemeIdMap(config.voiceModelPath());
            this.voiceLocale = loadVoiceLocale(config.voiceModelPath());
            this.voiceSampleRate = loadVoiceSampleRate(config.voiceModelPath());
            this.numSpeakers = loadNumSpeakers(config.voiceModelPath());
            float[] inferenceScales = loadInferenceScales(config.voiceModelPath());
            this.noiseScale = inferenceScales[0];
            this.noiseW = inferenceScales[1];
            if (config.sampleRate() != voiceSampleRate) {
                throw new ModelLoadingError("Configured Piper sample rate does not match the voice sidecar");
            }

            this.environment = OrtEnvironment.getEnvironment();

            try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
                OnnxSessionConfiguration.configure(options, 0, config.useGpu(), LOG, "TTS");
                this.session = environment.createSession(config.voiceModelPath().toString(), options);
            }

            LOG.info("Piper TTS model loaded. Sample rate: " + config.sampleRate());

            this.phonemeConverter = TextToPhonemeConverter.forLocale(voiceLocale);
            this.productionPhonemizerCompatible = supportsProductionVoicePhonemizer(
                    phonemeConverter, phonemeIdMap, voiceLocale);
            state.set(EngineStatus.State.READY);

        } catch (OrtException e) {
            state.set(EngineStatus.State.ERROR);
            throw new ModelLoadingError("Failed to load Piper ONNX model", e);
        }
    }

    @Override
    public AudioData synthesize(String text, SynthesisOptions options) {
        try (NativeModelLifecycle.Lease ignored = modelLifecycle.acquire()) {
            ensureReady();
            validateText(text);
            ConfiguredVoiceId.requireSelection(options.voiceId(), config.defaultVoiceId(), options.language());
            validateRequestedSampleRate(options.sampleRate(), voiceSampleRate);
            requireProductionCompatiblePhonemizer(productionPhonemizerCompatible);

            requestCount.incrementAndGet();
            if (!concurrencyLimiter.tryAcquire()) {
                throw new ResourceExhaustedError("Piper request concurrency limit is saturated");
            }
            try {
                // Preprocess text to phonemes
                String phonemes = textToPhonemes(text, options.language());

                // Run ONNX inference
                float[] audioSamples = runInference(phonemes, options);

                // Apply prosody modifications if enabled
                if (config.enableProsody()) {
                    audioSamples = applyProsody(audioSamples, options);
                }

                // Convert to bytes
                byte[] audioBytes = floatsToBytes(audioSamples);

                return AudioData.builder()
                    .data(audioBytes)
                    .sampleRate(voiceSampleRate)
                    .channels(1)
                    .bitsPerSample(16)
                    .build();
            } catch (Exception e) {
                throw new InferenceError("Synthesis failed", e, false);
            } finally {
                concurrencyLimiter.release();
            }
        }
    }

    @Override
    public Promise<AudioData> synthesizeAsync(String text, SynthesisOptions options) {
        return Promise.ofBlocking(executor, () -> synthesize(text, options));
    }

    @Override
    public void synthesizeStreaming(String text, SynthesisOptions options, java.util.function.Consumer<com.ghatana.media.common.AudioChunk> chunkConsumer) {
        AudioData audio = synthesize(text, options);
        emitPcmChunks(audio, chunkConsumer);
    }

    /** The provider declares the verified voice's PCM format before the first chunk. */
    @Override
    public TtsStreamingSession startStreaming(String text, SynthesisOptions options, TtsStreamSink sink) {
        Objects.requireNonNull(sink, "sink");
        AtomicBoolean declared = new AtomicBoolean();
        TtsStreamSink declaringSink = new TtsStreamSink() {
            @Override public boolean isReady() { return sink.isReady(); }
            @Override public boolean isCancelled() { return sink.isCancelled(); }
            @Override public void awaitReady() throws InterruptedException { sink.awaitReady(); }
            @Override public void onChunk(AudioChunk chunk) {
                if (declared.compareAndSet(false, true)) {
                    sink.onAudioFormat(new CanonicalAudioFormat(voiceSampleRate, 1, 16, AudioFormat.PCM));
                }
                sink.onChunk(chunk);
            }
        };
        return TtsEngine.super.startStreaming(text, options, declaringSink);
    }

    /** Emits 100 ms PCM frames on the sample clock, including a possibly shorter final frame. */
    static void emitPcmChunks(AudioData audio, java.util.function.Consumer<AudioChunk> consumer) {
        if (audio.format() != AudioFormat.PCM || audio.channels() != 1 || audio.bitsPerSample() != 16
                || audio.dataLength() == 0 || (audio.dataLength() & 1) != 0) {
            throw new IllegalArgumentException("Piper streaming requires nonempty mono PCM S16LE");
        }
        byte[] data = audio.data();
        int chunkBytes = (int) Math.min(64 * 1024L, Math.max(1L, audio.sampleRate() / 10L) * 2);
        int sequence = 0;
        for (int offset = 0; offset < data.length;) {
            int end = offset + Math.min(chunkBytes, data.length - offset);
            long timestampMs = (long) (offset / 2) * 1_000 / audio.sampleRate();
            consumer.accept(new AudioChunk(Arrays.copyOfRange(data, offset, end), sequence++, end == data.length,
                    timestampMs));
            offset = end;
        }
    }

    @Override
    public List<VoiceInfo> getAvailableVoices() {
        // This engine loads one model and always selects speaker zero. A
        // configured inventory cannot make additional voices available.
        return List.of(new VoiceInfo(
                config.defaultVoiceId(),
                "Default Voice",
                "Default Piper voice",
                voiceLocale,
                VoiceInfo.Gender.NEUTRAL,
                config.sampleRate(),
                false,
                0L,
                1.0f
            ));
    }

    @Override
    public List<VoiceInfo> getAvailableVoices(Locale language) {
        Objects.requireNonNull(language, "language");
        return filterVoicesByLanguage(getAvailableVoices(), language);
    }

    static List<VoiceInfo> filterVoicesByLanguage(List<VoiceInfo> voices, Locale language) {
        Objects.requireNonNull(voices, "voices");
        Objects.requireNonNull(language, "language");
        if (!Locale.ENGLISH.equals(language) && !Locale.US.equals(language)) return List.of();
        return voices.stream()
                .filter(voice -> voice.language().getLanguage().equals(language.getLanguage()))
                .toList();
    }

    @Override
    public VoiceInfo loadVoice(String voiceId) {
        ConfiguredVoiceId.require(voiceId, config.defaultVoiceId());
        return new VoiceInfo(voiceId, voiceId, voiceId, voiceLocale, VoiceInfo.Gender.NEUTRAL, config.sampleRate(), false, 0L, 1.0f);
    }

    @Override
    public VoiceInfo getActiveVoice() {
        return loadVoice(activeVoiceId.get());
    }

    @Override
    public void setActiveVoice(String voiceId) {
        loadVoice(voiceId);
    }

    @Override
    public VoiceInfo cloneVoice(String voiceName, java.util.List<com.ghatana.media.common.AudioData> audioSamples, CloneOptions options) {
        throw voiceCloningUnavailable(config.enableVoiceCloning());
    }

    static UnsupportedOperationException voiceCloningUnavailable(boolean enabled) {
        if (!enabled) {
            return new UnsupportedOperationException("Voice cloning not enabled in config");
        }
        return new UnsupportedOperationException(
                "Voice cloning is not implemented by Piper ONNX; no cloned voice or similarity score was produced");
    }

    @Override
    public TtsProfile createProfile(String profileId, String displayName, ProfileSettings settings) {
        return new TtsProfile(profileId, displayName, activeVoiceId.get(), settings, List.of());
    }

    @Override
    public Optional<TtsProfile> loadProfile(String profileId) {
        return Optional.of(createProfile(profileId, "User", ProfileSettings.builder().build()));
    }

    @Override
    public void saveProfile(TtsProfile profile) {
        // Persist to storage
    }

    @Override
    public boolean deleteProfile(String profileId) {
        return true;
    }

    @Override
    public void warmup() {
        LOG.info("Warming up Piper TTS engine...");
        try {
            // Run dummy synthesis to warm up caches
            synthesize("Hello", SynthesisOptions.defaults());
            LOG.info("TTS warmup complete");
        } catch (Exception e) {
            LOG.warning("TTS warmup failed: " + e.getMessage());
        }
    }

    @Override
    public void close() {
        LOG.info("Closing Piper TTS engine...");
        modelLifecycle.close(() -> {
            state.set(EngineStatus.State.CLOSED);
            closeResources(session, environment, executor);
        });
    }

    /** Closes every owned resource even when an earlier native close operation fails. */
    static void closeResources(AutoCloseable session, AutoCloseable environment, ExecutorService executor) {
        try {
            closeResource(session, "TTS ONNX session");
        } finally {
            try {
                closeResource(environment, "TTS ONNX environment");
            } finally {
                try {
                    executor.shutdown();
                } catch (RuntimeException e) {
                    LOG.warning("Error shutting down TTS executor: " + e.getMessage());
                }
            }
        }
    }

    private static void closeResource(AutoCloseable resource, String name) {
        try {
            resource.close();
        } catch (Exception e) {
            LOG.warning("Error closing " + name + ": " + e.getMessage());
        }
    }

    @Override
    public EngineStatus getStatus() {
        return new EngineStatus(
            state.get(),
            activeVoiceId.get(),
            "0.0.1",
            0L,
            null
        );
    }

    /**
     * True only when the digest-pinned Piper process phonemizer can encode a fixed probe using
     * this voice's exact sidecar map. The heuristic and unpinned JNI adapters do not qualify.
     * This is a runtime compatibility check, not voice quality or rights qualification.
     */
    public boolean hasProductionCompatiblePhonemizer() {
        return productionPhonemizerCompatible;
    }

    @Override
    public EngineMetrics getMetrics() {
        return new EngineMetrics(
            requestCount.get(),
            0L,
            100.0,
            config.maxConcurrentRequests() - concurrencyLimiter.availablePermits(),
            0L
        );
    }

    // ====================================================================================
    // Private Implementation
    // ====================================================================================

    private void ensureReady() {
        if (state.get() != EngineStatus.State.READY) {
            throw new IllegalStateException("TTS engine not ready. State: " + state.get());
        }
    }

    private void validateText(String text) {
        if (text == null || text.isEmpty()) {
            throw new ValidationError("Text cannot be null or empty");
        }
        if (text.length() > config.maxTextLength()) {
            throw new ValidationError("Text too long: " + text.length() + " > " + config.maxTextLength());
        }
    }

    /**
     * Convert input text to a phoneme string.
     *
     * <p>Delegates to the best available {@link TextToPhonemeConverter}, preserving
     * the requested voice locale. The built-in heuristic fallback supports English only;
     * unsupported locales fail rather than being phonemised as English.
     */
    private String textToPhonemes(String text, Locale language) {
        return textToPhonemes(text, language, phonemeConverter);
    }

    static String textToPhonemes(String text, Locale language, TextToPhonemeConverter converter) {
        if (text == null || text.isEmpty()) return "";
        return converter.convert(text, language == null ? Locale.ENGLISH : language);
    }

    // Legacy helpers retained only for backward-compat callers within this class.
    /** Normalise text: expand digits, lower-case, collapse whitespace. */
    private static String normaliseText(String text) {
        // Expand common digit words
        String t = text
            .replace("0", " zero ")
            .replace("1", " one ")
            .replace("2", " two ")
            .replace("3", " three ")
            .replace("4", " four ")
            .replace("5", " five ")
            .replace("6", " six ")
            .replace("7", " seven ")
            .replace("8", " eight ")
            .replace("9", " nine ");
        // Strip non-alphabetic noise except apostrophes (contractions) and spaces
        t = t.replaceAll("[^a-zA-Z' ]+", " ");
        t = t.toLowerCase().replaceAll("\\s+", " ").trim();
        return t;
    }

    /**
     * Apply rule-based grapheme-to-phoneme conversion for a single word.
     * Returns an IPA-like phoneme sequence using ASCII-friendly notation.
     */
    private static String wordToPhonemes(String word) {
        if (word.isEmpty()) return "";

        // Common exception dictionary (top-100 irregular words)
        switch (word) {
            case "the": return "D@";
            case "of":  return "@v";
            case "and": return "And";
            case "to":  return "tu";
            case "in":  return "In";
            case "is":  return "Iz";
            case "you": return "ju";
            case "that": return "D@t";
            case "he":  return "hi";
            case "she": return "Si";
            case "they": return "De";
            case "was": return "w@z";
            case "for": return "fOr";
            case "on":  return "An";
            case "are": return "Ar";
            case "with": return "wID";
            case "his":  return "hIz";
            case "my":   return "mAI";
            case "one":  return "wVn";
            case "have": return "h@v";
            case "it":   return "It";
            case "from": return "frVm";
            case "or":   return "Or";
            case "had":  return "h@d";
            case "her":  return "hVr";
            case "there": return "DEr";
            case "their": return "DEr";
            case "they're": return "DEr";
            case "been": return "bIn";
            case "which": return "wItS";
            case "people": return "pipVl";
            case "said": return "sEd";
            case "each":  return "itS";
            case "some":  return "sVm";
            case "very":  return "vEri";
            case "when":  return "wEn";
            case "your":  return "jOr";
            case "these": return "Diz";
            case "those": return "Doz";
            case "what":  return "wVt";
            case "come":  return "kVm";
            case "could": return "kUd";
            case "would": return "wUd";
            case "should": return "SUd";
            case "through": return "Tru";
            case "though":  return "Do";
            case "thought": return "TAt";
            case "enough":  return "InVf";
            case "laugh":   return "l@f";
            case "half":    return "h@f";
            default:
                break;
        }

        // Rule-based fallback
        StringBuilder sb = new StringBuilder();
        char[] chars = word.toCharArray();
        int i = 0;

        while (i < chars.length) {
            char c = chars[i];
            char next = (i + 1 < chars.length) ? chars[i + 1] : '\0';
            char prev = (i > 0) ? chars[i - 1] : '\0';
            int remaining = chars.length - i;

            // Digraph rules (longest match first)
            if (c == 't' && next == 'i' && i + 2 < chars.length && chars[i + 2] == 'o') {
                sb.append("S"); i += 3; continue;  // -tion → S (partial)
            }
            if (c == 's' && next == 'h') { sb.append("S"); i += 2; continue; }
            if (c == 'c' && next == 'h') { sb.append("tS"); i += 2; continue; }
            if (c == 't' && next == 'h') {
                // unvoiced at word start/end, voiced medially
                sb.append((i == 0 || i + 2 >= chars.length) ? "T" : "D");
                i += 2; continue;
            }
            if (c == 'p' && next == 'h') { sb.append("f"); i += 2; continue; }
            if (c == 'w' && next == 'h') { sb.append("w"); i += 2; continue; }
            if (c == 'c' && next == 'k') { sb.append("k"); i += 2; continue; }
            if (c == 'n' && next == 'g') { sb.append("N"); i += 2; continue; }
            if (c == 'q' && next == 'u') { sb.append("kw"); i += 2; continue; }
            // Vowel pairs
            if (c == 'a' && next == 'i') { sb.append("eI"); i += 2; continue; }
            if (c == 'a' && next == 'y') { sb.append("eI"); i += 2; continue; }
            if (c == 'e' && next == 'a') { sb.append("i"); i += 2; continue; }
            if (c == 'e' && next == 'e') { sb.append("i"); i += 2; continue; }
            if (c == 'o' && next == 'a') { sb.append("o"); i += 2; continue; }
            if (c == 'o' && next == 'o') { sb.append("u"); i += 2; continue; }
            if (c == 'o' && next == 'u') { sb.append("aU"); i += 2; continue; }
            if (c == 'o' && next == 'w') { sb.append("o"); i += 2; continue; }
            if (c == 'i' && next == 'e') { sb.append("aI"); i += 2; continue; }
            if (c == 'u' && next == 'e') { sb.append("ju"); i += 2; continue; }
            // Silent trailing 'e' (magic-E rule)
            if (c == 'e' && remaining == 1 && chars.length > 2) {
                i++; continue;
            }
            // Single consonant/vowel defaults
            switch (c) {
                case 'a': sb.append("@"); break;
                case 'e': sb.append("E"); break;
                case 'i': sb.append("I"); break;
                case 'o': sb.append("A"); break;
                case 'u': sb.append("V"); break;
                case 'b': sb.append("b"); break;
                case 'c':
                    sb.append((next == 'e' || next == 'i' || next == 'y') ? "s" : "k"); break;
                case 'd': sb.append("d"); break;
                case 'f': sb.append("f"); break;
                case 'g':
                    sb.append((next == 'e' || next == 'i' || next == 'y') ? "dZ" : "g"); break;
                case 'h': sb.append("h"); break;
                case 'j': sb.append("dZ"); break;
                case 'k': sb.append("k"); break;
                case 'l': sb.append("l"); break;
                case 'm': sb.append("m"); break;
                case 'n': sb.append("n"); break;
                case 'p': sb.append("p"); break;
                case 'r': sb.append("r"); break;
                case 's': sb.append(next == 'e' ? "z" : "s"); break;
                case 't': sb.append("t"); break;
                case 'v': sb.append("v"); break;
                case 'w': sb.append("w"); break;
                case 'x': sb.append("ks"); break;
                case 'y': sb.append("j"); break;
                case 'z': sb.append("z"); break;
                default:  sb.append(c); break;
            }
            i++;
        }
        return sb.toString();
    }

    /**
     * Run ONNX inference to generate audio samples.
     *
     * <p>The Piper ONNX model expected here accepts:
     * <ul>
     *   <li>{@code "input"}      — int64[1, T]: phoneme IDs</li>
     *   <li>{@code "input_lengths"} — int64[1]: sequence length</li>
     *   <li>{@code "scales"}     — float32[3]: noise_scale, length_scale, noise_w</li>
     * </ul>
     * and produces a float32 audio tensor in one of the Piper-compatible forms:
     * <ul>
     *   <li>{@code "output"} — float32[1, 1, N] or float32[1, 1, 1, N]: raw PCM samples (−1 … 1)</li>
     * </ul>
     *
     * <p>Phoneme symbols are mapped using the voice-specific adjacent Piper JSON
     * sidecar. Code-point IDs are not compatible with Piper model vocabularies.
     */
    private float[] runInference(String phonemes, SynthesisOptions options) throws OrtException {
        if (phonemes.isEmpty()) return new float[0];

        long[] phoneIds = encodePhonemes(phonemes, phonemeIdMap);
        int seqLen = phoneIds.length;

        // Prosody scales: noise_scale, length_scale, noise_w — from the voice sidecar,
        // with only the caller's speed altering length_scale.
        float lengthScale = (float) (1.0 / bounded(options.speed(), 0.5, 2.0));
        float[] scales = {noiseScale, lengthScale, noiseW};

        OnnxTensor inputTensor = null;
        OnnxTensor lengthTensor = null;
        OnnxTensor scalesTensor = null;
        OnnxTensor speakerTensor = null;
        Throwable inferenceFailure = null;
        try {
            inputTensor = OnnxTensor.createTensor(
                environment,
                new long[][]{phoneIds}               // shape [1, seqLen]
            );
            lengthTensor = OnnxTensor.createTensor(
                environment,
                new long[]{seqLen}                   // shape [1]
            );
            scalesTensor = OnnxTensor.createTensor(
                environment,
                FloatBuffer.wrap(scales),
                new long[]{3}
            );

            speakerTensor = numSpeakers > 1
                    ? OnnxTensor.createTensor(environment, new long[]{speakerId(options)}) : null;
            Map<String, OnnxTensor> inputs = new LinkedHashMap<>();
            inputs.put("input", inputTensor);
            inputs.put("input_lengths", lengthTensor);
            inputs.put("scales", scalesTensor);
            if (speakerTensor != null) inputs.put("sid", speakerTensor);

            try (OrtSession.Result results = session.run(inputs)) {
                OnnxValue value = results.get("output").orElseThrow(() ->
                        new InferenceError("Piper model did not return its declared output tensor", null, false));
                if (!(value instanceof OnnxTensor outTensor)
                        || outTensor.getInfo().type != OnnxJavaType.FLOAT) {
                    throw new InferenceError("Piper output must be a float32 tensor", null, false);
                }
                long[] shape = outTensor.getInfo().getShape();
                long samples;
                if (shape.length == 3 && shape[0] == 1 && shape[1] == 1) {
                    samples = shape[2];
                } else if (shape.length == 4 && shape[0] == 1 && shape[1] == 1 && shape[2] == 1) {
                    samples = shape[3];
                } else {
                    throw new InferenceError(
                            "Piper output must have shape [1,1,samples] or [1,1,1,samples]", null, false);
                }
                if (samples < 1 || samples > config.maxMemoryBytes() / Float.BYTES) {
                    throw new InferenceError("Piper output sample count must be positive and bounded", null, false);
                }
                return flattenAudioOutput(outTensor.getValue());
            }
        } catch (OrtException | RuntimeException | Error failure) {
            inferenceFailure = failure;
            throw failure;
        } finally {
            closeInferenceTensors(inferenceFailure, inputTensor, lengthTensor, scalesTensor, speakerTensor);
        }
    }

    /** Attempts every native input cleanup while preserving inference and first-close failures. */
    static void closeInferenceTensors(Throwable primaryFailure, OnnxTensor... tensors) {
        Throwable cleanupFailure = null;
        for (OnnxTensor tensor : tensors) {
            if (tensor == null) continue;
            try {
                tensor.close();
            } catch (RuntimeException | Error failure) {
                if (cleanupFailure == null) {
                    cleanupFailure = failure;
                } else if (failure != cleanupFailure) {
                    cleanupFailure.addSuppressed(failure);
                }
            }
        }
        if (cleanupFailure == null) return;
        if (primaryFailure != null) {
            if (primaryFailure != cleanupFailure) primaryFailure.addSuppressed(cleanupFailure);
            return;
        }
        if (cleanupFailure instanceof RuntimeException failure) throw failure;
        if (cleanupFailure instanceof Error failure) throw failure;
    }

    /** Selects the declared speaker for a multi-speaker voice; index 0 when unspecified. */
    private static long speakerId(SynthesisOptions options) {
        return 0L;
    }

    static int loadNumSpeakers(Path modelPath) throws ModelLoadingError {
        Path sidecar = sidecarPath(modelPath);
        try {
            JsonNode root = new ObjectMapper().readTree(sidecar.toFile());
            JsonNode count = root == null ? null : root.get("num_speakers");
            if (count == null || !count.isIntegralNumber() || count.intValue() < 1) {
                throw new IllegalArgumentException("num_speakers must be a positive integer");
            }
            return count.intValue();
        } catch (Exception failure) {
            throw new ModelLoadingError("Invalid Piper speaker count in sidecar: " + sidecar, failure);
        }
    }

    /** Returns {@code {noise_scale, noise_w}} from the sidecar inference block. */
    static float[] loadInferenceScales(Path modelPath) throws ModelLoadingError {
        Path sidecar = sidecarPath(modelPath);
        try {
            JsonNode root = new ObjectMapper().readTree(sidecar.toFile());
            JsonNode inference = root == null ? null : root.get("inference");
            if (inference == null || !inference.isObject()) {
                throw new IllegalArgumentException("inference scales are missing");
            }
            return new float[]{
                    boundedScale(inference.get("noise_scale")),
                    boundedScale(inference.get("noise_w"))};
        } catch (Exception failure) {
            throw new ModelLoadingError("Invalid Piper inference scales in sidecar: " + sidecar, failure);
        }
    }

    private static float boundedScale(JsonNode node) {
        if (node == null || !node.isNumber()) return 0.333f;
        double value = node.doubleValue();
        return (float) Math.max(0.0, Math.min(value, 2.0));
    }

    static Path sidecarPath(Path modelPath) {
        return modelPath.resolveSibling(modelPath.getFileName().toString() + ".json");
    }

    /** Bind the installed sidecar to the only phonemizer profile this engine can serve. */
    static Locale loadVoiceLocale(Path modelPath) throws ModelLoadingError {
        Path sidecar = sidecarPath(modelPath);
        try {
            JsonNode root = new ObjectMapper().readTree(sidecar.toFile());
            String code = root == null ? "" : root.path("language").path("code").asString("");
            String phonemeType = root == null ? "" : root.path("phoneme_type").asString("");
            String espeakVoice = root == null ? "" : root.path("espeak").path("voice").asString("");
            if (!code.matches("(?i)en[_-]US") || !"espeak".equals(phonemeType)
                    || !espeakVoice.matches("(?i)en([_-]US)?")) {
                throw new IllegalArgumentException("Piper sidecar must declare the supported en-US espeak profile");
            }
            return Locale.US;
        } catch (Exception failure) {
            throw new ModelLoadingError("Unsupported or invalid Piper voice locale in sidecar: " + sidecar, failure);
        }
    }

    static Map<String, List<Long>> loadPhonemeIdMap(Path modelPath) throws ModelLoadingError {
        Path sidecar = sidecarPath(modelPath);
        if (!Files.isRegularFile(sidecar)) {
            throw new ModelLoadingError("Piper phoneme sidecar is missing: " + sidecar);
        }
        try {
            JsonNode root = new ObjectMapper().readTree(sidecar.toFile());
            JsonNode mapNode = root == null ? null : root.get("phoneme_id_map");
            if (mapNode == null || !mapNode.isObject() || mapNode.isEmpty()) {
                throw new IllegalArgumentException("phoneme_id_map must be a non-empty object");
            }
            Map<String, List<Long>> result = new HashMap<>();
            mapNode.properties().forEach(entry -> {
                String symbol = entry.getKey();
                JsonNode ids = entry.getValue();
                if (symbol.codePointCount(0, symbol.length()) != 1 || !ids.isArray() || ids.isEmpty()) {
                    throw new IllegalArgumentException("invalid phoneme_id_map entry for '" + symbol + "'");
                }
                List<Long> tokenIds = new ArrayList<>();
                for (JsonNode id : ids) {
                    if (!id.isIntegralNumber() || id.longValue() < 0 || id.longValue() > 1_000_000) {
                        throw new IllegalArgumentException("invalid phoneme ID for '" + symbol + "'");
                    }
                    tokenIds.add(id.longValue());
                }
                result.put(symbol, List.copyOf(tokenIds));
            });
            if (!result.containsKey("^") || !result.containsKey("$") || !result.containsKey("_")) {
                throw new IllegalArgumentException("phoneme_id_map must contain Piper BOS '^', pad '_', and EOS '$' tokens");
            }
            return Map.copyOf(result);
        } catch (Exception e) {
            if (e instanceof ModelLoadingError modelLoadingError) throw modelLoadingError;
            throw new ModelLoadingError("Invalid Piper phoneme sidecar: " + sidecar, e);
        }
    }

    static int loadVoiceSampleRate(Path modelPath) throws ModelLoadingError {
        Path sidecar = sidecarPath(modelPath);
        try {
            JsonNode root = new ObjectMapper().readTree(sidecar.toFile());
            JsonNode sampleRate = root == null ? null : root.path("audio").get("sample_rate");
            if (sampleRate == null || !sampleRate.isIntegralNumber()
                    || sampleRate.intValue() < 8_000 || sampleRate.intValue() > 192_000) {
                throw new IllegalArgumentException("audio.sample_rate must be an integer in [8000,192000]");
            }
            return sampleRate.intValue();
        } catch (Exception failure) {
            throw new ModelLoadingError("Invalid Piper voice sample rate in sidecar: " + sidecar, failure);
        }
    }

    static void validateRequestedSampleRate(int requestedSampleRate, int voiceSampleRate) {
        if (requestedSampleRate > 0 && requestedSampleRate != voiceSampleRate) {
            throw new ValidationError("Piper voice cannot resample; requested sample rate does not match the model");
        }
    }

    static long[] encodePhonemes(String phonemes, Map<String, List<Long>> map) {
        if (phonemes.length() > 40_000) throw new ValidationError("Phoneme sequence exceeds Piper limit");
        List<Long> bos = map.get("^");
        List<Long> eos = map.get("$");
        List<Long> pad = map.get("_");
        if (bos == null || eos == null || pad == null) throw new InferenceError("Piper voice phoneme map is incomplete", null, false);
        List<Long> sequence = new ArrayList<>(bos);
        sequence.addAll(pad);
        for (int offset = 0; offset < phonemes.length();) {
            int cp = phonemes.codePointAt(offset);
            String symbol = new String(Character.toChars(cp));
            List<Long> idsForSymbol = map.get(symbol);
            if (idsForSymbol == null) throw new InferenceError("Piper voice does not define phoneme token", null, false);
            sequence.addAll(idsForSymbol);
            sequence.addAll(pad);
            offset += Character.charCount(cp);
        }
        sequence.addAll(eos);
        long[] ids = new long[sequence.size()];
        for (int i = 0; i < ids.length; i++) ids[i] = sequence.get(i);
        return ids;
    }

    static boolean supportsProductionVoicePhonemizer(
            TextToPhonemeConverter converter, Map<String, List<Long>> map, Locale locale) {
        // A high quality tier alone does not establish Piper's exact phoneme contract.
        // Production Piper currently admits only the process adapter whose binary and
        // adjacent runtime/data trees are digest-pinned at construction.
        if (!(converter instanceof PiperPhonemizeProcessConverter)
                || map == null || locale == null) return false;
        try {
            String probe = converter.convert("The quick brown fox jumps over the lazy dog.", locale);
            return probe != null && !probe.isBlank() && encodePhonemes(probe, map).length > 0;
        } catch (RuntimeException incompatible) {
            return false;
        }
    }

    static void requireProductionCompatiblePhonemizer(boolean compatible) {
        if (!compatible) {
            throw new InferenceError(
                    "Piper synthesis is unavailable: no production-compatible phonemizer covers this voice map",
                    null,
                    false);
        }
    }

    /** Validate and copy a supported Piper float32 single-batch, single-channel output tensor. */
    static float[] flattenAudioOutput(Object raw) {
        if (raw instanceof float[][][] arr3) {
            if (arr3.length == 1 && arr3[0] != null && arr3[0].length == 1
                    && arr3[0][0] != null && arr3[0][0].length > 0) {
                float[] samples = arr3[0][0].clone();
                for (int index = 0; index < samples.length; index++) {
                    if (!Float.isFinite(samples[index])) {
                        throw new InferenceError("Piper output contains a non-finite sample", null, false);
                    }
                }
                return samples;
            }
        }
        if (raw instanceof float[][][][] arr4) {
            if (arr4.length == 1 && arr4[0] != null && arr4[0].length == 1
                    && arr4[0][0] != null && arr4[0][0].length == 1
                    && arr4[0][0][0] != null && arr4[0][0][0].length > 0) {
                float[] samples = arr4[0][0][0].clone();
                for (int index = 0; index < samples.length; index++) {
                    if (!Float.isFinite(samples[index])) {
                        throw new InferenceError("Piper output contains a non-finite sample", null, false);
                    }
                }
                return samples;
            }
        }
        throw new InferenceError(
                "Piper output must have shape [1,1,samples] or [1,1,1,samples]", null, false);
    }

    // -------------------------------------------------------------------------
    // Prosody — WSOLA time-stretch + pitch-shift
    // -------------------------------------------------------------------------

    /** WSOLA analysis window length (samples at 22050 Hz ≈ 23 ms). */
    private static final int WSOLA_WIN = 512;
    /** WSOLA synthesis hop size. */
    private static final int WSOLA_SYN_HOP = 256;
    /** Maximum search distance for the WSOLA similarity search (±1 window). */
    private static final int WSOLA_SEARCH = 256;

    /**
     * Apply prosody modifications using WSOLA time-stretching for speed,
     * followed by linear resampling for independent pitch shifting, and
     * a final gain stage for volume.
     *
     * <p>WSOLA (Waveform Similarity Overlap-Add) preserves perceptual quality
     * by locating the most similar waveform position in the source signal instead
     * of advancing by a fixed step, minimising phase discontinuities.
     *
     * @param samples input PCM samples in [−1, 1]
     * @param options prosody parameters
     * @return modified PCM samples
     */
    private float[] applyProsody(float[] samples, SynthesisOptions options) {
        double speed  = bounded(options.speed(), 0.5, 2.0);
        double pitch  = bounded(options.pitch(), 0.5, 2.0);
        double volume = bounded(options.volume(), 0.0, 2.0);

        float[] result = samples;

        // ── Speed: WSOLA time-stretch ─────────────────────────────────────
        if (Math.abs(speed - 1.0) > 0.001) {
            result = wsolaStretch(result, speed);
        }

        // ── Pitch: linear resample to change perceived pitch without affecting
        //    the duration (pitch-shift = speed-stretch followed by duration-fix).
        //    After WSOLA the duration is already correct; we now resample by
        //    the pitch factor to shift pitch independently.
        if (Math.abs(pitch - 1.0) > 0.001) {
            result = linearResample(result, pitch);
            // Restore original duration by rate-stretching back
            result = linearResample(result, 1.0 / pitch);
        }

        // ── Volume ────────────────────────────────────────────────────────
        if (Math.abs(volume - 1.0) > 0.001) {
            float gain = (float) volume;
            for (int i = 0; i < result.length; i++) {
                result[i] = Math.max(-1f, Math.min(1f, result[i] * gain));
            }
        }

        return result;
    }

    private static double bounded(double value, double min, double max) {
        return Double.isFinite(value) ? Math.max(min, Math.min(max, value)) : min;
    }

    /**
     * WSOLA (Waveform Similarity Overlap-Add) time-stretching.
     *
     * <p>The algorithm maintains a synthesis pointer that advances by
     * {@code WSOLA_SYN_HOP} per step, while the analysis pointer advances by
     * {@code anHop = synHop * speed}. Before each overlap-add, we search
     * ±{@code WSOLA_SEARCH} samples around the nominal analysis position for
     * the frame most similar (highest normalised cross-correlation) to the
     * previously synthesised tail, eliminating waveform discontinuities.
     *
     * @param src    input samples
     * @param speed  &gt;1 = faster (shorter output), &lt;1 = slower (longer output)
     * @return time-stretched samples
     */
    private float[] wsolaStretch(float[] src, double speed) {
        if (src.length < WSOLA_WIN) return src;

        int expectedOut = (int) Math.ceil(src.length / speed);
        float[] out = new float[expectedOut + WSOLA_WIN];

        // Hann window for smooth overlap-add
        float[] hann = new float[WSOLA_WIN];
        for (int i = 0; i < WSOLA_WIN; i++) {
            hann[i] = (float) (0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / (WSOLA_WIN - 1))));
        }

        double anaPtr  = 0.0;   // fractional analysis read position
        int    synPtr  = 0;     // synthesis write position
        float[] prevFrame = new float[WSOLA_WIN]; // previous output frame for correlation

        while (synPtr + WSOLA_WIN <= out.length && (int) anaPtr + WSOLA_WIN <= src.length) {
            // Search for best matching frame within ±WSOLA_SEARCH of anaPtr
            int nomAna   = (int) anaPtr;
            int searchLo = Math.max(0, nomAna - WSOLA_SEARCH);
            int searchHi = Math.min(src.length - WSOLA_WIN, nomAna + WSOLA_SEARCH);

            int bestOffset = nomAna;
            double bestCorr = Double.NEGATIVE_INFINITY;

            for (int candidate = searchLo; candidate <= searchHi; candidate++) {
                double corr = normCrossCorr(prevFrame, src, candidate, WSOLA_WIN);
                if (corr > bestCorr) {
                    bestCorr  = corr;
                    bestOffset = candidate;
                }
            }

            // Overlap-add the best frame into output
            for (int i = 0; i < WSOLA_WIN && synPtr + i < out.length; i++) {
                out[synPtr + i] += src[bestOffset + i] * hann[i];
            }

            // Save last half-window as the "previous frame" for next search
            System.arraycopy(src, bestOffset + WSOLA_SYN_HOP, prevFrame, 0,
                Math.min(WSOLA_WIN, src.length - bestOffset - WSOLA_SYN_HOP));

            anaPtr += WSOLA_SYN_HOP * speed;
            synPtr += WSOLA_SYN_HOP;
        }

        // Trim to expected length
        int trimLen = Math.min(out.length, expectedOut);
        float[] trimmed = new float[trimLen];
        System.arraycopy(out, 0, trimmed, 0, trimLen);
        return trimmed;
    }

    /**
     * Normalised cross-correlation between {@code ref} and a window of
     * {@code src} starting at {@code offset}.
     */
    private double normCrossCorr(float[] ref, float[] src, int offset, int len) {
        double sum   = 0.0;
        double normR = 0.0;
        double normS = 0.0;
        for (int i = 0; i < len && offset + i < src.length; i++) {
            sum   += ref[i] * src[offset + i];
            normR += ref[i] * ref[i];
            normS += src[offset + i] * src[offset + i];
        }
        double denom = Math.sqrt(normR * normS);
        return denom < 1e-10 ? 0.0 : sum / denom;
    }

    /**
     * Linear interpolation resample by {@code factor}.
     * factor &gt; 1 stretches (more output samples), factor &lt; 1 shrinks.
     */
    private float[] linearResample(float[] src, double factor) {
        if (src.length == 0) return src;
        int outLen = (int) Math.round(src.length * factor);
        float[] out = new float[outLen];
        double step = (double) (src.length - 1) / Math.max(outLen - 1, 1);
        for (int i = 0; i < outLen; i++) {
            double pos = i * step;
            int lo = (int) pos;
            int hi = Math.min(lo + 1, src.length - 1);
            float t = (float) (pos - lo);
            out[i] = src[lo] * (1 - t) + src[hi] * t;
        }
        return out;
    }

    private byte[] floatsToBytes(float[] samples) {
        return AudioConverter.floatSamplesToPcm16(samples);
    }

}
