package com.ghatana.media.production.dubbing;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static com.ghatana.media.production.dubbing.DubbingOrchestrator.*;
import static com.ghatana.media.runtime.MediaCreationContracts.sha256;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PcmWindowAlignmentTest {
    private static final SourceVersion SOURCE = new SourceVersion("source", "source-v1");
    private static final VoiceIdentity VOICE = new VoiceIdentity("stock-voice", "voice-v1");

    @Test
    void measuresCompleteClipsInSourceTicksAndPreservesSourceOrder() {
        byte[] first = wav(24_000, 12_001);
        byte[] second = wav(48_000, 24_000);
        AlignmentRequest request = request(first, second, "clock");
        AlignmentResult result = new PcmWindowAlignment().align(request);

        assertThat(result.sourceVersion()).isEqualTo(SOURCE);
        assertThat(result.sourceClockId()).isEqualTo("clock");
        assertThat(result.ticksPerSecond()).isEqualTo(1000);
        assertThat(result.segments()).containsExactly(
                new AlignedSegment("seg-1", sha256(first), 100, 601),
                new AlignedSegment("seg-2", sha256(second), 1200, 1700));
    }

    @Test
    void rejectsOverflowMalformedAudioAndMismatchedClockWithoutTruncation() {
        byte[] valid = wav(24_000, 12_000);
        assertThatThrownBy(() -> new PcmWindowAlignment().align(request(wav(24_000, 24_001), valid, "clock")))
                .isInstanceOf(IllegalArgumentException.class);
        byte[] malformed = valid.clone();
        malformed[4] = 0;
        assertThatThrownBy(() -> new PcmWindowAlignment().align(request(malformed, valid, "clock")))
                .isInstanceOf(IllegalArgumentException.class);
        AlignmentRequest original = request(valid, valid, "different-clock");
        AlignmentRequest mismatch = new AlignmentRequest(original.tenantId(), original.requestId(), SOURCE,
                original.transcriptVersionId(), original.targetLocale(), "clock", original.ticksPerSecond(),
                original.sourceDurationTicks(), original.sourceSegments(), original.translatedSegments(),
                original.synthesizedAudio());
        assertThatThrownBy(() -> new PcmWindowAlignment().align(mismatch)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refusesMismatchedDigestAndMissingOrDuplicateSegments() {
        byte[] valid = wav(24_000, 12_000);
        AlignmentRequest original = request(valid, valid, "clock");
        SynthesizedAudio first = original.synthesizedAudio().get(0);
        SynthesizedAudio bad = new SynthesizedAudio(first.tenantId(), first.requestId(), first.sourceVersion(),
                first.transcriptVersionId(), first.targetLocale(), first.voice(), first.sourceClockId(),
                first.ticksPerSecond(), first.sourceDurationTicks(), first.sourceStartTick(), first.sourceEndTick(),
                first.segmentId(), valid, "0".repeat(64));
        for (List<SynthesizedAudio> clips : List.of(List.of(bad, original.synthesizedAudio().get(1)),
                List.of(first), List.of(first, first))) {
            AlignmentRequest altered = new AlignmentRequest(original.tenantId(), original.requestId(), SOURCE,
                    original.transcriptVersionId(), original.targetLocale(), original.sourceClockId(),
                    original.ticksPerSecond(), original.sourceDurationTicks(), original.sourceSegments(),
                    original.translatedSegments(), clips);
            assertThatThrownBy(() -> new PcmWindowAlignment().align(altered)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void composedOrchestratorUsesMeasuredPcmAndRefusesAnOverlongClip() {
        var rights = new RightsConsentPort() {
            @Override public RightsDecision evaluate(RightsScope scope) {
                return new RightsDecision(RightsStatus.ALLOW, "test-authority", "test-decision");
            }
            @Override public boolean isCurrent(RightsScope scope, RightsDecision decision) { return true; }
        };
        var translation = new TranslationPort() {
            @Override public Capability capability(String from, String to) { return Capability.available(); }
            @Override public TranslationResult translate(TranslationRequest r) {
                return new TranslationResult(r.tenantId(), r.requestId(), r.sourceVersion(), r.transcriptVersionId(),
                        r.sourceLocale(), r.targetLocale(), r.sourceClockId(), r.ticksPerSecond(), r.sourceDurationTicks(),
                        List.of(new TranslatedSegment("seg-1", "uno", 100, 1100)));
            }
        };
        var transcript = new TranscriptRevision("transcript-v1", SOURCE, "en", "clock", 1000, 3000,
                List.of(new TranscriptSegment("seg-1", "one", 100, 1100)));
        var request = new Request("tenant", "request", SOURCE, transcript, "es", VOICE, "dubbing");
        for (int frames : List.of(12_000, 24_001)) {
            var synthesis = new SynthesisPort() {
                @Override public Capability capability(String locale, VoiceIdentity voice) { return Capability.available(); }
                @Override public SynthesizedAudio synthesize(SynthesisRequest r) {
                    byte[] audio = wav(24_000, frames);
                    return new SynthesizedAudio(r.tenantId(), r.requestId(), r.sourceVersion(), r.transcriptVersionId(),
                            r.targetLocale(), r.voice(), r.sourceClockId(), r.ticksPerSecond(), r.sourceDurationTicks(),
                            r.sourceStartTick(), r.sourceEndTick(), r.segmentId(), audio, sha256(audio));
                }
            };
            DubbingResult result = DubbingOrchestrator.withPcmWindowAlignment(rights, translation, synthesis).dub(request);
            if (frames == 12_000) {
                assertThat(result.status()).isEqualTo(ResultStatus.COMPLETED);
                assertThat(result.segments()).singleElement().satisfies(segment -> {
                    assertThat(segment.alignedStartTick()).isEqualTo(100);
                    assertThat(segment.alignedEndTick()).isEqualTo(600);
                });
            } else {
                assertThat(result.status()).isEqualTo(ResultStatus.OUTCOME_UNKNOWN);
                assertThat(result.reason()).contains(Reason.PROVIDER_OUTCOME_UNKNOWN);
                assertThat(result.segments()).isEmpty();
            }
        }
    }

    private static AlignmentRequest request(byte[] first, byte[] second, String clock) {
        List<TranscriptSegment> source = List.of(new TranscriptSegment("seg-1", "one", 100, 1100),
                new TranscriptSegment("seg-2", "two", 1200, 2200));
        List<TranslatedSegment> translated = List.of(new TranslatedSegment("seg-2", "dos", 1200, 2200),
                new TranslatedSegment("seg-1", "uno", 100, 1100));
        return new AlignmentRequest("tenant", "request", SOURCE, "transcript-v1", "es", clock, 1000, 3000,
                source, translated, List.of(clip("seg-2", 1200, 2200, second, clock),
                clip("seg-1", 100, 1100, first, clock)));
    }

    private static SynthesizedAudio clip(String id, long start, long end, byte[] wav, String clock) {
        return new SynthesizedAudio("tenant", "request", SOURCE, "transcript-v1", "es", VOICE, clock, 1000,
                3000, start, end, id, wav, sha256(wav));
    }

    private static byte[] wav(int rate, int frames) {
        ByteBuffer b = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + frames * 2)
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1)
                .putShort((short) 1).putInt(rate).putInt(rate * 2).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(frames * 2);
        return b.array();
    }
}
