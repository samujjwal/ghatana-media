package com.ghatana.media.production.audio;

import com.ghatana.media.common.AudioData;
import com.ghatana.media.common.AudioFormat;
import java.time.Duration;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/** Immutable A/B snapshot for source PCM and a repaired PCM revision. */
public final class AudioRepairComparison {
    private static final int MAX_PCM_BYTES = 16 * 1024 * 1024;
    private static final long MAX_PCM_SAMPLES = MAX_PCM_BYTES / 2L;
    private static final long MAX_PCM_SAMPLE_MAGNITUDE = 1L << 31;

    private final AudioData source;
    private final AudioData repaired;
    private final String sourceSha256;
    private final String repairedSha256;
    private final Metrics metrics;

    private AudioRepairComparison(AudioData source, AudioData repaired, AudioData reference) {
        // AudioData copies its input array and exposes only defensive copies,
        // so retaining these immutable values avoids duplicating up to 32 MiB
        // of source/repaired PCM for every comparison.
        this.source = source;
        this.repaired = repaired;
        this.sourceSha256 = sha256(this.source.data());
        this.repairedSha256 = sha256(this.repaired.data());
        this.metrics = measure(this.source, this.repaired, reference);
    }

    public static AudioRepairComparison compare(AudioData source, AudioData repaired) {
        return compare(source, repaired, null);
    }

    /**
     * Build and compare a bounded linear-interpolation declip candidate.
     * Threshold and maximum clipped-run length are explicit caller inputs;
     * this local preview does not select a qualified product profile.
     */
    public static AudioRepairComparison repairClippedSource(
            AudioData source, double threshold, int maxRunFrames) {
        return repairClippedSource(source, threshold, maxRunFrames, null);
    }

    /**
     * Build and compare a bounded declip candidate, optionally against a
     * separately supplied reference. A reference diagnostic does not establish
     * independent quality unless its provenance is independently established.
     */
    public static AudioRepairComparison repairClippedSource(
            AudioData source, double threshold, int maxRunFrames, AudioData reference) {
        Objects.requireNonNull(source, "source");
        AudioData candidate = BoundedPcmDeclipper.repair(source, threshold, maxRunFrames);
        return compare(source, candidate, reference);
    }

    /**
     * Compare exact-shape signed PCM revisions. SNR is computed only against
     * an independently supplied reference and never inferred from the source.
     */
    public static AudioRepairComparison compare(AudioData source, AudioData repaired, AudioData reference) {
        requireCompatible(source, repaired, "source and repaired revisions");
        if (reference != null) {
            if (reference == source || reference == repaired) {
                throw new IllegalArgumentException("independent reference must be a separate audio value");
            }
            requireCompatible(repaired, reference, "reference and repaired revision");
        }
        return new AudioRepairComparison(source, repaired, reference);
    }

    public AudioData source() { return copy(source); }
    public AudioData repaired() { return copy(repaired); }
    public String sourceSha256() { return sourceSha256; }
    public String repairedSha256() { return repairedSha256; }
    public Metrics metrics() { return metrics; }

    /** Restore the exact immutable input branch as a fresh value; no repair is applied. */
    public AudioData undo() { return copy(source); }

    private static AudioData copy(AudioData value) {
        return new AudioData(value.data(), value.sampleRate(), value.channels(), value.bitsPerSample(),
                value.duration(), value.format());
    }

    private static void requireCompatible(AudioData left, AudioData right, String label) {
        Objects.requireNonNull(left, "left audio");
        Objects.requireNonNull(right, "right audio");
        int leftLength = left.dataLength();
        int rightLength = right.dataLength();
        if (left.format() != AudioFormat.PCM || right.format() != AudioFormat.PCM
                || left.sampleRate() != right.sampleRate()
                || left.channels() != right.channels()
                || left.bitsPerSample() != right.bitsPerSample()
                || !left.duration().equals(right.duration())
                || leftLength == 0
                || leftLength != rightLength
                || leftLength > MAX_PCM_BYTES) {
            throw new IllegalArgumentException(label + " must be non-empty bounded PCM with identical format and length");
        }
        if (!supportedBits(left.bitsPerSample())) {
            throw new IllegalArgumentException("PCM comparison supports signed 16-, 24-, or 32-bit samples");
        }
        int bytesPerSample = left.bitsPerSample() / 8;
        long frameBytes = (long) bytesPerSample * left.channels();
        if (leftLength % frameBytes != 0) {
            throw new IllegalArgumentException("PCM payload must contain complete interleaved frames");
        }
        long frames = leftLength / frameBytes;
        long expectedNanos = (frames * 1_000_000_000L + left.sampleRate() / 2L) / left.sampleRate();
        if (!left.duration().equals(Duration.ofNanos(expectedNanos))) {
            throw new IllegalArgumentException("PCM duration does not match its frame count and sample rate");
        }
    }

