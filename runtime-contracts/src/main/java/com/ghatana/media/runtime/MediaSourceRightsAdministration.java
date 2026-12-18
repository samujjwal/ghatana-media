package com.ghatana.media.runtime;

import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Trusted source-rights ingress for owner-created Media source records.
 *
 * <p>A registered record binds the opaque owner-issued artifact version ID and a separate content
 * SHA-256 digest to its authenticated producer/owner, allowed operations, purposes, processing
 * regions, provider retentions and the consent disposition the source kind requires. Caller-supplied metadata is never treated as
 * rights: the registering principal is supplied by the authenticated transport, and the
 * provenance reference must identify an independently created owner/producer record.
 * Revocation advances the record's revocation epoch so authority-issued evidence fails closed.
 *
 * @doc.type interface
 * @doc.purpose Register, read, and revoke authenticated Media source-rights records
 * @doc.layer product
 * @doc.pattern SPI, Repository, PrivacyControl
 */
public interface MediaSourceRightsAdministration extends AutoCloseable {
    /** Shared exact catalog mapping for both the registrar and its persistent authority. */
    static Set<OperationPurposePair> licensedSourceUsePairs(Set<String> allowedProcessingPurposes) {
        Objects.requireNonNull(allowedProcessingPurposes, "allowedProcessingPurposes");
        java.util.LinkedHashSet<OperationPurposePair> pairs = new java.util.LinkedHashSet<>();
        if (allowedProcessingPurposes.contains(MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE)) {
            pairs.add(new OperationPurposePair(MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION,
                    MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE));
        }
        if (allowedProcessingPurposes.contains(MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE)) {
            pairs.add(new OperationPurposePair(MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION,
                    MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE));
        }
        if (allowedProcessingPurposes.contains(MediaSourceAuthorizationContracts.RECORDING_RENDER_PURPOSE)) {
            pairs.add(new OperationPurposePair(MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION,
                    MediaSourceAuthorizationContracts.RECORDING_RENDER_PURPOSE));
        }
        if (allowedProcessingPurposes.contains(MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE)) {
            pairs.add(new OperationPurposePair(MediaSourceAuthorizationContracts.GROUNDED_ANSWER_OPERATION,
                    MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE));
        }
        if (allowedProcessingPurposes.contains(MediaSourceAuthorizationContracts.TRANSCRIPTION_PURPOSE)) {
            pairs.add(new OperationPurposePair(MediaRuntimeContracts.JobType.SPEECH_TO_TEXT.name(),
                    MediaSourceAuthorizationContracts.TRANSCRIPTION_PURPOSE));
        }
        if (allowedProcessingPurposes.contains(MediaSourceAuthorizationContracts.VISION_ANALYSIS_PURPOSE)) {
            pairs.add(new OperationPurposePair(MediaRuntimeContracts.JobType.VISION.name(),
                    MediaSourceAuthorizationContracts.VISION_ANALYSIS_PURPOSE));
        }
        if (allowedProcessingPurposes.contains(MediaSourceAuthorizationContracts.VISION_TRACKING_PURPOSE)) {
            pairs.add(new OperationPurposePair(MediaRuntimeContracts.JobType.VISION.name(),
                    MediaSourceAuthorizationContracts.VISION_TRACKING_PURPOSE));
        }
        if (allowedProcessingPurposes.contains(MediaSourceAuthorizationContracts.DUB_VIDEO_ANIMATE_PURPOSE)) {
            pairs.add(new OperationPurposePair(MediaSourceAuthorizationContracts.DUB_VIDEO_ANIMATE_OPERATION,
                    MediaSourceAuthorizationContracts.DUB_VIDEO_ANIMATE_PURPOSE));
        }
        if (allowedProcessingPurposes.contains(MediaSourceAuthorizationContracts.SPATIAL_EXPORT_PURPOSE)) {
            pairs.add(new OperationPurposePair(MediaSourceAuthorizationContracts.SPATIAL_EXPORT_OPERATION,
                    MediaSourceAuthorizationContracts.SPATIAL_EXPORT_PURPOSE));
        }
        if (allowedProcessingPurposes.contains(MediaSourceAuthorizationContracts.INTERACTIVE_DEMO_PURPOSE)) {
            pairs.add(new OperationPurposePair(MediaSourceAuthorizationContracts.INTERACTIVE_DEMO_OPERATION,
                    MediaSourceAuthorizationContracts.INTERACTIVE_DEMO_PURPOSE));
        }
        // Retention is a record-level property. Do not form a cross-product with NONE-only grants.
        if (pairs.isEmpty() && allowedProcessingPurposes.contains(MediaTranscodeSubmissionSnapshot.CAPABILITY_REF)) {
            pairs.add(new OperationPurposePair(MediaRuntimeContracts.JobType.TRANSCODE.name(),
                    MediaTranscodeSubmissionSnapshot.CAPABILITY_REF));
        }
        return Set.copyOf(pairs);
    }

