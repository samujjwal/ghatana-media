package com.ghatana.media.runtime;

import com.ghatana.media.runtime.MediaRuntimeContracts.RenderPlanVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderProfileVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/** Typed local-render finalization evidence and result for PXD-288 recorder jobs. */
public final class MediaRecorderRenderContracts {
    private MediaRecorderRenderContracts() { }

    /**
     * Host decoder/probe facts bound to the immutable registered output and accepted profile.
     * The admitted renderer/decoder supplies this value; a caller must not synthesize it from request fields.
     */
    public record DecoderProbeEvidence(
            String evidenceRef,
            String requestId,
            String requestFingerprint,
            String logicalJobId,
            int attemptNumber,
            long fencingToken,
            String sourceSnapshotId,
            String sourceSnapshotDigest,
            List<RenderSourceArtifactVersionRef> exactSourceVersionRefs,
            RenderPlanVersionRef resolvedPlanVersionRef,
            String renderProfileRef,
            String renderProfileVersionRef,
            String expectedOutputSlotRef,
            MediaArtifactVersionReference artifactVersionRef,
            String contentDigest,
            boolean independentDecodePassed,
            boolean profileProbePassed,
            Instant observedAt) {
        public DecoderProbeEvidence {
            evidenceRef = required(evidenceRef, "evidenceRef");
            requestId = required(requestId, "requestId");
            requestFingerprint = sha256(requestFingerprint, "requestFingerprint");
            logicalJobId = required(logicalJobId, "logicalJobId");
            requireAttemptFence(attemptNumber, fencingToken);
            sourceSnapshotId = required(sourceSnapshotId, "sourceSnapshotId");
            sourceSnapshotDigest = prefixedSha256(sourceSnapshotDigest, "sourceSnapshotDigest");
            exactSourceVersionRefs = immutableSourceRefs(exactSourceVersionRefs);
            resolvedPlanVersionRef = Objects.requireNonNull(resolvedPlanVersionRef, "resolvedPlanVersionRef");
            renderProfileRef = required(renderProfileRef, "renderProfileRef");
            renderProfileVersionRef = required(renderProfileVersionRef, "renderProfileVersionRef");
            expectedOutputSlotRef = required(expectedOutputSlotRef, "expectedOutputSlotRef");
            artifactVersionRef = Objects.requireNonNull(artifactVersionRef, "artifactVersionRef");
            contentDigest = sha256(contentDigest, "contentDigest");
            observedAt = Objects.requireNonNull(observedAt, "observedAt");
        }
    }

    /**
     * Fresh positive readback from the existing source-rights authority covering every exact source version.
     * The canonical job store checks the snapshot join and validity interval; it does not replace that authority.
     */
    public record CurrentRightsReadback(
            String decisionRef,
            String requestId,
            String requestFingerprint,
            String logicalJobId,
            int attemptNumber,
            long fencingToken,
            String sourceSnapshotId,
            String sourceSnapshotDigest,
            List<RenderSourceArtifactVersionRef> exactSourceVersionRefs,
            RenderPlanVersionRef resolvedPlanVersionRef,
            String renderProfileRef,
            String renderProfileVersionRef,
            String expectedOutputSlotRef,
            Instant verifiedAt,
            Instant expiresAt) {
        public CurrentRightsReadback {
            decisionRef = required(decisionRef, "decisionRef");
            requestId = required(requestId, "requestId");
            requestFingerprint = sha256(requestFingerprint, "requestFingerprint");
            logicalJobId = required(logicalJobId, "logicalJobId");
            requireAttemptFence(attemptNumber, fencingToken);
            sourceSnapshotId = required(sourceSnapshotId, "sourceSnapshotId");
            sourceSnapshotDigest = prefixedSha256(sourceSnapshotDigest, "sourceSnapshotDigest");
            exactSourceVersionRefs = immutableSourceRefs(exactSourceVersionRefs);
            resolvedPlanVersionRef = Objects.requireNonNull(resolvedPlanVersionRef, "resolvedPlanVersionRef");
            renderProfileRef = required(renderProfileRef, "renderProfileRef");
            renderProfileVersionRef = required(renderProfileVersionRef, "renderProfileVersionRef");
            expectedOutputSlotRef = required(expectedOutputSlotRef, "expectedOutputSlotRef");
            verifiedAt = Objects.requireNonNull(verifiedAt, "verifiedAt");
            expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
            if (!expiresAt.isAfter(verifiedAt)) {
                throw new IllegalArgumentException("current rights readback must expire after verification");
            }
        }
    }

