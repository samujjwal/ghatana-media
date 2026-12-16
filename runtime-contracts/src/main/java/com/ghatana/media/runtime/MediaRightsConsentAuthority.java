package com.ghatana.media.runtime;

import com.ghatana.media.runtime.MediaRecorderRenderContracts.SourceRightsDecisionRef;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AssurancePolicy;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Attestation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationOrigin;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationRecord;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationStore;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Confirmation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Reason;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RevokeResult;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Revocation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.StatementKind;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseRegistration;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseProvenance;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseRegistration;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseProvenance;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseParent;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Rights and consent authority: records attestations, confirmations and revocations over an
 * {@link AttestationStore} and resolves them for admission paths through {@link RightsConsentResolver}.
 *
 * <p>The acting principal is always an {@link AuthenticatedPrincipal} established by the transport; no method
 * accepts a principal id from request content. Binding the attestation to a real artifact version (existence and
 * digest) is the caller's responsibility because artifacts are owner-scoped; this class refuses anything whose
 * version and digest do not identify the same bytes.</p>
 *
 * @doc.type class
 * @doc.purpose Record and resolve uploader-plus-reviewer rights and consent statements
 * @doc.layer product
 * @doc.pattern Service, AppendOnlyLedger
 */
public final class MediaRightsConsentAuthority implements RightsConsentResolver {
    public static final String RESOLVER_ID = "media-rights-consent-attestation-authority";
    private static final int MAX_DERIVED_LINEAGE_DEPTH = 8;
    private static final int MAX_DERIVED_LINEAGE_NODES = 128;

    private record LineageCheck(Reason reason, Instant latestExpiry, int maximumDepth) { }

    private static final class LineageContext {
        private final Set<String> active = new HashSet<>();
        private final Set<String> visited = new HashSet<>();
        private final Map<String, LineageCheck> completed = new HashMap<>();
    }

    public record VerifiedLicenseRegistrationResult(AttestationRecord record, boolean replayed) {
        public VerifiedLicenseRegistrationResult { Objects.requireNonNull(record, "record"); }
    }

    public record DerivedLicenseRegistrationResult(AttestationRecord record, boolean replayed) {
        public DerivedLicenseRegistrationResult { Objects.requireNonNull(record, "record"); }
    }

    /** Typed refusal; the code is stable and the message never echoes statement content. */
    public enum Code {
        INVALID, NOT_FOUND, SELF_CONFIRMATION_REFUSED, NOT_DESIGNATED_CONFIRMER, ALREADY_CONFIRMED, REVOKED,
        EXPIRED, CONFIRMATION_NOT_REQUIRED, NOT_PERMITTED_TO_REVOKE, ALREADY_REVOKED, IDENTITY_ASSURANCE_INSUFFICIENT,
        UNAUTHORIZED_REGISTRAR, REGISTRATION_CONFLICT, AUTHORITY_UNAVAILABLE
    }

    public static final class RightsConsentException extends RuntimeException {
        private final Code code;

        public RightsConsentException(Code code, String message) {
            super(message);
            this.code = Objects.requireNonNull(code, "code");
        }

        public Code code() { return code; }
    }

    /** Statement content supplied by the uploader. The version is the opaque owner-issued ID; the digest is separate. */
    public record AttestRequest(
            String artifactId,
            String artifactVersion,
            String contentSha256,
            StatementKind statementKind,
            Set<Scope> scopes,
            String basis,
            String supportingDocumentArtifactRef,
            String requestedConfirmerPrincipalId,
            Instant expiresAt) { }

    private final AttestationStore store;
    private final Clock clock;
    private final Function<String, String> idSupplier;
    private final AssurancePolicy assurancePolicy;
    private final String derivedLicenseRegistrarPrincipalId;

    /** Any transport-authenticated principal may act: for non-production and DEV_ONLY compositions. */
    public MediaRightsConsentAuthority(AttestationStore store, Clock clock) {
        this(store, clock, AssurancePolicy.ANY_AUTHENTICATED);
    }

    public MediaRightsConsentAuthority(AttestationStore store, Clock clock, AssurancePolicy assurancePolicy) {
        this(store, clock, ignored -> "att-" + UUID.randomUUID(), assurancePolicy, null);
    }

