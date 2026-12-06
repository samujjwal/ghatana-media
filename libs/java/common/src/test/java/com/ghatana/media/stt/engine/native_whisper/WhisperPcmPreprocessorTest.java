package com.ghatana.media.stt.engine.native_whisper;

import com.ghatana.media.common.AudioData;
import com.ghatana.media.common.AudioFormat;
import com.ghatana.media.common.ValidationError;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WhisperPcmPreprocessorTest {
    @Test
    void resamplesBandLimitedToneToWhisperRate() {
        float[] source = sine(48_000, 12_000, 125.0);

        float[] output = WhisperPcmPreprocessor.resample(source, 48_000, 16_000);

        assertThat(output).hasSize(4_000);
        int edge = 64;
        double maxError = 0.0;
        for (int index = edge; index < output.length - edge; index++) {
            double expected = 0.5 * Math.sin(2.0 * Math.PI * 125.0 * index / 16_000.0);
            maxError = Math.max(maxError, Math.abs(output[index] - expected));
        }
        assertThat(maxError).isLessThan(0.05);
    }

    @Test
    void downsamplingAttenuatesOutOfBandTone() {
        float[] source = sine(48_000, 9_600, 20_000.0);

        float[] output = WhisperPcmPreprocessor.resample(source, 48_000, 16_000);

        double rms = Math.sqrt(Arrays.stream(toDouble(output)).map(value -> value * value).average().orElse(0.0));
        assertThat(rms).isLessThan(0.02);
    }

    @Test
    void strongDownsamplingAttenuatesToneAboveTargetNyquist() {
        float[] source = sine(192_000, 38_400, 10_000.0);

        float[] output = WhisperPcmPreprocessor.resample(source, 192_000, 16_000);

        double rms = Math.sqrt(Arrays.stream(toDouble(output)).map(value -> value * value).average().orElse(0.0));
        assertThat(output).hasSize(3_200);
        assertThat(rms).isLessThan(0.02);
    }

    @Test
    void preprocessingPeriodicallyObservesCancellation() {
        AtomicInteger checkpoints = new AtomicInteger();
        AudioData audio = new AudioData(new byte[12_000 * Short.BYTES], 48_000, 1, 16);

        assertThatThrownBy(() -> WhisperPcmPreprocessor.prepare(audio, () -> {
            if (checkpoints.incrementAndGet() == 5) throw new CancellationException("test cancellation");
        })).isInstanceOf(CancellationException.class);
    }

    @Test
    void downmixesStereoAndRejectsAudioBeyondTheNativeLimit() {
        byte[] antiPhaseStereo = new byte[16 * 2 * Short.BYTES];
        for (int frame = 0; frame < 16; frame++) {
            short left = 12_000;
            short right = -12_000;
            antiPhaseStereo[frame * 4] = (byte) left;
            antiPhaseStereo[frame * 4 + 1] = (byte) (left >> 8);
            antiPhaseStereo[frame * 4 + 2] = (byte) right;
            antiPhaseStereo[frame * 4 + 3] = (byte) (right >> 8);
        }
        AudioData stereo = new AudioData(antiPhaseStereo, 16_000, 2, 16);
        assertThat(WhisperPcmPreprocessor.prepare(stereo)).containsOnly(0.0f);

        AudioData overLimit = new AudioData(new byte[(16_000 * 30 + 1) * 2], 16_000, 1, 16);
        assertThatThrownBy(() -> WhisperPcmPreprocessor.prepare(overLimit))
                .isInstanceOf(ValidationError.class)
                .hasMessageContaining("30-second");
    }

    @Test
    void rejectsEncodedFormatsAndIncompletePcmFrames() {
        AudioData wav = new AudioData(new byte[] {1, 2}, 16_000, 1, 16, null, AudioFormat.WAV);
        AudioData partialFrame = new AudioData(new byte[] {1}, 16_000, 1, 16);

        assertThatThrownBy(() -> WhisperPcmPreprocessor.prepare(wav))
                .isInstanceOf(ValidationError.class)
                .hasMessageContaining("decoded PCM");
        assertThatThrownBy(() -> WhisperPcmPreprocessor.prepare(partialFrame))
                .isInstanceOf(ValidationError.class)
                .hasMessageContaining("complete");
    }

    private static float[] sine(int rate, int frames, double frequency) {
        float[] samples = new float[frames];
        for (int index = 0; index < frames; index++) {
            samples[index] = (float) (0.5 * Math.sin(2.0 * Math.PI * frequency * index / rate));
        }
        return samples;
    }

    private static double[] toDouble(float[] samples) {
        double[] values = new double[samples.length];
        for (int index = 0; index < samples.length; index++) values[index] = samples[index];
        return values;
    }
}