    /** Inputs to the canonical job-store finalizer; the store creates registration/result-authority refs. */
    public record FinalizationEvidence(
            MediaArtifactVersionReference artifactVersionRef,
            String contentDigest,
            DecoderProbeEvidence decoderProbeEvidence,
            CurrentRightsReadback currentRightsReadback) {
        public FinalizationEvidence {
            artifactVersionRef = Objects.requireNonNull(artifactVersionRef, "artifactVersionRef");
            contentDigest = sha256(contentDigest, "contentDigest");
            decoderProbeEvidence = Objects.requireNonNull(decoderProbeEvidence, "decoderProbeEvidence");
            currentRightsReadback = Objects.requireNonNull(currentRightsReadback, "currentRightsReadback");
            if (!artifactVersionRef.equals(decoderProbeEvidence.artifactVersionRef())
                    || !contentDigest.equals(decoderProbeEvidence.contentDigest())) {
                throw new IllegalArgumentException("decoder/probe evidence must bind the exact output artifact digest");
            }
        }

        /** Checks every caller-supplied identity against the canonical accepted job and current fence. */
        public void validateAgainst(
                MediaRuntimeContracts.ProcessingJob job,
                MediaRuntimeContracts.ProcessingAttempt attempt,
                MediaRuntimeContracts.JobLease lease,
                RenderSubmissionSnapshot snapshot,
                Instant now) {
            Objects.requireNonNull(job, "job");
            Objects.requireNonNull(attempt, "attempt");
            Objects.requireNonNull(lease, "lease");
            Objects.requireNonNull(snapshot, "snapshot");
            Objects.requireNonNull(now, "now");
            if (job.jobType() != MediaRuntimeContracts.JobType.RENDER
                    || job.status() != MediaRuntimeContracts.JobStatus.RUNNING
                    || !RenderSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                    || !Long.valueOf(1L).equals(job.canonicalTargetOperationVersion())
                    || !job.tenantId().equals(lease.tenantId()) || !job.jobId().equals(lease.jobId())
                    || lease.fencingToken() != attempt.fencingToken()
                    || !lease.expiresAt().isAfter(now)
                    || !job.jobId().equals(attempt.jobId())
                    || !job.tenantId().equals(attempt.tenantId())
                    || !job.requestId().equals(attempt.requestId())
                    || !job.requestFingerprint().equals(attempt.requestFingerprint())
                    || attempt.executionKind() != MediaRuntimeContracts.AttemptExecutionKind.LOCAL_RENDER
                    || !attempt.outputSlotId().equals(snapshot.outputSlotId())
                    || !job.requestId().equals(snapshot.requestId())
                    || !job.requestFingerprint().equals(snapshot.requestFingerprint())) {
                throw new IllegalArgumentException("recorder render finalization does not match the running job attempt fence");
            }
            if (!decoderProbeEvidence.independentDecodePassed() || !decoderProbeEvidence.profileProbePassed()
                    || !decoderProbeEvidence.requestId().equals(job.requestId())
                    || !decoderProbeEvidence.requestFingerprint().equals(job.requestFingerprint())
                    || !decoderProbeEvidence.logicalJobId().equals(job.jobId())
                    || decoderProbeEvidence.attemptNumber() != attempt.attemptNumber()
                    || decoderProbeEvidence.fencingToken() != attempt.fencingToken()
                    || !decoderProbeEvidence.sourceSnapshotId().equals(snapshot.sourceSnapshot().snapshotId())
                    || !decoderProbeEvidence.sourceSnapshotDigest().equals(snapshot.sourceSnapshot().snapshotDigest())
                    || !decoderProbeEvidence.exactSourceVersionRefs().equals(
                            snapshot.sourceSnapshot().artifactVersionRefs())
                    || !decoderProbeEvidence.resolvedPlanVersionRef().equals(snapshot.resolvedPlan())
                    || !decoderProbeEvidence.renderProfileRef().equals(snapshot.renderProfile().profileRef())
                    || !decoderProbeEvidence.renderProfileVersionRef().equals(
                            snapshot.renderProfile().profileVersionRef())
                    || !decoderProbeEvidence.expectedOutputSlotRef().equals(snapshot.outputSlotId())
                    || decoderProbeEvidence.observedAt().isAfter(now)) {
                throw new IllegalArgumentException(
                        "independent decode/probe evidence is absent, stale, or not joined to this render attempt");
            }
            CurrentRightsReadback rights = currentRightsReadback;
            if (!rights.requestId().equals(job.requestId())
                    || !rights.requestFingerprint().equals(job.requestFingerprint())
                    || !rights.logicalJobId().equals(job.jobId())
                    || rights.attemptNumber() != attempt.attemptNumber()
                    || rights.fencingToken() != attempt.fencingToken()
                    || !rights.sourceSnapshotId().equals(snapshot.sourceSnapshot().snapshotId())
                    || !rights.sourceSnapshotDigest().equals(snapshot.sourceSnapshot().snapshotDigest())
                    || !rights.exactSourceVersionRefs().equals(snapshot.sourceSnapshot().artifactVersionRefs())
                    || !rights.resolvedPlanVersionRef().equals(snapshot.resolvedPlan())
                    || !rights.renderProfileRef().equals(snapshot.renderProfile().profileRef())
                    || !rights.renderProfileVersionRef().equals(snapshot.renderProfile().profileVersionRef())
                    || !rights.expectedOutputSlotRef().equals(snapshot.outputSlotId())
                    || rights.verifiedAt().isAfter(now) || !rights.expiresAt().isAfter(now)) {
                throw new IllegalArgumentException(
                        "current rights readback does not cover the exact live render attempt");
            }
        }

    }

