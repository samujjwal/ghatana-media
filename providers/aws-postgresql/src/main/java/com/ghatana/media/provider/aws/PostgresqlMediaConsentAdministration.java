package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaConsentAdministration;
import com.ghatana.media.runtime.MediaConsentAdministration.ConsentMutationResult;
import com.ghatana.media.runtime.MediaConsentAdministration.ConsentObservation;
import com.ghatana.media.runtime.MediaConsentAdministration.ConsentRecord;
import com.ghatana.media.runtime.MediaConsentAdministration.GrantRequest;
import com.ghatana.media.runtime.MediaConsentAdministration.RevokeRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** PostgreSQL canonical owner for durable consent records and exact mutation receipts. */
public final class PostgresqlMediaConsentAdministration implements MediaConsentAdministration {
    private static final Logger audit = LoggerFactory.getLogger("media.auditTrail");
    private static final String ADMINISTRATION_ID = "postgresql-media-consent";
    private static final String SET_V2_PREFIX = String.valueOf((char) 1) + "ghatana-media-set-v2:";
    private static final String RECORD_COLUMNS = "tenant_id,consent_id,principal_id,purposes_csv,allowed_regions_csv,"
            + "external_processing_allowed,biometric_processing_allowed,granted_at,expires_at,revoked_at,version";

    private final MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    @Override public String administrationId() { return ADMINISTRATION_ID; }

