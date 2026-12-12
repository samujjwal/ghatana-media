package com.ghatana.media.runtime;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Canonical owner for principal-scoped Media consent records and mutation receipts.
 *
 * <p>Tenant/principal identity and current policy authority are supplied by the verified host, never
 * by caller-controlled identity fields. Every mutation is scoped by requestId and a receiver-computed
 * fingerprint. Implementations persist the state change and exact result receipt atomically.</p>
 *
 * @doc.type interface
 * @doc.purpose Grant, inspect, list, and revoke principal-owned Media consent
 * @doc.layer product
 * @doc.pattern SPI, Repository, PrivacyControl
 */
public interface MediaConsentAdministration extends AutoCloseable {
    String GRANT_OPERATION = "media.operation.consent-record-grant.v1";
    String REVOKE_OPERATION = "media.operation.consent-record-revoke.v1";

    String administrationId();

    boolean ready();

    boolean productionEligible();

    ConsentMutationResult grant(GrantRequest request);

    Optional<ConsentMutationResult> revoke(RevokeRequest request);

    ConsentObservation<Optional<ConsentRecord>> inspect(String tenantId, String principalId, String consentId);

    ConsentObservation<List<ConsentRecord>> listObserved(String tenantId, String principalId, int limit);

    /** Legacy source-compatible read projection. New HTTP reads use {@link #inspect}. */
    default Optional<ConsentRecord> find(String tenantId, String principalId, String consentId) {
        return inspect(tenantId, principalId, consentId).value();
    }

    /** Legacy source-compatible read projection. New HTTP reads use {@link #listObserved}. */
    default List<ConsentRecord> list(String tenantId, String principalId, int limit) {
        return listObserved(tenantId, principalId, limit).value();
    }

    @Override
    default void close() { }

    record GrantRequest(
            String tenantId,
            String principalId,
            String requestId,
            String correlationId,
            String authorityRef,
            Set<String> purposes,
            Set<String> allowedRegions,
            boolean externalProcessingAllowed,
            boolean biometricProcessingAllowed,
            Instant expiresAt) {
        public GrantRequest {
            tenantId = required(tenantId, "tenantId");
            principalId = required(principalId, "principalId");
            requestId = MediaConsentAdministration.requestId(requestId);
            correlationId = optionalCorrelation(correlationId, requestId);
            authorityRef = required(authorityRef, "authorityRef");
            purposes = normalizedRequired(purposes, "purposes");
            allowedRegions = normalized(allowedRegions);
            if (externalProcessingAllowed && allowedRegions.isEmpty()) {
                throw new IllegalArgumentException(
                        "allowedRegions must not be empty when external processing is allowed");
            }
            if (expiresAt != null) {
                Instant persistedPrecision = Instant.ofEpochMilli(expiresAt.toEpochMilli());
                if (!persistedPrecision.equals(expiresAt)) {
                    throw new IllegalArgumentException("expiresAt must have millisecond precision");
                }
                expiresAt = persistedPrecision;
            }
        }

        public String payloadFingerprint() {
            return grantFingerprint(purposes, allowedRegions, externalProcessingAllowed,
                    biometricProcessingAllowed, expiresAt);
        }
    }

    static String grantFingerprint(
            Set<String> purposes,
            Set<String> allowedRegions,
            boolean externalProcessingAllowed,
            boolean biometricProcessingAllowed,
            Instant expiresAt) {
            Set<String> normalizedPurposes = normalizedRequired(purposes, "purposes");
            Set<String> normalizedRegions = normalized(allowedRegions);
            MessageDigest digest = digest();
            append(digest, GRANT_OPERATION);
            appendSet(digest, normalizedPurposes);
            appendSet(digest, normalizedRegions);
            append(digest, Boolean.toString(externalProcessingAllowed));
            append(digest, Boolean.toString(biometricProcessingAllowed));
            append(digest, expiresAt == null ? "<null>" : Long.toString(expiresAt.toEpochMilli()));
            return "sha256:" + HexFormat.of().formatHex(digest.digest());
    }