    static Set<MediaRuntimeContracts.ProviderDataRetention> licensedRetentions(Set<OperationPurposePair> pairs) {
        boolean transcode = pairs.equals(Set.of(new OperationPurposePair(MediaRuntimeContracts.JobType.TRANSCODE.name(),
                MediaTranscodeSubmissionSnapshot.CAPABILITY_REF)));
        return Set.of(transcode ? MediaRuntimeContracts.ProviderDataRetention.TRANSIENT
                : MediaRuntimeContracts.ProviderDataRetention.NONE);
    }

    String administrationId();

    boolean ready();

    boolean productionEligible();

    /**
     * Registers one immutable source version ID and content digest. The {@code authenticated} credential is the
     * transport-verified principal; the request's tenant, principal and source owner must all
     * equal it, so only the actual source holder can create a rights record.
     */
    SourceRecord register(
            RegisterRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated);

    /**
     * Registers project-use scope derived from an exact, current verified-license record. This operation is reserved
     * for the OIDC license-registration workload after the existing catalog and Media rights authority have admitted
     * the exact artifact version. Implementations must preserve the external source holder from that catalog record.
     */
    default SourceRecord registerLicensed(
            RegisterRequest request,
            String licenseAttestationId,
            com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseProvenance provenance,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal registrar) {
        throw new UnsupportedOperationException("licensed source registration is not supported");
    }

    /** Binds a derived output to its persisted, recursively current license and exact artifact owner. */
    default SourceRecord registerDerivedLicensed(RegisterRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal registrar) {
        throw new UnsupportedOperationException("derived source registration is not supported");
    }

    static String derivedSourceOwner(String attestationId) {
        if (attestationId == null || !attestationId.matches("att-derived-license-[a-f0-9]{64}")) {
            throw new IllegalArgumentException("invalid derived license attestation identity");
        }
        return "derived-license:" + attestationId;
    }

    Optional<SourceRecord> record(String tenantId, String artifactId, String sourceVersion);

    /**
     * Reads every source-rights record registered for one artifact across all immutable
     * versions, including expired and revoked rows so a resolver can distinguish DENIED,
     * REVOKED and STALE instead of collapsing them into an absent lookup. Implementations
     * must return the caller-visible rows ordered by {@code registeredAt} descending; the
     * default empty result is fail-closed for authorities that cannot read records.
     */
    default java.util.List<SourceRecord> currentRecords(String tenantId, String artifactId) {
        return java.util.List.of();
    }

    /**
     * Revokes one immutable source version. Only the authenticated principal recorded at
     * registration may revoke; the credential's tenant must equal {@code tenantId}.
     */
    Optional<SourceRecord> revoke(
            String tenantId,
            String artifactId,
            String sourceVersion,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String correlationId);

    @Override
    default void close() { }

