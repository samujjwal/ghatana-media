package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureAttemptIdentity;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureUploadReservation;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureFinalizationReceipt;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.UploadReceiptIdentity;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadReceipt;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaJobRequestFingerprint;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Durable PXD-289 reservation over the existing artifact owner's upload rows. This store neither admits capture
 * nor sends an upload command. Callers must first resolve and authorize the completed attempt.
 */
public final class PostgresqlMediaCaptureUploadReservations implements AutoCloseable {
    private static final String TABLE = "media_recorder_capture_upload_reservations";
    private static final String IDENTITY = "tenant_id=? AND run_id=? AND source_id=? AND capture_attempt_id=?";

    public enum ReserveResult { RESERVED, REPLAYED, CONFLICT }

    /** Pending upload identity is recovered from the reservation, never from a guessed digest lookup. */
    public record Entry(CaptureUploadReservation reservation, String reservationFingerprint, Optional<String> uploadId) { }

    private final MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
    private final AtomicBoolean closed = new AtomicBoolean();

    public ReserveResult reserve(CaptureUploadReservation reservation) {
        ensureOpen();
        if (!S3PostgresqlMediaArtifactStore.safeFileName(reservation.canonicalUploadRequest().fileName())
                .equals(reservation.canonicalUploadRequest().fileName())) {
            throw new IllegalArgumentException("capture reservation requires the artifact owner's canonical file name");
        }
        String canonical = canonicalReservation(reservation);
        String fingerprint = fingerprint(canonical);
        try (var connection = state.connection();
             var insert = connection.prepareStatement("INSERT INTO " + TABLE
                     + " (tenant_id,run_id,source_id,capture_attempt_id,principal_id,upload_idempotency_key,"
                     + "upload_request_fingerprint,reservation_fingerprint,reservation_json)"
                     + " VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING")) {
            bindIdentity(insert, 1, reservation.attempt().attemptIdentity());
            insert.setString(5, reservation.attempt().principalId());
            insert.setString(6, reservation.uploadIdempotencyKey());
            insert.setString(7, reservation.uploadRequestFingerprint());
            insert.setString(8, fingerprint);
            insert.setString(9, canonical);
            if (insert.executeUpdate() == 1) return ReserveResult.RESERVED;
        } catch (SQLException failed) {
            throw new IllegalStateException("capture upload reservation could not be confirmed", failed);
        }
        return find(reservation.attempt().attemptIdentity(), reservation.attempt().principalId())
                .filter(existing -> existing.reservationFingerprint().equals(fingerprint))
                .map(existing -> ReserveResult.REPLAYED).orElse(ReserveResult.CONFLICT);
    }

    /** True only while the durable PostgreSQL/S3 runtime and its required schema are available. */
    public boolean ready() {
        return !closed.get() && state.ready();
    }

    public Optional<Entry> find(CaptureAttemptIdentity identity, String principalId) {
        ensureOpen();
        try (var connection = state.connection();
             var select = connection.prepareStatement("SELECT reservation_json,reservation_fingerprint,upload_id FROM "
                     + TABLE + " WHERE " + IDENTITY + " AND principal_id=?")) {
            bindIdentity(select, 1, identity);
            select.setString(5, principalId);
            try (var rows = select.executeQuery()) {
                if (!rows.next()) return Optional.empty();
                String canonical = rows.getString(1);
                String digest = rows.getString(2);
                CaptureUploadReservation saved = state.mapper().readValue(canonical, CaptureUploadReservation.class);
                if (!fingerprint(canonical).equals(digest) || !saved.attempt().attemptIdentity().equals(identity)
                        || !saved.attempt().principalId().equals(principalId)) {
                    throw new IllegalStateException("capture upload reservation readback did not match its stored identity");
                }
                return Optional.of(new Entry(saved, digest, Optional.ofNullable(rows.getString(3))));
            }
        } catch (SQLException failed) {
            throw new IllegalStateException("capture upload reservation could not be read", failed);
        }
    }

    @FunctionalInterface
    public interface CurrentCaptureReaderRights {
        /** Checks current disclosure, source-use, consent and permitted signals for this reader, purpose and receipt. */
        boolean admits(AuthenticatedPrincipal reader, String renderPurposeRef, CaptureFinalizationReceipt receipt);
    }

