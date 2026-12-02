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
        Map<String, Object> nested = new LinkedHashMap<>();
        List<String> originalOrder = new ArrayList<>(List.of("source-a", "source-b"));
        nested.put("ordered", originalOrder);
        Map<String, Object> firstInput = new LinkedHashMap<>();
        firstInput.put("slotId", "input1");
        firstInput.put("payload", nested);
        List<Map<String, Object>> inputs = new ArrayList<>(List.of(firstInput, Map.of("slotId", "input2")));
        RenderSubmissionSnapshot snapshot = snapshot(inputs);

        originalOrder.set(0, "mutated-after-acceptance");
        inputs.clear();

        assertThat(snapshot.typedInputs()).hasSize(2);
        Map<?, ?> retainedPayload = (Map<?, ?>) snapshot.typedInputs().get(0).get("payload");
        assertThat(retainedPayload.get("ordered")).isEqualTo(List.of("source-a", "source-b"));
        assertThat(snapshot.outputSlotId()).isEqualTo("final-playable-recording-v1");
        assertThatThrownBy(() -> snapshot.typedInputs().get(0).put("slotId", "changed"))
                .isInstanceOf(UnsupportedOperationException.class);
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
        RenderSubmissionSnapshot valid = snapshot(List.of(Map.of("slotId", "input1"), Map.of("slotId", "input2")));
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
        RenderSubmissionSnapshot valid = snapshot(List.of(Map.of("slotId", "input1"), Map.of("slotId", "input2")));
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

    private static RenderSubmissionSnapshot snapshot(List<Map<String, Object>> typedInputs) {
        return new RenderSubmissionSnapshot(
                RenderSubmissionSnapshot.VERSION, "request-render", FINGERPRINT,
                RenderSubmissionSnapshot.OPERATION_REF, 1,
                new RenderPlanVersionRef("tenant-render", "plan-1", DIGEST),
                new RenderSourceSnapshot("source-snapshot-1",
                        List.of(new RenderSourceArtifactVersionRef("tenant-render", "artifact-a", "version-a")),
                        DIGEST, false, ""),
                Map.of("confirmationReceiptRef", "confirmation-1"),
                new RenderProfileVersionRef("render-profile-1", "1", "profile-version-1", DIGEST),
                typedInputs, List.of(), Map.of("purpose", "media.recording.render",
                        "purposeRef", "purpose-render"),
                "final-playable-recording-v1");
    }
}
