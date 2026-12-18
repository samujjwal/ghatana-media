package com.ghatana.media.runtime;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/** Immutable owner-accepted transcode intent. The snapshot conveys no current authority. */
public record MediaTranscodeSubmissionSnapshot(
        String schemaVersion,
        String tenantId,
        String principalId,
        String jobId,
        String originalSubmitRequestId,
        String targetOperationRef,
        long targetOperationVersion,
        String targetSchemaDigest,
        String capabilityRef,
        String profileRef,
        String profileVersion,
        String profileVersionRef,
        String acceptedPurpose,
        String acceptedPurposeRef,
        String originalSubmissionFingerprint,
        Inputs inputs) {

    public static final String SCHEMA_VERSION = "media.transcode-submission-snapshot.v1";
    public static final String CAPABILITY_REF = "media.deliver.transcode";
    public static final String OPERATION_REF = "media.operation.capability.media-deliver-transcode";
    public static final long OPERATION_VERSION = 1;
    /** The owner reserves the first attempt and fence atomically with an accepted transcode. */
    public static final int FIRST_ATTEMPT = 1;
    public static final long INITIAL_RESERVATION_FENCE = 1;

    public MediaTranscodeSubmissionSnapshot {
        if (!SCHEMA_VERSION.equals(schemaVersion) || !OPERATION_REF.equals(targetOperationRef)
                || targetOperationVersion != OPERATION_VERSION || !CAPABILITY_REF.equals(capabilityRef)) {
            throw new IllegalArgumentException("Unsupported transcode acceptance snapshot or operation");
        }
        bounded(tenantId, 128, "tenantId");
        bounded(principalId, 128, "principalId");
        bounded(jobId, 128, "jobId");
        bounded(originalSubmitRequestId, 128, "originalSubmitRequestId");
        bounded(profileRef, 384, "profileRef");
        bounded(profileVersion, 128, "profileVersion");
        bounded(profileVersionRef, 384, "profileVersionRef");
        bounded(acceptedPurpose, 384, "acceptedPurpose");
        bounded(acceptedPurposeRef, 384, "acceptedPurposeRef");
        requireDigest(targetSchemaDigest, "targetSchemaDigest");
        requireDigest(originalSubmissionFingerprint, "originalSubmissionFingerprint");
        Objects.requireNonNull(inputs, "inputs");
    }

    /** Source kind, delivery profile and required parameters of the closed canonical transcode request. */
    public record Inputs(
            String sourceKind,
            MediaArtifactVersionReference source,
            String sourceRef,
            String profileId,
            String profileVersion,
            String destinationRef,
            String deliveryProfileRef,
            List<String> expectedSourceVersionRefs) {

        public Inputs {
            if (!"accepted-media-artifact".equals(sourceKind) && !"composition".equals(sourceKind)) {
                throw new IllegalArgumentException("Unsupported transcode source kind");
            }
            Objects.requireNonNull(source, "source");
            if (!source.artifactId().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
                throw new IllegalArgumentException("Invalid canonical transcode source ID");
            }
            if (sourceRef != null) bounded(sourceRef, 384, "sourceRef");
            if (profileId == null || !profileId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                    || profileVersion == null || !profileVersion.matches("[A-Za-z0-9][A-Za-z0-9.+:-]{0,127}")) {
                throw new IllegalArgumentException("Transcode acceptance requires the exact delivery profile version");
            }
            bounded(destinationRef, 384, "destinationRef");
            bounded(deliveryProfileRef, 384, "deliveryProfileRef");
            Objects.requireNonNull(expectedSourceVersionRefs, "expectedSourceVersionRefs");
            if (expectedSourceVersionRefs.isEmpty() || expectedSourceVersionRefs.size() > 64) {
                throw new IllegalArgumentException("Transcode acceptance requires 1..64 expected source versions");
            }
            expectedSourceVersionRefs = List.copyOf(expectedSourceVersionRefs);
            expectedSourceVersionRefs.forEach(ref -> bounded(ref, 384, "expectedSourceVersionRef"));
        }
    }

    /**
     * Acceptance facts for a pre-worker reservation. Retained decision references are historical and ordered:
     * profile decision first, source-rights decision second, policy decision third.
     */
    public record ReservationFacts(String profileConfigurationDigest, long maximumInputBytes, long maximumOutputBytes,
                                   int maximumAttempts, long maximumCostUnits, List<String> acceptanceAuthorityDecisionRefs,
                                   long maximumDurationMs) {
        /** Older reservations did not retain the requested duration. Zero cannot authorize dispatch. */
        public ReservationFacts(String profileConfigurationDigest, long maximumInputBytes, long maximumOutputBytes,
                                int maximumAttempts, long maximumCostUnits, List<String> acceptanceAuthorityDecisionRefs) {
            this(profileConfigurationDigest, maximumInputBytes, maximumOutputBytes, maximumAttempts,
                    maximumCostUnits, acceptanceAuthorityDecisionRefs, 0);
        }

        public ReservationFacts {
            if (profileConfigurationDigest == null || !profileConfigurationDigest.matches("sha256:[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Transcode reservation requires an exact profile configuration digest");
            }
            if (maximumInputBytes < 1 || maximumOutputBytes < 1 || maximumAttempts < 1 || maximumCostUnits < 0
                    || maximumDurationMs < 0) {
                throw new IllegalArgumentException("Transcode reservation requires a validated resource budget");
            }
            acceptanceAuthorityDecisionRefs = List.copyOf(acceptanceAuthorityDecisionRefs);
            if (acceptanceAuthorityDecisionRefs.isEmpty()) {
                throw new IllegalArgumentException("Transcode reservation requires acceptance authority evidence");
            }
            acceptanceAuthorityDecisionRefs.forEach(ref -> bounded(ref, 384, "acceptanceAuthorityDecisionRef"));
        }

        /** Returns the profile-owner decision in the reserved first slot. Later authority refs cannot substitute. */
        public String profileDecisionRef() {
            return acceptanceAuthorityDecisionRefs.getFirst();
        }
    }

    /** Fresh trusted host decisions for one exact activation or pre-crossing fence. */
    public record DispatchAuthority(String tenantId, String principalId, String jobId, String requestFingerprint,
                                    String dispatchIntentId, long jobVersion, long executionFence,
                                    Instant checkedAt, Instant validUntil, List<String> decisionRefs) {
        public DispatchAuthority {
            bounded(tenantId, 128, "tenantId");
            bounded(principalId, 128, "principalId");
            bounded(jobId, 128, "jobId");
            requireDigest(requestFingerprint, "requestFingerprint");
            if (dispatchIntentId == null || !dispatchIntentId.matches("media-dispatch-intent-v1:[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid exact transcode dispatch intent");
            }
            if (jobVersion < 1 || executionFence < 1 || checkedAt == null || validUntil == null
                    || !validUntil.isAfter(checkedAt)) {
                throw new IllegalArgumentException("Invalid transcode dispatch authority fence or validity");
            }
            decisionRefs = List.copyOf(decisionRefs);
            if (decisionRefs.isEmpty()) throw new IllegalArgumentException("Current transcode dispatch evidence required");
            decisionRefs.forEach(ref -> bounded(ref, 384, "decisionRef"));
        }
    }

    public void requireJobBinding(MediaRuntimeContracts.ProcessingJob job) {
        if (job.jobType() != MediaRuntimeContracts.JobType.TRANSCODE
                || !tenantId.equals(job.tenantId()) || !principalId.equals(job.principalId()) || !jobId.equals(job.jobId())
                || !originalSubmitRequestId.equals(job.requestId())
                || !targetOperationRef.equals(job.canonicalTargetOperationRef())
                || !Objects.equals(targetOperationVersion, job.canonicalTargetOperationVersion())
                || !originalSubmissionFingerprint.equals(job.requestFingerprint())
                || !inputs.source().artifactId().equals(job.artifactId())) {
            throw new IllegalArgumentException("Transcode acceptance snapshot does not bind the exact job");
        }
    }

    /** A losing submission may have proposed a different job ID. Preserve the winning job and snapshot. */
    public boolean sameSubmission(MediaTranscodeSubmissionSnapshot other) {
        return schemaVersion.equals(other.schemaVersion) && tenantId.equals(other.tenantId)
                && principalId.equals(other.principalId)
                && originalSubmitRequestId.equals(other.originalSubmitRequestId)
                && targetOperationRef.equals(other.targetOperationRef)
                && targetOperationVersion == other.targetOperationVersion
                && targetSchemaDigest.equals(other.targetSchemaDigest)
                && capabilityRef.equals(other.capabilityRef)
                && profileRef.equals(other.profileRef)
                && profileVersion.equals(other.profileVersion)
                && profileVersionRef.equals(other.profileVersionRef)
                && acceptedPurpose.equals(other.acceptedPurpose)
                && acceptedPurposeRef.equals(other.acceptedPurposeRef)
                && originalSubmissionFingerprint.equals(other.originalSubmissionFingerprint)
                && inputs.equals(other.inputs);
    }

    private static void requireDigest(String value, String field) {
        if (value == null || !value.matches("sha256:[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid " + field);
    }

    private static void bounded(String value, int maxLength, String field) {
        if (value == null || value.isBlank() || value.length() > maxLength || !value.equals(value.strip())
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid " + field);
        }
    }
}
