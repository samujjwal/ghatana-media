package com.ghatana.media.production.audio;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * Bounded deterministic signed-16-bit PCM stereo stem mixer.
 *
 * This is a local mix/render primitive. It does not generate Foley, qualify
 * source rights, normalize loudness, or claim a standards-certified true-peak
 * measurement. Its separate Annex 2-based FIR estimate is used as a bounded
 * global peak ceiling guard before encoding a playable WAV.
 */
public final class PcmStemMixer {
    public static final int MAX_STEMS = 16;
    public static final int MAX_FRAMES = 1_000_000;
    public static final int MAX_AGGREGATE_INPUT_BYTES = 16 * 1024 * 1024;
    public static final int CHANNELS = 2;
    public static final int BITS_PER_SAMPLE = 16;
    private static final int BYTES_PER_FRAME = CHANNELS * (BITS_PER_SAMPLE / 8);
    /** Largest PCM payload any single stem can contribute to a valid mix. */
    public static final int MAX_STEM_PCM_BYTES = MAX_FRAMES * CHANNELS * (BITS_PER_SAMPLE / 8);
    private static final int TRUE_PEAK_OVERSAMPLE = 4;
    private static final int TRUE_PEAK_KERNEL_RADIUS = 4;
    private static final SincPhase[] TRUE_PEAK_PHASES = createSincPhases();
    private static final int ANNEX_2_FIR_PHASES = 4;
    private static final int ANNEX_2_FIR_TAPS = 12;
    private static final String TRUE_PEAK_METHOD_ID = "itu-r-bs.1770-5-annex-2-4x-fir-plus-sample-peak-estimate";
    private static final String TRUE_PEAK_METHOD_VERSION = "48-order-4-phase-table-v1";
    private static final String TRUE_PEAK_EDGE_POLICY = "zero-extension-including-fir-tail";
    // ITU-R BS.1770-5 Annex 2 Table 1: rows are chronological FIR delays
    // (current sample, then older samples); columns are the four oversampling phases.
    private static final double[][] ANNEX_2_FIR = {
        { 0.0017089843750, -0.0291748046875, -0.0189208984375, -0.0083007812500 },
        { 0.0109863281250,  0.0292968750000,  0.0330810546875,  0.0148925781250 },
        {-0.0196533203125, -0.0517578125000, -0.0582275390625, -0.0266113281250 },
        { 0.0332031250000,  0.0891113281250,  0.1015625000000,  0.0476074218750 },
        {-0.0594482421875, -0.1665039062500, -0.2003173828125, -0.1022949218750 },
        { 0.1373291015625,  0.4650878906250,  0.7797851562500,  0.9721679687500 },
        { 0.9721679687500,  0.7797851562500,  0.4650878906250,  0.1373291015625 },
        {-0.1022949218750, -0.2003173828125, -0.1665039062500, -0.0594482421875 },
        { 0.0476074218750,  0.1015625000000,  0.0891113281250,  0.0332031250000 },
        {-0.0266113281250, -0.0582275390625, -0.0517578125000, -0.0196533203125 },
        { 0.0148925781250,  0.0330810546875,  0.0292968750000,  0.0109863281250 },
        {-0.0083007812500, -0.0189208984375, -0.0291748046875,  0.0017089843750 }
    };
    private static final double TRUE_PEAK_HEADROOM = 1.02;
    private static final float MAX_STEM_GAIN = 4.0f;
    private static final float MAX_ABS_PAN = 1.0f;
    private static final float MAX_CEILING = 0.98f;

    public enum ErrorCode {
        INVALID_INPUT,
        RIGHTS_MISSING,
        RIGHTS_STALE,
        RIGHTS_DENIED,
        FORMAT_MISMATCH,
        RESOURCE_LIMIT,
        ENCODE_FAILED
    }

    public static final class MixException extends RuntimeException {
        private final ErrorCode code;

        public MixException(ErrorCode code, String message) {
            super(message);
            this.code = Objects.requireNonNull(code, "code");
        }

        public MixException(ErrorCode code, String message, Throwable cause) {
            super(message, cause);
            this.code = Objects.requireNonNull(code, "code");
        }