    /**
     * Creates an authority whose derived-license append capability is bound to one configured OIDC workload.
     * Ordinary authorities deliberately have no derived-license registrar configured.
     */
    public static MediaRightsConsentAuthority withDerivedLicenseRegistrar(
            AttestationStore store, Clock clock, String issuer, String registrarSubject) {
        String registrarPrincipalId = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, registrarSubject);
        return new MediaRightsConsentAuthority(store, clock, ignored -> "att-" + UUID.randomUUID(),
                AssurancePolicy.ANY_AUTHENTICATED, registrarPrincipalId);
    }

    MediaRightsConsentAuthority(AttestationStore store, Clock clock, Function<String, String> idSupplier) {
        this(store, clock, idSupplier, AssurancePolicy.ANY_AUTHENTICATED);
    }

    MediaRightsConsentAuthority(AttestationStore store, Clock clock, Function<String, String> idSupplier,
                                AssurancePolicy assurancePolicy) {
        this(store, clock, idSupplier, assurancePolicy, null);
    }

    private MediaRightsConsentAuthority(AttestationStore store, Clock clock, Function<String, String> idSupplier,
                                AssurancePolicy assurancePolicy, String derivedLicenseRegistrarPrincipalId) {
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.idSupplier = Objects.requireNonNull(idSupplier, "idSupplier");
        this.assurancePolicy = Objects.requireNonNull(assurancePolicy, "assurancePolicy");
        this.derivedLicenseRegistrarPrincipalId = derivedLicenseRegistrarPrincipalId;
    }

    private void requireAssurance(AuthenticatedPrincipal caller) {
        if (!assurancePolicy.permits(caller.assurance())) {
            throw new RightsConsentException(Code.IDENTITY_ASSURANCE_INSUFFICIENT,
                    "this profile requires an identity-provider verified principal to give, confirm or revoke a statement");
        }
    }

    @Override public String resolverId() { return RESOLVER_ID; }

    @Override public boolean ready() { return store.ready(); }

    /** Appends a new attestation by the authenticated caller. A new version never inherits an old attestation. */
    public AttestationRecord attest(AuthenticatedPrincipal caller, AttestRequest request) {
        Objects.requireNonNull(caller, "caller");
        Objects.requireNonNull(request, "request");
        requireAssurance(caller);
        Instant now = clock.instant();
        if (request.expiresAt() != null && !request.expiresAt().isAfter(now)) {
            throw new RightsConsentException(Code.INVALID, "expiresAt must be in the future");
        }
        Attestation attestation;
        try {
            String versionId = MediaRightsConsentContracts.requireCanonicalVersionId(request.artifactVersion());
            attestation = new Attestation(caller.tenantId(), idSupplier.apply(caller.tenantId()),
                    request.artifactId(), versionId, request.contentSha256(), caller.principalId(), now,
                    request.statementKind(), request.scopes(), request.basis(), request.supportingDocumentArtifactRef(),
                    request.requestedConfirmerPrincipalId(), request.expiresAt());
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new RightsConsentException(Code.INVALID, "the attestation is not well formed");
        }
        store.append(attestation);
        return new AttestationRecord(attestation, null, null);
    }

    /**
     * Appends a catalog-verified licence registration. The caller must be an OIDC-verified workload; route-level
     * configuration additionally pins its exact subject and permission. The request is assembled from the
     * server-side catalog after exact artifact and workspace resolution, never from arbitrary HTTP provenance.
     */
    public VerifiedLicenseRegistrationResult registerVerifiedLicense(
            AuthenticatedPrincipal caller, VerifiedLicenseRegistration registration) {
        Objects.requireNonNull(caller, "caller");
        Objects.requireNonNull(registration, "registration");
        if (!caller.idpVerified() || !caller.principalId().startsWith(
                MediaVerifiedIdentityContracts.OIDC_PRINCIPAL_PREFIX)) {
            throw new RightsConsentException(Code.UNAUTHORIZED_REGISTRAR,
                    "verified-license registration requires an identity-provider verified workload");
        }
        Instant now = clock.instant();
        Instant expiresAt = canonicalAttestationTimestamp(registration.expiresAt());
        if (!expiresAt.isAfter(now)) {
            throw new RightsConsentException(Code.INVALID, "the verified license registration is not current");
        }
        Attestation candidate;
        try {
            String version = MediaRightsConsentContracts.requireCanonicalVersionId(registration.artifactVersion());
            var provenance = registration.provenance();
            candidate = new Attestation(caller.tenantId(), licenseAttestationId(caller.tenantId(),
                    registration.artifactId(), version, provenance.catalogEntryId(), provenance.catalogVersion()),
                    registration.artifactId(), version, registration.contentSha256(), caller.principalId(), now,
                    StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING),
                    "Verified license catalog " + provenance.catalogEntryId() + "@" + provenance.catalogVersion(),
                    "", "", expiresAt, AttestationOrigin.VERIFIED_LICENSE, provenance);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new RightsConsentException(Code.INVALID, "the verified license registration is not well formed");
        }

        Optional<AttestationRecord> existing = store.find(caller.tenantId(), candidate.attestationId());
        if (existing.isPresent()) return new VerifiedLicenseRegistrationResult(
                exactLicenseReplay(existing.orElseThrow(), candidate), true);
        try {
            store.append(candidate);
        } catch (IllegalStateException appendFailure) {
            // The id is deterministic, so concurrent identical requests converge on one immutable row.
            try {
                existing = store.find(caller.tenantId(), candidate.attestationId());
            } catch (RuntimeException readFailure) {
                appendFailure.addSuppressed(readFailure);
                throw new RightsConsentException(Code.AUTHORITY_UNAVAILABLE,
                        "the rights authority could not confirm the registration result");
            }
            if (existing.isPresent()) return new VerifiedLicenseRegistrationResult(
                    exactLicenseReplay(existing.orElseThrow(), candidate), true);
            throw new RightsConsentException(Code.AUTHORITY_UNAVAILABLE,
                    "the rights authority could not persist the verified license registration");
        }
        return new VerifiedLicenseRegistrationResult(new AttestationRecord(candidate, null, null), false);
    }

    /** PostgreSQL timestamptz columns preserve microseconds; normalize before binding exact expiry references. */
    private static Instant canonicalAttestationTimestamp(Instant timestamp) {
        long roundedMicros = (timestamp.getNano() + 500L) / 1_000L;
        if (roundedMicros == 1_000_000L) return Instant.ofEpochSecond(timestamp.getEpochSecond() + 1L);
        return Instant.ofEpochSecond(timestamp.getEpochSecond(), roundedMicros * 1_000L);
    }

    private static AttestationRecord exactLicenseReplay(AttestationRecord existing, Attestation candidate) {
        Attestation persisted = existing.attestation();
        if (persisted.origin() == AttestationOrigin.VERIFIED_LICENSE
                && persisted.tenantId().equals(candidate.tenantId())
                && persisted.artifactId().equals(candidate.artifactId())
                && persisted.artifactVersion().equals(candidate.artifactVersion())
                && persisted.contentSha256().equals(candidate.contentSha256())
                && persisted.attestingPrincipalId().equals(candidate.attestingPrincipalId())
                && persisted.statementKind() == candidate.statementKind()
                && persisted.scopes().equals(candidate.scopes())
                && persisted.expiresAt().equals(candidate.expiresAt())
                && persisted.verifiedLicenseProvenance().equals(candidate.verifiedLicenseProvenance())) {
            return existing;
        }
        throw new RightsConsentException(Code.REGISTRATION_CONFLICT,
                "the catalog entry is already bound to a different exact artifact registration");
    }

    private static String licenseAttestationId(
            String tenantId, String artifactId, String artifactVersion, String entryId, String catalogVersion) {
        String binding = String.join("\u0000", tenantId, artifactId, artifactVersion, entryId, catalogVersion);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(binding.getBytes(StandardCharsets.UTF_8));
            return "att-license-" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    /**
     * Appends a narrowly scoped derived-license record after the exact output bytes are durably registered.
     * Only current catalog-verified or already-derived PROCESSING parents may contribute; their exact records and
     * complete bounded ancestry are re-read here and on every later resolution. This method cannot establish
     * consent, delivery, or a new license grant.
     */
    public DerivedLicenseRegistrationResult registerDerivedLicense(
            AuthenticatedPrincipal caller, DerivedLicenseRegistration registration) {
        return registerDerivedLicense(caller, registration, null);
    }

    public DerivedLicenseRegistrationResult registerDerivedLicense(
            AuthenticatedPrincipal caller, DerivedLicenseRegistration registration, MediaOperationDeadline deadline) {
        Objects.requireNonNull(caller, "caller");
        Objects.requireNonNull(registration, "registration");
        if (deadline != null) deadline.requireRemainingNanos();
        if (derivedLicenseRegistrarPrincipalId == null || !caller.idpVerified()
                || !derivedLicenseRegistrarPrincipalId.equals(caller.principalId())) {
            throw new RightsConsentException(Code.UNAUTHORIZED_REGISTRAR,
                    "derived-license registration requires the configured identity-provider verified registrar workload");
        }
        Instant now = clock.instant();
        Instant expiresAt = canonicalAttestationTimestamp(registration.expiresAt());
        if (!expiresAt.isAfter(now)) {
            throw new RightsConsentException(Code.INVALID, "the derived license registration is not current");
        }
        DerivedLicenseProvenance provenance = registration.provenance();
        Set<String> purposes = null;
        Instant latestAllowedExpiry = null;
        LineageContext lineage = new LineageContext();
        for (DerivedLicenseParent parent : provenance.parents()) {
            if (deadline != null) deadline.requireRemainingNanos();
            AttestationRecord current = findRecord(caller.tenantId(), parent.attestationId(), deadline)
                    .orElseThrow(() -> new RightsConsentException(Code.NOT_FOUND,
                            "a derived-license parent record is unavailable"));
            Attestation source = current.attestation();
            if (!source.tenantId().equals(caller.tenantId()) || !exactDerivedParent(current, parent)) {
                throw new RightsConsentException(Code.REGISTRATION_CONFLICT,
                        "a derived-license parent does not match its exact source record");
            }
            LineageCheck currentness = checkDerivedLineage(current, parent, caller.tenantId(), now,
                    provenance.transformOperation(), deadline, 0, lineage);
            if (currentness.reason() != null) {
                Code code = switch (currentness.reason()) {
                    case REVOKED -> Code.REVOKED;
                    case EXPIRED -> Code.EXPIRED;
                    case AUTHORITY_UNAVAILABLE -> Code.AUTHORITY_UNAVAILABLE;
                    default -> Code.INVALID;
                };
                throw new RightsConsentException(code, "a derived-license parent lineage is not current");
            }
            if (currentness.maximumDepth() + 1 > MAX_DERIVED_LINEAGE_DEPTH) {
                throw new RightsConsentException(Code.INVALID,
                        "the derived-license output would exceed the bounded lineage depth");
            }
            Set<String> parentPurposes = parent.allowedProcessingPurposes();
            if (purposes == null) purposes = new java.util.TreeSet<>(parentPurposes);
            else purposes.retainAll(parentPurposes);
            if (latestAllowedExpiry == null || currentness.latestExpiry().isBefore(latestAllowedExpiry)) {
                latestAllowedExpiry = currentness.latestExpiry();
            }
        }
        if (purposes == null || purposes.isEmpty()
                || !purposes.containsAll(provenance.allowedProcessingPurposes())
                || provenance.allowedProcessingPurposes().isEmpty()
                || latestAllowedExpiry == null || expiresAt.isAfter(latestAllowedExpiry)) {
            throw new RightsConsentException(Code.INVALID,
                    "derived-license purposes and expiry must remain within every exact parent grant");
        }
        String attestationId = derivedLicenseAttestationId(caller.tenantId(), registration, provenance);
        Attestation candidate;
        try {
            candidate = new Attestation(caller.tenantId(), attestationId, registration.artifactId(),
                    registration.artifactVersion(), registration.contentSha256(), caller.principalId(), now,
                    StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING),
                    "Derived processing record from exact authorized license lineage", "", "",
                    expiresAt, AttestationOrigin.DERIVED_LICENSE, null, provenance);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new RightsConsentException(Code.INVALID, "the derived-license registration is not well formed");
        }
        if (deadline != null) deadline.requireRemainingNanos();
        Optional<AttestationRecord> existing = findRecord(caller.tenantId(), attestationId, deadline);
        if (existing.isPresent()) {
            if (deadline != null) deadline.requireRemainingNanos();
            return new DerivedLicenseRegistrationResult(exactDerivedLicenseReplay(existing.orElseThrow(), candidate), true);
        }
        try {
            if (deadline == null) store.append(candidate);
            else store.append(candidate, deadline);
        } catch (IllegalStateException appendFailure) {
            try {
                existing = findRecord(caller.tenantId(), attestationId, deadline);
            } catch (RuntimeException readFailure) {
                if (deadline != null) deadline.requireRemainingNanos();
                appendFailure.addSuppressed(readFailure);
                throw new RightsConsentException(Code.AUTHORITY_UNAVAILABLE,
                        "the rights authority could not confirm derived-license registration");
            }
            if (existing.isPresent()) {
                if (deadline != null) deadline.requireRemainingNanos();
                return new DerivedLicenseRegistrationResult(exactDerivedLicenseReplay(existing.orElseThrow(), candidate), true);
            }
            throw new RightsConsentException(Code.AUTHORITY_UNAVAILABLE,
                    "the rights authority could not persist derived-license registration");
        }
        if (deadline != null) deadline.requireRemainingNanos();
        return new DerivedLicenseRegistrationResult(new AttestationRecord(candidate, null, null), false);
    }

    private Optional<AttestationRecord> findRecord(String tenantId, String attestationId,
                                                   MediaOperationDeadline deadline) {
        return deadline == null ? store.find(tenantId, attestationId)
                : store.find(tenantId, attestationId, deadline);
    }

    private static boolean exactDerivedParent(AttestationRecord record, DerivedLicenseParent parent) {
        Attestation source = record.attestation();
        if (!source.attestationId().equals(parent.attestationId())
                || source.origin() != parent.origin()
                || !source.artifactId().equals(parent.artifactId())
                || !source.artifactVersion().equals(parent.artifactVersion())
                || !source.contentSha256().equals(parent.contentSha256())
                || source.statementKind() != StatementKind.MEDIA_RIGHTS
                || !source.scopes().equals(Set.of(Scope.PROCESSING))
                || source.expiresAt() == null || !source.expiresAt().equals(parent.parentExpiresAt())) return false;
        if (source.origin() == AttestationOrigin.VERIFIED_LICENSE) {
            VerifiedLicenseProvenance license = source.verifiedLicenseProvenance();
            return license != null && license.equals(parent.licenseProvenance())
                    && license.provenanceSha256().equals(parent.parentProvenanceSha256())
                    && license.requiredAttribution().equals(parent.requiredAttribution())
                    && license.allowedProcessingPurposes().equals(parent.allowedProcessingPurposes());
        }
        DerivedLicenseProvenance derived = source.derivedLicenseProvenance();
        return source.origin() == AttestationOrigin.DERIVED_LICENSE && derived != null
                && derived.outputSha256().equals(source.contentSha256())
                && derived.bindingSha256().equals(parent.parentProvenanceSha256())
                && derived.requiredAttribution().equals(parent.requiredAttribution())
                && derived.allowedProcessingPurposes().equals(parent.allowedProcessingPurposes())
                && parent.licenseProvenance() == null;
    }

    private LineageCheck checkDerivedLineage(AttestationRecord record, DerivedLicenseParent expectedParent,
            String tenantId, Instant now, String purpose, MediaOperationDeadline deadline,
            int depth, LineageContext context) {
        return checkDerivedLineage(record, expectedParent, tenantId, now, purpose, deadline,
                depth, context, this::findRecord);
    }

    @FunctionalInterface
    private interface LineageLookup {
        Optional<AttestationRecord> find(String tenantId, String id, MediaOperationDeadline deadline);
    }

    /** Reuses the same bounded lineage checks with a transaction-bound, locking store lookup. */
    public static boolean currentDerivedLicenseAllows(AttestationRecord record, String purpose, Instant now,
            java.util.function.BiFunction<String, String, Optional<AttestationRecord>> lookup) {
        if (record == null || record.attestation().origin() != AttestationOrigin.DERIVED_LICENSE
                || record.attestation().statementKind() != StatementKind.MEDIA_RIGHTS
                || !record.attestation().scopes().equals(Set.of(Scope.PROCESSING))
                || purpose == null || purpose.isBlank()) return false;
        return checkDerivedLineage(record, null, record.attestation().tenantId(), now, purpose, null,
                0, new LineageContext(), (tenant, id, ignored) -> lookup.apply(tenant, id)).reason() == null;
    }

    private static LineageCheck checkDerivedLineage(AttestationRecord record, DerivedLicenseParent expectedParent,
            String tenantId, Instant now, String purpose, MediaOperationDeadline deadline,
            int depth, LineageContext context, LineageLookup lookup) {
        if (deadline != null) deadline.requireRemainingNanos();
        Attestation current = record.attestation();
        String id = current.attestationId();
        if (depth > MAX_DERIVED_LINEAGE_DEPTH || context.active.contains(id)) {
            return new LineageCheck(Reason.DERIVED_PARENT_STALE, null, 0);
        }
        if (!current.tenantId().equals(tenantId)
                || expectedParent != null && !exactDerivedParent(record, expectedParent)) {
            return new LineageCheck(Reason.DERIVED_PARENT_STALE, null, 0);
        }
        LineageCheck cached = context.completed.get(id);
        if (cached != null) {
            return depth + cached.maximumDepth() > MAX_DERIVED_LINEAGE_DEPTH
                    ? new LineageCheck(Reason.DERIVED_PARENT_STALE, null, 0) : cached;
        }
        if (context.visited.add(id) && context.visited.size() > MAX_DERIVED_LINEAGE_NODES) {
            return new LineageCheck(Reason.DERIVED_PARENT_STALE, null, 0);
        }
        if (record.revocation() != null) return new LineageCheck(Reason.REVOKED, null, 0);
        if (current.expiresAt() == null || !current.expiresAt().isAfter(now) || current.expiredAt(now)) {
            return new LineageCheck(Reason.EXPIRED, null, 0);
        }
        if (!record.admits(Scope.PROCESSING, now)) return new LineageCheck(Reason.DERIVED_PARENT_STALE, null, 0);

        Set<String> purposes;
        DerivedLicenseProvenance derived = null;
        if (current.origin() == AttestationOrigin.VERIFIED_LICENSE) {
            VerifiedLicenseProvenance license = current.verifiedLicenseProvenance();
            if (license == null || !license.preparedArtifactSha256().equals(current.contentSha256())) {
                return new LineageCheck(Reason.DERIVED_PARENT_STALE, null, 0);
            }
            purposes = license.allowedProcessingPurposes();
        } else if (current.origin() == AttestationOrigin.DERIVED_LICENSE) {
            derived = current.derivedLicenseProvenance();
            if (derived == null || !derived.outputSha256().equals(current.contentSha256())) {
                return new LineageCheck(Reason.DERIVED_PARENT_STALE, null, 0);
            }
            purposes = derived.allowedProcessingPurposes();
        } else {
            return new LineageCheck(Reason.DERIVED_PARENT_STALE, null, 0);
        }
        if (purpose != null && !purposes.contains(purpose)) {
            return new LineageCheck(Reason.DERIVED_PARENT_STALE, null, 0);
        }

        Instant latestExpiry = current.expiresAt();
        int maximumDepth = 0;
        if (derived != null) {
            context.active.add(id);
            try {
                for (DerivedLicenseParent parent : derived.parents()) {
                    if (deadline != null) deadline.requireRemainingNanos();
                    if (parent.parentExpiresAt().isBefore(current.expiresAt())) {
                        return new LineageCheck(Reason.DERIVED_PARENT_STALE, null, 0);
                    }
                    Optional<AttestationRecord> found = lookup.find(tenantId, parent.attestationId(), deadline);
                    if (deadline != null) deadline.requireRemainingNanos();
                    if (found.isEmpty()) return new LineageCheck(Reason.DERIVED_PARENT_STALE, null, 0);
                    LineageCheck ancestor = checkDerivedLineage(found.orElseThrow(), parent, tenantId, now,
                            purpose, deadline, depth + 1, context, lookup);
                    if (ancestor.reason() != null) return ancestor;
                    maximumDepth = Math.max(maximumDepth, ancestor.maximumDepth() + 1);
                    if (ancestor.latestExpiry().isBefore(latestExpiry)) latestExpiry = ancestor.latestExpiry();
                }
            } finally {
                context.active.remove(id);
            }
        }
        LineageCheck checked = new LineageCheck(null, latestExpiry, maximumDepth);
        context.completed.put(id, checked);
        return checked;
    }

    private static AttestationRecord exactDerivedLicenseReplay(AttestationRecord existing, Attestation candidate) {
        Attestation persisted = existing.attestation();
        if (persisted.origin() == AttestationOrigin.DERIVED_LICENSE
                && persisted.tenantId().equals(candidate.tenantId())
                && persisted.artifactId().equals(candidate.artifactId())
                && persisted.artifactVersion().equals(candidate.artifactVersion())
                && persisted.contentSha256().equals(candidate.contentSha256())
                && persisted.attestingPrincipalId().equals(candidate.attestingPrincipalId())
                && persisted.expiresAt().equals(candidate.expiresAt())
                && persisted.derivedLicenseProvenance().equals(candidate.derivedLicenseProvenance())) return existing;
        throw new RightsConsentException(Code.REGISTRATION_CONFLICT,
                "the exact derived artifact already has a conflicting rights record");
    }

    private static String derivedLicenseAttestationId(String tenantId, DerivedLicenseRegistration registration,
                                                       DerivedLicenseProvenance provenance) {
        String binding = String.join("\u0000", tenantId, registration.artifactId(), registration.artifactVersion(),
                registration.contentSha256(), provenance.bindingSha256(),
                String.join(",", provenance.parents().stream().map(DerivedLicenseParent::attestationId).sorted().toList()));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(binding.getBytes(StandardCharsets.UTF_8));
            return "att-derived-license-" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    /** A different principal confirms. Self-confirmation, a revoked or expired attestation and repeats are refused. */
    public AttestationRecord confirm(AuthenticatedPrincipal caller, String attestationId, String note) {
        Objects.requireNonNull(caller, "caller");
        requireAssurance(caller);
        AttestationRecord current = store.find(caller.tenantId(), attestationId)
                .orElseThrow(() -> new RightsConsentException(Code.NOT_FOUND, "attestation not found"));
        Attestation attestation = current.attestation();
        Instant now = clock.instant();
        if (attestation.attestingPrincipalId().equals(caller.principalId())) {
            throw new RightsConsentException(Code.SELF_CONFIRMATION_REFUSED,
                    "the principal who gave a statement cannot confirm it");
        }
        if (current.revocation() != null) throw new RightsConsentException(Code.REVOKED, "attestation is revoked");
        if (attestation.expiredAt(now)) throw new RightsConsentException(Code.EXPIRED, "attestation has expired");
        if (!attestation.needsSecondPersonConfirmation()) {
            throw new RightsConsentException(Code.CONFIRMATION_NOT_REQUIRED,
                    "no scope of this attestation requires a second-person confirmation");
        }
        if (!attestation.requestedConfirmerPrincipalId().isEmpty()
                && !attestation.requestedConfirmerPrincipalId().equals(caller.principalId())) {
            throw new RightsConsentException(Code.NOT_DESIGNATED_CONFIRMER,
                    "only the requested confirmer may confirm this attestation");
        }
        Confirmation confirmation;
        try {
            confirmation = new Confirmation(caller.principalId(), now, note);
        } catch (IllegalArgumentException invalid) {
            throw new RightsConsentException(Code.INVALID, "the confirmation note is not well formed");
        }
        switch (store.confirm(caller.tenantId(), attestationId, confirmation)) {
            case CONFIRMED -> { }
            case NOT_FOUND -> throw new RightsConsentException(Code.NOT_FOUND, "attestation not found");
            case SELF_CONFIRMATION -> throw new RightsConsentException(Code.SELF_CONFIRMATION_REFUSED,
                    "the principal who gave a statement cannot confirm it");
            case ALREADY_CONFIRMED -> throw new RightsConsentException(Code.ALREADY_CONFIRMED,
                    "attestation is already confirmed");
            case REVOKED -> throw new RightsConsentException(Code.REVOKED, "attestation is revoked");
        }
        return store.find(caller.tenantId(), attestationId)
                .orElseThrow(() -> new RightsConsentException(Code.NOT_FOUND, "attestation not found"));
    }

    /** The attesting principal or the confirming principal may revoke, with a reason. */
    public AttestationRecord revoke(AuthenticatedPrincipal caller, String attestationId, String reason) {
        Objects.requireNonNull(caller, "caller");
        requireAssurance(caller);
        AttestationRecord current = store.find(caller.tenantId(), attestationId)
                .orElseThrow(() -> new RightsConsentException(Code.NOT_FOUND, "attestation not found"));
        boolean party = current.attestation().attestingPrincipalId().equals(caller.principalId())
                || current.confirmation() != null
                        && current.confirmation().confirmingPrincipalId().equals(caller.principalId());
        if (!party) {
            throw new RightsConsentException(Code.NOT_PERMITTED_TO_REVOKE,
                    "only the attesting or the confirming principal may revoke");
        }
        Revocation revocation;
        try {
            revocation = new Revocation(caller.principalId(), clock.instant(), reason);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new RightsConsentException(Code.INVALID, "a bounded revocation reason is required");
        }
        RevokeResult result = store.revoke(caller.tenantId(), attestationId, revocation);
        if (result == RevokeResult.NOT_FOUND) throw new RightsConsentException(Code.NOT_FOUND, "attestation not found");
        if (result == RevokeResult.ALREADY_REVOKED) {
            throw new RightsConsentException(Code.ALREADY_REVOKED, "attestation is already revoked");
        }
        return store.find(caller.tenantId(), attestationId)
                .orElseThrow(() -> new RightsConsentException(Code.NOT_FOUND, "attestation not found"));
    }

    public Optional<AttestationRecord> find(String tenantId, String attestationId) {
        return store.find(tenantId, attestationId);
    }

    public Optional<AttestationRecord> find(String tenantId, String attestationId,
                                             MediaOperationDeadline deadline) {
        Objects.requireNonNull(deadline, "deadline").requireRemainingNanos();
        Optional<AttestationRecord> found = store.find(tenantId, attestationId, deadline);
        deadline.requireRemainingNanos();
        return found;
    }

    /** Records for exactly one artifact version (never another version's), oldest first. */
    public List<AttestationRecord> listForVersion(String tenantId, String artifactId, String artifactVersion) {
        List<AttestationRecord> out = new ArrayList<>();
        for (AttestationRecord record : store.listForArtifact(tenantId, artifactId)) {
            if (record.attestation().artifactVersion().equals(artifactVersion)) out.add(record);
        }
        return out;
    }

    @Override
    public Resolution resolve(ResolutionRequest request) {
        Objects.requireNonNull(request, "request");
        List<AttestationRecord> all;
        try {
            if (!store.ready()) return Resolution.unavailable(RESOLVER_ID);
            all = store.listForArtifact(request.tenantId(), request.artifactId());
        } catch (RuntimeException failure) {
            return Resolution.unavailable(RESOLVER_ID);
        }
        return resolveRecords(request, all, null);
    }

    @Override
    public Resolution resolve(ResolutionRequest request, MediaOperationDeadline deadline) {
        Objects.requireNonNull(request, "request");
        deadline.requireRemainingNanos();
        List<AttestationRecord> all;
        try {
            all = store.listForArtifact(request.tenantId(), request.artifactId(), deadline);
            deadline.requireRemainingNanos();
        } catch (MediaOperationDeadline.DeadlineExceededException expired) {
            throw expired;
        } catch (RuntimeException failure) {
            deadline.requireRemainingNanos();
            return Resolution.unavailable(RESOLVER_ID);
        }
        return resolveRecords(request, all, deadline);
    }

    private Resolution resolveRecords(ResolutionRequest request, List<AttestationRecord> all,
                                      MediaOperationDeadline deadline) {
        if (deadline != null) deadline.requireRemainingNanos();
        Instant now = clock.instant();
        if (all.isEmpty()) return deny(Verdict.DENIED, Reason.NO_ATTESTATION);
        List<AttestationRecord> sameVersion = new ArrayList<>();
        for (AttestationRecord record : all) {
            if (record.attestation().artifactVersion().equals(request.artifactVersion())) sameVersion.add(record);
        }
        // A new version never inherits: statements for other versions are stale for this exact one.
        if (sameVersion.isEmpty()) return deny(Verdict.STALE, Reason.OTHER_VERSION_ONLY);
        List<AttestationRecord> exact = new ArrayList<>();
        for (AttestationRecord record : sameVersion) {
            if (record.attestation().contentSha256().equals(request.contentSha256())) exact.add(record);
        }
        if (exact.isEmpty()) return deny(Verdict.MISMATCH, Reason.DIGEST_MISMATCH);

        List<String> admitting = new ArrayList<>();
        boolean covering = false;
        boolean pending = false;
        boolean expired = false;
        boolean revoked = false;
        boolean derivedParentStale = false;
        boolean derivedParentRevoked = false;
        boolean derivedParentExpired = false;
        boolean derivedParentUnavailable = false;
        boolean licensePurposeDenied = false;
        for (AttestationRecord record : exact) {
            if (deadline != null) deadline.requireRemainingNanos();
            Attestation attestation = record.attestation();
            if (!attestation.scopes().contains(request.scope())
                    || !request.scope().acceptedKinds().contains(attestation.statementKind())) {
                continue;
            }
            Set<String> licensedPurposes = attestation.origin() == AttestationOrigin.VERIFIED_LICENSE
                    ? attestation.verifiedLicenseProvenance().allowedProcessingPurposes()
                    : attestation.origin() == AttestationOrigin.DERIVED_LICENSE
                            ? attestation.derivedLicenseProvenance().allowedProcessingPurposes() : Set.of();
            if (attestation.origin() != AttestationOrigin.HUMAN_DECLARATION
                    && (request.purpose().isEmpty() || !licensedPurposes.contains(request.purpose()))) {
                licensePurposeDenied = true;
                continue;
            }
            covering = true;
            if (record.revocation() != null) { revoked = true; continue; }
            if (attestation.expiredAt(now)) { expired = true; continue; }
            if (attestation.origin() == AttestationOrigin.DERIVED_LICENSE) {
                Reason parentFailure = derivedParentFailure(request.tenantId(), attestation.derivedLicenseProvenance(),
                        now, request.purpose(), deadline);
                if (parentFailure == Reason.REVOKED) { derivedParentRevoked = true; continue; }
                if (parentFailure == Reason.EXPIRED) { derivedParentExpired = true; continue; }
                if (parentFailure == Reason.AUTHORITY_UNAVAILABLE) { derivedParentUnavailable = true; continue; }
                if (parentFailure != null) { derivedParentStale = true; continue; }
            }
            if (record.admits(request.scope(), now)) admitting.add(attestation.attestationId());
            else pending = true;
        }
        if (!admitting.isEmpty()) {
            if (deadline != null) deadline.requireRemainingNanos();
            return new Resolution(Verdict.ADMITTED, Set.of(), admitting, RESOLVER_ID);
        }
        if (deadline != null) deadline.requireRemainingNanos();
        if (!covering && licensePurposeDenied) return deny(Verdict.DENIED, Reason.LICENSE_PURPOSE_NOT_ALLOWED);
        if (!covering) return deny(Verdict.DENIED, Reason.SCOPE_NOT_COVERED);
        if (derivedParentUnavailable) return deny(Verdict.UNAVAILABLE, Reason.AUTHORITY_UNAVAILABLE);
        if (pending) return deny(Verdict.DENIED, Reason.NOT_CONFIRMED);
        if (derivedParentRevoked) return deny(Verdict.REVOKED, Reason.REVOKED);
        if (derivedParentExpired) return deny(Verdict.STALE, Reason.EXPIRED);
        if (expired) return deny(Verdict.STALE, Reason.EXPIRED);
        if (revoked) return deny(Verdict.REVOKED, Reason.REVOKED);
        if (derivedParentStale) return deny(Verdict.STALE, Reason.DERIVED_PARENT_STALE);
        return deny(Verdict.DENIED, Reason.SCOPE_NOT_COVERED);
    }

    private Reason derivedParentFailure(String tenantId, DerivedLicenseProvenance provenance, Instant now,
                                        String purpose, MediaOperationDeadline deadline) {
        LineageContext context = new LineageContext();
        try {
            for (DerivedLicenseParent parent : provenance.parents()) {
                if (deadline != null) deadline.requireRemainingNanos();
                Optional<AttestationRecord> found = findRecord(tenantId, parent.attestationId(), deadline);
                if (deadline != null) deadline.requireRemainingNanos();
                if (found.isEmpty()) return Reason.DERIVED_PARENT_STALE;
                LineageCheck checked = checkDerivedLineage(found.orElseThrow(), parent, tenantId, now,
                        purpose, deadline, 0, context);
                if (checked.reason() != null) return checked.reason();
            }
        } catch (MediaOperationDeadline.DeadlineExceededException expired) {
            throw expired;
        } catch (RuntimeException unavailable) {
            return Reason.AUTHORITY_UNAVAILABLE;
        }
        return null;
    }

    @Override
    public List<VerifiedLicenseProvenance> verifiedLicenseProvenance(
            ResolutionRequest request, Resolution resolution) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(resolution, "resolution");
        if (!resolution.admitted() || !RESOLVER_ID.equals(resolution.resolverId())) return List.of();
        List<VerifiedLicenseProvenance> provenance = new ArrayList<>();
        for (String id : resolution.attestationIds()) {
            AttestationRecord record = store.find(request.tenantId(), id)
                    .orElseThrow(() -> new IllegalStateException("admitted rights record is unavailable for provenance readback"));
            Attestation attestation = record.attestation();
            if (!attestation.tenantId().equals(request.tenantId())
                    || !attestation.artifactId().equals(request.artifactId())
                    || !attestation.artifactVersion().equals(request.artifactVersion())
                    || !attestation.contentSha256().equals(request.contentSha256())
                    || !record.admits(request.scope(), clock.instant())) {
                throw new IllegalStateException("admitted rights record no longer matches the exact request");
            }
            appendLicenseProvenance(provenance, request, attestation, null);
        }
        return List.copyOf(provenance);
    }

    @Override
    public Optional<DerivedLicenseProvenance> currentDerivedLicenseProvenance(
            ResolutionRequest request, String attestationId) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(attestationId, "attestationId");
        if (request.scope() != Scope.PROCESSING || request.purpose().isEmpty()) return Optional.empty();
        AttestationRecord record = store.find(request.tenantId(), attestationId).orElse(null);
        if (record == null) return Optional.empty();
        Attestation attestation = record.attestation();
        DerivedLicenseProvenance provenance = attestation.derivedLicenseProvenance();
        if (!attestation.tenantId().equals(request.tenantId())
                || !attestation.artifactId().equals(request.artifactId())
                || !attestation.artifactVersion().equals(request.artifactVersion())
                || !attestation.contentSha256().equals(request.contentSha256())
                || attestation.origin() != AttestationOrigin.DERIVED_LICENSE || provenance == null
                || !provenance.outputSha256().equals(request.contentSha256())
                || !record.admits(Scope.PROCESSING, clock.instant())
                || derivedParentFailure(request.tenantId(), provenance, clock.instant(), request.purpose(), null) != null
                || !provenance.allowedProcessingPurposes().contains(request.purpose())) return Optional.empty();
        return Optional.of(provenance);
    }

    @Override
    public Optional<VerifiedLicenseProvenance> verifiedLicenseProvenanceByAttestation(
            String tenantId, String attestationId) {
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(attestationId, "attestationId");
        AttestationRecord record = store.find(tenantId, attestationId).orElse(null);
        if (record == null) return Optional.empty();
        Attestation attestation = record.attestation();
        Instant now = clock.instant();
        if (!attestation.tenantId().equals(tenantId)
                || attestation.origin() != AttestationOrigin.VERIFIED_LICENSE
                || attestation.verifiedLicenseProvenance() == null
                || attestation.expiredAt(now)
                || record.revocation() != null
                || !record.admits(Scope.PROCESSING, now)) {
            return Optional.empty();
        }
        return Optional.of(attestation.verifiedLicenseProvenance());
    }

    @Override
    public List<VerifiedLicenseProvenance> verifiedLicenseProvenance(
            ResolutionRequest request, Resolution resolution, MediaOperationDeadline deadline) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(resolution, "resolution");
        deadline.requireRemainingNanos();
        if (!resolution.admitted() || !RESOLVER_ID.equals(resolution.resolverId())) return List.of();
        List<VerifiedLicenseProvenance> provenance = new ArrayList<>();
        for (String id : resolution.attestationIds()) {
            deadline.requireRemainingNanos();
            AttestationRecord record = store.find(request.tenantId(), id, deadline)
                    .orElseThrow(() -> new IllegalStateException(
                            "admitted rights record is unavailable for provenance readback"));
            deadline.requireRemainingNanos();
            Attestation attestation = record.attestation();
            if (!attestation.tenantId().equals(request.tenantId())
                    || !attestation.artifactId().equals(request.artifactId())
                    || !attestation.artifactVersion().equals(request.artifactVersion())
                    || !attestation.contentSha256().equals(request.contentSha256())
                    || !record.admits(request.scope(), clock.instant())) {
                throw new IllegalStateException("admitted rights record no longer matches the exact request");
            }
            appendLicenseProvenance(provenance, request, attestation, deadline);
        }
        deadline.requireRemainingNanos();
        return List.copyOf(provenance);
    }

    private void appendLicenseProvenance(List<VerifiedLicenseProvenance> out, ResolutionRequest request,
            Attestation attestation, MediaOperationDeadline deadline) {
        if (attestation.origin() == AttestationOrigin.VERIFIED_LICENSE) {
            VerifiedLicenseProvenance license = attestation.verifiedLicenseProvenance();
            if (request.purpose().isEmpty() || !license.allowedProcessingPurposes().contains(request.purpose())) {
                throw new IllegalStateException("verified-license provenance does not authorize the exact purpose");
            }
            out.add(license);
        } else if (attestation.origin() == AttestationOrigin.DERIVED_LICENSE) {
            DerivedLicenseProvenance derived = attestation.derivedLicenseProvenance();
            if (request.purpose().isEmpty() || !derived.allowedProcessingPurposes().contains(request.purpose())
                    || derivedParentFailure(request.tenantId(), derived, clock.instant(), request.purpose(), deadline) != null) {
                throw new IllegalStateException("derived-license provenance is no longer current for the exact purpose");
            }
            Set<VerifiedLicenseProvenance> seen = new LinkedHashSet<>(out);
            LineageContext context = new LineageContext();
            for (DerivedLicenseParent parent : derived.parents()) {
                appendSourceLicenses(out, seen, request.tenantId(), parent, deadline, 0, context);
            }
        }
    }

    private void appendSourceLicenses(List<VerifiedLicenseProvenance> out,
            Set<VerifiedLicenseProvenance> seen, String tenantId, DerivedLicenseParent parent,
            MediaOperationDeadline deadline, int depth, LineageContext context) {
        if (deadline != null) deadline.requireRemainingNanos();
        String id = parent.attestationId();
        if (depth > MAX_DERIVED_LINEAGE_DEPTH || context.active.contains(id)) {
            throw new IllegalStateException("derived-license provenance lineage is cyclic or too deep");
        }
        LineageCheck cached = context.completed.get(id);
        if (cached != null) {
            if (depth + cached.maximumDepth() > MAX_DERIVED_LINEAGE_DEPTH) {
                throw new IllegalStateException("derived-license provenance lineage exceeds its depth bound");
            }
            return;
        }
        if (!context.visited.add(id) || context.visited.size() > MAX_DERIVED_LINEAGE_NODES) {
            throw new IllegalStateException("derived-license provenance lineage exceeds its node bound or cycles");
        }
        Optional<AttestationRecord> found = findRecord(tenantId, id, deadline);
        if (deadline != null) deadline.requireRemainingNanos();
        if (found.isEmpty() || !exactDerivedParent(found.orElseThrow(), parent)) {
            throw new IllegalStateException("derived-license parent changed during provenance readback");
        }
        Attestation source = found.orElseThrow().attestation();
        if (source.origin() == AttestationOrigin.VERIFIED_LICENSE) {
            if (seen.add(source.verifiedLicenseProvenance())) out.add(source.verifiedLicenseProvenance());
            context.completed.put(id, new LineageCheck(null, source.expiresAt(), 0));
            return;
        }
        if (source.origin() != AttestationOrigin.DERIVED_LICENSE) {
            throw new IllegalStateException("derived-license lineage contains a non-license parent");
        }
        context.active.add(id);
        int maximumDepth = 0;
        try {
            for (DerivedLicenseParent ancestor : source.derivedLicenseProvenance().parents()) {
                appendSourceLicenses(out, seen, tenantId, ancestor, deadline, depth + 1, context);
                maximumDepth = Math.max(maximumDepth,
                        context.completed.get(ancestor.attestationId()).maximumDepth() + 1);
            }
        } finally {
            context.active.remove(id);
        }
        context.completed.put(id, new LineageCheck(null, source.expiresAt(), maximumDepth));
    }

    private static Resolution deny(Verdict verdict, Reason reason) {
        return new Resolution(verdict, Set.of(reason), List.of(), RESOLVER_ID);
    }

    /** Operation-to-scope mapping used when this resolver gates a source-authorization request. */
    public static Scope defaultScopeFor(MediaSourceAuthorizationContracts.Request request) {
        String operation = request.operation().toLowerCase(Locale.ROOT);
        if (operation.matches(".*(deliver|export|publish).*")) return Scope.EXTERNAL_DELIVERY;
        if (operation.matches(".*(voice|tts|clone|likeness|dub|synthes).*")) return Scope.VOICE_OR_LIKENESS_USE;
        return Scope.PROCESSING;
    }

    /**
     * Gates an existing source-authorization {@link MediaSourceAuthorizationContracts.Authority} (rights records
     * plus Shared policy) with real attestation evidence. The delegate's evidence is returned unchanged only when
     * the attestation resolver also ADMITS the exact artifact version and digest for the request's scope; policy
     * evidence is never synthesised here. MISMATCH has no legacy status and maps to DENIED.
     */
    public static MediaSourceAuthorizationContracts.Authority gate(
            MediaSourceAuthorizationContracts.Authority delegate, RightsConsentResolver resolver) {
        return gate(delegate, resolver, MediaRightsConsentAuthority::defaultScopeFor);
    }

    public static MediaSourceAuthorizationContracts.Authority gate(
            MediaSourceAuthorizationContracts.Authority delegate, RightsConsentResolver resolver,
            Function<MediaSourceAuthorizationContracts.Request, Scope> scopeFor) {
        Objects.requireNonNull(delegate, "delegate");
        Objects.requireNonNull(resolver, "resolver");
        Objects.requireNonNull(scopeFor, "scopeFor");
        return new MediaSourceAuthorizationContracts.Authority() {
            @Override public String authorityId() { return delegate.authorityId() + "+attestation-gate"; }
            @Override public boolean ready() { return delegate.ready() && resolver.ready(); }
            @Override public boolean productionEligible() { return delegate.productionEligible() && resolver.ready(); }

            @Override public MediaSourceAuthorizationContracts.Decision resolve(
                    MediaSourceAuthorizationContracts.Request request, AuthenticatedPrincipal authenticated) {
                return gated(delegate.resolve(request, authenticated), request);
            }

            @Override public MediaSourceAuthorizationContracts.Decision revalidate(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.Evidence expected, AuthenticatedPrincipal authenticated) {
                return gated(delegate.revalidate(request, expected, authenticated), request);
            }

            @Override public MediaSourceAuthorizationContracts.Decision revalidatePersistedDecision(
                    SourceRightsDecisionRef expectedReference, AuthenticatedPrincipal authenticated) {
                if (expectedReference == null || authenticated == null) {
                    return unavailableSourceDecision();
                }
                var exactSource = expectedReference.exactSourceArtifactVersionRef();
                if (!authenticated.tenantId().equals(exactSource.tenantId())) {
                    return deniedSourceDecision();
                }

                final MediaSourceAuthorizationContracts.Decision decision;
                try {
                    decision = delegate.revalidatePersistedDecision(expectedReference, authenticated);
                } catch (RuntimeException unavailable) {
                    return unavailableSourceDecision();
                }
                if (decision == null) return unavailableSourceDecision();
                if (decision.status() != MediaSourceAuthorizationContracts.Status.ALLOWED) return decision;

                MediaSourceAuthorizationContracts.Evidence evidence = decision.evidence();
                if (!matchesPersistedReference(expectedReference, evidence, authenticated)) {
                    return deniedSourceDecision();
                }
                final MediaSourceAuthorizationContracts.Request request;
                try {
                    request = new MediaSourceAuthorizationContracts.Request(
                            evidence.tenantId(), evidence.principalId(), evidence.artifactId(),
                            evidence.sourceVersion(), evidence.sourceSha256(), evidence.operation(),
                            evidence.purpose(), evidence.providerId(), evidence.providerVersion(),
                            evidence.processingBoundary(), evidence.processingRegion(), evidence.providerRetention(),
                            evidence.sourceVersionId());
                } catch (RuntimeException malformedEvidence) {
                    return deniedSourceDecision();
                }
                if (!evidence.matches(request)) return deniedSourceDecision();
                return gated(decision, request);
            }

            @Override public void close() { delegate.close(); }

            private boolean matchesPersistedReference(
                    SourceRightsDecisionRef reference,
                    MediaSourceAuthorizationContracts.Evidence evidence,
                    AuthenticatedPrincipal authenticated) {
                if (evidence == null) return false;
                var exactSource = reference.exactSourceArtifactVersionRef();
                return evidence.authorityId().equals(reference.authorityId())
                        && evidence.decisionId().equals(reference.decisionId())
                        && evidence.tenantId().equals(authenticated.tenantId())
                        && evidence.principalId().equals(authenticated.principalId())
                        && evidence.tenantId().equals(exactSource.tenantId())
                        && evidence.artifactId().equals(exactSource.artifactId())
                        && evidence.sourceVersionId().equals(exactSource.versionId())
                        && evidence.purpose().equals(reference.purpose())
                        && evidence.verifiedAt().equals(reference.verifiedAt())
                        && evidence.expiresAt().equals(reference.expiresAt())
                        && evidence.revocationEpoch() == reference.revocationEpoch();
            }

            private MediaSourceAuthorizationContracts.Decision unavailableSourceDecision() {
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.UNAVAILABLE, null);
            }

            private MediaSourceAuthorizationContracts.Decision deniedSourceDecision() {
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.DENIED, null);
            }

            private MediaSourceAuthorizationContracts.Decision gated(
                    MediaSourceAuthorizationContracts.Decision decision,
                    MediaSourceAuthorizationContracts.Request request) {
                if (decision == null) return unavailableSourceDecision();
                if (decision.status() != MediaSourceAuthorizationContracts.Status.ALLOWED) return decision;
                MediaSourceAuthorizationContracts.Evidence evidence = decision.evidence();
                if (evidence == null) return deniedSourceDecision();
                Resolution resolution;
                ResolutionRequest rightsRequest = new ResolutionRequest(request.tenantId(), request.artifactId(),
                        request.sourceVersionId(), request.sourceSha256(), scopeFor.apply(request),
                        request.purpose());
                try {
                    resolution = resolver.resolve(rightsRequest);
                } catch (RuntimeException failure) {
                    return new MediaSourceAuthorizationContracts.Decision(
                            MediaSourceAuthorizationContracts.Status.UNAVAILABLE, null);
                }
                if (resolution == null) return unavailableSourceDecision();
                return switch (resolution.verdict()) {
                    case ADMITTED -> currentLicensedBinding(request, rightsRequest, resolution, evidence)
                            ? decision : deniedSourceDecision();
                    case REVOKED -> new MediaSourceAuthorizationContracts.Decision(
                            MediaSourceAuthorizationContracts.Status.REVOKED, null);
                    case STALE -> new MediaSourceAuthorizationContracts.Decision(
                            MediaSourceAuthorizationContracts.Status.STALE, null);
                    case UNAVAILABLE -> new MediaSourceAuthorizationContracts.Decision(
                            MediaSourceAuthorizationContracts.Status.UNAVAILABLE, null);
                    case DENIED, MISMATCH -> new MediaSourceAuthorizationContracts.Decision(
                            MediaSourceAuthorizationContracts.Status.DENIED, null);
                };
            }

            private boolean currentLicensedBinding(
                    MediaSourceAuthorizationContracts.Request request,
                    ResolutionRequest rightsRequest,
                    Resolution resolution,
                    MediaSourceAuthorizationContracts.Evidence evidence) {
                if (!evidence.matches(request)) return false;
                if (evidence.sourceKind() != MediaSourceAuthorizationContracts.SourceKind.LICENSED_NONHUMAN) {
                    return evidence.licenseAttestationId().isBlank();
                }
                if (rightsRequest.scope() != Scope.PROCESSING
                        || !resolution.admitted()
                        || !RESOLVER_ID.equals(resolution.resolverId())) {
                    return false;
                }
                String licenseId = evidence.licenseAttestationId();
                if (licenseId.isBlank() || !resolution.attestationIds().contains(licenseId)) return false;
                // Derived source records are separately registered by the protected registrar
                // against the exact owned output and workspace. Only local metadata references
                // may use this path, and the resolver rechecks the complete parent lineage.
                if (request.useMode() == MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE
                        && licenseId.startsWith("att-derived-license-")) {
                    try {
                        var derived = resolver.currentDerivedLicenseProvenance(rightsRequest, licenseId);
                        return derived.isPresent()
                                && derived.orElseThrow().outputSha256().equals(rightsRequest.contentSha256())
                                && derived.orElseThrow().allowedProcessingPurposes().contains(request.purpose())
                                && MediaSourceRightsAdministration.derivedSourceOwner(licenseId)
                                        .equals(evidence.sourceOwnerId());
                    } catch (RuntimeException unavailable) {
                        return false;
                    }
                }
                final Optional<VerifiedLicenseProvenance> provenance;
                try {
                    provenance = resolver.verifiedLicenseProvenanceByAttestation(request.tenantId(), licenseId);
                } catch (RuntimeException unavailable) {
                    return false;
                }
                if (provenance.isEmpty()) return false;
                VerifiedLicenseProvenance source = provenance.orElseThrow();
                boolean workspaceMatches = switch (request.useMode()) {
                    case LOCAL_METADATA_REFERENCE -> source.workspaceId().equals(
                            request.projectReferenceBinding().sourceWorkspaceId());
                    case WORKSPACE_BOUND_PROCESSING -> source.workspaceId().equals(
                            request.workspaceProcessingBinding().sourceWorkspaceId());
                    // Generic source processing has no project workspace field. Its trusted delegate
                    // resolves this exact artifact/license record and evaluates source policy in the
                    // workspace persisted on that record; require the license workspace itself to exist.
                    case PROCESSING -> !source.workspaceId().isBlank()
                            && (request.operation().equalsIgnoreCase(
                                    MediaSourceAuthorizationContracts.GROUNDED_ANSWER_OPERATION)
                                && request.purpose().equals(MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE)
                                || licensedLocalTranscode(request) || licensedLocalRecordingRender(request));
                };
                return source.preparedArtifactSha256().equals(rightsRequest.contentSha256())
                        && source.artifactOwnerPrincipalId().equals(request.principalId())
                        && source.sourceOwner().equals(evidence.sourceOwnerId())
                        && source.allowedProcessingPurposes().contains(request.purpose())
                        && workspaceMatches;
            }

            /** The canonical recorder derives the exact FFmpeg banner from its measured local toolchain. */
            private boolean licensedLocalRecordingRender(MediaSourceAuthorizationContracts.Request request) {
                return request.operation().equals(MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION)
                        && request.purpose().equals(MediaSourceAuthorizationContracts.RECORDING_RENDER_PURPOSE)
                        && request.providerId().equals("ffmpeg/filter_complex+libx264+aac")
                        && request.providerVersion().startsWith("ffmpeg version ")
                        && request.providerVersion().length() <= 120
                        && request.processingBoundary() == MediaRuntimeContracts.ProcessingBoundary.LOCAL
                        && request.processingRegion().equals("local")
                        && request.providerRetention() == MediaRuntimeContracts.ProviderDataRetention.NONE;
            }

            private boolean licensedLocalTranscode(MediaSourceAuthorizationContracts.Request request) {
                return request.operation().equals(MediaRuntimeContracts.JobType.TRANSCODE.name())
                        && request.purpose().equals(MediaTranscodeSubmissionSnapshot.CAPABILITY_REF)
                        && request.providerId().equals("local-ffmpeg-transcode")
                        && request.providerVersion().equals("local-ffmpeg-transcode-v1")
                        && request.processingBoundary() == MediaRuntimeContracts.ProcessingBoundary.LOCAL
                        && request.processingRegion().equals("local")
                        && request.providerRetention() == MediaRuntimeContracts.ProviderDataRetention.TRANSIENT;
            }
        };
    }

    static Set<Scope> scopes(Scope first, Scope... rest) {
        Set<Scope> out = EnumSet.of(first, rest);
        return new LinkedHashSet<>(out);
    }
}
