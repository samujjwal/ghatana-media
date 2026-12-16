package com.ghatana.media.launcher;

import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;
import com.ghatana.media.runtime.MediaRightsConsentAuthority;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationOrigin;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationRecord;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseProvenance;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseRegistration;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.HumanConsentDisposition;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.SourceKind;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.OperationPurposePair;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.RegisterRequest;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.ServiceConfigurationError;
import java.util.Set;

/** Shared exact-version license registration used by explicit DEV tooling and automatic product ingestion. */
final class MediaVerifiedLicenseIngestion {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(MediaVerifiedLicenseIngestion.class);
    static final String REGISTRATION_PERMISSION = "media:source-rights:license-register";

    @FunctionalInterface
    private interface RegistrarIdentitySource {
        VerifiedIdentity verifiedRegistrar(String tenantId);
    }

    enum Code {
        UNAUTHORIZED_REGISTRAR, CATALOG_ENTRY_NOT_FOUND, CATALOG_SCOPE_DENIED,
        ARTIFACT_VERSION_NOT_FOUND, ARTIFACT_WORKSPACE_MISMATCH, ARTIFACT_DIGEST_MISMATCH,
        LICENSE_EXPIRED, REGISTRAR_UNAVAILABLE, SOURCE_RIGHTS_UNAVAILABLE, AMBIGUOUS_CATALOG_MATCH
    }

    static final class RegistrationException extends RuntimeException {
        private final Code code;

        RegistrationException(Code code) {
            super(code.name());
            this.code = code;
        }

        Code code() { return code; }
    }

    record Result(AttestationRecord record, boolean replayed) { }

    enum RevocationCode {
        UNAUTHORIZED_REGISTRAR, LICENSE_RECORD_NOT_FOUND, LICENSE_SCOPE_MISMATCH,
        REVOCATION_CONFLICT, REVOCATION_INVALID, RIGHTS_AUTHORITY_UNAVAILABLE
    }

    static final class RevocationException extends RuntimeException {
        private final RevocationCode code;

        RevocationException(RevocationCode code) {
            super(code.name());
            this.code = code;
        }

        RevocationCode code() { return code; }
    }

    record RevocationResult(AttestationRecord record, boolean replayed) { }


    private final MediaRuntime runtime;
    private final MediaRightsConsentAuthority authority;
    private final Clock clock;
    private final MediaDevVerifiedLicenseCatalog catalog;
    private final String registrarSubject;
    private final RegistrarIdentitySource registrarIdentitySource;

