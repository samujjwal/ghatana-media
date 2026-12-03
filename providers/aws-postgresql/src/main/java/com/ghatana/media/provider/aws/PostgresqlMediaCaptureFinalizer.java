package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureFinalizationReceipt;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureUploadReservation;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CompletedCaptureAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/** Internal capture owner orchestration for a trusted completed attempt. */
final class PostgresqlMediaCaptureFinalizer {
    private static final int CHUNK_BYTES = 5 * 1024 * 1024;

    @FunctionalInterface
    interface CurrentCaptureRights {
        /**
         * Check current source-use rights and consent for this exact tenant, actor, source/version, purpose,
         * session/fence, permitted signals and cited decision identities. An unavailable or mismatched authority must refuse.
         */
        boolean admits(CompletedCaptureAttempt attempt);
    }

    private final PostgresqlMediaCaptureUploadReservations reservations;
    private final MediaArtifactStore artifacts;
    private final CurrentCaptureRights rights;

    PostgresqlMediaCaptureFinalizer(
            PostgresqlMediaCaptureUploadReservations reservations,
            MediaArtifactStore artifacts,
            CurrentCaptureRights rights) {
        this.reservations = Objects.requireNonNull(reservations);
        this.artifacts = Objects.requireNonNull(artifacts);
        this.rights = Objects.requireNonNull(rights);
    }

    /**
     * The capture owner supplies authoritative completion and verifies the immutable encoder profile, codec and
     * source-to-encoded clock before calling this method. This method verifies byte identity and registration.
     */
    Optional<CaptureFinalizationReceipt> finalizeCapture(CaptureUploadReservation reservation, byte[] encodedBytes) {
        var attempt = reservation.attempt();
        if (!rights.admits(attempt) || encodedBytes == null || encodedBytes.length != attempt.encodedOutput().byteLength()) {
            return Optional.empty();
        }
        byte[] bytes = encodedBytes.clone();
        if (!attempt.encodedOutput().matchesBytes(bytes)
                || reservations.reserve(reservation) == PostgresqlMediaCaptureUploadReservations.ReserveResult.CONFLICT) {
            return Optional.empty();
        }

        String tenant = attempt.attemptIdentity().tenantId();
        String principal = attempt.principalId();
        String key = reservation.uploadIdempotencyKey();
        var saved = reservations.find(attempt.attemptIdentity(), principal);
        if (saved.isEmpty()) return Optional.empty();
        var pinned = saved.orElseThrow().uploadId();
        var readback = artifacts.findUploadReceipt(tenant, principal, key);
        if (readback.isPresent() && !readback.orElseThrow().requestFingerprint().equals(reservation.uploadRequestFingerprint())) {
            return Optional.empty();
        }
        if (pinned.isPresent() && (readback.isEmpty()
                || !pinned.orElseThrow().equals(readback.orElseThrow().session().uploadId()))) {
            return Optional.empty();
        }
        var upload = readback.map(receipt -> receipt.session())
                .orElseGet(() -> artifacts.begin(reservation.canonicalUploadRequest(), key));
        String uploadId = upload.uploadId();
        if (pinned.isEmpty() && !reservations.bindUpload(reservation, uploadId)) return Optional.empty();

        if (upload.status() == UploadStatus.OPEN) {
            for (int index = 0, start = 0; start < bytes.length; index++) {
                int end = start + Math.min(CHUNK_BYTES, bytes.length - start);
                artifacts.append(tenant, principal, uploadId, index, Arrays.copyOfRange(bytes, start, end));
                start = end;
            }
        }
        if (upload.status() == UploadStatus.OPEN || upload.status() == UploadStatus.FINALIZING) {
            if (!rights.admits(attempt)) return Optional.empty();
            artifacts.complete(tenant, principal, uploadId);
        }
        return rights.admits(attempt) ? reservations.commitFinalReceipt(reservation) : Optional.empty();
    }
}
