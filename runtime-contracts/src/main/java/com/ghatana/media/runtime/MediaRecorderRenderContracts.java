package com.ghatana.media.runtime;

import com.ghatana.media.runtime.MediaRuntimeContracts.RenderPlanVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderProfileVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.CaptionTimingBinding;
import com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifactKind;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Typed local-render finalization evidence and result for PXD-288 recorder jobs. */
public final class MediaRecorderRenderContracts {
    public static final String CURRENT_RIGHTS_READBACK_VERSION = "media.recorder.current-rights-readback.v2";
    public static final String PDP_RECORDER_RENDER_RESULT_VERSION = "media.recorder.render-result.v2";
    public static final String RECORDER_RENDER_RESULT_VERSION = "media.recorder.render-result.v4";
    public static final String CAPTION_CUE_TIMING_SCHEMA_ID = "media.recorder.mapped-caption-cues.v1";

    private MediaRecorderRenderContracts() { }

    /**
     * Renderer-authored exact WebVTT companion metadata. The timing digest covers the ordered mapped cues used for
     * both WebVTT serialization and the MP4 mov_text input; the requirement binding remains the immutable
     * source/timeline proof supplied by the accepted render snapshot.
     */
    public record VerifiedCaptionWebVttCompanion(
            RequiredCompanionArtifactKind kind,
            String expectedOutputSlotRef,
            List<RenderSourceArtifactVersionRef> exactOrderedCaptionSourceVersionRefs,
            CaptionTimingBinding timingBinding,
            String cueTimingSchemaId,
            String cueTimingDigest,
            int cueCount,
            String contentType,
            String sha256,
            String playableOutputSha256,
            long sizeBytes) {
        public VerifiedCaptionWebVttCompanion {
            kind = Objects.requireNonNull(kind, "kind");
            if (kind != RequiredCompanionArtifactKind.CAPTION_WEBVTT_SIDECAR) {
                throw new IllegalArgumentException("verified caption companion kind is invalid");
            }
            expectedOutputSlotRef = required(expectedOutputSlotRef, "expectedOutputSlotRef");
            exactOrderedCaptionSourceVersionRefs = List.copyOf(Objects.requireNonNull(
                    exactOrderedCaptionSourceVersionRefs, "exactOrderedCaptionSourceVersionRefs"));
            if (exactOrderedCaptionSourceVersionRefs.isEmpty()) {
                throw new IllegalArgumentException("verified caption companion requires exact caption source versions");
            }
            timingBinding = Objects.requireNonNull(timingBinding, "timingBinding");
            if (!CAPTION_CUE_TIMING_SCHEMA_ID.equals(cueTimingSchemaId)) {
                throw new IllegalArgumentException("unsupported mapped caption cue timing schema");
            }
            cueTimingDigest = prefixedSha256(cueTimingDigest, "cueTimingDigest");
            if (cueCount < 0) throw new IllegalArgumentException("cueCount cannot be negative");
            if (!"text/vtt".equals(contentType)) throw new IllegalArgumentException("caption companion content type must be text/vtt");
            sha256 = MediaRecorderRenderContracts.sha256(sha256, "sha256");
            playableOutputSha256 = MediaRecorderRenderContracts.sha256(playableOutputSha256, "playableOutputSha256");
            if (sizeBytes < 1) throw new IllegalArgumentException("caption companion sizeBytes must be positive");
        }

        public Map<String, Object> toJsonValue() {
            return Map.ofEntries(
                    Map.entry("kind", kind.name()),
                    Map.entry("expectedOutputSlotRef", expectedOutputSlotRef),
                    Map.entry("exactOrderedCaptionSourceVersionRefs", exactOrderedCaptionSourceVersionRefs.stream()
                            .map(RenderSourceArtifactVersionRef::toJsonValue).toList()),
                    Map.entry("timingBinding", timingBinding.toJsonValue()),
                    Map.entry("cueTimingSchemaId", cueTimingSchemaId),
                    Map.entry("cueTimingDigest", cueTimingDigest),
                    Map.entry("cueCount", cueCount),
                    Map.entry("contentType", contentType),
                    Map.entry("sha256", sha256),
                    Map.entry("playableOutputSha256", playableOutputSha256),
                    Map.entry("sizeBytes", sizeBytes));
        }
    }

    /**
     * Deterministic idempotency key for the upload that registers one exact render attempt output slot.
     * Callers and the canonical job store must derive this from the persisted attempt identity and fence.
     */
    public static String renderOutputUploadIdempotencyKey(
            String tenantId, String jobId, String requestId, String requestFingerprint,
            int attemptNumber, long fencingToken, String outputSlotId) {
        String request = required(requestId, "requestId");
        String fingerprint = sha256(requestFingerprint, "requestFingerprint");
        requireAttemptFence(attemptNumber, fencingToken);
        String slot = required(outputSlotId, "outputSlotId");
        String attemptId = MediaAttemptId.fromPersistedKey(tenantId, jobId, attemptNumber);
        return "recorder-render-output:" + digestHex(
                "media.recorder.render-output-upload-key.v1\u0000" + attemptId + "\u0000" + request
                        + "\u0000" + fingerprint + "\u0000" + fencingToken + "\u0000" + slot);
    }

