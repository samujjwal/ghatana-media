/*
 * Copyright (c) 2026 Ghatana Inc.
 * All rights reserved.
 */
package com.ghatana.audio.video.tools;

import com.ghatana.agent.framework.tools.ToolContract;
import com.ghatana.agent.framework.tools.ToolExecutionEnvelope;
import com.ghatana.agent.framework.tools.ToolExecutionResult;
import com.ghatana.audio.video.multimodal.grpc.MediaCanonicalOperationExecutor;
import com.ghatana.audio.video.multimodal.grpc.proto.CanonicalOperationBinding;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec.ChildOperationSpec;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import io.activej.promise.Promise;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Optional host composition for the fourth Media tool. The host owns selection of real immutable
 * child sources and profiles. Media still authorizes each job and its provider at submission.
 */
public final class MediaToolMultimodalBridge {
    public interface ChildPlanAuthority {
        Optional<List<ChildOperationSpec>> resolve(AuthenticatedPrincipal actor,
                MediaArtifact source, CanonicalOperationBinding binding);

        /** Optional host-selected parent provider identity, persisted with the plan. */
        default Optional<com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec.ProviderBinding>
                parentProvider() { return Optional.empty(); }

        /** Revalidate the exact original plan and current rights for a recorded completed job. */
        boolean current(AuthenticatedPrincipal actor, MediaArtifact source,
                CanonicalOperationBinding binding, ProcessingJob job);
    }

    private final MediaProcessingRuntimePort runtime;
    private final MediaJobSubmissionPort jobs;
    private final ChildPlanAuthority authority;
    private final MediaCanonicalOperationExecutor planner;
    private final MultimodalArtifactResolver sources;
    private final MultimodalToolResultMapper results;
    private final Duration wait;

