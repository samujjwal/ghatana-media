package com.ghatana.media.stt.engine.native_whisper;

import com.ghatana.media.AudioVideoLibrary;
import com.ghatana.media.common.AudioData;
import com.ghatana.media.common.EngineStatus;
import com.ghatana.media.common.InferenceError;
import com.ghatana.media.config.SttConfig;
import com.ghatana.media.stt.api.TranscriptionOptions;
import com.ghatana.media.stt.api.WordTiming;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;

/** Opt-in checks for the JNI bridge, including model-free and installed-model paths. */
class WhisperJniRuntimeSmokeTest {
    private static final String ENABLED_PROPERTY = "media.whisper.nativeSmoke.enabled";
    private static final String INFERENCE_ENABLED_PROPERTY = "media.whisper.nativeInference.enabled";
    private static final String SPEECH_FIXTURE_ENABLED_PROPERTY = "media.whisper.nativeSpeechFixture.enabled";
    private static final String EXPECTED_SPEECH_TEXT_PROPERTY =
            "media.whisper.nativeSpeechFixture.expectedText";
    private static final String SPEECH_LANGUAGE_PROPERTY = "media.whisper.nativeSpeechFixture.language";
    private static final String REQUIRE_POSITIVE_WORD_TIMINGS_PROPERTY =
            "media.whisper.requirePositiveWordTimings";
    private static final String SPEECH_FIXTURE_ENV = "MEDIA_LOCAL_SPEECH_FIXTURE";
    private static final String DEFAULT_EXPECTED_SPEECH_TEXT = "apple window garden";
    private static final String DEFAULT_SPEECH_LANGUAGE = "en";
    private static final String LARGE_V3_TURBO_SHA256 =
            "1fc70f774d38eb169993ac391eea357ef47c88757ef72ee5943879b7e8e2bc69";
    private static final Set<String> NON_RETRYABLE_TIMESTAMP_ERRORS = Set.of(
            "Native Whisper token alignment cannot separate multiple words in one token",
            "Native Whisper returned an invalid token timestamp",
            "Native Whisper did not timestamp every transcript word",
            "Native Whisper did not return usable word timestamps");
    private static final String ADAPTER_CLASS =
            "com.ghatana.media.stt.engine.native_whisper.WhisperCppAdapter";

