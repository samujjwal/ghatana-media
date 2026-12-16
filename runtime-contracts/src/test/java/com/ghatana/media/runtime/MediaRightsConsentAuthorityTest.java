package com.ghatana.media.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.runtime.MediaRecorderRenderContracts.SourceRightsDecisionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRightsConsentAuthority.AttestRequest;
import com.ghatana.media.runtime.MediaRightsConsentAuthority.Code;
import com.ghatana.media.runtime.MediaRightsConsentAuthority.RightsConsentException;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationRecord;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationOrigin;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Reason;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.StatementKind;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Status;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseProvenance;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseRegistration;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseParent;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseProvenance;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseRegistration;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationStore;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ConfirmResult;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Confirmation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RevokeResult;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Revocation;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** Unit tests use clearly synthetic TEST principals; they prove logic, not any real person's rights. */
class MediaRightsConsentAuthorityTest {
    private static final String TENANT = "tenant-test";
    private static final String UPLOADER = "test-principal-uploader";
    private static final String REVIEWER = "test-principal-reviewer";
    private static final String ARTIFACT = "artifact-test-1";
    private static final String DIGEST = "a".repeat(64);
    private static final String VERSION = "av1_test_version_a";
    private static final String OTHER_VERSION = "av1_test_version_b";
    private static final String OTHER_DIGEST = "b".repeat(64);
    private static final Instant T0 = Instant.parse("2026-11-14T10:00:00Z");

    private final MutableClock clock = new MutableClock(T0);
    private final InMemoryMediaRightsAttestationStore store = new InMemoryMediaRightsAttestationStore();
    private final MediaRightsConsentAuthority authority = new MediaRightsConsentAuthority(store, clock);

    private static AuthenticatedPrincipal who(String principal) {
        return new AuthenticatedPrincipal(TENANT, principal, T0);
    }

    private AttestRequest request(StatementKind kind, Set<Scope> scopes, Instant expires, String confirmer) {
        return new AttestRequest(ARTIFACT, VERSION, DIGEST, kind, scopes, "TEST basis: synthetic fixture statement",
                null, confirmer, expires);
    }

    private ResolutionRequest ask(Scope scope) { return new ResolutionRequest(TENANT, ARTIFACT, VERSION, DIGEST, scope); }

    private static void assertCode(Throwable failure, Code code) {
        assertThat(failure).isInstanceOfSatisfying(RightsConsentException.class, e -> assertThat(e.code()).isEqualTo(code));
    }

    @Test
    void noRecordsIsDeniedAndAnUnconfiguredResolverIsUnavailable() {
        assertThat(authority.resolve(ask(Scope.PROCESSING)).verdict()).isEqualTo(Verdict.DENIED);
        assertThat(authority.resolve(ask(Scope.PROCESSING)).reasons()).containsExactly(Reason.NO_ATTESTATION);
        Resolution unavailable = RightsConsentResolver.unavailable().resolve(ask(Scope.EXTERNAL_DELIVERY));
        assertThat(unavailable.verdict()).isEqualTo(Verdict.UNAVAILABLE);
        assertThat(unavailable.admitted()).isFalse();
    }

