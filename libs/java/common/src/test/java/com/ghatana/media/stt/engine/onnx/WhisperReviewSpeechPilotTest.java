package com.ghatana.media.stt.engine.onnx;

import com.ghatana.media.AudioVideoLibrary;
import com.ghatana.media.common.AudioData;
import com.ghatana.media.common.InferenceError;
import com.ghatana.media.config.SttConfig;
import com.ghatana.media.stt.api.TranscriptionOptions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in, review-only inference on the pinned clips prepared by the local runner. */
class WhisperReviewSpeechPilotTest {
    @Test
    void transcribesPreparedPilot() throws Exception {
        String directory = System.getenv("GHATANA_MEDIA_WHISPER_PILOT_DIR");
        Assumptions.assumeTrue(directory != null && !directory.isBlank(), "pilot inputs not supplied");
        String count = System.getenv("GHATANA_MEDIA_WHISPER_PILOT_CLIPS");
        assertThat(count).isIn("2", "24");
        Path root = Path.of(directory);
        var config = SttConfig.builder().modelPath(root.resolve("encoder.onnx"))
                .modelId("whisper-tiny-local-export-review-only").maxConcurrentRequests(1)
                .maxAudioLengthSeconds(30).timeout(Duration.ofSeconds(180)).build();
        var options = TranscriptionOptions.builder().language(Locale.ENGLISH)
                .enableTimestamps(false).timeout(Duration.ofSeconds(180)).build();
        try (var engine = WhisperOnnxEngine.openReviewFullSequence(config, new AudioVideoLibrary.LibraryState())) {
            long inferenceNanos = 0;
            int incomplete = 0;
            for (int index = 0; index < Integer.parseInt(count); index++) {
                byte[] pcm = Files.readAllBytes(root.resolve(index + ".pcm"));
                assertThat(pcm.length).isBetween(2, 30 * 16_000 * 2);
                assertThat(pcm.length % 2).isZero();
                long started = System.nanoTime();
                String prediction;
                try {
                    prediction = engine.transcribe(new AudioData(pcm, 16_000, 1, 16), options).getText();
                } catch (InferenceError failure) {
                    // A bounded decoder failure is a measured failure. Other errors abort the pilot.
                    if (!(failure.getCause() instanceof InferenceError cause)
                            || !cause.getMessage().contains("without end-of-text")) throw failure;
                    incomplete++;
                    prediction = "";
                } finally {
                    inferenceNanos += System.nanoTime() - started;
                }
                Files.writeString(root.resolve(index + ".prediction"), prediction);
            }
            Files.writeString(root.resolve("inference-nanos"), Long.toString(inferenceNanos));
            Files.writeString(root.resolve("incomplete-count"), Integer.toString(incomplete));
        }
    }
}
