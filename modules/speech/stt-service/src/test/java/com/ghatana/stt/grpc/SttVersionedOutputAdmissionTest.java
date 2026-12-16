package com.ghatana.stt.grpc;

import com.ghatana.media.AudioVideoLibrary;
import com.ghatana.media.runtime.MediaTranscriptContracts.MediaTranscriptStore;
import com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptDraft;
import com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptRevision;
import com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptRevisionConflictException;
import io.opentelemetry.api.OpenTelemetry;
import java.util.List;
import java.util.Optional;
import com.ghatana.stt.core.grpc.proto.AdaptRequest;
import com.ghatana.stt.core.grpc.proto.AdaptResponse;
import com.ghatana.stt.core.grpc.proto.CorrectionRequest;
import com.ghatana.stt.core.grpc.proto.CorrectionResponse;
import com.ghatana.stt.testutil.VerifiedJwtContext;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyNoInteractions;

/** Regression coverage for versioned transcript outputs whose required stores/providers are absent. */
class SttVersionedOutputAdmissionTest {

    @Test
    void adaptationAndCorrectionDefaultToUnavailableWithoutRightsAuthority() {
        AudioVideoLibrary library = mock(AudioVideoLibrary.class);
        ProductionSttGrpcService service = new ProductionSttGrpcService(library, new SimpleMeterRegistry());
        CapturingObserver<AdaptResponse> adaptation = new CapturingObserver<>();
        CapturingObserver<CorrectionResponse> correction = new CapturingObserver<>();

        runWithVerifiedIdentity(() -> {
            service.adaptModel(AdaptRequest.newBuilder().setProfileId("profile").build(), adaptation);
            service.submitCorrection(CorrectionRequest.newBuilder().setProfileId("profile").build(), correction);
        });

        assertNotAdmitted(adaptation, "STT_ADAPTATION_NOT_ADMITTED:", "trusted rights admission and an admitted adaptation provider");
        assertNotAdmitted(correction, "STT_CORRECTION_NOT_ADMITTED:", "immutable transcript revision store and expected-version CAS");
        verifyNoInteractions(library);
    }

    @Test
    void adaptationAndCorrectionRemainTypedNoEffectWithoutVersionStore() {
        AudioVideoLibrary library = mock(AudioVideoLibrary.class);
        ProductionSttGrpcService service = new ProductionSttGrpcService(library, new SimpleMeterRegistry(),
                (SttRequestAuthorization) (request -> SttRequestAuthorization.Decision.ADMITTED)); // Test-only authority.
        CapturingObserver<AdaptResponse> adaptation = new CapturingObserver<>();
        CapturingObserver<CorrectionResponse> correction = new CapturingObserver<>();

        runWithVerifiedIdentity(() -> {
            service.adaptModel(AdaptRequest.newBuilder().setProfileId("profile").build(), adaptation);
            service.submitCorrection(CorrectionRequest.newBuilder()
                    .setOriginalText("source text")
                    .setCorrectedText("changed text")
                    .setProfileId("profile")
                    .setContextId("transcript-version")
                    .build(), correction);
        });

        assertNotAdmitted(adaptation, "STT_ADAPTATION_NOT_ADMITTED:", "versioned transcript correction");
        assertNotAdmitted(correction, "STT_CORRECTION_NOT_ADMITTED:", "immutable transcript revision store");
        verifyNoInteractions(library);
    }

    private static final String TENANT = "tenant-fixture";
    private static final String PRINCIPAL = "00000000-0000-0000-0000-000000000001";
    private static final String DIGEST = "a".repeat(64);

    private static TranscriptDraft draft(String text) {
        return new TranscriptDraft(TENANT, PRINCIPAL, "aggregate", "source", "sha256:" + DIGEST, DIGEST,
                "job", "profile", "provider", "model", "en", "milliseconds", text, "consent", "rights",
                "policy", "urn:media:purpose:transcription", "transcription");
    }

    private static final TranscriptRevision PARENT = new TranscriptRevision(draft("original"), 4, 17, "CANDIDATE");
    private static final TranscriptRevision SAVED = new TranscriptRevision(draft("corrected"), 5, 21, "CANDIDATE");
    private static final CorrectionRequest EDIT = CorrectionRequest.newBuilder().setTextOnlyRevision(true)
            .setParentTranscriptVersionRef("immutable-parent").setExpectedParentRevision(4).setExpectedSourceVersionId("owner-v1")
            .setOriginalText("original").setCorrectedText("corrected").build();

    private static MediaTranscriptStore store() {
        var store = mock(MediaTranscriptStore.class);
        when(store.ready()).thenReturn(true);
        when(store.revisionByVersionRef(TENANT, PRINCIPAL, "immutable-parent")).thenReturn(Optional.of(PARENT));
        return store;
    }

    private static CapturingObserver<CorrectionResponse> submit(MediaTranscriptStore store,
            CorrectionRequest request, SttRequestAuthorization.Decision decision) {
        var observer = new CapturingObserver<CorrectionResponse>();
        SttRequestAuthorization authority = check -> {
            assertThat(check.operation()).isEqualTo(SttRequestAuthorization.Operation.SUBMIT_CORRECTION);
            assertThat(check.resourceId()).isEqualTo("source");
            assertThat(check.expectedSourceVersionId()).isEqualTo("owner-v1");
            assertThat(check.sourceSha256()).isEqualTo(DIGEST);
            return decision;
        };
        try (var service = new ProductionSttGrpcService(mock(AudioVideoLibrary.class), new SimpleMeterRegistry(),
                OpenTelemetry.noop().getTracer("stt-test"), authority, null, store)) {
            runWithVerifiedIdentity(() -> service.submitCorrection(request, observer));
        }
        return observer;
    }

