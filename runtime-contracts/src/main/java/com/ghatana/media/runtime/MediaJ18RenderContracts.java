package com.ghatana.media.runtime;

import static com.ghatana.media.runtime.MediaRuntimeContracts.*;

import com.ghatana.media.runtime.MediaRecorderRenderContracts.CompanionArtifactFinalizationEvidence;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.CompanionRegistrationReceiptRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.FinalizationEvidence;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.JobRevisionRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.PlanIdentityRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RegistrationReceiptRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RenderPurposeBinding;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.ResultAuthorityRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.SourceRightsDecisionRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.UploadReceiptIdentity;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.VerifiedCaptionWebVttCompanion;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Typed result contract for the project-backed J-18 multitrack master render specialization. */
public final class MediaJ18RenderContracts {
    public static final String J18_MULTITRACK_RENDER_RESULT_VERSION =
            "media.render-result-contract.j18-multitrack-master.v1";
    public static final String J18_MULTITRACK_PROFILE_REF =
            "media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25";
    public static final String J18_GENERATED_CREATIVE_PROFILE_REF =
            "media.studio.profile.dev-j18-generated-creative-multitrack-master-h264-aac-cfr25";
    public static final String J18_MULTITRACK_PROFILE_VERSION = "1";

    /** Both profiles share the render contract. The generated alternative never asserts owner authorship. */
    public static boolean isMultitrackProfile(Object profileRef) {
        return J18_MULTITRACK_PROFILE_REF.equals(profileRef) || J18_GENERATED_CREATIVE_PROFILE_REF.equals(profileRef);
    }

    private MediaJ18RenderContracts() { }

