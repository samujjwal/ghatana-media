package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRightsConsentAuthority;
import com.ghatana.media.runtime.MediaRightsConsentAuthority.AttestRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationRecord;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationOrigin;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationStore;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationStoreFactory;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.StatementKind;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseRegistration;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseRegistration;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseProvenance;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.HumanConsentDisposition;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.SourceKind;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.OperationPurposePair;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.RegisterRequest;
import com.ghatana.media.runtime.MediaOperationDeadline;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity;
import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;

import java.time.Clock;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * DEV_ONLY host composition of the rights and consent authority (owner decision, 2026-11-14): the uploader states
 * rights and consent for each source version, a second person confirms before any voice or likeness use or
 * external delivery, and every statement records who gave it, when and for which exact file, and can be revoked.
 *
 * <p>Honesty boundary: the DEV_ONLY signed identity is a development identity, not a verified human. These records
 * are not a legal determination and {@code establishesApproval} stays false. The human declaration path requires
 * the caller to own and read the exact artifact version. The separate verified-license path requires a pinned OIDC
 * workload, a matching server-side catalog entry, and an exact artifact row; it records the workload as registrar
 * and derives owner/workspace from immutable artifact metadata. Neither path trusts a request-supplied digest or
 * principal.
 */
final class MediaDevRightsRuntime implements AutoCloseable {
    static final String ENABLED = "MEDIA_RIGHTS_DEV_ENABLED";
    private static final String LICENSE_INPUT_SUBJECT_ENV = "MEDIA_DEV_LICENSE_INPUT_SUBJECT";
    static final String J18_CANONICAL_RENDER_PURPOSE = MediaSourceAuthorizationContracts.RECORDING_RENDER_PURPOSE;

    /** The attester cannot read the exact artifact version (or the version does not exist). */
    static final class ArtifactVersionUnavailableException extends RuntimeException {
        ArtifactVersionUnavailableException() { super("the exact artifact version is not available to this principal"); }
    }

    /** Statement fields from the request. The principal is not part of it. */
    record Statement(String artifactId, String artifactVersionId, StatementKind kind, Set<Scope> scopes, String basis,
                     String supportingDocumentArtifactRef, String requestedConfirmerPrincipalId, Instant expiresAt) { }

    record LicenseRegistrationRequest(String catalogEntryId, String artifactId, String artifactVersionId) { }

    record LicenseRegistrationResult(AttestationRecord record, boolean replayed) { }

    enum LicenseRegistrationCode {
        UNAUTHORIZED_REGISTRAR, CATALOG_UNAVAILABLE, CATALOG_ENTRY_NOT_FOUND, CATALOG_SCOPE_DENIED,
        ARTIFACT_VERSION_NOT_FOUND, ARTIFACT_WORKSPACE_MISMATCH, ARTIFACT_DIGEST_MISMATCH, LICENSE_EXPIRED,
        LICENSE_RECORD_NOT_FOUND, DERIVED_REGISTRAR_UNAVAILABLE, DERIVED_REGISTRATION_REJECTED,
        SOURCE_RIGHTS_UNAVAILABLE
    }

    static final class LicenseRegistrationException extends RuntimeException {
        private final LicenseRegistrationCode code;
        LicenseRegistrationException(LicenseRegistrationCode code) {
            super(code.name());
            this.code = code;
        }
        LicenseRegistrationCode code() { return code; }
    }

    /** The attestations of one exact version plus the live resolver verdict for every scope. */
    record VersionView(List<AttestationRecord> attestations, Map<Scope, Resolution> admission,
                       Map<String, Resolution> processingAdmissionByPurpose) { }

    private final MediaRuntime runtime;
    private final AttestationStore store;
    private final MediaRightsConsentAuthority authority;
    private final Clock clock;
    private final MediaDevVerifiedLicenseCatalog licenseCatalog;
    private final String registrarSubject;
    private final String licenseInputSubject;
    private final MediaJobWorkloadAccessTokenSource registrarTokenSource;
    private final OidcAccessTokenVerifier registrarIdentityVerifier;
    private final AtomicBoolean closed = new AtomicBoolean();

    MediaDevRightsRuntime(MediaRuntime runtime, AttestationStore store, Clock clock) {
        this(runtime, store, clock, MediaDevVerifiedLicenseCatalog.load(Map.of()), "");
    }

    MediaDevRightsRuntime(MediaRuntime runtime, AttestationStore store, Clock clock,
                          MediaDevVerifiedLicenseCatalog licenseCatalog, String registrarSubject) {
        this(runtime, store, clock, licenseCatalog, registrarSubject, "");
    }