    /** Deterministic idempotency key for one companion artifact upload under the exact render attempt fence. */
    public static String renderCompanionUploadIdempotencyKey(
            String tenantId, String jobId, String requestId, String requestFingerprint,
            int attemptNumber, long fencingToken, String outputSlotId,
            RequiredCompanionArtifactKind kind) {
        String request = required(requestId, "requestId");
        String fingerprint = sha256(requestFingerprint, "requestFingerprint");
        requireAttemptFence(attemptNumber, fencingToken);
        String slot = required(outputSlotId, "outputSlotId");
        RequiredCompanionArtifactKind exactKind = Objects.requireNonNull(kind, "kind");
        if (exactKind != RequiredCompanionArtifactKind.CAPTION_WEBVTT_SIDECAR) {
            throw new IllegalArgumentException("unsupported render companion artifact kind");
        }
        String attemptId = MediaAttemptId.fromPersistedKey(tenantId, jobId, attemptNumber);
        return "recorder-render-companion:" + digestHex(
                "media.recorder.render-companion-upload-key.v1\u0000" + attemptId + "\u0000" + request
                        + "\u0000" + fingerprint + "\u0000" + fencingToken + "\u0000" + slot
                        + "\u0000" + exactKind.name());
    }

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

    /** Exact purpose fields accepted from the persisted job.submit.v1 request snapshot. */
    public record RenderPurposeBinding(String purpose, String purposeRef) {
        public RenderPurposeBinding {
            purpose = required(purpose, "purpose");
            purposeRef = required(purposeRef, "purposeRef");
            if (purpose.length() > 240 || purposeRef.length() > 256) {
                throw new IllegalArgumentException("purpose binding exceeds the job.submit.v1 field limits");
            }
        }

        /**
         * Reads only the immutable accepted snapshot. These values must be populated from the validated
         * job.submit.v1 outer request at admission; finalization never accepts caller plan/profile/job fields
         * as a substitute.
         */
        public static RenderPurposeBinding fromSnapshot(RenderSubmissionSnapshot snapshot) {
            Objects.requireNonNull(snapshot, "snapshot");
            var acceptedFields = snapshot.resolvedPurposeAndRightsDecisionRefs();
            Object purpose = acceptedFields.get("purpose");
            Object purposeRef = acceptedFields.get("purposeRef");
            if (!(purpose instanceof String purposeValue) || !(purposeRef instanceof String purposeRefValue)) {
                throw new IllegalArgumentException(
                        "submit-render v1 snapshot must retain exact purpose and purposeRef values");
            }
            return new RenderPurposeBinding(purposeValue, purposeRefValue);
        }

        String normalizedPurpose() {
            return purpose.toLowerCase(Locale.ROOT);
        }
    }

    /** One owner-authority revalidation decision bound to one exact source version. */
    public record SourceRightsDecisionRef(
            String authorityId,
            String decisionId,
            RenderSourceArtifactVersionRef exactSourceArtifactVersionRef,
            String purpose,
            Instant verifiedAt,
            Instant expiresAt,
            long revocationEpoch) {
        public SourceRightsDecisionRef {
            authorityId = required(authorityId, "authorityId");
            decisionId = required(decisionId, "decisionId");
            exactSourceArtifactVersionRef = Objects.requireNonNull(
                    exactSourceArtifactVersionRef, "exactSourceArtifactVersionRef");
            purpose = required(purpose, "purpose").toLowerCase(Locale.ROOT);
            verifiedAt = Objects.requireNonNull(verifiedAt, "verifiedAt");
            expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
            if (!expiresAt.isAfter(verifiedAt)) {
                throw new IllegalArgumentException("source rights decision must expire after verification");
            }
            if (revocationEpoch < 0) {
                throw new IllegalArgumentException("revocationEpoch cannot be negative");
            }
        }

        public boolean currentAt(Instant instant) {
            Instant now = Objects.requireNonNull(instant, "instant");
            return !verifiedAt.isAfter(now) && expiresAt.isAfter(now);
        }
    }