    @Test
    void installedLargeV3TurboRunsNativeInferenceAndReleasesContext() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean(INFERENCE_ENABLED_PROPERTY),
                "Set -D" + INFERENCE_ENABLED_PROPERTY + "=true with the built native package and model");

        Path model = localLargeV3TurboPath();
        assertThat(Files.isRegularFile(model)).as("installed Whisper GGML weights").isTrue();
        assertThat(sha256(model)).as("the identity/license-only model manifest weight digest")
                .isEqualTo(LARGE_V3_TURBO_SHA256);

        SttConfig config = SttConfig.builder()
                .modelPath(model)
                .modelId("whisper-large-v3-turbo-dev-jni-smoke")
                .maxConcurrentRequests(1)
                .maxAudioLengthSeconds(30)
                .timeout(Duration.ofMinutes(3))
                .build();
        byte[] oneSecondSilence = new byte[16_000 * Short.BYTES];
        AudioData audio = new AudioData(oneSecondSilence, 16_000, 1, 16);
        TranscriptionOptions options = TranscriptionOptions.builder()
                .language(Locale.ENGLISH)
                .enableTimestamps(false)
                .timeout(Duration.ofMinutes(3))
                .build();
        WhisperCppAdapter adapter = new WhisperCppAdapter(config, new AudioVideoLibrary.LibraryState());
        try {
            var result = adapter.transcribe(audio, options);

            assertThat(result).isNotNull();
            assertThat(result.modelId()).isEqualTo("whisper-large-v3-turbo-dev-jni-smoke");
            assertThat(adapter.getStatus().state()).isEqualTo(EngineStatus.State.READY);

            AtomicReference<Throwable> cancelledFailure = new AtomicReference<>();
            AudioData longSilence = new AudioData(new byte[30 * 16_000 * Short.BYTES], 16_000, 1, 16);
            Thread inference = new Thread(() -> {
                try {
                    adapter.transcribe(longSilence, options);
                } catch (Throwable failure) {
                    cancelledFailure.set(failure);
                }
            }, "whisper-jni-inference-cancellation-smoke");
            inference.setDaemon(true);
            inference.start();

            boolean enteredNativeInference = false;
            long cancellationHandle = 0L;
            long nativeEntryDeadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            while (inference.isAlive() && System.nanoTime() < nativeEntryDeadline) {
                if (cancellationHandle == 0L) cancellationHandle = activeCancellationHandleOrZero(adapter);
                for (StackTraceElement frame : inference.getStackTrace()) {
                    if (frame.isNativeMethod() && frame.getMethodName().equals("whisper_full")) {
                        enteredNativeInference = true;
                        break;
                    }
                }
                if (enteredNativeInference) break;
                Thread.sleep(2L);
            }
            assertThat(cancellationHandle).as("transcribe registered its native cancellation token").isPositive();
            if (enteredNativeInference) Thread.sleep(25L);
            inference.interrupt();
            inference.join(Duration.ofSeconds(60).toMillis());

            assertThat(enteredNativeInference).as("the cancellation request entered the native inference call").isTrue();
            assertThat(inference.isAlive()).as("native cancellation releases the inference thread").isFalse();
            assertThat(cancelledFailure.get()).isInstanceOf(InferenceError.class);
            InferenceError cancellation = (InferenceError) cancelledFailure.get();
            assertThat(cancellation.getMessage()).contains("Transcription interrupted");
            assertThat(cancellation.isRetryable()).isTrue();
            assertThat(adapter.getStatus().state()).isEqualTo(EngineStatus.State.READY);

            long staleCancellationHandle = cancellationHandle;
            Method nativeCancel = nativeMethod(WhisperCppAdapter.class, "whisper_cancel", long.class);
            assertThatThrownBy(() -> nativeCancel.invoke(null, staleCancellationHandle))
                    .isInstanceOf(InvocationTargetException.class)
                    .hasCauseInstanceOf(IllegalArgumentException.class);

            var recovered = adapter.transcribe(audio, options);
            assertThat(recovered).isNotNull();
            assertThat(adapter.getStatus().state()).isEqualTo(EngineStatus.State.READY);
        } finally {
            adapter.close();
        }
        assertThat(adapter.getStatus().state()).isEqualTo(EngineStatus.State.CLOSED);
        assertThat(activeCancellationHandleOrZero(adapter))
                .as("closing the cancellation/retry adapter releases every cancellation handle")
                .isZero();

        for (int cycle = 1; cycle <= 2; cycle++) {
            WhisperCppAdapter sequentialAdapter = new WhisperCppAdapter(config, new AudioVideoLibrary.LibraryState());
            try {
                assertThat(sequentialAdapter.getStatus().state()).isEqualTo(EngineStatus.State.READY);
                var sequentialResult = sequentialAdapter.transcribe(audio, options);
                assertThat(sequentialResult).isNotNull();
                assertThat(sequentialResult.modelId()).isEqualTo("whisper-large-v3-turbo-dev-jni-smoke");
                assertThat(sequentialAdapter.getStatus().state()).isEqualTo(EngineStatus.State.READY);
                assertThat(activeCancellationHandleOrZero(sequentialAdapter))
                        .as("sequential context %s has released its completed inference cancellation handle", cycle)
                        .isZero();
            } finally {
                sequentialAdapter.close();
            }
            assertThat(sequentialAdapter.getStatus().state()).isEqualTo(EngineStatus.State.CLOSED);
            assertThat(activeCancellationHandleOrZero(sequentialAdapter))
                    .as("sequential context %s closes without active cancellation handles", cycle)
                    .isZero();
        }
    }

    @Test
    void installedLargeV3TurboTranscribesLocalSpeechAndChecksFailClosedTiming()
            throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean(SPEECH_FIXTURE_ENABLED_PROPERTY),
                "Set -D" + SPEECH_FIXTURE_ENABLED_PROPERTY + "=true with MEDIA_LOCAL_SPEECH_FIXTURE set");

        Path model = localLargeV3TurboPath();
        assertThat(Files.isRegularFile(model)).as("installed Whisper GGML weights").isTrue();
        assertThat(sha256(model)).as("the identity/license-only model manifest weight digest")
                .isEqualTo(LARGE_V3_TURBO_SHA256);

        checkLocalSpeech(model, "whisper-large-v3-turbo-dev-speech-fixture");
    }

    @Test
    void exportedTinyTranscribesLocalSpeechAndChecksFailClosedTiming() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("media.whisper.tinySpeechFixture.enabled"),
                "Enable only for a private local Whisper tiny export and synthetic WAV");
        String configured = System.getenv("MEDIA_WHISPER_TINY_GGML");
        assertThat(configured).as("MEDIA_WHISPER_TINY_GGML").isNotBlank();
        Path model = Path.of(configured).toAbsolutePath().normalize();
        assertThat(Files.isRegularFile(model, java.nio.file.LinkOption.NOFOLLOW_LINKS)).isTrue();
        assertThat(sha256(model)).as("pinned OpenAI tiny checkpoint exported by whisper.cpp v1.9.6")
                .isEqualTo("a38bcb31dcd68cf7d9a630e2148ccf0656f95ac87c5bcbc4064a689f383b2059");
        checkLocalSpeech(model, "whisper-tiny-dev-speech-fixture");
    }

    private static void checkLocalSpeech(Path model, String modelId) throws Exception {
        String configuredFixture = System.getenv(SPEECH_FIXTURE_ENV);
        assertThat(configuredFixture).as(SPEECH_FIXTURE_ENV).isNotBlank();
        Path fixture = Path.of(configuredFixture).toAbsolutePath().normalize();
        assertThat(Files.isRegularFile(fixture)).as("local speech fixture WAV").isTrue();
        String expectedTranscript = normalizeTranscript(System.getProperty(
                EXPECTED_SPEECH_TEXT_PROPERTY, DEFAULT_EXPECTED_SPEECH_TEXT));
        assertThat(expectedTranscript).as(EXPECTED_SPEECH_TEXT_PROPERTY).isNotBlank();
        assertThat(normalizeTranscript("año")).isNotEqualTo(normalizeTranscript("ano"));
        assertThat(normalizeTranscript("sí")).isNotEqualTo(normalizeTranscript("si"));
        String configuredLanguage = System.getProperty(SPEECH_LANGUAGE_PROPERTY, DEFAULT_SPEECH_LANGUAGE);
        Locale speechLanguage = Locale.forLanguageTag(configuredLanguage);
        assertThat(speechLanguage.getLanguage()).as(SPEECH_LANGUAGE_PROPERTY).isNotBlank();

        AudioData audio = readMonoPcm16Wav(fixture);
        assertThat(audio.duration()).isLessThanOrEqualTo(Duration.ofSeconds(30));
        SttConfig config = SttConfig.builder()
                .modelPath(model)
                .modelId(modelId)
                .maxConcurrentRequests(1)
                .maxAudioLengthSeconds(30)
                .timeout(Duration.ofMinutes(3))
                .build();
        WhisperCppAdapter adapter = new WhisperCppAdapter(config, new AudioVideoLibrary.LibraryState());
        try {
            String normalizedTranscript;
            TranscriptionOptions timestampOptions = TranscriptionOptions.builder()
                    .language(speechLanguage)
                    .enableTimestamps(true)
                    .timeout(Duration.ofMinutes(3))
                    .build();
            try {
                var timestamped = adapter.transcribe(audio, timestampOptions);
                assertThat(timestamped.modelId()).isEqualTo(modelId);
                List<WordTiming> words = timestamped.words();
                assertThat(words).isNotEmpty();
                String normalizedTimedWords = normalizeTranscript(words.stream()
                        .map(WordTiming::word)
                        .collect(Collectors.joining(" ")));
                assertThat(normalizedTimedWords)
                        .as("timestamped words match the known synthetic utterance")
                        .isEqualTo(expectedTranscript);
                double audioDurationSeconds = audio.duration().toNanos() / 1_000_000_000.0;
                double previousStartSeconds = -1.0;
                for (var word : words) {
                    assertThat(word.startSec()).isGreaterThanOrEqualTo(0.0);
                    assertThat(word.startSec()).isGreaterThanOrEqualTo(previousStartSeconds);
                    assertThat(word.endSec()).isGreaterThan(word.startSec());
                    assertThat(word.endSec()).isLessThanOrEqualTo(audioDurationSeconds);
                    previousStartSeconds = word.startSec();
                }
                normalizedTranscript = normalizeTranscript(timestamped.text());
            } catch (InferenceError timingFailure) {
                assertThat(timingFailure.isRetryable()).isFalse();
                assertThat(NON_RETRYABLE_TIMESTAMP_ERRORS).contains(timingFailure.getMessage());
                assertThat(Boolean.getBoolean(REQUIRE_POSITIVE_WORD_TIMINGS_PROPERTY))
                        .as("strict positive word timing mode cannot accept fail-closed error: %s",
                                timingFailure.getMessage())
                        .isFalse();
                TranscriptionOptions textOnlyOptions = TranscriptionOptions.builder()
                        .language(speechLanguage)
                        .enableTimestamps(false)
                        .timeout(Duration.ofMinutes(3))
                        .build();
                var textOnly = adapter.transcribe(audio, textOnlyOptions);
                normalizedTranscript = normalizeTranscript(textOnly.text());
                assertThat(textOnly.modelId()).isEqualTo(modelId);
            }
            assertThat(normalizedTranscript)
                    .as("JNI inference matches the configured synthetic utterance")
                    .isEqualTo(expectedTranscript);
            assertThat(adapter.getStatus().state()).isEqualTo(EngineStatus.State.READY);
        } finally {
            adapter.close();
        }
        assertThat(adapter.getStatus().state()).isEqualTo(EngineStatus.State.CLOSED);
    }

    @Test
    void bridgeHandlesInvalidModelAndContextAndCancellationWithoutInference(@TempDir Path tempDir)
            throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean(ENABLED_PROPERTY),
                "Set -D" + ENABLED_PROPERTY + "=true with the built native package on java.library.path");

        Class<?> adapter = Class.forName(ADAPTER_CLASS);
        Method initFromFile = nativeMethod(adapter, "whisper_init_from_file", String.class);
        Method free = nativeMethod(adapter, "whisper_free", long.class);
        Method full = nativeMethod(adapter, "whisper_full",
                long.class, float[].class, String.class, long.class, boolean.class);
        Method newCancellation = nativeMethod(adapter, "whisper_new_cancellation");
        Method cancel = nativeMethod(adapter, "whisper_cancel", long.class);
        Method freeCancellation = nativeMethod(adapter, "whisper_free_cancellation", long.class);

        long invalidModel = (long) initFromFile.invoke(null, tempDir.resolve("missing-model.bin").toString());
        assertThat(invalidModel).isZero();

        free.invoke(null, 0L);
        try {
            cancel.invoke(null, 0L);
            fail("Expected a zero native cancellation handle to be rejected");
        } catch (InvocationTargetException failure) {
            assertThat(failure.getCause())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("native cancellation handle is required");
        }

        long cancellation = (long) newCancellation.invoke(null);
        assertThat(cancellation).isNotEqualTo(0L);
        try {
            cancel.invoke(null, cancellation);
            try {
                full.invoke(null, 0L, new float[0], "en", cancellation, false);
                fail("Expected a missing native context to be rejected");
            } catch (InvocationTargetException failure) {
                assertThat(failure.getCause())
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("Whisper model context is not initialized");
            }
        } finally {
            freeCancellation.invoke(null, cancellation);
        }
    }

    @Test
    void opaqueHandlesRejectInvalidStaleAndCrossKindUse() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean(ENABLED_PROPERTY),
                "Set -D" + ENABLED_PROPERTY + "=true with the built native package on java.library.path");

        Class<?> adapter = Class.forName(ADAPTER_CLASS);
        Method full = nativeMethod(adapter, "whisper_full",
                long.class, float[].class, String.class, long.class, boolean.class);
        Method free = nativeMethod(adapter, "whisper_free", long.class);
        Method newCancellation = nativeMethod(adapter, "whisper_new_cancellation");
        Method cancel = nativeMethod(adapter, "whisper_cancel", long.class);
        Method freeCancellation = nativeMethod(adapter, "whisper_free_cancellation", long.class);

        long cancellation = (long) newCancellation.invoke(null);
        assertThat(cancellation).isPositive();
        try {
            // Releasing an ID through the other handle kind must not remove it.
            free.invoke(null, cancellation);
            cancel.invoke(null, cancellation);

            // A cancellation ID is not a valid model context ID.
            try {
                full.invoke(null, cancellation, new float[0], "en", cancellation, false);
                fail("Expected a cancellation handle to be rejected as a model context");
            } catch (InvocationTargetException failure) {
                assertThat(failure.getCause())
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("Whisper model context is not initialized");
            }
        } finally {
            freeCancellation.invoke(null, cancellation);
            freeCancellation.invoke(null, cancellation);
            free.invoke(null, cancellation);
        }

        assertThatThrownBy(() -> cancel.invoke(null, cancellation))
                .isInstanceOf(InvocationTargetException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .rootCause()
                .hasMessage("native cancellation handle is required");
        assertThatThrownBy(() -> cancel.invoke(null, Long.MAX_VALUE))
                .isInstanceOf(InvocationTargetException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .rootCause()
                .hasMessage("native cancellation handle is required");

        // Invalid and already-released IDs are harmless on void release calls.
        free.invoke(null, Long.MAX_VALUE);
        freeCancellation.invoke(null, Long.MAX_VALUE);
    }

    private static Method nativeMethod(Class<?> adapter, String name, Class<?>... parameters)
            throws NoSuchMethodException {
        Method method = adapter.getDeclaredMethod(name, parameters);
        method.setAccessible(true);
        return method;
    }

    private static long activeCancellationHandleOrZero(WhisperCppAdapter adapter) throws Exception {
        Field activeField = WhisperCppAdapter.class.getDeclaredField("activeCancellations");
        activeField.setAccessible(true);
        Set<?> active = (Set<?>) activeField.get(adapter);
        if (active.isEmpty()) return 0L;
        assertThat(active).hasSize(1);
        Object cancellation = active.iterator().next();
        Field handleField = cancellation.getClass().getDeclaredField("handle");
        handleField.setAccessible(true);
        long handle = handleField.getLong(cancellation);
        assertThat(handle).isPositive();
        return handle;
    }

    private static Path localLargeV3TurboPath() {
        String configuredRoot = System.getenv("MEDIA_LOCAL_MODEL_ROOT");
        Path root = configuredRoot == null || configuredRoot.isBlank()
                ? Path.of(System.getProperty("user.home"), ".local", "share", "ghatana-media")
                : Path.of(configuredRoot);
        return root.resolve("models/whisper-large-v3-turbo/ggml-large-v3-turbo.bin");
    }

    private static AudioData readMonoPcm16Wav(Path path) throws Exception {
        assertThat(AudioSystem.getAudioFileFormat(path.toFile()).getType())
                .isEqualTo(AudioFileFormat.Type.WAVE);
        try (var input = AudioSystem.getAudioInputStream(path.toFile())) {
            AudioFormat format = input.getFormat();
            assertThat(format.getEncoding()).isEqualTo(AudioFormat.Encoding.PCM_SIGNED);
            int sampleRate = Math.round(format.getSampleRate());
            assertThat(sampleRate).isIn(16_000, 24_000);
            assertThat(format.getSampleRate()).isEqualTo((float) sampleRate);
            assertThat(format.getSampleSizeInBits()).isEqualTo(16);
            assertThat(format.getChannels()).isEqualTo(1);
            assertThat(format.getFrameSize()).isEqualTo(Short.BYTES);
            assertThat(format.getFrameRate()).isEqualTo((float) sampleRate);
            assertThat(format.isBigEndian()).isFalse();

            int frameSize = format.getFrameSize();
            int maximumPcmBytes = 30 * sampleRate * frameSize;
            byte[] pcm = input.readNBytes(maximumPcmBytes + frameSize);
            assertThat(pcm).isNotEmpty();
            assertThat(pcm.length).isLessThanOrEqualTo(maximumPcmBytes);
            assertThat(pcm.length % frameSize).isZero();
            return new AudioData(pcm, sampleRate, 1, 16);
        }
    }

    private static String normalizeTranscript(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{M}\\p{N}]+", " ")
                .trim()
                .replaceAll("\\s+", " ");
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(path)) {
            byte[] buffer = new byte[1024 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
