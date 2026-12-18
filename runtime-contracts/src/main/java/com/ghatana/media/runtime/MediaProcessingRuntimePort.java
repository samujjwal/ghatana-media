package com.ghatana.media.runtime;

import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactContentReadReceipt;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadSession;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;

import java.util.Optional;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Typed service-facing access to the canonical Media job and artifact runtime.
 *
 * <p>Implementations must preserve the runtime's admission, tenant/principal ownership,
 * idempotency, lease fencing, outbox, and outcome-finality semantics. This port is an
 * integration seam; it does not itself admit a provider or grant processing rights.
 */
public interface MediaProcessingRuntimePort {
    ProcessingJob submit(ProcessingJobRequest request);

    /**
     * Submits a job bound to the principal established at the authenticated ingress
     * boundary. The request's tenant/principal must match the credential exactly; request
     * identity fields are lookup inputs and never authority on their own. Production
     * transports that authenticate ingress separately must use this overload so the
     * downstream verified policy context derives from the real credential.
     *
     * <p>The default fails closed: a port that cannot bind a verified credential has no
     * authenticated submission path.</p>
     */
    default ProcessingJob submit(ProcessingJobRequest request, AuthenticatedPrincipal authenticated) {
        throw new MediaCapabilityNotAdmittedException(
                MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "RUNTIME_PORT",
                "authenticated Media job submission is not supported by this runtime port");
    }

    /**
     * Submits an authenticated job with the host-selected workspace and invoking user's bearer
     * so the runtime can create a bounded Shared workload delegation. The bearer is transient
     * authority input; implementations must not persist or log it. The default fails closed.
     */
    default ProcessingJob submit(ProcessingJobRequest request, AuthenticatedPrincipal authenticated,
            String workspaceId, String userBearerToken) {
        throw new MediaCapabilityNotAdmittedException(
                MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "RUNTIME_PORT",
                "delegated authenticated Media job submission is not supported by this runtime port");
    }

    /**
     * Begins a canonical artifact upload bound to the authenticated ingress identity.
     * The request's tenant/principal must match the credential. The default fails closed.
     */
    default UploadSession beginUpload(
            UploadRequest request, String idempotencyKey, AuthenticatedPrincipal authenticated) {
        throw new MediaCapabilityNotAdmittedException(
                MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "RUNTIME_PORT",
                "authenticated Media upload is not supported by this runtime port");
    }

    /** Appends one upload chunk under the authenticated identity. The default fails closed. */
    default UploadSession appendUploadChunk(
            AuthenticatedPrincipal authenticated, String uploadId, int chunkIndex, byte[] bytes) {
        throw new MediaCapabilityNotAdmittedException(
                MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "RUNTIME_PORT",
                "authenticated Media upload is not supported by this runtime port");
    }

    /** Finalizes an owned upload under the authenticated identity. The default fails closed. */
    default MediaArtifact completeUpload(AuthenticatedPrincipal authenticated, String uploadId) {
        throw new MediaCapabilityNotAdmittedException(
                MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "RUNTIME_PORT",
                "authenticated Media upload is not supported by this runtime port");
    }

    Optional<ProcessingJob> job(String tenantId, String principalId, String jobId);

    /** Read the original owner-scoped multimodal plan without submitting or changing a job. */
    default Optional<MediaRuntimeContracts.MultimodalOperationSnapshot> multimodalSnapshot(
            String tenantId, String principalId, String jobId) {
        return Optional.empty();
    }

    /**
     * Read-only lookup of the canonical job for an authenticated request identity.
     * Implementations must scope the lookup to the credential's exact tenant and principal;
     * the request id is only a selector, never authority. Empty means the job is not
     * observable through this port and does not prove that no job was created. The default
     * fails closed for ports without durable request-id lookup.
     */
    default Optional<ProcessingJob> jobByRequestId(
            String requestId, AuthenticatedPrincipal authenticated) {
        return Optional.empty();
    }

