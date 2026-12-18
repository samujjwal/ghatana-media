package com.ghatana.media.launcher;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Bounded acoustic correspondence between a synthesized PCM segment and its
 * pitch-preserving tempo-adjusted output. This is an estimate, not forced
 * alignment or evidence of visual synchronization.
 */
final class MediaDevDubTempoAlignment {
    private static final int RATE = MediaDevDubTiming.SAMPLE_RATE;
    private static final int HOP = RATE / 100; // 10 ms
    private static final int FFT = 256; // 32 ms at the 8 kHz analysis rate
    private static final int BANDS = 12;
    private static final int MAX_FRAMES = 1200;
    private static final int BAND_RADIUS = 20; // 200 ms around the expected clock
    private static final double MIN_MEAN_SIMILARITY = .83;
    private static final double MIN_LOCAL_SIMILARITY = .55;
    private static final double MIN_ACTIVE_COVERAGE = .80;

    record Mapping(int sourceLength, int targetLength, int[] source, int[] target) {
        long map(long sample) {
            if (sample < 0 || sample > sourceLength) throw new IllegalArgumentException("sample outside source");
            if (sample == sourceLength) return targetLength;
            int at = Arrays.binarySearch(source, (int) sample);
            if (at >= 0) return target[at];
            int right = -at - 1;
            int left = right - 1;
            if (left < 0 || right >= source.length) throw new IllegalArgumentException("invalid mapping");
            return target[left] + Math.round((sample - source[left])
                    * (target[right] - target[left]) / (double) (source[right] - source[left]));
        }
    }

    private record Feature(double[] shape, boolean active) { }
    private record Pair(int source, int target, double similarity) { }

    private MediaDevDubTempoAlignment() { }

    static List<Optional<Mapping>> forSegments(List<MediaDevDubTiming.Placed> placed,
                                               List<MediaDevDubbingRuntime.Synthesized> synthesized) {
        if (placed.size() != synthesized.size()) throw new IllegalArgumentException("segment count mismatch");
        List<Optional<Mapping>> mappings = new ArrayList<>();
        for (int i = 0; i < placed.size(); i++) {
            var p = placed.get(i);
            mappings.add(p.tempoFactor() == 1.0 ? Optional.empty()
                    : align(synthesized.get(i).samples(), p.samples(), p.tempoFactor()));
        }
        return List.copyOf(mappings);
    }

    /** Return no mapping for unsupported, silent, unrelated, or ambiguous audio. */
    static Optional<Mapping> align(short[] source, short[] target, double tempo) {
        if (source == null || target == null || !Double.isFinite(tempo) || tempo <= 1
                || tempo > MediaDevDubTiming.MAX_TEMPO || source.length < RATE / 5 || target.length < RATE / 5
                || source.length > MAX_FRAMES * HOP || target.length > MAX_FRAMES * HOP
                || Math.abs(target.length - source.length / tempo) > Math.max(RATE / 10, source.length / tempo * .03)) {
            return Optional.empty();
        }
        Feature[] a = features(source), b = features(target);
        int n = a.length, m = b.length;
        // Monotone slope-constrained dynamic time warping. A byte per cell
        // records the path; only three cost rows are needed.
        byte[][] previous = new byte[n][m];
        double[][] costs = new double[3][m];
        for (double[] row : costs) Arrays.fill(row, Double.POSITIVE_INFINITY);
        costs[0][0] = 1 - similarity(a[0], b[0]);
        for (int i = 1; i < n; i++) {
            double[] row = costs[i % 3];
            Arrays.fill(row, Double.POSITIVE_INFINITY);
            int center = (int) Math.round(i * (m - 1.0) / (n - 1));
            for (int j = Math.max(1, center - BAND_RADIUS); j <= Math.min(m - 1, center + BAND_RADIUS); j++) {
                double distance = 1 - similarity(a[i], b[j]);
                double best = costs[(i - 1) % 3][j - 1] + distance;
                byte step = 1;
                if (j >= 2) {
                    double candidate = costs[(i - 1) % 3][j - 2] + 1.5 * distance + .025;
                    if (candidate < best) { best = candidate; step = 2; }
                }
                if (i >= 2) {
                    double candidate = costs[(i - 2) % 3][j - 1] + 1.5 * distance + .025;
                    if (candidate < best) { best = candidate; step = 3; }
                }
                row[j] = best;
                previous[i][j] = step;
            }
        }
        if (!Double.isFinite(costs[(n - 1) % 3][m - 1])) return Optional.empty();
        List<Pair> path = new ArrayList<>();
        int i = n - 1, j = m - 1;
        while (true) {
            path.add(new Pair(i, j, similarity(a[i], b[j])));
            if (i == 0 && j == 0) break;
            byte step = previous[i][j];
            if (step == 1) { i--; j--; }
            else if (step == 2) { i--; j -= 2; }
            else if (step == 3) { i -= 2; j--; }
            else return Optional.empty();
            if (i < 0 || j < 0) return Optional.empty();
        }
        java.util.Collections.reverse(path);
        int active = 0, matched = 0, sourceActive = 0, targetActive = 0;
        for (Feature f : a) if (f.active) sourceActive++;
        for (Feature f : b) if (f.active) targetActive++;
        double sum = 0, local = 0;
        int localCount = 0;
        for (Pair p : path) {
            if (!a[p.source].active && !b[p.target].active) continue;
            active++;
            if (a[p.source].active && b[p.target].active) matched++;
            sum += p.similarity;
            local += p.similarity;
            localCount++;
            if (localCount == 10) {
                if (local / localCount < MIN_LOCAL_SIMILARITY) return Optional.empty();
                local = 0; localCount = 0;
            }
        }
        if (active < 5 || matched < MIN_ACTIVE_COVERAGE * Math.max(sourceActive, targetActive)
                || sum / active < MIN_MEAN_SIMILARITY
                || (localCount >= 3 && local / localCount < MIN_LOCAL_SIMILARITY)) return Optional.empty();
        int[] from = new int[path.size() + 1], to = new int[path.size() + 1];
        int used = 1; // zero is the exact start of both PCM streams
        for (Pair p : path) {
            int x = p.source * HOP, y = p.target * HOP;
            if (x > from[used - 1] && y > to[used - 1] && x < source.length && y < target.length) {
                from[used] = x; to[used] = y; used++;
            }
        }
        from[used] = source.length; to[used] = target.length; used++;
        return Optional.of(new Mapping(source.length, target.length, Arrays.copyOf(from, used), Arrays.copyOf(to, used)));
    }

