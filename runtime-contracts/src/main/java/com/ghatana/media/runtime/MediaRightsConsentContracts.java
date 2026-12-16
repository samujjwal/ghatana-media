package com.ghatana.media.runtime;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.List;

/**
 * Rights and consent authority contracts (owner decision, 2026-11-14): "Uploader + reviewer (Recommended):
 * The uploader states rights and consent for each source version. A second person must confirm before any
 * voice or likeness use, or before any external delivery. Every statement records who gave it, when and for
 * which exact file, and can be revoked."
 *
 * <p>Software never manufactures human consent evidence. A {@link Attestation} either records a statement by an
 * authenticated principal about one exact artifact version and content digest, or a separately typed
 * {@link AttestationOrigin#VERIFIED_LICENSE} registration backed by a trusted server-side catalog. A
 * {@link Confirmation} is a statement by a different authenticated principal; a {@link Revocation} ends the
 * record. Entries are append-only, a new artifact version never inherits an earlier version's records, and the
 * attesting principal is always the transport-authenticated human or workload registrar. Nothing here is a legal
 * determination.</p>
 *
 * @doc.type class
 * @doc.purpose Typed rights/consent attestation, confirmation, revocation and resolver port
 * @doc.layer product
 * @doc.pattern SPI, AppendOnlyLedger, PrivacyControl
 */
public final class MediaRightsConsentContracts {
    /** The owner decision, quoted verbatim wherever the rule is documented or enforced. */
    public static final String OWNER_DECISION =
            "Uploader + reviewer (Recommended): The uploader states rights and consent for each source version. "
                    + "A second person must confirm before any voice or likeness use, or before any external "
                    + "delivery. Every statement records who gave it, when and for which exact file, and can be revoked.";
    public static final int MAX_BASIS_LENGTH = 2000;

    private MediaRightsConsentContracts() { }

    /** What is being stated. */
    public enum StatementKind {
        /** The attester states ownership of, or a licence over, the media. */
        MEDIA_RIGHTS,
        /** The attester states that identifiable people in the media consented to the listed scopes. */
        IDENTIFIABLE_PERSON_CONSENT
    }

    /** Provenance of a rights statement; a verified catalog licence is distinct from a human declaration. */
    public enum AttestationOrigin { HUMAN_DECLARATION, VERIFIED_LICENSE, DERIVED_LICENSE }

    /** What the statement covers. */
    public enum Scope {
        PROCESSING(false),
        VOICE_OR_LIKENESS_USE(true),
        EXTERNAL_DELIVERY(true);

        private final boolean secondPersonConfirmation;

        Scope(boolean secondPersonConfirmation) { this.secondPersonConfirmation = secondPersonConfirmation; }

        /** True when a different principal must confirm before the scope may be admitted. */
        public boolean requiresSecondPersonConfirmation() { return secondPersonConfirmation; }

        /** Statement kinds that can carry this scope. */
        public Set<StatementKind> acceptedKinds() {
            return switch (this) {
                case PROCESSING -> EnumSet.allOf(StatementKind.class);
                case VOICE_OR_LIKENESS_USE -> EnumSet.of(StatementKind.IDENTIFIABLE_PERSON_CONSENT);
                case EXTERNAL_DELIVERY -> EnumSet.of(StatementKind.MEDIA_RIGHTS);
            };
        }
    }

    public enum Verdict { ADMITTED, DENIED, REVOKED, STALE, MISMATCH, UNAVAILABLE }

    public enum Reason {
        NO_ATTESTATION,
        OTHER_VERSION_ONLY,
        DIGEST_MISMATCH,
        DERIVED_PARENT_STALE,
        SCOPE_NOT_COVERED,
        LICENSE_PURPOSE_NOT_ALLOWED,
        NOT_CONFIRMED,
        REVOKED,
        EXPIRED,
        AUTHORITY_UNAVAILABLE
    }

    /** Derived lifecycle of one attestation as of a given instant. */
    public enum Status { PENDING_CONFIRMATION, CONFIRMED, NOT_REQUIRED_TO_CONFIRM, REVOKED, EXPIRED }

