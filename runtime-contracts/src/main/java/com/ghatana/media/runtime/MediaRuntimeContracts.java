package com.ghatana.media.runtime;

import java.time.Duration;
import java.time.Instant;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Service-owned artifact, governance, consent, upload, job, stream, and provider contracts for Media Runtime.
 *
 * @doc.type class
 * @doc.purpose Provide Media Runtime Contracts behavior
 * @doc.layer product
 * @doc.pattern Component
 */
public final class MediaRuntimeContracts {
    /** Versioned pre-FFmpeg intent protocol stamped on new canonical local-render attempts. */
    public static final String LOCAL_RENDER_DISPATCH_PROTOCOL_REF =
            "media.recorder.local-render-dispatch.v1";
    /** Product-defined maximum upload/artifact size; deployments may configure a lower limit. */
    public static final long MAX_ARTIFACT_SIZE_BYTES = 2L * 1024 * 1024 * 1024;
    /** Largest artifact metadata value accepted by the historical 1 TiB read contract. */
    public static final long MAX_ARTIFACT_READBACK_SIZE_BYTES = 1L * 1024 * 1024 * 1024 * 1024;

    private MediaRuntimeContracts() { }

    /** A compare-and-set conflict caused by a newer concurrent job transition. */
    public static final class MediaJobStoreConflictException extends IllegalStateException {
        public MediaJobStoreConflictException(String message) { super(message); }
    }

    /** The durable job-list read is unavailable; no read observation was produced. */
    public static final class MediaJobListUnavailableException extends RuntimeException {
        public MediaJobListUnavailableException(String message, Throwable cause) { super(message, cause); }
    }

    /** Finalization was fenced because the job processing deadline elapsed before durable commit. */
    public static final class MediaJobFinalizationDeadlineExceededException extends IllegalStateException {
        public MediaJobFinalizationDeadlineExceededException(String message) { super(message); }
        public MediaJobFinalizationDeadlineExceededException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public enum UploadStatus { OPEN, FINALIZING, COMPLETED, ABORTED, EXPIRED }
    public enum ArtifactScanVerdict { CLEAN, REJECT, UNAVAILABLE }
    /** Logical job outcome and observation; OUTCOME_UNKNOWN is never a replay or failure signal. */
    public enum JobStatus { ACCEPTED, RUNNING, OUTCOME_UNKNOWN, COMPLETED, FAILED, CANCELLED }
    public enum CancellationOutcome { CONFIRMED, REQUESTED_UNCONFIRMED, UNSUPPORTED }
    public enum JobType { TRANSCODE, SPEECH_TO_TEXT, TEXT_TO_SPEECH, VISION, MULTIMODAL, RENDER }
    public enum AttemptExecutionKind { PROVIDER, LOCAL_RENDER }
    public enum JobAttemptStatus { DISPATCH_INTENT, DISPATCHED, RUNNING, COMPLETED, FAILED, OUTCOME_UNKNOWN }
    public enum StreamKind { AUDIO, VIDEO, MULTIMODAL }
    /** Per-frame modality within one globally sequenced MULTIMODAL stream. */
    public enum StreamFrameModality { AUDIO, VIDEO }
    public enum StreamState { OPEN, CONNECTED, DEGRADED, DRAINING, CLOSED, FAILED }
    public enum ProcessingBoundary { LOCAL, EXTERNAL }
    public enum ProviderDataRetention { UNKNOWN, NONE, TRANSIENT, PERSISTENT }
    public enum ResultClassification { SENSITIVE, DEIDENTIFIED }
    public enum DataClassification {
        PUBLIC, INTERNAL, CONFIDENTIAL, RESTRICTED;

        public boolean isAtLeast(DataClassification floor) {
            return ordinal() >= java.util.Objects.requireNonNull(floor, "floor").ordinal();
        }
    }
    public enum BiometricSensitivity { NONE, DERIVED, TEMPLATE }
    public enum AutomationRisk { ASSISTIVE, DECISION_SUPPORT, CONSEQUENTIAL }

    /**
     * Privacy/purpose envelope requested for media processing or streaming. This is intent, not
     * authority: an external provider must enforce the intersection of this request and the
     * permissions returned by a verified {@link ConsentDecision}.
     */
    public record MediaGovernanceContext(
            String consentId,
            String purpose,
            DataClassification classification,
            String residency,
            Set<String> allowedRegions,
            boolean externalProcessingAllowed,
            String retentionPolicy,
            boolean providerRetentionAllowed,
            boolean biometricProcessingAllowed,
            String biometricProcessingBasis,
            BiometricSensitivity biometricSensitivity,
            AutomationRisk automationRisk) {
        public MediaGovernanceContext {
            consentId = optional(consentId);
            purpose = normalizedRequired(purpose, "purpose");
            classification = classification == null ? DataClassification.INTERNAL : classification;
            residency = normalizedRequired(residency, "residency");
            allowedRegions = normalizedSet(allowedRegions);
            retentionPolicy = normalizedRequired(retentionPolicy, "retentionPolicy");
            biometricProcessingBasis = optional(biometricProcessingBasis);
            biometricSensitivity = biometricSensitivity == null
                    ? BiometricSensitivity.NONE : biometricSensitivity;
            automationRisk = automationRisk == null ? AutomationRisk.ASSISTIVE : automationRisk;
            if (biometricProcessingAllowed && biometricProcessingBasis.isBlank()) {
                throw new IllegalArgumentException(
                        "biometricProcessingBasis is required when biometric processing is allowed");
            }
            if (biometricProcessingAllowed && "service-default".equalsIgnoreCase(retentionPolicy)) {
                throw new IllegalArgumentException(
                        "explicit biometric retentionPolicy is required when biometric processing is allowed");
            }
            if (!biometricProcessingAllowed && biometricSensitivity != BiometricSensitivity.NONE) {
                throw new IllegalArgumentException(
                        "biometricSensitivity requires biometric processing permission");
            }
        }

        /** Compatibility constructor with conservative retention and classification defaults. */
        public MediaGovernanceContext(
                String consentId,
                String purpose,
                String residency,
                Set<String> allowedRegions,
                boolean externalProcessingAllowed,
                boolean biometricProcessingAllowed) {
            this(consentId, purpose, DataClassification.RESTRICTED, residency, allowedRegions,
                    externalProcessingAllowed, "service-default", false,
                    biometricProcessingAllowed,
                    biometricProcessingAllowed ? "explicit-consent" : "",
                    biometricProcessingAllowed ? BiometricSensitivity.DERIVED : BiometricSensitivity.NONE,
                    AutomationRisk.ASSISTIVE);
        }

        public static MediaGovernanceContext compatibilityDefault() {
            return new MediaGovernanceContext(
                    "", "unspecified", DataClassification.INTERNAL, "unspecified", Set.of(),
                    false, "service-default", false, false, "",
                    BiometricSensitivity.NONE, AutomationRisk.ASSISTIVE);
        }

        public boolean permitsRegion(String region) {
            String normalized = optional(region).toLowerCase(Locale.ROOT);
            return !normalized.isBlank() && (allowedRegions.contains("*") || allowedRegions.contains(normalized));
        }

        /** Derived data may preserve or raise, but never silently lower, its source floor. */
        public boolean permitsDerivedClassification(DataClassification derived) {
            return java.util.Objects.requireNonNull(derived, "derived").isAtLeast(classification);
        }
    }

    /**
     * Authenticated, revocation-aware consent outcome supplied by a real authority. Permission
     * fields are authority-owned; callers cannot widen them through {@link MediaGovernanceContext}.
     */
    public record ConsentDecision(
            boolean verified,
            String authorityId,
            String consentId,
            Instant verifiedAt,
            Instant expiresAt,
            Set<String> allowedPurposes,
            Set<String> allowedRegions,
            boolean externalProcessingAllowed,
            boolean biometricProcessingAllowed,
            Set<ProviderDataRetention> allowedProviderRetention) {
        public ConsentDecision {
            authorityId = optional(authorityId);
            consentId = optional(consentId);
            verifiedAt = verifiedAt == null ? Instant.EPOCH : verifiedAt;
            allowedPurposes = normalizedSet(allowedPurposes);
            allowedRegions = normalizedSet(allowedRegions);
            allowedProviderRetention = Set.copyOf(allowedProviderRetention == null
                    ? Set.of() : allowedProviderRetention);
            if (verified && (authorityId.isBlank() || consentId.isBlank())) {
                throw new IllegalArgumentException("verified consent requires authorityId and consentId");
            }
            if (verified && expiresAt != null && !expiresAt.isAfter(verifiedAt)) {
                throw new IllegalArgumentException("consent expiresAt must be after verifiedAt");
            }
        }

        /**
         * Compatibility bridge for authorities that have not yet published retention rights.
         * Such authorities can affirm no provider retention, but cannot authorize a retaining
         * provider by relying on caller-supplied governance intent.
         */
        public ConsentDecision(
                boolean verified,
                String authorityId,
                String consentId,
                Instant verifiedAt,
                Instant expiresAt,
                Set<String> allowedPurposes,
                Set<String> allowedRegions,
                boolean externalProcessingAllowed,
                boolean biometricProcessingAllowed) {
            this(verified, authorityId, consentId, verifiedAt, expiresAt,
                    allowedPurposes, allowedRegions, externalProcessingAllowed,
                    biometricProcessingAllowed, Set.of(ProviderDataRetention.NONE));
        }

        /** Compatibility bridge; intentionally grants no processing rights. */
        public ConsentDecision(
                boolean verified,
                String authorityId,
                String consentId,
                Instant verifiedAt,
                Instant expiresAt) {
            this(verified, authorityId, consentId, verifiedAt, expiresAt,
                    Set.of(), Set.of(), false, false);
        }

        public static ConsentDecision unverified() {
            return new ConsentDecision(
                    false, "", "", Instant.EPOCH, null,
                    Set.of(), Set.of(), false, false);
        }

        public boolean activeAt(Instant instant) {
            return verified && (expiresAt == null || expiresAt.isAfter(instant));
        }

        public boolean permitsPurpose(String purpose) {
            String normalized = optional(purpose).toLowerCase(Locale.ROOT);
            return !normalized.isBlank()
                    && (allowedPurposes.contains("*") || allowedPurposes.contains(normalized));
        }

        public boolean permitsRegion(String region) {
            String normalized = optional(region).toLowerCase(Locale.ROOT);
            return !normalized.isBlank()
                    && (allowedRegions.contains("*") || allowedRegions.contains(normalized));
        }

        public boolean permitsProviderRetention(ProviderDataRetention retention) {
            return retention != null && allowedProviderRetention.contains(retention);
        }
    }

    /** Provider boundary for authoritative, revocation-aware consent verification. */
    public interface MediaConsentAuthority extends AutoCloseable {
        String authorityId();
        ConsentDecision verify(
                String tenantId,
                String principalId,
                MediaGovernanceContext governance,
                String operation);
        boolean ready();
        boolean productionEligible();
        @Override default void close() { }
    }

    /**
     * Semantic de-identification request. Sensitive source text is passed only to the selected
     * provider and is never part of redaction provenance. The caller must still obey the request's
     * classification, residency, consent, and retention policy.
     */
    public record SemanticRedactionRequest(
            String tenantId,
            String principalId,
            String correlationId,
            String sourceText,
            String language,
            MediaGovernanceContext governanceContext) {
        public SemanticRedactionRequest {
            tenantId = required(tenantId, "tenantId");
            principalId = required(principalId, "principalId");
            correlationId = required(correlationId, "correlationId");
            sourceText = required(sourceText, "sourceText");
            language = optional(language);
            governanceContext = governanceContext == null
                    ? MediaGovernanceContext.compatibilityDefault() : governanceContext;
        }
    }

    /**
     * Proven de-identification outcome. A result can be promoted only when {@code safeForPromotion}
     * is true and the provider explicitly classifies it as {@link ResultClassification#DEIDENTIFIED}.
     */
    public record SemanticRedactionResult(
            String redactedText,
            ResultClassification classification,
            boolean safeForPromotion,
            String providerId,
            String policyVersion,
            Set<String> redactionCategories,
            Instant evaluatedAt,
            Map<String, Object> provenance) {
        public SemanticRedactionResult {
            redactedText = required(redactedText, "redactedText");
            classification = java.util.Objects.requireNonNull(classification, "classification");
            providerId = required(providerId, "providerId");
            policyVersion = required(policyVersion, "policyVersion");
            redactionCategories = normalizedSet(redactionCategories);
            evaluatedAt = evaluatedAt == null ? Instant.now() : evaluatedAt;
            provenance = Map.copyOf(provenance == null ? Map.of() : provenance);
            if (safeForPromotion && classification != ResultClassification.DEIDENTIFIED) {
                throw new IllegalArgumentException(
                        "safeForPromotion requires DEIDENTIFIED classification");
            }
        }
    }

    /**
     * Provider-neutral semantic redaction SPI. Production promotion must never substitute a
     * structural key filter, regex-only helper, or caller assertion for this provider decision.
     */
    public interface MediaSemanticRedactionProvider extends AutoCloseable {
        String providerId();
        boolean ready();
        boolean productionEligible();
        ProcessingBoundary processingBoundary();
        default String processingRegion() { return "unspecified"; }
        default ProviderDataRetention providerDataRetention() { return ProviderDataRetention.UNKNOWN; }
        CompletableFuture<SemanticRedactionResult> redact(SemanticRedactionRequest request);
        @Override default void close() { }
    }

    public record UploadRequest(
            String tenantId,
            String principalId,
            String fileName,
            String contentType,
            long expectedSizeBytes,
            String expectedSha256,
            String classification,
            Duration retention,
            Map<String, Object> metadata,
            Instant absoluteExpiresAt) {
        public UploadRequest {
            tenantId = required(tenantId, "tenantId");
            principalId = required(principalId, "principalId");
            fileName = required(fileName, "fileName");
            contentType = required(contentType, "contentType");
            if (expectedSizeBytes < 1) throw new IllegalArgumentException("expectedSizeBytes must be positive");
            expectedSha256 = requireSha256(expectedSha256);
            String requestedClassification = required(classification, "classification");
            if (!requestedClassification.equals(classification)
                    || !java.util.Set.of("PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED")
                            .contains(requestedClassification)) {
                throw new IllegalArgumentException(
                        "classification must be PUBLIC, INTERNAL, CONFIDENTIAL, or RESTRICTED");
            }
            classification = requestedClassification;
            if (retention == null || retention.isZero() || retention.isNegative()
                    || retention.compareTo(Duration.ofDays(3_650)) > 0) {
                throw new IllegalArgumentException("retention must be between 1 ms and 3650 days");
            }
            if (retention.getNano() % 1_000_000 != 0) {
                throw new IllegalArgumentException("retention must use millisecond precision");
            }
            if (absoluteExpiresAt != null
                    && !absoluteExpiresAt.equals(Instant.ofEpochMilli(absoluteExpiresAt.toEpochMilli()))) {
                throw new IllegalArgumentException("absoluteExpiresAt must use millisecond precision");
            }
            metadata = immutableJsonObject(metadata == null ? Map.of() : metadata);
        }

        /** Compatibility constructor for upload requests without a fixed absolute expiry. */
        public UploadRequest(
                String tenantId, String principalId, String fileName, String contentType,
                long expectedSizeBytes, String expectedSha256, String classification,
                Duration retention, Map<String, Object> metadata) {
            this(tenantId, principalId, fileName, contentType, expectedSizeBytes, expectedSha256,
                    classification, retention, metadata, null);
        }

        @Override
        public Map<String, Object> metadata() {
            return immutableJsonObject(metadata);
        }

        public String purpose() { return metadataPurpose(metadata); }
    }

    /**
     * Owner-validated parent context for DEV_ONLY live-session output staging and paired publication.
     * The launcher mints this from its current live-session map entry after checking the exact authenticated
     * tenant, principal, session, and consent source. Workspace attribution is nullable for isolated synthetic
     * fixtures and, when present, is resolved from the exact consent artifact version.
     */
    public record LiveSessionOutputParent(
            String tenantId,
            String principalId,
            String sessionId,
            String consentArtifactId,
            String consentArtifactVersionId,
            String consentSha256,
            String consentScope,
            String workspaceId) {
        public LiveSessionOutputParent {
            tenantId = required(tenantId, "tenantId");
            principalId = required(principalId, "principalId");
            sessionId = required(sessionId, "sessionId");
            consentArtifactId = required(consentArtifactId, "consentArtifactId");
            consentArtifactVersionId = required(consentArtifactVersionId, "consentArtifactVersionId");
            consentSha256 = requireSha256(consentSha256);
            consentScope = required(consentScope, "consentScope");
            if (workspaceId != null && workspaceId.isBlank()) {
                throw new IllegalArgumentException("workspaceId must be nonblank when supplied");
            }
        }
    }

    public record UploadSession(
            String uploadId,
            String tenantId,
            String principalId,
            String fileName,
            String contentType,
            long expectedSizeBytes,
            String expectedSha256,
            String classification,
            Duration retention,
            Instant createdAt,
            Instant expiresAt,
            long bytesReceived,
            int nextChunkIndex,
            UploadStatus status,
            Map<String, Object> metadata) {
        public UploadSession {
            uploadId = required(uploadId, "uploadId");
            tenantId = required(tenantId, "tenantId");
            principalId = required(principalId, "principalId");
            fileName = required(fileName, "fileName");
            contentType = required(contentType, "contentType");
            expectedSha256 = requireSha256(expectedSha256);
            classification = required(classification, "classification");
            if (retention == null || retention.isZero() || retention.isNegative()
                    || retention.compareTo(Duration.ofDays(3_650)) > 0
                    || retention.getNano() % 1_000_000 != 0) {
                throw new IllegalArgumentException("retention must be between 1 ms and 3650 days at millisecond precision");
            }
            createdAt = createdAt == null ? Instant.now() : createdAt;
            expiresAt = java.util.Objects.requireNonNull(expiresAt, "expiresAt");
            if (bytesReceived < 0 || nextChunkIndex < 0) throw new IllegalArgumentException("upload progress must not be negative");
            status = java.util.Objects.requireNonNull(status, "status");
            metadata = Map.copyOf(metadata == null ? Map.of() : metadata);
        }

        public String purpose() { return metadataPurpose(metadata); }
    }

    /** Exact, immutable identity presented to a scanner after quarantine finalization. */
    public record QuarantinedArtifact(
            String tenantId, String principalId, String uploadId, String sha256,
            long sizeBytes, String contentType, String objectReference) {
        public QuarantinedArtifact {
            tenantId = required(tenantId, "tenantId");
            principalId = required(principalId, "principalId");
            uploadId = required(uploadId, "uploadId");
            sha256 = requireSha256(sha256);
            if (sizeBytes < 1) throw new IllegalArgumentException("sizeBytes must be positive");
            contentType = required(contentType, "contentType");
            objectReference = required(objectReference, "objectReference");
        }
    }

    /** Scanner attestation is bound to the exact quarantined bytes and expires at a fixed time. */
    public record ArtifactScanDecision(
            String scannerId, String scannerVersion, String policyId, String policyVersion,
            String tenantId, String principalId, String uploadId, String sourceSha256,
            long sizeBytes, String contentType, ArtifactScanVerdict verdict,
            Instant evaluatedAt, Instant expiresAt, ScanAttestationBinding attestation) {
        /** Additive: a decision without a signature binding is representable but never signed-admitted. */
        public ArtifactScanDecision(
                String scannerId, String scannerVersion, String policyId, String policyVersion,
                String tenantId, String principalId, String uploadId, String sourceSha256,
                long sizeBytes, String contentType, ArtifactScanVerdict verdict,
                Instant evaluatedAt, Instant expiresAt) {
            this(scannerId, scannerVersion, policyId, policyVersion, tenantId, principalId, uploadId,
                    sourceSha256, sizeBytes, contentType, verdict, evaluatedAt, expiresAt, null);
        }

        /** Returns a copy bound to the scanner's signed attestation. */
        public ArtifactScanDecision withAttestation(ScanAttestationBinding binding) {
            return new ArtifactScanDecision(scannerId, scannerVersion, policyId, policyVersion, tenantId,
                    principalId, uploadId, sourceSha256, sizeBytes, contentType, verdict, evaluatedAt,
                    expiresAt, binding);
        }

        public ArtifactScanDecision {
            scannerId = required(scannerId, "scannerId");
            scannerVersion = required(scannerVersion, "scannerVersion");
            policyId = required(policyId, "policyId");
            policyVersion = required(policyVersion, "policyVersion");
            tenantId = required(tenantId, "tenantId");
            principalId = required(principalId, "principalId");
            uploadId = required(uploadId, "uploadId");
            sourceSha256 = requireSha256(sourceSha256);
            if (sizeBytes < 1) throw new IllegalArgumentException("sizeBytes must be positive");
            contentType = required(contentType, "contentType");
            verdict = java.util.Objects.requireNonNull(verdict, "verdict");
            evaluatedAt = java.util.Objects.requireNonNull(evaluatedAt, "evaluatedAt");
            expiresAt = java.util.Objects.requireNonNull(expiresAt, "expiresAt");
            if (!expiresAt.isAfter(evaluatedAt)) throw new IllegalArgumentException("scan decision expiry must follow evaluation");
        }

        public boolean matches(QuarantinedArtifact artifact, Instant now) {
            return artifact != null && now != null && expiresAt.isAfter(now)
                    && tenantId.equals(artifact.tenantId()) && principalId.equals(artifact.principalId())
                    && uploadId.equals(artifact.uploadId()) && sourceSha256.equals(artifact.sha256())
                    && sizeBytes == artifact.sizeBytes() && contentType.equals(artifact.contentType());
        }

        /**
         * Release gate: only a present, unexpired, exact-identity CLEAN decision admits quarantined
         * bytes. An absent, stale, mismatched, REJECT or UNAVAILABLE decision keeps the artifact
         * quarantined. MIME/container-signature agreement is never an input to this decision.
         */
        public static boolean admitsRelease(ArtifactScanDecision decision, QuarantinedArtifact artifact, Instant now) {
            return decision != null && decision.verdict == ArtifactScanVerdict.CLEAN
                    && decision.matches(artifact, now);
        }

        /**
         * Signed release gate (MED-06): in addition to {@link #admitsRelease(ArtifactScanDecision,
         * QuarantinedArtifact, Instant)}, the decision must carry a signature binding and the injected
         * verifier must affirm it. A missing binding, missing verifier, verifier rejection or verifier
         * failure all keep the artifact quarantined (fail closed).
         */
        public static boolean admitsSignedRelease(
                ArtifactScanDecision decision, QuarantinedArtifact artifact, Instant now,
                ScanAttestationVerifier verifier) {
            if (verifier == null || !admitsRelease(decision, artifact, now) || decision.attestation() == null) {
                return false;
            }
            try {
                return verifier.verify(decision, decision.attestation(), now);
            } catch (RuntimeException failure) {
                return false;
            }
        }
    }

    /**
     * Reference to the scanner's signed attestation (TS provider {@code SignedScanAttestation}):
     * opaque attestation ref, signing algorithm/key id, base64url signature, and SHA-256 of the
     * canonical signed payload so a verifier can fetch/recompute exactly what was signed.
     */
    public record ScanAttestationBinding(
            String attestationRef, String algorithm, String keyId, String signature, String payloadSha256) {
        public ScanAttestationBinding {
            attestationRef = required(attestationRef, "attestationRef");
            algorithm = required(algorithm, "algorithm");
            keyId = required(keyId, "keyId");
            signature = required(signature, "signature");
            payloadSha256 = requireSha256(payloadSha256);
        }
    }

    /**
     * Host-injected verification hook. Implementations must check the signature against a trusted key
     * for {@code binding.keyId()}, that the signed payload hashes to {@code payloadSha256}, and that the
     * signed tenant/digest/size/verdict/expiry equal the decision. Contracts holds no key material.
     */
    @FunctionalInterface
    public interface ScanAttestationVerifier {
        boolean verify(ArtifactScanDecision decision, ScanAttestationBinding binding, Instant now);
    }

    public interface MediaArtifactScanner extends AutoCloseable {
        String scannerId();
        boolean ready();
        boolean productionEligible();
        ArtifactScanDecision scan(QuarantinedArtifact artifact);
        /** Deadline-aware readiness and scanning are opt-in; stores refuse before finalization when false. */
        default boolean supportsOperationDeadline() { return false; }
        default boolean ready(MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound scanner readiness is not supported");
        }
        default ArtifactScanDecision scan(QuarantinedArtifact artifact, MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound artifact scanning is not supported");
        }
        @Override default void close() { }
    }

    /**
     * Legacy digest-derived compatibility token. Canonical Media artifact identity is
     * {@link MediaArtifact#versionId()}, an opaque owner-issued value separate from this digest.
     */
    public record ArtifactVersion(String value) {
        public ArtifactVersion {
            value = required(value, "value");
            if (!value.matches("sha256:[0-9a-f]{64}")) {
                throw new IllegalArgumentException("artifact version must be sha256:<64 lowercase hex>");
            }
        }

        public static ArtifactVersion fromSha256(String sha256) {
            return new ArtifactVersion("sha256:" + requireSha256(sha256));
        }
    }

    public record MediaArtifact(
            String tenantId,
            String principalId,
            String artifactId,
            String versionId,
            String fileName,
            String contentType,
            long sizeBytes,
            String sha256,
            String objectReference,
            String classification,
            Instant createdAt,
            Instant expiresAt,
            Map<String, Object> metadata) {
        public MediaArtifact {
            tenantId = required(tenantId, "tenantId");
            principalId = required(principalId, "principalId");
            artifactId = required(artifactId, "artifactId");
            versionId = requireOpaqueArtifactVersionId(versionId);
            fileName = required(fileName, "fileName");
            contentType = required(contentType, "contentType");
            if (sizeBytes < 1) throw new IllegalArgumentException("sizeBytes must be positive");
            sha256 = requireSha256(sha256);
            objectReference = required(objectReference, "objectReference");
            classification = required(classification, "classification");
            createdAt = createdAt == null ? Instant.now() : createdAt;
            expiresAt = java.util.Objects.requireNonNull(expiresAt, "expiresAt");
            metadata = Map.copyOf(metadata == null ? Map.of() : metadata);
        }

        /** Compatibility constructor for existing in-memory and legacy callers. Persisted stores must supply their row's ID. */
        public MediaArtifact(
                String tenantId, String principalId, String artifactId, String fileName, String contentType,
                long sizeBytes, String sha256, String objectReference, String classification,
                Instant createdAt, Instant expiresAt, Map<String, Object> metadata) {
            this(tenantId, principalId, artifactId, issueVersionId(), fileName, contentType, sizeBytes, sha256,
                    objectReference, classification, createdAt, expiresAt, metadata);
        }

        /** Issues an opaque owner version ID. It is independent from the content digest. */
        public static String issueVersionId() {
            return "av1_" + java.util.UUID.randomUUID().toString().replace("-", "");
        }

        public String purpose() { return metadataPurpose(metadata); }

        /** Legacy digest-derived compatibility view; never use as the canonical {@code versionId}. */
        public ArtifactVersion version() { return ArtifactVersion.fromSha256(sha256); }
    }

    static String requireOpaqueArtifactVersionId(String value) {
        String versionId = required(value, "versionId");
        int length;
        try {
            length = java.nio.charset.StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .encode(java.nio.CharBuffer.wrap(versionId)).remaining();
        } catch (java.nio.charset.CharacterCodingException invalid) {
            throw new IllegalArgumentException("versionId must be valid UTF-8", invalid);
        }
        if (length > 128 || versionId.chars().anyMatch(Character::isISOControl)
                || versionId.matches("sha256:[0-9a-f]{64}") || versionId.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("versionId must be a bounded opaque non-digest identifier");
        }
        return versionId;
    }

    /** Receipt returned only after the complete content stream matches the immutable artifact version. */
    public record ArtifactContentReadReceipt(ArtifactVersion version, String sha256, long bytesCopied) {
        public ArtifactContentReadReceipt {
            version = java.util.Objects.requireNonNull(version, "version");
            sha256 = requireSha256(sha256);
            if (!version.equals(ArtifactVersion.fromSha256(sha256))) {
                throw new IllegalArgumentException("content receipt version must match its SHA-256");
            }
            if (bytesCopied < 1) throw new IllegalArgumentException("bytesCopied must be positive");
        }
    }

    /** Receipt for a range read; the digest covers the whole verified object, never just the slice. */
    public record ArtifactContentRangeReceipt(
            ArtifactVersion version, String sha256, long totalSize, long offset, long bytesCopied) {
        public ArtifactContentRangeReceipt {
            version = java.util.Objects.requireNonNull(version, "version");
            sha256 = requireSha256(sha256);
            if (!version.equals(ArtifactVersion.fromSha256(sha256))) {
                throw new IllegalArgumentException("range receipt version must match its SHA-256");
            }
            if (offset < 0 || bytesCopied < 1 || offset + bytesCopied > totalSize) {
                throw new IllegalArgumentException("range receipt must lie inside the verified object");
            }
        }
    }

    /** Narrow source-byte capability bound to the principal, artifact, and version of one admitted job. */
    @FunctionalInterface
    public interface MediaArtifactContentReader {
        /**
         * Copies the full source to a caller-owned staging sink under a hard byte ceiling.
         * The caller may use the staged bytes only after this method returns its integrity receipt.
         */
        ArtifactContentReadReceipt copyTo(java.io.OutputStream target, long maxBytes)
                throws java.io.IOException;
    }

    /** Provenance required to register a derived version without mutating its source. */
    public record ArtifactLineage(
            String tenantId, String sourceArtifactId, ArtifactVersion sourceVersion,
            String jobId, String profileId, String consentDecisionId,
            String rightsDecisionId, String policyVersion) {
        public ArtifactLineage {
            tenantId = required(tenantId, "tenantId");
            sourceArtifactId = required(sourceArtifactId, "sourceArtifactId");
            sourceVersion = java.util.Objects.requireNonNull(sourceVersion, "sourceVersion");
            jobId = required(jobId, "jobId");
            profileId = required(profileId, "profileId");
            consentDecisionId = required(consentDecisionId, "consentDecisionId");
            rightsDecisionId = required(rightsDecisionId, "rightsDecisionId");
            policyVersion = required(policyVersion, "policyVersion");
        }
    }

    public record ProcessingJobRequest(
            String requestId,
            String tenantId,
            String principalId,
            String correlationId,
            String artifactId,
            String expectedArtifactVersion,
            JobType jobType,
            String providerHint,
            Map<String, Object> parameters,
            MediaGovernanceContext governanceContext,
            String canonicalTargetOperationRef,
            Long canonicalTargetOperationVersion) {
        public ProcessingJobRequest {
            requestId = required(requestId, "requestId");
            tenantId = required(tenantId, "tenantId");
            principalId = required(principalId, "principalId");
            correlationId = required(correlationId, "correlationId");
            jobType = java.util.Objects.requireNonNull(jobType, "jobType");
            artifactId = optional(artifactId);
            if (artifactId.isBlank() && jobType != JobType.RENDER) {
                throw new IllegalArgumentException("artifactId is required except for a render job before output exists");
            }
            if (jobType == JobType.RENDER && !artifactId.isBlank()) {
                throw new IllegalArgumentException("render jobs cannot claim an output artifact before rendering");
            }
            if (expectedArtifactVersion == null) {
                expectedArtifactVersion = "";
            } else {
                expectedArtifactVersion = required(expectedArtifactVersion, "expectedArtifactVersion");
                new ArtifactVersion(expectedArtifactVersion);
            }
            providerHint = optional(providerHint);
            if (jobType == JobType.RENDER && !providerHint.isBlank()) {
                throw new IllegalArgumentException("render jobs do not select a provider");
            }
            parameters = immutableJsonObject(parameters == null ? Map.of() : parameters);
            governanceContext = governanceContext == null
                    ? MediaGovernanceContext.compatibilityDefault() : governanceContext;
            validateCanonicalTargetOperation(
                    jobType, canonicalTargetOperationRef, canonicalTargetOperationVersion);
        }

        /** Return a defensive snapshot; JSON arrays are copied because Java arrays remain mutable. */
        @Override
        public Map<String, Object> parameters() {
            return immutableJsonObject(parameters);
        }

        public ProcessingJobRequest(
                String requestId, String tenantId, String principalId, String correlationId,
                String artifactId, String expectedArtifactVersion, JobType jobType,
                String providerHint, Map<String, Object> parameters,
                MediaGovernanceContext governanceContext) {
            this(requestId, tenantId, principalId, correlationId, artifactId, expectedArtifactVersion,
                    jobType, providerHint, parameters, governanceContext, null, null);
        }

        public ProcessingJobRequest(
                String requestId, String tenantId, String principalId, String correlationId,
                String artifactId, JobType jobType, String providerHint, Map<String, Object> parameters) {
            this(requestId, tenantId, principalId, correlationId, artifactId, null, jobType,
                    providerHint, parameters, MediaGovernanceContext.compatibilityDefault());
        }

        public ProcessingJobRequest(
                String requestId, String tenantId, String principalId, String correlationId,
                String artifactId, String expectedArtifactVersion, JobType jobType,
                String providerHint, Map<String, Object> parameters) {
            this(requestId, tenantId, principalId, correlationId, artifactId, expectedArtifactVersion,
                    jobType, providerHint, parameters, MediaGovernanceContext.compatibilityDefault());
        }

        public ProcessingJobRequest(
                String requestId, String tenantId, String principalId, String correlationId,
                String artifactId, JobType jobType, String providerHint, Map<String, Object> parameters,
                MediaGovernanceContext governanceContext) {
            this(requestId, tenantId, principalId, correlationId, artifactId, null, jobType,
                    providerHint, parameters, governanceContext);
        }

        public java.util.Optional<ArtifactVersion> requestedArtifactVersion() {
            return expectedArtifactVersion.isBlank()
                    ? java.util.Optional.empty()
                    : java.util.Optional.of(new ArtifactVersion(expectedArtifactVersion));
        }
    }