    /** One exact operation/purpose authorization; pairs must never be inferred as a cross product for new records. */
    record OperationPurposePair(String operation, String purpose) {
        public OperationPurposePair {
            operation = required(operation, "operation").toLowerCase(Locale.ROOT);
            purpose = required(purpose, "purpose").toLowerCase(Locale.ROOT);
            if (!operation.matches("[a-z][a-z0-9._:-]{0,254}")
                    || !purpose.matches("[a-z][a-z0-9._:-]{0,254}")
                    || operation.contains("*") || purpose.contains("*")) {
                throw new IllegalArgumentException("operation/purpose pair is malformed or wildcarded");
            }
        }
    }

    record RegisterRequest(
            String tenantId,
            String principalId,
            String artifactId,
            String sourceVersion,
            String sourceSha256,
            String sourceOwnerId,
            MediaSourceAuthorizationContracts.SourceKind sourceKind,
            MediaSourceAuthorizationContracts.HumanConsentDisposition humanConsentDisposition,
            String consentDecisionId,
            Set<String> allowedOperations,
            Set<String> allowedPurposes,
            Set<OperationPurposePair> allowedOperationPurposePairs,
            Set<String> allowedRegions,
            Set<MediaRuntimeContracts.ProviderDataRetention> allowedProviderRetentions,
            String sourceClockEvidenceRef,
            String provenanceRef,
            Instant expiresAt,
            String correlationId,
            String sourceWorkspaceId,
            String licenseAttestationId) {
        public RegisterRequest {
            tenantId = required(tenantId, "tenantId");
            principalId = required(principalId, "principalId");
            artifactId = required(artifactId, "artifactId");
            sourceVersion = MediaRuntimeContracts.requireOpaqueArtifactVersionId(
                    required(sourceVersion, "sourceVersion"));
            sourceSha256 = digest(sourceSha256, "sourceSha256");
            sourceOwnerId = required(sourceOwnerId, "sourceOwnerId");
            sourceWorkspaceId = optional(sourceWorkspaceId, "sourceWorkspaceId");
            Objects.requireNonNull(sourceKind, "sourceKind");
            Objects.requireNonNull(humanConsentDisposition, "humanConsentDisposition");
            consentDecisionId = optional(consentDecisionId, "consentDecisionId");
            licenseAttestationId = optional(licenseAttestationId, "licenseAttestationId");
            if (sourceKind == MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN) {
                if (humanConsentDisposition
                        != MediaSourceAuthorizationContracts.HumanConsentDisposition
                                .NOT_APPLICABLE_HUMAN_CONSENT
                        || !consentDecisionId.isBlank() || !licenseAttestationId.isBlank()) {
                    throw new IllegalArgumentException(
                            "nonhuman source records must explicitly exclude a human-consent decision");
                }
            } else if (sourceKind == MediaSourceAuthorizationContracts.SourceKind.LICENSED_NONHUMAN) {
                if (humanConsentDisposition
                                != MediaSourceAuthorizationContracts.HumanConsentDisposition
                                        .NOT_APPLICABLE_HUMAN_CONSENT
                        || !consentDecisionId.isBlank() || licenseAttestationId.isBlank()) {
                    throw new IllegalArgumentException(
                            "licensed nonhuman source records require an exact verified-license attestation");
                }
            } else if (humanConsentDisposition
                            != MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED
                    || consentDecisionId.isBlank() || !licenseAttestationId.isBlank()) {
                throw new IllegalArgumentException(
                        "human or third-party source records require a real consent decision reference");
            }
            allowedOperations = normalizedRequired(allowedOperations, "allowedOperations");
            allowedPurposes = normalizedRequired(allowedPurposes, "allowedPurposes");
            allowedOperationPurposePairs = normalizedPairs(allowedOperationPurposePairs,
                    allowedOperations, allowedPurposes);
            allowedRegions = normalizedRequired(allowedRegions, "allowedRegions");
            allowedProviderRetentions = Set.copyOf(
                    Objects.requireNonNull(allowedProviderRetentions, "allowedProviderRetentions"));
            if (allowedProviderRetentions.isEmpty()) {
                throw new IllegalArgumentException("allowedProviderRetentions must not be empty");
            }
            sourceClockEvidenceRef = required(sourceClockEvidenceRef, "sourceClockEvidenceRef");
            provenanceRef = required(provenanceRef, "provenanceRef");
            correlationId = required(correlationId, "correlationId");
            Objects.requireNonNull(expiresAt, "expiresAt");
            if (!expiresAt.isAfter(Instant.now())) {
                throw new IllegalArgumentException("expiresAt must be in the future");
            }
        }

        /** Source-compatible constructor for existing owner-registered source records. */
        public RegisterRequest(
                String tenantId, String principalId, String artifactId, String sourceVersion, String sourceSha256,
                String sourceOwnerId, MediaSourceAuthorizationContracts.SourceKind sourceKind,
                MediaSourceAuthorizationContracts.HumanConsentDisposition humanConsentDisposition,
                String consentDecisionId, Set<String> allowedOperations, Set<String> allowedPurposes,
                Set<OperationPurposePair> allowedOperationPurposePairs, Set<String> allowedRegions,
                Set<MediaRuntimeContracts.ProviderDataRetention> allowedProviderRetentions,
                String sourceClockEvidenceRef, String provenanceRef, Instant expiresAt, String correlationId,
                String sourceWorkspaceId) {
            this(tenantId, principalId, artifactId, sourceVersion, sourceSha256, sourceOwnerId, sourceKind,
                    humanConsentDisposition, consentDecisionId, allowedOperations, allowedPurposes,
                    allowedOperationPurposePairs, allowedRegions, allowedProviderRetentions, sourceClockEvidenceRef,
                    provenanceRef, expiresAt, correlationId, sourceWorkspaceId, "");
        }

        /** Source-compatible constructor. Existing independent-set semantics are preserved for legacy callers. */
        public RegisterRequest(
                String tenantId, String principalId, String artifactId, String sourceVersion, String sourceSha256,
                String sourceOwnerId, MediaSourceAuthorizationContracts.SourceKind sourceKind,
                MediaSourceAuthorizationContracts.HumanConsentDisposition humanConsentDisposition,
                String consentDecisionId, Set<String> allowedOperations, Set<String> allowedPurposes,
                Set<String> allowedRegions, Set<MediaRuntimeContracts.ProviderDataRetention> allowedProviderRetentions,
                String sourceClockEvidenceRef, String provenanceRef, Instant expiresAt, String correlationId,
                String sourceWorkspaceId) {
            this(tenantId, principalId, artifactId, sourceVersion, sourceSha256, sourceOwnerId, sourceKind,
                    humanConsentDisposition, consentDecisionId, allowedOperations, allowedPurposes,
                    legacyPairs(allowedOperations, allowedPurposes), allowedRegions, allowedProviderRetentions,
                    sourceClockEvidenceRef, provenanceRef, expiresAt, correlationId, sourceWorkspaceId, "");
        }

        /** Existing registrations remain source-compatible; an absent workspace cannot authorize project rendering. */
        public RegisterRequest(
                String tenantId, String principalId, String artifactId, String sourceVersion, String sourceSha256,
                String sourceOwnerId, MediaSourceAuthorizationContracts.SourceKind sourceKind,
                MediaSourceAuthorizationContracts.HumanConsentDisposition humanConsentDisposition,
                String consentDecisionId, Set<String> allowedOperations, Set<String> allowedPurposes,
                Set<String> allowedRegions, Set<MediaRuntimeContracts.ProviderDataRetention> allowedProviderRetentions,
                String sourceClockEvidenceRef, String provenanceRef, Instant expiresAt, String correlationId) {
            this(tenantId, principalId, artifactId, sourceVersion, sourceSha256, sourceOwnerId, sourceKind,
                    humanConsentDisposition, consentDecisionId, allowedOperations, allowedPurposes,
                    legacyPairs(allowedOperations, allowedPurposes), allowedRegions, allowedProviderRetentions,
                    sourceClockEvidenceRef, provenanceRef, expiresAt, correlationId, "", "");
        }
    }

