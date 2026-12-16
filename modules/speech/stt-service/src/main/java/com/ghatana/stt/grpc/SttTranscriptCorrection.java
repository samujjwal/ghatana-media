package com.ghatana.stt.grpc;

import com.ghatana.audio.video.common.security.JwtServerInterceptor.VerifiedIdentity;
import com.ghatana.media.runtime.MediaTranscriptContracts;
import com.ghatana.media.runtime.MediaTranscriptContracts.MediaTranscriptStore;
import com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptDraft;
import com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptRevision;
import com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptRevisionConflictException;
import com.ghatana.stt.core.grpc.proto.CorrectionRequest;
import com.ghatana.stt.core.grpc.proto.CorrectionResponse;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;

import java.util.function.Predicate;

/** Candidate text revisions only. Never mutates provider output, captions, timings or vocabulary. */
final class SttTranscriptCorrection {
    private static final Status UNAVAILABLE = Status.FAILED_PRECONDITION.withDescription(
            "STT_CORRECTION_NOT_ADMITTED: candidate text revision is unavailable");
    private static final Status CONFLICT = Status.ABORTED.withDescription(
            "STT_CORRECTION_CONFLICT: reload the exact parent revision");
    private static final Status UNKNOWN = Status.UNKNOWN.withDescription(
            "STT_CORRECTION_UNKNOWN: reconcile revision history before retrying");

    private SttTranscriptCorrection() { }

    static void apply(MediaTranscriptStore store, VerifiedIdentity identity, CorrectionRequest request,
                      Predicate<TranscriptDraft> authorize, StreamObserver<CorrectionResponse> observer) {
        String ref = request.getParentTranscriptVersionRef();
        int expected = request.getExpectedParentRevision();
        if (!request.getTextOnlyRevision() || expected <= 0 || expected == Integer.MAX_VALUE
                || request.getExpectedSourceVersionId().isBlank()
                || !request.getExpectedSourceVersionId().equals(request.getExpectedSourceVersionId().strip())
                || request.getExpectedSourceVersionId().length() > 128
                || request.getExpectedSourceVersionId().matches("(?:sha256:)?[0-9a-f]{64}")
                || ref.isBlank() || !ref.equals(ref.strip()) || ref.length() > 1024
                || !request.getAudioFeatures().isEmpty() || !request.getProfileId().isEmpty()
                || !request.getContextId().isEmpty() || request.getOriginalText().isBlank()
                || request.getCorrectedText().isBlank() || request.getCorrectedText().contains("\0")
                || request.getCorrectedText().equals(request.getOriginalText())
                || request.getCorrectedText().codePointCount(0, request.getCorrectedText().length()) > 1_000_000) {
            observer.onError(Status.INVALID_ARGUMENT.withDescription(
                    "Expected an exact parent and a plain-text correction without adaptation inputs").asRuntimeException());
            return;
        }
        boolean dispatched = false;
        CorrectionResponse response;
        try {
            if (!store.ready() || store.productionEligible()) {
                observer.onError(UNAVAILABLE.asRuntimeException());
                return;
            }
            TranscriptRevision parent = store.revisionByVersionRef(identity.tenantId(), identity.subject(), ref)
                    .orElse(null);
            if (parent == null || !identity.tenantId().equals(parent.draft().tenantId())
                    || !identity.subject().equals(parent.draft().principalId())) {
                observer.onError(Status.NOT_FOUND.withDescription("Transcript parent unavailable").asRuntimeException());
                return;
            }
            TranscriptDraft draft = parent.draft();
            if (!"CANDIDATE".equals(parent.admissionStatus()) || !draft.segments().isEmpty()
                    || !"transcription".equals(draft.processingPurpose())
                    || MediaTranscriptContracts.UNBOUND_PURPOSE_REF.equals(draft.purposeRef())) {
                observer.onError(UNAVAILABLE.asRuntimeException());
                return;
            }
            if (!authorize.test(draft)) return;
            if (parent.revision() != expected || !draft.text().equals(request.getOriginalText())) {
                observer.onError(CONFLICT.asRuntimeException());
                return;
            }
            var corrected = draft.withCorrectedText(request.getCorrectedText());
            if (io.grpc.Context.current().isCancelled()) {
                observer.onError(Status.CANCELLED.asRuntimeException());
                return;
            }
            dispatched = true;
            TranscriptRevision saved = store.appendCandidateCorrection(parent, ref,
                    request.getExpectedSourceVersionId(), request.getCorrectedText());
            if (saved.revision() != expected + 1 || !saved.draft().equals(corrected)
                    || !"CANDIDATE".equals(saved.admissionStatus())) {
                observer.onError(UNKNOWN.asRuntimeException());
                return;
            }
            var history = store.revisions(identity.tenantId(), identity.subject(), draft.transcriptId());
            if (!history.contains(parent) || !history.contains(saved)
                    || history.stream().filter(row -> row.revision() == expected || row.revision() == expected + 1)
                            .count() != 2) {
                observer.onError(UNKNOWN.asRuntimeException());
                return;
            }
            response = CorrectionResponse.newBuilder().setAccepted(true).setTranscriptId(draft.transcriptId())
                    .setRevision(saved.revision()).setAdmissionStatus(saved.admissionStatus())
                    .setMessage("Candidate text revision saved without model adaptation").build();
        } catch (SecurityException denied) {
            observer.onError(Status.PERMISSION_DENIED.withDescription("Transcript correction denied").asRuntimeException());
            return;
        } catch (UnsupportedOperationException unsupported) {
            observer.onError(UNAVAILABLE.asRuntimeException());
            return;
        } catch (TranscriptRevisionConflictException conflict) {
            observer.onError(CONFLICT.asRuntimeException());
            return;
        } catch (RuntimeException failure) {
            observer.onError((dispatched ? UNKNOWN : UNAVAILABLE).asRuntimeException());
            return;
        }
        observer.onNext(response);
        observer.onCompleted();
    }
}