    /** J-18 terminal projection plus its internal-only upload receipts needed for durable readback. */
    public record J18MultitrackRenderResult(
            String schemaVersion,
            String requestId,
            String requestFingerprint,
            String logicalJobId,
            JobRevisionRef jobRevisionRef,
            String sourceSnapshotId,
            String sourceSnapshotDigest,
            List<RenderSourceArtifactVersionRef> exactSourceVersionRefs,
            ProjectRevisionRef projectRevisionRef,
            TimelineRef timelineRef,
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
            List<J18CompanionArtifact> companionArtifacts) {
        public J18MultitrackRenderResult {
            if (!J18_MULTITRACK_RENDER_RESULT_VERSION.equals(schemaVersion)) {
                throw new IllegalArgumentException("unsupported J18 multitrack render result schema version");
            }
            requestId = required(requestId, "requestId");
            requestFingerprint = digest(requestFingerprint, "requestFingerprint");
            logicalJobId = required(logicalJobId, "logicalJobId");
            jobRevisionRef = Objects.requireNonNull(jobRevisionRef, "jobRevisionRef");
            sourceSnapshotId = required(sourceSnapshotId, "sourceSnapshotId");
            sourceSnapshotDigest = prefixedDigest(sourceSnapshotDigest, "sourceSnapshotDigest");
            exactSourceVersionRefs = List.copyOf(Objects.requireNonNull(
                    exactSourceVersionRefs, "exactSourceVersionRefs"));
            if (exactSourceVersionRefs.isEmpty()) {
                throw new IllegalArgumentException("J18 render result requires exact source versions");
            }
            projectRevisionRef = Objects.requireNonNull(projectRevisionRef, "projectRevisionRef");
            timelineRef = Objects.requireNonNull(timelineRef, "timelineRef");
            resolvedPlanRef = Objects.requireNonNull(resolvedPlanRef, "resolvedPlanRef");
            resolvedPlanVersionRef = Objects.requireNonNull(resolvedPlanVersionRef, "resolvedPlanVersionRef");
            renderProfileRef = required(renderProfileRef, "renderProfileRef");
            renderProfileVersionRef = Objects.requireNonNull(renderProfileVersionRef, "renderProfileVersionRef");
            expectedOutputSlotRef = required(expectedOutputSlotRef, "expectedOutputSlotRef");
            artifactVersionRef = Objects.requireNonNull(artifactVersionRef, "artifactVersionRef");
            contentDigest = digest(contentDigest, "contentDigest");
            registrationReceiptRef = Objects.requireNonNull(registrationReceiptRef, "registrationReceiptRef");
            uploadReceiptIdentity = Objects.requireNonNull(uploadReceiptIdentity, "uploadReceiptIdentity");
            decoderProbeEvidenceRef = required(decoderProbeEvidenceRef, "decoderProbeEvidenceRef");
            purposeBinding = Objects.requireNonNull(purposeBinding, "purposeBinding");
            sourceRightsDecisionRefs = List.copyOf(Objects.requireNonNull(
                    sourceRightsDecisionRefs, "sourceRightsDecisionRefs"));
            resultAuthorityRef = Objects.requireNonNull(resultAuthorityRef, "resultAuthorityRef");
            companionArtifacts = List.copyOf(Objects.requireNonNull(companionArtifacts, "companionArtifacts"));
            if (companionArtifacts.size() > 1) {
                throw new IllegalArgumentException("J18 result allows at most one caption companion");
            }
            String resultTenantId = jobRevisionRef.tenantId();
            if (!isMultitrackProfile(renderProfileRef)
                    || !renderProfileRef.equals(renderProfileVersionRef.profileRef())
                    || !J18_MULTITRACK_PROFILE_VERSION.equals(renderProfileVersionRef.profileVersion())
                    || !jobRevisionRef.jobId().equals(logicalJobId)
                    || !projectRevisionRef.tenantId().equals(jobRevisionRef.tenantId())
                    || !timelineRef.tenantId().equals(projectRevisionRef.tenantId())
                    || !timelineRef.projectId().equals(projectRevisionRef.projectId())
                    || !resolvedPlanVersionRef.tenantId().equals(resolvedPlanRef.tenantId())
                    || !resolvedPlanVersionRef.planId().equals(resolvedPlanRef.planId())
                    || !registrationReceiptRef.owner().equals("media_processing_attempt_outputs")
                    || !registrationReceiptRef.tenantId().equals(jobRevisionRef.tenantId())
                    || !registrationReceiptRef.jobId().equals(logicalJobId)
                    || registrationReceiptRef.attemptNumber() != resultAuthorityRef.attemptNumber()
                    || !registrationReceiptRef.artifactVersionRef().equals(artifactVersionRef)
                    || !resultAuthorityRef.owner().equals("media_processing_jobs")
                    || !resultAuthorityRef.tenantId().equals(jobRevisionRef.tenantId())
                    || !resultAuthorityRef.jobId().equals(logicalJobId)
                    || resultAuthorityRef.revision() != jobRevisionRef.revision()
                    || exactSourceVersionRefs.stream().anyMatch(source ->
                            !resultTenantId.equals(source.tenantId()))
                    || !sourceRightsDecisionRefs.stream().map(SourceRightsDecisionRef::exactSourceArtifactVersionRef)
                            .toList().equals(exactSourceVersionRefs)) {
                throw new IllegalArgumentException("J18 result identities do not join its accepted render");
            }
            if (!uploadReceiptIdentity.idempotencyKey().equals(
                    MediaRecorderRenderContracts.renderOutputUploadIdempotencyKey(
                            jobRevisionRef.tenantId(), logicalJobId, requestId, requestFingerprint,
                            resultAuthorityRef.attemptNumber(), resultAuthorityRef.fencingToken(),
                            expectedOutputSlotRef))) {
                throw new IllegalArgumentException("J18 output receipt does not bind the exact attempt and output slot");
            }
            for (J18CompanionArtifact companion : companionArtifacts) {
                VerifiedCaptionWebVttCompanion verified = companion.verifiedCompanion();
                CompanionRegistrationReceiptRef receipt = companion.registrationReceiptRef();
                if (!verified.expectedOutputSlotRef().equals(expectedOutputSlotRef)
                        || !verified.playableOutputSha256().equals(contentDigest)
                        || !receipt.tenantId().equals(jobRevisionRef.tenantId())
                        || !receipt.jobId().equals(logicalJobId)
                        || receipt.attemptNumber() != resultAuthorityRef.attemptNumber()
                        || !receipt.artifactVersionRef().equals(companion.artifactVersionRef())
                        || !companion.uploadReceiptIdentity().idempotencyKey().equals(
                                MediaRecorderRenderContracts.renderCompanionUploadIdempotencyKey(
                                        jobRevisionRef.tenantId(), logicalJobId, requestId, requestFingerprint,
                                        resultAuthorityRef.attemptNumber(), resultAuthorityRef.fencingToken(),
                                        expectedOutputSlotRef, verified.kind()))) {
                    throw new IllegalArgumentException(
                            "J18 companion is not joined to its playable output and attempt fence");
                }
            }
        }

        public Map<String, Object> toJsonValue() {
            return Map.ofEntries(
                    Map.entry("schemaVersion", schemaVersion),
                    Map.entry("requestId", requestId),
                    Map.entry("requestFingerprint", requestFingerprint),
                    Map.entry("logicalJobId", logicalJobId),
                    Map.entry("jobRevisionRef", Map.of(
                            "tenantId", jobRevisionRef.tenantId(), "jobId", jobRevisionRef.jobId(),
                            "revision", jobRevisionRef.revision())),
                    Map.entry("sourceSnapshotId", sourceSnapshotId),
                    Map.entry("sourceSnapshotDigest", sourceSnapshotDigest),
                    Map.entry("exactSourceVersionRefs", exactSourceVersionRefs.stream()
                            .map(MediaJ18RenderContracts::artifactVersionValue).toList()),
                    Map.entry("projectRevisionRef", projectRevisionRef.toJsonValue()),
                    Map.entry("timelineRef", timelineRef.toJsonValue()),
                    Map.entry("resolvedPlanRef", Map.of(
                            "tenantId", resolvedPlanRef.tenantId(), "planId", resolvedPlanRef.planId())),
                    Map.entry("resolvedPlanVersionRef", Map.of(
                            "tenantId", resolvedPlanVersionRef.tenantId(), "planId", resolvedPlanVersionRef.planId(),
                            "fingerprint", resolvedPlanVersionRef.fingerprint())),
                    Map.entry("renderProfileRef", renderProfileRef),
                    Map.entry("renderProfileVersionRef", Map.of(
                            "profileRef", renderProfileVersionRef.profileRef(),
                            "profileVersion", renderProfileVersionRef.profileVersion(),
                            "profileVersionRef", renderProfileVersionRef.profileVersionRef(),
                            "configurationDigest", renderProfileVersionRef.configurationDigest())),
                    Map.entry("expectedOutputSlotRef", expectedOutputSlotRef),
                    Map.entry("artifactVersionRef", Map.of(
                            "tenantId", jobRevisionRef.tenantId(), "artifactId", artifactVersionRef.artifactId(),
                            "versionId", artifactVersionRef.versionId())),
                    Map.entry("contentDigest", contentDigest),
                    Map.entry("registrationReceiptRef", Map.of(
                            "owner", registrationReceiptRef.owner(), "tenantId", registrationReceiptRef.tenantId(),
                            "jobId", registrationReceiptRef.jobId(),
                            "attemptNumber", registrationReceiptRef.attemptNumber(),
                            "artifactVersionRef", Map.of(
                                    "tenantId", jobRevisionRef.tenantId(),
                                    "artifactId", registrationReceiptRef.artifactVersionRef().artifactId(),
                                    "versionId", registrationReceiptRef.artifactVersionRef().versionId()))),
                    Map.entry("decoderProbeEvidenceRef", decoderProbeEvidenceRef),
                    Map.entry("purposeBinding", Map.of(
                            "purpose", purposeBinding.purpose(), "purposeRef", purposeBinding.purposeRef())),
                    Map.entry("sourceRightsDecisionRefs", sourceRightsDecisionRefs.stream()
                            .map(MediaJ18RenderContracts::rightsDecisionValue).toList()),
                    Map.entry("resultAuthorityRef", Map.of(
                            "owner", resultAuthorityRef.owner(), "tenantId", resultAuthorityRef.tenantId(),
                            "jobId", resultAuthorityRef.jobId(), "revision", resultAuthorityRef.revision(),
                            "attemptNumber", resultAuthorityRef.attemptNumber(),
                            "fencingToken", resultAuthorityRef.fencingToken())),
                    Map.entry("companionArtifacts", companionArtifacts.stream()
                            .map(J18CompanionArtifact::toJsonValue).toList()));
        }

        /** Full typed attempt evidence, including upload and companion proofs, remains internal to the attempt row. */
        public Map<String, Object> toAttemptJsonValue() {
            return Map.ofEntries(
                    Map.entry("schemaVersion", schemaVersion),
                    Map.entry("requestId", requestId),
                    Map.entry("requestFingerprint", requestFingerprint),
                    Map.entry("logicalJobId", logicalJobId),
                    Map.entry("jobRevisionRef", jobRevisionRef),
                    Map.entry("sourceSnapshotId", sourceSnapshotId),
                    Map.entry("sourceSnapshotDigest", sourceSnapshotDigest),
                    Map.entry("exactSourceVersionRefs", exactSourceVersionRefs),
                    Map.entry("projectRevisionRef", projectRevisionRef),
                    Map.entry("timelineRef", timelineRef),
                    Map.entry("resolvedPlanRef", resolvedPlanRef),
                    Map.entry("resolvedPlanVersionRef", resolvedPlanVersionRef),
                    Map.entry("renderProfileRef", renderProfileRef),
                    Map.entry("renderProfileVersionRef", renderProfileVersionRef),
                    Map.entry("expectedOutputSlotRef", expectedOutputSlotRef),
                    Map.entry("artifactVersionRef", artifactVersionRef),
                    Map.entry("contentDigest", contentDigest),
                    Map.entry("registrationReceiptRef", registrationReceiptRef),
                    Map.entry("uploadReceiptIdentity", uploadReceiptIdentity),
                    Map.entry("decoderProbeEvidenceRef", decoderProbeEvidenceRef),
                    Map.entry("purposeBinding", purposeBinding),
                    Map.entry("sourceRightsDecisionRefs", sourceRightsDecisionRefs),
                    Map.entry("resultAuthorityRef", resultAuthorityRef),
                    Map.entry("companionArtifacts", companionArtifacts));
        }
    }