    private static boolean supportedBits(int bits) { return bits == 16 || bits == 24 || bits == 32; }

    private static Metrics measure(AudioData source, AudioData repaired, AudioData reference) {
        byte[] original = source.data();
        byte[] output = repaired.data();
        // AudioData.data() returns a defensive copy. Read the reference once so
        // per-sample metrics stay linear in payload size and allocation.
        byte[] expectedBytes = reference == null ? null : reference.data();
        long changed = 0;
        double inputEnergy = 0;
        double outputEnergy = 0;
        double referenceEnergy = 0;
        double errorEnergy = 0;
        int bytes = source.bitsPerSample() / 8;
        long sourcePeak = 0;
        long repairedPeak = 0;
        long sourceNearClip = 0;
        long repairedNearClip = 0;
        long nearClipThreshold = (long) Math.ceil(((1L << (source.bitsPerSample() - 1)) - 1L) * 0.999);
        for (int offset = 0; offset < output.length; offset += bytes) {
            long left = readSigned(original, offset, bytes);
            long right = readSigned(output, offset, bytes);
            if (left != right) changed++;
            inputEnergy += (double) left * left;
            outputEnergy += (double) right * right;
            sourcePeak = Math.max(sourcePeak, Math.abs(left));
            repairedPeak = Math.max(repairedPeak, Math.abs(right));
            if (Math.abs(left) >= nearClipThreshold) sourceNearClip++;
            if (Math.abs(right) >= nearClipThreshold) repairedNearClip++;
            if (reference != null) {
                long expected = readSigned(expectedBytes, offset, bytes);
                double error = (double) expected - right;
                referenceEnergy += (double) expected * expected;
                errorEnergy += error * error;
            }
        }
        double count = output.length / (double) bytes;
        // SNR is undefined when the independent reference contains no signal,
        // even when the repaired output is also silent (zero error).
        double snr = reference == null || referenceEnergy == 0.0 ? Double.NaN :
                errorEnergy == 0 ? Double.POSITIVE_INFINITY :
                10.0 * Math.log10(referenceEnergy / errorEnergy);
        double sourceRms = Math.sqrt(inputEnergy / count);
        double repairedRms = Math.sqrt(outputEnergy / count);
        double rmsChangeDb = sourceRms == 0.0
                ? (repairedRms == 0.0 ? 0.0 : Double.POSITIVE_INFINITY)
                : 20.0 * Math.log10(repairedRms / sourceRms);
        Double sourceStereoCorrelation = stereoCorrelation(original, source);
        Double repairedStereoCorrelation = stereoCorrelation(output, repaired);
        // This proxy is comparative: omit both values unless each branch has
        // non-silent stereo channels so the delta cannot imply an undefined phase.
        if (sourceStereoCorrelation == null || repairedStereoCorrelation == null) {
            sourceStereoCorrelation = null;
            repairedStereoCorrelation = null;
        }
        Double stereoCorrelationDelta = sourceStereoCorrelation == null || repairedStereoCorrelation == null ? null
                : Math.abs(sourceStereoCorrelation - repairedStereoCorrelation);
        return new Metrics(sourceRms, repairedRms, sourcePeak, repairedPeak,
                sourceNearClip, repairedNearClip, changed, rmsChangeDb, snr,
                reference != null, sourceStereoCorrelation, repairedStereoCorrelation,
                stereoCorrelationDelta);
    }

    /** Mean-centered zero-lag stereo correlation is a phase/polarity proxy, not a perceptual score. */
    private static Double stereoCorrelation(byte[] bytes, AudioData format) {
        // This proxy compares exactly the left and right channels. For a
        // multichannel layout, treating channel 0/1 as stereo would mislabel
        // a partial-layout statistic as stereo correlation.
        if (format.channels() != 2) return null;
        int sampleBytes = format.bitsPerSample() / 8;
        int frameBytes = sampleBytes * format.channels();
        int frames = bytes.length / frameBytes;
        if (frames < 2) return null;
        double leftMean = 0.0;
        double rightMean = 0.0;
        double covariance = 0.0;
        double leftEnergy = 0.0;
        double rightEnergy = 0.0;
        int seenFrames = 0;
        for (int offset = 0; offset < bytes.length; offset += frameBytes) {
            double left = readSigned(bytes, offset, sampleBytes);
            double right = readSigned(bytes, offset + sampleBytes, sampleBytes);
            seenFrames++;
            double leftDelta = left - leftMean;
            double rightDelta = right - rightMean;
            leftMean += leftDelta / seenFrames;
            rightMean += rightDelta / seenFrames;
            covariance += leftDelta * (right - rightMean);
            leftEnergy += leftDelta * (left - leftMean);
            rightEnergy += rightDelta * (right - rightMean);
        }
        if (leftEnergy == 0.0 || rightEnergy == 0.0) return null;
        return Math.max(-1.0, Math.min(1.0, covariance / Math.sqrt(leftEnergy * rightEnergy)));
    }

