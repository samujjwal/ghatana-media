package com.ghatana.audiovideo.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.ThreadMXBean;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.DoubleSupplier;
import java.time.Instant;

/**
 * Bounded-cardinality metrics for Media job processing and delivery.
 *
 * <p>No tenant, request, job, attempt, provider credential, or content value is accepted as a
 * metric tag. Use traces with access controls for per-operation diagnosis; these metrics remain
 * aggregate and tenant-safe.
 */
public final class MediaWorkflowMetrics {
    public static final String CONTRACT_VERSION = "v1";
    private static final Set<String> SERVICES = Set.of(
            "launcher", "stt", "tts", "vision", "multimodal", "ai-voice", "unknown");
    private static final MemoryMXBean MEMORY = ManagementFactory.getMemoryMXBean();
    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
    private static final Runtime JVM_RUNTIME = Runtime.getRuntime();
    private static final com.sun.management.OperatingSystemMXBean PROCESS =
            ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean bean
                    ? bean : null;

    public enum Event {
        UNKNOWN,
        RETRY,
        FENCED,
        DENIED,
        PUBLICATION_AMBIGUOUS
    }

    public enum Stage {
        REQUEST,
        RENDER,
        POLICY,
        JOB,
        ATTEMPT,
        OUTBOX,
        PROVIDER,
        CONSUMER
    }

    /** Bounded modality labels used by the modality instrumentation added in Wave 2. */
    public enum Modality {
        STT("stt"),
        TTS("tts"),
        VISION("vision"),
        MULTIMODAL("multimodal");

        private final String label;

        Modality(String label) {
            this.label = label;
        }
    }

    /** Actual service boundaries; execution class is derived and cannot be supplied by callers. */
    public enum Boundary {
        ADMISSION("admission", "control"),
        QUEUE_WAIT("queue_wait", "control"),
        PROVIDER("provider", "model"),
        DECODE("decode", "model"),
        RESPONSE("response", "control");

        private final String label;
        private final String executionClass;

        Boundary(String label, String executionClass) {
            this.label = label;
            this.executionClass = executionClass;
        }
    }

    /** Outcome for a measured boundary; UNKNOWN is deliberately distinct from success. */
    public enum Outcome {
        SUCCESS("success"),
        UNKNOWN("unknown"),
        FAILURE("failure");

        private final String label;

        Outcome(String label) {
            this.label = label;
        }
    }

    /** Fixed capture source-kind labels; never accepts session or source identifiers. */
    public enum CaptureKind {
        AUDIO("audio"),
        VIDEO("video"),
        MULTIMODAL("multimodal");

        private final String label;

        CaptureKind(String label) {
            this.label = label;
        }
    }

    /** Provider readiness vocabulary exported without tenant or request identity. */
    public enum ProviderReadiness {
        HEALTHY,
        DEGRADED,
        UNAVAILABLE
    }

    /** Fixed optional bridge states; bridge health is reported separately from core readiness. */
    public enum BridgeStatus {
        DISABLED,
        NOT_CONFIGURED,
        NOT_ADMITTED,
        READY,
        DEGRADED
    }

    /**
     * Source-owned provider/profile observation. Quality freshness is NaN when no real quality
     * observation exists; a readiness check alone never fabricates model quality.
     */
    public record ProviderProfileObservation(
            String providerId,
            String providerVersion,
            String modelProfile,
            String modelRevision,
            ProviderReadiness readiness,
            Instant checkedAt,
            Instant qualityObservedAt) {
        public ProviderProfileObservation {
            providerId = metricIdentity(providerId, "providerId");
            providerVersion = metricIdentity(providerVersion, "providerVersion");
            modelProfile = metricIdentity(modelProfile, "modelProfile");
            modelRevision = metricIdentity(modelRevision, "modelRevision");
            java.util.Objects.requireNonNull(readiness, "readiness");
            java.util.Objects.requireNonNull(checkedAt, "checkedAt");
            if (qualityObservedAt != null && qualityObservedAt.isAfter(checkedAt)) {
                throw new IllegalArgumentException("quality observation cannot be newer than the profile check");
            }
        }
    }

    /**
     * One bounded measured-quality sample row for a provider model revision,
     * sourced only from a verified source-linked evaluation report. Labels use a
     * fixed vocabulary: {@code aggregate} or a bounded lowercase locale token, a
     * registered metric name, and a provenance scope. No tenant, clip, speaker,
     * transcript, report path or free-form value is exported. A {@code
     * reference_only} row is a development measurement, never a qualified-model
     * or production-SLO series.
     */
    public record ProviderQualitySeriesSample(
            String locale,
            String metric,
            double value,
            Instant measuredAt,
            String scope) {
        public ProviderQualitySeriesSample {
            locale = locale == null ? "" : locale.trim();
            // Preserve the active Common Voice v27 locale spellings. Runtime metric
            // labels are normalized to lowercase before they reach this type; other
            // existing sources use ISO 639-3 tags such as `eng` and `hin`.
            if (!"aggregate".equals(locale) && !locale.matches("[a-z]{3}")
                    && !QUALITY_TWO_LETTER_LOCALES.contains(locale)) {
                throw new IllegalArgumentException(
                        "quality locale must be aggregate or a supported source locale code");
            }
            if (metric == null || !QUALITY_METRICS.contains(metric)) {
                throw new IllegalArgumentException("quality metric is outside the bounded vocabulary");
            }
            if (!Double.isFinite(value) || value < 0) {
                throw new IllegalArgumentException("quality value must be finite and nonnegative");
            }
            java.util.Objects.requireNonNull(measuredAt, "measuredAt");
            if (scope == null || !QUALITY_SCOPES.contains(scope)) {
                throw new IllegalArgumentException("quality scope is outside the bounded vocabulary");
            }
        }
    }

    /** A single-use monotonic timer bound to its bounded modality, boundary, and outcome. */
    public static final class ModalityTimingSample {
        private final Timer.Sample sample;
        private final Modality modality;
        private final Boundary boundary;
        private final AtomicBoolean stopped = new AtomicBoolean();

        private ModalityTimingSample(Timer.Sample sample, Modality modality, Boundary boundary) {
            this.sample = sample;
            this.modality = modality;
            this.boundary = boundary;
        }
    }

    private record ModalityMetricKey(Modality modality, Boundary boundary, Outcome outcome) {}

    private record ProviderProfileKey(Modality modality, String providerId, String providerVersion,
                                      String modelProfile, String modelRevision) {}

    private record ProviderQualityGroupKey(Modality modality, String providerId,
                                           String providerVersion, String modelRevision) {}

    private record ProviderQualityKey(Modality modality, String providerId, String providerVersion,
                                      String modelRevision, String locale, String metric,
                                      String scope) {}