    /** Bounded STT options and trusted authorization references persisted with the job create. */
    public record SttSubmissionSnapshot(
            String version,
            String customGlossaryRef,
            Boolean fillerRetakeCandidates,
            String rightsDecisionId,
            String policyDecisionId,
            String policyVersion,
            String consentDecisionId,
            String sourceClockEvidenceRef,
            Long revocationEpoch) {
        public static final String VERSION = "media.stt-request-snapshot.v1";
        public static final String AUTHORIZED_VERSION = "media.stt-request-snapshot.v2";
        public SttSubmissionSnapshot {
            if (!VERSION.equals(version) && !AUTHORIZED_VERSION.equals(version)) {
                throw new IllegalArgumentException("unsupported STT snapshot version");
            }
            if (customGlossaryRef != null && (customGlossaryRef.isBlank()
                    || customGlossaryRef.codePointCount(0, customGlossaryRef.length()) > 384))
                throw new IllegalArgumentException("customGlossaryRef is malformed or too long");
            rightsDecisionId = optionalSnapshotReference(rightsDecisionId, "rightsDecisionId");
            policyDecisionId = optionalSnapshotReference(policyDecisionId, "policyDecisionId");
            policyVersion = optionalSnapshotReference(policyVersion, "policyVersion");
            consentDecisionId = optionalSnapshotReference(consentDecisionId, "consentDecisionId");
            sourceClockEvidenceRef = optionalSnapshotReference(sourceClockEvidenceRef, "sourceClockEvidenceRef");
            if (AUTHORIZED_VERSION.equals(version)) {
                if (rightsDecisionId.isBlank() || policyDecisionId.isBlank() || policyVersion.isBlank()
                        || revocationEpoch == null || revocationEpoch < 0 || consentDecisionId.isBlank()
                        || sourceClockEvidenceRef.isBlank()) {
                    throw new IllegalArgumentException("authorized STT snapshot requires exact current authority references");
                }
            } else if (!rightsDecisionId.isBlank() || !policyDecisionId.isBlank() || !policyVersion.isBlank()
                    || !consentDecisionId.isBlank() || !sourceClockEvidenceRef.isBlank() || revocationEpoch != null) {
                throw new IllegalArgumentException("legacy STT snapshot cannot contain authorization evidence");
            }
        }
        public SttSubmissionSnapshot(String version, String customGlossaryRef, Boolean fillerRetakeCandidates) {
            this(version, customGlossaryRef, fillerRetakeCandidates, "", "", "", "", "", null);
        }
        public static SttSubmissionSnapshot from(ProcessingJobRequest request) {
            if (request.jobType() != JobType.SPEECH_TO_TEXT) return null;
            Map<String, Object> p = request.parameters();
            Object glossary = p.get("customGlossaryRef");
            Object filler = p.get("fillerRetakeCandidates");
            if (p.containsKey("customGlossaryRef") && (!(glossary instanceof String s)
                    || s.isBlank() || s.codePointCount(0, s.length()) > 384))
                throw new IllegalArgumentException("customGlossaryRef must be a bounded non-empty string");
            if (p.containsKey("fillerRetakeCandidates") && !(filler instanceof Boolean))
                throw new IllegalArgumentException("fillerRetakeCandidates must be a JSON boolean");
            return new SttSubmissionSnapshot(VERSION, (String) glossary, (Boolean) filler);
        }

        public static SttSubmissionSnapshot from(
                ProcessingJobRequest request,
                MediaSourceAuthorizationContracts.Evidence authorization) {
            SttSubmissionSnapshot options = from(request);
            if (options == null || authorization == null) return options;
            String consentId = authorization.consentDecisionId().isBlank()
                    ? "NOT_APPLICABLE_HUMAN_CONSENT" : authorization.consentDecisionId();
            return new SttSubmissionSnapshot(AUTHORIZED_VERSION,
                    options.customGlossaryRef(), options.fillerRetakeCandidates(),
                    authorization.rightsDecisionId(), authorization.policyDecisionId(),
                    authorization.policyVersion(), consentId, authorization.sourceClockEvidenceRef(),
                    authorization.revocationEpoch());
        }

        private static String optionalSnapshotReference(String value, String name) {
            if (value == null) return "";
            String normalized = value.trim();
            if (normalized.length() > 512 || normalized.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException(name + " is malformed");
            }
            return normalized;
        }
    }

    /**
     * Durable, serializable multimodal operation specification. This is the storage
     * representation of an existing PDP-1 operation, not a new user-facing contract: it
     * binds the canonical immutable source, the source-owned child artifact references,
     * the source clock, and the selected per-capability child processing plan so a parent
     * operation can be reconstructed and safely reconciled after a process restart. It is
     * persisted inside {@link ProcessingJobRequest#parameters} under {@link #PARAMETERS_KEY}
     * (and therefore inside the request fingerprint and submission digest) and mirrored into
     * the job-row {@link MultimodalOperationSnapshot}. Java closures and mutable process
     * memory are never part of the operation definition.
     *
     * <p>Consumers are the live {@code DelegatingMultimodalProvider} and the
     * {@code MediaRuntime} restart reconciler. This contract defines durable
     * operation input and deterministic local child-result composition; it does
     * not establish provider admission, source rights, consent, calibrated
     * quality, or biometric identity. Preserve the persisted v1 representation
     * and live/restart projection parity when changing it. Child results are
     * hashed from their complete canonical durable value, while the emitted
     * observation snapshot is deterministically bounded; a non-timing field
     * that cannot fit causes composition to abstain rather than return a partial
     * success. Do not infer new owner semantics or introduce a parallel schema.</p>
     */
    public record MultimodalOperationSpec(
            String specVersion,
            String capabilityRef,
            String operationRef,
            int operationVersion,
            String sourceArtifactId,
            String sourceVersion,
            String sourceSha256,
            List<ChildOperationSpec> children,
            SourceClockBinding sourceClock,
            Map<String, Object> plan) {
        public static final String SPEC_VERSION = "media.multimodal-operation-spec.v1";
        public static final String PARAMETERS_KEY = "multimodalOperation";
        public static final String LOCAL_DELEGATING_PROVIDER_ID = "media-multimodal-delegating";
        public static final String SOURCE_GROUNDED_OPERATION_REF =
                "media.operation.capability.media-multimodal-observe-source-grounded";
        public static final int MAX_CHILDREN = 8;
        private static final int MAX_SERIALIZED_CHILD_PARAMETERS = 8_192;
        private static final int MAX_SERIALIZED_PLAN = 8_192;
        private static final String CROSS_MODAL_CAPABILITY_REF =
                "media.multimodal.analyze.cross-modal";
        private static final String CROSS_MODAL_OPERATION_REF =
                "media.operation.capability.media-multimodal-analyze-cross-modal";
        private static final Map<String, String> CANONICAL_OPERATION_REFS_BY_CAPABILITY = Map.of(
                "media.multimodal.analyze.cross-modal", CROSS_MODAL_OPERATION_REF,
                "media.multimodal.describe", "media.operation.capability.media-multimodal-describe",
                "media.multimodal.summarize", "media.operation.capability.media-multimodal-summarize",
                "media.multimodal.extract.structured", "media.operation.capability.media-multimodal-extract-structured",
                "media.multimodal.associate.speaker-face",
                        "media.operation.capability.media-multimodal-associate-speaker-face",
                "media.multimodal.relate.scene-audio", "media.operation.capability.media-multimodal-relate-scene-audio",
                "media.multimodal.observe.source-grounded", SOURCE_GROUNDED_OPERATION_REF);
        private static final java.util.Set<JobType> ADMITTED_CHILD_JOB_TYPES =
                java.util.Set.of(JobType.SPEECH_TO_TEXT, JobType.VISION);

        private static <T> List<T> boundedList(List<? extends T> values, int max, String field) {
            java.util.Objects.requireNonNull(values, field);
            List<T> copy = new ArrayList<>(Math.min(max, 8));
            java.util.Iterator<? extends T> iterator = values.iterator();
            while (iterator.hasNext()) {
                if (copy.size() == max) {
                    throw new IllegalArgumentException(field + " exceeds its bound of " + max);
                }
                copy.add(iterator.next());
            }
            return List.copyOf(copy);
        }

        public MultimodalOperationSpec {
            if (!SPEC_VERSION.equals(specVersion)) {
                throw new IllegalArgumentException(
                        "unsupported multimodal operation spec version: " + specVersion);
            }
            capabilityRef = boundedToken(capabilityRef, "capabilityRef");
            operationRef = boundedToken(operationRef, "operationRef");
            if (operationVersion < 1) {
                throw new IllegalArgumentException("operationVersion must be positive");
            }
            if (operationVersion != 1
                    || !operationRef.equals(CANONICAL_OPERATION_REFS_BY_CAPABILITY.get(capabilityRef))) {
                throw new IllegalArgumentException(
                        "multimodal capabilityRef and operationRef must be a canonical version-1 pair");
            }
            sourceArtifactId = required(sourceArtifactId, "sourceArtifactId");
            if (sourceArtifactId.length() > 128) {
                throw new IllegalArgumentException("sourceArtifactId is too long");
            }
            sourceVersion = required(sourceVersion, "sourceVersion");
            new ArtifactVersion(sourceVersion);
            sourceSha256 = requireSha256(sourceSha256);
            if (!sourceVersion.equals("sha256:" + sourceSha256)) {
                throw new IllegalArgumentException(
                        "source version and digest must identify the same bytes");
            }
            children = boundedList(children, MAX_CHILDREN, "multimodal operation children");
            if (children.isEmpty()) {
                throw new IllegalArgumentException(
                        "multimodal operation requires between 1 and " + MAX_CHILDREN + " children");
            }
            java.util.Set<String> childKeys = new java.util.HashSet<>();
            java.util.Set<JobType> seenTypes = new java.util.HashSet<>();
            for (ChildOperationSpec child : children) {
                if (child == null || !childKeys.add(child.childKey())) {
                    throw new IllegalArgumentException("multimodal child keys must be unique");
                }
                if (!seenTypes.add(child.jobType())) {
                    throw new IllegalArgumentException(
                            "multimodal operation admits at most one child per capability");
                }
            }
            if (CROSS_MODAL_CAPABILITY_REF.equals(capabilityRef)
                    && CROSS_MODAL_OPERATION_REF.equals(operationRef)
                    && seenTypes.size() < 2) {
                throw new IllegalArgumentException(
                        "cross-modal operation requires at least two distinct child modalities");
            }
            plan = immutableJsonObject(plan == null ? Map.of() : plan);
            if (plan.containsKey("parentProvider")) parseParentProvider(plan.get("parentProvider"));
            if (MediaJobRequestFingerprint.canonicalJson(plan).length() > MAX_SERIALIZED_PLAN) {
                throw new IllegalArgumentException("multimodal operation plan exceeds its bound");
            }
        }

        /** Exact provider identity selected by an owning host, when present. */
        public record ProviderBinding(String id, String version) {
            public ProviderBinding {
                id = required(id, "provider id");
                version = required(version, "provider version");
                if (id.length() > 256 || version.length() > 256
                        || id.chars().anyMatch(Character::isISOControl)
                        || version.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException("provider binding exceeds its bounds");
                }
            }
        }

        private static ProviderBinding parseParentProvider(Object value) {
            if (!(value instanceof Map<?, ?> fields) || fields.size() != 2) {
                throw new IllegalArgumentException("invalid parent provider binding");
            }
            return new ProviderBinding(stringField(fields, "id"), stringField(fields, "version"));
        }

        public Optional<ProviderBinding> parentProvider() {
            return plan.containsKey("parentProvider")
                    ? Optional.of(parseParentProvider(plan.get("parentProvider"))) : Optional.empty();
        }

        public MultimodalOperationSpec withParentProvider(ProviderBinding provider) {
            java.util.Objects.requireNonNull(provider, "provider");
            Map<String, Object> bound = new LinkedHashMap<>(plan);
            bound.put("parentProvider", Map.of("id", provider.id(), "version", provider.version()));
            return new MultimodalOperationSpec(specVersion, capabilityRef, operationRef, operationVersion,
                    sourceArtifactId, sourceVersion, sourceSha256, children, sourceClock, bound);
        }

        /** JSON-safe form persisted inside {@link ProcessingJobRequest#parameters}. */
        public Map<String, Object> toParametersValue() {
            Map<String, Object> encoded = new LinkedHashMap<>();
            encoded.put("specVersion", specVersion);
            encoded.put("capabilityRef", capabilityRef);
            encoded.put("operationRef", operationRef);
            encoded.put("operationVersion", operationVersion);
            encoded.put("sourceArtifactId", sourceArtifactId);
            encoded.put("sourceVersion", sourceVersion);
            encoded.put("sourceSha256", sourceSha256);
            List<Object> encodedChildren = new ArrayList<>(children.size());
            for (ChildOperationSpec child : children) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("childKey", child.childKey());
                item.put("jobType", child.jobType().name());
                item.put("artifactId", child.artifactId());
                item.put("artifactVersion", child.artifactVersion());
                item.put("artifactSha256", child.artifactSha256());
                if (!child.providerHint().isBlank()) item.put("providerHint", child.providerHint());
                if (!child.providerVersion().isBlank()) item.put("providerVersion", child.providerVersion());
                if (!child.parameters().isEmpty()) item.put("parameters", child.parameters());
                encodedChildren.add(Map.copyOf(item));
            }
            encoded.put("children", List.copyOf(encodedChildren));
            if (sourceClock != null) {
                Map<String, Object> clock = new LinkedHashMap<>();
                clock.put("evidenceRef", sourceClock.evidenceRef());
                clock.put("ticksPerSecond", sourceClock.ticksPerSecond());
                clock.put("epochOffsetTicks", sourceClock.epochOffsetTicks());
                if (!sourceClock.clockId().isBlank()) {
                    clock.put("clockId", sourceClock.clockId());
                }
                if (sourceClock.durationTicks() > 0) {
                    clock.put("durationTicks", sourceClock.durationTicks());
                }
                encoded.put("sourceClock", Map.copyOf(clock));
            }
            if (!plan.isEmpty()) encoded.put("plan", plan);
            return Map.copyOf(encoded);
        }

        /** Exact reconstruction from the persisted parameters form; malformed input fails closed. */
        public static MultimodalOperationSpec fromParameterValue(Map<String, Object> value) {
            if (value == null) {
                throw new IllegalArgumentException("multimodal operation specification is required");
            }
            List<ChildOperationSpec> parsedChildren = new ArrayList<>();
            Object rawChildren = value.get("children");
            if (!(rawChildren instanceof List<?> list)) {
                throw new IllegalArgumentException("multimodal operation spec requires a children list");
            }
            for (Object raw : boundedList(list, MAX_CHILDREN, "multimodal operation children")) {
                if (!(raw instanceof Map<?, ?> childMap)) {
                    throw new IllegalArgumentException("multimodal child entry must be an object");
                }
                parsedChildren.add(ChildOperationSpec.fromParameterValue(childMap));
            }
            SourceClockBinding clock = null;
            Object rawClock = value.get("sourceClock");
            if (rawClock != null) {
                if (!(rawClock instanceof Map<?, ?> clockMap)) {
                    throw new IllegalArgumentException("multimodal source clock must be an object");
                }
                clock = SourceClockBinding.fromParameterValue(clockMap);
            }
            Object rawPlan = value.get("plan");
            Map<String, Object> parsedPlan = rawPlan == null ? Map.of() : stringMap(rawPlan, "plan");
            Object rawVersion = value.get("operationVersion");
            if (!(rawVersion instanceof Number version)) {
                throw new IllegalArgumentException("operationVersion must be a positive integer");
            }
            return new MultimodalOperationSpec(
                    stringField(value, "specVersion"),
                    stringField(value, "capabilityRef"),
                    stringField(value, "operationRef"),
                    version.intValue(),
                    stringField(value, "sourceArtifactId"),
                    stringField(value, "sourceVersion"),
                    stringField(value, "sourceSha256"),
                    parsedChildren, clock, parsedPlan);
        }

        /** Parses the durable spec bound to a multimodal job request; absent input fails closed. */
        public static MultimodalOperationSpec from(ProcessingJobRequest request) {
            if (request == null || request.jobType() != JobType.MULTIMODAL) return null;
            Object raw = request.parameters().get(PARAMETERS_KEY);
            if (!(raw instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException(
                        "MULTIMODAL job requires a durable " + PARAMETERS_KEY + " specification");
            }
            return fromParameterValue(stringMap(map, PARAMETERS_KEY));
        }

        /** Canonical digest of the persisted spec form used for replay/conflict comparison. */
        public String specDigest() {
            return sha256Hex(MediaJobRequestFingerprint.canonicalJson(toParametersValue()));
        }

        /** Validates this spec against the exact job request and resolved artifact. */
        public boolean matchesRequest(ProcessingJobRequest request, MediaArtifact artifact) {
            return request != null && artifact != null
                    && request.jobType() == JobType.MULTIMODAL
                    && request.artifactId().equals(sourceArtifactId)
                    && artifact.artifactId().equals(sourceArtifactId)
                    && artifact.version().value().equals(sourceVersion)
                    && artifact.sha256().equals(sourceSha256)
                    && (!CROSS_MODAL_OPERATION_REF.equals(operationRef)
                        || boundSourceVersionId().filter(artifact.versionId()::equals).isPresent()
                            && children.stream().allMatch(child -> boundChildVersionId(child.childKey()).isPresent())
                            && plan.get("childVersionIds") instanceof Map<?, ?> ids && ids.size() == children.size());
        }

        /** Opaque owner version identities supplement the legacy digest selectors. */
        public Optional<String> boundSourceVersionId() {
            return opaqueVersionId(plan.get("sourceVersionId"));
        }

        public Optional<String> boundChildVersionId(String childKey) {
            return plan.get("childVersionIds") instanceof Map<?, ?> ids
                    ? opaqueVersionId(ids.get(childKey)) : Optional.empty();
        }

        private static Optional<String> opaqueVersionId(Object value) {
            if (!(value instanceof String id)) return Optional.empty();
            try {
                return Optional.of(requireOpaqueArtifactVersionId(id));
            } catch (IllegalArgumentException invalid) {
                return Optional.empty();
            }
        }

        /** Deterministic per-child idempotency key derived from the parent request identity. */
        public static String childRequestId(String parentRequestId, String childKey) {
            String normalized = required(parentRequestId, "parentRequestId");
            String key = boundedToken(childKey, "childKey");
            String requestId = normalized + ":" + key;
            if (requestId.length() > 512) {
                throw new IllegalArgumentException(
                        "multimodal child request identity exceeds the request id bound");
            }
            return requestId;
        }

        /** The child entry selected by its stable key; absent keys fail closed. */
        public ChildOperationSpec child(String childKey) {
            return children.stream()
                    .filter(child -> child.childKey().equals(childKey))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException(
                            "multimodal child is not declared: " + childKey));
        }

        /**
         * Deterministic fused result of one multimodal operation from its durable child
         * jobs. Used identically by the attempt-time provider and the restart reconciler:
         * the composition is a pure function of the persisted spec and child terminal
         * state, so a parent result rebuilt after a process crash is exactly the result
         * the live attempt would have committed. Child result digests cover the complete
         * canonical durable child result. Emitted child observations are capped at 8,192
         * canonical JSON characters; non-timing overflow rejects composition, while
         * timed-observation truncation is disclosed through SYNC_UNDETERMINED.
         */
        public static Map<String, Object> fusedResult(List<ProcessingJob> children) {
            return fusedResult(null, children);
        }

        /**
         * Fused result grounded on the operation's declared {@link SourceClockBinding}.
         * Each child may declare {@code timedObservations} — bounded {@code startTick}/
         * {@code endTick} pairs on a named source clock. When the operation carries an
         * admitted source clock binding, entries that match the bound clock identity and
         * tick rate are mapped to media-timeline positions exactly (source ticks are
         * preserved verbatim; millisecond positions are derived through the bound
         * rational mapping). Entries that cannot be verified — a missing binding, an
         * unidentifiable or different clock, out-of-duration ticks, or malformed input —
         * produce {@code SYNC_UNDETERMINED} with an explicit reason, never an estimated
         * position. {@code TIMESTAMP_ALIGNED} means comparable source-clock coordinates
         * only; it is not a measured A/V synchronization claim.
         */
        public static Map<String, Object> fusedResult(
                MultimodalOperationSpec spec, List<ProcessingJob> children) {
            children = boundedList(children, MAX_CHILDREN, "multimodal child jobs");
            Map<String, Object> fused = new LinkedHashMap<>();
            List<Object> observations = new ArrayList<>(children.size());
            int entryBudget = MAX_GROUNDED_TIMED_ENTRIES;
            boolean anyAligned = false;
            boolean anyUndetermined = false;
            for (ProcessingJob child : children) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("childJobId", child.jobId());
                entry.put("childRequestId", child.requestId());
                entry.put("childJobType", child.jobType().name());
                entry.put("childStatus", child.status().name());
                entry.put("childResultDigest", childResultDigest(child.result()));
                BoundedChildResult boundedResult = boundedChildResult(child.result(), entryBudget);
                Map<String, Object> childResult = boundedResult.values();
                entry.put("observations", childResult);
                Map<String, Object> timing = groundChildTiming(
                        spec, childResult, entryBudget, boundedResult.timedObservationsTruncated());
                entryBudget -= ((Number) timing.get("groundedTimedObservations")).intValue();
                entry.put("timing", timing);
                anyAligned |= "TIMESTAMP_ALIGNED".equals(timing.get("status"));
                anyUndetermined |= "SYNC_UNDETERMINED".equals(timing.get("status"));
                observations.add(Map.copyOf(entry));
            }
            fused.put("observations", List.copyOf(observations));
            fused.put("childCount", children.size());
            if (spec != null && spec.sourceClock() != null) {
                Map<String, Object> clock = new LinkedHashMap<>();
                clock.put("clockId", spec.sourceClock().clockId());
                clock.put("evidenceRef", spec.sourceClock().evidenceRef());
                clock.put("ticksPerSecond", spec.sourceClock().ticksPerSecond());
                clock.put("epochOffsetTicks", spec.sourceClock().epochOffsetTicks());
                clock.put("durationTicks", spec.sourceClock().durationTicks());
                fused.put("sourceClock", Map.copyOf(clock));
            }
            // A shared source clock means every declared timed observation grounded on
            // the same admitted binding; it is timestamp comparability, not measured sync.
            fused.put("clockComparability", anyAligned && !anyUndetermined
                    ? "SOURCE_CLOCK_SHARED" : "SYNC_UNDETERMINED");
            return Map.copyOf(fused);
        }

        private static final int MAX_TIMED_OBSERVATIONS_PER_CHILD = 16;
        private static final int MAX_GROUNDED_TIMED_ENTRIES = 24;
        private static final int MAX_CHILD_RESULT_PROJECTION_CHARACTERS = 8_192;
        private static final String TIMING_ALIGNED = "TIMESTAMP_ALIGNED";
        private static final String TIMING_UNDETERMINED = "SYNC_UNDETERMINED";

        private static Map<String, Object> groundChildTiming(
                MultimodalOperationSpec spec, Map<String, Object> childResult, int entryBudget,
                boolean declaredTruncated) {
            Map<String, Object> timing = new LinkedHashMap<>();
            boolean timingFieldPresent = childResult.containsKey("timedObservations");
            Object raw = childResult.get("timedObservations");
            if (timingFieldPresent && !(raw instanceof List<?>)) {
                timing.put("status", TIMING_UNDETERMINED);
                timing.put("reason", "TIMED_OBSERVATIONS_MALFORMED");
                timing.put("groundedTimedObservations", 0);
                timing.put("entries", List.of());
                return Map.copyOf(timing);
            }
            List<?> declared = raw instanceof List<?> list ? list : List.of();
            int processed = 0;
            String firstUndetermined = null;
            int maxEntries = Math.min(entryBudget, MAX_TIMED_OBSERVATIONS_PER_CHILD);
            List<Object> entries = new ArrayList<>();
            java.util.Iterator<?> iterator = declared.iterator();
            while (processed < maxEntries && iterator.hasNext()) {
                Object item = iterator.next();
                Map<String, Object> grounded = groundTimedObservation(spec, item);
                entries.add(Map.copyOf(grounded));
                processed++;
                if (!TIMING_ALIGNED.equals(grounded.get("status")) && firstUndetermined == null) {
                    firstUndetermined = String.valueOf(grounded.get("reason"));
                }
            }
            boolean budgetTruncated = declaredTruncated
                    || processed == maxEntries && iterator.hasNext();
            boolean aligned = processed > 0 && firstUndetermined == null
                    && !budgetTruncated && !iterator.hasNext();
            if (aligned) {
                timing.put("status", TIMING_ALIGNED);
            } else {
                timing.put("status", TIMING_UNDETERMINED);
                timing.put("reason", firstUndetermined != null ? firstUndetermined
                        : budgetTruncated
                                ? "TIMED_OBSERVATION_BUDGET_EXCEEDED"
                                : "TIMED_OBSERVATIONS_ABSENT");
            }
            timing.put("groundedTimedObservations", processed);
            timing.put("entries", List.copyOf(entries));
            return Map.copyOf(timing);
        }

        /**
         * Maps one child-declared {@code startTick}/{@code endTick} pair onto the operation's
         * bound source clock. Grounding verifies the declared clock identity and tick rate
         * against the persisted binding; it never estimates or converts across clocks.
         */
        private static Map<String, Object> groundTimedObservation(
                MultimodalOperationSpec spec, Object item) {
            Map<String, Object> entry = new LinkedHashMap<>();
            if (!(item instanceof Map<?, ?> map)) {
                entry.put("status", TIMING_UNDETERMINED);
                entry.put("reason", "TIMED_OBSERVATION_MALFORMED");
                return entry;
            }
            Object label = map.get("label");
            String boundedLabel = label instanceof String text && !text.isBlank()
                    && text.length() <= 256 ? text : null;
            SourceClockBinding binding = spec == null ? null : spec.sourceClock();
            Long startTick = integralTicks(map.get("startTick"));
            Long endTick = integralTicks(map.get("endTick"));
            Object declaredClock = map.get("sourceClockId");
            String declaredClockId = declaredClock instanceof String text ? text : "";
            Long declaredTps = map.get("ticksPerSecond") == null
                    ? null : integralTicks(map.get("ticksPerSecond"));
            String reason = null;
            if (startTick == null || endTick == null
                    || (map.get("ticksPerSecond") != null && declaredTps == null)) {
                reason = "TIMED_OBSERVATION_MALFORMED";
            } else if (startTick < 0 || endTick <= startTick) {
                reason = "SOURCE_TICKS_INVALID";
            } else if (binding == null) {
                reason = "SOURCE_CLOCK_NOT_DECLARED";
            } else if (binding.clockId().isBlank() || declaredClockId.isBlank()) {
                reason = "SOURCE_CLOCK_ID_UNAVAILABLE";
            } else if (!declaredClockId.equals(binding.clockId())
                    || declaredTps == null || declaredTps != binding.ticksPerSecond()) {
                reason = "SOURCE_CLOCK_MISMATCH";
            } else if (startTick < binding.epochOffsetTicks()
                    || binding.durationTicks() > 0 && endTick - binding.epochOffsetTicks() > binding.durationTicks()) {
                reason = "SOURCE_TICKS_OUT_OF_DURATION";
            }
            if (boundedLabel != null) entry.put("label", boundedLabel);
            if (reason != null) {
                entry.put("status", TIMING_UNDETERMINED);
                entry.put("reason", reason);
                if (startTick != null && endTick != null) {
                    entry.put("declaredStartTick", startTick);
                    entry.put("declaredEndTick", endTick);
                }
                if (!declaredClockId.isBlank()) entry.put("declaredSourceClockId", declaredClockId);
                return entry;
            }
            long mediaStartTick;
            long mediaEndTick;
            long mediaStartMs;
            long mediaEndMs;
            try {
                mediaStartTick = Math.subtractExact(startTick, binding.epochOffsetTicks());
                mediaEndTick = Math.subtractExact(endTick, binding.epochOffsetTicks());
                mediaStartMs = ticksToMillis(mediaStartTick, binding.ticksPerSecond());
                mediaEndMs = ticksToMillis(mediaEndTick, binding.ticksPerSecond());
            } catch (ArithmeticException overflow) {
                entry.put("status", TIMING_UNDETERMINED);
                entry.put("reason", "MAPPED_TIMESTAMP_OUT_OF_RANGE");
                entry.put("declaredStartTick", startTick);
                entry.put("declaredEndTick", endTick);
                return entry;
            }
            entry.put("status", TIMING_ALIGNED);
            entry.put("sourceClockId", binding.clockId());
            entry.put("startTick", startTick);
            entry.put("endTick", endTick);
            entry.put("mediaStartTick", mediaStartTick);
            entry.put("mediaEndTick", mediaEndTick);
            entry.put("mediaStartMs", mediaStartMs);
            entry.put("mediaEndMs", mediaEndMs);
            return entry;
        }

        /** Exact rational ticks→milliseconds conversion; ties round away from zero. */
        private static long ticksToMillis(long ticks, long ticksPerSecond) {
            java.math.BigInteger numerator = java.math.BigInteger.valueOf(ticks)
                    .multiply(java.math.BigInteger.valueOf(1000));
            java.math.BigInteger denominator = java.math.BigInteger.valueOf(ticksPerSecond);
            java.math.BigInteger[] division = numerator.divideAndRemainder(denominator);
            java.math.BigInteger rounded = division[0];
            if (division[1].abs().shiftLeft(1).compareTo(denominator.abs()) >= 0) {
                rounded = rounded.add(java.math.BigInteger.valueOf(numerator.signum()));
            }
            return rounded.longValueExact();
        }

        private static Long integralTicks(Object value) {
            if (!(value instanceof Number number)) return null;
            if (value instanceof Double || value instanceof Float) {
                double d = number.doubleValue();
                if (!Double.isFinite(d) || d != Math.rint(d)
                        || Math.abs(d) > 9_007_199_254_740_991d) {
                    return null;
                }
            }
            // JSON decoders may retain arbitrary-precision numbers. A narrowing
            // longValue() silently truncates fractions and wraps out-of-range
            // values, which could falsely align an unrelated source position.
            try {
                if (number instanceof java.math.BigDecimal decimal) return decimal.longValueExact();
                if (number instanceof java.math.BigInteger integer) return integer.longValueExact();
                if (number instanceof Byte || number instanceof Short || number instanceof Integer
                        || number instanceof Long || number instanceof Float || number instanceof Double) {
                    return number.longValue();
                }
                return null;
            } catch (ArithmeticException invalid) {
                return null;
            }
        }

        record BoundedChildResult(Map<String, Object> values,
                boolean timedObservationsTruncated) {}

        static BoundedChildResult boundedChildResult(Map<String, Object> result, int entryBudget) {
            Map<String, Object> copy = new LinkedHashMap<>();
            boolean timedObservationsTruncated = false;
            java.util.TreeMap<String, Object> ordered = new java.util.TreeMap<>(result);
            for (Map.Entry<String, Object> entry : ordered.entrySet()) {
                if ("timedObservations".equals(entry.getKey())
                        && entry.getValue() instanceof List<?> declared) {
                    int maxEntries = Math.min(entryBudget, MAX_TIMED_OBSERVATIONS_PER_CHILD);
                    List<Object> bounded = new ArrayList<>(maxEntries);
                    java.util.Iterator<?> iterator = declared.iterator();
                    while (bounded.size() < maxEntries && iterator.hasNext()) {
                        Object observation = immutableJsonValue(
                                iterator.next(), new IdentityHashMap<>(), 0);
                        bounded.add(observation);
                        Map<String, Object> candidate = new LinkedHashMap<>(copy);
                        candidate.put(entry.getKey(), java.util.Collections.unmodifiableList(
                                new ArrayList<>(bounded)));
                        if (!MediaJobRequestFingerprint.fitsBoundedCanonicalJson(
                                candidate, MAX_CHILD_RESULT_PROJECTION_CHARACTERS)) {
                            bounded.remove(bounded.size() - 1);
                            timedObservationsTruncated = true;
                            break;
                        }
                    }
                    timedObservationsTruncated |= iterator.hasNext();
                    // Null is malformed observation input, but still has a typed
                    // SYNC_UNDETERMINED result in groundTimedObservation; retain it here.
                    List<Object> boundedSnapshot = java.util.Collections.unmodifiableList(bounded);
                    Map<String, Object> completeCandidate = new LinkedHashMap<>(copy);
                    completeCandidate.put(entry.getKey(), boundedSnapshot);
                    if (MediaJobRequestFingerprint.fitsBoundedCanonicalJson(
                            completeCandidate, MAX_CHILD_RESULT_PROJECTION_CHARACTERS)) {
                        copy.put(entry.getKey(), boundedSnapshot);
                    } else if (bounded.isEmpty()) {
                        // The separate timing section will carry the explicit budget
                        // disposition even when the empty source field itself cannot fit.
                        timedObservationsTruncated = true;
                    } else {
                        throw new IllegalArgumentException(
                                "multimodal timed observations exceed their bounded projection");
                    }
                    continue;
                }
                copy.put(entry.getKey(), immutableJsonValue(
                        entry.getValue(), new IdentityHashMap<>(), 0));
                if (!MediaJobRequestFingerprint.fitsBoundedCanonicalJson(
                        copy, MAX_CHILD_RESULT_PROJECTION_CHARACTERS)) {
                    throw new IllegalArgumentException(
                            "multimodal child result cannot fit its complete bounded projection");
                }
            }
            return new BoundedChildResult(
                    java.util.Collections.unmodifiableMap(copy), timedObservationsTruncated);
        }