    /**
     * Fresh positive, per-source readback from the existing source-rights authority. The list is one-to-one
     * and in snapshot order; no aggregate owner decision is represented. The canonical job store checks the
     * exact snapshot/attempt join and each validity interval, but it does not replace source or policy authority.
     */
    public record CurrentRightsReadback(
            String schemaVersion,
            RenderPurposeBinding purposeBinding,
            String requestId,
            String requestFingerprint,
            String logicalJobId,
            int attemptNumber,
            long fencingToken,
            String sourceSnapshotId,
            String sourceSnapshotDigest,
            List<RenderSourceArtifactVersionRef> exactSourceVersionRefs,
            List<SourceRightsDecisionRef> sourceRightsDecisionRefs,
            RenderPlanVersionRef resolvedPlanVersionRef,
            String renderProfileRef,
            String renderProfileVersionRef,
            String expectedOutputSlotRef) {
        public CurrentRightsReadback {
            if (!CURRENT_RIGHTS_READBACK_VERSION.equals(schemaVersion)) {
                throw new IllegalArgumentException("unsupported current rights readback schema version");
            }
            purposeBinding = Objects.requireNonNull(purposeBinding, "purposeBinding");
            requestId = required(requestId, "requestId");
            requestFingerprint = sha256(requestFingerprint, "requestFingerprint");
            logicalJobId = required(logicalJobId, "logicalJobId");
            requireAttemptFence(attemptNumber, fencingToken);
            sourceSnapshotId = required(sourceSnapshotId, "sourceSnapshotId");
            sourceSnapshotDigest = prefixedSha256(sourceSnapshotDigest, "sourceSnapshotDigest");
            exactSourceVersionRefs = immutableSourceRefs(exactSourceVersionRefs);
            sourceRightsDecisionRefs = immutableRightsRefs(
                    sourceRightsDecisionRefs, exactSourceVersionRefs, purposeBinding);
            resolvedPlanVersionRef = Objects.requireNonNull(resolvedPlanVersionRef, "resolvedPlanVersionRef");
            renderProfileRef = required(renderProfileRef, "renderProfileRef");
            renderProfileVersionRef = required(renderProfileVersionRef, "renderProfileVersionRef");
            expectedOutputSlotRef = required(expectedOutputSlotRef, "expectedOutputSlotRef");
        }

        /** Every source decision must still be inside its own authoritative freshness interval. */
        public boolean currentAt(Instant instant) {
            Objects.requireNonNull(instant, "instant");
            return sourceRightsDecisionRefs.stream().allMatch(reference -> reference.currentAt(instant));
        }
    }

    /** Durable upload-session identity for the registered output; its fingerprint is rederived from persisted fields. */
    public record UploadReceiptIdentity(String uploadSessionId, String idempotencyKey, String requestFingerprint) {
        public UploadReceiptIdentity {
            uploadSessionId = required(uploadSessionId, "uploadSessionId");
            idempotencyKey = required(idempotencyKey, "idempotencyKey");
            requestFingerprint = prefixedSha256(requestFingerprint, "uploadRequestFingerprint");
            if (uploadSessionId.length() > 255 || idempotencyKey.length() > 255) {
                throw new IllegalArgumentException("upload receipt identity exceeds persisted field limits");
            }
        }
    }

    /** One exact uploaded companion artifact and its attempt-scoped upload receipt. */
    public record CompanionArtifactFinalizationEvidence(
            VerifiedCaptionWebVttCompanion verifiedCompanion,
            MediaArtifactVersionReference artifactVersionRef,
            String contentDigest,
            UploadReceiptIdentity uploadReceiptIdentity) {
        public CompanionArtifactFinalizationEvidence {
            verifiedCompanion = Objects.requireNonNull(verifiedCompanion, "verifiedCompanion");
            artifactVersionRef = Objects.requireNonNull(artifactVersionRef, "artifactVersionRef");
            contentDigest = sha256(contentDigest, "contentDigest");
            uploadReceiptIdentity = Objects.requireNonNull(uploadReceiptIdentity, "uploadReceiptIdentity");
            if (!contentDigest.equals(verifiedCompanion.sha256())) {
                throw new IllegalArgumentException("companion upload digest must match the verified sidecar digest");
            }
        }
    }