    private record ProviderQualityRefresh(Instant checkedAt,
            Map<ProviderQualityKey, ProviderQualitySeriesSample> samples, boolean conflicted) {}

    private static final int MAX_PROVIDER_PROFILES = 64;
    private static final int MAX_PROVIDER_QUALITY_SERIES = 1024;
    private static final int MAX_QUALITY_SAMPLES_PER_MODEL = 32;
    /** Fixed measured-quality label vocabulary; no free-form or source-derived label. */
    private static final Set<String> QUALITY_METRICS = Set.of(
            "wer", "cer", "map50", "real_time_factor", "intelligibility",
            "wer_ci95_lower", "wer_ci95_upper");
    private static final Set<String> QUALITY_SCOPES = Set.of(
            "reference_only", "independent_qualified");
    private static final Set<String> QUALITY_TWO_LETTER_LOCALES = Set.of("en", "ne-np");

    private final Map<Stage, Timer> stageTimers = new EnumMap<>(Stage.class);
    private final MeterRegistry registry;
    private final CgroupV2ResourceProbe cgroupV2Resources = new CgroupV2ResourceProbe();
    private final ProcessFileDescriptorProbe processFileDescriptors = new ProcessFileDescriptorProbe();
    private final ConcurrentMap<ModalityMetricKey, Timer> modalityTimers = new ConcurrentHashMap<>();
    private final ConcurrentMap<ProviderProfileKey, ProviderProfileGauges> providerProfiles =
            new ConcurrentHashMap<>();
    private final Object providerProfileLock = new Object();
    // Poll failures also fence out older successes that finish later, including the
    // first observation for a profile. Bound provider IDs independently of gauges.
    private final ConcurrentMap<String, Instant> providerUnknownAt = new ConcurrentHashMap<>();
    private final AtomicReference<Instant> overflowProviderUnknownAt = new AtomicReference<>();
    private final ConcurrentMap<ProviderQualityKey, AtomicReference<Double>> providerQualitySeries =
            new ConcurrentHashMap<>();
    private final ConcurrentMap<ProviderQualityGroupKey, ProviderQualityRefresh> providerQualityRefreshes =
            new ConcurrentHashMap<>();
    private final Object providerQualityLock = new Object();
    private final Map<Event, Counter> eventCounters = new EnumMap<>(Event.class);
    private final String safeService;
    private final Counter requests;
    private final AtomicReference<Double> queueDepth = new AtomicReference<>(Double.NaN);
    private final AtomicReference<Double> unknownBacklog = new AtomicReference<>(Double.NaN);
    private final AtomicReference<Double> overdueLeases = new AtomicReference<>(Double.NaN);
    private final AtomicReference<Double> aggregateStoreQueriesSupported = new AtomicReference<>(Double.NaN);
    private final AtomicReference<Double> overdueOutboxClaims = new AtomicReference<>(Double.NaN);
    private final AtomicReference<Double> outboxStoreQueriesSupported = new AtomicReference<>(Double.NaN);
    private final AtomicReference<Double> unknownOutboxOutcomes = new AtomicReference<>(Double.NaN);
    private final AtomicReference<Double> unknownOutboxQueriesSupported = new AtomicReference<>(Double.NaN);
    private final AtomicReference<BridgeStatus> eventPlaneBridgeStatus = new AtomicReference<>();

    private static final class ProviderProfileGauges {
        private final AtomicReference<Double> readiness = new AtomicReference<>(Double.NaN);
        private final AtomicReference<Double> checkedAt = new AtomicReference<>(Double.NaN);
        private final AtomicReference<Double> qualityObservedAt = new AtomicReference<>(Double.NaN);
        private final AtomicReference<Double> observationConflict = new AtomicReference<>(Double.NaN);
        private ProviderProfileObservation latestObservation;
        private boolean latestObservationConflicted;
        private Instant absentAt;
    }

    /** Identity of one model in a provider's complete capability snapshot. */
    public record ProviderModel(Modality modality, String providerVersion, String modelProfile, String modelRevision) { }

    public MediaWorkflowMetrics(MeterRegistry registry, String service) {
        this.registry = registry;
        this.safeService = SERVICES.contains(service) ? service : "unknown";
        for (Stage stage : Stage.values()) {
            stageTimers.put(stage, Timer.builder("media.workflow.stage.duration")
                    .description("Duration spent in a Media workflow stage")
                    .publishPercentileHistogram()
                    .tag("stage", stage.name().toLowerCase())
                    .tag("service", safeService)
                    .tag("contract_version", CONTRACT_VERSION)
                    .register(registry));
        }
        for (Event event : Event.values()) {
            eventCounters.put(event, Counter.builder("media.workflow.events")
                    .description("Aggregate Media workflow state and control events")
                    .tag("event", event.name().toLowerCase())
                    .tag("service", safeService)
                    .tag("contract_version", CONTRACT_VERSION)
                    .register(registry));
        }
        requests = Counter.builder("media.workflow.requests")
                .description("Aggregate Media workflow requests")
                .tag("service", safeService)
                .tag("contract_version", CONTRACT_VERSION)
                .register(registry);
        Gauge.builder("media.workflow.queue.depth", queueDepth, AtomicReference::get)
                .description("Aggregate Media work queue depth; NaN until a complete durable-store refresh")
                .tag("service", safeService)
                .tag("contract_version", CONTRACT_VERSION)
                .register(registry);
        Gauge.builder("media.workflow.unknown.backlog", unknownBacklog, AtomicReference::get)
                .description("Media jobs with unknown finality; NaN until a complete durable-store refresh")
                .tag("service", safeService)
                .tag("contract_version", CONTRACT_VERSION)
                .register(registry);
        Gauge.builder("media.workflow.lease.overdue", overdueLeases, AtomicReference::get)
                .description("Expired Media job leases; NaN until a complete durable-store refresh")
                .tag("service", safeService)
                .tag("contract_version", CONTRACT_VERSION)
                .register(registry);
        Gauge.builder("media.workflow.aggregate_store_queries_supported", aggregateStoreQueriesSupported,
                        AtomicReference::get)
                .description("1 for a complete durable-store snapshot, 0 for unsupported or failed queries, NaN before refresh")
                .tag("service", safeService)
                .tag("contract_version", CONTRACT_VERSION)
                .register(registry);
        Gauge.builder("media.workflow.outbox.lease.overdue", overdueOutboxClaims, AtomicReference::get)
                .description("Expired durable Media outbox claim leases; NaN until a complete outbox refresh")
                .tag("service", safeService)
                .tag("contract_version", CONTRACT_VERSION)
                .register(registry);
        Gauge.builder("media.workflow.outbox.aggregate_store_queries_supported", outboxStoreQueriesSupported,
                        AtomicReference::get)
                .description("1 for complete durable outbox lease counts, 0 for unsupported or failed queries, NaN before refresh")
                .tag("service", safeService)
                .tag("contract_version", CONTRACT_VERSION)
                .register(registry);
        Gauge.builder("media.workflow.outbox.unknown", unknownOutboxOutcomes, AtomicReference::get)
                .description("Unresolved durable Media lifecycle append outcomes; NaN until a complete source query")
                .tag("service", safeService)
                .tag("contract_version", CONTRACT_VERSION)
                .register(registry);
        Gauge.builder("media.workflow.outbox.unknown_store_queries_supported", unknownOutboxQueriesSupported,
                        AtomicReference::get)
                .description("1 for a complete durable unknown-outcome count, 0 for unsupported or failed queries, NaN before refresh")
                .tag("service", safeService)
                .tag("contract_version", CONTRACT_VERSION)
                .register(registry);
        for (BridgeStatus status : BridgeStatus.values()) {
            Gauge.builder("media.lifecycle.event_plane.bridge.status", eventPlaneBridgeStatus, observed -> {
                        BridgeStatus current = observed.get();
                        return current == null ? Double.NaN : current == status ? 1.0 : 0.0;
                    })
                    .description("One-hot optional Event Plane bridge state; READY is not production eligibility and never gates core readiness")
                    .tag("service", safeService)
                    .tag("status", status.name().toLowerCase(java.util.Locale.ROOT))
                    .tag("contract_version", CONTRACT_VERSION)
                    .register(registry);
        }
        registerRuntimeResourceGauges();
    }