    @Override
    public ConsentMutationResult grant(GrantRequest request) {
        ensureOpen();
        java.util.Objects.requireNonNull(request, "request");
        String consentId = UUID.randomUUID().toString();
        String receiptRef = UUID.randomUUID().toString();
        String fingerprint = request.payloadFingerprint();
        boolean committed = false;
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            if (!insertPendingReceipt(connection, request.tenantId(), request.principalId(), GRANT_OPERATION,
                    request.requestId(), fingerprint, receiptRef, request.authorityRef(), consentId)) {
                connection.rollback();
                return replayedReceipt(request.tenantId(), request.principalId(), GRANT_OPERATION,
                        request.requestId(), fingerprint);
            }

            Instant observedAt = databaseNow(connection);
            if (request.expiresAt() != null && !request.expiresAt().isAfter(observedAt)) {
                connection.rollback();
                throw new IllegalArgumentException("expiresAt must be in the future for a new grant");
            }
            ConsentRecord record = new ConsentRecord(
                    request.tenantId(), consentId, request.principalId(), request.purposes(), request.allowedRegions(),
                    request.externalProcessingAllowed(), request.biometricProcessingAllowed(), observedAt,
                    request.expiresAt(), null, 1L);
            insertConsent(connection, record);
            completeReceipt(connection, request.tenantId(), request.principalId(), GRANT_OPERATION,
                    request.requestId(), observedAt, record);
            try {
                connection.commit();
                committed = true;
            } catch (SQLException commitFailure) {
                throw new ConsentMutationOutcomeUnknownException(commitFailure);
            }
            audit.info("MEDIA_CONSENT_GRANTED tenantId={} principalId={} consentId={} requestId={} receiptRef={} correlationId={}",
                    record.tenantId(), record.principalId(), record.consentId(), request.requestId(),
                    receiptRef, request.correlationId());
            return new ConsentMutationResult(record, request.requestId(), fingerprint, receiptRef,
                    request.authorityRef(), observedAt, false);
        } catch (ConsentMutationOutcomeUnknownException unknown) {
            throw new OutcomeUnknownException(unknown.getCause());
        } catch (SQLException failure) {
            if (committed) throw new OutcomeUnknownException(failure);
            throw databaseFailure("grant Media consent", failure);
        }
    }

    @Override
    public Optional<ConsentMutationResult> revoke(RevokeRequest request) {
        ensureOpen();
        java.util.Objects.requireNonNull(request, "request");
        String receiptRef = UUID.randomUUID().toString();
        String fingerprint = request.payloadFingerprint();
        boolean committed = false;
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            if (!insertPendingReceipt(connection, request.tenantId(), request.principalId(), REVOKE_OPERATION,
                    request.requestId(), fingerprint, receiptRef, request.authorityRef(), request.consentId())) {
                connection.rollback();
                return Optional.of(replayedReceipt(request.tenantId(), request.principalId(), REVOKE_OPERATION,
                        request.requestId(), fingerprint));
            }

            ConsentRecord current = readLockedConsent(connection, request.tenantId(), request.principalId(),
                    request.consentId()).orElse(null);
            if (current == null) {
                connection.rollback();
                return Optional.empty();
            }
            if (current.version() != request.expectedVersion()) {
                connection.rollback();
                throw new VersionConflictException(request.expectedVersion(), current.version());
            }
            if (!current.equals(request.expectedRecord())) {
                connection.rollback();
                throw new AuthorityMismatchException();
            }
            if (current.revokedAt() != null) {
                connection.rollback();
                throw new AlreadyRevokedException();
            }

            Instant observedAt = databaseNow(connection);
            String update = """
                    UPDATE media_consents
                       SET revoked_at=?, version=version+1
                     WHERE tenant_id=? AND principal_id=? AND consent_id=?
                       AND version=? AND revoked_at IS NULL
                    """;
            try (PreparedStatement statement = connection.prepareStatement(update)) {
                statement.setLong(1, observedAt.toEpochMilli());
                statement.setString(2, request.tenantId());
                statement.setString(3, request.principalId());
                statement.setString(4, request.consentId());
                statement.setLong(5, request.expectedVersion());
                if (statement.executeUpdate() != 1) {
                    ConsentRecord latest = readLockedConsent(connection, request.tenantId(), request.principalId(),
                            request.consentId()).orElse(null);
                    connection.rollback();
                    if (latest == null) return Optional.empty();
                    throw new VersionConflictException(request.expectedVersion(), latest.version());
                }
            }
            ConsentRecord revoked = new ConsentRecord(
                    current.tenantId(), current.consentId(), current.principalId(), current.purposes(),
                    current.allowedRegions(), current.externalProcessingAllowed(), current.biometricProcessingAllowed(),
                    current.grantedAt(), current.expiresAt(), observedAt, current.version() + 1);
            completeReceipt(connection, request.tenantId(), request.principalId(), REVOKE_OPERATION,
                    request.requestId(), observedAt, revoked);
            try {
                connection.commit();
                committed = true;
            } catch (SQLException commitFailure) {
                throw new ConsentMutationOutcomeUnknownException(commitFailure);
            }
            audit.info("MEDIA_CONSENT_REVOKED tenantId={} principalId={} consentId={} requestId={} receiptRef={} correlationId={}",
                    revoked.tenantId(), revoked.principalId(), revoked.consentId(), request.requestId(),
                    receiptRef, request.correlationId());
            return Optional.of(new ConsentMutationResult(revoked, request.requestId(), fingerprint, receiptRef,
                    request.authorityRef(), observedAt, false));
        } catch (ConsentMutationOutcomeUnknownException unknown) {
            throw new OutcomeUnknownException(unknown.getCause());
        } catch (SQLException failure) {
            if (committed) throw new OutcomeUnknownException(failure);
            throw databaseFailure("revoke Media consent", failure);
        }
    }

    @Override
    public ConsentObservation<Optional<ConsentRecord>> inspect(String tenantId, String principalId, String consentId) {
        ensureOpen();
        tenantId = required(tenantId, "tenantId");
        principalId = required(principalId, "principalId");
        consentId = required(consentId, "consentId");
        try (Connection connection = snapshotConnection()) {
            SnapshotMetadata metadata = snapshotMetadata(connection);
            String sql = "SELECT " + RECORD_COLUMNS + " FROM media_consents "
                    + "WHERE tenant_id=? AND principal_id=? AND consent_id=?";
            Optional<ConsentRecord> value;
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.setString(3, consentId);
                try (ResultSet result = statement.executeQuery()) {
                    value = result.next() ? Optional.of(readConsent(result)) : Optional.empty();
                }
            }
            connection.commit();
            return new ConsentObservation<>(value, metadata.readVersion(), metadata.observedAt());
        } catch (SQLException failure) {
            throw databaseFailure("inspect Media consent", failure);
        }
    }

    @Override
    public ConsentObservation<List<ConsentRecord>> listObserved(String tenantId, String principalId, int limit) {
        ensureOpen();
        tenantId = required(tenantId, "tenantId");
        principalId = required(principalId, "principalId");
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("limit must be between 1 and 1000");
        try (Connection connection = snapshotConnection()) {
            SnapshotMetadata metadata = snapshotMetadata(connection);
            String sql = """
                    SELECT tenant_id,consent_id,principal_id,purposes_csv,allowed_regions_csv,
                           external_processing_allowed,biometric_processing_allowed,granted_at,
                           expires_at,revoked_at,version
                      FROM media_consents
                     WHERE tenant_id=? AND principal_id=?
                     ORDER BY granted_at DESC, consent_id
                     LIMIT ?
                    """;
            List<ConsentRecord> values = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.setInt(3, limit);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) values.add(readConsent(result));
                }
            }
            connection.commit();
            return new ConsentObservation<>(List.copyOf(values), metadata.readVersion(), metadata.observedAt());
        } catch (SQLException failure) {
            throw databaseFailure("list Media consents", failure);
        }
    }

    /** Compatibility projection for existing owner clients. */
    @Override
    public Optional<ConsentRecord> find(String tenantId, String principalId, String consentId) {
        return inspect(tenantId, principalId, consentId).value();
    }

    /** Compatibility projection for existing owner clients. */
    @Override
    public List<ConsentRecord> list(String tenantId, String principalId, int limit) {
        return listObserved(tenantId, principalId, limit).value();
    }

    @Override
    public boolean ready() {
        if (closed.get() || !state.ready()) return false;
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT tenant_id FROM media_consents WHERE 1=0");
             ResultSet result = statement.executeQuery()) {
            if (!result.next()) {
                try (PreparedStatement receipts = connection.prepareStatement(
                        "SELECT tenant_id FROM media_consent_mutation_receipts WHERE 1=0");
                     ResultSet receiptResult = receipts.executeQuery()) {
                    return !receiptResult.next();
                }
            }
            return false;
        } catch (Exception failure) {
            return false;
        }
    }

    @Override public boolean productionEligible() { return !closed.get() && state.productionEligible(); }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) state.release();
    }

    private boolean insertPendingReceipt(
            Connection connection,
            String tenantId,
            String principalId,
            String operationRef,
            String requestId,
            String fingerprint,
            String receiptRef,
            String authorityRef,
            String consentId) throws SQLException {
        String sql = """
                INSERT INTO media_consent_mutation_receipts
                    (tenant_id,principal_id,operation_ref,request_id,request_fingerprint,receipt_id,
                     authority_ref,consent_id,status)
                VALUES (?,?,?,?,?,?,?,?, 'PENDING')
                ON CONFLICT (tenant_id,principal_id,operation_ref,request_id) DO NOTHING
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, principalId);
            statement.setString(3, operationRef);
            statement.setString(4, requestId);
            statement.setString(5, fingerprint);
            statement.setString(6, receiptRef);
            statement.setString(7, authorityRef);
            statement.setString(8, consentId);
            return statement.executeUpdate() == 1;
        }
    }

    private ConsentMutationResult replayedReceipt(
            String tenantId, String principalId, String operationRef, String requestId, String fingerprint) {
        try (Connection connection = state.connection()) {
            String sql = """
                    SELECT request_fingerprint,receipt_id,authority_ref,consent_id,status,observed_at,
                           result_purposes_csv,result_allowed_regions_csv,result_external_processing_allowed,
                           result_biometric_processing_allowed,result_granted_at,result_expires_at,
                           result_revoked_at,result_version
                      FROM media_consent_mutation_receipts
                     WHERE tenant_id=? AND principal_id=? AND operation_ref=? AND request_id=?
                    """;
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.setString(3, operationRef);
                statement.setString(4, requestId);
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next()) throw new OwnerUnavailableException();
                    if (!fingerprint.equals(result.getString("request_fingerprint"))) {
                        throw new IdempotencyConflictException();
                    }
                    if (!"COMMITTED".equals(result.getString("status"))) {
                        throw new OwnerUnavailableException();
                    }
                    ConsentRecord record = readReceiptRecord(tenantId, principalId, result);
                    return new ConsentMutationResult(record, requestId, fingerprint,
                            result.getString("receipt_id"), result.getString("authority_ref"),
                            Instant.ofEpochMilli(result.getLong("observed_at")), true);
                }
            }
        } catch (SQLException failure) {
            throw databaseFailure("reconcile Media consent receipt", failure);
        }
    }

    private void insertConsent(Connection connection, ConsentRecord record) throws SQLException {
        String sql = """
                INSERT INTO media_consents
                    (tenant_id,consent_id,principal_id,purposes_csv,allowed_regions_csv,
                     external_processing_allowed,biometric_processing_allowed,granted_at,
                     expires_at,revoked_at,version)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bindRecord(statement, record);
            statement.executeUpdate();
        }
    }

    private void completeReceipt(
            Connection connection,
            String tenantId,
            String principalId,
            String operationRef,
            String requestId,
            Instant observedAt,
            ConsentRecord record) throws SQLException {
        String sql = """
                UPDATE media_consent_mutation_receipts
                   SET status='COMMITTED',observed_at=?,result_purposes_csv=?,result_allowed_regions_csv=?,
                       result_external_processing_allowed=?,result_biometric_processing_allowed=?,
                       result_granted_at=?,result_expires_at=?,result_revoked_at=?,result_version=?
                 WHERE tenant_id=? AND principal_id=? AND operation_ref=? AND request_id=? AND status='PENDING'
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, observedAt.toEpochMilli());
            statement.setString(2, encodeStringSet(record.purposes()));
            statement.setString(3, encodeStringSet(record.allowedRegions()));
            statement.setBoolean(4, record.externalProcessingAllowed());
            statement.setBoolean(5, record.biometricProcessingAllowed());
            statement.setLong(6, record.grantedAt().toEpochMilli());
            nullableLong(statement, 7, record.expiresAt());
            nullableLong(statement, 8, record.revokedAt());
            statement.setLong(9, record.version());
            statement.setString(10, tenantId);
            statement.setString(11, principalId);
            statement.setString(12, operationRef);
            statement.setString(13, requestId);
            if (statement.executeUpdate() != 1) throw new SQLException("Consent receipt was not pending");
        }
    }

    private Optional<ConsentRecord> readLockedConsent(
            Connection connection, String tenantId, String principalId, String consentId) throws SQLException {
        String sql = "SELECT " + RECORD_COLUMNS + " FROM media_consents "
                + "WHERE tenant_id=? AND principal_id=? AND consent_id=? FOR UPDATE";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, principalId);
            statement.setString(3, consentId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(readConsent(result)) : Optional.empty();
            }
        }
    }

    private static ConsentRecord readConsent(ResultSet result) throws SQLException {
        Long expiresAt = nullableLong(result, "expires_at");
        Long revokedAt = nullableLong(result, "revoked_at");
        return new ConsentRecord(
                result.getString("tenant_id"), result.getString("consent_id"), result.getString("principal_id"),
            decodeStringSet(result.getString("purposes_csv")), decodeStringSet(result.getString("allowed_regions_csv")),
                result.getBoolean("external_processing_allowed"), result.getBoolean("biometric_processing_allowed"),
                Instant.ofEpochMilli(result.getLong("granted_at")),
                expiresAt == null ? null : Instant.ofEpochMilli(expiresAt),
                revokedAt == null ? null : Instant.ofEpochMilli(revokedAt), result.getLong("version"));
    }

    private static ConsentRecord readReceiptRecord(String tenantId, String principalId, ResultSet result)
            throws SQLException {
        Long expiresAt = nullableLong(result, "result_expires_at");
        Long revokedAt = nullableLong(result, "result_revoked_at");
        return new ConsentRecord(
                tenantId, result.getString("consent_id"), principalId,
                decodeStringSet(result.getString("result_purposes_csv")),
                decodeStringSet(result.getString("result_allowed_regions_csv")),
                result.getBoolean("result_external_processing_allowed"),
                result.getBoolean("result_biometric_processing_allowed"),
                Instant.ofEpochMilli(result.getLong("result_granted_at")),
                expiresAt == null ? null : Instant.ofEpochMilli(expiresAt),
                revokedAt == null ? null : Instant.ofEpochMilli(revokedAt),
                result.getLong("result_version"));
    }

    private static void bindRecord(PreparedStatement statement, ConsentRecord record) throws SQLException {
        statement.setString(1, record.tenantId());
        statement.setString(2, record.consentId());
        statement.setString(3, record.principalId());
        statement.setString(4, encodeStringSet(record.purposes()));
        statement.setString(5, encodeStringSet(record.allowedRegions()));
        statement.setBoolean(6, record.externalProcessingAllowed());
        statement.setBoolean(7, record.biometricProcessingAllowed());
        statement.setLong(8, record.grantedAt().toEpochMilli());
        nullableLong(statement, 9, record.expiresAt());
        nullableLong(statement, 10, record.revokedAt());
        statement.setLong(11, record.version());
    }

    private SnapshotMetadata snapshotMetadata(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT txid_current_snapshot()::text AS snapshot_ref, "
                        + "floor(extract(epoch FROM statement_timestamp()) * 1000)::bigint AS observed_at");
             ResultSet result = statement.executeQuery()) {
            if (!result.next()) throw new SQLException("PostgreSQL did not return consent snapshot metadata");
            String version = "postgresql-media-consent-snapshot-v1:" + result.getString("snapshot_ref");
            return new SnapshotMetadata(version, Instant.ofEpochMilli(result.getLong("observed_at")));
        }
    }

    private Connection snapshotConnection() throws SQLException {
        Connection connection = state.connection();
        connection.setReadOnly(true);
        connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        connection.setAutoCommit(false);
        return connection;
    }

    private static Instant databaseNow(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT floor(extract(epoch FROM statement_timestamp()) * 1000)::bigint");
             ResultSet result = statement.executeQuery()) {
            if (!result.next()) throw new SQLException("PostgreSQL did not return the consent statement time");
            return Instant.ofEpochMilli(result.getLong(1));
        }
    }

    private void ensureOpen() {
        if (closed.get()) throw new OwnerUnavailableException();
        if (!state.configured()) throw new OwnerUnavailableException();
    }

    static Set<String> decodeStringSet(String value) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        if (value == null || value.isBlank()) return Set.of();
        if (value.startsWith(SET_V2_PREFIX)) {
            int[] cursor = { SET_V2_PREFIX.length() };
            int count = readLength(value, cursor, 128);
            for (int index = 0; index < count; index++) {
                int length = readLength(value, cursor, 510);
                if (length < 1 || cursor[0] + length > value.length()) {
                    throw new IllegalStateException("Stored consent scope encoding is invalid");
                }
                String item = value.substring(cursor[0], cursor[0] + length);
                cursor[0] += length;
                if (!result.add(item)) throw new IllegalStateException("Stored consent scope contains duplicates");
            }
            if (cursor[0] != value.length()) throw new IllegalStateException("Stored consent scope encoding has trailing data");
            return Set.copyOf(result);
        }
        // Rows written before the unambiguous v2 encoding used comma-separated values.
        for (String item : value.split(",")) {
            String normalized = item.trim().toLowerCase(java.util.Locale.ROOT);
            if (!normalized.isBlank()) result.add(normalized);
        }
        return Set.copyOf(result);
    }

    static boolean consentScopeContains(String stored, String requested) {
        if (requested == null || requested.isBlank()) return false;
        String normalized = requested.trim().toLowerCase(java.util.Locale.ROOT);
        Set<String> values = decodeStringSet(stored);
        return values.contains("*") || values.contains(normalized);
    }

    static String encodeStringSet(Set<String> values) {
        List<String> sorted = values.stream().sorted().toList();
        StringBuilder encoded = new StringBuilder(SET_V2_PREFIX).append(sorted.size()).append(':');
        for (String value : sorted) encoded.append(value.length()).append(':').append(value);
        return encoded.toString();
    }

    private static int readLength(String encoded, int[] cursor, int maximum) {
        int separator = encoded.indexOf(':', cursor[0]);
        if (separator < 0 || separator == cursor[0]) {
            throw new IllegalStateException("Stored consent scope length is missing");
        }
        final int length;
        try {
            length = Integer.parseInt(encoded.substring(cursor[0], separator));
        } catch (NumberFormatException invalid) {
            throw new IllegalStateException("Stored consent scope length is invalid", invalid);
        }
        if (length < 0 || length > maximum) throw new IllegalStateException("Stored consent scope length is out of range");
        cursor[0] = separator + 1;
        return length;
    }

    private static void nullableLong(PreparedStatement statement, int index, Instant value) throws SQLException {
        if (value == null) statement.setNull(index, Types.BIGINT);
        else statement.setLong(index, value.toEpochMilli());
    }

    private static Long nullableLong(ResultSet result, String column) throws SQLException {
        long value = result.getLong(column);
        return result.wasNull() ? null : value;
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        return value.trim();
    }

    private static RuntimeException databaseFailure(String operation, SQLException failure) {
        return new OwnerUnavailableException(failure);
    }

    private static final class ConsentMutationOutcomeUnknownException extends RuntimeException {
        private ConsentMutationOutcomeUnknownException(Throwable cause) { super(cause); }
    }

    private record SnapshotMetadata(String readVersion, Instant observedAt) { }
}
