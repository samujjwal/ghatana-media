package com.ghatana.audio.video.vision.tracking;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Deterministic multi-object tracker, algorithm id {@value #ALGORITHM}. No model, no randomness, no clock.
 *
 * <p>For each sampled frame, in increasing PTS order:
 * <ol>
 *   <li>Every live track (observed within the last {@code maxMissedFrames + 1} sampled frames) is compared with
 *       every detection that has the same label (case-sensitive). The pair score is
 *       {@code max(IoU(lastBox, detection), IoU(predictedBox, detection))}, where {@code predictedBox} extrapolates
 *       the last two observations linearly in PTS time (constant velocity; no prediction for a one-observation
 *       track).</li>
 *   <li>Pairs scoring at least {@code minIou} are sorted by score descending, ties broken by lower track number then
 *       lower detection index, and assigned greedily; each track and detection is used at most once.</li>
 *   <li>Every unassigned detection starts a new track numbered {@code T0001, T0002, ...} in order of first
 *       appearance (frame, then detection index).</li>
 * </ol>
 * Identical inputs therefore always yield identical tracks. It is a plain greedy association (not Hungarian), so
 * crowded scenes with heavily overlapping same-label objects can swap identities; that limitation is documented, not
 * hidden.
 *
 * @doc.type class
 * @doc.purpose Greedy IoU plus label multi-object tracker over source-PTS-ordered detections
 * @doc.layer product
 * @doc.pattern Algorithm
 */
public final class GreedyIouTracker {
    public static final String ALGORITHM = "GREEDY_IOU_LABEL_V1";

    /** One detection in one frame. */
    public record Detection(String label, SourceBox box) {
        public Detection {
            if (label == null || label.isBlank()) {
                throw new IllegalArgumentException("detection label must be non-blank");
            }
            if (box == null) throw new IllegalArgumentException("detection box is required");
        }
    }

    /** One box of one track at one exact frame. */
    public record Observation(int frameIndex, long pts, SourceBox box) { }

    /** A finished track. */
    public record Track(String trackId, String label, List<Observation> observations) {
        public Track { observations = List.copyOf(observations); }
        public int firstFrameIndex() { return observations.get(0).frameIndex(); }
        public int lastFrameIndex() { return observations.get(observations.size() - 1).frameIndex(); }
    }

    private static final class Live {
        final int number;
        final String label;
        final List<Observation> observations = new ArrayList<>();
        int lastOrdinal;
        Live(int number, String label) { this.number = number; this.label = label; }
        Observation last() { return observations.get(observations.size() - 1); }
    }

    private final double minIou;
    private final int maxMissedFrames;
    private final List<Live> all = new ArrayList<>();
    private int ordinal = -1;
    private long lastPts = Long.MIN_VALUE;
    private int lastFrameIndex = -1;

    public GreedyIouTracker(double minIou, int maxMissedFrames) {
        if (!(minIou > 0 && minIou < 1)) throw new IllegalArgumentException("minIou must be within (0, 1)");
        if (maxMissedFrames < 0 || maxMissedFrames > 16) {
            throw new IllegalArgumentException("maxMissedFrames must be within [0, 16]");
        }
        this.minIou = minIou;
        this.maxMissedFrames = maxMissedFrames;
    }

    /** Feeds the detections of the next sampled frame; source frame index and PTS must both increase strictly. */
    public void update(int frameIndex, long pts, List<Detection> detections) {
        List<Detection> frameDetections = snapshotDetections(detections);
        if (frameIndex < 0) throw new IllegalArgumentException("frame index must be non-negative");
        if (frameIndex <= lastFrameIndex) {
            throw new IllegalArgumentException("frames must be fed in strictly increasing source frame index order");
        }
        if (lastFrameIndex >= 0 && pts <= lastPts) {
            throw new IllegalArgumentException("frames must be fed in strictly increasing PTS order");
        }
        lastPts = pts;
        lastFrameIndex = frameIndex;
        ordinal++;
        record Pair(double score, Live track, int detection) { }
        List<Pair> pairs = new ArrayList<>();
        for (Live track : all) {
            if (ordinal - track.lastOrdinal > maxMissedFrames + 1) continue;
            SourceBox predicted = predict(track, pts);
            for (int i = 0; i < frameDetections.size(); i++) {
                Detection detection = frameDetections.get(i);
                if (!track.label.equals(detection.label())) continue;
                double score = Math.max(track.last().box().iou(detection.box()),
                        predicted == null ? 0 : predicted.iou(detection.box()));
                if (score >= minIou) pairs.add(new Pair(score, track, i));
            }
        }
        pairs.sort(Comparator.<Pair>comparingDouble(pair -> -pair.score())
                .thenComparingInt(pair -> pair.track().number).thenComparingInt(Pair::detection));
        Set<Live> usedTracks = new HashSet<>();
        Set<Integer> usedDetections = new HashSet<>();
        for (Pair pair : pairs) {
            if (usedTracks.contains(pair.track()) || usedDetections.contains(pair.detection())) continue;
            usedTracks.add(pair.track());
            usedDetections.add(pair.detection());
            pair.track().observations.add(new Observation(frameIndex, pts, frameDetections.get(pair.detection()).box()));
            pair.track().lastOrdinal = ordinal;
        }
        for (int i = 0; i < frameDetections.size(); i++) {
            if (usedDetections.contains(i)) continue;
            Live fresh = new Live(all.size() + 1, frameDetections.get(i).label());
            fresh.observations.add(new Observation(frameIndex, pts, frameDetections.get(i).box()));
            fresh.lastOrdinal = ordinal;
            all.add(fresh);
        }
    }

    private static List<Detection> snapshotDetections(List<Detection> detections) {
        if (detections == null) throw new IllegalArgumentException("detections are required");
        List<Detection> snapshot = new ArrayList<>();
        for (Detection detection : detections) {
            if (detection == null) throw new IllegalArgumentException("detection entries must be non-null");
            snapshot.add(detection);
        }
        return List.copyOf(snapshot);
    }

    private static SourceBox predict(Live track, long pts) {
        int n = track.observations.size();
        if (n < 2) return null;
        Observation a = track.observations.get(n - 2);
        Observation b = track.observations.get(n - 1);
        double before = distance(b.pts(), a.pts());
        if (before <= 0) return null;
        double ratio = distance(pts, b.pts()) / before;
        return new SourceBox(b.box().x() + (b.box().x() - a.box().x()) * ratio,
                b.box().y() + (b.box().y() - a.box().y()) * ratio, b.box().width(), b.box().height());
    }

    /** Preserve small differences near long boundaries and avoid overflow across zero. */
    private static double distance(long later, long earlier) {
        try {
            return Math.subtractExact(later, earlier);
        } catch (ArithmeticException overflow) {
            return (double) later - (double) earlier;
        }
    }

    /** All tracks in id order (including single-observation tracks). */
    public List<Track> tracks() {
        List<Track> out = new ArrayList<>(all.size());
        for (Live live : all) {
            out.add(new Track(String.format("T%04d", live.number), live.label, live.observations));
        }
        return out;
    }
}
