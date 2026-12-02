package com.ghatana.media.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptExecutionKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderPlanVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderProfileVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.CaptionTimingBinding;
import com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifactKind;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.CompanionRegistrationReceiptRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RenderPurposeBinding;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RenderSubmissionSnapshotTest {
    private static final String FINGERPRINT = "a".repeat(64);
    private static final String DIGEST = "sha256:" + "b".repeat(64);

    @Test
    void renderJobHasNoPretendInputArtifactOrProviderAndRequiresTheBoundOperation() {
        ProcessingJob job = new ProcessingJob(
                "job-render", "request-render", "tenant-render", "principal-render", null,
                JobType.RENDER, null, JobStatus.ACCEPTED, Instant.now(), null, null,
                Map.of(), "", 1, "", FINGERPRINT,
                RenderSubmissionSnapshot.OPERATION_REF, 1L);

        assertThat(job.artifactId()).isEmpty();
        assertThat(job.providerId()).isEmpty();
        assertThatThrownBy(() -> new ProcessingJob(
                "job-render-2", "request-render-2", "tenant-render", "principal-render", null,
                JobType.RENDER, null, JobStatus.ACCEPTED, Instant.now(), null, null,
                Map.of(), "", 1, "", FINGERPRINT, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("submit-render v1");
    }

    @Test
    void snapshotRetainsExactTypedInputsAndOutputSlotAsImmutableValues() {
        RenderSourceArtifactVersionRef sourceA = source("artifact-a", "version-a");
        RenderSourceArtifactVersionRef sourceB = source("artifact-b", "version-b");
        Map<String, Object> nestedIdentity = new LinkedHashMap<>();
        nestedIdentity.put("tenantId", "tenant-render");
        nestedIdentity.put("artifactId", "artifact-a");
        nestedIdentity.put("versionId", "version-a");
        Map<String, Object> firstInput = new LinkedHashMap<>();
        firstInput.put("objectType", "media.domain.artifact-version");
        firstInput.put("identity", nestedIdentity);
        List<Map<String, Object>> inputs = new ArrayList<>(List.of(firstInput, typedInput(sourceB)));
        RenderSubmissionSnapshot snapshot = snapshot(List.of(sourceA, sourceB), inputs);

        nestedIdentity.put("versionId", "mutated-after-acceptance");
        inputs.clear();

        assertThat(snapshot.typedInputs()).containsExactly(typedInput(sourceA), typedInput(sourceB));
        assertThat(snapshot.outputSlotId()).isEqualTo("final-playable-recording-v1");
        assertThatThrownBy(() -> snapshot.typedInputs().get(0).put("slotId", "changed"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void snapshotRejectsReorderedOrMismatchedTypedInputs() {
        RenderSourceArtifactVersionRef sourceA = source("artifact-a", "version-a");
        RenderSourceArtifactVersionRef sourceB = source("artifact-b", "version-b");
        RenderSourceArtifactVersionRef other = source("artifact-other", "version-other");

        assertThatThrownBy(() -> snapshot(List.of(sourceA, sourceB),
                List.of(typedInput(sourceB), typedInput(sourceA))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sourceSnapshot.artifactVersionRefs in identical order");
        assertThatThrownBy(() -> snapshot(List.of(sourceA, sourceB),
                List.of(typedInput(sourceA), typedInput(other))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sourceSnapshot.artifactVersionRefs in identical order");
    }

    @Test
    void snapshotRetainsCaptionSidecarRequirementWithRepeatedSourcesAndExactTimingBinding() {
        RenderSourceArtifactVersionRef caption = source("caption-a", "caption-version-a");
        List<RenderSourceArtifactVersionRef> captionSources = new ArrayList<>(List.of(caption, caption));
        CaptionTimingBinding timing = new CaptionTimingBinding(
                CaptionTimingBinding.SCHEMA_ID, DIGEST, CaptionTimingBinding.COMPARISON_RULE);
        RequiredCompanionArtifact companion = new RequiredCompanionArtifact(
                RequiredCompanionArtifactKind.CAPTION_WEBVTT_SIDECAR,
                "final-playable-recording-v1", captionSources, timing);
        List<RequiredCompanionArtifact> companions = new ArrayList<>(List.of(companion));
        List<RenderSourceArtifactVersionRef> allSources = List.of(
                caption, source("video-a", "video-version-a"), caption);
        RenderSubmissionSnapshot base = snapshot(allSources, allSources.stream()
                .map(RenderSubmissionSnapshotTest::typedInput).toList());
        RenderSubmissionSnapshot snapshot = new RenderSubmissionSnapshot(
                base.version(), base.requestId(), base.requestFingerprint(), base.targetOperationRef(),
                base.targetOperationVersion(), base.resolvedPlan(), base.sourceSnapshot(), base.explicitConfirmation(),
                base.renderProfile(), base.typedInputs(), base.destinationOptions(),
                base.resolvedPurposeAndRightsDecisionRefs(), base.outputSlotId(), companions);
        captionSources.clear();
        companions.clear();

        assertThat(snapshot.requiredCompanionArtifacts()).containsExactly(companion);
        assertThat(snapshot.requiredCompanionArtifacts().getFirst().exactOrderedCaptionSourceVersionRefs())
                .containsExactly(caption, caption);
        assertThat(snapshot.requiredCompanionArtifacts().getFirst().toJsonValue()).containsEntry(
                "kind", "CAPTION_WEBVTT_SIDECAR");
        assertThat(snapshot.requiredCompanionArtifacts().getFirst().toJsonValue())
                .containsEntry("expectedOutputSlotRef", "final-playable-recording-v1");
        assertThatThrownBy(() -> snapshot.requiredCompanionArtifacts().clear())
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> snapshot.requiredCompanionArtifacts().getFirst()
                .exactOrderedCaptionSourceVersionRefs().clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void companionRegistrationReceiptUsesTheExistingAttemptOutputOwner() {
        MediaArtifactVersionReference artifact = new MediaArtifactVersionReference("caption-a", "version-a");

        CompanionRegistrationReceiptRef receipt = new CompanionRegistrationReceiptRef(
                "media_processing_attempt_outputs", "tenant-render", "job-render", 1,
                RequiredCompanionArtifactKind.CAPTION_WEBVTT_SIDECAR, "final-playable-recording-v1", artifact);

        assertThat(receipt.owner()).isEqualTo("media_processing_attempt_outputs");
        assertThatThrownBy(() -> new CompanionRegistrationReceiptRef(
                "media_processing_attempt_companion_outputs", "tenant-render", "job-render", 1,
                RequiredCompanionArtifactKind.CAPTION_WEBVTT_SIDECAR, "final-playable-recording-v1", artifact))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("companion registration receipt owner is invalid");
    }

    @Test
    void snapshotRejectsMalformedCaptionCompanionBinding() {
        RenderSubmissionSnapshot base = snapshot();
        var caption = source("caption-a", "caption-version-a");
        var timing = new CaptionTimingBinding(
                CaptionTimingBinding.SCHEMA_ID, DIGEST, CaptionTimingBinding.COMPARISON_RULE);
        var wrongSlot = new RequiredCompanionArtifact(
                RequiredCompanionArtifactKind.CAPTION_WEBVTT_SIDECAR,
                "some-other-slot", List.of(caption), timing);
        assertThatThrownBy(() -> new RenderSubmissionSnapshot(
                base.version(), base.requestId(), base.requestFingerprint(), base.targetOperationRef(),
                base.targetOperationVersion(), base.resolvedPlan(), base.sourceSnapshot(), base.explicitConfirmation(),
                base.renderProfile(), base.typedInputs(), base.destinationOptions(),
                base.resolvedPurposeAndRightsDecisionRefs(), base.outputSlotId(), List.of(wrongSlot)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exact final playable recording output slot");

        assertThatThrownBy(() -> new RequiredCompanionArtifact(
                RequiredCompanionArtifactKind.CAPTION_WEBVTT_SIDECAR,
                base.outputSlotId(), List.of(), timing))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exact caption source versions");

        var unlistedCaption = source("caption-not-in-snapshot", "caption-version-not-in-snapshot");
        var wrongSource = new RequiredCompanionArtifact(
                RequiredCompanionArtifactKind.CAPTION_WEBVTT_SIDECAR,
                base.outputSlotId(), List.of(unlistedCaption), timing);
        assertThatThrownBy(() -> new RenderSubmissionSnapshot(
                base.version(), base.requestId(), base.requestFingerprint(), base.targetOperationRef(),
                base.targetOperationVersion(), base.resolvedPlan(), base.sourceSnapshot(), base.explicitConfirmation(),
                base.renderProfile(), base.typedInputs(), base.destinationOptions(),
                base.resolvedPurposeAndRightsDecisionRefs(), base.outputSlotId(), List.of(wrongSource)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ordered source snapshot subset");
    }

    @Test
    void localRenderAttemptCarriesOnlyItsSlotAndCannotBeQueriedAsAProvider() {
        ProcessingAttempt attempt = new ProcessingAttempt(
                "tenant-render", "job-render", "request-render", 1, 1, FINGERPRINT,
                null, "", "", AttemptFinality.UNKNOWN, "", "", null,
                AttemptExecutionKind.LOCAL_RENDER, "final-playable-recording-v1");

        assertThat(attempt.executionKind()).isEqualTo(AttemptExecutionKind.LOCAL_RENDER);
        assertThat(attempt.providerId()).isEmpty();
        assertThatThrownBy(attempt::query)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("local render");
        assertThatThrownBy(() -> new ProcessingAttempt(
                "tenant-render", "job-render", "request-render", 1, 1, FINGERPRINT,
                null, "", "", AttemptFinality.UNKNOWN, "", "", null,
                AttemptExecutionKind.LOCAL_RENDER, ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("output slot");
    }

    @Test
    void snapshotRejectsDeliveryAndMismatchedSourceTenant() {
        RenderSubmissionSnapshot valid = snapshot();
        assertThatThrownBy(() -> new RenderSubmissionSnapshot(
                valid.version(), valid.requestId(), valid.requestFingerprint(), valid.targetOperationRef(),
                valid.targetOperationVersion(), valid.resolvedPlan(), new RenderSourceSnapshot(
                        "snapshot-foreign",
                        List.of(new RenderSourceArtifactVersionRef("tenant-other", "artifact-a", "version-a")),
                        DIGEST, false, ""),
                valid.explicitConfirmation(), valid.renderProfile(), valid.typedInputs(),
                List.of(Map.of("destination", "public")), valid.resolvedPurposeAndRightsDecisionRefs(),
                valid.outputSlotId()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("share the resolved plan tenant");
    }

    @Test
    void purposeBindingReadsBothExactFieldsFromTheAcceptedSnapshot() {
        RenderSubmissionSnapshot valid = snapshot();
        assertThat(RenderPurposeBinding.fromSnapshot(valid))
                .isEqualTo(new RenderPurposeBinding("media.recording.render", "purpose-render"));

        RenderSubmissionSnapshot missingPurpose = new RenderSubmissionSnapshot(
                valid.version(), valid.requestId(), valid.requestFingerprint(), valid.targetOperationRef(),
                valid.targetOperationVersion(), valid.resolvedPlan(), valid.sourceSnapshot(),
                valid.explicitConfirmation(), valid.renderProfile(), valid.typedInputs(), valid.destinationOptions(),
                Map.of("purposeRef", "purpose-render"), valid.outputSlotId());
        assertThatThrownBy(() -> RenderPurposeBinding.fromSnapshot(missingPurpose))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exact purpose and purposeRef");
    }

    private static RenderSubmissionSnapshot snapshot() {
        List<RenderSourceArtifactVersionRef> sources = List.of(
                source("artifact-a", "version-a"), source("artifact-b", "version-b"));
        return snapshot(sources, sources.stream().map(RenderSubmissionSnapshotTest::typedInput).toList());
    }

    private static RenderSubmissionSnapshot snapshot(
            List<RenderSourceArtifactVersionRef> sources, List<Map<String, Object>> typedInputs) {
        return new RenderSubmissionSnapshot(
                RenderSubmissionSnapshot.VERSION, "request-render", FINGERPRINT,
                RenderSubmissionSnapshot.OPERATION_REF, 1,
                new RenderPlanVersionRef("tenant-render", "plan-1", DIGEST),
                new RenderSourceSnapshot("source-snapshot-1", sources, DIGEST, false, ""),
                Map.of("confirmationReceiptRef", "confirmation-1"),
                new RenderProfileVersionRef("render-profile-1", "1", "profile-version-1", DIGEST),
                typedInputs, List.of(), Map.of("purpose", "media.recording.render",
                        "purposeRef", "purpose-render"),
                "final-playable-recording-v1");
    }

    private static RenderSourceArtifactVersionRef source(String artifactId, String versionId) {
        return new RenderSourceArtifactVersionRef("tenant-render", artifactId, versionId);
    }

    private static Map<String, Object> typedInput(RenderSourceArtifactVersionRef source) {
        return Map.of("objectType", "media.domain.artifact-version",
                "identity", Map.of("tenantId", source.tenantId(), "artifactId", source.artifactId(),
                        "versionId", source.versionId()));
    }
}
