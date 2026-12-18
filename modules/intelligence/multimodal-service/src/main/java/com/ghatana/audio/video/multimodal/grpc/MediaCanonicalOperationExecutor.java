package com.ghatana.audio.video.multimodal.grpc;

import com.ghatana.audio.video.multimodal.grpc.proto.CanonicalOperationBinding;
import com.ghatana.audio.video.multimodal.grpc.proto.CanonicalAnalysisRequest;
import com.ghatana.audio.video.multimodal.grpc.proto.CanonicalAnalysisCriteria;
import com.ghatana.media.runtime.MediaCapabilityNotAdmittedException;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadSession;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Production canonical operation executor for the multimodal gRPC boundary.
 *
 * <p>For each RPC it materializes a durable {@link MultimodalOperationSpec} — resolving
 * inline payloads through the canonical authenticated artifact-upload path first — then
 * submits exactly one parent MULTIMODAL job through the runtime's authenticated port and
 * awaits its durable terminal state. The submitted operation, its children and its
 * outcome are reconstructible from durable state once the parent is submitted. A
 * transport timeout surfaces {@link CanonicalOperationUnknownException}; a known
 * parent job id is included when available. An ambiguous earlier inline upload may
 * have no parent id and needs separate upload reconciliation before retry.</p>
 *
 * @doc.type class
 * @doc.purpose Durable multimodal operation submission and bounded terminal readback
 * @doc.layer product
 * @doc.pattern Executor, Adapter
 */