    /** Register live JVM/process resource observations on the same registry as the scrape route. */
    private void registerRuntimeResourceGauges() {
        Gauge.builder("media.runtime.jvm.heap.used.bytes", MEMORY,
                        bean -> (double) bean.getHeapMemoryUsage().getUsed())
                .description("Current JVM heap use in bytes")
                .tag("service", safeService).tag("contract_version", CONTRACT_VERSION).register(registry);
        Gauge.builder("media.runtime.jvm.heap.max.bytes", MEMORY, bean -> {
                    long maximum = bean.getHeapMemoryUsage().getMax();
                    return maximum < 0 ? Double.NaN : (double) maximum;
                })
                .description("Configured JVM heap maximum in bytes; NaN when the runtime does not report a limit")
                .tag("service", safeService).tag("contract_version", CONTRACT_VERSION).register(registry);
        Gauge.builder("media.runtime.jvm.heap.utilization_ratio", MEMORY, bean -> {
                    var usage = bean.getHeapMemoryUsage();
                    return heapUtilizationRatio(usage.getUsed(), usage.getMax());
                })
                .description("JVM heap used divided by its reported maximum; NaN when the runtime limit is unavailable")
                .tag("service", safeService).tag("contract_version", CONTRACT_VERSION).register(registry);
        Gauge.builder("media.runtime.jvm.heap.committed.bytes", MEMORY,
                        bean -> (double) bean.getHeapMemoryUsage().getCommitted())
                .description("Heap memory committed by the JVM in bytes")
                .tag("service", safeService).tag("contract_version", CONTRACT_VERSION).register(registry);
        Gauge.builder("media.runtime.jvm.threads", THREADS, bean -> (double) bean.getThreadCount())
                .description("Current live JVM thread count")
                .tag("service", safeService).tag("contract_version", CONTRACT_VERSION).register(registry);
        Gauge.builder("media.runtime.jvm.processors.available", JVM_RUNTIME,
                        runtime -> (double) runtime.availableProcessors())
                .description("Processors reported available to this JVM; this is not a provider or container quota qualification")
                .tag("service", safeService).tag("contract_version", CONTRACT_VERSION).register(registry);
        Gauge.builder("media.runtime.process.cpu.utilization", MEMORY,
                        ignored -> processCpuLoad())
                .description("Current process CPU utilization from the JVM operating-system probe; NaN when unsupported")
                .tag("service", safeService).tag("contract_version", CONTRACT_VERSION).register(registry);
        Gauge.builder("media.runtime.cgroup.cpu.quota.cores", cgroupV2Resources,
                        probe -> probe.snapshot().cpuQuotaCores())
                .description("Finite CPU quota applied to this cgroup in cores; NaN when unlimited or unavailable")
                .tag("service", safeService).tag("contract_version", CONTRACT_VERSION).register(registry);
        FunctionCounter.builder("media.runtime.cgroup.cpu.usage.seconds", cgroupV2Resources,
                        probe -> probe.snapshot().cpuUsageSeconds())
                .description("Cumulative cgroup-v2 CPU usage in seconds; NaN when unavailable")
                .tag("service", safeService).tag("contract_version", CONTRACT_VERSION).register(registry);
        Gauge.builder("media.runtime.cgroup.memory.current.bytes", cgroupV2Resources,
                        probe -> probe.snapshot().memoryCurrentBytes())
                .description("Current memory charged to this cgroup in bytes; NaN when unavailable")
                .tag("service", safeService).tag("contract_version", CONTRACT_VERSION).register(registry);
        Gauge.builder("media.runtime.cgroup.memory.limit.bytes", cgroupV2Resources,
                        probe -> probe.snapshot().memoryLimitBytes())
                .description("Finite memory.max for this cgroup in bytes; NaN when unlimited or unavailable")
                .tag("service", safeService).tag("contract_version", CONTRACT_VERSION).register(registry);
        Gauge.builder("media.runtime.cgroup.memory.utilization.ratio", cgroupV2Resources,
                        probe -> {
                            var usage = probe.snapshot();
                            return utilizationRatio(usage.memoryCurrentBytes(), usage.memoryLimitBytes());
                        })
                .description("Current cgroup memory use divided by memory.max; NaN when the limit is unavailable")
                .tag("service", safeService).tag("contract_version", CONTRACT_VERSION).register(registry);
        Gauge.builder("media.runtime.cgroup.tasks", cgroupV2Resources,
                        probe -> probe.snapshot().taskCount())
                .description("Current Linux tasks (TIDs, including threads) charged to this cgroup and descendants; NaN when unavailable")
                .tag("service", safeService).tag("contract_version", CONTRACT_VERSION).register(registry);
        Gauge.builder("media.runtime.cgroup.task.limit", cgroupV2Resources,
                        probe -> probe.snapshot().taskLimit())
                .description("Finite pids.max task limit for this cgroup; NaN when unlimited or unavailable")
                .tag("service", safeService).tag("contract_version", CONTRACT_VERSION).register(registry);
        Gauge.builder("media.runtime.process.file_descriptors.open", processFileDescriptors,
                        probe -> probe.snapshot().openCount())
                .description("Current open file descriptors for this JVM process; NaN when unavailable")
                .tag("service", safeService).tag("contract_version", CONTRACT_VERSION).register(registry);
        Gauge.builder("media.runtime.process.file_descriptors.soft_limit", processFileDescriptors,
                        probe -> probe.snapshot().softLimit())
                .description("Process soft RLIMIT_NOFILE; NaN when unlimited or unavailable")
                .tag("service", safeService).tag("contract_version", CONTRACT_VERSION).register(registry);
        Gauge.builder("media.runtime.process.file_descriptors.hard_limit", processFileDescriptors,
                        probe -> probe.snapshot().hardLimit())
                .description("Process hard RLIMIT_NOFILE; NaN when unlimited or unavailable")
                .tag("service", safeService).tag("contract_version", CONTRACT_VERSION).register(registry);
    }