    /** Typed PXD-288 result persisted inside the canonical ProcessingJob result. */
    public record RecorderRenderResult(
            String requestId,
            String requestFingerprint,
            String logicalJobId,
            JobRevisionRef jobRevisionRef,
            String sourceSnapshotId,
            String sourceSnapshotDigest,
            List<RenderSourceArtifactVersionRef> exactSourceVersionRefs,
            PlanIdentityRef resolvedPlanRef,
            RenderPlanVersionRef resolvedPlanVersionRef,
            String renderProfileRef,
            RenderProfileVersionRef renderProfileVersionRef,
            String expectedOutputSlotRef,
            MediaArtifactVersionReference artifactVersionRef,
            String contentDigest,
            RegistrationReceiptRef registrationReceiptRef,
            String decoderProbeEvidenceRef,
            String currentRightsDecisionRef,
            ResultAuthorityRef resultAuthorityRef) {
        public RecorderRenderResult {
            requestId = required(requestId, "requestId");
            requestFingerprint = sha256(requestFingerprint, "requestFingerprint");
            logicalJobId = required(logicalJobId, "logicalJobId");
            jobRevisionRef = Objects.requireNonNull(jobRevisionRef, "jobRevisionRef");
            sourceSnapshotId = required(sourceSnapshotId, "sourceSnapshotId");
            sourceSnapshotDigest = prefixedSha256(sourceSnapshotDigest, "sourceSnapshotDigest");
            exactSourceVersionRefs = List.copyOf(Objects.requireNonNull(
                    exactSourceVersionRefs, "exactSourceVersionRefs"));
            resolvedPlanRef = Objects.requireNonNull(resolvedPlanRef, "resolvedPlanRef");
            resolvedPlanVersionRef = Objects.requireNonNull(resolvedPlanVersionRef, "resolvedPlanVersionRef");
            renderProfileRef = required(renderProfileRef, "renderProfileRef");
            renderProfileVersionRef = Objects.requireNonNull(renderProfileVersionRef, "renderProfileVersionRef");
            expectedOutputSlotRef = required(expectedOutputSlotRef, "expectedOutputSlotRef");
            artifactVersionRef = Objects.requireNonNull(artifactVersionRef, "artifactVersionRef");
            contentDigest = sha256(contentDigest, "contentDigest");
            registrationReceiptRef = Objects.requireNonNull(registrationReceiptRef, "registrationReceiptRef");
            decoderProbeEvidenceRef = required(decoderProbeEvidenceRef, "decoderProbeEvidenceRef");
            currentRightsDecisionRef = required(currentRightsDecisionRef, "currentRightsDecisionRef");
            resultAuthorityRef = Objects.requireNonNull(resultAuthorityRef, "resultAuthorityRef");
            if (!jobRevisionRef.jobId().equals(logicalJobId)
                    || !resolvedPlanVersionRef.planId().equals(resolvedPlanRef.planId())
                    || !renderProfileVersionRef.profileRef().equals(renderProfileRef)
                    || !jobRevisionRef.tenantId().equals(resultAuthorityRef.tenantId())
                    || !jobRevisionRef.jobId().equals(resultAuthorityRef.jobId())
                    || jobRevisionRef.revision() != resultAuthorityRef.revision()
                    || !registrationReceiptRef.jobId().equals(logicalJobId)
                    || !registrationReceiptRef.artifactVersionRef().equals(artifactVersionRef)) {
                throw new IllegalArgumentException("recorder result identities are not internally joined");
            }
        }
    }

