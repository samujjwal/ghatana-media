package com.ghatana.media.common;

import java.time.Duration;
import java.util.Objects;

/**
 * Shared audio conversion utilities for PCM byte buffers and normalised float samples.
 *
 * @doc.type class
 * @doc.purpose Convert canonical AudioData PCM payloads to and from float samples
 * @doc.layer platform
 * @doc.pattern Utility
 */
public final class AudioConverter {

    /** Maximum samples materialized by the common PCM conversion helpers. */
    static final int MAX_CONVERTED_SAMPLES = 16_000_000;

    private AudioConverter() {}

    /** Convert signed PCM bytes into normalised float samples in the range [-1, 1]. */
    public static float[] pcmToFloatSamples(byte[] data, int bitsPerSample) {
        return pcmToFloatSamples(data, bitsPerSample, () -> {});
    }

    /**
     * Convert signed PCM bytes, periodically invoking {@code checkpoint} so a
     * caller doing bounded background work can observe cancellation or a deadline.
     */
    public static float[] pcmToFloatSamples(byte[] data, int bitsPerSample, Runnable checkpoint) {
        Objects.requireNonNull(data, "data cannot be null");
        Objects.requireNonNull(checkpoint, "checkpoint cannot be null");
        if (bitsPerSample != 8 && bitsPerSample != 16
                && bitsPerSample != 24 && bitsPerSample != 32) {
            throw new IllegalArgumentException("bitsPerSample must be one of 8, 16, 24, or 32");
        }

        int bytesPerSample = bitsPerSample / 8;
        if (data.length % bytesPerSample != 0) {
            throw new IllegalArgumentException("PCM data must contain complete samples");
        }
        int numSamples = data.length / bytesPerSample;
        if (numSamples > MAX_CONVERTED_SAMPLES) {
            throw new IllegalArgumentException("PCM sample count exceeds the supported conversion limit");
        }
        float[] floats = new float[numSamples];
        float maxAmplitude = (float) Math.scalb(1.0d, bitsPerSample - 1);

        for (int sampleIndex = 0; sampleIndex < numSamples; sampleIndex++) {
            if ((sampleIndex & 0x1fff) == 0) checkpoint.run();
            int sample = 0;
            int baseOffset = sampleIndex * bytesPerSample;
            for (int byteIndex = 0; byteIndex < bytesPerSample; byteIndex++) {
                sample |= (data[baseOffset + byteIndex] & 0xFF) << (byteIndex * 8);
            }
            int shift = Integer.SIZE - bitsPerSample;
            sample = (sample << shift) >> shift;
            floats[sampleIndex] = Math.max(-1.0f, Math.min(1.0f, sample / maxAmplitude));
        }

        checkpoint.run();
        return floats;
    }

    /** Convert normalised float samples into 16-bit PCM bytes. */
    public static byte[] floatSamplesToPcm16(float[] samples) {
        Objects.requireNonNull(samples, "samples cannot be null");
        if (samples.length > MAX_CONVERTED_SAMPLES) {
            throw new IllegalArgumentException("sample count exceeds the supported conversion limit");
        }
        if (samples.length > Integer.MAX_VALUE / 2) {
            throw new IllegalArgumentException("sample count exceeds the PCM16 byte array limit");
        }
        byte[] bytes = new byte[samples.length * 2];
        for (int index = 0; index < samples.length; index++) {
            float value = samples[index];
            if (!Float.isFinite(value)) {
                throw new IllegalArgumentException("audio sample at index " + index + " must be finite");
            }
            float scaled = Math.max(-1.0f, Math.min(1.0f, value)) * 32767.0f;
            // Keep tie rounding symmetric around zero. Math.round(float) rounds
            // negative half values toward positive infinity, making e.g. -0.5
            // quantize to -16383 while +0.5 quantizes to +16384.
            int sample = scaled < 0.0f ? -Math.round(-scaled) : Math.round(scaled);
            sample = Math.max(-32768, Math.min(32767, sample));
            bytes[index * 2] = (byte) (sample & 0xFF);
            bytes[index * 2 + 1] = (byte) ((sample >> 8) & 0xFF);
        }
        return bytes;
    }

    /** Create canonical AudioData from normalised float samples. */
    public static AudioData fromFloatSamples(float[] samples, int sampleRate, int channels) {
        if (sampleRate <= 0) {
            throw new IllegalArgumentException("sampleRate must be positive");
        }
        if (channels <= 0) {
            throw new IllegalArgumentException("channels must be positive");
        }
        Objects.requireNonNull(samples, "samples cannot be null");
        if (samples.length % channels != 0) {
            throw new IllegalArgumentException("interleaved samples must contain complete channel frames");
        }

        long frameCount = samples.length / channels;
        long wholeSeconds = frameCount / sampleRate;
        long remainingFrames = frameCount % sampleRate;
        long fractionalNanos = (remainingFrames * 1_000_000_000L + sampleRate / 2L) / sampleRate;
        return AudioData.builder()
            .data(floatSamplesToPcm16(samples))
            .sampleRate(sampleRate)
            .channels(channels)
            .bitsPerSample(16)
            .duration(Duration.ofSeconds(wholeSeconds, fractionalNanos))
            .format(AudioFormat.PCM)
            .build();
    }
}