    /** Exact host-enriched whole-record revoke guarded by the owner-read version and stored scope. */
    record RevokeRequest(
            String tenantId,
            String principalId,
            String requestId,
            String correlationId,
            String consentId,
            long expectedVersion,
            ConsentRecord expectedRecord,
            String authorityRef) {
        public RevokeRequest {
            tenantId = required(tenantId, "tenantId");
            principalId = required(principalId, "principalId");
            requestId = MediaConsentAdministration.requestId(requestId);
            correlationId = optionalCorrelation(correlationId, requestId);
            consentId = required(consentId, "consentId");
            if (expectedVersion < 1) throw new IllegalArgumentException("expectedVersion must be positive");
            expectedRecord = java.util.Objects.requireNonNull(expectedRecord, "expectedRecord");
            if (!tenantId.equals(expectedRecord.tenantId()) || !principalId.equals(expectedRecord.principalId())
                    || !consentId.equals(expectedRecord.consentId()) || expectedVersion != expectedRecord.version()) {
                throw new IllegalArgumentException("expectedRecord must be the exact host-scoped version");
            }
            authorityRef = required(authorityRef, "authorityRef");
        }

        public String payloadFingerprint() {
            return revokeFingerprint(consentId, expectedVersion, expectedRecord);
        }
    }

    static String revokeFingerprint(
            String consentId, long expectedVersion, ConsentRecord expectedRecord) {
            MessageDigest digest = digest();
            append(digest, REVOKE_OPERATION);
            append(digest, required(consentId, "consentId"));
            append(digest, Long.toString(expectedVersion));
            append(digest, required(expectedRecord.tenantId(), "expectedRecord.tenantId"));
            append(digest, required(expectedRecord.principalId(), "expectedRecord.principalId"));
            append(digest, required(expectedRecord.consentId(), "expectedRecord.consentId"));
            appendSet(digest, expectedRecord.purposes());
            appendSet(digest, expectedRecord.allowedRegions());
            append(digest, Boolean.toString(expectedRecord.externalProcessingAllowed()));
            append(digest, Boolean.toString(expectedRecord.biometricProcessingAllowed()));
            append(digest, Long.toString(expectedRecord.grantedAt().toEpochMilli()));
            append(digest, expectedRecord.expiresAt() == null ? "<null>"
                    : Long.toString(expectedRecord.expiresAt().toEpochMilli()));
            append(digest, expectedRecord.revokedAt() == null ? "<null>"
                    : Long.toString(expectedRecord.revokedAt().toEpochMilli()));
            append(digest, Long.toString(expectedRecord.version()));
            return "sha256:" + HexFormat.of().formatHex(digest.digest());
    }

    record ConsentRecord(
            String tenantId,
            String consentId,
            String principalId,
            Set<String> purposes,
            Set<String> allowedRegions,
            boolean externalProcessingAllowed,
            boolean biometricProcessingAllowed,
            Instant grantedAt,
            Instant expiresAt,
            Instant revokedAt,
            long version) {
        public ConsentRecord {
            tenantId = required(tenantId, "tenantId");
            consentId = required(consentId, "consentId");
            principalId = required(principalId, "principalId");
            purposes = normalizedRequired(purposes, "purposes");
            allowedRegions = normalized(allowedRegions);
            grantedAt = java.util.Objects.requireNonNull(grantedAt, "grantedAt");
            if (expiresAt != null && !expiresAt.isAfter(grantedAt)) {
                throw new IllegalArgumentException("expiresAt must be after grantedAt");
            }
            if (revokedAt != null && revokedAt.isBefore(grantedAt)) {
                throw new IllegalArgumentException("revokedAt must not precede grantedAt");
            }
            if (version < 1) throw new IllegalArgumentException("version must be positive");
        }

        public boolean activeAt(Instant instant) {
            return revokedAt == null && !grantedAt.isAfter(instant)
                    && (expiresAt == null || expiresAt.isAfter(instant));
        }
    }

    /** Stable reference to the exact stored consent object. */
    static String consentRef(ConsentRecord record) {
        java.util.Objects.requireNonNull(record, "record");
        return "media.consent/" + record.consentId();
    }