    /** Inputs to the canonical job-store finalizer; the store creates registration/result-authority refs. */
    public record FinalizationEvidence(
            MediaArtifactVersionReference artifactVersionRef,
            String contentDigest,
            UploadReceiptIdentity uploadReceiptIdentity,
            DecoderProbeEvidence decoderProbeEvidence,
            CurrentRightsReadback currentRightsReadback,
            List<CompanionArtifactFinalizationEvidence> companionArtifacts) {
        public FinalizationEvidence {
            artifactVersionRef = Objects.requireNonNull(artifactVersionRef, "artifactVersionRef");
            contentDigest = sha256(contentDigest, "contentDigest");
            uploadReceiptIdentity = Objects.requireNonNull(uploadReceiptIdentity, "uploadReceiptIdentity");
            decoderProbeEvidence = Objects.requireNonNull(decoderProbeEvidence, "decoderProbeEvidence");
            currentRightsReadback = Objects.requireNonNull(currentRightsReadback, "currentRightsReadback");
            companionArtifacts = List.copyOf(Objects.requireNonNull(companionArtifacts, "companionArtifacts"));
            if (companionArtifacts.size() > 1) {
                throw new IllegalArgumentException("render finalization supports at most one caption companion");
            }
            if (!artifactVersionRef.equals(decoderProbeEvidence.artifactVersionRef())
                    || !contentDigest.equals(decoderProbeEvidence.contentDigest())) {
                throw new IllegalArgumentException("decoder/probe evidence must bind the exact output artifact digest");
            }
        }

        public FinalizationEvidence(
                MediaArtifactVersionReference artifactVersionRef,
                String contentDigest,
                UploadReceiptIdentity uploadReceiptIdentity,
                DecoderProbeEvidence decoderProbeEvidence,
                CurrentRightsReadback currentRightsReadback) {
            this(artifactVersionRef, contentDigest, uploadReceiptIdentity, decoderProbeEvidence,
                    currentRightsReadback, List.of());
        }

        /** Checks every caller-supplied identity against the canonical accepted job and current fence. */
        public void validateAgainst(
                MediaRuntimeContracts.ProcessingJob job,
                MediaRuntimeContracts.ProcessingAttempt attempt,
                MediaRuntimeContracts.JobLease lease,
                RenderSubmissionSnapshot snapshot,
                Instant now) {
            validateAgainst(job, attempt, lease, snapshot, now, false);
        }

        /** Validates recovery evidence under a newer job lease while retaining the original effect-attempt fence. */
        public void validateForReconciliation(
                MediaRuntimeContracts.ProcessingJob job,
                MediaRuntimeContracts.ProcessingAttempt attempt,
                MediaRuntimeContracts.JobLease reconciliationLease,
                RenderSubmissionSnapshot snapshot,
                Instant now) {
            validateAgainst(job, attempt, reconciliationLease, snapshot, now, true);
        }

        private void validateAgainst(
                MediaRuntimeContracts.ProcessingJob job,
                MediaRuntimeContracts.ProcessingAttempt attempt,
                MediaRuntimeContracts.JobLease lease,
                RenderSubmissionSnapshot snapshot,
                Instant now,
                boolean reconciliation) {
            Objects.requireNonNull(job, "job");
            Objects.requireNonNull(attempt, "attempt");
            Objects.requireNonNull(lease, "lease");
            Objects.requireNonNull(snapshot, "snapshot");
            Objects.requireNonNull(now, "now");
            if (job.jobType() != MediaRuntimeContracts.JobType.RENDER
                    || job.status() != (reconciliation
                            ? MediaRuntimeContracts.JobStatus.OUTCOME_UNKNOWN
                            : MediaRuntimeContracts.JobStatus.RUNNING)
                    || !RenderSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                    || !Long.valueOf(1L).equals(job.canonicalTargetOperationVersion())
                    || !job.tenantId().equals(lease.tenantId()) || !job.jobId().equals(lease.jobId())
                    || (reconciliation
                            ? lease.fencingToken() <= attempt.fencingToken()
                            : lease.fencingToken() != attempt.fencingToken())
                    || !lease.expiresAt().isAfter(now)
                    || !job.jobId().equals(attempt.jobId())
                    || !job.tenantId().equals(attempt.tenantId())
                    || !job.requestId().equals(attempt.requestId())
                    || !job.requestFingerprint().equals(attempt.requestFingerprint())
                    || attempt.executionKind() != MediaRuntimeContracts.AttemptExecutionKind.LOCAL_RENDER
                    || reconciliation && attempt.finality() != MediaRuntimeContracts.AttemptFinality.UNKNOWN
                    || !attempt.outputSlotId().equals(snapshot.outputSlotId())
                    || !job.requestId().equals(snapshot.requestId())
                    || !job.requestFingerprint().equals(snapshot.requestFingerprint())
                    || !uploadReceiptIdentity.idempotencyKey().equals(renderOutputUploadIdempotencyKey(
                            job.tenantId(), job.jobId(), job.requestId(), job.requestFingerprint(),
                            attempt.attemptNumber(), attempt.fencingToken(), snapshot.outputSlotId()))) {
                throw new IllegalArgumentException(reconciliation
                        ? "recorder render reconciliation does not match the unknown job and distinct current lease fence"
                        : "recorder render finalization does not match the running job attempt fence");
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
                    || !rights.purposeBinding().equals(RenderPurposeBinding.fromSnapshot(snapshot))
                    || !rights.resolvedPlanVersionRef().equals(snapshot.resolvedPlan())
                    || !rights.renderProfileRef().equals(snapshot.renderProfile().profileRef())
                    || !rights.renderProfileVersionRef().equals(snapshot.renderProfile().profileVersionRef())
                    || !rights.expectedOutputSlotRef().equals(snapshot.outputSlotId())
                    || !rights.currentAt(now)) {
                throw new IllegalArgumentException(
                        "current rights readback does not cover the exact live render attempt");
            }
            validateCompanionArtifacts(job, attempt, snapshot);
        }

        private void validateCompanionArtifacts(
                MediaRuntimeContracts.ProcessingJob job,
                MediaRuntimeContracts.ProcessingAttempt attempt,
                RenderSubmissionSnapshot snapshot) {
            List<RequiredCompanionArtifact> required = snapshot.requiredCompanionArtifacts();
            if (required.size() != companionArtifacts.size()) {
                throw new IllegalArgumentException(
                        "caption companion finalization must exactly satisfy the accepted snapshot requirement");
            }
            for (int index = 0; index < required.size(); index++) {
                RequiredCompanionArtifact expected = required.get(index);
                CompanionArtifactFinalizationEvidence actual = companionArtifacts.get(index);
                VerifiedCaptionWebVttCompanion verified = actual.verifiedCompanion();
                if (verified.kind() != expected.kind()
                        || !verified.expectedOutputSlotRef().equals(expected.expectedOutputSlotRef())
                        || !verified.expectedOutputSlotRef().equals(snapshot.outputSlotId())
                        || !verified.exactOrderedCaptionSourceVersionRefs().equals(
                                expected.exactOrderedCaptionSourceVersionRefs())
                        || !verified.timingBinding().equals(expected.timingBinding())
                        || !verified.playableOutputSha256().equals(contentDigest)
                        || verified.exactOrderedCaptionSourceVersionRefs().stream()
                                .anyMatch(source -> !source.tenantId().equals(job.tenantId()))
                        || !actual.contentDigest().equals(verified.sha256())
                        || !actual.uploadReceiptIdentity().idempotencyKey().equals(
                                renderCompanionUploadIdempotencyKey(job.tenantId(), job.jobId(), job.requestId(),
                                        job.requestFingerprint(), attempt.attemptNumber(), attempt.fencingToken(),
                                        expected.expectedOutputSlotRef(), expected.kind()))) {
                    throw new IllegalArgumentException(
                            "caption companion finalization does not match the exact snapshot, artifact, or attempt upload fence");
                }
            }
        }

    }