        public ErrorCode code() { return code; }
    }

    public interface Provenance { }

    /** Source-free, deterministic input made by a named local algorithm. */
    public record SyntheticProvenance(String algorithmId, String algorithmVersion,
                                      String parameterDigest) implements Provenance { }

    /** Input backed by a specific immutable artifact revision. */
    public record AssetProvenance(String sourceVersionRef,
                                  RightsEvidence rightsEvidence) implements Provenance { }

    public enum RightsPurpose { PCM_STEM_MIX }
    public enum RightsDisposition { CLEARED, DENIED, PENDING, UNKNOWN }

    /** Typed evidence binds an exact artifact version, decision, purpose and validity interval. */
    public record RightsEvidence(String sourceVersionRef, String decisionRef,
                                 RightsPurpose purpose, RightsDisposition disposition,
                                 Instant validFrom, Instant validUntil) { }

    public static final class Stem {
        private final String versionRef;
        private final int sampleRate;
        private final int channels;
        private final int bitsPerSample;
        private final byte[] pcmS16Le;
        private final float gain;
        private final float pan;
        private final Provenance provenance;

        public Stem(String versionRef, int sampleRate, int channels, int bitsPerSample,
                    byte[] pcmS16Le, float gain, float pan, Provenance provenance) {
            this.versionRef = versionRef;
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.bitsPerSample = bitsPerSample;
            if (pcmS16Le != null && pcmS16Le.length > MAX_STEM_PCM_BYTES) {
                throw error(ErrorCode.RESOURCE_LIMIT, "one PCM stem exceeds the maximum frame budget");
            }
            this.pcmS16Le = pcmS16Le == null ? null : pcmS16Le.clone();
            this.gain = gain;
            this.pan = pan;
            this.provenance = provenance;
        }

        /** Create a stem from a finite source gain in decibels, using amplitude conversion. */
        public static Stem withGainDb(String versionRef, int sampleRate, int channels, int bitsPerSample,
                                      byte[] pcmS16Le, double gainDb, float pan, Provenance provenance) {
            return new Stem(versionRef, sampleRate, channels, bitsPerSample, pcmS16Le,
                    linearGainFromDecibels(gainDb), pan, provenance);
        }

        public String versionRef() { return versionRef; }
        public int sampleRate() { return sampleRate; }
        public int channels() { return channels; }
        public int bitsPerSample() { return bitsPerSample; }
        public byte[] pcmS16Le() { return pcmS16Le == null ? null : pcmS16Le.clone(); }
        public float gain() { return gain; }
        public float pan() { return pan; }
        public Provenance provenance() { return provenance; }
    }

    public record MixSpec(int sampleRate, int frameCount, float truePeakCeiling) { }

    /**
     * Limited-scope estimate using the maximum of native samples and the
     * BS.1770-5 Annex 2-based 4x FIR grid. Components and finite-buffer policy
     * are exposed separately; this is not a conformance claim.
     */
    public record TruePeakMeasurement(double linear, double dbTp, double samplePeakLinear,
                                      double oversampledFirPeakLinear, String methodId,
                                      String methodVersion, String edgePolicy) { }

    /** Exact validated input binding and byte digest used for this local render. */
    public record StemInputProvenance(String stemVersionRef, Provenance provenance,
                                      float gain, float pan, String pcmSha256) {
        /** Preserve source compatibility for callers constructing provenance values outside a render. */
        public StemInputProvenance(String stemVersionRef, Provenance provenance, float gain, float pan) {
            this(stemVersionRef, provenance, gain, pan, null);
        }
    }

    public static final class MixResult {
        private final byte[] pcmS16Le;
        private final byte[] wav;
        private final String pcmSha256;
        private final String wavSha256;
        private final int sampleRate;
        private final int frameCount;
        private final float appliedMasterGain;
        private final double estimatedTruePeakBeforeCeiling;
        private final double estimatedTruePeakAfterCeiling;
        private final TruePeakMeasurement annex2TruePeakBeforeCeiling;
        private final TruePeakMeasurement annex2TruePeakAfterCeiling;
        private final double samplePeakAfterCeiling;
        private final double rmsDbfsAfterCeiling;
        private final List<StemInputProvenance> inputStems;