    /** Ratio of observed JVM heap use to its declared maximum; absent limits remain UNKNOWN. */
    static double heapUtilizationRatio(long usedBytes, long maximumBytes) {
        if (usedBytes < 0 || maximumBytes <= 0) return Double.NaN;
        return (double) usedBytes / (double) maximumBytes;
    }

    private static double utilizationRatio(double used, double maximum) {
        if (!Double.isFinite(used) || used < 0 || !Double.isFinite(maximum) || maximum <= 0) {
            return Double.NaN;
        }
        return used / maximum;
    }

    private static double processCpuLoad() {
        return PROCESS == null ? Double.NaN : processCpuLoad(PROCESS::getProcessCpuLoad);
    }

    /** Return UNKNOWN when the JVM's optional process CPU probe is unsupported or fails. */
    static double processCpuLoad(DoubleSupplier probe) {
        try {
            double value = probe.getAsDouble();
            return value < 0 || value > 1 || !Double.isFinite(value) ? Double.NaN : value;
        } catch (RuntimeException unavailable) {
            return Double.NaN;
        }
    }

    public Timer.Sample startTimer() {
        return Timer.start();
    }

    /** Prometheus exposition from this instance's registry, or empty for a non-scrape registry. */
    public String scrape() {
        if (registry instanceof io.micrometer.prometheusmetrics.PrometheusMeterRegistry prometheus) {
            return prometheus.scrape();
        }
        return "";
    }

    public void stopTimer(Timer.Sample sample, Stage stage) {
        if (sample == null || stage == null) return;
        try {
            sample.stop(stageTimers.get(stage));
        } catch (RuntimeException ignored) {
            // Stage timing is observational and must not replace the workflow result it observes.
        }
    }

    /**
     * Start a bounded modality boundary measurement. Micrometer's sample uses its monotonic clock;
     * no proposed latency target or model-quality claim is attached to the observation.
     */
    public ModalityTimingSample startModalityTimer(Modality modality, Boundary boundary) {
        if (modality == null || boundary == null) return null;
        return new ModalityTimingSample(Timer.start(), modality, boundary);
    }

    /** Stop a modality timing sample once with the outcome known at the end of the boundary. */
    public void stopModalityTimer(ModalityTimingSample sample, Outcome outcome) {
        if (sample == null || outcome == null || !sample.stopped.compareAndSet(false, true)) return;
        try {
            ModalityMetricKey key = new ModalityMetricKey(sample.modality, sample.boundary, outcome);
            Timer timer = modalityTimers.computeIfAbsent(key, this::newModalityTimer);
            sample.sample.stop(timer);
        } catch (RuntimeException ignored) {
            // Instrumentation must not replace the RPC/provider outcome it observes.
        }
    }

    private Timer newModalityTimer(ModalityMetricKey key) {
        return Timer.builder("media.modality.boundary.duration")
                .description("Duration measured at a Media modality service boundary")
                .publishPercentiles(0.50, 0.95, 0.99)
                .publishPercentileHistogram()
                .tag("modality", key.modality().label)
                .tag("service", safeService)
                .tag("boundary", key.boundary().label)
                .tag("execution_class", key.boundary().executionClass)
                .tag("outcome", key.outcome().label)
                .tag("contract_version", CONTRACT_VERSION)
                .register(registry);
    }

    public void record(Event event) {
        if (event == null) return;
        try {
            eventCounters.get(event).increment();
        } catch (RuntimeException ignored) {
            // Aggregate event instrumentation must not replace the workflow result it observes.
        }
    }

    /** Count one canonical stream-frame outcome using only fixed-cardinality labels. */
    public void recordCaptureFrame(CaptureKind kind, Outcome outcome) {
        if (kind == null || outcome == null) return;
        try {
            registry.counter("media.capture.frames",
                    "kind", kind.label,
                    "outcome", outcome.label,
                    "service", safeService,
                    "contract_version", CONTRACT_VERSION).increment();
        } catch (RuntimeException ignored) {
            // Metrics are observational. A broken registry must not turn a durable frame ACK
            // into an apparent capture failure after the canonical cursor has already advanced.
        }
    }

