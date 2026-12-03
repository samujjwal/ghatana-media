package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureAttemptIdentity;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureFinalizationReceipt;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.internal.MediaCaptureFinalReceiptReader;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/** Internal DEV composition adapter over the existing committed-capture receipt owner. */
public final class PostgresqlMediaCaptureFinalReceiptReader implements MediaCaptureFinalReceiptReader {
    private final PostgresqlMediaCaptureUploadReservations reservations = new PostgresqlMediaCaptureUploadReservations();
    private final AtomicBoolean closed = new AtomicBoolean();

    public PostgresqlMediaCaptureFinalReceiptReader() { }

    @Override
    public Optional<CaptureFinalizationReceipt> findFinalReceipt(
            CaptureAttemptIdentity attempt, String receiptRef, MediaArtifactVersionReference artifact,
            AuthenticatedPrincipal reader, String purposeRef, CurrentReaderRights currentRights) {
        if (closed.get()) return Optional.empty();
        Objects.requireNonNull(currentRights, "currentRights");
        try {
            return reservations.findFinalReceipt(attempt, receiptRef, artifact, reader, purposeRef,
                    currentRights::admits);
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    @Override public boolean ready() { return !closed.get() && reservations.ready(); }

    @Override public void close() {
        if (closed.compareAndSet(false, true)) reservations.close();
    }
}
