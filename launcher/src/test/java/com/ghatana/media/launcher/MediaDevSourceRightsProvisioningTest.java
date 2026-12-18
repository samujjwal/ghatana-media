package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactContentReadReceipt;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.RegisterRequest;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.SourceRecord;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MediaDevSourceRightsProvisioningTest {
    private static final String ISSUER = "https://media-idp.example.test";
    private static final String TENANT = "tenant-provision-test";
    private static final String SUBJECT = "operator-provision-test";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2099-01-01T00:00:00Z"), ZoneOffset.UTC);
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    @Test
    void provisioningInputsAcceptCanonicalDottedRenderOperationAndPurpose() {
        var inputs = new MediaDevSourceRightsProvisioning.Inputs(
                "master-report", "report-version", MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION,
                MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE, "local",
                ProviderDataRetention.NONE, CLOCK.instant().plusSeconds(60), "render-rights-correlation");

        assertThat(inputs.operation()).isEqualTo(MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION);
        assertThat(inputs.purpose()).isEqualTo(MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE);
    }

    @Test
    void sourceCommandParserAcceptsOnlyTheCompleteSourceOptionSet() {
        var parsed = MediaDevSourceRightsProvisioningCommand.parse(new String[] {
                "plan", "--operation", "vision.inspect.v1", "--purpose", "dev.vision-inspection",
                "--region", "local-dev", "--provider-retention", "NONE",
                "--expires-at", "2099-01-01T01:00:00Z", "--correlation-id", "source-parse-1",
                "--source-artifact-id", "owner-artifact", "--source-version-id", "av1_sourceversion1",
                "--source-kind", "ORIGINAL_NONHUMAN", "--human-consent-disposition",
                "NOT_APPLICABLE_HUMAN_CONSENT", "--consent-decision-id", "",
                "--source-clock-evidence-ref", "owner-clock-1", "--provenance-ref", "owner-provenance-1"});

        assertThat(parsed.mode()).isEqualTo(MediaDevSourceRightsProvisioning.Mode.PLAN);
        assertThat(parsed.sourceInputs().sourceArtifactId()).isEqualTo("owner-artifact");
        assertThat(parsed.sourceInputs().humanConsentDisposition()).isEqualTo(
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT);
        assertThatThrownBy(() -> MediaDevSourceRightsProvisioningCommand.parse(new String[] {
                "plan", "--operation", "vision.inspect.v1", "--purpose", "dev.vision-inspection",
                "--region", "local-dev", "--provider-retention", "NONE",
                "--expires-at", "2099-01-01T01:00:00Z", "--correlation-id", "source-parse-1",
                "--source-artifact-id", "owner-artifact", "--source-version-id", "av1_sourceversion1",
                "--source-kind", "ORIGINAL_NONHUMAN", "--human-consent-disposition",
                "NOT_APPLICABLE_HUMAN_CONSENT", "--consent-decision-id", ""}))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void sourceCommandParserAcceptsOnlyTheExactJ18CompositionBundle() {
        var parsed = MediaDevSourceRightsProvisioningCommand.parse(new String[] {
                "plan", "--authorization-bundle", "j18-composition-v1",
                "--region", "local-dev", "--provider-retention", "NONE",
                "--expires-at", "2099-01-01T01:00:00Z", "--correlation-id", "j18-bundle-parse-1",
                "--source-artifact-id", "owner-artifact", "--source-version-id", "av1_sourceversion1",
                "--source-kind", "ORIGINAL_NONHUMAN", "--human-consent-disposition",
                "NOT_APPLICABLE_HUMAN_CONSENT", "--consent-decision-id", "",
                "--source-clock-evidence-ref", "owner-clock-1", "--provenance-ref", "owner-provenance-1"});

        assertThat(parsed.sourceInputs().authorizationBundleId())
                .isEqualTo(MediaDevSourceRightsProvisioning.J18_COMPOSITION_BUNDLE_ID);
        assertThat(parsed.sourceInputs().allowedOperationPurposePairs()).containsExactlyInAnyOrder(
                new MediaSourceRightsAdministration.OperationPurposePair(
                        "media.operation-slice.attach-source-asset", "media.project.source-asset.attach"),
                new MediaSourceRightsAdministration.OperationPurposePair(
                        "media.operation.action.submit-render", "media.recording.render"));
        assertThatThrownBy(() -> MediaDevSourceRightsProvisioningCommand.parse(new String[] {
                "plan", "--authorization-bundle", "arbitrary-bundle-v1",
                "--region", "local-dev", "--provider-retention", "NONE",
                "--expires-at", "2099-01-01T01:00:00Z", "--correlation-id", "j18-bundle-parse-2",
                "--source-artifact-id", "owner-artifact", "--source-version-id", "av1_sourceversion1",
                "--source-kind", "ORIGINAL_NONHUMAN", "--human-consent-disposition",
                "NOT_APPLICABLE_HUMAN_CONSENT", "--consent-decision-id", "",
                "--source-clock-evidence-ref", "owner-clock-1", "--provenance-ref", "owner-provenance-1"}))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void sourceCommandBindsOnlyExactLocalMultimodalCapturePairs() {
        String[] args = {"plan", "--authorization-bundle", "multimodal-capture-v1",
                "--purpose", "media.stream.capture", "--region", "local", "--provider-retention", "NONE",
                "--expires-at", "2099-01-01T01:00:00Z", "--correlation-id", "capture-1",
                "--source-artifact-id", "owner-artifact", "--source-version-id", "av1_sourceversion1",
                "--source-kind", "ORIGINAL_NONHUMAN", "--human-consent-disposition",
                "NOT_APPLICABLE_HUMAN_CONSENT", "--consent-decision-id", "",
                "--source-clock-evidence-ref", "owner-clock-1", "--provenance-ref", "owner-provenance-1"};
        var inputs = MediaDevSourceRightsProvisioningCommand.parse(args).sourceInputs();
        assertThat(inputs.allowedOperationPurposePairs()).containsExactlyInAnyOrder(
                new MediaSourceRightsAdministration.OperationPurposePair("stream:audio", "media.stream.capture"),
                new MediaSourceRightsAdministration.OperationPurposePair("stream:video", "media.stream.capture"),
                new MediaSourceRightsAdministration.OperationPurposePair("stream:multimodal", "media.stream.capture"));
        args[6] = "external";
        assertThatThrownBy(() -> MediaDevSourceRightsProvisioningCommand.parse(args))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sourceModePlansAndRegistersAnExactOwnerImageVersionWithExplicitConsentAndWorkspace() {
        Fixture fixture = new Fixture();
        byte[] imageBytes = new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3};
        MediaArtifact image = fixture.addArtifact("owner-image", "image/png", imageBytes, Map.of("kind", "IMAGE"));
        String workspaceId = "owner-source-workspace";
        when(fixture.artifacts.lifecycleWorkspaceId(TENANT, fixture.identity.principalId(),
                image.artifactId(), image.versionId())).thenReturn(Optional.of(workspaceId));
        var inputs = sourceInputs(image, MediaSourceAuthorizationContracts.SourceKind.THIRD_PARTY,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED,
                "current-consent-row-17", "owner-clock-evidence-17", "owner-provenance-17");

        MediaDevSourceRightsProvisioning.SourceResult plan = fixture.service().executeSource(
                MediaDevSourceRightsProvisioning.Mode.PLAN, inputs, fixture.identity);

        assertThat(plan.applied()).isFalse();
        assertThat(plan.record()).isNull();
        assertThat(plan.source()).isEqualTo(image);
        assertThat(plan.sourceClockEvidenceRef()).isEqualTo("owner-clock-evidence-17");
        assertThat(plan.provenanceRef()).isEqualTo("owner-provenance-17");
        verify(fixture.rights, never()).register(any(), any());

        MediaDevSourceRightsProvisioning.SourceResult applied = fixture.service().executeSource(
                MediaDevSourceRightsProvisioning.Mode.APPLY, inputs, fixture.identity);

        assertThat(applied.record()).isNotNull();
        assertThat(applied.record().tenantId()).isEqualTo(TENANT);
        assertThat(applied.record().principalId()).isEqualTo(fixture.identity.principalId());
        assertThat(applied.record().sourceOwnerId()).isEqualTo(fixture.identity.principalId());
        assertThat(applied.record().artifactId()).isEqualTo(image.artifactId());
        assertThat(applied.record().sourceVersion()).isEqualTo(image.versionId());
        assertThat(applied.record().sourceSha256()).isEqualTo(image.sha256());
        assertThat(applied.record().sourceWorkspaceId()).isEqualTo(workspaceId);
        assertThat(applied.record().sourceKind()).isEqualTo(MediaSourceAuthorizationContracts.SourceKind.THIRD_PARTY);
        assertThat(applied.record().humanConsentDisposition())
                .isEqualTo(MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED);
        assertThat(applied.record().consentDecisionId()).isEqualTo("current-consent-row-17");
        assertThat(applied.record().sourceClockEvidenceRef()).isEqualTo("owner-clock-evidence-17");
        assertThat(applied.record().provenanceRef()).isEqualTo("owner-provenance-17");
        var request = org.mockito.ArgumentCaptor.forClass(RegisterRequest.class);
        verify(fixture.rights).register(request.capture(), any());
        assertThat(request.getValue().sourceVersion()).isEqualTo(image.versionId());
        assertThat(request.getValue().sourceSha256()).isEqualTo(image.sha256());
        assertThat(request.getValue().consentDecisionId()).isEqualTo("current-consent-row-17");
    }

    @Test
    void sourceModeRequiresExplicitHumanConsentAndRejectsUnknownKindOrTamperedBytes() {
        Fixture fixture = new Fixture();
        byte[] imageBytes = new byte[] {1, 2, 3, 4};
        MediaArtifact image = fixture.addArtifact("owner-image", "image/webp", imageBytes, Map.of());
        assertThatThrownBy(() -> new MediaDevSourceRightsProvisioning.SourceInputs(
                image.artifactId(), image.versionId(), MediaSourceAuthorizationContracts.SourceKind.HUMAN_RECORDING,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED, "", "owner-clock-18",
                "owner-provenance-18", "media.operation.vision-analysis.v1", "dev.vision-analysis",
                "local-dev", ProviderDataRetention.NONE, CLOCK.instant().plusSeconds(60), "owner-source-18"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requires an exact consent decision");
        assertThatThrownBy(() -> new MediaDevSourceRightsProvisioning.SourceInputs(
                image.artifactId(), image.versionId(), MediaSourceAuthorizationContracts.SourceKind.UNKNOWN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.UNRESOLVED, "", "owner-clock-18",
                "owner-provenance-18", "media.operation.vision-analysis.v1", "dev.vision-analysis",
                "local-dev", ProviderDataRetention.NONE, CLOCK.instant().plusSeconds(60), "owner-source-18"))
                .isInstanceOf(IllegalArgumentException.class);

        String workspaceId = "owner-source-workspace";
        when(fixture.artifacts.lifecycleWorkspaceId(TENANT, fixture.identity.principalId(),
                image.artifactId(), image.versionId())).thenReturn(Optional.of(workspaceId));
        var inputs = sourceInputs(image, MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", "owner-clock-18", "owner-provenance-18");
        fixture.content.put(image.artifactId(), new byte[] {9, 9, 9, 9});
        assertThatThrownBy(() -> fixture.service().executeSource(
                MediaDevSourceRightsProvisioning.Mode.APPLY, inputs, fixture.identity))
                .isInstanceOfSatisfying(MediaDevSourceRightsProvisioning.ProvisioningException.class,
                        failure -> assertThat(failure.code()).isEqualTo("EXACT_SOURCE_CONTENT_INVALID"));
        verify(fixture.rights, never()).register(any(), any());
    }

    @Test
    void sourceModeRequiresExactWorkspaceAndAcceptsOwnerSuppliedWav() {
        Fixture fixture = new Fixture();
        MediaArtifact image = fixture.addArtifact("owner-image", "image/png", new byte[] {1, 2, 3}, Map.of());
        var inputs = sourceInputs(image, MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", "owner-clock-19", "owner-provenance-19");
        assertThatThrownBy(() -> fixture.service().executeSource(
                MediaDevSourceRightsProvisioning.Mode.APPLY, inputs, fixture.identity))
                .isInstanceOfSatisfying(MediaDevSourceRightsProvisioning.ProvisioningException.class,
                        failure -> assertThat(failure.code()).isEqualTo("SOURCE_WORKSPACE_READ_UNAVAILABLE"));
        verify(fixture.rights, never()).register(any(), any());

        MediaArtifact ownerWav = fixture.addArtifact("owner-wav", "audio/wav",
                fixture.content.get(fixture.wav.artifactId()), Map.of("kind", "OWNER_SOURCE"));
        when(fixture.artifacts.lifecycleWorkspaceId(TENANT, fixture.identity.principalId(),
                ownerWav.artifactId(), ownerWav.versionId())).thenReturn(Optional.of("owner-wav-workspace"));
        MediaDevSourceRightsProvisioning.SourceInputs wavInputs = sourceInputs(ownerWav,
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", "owner-clock-19", "owner-provenance-19");
        var wavResult = fixture.service().executeSource(
                MediaDevSourceRightsProvisioning.Mode.APPLY, wavInputs, fixture.identity);
        assertThat(wavResult.record().artifactId()).isEqualTo(ownerWav.artifactId());
        assertThat(wavResult.record().sourceVersion()).isEqualTo(ownerWav.versionId());
        assertThat(wavResult.record().sourceWorkspaceId()).isEqualTo("owner-wav-workspace");
        assertThat(wavResult.record().provenanceRef()).isEqualTo("owner-provenance-19");
    }

    private static MediaDevSourceRightsProvisioning.SourceInputs sourceInputs(MediaArtifact source,
            MediaSourceAuthorizationContracts.SourceKind kind,
            MediaSourceAuthorizationContracts.HumanConsentDisposition disposition,
            String consentId, String clockRef, String provenanceRef) {
        return new MediaDevSourceRightsProvisioning.SourceInputs(source.artifactId(), source.versionId(), kind,
                disposition, consentId, clockRef, provenanceRef, "media.operation.vision-analysis.v1",
                "dev.vision-analysis", "local-dev", ProviderDataRetention.NONE,
                CLOCK.instant().plusSeconds(3600), "owner-source-correlation");
    }

    @Test
    void planIsWriteFreeAndApplyPersistsExactOwnerBoundRecord() throws Exception {
        Fixture fixture = new Fixture();

        MediaDevSourceRightsProvisioning.Result plan = fixture.service().execute(
                MediaDevSourceRightsProvisioning.Mode.PLAN, fixture.inputs, fixture.identity);

        assertThat(plan.applied()).isFalse();
        assertThat(plan.record()).isNull();
        assertThat(plan.wav().versionId()).isEqualTo(fixture.wav.versionId());
        assertThat(plan.wav().sha256()).isEqualTo(fixture.wav.sha256());
        assertThat(plan.sourceClockEvidenceRef()).startsWith("sha256:");
        verify(fixture.rights, never()).register(any(), any());

        MediaDevSourceRightsProvisioning.Result applied = fixture.service().execute(
                MediaDevSourceRightsProvisioning.Mode.APPLY, fixture.inputs, fixture.identity);

        assertThat(applied.applied()).isTrue();
        assertThat(applied.replayed()).isFalse();
        assertThat(applied.record()).isNotNull();
        assertThat(applied.record().tenantId()).isEqualTo(TENANT);
        assertThat(applied.record().principalId()).isEqualTo(fixture.identity.principalId());
        assertThat(applied.record().sourceOwnerId()).isEqualTo(fixture.identity.principalId());
        assertThat(applied.record().artifactId()).isEqualTo(fixture.wav.artifactId());
        assertThat(applied.record().sourceVersion()).isEqualTo(fixture.wav.versionId());
        assertThat(applied.record().sourceSha256()).isEqualTo(fixture.wav.sha256());
        assertThat(applied.record().sourceKind())
                .isEqualTo(MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN);
        assertThat(applied.record().humanConsentDisposition()).isEqualTo(
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT);
        assertThat(applied.record().consentDecisionId()).isEmpty();
        assertThat(applied.record().sourceClockEvidenceRef()).isEqualTo(applied.sourceClockEvidenceRef());
        assertThat(applied.record().provenanceRef())
                .isEqualTo(MediaArtifactVersionReference.from(fixture.report).canonicalRef());
        assertThat(applied.record().allowedOperations()).containsExactly("mix");
        assertThat(applied.record().allowedPurposes()).containsExactly("dev.sound-design");
        assertThat(applied.record().allowedRegions()).containsExactly("local-dev");
        assertThat(applied.record().allowedProviderRetentions()).containsExactly(ProviderDataRetention.NONE);
        assertThat(applied.record().registeredBy()).isEqualTo(fixture.identity.principalId());
    }

    @Test
    void applyReadsAndRegistersTheWorkspaceForTheExactImmutableWavVersion() {
        Fixture fixture = new Fixture();
        String sourceWorkspaceId = "workspace-wav-source";
        when(fixture.artifacts.lifecycleWorkspaceId(TENANT, fixture.identity.principalId(),
                fixture.wav.artifactId(), fixture.wav.versionId())).thenReturn(Optional.of(sourceWorkspaceId));

        MediaDevSourceRightsProvisioning.Result applied = fixture.service().execute(
                MediaDevSourceRightsProvisioning.Mode.APPLY, fixture.inputs, fixture.identity);

        verify(fixture.artifacts).lifecycleWorkspaceId(TENANT, fixture.identity.principalId(),
                fixture.wav.artifactId(), fixture.wav.versionId());
        verify(fixture.rights, org.mockito.Mockito.times(2)).record(
                TENANT, fixture.wav.artifactId(), fixture.wav.versionId());
        var registerRequest = org.mockito.ArgumentCaptor.forClass(RegisterRequest.class);
        verify(fixture.rights).register(registerRequest.capture(), any());
        assertThat(registerRequest.getValue().sourceVersion()).isEqualTo(fixture.wav.versionId());
        assertThat(registerRequest.getValue().sourceWorkspaceId()).isEqualTo(sourceWorkspaceId);
        assertThat(applied.record().sourceVersion()).isEqualTo(fixture.wav.versionId());
        assertThat(applied.record().sourceWorkspaceId()).isEqualTo(sourceWorkspaceId);
    }

    @Test
    void unavailableExactWavWorkspaceLookupFailsBeforeRightsRegistration() {
        Fixture fixture = new Fixture();
        when(fixture.artifacts.lifecycleWorkspaceId(TENANT, fixture.identity.principalId(),
                fixture.wav.artifactId(), fixture.wav.versionId()))
                .thenThrow(new IllegalStateException("workspace lookup unavailable"));

        assertThatThrownBy(() -> fixture.service().execute(MediaDevSourceRightsProvisioning.Mode.APPLY,
                fixture.inputs, fixture.identity))
                .isInstanceOfSatisfying(MediaDevSourceRightsProvisioning.ProvisioningException.class,
                        failure -> assertThat(failure.code()).isEqualTo("SOURCE_WORKSPACE_READ_UNAVAILABLE"));
        verify(fixture.rights, never()).register(any(), any());
    }

    @Test
    void exactApplyReplayIsIdempotentAndChangedScopeConflicts() {
        Fixture fixture = new Fixture();
        MediaDevSourceRightsProvisioning service = fixture.service();
        SourceRecord first = service.execute(MediaDevSourceRightsProvisioning.Mode.APPLY,
                fixture.inputs, fixture.identity).record();

        MediaDevSourceRightsProvisioning.Result replay = service.execute(
                MediaDevSourceRightsProvisioning.Mode.APPLY, fixture.inputs, fixture.identity);

        assertThat(replay.replayed()).isTrue();
        assertThat(replay.record()).isEqualTo(first);
        assertThatThrownBy(() -> service.execute(MediaDevSourceRightsProvisioning.Mode.APPLY,
                new MediaDevSourceRightsProvisioning.Inputs(fixture.report.artifactId(), fixture.report.versionId(),
                        "render", fixture.inputs.purpose(), fixture.inputs.region(), fixture.inputs.providerRetention(),
                        fixture.inputs.expiresAt(), fixture.inputs.correlationId()), fixture.identity))
                .isInstanceOfSatisfying(MediaDevSourceRightsProvisioning.ProvisioningException.class,
                        failure -> assertThat(failure.code()).isEqualTo("SOURCE_RIGHTS_REPLAY_CONFLICT"));
        verify(fixture.rights, org.mockito.Mockito.times(1)).register(any(), any());
    }

    @Test
    void wrongTenantAndWrongPrincipalCannotResolveOwnerReport() {
        Fixture fixture = new Fixture();
        VerifiedIdentity otherTenant = new VerifiedIdentity(ISSUER, SUBJECT, "tenant-other",
                CLOCK.instant(), AssuranceSource.OIDC_VERIFIED);
        VerifiedIdentity otherPrincipal = new VerifiedIdentity(ISSUER, "other-subject", TENANT,
                CLOCK.instant(), AssuranceSource.OIDC_VERIFIED);

        assertThatThrownBy(() -> fixture.service().execute(MediaDevSourceRightsProvisioning.Mode.APPLY,
                fixture.inputs, otherTenant))
                .isInstanceOfSatisfying(MediaDevSourceRightsProvisioning.ProvisioningException.class,
                        failure -> assertThat(failure.code()).isEqualTo("EXACT_SOURCE_ARTIFACT_UNAVAILABLE"));
        assertThatThrownBy(() -> fixture.service().execute(MediaDevSourceRightsProvisioning.Mode.APPLY,
                fixture.inputs, otherPrincipal))
                .isInstanceOfSatisfying(MediaDevSourceRightsProvisioning.ProvisioningException.class,
                        failure -> assertThat(failure.code()).isEqualTo("EXACT_SOURCE_OWNER_OR_VERSION_MISMATCH"));
        verify(fixture.rights, never()).register(any(), any());
    }

    @Test
    void reportContentTamperAndReportBoundWavDigestMismatchFailClosed() throws Exception {
        Fixture tampered = new Fixture();
        byte[] changedReport = tampered.reportBytes.clone();
        changedReport[changedReport.length - 2] ^= 1;
        tampered.content.put(tampered.report.artifactId(), changedReport);
        assertThatThrownBy(() -> tampered.service().execute(MediaDevSourceRightsProvisioning.Mode.APPLY,
                tampered.inputs, tampered.identity))
                .isInstanceOfSatisfying(MediaDevSourceRightsProvisioning.ProvisioningException.class,
                        failure -> assertThat(failure.code()).isEqualTo("MASTER_REPORT_CONTENT_INVALID"));
        verify(tampered.rights, never()).register(any(), any());

        Fixture mismatchedDigest = new Fixture();
        Map<String, Object> outputs = copyMap(mismatchedDigest.reportDocument.get("outputs"));
        Map<String, Object> wavOutput = copyMap(outputs.get("wav"));
        wavOutput.put("sha256", "0".repeat(64));
        outputs.put("wav", wavOutput);
        mismatchedDigest.reportDocument.put("outputs", outputs);
        mismatchedDigest.reissueReport();
        assertThatThrownBy(() -> mismatchedDigest.service().execute(MediaDevSourceRightsProvisioning.Mode.APPLY,
                mismatchedDigest.inputs, mismatchedDigest.identity))
                .isInstanceOfSatisfying(MediaDevSourceRightsProvisioning.ProvisioningException.class,
                        failure -> assertThat(failure.code()).isEqualTo("MASTER_REPORT_WAV_IDENTITY_MISMATCH"));
        verify(mismatchedDigest.rights, never()).register(any(), any());
    }

    @Test
    void duplicateReportJsonKeysFailClosedBeforeRightsMutation() throws Exception {
        Fixture fixture = new Fixture();
        String reportText = new String(fixture.reportBytes, StandardCharsets.UTF_8);
        String field = "\"scope\":\"DEV_ONLY\"";
        assertThat(reportText).contains(field);
        byte[] duplicateFieldReport = reportText.replace(field, field + "," + field)
                .getBytes(StandardCharsets.UTF_8);
        fixture.reissueReport(duplicateFieldReport);

        assertThatThrownBy(() -> fixture.service().execute(MediaDevSourceRightsProvisioning.Mode.APPLY,
                fixture.inputs, fixture.identity))
                .isInstanceOfSatisfying(MediaDevSourceRightsProvisioning.ProvisioningException.class,
                        failure -> assertThat(failure.code()).isEqualTo("MASTER_REPORT_CONTENT_INVALID"));
        verify(fixture.rights, never()).register(any(), any());
        assertThat(fixture.persisted.get()).isNull();
    }

    @Test
    void nonzeroRevocationEpochCannotBeAcceptedAsAnExactApplyReplay() {
        Fixture fixture = new Fixture();
        MediaDevSourceRightsProvisioning service = fixture.service();
        SourceRecord first = service.execute(MediaDevSourceRightsProvisioning.Mode.APPLY,
                fixture.inputs, fixture.identity).record();
        SourceRecord inconsistent = new SourceRecord(first.tenantId(), first.artifactId(), first.sourceVersion(),
                first.sourceSha256(), first.principalId(), first.sourceOwnerId(), first.sourceKind(),
                first.humanConsentDisposition(), first.consentDecisionId(), first.allowedOperations(),
                first.allowedPurposes(), first.allowedRegions(), first.allowedProviderRetentions(),
                first.sourceClockEvidenceRef(), first.provenanceRef(), first.registeredBy(), first.registeredAt(),
                first.expiresAt(), 1L, null);
        fixture.persisted.set(inconsistent);

        assertThatThrownBy(() -> service.execute(MediaDevSourceRightsProvisioning.Mode.APPLY,
                fixture.inputs, fixture.identity))
                .isInstanceOfSatisfying(MediaDevSourceRightsProvisioning.ProvisioningException.class,
                        failure -> assertThat(failure.code()).isEqualTo("SOURCE_RIGHTS_REPLAY_CONFLICT"));
        verify(fixture.rights, org.mockito.Mockito.times(1)).register(any(), any());
        assertThat(fixture.persisted.get()).isEqualTo(inconsistent);
    }

    @Test
    void reportCannotNameAStaleWavVersion() throws Exception {
        Fixture fixture = new Fixture();
        Map<String, Object> outputs = copyMap(fixture.reportDocument.get("outputs"));
        Map<String, Object> wavOutput = copyMap(outputs.get("wav"));
        String staleVersion = "av1_" + "f".repeat(32);
        wavOutput.put("artifactVersionId", staleVersion);
        wavOutput.put("canonicalRef", new MediaArtifactVersionReference(fixture.wav.artifactId(), staleVersion).canonicalRef());
        outputs.put("wav", wavOutput);
        fixture.reportDocument.put("outputs", outputs);
        fixture.reissueReport();

        assertThatThrownBy(() -> fixture.service().execute(MediaDevSourceRightsProvisioning.Mode.APPLY,
                fixture.inputs, fixture.identity))
                .isInstanceOfSatisfying(MediaDevSourceRightsProvisioning.ProvisioningException.class,
                        failure -> assertThat(failure.code()).isEqualTo("EXACT_SOURCE_ARTIFACT_UNAVAILABLE"));
        verify(fixture.rights, never()).register(any(), any());
    }

    @Test
    void privateCommandRefusesEveryNonDevProfileBeforeReadingCredentials() {
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        int status = MediaDevSourceRightsProvisioningCommand.run(new String[] {"apply"},
                Map.of("MEDIA_RUNTIME_ENVIRONMENT", "production"),
                new java.io.ByteArrayInputStream(new byte[0]), new java.io.PrintStream(new ByteArrayOutputStream()),
                new java.io.PrintStream(stderr), CLOCK);

        assertThat(status).isEqualTo(2);
        assertThat(stderr.toString(StandardCharsets.UTF_8)).contains("DEV_PROFILE_REQUIRED");
    }

    @Test
    void missingDeployerTargetAllowlistRefusesBeforeTokenParsingOrProviderLoading() {
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        int status = MediaDevSourceRightsProvisioningCommand.run(new String[] {"plan"},
                Map.of("MEDIA_RUNTIME_ENVIRONMENT", "dev"),
                new java.io.ByteArrayInputStream(new byte[0]), new java.io.PrintStream(new ByteArrayOutputStream()),
                new java.io.PrintStream(stderr), CLOCK);

        assertThat(status).isEqualTo(2);
        assertThat(stderr.toString(StandardCharsets.UTF_8))
                .contains("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_REQUIRED");
    }

    @Test
    void operatorPermissionIsPinnedToTheDedicatedSourceRightsScope() {
        assertThat(MediaDevSourceRightsProvisioningCommand.OPERATOR_PERMISSION)
                .isEqualTo("media:source-rights:dev:provision");
    }

    @Test
    void fractionalReportFramesAndClockTicksAreRejectedExactly() throws Exception {
        Fixture reportFraction = new Fixture();
        Map<String, Object> format = copyMap(reportFraction.reportDocument.get("format"));
        format.put("frames", new java.math.BigDecimal("24000.5"));
        reportFraction.reportDocument.put("format", format);
        reportFraction.reissueReport();
        assertThatThrownBy(() -> reportFraction.service().execute(MediaDevSourceRightsProvisioning.Mode.PLAN,
                reportFraction.inputs, reportFraction.identity))
                .isInstanceOfSatisfying(MediaDevSourceRightsProvisioning.ProvisioningException.class,
                        failure -> assertThat(failure.code()).isEqualTo("MASTER_REPORT_FRAME_COUNT_INVALID"));

        Fixture clockFraction = new Fixture();
        Map<String, Object> receipt = copyMap(clockFraction.reportDocument.get("sourceClockEvidence"));
        receipt.put("durationTicks", new java.math.BigDecimal("24000.5"));
        Map<String, Object> digestMaterial = new LinkedHashMap<>(receipt);
        digestMaterial.remove("evidenceRef");
        digestMaterial.remove("source");
        receipt.put("evidenceRef", "sha256:" + sha(MediaDevSourceClockEvidence.canonicalJson(digestMaterial)));
        assertThatThrownBy(() -> MediaDevSourceClockEvidence.requireValidReceipt(
                JSON.valueToTree(receipt), clockFraction.wav.sha256(), 24_000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exact integer");
    }

    private static Map<String, Object> copyMap(Object value) {
        Map<?, ?> input = (Map<?, ?>) value;
        Map<String, Object> copy = new LinkedHashMap<>();
        input.forEach((key, item) -> copy.put((String) key, item));
        return copy;
    }

    private static final class Fixture {
        final VerifiedIdentity identity = new VerifiedIdentity(
                ISSUER, SUBJECT, TENANT, CLOCK.instant(), AssuranceSource.OIDC_VERIFIED);
        final MediaArtifactStore artifacts = mock(MediaArtifactStore.class);
        final MediaSourceRightsAdministration rights = mock(MediaSourceRightsAdministration.class);
        final Map<String, MediaArtifact> artifactRows = new HashMap<>();
        final Map<String, byte[]> content = new HashMap<>();
        final AtomicReference<SourceRecord> persisted = new AtomicReference<>();
        final MediaDevMasterSpec.Stem generatorSpec = MediaDevMasterSpec.parseStem(
                Map.of("kind", "TONE", "durationMs", 500, "frequencyHz", 440.0), "$.spec");
        final MediaArtifact source;
        final MediaArtifact wav;
        MediaArtifact report;
        final byte[] reportBytes;
        Map<String, Object> reportDocument;
        MediaDevSourceRightsProvisioning.Inputs inputs;

        Fixture() {
            when(artifacts.storeId()).thenReturn("s3-postgresql");
            when(artifacts.ready()).thenReturn(true);
            when(artifacts.durable()).thenReturn(true);
            when(artifacts.productionEligible()).thenReturn(false);
            when(rights.administrationId()).thenReturn("postgresql-media-source-rights");
            when(rights.ready()).thenReturn(true);
            when(rights.productionEligible()).thenReturn(false);

            byte[] sourceBytes = MediaDevAudioWav.write(new MediaDevAudioWav.Pcm(
                    MediaDevMasterSpec.RATE, generatorSpec.channels(), MediaDevMasterDsp.synthesize(generatorSpec)),
                    MediaDevMasterRuntime.ownerComment("original procedural stem", TENANT, identity.principalId()));
            source = artifact("source-stem", "audio/wav", sourceBytes, Map.of(
                    "stemSchema", MediaDevMasterRuntime.SCHEMA_STEM,
                    "kind", MediaDevMasterRuntime.KIND_STEM,
                    "scope", "DEV_ONLY",
                    "generatorSpec", generatorSpec.canonical(),
                    "generatorSpecSha256", sha(MediaDevSourceClockEvidence.canonicalJson(generatorSpec.canonical())),
                    "generator", Map.of("algorithm", MediaDevMasterDsp.SYNTH_ALGORITHM,
                            "version", MediaDevMasterDsp.SYNTH_VERSION, "origin", "ORIGINAL_PROCEDURAL_SYNTHESIS",
                            "thirdPartyMaterial", false)));
            double[][] bus = MediaDevMasterDsp.mix(List.of(new MediaDevMasterDsp.Placed(
                    MediaDevMasterDsp.synthesize(generatorSpec), generatorSpec.channels(), 0.0, 0.0,
                    0, 0, 0)), generatorSpec.frames());
            MediaDevMasterDsp.Mastered mastered = MediaDevMasterDsp.master(bus[0], bus[1], -16.0, -1.0);
            byte[] wavBytes = MediaDevAudioWav.write(new MediaDevAudioWav.Pcm(
                    MediaDevMasterSpec.RATE, 2, mastered.pcm()),
                    MediaDevMasterRuntime.ownerComment("master", TENANT, identity.principalId()));
            long frames = mastered.pcm().length / 2;
            Map<String, Object> clockReceipt = new LinkedHashMap<>(MediaDevSourceClockEvidence.create(
                    sha(wavBytes), wavBytes.length, frames,
                    List.of(new MediaDevSourceClockEvidence.GeneratorSource(source, generatorSpec))));
            wav = artifact("master-wav", "audio/wav", wavBytes, Map.ofEntries(
                    Map.entry("masterSchema", MediaDevMasterRuntime.SCHEMA_MASTER),
                    Map.entry("kind", MediaDevMasterRuntime.KIND_WAV),
                    Map.entry("scope", "DEV_ONLY"),
                    Map.entry("sourceClockId", clockReceipt.get("clockId")),
                    Map.entry("sourceClockMappingEvidenceRef", clockReceipt.get("evidenceRef")),
                    Map.entry("sourceClockTicksPerSecond", MediaDevSourceClockEvidence.PCM_RATE_HZ),
                    Map.entry("sourceDurationTicks", frames),
                    Map.entry("sourceClockEvidenceRef", clockReceipt.get("evidenceRef"))));
            clockReceipt.put("source", MediaDevSourceClockEvidence.artifactRef(wav));

            Map<String, Object> sourceRef = new LinkedHashMap<>(MediaDevSourceClockEvidence.artifactRef(source));
            sourceRef.put("origin", "ORIGINAL_PROCEDURAL_SYNTHESIS");
            Map<String, Object> stemLineage = new LinkedHashMap<>(sourceRef);
            stemLineage.put("index", 0);
            stemLineage.put("generatorSpec", generatorSpec.canonical());
            stemLineage.put("generatorSpecSha256", sha(MediaDevSourceClockEvidence.canonicalJson(generatorSpec.canonical())));
            stemLineage.put("channels", generatorSpec.channels());
            stemLineage.put("channelHandling", "MONO_PANNED_TO_STEREO");
            stemLineage.put("frames", generatorSpec.frames());
            stemLineage.put("gainDb", 0.0);
            stemLineage.put("pan", 0.0);
            stemLineage.put("startFrame", 0);
            stemLineage.put("fadeInFrames", 0);
            stemLineage.put("fadeOutFrames", 0);
            Map<String, Object> request = Map.of("stems", List.of(Map.of(
                    "artifactId", source.artifactId(), "artifactVersionId", source.versionId(),
                    "gainDb", 0.0, "pan", 0.0, "startFrame", 0, "fadeInFrames", 0, "fadeOutFrames", 0)),
                    "durationFrames", (int) frames,
                    "target", Map.of("integratedLufs", -16.0, "truePeakDbtp", -1.0));
            Map<String, Object> output = Map.of("artifactId", wav.artifactId(),
                    "artifactVersionId", wav.versionId(),
                    "canonicalRef", MediaArtifactVersionReference.from(wav).canonicalRef(),
                    "sha256", wav.sha256(), "bytes", wav.sizeBytes(), "contentType", "audio/wav");
            reportDocument = new LinkedHashMap<>();
            reportDocument.put("schema", MediaDevMasterRuntime.SCHEMA_REPORT);
            reportDocument.put("scope", "DEV_ONLY");
            reportDocument.put("request", request);
            reportDocument.put("resolvedDurationFrames", (int) frames);
            reportDocument.put("format", Map.of("sampleRate", MediaDevMasterSpec.RATE,
                    "channels", 2, "bitsPerSample", 16, "frames", frames));
            reportDocument.put("sources", List.of(sourceRef));
            reportDocument.put("stems", List.of(stemLineage));
            reportDocument.put("outputs", Map.of("wav", output));
            reportDocument.put("sourceClockEvidence", Map.copyOf(clockReceipt));
            reportBytes = JSON.writeValueAsBytes(reportDocument);
            report = reportArtifact(reportBytes);
            inputs = new MediaDevSourceRightsProvisioning.Inputs(report.artifactId(), report.versionId(),
                    "mix", "dev.sound-design", "local-dev", ProviderDataRetention.NONE,
                    CLOCK.instant().plusSeconds(3600), "provision-test-1");

            when(artifacts.artifact(anyString(), any(MediaArtifactVersionReference.class))).thenAnswer(invocation -> {
                String requestedTenant = invocation.getArgument(0);
                MediaArtifactVersionReference reference = invocation.getArgument(1);
                MediaArtifact found = artifactRows.get(reference.artifactId());
                return found != null && found.tenantId().equals(requestedTenant)
                        && found.versionId().equals(reference.versionId()) ? Optional.of(found) : Optional.empty();
            });
            try {
                doAnswer(invocation -> {
                    String requestedTenant = invocation.getArgument(0);
                    String requestedPrincipal = invocation.getArgument(1);
                    String artifactId = invocation.getArgument(2);
                    OutputStream outputStream = invocation.getArgument(4);
                    long maxBytes = invocation.getArgument(5);
                    MediaArtifact found = artifactRows.get(artifactId);
                    byte[] bytes = content.get(artifactId);
                    if (found == null || bytes == null || !found.tenantId().equals(requestedTenant)
                            || !found.principalId().equals(requestedPrincipal) || bytes.length > maxBytes) {
                        return Optional.empty();
                    }
                    outputStream.write(bytes);
                    return Optional.of(new ArtifactContentReadReceipt(found.version(), found.sha256(), bytes.length));
                }).when(artifacts).copyContent(anyString(), anyString(), anyString(), any(ArtifactVersion.class),
                        any(OutputStream.class), anyLong());
            } catch (java.io.IOException impossible) {
                throw new AssertionError(impossible);
            }
            when(rights.record(anyString(), anyString(), anyString())).thenAnswer(invocation -> {
                SourceRecord record = persisted.get();
                if (record == null || !record.tenantId().equals(invocation.getArgument(0))
                        || !record.artifactId().equals(invocation.getArgument(1))
                        || !record.sourceVersion().equals(invocation.getArgument(2))) return Optional.empty();
                return Optional.of(record);
            });
            when(rights.register(any(RegisterRequest.class), any())).thenAnswer(invocation -> {
                RegisterRequest requestToPersist = invocation.getArgument(0);
                var actor = invocation.<MediaSourceAuthorizationContracts.AuthenticatedPrincipal>getArgument(1);
                SourceRecord record = new SourceRecord(requestToPersist.tenantId(), requestToPersist.artifactId(),
                        requestToPersist.sourceVersion(), requestToPersist.sourceSha256(), requestToPersist.principalId(),
                        requestToPersist.sourceOwnerId(), requestToPersist.sourceKind(),
                        requestToPersist.humanConsentDisposition(), requestToPersist.consentDecisionId(),
                        requestToPersist.allowedOperations(), requestToPersist.allowedPurposes(),
                        requestToPersist.allowedRegions(), requestToPersist.allowedProviderRetentions(),
                        requestToPersist.sourceClockEvidenceRef(), requestToPersist.provenanceRef(),
                        actor.principalId(), CLOCK.instant(), requestToPersist.expiresAt(), 0L, null,
                        requestToPersist.sourceWorkspaceId());
                persisted.set(record);
                return record;
            });
        }

        MediaDevSourceRightsProvisioning service() {
            return new MediaDevSourceRightsProvisioning(artifacts, rights, CLOCK);
        }

        void reissueReport() throws Exception {
            reissueReport(JSON.writeValueAsBytes(reportDocument));
        }

        void reissueReport(byte[] updated) {
            report = reportArtifact(updated);
            inputs = new MediaDevSourceRightsProvisioning.Inputs(report.artifactId(), report.versionId(),
                    inputs.operation(), inputs.purpose(), inputs.region(), inputs.providerRetention(),
                    inputs.expiresAt(), inputs.correlationId());
        }

        private MediaArtifact reportArtifact(byte[] bytes) {
            Map<String, Object> metadata = Map.of(
                    "masterSchema", MediaDevMasterRuntime.SCHEMA_MASTER,
                    "kind", MediaDevMasterRuntime.KIND_REPORT,
                    "scope", "DEV_ONLY",
                    "siblings", Map.of("wav", MediaDevSourceClockEvidence.artifactRef(wav)),
                    "sourceClockEvidence", reportDocument.get("sourceClockEvidence"),
                    "sourceClockEvidenceRef", MediaDevSourceClockEvidence.evidenceRef(
                            new LinkedHashMap<>((Map<String, Object>) reportDocument.get("sourceClockEvidence"))));
            return artifact("master-report", "application/json", bytes, metadata);
        }

        private MediaArtifact artifact(String role, String contentType, byte[] bytes, Map<String, Object> metadata) {
            String artifactId = role + "-id";
            MediaArtifact artifact = new MediaArtifact(TENANT, identity.principalId(), artifactId,
                    "av1_" + java.util.UUID.randomUUID().toString().replace("-", ""),
                    role + "." + (contentType.equals("audio/wav") ? "wav" : "json"), contentType,
                    bytes.length, sha(bytes), "s3://unit-test-bucket/" + artifactId, "INTERNAL",
                    CLOCK.instant(), CLOCK.instant().plusSeconds(86_400), metadata);
            artifactRows.put(artifactId, artifact);
            content.put(artifactId, bytes);
            return artifact;
        }

        MediaArtifact addArtifact(String role, String contentType, byte[] bytes, Map<String, Object> metadata) {
            return artifact(role, contentType, bytes, metadata);
        }
    }

    private static String sha(byte[] bytes) {
        try { return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
