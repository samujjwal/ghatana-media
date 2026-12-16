package com.ghatana.media;

import com.ghatana.media.common.AudioChunk;
import com.ghatana.media.common.AudioData;
import com.ghatana.media.common.ColorSpace;
import com.ghatana.media.common.EngineStatus;
import com.ghatana.media.common.ImageData;
import com.ghatana.media.common.ImageFormat;
import com.ghatana.media.common.ValidationError;
import com.ghatana.media.capability.MediaCapabilityInventory;
import com.ghatana.media.config.SttConfig;
import com.ghatana.media.config.TtsConfig;
import com.ghatana.media.config.VisionConfig;
import com.ghatana.media.stt.api.SttEngine;
import com.ghatana.media.stt.api.SttEngineFactory;
import com.ghatana.media.stt.api.StreamingSession;
import com.ghatana.media.stt.api.TranscriptionResult;
import com.ghatana.media.stt.api.ModelInfo;
import io.activej.promise.SettablePromise;
import org.mockito.Mockito;
import com.ghatana.media.tts.api.CloneOptions;
import com.ghatana.media.tts.api.SynthesisOptions;
import com.ghatana.media.tts.api.TtsEngine;
import com.ghatana.media.vision.api.DetectionOptions;
import com.ghatana.media.vision.api.VisionEngine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests the library-owned lifecycle and explicit synthetic TTS contract.
 *
 * <p>Real STT, TTS, and Vision provider semantics belong in their provider/module suites. This file
 * deliberately does not treat missing models or fabricated profile/voice behavior as successful
 * production features.
 *
 * @doc.type class
 * @doc.purpose Verifies AudioVideoLibrary ownership and explicit degraded TTS fallback
 * @doc.layer platform
 * @doc.pattern UnitTest
 */
class AudioVideoLibraryTest {

    @TempDir
    Path tempDirectory;

    private AudioVideoLibrary library;

    @Test
    void modelRetirementProtectsPromisesAndOpenStreamsAndInvalidatesOldHandles() {
        var config = SttConfig.builder().modelPath(tempDirectory.resolve("unused.onnx")).build();
        var delegate = Mockito.mock(SttEngine.class);
        var session = Mockito.mock(StreamingSession.class);
        var pending = new SettablePromise<TranscriptionResult>();
        var audio = Mockito.mock(AudioData.class);
        Mockito.when(delegate.transcribeAsync(audio)).thenReturn(pending);
        Mockito.when(delegate.createStreamingSession()).thenReturn(session);
        Mockito.when(delegate.getActiveModel()).thenReturn(new ModelInfo(config.modelId(), "test", "1",
                new java.util.Locale[0], 0L, false));
        try (var factory = Mockito.mockStatic(SttEngineFactory.class);
             var owner = AudioVideoLibrary.builder().withSttConfig(config).build()) {
            factory.when(() -> SttEngineFactory.create(Mockito.eq(config), Mockito.any())).thenReturn(delegate);
            assertThat(owner.unloadSttModel(config.modelId())).isEqualTo(AudioVideoLibrary.SttUnloadResult.NOT_LOADED);
            factory.verifyNoInteractions();
            var borrowed = owner.getSttEngine();
            borrowed.close();
            borrowed.transcribeAsync(audio);
            assertThat(owner.unloadSttModel(config.modelId())).isEqualTo(AudioVideoLibrary.SttUnloadResult.BUSY);
            pending.setException(new IllegalStateException("cancelled"));
            assertThat(owner.openSttSessions()).isZero();
            var stream = borrowed.createStreamingSession();
            assertThat(owner.openSttSessions()).isOne();
            assertThat(owner.unloadSttModel(config.modelId())).isEqualTo(AudioVideoLibrary.SttUnloadResult.BUSY);
            stream.close();
            stream.close();
            assertThat(owner.openSttSessions()).isZero();
            Mockito.verify(session).close();
            assertThat(owner.unloadSttModel("other")).isEqualTo(AudioVideoLibrary.SttUnloadResult.NOT_LOADED);
            assertThat(owner.unloadSttModel(config.modelId())).isEqualTo(AudioVideoLibrary.SttUnloadResult.UNLOADED);
            Mockito.verify(delegate).close();
            assertThatThrownBy(borrowed::getStatus).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(owner::getSttEngine).isInstanceOf(com.ghatana.media.common.ModelLoadingError.class);
            assertThatThrownBy(() -> owner.reloadSttModel("other"))
                    .isInstanceOf(com.ghatana.media.common.ModelLoadingError.class);
        }
    }

