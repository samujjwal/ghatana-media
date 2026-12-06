package com.ghatana.media.stt.engine.native_whisper;

import com.ghatana.media.common.AudioConverter;
import com.ghatana.media.common.AudioData;
import com.ghatana.media.common.AudioFormat;
import com.ghatana.media.common.ValidationError;
import java.util.Objects;

/** Bounds and normalizes PCM input for the native Whisper 16 kHz mono API. */
final class WhisperPcmPreprocessor {
    static final int TARGET_SAMPLE_RATE = 16_000;
    static final int MAX_DURATION_SECONDS = 30;
    private static final int MAX_SOURCE_SAMPLE_RATE = 192_000;
    private static final int MAX_CHANNELS = 2;
    private static final int MAX_INPUT_SAMPLES = 16_000_000;
    private static final int KERNEL_HALF_LENGTH = 24;
    private static final double CUTOFF_SCALE = 0.9;

    private WhisperPcmPreprocessor() {}

    static float[] prepare(AudioData audio) {
        return prepare(audio, () -> {});
    }

    static float[] prepare(AudioData audio, Runnable checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        checkpoint.run();
        if (audio == null) throw new ValidationError("Audio data cannot be null");
        if (audio.format() != AudioFormat.PCM) {
            throw new ValidationError("Native Whisper accepts decoded PCM audio only");
        }
        int sourceRate = audio.sampleRate();
        if (sourceRate <= 0 || sourceRate > MAX_SOURCE_SAMPLE_RATE) {
            throw new ValidationError("Unsupported PCM sample rate: " + sourceRate);
        }
        int channels = audio.channels();
        if (channels <= 0 || channels > MAX_CHANNELS) {
            throw new ValidationError("Native Whisper accepts one or two PCM channels");
        }
        int bits = audio.bitsPerSample();
        if (bits != 8 && bits != 16 && bits != 24 && bits != 32) {
            throw new ValidationError("Unsupported PCM bit depth: " + bits);
        }

        int bytesPerSample = bits / Byte.SIZE;
        int bytesPerFrame = Math.multiplyExact(bytesPerSample, channels);
        int byteLength = audio.dataLength();
        if (byteLength == 0 || byteLength % bytesPerFrame != 0) {
            throw new ValidationError("PCM input must contain complete non-empty frames");
        }
        long inputSamples = byteLength / bytesPerSample;
        if (inputSamples > MAX_INPUT_SAMPLES) {
            throw new ValidationError("PCM input exceeds the native Whisper sample budget");
        }
        long frames = byteLength / bytesPerFrame;
        if (frames > (long) sourceRate * MAX_DURATION_SECONDS) {
            throw new ValidationError("Native Whisper input exceeds the 30-second processing limit");
        }

        final float[] decoded;
        try {
            // Materialize the defensive copy once; AudioData.data() intentionally clones.
            checkpoint.run();
            byte[] pcm = audio.data();
            checkpoint.run();
            decoded = AudioConverter.pcmToFloatSamples(pcm, bits, checkpoint);
        } catch (IllegalArgumentException invalidPcm) {
            throw new ValidationError("Invalid PCM input: " + invalidPcm.getMessage());
        }

        float[] mono = channels == 1 ? decoded : downmix(decoded, channels, checkpoint);
        checkpoint.run();
        return sourceRate == TARGET_SAMPLE_RATE
                ? mono : resample(mono, sourceRate, TARGET_SAMPLE_RATE, checkpoint);
    }

    static float[] resample(float[] samples, int sourceRate, int targetRate) {
        return resample(samples, sourceRate, targetRate, () -> {});
    }

    static float[] resample(float[] samples, int sourceRate, int targetRate, Runnable checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        checkpoint.run();
        if (sourceRate <= 0 || sourceRate > MAX_SOURCE_SAMPLE_RATE
                || targetRate <= 0 || targetRate > MAX_SOURCE_SAMPLE_RATE) {
            throw new ValidationError("Sample rates must be within the supported PCM range");
        }
        if (samples.length == 0 || sourceRate == targetRate) return samples;

        long outputFramesLong = Math.max(1L,
                ((long) samples.length * targetRate * 2L + sourceRate) / (2L * sourceRate));
        if (outputFramesLong > (long) targetRate * MAX_DURATION_SECONDS) {
            throw new ValidationError("Resampled audio exceeds the native Whisper sample budget");
        }
        int outputFrames = Math.toIntExact(outputFramesLong);
        float[] output = new float[outputFrames];
        double ratio = (double) targetRate / sourceRate;
        double downsampleRatio = Math.min(ratio, 1.0);
        int supportHalfLength = (int) Math.ceil(KERNEL_HALF_LENGTH / downsampleRatio);
        double cutoff = 0.5 * downsampleRatio * CUTOFF_SCALE;

        for (int outputFrame = 0; outputFrame < outputFrames; outputFrame++) {
            if ((outputFrame & 0x7f) == 0) checkpoint.run();
            long positionNumerator = (long) outputFrame * sourceRate;
            int base = (int) (positionNumerator / targetRate);
            double center = base + (double) (positionNumerator % targetRate) / targetRate;
            int low = Math.max(0, (int) Math.ceil(center - supportHalfLength));
            int high = Math.min(samples.length - 1, (int) Math.floor(center + supportHalfLength));
            double weighted = 0.0;
            double weightSum = 0.0;
            for (int sourceFrame = low; sourceFrame <= high; sourceFrame++) {
                double weight = kernel(center - sourceFrame, cutoff, supportHalfLength);
                weighted += samples[sourceFrame] * weight;
                weightSum += weight;
            }
            if (Math.abs(weightSum) < Math.ulp(1.0)) {
                int nearest = Math.min(samples.length - 1, (int) Math.round(center));
                output[outputFrame] = samples[nearest];
            } else {
                float value = (float) (weighted / weightSum);
                if (!Float.isFinite(value)) {
                    throw new ValidationError("Resampling produced a non-finite sample");
                }
                output[outputFrame] = value;
            }
        }
        checkpoint.run();
        return output;
    }

    private static float[] downmix(float[] interleaved, int channels, Runnable checkpoint) {
        int frames = interleaved.length / channels;
        float[] mono = new float[frames];
        for (int frame = 0; frame < frames; frame++) {
            if ((frame & 0x1fff) == 0) checkpoint.run();
            double sum = 0.0;
            int offset = frame * channels;
            for (int channel = 0; channel < channels; channel++) sum += interleaved[offset + channel];
            mono[frame] = (float) (sum / channels);
        }
        return mono;
    }

    private static double kernel(double offset, double cutoff, int supportHalfLength) {
        if (Math.abs(offset) > supportHalfLength) return 0.0;
        double x = 2.0 * cutoff * offset;
        double sinc = Math.abs(x) < 1e-8 ? 1.0 : Math.sin(Math.PI * x) / (Math.PI * x);
        double n = offset / supportHalfLength;
        double window = 0.42 + 0.5 * Math.cos(Math.PI * n) + 0.08 * Math.cos(2.0 * Math.PI * n);
        return 2.0 * cutoff * sinc * window;
    }
}
