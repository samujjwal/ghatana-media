package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.HumanConsentDisposition;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.SourceKind;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.OperationPurposePair;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseProvenance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * PostgreSQL administration over the canonical Media source-rights records.
 *
 * <p>Registration writes exactly one immutable opaque source-version ID and separate content digest
 * from authenticated producer identity; revocation advances the revocation epoch and revokes every live processing decision
 * for that source so previously issued evidence fails closed. Registration, version, epoch and
 * timestamps are authority-owned; no caller flag can mark a source "rights verified".
 *
 * @doc.type class
 * @doc.purpose Persist authenticated Media source provenance, rights scope, and revocation
 * @doc.layer provider
 * @doc.pattern RepositoryAdapter, PrivacyControl
 */
public final class PostgresqlMediaSourceRightsAdministration implements MediaSourceRightsAdministration {
    private static final Logger audit = LoggerFactory.getLogger("media.auditTrail");
    private static final String ADMINISTRATION_ID = "postgresql-media-source-rights";

    private final MediaAwsPostgresqlRuntimeState state;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public PostgresqlMediaSourceRightsAdministration() {
        this(MediaAwsPostgresqlRuntimeState.acquire());
    }

    PostgresqlMediaSourceRightsAdministration(MediaAwsPostgresqlRuntimeState state) {
        this.state = state;
    }

    @Override public String administrationId() { return ADMINISTRATION_ID; }