    /**
     * Export the latest provider/profile readiness and measured-quality freshness. The registry
     * keeps at most 64 provider profiles per service instance. Older observations and conflicting
     * observations with the same check time are rejected; exact duplicates are idempotent. A
     * profile check with no measured quality timestamp exports NaN, never zero or a healthy quality value.
     *
     * @return false when the bounded profile series capacity has been reached or the observation is stale
     */
    public boolean recordProviderProfile(Modality modality, ProviderProfileObservation observation) {
        if (modality == null || observation == null) return false;
        ProviderProfileKey key = new ProviderProfileKey(modality, observation.providerId(),
                observation.providerVersion(), observation.modelProfile(), observation.modelRevision());
        ProviderProfileGauges gauges;
        synchronized (providerProfileLock) {
            if (!newerThanProviderUnknown(observation.providerId(), observation.checkedAt())) {
                recordRejectedObservation("media.provider.profile.observation.rejected");
                return false;
            }
            gauges = providerProfiles.get(key);
            if (gauges == null) {
                if (providerProfiles.size() >= MAX_PROVIDER_PROFILES) {
                    recordRejectedObservation("media.provider.profile.observation.rejected");
                    return false;
                }
                gauges = new ProviderProfileGauges();
                try {
                    registerProviderGauges(key, gauges);
                } catch (RuntimeException registryFailure) {
                    // Provider health is observational. A registry outage must leave this
                    // observation unreported/UNKNOWN without escaping into the provider path.
                    removeProviderGauges(key);
                    return false;
                }
                providerProfiles.put(key, gauges);
            }
        }
        synchronized (gauges) {
            if (!newerThanProviderUnknown(observation.providerId(), observation.checkedAt())) {
                recordRejectedObservation("media.provider.profile.observation.rejected");
                return false;
            }
            if (gauges.absentAt != null && !observation.checkedAt().isAfter(gauges.absentAt)) {
                recordRejectedObservation("media.provider.profile.observation.rejected");
                return false;
            }
            ProviderProfileObservation latest = gauges.latestObservation;
            if (latest != null && observation.checkedAt().isBefore(latest.checkedAt())) {
                recordRejectedObservation("media.provider.profile.observation.rejected");
                return false;
            }
            if (latest != null && observation.checkedAt().equals(latest.checkedAt())) {
                // Exact duplicates are idempotent only while the timestamp is unambiguous.
                // Conflicting outcomes at one check time cannot be ordered, so retain the
                // timestamp but clear the readiness/quality observation until a newer check.
                if (!gauges.latestObservationConflicted && observation.equals(latest)) return true;
                gauges.readiness.set(Double.NaN);
                gauges.qualityObservedAt.set(Double.NaN);
                gauges.observationConflict.set(1.0);
                gauges.latestObservationConflicted = true;
                recordRejectedObservation("media.provider.profile.observation.rejected");
                return false;
            }
            gauges.readiness.set(switch (observation.readiness()) {
                case HEALTHY -> 1.0;
                case DEGRADED -> 0.0;
                case UNAVAILABLE -> -1.0;
            });
            gauges.checkedAt.set(epochSeconds(observation.checkedAt()));
            gauges.qualityObservedAt.set(observation.qualityObservedAt() == null
                    ? Double.NaN : epochSeconds(observation.qualityObservedAt()));
            gauges.observationConflict.set(0.0);
            gauges.latestObservation = observation;
            gauges.latestObservationConflicted = false;
            return true;
        }
    }

    /**
     * Invalidate current provider health and measured-quality values after an
     * inconclusive provider poll, unless a newer poll has already published its
     * observation. The poll-start timestamp keeps a slow failure from erasing a
     * later completed refresh; retained timestamps still fence out stale data.
     */
    public void markProviderProfileObservationUnknown(String providerId, Instant observedAt) {
        if (providerId == null || observedAt == null) return;
        try {
            metricIdentity(providerId, "providerId");
        } catch (IllegalArgumentException invalidIdentity) {
            return;
        }
        synchronized (providerProfileLock) {
            if (providerUnknownAt.containsKey(providerId) || providerUnknownAt.size() < MAX_PROVIDER_PROFILES) {
                providerUnknownAt.merge(providerId, observedAt, (a, b) -> a.isAfter(b) ? a : b);
            } else {
                // When the bounded watermark map is full, conservatively fence old
                // observations for every provider rather than forget a failed poll.
                overflowProviderUnknownAt.accumulateAndGet(observedAt,
                        (a, b) -> a == null || b.isAfter(a) ? b : a);
            }
            providerProfiles.forEach((key, gauges) -> {
                if (key.providerId().equals(providerId)) {
                    synchronized (gauges) {
                        // An inconclusive poll may finish after a later poll has already
                        // published a complete observation. Preserve that newer truth.
                        if (gauges.latestObservation != null
                                && gauges.latestObservation.checkedAt().isAfter(observedAt)) return;
                        gauges.readiness.set(Double.NaN);
                        gauges.qualityObservedAt.set(Double.NaN);
                    }
                }
            });
        }
        synchronized (providerQualityLock) {
            providerQualitySeries.forEach((key, value) -> {
                if (!key.providerId().equals(providerId)) return;
                ProviderQualityGroupKey group = new ProviderQualityGroupKey(key.modality(),
                        key.providerId(), key.providerVersion(), key.modelRevision());
                ProviderQualityRefresh refresh = providerQualityRefreshes.get(group);
                if (refresh == null || !refresh.checkedAt().isAfter(observedAt)) value.set(Double.NaN);
            });
        }
    }

    /** Invalidate models omitted from a complete provider snapshot, retaining their last check time. */
    public void markMissingProviderModels(String providerId, Set<ProviderModel> present, Instant observedAt) {
        if (providerId == null || present == null || observedAt == null) return;
        providerProfiles.forEach((key, gauges) -> {
            if (!key.providerId().equals(providerId) || present.contains(new ProviderModel(
                    key.modality(), key.providerVersion(), key.modelProfile(), key.modelRevision()))) return;
            synchronized (gauges) {
                Instant fence = observedAt;
                if (gauges.latestObservation != null && gauges.latestObservation.checkedAt().isAfter(fence)) {
                    fence = gauges.latestObservation.checkedAt();
                }
                if (gauges.absentAt == null || fence.isAfter(gauges.absentAt)) gauges.absentAt = fence;
                gauges.readiness.set(Double.NaN);
                gauges.qualityObservedAt.set(Double.NaN);
            }
        });
        synchronized (providerQualityLock) {
            providerQualityRefreshes.forEach((group, refresh) -> {
                if (!group.providerId().equals(providerId) || present.stream().anyMatch(model ->
                        model.modality() == group.modality() && model.providerVersion().equals(group.providerVersion())
                                && model.modelRevision().equals(group.modelRevision()))) return;
                Instant fence = refresh.checkedAt().isAfter(observedAt) ? refresh.checkedAt() : observedAt;
                providerQualityRefreshes.put(group, new ProviderQualityRefresh(fence, Map.of(), true));
                providerQualitySeries.forEach((key, value) -> {
                    if (key.modality() == group.modality() && key.providerId().equals(providerId)
                            && key.providerVersion().equals(group.providerVersion())
                            && key.modelRevision().equals(group.modelRevision())) value.set(Double.NaN);
                });
            });
        }
    }

    private boolean newerThanProviderUnknown(String providerId, Instant checkedAt) {
        Instant providerFence = providerUnknownAt.get(providerId);
        Instant overflowFence = overflowProviderUnknownAt.get();
        return (providerFence == null || checkedAt.isAfter(providerFence))
                && (overflowFence == null || checkedAt.isAfter(overflowFence));
    }

