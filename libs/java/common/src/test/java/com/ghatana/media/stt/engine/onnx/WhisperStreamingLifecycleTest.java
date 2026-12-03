package com.ghatana.media.stt.engine.onnx;

import com.ghatana.media.AudioVideoLibrary;
import com.ghatana.media.common.AudioChunk;
import com.ghatana.media.common.AudioData;
import com.ghatana.media.common.AudioFormat;
import com.ghatana.media.common.ProcessingError;
import com.ghatana.media.config.SttConfig;
import com.ghatana.media.stt.api.StreamingSession;
import com.ghatana.media.stt.api.StreamingTranscription;
import com.ghatana.media.stt.api.TranscriptionOptions;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WhisperStreamingLifecycleTest {
    @Test
    void closingTheNativeEngineWaitsForAnAdmittedTranscription(@TempDir Path directory) throws Exception {
        // ONNX opset 13 Identity graph, with a float mel input and a constant int64 token ID output.
        // This exercises native session ownership independently of speech/model quality.
        byte[] modelBytes = Base64.getDecoder().decode(
                "CAg6hQEKHgoKZml4dHVyZV9pZBIGdG9rZW5zIghJZGVudGl0eRIYd2hpc3Blci1saWZldGltZS1maXh0dXJlKhIIARAHOCpC"
                        + "CmZpeHR1cmVfaWRaHwoDbWVsEhgKFggBEhIKAggBCgIIUAoIEgZmcmFtZXNiFAoGdG9rZW5zEgoKCAgHEgQKAggBQgIQDQ==");
        Path model = Files.write(directory.resolve("fixture.onnx"), modelBytes);
        Files.writeString(directory.resolve("vocab.json"), "{\"fixture\":42}");
        Files.writeString(directory.resolve("merges.txt"), "#version: 0.2\nf i\n");
        SttConfig config = SttConfig.builder().modelPath(model).modelId("native-lifecycle-fixture").build();
        byte[] samples = new byte[16_000 * 2];
        samples[1] = 32; // One nonzero PCM sample prevents the engine's silence short-circuit.
        AudioData pcm = new AudioData(samples, 16_000, 1, 16, Duration.ofSeconds(1), AudioFormat.PCM);
        var entered = new CountDownLatch(1);
        var allowNativeRun = new CountDownLatch(1);
        var closeStarted = new CountDownLatch(1);
        var signal = new WhisperOnnxEngine.CancellationSignal() {
            @Override public boolean cancelled() { return false; }
            @Override public AutoCloseable onCancel(Runnable callback) {
                entered.countDown();
                try {
                    if (!allowNativeRun.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("no test release");
                    return () -> { };
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(failure);
                }
            }
        };
        try (var engine = new WhisperOnnxEngine(config, new AudioVideoLibrary.LibraryState());
             var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var transcription = workers.submit(() -> engine.transcribe(pcm, TranscriptionOptions.defaults(), signal));
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                var closing = workers.submit(() -> {
                    closeStarted.countDown();
                    engine.close();
                });
                assertThat(closeStarted.await(10, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> closing.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                allowNativeRun.countDown();
                assertThat(transcription.get(10, TimeUnit.SECONDS).getText()).isEqualTo("fixture");
                closing.get(10, TimeUnit.SECONDS);
                assertThatThrownBy(() -> engine.transcribe(pcm, TranscriptionOptions.defaults()))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("CLOSED");
            } finally {
                allowNativeRun.countDown();
            }
        }
    }

    @Test
    void closingAbandonedSessionReleasesBufferedAudioAndCallbacks() throws Exception {
        Class<?> type = Class.forName(WhisperOnnxEngine.class.getName() + "$WhisperStreamingSession");
        Constructor<?> constructor = type.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        StreamingSession session = (StreamingSession) constructor.newInstance(null, null, null);

        session.feedAudio(new AudioChunk(new byte[] {1, 2, 3}, 0, false, 1L));
        Field bufferField = type.getDeclaredField("buffer");
        bufferField.setAccessible(true);
        assertThat((List<?>) bufferField.get(session)).hasSize(1);
        Field transcriptField = type.getDeclaredField("accumulatedText");
        transcriptField.setAccessible(true);
        ((StringBuilder) transcriptField.get(session)).append("partial transcript");
        session.onTranscription(ignored -> {});
        session.onError((ProcessingError ignored) -> {});

        session.close();
        session.close();

        Consumer<StreamingTranscription> lateTranscription = ignored -> {};
        Consumer<ProcessingError> lateError = ignored -> {};
        session.onTranscription(lateTranscription);
        session.onError(lateError);

        assertThat((List<?>) bufferField.get(session)).isEmpty();
        assertThat(transcriptField.get(session).toString()).isEmpty();
        assertThat(callback(type, "transcriptionCallback", session)).isNull();
        assertThat(callback(type, "errorCallback", session)).isNull();
        assertThat(session.isActive()).isFalse();
    }

    private static Object callback(Class<?> type, String name, Object session) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return ((java.util.concurrent.atomic.AtomicReference<?>) field.get(session)).get();
    }
}