        private static String childResultDigest(Map<String, Object> result) {
            return MediaJobRequestFingerprint.boundedCanonicalJsonDigest(
                    result == null ? Map.of() : result,
                    MediaModalityContracts.ExecutionBounds.defaults().maximumOutputBytes());
        }

        /**
         * The exact source-clock quadruple a source owner declares on governed artifact
         * metadata: {@code sourceClockId}, {@code sourceClockMappingEvidenceRef},
         * {@code sourceClockTicksPerSecond} and {@code sourceDurationTicks}. This is the
         * artifact-level declaration a child provider maps its measured positions onto;
         * the operation-level {@link SourceClockBinding} carries the admitted epoch
         * offset and authority evidence and is verified separately at grounding time.
         */
        public record DeclaredSourceClock(
                String clockId, long ticksPerSecond, long durationTicks, String mappingEvidenceRef) {
            public DeclaredSourceClock {
                clockId = clockId == null ? "" : clockId;
                mappingEvidenceRef = mappingEvidenceRef == null ? "" : mappingEvidenceRef;
                if (clockId.isBlank() || clockId.length() > 512
                        || hasEdgeWhitespace(clockId)
                        || clockId.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException("declared sourceClockId is malformed");
                }
                if (mappingEvidenceRef.isBlank() || mappingEvidenceRef.length() > 512
                        || hasEdgeWhitespace(mappingEvidenceRef)
                        || mappingEvidenceRef.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException(
                            "declared sourceClockMappingEvidenceRef is malformed");
                }
                if (ticksPerSecond < 1 || durationTicks < 0) {
                    throw new IllegalArgumentException("declared source clock fields are out of bounds");
                }
            }
        }

        /**
         * Parses the exact source-clock declaration a source owner pinned on governed
         * artifact metadata. Returns empty when any of the four fields is missing,
         * malformed, or out of bounds — a partial declaration is not a verifiable clock,
         * so a child must omit its timed observations and let grounding report
         * {@code SYNC_UNDETERMINED} rather than guessing.
         */
        public static java.util.Optional<DeclaredSourceClock> declaredSourceClock(
                Map<String, Object> artifactMetadata) {
            if (artifactMetadata == null) return java.util.Optional.empty();
            Object clockId = artifactMetadata.get("sourceClockId");
            Object evidence = artifactMetadata.get("sourceClockMappingEvidenceRef");
            Long ticksPerSecond = integralTicks(artifactMetadata.get("sourceClockTicksPerSecond"));
            Long durationTicks = integralTicks(artifactMetadata.get("sourceDurationTicks"));
            if (!(clockId instanceof String id) || !(evidence instanceof String ref)
                    || ticksPerSecond == null || ticksPerSecond < 1
                    || durationTicks == null || durationTicks < 0) {
                return java.util.Optional.empty();
            }
            try {
                return java.util.Optional.of(
                        new DeclaredSourceClock(id, ticksPerSecond, durationTicks, ref));
            } catch (IllegalArgumentException malformed) {
                return java.util.Optional.empty();
            }
        }

        /** Exact, nonnegative source epoch, with zero as the legacy default. */
        public static java.util.OptionalLong declaredSourceClockEpoch(Map<String, Object> metadata) {
            if (metadata == null) return java.util.OptionalLong.empty();
            if (!metadata.containsKey("sourceClockEpochOffsetTicks")) return java.util.OptionalLong.of(0);
            Long epoch = integralTicks(metadata.get("sourceClockEpochOffsetTicks"));
            return epoch == null || epoch < 0 ? java.util.OptionalLong.empty() : java.util.OptionalLong.of(epoch);
        }

        /**
         * Exact rational conversion of a measured media extent into source ticks:
         * {@code measuredExtent * sourceTicksPerSecond / measuredUnitsPerSecond}.
         * Returns {@code null} when the conversion is not integral or overflows — a
         * child must omit the observation rather than round a source position. The
         * canonical emissions are an STT child's decoded PCM sample count (in samples
         * per second) and a Vision child's frame/presentation-timestamp span (in its
         * decoder timebase units per second).
         */
        public static Long mapExtentToSourceTicks(
                long measuredExtent, long measuredUnitsPerSecond, long sourceTicksPerSecond) {
            if (measuredExtent < 0 || measuredUnitsPerSecond < 1 || sourceTicksPerSecond < 1) {
                return null;
            }
            java.math.BigInteger[] division = java.math.BigInteger.valueOf(measuredExtent)
                    .multiply(java.math.BigInteger.valueOf(sourceTicksPerSecond))
                    .divideAndRemainder(java.math.BigInteger.valueOf(measuredUnitsPerSecond));
            if (!division[1].equals(java.math.BigInteger.ZERO)) return null;
            try {
                return division[0].longValueExact();
            } catch (ArithmeticException overflow) {
                return null;
            }
        }

        /**
         * Bounded {@code timedObservations} entry a child result declares for
         * source-clock grounding. This is the single emission convention for admitted
         * children: an STT child declares decoded PCM sample positions mapped into the
         * artifact's declared source clock; a Vision child declares frame PTS spans
         * from its decoder timebase mapped by {@link #mapExtentToSourceTicks}. Positions
         * that cannot be represented exactly on the declared clock — a missing or
         * unidentifiable clock, a non-integral mapping, or an over-range extent — must
         * be omitted, never estimated: grounding degrades to {@code SYNC_UNDETERMINED}
         * rather than fabricating a media position.
         */
        public static Map<String, Object> timedObservation(
                String label, long startTick, long endTick, String sourceClockId, long ticksPerSecond) {
            if (startTick < 0 || endTick <= startTick) {
                throw new IllegalArgumentException("timed observation ticks are out of bounds");
            }
            if (sourceClockId == null || sourceClockId.isBlank() || sourceClockId.length() > 512
                    || hasEdgeWhitespace(sourceClockId)
                    || sourceClockId.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("timed observation sourceClockId is malformed");
            }
            if (ticksPerSecond < 1) {
                throw new IllegalArgumentException("timed observation ticksPerSecond must be positive");
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            if (label != null && !label.isBlank() && label.length() <= 256) {
                entry.put("label", label);
            }
            entry.put("startTick", startTick);
            entry.put("endTick", endTick);
            entry.put("sourceClockId", sourceClockId);
            entry.put("ticksPerSecond", ticksPerSecond);
            return Map.copyOf(entry);
        }

        public record ChildOperationSpec(
                String childKey,
                JobType jobType,
                String artifactId,
                String artifactVersion,
                String artifactSha256,
                String providerHint,
                String providerVersion,
                Map<String, Object> parameters) {
            /** Compatibility form for callers without a host-selected provider version. */
            public ChildOperationSpec(String childKey, JobType jobType, String artifactId,
                    String artifactVersion, String artifactSha256, String providerHint,
                    Map<String, Object> parameters) {
                this(childKey, jobType, artifactId, artifactVersion, artifactSha256, providerHint, "", parameters);
            }

            public ChildOperationSpec {
                childKey = boundedToken(childKey, "childKey");
                if (childKey.length() > 32) {
                    throw new IllegalArgumentException("childKey is too long");
                }
                jobType = java.util.Objects.requireNonNull(jobType, "jobType");
                if (!ADMITTED_CHILD_JOB_TYPES.contains(jobType)) {
                    throw new IllegalArgumentException(
                            "multimodal child type is not admitted: " + jobType);
                }
                artifactId = required(artifactId, "child artifactId");
                if (artifactId.length() > 128) {
                    throw new IllegalArgumentException("child artifactId is too long");
                }
                artifactVersion = required(artifactVersion, "child artifactVersion");
                new ArtifactVersion(artifactVersion);
                artifactSha256 = requireSha256(artifactSha256);
                if (!artifactVersion.equals("sha256:" + artifactSha256)) {
                    throw new IllegalArgumentException(
                            "child artifact version and digest must identify the same bytes");
                }
                providerHint = optional(providerHint);
                providerVersion = optional(providerVersion);
                if (!providerVersion.isEmpty() && (providerHint.isEmpty() || providerVersion.length() > 256
                        || providerVersion.chars().anyMatch(Character::isISOControl))) {
                    throw new IllegalArgumentException("child provider version requires a bounded provider identity");
                }
                parameters = immutableJsonObject(parameters == null ? Map.of() : parameters);
                if (MediaJobRequestFingerprint.canonicalJson(parameters).length()
                        > MAX_SERIALIZED_CHILD_PARAMETERS) {
                    throw new IllegalArgumentException(
                            "multimodal child parameters exceed their bound");
                }
            }

            static ChildOperationSpec fromParameterValue(Map<?, ?> value) {
                JobType type;
                try {
                    type = JobType.valueOf(stringField(value, "jobType"));
                } catch (IllegalArgumentException failure) {
                    throw new IllegalArgumentException("multimodal child jobType is unsupported", failure);
                }
                if (value.containsKey("providerVersion")
                        && (!(value.get("providerVersion") instanceof String version) || version.isBlank())) {
                    throw new IllegalArgumentException("child providerVersion must be a nonblank string");
                }
                return new ChildOperationSpec(
                        stringField(value, "childKey"), type,
                        stringField(value, "artifactId"),
                        stringField(value, "artifactVersion"),
                        stringField(value, "artifactSha256"),
                        value.get("providerHint") instanceof String hint ? hint : "",
                        value.get("providerVersion") instanceof String version ? version : "",
                        value.get("parameters") == null
                                ? Map.of() : stringMap(value.get("parameters"), "child parameters"));
            }
        }

        /**
         * Source-owned clock declaration; never derived from provider-reported timestamps.
         * {@code clockId} names the admitted source clock children must declare their
         * timed observations on; {@code durationTicks} bounds {@code endTick} when
         * authoritatively known. Blank/zero values are honest "unverifiable" states:
         * grounding degrades to {@code SYNC_UNDETERMINED} rather than guessing.
         */
        public record SourceClockBinding(
                String evidenceRef,
                long ticksPerSecond,
                long epochOffsetTicks,
                String clockId,
                long durationTicks) {
            public SourceClockBinding {
                if (evidenceRef == null || evidenceRef.isBlank()
                        || evidenceRef.length() > 512 || hasEdgeWhitespace(evidenceRef)
                        || evidenceRef.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException("sourceClock evidenceRef is malformed");
                }
                clockId = clockId == null ? "" : clockId;
                if (clockId.length() > 512 || hasEdgeWhitespace(clockId)
                        || clockId.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException("sourceClock clockId is malformed");
                }
                if (ticksPerSecond < 1 || epochOffsetTicks < 0 || durationTicks < 0) {
                    throw new IllegalArgumentException("sourceClock fields are out of bounds");
                }
            }

            /** Binding without an admitted clock identity or duration bound. */
            public SourceClockBinding(String evidenceRef, long ticksPerSecond, long epochOffsetTicks) {
                this(evidenceRef, ticksPerSecond, epochOffsetTicks, "", 0);
            }

            static SourceClockBinding fromParameterValue(Map<?, ?> value) {
                Object ticks = value.get("ticksPerSecond");
                Object offset = value.get("epochOffsetTicks");
                Object clockId = value.get("clockId");
                if (clockId != null && !(clockId instanceof String)) {
                    throw new IllegalArgumentException("sourceClock clockId must be a string");
                }
                Object duration = value.get("durationTicks");
                return new SourceClockBinding(
                        stringField(value, "evidenceRef"),
                        exactLong(ticks, "ticksPerSecond"), exactLong(offset, "epochOffsetTicks"),
                        clockId == null ? "" : (String) clockId,
                        duration == null ? 0 : exactLong(duration, "durationTicks"));
            }

            private static long exactLong(Object value, String field) {
                if (!(value instanceof Number number)) {
                    throw new IllegalArgumentException("sourceClock " + field + " must be an integer");
                }
                try {
                    return new java.math.BigDecimal(number.toString()).longValueExact();
                } catch (NumberFormatException | ArithmeticException invalidNumber) {
                    throw new IllegalArgumentException(
                            "sourceClock " + field + " must be an exact signed 64-bit integer", invalidNumber);
                }
            }
        }

        private static String boundedToken(String value, String field) {
            String normalized = required(value, field);
            if (normalized.length() > 512
                    || !normalized.matches("[A-Za-z][A-Za-z0-9_.:-]{0,511}")) {
                throw new IllegalArgumentException(field + " must be a bounded opaque token");
            }
            return normalized;
        }

        private static String stringField(Map<?, ?> map, String key) {
            Object value = map.get(key);
            if (!(value instanceof String text)) {
                throw new IllegalArgumentException("multimodal spec field is required: " + key);
            }
            return text;
        }

        @SuppressWarnings("unchecked")
        private static Map<String, Object> stringMap(Object value, String field) {
            if (!(value instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException(field + " must be a JSON object");
            }
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new IllegalArgumentException(field + " keys must be strings");
                }
                copy.put(key, entry.getValue());
            }
            return copy;
        }

