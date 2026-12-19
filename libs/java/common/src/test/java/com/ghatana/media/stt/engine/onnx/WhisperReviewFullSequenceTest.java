package com.ghatana.media.stt.engine.onnx;

import com.ghatana.media.AudioVideoLibrary;
import com.ghatana.media.common.AudioData;
import com.ghatana.media.common.ModelLoadingError;
import com.ghatana.media.common.ValidationError;
import com.ghatana.media.config.SttConfig;
import com.ghatana.media.stt.api.TranscriptionOptions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The native check is opt-in and uses generated PCM, never qualification speech. */
class WhisperReviewFullSequenceTest {
    @TempDir Path temporary;

    @Test
    void rejectsUnpinnedReviewGraphsBeforeLoading() throws Exception {
        Path encoder = Files.write(temporary.resolve("encoder.onnx"), new byte[]{1, 2, 3});
        SttConfig config = SttConfig.builder().modelPath(encoder).build();
        assertThatThrownBy(() -> WhisperOnnxEngine.openReviewFullSequence(config, new AudioVideoLibrary.LibraryState()))
                .isInstanceOf(ModelLoadingError.class).hasMessageContaining("review encoder");
    }

    @Test
    void exercisesPinnedGraphsOnGeneratedPcm() {
        String directory = System.getenv("GHATANA_MEDIA_WHISPER_REVIEW_DIR");
        Assumptions.assumeTrue(directory != null && !directory.isBlank(), "review graphs not supplied");
        SttConfig config = SttConfig.builder().modelPath(Path.of(directory).resolve("encoder.onnx"))
                .modelId("whisper-tiny-local-export-review-only").maxConcurrentRequests(1)
                .maxAudioLengthSeconds(30).timeout(Duration.ofSeconds(90)).build();
        ByteBuffer pcm = ByteBuffer.allocate(8_000 * Short.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 8_000; i++) {
            pcm.putShort((short) (500 * Math.sin(2 * Math.PI * 440 * i / 16_000)));
        }
        AudioData tone = new AudioData(pcm.array(), 16_000, 1, 16);
        var options = TranscriptionOptions.builder().language(Locale.ENGLISH).enableTimestamps(false)
                .timeout(Duration.ofSeconds(90)).build();
        try (var engine = WhisperOnnxEngine.openReviewFullSequence(config, new AudioVideoLibrary.LibraryState())) {
            var result = engine.transcribe(tone, options);
            assertThat(result.getText()).isNotNull();
            assertThat(result.words()).isEmpty();
            assertThat(engine.transcribe(new AudioData(new byte[3200], 16_000, 1, 16), options).getText()).isEmpty();
            var timestamps = TranscriptionOptions.builder().language(Locale.ENGLISH).enableTimestamps(true).build();
            assertThatThrownBy(() -> engine.transcribe(tone, timestamps))
                    .isInstanceOf(ValidationError.class).hasMessageContaining("word timestamps");
        }
    }
}