    /**
     * A statement by {@code attestingPrincipalId} about one exact artifact version. Immutable once appended.
     * New statements use the opaque owner-issued version ID and keep {@code contentSha256} as a separate integrity
     * binding. The digest-token form is accepted only while reading pre-V055 V036 records; it is never a canonical
     * identity and the resolver does not treat it as one.
     */
    public record Attestation(
            String tenantId,
            String attestationId,
            String artifactId,
            String artifactVersion,
            String contentSha256,
            String attestingPrincipalId,
            Instant attestedAt,
            StatementKind statementKind,
            Set<Scope> scopes,
            String basis,
            String supportingDocumentArtifactRef,
            String requestedConfirmerPrincipalId,
            Instant expiresAt,
            AttestationOrigin origin,
            VerifiedLicenseProvenance verifiedLicenseProvenance,
            DerivedLicenseProvenance derivedLicenseProvenance) {
        public Attestation {
            tenantId = required(tenantId, "tenantId");
            attestationId = required(attestationId, "attestationId");
            artifactId = required(artifactId, "artifactId");
            artifactVersion = required(artifactVersion, "artifactVersion");
            contentSha256 = digest(contentSha256, "contentSha256");
            if (legacyDigestVersion(artifactVersion)) {
                if (!artifactVersion.equals("sha256:" + contentSha256)) {
                    throw new IllegalArgumentException("legacy artifact version and content digest must match");
                }
            } else {
                artifactVersion = requireCanonicalVersionId(artifactVersion);
            }
            attestingPrincipalId = required(attestingPrincipalId, "attestingPrincipalId");
            Objects.requireNonNull(attestedAt, "attestedAt");
            Objects.requireNonNull(statementKind, "statementKind");
            scopes = scopes == null || scopes.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(scopes));
            if (scopes.isEmpty()) throw new IllegalArgumentException("at least one scope is required");
            basis = required(basis, "basis", MAX_BASIS_LENGTH);
            supportingDocumentArtifactRef = optional(supportingDocumentArtifactRef, "supportingDocumentArtifactRef");
            requestedConfirmerPrincipalId = optional(requestedConfirmerPrincipalId, "requestedConfirmerPrincipalId");
            if (requestedConfirmerPrincipalId.equals(attestingPrincipalId)) {
                throw new IllegalArgumentException("the requested confirmer must be a different principal");
            }
            if (expiresAt != null && !expiresAt.isAfter(attestedAt)) {
                throw new IllegalArgumentException("expiresAt must be after attestedAt");
            }
            Objects.requireNonNull(origin, "origin");
            if (origin == AttestationOrigin.HUMAN_DECLARATION) {
                if (verifiedLicenseProvenance != null || derivedLicenseProvenance != null) {
                    throw new IllegalArgumentException("human declarations cannot carry license provenance");
                }
            } else if (origin == AttestationOrigin.VERIFIED_LICENSE) {
                if (statementKind != StatementKind.MEDIA_RIGHTS
                    || !scopes.equals(Set.of(Scope.PROCESSING))
                    || !requestedConfirmerPrincipalId.isEmpty()
                    || expiresAt == null
                    || verifiedLicenseProvenance == null
                    || derivedLicenseProvenance != null
                    || !verifiedLicenseProvenance.preparedArtifactSha256().equals(contentSha256)) {
                throw new IllegalArgumentException(
                        "verified-license records require exact prepared bytes and PROCESSING-only scope");
                }
            } else if (statementKind != StatementKind.MEDIA_RIGHTS
                    || !scopes.equals(Set.of(Scope.PROCESSING))
                    || !requestedConfirmerPrincipalId.isEmpty()
                    || expiresAt == null
                    || verifiedLicenseProvenance != null
                    || derivedLicenseProvenance == null
                    || !derivedLicenseProvenance.outputSha256().equals(contentSha256)) {
                throw new IllegalArgumentException(
                        "derived-license records require exact output bytes and PROCESSING-only scope");
            }
        }

        /** Source-compatible constructor for direct catalog-verified license registrations. */
        public Attestation(String tenantId, String attestationId, String artifactId, String artifactVersion,
                String contentSha256, String attestingPrincipalId, Instant attestedAt, StatementKind statementKind,
                Set<Scope> scopes, String basis, String supportingDocumentArtifactRef,
                String requestedConfirmerPrincipalId, Instant expiresAt, AttestationOrigin origin,
                VerifiedLicenseProvenance verifiedLicenseProvenance) {
            this(tenantId, attestationId, artifactId, artifactVersion, contentSha256, attestingPrincipalId,
                    attestedAt, statementKind, scopes, basis, supportingDocumentArtifactRef,
                    requestedConfirmerPrincipalId, expiresAt, origin, verifiedLicenseProvenance, null);
        }

        /** Source-compatible constructor for ordinary uploader/human declarations. */
        public Attestation(
                String tenantId, String attestationId, String artifactId, String artifactVersion,
                String contentSha256, String attestingPrincipalId, Instant attestedAt, StatementKind statementKind,
                Set<Scope> scopes, String basis, String supportingDocumentArtifactRef,
                String requestedConfirmerPrincipalId, Instant expiresAt) {
            this(tenantId, attestationId, artifactId, artifactVersion, contentSha256, attestingPrincipalId,
                    attestedAt, statementKind, scopes, basis, supportingDocumentArtifactRef,
                    requestedConfirmerPrincipalId, expiresAt, AttestationOrigin.HUMAN_DECLARATION, null, null);
        }

        public boolean needsSecondPersonConfirmation() {
            return scopes.stream().anyMatch(Scope::requiresSecondPersonConfirmation);
        }

        public boolean expiredAt(Instant now) { return expiresAt != null && !expiresAt.isAfter(now); }

        /** True only for a historical V036 digest-only row; it cannot authorize a canonical version ID. */
        public boolean legacyDigestOnly() { return legacyDigestVersion(artifactVersion); }

