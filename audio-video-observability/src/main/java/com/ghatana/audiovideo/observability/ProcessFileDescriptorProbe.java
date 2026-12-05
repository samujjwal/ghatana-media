package com.ghatana.audiovideo.observability;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Best-effort, process-local descriptor observations from Linux procfs. */
final class ProcessFileDescriptorProbe {
    private static final Path OPEN_FDS = Path.of("/proc/self/fd");
    private static final Path PROCESS_LIMITS = Path.of("/proc/self/limits");
    private static final long CACHE_NANOS = 1_000_000_000L;
    private static final Snapshot UNAVAILABLE = new Snapshot(Double.NaN, Double.NaN, Double.NaN);

    private static volatile Snapshot lastSnapshot = UNAVAILABLE;
    private static volatile long lastReadNanos = Long.MIN_VALUE;

    ProcessFileDescriptorProbe() { }

    /** Returns a cached process snapshot; each unavailable or unlimited value is {@link Double#NaN}. */
    static Snapshot snapshot() {
        long now = System.nanoTime();
        long sampledAt = lastReadNanos;
        if (isFresh(now, sampledAt)) return lastSnapshot;

        synchronized (ProcessFileDescriptorProbe.class) {
            now = System.nanoTime();
            sampledAt = lastReadNanos;
            if (isFresh(now, sampledAt)) return lastSnapshot;

            Snapshot current = new Snapshot(readOpenCount(), readLimit(true), readLimit(false));
            lastSnapshot = current;
            lastReadNanos = now;
            return current;
        }
    }

    private static boolean isFresh(long now, long sampledAt) {
        long age = now - sampledAt;
        return sampledAt != Long.MIN_VALUE && age >= 0 && age < CACHE_NANOS;
    }

    private static double readOpenCount() {
        long entries = 0;
        try (DirectoryStream<Path> descriptors = Files.newDirectoryStream(OPEN_FDS)) {
            for (Path ignored : descriptors) entries++;
            // The directory stream used for this probe is itself visible in /proc/self/fd.
            long processDescriptors = entries - 1;
            return processDescriptors < 0 ? Double.NaN : (double) processDescriptors;
        } catch (IOException | SecurityException | UnsupportedOperationException | DirectoryIteratorException unavailable) {
            return Double.NaN;
        }
    }

    private static double readLimit(boolean soft) {
        try {
            List<String> lines = Files.readAllLines(PROCESS_LIMITS, StandardCharsets.US_ASCII);
            for (String line : lines) {
                if (!line.startsWith("Max open files")) continue;
                String[] fields = line.trim().split("\\s+");
                int index = soft ? 3 : 4;
                if (fields.length <= index) return Double.NaN;
                return parseFiniteLimit(fields[index]);
            }
        } catch (IOException | SecurityException | UnsupportedOperationException unavailable) {
            return Double.NaN;
        }
        return Double.NaN;
    }

    private static double parseFiniteLimit(String value) {
        try {
            long limit = Long.parseLong(value);
            return limit < 0 ? Double.NaN : (double) limit;
        } catch (NumberFormatException unavailable) {
            // In procfs, "unlimited" is valid but has no finite metric value.
            return Double.NaN;
        }
    }

    record Snapshot(double openCount, double softLimit, double hardLimit) { }
}