    private static double similarity(Feature a, Feature b) {
        if (!a.active && !b.active) return 1;
        if (a.active != b.active) return 0;
        double dot = 0;
        for (int k = 0; k < BANDS; k++) dot += a.shape[k] * b.shape[k];
        return Math.max(0, Math.min(1, dot));
    }

    /** Hann-windowed log spectral bands on a 10 ms grid, downsampled by averaging. */
    private static Feature[] features(short[] samples) {
        int[] edges = {1, 3, 5, 8, 12, 17, 24, 33, 44, 58, 75, 96, 128};
        int count = (samples.length + HOP - 1) / HOP;
        double[][] bands = new double[count][BANDS];
        double[] energies = new double[count];
        double[] re = new double[FFT], im = new double[FFT];
        double peak = 0;
        for (int frame = 0; frame < count; frame++) {
            Arrays.fill(im, 0);
            for (int k = 0; k < FFT; k++) {
                int at = frame * (HOP / 3) + k - FFT / 2;
                double v = 0;
                if (at >= 0 && 3 * at + 2 < samples.length) {
                    v = (samples[3 * at] + samples[3 * at + 1] + samples[3 * at + 2]) / 98304.0;
                }
                re[k] = v * (.5 - .5 * Math.cos(2 * Math.PI * k / (FFT - 1)));
                energies[frame] += v * v;
            }
            peak = Math.max(peak, energies[frame]);
            fft(re, im);
            for (int band = 0; band < BANDS; band++) {
                double power = 0;
                for (int k = edges[band]; k < edges[band + 1]; k++) power += re[k] * re[k] + im[k] * im[k];
                bands[frame][band] = Math.log(Math.max(1e-10, power / (edges[band + 1] - edges[band])));
            }
        }
        Feature[] result = new Feature[count];
        for (int i = 0; i < count; i++) {
            double mean = Arrays.stream(bands[i]).average().orElse(0), norm = 0;
            for (int k = 0; k < BANDS; k++) { bands[i][k] -= mean; norm += bands[i][k] * bands[i][k]; }
            norm = Math.sqrt(norm);
            if (norm > 1e-9) for (int k = 0; k < BANDS; k++) bands[i][k] /= norm;
            result[i] = new Feature(bands[i], peak > 1e-8 && energies[i] >= peak * .0001 && norm > 1e-9);
        }
        return result;
    }

    private static void fft(double[] re, double[] im) {
        for (int i = 1, j = 0; i < FFT; i++) {
            int bit = FFT >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                double v = re[i]; re[i] = re[j]; re[j] = v;
                v = im[i]; im[i] = im[j]; im[j] = v;
            }
        }
        for (int size = 2; size <= FFT; size <<= 1) {
            double angle = -2 * Math.PI / size;
            double wr0 = Math.cos(angle), wi0 = Math.sin(angle);
            for (int start = 0; start < FFT; start += size) {
                double wr = 1, wi = 0;
                for (int k = 0; k < size / 2; k++) {
                    int a = start + k, b = a + size / 2;
                    double tr = wr * re[b] - wi * im[b], ti = wr * im[b] + wi * re[b];
                    re[b] = re[a] - tr; im[b] = im[a] - ti;
                    re[a] += tr; im[a] += ti;
                    double next = wr * wr0 - wi * wi0;
                    wi = wr * wi0 + wi * wr0; wr = next;
                }
            }
        }
    }
}
