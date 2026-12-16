package com.ghatana.media.launcher;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Selects at most three real, exactly representable video frames inside observed speech intervals. */
final class MediaDevGroundedSpeechFrames {
    private static final int MAX_SEGMENTS = 5000;
    private static final int MAX_FRAMES = 200_000;

    private record Frame(int ordinal, long pts, long micros) { }
    record Selection(int ordinal, long pts) { }

    private MediaDevGroundedSpeechFrames() { }

    static List<Selection> select(long[] pts, MediaDevGroundedClock clock,
                                  List<MediaDevGroundedEvidence.Item> speech) {
        if (pts == null || pts.length > MAX_FRAMES || speech == null || speech.size() > MAX_SEGMENTS
                || !clock.video().present()) throw new IllegalArgumentException("invalid sampling inputs");
        var stream = clock.video();
        BigInteger scale = BigInteger.valueOf(stream.timebaseNum()).multiply(BigInteger.valueOf(1_000_000));
        BigInteger denominator = BigInteger.valueOf(stream.timebaseDen());
        long step = denominator.divide(denominator.gcd(scale)).longValueExact();
        List<Frame> frames = new ArrayList<>();
        for (int i = 0; i < pts.length; i++) {
            if (pts[i] < 0 || pts[i] % step != 0) continue;
            long micros = MediaDevGroundedClock.ticksToMicros(pts[i], stream.timebaseNum(), stream.timebaseDen());
            if (micros >= clock.containerStartMicros() && micros < clock.containerEndMicros()) {
                frames.add(new Frame(i, pts[i], micros));
            }
        }
        frames.sort(Comparator.comparingLong(Frame::micros).thenComparingInt(Frame::ordinal));
        List<MediaDevGroundedEvidence.Item> intervals = speech.stream()
                .filter(item -> item.kind() == MediaDevGroundedEvidence.Kind.TRANSCRIPT_SEGMENT
                        && item.text() != null && !item.text().isBlank()
                        && item.startMicros() <= item.endMicros()
                        && item.startMicros() >= clock.containerStartMicros() - MediaDevGroundedEvidence.TIME_TOLERANCE_MICROS
                        && item.endMicros() <= clock.containerEndMicros() + MediaDevGroundedEvidence.TIME_TOLERANCE_MICROS)
                .sorted(Comparator.comparingLong(MediaDevGroundedEvidence.Item::startMicros)
                        .thenComparingLong(MediaDevGroundedEvidence.Item::endMicros)).toList();
        Map<Integer, Frame> candidates = new LinkedHashMap<>();
        for (var interval : intervals) {
            int low = lowerBound(frames, interval.startMicros());
            int high = upperBound(frames, interval.endMicros());
            if (low >= high) continue;
            // Compare doubled timestamps to avoid overflow and loss of precision at the midpoint.
            BigInteger midpointTwice = BigInteger.valueOf(interval.startMicros()).add(BigInteger.valueOf(interval.endMicros()));
            int left = low, right = high;
            while (left < right) {
                int mid = (left + right) >>> 1;
                if (BigInteger.valueOf(frames.get(mid).micros()).shiftLeft(1).compareTo(midpointTwice) < 0) left = mid + 1;
                else right = mid;
            }
            int chosen = Math.min(left, high - 1);
            if (chosen > low && distance(frames.get(chosen - 1), midpointTwice)
                    .compareTo(distance(frames.get(chosen), midpointTwice)) <= 0) chosen--;
            Frame frame = frames.get(chosen);
            candidates.putIfAbsent(frame.ordinal(), frame);
        }
        List<Frame> ordered = candidates.values().stream()
                .sorted(Comparator.comparingLong(Frame::micros).thenComparingInt(Frame::ordinal)).toList();
        int count = Math.min(MediaDevGroundedLocalChildren.FRAME_SAMPLES, ordered.size());
        List<Selection> selected = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int index = count == 1 ? 0 : (int) Math.round(i * (ordered.size() - 1) / (double) (count - 1));
            Frame frame = ordered.get(index);
            selected.add(new Selection(frame.ordinal(), frame.pts()));
        }
        return List.copyOf(selected);
    }

    private static BigInteger distance(Frame frame, BigInteger midpointTwice) {
        return BigInteger.valueOf(frame.micros()).shiftLeft(1).subtract(midpointTwice).abs();
    }

    private static int lowerBound(List<Frame> frames, long value) {
        int low = 0, high = frames.size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (frames.get(mid).micros() < value) low = mid + 1;
            else high = mid;
        }
        return low;
    }

    private static int upperBound(List<Frame> frames, long value) {
        int low = 0, high = frames.size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (frames.get(mid).micros() <= value) low = mid + 1;
            else high = mid;
        }
        return low;
    }
}
