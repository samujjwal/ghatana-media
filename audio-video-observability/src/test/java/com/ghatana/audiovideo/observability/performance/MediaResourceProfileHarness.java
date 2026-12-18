package com.ghatana.audiovideo.observability.performance;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounded test-only profiler for repeatable local Media workload fixtures.
 *
 * <p>This harness measures the current JVM process and caller-supplied operation timings. It does
 * not infer model quality or claim that a synthetic fixture measures any modality provider. GPU,
 * native allocator, connection-pool, network, FFmpeg child-process, and model-specific measures
 * remain explicitly unavailable until an owning adapter supplies those observations.
 */
public final class MediaResourceProfileHarness {
    public static final int[] REQUIRED_CONCURRENCY_LEVELS = {1, 16, 64};
    public static final int MAX_OPERATIONS = 512;
    public static final Duration MAX_BUDGET = Duration.ofSeconds(30);
    public static final int MAX_QUALIFICATION_OPERATIONS_PER_SURFACE = 15_000;
    public static final double STATUS_METADATA_P95_TARGET_MILLIS = 300.0;
    public static final double BOUNDED_ADMISSION_P95_TARGET_MILLIS = 500.0;

    /**
     * Owner-defined Media control-plane qualification load. This is configuration for a future
     * provisioned-host runner; the local fixture below does not enforce cgroups or exercise real
     * status/admission endpoints.
     */
    public static final QualificationSchedule QUALIFICATION_SCHEDULE =
            new QualificationSchedule(50, 50, 30, 1_000, Duration.ofMinutes(5), 3);

    public static final double MAX_RESERVATION_UTILIZATION = 0.80;
    private static final double BASELINE_CPU_CORES = 0.5;
    private static final double PER_JOB_CPU_CORES = 0.1;
    private static final long BASELINE_MEMORY_MIB = 1_024;
    private static final long PER_JOB_MEMORY_MIB = 128;
    private static final int BASELINE_TASKS = 64;
    private static final int PER_JOB_TASKS = 0;
    private static final int BASELINE_FILE_DESCRIPTORS = 128;
    private static final int PER_JOB_FILE_DESCRIPTORS = 8;

    /**
     * Exact PXD-296 control-plane hard limits and reservations for each durable-job concurrency
     * tier. The reservations are checked independently of observations so a fixture cannot be
     * mistaken for an enforcement or qualification result.
     */
    public static final List<ControlPlaneProfile> CONTROL_PLANE_PROFILES = List.of(
            new ControlPlaneProfile(1, 2, 4_096, 128, 4_096),
            new ControlPlaneProfile(16, 4, 8_192, 128, 4_096),
            new ControlPlaneProfile(64, 10, 16_384, 256, 4_096));

    public record QualificationSchedule(
            int statusMetadataRequestsPerSecond,
            int boundedAdmissionsPerSecond,
            int warmupOperationsPerSurface,
            int minimumMeasuredOperationsPerSurface,
            Duration fixedRateWindow,
            int repetitions) {
        public QualificationSchedule {
            Objects.requireNonNull(fixedRateWindow, "fixedRateWindow");
            if (statusMetadataRequestsPerSecond <= 0 || boundedAdmissionsPerSecond <= 0
                    || warmupOperationsPerSurface < 0 || minimumMeasuredOperationsPerSurface <= 0
                    || fixedRateWindow.isNegative() || fixedRateWindow.isZero() || repetitions <= 0
                    || fixedRateWindow.compareTo(Duration.ofMinutes(5)) > 0 || repetitions > 3
                    || warmupOperationsPerSurface > 30 || minimumMeasuredOperationsPerSurface > 1_000) {
                throw new IllegalArgumentException("qualification schedule values must be positive");
            }
        }

        /** The fixed-rate window takes precedence when it initiates more operations than the minimum. */
        public long measuredOperationsPerSurface(int requestsPerSecond) {
            if (requestsPerSecond <= 0) {
                throw new IllegalArgumentException("requestsPerSecond must be positive");
            }
            long fixedRateOperations = Math.multiplyExact(requestsPerSecond, fixedRateWindow.toSeconds());
            long count = Math.max(minimumMeasuredOperationsPerSurface, fixedRateOperations);
            if (count > MAX_QUALIFICATION_OPERATIONS_PER_SURFACE) {
                throw new IllegalArgumentException("qualification operation count exceeds the bounded runner limit");
            }
            return count;
        }
    }

    public record ControlPlaneProfile(
            int concurrency,
            int cpuLimitCores,
            long memoryLimitMib,
            int taskLimit,
            int fileDescriptorLimit) {
        public ControlPlaneProfile {
            if (!isRequiredConcurrency(concurrency) || cpuLimitCores <= 0 || memoryLimitMib <= 0
                    || taskLimit <= 0 || fileDescriptorLimit <= 0) {
                throw new IllegalArgumentException("control-plane profile limits must be positive and plan-aligned");
            }
            if (!isExpectedProfile(concurrency, cpuLimitCores, memoryLimitMib, taskLimit, fileDescriptorLimit)) {
                throw new IllegalArgumentException("control-plane profile does not match the PXD-296 tier limits");
            }
            if (cpuUtilization(concurrency, cpuLimitCores) > MAX_RESERVATION_UTILIZATION
                    || memoryUtilization(concurrency, memoryLimitMib) > MAX_RESERVATION_UTILIZATION
                    || taskUtilization(concurrency, taskLimit) > MAX_RESERVATION_UTILIZATION
                    || fileDescriptorUtilization(concurrency, fileDescriptorLimit) > MAX_RESERVATION_UTILIZATION) {
                throw new IllegalArgumentException("control-plane reservations exceed the 80% ceiling");
            }
        }

        public double cpuReservationUtilization() {
            return cpuUtilization(concurrency, cpuLimitCores);
        }

        public double memoryReservationUtilization() {
            return memoryUtilization(concurrency, memoryLimitMib);
        }

        public double taskReservationUtilization() {
            return taskUtilization(concurrency, taskLimit);
        }

        public double fileDescriptorReservationUtilization() {
            return fileDescriptorUtilization(concurrency, fileDescriptorLimit);
        }

        private static double cpuUtilization(int concurrency, int limit) {
            return (BASELINE_CPU_CORES + concurrency * PER_JOB_CPU_CORES) / limit;
        }

        private static double memoryUtilization(int concurrency, long limit) {
            return (BASELINE_MEMORY_MIB + concurrency * PER_JOB_MEMORY_MIB) / (double) limit;
        }

        private static double taskUtilization(int concurrency, int limit) {
            return (BASELINE_TASKS + concurrency * PER_JOB_TASKS) / (double) limit;
        }

        private static double fileDescriptorUtilization(int concurrency, int limit) {
            return (BASELINE_FILE_DESCRIPTORS + concurrency * PER_JOB_FILE_DESCRIPTORS) / (double) limit;
        }

        private static boolean isExpectedProfile(
                int concurrency, int cpuLimitCores, long memoryLimitMib, int taskLimit, int fileDescriptorLimit) {
            return switch (concurrency) {
                case 1 -> cpuLimitCores == 2 && memoryLimitMib == 4_096
                        && taskLimit == 128 && fileDescriptorLimit == 4_096;
                case 16 -> cpuLimitCores == 4 && memoryLimitMib == 8_192
                        && taskLimit == 128 && fileDescriptorLimit == 4_096;
                case 64 -> cpuLimitCores == 10 && memoryLimitMib == 16_384
                        && taskLimit == 256 && fileDescriptorLimit == 4_096;
                default -> false;
            };
        }
    }