    /** Content-addressed reference to the exact persisted consent scope. */
    static String scopeRef(ConsentRecord record) {
        java.util.Objects.requireNonNull(record, "record");
        MessageDigest digest = digest();
        append(digest, "media.consent-scope.v1");
        appendSet(digest, record.purposes());
        appendSet(digest, record.allowedRegions());
        append(digest, Boolean.toString(record.externalProcessingAllowed()));
        append(digest, Boolean.toString(record.biometricProcessingAllowed()));
        append(digest, record.expiresAt() == null ? "<null>" : Long.toString(record.expiresAt().toEpochMilli()));
        return "media.consent-scope.v1:sha256:" + HexFormat.of().formatHex(digest.digest());
    }

    record ConsentMutationResult(
            ConsentRecord record,
            String requestId,
            String requestFingerprint,
            String receiptRef,
            String authorityRef,
            Instant observedAt,
            boolean replayed) {
        public ConsentMutationResult {
            record = java.util.Objects.requireNonNull(record, "record");
            requestId = MediaConsentAdministration.requestId(requestId);
            requestFingerprint = required(requestFingerprint, "requestFingerprint");
            receiptRef = required(receiptRef, "receiptRef");
            authorityRef = required(authorityRef, "authorityRef");
            observedAt = java.util.Objects.requireNonNull(observedAt, "observedAt");
        }
    }

    record ConsentObservation<T>(T value, String readVersion, Instant observedAt) {
        public ConsentObservation {
            value = java.util.Objects.requireNonNull(value, "value");
            readVersion = required(readVersion, "readVersion");
            observedAt = java.util.Objects.requireNonNull(observedAt, "observedAt");
        }
    }

    final class IdempotencyConflictException extends IllegalStateException {
        public IdempotencyConflictException() { super("Consent requestId is already bound to different intent"); }
    }

    final class VersionConflictException extends IllegalStateException {
        private final long expectedVersion;
        private final long currentVersion;

        public VersionConflictException(long expectedVersion, long currentVersion) {
            super("Consent version changed before mutation");
            this.expectedVersion = expectedVersion;
            this.currentVersion = currentVersion;
        }

        public long expectedVersion() { return expectedVersion; }
        public long currentVersion() { return currentVersion; }
    }

    final class AlreadyRevokedException extends IllegalStateException {
        public AlreadyRevokedException() { super("Consent record is already revoked"); }
    }

    final class AuthorityMismatchException extends SecurityException {
        public AuthorityMismatchException() { super("Consent authority or requested scope does not match"); }
    }

    final class OutcomeUnknownException extends IllegalStateException {
        public OutcomeUnknownException(Throwable cause) { super("Consent mutation outcome is uncertain", cause); }
    }

    final class OwnerUnavailableException extends RuntimeException {
        public OwnerUnavailableException(Throwable cause) { super("Consent owner is unavailable", cause); }
        public OwnerUnavailableException() { super("Consent owner is unavailable"); }
    }

    private static String requestId(String value) {
        String normalized = required(value, "requestId");
        if (normalized.length() > 128
                || !normalized.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new IllegalArgumentException("requestId must be an opaque 1-128 character identifier");
        }
        return normalized;
    }

    private static String optionalCorrelation(String value, String requestId) {
        return value == null || value.isBlank() ? requestId : required(value, "correlationId");
    }

    private static Set<String> normalizedRequired(Set<String> values, String field) {
        Set<String> normalized = normalized(values);
        if (normalized.isEmpty()) throw new IllegalArgumentException(field + " must not be empty");
        return normalized;
    }

    private static Set<String> normalized(Set<String> values) {
        if (values == null || values.isEmpty()) return Set.of();
        java.util.LinkedHashSet<String> result = new java.util.LinkedHashSet<>();
        for (String value : values) result.add(normalizedValue(value, "consent value"));
        return Set.copyOf(result);
    }

    private static String normalizedValue(String value, String field) {
        String normalized = required(value, field).toLowerCase(java.util.Locale.ROOT);
        if (normalized.codePointCount(0, normalized.length()) > 255
                || normalized.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field + " must be bounded text without control characters");
        }
        return normalized;
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static void appendSet(MessageDigest digest, Set<String> values) {
        List<String> sorted = values.stream().sorted().toList();
        append(digest, Integer.toString(sorted.size()));
        sorted.forEach(value -> append(digest, value));
    }

    private static void append(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        return value.trim();
    }
}
