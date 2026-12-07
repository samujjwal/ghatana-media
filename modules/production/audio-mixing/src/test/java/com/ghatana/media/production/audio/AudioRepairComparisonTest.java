package com.ghatana.media.production.audio;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.ghatana.media.common.AudioData;
import com.ghatana.media.common.AudioFormat;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

class AudioRepairComparisonTest {
    @Test
    void keepsSourceAndRepairedRevisionsIndependentAndReportsReferenceSnr() {
        AudioData source = pcm(0, 1000, 2000, 3000);
        AudioData repaired = pcm(0, 900, 1800, 2700);
        AudioData reference = pcm(0, 950, 1900, 2850);
        byte[] sourceBefore = source.data();

        AudioRepairComparison comparison = AudioRepairComparison.compare(source, repaired, reference);
        byte[] returnedSource = comparison.source().data();
        returnedSource[0] = 99;
        byte[] returnedCandidate = comparison.repaired().data();
        returnedCandidate[0] = 99;
        byte[] undone = comparison.undo().data();
        undone[1] = 99;

        assertThat(comparison.source().data()).containsExactly(sourceBefore);
        assertThat(comparison.undo().data()).containsExactly(sourceBefore);
        assertThat(comparison.repaired().data()).containsExactly(repaired.data());
        assertThat(comparison.sourceSha256()).isEqualTo("4fb6e962586de84574b87b29ee9eee37aef624c1d1f9a28b7793ef784bfc604a");
        assertThat(comparison.repairedSha256()).isEqualTo("4f33e14ca20cdbdd92f89b4781a654c4706d2d0dde570916207bf2ad9512d439");
        assertThat(comparison.metrics().changedSampleCount()).isEqualTo(3);
        assertThat(comparison.metrics().sourceNearClipSampleCount()).isZero();
        assertThat(comparison.metrics().repairedNearClipSampleCount()).isZero();
        assertThat(comparison.metrics().hasIndependentReference()).isTrue();
        assertThat(comparison.metrics().snrDbVsReference()).isFinite();
    }

    @Test
    void repairClippedSourceReturnsSourcePreservingAbComparisonWithOptionalReference() {
        AudioData source = pcm(10_000, 32_767, 32_767, 10_000);
        AudioData syntheticReference = pcm(10_000, 15_000, 15_000, 10_000);
        byte[] sourceBefore = source.data();

        AudioRepairComparison comparison = AudioRepairComparison.repairClippedSource(
                source, 0.8, 2, syntheticReference);

        assertThat(source.data()).containsExactly(sourceBefore);
        assertThat(comparison.source().data()).containsExactly(sourceBefore);
        assertThat(samples(comparison.repaired().data())).containsExactly(10_000, 10_000, 10_000, 10_000);
        assertThat(comparison.sourceSha256()).isNotEqualTo(comparison.repairedSha256());
        assertThat(comparison.undo().data()).containsExactly(sourceBefore);
        assertThat(comparison.metrics().hasIndependentReference()).isTrue();
        assertThat(comparison.metrics().snrDbVsReference()).isFinite();
        assertThat(comparison.metrics().sourceNearClipSampleCount()).isEqualTo(2);
        assertThat(comparison.metrics().repairedNearClipSampleCount()).isZero();
    }

