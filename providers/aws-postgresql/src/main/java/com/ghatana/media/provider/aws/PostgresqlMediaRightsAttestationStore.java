package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaRightsConsentContracts.Attestation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationOrigin;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationRecord;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationStore;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ConfirmResult;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Confirmation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RevokeResult;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Revocation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.StatementKind;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseProvenance;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseProvenance;
import com.ghatana.media.runtime.MediaOperationDeadline;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Durable append-only rights/consent attestation store over the canonical Media PostgreSQL schema (V055).
 * Confirmation and revocation are serialised per attestation by a row lock; the schema additionally rejects a
 * second confirmation or revocation (primary key) and a self-confirmation (check over a foreign-key-bound copy of
 * the attester). The store has no UPDATE or DELETE statement.
 */
public final class PostgresqlMediaRightsAttestationStore implements AttestationStore {
    private static final int MAX_DERIVED_LINEAGE_DEPTH = 8;
    private static final int MAX_DERIVED_LINEAGE_NODES = 128;
    private static final ObjectMapper RIGHTS_JSON = JsonMapper.builder()
            .addModules(tools.jackson.databind.cfg.MapperBuilder.findModules()).build();
    private static final String ATTESTATION_COLUMNS = """
            tenant_id,attestation_id,artifact_id,artifact_version,artifact_version_id,content_sha256,attesting_principal_id,
            attested_at,statement_kind,scopes_csv,basis,supporting_document_artifact_ref,
            requested_confirmer_principal_id,expires_at,attestation_origin,license_catalog_entry_id,
            license_catalog_version,license_artifact_owner_principal_id,license_workspace_id,license_source_owner,
            license_publisher,license_id,license_version,license_source_url,license_upstream_asset_sha256,
            license_upstream_file_sha256s,license_upstream_archive_sha256,license_prepared_artifact_sha256,
            license_verification_evidence_ref,license_verification_evidence_sha256,license_required_attribution,
            license_allowed_processing_purposes,license_preparation_manifest_ref,license_preparation_manifest_sha256,
            derived_license_provenance_json""";

    private final MediaAwsPostgresqlRuntimeState state;
    private final AtomicBoolean closed = new AtomicBoolean();

    public PostgresqlMediaRightsAttestationStore() { this(MediaAwsPostgresqlRuntimeState.acquire()); }

    PostgresqlMediaRightsAttestationStore(MediaAwsPostgresqlRuntimeState state) {
        this.state = Objects.requireNonNull(state, "state");
    }

    @Override public String storeId() { return "postgresql-media-rights-attestations"; }

    @Override public boolean ready() { return !closed.get() && state.ready(); }

    @Override public void append(Attestation a) { appendInternal(a, null); }

    @Override public void append(Attestation a, MediaOperationDeadline deadline) {
        Objects.requireNonNull(deadline, "deadline").requireRemainingNanos();
        appendInternal(a, deadline);
        deadline.requireRemainingNanos();
    }

