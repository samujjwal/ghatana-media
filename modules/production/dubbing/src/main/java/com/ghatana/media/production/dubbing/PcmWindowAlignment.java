package com.ghatana.media.production.dubbing;

import com.ghatana.media.runtime.MediaCreationContracts;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.ghatana.media.production.dubbing.DubbingOrchestrator.*;

/**
 * Aligns complete PCM16 mono WAV clips to their source windows using the measured sample count.
 * This is clip placement only. It does not measure phonemes, visemes, or visual lip synchronization.
 * Clips that cannot fit are refused; this adapter never trims or time-stretches audio.
 */
public final class PcmWindowAlignment implements AlignmentPort {
    @Override public Capability capability(String targetLocale) {
        if (targetLocale == null || targetLocale.isBlank()) {
            return Capability.unavailable(CapabilityReason.NOT_ADMITTED);
        }
        return Capability.available();
    }

    @Override public AlignmentResult align(AlignmentRequest request) {
        if (request == null || request.ticksPerSecond() < 1 || request.ticksPerSecond() > MAX_SAFE_INTEGER
                || request.sourceDurationTicks() < 1 || request.sourceDurationTicks() > MAX_SAFE_INTEGER
                || request.sourceVersion() == null || request.sourceSegments() == null
                || request.translatedSegments() == null || request.synthesizedAudio() == null) {
            throw invalid();
        }
        Map<String, TranscriptSegment> source = index(request.sourceSegments(), TranscriptSegment::segmentId);
        Map<String, TranslatedSegment> translated = index(request.translatedSegments(), TranslatedSegment::segmentId);
        Map<String, SynthesizedAudio> audio = index(request.synthesizedAudio(), SynthesizedAudio::segmentId);
        if (!source.keySet().equals(translated.keySet()) || !source.keySet().equals(audio.keySet())) throw invalid();
        List<AlignedSegment> result = new ArrayList<>();
        for (TranscriptSegment segment : request.sourceSegments()) {
            TranslatedSegment text = translated.get(segment.segmentId());
            SynthesizedAudio clip = audio.get(segment.segmentId());
            if (segment.endTick() > request.sourceDurationTicks() || text.sourceStartTick() != segment.startTick()
                    || text.sourceEndTick() != segment.endTick() || !request.tenantId().equals(clip.tenantId())
                    || !request.requestId().equals(clip.requestId()) || !request.sourceVersion().equals(clip.sourceVersion())
                    || !request.transcriptVersionId().equals(clip.transcriptVersionId())
                    || !request.targetLocale().equals(clip.targetLocale()) || !request.sourceClockId().equals(clip.sourceClockId())
                    || request.ticksPerSecond() != clip.ticksPerSecond() || request.sourceDurationTicks() != clip.sourceDurationTicks()
                    || segment.startTick() != clip.sourceStartTick() || segment.endTick() != clip.sourceEndTick()) throw invalid();
            byte[] bytes = clip.audioBytes();
            if (!MediaCreationContracts.sha256(bytes).equals(clip.digest())) throw invalid();
            Pcm pcm = inspect(bytes);
            BigInteger numerator = BigInteger.valueOf(pcm.frames()).multiply(BigInteger.valueOf(request.ticksPerSecond()));
            long ticks;
            try {
                ticks = numerator.add(BigInteger.valueOf(pcm.sampleRate() - 1L))
                        .divide(BigInteger.valueOf(pcm.sampleRate())).longValueExact();
            } catch (ArithmeticException overflow) {
                throw invalid();
            }
            if (ticks < 1 || ticks > segment.endTick() - segment.startTick()) throw invalid();
            result.add(new AlignedSegment(segment.segmentId(), clip.digest(), segment.startTick(), segment.startTick() + ticks));
        }
        return new AlignmentResult(request.tenantId(), request.requestId(), request.sourceVersion(),
                request.transcriptVersionId(), request.targetLocale(), request.sourceClockId(), request.ticksPerSecond(),
                request.sourceDurationTicks(), result);
    }

    private static <T> Map<String, T> index(List<T> list, java.util.function.Function<T, String> id) {
        Map<String, T> result = new HashMap<>();
        for (T item : list) {
            if (item == null || result.size() >= MAX_SEGMENTS || id.apply(item) == null
                    || result.putIfAbsent(id.apply(item), item) != null) throw invalid();
        }
        if (result.isEmpty()) throw invalid();
        return result;
    }

    private record Pcm(long frames, int sampleRate) { }

    /** Parse complete RIFF chunks, including padding and optional metadata, without allocating audio copies. */
    private static Pcm inspect(byte[] bytes) {
        if (bytes.length < 44 || !tag(bytes, 0, "RIFF") || !tag(bytes, 8, "WAVE")) throw invalid();
        ByteBuffer in = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        if (Integer.toUnsignedLong(in.getInt(4)) + 8 != bytes.length) throw invalid();
        int rate = 0;
        long frames = 0;
        boolean formatSeen = false, dataSeen = false;
        for (int at = 12; at < bytes.length;) {
            if (bytes.length - at < 8) throw invalid();
            long size = Integer.toUnsignedLong(in.getInt(at + 4));
            int body = at + 8;
            long next = body + size + (size & 1);
            if (next > bytes.length) throw invalid();
            if (tag(bytes, at, "fmt ")) {
                if (formatSeen || size < 16 || in.getShort(body) != 1 || in.getShort(body + 2) != 1
                        || in.getShort(body + 12) != 2 || in.getShort(body + 14) != 16) throw invalid();
                rate = in.getInt(body + 4);
                if (rate < 8_000 || rate > 192_000 || in.getInt(body + 8) != rate * 2) throw invalid();
                formatSeen = true;
            } else if (tag(bytes, at, "data")) {
                if (dataSeen || size == 0 || (size & 1) != 0) throw invalid();
                frames = size / 2;
                dataSeen = true;
            }
            at = (int) next;
        }
        if (!formatSeen || !dataSeen) throw invalid();
        return new Pcm(frames, rate);
    }

    private static boolean tag(byte[] bytes, int at, String value) {
        return new String(bytes, at, 4, StandardCharsets.US_ASCII).equals(value);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("invalid or overflowing source-bound PCM alignment");
    }
}
