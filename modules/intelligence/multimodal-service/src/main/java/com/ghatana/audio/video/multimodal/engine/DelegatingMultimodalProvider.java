package com.ghatana.audio.video.multimodal.engine;

import com.ghatana.media.runtime.MediaRuntimeContracts.Cancellation;
import com.ghatana.media.runtime.MediaRuntimeContracts.CancellationOutcome;
import com.ghatana.media.runtime.MediaRuntimeContracts.ChildCleanupContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ChildCleanupTrigger;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaChildJobDispatcher;
import com.ghatana.media.runtime.MediaRuntimeContracts.ParentCancellationContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultPublisher;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext.MonotonicDeadline;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptIdentity;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptObservation;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptQuery;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderObservation;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderSubmission;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobAttemptStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Canonical multimodal provider: composes an admitted multimodal operation out of
 * independently authorized child STT and Vision jobs executed through the runtime's own
 * job/attempt/fence/outbox path.
 *
 * <p>The provider never executes a modality model itself and never trusts an in-memory
 * callback registry. For each fenced attempt it reconstructs the durable
 * {@link MultimodalOperationSpec} (from the admitted request parameters or the persisted
 * operation snapshot on reconciliation), derives deterministic per-child request ids,
 * submits each child through the authenticated {@link MediaChildJobDispatcher}, and
 * awaits child terminal states on its own bounded scheduler — never blocking a Media
 * attempt worker. Ambiguous child or parent outcomes produce
 * {@link AttemptFinality#UNKNOWN}; child receipts are consulted before any finality is
 * claimed, and no family aggregate {@code PARTIAL} can masquerade as success.</p>
 *
 * @doc.type class
 * @doc.purpose Multimodal composition provider over canonical Media child jobs
 * @doc.layer product
 * @doc.pattern Provider, Composition
 */
public final class DelegatingMultimodalProvider implements MediaProcessingProvider {
    public static final String PROVIDER_VERSION = "multimodal-delegating-v1";
    private static final Logger LOG = LoggerFactory.getLogger(DelegatingMultimodalProvider.class);
    private static final Duration DEFAULT_OPERATION_DEADLINE = Duration.ofMinutes(4);
    private static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(250);
    private static final int MAX_IN_FLIGHT_OPERATIONS = 64;
    private static final int COMPLETION_WORKERS = 4;
    private static final int MAX_OBSERVATION_RESULT_CHARS = 8_192;
    private static final String CROSS_MODAL_CAPABILITY_REF = "media.multimodal.analyze.cross-modal";
    private static final String CROSS_MODAL_OPERATION_REF =
            "media.operation.capability.media-multimodal-analyze-cross-modal";
    /** Canonical child job types this orchestrator can fan out to. */
    private static final Set<JobType> DELEGATED_CHILDREN =
            Set.of(JobType.SPEECH_TO_TEXT, JobType.VISION);

    private final SourceGroundedCrossModalResultPublisher resultPublisher;
    private final ScheduledExecutorService scheduler;
    private final boolean ownsScheduler;
    private final Duration operationDeadline;
    private final Duration pollInterval;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Semaphore inFlight = new Semaphore(MAX_IN_FLIGHT_OPERATIONS);

    /** ServiceLoader composition. */
    public DelegatingMultimodalProvider() {
        this(newScheduler(), true, DEFAULT_OPERATION_DEADLINE, DEFAULT_POLL_INTERVAL);
    }

    /** Explicit host wiring only. ServiceLoader has no PXD-239 analysis or publication authority. */
    public DelegatingMultimodalProvider(SourceGroundedCrossModalResultPublisher publisher) {
        this(newScheduler(), true, DEFAULT_OPERATION_DEADLINE, DEFAULT_POLL_INTERVAL,
                Objects.requireNonNull(publisher, "publisher"));
    }

    DelegatingMultimodalProvider(
            ScheduledExecutorService scheduler,
            boolean ownsScheduler,
            Duration operationDeadline,
            Duration pollInterval) {
        this(scheduler, ownsScheduler, operationDeadline, pollInterval, null);
    }

    private DelegatingMultimodalProvider(ScheduledExecutorService scheduler, boolean ownsScheduler,
            Duration operationDeadline, Duration pollInterval, SourceGroundedCrossModalResultPublisher publisher) {
        this.resultPublisher = publisher;
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.ownsScheduler = ownsScheduler;
        this.operationDeadline = Objects.requireNonNull(operationDeadline, "operationDeadline");
        this.pollInterval = Objects.requireNonNull(pollInterval, "pollInterval");
        if (operationDeadline.isZero() || operationDeadline.isNegative()
                || pollInterval.isZero() || pollInterval.isNegative()
                || pollInterval.compareTo(operationDeadline) >= 0) {
            throw new IllegalArgumentException("multimodal polling bounds are invalid");
        }
    }

    /** Test seam: deterministic single-thread scheduler and short bounds. */
    static DelegatingMultimodalProvider forTesting(
            ScheduledExecutorService scheduler, Duration operationDeadline, Duration pollInterval) {
        return new DelegatingMultimodalProvider(scheduler, false, operationDeadline, pollInterval);
    }

    private static ScheduledExecutorService newScheduler() {
        return Executors.newScheduledThreadPool(COMPLETION_WORKERS, task -> {
            Thread thread = new Thread(task, "media-mm-child-completion");
            thread.setDaemon(true);
            return thread;
        });
    }

    @Override public String providerId() { return MultimodalOperationSpec.LOCAL_DELEGATING_PROVIDER_ID; }
    @Override public String providerVersion() { return PROVIDER_VERSION; }
    @Override public String modelVersion(JobType modality) { return providerVersion(); }
    @Override public Set<JobType> capabilities() { return Set.of(JobType.MULTIMODAL); }
    @Override public boolean ready() { return !closed.get(); }
    /**
     * Usable STT and Vision children make local composition possible, but do not
     * qualify the multimodal operation itself. This provider has no owner-bound
     * multimodal capability profile or qualification evidence, so production
     * admission remains closed even when every delegated child is available.
     */
    @Override public boolean productionEligible() {
        return resultPublisher != null && resultPublisher.productionEligible();
    }

    @Override public List<com.ghatana.media.runtime.MediaModalityContracts.CapabilityProfile> capabilityProfiles() {
        return resultPublisher == null ? List.of() : resultPublisher.capabilityProfiles();
    }

    /** Only an explicitly composed publisher can resolve current cross-modal qualification. */
    public boolean admits(ProcessingJobRequest request,
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact source,
            com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal actor,
            java.time.Instant now) {
        return resultPublisher != null && !closed.get()
                && resultPublisher.admits(request, source, providerId(), providerVersion(), actor, now);
    }
    @Override public Set<JobType> delegatedCapabilities() { return DELEGATED_CHILDREN; }
    @Override public int priority() { return 0; }
    @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
    @Override public String processingRegion() { return "local"; }
    @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }

    @Override
    public Optional<ProviderAttemptIdentity> prepareAttemptIdentity(
            ProcessingJobRequest request,
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact artifact,
            ProviderAttemptContext attempt) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(artifact, "artifact");
        Objects.requireNonNull(attempt, "attempt");
        if (request.jobType() != JobType.MULTIMODAL
                || !request.tenantId().equals(attempt.tenantId())
                || !request.requestId().equals(attempt.requestId())
                || !request.tenantId().equals(artifact.tenantId())
                || !request.principalId().equals(artifact.principalId())) {
            return Optional.empty();
        }
        try {
            if (!MultimodalOperationSpec.from(request).matchesRequest(request, artifact)) {
                return Optional.empty();
            }
        } catch (RuntimeException malformedOrAbsentSpec) {
            return Optional.empty();
        }
        String operationId = operationId(attempt);
        return Optional.of(new ProviderAttemptIdentity(operationId, digest(operationId + ":attempt-receipt")));
    }

    @Override
    public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
        // Non-durable path (no persisted attempt): run the same orchestration and surface
        // the fused result map; finality is recorded by the caller.
        return orchestrate(context, null)
                .thenApply(outcome -> outcome.finality() == AttemptFinality.SUCCEEDED
                        ? outcome.result()
                        : Map.<String, Object>of());
    }

    @Override
    public CompletableFuture<ProviderSubmission> processAttempt(
            ProcessingContext context, ProviderAttemptContext attempt) {
        Objects.requireNonNull(attempt, "attempt");
        return orchestrate(context, attempt)
                .thenApply(outcome -> submissionFor(context, attempt, outcome));
    }

    /**
     * The operation can request cancellation, but cannot synchronously prove that every
     * durable child effect has stopped. The runtime signals the attempt cancellation token
     * only after persisting the parent request; the in-flight poll then requests child
     * cancellation through its attempt-bound dispatcher. Each child's durable record stays
     * the authority for child finality, so the parent remains pending/unknown meanwhile.
     */
    @Override
    public CancellationOutcome cancel(
            String tenantId, String principalId, String correlationId, String jobId) {
        return CancellationOutcome.REQUESTED_UNCONFIRMED;
    }

    @Override
    public Optional<ProviderObservation> reconcileAttempt(
            String tenantId, String jobId, String requestId, int attemptNumber) {
        // A reconciled observation is only derivable from durable child job states; the
        // dispatcher is not reachable outside a fenced attempt, so there is nothing
        // honest to report here.
        return Optional.empty();
    }

    /**
     * Reads the exact durable children for the persisted parent attempt. The parent may be
     * OUTCOME_UNKNOWN after restart; child terminal states are durable facts the provider
     * can project without redispatching anything.
     */
    @Override
    public CompletableFuture<ProviderAttemptObservation> reconcileAttempt(ProviderAttemptQuery query) {
        Objects.requireNonNull(query, "query");
        return CompletableFuture.completedFuture(new ProviderAttemptObservation(
                query, AttemptFinality.UNKNOWN, query.providerReceiptId(), Map.of(), "", Instant.now()));
    }

    // ── Orchestration ────────────────────────────────────────────────────────

    private CompletableFuture<OperationOutcome> orchestrate(
            ProcessingContext context, ProviderAttemptContext attempt) {
        CompletableFuture<OperationOutcome> result = new CompletableFuture<>();
        if (closed.get()) {
            result.complete(OperationOutcome.failed("PROVIDER_CLOSED"));
            return result;
        }
        final MultimodalOperationSpec spec;
        final MediaChildJobDispatcher dispatcher;
        try {
            spec = MultimodalOperationSpec.from(context.request());
            dispatcher = context.requireChildDispatcher();
        } catch (RuntimeException failure) {
            result.complete(OperationOutcome.noEffect("SPEC_OR_DISPATCHER_NOT_ADMITTED"));
            return result;
        }
        if (CROSS_MODAL_CAPABILITY_REF.equals(spec.capabilityRef())
                && CROSS_MODAL_OPERATION_REF.equals(spec.operationRef())
                && (resultPublisher == null || attempt == null || !resultPublisher.canDispatch(context, attempt))) {
            // No child has been submitted. An unbound source, clock or provider
            // must never start a potentially effectful fanout.
            result.complete(OperationOutcome.unknown());
            return result;
        }
        // The runtime's absolute deadline is the parent budget. The provider cap can
        // shorten it, but must never extend it; establish it before the first child
        // submission so fanout itself is included in the operation budget.
        MonotonicDeadline deadline = context.deadlineBudget().boundedBy(operationDeadline);
        if (deadline.expired() || context.cancellation().cancelled()) {
            result.complete(OperationOutcome.noEffect("PARENT_DEADLINE_OR_CANCEL_BEFORE_DISPATCH"));
            return result;
        }
        // Reserve capacity before any child effect. This bounds the number of
        // recurring polls even though the scheduler's delayed queue is unbounded.
        if (!inFlight.tryAcquire()) {
            result.complete(OperationOutcome.noEffect("MULTIMODAL_CAPACITY_EXHAUSTED"));
            return result;
        }
        result.whenComplete((ignored, failure) -> inFlight.release());

        // 1. Idempotent per-child submission. The deterministic request ids make a replay
        //    resolve to the same durable job; a conflicting resubmission fails closed.
        List<ProcessingJob> children;
        try {
            children = submitChildren(spec, context, attempt, dispatcher, deadline);
        } catch (RuntimeException failure) {
            // A child submit can fail after durable creation when its acknowledgement is
            // lost, or when same-ID normalized input conflicts. Do not convert that
            // ambiguous boundary into FAILED; exact child records own finality.
            result.complete(OperationOutcome.unknown());
            return result;
        }
        if (children.size() != spec.children().size()) {
            cancelChildrenQuietly(context, attempt, children, dispatcher, ChildCleanupTrigger.PARTIAL_FANOUT, "");
            result.complete(OperationOutcome.unknown());
            return result;
        }

        // 2. Bounded nonblocking wait on the provider's own scheduler — the parent attempt
        //    worker is released while children execute on their own canonical jobs.
        try {
            scheduler.execute(() ->
                    scheduleCompletion(context, attempt, spec, children, dispatcher, result, deadline));
        } catch (RuntimeException rejected) {
            cancelChildrenQuietly(context, attempt, children, dispatcher, ChildCleanupTrigger.SCHEDULER_UNAVAILABLE, "");
            result.complete(OperationOutcome.unknown());
        }
        return result;
    }

    private List<ProcessingJob> submitChildren(
            MultimodalOperationSpec spec,
            ProcessingContext context,
            ProviderAttemptContext attempt,
            MediaChildJobDispatcher dispatcher,
            MonotonicDeadline deadline) {
        ProcessingJobRequest parent = context.request();
        List<ProcessingJob> children = new ArrayList<>(spec.children().size());
        for (MultimodalOperationSpec.ChildOperationSpec child : spec.children()) {
            ProcessingJobRequest childRequest = null;
            try {
                context.cancellation().throwIfCancelled();
                if (deadline.expired()) {
                    throw new ParentDeadlineExceededException();
                }
                String childRequestId = MultimodalOperationSpec.childRequestId(
                        parent.requestId(), child.childKey());
                childRequest = new ProcessingJobRequest(
                        childRequestId, parent.tenantId(), parent.principalId(),
                        boundedCorrelation(parent.correlationId(), child.childKey()),
                        child.artifactId(), child.artifactVersion(), child.jobType(),
                        child.providerHint(), child.parameters(), parent.governanceContext());
                ProcessingJob submitted = dispatcher.submitChild(childRequest);
                if (!matchesChildRequest(submitted, childRequest)) {
                    throw new ChildBindingMismatchException();
                }
                children.add(submitted);
            } catch (RuntimeException failure) {
                // A denied or cancelled fanout must not leak the children already
                // submitted: cancel them best-effort before the failure propagates.
                // A submit may have durably created the current child before its ACK was
                // lost, so resolve its deterministic request identity and cancel only an
                // exact binding. A lookup failure or rebound row remains UNKNOWN upstream.
                String triggerRequestId = childRequest == null ? "" : childRequest.requestId();
                // A durable request-ID conflict proves the existing job belongs to a
                // different normalized request. Its visible source fields can still
                // match, so it must never be treated as this submission's lost ACK.
                if (childRequest != null
                        && !(failure instanceof com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStoreConflictException)) {
                    cancelAmbiguousSubmissionQuietly(childRequest, context, attempt, dispatcher);
                }
                ChildCleanupTrigger trigger = ChildCleanupTrigger.PARTIAL_FANOUT;
                if (failure instanceof ParentDeadlineExceededException) trigger = ChildCleanupTrigger.TIMEOUT;
                else if (childRequest == null && context.cancellation().cancelled()) {
                    trigger = ChildCleanupTrigger.PARENT_STOP_SIGNAL;
                }
                cancelChildrenQuietly(context, attempt, children, dispatcher, trigger, triggerRequestId);
                throw failure;
            }
        }
        return children;
    }

    private void cancelAmbiguousSubmissionQuietly(
            ProcessingJobRequest request, ProcessingContext context, ProviderAttemptContext attempt,
            MediaChildJobDispatcher dispatcher) {
        try {
            dispatcher.findJobByRequest(request.requestId())
                    .filter(job -> matchesChildRequest(job, request))
                    .filter(job -> job.status() == JobStatus.ACCEPTED || job.status() == JobStatus.RUNNING)
                    .ifPresent(job -> cancelChildrenQuietly(context, attempt, List.of(job), dispatcher,
                            ChildCleanupTrigger.AMBIGUOUS_SUBMISSION, request.requestId()));
        } catch (RuntimeException lookupFailure) {
            // Submission finality is still UNKNOWN; best-effort lookup must not mask it.
        }
    }

    private static final class ParentDeadlineExceededException extends RuntimeException { }

    private void scheduleCompletion(
            ProcessingContext context,
            ProviderAttemptContext attempt,
            MultimodalOperationSpec spec,
            List<ProcessingJob> children,
            MediaChildJobDispatcher dispatcher,
            CompletableFuture<OperationOutcome> result,
            MonotonicDeadline deadline) {
        String readingChildRequestId = "";
        try {
            if (context.cancellation().cancelled()) {
                // Checked before result.isDone(): the runtime cancels the attempt future
                // on a confirmed parent cancel, and propagation to the durable children
                // must still run while the dispatcher is reachable.
                cancelChildrenQuietly(context, attempt, children, dispatcher, ChildCleanupTrigger.PARENT_STOP_SIGNAL, "");
                result.complete(OperationOutcome.unknown());
                return;
            }
            if (result.isDone()) return;
            List<ProcessingJob> current = new ArrayList<>(children.size());
            for (ProcessingJob child : children) {
                readingChildRequestId = child.requestId();
                Optional<ProcessingJob> readback = dispatcher.findJob(child.jobId());
                if (readback.isEmpty() || !sameChildBinding(child, readback.orElseThrow())) {
                    // A submitted snapshot is not a substitute for current durable
                    // finality. Missing or rebound readback must never fuse as success.
                    cancelChildrenQuietly(context, attempt, children, dispatcher,
                            ChildCleanupTrigger.AMBIGUOUS_READBACK, readingChildRequestId);
                    result.complete(OperationOutcome.unknown());
                    return;
                }
                current.add(snapshotChildResult(readback.orElseThrow()));
            }
            readingChildRequestId = "";
            // Cancellation may arrive while the durable reads above are in flight.
            // Never publish a success based on a snapshot taken after that signal.
            if (context.cancellation().cancelled()) {
                cancelChildrenQuietly(context, attempt, current, dispatcher, ChildCleanupTrigger.PARENT_STOP_SIGNAL, "");
                result.complete(OperationOutcome.unknown());
                return;
            }
            long remainingNanos = deadline.remainingNanos();
            if (remainingNanos <= 0) {
                // Readback can itself be delayed past the parent budget. Even if every
                // child now appears terminal, that observation does not extend the
                // parent's deadline or prove the parent operation completed in-budget.
                // Preserve UNKNOWN and let the canonical parent finalizer/reconciler
                // apply its own exact deadline and receipt rules.
                cancelChildrenQuietly(context, attempt, current, dispatcher, ChildCleanupTrigger.TIMEOUT, "");
                result.complete(OperationOutcome.unknown());
                return;
            }
            // A failed child cannot contribute to a complete result, and its
            // provider effect is unproven. Stop remaining work promptly just as
            // for an unknown or cancelled child, regardless of sibling order.
            Optional<ProcessingJob> unresolved = current.stream()
                    .filter(child -> child.status() == JobStatus.OUTCOME_UNKNOWN
                            || child.status() == JobStatus.CANCELLED
                            || child.status() == JobStatus.FAILED).findFirst();
            if (unresolved.isPresent()) {
                List<ProcessingJob> pending = current.stream()
                        .filter(child -> child.status() == JobStatus.ACCEPTED || child.status() == JobStatus.RUNNING)
                        .toList();
                cancelChildrenQuietly(context, attempt, pending, dispatcher,
                        ChildCleanupTrigger.AMBIGUOUS_READBACK, unresolved.orElseThrow().requestId());
                result.complete(OperationOutcome.unknown());
                return;
            }
            OperationOutcome terminal = evaluate(spec, current, context, attempt, deadline);
            if (terminal != null) {
                if (context.cancellation().cancelled() || deadline.expired()) {
                    cancelChildrenQuietly(context, attempt, current, dispatcher,
                            context.cancellation().cancelled() ? ChildCleanupTrigger.PARENT_STOP_SIGNAL
                                    : ChildCleanupTrigger.TIMEOUT, "");
                    result.complete(OperationOutcome.unknown());
                } else {
                    result.complete(terminal);
                }
                return;
            }
            scheduler.schedule(
                    () -> scheduleCompletion(
                            context, attempt, spec, children, dispatcher, result, deadline),
                    Math.min(pollInterval.toNanos(), remainingNanos), TimeUnit.NANOSECONDS);
        } catch (RuntimeException failure) {
            // A failed readback or rejected reschedule must not strand already
            // submitted children. Cancellation is only best-effort; parent finality
            // remains UNKNOWN because a child may have completed despite the failure.
            ChildCleanupTrigger trigger = readingChildRequestId.isEmpty()
                    ? ChildCleanupTrigger.SCHEDULER_UNAVAILABLE : ChildCleanupTrigger.AMBIGUOUS_READBACK;
            cancelChildrenQuietly(context, attempt, children, dispatcher, trigger, readingChildRequestId);
            result.complete(OperationOutcome.unknown());
        }
    }

    /**
     * Maps durable child states to the parent outcome. COMPLETED requires every declared
     * child durably completed; a cancellation is terminal but does not prove that a
     * dispatched provider had no effect. Anything else — including cancellation or a
     * child still running at the deadline — is UNKNOWN, never a partial success.
     */
    private OperationOutcome evaluate(MultimodalOperationSpec spec, List<ProcessingJob> children,
                                      ProcessingContext context, ProviderAttemptContext attempt,
                                      MonotonicDeadline deadline) {
        int completed = 0;
        boolean anyUnknown = false;
        boolean anyCancelled = false;
        for (ProcessingJob child : children) {
            switch (child.status()) {
                case COMPLETED -> completed++;
                case FAILED -> { }
                case CANCELLED -> anyCancelled = true;
                case OUTCOME_UNKNOWN -> anyUnknown = true;
                default -> { return null; }
            }
        }
        if (anyUnknown || anyCancelled) return OperationOutcome.unknown();
        if (completed == children.size()) {
            if (CROSS_MODAL_CAPABILITY_REF.equals(spec.capabilityRef())
                    && CROSS_MODAL_OPERATION_REF.equals(spec.operationRef())) {
                // A generic child projection cannot establish the typed result. A durable
                // attempt and the host's live analysis authority are both mandatory.
                if (resultPublisher == null || attempt == null) return OperationOutcome.unknown();
                return resultPublisher.publish(context, attempt, children, deadline)
                        .filter(ignored -> !deadline.expired() && !context.cancellation().cancelled())
                        .map(OperationOutcome::succeeded).orElseGet(OperationOutcome::unknown);
            }
            return OperationOutcome.succeeded(MultimodalOperationSpec.fusedResult(spec, children));
        }
        // A failed child status alone does not establish that its provider produced
        // no effect. This also applies when every child failed. Without a typed
        // no-effect proof or partial-result contract the parent remains UNKNOWN.
        return OperationOutcome.unknown();
    }

    /**
     * Best-effort cancel of the operation's durable children. The parent outcome is
     * already determined when this runs; each child's own job record stays the exact
     * authority for whether the cancel took effect.
     */
    private void cancelChildrenQuietly(
            ProcessingContext context, ProviderAttemptContext attempt, List<ProcessingJob> children,
            MediaChildJobDispatcher dispatcher, ChildCleanupTrigger trigger, String triggerChildRequestId) {
        ParentCancellationContext parentRequest = context.cancellation().parentCancellationContext().orElse(null);
        for (ProcessingJob child : children) {
            try {
                if (parentRequest == null) dispatcher.cancelChild(new ChildCleanupContext(trigger,
                        context.request().requestId(), attempt, child.jobId(), child.requestId(),
                        child.requestFingerprint(), triggerChildRequestId));
                else dispatcher.cancelChild(child.jobId(), parentRequest);
            } catch (RuntimeException failure) {
                LOG.debug("Multimodal child cancellation was not confirmed childJobId={}",
                        child.jobId(), failure);
            }
        }
    }

    private ProviderSubmission submissionFor(
            ProcessingContext context,
            ProviderAttemptContext attempt,
            OperationOutcome outcome) {
        String operationId = operationId(attempt);
        String preparedReceipt = attempt.providerReceiptId();
        return switch (outcome.finality()) {
            case SUCCEEDED, FAILED -> {
                String provenance = digest(operationId + ':' + outcome.result() + ':' + outcome.failureCode());
                yield new ProviderSubmission(
                        outcome.finality(), operationId,
                        preparedReceipt.isBlank() ? digest(operationId + ':' + provenance) : preparedReceipt,
                        outcome.result(), provenance, Instant.now());
            }
            case NO_EFFECT_PROVEN -> new ProviderSubmission(
                    AttemptFinality.NO_EFFECT_PROVEN, operationId,
                    preparedReceipt.isBlank() ? digest(operationId + ":no-effect") : preparedReceipt,
                    Map.of(), digest(operationId), Instant.now());
            case UNKNOWN -> preparedReceipt.isBlank() ? ProviderSubmission.unknown()
                    : new ProviderSubmission(AttemptFinality.UNKNOWN, operationId, preparedReceipt,
                            Map.of(), "", Instant.now());
        };
    }

    private static String operationId(ProviderAttemptContext attempt) {
        return "mm:" + attempt.jobId() + ':' + attempt.attemptNumber();
    }

    private static String boundedCorrelation(String parent, String childKey) {
        String base = (parent == null || parent.isBlank()) ? "mm" : parent;
        String combined = base + ":" + childKey;
        return combined.length() > 512 ? combined.substring(0, 512) : combined;
    }

    private static boolean matchesChildRequest(ProcessingJob job, ProcessingJobRequest request) {
        return job != null
                && job.requestId().equals(request.requestId())
                && job.tenantId().equals(request.tenantId())
                && job.principalId().equals(request.principalId())
                && job.artifactId().equals(request.artifactId())
                && job.jobType() == request.jobType()
                && (request.providerHint().isBlank() || request.providerHint().equals(job.providerId()))
                && job.expectedArtifactVersion().equals(request.expectedArtifactVersion())
                && hasCanonicalRequestFingerprint(job);
    }

    private static boolean sameChildBinding(ProcessingJob submitted, ProcessingJob readback) {
        return submitted.jobId().equals(readback.jobId())
                && submitted.requestId().equals(readback.requestId())
                && submitted.tenantId().equals(readback.tenantId())
                && submitted.principalId().equals(readback.principalId())
                && submitted.artifactId().equals(readback.artifactId())
                && submitted.jobType() == readback.jobType()
                && submitted.providerId().equals(readback.providerId())
                && submitted.expectedArtifactVersion().equals(readback.expectedArtifactVersion())
                && hasCanonicalRequestFingerprint(submitted)
                && hasCanonicalRequestFingerprint(readback)
                && submitted.requestFingerprint().equals(readback.requestFingerprint());
    }

    private static boolean hasCanonicalRequestFingerprint(ProcessingJob job) {
        return job.requestFingerprint().matches("sha256:[0-9a-f]{64}");
    }

    /**
     * ProcessingJob defensively copies only the outer result map. Snapshot nested JSON
     * values before fusion so the observation digest and the returned payload remain
     * bound to the same durable readback even when a store reuses mutable value objects.
     */
    private static ProcessingJob snapshotChildResult(ProcessingJob child) {
        return new ProcessingJob(child.jobId(), child.requestId(), child.tenantId(), child.principalId(),
                child.artifactId(), child.jobType(), child.providerId(), child.status(), child.createdAt(),
                child.startedAt(), child.completedAt(), immutableJsonMap(child.result()), child.failureCode(),
                child.version(), child.expectedArtifactVersion(), child.requestFingerprint(),
                child.canonicalTargetOperationRef(), child.canonicalTargetOperationVersion());
    }

    private static Map<String, Object> immutableJsonMap(Map<String, Object> source) {
        Object snapshot = immutableJsonValue(source, new java.util.IdentityHashMap<>(), 0);
        @SuppressWarnings("unchecked")
        Map<String, Object> copy = (Map<String, Object>) snapshot;
        return copy;
    }

    private static Object immutableJsonValue(
            Object value, java.util.IdentityHashMap<Object, Boolean> active, int depth) {
        if (depth > 64) {
            throw new IllegalArgumentException("child result exceeds maximum JSON nesting");
        }
        if (value == null || value instanceof String || value instanceof Boolean) {
            return value;
        }
        if (value instanceof Number number) {
            // Match the runtime JSON contract's closed numeric set. `Number` also
            // includes mutable values such as AtomicInteger and LongAdder; retaining
            // those would make a supposedly detached child snapshot change after its
            // digest and fused result had been computed.
            if (!(number instanceof Byte || number instanceof Short || number instanceof Integer
                    || number instanceof Long || number instanceof java.math.BigInteger
                    || number instanceof java.math.BigDecimal || number instanceof Double
                    || number instanceof Float)
                    || (number instanceof Double doubleValue && !Double.isFinite(doubleValue))
                    || (number instanceof Float floatValue && !Float.isFinite(floatValue))) {
                throw new IllegalArgumentException("child result contains an unsupported JSON number");
            }
            return number;
        }
        if (active.put(value, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("child result cannot contain cyclic values");
        }
        try {
            if (value instanceof Map<?, ?> map) {
                Map<String, Object> copy = new LinkedHashMap<>();
                map.forEach((key, item) -> {
                    if (!(key instanceof String stringKey)) {
                        throw new IllegalArgumentException("child result map keys must be strings");
                    }
                    copy.put(stringKey, immutableJsonValue(item, active, depth + 1));
                });
                return java.util.Collections.unmodifiableMap(copy);
            }
            if (value instanceof List<?> list) {
                List<Object> copy = new ArrayList<>(list.size());
                for (Object item : list) copy.add(immutableJsonValue(item, active, depth + 1));
                return java.util.Collections.unmodifiableList(copy);
            }
            if (value.getClass().isArray()) {
                int length = java.lang.reflect.Array.getLength(value);
                List<Object> copy = new ArrayList<>(length);
                for (int index = 0; index < length; index++) {
                    copy.add(immutableJsonValue(java.lang.reflect.Array.get(value, index), active, depth + 1));
                }
                return java.util.Collections.unmodifiableList(copy);
            }
            throw new IllegalArgumentException("child result contains a non-JSON value");
        } finally {
            active.remove(value);
        }
    }

    private static final class ChildBindingMismatchException extends RuntimeException {
        private ChildBindingMismatchException() {
            super("Multimodal child job does not match its declared request binding");
        }
    }

    private static String digest(Object value) {
        try {
            String serialized = com.ghatana.media.runtime.MediaJobRequestFingerprint
                    .canonicalJson(value == null ? Map.of() : value);
            return java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256")
                            .digest(serialized.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private record OperationOutcome(
            AttemptFinality finality, Map<String, Object> result, String failureCode) {
        static OperationOutcome succeeded(Map<String, Object> result) {
            return new OperationOutcome(AttemptFinality.SUCCEEDED, Map.copyOf(result), "");
        }
        static OperationOutcome failed(String failureCode) {
            return new OperationOutcome(AttemptFinality.FAILED, Map.of(), failureCode);
        }
        static OperationOutcome noEffect(String failureCode) {
            return new OperationOutcome(AttemptFinality.NO_EFFECT_PROVEN, Map.of(), failureCode);
        }
        static OperationOutcome unknown() {
            return new OperationOutcome(AttemptFinality.UNKNOWN, Map.of(), "");
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        // Let an already queued bounded poll run once so it can resolve its operation
        // future to UNKNOWN and attempt child cancellation. New polls are rejected by
        // the orderly shutdown and handled by scheduleCompletion's failure path.
        if (ownsScheduler) scheduler.shutdown();
    }
}