    record SourceRecord(
            String tenantId,
            String artifactId,
            String sourceVersion,
            String sourceSha256,
            String principalId,
            String sourceOwnerId,
            MediaSourceAuthorizationContracts.SourceKind sourceKind,
            MediaSourceAuthorizationContracts.HumanConsentDisposition humanConsentDisposition,
            String consentDecisionId,
            Set<String> allowedOperations,
            Set<String> allowedPurposes,
            Set<OperationPurposePair> allowedOperationPurposePairs,
            Set<String> allowedRegions,
            Set<MediaRuntimeContracts.ProviderDataRetention> allowedProviderRetentions,
            String sourceClockEvidenceRef,
            String provenanceRef,
            String registeredBy,
            Instant registeredAt,
            Instant expiresAt,
            long revocationEpoch,
            Instant revokedAt,
            String sourceWorkspaceId,
            String licenseAttestationId) {
        public SourceRecord {
            tenantId = required(tenantId, "tenantId");
            artifactId = required(artifactId, "artifactId");
            sourceVersion = required(sourceVersion, "sourceVersion");
            sourceSha256 = digest(sourceSha256, "sourceSha256");
            if (legacyDigestVersion(sourceVersion)) {
                if (!sourceVersion.equals("sha256:" + sourceSha256)) {
                    throw new IllegalArgumentException("legacy source version and digest must match");
                }
            } else {
                sourceVersion = MediaRuntimeContracts.requireOpaqueArtifactVersionId(sourceVersion);
            }
            principalId = required(principalId, "principalId");
            sourceOwnerId = required(sourceOwnerId, "sourceOwnerId");
            sourceWorkspaceId = optional(sourceWorkspaceId, "sourceWorkspaceId");
            Objects.requireNonNull(sourceKind, "sourceKind");
            Objects.requireNonNull(humanConsentDisposition, "humanConsentDisposition");
            consentDecisionId = optional(consentDecisionId, "consentDecisionId");
            licenseAttestationId = optional(licenseAttestationId, "licenseAttestationId");
            if (sourceKind == MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN) {
                if (humanConsentDisposition
                        != MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT
                        || !consentDecisionId.isBlank() || !licenseAttestationId.isBlank()) {
                    throw new IllegalArgumentException("original nonhuman source record has an invalid consent binding");
                }
            } else if (sourceKind == MediaSourceAuthorizationContracts.SourceKind.LICENSED_NONHUMAN) {
                if (humanConsentDisposition
                        != MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT
                        || !consentDecisionId.isBlank() || licenseAttestationId.isBlank()) {
                    throw new IllegalArgumentException("licensed source record requires an exact license binding");
                }
            } else if (sourceKind == MediaSourceAuthorizationContracts.SourceKind.HUMAN_RECORDING
                    || sourceKind == MediaSourceAuthorizationContracts.SourceKind.THIRD_PARTY) {
                if (humanConsentDisposition != MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED
                        || consentDecisionId.isBlank() || !licenseAttestationId.isBlank()) {
                    throw new IllegalArgumentException("human or third-party source record requires consent");
                }
            }
            allowedOperations = normalizedRequired(allowedOperations, "allowedOperations");
            allowedPurposes = normalizedRequired(allowedPurposes, "allowedPurposes");
            allowedOperationPurposePairs = normalizedPairs(allowedOperationPurposePairs,
                    allowedOperations, allowedPurposes);
            allowedRegions = normalizedRequired(allowedRegions, "allowedRegions");
            allowedProviderRetentions = Set.copyOf(
                    Objects.requireNonNull(allowedProviderRetentions, "allowedProviderRetentions"));
            sourceClockEvidenceRef = required(sourceClockEvidenceRef, "sourceClockEvidenceRef");
            provenanceRef = required(provenanceRef, "provenanceRef");
            registeredBy = required(registeredBy, "registeredBy");
            Objects.requireNonNull(registeredAt, "registeredAt");
            Objects.requireNonNull(expiresAt, "expiresAt");
            if (revocationEpoch < 0) {
                throw new IllegalArgumentException("revocationEpoch cannot be negative");
            }
        }

        /** Source-compatible constructor for persisted records without a license-attestation binding. */
        public SourceRecord(
                String tenantId, String artifactId, String sourceVersion, String sourceSha256, String principalId,
                String sourceOwnerId, MediaSourceAuthorizationContracts.SourceKind sourceKind,
                MediaSourceAuthorizationContracts.HumanConsentDisposition humanConsentDisposition,
                String consentDecisionId, Set<String> allowedOperations, Set<String> allowedPurposes,
                Set<OperationPurposePair> allowedOperationPurposePairs, Set<String> allowedRegions,
                Set<MediaRuntimeContracts.ProviderDataRetention> allowedProviderRetentions,
                String sourceClockEvidenceRef, String provenanceRef, String registeredBy, Instant registeredAt,
                Instant expiresAt, long revocationEpoch, Instant revokedAt, String sourceWorkspaceId) {
            this(tenantId, artifactId, sourceVersion, sourceSha256, principalId, sourceOwnerId, sourceKind,
                    humanConsentDisposition, consentDecisionId, allowedOperations, allowedPurposes,
                    allowedOperationPurposePairs, allowedRegions, allowedProviderRetentions, sourceClockEvidenceRef,
                    provenanceRef, registeredBy, registeredAt, expiresAt, revocationEpoch, revokedAt,
                    sourceWorkspaceId, "");
        }

        /** Source-compatible constructor preserving the former set membership semantics. */
        public SourceRecord(
                String tenantId, String artifactId, String sourceVersion, String sourceSha256, String principalId,
                String sourceOwnerId, MediaSourceAuthorizationContracts.SourceKind sourceKind,
                MediaSourceAuthorizationContracts.HumanConsentDisposition humanConsentDisposition,
                String consentDecisionId, Set<String> allowedOperations, Set<String> allowedPurposes,
                Set<String> allowedRegions, Set<MediaRuntimeContracts.ProviderDataRetention> allowedProviderRetentions,
                String sourceClockEvidenceRef, String provenanceRef, String registeredBy, Instant registeredAt,
                Instant expiresAt, long revocationEpoch, Instant revokedAt, String sourceWorkspaceId) {
            this(tenantId, artifactId, sourceVersion, sourceSha256, principalId, sourceOwnerId, sourceKind,
                    humanConsentDisposition, consentDecisionId, allowedOperations, allowedPurposes,
                    legacyPairs(allowedOperations, allowedPurposes), allowedRegions, allowedProviderRetentions,
                    sourceClockEvidenceRef, provenanceRef, registeredBy, registeredAt, expiresAt, revocationEpoch,
                    revokedAt, sourceWorkspaceId, "");
        }

        /** Existing persisted records without workspace attribution remain valid for non-project processing. */
        public SourceRecord(
                String tenantId, String artifactId, String sourceVersion, String sourceSha256, String principalId,
                String sourceOwnerId, MediaSourceAuthorizationContracts.SourceKind sourceKind,
                MediaSourceAuthorizationContracts.HumanConsentDisposition humanConsentDisposition,
                String consentDecisionId, Set<String> allowedOperations, Set<String> allowedPurposes,
                Set<String> allowedRegions, Set<MediaRuntimeContracts.ProviderDataRetention> allowedProviderRetentions,
                String sourceClockEvidenceRef, String provenanceRef, String registeredBy, Instant registeredAt,
                Instant expiresAt, long revocationEpoch, Instant revokedAt) {
            this(tenantId, artifactId, sourceVersion, sourceSha256, principalId, sourceOwnerId, sourceKind,
                    humanConsentDisposition, consentDecisionId, allowedOperations, allowedPurposes,
                    legacyPairs(allowedOperations, allowedPurposes), allowedRegions, allowedProviderRetentions,
                    sourceClockEvidenceRef, provenanceRef, registeredBy, registeredAt,
                    expiresAt, revocationEpoch, revokedAt, "", "");
        }

        public boolean revoked() { return revokedAt != null; }

        /** True only for an unmapped historical digest-keyed row; it cannot match a canonical version ID. */
        public boolean legacyDigestOnly() { return legacyDigestVersion(sourceVersion); }

        public boolean expiredAt(Instant instant) {
            return !expiresAt.isAfter(Objects.requireNonNull(instant, "instant"));
        }
    }