    public record JobRevisionRef(String tenantId, String jobId, long revision) {
        public JobRevisionRef {
            tenantId = required(tenantId, "tenantId");
            jobId = required(jobId, "jobId");
            if (revision < 1) throw new IllegalArgumentException("job revision must be positive");
        }
    }

    public record PlanIdentityRef(String tenantId, String planId) {
        public PlanIdentityRef {
            tenantId = required(tenantId, "tenantId");
            planId = required(planId, "planId");
        }
    }

    /** Existing attempt-output association is the durable store-owned registration receipt. */
    public record RegistrationReceiptRef(
            String owner,
            String tenantId,
            String jobId,
            int attemptNumber,
            MediaArtifactVersionReference artifactVersionRef) {
        public RegistrationReceiptRef {
            if (!"media_processing_attempt_outputs".equals(owner)) {
                throw new IllegalArgumentException("registration receipt must refer to the canonical attempt-output owner");
            }
            tenantId = required(tenantId, "tenantId");
            jobId = required(jobId, "jobId");
            if (attemptNumber < 1) throw new IllegalArgumentException("attemptNumber must be positive");
            artifactVersionRef = Objects.requireNonNull(artifactVersionRef, "artifactVersionRef");
        }
    }

    /** Exact canonical job row that owns the terminal result; it is not a publication claim. */
    public record ResultAuthorityRef(
            String owner, String tenantId, String jobId, long revision, int attemptNumber, long fencingToken) {
        public ResultAuthorityRef {
            if (!"media_processing_jobs".equals(owner)) {
                throw new IllegalArgumentException("result authority must refer to the canonical job owner");
            }
            tenantId = required(tenantId, "tenantId");
            jobId = required(jobId, "jobId");
            if (revision < 1) throw new IllegalArgumentException("result revision must be positive");
            if (attemptNumber < 1 || fencingToken < 1) {
                throw new IllegalArgumentException("result authority must bind the exact positive attempt fence");
            }
        }
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank() || !value.equals(value.trim())
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value;
    }

    private static String sha256(String value, String field) {
        String normalized = required(value, field);
        if (!normalized.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(field + " must be 64 lowercase hexadecimal characters");
        }
        return normalized;
    }

    private static String prefixedSha256(String value, String field) {
        String normalized = required(value, field);
        if (!normalized.matches("sha256:[0-9a-f]{64}")) {
            throw new IllegalArgumentException(field + " must be sha256:<64 lowercase hex>");
        }
        return normalized;
    }

    private static List<RenderSourceArtifactVersionRef> immutableSourceRefs(
            List<RenderSourceArtifactVersionRef> references) {
        List<RenderSourceArtifactVersionRef> copy = List.copyOf(
                Objects.requireNonNull(references, "exactSourceVersionRefs"));
        if (copy.isEmpty()) {
            throw new IllegalArgumentException("render evidence must cover exact source versions");
        }
        return copy;
    }

    private static void requireAttemptFence(int attemptNumber, long fencingToken) {
        if (attemptNumber < 1 || fencingToken < 1) {
            throw new IllegalArgumentException("render evidence must bind a positive attempt fence");
        }
    }
}