        private MixResult(byte[] pcmS16Le, byte[] wav, int sampleRate, int frameCount,
                          float appliedMasterGain,
                          double estimatedTruePeakBeforeCeiling,
                          double estimatedTruePeakAfterCeiling, double samplePeakAfterCeiling,
                          TruePeakMeasurement annex2TruePeakBeforeCeiling,
                          TruePeakMeasurement annex2TruePeakAfterCeiling,
                          double rmsDbfsAfterCeiling, List<StemInputProvenance> inputStems) {
            this.pcmS16Le = pcmS16Le.clone();
            this.wav = wav.clone();
            this.pcmSha256 = sha256(this.pcmS16Le);
            this.wavSha256 = sha256(this.wav);
            this.sampleRate = sampleRate;
            this.frameCount = frameCount;
            this.appliedMasterGain = appliedMasterGain;
            this.estimatedTruePeakBeforeCeiling = estimatedTruePeakBeforeCeiling;
            this.estimatedTruePeakAfterCeiling = estimatedTruePeakAfterCeiling;
            this.annex2TruePeakBeforeCeiling = annex2TruePeakBeforeCeiling;
            this.annex2TruePeakAfterCeiling = annex2TruePeakAfterCeiling;
            this.samplePeakAfterCeiling = samplePeakAfterCeiling;
            this.rmsDbfsAfterCeiling = rmsDbfsAfterCeiling;
            this.inputStems = List.copyOf(inputStems);
        }

        public byte[] pcmS16Le() { return pcmS16Le.clone(); }
        public byte[] wav() { return wav.clone(); }
        public String pcmSha256() { return pcmSha256; }
        public String wavSha256() { return wavSha256; }
        public int sampleRate() { return sampleRate; }
        public int frameCount() { return frameCount; }
        public float appliedMasterGain() { return appliedMasterGain; }
        public double estimatedTruePeakBeforeCeiling() { return estimatedTruePeakBeforeCeiling; }
        public double estimatedTruePeakAfterCeiling() { return estimatedTruePeakAfterCeiling; }
        public TruePeakMeasurement annex2TruePeakBeforeCeiling() { return annex2TruePeakBeforeCeiling; }
        public TruePeakMeasurement annex2TruePeakAfterCeiling() { return annex2TruePeakAfterCeiling; }
        public double samplePeakAfterCeiling() { return samplePeakAfterCeiling; }
        /** Unweighted stereo sample RMS in dBFS; this is not an ITU-R BS.1770 LUFS measurement. */
        public double rmsDbfsAfterCeiling() { return rmsDbfsAfterCeiling; }
        /** Validated input bindings in request order; zero-gain entries were validated but contributed no samples. */
        public List<StemInputProvenance> inputStems() { return inputStems; }
    }