    private void registerProviderGauges(ProviderProfileKey key, ProviderProfileGauges gauges) {
        var tags = io.micrometer.core.instrument.Tags.of(
                "service", safeService,
                "modality", key.modality().label,
                "provider_id", key.providerId(),
                "provider_version", key.providerVersion(),
                "model_profile", key.modelProfile(),
                "model_revision", key.modelRevision(),
                "contract_version", CONTRACT_VERSION);
        Gauge.builder("media.provider.profile.readiness", gauges.readiness, AtomicReference::get)
                .description("Latest provider profile readiness: 1 healthy, 0 degraded, -1 unavailable, NaN if conflicting")
                .tags(tags)
                .register(registry);
        Gauge.builder("media.provider.profile.checked_at_seconds", gauges.checkedAt, AtomicReference::get)
                .description("Unix timestamp of the latest provider profile health check")
                .tags(tags)
                .register(registry);
        Gauge.builder("media.provider.quality.observation_timestamp_seconds",
                        gauges.qualityObservedAt, AtomicReference::get)
                .description("Unix timestamp of the latest measured provider quality observation; NaN if absent")
                .tags(tags)
                .register(registry);
        Gauge.builder("media.provider.profile.observation_conflict", gauges.observationConflict, AtomicReference::get)
                .description("1 when equal-time provider profile observations conflict, 0 after an unambiguous check, NaN before the first check")
                .tags(tags)
                .register(registry);
    }

    private void removeProviderGauges(ProviderProfileKey key) {
        Set<String> names = Set.of("media.provider.profile.readiness",
                "media.provider.profile.checked_at_seconds",
                "media.provider.quality.observation_timestamp_seconds",
                "media.provider.profile.observation_conflict");
        try {
            for (var meter : registry.getMeters()) {
                var id = meter.getId();
                if (names.contains(id.getName())
                        && java.util.Objects.equals(id.getTag("service"), safeService)
                        && java.util.Objects.equals(id.getTag("modality"), key.modality().label)
                        && java.util.Objects.equals(id.getTag("provider_id"), key.providerId())
                        && java.util.Objects.equals(id.getTag("provider_version"), key.providerVersion())
                        && java.util.Objects.equals(id.getTag("model_profile"), key.modelProfile())
                        && java.util.Objects.equals(id.getTag("model_revision"), key.modelRevision())) {
                    registry.remove(meter);
                }
            }
        } catch (RuntimeException ignored) {
            // Cleanup is best-effort and must not turn unavailable telemetry into an operation error.
        }
    }

    private void recordRejectedObservation(String metricName) {
        try {
            registry.counter(metricName, "service", safeService,
                    "contract_version", CONTRACT_VERSION).increment();
        } catch (RuntimeException ignored) {
            // Rejection diagnostics are optional telemetry and must not alter the rejected
            // observation's result or escape into the provider operation being observed.
        }
    }

    /**
     * Replace the measured-quality series for one provider model revision with the
     * latest verified report rows. Series present in an earlier refresh but absent
     * now are set to NaN — stale evidence never leaves a phantom measured value.
     * Older refreshes and conflicting equal-time refreshes are rejected; a
     * conflict clears the group's measured values until a newer refresh. Exact
     * equal-time duplicates are idempotent. The registry keeps at most
     * {@value MAX_PROVIDER_PROFILES} provider model groups and
     * at most {@value MAX_PROVIDER_QUALITY_SERIES} quality series; label values are
     * restricted to the fixed locale/metric/scope vocabulary.
     *
     * @return false when the refresh is stale, exceeds bounded capacity, or the
     *         sample rows are ambiguous for one series, or the metrics registry
     *         cannot register the complete series set
     */
    public boolean recordProviderQualitySeries(
            Modality modality, String providerId, String providerVersion,
            String modelRevision, Instant checkedAt,
            java.util.List<ProviderQualitySeriesSample> samples) {
        if (modality == null || providerId == null || providerVersion == null
                || modelRevision == null || checkedAt == null) {
            return false;
        }
        try {
            metricIdentity(providerId, "providerId");
            metricIdentity(providerVersion, "providerVersion");
            metricIdentity(modelRevision, "modelRevision");
        } catch (IllegalArgumentException invalidIdentity) {
            return false;
        }
        // Take one bounded defensive snapshot before validation and publication. Callers may
        // supply a mutable collection; iterating it once to validate and again to publish could
        // otherwise validate one set of labels and register another (or partially publish on
        // mutation). Stop after the first excess row so a rejected refresh cannot force an
        // unbounded copy before the per-model row limit is applied.
        java.util.List<ProviderQualitySeriesSample> rows;
        try {
            if (samples == null) {
                rows = java.util.List.of();
            } else {
                java.util.ArrayList<ProviderQualitySeriesSample> snapshot =
                        new java.util.ArrayList<>(MAX_QUALITY_SAMPLES_PER_MODEL);
                java.util.Iterator<ProviderQualitySeriesSample> iterator = samples.iterator();
                while (snapshot.size() <= MAX_QUALITY_SAMPLES_PER_MODEL && iterator.hasNext()) {
                    snapshot.add(iterator.next());
                }
                rows = snapshot;
            }
        } catch (RuntimeException unstableInput) {
            recordRejectedQualitySeries();
            return false;
        }
        if (rows.size() > MAX_QUALITY_SAMPLES_PER_MODEL) {
            recordRejectedQualitySeries();
            return false;
        }
        ProviderQualityGroupKey group = new ProviderQualityGroupKey(
                modality, providerId, providerVersion, modelRevision);
        synchronized (providerQualityLock) {
            if (!newerThanProviderUnknown(providerId, checkedAt)) {
                recordRejectedQualitySeries();
                return false;
            }
            ProviderQualityRefresh previous = providerQualityRefreshes.get(group);
            if (previous != null && checkedAt.isBefore(previous.checkedAt())) {
                recordRejectedQualitySeries();
                return false;
            }
            java.util.Map<ProviderQualityKey, ProviderQualitySeriesSample> desired = new java.util.HashMap<>();
            for (ProviderQualitySeriesSample sample : rows) {
                if (sample == null || sample.measuredAt().isAfter(checkedAt)
                        || desired.putIfAbsent(new ProviderQualityKey(modality, providerId,
                        providerVersion, modelRevision, sample.locale(), sample.metric(),
                        sample.scope()), sample) != null) {
                    recordRejectedQualitySeries();
                    return false;
                }
            }
            if (previous != null && checkedAt.equals(previous.checkedAt())) {
                if (!previous.conflicted() && previous.samples().equals(desired)) return true;
                for (var entry : providerQualitySeries.entrySet()) {
                    ProviderQualityKey key = entry.getKey();
                    if (key.modality() == modality && key.providerId().equals(providerId)
                            && key.providerVersion().equals(providerVersion)
                            && key.modelRevision().equals(modelRevision)) {
                        entry.getValue().set(Double.NaN);
                    }
                }
                providerQualityRefreshes.put(group,
                        new ProviderQualityRefresh(checkedAt, previous.samples(), true));
                recordRejectedQualitySeries();
                return false;
            }
            if (previous == null && providerQualityRefreshes.size() >= MAX_PROVIDER_PROFILES) {
                recordRejectedQualitySeries();
                return false;
            }
            long additional = desired.keySet().stream()
                    .filter(key -> !providerQualitySeries.containsKey(key)).count();
            if (providerQualitySeries.size() + additional > MAX_PROVIDER_QUALITY_SERIES) {
                recordRejectedQualitySeries();
                return false;
            }
            java.util.Map<ProviderQualityKey, AtomicReference<Double>> targets = new java.util.HashMap<>();
            try {
                // Register every required gauge before publishing any values. A registry
                // failure partway through must not expose a mixed refresh; newly registered
                // gauges remain NaN until the complete set is available.
                for (ProviderQualitySeriesSample sample : rows) {
                    ProviderQualityKey key = new ProviderQualityKey(modality, providerId,
                            providerVersion, modelRevision, sample.locale(), sample.metric(),
                            sample.scope());
                    targets.put(key, providerQualitySeries.computeIfAbsent(key,
                            this::registerQualityGauge));
                }
            } catch (RuntimeException registryFailure) {
                recordRejectedQualitySeries();
                return false;
            }
            for (java.util.Map.Entry<ProviderQualityKey, AtomicReference<Double>> entry
                    : providerQualitySeries.entrySet()) {
                ProviderQualityKey key = entry.getKey();
                if (key.modality() == modality && key.providerId().equals(providerId)
                        && key.providerVersion().equals(providerVersion)
                        && key.modelRevision().equals(modelRevision) && !desired.containsKey(key)) {
                    entry.getValue().set(Double.NaN);
                }
            }
            for (java.util.Map.Entry<ProviderQualityKey, ProviderQualitySeriesSample> entry
                    : desired.entrySet()) {
                targets.get(entry.getKey()).set(entry.getValue().value());
            }
            providerQualityRefreshes.put(group, new ProviderQualityRefresh(checkedAt, Map.copyOf(desired), false));
            return true;
        }
    }

