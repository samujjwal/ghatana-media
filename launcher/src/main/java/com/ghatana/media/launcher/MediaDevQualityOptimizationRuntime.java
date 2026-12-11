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
import com.ghatana.media.runtime.MediaRequestLedgerContracts.OutputRef;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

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
 * <p>Outcomes are typed. {@code SELECTED}: the best attempt that satisfied the target becomes a NEW immutable artifact
 * version and the lineage head moves to it (an {@code APPLY} event in the append-only head ledger); the source is never
 * touched. {@code ABSTAINED}: no attempt satisfied the target inside the bounds, nothing is chosen, nothing is
 * versioned and the head does not move; a failing attempt is never presented as a success. {@code undo} appends an
 * {@code UNDO} event so the previous head (the very same immutable version) is the head again.
 *
 * <p>Rights: the source must resolve ADMITTED for PROCESSING on every call, a replay included. The derived version gets
 * no attestation of its own. Cancellation: {@link #cancel} stops a search in flight (the FFmpeg process is killed) before
 * anything is registered; once registration has begun the run is past its cancellation point.
 *
 * @doc.type class
 * @doc.purpose DEV_ONLY bounded real-encode quality search with measured report, reversible head and undo
 * @doc.layer product
 * @doc.pattern Service
 */
final class MediaDevQualityOptimizationRuntime implements AutoCloseable {
    static final String REPORT_SCHEMA = "media.dev.quality-optimization-report.v3";
    private static final String PREVIOUS_REPORT_SCHEMA = "media.dev.quality-optimization-report.v2";
    private static final String LEGACY_REPORT_SCHEMA = "media.dev.quality-optimization-report.v1";
    static final String VIDEO_SCHEMA = "media.dev.quality-optimized-video.v1";
    static final String REGISTERED_REPORT_SCHEMA = "media.dev.quality-optimization-report-record.v1";
    static final String KIND_REPORT = "QUALITY_OPTIMIZATION_REPORT";
    static final String KIND_VIDEO = "QUALITY_OPTIMIZED_VIDEO";
    static final String LANE = "quality.optimize";
    static final int MAX_ATTEMPTS = 8;
    static final int CRF_FLOOR = 12;
    static final int CRF_CEILING = 45;
    static final int DEFAULT_CRF_MIN = 16;
    static final int DEFAULT_CRF_MAX = 40;
    static final int DEFAULT_ATTEMPTS = 6;
    static final long MIN_BYTE_BUDGET = 4_096L;
    private static final Duration AUDIO_TIMEOUT = Duration.ofMinutes(2);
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

    /** Durable view of one optimization: the report, the chosen version (when SELECTED) and the head event. */
    record QualityResult(MediaArtifact report, Map<String, Object> reportLineage, Map<String, Object> document,
                         MediaArtifact chosen, Map<String, Object> chosenLineage, Event applied, boolean replayed,
                         Resolution admission, Resolution referenceAdmission) implements MediaDevRenderAdmission.ReplayAware {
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

    private static String shortId(String value, String field) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}")) {
            throw parameter(field, field + " must be a 1-100 character opaque id");
        }
        return value;
    }

    // ------------------------------------------------------------------ composition

    /** One in-flight search: RUNNING, CANCELLED (stop requested) or COMMITTING (registration has begun). */
    private static final class Run {
        static final int RUNNING = 0;
        static final int CANCELLED = 1;
        static final int COMMITTING = 2;
        final BoundedProcessRunner.CancellationSource token = new BoundedProcessRunner.CancellationSource();
        final AtomicInteger state = new AtomicInteger(RUNNING);

        boolean cancel() {
            if (state.compareAndSet(RUNNING, CANCELLED)) {
                token.cancel();
                return true;
            }
            return state.get() == CANCELLED;
        }

        boolean cancelled() { return state.get() == CANCELLED; }

        boolean commit() { return state.compareAndSet(RUNNING, COMMITTING); }
    }

    private final MediaDevVideoRuntime video;
    private final MediaRuntime runtime;
    private final MediaDevRequestLedger ledger;
    private final HeadLedger heads;
    private final Map<String, Run> inflight = new ConcurrentHashMap<>();

    MediaDevQualityOptimizationRuntime(MediaDevVideoRuntime video, MediaDevRequestLedger ledger, HeadLedger heads) {
        this.video = Objects.requireNonNull(video, "video");
        this.runtime = video.mediaRuntime();
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.heads = Objects.requireNonNull(heads, "heads");
    }

    /**
     * Null when no absolute FFmpeg/FFprobe pair is configured. The head ledger is durable (PostgreSQL V041) exactly when
     * the request ledger is; otherwise it is a process-local ledger that is explicitly non-durable.
     */
    static MediaDevQualityOptimizationRuntime compose(MediaRuntime runtime, Map<String, String> environment,
                                                      RightsConsentResolver rights, MediaDevRequestLedger ledger) {
        MediaDevVideoRuntime video = MediaDevVideoRuntime.compose(runtime, environment, rights, ledger);
        if (video == null) return null;
        HeadLedger heads = ledger.durable() ? openPostgresql(environment) : new InMemoryMediaHeadLedger();
        return new MediaDevQualityOptimizationRuntime(video, ledger, heads);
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
                "maxFrames", MediaDevVideoRuntime.MAX_COMPARE_FRAMES, "maxPixels", MediaDevVideoRuntime.MAX_COMPARE_PIXELS));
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
                        || LEGACY_REPORT_SCHEMA.equals(artifact.metadata().get("videoSchema")));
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
        return Optional.of(new QualityResult(report, lineage, document, chosen, chosenLineage, null, true, null, null));
    }

    private static void requireReportCandidateBinding(Map<String, Object> document, MediaArtifact chosen) {
        Map<String, Object> exactCandidateRef = MediaDevVideoRuntime.sourceRef(chosen);
        if (!exactCandidateRef.equals(document.get("candidateArtifactVersionRef"))) {
            throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                    "The report does not bind the exact immutable selected candidate version");
        }
        int chosenAttempt = number(document.get("chosenAttempt"), "chosenAttempt").intValue();
        Map<String, Object> measured = objectRows(document.get("attempts"), "attempts").stream()
                .filter(row -> number(row.get("attempt"), "attempt").intValue() == chosenAttempt)
                .findFirst().orElseThrow(() -> new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                        "The exact selected attempt is missing from the report"));
        if (!exactCandidateRef.equals(measured.get("candidateArtifactVersionRef"))) {
            throw new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                    "The selected attempt does not bind the exact immutable candidate version");
        }
    }

    /** Returns a non-persistent lineage projection that binds the selected measurements to their exact artifact. */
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
        if (!"SELECTED".equals(result.document().get("outcome")) || result.chosen() == null) {
            throw new QualityRefusedException(409, "QUALITY_CANDIDATE_UNAVAILABLE",
                    "A local successor choice requires an exact measured candidate");
        }
        String sourceId = mapText(source, "artifactId");
        String sourceVersion = mapText(source, "artifactVersionId");
        String candidateId = result.chosen().artifactId();
        String candidateVersion = result.chosen().versionId();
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
                    "The report does not bind the exact immutable selected candidate version");
        }
        List<Map<String, Object>> attempts = objectRows(result.document().get("attempts"), "attempts");
        int chosenAttempt = number(result.document().get("chosenAttempt"), "chosenAttempt").intValue();
        Map<String, Object> measured = attempts.stream()
                .filter(row -> number(row.get("attempt"), "attempt").intValue() == chosenAttempt)
                .findFirst().orElseThrow(() -> new QualityRefusedException(409, "QUALITY_REPORT_INVALID",
                        "The exact selected attempt is missing from the report"));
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
        Objects.requireNonNull(request, "request");
        requireContext(context, tenantId, principalId, request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        return runtime.devAdmission().run(MediaDevRenderAdmission.LANE_CREATIVE, "quality_optimize", tenantId,
                () -> execute(context, tenantId, principalId, request));
    }

    private QualityResult execute(MediaDevProjectRenderRuntime.RegistrationContext context,
                                  String tenantId, String principalId, OptimizeRequest request) {
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        MediaArtifact source = video.source(tenantId, principalId, request.artifactId(), request.artifactVersionId());
        Resolution resolution = video.admit(tenantId, source);
        MediaDevVideoRuntime.requireVideo(source);
        if (source.sizeBytes() > MediaDevVideoRuntime.MAX_SOURCE_BYTES) {
            throw new QualityRefusedException(422, "VIDEO_LIMIT_EXCEEDED", "the source exceeds the byte ceiling");
        }
        MediaArtifact reference = null;
        Resolution referenceResolution = null;
        if (request.comparisonBasis() == ComparisonBasis.INDEPENDENT_REFERENCE) {
            reference = video.source(tenantId, principalId, request.reference().artifactId(),
                    request.reference().artifactVersionId());
            referenceResolution = video.admit(tenantId, reference);
            MediaDevVideoRuntime.requireVideo(reference);
            if (reference.sizeBytes() > MediaDevVideoRuntime.MAX_SOURCE_BYTES) {
                throw new QualityRefusedException(422, "VIDEO_LIMIT_EXCEEDED",
                        "the quality reference exceeds the byte ceiling");
            }
        }
        Target target = request.target();
        Map<String, Object> objective = objective(request, source, reference);
        String objectiveDigest = MediaDevProjectRenderRuntime.sha256Hex(MediaDevVideoRuntime.jsonBytes(objective));
        String fingerprint;
        if (reference != null) {
            // Keep the established reference-mode request identity so an exact pre-v3 request still replays.
            Map<String, Object> legacyObjective = legacyReferenceObjective(request, source, reference);
            String legacyObjectiveDigest = MediaDevProjectRenderRuntime.sha256Hex(
                    MediaDevVideoRuntime.jsonBytes(legacyObjective));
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
        return ledger.run(tenantId, principalId, LANE, request.requestId(), fingerprint,
                outputs -> replay(context, tenantId, principalId, request, outputs, resolution,
                        resolvedReferenceResolution),
                () -> produce(context, tenantId, principalId, request, source, resolvedReference),
                result -> {
                    List<OutputRef> refs = new ArrayList<>();
                    refs.add(new OutputRef("result", result.report().artifactId(), result.report().versionId()));
                    if (result.chosen() != null) {
                        refs.add(new OutputRef("chosen", result.chosen().artifactId(), result.chosen().versionId()));
                    }
                    return refs;
                },
                MediaDevVideoRuntime.VideoRequestReusedException::new);
    }

    private QualityResult replay(MediaDevProjectRenderRuntime.RegistrationContext context,
                                 String tenantId, String principalId, OptimizeRequest request, List<OutputRef> outputs,
                                 Resolution resolution, Resolution referenceResolution) {
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        if (outputs.isEmpty() || outputs.size() > 2 || !"result".equals(outputs.getFirst().role())) {
            throw MediaDevRequestLedger.outputUnavailable(LANE);
        }
        OutputRef reportRef = outputs.getFirst();
        QualityResult found = reopenReport(tenantId, principalId, reportRef.artifactId())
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
                        && video.outputInWorkspace(context, r.report()))
                .orElseThrow(() -> MediaDevRequestLedger.outputUnavailable(LANE));
        if (outputs.size() == 2) {
            OutputRef chosenRef = outputs.get(1);
            if (!"chosen".equals(chosenRef.role()) || !MediaDevRequestLedger.matchesOutput(found.chosen(), chosenRef)
                    || !video.outputInWorkspace(context, found.chosen())) {
                throw MediaDevRequestLedger.outputUnavailable(LANE);
            }
        } else if (found.reportLineage().containsKey("chosenOutput")) {
            throw MediaDevRequestLedger.outputUnavailable(LANE);
        }
        Event applied = null;
        if (found.chosen() != null) {
            applied = readEvents(tenantId, principalId, request.lineageId()).stream()
                    .filter(e -> e.kind() == Kind.APPLY && e.requestId().equals(request.requestId())).findFirst()
                    .orElse(null);
        }
        return new QualityResult(found.report(), found.reportLineage(), found.document(), found.chosen(),
                found.chosenLineage(), applied, true, resolution, referenceResolution);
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
                                  MediaArtifact reference) {
        Run run = new Run();
        String key = runKey(tenantId, principalId, request.requestId());
        if (inflight.putIfAbsent(key, run) != null) {
            throw new QualityRefusedException(409, "REQUEST_IN_PROGRESS",
                    "the same requestId is already searching in this process; retry the same requestId");
        }
        Path dir = MediaDevVideoRuntime.privateTempDirectory();
        try {
            return search(context, tenantId, principalId, request, source, reference, run, dir);
        } catch (MediaDevVideoRuntime.VideoOutcomeUnknownException unknown) {
            if (run.cancelled()) throw new QualityCancelledException();
            throw unknown;
        } catch (IOException failure) {
            throw new MediaDevVideoRuntime.VideoRefusedException(503, "VIDEO_TOOLS_UNAVAILABLE",
                    "the video tools could not be run; nothing was registered");
        } finally {
            inflight.remove(key, run);
            MediaDevVideoRuntime.deleteTree(dir);
        }
    }

    private QualityResult search(MediaDevProjectRenderRuntime.RegistrationContext context,
                                 String tenantId, String principalId, OptimizeRequest request, MediaArtifact source,
                                 MediaArtifact referenceSource,
                                 Run run, Path dir) throws IOException {
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        headPrecheck(tenantId, principalId, request, source);
        Path in = dir.resolve("source.bin");
        Path referenceFile = dir.resolve("reference.bin");
        video.stage(tenantId, principalId, source, in);
        MediaDevVideoRuntime.Probe before = video.probe(in, dir, MediaDevVideoRuntime.MAX_COMPARE_PIXELS,
                MediaDevVideoRuntime.MAX_COMPARE_FRAMES, run.token);
        MediaDevVideoRuntime.Decoded sourceDecoded = video.decodeLuma(in, before, dir, "original", run.token);
        MediaDevVideoRuntime.Probe independent = null;
        MediaDevVideoRuntime.Decoded reference = null;
        Measured originalMeasurement = null;
        if (referenceSource != null) {
            video.stage(tenantId, principalId, referenceSource, referenceFile);
            independent = video.probe(referenceFile, dir, MediaDevVideoRuntime.MAX_COMPARE_PIXELS,
                    MediaDevVideoRuntime.MAX_COMPARE_FRAMES, run.token);
            requireSameTimeline(independent, before);
            requireLosslessReference(independent);
            reference = video.decodeLuma(referenceFile, independent, dir, "reference", run.token);
            originalMeasurement = measure(independent, reference, sourceDecoded);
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
        while (!ladder.done()) {
            if (run.cancelled()) throw new QualityCancelledException();
            int crf = ladder.next();
            Attempt attempt = attempt(source, before, comparator, in, dir, request, crf, attempts.size() + 1,
                    run, comment);
            attempts.add(attempt);
            ladder.record(crf, attempt.candidate().feasible());
        }
        if (run.cancelled()) throw new QualityCancelledException();
        Optional<MediaDevQualitySearch.Candidate> best = MediaDevQualitySearch.choose(target.goal(),
                attempts.stream().map(Attempt::candidate).toList());
        Attempt chosen = best.map(c -> attempts.get(c.index() - 1)).orElse(null);
        Map<String, Object> audio = null;
        if (chosen != null) audio = verifyAudio(in, chosen, before, dir, run);
        Map<String, Object> resourceConsumption = aggregateResourceConsumption(attempts);
        Map<String, Object> document = document(source, referenceSource, before,
                independent == null ? before : independent, originalMeasurement,
                request, attempts, chosen, ladder.stopReason(), audio);
        MediaArtifact current = video.source(tenantId, principalId, source.artifactId(), source.versionId());
        if (!source.sha256().equals(current.sha256())) {
            throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
        }
        Resolution currentResolution = video.admit(tenantId, current);
        MediaArtifact currentReference = null;
        Resolution currentReferenceResolution = null;
        if (referenceSource != null) {
            currentReference = video.source(tenantId, principalId, referenceSource.artifactId(),
                    referenceSource.versionId());
            if (!referenceSource.sha256().equals(currentReference.sha256())) {
                throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
            }
            currentReferenceResolution = video.admit(tenantId, currentReference);
        }
        if (!run.commit()) throw new QualityCancelledException();
        document.put("sourceProcessingAdmission", admissionView(currentResolution));
        document.put("referenceProcessingAdmission", currentReferenceResolution == null
                ? ordered("scope", "PROCESSING", "status", "NOT_REQUESTED",
                        "reason", "NO_INDEPENDENT_REFERENCE_SUPPLIED")
                : admissionView(currentReferenceResolution));
        document.put("candidateProcessingAdmission", ordered("scope", "PROCESSING", "status", "NOT_ADMITTED",
                "reason", "DERIVED_CANDIDATE_HAS_NO_INHERITED_RIGHTS"));
        return register(context, tenantId, principalId, request, current, currentReference, currentResolution,
                currentReferenceResolution, chosen, document, resourceConsumption);
    }

    /** The lineage head (when the lineage exists) must be the named source; checked before any process runs. */
    private void headPrecheck(String tenantId, String principalId, OptimizeRequest request, MediaArtifact source) {
        List<Event> log = readEvents(tenantId, principalId, request.lineageId());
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
                            int index, Run run, String comment) throws IOException {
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
        BoundedProcessRunner.Result result = video.runProcess(command, dir, video.encodeTimeout(), 1024, out,
                MediaDevVideoRuntime.MAX_OUTPUT_BYTES, "encode", run.token);
        long encodeElapsedMillis = Math.max(0L, java.util.concurrent.TimeUnit.NANOSECONDS
                .toMillis(System.nanoTime() - encodeStartedNanos));
        if (result.end() == BoundedProcessRunner.End.WATCHED_FILE_TOO_LARGE) {
            throw new MediaDevVideoRuntime.VideoRefusedException(422, "VIDEO_OUTPUT_LIMIT_EXCEEDED",
                    "an attempt would exceed the output byte ceiling");
        }
        MediaDevVideoRuntime.classify(result, "encode", "VIDEO_ENCODE_FAILED");
        MediaDevVideoRuntime.Probe after = video.probe(out, dir, MediaDevVideoRuntime.MAX_COMPARE_PIXELS,
                MediaDevVideoRuntime.MAX_COMPARE_FRAMES, run.token);
        requireSameTimeline(before, after);
        MediaDevVideoRuntime.Decoded decoded = video.decodeLuma(out, after, dir, "attempt-" + index, run.token);
        Measured measured = measure(before, reference, decoded);
        Files.deleteIfExists(decoded.raw());
        long bytes = Files.size(out);
        String sha = MediaDevProjectRenderRuntime.sha256Hex(Files.readAllBytes(out));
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
                "-hash", "sha256", "-"), dir, AUDIO_TIMEOUT, 4096, null, 0, "stream hash", run.token);
        MediaDevVideoRuntime.classify(result, "stream hash", "VIDEO_ENCODE_FAILED");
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
                "maxAttempts", request.maxAttempts()));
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
                                    MediaDevVideoRuntime.Decoded attempt) throws IOException {
        int frameBytes = probe.width * probe.height;
        int count = probe.timeline.frames().size();
        byte[] a = new byte[frameBytes];
        byte[] b = new byte[frameBytes];
        double psnrSum = 0, ssimSum = 0, mseSum = 0, psnrMin = Double.MAX_VALUE, ssimMin = Double.MAX_VALUE;
        int identical = 0;
        try (RandomAccessFile left = new RandomAccessFile(reference.raw().toFile(), "r");
             RandomAccessFile right = new RandomAccessFile(attempt.raw().toFile(), "r")) {
            for (int i = 0; i < count; i++) {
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
        return video.verifyAudio(in, chosen.file(), before, chosen.probe(), dir);
    }

    // ------------------------------------------------------------------ report and registration

    private Map<String, Object> document(MediaArtifact source, MediaArtifact reference,
                                         MediaDevVideoRuntime.Probe before,
                                         MediaDevVideoRuntime.Probe referenceProbe, Measured originalMeasurement,
                                         OptimizeRequest request,
                                         List<Attempt> attempts, Attempt chosen, MediaDevQualitySearch.StopReason stop,
                                         Map<String, Object> audio) {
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
                + "chosen attempt is always a measured attempt that satisfied the target");
        method.put("encoder", ordered("videoCodec", "libx264", "preset", "medium", "pixelFormat", "yuv420p",
                "threads", 1, "bitexact", true, "container", "mp4", "audio", "COPY",
                "frameRateMode", "PASSTHROUGH_SOURCE_PTS",
                "containerComment", "fixed-length per-request digest written to the MP4 comment so identical encodes of two "
                        + "requests are distinct stored files; the video packets, and so every number here, are unaffected"));
        method.put("tools", ordered("ffmpeg", video.ffmpegVersion()));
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
        document.put("objectiveSha256", MediaDevProjectRenderRuntime.sha256Hex(MediaDevVideoRuntime.jsonBytes(objective)));
        MediaDevVideoRuntime.Probe comparisonProbe = reference == null ? before : referenceProbe;
        document.put("presentationClock", presentationClock(comparisonProbe, request.comparisonBasis()));
        if (originalMeasurement != null) {
            document.put("originalMeasurement", measuredView(originalMeasurement, request.target().metric().wire));
        }
        document.put("referenceImprovement", referenceImprovement(reference, originalMeasurement, chosen));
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
        document.put("stopReason", stop.name());
        document.put("outcome", chosen == null ? "ABSTAINED" : "SELECTED");
        document.put("chosenAttempt", chosen == null ? null : chosen.index());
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

    private static Map<String, Object> aggregateResourceConsumption(List<Attempt> attempts) {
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
        return ordered("scope", "ENCODE_PROCESS_WALL_CLOCK_AND_CANDIDATE_MEDIA", "attempts", perAttempt,
                "attemptCount", attempts.size(), "totalEncodeElapsedMillis", totalEncodeElapsedMillis,
                "totalCandidateOutputBytes", totalCandidateOutputBytes,
                "peakCandidateOutputBytes", peakCandidateOutputBytes,
                "totalComparedFrames", totalComparedFrames);
    }

    private static Map<String, Object> admissionView(Resolution resolution) {
        return ordered("scope", "PROCESSING", "status", resolution.verdict().name(),
                "resolverId", resolution.resolverId(),
                "attestationIds", resolution.attestationIds(),
                "reasons", resolution.reasons().stream().map(Enum::name).sorted().toList());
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
        if (expectedSize < 1 || expectedSize > MediaDevVideoRuntime.MAX_OUTPUT_BYTES) {
            throw chosenBytesChanged();
        }
        byte[] bytes;
        try (var input = Files.newInputStream(file)) {
            bytes = input.readNBytes(Math.toIntExact(expectedSize + 1));
        }
        if (bytes.length != expectedSize
                || !expectedSha256.equals(MediaDevProjectRenderRuntime.sha256Hex(bytes))) {
            throw chosenBytesChanged();
        }
        return bytes;
    }

    private static QualityRefusedException chosenBytesChanged() {
        return new QualityRefusedException(409, "QUALITY_CANDIDATE_INTEGRITY_FAILED",
                "the chosen output no longer matches the measured attempt; nothing was registered");
    }

    private QualityResult register(MediaDevProjectRenderRuntime.RegistrationContext context,
                                   String tenantId, String principalId, OptimizeRequest request, MediaArtifact source,
                                   MediaArtifact reference, Resolution resolution, Resolution referenceResolution,
                                   Attempt chosen, Map<String, Object> document,
                                   Map<String, Object> resourceConsumption) {
        requireContext(context, tenantId, principalId, request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        MediaArtifact chosenArtifact = null;
        Map<String, Object> chosenLineage = Map.of();
        if (chosen != null) {
            byte[] bytes;
            try {
                bytes = verifiedChosenBytes(chosen.file(), chosen.bytes(), chosen.sha256());
            } catch (IOException failure) {
                throw new MediaDevVideoRuntime.VideoRefusedException(503, "VIDEO_TOOLS_UNAVAILABLE",
                        "the chosen attempt could not be read; nothing was registered");
            }
            Map<String, Object> lineage = MediaDevVideoRuntime.baseLineage(VIDEO_SCHEMA, KIND_VIDEO,
                    request.requestId(), resolution, bytes);
            lineage.put("source", MediaDevVideoRuntime.sourceRef(source));
            if (reference != null) lineage.put("reference", MediaDevVideoRuntime.sourceRef(reference));
            lineage.put("comparisonBasis", request.comparisonBasis().wire);
            lineage.put("objectiveSha256", document.get("objectiveSha256"));
            lineage.put("optimization", Map.of("target", request.target().view(), "attempt", chosen.index(),
                    "crf", chosen.crf(), "measured", chosen.view()));
            lineage.put("encoder", Map.of("videoCodec", "libx264", "preset", "medium", "crf", chosen.crf(),
                    "pixelFormat", "yuv420p", "threads", 1, "audio", "COPY"));
            lineage.put("claims", Map.of("quality", "MEASURED_LUMA_ONLY"));
            lineage.put("containerComment", containerComment(tenantId, principalId, request.requestId()));
            MediaDevVideoRuntime.VideoResult registered = video.register(context, tenantId, principalId,
                    "optimized-" + MediaDevVideoRuntime.shortHash(request.requestId()) + ".mp4", "video/mp4",
                    KIND_VIDEO, request.requestId(), bytes, lineage, resolution);
            chosenArtifact = registered.artifact();
            chosenLineage = chosenLineageProjection(chosenArtifact, registered.lineage());
            Map<String, Object> candidateRef = MediaDevVideoRuntime.sourceRef(chosenArtifact);
            document.put("candidateArtifactVersionRef", candidateRef);
            if (document.get("sourceRelativeEncodingFidelity") instanceof Map<?, ?>) {
                objectValue(document.get("sourceRelativeEncodingFidelity"), "sourceRelativeEncodingFidelity")
                        .put("candidateArtifactVersionRef", candidateRef);
            }
            int chosenAttemptIndex = chosen.index();
            objectRows(document.get("attempts"), "attempts").stream()
                    .filter(row -> number(row.get("attempt"), "attempt").intValue() == chosenAttemptIndex)
                    .findFirst().ifPresent(row -> row.put("candidateArtifactVersionRef", candidateRef));
        }
        String reportSha256 = MediaDevProjectRenderRuntime.sha256Hex(MediaDevVideoRuntime.jsonBytes(document));
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("schema", REGISTERED_REPORT_SCHEMA);
        record.put("requestId", request.requestId());
        record.put("reportSha256", reportSha256);
        record.put("report", document);
        record.put("resourceConsumption", resourceConsumption);
        byte[] reportBytes = MediaDevVideoRuntime.jsonBytes(record);
        Map<String, Object> lineage = MediaDevVideoRuntime.baseLineage(REPORT_SCHEMA, KIND_REPORT, request.requestId(),
                resolution, reportBytes);
        lineage.put("reportSha256", reportSha256);
        lineage.put("source", MediaDevVideoRuntime.sourceRef(source));
        if (reference != null) lineage.put("reference", MediaDevVideoRuntime.sourceRef(reference));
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
        }
        lineage.put("claims", Map.of("quality", "MEASURED_LUMA_ONLY"));
        MediaDevVideoRuntime.VideoResult report = video.register(context, tenantId, principalId,
                "quality-report-" + MediaDevVideoRuntime.shortHash(request.requestId()) + ".json", "application/json",
                KIND_REPORT, request.requestId(), reportBytes, lineage, resolution);
        Event applied = null;
        if (chosenArtifact != null) applied = applyHead(tenantId, principalId, request, source, chosenArtifact,
                report.artifact());
        return new QualityResult(report.artifact(), report.lineage(), document, chosenArtifact, chosenLineage, applied,
                false, resolution, referenceResolution);
    }

    private Event applyHead(String tenantId, String principalId, OptimizeRequest request, MediaArtifact source,
                            MediaArtifact chosen, MediaArtifact report) {
        try {
            Applied applied = heads.apply(tenantId, principalId, request.lineageId(), request.requestId(),
                    source.artifactId(), source.versionId(), chosen.artifactId(), chosen.versionId(),
                    report.artifactId());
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