        private static boolean legacyDigestVersion(String value) {
            return value != null && value.matches("sha256:[0-9a-f]{64}");
        }
    }

    /** Immutable, server-catalog-verified licence and source provenance bound to one exact prepared artifact. */
    public record VerifiedLicenseProvenance(
            String catalogEntryId,
            String catalogVersion,
            String artifactOwnerPrincipalId,
            String workspaceId,
            String sourceOwner,
            String publisher,
            String licenseId,
            String licenseVersion,
            String sourceUrl,
            String upstreamAssetSha256,
            Set<String> upstreamFileSha256s,
            String upstreamArchiveSha256,
            String preparedArtifactSha256,
            String verificationEvidenceRef,
            String verificationEvidenceSha256,
            String preparationManifestRef,
            String preparationManifestSha256,
            String requiredAttribution,
            Set<String> allowedProcessingPurposes) {
        public VerifiedLicenseProvenance {
            catalogEntryId = required(catalogEntryId, "catalogEntryId", 128);
            catalogVersion = required(catalogVersion, "catalogVersion", 64);
            artifactOwnerPrincipalId = required(artifactOwnerPrincipalId, "artifactOwnerPrincipalId", 255);
            workspaceId = required(workspaceId, "workspaceId", 128);
            sourceOwner = required(sourceOwner, "sourceOwner", 255);
            publisher = required(publisher, "publisher", 255);
            licenseId = required(licenseId, "licenseId", 255);
            licenseVersion = required(licenseVersion, "licenseVersion", 128);
            sourceUrl = httpsUrl(sourceUrl, "sourceUrl");
            upstreamAssetSha256 = digest(upstreamAssetSha256, "upstreamAssetSha256");
            upstreamFileSha256s = normalizedDigests(upstreamFileSha256s, "upstreamFileSha256s");
            upstreamArchiveSha256 = upstreamArchiveSha256 == null || upstreamArchiveSha256.isBlank()
                    ? "" : digest(upstreamArchiveSha256, "upstreamArchiveSha256");
            preparedArtifactSha256 = digest(preparedArtifactSha256, "preparedArtifactSha256");
            verificationEvidenceRef = required(verificationEvidenceRef, "verificationEvidenceRef", 512);
            verificationEvidenceSha256 = digest(verificationEvidenceSha256, "verificationEvidenceSha256");
            preparationManifestRef = optional(preparationManifestRef, "preparationManifestRef", 512);
            preparationManifestSha256 = preparationManifestSha256 == null || preparationManifestSha256.isBlank()
                    ? "" : digest(preparationManifestSha256, "preparationManifestSha256");
            if (preparationManifestRef.isEmpty() != preparationManifestSha256.isEmpty()) {
                throw new IllegalArgumentException(
                        "preparation manifest reference and digest must either both be present or both be absent");
            }
            requiredAttribution = optional(requiredAttribution, "requiredAttribution", 2000);
            allowedProcessingPurposes = normalizedPurposes(allowedProcessingPurposes);
        }

        /** Source-compatible constructor for verified-license records created before preparation binding. */
        public VerifiedLicenseProvenance(
                String catalogEntryId, String catalogVersion, String artifactOwnerPrincipalId, String workspaceId,
                String sourceOwner, String publisher, String licenseId, String licenseVersion, String sourceUrl,
                String upstreamAssetSha256, Set<String> upstreamFileSha256s, String upstreamArchiveSha256,
                String preparedArtifactSha256, String verificationEvidenceRef, String verificationEvidenceSha256,
                String requiredAttribution, Set<String> allowedProcessingPurposes) {
            this(catalogEntryId, catalogVersion, artifactOwnerPrincipalId, workspaceId, sourceOwner, publisher,
                    licenseId, licenseVersion, sourceUrl, upstreamAssetSha256, upstreamFileSha256s,
                    upstreamArchiveSha256, preparedArtifactSha256, verificationEvidenceRef,
                    verificationEvidenceSha256, "", "", requiredAttribution, allowedProcessingPurposes);
        }

        /** Stable semantic digest for an exact catalog license record, independent of JSON field ordering. */
        public String provenanceSha256() {
            List<String> fields = new ArrayList<>(List.of(catalogEntryId, catalogVersion,
                    artifactOwnerPrincipalId, workspaceId,
                    sourceOwner, publisher, licenseId, licenseVersion, sourceUrl, upstreamAssetSha256,
                    String.join("\n", upstreamFileSha256s.stream().sorted().toList()), upstreamArchiveSha256,
                    preparedArtifactSha256, verificationEvidenceRef, verificationEvidenceSha256,
                    requiredAttribution, String.join("\n", allowedProcessingPurposes.stream().sorted().toList())));
            // Keep the historical digest unchanged for records predating preparation-manifest binding.
            if (!preparationManifestRef.isEmpty()) {
                fields.add(preparationManifestRef);
                fields.add(preparationManifestSha256);
            }
            return semanticSha256(fields);
        }

        private static Set<String> normalizedDigests(Set<String> values, String field) {
            Objects.requireNonNull(values, field);
            if (values.isEmpty() || values.size() > 128) {
                throw new IllegalArgumentException(field + " must contain 1 to 128 exact digests");
            }
            java.util.TreeSet<String> out = new java.util.TreeSet<>();
            for (String value : values) {
                if (!out.add(digest(value, field))) throw new IllegalArgumentException(field + " contains duplicates");
            }
            return Set.copyOf(out);
        }

        private static Set<String> normalizedPurposes(Set<String> values) {
            Objects.requireNonNull(values, "allowedProcessingPurposes");
            if (values.isEmpty() || values.size() > 32) {
                throw new IllegalArgumentException("allowedProcessingPurposes must contain 1 to 32 exact purposes");
            }
            java.util.TreeSet<String> out = new java.util.TreeSet<>();
            for (String value : values) {
                String purpose = required(value, "allowedProcessingPurposes", 255).toLowerCase(Locale.ROOT);
                if (!purpose.matches("[a-z][a-z0-9._:-]{0,254}") || purpose.contains("*")) {
                    throw new IllegalArgumentException("allowedProcessingPurposes must be exact purpose identifiers");
                }
                if (!out.add(purpose)) throw new IllegalArgumentException("allowedProcessingPurposes contains duplicates");
            }
            return Set.copyOf(out);
        }
    }

    /** Exact content-contributing input represented by one current verified or derived license record. */
    public record DerivedLicenseParent(
            String attestationId,
            String artifactId,
            String artifactVersion,
            String contentSha256,
            AttestationOrigin origin,
            Instant parentExpiresAt,
            String parentProvenanceSha256,
            String requiredAttribution,
            Set<String> allowedProcessingPurposes,
            VerifiedLicenseProvenance licenseProvenance) {
        public DerivedLicenseParent {
            attestationId = required(attestationId, "attestationId", 255);
            artifactId = required(artifactId, "artifactId");
            artifactVersion = requireCanonicalVersionId(artifactVersion);
            contentSha256 = digest(contentSha256, "contentSha256");
            origin = origin == null ? AttestationOrigin.VERIFIED_LICENSE : origin;
            if (origin != AttestationOrigin.VERIFIED_LICENSE && origin != AttestationOrigin.DERIVED_LICENSE) {
                throw new IllegalArgumentException("derived-license parents must be verified or derived licenses");
            }
            Objects.requireNonNull(parentExpiresAt, "parentExpiresAt");
            if (origin == AttestationOrigin.VERIFIED_LICENSE) {
                Objects.requireNonNull(licenseProvenance, "licenseProvenance");
                if (!contentSha256.equals(licenseProvenance.preparedArtifactSha256())) {
                    throw new IllegalArgumentException("parent license provenance must match its exact input digest");
                }
                if (parentProvenanceSha256 == null || parentProvenanceSha256.isBlank()) {
                    parentProvenanceSha256 = licenseProvenance.provenanceSha256();
                }
                if (requiredAttribution == null) requiredAttribution = licenseProvenance.requiredAttribution();
                if (allowedProcessingPurposes == null) {
                    allowedProcessingPurposes = licenseProvenance.allowedProcessingPurposes();
                }
            } else if (licenseProvenance != null) {
                throw new IllegalArgumentException("derived-license parent cannot carry direct catalog provenance");
            }
            parentProvenanceSha256 = digest(parentProvenanceSha256, "parentProvenanceSha256");
            requiredAttribution = optional(requiredAttribution, "requiredAttribution", 8000);
            allowedProcessingPurposes = normalizedPurposes(allowedProcessingPurposes);
            if (origin == AttestationOrigin.VERIFIED_LICENSE
                    && (!parentProvenanceSha256.equals(licenseProvenance.provenanceSha256())
                    || !requiredAttribution.equals(licenseProvenance.requiredAttribution())
                    || !allowedProcessingPurposes.equals(licenseProvenance.allowedProcessingPurposes()))) {
                throw new IllegalArgumentException("direct parent reference must match its exact catalog provenance");
            }
        }

        /** Backward-compatible constructor and JSON interpretation for direct verified-license parents. */
        public DerivedLicenseParent(String attestationId, String artifactId, String artifactVersion,
                                    String contentSha256, Instant parentExpiresAt,
                                    VerifiedLicenseProvenance licenseProvenance) {
            this(attestationId, artifactId, artifactVersion, contentSha256, AttestationOrigin.VERIFIED_LICENSE,
                    parentExpiresAt, licenseProvenance == null ? null : licenseProvenance.provenanceSha256(),
                    licenseProvenance == null ? null : licenseProvenance.requiredAttribution(),
                    licenseProvenance == null ? null : licenseProvenance.allowedProcessingPurposes(),
                    licenseProvenance);
        }

        /** Exact reference to an already registered derived-license output. */
        public static DerivedLicenseParent derivedLicense(String attestationId, String artifactId,
                String artifactVersion, String contentSha256, Instant parentExpiresAt,
                DerivedLicenseProvenance parentProvenance) {
            Objects.requireNonNull(parentProvenance, "parentProvenance");
            if (!digest(contentSha256, "contentSha256").equals(parentProvenance.outputSha256())) {
                throw new IllegalArgumentException("derived parent provenance must match its exact output digest");
            }
            return new DerivedLicenseParent(attestationId, artifactId, artifactVersion, contentSha256,
                    AttestationOrigin.DERIVED_LICENSE, parentExpiresAt, parentProvenance.bindingSha256(),
                    parentProvenance.requiredAttribution(), parentProvenance.allowedProcessingPurposes(), null);
        }

        private static Set<String> normalizedPurposes(Set<String> values) {
            Objects.requireNonNull(values, "allowedProcessingPurposes");
            if (values.isEmpty() || values.size() > 32) {
                throw new IllegalArgumentException("allowedProcessingPurposes must contain 1 to 32 exact purposes");
            }
            java.util.TreeSet<String> out = new java.util.TreeSet<>();
            for (String value : values) {
                String purpose = required(value, "allowedProcessingPurposes", 255).toLowerCase(Locale.ROOT);
                if (!purpose.matches("[a-z][a-z0-9._:-]{0,254}") || purpose.contains("*")) {
                    throw new IllegalArgumentException("allowedProcessingPurposes must be exact purpose identifiers");
                }
                if (!out.add(purpose)) throw new IllegalArgumentException("allowedProcessingPurposes contains duplicates");
            }
            return Set.copyOf(out);
        }

        /** Canonical exact reference copied into derived-output lineage. */
        public String artifactVersionRef() {
            return artifactId + "@" + artifactVersion + "#sha256:" + contentSha256;
        }
    }

    /** Immutable transform and license conditions recorded for a specific derived output. */
    public record DerivedLicenseProvenance(
            String outputSha256,
            List<DerivedLicenseParent> parents,
            String transformOperation,
            String profile,
            String engine,
            String engineVersion,
            String parametersJson,
            String provenanceRef,
            String provenanceSha256,
            String requiredAttribution,
            Set<String> allowedProcessingPurposes) {
        public DerivedLicenseProvenance {
            outputSha256 = digest(outputSha256, "outputSha256");
            Objects.requireNonNull(parents, "parents");
            if (parents.isEmpty() || parents.size() > 32) {
                throw new IllegalArgumentException("derived license must cite 1 to 32 content-contributing parents");
            }
            parents = List.copyOf(parents);
            Set<String> parentIds = new java.util.HashSet<>();
            for (DerivedLicenseParent parent : parents) {
                if (!parentIds.add(parent.attestationId())) {
                    throw new IllegalArgumentException("derived license parents must be unique");
                }
            }
            transformOperation = required(transformOperation, "transformOperation", 255).toLowerCase(Locale.ROOT);
            profile = required(profile, "profile", 255);
            engine = required(engine, "engine", 255);
            engineVersion = required(engineVersion, "engineVersion", 128);
            parametersJson = required(parametersJson, "parametersJson", 32_000);
            provenanceRef = required(provenanceRef, "provenanceRef", 512);
            provenanceSha256 = digest(provenanceSha256, "provenanceSha256");
            String parametersSha = sha256(parametersJson);
            if (!provenanceSha256.equals(parametersSha) || !provenanceRef.equals("sha256:" + parametersSha)) {
                throw new IllegalArgumentException("derived transform provenance reference must bind its exact parameters");
            }
            requiredAttribution = optional(requiredAttribution, "requiredAttribution", 8_000);
            allowedProcessingPurposes = normalizedPurposes(allowedProcessingPurposes);
            if (!allowedProcessingPurposes.contains(transformOperation)) {
                throw new IllegalArgumentException("derived transform operation must be allowed by every parent license");
            }
            Set<String> intersection = null;
            java.util.TreeSet<String> attribution = new java.util.TreeSet<>();
            for (DerivedLicenseParent parent : parents) {
                if (parent.requiredAttribution() != null
                        && !parent.requiredAttribution().isBlank()
                        && !parent.requiredAttribution().equals("Attribution not required")) {
                    attribution.add(parent.requiredAttribution());
                }
                if (intersection == null) {
                    intersection = new java.util.TreeSet<>(parent.allowedProcessingPurposes());
                } else {
                    intersection.retainAll(parent.allowedProcessingPurposes());
                }
            }
            Set<String> expectedPurposes = intersection == null ? Set.of() : Set.copyOf(intersection);
            if (expectedPurposes.isEmpty() || !expectedPurposes.containsAll(allowedProcessingPurposes)) {
                throw new IllegalArgumentException(
                        "derived processing purposes must be a nonempty subset of the parent intersection");
            }
            String expectedAttribution = String.join("\n", attribution);
            if (!expectedAttribution.equals(requiredAttribution)) {
                throw new IllegalArgumentException("derived license must preserve every parent attribution condition");
            }
        }

        private static Set<String> normalizedPurposes(Set<String> values) {
            Objects.requireNonNull(values, "allowedProcessingPurposes");
            if (values.isEmpty() || values.size() > 32) {
                throw new IllegalArgumentException("allowedProcessingPurposes must contain 1 to 32 exact purposes");
            }
            java.util.TreeSet<String> out = new java.util.TreeSet<>();
            for (String value : values) {
                String purpose = required(value, "allowedProcessingPurposes", 255).toLowerCase(Locale.ROOT);
                if (!purpose.matches("[a-z][a-z0-9._:-]{0,254}") || purpose.contains("*")) {
                    throw new IllegalArgumentException("allowedProcessingPurposes must be exact purpose identifiers");
                }
                if (!out.add(purpose)) throw new IllegalArgumentException("allowedProcessingPurposes contains duplicates");
            }
            return Set.copyOf(out);
        }

        private static String sha256(String value) {
            try {
                byte[] bytes = java.security.MessageDigest.getInstance("SHA-256")
                        .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                return java.util.HexFormat.of().formatHex(bytes);
            } catch (java.security.NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("SHA-256 is unavailable", impossible);
            }
        }

        /** Stable semantic digest binding this output, every exact parent reference, transform, and terms. */
        public String bindingSha256() {
            List<String> fields = new ArrayList<>(List.of(outputSha256));
            parents.stream().sorted(java.util.Comparator.comparing(DerivedLicenseParent::attestationId))
                    .forEach(parent -> fields.addAll(List.of(parent.attestationId(), parent.artifactId(),
                            parent.artifactVersion(), parent.contentSha256(), parent.origin().name(),
                            parent.parentExpiresAt().toString(), parent.parentProvenanceSha256(),
                            parent.requiredAttribution(),
                            String.join("\n", parent.allowedProcessingPurposes().stream().sorted().toList()))));
            fields.addAll(List.of(transformOperation, profile, engine, engineVersion, parametersJson,
                    provenanceRef, provenanceSha256, requiredAttribution,
                    String.join("\n", allowedProcessingPurposes.stream().sorted().toList())));
            return semanticSha256(fields);
        }
    }

    private static Set<String> normalizedPurposes(Set<String> values) {
        Objects.requireNonNull(values, "allowedProcessingPurposes");
        if (values.isEmpty() || values.size() > 32) {
            throw new IllegalArgumentException("allowedProcessingPurposes must contain 1 to 32 exact purposes");
        }
        java.util.TreeSet<String> out = new java.util.TreeSet<>();
        for (String value : values) {
            String purpose = required(value, "allowedProcessingPurposes", 255).toLowerCase(Locale.ROOT);
            if (!purpose.matches("[a-z][a-z0-9._:-]{0,254}") || purpose.contains("*")) {
                throw new IllegalArgumentException("allowedProcessingPurposes must be exact purpose identifiers");
            }
            if (!out.add(purpose)) throw new IllegalArgumentException("allowedProcessingPurposes contains duplicates");
        }
        return Set.copyOf(out);
    }

    private static String semanticSha256(List<String> fields) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            for (String field : fields) {
                byte[] bytes = Objects.requireNonNull(field, "semantic field").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                digest.update(java.nio.ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    /** Internal workload registration assembled after an exact durable derived artifact is published. */
    public record DerivedLicenseRegistration(
            String artifactId,
            String artifactVersion,
            String contentSha256,
            Instant expiresAt,
            DerivedLicenseProvenance provenance) {
        public DerivedLicenseRegistration {
            artifactId = required(artifactId, "artifactId");
            artifactVersion = requireCanonicalVersionId(artifactVersion);
            contentSha256 = digest(contentSha256, "contentSha256");
            Objects.requireNonNull(expiresAt, "expiresAt");
            Objects.requireNonNull(provenance, "provenance");
            if (!contentSha256.equals(provenance.outputSha256())) {
                throw new IllegalArgumentException("derived provenance does not match the exact output digest");
            }
        }
    }

    /** Fully resolved data from the trusted server-side catalog; no HTTP caller can supply these fields. */
    public record VerifiedLicenseRegistration(
            String artifactId,
            String artifactVersion,
            String contentSha256,
            Instant expiresAt,
            VerifiedLicenseProvenance provenance) {
        public VerifiedLicenseRegistration {
            artifactId = required(artifactId, "artifactId");
            artifactVersion = requireCanonicalVersionId(artifactVersion);
            contentSha256 = digest(contentSha256, "contentSha256");
            Objects.requireNonNull(expiresAt, "expiresAt");
            Objects.requireNonNull(provenance, "provenance");
            if (!contentSha256.equals(provenance.preparedArtifactSha256())) {
                throw new IllegalArgumentException("catalog prepared digest does not match the artifact digest");
            }
        }
    }

    /** A different principal's confirmation of one attestation. */
    public record Confirmation(String confirmingPrincipalId, Instant confirmedAt, String note) {
        public Confirmation {
            confirmingPrincipalId = required(confirmingPrincipalId, "confirmingPrincipalId");
            Objects.requireNonNull(confirmedAt, "confirmedAt");
            note = optional(note, "note", MAX_BASIS_LENGTH);
        }
    }

    /** Who ended the statement, when and why. */
    public record Revocation(String revokedByPrincipalId, Instant revokedAt, String reason) {
        public Revocation {
            revokedByPrincipalId = required(revokedByPrincipalId, "revokedByPrincipalId");
            Objects.requireNonNull(revokedAt, "revokedAt");
            reason = required(reason, "reason", MAX_BASIS_LENGTH);
        }
    }

    /** One attestation with its (at most one) confirmation and (at most one) revocation. */
    public record AttestationRecord(Attestation attestation, Confirmation confirmation, Revocation revocation) {
        public AttestationRecord {
            Objects.requireNonNull(attestation, "attestation");
        }

        public Status statusAt(Instant now) {
            if (revocation != null) return Status.REVOKED;
            if (attestation.expiredAt(now)) return Status.EXPIRED;
            if (confirmation != null) return Status.CONFIRMED;
            return attestation.needsSecondPersonConfirmation()
                    ? Status.PENDING_CONFIRMATION : Status.NOT_REQUIRED_TO_CONFIRM;
        }

        /** True when this record is currently sufficient for {@code scope} (kind, scope, revocation, expiry, confirmation). */
        public boolean admits(Scope scope, Instant now) {
            if (revocation != null || attestation.expiredAt(now)) return false;
            if (!attestation.scopes().contains(scope) || !scope.acceptedKinds().contains(attestation.statementKind())) {
                return false;
            }
            if (!scope.requiresSecondPersonConfirmation()) return true;
            return confirmation != null
                    && !confirmation.confirmingPrincipalId().equals(attestation.attestingPrincipalId());
        }
    }

    /** Exact lookup identity. The opaque artifact version ID and digest from its real record are separate. */
    public record ResolutionRequest(
            String tenantId, String artifactId, String artifactVersion, String contentSha256, Scope scope,
            String purpose) {
        public ResolutionRequest {
            tenantId = required(tenantId, "tenantId");
            artifactId = required(artifactId, "artifactId");
            artifactVersion = requireCanonicalVersionId(artifactVersion);
            contentSha256 = digest(contentSha256, "contentSha256");
            Objects.requireNonNull(scope, "scope");
            purpose = purpose == null ? "" : purpose.strip().toLowerCase(Locale.ROOT);
            if (!purpose.isEmpty() && !purpose.matches("[a-z][a-z0-9._:-]{0,254}")) {
                throw new IllegalArgumentException("purpose must be an exact purpose identifier");
            }
        }

        /** Existing callers remain source-compatible; licensed records require an explicit purpose to admit. */
        public ResolutionRequest(
                String tenantId, String artifactId, String artifactVersion, String contentSha256, Scope scope) {
            this(tenantId, artifactId, artifactVersion, contentSha256, scope, "");
        }
    }

    static String requireCanonicalVersionId(String value) {
        return MediaRuntimeContracts.requireOpaqueArtifactVersionId(value);
    }

    /**
     * Resolver output. {@code attestationIds} lists the records that admitted the request (ADMITTED only) so
     * downstream evidence can cite them; reasons are explanatory and never evidence by themselves.
     */
    public record Resolution(Verdict verdict, Set<Reason> reasons, List<String> attestationIds, String resolverId) {
        public Resolution {
            Objects.requireNonNull(verdict, "verdict");
            reasons = reasons == null ? Set.of() : Set.copyOf(new LinkedHashSet<>(reasons));
            attestationIds = attestationIds == null ? List.of() : List.copyOf(attestationIds);
            resolverId = required(resolverId, "resolverId");
            if ((verdict == Verdict.ADMITTED) == attestationIds.isEmpty()) {
                throw new IllegalArgumentException("ADMITTED requires, and only ADMITTED carries, attestation ids");
            }
        }

        public boolean admitted() { return verdict == Verdict.ADMITTED; }

        public static Resolution unavailable(String resolverId) {
            return new Resolution(Verdict.UNAVAILABLE, Set.of(Reason.AUTHORITY_UNAVAILABLE), List.of(), resolverId);
        }
    }

    /**
     * Injectable resolver port. Admission paths (speech-to-text, text-to-speech, vision, multimodal, delivery,
     * render) call {@link #resolve} with the exact artifact id, version and content digest and a {@link Scope};
     * anything other than {@link Verdict#ADMITTED} must be treated as not admitted (fail closed). Implementations
     * must never throw for an absent record: they return DENIED. An unconfigured authority returns UNAVAILABLE.
     */
    public interface RightsConsentResolver {
        String resolverId();

        boolean ready();

        Resolution resolve(ResolutionRequest request);

        /** Deadline-bound resolution for one synchronous optimizer operation; unsupported resolvers fail closed. */
        default Resolution resolve(ResolutionRequest request, MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound rights resolution is not supported");
        }

        /**
         * Exact catalogue provenance for the verified-license records that admitted this request, if available.
         * Human declarations and resolvers that do not expose immutable record metadata return an empty list.
         */
        default List<VerifiedLicenseProvenance> verifiedLicenseProvenance(
                ResolutionRequest request, Resolution resolution) {
            return List.of();
        }

        /**
         * Current exact derived output provenance for a source-use binding. Implementations must
         * revalidate every parent for the requested purpose and reject stale or revoked lineage.
         */
        default Optional<DerivedLicenseProvenance> currentDerivedLicenseProvenance(
                ResolutionRequest request, String attestationId) {
            return Optional.empty();
        }

        /** Exact catalog record referenced by a licensed source-use binding, if it is still current. */
        default Optional<VerifiedLicenseProvenance> verifiedLicenseProvenanceByAttestation(
                String tenantId, String attestationId) {
            return Optional.empty();
        }

        default List<VerifiedLicenseProvenance> verifiedLicenseProvenance(
                ResolutionRequest request, Resolution resolution, MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound rights provenance read is not supported");
        }

        /** A resolver that admits nothing; the fail-closed default when no authority is configured. */
        static RightsConsentResolver unavailable() {
            return new RightsConsentResolver() {
                @Override public String resolverId() { return "media-rights-consent-unconfigured"; }
                @Override public boolean ready() { return false; }
                @Override public Resolution resolve(ResolutionRequest request) {
                    return Resolution.unavailable(resolverId());
                }
            };
        }
    }

    public enum ConfirmResult { CONFIRMED, NOT_FOUND, SELF_CONFIRMATION, ALREADY_CONFIRMED, REVOKED }

    public enum RevokeResult { REVOKED, NOT_FOUND, ALREADY_REVOKED }

    /** Append-only durable store. Implementations enforce one confirmation and one revocation per attestation. */
    public interface AttestationStore extends AutoCloseable {
        String storeId();

        boolean ready();

        /** Appends a new attestation; an existing id is {@link IllegalStateException} (never overwritten). */
        void append(Attestation attestation);

        /** Deadline-bound append; unsupported durable stores fail closed for bounded operations. */
        default void append(Attestation attestation, MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound rights record append is not supported");
        }

        Optional<AttestationRecord> find(String tenantId, String attestationId);

        default Optional<AttestationRecord> find(String tenantId, String attestationId,
                                                 MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound rights record read is not supported");
        }

        /** Every record for the artifact across all versions (oldest first), including revoked and expired. */
        List<AttestationRecord> listForArtifact(String tenantId, String artifactId);

        default List<AttestationRecord> listForArtifact(String tenantId, String artifactId,
                                                       MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound rights artifact read is not supported");
        }

        /** Atomic: refuses self-confirmation, a revoked attestation and a second confirmation. */
        ConfirmResult confirm(String tenantId, String attestationId, Confirmation confirmation);

        RevokeResult revoke(String tenantId, String attestationId, Revocation revocation);

        @Override default void close() { }
    }

    /**
     * ServiceLoader SPI for durable attestation stores. {@link #createDevOnly} serves an explicitly enabled
     * DEV_ONLY lane; {@link #createCanonical} serves the canonical runtime composition when the operator selects
     * the factory by id (for example {@code MEDIA_RIGHTS_AUTHORITY=postgresql}). A factory implements the one it
     * supports; the other refuses, so a DEV_ONLY factory can never be selected canonically or vice versa.
     */
    public interface AttestationStoreFactory {
        String factoryId();

        default AttestationStore createDevOnly(Map<String, String> environment) {
            throw new UnsupportedOperationException("factory " + factoryId() + " has no DEV_ONLY store");
        }

        /** A production-capable store over the canonical runtime persistence; unconfigured storage is not ready. */
        default AttestationStore createCanonical(Map<String, String> environment) {
            throw new UnsupportedOperationException("factory " + factoryId() + " has no canonical store");
        }
    }

    /**
     * Which authenticated identities may create, confirm or revoke statements. A statement is only as strong as
     * the identity behind it, so production-like profiles accept an identity-provider backed principal only
     * ({@link MediaVerifiedIdentityContracts.AssuranceSource#OIDC_VERIFIED}); DEV-issued, shared-secret,
     * bootstrap and unspecified identities may act only in non-production profiles.
     */
    public enum AssurancePolicy {
        /** Non-production profiles (dev, local, test, ci): any transport-authenticated principal. */
        ANY_AUTHENTICATED,
        /** Production-like profiles: only an OIDC identity-provider verified principal. */
        OIDC_VERIFIED_ONLY;

        public static AssurancePolicy forProfile(String profile) {
            return MediaDeploymentProfiles.productionLike(profile) ? OIDC_VERIFIED_ONLY : ANY_AUTHENTICATED;
        }

        public boolean permits(MediaVerifiedIdentityContracts.AssuranceSource assurance) {
            return this == ANY_AUTHENTICATED || assurance != null && assurance.idpVerified();
        }
    }

    static String required(String value, String field) { return required(value, field, 512); }

    static String required(String value, String field, int max) {
        Objects.requireNonNull(value, field);
        if (value.isBlank() || !value.equals(value.strip()) || value.length() > max
                || value.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n')) {
            throw new IllegalArgumentException(field + " must be bounded, nonblank and without outer whitespace");
        }
        return value;
    }

    static String optional(String value, String field) { return optional(value, field, 512); }

    static String optional(String value, String field, int max) {
        if (value == null || value.isEmpty()) return "";
        return required(value, field, max);
    }

    static String digest(String value, String field) {
        String normalized = required(value, field).toLowerCase(Locale.ROOT);
        if (!normalized.matches("[0-9a-f]{64}")) throw new IllegalArgumentException(field + " must be a SHA-256 digest");
        return normalized;
    }

    static String httpsUrl(String value, String field) {
        String url = required(value, field, 2048);
        try {
            java.net.URI uri = java.net.URI.create(url);
            if (!"https".equals(uri.getScheme()) || uri.getHost() == null
                    || uri.getUserInfo() != null || uri.getFragment() != null || !uri.toASCIIString().equals(url)) {
                throw new IllegalArgumentException(field + " must be an exact HTTPS URL");
            }
            return url;
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(field + " must be an exact HTTPS URL", invalid);
        }
    }
}
