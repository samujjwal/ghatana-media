package com.ghatana.audiovideo.observability;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads aggregate resource counters and limits from the current Linux cgroup-v2 subtree.
 * Unsupported, malformed, or unlimited values are represented as {@link Double#NaN}.
 * Limits reflect the current cgroup's configured controller files; an enclosing parent cgroup
 * may impose stricter aggregate limits.
 */
final class CgroupV2ResourceProbe {
    private static final long CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final Object CACHE_LOCK = new Object();
    private static final Pattern MOUNT_ESCAPE = Pattern.compile("\\\\([0-7]{3})");

    private static volatile CacheEntry cached;

    CgroupV2ResourceProbe() {}

    /**
     * Returns the latest immutable cgroup snapshot, refreshing it at most once per second.
     *
     * <p>CPU usage is cumulative for the cgroup subtree. Task counts use the kernel pids
     * controller terminology and include threads and descendant cgroups.
     */
    static Snapshot snapshot() {
        long now = System.nanoTime();
        CacheEntry entry = cached;
        if (isFresh(entry, now)) {
            return entry.snapshot();
        }

        synchronized (CACHE_LOCK) {
            now = System.nanoTime();
            entry = cached;
            if (isFresh(entry, now)) {
                return entry.snapshot();
            }

            Snapshot snapshot = readSnapshot();
            cached = new CacheEntry(System.nanoTime(), snapshot);
            return snapshot;
        }
    }

    private static boolean isFresh(CacheEntry entry, long now) {
        return entry != null && now - entry.createdAtNanos() >= 0
                && now - entry.createdAtNanos() < CACHE_TTL_NANOS;
    }

    private static Snapshot readSnapshot() {
        Path cgroupDirectory = currentCgroupV2Directory();
        if (cgroupDirectory == null) {
            return Snapshot.unavailable();
        }

        return new Snapshot(
                parseCpuQuotaCores(readFile(cgroupDirectory.resolve("cpu.max"))),
                parseCpuUsageSeconds(readFile(cgroupDirectory.resolve("cpu.stat"))),
                parseCounter(readFile(cgroupDirectory.resolve("memory.current"))),
                parseLimit(readFile(cgroupDirectory.resolve("memory.max"))),
                parseCounter(readFile(cgroupDirectory.resolve("pids.current"))),
                parseLimit(readFile(cgroupDirectory.resolve("pids.max"))));
    }

    private static Path currentCgroupV2Directory() {
        return resolveCgroupV2Directory(
                readFile(Path.of("/proc/self/cgroup")), readFile(Path.of("/proc/self/mountinfo")));
    }

    static Path resolveCgroupV2Directory(String cgroupInfo, String mountInfo) {
        String cgroupPath = currentCgroupV2Path(cgroupInfo);
        if (cgroupPath == null) {
            return null;
        }
        if (mountInfo == null) {
            return null;
        }

        Path normalizedCgroupPath;
        try {
            Path declaredCgroupPath = Path.of(cgroupPath);
            if (!declaredCgroupPath.isAbsolute()) {
                return null;
            }
            for (Path segment : declaredCgroupPath) {
                if ("..".equals(segment.toString())) {
                    return null;
                }
            }
            normalizedCgroupPath = declaredCgroupPath.normalize();
        } catch (RuntimeException ignored) {
            return null;
        }

        Mount bestMount = null;
        for (String line : mountInfo.lines().toList()) {
            Mount mount = parseCgroupV2Mount(line);
            if (mount == null || !isWithin(normalizedCgroupPath, mount.root())) {
                continue;
            }
            if (bestMount == null || mount.root().getNameCount() > bestMount.root().getNameCount()) {
                bestMount = mount;
            }
        }

        if (bestMount == null) {
            return null;
        }

        Path relativePath;
        if (normalizedCgroupPath.equals(bestMount.root())) {
            relativePath = Path.of("");
        } else if (bestMount.root().equals(Path.of("/"))) {
            relativePath = normalizedCgroupPath.getRoot().relativize(normalizedCgroupPath);
        } else {
            relativePath = bestMount.root().relativize(normalizedCgroupPath);
        }

        Path resolved = bestMount.mountPoint().resolve(relativePath).normalize();
        return resolved.startsWith(bestMount.mountPoint()) ? resolved : null;
    }

    static String currentCgroupV2Path(String cgroupInfo) {
        if (cgroupInfo == null) {
            return null;
        }

        for (String line : cgroupInfo.lines().toList()) {
            String[] fields = line.split(":", 3);
            if (fields.length == 3 && "0".equals(fields[0]) && fields[1].isEmpty()) {
                return fields[2];
            }
        }
        return null;
    }

    private static Mount parseCgroupV2Mount(String line) {
        int separator = line.indexOf(" - ");
        if (separator < 0) {
            return null;
        }

        String[] mountFields = line.substring(0, separator).split(" ");
        String[] filesystemFields = line.substring(separator + 3).split(" ");
        if (mountFields.length < 5 || filesystemFields.length < 3
                || !"cgroup2".equals(filesystemFields[0])) {
            return null;
        }

        try {
            Path root = Path.of(unescapeMountInfo(mountFields[3])).normalize();
            Path mountPoint = Path.of(unescapeMountInfo(mountFields[4])).normalize();
            if (!root.isAbsolute() || !mountPoint.isAbsolute()) {
                return null;
            }
            return new Mount(root, mountPoint);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static boolean isWithin(Path path, Path root) {
        return path.equals(root) || path.startsWith(root);
    }

    private static String unescapeMountInfo(String value) {
        Matcher matcher = MOUNT_ESCAPE.matcher(value);
        StringBuffer decoded = new StringBuffer();
        while (matcher.find()) {
            char escaped = (char) Integer.parseInt(matcher.group(1), 8);
            matcher.appendReplacement(decoded, Matcher.quoteReplacement(String.valueOf(escaped)));
        }
        matcher.appendTail(decoded);
        return decoded.toString();
    }

    private static String readFile(Path path) {
        try {
            return Files.readString(path).trim();
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }

    static double parseCpuQuotaCores(String cpuMax) {
        if (cpuMax == null) {
            return Double.NaN;
        }
        String[] values = cpuMax.trim().split("\\s+");
        if (values.length != 2 || "max".equals(values[0])) {
            return Double.NaN;
        }
        try {
            BigDecimal quota = new BigDecimal(values[0]);
            BigDecimal period = new BigDecimal(values[1]);
            if (quota.signum() <= 0 || period.signum() <= 0) {
                return Double.NaN;
            }
            double cores = quota.divide(period, java.math.MathContext.DECIMAL64).doubleValue();
            return Double.isFinite(cores) && cores > 0 ? cores : Double.NaN;
        } catch (NumberFormatException | ArithmeticException ignored) {
            return Double.NaN;
        }
    }

    static double parseCpuUsageSeconds(String cpuStat) {
        if (cpuStat == null) {
            return Double.NaN;
        }
        boolean usageFound = false;
        double usageSeconds = Double.NaN;
        for (String line : cpuStat.lines().toList()) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length == 2 && "usage_usec".equals(fields[0])) {
                if (usageFound) {
                    return Double.NaN;
                }
                double microseconds = parseNonNegativeInteger(fields[1]);
                if (!Double.isFinite(microseconds)) {
                    return Double.NaN;
                }
                usageFound = true;
                usageSeconds = microseconds / 1_000_000d;
            }
        }
        return usageSeconds;
    }

    static double parseCounter(String value) {
        return parseNonNegativeInteger(value);
    }

    static double parseLimit(String value) {
        return value == null || "max".equals(value.trim())
                ? Double.NaN : parseNonNegativeInteger(value);
    }

    private static double parseNonNegativeInteger(String value) {
        if (value == null) {
            return Double.NaN;
        }
        try {
            BigInteger integer = new BigInteger(value.trim());
            if (integer.signum() < 0) {
                return Double.NaN;
            }
            double result = integer.doubleValue();
            return Double.isFinite(result) ? result : Double.NaN;
        } catch (NumberFormatException ignored) {
            return Double.NaN;
        }
    }

    record Snapshot(
            double cpuQuotaCores,
            double cpuUsageSeconds,
            double memoryCurrentBytes,
            double memoryLimitBytes,
            double taskCount,
            double taskLimit) {
        private static Snapshot unavailable() {
            return new Snapshot(
                    Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN);
        }
    }

    private record CacheEntry(long createdAtNanos, Snapshot snapshot) {}

    private record Mount(Path root, Path mountPoint) {}
}