    public MixResult mix(List<Stem> stems, MixSpec spec, Clock clock) {
        Objects.requireNonNull(stems, "stems");
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(clock, "clock");
        validateSpec(spec);
        if (stems.isEmpty() || stems.size() > MAX_STEMS) {
            throw error(ErrorCode.RESOURCE_LIMIT, "stem count must be within 1..=" + MAX_STEMS);
        }

        int expectedBytes = checkedPcmBytes(spec.frameCount());
        long aggregateBytes = 0;
        ArrayList<Stem> acceptedStems = new ArrayList<>(MAX_STEMS);
        Instant now = clock.instant();
        int stemCount = 0;
        for (Stem stem : stems) {
            if (++stemCount > MAX_STEMS) {
                throw error(ErrorCode.RESOURCE_LIMIT, "stem count exceeds the mixer budget");
            }
            validateStem(stem, spec, now);
            int sourceLength = stem.pcmS16Le.length;
            if (sourceLength != expectedBytes) {
                throw error(ErrorCode.FORMAT_MISMATCH,
                        "all stems must have exactly the requested frame count; no implicit trim or padding is applied");
            }
            aggregateBytes += sourceLength;
            if (aggregateBytes > MAX_AGGREGATE_INPUT_BYTES) {
                throw error(ErrorCode.RESOURCE_LIMIT, "aggregate PCM input exceeds the byte budget");
            }
            acceptedStems.add(stem);
        }
        if (acceptedStems.isEmpty()) {
            throw error(ErrorCode.RESOURCE_LIMIT, "stem count must be within 1..=" + MAX_STEMS);
        }

        double[] sums = new double[expectedBytes / 2];
        for (int stemIndex = 0; stemIndex < acceptedStems.size(); stemIndex++) {
            Stem stem = acceptedStems.get(stemIndex);
            // Stem owns a constructor-cloned buffer and exposes only defensive
            // copies, so the mixer can read this immutable storage directly.
            byte[] source = stem.pcmS16Le;
            double gain = stem.gain();
            // A zero-gain stem has no contribution to the sum. It was already
            // fully validated above, so skip conversion and accumulation of its samples.
            if (gain == 0.0) continue;
            double leftPan = stem.pan() > 0 ? 1.0 - stem.pan() : 1.0;
            double rightPan = stem.pan() < 0 ? 1.0 + stem.pan() : 1.0;
            for (int frame = 0; frame < spec.frameCount(); frame++) {
                int offset = frame * BYTES_PER_FRAME;
                sums[frame * CHANNELS] += decode(source, offset) * gain * leftPan;
                sums[frame * CHANNELS + 1] += decode(source, offset + 2) * gain * rightPan;
            }
        }

        double peakBefore = estimateTruePeak(spec.frameCount(),
                (frame, channel) -> sums[frame * CHANNELS + channel] / 32768.0);
        TruePeakMeasurement annex2Before = measureAnnex2TruePeak(spec.frameCount(),
                (frame, channel) -> sums[frame * CHANNELS + channel] / 32768.0);
        double ceiling = spec.truePeakCeiling();
        double guardedPeak = Math.max(peakBefore, annex2Before.linear()) * TRUE_PEAK_HEADROOM;
        double limiterGain = guardedPeak <= ceiling || guardedPeak == 0.0 ? 1.0 : ceiling / guardedPeak;
        byte[] pcm = new byte[expectedBytes];
        int maximumQuantizedMagnitude = (int) Math.floor(ceiling * 32768.0);
        double samplePeak = 0.0;
        double sumSquares = 0.0;
        for (int index = 0; index < sums.length; index++) {
            double normalized = sums[index] / 32768.0 * limiterGain;
            int quantized = (int) Math.round(normalized * 32768.0);
            // Rounding can turn a sub-LSB ceiling target into a sample above the
            // requested limit even though the pre-quantized signal was below it.
            quantized = Math.max(-maximumQuantizedMagnitude,
                    Math.min(maximumQuantizedMagnitude, quantized));
            if (quantized < Short.MIN_VALUE || quantized > Short.MAX_VALUE) {
                throw error(ErrorCode.ENCODE_FAILED, "peak ceiling failed to prevent PCM clipping");
            }
            samplePeak = Math.max(samplePeak, Math.abs(quantized / 32768.0));
            double normalizedSample = quantized / 32768.0;
            sumSquares += normalizedSample * normalizedSample;
            pcm[index * 2] = (byte) quantized;
            pcm[index * 2 + 1] = (byte) (quantized >>> 8);
        }
        double peakAfter = estimateTruePeak(spec.frameCount(),
                (frame, channel) -> decode(pcm, frame * BYTES_PER_FRAME + channel * 2) / 32768.0);
        TruePeakMeasurement annex2After = measureAnnex2TruePeak(spec.frameCount(),
                (frame, channel) -> decode(pcm, frame * BYTES_PER_FRAME + channel * 2) / 32768.0);
        if (Math.max(peakAfter, annex2After.linear()) > ceiling) {
            // At very low ceilings, the smallest representable PCM step can
            // still exceed the cap after inter-sample reconstruction. Silence
            // is the only bounded PCM result when no nonzero level is safe.
            Arrays.fill(pcm, (byte) 0);
            peakAfter = 0.0;
            annex2After = measureAnnex2TruePeak(spec.frameCount(),
                    (frame, channel) -> decode(pcm, frame * BYTES_PER_FRAME + channel * 2) / 32768.0);
            samplePeak = 0.0;
            sumSquares = 0.0;
            limiterGain = 0.0;
        }
        double rms = Math.sqrt(sumSquares / sums.length);
        double rmsDbfs = rms == 0.0 ? Double.NEGATIVE_INFINITY : 20.0 * Math.log10(rms);
        Instant resultTime = clock.instant();
        for (Stem stem : acceptedStems) {
            validateStem(stem, spec, resultTime);
        }
        List<StemInputProvenance> inputStems = acceptedStems.stream()
                .map(stem -> new StemInputProvenance(stem.versionRef(), stem.provenance(),
                        stem.gain(), stem.pan(), sha256(stem.pcmS16Le)))
                .toList();
        return new MixResult(pcm, encodeWav(pcm, spec.sampleRate()), spec.sampleRate(),
                spec.frameCount(), (float) limiterGain, peakBefore, peakAfter, samplePeak,
                annex2Before, annex2After, rmsDbfs,
                inputStems);
    }