    /** Canonical attempt-scoped registration receipt for a non-playable companion artifact. */
    public record CompanionRegistrationReceiptRef(
            String owner,
            String tenantId,
            String jobId,
            int attemptNumber,
            RequiredCompanionArtifactKind kind,
            String expectedOutputSlotRef,
            MediaArtifactVersionReference artifactVersionRef) {
        public CompanionRegistrationReceiptRef {
            if (!"media_processing_attempt_outputs".equals(owner)) {
                throw new IllegalArgumentException("companion registration receipt owner is invalid");
            }
            tenantId = required(tenantId, "tenantId");
            jobId = required(jobId, "jobId");
            if (attemptNumber < 1) throw new IllegalArgumentException("attemptNumber must be positive");
            kind = Objects.requireNonNull(kind, "kind");
            if (kind != RequiredCompanionArtifactKind.CAPTION_WEBVTT_SIDECAR) {
                throw new IllegalArgumentException("companion registration receipt kind is invalid");
            }
            expectedOutputSlotRef = required(expectedOutputSlotRef, "expectedOutputSlotRef");
            artifactVersionRef = Objects.requireNonNull(artifactVersionRef, "artifactVersionRef");
        }
    }

    /** Persisted companion result; it does not enter the playable output-version list. */
    public record CompanionArtifactResult(
            VerifiedCaptionWebVttCompanion verifiedCompanion,
            MediaArtifactVersionReference artifactVersionRef,
            String contentDigest,
            CompanionRegistrationReceiptRef registrationReceiptRef,
            UploadReceiptIdentity uploadReceiptIdentity) {
        public CompanionArtifactResult {
            verifiedCompanion = Objects.requireNonNull(verifiedCompanion, "verifiedCompanion");
            artifactVersionRef = Objects.requireNonNull(artifactVersionRef, "artifactVersionRef");
            contentDigest = sha256(contentDigest, "contentDigest");
            registrationReceiptRef = Objects.requireNonNull(registrationReceiptRef, "registrationReceiptRef");
            uploadReceiptIdentity = Objects.requireNonNull(uploadReceiptIdentity, "uploadReceiptIdentity");
            if (!contentDigest.equals(verifiedCompanion.sha256())
                    || !artifactVersionRef.equals(registrationReceiptRef.artifactVersionRef())
                    || verifiedCompanion.kind() != registrationReceiptRef.kind()
                    || !verifiedCompanion.expectedOutputSlotRef().equals(
                            registrationReceiptRef.expectedOutputSlotRef())) {
                throw new IllegalArgumentException("companion result artifact and registration receipt are not joined");
            }
        }

        public Map<String, Object> toJsonValue() {
            return Map.of(
                    "verifiedCompanion", verifiedCompanion.toJsonValue(),
                    "artifactVersionRef", Map.of("artifactId", artifactVersionRef.artifactId(),
                            "versionId", artifactVersionRef.versionId()),
                    "contentDigest", contentDigest,
                    "registrationReceiptRef", Map.of("owner", registrationReceiptRef.owner(),
                            "tenantId", registrationReceiptRef.tenantId(), "jobId", registrationReceiptRef.jobId(),
                            "attemptNumber", registrationReceiptRef.attemptNumber(), "kind", registrationReceiptRef.kind().name(),
                            "expectedOutputSlotRef", registrationReceiptRef.expectedOutputSlotRef()),
                    "uploadReceiptIdentity", Map.of("uploadSessionId", uploadReceiptIdentity.uploadSessionId(),
                            "idempotencyKey", uploadReceiptIdentity.idempotencyKey(),
                            "requestFingerprint", uploadReceiptIdentity.requestFingerprint()));
        }
    }

