package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaArtifactVersionLedgerContracts.ExpectedHead;
import com.ghatana.media.runtime.MediaArtifactVersionLedgerContracts.LineageOwnershipException;
import com.ghatana.media.runtime.MediaArtifactVersionLedgerContracts.Registration;
import com.ghatana.media.runtime.MediaArtifactVersionLedgerContracts.Removal;
import com.ghatana.media.runtime.MediaArtifactVersionLedgerContracts.StaleHeadException;
import com.ghatana.media.runtime.MediaArtifactVersionLedgerContracts.Version;
import com.ghatana.media.runtime.MediaArtifactVersionLedgerContracts.VersionLedger;
import com.ghatana.media.runtime.MediaArtifactVersionReference;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Durable DEV_ONLY artifact version ledger (V040). Version numbers are allocated inside one transaction as
 * {@code MAX(version_number)+1} and protected by the primary key: two concurrent registrants cannot both take a
 * number, and the loser retries and then sees the winner's row (deduplicating when it holds the same exact version).
 */
public final class PostgresqlMediaArtifactVersionLedger implements VersionLedger {
    private static final int ATTEMPTS = 5;
    private static final String COLUMNS = "tenant_id,principal_id,lineage_id,version_number,artifact_id,"
            + "artifact_version_id,content_sha256,size_bytes,parent_artifact_version_id,probe_json,created_at";

    private final MediaAwsPostgresqlRuntimeState state;
    private final Clock clock;
    private final AtomicBoolean closed = new AtomicBoolean();

    public PostgresqlMediaArtifactVersionLedger() { this(MediaAwsPostgresqlRuntimeState.acquire(), Clock.systemUTC()); }

    PostgresqlMediaArtifactVersionLedger(MediaAwsPostgresqlRuntimeState state, Clock clock) {
        this.state = Objects.requireNonNull(state, "state");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override public String ledgerId() { return "postgresql-media-artifact-version-ledger"; }

    @Override public boolean ready() { return !closed.get() && state.ready(); }

    @Override
    public Registration register(String tenantId, String principalId, String lineageId, String artifactId,
                                 String artifactVersionId, String contentSha256, long sizeBytes, String probeJson) {
        return register(tenantId, principalId, lineageId, artifactId, artifactVersionId,
                contentSha256, sizeBytes, probeJson, null);
    }

    @Override
    public Registration registerAtHead(String tenantId, String principalId, String lineageId, String artifactId,
                                       String artifactVersionId, String contentSha256, long sizeBytes,
                                       String probeJson, ExpectedHead expectedHead) {
        return register(tenantId, principalId, lineageId, artifactId, artifactVersionId,
                contentSha256, sizeBytes, probeJson, Objects.requireNonNull(expectedHead, "expectedHead"));
    }

    private Registration register(String tenantId, String principalId, String lineageId, String artifactId,
                                  String artifactVersionId, String contentSha256, long sizeBytes, String probeJson,
                                  ExpectedHead expectedHead) {
        ensureOpen();
        var reference = new MediaArtifactVersionReference(artifactId, artifactVersionId);
        if (!reference.versionId().equals(artifactVersionId)) {
            throw new IllegalArgumentException("artifactVersionId must be exact");
        }
        SQLException last = null;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            try (Connection connection = state.connection()) {
                connection.setAutoCommit(false);
                try {
                    Registration result = registerOnce(connection, tenantId, principalId, lineageId, artifactId,
                            artifactVersionId, contentSha256, sizeBytes, probeJson, expectedHead);
                    connection.commit();
                    return result;
                } catch (SQLException | RuntimeException failure) {
                    try { connection.rollback(); } catch (SQLException ignored) { }
                    throw failure;
                }
            } catch (SQLException failure) {
                last = failure;
                // 23xxx: integrity violation (a concurrent registrant took the number); anything else is not retried.
                if (failure.getSQLState() == null || !failure.getSQLState().startsWith("23")) break;
            }
        }
        throw new IllegalStateException("artifact version ledger register failed", last);
    }

    private Registration registerOnce(Connection connection, String tenantId, String principalId, String lineageId,
                                      String artifactId, String artifactVersionId, String contentSha256,
                                      long sizeBytes, String probeJson, ExpectedHead expectedHead) throws SQLException {
        List<Version> existing = load(connection, tenantId, lineageId, expectedHead != null);
        Version head = existing.isEmpty() ? null : existing.getLast();
        int current = head == null ? 0 : head.versionNumber();
        if (!existing.isEmpty()) {
            if (!existing.get(0).principalId().equals(principalId)) throw new LineageOwnershipException();
            for (Version version : existing) {
                if (version.artifactVersionId().equals(artifactVersionId)) {
                    if (!version.artifactId().equals(artifactId) || !version.contentSha256().equals(contentSha256)
                            || version.sizeBytes() != sizeBytes) {
                        throw new IllegalArgumentException("registered artifact version has different immutable content identity");
                    }
                    if (expectedHead != null && (version.versionNumber() != expectedHead.versionNumber() + 1
                            || !Objects.equals(version.parentArtifactVersionId(), expectedHead.artifactVersionId()))) {
                        throw new StaleHeadException(current);
                    }
                    return new Registration(version, true);
                }
            }
        }
        int next = current + 1;
        String parent = head == null ? null : head.artifactVersionId();
        if (expectedHead != null && (expectedHead.versionNumber() != current
                || !Objects.equals(expectedHead.artifactVersionId(), parent))) {
            throw new StaleHeadException(current);
        }
        Timestamp now = Timestamp.from(clock.instant());
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO media_dev_artifact_versions (" + COLUMNS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
            insert.setString(1, tenantId);
            insert.setString(2, principalId);
            insert.setString(3, lineageId);
            insert.setInt(4, next);
            insert.setString(5, artifactId);
            insert.setString(6, artifactVersionId);
            insert.setString(7, contentSha256);
            insert.setLong(8, sizeBytes);
            insert.setString(9, parent);
            insert.setString(10, probeJson);
            insert.setTimestamp(11, now);
            insert.executeUpdate();
        }
        return new Registration(new Version(tenantId, principalId, lineageId, next, artifactId, artifactVersionId,
                contentSha256, sizeBytes, parent, probeJson, now.toInstant()), false);
    }