public final class MediaCanonicalOperationExecutor implements CanonicalOperationExecutor {
    private static final Logger LOG = LoggerFactory.getLogger(MediaCanonicalOperationExecutor.class);
    private static final Duration DEFAULT_OPERATION_DEADLINE = Duration.ofMinutes(3);
    private static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(100);
    private static final int UPLOAD_CHUNK_BYTES = 256 * 1024;
    private static final Duration UPLOAD_RETENTION = Duration.ofDays(1);
    private static final int MAX_PORT_CALL_WORKERS = 8;
    private static final int PORT_CALL_QUEUE_CAPACITY = 64;
    private static final String CROSS_MODAL_CAPABILITY_REF = "media.multimodal.analyze.cross-modal";
    private static final String CROSS_MODAL_OPERATION_REF =
            "media.operation.capability.media-multimodal-analyze-cross-modal";
    private static final int MAX_CROSS_MODAL_DIMENSIONS = 32;
    private static final int MAX_CROSS_MODAL_DIMENSION_LENGTH = 128;
    private static final Pattern CROSS_MODAL_DIMENSION_PATTERN =
            Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]*$");
    private static final Pattern CROSS_MODAL_CONFIGURATION_DIGEST_PATTERN =
            Pattern.compile("^sha256:[a-f0-9]{64}$");
    /** Process-scoped bounded pool: executor instances created by service composition do not own threads. */
    private static final ThreadPoolExecutor PORT_CALL_WORKERS = createPortCallWorkers();

    private final MediaProcessingRuntimePort port;
    private final Duration operationDeadline;
    private final Duration pollInterval;
    private final ThreadPoolExecutor portCallWorkers;
    private final Runnable beforePortCallDispatch;

    public MediaCanonicalOperationExecutor(MediaProcessingRuntimePort port) {
        this(port, DEFAULT_OPERATION_DEADLINE, DEFAULT_POLL_INTERVAL, PORT_CALL_WORKERS);
    }

    /**
     * Prepares a cross-modal request from existing, owner-selected child artifacts. This performs no
     * writes or authorization grants. The caller must obtain child selections from its trusted
     * composition, and submit the returned request through the authenticated runtime boundary.
     */
    public ProcessingJobRequest prepareExistingCrossModal(
            CanonicalOperationBinding binding, AuthenticatedPrincipal authenticated,
            List<MultimodalOperationSpec.ChildOperationSpec> children) {
        return prepareExistingCrossModal(binding, authenticated, children, Optional.empty());
    }

    public ProcessingJobRequest prepareExistingCrossModal(
            CanonicalOperationBinding binding, AuthenticatedPrincipal authenticated,
            List<MultimodalOperationSpec.ChildOperationSpec> children,
            Optional<MultimodalOperationSpec.ProviderBinding> parentProvider) {
        Objects.requireNonNull(binding, "binding");
        Objects.requireNonNull(authenticated, "authenticated");
        if (!isCanonicalCrossModalOperation(binding, binding.getOperationRef())
                || binding.getOperationVersion() != 1) {
            throw new IllegalArgumentException("canonical cross-modal binding is required");
        }
        CanonicalAnalysisRequest analysis = validateCrossModalRequest(binding);
        var sourceRef = new com.ghatana.media.runtime.MediaArtifactVersionReference(
                binding.getSourceArtifactId(), binding.getSourceVersionId());
        MediaArtifact source = port.artifact(authenticated.tenantId(), authenticated.principalId(),
                sourceRef).orElseThrow(() -> new IllegalArgumentException("source unavailable"));
        verifyArtifactOwner(source, authenticated, binding.getSourceArtifactId(), "source");
        if (!source.versionId().equals(binding.getSourceVersionId()) || !source.expiresAt().isAfter(java.time.Instant.now())) {
            throw new IllegalArgumentException("source version is stale");
        }
        var clock = sourceClockBinding(new CanonicalOperationPlan(binding.getCapabilityRef(), List.of(), null), source);
        if (clock == null || clock.clockId().isBlank() || clock.durationTicks() <= 0) {
            throw new IllegalArgumentException("source clock is unavailable");
        }
        children = List.copyOf(children);
        Map<String, String> childVersionIds = new LinkedHashMap<>();
        for (var child : children) {
            MediaArtifact artifact = (source.artifactId().equals(child.artifactId())
                    && source.version().value().equals(child.artifactVersion())
                    ? port.artifact(authenticated.tenantId(), authenticated.principalId(), sourceRef)
                    : port.artifact(authenticated.tenantId(), authenticated.principalId(), child.artifactId()))
                    .orElseThrow(() -> new IllegalArgumentException("child source unavailable"));
            verifyArtifactOwner(artifact, authenticated, child.artifactId(), "child");
            if (!artifact.version().value().equals(child.artifactVersion())
                    || !artifact.sha256().equals(child.artifactSha256())
                    || !artifact.expiresAt().isAfter(java.time.Instant.now())) {
                throw new IllegalArgumentException("child source version is stale");
            }
            childVersionIds.put(child.childKey(), artifact.versionId());
        }
        var unbound = new MultimodalOperationSpec(MultimodalOperationSpec.SPEC_VERSION,
                binding.getCapabilityRef(), binding.getOperationRef(), binding.getOperationVersion(),
                source.artifactId(), source.version().value(), source.sha256(), children, clock,
                bindArtifactVersions(operationPlan(binding, true, analysis), source, childVersionIds));
        var spec = parentProvider.map(unbound::withParentProvider).orElse(unbound);
        return new ProcessingJobRequest(binding.getRequestId(), authenticated.tenantId(), authenticated.principalId(),
                binding.getCorrelationId().isBlank() ? binding.getRequestId() : binding.getCorrelationId(),
                source.artifactId(), source.version().value(), JobType.MULTIMODAL, "",
                Map.of(MultimodalOperationSpec.PARAMETERS_KEY, spec.toParametersValue()), governanceFor(binding),
                binding.getOperationRef(), (long) binding.getOperationVersion());
    }

    MediaCanonicalOperationExecutor(
            MediaProcessingRuntimePort port, Duration operationDeadline, Duration pollInterval) {
        this(port, operationDeadline, pollInterval, PORT_CALL_WORKERS);
    }

    /** Package-private bounded-worker seam for deterministic saturation and cancellation tests. */
    MediaCanonicalOperationExecutor(
            MediaProcessingRuntimePort port,
            Duration operationDeadline,
            Duration pollInterval,
            ThreadPoolExecutor portCallWorkers) {
        this(port, operationDeadline, pollInterval, portCallWorkers, () -> { });
    }

    /** Package-private barrier seam for dispatch/deadline linearization tests. */
    MediaCanonicalOperationExecutor(
            MediaProcessingRuntimePort port,
            Duration operationDeadline,
            Duration pollInterval,
            ThreadPoolExecutor portCallWorkers,
            Runnable beforePortCallDispatch) {
        this.port = Objects.requireNonNull(port, "port");
        this.operationDeadline = Objects.requireNonNull(operationDeadline, "operationDeadline");
        this.pollInterval = Objects.requireNonNull(pollInterval, "pollInterval");
        this.portCallWorkers = Objects.requireNonNull(portCallWorkers, "portCallWorkers");
        this.beforePortCallDispatch = Objects.requireNonNull(beforePortCallDispatch, "beforePortCallDispatch");
        if (portCallWorkers.getQueue().remainingCapacity() == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("port call worker queue must be bounded");
        }
        if (operationDeadline.isZero() || operationDeadline.isNegative()) {
            throw new IllegalArgumentException("operation deadline must be positive");
        }
        if (pollInterval.isZero() || pollInterval.isNegative()) {
            throw new IllegalArgumentException("poll interval must be positive");
        }
    }

    /** A raw closure is never the operation; production dispatch requires the typed plan. */
    @Override
    public <T> T execute(CanonicalOperationBinding binding, String operationRef, Callable<T> action) {
        throw new UnsupportedOperationException(
                "Production multimodal execution requires a durable typed operation, not a callable");
    }

    @Override
    public <T> T execute(
            CanonicalOperationBinding binding,
            String operationRef,
            CanonicalOperation<T> operation,
            AuthenticatedPrincipal authenticated) throws Exception {
        Objects.requireNonNull(binding, "binding");
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(authenticated, "authenticated");
        if (binding.getOperationVersion() != 1
                || !Objects.equals(operationRef, binding.getOperationRef())) {
            throw new IllegalArgumentException(
                    "canonical target operation reference and version must match the validated binding");
        }
        OperationBudget budget = new OperationBudget(Context.current(), operationDeadline);
        CanonicalOperationPlan plan = Objects.requireNonNull(operation.plan(), "operation plan");
        if (plan.children().isEmpty()) {
            throw new IllegalArgumentException(
                    "canonical multimodal operation requires at least one modality child");
        }
        boolean crossModalOperation = isCanonicalCrossModalOperation(binding, operationRef);
        boolean declaresCrossModal = CROSS_MODAL_CAPABILITY_REF.equals(binding.getCapabilityRef())
                || CROSS_MODAL_OPERATION_REF.equals(binding.getOperationRef())
                || CROSS_MODAL_OPERATION_REF.equals(operationRef);
        if (declaresCrossModal && !crossModalOperation) {
            throw new IllegalArgumentException("canonical cross-modal operation binding is inconsistent");
        }
        if (!crossModalOperation && binding.hasAnalysisRequest()) {
            throw new IllegalArgumentException(
                    "analysis_request is only supported by the canonical cross-modal operation");
        }
        CanonicalAnalysisRequest crossModalRequest = null;
        if (crossModalOperation) {
            if (!CROSS_MODAL_CAPABILITY_REF.equals(plan.capabilityRef())) {
                throw new IllegalArgumentException(
                        "canonical cross-modal operation plan does not match its capability binding");
            }
            crossModalRequest = validateCrossModalRequest(binding);
        }
        // Resolve and version-check the caller's canonical source before ingesting any
        // inline child payload. Otherwise a stale/mismatched source binding can leave
        // durable child artifacts behind even though the parent operation is refused.
        MediaArtifact source = sourceArtifact(binding, authenticated, budget);
        MultimodalOperationSpec.SourceClockBinding sourceClock = sourceClockBinding(plan, source);
        var governance = governanceFor(binding);
        // Resolve every referenced child before the first inline upload. A missing later
        // reference must not leave earlier inline children durably ingested.
        List<MediaArtifact> referencedChildren = resolveReferencedChildren(plan, authenticated, budget);
        InlineUploadAttempt uploadAttempt = new InlineUploadAttempt();
        final ProcessingJobRequest jobRequest;
        try {
            Map<String, String> childVersionIds = new LinkedHashMap<>();
            List<MultimodalOperationSpec.ChildOperationSpec> children =
                    resolveChildren(plan, authenticated, referencedChildren, childVersionIds, uploadAttempt, budget);
            MultimodalOperationSpec spec = new MultimodalOperationSpec(
                    MultimodalOperationSpec.SPEC_VERSION,
                    plan.capabilityRef(),
                    operationRef,
                    binding.getOperationVersion(),
                    binding.getSourceArtifactId(),
                    source.version().value(),
                    source.sha256(),
                    children,
                    sourceClock,
                    crossModalOperation
                            ? bindArtifactVersions(operationPlan(binding, true, crossModalRequest), source, childVersionIds)
                            : operationPlan(binding, false, null));
            Map<String, Object> parameters = new LinkedHashMap<>();
            parameters.put(MultimodalOperationSpec.PARAMETERS_KEY, spec.toParametersValue());
            jobRequest = new ProcessingJobRequest(
                    binding.getRequestId(),
                    authenticated.tenantId(),
                    authenticated.principalId(),
                    binding.getCorrelationId().isBlank() ? binding.getRequestId() : binding.getCorrelationId(),
                    spec.sourceArtifactId(),
                    spec.sourceVersion(),
                    JobType.MULTIMODAL,
                    "",
                    parameters,
                    governance,
                    operationRef,
                    (long) binding.getOperationVersion());
        } catch (RuntimeException failureAfterUploadAttempt) {
            if (uploadAttempt.started.get()) {
                throw new CanonicalOperationUnknownException(null, failureAfterUploadAttempt);
            }
            throw failureAfterUploadAttempt;
        }
        // Before any inline upload, validation/refusal is provably effect-free. Once an
        // upload attempt starts, even parent-job rejection may leave a durable child
        // artifact; report UNKNOWN so callers do not blindly repeat the operation.
        final ProcessingJob submitted;
        try {
            submitted = portCall(budget, PortCallKind.SUBMIT, null, uploadAttempt.started.get(),
                    null, () -> port.submit(jobRequest, authenticated));
        } catch (MediaCapabilityNotAdmittedException | IllegalArgumentException provenNoEffect) {
            if (uploadAttempt.started.get()) {
                throw new CanonicalOperationUnknownException(null, provenNoEffect);
            }
            throw provenNoEffect;
        } catch (CanonicalOperationResourceExhaustedException saturated) {
            if (uploadAttempt.started.get()) {
                throw new CanonicalOperationUnknownException(null, saturated);
            }
            throw saturated;
        } catch (RuntimeException ambiguous) {
            throw new CanonicalOperationUnknownException(null, ambiguous);
        }
        // A submit acknowledgement is a durable effect boundary. Never use a
        // same-ID response for a different principal, source or operation as the
        // identity against which subsequent readback is validated.
        if (!matchesSubmittedRequest(jobRequest, submitted)) {
            throw new CanonicalOperationUnknownException(null);
        }
        LOG.debug("Multimodal operation submitted jobId={} requestId={}",
                submitted.jobId(), submitted.requestId());
        final CanonicalOperationOutcome outcome;
        try {
            if (crossModalOperation) {
                var snapshot = portCall(budget, PortCallKind.READBACK, submitted.jobId(), true, null,
                        () -> port.multimodalSnapshot(authenticated.tenantId(), authenticated.principalId(),
                                submitted.jobId()));
                if (snapshot.isEmpty() || !MultimodalOperationSpec.from(jobRequest).specDigest()
                        .equals(snapshot.orElseThrow().operationSpec().specDigest())) {
                    throw new CanonicalOperationUnknownException(submitted.jobId());
                }
            }
            outcome = awaitTerminal(authenticated, submitted, budget);
        } catch (CanonicalOperationUnknownException unknown) {
            throw unknown;
        } catch (RuntimeException postSubmit) {
            throw new CanonicalOperationUnknownException(submitted.jobId(), postSubmit);
        }
        if (outcome.status() == JobStatus.OUTCOME_UNKNOWN) {
            throw new CanonicalOperationUnknownException(submitted.jobId());
        }
        if (outcome.status() == JobStatus.FAILED || outcome.status() == JobStatus.CANCELLED) {
            return operation.fuse(new CanonicalOperationOutcome(
                    submitted.jobId(), outcome.status(), Map.of(), outcome.failureCode()));
        }
        if (!budget.isActive()) {
            throw new CanonicalOperationUnknownException(submitted.jobId());
        }
        requireCurrentParentSource(jobRequest, source, submitted, authenticated, budget);
        CanonicalOperationOutcome completed = CanonicalOperationOutcome.completed(
                submitted.jobId(), outcome.result());
        T fused = operation.fuse(completed);
        if (!budget.isActive()) {
            throw new CanonicalOperationUnknownException(submitted.jobId());
        }
        requireCurrentParentSource(jobRequest, source, submitted, authenticated, budget);
        return fused;
    }

    /** A completed job does not authorize disclosure after source rights have changed. */
    private void requireCurrentParentSource(ProcessingJobRequest request, MediaArtifact source,
            ProcessingJob job, AuthenticatedPrincipal actor, OperationBudget budget)
            throws CanonicalOperationUnknownException {
        try {
            var decision = portCall(budget, PortCallKind.READBACK, job.jobId(), true, null,
                    () -> port.resolveSourceAuthorization(actor.tenantId(), actor.principalId(),
                            source.artifactId(), source.version(), JobType.MULTIMODAL,
                            request.governanceContext().purpose(), actor));
            var evidence = decision == null ? null : decision.evidence();
            boolean allowed = decision != null && decision.status() == MediaSourceAuthorizationContracts.Status.ALLOWED
                    && evidence != null && evidence.currentAt(java.time.Clock.systemUTC())
                    && actor.tenantId().equals(evidence.tenantId())
                    && actor.principalId().equals(evidence.principalId())
                    && source.artifactId().equals(evidence.artifactId())
                    && source.versionId().equals(evidence.sourceVersionId())
                    && source.version().equals(evidence.sourceVersion())
                    && source.sha256().equals(evidence.sourceSha256())
                    && JobType.MULTIMODAL.name().equals(evidence.operation())
                    && request.governanceContext().purpose().equalsIgnoreCase(evidence.purpose())
                    && job.providerId().equals(evidence.providerId())
                    && (!CROSS_MODAL_OPERATION_REF.equals(request.canonicalTargetOperationRef())
                        || com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider.PROVIDER_VERSION
                                .equals(evidence.providerVersion()))
                    && evidence.useMode() == MediaSourceAuthorizationContracts.UseMode.PROCESSING
                    && evidence.processingBoundary() == com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary.LOCAL
                    && "local".equals(evidence.processingRegion())
                    && evidence.providerRetention() == com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention.NONE;
            if (!allowed || !source.expiresAt().isAfter(Instant.now())) {
                throw new CanonicalOperationUnknownException(job.jobId());
            }
        } catch (CanonicalOperationUnknownException unknown) {
            throw unknown;
        } catch (RuntimeException unavailable) {
            throw new CanonicalOperationUnknownException(job.jobId(), unavailable);
        }
    }

    private static boolean matchesSubmittedRequest(ProcessingJobRequest request, ProcessingJob job) {
        return job != null && request.requestId().equals(job.requestId())
                && request.tenantId().equals(job.tenantId()) && request.principalId().equals(job.principalId())
                && request.artifactId().equals(job.artifactId()) && request.jobType() == job.jobType()
                && request.expectedArtifactVersion().equals(job.expectedArtifactVersion())
                && (request.providerHint().isBlank() || request.providerHint().equals(job.providerId()))
                && job.requestFingerprint().matches("sha256:[0-9a-f]{64}")
                && Objects.equals(request.canonicalTargetOperationRef(), job.canonicalTargetOperationRef())
                && Objects.equals(request.canonicalTargetOperationVersion(), job.canonicalTargetOperationVersion());
    }

    private List<MediaArtifact> resolveReferencedChildren(
            CanonicalOperationPlan plan, AuthenticatedPrincipal authenticated, OperationBudget budget)
            throws CanonicalOperationUnknownException {
        List<MediaArtifact> referencedChildren = new ArrayList<>(plan.children().size());
        for (CanonicalChildSelection selection : plan.children()) {
            if (selection.inlineSource().length > 0) {
                referencedChildren.add(null);
            } else {
                MediaArtifact artifact = portCall(budget, PortCallKind.READ, null, false, null,
                        () -> port.artifact(authenticated.tenantId(), authenticated.principalId(),
                                selection.artifactId()))
                        .orElseThrow(() -> new IllegalArgumentException(
                                "multimodal child source artifact is unavailable: "
                                        + selection.artifactId()));
                verifyArtifactOwner(artifact, authenticated, selection.artifactId(), "child");
                referencedChildren.add(artifact);
            }
        }
        return referencedChildren;
    }

    private static boolean isCanonicalCrossModalOperation(
            CanonicalOperationBinding binding, String operationRef) {
        return CROSS_MODAL_CAPABILITY_REF.equals(binding.getCapabilityRef())
                && CROSS_MODAL_OPERATION_REF.equals(binding.getOperationRef())
                && CROSS_MODAL_OPERATION_REF.equals(operationRef);
    }

    /** Validates the exact PDP-1 cross-modal request before reading or uploading any artifact. */
    private static CanonicalAnalysisRequest validateCrossModalRequest(CanonicalOperationBinding binding) {
        if (!binding.getDimensionsList().isEmpty()) {
            throw new IllegalArgumentException(
                    "canonical cross-modal requests must use analysis_request, not legacy dimensions");
        }
        if (!binding.hasAnalysisRequest()) {
            throw new IllegalArgumentException("canonical cross-modal analysis_request is required");
        }
        CanonicalAnalysisRequest request = binding.getAnalysisRequest();
        validateCrossModalDimensions(request.getDimensionsList());
        if (!request.hasCriteria()) {
            throw new IllegalArgumentException("canonical cross-modal criteria are required");
        }
        CanonicalAnalysisCriteria criteria = request.getCriteria();
        validateReferenceList(criteria.getSubjectRefsList(), 1, 16, 384, "subjectRefs", true);
        validateReference(criteria.getAnalysisMethodRef(), 1, 256, "analysisMethodRef");
        validateReference(criteria.getProfileRef(), 1, 384, "profileRef");
        if (!CROSS_MODAL_CONFIGURATION_DIGEST_PATTERN.matcher(criteria.getConfigurationDigest()).matches()) {
            throw new IllegalArgumentException("cross-modal configurationDigest must be a SHA-256 reference");
        }
        validateReference(criteria.getPurposeRef(), 1, 256, "purposeRef");
        if (criteria.hasSourceTimeRangeRef()) {
            validateReference(criteria.getSourceTimeRangeRef(), 1, 384, "sourceTimeRangeRef");
        }
        if (criteria.hasRegionOrChannelRefs()) {
            validateReferenceList(criteria.getRegionOrChannelRefs().getValuesList(),
                    0, 64, 384, "regionOrChannelRefs", true);
        }
        if (criteria.hasUncertaintyPolicyRef()) {
            validateReference(criteria.getUncertaintyPolicyRef(), 1, 384, "uncertaintyPolicyRef");
        }
        if (request.hasTimeRange()) validateReference(request.getTimeRange(), 1, 256, "timeRange");
        if (request.hasPageSize() && (request.getPageSize() < 1 || request.getPageSize() > 100)) {
            throw new IllegalArgumentException("cross-modal pageSize must be between 1 and 100");
        }
        if (request.hasPageToken()) validateReference(request.getPageToken(), 1, 512, "pageToken");
        return request;
    }

    private static List<String> validateCrossModalDimensions(List<String> dimensions) {
        if (dimensions.isEmpty() || dimensions.size() > MAX_CROSS_MODAL_DIMENSIONS) {
            throw new IllegalArgumentException(
                    "cross-modal dimensions must contain between 1 and "
                            + MAX_CROSS_MODAL_DIMENSIONS + " entries");
        }
        for (String dimension : dimensions) {
            if (dimension == null || dimension.isEmpty()
                    || dimension.length() > MAX_CROSS_MODAL_DIMENSION_LENGTH
                    || !CROSS_MODAL_DIMENSION_PATTERN.matcher(dimension).matches()) {
                throw new IllegalArgumentException("cross-modal dimension reference is malformed");
            }
        }
        // The canonical input schema does not declare uniqueItems; preserve the supplied
        // order and duplicates exactly so the durable request fingerprint is faithful.
        return List.copyOf(dimensions);
    }

    private static void validateReferenceList(
            List<String> values, int minItems, int maxItems, int maxLength, String name, boolean unique) {
        if (values.size() < minItems || values.size() > maxItems) {
            throw new IllegalArgumentException(name + " must contain between " + minItems + " and " + maxItems
                    + " entries");
        }
        java.util.Set<String> seen = unique ? new java.util.HashSet<>() : null;
        for (String value : values) {
            validateReference(value, 1, maxLength, name);
            if (unique && !seen.add(value)) {
                throw new IllegalArgumentException(name + " must not contain duplicate references");
            }
        }
    }

    private static void validateReference(String value, int minLength, int maxLength, String name) {
        if (value == null || value.length() < minLength || value.length() > maxLength) {
            throw new IllegalArgumentException(name + " is outside its declared length bounds");
        }
    }

    private static Map<String, Object> operationPlan(
            CanonicalOperationBinding binding, boolean crossModalOperation, CanonicalAnalysisRequest request) {
        if (!crossModalOperation) return Map.of("purpose", binding.getPurpose());
        Objects.requireNonNull(request, "request");
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("purpose", binding.getPurpose());
        Map<String, Object> analysisRequest = new LinkedHashMap<>();
        analysisRequest.put("dimensions", List.copyOf(request.getDimensionsList()));
        if (request.hasTimeRange()) analysisRequest.put("timeRange", request.getTimeRange());
        if (request.hasPageSize()) analysisRequest.put("pageSize", request.getPageSize());
        if (request.hasPageToken()) analysisRequest.put("pageToken", request.getPageToken());
        CanonicalAnalysisCriteria criteria = request.getCriteria();
        Map<String, Object> encodedCriteria = new LinkedHashMap<>();
        encodedCriteria.put("subjectRefs", List.copyOf(criteria.getSubjectRefsList()));
        encodedCriteria.put("analysisMethodRef", criteria.getAnalysisMethodRef());
        encodedCriteria.put("profileRef", criteria.getProfileRef());
        encodedCriteria.put("configurationDigest", criteria.getConfigurationDigest());
        encodedCriteria.put("purposeRef", criteria.getPurposeRef());
        if (criteria.hasSourceTimeRangeRef()) {
            encodedCriteria.put("sourceTimeRangeRef", criteria.getSourceTimeRangeRef());
        }
        if (criteria.hasRegionOrChannelRefs()) {
            encodedCriteria.put("regionOrChannelRefs", List.copyOf(criteria.getRegionOrChannelRefs().getValuesList()));
        }
        if (criteria.hasUncertaintyPolicyRef()) {
            encodedCriteria.put("uncertaintyPolicyRef", criteria.getUncertaintyPolicyRef());
        }
        analysisRequest.put("criteria", Map.copyOf(encodedCriteria));
        plan.put("analysisRequest", Map.copyOf(analysisRequest));
        return Map.copyOf(plan);
    }

    private List<MultimodalOperationSpec.ChildOperationSpec> resolveChildren(
            CanonicalOperationPlan plan, AuthenticatedPrincipal authenticated,
            List<MediaArtifact> referencedChildren, Map<String, String> childVersionIds,
            InlineUploadAttempt uploadAttempt, OperationBudget budget)
            throws CanonicalOperationUnknownException {
        List<MultimodalOperationSpec.ChildOperationSpec> children =
                new ArrayList<>(plan.children().size());
        for (int index = 0; index < plan.children().size(); index++) {
            CanonicalChildSelection selection = plan.children().get(index);
            MediaArtifact artifact = selection.inlineSource().length > 0
                    ? ingest(selection, authenticated, uploadAttempt, budget)
                    : referencedChildren.get(index);
            childVersionIds.put(selection.childKey(), artifact.versionId());
            children.add(new MultimodalOperationSpec.ChildOperationSpec(
                    selection.childKey(), selection.jobType(), artifact.artifactId(),
                    artifact.version().value(), artifact.sha256(),
                    selection.providerHint(), selection.parameters()));
        }
        return children;
    }

    /** Bind owner-issued version identities as well as the legacy content selectors. */
    private static Map<String, Object> bindArtifactVersions(Map<String, Object> plan,
            MediaArtifact source, Map<String, String> childVersionIds) {
        Map<String, Object> bound = new LinkedHashMap<>(plan);
        bound.put("sourceVersionId", source.versionId());
        bound.put("childVersionIds", Map.copyOf(childVersionIds));
        return Map.copyOf(bound);
    }

    /**
     * Ingests an inline payload through the canonical authenticated artifact upload path.
     * The deterministic upload idempotency key incorporates the content digest.
     * An ambiguous upload still requires reconciliation before retry; this key
     * alone does not establish a parent operation or its outcome.
     */
    private MediaArtifact ingest(CanonicalChildSelection selection, AuthenticatedPrincipal authenticated,
                                 InlineUploadAttempt uploadAttempt, OperationBudget budget)
            throws CanonicalOperationUnknownException {
        budget.requireActive(PortCallKind.EFFECT, null, uploadAttempt.started.get());
        byte[] bytes = selection.inlineSource();
        String sha256 = sha256Hex(bytes);
        Map<String, Object> metadata = Map.of("purpose", "multimodal-operation-ingest");
        UploadRequest uploadRequest = new UploadRequest(
                authenticated.tenantId(), authenticated.principalId(),
                selection.childKey() + "-source", selection.inlineContentType(),
                bytes.length, sha256, "CONFIDENTIAL", UPLOAD_RETENTION, metadata);
        String idempotencyKey = "mm-upload:" + sha256;
        // Each call marks the upload as started at the worker dispatch boundary. Once any
        // upload call starts, cancellation/deadline requires reconciliation before replay.
        UploadSession session = portCall(budget, PortCallKind.EFFECT, null,
                uploadAttempt.started.get(), () -> uploadAttempt.started.set(true),
                () -> port.beginUpload(uploadRequest, idempotencyKey, authenticated));
        verifyUploadSessionBinding(uploadRequest, session);
        if (session.status() == com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.COMPLETED
                || session.status() == com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.FINALIZING) {
            if (session.bytesReceived() != uploadRequest.expectedSizeBytes()) {
                throw new IllegalStateException("Finalized inline upload has an incomplete byte count");
            }
            String completedUploadId = session.uploadId();
            // COMPLETED returns the existing exact artifact. FINALIZING is also
            // reconciled through the store's finalization path: local stores can finish
            // its durable manifest immediately, while PostgreSQL/S3 only reclaim a
            // stale finalization lease and otherwise fail closed as UNKNOWN.
            MediaArtifact artifact = portCall(budget, PortCallKind.EFFECT, null,
                    uploadAttempt.started.get(), null,
                    () -> port.completeUpload(authenticated, completedUploadId));
            verifyCompletedUploadArtifact(uploadRequest, artifact);
            return artifact;
        }
        if (session.status() != com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.OPEN) {
            throw new IllegalStateException("Inline upload replay is not in an open or completed state");
        }
        int chunks = Math.max(1, (bytes.length + UPLOAD_CHUNK_BYTES - 1) / UPLOAD_CHUNK_BYTES);
        for (int index = 0; index < chunks; index++) {
            int offset = index * UPLOAD_CHUNK_BYTES;
            int length = Math.min(UPLOAD_CHUNK_BYTES, bytes.length - offset);
            int chunkIndex = index;
            byte[] chunk = java.util.Arrays.copyOfRange(bytes, offset, offset + length);
            UploadSession priorSession = session;
            session = portCall(budget, PortCallKind.EFFECT, null,
                    uploadAttempt.started.get(), () -> uploadAttempt.started.set(true),
                    () -> port.appendUploadChunk(authenticated, priorSession.uploadId(), chunkIndex, chunk));
        }
        UploadSession completedSession = session;
        MediaArtifact artifact = portCall(budget, PortCallKind.EFFECT, null, uploadAttempt.started.get(),
                () -> uploadAttempt.started.set(true),
                () -> port.completeUpload(authenticated, completedSession.uploadId()));
        verifyCompletedUploadArtifact(uploadRequest, artifact);
        return artifact;
    }

    private static void verifyUploadSessionBinding(UploadRequest request, UploadSession session) {
        if (!session.tenantId().equals(request.tenantId())
                || !session.principalId().equals(request.principalId())
                || !session.fileName().equals(request.fileName())
                || !session.contentType().equals(request.contentType())
                || session.expectedSizeBytes() != request.expectedSizeBytes()
                || !session.expectedSha256().equals(request.expectedSha256())
                || !session.classification().equals(request.classification())
                || !session.metadata().equals(request.metadata())) {
            throw new IllegalStateException("Inline upload session does not match its requested source binding");
        }
    }

    private static void verifyCompletedUploadArtifact(UploadRequest request, MediaArtifact artifact) {
        if (!artifact.tenantId().equals(request.tenantId())
                || !artifact.principalId().equals(request.principalId())
                || !artifact.contentType().equals(request.contentType())
                || artifact.sizeBytes() != request.expectedSizeBytes()
                || !artifact.sha256().equals(request.expectedSha256())
                || !artifact.classification().equals(request.classification())
                || !artifact.purpose().equals(String.valueOf(request.metadata().get("purpose")))) {
            throw new IllegalStateException("Completed inline artifact does not match its requested source binding");
        }
    }

    private static final class InlineUploadAttempt {
        private final AtomicBoolean started = new AtomicBoolean();
    }

    private MediaArtifact sourceArtifact(
            CanonicalOperationBinding binding, AuthenticatedPrincipal authenticated, OperationBudget budget)
            throws CanonicalOperationUnknownException {
        MediaArtifact source = portCall(budget, PortCallKind.READ, null, false, null,
                () -> port.artifact(authenticated.tenantId(), authenticated.principalId(),
                        binding.getSourceArtifactId()))
                .orElseThrow(() -> new IllegalArgumentException(
                        "multimodal source artifact is unavailable: " + binding.getSourceArtifactId()));
        verifyArtifactOwner(source, authenticated, binding.getSourceArtifactId(), "source");
        if (!source.versionId().equals(binding.getSourceVersionId())) {
            throw new IllegalArgumentException(
                    "multimodal source artifact version does not match the operation binding");
        }
        return source;
    }

    private static void verifyArtifactOwner(
            MediaArtifact artifact, AuthenticatedPrincipal authenticated, String expectedArtifactId, String role) {
        if (!artifact.tenantId().equals(authenticated.tenantId())
                || !artifact.principalId().equals(authenticated.principalId())
                || !artifact.artifactId().equals(expectedArtifactId)) {
            throw new IllegalArgumentException(
                    "multimodal " + role + " artifact readback does not match authenticated owner and requested identity");
        }
    }

    /**
     * Binds the operation to the source clock declared by the immutable artifact's own
     * metadata — never to caller-supplied fields. A declared but malformed clock fails
     * closed; an artifact without a declared clock leaves the binding to the plan seam
     * (null in production) and grounding stays {@code SYNC_UNDETERMINED}.
     */
    private static MultimodalOperationSpec.SourceClockBinding sourceClockBinding(
            CanonicalOperationPlan plan, MediaArtifact source) {
        Map<String, Object> metadata = source.metadata();
        Object evidenceRef = metadata.get("sourceClockMappingEvidenceRef");
        Object ticksPerSecond = metadata.get("sourceClockTicksPerSecond");
        boolean clockMetadataDeclared = metadata.containsKey("sourceClockMappingEvidenceRef")
                || metadata.containsKey("sourceClockTicksPerSecond")
                || metadata.containsKey("sourceClockId")
                || metadata.containsKey("sourceClockEpochOffsetTicks")
                || metadata.containsKey("sourceDurationTicks");
        if (!clockMetadataDeclared) {
            return plan.sourceClock();
        }
        if (!(evidenceRef instanceof String ref) || ref.isBlank()) {
            throw new IllegalArgumentException(
                    "source artifact clock mapping evidence is missing or malformed");
        }
        long ticks = positiveMetadataLong(ticksPerSecond, "sourceClockTicksPerSecond");
        Object clockIdValue = metadata.get("sourceClockId");
        String clockId = clockIdValue == null && !metadata.containsKey("sourceClockId")
                ? "" : requiredMetadataString(clockIdValue, "sourceClockId");
        long epochOffset = metadata.containsKey("sourceClockEpochOffsetTicks")
                ? nonnegativeMetadataLong(
                        metadata.get("sourceClockEpochOffsetTicks"), "sourceClockEpochOffsetTicks")
                : 0;
        long duration = metadata.containsKey("sourceDurationTicks")
                ? nonnegativeMetadataLong(metadata.get("sourceDurationTicks"), "sourceDurationTicks")
                : 0;
        return new MultimodalOperationSpec.SourceClockBinding(
                ref, ticks, epochOffset, clockId, duration);
    }

    private static String requiredMetadataString(Object value, String field) {
        if (!(value instanceof String text) || text.isBlank()) {
            throw new IllegalArgumentException("source artifact " + field + " is malformed");
        }
        return text;
    }

    private static long positiveMetadataLong(Object value, String field) {
        long parsed = nonnegativeMetadataLong(value, field);
        if (parsed < 1) {
            throw new IllegalArgumentException("source artifact " + field + " is malformed");
        }
        return parsed;
    }

    private static long nonnegativeMetadataLong(Object value, String field) {
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())
                || number.doubleValue() != Math.rint(number.doubleValue())
                || number.doubleValue() < 0
                || number.doubleValue() > 9_007_199_254_740_991d) {
            throw new IllegalArgumentException("source artifact " + field + " is malformed");
        }
        return number.longValue();
    }

    /**
     * Bounded gateway await: polls the durable job readback until a terminal state or the
     * deadline. A timeout is UNKNOWN, and the caller retains the stable job identity for
     * later exact reconciliation — the response is never fabricated.
     */
    private CanonicalOperationOutcome awaitTerminal(
            AuthenticatedPrincipal authenticated, ProcessingJob submitted, OperationBudget budget)
            throws CanonicalOperationUnknownException {
        String jobId = submitted.jobId();
        while (true) {
            if (!budget.isActive()) return CanonicalOperationOutcome.unknown(jobId);
            ProcessingJob current = portCall(budget, PortCallKind.READBACK, jobId, false, null,
                    () -> port.job(authenticated.tenantId(), authenticated.principalId(), jobId))
                    .orElseThrow(() -> new IllegalStateException(
                            "multimodal parent job is not readable by its principal"));
            if (!budget.isActive() || !jobId.equals(current.jobId())
                    || !authenticated.tenantId().equals(current.tenantId())
                    || !authenticated.principalId().equals(current.principalId())
                    || !submitted.requestId().equals(current.requestId())
                    || !submitted.artifactId().equals(current.artifactId())
                    || !Objects.equals(submitted.expectedArtifactVersion(), current.expectedArtifactVersion())
                    || !Objects.equals(submitted.requestFingerprint(), current.requestFingerprint())
                    || submitted.jobType() != current.jobType()
                    || !Objects.equals(submitted.canonicalTargetOperationRef(), current.canonicalTargetOperationRef())
                    || !Objects.equals(submitted.canonicalTargetOperationVersion(), current.canonicalTargetOperationVersion())) {
                return CanonicalOperationOutcome.unknown(jobId);
            }
            switch (current.status()) {
                case COMPLETED:
                    return CanonicalOperationOutcome.completed(jobId, current.result());
                case FAILED:
                case CANCELLED:
                    return new CanonicalOperationOutcome(
                            jobId, current.status(), Map.of(), current.failureCode());
                case OUTCOME_UNKNOWN:
                    return CanonicalOperationOutcome.unknown(jobId);
                default:
                    break;
            }
            long remainingNanos = budget.remainingNanos();
            if (remainingNanos <= 0) {
                return CanonicalOperationOutcome.unknown(jobId);
            }
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(safeToNanos(pollInterval), remainingNanos));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new CanonicalOperationUnknownException(jobId, interrupted);
            }
        }
    }

    /**
     * Calls a synchronous runtime-port method away from the gRPC caller thread. The caller
     * stops waiting at the effective deadline even when an implementation ignores interrupt;
     * such a late result is never observed as the operation's success.
     */
    private <T> T portCall(
            OperationBudget budget,
            PortCallKind kind,
            String jobId,
            boolean priorEffectStarted,
            Runnable onDispatch,
            Callable<T> action) throws CanonicalOperationUnknownException {
        budget.requireActive(kind, jobId, priorEffectStarted);
        PortCallDispatchGate dispatchGate = new PortCallDispatchGate();
        final Future<T> future;
        try {
            future = portCallWorkers.submit(budget.context.wrap(() -> {
                if (!budget.isActive()) {
                    dispatchGate.closeBeforeDispatch();
                    throwCallOutcome(budget.context, kind, jobId,
                            dispatchGate.dispatched(), priorEffectStarted, null);
                }
                beforePortCallDispatch.run();
                if (!dispatchGate.tryDispatch()) {
                    throwCallOutcome(budget.context, kind, jobId,
                            dispatchGate.dispatched(), priorEffectStarted, null);
                }
                if (onDispatch != null) onDispatch.run();
                return action.call();
            }));
        } catch (RejectedExecutionException saturated) {
            if (kind == PortCallKind.READBACK || priorEffectStarted) {
                throw new CanonicalOperationUnknownException(jobId, saturated);
            }
            throw new CanonicalOperationResourceExhaustedException(saturated);
        }

        Context.CancellationListener cancelChild = ignored -> {
            cancelPortCall(future, dispatchGate);
        };
        budget.context.addListener(cancelChild, Runnable::run);
        try {
            long remainingNanos = budget.remainingNanos();
            if (remainingNanos <= 0) {
                cancelPortCall(future, dispatchGate);
                throwCallOutcome(budget.context, kind, jobId,
                        dispatchGate.dispatched(), priorEffectStarted, null);
            }
            T value = future.get(remainingNanos, TimeUnit.NANOSECONDS);
            if (!budget.isActive()) {
                cancelPortCall(future, dispatchGate);
                throwCallOutcome(budget.context, kind, jobId,
                        dispatchGate.dispatched(), priorEffectStarted, null);
            }
            return value;
        } catch (TimeoutException | CancellationException expired) {
            cancelPortCall(future, dispatchGate);
            throwCallOutcome(budget.context, kind, jobId,
                    dispatchGate.dispatched(), priorEffectStarted, expired);
            throw new AssertionError("unreachable");
        } catch (InterruptedException interrupted) {
            cancelPortCall(future, dispatchGate);
            Thread.currentThread().interrupt();
            throwCallOutcome(budget.context, kind, jobId,
                    dispatchGate.dispatched(), priorEffectStarted, interrupted);
            throw new AssertionError("unreachable");
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause() == null ? failed : failed.getCause();
            if (!budget.isActive()) {
                dispatchGate.closeBeforeDispatch();
                throwCallOutcome(budget.context, kind, jobId,
                        dispatchGate.dispatched(), priorEffectStarted, cause);
            }
            if (kind == PortCallKind.SUBMIT
                    && cause instanceof MediaCapabilityNotAdmittedException notAdmitted
                    && !priorEffectStarted) {
                throw notAdmitted;
            }
            if (kind == PortCallKind.SUBMIT
                    && cause instanceof IllegalArgumentException invalid && !priorEffectStarted) {
                throw invalid;
            }
            if (kind == PortCallKind.READBACK || kind == PortCallKind.SUBMIT
                    && (dispatchGate.dispatched() || priorEffectStarted)
                    || kind == PortCallKind.EFFECT
                    && (dispatchGate.dispatched() || priorEffectStarted)) {
                throw new CanonicalOperationUnknownException(jobId, cause);
            }
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("Multimodal runtime port call failed", cause);
        } finally {
            budget.context.removeListener(cancelChild);
        }
    }

    /**
     * Cancels a port-call task and immediately removes it only when cancellation won
     * before dispatch. A started callable keeps its worker slot until it actually exits;
     * interrupting it is not treated as proof that native or blocked work stopped.
     */
    private void cancelPortCall(Future<?> future, PortCallDispatchGate dispatchGate) {
        boolean cancelledBeforeDispatch = dispatchGate.closeBeforeDispatch();
        future.cancel(true);
        if (cancelledBeforeDispatch && future instanceof Runnable queuedTask) {
            portCallWorkers.remove(queuedTask);
        }
    }

    private static void throwCallOutcome(
            Context context, PortCallKind kind, String jobId,
            boolean dispatched, boolean priorEffectStarted, Throwable cause)
            throws CanonicalOperationUnknownException {
        if (kind == PortCallKind.READBACK || kind == PortCallKind.SUBMIT
                && (dispatched || priorEffectStarted)
                || kind == PortCallKind.EFFECT
                && (dispatched || priorEffectStarted)) {
            throw new CanonicalOperationUnknownException(jobId, cause);
        }
        if (context.isCancelled()
                && (context.getDeadline() == null || !context.getDeadline().isExpired())) {
            throw new CanonicalOperationCancelledException(cause);
        }
        throw new CanonicalOperationDeadlineExceededException(cause);
    }

    private enum PortCallKind { READ, EFFECT, SUBMIT, READBACK }

    /** Linearizes an observed timeout or cancellation against starting a port call. */
    static final class PortCallDispatchGate {
        private static final int WAITING = 0;
        private static final int DISPATCHED = 1;
        private static final int CLOSED = 2;
        private final AtomicInteger state = new AtomicInteger(WAITING);

        boolean tryDispatch() {
            return state.compareAndSet(WAITING, DISPATCHED);
        }

        boolean closeBeforeDispatch() {
            return state.compareAndSet(WAITING, CLOSED);
        }

        boolean dispatched() {
            return state.get() == DISPATCHED;
        }
    }

    private static final class OperationBudget {
        private final Context context;
        private final long operationBudgetNanos;
        private final long startedNanos;

        private OperationBudget(Context context, Duration operationDeadline) {
            this.context = context;
            this.operationBudgetNanos = safeToNanos(operationDeadline);
            this.startedNanos = System.nanoTime();
        }

        private long remainingNanos() {
            long remaining = operationBudgetNanos - (System.nanoTime() - startedNanos);
            if (context.getDeadline() != null) {
                remaining = Math.min(remaining, context.getDeadline().timeRemaining(TimeUnit.NANOSECONDS));
            }
            return remaining;
        }

        private boolean isActive() {
            return !context.isCancelled() && remainingNanos() > 0;
        }

        private void requireActive(PortCallKind kind, String jobId, boolean priorEffectStarted)
                throws CanonicalOperationUnknownException {
            if (!isActive()) throwCallOutcome(context, kind, jobId, false, priorEffectStarted, null);
        }
    }

    private static long safeToNanos(Duration duration) {
        try {
            return duration.toNanos();
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }

    private static ThreadPoolExecutor createPortCallWorkers() {
        int threads = Math.max(2, Math.min(MAX_PORT_CALL_WORKERS,
                Runtime.getRuntime().availableProcessors()));
        AtomicInteger threadNumber = new AtomicInteger();
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable,
                    "media-multimodal-port-" + threadNumber.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        return new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(PORT_CALL_QUEUE_CAPACITY), threadFactory,
                new ThreadPoolExecutor.AbortPolicy());
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext
            governanceFor(CanonicalOperationBinding binding) {
        return new com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext(
                "", binding.getPurpose(),
                com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification.CONFIDENTIAL,
                "unspecified", java.util.Set.of(), false, "service-default", false, false, "",
                com.ghatana.media.runtime.MediaRuntimeContracts.BiometricSensitivity.NONE,
                com.ghatana.media.runtime.MediaRuntimeContracts.AutomationRisk.ASSISTIVE);
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}

/** The parent job exists durably but its outcome cannot be established within the bound. */
final class CanonicalOperationUnknownException extends Exception {
    private final String jobId;
    CanonicalOperationUnknownException(String jobId) {
        this(jobId, null);
    }
    CanonicalOperationUnknownException(String jobId, Throwable cause) {
        super("MULTIMODAL_OPERATION_OUTCOME_UNKNOWN"
                + (jobId == null ? "" : " jobId=" + jobId)
                + (jobId == null
                        ? ": a durable upload or operation effect may have started; reconcile when possible"
                        : ": reconcile by exact job identity")
                + "; do not resubmit blindly", cause);
        this.jobId = jobId;
    }
    String jobId() { return jobId; }
}

/** Known no-effect deadline/cancellation result emitted only before an effect can start. */
final class CanonicalOperationDeadlineExceededException extends StatusRuntimeException {
    CanonicalOperationDeadlineExceededException() {
        this(null);
    }

    CanonicalOperationDeadlineExceededException(Throwable cause) {
        super(Status.DEADLINE_EXCEEDED
                .withDescription("MULTIMODAL_OPERATION_DEADLINE_EXCEEDED")
                .withCause(cause));
    }
}

/** Known no-effect caller cancellation emitted only when cancellation wins before dispatch. */
final class CanonicalOperationCancelledException extends StatusRuntimeException {
    CanonicalOperationCancelledException(Throwable cause) {
        super(Status.CANCELLED
                .withDescription("MULTIMODAL_OPERATION_CANCELLED_BEFORE_DISPATCH")
                .withCause(cause));
    }
}

/** Local bounded-worker saturation before a runtime-port call starts. */
final class CanonicalOperationResourceExhaustedException extends StatusRuntimeException {
    CanonicalOperationResourceExhaustedException(Throwable cause) {
        super(Status.RESOURCE_EXHAUSTED
                .withDescription("MULTIMODAL_PORT_CAPACITY_UNAVAILABLE")
                .withCause(cause));
    }
}