    private void appendInternal(Attestation a, MediaOperationDeadline deadline) {
        ensureOpen();
        if (a.legacyDigestOnly()) {
            throw new IllegalArgumentException("legacy digest-only rights attestations cannot be written");
        }
        try (Connection connection = deadline == null ? state.connection() : state.connection(deadline);
             PreparedStatement insert = connection.prepareStatement("""
                     INSERT INTO media_rights_attestations (""" + ATTESTATION_COLUMNS + """
                     ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb)""")) {
            insert.setString(1, a.tenantId());
            insert.setString(2, a.attestationId());
            insert.setString(3, a.artifactId());
            insert.setNull(4, java.sql.Types.VARCHAR); // Historical digest-only identity is kept in column 4 only on old rows.
            insert.setString(5, a.artifactVersion());
            insert.setString(6, a.contentSha256());
            insert.setString(7, a.attestingPrincipalId());
            insert.setTimestamp(8, Timestamp.from(a.attestedAt()));
            insert.setString(9, a.statementKind().name());
            insert.setString(10, csv(a.scopes()));
            insert.setString(11, a.basis());
            insert.setString(12, a.supportingDocumentArtifactRef());
            insert.setString(13, a.requestedConfirmerPrincipalId());
            insert.setTimestamp(14, a.expiresAt() == null ? null : Timestamp.from(a.expiresAt()));
            insert.setString(15, a.origin().name());
            VerifiedLicenseProvenance license = a.verifiedLicenseProvenance();
            insert.setString(16, license == null ? null : license.catalogEntryId());
            insert.setString(17, license == null ? null : license.catalogVersion());
            insert.setString(18, license == null ? null : license.artifactOwnerPrincipalId());
            insert.setString(19, license == null ? null : license.workspaceId());
            insert.setString(20, license == null ? null : license.sourceOwner());
            insert.setString(21, license == null ? null : license.publisher());
            insert.setString(22, license == null ? null : license.licenseId());
            insert.setString(23, license == null ? null : license.licenseVersion());
            insert.setString(24, license == null ? null : license.sourceUrl());
            insert.setString(25, license == null ? null : license.upstreamAssetSha256());
            insert.setString(26, license == null ? null : String.join(",", license.upstreamFileSha256s().stream().sorted().toList()));
            insert.setString(27, license == null || license.upstreamArchiveSha256().isEmpty()
                    ? null : license.upstreamArchiveSha256());
            insert.setString(28, license == null ? null : license.preparedArtifactSha256());
            insert.setString(29, license == null ? null : license.verificationEvidenceRef());
            insert.setString(30, license == null ? null : license.verificationEvidenceSha256());
            insert.setString(31, license == null ? null : license.requiredAttribution());
            insert.setString(32, license == null
                    ? null : String.join(",", license.allowedProcessingPurposes().stream().sorted().toList()));
            insert.setString(33, license == null || license.preparationManifestRef().isEmpty()
                    ? null : license.preparationManifestRef());
            insert.setString(34, license == null || license.preparationManifestSha256().isEmpty()
                    ? null : license.preparationManifestSha256());
            insert.setString(35, a.derivedLicenseProvenance() == null ? null
                    : json(a.derivedLicenseProvenance()));
            if (deadline != null) deadline.requireRemainingNanos();
            insert.executeUpdate();
            if (deadline != null) deadline.requireRemainingNanos();
        } catch (SQLException failure) {
            if ("23505".equals(failure.getSQLState())) {
                throw new IllegalStateException("attestation id already exists", failure);
            }
            throw persistence("attestation append", failure);
        }
    }

    @Override public Optional<AttestationRecord> find(String tenantId, String attestationId) {
        ensureOpen();
        try (Connection connection = state.connection()) {
            return find(connection, tenantId, attestationId);
        } catch (SQLException failure) {
            throw persistence("attestation read", failure);
        }
    }

    @Override public Optional<AttestationRecord> find(String tenantId, String attestationId,
                                                       MediaOperationDeadline deadline) {
        ensureOpen();
        deadline.requireRemainingNanos();
        try (Connection connection = state.connection(deadline)) {
            Optional<AttestationRecord> record = find(connection, tenantId, attestationId);
            deadline.requireRemainingNanos();
            return record;
        } catch (SQLException failure) {
            deadline.requireRemainingNanos();
            throw persistence("deadline-bound attestation read", failure);
        }
    }