    private static final long SAMPLE_PERIOD_NANOS = TimeUnit.MILLISECONDS.toNanos(10);
    private static final long PROCESS_RESOURCE_SAMPLE_PERIOD_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    private static final long TERMINATION_GRACE_MILLIS = 500;
    private static final AtomicInteger THREAD_SEQUENCE = new AtomicInteger();
    private static final MemoryMXBean MEMORY = ManagementFactory.getMemoryMXBean();
    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
    private static final com.sun.management.OperatingSystemMXBean PROCESS =
            ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean bean
                    ? bean
                    : null;
    private static final com.sun.management.UnixOperatingSystemMXBean UNIX_PROCESS =
            PROCESS instanceof com.sun.management.UnixOperatingSystemMXBean bean
                    ? bean
                    : null;

    public enum Resource {
        PROCESS_CPU_TIME_NANOS,
        HEAP_PEAK_BYTES,
        PROCESS_RSS_BYTES,
        PROCESS_OPEN_FILE_DESCRIPTORS_PEAK,
        PROCESS_FILE_DESCRIPTOR_LIMIT,
        THREAD_PEAK,
        GPU_MEMORY_BYTES,
        NATIVE_MEMORY_BYTES,
        CONNECTION_POOL_SIZE,
        NETWORK_BYTES,
        FFMPEG_CHILD_PROCESSES,
        MODEL_REAL_TIME_FACTOR,
        VIDEO_FRAMES_PER_SECOND,
        CONTAINER_MEMORY_LIMIT_BYTES,
        CONTAINER_CPU_LIMIT_CORES,
        CONTAINER_TASK_LIMIT,
        CONTAINER_MEMORY_CURRENT_SAMPLED_PEAK_BYTES,
        CONTAINER_MEMORY_UTILIZATION_RATIO,
        CONTAINER_CPU_USAGE_NANOS,
        CONTAINER_CPU_UTILIZATION_RATIO,
        CONTAINER_TASK_COUNT_SAMPLED_PEAK,
        CONTAINER_TASK_UTILIZATION_RATIO
    }

    public enum State {
        MEASURED,
        NOT_MEASURED
    }

    public enum Outcome {
        COMPLETED,
        FAILED,
        ABORTED
    }

    public record Reading(State state, double value, String unit, String reason) {
        public Reading {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(unit, "unit");
            Objects.requireNonNull(reason, "reason");
            if (state == State.MEASURED && !Double.isFinite(value)) {
                throw new IllegalArgumentException("measured resource value must be finite");
            }
            if (state == State.MEASURED && value < 0) {
                throw new IllegalArgumentException("measured resource value must be nonnegative");
            }
            if (state == State.NOT_MEASURED && !Double.isNaN(value)) {
                throw new IllegalArgumentException("unmeasured resource value must be NaN");
            }
        }

        static Reading measured(double value, String unit) {
            return new Reading(State.MEASURED, value, unit, "");
        }

        static Reading notMeasured(String unit, String reason) {
            return new Reading(State.NOT_MEASURED, Double.NaN, unit, reason);
        }
    }