    /** One exact non-playable caption registration, with upload identity retained only on the attempt. */
    public record J18CompanionArtifact(
            VerifiedCaptionWebVttCompanion verifiedCompanion,
            MediaArtifactVersionReference artifactVersionRef,
            String contentDigest,
            CompanionRegistrationReceiptRef registrationReceiptRef,
            UploadReceiptIdentity uploadReceiptIdentity) {
        public J18CompanionArtifact {
            verifiedCompanion = Objects.requireNonNull(verifiedCompanion, "verifiedCompanion");
            artifactVersionRef = Objects.requireNonNull(artifactVersionRef, "artifactVersionRef");
            contentDigest = digest(contentDigest, "contentDigest");
            registrationReceiptRef = Objects.requireNonNull(registrationReceiptRef, "registrationReceiptRef");
            uploadReceiptIdentity = Objects.requireNonNull(uploadReceiptIdentity, "uploadReceiptIdentity");
            if (!contentDigest.equals(verifiedCompanion.sha256())
                    || !artifactVersionRef.equals(registrationReceiptRef.artifactVersionRef())
                    || verifiedCompanion.kind() != registrationReceiptRef.kind()
                    || !verifiedCompanion.expectedOutputSlotRef().equals(
                            registrationReceiptRef.expectedOutputSlotRef())) {
                throw new IllegalArgumentException("J18 companion artifact and attempt receipt do not join");
            }
        }

        public Map<String, Object> toJsonValue() {
            List<Map<String, Object>> captionSources = verifiedCompanion.exactOrderedCaptionSourceVersionRefs()
                    .stream().map(MediaJ18RenderContracts::artifactVersionValue).toList();
            Map<String, Object> artifact = Map.of(
                    "tenantId", registrationReceiptRef.tenantId(),
                    "artifactId", artifactVersionRef.artifactId(), "versionId", artifactVersionRef.versionId());
            Map<String, Object> receipt = Map.of(
                    "owner", registrationReceiptRef.owner(), "tenantId", registrationReceiptRef.tenantId(),
                    "jobId", registrationReceiptRef.jobId(), "attemptNumber", registrationReceiptRef.attemptNumber(),
                    "artifactVersionRef", artifact);
            return Map.of(
                    "kind", verifiedCompanion.kind().name(),
                    "expectedOutputSlotRef", verifiedCompanion.expectedOutputSlotRef(),
                    "tenantId", registrationReceiptRef.tenantId(),
                    "artifactVersionRef", artifact,
                    "contentDigest", contentDigest,
                    "exactCaptionSourceVersionRefs", captionSources,
                    "captionCueTimingDigest", verifiedCompanion.cueTimingDigest(),
                    "registrationReceiptRef", receipt);
        }
    }