    private static void validateSpec(MixSpec spec) {
        if (spec.frameCount() > MAX_FRAMES) {
            throw error(ErrorCode.RESOURCE_LIMIT, "requested frame count exceeds the mixer budget");
        }
        if (spec.sampleRate() < 8_000 || spec.sampleRate() > 192_000
                || spec.frameCount() <= 0 || !Float.isFinite(spec.truePeakCeiling())
                || spec.truePeakCeiling() <= 0.0f || spec.truePeakCeiling() > MAX_CEILING) {
            throw error(ErrorCode.INVALID_INPUT,
                    "mix requires explicit bounded sample rate, frame count and a (0, 0.98] peak ceiling");
        }
        checkedPcmBytes(spec.frameCount());
    }

    private static int checkedPcmBytes(int frames) {
        try {
            return Math.multiplyExact(frames, BYTES_PER_FRAME);
        } catch (ArithmeticException overflow) {
            throw error(ErrorCode.RESOURCE_LIMIT, "PCM output byte count overflow");
        }
    }

    private static float linearGainFromDecibels(double gainDb) {
        if (!Double.isFinite(gainDb)) {
            throw error(ErrorCode.INVALID_INPUT, "stem gain in decibels must be finite");
        }
        double maximumGainDb = 20.0 * Math.log10(MAX_STEM_GAIN);
        if (gainDb > maximumGainDb) {
            throw error(ErrorCode.INVALID_INPUT, "stem gain in decibels exceeds the 4x stem ceiling");
        }
        double linearGain = Math.pow(10.0, gainDb / 20.0);
        // At the mathematical 4x boundary, floating-point log/pow round trips can
        // produce the adjacent representable value above 4.0. Clamp only that
        // boundary conversion; larger authored gains were rejected above.
        return (float) Math.min(linearGain, MAX_STEM_GAIN);
    }

