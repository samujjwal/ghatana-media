package com.ghatana.media.runtime;

import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaSourceAuthorizationContractsTest {
    private static final String DIGEST = "a".repeat(64);
    private static final String SOURCE_VERSION_ID = "av1_contract_source_version";

    @Test
    void evidenceMatchesOnlyTheExactTenantSourcePurposeAndProviderRequest() {
        var request = request();
        var evidence = evidence(request);

        assertThat(evidence.matches(request)).isTrue();
        assertThat(evidence.matches(new MediaSourceAuthorizationContracts.Request(
                request.tenantId(), request.principalId(), request.artifactId(), request.sourceVersion(),
                request.sourceSha256(), request.operation(), "model-training", request.providerId(),
                request.providerVersion(), request.processingBoundary(), request.processingRegion(),
                request.providerRetention(), request.sourceVersionId()))).isFalse();
        assertThat(evidence.matches(new MediaSourceAuthorizationContracts.Request(
                request.tenantId(), request.principalId(), request.artifactId(), request.sourceVersion(),
                request.sourceSha256(), request.operation(), request.purpose(), request.providerId(),
                request.providerVersion(), request.processingBoundary(), request.processingRegion(),
                request.providerRetention(), "av1_different_source_version"))).isFalse();
        assertThat(evidence.currentAt(Clock.fixed(Instant.parse("2026-10-28T12:00:00Z"), ZoneOffset.UTC)))
                .isTrue();
    }

    @Test
    void localMetadataReferenceModeRequiresProviderlessExactProjectContext() {
        var binding = new MediaSourceAuthorizationContracts.ProjectReferenceBinding(
                "source-workspace-a", "project-workspace-a", "project-a", "revision-head",
                "revision-source", "timeline-a", "timeline-v3");
        var request = new MediaSourceAuthorizationContracts.Request(
                "tenant-a", "principal-a", "artifact-a", ArtifactVersion.fromSha256(DIGEST), DIGEST,
                MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION,
                MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE, "", "",
                ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, SOURCE_VERSION_ID,
                MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE, binding);
        var evidence = new MediaSourceAuthorizationContracts.Evidence(
                "authority", "decision", request.tenantId(), request.principalId(), "owner",
                request.artifactId(), request.sourceVersion(), request.sourceSha256(), request.operation(),
                request.purpose(), "", "", ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE,
                Set.of(request.operation()), Set.of("local"), Set.of(ProviderDataRetention.NONE),
                "rights", "source-read-policy", "project-write-policy", "policy-v1",
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", "clock-evidence", 7, Instant.parse("2026-10-28T11:59:00Z"),
                Instant.parse("2026-10-28T12:01:00Z"), request.sourceVersionId(),
                MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE, binding);

        assertThat(evidence.matches(request)).isTrue();
        var otherWorkspace = new MediaSourceAuthorizationContracts.ProjectReferenceBinding(
                "source-workspace-b", "project-workspace-a", "project-a", "revision-head",
                "revision-source", "timeline-a", "timeline-v3");
        var mismatched = new MediaSourceAuthorizationContracts.Request(
                request.tenantId(), request.principalId(), request.artifactId(), request.sourceVersion(),
                request.sourceSha256(), request.operation(), request.purpose(), "", "", ProcessingBoundary.LOCAL,
                "local", ProviderDataRetention.NONE, request.sourceVersionId(),
                MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE, otherWorkspace);
        assertThat(evidence.matches(mismatched)).isFalse();

        assertThatThrownBy(() -> new MediaSourceAuthorizationContracts.Request(
                request.tenantId(), request.principalId(), request.artifactId(), request.sourceVersion(),
                request.sourceSha256(), request.operation(), request.purpose(), "fake-provider", "v1",
                ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, request.sourceVersionId(),
                MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE, binding))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("providerId must be absent");
    }

    @Test
    void workspaceBoundProcessingIsSeparateFromMetadataReferenceAndMatchesEveryBindingField() {
        var binding = new MediaSourceAuthorizationContracts.WorkspaceProcessingBinding(
                "source-workspace-a", "project-workspace-a", "project-a", "revision-head",
                "revision-source", "timeline-a", "timeline-v3");
        var request = new MediaSourceAuthorizationContracts.Request(
                "tenant-a", "principal-a", "artifact-a", ArtifactVersion.fromSha256(DIGEST), DIGEST,
                MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION,
                MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE,
                MediaSourceAuthorizationContracts.PROJECT_RENDER_PROVIDER,
                MediaSourceAuthorizationContracts.PROJECT_RENDER_PROVIDER_VERSION,
                ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, SOURCE_VERSION_ID,
                MediaSourceAuthorizationContracts.UseMode.WORKSPACE_BOUND_PROCESSING, null, binding);
        Instant verified = Instant.parse("2026-10-28T11:59:00Z");
        var evidence = new MediaSourceAuthorizationContracts.Evidence(
                "authority", "decision", request.tenantId(), request.principalId(), "owner",
                request.artifactId(), request.sourceVersion(), request.sourceSha256(), request.operation(),
                request.purpose(), request.providerId(), request.providerVersion(), ProcessingBoundary.LOCAL,
                "local", ProviderDataRetention.NONE, Set.of(request.operation()), Set.of("local"),
                Set.of(ProviderDataRetention.NONE), "rights", "source-policy", "project-policy", "policy-v1",
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", "clock-evidence", 0, verified, verified.plusSeconds(120), request.sourceVersionId(),
                MediaSourceAuthorizationContracts.UseMode.WORKSPACE_BOUND_PROCESSING, null, binding);

        assertThat(evidence.matches(request)).isTrue();
        var changedProject = new MediaSourceAuthorizationContracts.WorkspaceProcessingBinding(
                binding.sourceWorkspaceId(), binding.workspaceId(), "project-other", binding.expectedHeadRevisionId(),
                binding.projectRevisionId(), binding.timelineId(), binding.timelineSemanticVersionId());
        var changed = new MediaSourceAuthorizationContracts.Request(
                request.tenantId(), request.principalId(), request.artifactId(), request.sourceVersion(),
                request.sourceSha256(), request.operation(), request.purpose(), request.providerId(),
                request.providerVersion(), request.processingBoundary(), request.processingRegion(),
                request.providerRetention(), request.sourceVersionId(),
                MediaSourceAuthorizationContracts.UseMode.WORKSPACE_BOUND_PROCESSING, null, changedProject);
        assertThat(evidence.matches(changed)).isFalse();

        assertThatThrownBy(() -> new MediaSourceAuthorizationContracts.Request(
                request.tenantId(), request.principalId(), request.artifactId(), request.sourceVersion(),
                request.sourceSha256(), request.operation(), request.purpose(), request.providerId(),
                request.providerVersion(), request.processingBoundary(), request.processingRegion(),
                request.providerRetention(), request.sourceVersionId(),
                MediaSourceAuthorizationContracts.UseMode.WORKSPACE_BOUND_PROCESSING, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exact project-processing context");
    }

    @Test
    void legacyCompatibilityConstructorsRemainFailClosedWithoutCanonicalVersionId() {
        var legacyRequest = new MediaSourceAuthorizationContracts.Request(
                "tenant-a", "principal-a", "artifact-a", ArtifactVersion.fromSha256(DIGEST), DIGEST,
                "SPEECH_TO_TEXT", "speech-transcription", "provider-a", "v1",
                ProcessingBoundary.LOCAL, "us", ProviderDataRetention.NONE);
        assertThat(legacyRequest.sourceVersionId()).isEmpty();
        assertThat(evidence(legacyRequest).matches(legacyRequest)).isFalse();
    }

    @Test
    void unknownSourceCannotBeTurnedIntoAnAllowedDecision() {
        var request = request();
        assertThatThrownBy(() -> new MediaSourceAuthorizationContracts.Evidence(
                "authority", "decision", request.tenantId(), request.principalId(), "owner",
                request.artifactId(), request.sourceVersion(), request.sourceSha256(), request.operation(),
                request.purpose(), request.providerId(), request.providerVersion(), request.processingBoundary(),
                request.processingRegion(), request.providerRetention(), Set.of("speech_to_text"), Set.of("us"),
                Set.of(ProviderDataRetention.NONE), "rights", "policy", "policy-v1",
                MediaSourceAuthorizationContracts.SourceKind.UNKNOWN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.UNRESOLVED,
                "", "clock-evidence", 0, Instant.parse("2026-10-28T11:59:00Z"),
                Instant.parse("2026-10-28T12:01:00Z")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown source kind");
    }

    @Test
    void authenticatedPrincipalRequiresBoundedIdentityAndVerificationTime() {
        var authenticated = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                "tenant-a", "principal-a", Instant.parse("2026-10-28T12:00:00Z"));
        assertThat(authenticated.tenantId()).isEqualTo("tenant-a");
        assertThat(authenticated.principalId()).isEqualTo("principal-a");
        assertThatThrownBy(() -> new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                " ", "principal-a", Instant.now()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                "tenant-a", null, Instant.now()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                "tenant-a", "principal-a", null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                "tenant-a", "principal-a ", Instant.now()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("principalId");
        assertThatThrownBy(() -> new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                "\u00a0tenant-a", "principal-a", Instant.now()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tenantId");
    }

    @Test
    void exactAuthorizationRequestFieldsRejectSurroundingWhitespace() {
        var canonical = request();
        assertThatThrownBy(() -> new MediaSourceAuthorizationContracts.Request(
                "tenant-a\u00a0", canonical.principalId(), canonical.artifactId(), canonical.sourceVersion(),
                canonical.sourceSha256(), canonical.operation(), canonical.purpose(), canonical.providerId(),
                canonical.providerVersion(), canonical.processingBoundary(), canonical.processingRegion(),
                canonical.providerRetention()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tenantId");
        assertThatThrownBy(() -> new MediaSourceAuthorizationContracts.Request(
                canonical.tenantId(), canonical.principalId(), " artifact-a", canonical.sourceVersion(),
                canonical.sourceSha256(), canonical.operation(), canonical.purpose(), canonical.providerId(),
                canonical.providerVersion(), canonical.processingBoundary(), canonical.processingRegion(),
                canonical.providerRetention()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("artifactId");
    }

    @Test
    void decisionStatusAndEvidenceCannotContradictEachOther() {
        assertThatThrownBy(() -> new MediaSourceAuthorizationContracts.Decision(
                MediaSourceAuthorizationContracts.Status.ALLOWED, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MediaSourceAuthorizationContracts.Decision(
                MediaSourceAuthorizationContracts.Status.DENIED, evidence(request())))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static MediaSourceAuthorizationContracts.Request request() {
        return new MediaSourceAuthorizationContracts.Request(
                "tenant-a", "principal-a", "artifact-a", ArtifactVersion.fromSha256(DIGEST), DIGEST,
                "SPEECH_TO_TEXT", "speech-transcription", "provider-a", "v1",
                ProcessingBoundary.LOCAL, "us", ProviderDataRetention.NONE, SOURCE_VERSION_ID);
    }

    private static MediaSourceAuthorizationContracts.Evidence evidence(
            MediaSourceAuthorizationContracts.Request request) {
        Instant verified = Instant.parse("2026-10-28T11:59:00Z");
        return new MediaSourceAuthorizationContracts.Evidence(
                "authority", "decision", request.tenantId(), request.principalId(), "owner",
                request.artifactId(), request.sourceVersion(), request.sourceSha256(), request.operation(),
                request.purpose(), request.providerId(), request.providerVersion(), request.processingBoundary(),
                request.processingRegion(), request.providerRetention(), Set.of("speech_to_text"), Set.of("us"),
                Set.of(ProviderDataRetention.NONE), "rights", "policy", "policy-v1",
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", "clock-evidence", 7, verified, verified.plusSeconds(120), request.sourceVersionId());
    }
}