    static Optional<AttestationRecord> find(Connection connection, String tenantId, String attestationId)
            throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT " + ATTESTATION_COLUMNS + " FROM media_rights_attestations WHERE tenant_id=? AND attestation_id=?")) {
            select.setString(1, tenantId);
            select.setString(2, attestationId);
            try (ResultSet row = select.executeQuery()) {
                if (!row.next()) return Optional.empty();
                Attestation attestation = attestation(row);
                Map<String, Object> events = events(connection, tenantId, attestationId);
                return Optional.of(new AttestationRecord(attestation,
                        (Confirmation) events.get("CONFIRMED"), (Revocation) events.get("REVOKED")));
            }
        }
    }

    @Override public List<AttestationRecord> listForArtifact(String tenantId, String artifactId) {
        ensureOpen();
        try (Connection connection = state.connection()) {
            List<Attestation> attestations = new ArrayList<>();
            try (PreparedStatement select = connection.prepareStatement("SELECT " + ATTESTATION_COLUMNS
                    + " FROM media_rights_attestations WHERE tenant_id=? AND artifact_id=? ORDER BY attested_at, attestation_id")) {
                select.setString(1, tenantId);
                select.setString(2, artifactId);
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) attestations.add(attestation(rows));
                }
            }
            Map<String, Map<String, Object>> byId = new HashMap<>();
            try (PreparedStatement select = connection.prepareStatement("""
                    SELECT e.attestation_id,e.event_kind,e.principal_id,e.occurred_at,e.detail
                      FROM media_rights_attestation_events e
                      JOIN media_rights_attestations a
                        ON a.tenant_id=e.tenant_id AND a.attestation_id=e.attestation_id
                     WHERE a.tenant_id=? AND a.artifact_id=?""")) {
                select.setString(1, tenantId);
                select.setString(2, artifactId);
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        byId.computeIfAbsent(rows.getString(1), ignored -> new HashMap<>())
                                .put(rows.getString(2), event(rows.getString(2), rows.getString(3),
                                        rows.getTimestamp(4), rows.getString(5)));
                    }
                }
            }
            List<AttestationRecord> out = new ArrayList<>();
            for (Attestation attestation : attestations) {
                Map<String, Object> events = byId.getOrDefault(attestation.attestationId(), Map.of());
                out.add(new AttestationRecord(attestation, (Confirmation) events.get("CONFIRMED"),
                        (Revocation) events.get("REVOKED")));
            }
            return out;
        } catch (SQLException failure) {
            throw persistence("attestation list", failure);
        }
    }

    @Override public List<AttestationRecord> listForArtifact(String tenantId, String artifactId,
                                                              MediaOperationDeadline deadline) {
        ensureOpen();
        deadline.requireRemainingNanos();
        try (Connection connection = state.connection(deadline)) {
            List<Attestation> attestations = new ArrayList<>();
            try (PreparedStatement select = connection.prepareStatement("SELECT " + ATTESTATION_COLUMNS
                    + " FROM media_rights_attestations WHERE tenant_id=? AND artifact_id=? ORDER BY attested_at, attestation_id")) {
                select.setString(1, tenantId);
                select.setString(2, artifactId);
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        deadline.requireRemainingNanos();
                        attestations.add(attestation(rows));
                    }
                }
            }
            deadline.requireRemainingNanos();
            Map<String, Map<String, Object>> byId = new HashMap<>();
            try (PreparedStatement select = connection.prepareStatement("""
                    SELECT e.attestation_id,e.event_kind,e.principal_id,e.occurred_at,e.detail
                      FROM media_rights_attestation_events e
                      JOIN media_rights_attestations a
                        ON a.tenant_id=e.tenant_id AND a.attestation_id=e.attestation_id
                     WHERE a.tenant_id=? AND a.artifact_id=?""")) {
                select.setString(1, tenantId);
                select.setString(2, artifactId);
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        deadline.requireRemainingNanos();
                        byId.computeIfAbsent(rows.getString(1), ignored -> new HashMap<>())
                                .put(rows.getString(2), event(rows.getString(2), rows.getString(3),
                                        rows.getTimestamp(4), rows.getString(5)));
                    }
                }
            }
            deadline.requireRemainingNanos();
            List<AttestationRecord> out = new ArrayList<>();
            for (Attestation attestation : attestations) {
                deadline.requireRemainingNanos();
                Map<String, Object> events = byId.getOrDefault(attestation.attestationId(), Map.of());
                out.add(new AttestationRecord(attestation, (Confirmation) events.get("CONFIRMED"),
                        (Revocation) events.get("REVOKED")));
            }
            deadline.requireRemainingNanos();
            return out;
        } catch (SQLException failure) {
            deadline.requireRemainingNanos();
            throw persistence("deadline-bound attestation list", failure);
        }
    }

    @Override public ConfirmResult confirm(String tenantId, String attestationId, Confirmation confirmation) {
        ensureOpen();
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                String attester = lock(connection, tenantId, attestationId);
                if (attester == null) { connection.rollback(); return ConfirmResult.NOT_FOUND; }
                if (attester.equals(confirmation.confirmingPrincipalId())) {
                    connection.rollback();
                    return ConfirmResult.SELF_CONFIRMATION;
                }
                Map<String, Object> events = events(connection, tenantId, attestationId);
                if (events.containsKey("REVOKED")) { connection.rollback(); return ConfirmResult.REVOKED; }
                if (events.containsKey("CONFIRMED")) { connection.rollback(); return ConfirmResult.ALREADY_CONFIRMED; }
                insertEvent(connection, tenantId, attestationId, "CONFIRMED", attester, confirmation.confirmingPrincipalId(),
                        confirmation.confirmedAt(), confirmation.note());
                connection.commit();
                return ConfirmResult.CONFIRMED;
            } catch (SQLException | RuntimeException failure) {
                rollbackQuietly(connection);
                throw failure;
            }
        } catch (SQLException failure) {
            throw persistence("attestation confirm", failure);
        }
    }

    @Override public RevokeResult revoke(String tenantId, String attestationId, Revocation revocation) {
        ensureOpen();
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                String attester = lock(connection, tenantId, attestationId);
                if (attester == null) {
                    connection.rollback();
                    return RevokeResult.NOT_FOUND;
                }
                if (events(connection, tenantId, attestationId).containsKey("REVOKED")) {
                    connection.rollback();
                    return RevokeResult.ALREADY_REVOKED;
                }
                insertEvent(connection, tenantId, attestationId, "REVOKED", attester, revocation.revokedByPrincipalId(),
                        revocation.revokedAt(), revocation.reason());
                connection.commit();
                return RevokeResult.REVOKED;
            } catch (SQLException | RuntimeException failure) {
                rollbackQuietly(connection);
                throw failure;
            }
        } catch (SQLException failure) {
            throw persistence("attestation revoke", failure);
        }
    }

    /** Reuses the confirm/revoke serialization boundary inside the artifact publication transaction. */
    static boolean allAdmitInTransaction(Connection connection,
            com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest request,
            List<String> attestationIds, long sourceExpiresAt) throws SQLException {
        java.util.Set<String> idsToLock = new java.util.HashSet<>(attestationIds);
        java.util.Set<String> visited = new java.util.HashSet<>();
        java.util.Set<String> active = new java.util.HashSet<>();
        for (String id : attestationIds) {
            var current = find(connection, request.tenantId(), id);
            if (current.isPresent() && current.orElseThrow().attestation().origin() == AttestationOrigin.DERIVED_LICENSE
                    && !collectDerivedLineageLocks(connection, request.tenantId(), id, 0,
                            active, visited, idsToLock)) {
                return false;
            }
        }
        if (idsToLock.size() > MAX_DERIVED_LINEAGE_NODES) return false;
        var ordered = idsToLock.stream().sorted().toList();
        for (String id : ordered) {
            if (lock(connection, request.tenantId(), id) == null) return false;
        }
        var now = S3PostgresqlMediaArtifactStore.currentDatabaseTime(connection);
        if (sourceExpiresAt <= now.toEpochMilli()) return false;
        // Parent rows are locked above to fence revoke races, but only the caller-selected records
        // authorize the exact request artifact. A derived parent belongs to its own input artifact.
        var lineage = new PostgresLineageContext();
        for (String id : attestationIds) {
            var found = find(connection, request.tenantId(), id);
            if (found.isEmpty()) return false;
            var record = found.orElseThrow();
            var statement = record.attestation();
            if (!statement.artifactId().equals(request.artifactId())
                    || !statement.artifactVersion().equals(request.artifactVersion())
                    || !statement.contentSha256().equals(request.contentSha256())
                    || !record.admits(request.scope(), now)) {
                return false;
            }
            if (statement.origin() == AttestationOrigin.VERIFIED_LICENSE) {
                var license = statement.verifiedLicenseProvenance();
                if (request.purpose().isBlank() || license == null
                        || !license.allowedProcessingPurposes().contains(request.purpose())) {
                    return false;
                }
            } else if (statement.origin() == AttestationOrigin.DERIVED_LICENSE) {
                var derived = statement.derivedLicenseProvenance();
                if (request.purpose().isBlank() || derived == null
                        || !derived.allowedProcessingPurposes().contains(request.purpose())) return false;
                lineage.active.add(id);
                try {
                    if (!derivedParentsAdmit(connection, request.tenantId(), id, derived,
                            request.purpose(), now, statement.expiresAt(), 0, lineage)) return false;
                } finally {
                    lineage.active.remove(id);
                }
            }
        }
        return !attestationIds.isEmpty();
    }

    private static boolean collectDerivedLineageLocks(Connection connection, String tenantId, String id,
            int depth, Set<String> active, Set<String> visited, Set<String> idsToLock) throws SQLException {
        if (depth > MAX_DERIVED_LINEAGE_DEPTH || active.contains(id)) return false;
        if (!visited.add(id)) return true;
        if (visited.size() > MAX_DERIVED_LINEAGE_NODES) return false;
        var found = find(connection, tenantId, id);
        if (found.isEmpty()) return false;
        var attestation = found.orElseThrow().attestation();
        if (attestation.origin() != AttestationOrigin.DERIVED_LICENSE) return true;
        var provenance = attestation.derivedLicenseProvenance();
        if (provenance == null) return false;
        active.add(id);
        try {
            for (var parent : provenance.parents()) {
                idsToLock.add(parent.attestationId());
                if (idsToLock.size() > MAX_DERIVED_LINEAGE_NODES
                        || !collectDerivedLineageLocks(connection, tenantId, parent.attestationId(), depth + 1,
                                active, visited, idsToLock)) return false;
            }
            return true;
        } finally {
            active.remove(id);
        }
    }

    private static final class PostgresLineageContext {
        private final Set<String> active = new HashSet<>();
        private final Set<String> visited = new HashSet<>();
        private final Map<String, Integer> completedDepths = new HashMap<>();
    }

    /** Row lock only (no UPDATE), so the append-only triggers do not fire; serialises confirm/revoke races. */
    static String lock(Connection connection, String tenantId, String attestationId) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                SELECT attesting_principal_id FROM media_rights_attestations
                 WHERE tenant_id=? AND attestation_id=? FOR UPDATE""")) {
            select.setString(1, tenantId);
            select.setString(2, attestationId);
            try (ResultSet row = select.executeQuery()) { return row.next() ? row.getString(1) : null; }
        }
    }

    private static void insertEvent(Connection connection, String tenantId, String attestationId, String kind,
                                    String attester, String principalId, java.time.Instant at, String detail)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO media_rights_attestation_events
                  (tenant_id,attestation_id,event_kind,principal_id,attesting_principal_id,occurred_at,detail)
                VALUES (?,?,?,?,?,?,?)""")) {
            insert.setString(1, tenantId);
            insert.setString(2, attestationId);
            insert.setString(3, kind);
            insert.setString(4, principalId);
            insert.setString(5, attester);
            insert.setTimestamp(6, Timestamp.from(at));
            insert.setString(7, detail == null ? "" : detail);
            insert.executeUpdate();
        }
    }

    private static Map<String, Object> events(Connection connection, String tenantId, String attestationId)
            throws SQLException {
        Map<String, Object> out = new HashMap<>();
        try (PreparedStatement select = connection.prepareStatement("""
                SELECT event_kind,principal_id,occurred_at,detail FROM media_rights_attestation_events
                 WHERE tenant_id=? AND attestation_id=?""")) {
            select.setString(1, tenantId);
            select.setString(2, attestationId);
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    out.put(rows.getString(1), event(rows.getString(1), rows.getString(2), rows.getTimestamp(3),
                            rows.getString(4)));
                }
            }
        }
        return out;
    }

    private static Object event(String kind, String principal, Timestamp at, String detail) {
        return "CONFIRMED".equals(kind)
                ? new Confirmation(principal, at.toInstant(), detail)
                : new Revocation(principal, at.toInstant(), detail);
    }

    private static Attestation attestation(ResultSet row) throws SQLException {
        Set<Scope> scopes = EnumSet.noneOf(Scope.class);
        for (String scope : row.getString("scopes_csv").split(",")) scopes.add(Scope.valueOf(scope));
        Timestamp expires = row.getTimestamp("expires_at");
        String versionId = row.getString("artifact_version_id");
        String contentSha256 = row.getString("content_sha256");
        // The NULL canonical column is the authoritative legacy marker. Normalize any historical digest-token
        // casing from V036 so old rows remain recognizable as fail-closed records without backfilling them.
        String artifactVersion = versionId == null
                ? "sha256:" + contentSha256.toLowerCase(java.util.Locale.ROOT) : versionId;
        String origin = row.getString("attestation_origin");
        AttestationOrigin attestationOrigin = AttestationOrigin.valueOf(origin);
        VerifiedLicenseProvenance license = attestationOrigin == AttestationOrigin.VERIFIED_LICENSE
                ? new VerifiedLicenseProvenance(row.getString("license_catalog_entry_id"),
                        row.getString("license_catalog_version"),
                        row.getString("license_artifact_owner_principal_id"), row.getString("license_workspace_id"),
                        row.getString("license_source_owner"), row.getString("license_publisher"),
                        row.getString("license_id"), row.getString("license_version"),
                        row.getString("license_source_url"), row.getString("license_upstream_asset_sha256"),
                        csvSet(row.getString("license_upstream_file_sha256s")),
                        row.getString("license_upstream_archive_sha256"),
                        row.getString("license_prepared_artifact_sha256"),
                        row.getString("license_verification_evidence_ref"),
                        row.getString("license_verification_evidence_sha256"),
                        row.getString("license_preparation_manifest_ref"),
                        row.getString("license_preparation_manifest_sha256"),
                        row.getString("license_required_attribution"),
                        csvSet(row.getString("license_allowed_processing_purposes")))
                : null;
        DerivedLicenseProvenance derived = attestationOrigin == AttestationOrigin.DERIVED_LICENSE
                ? readDerivedLicense(row.getString("derived_license_provenance_json")) : null;
        return new Attestation(row.getString("tenant_id"), row.getString("attestation_id"),
                row.getString("artifact_id"), artifactVersion, contentSha256,
                row.getString("attesting_principal_id"), row.getTimestamp("attested_at").toInstant(),
                StatementKind.valueOf(row.getString("statement_kind")), scopes, row.getString("basis"),
                row.getString("supporting_document_artifact_ref"), row.getString("requested_confirmer_principal_id"),
                expires == null ? null : expires.toInstant(), attestationOrigin, license, derived);
    }

    private String json(Object value) {
        try { return state.mapper().writeValueAsString(value); }
        catch (Exception failure) { throw new IllegalArgumentException("derived-license provenance is not serializable", failure); }
    }

    private static DerivedLicenseProvenance readDerivedLicense(String encoded) {
        try { return RIGHTS_JSON.readValue(encoded, DerivedLicenseProvenance.class); }
        catch (Exception failure) { throw new IllegalStateException("persisted derived-license provenance is invalid", failure); }
    }

    private static boolean derivedParentsAdmit(Connection connection, String tenantId, String ownerId,
            DerivedLicenseProvenance derived, String purpose, java.time.Instant now,
            java.time.Instant childExpiresAt, int depth, PostgresLineageContext context) throws SQLException {
        Integer cachedDepth = context.completedDepths.get(ownerId);
        if (cachedDepth != null) return depth + cachedDepth <= MAX_DERIVED_LINEAGE_DEPTH;
        if (depth > MAX_DERIVED_LINEAGE_DEPTH) return false;
        if (context.visited.add(ownerId) && context.visited.size() > MAX_DERIVED_LINEAGE_NODES) return false;
        int maximumDepth = 0;
        for (var parent : derived.parents()) {
            if (context.active.contains(parent.attestationId())) return false;
            if (parent.parentExpiresAt().isBefore(childExpiresAt)) return false;
            var found = find(connection, tenantId, parent.attestationId());
            if (found.isEmpty()) return false;
            var record = found.orElseThrow();
            var source = record.attestation();
            if (source.origin() != parent.origin()
                    || !source.attestationId().equals(parent.attestationId())
                    || !source.artifactId().equals(parent.artifactId())
                    || !source.artifactVersion().equals(parent.artifactVersion())
                    || !source.contentSha256().equals(parent.contentSha256())
                    || source.expiresAt() == null || !source.expiresAt().equals(parent.parentExpiresAt())
                    || record.revocation() != null || source.expiredAt(now)
                    || !record.admits(Scope.PROCESSING, now)) return false;
            if (source.origin() == AttestationOrigin.VERIFIED_LICENSE) {
                var license = source.verifiedLicenseProvenance();
                if (license == null || !license.equals(parent.licenseProvenance())
                        || !license.provenanceSha256().equals(parent.parentProvenanceSha256())
                        || !license.requiredAttribution().equals(parent.requiredAttribution())
                        || !license.allowedProcessingPurposes().equals(parent.allowedProcessingPurposes())
                        || !license.allowedProcessingPurposes().contains(purpose)) return false;
                context.visited.add(parent.attestationId());
                if (context.visited.size() > MAX_DERIVED_LINEAGE_NODES) return false;
                context.completedDepths.put(parent.attestationId(), 0);
                maximumDepth = Math.max(maximumDepth, 1);
            } else if (source.origin() == AttestationOrigin.DERIVED_LICENSE) {
                var parentDerived = source.derivedLicenseProvenance();
                if (parentDerived == null || !parentDerived.outputSha256().equals(source.contentSha256())
                        || !parentDerived.bindingSha256().equals(parent.parentProvenanceSha256())
                        || !parentDerived.requiredAttribution().equals(parent.requiredAttribution())
                        || !parentDerived.allowedProcessingPurposes().equals(parent.allowedProcessingPurposes())
                        || !parentDerived.allowedProcessingPurposes().contains(purpose)) return false;
                Integer parentDepth = context.completedDepths.get(parent.attestationId());
                if (parentDepth != null) {
                    if (depth + 1 + parentDepth > MAX_DERIVED_LINEAGE_DEPTH) return false;
                    maximumDepth = Math.max(maximumDepth, 1 + parentDepth);
                    continue;
                }
                if (!context.visited.add(parent.attestationId())
                        || context.visited.size() > MAX_DERIVED_LINEAGE_NODES) return false;
                context.active.add(parent.attestationId());
                try {
                    if (!derivedParentsAdmit(connection, tenantId, parent.attestationId(), parentDerived,
                            purpose, now, source.expiresAt(), depth + 1, context)) return false;
                    maximumDepth = Math.max(maximumDepth,
                            1 + context.completedDepths.get(parent.attestationId()));
                } finally {
                    context.active.remove(parent.attestationId());
                }
            } else return false;
        }
        if (derived.parents().isEmpty() || depth + maximumDepth > MAX_DERIVED_LINEAGE_DEPTH) return false;
        context.completedDepths.put(ownerId, maximumDepth);
        return true;
    }

    private static Set<String> csvSet(String values) {
        if (values == null || values.isEmpty()) return Set.of();
        return Set.of(values.split(","));
    }

    private static String csv(Set<Scope> scopes) {
        List<String> names = new ArrayList<>();
        for (Scope scope : Scope.values()) if (scopes.contains(scope)) names.add(scope.name());
        return String.join(",", names);
    }

    private static void rollbackQuietly(Connection connection) {
        try { connection.rollback(); } catch (SQLException ignored) { }
    }

    private static IllegalStateException persistence(String operation, SQLException failure) {
        return new IllegalStateException("rights/consent " + operation + " failed", failure);
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("rights/consent attestation store is closed");
    }

    @Override public void close() {
        if (closed.compareAndSet(false, true)) state.release();
    }
}