    @Test
    void declipAbSliceMatchesIndependentReferenceClipPhaseChecksumDriftSilenceAndUndoChecks() {
        AudioData source = stereo(1_000, 3_000, 32_767, 1_000, 32_767, 2_000,
                4_000, 4_000, -32_768, 5_000, -1_000, 7_000);
        AudioData reference = stereo(1_000, 3_000, 1_800, 1_000, 3_200, 2_000,
                4_000, 4_000, 1_200, 5_000, -1_000, 7_000);
        AudioData expectedCandidate = stereo(1_000, 3_000, 2_000, 1_000, 3_000, 2_000,
                4_000, 4_000, 1_500, 5_000, -1_000, 7_000);
        byte[] sourceBytes = source.data();

        AudioRepairComparison comparison = AudioRepairComparison.repairClippedSource(source, 0.9, 2, reference);
        AudioData candidate = comparison.repaired();
        int[] sourceSamples = samples(sourceBytes);
        int[] candidateSamples = samples(candidate.data());
        int[] referenceSamples = samples(reference.data());

        assertThat(candidate.data()).containsExactly(expectedCandidate.data());
        assertThat(comparison.metrics().hasIndependentReference()).isTrue();
        assertThat(comparison.metrics().snrDbVsReference())
                .isCloseTo(independentSnrDb(referenceSamples, candidateSamples),
                        org.assertj.core.data.Offset.offset(1e-12));
        assertThat(comparison.metrics().snrDbVsReference())
                .isGreaterThan(independentSnrDb(referenceSamples, sourceSamples));
        assertThat(comparison.metrics().sourceNearClipSampleCount()).isEqualTo(independentNearClipCount(sourceSamples));
        assertThat(comparison.metrics().repairedNearClipSampleCount()).isEqualTo(independentNearClipCount(candidateSamples));
        assertThat(comparison.metrics().changedSampleCount()).isEqualTo(independentChangedSampleCount(sourceSamples, candidateSamples));
        assertThat(comparison.metrics().sourceStereoCorrelation())
                .isCloseTo(independentStereoCorrelation(sourceSamples), org.assertj.core.data.Offset.offset(1e-12));
        assertThat(comparison.metrics().repairedStereoCorrelation())
                .isCloseTo(independentStereoCorrelation(candidateSamples), org.assertj.core.data.Offset.offset(1e-12));
        assertThat(comparison.metrics().stereoCorrelationDelta()).isCloseTo(
                Math.abs(independentStereoCorrelation(sourceSamples) - independentStereoCorrelation(candidateSamples)),
                org.assertj.core.data.Offset.offset(1e-12));
        assertThat(comparison.sourceSha256()).isEqualTo(sha256(sourceBytes));
        assertThat(comparison.repairedSha256()).isEqualTo(sha256(expectedCandidate.data()));
        byte[] undone = comparison.undo().data();
        assertThat(undone).containsExactly(sourceBytes);
        undone[0] ^= 1;
        assertThat(comparison.undo().data()).containsExactly(sourceBytes);

        AudioData driftedCandidate = new AudioData(expectedCandidate.data(), 8_000, 2, 16,
                expectedCandidate.duration().plusNanos(1), AudioFormat.PCM);
        assertThatIllegalArgumentException().isThrownBy(() -> AudioRepairComparison.compare(source, driftedCandidate, reference));

        AudioData silence = stereo(0, 0, 0, 0, 0, 0);
        AudioRepairComparison silentComparison = AudioRepairComparison.repairClippedSource(
                silence, 0.9, 2, stereo(0, 0, 0, 0, 0, 0));
        assertThat(silentComparison.repaired().data()).containsExactly(silence.data());
        assertThat(silentComparison.metrics().sourceRms()).isZero();
        assertThat(silentComparison.metrics().repairedRms()).isZero();
        assertThat(silentComparison.metrics().snrDbVsReference()).isNaN();
        assertThat(silentComparison.metrics().sourceNearClipSampleCount()).isZero();
        assertThat(silentComparison.metrics().repairedNearClipSampleCount()).isZero();
        assertThat(silentComparison.metrics().stereoCorrelationDelta()).isNull();
        assertThat(silentComparison.undo().data()).containsExactly(silence.data());
    }

    @Test
    void repairClippedSourceKeepsReferenceOptionalAndPropagatesRepairRefusal() {
        AudioData source = pcm(10_000, 32_767, 32_767, 32_767);
        byte[] sourceBefore = source.data();

        assertThatIllegalArgumentException().isThrownBy(() ->
                AudioRepairComparison.repairClippedSource(source, 0.8, 2));
        assertThat(source.data()).containsExactly(sourceBefore);

        AudioRepairComparison comparison = AudioRepairComparison.repairClippedSource(
                pcm(10_000, 20_000, 10_000), 0.8, 2);
        assertThat(comparison.metrics().hasIndependentReference()).isFalse();
        assertThat(comparison.metrics().snrDbVsReference()).isNaN();
    }