    private static Set<OperationPurposePair> normalizedPairs(
            Set<OperationPurposePair> values, Set<String> operations, Set<String> purposes) {
        if (values == null || values.isEmpty()) {
            throw new IllegalArgumentException("allowedOperationPurposePairs must not be empty");
        }
        Set<OperationPurposePair> result = Set.copyOf(values);
        Set<String> pairOperations = result.stream().map(OperationPurposePair::operation)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        Set<String> pairPurposes = result.stream().map(OperationPurposePair::purpose)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        if (!pairOperations.equals(operations) || !pairPurposes.equals(purposes)) {
            throw new IllegalArgumentException("allowed operation-purpose pairs must exactly project to their scopes");
        }
        return result;
    }

    /** Old records checked operation and purpose membership independently; preserve that exact legacy meaning. */
    private static Set<OperationPurposePair> legacyPairs(Set<String> operations, Set<String> purposes) {
        if (operations == null || purposes == null || operations.isEmpty() || purposes.isEmpty()) {
            throw new IllegalArgumentException("legacy operation and purpose scopes must be nonempty");
        }
        java.util.LinkedHashSet<OperationPurposePair> pairs = new java.util.LinkedHashSet<>();
        for (String operation : operations) {
            for (String purpose : purposes) pairs.add(new OperationPurposePair(operation, purpose));
        }
        return Set.copyOf(pairs);
    }