    public MediaToolMultimodalBridge(MediaProcessingRuntimePort runtime, ChildPlanAuthority authority,
            int maxResultBytes, Duration wait) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.authority = Objects.requireNonNull(authority, "authority");
        this.wait = Objects.requireNonNull(wait, "wait");
        if (wait.isNegative() || wait.compareTo(Duration.ofMinutes(3)) > 0) {
            throw new IllegalArgumentException("wait must be between zero and three minutes");
        }
        this.jobs = new RuntimeMediaJobSubmissionPort(runtime);
        this.planner = new MediaCanonicalOperationExecutor(runtime);
        this.sources = new MultimodalArtifactResolver(runtime);
        this.results = new MultimodalToolResultMapper(runtime, maxResultBytes);
    }

    Promise<ToolExecutionResult> execute(ToolExecutionEnvelope envelope, ToolContract contract,
            AuthenticatedPrincipal actor, MediaJobSubmissionContext context, Instant start) {
        return Promise.ofBlocking(MediaToolJobBridge.AWAIT_EXECUTOR, () -> {
            var input = AgentToolInput.checked(envelope, contract, MultimodalInferenceToolHandler.TOOL_ID,
                    Set.of("input1", "input2"));
            var mapped = MultimodalCanonicalRequestAdapter.map(envelope, input);
            var source = sources.resolve(actor, mapped);
            if (source.isEmpty()) return unavailable(envelope, start);
            final com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest request;
            try {
                // These operations only resolve and validate the plan. An unavailable authority
                // here has no dispatch to reconcile and must remain a pre-dispatch refusal.
                var selected = authority.resolve(actor, source.orElseThrow(), mapped.binding());
                if (selected == null || selected.isEmpty()) return unavailable(envelope, start);
                request = planner.prepareExistingCrossModal(mapped.binding(), actor, selected.orElseThrow(),
                        authority.parentProvider());
            } catch (RuntimeException unavailableOrInvalidPlan) {
                return unavailable(envelope, start);
            }
            final ProcessingJob submitted;
            try {
                submitted = jobs.submit(request, actor, context);
            } catch (MediaJobSubmissionContext.DelegationDeniedException denied) {
                return ToolExecutionResult.denied(envelope.invocationId(), "MEDIA_DELEGATION_NOT_CURRENT", Instant.now());
            } catch (com.ghatana.media.runtime.MediaCapabilityNotAdmittedException refused) {
                return unavailable(envelope, start);
            }
            if (!matches(request, submitted)) throw new IllegalStateException("MEDIA_JOB_IDENTITY_MISMATCH");
            ProcessingJob current = submitted;
            long deadline = System.nanoTime() + wait.toNanos();
            while ((current.status() == JobStatus.ACCEPTED || current.status() == JobStatus.RUNNING)
                    && System.nanoTime() < deadline) {
                Thread.sleep(200);
                var found = jobs.findByRequestId(actor, request.requestId());
                if (found.isEmpty() || !matches(request, found.orElseThrow())
                        || !submitted.jobId().equals(found.orElseThrow().jobId())
                        || !submitted.requestFingerprint().equals(found.orElseThrow().requestFingerprint())) break;
                current = found.orElseThrow();
            }
            if (current.status() != JobStatus.COMPLETED) return MediaToolJobBridge.observed(envelope, current, start);
            // Revalidate current authority before reading any result bytes, and again after
            // readback. Revocation during the read must also prevent disclosure.
            if (!authority.current(actor, source.orElseThrow(), mapped.binding(), current)) {
                return ToolExecutionResult.outcomeUnknown(envelope.invocationId(), current.jobId(), null,
                        envelope.invocationId(), "MULTIMODAL_RESULT_UNAVAILABLE", Instant.now(),
                        Duration.between(start, Instant.now()));
            }
            var sourceRef = MediaArtifactVersionReference.from(source.orElseThrow());
            var dims = Set.copyOf(mapped.binding().getAnalysisRequest().getDimensionsList());
            var result = results.completed(envelope, actor, current.jobId(), fingerprintRef(current.requestFingerprint()), sourceRef, dims);
            if (result.isEmpty() || !authority.current(actor, source.orElseThrow(), mapped.binding(), current)) {
                return ToolExecutionResult.outcomeUnknown(envelope.invocationId(), current.jobId(), null,
                        envelope.invocationId(), "MULTIMODAL_RESULT_UNAVAILABLE", Instant.now(),
                        Duration.between(start, Instant.now()));
            }
            Instant end = Instant.now();
            return ToolExecutionResult.succeeded(envelope.invocationId(), result.orElseThrow(),
                    Map.of("mediaJobId", current.jobId()), envelope.invocationId(), end, Duration.between(start, end));
        });
    }

    /** Read-only replay requires current source, exact job and host-owned plan authority. */
    boolean current(ToolExecutionEnvelope envelope, AuthenticatedPrincipal actor) {
        return reconcile(envelope, actor).isPresent();
    }

    /** Bind the stored success to the currently authorized, independently decoded result. */
    boolean current(ToolExecutionEnvelope envelope, AuthenticatedPrincipal actor, ToolExecutionResult prior) {
        return reconcile(envelope, actor).filter(observed ->
                observed.invocationId().equals(prior.invocationId())
                        && observed.output().equals(prior.output())
                        && observed.sideEffectSummary().equals(prior.sideEffectSummary())).isPresent();
    }

    /** Read-only reconstruction for an UNKNOWN fence. This never submits or resumes work. */
    Optional<ToolExecutionResult> reconcile(ToolExecutionEnvelope envelope, AuthenticatedPrincipal actor) {
        try {
            var mapped = MultimodalCanonicalRequestAdapter.map(envelope, envelope.input());
            var source = sources.resolve(actor, mapped).orElseThrow();
            var job = jobs.findByRequestId(actor, mapped.binding().getRequestId()).orElseThrow();
            var dimensions = Set.copyOf(mapped.binding().getAnalysisRequest().getDimensionsList());
            boolean matches = job.jobType() == JobType.MULTIMODAL && job.status() == JobStatus.COMPLETED
                    && actor.tenantId().equals(job.tenantId()) && actor.principalId().equals(job.principalId())
                    && mapped.binding().getRequestId().equals(job.requestId())
                    && mapped.binding().getOperationRef().equals(job.canonicalTargetOperationRef())
                    && Objects.equals((long) mapped.binding().getOperationVersion(), job.canonicalTargetOperationVersion())
                    && source.artifactId().equals(job.artifactId()) && source.version().value().equals(job.expectedArtifactVersion());
            if (!matches || !authority.current(actor, source, mapped.binding(), job)) return Optional.empty();
            var result = results.completed(envelope, actor, job.jobId(), fingerprintRef(job.requestFingerprint()),
                    MediaArtifactVersionReference.from(source), dimensions);
            // Keep one bounded content read between two live plan checks. A moved request
            // pointer or revocation during I/O must withhold even a prior durable success.
            if (result.isEmpty() || jobs.findByRequestId(actor, job.requestId()).filter(job::equals).isEmpty()
                    || !authority.current(actor, source, mapped.binding(), job)) return Optional.empty();
            Instant now = Instant.now();
            return Optional.of(ToolExecutionResult.succeeded(envelope.invocationId(), result.orElseThrow(),
                    Map.of("mediaJobId", job.jobId()), envelope.invocationId(), now, Duration.ZERO));
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    private static boolean matches(com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest request,
            ProcessingJob job) {
        return job != null && request.requestId().equals(job.requestId())
                && request.tenantId().equals(job.tenantId()) && request.principalId().equals(job.principalId())
                && request.artifactId().equals(job.artifactId())
                && request.expectedArtifactVersion().equals(job.expectedArtifactVersion())
                && request.jobType() == job.jobType()
                && Objects.equals(request.canonicalTargetOperationRef(), job.canonicalTargetOperationRef())
                && Objects.equals(request.canonicalTargetOperationVersion(), job.canonicalTargetOperationVersion());
    }

    private static String fingerprintRef(String value) {
        return value.matches("[a-f0-9]{64}") ? "sha256:" + value : value;
    }

    private static ToolExecutionResult unavailable(ToolExecutionEnvelope envelope, Instant start) {
        Instant end = Instant.now();
        return ToolExecutionResult.failed(envelope.invocationId(),
                new com.ghatana.agent.framework.tools.ToolExecutionFailure(
                        com.ghatana.agent.framework.tools.ToolExecutionFailure.Kind.UNAVAILABLE,
                        com.ghatana.agent.framework.tools.ToolExecutionFailure.Stage.ADMISSION,
                        "MULTIMODAL_NOT_ADMITTED", false, end),
                envelope.invocationId(), end, Duration.between(start, end));
    }
}