    @Test
    void reportsInfiniteSnrWhenCandidateExactlyMatchesIndependentReference() {
        AudioData source = pcm(100, -100, 50, -50);
        AudioData repaired = pcm(10, -10, 5, -5);
        AudioData independentReference = pcm(10, -10, 5, -5);

        AudioRepairComparison comparison = AudioRepairComparison.compare(source, repaired, independentReference);

        assertThat(comparison.metrics().hasIndependentReference()).isTrue();
        assertThat(comparison.metrics().changedSampleCount()).isEqualTo(4);
        assertThat(comparison.metrics().snrDbVsReference()).isEqualTo(Double.POSITIVE_INFINITY);
    }

    @Test
    void retainsImmutableAudioValuesWhenCallerBuffersAreChanged() {
        byte[] sourceBytes = {1, 0, 2, 0};
        byte[] repairedBytes = {3, 0, 4, 0};
        AudioData source = new AudioData(sourceBytes, 8_000, 1, 16);
        AudioData repaired = new AudioData(repairedBytes, 8_000, 1, 16);

        AudioRepairComparison comparison = AudioRepairComparison.compare(source, repaired);
        sourceBytes[0] = 99;
        repairedBytes[0] = 99;

        assertThat(comparison.source().data()).containsExactly(1, 0, 2, 0);
        assertThat(comparison.repaired().data()).containsExactly(3, 0, 4, 0);
        assertThat(comparison.undo().data()).containsExactly(1, 0, 2, 0);
    }

    @Test
    void reportsSaturatedSamplesAndStereoPhaseRelationshipWithoutClaimingQuality() {
        AudioData clipped = stereo(32767, 32767, -32768, -32768, 12000, 12000);
        AudioData phaseInvertedCandidate = stereo(30000, -30000, -28000, 28000, 10000, -10000);

        AudioRepairComparison comparison = AudioRepairComparison.compare(clipped, phaseInvertedCandidate);

        assertThat(comparison.metrics().sourceNearClipSampleCount()).isEqualTo(4);
        assertThat(comparison.metrics().repairedNearClipSampleCount()).isZero();
        assertThat(comparison.metrics().sourceStereoCorrelation()).isEqualTo(1.0);
        assertThat(comparison.metrics().repairedStereoCorrelation()).isEqualTo(-1.0);
        assertThat(comparison.metrics().stereoCorrelationDelta()).isEqualTo(2.0);
        assertThat(comparison.metrics().rmsChangeDb()).isFinite();
    }

    @Test
    void omitsStereoPhaseProxyWhenEitherAlignedBranchIsSilent() {
        AudioData source = stereo(12_000, -12_000, 0, 0);
        AudioData silentCandidate = stereo(0, 0, 0, 0);

        AudioRepairComparison comparison = AudioRepairComparison.compare(source, silentCandidate);

        assertThat(comparison.metrics().sourceStereoCorrelation()).isNull();
        assertThat(comparison.metrics().repairedStereoCorrelation()).isNull();
        assertThat(comparison.metrics().stereoCorrelationDelta()).isNull();
        assertThat(comparison.metrics().snrDbVsReference()).isNaN();
    }

    @Test
    void stereoPhaseProxyRemovesDcBiasAndOmitsZeroVarianceSignals() {
        AudioData invertedAroundDc = stereo(
                10_000, 10_000,
                11_000, 9_000,
                9_000, 11_000,
                10_000, 10_000);
        AudioData alignedAroundDc = stereo(
                10_000, 10_000,
                11_000, 11_000,
                9_000, 9_000,
                10_000, 10_000);

        AudioRepairComparison comparison = AudioRepairComparison.compare(invertedAroundDc, alignedAroundDc);
        AudioRepairComparison constantChannels = AudioRepairComparison.compare(
                stereo(10_000, 20_000, 10_000, 20_000),
                stereo(10_000, 20_000, 10_000, 20_000));
        AudioRepairComparison oneFrame = AudioRepairComparison.compare(
                stereo(10_000, -10_000), stereo(5_000, -5_000));

        assertThat(comparison.metrics().sourceStereoCorrelation()).isEqualTo(-1.0);
        assertThat(comparison.metrics().repairedStereoCorrelation()).isEqualTo(1.0);
        assertThat(comparison.metrics().stereoCorrelationDelta()).isEqualTo(2.0);
        assertThat(constantChannels.metrics().stereoCorrelationDelta()).isNull();
        assertThat(oneFrame.metrics().stereoCorrelationDelta()).isNull();
    }