        private static String sha256Hex(String value) {
            try {
                return java.util.HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256")
                                .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            } catch (java.security.NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("SHA-256 is unavailable", impossible);
            }
        }
    }

    /**
     * Durable multimodal operation row persisted with the parent job create. The spec column
     * is the reconstruction authority for restart recovery; the authorization references bind
     * the exact rights/policy/consent decisions and revocation epoch admitted at submission.
     */
    public record MultimodalOperationSnapshot(
            String version,
            Map<String, Object> spec,
            String rightsDecisionId,
            String policyDecisionId,
            String policyVersion,
            String consentDecisionId,
            String sourceClockEvidenceRef,
            Long revocationEpoch) {
        public static final String AUTHORIZED_VERSION = "media.multimodal-operation-snapshot.v1";
        public MultimodalOperationSnapshot {
            if (!AUTHORIZED_VERSION.equals(version)) {
                throw new IllegalArgumentException("unsupported multimodal snapshot version");
            }
            spec = immutableJsonObject(java.util.Objects.requireNonNull(spec, "spec"));
            if (spec.isEmpty()) {
                throw new IllegalArgumentException("multimodal snapshot requires an operation spec");
            }
            rightsDecisionId = optionalSnapshotRef(rightsDecisionId, "rightsDecisionId");
            policyDecisionId = optionalSnapshotRef(policyDecisionId, "policyDecisionId");
            policyVersion = optionalSnapshotRef(policyVersion, "policyVersion");
            consentDecisionId = optionalSnapshotRef(consentDecisionId, "consentDecisionId");
            sourceClockEvidenceRef = optionalSnapshotRef(
                    sourceClockEvidenceRef, "sourceClockEvidenceRef");
            if (rightsDecisionId.isBlank() || policyDecisionId.isBlank() || policyVersion.isBlank()
                    || consentDecisionId.isBlank() || sourceClockEvidenceRef.isBlank()) {
                throw new IllegalArgumentException(
                        "authorized multimodal snapshot requires exact authority references");
            }
            if (revocationEpoch == null || revocationEpoch < 0) {
                throw new IllegalArgumentException("authorized multimodal snapshot requires a revocation epoch");
            }
        }

        /** Authorized snapshot bound to the exact admitted spec and source-rights evidence. */
        public static MultimodalOperationSnapshot from(
                ProcessingJobRequest request,
                MediaSourceAuthorizationContracts.Evidence authorization) {
            if (request == null || request.jobType() != JobType.MULTIMODAL) return null;
            MultimodalOperationSpec spec = MultimodalOperationSpec.from(request);
            if (authorization == null) return null;
            String consentId = authorization.consentDecisionId().isBlank()
                    ? "NOT_APPLICABLE_HUMAN_CONSENT" : authorization.consentDecisionId();
            return new MultimodalOperationSnapshot(AUTHORIZED_VERSION, spec.toParametersValue(),
                    authorization.rightsDecisionId(), authorization.policyDecisionId(),
                    authorization.policyVersion(), consentId, authorization.sourceClockEvidenceRef(),
                    authorization.revocationEpoch());
        }

        /**
         * Compare the immutable requested operation after the runtime has resolved current rights.
         * A newly issued authorization can have different decision IDs. The original evidence
         * remains attached to the accepted job and is never replaced by this comparison.
         */
        public boolean sameIntent(MultimodalOperationSnapshot other) {
            return other != null && version.equals(other.version)
                    && sourceClockEvidenceRef.equals(other.sourceClockEvidenceRef)
                    && MediaJobRequestFingerprint.canonicalJson(spec)
                            .equals(MediaJobRequestFingerprint.canonicalJson(other.spec));
        }

        /** Reconstructs the operation spec exactly as persisted at job creation. */
        public MultimodalOperationSpec operationSpec() {
            return MultimodalOperationSpec.fromParameterValue(spec);
        }

        private static String optionalSnapshotRef(String value, String name) {
            if (value == null) return "";
            String normalized = value.trim();
            if (normalized.length() > 512 || normalized.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException(name + " is malformed");
            }
            return normalized;
        }
    }

    /** Tenant-scoped exact identity of the resolved plan submitted for a final render. */
    public record RenderPlanVersionRef(String tenantId, String planId, String fingerprint) {
        public RenderPlanVersionRef {
            tenantId = required(tenantId, "tenantId");
            planId = required(planId, "planId");
            fingerprint = requirePrefixedSha256(fingerprint, "plan fingerprint");
        }
    }

    /** One immutable source version retained in the ordered render source snapshot. */
    public record RenderSourceArtifactVersionRef(String tenantId, String artifactId, String versionId) {
        public RenderSourceArtifactVersionRef {
            tenantId = required(tenantId, "tenantId");
            artifactId = required(artifactId, "artifactId");
            versionId = requireOpaqueArtifactVersionId(versionId);
        }

        public Map<String, Object> toJsonValue() {
            return Map.of("objectType", "media.domain.artifact-version", "identity", Map.of(
                    "tenantId", tenantId, "artifactId", artifactId, "versionId", versionId));
        }
    }

    public enum RequiredCompanionArtifactKind { CAPTION_WEBVTT_SIDECAR }

    /** Exact timeline-bound caption timing that the MP4 mov_text track and sidecar must both preserve. */
    public record CaptionTimingBinding(String schemaId, String planDigest, String comparisonRule) {
        public static final String SCHEMA_ID = "media.recorder.caption-timing-binding.v1";
        public static final String COMPARISON_RULE =
                "ordered-caption-cue-text-and-exact-rational-STORY-start-end-digest-must-match-"
                        + "the-muxed-MP4-mov_text-track-and-WebVTT-companion";

        public CaptionTimingBinding {
            if (!SCHEMA_ID.equals(schemaId)) throw new IllegalArgumentException("unsupported caption timing binding schema");
            planDigest = requirePrefixedSha256(planDigest, "caption timing plan digest");
            if (!COMPARISON_RULE.equals(comparisonRule)) {
                throw new IllegalArgumentException("caption timing binding comparison rule is invalid");
            }
        }

        public Map<String, Object> toJsonValue() {
            return Map.of("schemaId", schemaId, "planDigest", planDigest, "comparisonRule", comparisonRule);
        }
    }

    /** Host-derived immutable WebVTT companion requirement; it is not an output slot or artifact ref. */
    public record RequiredCompanionArtifact(
            RequiredCompanionArtifactKind kind,
            String expectedOutputSlotRef,
            List<RenderSourceArtifactVersionRef> exactOrderedCaptionSourceVersionRefs,
            CaptionTimingBinding timingBinding) {
        public RequiredCompanionArtifact {
            kind = java.util.Objects.requireNonNull(kind, "kind");
            if (kind != RequiredCompanionArtifactKind.CAPTION_WEBVTT_SIDECAR) {
                throw new IllegalArgumentException("unsupported render companion artifact kind");
            }
            expectedOutputSlotRef = boundedSnapshotText(expectedOutputSlotRef, "expectedOutputSlotRef", 128);
            exactOrderedCaptionSourceVersionRefs = List.copyOf(java.util.Objects.requireNonNull(
                    exactOrderedCaptionSourceVersionRefs, "exactOrderedCaptionSourceVersionRefs"));
            if (exactOrderedCaptionSourceVersionRefs.isEmpty()) {
                throw new IllegalArgumentException("caption WebVTT sidecar requires exact caption source versions");
            }
            timingBinding = java.util.Objects.requireNonNull(timingBinding, "timingBinding");
        }

        public Map<String, Object> toJsonValue() {
            return Map.of(
                    "kind", kind.name(),
                    "expectedOutputSlotRef", expectedOutputSlotRef,
                    "exactOrderedCaptionSourceVersionRefs", exactOrderedCaptionSourceVersionRefs.stream()
                            .map(RenderSourceArtifactVersionRef::toJsonValue).toList(),
                    "timingBinding", timingBinding.toJsonValue());
        }
    }

    /** Exact ordered host-resolved source versions and project binding for one render. */
    public record RenderSourceSnapshot(
            String snapshotId,
            List<RenderSourceArtifactVersionRef> artifactVersionRefs,
            String snapshotDigest,
            boolean projectBacked,
            String projectRevisionRef) {
        public RenderSourceSnapshot {
            snapshotId = boundedSnapshotText(snapshotId, "snapshotId", 256);
            artifactVersionRefs = List.copyOf(java.util.Objects.requireNonNull(
                    artifactVersionRefs, "artifactVersionRefs"));
            if (artifactVersionRefs.isEmpty()) {
                throw new IllegalArgumentException("render source snapshot requires exact artifact versions");
            }
            snapshotDigest = requirePrefixedSha256(snapshotDigest, "source snapshot digest");
            projectRevisionRef = optionalSnapshotText(projectRevisionRef, "projectRevisionRef", 512);
            if (projectBacked == projectRevisionRef.isBlank()) {
                throw new IllegalArgumentException(
                        "project-backed render snapshots require exactly one project revision reference");
            }
        }
    }

    /** Owner-resolved immutable render profile identity, version, and canonical configuration digest. */
    public record RenderProfileVersionRef(
            String profileRef, String profileVersion, String profileVersionRef, String configurationDigest) {
        public RenderProfileVersionRef {
            profileRef = boundedSnapshotText(profileRef, "profileRef", 384);
            profileVersion = boundedSnapshotText(profileVersion, "profileVersion", 128);
            profileVersionRef = boundedSnapshotText(profileVersionRef, "profileVersionRef", 512);
            configurationDigest = requirePrefixedSha256(configurationDigest, "render profile configuration digest");
        }
    }

    /**
     * Immutable accepted request snapshot for the existing submit-render job operation. The caller must supply
     * the already validated closed request and generic job-submit typed input; this record preserves those exact
     * inputs together with their typed plan, source, profile, authority, playable output slot, and companion rules.
     */
    public record RenderSubmissionSnapshot(
            String version,
            String requestId,
            String requestFingerprint,
            String targetOperationRef,
            long targetOperationVersion,
            RenderPlanVersionRef resolvedPlan,
            RenderSourceSnapshot sourceSnapshot,
            Map<String, Object> explicitConfirmation,
            RenderProfileVersionRef renderProfile,
            List<Map<String, Object>> typedInputs,
            List<Object> destinationOptions,
            Map<String, Object> resolvedPurposeAndRightsDecisionRefs,
            String outputSlotId,
            List<RequiredCompanionArtifact> requiredCompanionArtifacts) {
        public static final String VERSION = "media.recorder.render-submission-snapshot.v1";
        public static final String OPERATION_REF = "media.operation.action.submit-render";

        public RenderSubmissionSnapshot {
            if (!VERSION.equals(version)) throw new IllegalArgumentException("unsupported render submission snapshot version");
            requestId = boundedSnapshotText(requestId, "requestId", 128);
            requestFingerprint = requireSha256(requestFingerprint);
            if (!OPERATION_REF.equals(targetOperationRef) || targetOperationVersion != 1) {
                throw new IllegalArgumentException("render snapshot must bind submit-render v1");
            }
            resolvedPlan = java.util.Objects.requireNonNull(resolvedPlan, "resolvedPlan");
            sourceSnapshot = java.util.Objects.requireNonNull(sourceSnapshot, "sourceSnapshot");
            String resolvedTenantId = resolvedPlan.tenantId();
            if (sourceSnapshot.artifactVersionRefs().stream()
                    .anyMatch(reference -> !resolvedTenantId.equals(reference.tenantId()))) {
                throw new IllegalArgumentException("render source versions must share the resolved plan tenant");
            }
            explicitConfirmation = immutableJsonObject(java.util.Objects.requireNonNull(
                    explicitConfirmation, "explicitConfirmation"));
            if (explicitConfirmation.isEmpty()) {
                throw new IllegalArgumentException("render snapshot requires host-observed explicit confirmation");
            }
            renderProfile = java.util.Objects.requireNonNull(renderProfile, "renderProfile");
            List<Map<String, Object>> inputCopy = new ArrayList<>();
            for (Map<String, Object> typedInput : java.util.Objects.requireNonNull(typedInputs, "typedInputs")) {
                inputCopy.add(immutableJsonObject(typedInput));
            }
            List<Map<String, Object>> expectedTypedInputs = new ArrayList<>();
            for (RenderSourceArtifactVersionRef reference : sourceSnapshot.artifactVersionRefs()) {
                expectedTypedInputs.add(Map.of(
                        "objectType", "media.domain.artifact-version",
                        "identity", Map.of(
                                "tenantId", reference.tenantId(),
                                "artifactId", reference.artifactId(),
                                "versionId", reference.versionId())));
            }
            if (!inputCopy.equals(expectedTypedInputs)) {
                throw new IllegalArgumentException(
                        "typedInputs must exactly match sourceSnapshot.artifactVersionRefs in identical order");
            }
            typedInputs = List.copyOf(inputCopy);
            destinationOptions = List.copyOf(java.util.Objects.requireNonNull(
                    destinationOptions, "destinationOptions"));
            if (!destinationOptions.isEmpty()) {
                throw new IllegalArgumentException("submit-render does not enqueue delivery destinations");
            }
            resolvedPurposeAndRightsDecisionRefs = immutableJsonObject(java.util.Objects.requireNonNull(
                    resolvedPurposeAndRightsDecisionRefs, "resolvedPurposeAndRightsDecisionRefs"));
            if (resolvedPurposeAndRightsDecisionRefs.isEmpty()) {
                throw new IllegalArgumentException("render snapshot requires resolved purpose and rights references");
            }
            outputSlotId = boundedSnapshotText(outputSlotId, "outputSlotId", 128);
            // Null is accepted only for older persisted v1 snapshots written before this optional field existed.
            requiredCompanionArtifacts = List.copyOf(requiredCompanionArtifacts == null
                    ? List.of() : requiredCompanionArtifacts);
            if (requiredCompanionArtifacts.size() > 1) {
                throw new IllegalArgumentException("submit-render supports at most one caption companion requirement");
            }
            for (RequiredCompanionArtifact companion : requiredCompanionArtifacts) {
                if (!outputSlotId.equals(companion.expectedOutputSlotRef())) {
                    throw new IllegalArgumentException(
                            "caption companion must bind the exact final playable recording output slot");
                }
                if (companion.exactOrderedCaptionSourceVersionRefs().stream()
                        .anyMatch(reference -> !resolvedTenantId.equals(reference.tenantId()))) {
                    throw new IllegalArgumentException("caption companion source versions must share the resolved plan tenant");
                }
                int sourceIndex = 0;
                for (RenderSourceArtifactVersionRef captionSource : companion.exactOrderedCaptionSourceVersionRefs()) {
                    while (sourceIndex < sourceSnapshot.artifactVersionRefs().size()
                            && !captionSource.equals(sourceSnapshot.artifactVersionRefs().get(sourceIndex))) {
                        sourceIndex++;
                    }
                    if (sourceIndex == sourceSnapshot.artifactVersionRefs().size()) {
                        throw new IllegalArgumentException(
                                "caption companion source versions must preserve an ordered source snapshot subset");
                    }
                    sourceIndex++;
                }
            }
        }

        /** Source-compatible constructor for snapshots without host-derived caption companion requirements. */
        public RenderSubmissionSnapshot(
                String version,
                String requestId,
                String requestFingerprint,
                String targetOperationRef,
                long targetOperationVersion,
                RenderPlanVersionRef resolvedPlan,
                RenderSourceSnapshot sourceSnapshot,
                Map<String, Object> explicitConfirmation,
                RenderProfileVersionRef renderProfile,
                List<Map<String, Object>> typedInputs,
                List<Object> destinationOptions,
                Map<String, Object> resolvedPurposeAndRightsDecisionRefs,
                String outputSlotId) {
            this(version, requestId, requestFingerprint, targetOperationRef, targetOperationVersion,
                    resolvedPlan, sourceSnapshot, explicitConfirmation, renderProfile, typedInputs,
                    destinationOptions, resolvedPurposeAndRightsDecisionRefs, outputSlotId, List.of());
        }

        @Override public Map<String, Object> explicitConfirmation() {
            return immutableJsonObject(explicitConfirmation);
        }
        @Override public List<Map<String, Object>> typedInputs() {
            List<Map<String, Object>> copy = new ArrayList<>();
            typedInputs.forEach(value -> copy.add(immutableJsonObject(value)));
            return List.copyOf(copy);
        }
        @Override public List<Object> destinationOptions() {
            return List.copyOf(destinationOptions);
        }
        @Override public Map<String, Object> resolvedPurposeAndRightsDecisionRefs() {
            return immutableJsonObject(resolvedPurposeAndRightsDecisionRefs);
        }
    }

    /** Immutable durable binding for non-recorder creative operations executed by a Media-owned renderer. */
    public record CreativeOperationSubmissionSnapshot(
            String version,
            String requestId,
            String requestFingerprint,
            String operationRef,
            long operationVersion,
            String tenantId,
            String principalId,
            String workspaceId,
            String projectId,
            String projectRevisionId,
            String projectRevisionDigest,
            List<CreativeOperationStageSnapshot> stages) {
        public static final String VERSION = "media.creative-operation-submission.v1";
        public static final String ANIMATION_3D_OPERATION_REF = "media.operation.capability.media-animation-3d";
        public static final String COMPOSITED_VIDEO_OPERATION_REF =
                "media.operation.capability.media-animation-output-output-composited-video";
        public static final String SPATIAL_EXPORT_OPERATION_REF = "media.operation.spatial-export.execute.v1";

        public CreativeOperationSubmissionSnapshot {
            if (!VERSION.equals(version)) throw new IllegalArgumentException("unsupported creative operation snapshot version");
            requestId = boundedSnapshotText(requestId, "requestId", 128);
            requestFingerprint = requireSha256(requestFingerprint);
            operationRef = boundedSnapshotText(operationRef, "operationRef", 192);
            if (!supportedJobOperation(operationRef, operationVersion)) {
                throw new IllegalArgumentException("creative operation is not in the supported exact operation registry");
            }
            tenantId = boundedSnapshotText(tenantId, "tenantId", 255);
            principalId = boundedSnapshotText(principalId, "principalId", 255);
            workspaceId = boundedSnapshotText(workspaceId, "workspaceId", 255);
            projectId = boundedSnapshotText(projectId, "projectId", 255);
            projectRevisionId = boundedSnapshotText(projectRevisionId, "projectRevisionId", 255);
            projectRevisionDigest = requirePrefixedSha256(projectRevisionDigest, "project revision digest");
            stages = List.copyOf(Objects.requireNonNull(stages, "stages"));
            if (stages.isEmpty() || stages.size() > 3 || !stages.getLast().operationRef().equals(operationRef)
                    || stages.getLast().operationVersion() != operationVersion) {
                throw new IllegalArgumentException("creative submission must bind its exact ordered P1 operation stages");
            }
            Map<String, CreativeOutputSlot> completedOutputSlots = new LinkedHashMap<>();
            List<String> stageOperations = new ArrayList<>();
            for (CreativeOperationStageSnapshot stage : stages) {
                stageOperations.add(stage.operationRef());
                if (!supportedOperation(stage.operationRef(), stage.operationVersion())) {
                    throw new IllegalArgumentException("creative stage operation is not in the supported exact operation registry");
                }
                for (CreativeInputVersionRef input : stage.inputs()) {
                    if (!input.sourceOutputSlotRef().isBlank()) {
                        CreativeOutputSlot source = completedOutputSlots.get(input.sourceOutputSlotRef());
                        if (source == null || !source.sourceArtifactType().equals(input.artifactType())
                                || !source.mediaType().equals(input.mediaType())) {
                            throw new IllegalArgumentException(
                                    "creative stage input must match an exact prior typed stage output slot");
                        }
                    }
                }
                for (CreativeOutputSlot output : stage.outputSlots()) {
                    if (completedOutputSlots.putIfAbsent(output.slotId(), output) != null) {
                        throw new IllegalArgumentException("creative operation output slots must be unique across stages");
                    }
                }
            }
            List<String> fullStageOrder = List.of(ANIMATION_3D_OPERATION_REF,
                    COMPOSITED_VIDEO_OPERATION_REF, SPATIAL_EXPORT_OPERATION_REF);
            boolean oneCompositedVideoStage = stageOperations.equals(List.of(COMPOSITED_VIDEO_OPERATION_REF));
            boolean fullSpatialPipeline = stageOperations.equals(fullStageOrder)
                    && SPATIAL_EXPORT_OPERATION_REF.equals(operationRef);
            if (!oneCompositedVideoStage && !fullSpatialPipeline) {
                throw new IllegalArgumentException(
                        "creative stages must be one composited-video operation or the exact 3D/video/spatial pipeline");
            }
            if (MediaJobRequestFingerprint.canonicalJson(stages.stream()
                    .map(CreativeOperationSubmissionSnapshot::canonicalStageValue).toList()).length() > 256 * 1024) {
                throw new IllegalArgumentException("creative operation snapshot exceeds its bounded JSON size");
            }
        }

        private static Map<String, Object> canonicalStageValue(CreativeOperationStageSnapshot stage) {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("operationRef", stage.operationRef());
            value.put("operationVersion", stage.operationVersion());
            value.put("inputs", stage.inputs().stream().map(input -> {
                Map<String, Object> inputValue = new LinkedHashMap<>();
                inputValue.put("slotId", input.slotId());
                inputValue.put("artifactType", input.artifactType());
                inputValue.put("artifactId", input.artifactId());
                inputValue.put("versionId", input.versionId());
                inputValue.put("sha256", input.sha256());
                inputValue.put("mediaType", input.mediaType());
                inputValue.put("sourceOutputSlotRef", input.sourceOutputSlotRef());
                return Map.copyOf(inputValue);
            }).toList());
            value.put("profileRef", stage.profileRef());
            value.put("profileVersion", stage.profileVersion());
            value.put("profileConfigurationDigest", stage.profileConfigurationDigest());
            value.put("binding", stage.binding());
            value.put("outputSlots", stage.outputSlots().stream().map(output -> Map.of(
                    "slotId", output.slotId(), "sourceArtifactType", output.sourceArtifactType(),
                    "mediaType", output.mediaType())).toList());
            return Map.copyOf(value);
        }

        public static boolean supportedOperation(String operationRef, long operationVersion) {
            return operationVersion == 1L && (ANIMATION_3D_OPERATION_REF.equals(operationRef)
                    || COMPOSITED_VIDEO_OPERATION_REF.equals(operationRef)
                    || SPATIAL_EXPORT_OPERATION_REF.equals(operationRef));
        }

        public static boolean supportedJobOperation(String operationRef, long operationVersion) {
            return operationVersion == 1L && (COMPOSITED_VIDEO_OPERATION_REF.equals(operationRef)
                    || SPATIAL_EXPORT_OPERATION_REF.equals(operationRef));
        }

        /**
         * Compares the immutable snapshot by its persisted JSON value. A JSON round trip may decode
         * an integral number into a narrower Java number type, so generated record equality is not
         * suitable for validating durable readback. Identity fields and stage order remain exact.
         */
        public boolean samePersistedValue(CreativeOperationSubmissionSnapshot other) {
            if (other == null || !version.equals(other.version) || !requestId.equals(other.requestId)
                    || !requestFingerprint.equals(other.requestFingerprint) || !operationRef.equals(other.operationRef)
                    || operationVersion != other.operationVersion || !tenantId.equals(other.tenantId)
                    || !principalId.equals(other.principalId) || !workspaceId.equals(other.workspaceId)
                    || !projectId.equals(other.projectId) || !projectRevisionId.equals(other.projectRevisionId)
                    || !projectRevisionDigest.equals(other.projectRevisionDigest)
                    || stages.size() != other.stages.size()) {
                return false;
            }
            for (int index = 0; index < stages.size(); index++) {
                CreativeOperationStageSnapshot left = stages.get(index);
                CreativeOperationStageSnapshot right = other.stages.get(index);
                if (!left.operationRef().equals(right.operationRef())
                        || left.operationVersion() != right.operationVersion()
                        || !left.inputs().equals(right.inputs())
                        || !left.profileRef().equals(right.profileRef())
                        || !left.profileVersion().equals(right.profileVersion())
                        || !left.profileConfigurationDigest().equals(right.profileConfigurationDigest())
                        || !samePersistedJsonValue(left.binding(), right.binding())
                        || !left.outputSlots().equals(right.outputSlots())) {
                    return false;
                }
            }
            return true;
        }

        private static boolean samePersistedJsonValue(Object left, Object right) {
            if (left == right) return true;
            if (left == null || right == null) return false;
            if (left instanceof Number leftNumber && right instanceof Number rightNumber) {
                try {
                    return new java.math.BigDecimal(leftNumber.toString())
                            .compareTo(new java.math.BigDecimal(rightNumber.toString())) == 0;
                } catch (NumberFormatException malformedNumber) {
                    return false;
                }
            }
            if (left instanceof Map<?, ?> leftMap && right instanceof Map<?, ?> rightMap) {
                if (!leftMap.keySet().equals(rightMap.keySet())) return false;
                for (Object key : leftMap.keySet()) {
                    if (!samePersistedJsonValue(leftMap.get(key), rightMap.get(key))) return false;
                }
                return true;
            }
            if (isPersistedJsonArray(left) || isPersistedJsonArray(right)) {
                if (!isPersistedJsonArray(left) || !isPersistedJsonArray(right)) return false;
                int leftSize = persistedJsonArraySize(left);
                if (leftSize != persistedJsonArraySize(right)) return false;
                for (int index = 0; index < leftSize; index++) {
                    if (!samePersistedJsonValue(persistedJsonArrayValue(left, index),
                            persistedJsonArrayValue(right, index))) return false;
                }
                return true;
            }
            return left.equals(right);
        }

        private static boolean isPersistedJsonArray(Object value) {
            return value instanceof List<?> || value.getClass().isArray();
        }

        private static int persistedJsonArraySize(Object value) {
            return value instanceof List<?> list ? list.size() : java.lang.reflect.Array.getLength(value);
        }

        private static Object persistedJsonArrayValue(Object value, int index) {
            return value instanceof List<?> list ? list.get(index) : java.lang.reflect.Array.get(value, index);
        }
    }

    /** One ordered immutable creative pipeline stage. Output slots are logical until exact versions are registered. */
    public record CreativeOperationStageSnapshot(
            String operationRef,
            long operationVersion,
            List<CreativeInputVersionRef> inputs,
            String profileRef,
            String profileVersion,
            String profileConfigurationDigest,
            Map<String, Object> binding,
            List<CreativeOutputSlot> outputSlots) {
        public CreativeOperationStageSnapshot {
            operationRef = boundedSnapshotText(operationRef, "stage operationRef", 192);
            if (!CreativeOperationSubmissionSnapshot.supportedOperation(operationRef, operationVersion)) {
                throw new IllegalArgumentException("creative stage operation is not in the supported exact operation registry");
            }
            inputs = List.copyOf(Objects.requireNonNull(inputs, "inputs"));
            if (inputs.isEmpty() || inputs.size() > 64) throw new IllegalArgumentException("creative stage input count is outside bounds");
            profileRef = boundedSnapshotText(profileRef, "profileRef", 384);
            profileVersion = boundedSnapshotText(profileVersion, "profileVersion", 128);
            profileConfigurationDigest = requirePrefixedSha256(
                    profileConfigurationDigest, "profile configuration digest");
            binding = immutableJsonObject(Objects.requireNonNull(binding, "binding"));
            outputSlots = List.copyOf(Objects.requireNonNull(outputSlots, "outputSlots"));
            if (outputSlots.isEmpty() || outputSlots.size() > 8
                    || outputSlots.stream().map(CreativeOutputSlot::slotId).distinct().count() != outputSlots.size()) {
                throw new IllegalArgumentException("creative stage output slots must be bounded and unique");
            }
        }
    }

    /** Exact source version or a prior-stage output slot consumed by one creative stage. */
    public record CreativeInputVersionRef(
            String slotId,
            String artifactType,
            String artifactId,
            String versionId,
            String sha256,
            String mediaType,
            String sourceOutputSlotRef) {
        public CreativeInputVersionRef {
            slotId = boundedSnapshotText(slotId, "input slotId", 128);
            artifactType = boundedSnapshotText(artifactType, "input artifactType", 128);
            artifactId = optionalSnapshotText(artifactId, "input artifactId", 128);
            versionId = optionalSnapshotText(versionId, "input versionId", 128);
            sha256 = optionalSnapshotText(sha256, "input SHA-256", 71);
            mediaType = boundedSnapshotText(mediaType, "input mediaType", 127);
            sourceOutputSlotRef = optionalSnapshotText(sourceOutputSlotRef, "source output slot", 160);
            boolean exactSource = !artifactId.isBlank() && !versionId.isBlank() && sha256.matches("sha256:[0-9a-f]{64}");
            boolean priorOutput = !sourceOutputSlotRef.isBlank() && artifactId.isBlank() && versionId.isBlank() && sha256.isBlank();
            if (exactSource == priorOutput) {
                throw new IllegalArgumentException("creative input must bind exactly one immutable source or prior output slot");
            }
        }
    }

    /** Typed logical output slot declared before execution. */
    public record CreativeOutputSlot(String slotId, String artifactType, String sourceArtifactType, String mediaType) {
        public CreativeOutputSlot(String slotId, String artifactType, String mediaType) {
            this(slotId, artifactType, artifactType, mediaType);
        }

        public CreativeOutputSlot {
            slotId = boundedSnapshotText(slotId, "output slotId", 128);
            artifactType = boundedSnapshotText(artifactType, "output artifactType", 128);
            sourceArtifactType = boundedSnapshotText(sourceArtifactType, "source artifactType", 128);
            mediaType = boundedSnapshotText(mediaType, "output mediaType", 127);
        }
    }

    /** Exact immutable output readback returned by the operation-specific result route. */
    public record CreativeOutputVersionRef(
            String slotId, String artifactType, String artifactId, String versionId, String sha256,
            String mediaType, long byteLength) {
        public CreativeOutputVersionRef {
            slotId = boundedSnapshotText(slotId, "output slotId", 128);
            artifactType = boundedSnapshotText(artifactType, "output artifactType", 128);
            artifactId = boundedSnapshotText(artifactId, "output artifactId", 128);
            versionId = boundedSnapshotText(versionId, "output versionId", 128);
            sha256 = requirePrefixedSha256(sha256, "output digest");
            mediaType = boundedSnapshotText(mediaType, "output mediaType", 127);
            if (byteLength < 0 || byteLength > MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES) {
                throw new IllegalArgumentException("creative output byteLength is outside bounds");
            }
        }
    }

    public enum CreativeStageDisposition { SUCCEEDED, NOT_ADMITTED, UNKNOWN }

    /** Separate durable output.register owner result resolved by spatial-export references. */
    public record CreativeOutputRegistrationReceipt(String resultRef, Map<String, Object> operationResult) {
        public CreativeOutputRegistrationReceipt {
            resultRef = boundedSnapshotText(resultRef, "output registration resultRef", 384);
            operationResult = immutableJsonObject(Objects.requireNonNull(operationResult, "operationResult"));
        }
    }

    /** Exact result disposition for one declared stage in an ordered creative operation. */
    public record CreativeOperationStageResult(
            String operationRef,
            long operationVersion,
            CreativeStageDisposition disposition,
            List<CreativeOutputVersionRef> outputs,
            Map<String, Object> operationResult,
            CreativeOutputRegistrationReceipt outputRegistrationReceipt) {
        public CreativeOperationStageResult(String operationRef, long operationVersion,
                CreativeStageDisposition disposition, List<CreativeOutputVersionRef> outputs,
                Map<String, Object> operationResult) {
            this(operationRef, operationVersion, disposition, outputs, operationResult, null);
        }

        public CreativeOperationStageResult {
            operationRef = boundedSnapshotText(operationRef, "result operationRef", 192);
            if (!CreativeOperationSubmissionSnapshot.supportedOperation(operationRef, operationVersion)) {
                throw new IllegalArgumentException("creative result operation is not in the supported exact operation registry");
            }
            disposition = Objects.requireNonNull(disposition, "disposition");
            outputs = List.copyOf(Objects.requireNonNull(outputs, "outputs"));
            if (outputs.size() > 8) {
                throw new IllegalArgumentException("creative result outputs must be bounded");
            }
            operationResult = immutableJsonObject(Objects.requireNonNull(operationResult, "operationResult"));
            if (disposition == CreativeStageDisposition.SUCCEEDED) {
                String expectedOutcome = CreativeOperationSubmissionSnapshot.SPATIAL_EXPORT_OPERATION_REF
                        .equals(operationRef) ? "EXPORTED" : "SUCCEEDED";
                if (outputs.isEmpty() || !expectedOutcome.equals(operationResult.get("outcome"))) {
                    throw new IllegalArgumentException("successful creative stage must retain its typed result and exact outputs");
                }
                if (CreativeOperationSubmissionSnapshot.SPATIAL_EXPORT_OPERATION_REF.equals(operationRef)
                        != (outputRegistrationReceipt != null)) {
                    throw new IllegalArgumentException(
                            "spatial export requires its separate output-registration result; other stages cannot claim one");
                }
            } else if (!outputs.isEmpty() || !operationResult.isEmpty()) {
                throw new IllegalArgumentException("non-success creative stage cannot claim outputs or an operation result");
            } else if (outputRegistrationReceipt != null) {
                throw new IllegalArgumentException("non-success creative stage cannot claim an output-registration result");
            }
        }
    }

    /**
     * Typed child-dispatch boundary handed to an admitted multimodal provider inside its
     * fenced attempt. The runtime implements this over the canonical job store and the
     * verified ingress credential; a provider never receives the credential itself and can
     * only submit children bound to the exact authenticated parent principal. Child
     * submissions run through the complete per-child admission, idempotency, lease fencing
     * and outbox path — identical to a direct authenticated job submission.
     */
    public interface MediaChildJobDispatcher {
        /**
         * The original verified caller, including authentication time and assurance.
         * Dispatchers without an authenticated host boundary cannot attest a caller.
         * No bearer token or credential is exposed.
         */
        default Optional<MediaSourceAuthorizationContracts.AuthenticatedPrincipal> authenticatedPrincipal() {
            return Optional.empty();
        }

        /**
         * An internal upload capability bound to this dispatch, its authenticated actor and
         * the persisted parent workspace. No public upload ID can authorize registration.
         */
        interface CrossModalUpload {
            UploadSession session();
            UploadSession append(int chunkIndex, byte[] bytes);
            MediaArtifact complete();
        }

        /** The host rechecks source rights and fencing in addition to the owner's profile guard. */
        default CrossModalUpload beginCrossModalResult(UploadRequest upload, String key,
                ProviderAttemptContext attempt, MediaSourceAuthorizationContracts.AuthenticatedPrincipal actor,
                Runnable requireCurrentProfile) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "MULTIMODAL_OUTPUT");
        }

        /**
         * Submits one child job bound to the authenticated parent principal. The same
         * requestId with the same normalized submission resolves to the same durable job;
         * a mismatched resubmission conflicts rather than duplicating an effect.
         */
        ProcessingJob submitChild(ProcessingJobRequest childRequest);

        /** Principal-scoped child job readback by its durable job id. */
        Optional<ProcessingJob> findJob(String jobId);

        /** Principal-scoped child job readback by its deterministic request id. */
        Optional<ProcessingJob> findJobByRequest(String requestId);

        /**
         * Best-effort, principal-scoped child cancellation bound to the authenticated
         * parent principal. A terminal or vanished child is a no-op. The returned
         * outcome describes the cancel request only; the durable child job record
         * remains the reconciliation authority.
         */
        default CancellationOutcome cancelChild(String jobId) {
            return CancellationOutcome.UNSUPPORTED;
        }

        /** Exact orchestration cleanup; carries no canonical cancellation-request identity or finality proof. */
        default CancellationOutcome cancelChild(ChildCleanupContext cleanup) {
            return cancelChild(cleanup.childJobId());
        }

        /** Explicit parent-request cascade with its separately committed request identity. */
        default CancellationOutcome cancelChild(String jobId, ParentCancellationContext parentRequest) {
            return cancelChild(jobId);
        }

        /** Reconstructs the durable multimodal operation spec for the parent job. */
        default Optional<MultimodalOperationSnapshot> operationSnapshot(String jobId) {
            return Optional.empty();
        }
    }

    public enum ChildCleanupTrigger { TIMEOUT, PARTIAL_FANOUT, AMBIGUOUS_SUBMISSION, AMBIGUOUS_READBACK,
        PARENT_STOP_SIGNAL, SCHEDULER_UNAVAILABLE }

    /** The observed orchestration trigger and exact child identity; an attempt is absent on legacy in-process calls. */
    public record ChildCleanupContext(ChildCleanupTrigger trigger, String parentRequestId,
            ProviderAttemptContext parentAttempt, String childJobId, String childRequestId, String childFingerprint,
            String triggerChildRequestId) {
        public static final String NO_DISPATCH_RESULT_KEY = "multimodalCleanupNoDispatch";

        public ChildCleanupContext {
            java.util.Objects.requireNonNull(trigger, "trigger");
            parentRequestId = required(parentRequestId, "parentRequestId");
            childJobId = required(childJobId, "childJobId");
            childRequestId = required(childRequestId, "childRequestId");
            childFingerprint = required(childFingerprint, "childFingerprint");
            triggerChildRequestId = optional(triggerChildRequestId);
            if (parentAttempt != null && !parentRequestId.equals(parentAttempt.requestId())) {
                throw new IllegalArgumentException("cleanup parent request does not match the provider attempt");
            }
        }
    }

    public record ProcessingJob(
            String jobId,
            String requestId,
            String tenantId,
            String principalId,
            String artifactId,
            JobType jobType,
            String providerId,
            JobStatus status,
            Instant createdAt,
            Instant startedAt,
            Instant completedAt,
            Map<String, Object> result,
            String failureCode,
            long version,
            String expectedArtifactVersion,
            String requestFingerprint,
            String canonicalTargetOperationRef,
            Long canonicalTargetOperationVersion) {
        public ProcessingJob {
            jobId = required(jobId, "jobId");
            requestId = required(requestId, "requestId");
            tenantId = required(tenantId, "tenantId");
            principalId = required(principalId, "principalId");
            jobType = java.util.Objects.requireNonNull(jobType, "jobType");
            artifactId = optional(artifactId);
            if (artifactId.isBlank() && jobType != JobType.RENDER) {
                throw new IllegalArgumentException("artifactId is required except for a render job before output exists");
            }
            providerId = optional(providerId);
            if (jobType == JobType.RENDER && (!artifactId.isBlank() || !providerId.isBlank())) {
                throw new IllegalArgumentException("render jobs cannot claim an output artifact or provider");
            }
            status = java.util.Objects.requireNonNull(status, "status");
            createdAt = createdAt == null ? Instant.now() : createdAt;
            result = Map.copyOf(result == null ? Map.of() : result);
            failureCode = optional(failureCode);
            expectedArtifactVersion = optional(expectedArtifactVersion);
            if (!expectedArtifactVersion.isBlank()) new ArtifactVersion(expectedArtifactVersion);
            requestFingerprint = optional(requestFingerprint);
            // Only persisted internal acceptance records may carry the exact transcode target.
            // The generic ProcessingJobRequest intentionally retains its original transport validation.
            boolean typedTranscode = jobType == JobType.TRANSCODE
                    && MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(canonicalTargetOperationRef)
                    && java.util.Objects.equals(MediaTranscodeSubmissionSnapshot.OPERATION_VERSION,
                            canonicalTargetOperationVersion);
            if (!typedTranscode) {
                validateCanonicalTargetOperation(jobType, canonicalTargetOperationRef, canonicalTargetOperationVersion);
            }
            if (version < 1) throw new IllegalArgumentException("version must be positive");
        }

        /** Compatibility constructor for jobs predating first-class target-operation binding. */
        public ProcessingJob(
                String jobId, String requestId, String tenantId, String principalId, String artifactId,
                JobType jobType, String providerId, JobStatus status, Instant createdAt, Instant startedAt,
                Instant completedAt, Map<String, Object> result, String failureCode, long version,
                String expectedArtifactVersion, String requestFingerprint) {
            this(jobId, requestId, tenantId, principalId, artifactId, jobType, providerId, status,
                    createdAt, startedAt, completedAt, result, failureCode, version,
                    expectedArtifactVersion, requestFingerprint, null, null);
        }

        /** Compatibility constructor for historical jobs without a pinned content version. */
        public ProcessingJob(
                String jobId, String requestId, String tenantId, String principalId, String artifactId,
                JobType jobType, String providerId, JobStatus status, Instant createdAt, Instant startedAt,
                Instant completedAt, Map<String, Object> result, String failureCode, long version) {
            this(jobId, requestId, tenantId, principalId, artifactId, jobType, providerId, status,
                    createdAt, startedAt, completedAt, result, failureCode, version, "", "");
        }

        /** Compatibility constructor for jobs that pin a content version but predate request fingerprints. */
        public ProcessingJob(
                String jobId, String requestId, String tenantId, String principalId, String artifactId,
                JobType jobType, String providerId, JobStatus status, Instant createdAt, Instant startedAt,
                Instant completedAt, Map<String, Object> result, String failureCode, long version,
                String expectedArtifactVersion) {
            this(jobId, requestId, tenantId, principalId, artifactId, jobType, providerId, status,
                    createdAt, startedAt, completedAt, result, failureCode, version,
                    expectedArtifactVersion, "");
        }
    }

    /** Durable worker ownership; every re-claim advances the fencing token. */
    public record JobLease(
            String tenantId,
            String jobId,
            String ownerId,
            long fencingToken,
            Instant expiresAt) {
        public JobLease {
            tenantId = required(tenantId, "tenantId");
            jobId = required(jobId, "jobId");
            ownerId = required(ownerId, "ownerId");
            if (fencingToken < 1L) throw new IllegalArgumentException("fencingToken must be positive");
            expiresAt = java.util.Objects.requireNonNull(expiresAt, "expiresAt");
        }
    }

    public record RecoveryCursor(Instant createdAt, String tenantId, String jobId) {
        public RecoveryCursor {
            createdAt = java.util.Objects.requireNonNull(createdAt, "createdAt");
            tenantId = required(tenantId, "tenantId");
            jobId = required(jobId, "jobId");
        }
        public static RecoveryCursor after(ProcessingJob job) {
            return new RecoveryCursor(job.createdAt(), job.tenantId(), job.jobId());
        }
    }

    public enum AttemptFinality { SUCCEEDED, FAILED, NO_EFFECT_PROVEN, UNKNOWN }

    /** Provider identity known before dispatch and safe to persist with the dispatch intent. */
    public record ProviderAttemptIdentity(String providerOperationId, String providerReceiptId) {
        public ProviderAttemptIdentity {
            providerOperationId = required(providerOperationId, "providerOperationId");
            providerReceiptId = required(providerReceiptId, "providerReceiptId");
            if (providerOperationId.length() > 512 || providerReceiptId.length() > 512) {
                throw new IllegalArgumentException("provider attempt identity exceeds its bound");
            }
        }
    }

    /** Exact identity used for an observation-only provider lookup. */
    public record ProviderAttemptQuery(
            String tenantId, String jobId, String requestId, int attemptNumber,
            long fencingToken, String requestFingerprint, String providerId,
            String providerOperationId, String providerReceiptId) {
        public ProviderAttemptQuery {
            tenantId = required(tenantId, "tenantId");
            jobId = required(jobId, "jobId");
            requestId = required(requestId, "requestId");
            if (attemptNumber < 1 || fencingToken < 1) throw new IllegalArgumentException("attempt and fencing token must be positive");
            requestFingerprint = requireSha256(requestFingerprint);
            providerId = required(providerId, "providerId");
            providerOperationId = required(providerOperationId, "providerOperationId");
            providerReceiptId = required(providerReceiptId, "providerReceiptId");
        }
    }

    /** Meaning of a provider-produced binary; callers must not infer this from result JSON or content type. */
    public enum ProviderOutputKind { DELIVERY_PACKAGE }

    /** Verified metadata for a committed provider output; the output bytes stay on a bounded stream. */
    public record ProviderOutputDescriptor(
            ProviderOutputKind kind, String contentType, long byteCount, String sha256, Instant expiresAt) {
        public ProviderOutputDescriptor {
            kind = java.util.Objects.requireNonNull(kind, "kind");
            contentType = required(contentType, "contentType");
            if (!contentType.matches("[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*")) {
                throw new IllegalArgumentException("contentType must be a canonical media type");
            }
            if (byteCount < 1) throw new IllegalArgumentException("byteCount must be positive");
            sha256 = requireSha256(sha256);
            expiresAt = java.util.Objects.requireNonNull(expiresAt, "expiresAt");
        }
    }

    /** Opaque owner-side private package stage used only by atomic transcode reconciliation finalization. */
    public interface StagedTranscodePackage {
        String tenantId();
        String principalId();
        String uploadId();
        String sha256();
        long sizeBytes();
        String contentType();
    }

    /** Closed request identity for the PXD-284 recovered-output command. */
    public record TranscodeReconciliationCommand(
            String tenantId, String principalId, String jobId, String requestId, long expectedJobVersion) {
        public TranscodeReconciliationCommand {
            tenantId = required(tenantId, "tenantId");
            principalId = required(principalId, "principalId");
            jobId = required(jobId, "jobId");
            requestId = required(requestId, "requestId");
            if (expectedJobVersion < 1 || expectedJobVersion > 9_007_199_254_740_991L) {
                throw new IllegalArgumentException("expectedJobVersion must be a positive safe integer");
            }
        }
    }

    /** T04 fence facts supplied only to the host authorization callback; never accepted from HTTP input. */
    public record TranscodeReconciliationFence(
            String requestFingerprint, String acceptedSnapshotRef, String resolvedAttemptId,
            String receiptRef, String fenceRef, long fenceEpoch, long expectedJobVersion,
            long reconcilingJobVersion) {
        public TranscodeReconciliationFence {
            requestFingerprint = required(requestFingerprint, "requestFingerprint");
            acceptedSnapshotRef = required(acceptedSnapshotRef, "acceptedSnapshotRef");
            resolvedAttemptId = required(resolvedAttemptId, "resolvedAttemptId");
            receiptRef = required(receiptRef, "receiptRef");
            fenceRef = required(fenceRef, "fenceRef");
            if (fenceEpoch < 1 || expectedJobVersion < 1 || reconcilingJobVersion < 1) {
                throw new IllegalArgumentException("Transcode reconciliation fence versions must be positive");
            }
        }
    }

    public record TranscodeReconciliationContext(
            TranscodeReconciliationCommand command, MediaTranscodeSubmissionSnapshot snapshot,
            ProcessingAttempt attempt, TranscodeReconciliationFence fence) {
        public TranscodeReconciliationContext {
            java.util.Objects.requireNonNull(command, "command");
            java.util.Objects.requireNonNull(snapshot, "snapshot");
            java.util.Objects.requireNonNull(attempt, "attempt");
            java.util.Objects.requireNonNull(fence, "fence");
        }
    }

    public record TranscodeReconciliationReceipt(
            String outcome, String operationRef, String requestId, String requestFingerprint,
            String receiptRef, String acceptedSnapshotRef, String originalSubmissionFingerprint,
            String resolvedAttemptId, long jobVersion, String outputVersionRef, String packageRegistrationReceiptRef,
            String outputManifestRef, String outputManifestDigest, String t05TransitionRef,
            String terminalJobRevisionRef, String terminalReadbackRef) {
        public TranscodeReconciliationReceipt {
            outcome = required(outcome, "outcome");
            operationRef = required(operationRef, "operationRef");
            requestId = required(requestId, "requestId");
            requestFingerprint = optional(requestFingerprint);
            receiptRef = optional(receiptRef);
            acceptedSnapshotRef = optional(acceptedSnapshotRef);
            originalSubmissionFingerprint = optional(originalSubmissionFingerprint);
            resolvedAttemptId = optional(resolvedAttemptId);
            outputVersionRef = optional(outputVersionRef);
            packageRegistrationReceiptRef = optional(packageRegistrationReceiptRef);
            outputManifestRef = optional(outputManifestRef);
            outputManifestDigest = optional(outputManifestDigest);
            t05TransitionRef = optional(t05TransitionRef);
            terminalJobRevisionRef = optional(terminalJobRevisionRef);
            terminalReadbackRef = optional(terminalReadbackRef);
            if (jobVersion < 0) throw new IllegalArgumentException("jobVersion cannot be negative");
            if (!"SUCCEEDED".equals(outcome) && (!outputVersionRef.isBlank()
                    || !packageRegistrationReceiptRef.isBlank() || !outputManifestRef.isBlank()
                    || !terminalReadbackRef.isBlank())) {
                throw new IllegalArgumentException("Unresolved transcode reconciliation cannot expose package output");
            }
        }
    }

    @FunctionalInterface
    public interface TranscodeReconciliationAuthorization {
        String requireCurrent(TranscodeReconciliationContext context, String packageSha256, long packageBytes);
    }

    public record ProviderAttemptContext(
            String tenantId, String jobId, String requestId, int attemptNumber,
            long fencingToken, String requestFingerprint,
            String providerOperationId, String providerReceiptId) {
        public ProviderAttemptContext {
            tenantId = required(tenantId, "tenantId");
            jobId = required(jobId, "jobId");
            requestId = required(requestId, "requestId");
            if (attemptNumber < 1 || fencingToken < 1) throw new IllegalArgumentException("attempt and fencing token must be positive");
            requestFingerprint = requireSha256(requestFingerprint);
            providerOperationId = optional(providerOperationId);
            providerReceiptId = optional(providerReceiptId);
            if (providerOperationId.isBlank() != providerReceiptId.isBlank()) {
                throw new IllegalArgumentException("provider operation and receipt identities must be bound together");
            }
            if (providerOperationId.length() > 512 || providerReceiptId.length() > 512) {
                throw new IllegalArgumentException("provider attempt identity exceeds its bound");
            }
        }
        public ProviderAttemptContext(
                String tenantId, String jobId, String requestId, int attemptNumber,
                long fencingToken, String requestFingerprint) {
            this(tenantId, jobId, requestId, attemptNumber, fencingToken, requestFingerprint, "", "");
        }
        public static ProviderAttemptContext from(ProcessingAttempt attempt) {
            return new ProviderAttemptContext(attempt.tenantId(), attempt.jobId(), attempt.requestId(),
                    attempt.attemptNumber(), attempt.fencingToken(), attempt.requestFingerprint(),
                    attempt.providerOperationId(), attempt.providerReceiptId());
        }
    }

    /** Typed provider response; legacy maps are deliberately downgraded to UNKNOWN. */
    public record ProviderSubmission(
            AttemptFinality finality, String providerOperationId, String providerReceiptId,
            Map<String, Object> result, String provenanceDigest, Instant observedAt) {
        public ProviderSubmission {
            finality = java.util.Objects.requireNonNull(finality, "finality");
            providerOperationId = optional(providerOperationId);
            providerReceiptId = optional(providerReceiptId);
            result = Map.copyOf(result == null ? Map.of() : result);
            provenanceDigest = optional(provenanceDigest);
            if (finality == AttemptFinality.SUCCEEDED || finality == AttemptFinality.FAILED
                    || finality == AttemptFinality.NO_EFFECT_PROVEN) {
                if (providerOperationId.isBlank() || providerReceiptId.isBlank()
                        || !provenanceDigest.matches("[0-9a-f]{64}") || observedAt == null) {
                    throw new IllegalArgumentException("final submission requires provider receipt and provenance evidence");
                }
            }
            if (finality == AttemptFinality.UNKNOWN && !result.isEmpty()) {
                throw new IllegalArgumentException("unknown submission cannot expose an unverified result");
            }
            if (finality == AttemptFinality.NO_EFFECT_PROVEN && !result.isEmpty()) {
                throw new IllegalArgumentException("no-effect proof cannot carry a processing result");
            }
        }
        public static ProviderSubmission unknown() {
            return new ProviderSubmission(AttemptFinality.UNKNOWN, "", "", Map.of(), "", Instant.now());
        }
    }

    /** Provider's read-only statement bound back to the exact attempt query. */
    public record ProviderAttemptObservation(
            ProviderAttemptQuery query, AttemptFinality finality, String providerReceiptId,
            Map<String, Object> result, String provenanceDigest, Instant observedAt) {
        public ProviderAttemptObservation {
            query = java.util.Objects.requireNonNull(query, "query");
            finality = java.util.Objects.requireNonNull(finality, "finality");
            providerReceiptId = required(providerReceiptId, "providerReceiptId");
            if (!query.providerReceiptId().equals(providerReceiptId)) {
                throw new IllegalArgumentException("provider observation receipt does not match exact query");
            }
            result = Map.copyOf(result == null ? Map.of() : result);
            provenanceDigest = optional(provenanceDigest);
            if ((finality == AttemptFinality.SUCCEEDED || finality == AttemptFinality.FAILED
                    || finality == AttemptFinality.NO_EFFECT_PROVEN)
                    && !provenanceDigest.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("final provider observation requires a provenance SHA-256 digest");
            }
            if (finality == AttemptFinality.NO_EFFECT_PROVEN && !result.isEmpty()) {
                throw new IllegalArgumentException("no-effect proof cannot carry a processing result");
            }
            observedAt = java.util.Objects.requireNonNull(observedAt, "observedAt");
        }
    }

    public record ProcessingAttempt(
            String tenantId, String jobId, String requestId, int attemptNumber,
            long fencingToken, String requestFingerprint, String providerId,
            String providerOperationId, String providerReceiptId, AttemptFinality finality,
            String resultDigest, String provenanceDigest, Instant observedAt,
            AttemptExecutionKind executionKind, String outputSlotId) {
        /** Compatibility constructor for provider-owned attempts. */
        public ProcessingAttempt(
                String tenantId, String jobId, String requestId, int attemptNumber,
                long fencingToken, String requestFingerprint, String providerId,
                String providerOperationId, String providerReceiptId, AttemptFinality finality,
                String resultDigest, String provenanceDigest, Instant observedAt) {
            this(tenantId, jobId, requestId, attemptNumber, fencingToken, requestFingerprint, providerId,
                    providerOperationId, providerReceiptId, finality, resultDigest, provenanceDigest,
                    observedAt, AttemptExecutionKind.PROVIDER, "");
        }

        public ProcessingAttempt {
            tenantId = required(tenantId, "tenantId");
            jobId = required(jobId, "jobId");
            requestId = required(requestId, "requestId");
            if (attemptNumber < 1 || fencingToken < 1) throw new IllegalArgumentException("attempt and fencing token must be positive");
            requestFingerprint = requireSha256(requestFingerprint);
            executionKind = java.util.Objects.requireNonNull(executionKind, "executionKind");
            providerId = optional(providerId);
            providerOperationId = optional(providerOperationId);
            providerReceiptId = optional(providerReceiptId);
            outputSlotId = optionalSnapshotText(outputSlotId, "outputSlotId", 128);
            if (executionKind == AttemptExecutionKind.PROVIDER) {
                providerId = required(providerId, "providerId");
                if (!outputSlotId.isBlank()) {
                    throw new IllegalArgumentException("provider attempts cannot bind a local render output slot");
                }
            } else if (!providerId.isBlank() || !providerOperationId.isBlank() || !providerReceiptId.isBlank()
                    || outputSlotId.isBlank()) {
                throw new IllegalArgumentException(
                        "local render attempts require an output slot and cannot carry provider identity");
            }
            finality = java.util.Objects.requireNonNull(finality, "finality");
            resultDigest = optional(resultDigest);
            provenanceDigest = optional(provenanceDigest);
        }

        public ProviderAttemptQuery query() {
            if (executionKind != AttemptExecutionKind.PROVIDER) {
                throw new IllegalStateException("local render attempts do not have a provider query identity");
            }
            if (providerOperationId.isBlank() || providerReceiptId.isBlank()) {
                throw new IllegalStateException("attempt has no persisted provider operation and receipt identity");
            }
            return new ProviderAttemptQuery(tenantId, jobId, requestId, attemptNumber, fencingToken,
                    requestFingerprint, providerId, providerOperationId, providerReceiptId);
        }
    }

    /** A durable Media execution attempt. A DISPATCH_INTENT is persisted before its effect boundary. */
    public record JobAttempt(
            String tenantId,
            String jobId,
            int attemptNumber,
            String providerId,
            String requestId,
            long fencingToken,
            JobAttemptStatus status,
            Instant createdAt,
            Instant completedAt,
            String outcomeCode,
            AttemptExecutionKind executionKind) {
        /** Compatibility constructor for existing provider-owned attempt callers. */
        public JobAttempt(
                String tenantId, String jobId, int attemptNumber, String providerId, String requestId,
                long fencingToken, JobAttemptStatus status, Instant createdAt, Instant completedAt,
                String outcomeCode) {
            this(tenantId, jobId, attemptNumber, providerId, requestId, fencingToken, status,
                    createdAt, completedAt, outcomeCode, AttemptExecutionKind.PROVIDER);
        }

        public JobAttempt {
            tenantId = required(tenantId, "tenantId");
            jobId = required(jobId, "jobId");
            executionKind = java.util.Objects.requireNonNull(executionKind, "executionKind");
            providerId = optional(providerId);
            if (executionKind == AttemptExecutionKind.PROVIDER) {
                providerId = required(providerId, "providerId");
            } else if (!providerId.isBlank()) {
                throw new IllegalArgumentException("local render attempt cannot carry provider identity");
            }
            requestId = required(requestId, "requestId");
            if (attemptNumber < 1) throw new IllegalArgumentException("attemptNumber must be positive");
            if (fencingToken < 1) throw new IllegalArgumentException("fencingToken must be positive");
            status = java.util.Objects.requireNonNull(status, "status");
            createdAt = createdAt == null ? Instant.now() : createdAt;
            outcomeCode = optional(outcomeCode);
        }
    }

    /** Result of atomically claiming a newly accepted job and persisting its first dispatch intent. */
    public record StartedJobAttempt(ProcessingJob job, JobLease lease, JobAttempt attempt) {
        public StartedJobAttempt {
            job = java.util.Objects.requireNonNull(job, "job");
            lease = java.util.Objects.requireNonNull(lease, "lease");
            attempt = java.util.Objects.requireNonNull(attempt, "attempt");
            if (!job.tenantId().equals(lease.tenantId()) || !job.jobId().equals(lease.jobId())
                    || !job.tenantId().equals(attempt.tenantId()) || !job.jobId().equals(attempt.jobId())
                    || lease.fencingToken() != attempt.fencingToken()) {
                throw new IllegalArgumentException("started job, attempt, and lease identities must match");
            }
        }
    }

    public record StreamSessionRequest(
            String tenantId,
            String principalId,
            String correlationId,
            StreamKind streamKind,
            String providerHint,
            long maximumBufferedBytes,
            Duration leaseDuration,
            Map<String, Object> metadata,
            MediaGovernanceContext governanceContext,
            String clockDomainRef) {
        public StreamSessionRequest {
            tenantId = required(tenantId, "tenantId");
            principalId = required(principalId, "principalId");
            correlationId = required(correlationId, "correlationId");
            streamKind = java.util.Objects.requireNonNull(streamKind, "streamKind");
            providerHint = optional(providerHint);
            if (maximumBufferedBytes < 1 || maximumBufferedBytes > 1_073_741_824L) {
                throw new IllegalArgumentException("maximumBufferedBytes must be between 1 and 1073741824");
            }
            if (leaseDuration == null || leaseDuration.isZero() || leaseDuration.isNegative()
                    || leaseDuration.compareTo(Duration.ofHours(1)) > 0) {
                throw new IllegalArgumentException("leaseDuration must be between 1 ms and 1 hour");
            }
            metadata = Map.copyOf(metadata == null ? Map.of() : metadata);
            governanceContext = governanceContext == null
                    ? MediaGovernanceContext.compatibilityDefault() : governanceContext;
            if (clockDomainRef != null && !validStreamClockDomainRef(clockDomainRef)) {
                throw new IllegalArgumentException("clockDomainRef must be a bounded opaque source-clock identifier");
            }
        }

        public StreamSessionRequest(
                String tenantId, String principalId, String correlationId, StreamKind streamKind,
                String providerHint, long maximumBufferedBytes, Duration leaseDuration,
                Map<String, Object> metadata, MediaGovernanceContext governanceContext) {
            this(tenantId, principalId, correlationId, streamKind, providerHint,
                    maximumBufferedBytes, leaseDuration, metadata, governanceContext, null);
        }

        public StreamSessionRequest(
                String tenantId, String principalId, String correlationId, StreamKind streamKind,
                String providerHint, long maximumBufferedBytes, Duration leaseDuration,
                Map<String, Object> metadata) {
            this(tenantId, principalId, correlationId, streamKind, providerHint,
                    maximumBufferedBytes, leaseDuration, metadata,
                    MediaGovernanceContext.compatibilityDefault(), null);
        }
    }

    /** Internal CREATE_NEW input; deliberately absent from legacy REST and SDK request shapes. */
    public record CanonicalStreamSessionOpenRequest(
            StreamSessionRequest sessionRequest,
            String sourceRef,
            long sequenceStart) {
        public CanonicalStreamSessionOpenRequest {
            sessionRequest = java.util.Objects.requireNonNull(sessionRequest, "sessionRequest");
            if (!validOpaqueVersionedReference(sourceRef)) {
                throw new IllegalArgumentException("sourceRef must be a bounded opaque versioned reference");
            }
            if (sequenceStart < 0 || sequenceStart > 9_007_199_254_740_991L) {
                throw new IllegalArgumentException("sequenceStart must be between 0 and 9007199254740991");
            }
            if (sessionRequest.clockDomainRef() == null) {
                throw new IllegalArgumentException("canonical stream session requires a clockDomainRef binding");
            }
        }
    }

    public enum SourcePresentationTimeStatus { KNOWN, UNKNOWN }

    /** Exact internal source-reported video presentation-time observation; carries no trust decision. */
    public record SourcePresentationTime(
            SourcePresentationTimeStatus status,
            Long ticks,
            Long timebaseNumerator,
            Long timebaseDenominator,
            String clockId,
            String unknownReason) {
        public SourcePresentationTime {
            status = java.util.Objects.requireNonNull(status, "status");
            if (status == SourcePresentationTimeStatus.KNOWN) {
                if (ticks == null || timebaseNumerator == null || timebaseNumerator <= 0
                        || timebaseDenominator == null || timebaseDenominator <= 0
                        || !validSourceClockId(clockId) || unknownReason != null) {
                    throw new IllegalArgumentException(
                            "known source presentation time requires signed ticks, a positive rational, and a bounded opaque clockId");
                }
            } else if (ticks != null || timebaseNumerator != null || timebaseDenominator != null
                    || clockId != null || unknownReason == null || unknownReason.isBlank()
                    || !validUnknownPresentationTimeReason(unknownReason)) {
                throw new IllegalArgumentException(
                        "unknown source presentation time requires only a bounded nonblank reason");
            }
        }

        public static SourcePresentationTime known(
                long ticks, long timebaseNumerator, long timebaseDenominator, String clockId) {
            return new SourcePresentationTime(SourcePresentationTimeStatus.KNOWN,
                    ticks, timebaseNumerator, timebaseDenominator, clockId, null);
        }

        public static SourcePresentationTime unknown(String reason) {
            return new SourcePresentationTime(SourcePresentationTimeStatus.UNKNOWN,
                    null, null, null, null, reason);
        }

        private static boolean validSourceClockId(String value) {
            return value != null && value.length() <= 128
                    && value.matches("[A-Za-z0-9][A-Za-z0-9._:-]*");
        }

        private static boolean validUnknownPresentationTimeReason(String value) {
            if (value.codePointCount(0, value.length()) > 256) return false;
            for (int index = 0; index < value.length(); index++) {
                char current = value.charAt(index);
                if (current == '\0') return false;
                if (Character.isHighSurrogate(current)) {
                    if (index + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(index + 1))) return false;
                    index++;
                } else if (Character.isLowSurrogate(current)) {
                    return false;
                }
            }
            return true;
        }
    }

    /** Store-issued lease epoch and remaining reconnect allowance. Absent on legacy sessions. */
    public record StreamLeaseAuthority(String leaseVersion, long fencingToken, int reconnectBudgetRemaining) {
        public StreamLeaseAuthority {
            if (leaseVersion == null || !leaseVersion.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                    || fencingToken < 1 || fencingToken > 9_007_199_254_740_991L
                    || reconnectBudgetRemaining < 0 || reconnectBudgetRemaining > 1_000) {
                throw new IllegalArgumentException("Invalid stream lease authority");
            }
        }
    }

    public record StreamSession(
            String tenantId,
            String sessionId,
            String principalId,
            StreamKind streamKind,
            String providerId,
            StreamState state,
            long lastSequence,
            long bufferedBytes,
            long maximumBufferedBytes,
            int reconnectCount,
            Instant leaseExpiresAt,
            Instant createdAt,
            Instant updatedAt,
            Instant closedAt,
            Map<String, Object> metadata,
            long version,
            String sequenceTokenHash,
            long acknowledgementRevision,
            StreamFinality finality,
            Long inFlightSequence,
            String inFlightAttemptId,
            String sourceVersion,
            Long sourceCursor,
            SourcePresentationTime sourcePresentationTime,
            String clockDomainRef,
            String sourceRef,
            long sequenceStart,
            StreamFrameModality inFlightFrameModality,
            StreamFrameModality lastFrameModality,
            StreamLeaseAuthority leaseAuthority) {
        public StreamSession {
            tenantId = required(tenantId, "tenantId");
            sessionId = required(sessionId, "sessionId");
            principalId = required(principalId, "principalId");
            streamKind = java.util.Objects.requireNonNull(streamKind, "streamKind");
            providerId = required(providerId, "providerId");
            state = java.util.Objects.requireNonNull(state, "state");
            if (lastSequence < -1 || bufferedBytes < 0 || maximumBufferedBytes < 1 || reconnectCount < 0) {
                throw new IllegalArgumentException("stream counters are invalid");
            }
            if (sequenceStart < 0 || sequenceStart > 9_007_199_254_740_991L
                    || (sourceRef == null && sequenceStart != 0)
                    || (sourceRef != null && !validOpaqueVersionedReference(sourceRef))
                    || lastSequence < sequenceStart - 1) {
                throw new IllegalArgumentException("stream source binding or initial sequence is invalid");
            }
            createdAt = createdAt == null ? Instant.now() : createdAt;
            updatedAt = updatedAt == null ? createdAt : updatedAt;
            metadata = Map.copyOf(metadata == null ? Map.of() : metadata);
            sequenceTokenHash = optional(sequenceTokenHash);
            finality = finality == null ? StreamFinality.NONE : finality;
            inFlightAttemptId = optional(inFlightAttemptId);
            if (streamKind != StreamKind.MULTIMODAL
                    && (inFlightFrameModality != null || lastFrameModality != null)) {
                throw new IllegalArgumentException("per-frame modality is only valid for MULTIMODAL sessions");
            }
            if (inFlightFrameModality != null && inFlightSequence == null) {
                throw new IllegalArgumentException("in-flight frame modality requires a reserved sequence");
            }
            if (lastFrameModality != null && lastSequence < sequenceStart) {
                throw new IllegalArgumentException("last frame modality requires an acknowledged sequence");
            }
            if ((sourceVersion == null) != (sourceCursor == null)
                    || sourceVersion != null && (!validSourceVersion(sourceVersion) || sourceCursor < 0
                            || sourceCursor == Long.MAX_VALUE)) {
                throw new IllegalArgumentException("stream source checkpoint must contain a bounded version and nonnegative cursor");
            }
            if (sourcePresentationTime != null
                    && (sourceVersion == null || (streamKind != StreamKind.VIDEO
                            && (streamKind != StreamKind.MULTIMODAL
                                    || lastFrameModality != StreamFrameModality.VIDEO)))) {
                throw new IllegalArgumentException(
                        "source presentation time requires a source-bound VIDEO frame or MULTIMODAL VIDEO ACK");
            }
            if (clockDomainRef != null && !validStreamClockDomainRef(clockDomainRef)) {
                throw new IllegalArgumentException("clockDomainRef must be a bounded opaque source-clock identifier");
            }
            if (clockDomainRef != null && sourcePresentationTime != null
                    && sourcePresentationTime.status() == SourcePresentationTimeStatus.KNOWN
                    && !clockDomainRef.equals(sourcePresentationTime.clockId())) {
                throw new IllegalArgumentException(
                        "source presentation-time clockId must match the session clockDomainRef");
            }
            if ((!sequenceTokenHash.isEmpty() && !sequenceTokenHash.matches("[0-9a-f]{64}"))
                    || acknowledgementRevision < 0
                    || (inFlightSequence == null) != inFlightAttemptId.isEmpty()
                    || inFlightSequence != null && (inFlightSequence < 0
                            || lastSequence == Long.MAX_VALUE || inFlightSequence != lastSequence + 1
                            || finality == StreamFinality.FINAL_ACKNOWLEDGED
                            || inFlightAttemptId.length() > 128
                            || inFlightAttemptId.chars().anyMatch(Character::isISOControl))) {
                throw new IllegalArgumentException("stream acknowledgement fields exceed bounds");
            }
            if (version < 1) throw new IllegalArgumentException("version must be positive");
        }

        /** Compatibility constructor for sessions without a store-issued lease authority. */
        public StreamSession(String tenantId, String sessionId, String principalId, StreamKind streamKind,
                String providerId, StreamState state, long lastSequence, long bufferedBytes,
                long maximumBufferedBytes, int reconnectCount, Instant leaseExpiresAt, Instant createdAt,
                Instant updatedAt, Instant closedAt, Map<String, Object> metadata, long version,
                String sequenceTokenHash, long acknowledgementRevision, StreamFinality finality,
                Long inFlightSequence, String inFlightAttemptId, String sourceVersion, Long sourceCursor,
                SourcePresentationTime sourcePresentationTime, String clockDomainRef, String sourceRef,
                long sequenceStart, StreamFrameModality inFlightFrameModality, StreamFrameModality lastFrameModality) {
            this(tenantId, sessionId, principalId, streamKind, providerId, state, lastSequence, bufferedBytes,
                    maximumBufferedBytes, reconnectCount, leaseExpiresAt, createdAt, updatedAt, closedAt, metadata,
                    version, sequenceTokenHash, acknowledgementRevision, finality, inFlightSequence, inFlightAttemptId,
                    sourceVersion, sourceCursor, sourcePresentationTime, clockDomainRef, sourceRef, sequenceStart,
                    inFlightFrameModality, lastFrameModality, null);
        }

        public StreamSession withLeaseAuthority(StreamLeaseAuthority authority) {
            return new StreamSession(tenantId, sessionId, principalId, streamKind, providerId, state, lastSequence,
                    bufferedBytes, maximumBufferedBytes, reconnectCount, leaseExpiresAt, createdAt, updatedAt,
                    closedAt, metadata, version, sequenceTokenHash, acknowledgementRevision, finality, inFlightSequence,
                    inFlightAttemptId, sourceVersion, sourceCursor, sourcePresentationTime, clockDomainRef, sourceRef,
                    sequenceStart, inFlightFrameModality, lastFrameModality, authority);
        }

        /** Compatibility constructor retaining the pre-modality canonical record signature. */
        public StreamSession(String tenantId, String sessionId, String principalId, StreamKind streamKind,
                String providerId, StreamState state, long lastSequence, long bufferedBytes,
                long maximumBufferedBytes, int reconnectCount, Instant leaseExpiresAt, Instant createdAt,
                Instant updatedAt, Instant closedAt, Map<String, Object> metadata, long version,
                String sequenceTokenHash, long acknowledgementRevision, StreamFinality finality,
                Long inFlightSequence, String inFlightAttemptId, String sourceVersion, Long sourceCursor,
                SourcePresentationTime sourcePresentationTime, String clockDomainRef, String sourceRef,
                long sequenceStart) {
            this(tenantId, sessionId, principalId, streamKind, providerId, state, lastSequence, bufferedBytes,
                    maximumBufferedBytes, reconnectCount, leaseExpiresAt, createdAt, updatedAt, closedAt,
                    metadata, version, sequenceTokenHash, acknowledgementRevision, finality,
                    inFlightSequence, inFlightAttemptId, sourceVersion, sourceCursor, sourcePresentationTime,
                    clockDomainRef, sourceRef, sequenceStart, null, null);
        }

        public StreamSession(String tenantId, String sessionId, String principalId, StreamKind streamKind,
                String providerId, StreamState state, long lastSequence, long bufferedBytes,
                long maximumBufferedBytes, int reconnectCount, Instant leaseExpiresAt, Instant createdAt,
                Instant updatedAt, Instant closedAt, Map<String, Object> metadata, long version,
                String sequenceTokenHash, long acknowledgementRevision, StreamFinality finality,
                Long inFlightSequence, String inFlightAttemptId, String sourceVersion, Long sourceCursor,
                SourcePresentationTime sourcePresentationTime, String clockDomainRef) {
            this(tenantId, sessionId, principalId, streamKind, providerId, state, lastSequence, bufferedBytes,
                    maximumBufferedBytes, reconnectCount, leaseExpiresAt, createdAt, updatedAt, closedAt,
                    metadata, version, sequenceTokenHash, acknowledgementRevision, finality,
                    inFlightSequence, inFlightAttemptId, sourceVersion, sourceCursor,
                    sourcePresentationTime, clockDomainRef, null, 0);
        }

        public StreamSession(String tenantId, String sessionId, String principalId, StreamKind streamKind,
                String providerId, StreamState state, long lastSequence, long bufferedBytes,
                long maximumBufferedBytes, int reconnectCount, Instant leaseExpiresAt, Instant createdAt,
                Instant updatedAt, Instant closedAt, Map<String, Object> metadata, long version,
                String sequenceTokenHash, long acknowledgementRevision, StreamFinality finality,
                Long inFlightSequence, String inFlightAttemptId, String sourceVersion, Long sourceCursor) {
            this(tenantId, sessionId, principalId, streamKind, providerId, state, lastSequence, bufferedBytes,
                    maximumBufferedBytes, reconnectCount, leaseExpiresAt, createdAt, updatedAt, closedAt,
                    metadata, version, sequenceTokenHash, acknowledgementRevision, finality,
                    inFlightSequence, inFlightAttemptId, sourceVersion, sourceCursor, null, null);
        }

        public StreamSession(String tenantId, String sessionId, String principalId, StreamKind streamKind,
                String providerId, StreamState state, long lastSequence, long bufferedBytes,
                long maximumBufferedBytes, int reconnectCount, Instant leaseExpiresAt, Instant createdAt,
                Instant updatedAt, Instant closedAt, Map<String, Object> metadata, long version,
                String sequenceTokenHash, long acknowledgementRevision, StreamFinality finality,
                Long inFlightSequence, String inFlightAttemptId, String sourceVersion, Long sourceCursor,
                SourcePresentationTime sourcePresentationTime) {
            this(tenantId, sessionId, principalId, streamKind, providerId, state, lastSequence, bufferedBytes,
                    maximumBufferedBytes, reconnectCount, leaseExpiresAt, createdAt, updatedAt, closedAt,
                    metadata, version, sequenceTokenHash, acknowledgementRevision, finality,
                    inFlightSequence, inFlightAttemptId, sourceVersion, sourceCursor, sourcePresentationTime, null);
        }

        public StreamSession(String tenantId, String sessionId, String principalId, StreamKind streamKind,
                String providerId, StreamState state, long lastSequence, long bufferedBytes,
                long maximumBufferedBytes, int reconnectCount, Instant leaseExpiresAt, Instant createdAt,
                Instant updatedAt, Instant closedAt, Map<String, Object> metadata, long version,
                String sequenceTokenHash, long acknowledgementRevision, StreamFinality finality,
                Long inFlightSequence, String inFlightAttemptId) {
            this(tenantId, sessionId, principalId, streamKind, providerId, state, lastSequence, bufferedBytes,
                    maximumBufferedBytes, reconnectCount, leaseExpiresAt, createdAt, updatedAt, closedAt,
                    metadata, version, sequenceTokenHash, acknowledgementRevision, finality,
                    inFlightSequence, inFlightAttemptId, null, null, null, null);
        }

        public StreamSession(String tenantId, String sessionId, String principalId, StreamKind streamKind,
                String providerId, StreamState state, long lastSequence, long bufferedBytes,
                long maximumBufferedBytes, int reconnectCount, Instant leaseExpiresAt, Instant createdAt,
                Instant updatedAt, Instant closedAt, Map<String, Object> metadata, long version) {
            this(tenantId, sessionId, principalId, streamKind, providerId, state, lastSequence,
                    bufferedBytes, maximumBufferedBytes, reconnectCount, leaseExpiresAt, createdAt,
                    updatedAt, closedAt, metadata, version, "", 0, StreamFinality.NONE, null, "");
        }

        public StreamSession(String tenantId, String sessionId, String principalId, StreamKind streamKind,
                String providerId, StreamState state, long lastSequence, long bufferedBytes,
                long maximumBufferedBytes, int reconnectCount, Instant leaseExpiresAt, Instant createdAt,
                Instant updatedAt, Instant closedAt, Map<String, Object> metadata, long version,
                String sequenceTokenHash, long acknowledgementRevision, StreamFinality finality) {
            this(tenantId, sessionId, principalId, streamKind, providerId, state, lastSequence,
                    bufferedBytes, maximumBufferedBytes, reconnectCount, leaseExpiresAt, createdAt,
                    updatedAt, closedAt, metadata, version, sequenceTokenHash, acknowledgementRevision,
                    finality, null, "");
        }
    }

    public enum StreamFinality { NONE, FINAL_ACKNOWLEDGED, UNKNOWN }

    /** P1 receipt tuple emitted by the PostgreSQL stream-session state authority for one exact row read. */
    public record StreamSessionReadSnapshot(String sessionId, String storedState, long version, Instant observedAt) {
        private static final String AUTHORITY_REF = "media.authority.stream-session-store.postgresql.v1";
        private static final String READ_VERSION_PREFIX = "postgresql-stream-session-row-v1:";
        private static final String EVIDENCE_REF_PREFIX = "media.evidence.stream-session-row.v1:";

        public StreamSessionReadSnapshot {
            sessionId = required(sessionId, "sessionId");
            if (version < 1) throw new IllegalArgumentException("version must be positive");
            observedAt = java.util.Objects.requireNonNull(observedAt, "observedAt");
        }

        public String readVersion() { return READ_VERSION_PREFIX + version; }
        public String stateAuthorityRef() { return AUTHORITY_REF; }
        public String stateEvidenceRef() { return EVIDENCE_REF_PREFIX + readVersion(); }
    }

    public record StreamSessionRegistration(StreamSession session, String connectionToken) {
        public StreamSessionRegistration {
            session = java.util.Objects.requireNonNull(session, "session");
            connectionToken = required(connectionToken, "connectionToken");
        }
    }

    public record StreamFrame(
            String tenantId,
            String sessionId,
            String connectionToken,
            long sequence,
            byte[] payload,
            boolean endOfStream,
            Instant receivedAt,
            String sourceVersion,
            Long sourceCursor,
            SourcePresentationTime sourcePresentationTime,
            StreamFrameModality modality) {
        public StreamFrame {
            tenantId = required(tenantId, "tenantId");
            sessionId = required(sessionId, "sessionId");
            connectionToken = required(connectionToken, "connectionToken");
            if (sequence < 0) throw new IllegalArgumentException("sequence must not be negative");
            payload = payload == null ? new byte[0] : payload.clone();
            if (payload.length == 0 && !endOfStream) throw new IllegalArgumentException("non-terminal stream frame requires payload");
            if ((sourceVersion == null) != (sourceCursor == null)
                    || sourceVersion != null && (!validSourceVersion(sourceVersion) || sourceCursor < 0
                            || sourceCursor == Long.MAX_VALUE)) {
                throw new IllegalArgumentException("stream frame source position must contain a bounded version and nonnegative cursor");
            }
            if (sourcePresentationTime != null && sourceVersion == null) {
                throw new IllegalArgumentException("source presentation time requires an exact source-bound frame");
            }
            receivedAt = receivedAt == null ? Instant.now() : receivedAt;
        }
        public StreamFrame(String tenantId, String sessionId, String connectionToken, long sequence,
                byte[] payload, boolean endOfStream, Instant receivedAt,
                String sourceVersion, Long sourceCursor, SourcePresentationTime sourcePresentationTime) {
            this(tenantId, sessionId, connectionToken, sequence, payload, endOfStream, receivedAt,
                    sourceVersion, sourceCursor, sourcePresentationTime, null);
        }
        public StreamFrame(String tenantId, String sessionId, String connectionToken, long sequence,
                byte[] payload, boolean endOfStream, Instant receivedAt,
                String sourceVersion, Long sourceCursor) {
            this(tenantId, sessionId, connectionToken, sequence, payload, endOfStream, receivedAt,
                    sourceVersion, sourceCursor, null);
        }
        public StreamFrame(String tenantId, String sessionId, String connectionToken, long sequence,
                byte[] payload, boolean endOfStream, Instant receivedAt) {
            this(tenantId, sessionId, connectionToken, sequence, payload, endOfStream, receivedAt, null, null);
        }
        @Override public byte[] payload() { return payload.clone(); }
    }

    private static boolean validSourceVersion(String value) {
        if (value.isBlank() || value.codePointCount(0, value.length()) > 384) return false;
        int first = value.codePointAt(0);
        int last = value.codePointBefore(value.length());
        return !(Character.isWhitespace(first) || Character.isSpaceChar(first)
                || Character.isWhitespace(last) || Character.isSpaceChar(last));
    }

    private static boolean validOpaqueVersionedReference(String value) {
        if (value == null || value.isEmpty() || value.codePointCount(0, value.length()) > 384) return false;
        int first = value.codePointAt(0);
        int last = value.codePointBefore(value.length());
        if (Character.isWhitespace(first) || Character.isSpaceChar(first)
                || Character.isWhitespace(last) || Character.isSpaceChar(last)) return false;
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (Character.isISOControl(current)) return false;
            if (Character.isHighSurrogate(current)) {
                if (index + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(index + 1))) return false;
                index++;
            } else if (Character.isLowSurrogate(current)) {
                return false;
            }
        }
        return true;
    }

    private static boolean validStreamClockDomainRef(String value) {
        return value != null && value.length() <= 128
                && value.matches("[A-Za-z0-9][A-Za-z0-9._:-]*");
    }

    public record StreamAck(long acceptedSequence, long bufferedBytes, boolean backpressured) {
        public StreamAck {
            if (acceptedSequence < 0 || bufferedBytes < 0) throw new IllegalArgumentException("stream acknowledgement counters are invalid");
        }
    }

    /** Store-atomic disposition for an idempotent upload begin. */
    public record UploadBeginResult(UploadSession session, boolean created) {
        public UploadBeginResult { java.util.Objects.requireNonNull(session, "session"); }
    }

    /** Store-atomic disposition for upload finalization. */
    public record UploadCompletionResult(MediaArtifact artifact, boolean completedNow) {
        public UploadCompletionResult { java.util.Objects.requireNonNull(artifact, "artifact"); }
    }

    /** Store-atomic disposition for upload finalization and first artifact-row registration. */
    public record ArtifactCompletionResult(
            MediaArtifact artifact, boolean completedNow, boolean artifactCreatedNow) {
        public ArtifactCompletionResult { java.util.Objects.requireNonNull(artifact, "artifact"); }
    }

    /**
     * Owner-scoped durable upload lookup by the exact idempotency key. The fingerprint is the canonical upload
     * request fingerprint persisted by the artifact store, not a rights decision or proof that a render may be retried.
     * A completed receipt carries the exact current artifact row; incomplete states and absence do not establish that
     * no earlier render effect occurred or that retry is safe.
     */
    public record UploadReceipt(
            UploadSession session,
            String idempotencyKey,
            String requestFingerprint,
            String artifactId,
            java.util.Optional<MediaArtifact> artifact) {
        public UploadReceipt {
            session = java.util.Objects.requireNonNull(session, "session");
            idempotencyKey = required(idempotencyKey, "idempotencyKey");
            requestFingerprint = required(requestFingerprint, "requestFingerprint");
            if (!requestFingerprint.matches("sha256:[0-9a-f]{64}")) {
                throw new IllegalArgumentException("requestFingerprint must be sha256:<64 lowercase hex>");
            }
            artifactId = optional(artifactId);
            artifact = artifact == null ? java.util.Optional.empty() : artifact;
            if (session.status() == UploadStatus.COMPLETED) {
                if (session.bytesReceived() != session.expectedSizeBytes() || artifactId.isBlank()) {
                    throw new IllegalArgumentException("completed upload receipt must bind all bytes and an artifact id");
                }
                MediaArtifact value = artifact.orElseThrow(
                        () -> new IllegalArgumentException("completed upload receipt requires exact artifact readback"));
                if (!session.tenantId().equals(value.tenantId())
                        || !session.principalId().equals(value.principalId())
                        || !artifactId.equals(value.artifactId())
                        || session.expectedSizeBytes() != value.sizeBytes()
                        || !session.expectedSha256().equals(value.sha256())
                        || !session.fileName().equals(value.fileName())
                        || !session.contentType().equals(value.contentType())
                        || !session.classification().equals(value.classification())
                        || !session.metadata().equals(value.metadata())) {
                    throw new IllegalArgumentException("completed upload receipt artifact does not match its persisted session");
                }
            } else if (!artifactId.isBlank() || artifact.isPresent()) {
                throw new IllegalArgumentException("incomplete upload receipt cannot claim an artifact");
            }
        }
    }

    /** Exact consent-backed pair publication refused at the artifact owner's commit boundary. */
    public static final class LiveOutputConsentRefusedException extends RuntimeException {
        public LiveOutputConsentRefusedException() { super("Live-session consent is no longer current at publication"); }
    }

    public interface MediaArtifactStore extends AutoCloseable {
        String storeId();

        default MediaRecorderCreditRegistration.Receipt registerRecorderCredit(
                MediaRecorderCreditRegistration.Request request, byte[] png,
                MediaRecorderCreditRegistration.Authority authority) {
            throw new UnsupportedOperationException("Exact recorder credit registration is unavailable");
        }

        default Optional<MediaRecorderCreditRegistration.Receipt> findRecorderCreditRegistration(
                MediaRecorderCreditRegistration.Request request, MediaRecorderCreditRegistration.Authority authority) {
            throw new UnsupportedOperationException("Exact recorder credit registration readback is unavailable");
        }

        /**
         * Resolves a committed credit registration from its immutable timeline selectors and the caller's current
         * tenant/principal. Implementations must verify every selector against the persisted original request and
         * receipt, then recheck current authorization before returning it. They must never reconstruct request fields.
         */
        default Optional<MediaRecorderCreditRegistration.Receipt> findRecorderCreditRegistrationByTimelineSelectors(
                String tenantId, String principalId,
                MediaProjectTimelineContracts.RegisteredCreditSource selectors,
                MediaRecorderCreditRegistration.Authority authority) {
            throw new UnsupportedOperationException("Selector-based recorder credit readback is unavailable");
        }
        UploadSession begin(UploadRequest request, String idempotencyKey);
        /** Begins an upload with its immutable host-derived lifecycle workspace attribution. */
        default UploadSession begin(UploadRequest request, String idempotencyKey, String workspaceId) {
            requireWorkspaceAttributionSupport(workspaceId);
            return begin(request, idempotencyKey);
        }
        default UploadBeginResult beginWithDisposition(UploadRequest request, String idempotencyKey) {
            throw new UnsupportedOperationException("Atomic upload begin disposition is not supported by this store");
        }
        /** Begins or replays an upload while preserving its immutable host-derived workspace target. */
        default UploadBeginResult beginWithDisposition(
                UploadRequest request, String idempotencyKey, String workspaceId) {
            requireWorkspaceAttributionSupport(workspaceId);
            return beginWithDisposition(request, idempotencyKey);
        }
        default UploadBeginResult beginWithDisposition(UploadRequest request, String idempotencyKey,
                String workspaceId, MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound upload begin is not supported by this store");
        }
        /** Trusted runtime registration of one exact provider attempt's immutable delivery package. */
        default UploadBeginResult beginDeliveryPackage(
                UploadRequest request, String idempotencyKey, String eventClassification, String originCorrelationId) {
            throw new UnsupportedOperationException("Attempt-scoped delivery package registration is not supported");
        }
        /** Begins an output for an authenticated, currently fenced cross-modal dispatch. */
        default UploadBeginResult beginCrossModalResult(UploadRequest request, String idempotencyKey,
                String eventClassification, String originCorrelationId, String workspaceId, ProviderAttemptContext attempt) {
            throw new UnsupportedOperationException("Attempt-scoped cross-modal registration is unavailable");
        }
        /** Completes only the output bound to the same authenticated dispatch and workspace. */
        default ArtifactCompletionResult completeCrossModalResult(String tenantId, String principalId, String uploadId,
                String eventClassification, String workspaceId, ProviderAttemptContext attempt) {
            throw new UnsupportedOperationException("Attempt-scoped cross-modal completion is unavailable");
        }
        /** Begins an exact private output upload that remains unregistered until the paired T05 job transaction. */
        default UploadSession beginReconciledDeliveryPackage(UploadRequest request, String attemptId) {
            throw new UnsupportedOperationException("Private reconciled delivery staging is not supported");
        }
        /** Begins reconciled output staging with its parent job's immutable lifecycle workspace. */
        default UploadSession beginReconciledDeliveryPackage(
                UploadRequest request, String attemptId, String workspaceId) {
            requireWorkspaceAttributionSupport(workspaceId);
            return beginReconciledDeliveryPackage(request, attemptId);
        }
        /** Completes and privately stages one reconciled output without inserting artifact metadata. */
        default StagedTranscodePackage stageReconciledDeliveryPackage(
                String tenantId, String principalId, String uploadId) {
            throw new UnsupportedOperationException("Private reconciled delivery staging is not supported");
        }
        /** Creates the upload and its native upload-started intent together; a replay emits no new intent. */
        default UploadBeginResult beginWithLifecycleIntent(
                UploadRequest request, String idempotencyKey, String eventClassification,
                String originCorrelationId) {
            throw new UnsupportedOperationException(
                    "Atomic upload-started lifecycle intent with trusted correlation is not supported by this store");
        }
        /** Creates the upload and its lifecycle intent with host-derived immutable workspace attribution. */
        default UploadBeginResult beginWithLifecycleIntent(
                UploadRequest request, String idempotencyKey, String eventClassification,
                String originCorrelationId, String workspaceId) {
            requireWorkspaceAttributionSupport(workspaceId);
            return beginWithLifecycleIntent(request, idempotencyKey, eventClassification, originCorrelationId);
        }
        default UploadBeginResult beginWithLifecycleIntent(UploadRequest request, String idempotencyKey,
                String eventClassification, String originCorrelationId, String workspaceId,
                MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound upload begin is not supported by this store");
        }
        /** Registers an internal live-session output with its persisted parent session workspace. */
        default UploadBeginResult beginLiveSessionOutput(
                UploadRequest request, String idempotencyKey, String eventClassification,
                String originCorrelationId, String workspaceId) {
            requireWorkspaceAttributionSupport(workspaceId);
            return beginLiveSessionOutput(request, idempotencyKey, eventClassification, originCorrelationId);
        }
        /** DEV_ONLY staging using the exact parent capability validated by the live-session owner. */
        default UploadBeginResult beginLiveSessionOutput(
                UploadRequest request, String idempotencyKey, String eventClassification,
                String originCorrelationId, LiveSessionOutputParent parent) {
            throw new UnsupportedOperationException("Owner-bound live-session output staging is unavailable");
        }
        /** Registers an attempt-scoped package with its host-derived lifecycle workspace. */
        default UploadBeginResult beginDeliveryPackage(
                UploadRequest request, String idempotencyKey, String eventClassification,
                String originCorrelationId, String workspaceId) {
            requireWorkspaceAttributionSupport(workspaceId);
            return beginDeliveryPackage(request, idempotencyKey, eventClassification, originCorrelationId);
        }
        /**
         * Aborts one exact private TRANSCODE delivery upload. The caller may invoke this only when the matching
         * beginDeliveryPackage disposition reports {@code created=true}; stores must additionally bind the exact
         * tenant, principal, upload ID, idempotency key and persisted attempt ID, fence append/finalize, and make
         * retries idempotent. Returns true when that exact upload is ABORTED, including an already-aborted retry;
         * returns false when the upload is not owned by this attempt or has advanced beyond an abortable state.
         */
        default boolean abortDeliveryPackage(
                String tenantId, String principalId, String uploadId, String attemptId) {
            throw new UnsupportedOperationException("Attempt-scoped delivery package abort is not supported");
        }

        private static void requireWorkspaceAttributionSupport(String workspaceId) {
            if (workspaceId != null) {
                throw new UnsupportedOperationException(
                        "immutable lifecycle workspace attribution is not supported by this artifact store");
            }
        }
        /** Whether the store commits media.upload.started with a newly inserted upload session. */
        default boolean supportsAtomicUploadStartedLifecycleEvent() { return false; }
        /** @deprecated A begin without a caller idempotency key cannot prevent duplicate upload creation. */
        @Deprecated default UploadSession begin(UploadRequest request) {
            throw new IllegalArgumentException("Idempotency-Key is required to begin a Media upload");
        }
        UploadSession append(String tenantId, String principalId, String uploadId, int chunkIndex, byte[] bytes);
        /**
         * Appends under the active deployment's artifact-size limit. Stores should enforce this against the
         * persisted session in the same mutation boundary as the chunk append.
         */
        default UploadSession append(
                String tenantId, String principalId, String uploadId, int chunkIndex, byte[] bytes,
                long maximumArtifactBytes) {
            if (maximumArtifactBytes < 1) throw new IllegalArgumentException("maximumArtifactBytes must be positive");
            UploadSession current = upload(tenantId, uploadId)
                    .filter(session -> session.principalId().equals(principalId))
                    .orElseThrow(() -> new IllegalArgumentException("Open upload session not found"));
            if (current.expectedSizeBytes() > maximumArtifactBytes) {
                throw new IllegalArgumentException("Media artifact exceeds MEDIA_MAX_ARTIFACT_BYTES");
            }
            return append(tenantId, principalId, uploadId, chunkIndex, bytes);
        }
        default UploadSession append(String tenantId, String principalId, String uploadId, int chunkIndex,
                byte[] bytes, long maximumArtifactBytes, MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound upload append is not supported by this store");
        }
        MediaArtifact complete(String tenantId, String principalId, String uploadId);
        /** DEV_ONLY. Starts an output that can only be published through paired live-session completion. */
        default UploadBeginResult beginLiveSessionOutput(
                UploadRequest request, String idempotencyKey, String eventClassification, String originCorrelationId) {
            throw new UnsupportedOperationException("Private live-session output staging is unavailable");
        }

        /** DEV_ONLY. Publishes the WAV and its index together after checking the exact durable consent under lock. */
        default List<MediaArtifact> completeLiveSessionOutputs(
                String principalId, String sessionId, String wavUploadId, String indexUploadId,
                MediaRightsConsentContracts.ResolutionRequest consent, List<String> attestationIds) {
            throw new UnsupportedOperationException("Atomic consent-bound live output completion is unavailable");
        }
        /** DEV_ONLY paired publication bound to the same exact live-session parent used for staging. */
        default List<MediaArtifact> completeLiveSessionOutputs(
                LiveSessionOutputParent parent, String wavUploadId, String indexUploadId,
                MediaRightsConsentContracts.ResolutionRequest consent, List<String> attestationIds) {
            throw new UnsupportedOperationException("Owner-bound consent-bound live output completion is unavailable");
        }

        default UploadCompletionResult completeWithDisposition(String tenantId, String principalId, String uploadId) {
            throw new UnsupportedOperationException("Atomic upload completion disposition is not supported by this store");
        }
        default UploadCompletionResult completeWithDisposition(String tenantId, String principalId, String uploadId,
                MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound upload completion is not supported by this store");
        }
        /** Finalizes an upload and its first-insert artifact.completed intent in one store transaction. */
        default ArtifactCompletionResult completeWithLifecycleIntent(
                String tenantId, String principalId, String uploadId, String eventClassification) {
            throw new UnsupportedOperationException(
                    "Atomic artifact-completed lifecycle intent persistence is not supported by this store");
        }
        default ArtifactCompletionResult completeWithLifecycleIntent(String tenantId, String principalId,
                String uploadId, String eventClassification, MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound upload completion is not supported by this store");
        }
        /** Whether the store commits media.artifact.completed only with a first artifact-row insert. */
        default boolean supportsAtomicArtifactCompletedLifecycleEvent() { return false; }
        /** @deprecated Principal-less mutation cannot prove upload ownership and always fails closed. */
        @Deprecated default UploadSession append(String tenantId, String uploadId, int chunkIndex, byte[] bytes) {
            throw new SecurityException("Authenticated principal is required to append an upload");
        }
        /** @deprecated Principal-less mutation cannot prove upload ownership and always fails closed. */
        @Deprecated default MediaArtifact complete(String tenantId, String uploadId) {
            throw new SecurityException("Authenticated principal is required to finalize an upload");
        }
        Optional<UploadSession> upload(String tenantId, String uploadId);
        default Optional<UploadSession> upload(String tenantId, String uploadId, MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound upload read is not supported by this store");
        }
        /** Reads the immutable owner workspace assigned when this exact upload session was registered. */
        default Optional<String> lifecycleWorkspaceId(String tenantId, String principalId, String uploadId) {
            return Optional.empty();
        }
        default Optional<String> lifecycleWorkspaceId(String tenantId, String principalId, String uploadId,
                MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound upload workspace read is not supported by this store");
        }
        /**
         * Read an upload receipt using tenant, authenticated principal and stable idempotency key. Implementations must
         * verify the persisted request fingerprint and exact completed artifact row. Empty means only that no matching
         * upload row was observed in a successful owner-scoped read; it does not prove absence of an earlier render or
         * authorize a retry. Stores without durable key lookup fail closed.
         */
        default java.util.Optional<UploadReceipt> findUploadReceipt(
                String tenantId, String principalId, String idempotencyKey) {
            throw new UnsupportedOperationException("Durable upload receipt readback is not supported by this store");
        }
        default java.util.Optional<UploadReceipt> findUploadReceipt(String tenantId, String principalId,
                String idempotencyKey, MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound upload receipt read is not supported by this store");
        }
        Optional<MediaArtifact> artifact(String tenantId, String artifactId);
        default Optional<MediaArtifact> artifact(String tenantId, String artifactId,
                                                  MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound artifact lookup is not supported by this store");
        }
        default Optional<MediaArtifact> artifact(
                String tenantId, MediaArtifactVersionReference reference, MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound artifact read is not supported by this store");
        }
        /**
         * Reads the immutable workspace persisted for one exact artifact version and principal. This is owner
         * attribution only; current membership and source rights remain separate authorization checks.
         */
        default Optional<String> lifecycleWorkspaceId(
                String tenantId, String principalId, String artifactId, String artifactVersionId) {
            return Optional.empty();
        }
        default Optional<String> lifecycleWorkspaceId(String tenantId, String principalId, String artifactId,
                String artifactVersionId, MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound artifact workspace read is not supported by this store");
        }
        /** Reads immutable owner workspace by the legacy digest selector accepted by generic processing. */
        default Optional<String> lifecycleWorkspaceId(
                String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion) {
            java.util.Objects.requireNonNull(expectedVersion, "expectedVersion");
            return Optional.empty();
        }
        /**
         * Resolve the current artifact row for an exact opaque artifact version reference. This is identity/version
         * resolution only: it does not authorize rights, consent, or disclosure, and it must not read artifact bytes.
         */
        default Optional<MediaArtifact> artifact(
                String tenantId, MediaArtifactVersionReference reference) {
            java.util.Objects.requireNonNull(reference, "reference");
            java.time.Instant now = java.time.Instant.now();
            return artifact(tenantId, reference.artifactId())
                    .filter(value -> reference.artifactId().equals(value.artifactId())
                            && reference.versionId().equals(value.versionId())
                            && value.expiresAt().isAfter(now));
        }
        /**
         * Read an artifact only when its current immutable content version matches the caller's
         * expected version. A missing artifact and a stale version both return empty.
         */
        default Optional<MediaArtifact> artifact(
                String tenantId, String artifactId, ArtifactVersion expectedVersion) {
            java.util.Objects.requireNonNull(expectedVersion, "expectedVersion");
            return artifact(tenantId, artifactId)
                    .filter(value -> expectedVersion.equals(value.version()));
        }
        default Optional<MediaArtifact> artifact(String tenantId, String artifactId,
                ArtifactVersion expectedVersion, MediaOperationDeadline deadline) {
            throw new UnsupportedOperationException("Deadline-bound exact artifact read is not supported by this store");
        }
        /**
         * Bounded, principal-scoped streaming read of exact immutable source bytes. Store adapters
         * must verify tenant, owner, version, byte ceiling, final byte count, and SHA-256 before
         * returning a receipt. Purpose/rights/consent admission remains the runtime's responsibility.
         */
        default Optional<ArtifactContentReadReceipt> copyContent(
                String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
                java.io.OutputStream target, long maxBytes) throws java.io.IOException {
            throw new UnsupportedOperationException("Verified artifact content reads are not supported by this store");
        }
        /** Read the exact opaque version, including when multiple versions share a content digest. */
        default Optional<ArtifactContentReadReceipt> copyContent(
                String tenantId, String principalId, MediaArtifactVersionReference reference,
                java.io.OutputStream target, long maxBytes) throws java.io.IOException {
            throw new UnsupportedOperationException("Exact-version artifact content reads are not supported by this store");
        }
        default Optional<ArtifactContentReadReceipt> copyContent(
                String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
                java.io.OutputStream target, long maxBytes, MediaOperationDeadline deadline) throws java.io.IOException {
            throw new UnsupportedOperationException("Deadline-bound artifact content reads are not supported by this store");
        }
        /**
         * Bounded, principal-scoped read of one byte range of exact immutable source bytes. The whole object is
         * verified through {@link #copyContent} (tenant, owner, version, digest, size) <em>before</em> any byte reaches
         * {@code target}; only the requested slice is retained (at most {@code maxRangeBytes}), so an unverified or
         * out-of-range request publishes nothing. Authority is re-evaluated on every call: ownership/version loss
         * (revocation, erasure, replacement) yields {@code Optional.empty()}, never a cached prefix. An end beyond the
         * object is clipped; an offset at or past the end fails with MEDIA_ARTIFACT_RANGE_NOT_SATISFIABLE.
         */
        default Optional<ArtifactContentRangeReceipt> copyContentRange(
                String tenantId, String principalId, String artifactId, ArtifactVersion expectedVersion,
                long offset, long length, java.io.OutputStream target, long maxSourceBytes, long maxRangeBytes)
                throws java.io.IOException {
            java.util.Objects.requireNonNull(target, "target");
            if (offset < 0 || length < 1 || maxRangeBytes < 1) {
                throw new IllegalArgumentException("MEDIA_ARTIFACT_RANGE_INVALID: offset must be >= 0 and length positive");
            }
            if (length > maxRangeBytes) {
                throw new IllegalArgumentException("MEDIA_ARTIFACT_RANGE_LIMIT: range exceeds the requested byte ceiling");
            }
            java.io.ByteArrayOutputStream slice = new java.io.ByteArrayOutputStream((int) Math.min(length, 8192));
            long[] seen = {0};
            java.io.OutputStream window = new java.io.OutputStream() {
                @Override public void write(int b) { write(new byte[] {(byte) b}, 0, 1); }
                @Override public void write(byte[] buffer, int from, int count) {
                    long start = seen[0];
                    long end = start + count;
                    long lo = Math.max(start, offset);
                    long hi = Math.min(end, offset + length);
                    if (hi > lo) slice.write(buffer, from + (int) (lo - start), (int) (hi - lo));
                    seen[0] = end;
                }
            };
            Optional<ArtifactContentReadReceipt> receipt =
                    copyContent(tenantId, principalId, artifactId, expectedVersion, window, maxSourceBytes);
            if (receipt.isEmpty()) return Optional.empty();
            long total = receipt.get().bytesCopied();
            if (offset >= total) {
                throw new IllegalArgumentException("MEDIA_ARTIFACT_RANGE_NOT_SATISFIABLE: offset is at or past the end");
            }
            byte[] bytes = slice.toByteArray();
            target.write(bytes);
            return Optional.of(new ArtifactContentRangeReceipt(
                    receipt.get().version(), receipt.get().sha256(), total, offset, bytes.length));
        }
        /** Atomically register a new immutable derived artifact and its exact source lineage. */
        default MediaArtifact registerDerived(
                MediaArtifact derivedArtifact, ArtifactLineage lineage) {
            throw new UnsupportedOperationException("derived artifact registration is not supported");
        }
        boolean durable();
        boolean productionEligible();
        boolean ready();
        @Override default void close() { }
    }

    /** One principal-scoped bounded job-list observation from a single store snapshot. */
    public record JobListSnapshot(
            List<ProcessingJob> jobs, String readVersion, Instant observedAt) {
        public JobListSnapshot {
            jobs = List.copyOf(java.util.Objects.requireNonNull(jobs, "jobs"));
            if (readVersion == null || readVersion.isBlank() || observedAt == null) {
                if (!jobs.isEmpty()) {
                    throw new IllegalArgumentException("Unknown job-list observations cannot contain partial jobs");
                }
                readVersion = null;
                observedAt = null;
            } else if (readVersion.length() > 256) {
                throw new IllegalArgumentException("Job-list readVersion exceeds its bound");
            }
        }

        public static JobListSnapshot unknown() {
            return new JobListSnapshot(List.of(), null, null);
        }

        public boolean observed() {
            return readVersion != null && observedAt != null;
        }
    }

    public interface MediaJobStore extends AutoCloseable {
        String storeId();
        /** Creates a job bound to the request fingerprint already pinned on the record. */
        default ProcessingJob create(ProcessingJob job) {
            return create(job, job.requestFingerprint());
        }
        /** Creates an idempotent job bound to the digest of its normalized submission and provider plan. */
        ProcessingJob create(ProcessingJob job, String submissionDigest);
        /** Creates a job with an immutable host-derived lifecycle workspace attribution. */
        default ProcessingJob create(ProcessingJob job, String submissionDigest, String workspaceId) {
            requireWorkspaceAttributionSupport(workspaceId);
            return create(job, submissionDigest);
        }
        /** Persists sensitive STT request options for the internal transcript-binding path only. */
        default ProcessingJob create(ProcessingJob job, String submissionDigest, SttSubmissionSnapshot snapshot) {
            if (snapshot != null || job.jobType() == JobType.SPEECH_TO_TEXT)
                throw new UnsupportedOperationException("STT request snapshot persistence is not supported");
            return create(job, submissionDigest);
        }
        /**
         * Creates a job while atomically retaining its durable snapshots. A MULTIMODAL job
         * requires a {@link MultimodalOperationSnapshot} so its operation can be reconstructed
         * after restart; other job types must not carry one. Stores without multimodal
         * persistence fail closed for multimodal jobs only.
         */
        default ProcessingJob create(ProcessingJob job, String submissionDigest,
                SttSubmissionSnapshot sttSnapshot, MultimodalOperationSnapshot multimodalSnapshot) {
            if (multimodalSnapshot != null || job.jobType() == JobType.MULTIMODAL)
                throw new UnsupportedOperationException(
                        "Multimodal operation snapshot persistence is not supported");
            return create(job, submissionDigest, sttSnapshot);
        }
        /**
         * Creates a job and its canonical accepted lifecycle event in one durable transaction.
         * Stores without an atomic lifecycle outbox fail closed when this binding is required.
         */
        default ProcessingJob create(ProcessingJob job, String submissionDigest,
                SttSubmissionSnapshot sttSnapshot, MultimodalOperationSnapshot multimodalSnapshot,
                MediaLifecycleEvent acceptedEvent) {
            if (acceptedEvent != null) {
                throw new UnsupportedOperationException(
                        "Atomic accepted lifecycle event persistence is not supported");
            }
            return create(job, submissionDigest, sttSnapshot, multimodalSnapshot);
        }
        /** Atomically creates a job, its source snapshots, accepted event, and immutable workspace attribution. */
        default ProcessingJob create(ProcessingJob job, String submissionDigest,
                SttSubmissionSnapshot sttSnapshot, MultimodalOperationSnapshot multimodalSnapshot,
                MediaLifecycleEvent acceptedEvent, String workspaceId) {
            requireWorkspaceAttributionSupport(workspaceId);
            return create(job, submissionDigest, sttSnapshot, multimodalSnapshot, acceptedEvent);
        }
        /**
         * Creates or replays the canonical RENDER job and its immutable validated submit-render snapshot.
         * Stores without render snapshot persistence fail closed; this is not a second request ledger.
         */
        default ProcessingJob createRenderJob(
                ProcessingJob job, String submissionDigest, RenderSubmissionSnapshot renderSnapshot) {
            throw new UnsupportedOperationException("durable render submission snapshot persistence is not supported");
        }
        /** Atomically creates a canonical RENDER job, its snapshot, and its accepted lifecycle event. */
        default ProcessingJob createRenderJob(
                ProcessingJob job, String submissionDigest, RenderSubmissionSnapshot renderSnapshot,
                MediaLifecycleEvent acceptedEvent) {
            if (acceptedEvent != null) {
                throw new UnsupportedOperationException(
                        "atomic render accepted lifecycle event persistence is not supported");
            }
            return createRenderJob(job, submissionDigest, renderSnapshot);
        }
        /** Atomically creates a canonical RENDER job and accepted event with workspace attribution. */
        default ProcessingJob createRenderJob(
                ProcessingJob job, String submissionDigest, RenderSubmissionSnapshot renderSnapshot,
                MediaLifecycleEvent acceptedEvent, String workspaceId) {
            requireWorkspaceAttributionSupport(workspaceId);
            return createRenderJob(job, submissionDigest, renderSnapshot, acceptedEvent);
        }
        /** Creates/replays a RENDER job with workspace attribution when no accepted event is requested. */
        default ProcessingJob createRenderJob(
                ProcessingJob job, String submissionDigest, RenderSubmissionSnapshot renderSnapshot,
                String workspaceId) {
            requireWorkspaceAttributionSupport(workspaceId);
            return createRenderJob(job, submissionDigest, renderSnapshot);
        }
        /** Creates/replays one exact non-recorder creative operation without a submit-render snapshot. */
        default ProcessingJob createCreativeOperationJob(
                ProcessingJob job, String submissionDigest, CreativeOperationSubmissionSnapshot snapshot,
                MediaLifecycleEvent acceptedEvent, String workspaceId) {
            throw new UnsupportedOperationException("durable creative operation submission is not supported");
        }
        /** Reconstructs the immutable creative operation binding for restart and exact result readback. */
        default Optional<CreativeOperationSubmissionSnapshot> findCreativeOperationSubmissionSnapshot(
                String tenantId, String jobId) {
            return Optional.empty();
        }
        /** Reconstructs the exact accepted submit-render request for restart and replay. */
        default Optional<RenderSubmissionSnapshot> findRenderSubmissionSnapshot(String tenantId, String jobId) {
            throw new UnsupportedOperationException("durable render submission snapshot readback is not supported");
        }
        /** Persists a typed transcode acceptance and its accepted event atomically. This method admits no transport. */
        default ProcessingJob createTranscodeJob(
                ProcessingJob job, String submissionDigest, MediaTranscodeSubmissionSnapshot snapshot,
                MediaLifecycleEvent acceptedEvent) {
            throw new UnsupportedOperationException("durable transcode submission snapshot persistence is not supported");
        }
        /** Persists typed transcode acceptance, accepted event and immutable workspace attribution atomically. */
        default ProcessingJob createTranscodeJob(
                ProcessingJob job, String submissionDigest, MediaTranscodeSubmissionSnapshot snapshot,
                MediaLifecycleEvent acceptedEvent, String workspaceId) {
            requireWorkspaceAttributionSupport(workspaceId);
            return createTranscodeJob(job, submissionDigest, snapshot, acceptedEvent);
        }
        /** Atomically reserves the first canonical attempt with typed transcode acceptance, without a worker lease. */
        default ProcessingJob createTranscodeJob(
                ProcessingJob job, String submissionDigest, MediaTranscodeSubmissionSnapshot snapshot,
                MediaTranscodeSubmissionSnapshot.ReservationFacts reservation, MediaLifecycleEvent acceptedEvent) {
            throw new UnsupportedOperationException("durable transcode pre-worker reservation is not supported");
        }
        /**
         * Atomically reserves typed transcode work with its immutable workspace attribution.
         * An existing request, including a concurrent winner, must match the supplied workspace
         * before it can be returned as a replay.
         */
        default ProcessingJob createTranscodeJob(
                ProcessingJob job, String submissionDigest, MediaTranscodeSubmissionSnapshot snapshot,
                MediaTranscodeSubmissionSnapshot.ReservationFacts reservation, MediaLifecycleEvent acceptedEvent,
                String workspaceId) {
            requireWorkspaceAttributionSupport(workspaceId);
            return createTranscodeJob(job, submissionDigest, snapshot, reservation, acceptedEvent);
        }
        private static void requireWorkspaceAttributionSupport(String workspaceId) {
            if (workspaceId != null) {
                throw new UnsupportedOperationException(
                        "immutable lifecycle workspace attribution is not supported by this job store");
            }
        }
        /** Reads the persisted immutable source-owner workspace; absent for legacy or unscoped jobs. */
        default Optional<String> lifecycleWorkspaceId(String tenantId, String jobId) { return Optional.empty(); }
        /** Whether this store durably binds opaque Shared workload-delegation refs to canonical job attempts. */
        default boolean supportsWorkloadDelegationReferences() { return false; }
        /** Reads only the opaque Shared reference for one exact job attempt. */
        default Optional<String> workloadDelegationReference(String tenantId, String jobId, int attemptNumber) {
            return Optional.empty();
        }
        record WorkloadDelegationBinding(String delegationRef, String workspaceId) {
            public WorkloadDelegationBinding {
                if (delegationRef == null || delegationRef.isBlank() || workspaceId == null || workspaceId.isBlank()) {
                    throw new IllegalArgumentException("Complete workload delegation binding is required");
                }
            }
        }
        /** Reads the exact attempt reference and immutable workspace together when supported by the store. */
        default Optional<WorkloadDelegationBinding> workloadDelegationBinding(
                String tenantId, String jobId, int attemptNumber) {
            if (attemptNumber < 1) throw new IllegalArgumentException("attemptNumber must be positive");
            return workloadDelegationReference(tenantId, jobId, attemptNumber)
                    .filter(ref -> !ref.isBlank())
                    .flatMap(ref -> lifecycleWorkspaceId(tenantId, jobId).filter(workspace -> !workspace.isBlank())
                            .map(workspace -> new WorkloadDelegationBinding(ref, workspace)));
        }
        /** Persists the same opaque reference idempotently; a changed ref for the tuple must fail. */
        default void persistWorkloadDelegationReference(
                String tenantId, String jobId, int attemptNumber, String delegationRef) {
            throw new UnsupportedOperationException("durable workload delegation references are not supported");
        }
        /** Persists and verifies the immutable attempt reference and workspace before returning. */
        default Optional<WorkloadDelegationBinding> persistWorkloadDelegationBinding(
                String tenantId, String jobId, int attemptNumber, String delegationRef) {
            persistWorkloadDelegationReference(tenantId, jobId, attemptNumber, delegationRef);
            return workloadDelegationBinding(tenantId, jobId, attemptNumber);
        }
        /** Reads an accepted snapshot from the internal job owner. Legacy transcode jobs have no snapshot. */
        default Optional<MediaTranscodeSubmissionSnapshot> findTranscodeSubmissionSnapshot(String tenantId, String jobId) {
            return Optional.empty();
        }
        /** Reads the exact original PXD-292 reservation facts for accepted/replayed typed transcode work. */
        default Optional<MediaTranscodeSubmissionSnapshot.ReservationFacts> findTranscodeReservationFacts(
                String tenantId, String jobId) {
            return Optional.empty();
        }
        /** Reads the exact completed T04/T05 receipt for replay before attempting any output staging. */
        default Optional<TranscodeReconciliationReceipt> findCompletedTranscodeReconciliation(
                TranscodeReconciliationCommand command, MediaTranscodeSubmissionSnapshot snapshot,
                ProcessingAttempt attempt) {
            throw new UnsupportedOperationException("Transcode reconciliation receipt readback is not supported");
        }
        /** Reads the exact in-progress/UNKNOWN T04 receipt for replay without fabricating terminal output. */
        default Optional<TranscodeReconciliationReceipt> findCurrentTranscodeReconciliation(
                TranscodeReconciliationCommand command, MediaTranscodeSubmissionSnapshot snapshot,
                ProcessingAttempt attempt) {
            throw new UnsupportedOperationException("Current transcode reconciliation receipt readback is not supported");
        }
        /** Atomically claims T04 and finalizes the exact staged package through the existing T05 owner. */
        default TranscodeReconciliationReceipt finalizeReconciledTranscode(
                TranscodeReconciliationCommand command, MediaTranscodeSubmissionSnapshot snapshot,
                ProcessingAttempt attempt, ProviderAttemptObservation observation,
                MediaArtifactStore artifacts, StagedTranscodePackage stagedPackage,
                String correlationId, TranscodeReconciliationAuthorization authorization) {
            throw new UnsupportedOperationException("Atomic transcode reconciliation is not supported");
        }
        /** Whether this store can atomically persist the accepted event with a newly-created job. */
        default boolean supportsAtomicAcceptedLifecycleEvent() { return false; }
        /** Reads one legacy job by its tenant-scoped idempotent request identity. */
        default Optional<ProcessingJob> findByRequest(String tenantId, String requestId) {
            return list(tenantId, 1_000).stream()
                    .filter(job -> job.requestId().equals(requestId))
                    .findFirst();
        }
        /**
         * Reads one canonical submit-render job by its tenant + authenticated principal + request identity.
         * The tenant-scoped {@link #findByRequest(String, String)} remains the legacy lookup contract.
         * Durable stores that permit multiple request identities within one tenant must override this
         * method and select the exact persisted submit-render v1 identity discriminator.
         */
        default Optional<ProcessingJob> findCanonicalRenderByRequest(
                String tenantId, String principalId, String requestId) {
            return findByRequest(tenantId, requestId)
                    .filter(job -> job.principalId().equals(principalId)
                            && job.requestId().equals(requestId)
                            && com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot.OPERATION_REF
                                    .equals(job.canonicalTargetOperationRef())
                            && Long.valueOf(1L).equals(job.canonicalTargetOperationVersion()));
        }
        /** Reconstructs the durable multimodal operation snapshot for one parent job. */
        default Optional<MultimodalOperationSnapshot> findMultimodalOperationSnapshot(
                String tenantId, String jobId) {
            return Optional.empty();
        }
        ProcessingJob update(ProcessingJob expected, ProcessingJob updated);
        /**
         * Persists one canonical cancellation-request transition and its native lifecycle intent in the
         * same durable transaction. Stores without this atomic binding fail closed when an event is supplied.
         */
        default ProcessingJob updateWithCancellationRequestIntent(
                ProcessingJob expected, ProcessingJob updated, MediaLifecycleEventIntent event) {
            if (event != null) {
                throw new UnsupportedOperationException(
                        "Atomic cancellation-request lifecycle intent persistence is not supported");
            }
            return update(expected, updated);
        }
        /** Whether this store atomically persists the cancellation-request intent with the job revision. */
        default boolean supportsAtomicCancellationRequestLifecycleIntent() { return false; }
        /** Whether an unstarted typed transcode can record its cancellation and proof atomically. */
        default boolean supportsAtomicReservedTranscodeCancellation() { return false; }
        /** Persist the request intent, sole unmarked attempt proof and terminal event under one fence. */
        default ProcessingJob cancelReservedTranscode(ProcessingJob expected, ProcessingJob requested,
                ProcessingJob cancelled, MediaLifecycleEventIntent requestIntent, MediaLifecycleEvent terminalEvent) {
            throw new UnsupportedOperationException("Atomic reserved transcode cancellation is not supported");
        }
        /** Update a worker-owned job only while the supplied lease fence is current and unexpired. */
        ProcessingJob update(JobLease lease, ProcessingJob expected, ProcessingJob updated);
        Optional<ProcessingJob> find(String tenantId, String jobId);
        /** Reads one durable provider attempt by its complete tenant/job/attempt identity. */
        default Optional<ProcessingAttempt> findProcessingAttempt(
                String tenantId, String jobId, int attemptNumber) {
            throw new UnsupportedOperationException("durable processing attempt readback is not supported");
        }
        List<ProcessingJob> list(String tenantId, int limit);
        /**
         * Reads a bounded tenant/principal-scoped job list and its store-issued observation
         * metadata atomically. Implementations that cannot prove snapshot consistency fail closed.
         */
        default JobListSnapshot listSnapshot(String tenantId, String principalId, int limit) {
            return JobListSnapshot.unknown();
        }
        JobLease claim(ProcessingJob expected, String ownerId, Instant expiresAt);
        /**
         * Acquires a new job-owner lease for read-only reconciliation of an expired UNKNOWN local-render attempt.
         * This advances only the current job lease fence; it never changes or retries the original effect attempt.
         */
        default JobLease claimUnknownRecorderRenderReconciliation(
                ProcessingJob expectedUnknown, String ownerId, Instant expiresAt) {
            throw new UnsupportedOperationException("UNKNOWN recorder render reconciliation claim is not supported");
        }
        /** Checks a read-only UNKNOWN recorder reconciliation fence without treating UNKNOWN as nonterminal. */
        default boolean unknownRecorderRenderReconciliationLeaseValid(JobLease lease) { return false; }
        boolean leaseValid(JobLease lease);
        /** A read-side fence only. The terminal write must still compare the job revision and lease. */
        record FinalizationRead(Optional<ProcessingJob> job, boolean leaseValid) { }

        default FinalizationRead readForFinalization(JobLease lease) {
            Optional<ProcessingJob> job = find(lease.tenantId(), lease.jobId());
            boolean active = job.isPresent() && (job.get().status() == JobStatus.ACCEPTED
                    || job.get().status() == JobStatus.RUNNING);
            return new FinalizationRead(job, active && leaseValid(lease));
        }

        void release(JobLease lease);
        List<ProcessingJob> recoverable(int limit);
        default List<ProcessingJob> recoverableAfter(int limit, RecoveryCursor cursor) {
            return recoverable(limit).stream().filter(job -> cursor == null
                    || job.createdAt().isAfter(cursor.createdAt())
                    || (job.createdAt().equals(cursor.createdAt()) && job.tenantId().compareTo(cursor.tenantId()) > 0)
                    || (job.createdAt().equals(cursor.createdAt()) && job.tenantId().equals(cursor.tenantId())
                    && job.jobId().compareTo(cursor.jobId()) > 0)).toList();
        }
        default AttemptStart startAttempt(
                ProcessingJob accepted, ProcessingJob running, JobLease lease,
                int attemptNumber, String requestFingerprint) {
            throw new UnsupportedOperationException("atomic running transition and attempt creation is not supported");
        }
        /** Activates or reclaims the same typed transcode attempt. The host supplies current owner decisions. */
        default JobLease activateTranscodeReservation(
                ProcessingJob expected, MediaTranscodeSubmissionSnapshot snapshot,
                MediaTranscodeSubmissionSnapshot.ReservationFacts reservation,
                MediaTranscodeSubmissionSnapshot.DispatchAuthority authority, String ownerId, Instant expiresAt) {
            throw new UnsupportedOperationException("typed transcode reservation activation is not supported");
        }
        /** Returns the activated durable state, preferably from the activation transaction itself. */
        default TranscodeActivation activateTranscodeReservationWithReadback(
                ProcessingJob expected, MediaTranscodeSubmissionSnapshot snapshot,
                MediaTranscodeSubmissionSnapshot.ReservationFacts reservation,
                MediaTranscodeSubmissionSnapshot.DispatchAuthority authority, String ownerId, Instant expiresAt) {
            JobLease lease = activateTranscodeReservation(expected, snapshot, reservation, authority, ownerId, expiresAt);
            ProcessingJob running = find(expected.tenantId(), expected.jobId()).orElseThrow(() ->
                    new IllegalStateException("activated transcode job readback is unavailable"));
            ProcessingAttempt attempt = findProcessingAttempt(expected.tenantId(), expected.jobId(), 1).orElseThrow(() ->
                    new IllegalStateException("activated transcode attempt readback is unavailable"));
            return new TranscodeActivation(lease, running, attempt);
        }
        /** Records the one durable pre-effect marker. A retry cannot acquire permission to cross the provider boundary. */
        default void markTranscodeEffectStarted(
                ProcessingJob running, MediaTranscodeSubmissionSnapshot snapshot,
                MediaTranscodeSubmissionSnapshot.ReservationFacts reservation,
                MediaTranscodeSubmissionSnapshot.DispatchAuthority authority, JobLease lease) {
            throw new UnsupportedOperationException("typed transcode effect marker is not supported");
        }
        /** Persist the prepared identity before handoff. Stores may commit both facts in one fenced write. */
        default ProcessingAttempt markTranscodeEffectStartedWithReceipt(
                TranscodeActivation activation, MediaTranscodeSubmissionSnapshot snapshot,
                MediaTranscodeSubmissionSnapshot.ReservationFacts reservation,
                MediaTranscodeSubmissionSnapshot.DispatchAuthority authority, ProviderAttemptIdentity identity) {
            java.util.Objects.requireNonNull(identity, "identity");
            markTranscodeEffectStarted(activation.running(), snapshot, reservation, authority, activation.lease());
            return recordProviderReceipt(activation.attempt(), activation.lease(),
                    identity.providerOperationId(), identity.providerReceiptId());
        }
        /** Finalize only when the store proves the exact leased transcode never reached its provider. */
        default ProcessingJob finalizeUnmarkedTranscode(
                TranscodeActivation activation, MediaTranscodeSubmissionSnapshot snapshot,
                MediaTranscodeSubmissionSnapshot.ReservationFacts reservation, ProcessingJob expected,
                ProcessingJob terminal, MediaLifecycleEvent lifecycleEvent) {
            throw new UnsupportedOperationException("unmarked transcode finalization is not supported");
        }
        /** Recover an expired or released typed transcode only if the store proves it was never dispatched. */
        default java.util.Optional<ProcessingJob> classifyExpiredUnmarkedTranscodeNoEffect(
                ProcessingJob running, ProcessingAttempt attempt, ProcessingJob terminal, MediaLifecycleEvent event) {
            return java.util.Optional.empty();
        }
        /**
         * Atomically records the canonical local-render attempt and its stable output slot before mux dispatch.
         * The lease fence is checked by the same job/attempt owner; no provider identity is created.
         */
        default AttemptStart startRenderAttempt(
                ProcessingJob accepted, ProcessingJob running, JobLease lease,
                int attemptNumber, String requestFingerprint, String outputSlotId) {
            throw new UnsupportedOperationException("atomic local-render attempt start is not supported");
        }
        /**
         * Commits a durable local-render dispatch marker immediately before the first mutating encoder process.
         * A LOCAL_RENDER row that remains DISPATCH_INTENDED after its lease expires can prove only that this marker
         * was never committed; stores must still check exact upload sessions, artifacts, attempt outputs, and terminal
         * result state before classifying the expired attempt as NO_EFFECT_PROVEN.
         */
        default void markRenderDispatched(ProcessingJob running, ProcessingAttempt attempt, JobLease lease) {
            throw new UnsupportedOperationException("durable local-render dispatch marker is not supported");
        }
        /**
         * Atomically classifies a stale unmarked canonical local-render attempt as NO_EFFECT_PROVEN before generic
         * restart reconciliation. Implementations must validate the persisted snapshot and fingerprint, expired job
         * lease, marker state, and absence of every exact output receipt, attempt-output row, and terminal result
         * before recording this terminal failure. This does not reopen the job or allocate another attempt.
         * DISPATCHED / UNKNOWN attempts and any observed output remain on read-only reconciliation and fail closed.
         */
        default java.util.Optional<ProcessingJob> classifyExpiredUnmarkedRenderNoEffect(
                ProcessingJob expectedRunning, ProcessingAttempt staleAttempt,
                ProcessingJob failed, MediaLifecycleEvent lifecycleEvent) {
            throw new UnsupportedOperationException("unmarked canonical render classification is not supported");
        }
        default ProcessingAttempt recordProviderReceipt(
                ProcessingAttempt attempt, JobLease lease, String providerOperationId, String providerReceiptId) {
            throw new UnsupportedOperationException("provider receipt persistence is not supported");
        }
        /**
         * Atomically finalizes one source-defined recorder output on the existing LOCAL_RENDER attempt.
         * The store verifies its current job/attempt fence and persisted artifact version before writing the
         * typed recorder result, output association, and canonical completion event. This is not a PUBLISHED
         * claim; callers must still perform authoritative result and current-rights readback before disclosure.
         * Finalization evidence is an internal host boundary: never construct it from caller-supplied request fields;
         * populate it only from the admitted decoder/probe and current source-rights authority results.
         */
        default ProcessingJob commitRecorderRenderFinalOutcome(
                ProcessingJob expected, ProcessingAttempt attempt, JobLease lease,
                MediaRecorderRenderContracts.FinalizationEvidence evidence, MediaLifecycleEvent lifecycleEvent) {
            throw new UnsupportedOperationException("canonical recorder render finalization is not supported");
        }
        /**
         * Finalizes already completed recorder output after an UNKNOWN local-render attempt. The supplied lease is
         * the newer reconciliation job fence; {@code attempt.fencingToken()} remains the original effect fence and
         * is preserved in the result and upload join. This operation observes durable output only and never renders
         * or dispatches again.
         */
        default ProcessingJob commitReconciledRecorderRenderFinalOutcome(
                ProcessingJob expectedUnknown, ProcessingAttempt originalAttempt, JobLease reconciliationLease,
                MediaRecorderRenderContracts.FinalizationEvidence evidence, MediaLifecycleEvent lifecycleEvent) {
            throw new UnsupportedOperationException("UNKNOWN recorder render reconciliation is not supported");
        }
        /** Exact terminal recorder result after canonical job, attempt-output, and artifact readback. */
        default Optional<MediaRecorderRenderContracts.RecorderRenderResult> findRecorderRenderResult(
                String tenantId, String jobId) {
            throw new UnsupportedOperationException("canonical recorder render result readback is not supported");
        }
        /**
         * Atomically commits the exact project-backed J18 multitrack result on the existing LOCAL_RENDER attempt.
         * This sibling result projection uses the same accepted job snapshot, output receipts, artifact versions,
         * attempt-output manifest, and completion event as the canonical recorder result path.
         */
        default ProcessingJob commitJ18MultitrackRenderFinalOutcome(
                ProcessingJob expected, ProcessingAttempt attempt, JobLease lease,
                MediaRecorderRenderContracts.FinalizationEvidence evidence, MediaLifecycleEvent lifecycleEvent) {
            throw new UnsupportedOperationException("canonical J18 multitrack render finalization is not supported");
        }
        /**
         * Read-only finalization of output already observed for an UNKNOWN J18 local-render attempt. The original
         * attempt number and effect fence remain authoritative; reconciliation never dispatches another render.
         */
        default ProcessingJob commitReconciledJ18MultitrackRenderFinalOutcome(
                ProcessingJob expectedUnknown, ProcessingAttempt originalAttempt, JobLease reconciliationLease,
                MediaRecorderRenderContracts.FinalizationEvidence evidence, MediaLifecycleEvent lifecycleEvent) {
            throw new UnsupportedOperationException("UNKNOWN J18 render reconciliation is not supported");
        }
        /** Exact terminal J18 projection after canonical job, attempt, output, artifact, and rights readback. */
        default Optional<MediaJ18RenderContracts.J18MultitrackRenderResult> findJ18MultitrackRenderResult(
                String tenantId, String jobId) {
            throw new UnsupportedOperationException("canonical J18 multitrack result readback is not supported");
        }
        /** Atomically persists the exact attempt observation, terminal job state, and lifecycle outbox row. */
        default ProcessingJob commitFinalOutcome(
                ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob terminal,
                ProviderAttemptObservation observation, MediaLifecycleEvent lifecycleEvent) {
            throw new UnsupportedOperationException("atomic attempt finalization is not supported");
        }
        /** Deadline-aware atomic finalization. Stores must enforce the deadline at their commit boundary. */
        default ProcessingJob commitFinalOutcome(
                ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob terminal,
                ProviderAttemptObservation observation, MediaLifecycleEvent lifecycleEvent,
                ProcessingContext.MonotonicDeadline jobDeadline) {
            throw new UnsupportedOperationException(
                    "deadline-aware atomic attempt finalization is not supported");
        }
        /**
         * Atomically records definitive provider success while keeping the Media job outcome
         * unknown. Implementations must keep provider result/evidence on the internal attempt,
         * clear the job result, append only the unknown lifecycle event, and create no transcript.
         */
        default ProcessingJob recordProviderSuccessWithUnknownJob(
                ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob unknown,
                ProviderAttemptObservation successfulObservation, MediaLifecycleEvent lifecycleEvent) {
            throw new UnsupportedOperationException(
                    "atomic provider success with unknown Media job outcome is not supported");
        }
        /**
         * Atomically commits a successful STT attempt, its completed job/lifecycle event, and
         * the exact transcript revision/attempt binding/transcript outbox event. Stores that
         * cannot place all effects in one transaction must fail closed.
         */
        default ProcessingJob commitFinalOutcomeWithTranscript(
                ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob terminal,
                ProviderAttemptObservation observation, MediaLifecycleEvent lifecycleEvent,
                com.ghatana.media.runtime.MediaTranscriptContracts.MediaTranscriptStore transcriptStore,
                com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptDraft transcriptDraft,
                String transcriptVersionRef) {
            throw new UnsupportedOperationException(
                    "atomic successful STT and transcript finalization is not supported");
        }
        /** Deadline-aware atomic STT finalization, including the transcript revision and both outbox effects. */
        default ProcessingJob commitFinalOutcomeWithTranscript(
                ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob terminal,
                ProviderAttemptObservation observation, MediaLifecycleEvent lifecycleEvent,
                com.ghatana.media.runtime.MediaTranscriptContracts.MediaTranscriptStore transcriptStore,
                com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptDraft transcriptDraft,
                String transcriptVersionRef, ProcessingContext.MonotonicDeadline jobDeadline) {
            throw new UnsupportedOperationException(
                    "deadline-aware atomic successful STT and transcript finalization is not supported");
        }
        default ProcessingJob markOutcomeUnknown(
                ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob unknown,
                Map<String, Object> observation, MediaLifecycleEvent lifecycleEvent) {
            throw new UnsupportedOperationException("atomic unknown-outcome persistence is not supported");
        }
        /** Atomically records a policy refusal proven to occur before provider dispatch. */
        default ProcessingJob markPreDispatchNoEffect(
                ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob failed,
                MediaLifecycleEvent lifecycleEvent) {
            throw new UnsupportedOperationException("pre-dispatch finality is not supported");
        }
        /**
         * Atomically finalizes an explicitly cancelled canonical LOCAL_RENDER attempt after the renderer has
         * stopped and removed its private output workspace. Implementations must bind the durable cancellation
         * request, current render snapshot, exact attempt/output slot and live lease, and prove that no output
         * association or typed terminal result was registered. Lease/version loss remains non-final.
         */
        default ProcessingJob markLocalRenderCancelledNoEffect(
                ProcessingJob expectedCancellationRequest, ProcessingAttempt attempt, JobLease lease,
                ProcessingJob cancelled, MediaLifecycleEvent lifecycleEvent) {
            throw new UnsupportedOperationException("canonical local-render cancellation finality is not supported");
        }
        /**
         * Atomically cancels a canonical render before its LOCAL_RENDER attempt exists. A null lease requires an
         * unclaimed ACCEPTED job; a non-null lease must be the current live claim on that same ACCEPTED job.
         * Implementations must prove there is no attempt, output association, or typed terminal result.
         */
        default ProcessingJob markCanonicalRenderCancelledBeforeAttemptNoEffect(
                ProcessingJob expectedCancellationRequest, JobLease lease,
                ProcessingJob cancelled, MediaLifecycleEvent lifecycleEvent) {
            throw new UnsupportedOperationException("pre-attempt canonical render cancellation is not supported");
        }
        /** Atomically fails an ACCEPTED job only if no lease has ever been issued and no attempt exists. */
        default ProcessingJob failUnclaimedJob(ProcessingJob expected, ProcessingJob failed) {
            throw new UnsupportedOperationException("guarded pre-claim failure is not supported");
        }
        /** Atomically cancels an exact, never-claimed child. Empty conveys no owner no-dispatch proof. */
        default Optional<ProcessingJob> cancelUnclaimedMultimodalChild(ProcessingJob child,
                                                                      ChildCleanupContext cleanup) {
            return Optional.empty();
        }

        /** Owner-only recovery of a local single-child operation with exact durable proof of no child dispatch. */
        default boolean reconcileExpiredSingleChildNoDispatch(ProcessingJob parent, ProcessingJob failed,
                                                               ProcessingJob child, MediaLifecycleEvent event) {
            return false;
        }

        default ProcessingJob reconcileExpired(
                ProcessingJob expected, ProcessingJob terminal, MediaLifecycleEvent lifecycleEvent) {
            return update(expected, terminal);
        }
        /** Fail a typed transcode reservation only after proving it never reached a provider. */
        default ProcessingJob failReservedTranscode(
                ProcessingJob expected, ProcessingJob failed, MediaLifecycleEvent lifecycleEvent) {
            throw new UnsupportedOperationException("reserved transcode failure is not supported");
        }
        /**
         * Finalizes a RUNNING job whose owner lease has expired from an exact, provider-authored final observation
         * (SUCCEEDED to COMPLETED; FAILED or NO_EFFECT_PROVEN to FAILED) in one transaction with the attempt
         * finality and the lifecycle outbox event. It never relabels an unproven outcome and never dispatches.
         */
        default ProcessingJob resolveExpiredAttempt(
                ProcessingJob expected, ProcessingAttempt attempt, ProcessingJob terminal,
                ProviderAttemptObservation observation, MediaLifecycleEvent lifecycleEvent) {
            throw new UnsupportedOperationException("expired-attempt resolution is not supported");
        }
        /** Aggregate status count used for tenant-safe operational gauges. */
        default long countByStatus(JobStatus status) {
            throw new UnsupportedOperationException("Aggregate status counts are not supported");
        }
        /** Count expired leases attached to running jobs without exposing their identifiers. */
        default long countOverdueLeases(Instant now) {
            throw new UnsupportedOperationException("Overdue lease counts are not supported");
        }
        /**
         * Compatibility signature for the pre-canonical JobAttempt model.
         *
         * @deprecated Use the fenced {@link #startAttempt(ProcessingJob, ProcessingJob, JobLease, int, String)}
         *             API, which persists the canonical ProcessingAttempt and job transition atomically.
         */
        @Deprecated(forRemoval = false)
        default StartedJobAttempt startAttempt(
                ProcessingJob expected, String ownerId, Instant expiresAt, String providerId) {
            throw new UnsupportedOperationException(
                    "Legacy JobAttempt writes are disabled; use the canonical ProcessingAttempt API");
        }
        /** @deprecated Legacy JobAttempt writes are disabled; use the canonical ProcessingAttempt API. */
        @Deprecated(forRemoval = false)
        default JobAttempt beginAttempt(JobAttempt attempt) {
            throw new UnsupportedOperationException(
                    "Legacy JobAttempt writes are disabled; use the canonical ProcessingAttempt API");
        }
        /** @deprecated Legacy JobAttempt writes are disabled; use the canonical ProcessingAttempt API. */
        @Deprecated(forRemoval = false)
        default void finishAttempt(
                JobAttempt attempt, JobAttemptStatus status, Instant completedAt, String outcomeCode) {
            throw new UnsupportedOperationException(
                    "Legacy JobAttempt writes are disabled; use the canonical ProcessingAttempt API");
        }
        default Optional<JobAttempt> latestAttempt(String tenantId, String jobId) { return Optional.empty(); }
        boolean durable();
        boolean productionEligible();
        boolean ready();
        @Override default void close() { }
    }

    /** Durable state associated with a typed transcode activation. */
    public record TranscodeActivation(JobLease lease, ProcessingJob running, ProcessingAttempt attempt) {
        public TranscodeActivation {
            lease = java.util.Objects.requireNonNull(lease, "lease");
            running = java.util.Objects.requireNonNull(running, "running");
            attempt = java.util.Objects.requireNonNull(attempt, "attempt");
            if (running.status() != JobStatus.RUNNING || !running.tenantId().equals(lease.tenantId())
                    || !running.jobId().equals(lease.jobId()) || !running.tenantId().equals(attempt.tenantId())
                    || !running.jobId().equals(attempt.jobId()) || !running.requestId().equals(attempt.requestId())
                    || !running.requestFingerprint().equals("sha256:" + attempt.requestFingerprint())
                    || !running.providerId().equals(attempt.providerId()) || attempt.attemptNumber() != 1
                    || attempt.executionKind() != AttemptExecutionKind.PROVIDER
                    || attempt.finality() != AttemptFinality.UNKNOWN || !attempt.providerOperationId().isBlank()
                    || !attempt.providerReceiptId().isBlank() || !attempt.resultDigest().isBlank()
                    || lease.fencingToken() != attempt.fencingToken()) {
                throw new IllegalArgumentException("transcode activation identities must match");
            }
        }
    }

    /** Result of the single transaction that enters RUNNING and records dispatch intent. */
    public record AttemptStart(ProcessingJob running, ProcessingAttempt attempt) {
        public AttemptStart {
            running = java.util.Objects.requireNonNull(running, "running");
            attempt = java.util.Objects.requireNonNull(attempt, "attempt");
            if (running.status() != JobStatus.RUNNING || !running.jobId().equals(attempt.jobId())
                    || !running.tenantId().equals(attempt.tenantId())) {
                throw new IllegalArgumentException("running job and attempt identities must match");
            }
        }
    }

    public record ProviderObservation(JobAttemptStatus status, String outcomeCode, Map<String, Object> result) {
        public ProviderObservation {
            status = java.util.Objects.requireNonNull(status, "status");
            if (status != JobAttemptStatus.COMPLETED && status != JobAttemptStatus.FAILED) {
                throw new IllegalArgumentException("provider observation must be final");
            }
            outcomeCode = optional(outcomeCode);
            result = Map.copyOf(result == null ? Map.of() : result);
        }
    }

    /** Identity from the authenticated source index. No payload bytes are retained. */
    public record CaptureFrameProof(String fingerprint, SourcePresentationTime presentationTime) { }

    /** The outcome of a reserved terminal frame, independent of provider-close finality. */
    public enum StreamTerminalFrameOutcome { EOS_ACKNOWLEDGED, UNKNOWN }

    /** A provider's explicit final acknowledgment of the one reserved close attempt. */
    public record StreamCloseAcknowledgement(String tenantId, String sessionId, String providerId, long sessionVersion) {
        public StreamCloseAcknowledgement {
            tenantId = required(tenantId, "tenantId");
            sessionId = required(sessionId, "sessionId");
            providerId = required(providerId, "providerId");
            if (sessionVersion < 1) throw new IllegalArgumentException("Invalid close session version");
        }
        /** The store permits one close reservation per tenant and session. */
        public String attemptId() { return "close-" + sessionVersion; }
        public boolean matches(StreamSession session) {
            return tenantId.equals(session.tenantId()) && sessionId.equals(session.sessionId())
                    && providerId.equals(session.providerId()) && sessionVersion == session.version()
                    && session.inFlightSequence() == null && session.finality() == StreamFinality.NONE;
        }
    }

    public record StreamTerminalFrameReceipt(long sequence, String attemptId, StreamTerminalFrameOutcome outcome,
            long sessionVersion, long acknowledgementRevision) {
        public StreamTerminalFrameReceipt {
            if (sequence < 0 || sessionVersion < 1 || acknowledgementRevision < 1
                    || attemptId == null || attemptId.isBlank() || attemptId.length() > 128
                    || attemptId.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("Invalid terminal frame receipt");
            }
            Objects.requireNonNull(outcome, "outcome");
        }

        /** A historical receipt must still describe the exact current session head or unresolved attempt. */
        public boolean matches(StreamSession session) {
            if (sessionVersion > session.version() || acknowledgementRevision > session.acknowledgementRevision()) return false;
            return switch (outcome) {
                case EOS_ACKNOWLEDGED -> session.inFlightSequence() == null && sequence == session.lastSequence()
                        && (session.state() == StreamState.DRAINING || session.state() == StreamState.CLOSED
                                || session.state() == StreamState.FAILED);
                case UNKNOWN -> session.finality() == StreamFinality.UNKNOWN
                        && Objects.equals(session.inFlightSequence(), sequence) && attemptId.equals(session.inFlightAttemptId());
            };
        }
    }

    public interface MediaStreamSessionStore extends AutoCloseable {
        String storeId();
        StreamSession create(StreamSession session, String connectionTokenHash);
        /**
         * Reads one exact, principal-scoped point-in-time state snapshot when the backing store can issue it.
         * Stores without the P1 receipt binding must fail closed rather than fall back to find-then-filter.
         */
        default Optional<StreamSessionReadSnapshot> readStateSnapshot(
                String tenantId, String principalId, String sessionId) {
            throw new UnsupportedOperationException("Exact stream-session state observations are not supported");
        }

        /** Read one terminal frame receipt for this exact owner-scoped session version. Never dispatches. */
        default Optional<StreamTerminalFrameReceipt> readTerminalFrameReceipt(StreamSession expected, long sequence) {
            return Optional.empty();
        }
        /**
         * Creates an OPEN stream session and its lifecycle event in one durable transaction.
         * Stores without this atomic binding fail closed when an event is supplied.
         */
        default StreamSession createWithLifecycleIntent(
                StreamSession session, String connectionTokenHash, MediaLifecycleEventIntent event) {
            if (event != null) {
                throw new UnsupportedOperationException(
                        "Atomic stream-open lifecycle event persistence is not supported");
            }
            return create(session, connectionTokenHash);
        }
        /** Creates an OPEN stream and native intent with host-derived immutable workspace attribution. */
        default StreamSession createWithLifecycleIntent(
                StreamSession session, String connectionTokenHash, MediaLifecycleEventIntent event,
                String workspaceId) {
            requireWorkspaceAttributionSupport(workspaceId);
            return createWithLifecycleIntent(session, connectionTokenHash, event);
        }
        /** Creates a session with a store-issued lease fence and an explicit finite reconnect budget. */
        default StreamSession createWithLeasePolicy(StreamSession session, String connectionTokenHash,
                MediaLifecycleEventIntent event, String workspaceId, int reconnectBudget) {
            throw new UnsupportedOperationException("Durable stream lease policy is unavailable");
        }
        /** Rechecks the exact issued lease and reserved frame against the owning store clock. */
        default void requireCurrentLeaseForDispatch(StreamSession expected) {
            throw new UnsupportedOperationException("Durable stream lease fencing is unavailable");
        }
        private static void requireWorkspaceAttributionSupport(String workspaceId) {
            if (workspaceId != null) {
                throw new UnsupportedOperationException(
                        "immutable lifecycle workspace attribution is not supported by this stream store");
            }
        }
        /** Reads the immutable source-owner workspace; absent for legacy or unscoped streams. */
        default java.util.Optional<String> lifecycleWorkspaceId(String tenantId, String sessionId) {
            return java.util.Optional.empty();
        }
        /** Read the immutable workspace for this exact session owner, without authorizing membership or use. */
        default Optional<String> streamWorkspaceId(String tenantId, String principalId, String sessionId) {
            return find(tenantId, sessionId)
                    .filter(s -> s.tenantId().equals(tenantId) && s.principalId().equals(principalId)
                            && s.sessionId().equals(sessionId))
                    .flatMap(s -> lifecycleWorkspaceId(tenantId, sessionId));
        }
        /** Whether this store atomically persists the stream-open event with session creation. */
        default boolean supportsAtomicStreamOpenedLifecycleEvent() { return false; }
        /**
         * Claims the only provider close dispatch for this exact session snapshot.
         * Durable implementations must keep the claim across process restarts, including when the outcome is unknown.
         * FAILED/UNKNOWN snapshots may claim one cleanup close without changing their unresolved state.
         */
        default boolean reserveProviderClose(StreamSession expected) { return !durable(); }
        /** Whether this store atomically persists the stream-close intent with the CLOSED transition. */
        default boolean supportsAtomicStreamClosedLifecycleEvent() { return false; }
        /** Whether a verified provider acknowledgment can be committed with the close transition. */
        default boolean supportsAcknowledgedStreamClose() { return false; }
        default StreamSession closeAcknowledged(StreamSession expected, StreamCloseAcknowledgement acknowledgement) {
            throw new UnsupportedOperationException("Acknowledged stream close is not supported");
        }
        /** Commits the CLOSED transition and its native intent together when supported. */
        default StreamSession closeWithLifecycleIntent(StreamSession expected) {
            throw new UnsupportedOperationException(
                    "Atomic stream-close lifecycle event persistence is not supported");
        }
        Optional<StreamSession> find(String tenantId, String sessionId);
        StreamSession connect(StreamSession expected, String connectionTokenHash, Instant leaseExpiresAt);
        /**
         * Compare-and-set primitive for extending the current connected lease.
         *
         * <p>This storage primitive does not admit the public
         * {@code media.stream.lease.renew} operation. Its caller must first
         * recheck the source version, clock evidence, current consent and
         * provider eligibility, and must supply the operation's replay
         * identity through the owning adapter. It only fences concurrent
         * session updates and retains the exact next frame sequence.</p>
         */
        default StreamSession renewLease(
                StreamSession expected,
                String connectionTokenHash,
                long sequenceStart,
                Instant leaseExpiresAt) {
            throw new UnsupportedOperationException("Stream lease renewal is unavailable");
        }
        /** Claims exactly the next sequence durably before any provider effect is dispatched. */
        default StreamSession beginFrame(StreamSession expected, long sequence, String attemptId) {
            throw new UnsupportedOperationException("Durable stream frame reservation is unavailable");
        }
        /** Whether this store atomically persists modality with frame reservation and acknowledgement. */
        default boolean supportsPerFrameModalityCheckpoint() { return false; }
        /** Reserves the globally next sequence with its exact modality when supported. */
        default StreamSession beginFrame(
                StreamSession expected, long sequence, String attemptId, StreamFrameModality modality) {
            if (modality != null) {
                throw new UnsupportedOperationException("Durable per-frame modality checkpoint is unavailable");
            }
            return beginFrame(expected, sequence, attemptId);
        }
        /** Revalidate after locking the expected session and before reserving a provider effect.
         * Transactional stores override this method so a lock wait cannot outlive authorization.
         * Local stores without a transaction check immediately before the reservation call.
         */
        default StreamSession beginFrame(StreamSession expected, long sequence, String attemptId,
                                         StreamFrameModality modality, Runnable revalidateAuthority) {
            Objects.requireNonNull(revalidateAuthority, "revalidateAuthority").run();
            return beginFrame(expected, sequence, attemptId, modality);
        }
        StreamSession recordFrame(StreamSession expected, long sequence, long payloadBytes, boolean endOfStream);
        /** Whether this store can preserve raw VIDEO source PTS with the frame ACK and EOS. */
        default boolean supportsSourcePresentationTimeCheckpoint() { return false; }
        /** Commits an optional source-reported ordinal checkpoint in the same transaction as the Media ACK. */
        default StreamSession recordFrame(
                StreamSession expected, long sequence, long payloadBytes, boolean endOfStream,
                String sourceVersion, Long sourceCursor) {
            if (sourceVersion != null || sourceCursor != null) {
                throw new UnsupportedOperationException("Durable source-position checkpoint is unavailable");
            }
            return recordFrame(expected, sequence, payloadBytes, endOfStream);
        }
        /** Commits an exact raw VIDEO source-time observation with its source pair and Media ACK. */
        default StreamSession recordFrame(
                StreamSession expected, long sequence, long payloadBytes, boolean endOfStream,
                String sourceVersion, Long sourceCursor, SourcePresentationTime sourcePresentationTime) {
            if (sourcePresentationTime != null) {
                throw new UnsupportedOperationException(
                        "Durable source presentation-time checkpoint is unavailable");
            }
            return recordFrame(expected, sequence, payloadBytes, endOfStream, sourceVersion, sourceCursor);
        }
        /** Commits modality with source position, raw VIDEO time, and the Media ACK in one transaction. */
        default StreamSession recordFrame(
                StreamSession expected, long sequence, long payloadBytes, boolean endOfStream,
                String sourceVersion, Long sourceCursor, SourcePresentationTime sourcePresentationTime,
                StreamFrameModality modality) {
            if (modality != null) {
                throw new UnsupportedOperationException("Durable per-frame modality checkpoint is unavailable");
            }
            return recordFrame(expected, sequence, payloadBytes, endOfStream,
                    sourceVersion, sourceCursor, sourcePresentationTime);
        }
        /**
         * Recheck current source and consent immediately before recording an ACK or EOS. The
         * callback throws if authority has changed or cannot be verified. A durable implementation
         * must invoke it after locking and matching the reservation, before advancing any cursor or
         * receipt. The compatibility path supplies a final pre-call check for local stores only.
         */
        default StreamSession recordFrame(
                StreamSession expected, long sequence, long payloadBytes, boolean endOfStream,
                String sourceVersion, Long sourceCursor, SourcePresentationTime sourcePresentationTime,
                StreamFrameModality modality, Runnable revalidateAuthority) {
            Objects.requireNonNull(revalidateAuthority, "revalidateAuthority").run();
            return recordFrame(expected, sequence, payloadBytes, endOfStream,
                    sourceVersion, sourceCursor, sourcePresentationTime, modality);
        }
        /** Persist the digest of the source frame, including native timing, with this exact ACK. */
        default StreamSession recordCaptureFrame(StreamSession expected, long sequence, long bufferedBytes,
                String sourceVersion, long sourceCursor, SourcePresentationTime pts, StreamFrameModality modality,
                String fingerprint, Runnable revalidateAuthority) {
            throw new UnsupportedOperationException("Capture receipt persistence is unavailable");
        }

        /** Check all earlier effects selected by the canonical session against the authenticated peer index.
         * The resolver receives the absolute sequence. No caller-chosen subrange.
         */
        default boolean matchesCaptureHistory(StreamSession session,
                java.util.function.LongFunction<CaptureFrameProof> sourceFingerprint) {
            return false;
        }

        /** Records a provider timeout/crash/ambiguous acknowledgement and prevents blind replay. */
        default StreamSession markFrameOutcomeUnknown(StreamSession expected) {
            throw new UnsupportedOperationException("Durable unknown stream outcome is unavailable");
        }
        default StreamSession recordFinalAcknowledgement(StreamSession expected) {
            throw new UnsupportedOperationException("Stream final acknowledgement is unavailable");
        }
        StreamSession transition(StreamSession expected, StreamState target);
        boolean tokenMatches(String tenantId, String sessionId, String connectionTokenHash);
        boolean durable();
        boolean productionEligible();
        boolean ready();
        @Override default void close() { }
    }

    public interface MediaProcessingProvider extends AutoCloseable {
        String providerId();
        default String providerVersion() { return "unspecified"; }
        default String modelVersion(JobType modality) { return providerVersion(); }
        Set<JobType> capabilities();
        /**
         * Exact STT profile candidate. An absent profile is unqualified; a provider capability
         * declaration or a caller-supplied model hint is not profile admission evidence.
         */
        default java.util.Optional<MediaSpeechToTextAdmission.Profile> speechToTextProfile() {
            return java.util.Optional.empty();
        }
        /**
         * Optional observed capability projections. Declaring a job type is not evidence of
         * codec, timing, confidence, biometric, or model support; providers must override this
         * method with source-backed facts before production admission.
         */
        default List<MediaModalityContracts.CapabilityProfile> capabilityProfiles() {
            return List.of();
        }
        /**
         * Real, source-owned quality evidence for the exact provider modality and model revision.
         * The default exposes no measurement; callers must not infer quality from readiness,
         * an arbitrary evidence reference, source metadata, or a candidate model.
         *
         * <p>This read-only telemetry seam does not qualify or admit any provider. An
         * implementation must verify its evaluation report and source rights independently.
         * Only immutable source-linked records matching the requested identity may be returned.
         */
        default java.util.Optional<MediaModalityContracts.ProviderQualityObservation>
                qualityObservation(JobType modality, String modelRevision) {
            return java.util.Optional.empty();
        }
        /**
         * All source-owned measured observations for the exact provider modality and
         * model revision, including any bounded per-locale series a verified
         * evaluation report carries. The default wraps the single aggregate
         * observation; each returned row must independently match the requested
         * provider identity, modality and revision. An empty list is the honest
         * absent/missing state, never a zero score.
         */
        default List<MediaModalityContracts.ProviderQualityObservation>
                qualityObservations(JobType modality, String modelRevision) {
            return qualityObservation(modality, modelRevision)
                    .map(List::of).orElse(List.of());
        }
        default MediaModalityContracts.ProviderHealth health() {
            return new MediaModalityContracts.ProviderHealth(
                    providerId(), providerVersion(),
                    ready() ? MediaModalityContracts.ProviderHealthStatus.DEGRADED
                            : MediaModalityContracts.ProviderHealthStatus.UNAVAILABLE,
                    processingBoundary() == ProcessingBoundary.LOCAL
                            ? MediaModalityContracts.DegradationPolicy.LOCAL_DIAGNOSTIC_ONLY
                            : MediaModalityContracts.DegradationPolicy.FAIL_CLOSED,
                    ready() ? "provider readiness is not an observed modality health report"
                            : "provider is not ready", java.time.Instant.now());
        }
        default MediaModalityContracts.DegradationPolicy degradationPolicy(JobType modality) {
            return processingBoundary() == ProcessingBoundary.LOCAL
                    ? MediaModalityContracts.DegradationPolicy.LOCAL_DIAGNOSTIC_ONLY
                    : MediaModalityContracts.DegradationPolicy.FAIL_CLOSED;
        }
        default MediaModalityContracts.ExecutionBounds executionBounds() {
            return MediaModalityContracts.ExecutionBounds.defaults();
        }
        /**
         * Opt-in validation of a job request's parameters against the provider contract. Runs synchronously on the
         * provider that will own the job, before any job, attempt, source read or provider effect is created. An
         * invalid request must throw {@link IllegalArgumentException}, which the job-create route reports as a typed
         * 400 INVALID_REQUEST. The default accepts every request, so existing providers are unaffected.
         */
        default void validateSubmission(ProcessingJobRequest request) { }
        boolean ready();
        boolean productionEligible();
        /**
         * Job types this provider does not serve itself but requires as independently
         * authorized downstream canonical child jobs (for example a multimodal
         * orchestrator delegating to STT and Vision). Providers with no downstream
         * fanout declare none.
         */
        default Set<JobType> delegatedCapabilities() {
            return Set.of();
        }
        /**
         * One-time composition binding: the owning runtime reports the job types that
         * currently have a usable provider other than this provider, evaluated with the
         * same readiness and production-eligibility rules used for dispatch. Providers
         * that require delegated children may consult it for conditional production
         * eligibility; an unbound provider must remain ineligible. The binding is
         * composition-time information only — it grants no rights and does not admit
         * any operation.
         */
        default void bindRuntimeCapabilities(Set<JobType> usableJobTypes) { }
        int priority();
        CompletableFuture<Map<String, Object>> process(ProcessingContext context);
        /**
         * Optional stable operation identity available before provider I/O. The runtime persists
         * it under the current attempt lease so a restart can query the exact effect without replay.
         */
        default Optional<ProviderAttemptIdentity> prepareAttemptIdentity(
                ProcessingJobRequest request, MediaArtifact artifact, ProviderAttemptContext attempt) {
            java.util.Objects.requireNonNull(request, "request");
            java.util.Objects.requireNonNull(artifact, "artifact");
            java.util.Objects.requireNonNull(attempt, "attempt");
            return Optional.empty();
        }
        default CompletableFuture<ProviderSubmission> processAttempt(
                ProcessingContext context, ProviderAttemptContext attempt) {
            java.util.Objects.requireNonNull(attempt, "attempt");
            return process(context).thenApply(ignored -> ProviderSubmission.unknown());
        }
        /**
         * Whether this provider's {@link #reconcileAttempt(ProviderAttemptQuery)} is an authoritative, read-only
         * statement about its effect that the runtime may use to finalize a dispatched job whose owner lease
         * expired (SUCCEEDED, FAILED or NO_EFFECT_PROVEN) instead of leaving it OUTCOME_UNKNOWN. Providers that
         * cannot prove an effect from durable local evidence must keep the default.
         */
        default boolean reconcilesExpiredAttempts() { return false; }
        /** Read-only exact lookup; default implementation never infers a result from a missing receipt. */
        default CompletableFuture<ProviderAttemptObservation> reconcileAttempt(ProviderAttemptQuery query) {
            java.util.Objects.requireNonNull(query, "query");
            return CompletableFuture.completedFuture(new ProviderAttemptObservation(
                    query, AttemptFinality.UNKNOWN, query.providerReceiptId(), Map.of(), "", Instant.now()));
        }
        /**
         * Copies one committed output bound to the exact persisted attempt query. The implementation must verify
         * receipt identity, output size and digest before writing to {@code target}; it must not close the caller's
         * stream. Providers without a binary output return empty. The limit bounds both accepted output size and
         * bytes written, and no spool path or output bytes belong in JSON job results.
         */
        default Optional<ProviderOutputDescriptor> copyCommittedOutput(
                ProviderAttemptQuery query, java.io.OutputStream target, long maxBytes) throws java.io.IOException {
            java.util.Objects.requireNonNull(query, "query");
            java.util.Objects.requireNonNull(target, "target");
            if (maxBytes < 1) throw new IllegalArgumentException("maxBytes must be positive");
            return Optional.empty();
        }
        default CancellationOutcome cancel(
                String tenantId, String principalId, String correlationId, String jobId) {
            return CancellationOutcome.UNSUPPORTED;
        }
        /**
         * Whether this provider has explicit proof that the supplied failure is safe to repeat on
         * another provider. Timeout and network errors occur after dispatch and are ambiguous by
         * default, so providers must opt in only when their protocol supplies a stronger no-effect,
         * idempotency, or reconciliation guarantee.
         */
        default boolean fallbackEligible(Throwable failure) { return false; }
        /**
         * Returns a final observation only when the provider can query this exact tenant, job,
         * request, and attempt identity. Implementations must not create or retry provider work.
         */
        default Optional<ProviderObservation> reconcileAttempt(
                String tenantId, String jobId, String requestId, int attemptNumber) {
            return Optional.empty();
        }
        default ProcessingBoundary processingBoundary() { return ProcessingBoundary.EXTERNAL; }
        default String processingRegion() { return "unspecified"; }
        default ProviderDataRetention providerDataRetention() { return ProviderDataRetention.UNKNOWN; }
        default void verifyReady() {
            if (!ready()) throw new IllegalStateException("Media provider is not ready: " + providerId());
            if (processingBoundary() == null) throw new IllegalStateException("Media provider processing boundary is missing");
            if (providerVersion() == null || providerVersion().isBlank()) {
                throw new IllegalStateException("Media provider version is missing: " + providerId());
            }
            if (productionEligible() && "unspecified".equalsIgnoreCase(providerVersion())) {
                throw new IllegalStateException(
                        "Production Media provider version must be explicit: " + providerId());
            }
            List<MediaModalityContracts.CapabilityProfile> profiles = capabilityProfiles();
            if (profiles.stream().anyMatch(profile ->
                    !providerId().equals(profile.providerId())
                            || !providerVersion().equals(profile.providerVersion()))) {
                throw new IllegalStateException(
                        "Media provider capability profile identity does not match provider identity: " + providerId());
            }
            Set<JobType> profiled = profiles.stream()
                    .map(MediaModalityContracts.CapabilityProfile::modality)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            if (productionEligible() && profiles.isEmpty()) {
                throw new IllegalStateException(
                        "Production Media provider must supply explicit observed capability profiles: "
                                + providerId());
            }
            if (productionEligible() && profiles.stream().anyMatch(profile ->
                    profile.health().status() != MediaModalityContracts.ProviderHealthStatus.HEALTHY)) {
                throw new IllegalStateException(
                        "Production Media provider capability health must be explicitly healthy: " + providerId());
            }
            if (!profiles.isEmpty()
                    && (profiles.size() != profiled.size() || !profiled.equals(Set.copyOf(capabilities())))) {
                throw new IllegalStateException(
                        "Media provider capability profiles do not exactly match declared modalities: " + providerId());
            }
        }
        @Override default void close() { }
    }

    public interface MediaStreamingProvider extends AutoCloseable {
        String providerId();
        Set<StreamKind> capabilities();
        boolean ready();
        boolean productionEligible();
        int priority();
        CompletableFuture<StreamAck> accept(StreamContext context, StreamFrame frame);
        default ProcessingBoundary processingBoundary() { return ProcessingBoundary.EXTERNAL; }
        default String processingRegion() { return "unspecified"; }
        default ProviderDataRetention providerDataRetention() { return ProviderDataRetention.UNKNOWN; }
        /**
         * Verifies the provider identity and declared stream capabilities before composition.
         * Readiness alone is not sufficient: a provider with no usable stream kind must not make
         * the runtime appear ready.
         */
        default void verifyReady() {
            if (!ready()) throw new IllegalStateException("Media streaming provider is not ready: " + providerId());
            if (providerId() == null || providerId().isBlank()) {
                throw new IllegalStateException("Media streaming provider ID is missing");
            }
            if (processingBoundary() == null) {
                throw new IllegalStateException("Media streaming provider processing boundary is missing");
            }
            Set<StreamKind> declared = capabilities();
            if (declared == null || declared.isEmpty()) {
                throw new IllegalStateException("Media streaming provider declares no stream capabilities: " + providerId());
            }
        }
        default MediaModalityContracts.ProviderHealth health() {
            return new MediaModalityContracts.ProviderHealth(
                    providerId(), "stream-provider-v1",
                    ready() ? MediaModalityContracts.ProviderHealthStatus.HEALTHY
                            : MediaModalityContracts.ProviderHealthStatus.UNAVAILABLE,
                    processingBoundary() == ProcessingBoundary.LOCAL
                            ? MediaModalityContracts.DegradationPolicy.LOCAL_DIAGNOSTIC_ONLY
                            : MediaModalityContracts.DegradationPolicy.FAIL_CLOSED,
                    ready() ? "" : "provider is not ready", java.time.Instant.now());
        }
        default void closeSession(StreamContext context) { }
        @Override default void close() { }
    }

    /** Providers that can verify an explicit, attempt-bound final close response. */
    public interface AcknowledgingMediaStreamingProvider extends MediaStreamingProvider {
        /** Empty means the close was attempted without a final acknowledgment. */
        Optional<StreamCloseAcknowledgement> closeSessionAcknowledged(StreamContext context);
    }

    public record ProcessingContext(
            ProcessingJobRequest request,
            MediaArtifact artifact,
            Cancellation cancellation,
            ConsentDecision consentDecision,
            MediaArtifactContentReader sourceContentReader,
            MediaSourceAuthorizationContracts.Evidence sourceAuthorization,
            MediaChildJobDispatcher childDispatcher,
            Instant deadline,
            MonotonicDeadline monotonicDeadline) {
        public ProcessingContext {
            java.util.Objects.requireNonNull(request, "request");
            java.util.Objects.requireNonNull(artifact, "artifact");
            java.util.Objects.requireNonNull(cancellation, "cancellation");
            consentDecision = consentDecision == null ? ConsentDecision.unverified() : consentDecision;
            deadline = deadline == null ? Instant.MAX : deadline;
            monotonicDeadline = monotonicDeadline == null
                    ? MonotonicDeadline.fromWallDeadline(deadline, System::nanoTime, Instant::now)
                    : monotonicDeadline;
        }
        public ProcessingContext(ProcessingJobRequest request, MediaArtifact artifact, Cancellation cancellation,
                ConsentDecision consentDecision, MediaArtifactContentReader sourceContentReader,
                MediaSourceAuthorizationContracts.Evidence sourceAuthorization,
                MediaChildJobDispatcher childDispatcher, Instant deadline) {
            this(request, artifact, cancellation, consentDecision, sourceContentReader,
                    sourceAuthorization, childDispatcher, deadline, null);
        }
        public ProcessingContext(
                ProcessingJobRequest request, MediaArtifact artifact, Cancellation cancellation,
                ConsentDecision consentDecision, MediaArtifactContentReader sourceContentReader,
                MediaSourceAuthorizationContracts.Evidence sourceAuthorization,
                MediaChildJobDispatcher childDispatcher) {
            this(request, artifact, cancellation, consentDecision, sourceContentReader,
                    sourceAuthorization, childDispatcher, Instant.MAX);
        }
        public ProcessingContext(
                ProcessingJobRequest request, MediaArtifact artifact, Cancellation cancellation,
                ConsentDecision consentDecision) {
            this(request, artifact, cancellation, consentDecision, null, null, null);
        }
        public ProcessingContext(
                ProcessingJobRequest request, MediaArtifact artifact, Cancellation cancellation,
                ConsentDecision consentDecision, MediaArtifactContentReader sourceContentReader) {
            this(request, artifact, cancellation, consentDecision, sourceContentReader, null, null);
        }
        public ProcessingContext(
                ProcessingJobRequest request, MediaArtifact artifact, Cancellation cancellation,
                ConsentDecision consentDecision, MediaArtifactContentReader sourceContentReader,
                MediaSourceAuthorizationContracts.Evidence sourceAuthorization) {
            this(request, artifact, cancellation, consentDecision, sourceContentReader,
                    sourceAuthorization, null);
        }
        public ProcessingContext(ProcessingJobRequest request, MediaArtifact artifact, Cancellation cancellation) {
            this(request, artifact, cancellation, ConsentDecision.unverified(), null, null, null);
        }

        /**
         * Remaining broker compute budget, capped to the typed broker maximum. The legacy
         * {@code now} argument is retained for source compatibility; elapsed time is measured
         * from the monotonic deadline captured when this context was created.
         */
        @Deprecated
        public long remainingBudgetMillis(Instant now) {
            java.util.Objects.requireNonNull(now, "now");
            return monotonicDeadline.remainingBudgetMillis();
        }

        public MonotonicDeadline deadlineBudget() { return monotonicDeadline; }

        /** Absolute elapsed-time deadline immune to wall-clock adjustments. */
        public static final class MonotonicDeadline {
            private final long deadlineNanos;
            private final java.util.function.LongSupplier nanoClock;
            private final boolean unbounded;
            private MonotonicDeadline(long deadlineNanos, java.util.function.LongSupplier nanoClock) {
                this(deadlineNanos, nanoClock, false);
            }
            private MonotonicDeadline(long deadlineNanos, java.util.function.LongSupplier nanoClock,
                    boolean unbounded) {
                this.deadlineNanos = deadlineNanos;
                this.nanoClock = java.util.Objects.requireNonNull(nanoClock, "nanoClock");
                this.unbounded = unbounded;
            }
            public static MonotonicDeadline after(Duration budget) {
                return after(budget, System::nanoTime);
            }
            public static MonotonicDeadline after(Duration budget, java.util.function.LongSupplier clock) {
                long nanos;
                try { nanos = budget.toNanos(); } catch (ArithmeticException overflow) { nanos = Long.MAX_VALUE; }
                return new MonotonicDeadline(clock.getAsLong() + Math.max(0, nanos), clock);
            }
            private static MonotonicDeadline fromWallDeadline(Instant wallDeadline,
                    java.util.function.LongSupplier nanoClock, java.util.function.Supplier<Instant> wallClock) {
                if (Instant.MAX.equals(wallDeadline)) return new MonotonicDeadline(0, nanoClock, true);
                Duration remaining;
                try { remaining = Duration.between(wallClock.get(), wallDeadline); }
                catch (ArithmeticException overflow) { remaining = Duration.ofNanos(Long.MAX_VALUE); }
                return after(remaining.isNegative() ? Duration.ZERO : remaining, nanoClock);
            }
            public long remainingNanos() { return unbounded ? Long.MAX_VALUE : deadlineNanos - nanoClock.getAsLong(); }
            public boolean expired() { return !unbounded && remainingNanos() <= 0; }
            public long remainingBudgetMillis() {
                long remaining = remainingNanos();
                return remaining <= 0 ? 0 : Math.min(WhisperComputeContracts.MAX_REMAINING_BUDGET_MILLIS,
                        java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remaining));
            }
            /** Returns the earlier of this deadline and a cap measured on the same clock. */
            public MonotonicDeadline boundedBy(Duration cap) {
                java.util.Objects.requireNonNull(cap, "cap");
                long capNanos;
                try { capNanos = cap.toNanos(); } catch (ArithmeticException overflow) { capNanos = Long.MAX_VALUE; }
                long now = nanoClock.getAsLong();
                long capRemaining = Math.max(0, capNanos);
                long parentRemaining = unbounded ? Long.MAX_VALUE : deadlineNanos - now;
                return capRemaining < parentRemaining
                        ? new MonotonicDeadline(now + capRemaining, nanoClock)
                        : this;
            }
        }

        /** Copy verified source bytes to bounded staging; contexts without an admitted reader fail closed. */
        public ArtifactContentReadReceipt copySourceContentTo(java.io.OutputStream target, long maxBytes)
                throws java.io.IOException {
            if (sourceContentReader == null) {
                throw new IllegalStateException("MEDIA_SOURCE_CONTENT_NOT_ADMITTED: verified source reader is unavailable");
            }
            return sourceContentReader.copyTo(target, maxBytes);
        }

        /** Exact child-dispatch boundary; contexts without an admitted dispatcher fail closed. */
        public MediaChildJobDispatcher requireChildDispatcher() {
            if (childDispatcher == null) {
                throw new IllegalStateException(
                        "MEDIA_CHILD_DISPATCH_NOT_ADMITTED: canonical child job dispatch is unavailable");
            }
            return childDispatcher;
        }
    }

    public record StreamContext(
            StreamSession session,
            Cancellation cancellation,
            ConsentDecision consentDecision,
            MediaGovernanceContext governanceContext) {
        public StreamContext {
            java.util.Objects.requireNonNull(session, "session");
            java.util.Objects.requireNonNull(cancellation, "cancellation");
            consentDecision = consentDecision == null ? ConsentDecision.unverified() : consentDecision;
            governanceContext = governanceContext == null
                    ? MediaGovernanceContext.compatibilityDefault() : governanceContext;
        }
        public StreamContext(StreamSession session, Cancellation cancellation) {
            this(session, cancellation, ConsentDecision.unverified(), MediaGovernanceContext.compatibilityDefault());
        }
    }

    public static final class Cancellation {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final java.util.concurrent.atomic.AtomicReference<ParentCancellationContext> parentCancellationContext =
                new java.util.concurrent.atomic.AtomicReference<>();
        private final java.util.concurrent.ConcurrentMap<Long, CancellationListener> listeners =
                new java.util.concurrent.ConcurrentHashMap<>();
        private final java.util.concurrent.atomic.AtomicLong listenerIds =
                new java.util.concurrent.atomic.AtomicLong();
        private final Object listenerLock = new Object();
        public boolean cancelled() { return cancelled.get(); }
        public java.util.Optional<ParentCancellationContext> parentCancellationContext() {
            return java.util.Optional.ofNullable(parentCancellationContext.get());
        }
        public void cancel() {
            cancel(null);
        }
        /** Carries a persisted parent request only across an explicit cancellation cascade. */
        public void cancel(ParentCancellationContext parentRequest) {
            if (parentRequest != null) {
                ParentCancellationContext prior = parentCancellationContext.get();
                if (prior == null) parentCancellationContext.compareAndSet(null, parentRequest);
                prior = parentCancellationContext.get();
                if (!parentRequest.equals(prior)) {
                    throw new IllegalStateException("Media cancellation cause cannot be rebound");
                }
            }
            java.util.List<CancellationListener> notify;
            synchronized (listenerLock) {
                if (!cancelled.compareAndSet(false, true)) return;
                notify = java.util.List.copyOf(listeners.values());
                listeners.clear();
            }
            notify.forEach(CancellationListener::invoke);
        }

        /**
         * Register a cancellation callback. Registration and cancellation are race-safe:
         * a callback registered concurrently with cancellation runs exactly once.
         */
        public AutoCloseable onCancel(Runnable callback) {
            java.util.Objects.requireNonNull(callback, "callback");
            CancellationListener listener = new CancellationListener(callback);
            long id;
            synchronized (listenerLock) {
                if (cancelled.get()) {
                    listener.invoke();
                    return () -> { };
                }
                id = listenerIds.incrementAndGet();
                listeners.put(id, listener);
            }
            return () -> {
                synchronized (listenerLock) {
                    listeners.remove(id, listener);
                }
            };
        }

        public void throwIfCancelled() {
            if (cancelled()) throw new java.util.concurrent.CancellationException("Media operation cancelled");
        }

        private static final class CancellationListener {
            private final Runnable callback;
            private final AtomicBoolean invoked = new AtomicBoolean();
            private CancellationListener(Runnable callback) { this.callback = callback; }
            private void invoke() {
                if (!invoked.compareAndSet(false, true)) return;
                try {
                    callback.run();
                } catch (RuntimeException ignored) {
                    // Cancellation is best-effort and one listener cannot suppress the others.
                }
            }
        }
    }

    /** Immutable cause propagated only for an explicitly persisted parent job cancellation. */
    public record ParentCancellationContext(
            String tenantId,
            String parentJobId,
            String cancellationRequestId,
            String originCorrelationId,
            String cancellationEventId,
            String reason) {
        public ParentCancellationContext {
            tenantId = requireNonBlank(tenantId, "tenantId");
            parentJobId = requireNonBlank(parentJobId, "parentJobId");
            cancellationRequestId = requireNonBlank(cancellationRequestId, "cancellationRequestId");
            originCorrelationId = requireNonBlank(originCorrelationId, "originCorrelationId");
            cancellationEventId = requireNonBlank(cancellationEventId, "cancellationEventId");
            reason = requireNonBlank(reason, "reason");
            if (!java.util.Set.of("USER_REQUEST", "POLICY_CHANGE", "ADMINISTRATIVE_STOP").contains(reason)) {
                throw new IllegalArgumentException("reason is outside the cancellation request enum");
            }
        }
        private static String requireNonBlank(String value, String name) {
            if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " must not be blank");
            return value;
        }
    }

    private static String requireSha256(String value) {
        String normalized = required(value, "sha256").toLowerCase(Locale.ROOT);
        if (!normalized.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("sha256 must contain 64 hexadecimal characters");
        return normalized;
    }

    private static Map<String, Object> immutableJsonObject(Map<String, Object> value) {
        @SuppressWarnings("unchecked")
        Map<String, Object> copy = (Map<String, Object>) immutableJsonValue(value, new IdentityHashMap<>(), 0);
        return copy;
    }

    private static Object immutableJsonValue(
            Object value, IdentityHashMap<Object, Boolean> active, int depth) {
        if (depth > 64) throw new IllegalArgumentException("Media request parameters exceed maximum JSON nesting");
        if (value == null || value instanceof String || value instanceof Boolean) return value;
        if (value instanceof MediaModalityContracts.ContextReference) return value;
        if (value instanceof Number number) {
            if (!(number instanceof Byte || number instanceof Short || number instanceof Integer
                    || number instanceof Long || number instanceof java.math.BigInteger
                    || number instanceof java.math.BigDecimal || number instanceof Double
                    || number instanceof Float)) {
                throw new IllegalArgumentException("Media request number type is not a supported JSON number");
            }
            if ((number instanceof Double d && !Double.isFinite(d))
                    || (number instanceof Float f && !Float.isFinite(f))) {
                throw new IllegalArgumentException("Media request parameters cannot contain non-finite numbers");
            }
            return number;
        }
        if (active.put(value, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("Media request parameters cannot contain cyclic values");
        }
        try {
            if (value instanceof Map<?, ?> map) {
                Map<String, Object> copy = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!(entry.getKey() instanceof String key)) {
                        throw new IllegalArgumentException("Media request parameter object keys must be strings");
                    }
                    copy.put(key, immutableJsonValue(entry.getValue(), active, depth + 1));
                }
                return Collections.unmodifiableMap(copy);
            }
            if (value instanceof List<?> list) {
                List<Object> copy = new ArrayList<>(list.size());
                for (Object item : list) copy.add(immutableJsonValue(item, active, depth + 1));
                return Collections.unmodifiableList(copy);
            }
            if (value.getClass().isArray()) {
                int length = Array.getLength(value);
                Object copy = Array.newInstance(value.getClass().getComponentType(), length);
                for (int i = 0; i < length; i++) {
                    Array.set(copy, i, immutableJsonValue(Array.get(value, i), active, depth + 1));
                }
                return copy;
            }
            throw new IllegalArgumentException(
                    "Unsupported Media request parameter value type: " + value.getClass().getName());
        } finally {
            active.remove(value);
        }
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        return value.trim();
    }

    private static String boundedSnapshotText(String value, String field, int maximumLength) {
        String normalized = required(value, field);
        if (!normalized.equals(value) || normalized.length() > maximumLength
                || normalized.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field + " is malformed or too long");
        }
        return normalized;
    }

    private static String optionalSnapshotText(String value, String field, int maximumLength) {
        if (value == null || value.isBlank()) return "";
        return boundedSnapshotText(value, field, maximumLength);
    }

    private static String requirePrefixedSha256(String value, String field) {
        String normalized = required(value, field);
        if (!normalized.matches("sha256:[0-9a-f]{64}")) {
            throw new IllegalArgumentException(field + " must be sha256:<64 lowercase hex>");
        }
        return normalized;
    }

    private static void validateCanonicalTargetOperation(
            JobType jobType, String operationRef, Long operationVersion) {
        if (operationRef == null && operationVersion == null) {
            if (jobType == JobType.RENDER) {
                throw new IllegalArgumentException("RENDER jobs must bind submit-render v1");
            }
            return;
        }
        if (operationRef == null || operationVersion == null) {
            throw new IllegalArgumentException(
                    "canonical target operation reference and version must be supplied together");
        }
        if (jobType == JobType.RENDER) {
            boolean recorderRender = "media.operation.action.submit-render".equals(operationRef) && operationVersion == 1L;
            boolean creativeOperation = CreativeOperationSubmissionSnapshot.supportedJobOperation(
                    operationRef, operationVersion);
            if (!recorderRender && !creativeOperation) {
                throw new IllegalArgumentException("RENDER job must bind one supported exact render operation");
            }
        } else if (jobType != JobType.VISION && jobType != JobType.MULTIMODAL
                && !(jobType == JobType.TRANSCODE
                    && MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(operationRef)
                    && operationVersion == MediaTranscodeSubmissionSnapshot.OPERATION_VERSION)) {
            throw new IllegalArgumentException(
                    "canonical target operation binding is unsupported for this job type");
        }
        if (operationRef.isBlank() || !operationRef.equals(operationRef.trim()) || operationRef.length() > 192) {
            throw new IllegalArgumentException(
                    "canonical target operation reference must be nonblank, unpadded, and at most 192 characters");
        }
        if (operationVersion < 1 || operationVersion > 9_007_199_254_740_991L) {
            throw new IllegalArgumentException("canonical target operation version is outside the supported range");
        }
    }

    private static boolean hasEdgeWhitespace(String value) {
        if (value.isEmpty()) return false;
        int first = value.codePointAt(0);
        int last = value.codePointBefore(value.length());
        return isWhitespace(first) || isWhitespace(last);
    }

    private static boolean isWhitespace(int codePoint) {
        return Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint);
    }

    private static String normalizedRequired(String value, String field) {
        return required(value, field).toLowerCase(Locale.ROOT);
    }

    private static Set<String> normalizedSet(Set<String> values) {
        return Set.copyOf(values == null ? Set.of() : values.stream()
                .filter(java.util.Objects::nonNull)
                .map(value -> value.trim().toLowerCase(Locale.ROOT))
                .filter(value -> !value.isBlank())
                .toList());
    }

    private static String optional(String value) {
        return value == null ? "" : value.trim();
    }

    private static String metadataPurpose(Map<String, Object> metadata) {
        Object value = metadata == null ? null : metadata.get("purpose");
        if (value instanceof String text && !text.isBlank()) return text.trim().toLowerCase(Locale.ROOT);
        return "unspecified";
    }
}