    @Test
    void correctionRequiresExactOwnerScopedParentAndReadbackWithoutAdaptation() throws Exception {
        var store = store();
        when(store.appendCandidateCorrection(PARENT, "immutable-parent", "owner-v1", "corrected")).thenReturn(SAVED);
        when(store.revisions(TENANT, PRINCIPAL, "aggregate")).thenReturn(List.of(PARENT, SAVED));
        var observer = submit(store, CorrectionRequest.parseFrom(EDIT.toByteArray()),
                SttRequestAuthorization.Decision.ADMITTED);
        assertThat(observer.failure).isNull();
        assertThat(observer.completed).isTrue();
        var response = CorrectionResponse.parseFrom(observer.value.toByteArray());
        assertThat(response.getAccepted()).isTrue();
        assertThat(response.getTranscriptId()).isEqualTo("aggregate");
        assertThat(response.getRevision()).isEqualTo(5);
        assertThat(response.getAdmissionStatus()).isEqualTo("CANDIDATE");
        assertThat(response.getVocabularyUpdates()).isZero();
        verify(store).appendCandidateCorrection(PARENT, "immutable-parent", "owner-v1", "corrected");
        verify(store).close();
    }

    @Test
    void staleEditRefusedBeforeWriteAndStoreRaceSurfacesAborted() {
        for (var request : List.of(EDIT.toBuilder().setOriginalText("different").build(),
                EDIT.toBuilder().setExpectedParentRevision(3).build())) {
            var store = store();
            var observer = submit(store, request, SttRequestAuthorization.Decision.ADMITTED);
            assertThat(Status.fromThrowable(observer.failure).getCode()).isEqualTo(Status.Code.ABORTED);
            verify(store, never()).appendCandidateCorrection(any(), anyString(), anyString(), anyString());
        }
        var concurrent = store();
        when(concurrent.appendCandidateCorrection(PARENT, "immutable-parent", "owner-v1", "corrected")).thenThrow(new TranscriptRevisionConflictException(4, 5));
        var observer = submit(concurrent, EDIT, SttRequestAuthorization.Decision.ADMITTED);
        assertThat(Status.fromThrowable(observer.failure).getCode()).isEqualTo(Status.Code.ABORTED);
        assertThat(observer.value).isNull();
    }

    @Test
    void correctionNeverFallsBackToLatestOrAcceptsLearningInputsOrRevocation() {
        var missing = store();
        var result = submit(missing, EDIT.toBuilder().setParentTranscriptVersionRef("unowned").build(),
                SttRequestAuthorization.Decision.ADMITTED);
        assertThat(Status.fromThrowable(result.failure).getCode()).isEqualTo(Status.Code.NOT_FOUND);
        verify(missing, never()).appendCandidateCorrection(any(), anyString(), anyString(), anyString());
        var revoked = store();
        result = submit(revoked, EDIT, SttRequestAuthorization.Decision.REVOKED);
        assertThat(Status.fromThrowable(result.failure).getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
        verify(revoked, never()).appendCandidateCorrection(any(), anyString(), anyString(), anyString());
        var learning = store();
        result = submit(learning, EDIT.toBuilder().setProfileId("profile").build(),
                SttRequestAuthorization.Decision.ADMITTED);
        assertThat(Status.fromThrowable(result.failure).getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        verify(learning, never()).appendCandidateCorrection(any(), anyString(), anyString(), anyString());
    }

    @Test
    void productionOrUnconfirmedWriteNeverReportsCandidateSuccess() {
        var production = store();
        when(production.productionEligible()).thenReturn(true);
        var result = submit(production, EDIT, SttRequestAuthorization.Decision.ADMITTED);
        assertThat(Status.fromThrowable(result.failure).getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
        verify(production, never()).appendCandidateCorrection(any(), anyString(), anyString(), anyString());
        var unreadable = store();
        when(unreadable.appendCandidateCorrection(PARENT, "immutable-parent", "owner-v1", "corrected")).thenReturn(SAVED);
        when(unreadable.revisions(TENANT, PRINCIPAL, "aggregate")).thenReturn(List.of(PARENT));
        result = submit(unreadable, EDIT, SttRequestAuthorization.Decision.ADMITTED);
        assertThat(Status.fromThrowable(result.failure).getCode()).isEqualTo(Status.Code.UNKNOWN);
        assertThat(result.value).isNull();
    }

    private static void runWithVerifiedIdentity(Runnable action) {
        VerifiedJwtContext.create("tenant-fixture", "00000000-0000-0000-0000-000000000001").run(action);
    }

    private static void assertNotAdmitted(CapturingObserver<?> observer, String code, String requirement) {
        assertThat(observer.failure).isInstanceOf(StatusRuntimeException.class);
        StatusRuntimeException failure = (StatusRuntimeException) observer.failure;
        assertThat(failure.getStatus().getCode()).isEqualTo(Status.FAILED_PRECONDITION.getCode());
        assertThat(failure.getStatus().getDescription()).startsWith(code).contains(requirement);
        assertThat(observer.value).isNull();
        assertThat(observer.completed).isFalse();
    }

    private static final class CapturingObserver<T> implements StreamObserver<T> {
        private T value;
        private Throwable failure;
        private boolean completed;

        @Override public void onNext(T next) { value = next; }
        @Override public void onError(Throwable error) { failure = error; }
        @Override public void onCompleted() { completed = true; }
    }
}