    @Test
    void omitsSnrWithoutIndependentReferenceAndRejectsCorruptOrDriftingComparisons() {
        AudioRepairComparison comparison = AudioRepairComparison.compare(pcm(1, 2), pcm(1, 3));
        assertThat(comparison.metrics().hasIndependentReference()).isFalse();
        assertThat(comparison.metrics().snrDbVsReference()).isNaN();
        assertThatIllegalArgumentException().isThrownBy(() ->
                AudioRepairComparison.compare(pcm(1, 2), pcm(1, 2, 3)));
        AudioData compressed = new AudioData(new byte[] {1, 2}, 8_000, 1, 16,
                Duration.ofMillis(1), AudioFormat.MP3);
        assertThatIllegalArgumentException().isThrownBy(() ->
                AudioRepairComparison.compare(compressed, compressed));
        assertThatIllegalArgumentException().isThrownBy(() ->
                AudioRepairComparison.compare(pcm(1, 2), pcm(1, 2), pcm(1)));
        AudioData empty = new AudioData(new byte[0], 8_000, 1, 16,
                Duration.ZERO, AudioFormat.PCM);
        assertThatIllegalArgumentException().isThrownBy(() ->
                AudioRepairComparison.compare(empty, empty));
        AudioData wrongDuration = new AudioData(new byte[] {1, 0}, 8_000, 1, 16,
                Duration.ofSeconds(1), AudioFormat.PCM);
        assertThatIllegalArgumentException().isThrownBy(() ->
                AudioRepairComparison.compare(wrongDuration, wrongDuration));
    }

    @Test
    void rejectsIncompleteFramesWhenChannelMetadataWouldOverflowIntMultiplication() {
        AudioData malformed = new AudioData(new byte[] {1, 0}, 8_000, Integer.MAX_VALUE, 16,
                Duration.ZERO, AudioFormat.PCM);

        assertThatIllegalArgumentException().isThrownBy(() ->
                AudioRepairComparison.compare(malformed, malformed));
    }

    @Test
    void rejectsSubBytePcmDepthBeforeFrameLengthArithmetic() {
        AudioData malformed = new AudioData(new byte[] {1}, 8_000, 1, 7,
                Duration.ofNanos(125_000), AudioFormat.PCM);

        assertThatIllegalArgumentException().isThrownBy(() ->
                AudioRepairComparison.compare(malformed, malformed));
    }

    @Test
    void rejectsReferenceAliasedToEitherComparedRevision() {
        AudioData source = pcm(10, 20);
        AudioData repaired = pcm(9, 19);

        assertThatIllegalArgumentException().isThrownBy(() ->
                AudioRepairComparison.compare(source, repaired, source));
        assertThatIllegalArgumentException().isThrownBy(() ->
                AudioRepairComparison.compare(source, repaired, repaired));
    }

    @Test
    void metricsRejectImpossibleReferenceAndStereoStates() {
        assertThatIllegalArgumentException().isThrownBy(() -> new AudioRepairComparison.Metrics(
                0.0, 0.0, 0, 0, 0, 0, 0, 0.0, 0.0, false, null, null, null));
        assertThatIllegalArgumentException().isThrownBy(() -> new AudioRepairComparison.Metrics(
                0.0, 0.0, 0, 0, 0, 0, 0, 0.0,
                Double.NEGATIVE_INFINITY, true, null, null, null));
        assertThatIllegalArgumentException().isThrownBy(() -> new AudioRepairComparison.Metrics(
                0.0, 0.0, 0, 0, 0, 0, 0, 0.0, Double.NaN, false, 1.01, 0.5, 0.51));
        assertThatIllegalArgumentException().isThrownBy(() -> new AudioRepairComparison.Metrics(
                0.0, 0.0, 0, 0, 0, 0, 0, 0.0, Double.NaN, false, 1.0, 0.5, 0.25));
        assertThatIllegalArgumentException().isThrownBy(() -> new AudioRepairComparison.Metrics(
                0.0, 0.0, 0, 0, 0, 0, 0, 0.0, Double.NaN, false, null, null, 0.0));
        assertThat(new AudioRepairComparison.Metrics(
                0.0, 0.0, 0, 0, 0, 0, 0, 0.0, Double.NaN, true, null, null, null))
                .satisfies(metrics -> assertThat(metrics.hasIndependentReference()).isTrue());
    }