    @Test
    void sessionCloseWaitsForActiveCallAndReleasesExactlyOnceEvenOnFailure() throws Exception {
        var config = SttConfig.builder().modelPath(tempDirectory.resolve("unused.onnx")).build();
        var delegate = Mockito.mock(SttEngine.class);
        var session = Mockito.mock(StreamingSession.class);
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        Mockito.doAnswer(call -> {
            entered.countDown();
            assertThat(finish.await(5, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(session).endStream();
        Mockito.doThrow(new IllegalStateException("failed close")).when(session).close();
        Mockito.when(delegate.createStreamingSession()).thenReturn(session);
        Mockito.when(delegate.getActiveModel()).thenReturn(new ModelInfo(config.modelId(), "test", "1",
                new java.util.Locale[0], 0L, false));
        try (var factory = Mockito.mockStatic(SttEngineFactory.class);
             var owner = AudioVideoLibrary.builder().withSttConfig(config).build();
             var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            factory.when(() -> SttEngineFactory.create(Mockito.eq(config), Mockito.any())).thenReturn(delegate);
            var stream = owner.getSttEngine().createStreamingSession();
            var operation = pool.submit(stream::endStream);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var closing = new CountDownLatch(1);
            var close = pool.submit(() -> {
                closing.countDown();
                stream.close();
            });
            try {
                assertThat(closing.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> close.get(100, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                assertThat(owner.unloadSttModel(config.modelId())).isEqualTo(AudioVideoLibrary.SttUnloadResult.BUSY);
            } finally {
                finish.countDown();
            }
            operation.get(5, TimeUnit.SECONDS);
            assertThatThrownBy(() -> close.get(5, TimeUnit.SECONDS)).hasRootCauseMessage("failed close");
            stream.close();
            assertThat(owner.openSttSessions()).isZero();
            Mockito.verify(session).close();
            assertThat(owner.unloadSttModel(config.modelId())).isEqualTo(AudioVideoLibrary.SttUnloadResult.UNLOADED);
        }
    }

    @Test
    void failedRetirementNeverReportsSuccessOrPublishesAReplacement() {
        var config = SttConfig.builder().modelPath(tempDirectory.resolve("unused.onnx")).build();
        var delegate = Mockito.mock(SttEngine.class);
        Mockito.when(delegate.getActiveModel()).thenReturn(new ModelInfo(config.modelId(), "test", "1",
                new java.util.Locale[0], 0L, false));
        Mockito.doThrow(new IllegalStateException("teardown failed")).when(delegate).close();
        try (var factory = Mockito.mockStatic(SttEngineFactory.class);
             var owner = AudioVideoLibrary.builder().withSttConfig(config).build()) {
            factory.when(() -> SttEngineFactory.create(Mockito.eq(config), Mockito.any())).thenReturn(delegate);
            var handle = owner.getSttEngine();
            assertThatThrownBy(() -> owner.unloadSttModel(config.modelId())).hasMessage("teardown failed");
            assertThatThrownBy(handle::getStatus).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> owner.unloadSttModel(config.modelId())).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> owner.reloadSttModel(config.modelId()))
                    .isInstanceOf(com.ghatana.media.common.ModelLoadingError.class);
        }
        Mockito.verify(delegate).close();
    }

    @BeforeEach
    void setUp() {
        library = AudioVideoLibrary.builder()
                .withTtsConfig(TtsConfig.builder()
                        .voiceModelPath(tempDirectory.resolve("missing.onnx"))
                        .defaultVoiceId("test-voice")
                        .availableVoices(List.of("test-voice", "alternate-voice"))
                        .allowSyntheticFallback(true)
                        .sampleRate(22_050)
                        .maxTextLength(5_000)
                        .build())
                .build();
    }

    @AfterEach
    void tearDown() {
        if (library != null) {
            library.close();
        }
    }

    @Test
    void builderRequiresAtLeastOneEngine() {
        assertThatThrownBy(() -> AudioVideoLibrary.builder().build())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("At least one engine");
    }

    @Test
    void returnsOneCachedBorrowedView() {
        TtsEngine first = library.getTtsEngine();
        TtsEngine second = library.getTtsEngine();

        assertThat(first).isSameAs(second);
        assertThat(library.isTtsEnabled()).isTrue();
        assertThat(library.isSttEnabled()).isFalse();
        assertThat(library.isVisionEnabled()).isFalse();
    }

    @Test
    void closeCannotMissAnEngineCreatedByConcurrentGetter() throws Exception {
        AudioVideoLibrary consumerLibrary = AudioVideoLibrary.builder()
                .withTtsConfig(TtsConfig.builder()
                        .voiceModelPath(tempDirectory.resolve("missing-concurrent.onnx"))
                        .defaultVoiceId("test-voice")
                        .allowSyntheticFallback(true)
                        .build())
                .build();
        AtomicReference<TtsEngine> returnedEngine = new AtomicReference<>();
        AtomicReference<Throwable> getterFailure = new AtomicReference<>();
        CountDownLatch getterStarted = new CountDownLatch(1);
        Thread getter;
        Thread closer;

        // Hold the library monitor until the getter and close call are both queued. This forces
        // the close/get interleaving that previously let close miss a just-created engine.
        synchronized (consumerLibrary) {
            getter = new Thread(() -> {
                getterStarted.countDown();
                try {
                    returnedEngine.set(consumerLibrary.getTtsEngine());
                } catch (Throwable failure) {
                    getterFailure.set(failure);
                }
            });
            getter.start();
            assertThat(getterStarted.await(5, TimeUnit.SECONDS)).isTrue();
            awaitThreadState(getter, Thread.State.BLOCKED);

            closer = new Thread(consumerLibrary::close);
            closer.start();
            awaitCloseStarted(closer);
        }

        getter.join(5_000);
        closer.join(5_000);
        assertThat(getter.isAlive()).isFalse();
        assertThat(closer.isAlive()).isFalse();
        if (returnedEngine.get() != null) {
            assertThat(returnedEngine.get().getStatus().state()).isEqualTo(EngineStatus.State.CLOSED);
        } else {
            assertThat(getterFailure.get()).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("closed");
        }
    }

    private static void awaitThreadState(Thread thread, Thread.State state) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != state && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertThat(thread.getState()).isEqualTo(state);
    }

    private static void awaitCloseStarted(Thread closer) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (closer.getState() != Thread.State.BLOCKED
                && closer.getState() != Thread.State.TERMINATED
                && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertThat(closer.getState()).isIn(Thread.State.BLOCKED, Thread.State.TERMINATED);
    }

    @Test
    void publicCapabilityInventoryDoesNotPromoteEngineHealthToRuntimeAdmission() {
        try (AudioVideoLibrary consumerLibrary = AudioVideoLibrary.builder()
                .withSttConfig(SttConfig.builder()
                        .modelPath(tempDirectory.resolve("missing-stt.onnx"))
                        .allowSyntheticFallback(true)
                        .build())
                .withTtsConfig(TtsConfig.builder()
                        .voiceModelPath(tempDirectory.resolve("missing-tts.onnx"))
                        .defaultVoiceId("test-voice")
                        .allowSyntheticFallback(true)
                        .build())
                .withVisionConfig(VisionConfig.builder()
                        .modelPath(tempDirectory.resolve("missing-vision.onnx"))
                        .allowSyntheticFallback(true)
                        .build())
                .build()) {
            assertCapabilityNotReady(consumerLibrary, MediaCapabilityInventory.Capability.STT);
            assertCapabilityNotReady(consumerLibrary, MediaCapabilityInventory.Capability.TTS);
            assertCapabilityNotReady(consumerLibrary, MediaCapabilityInventory.Capability.OBJECT_DETECTION);

            consumerLibrary.getSttEngine();
            consumerLibrary.getTtsEngine();
            consumerLibrary.getVisionEngine();

            // The explicitly synthetic fallback remains non-admitted in the exported inventory.
            assertCapabilityNotReady(consumerLibrary, MediaCapabilityInventory.Capability.STT);
            assertCapabilityNotReady(consumerLibrary, MediaCapabilityInventory.Capability.TTS);
            assertCapabilityNotReady(consumerLibrary, MediaCapabilityInventory.Capability.OBJECT_DETECTION);
        }
    }

    private static void assertCapabilityNotReady(
            AudioVideoLibrary consumerLibrary, MediaCapabilityInventory.Capability capability) {
        assertThat(consumerLibrary.capabilityInventory().status(capability))
                .isEqualTo(MediaCapabilityInventory.Status.PROVIDER_OPTIONAL);
        assertThat(consumerLibrary.capabilityInventory().available(capability))
                .isFalse();
    }

    @Test
    void borrowedCloseDoesNotCloseOwnedEngine() {
        TtsEngine borrowed = library.getTtsEngine();
        borrowed.close();

        assertThat(borrowed.synthesize("hello after borrowed close").data()).isNotEmpty();
        assertThat(borrowed.getStatus().state()).isEqualTo(EngineStatus.State.DEGRADED);
    }

    @Test
    void sourceConsumerCanCloseBorrowedSttViewWithoutClosingLibraryOwnedEngine() {
        AudioVideoLibrary consumerLibrary = AudioVideoLibrary.builder()
                .withSttConfig(SttConfig.builder()
                        .modelPath(tempDirectory.resolve("missing-stt.onnx"))
                        .allowSyntheticFallback(true)
                        .build())
                .build();
        AudioData audio = new AudioData(new byte[3_200], 16_000, 1, 16);

        try (consumerLibrary) {
            SttEngine sourceConsumerView = consumerLibrary.getSttEngine();
            try (sourceConsumerView) {
                assertThat(sourceConsumerView.transcribe(audio).text()).isEmpty();
            }

            SttEngine nextRequestView = consumerLibrary.getSttEngine();
            assertThat(nextRequestView).isSameAs(sourceConsumerView);
            assertThat(nextRequestView.transcribe(audio).text()).isEmpty();
            assertThat(nextRequestView.getStatus().state()).isEqualTo(EngineStatus.State.DEGRADED);
            assertCapabilityNotReady(consumerLibrary, MediaCapabilityInventory.Capability.STT);
        }
    }

    @Test
    void sourceConsumerCanCloseBorrowedVisionViewWithoutClosingLibraryOwnedEngine() {
        try (AudioVideoLibrary consumerLibrary = AudioVideoLibrary.builder()
                .withVisionConfig(VisionConfig.builder()
                        .modelPath(tempDirectory.resolve("missing-vision.onnx"))
                        .allowSyntheticFallback(true)
                        .build())
                .build()) {
            ImageData image = new ImageData(new byte[] {1, 2, 3}, 1, 1, ImageFormat.PNG, ColorSpace.RGB);
            VisionEngine sourceConsumerView = consumerLibrary.getVisionEngine();
            try (sourceConsumerView) {
                assertThat(sourceConsumerView.detect(image, DetectionOptions.defaults()).objects()).isEmpty();
            }

            VisionEngine nextRequestView = consumerLibrary.getVisionEngine();
            assertThat(nextRequestView).isSameAs(sourceConsumerView);
            assertThat(nextRequestView.detect(image, DetectionOptions.defaults()).imageWidth()).isEqualTo(1);
            assertThat(nextRequestView.getStatus().state()).isEqualTo(EngineStatus.State.DEGRADED);
            assertCapabilityNotReady(consumerLibrary, MediaCapabilityInventory.Capability.OBJECT_DETECTION);
        }
    }

    @Test
    void libraryCloseClosesOwnedEngineExactlyOnce() {
        TtsEngine borrowed = library.getTtsEngine();

        library.close();
        assertThatCode(library::close).doesNotThrowAnyException();
        assertThat(borrowed.getStatus().state()).isEqualTo(EngineStatus.State.CLOSED);
        assertThatThrownBy(() -> borrowed.synthesize("closed"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed");
        assertThatThrownBy(library::getTtsEngine)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("has been closed");
    }

    @Test
    void syntheticFallbackReportsDegradedLibraryHealth() throws Exception {
        AudioVideoLibrary.LibraryStatus status = library.initializeAsync()
                .toCompletableFuture()
                .get();

        assertThat(status.healthy()).isFalse();
        assertThat(status.ttsStatus()).isNotNull();
        assertThat(status.ttsStatus().state()).isEqualTo(EngineStatus.State.DEGRADED);
    }

    @Test
    void validatesAndSynthesizesBoundedSyntheticAudio() {
        TtsEngine engine = library.getTtsEngine();

        assertThatThrownBy(() -> engine.synthesize(null, SynthesisOptions.defaults()))
                .isInstanceOf(ValidationError.class);
        assertThatThrownBy(() -> engine.synthesize(" ", SynthesisOptions.defaults()))
                .isInstanceOf(ValidationError.class);

        AudioData audio = engine.synthesize("Hello, world!");
        assertThat(audio.data()).isNotEmpty();
        assertThat(audio.sampleRate()).isEqualTo(22_050);
    }

    @Test
    void streamsDeterministicChunksWhenEnabled() {
        TtsEngine engine = library.getTtsEngine();
        List<AudioChunk> chunks = new ArrayList<>();

        engine.synthesizeStreaming("Hello for streaming", SynthesisOptions.defaults(), chunks::add);

        assertThat(chunks).isNotEmpty();
        assertThat(chunks.getLast().isLast()).isTrue();
    }

    @Test
    void permitsOnlyConfiguredSyntheticVoices() {
        TtsEngine engine = library.getTtsEngine();

        assertThat(engine.getAvailableVoices())
                .extracting(voice -> voice.voiceId())
                .containsExactly("test-voice");
        assertThatThrownBy(() -> engine.setActiveVoice("alternate-voice"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("owns only voice test-voice");
    }

    @Test
    void doesNotFabricateVoiceCloningOrProfilePersistence() {
        TtsEngine engine = library.getTtsEngine();

        assertThatThrownBy(() -> engine.cloneVoice("voice", List.of(), CloneOptions.defaults()))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("does not implement voice training or cloning");
        assertThatThrownBy(() -> engine.loadProfile("profile-1"))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("requires an enabled profileStoragePath");
    }
}