    MediaDevRightsRuntime(MediaRuntime runtime, AttestationStore store, Clock clock,
                          MediaDevVerifiedLicenseCatalog licenseCatalog, String registrarSubject,
                          String licenseInputSubject) {
        this(runtime, store, clock, licenseCatalog, registrarSubject, licenseInputSubject, null, null);
    }

    MediaDevRightsRuntime(MediaRuntime runtime, AttestationStore store, Clock clock,
                          MediaDevVerifiedLicenseCatalog licenseCatalog, String registrarSubject,
                          String licenseInputSubject, MediaJobWorkloadAccessTokenSource registrarTokenSource,
                          OidcAccessTokenVerifier registrarIdentityVerifier) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.licenseCatalog = Objects.requireNonNull(licenseCatalog, "licenseCatalog");
        this.registrarSubject = registrarSubject == null ? "" : registrarSubject;
        this.licenseInputSubject = licenseInputSubject == null ? "" : licenseInputSubject;
        this.registrarTokenSource = registrarTokenSource;
        this.registrarIdentityVerifier = registrarIdentityVerifier;
        this.authority = registrarIdentityVerifier == null || this.registrarSubject.isBlank()
                ? new MediaRightsConsentAuthority(store, clock)
                : MediaRightsConsentAuthority.withDerivedLicenseRegistrar(store, clock,
                        registrarIdentityVerifier.config().issuer(), this.registrarSubject);
    }

    /** Null unless the explicit DEV_ONLY flag is set; requires a single authenticated development mode. */
    static MediaDevRightsRuntime compose(Map<String, String> environment, MediaRuntime runtime) {
        String flag = environment.getOrDefault(ENABLED, "false");
        if (!"true".equalsIgnoreCase(flag) && !"false".equalsIgnoreCase(flag)) {
            throw new IllegalArgumentException(ENABLED + " must be true or false");
        }
        if (!"true".equalsIgnoreCase(flag)) return null;
        String profile = environment.getOrDefault("MEDIA_RUNTIME_ENVIRONMENT",
                environment.getOrDefault("MEDIA_PROFILE", "")).trim().toLowerCase(Locale.ROOT);
        if (!"dev".equals(profile) || !MediaDevRuntimeAuthentication.hasSingleDevelopmentMode(environment)) {
            throw new IllegalArgumentException(
                    "DEV_ONLY rights runtime requires profile=dev and exactly one development auth mode "
                            + "(MEDIA_DEV_IDENTITY_ENABLED or MEDIA_OIDC_REQUIRED)");
        }
        MediaDevVerifiedLicenseCatalog catalog = MediaDevVerifiedLicenseCatalog.load(environment);
        String registrarSubject = environment.getOrDefault(MediaDevVerifiedLicenseCatalog.REGISTRAR_SUBJECT_ENV, "");
        String licenseInputSubject = environment.getOrDefault(LICENSE_INPUT_SUBJECT_ENV, "");
        if (catalog.ready()) {
            if (!"true".equalsIgnoreCase(environment.getOrDefault("MEDIA_OIDC_REQUIRED", "false"))) {
                throw new IllegalArgumentException("a verified-license catalog requires MEDIA_OIDC_REQUIRED=true");
            }
            if (registrarSubject.isBlank() || !registrarSubject.equals(registrarSubject.strip())) {
                throw new IllegalArgumentException(
                        MediaDevVerifiedLicenseCatalog.REGISTRAR_SUBJECT_ENV + " is required for the configured license catalog");
            }
            if (licenseInputSubject.isBlank() || !licenseInputSubject.equals(licenseInputSubject.strip())
                    || "pending-local-keycloak-service-account".equals(licenseInputSubject)
                    || registrarSubject.equals(licenseInputSubject)) {
                throw new IllegalArgumentException(
                        LICENSE_INPUT_SUBJECT_ENV + " must pin a distinct licensed-source ingester subject");
            }
        }
        List<AttestationStoreFactory> factories = ServiceLoader.load(AttestationStoreFactory.class).stream()
                .map(ServiceLoader.Provider::get)
                .filter(factory -> "postgresql-dev-rights".equals(factory.factoryId()))
                .toList();
        if (factories.size() != 1) {
            throw new IllegalStateException("exactly one PostgreSQL DEV_ONLY rights store factory is required");
        }
        Clock clock = Clock.systemUTC();
        MediaJobWorkloadAccessTokenSource registrarTokens = MediaJobWorkloadAccessTokenSource
                .licenseRegistrarFromEnvironment(environment).orElse(null);
        OidcAccessTokenVerifier registrarVerifier = OidcAccessTokenVerifier
                .fromEnvironment(environment, clock).orElse(null);
        if (catalog.ready() && (registrarTokens == null || registrarVerifier == null
                || !registrarTokens.ready())) {
            throw new IllegalArgumentException(
                    "verified-license catalog requires the configured, readable registrar workload credential and OIDC verifier");
        }
        return new MediaDevRightsRuntime(runtime, factories.get(0).createDevOnly(Map.copyOf(environment)),
                clock, catalog, registrarSubject, licenseInputSubject, registrarTokens, registrarVerifier);
    }

    /** True only for the separately pinned OIDC source-ingester workload, never for a human owner identity. */
    boolean isLicensedSourceIngester(VerifiedIdentity identity) {
        return identity != null && identity.idpVerified() && !licenseInputSubject.isBlank()
                && identity.subject().equals(licenseInputSubject);
    }

    /**
     * Registers an output through the already pinned source-license registrar workload, never the request actor.
     * The short-lived service token is verified against configured OIDC issuer/audience and exact registrar subject.
     */
    MediaRightsConsentAuthority.DerivedLicenseRegistrationResult registerDerivedLicense(
            String tenantId, DerivedLicenseRegistration registration) {
        return registerDerivedLicense(tenantId, registration, null);
    }

    MediaRightsConsentAuthority.DerivedLicenseRegistrationResult registerDerivedLicense(
            String tenantId, DerivedLicenseRegistration registration, MediaOperationDeadline deadline) {
        ensureOpen();
        if (deadline != null) deadline.requireRemainingNanos();
        if (registrarTokenSource == null || registrarIdentityVerifier == null || registrarSubject.isBlank()) {
            throw new LicenseRegistrationException(LicenseRegistrationCode.DERIVED_REGISTRAR_UNAVAILABLE);
        }
        final OidcAccessTokenVerifier.Result registrarResult;
        try {
            // The existing token exchange is capped at 5 seconds. OIDC verification has bounded
            // discovery/JWKS requests (at most three 5-second fetches) on its first uncached token.
            // Preserve that complete worst-case budget instead of starting an unbounded identity check.
            if (deadline != null && deadline.remainingNanos() <= java.time.Duration.ofSeconds(20).toNanos()) {
                throw new MediaOperationDeadline.DeadlineExceededException();
            }
            String token = registrarTokenSource.currentToken(deadline);
            registrarResult = registrarIdentityVerifier.verifyToken(token);
        } catch (MediaOperationDeadline.DeadlineExceededException expired) {
            throw expired;
        } catch (RuntimeException unavailable) {
            if (deadline != null) deadline.requireRemainingNanos();
            throw new LicenseRegistrationException(LicenseRegistrationCode.DERIVED_REGISTRAR_UNAVAILABLE);
        }
        if (deadline != null) deadline.requireRemainingNanos();
        if (registrarResult.status() == OidcAccessTokenVerifier.Status.UNAVAILABLE) {
            throw new LicenseRegistrationException(LicenseRegistrationCode.DERIVED_REGISTRAR_UNAVAILABLE);
        }
        if (registrarResult.status() != OidcAccessTokenVerifier.Status.VERIFIED
                || registrarResult.identity() == null
                || !MediaJobWorkloadAccessTokenSource.LICENSE_REGISTRAR_CLIENT_ID
                        .equals(registrarResult.authorizedParty())
                || !registrarResult.permissions().contains(MediaDevVerifiedLicenseCatalog.REGISTRATION_PERMISSION)) {
            throw new LicenseRegistrationException(LicenseRegistrationCode.UNAUTHORIZED_REGISTRAR);
        }
        VerifiedIdentity registrar = registrarResult.identity();
        if (!registrar.idpVerified() || registrar.assurance() != AssuranceSource.OIDC_VERIFIED
                || !registrar.subject().equals(registrarSubject)
                || !registrar.tenantId().equals(tenantId)) {
            throw new LicenseRegistrationException(LicenseRegistrationCode.UNAUTHORIZED_REGISTRAR);
        }
        try {
            var result = authority.registerDerivedLicense(registrar.toAuthenticatedPrincipal(), registration, deadline);
            if (deadline != null) deadline.requireRemainingNanos();
            return result;
        } catch (MediaOperationDeadline.DeadlineExceededException expired) {
            throw expired;
        } catch (MediaRightsConsentAuthority.RightsConsentException refused) {
            throw new LicenseRegistrationException(LicenseRegistrationCode.DERIVED_REGISTRATION_REJECTED);
        }
    }

    /** The injectable resolver port backed by the durable attestation records. */
    RightsConsentResolver resolver() { return authority; }

    /** The same durable rights authority used by the DEV resolver and the pinned license registrar. */
    MediaRightsConsentAuthority authority() { return authority; }

    /** The attesting principal states rights for the exact version it owns; the digest is read from the artifact. */
    AttestationRecord attest(String tenantId, String principalId, Statement statement) {
        ensureOpen();
        MediaArtifact artifact = exactArtifact(tenantId, principalId, statement.artifactId(), statement.artifactVersionId());
        String supporting = statement.supportingDocumentArtifactRef() == null ? "" : statement.supportingDocumentArtifactRef();
        if (!supporting.isEmpty()) {
            int at = supporting.indexOf('@');
            if (at < 1 || at == supporting.length() - 1) {
                throw new IllegalArgumentException("supportingDocumentArtifactRef must be <artifactId>@<versionId>");
            }
            exactArtifact(tenantId, principalId, supporting.substring(0, at), supporting.substring(at + 1));
        }
        return authority.attest(new AuthenticatedPrincipal(tenantId, principalId, Instant.now()), new AttestRequest(
                artifact.artifactId(), artifact.versionId(), artifact.sha256(), statement.kind(),
                statement.scopes(), statement.basis(), supporting, statement.requestedConfirmerPrincipalId(),
                statement.expiresAt()));
    }

    LicenseRegistrationResult registerLicense(VerifiedIdentity registrar, LicenseRegistrationRequest request) {
        ensureOpen();
        Objects.requireNonNull(registrar, "registrar");
        Objects.requireNonNull(request, "request");
        if (!registrar.idpVerified() || registrar.assurance() != AssuranceSource.OIDC_VERIFIED
                || registrarSubject.isBlank() || !registrar.subject().equals(registrarSubject)) {
            throw new LicenseRegistrationException(LicenseRegistrationCode.UNAUTHORIZED_REGISTRAR);
        }
        if (!licenseCatalog.ready()) throw new LicenseRegistrationException(LicenseRegistrationCode.CATALOG_UNAVAILABLE);
        MediaDevVerifiedLicenseCatalog.Entry entry = licenseCatalog.entry(request.catalogEntryId());
        if (entry == null) throw new LicenseRegistrationException(LicenseRegistrationCode.CATALOG_ENTRY_NOT_FOUND);
        if (!entry.tenantId().isEmpty() && !entry.tenantId().equals(registrar.tenantId())) {
            throw new LicenseRegistrationException(LicenseRegistrationCode.CATALOG_SCOPE_DENIED);
        }
        Instant now = clock.instant();
        if (!entry.expiresAt().isAfter(now)) throw new LicenseRegistrationException(LicenseRegistrationCode.LICENSE_EXPIRED);
        MediaRuntime.VerifiedLicenseArtifactBinding binding = runtime.verifiedLicenseArtifact(
                registrar.tenantId(), request.artifactId(), request.artifactVersionId())
                .orElseThrow(() -> new LicenseRegistrationException(
                        LicenseRegistrationCode.ARTIFACT_VERSION_NOT_FOUND));
        var artifact = binding.artifact();
        if (!entry.workspaceId().isEmpty() && !binding.workspaceId().equals(entry.workspaceId())) {
            throw new LicenseRegistrationException(LicenseRegistrationCode.ARTIFACT_WORKSPACE_MISMATCH);
        }
        if (!artifact.sha256().equals(entry.preparedArtifactSha256())) {
            throw new LicenseRegistrationException(LicenseRegistrationCode.ARTIFACT_DIGEST_MISMATCH);
        }
        Instant expiresAt = entry.expiresAt().isBefore(artifact.expiresAt())
                ? entry.expiresAt() : artifact.expiresAt();
        VerifiedLicenseRegistration registration = new VerifiedLicenseRegistration(
                artifact.artifactId(), artifact.versionId(), artifact.sha256(), expiresAt,
                entry.provenance(artifact.principalId(), binding.workspaceId()));
        var result = authority.registerVerifiedLicense(registrar.toAuthenticatedPrincipal(), registration);
        provisionLicensedProjectSourceUse(registrar, entry, artifact, binding.workspaceId(),
                result.record(), registration.provenance());
        return new LicenseRegistrationResult(result.record(), result.replayed());
    }

    private static void provisionLicensedProjectSourceUse(
            VerifiedIdentity registrar, MediaDevVerifiedLicenseCatalog.Entry entry, MediaArtifact artifact,
            String workspaceId, AttestationRecord attestation,
            VerifiedLicenseProvenance provenance) {
        Instant licenseExpiresAt = attestation.attestation().expiresAt();
        // The source-rights record persists expires_at as epoch milliseconds. Floor to that exact
        // storage precision so it cannot outlive the current microsecond-canonical license record.
        Instant sourceExpiresAt = Instant.ofEpochMilli(licenseExpiresAt.toEpochMilli());
        if (!sourceExpiresAt.isAfter(Instant.now())) {
            throw new LicenseRegistrationException(LicenseRegistrationCode.SOURCE_RIGHTS_UNAVAILABLE);
        }
        String attestationId = attestation.attestation().attestationId();
        Set<OperationPurposePair> pairs = licensedProjectSourceUsePairs(entry.allowedProcessingPurposes());
        if (pairs.isEmpty()) return;
        Set<String> operations = pairs.stream().map(OperationPurposePair::operation)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        Set<String> purposes = pairs.stream().map(OperationPurposePair::purpose)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        String provenanceRef = "verified-license:" + attestationId;
        RegisterRequest request = new RegisterRequest(artifact.tenantId(), artifact.principalId(),
                artifact.artifactId(), artifact.versionId(), artifact.sha256(), provenance.sourceOwner(),
                SourceKind.LICENSED_NONHUMAN, HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "",
                operations, purposes, pairs, Set.of("local"), Set.of(ProviderDataRetention.NONE),
                "source-clock:not-applicable:license:" + attestationId, provenanceRef, sourceExpiresAt,
                "license-source-use:" + attestationId, workspaceId, attestationId);
        List<MediaSourceRightsAdministration> authorities = ServiceLoader.load(MediaSourceRightsAdministration.class)
                .stream().map(ServiceLoader.Provider::get)
                .filter(authority -> "postgresql-media-source-rights".equals(authority.administrationId()))
                .toList();
        if (authorities.size() != 1 || !authorities.getFirst().ready()) {
            authorities.forEach(MediaSourceRightsAdministration::close);
            throw new LicenseRegistrationException(LicenseRegistrationCode.SOURCE_RIGHTS_UNAVAILABLE);
        }
        try (MediaSourceRightsAdministration sourceRights = authorities.getFirst()) {
            var record = sourceRights.registerLicensed(request, attestationId, provenance,
                    registrar.toAuthenticatedPrincipal());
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
                throw new LicenseRegistrationException(LicenseRegistrationCode.SOURCE_RIGHTS_UNAVAILABLE);
            }
        }
    }

    static Set<OperationPurposePair> licensedProjectSourceUsePairs(Set<String> allowedProcessingPurposes) {
        Objects.requireNonNull(allowedProcessingPurposes, "allowedProcessingPurposes");
        Set<OperationPurposePair> pairs = new java.util.LinkedHashSet<>();
        if (allowedProcessingPurposes.contains(MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE)) {
            pairs.add(new OperationPurposePair(MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION,
                    MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE));
        }
        if (allowedProcessingPurposes.contains(MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE)) {
            pairs.add(new OperationPurposePair(MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION,
                    MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE));
        }
        if (allowedProcessingPurposes.contains(J18_CANONICAL_RENDER_PURPOSE)) {
            pairs.add(new OperationPurposePair(MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION,
                    J18_CANONICAL_RENDER_PURPOSE));
        }
        return Set.copyOf(pairs);
    }

    AttestationRecord revokeLicense(VerifiedIdentity registrar, String attestationId, String reason) {
        ensureOpen();
        Objects.requireNonNull(registrar, "registrar");
        if (!registrar.idpVerified() || registrar.assurance() != AssuranceSource.OIDC_VERIFIED
                || registrarSubject.isBlank() || !registrar.subject().equals(registrarSubject)) {
            throw new LicenseRegistrationException(LicenseRegistrationCode.UNAUTHORIZED_REGISTRAR);
        }
        AttestationRecord current = authority.find(registrar.tenantId(), attestationId)
                .orElseThrow(() -> new LicenseRegistrationException(LicenseRegistrationCode.LICENSE_RECORD_NOT_FOUND));
        if (current.attestation().origin() != AttestationOrigin.VERIFIED_LICENSE
                || !current.attestation().attestingPrincipalId().equals(registrar.principalId())) {
            throw new LicenseRegistrationException(LicenseRegistrationCode.LICENSE_RECORD_NOT_FOUND);
        }
        return authority.revoke(registrar.toAuthenticatedPrincipal(), attestationId, reason);
    }

    AttestationRecord confirm(String tenantId, String principalId, String attestationId, String note) {
        ensureOpen();
        return authority.confirm(new AuthenticatedPrincipal(tenantId, principalId, Instant.now()), attestationId, note);
    }

    AttestationRecord revoke(String tenantId, String principalId, String attestationId, String reason) {
        ensureOpen();
        return authority.revoke(new AuthenticatedPrincipal(tenantId, principalId, Instant.now()), attestationId, reason);
    }

    /**
     * One attestation by id. Human declarations retain their review visibility; verified-license provenance is
     * visible only to its exact artifact owner or the registrar workload that recorded it.
     */
    Optional<AttestationRecord> find(String tenantId, String principalId, String attestationId) {
        ensureOpen();
        return authority.find(tenantId, attestationId).filter(record -> {
            if (record.attestation().origin() == AttestationOrigin.VERIFIED_LICENSE
                    || record.attestation().origin() == AttestationOrigin.DERIVED_LICENSE) {
                // License IDs are deterministic bindings, not bearer secrets. Keep source-holder and registrar
                // provenance visible only to the exact artifact owner or the workload that recorded it.
                if (record.attestation().attestingPrincipalId().equals(principalId)) return true;
                return runtime.artifact(tenantId, principalId, record.attestation().artifactId())
                        .filter(artifact -> artifact.versionId().equals(record.attestation().artifactVersion())
                                && artifact.sha256().equals(record.attestation().contentSha256()))
                        .isPresent();
            }
            String requested = record.attestation().requestedConfirmerPrincipalId();
            return requested.isEmpty() || requested.equals(principalId)
                    || record.attestation().attestingPrincipalId().equals(principalId)
                    || record.confirmation() != null && record.confirmation().confirmingPrincipalId().equals(principalId);
        });
    }

    /** Owner-scoped list of the exact version's attestations with the current verdict per scope. */
    VersionView listForVersion(String tenantId, String principalId, String artifactId, String versionId) {
        ensureOpen();
        MediaArtifact artifact = exactArtifact(tenantId, principalId, artifactId, versionId);
        List<AttestationRecord> attestations = authority.listForVersion(
                tenantId, artifact.artifactId(), artifact.versionId());
        Map<Scope, Resolution> admission = new EnumMap<>(Scope.class);
        for (Scope scope : Scope.values()) {
            admission.put(scope, authority.resolve(new ResolutionRequest(
                    tenantId, artifact.artifactId(), artifact.versionId(), artifact.sha256(), scope)));
        }
        Set<String> purposes = new java.util.TreeSet<>();
        for (AttestationRecord record : attestations) {
            if (record.attestation().origin() == AttestationOrigin.VERIFIED_LICENSE) {
                purposes.addAll(record.attestation().verifiedLicenseProvenance().allowedProcessingPurposes());
            } else if (record.attestation().origin() == AttestationOrigin.DERIVED_LICENSE) {
                purposes.addAll(record.attestation().derivedLicenseProvenance().allowedProcessingPurposes());
            }
        }
        Map<String, Resolution> processingAdmissionByPurpose = new java.util.TreeMap<>();
        for (String purpose : purposes) {
            processingAdmissionByPurpose.put(purpose, authority.resolve(new ResolutionRequest(
                    tenantId, artifact.artifactId(), artifact.versionId(), artifact.sha256(),
                    Scope.PROCESSING, purpose)));
        }
        return new VersionView(attestations, admission, processingAdmissionByPurpose);
    }

    Clock clock() { return clock; }

    private MediaArtifact exactArtifact(String tenantId, String principalId, String artifactId, String versionId) {
        return runtime.artifact(tenantId, principalId, artifactId)
                .filter(found -> found.versionId().equals(versionId))
                .orElseThrow(ArtifactVersionUnavailableException::new);
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("DEV_ONLY rights runtime is closed");
    }

    @Override public void close() {
        if (closed.compareAndSet(false, true)) {
            try { store.close(); }
            catch (Exception failure) { throw new IllegalStateException("rights store close failed", failure); }
        }
    }
}
