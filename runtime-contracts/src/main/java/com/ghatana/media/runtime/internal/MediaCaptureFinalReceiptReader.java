package com.ghatana.media.runtime.internal;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureAttemptIdentity;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureFinalizationReceipt;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;

import java.util.Optional;

/** Internal bridge from the DEV recorder host to the durable capture owner. */
public interface MediaCaptureFinalReceiptReader extends AutoCloseable {
    @FunctionalInterface
    interface CurrentReaderRights {
        boolean admits(AuthenticatedPrincipal reader, String purposeRef, CaptureFinalizationReceipt receipt);
    }

    /** Reads an existing exact receipt only after the supplied current-use check admits it. */
    Optional<CaptureFinalizationReceipt> findFinalReceipt(
            CaptureAttemptIdentity attempt, String receiptRef, MediaArtifactVersionReference artifact,
            AuthenticatedPrincipal reader, String purposeRef, CurrentReaderRights currentRights);

    /** True only while this reader can reach the durable capture and artifact owner stores. */
    boolean ready();

    @Override
    void close();
}