    @Override
    public List<Version> versions(String tenantId, String principalId, String lineageId) {
        ensureOpen();
        try (Connection connection = state.connection()) {
            List<Version> all = load(connection, tenantId, lineageId, false);
            return all.isEmpty() || !all.get(0).principalId().equals(principalId) ? List.of() : all;
        } catch (SQLException failure) {
            throw new IllegalStateException("artifact version ledger read failed", failure);
        }
    }

    @Override
    public Optional<Version> find(String tenantId, String principalId, String lineageId, String artifactVersionId) {
        return versions(tenantId, principalId, lineageId).stream()
                .filter(version -> version.artifactVersionId().equals(artifactVersionId)).findFirst();
    }

    @Override
    public List<String> lineagesHolding(String tenantId, String principalId, String artifactId,
                                        String artifactVersionId) {
        ensureOpen();
        try (Connection connection = state.connection();
             PreparedStatement select = connection.prepareStatement("SELECT DISTINCT lineage_id FROM "
                     + "media_dev_artifact_versions WHERE tenant_id=? AND principal_id=? AND artifact_id=? "
                     + "AND artifact_version_id=? ORDER BY lineage_id")) {
            select.setString(1, tenantId);
            select.setString(2, principalId);
            select.setString(3, artifactId);
            select.setString(4, artifactVersionId);
            List<String> out = new ArrayList<>();
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) out.add(rows.getString(1));
            }
            return out;
        } catch (SQLException failure) {
            throw new IllegalStateException("artifact version ledger read failed", failure);
        }
    }

    /**
     * Erasures record the lineage versions they remove in their own durable manifest (written in the same transaction as
     * the removal), so the removal outlives the deleted version row. Lineage ids are validated opaque ids, so the quoted
     * exact key match cannot be confused with another lineage.
     */
    @Override
    public List<Removal> removals(String tenantId, String principalId, String lineageId) {
        ensureOpen();
        String needle = "\"lineageId\":\"" + lineageId + "\"";
        try (Connection connection = state.connection();
             PreparedStatement select = connection.prepareStatement("SELECT erasure_id,requested_at,manifest_json "
                     + "FROM media_erasure_operations WHERE tenant_id=? AND principal_id=? AND strpos(manifest_json, ?) > 0 "
                     + "ORDER BY requested_at, erasure_id")) {
            select.setString(1, tenantId);
            select.setString(2, principalId);
            select.setString(3, needle);
            List<Removal> out = new ArrayList<>();
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    String erasureId = rows.getString(1);
                    Instant erasedAt = rows.getTimestamp(2).toInstant();
                    for (var entry : state.mapper().readTree(rows.getString(3)).path("intakeVersions")) {
                        if (!lineageId.equals(entry.path("lineageId").asString())) continue;
                        out.add(new Removal(lineageId, entry.path("versionNumber").asInt(),
                                entry.path("artifactId").asString(), entry.path("artifactVersionId").asString(),
                                erasureId, erasedAt));
                    }
                }
            }
            return out;
        } catch (SQLException failure) {
            throw new IllegalStateException("artifact version ledger removal read failed", failure);
        }
    }

    private static List<Version> load(Connection connection, String tenantId, String lineageId, boolean lock)
            throws SQLException {
        List<Version> out = new ArrayList<>();
        try (PreparedStatement select = connection.prepareStatement("SELECT " + COLUMNS
                + " FROM media_dev_artifact_versions WHERE tenant_id=? AND lineage_id=? ORDER BY version_number"
                + (lock ? " FOR UPDATE" : ""))) {
            select.setString(1, tenantId);
            select.setString(2, lineageId);
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    out.add(new Version(rows.getString(1), rows.getString(2), rows.getString(3), rows.getInt(4),
                            rows.getString(5), rows.getString(6), rows.getString(7).trim(), rows.getLong(8),
                            rows.getString(9), rows.getString(10), rows.getTimestamp(11).toInstant()));
                }
            }
        }
        return out;
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("artifact version ledger is closed");
    }

    @Override public void close() {
        if (closed.compareAndSet(false, true)) state.release();
    }
}
