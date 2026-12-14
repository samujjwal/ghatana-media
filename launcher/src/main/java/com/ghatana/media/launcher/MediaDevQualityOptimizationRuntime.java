package com.ghatana.media.launcher;

import com.ghatana.audio.video.vision.tracking.VideoTimeline;
import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.runtime.InMemoryMediaHeadLedger;
import com.ghatana.media.runtime.MediaHeadLedgerContracts.Applied;
import com.ghatana.media.runtime.MediaHeadLedgerContracts.Event;
import com.ghatana.media.runtime.MediaHeadLedgerContracts.HeadLedger;
import com.ghatana.media.runtime.MediaHeadLedgerContracts.HeadLedgerFactory;
import com.ghatana.media.runtime.MediaHeadLedgerContracts.HeadMovedException;
import com.ghatana.media.runtime.MediaHeadLedgerContracts.HeadState;
import com.ghatana.media.runtime.MediaHeadLedgerContracts.Kind;
import com.ghatana.media.runtime.MediaHeadLedgerContracts.LineageOwnershipException;
import com.ghatana.media.runtime.MediaHeadLedgerContracts.NothingToUndoException;
import com.ghatana.media.runtime.MediaHeadLedgerContracts.RequestReusedException;
import com.ghatana.media.runtime.MediaOperationDeadline;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.OutputRef;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseProvenance;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationOrigin;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseParent;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseProvenance;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseRegistration;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentAuthority;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.ServiceLoader;
import java.util.HexFormat;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * DEV_ONLY bounded quality optimization of a stored video (J-19 {@code media.dev.outcome-bounded-quality-improvement}).
 *
 * <p>The caller names one exact owner-visible source, an optional independent reference, an explicit comparison basis,
 * and a target: either the smallest file whose measured luma SSIM or PSNR meets a threshold
 * ({@code MIN_BYTES_AT_QUALITY}), or the highest measured quality whose file stays within a byte budget
 * ({@code MAX_QUALITY_UNDER_BYTES}). The runtime runs a bounded bisection over a CRF ladder
 * ({@link MediaDevQualitySearch}): every attempt is a real FFmpeg libx264 encode of the source (single-threaded and
 * bit-exact so identical inputs give identical video packets; audio copied bit for bit). Decoded luma is compared
 * frame by frame against the exact source for source-relative encoding fidelity, or against the exact independent
 * reference for independent-reference comparison, pairing by exact presentation instant and using the same Java
 * PSNR/SSIM as the J-08 comparison. Every measured attempt is written to the semantic report; per-attempt resource
 * consumption is persisted alongside it in the registered report record and response envelope.
 *
 * <p>One runtime admits at most one optimizer search at a time. After the parent authenticates the caller, checks
 * route permission, and parses/validates the bounded request, the HTTP launcher supervises each invocation in a
 * disposable loopback-only Media JVM and starts the 300-second monotonic clock before child startup/delegation. Thus
 * inbound authentication and request-body parsing are outside the optimizer execution budget. The remaining budget
 * is passed into the worker's {@link Run}; child-process search, filesystem staging, rights reads,
 * canonical PostgreSQL/S3 upload registration, request-ledger completion and head application use that same deadline
 * and bounded per-call process/store timeouts. If an uncancellable local operation stalls, the parent kills and
 * reaps the complete worker process tree before releasing optimizer admission. An unconfirmed kill keeps that slot
 * closed and a later same-request retry must reap the old tree first. The final response write from the parent to the
 * remote caller is outside the optimizer-process budget, so this remains a hard bound on optimization execution and
 * worker cleanup rather than a hard end-to-end HTTP socket-write cap. An ambiguous deadline after durable registration
 * begins is reported as UNKNOWN and remains recoverable by the same request and upload idempotency keys.
 *
 * <p>Outcomes are typed. {@code SELECTED}: the best attempt that satisfied the target becomes a NEW immutable artifact
 * version and the lineage head moves to it (an {@code APPLY} event in the append-only head ledger); the source is never
 * touched. {@code ABSTAINED}: no attempt satisfied the target inside the bounds, so no successor is selected and the
 * head does not move. For an independent-reference search, the best actually measured attempt is retained as a
 * decline-only review candidate, clearly marked ineligible; only an explicit user {@code DECLINE_SUCCESSOR} action can
 * record that decision. It is never represented as an eligible or selected successor. {@code undo} appends an
 * {@code UNDO} event so the previous head (the very same immutable version) is the head again.
 *
 * <p>Rights: each exact input version must resolve ADMITTED for PROCESSING for {@code video.optimize} on every call,
 * a replay included. Exact verified-license provenance returned by the same rights authority is recorded in the report
 * and both output lineages. Licensed derived outputs receive a separately scoped exact-version ledger record after
 * durable output registration. Derived inputs preserve an exact immediate parent edge so the authority can revalidate
 * their full ancestry. The independent comparison reference remains measurement-only. Cancellation:
 * {@link #cancel} stops a search in flight (the FFmpeg process is killed) before anything is registered; once
 * registration has begun the run is past its cancellation point.
 *
 * @doc.type class
 * @doc.purpose DEV_ONLY bounded real-encode quality search with measured report, reversible head and undo
 * @doc.layer product
 * @doc.pattern Service
 */
final class MediaDevQualityOptimizationRuntime implements AutoCloseable {
    static final String REPORT_SCHEMA = "media.dev.quality-optimization-report.v4";
    private static final String PREVIOUS_REPORT_SCHEMA = "media.dev.quality-optimization-report.v3";
    private static final String LEGACY_REPORT_SCHEMA = "media.dev.quality-optimization-report.v2";
    private static final String EARLIEST_REPORT_SCHEMA = "media.dev.quality-optimization-report.v1";
    static final String VIDEO_SCHEMA = "media.dev.quality-optimized-video.v1";
    static final String REGISTERED_REPORT_SCHEMA = "media.dev.quality-optimization-report-record.v1";
    static final String KIND_REPORT = "QUALITY_OPTIMIZATION_REPORT";
    static final String KIND_VIDEO = "QUALITY_OPTIMIZED_VIDEO";
    static final String LANE = "quality.optimize";
    private static final String RIGHTS_PURPOSE = "video.optimize";
    static final int MAX_ATTEMPTS = 8;
    static final int CRF_FLOOR = 12;
    static final int CRF_CEILING = 45;
    static final long MAX_CANDIDATE_STORAGE_BYTES = 64L * 1024L * 1024L;
    static final Duration MAX_SEARCH_DURATION = Duration.ofSeconds(300);
    static final long MAX_SEARCH_DURATION_MILLIS = 300_000L;
    static final int MAX_CONCURRENT_SEARCHES = 1;
    static final int DEFAULT_CRF_MIN = 16;
    static final int DEFAULT_CRF_MAX = 40;
    static final int DEFAULT_ATTEMPTS = 6;
    static final long MIN_BYTE_BUDGET = 4_096L;
    private static final Duration AUDIO_TIMEOUT = Duration.ofMinutes(2);
    // BoundedProcessRunner can spend up to 5s confirming process-tree termination. Reserve a further margin for
    // currentness checks and durable output registration. Store calls receive the remaining monotonic budget and
    // enforce per-call SQL/network timeouts; synchronous local filesystem/HTTP response work remains outside that
    // provider timeout guarantee and a late durable completion is therefore reported as UNKNOWN.
    private static final Duration FINALIZATION_RESERVE = Duration.ofSeconds(10);
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    // ------------------------------------------------------------------ requests and results

    enum Metric {
        SSIM("ssim", 0.5, 0.9999), PSNR("psnr", 20.0, 80.0);

        final String wire;
        final double min;
        final double max;

        Metric(String wire, double min, double max) { this.wire = wire; this.min = min; this.max = max; }

        static Metric parse(String text) {
            for (Metric metric : values()) if (metric.wire.equals(text)) return metric;
            throw parameter("target.metric", "target.metric must be ssim or psnr");
        }
    }

    /** States whether candidate eligibility is measured against the exact input or an independent lossless reference. */
    enum ComparisonBasis {
        SOURCE_RELATIVE_ENCODING_FIDELITY("SOURCE_RELATIVE_ENCODING_FIDELITY"),
        INDEPENDENT_REFERENCE("INDEPENDENT_REFERENCE");

        final String wire;

        ComparisonBasis(String wire) { this.wire = wire; }

        static ComparisonBasis parse(String text) {
            for (ComparisonBasis basis : values()) if (basis.wire.equals(text)) return basis;
            throw parameter("comparisonBasis", "comparisonBasis must be SOURCE_RELATIVE_ENCODING_FIDELITY or INDEPENDENT_REFERENCE");
        }
    }

    /** Declared target; exactly one of {@code minQuality} / {@code maxBytes} is meaningful per goal. */
    record Target(MediaDevQualitySearch.Goal goal, Metric metric, double minQuality, long maxBytes) {
        Target {
            Objects.requireNonNull(goal, "goal");
            Objects.requireNonNull(metric, "metric");
            if (goal == MediaDevQualitySearch.Goal.MIN_BYTES_AT_QUALITY) {
                if (!Double.isFinite(minQuality) || minQuality < metric.min || minQuality > metric.max) {
                    throw parameter("target.minQuality", "target.minQuality for " + metric.wire + " must be within ["
                            + metric.min + ", " + metric.max + "]");
                }
            } else if (maxBytes < MIN_BYTE_BUDGET || maxBytes > MediaDevVideoRuntime.MAX_OUTPUT_BYTES) {
                throw parameter("target.maxBytes", "target.maxBytes must be within [" + MIN_BYTE_BUDGET + ", "
                        + MediaDevVideoRuntime.MAX_OUTPUT_BYTES + "]");
            }
        }

        Map<String, Object> view() {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("type", goal.name());
            view.put("metric", metric.wire);
            if (goal == MediaDevQualitySearch.Goal.MIN_BYTES_AT_QUALITY) view.put("minQuality", minQuality);
            else view.put("maxBytes", maxBytes);
            return view;
        }
    }

    record Reference(String artifactId, String artifactVersionId, String provenanceRef) {
        Reference {
            artifactId = shortId(artifactId, "reference.artifactId");
            artifactVersionId = shortId(artifactVersionId, "reference.artifactVersionId");
            provenanceRef = shortId(provenanceRef, "reference.provenanceRef");
        }
    }

    record OptimizeRequest(String requestId, String lineageId, String artifactId, String artifactVersionId,
                           ComparisonBasis comparisonBasis, Reference reference, Target target,
                           int crfMin, int crfMax, int maxAttempts) {
        OptimizeRequest(String requestId, String lineageId, String artifactId, String artifactVersionId,
                Reference reference, Target target, int crfMin, int crfMax, int maxAttempts) {
            this(requestId, lineageId, artifactId, artifactVersionId,
                    ComparisonBasis.INDEPENDENT_REFERENCE, reference, target, crfMin, crfMax, maxAttempts);
        }

        OptimizeRequest {
            requestId = shortId(requestId, "requestId");
            lineageId = shortId(lineageId, "lineageId");
            Objects.requireNonNull(artifactId, "artifactId");
            Objects.requireNonNull(artifactVersionId, "artifactVersionId");
            Objects.requireNonNull(comparisonBasis, "comparisonBasis");
            if (comparisonBasis == ComparisonBasis.INDEPENDENT_REFERENCE && reference == null) {
                throw parameter("reference", "INDEPENDENT_REFERENCE requires an exact independent reference");
            }
            if (comparisonBasis == ComparisonBasis.SOURCE_RELATIVE_ENCODING_FIDELITY && reference != null) {
                throw parameter("reference", "source-relative encoding fidelity must not include an independent reference");
            }
            Objects.requireNonNull(target, "target");
            if (reference != null && artifactId.equals(reference.artifactId())
                    && artifactVersionId.equals(reference.artifactVersionId())) {
                throw parameter("reference", "the quality reference must be a distinct exact artifact version");
            }
            if (crfMin < CRF_FLOOR || crfMax > CRF_CEILING || crfMin > crfMax) {
                throw parameter("search.crf", "search.crfMin and search.crfMax must satisfy " + CRF_FLOOR
                        + " <= crfMin <= crfMax <= " + CRF_CEILING);
            }
            if (maxAttempts < 1 || maxAttempts > MAX_ATTEMPTS) {
                throw parameter("search.maxAttempts", "search.maxAttempts must be within [1, " + MAX_ATTEMPTS + "]");
            }
        }
    }

    /** Durable view of one optimization: report, selected or decline-review candidate, and optional head event. */
    record QualityResult(MediaArtifact report, Map<String, Object> reportLineage, Map<String, Object> document,
                         MediaArtifact chosen, Map<String, Object> chosenLineage,
                         MediaArtifact declineCandidate, Map<String, Object> declineCandidateLineage,
                         Event applied, boolean replayed, Resolution admission, Resolution referenceAdmission,
                         Run operationRun)
            implements MediaDevRenderAdmission.ReplayAware {
        @Override public boolean replayedResult() { return replayed; }
        boolean selected() { return chosen != null; }
    }

    record LineageView(String lineageId, List<Event> events, HeadState state) { }

    record ProjectApplyInputs(MediaArtifact report, MediaArtifact original, MediaArtifact candidate,
                              Map<String, Object> localChoice) { }

    record UndoResult(Event undone, Event head, boolean replayed, HeadState state) { }

    static final class QualityParameterException extends IllegalArgumentException {
        private final String parameter;
        QualityParameterException(String parameter, String message) { super(message); this.parameter = parameter; }
        String code() { return "QUALITY_PARAMETER_OUT_OF_RANGE"; }
        String parameter() { return parameter; }
    }

    static final class QualityRefusedException extends RuntimeException {
        private final int status;
        private final String code;
        private final Map<String, Object> details;
        QualityRefusedException(int status, String code, String message) { this(status, code, message, Map.of()); }
        QualityRefusedException(int status, String code, String message, Map<String, Object> details) {
            super(message, null, false, false);
            this.status = status;
            this.code = code;
            this.details = details;
        }
        int status() { return status; }
        String code() { return code; }
        Map<String, Object> details() { return details; }
    }

    /** The search was cancelled before anything was registered. */
    static final class QualityCancelledException extends RuntimeException {
        QualityCancelledException() { super("the optimization was cancelled before anything was registered", null, false, false); }
    }

    private static QualityParameterException parameter(String name, String message) {
        return new QualityParameterException(name, message);
    }

    private static QualityRefusedException searchDeadlineRefused(Run run) {
        int publishedOutputs = run.publishedOutputCount();
        if (publishedOutputs > 0 || run.durableFinalizationStarted()) {
            return new QualityRefusedException(503, "QUALITY_SEARCH_OUTCOME_UNKNOWN",
                    "the deadline was reached during durable output finalization; one or more outputs may exist without a completed optimization result",
                    Map.of("maxSearchDurationMillis", MAX_SEARCH_DURATION_MILLIS,
                            "elapsedMillis", run.elapsedMillis(), "outcome", "UNKNOWN",
                            "publishedOutputCount", publishedOutputs,
                            "durableFinalizationStarted", run.durableFinalizationStarted(),
                            "storeCallTimeoutEnforced", false,
                            "mediaPersistencePerCallTimeoutsEnforced", true,
                            "endToEndHardCap", false,
                            "headMayHaveMoved", run.headMayHaveMoved()));
        }
        return new QualityRefusedException(408, "QUALITY_SEARCH_DEADLINE_EXCEEDED",
                "the quality optimization could not reach durable finalization within its 300 second search budget; no output artifact was published",
                Map.of("maxSearchDurationMillis", MAX_SEARCH_DURATION_MILLIS,
                        "elapsedMillis", run.elapsedMillis(), "outcome", "NOT_REGISTERED"));
    }

    private static String shortId(String value, String field) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}")) {
            throw parameter(field, field + " must be a 1-100 character opaque id");
        }
        return value;
    }

    // ------------------------------------------------------------------ composition

    /** One in-flight search: RUNNING, CANCELLED (stop requested) or COMMITTING (registration has begun). */
    static final class Run implements MediaOperationDeadline {
        static final int RUNNING = 0;
        static final int CANCELLED = 1;
        static final int COMMITTING = 2;
        private final long startedNanos = System.nanoTime();
        private final Duration maxDuration;
        private final BoundedProcessRunner.CancellationSource cancellation = new BoundedProcessRunner.CancellationSource();
        final BoundedProcessRunner.CancellationToken token = () -> cancellation.isCancelled()
                || processDeadlineReached();
        final AtomicInteger state = new AtomicInteger(RUNNING);
        private final AtomicInteger publishedOutputs = new AtomicInteger();
        private final AtomicInteger headApplied = new AtomicInteger();
        private final AtomicInteger headApplyStarted = new AtomicInteger();
        private final AtomicInteger finalizationStarted = new AtomicInteger();

        Run() { this(MAX_SEARCH_DURATION); }

        Run(Duration maxDuration) {
            this.maxDuration = Objects.requireNonNull(maxDuration, "maxDuration");
            if (maxDuration.isZero() || maxDuration.isNegative()) {
                throw new IllegalArgumentException("maxDuration must be positive");
            }
            // Fixed product bounds are small, but reject overflow here so no future caller can create an
            // unbounded token through Duration.toNanos saturation.
            try { maxDuration.toNanos(); }
            catch (ArithmeticException tooLarge) {
                throw new IllegalArgumentException("maxDuration is too large", tooLarge);
            }
        }

        synchronized boolean cancel() {
            if (state.compareAndSet(RUNNING, CANCELLED)) {
                cancellation.cancel();
                return true;
            }
            return state.get() == CANCELLED;
        }

        boolean cancelled() { return state.get() == CANCELLED; }

        synchronized boolean commit() {
            if (state.get() != RUNNING) return false;
            if (deadlineStopping() || deadlineReached()) throw searchDeadlineRefused(this);
            if (!state.compareAndSet(RUNNING, COMMITTING)) return false;
            // Recheck after the transition so crossing the bound at the commit fence still fails before any output
            // registration begins. cancel() is synchronized on the same Run, so no caller sees a false cancellation
            // point during this check.
            if (deadlineStopping() || deadlineReached()) {
                state.compareAndSet(COMMITTING, RUNNING);
                throw searchDeadlineRefused(this);
            }
            return true;
        }

        long elapsedNanos() { return Math.max(0L, System.nanoTime() - startedNanos); }

        @Override public long remainingNanos() { return maxDuration.toNanos() - elapsedNanos(); }

        long elapsedMillis() { return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(elapsedNanos()); }

        boolean deadlineReached() { return elapsedNanos() >= maxDuration.toNanos(); }

        private boolean processDeadlineReached() {
            long remaining = remainingNanos();
            return remaining <= FINALIZATION_RESERVE.toNanos();
        }

        boolean deadlineStopping() { return processDeadlineReached(); }

        int publishedOutputCount() { return publishedOutputs.get(); }

        boolean durableFinalizationStarted() { return finalizationStarted.get() == 1; }

        boolean headMayHaveMoved() { return headApplied.get() == 1 || headApplyStarted.get() == 1; }

        void requireHardDeadline() {
            if (deadlineReached()) throw searchDeadlineRefused(this);
        }

        void beginDurableFinalization() {
            if (cancelled()) throw new QualityCancelledException();
            if (durableFinalizationStarted()) {
                requireHardDeadline();
                return;
            }
            if (deadlineStopping() || deadlineReached()) throw searchDeadlineRefused(this);
            finalizationStarted.set(1);
        }

        void markOutputPublished() {
            publishedOutputs.incrementAndGet();
            requireHardDeadline();
        }

        void markHeadApplied() {
            headApplied.set(1);
            requireHardDeadline();
        }

        void markRecoveredHeadApply() {
            finalizationStarted.set(1);
            publishedOutputs.set(2);
            headApplyStarted.set(1);
            headApplied.set(1);
        }

        void markHeadApplyStarted() { headApplyStarted.set(1); }

        Duration remainingProcessTimeout(Duration configuredMaximum) {
            Objects.requireNonNull(configuredMaximum, "configuredMaximum");
            long remaining = remainingNanos() - FINALIZATION_RESERVE.toNanos();
            if (remaining <= 0) throw searchDeadlineRefused(this);
            Duration budget = Duration.ofNanos(remaining);
            return budget.compareTo(configuredMaximum) < 0 ? budget : configuredMaximum;
        }

        void requireTime() {
            if (cancelled()) throw new QualityCancelledException();
            if (deadlineStopping() || deadlineReached()) throw searchDeadlineRefused(this);
        }
    }

    private final MediaDevVideoRuntime video;
    private final MediaRuntime runtime;
    private final MediaDevRequestLedger ledger;
    private final HeadLedger heads;
    private final MediaDevRightsRuntime derivedRightsRegistrar;
    private final Map<String, Run> inflight = new ConcurrentHashMap<>();
    private final AtomicReference<Run> activeSearch = new AtomicReference<>();

    MediaDevQualityOptimizationRuntime(MediaDevVideoRuntime video, MediaDevRequestLedger ledger, HeadLedger heads) {
        this(video, ledger, heads, null);
    }

    MediaDevQualityOptimizationRuntime(MediaDevVideoRuntime video, MediaDevRequestLedger ledger, HeadLedger heads,
                                       MediaDevRightsRuntime derivedRightsRegistrar) {
        this.video = Objects.requireNonNull(video, "video");
        this.runtime = video.mediaRuntime();
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.heads = Objects.requireNonNull(heads, "heads");
        this.derivedRightsRegistrar = derivedRightsRegistrar;
    }

    /**
     * Null when no absolute FFmpeg/FFprobe pair is configured. The head ledger is durable (PostgreSQL V041) exactly when
     * the request ledger is; otherwise it is a process-local ledger that is explicitly non-durable.
     */
    static MediaDevQualityOptimizationRuntime compose(MediaRuntime runtime, Map<String, String> environment,
                                                      RightsConsentResolver rights, MediaDevRequestLedger ledger) {
        return compose(runtime, environment, rights, ledger, null);
    }

    static MediaDevQualityOptimizationRuntime compose(MediaRuntime runtime, Map<String, String> environment,
            RightsConsentResolver rights, MediaDevRequestLedger ledger, MediaDevRightsRuntime derivedRightsRegistrar) {
        MediaDevVideoRuntime video = MediaDevVideoRuntime.compose(runtime, environment, rights, ledger);
        if (video == null) return null;
        HeadLedger heads = ledger.durable() ? openPostgresql(environment) : new InMemoryMediaHeadLedger();
        return new MediaDevQualityOptimizationRuntime(video, ledger, heads, derivedRightsRegistrar);
    }

    private static HeadLedger openPostgresql(Map<String, String> environment) {
        List<HeadLedgerFactory> factories = ServiceLoader.load(HeadLedgerFactory.class).stream()
                .map(ServiceLoader.Provider::get)
                .filter(factory -> "postgresql-dev-head-ledger".equals(factory.factoryId())).toList();
        if (factories.size() != 1) {
            throw new IllegalStateException("exactly one PostgreSQL DEV_ONLY head ledger factory is required");
        }
        return factories.getFirst().createDevOnly(Map.copyOf(environment));
    }

    Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("optimization", true);
        out.put("goals", List.of(MediaDevQualitySearch.Goal.MIN_BYTES_AT_QUALITY.name(),
                MediaDevQualitySearch.Goal.MAX_QUALITY_UNDER_BYTES.name()));
        out.put("metrics", List.of(Metric.SSIM.wire, Metric.PSNR.wire));
        out.put("bounds", Map.of("maxAttempts", MAX_ATTEMPTS, "crfFloor", CRF_FLOOR, "crfCeiling", CRF_CEILING,
                "maxCandidateStorageBytes", MAX_CANDIDATE_STORAGE_BYTES,
                "maxSearchDurationMillis", MAX_SEARCH_DURATION_MILLIS,
                "maxConcurrentSearches", MAX_CONCURRENT_SEARCHES,
                "finalizationReserveMillis", FINALIZATION_RESERVE.toMillis(),
                "durableFinalization", durableFinalizationBounds(),
                "maxFrames", MediaDevVideoRuntime.MAX_COMPARE_FRAMES, "maxPixels", MediaDevVideoRuntime.MAX_COMPARE_PIXELS));
        out.put("activeSearches", activeSearch.get() == null ? 0 : 1);
        out.put("headLedger", Map.of("ledgerId", heads.ledgerId(), "ready", heads.ready(),
                "durable", ledger.durable()));
        out.put("scope", "DEV_ONLY");
        return out;
    }

    // ------------------------------------------------------------------ read

    /** Reopens a registered report (with its parsed document) for its owner, or empty. */
    Optional<QualityResult> reopenReport(String tenantId, String principalId, String reportArtifactId) {
        Optional<MediaArtifact> found = runtime.artifact(tenantId, principalId, reportArtifactId)
                .filter(artifact -> REPORT_SCHEMA.equals(artifact.metadata().get("videoSchema"))
                        || PREVIOUS_REPORT_SCHEMA.equals(artifact.metadata().get("videoSchema"))
                        || LEGACY_REPORT_SCHEMA.equals(artifact.metadata().get("videoSchema"))
                        || EARLIEST_REPORT_SCHEMA.equals(artifact.metadata().get("videoSchema")));
        if (found.isEmpty()) return Optional.empty();
        MediaArtifact report = found.get();
        Map<String, Object> lineage = lineageOf(report);
        Map<String, Object> document = readDocument(tenantId, principalId, report);
        MediaArtifact chosen = null;
        Map<String, Object> chosenLineage = Map.of();
        if (lineage.get("chosenOutput") instanceof Map<?, ?> ref && ref.get("artifactId") instanceof String id) {
            Optional<MediaArtifact> output = runtime.artifact(tenantId, principalId, id)
                    .filter(artifact -> VIDEO_SCHEMA.equals(artifact.metadata().get("videoSchema"))
                            && artifact.artifactId().equals(id)
                            && artifact.versionId().equals(ref.get("artifactVersionId"))
                            && artifact.sha256().equals(ref.get("sha256")));
            if (output.isPresent()) {
                chosen = output.get();
                boolean currentReport = REPORT_SCHEMA.equals(report.metadata().get("videoSchema"));
                boolean carriesCandidateBinding = document.get("candidateArtifactVersionRef") instanceof Map<?, ?>;
                if (currentReport || carriesCandidateBinding) {
                    requireReportCandidateBinding(document, chosen);
                    chosenLineage = chosenLineageProjection(chosen, lineageOf(chosen));
                } else {
                    // V1 reports predate exact candidate-version references in their report documents.
                    chosenLineage = lineageOf(chosen);
                }
            }
        }
        MediaArtifact declineCandidate = null;
        Map<String, Object> declineCandidateLineage = Map.of();
        if (lineage.get("declineCandidateOutput") instanceof Map<?, ?> ref
                && ref.get("artifactId") instanceof String id
                && ref.get("artifactVersionId") instanceof String version) {
            Optional<MediaArtifact> output = runtime.artifact(tenantId, principalId, id)
                    .filter(artifact -> VIDEO_SCHEMA.equals(artifact.metadata().get("videoSchema"))
                            && artifact.artifactId().equals(id)
                            && artifact.versionId().equals(version)
                            && artifact.sha256().equals(ref.get("sha256")));
            if (output.isPresent()) {
                declineCandidate = output.get();
                requireReportCandidateBinding(document, declineCandidate, "declineCandidateAttempt");
                declineCandidateLineage = chosenLineageProjection(declineCandidate, lineageOf(declineCandidate));
            }
        }
        requireCurrentReportOutputShape(report, document, chosen, declineCandidate);
        if (document.containsKey("inputRightsProvenance")) {
            Object persistedRights = document.get("inputRightsProvenance");
            if (!Objects.equals(persistedRights, lineage.get("inputRightsProvenance"))) {
                throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                        "the report rights provenance does not match its registered artifact lineage");
            }
            if (chosen != null && !Objects.equals(persistedRights,
                    lineageOf(chosen).get("inputRightsProvenance"))) {
                throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                        "the selected output rights provenance does not match the report");
            }
            if (declineCandidate != null && !Objects.equals(persistedRights,
                    lineageOf(declineCandidate).get("inputRightsProvenance"))) {
                throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                        "the decline review candidate rights provenance does not match the report");
            }
        }
        return Optional.of(new QualityResult(report, lineage, document, chosen, chosenLineage, declineCandidate,
                declineCandidateLineage, null, true, null, null, null));
    }

    private Optional<QualityResult> reopenReport(String tenantId, String principalId, OutputRef reportRef,
                                                  Run run) {
        run.requireTime();
        var reportReference = new com.ghatana.media.runtime.MediaArtifactVersionReference(
                reportRef.artifactId(), reportRef.versionId());
        Optional<MediaArtifact> found = runtime.artifact(tenantId, principalId, reportReference, run)
                .filter(artifact -> REPORT_SCHEMA.equals(artifact.metadata().get("videoSchema"))
                        || PREVIOUS_REPORT_SCHEMA.equals(artifact.metadata().get("videoSchema"))
                        || LEGACY_REPORT_SCHEMA.equals(artifact.metadata().get("videoSchema"))
                        || EARLIEST_REPORT_SCHEMA.equals(artifact.metadata().get("videoSchema")));
        if (found.isEmpty()) return Optional.empty();
        MediaArtifact report = found.get();
        Map<String, Object> lineage = lineageOf(report);
        Map<String, Object> document = readDocument(tenantId, principalId, report, run);
        MediaArtifact chosen = null;
        Map<String, Object> chosenLineage = Map.of();
        if (lineage.get("chosenOutput") instanceof Map<?, ?> ref
                && ref.get("artifactId") instanceof String id
                && ref.get("artifactVersionId") instanceof String version) {
            run.requireTime();
            Optional<MediaArtifact> output = runtime.artifact(tenantId, principalId,
                            new com.ghatana.media.runtime.MediaArtifactVersionReference(id, version), run)
                    .filter(artifact -> VIDEO_SCHEMA.equals(artifact.metadata().get("videoSchema"))
                            && artifact.artifactId().equals(id)
                            && artifact.versionId().equals(version)
                            && artifact.sha256().equals(ref.get("sha256")));
            if (output.isPresent()) {
                chosen = output.get();
                boolean currentReport = REPORT_SCHEMA.equals(report.metadata().get("videoSchema"));
                boolean carriesCandidateBinding = document.get("candidateArtifactVersionRef") instanceof Map<?, ?>;
                if (currentReport || carriesCandidateBinding) {
                    requireReportCandidateBinding(document, chosen);
                    chosenLineage = chosenLineageProjection(chosen, lineageOf(chosen));
                } else {
                    chosenLineage = lineageOf(chosen);
                }
            }
        }
        MediaArtifact declineCandidate = null;
        Map<String, Object> declineCandidateLineage = Map.of();
        if (lineage.get("declineCandidateOutput") instanceof Map<?, ?> ref
                && ref.get("artifactId") instanceof String id
                && ref.get("artifactVersionId") instanceof String version) {
            run.requireTime();
            Optional<MediaArtifact> output = runtime.artifact(tenantId, principalId,
                            new com.ghatana.media.runtime.MediaArtifactVersionReference(id, version), run)
                    .filter(artifact -> VIDEO_SCHEMA.equals(artifact.metadata().get("videoSchema"))
                            && artifact.artifactId().equals(id)
                            && artifact.versionId().equals(version)
                            && artifact.sha256().equals(ref.get("sha256")));
            if (output.isPresent()) {
                declineCandidate = output.get();
                requireReportCandidateBinding(document, declineCandidate, "declineCandidateAttempt");
                declineCandidateLineage = chosenLineageProjection(declineCandidate, lineageOf(declineCandidate));
            }
        }
        requireCurrentReportOutputShape(report, document, chosen, declineCandidate);
        if (document.containsKey("inputRightsProvenance")) {
            Object persistedRights = document.get("inputRightsProvenance");
            if (!Objects.equals(persistedRights, lineage.get("inputRightsProvenance"))) {
                throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                        "the report rights provenance does not match its registered artifact lineage");
            }
            if (chosen != null && !Objects.equals(persistedRights,
                    lineageOf(chosen).get("inputRightsProvenance"))) {
                throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                        "the selected output rights provenance does not match the report");
            }
            if (declineCandidate != null && !Objects.equals(persistedRights,
                    lineageOf(declineCandidate).get("inputRightsProvenance"))) {
                throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                        "the decline review candidate rights provenance does not match the report");
            }
        }
        run.requireTime();
        return Optional.of(new QualityResult(report, lineage, document, chosen, chosenLineage, declineCandidate,
                declineCandidateLineage, null, true, null, null, run));
    }

    private static void requireCurrentReportOutputShape(MediaArtifact report, Map<String, Object> document,
                                                        MediaArtifact chosen, MediaArtifact declineCandidate) {
        if (!REPORT_SCHEMA.equals(report.metadata().get("videoSchema"))) return;
        boolean selected = "SELECTED".equals(document.get("outcome"));
        boolean independentReference = ComparisonBasis.INDEPENDENT_REFERENCE.wire
                .equals(document.get("comparisonBasis"));
        boolean requiresDeclineCandidate = !selected && independentReference;
        MediaArtifact measuredCandidate = selected ? chosen : declineCandidate;
        String attemptField = selected ? "chosenAttempt" : "declineCandidateAttempt";
        String expectedDisposition = selected ? "TARGET_ELIGIBLE_SUCCESSOR" : "INELIGIBLE_DECLINE_REVIEW_ONLY";
        Map<String, Object> measuredRow = null;
        if (measuredCandidate != null) {
            int attemptIndex = number(document.get(attemptField), attemptField).intValue();
            measuredRow = objectRows(document.get("attempts"), "attempts").stream()
                    .filter(row -> number(row.get("attempt"), "attempt").intValue() == attemptIndex)
                    .findFirst().orElse(null);
        }
        boolean candidateBindingMatches = measuredCandidate == null
                ? document.get("candidateArtifactVersionRef") == null
                        && document.get(attemptField) == null
                : expectedDisposition.equals(document.get("candidateDisposition"))
                        && MediaDevVideoRuntime.sourceRef(measuredCandidate)
                                .equals(document.get("candidateArtifactVersionRef"))
                        && measuredRow != null
                        && MediaDevVideoRuntime.sourceRef(measuredCandidate)
                                .equals(measuredRow.get("candidateArtifactVersionRef"))
                        && "OBSERVED".equals(measuredRow.get("status"))
                        && "CURRENT".equals(measuredRow.get("currentness"))
                        && Boolean.valueOf(selected).equals(measuredRow.get("feasible"));
        if (selected && chosen == null || requiresDeclineCandidate && declineCandidate == null
                || chosen != null && declineCandidate != null
                || declineCandidate != null && !requiresDeclineCandidate || !candidateBindingMatches) {
            throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                    "the exact current report does not resolve to its required immutable candidate output");
        }
    }

    private static void requireReportCandidateBinding(Map<String, Object> document, MediaArtifact chosen) {
        requireReportCandidateBinding(document, chosen, "chosenAttempt");
    }

    private static void requireReportCandidateBinding(Map<String, Object> document, MediaArtifact chosen,
                                                      String attemptField) {
        Map<String, Object> exactCandidateRef = MediaDevVideoRuntime.sourceRef(chosen);
        if (!exactCandidateRef.equals(document.get("candidateArtifactVersionRef"))) {
            throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                    "The report does not bind the exact immutable measured candidate version");
        }
        int chosenAttempt = number(document.get(attemptField), attemptField).intValue();
        Map<String, Object> measured = objectRows(document.get("attempts"), "attempts").stream()
                .filter(row -> number(row.get("attempt"), "attempt").intValue() == chosenAttempt)
                .findFirst().orElseThrow(() -> new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                        "The exact selected attempt is missing from the report"));
        if (!exactCandidateRef.equals(measured.get("candidateArtifactVersionRef"))) {
            throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                    "The selected attempt does not bind the exact immutable candidate version");
        }
    }

    /** Returns a read projection that binds the measured attempt to its exact immutable candidate artifact. */
    private static Map<String, Object> chosenLineageProjection(MediaArtifact chosen, Map<String, Object> storedLineage) {
        Map<String, Object> projected = new LinkedHashMap<>(storedLineage);
        Map<String, Object> optimization = new LinkedHashMap<>(objectValue(projected.get("optimization"),
                "chosenLineage.optimization"));
        Map<String, Object> measured = new LinkedHashMap<>(objectValue(optimization.get("measured"),
                "chosenLineage.optimization.measured"));
        Map<String, Object> exactCandidateRef = MediaDevVideoRuntime.sourceRef(chosen);
        Object storedCandidateRef = measured.get("candidateArtifactVersionRef");
        if (storedCandidateRef != null && !exactCandidateRef.equals(storedCandidateRef)) {
            throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                    "The chosen artifact lineage names a different immutable candidate version");
        }
        measured.put("candidateArtifactVersionRef", exactCandidateRef);
        optimization.put("measured", measured);
        projected.put("optimization", optimization);
        return projected;
    }

    private Map<String, Object> readDocument(String tenantId, String principalId, MediaArtifact report) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            runtime.copyArtifactContent(tenantId, principalId, report.artifactId(), report.version(), out, 4L << 20)
                    .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
            Map<String, Object> record = JSON.readValue(out.toByteArray(), new TypeReference<LinkedHashMap<String, Object>>() { });
            if (!REGISTERED_REPORT_SCHEMA.equals(record.get("schema"))
                    || !(record.get("requestId") instanceof String requestId) || requestId.isBlank()
                    || !requestId.equals(report.metadata().get("requestId"))
                    || !(record.get("report") instanceof Map<?, ?> inner)) {
                throw new IllegalStateException("registered quality report identity does not match its artifact");
            }
            Map<String, Object> document = new LinkedHashMap<>();
            inner.forEach((k, v) -> document.put(String.valueOf(k), v));
            String digest = MediaDevProjectRenderRuntime.sha256Hex(MediaDevVideoRuntime.jsonBytes(document));
            if (!digest.equals(record.get("reportSha256")) || !digest.equals(report.metadata().get("reportSha256"))) {
                throw new IllegalStateException("registered quality report digest does not match its artifact");
            }
            if (!JSON.readTree(JSON.writeValueAsBytes(record.get("resourceConsumption")))
                    .equals(JSON.readTree(JSON.writeValueAsBytes(report.metadata().get("resourceConsumption"))))) {
                throw new IllegalStateException("registered quality resource consumption does not match its artifact");
            }
            return document;
        } catch (IOException | RuntimeException failure) {
            throw MediaDevRequestLedger.outputUnavailable(LANE);
        }
    }

    private Map<String, Object> readDocument(String tenantId, String principalId, MediaArtifact report, Run run) {
        try {
            run.requireTime();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            runtime.copyArtifactContent(tenantId, principalId, report.artifactId(), report.version(), out, 4L << 20,
                            run)
                    .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
            run.requireTime();
            Map<String, Object> record = JSON.readValue(out.toByteArray(), new TypeReference<LinkedHashMap<String, Object>>() { });
            if (!REGISTERED_REPORT_SCHEMA.equals(record.get("schema"))
                    || !(record.get("requestId") instanceof String requestId) || requestId.isBlank()
                    || !requestId.equals(report.metadata().get("requestId"))
                    || !(record.get("report") instanceof Map<?, ?> inner)) {
                throw new IllegalStateException("registered quality report identity does not match its artifact");
            }
            Map<String, Object> document = new LinkedHashMap<>();
            inner.forEach((k, v) -> document.put(String.valueOf(k), v));
            String digest = MediaDevProjectRenderRuntime.sha256Hex(MediaDevVideoRuntime.jsonBytes(document));
            if (!digest.equals(record.get("reportSha256")) || !digest.equals(report.metadata().get("reportSha256"))) {
                throw new IllegalStateException("registered quality report digest does not match its artifact");
            }
            if (!JSON.readTree(JSON.writeValueAsBytes(record.get("resourceConsumption")))
                    .equals(JSON.readTree(JSON.writeValueAsBytes(report.metadata().get("resourceConsumption"))))) {
                throw new IllegalStateException("registered quality resource consumption does not match its artifact");
            }
            run.requireTime();
            return document;
        } catch (MediaOperationDeadline.DeadlineExceededException expired) {
            throw expired;
        } catch (IOException | RuntimeException failure) {
            if (run.deadlineReached()) throw new MediaOperationDeadline.DeadlineExceededException();
            throw MediaDevRequestLedger.outputUnavailable(LANE);
        }
    }

    private static Map<String, Object> lineageOf(MediaArtifact artifact) {
        Map<String, Object> lineage = new LinkedHashMap<>(artifact.metadata());
        lineage.remove("purpose");
        return lineage;
    }

    Optional<LineageView> lineage(String tenantId, String principalId, String lineageId) {
        List<Event> events = readEvents(tenantId, principalId, lineageId);
        return events.isEmpty() ? Optional.empty()
                : Optional.of(new LineageView(lineageId, events, HeadState.of(events)));
    }

    Optional<LineageView> lineage(String tenantId, String principalId, String lineageId, Run run) {
        if (run == null) return lineage(tenantId, principalId, lineageId);
        try {
            List<Event> events = readEvents(tenantId, principalId, lineageId, run);
            run.requireTime();
            return events.isEmpty() ? Optional.empty()
                    : Optional.of(new LineageView(lineageId, events, HeadState.of(events)));
        } catch (MediaOperationDeadline.DeadlineExceededException expired) {
            throw searchDeadlineRefused(run);
        }
    }

    /**
     * Returns a non-persistent local choice projection. The explicit user action is bound to exact immutable versions
     * and the selected measured row; current PROCESSING admission belongs to the separately explicit project command.
     */
    Map<String, Object> localSuccessorChoice(String tenantId, String principalId, String reportArtifactId,
                                             String reportArtifactVersionId, String choice) {
        if (!"SELECT_SUCCESSOR".equals(choice) && !"DECLINE_SUCCESSOR".equals(choice)) {
            throw parameter("choice", "choice must be SELECT_SUCCESSOR or DECLINE_SUCCESSOR");
        }
        QualityResult result = reopenReport(tenantId, principalId, reportArtifactId)
                .filter(found -> found.report().versionId().equals(reportArtifactVersionId))
                .orElseThrow(() -> new QualityRefusedException(404, "QUALITY_OUTPUT_NOT_FOUND",
                        "The exact optimization report is not available to this principal"));
        Map<String, Object> source = objectValue(result.document().get("source"), "source");
        String basis = Objects.toString(result.document().get("comparisonBasis"),
                ComparisonBasis.INDEPENDENT_REFERENCE.wire);
        boolean sourceRelative = ComparisonBasis.SOURCE_RELATIVE_ENCODING_FIDELITY.wire.equals(basis);
        Map<String, Object> reference = result.document().get("reference") instanceof Map<?, ?> value
                ? objectValue(value, "reference") : null;
        if (!sourceRelative && reference == null) {
            throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                    "The independent-reference report is missing its exact reference binding");
        }
        boolean selected = "SELECTED".equals(result.document().get("outcome"));
        if ("SELECT_SUCCESSOR".equals(choice) && !selected) {
            throw new QualityRefusedException(409, "QUALITY_CANDIDATE_UNAVAILABLE",
                    "An explicit local successor selection requires a target-eligible measured candidate");
        }
        MediaArtifact reviewCandidate = selected ? result.chosen() : result.declineCandidate();
        if (reviewCandidate == null) {
            throw new QualityRefusedException(409, "QUALITY_CANDIDATE_UNAVAILABLE",
                    "A local choice requires an exact measured candidate version");
        }
        String sourceId = mapText(source, "artifactId");
        String sourceVersion = mapText(source, "artifactVersionId");
        String candidateId = reviewCandidate.artifactId();
        String candidateVersion = reviewCandidate.versionId();
        if (sourceId.equals(candidateId) && sourceVersion.equals(candidateVersion)) {
            throw new QualityRefusedException(409, "QUALITY_CANDIDATE_NOT_DISTINCT",
                    "The measured candidate must be a distinct immutable version");
        }
        MediaArtifact currentSource = video.source(tenantId, principalId, sourceId, sourceVersion);
        MediaArtifact currentReference = reference == null ? null : video.source(tenantId, principalId,
                mapText(reference, "artifactId"), mapText(reference, "artifactVersionId"));
        MediaArtifact currentCandidate = video.source(tenantId, principalId, candidateId, candidateVersion);
        Map<String, Object> reportCandidate = objectValue(result.document().get("candidateArtifactVersionRef"),
                "candidateArtifactVersionRef");
        if (!MediaDevVideoRuntime.sourceRef(currentCandidate).equals(reportCandidate)) {
            throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                    "The report does not bind the exact immutable measured candidate version");
        }
        List<Map<String, Object>> attempts = objectRows(result.document().get("attempts"), "attempts");
        String attemptField = selected ? "chosenAttempt" : "declineCandidateAttempt";
        int chosenAttempt = number(result.document().get(attemptField), attemptField).intValue();
        Map<String, Object> measured = attempts.stream()
                .filter(row -> number(row.get("attempt"), "attempt").intValue() == chosenAttempt)
                .findFirst().orElseThrow(() -> new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                        "The exact measured candidate attempt is missing from the report"));
        if (!"OBSERVED".equals(measured.get("status")) || !"CURRENT".equals(measured.get("currentness"))
                || !selected && (!Boolean.FALSE.equals(measured.get("feasible"))
                        || !"INELIGIBLE_DECLINE_REVIEW_ONLY".equals(result.document().get("candidateDisposition")))) {
            throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                    "A local choice requires current observed evidence, and a decline review candidate must remain ineligible");
        }
        Map<String, Object> originalRef = exactVersionRef(currentSource);
        Map<String, Object> candidateRef = exactVersionRef(currentCandidate);
        Map<String, Object> reportRef = exactVersionRef(result.report());
        String metricName = mapText(measured, "qualityMetric");
        Object candidateValue = measured.get("qualityValue");
        Map<String, Object> clock = objectValue(result.document().get("presentationClock"), "presentationClock");
        Map<String, Object> referenceRef = currentReference == null ? null : exactVersionRef(currentReference);
        Map<String, Object> commonMetric = ordered("metricRef", "media.quality.metric." + metricName + ".luma.v1",
                "metric", metricName, "scope", "LUMA_FRAME_SEQUENCE", "comparability", "SAME_DECLARED_SCOPE",
                "status", "OBSERVED",
                "currentness", "CURRENT", "comparisonBasis", basis,
                "methodRef", "media.dev.quality-measurement.luma.v1",
                "methodVersion", "1", "referenceArtifactVersionRef", referenceRef,
                "objectiveSha256", result.document().get("objectiveSha256"), "presentationClock", clock);
        Map<String, Object> metric = new LinkedHashMap<>(commonMetric);
        metric.put("candidateArtifactVersionRef", candidateRef);
        if (sourceRelative) {
            metric.put("sourceArtifactVersionRef", originalRef);
            metric.put("sourceRelativeFidelity", ordered("rawValue", candidateValue,
                    "status", "OBSERVED", "currentness", "CURRENT"));
            metric.put("referenceImprovement", ordered("status", "UNAVAILABLE",
                    "reason", "NO_INDEPENDENT_REFERENCE_SUPPLIED"));
        } else {
            Map<String, Object> originalMeasurement = objectValue(result.document().get("originalMeasurement"),
                    "originalMeasurement");
            if (!metricName.equals(mapText(originalMeasurement, "metric"))) {
                throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                        "Original and candidate metrics do not share the same declared metric");
            }
            Object originalValue = "ssim".equals(metricName) ? originalMeasurement.get("meanSsimY")
                    : originalMeasurement.get("globalPsnrY");
            metric.put("originalArtifactVersionRef", originalRef);
            metric.put("original", ordered("rawValue", originalValue, "status", "OBSERVED", "currentness", "CURRENT"));
            metric.put("candidate", ordered("rawValue", candidateValue, "status", "OBSERVED", "currentness", "CURRENT"));
        }
        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("schema", "media.dev.quality-successor-choice.local.v1");
        receipt.put("scope", "DEV_ONLY");
        receipt.put("principalId", principalId);
        receipt.put("choice", choice);
        receipt.put("comparisonBasis", basis);
        receipt.put("reportArtifactVersionRef", reportRef);
        receipt.put("originalArtifactVersionRef", originalRef);
        receipt.put("referenceArtifactVersionRef", referenceRef);
        receipt.put("candidateArtifactVersionRef", candidateRef);
        receipt.put("selectedArtifactVersionRef", "SELECT_SUCCESSOR".equals(choice) ? candidateRef : null);
        receipt.put("declinedCandidateArtifactVersionRef", "DECLINE_SUCCESSOR".equals(choice) ? candidateRef : null);
        receipt.put("metricRefs", List.of(commonMetric.get("metricRef")));
        receipt.put("metricResults", List.of(metric));
        receipt.put("objectiveSha256", result.document().get("objectiveSha256"));
        receipt.put("effect", "LOCAL_ONLY_NO_PROJECT_OR_VERSIONED_OBJECT_MUTATION");
        receipt.put("receiptDigest", MediaDevProjectRenderRuntime.sha256Hex(MediaDevVideoRuntime.jsonBytes(receipt)));
        return java.util.Collections.unmodifiableMap(receipt);
    }

    ProjectApplyInputs bindProjectApplyChoice(String tenantId, String principalId, Map<String, Object> supplied) {
        if (supplied == null || !"SELECT_SUCCESSOR".equals(supplied.get("choice"))) {
            throw new QualityRefusedException(409, "QUALITY_SUCCESSOR_NOT_SELECTED",
                    "Project apply requires the explicit local SELECT_SUCCESSOR choice");
        }
        Map<String, Object> reportRef = objectValue(supplied.get("reportArtifactVersionRef"), "reportArtifactVersionRef");
        String reportId = mapText(reportRef, "artifactId");
        String reportVersion = mapText(reportRef, "artifactVersionId");
        Map<String, Object> recomputed = localSuccessorChoice(tenantId, principalId, reportId, reportVersion,
                "SELECT_SUCCESSOR");
        if (!recomputed.equals(supplied)) {
            throw new QualityRefusedException(409, "QUALITY_CHOICE_RECEIPT_MISMATCH",
                    "The supplied local choice does not match the exact current report and metric row");
        }
        if (!"LOCAL_ONLY_NO_PROJECT_OR_VERSIONED_OBJECT_MUTATION".equals(supplied.get("effect"))) {
            throw new QualityRefusedException(409, "QUALITY_CHOICE_RECEIPT_MISMATCH",
                    "The local choice receipt has an unsupported effect");
        }
        Map<String, Object> originalRef = objectValue(supplied.get("originalArtifactVersionRef"), "originalArtifactVersionRef");
        Map<String, Object> candidateRef = objectValue(supplied.get("candidateArtifactVersionRef"), "candidateArtifactVersionRef");
        if (!Objects.equals(supplied.get("receiptDigest"), recomputed.get("receiptDigest"))) {
            throw new QualityRefusedException(409, "QUALITY_CHOICE_RECEIPT_MISMATCH",
                    "The local choice digest does not bind the exact report and candidate");
        }
        MediaArtifact report = video.source(tenantId, principalId, reportId, reportVersion);
        MediaArtifact original = video.source(tenantId, principalId, mapText(originalRef, "artifactId"),
                mapText(originalRef, "artifactVersionId"));
        MediaArtifact candidate = video.source(tenantId, principalId, mapText(candidateRef, "artifactId"),
                mapText(candidateRef, "artifactVersionId"));
        return new ProjectApplyInputs(report, original, candidate, recomputed);
    }

    ProjectApplyInputs validateProjectApplyChoice(String tenantId, String principalId, Map<String, Object> supplied) {
        ProjectApplyInputs inputs = bindProjectApplyChoice(tenantId, principalId, supplied);
        // Local choices are projections, never authorization. Refresh original and candidate rights immediately
        // before the separately explicit project-owner CAS.
        video.admit(tenantId, inputs.original());
        video.admit(tenantId, inputs.candidate());
        return inputs;
    }

    ProjectApplyInputs validateProjectUndoChoice(String tenantId, String principalId, Map<String, Object> supplied) {
        ProjectApplyInputs inputs = bindProjectApplyChoice(tenantId, principalId, supplied);
        // Undo removes the candidate; a later candidate-rights revocation must not trap the project in that choice.
        video.admit(tenantId, inputs.original());
        return inputs;
    }

    private static Map<String, Object> exactVersionRef(MediaArtifact artifact) {
        return ordered("artifactId", artifact.artifactId(), "artifactVersionId", artifact.versionId(),
                "sha256", artifact.sha256());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> objectValue(Object value, String field) {
        if (!(value instanceof Map<?, ?> map)) throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                "The exact report field " + field + " is unavailable");
        return (Map<String, Object>) map;
    }

    private static String mapText(Map<String, Object> value, String field) {
        if (!(value.get(field) instanceof String text) || text.isBlank()) {
            throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID", "The exact report field " + field + " is invalid");
        }
        return text;
    }

    private static Number number(Object value, String field) {
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())) {
            throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID", "The exact report field " + field + " is invalid");
        }
        return number;
    }

    private static List<Map<String, Object>> objectRows(Object value, String field) {
        if (!(value instanceof List<?> list)) throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                "The exact report field " + field + " is invalid");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object entry : list) rows.add(objectValue(entry, field));
        return List.copyOf(rows);
    }

    private List<Event> readEvents(String tenantId, String principalId, String lineageId) {
        try {
            return heads.events(tenantId, principalId, lineageId);
        } catch (IllegalStateException failure) {
            throw new QualityRefusedException(503, "HEAD_LEDGER_UNAVAILABLE",
                    "the head ledger could not be read; nothing was changed");
        }
    }

    private List<Event> readEvents(String tenantId, String principalId, String lineageId,
                                   MediaOperationDeadline deadline) {
        deadline.requireRemainingNanos();
        try {
            return heads.events(tenantId, principalId, lineageId, deadline);
        } catch (MediaOperationDeadline.DeadlineExceededException expired) {
            throw expired;
        } catch (IllegalStateException failure) {
            throw new QualityRefusedException(503, "HEAD_LEDGER_UNAVAILABLE",
                    "the head ledger could not be read; nothing was changed");
        }
    }

    // ------------------------------------------------------------------ cancellation

    /** True when the search for this requestId was running (or already cancelled) in this process. */
    boolean cancel(String tenantId, String principalId, String requestId) {
        Run run = inflight.get(runKey(tenantId, principalId, requestId));
        if (run == null) return false;
        if (!run.cancel()) {
            throw new QualityRefusedException(409, "OPTIMIZATION_PAST_CANCELLATION_POINT",
                    "the search finished and registration has begun; it can no longer be cancelled "
                            + "(use undo to move the head back)");
        }
        return true;
    }

    private static String runKey(String tenantId, String principalId, String requestId) {
        return tenantId + "\u0000" + principalId + "\u0000" + requestId;
    }

    // ------------------------------------------------------------------ optimize

    QualityResult optimize(String tenantId, String principalId, OptimizeRequest request) {
        throw new MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException(
                "quality optimization requires a server-resolved producer and output registration context");
    }

    QualityResult optimize(MediaDevProjectRenderRuntime.RegistrationContext context,
                           String tenantId, String principalId, OptimizeRequest request) {
        return optimize(context, tenantId, principalId, request, MAX_SEARCH_DURATION);
    }

    QualityResult optimize(MediaDevProjectRenderRuntime.RegistrationContext context,
                           String tenantId, String principalId, OptimizeRequest request, Duration maxDuration) {
        Objects.requireNonNull(request, "request");
        Run run = beginRun(tenantId, principalId, request.requestId(), maxDuration);
        try {
            return optimize(context, tenantId, principalId, request, run);
        } finally {
            finishRun(tenantId, principalId, request.requestId(), run);
        }
    }

    Run beginRun(String tenantId, String principalId, String requestId, Duration maxDuration) {
        Objects.requireNonNull(maxDuration, "maxDuration");
        if (maxDuration.isZero() || maxDuration.isNegative() || maxDuration.compareTo(MAX_SEARCH_DURATION) > 0) {
            throw new IllegalArgumentException("the quality optimization budget must be positive and at most 300 seconds");
        }
        // Start the budget before any source metadata read or rights/admission lookup. Authentication and
        // request parsing and the child process's outer auth filter stay outside this operation budget.
        Run run = new Run(maxDuration);
        if (!activeSearch.compareAndSet(null, run)) {
            throw new QualityRefusedException(409, "QUALITY_OPTIMIZATION_IN_PROGRESS",
                    "this runtime already has its single bounded optimizer slot in use; retry after it finishes",
                    Map.of("maxConcurrentSearches", MAX_CONCURRENT_SEARCHES));
        }
        String key = runKey(tenantId, principalId, requestId);
        if (inflight.putIfAbsent(key, run) != null) {
            activeSearch.compareAndSet(run, null);
            throw new QualityRefusedException(409, "REQUEST_IN_PROGRESS",
                    "the same requestId is already searching in this process; retry the same requestId");
        }
        return run;
    }

    void finishRun(String tenantId, String principalId, String requestId, Run run) {
        inflight.remove(runKey(tenantId, principalId, requestId), run);
        activeSearch.compareAndSet(run, null);
    }

    QualityResult optimize(MediaDevProjectRenderRuntime.RegistrationContext context,
                           String tenantId, String principalId, OptimizeRequest request, Run run) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(run, "run");
        requireContext(context, tenantId, principalId, request.requestId());
        try {
            run.requireTime();
            context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE, run);
            run.requireTime();
            return runtime.devAdmission().run(MediaDevRenderAdmission.LANE_CREATIVE, "quality_optimize", tenantId,
                    () -> execute(context, tenantId, principalId, request, run));
        } catch (MediaOperationDeadline.DeadlineExceededException expired) {
            throw searchDeadlineRefused(run);
        } catch (RuntimeException failure) {
            if (run.deadlineReached()) throw searchDeadlineRefused(run);
            throw failure;
        }
    }

    private QualityResult execute(MediaDevProjectRenderRuntime.RegistrationContext context,
                                  String tenantId, String principalId, OptimizeRequest request, Run run) {
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE, run);
        run.requireTime();
        MediaArtifact source = video.source(tenantId, principalId, request.artifactId(), request.artifactVersionId(), run);
        Resolution resolution = video.admit(tenantId, source, RIGHTS_PURPOSE, run);
        Map<String, Object> inputRightsProvenance = inputRightsProvenance(tenantId, source, resolution,
                null, null, run);
        revalidateSourceRightsLineage(tenantId, source, resolution, inputRightsProvenance, run);
        run.requireTime();
        MediaDevVideoRuntime.requireVideo(source);
        if (source.sizeBytes() > MediaDevVideoRuntime.MAX_SOURCE_BYTES) {
            throw new QualityRefusedException(422, "VIDEO_LIMIT_EXCEEDED", "the source exceeds the byte ceiling");
        }
        MediaArtifact reference = null;
        Resolution referenceResolution = null;
        if (request.comparisonBasis() == ComparisonBasis.INDEPENDENT_REFERENCE) {
            reference = video.source(tenantId, principalId, request.reference().artifactId(),
                    request.reference().artifactVersionId(), run);
            referenceResolution = video.admit(tenantId, reference, RIGHTS_PURPOSE, run);
            inputRightsProvenance = inputRightsProvenance(tenantId, source, resolution,
                    reference, referenceResolution, run);
            run.requireTime();
            MediaDevVideoRuntime.requireVideo(reference);
            if (reference.sizeBytes() > MediaDevVideoRuntime.MAX_SOURCE_BYTES) {
                throw new QualityRefusedException(422, "VIDEO_LIMIT_EXCEEDED",
                        "the quality reference exceeds the byte ceiling");
            }
        }
        Target target = request.target();
        Map<String, Object> objective = objective(request, source, reference);
        String objectiveDigest = MediaDevProjectRenderRuntime.sha256Hex(jsonBytes(objective, run));
        String fingerprint;
        if (reference != null) {
            // Keep the established reference-mode request identity so an exact pre-v3 request still replays.
            Map<String, Object> legacyObjective = legacyReferenceObjective(request, source, reference);
            String legacyObjectiveDigest = MediaDevProjectRenderRuntime.sha256Hex(
                    jsonBytes(legacyObjective, run));
            fingerprint = MediaDevRequestLedger.fingerprint("media.dev.quality.optimize.v2", request.lineageId(),
                    source.artifactId(), source.versionId(), source.sha256(), reference.artifactId(),
                    reference.versionId(), reference.sha256(), request.reference().provenanceRef(),
                    legacyObjectiveDigest, target.goal(), target.metric(),
                    target.goal() == MediaDevQualitySearch.Goal.MIN_BYTES_AT_QUALITY
                            ? target.minQuality() : target.maxBytes(),
                    request.crfMin(), request.crfMax(), request.maxAttempts());
        } else {
            fingerprint = MediaDevRequestLedger.fingerprint("media.dev.quality.optimize.v3",
                    request.comparisonBasis().wire, request.lineageId(), source.artifactId(), source.versionId(),
                    source.sha256(), "NO_INDEPENDENT_REFERENCE", objectiveDigest, target.goal(), target.metric(),
                    target.goal() == MediaDevQualitySearch.Goal.MIN_BYTES_AT_QUALITY
                            ? target.minQuality() : target.maxBytes(),
                    request.crfMin(), request.crfMax(), request.maxAttempts());
        }
        MediaArtifact resolvedReference = reference;
        Resolution resolvedReferenceResolution = referenceResolution;
        Map<String, Object> resolvedInputRightsProvenance = inputRightsProvenance;
        run.requireTime();
        return ledger.run(tenantId, principalId, LANE, request.requestId(), fingerprint,
                    outputs -> replay(context, tenantId, principalId, request, outputs, resolution,
                            resolvedReferenceResolution, resolvedInputRightsProvenance, run),
                    () -> produce(context, tenantId, principalId, request, source, resolvedReference,
                            resolution, resolvedReferenceResolution, resolvedInputRightsProvenance, run),
                    result -> {
                        List<OutputRef> refs = new ArrayList<>();
                        refs.add(new OutputRef("result", result.report().artifactId(), result.report().versionId()));
                        if (result.chosen() != null) {
                            refs.add(new OutputRef("chosen", result.chosen().artifactId(), result.chosen().versionId()));
                        } else if (result.declineCandidate() != null) {
                            refs.add(new OutputRef("declineCandidate", result.declineCandidate().artifactId(),
                                    result.declineCandidate().versionId()));
                        }
                        return refs;
                    },
                    MediaDevVideoRuntime.VideoRequestReusedException::new, run);
    }

    /** Revalidate this exact source admission, including recursive derived ancestry, before staging or encoding. */
    private void revalidateSourceRightsLineage(String tenantId, MediaArtifact source,
            Resolution sourceResolution, Map<String, Object> inputRights, Run run) {
        revalidateRightsLineage(tenantId, source, sourceResolution, inputRights, "source", run);
    }

    /** Revalidate a previously admitted input so revocation during work is reported as a currentness conflict. */
    private void revalidateRightsLineage(String tenantId, MediaArtifact source,
            Resolution sourceResolution, Map<String, Object> inputRights, String inputName, Run run) {
        MediaRightsConsentAuthority authority = rightsAuthority();
        boolean hasVerifiedLicenseEvidence = inputHasVerifiedLicenseEvidence(inputRights, inputName);
        boolean usesMediaRightsAuthority = inputUsesMediaRightsAuthority(inputRights, inputName);
        if (authority == null) {
            if (hasVerifiedLicenseEvidence || usesMediaRightsAuthority) throw new QualityRefusedException(503,
                    "DERIVED_SOURCE_RIGHTS_AUTHORITY_UNAVAILABLE",
                    "the exact source license ancestry cannot be checked before video optimization");
            return;
        }
        if (!authority.resolverId().equals(sourceResolution.resolverId())) {
            if (hasVerifiedLicenseEvidence || usesMediaRightsAuthority) throw new QualityRefusedException(503,
                    "DERIVED_SOURCE_RIGHTS_AUTHORITY_UNAVAILABLE",
                    "the exact source license ancestry does not match the selected rights authority");
            return;
        }

        run.requireHardDeadline();
        Resolution current = authority.resolve(new com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest(
                tenantId, source.artifactId(), source.versionId(), source.sha256(), Scope.PROCESSING, RIGHTS_PURPOSE), run);
        if (!current.admitted() || !current.equals(sourceResolution)) {
            throw new QualityRefusedException(409, "RIGHTS_DECISION_CHANGED",
                    "the exact source PROCESSING admission changed before optimization began");
        }

        for (String id : sourceResolution.attestationIds().stream().sorted().toList()) {
            run.requireHardDeadline();
            var row = authority.find(tenantId, id, run).orElseThrow(() ->
                    new QualityRefusedException(503, "DERIVED_SOURCE_RIGHTS_AUTHORITY_UNAVAILABLE",
                            "an exact source rights record could not be read before optimization"));
            var attestation = row.attestation();
            if (!attestation.tenantId().equals(tenantId) || !attestation.artifactId().equals(source.artifactId())
                    || !attestation.artifactVersion().equals(source.versionId())
                    || !attestation.contentSha256().equals(source.sha256())
                    || row.revocation() != null || !row.admits(Scope.PROCESSING, Instant.now())) {
                throw new QualityRefusedException(409, "RIGHTS_DECISION_CHANGED",
                        "an exact source rights record is no longer current");
            }
            if (attestation.origin() == AttestationOrigin.VERIFIED_LICENSE) {
                VerifiedLicenseProvenance license = attestation.verifiedLicenseProvenance();
                if (license == null || !license.preparedArtifactSha256().equals(source.sha256())
                        || !license.allowedProcessingPurposes().contains(RIGHTS_PURPOSE)) {
                    throw new QualityRefusedException(409, "RIGHTS_DECISION_CHANGED",
                            "the exact source license no longer permits this processing purpose");
                }
            } else if (attestation.origin() == AttestationOrigin.DERIVED_LICENSE) {
                DerivedLicenseProvenance derived = attestation.derivedLicenseProvenance();
                if (derived == null || !derived.outputSha256().equals(source.sha256())
                        || !derived.allowedProcessingPurposes().contains(RIGHTS_PURPOSE)) {
                    throw new QualityRefusedException(409, "RIGHTS_DECISION_CHANGED",
                            "the exact source derived-license ancestry no longer permits this processing purpose");
                }
            }
        }
        run.requireHardDeadline();
    }

    private static boolean inputHasVerifiedLicenseEvidence(Map<String, Object> inputRights, String inputName) {
        Object input = inputRights.get(inputName);
        if (!(input instanceof Map<?, ?> inputMap)) return false;
        Object provenance = inputMap.get("verifiedLicenseProvenance");
        return provenance instanceof List<?> evidence && !evidence.isEmpty();
    }

    private static boolean inputUsesMediaRightsAuthority(Map<String, Object> inputRights, String inputName) {
        Object input = inputRights.get(inputName);
        if (!(input instanceof Map<?, ?> inputMap)
                || !MediaRightsConsentAuthority.RESOLVER_ID.equals(inputMap.get("resolverId"))) return false;
        Object ids = inputMap.get("admittingAttestationIds");
        return ids instanceof List<?> values && !values.isEmpty();
    }

    private MediaRightsConsentAuthority rightsAuthority() {
        return derivedRightsRegistrar == null
                ? runtime.rightsConsentAdministration().orElse(null)
                : derivedRightsRegistrar.authority();
    }

    private QualityResult replay(MediaDevProjectRenderRuntime.RegistrationContext context,
                                 String tenantId, String principalId, OptimizeRequest request, List<OutputRef> outputs,
                                 Resolution resolution, Resolution referenceResolution,
                                 Map<String, Object> inputRightsProvenance, Run run) {
        run.requireTime();
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE, run);
        if (outputs.isEmpty() || outputs.size() > 2 || !"result".equals(outputs.getFirst().role())) {
            throw MediaDevRequestLedger.outputUnavailable(LANE);
        }
        OutputRef reportRef = outputs.getFirst();
        QualityResult found = reopenReport(tenantId, principalId, reportRef, run)
                .filter(r -> MediaDevRequestLedger.matchesOutput(r.report(), reportRef)
                        && request.requestId().equals(r.reportLineage().get("requestId"))
                        && request.artifactId().equals(mapString(r.document().get("source"), "artifactId"))
                        && request.artifactVersionId().equals(mapString(r.document().get("source"), "artifactVersionId"))
                        && (r.document().get("comparisonBasis") == null
                                ? request.comparisonBasis() == ComparisonBasis.INDEPENDENT_REFERENCE
                                : request.comparisonBasis().wire.equals(r.document().get("comparisonBasis")))
                        && (request.reference() == null
                                ? r.document().get("reference") == null
                                : request.reference().artifactId().equals(mapString(r.document().get("reference"), "artifactId"))
                                        && request.reference().artifactVersionId().equals(
                                                mapString(r.document().get("reference"), "artifactVersionId")))
                        && (!r.document().containsKey("inputRightsProvenance")
                                || inputRightsProvenance.equals(r.document().get("inputRightsProvenance")))
                        && video.outputInWorkspace(context, r.report(), run))
                .orElseThrow(() -> MediaDevRequestLedger.outputUnavailable(LANE));
        if (outputs.size() == 2) {
            OutputRef candidateRef = outputs.get(1);
            if ("chosen".equals(candidateRef.role())) {
                if (!MediaDevRequestLedger.matchesOutput(found.chosen(), candidateRef)
                        || !video.outputInWorkspace(context, found.chosen(), run)) {
                    throw MediaDevRequestLedger.outputUnavailable(LANE);
                }
            } else if ("declineCandidate".equals(candidateRef.role())) {
                if (!MediaDevRequestLedger.matchesOutput(found.declineCandidate(), candidateRef)
                        || !video.outputInWorkspace(context, found.declineCandidate(), run)) {
                    throw MediaDevRequestLedger.outputUnavailable(LANE);
                }
            } else {
                throw MediaDevRequestLedger.outputUnavailable(LANE);
            }
        } else if (found.reportLineage().containsKey("chosenOutput")
                || found.reportLineage().containsKey("declineCandidateOutput")) {
            throw MediaDevRequestLedger.outputUnavailable(LANE);
        }
        Event applied = null;
        if (found.chosen() != null) {
            applied = readEvents(tenantId, principalId, request.lineageId(), run).stream()
                    .filter(e -> e.kind() == Kind.APPLY && e.requestId().equals(request.requestId())).findFirst()
                    .orElse(null);
        }
        return new QualityResult(found.report(), found.reportLineage(), found.document(), found.chosen(),
                found.chosenLineage(), found.declineCandidate(), found.declineCandidateLineage(), applied, true,
                resolution, referenceResolution, run);
    }

    private static String mapString(Object raw, String field) {
        if (!(raw instanceof Map<?, ?> map) || !(map.get(field) instanceof String value)) return "";
        return value;
    }

    /** One finished attempt held on disk until the search ends. */
    private record Attempt(int index, int crf, long bytes, String sha256, Path file, long encodeElapsedMillis,
                           int comparedFrames, Map<String, Object> view, MediaDevQualitySearch.Candidate candidate,
                           MediaDevVideoRuntime.Probe probe) { }

    private QualityResult produce(MediaDevProjectRenderRuntime.RegistrationContext context,
                                  String tenantId, String principalId, OptimizeRequest request, MediaArtifact source,
                                  MediaArtifact reference, Resolution resolution,
                                  Resolution referenceResolution, Map<String, Object> inputRightsProvenance,
                                  Run run) {
        Path dir = null;
        QualityResult result;
        try {
            run.requireTime();
            Optional<QualityResult> recovered = recoverCommittedHeadApply(context, tenantId, principalId,
                    request, source, reference, resolution, referenceResolution, inputRightsProvenance, run);
            if (recovered.isPresent()) {
                result = recovered.orElseThrow();
            } else {
                dir = MediaDevVideoRuntime.privateTempDirectory(run);
                run.requireTime();
                result = search(context, tenantId, principalId, request, source, reference, resolution,
                        referenceResolution, inputRightsProvenance, run, dir);
            }
        } catch (MediaDevVideoRuntime.VideoOutcomeUnknownException unknown) {
            if (run.cancelled()) throw new QualityCancelledException();
            if (run.deadlineStopping() || run.deadlineReached()) throw searchDeadlineRefused(run);
            throw unknown;
        } catch (IOException failure) {
            throw new MediaDevVideoRuntime.VideoRefusedException(503, "VIDEO_TOOLS_UNAVAILABLE",
                    "the video tools could not be run; nothing was registered");
        } catch (RuntimeException failure) {
            if (run.durableFinalizationStarted() && run.deadlineReached()) throw searchDeadlineRefused(run);
            throw failure;
        } finally {
            if (dir != null) MediaDevVideoRuntime.deleteTree(dir, run);
        }
        // Includes the final private-workspace cleanup in the request budget; after a published result this late
        // fence returns UNKNOWN so the same request can replay the exact durable outputs.
        run.requireTime();
        return result;
    }

    /**
     * A head APPLY can commit just before request-ledger completion times out. On takeover, recover that exact
     * request from the append-only head event before applying the source-as-current-head precheck or starting any
     * new search. If its registered artifacts cannot be reconciled, leave the request-ledger claim IN_PROGRESS.
     */
    private Optional<QualityResult> recoverCommittedHeadApply(
            MediaDevProjectRenderRuntime.RegistrationContext context, String tenantId, String principalId,
            OptimizeRequest request, MediaArtifact source, MediaArtifact reference,
            Resolution resolution, Resolution referenceResolution,
            Map<String, Object> inputRightsProvenance, Run run) {
        List<Event> events = readEvents(tenantId, principalId, request.lineageId(), run);
        Event prior = events.stream().filter(event -> event.requestId().equals(request.requestId()))
                .findFirst().orElse(null);
        if (prior == null) return Optional.empty();
        if (prior.kind() != Kind.APPLY || prior.reportArtifactId() == null) {
            throw new MediaDevVideoRuntime.VideoRequestReusedException();
        }
        // The immutable head event proves that the prior attempt crossed the durable side-effect boundary.
        // Any later deadline or unreadable output must therefore remain UNKNOWN, never "not registered".
        run.markRecoveredHeadApply();
        try {
            MediaArtifact report = runtime.artifact(tenantId, principalId, prior.reportArtifactId(), run)
                    .orElseThrow(() -> new MediaDevRequestLedger.OutcomeUnknownException(
                            "the committed quality APPLY has no readable report artifact"));
            String expectedObjectiveSha256 = MediaDevProjectRenderRuntime.sha256Hex(
                    jsonBytes(objective(request, source, reference), run));
            if (!expectedObjectiveSha256.equals(report.metadata().get("objectiveSha256"))) {
                throw new MediaDevRequestLedger.OutcomeUnknownException(
                        "the committed quality APPLY report does not bind the exact retried objective");
            }
            List<OutputRef> outputs = List.of(new OutputRef("result", report.artifactId(), report.versionId()),
                    new OutputRef("chosen", prior.artifactId(), prior.artifactVersionId()));
            QualityResult replayed = replay(context, tenantId, principalId, request, outputs, resolution, referenceResolution,
                    inputRightsProvenance, run);
            if (replayed.applied() == null || !replayed.applied().requestId().equals(request.requestId())) {
                throw new MediaDevRequestLedger.OutcomeUnknownException(
                        "the committed quality APPLY did not reconcile to its exact report and candidate");
            }
            return Optional.of(replayed);
        } catch (MediaOperationDeadline.DeadlineExceededException expired) {
            throw expired;
        } catch (MediaDevRequestLedger.OutcomeUnknownException unknown) {
            throw unknown;
        } catch (RuntimeException unavailable) {
            throw new MediaDevRequestLedger.OutcomeUnknownException(
                    "the committed quality APPLY outputs could not be reconciled within the bounded read path");
        }
    }

    private QualityResult search(MediaDevProjectRenderRuntime.RegistrationContext context,
                                 String tenantId, String principalId, OptimizeRequest request, MediaArtifact source,
                                 MediaArtifact referenceSource, Resolution resolution,
                                 Resolution referenceResolution,
                                 Map<String, Object> inputRightsProvenance, Run run, Path dir) throws IOException {
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE, run);
        run.requireTime();
        headPrecheck(tenantId, principalId, request, source, run);
        run.requireTime();
        Path in = dir.resolve("source.bin");
        Path referenceFile = dir.resolve("reference.bin");
        video.stage(tenantId, principalId, source, in, run);
        run.requireTime();
        MediaDevVideoRuntime.Probe before = video.probe(in, dir, MediaDevVideoRuntime.MAX_COMPARE_PIXELS,
                MediaDevVideoRuntime.MAX_COMPARE_FRAMES, run.token, run::remainingProcessTimeout);
        run.requireTime();
        MediaDevVideoRuntime.Decoded sourceDecoded = video.decodeLuma(in, before, dir, "original", run.token,
                run::remainingProcessTimeout);
        run.requireTime();
        MediaDevVideoRuntime.Probe independent = null;
        MediaDevVideoRuntime.Decoded reference = null;
        Measured originalMeasurement = null;
        if (referenceSource != null) {
            video.stage(tenantId, principalId, referenceSource, referenceFile, run);
            run.requireTime();
            independent = video.probe(referenceFile, dir, MediaDevVideoRuntime.MAX_COMPARE_PIXELS,
                    MediaDevVideoRuntime.MAX_COMPARE_FRAMES, run.token, run::remainingProcessTimeout);
            run.requireTime();
            requireSameTimeline(independent, before);
            requireLosslessReference(independent);
            reference = video.decodeLuma(referenceFile, independent, dir, "reference", run.token,
                    run::remainingProcessTimeout);
            run.requireTime();
            originalMeasurement = measure(independent, reference, sourceDecoded, run);
            // Reference mode uses the independently decoded reference for every candidate comparison from here on.
            // Release the source decode now; source-relative mode retains it as its comparator.
            Files.deleteIfExists(sourceDecoded.raw());
        }
        MediaDevVideoRuntime.Decoded comparator = reference == null ? sourceDecoded : reference;
        Target target = request.target();
        String comment = containerComment(tenantId, principalId, request.requestId());
        MediaDevQualitySearch ladder = new MediaDevQualitySearch(target.goal(), request.crfMin(), request.crfMax(),
                request.maxAttempts());
        List<Attempt> attempts = new ArrayList<>();
        long candidateStorageBytes = 0;
        while (!ladder.done()) {
            run.requireTime();
            long candidateStorageRemaining = MAX_CANDIDATE_STORAGE_BYTES - candidateStorageBytes;
            if (candidateStorageRemaining <= 0) {
                throw new QualityRefusedException(422, "VIDEO_CANDIDATE_STORAGE_BUDGET_EXCEEDED",
                        "the bounded quality search exhausted its total candidate storage budget; nothing was registered",
                        Map.of("maxCandidateStorageBytes", MAX_CANDIDATE_STORAGE_BYTES,
                                "candidateStorageBytes", candidateStorageBytes));
            }
            int crf = ladder.next();
            Attempt attempt = attempt(source, before, comparator, in, dir, request, crf, attempts.size() + 1,
                    run, comment, candidateStorageRemaining);
            attempts.add(attempt);
            candidateStorageBytes = Math.addExact(candidateStorageBytes, attempt.bytes());
            ladder.record(crf, attempt.candidate().feasible());
        }
        run.requireTime();
        Optional<MediaDevQualitySearch.Candidate> best = MediaDevQualitySearch.choose(target.goal(),
                attempts.stream().map(Attempt::candidate).toList());
        Attempt chosen = best.map(c -> attempts.get(c.index() - 1)).orElse(null);
        Attempt declineCandidate = chosen == null
                && request.comparisonBasis() == ComparisonBasis.INDEPENDENT_REFERENCE
                ? MediaDevQualitySearch.bestObservedForDecline(attempts.stream()
                        .map(Attempt::candidate).toList()).map(c -> attempts.get(c.index() - 1)).orElse(null)
                : null;
        Attempt comparisonCandidate = chosen == null ? declineCandidate : chosen;
        Map<String, Object> audio = null;
        if (chosen != null) audio = verifyAudio(in, chosen, before, dir, run);
        run.requireTime();
        Map<String, Object> document = document(source, referenceSource, before,
                independent == null ? before : independent, originalMeasurement,
                request, attempts, chosen, declineCandidate, comparisonCandidate, ladder.stopReason(), audio, run);
        run.requireTime();
        MediaArtifact current = video.source(tenantId, principalId, source.artifactId(), source.versionId(), run);
        if (!source.sha256().equals(current.sha256())) {
            throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
        }
        revalidateRightsLineage(tenantId, current, resolution, inputRightsProvenance, "source", run);
        Resolution currentResolution = video.admit(tenantId, current, RIGHTS_PURPOSE, run);
        MediaArtifact currentReference = null;
        Resolution currentReferenceResolution = null;
        if (referenceSource != null) {
            currentReference = video.source(tenantId, principalId, referenceSource.artifactId(),
                    referenceSource.versionId(), run);
            if (!referenceSource.sha256().equals(currentReference.sha256())) {
                throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
            }
            revalidateRightsLineage(tenantId, currentReference, referenceResolution,
                    inputRightsProvenance, "reference", run);
            currentReferenceResolution = video.admit(tenantId, currentReference, RIGHTS_PURPOSE, run);
        }
        run.requireTime();
        Map<String, Object> currentRightsProvenance = inputRightsProvenance(tenantId, current,
                currentResolution, currentReference, currentReferenceResolution, run);
        run.requireTime();
        Map<String, Object> resourceConsumption = aggregateResourceConsumption(attempts, run.elapsedMillis());
        document.put("resourceConsumption", resourceConsumption);
        if (!run.commit()) throw new QualityCancelledException();
        document.put("inputRightsProvenance", currentRightsProvenance);
        document.put("sourceProcessingAdmission", admissionView(currentResolution));
        document.put("referenceProcessingAdmission", currentReferenceResolution == null
                ? ordered("scope", "PROCESSING", "status", "NOT_REQUESTED",
                        "reason", "NO_INDEPENDENT_REFERENCE_SUPPLIED")
                : admissionView(currentReferenceResolution));
        document.put("candidateProcessingAdmission", ordered("scope", "PROCESSING", "status", "NOT_ADMITTED",
                "reason", "DERIVED_CANDIDATE_HAS_NO_INHERITED_RIGHTS"));
        return register(context, tenantId, principalId, request, current, currentReference, currentResolution,
                currentReferenceResolution, chosen, declineCandidate, document, resourceConsumption, run);
    }

    /** The lineage head (when the lineage exists) must be the named source; checked before any process runs. */
    private void headPrecheck(String tenantId, String principalId, OptimizeRequest request, MediaArtifact source,
                              MediaOperationDeadline deadline) {
        List<Event> log = readEvents(tenantId, principalId, request.lineageId(), deadline);
        if (log.isEmpty()) return;
        Event head = HeadState.of(log).head().orElseThrow();
        if (!head.artifactVersionId().equals(source.versionId())) throw headMoved(head);
    }

    private static QualityRefusedException headMoved(Event head) {
        return new QualityRefusedException(409, "LINEAGE_HEAD_MOVED",
                "the lineage head is not the named source version; optimize the current head or undo",
                Map.of("head", eventView(head)));
    }

    // ------------------------------------------------------------------ one attempt

    private Attempt attempt(MediaArtifact source, MediaDevVideoRuntime.Probe before,
                            MediaDevVideoRuntime.Decoded reference, Path in, Path dir, OptimizeRequest request, int crf,
                            int index, Run run, String comment, long candidateStorageRemaining) throws IOException {
        run.requireTime();
        Path out = dir.resolve("attempt-" + index + ".mp4");
        List<String> command = new ArrayList<>(List.of(video.ffmpegPath().toString(), "-nostdin", "-hide_banner", "-v",
                "error", "-xerror", "-i", in.toString(), "-map", "0:v:0", "-map", "0:a?", "-sn", "-dn",
                "-c:v", "libx264", "-preset", "medium", "-crf", Integer.toString(crf), "-pix_fmt", "yuv420p",
                "-threads", "1", "-fps_mode", "passthrough", "-fflags", "+bitexact", "-flags:v", "+bitexact",
                "-map_metadata", "-1", "-metadata", "comment=" + comment, "-c:a", "copy"));
        if (before.timeBaseNum == 1) {
            command.addAll(List.of("-video_track_timescale", Long.toString(before.timeBaseDen)));
        }
        command.addAll(List.of("-y", out.toString()));
        long encodeStartedNanos = System.nanoTime();
        BoundedProcessRunner.Result result = video.runProcess(command, dir, run.remainingProcessTimeout(video.encodeTimeout()), 1024, out,
                Math.min(candidateStorageRemaining, MediaDevVideoRuntime.MAX_OUTPUT_BYTES), "encode", run.token);
        long encodeElapsedMillis = Math.max(0L, java.util.concurrent.TimeUnit.NANOSECONDS
                .toMillis(System.nanoTime() - encodeStartedNanos));
        if (result.end() == BoundedProcessRunner.End.WATCHED_FILE_TOO_LARGE) {
            throw new QualityRefusedException(422, "VIDEO_CANDIDATE_STORAGE_BUDGET_EXCEEDED",
                    "an encoded candidate would exceed the total search storage budget; nothing was registered",
                    Map.of("maxCandidateStorageBytes", MAX_CANDIDATE_STORAGE_BYTES));
        }
        MediaDevVideoRuntime.classify(result, "encode", "VIDEO_ENCODE_FAILED");
        run.requireTime();
        MediaDevVideoRuntime.Probe after = video.probe(out, dir, MediaDevVideoRuntime.MAX_COMPARE_PIXELS,
                MediaDevVideoRuntime.MAX_COMPARE_FRAMES, run.token, run::remainingProcessTimeout);
        run.requireTime();
        requireSameTimeline(before, after);
        MediaDevVideoRuntime.Decoded decoded = video.decodeLuma(out, after, dir, "attempt-" + index, run.token,
                run::remainingProcessTimeout);
        run.requireTime();
        Measured measured = measure(before, reference, decoded, run);
        run.requireTime();
        Files.deleteIfExists(decoded.raw());
        run.requireTime();
        long bytes = Files.size(out);
        run.requireTime();
        String sha = sha256File(out, run);
        run.requireTime();
        String streamSha = videoStreamSha256(out, dir, run);
        Target target = request.target();
        double quality = target.metric() == Metric.SSIM ? measured.meanSsim : measured.globalPsnr;
        boolean feasible;
        String verdict;
        if (target.goal() == MediaDevQualitySearch.Goal.MIN_BYTES_AT_QUALITY) {
            if (quality < target.minQuality()) { feasible = false; verdict = "BELOW_QUALITY_TARGET"; }
            else if (bytes >= source.sizeBytes()) { feasible = false; verdict = "NOT_SMALLER_THAN_SOURCE"; }
            else { feasible = true; verdict = "MEETS_TARGET"; }
        } else if (bytes > target.maxBytes()) {
            feasible = false;
            verdict = "OVER_BYTE_BUDGET";
        } else {
            feasible = true;
            verdict = "MEETS_TARGET";
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("attempt", index);
        view.put("crf", crf);
        view.put("bytes", bytes);
        view.put("sizeRatioVsSource", MediaDevVideoRuntime.round6(bytes / (double) source.sizeBytes()));
        view.put("videoStreamSha256", streamSha);
        view.put("alignedFrames", measured.frames);
        view.put("meanPsnrY", measured.meanPsnr);
        view.put("globalPsnrY", measured.globalPsnr);
        view.put("minPsnrY", measured.minPsnr);
        view.put("meanSsimY", measured.meanSsim);
        view.put("minSsimY", measured.minSsim);
        view.put("identicalFrames", measured.identical);
        view.put("qualityMetric", target.metric().wire);
        view.put("qualityValue", quality);
        view.put("feasible", feasible);
        view.put("verdict", verdict);
        return new Attempt(index, crf, bytes, sha, out, encodeElapsedMillis, measured.frames, view,
                new MediaDevQualitySearch.Candidate(index, crf, bytes, quality, feasible), after);
    }

    /**
     * A fixed-length per-request container comment. The artifact store keys identical bytes to one governed identity
     * (file name, metadata, retention within a minute), so two requests that choose the very same encode would otherwise
     * collide; the comment makes every registered file unique to its request without changing a single video packet.
     */
    static String containerComment(String tenantId, String principalId, String requestId) {
        return "media-dev-quality " + MediaDevProjectRenderRuntime.sha256Hex(
                tenantId + "\u0000" + principalId + "\u0000" + requestId).substring(0, 32);
    }

    /** SHA-256 of the encoded video packets only (container and comment excluded): identical for identical encodes. */
    private String videoStreamSha256(Path file, Path dir, Run run) throws IOException {
        BoundedProcessRunner.Result result = video.runProcess(List.of(video.ffmpegPath().toString(), "-nostdin",
                "-hide_banner", "-v", "error", "-i", file.toString(), "-map", "0:v:0", "-c", "copy", "-f", "hash",
                "-hash", "sha256", "-"), dir, run.remainingProcessTimeout(AUDIO_TIMEOUT), 4096, null, 0,
                "stream hash", run.token);
        MediaDevVideoRuntime.classify(result, "stream hash", "VIDEO_ENCODE_FAILED");
        run.requireTime();
        String text = new String(result.stdout(), StandardCharsets.US_ASCII).trim();
        if (!text.startsWith("SHA256=") || text.length() != 71) {
            throw new MediaDevVideoRuntime.VideoRefusedException(422, "VIDEO_ENCODE_FAILED",
                    "the encoded video packets could not be hashed; nothing was registered");
        }
        return text.substring(7);
    }

    private static void requireSameTimeline(MediaDevVideoRuntime.Probe before, MediaDevVideoRuntime.Probe after) {
        List<VideoTimeline.FrameTime> a = before.timeline.frames();
        List<VideoTimeline.FrameTime> b = after.timeline.frames();
        boolean same = before.width == after.width && before.height == after.height && a.size() == b.size();
        for (int i = 0; same && i < a.size(); i++) {
            same = MediaDevVideoRuntime.instantKey(a.get(i).pts(), before)
                    .equals(MediaDevVideoRuntime.instantKey(b.get(i).pts(), after));
        }
        if (!same) {
            throw new MediaDevVideoRuntime.VideoRefusedException(422, "OPTIMIZATION_TIMELINE_MISMATCH",
                    "the compared video does not keep the exact frame count, geometry and presentation instants; "
                            + "nothing was registered");
        }
    }

    private static void requireLosslessReference(MediaDevVideoRuntime.Probe reference) {
        if (!Set.of("ffv1", "rawvideo", "png", "huffyuv", "ffvhuff", "utvideo", "magicyuv")
                .contains(reference.videoCodec)) {
            throw new QualityRefusedException(422, "QUALITY_REFERENCE_NOT_LOSSLESS",
                    "the exact quality reference must use a supported lossless video codec",
                    Map.of("codec", reference.videoCodec == null ? "unknown" : reference.videoCodec));
        }
    }

    private static byte[] jsonBytes(Object value, Run run) {
        run.requireTime();
        byte[] bytes = MediaDevVideoRuntime.jsonBytes(value);
        run.requireTime();
        return bytes;
    }

    private static Map<String, Object> objective(OptimizeRequest request, MediaArtifact source,
                                                MediaArtifact reference) {
        Map<String, Object> objective = new LinkedHashMap<>();
        objective.put("schema", "media.dev.quality-objective.v3");
        objective.put("comparisonBasis", request.comparisonBasis().wire);
        objective.put("profileRef", reference == null
                ? "media.dev.quality-objective.source-relative-fidelity.v1"
                : "media.dev.quality-objective.bounded-lossless-reference.v1");
        objective.put("reference", reference == null ? null : MediaDevVideoRuntime.sourceRef(reference));
        objective.put("referenceProvenanceRef", request.reference() == null
                ? null : request.reference().provenanceRef());
        objective.put("referenceImprovement", reference == null
                ? ordered("status", "UNAVAILABLE", "reason", "NO_INDEPENDENT_REFERENCE_SUPPLIED")
                : ordered("status", "MEASURED_AGAINST_INDEPENDENT_REFERENCE"));
        objective.put("source", MediaDevVideoRuntime.sourceRef(source));
        objective.put("target", request.target().view());
        objective.put("searchBounds", ordered("crfMin", request.crfMin(), "crfMax", request.crfMax(),
                "maxAttempts", request.maxAttempts(), "maxCandidateStorageBytes", MAX_CANDIDATE_STORAGE_BYTES,
                "maxSearchDurationMillis", MAX_SEARCH_DURATION_MILLIS,
                "maxConcurrentSearches", MAX_CONCURRENT_SEARCHES,
                "durableFinalization", durableFinalizationBounds()));
        objective.put("measurementMethodRef", "media.dev.quality-measurement.luma.v1");
        objective.put("measurementMethodVersion", "1");
        objective.put("metricScope", "LUMA_FRAME_SEQUENCE");
        String comparisonArtifact = reference == null ? "source" : "reference";
        objective.put("presentationClockBinding", ordered(
                "source", comparisonArtifact, "candidate", comparisonArtifact,
                "pairing", "EXACT_RATIONAL_PRESENTATION_INSTANT", "tolerance", "ZERO"));
        objective.put("stopConditions", reference == null
                ? List.of("bounded-search-exhausted", "target-met-within-bounds",
                        "cancelled-before-registration", "source-currentness-lost")
                : List.of("bounded-search-exhausted", "target-met-within-bounds",
                        "cancelled-before-registration", "source-or-reference-currentness-lost"));
        objective.put("methodVersion", "media.dev.quality-search.v1");
        return objective;
    }

    /** Canonical v2 objective used only to preserve the pre-v3 independent-reference request fingerprint. */
    private static Map<String, Object> legacyReferenceObjective(OptimizeRequest request, MediaArtifact source,
                                                                MediaArtifact reference) {
        Map<String, Object> objective = new LinkedHashMap<>();
        objective.put("schema", "media.dev.quality-objective.v2");
        objective.put("profileRef", "media.dev.quality-objective.bounded-lossless-reference.v1");
        objective.put("reference", MediaDevVideoRuntime.sourceRef(reference));
        objective.put("referenceProvenanceRef", request.reference().provenanceRef());
        objective.put("source", MediaDevVideoRuntime.sourceRef(source));
        objective.put("target", request.target().view());
        objective.put("searchBounds", ordered("crfMin", request.crfMin(), "crfMax", request.crfMax(),
                "maxAttempts", request.maxAttempts()));
        objective.put("measurementMethodRef", "media.dev.quality-measurement.luma.v1");
        objective.put("measurementMethodVersion", "1");
        objective.put("metricScope", "LUMA_FRAME_SEQUENCE");
        objective.put("presentationClockBinding", ordered(
                "source", "reference", "candidate", "reference",
                "pairing", "EXACT_RATIONAL_PRESENTATION_INSTANT", "tolerance", "ZERO"));
        objective.put("stopConditions", List.of("bounded-search-exhausted", "target-met-within-bounds",
                "cancelled-before-registration", "source-or-reference-currentness-lost"));
        objective.put("methodVersion", "media.dev.quality-search.v1");
        return objective;
    }

    private static Map<String, Object> presentationClock(MediaDevVideoRuntime.Probe comparison,
                                                         ComparisonBasis basis) {
        List<String> exactInstants = comparison.timeline.frames().stream()
                .map(frame -> MediaDevVideoRuntime.instantKey(frame.pts(), comparison)).toList();
        Map<String, Object> binding = new LinkedHashMap<>();
        binding.put("frameCount", exactInstants.size());
        binding.put("width", comparison.width);
        binding.put("height", comparison.height);
        binding.put("exactPresentationInstants", exactInstants);
        binding.put("exactPresentationInstantsSha256", MediaDevProjectRenderRuntime.sha256Hex(
                String.join("\n", exactInstants).getBytes(StandardCharsets.US_ASCII)));
        if (basis == ComparisonBasis.INDEPENDENT_REFERENCE) {
            binding.put("referenceTimeBase", comparison.timeBaseNum + "/" + comparison.timeBaseDen);
            binding.put("sourceTimeBase", "same-exact-instants-verified");
        } else {
            binding.put("sourceTimeBase", comparison.timeBaseNum + "/" + comparison.timeBaseDen);
            binding.put("candidateTimeBase", "same-exact-instants-verified");
        }
        return binding;
    }

    private record Measured(int frames, double meanPsnr, double globalPsnr, double minPsnr, double meanSsim,
                            double minSsim, int identical) { }

    /** Per-frame luma PSNR/SSIM of the attempt against the source, frames paired by index (timeline already verified). */
    private static Measured measure(MediaDevVideoRuntime.Probe probe, MediaDevVideoRuntime.Decoded reference,
                                    MediaDevVideoRuntime.Decoded attempt, Run run) throws IOException {
        int frameBytes = probe.width * probe.height;
        int count = probe.timeline.frames().size();
        byte[] a = new byte[frameBytes];
        byte[] b = new byte[frameBytes];
        double psnrSum = 0, ssimSum = 0, mseSum = 0, psnrMin = Double.MAX_VALUE, ssimMin = Double.MAX_VALUE;
        int identical = 0;
        try (RandomAccessFile left = new RandomAccessFile(reference.raw().toFile(), "r");
             RandomAccessFile right = new RandomAccessFile(attempt.raw().toFile(), "r")) {
            for (int i = 0; i < count; i++) {
                run.requireTime();
                left.readFully(a);
                right.readFully(b);
                double mse = MediaDevVideoQualityMetrics.mse(a, b, frameBytes);
                double psnr = MediaDevVideoQualityMetrics.psnrFromMse(mse);
                double ssim = MediaDevVideoQualityMetrics.ssim(a, b, probe.width, probe.height);
                if (mse == 0) identical++;
                mseSum += mse;
                psnrSum += psnr;
                ssimSum += ssim;
                psnrMin = Math.min(psnrMin, psnr);
                ssimMin = Math.min(ssimMin, ssim);
            }
        }
        return new Measured(count, MediaDevVideoRuntime.round(psnrSum / count),
                MediaDevVideoRuntime.round(MediaDevVideoQualityMetrics.psnrFromMse(mseSum / count)),
                MediaDevVideoRuntime.round(psnrMin), MediaDevVideoRuntime.round6(ssimSum / count),
                MediaDevVideoRuntime.round6(ssimMin), identical);
    }

    private Map<String, Object> verifyAudio(Path in, Attempt chosen, MediaDevVideoRuntime.Probe before, Path dir,
                                            Run run) throws IOException {
        return video.verifyAudio(in, chosen.file(), before, chosen.probe(), dir, run.token,
                run::remainingProcessTimeout);
    }

    // ------------------------------------------------------------------ report and registration

    private Map<String, Object> document(MediaArtifact source, MediaArtifact reference,
                                         MediaDevVideoRuntime.Probe before,
                                         MediaDevVideoRuntime.Probe referenceProbe, Measured originalMeasurement,
                                         OptimizeRequest request,
                                         List<Attempt> attempts, Attempt chosen, Attempt declineCandidate,
                                         Attempt comparisonCandidate, MediaDevQualitySearch.StopReason stop,
                                         Map<String, Object> audio, Run run) {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("schema", REPORT_SCHEMA);
        document.put("scope", "DEV_ONLY");
        document.put("kind", KIND_REPORT);
        document.put("comparisonBasis", request.comparisonBasis().wire);
        Map<String, Object> method = new LinkedHashMap<>();
        method.put("metrics", reference == null
                ? "mean luma SSIM (8x8 windows, stride 4) and global luma PSNR (10*log10(255^2/mean MSE), "
                        + "identical frames capped at 100 dB) of the DECODED candidate against the DECODED exact source, "
                        + "frames paired by exact rational presentation instant; independent of FFmpeg's psnr/ssim filters"
                : "mean luma SSIM (8x8 windows, stride 4) and global luma PSNR (10*log10(255^2/mean MSE), "
                        + "identical frames capped at 100 dB) of the DECODED source and candidate against the same "
                        + "DECODED owner-supplied lossless reference, frames paired by exact rational presentation instant; "
                        + "independent of FFmpeg's psnr/ssim filters");
        method.put("search", "deterministic bisection over the integer CRF range; each attempt is a real encode; the "
                + "selected attempt, when present, is measured and satisfies the target; otherwise the independently "
                + "referenced report may retain one real measured attempt solely for explicit user decline review");
        method.put("lumaNormalization", "YUV inputs use their decoded Y plane directly; RGB/GBR inputs are converted "
                + "from full-range RGB to BT.709 limited-range YUV before Y extraction, preserving frame PTS");
        method.put("encoder", ordered("videoCodec", "libx264", "preset", "medium", "pixelFormat", "yuv420p",
                "threads", 1, "bitexact", true, "container", "mp4", "audio", "COPY",
                "frameRateMode", "PASSTHROUGH_SOURCE_PTS",
                "containerComment", "fixed-length per-request digest written to the MP4 comment so identical encodes of two "
                        + "requests are distinct stored files; the video packets, and so every number here, are unaffected"));
        method.put("tools", ordered("ffmpeg", video.ffmpegVersion(run.token, run::remainingProcessTimeout)));
        document.put("method", method);
        Map<String, Object> src = new LinkedHashMap<>();
        src.put("artifactId", source.artifactId());
        src.put("artifactVersionId", source.versionId());
        src.put("sha256", source.sha256());
        src.put("sizeBytes", source.sizeBytes());
        src.put("width", before.width);
        src.put("height", before.height);
        src.put("frameCount", before.timeline.frames().size());
        src.put("timeBase", before.timeBaseNum + "/" + before.timeBaseDen);
        document.put("source", src);
        Map<String, Object> referenceView = null;
        if (reference != null) {
            referenceView = new LinkedHashMap<>();
            referenceView.put("artifactId", reference.artifactId());
            referenceView.put("artifactVersionId", reference.versionId());
            referenceView.put("sha256", reference.sha256());
            referenceView.put("sizeBytes", reference.sizeBytes());
            referenceView.put("codec", referenceProbe.videoCodec);
            referenceView.put("width", referenceProbe.width);
            referenceView.put("height", referenceProbe.height);
            referenceView.put("frameCount", referenceProbe.timeline.frames().size());
            referenceView.put("provenanceRef", request.reference().provenanceRef());
            referenceView.put("independence", "DISTINCT_OWNER_VISIBLE_IMMUTABLE_VERSION");
        }
        document.put("reference", referenceView);
        Map<String, Object> objective = objective(request, source, reference);
        document.put("objective", objective);
        document.put("objectiveSha256", MediaDevProjectRenderRuntime.sha256Hex(jsonBytes(objective, run)));
        MediaDevVideoRuntime.Probe comparisonProbe = reference == null ? before : referenceProbe;
        document.put("presentationClock", presentationClock(comparisonProbe, request.comparisonBasis()));
        if (originalMeasurement != null) {
            document.put("originalMeasurement", measuredView(originalMeasurement, request.target().metric().wire));
        }
        document.put("referenceImprovement", referenceImprovement(reference, originalMeasurement, comparisonCandidate));
        if (reference == null) {
            document.put("sourceRelativeEncodingFidelity", ordered(
                    "status", chosen == null ? "NOT_EVALUATED" : "MEASURED",
                    "reason", chosen == null ? "NO_CANDIDATE_SELECTED" : null,
                    "sourceArtifactVersionRef", MediaDevVideoRuntime.sourceRef(source),
                    "candidateArtifactVersionRef", null,
                    "metricScope", "LUMA_FRAME_SEQUENCE", "pairing", "EXACT_RATIONAL_PRESENTATION_INSTANT",
                    "referenceImprovement", "UNAVAILABLE"));
        }
        document.put("target", request.target().view());
        Map<String, Object> bounds = new LinkedHashMap<>();
        bounds.put("crfMin", request.crfMin());
        bounds.put("crfMax", request.crfMax());
        bounds.put("maxAttempts", request.maxAttempts());
        bounds.put("maxCandidateStorageBytes", MAX_CANDIDATE_STORAGE_BYTES);
        bounds.put("maxSearchDurationMillis", MAX_SEARCH_DURATION_MILLIS);
        bounds.put("maxConcurrentSearches", MAX_CONCURRENT_SEARCHES);
        bounds.put("finalizationReserveMillis", FINALIZATION_RESERVE.toMillis());
        bounds.put("durableFinalization", durableFinalizationBounds());
        document.put("bounds", bounds);
        document.put("feasibility", request.target().goal() == MediaDevQualitySearch.Goal.MIN_BYTES_AT_QUALITY
                ? "an attempt is feasible when its " + request.target().metric().wire
                        + " is at least the target and its file is smaller than the source; the smallest feasible file "
                        + "(then the lowest CRF) is chosen"
                : "an attempt is feasible when its file is within the byte budget; the feasible attempt with the highest "
                        + request.target().metric().wire + " (then the fewest bytes, then the lowest CRF) is chosen");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Attempt attempt : attempts) rows.add(attempt.view());
        String ptsDigest = mapString(presentationClock(comparisonProbe, request.comparisonBasis()),
                "exactPresentationInstantsSha256");
        for (Map<String, Object> row : rows) {
            row.put("comparisonBasis", request.comparisonBasis().wire);
            row.put("metricScope", "LUMA_FRAME_SEQUENCE");
            row.put("methodRef", "media.dev.quality-measurement.luma.v1");
            row.put("methodVersion", "1");
            row.put("status", "OBSERVED");
            row.put("currentness", "CURRENT");
            row.put("presentationClockSha256", ptsDigest);
            row.put("candidateArtifactVersionRef", null);
        }
        document.put("attempts", rows);
        document.put("candidateArtifactVersionRef", null);
        document.put("candidateDisposition", chosen != null ? "TARGET_ELIGIBLE_SUCCESSOR"
                : declineCandidate != null ? "INELIGIBLE_DECLINE_REVIEW_ONLY" : null);
        document.put("stopReason", stop.name());
        document.put("outcome", chosen == null ? "ABSTAINED" : "SELECTED");
        document.put("chosenAttempt", chosen == null ? null : chosen.index());
        document.put("declineCandidateAttempt", declineCandidate == null ? null : declineCandidate.index());
        document.put("abstainReason", chosen == null ? "NO_ATTEMPT_MET_TARGET" : null);
        if (audio != null) document.put("audio", audio);
        document.put("claims", ordered("quality", "MEASURED_LUMA_ONLY",
                "note", reference == null
                        ? "Luma SSIM/PSNR measures candidate fidelity to the exact source version. No independent-reference "
                                + "improvement is available or claimed. The report does not make a perceptual, rights, approval, "
                                + "or production claim. A bounded search proves nothing about untried CRFs."
                        : "Luma SSIM/PSNR of source and real encodes is measured against the same distinct decoded lossless "
                                + "reference. Reference improvement is reported only when both metrics strictly exceed the "
                                + "source baseline. The report does not verify external authorship or rights and makes no "
                                + "perceptual, approval, or production claim. A bounded search proves nothing about untried CRFs."));
        return document;
    }

    private static Map<String, Object> referenceImprovement(MediaArtifact reference, Measured source,
                                                             Attempt chosen) {
        if (reference == null) {
            return ordered("status", "UNAVAILABLE", "reason", "NO_INDEPENDENT_REFERENCE_SUPPLIED");
        }
        if (source == null || chosen == null) {
            return ordered("status", "NOT_EVALUATED", "reason", chosen == null
                    ? "NO_CANDIDATE_SELECTED" : "SOURCE_REFERENCE_MEASUREMENTS_UNAVAILABLE");
        }
        Map<String, Object> candidate = chosen.view();
        boolean improved = number(candidate.get("globalPsnrY"), "globalPsnrY").doubleValue() > source.globalPsnr()
                && number(candidate.get("meanSsimY"), "meanSsimY").doubleValue() > source.meanSsim();
        return ordered("status", improved ? "IMPROVED" : "NOT_IMPROVED",
                "basis", "BOTH_GLOBAL_LUMA_PSNR_AND_MEAN_LUMA_SSIM_STRICTLY_EXCEED_SOURCE_BASELINE",
                "referenceArtifactVersionRef", MediaDevVideoRuntime.sourceRef(reference),
                "sourceGlobalPsnrY", source.globalPsnr(), "candidateGlobalPsnrY", candidate.get("globalPsnrY"),
                "sourceMeanSsimY", source.meanSsim(), "candidateMeanSsimY", candidate.get("meanSsimY"));
    }

    private static Map<String, Object> measuredView(Measured measured, String metric) {
        return ordered("methodRef", "media.dev.quality-measurement.luma.v1", "methodVersion", "1",
                "scope", "LUMA_FRAME_SEQUENCE", "metric", metric,
                "status", "OBSERVED", "currentness", "CURRENT", "meanPsnrY", measured.meanPsnr,
                "globalPsnrY", measured.globalPsnr, "meanSsimY", measured.meanSsim,
                "minSsimY", measured.minSsim, "minPsnrY", measured.minPsnr,
                "alignedFrames", measured.frames, "identicalFrames", measured.identical);
    }

    private static Map<String, Object> aggregateResourceConsumption(List<Attempt> attempts,
                                                                     long totalSearchElapsedMillis) {
        long totalEncodeElapsedMillis = 0;
        long totalCandidateOutputBytes = 0;
        long peakCandidateOutputBytes = 0;
        long totalComparedFrames = 0;
        for (Attempt attempt : attempts) {
            totalEncodeElapsedMillis = Math.addExact(totalEncodeElapsedMillis, attempt.encodeElapsedMillis());
            totalCandidateOutputBytes = Math.addExact(totalCandidateOutputBytes, attempt.bytes());
            peakCandidateOutputBytes = Math.max(peakCandidateOutputBytes, attempt.bytes());
            totalComparedFrames = Math.addExact(totalComparedFrames, attempt.comparedFrames());
        }
        List<Map<String, Object>> perAttempt = attempts.stream().map(attempt -> ordered(
                "attempt", attempt.index(), "encodeElapsedMillis", attempt.encodeElapsedMillis(),
                "candidateOutputBytes", attempt.bytes(), "comparedFrames", attempt.comparedFrames())).toList();
        return ordered("scope", "CHILD_SEARCH_AND_DEADLINE_AWARE_CANONICAL_PROVIDER_CALLS",
                "attempts", perAttempt,
                "attemptCount", attempts.size(), "totalEncodeElapsedMillis", totalEncodeElapsedMillis,
                "totalSearchElapsedMillis", totalSearchElapsedMillis,
                "maxSearchDurationMillis", MAX_SEARCH_DURATION_MILLIS,
                "maxConcurrentSearches", MAX_CONCURRENT_SEARCHES,
                "finalizationReserveMillis", FINALIZATION_RESERVE.toMillis(),
                "durableFinalization", durableFinalizationBounds(),
                "totalCandidateOutputBytes", totalCandidateOutputBytes,
                "maxCandidateStorageBytes", MAX_CANDIDATE_STORAGE_BYTES,
                "peakCandidateOutputBytes", peakCandidateOutputBytes,
                "totalComparedFrames", totalComparedFrames);
    }

    private static Map<String, Object> durableFinalizationBounds() {
        return ordered("entryFence", "BEFORE_BEGIN_UPLOAD",
                "requiredReserveMillis", FINALIZATION_RESERVE.toMillis(),
                "storeCallTimeoutEnforced", false,
                "mediaPersistencePerCallTimeoutsEnforced", true,
                "deadlineContract", "EXPLICIT_MONOTONIC_REMAINING_NANOS",
                "supportedArtifactStore", "POSTGRESQL_S3",
                "unsupportedStoreOrScannerBehavior", "FAIL_CLOSED",
                "requestLedgerDeadlineEnforced", true,
                "headLedgerDeadlineEnforced", true,
                "endToEndHardCap", false,
                "unboundedOperations", List.of("local filesystem syscalls during temp creation, staging, hashing and cleanup",
                        "HTTP response JSON serialization CPU and final HttpExchange socket write"),
                "lateCompletionOutcome", "UNKNOWN");
    }

    private static Map<String, Object> admissionView(Resolution resolution) {
        return ordered("scope", "PROCESSING", "status", resolution.verdict().name(),
                "resolverId", resolution.resolverId(),
                "attestationIds", resolution.attestationIds(),
                "reasons", resolution.reasons().stream().map(Enum::name).sorted().toList());
    }

    /**
     * Exact immutable input-rights evidence captured from the existing rights authority for this render purpose.
     * The provenance is attached to the report and derived outputs; it does not grant rights to those outputs.
     */
    private Map<String, Object> inputRightsProvenance(String tenantId, MediaArtifact source,
                                                       Resolution sourceResolution, MediaArtifact reference,
                                                       Resolution referenceResolution, MediaOperationDeadline deadline) {
        deadline.requireRemainingNanos();
        Map<String, Object> result = ordered("schema", "media.dev.quality-input-rights-provenance.v1",
                "tenantId", tenantId, "scope", "PROCESSING", "purpose", RIGHTS_PURPOSE,
                "source", inputRightsArtifact(tenantId, source, sourceResolution, deadline),
                "reference", reference == null ? null
                        : inputRightsArtifact(tenantId, reference, referenceResolution, deadline),
                "derivedOutputRights", "NOT_INHERITED");
        deadline.requireRemainingNanos();
        return result;
    }

    private Map<String, Object> inputRightsArtifact(String tenantId, MediaArtifact artifact,
                                                     Resolution resolution, MediaOperationDeadline deadline) {
        deadline.requireRemainingNanos();
        if (resolution == null || !resolution.admitted()) {
            throw new QualityRefusedException(503, "RIGHTS_AUTHORITY_UNAVAILABLE",
                    "the exact input rights provenance could not be read; nothing was processed");
        }
        List<VerifiedLicenseProvenance> evidence;
        try {
            evidence = Objects.requireNonNull(
                    video.rightsProvenance(tenantId, artifact, resolution, RIGHTS_PURPOSE, deadline),
                    "the rights authority returned no provenance result");
        } catch (MediaOperationDeadline.DeadlineExceededException expired) {
            throw expired;
        } catch (RuntimeException failure) {
            throw new QualityRefusedException(503, "RIGHTS_AUTHORITY_UNAVAILABLE",
                    "the exact input rights provenance could not be read; nothing was processed");
        }
        List<Map<String, Object>> provenance = evidence.stream()
                .sorted(java.util.Comparator.comparing(VerifiedLicenseProvenance::catalogEntryId)
                        .thenComparing(VerifiedLicenseProvenance::catalogVersion))
                .map(MediaDevQualityOptimizationRuntime::verifiedLicenseProvenanceView).toList();
        List<String> attestationIds = resolution.attestationIds().stream().sorted().toList();
        deadline.requireRemainingNanos();
        return ordered("artifactVersionRef", MediaDevVideoRuntime.sourceRef(artifact),
                "scope", "PROCESSING", "purpose", RIGHTS_PURPOSE, "resolverId", resolution.resolverId(),
                "admittingAttestationIds", attestationIds,
                "verifiedLicenseProvenance", provenance);
    }

    private static Map<String, Object> verifiedLicenseProvenanceView(VerifiedLicenseProvenance provenance) {
        return ordered("catalogEntryId", provenance.catalogEntryId(),
                "catalogVersion", provenance.catalogVersion(),
                "artifactOwnerPrincipalId", provenance.artifactOwnerPrincipalId(),
                "workspaceId", provenance.workspaceId(),
                "sourceOwner", provenance.sourceOwner(),
                "publisher", provenance.publisher(),
                "licenseId", provenance.licenseId(),
                "licenseVersion", provenance.licenseVersion(),
                "sourceUrl", provenance.sourceUrl(),
                "upstreamAssetSha256", provenance.upstreamAssetSha256(),
                "upstreamFileSha256s", provenance.upstreamFileSha256s().stream().sorted().toList(),
                "upstreamArchiveSha256", provenance.upstreamArchiveSha256(),
                "preparedArtifactSha256", provenance.preparedArtifactSha256(),
                "verificationEvidenceRef", provenance.verificationEvidenceRef(),
                "verificationEvidenceSha256", provenance.verificationEvidenceSha256(),
                "preparationManifestRef", provenance.preparationManifestRef(),
                "preparationManifestSha256", provenance.preparationManifestSha256(),
                "requiredAttribution", provenance.requiredAttribution(),
                "allowedProcessingPurposes", provenance.allowedProcessingPurposes().stream().sorted().toList());
    }

    /**
     * Insertion-ordered map for the report document. {@code Map.of} iterates in an order that is randomised per JVM, which
     * would make the same report serialize to different bytes after a launcher restart.
     */
    private static Map<String, Object> ordered(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) map.put((String) keyValues[i], keyValues[i + 1]);
        return map;
    }

    static byte[] verifiedChosenBytes(Path file, long expectedSize, String expectedSha256) throws IOException {
        return verifiedChosenBytes(file, expectedSize, expectedSha256, null);
    }

    static byte[] verifiedChosenBytes(Path file, long expectedSize, String expectedSha256,
                                      MediaOperationDeadline deadline) throws IOException {
        if (expectedSize < 1 || expectedSize > MAX_CANDIDATE_STORAGE_BYTES) {
            throw chosenBytesChanged();
        }
        if (deadline != null) deadline.requireRemainingNanos();
        ByteArrayOutputStream output = new ByteArrayOutputStream(Math.toIntExact(expectedSize));
        byte[] buffer = new byte[64 * 1024];
        long readBytes = 0;
        try (var input = Files.newInputStream(file)) {
            while (readBytes <= expectedSize) {
                if (deadline != null) deadline.requireRemainingNanos();
                int read = input.read(buffer, 0, (int) Math.min(buffer.length, expectedSize + 1 - readBytes));
                if (read < 0) break;
                if (read == 0) continue;
                output.write(buffer, 0, read);
                readBytes += read;
            }
        }
        if (deadline != null) deadline.requireRemainingNanos();
        byte[] bytes = output.toByteArray();
        if (bytes.length != expectedSize
                || !expectedSha256.equals(MediaDevProjectRenderRuntime.sha256Hex(bytes))) {
            throw chosenBytesChanged();
        }
        return bytes;
    }

    private static String sha256File(Path file, MediaOperationDeadline deadline) throws IOException {
        deadline.requireRemainingNanos();
        final MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException unavailable) { throw new IllegalStateException("SHA-256 is unavailable", unavailable); }
        byte[] buffer = new byte[64 * 1024];
        try (var input = Files.newInputStream(file)) {
            while (true) {
                deadline.requireRemainingNanos();
                int read = input.read(buffer);
                if (read < 0) break;
                if (read > 0) digest.update(buffer, 0, read);
            }
        }
        deadline.requireRemainingNanos();
        return HexFormat.of().formatHex(digest.digest());
    }

    private static QualityRefusedException chosenBytesChanged() {
        return new QualityRefusedException(409, "QUALITY_CANDIDATE_INTEGRITY_FAILED",
                "the chosen output no longer matches the measured attempt; nothing was registered");
    }

    private QualityResult register(MediaDevProjectRenderRuntime.RegistrationContext context,
                                   String tenantId, String principalId, OptimizeRequest request, MediaArtifact source,
                                   MediaArtifact reference, Resolution resolution, Resolution referenceResolution,
                                   Attempt chosen, Attempt declineCandidate, Map<String, Object> document,
                                   Map<String, Object> resourceConsumption, Run run) {
        requireContext(context, tenantId, principalId, request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE, run);
        MediaArtifact chosenArtifact = null;
        Map<String, Object> chosenLineage = Map.of();
        MediaArtifact declinedCandidateArtifact = null;
        Map<String, Object> declinedCandidateLineage = Map.of();
        Attempt outputAttempt = chosen != null ? chosen : declineCandidate;
        if (outputAttempt != null) {
            byte[] bytes;
            try {
                bytes = verifiedChosenBytes(outputAttempt.file(), outputAttempt.bytes(), outputAttempt.sha256(), run);
            } catch (IOException failure) {
                throw new MediaDevVideoRuntime.VideoRefusedException(503, "VIDEO_TOOLS_UNAVAILABLE",
                        "the measured candidate could not be read; nothing was registered");
            }
            Map<String, Object> lineage = MediaDevVideoRuntime.baseLineage(VIDEO_SCHEMA, KIND_VIDEO,
                    request.requestId(), resolution, bytes);
            lineage.put("source", MediaDevVideoRuntime.sourceRef(source));
            if (reference != null) lineage.put("reference", MediaDevVideoRuntime.sourceRef(reference));
            lineage.put("inputRightsProvenance", document.get("inputRightsProvenance"));
            lineage.put("comparisonBasis", request.comparisonBasis().wire);
            lineage.put("objectiveSha256", document.get("objectiveSha256"));
            String disposition = chosen != null ? "TARGET_ELIGIBLE_SUCCESSOR" : "INELIGIBLE_DECLINE_REVIEW_ONLY";
            lineage.put("candidateDisposition", disposition);
            lineage.put("optimization", Map.of("target", request.target().view(), "attempt", outputAttempt.index(),
                    "crf", outputAttempt.crf(), "measured", outputAttempt.view(), "candidateDisposition", disposition));
            lineage.put("encoder", Map.of("videoCodec", "libx264", "preset", "medium", "crf", outputAttempt.crf(),
                    "pixelFormat", "yuv420p", "threads", 1, "audio", "COPY"));
            lineage.put("claims", Map.of("quality", "MEASURED_LUMA_ONLY"));
            lineage.put("containerComment", containerComment(tenantId, principalId, request.requestId()));
            revalidateSourceRightsLineage(tenantId, source, resolution,
                    objectValue(document.get("inputRightsProvenance"), "inputRightsProvenance"), run);
            MediaDevVideoRuntime.VideoResult registered = video.register(context, tenantId, principalId,
                    (chosen != null ? "optimized-" : "decline-review-")
                            + MediaDevVideoRuntime.shortHash(request.requestId()) + ".mp4", "video/mp4",
                    KIND_VIDEO, request.requestId(), bytes, lineage, resolution, run,
                    run::beginDurableFinalization, run::requireHardDeadline);
            run.markOutputPublished();
            document.put("candidateProcessingAdmission", registerDerivedOutputRights(context, request, source,
                    resolution, reference, registered.artifact(), outputAttempt, document, run));
            Map<String, Object> candidateRef = MediaDevVideoRuntime.sourceRef(registered.artifact());
            if (chosen != null) {
                chosenArtifact = registered.artifact();
                chosenLineage = chosenLineageProjection(chosenArtifact, registered.lineage());
            } else {
                declinedCandidateArtifact = registered.artifact();
                declinedCandidateLineage = chosenLineageProjection(declinedCandidateArtifact, registered.lineage());
            }
            document.put("candidateArtifactVersionRef", candidateRef);
            if (document.get("sourceRelativeEncodingFidelity") instanceof Map<?, ?>) {
                objectValue(document.get("sourceRelativeEncodingFidelity"), "sourceRelativeEncodingFidelity")
                        .put("candidateArtifactVersionRef", candidateRef);
            }
            int chosenAttemptIndex = outputAttempt.index();
            objectRows(document.get("attempts"), "attempts").stream()
                    .filter(row -> number(row.get("attempt"), "attempt").intValue() == chosenAttemptIndex)
                    .findFirst().ifPresent(row -> row.put("candidateArtifactVersionRef", candidateRef));
        }
        String reportSha256 = MediaDevProjectRenderRuntime.sha256Hex(jsonBytes(document, run));
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("schema", REGISTERED_REPORT_SCHEMA);
        record.put("requestId", request.requestId());
        record.put("reportSha256", reportSha256);
        record.put("report", document);
        record.put("resourceConsumption", resourceConsumption);
        byte[] reportBytes = jsonBytes(record, run);
        Map<String, Object> lineage = MediaDevVideoRuntime.baseLineage(REPORT_SCHEMA, KIND_REPORT, request.requestId(),
                resolution, reportBytes);
        lineage.put("reportSha256", reportSha256);
        lineage.put("source", MediaDevVideoRuntime.sourceRef(source));
        if (reference != null) lineage.put("reference", MediaDevVideoRuntime.sourceRef(reference));
        lineage.put("inputRightsProvenance", document.get("inputRightsProvenance"));
        lineage.put("comparisonBasis", request.comparisonBasis().wire);
        lineage.put("objectiveSha256", document.get("objectiveSha256"));
        lineage.put("target", request.target().view());
        lineage.put("outcome", document.get("outcome"));
        lineage.put("attemptCount", ((List<?>) document.get("attempts")).size());
        lineage.put("resourceConsumption", resourceConsumption);
        lineage.put("lineageId", request.lineageId());
        if (chosenArtifact != null) {
            lineage.put("chosenOutput", MediaDevVideoRuntime.sourceRef(chosenArtifact));
            lineage.put("chosenAttempt", document.get("chosenAttempt"));
        } else if (declinedCandidateArtifact != null) {
            lineage.put("declineCandidateOutput", MediaDevVideoRuntime.sourceRef(declinedCandidateArtifact));
            lineage.put("declineCandidateAttempt", document.get("declineCandidateAttempt"));
        }
        lineage.put("claims", Map.of("quality", "MEASURED_LUMA_ONLY"));
        MediaDevVideoRuntime.VideoResult report = video.register(context, tenantId, principalId,
                "quality-report-" + MediaDevVideoRuntime.shortHash(request.requestId()) + ".json", "application/json",
                KIND_REPORT, request.requestId(), reportBytes, lineage, resolution, run,
                run::beginDurableFinalization, run::requireHardDeadline);
        run.markOutputPublished();
        Event applied = null;
        if (chosenArtifact != null) {
            run.requireHardDeadline();
            run.markHeadApplyStarted();
            applied = applyHead(tenantId, principalId, request, source, chosenArtifact, report.artifact(), run);
            run.markHeadApplied();
        }
        return new QualityResult(report.artifact(), report.lineage(), document, chosenArtifact, chosenLineage,
                declinedCandidateArtifact, declinedCandidateLineage, applied, false, resolution,
                referenceResolution, run);
    }

    private Map<String, Object> registerDerivedOutputRights(
            MediaDevProjectRenderRuntime.RegistrationContext context, OptimizeRequest request,
            MediaArtifact source, Resolution sourceResolution, MediaArtifact reference,
            MediaArtifact candidate, Attempt outputAttempt, Map<String, Object> report, Run run) {
        run.requireHardDeadline();
        MediaRightsConsentAuthority authority = rightsAuthority();
        if (authority == null) {
            if (inputHasLicenseRightsEvidence(report)) {
                throw new QualityRefusedException(503, "DERIVED_RIGHTS_AUTHORITY_UNAVAILABLE",
                        "the durable rights authority could not register the exact output license provenance");
            }
            return ordered("scope", Scope.PROCESSING.name(), "status", "NOT_ADMITTED",
                    "reason", "NO_VERIFIED_LICENSE_PARENT");
        }

        List<DerivedLicenseParent> parents = new ArrayList<>();
        for (String id : sourceResolution.attestationIds().stream().sorted().toList()) {
            run.requireHardDeadline();
            var found = authority.find(source.tenantId(), id, run);
            if (found.isEmpty()) {
                if (inputHasLicenseRightsEvidence(report)
                        || sourceResolution.resolverId().equals(authority.resolverId())) {
                    throw derivedParentUnavailable();
                }
                continue;
            }
            var record = found.orElseThrow();
            var parent = record.attestation();
            if (!parent.tenantId().equals(source.tenantId()) || !parent.artifactId().equals(source.artifactId())
                    || !parent.artifactVersion().equals(source.versionId())
                    || !parent.contentSha256().equals(source.sha256()) || parent.expiresAt() == null
                    || record.revocation() != null || !record.admits(Scope.PROCESSING, Instant.now())) {
                throw derivedParentUnavailable();
            }
            if (parent.origin() == AttestationOrigin.VERIFIED_LICENSE) {
                VerifiedLicenseProvenance license = parent.verifiedLicenseProvenance();
                if (license == null || !license.preparedArtifactSha256().equals(source.sha256())
                        || !license.allowedProcessingPurposes().contains(RIGHTS_PURPOSE)) {
                    throw derivedParentUnavailable();
                }
                parents.add(new DerivedLicenseParent(parent.attestationId(), parent.artifactId(),
                        parent.artifactVersion(), parent.contentSha256(), parent.expiresAt(), license));
            } else if (parent.origin() == AttestationOrigin.DERIVED_LICENSE) {
                DerivedLicenseProvenance derived = parent.derivedLicenseProvenance();
                if (derived == null || !derived.outputSha256().equals(source.sha256())
                        || !derived.allowedProcessingPurposes().contains(RIGHTS_PURPOSE)) {
                    throw derivedParentUnavailable();
                }
                parents.add(DerivedLicenseParent.derivedLicense(parent.attestationId(), parent.artifactId(),
                        parent.artifactVersion(), parent.contentSha256(), parent.expiresAt(), derived));
            }
        }
        if (parents.isEmpty()) {
            return ordered("scope", Scope.PROCESSING.name(), "status", "NOT_ADMITTED",
                    "reason", "NO_LICENSE_PARENT_FOR_PURPOSE");
        }

        var deriveAuthority = context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE, run);
        if (deriveAuthority.kind() != MediaDevProjectRenderRuntime.RegistrationAuthority.AuthorityKind.SHARED_MEMBERSHIP
                || derivedRightsRegistrar == null) {
            throw new QualityRefusedException(403, "DERIVED_RIGHTS_WORKLOAD_IDENTITY_REQUIRED",
                    "a current artifact-derive membership and configured rights registrar workload are required");
        }
        MediaArtifact exactOutput = runtime.artifact(candidate.tenantId(), context.principalId(),
                new MediaArtifactVersionReference(candidate.artifactId(), candidate.versionId()), run).orElseThrow(() ->
                new QualityRefusedException(503, "DERIVED_OUTPUT_READBACK_UNAVAILABLE",
                        "the exact durable output version could not be read back for rights registration"));
        String persistedWorkspace = runtime.artifactWorkspaceId(candidate.tenantId(), context.principalId(),
                candidate.artifactId(), candidate.versionId(), run).orElseThrow(() ->
                new QualityRefusedException(503, "DERIVED_OUTPUT_WORKSPACE_UNAVAILABLE",
                        "the exact durable output workspace could not be read back for rights registration"));
        if (!exactOutput.principalId().equals(context.principalId())
                || !exactOutput.sha256().equals(candidate.sha256())
                || !exactOutput.versionId().equals(candidate.versionId())
                || !persistedWorkspace.equals(context.workspaceId())) {
            throw new QualityRefusedException(409, "DERIVED_OUTPUT_BINDING_MISMATCH",
                    "the durable output does not match the current workspace and exact measured bytes");
        }

        Set<String> purposes = null;
        java.util.TreeSet<String> attributions = new java.util.TreeSet<>();
        Instant expiresAt = exactOutput.expiresAt();
        for (DerivedLicenseParent parent : parents) {
            if (purposes == null) purposes = new java.util.TreeSet<>(parent.allowedProcessingPurposes());
            else purposes.retainAll(parent.allowedProcessingPurposes());
            if (parent.parentExpiresAt().isBefore(expiresAt)) expiresAt = parent.parentExpiresAt();
            String attribution = parent.requiredAttribution();
            if (!attribution.isBlank() && !attribution.equals("Attribution not required")) attributions.add(attribution);
        }
        if (purposes == null || purposes.isEmpty() || !purposes.contains(RIGHTS_PURPOSE)) {
            throw new QualityRefusedException(409, "DERIVED_LICENSE_TERMS_UNSUPPORTED",
                    "the exact source license terms do not cover current processing of this output");
        }
        Map<String, Object> reportMethod = objectValue(report.get("method"), "method");
        String ffmpegVersion = mapString(reportMethod.get("tools"), "ffmpeg");
        if (ffmpegVersion.isBlank()) {
            throw new QualityRefusedException(503, "DERIVED_TRANSFORM_VERSION_UNAVAILABLE",
                    "the measured encoder version is missing from the frozen optimization report");
        }
        Map<String, Object> parameters = ordered("schema", "media.dev.derived-transform-provenance.v1",
                "operation", "video.optimize", "requestId", request.requestId(), "lineageId", request.lineageId(),
                "source", MediaDevVideoRuntime.sourceRef(source), "comparisonBasis", request.comparisonBasis().wire,
                "measurementOnlyReference", reference == null ? null : MediaDevVideoRuntime.sourceRef(reference),
                "sourceRightsParents", parents.stream().map(parent -> ordered(
                        "attestationId", parent.attestationId(), "origin", parent.origin().name(),
                        "artifactVersionRef", parent.artifactVersionRef(),
                        "parentProvenanceSha256", parent.parentProvenanceSha256())).toList(),
                "target", request.target().view(), "objectiveSha256", report.get("objectiveSha256"),
                "attempt", outputAttempt.view(), "crf", outputAttempt.crf(),
                "encoder", ordered("videoCodec", "libx264", "preset", "medium", "pixelFormat", "yuv420p",
                        "threads", 1, "audio", "COPY"),
                "ffmpegVersion", ffmpegVersion);
        String parametersJson = new String(jsonBytes(parameters, run), StandardCharsets.UTF_8);
        String provenanceSha = MediaDevProjectRenderRuntime.sha256Hex(parametersJson.getBytes(StandardCharsets.UTF_8));
        DerivedLicenseProvenance provenance = new DerivedLicenseProvenance(exactOutput.sha256(), parents,
                "video.optimize", request.target().goal().name() + "/" + request.target().metric().wire,
                "ffmpeg/libx264", ffmpegVersion, parametersJson, "sha256:" + provenanceSha,
                provenanceSha, String.join("\n", attributions), purposes);
        DerivedLicenseRegistration registration = new DerivedLicenseRegistration(exactOutput.artifactId(),
                exactOutput.versionId(), exactOutput.sha256(), expiresAt, provenance);
        MediaRightsConsentAuthority.DerivedLicenseRegistrationResult result;
        try {
            result = derivedRightsRegistrar.registerDerivedLicense(exactOutput.tenantId(), registration, run);
        } catch (MediaDevRightsRuntime.LicenseRegistrationException rejected) {
            int status = rejected.code() == MediaDevRightsRuntime.LicenseRegistrationCode.UNAUTHORIZED_REGISTRAR
                    ? 403 : rejected.code() == MediaDevRightsRuntime.LicenseRegistrationCode.DERIVED_REGISTRAR_UNAVAILABLE
                            ? 503 : 409;
            throw new QualityRefusedException(status, "DERIVED_LICENSE_REGISTRATION_REFUSED",
                    "the pinned rights registrar could not confirm current exact parent rights for this output");
        }
        Resolution readback = authority.resolve(new com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest(
                exactOutput.tenantId(), exactOutput.artifactId(), exactOutput.versionId(), exactOutput.sha256(),
                Scope.PROCESSING, RIGHTS_PURPOSE), run);
        if (!readback.admitted() || !readback.attestationIds().contains(
                result.record().attestation().attestationId())) {
            throw new QualityRefusedException(503, "DERIVED_LICENSE_READBACK_FAILED",
                    "the exact derived output rights record could not be confirmed as current");
        }
        return ordered("scope", Scope.PROCESSING.name(), "status", "ADMITTED", "origin", "DERIVED_LICENSE",
                "attestationId", result.record().attestation().attestationId(), "replayed", result.replayed(),
                "parentAttestationIds", parents.stream().map(DerivedLicenseParent::attestationId).sorted().toList(),
                "contentContributingInputs", parents.stream().map(DerivedLicenseParent::artifactVersionRef).sorted().toList(),
                "allowedProcessingPurposes", purposes.stream().sorted().toList(),
                "requiredAttribution", String.join("\n", attributions),
                "provenanceRef", provenance.provenanceRef(), "provenanceSha256", provenance.provenanceSha256());
    }

    private static boolean inputHasLicenseRightsEvidence(Map<String, Object> report) {
        Object input = report.get("inputRightsProvenance");
        if (!(input instanceof Map<?, ?> inputMap)) return false;
        Object source = inputMap.get("source");
        if (!(source instanceof Map<?, ?> sourceMap)) return false;
        Object provenances = sourceMap.get("verifiedLicenseProvenance");
        if (provenances instanceof List<?> values && !values.isEmpty()) return true;
        Object ids = sourceMap.get("admittingAttestationIds");
        return MediaRightsConsentAuthority.RESOLVER_ID.equals(sourceMap.get("resolverId"))
                && ids instanceof List<?> values && !values.isEmpty();
    }

    private static QualityRefusedException derivedParentUnavailable() {
        return new QualityRefusedException(503, "DERIVED_LICENSE_PARENT_UNAVAILABLE",
                "the exact source license record could not be revalidated for output registration");
    }

    private Event applyHead(String tenantId, String principalId, OptimizeRequest request, MediaArtifact source,
                            MediaArtifact chosen, MediaArtifact report, MediaOperationDeadline deadline) {
        try {
            Applied applied = heads.apply(tenantId, principalId, request.lineageId(), request.requestId(),
                    source.artifactId(), source.versionId(), chosen.artifactId(), chosen.versionId(),
                    report.artifactId(), deadline);
            return applied.event();
        } catch (HeadMovedException moved) {
            throw headMoved(moved.head());
        } catch (LineageOwnershipException concealed) {
            throw new QualityRefusedException(404, "QUALITY_LINEAGE_NOT_FOUND", "No such lineage for this principal");
        } catch (RequestReusedException reused) {
            throw new MediaDevVideoRuntime.VideoRequestReusedException();
        } catch (IllegalStateException failure) {
            throw new QualityRefusedException(503, "HEAD_LEDGER_UNAVAILABLE",
                    "the head ledger could not be updated; retry the same requestId to resume");
        }
    }

    // ------------------------------------------------------------------ undo

    /**
     * Restores the previous head. The version being restored must still be readable by the principal and match its
     * recorded digest, so the head can never point at content that is gone.
     */
    UndoResult undo(String tenantId, String principalId, String lineageId, String requestId,
                    String expectedHeadVersionId) {
        shortId(lineageId, "lineageId");
        shortId(requestId, "requestId");
        List<Event> log = readEvents(tenantId, principalId, lineageId);
        if (log.isEmpty()) throw new QualityRefusedException(404, "QUALITY_LINEAGE_NOT_FOUND", "No such lineage for this principal");
        boolean recorded = log.stream().anyMatch(e -> e.requestId().equals(requestId));
        if (!recorded) {
            HeadState state = HeadState.of(log);
            if (state.undoable()) {
                Event previous = state.stack().get(state.stack().size() - 2);
                boolean readable = runtime.artifact(tenantId, principalId, previous.artifactId())
                        .filter(a -> a.versionId().equals(previous.artifactVersionId())).isPresent();
                if (!readable) {
                    throw new QualityRefusedException(409, "HEAD_VERSION_UNAVAILABLE",
                            "the version that undo would restore is no longer readable; the head was not changed",
                            Map.of("version", eventView(previous)));
                }
            }
        }
        try {
            Applied applied = heads.undo(tenantId, principalId, lineageId, requestId, expectedHeadVersionId);
            Event event = applied.event();
            Event restored = applied.state().head().orElseThrow();
            Event removed = log.stream().filter(e -> e.seq() == event.undoesSeq()).findFirst().orElse(null);
            return new UndoResult(removed, restored, applied.replayed(), applied.state());
        } catch (HeadMovedException moved) {
            throw headMoved(moved.head());
        } catch (NothingToUndoException nothing) {
            throw new QualityRefusedException(409, "NOTHING_TO_UNDO",
                    "the lineage head is the original source version; there is nothing to undo");
        } catch (LineageOwnershipException concealed) {
            throw new QualityRefusedException(404, "QUALITY_LINEAGE_NOT_FOUND", "No such lineage for this principal");
        } catch (RequestReusedException reused) {
            throw new QualityRefusedException(409, "QUALITY_REQUEST_ID_REUSED",
                    "requestId was already used for a different head operation");
        } catch (IllegalStateException failure) {
            throw new QualityRefusedException(503, "HEAD_LEDGER_UNAVAILABLE",
                    "the head ledger could not be updated; retry the same requestId");
        }
    }

    static Map<String, Object> eventView(Event event) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("seq", event.seq());
        view.put("kind", event.kind().name());
        view.put("requestId", event.requestId());
        view.put("artifactId", event.artifactId());
        view.put("artifactVersionId", event.artifactVersionId());
        if (event.reportArtifactId() != null) view.put("reportArtifactId", event.reportArtifactId());
        if (event.undoesSeq() != null) view.put("undoesSeq", event.undoesSeq());
        view.put("createdAt", event.createdAt().toString());
        return view;
    }

    private static void requireContext(MediaDevProjectRenderRuntime.RegistrationContext context,
                                       String tenantId, String principalId, String requestId) {
        if (context == null || !tenantId.equals(context.tenantId()) || !principalId.equals(context.principalId())
                || !requestId.equals(context.requestId())) {
            throw new MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException(
                    "quality optimization requires a matching server-resolved registration context");
        }
    }

    @Override public void close() {
        heads.close();
    }
}