    public record Environment(String javaVersion, String javaVendor, String runtimeName,
                              String operatingSystem, String operatingSystemVersion, String architecture,
                              int availableProcessors, String modelProfile, String corpusProfile) {
        public Environment {
            requireProfileValue(javaVersion, "javaVersion");
            requireProfileValue(javaVendor, "javaVendor");
            requireProfileValue(runtimeName, "runtimeName");
            requireProfileValue(operatingSystem, "operatingSystem");
            requireProfileValue(operatingSystemVersion, "operatingSystemVersion");
            requireProfileValue(architecture, "architecture");
            requireProfileValue(modelProfile, "modelProfile");
            requireProfileValue(corpusProfile, "corpusProfile");
            if (availableProcessors < 1) {
                throw new IllegalArgumentException("availableProcessors must be positive");
            }
        }

        private static void requireProfileValue(String value, String name) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(name + " must be explicit");
            }
        }
    }

    public record Report(
            int concurrency,
            int requestedOperations,
            int completedOperations,
            int failedOperations,
            int incompleteOperations,
            Outcome outcome,
            boolean workerPoolTerminated,
            long budgetNanos,
            long elapsedNanos,
            double throughputOperationsPerSecond,
            double p50Millis,
            double p95Millis,
            double p99Millis,
            Environment environment,
            Map<Resource, Reading> resources) {
        public Report {
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(environment, "environment");
            if (!isRequiredConcurrency(concurrency)) {
                throw new IllegalArgumentException("concurrency must be one of 1, 16, or 64");
            }
            if (requestedOperations < 1 || requestedOperations > MAX_OPERATIONS || completedOperations < 0
                    || failedOperations < 0
                    || budgetNanos <= 0 || budgetNanos > MAX_BUDGET.toNanos() || elapsedNanos <= 0
                    || !Double.isFinite(throughputOperationsPerSecond) || throughputOperationsPerSecond < 0
                    || throughputOperationsPerSecond > successfulThroughputUpperBound(
                            completedOperations, failedOperations, elapsedNanos)
                    || incompleteOperations < 0
                    || completedOperations + incompleteOperations != requestedOperations
                    || failedOperations > completedOperations) {
                throw new IllegalArgumentException("report counts and measurements must be within harness bounds");
            }
            validateLatencyPercentiles(p50Millis, p95Millis, p99Millis);
            if (outcome == Outcome.ABORTED && !Double.isNaN(p50Millis)) {
                throw new IllegalArgumentException("aborted profiles cannot report latency percentiles");
            }
            if (outcome == Outcome.COMPLETED && (failedOperations != 0 || incompleteOperations != 0)
                    || outcome == Outcome.FAILED && (failedOperations == 0 || incompleteOperations != 0)) {
                throw new IllegalArgumentException("outcome must match completed, failed, and incomplete counts");
            }
            resources = Map.copyOf(resources);
        }

        /** Stable tab-separated row suitable for a local benchmark artifact. */
        public String toTsv() {
            return String.join("\t",
                    "local-test-workload-no-provider",
                    "NOT_ADMITTED",
                    Integer.toString(concurrency),
                    Integer.toString(requestedOperations),
                    formatMillis(budgetNanos),
                    Integer.toString(completedOperations),
                    Integer.toString(failedOperations),
                    Integer.toString(incompleteOperations),
                    outcome.name(),
                    Boolean.toString(workerPoolTerminated),
                    formatMillis(elapsedNanos),
                    Double.toString(throughputOperationsPerSecond),
                    Double.toString(p50Millis),
                    Double.toString(p95Millis),
                    Double.toString(p99Millis),
                    render(resources.get(Resource.PROCESS_CPU_TIME_NANOS)),
                    render(resources.get(Resource.HEAP_PEAK_BYTES)),
                    render(resources.get(Resource.PROCESS_RSS_BYTES)),
                    render(resources.get(Resource.PROCESS_OPEN_FILE_DESCRIPTORS_PEAK)),
                    render(resources.get(Resource.PROCESS_FILE_DESCRIPTOR_LIMIT)),
                    render(resources.get(Resource.THREAD_PEAK)),
                    render(resources.get(Resource.GPU_MEMORY_BYTES)),
                    render(resources.get(Resource.NATIVE_MEMORY_BYTES)),
                    render(resources.get(Resource.CONNECTION_POOL_SIZE)),
                    render(resources.get(Resource.NETWORK_BYTES)),
                    render(resources.get(Resource.FFMPEG_CHILD_PROCESSES)),
                    render(resources.get(Resource.MODEL_REAL_TIME_FACTOR)),
                    render(resources.get(Resource.VIDEO_FRAMES_PER_SECOND)),
                    render(resources.get(Resource.CONTAINER_MEMORY_LIMIT_BYTES)),
                    render(resources.get(Resource.CONTAINER_CPU_LIMIT_CORES)),
                    render(resources.get(Resource.CONTAINER_TASK_LIMIT)),
                    tsvField(environment.javaVersion()),
                    tsvField(environment.javaVendor()),
                    tsvField(environment.runtimeName()),
                    tsvField(environment.operatingSystem()),
                    tsvField(environment.operatingSystemVersion()),
                    tsvField(environment.architecture()),
                    Integer.toString(environment.availableProcessors()),
                    tsvField(environment.modelProfile()),
                    tsvField(environment.corpusProfile()),
                    render(resources.get(Resource.CONTAINER_MEMORY_CURRENT_SAMPLED_PEAK_BYTES)),
                    render(resources.get(Resource.CONTAINER_MEMORY_UTILIZATION_RATIO)),
                    render(resources.get(Resource.CONTAINER_CPU_USAGE_NANOS)),
                    render(resources.get(Resource.CONTAINER_CPU_UTILIZATION_RATIO)),
                    render(resources.get(Resource.CONTAINER_TASK_COUNT_SAMPLED_PEAK)),
                    render(resources.get(Resource.CONTAINER_TASK_UTILIZATION_RATIO)));
        }

        public static String tsvHeader() {
            return String.join("\t",
                    "scope", "admission", "concurrency", "requested_operations", "budget_ms", "completed_operations",
                    "failed_operations", "incomplete_operations", "outcome", "worker_pool_terminated",
                    "elapsed_ms", "throughput_ops_s", "p50_ms", "p95_ms", "p99_ms",
                    "process_cpu_time_nanos", "heap_sampled_peak_bytes", "process_rss_sampled_peak_bytes",
                    "process_open_file_descriptors_sampled_peak", "process_file_descriptor_limit",
                    "thread_sampled_peak",
                    "gpu_memory_bytes", "native_memory_bytes", "connection_pool_size", "network_bytes",
                    "ffmpeg_child_processes",
                    "model_real_time_factor", "video_frames_per_second", "container_memory_limit_bytes",
                    "container_cpu_limit_cores", "container_task_limit", "java_version", "java_vendor",
                    "runtime_name", "os", "os_version", "architecture", "available_processors",
                    "model_profile", "corpus_profile", "container_memory_current_sampled_peak_bytes",
                    "container_memory_utilization_ratio", "container_cpu_usage_nanos",
                    "container_cpu_utilization_ratio", "container_task_count_sampled_peak",
                    "container_task_utilization_ratio");
        }

        private static double successfulThroughputUpperBound(
                int completedOperations, int failedOperations, long elapsedNanos) {
            int successfulOperations = completedOperations - failedOperations;
            return successfulOperations * 1_000_000_000.0 / elapsedNanos;
        }
    }

    @FunctionalInterface
    public interface Operation {
        void run(int operationIndex) throws Exception;
    }

    static boolean meetsP95Target(String surface, double p95Millis) {
        Objects.requireNonNull(surface, "surface");
        double target = switch (surface) {
            case "status-metadata" -> STATUS_METADATA_P95_TARGET_MILLIS;
            case "bounded-admission" -> BOUNDED_ADMISSION_P95_TARGET_MILLIS;
            default -> throw new IllegalArgumentException("unsupported PXD-296 surface: " + surface);
        };
        return Double.isFinite(p95Millis) && p95Millis >= 0 && p95Millis <= target;
    }

    private record ResourceSnapshot(long heapUsedBytes, int threadCount, OptionalLong processCpuNanos) {}

    /** Values collected together by the existing 250 ms process-resource sampler. */
    private record ProcessResourceSample(OptionalLong rssBytes, OptionalLong openFileDescriptors,
                                         long sampledAtNanos, CgroupSnapshot cgroup) {
        private ProcessResourceSample {
            Objects.requireNonNull(rssBytes, "rssBytes");
            Objects.requireNonNull(openFileDescriptors, "openFileDescriptors");
            Objects.requireNonNull(cgroup, "cgroup");
        }
    }

    static record CgroupSnapshot(Reading memoryCurrentBytes, Reading memoryLimitBytes,
                                 Reading cpuUsageNanos, Reading cpuLimitCores,
                                 Reading taskCurrentCount, Reading taskLimit) {
        CgroupSnapshot {
            Objects.requireNonNull(memoryCurrentBytes, "memoryCurrentBytes");
            Objects.requireNonNull(memoryLimitBytes, "memoryLimitBytes");
            Objects.requireNonNull(cpuUsageNanos, "cpuUsageNanos");
            Objects.requireNonNull(cpuLimitCores, "cpuLimitCores");
            Objects.requireNonNull(taskCurrentCount, "taskCurrentCount");
            Objects.requireNonNull(taskLimit, "taskLimit");
        }

        static CgroupSnapshot unavailable(String reason) {
            return new CgroupSnapshot(
                    Reading.notMeasured("bytes", reason),
                    Reading.notMeasured("bytes", reason),
                    Reading.notMeasured("ns", reason),
                    Reading.notMeasured("cores", reason),
                    Reading.notMeasured("tasks", reason),
                    Reading.notMeasured("tasks", reason));
        }
    }

    static record CgroupUsage(Reading memoryCurrentSampledPeakBytes, Reading memoryLimitBytes,
                              Reading memoryUtilizationRatio, Reading cpuUsageNanos,
                              Reading cpuLimitCores, Reading cpuUtilizationRatio,
                              Reading taskCountSampledPeak, Reading taskLimit,
                              Reading taskUtilizationRatio) {}

    private record CgroupV2Location(Path directory, String unavailableReason) {
        private CgroupV2Location {
            Objects.requireNonNull(unavailableReason, "unavailableReason");
        }

        CgroupSnapshot sample() {
            if (directory == null) return CgroupSnapshot.unavailable(unavailableReason);
            // cgroup-v2 counters are hierarchical: children that inherit this cgroup contribute to these
            // values. This deliberately remains separate from PROCESS_RSS_BYTES, which is JVM-only.
            return parseCgroupSnapshot(
                    readCgroupFile(directory.resolve("memory.current")),
                    readCgroupFile(directory.resolve("memory.max")),
                    readCgroupFile(directory.resolve("cpu.stat")),
                    readCgroupFile(directory.resolve("cpu.max")),
                    readCgroupFile(directory.resolve("pids.current")),
                    readCgroupFile(directory.resolve("pids.max")));
        }
    }

    private record CgroupMount(Path root, Path mountPoint) {}

    private MediaResourceProfileHarness() {}

    /**
     * Execute a bounded batch at one of the plan's registered concurrency levels.
     *
     * <p>Timeout cancellation is cooperative. The result reports whether all worker threads
     * stopped within the grace period; the JVM cannot safely force-kill an uncooperative native
     * call. Native/FFmpeg workloads that need hard process termination must be measured by their
     * process-boundary harness.
     */
    public static Report measure(int concurrency, int operations, Duration budget, Operation operation)
            throws InterruptedException {
        Objects.requireNonNull(budget, "budget");
        Objects.requireNonNull(operation, "operation");
        if (!isRequiredConcurrency(concurrency)) {
            throw new IllegalArgumentException("concurrency must be one of 1, 16, or 64");
        }
        if (operations < 1 || operations > MAX_OPERATIONS) {
            throw new IllegalArgumentException("operations must be between 1 and " + MAX_OPERATIONS);
        }
        if (budget.isZero() || budget.isNegative() || budget.compareTo(MAX_BUDGET) > 0) {
            throw new IllegalArgumentException(
                    "budget must be positive and at most " + MAX_BUDGET.toSeconds() + " seconds");
        }

        var latencies = new ConcurrentLinkedQueue<Long>();
        var snapshots = new ConcurrentLinkedQueue<ResourceSnapshot>();
        var processSamples = new ConcurrentLinkedQueue<ProcessResourceSample>();
        var failures = new AtomicInteger();
        var completed = new AtomicInteger();
        var cancellationRequested = new AtomicBoolean();
        var workerFactory = daemonFactory("media-profile-worker-");
        var workers = new ThreadPoolExecutor(concurrency, concurrency, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(operations), workerFactory, new ThreadPoolExecutor.AbortPolicy());
        workers.prestartAllCoreThreads();
        ScheduledExecutorService sampler = java.util.concurrent.Executors.newScheduledThreadPool(2,
                daemonFactory("media-profile-sampler-"));
        CgroupV2Location cgroup = locateCgroupV2();
        ResourceSnapshot before = snapshot();
        snapshots.add(before);
        processSamples.add(readProcessResourceSample(cgroup));
        sampler.scheduleAtFixedRate(() -> snapshots.add(snapshot()), 0, SAMPLE_PERIOD_NANOS,
                TimeUnit.NANOSECONDS);
        sampler.scheduleAtFixedRate(() -> processSamples.add(readProcessResourceSample(cgroup)),
                PROCESS_RESOURCE_SAMPLE_PERIOD_NANOS, PROCESS_RESOURCE_SAMPLE_PERIOD_NANOS, TimeUnit.NANOSECONDS);

        long started = System.nanoTime();
        long deadline = started + budget.toNanos();
        var futures = new ArrayList<Future<?>>(operations);
        for (int i = 0; i < operations; i++) {
            final int operationIndex = i;
            final long submittedAt = System.nanoTime();
            futures.add(workers.submit(() -> {
                try {
                    operation.run(operationIndex);
                    completed.incrementAndGet();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    // Harness-requested cancellation means the operation did not finish. Keep
                    // it in the incomplete count instead of labeling it as a completed failure.
                    if (!cancellationRequested.get()) {
                        failures.incrementAndGet();
                        completed.incrementAndGet();
                    }
                } catch (Exception failure) {
                    failures.incrementAndGet();
                    completed.incrementAndGet();
                } catch (Error failure) {
                    failures.incrementAndGet();
                    completed.incrementAndGet();
                    throw failure;
                } finally {
                    // Include bounded-queue wait in observed request latency.
                    latencies.add(System.nanoTime() - submittedAt);
                }
            }));
        }

        boolean aborted = false;
        boolean terminated = false;
        try {
            try {
                for (Future<?> future : futures) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        aborted = true;
                        break;
                    }
                    try {
                        future.get(remaining, TimeUnit.NANOSECONDS);
                    } catch (TimeoutException timeout) {
                        aborted = true;
                        break;
                    } catch (java.util.concurrent.ExecutionException alreadyCounted) {
                        // The worker records fatal Errors before rethrowing them so operation
                        // accounting remains terminal; the Future only transports that Error.
                    }
                }
            } catch (InterruptedException interrupted) {
                aborted = true;
                Thread.currentThread().interrupt();
                throw interrupted;
            } finally {
                if (aborted) {
                    cancellationRequested.set(true);
                    futures.forEach(future -> future.cancel(true));
                    workers.shutdownNow();
                } else {
                    workers.shutdown();
                }
            }

            try {
                terminated = workers.awaitTermination(TERMINATION_GRACE_MILLIS, TimeUnit.MILLISECONDS);
                if (!terminated) workers.shutdownNow();
            } catch (InterruptedException interrupted) {
                workers.shutdownNow();
                Thread.currentThread().interrupt();
                throw interrupted;
            }
        } finally {
            sampler.shutdownNow();
        }
        long finished = System.nanoTime();
        ResourceSnapshot after = snapshot();
        snapshots.add(after);
        processSamples.add(readProcessResourceSample(cgroup));

        List<Long> orderedLatencies = new ArrayList<>(latencies);
        orderedLatencies.sort(Comparator.naturalOrder());
        long elapsed = Math.max(1, finished - started);
        int completedCount = completed.get();
        int failedCount = Math.min(failures.get(), completedCount);
        int incompleteCount = Math.max(0, operations - completedCount);
        boolean incompleteProfile = aborted || !terminated || incompleteCount != 0;
        double throughput = Report.successfulThroughputUpperBound(completedCount, failedCount, elapsed);
        Map<Resource, Reading> resources = summarizeResources(before, after, snapshots, processSamples,
                readProcessFileDescriptorLimit());

        return new Report(concurrency, operations, completedCount, failedCount, incompleteCount,
                incompleteProfile ? Outcome.ABORTED : failedCount > 0 ? Outcome.FAILED : Outcome.COMPLETED,
                terminated, budget.toNanos(), elapsed, throughput,
                incompleteProfile ? Double.NaN : percentileMillis(orderedLatencies, 0.50),
                incompleteProfile ? Double.NaN : percentileMillis(orderedLatencies, 0.95),
                incompleteProfile ? Double.NaN : percentileMillis(orderedLatencies, 0.99), environment(), resources);
    }

    private static Map<Resource, Reading> summarizeResources(
            ResourceSnapshot before, ResourceSnapshot after, ConcurrentLinkedQueue<ResourceSnapshot> samples,
            ConcurrentLinkedQueue<ProcessResourceSample> processSamples, Reading processFileDescriptorLimit) {
        var result = new EnumMap<Resource, Reading>(Resource.class);
        if (before.processCpuNanos().isPresent() && after.processCpuNanos().isPresent()) {
            result.put(Resource.PROCESS_CPU_TIME_NANOS, Reading.measured(
                    Math.max(0, after.processCpuNanos().getAsLong() - before.processCpuNanos().getAsLong()), "ns"));
        } else {
            result.put(Resource.PROCESS_CPU_TIME_NANOS,
                    Reading.notMeasured("ns", "The current JVM does not expose process CPU time."));
        }

        int threadPeak = samples.stream().mapToInt(ResourceSnapshot::threadCount).max().orElse(after.threadCount());
        result.put(Resource.HEAP_PEAK_BYTES, summarizeHeapPeak(
                samples.stream().mapToLong(ResourceSnapshot::heapUsedBytes).toArray()));
        result.put(Resource.PROCESS_RSS_BYTES, summarizeProcessRss(
                processSamples.stream().mapToLong(sample -> sample.rssBytes().orElse(-1)).toArray()));
        result.put(Resource.PROCESS_OPEN_FILE_DESCRIPTORS_PEAK, summarizeOpenFileDescriptorPeak(
                processSamples.stream().mapToLong(sample -> sample.openFileDescriptors().orElse(-1)).toArray()));
        result.put(Resource.PROCESS_FILE_DESCRIPTOR_LIMIT, processFileDescriptorLimit);
        result.put(Resource.THREAD_PEAK, Reading.measured(threadPeak, "threads"));
        for (Resource resource : List.of(Resource.GPU_MEMORY_BYTES, Resource.NATIVE_MEMORY_BYTES,
                Resource.CONNECTION_POOL_SIZE, Resource.NETWORK_BYTES, Resource.FFMPEG_CHILD_PROCESSES,
                Resource.MODEL_REAL_TIME_FACTOR, Resource.VIDEO_FRAMES_PER_SECOND)) {
            result.put(resource, Reading.notMeasured(unit(resource),
                    "No owning modality, provider, native-process, or connection-pool probe was registered."));
        }
        CgroupUsage cgroupUsage = summarizeCgroupUsage(processSamples.stream()
                .map(sample -> new CgroupSample(sample.sampledAtNanos(), sample.cgroup()))
                .toList());
        result.put(Resource.CONTAINER_MEMORY_LIMIT_BYTES, cgroupUsage.memoryLimitBytes());
        result.put(Resource.CONTAINER_MEMORY_CURRENT_SAMPLED_PEAK_BYTES,
                cgroupUsage.memoryCurrentSampledPeakBytes());
        result.put(Resource.CONTAINER_MEMORY_UTILIZATION_RATIO, cgroupUsage.memoryUtilizationRatio());
        result.put(Resource.CONTAINER_CPU_LIMIT_CORES, cgroupUsage.cpuLimitCores());
        result.put(Resource.CONTAINER_CPU_USAGE_NANOS, cgroupUsage.cpuUsageNanos());
        result.put(Resource.CONTAINER_CPU_UTILIZATION_RATIO, cgroupUsage.cpuUtilizationRatio());
        result.put(Resource.CONTAINER_TASK_LIMIT, cgroupUsage.taskLimit());
        result.put(Resource.CONTAINER_TASK_COUNT_SAMPLED_PEAK, cgroupUsage.taskCountSampledPeak());
        result.put(Resource.CONTAINER_TASK_UTILIZATION_RATIO, cgroupUsage.taskUtilizationRatio());
        return result;
    }

    static record CgroupSample(long sampledAtNanos, CgroupSnapshot snapshot) {}

    private static ProcessResourceSample readProcessResourceSample(CgroupV2Location cgroup) {
        CgroupSnapshot snapshot = cgroup.sample();
        long cgroupSampledAtNanos = System.nanoTime();
        return new ProcessResourceSample(readProcessRssBytes(), readOpenFileDescriptorCount(),
                cgroupSampledAtNanos, snapshot);
    }

    private static ResourceSnapshot snapshot() {
        long heapUsed = MEMORY.getHeapMemoryUsage().getUsed();
        int threadCount = THREADS.getThreadCount();
        OptionalLong processCpu = OptionalLong.empty();
        if (PROCESS != null) {
            long cpuNanos = PROCESS.getProcessCpuTime();
            if (cpuNanos >= 0) processCpu = OptionalLong.of(cpuNanos);
        }
        return new ResourceSnapshot(heapUsed, Math.max(0, threadCount), processCpu);
    }

    /** Preserve the JVM's -1 unknown sentinel instead of reporting an invented zero-byte peak. */
    static Reading summarizeHeapPeak(long... samples) {
        long peak = -1;
        for (long sample : samples) {
            if (sample < 0) {
                return Reading.notMeasured("bytes", "At least one JVM heap sample was unavailable.");
            }
            peak = Math.max(peak, sample);
        }
        return peak < 0
                ? Reading.notMeasured("bytes", "No JVM heap samples were collected.")
                : Reading.measured(peak, "bytes");
    }

    /** Preserve missing OS samples instead of presenting a partial or fabricated RSS peak. */
    static Reading summarizeProcessRss(long... samples) {
        long peak = -1;
        for (long sample : samples) {
            if (sample < 0) {
                return Reading.notMeasured("bytes", "At least one process RSS sample was unavailable.");
            }
            peak = Math.max(peak, sample);
        }
        return peak < 0
                ? Reading.notMeasured("bytes", "No process RSS samples were collected.")
                : Reading.measured(peak, "bytes");
    }

    /** Preserve missing or invalid samples instead of presenting a partial descriptor peak. */
    static Reading summarizeOpenFileDescriptorPeak(long... samples) {
        long peak = -1;
        for (long sample : samples) {
            if (sample < 0) {
                return Reading.notMeasured("descriptors",
                        "At least one process open file-descriptor sample was unavailable or invalid.");
            }
            peak = Math.max(peak, sample);
        }
        return peak < 0
                ? Reading.notMeasured("descriptors", "No process open file-descriptor samples were collected.")
                : Reading.measured(peak, "descriptors");
    }

    static Reading summarizeProcessFileDescriptorLimit(long maximum) {
        return maximum < 0
                ? Reading.notMeasured("descriptors",
                        "The operating system did not report a valid process file-descriptor limit.")
                : Reading.measured(maximum, "descriptors");
    }

    private static OptionalLong readOpenFileDescriptorCount() {
        if (UNIX_PROCESS == null) return OptionalLong.empty();
        try {
            long count = UNIX_PROCESS.getOpenFileDescriptorCount();
            return count >= 0 ? OptionalLong.of(count) : OptionalLong.empty();
        } catch (RuntimeException unavailable) {
            return OptionalLong.empty();
        }
    }

    private static Reading readProcessFileDescriptorLimit() {
        if (UNIX_PROCESS == null) {
            return Reading.notMeasured("descriptors",
                    "The current operating system does not expose a Unix process file-descriptor limit.");
        }
        try {
            return summarizeProcessFileDescriptorLimit(UNIX_PROCESS.getMaxFileDescriptorCount());
        } catch (RuntimeException unavailable) {
            return Reading.notMeasured("descriptors",
                    "The operating system process file-descriptor limit is unavailable.");
        }
    }

    private static OptionalLong readProcessRssBytes() {
        String operatingSystem = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (operatingSystem.contains("linux")) {
            try {
                Reading reading = parseLinuxProcessRss(Files.readString(Path.of("/proc/self/status")));
                return reading.state() == State.MEASURED
                        ? OptionalLong.of((long) reading.value())
                        : OptionalLong.empty();
            } catch (java.io.IOException | SecurityException unavailable) {
                return OptionalLong.empty();
            }
        }
        if (operatingSystem.contains("mac") || operatingSystem.contains("darwin")) {
            Process process = null;
            try {
                process = new ProcessBuilder("/bin/ps", "-o", "rss=", "-p",
                        Long.toString(ProcessHandle.current().pid()))
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
                if (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(100, TimeUnit.MILLISECONDS);
                    return OptionalLong.empty();
                }
                byte[] output;
                try (var stream = process.getInputStream()) {
                    output = stream.readNBytes(128);
                }
                if (process.exitValue() != 0) return OptionalLong.empty();
                Reading reading = parsePsProcessRss(new String(output, StandardCharsets.UTF_8));
                return reading.state() == State.MEASURED
                        ? OptionalLong.of((long) reading.value())
                        : OptionalLong.empty();
            } catch (java.io.IOException | SecurityException unavailable) {
                return OptionalLong.empty();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                if (process != null) process.destroyForcibly();
                return OptionalLong.empty();
            }
        }
        return OptionalLong.empty();
    }

    static Reading parseLinuxProcessRss(String status) {
        for (String line : status.split("\\R")) {
            if (!line.startsWith("VmRSS:")) continue;
            String[] fields = line.substring("VmRSS:".length()).trim().split("\\s+");
            if (fields.length != 2 || !"kB".equals(fields[1])) break;
            return parseKilobytes(fields[0], "Linux /proc process RSS is invalid.");
        }
        return Reading.notMeasured("bytes", "Linux /proc process RSS is unavailable.");
    }

    static Reading parsePsProcessRss(String output) {
        return parseKilobytes(output.trim(), "The operating-system process RSS command returned invalid output.");
    }

    private static Reading parseKilobytes(String value, String invalidReason) {
        try {
            long kilobytes = Long.parseLong(value);
            if (kilobytes < 0) throw new NumberFormatException();
            return Reading.measured(Math.multiplyExact(kilobytes, 1024L), "bytes");
        } catch (NumberFormatException | ArithmeticException invalid) {
            return Reading.notMeasured("bytes", invalidReason);
        }
    }

    private static Environment environment() {
        return new Environment(Runtime.version().toString(), System.getProperty("java.vendor", "unknown"),
                ManagementFactory.getRuntimeMXBean().getVmName(), System.getProperty("os.name", "unknown"),
                System.getProperty("os.version", "unknown"), System.getProperty("os.arch", "unknown"),
                Runtime.getRuntime().availableProcessors(),
                "NOT_CONFIGURED", "NOT_CONFIGURED");
    }

    /** Resolve the current process's unified cgroup so hierarchical counters include its children. */
    private static CgroupV2Location locateCgroupV2() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) {
            return new CgroupV2Location(null, "Linux cgroup-v2 is unavailable on this operating system.");
        }
        try {
            Optional<Path> directory = resolveCgroupV2Directory(
                    Files.readString(Path.of("/proc/self/cgroup")),
                    Files.readString(Path.of("/proc/self/mountinfo")));
            return directory.map(path -> new CgroupV2Location(path, ""))
                    .orElseGet(() -> new CgroupV2Location(null,
                            "The current process has no resolvable unified cgroup-v2 mount."));
        } catch (java.io.IOException | SecurityException unavailable) {
            return new CgroupV2Location(null, "Linux process cgroup-v2 membership is not exposed.");
        }
    }

    /**
     * Map the unified membership path to its cgroup2 mount. Inputs are procfs records, not caller paths;
     * normalization and prefix checks still keep a malformed membership from escaping the mount.
     */
    static Optional<Path> resolveCgroupV2Directory(String processCgroup, String mountInfo) {
        if (processCgroup == null || mountInfo == null) return Optional.empty();
        Path cgroupPath = null;
        for (String line : processCgroup.split("\\R")) {
            String[] fields = line.split(":", 3);
            if (fields.length != 3 || !"0".equals(fields[0]) || !fields[1].isEmpty()) continue;
            if (cgroupPath != null) return Optional.empty();
            try {
                Path candidate = Path.of(fields[2]);
                if (!candidate.isAbsolute() || containsParentTraversal(candidate)) return Optional.empty();
                cgroupPath = candidate.normalize();
            } catch (java.nio.file.InvalidPathException invalid) {
                return Optional.empty();
            }
        }
        if (cgroupPath == null) return Optional.empty();

        CgroupMount best = null;
        for (String line : mountInfo.split("\\R")) {
            String[] halves = line.split(" - ", 2);
            if (halves.length != 2) continue;
            String[] mountFields = halves[0].trim().split("\\s+");
            String[] filesystemFields = halves[1].trim().split("\\s+");
            if (mountFields.length < 5 || filesystemFields.length < 2
                    || !"cgroup2".equals(filesystemFields[0])) continue;
            try {
                Path root = Path.of(decodeMountInfoPath(mountFields[3]));
                Path mountPoint = Path.of(decodeMountInfoPath(mountFields[4]));
                if (!root.isAbsolute() || !mountPoint.isAbsolute()
                        || containsParentTraversal(root) || containsParentTraversal(mountPoint)) continue;
                root = root.normalize();
                mountPoint = mountPoint.normalize();
                if (!cgroupPath.startsWith(root)) continue;
                if (best == null || root.getNameCount() > best.root().getNameCount()) {
                    best = new CgroupMount(root, mountPoint);
                }
            } catch (java.nio.file.InvalidPathException invalid) {
                // Ignore malformed mount records and keep looking for a valid cgroup2 mount.
            }
        }
        if (best == null) return Optional.empty();
        Path resolved = best.mountPoint().resolve(best.root().relativize(cgroupPath)).normalize();
        return resolved.startsWith(best.mountPoint()) ? Optional.of(resolved) : Optional.empty();
    }

    private static boolean containsParentTraversal(Path path) {
        for (Path component : path) {
            if ("..".equals(component.toString())) return true;
        }
        return false;
    }

    private static String decodeMountInfoPath(String value) {
        StringBuilder decoded = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char current = value.charAt(i);
            if (current == '\\' && i + 3 < value.length()
                    && isOctal(value.charAt(i + 1)) && isOctal(value.charAt(i + 2))
                    && isOctal(value.charAt(i + 3))) {
                int code = (value.charAt(i + 1) - '0') * 64
                        + (value.charAt(i + 2) - '0') * 8 + value.charAt(i + 3) - '0';
                decoded.append((char) code);
                i += 3;
            } else {
                decoded.append(current);
            }
        }
        return decoded.toString();
    }

    private static boolean isOctal(char value) {
        return value >= '0' && value <= '7';
    }

    private static String readCgroupFile(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8).trim();
        } catch (java.io.IOException | SecurityException unavailable) {
            return null;
        }
    }

    static CgroupSnapshot parseCgroupSnapshot(String memoryCurrent, String memoryLimit,
                                              String cpuStat, String cpuLimit,
                                              String taskCurrent, String taskLimit) {
        return new CgroupSnapshot(parseMemoryCurrent(memoryCurrent), parseMemoryLimit(memoryLimit),
                parseCgroupCpuUsage(cpuStat), parseCpuLimit(cpuLimit),
                parseTaskCurrent(taskCurrent), parseTaskLimit(taskLimit));
    }

    static Reading parseMemoryCurrent(String value) {
        return parseCgroupCounter(value, "bytes", "The cgroup memory.current value is");
    }

    static Reading parseTaskCurrent(String value) {
        return parseCgroupCounter(value, "tasks", "The cgroup pids.current value is");
    }

    private static Reading parseCgroupCounter(String value, String unit, String description) {
        if (value == null || value.isBlank()) {
            return Reading.notMeasured(unit, description + " unavailable.");
        }
        try {
            long counter = Long.parseLong(value.trim());
            return counter >= 0 ? Reading.measured(counter, unit)
                    : Reading.notMeasured(unit, description + " invalid.");
        } catch (NumberFormatException invalid) {
            return Reading.notMeasured(unit, description + " invalid.");
        }
    }

    static Reading parseCgroupCpuUsage(String cpuStat) {
        if (cpuStat == null || cpuStat.isBlank()) {
            return Reading.notMeasured("ns", "The cgroup cpu.stat usage is unavailable.");
        }
        boolean usageFound = false;
        long usageMicros = -1;
        for (String line : cpuStat.split("\\R")) {
            if (line.isBlank()) continue;
            String[] fields = line.trim().split("\\s+");
            if (fields.length != 2) return Reading.notMeasured("ns", "The cgroup cpu.stat is invalid.");
            final long value;
            try {
                value = Long.parseLong(fields[1]);
            } catch (NumberFormatException invalid) {
                return Reading.notMeasured("ns", "The cgroup cpu.stat is invalid.");
            }
            if (value < 0) return Reading.notMeasured("ns", "The cgroup cpu.stat is invalid.");
            if ("usage_usec".equals(fields[0])) {
                if (usageFound) return Reading.notMeasured("ns", "The cgroup cpu.stat usage is duplicated.");
                usageFound = true;
                usageMicros = value;
            }
        }
        if (!usageFound) return Reading.notMeasured("ns", "The cgroup cpu.stat usage is unavailable.");
        try {
            return Reading.measured(Math.multiplyExact(usageMicros, 1_000L), "ns");
        } catch (ArithmeticException overflow) {
            return Reading.notMeasured("ns", "The cgroup cpu.stat usage exceeds the supported range.");
        }
    }

    static Reading parseMemoryLimit(String value) {
        if (value == null || value.isBlank()) {
            return Reading.notMeasured("bytes", "The cgroup memory limit is unavailable.");
        }
        value = value.trim();
        if ("max".equals(value)) return Reading.notMeasured("bytes", "The cgroup memory limit is unlimited.");
        try {
            long bytes = Long.parseLong(value);
            return bytes >= 0 ? Reading.measured(bytes, "bytes")
                    : Reading.notMeasured("bytes", "The cgroup memory limit is invalid.");
        } catch (NumberFormatException invalid) {
            return Reading.notMeasured("bytes", "The cgroup memory limit is invalid.");
        }
    }

    static Reading parseCpuLimit(String value) {
        if (value == null || value.isBlank()) {
            return Reading.notMeasured("cores", "The cgroup CPU limit is unavailable.");
        }
        String[] fields = value.trim().split("\\s+");
        if (fields.length == 2 && "max".equals(fields[0])) {
            return Reading.notMeasured("cores", "The cgroup CPU limit is unlimited.");
        }
        try {
            if (fields.length != 2) throw new NumberFormatException();
            long quota = Long.parseLong(fields[0]);
            long period = Long.parseLong(fields[1]);
            if (quota <= 0 || period <= 0) throw new NumberFormatException();
            double cores = (double) quota / period;
            return Double.isFinite(cores) && cores > 0
                    ? Reading.measured(cores, "cores")
                    : Reading.notMeasured("cores", "The cgroup CPU limit is invalid.");
        } catch (NumberFormatException invalid) {
            return Reading.notMeasured("cores", "The cgroup CPU limit is invalid.");
        }
    }

    static Reading parseTaskLimit(String value) {
        if (value == null || value.isBlank()) {
            return Reading.notMeasured("tasks", "The cgroup task limit is unavailable.");
        }
        value = value.trim();
        if ("max".equals(value)) {
            return Reading.notMeasured("tasks", "The cgroup task limit is unlimited.");
        }
        try {
            long tasks = Long.parseLong(value);
            return tasks >= 0 ? Reading.measured(tasks, "tasks")
                    : Reading.notMeasured("tasks", "The cgroup task limit is invalid.");
        } catch (NumberFormatException invalid) {
            return Reading.notMeasured("tasks", "The cgroup task limit is invalid.");
        }
    }

    static CgroupUsage summarizeCgroupUsage(List<CgroupSample> samples) {
        List<CgroupSample> ordered = samples.stream()
                .sorted(Comparator.comparingLong(CgroupSample::sampledAtNanos)).toList();
        Reading memoryPeak = summarizeCgroupPeak(ordered, CgroupSnapshot::memoryCurrentBytes, "bytes");
        Reading memoryLimit = summarizeStableCgroupLimit(ordered, CgroupSnapshot::memoryLimitBytes, "bytes");
        Reading memoryRatio = utilizationRatio(memoryPeak, memoryLimit, "memory");
        Reading cpuUsage = summarizeCgroupCpuUsage(ordered);
        Reading cpuLimit = summarizeStableCgroupLimit(ordered, CgroupSnapshot::cpuLimitCores, "cores");
        long intervalNanos = ordered.size() < 2
                ? 0
                : ordered.getLast().sampledAtNanos() - ordered.getFirst().sampledAtNanos();
        Reading cpuRatio = cpuUtilizationRatio(cpuUsage, intervalNanos, cpuLimit);
        Reading taskPeak = summarizeCgroupPeak(ordered, CgroupSnapshot::taskCurrentCount, "tasks");
        Reading taskLimit = summarizeStableCgroupLimit(ordered, CgroupSnapshot::taskLimit, "tasks");
        Reading taskRatio = utilizationRatio(taskPeak, taskLimit, "task count");
        return new CgroupUsage(memoryPeak, memoryLimit, memoryRatio, cpuUsage, cpuLimit, cpuRatio,
                taskPeak, taskLimit, taskRatio);
    }

    private static Reading summarizeCgroupPeak(List<CgroupSample> samples,
                                                java.util.function.Function<CgroupSnapshot, Reading> reading,
                                                String unit) {
        if (samples.isEmpty()) return Reading.notMeasured(unit, "No cgroup-v2 samples were collected.");
        double peak = 0;
        for (CgroupSample sample : samples) {
            Reading current = reading.apply(sample.snapshot());
            if (current.state() != State.MEASURED) {
                return Reading.notMeasured(unit, current.reason());
            }
            peak = Math.max(peak, current.value());
        }
        return Reading.measured(peak, unit);
    }

    private static Reading summarizeStableCgroupLimit(List<CgroupSample> samples,
                                                       java.util.function.Function<CgroupSnapshot, Reading> reading,
                                                       String unit) {
        if (samples.isEmpty()) return Reading.notMeasured(unit, "No cgroup-v2 samples were collected.");
        Reading first = reading.apply(samples.getFirst().snapshot());
        if (first.state() != State.MEASURED) return first;
        for (int i = 1; i < samples.size(); i++) {
            Reading next = reading.apply(samples.get(i).snapshot());
            if (next.state() != State.MEASURED) return Reading.notMeasured(unit, next.reason());
            if (Double.compare(first.value(), next.value()) != 0) {
                return Reading.notMeasured(unit, "The cgroup limit changed during the profile.");
            }
        }
        return first;
    }

    private static Reading summarizeCgroupCpuUsage(List<CgroupSample> samples) {
        if (samples.size() < 2) return Reading.notMeasured("ns", "At least two cgroup CPU samples are required.");
        double first = -1;
        double previous = -1;
        for (CgroupSample sample : samples) {
            Reading current = sample.snapshot().cpuUsageNanos();
            if (current.state() != State.MEASURED) return Reading.notMeasured("ns", current.reason());
            if (previous >= 0 && current.value() < previous) {
                return Reading.notMeasured("ns", "The cgroup CPU counter decreased during the profile.");
            }
            if (first < 0) first = current.value();
            previous = current.value();
        }
        return Reading.measured(previous - first, "ns");
    }

    static Reading utilizationRatio(Reading usage, Reading limit, String resourceName) {
        if (usage.state() != State.MEASURED) {
            return Reading.notMeasured("ratio", resourceName + " usage is unavailable: " + usage.reason());
        }
        if (limit.state() != State.MEASURED) {
            return Reading.notMeasured("ratio", resourceName + " limit is unavailable: " + limit.reason());
        }
        if (limit.value() <= 0) {
            return Reading.notMeasured("ratio", resourceName + " limit must be positive to compute utilization.");
        }
        double ratio = usage.value() / limit.value();
        return Double.isFinite(ratio)
                ? Reading.measured(ratio, "ratio")
                : Reading.notMeasured("ratio", resourceName + " utilization is outside the supported range.");
    }

    static Reading cpuUtilizationRatio(Reading cpuUsageNanos, long elapsedNanos, Reading cpuLimitCores) {
        if (elapsedNanos <= 0) {
            return Reading.notMeasured("ratio", "The cgroup CPU sample interval is unavailable.");
        }
        if (cpuUsageNanos.state() != State.MEASURED) {
            return Reading.notMeasured("ratio", "CPU usage is unavailable: " + cpuUsageNanos.reason());
        }
        if (cpuLimitCores.state() != State.MEASURED) {
            return Reading.notMeasured("ratio", "CPU limit is unavailable: " + cpuLimitCores.reason());
        }
        if (cpuLimitCores.value() <= 0) {
            return Reading.notMeasured("ratio", "CPU limit must be positive to compute utilization.");
        }
        double ratio = cpuUsageNanos.value() / ((double) elapsedNanos * cpuLimitCores.value());
        return Double.isFinite(ratio)
                ? Reading.measured(ratio, "ratio")
                : Reading.notMeasured("ratio", "CPU utilization is outside the supported range.");
    }

    private static double percentileMillis(List<Long> sortedNanos, double percentile) {
        if (sortedNanos.isEmpty()) return Double.NaN;
        int index = Math.max(0, (int) Math.ceil(percentile * sortedNanos.size()) - 1);
        return sortedNanos.get(Math.min(index, sortedNanos.size() - 1)) / 1_000_000.0;
    }

    private static boolean isRequiredConcurrency(int value) {
        for (int concurrency : REQUIRED_CONCURRENCY_LEVELS) {
            if (concurrency == value) return true;
        }
        return false;
    }

    private static void validateLatencyPercentiles(double p50Millis, double p95Millis, double p99Millis) {
        if (Double.isNaN(p50Millis) && Double.isNaN(p95Millis) && Double.isNaN(p99Millis)) return;
        if (!Double.isFinite(p50Millis) || !Double.isFinite(p95Millis) || !Double.isFinite(p99Millis)
                || p50Millis < 0 || p95Millis < p50Millis || p99Millis < p95Millis) {
            throw new IllegalArgumentException("latency percentiles must be all unavailable or finite and ordered");
        }
    }

    private static String unit(Resource resource) {
        return switch (resource) {
            case GPU_MEMORY_BYTES, NATIVE_MEMORY_BYTES, NETWORK_BYTES, CONTAINER_MEMORY_LIMIT_BYTES,
                    CONTAINER_MEMORY_CURRENT_SAMPLED_PEAK_BYTES, PROCESS_RSS_BYTES -> "bytes";
            case PROCESS_OPEN_FILE_DESCRIPTORS_PEAK, PROCESS_FILE_DESCRIPTOR_LIMIT -> "descriptors";
            case CONNECTION_POOL_SIZE, FFMPEG_CHILD_PROCESSES -> "count";
            case MODEL_REAL_TIME_FACTOR, CONTAINER_MEMORY_UTILIZATION_RATIO, CONTAINER_CPU_UTILIZATION_RATIO,
                    CONTAINER_TASK_UTILIZATION_RATIO -> "ratio";
            case VIDEO_FRAMES_PER_SECOND -> "frames/s";
            case CONTAINER_CPU_LIMIT_CORES -> "cores";
            case CONTAINER_TASK_LIMIT, CONTAINER_TASK_COUNT_SAMPLED_PEAK -> "tasks";
            case PROCESS_CPU_TIME_NANOS, CONTAINER_CPU_USAGE_NANOS -> "ns";
            case HEAP_PEAK_BYTES -> "bytes";
            case THREAD_PEAK -> "threads";
        };
    }

    private static String render(Reading reading) {
        if (reading == null) return "NOT_MEASURED:not reported";
        if (reading.state() == State.NOT_MEASURED) {
            String reason = reading.reason().replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
            return "NOT_MEASURED:" + reason;
        }
        return Double.toString(reading.value());
    }

    private static String formatMillis(long nanos) {
        return Double.toString(nanos / 1_000_000.0);
    }

    private static String tsvField(String value) {
        if (value == null) return "";
        StringBuilder sanitized = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            sanitized.append(Character.isISOControl(character) ? ' ' : character);
        }
        return sanitized.toString();
    }

    private static ThreadFactory daemonFactory(String prefix) {
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + THREAD_SEQUENCE.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