    /** Typed PXD-288 result persisted inside the canonical ProcessingJob result. */
    public record RecorderRenderResult(
            String schemaVersion,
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
            UploadReceiptIdentity uploadReceiptIdentity,
            String decoderProbeEvidenceRef,
            RenderPurposeBinding purposeBinding,
            List<SourceRightsDecisionRef> sourceRightsDecisionRefs,
            ResultAuthorityRef resultAuthorityRef,
            List<CompanionArtifactResult> companionArtifacts) {
        public RecorderRenderResult {
            if (!RECORDER_RENDER_RESULT_VERSION.equals(schemaVersion)) {
                throw new IllegalArgumentException("unsupported recorder render result schema version");
            }
            requestId = required(requestId, "requestId");
            requestFingerprint = sha256(requestFingerprint, "requestFingerprint");
            logicalJobId = required(logicalJobId, "logicalJobId");
            jobRevisionRef = Objects.requireNonNull(jobRevisionRef, "jobRevisionRef");
            sourceSnapshotId = required(sourceSnapshotId, "sourceSnapshotId");
            sourceSnapshotDigest = prefixedSha256(sourceSnapshotDigest, "sourceSnapshotDigest");
            resolvedPlanRef = Objects.requireNonNull(resolvedPlanRef, "resolvedPlanRef");
            resolvedPlanVersionRef = Objects.requireNonNull(resolvedPlanVersionRef, "resolvedPlanVersionRef");
            renderProfileRef = required(renderProfileRef, "renderProfileRef");
            renderProfileVersionRef = Objects.requireNonNull(renderProfileVersionRef, "renderProfileVersionRef");
            expectedOutputSlotRef = required(expectedOutputSlotRef, "expectedOutputSlotRef");
            artifactVersionRef = Objects.requireNonNull(artifactVersionRef, "artifactVersionRef");
            contentDigest = sha256(contentDigest, "contentDigest");
            registrationReceiptRef = Objects.requireNonNull(registrationReceiptRef, "registrationReceiptRef");
            uploadReceiptIdentity = Objects.requireNonNull(uploadReceiptIdentity, "uploadReceiptIdentity");
            decoderProbeEvidenceRef = required(decoderProbeEvidenceRef, "decoderProbeEvidenceRef");
            purposeBinding = Objects.requireNonNull(purposeBinding, "purposeBinding");
            exactSourceVersionRefs = immutableSourceRefs(exactSourceVersionRefs);
            sourceRightsDecisionRefs = immutableRightsRefs(
                    sourceRightsDecisionRefs, exactSourceVersionRefs, purposeBinding);
            resultAuthorityRef = Objects.requireNonNull(resultAuthorityRef, "resultAuthorityRef");
            companionArtifacts = List.copyOf(Objects.requireNonNull(companionArtifacts, "companionArtifacts"));
            if (companionArtifacts.size() > 1) {
                throw new IllegalArgumentException("recorder render result supports at most one caption companion");
            }
            if (!jobRevisionRef.jobId().equals(logicalJobId)
                    || !resolvedPlanVersionRef.planId().equals(resolvedPlanRef.planId())
                    || !renderProfileVersionRef.profileRef().equals(renderProfileRef)
                    || !jobRevisionRef.tenantId().equals(resultAuthorityRef.tenantId())
                    || !jobRevisionRef.jobId().equals(resultAuthorityRef.jobId())
                    || jobRevisionRef.revision() != resultAuthorityRef.revision()
                    || !registrationReceiptRef.jobId().equals(logicalJobId)
                    || registrationReceiptRef.attemptNumber() != resultAuthorityRef.attemptNumber()
                    || !registrationReceiptRef.artifactVersionRef().equals(artifactVersionRef)) {
                throw new IllegalArgumentException("recorder result identities are not internally joined");
            }
            if (!uploadReceiptIdentity.idempotencyKey().equals(renderOutputUploadIdempotencyKey(
                    jobRevisionRef.tenantId(), logicalJobId, requestId, requestFingerprint,
                    resultAuthorityRef.attemptNumber(), resultAuthorityRef.fencingToken(), expectedOutputSlotRef))) {
                throw new IllegalArgumentException("recorder upload receipt is not bound to the exact render attempt output slot");
            }
            for (CompanionArtifactResult companion : companionArtifacts) {
                VerifiedCaptionWebVttCompanion verified = companion.verifiedCompanion();
                CompanionRegistrationReceiptRef receipt = companion.registrationReceiptRef();
                if (!verified.expectedOutputSlotRef().equals(expectedOutputSlotRef)
                        || !verified.playableOutputSha256().equals(contentDigest)
                        || !receipt.tenantId().equals(jobRevisionRef.tenantId())
                        || !receipt.jobId().equals(logicalJobId)
                        || receipt.attemptNumber() != resultAuthorityRef.attemptNumber()
                        || !orderedSubsequence(verified.exactOrderedCaptionSourceVersionRefs(), exactSourceVersionRefs)
                        || !companion.uploadReceiptIdentity().idempotencyKey().equals(
                                renderCompanionUploadIdempotencyKey(jobRevisionRef.tenantId(), logicalJobId,
                                        requestId, requestFingerprint, resultAuthorityRef.attemptNumber(),
                                        resultAuthorityRef.fencingToken(), expectedOutputSlotRef, verified.kind()))) {
                    throw new IllegalArgumentException(
                            "recorder companion result is not joined to the exact playable output, sources, and attempt fence");
                }
            }
        }

        /**
         * Closed P1 owner-wire projection. Internal attempt receipts and renderer proof details remain in the
         * v4 attempt record; only the declared v2 result fields are persisted on the job and exposed by inspect.
         */
        public Map<String, Object> toPdpV2JsonValue() {
            Map<String, Object> jobRevision = Map.of(
                    "tenantId", jobRevisionRef.tenantId(),
                    "jobId", jobRevisionRef.jobId(),
                    "revision", jobRevisionRef.revision());
            Map<String, Object> planIdentity = Map.of(
                    "tenantId", resolvedPlanRef.tenantId(),
                    "planId", resolvedPlanRef.planId());
            Map<String, Object> planVersion = Map.of(
                    "tenantId", resolvedPlanVersionRef.tenantId(),
                    "planId", resolvedPlanVersionRef.planId(),
                    "fingerprint", resolvedPlanVersionRef.fingerprint());
            Map<String, Object> profileVersion = Map.of(
                    "profileRef", renderProfileVersionRef.profileRef(),
                    "profileVersion", renderProfileVersionRef.profileVersion(),
                    "profileVersionRef", renderProfileVersionRef.profileVersionRef(),
                    "configurationDigest", renderProfileVersionRef.configurationDigest());
            Map<String, Object> playableArtifact = Map.of(
                    "artifactId", artifactVersionRef.artifactId(),
                    "versionId", artifactVersionRef.versionId());
            Map<String, Object> registrationReceipt = Map.of(
                    "owner", registrationReceiptRef.owner(),
                    "tenantId", registrationReceiptRef.tenantId(),
                    "jobId", registrationReceiptRef.jobId(),
                    "attemptNumber", registrationReceiptRef.attemptNumber(),
                    "artifactVersionRef", Map.of(
                            "artifactId", registrationReceiptRef.artifactVersionRef().artifactId(),
                            "versionId", registrationReceiptRef.artifactVersionRef().versionId()));
            Map<String, Object> purpose = Map.of(
                    "purpose", purposeBinding.purpose(),
                    "purposeRef", purposeBinding.purposeRef());
            List<Map<String, Object>> sourceRefs = exactSourceVersionRefs.stream()
                    .map(RecorderRenderResult::pdpArtifactVersionRef).toList();
            List<Map<String, Object>> rightsRefs = sourceRightsDecisionRefs.stream()
                    .map(RecorderRenderResult::pdpRightsDecisionRef).toList();
            List<Map<String, Object>> companions = companionArtifacts.stream()
                    .map(RecorderRenderResult::pdpCompanionArtifact).toList();
            Map<String, Object> authority = Map.of(
                    "owner", resultAuthorityRef.owner(),
                    "tenantId", resultAuthorityRef.tenantId(),
                    "jobId", resultAuthorityRef.jobId(),
                    "revision", resultAuthorityRef.revision(),
                    "attemptNumber", resultAuthorityRef.attemptNumber(),
                    "fencingToken", resultAuthorityRef.fencingToken());
            return Map.ofEntries(
                    Map.entry("schemaVersion", PDP_RECORDER_RENDER_RESULT_VERSION),
                    Map.entry("requestId", requestId),
                    Map.entry("requestFingerprint", requestFingerprint),
                    Map.entry("logicalJobId", logicalJobId),
                    Map.entry("jobRevisionRef", jobRevision),
                    Map.entry("sourceSnapshotId", sourceSnapshotId),
                    Map.entry("sourceSnapshotDigest", sourceSnapshotDigest),
                    Map.entry("exactSourceVersionRefs", sourceRefs),
                    Map.entry("resolvedPlanRef", planIdentity),
                    Map.entry("resolvedPlanVersionRef", planVersion),
                    Map.entry("renderProfileRef", renderProfileRef),
                    Map.entry("renderProfileVersionRef", profileVersion),
                    Map.entry("expectedOutputSlotRef", expectedOutputSlotRef),
                    Map.entry("artifactVersionRef", playableArtifact),
                    Map.entry("contentDigest", contentDigest),
                    Map.entry("registrationReceiptRef", registrationReceipt),
                    Map.entry("decoderProbeEvidenceRef", decoderProbeEvidenceRef),
                    Map.entry("purposeBinding", purpose),
                    Map.entry("sourceRightsDecisionRefs", rightsRefs),
                    Map.entry("resultAuthorityRef", authority),
                    Map.entry("companionArtifacts", companions));
        }

        private static Map<String, Object> pdpArtifactVersionRef(RenderSourceArtifactVersionRef ref) {
            return Map.of("tenantId", ref.tenantId(), "artifactId", ref.artifactId(), "versionId", ref.versionId());
        }

        private static Map<String, Object> pdpRightsDecisionRef(SourceRightsDecisionRef ref) {
            return Map.of(
                    "authorityId", ref.authorityId(),
                    "decisionId", ref.decisionId(),
                    "exactSourceArtifactVersionRef", pdpArtifactVersionRef(ref.exactSourceArtifactVersionRef()),
                    "purpose", ref.purpose(),
                    "verifiedAt", ref.verifiedAt().toString(),
                    "expiresAt", ref.expiresAt().toString(),
                    "revocationEpoch", ref.revocationEpoch());
        }

        private static Map<String, Object> pdpCompanionArtifact(CompanionArtifactResult companion) {
            VerifiedCaptionWebVttCompanion verified = companion.verifiedCompanion();
            CompanionRegistrationReceiptRef receipt = companion.registrationReceiptRef();
            Map<String, Object> companionArtifactVersion = Map.of(
                    "tenantId", receipt.tenantId(),
                    "artifactId", companion.artifactVersionRef().artifactId(),
                    "versionId", companion.artifactVersionRef().versionId());
            Map<String, Object> companionReceipt = Map.of(
                    "owner", receipt.owner(),
                    "tenantId", receipt.tenantId(),
                    "jobId", receipt.jobId(),
                    "attemptNumber", receipt.attemptNumber(),
                    "artifactVersionRef", companionArtifactVersion);
            List<Map<String, Object>> captionSources = verified.exactOrderedCaptionSourceVersionRefs().stream()
                    .map(RecorderRenderResult::pdpArtifactVersionRef).toList();
            return Map.of(
                    "kind", verified.kind().name(),
                    "expectedOutputSlotRef", verified.expectedOutputSlotRef(),
                    "tenantId", receipt.tenantId(),
                    "artifactVersionRef", companionArtifactVersion,
                    "contentDigest", companion.contentDigest(),
                    "exactCaptionSourceVersionRefs", captionSources,
                    "captionCueTimingDigest", verified.cueTimingDigest(),
                    "registrationReceiptRef", companionReceipt);
        }

        public RecorderRenderResult(
                String schemaVersion,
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
                UploadReceiptIdentity uploadReceiptIdentity,
                String decoderProbeEvidenceRef,
                RenderPurposeBinding purposeBinding,
                List<SourceRightsDecisionRef> sourceRightsDecisionRefs,
                ResultAuthorityRef resultAuthorityRef) {
            this(schemaVersion, requestId, requestFingerprint, logicalJobId, jobRevisionRef, sourceSnapshotId,
                    sourceSnapshotDigest, exactSourceVersionRefs, resolvedPlanRef, resolvedPlanVersionRef,
                    renderProfileRef, renderProfileVersionRef, expectedOutputSlotRef, artifactVersionRef,
                    contentDigest, registrationReceiptRef, uploadReceiptIdentity, decoderProbeEvidenceRef,
                    purposeBinding, sourceRightsDecisionRefs, resultAuthorityRef, List.of());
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

    private static String digestHex(String value) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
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

    private static boolean orderedSubsequence(
            List<RenderSourceArtifactVersionRef> expected,
            List<RenderSourceArtifactVersionRef> orderedSources) {
        int sourceIndex = 0;
        for (RenderSourceArtifactVersionRef reference : expected) {
            while (sourceIndex < orderedSources.size() && !reference.equals(orderedSources.get(sourceIndex))) {
                sourceIndex++;
            }
            if (sourceIndex == orderedSources.size()) return false;
            sourceIndex++;
        }
        return true;
    }

    private static List<SourceRightsDecisionRef> immutableRightsRefs(
            List<SourceRightsDecisionRef> references,
            List<RenderSourceArtifactVersionRef> exactSources,
            RenderPurposeBinding purposeBinding) {
        List<SourceRightsDecisionRef> copy = List.copyOf(
                Objects.requireNonNull(references, "sourceRightsDecisionRefs"));
        if (copy.isEmpty() || copy.size() != exactSources.size()) {
            throw new IllegalArgumentException("source rights decisions must cover every exact source version");
        }
        Set<DecisionIdentity> decisionKeys = new HashSet<>();
        for (int index = 0; index < copy.size(); index++) {
            SourceRightsDecisionRef decision = Objects.requireNonNull(copy.get(index), "sourceRightsDecisionRef");
            if (!decision.exactSourceArtifactVersionRef().equals(exactSources.get(index))) {
                throw new IllegalArgumentException(
                        "source rights decisions must preserve the exact snapshot source order");
            }
            if (!decision.purpose().equals(purposeBinding.normalizedPurpose())) {
                throw new IllegalArgumentException("source rights decision purpose does not match the accepted request");
            }
            if (!decisionKeys.add(new DecisionIdentity(decision.authorityId(), decision.decisionId()))) {
                throw new IllegalArgumentException("source rights decision references must be one-to-one");
            }
        }
        return copy;
    }

    private record DecisionIdentity(String authorityId, String decisionId) { }

    private static void requireAttemptFence(int attemptNumber, long fencingToken) {
        if (attemptNumber < 1 || fencingToken < 1) {
            throw new IllegalArgumentException("render evidence must bind a positive attempt fence");
        }
    }
}