    private static Set<String> normalizedRequired(Set<String> values, String field) {
        if (values == null || values.isEmpty()) {
            throw new IllegalArgumentException(field + " must not be empty");
        }
        java.util.LinkedHashSet<String> result = new java.util.LinkedHashSet<>();
        for (String value : values) {
            String item = required(value, field).toLowerCase(Locale.ROOT);
            if (item.length() > 255) {
                throw new IllegalArgumentException(field + " value exceeds 255 characters");
            }
            result.add(item);
        }
        return Set.copyOf(result);
    }

    private static String required(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isEmpty() || isWhitespaceOnly(value) || hasOuterWhitespace(value)
                || value.length() > 512 || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field + " must be bounded and have no surrounding whitespace");
        }
        return value;
    }

    private static String digest(String value, String field) {
        String normalized = required(value, field).toLowerCase(Locale.ROOT);
        if (!normalized.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(field + " must be a SHA-256 digest");
        }
        return normalized;
    }

    private static boolean legacyDigestVersion(String value) {
        return value != null && value.matches("sha256:[0-9a-f]{64}");
    }

    private static String optional(String value, String field) {
        if (value == null) return "";
        if ((!value.isEmpty() && (isWhitespaceOnly(value) || hasOuterWhitespace(value))) || value.length() > 512
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field + " is malformed");
        }
        return value;
    }

    private static boolean isWhitespaceOnly(String value) {
        return value.codePoints().allMatch(MediaSourceRightsAdministration::isUnicodeWhitespace);
    }

    private static boolean hasOuterWhitespace(String value) {
        return !value.isEmpty() && (isUnicodeWhitespace(value.codePointAt(0))
                || isUnicodeWhitespace(value.codePointBefore(value.length())));
    }

    private static boolean isUnicodeWhitespace(int codePoint) {
        return Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint);
    }
}