    private static void validateStem(Stem stem, MixSpec spec, Instant now) {
        if (stem == null || !canonicalRef(stem.versionRef()) || stem.pcmS16Le == null) {
            throw error(ErrorCode.INVALID_INPUT, "stem requires immutable version identity and PCM bytes");
        }
        if (stem.sampleRate() != spec.sampleRate() || stem.channels() != CHANNELS
                || stem.bitsPerSample() != BITS_PER_SAMPLE) {
            throw error(ErrorCode.FORMAT_MISMATCH, "stem must be signed 16-bit stereo PCM at the requested rate");
        }
        if (!Float.isFinite(stem.gain()) || stem.gain() < 0 || stem.gain() > MAX_STEM_GAIN
                || !Float.isFinite(stem.pan()) || Math.abs(stem.pan()) > MAX_ABS_PAN) {
            throw error(ErrorCode.INVALID_INPUT, "stem gain or pan is outside the bounded range");
        }
        if (stem.provenance() instanceof SyntheticProvenance synthetic) {
            if (!canonicalRef(synthetic.algorithmId()) || !canonicalRef(synthetic.algorithmVersion())
                    || !canonicalRef(synthetic.parameterDigest())) {
                throw error(ErrorCode.INVALID_INPUT, "synthetic stem requires algorithm provenance");
            }
            return;
        }
        if (!(stem.provenance() instanceof AssetProvenance asset)) {
            throw error(ErrorCode.RIGHTS_MISSING,
                    "stem must carry algorithm provenance or exact source and rights evidence");
        }
        if (!canonicalRef(asset.sourceVersionRef()) || asset.rightsEvidence() == null) {
            throw error(ErrorCode.RIGHTS_MISSING, "asset stem is missing version-bound rights evidence");
        }
        if (!stem.versionRef().equals(asset.sourceVersionRef())) {
            throw error(ErrorCode.RIGHTS_MISSING,
                    "asset stem version must match the exact source version bound by its rights evidence");
        }
        RightsEvidence evidence = asset.rightsEvidence();
        if (!canonicalRef(evidence.sourceVersionRef()) || !canonicalRef(evidence.decisionRef())
                || evidence.purpose() == null || evidence.disposition() == null
                || evidence.validFrom() == null || evidence.validUntil() == null
                || !evidence.sourceVersionRef().equals(asset.sourceVersionRef())) {
            throw error(ErrorCode.RIGHTS_MISSING, "rights evidence must bind an exact source version and purpose");
        }
        if (evidence.disposition() != RightsDisposition.CLEARED) {
            throw error(ErrorCode.RIGHTS_DENIED, "asset rights disposition is not cleared");
        }
        if (evidence.purpose() != RightsPurpose.PCM_STEM_MIX) {
            throw error(ErrorCode.RIGHTS_DENIED, "asset rights decision does not cover PCM stem mixing");
        }
        if (now.isBefore(evidence.validFrom()) || !now.isBefore(evidence.validUntil())) {
            throw error(ErrorCode.RIGHTS_STALE, "asset rights decision is outside its validity interval");
        }
    }

    private static double decode(byte[] pcm, int offset) {
        short sample = (short) ((pcm[offset] & 0xff) | (pcm[offset + 1] << 8));
        return sample;
    }

    @FunctionalInterface
    private interface SampleReader {
        double sample(int frame, int channel);
    }

    private static TruePeakMeasurement measureAnnex2TruePeak(int frames, SampleReader samples) {
        double peak = 0.0;
        // Zero extension is explicit on both sides. Include the full FIR tail
        // (last input frame plus 11 delay positions) so edge impulses are measured.
        for (int channel = 0; channel < CHANNELS; channel++) {
            for (int outputFrame = 0; outputFrame < frames + ANNEX_2_FIR_TAPS - 1; outputFrame++) {
                for (int phase = 0; phase < ANNEX_2_FIR_PHASES; phase++) {
                    double value = 0.0;
                    for (int tap = 0; tap < ANNEX_2_FIR_TAPS; tap++) {
                        int sourceFrame = outputFrame - tap;
                        if (sourceFrame >= 0 && sourceFrame < frames) {
                            value += samples.sample(sourceFrame, channel) * ANNEX_2_FIR[tap][phase];
                        }
                    }
                    peak = Math.max(peak, Math.abs(value));
                }
            }
        }
        double samplePeak = 0.0;
        for (int frame = 0; frame < frames; frame++) {
            for (int channel = 0; channel < CHANNELS; channel++) {
                samplePeak = Math.max(samplePeak, Math.abs(samples.sample(frame, channel)));
            }
        }
        double measuredPeak = Math.max(samplePeak, peak);
        double dbTp = measuredPeak == 0.0 ? Double.NEGATIVE_INFINITY : 20.0 * Math.log10(measuredPeak);
        return new TruePeakMeasurement(measuredPeak, dbTp, samplePeak, peak, TRUE_PEAK_METHOD_ID,
                TRUE_PEAK_METHOD_VERSION, TRUE_PEAK_EDGE_POLICY);
    }

    /** 4x windowed-sinc oversampling estimate, with edge replication. */
    private static double estimateTruePeak(int frames, SampleReader samples) {
        double peak = 0.0;
        for (int channel = 0; channel < CHANNELS; channel++) {
            for (int frame = 0; frame < frames; frame++) {
                double current = samples.sample(frame, channel);
                peak = Math.max(peak, Math.abs(current));
                for (SincPhase phase : TRUE_PEAK_PHASES) {
                    peak = Math.max(peak, Math.abs(interpolateSinc(samples, frames, channel, frame, phase)));
                }
            }
        }
        return peak;
    }

