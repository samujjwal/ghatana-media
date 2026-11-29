package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderOutputDescriptor;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderOutputKind;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class MediaRuntimeOutputManifestTest {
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
}