    public record ProjectRevisionRef(String tenantId, String projectId, String revisionId) {
        public ProjectRevisionRef {
            tenantId = required(tenantId, "tenantId");
            projectId = required(projectId, "projectId");
            revisionId = required(revisionId, "revisionId");
        }

        public Map<String, Object> toJsonValue() {
            return Map.of("tenantId", tenantId, "projectId", projectId, "revisionId", revisionId);
        }
    }

    public record TimelineRef(String tenantId, String projectId, String timelineId, String semanticVersionId) {
        public TimelineRef {
            tenantId = required(tenantId, "tenantId");
            projectId = required(projectId, "projectId");
            timelineId = required(timelineId, "timelineId");
            semanticVersionId = required(semanticVersionId, "semanticVersionId");
        }

        public Map<String, Object> toJsonValue() {
            return Map.of("tenantId", tenantId, "projectId", projectId,
                    "timelineId", timelineId, "semanticVersionId", semanticVersionId);
        }
    }

    public static J18MultitrackRenderResult fromAcceptedSnapshot(
            ProcessingJob job, ProcessingAttempt attempt, RenderSubmissionSnapshot snapshot,
            FinalizationEvidence evidence, long terminalRevision) {
        validateAcceptedSnapshot(job, snapshot);
        List<J18CompanionArtifact> companions = evidence.companionArtifacts().stream()
                .map(companion -> companion(job, attempt, companion)).toList();
        return new J18MultitrackRenderResult(
                J18_MULTITRACK_RENDER_RESULT_VERSION,
                job.requestId(), job.requestFingerprint(), job.jobId(),
                new JobRevisionRef(job.tenantId(), job.jobId(), terminalRevision),
                snapshot.sourceSnapshot().snapshotId(), snapshot.sourceSnapshot().snapshotDigest(),
                snapshot.sourceSnapshot().artifactVersionRefs(),
                projectRevisionFromSnapshot(snapshot), timelineFromSnapshot(snapshot),
                new PlanIdentityRef(snapshot.resolvedPlan().tenantId(), snapshot.resolvedPlan().planId()),
                snapshot.resolvedPlan(), snapshot.renderProfile().profileRef(), snapshot.renderProfile(),
                snapshot.outputSlotId(), evidence.artifactVersionRef(), evidence.contentDigest(),
                new RegistrationReceiptRef("media_processing_attempt_outputs", job.tenantId(), job.jobId(),
                        attempt.attemptNumber(), evidence.artifactVersionRef()),
                evidence.uploadReceiptIdentity(), evidence.decoderProbeEvidence().evidenceRef(),
                evidence.currentRightsReadback().purposeBinding(),
                evidence.currentRightsReadback().sourceRightsDecisionRefs(),
                new ResultAuthorityRef("media_processing_jobs", job.tenantId(), job.jobId(), terminalRevision,
                        attempt.attemptNumber(), attempt.fencingToken()),
                companions);
    }