    @Test
    void processingScopeNeedsNoSecondPerson() {
        authority.attest(who(UPLOADER), request(StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING), null, null));
        Resolution resolution = authority.resolve(ask(Scope.PROCESSING));
        assertThat(resolution.verdict()).isEqualTo(Verdict.ADMITTED);
        assertThat(resolution.attestationIds()).hasSize(1);
    }

    @Test
    void verifiedLicenseRegistrationIsIdempotentAndProcessingOnly() {
        AuthenticatedPrincipal workload = new AuthenticatedPrincipal(TENANT, "oidc:123456789012:license-worker",
                T0, AssuranceSource.OIDC_VERIFIED);
        VerifiedLicenseRegistration registration = licenseRegistration();

        var first = authority.registerVerifiedLicense(workload, registration);
        var replay = authority.registerVerifiedLicense(workload, registration);

        assertThat(first.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.record().attestation().attestationId())
                .isEqualTo(first.record().attestation().attestationId());
        assertThat(store.listForArtifact(TENANT, ARTIFACT)).hasSize(1);
        var attestation = first.record().attestation();
        assertThat(attestation.origin()).isEqualTo(AttestationOrigin.VERIFIED_LICENSE);
        assertThat(attestation.attestingPrincipalId()).isEqualTo(workload.principalId());
        assertThat(attestation.scopes()).containsExactly(Scope.PROCESSING);
        assertThat(attestation.verifiedLicenseProvenance().publisher()).isEqualTo("Fixture Publisher");
        assertThat(authority.resolve(ask(Scope.PROCESSING)).reasons())
                .containsExactly(Reason.LICENSE_PURPOSE_NOT_ALLOWED);
        assertThat(authority.resolve(new ResolutionRequest(TENANT, ARTIFACT, VERSION, DIGEST,
                Scope.PROCESSING, "audio.master")).reasons())
                .containsExactly(Reason.LICENSE_PURPOSE_NOT_ALLOWED);
        ResolutionRequest authorizedPurpose = new ResolutionRequest(TENANT, ARTIFACT, VERSION, DIGEST,
                Scope.PROCESSING, "audio.restore");
        Resolution admitted = authority.resolve(authorizedPurpose);
        assertThat(admitted.verdict()).isEqualTo(Verdict.ADMITTED);
        assertThat(authority.verifiedLicenseProvenance(authorizedPurpose, admitted))
                .extracting(VerifiedLicenseProvenance::licenseId).containsExactly("CC0-1.0");
        assertThat(authority.resolve(ask(Scope.EXTERNAL_DELIVERY)).reasons())
                .containsExactly(Reason.SCOPE_NOT_COVERED);
        assertThat(authority.resolve(ask(Scope.VOICE_OR_LIKENESS_USE)).reasons())
                .containsExactly(Reason.SCOPE_NOT_COVERED);
    }

    @Test
    void preparationManifestBindingChangesNewProvenanceButPreservesHistoricalSemanticDigest() {
        VerifiedLicenseProvenance legacy = licenseRegistration().provenance();
        assertThat(legacy.provenanceSha256())
                .isEqualTo("cd51ea0a90706e47c96567f25385b91d1b1d871120eaeb9946aa814b22bc6e29");

        VerifiedLicenseProvenance bound = new VerifiedLicenseProvenance(
                legacy.catalogEntryId(), legacy.catalogVersion(), legacy.artifactOwnerPrincipalId(),
                legacy.workspaceId(), legacy.sourceOwner(), legacy.publisher(), legacy.licenseId(),
                legacy.licenseVersion(), legacy.sourceUrl(), legacy.upstreamAssetSha256(),
                legacy.upstreamFileSha256s(), legacy.upstreamArchiveSha256(), legacy.preparedArtifactSha256(),
                legacy.verificationEvidenceRef(), legacy.verificationEvidenceSha256(),
                "repo:reference-pack/preparation-manifest.json", "9".repeat(64),
                legacy.requiredAttribution(), legacy.allowedProcessingPurposes());
        assertThat(bound.preparationManifestRef()).isEqualTo("repo:reference-pack/preparation-manifest.json");
        assertThat(bound.preparationManifestSha256()).isEqualTo("9".repeat(64));
        assertThat(bound.provenanceSha256()).isNotEqualTo(legacy.provenanceSha256());

        assertThatThrownBy(() -> new VerifiedLicenseProvenance(
                legacy.catalogEntryId(), legacy.catalogVersion(), legacy.artifactOwnerPrincipalId(),
                legacy.workspaceId(), legacy.sourceOwner(), legacy.publisher(), legacy.licenseId(),
                legacy.licenseVersion(), legacy.sourceUrl(), legacy.upstreamAssetSha256(),
                legacy.upstreamFileSha256s(), legacy.upstreamArchiveSha256(), legacy.preparedArtifactSha256(),
                legacy.verificationEvidenceRef(), legacy.verificationEvidenceSha256(),
                "repo:reference-pack/preparation-manifest.json", "", legacy.requiredAttribution(),
                legacy.allowedProcessingPurposes()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must either both be present or both be absent");
    }

    @Test
    void verifiedLicenseRegistrationRejectsUnverifiedAndConflictingRegistrars() {
        AuthenticatedPrincipal unverified = who("test-license-worker");
        assertThatThrownBy(() -> authority.registerVerifiedLicense(unverified, licenseRegistration()))
                .satisfies(e -> assertCode(e, Code.UNAUTHORIZED_REGISTRAR));

        AuthenticatedPrincipal verified = new AuthenticatedPrincipal(TENANT, "oidc:123456789012:license-worker",
                T0, AssuranceSource.OIDC_VERIFIED);
        authority.registerVerifiedLicense(verified, licenseRegistration());
        VerifiedLicenseProvenance changed = new VerifiedLicenseProvenance("kenney-fixture", "2026-12-12",
                "artifact-owner", "workspace-fixture", "Fixture Source Owner", "Other Publisher",
                "CC0-1.0", "1.0", "https://example.test/source.zip", "c".repeat(64), Set.of("d".repeat(64)),
                "e".repeat(64), DIGEST, "evidence:fixture/license", "f".repeat(64), "", Set.of("audio.restore"));
        VerifiedLicenseRegistration conflicting = new VerifiedLicenseRegistration(
                ARTIFACT, VERSION, DIGEST, T0.plus(Duration.ofHours(1)), changed);
        assertThatThrownBy(() -> authority.registerVerifiedLicense(verified, conflicting))
                .satisfies(e -> assertCode(e, Code.REGISTRATION_CONFLICT));
        AuthenticatedPrincipal otherWorkload = new AuthenticatedPrincipal(TENANT, "oidc:123456789012:other-worker",
                T0, AssuranceSource.OIDC_VERIFIED);
        assertThatThrownBy(() -> authority.registerVerifiedLicense(otherWorkload, licenseRegistration()))
                .satisfies(e -> assertCode(e, Code.REGISTRATION_CONFLICT));
    }

    @Test
    void verifiedLicenseRegistrationIsTenantBoundExpiresAndCanBeRevoked() {
        AuthenticatedPrincipal workload = new AuthenticatedPrincipal(TENANT, "oidc:123456789012:license-worker",
                T0, AssuranceSource.OIDC_VERIFIED);
        var registered = authority.registerVerifiedLicense(workload, licenseRegistration());
        ResolutionRequest authorizedPurpose = new ResolutionRequest(TENANT, ARTIFACT, VERSION, DIGEST,
                Scope.PROCESSING, "audio.restore");
        assertThat(authority.resolve(authorizedPurpose).admitted()).isTrue();
        assertThat(authority.resolve(new ResolutionRequest("other-tenant", ARTIFACT, VERSION, DIGEST,
                Scope.PROCESSING)).verdict()).isEqualTo(Verdict.DENIED);

        AuthenticatedPrincipal otherWorkload = new AuthenticatedPrincipal(TENANT, "oidc:123456789012:other-worker",
                T0, AssuranceSource.OIDC_VERIFIED);
        assertThatThrownBy(() -> authority.revoke(otherWorkload,
                registered.record().attestation().attestationId(), "TEST: wrong registrar"))
                .satisfies(e -> assertCode(e, Code.NOT_PERMITTED_TO_REVOKE));

        authority.revoke(workload, registered.record().attestation().attestationId(), "TEST: catalog grant withdrawn");
        assertThat(authority.resolve(authorizedPurpose).verdict()).isEqualTo(Verdict.REVOKED);
        assertThatThrownBy(() -> authority.registerVerifiedLicense(workload,
                new VerifiedLicenseRegistration(ARTIFACT, VERSION, DIGEST, T0, licenseRegistration().provenance())))
                .satisfies(e -> assertCode(e, Code.INVALID));
    }

    @Test
    void derivedLicenseIsExactProcessingOnlyAndClosesWhenItsParentIsRevoked() {
        String issuer = "https://issuer.example.test/realm";
        String subject = "media-license-source-registrar";
        String principalId = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject);
        AuthenticatedPrincipal workload = new AuthenticatedPrincipal(TENANT, principalId,
                T0, AssuranceSource.OIDC_VERIFIED);
        var source = authority.registerVerifiedLicense(workload, licenseRegistration()).record().attestation();
        String outputDigest = "6".repeat(64);
        String outputVersion = "av1_derived_output_test";
        String parameters = "{}";
        String parametersSha = "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a";
        DerivedLicenseParent parent = new DerivedLicenseParent(source.attestationId(), source.artifactId(),
                source.artifactVersion(), source.contentSha256(), source.expiresAt(),
                source.verifiedLicenseProvenance());
        DerivedLicenseProvenance provenance = new DerivedLicenseProvenance(outputDigest, java.util.List.of(parent),
                "audio.restore", "TEST_AUDIO_RESTORE", "test-engine", "1.0", parameters,
                "sha256:" + parametersSha, parametersSha, "", Set.of("audio.restore"));
        DerivedLicenseRegistration registration = new DerivedLicenseRegistration("artifact-derived-output",
                outputVersion, outputDigest, T0.plus(Duration.ofMinutes(30)), provenance);

        assertThatThrownBy(() -> authority.registerDerivedLicense(workload, registration))
                .satisfies(e -> assertCode(e, Code.UNAUTHORIZED_REGISTRAR));
        MediaRightsConsentAuthority configuredRegistrar = MediaRightsConsentAuthority
                .withDerivedLicenseRegistrar(store, clock, issuer, subject);
        var created = configuredRegistrar.registerDerivedLicense(workload, registration);
        var replay = configuredRegistrar.registerDerivedLicense(workload, registration);
        assertThat(created.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();
        assertThat(created.record().attestation().origin()).isEqualTo(AttestationOrigin.DERIVED_LICENSE);
        assertThat(created.record().attestation().scopes()).containsExactly(Scope.PROCESSING);
        assertThat(MediaRightsConsentAuthority.currentDerivedLicenseAllows(created.record(), "audio.restore", T0,
                store::find)).isTrue();
        assertThat(MediaRightsConsentAuthority.currentDerivedLicenseAllows(created.record(), "audio.master", T0,
                store::find)).isFalse();
        ResolutionRequest outputRequest = new ResolutionRequest(TENANT, "artifact-derived-output", outputVersion,
                outputDigest, Scope.PROCESSING, "audio.restore");
        Resolution admitted = authority.resolve(outputRequest);
        assertThat(admitted.verdict()).isEqualTo(Verdict.ADMITTED);
        assertThat(authority.verifiedLicenseProvenance(outputRequest, admitted))
                .containsExactly(source.verifiedLicenseProvenance());
        assertThat(authority.resolve(new ResolutionRequest(TENANT, "artifact-derived-output", outputVersion,
                outputDigest, Scope.PROCESSING, "audio.master")).reasons())
                .containsExactly(Reason.LICENSE_PURPOSE_NOT_ALLOWED);
        assertThat(authority.resolve(new ResolutionRequest(TENANT, "artifact-derived-output", outputVersion,
                outputDigest, Scope.EXTERNAL_DELIVERY)).reasons()).containsExactly(Reason.SCOPE_NOT_COVERED);

        configuredRegistrar.revoke(workload, source.attestationId(), "TEST: source grant withdrawn");
        assertThat(configuredRegistrar.resolve(outputRequest).verdict()).isEqualTo(Verdict.REVOKED);
        assertThat(MediaRightsConsentAuthority.currentDerivedLicenseAllows(created.record(), "audio.restore", T0,
                store::find)).isFalse();
    }

    @Test
    void derivedProjectReferenceRequiresExactCurrentPurposeAndParentLineage() {
        String issuer = "https://issuer.example.test/realm";
        String subject = "media-license-source-registrar";
        var workload = new AuthenticatedPrincipal(TENANT, MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject),
                T0, AssuranceSource.OIDC_VERIFIED);
        var base = licenseRegistration().provenance();
        var license = new VerifiedLicenseProvenance(base.catalogEntryId(), base.catalogVersion(),
                base.artifactOwnerPrincipalId(), base.workspaceId(), base.sourceOwner(), base.publisher(),
                base.licenseId(), base.licenseVersion(), base.sourceUrl(), base.upstreamAssetSha256(),
                base.upstreamFileSha256s(), base.upstreamArchiveSha256(), OTHER_DIGEST,
                base.verificationEvidenceRef(), base.verificationEvidenceSha256(), base.requiredAttribution(),
                Set.of("reference-scene.run", MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE));
        var parent = authority.registerVerifiedLicense(workload, new VerifiedLicenseRegistration(
                "artifact-parent", "av1_parent", OTHER_DIGEST, T0.plus(Duration.ofHours(1)), license))
                .record().attestation();
        var parentRef = new DerivedLicenseParent(parent.attestationId(), parent.artifactId(),
                parent.artifactVersion(), parent.contentSha256(), parent.expiresAt(), license);
        String parametersSha = "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a";
        var provenance = new DerivedLicenseProvenance(DIGEST, List.of(parentRef), "reference-scene.run",
                "TEST_TEMPLATE", "test-engine", "1.0", "{}", "sha256:" + parametersSha, parametersSha,
                "", Set.of("reference-scene.run", MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE));
        var configured = MediaRightsConsentAuthority.withDerivedLicenseRegistrar(store, clock, issuer, subject);
        var child = configured.registerDerivedLicense(workload, new DerivedLicenseRegistration(
                ARTIFACT, VERSION, DIGEST, T0.plus(Duration.ofMinutes(30)), provenance)).record().attestation();
        String childId = child.attestationId();
        var binding = new MediaSourceAuthorizationContracts.ProjectReferenceBinding(
                base.workspaceId(), base.workspaceId(), "project", "head", "revision", "timeline", "version");
        var request = licensedProjectAttachRequest(binding, MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE);
        var resolution = new ResolutionRequest(TENANT, ARTIFACT, VERSION, DIGEST, Scope.PROCESSING,
                MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE);
        assertThat(configured.currentDerivedLicenseProvenance(resolution, childId)).contains(provenance);
        assertThat(configured.currentDerivedLicenseProvenance(new ResolutionRequest(TENANT, ARTIFACT, OTHER_VERSION,
                DIGEST, Scope.PROCESSING, resolution.purpose()), childId)).isEmpty();
        assertThat(configured.currentDerivedLicenseProvenance(new ResolutionRequest(TENANT, ARTIFACT, VERSION,
                DIGEST, Scope.PROCESSING, "audio.master"), childId)).isEmpty();
        var evidence = licensedEvidence(request, childId, MediaSourceRightsAdministration.derivedSourceOwner(childId));
        var gate = MediaRightsConsentAuthority.gate(delegate(new MediaSourceAuthorizationContracts.Decision(
                MediaSourceAuthorizationContracts.Status.ALLOWED, evidence)), configured);
        assertThat(gate.resolve(request, who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
        var wrongOwner = MediaRightsConsentAuthority.gate(delegate(new MediaSourceAuthorizationContracts.Decision(
                MediaSourceAuthorizationContracts.Status.ALLOWED, licensedEvidence(request, childId))), configured);
        assertThat(wrongOwner.resolve(request, who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
        configured.revoke(workload, parent.attestationId(), "TEST: parent withdrawn");
        assertThat(configured.currentDerivedLicenseProvenance(resolution, childId)).isEmpty();
        assertThat(gate.resolve(request, who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);
    }

    @Test
    void derivedOfDerivedAdmissionTracksChildAndAncestorRevocation() {
        String issuer = "https://issuer.example.test/realm";
        String subject = "media-license-source-registrar";
        String principalId = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject);
        AuthenticatedPrincipal workload = new AuthenticatedPrincipal(TENANT, principalId,
                T0, AssuranceSource.OIDC_VERIFIED);
        MediaRightsConsentAuthority registrar = MediaRightsConsentAuthority
                .withDerivedLicenseRegistrar(store, clock, issuer, subject);
        VerifiedLicenseProvenance base = licenseRegistration().provenance();
        VerifiedLicenseProvenance attributed = new VerifiedLicenseProvenance(base.catalogEntryId(),
                base.catalogVersion(), base.artifactOwnerPrincipalId(), base.workspaceId(), base.sourceOwner(),
                base.publisher(), base.licenseId(), base.licenseVersion(), base.sourceUrl(),
                base.upstreamAssetSha256(), base.upstreamFileSha256s(), base.upstreamArchiveSha256(),
                base.preparedArtifactSha256(), base.verificationEvidenceRef(), base.verificationEvidenceSha256(),
                "Attribution: Fixture Publisher; modifications disclosed", base.allowedProcessingPurposes());
        var source = registrar.registerVerifiedLicense(workload, new VerifiedLicenseRegistration(ARTIFACT, VERSION,
                DIGEST, T0.plus(Duration.ofHours(1)), attributed)).record().attestation();
        String parametersSha = "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a";
        DerivedLicenseParent sourceRef = new DerivedLicenseParent(source.attestationId(), source.artifactId(),
                source.artifactVersion(), source.contentSha256(), source.expiresAt(),
                source.verifiedLicenseProvenance());
        DerivedLicenseProvenance firstProvenance = new DerivedLicenseProvenance("6".repeat(64),
                List.of(sourceRef), "audio.restore", "TEST_FIRST_DERIVATION", "test-engine", "1.0", "{}",
                "sha256:" + parametersSha, parametersSha, attributed.requiredAttribution(), Set.of("audio.restore"));
        var first = registrar.registerDerivedLicense(workload, new DerivedLicenseRegistration(
                "artifact-derived-first", "av1_derived_first_test", "6".repeat(64),
                T0.plus(Duration.ofMinutes(45)), firstProvenance)).record().attestation();

        DerivedLicenseParent firstRef = DerivedLicenseParent.derivedLicense(first.attestationId(),
                first.artifactId(), first.artifactVersion(), first.contentSha256(), first.expiresAt(),
                first.derivedLicenseProvenance());
        DerivedLicenseProvenance childProvenance = new DerivedLicenseProvenance("7".repeat(64),
                List.of(firstRef), "audio.restore", "TEST_SECOND_DERIVATION", "test-engine", "1.0", "{}",
                "sha256:" + parametersSha, parametersSha, attributed.requiredAttribution(), Set.of("audio.restore"));
        var child = registrar.registerDerivedLicense(workload, new DerivedLicenseRegistration(
                "artifact-derived-child", "av1_derived_child_test", "7".repeat(64),
                T0.plus(Duration.ofMinutes(30)), childProvenance)).record().attestation();
        DerivedLicenseProvenance siblingProvenance = new DerivedLicenseProvenance("8".repeat(64),
                List.of(firstRef), "audio.restore", "TEST_SECOND_DERIVATION", "test-engine", "1.0", "{}",
                "sha256:" + parametersSha, parametersSha, attributed.requiredAttribution(), Set.of("audio.restore"));
        var sibling = registrar.registerDerivedLicense(workload, new DerivedLicenseRegistration(
                "artifact-derived-sibling", "av1_derived_sibling_test", "8".repeat(64),
                T0.plus(Duration.ofMinutes(30)), siblingProvenance)).record().attestation();

        ResolutionRequest childRequest = new ResolutionRequest(TENANT, child.artifactId(), child.artifactVersion(),
                child.contentSha256(), Scope.PROCESSING, "audio.restore");
        ResolutionRequest siblingRequest = new ResolutionRequest(TENANT, sibling.artifactId(),
                sibling.artifactVersion(), sibling.contentSha256(), Scope.PROCESSING, "audio.restore");
        assertThat(registrar.resolve(childRequest).verdict()).isEqualTo(Verdict.ADMITTED);
        assertThat(registrar.resolve(siblingRequest).verdict()).isEqualTo(Verdict.ADMITTED);
        assertThat(child.derivedLicenseProvenance().requiredAttribution()).isEqualTo(attributed.requiredAttribution());
        assertThat(registrar.verifiedLicenseProvenance(childRequest,
                registrar.resolve(childRequest))).containsExactly(attributed);

        registrar.revoke(workload, child.attestationId(), "TEST: derived child grant withdrawn");
        assertThat(registrar.resolve(childRequest).verdict()).isEqualTo(Verdict.REVOKED);
        registrar.revoke(workload, first.attestationId(), "TEST: intermediate derived grant withdrawn");
        assertThat(registrar.resolve(siblingRequest).verdict()).isEqualTo(Verdict.REVOKED);
    }

    @Test
    void derivedLineageStopsAtTheConfiguredDepthBound() {
        String issuer = "https://issuer.example.test/realm";
        String subject = "media-license-source-registrar";
        AuthenticatedPrincipal workload = new AuthenticatedPrincipal(TENANT,
                MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject), T0, AssuranceSource.OIDC_VERIFIED);
        MediaRightsConsentAuthority registrar = MediaRightsConsentAuthority
                .withDerivedLicenseRegistrar(store, clock, issuer, subject);
        var parentAttestation = registrar.registerVerifiedLicense(workload, licenseRegistration())
                .record().attestation();
        String parametersSha = "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a";
        for (int level = 1; level <= 8; level++) {
            String digest = String.format("%064x", level + 10);
            DerivedLicenseParent parent = parentAttestation.origin() == AttestationOrigin.DERIVED_LICENSE
                    ? DerivedLicenseParent.derivedLicense(parentAttestation.attestationId(),
                            parentAttestation.artifactId(), parentAttestation.artifactVersion(),
                            parentAttestation.contentSha256(), parentAttestation.expiresAt(),
                            parentAttestation.derivedLicenseProvenance())
                    : new DerivedLicenseParent(parentAttestation.attestationId(), parentAttestation.artifactId(),
                            parentAttestation.artifactVersion(), parentAttestation.contentSha256(),
                            parentAttestation.expiresAt(), parentAttestation.verifiedLicenseProvenance());
            var provenance = new DerivedLicenseProvenance(digest, List.of(parent), "audio.restore",
                    "TEST_DEPTH_" + level, "test-engine", "1.0", "{}", "sha256:" + parametersSha,
                    parametersSha, "", Set.of("audio.restore"));
            parentAttestation = registrar.registerDerivedLicense(workload, new DerivedLicenseRegistration(
                    "artifact-derived-depth-" + level, "av1_derived_depth_" + level, digest,
                    T0.plus(Duration.ofMinutes(55 - level)), provenance)).record().attestation();
        }
        ResolutionRequest depthEightRequest = new ResolutionRequest(TENANT, parentAttestation.artifactId(),
                parentAttestation.artifactVersion(), parentAttestation.contentSha256(), Scope.PROCESSING,
                "audio.restore");
        assertThat(registrar.resolve(depthEightRequest).verdict()).isEqualTo(Verdict.ADMITTED);
        String rejectedDigest = "9".repeat(64);
        DerivedLicenseParent tooDeepParent = DerivedLicenseParent.derivedLicense(parentAttestation.attestationId(),
                parentAttestation.artifactId(), parentAttestation.artifactVersion(), parentAttestation.contentSha256(),
                parentAttestation.expiresAt(), parentAttestation.derivedLicenseProvenance());
        var tooDeepProvenance = new DerivedLicenseProvenance(rejectedDigest, List.of(tooDeepParent),
                "audio.restore", "TEST_DEPTH_9", "test-engine", "1.0", "{}", "sha256:" + parametersSha,
                parametersSha, "", Set.of("audio.restore"));
        assertThatThrownBy(() -> registrar.registerDerivedLicense(workload, new DerivedLicenseRegistration(
                "artifact-derived-depth-9", "av1_derived_depth_9", rejectedDigest,
                T0.plus(Duration.ofMinutes(40)), tooDeepProvenance)))
                .satisfies(e -> assertCode(e, Code.INVALID));
    }

    @Test
    void derivedLicenseRejectsAStaleParentAndPurposeExpansion() {
        String issuer = "https://issuer.example.test/realm";
        String subject = "media-license-source-registrar";
        String principalId = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject);
        AuthenticatedPrincipal workload = new AuthenticatedPrincipal(TENANT, principalId,
                T0, AssuranceSource.OIDC_VERIFIED);
        var source = authority.registerVerifiedLicense(workload, licenseRegistration()).record().attestation();
        MediaRightsConsentAuthority configuredRegistrar = MediaRightsConsentAuthority
                .withDerivedLicenseRegistrar(store, clock, issuer, subject);
        DerivedLicenseParent staleParent = new DerivedLicenseParent(source.attestationId(), source.artifactId(),
                OTHER_VERSION, source.contentSha256(), source.expiresAt(), source.verifiedLicenseProvenance());
        String params = "{}";
        String paramsSha = "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a";
        DerivedLicenseProvenance staleProvenance = new DerivedLicenseProvenance("7".repeat(64),
                java.util.List.of(staleParent), "audio.restore", "TEST", "test-engine", "1.0", params,
                "sha256:" + paramsSha, paramsSha, "", Set.of("audio.restore"));
        DerivedLicenseRegistration stale = new DerivedLicenseRegistration("artifact-derived-stale",
                "av1_derived_stale_test", "7".repeat(64), T0.plus(Duration.ofMinutes(20)), staleProvenance);
        assertThatThrownBy(() -> configuredRegistrar.registerDerivedLicense(workload, stale))
                .satisfies(e -> assertCode(e, Code.REGISTRATION_CONFLICT));

        assertThatThrownBy(() -> new DerivedLicenseProvenance("8".repeat(64),
                java.util.List.of(new DerivedLicenseParent(source.attestationId(), source.artifactId(),
                        source.artifactVersion(), source.contentSha256(), source.expiresAt(),
                        source.verifiedLicenseProvenance())),
                "audio.master", "TEST", "test-engine", "1.0", params,
                "sha256:" + paramsSha, paramsSha, "", Set.of("audio.restore", "audio.master")))
                .isInstanceOf(IllegalArgumentException.class);

        VerifiedLicenseProvenance base = licenseRegistration().provenance();
        VerifiedLicenseProvenance broader = new VerifiedLicenseProvenance(base.catalogEntryId(),
                base.catalogVersion(), base.artifactOwnerPrincipalId(), base.workspaceId(), base.sourceOwner(),
                base.publisher(), base.licenseId(), base.licenseVersion(), base.sourceUrl(),
                base.upstreamAssetSha256(), base.upstreamFileSha256s(), base.upstreamArchiveSha256(),
                base.preparedArtifactSha256(), base.verificationEvidenceRef(), base.verificationEvidenceSha256(),
                base.requiredAttribution(), Set.of("audio.restore", "audio.master"));
        var broaderSource = configuredRegistrar.registerVerifiedLicense(workload, new VerifiedLicenseRegistration(
                "artifact-derived-wide-license", "av1_derived_wide_license", DIGEST,
                T0.plus(Duration.ofHours(1)), broader)).record().attestation();
        DerivedLicenseParent broaderParent = new DerivedLicenseParent(broaderSource.attestationId(),
                broaderSource.artifactId(), broaderSource.artifactVersion(), broaderSource.contentSha256(),
                broaderSource.expiresAt(), broaderSource.verifiedLicenseProvenance());
        DerivedLicenseProvenance safelyNarrowed = new DerivedLicenseProvenance("5".repeat(64),
                List.of(broaderParent), "audio.restore", "TEST_NARROWED", "test-engine", "1.0", params,
                "sha256:" + paramsSha, paramsSha, "", Set.of("audio.restore"));
        var narrowedOutput = configuredRegistrar.registerDerivedLicense(workload,
                new DerivedLicenseRegistration("artifact-derived-narrowed", "av1_derived_narrowed_test",
                        "5".repeat(64), T0.plus(Duration.ofMinutes(30)), safelyNarrowed)).record().attestation();
        assertThat(narrowedOutput.derivedLicenseProvenance().allowedProcessingPurposes())
                .containsExactly("audio.restore");
        assertThat(configuredRegistrar.resolve(new ResolutionRequest(TENANT, narrowedOutput.artifactId(),
                narrowedOutput.artifactVersion(), narrowedOutput.contentSha256(), Scope.PROCESSING,
                "audio.restore")).verdict()).isEqualTo(Verdict.ADMITTED);
        assertThat(configuredRegistrar.resolve(new ResolutionRequest(TENANT, narrowedOutput.artifactId(),
                narrowedOutput.artifactVersion(), narrowedOutput.contentSha256(), Scope.PROCESSING,
                "audio.master")).reasons()).containsExactly(Reason.LICENSE_PURPOSE_NOT_ALLOWED);
    }

    @Test
    void deadlineBoundResolutionUsesTheDeadlineForDerivedParentLookups() {
        String issuer = "https://issuer.example.test/realm";
        String subject = "media-license-source-registrar";
        String principalId = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject);
        AuthenticatedPrincipal workload = new AuthenticatedPrincipal(TENANT, principalId,
                T0, AssuranceSource.OIDC_VERIFIED);
        var source = authority.registerVerifiedLicense(workload, licenseRegistration()).record().attestation();
        String outputDigest = "6".repeat(64);
        String outputVersion = "av1_derived_deadline_test";
        String parametersSha = "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a";
        DerivedLicenseParent parent = new DerivedLicenseParent(source.attestationId(), source.artifactId(),
                source.artifactVersion(), source.contentSha256(), source.expiresAt(),
                source.verifiedLicenseProvenance());
        DerivedLicenseProvenance provenance = new DerivedLicenseProvenance(outputDigest, List.of(parent),
                "audio.restore", "TEST_AUDIO_RESTORE", "test-engine", "1.0", "{}",
                "sha256:" + parametersSha, parametersSha, "", Set.of("audio.restore"));
        DerivedLicenseRegistration registration = new DerivedLicenseRegistration("artifact-derived-deadline",
                outputVersion, outputDigest, T0.plus(Duration.ofMinutes(30)), provenance);
        MediaRightsConsentAuthority configuredRegistrar = MediaRightsConsentAuthority
                .withDerivedLicenseRegistrar(store, clock, issuer, subject);
        configuredRegistrar.registerDerivedLicense(workload, registration);

        AtomicBoolean parentLookupStarted = new AtomicBoolean();
        AttestationStore deadlineObservingStore = new AttestationStore() {
            @Override public String storeId() { return "deadline-observing-test-store"; }
            @Override public boolean ready() { return store.ready(); }
            @Override public void append(com.ghatana.media.runtime.MediaRightsConsentContracts.Attestation value) {
                store.append(value);
            }
            @Override public Optional<AttestationRecord> find(String tenantId, String attestationId) {
                throw new AssertionError("bounded derived resolution used an unbounded parent lookup");
            }
            @Override public Optional<AttestationRecord> find(String tenantId, String attestationId,
                                                               MediaOperationDeadline deadline) {
                parentLookupStarted.set(true);
                deadline.requireRemainingNanos();
                return store.find(tenantId, attestationId);
            }
            @Override public List<AttestationRecord> listForArtifact(String tenantId, String artifactId) {
                return store.listForArtifact(tenantId, artifactId);
            }
            @Override public List<AttestationRecord> listForArtifact(String tenantId, String artifactId,
                                                                     MediaOperationDeadline deadline) {
                deadline.requireRemainingNanos();
                return store.listForArtifact(tenantId, artifactId);
            }
            @Override public ConfirmResult confirm(String tenantId, String attestationId, Confirmation confirmation) {
                return store.confirm(tenantId, attestationId, confirmation);
            }
            @Override public RevokeResult revoke(String tenantId, String attestationId, Revocation revocation) {
                return store.revoke(tenantId, attestationId, revocation);
            }
        };
        MediaRightsConsentAuthority boundedResolver = new MediaRightsConsentAuthority(deadlineObservingStore, clock);
        MediaOperationDeadline expiresWhenParentLookupStarts = () -> parentLookupStarted.get() ? 0L : 1L;
        ResolutionRequest outputRequest = new ResolutionRequest(TENANT, "artifact-derived-deadline", outputVersion,
                outputDigest, Scope.PROCESSING, "audio.restore");

        assertThatThrownBy(() -> boundedResolver.resolve(outputRequest, expiresWhenParentLookupStarts))
                .isInstanceOf(MediaOperationDeadline.DeadlineExceededException.class);
        assertThat(parentLookupStarted).isTrue();
    }

    private static VerifiedLicenseRegistration licenseRegistration() {
        VerifiedLicenseProvenance provenance = new VerifiedLicenseProvenance("kenney-fixture", "2026-12-12",
                "artifact-owner", "workspace-fixture", "Fixture Source Owner", "Fixture Publisher",
                "CC0-1.0", "1.0", "https://example.test/source.zip", "c".repeat(64), Set.of("d".repeat(64)),
                "e".repeat(64), DIGEST, "evidence:fixture/license", "f".repeat(64),
                "Attribution not required", Set.of("audio.restore"));
        return new VerifiedLicenseRegistration(ARTIFACT, VERSION, DIGEST, T0.plus(Duration.ofHours(1)), provenance);
    }

    @Test
    void verifiedLicenseProvenanceBoundsExactUpstreamFileDigestsAt128() {
        Set<String> maximum = java.util.stream.IntStream.range(0, 128)
                .mapToObj(index -> String.format("%064x", index)).collect(java.util.stream.Collectors.toSet());
        VerifiedLicenseProvenance accepted = licenseProvenanceWithDigests(maximum);
        assertThat(accepted.upstreamFileSha256s()).containsExactlyInAnyOrderElementsOf(maximum);

        Set<String> overLimit = new java.util.HashSet<>(maximum);
        overLimit.add("f".repeat(64));
        assertThat(overLimit).hasSize(129);
        assertThatThrownBy(() -> licenseProvenanceWithDigests(overLimit))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("upstreamFileSha256s must contain 1 to 128 exact digests");
    }

    private static VerifiedLicenseProvenance licenseProvenanceWithDigests(Set<String> digests) {
        VerifiedLicenseProvenance base = licenseRegistration().provenance();
        return new VerifiedLicenseProvenance(base.catalogEntryId(), base.catalogVersion(),
                base.artifactOwnerPrincipalId(), base.workspaceId(), base.sourceOwner(), base.publisher(),
                base.licenseId(), base.licenseVersion(), base.sourceUrl(), base.upstreamAssetSha256(), digests,
                base.upstreamArchiveSha256(), base.preparedArtifactSha256(), base.verificationEvidenceRef(),
                base.verificationEvidenceSha256(), base.requiredAttribution(), base.allowedProcessingPurposes());
    }

    @Test
    void externalDeliveryIsDeniedUntilADifferentPrincipalConfirms() {
        AttestationRecord attested = authority.attest(who(UPLOADER),
                request(StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING, Scope.EXTERNAL_DELIVERY), null, null));
        String id = attested.attestation().attestationId();
        assertThat(attested.statusAt(T0)).isEqualTo(Status.PENDING_CONFIRMATION);
        Resolution before = authority.resolve(ask(Scope.EXTERNAL_DELIVERY));
        assertThat(before.verdict()).isEqualTo(Verdict.DENIED);
        assertThat(before.reasons()).containsExactly(Reason.NOT_CONFIRMED);

        assertThatThrownBy(() -> authority.confirm(who(UPLOADER), id, "self"))
                .satisfies(e -> assertCode(e, Code.SELF_CONFIRMATION_REFUSED));
        assertThat(authority.resolve(ask(Scope.EXTERNAL_DELIVERY)).verdict()).isEqualTo(Verdict.DENIED);

        AttestationRecord confirmed = authority.confirm(who(REVIEWER), id, "TEST reviewer checked the statement");
        assertThat(confirmed.confirmation().confirmingPrincipalId()).isEqualTo(REVIEWER);
        assertThat(confirmed.statusAt(T0)).isEqualTo(Status.CONFIRMED);
        assertThat(authority.resolve(ask(Scope.EXTERNAL_DELIVERY)).verdict()).isEqualTo(Verdict.ADMITTED);

        assertThatThrownBy(() -> authority.confirm(who("test-principal-third"), id, null))
                .satisfies(e -> assertCode(e, Code.ALREADY_CONFIRMED));
    }

    @Test
    void voiceOrLikenessNeedsAConfirmedPersonConsentStatementNotOwnership() {
        AttestationRecord rights = authority.attest(who(UPLOADER),
                request(StatementKind.MEDIA_RIGHTS, Set.of(Scope.VOICE_OR_LIKENESS_USE), null, null));
        authority.confirm(who(REVIEWER), rights.attestation().attestationId(), null);
        assertThat(authority.resolve(ask(Scope.VOICE_OR_LIKENESS_USE)).verdict()).isEqualTo(Verdict.DENIED);
        assertThat(authority.resolve(ask(Scope.VOICE_OR_LIKENESS_USE)).reasons()).containsExactly(Reason.SCOPE_NOT_COVERED);

        AttestationRecord person = authority.attest(who(UPLOADER),
                request(StatementKind.IDENTIFIABLE_PERSON_CONSENT, Set.of(Scope.VOICE_OR_LIKENESS_USE), null, null));
        assertThat(authority.resolve(ask(Scope.VOICE_OR_LIKENESS_USE)).verdict()).isEqualTo(Verdict.DENIED);
        authority.confirm(who(REVIEWER), person.attestation().attestationId(), null);
        assertThat(authority.resolve(ask(Scope.VOICE_OR_LIKENESS_USE)).verdict()).isEqualTo(Verdict.ADMITTED);
    }

    @Test
    void requestedConfirmerRestrictsWhoMayConfirm() {
        AttestationRecord attested = authority.attest(who(UPLOADER),
                request(StatementKind.MEDIA_RIGHTS, Set.of(Scope.EXTERNAL_DELIVERY), null, REVIEWER));
        String id = attested.attestation().attestationId();
        assertThatThrownBy(() -> authority.confirm(who("test-principal-other"), id, null))
                .satisfies(e -> assertCode(e, Code.NOT_DESIGNATED_CONFIRMER));
        authority.confirm(who(REVIEWER), id, null);
        assertThat(authority.resolve(ask(Scope.EXTERNAL_DELIVERY)).admitted()).isTrue();
        assertThatThrownBy(() -> authority.attest(who(UPLOADER),
                request(StatementKind.MEDIA_RIGHTS, Set.of(Scope.EXTERNAL_DELIVERY), null, UPLOADER)))
                .satisfies(e -> assertCode(e, Code.INVALID));
    }

    @Test
    void revocationEndsAdmissionAndOnlyAPartyMayRevoke() {
        AttestationRecord attested = authority.attest(who(UPLOADER),
                request(StatementKind.MEDIA_RIGHTS, Set.of(Scope.EXTERNAL_DELIVERY), null, null));
        String id = attested.attestation().attestationId();
        authority.confirm(who(REVIEWER), id, null);
        assertThatThrownBy(() -> authority.revoke(who("test-principal-stranger"), id, "no"))
                .satisfies(e -> assertCode(e, Code.NOT_PERMITTED_TO_REVOKE));
        assertThatThrownBy(() -> authority.revoke(who(UPLOADER), id, " ")).satisfies(e -> assertCode(e, Code.INVALID));
        AttestationRecord revoked = authority.revoke(who(REVIEWER), id, "TEST: confirmer withdrew");
        assertThat(revoked.revocation().revokedByPrincipalId()).isEqualTo(REVIEWER);
        assertThat(revoked.revocation().reason()).isEqualTo("TEST: confirmer withdrew");
        assertThat(authority.resolve(ask(Scope.EXTERNAL_DELIVERY)).verdict()).isEqualTo(Verdict.REVOKED);
        assertThatThrownBy(() -> authority.revoke(who(UPLOADER), id, "again"))
                .satisfies(e -> assertCode(e, Code.ALREADY_REVOKED));
        assertThatThrownBy(() -> authority.confirm(who("test-principal-third"), id, null))
                .satisfies(e -> assertCode(e, Code.REVOKED));
    }

    @Test
    void expiryMakesAnAttestationStale() {
        authority.attest(who(UPLOADER), request(StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING),
                T0.plus(Duration.ofHours(1)), null));
        assertThat(authority.resolve(ask(Scope.PROCESSING)).admitted()).isTrue();
        clock.set(T0.plus(Duration.ofHours(2)));
        Resolution expired = authority.resolve(ask(Scope.PROCESSING));
        assertThat(expired.verdict()).isEqualTo(Verdict.STALE);
        assertThat(expired.reasons()).containsExactly(Reason.EXPIRED);
        assertThatThrownBy(() -> authority.attest(who(UPLOADER), request(StatementKind.MEDIA_RIGHTS,
                Set.of(Scope.PROCESSING), T0, null))).satisfies(e -> assertCode(e, Code.INVALID));
    }

    @Test
    void attestationForVersionAAndDigestDDoesNotAuthorizeVersionBWithTheSameDigest() {
        authority.attest(who(UPLOADER), request(StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING), null, null));
        assertThat(authority.resolve(ask(Scope.PROCESSING)).verdict()).isEqualTo(Verdict.ADMITTED);
        Resolution newer = authority.resolve(new ResolutionRequest(TENANT, ARTIFACT, OTHER_VERSION,
                DIGEST, Scope.PROCESSING));
        assertThat(newer.verdict()).isEqualTo(Verdict.STALE);
        assertThat(newer.reasons()).containsExactly(Reason.OTHER_VERSION_ONLY);
        Resolution mismatch = authority.resolve(new ResolutionRequest(TENANT, ARTIFACT, VERSION, OTHER_DIGEST,
                Scope.PROCESSING));
        assertThat(mismatch.verdict()).isEqualTo(Verdict.MISMATCH);
        assertThat(authority.listForVersion(TENANT, ARTIFACT, OTHER_VERSION)).isEmpty();
        assertThat(authority.listForVersion(TENANT, ARTIFACT, VERSION)).hasSize(1);
        assertThatThrownBy(() -> authority.attest(who(UPLOADER), new AttestRequest(ARTIFACT, "sha256:" + DIGEST, DIGEST,
                StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING), "TEST basis", null, null, null)))
                .satisfies(e -> assertCode(e, Code.INVALID));
        assertThatThrownBy(() -> new ResolutionRequest(TENANT, ARTIFACT, "sha256:" + DIGEST, DIGEST,
                Scope.PROCESSING)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void tenantsAreIsolatedAndRecordsAreAppendOnly() {
        AttestationRecord attested = authority.attest(who(UPLOADER),
                request(StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING), null, null));
        assertThat(authority.resolve(new ResolutionRequest("tenant-other", ARTIFACT, VERSION, DIGEST, Scope.PROCESSING))
                .verdict()).isEqualTo(Verdict.DENIED);
        assertThat(authority.find("tenant-other", attested.attestation().attestationId())).isEmpty();
        assertThatThrownBy(() -> store.append(attested.attestation())).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void validationRefusesBlankBasisEmptyScopesAndOversizedText() {
        assertThatThrownBy(() -> authority.attest(who(UPLOADER), new AttestRequest(ARTIFACT, VERSION, DIGEST,
                StatementKind.MEDIA_RIGHTS, Set.of(), "TEST basis", null, null, null)))
                .satisfies(e -> assertCode(e, Code.INVALID));
        assertThatThrownBy(() -> authority.attest(who(UPLOADER), new AttestRequest(ARTIFACT, VERSION, DIGEST,
                StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING), "  ", null, null, null)))
                .satisfies(e -> assertCode(e, Code.INVALID));
        assertThatThrownBy(() -> authority.attest(who(UPLOADER), new AttestRequest(ARTIFACT, VERSION, DIGEST,
                StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING), "x".repeat(2001), null, null, null)))
                .satisfies(e -> assertCode(e, Code.INVALID));
    }

    @Test
    void sourceAuthorizationGateRequiresExactOpaqueVersionIdentityAndSeparateDigest() {
        MediaSourceAuthorizationContracts.Request request = new MediaSourceAuthorizationContracts.Request(
                TENANT, UPLOADER, ARTIFACT, new MediaRuntimeContracts.ArtifactVersion("sha256:" + DIGEST), DIGEST,
                "export", "delivery", "provider-test", "1", MediaRuntimeContracts.ProcessingBoundary.LOCAL, "local",
                MediaRuntimeContracts.ProviderDataRetention.NONE, VERSION);
        assertThat(MediaRightsConsentAuthority.defaultScopeFor(request)).isEqualTo(Scope.EXTERNAL_DELIVERY);
        MediaSourceAuthorizationContracts.Authority denyingDelegate = delegate(
                new MediaSourceAuthorizationContracts.Decision(MediaSourceAuthorizationContracts.Status.DENIED, null));
        assertThat(MediaRightsConsentAuthority.gate(denyingDelegate, authority).resolve(request, who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
        MediaSourceAuthorizationContracts.Decision allowed = new MediaSourceAuthorizationContracts.Decision(
                MediaSourceAuthorizationContracts.Status.ALLOWED, evidence(request));
        MediaSourceAuthorizationContracts.Authority gated = MediaRightsConsentAuthority.gate(delegate(allowed), authority);
        assertThat(gated.resolve(request, who(UPLOADER)).status()).isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
        AttestationRecord attested = authority.attest(who(UPLOADER),
                request(StatementKind.MEDIA_RIGHTS, Set.of(Scope.EXTERNAL_DELIVERY), null, null));
        assertThat(gated.resolve(request, who(UPLOADER)).status()).isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
        authority.confirm(who(REVIEWER), attested.attestation().attestationId(), null);
        assertThat(gated.resolve(request, who(UPLOADER)).status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
        SourceRightsDecisionRef reference = sourceDecisionRef(allowed.evidence());
        assertThat(gated.revalidatePersistedDecision(reference, who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
        assertThat(gated.revalidatePersistedDecision(reference, who("test-principal-other")).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
        SourceRightsDecisionRef mismatchedReference = new SourceRightsDecisionRef(
                reference.authorityId(), "different-decision", reference.exactSourceArtifactVersionRef(),
                reference.purpose(), reference.verifiedAt(), reference.expiresAt(), reference.revocationEpoch());
        assertThat(gated.revalidatePersistedDecision(mismatchedReference, who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
        var sameDigestDifferentVersion = new MediaSourceAuthorizationContracts.Request(
                TENANT, UPLOADER, ARTIFACT, new MediaRuntimeContracts.ArtifactVersion("sha256:" + DIGEST), DIGEST,
                "export", "delivery", "provider-test", "1", MediaRuntimeContracts.ProcessingBoundary.LOCAL,
                "local", MediaRuntimeContracts.ProviderDataRetention.NONE, OTHER_VERSION);
        assertThat(gated.resolve(sameDigestDifferentVersion, who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.STALE);
        authority.revoke(who(UPLOADER), attested.attestation().attestationId(), "TEST revoke");
        assertThat(gated.revalidate(request, allowed.evidence(), who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);
        assertThat(gated.revalidatePersistedDecision(reference, who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);
        assertThat(MediaRightsConsentAuthority.gate(delegate(allowed), RightsConsentResolver.unavailable())
                .resolve(request, who(UPLOADER)).status()).isEqualTo(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        assertThat(MediaRightsConsentAuthority.gate(delegate(allowed), RightsConsentResolver.unavailable())
                .revalidatePersistedDecision(reference, who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        assertThat(MediaRightsConsentAuthority.gate(delegateWithoutPersistedDecisionSupport(), authority)
                .revalidatePersistedDecision(reference, who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
    }

    @Test
    void sourceAuthorizationGateEnforcesVerifiedLicensePurpose() {
        AuthenticatedPrincipal workload = new AuthenticatedPrincipal(TENANT, "oidc:123456789012:license-worker",
                T0, AssuranceSource.OIDC_VERIFIED);
        authority.registerVerifiedLicense(workload, licenseRegistration());
        var wrongPurpose = new MediaSourceAuthorizationContracts.Request(
                TENANT, UPLOADER, ARTIFACT, new MediaRuntimeContracts.ArtifactVersion("sha256:" + DIGEST), DIGEST,
                "audio-master", "audio.master", "provider-test", "1", MediaRuntimeContracts.ProcessingBoundary.LOCAL,
                "local", MediaRuntimeContracts.ProviderDataRetention.NONE, VERSION);
        var allowedPurpose = new MediaSourceAuthorizationContracts.Request(
                TENANT, UPLOADER, ARTIFACT, new MediaRuntimeContracts.ArtifactVersion("sha256:" + DIGEST), DIGEST,
                "audio-restore", "audio.restore", "provider-test", "1", MediaRuntimeContracts.ProcessingBoundary.LOCAL,
                "local", MediaRuntimeContracts.ProviderDataRetention.NONE, VERSION);
        assertThat(MediaRightsConsentAuthority.gate(delegate(null), authority)
                .resolve(allowedPurpose, who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        MediaSourceAuthorizationContracts.Authority nullResolverGate = MediaRightsConsentAuthority.gate(
                delegate(new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED, evidence(allowedPurpose))),
                new RightsConsentResolver() {
                    @Override public String resolverId() { return "test-null-resolution"; }
                    @Override public boolean ready() { return true; }
                    @Override public Resolution resolve(ResolutionRequest request) { return null; }
                });
        assertThat(nullResolverGate.resolve(allowedPurpose, who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        MediaSourceAuthorizationContracts.Authority wrongPurposeGate = MediaRightsConsentAuthority.gate(
                delegate(new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED, evidence(wrongPurpose))), authority);
        assertThat(wrongPurposeGate.resolve(wrongPurpose, who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
        MediaSourceAuthorizationContracts.Authority allowedPurposeGate = MediaRightsConsentAuthority.gate(
                delegate(new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED, evidence(allowedPurpose))), authority);
        assertThat(allowedPurposeGate.resolve(allowedPurpose, who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
    }

    @Test
    void licensedSourceUseRequiresCurrentExactProcessingAttestationAndCatalogProvenance() {
        String workspace = "workspace-license-source";
        var provenance = new VerifiedLicenseProvenance("storyboard-frame", "1.0", UPLOADER, workspace,
                "Blender Foundation", "Xiph.org", "CC-BY-3.0", "3.0 Unported",
                "https://media.xiph.org/BBB/BBB-360-png/big_buck_bunny_02401.png", DIGEST,
                Set.of(DIGEST), "", DIGEST, "https://peach.blender.org/about/", "f".repeat(64),
                "Big Buck Bunny; Blender Foundation; CC BY 3.0; source frame 02401.",
                Set.of(MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE,
                        MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE,
                        MediaSourceAuthorizationContracts.RECORDING_RENDER_PURPOSE,
                        MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE,
                        MediaTranscodeSubmissionSnapshot.CAPABILITY_REF));
        AuthenticatedPrincipal registrar = new AuthenticatedPrincipal(
                TENANT, "oidc:123456789012:storyboard-license-registrar", T0, AssuranceSource.OIDC_VERIFIED);
        var registration = new VerifiedLicenseRegistration(ARTIFACT, VERSION, DIGEST,
                T0.plus(Duration.ofHours(1)), provenance);
        String licenseId = authority.registerVerifiedLicense(registrar, registration)
                .record().attestation().attestationId();
        var projectBinding = new MediaSourceAuthorizationContracts.ProjectReferenceBinding(
                workspace, workspace, "project-license-test", "head-license-test", "revision-license-test",
                "timeline-license-test", "timeline-version-license-test");
        var request = licensedProjectAttachRequest(projectBinding,
                MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE);
        var allowed = new MediaSourceAuthorizationContracts.Decision(
                MediaSourceAuthorizationContracts.Status.ALLOWED, licensedEvidence(request, licenseId));

        MediaSourceAuthorizationContracts.Authority gate = MediaRightsConsentAuthority.gate(
                delegate(allowed), authority);
        assertThat(gate.resolve(request, who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);

        var diRequest = new MediaSourceAuthorizationContracts.Request(TENANT, UPLOADER, ARTIFACT,
                new MediaRuntimeContracts.ArtifactVersion("sha256:" + DIGEST), DIGEST,
                MediaSourceAuthorizationContracts.GROUNDED_ANSWER_OPERATION,
                MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE,
                "ghatana.paddleocr", "0.1.0", MediaRuntimeContracts.ProcessingBoundary.EXTERNAL,
                "local", MediaRuntimeContracts.ProviderDataRetention.NONE, VERSION);
        var diEvidence = licensedEvidence(diRequest, licenseId);
        var diGate = MediaRightsConsentAuthority.gate(delegate(
                new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED, diEvidence)), authority);
        assertThat(diGate.resolve(diRequest, who(UPLOADER)).status())
                .as("current exact-version license purpose can admit its DI destination through source policy")
                .isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);

        for (String provider : List.of("ffmpeg/filter_complex+libx264+aac", "other-provider")) {
            var render = new MediaSourceAuthorizationContracts.Request(TENANT, UPLOADER, ARTIFACT,
                    new MediaRuntimeContracts.ArtifactVersion("sha256:" + DIGEST), DIGEST,
                    MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION,
                    MediaSourceAuthorizationContracts.RECORDING_RENDER_PURPOSE, provider,
                    "ffmpeg version 8.1.4", MediaRuntimeContracts.ProcessingBoundary.LOCAL,
                    "local", MediaRuntimeContracts.ProviderDataRetention.NONE, VERSION);
            var renderGate = MediaRightsConsentAuthority.gate(delegate(new MediaSourceAuthorizationContracts.Decision(
                    MediaSourceAuthorizationContracts.Status.ALLOWED, licensedEvidence(render, licenseId))), authority);
            assertThat(renderGate.resolve(render, who(UPLOADER)).status())
                    .as("licensed recording render requires the canonical local FFmpeg provider")
                    .isEqualTo(provider.equals("ffmpeg/filter_complex+libx264+aac")
                            ? MediaSourceAuthorizationContracts.Status.ALLOWED : MediaSourceAuthorizationContracts.Status.DENIED);
        }

        for (String provider : List.of("local-ffmpeg-transcode", "other-provider")) {
            var transcode = new MediaSourceAuthorizationContracts.Request(TENANT, UPLOADER, ARTIFACT,
                    new MediaRuntimeContracts.ArtifactVersion("sha256:" + DIGEST), DIGEST,
                    MediaRuntimeContracts.JobType.TRANSCODE.name(), MediaTranscodeSubmissionSnapshot.CAPABILITY_REF,
                    provider, "local-ffmpeg-transcode-v1", MediaRuntimeContracts.ProcessingBoundary.LOCAL,
                    "local", MediaRuntimeContracts.ProviderDataRetention.TRANSIENT, VERSION);
            var transcodeGate = MediaRightsConsentAuthority.gate(delegate(new MediaSourceAuthorizationContracts.Decision(
                    MediaSourceAuthorizationContracts.Status.ALLOWED, licensedEvidence(transcode, licenseId))), authority);
            assertThat(transcodeGate.resolve(transcode, who(UPLOADER)).status())
                    .as("licensed transcode requires the exact local provider")
                    .isEqualTo(provider.equals("local-ffmpeg-transcode")
                            ? MediaSourceAuthorizationContracts.Status.ALLOWED : MediaSourceAuthorizationContracts.Status.DENIED);
        }

        var wrongDestination = new MediaSourceAuthorizationContracts.Request(TENANT, UPLOADER, ARTIFACT,
                new MediaRuntimeContracts.ArtifactVersion("sha256:" + DIGEST), DIGEST,
                MediaSourceAuthorizationContracts.GROUNDED_ANSWER_OPERATION,
                MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE,
                "unapproved.ocr", "9.9.9", MediaRuntimeContracts.ProcessingBoundary.EXTERNAL,
                "local", MediaRuntimeContracts.ProviderDataRetention.NONE, VERSION);
        assertThat(diGate.resolve(wrongDestination, who(UPLOADER)).status())
                .as("the current policy evidence is bound to the exact DI provider and version")
                .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);

        var wrongWorkspace = new MediaSourceAuthorizationContracts.Request(TENANT, UPLOADER, ARTIFACT,
                new MediaRuntimeContracts.ArtifactVersion("sha256:" + DIGEST), DIGEST,
                MediaSourceAuthorizationContracts.GROUNDED_ANSWER_OPERATION,
                MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE,
                "ghatana.paddleocr", "0.1.0", MediaRuntimeContracts.ProcessingBoundary.EXTERNAL,
                "local", MediaRuntimeContracts.ProviderDataRetention.NONE, VERSION,
                MediaSourceAuthorizationContracts.UseMode.WORKSPACE_BOUND_PROCESSING, null,
                new MediaSourceAuthorizationContracts.WorkspaceProcessingBinding(
                        "other-source-workspace", workspace, "project-license-test", "head-license-test",
                        "revision-license-test", "timeline-license-test", "timeline-version-license-test"));
        assertThat(MediaRightsConsentAuthority.gate(delegate(
                new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED,
                        licensedEvidence(wrongWorkspace, licenseId))), authority)
                .resolve(wrongWorkspace, who(UPLOADER)).status())
                .as("a license cannot be reused from another source workspace")
                .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);

        var restrictedPurpose = new MediaSourceAuthorizationContracts.Request(TENANT, UPLOADER, ARTIFACT,
                new MediaRuntimeContracts.ArtifactVersion("sha256:" + DIGEST), DIGEST,
                MediaSourceAuthorizationContracts.GROUNDED_ANSWER_OPERATION,
                "restricted.training", "ghatana.paddleocr", "0.1.0",
                MediaRuntimeContracts.ProcessingBoundary.EXTERNAL, "local",
                MediaRuntimeContracts.ProviderDataRetention.NONE, VERSION);
        assertThat(MediaRightsConsentAuthority.gate(delegate(
                new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED,
                        licensedEvidence(restrictedPurpose, licenseId))),
                authority).resolve(restrictedPurpose, who(UPLOADER)).status())
                .as("a license grant cannot be widened to an undeclared processing purpose")
                .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);

        var wrongVersion = new MediaSourceAuthorizationContracts.Request(TENANT, UPLOADER, ARTIFACT,
                new MediaRuntimeContracts.ArtifactVersion("sha256:" + DIGEST), DIGEST,
                MediaSourceAuthorizationContracts.GROUNDED_ANSWER_OPERATION,
                MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE,
                "ghatana.paddleocr", "0.1.0", MediaRuntimeContracts.ProcessingBoundary.EXTERNAL,
                "local", MediaRuntimeContracts.ProviderDataRetention.NONE, OTHER_VERSION);
        var wrongVersionGate = MediaRightsConsentAuthority.gate(delegate(
                new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED,
                        licensedEvidence(wrongVersion, licenseId))), authority);
        assertThat(wrongVersionGate.resolve(wrongVersion, who(UPLOADER)).status())
                .as("a different immutable version is not covered by the license attestation")
                .isNotEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);

        RightsConsentResolver withoutCurrentProvenance = new RightsConsentResolver() {
            @Override public String resolverId() { return authority.resolverId(); }
            @Override public boolean ready() { return true; }
            @Override public Resolution resolve(ResolutionRequest exactRequest) {
                return authority.resolve(exactRequest);
            }
        };
        assertThat(MediaRightsConsentAuthority.gate(delegate(allowed), withoutCurrentProvenance)
                .resolve(request, who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);

        var wrongPurpose = new MediaSourceAuthorizationContracts.Request(TENANT, UPLOADER, ARTIFACT,
                new MediaRuntimeContracts.ArtifactVersion("sha256:" + DIGEST), DIGEST,
                MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION, "storyboard.render",
                MediaSourceAuthorizationContracts.PROJECT_RENDER_PROVIDER,
                MediaSourceAuthorizationContracts.PROJECT_RENDER_PROVIDER_VERSION,
                MediaRuntimeContracts.ProcessingBoundary.LOCAL, "local",
                MediaRuntimeContracts.ProviderDataRetention.NONE, VERSION,
                MediaSourceAuthorizationContracts.UseMode.WORKSPACE_BOUND_PROCESSING, null,
                new MediaSourceAuthorizationContracts.WorkspaceProcessingBinding(
                        workspace, workspace, "project-license-test", "head-license-test", "revision-license-test",
                        "timeline-license-test", "timeline-version-license-test"));
        assertThat(MediaRightsConsentAuthority.gate(
                delegate(new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED,
                        licensedEvidence(wrongPurpose, licenseId))), authority)
                .resolve(wrongPurpose, who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);

        authority.revoke(registrar, licenseId, "TEST: exact licensed source-use revoked");
        assertThat(gate.resolve(request, who(UPLOADER)).status())
                .isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);
        assertThat(diGate.resolve(diRequest, who(UPLOADER)).status())
                .as("revocation immediately removes the licensed DI processing basis")
                .isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);
    }

    private static MediaSourceAuthorizationContracts.Request licensedProjectAttachRequest(
            MediaSourceAuthorizationContracts.ProjectReferenceBinding binding, String purpose) {
        return new MediaSourceAuthorizationContracts.Request(TENANT, UPLOADER, ARTIFACT,
                new MediaRuntimeContracts.ArtifactVersion("sha256:" + DIGEST), DIGEST,
                MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION, purpose, "", "",
                MediaRuntimeContracts.ProcessingBoundary.LOCAL, "local",
                MediaRuntimeContracts.ProviderDataRetention.NONE, VERSION,
                MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE, binding, null);
    }

    private static MediaSourceAuthorizationContracts.Evidence licensedEvidence(
            MediaSourceAuthorizationContracts.Request request, String licenseId) {
        return licensedEvidence(request, licenseId, "Blender Foundation");
    }

    private static MediaSourceAuthorizationContracts.Evidence licensedEvidence(
            MediaSourceAuthorizationContracts.Request request, String licenseId, String sourceOwner) {
        String projectPolicyDecisionId = request.useMode()
                == MediaSourceAuthorizationContracts.UseMode.PROCESSING ? "" : "project-policy-decision";
        return new MediaSourceAuthorizationContracts.Evidence(
                "test-licensed-source-authority", "licensed-source-decision", TENANT, UPLOADER,
                sourceOwner, ARTIFACT, request.sourceVersion(), DIGEST, request.operation(),
                request.purpose(), request.providerId(), request.providerVersion(),
                request.processingBoundary(), request.processingRegion(), request.providerRetention(),
                Set.of(request.operation()), Set.of(request.processingRegion()),
                Set.of(request.providerRetention()), "licensed-source-decision",
                "source-policy-decision", projectPolicyDecisionId, "test-policy-v1",
                MediaSourceAuthorizationContracts.SourceKind.LICENSED_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", "source-clock:not-applicable:verified-license", 0, T0, T0.plus(Duration.ofMinutes(5)),
                request.sourceVersionId(), request.useMode(), request.projectReferenceBinding(),
                request.workspaceProcessingBinding(), licenseId);
    }

    private static SourceRightsDecisionRef sourceDecisionRef(
            MediaSourceAuthorizationContracts.Evidence evidence) {
        return new SourceRightsDecisionRef(evidence.authorityId(), evidence.decisionId(),
                new RenderSourceArtifactVersionRef(evidence.tenantId(), evidence.artifactId(),
                        evidence.sourceVersionId()), evidence.purpose(), evidence.verifiedAt(), evidence.expiresAt(),
                evidence.revocationEpoch());
    }

    private static MediaSourceAuthorizationContracts.Evidence evidence(MediaSourceAuthorizationContracts.Request request) {
        return new MediaSourceAuthorizationContracts.Evidence("test-authority", "decision-1", TENANT, UPLOADER,
                UPLOADER, ARTIFACT, request.sourceVersion(), DIGEST, request.operation(), request.purpose(),
                request.providerId(), request.providerVersion(), request.processingBoundary(), request.processingRegion(),
                request.providerRetention(), Set.of(request.operation()), Set.of(request.processingRegion()),
                Set.of(request.providerRetention()), "rights-1", "policy-1", "policy-v1",
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "",
                "clock-ref", 0, T0, T0.plus(Duration.ofMinutes(5)), request.sourceVersionId());
    }

    private static MediaSourceAuthorizationContracts.Authority delegate(MediaSourceAuthorizationContracts.Decision decision) {
        return new MediaSourceAuthorizationContracts.Authority() {
            @Override public String authorityId() { return "test-delegate"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public MediaSourceAuthorizationContracts.Decision resolve(
                    MediaSourceAuthorizationContracts.Request r, AuthenticatedPrincipal p) { return decision; }
            @Override public MediaSourceAuthorizationContracts.Decision revalidate(
                    MediaSourceAuthorizationContracts.Request r, MediaSourceAuthorizationContracts.Evidence e,
                    AuthenticatedPrincipal p) { return decision; }
            @Override public MediaSourceAuthorizationContracts.Decision revalidatePersistedDecision(
                    SourceRightsDecisionRef reference, AuthenticatedPrincipal p) { return decision; }
        };
    }

    private static MediaSourceAuthorizationContracts.Authority delegateWithoutPersistedDecisionSupport() {
        return new MediaSourceAuthorizationContracts.Authority() {
            @Override public String authorityId() { return "legacy-test-delegate"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public MediaSourceAuthorizationContracts.Decision resolve(
                    MediaSourceAuthorizationContracts.Request r, AuthenticatedPrincipal p) {
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED, evidence(r));
            }
            @Override public MediaSourceAuthorizationContracts.Decision revalidate(
                    MediaSourceAuthorizationContracts.Request r, MediaSourceAuthorizationContracts.Evidence e,
                    AuthenticatedPrincipal p) {
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED, e);
            }
        };
    }

    private static final class MutableClock extends Clock {
        private Instant now;
        MutableClock(Instant now) { this.now = now; }
        void set(Instant value) { now = value; }
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