    @Override
    public SourceRecord register(
            RegisterRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        ensureOpen();
        java.util.Objects.requireNonNull(request, "request");
        java.util.Objects.requireNonNull(authenticated, "authenticated");
        if (!authenticated.tenantId().equals(request.tenantId())
                || !authenticated.principalId().equals(request.principalId())) {
            throw new SecurityException(
                    "Media source record must be registered by the authenticated principal");
        }
        if (!authenticated.principalId().equals(request.sourceOwnerId())) {
            throw new SecurityException(
                    "Media source record must be registered by the actual source holder");
        }
        if (request.sourceKind() == SourceKind.LICENSED_NONHUMAN || !request.licenseAttestationId().isBlank()) {
            throw new SecurityException("licensed source rights must be provisioned by the license registrar workload");
        }
        Instant registeredAt = Instant.now();
        SourceRecord record = new SourceRecord(
                request.tenantId(), request.artifactId(), request.sourceVersion(), request.sourceSha256(),
                authenticated.principalId(), request.sourceOwnerId(), request.sourceKind(),
                request.humanConsentDisposition(), request.consentDecisionId(),
                request.allowedOperations(), request.allowedPurposes(), request.allowedOperationPurposePairs(),
                request.allowedRegions(),
                request.allowedProviderRetentions(), request.sourceClockEvidenceRef(),
                request.provenanceRef(), authenticated.principalId(), registeredAt,
                request.expiresAt(), 0L, null, request.sourceWorkspaceId(), "");
        String sql = """
                INSERT INTO media_source_records
                    (tenant_id,artifact_id,source_version,source_sha256,principal_id,source_owner_id,source_workspace_id,
                     source_kind,human_consent_disposition,consent_decision_id,allowed_operations_csv,
                     allowed_purposes_csv,allowed_operation_purpose_pairs_csv,allowed_regions_csv,
                     allowed_provider_retentions_csv,
                     source_clock_evidence_ref,provenance_ref,registered_by,registered_at,expires_at,
                     revocation_epoch,revoked_at,license_attestation_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,NULL,?)
                """;
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, record);
            statement.executeUpdate();
        } catch (SQLException failure) {
            throw databaseFailure("register Media source record", failure);
        }
        audit.info(
                "MEDIA_SOURCE_REGISTERED tenantId={} artifactId={} sourceVersion={} sourceOwnerId={} kind={} correlationId={}",
                record.tenantId(), record.artifactId(), record.sourceVersion(), record.sourceOwnerId(),
                record.sourceKind(), request.correlationId());
        return record;
    }

    @Override
    public SourceRecord registerLicensed(
            RegisterRequest request,
            String licenseAttestationId,
            VerifiedLicenseProvenance provenance,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal registrar) {
        ensureOpen();
        java.util.Objects.requireNonNull(request, "request");
        java.util.Objects.requireNonNull(provenance, "provenance");
        java.util.Objects.requireNonNull(registrar, "registrar");
        if (!registrar.idpVerified() || !registrar.tenantId().equals(request.tenantId())) {
            throw new SecurityException("licensed source rights require the verified license registrar workload");
        }

        Set<OperationPurposePair> exactPairs = MediaSourceRightsAdministration.licensedSourceUsePairs(
                provenance.allowedProcessingPurposes());
        Set<String> expectedPurposes = exactPairs.stream().map(OperationPurposePair::purpose)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        Set<String> expectedOperations = exactPairs.stream().map(OperationPurposePair::operation)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        if (exactPairs.isEmpty()
                || request.sourceKind() != SourceKind.LICENSED_NONHUMAN
                || request.humanConsentDisposition() != HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT
                || !request.consentDecisionId().isBlank()
                || licenseAttestationId == null || !licenseAttestationId.matches("att-license-[a-f0-9]{64}")
                || !licenseAttestationId.equals(request.licenseAttestationId())
                || !request.principalId().equals(provenance.artifactOwnerPrincipalId())
                || !request.sourceOwnerId().equals(provenance.sourceOwner())
                || request.sourceOwnerId().equals(request.principalId())
                || !request.sourceWorkspaceId().equals(provenance.workspaceId())
                || !request.sourceSha256().equals(provenance.preparedArtifactSha256())
                || !request.allowedPurposes().equals(expectedPurposes)
                || !request.allowedOperations().equals(expectedOperations)
                || !request.allowedOperationPurposePairs().equals(exactPairs)
                || !request.allowedRegions().equals(Set.of("local"))
                || !request.allowedProviderRetentions().equals(MediaSourceRightsAdministration.licensedRetentions(exactPairs))
                || !request.provenanceRef().equals("verified-license:" + licenseAttestationId)) {
            throw new SecurityException("licensed source binding does not match its exact catalog provenance");
        }

        Instant registeredAt = Instant.now();
        // Source-rights expires_at is stored as BIGINT epoch milliseconds (V024), so bind and
        // compare the candidate at that exact PostgreSQL representation precision.
        Instant storedExpiresAt = Instant.ofEpochMilli(request.expiresAt().toEpochMilli());
        if (!storedExpiresAt.isAfter(registeredAt)) {
            throw new SecurityException("licensed source registration expires before it can be durably admitted");
        }
        SourceRecord candidate = new SourceRecord(request.tenantId(), request.artifactId(), request.sourceVersion(),
                request.sourceSha256(), request.principalId(), provenance.sourceOwner(), SourceKind.LICENSED_NONHUMAN,
                HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "", request.allowedOperations(),
                request.allowedPurposes(), request.allowedOperationPurposePairs(), request.allowedRegions(),
                request.allowedProviderRetentions(), request.sourceClockEvidenceRef(), request.provenanceRef(),
                registrar.principalId(), registeredAt, storedExpiresAt, 0L, null,
                request.sourceWorkspaceId(), licenseAttestationId);
        return persistLicensed(request, candidate);
    }

    @Override
    public SourceRecord registerDerivedLicensed(RegisterRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal registrar) {
        ensureOpen();
        java.util.Objects.requireNonNull(request, "request");
        java.util.Objects.requireNonNull(registrar, "registrar");
        String id = request.licenseAttestationId();
        String owner = MediaSourceRightsAdministration.derivedSourceOwner(id);
        if (!registrar.idpVerified() || !registrar.tenantId().equals(request.tenantId())
                || request.sourceKind() != SourceKind.LICENSED_NONHUMAN
                || request.humanConsentDisposition() != HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT
                || !request.consentDecisionId().isBlank() || !request.sourceOwnerId().equals(owner)
                || !request.provenanceRef().equals("derived-license:" + id)
                || !request.allowedRegions().equals(Set.of("local"))) {
            throw new SecurityException("derived source requires its exact verified registrar and binding");
        }
        Instant now = Instant.now();
        final Set<OperationPurposePair> pairs;
        final Instant expiry = Instant.ofEpochMilli(request.expiresAt().toEpochMilli());
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            if (PostgresqlMediaRightsAttestationStore.lock(connection, request.tenantId(), id) == null) {
                throw new SecurityException("derived license is unavailable");
            }
            var record = PostgresqlMediaRightsAttestationStore.find(connection, request.tenantId(), id)
                    .orElseThrow(() -> new SecurityException("derived license is unavailable"));
            var attestation = record.attestation();
            var provenance = attestation.derivedLicenseProvenance();
            if (attestation.origin() != com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationOrigin.DERIVED_LICENSE
                    || provenance == null || !attestation.attestingPrincipalId().equals(registrar.principalId())
                    || !attestation.artifactId().equals(request.artifactId())
                    || !attestation.artifactVersion().equals(request.sourceVersion())
                    || !attestation.contentSha256().equals(request.sourceSha256())
                    || !expiry.isAfter(now) || expiry.isAfter(attestation.expiresAt())
                    || !PostgresqlMediaSourceAuthorizationAuthority.derivedArtifactBinding(connection, request.tenantId(),
                        request.principalId(), request.artifactId(), request.sourceVersion(), request.sourceSha256(),
                        request.sourceWorkspaceId(), now, true)) {
                throw new SecurityException("derived source does not match the current owned artifact");
            }
            pairs = MediaSourceRightsAdministration.licensedSourceUsePairs(provenance.allowedProcessingPurposes());
            Set<String> purposes = pairs.stream().map(OperationPurposePair::purpose)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            Set<String> operations = pairs.stream().map(OperationPurposePair::operation)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            if (pairs.isEmpty() || !request.allowedOperationPurposePairs().equals(pairs)
                    || !request.allowedPurposes().equals(purposes) || !request.allowedOperations().equals(operations)
                    || !request.allowedProviderRetentions().equals(MediaSourceRightsAdministration.licensedRetentions(pairs))
                    || purposes.stream().anyMatch(p -> !PostgresqlMediaSourceAuthorizationAuthority
                            .derivedLicenseCurrent(connection, record, p, now, true))) {
                throw new SecurityException("derived source purposes or parent lineage are not current");
            }
            connection.commit();
        } catch (SQLException failure) {
            throw databaseFailure("validate derived Media source record", failure);
        }
        SourceRecord candidate = new SourceRecord(request.tenantId(), request.artifactId(), request.sourceVersion(),
                request.sourceSha256(), request.principalId(), owner, SourceKind.LICENSED_NONHUMAN,
                HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "", request.allowedOperations(),
                request.allowedPurposes(), request.allowedOperationPurposePairs(), request.allowedRegions(),
                request.allowedProviderRetentions(), request.sourceClockEvidenceRef(), request.provenanceRef(),
                registrar.principalId(), now, expiry, 0L, null, request.sourceWorkspaceId(), id);
        // Authorization revalidates the locked lineage and artifact again at each use.
        return persistLicensed(request, candidate);
    }

    private SourceRecord persistLicensed(RegisterRequest request, SourceRecord candidate) {
        String sql = """
                INSERT INTO media_source_records
                    (tenant_id,artifact_id,source_version,source_sha256,principal_id,source_owner_id,source_workspace_id,
                     source_kind,human_consent_disposition,consent_decision_id,allowed_operations_csv,
                     allowed_purposes_csv,allowed_operation_purpose_pairs_csv,allowed_regions_csv,
                     allowed_provider_retentions_csv,source_clock_evidence_ref,provenance_ref,registered_by,
                     registered_at,expires_at,revocation_epoch,revoked_at,license_attestation_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,NULL,?)
                """;
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, candidate);
            statement.executeUpdate();
        } catch (SQLException failure) {
            if (!"23505".equals(failure.getSQLState())) {
                throw databaseFailure("register licensed Media source record", failure);
            }
            SourceRecord existing = record(request.tenantId(), request.artifactId(), request.sourceVersion())
                    .orElseThrow(() -> databaseFailure("read back licensed Media source record", failure));
            if (!sameLicensedBinding(existing, candidate)) {
                throw new IllegalStateException("licensed source version is already bound to different rights", failure);
            }
            return existing;
        }
        SourceRecord stored = record(request.tenantId(), request.artifactId(), request.sourceVersion())
                .orElseThrow(() -> new IllegalStateException(
                        "licensed source record insert was not durably readable"));
        if (!sameLicensedBinding(stored, candidate)) {
            throw new IllegalStateException("licensed source record readback did not match the exact candidate");
        }
        return stored;
    }

    private static boolean sameLicensedBinding(SourceRecord existing, SourceRecord expected) {
        return existing.sourceKind() == SourceKind.LICENSED_NONHUMAN
                && existing.tenantId().equals(expected.tenantId())
                && existing.artifactId().equals(expected.artifactId())
                && existing.sourceVersion().equals(expected.sourceVersion())
                && existing.sourceSha256().equals(expected.sourceSha256())
                && existing.principalId().equals(expected.principalId())
                && existing.sourceOwnerId().equals(expected.sourceOwnerId())
                && existing.sourceWorkspaceId().equals(expected.sourceWorkspaceId())
                && existing.humanConsentDisposition() == expected.humanConsentDisposition()
                && existing.consentDecisionId().equals(expected.consentDecisionId())
                && existing.registeredBy().equals(expected.registeredBy())
                && existing.licenseAttestationId().equals(expected.licenseAttestationId())
                && existing.allowedOperations().equals(expected.allowedOperations())
                && existing.allowedPurposes().equals(expected.allowedPurposes())
                && existing.allowedOperationPurposePairs().equals(expected.allowedOperationPurposePairs())
                && existing.allowedRegions().equals(expected.allowedRegions())
                && existing.allowedProviderRetentions().equals(expected.allowedProviderRetentions())
                && existing.sourceClockEvidenceRef().equals(expected.sourceClockEvidenceRef())
                && existing.provenanceRef().equals(expected.provenanceRef())
                && existing.expiresAt().equals(expected.expiresAt())
                && existing.revocationEpoch() == expected.revocationEpoch()
                && java.util.Objects.equals(existing.revokedAt(), expected.revokedAt());
    }

    @Override
    public Optional<SourceRecord> record(String tenantId, String artifactId, String sourceVersion) {
        ensureOpen();
        String sql = """
                SELECT source_sha256,principal_id,source_owner_id,source_workspace_id,source_kind,human_consent_disposition,
                       consent_decision_id,allowed_operations_csv,allowed_purposes_csv,
                       allowed_operation_purpose_pairs_csv,allowed_regions_csv,
                       allowed_provider_retentions_csv,source_clock_evidence_ref,provenance_ref,
                       registered_by,registered_at,expires_at,revocation_epoch,revoked_at,license_attestation_id
                  FROM media_source_records
                 WHERE tenant_id=? AND artifact_id=? AND source_version=?
                """;
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, artifactId);
            statement.setString(3, sourceVersion);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) return Optional.empty();
                return Optional.of(readRecord(row, tenantId, artifactId, sourceVersion));
            }
        } catch (SQLException failure) {
            throw databaseFailure("read Media source record", failure);
        }
    }

    @Override
    public java.util.List<SourceRecord> currentRecords(String tenantId, String artifactId) {
        ensureOpen();
        String sql = """
                SELECT source_version,source_sha256,principal_id,source_owner_id,source_kind,
                       source_workspace_id,human_consent_disposition,consent_decision_id,allowed_operations_csv,
                       allowed_purposes_csv,allowed_operation_purpose_pairs_csv,allowed_regions_csv,
                       allowed_provider_retentions_csv,
                       source_clock_evidence_ref,provenance_ref,registered_by,registered_at,
                       expires_at,revocation_epoch,revoked_at,license_attestation_id
                  FROM media_source_records
                 WHERE tenant_id=? AND artifact_id=?
                 ORDER BY registered_at DESC
                """;
        java.util.List<SourceRecord> records = new java.util.ArrayList<>();
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, artifactId);
            try (ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    records.add(readRecord(
                            row, tenantId, artifactId, row.getString("source_version")));
                }
            }
        } catch (SQLException failure) {
            throw databaseFailure("list Media source records", failure);
        }
        return java.util.List.copyOf(records);
    }

    @Override
    public Optional<SourceRecord> revoke(
            String tenantId,
            String artifactId,
            String sourceVersion,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String correlationId) {
        ensureOpen();
        java.util.Objects.requireNonNull(authenticated, "authenticated");
        if (!authenticated.tenantId().equals(tenantId)) {
            throw new SecurityException(
                    "Media source record is not owned by the authenticated tenant");
        }
        long now = Instant.now().toEpochMilli();
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                SourceRecord current;
                try (PreparedStatement select = connection.prepareStatement("""
                        SELECT source_sha256,principal_id,source_owner_id,source_workspace_id,source_kind,
                               human_consent_disposition,consent_decision_id,allowed_operations_csv,
                               allowed_purposes_csv,allowed_operation_purpose_pairs_csv,allowed_regions_csv,
                               allowed_provider_retentions_csv,
                               source_clock_evidence_ref,provenance_ref,registered_by,registered_at,
                               expires_at,revocation_epoch,revoked_at,license_attestation_id
                          FROM media_source_records
                         WHERE tenant_id=? AND artifact_id=? AND source_version=? FOR UPDATE
                        """)) {
                    select.setString(1, tenantId);
                    select.setString(2, artifactId);
                    select.setString(3, sourceVersion);
                    try (ResultSet row = select.executeQuery()) {
                        if (!row.next()) {
                            connection.rollback();
                            return Optional.empty();
                        }
                        current = readRecord(row, tenantId, artifactId, sourceVersion);
                    }
                }
                if (!current.principalId().equals(authenticated.principalId())) {
                    connection.rollback();
                    throw new SecurityException("Media source record is not owned by the authenticated principal");
                }
                if (current.revoked()) {
                    connection.commit();
                    return Optional.of(current);
                }
                try (PreparedStatement update = connection.prepareStatement("""
                        UPDATE media_source_records
                           SET revoked_at=?, revocation_epoch=revocation_epoch+1
                         WHERE tenant_id=? AND artifact_id=? AND source_version=? AND revoked_at IS NULL
                        """)) {
                    update.setLong(1, now);
                    update.setString(2, tenantId);
                    update.setString(3, artifactId);
                    update.setString(4, sourceVersion);
                    update.executeUpdate();
                }
                try (PreparedStatement revokeDecisions = connection.prepareStatement("""
                        UPDATE media_source_rights_decisions SET revoked_at=?
                         WHERE tenant_id=? AND artifact_id=? AND source_version=? AND revoked_at IS NULL
                        """)) {
                    revokeDecisions.setLong(1, now);
                    revokeDecisions.setString(2, tenantId);
                    revokeDecisions.setString(3, artifactId);
                    revokeDecisions.setString(4, sourceVersion);
                    revokeDecisions.executeUpdate();
                }
                connection.commit();
                SourceRecord revoked = new SourceRecord(
                        current.tenantId(), current.artifactId(), current.sourceVersion(),
                        current.sourceSha256(), current.principalId(), current.sourceOwnerId(),
                        current.sourceKind(), current.humanConsentDisposition(), current.consentDecisionId(),
                        current.allowedOperations(), current.allowedPurposes(),
                        current.allowedOperationPurposePairs(), current.allowedRegions(),
                        current.allowedProviderRetentions(), current.sourceClockEvidenceRef(),
                        current.provenanceRef(), current.registeredBy(), current.registeredAt(),
                        current.expiresAt(), current.revocationEpoch() + 1, Instant.ofEpochMilli(now),
                        current.sourceWorkspaceId(), current.licenseAttestationId());
                audit.info(
                        "MEDIA_SOURCE_REVOKED tenantId={} artifactId={} sourceVersion={} epoch={} correlationId={}",
                        tenantId, artifactId, sourceVersion, revoked.revocationEpoch(), correlationId);
                return Optional.of(revoked);
            } catch (RuntimeException | SQLException failure) {
                rollback(connection, failure);
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw databaseFailure("revoke Media source record", (SQLException) failure);
            }
        } catch (SQLException failure) {
            throw databaseFailure("open Media source revocation transaction", failure);
        }
    }

    @Override
    public boolean ready() {
        if (closed.get() || !state.ready()) return false;
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT tenant_id FROM media_source_records WHERE 1=0");
             var result = statement.executeQuery()) {
            return true;
        } catch (Exception failure) {
            return false;
        }
    }

    @Override
    public boolean productionEligible() {
        return !closed.get() && state.productionEligible();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        state.release();
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("Media source-rights administration is closed");
        if (!state.configured()) {
            throw new IllegalStateException("Media source-rights administration is not configured");
        }
    }

    private static void bind(PreparedStatement statement, SourceRecord record) throws SQLException {
        statement.setString(1, record.tenantId());
        statement.setString(2, record.artifactId());
        statement.setString(3, record.sourceVersion());
        statement.setString(4, record.sourceSha256());
        statement.setString(5, record.principalId());
        statement.setString(6, record.sourceOwnerId());
        statement.setString(7, record.sourceWorkspaceId());
        statement.setString(8, record.sourceKind().name());
        statement.setString(9, record.humanConsentDisposition().name());
        statement.setString(10, record.consentDecisionId());
        statement.setString(11, csv(record.allowedOperations()));
        statement.setString(12, csv(record.allowedPurposes()));
        statement.setString(13, pairCsv(record.allowedOperationPurposePairs()));
        statement.setString(14, csv(record.allowedRegions()));
        statement.setString(15, retentions(record.allowedProviderRetentions()));
        statement.setString(16, record.sourceClockEvidenceRef());
        statement.setString(17, record.provenanceRef());
        statement.setString(18, record.registeredBy());
        statement.setLong(19, record.registeredAt().toEpochMilli());
        statement.setLong(20, record.expiresAt().toEpochMilli());
        statement.setLong(21, record.revocationEpoch());
        statement.setString(22, record.licenseAttestationId());
    }

    static SourceRecord readRecord(ResultSet row, String tenantId, String artifactId, String sourceVersion)
            throws SQLException {
        long revoked = row.getLong("revoked_at");
        Instant revokedAt = row.wasNull() ? null : Instant.ofEpochMilli(revoked);
        Set<String> operations = csvSet(row.getString("allowed_operations_csv"));
        Set<String> purposes = csvSet(row.getString("allowed_purposes_csv"));
        return new SourceRecord(
                tenantId, artifactId, sourceVersion,
                row.getString("source_sha256"),
                row.getString("principal_id"),
                row.getString("source_owner_id"),
                SourceKind.valueOf(row.getString("source_kind")),
                HumanConsentDisposition.valueOf(row.getString("human_consent_disposition")),
                row.getString("consent_decision_id"),
                operations,
                purposes,
                pairSet(row.getString("allowed_operation_purpose_pairs_csv"), operations, purposes),
                csvSet(row.getString("allowed_regions_csv")),
                retentionSet(row.getString("allowed_provider_retentions_csv")),
                row.getString("source_clock_evidence_ref"),
                row.getString("provenance_ref"),
                row.getString("registered_by"),
                Instant.ofEpochMilli(row.getLong("registered_at")),
                Instant.ofEpochMilli(row.getLong("expires_at")),
                row.getLong("revocation_epoch"),
                revokedAt,
                row.getString("source_workspace_id"),
                row.getString("license_attestation_id"));
    }

    private static String csv(Set<String> values) {
        return String.join(",", values);
    }

    private static String pairCsv(Set<OperationPurposePair> pairs) {
        return "PAIR_V1:" + pairs.stream()
                .sorted(java.util.Comparator.comparing(OperationPurposePair::operation)
                        .thenComparing(OperationPurposePair::purpose))
                .map(pair -> pair.operation() + "=" + pair.purpose())
                .collect(java.util.stream.Collectors.joining(","));
    }

    private static Set<OperationPurposePair> pairSet(
            String value, Set<String> operations, Set<String> purposes) {
        if ("LEGACY_CARTESIAN_V1".equals(value)) {
            LinkedHashSet<OperationPurposePair> legacy = new LinkedHashSet<>();
            for (String operation : operations) {
                for (String purpose : purposes) legacy.add(new OperationPurposePair(operation, purpose));
            }
            return Set.copyOf(legacy);
        }
        if (value == null || !value.startsWith("PAIR_V1:") || value.length() == "PAIR_V1:".length()) {
            throw new IllegalStateException("Stored source operation-purpose scope has an unsupported version");
        }
        LinkedHashSet<OperationPurposePair> pairs = new LinkedHashSet<>();
        for (String entry : value.substring("PAIR_V1:".length()).split(",", -1)) {
            int separator = entry.indexOf('=');
            if (separator < 1 || separator != entry.lastIndexOf('=')) {
                throw new IllegalStateException("Stored source operation-purpose scope is malformed");
            }
            pairs.add(new OperationPurposePair(entry.substring(0, separator), entry.substring(separator + 1)));
        }
        return Set.copyOf(pairs);
    }

    private static String retentions(Set<ProviderDataRetention> values) {
        StringBuilder result = new StringBuilder();
        for (ProviderDataRetention value : values) {
            if (result.length() > 0) result.append(',');
            result.append(value.name());
        }
        return result.toString();
    }

    private static Set<String> csvSet(String value) {
        LinkedHashSet<String> values = new LinkedHashSet<>();
        if (value == null || value.isBlank()) return Set.of();
        for (String item : value.split(",")) {
            String normalized = item.trim().toLowerCase(java.util.Locale.ROOT);
            if (!normalized.isBlank()) values.add(normalized);
        }
        return Set.copyOf(values);
    }

    private static Set<ProviderDataRetention> retentionSet(String value) {
        LinkedHashSet<ProviderDataRetention> values = new LinkedHashSet<>();
        if (value == null || value.isBlank()) return Set.of();
        for (String item : value.split(",")) {
            String normalized = item.trim();
            if (!normalized.isBlank()) values.add(ProviderDataRetention.valueOf(normalized));
        }
        return Set.copyOf(values);
    }

    private static void rollback(Connection connection, Exception failure) {
        try { connection.rollback(); }
        catch (SQLException rollbackFailure) { failure.addSuppressed(rollbackFailure); }
    }

    private static IllegalStateException databaseFailure(String operation, SQLException failure) {
        return new IllegalStateException("Media source-rights storage failed to " + operation, failure);
    }
}
