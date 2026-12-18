package com.ghatana.media.runtime;

import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaSourceRightsAdministrationTest {
    @Test
    void trackingLicenseDoesNotGrantOtherVisionPurposes() {
        var pairs = MediaSourceRightsAdministration.licensedSourceUsePairs(Set.of(
                MediaSourceAuthorizationContracts.VISION_TRACKING_PURPOSE));
        assertThat(pairs).containsExactly(new MediaSourceRightsAdministration.OperationPurposePair(
                MediaRuntimeContracts.JobType.VISION.name(), MediaSourceAuthorizationContracts.VISION_TRACKING_PURPOSE));
        assertThat(MediaSourceRightsAdministration.licensedRetentions(pairs)).containsExactly(ProviderDataRetention.NONE);
        assertThat(MediaSourceRightsAdministration.licensedSourceUsePairs(Set.of("vision.roi", "vision.ask"))).isEmpty();
    }

    @Test
    void animatedDubLicenseMapsOnlyTheExactDevUse() {
        var pairs = MediaSourceRightsAdministration.licensedSourceUsePairs(Set.of(
                MediaSourceAuthorizationContracts.DUB_VIDEO_ANIMATE_PURPOSE, "media.dev.dub.mux.v1"));
        assertThat(pairs).containsExactly(new MediaSourceRightsAdministration.OperationPurposePair(
                MediaSourceAuthorizationContracts.DUB_VIDEO_ANIMATE_OPERATION,
                MediaSourceAuthorizationContracts.DUB_VIDEO_ANIMATE_PURPOSE));
        assertThat(MediaSourceRightsAdministration.licensedRetentions(pairs))
                .containsExactly(ProviderDataRetention.NONE);
        assertThat(MediaSourceRightsAdministration.licensedSourceUsePairs(Set.of("media.dev.dub.mux.v1"))).isEmpty();
        assertThat(MediaSourceRightsAdministration.licensedSourceUsePairs(Set.of(
                MediaSourceAuthorizationContracts.TRANSCRIPTION_PURPOSE))).doesNotContain(
                        new MediaSourceRightsAdministration.OperationPurposePair(
                                MediaSourceAuthorizationContracts.DUB_VIDEO_ANIMATE_OPERATION,
                                MediaSourceAuthorizationContracts.DUB_VIDEO_ANIMATE_PURPOSE));
    }

    @Test
    void visionLicenseMapsOnlyTheAnalysisOperationAndPurpose() {
        var pairs = MediaSourceRightsAdministration.licensedSourceUsePairs(Set.of(
                MediaSourceAuthorizationContracts.VISION_ANALYSIS_PURPOSE, "vision.ask"));
        assertThat(pairs).containsExactly(new MediaSourceRightsAdministration.OperationPurposePair(
                MediaRuntimeContracts.JobType.VISION.name(), MediaSourceAuthorizationContracts.VISION_ANALYSIS_PURPOSE));
        assertThat(MediaSourceRightsAdministration.licensedRetentions(pairs))
                .containsExactly(ProviderDataRetention.NONE);
        assertThat(MediaSourceRightsAdministration.licensedSourceUsePairs(Set.of("vision.ask"))).isEmpty();
    }

    @Test
    void transcriptionLicenseMapsOnlyTheSpeechOperationWithNoRetention() {
        var pairs = MediaSourceRightsAdministration.licensedSourceUsePairs(Set.of(
                MediaSourceAuthorizationContracts.TRANSCRIPTION_PURPOSE, "unknown"));
        assertThat(pairs).containsExactly(new MediaSourceRightsAdministration.OperationPurposePair(
                MediaRuntimeContracts.JobType.SPEECH_TO_TEXT.name(), MediaSourceAuthorizationContracts.TRANSCRIPTION_PURPOSE));
        assertThat(MediaSourceRightsAdministration.licensedRetentions(pairs)).containsExactly(ProviderDataRetention.NONE);
        assertThat(MediaSourceRightsAdministration.licensedSourceUsePairs(Set.of("speech", "media.deliver.transcribe")))
                .isEmpty();
    }

    @Test
    void spatialLicenseMapsOnlyTheExactOperationAndPurpose() {
        assertThat(MediaSourceRightsAdministration.licensedSourceUsePairs(Set.of(
                MediaSourceAuthorizationContracts.SPATIAL_EXPORT_PURPOSE)))
                .containsExactly(new MediaSourceRightsAdministration.OperationPurposePair(
                        MediaSourceAuthorizationContracts.SPATIAL_EXPORT_OPERATION,
                        MediaSourceAuthorizationContracts.SPATIAL_EXPORT_PURPOSE));
        assertThat(MediaSourceRightsAdministration.licensedSourceUsePairs(Set.of("unrelated"))).isEmpty();
        assertThat(MediaSourceRightsAdministration.licensedSourceUsePairs(Set.of(
                MediaSourceAuthorizationContracts.INTERACTIVE_DEMO_PURPOSE)))
                .containsExactly(new MediaSourceRightsAdministration.OperationPurposePair(MediaSourceAuthorizationContracts.INTERACTIVE_DEMO_OPERATION,
                        MediaSourceAuthorizationContracts.INTERACTIVE_DEMO_PURPOSE));
    }

    private static final String DIGEST = "a".repeat(64);
    private static final String VERSION_ID = "av1_source_rights_test_version";

    @Test
    void registrationDoesNotNormalizeIdentityOrAuthorityReferences() {
        assertThatThrownBy(() -> request("\u00a0tenant-a", "principal-a", "owner-a",
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", "provenance://source/1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tenantId");
        assertThatThrownBy(() -> request("tenant-a", "principal-a", "owner-a ",
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", "provenance://source/1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sourceOwnerId");
        assertThatThrownBy(() -> request("tenant-a", "principal-a", "owner-a",
                MediaSourceAuthorizationContracts.SourceKind.HUMAN_RECORDING,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED,
                "consent-ref\u00a0", "provenance://source/1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("consentDecisionId");
    }

    @Test
    void registrationRequiresOpaqueVersionIdAndKeepsContentDigestSeparate() {
        var request = request("tenant-a", "principal-a", "owner-a",
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", "provenance://source/1");
        assertThat(request.sourceVersion()).isEqualTo(VERSION_ID);
        assertThat(request.sourceSha256()).isEqualTo(DIGEST);
        assertThatThrownBy(() -> new MediaSourceRightsAdministration.RegisterRequest(
                "tenant-a", "principal-a", "artifact-a", "sha256:" + DIGEST, DIGEST, "owner-a",
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", Set.of("speech_to_text"), Set.of("transcription"), Set.of("local"),
                Set.of(ProviderDataRetention.NONE), "clock-evidence", "provenance://source/1",
                Instant.now().plusSeconds(300), "correlation-a"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static MediaSourceRightsAdministration.RegisterRequest request(
            String tenant, String principal, String owner,
            MediaSourceAuthorizationContracts.SourceKind kind,
            MediaSourceAuthorizationContracts.HumanConsentDisposition consentDisposition,
            String consentId, String provenanceRef) {
        return new MediaSourceRightsAdministration.RegisterRequest(
                tenant, principal, "artifact-a", VERSION_ID, DIGEST, owner, kind,
                consentDisposition, consentId, Set.of("speech_to_text"), Set.of("transcription"),
                Set.of("local"), Set.of(ProviderDataRetention.NONE), "clock-evidence", provenanceRef,
                Instant.now().plusSeconds(300), "correlation-a");
    }
}