    private static SincPhase[] createSincPhases() {
        SincPhase[] phases = new SincPhase[TRUE_PEAK_OVERSAMPLE - 1];
        for (int step = 1; step < TRUE_PEAK_OVERSAMPLE; step++) {
            double position = step / (double) TRUE_PEAK_OVERSAMPLE;
            double[] weights = new double[2 * TRUE_PEAK_KERNEL_RADIUS];
            double weightTotal = 0;
            for (int tap = 0; tap < weights.length; tap++) {
                double offset = tap - TRUE_PEAK_KERNEL_RADIUS + 1 - position;
                double windowPosition = offset / TRUE_PEAK_KERNEL_RADIUS;
                double window = 0.42 + 0.5 * Math.cos(Math.PI * windowPosition)
                        + 0.08 * Math.cos(2.0 * Math.PI * windowPosition);
                double sinc = Math.sin(Math.PI * offset) / (Math.PI * offset);
                weights[tap] = window * sinc;
                weightTotal += weights[tap];
            }
            phases[step - 1] = new SincPhase(weights, weightTotal);
        }
        return phases;
    }

    private static double interpolateSinc(
            SampleReader samples, int frames, int channel, int center, SincPhase phase) {
        double weighted = 0;
        int first = center - TRUE_PEAK_KERNEL_RADIUS + 1;
        for (int tap = 0; tap < phase.weights().length; tap++) {
            int sourceFrame = Math.max(0, Math.min(frames - 1, first + tap));
            weighted += samples.sample(sourceFrame, channel) * phase.weights()[tap];
        }
        return weighted / phase.weightTotal();
    }

    private record SincPhase(double[] weights, double weightTotal) { }

    private static double estimateTruePeak(byte[] pcm, int frames) {
        return estimateTruePeak(frames, (frame, channel) ->
                decode(pcm, frame * BYTES_PER_FRAME + channel * 2) / 32768.0);
    }

    private static double estimateTruePeak(byte[] pcm) {
        int frames = pcm.length / BYTES_PER_FRAME;
        return estimateTruePeak(pcm, frames);
    }

    private static byte[] encodeWav(byte[] pcm, int sampleRate) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(44 + pcm.length);
            DataOutputStream out = new DataOutputStream(bytes);
            writeAscii(out, "RIFF");
            writeIntLe(out, 36 + pcm.length);
            writeAscii(out, "WAVEfmt ");
            writeIntLe(out, 16);
            writeShortLe(out, 1);
            writeShortLe(out, CHANNELS);
            writeIntLe(out, sampleRate);
            writeIntLe(out, sampleRate * BYTES_PER_FRAME);
            writeShortLe(out, BYTES_PER_FRAME);
            writeShortLe(out, BITS_PER_SAMPLE);
            writeAscii(out, "data");
            writeIntLe(out, pcm.length);
            out.write(pcm);
            out.flush();
            return bytes.toByteArray();
        } catch (IOException impossibleForMemoryStream) {
            throw new MixException(ErrorCode.ENCODE_FAILED, "WAV encoding failed", impossibleForMemoryStream);
        }
    }

    private static void writeAscii(DataOutputStream out, String value) throws IOException {
        out.write(value.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    private static void writeShortLe(DataOutputStream out, int value) throws IOException {
        out.writeByte(value & 0xff);
        out.writeByte((value >>> 8) & 0xff);
    }

    private static void writeIntLe(DataOutputStream out, int value) throws IOException {
        out.writeByte(value & 0xff);
        out.writeByte((value >>> 8) & 0xff);
        out.writeByte((value >>> 16) & 0xff);
        out.writeByte((value >>> 24) & 0xff);
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK SHA-256 is unavailable", impossible);
        }
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }

    /** Identifiers are hashed and compared byte-for-byte; silently accepting outer whitespace is ambiguous. */
    private static boolean canonicalRef(String value) {
        return !blank(value) && value.equals(value.strip());
    }

    private static MixException error(ErrorCode code, String message) {
        return new MixException(code, message);
    }
}
