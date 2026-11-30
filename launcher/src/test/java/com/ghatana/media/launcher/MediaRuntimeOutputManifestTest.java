package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderOutputDescriptor;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderOutputKind;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class MediaRuntimeOutputManifestTest {
    private static final Set<String> P1_VISION_V1_TYPED_INLINE_OPERATION_REFS = Set.of(
            "media.operation.capability.media-vision-detect",
            "media.operation.capability.media-vision-classify",
            "media.operation.capability.media-vision-segment-image",
            "media.operation.capability.media-vision-segment-video",
            "media.operation.capability.media-vision-track-object",
            "media.operation.capability.media-vision-track-point",
            "media.operation.capability.media-vision-estimate-optical-flow",
            "media.operation.capability.media-vision-estimate-depth",
            "media.operation.capability.media-vision-estimate-surface-normals",
            "media.operation.capability.media-vision-estimate-human-pose",
            "media.operation.capability.media-vision-estimate-hand-pose",
            "media.operation.capability.media-vision-estimate-face-landmarks",
            "media.operation.capability.media-vision-analyze-expression",
            "media.operation.capability.media-vision-analyze-gaze",
            "media.operation.capability.media-vision-matte-foreground-background",
            "media.operation.capability.media-vision-segment-motion",
            "media.operation.capability.media-vision-estimate-saliency",
            "media.operation.capability.media-vision-classify-scene",
            "media.operation.capability.media-vision-detect-shot-boundary",
            "media.operation.capability.media-vision-estimate-camera-motion");
    private static final MediaArtifact REGISTERED_AUDIO = new MediaArtifact(
            "tenant-a", "principal-a", "audio:tts/one", "output.wav", "audio/wav", 4,
            "a".repeat(64), "local://registered-audio", DataClassification.INTERNAL.name(),
            Instant.parse("2026-11-27T00:00:00Z"), Instant.parse("2026-12-27T00:00:00Z"), Map.of());

    @Test
    void ttsManifestUsesOnlyTheRuntimeRegisteredArtifactReceipt() {
        Map<String, Object> result = MediaRuntime.completedResultWithOutputManifest(
                JobType.TEXT_TO_SPEECH,
                Map.of("audioArtifactId", REGISTERED_AUDIO.artifactId(),
                        "audioArtifactVersion", REGISTERED_AUDIO.version().value()),
                REGISTERED_AUDIO,
                false);

        assertThat(result.get("outputVersionRefs")).isEqualTo(List.of(
                MediaArtifactVersionReference.from(REGISTERED_AUDIO).canonicalRef()));
    }

    @Test
    void unregisteredProviderArtifactClaimsCannotCompleteTtsManifest() {
        Map<String, Object> providerResult = Map.of(
                "audioArtifactId", "provider-claim",
                "audioArtifactRef", "urn:ghatana:media-artifact:provider-claim",
                "audioArtifactVersion", "sha256:" + "b".repeat(64),
                "outputVersionRefs", List.of("provider-authored-reference"));

        assertThatThrownBy(() -> MediaRuntime.completedResultWithOutputManifest(
                JobType.TEXT_TO_SPEECH, providerResult, null, false))
                .isInstanceOf(MediaRuntime.SynthesizedAudioRegistrationException.class);
    }

    @Test
    void sttDeclaresEmptyArtifactManifestOnlyForTranscriptCommitBranch() {
        Map<String, Object> result = Map.of("transcriptVersionRef", "transcript:v1:sha256:" + "c".repeat(64));

        assertThat(MediaRuntime.completedResultWithOutputManifest(JobType.SPEECH_TO_TEXT, result, null, false))
                .doesNotContainKey("outputVersionRefs");
        assertThat(MediaRuntime.completedResultWithOutputManifest(JobType.SPEECH_TO_TEXT, result, null, true))
                .containsEntry("outputVersionRefs", List.of());
    }

    @Test
    void transcodeManifestAndTypedResultUseTheSameRegisteredPackageVersion() {
        var descriptor = new ProviderOutputDescriptor(
                ProviderOutputKind.DELIVERY_PACKAGE, "audio/flac", 4, REGISTERED_AUDIO.sha256(),
                Instant.parse("2026-12-20T00:00:00Z"));

        Map<String, Object> result = MediaRuntime.completedResultWithOutputManifest(
                JobType.TRANSCODE, Map.of("outputSha256", REGISTERED_AUDIO.sha256()),
                REGISTERED_AUDIO, false, descriptor);
        String reference = MediaArtifactVersionReference.from(REGISTERED_AUDIO).canonicalRef();

        assertThat(result.get("outputVersionRefs")).isEqualTo(List.of(reference));
        assertThat(result.get("transcodeResult")).isEqualTo(Map.of(
                "operationRef", "media.deliver.transcode",
                "artifactType", "DELIVERY_PACKAGE",
                "result", Map.of("kind", "DELIVERY_PACKAGE", "artifactVersionRef", reference)));
    }

    @Test
    void unboundJobTypesCannotCarryProviderAuthoredOutputManifest() {
        Map<String, Object> providerResult = Map.of("outputVersionRefs", List.of("provider-authored-reference"));

        for (JobType jobType : List.of(JobType.VISION, JobType.MULTIMODAL)) {
            assertThat(MediaRuntime.completedResultWithOutputManifest(jobType, providerResult, null, false))
                    .doesNotContainKey("outputVersionRefs");
        }
        assertThatThrownBy(() -> MediaRuntime.completedResultWithOutputManifest(
                JobType.TRANSCODE, providerResult, null, false))
                .isInstanceOf(MediaRuntime.DeliveryPackageRegistrationException.class);
        assertThat(MediaRuntime.withoutOutputVersionRefs(providerResult)).doesNotContainKey("outputVersionRefs");
    }

    @Test
    void exactP1VisionV1TypedInlineBindingsPersistOnlyTheExplicitEmptyArtifactManifest() {
        assertThat(P1_VISION_V1_TYPED_INLINE_OPERATION_REFS).hasSize(20);
        assertThat(MediaRuntime.p1VisionTypedInlineV1OperationRefs())
                .containsExactlyInAnyOrderElementsOf(P1_VISION_V1_TYPED_INLINE_OPERATION_REFS);
        Map<String, Object> providerResult = Map.of(
                "detections", List.of(Map.of("label", "vehicle")),
                "outputVersionRefs", List.of("provider-authored-reference"));

        for (String operationRef : P1_VISION_V1_TYPED_INLINE_OPERATION_REFS) {
            ProcessingJob persistedJob = visionJob(operationRef, 1L);

            assertThat(MediaRuntime.completedResultWithOutputManifest(
                    persistedJob, providerResult, null, false, null))
                    .as(operationRef)
                    .isEqualTo(Map.of("outputVersionRefs", List.of()));
            assertThat(MediaRuntime.providerResultForAttemptPersistence(persistedJob, providerResult))
                    .as(operationRef)
                    .isEmpty();
        }

        assertThatThrownBy(() -> MediaRuntime.completedResultWithOutputManifest(
                visionJob(P1_VISION_V1_TYPED_INLINE_OPERATION_REFS.iterator().next(), 1L),
                providerResult, REGISTERED_AUDIO, false, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot claim a MediaArtifact output");
    }

    @Test
    void visionEmptyManifestDoesNotApplyToUnboundUnknownWrongVersionOrArtifactBackedTargets() {
        Map<String, Object> providerResult = Map.of("detections", List.of("inline"));
        List<ProcessingJob> excludedBindings = List.of(
                visionJob(null, null),
                visionJob("media.operation.vision-analysis", 1L),
                visionJob("media.operation.capability.media-vision-detect", 2L),
                visionJob("media.operation.capability.media-vision-scene-text-region-track", 1L),
                visionJob("media.operation.capability.media-vision-scene-text-observation-create", 1L),
                new ProcessingJob("job-a", "request-a", "tenant-a", "principal-a", "source-a",
                        JobType.MULTIMODAL, "provider-a", JobStatus.RUNNING,
                        Instant.parse("2026-11-27T00:00:00Z"), null, null, Map.of(), "", 1,
                        REGISTERED_AUDIO.version().value(), "fingerprint-a",
                        "media.operation.capability.media-vision-detect", 1L));

        for (ProcessingJob persistedJob : excludedBindings) {
            assertThat(MediaRuntime.completedResultWithOutputManifest(
                    persistedJob, providerResult, null, false, null))
                    .doesNotContainKey("outputVersionRefs")
                    .containsEntry("detections", List.of("inline"));
            assertThat(MediaRuntime.providerResultForAttemptPersistence(persistedJob, providerResult))
                    .isEqualTo(providerResult);
        }
    }

    private static ProcessingJob visionJob(String operationRef, Long operationVersion) {
        return new ProcessingJob("job-a", "request-a", "tenant-a", "principal-a", "source-a",
                JobType.VISION, "provider-a", JobStatus.RUNNING,
                Instant.parse("2026-11-27T00:00:00Z"), null, null, Map.of(), "", 1,
                REGISTERED_AUDIO.version().value(), "fingerprint-a", operationRef, operationVersion);
    }
}