    private static long readSigned(byte[] data, int offset, int bytes) {
        long value = 0;
        for (int index = bytes - 1; index >= 0; index--) value = (value << 8) | (data[offset + index] & 0xffL);
        int bits = bytes * 8;
        long sign = 1L << (bits - 1);
        return (value ^ sign) - sign;
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK SHA-256 is unavailable", impossible);
        }
    }

    public record Metrics(double sourceRms, double repairedRms, long sourcePeak, long repairedPeak,
                          long sourceNearClipSampleCount, long repairedNearClipSampleCount,
                          long changedSampleCount, double rmsChangeDb, double snrDbVsReference,
                          boolean hasIndependentReference, Double sourceStereoCorrelation,
                          Double repairedStereoCorrelation, Double stereoCorrelationDelta) {
        public Metrics {
            if (!Double.isFinite(sourceRms) || sourceRms < 0.0
                    || !Double.isFinite(repairedRms) || repairedRms < 0.0
                    || !rmsFitsPeak(sourceRms, sourcePeak)
                    || !rmsFitsPeak(repairedRms, repairedPeak)
                    || !rmsChangeMatches(sourceRms, repairedRms, rmsChangeDb)
                    || sourcePeak < 0 || sourcePeak > MAX_PCM_SAMPLE_MAGNITUDE
                    || repairedPeak < 0 || repairedPeak > MAX_PCM_SAMPLE_MAGNITUDE
                    || sourceNearClipSampleCount < 0 || sourceNearClipSampleCount > MAX_PCM_SAMPLES
                    || repairedNearClipSampleCount < 0 || repairedNearClipSampleCount > MAX_PCM_SAMPLES
                    || changedSampleCount < 0 || changedSampleCount > MAX_PCM_SAMPLES) {
                throw new IllegalArgumentException("audio comparison metrics must be non-negative and numerically defined");
            }
            if (!hasIndependentReference && !Double.isNaN(snrDbVsReference)) {
                throw new IllegalArgumentException("reference SNR must be absent when no independent reference exists");
            }
            if (hasIndependentReference && snrDbVsReference == Double.NEGATIVE_INFINITY) {
                throw new IllegalArgumentException("reference SNR cannot be negative infinity");
            }
            boolean hasStereoCorrelation = sourceStereoCorrelation != null && repairedStereoCorrelation != null;
            if ((sourceStereoCorrelation == null) != (repairedStereoCorrelation == null)
                    || (stereoCorrelationDelta != null) != hasStereoCorrelation
                    || (sourceStereoCorrelation != null && !validCorrelation(sourceStereoCorrelation))
                    || (repairedStereoCorrelation != null && !validCorrelation(repairedStereoCorrelation))
                    || (stereoCorrelationDelta != null
                        && (!Double.isFinite(stereoCorrelationDelta)
                            || stereoCorrelationDelta < 0.0 || stereoCorrelationDelta > 2.0
                            || stereoCorrelationDelta != Math.abs(
                                sourceStereoCorrelation - repairedStereoCorrelation)))) {
                throw new IllegalArgumentException("stereo correlation metrics must be a complete bounded set");
            }
        }

        private static boolean validCorrelation(double value) {
            return Double.isFinite(value) && value >= -1.0 && value <= 1.0;
        }

        private static boolean rmsFitsPeak(double rms, long peak) {
            // RMS cannot exceed the largest absolute sample, and either value
            // is zero exactly when every sample is zero. Allow one ULP for
            // floating-point accumulation in the computed RMS.
            return (rms == 0.0) == (peak == 0)
                    && rms <= Math.nextUp((double) peak);
        }

        private static boolean rmsChangeMatches(double sourceRms, double repairedRms, double changeDb) {
            if (sourceRms == 0.0) {
                return repairedRms == 0.0 ? changeDb == 0.0 : changeDb == Double.POSITIVE_INFINITY;
            }
            if (repairedRms == 0.0) return changeDb == Double.NEGATIVE_INFINITY;
            return Double.isFinite(changeDb)
                    && changeDb == 20.0 * Math.log10(repairedRms / sourceRms);
        }
    }
}