    /**
     * Outcome of a principal-scoped cancel request. {@link #CANCELLED} is reported only when the
     * durable job state is actually CANCELLED; a request the provider could not confirm is
     * {@link #UNKNOWN} and the job may still be running or have an unresolved effect.
     */
    enum CancelOutcome {
        /** The durable job state is CANCELLED (confirmed now, or already cancelled earlier). */
        CANCELLED,
        /** The job had already finished (COMPLETED or FAILED); nothing was cancelled. */
        ALREADY_TERMINAL,
        /** Cancellation was requested or unsupported but the job is not CANCELLED. */
        UNKNOWN,
        /** No such job for this tenant and principal (wrong tenant/principal is indistinguishable). */
        NOT_FOUND
    }

    /** Typed cancel result; {@code job} is the stored job after the request, empty for NOT_FOUND. */
    record JobCancellation(CancelOutcome outcome, Optional<ProcessingJob> job) {
        public JobCancellation {
            java.util.Objects.requireNonNull(outcome, "outcome");
            java.util.Objects.requireNonNull(job, "job");
            if (outcome == CancelOutcome.CANCELLED
                    && job.map(value -> value.status() != MediaRuntimeContracts.JobStatus.CANCELLED).orElse(true)) {
                throw new IllegalArgumentException("CANCELLED requires a job in CANCELLED state");
            }
            if ((outcome == CancelOutcome.NOT_FOUND) != job.isEmpty()) {
                throw new IllegalArgumentException("job is present exactly when the job exists");
            }
        }
    }

    /**
     * Principal-scoped cancel for one job. Tenant and principal must own the job; otherwise the
     * result is NOT_FOUND. The default fails closed (no cancellation path on this port).
     */
    default JobCancellation cancelJob(String tenantId, String principalId, String jobId) {
        throw new MediaCapabilityNotAdmittedException(
                MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "RUNTIME_PORT",
                "Media job cancellation is not supported by this runtime port");
    }

    Optional<MediaArtifact> artifact(String tenantId, String principalId, String artifactId);

    /** Read one exact immutable artifact version in the authenticated owner scope. */
    default Optional<MediaArtifact> artifact(String tenantId, String principalId,
            MediaArtifactVersionReference reference) {
        return Optional.empty();
    }

    /**
     * Copies exact immutable artifact bytes to a caller-owned sink after owner/version checks.
     * Implementations must enforce maxBytes before exposing content and verify the completed
     * stream against the artifact's recorded SHA-256. Missing, unauthorized, or stale sources
     * return empty; production rights admission may fail closed with NOT_ADMITTED.
     */
    default Optional<ArtifactContentReadReceipt> copyArtifactContent(
            String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
            OutputStream target, long maxBytes) throws IOException {
        return Optional.empty();
    }

    /**
     * Reports whether the composed runtime can currently dispatch a job of this type
     * through a usable provider, evaluated the same way job submission selects one.
     * This is provider availability only — it grants no source rights and does not
     * admit any operation. The default fails closed: a port that cannot inspect its
     * provider registry reports not-ready.
     */
    default boolean processingReady(JobType jobType) {
        return false;
    }

    /**
     * Resolves source-rights admission for one immutable source version and operation
     * without creating a job, attempt, upload, or provider effect. Implementations must
     * resolve the exact artifact version owned by the authenticated principal against the
     * composed trusted authority, using the provider the runtime would actually select for
     * {@code jobType}. The default fails closed with {@link
     * com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Status#UNAVAILABLE}:
     * a port that cannot reach an authority never reports an admission.
     */
    default MediaSourceAuthorizationContracts.Decision resolveSourceAuthorization(
            String tenantId,
            String principalId,
            String artifactId,
            ArtifactVersion sourceVersion,
            JobType jobType,
            String purpose,
            AuthenticatedPrincipal authenticated) {
        return new MediaSourceAuthorizationContracts.Decision(
                MediaSourceAuthorizationContracts.Status.UNAVAILABLE, null);
    }

    /**
     * Resolves a caller-selected, exact local processing destination through the same authoritative source-rights
     * and current-policy authority. This does not authorize external egress or prove external-processing consent;
     * implementations must accept only LOCAL, local-region, NONE-retention PROCESSING requests and bind the request
     * to the authenticated principal and current immutable artifact record.
     */
    default MediaSourceAuthorizationContracts.Decision resolveLocalSourceAuthorization(
            MediaSourceAuthorizationContracts.Request request,
            AuthenticatedPrincipal authenticated) {
        return new MediaSourceAuthorizationContracts.Decision(
                MediaSourceAuthorizationContracts.Status.UNAVAILABLE, null);
    }
}