    /** Reads only an existing committed receipt. The producer principal and current reader may differ. */
    public Optional<CaptureFinalizationReceipt> findFinalReceipt(
            CaptureAttemptIdentity identity, String receiptRef, MediaArtifactVersionReference artifactRef,
            AuthenticatedPrincipal reader, String renderPurposeRef, CurrentCaptureReaderRights rights) {
        ensureOpen();
        Objects.requireNonNull(artifactRef, "artifactRef");
        Objects.requireNonNull(rights, "rights");
        if (!identity.tenantId().equals(reader.tenantId()) || receiptRef == null || renderPurposeRef == null
                || renderPurposeRef.isBlank()) {
            return Optional.empty();
        }

        // The reservation and final tuple are immutable once committed. Close the query before owner readback
        // or policy evaluation so the read does not retain a connection or row lock across either boundary.
        CaptureUploadReservation saved;
        String uploadId;
        try (var connection = state.connection();
             var select = connection.prepareStatement("SELECT reservation_json,reservation_fingerprint,upload_id,principal_id FROM "
                     + TABLE + " WHERE " + IDENTITY + " AND final_receipt_ref=? AND final_artifact_version_ref=?")) {
            bindIdentity(select, 1, identity);
            select.setString(5, receiptRef);
            select.setString(6, artifactRef.canonicalRef());
            try (var rows = select.executeQuery()) {
                if (!rows.next()) return Optional.empty();
                String canonical = rows.getString(1);
                String digest = rows.getString(2);
                uploadId = rows.getString(3);
                String producer = rows.getString(4);
                saved = state.mapper().readValue(canonical, CaptureUploadReservation.class);
                if (!fingerprint(canonical).equals(digest) || !receiptRef.equals(finalReceiptRef(digest))
                        || !saved.attempt().attemptIdentity().equals(identity)
                        || !saved.attempt().principalId().equals(producer)) {
                    return Optional.empty();
                }
            }
        } catch (SQLException failed) {
            throw new IllegalStateException("committed capture registration receipt could not be read", failed);
        }
        try (var artifacts = new S3PostgresqlMediaArtifactStore()) {
            return artifacts.findUploadReceipt(identity.tenantId(), saved.attempt().principalId(), saved.uploadIdempotencyKey())
                    .flatMap(registered -> matchingRegistration(saved, uploadId, receiptRef, registered))
                    .filter(receipt -> artifactRef.equals(receipt.exactArtifactVersionRef()))
                    .filter(receipt -> rights.admits(reader, renderPurposeRef, receipt));
        }
    }

    /**
     * Associates only the artifact owner's persisted upload for the original key, actor and request fingerprint.
     * A committed association may be read again using the same upload ID. No other ID can replace it.
     */
    public boolean bindUpload(CaptureUploadReservation reservation, String uploadId) {
        ensureOpen();
        if (uploadId == null || uploadId.isBlank()) throw new IllegalArgumentException("upload ID is required");
        try (var connection = state.connection();
             var update = connection.prepareStatement("UPDATE " + TABLE + " AS reservation SET upload_id=? WHERE "
                     + IDENTITY + " AND principal_id=? AND reservation_fingerprint=?"
                     + " AND (reservation.upload_id IS NULL OR reservation.upload_id=?)"
                     + " AND EXISTS (SELECT 1 FROM media_upload_sessions AS upload"
                     + " WHERE upload.tenant_id=reservation.tenant_id AND upload.principal_id=reservation.principal_id"
                     + " AND upload.upload_id=? AND upload.idempotency_key=reservation.upload_idempotency_key"
                     + " AND upload.request_fingerprint=reservation.upload_request_fingerprint)")) {
            update.setString(1, uploadId);
            bindIdentity(update, 2, reservation.attempt().attemptIdentity());
            update.setString(6, reservation.attempt().principalId());
            update.setString(7, fingerprint(canonicalReservation(reservation)));
            update.setString(8, uploadId);
            update.setString(9, uploadId);
            return update.executeUpdate() == 1;
        } catch (SQLException failed) {
            throw new IllegalStateException("capture upload association could not be confirmed", failed);
        }
    }