    public static void validateAcceptedSnapshot(ProcessingJob job, RenderSubmissionSnapshot snapshot) {
        Objects.requireNonNull(job, "job");
        Objects.requireNonNull(snapshot, "snapshot");
        if (job.jobType() != JobType.RENDER
                || !RenderSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                || !Long.valueOf(1L).equals(job.canonicalTargetOperationVersion())
                || !snapshot.sourceSnapshot().projectBacked()
                || snapshot.sourceSnapshot().projectRevisionRef().isBlank()
                || !isMultitrackProfile(snapshot.renderProfile().profileRef())
                || !J18_MULTITRACK_PROFILE_VERSION.equals(snapshot.renderProfile().profileVersion())
                || !snapshot.destinationOptions().isEmpty()
                || !snapshot.requestId().equals(job.requestId())
                || !snapshot.requestFingerprint().equals(job.requestFingerprint())
                || !snapshot.resolvedPlan().tenantId().equals(job.tenantId())) {
            throw new IllegalArgumentException("accepted snapshot is not the exact J18 project-backed submit-render request");
        }
        ProjectRevisionRef projectRevision = projectRevisionFromSnapshot(snapshot);
        if (!projectRevision.tenantId().equals(job.tenantId())
                || !snapshot.sourceSnapshot().projectRevisionRef().equals(projectRevisionSnapshotRef(projectRevision))) {
            throw new IllegalArgumentException("J18 project revision does not join the accepted source snapshot");
        }
        TimelineRef timeline = timelineFromSnapshot(snapshot);
        if (!timeline.tenantId().equals(projectRevision.tenantId())
                || !timeline.projectId().equals(projectRevision.projectId())) {
            throw new IllegalArgumentException("J18 timeline does not join the accepted project revision");
        }
    }

    public static ProjectRevisionRef projectRevisionFromSnapshot(RenderSubmissionSnapshot snapshot) {
        Map<?, ?> reference = object(snapshot.resolvedPurposeAndRightsDecisionRefs().get("projectRevisionRef"),
                "projectRevisionRef");
        requireExactKeys(reference, List.of("tenantId", "projectId", "revisionId"), "projectRevisionRef");
        return new ProjectRevisionRef(text(reference, "tenantId"), text(reference, "projectId"),
                text(reference, "revisionId"));
    }