    @Test
    void metricsRejectPeaksAndSampleCountsOutsideSupportedPcmBounds() {
        assertThatIllegalArgumentException().isThrownBy(() -> new AudioRepairComparison.Metrics(
                0.0, 0.0, (1L << 31) + 1, 0, 0, 0, 0, 0.0,
                Double.NaN, false, null, null, null));
        assertThatIllegalArgumentException().isThrownBy(() -> new AudioRepairComparison.Metrics(
                0.0, 0.0, 0, 0, 0, 0, (16L * 1024 * 1024) / 2 + 1, 0.0,
                Double.NaN, false, null, null, null));
    }

    @Test
    void metricsRejectRmsChangeThatContradictsTheReportedRmsValues() {
        assertThatIllegalArgumentException().isThrownBy(() -> new AudioRepairComparison.Metrics(
                1.0, 1.0, 1, 1, 0, 0, 0, Double.POSITIVE_INFINITY,
                Double.NaN, false, null, null, null));
        assertThatIllegalArgumentException().isThrownBy(() -> new AudioRepairComparison.Metrics(
                0.0, 1.0, 1, 1, 0, 0, 0, 0.0,
                Double.NaN, false, null, null, null));
        assertThatIllegalArgumentException().isThrownBy(() -> new AudioRepairComparison.Metrics(
                1.0, 0.0, 1, 0, 0, 0, 0, 0.0,
                Double.NaN, false, null, null, null));
    }

    @Test
    void metricsRejectRmsAndPeakValuesThatCannotDescribeTheSamePcm() {
        assertThatIllegalArgumentException().isThrownBy(() -> new AudioRepairComparison.Metrics(
                2.0, 1.0, 1, 1, 0, 0, 0, 20.0 * Math.log10(0.5),
                Double.NaN, false, null, null, null));
        assertThatIllegalArgumentException().isThrownBy(() -> new AudioRepairComparison.Metrics(
                0.0, 1.0, 1, 1, 0, 0, 0, Double.POSITIVE_INFINITY,
                Double.NaN, false, null, null, null));
        assertThatIllegalArgumentException().isThrownBy(() -> new AudioRepairComparison.Metrics(
                1.0, 0.0, 1, 1, 0, 0, 0, Double.NEGATIVE_INFINITY,
                Double.NaN, false, null, null, null));
    }

    @Test
    void silenceHasTransparentMetricsAndNoInventedStereoPhaseMeasurement() {
        AudioData silence = pcm(0, 0, 0, 0);

        AudioRepairComparison comparison = AudioRepairComparison.compare(silence, silence, pcm(0, 0, 0, 0));

        assertThat(comparison.sourceSha256()).isEqualTo(comparison.repairedSha256());
        assertThat(comparison.metrics().sourceRms()).isZero();
        assertThat(comparison.metrics().repairedRms()).isZero();
        assertThat(comparison.metrics().rmsChangeDb()).isZero();
        assertThat(comparison.metrics().sourceNearClipSampleCount()).isZero();
        assertThat(comparison.metrics().repairedNearClipSampleCount()).isZero();
        assertThat(comparison.metrics().snrDbVsReference()).isNaN();
        assertThat(comparison.metrics().hasIndependentReference()).isTrue();
        assertThat(comparison.metrics().sourceStereoCorrelation()).isNull();
        assertThat(comparison.metrics().stereoCorrelationDelta()).isNull();
    }

    @Test
    void silentReferenceKeepsSnrUndefinedWhenCandidateDiffers() {
        AudioData source = pcm(0, 0, 0, 0);
        AudioData candidate = pcm(100, -100, 250, -250);
        AudioData silentReference = pcm(0, 0, 0, 0);

        AudioRepairComparison comparison = AudioRepairComparison.compare(source, candidate, silentReference);

        assertThat(comparison.metrics().hasIndependentReference()).isTrue();
        assertThat(comparison.metrics().changedSampleCount()).isEqualTo(4);
        assertThat(comparison.metrics().snrDbVsReference()).isNaN();
    }