    /**
     * Records or re-reads the same capture receipt after authoritative registration readback. The capture owner must
     * check current source-use authority before invoking this internal method, including during reconciliation.
     */
    public Optional<CaptureFinalizationReceipt> commitFinalReceipt(CaptureUploadReservation reservation) {
        ensureOpen();
        var identity = reservation.attempt().attemptIdentity();
        String principal = reservation.attempt().principalId();
        var pending = find(identity, principal);
        String digest = fingerprint(canonicalReservation(reservation));
        var pinned = pending.filter(entry -> entry.reservationFingerprint().equals(digest)).flatMap(Entry::uploadId);
        if (pinned.isEmpty()) return Optional.empty();
        String uploadId = pinned.orElseThrow();

        try (var artifacts = new S3PostgresqlMediaArtifactStore(); var connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                var readback = artifacts.readUploadReceiptInTransaction(
                        connection, identity.tenantId(), principal, reservation.uploadIdempotencyKey(), true);
                if (readback.isEmpty()) { connection.rollback(); return Optional.empty(); }
                String receiptRef = finalReceiptRef(digest);
                var confirmed = matchingRegistration(reservation, uploadId, receiptRef, readback.orElseThrow());
                if (confirmed.isEmpty()) { connection.rollback(); return Optional.empty(); }
                var artifactRef = confirmed.orElseThrow().exactArtifactVersionRef();
                try (var update = connection.prepareStatement("UPDATE " + TABLE
                        + " SET final_receipt_ref=?,final_artifact_version_ref=? WHERE " + IDENTITY
                        + " AND principal_id=? AND reservation_fingerprint=? AND upload_id=?"
                        + " AND (final_receipt_ref IS NULL OR (final_receipt_ref=? AND final_artifact_version_ref=?))")) {
                    update.setString(1, receiptRef);
                    update.setString(2, artifactRef.canonicalRef());
                    bindIdentity(update, 3, identity);
                    update.setString(7, principal);
                    update.setString(8, digest);
                    update.setString(9, uploadId);
                    update.setString(10, receiptRef);
                    update.setString(11, artifactRef.canonicalRef());
                    if (update.executeUpdate() != 1) { connection.rollback(); return Optional.empty(); }
                }
                connection.commit();
                return confirmed;
            } catch (SQLException | RuntimeException failure) {
                try { connection.rollback(); } catch (SQLException rollbackFailure) { failure.addSuppressed(rollbackFailure); }
                throw failure;
            }
        } catch (SQLException failed) {
            throw new IllegalStateException("capture final registration receipt could not be confirmed", failed);
        }
    }

    private static Optional<CaptureFinalizationReceipt> matchingRegistration(
            CaptureUploadReservation reservation, String uploadId, String receiptRef, UploadReceipt registered) {
        if (!registered.session().uploadId().equals(uploadId) || registered.session().status() != UploadStatus.COMPLETED
                || !registered.idempotencyKey().equals(reservation.uploadIdempotencyKey())
                || !registered.requestFingerprint().equals(reservation.uploadRequestFingerprint())) {
            return Optional.empty();
        }
        var artifact = registered.artifact().orElseThrow();
        var expected = reservation.attempt().encodedOutput();
        if (artifact.sizeBytes() != expected.byteLength() || !artifact.sha256().equals(expected.contentSha256())) {
            return Optional.empty();
        }
        return Optional.of(new CaptureFinalizationReceipt(receiptRef, reservation.attempt(),
                MediaArtifactVersionReference.from(artifact),
                new UploadReceiptIdentity(uploadId, registered.idempotencyKey(), registered.requestFingerprint())));
    }

    private static String finalReceiptRef(String reservationFingerprint) {
        return "media-capture-registration:" + reservationFingerprint;
    }

    private String canonicalReservation(CaptureUploadReservation reservation) {
        return MediaJobRequestFingerprint.canonicalJson(state.mapper().convertValue(reservation, Map.class));
    }

    private static String fingerprint(String canonical) {
        try {
            return "sha256:" + HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static void bindIdentity(PreparedStatement statement, int start, CaptureAttemptIdentity identity)
            throws SQLException {
        statement.setString(start, identity.tenantId());
        statement.setString(start + 1, identity.runId());
        statement.setString(start + 2, identity.sourceId());
        statement.setString(start + 3, identity.captureAttemptId());
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("capture upload reservation store is closed");
    }

    @Override public void close() { if (closed.compareAndSet(false, true)) state.release(); }
}