    public static TimelineRef timelineFromSnapshot(RenderSubmissionSnapshot snapshot) {
        Map<?, ?> reference = object(snapshot.resolvedPurposeAndRightsDecisionRefs().get("timelineRef"), "timelineRef");
        requireExactKeys(reference, List.of("tenantId", "projectId", "timelineId", "semanticVersionId"),
                "timelineRef");
        return new TimelineRef(text(reference, "tenantId"), text(reference, "projectId"),
                text(reference, "timelineId"), text(reference, "semanticVersionId"));
    }

    public static boolean sameFinalization(J18MultitrackRenderResult prior, FinalizationEvidence evidence) {
        return prior.artifactVersionRef().equals(evidence.artifactVersionRef())
                && prior.contentDigest().equals(evidence.contentDigest())
                && prior.uploadReceiptIdentity().equals(evidence.uploadReceiptIdentity())
                && prior.decoderProbeEvidenceRef().equals(evidence.decoderProbeEvidence().evidenceRef())
                && prior.companionArtifacts().stream().map(companion -> List.of(
                                companion.verifiedCompanion(), companion.artifactVersionRef(), companion.contentDigest(),
                                companion.uploadReceiptIdentity()))
                        .toList()
                        .equals(evidence.companionArtifacts().stream().map(companion -> List.of(
                                companion.verifiedCompanion(), companion.artifactVersionRef(), companion.contentDigest(),
                                companion.uploadReceiptIdentity())).toList())
                && prior.purposeBinding().equals(evidence.currentRightsReadback().purposeBinding())
                && prior.sourceRightsDecisionRefs().equals(
                        evidence.currentRightsReadback().sourceRightsDecisionRefs());
    }

    private static J18CompanionArtifact companion(
            ProcessingJob job, ProcessingAttempt attempt, CompanionArtifactFinalizationEvidence evidence) {
        var verified = evidence.verifiedCompanion();
        return new J18CompanionArtifact(verified, evidence.artifactVersionRef(), evidence.contentDigest(),
                new CompanionRegistrationReceiptRef("media_processing_attempt_outputs", job.tenantId(), job.jobId(),
                        attempt.attemptNumber(), verified.kind(), verified.expectedOutputSlotRef(),
                        evidence.artifactVersionRef()), evidence.uploadReceiptIdentity());
    }

    private static Map<String, Object> artifactVersionValue(RenderSourceArtifactVersionRef reference) {
        return Map.of("tenantId", reference.tenantId(), "artifactId", reference.artifactId(),
                "versionId", reference.versionId());
    }

    private static Map<String, Object> rightsDecisionValue(SourceRightsDecisionRef reference) {
        return Map.of(
                "authorityId", reference.authorityId(),
                "decisionId", reference.decisionId(),
                "exactSourceArtifactVersionRef", artifactVersionValue(reference.exactSourceArtifactVersionRef()),
                "purpose", reference.purpose(),
                "verifiedAt", reference.verifiedAt().toString(),
                "expiresAt", reference.expiresAt().toString(),
                "revocationEpoch", reference.revocationEpoch());
    }

    private static String projectRevisionSnapshotRef(ProjectRevisionRef reference) {
        return MediaJobRequestFingerprint.canonicalJson(Map.of(
                "objectType", "media.domain.project-revision",
                "identity", Map.of("tenantId", reference.tenantId(), "projectId", reference.projectId(),
                        "revisionId", reference.revisionId())));
    }

    private static Map<?, ?> object(Object value, String field) {
        if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException(field + " must be an object");
        return map;
    }

    private static void requireExactKeys(Map<?, ?> value, List<String> expected, String field) {
        if (!value.keySet().equals(java.util.Set.copyOf(expected))) {
            throw new IllegalArgumentException(field + " has an unexpected field set");
        }
    }

    private static String text(Map<?, ?> value, String field) {
        Object raw = value.get(field);
        if (!(raw instanceof String text) || text.isBlank() || !text.equals(text.trim())) {
            throw new IllegalArgumentException(field + " must be non-empty text");
        }
        return text;
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank() || !value.equals(value.trim())) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value;
    }

    private static String digest(String value, String field) {
        String normalized = required(value, field);
        if (!normalized.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(field + " must be a lowercase SHA-256 digest");
        }
        return normalized;
    }

    private static String prefixedDigest(String value, String field) {
        String normalized = required(value, field);
        if (!normalized.matches("sha256:[0-9a-f]{64}")) {
            throw new IllegalArgumentException(field + " must be sha256:<64 lowercase hex>");
        }
        return normalized;
    }
}