    @Test
    void multichannelPcmDoesNotExposeFirstTwoChannelsAsStereoCorrelation() {
        AudioData source = multichannelPcm(1_000, 1_000, -1_000, 2_000, -2_000, 2_000);
        AudioData repaired = multichannelPcm(1_000, -1_000, 1_000, 2_000, -2_000, 2_000);

        AudioRepairComparison comparison = AudioRepairComparison.compare(source, repaired);

        assertThat(comparison.metrics().sourceStereoCorrelation()).isNull();
        assertThat(comparison.metrics().repairedStereoCorrelation()).isNull();
        assertThat(comparison.metrics().stereoCorrelationDelta()).isNull();
    }

    @Test
    void decodesSignedTwentyFourAndThirtyTwoBitPcmAtFullScaleBoundaries() {
        AudioRepairComparison pcm24 = AudioRepairComparison.compare(
                signedPcm(24, 0x800000, 0x7fffff), signedPcm(24, 0x800000, 0x7fffff));
        assertThat(pcm24.metrics().sourcePeak()).isEqualTo(8_388_608L);
        assertThat(pcm24.metrics().sourceNearClipSampleCount()).isEqualTo(2);

        AudioRepairComparison pcm32 = AudioRepairComparison.compare(
                signedPcm(32, 0x80000000, 0x7fffffff), signedPcm(32, 0x80000000, 0x7fffffff));
        assertThat(pcm32.metrics().sourcePeak()).isEqualTo(2_147_483_648L);
        assertThat(pcm32.metrics().sourceNearClipSampleCount()).isEqualTo(2);
    }

    @Test
    void acceptsExactPcmByteBudgetAndRejectsFirstCompleteFrameAboveIt() {
        int maxBytes = 16 * 1024 * 1024;
        long maxFrames = maxBytes / 2L;
        AudioData exactLimit = new AudioData(new byte[maxBytes], 8_000, 1, 16,
                Duration.ofNanos(maxFrames * 1_000_000_000L / 8_000), AudioFormat.PCM);
        AudioRepairComparison comparison = AudioRepairComparison.compare(exactLimit, exactLimit);
        assertThat(comparison.source().dataLength()).isEqualTo(maxBytes);
        assertThat(comparison.metrics().changedSampleCount()).isZero();

        int bytes = maxBytes + 2;
        long frames = bytes / 2L;
        AudioData oversized = new AudioData(new byte[bytes], 8_000, 1, 16,
                Duration.ofNanos(frames * 1_000_000_000L / 8_000), AudioFormat.PCM);
        assertThatIllegalArgumentException().isThrownBy(() -> AudioRepairComparison.compare(oversized, oversized));
    }

    @Test
    void computesReferenceMetricsForLargeBoundedPcmWithoutPerSamplePayloadCopies() {
        byte[] bytes = new byte[1024 * 1024];
        long frames = bytes.length / 2L;
        Duration duration = Duration.ofNanos(frames * 1_000_000_000L / 8_000);
        AudioData source = new AudioData(bytes, 8_000, 1, 16, duration, AudioFormat.PCM);
        AudioData repaired = new AudioData(bytes.clone(), 8_000, 1, 16, duration, AudioFormat.PCM);
        AudioData reference = new AudioData(bytes.clone(), 8_000, 1, 16, duration, AudioFormat.PCM);

        AudioRepairComparison comparison = AudioRepairComparison.compare(source, repaired, reference);

        assertThat(comparison.metrics().hasIndependentReference()).isTrue();
        assertThat(comparison.metrics().snrDbVsReference()).isNaN();
        assertThat(comparison.metrics().changedSampleCount()).isZero();
    }