    private AtomicReference<Double> registerQualityGauge(ProviderQualityKey key) {
        AtomicReference<Double> value = new AtomicReference<>(Double.NaN);
        Gauge.builder("media.provider.quality.measured_value", value, AtomicReference::get)
                .description("Latest measured provider quality value from a verified "
                        + "source-linked evaluation report; NaN if absent")
                .tags(io.micrometer.core.instrument.Tags.of(
                        "service", safeService,
                        "modality", key.modality().label,
                        "provider_id", key.providerId(),
                        "provider_version", key.providerVersion(),
                        "model_revision", key.modelRevision(),
                        "locale", key.locale(),
                        "metric", key.metric(),
                        "scope", key.scope(),
                        "contract_version", CONTRACT_VERSION))
                .register(registry);
        return value;
    }

    private void recordRejectedQualitySeries() {
        try {
            registry.counter("media.provider.quality.series.rejected",
                    "service", safeService, "contract_version", CONTRACT_VERSION).increment();
        } catch (RuntimeException ignored) {
            // Rejection diagnostics are optional telemetry and must not change the
            // rejected observation's result or escape into the provider operation.
        }
    }

    private static double epochSeconds(Instant instant) {
        return instant.getEpochSecond() + instant.getNano() / 1_000_000_000.0;
    }

    private static String metricIdentity(String value, String name) {
        if (value == null || value.length() > 128
                || !value.matches("[A-Za-z0-9][A-Za-z0-9._:+-]*")
                || looksLikeSecret(value)) {
            throw new IllegalArgumentException(name + " must be a bounded metric token");
        }
        return value;
    }

    /** Reject common credential-shaped identities before they can become metric labels. */
    private static boolean looksLikeSecret(String value) {
        String normalized = value.toLowerCase(java.util.Locale.ROOT);
        return normalized.contains("secret") || normalized.contains("password")
                || normalized.contains("credential") || normalized.contains("bearer")
                || normalized.contains("api-key") || normalized.contains("apikey")
                || normalized.contains("access-token") || normalized.contains("accesstoken")
                || normalized.startsWith("sk-") || normalized.startsWith("ghp_")
                || normalized.startsWith("gho_") || normalized.startsWith("ghu_")
                || normalized.startsWith("ghs_") || normalized.startsWith("ghr_")
                || normalized.startsWith("github_pat_") || normalized.startsWith("akia")
                // Temporary AWS credentials and common hosted-service tokens are valid
                // metric-token characters, so reject their recognizable prefixes explicitly.
                || normalized.startsWith("asia") || normalized.startsWith("ya29.")
                || normalized.startsWith("aiza")
                || normalized.startsWith("hf_")
                || normalized.startsWith("glpat-") || normalized.startsWith("xoxb-")
                || normalized.startsWith("xoxp-") || normalized.startsWith("xoxa-")
                || normalized.startsWith("xoxr-") || normalized.startsWith("xoxs-")
                || normalized.startsWith("xapp-")
                || looksLikeJwt(value);
    }

    /** JWTs are not provider identities and must not become metric labels. */
    private static boolean looksLikeJwt(String value) {
        return value.matches("eyJ[A-Za-z0-9_-]*\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")
                || value.matches("[A-Za-z0-9_-]+\\.eyJ[A-Za-z0-9_-]*\\.[A-Za-z0-9_-]+");
    }

    public void recordRequest() {
        try {
            requests.increment();
        } catch (RuntimeException ignored) {
            // Aggregate request instrumentation must not replace the request result it observes.
        }
    }

    public void setQueueDepth(long depth) {
        queueDepth.set(measuredCount(depth));
    }

    public void setUnknownBacklog(long count) {
        unknownBacklog.set(measuredCount(count));
    }

    public void setOverdueLeases(long count) {
        overdueLeases.set(measuredCount(count));
    }

    public void setOverdueOutboxClaims(long count) {
        overdueOutboxClaims.set(measuredCount(count));
    }

    public void setUnknownOutboxOutcomes(long count) {
        unknownOutboxOutcomes.set(measuredCount(count));
    }

    /** Update only the fixed optional-bridge state; instrumentation never affects bridge behavior. */
    public void setEventPlaneBridgeStatus(BridgeStatus status) {
        if (status == null) return;
        try {
            eventPlaneBridgeStatus.set(status);
        } catch (RuntimeException ignored) {
            // Optional bridge metrics must not replace a publication or readiness result.
        }
    }

    public void setOutboxStoreQueriesSupported(boolean supported) {
        if (!supported) {
            outboxStoreQueriesSupported.set(0.0);
            overdueOutboxClaims.set(Double.NaN);
            return;
        }

        outboxStoreQueriesSupported.set(Double.isFinite(overdueOutboxClaims.get()) ? 1.0 : Double.NaN);
    }

    public void setUnknownOutboxQueriesSupported(boolean supported) {
        if (!supported) {
            unknownOutboxQueriesSupported.set(0.0);
            unknownOutboxOutcomes.set(Double.NaN);
            return;
        }
        unknownOutboxQueriesSupported.set(Double.isFinite(unknownOutboxOutcomes.get()) ? 1.0 : Double.NaN);
    }