    private MediaVerifiedLicenseIngestion(
            MediaRuntime runtime, MediaRightsConsentAuthority authority, Clock clock,
            MediaDevVerifiedLicenseCatalog catalog, String registrarSubject,
            RegistrarIdentitySource registrarIdentitySource) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.authority = Objects.requireNonNull(authority, "authority");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.registrarSubject = required(registrarSubject, "registrarSubject");
        this.registrarIdentitySource = Objects.requireNonNull(registrarIdentitySource, "registrarIdentitySource");
    }

    /** Product configuration is opt-in by a mounted catalog; once selected, all dependencies are mandatory. */
    static Optional<MediaVerifiedLicenseIngestion> compose(
            Map<String, String> environment, MediaRuntime runtime,
            MediaRightsConsentAuthority authority, Clock clock) {
        String catalogPath = environment.get(MediaDevVerifiedLicenseCatalog.PRODUCT_FILE_ENV);
        if (catalogPath == null || catalogPath.isBlank()) return Optional.empty();
        if (authority == null || !authority.ready()) {
            throw new IllegalArgumentException(
                    "a product verified-license catalog requires the selected durable Media rights authority");
        }
        MediaDevVerifiedLicenseCatalog catalog = MediaDevVerifiedLicenseCatalog.loadProduct(environment);
        if (!catalog.ready()) throw new IllegalArgumentException("the product verified-license catalog is empty");
        String evidenceRoot = environment.get(MediaDevVerifiedLicenseCatalog.PRODUCT_EVIDENCE_ROOT_ENV);
        if (evidenceRoot == null || evidenceRoot.isBlank() || !evidenceRoot.equals(evidenceRoot.strip())) {
            throw new IllegalArgumentException(
                    MediaDevVerifiedLicenseCatalog.PRODUCT_EVIDENCE_ROOT_ENV + " is required for the configured catalog");
        }
        catalog.verifyProductEvidence(Path.of(evidenceRoot));
        String subject = environment.get(MediaDevVerifiedLicenseCatalog.PRODUCT_REGISTRAR_SUBJECT_ENV);
        if (subject == null || subject.isBlank() || !subject.equals(subject.strip())) {
            throw new IllegalArgumentException(
                    MediaDevVerifiedLicenseCatalog.PRODUCT_REGISTRAR_SUBJECT_ENV + " is required for the configured catalog");
        }
        MediaJobWorkloadAccessTokenSource tokenSource = MediaJobWorkloadAccessTokenSource
                .productLicenseRegistrarFromEnvironment(environment).orElse(null);
        OidcAccessTokenVerifier verifier = OidcAccessTokenVerifier.fromEnvironment(environment, clock).orElse(null);
        if (tokenSource == null || verifier == null || !tokenSource.ready()) {
            throw new IllegalArgumentException(
                    "the product verified-license catalog requires its separately authorized OIDC registrar workload");
        }
        return Optional.of(new MediaVerifiedLicenseIngestion(runtime, authority, clock, catalog, subject,
                tenantId -> verifyRegistrar(tokenSource, verifier, subject, tenantId)));
    }

    static MediaVerifiedLicenseIngestion forTest(
            MediaRuntime runtime, MediaRightsConsentAuthority authority, Clock clock,
            MediaDevVerifiedLicenseCatalog catalog, String registrarSubject, VerifiedIdentity registrar) {
        return new MediaVerifiedLicenseIngestion(runtime, authority, clock, catalog, registrarSubject, tenantId -> {
            if (registrar == null || !registrar.tenantId().equals(tenantId)) {
                throw new RegistrationException(Code.UNAUTHORIZED_REGISTRAR);
            }
            return registrar;
        });
    }

    /** Called only after the durable upload completion has returned its immutable artifact row. */
    void registerCompletedUpload(MediaArtifact completedArtifact) {
        Objects.requireNonNull(completedArtifact, "completedArtifact");
        List<MediaDevVerifiedLicenseCatalog.Entry> digestMatches = catalog
                .matchingPreparedArtifactSha256(completedArtifact.sha256());
        if (digestMatches.isEmpty()) return;

        MediaRuntime.VerifiedLicenseArtifactBinding binding = runtime.verifiedLicenseArtifact(
                completedArtifact.tenantId(), completedArtifact.artifactId(), completedArtifact.versionId())
                .orElseThrow(() -> new RegistrationException(Code.ARTIFACT_VERSION_NOT_FOUND));
        List<MediaDevVerifiedLicenseCatalog.Entry> scopedMatches = digestMatches.stream()
                .filter(entry -> entry.tenantId().isEmpty() || entry.tenantId().equals(completedArtifact.tenantId()))
                .filter(entry -> entry.workspaceId().isEmpty() || entry.workspaceId().equals(binding.workspaceId()))
                .toList();
        if (scopedMatches.isEmpty()) return;
        if (scopedMatches.size() != 1) throw new RegistrationException(Code.AMBIGUOUS_CATALOG_MATCH);
        MediaDevVerifiedLicenseCatalog.Entry entry = scopedMatches.getFirst();
        if (!entry.expiresAt().isAfter(clock.instant())) return;
        VerifiedIdentity registrar = registrarIdentitySource.verifiedRegistrar(completedArtifact.tenantId());
        registerExact(runtime, authority, clock, catalog, registrarSubject, registrar, entry,
                completedArtifact.tenantId(), completedArtifact.artifactId(), completedArtifact.versionId());
    }

    /** Revokes only this product registrar's exact catalog-backed artifact version. */
    RevocationResult revokeProductLicense(
            VerifiedIdentity revoker, String attestationId, String catalogEntryId,
            String artifactId, String artifactVersionId, String reason) {
        if (revoker == null || !revoker.idpVerified() || revoker.assurance() != AssuranceSource.OIDC_VERIFIED
                || !revoker.subject().equals(registrarSubject)) {
            throw new RevocationException(RevocationCode.UNAUTHORIZED_REGISTRAR);
        }
        try {
            if (!authority.ready()) throw new RevocationException(RevocationCode.RIGHTS_AUTHORITY_UNAVAILABLE);
        } catch (RevocationException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new RevocationException(RevocationCode.RIGHTS_AUTHORITY_UNAVAILABLE);
        }
        final MediaDevVerifiedLicenseCatalog.Entry entry = catalog.entry(catalogEntryId);
        if (entry == null) throw new RevocationException(RevocationCode.LICENSE_RECORD_NOT_FOUND);

        final AttestationRecord current;
        final MediaRuntime.VerifiedLicenseArtifactBinding binding;
        try {
            current = authority.find(revoker.tenantId(), attestationId)
                    .orElseThrow(() -> new RevocationException(RevocationCode.LICENSE_RECORD_NOT_FOUND));
            binding = runtime.verifiedLicenseArtifact(revoker.tenantId(), artifactId, artifactVersionId)
                    .orElseThrow(() -> new RevocationException(RevocationCode.LICENSE_SCOPE_MISMATCH));
        } catch (RevocationException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new RevocationException(RevocationCode.RIGHTS_AUTHORITY_UNAVAILABLE);
        }
        if (!matchesProductLicenseBinding(current, binding, entry, revoker, attestationId,
                artifactId, artifactVersionId)) {
            throw new RevocationException(RevocationCode.LICENSE_SCOPE_MISMATCH);
        }
        String registrarPrincipal = revoker.principalId();
        if (current.revocation() != null) {
            if (current.revocation().revokedByPrincipalId().equals(registrarPrincipal)
                    && current.revocation().reason().equals(reason)) {
                return new RevocationResult(current, true);
            }
            throw new RevocationException(RevocationCode.REVOCATION_CONFLICT);
        }

        try {
            authority.revoke(revoker.toAuthenticatedPrincipal(), attestationId, reason);
        } catch (MediaRightsConsentAuthority.RightsConsentException failure) {
            if (failure.code() == MediaRightsConsentAuthority.Code.ALREADY_REVOKED) {
                return readBackProductRevocation(revoker, attestationId, registrarPrincipal, reason,
                        binding, entry, artifactId, artifactVersionId, true);
            }
            if (failure.code() == MediaRightsConsentAuthority.Code.AUTHORITY_UNAVAILABLE) {
                throw new RevocationException(RevocationCode.RIGHTS_AUTHORITY_UNAVAILABLE);
            }
            if (failure.code() == MediaRightsConsentAuthority.Code.NOT_PERMITTED_TO_REVOKE) {
                throw new RevocationException(RevocationCode.UNAUTHORIZED_REGISTRAR);
            }
            if (failure.code() == MediaRightsConsentAuthority.Code.INVALID) {
                throw new RevocationException(RevocationCode.REVOCATION_INVALID);
            }
            throw new RevocationException(RevocationCode.LICENSE_RECORD_NOT_FOUND);
        } catch (RuntimeException unavailable) {
            throw new RevocationException(RevocationCode.RIGHTS_AUTHORITY_UNAVAILABLE);
        }
        return readBackProductRevocation(revoker, attestationId, registrarPrincipal, reason,
                binding, entry, artifactId, artifactVersionId, false);
    }

    private RevocationResult readBackProductRevocation(
            VerifiedIdentity revoker, String attestationId, String registrarPrincipal, String reason,
            MediaRuntime.VerifiedLicenseArtifactBinding binding, MediaDevVerifiedLicenseCatalog.Entry entry,
            String artifactId, String artifactVersionId, boolean replayed) {
        final AttestationRecord persisted;
        try {
            persisted = authority.find(revoker.tenantId(), attestationId)
                    .orElseThrow(() -> new RevocationException(RevocationCode.RIGHTS_AUTHORITY_UNAVAILABLE));
        } catch (RevocationException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new RevocationException(RevocationCode.RIGHTS_AUTHORITY_UNAVAILABLE);
        }
        if (!matchesProductLicenseBinding(persisted, binding, entry, revoker, attestationId,
                artifactId, artifactVersionId)) {
            throw new RevocationException(RevocationCode.RIGHTS_AUTHORITY_UNAVAILABLE);
        }
        if (persisted.revocation() == null) {
            throw new RevocationException(RevocationCode.RIGHTS_AUTHORITY_UNAVAILABLE);
        }
        if (!persisted.revocation().revokedByPrincipalId().equals(registrarPrincipal)
                || !persisted.revocation().reason().equals(reason)) {
            throw new RevocationException(RevocationCode.REVOCATION_CONFLICT);
        }
        return new RevocationResult(persisted, replayed);
    }

    private static boolean matchesProductLicenseBinding(
            AttestationRecord record, MediaRuntime.VerifiedLicenseArtifactBinding binding,
            MediaDevVerifiedLicenseCatalog.Entry entry, VerifiedIdentity revoker,
            String attestationId, String artifactId, String artifactVersionId) {
        var attestation = record.attestation();
        MediaArtifact artifact = binding.artifact();
        if (attestation.verifiedLicenseProvenance() == null) return false;
        return attestation.origin() == AttestationOrigin.VERIFIED_LICENSE
                && attestation.derivedLicenseProvenance() == null
                && attestation.scopes().equals(Set.of(Scope.PROCESSING))
                && attestation.attestationId().equals(attestationId)
                && attestation.tenantId().equals(revoker.tenantId())
                && attestation.artifactId().equals(artifactId)
                && attestation.artifactVersion().equals(artifactVersionId)
                && attestation.contentSha256().equals(artifact.sha256())
                && attestation.attestingPrincipalId().equals(revoker.principalId())
                && artifact.tenantId().equals(revoker.tenantId())
                && artifact.artifactId().equals(artifactId)
                && artifact.versionId().equals(artifactVersionId)
                && artifact.sha256().equals(entry.preparedArtifactSha256())
                && (entry.tenantId().isEmpty() || entry.tenantId().equals(revoker.tenantId()))
                && (entry.workspaceId().isEmpty() || entry.workspaceId().equals(binding.workspaceId()))
                && attestation.verifiedLicenseProvenance().equals(
                        entry.provenance(artifact.principalId(), binding.workspaceId()));
    }

    private static VerifiedIdentity verifyRegistrar(
            MediaJobWorkloadAccessTokenSource tokenSource, OidcAccessTokenVerifier identityVerifier,
            String registrarSubject, String tenantId) {
        final OidcAccessTokenVerifier.Result result;
        try {
            result = identityVerifier.verifyToken(tokenSource.currentToken());
        } catch (RuntimeException unavailable) {
            throw new RegistrationException(Code.REGISTRAR_UNAVAILABLE);
        }
        if (result.status() == OidcAccessTokenVerifier.Status.UNAVAILABLE) {
            throw new RegistrationException(Code.REGISTRAR_UNAVAILABLE);
        }
        if (!result.verified() || result.identity() == null
                || !MediaJobWorkloadAccessTokenSource.PRODUCT_LICENSE_REGISTRAR_CLIENT_ID
                        .equals(result.authorizedParty())
                || !result.permissions().contains(REGISTRATION_PERMISSION)) {
            throw new RegistrationException(Code.UNAUTHORIZED_REGISTRAR);
        }
        VerifiedIdentity identity = result.identity();
        if (!identity.idpVerified() || identity.assurance() != AssuranceSource.OIDC_VERIFIED
                || !identity.subject().equals(registrarSubject) || !identity.tenantId().equals(tenantId)) {
            throw new RegistrationException(Code.UNAUTHORIZED_REGISTRAR);
        }
        return identity;
    }

    /** Exact-binding implementation shared with the legacy explicit DEV registration route. */
    static Result registerExact(
            MediaRuntime runtime, MediaRightsConsentAuthority authority, Clock clock,
            MediaDevVerifiedLicenseCatalog catalog, String registrarSubject, VerifiedIdentity registrar,
            MediaDevVerifiedLicenseCatalog.Entry entry, String tenantId, String artifactId, String versionId) {
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(authority, "authority");
        Objects.requireNonNull(clock, "clock");
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(registrar, "registrar");
        Objects.requireNonNull(entry, "entry");
        if (!entry.equals(catalog.entry(entry.id()))) {
            throw new RegistrationException(Code.CATALOG_ENTRY_NOT_FOUND);
        }
        if (!registrar.idpVerified() || registrar.assurance() != AssuranceSource.OIDC_VERIFIED
                || registrarSubject == null || registrarSubject.isBlank()
                || !registrar.subject().equals(registrarSubject) || !registrar.tenantId().equals(tenantId)) {
            throw new RegistrationException(Code.UNAUTHORIZED_REGISTRAR);
        }
        Instant now = clock.instant();
        if (!entry.expiresAt().isAfter(now)) throw new RegistrationException(Code.LICENSE_EXPIRED);
        if (!entry.tenantId().isEmpty() && !entry.tenantId().equals(tenantId)) {
            throw new RegistrationException(Code.CATALOG_SCOPE_DENIED);
        }
        MediaRuntime.VerifiedLicenseArtifactBinding binding = runtime.verifiedLicenseArtifact(
                tenantId, artifactId, versionId)
                .orElseThrow(() -> new RegistrationException(Code.ARTIFACT_VERSION_NOT_FOUND));
        MediaArtifact artifact = binding.artifact();
        if (!entry.workspaceId().isEmpty() && !binding.workspaceId().equals(entry.workspaceId())) {
            throw new RegistrationException(Code.ARTIFACT_WORKSPACE_MISMATCH);
        }
        if (!artifact.sha256().equals(entry.preparedArtifactSha256())) {
            throw new RegistrationException(Code.ARTIFACT_DIGEST_MISMATCH);
        }
        Instant expiresAt = entry.expiresAt().isBefore(artifact.expiresAt())
                ? entry.expiresAt() : artifact.expiresAt();
        var registration = new VerifiedLicenseRegistration(artifact.artifactId(), artifact.versionId(),
                artifact.sha256(), expiresAt, entry.provenance(artifact.principalId(), binding.workspaceId()));
        final MediaRightsConsentAuthority.VerifiedLicenseRegistrationResult registered;
        try {
            registered = authority.registerVerifiedLicense(registrar.toAuthenticatedPrincipal(), registration);
        } catch (MediaRightsConsentAuthority.RightsConsentException refused) {
            LOG.warn("Verified license registration could not establish the license binding");
            throw new RegistrationException(Code.SOURCE_RIGHTS_UNAVAILABLE);
        }
        if (registered.record().revocation() != null) {
            throw new RegistrationException(Code.SOURCE_RIGHTS_UNAVAILABLE);
        }
        provisionLicensedSourceUse(clock, registrar, entry, artifact, binding.workspaceId(),
                registered.record(), registration.provenance());
        return new Result(registered.record(), registered.replayed());
    }

    static void provisionLicensedSourceUse(
            Clock clock, VerifiedIdentity registrar, MediaDevVerifiedLicenseCatalog.Entry entry,
            MediaArtifact artifact, String workspaceId, AttestationRecord attestation,
            VerifiedLicenseProvenance provenance) {
        // A license preserves provenance but cannot supply a performer consent decision.
        // The separate source-rights authority must bind that decision to this exact version.
        if (entry.requiresHumanConsent()) return;
        Instant sourceExpiresAt = sourceRightsExpiry(attestation.attestation().expiresAt(), clock);
        String attestationId = attestation.attestation().attestationId();
        Set<OperationPurposePair> pairs = licensedSourceUsePairs(entry.allowedProcessingPurposes());
        if (pairs.isEmpty()) return;
        Set<String> operations = pairs.stream().map(OperationPurposePair::operation)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        Set<String> purposes = pairs.stream().map(OperationPurposePair::purpose)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        String provenanceRef = "verified-license:" + attestationId;
        RegisterRequest request = new RegisterRequest(artifact.tenantId(), artifact.principalId(),
                artifact.artifactId(), artifact.versionId(), artifact.sha256(), provenance.sourceOwner(),
                SourceKind.LICENSED_NONHUMAN, HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "",
                operations, purposes, pairs, Set.of("local"), MediaSourceRightsAdministration.licensedRetentions(pairs),
                "source-clock:not-applicable:license:" + attestationId, provenanceRef, sourceExpiresAt,
                "license-source-use:" + attestationId, workspaceId, attestationId);
        List<MediaSourceRightsAdministration> authorities = List.of();
        try {
            authorities = ServiceLoader.load(MediaSourceRightsAdministration.class).stream()
                    .map(ServiceLoader.Provider::get)
                    .filter(candidate -> "postgresql-media-source-rights".equals(candidate.administrationId()))
                    .toList();
            if (authorities.size() != 1 || !authorities.getFirst().ready()) {
                authorities.forEach(MediaSourceRightsAdministration::close);
                throw new RegistrationException(Code.SOURCE_RIGHTS_UNAVAILABLE);
            }
        } catch (RegistrationException failure) {
            throw failure;
        } catch (ServiceConfigurationError | RuntimeException unavailable) {
            authorities.forEach(candidate -> {
                try { candidate.close(); } catch (RuntimeException ignored) { }
            });
            throw new RegistrationException(Code.SOURCE_RIGHTS_UNAVAILABLE);
        }
        try (MediaSourceRightsAdministration sourceRights = authorities.getFirst()) {
            var registered = sourceRights.registerLicensed(request, attestationId, provenance,
                    registrar.toAuthenticatedPrincipal());
            var record = sourceRights.record(artifact.tenantId(), artifact.artifactId(), artifact.versionId())
                    .orElseThrow(() -> new RegistrationException(Code.SOURCE_RIGHTS_UNAVAILABLE));
            if (!registered.equals(record)) {
                LOG.warn("Licensed source registration differs from its durable readback");
                throw new RegistrationException(Code.SOURCE_RIGHTS_UNAVAILABLE);
            }
            if (!record.tenantId().equals(artifact.tenantId())
                    || !record.artifactId().equals(artifact.artifactId())
                    || !record.sourceVersion().equals(artifact.versionId())
                    || !record.sourceSha256().equals(artifact.sha256())
                    || !record.principalId().equals(artifact.principalId())
                    || !record.sourceOwnerId().equals(provenance.sourceOwner())
                    || !record.sourceWorkspaceId().equals(workspaceId)
                    || !record.licenseAttestationId().equals(attestationId)
                    || !record.allowedOperationPurposePairs().equals(pairs)
                    || !record.provenanceRef().equals(provenanceRef)
                    || !record.expiresAt().equals(sourceExpiresAt)) {
                LOG.warn("Licensed source binding readback mismatch: tenant={} artifact={} version={} digest={} "
                                + "principal={} owner={} workspace={} license={} scope={} provenance={} expiry={}",
                        !record.tenantId().equals(artifact.tenantId()), !record.artifactId().equals(artifact.artifactId()),
                        !record.sourceVersion().equals(artifact.versionId()), !record.sourceSha256().equals(artifact.sha256()),
                        !record.principalId().equals(artifact.principalId()), !record.sourceOwnerId().equals(provenance.sourceOwner()),
                        !record.sourceWorkspaceId().equals(workspaceId), !record.licenseAttestationId().equals(attestationId),
                        !record.allowedOperationPurposePairs().equals(pairs), !record.provenanceRef().equals(provenanceRef),
                        !record.expiresAt().equals(sourceExpiresAt));
                throw new RegistrationException(Code.SOURCE_RIGHTS_UNAVAILABLE);
            }
        } catch (RegistrationException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            LOG.warn("Licensed source registration failed with {}", unavailable.getClass().getSimpleName());
            throw new RegistrationException(Code.SOURCE_RIGHTS_UNAVAILABLE);
        }
    }

    static Instant sourceRightsExpiry(Instant licenseExpiresAt, Clock clock) {
        Objects.requireNonNull(licenseExpiresAt, "licenseExpiresAt");
        Objects.requireNonNull(clock, "clock");
        // Source-rights storage persists epoch milliseconds; floor to that precision to avoid outliving the grant.
        Instant sourceExpiresAt = Instant.ofEpochMilli(licenseExpiresAt.toEpochMilli());
        if (!sourceExpiresAt.isAfter(clock.instant())) throw new RegistrationException(Code.LICENSE_EXPIRED);
        return sourceExpiresAt;
    }

    static Set<OperationPurposePair> licensedSourceUsePairs(Set<String> allowedProcessingPurposes) {
        return MediaSourceRightsAdministration.licensedSourceUsePairs(allowedProcessingPurposes);
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank() || !value.equals(value.strip())) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }
}