    private static AudioData pcm(int... samples) {
        byte[] bytes = new byte[samples.length * 2];
        for (int index = 0; index < samples.length; index++) {
            bytes[index * 2] = (byte) samples[index];
            bytes[index * 2 + 1] = (byte) (samples[index] >>> 8);
        }
        return new AudioData(bytes, 8_000, 1, 16,
                Duration.ofNanos((long) samples.length * 1_000_000_000L / 8_000), AudioFormat.PCM);
    }

    private static int[] samples(byte[] bytes) {
        int[] result = new int[bytes.length / 2];
        for (int index = 0; index < result.length; index++) {
            result[index] = (short) ((bytes[index * 2] & 0xff) | (bytes[index * 2 + 1] << 8));
        }
        return result;
    }

    private static double independentSnrDb(int[] reference, int[] candidate) {
        double signalEnergy = 0.0;
        double errorEnergy = 0.0;
        for (int index = 0; index < reference.length; index++) {
            signalEnergy += (double) reference[index] * reference[index];
            double error = (double) reference[index] - candidate[index];
            errorEnergy += error * error;
        }
        if (signalEnergy == 0.0) return Double.NaN;
        return errorEnergy == 0.0 ? Double.POSITIVE_INFINITY : 10.0 * Math.log10(signalEnergy / errorEnergy);
    }

    private static long independentNearClipCount(int[] interleavedSamples) {
        long count = 0;
        int threshold = (int) Math.ceil(32_767 * 0.999);
        for (int sample : interleavedSamples) if (Math.abs(sample) >= threshold) count++;
        return count;
    }

    private static long independentChangedSampleCount(int[] left, int[] right) {
        long changed = 0;
        for (int index = 0; index < left.length; index++) if (left[index] != right[index]) changed++;
        return changed;
    }

    private static double independentStereoCorrelation(int[] interleavedSamples) {
        int frames = interleavedSamples.length / 2;
        double leftMean = 0.0;
        double rightMean = 0.0;
        for (int frame = 0; frame < frames; frame++) {
            leftMean += interleavedSamples[frame * 2];
            rightMean += interleavedSamples[frame * 2 + 1];
        }
        leftMean /= frames;
        rightMean /= frames;
        double covariance = 0.0;
        double leftEnergy = 0.0;
        double rightEnergy = 0.0;
        for (int frame = 0; frame < frames; frame++) {
            double left = interleavedSamples[frame * 2] - leftMean;
            double right = interleavedSamples[frame * 2 + 1] - rightMean;
            covariance += left * right;
            leftEnergy += left * left;
            rightEnergy += right * right;
        }
        return covariance / Math.sqrt(leftEnergy * rightEnergy);
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK SHA-256 is unavailable", impossible);
        }
    }

    private static AudioData stereo(int... samples) {
        byte[] bytes = new byte[samples.length * 2];
        for (int index = 0; index < samples.length; index++) {
            bytes[index * 2] = (byte) samples[index];
            bytes[index * 2 + 1] = (byte) (samples[index] >>> 8);
        }
        int frames = samples.length / 2;
        return new AudioData(bytes, 8_000, 2, 16,
                Duration.ofNanos((long) frames * 1_000_000_000L / 8_000), AudioFormat.PCM);
    }

    private static AudioData multichannelPcm(int... samples) {
        byte[] bytes = new byte[samples.length * 2];
        for (int index = 0; index < samples.length; index++) {
            bytes[index * 2] = (byte) samples[index];
            bytes[index * 2 + 1] = (byte) (samples[index] >>> 8);
        }
        int frames = samples.length / 3;
        return new AudioData(bytes, 8_000, 3, 16,
                Duration.ofNanos((long) frames * 1_000_000_000L / 8_000), AudioFormat.PCM);
    }

    private static AudioData signedPcm(int bits, int... samples) {
        int sampleBytes = bits / 8;
        byte[] bytes = new byte[samples.length * sampleBytes];
        for (int index = 0; index < samples.length; index++) {
            int value = samples[index];
            for (int byteIndex = 0; byteIndex < sampleBytes; byteIndex++) {
                bytes[index * sampleBytes + byteIndex] = (byte) (value >>> (8 * byteIndex));
            }
        }
        return new AudioData(bytes, 8_000, 1, bits,
                Duration.ofNanos((long) samples.length * 1_000_000_000L / 8_000), AudioFormat.PCM);
    }
}