    public void setAggregateStoreQueriesSupported(boolean supported) {
        if (!supported) {
            aggregateStoreQueriesSupported.set(0.0);
            queueDepth.set(Double.NaN);
            unknownBacklog.set(Double.NaN);
            overdueLeases.set(Double.NaN);
            return;
        }

        boolean hasCompleteMeasurements = Double.isFinite(queueDepth.get())
                && Double.isFinite(unknownBacklog.get())
                && Double.isFinite(overdueLeases.get());
        aggregateStoreQueriesSupported.set(hasCompleteMeasurements ? 1.0 : Double.NaN);
    }

    // ---- DEV_ONLY local provider catalog (J-30) and outage counters (J-27) ----

    /** Fixed local provider vocabulary; never a model path, endpoint or free-form value. */
    public enum LocalProvider {
        WHISPER("whisper"), KOKORO("kokoro"), FLORENCE("florence"), QWEN("qwen"),
        GROUNDING_DINO("grounding-dino"), FFMPEG("ffmpeg");

        private final String label;

        LocalProvider(String label) { this.label = label; }

        public String label() { return label; }
    }

    /** Observed catalog readiness; READY is only ever set from a real verification or probe. */
    public enum LocalProviderState {
        READY, DEGRADED, UNAVAILABLE, NOT_ADMITTED, WITHDRAWN
    }

    /** Fixed DEV lane vocabulary for outage counters. */
    public enum OutageLane {
        SPEECH_TRANSCRIBE("speech_transcribe"), SPEECH_SYNTHESIZE("speech_synthesize"), VISION("vision"),
        GROUNDED("grounded"), RENDER("render"), VIDEO("video");

        private final String label;

        OutageLane(String label) { this.label = label; }
    }

    /** What a lane reported when its provider was down or degraded; never a success. */
    public enum OutageOutcome {
        UNAVAILABLE("unavailable"), UNKNOWN("unknown"), TIMEOUT("timeout");

        private final String label;

        OutageOutcome(String label) { this.label = label; }
    }

    private static final class LocalProviderGauges {
        private final EnumMap<LocalProviderState, AtomicReference<Double>> states =
                new EnumMap<>(LocalProviderState.class);
        private final EnumSet<LocalProviderState> registeredStates = EnumSet.noneOf(LocalProviderState.class);
        private final AtomicReference<Double> checkedAt = new AtomicReference<>(Double.NaN);
        private boolean checkedAtRegistered;
        private Instant observedAt;
        private LocalProviderState observedState;
        private boolean conflictingEqualTimeObservation;

        private LocalProviderGauges() {
            for (LocalProviderState state : LocalProviderState.values()) {
                states.put(state, new AtomicReference<>(Double.NaN));
            }
        }
    }

    private final ConcurrentMap<LocalProvider, LocalProviderGauges> localProviderGauges =
            new ConcurrentHashMap<>();

    /**
     * Export one-hot readiness for a local provider: {@code media.dev.provider.state{provider,state}} is 1 for the
     * observed state and 0 for the other four (bounded 5x5 series), and
     * {@code media.dev.provider.checked_at_seconds{provider}} is the probe time. Labels carry no path, endpoint,
     * digest, tenant or secret. A registry failure leaves readiness UNKNOWN and never escapes.
     */
    public void recordLocalProviderState(LocalProvider provider, LocalProviderState state, Instant checkedAt) {
        if (provider == null || state == null || checkedAt == null) return;
        LocalProviderGauges gauges = localProviderGauges.computeIfAbsent(
                provider, ignored -> new LocalProviderGauges());
        try {
            synchronized (gauges) {
                if (gauges.observedAt != null) {
                    int timeOrder = checkedAt.compareTo(gauges.observedAt);
                    if (timeOrder < 0 || (timeOrder == 0 && gauges.conflictingEqualTimeObservation)) return;
                    if (timeOrder == 0) {
                        if (gauges.observedState == state) return;
                        // The poll timestamps cannot order these contradictory observations. Keep every
                        // state unknown until a strictly newer poll resolves the ambiguity.
                        gauges.conflictingEqualTimeObservation = true;
                        gauges.observedState = null;
                        for (AtomicReference<Double> value : gauges.states.values()) value.set(Double.NaN);
                        return;
                    }
                }
                for (LocalProviderState each : LocalProviderState.values()) {
                    if (!gauges.registeredStates.contains(each)) {
                        Gauge.builder("media.dev.provider.state", gauges.states.get(each), AtomicReference::get)
                                .description("1 when the DEV local provider is in this observed state, 0 otherwise; NaN before the first probe")
                                .tag("service", safeService).tag("provider", provider.label())
                                .tag("state", each.name().toLowerCase(java.util.Locale.ROOT))
                                .tag("contract_version", CONTRACT_VERSION).register(registry);
                        gauges.registeredStates.add(each);
                    }
                }
                if (!gauges.checkedAtRegistered) {
                    Gauge.builder("media.dev.provider.checked_at_seconds", gauges.checkedAt, AtomicReference::get)
                            .description("Unix timestamp of the latest DEV local provider verification or probe")
                            .tag("service", safeService).tag("provider", provider.label())
                            .tag("contract_version", CONTRACT_VERSION).register(registry);
                    gauges.checkedAtRegistered = true;
                }
                // Publish readiness only after both the state family and its check timestamp
                // are registered. The stable family object retains cells from successful
                // registrations so a later retry can complete a partially registered family.
                gauges.checkedAt.set(epochSeconds(checkedAt));
                for (LocalProviderState each : LocalProviderState.values()) {
                    gauges.states.get(each).set(each == state ? 1.0 : 0.0);
                }
                gauges.observedAt = checkedAt;
                gauges.observedState = state;
                gauges.conflictingEqualTimeObservation = false;
            }
        } catch (RuntimeException registryFailure) {
            // Observational only: a registry failure must not alter the catalog or a lane result.
        }
    }

    /** Count one lane result that reported a provider outage instead of a success. */
    public void recordLocalProviderOutage(OutageLane lane, OutageOutcome outcome) {
        if (lane == null || outcome == null) return;
        try {
            registry.counter("media.dev.provider.outages",
                    "lane", lane.label,
                    "outcome", outcome.label,
                    "service", safeService,
                    "contract_version", CONTRACT_VERSION).increment();
        } catch (RuntimeException ignored) {
            // Outage counters are observational and must not replace the typed outage response.
        }
    }

    private static double measuredCount(long count) {
        return count < 0 ? Double.NaN : count;
    }
}
