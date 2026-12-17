package com.ghatana.media.launcher;

import com.ghatana.media.launcher.MediaDevDubTiming.Fit;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Pure fit/assembly rules of the DEV_ONLY dubbing lane; the audio is synthetic constant-amplitude samples. */
class MediaDevDubTimingTest {
    @Test
    void activityTimingMeasuresPlacedPcmAndDoesNotClaimVisualSynchronization() throws Exception {
        short[] samples = new short[MediaDevDubTiming.samplesFor(300)];
        java.util.Arrays.fill(samples, MediaDevDubTiming.samplesFor(30), MediaDevDubTiming.samplesFor(70), (short) 1000);
        java.util.Arrays.fill(samples, MediaDevDubTiming.samplesFor(100), MediaDevDubTiming.samplesFor(130), (short) 1000);
        java.util.Arrays.fill(samples, MediaDevDubTiming.samplesFor(230), MediaDevDubTiming.samplesFor(260), (short) 1000);
        var placed = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("seg", 1000, 1500, samples), null);
        var timing = MediaDevDubTiming.activityTiming(List.of(placed));
        assertThat(timing).containsEntry("status", "PCM_ACTIVITY_ONLY").containsEntry("ticksPerSecond", 24000);
        assertThat(timing.get("regions")).isEqualTo(List.of(
                java.util.Map.of("segmentId", "seg", "startTick", 1030L * 24, "endTickExclusive", 1130L * 24),
                java.util.Map.of("segmentId", "seg", "startTick", 1230L * 24, "endTickExclusive", 1260L * 24)));
        assertThat(timing.get("note").toString()).contains("do not identify words", "visual lip");
    }

    @Test
    void silenceAndIsolatedImpulsesDoNotBecomeActivityAndExcessIsExplicit() throws Exception {
        short[] impulse = new short[MediaDevDubTiming.samplesFor(100)];
        impulse[100] = Short.MAX_VALUE;
        var silent = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("silent", 0, 100, impulse), null);
        assertThat(MediaDevDubTiming.activityTiming(List.of(silent)))
                .containsEntry("status", "NO_ACTIVITY_DETECTED").containsEntry("regions", List.of());
        var active = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("active", 0, 100, tone(30, (short) 1000)), null);
        assertThat(MediaDevDubTiming.activityTiming(java.util.Collections.nCopies(4097, active)))
                .containsEntry("status", "ACTIVITY_LIMIT_EXCEEDED").containsEntry("regions", List.of());
    }

    @Test
    void measuresThePinnedStockNarrationOnItsPlacedSampleClock() throws Exception {
        java.nio.file.Path root = java.nio.file.Path.of("").toAbsolutePath();
        var relative = java.nio.file.Path.of("examples/media-reference-pack/j16-generated-stock-v2/stock-speech.wav");
        while (root != null && !java.nio.file.Files.isRegularFile(root.resolve(relative))) root = root.getParent();
        assertThat(root).isNotNull();
        byte[] wav = java.nio.file.Files.readAllBytes(root.resolve(relative));
        assertThat(MediaDevProjectRenderRuntime.sha256Hex(wav))
                .isEqualTo("1ce6942625a39df70e2663907111cc661a542127fa86a67abfd55a888e7d5fbe");
        short[] pcm = MediaDevDubTiming.decodeWav(wav);
        var placed = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("stock", 500, 8000, pcm), null);
        var timing = MediaDevDubTiming.activityTiming(List.of(placed));
        assertThat(timing).containsEntry("status", "PCM_ACTIVITY_ONLY");
        var regions = (List<?>) timing.get("regions");
        assertThat(regions).isNotEmpty();
        long previous = 500L * 24;
        for (Object item : regions) {
            var region = (java.util.Map<?, ?>) item;
            long start = ((Number) region.get("startTick")).longValue();
            long end = ((Number) region.get("endTickExclusive")).longValue();
            assertThat(start).isGreaterThanOrEqualTo(previous);
            assertThat(end).isGreaterThan(start).isLessThanOrEqualTo(500L * 24 + pcm.length);
            previous = end;
        }
    }

    @Test
    void emptySynthesizedOrAdjustedAudioCannotBecomeAFittingSegment() {
        assertThatThrownBy(() -> MediaDevDubTiming.fit(
                new MediaDevDubTiming.Segment("empty", 0, 1000, new short[0]), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MediaDevDubTiming.fit(
                new MediaDevDubTiming.Segment("long", 0, 1000, tone(1100, (short) 1)),
                (samples, tempo) -> new short[0])).isInstanceOf(IOException.class);
    }

    @Test
    void aFractionalMillisecondBeyondTheWindowIsNeverSilentlyTruncated() throws Exception {
        short[] samples = new short[24_001];
        samples[24_000] = 1234;
        var placed = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("segment", 0, 1000, samples), null);
        assertThat(placed.fit()).isEqualTo(Fit.OVERFLOW);
        assertThat(placed.overflowMillis()).isEqualTo(1);
        assertThat(MediaDevDubTiming.unaccommodated(List.of(placed), false)).hasSize(1);
        assertThat(MediaDevDubTiming.assemble(List.of(placed), 1000)[24_000]).isEqualTo((short) 1234);
    }

    /** Constant-amplitude audio of the given duration at 24 kHz. */
    static short[] tone(long millis, short amplitude) {
        short[] samples = new short[MediaDevDubTiming.samplesFor(millis)];
        java.util.Arrays.fill(samples, amplitude);
        return samples;
    }

    /** A tempo adjuster that compresses by dropping samples (no encoder involved), recording each requested factor. */
    static final class DroppingAdjuster implements MediaDevDubTiming.TempoAdjuster {
        final java.util.List<Double> factors = new java.util.ArrayList<>();

        @Override public short[] adjust(short[] samples, double tempo) throws IOException {
            factors.add(tempo);
            short[] out = new short[(int) Math.floor(samples.length / tempo)];
            for (int i = 0; i < out.length; i++) out[i] = samples[(int) Math.min(samples.length - 1, Math.round(i * tempo))];
            return out;
        }
    }

    @Test
    void aSegmentThatFitsIsPlacedUnchangedAtItsWindowStart() throws Exception {
        var placed = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("seg-0001", 1000, 4000, tone(2500, (short) 500)),
                new DroppingAdjuster());
        assertThat(placed.fit()).isEqualTo(Fit.FITS);
        assertThat(placed.tempoFactor()).isEqualTo(1.0);
        assertThat(placed.naturalMillis()).isEqualTo(2500);
        assertThat(placed.dubMillis()).isEqualTo(2500);
        assertThat(placed.placedStartMillis()).isEqualTo(1000);
        assertThat(placed.placedEndMillis()).isEqualTo(3500);
        assertThat(placed.windowMillis()).isEqualTo(3000);
        assertThat(placed.overflow()).isFalse();
    }

    @Test
    void aSlightlyLongSegmentIsSpedUpByABoundedTempoThatMakesItFit() throws Exception {
        DroppingAdjuster adjuster = new DroppingAdjuster();
        var placed = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("seg-0001", 0, 2000, tone(2400, (short) 500)), adjuster);
        assertThat(placed.fit()).isEqualTo(Fit.TEMPO_ADJUSTED);
        assertThat(placed.tempoFactor()).isBetween(1.19, 1.25);
        assertThat(placed.dubMillis()).isLessThanOrEqualTo(2000);
        assertThat(placed.naturalMillis()).isEqualTo(2400);
        assertThat(placed.overflowMillis()).isZero();
        assertThat(adjuster.factors).allSatisfy(factor -> assertThat(factor).isBetween(1.0, MediaDevDubTiming.MAX_TEMPO));
    }

    @Test
    void theTempoBoundIsExactAndAnythingBeyondItIsOverflowNeverTruncation() throws Exception {
        DroppingAdjuster adjuster = new DroppingAdjuster();
        var placed = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("seg-0001", 0, 2000, tone(4000, (short) 500)), adjuster);
        assertThat(placed.fit()).isEqualTo(Fit.OVERFLOW);
        assertThat(placed.tempoFactor()).isEqualTo(MediaDevDubTiming.MAX_TEMPO);
        assertThat(placed.naturalMillis()).isEqualTo(4000);
        assertThat(placed.dubMillis()).as("the sped-up audio is kept whole: 4000 / 1.25").isEqualTo(3200);
        assertThat(placed.samples()).hasSize(MediaDevDubTiming.samplesFor(3200));
        assertThat(placed.overflowMillis()).isEqualTo(1200);
        assertThat(placed.overflow()).isTrue();
    }

    @Test
    void withoutATempoAdjusterALongSegmentIsOverflowAtTempoOne() throws Exception {
        var placed = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("seg-0001", 0, 2000, tone(2400, (short) 500)), null);
        assertThat(placed.fit()).isEqualTo(Fit.OVERFLOW);
        assertThat(placed.tempoFactor()).isEqualTo(1.0);
        assertThat(placed.dubMillis()).isEqualTo(2400);
        assertThat(placed.overflowMillis()).isEqualTo(400);
    }

    @Test
    void theRefusePolicyRefusesEveryOverflowAndSpillOnlyRefusesACollision() throws Exception {
        DroppingAdjuster adjuster = new DroppingAdjuster();
        var first = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("seg-0001", 0, 2000, tone(4000, (short) 500)), adjuster);
        var second = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("seg-0002", 3000, 5000, tone(1000, (short) 700)), adjuster);
        assertThat(MediaDevDubTiming.unaccommodated(List.of(first, second), false)).singleElement()
                .satisfies(overflow -> {
                    assertThat(overflow.segmentId()).isEqualTo("seg-0001");
                    assertThat(overflow.reason()).isEqualTo("EXCEEDS_WINDOW_AT_MAX_TEMPO");
                    assertThat(overflow.requiredTempo()).isEqualTo(2.0);
                });
        // Spill: 3200 ms of audio from 0 ends at 3200 ms, after the next window starts at 3000 ms: a collision.
        assertThat(MediaDevDubTiming.unaccommodated(List.of(first, second), true)).singleElement()
                .satisfies(overflow -> assertThat(overflow.reason()).isEqualTo("SPILL_COLLIDES_WITH_NEXT_SEGMENT"));
        var spaced = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("seg-0002", 3300, 5000, tone(1000, (short) 700)), adjuster);
        assertThat(MediaDevDubTiming.unaccommodated(List.of(first, spaced), true)).isEmpty();
    }

    @Test
    void assemblyPlacesEachSegmentAtItsSourceWindowStartWithSilenceBetween() throws Exception {
        var a = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("seg-0001", 500, 1500, tone(800, (short) 1000)), null);
        var b = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("seg-0002", 2000, 3000, tone(900, (short) 2000)), null);
        short[] track = MediaDevDubTiming.assemble(List.of(a, b), 3000);
        assertThat(MediaDevDubTiming.millis(track.length)).isBetween(3000L, 3001L);
        assertThat(track[MediaDevDubTiming.samplesFor(499)]).isZero();
        assertThat(track[MediaDevDubTiming.samplesFor(500)]).isEqualTo((short) 1000);
        assertThat(track[MediaDevDubTiming.samplesFor(1299)]).isEqualTo((short) 1000);
        assertThat(track[MediaDevDubTiming.samplesFor(1500)]).as("silence in the gap").isZero();
        assertThat(track[MediaDevDubTiming.samplesFor(1999)]).isZero();
        assertThat(track[MediaDevDubTiming.samplesFor(2000)]).isEqualTo((short) 2000);
        assertThat(track[MediaDevDubTiming.samplesFor(2899)]).isEqualTo((short) 2000);
        assertThat(track[MediaDevDubTiming.samplesFor(2950)]).isZero();
    }

    @Test
    void overlappingSegmentsAreSummedWithClippingNotWrapped() throws Exception {
        var a = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("seg-0001", 0, 1000, tone(1000, (short) 30000)), null);
        var b = MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("seg-0002", 0, 1000, tone(1000, (short) 30000)), null);
        short[] track = MediaDevDubTiming.assemble(List.of(a, b), 1000);
        assertThat(track[100]).isEqualTo(Short.MAX_VALUE);
    }

    @Test
    void wavEncodingRoundTripsAndOnlyMono24kPcm16IsDecoded() {
        short[] samples = {0, 1, -1, 32767, -32768};
        byte[] wav = MediaDevDubTiming.encodeWav(samples);
        assertThat(wav).hasSize(44 + 10);
        assertThat(MediaDevDubTiming.decodeWav(wav)).containsExactly(samples);
        byte[] stereo = wav.clone();
        stereo[22] = 2;
        assertThatThrownBy(() -> MediaDevDubTiming.decodeWav(stereo)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MediaDevDubTiming.decodeWav(new byte[10])).isInstanceOf(IllegalArgumentException.class);
        byte[] wrongRate = wav.clone();
        wrongRate[24] = 0;
        assertThatThrownBy(() -> MediaDevDubTiming.decodeWav(wrongRate)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsIncompleteOrInconsistentPcmRatherThanReturningTruncatedAudio() {
        byte[] wav = MediaDevDubTiming.encodeWav(new short[] {1, 2, 3});
        byte[] truncated = java.util.Arrays.copyOf(wav, wav.length - 2);
        byte[] oversizedData = wav.clone();
        java.nio.ByteBuffer.wrap(oversizedData).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(40, 100);
        byte[] oddData = wav.clone();
        java.nio.ByteBuffer.wrap(oddData).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(40, 5);
        byte[] invalidAlignment = wav.clone();
        java.nio.ByteBuffer.wrap(invalidAlignment).order(java.nio.ByteOrder.LITTLE_ENDIAN).putShort(32, (short) 1);
        byte[] invalidRate = wav.clone();
        java.nio.ByteBuffer.wrap(invalidRate).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(28, 1);
        for (byte[] invalid : java.util.List.of(truncated, oversizedData, oddData, invalidAlignment, invalidRate)) {
            assertThatThrownBy(() -> MediaDevDubTiming.decodeWav(invalid))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void malformedSynthesizerOutputReturnsTypedUnknownWithoutRetryingTheProvider() {
        assertThatThrownBy(() -> MediaDevDubbingRuntime.decodeSynthesizedWav(new byte[44]))
                .isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class, failure -> {
                    assertThat(failure.status()).isEqualTo(503);
                    assertThat(failure.code()).isEqualTo("DUB_OUTCOME_UNKNOWN");
                    assertThat(failure.details()).containsEntry("registered", false);
                });
    }

    @Test
    void aProvenanceCommentChunkMakesBytesDifferWithoutTouchingTheSamples() throws Exception {
        short[] samples = {0, 5, -5, 1000, 0};
        byte[] plain = MediaDevDubTiming.encodeWav(samples);
        byte[] first = MediaDevDubTiming.encodeWav(samples, "media.dev.dub request=a translation=x");
        byte[] second = MediaDevDubTiming.encodeWav(samples, "media.dev.dub request=b translation=x");
        assertThat(first).isNotEqualTo(plain).isNotEqualTo(second);
        assertThat(MediaDevDubTiming.decodeWav(first)).containsExactly(samples);
        assertThat(MediaDevDubTiming.decodeWav(second)).containsExactly(samples);
        // The data chunk bytes are identical and the declared RIFF size covers the trailing chunk.
        assertThat(java.util.Arrays.copyOfRange(first, 44, 54)).isEqualTo(java.util.Arrays.copyOfRange(plain, 44, 54));
        assertThat(java.nio.ByteBuffer.wrap(first).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(4)).isEqualTo(first.length - 8);
    }

    @Test
    void emptyOrNonPositiveWindowsAndOversizedTracksAreRefused() {
        assertThatThrownBy(() -> MediaDevDubTiming.fit(new MediaDevDubTiming.Segment("s", 1000, 1000, tone(100, (short) 1)), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MediaDevDubTiming.assemble(List.of(), MediaDevDubTiming.MAX_TRACK_MILLIS + 1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
