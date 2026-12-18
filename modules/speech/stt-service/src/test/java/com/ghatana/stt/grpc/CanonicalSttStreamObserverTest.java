package com.ghatana.stt.grpc;

import com.ghatana.media.AudioVideoLibrary;
import com.ghatana.stt.core.grpc.proto.AudioChunk;
import com.ghatana.stt.core.grpc.proto.Transcription;
import com.ghatana.stt.testutil.VerifiedJwtContext;
import com.google.protobuf.ByteString;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.GlobalOpenTelemetry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class CanonicalSttStreamObserverTest {
    private static final String SUBJECT = "11111111-2222-3333-4444-555555555555";
    private static final CanonicalSttStreamGateway.Source SOURCE =
            new CanonicalSttStreamGateway.Source("artifact", "v1", "a".repeat(64));

    private static class Response implements StreamObserver<Transcription> {
        final List<Transcription> values = new ArrayList<>();
        Throwable error;
        boolean completed;
        public void onNext(Transcription value) { values.add(value); }
        public void onError(Throwable failure) { error = failure; }
        public void onCompleted() { completed = true; }
    }

    private static class Gateway implements CanonicalSttStreamGateway {
        int opens, accepts, finishes, closes;
        String expectedSubject = SUBJECT;
        Runnable afterAccept = () -> { };
        boolean unknown;
        boolean wrongPartialSession, wrongPartialSequence, wrongFinalSession, wrongFinalSequence;
        public Session open(com.ghatana.audio.video.common.security.JwtServerInterceptor.VerifiedIdentity identity,
                String id, byte[] token) {
            assertThat(identity.subject()).isEqualTo(expectedSubject);
            assertThat(identity.tenantId()).isEqualTo("tenant-a");
            assertThat(id).isEqualTo("stream-1");
            assertThat(token).containsExactly(1, 2, 3);
            opens++;
            return new Session() {
                private long accepted;
                public Source source() { return SOURCE; }
                public Transcription accept(AudioChunk chunk) {
                    accepts++;
                    accepted = chunk.getSequence();
                    afterAccept.run();
                    return Transcription.newBuilder().setSessionId(wrongPartialSession ? "other" : id).setText("partial")
                            .setAcceptedSequenceSnapshot(wrongPartialSequence ? accepted - 1 : accepted).build();
                }
                public Transcription finish() {
                    finishes++;
                    return Transcription.newBuilder().setSessionId(wrongFinalSession ? "other" : id).setText("final")
                            .setAcceptedSequenceSnapshot(wrongFinalSequence ? accepted - 1 : accepted)
                            .setIsFinal(true).setOutcomeUnknown(unknown).build();
                }
                public void close() { closes++; }
            };
        }
    }

    private static AudioChunk chunk(long sequence) {
        return AudioChunk.newBuilder().setSessionId("stream-1").setSequence(sequence)
                .setSequenceToken(ByteString.copyFrom(new byte[] {1, 2, 3})).setSampleRate(16_000)
                .setTimestampMs((sequence - 1) * 10).setAudioData(ByteString.copyFrom(new byte[] {1, 2, 3, 4})).build();
    }

    private static SttGrpcService service(Gateway gateway, SttRequestAuthorization authorization) {
        return new SttGrpcService(mock(AudioVideoLibrary.class), new SimpleMeterRegistry(),
                GlobalOpenTelemetry.getTracer("test"), authorization, Runnable::run, gateway);
    }

    private static StreamObserver<AudioChunk> start(SttGrpcService service, Response response) {
        var result = new java.util.concurrent.atomic.AtomicReference<StreamObserver<AudioChunk>>();
        VerifiedJwtContext.create("tenant-a", SUBJECT).run(() -> result.set(service.streamTranscribe(response)));
        return result.get();
    }

    @Test void authorizedFramesAndFinalAreBoundToTheSource() {
        Gateway gateway = new Gateway();
        List<SttRequestAuthorization.Request> requests = new ArrayList<>();
        try (var service = service(gateway, request -> {
            requests.add(request);
            return SttRequestAuthorization.Decision.ADMITTED;
        })) {
            Response response = new Response();
            var stream = start(service, response);
            stream.onNext(chunk(1));
            stream.onNext(chunk(2));
            stream.onCompleted();
            assertThat(response.error).isNull();
            assertThat(response.completed).isTrue();
            assertThat(response.values).extracting(Transcription::getText).containsExactly("partial", "partial", "final");
            assertThat(gateway.opens).isEqualTo(1);
            assertThat(gateway.accepts).isEqualTo(2);
            assertThat(gateway.finishes).isEqualTo(1);
            assertThat(gateway.closes).isEqualTo(1);
            assertThat(requests).hasSize(6).allSatisfy(request -> {
                assertThat(request.operation()).isEqualTo(SttRequestAuthorization.Operation.STREAM_TRANSCRIBE);
                assertThat(request.resourceId()).isEqualTo(SOURCE.artifactId());
                assertThat(request.sourceSha256()).isEqualTo(SOURCE.sha256());
                assertThat(request.expectedSourceVersionId()).isEqualTo(SOURCE.versionId());
            });
        }
    }

    @Test void revocationAfterDispatchPreventsDisclosureAndFurtherEffects() {
        Gateway gateway = new Gateway();
        AtomicBoolean revoked = new AtomicBoolean();
        gateway.afterAccept = () -> revoked.set(true);
        try (var service = service(gateway, request -> revoked.get()
                ? SttRequestAuthorization.Decision.REVOKED : SttRequestAuthorization.Decision.ADMITTED)) {
            Response response = new Response();
            var stream = start(service, response);
            stream.onNext(chunk(1));
            stream.onNext(chunk(2));
            stream.onCompleted();
            assertThat(Status.fromThrowable(response.error).getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(response.values).isEmpty();
            assertThat(gateway.accepts).isEqualTo(1);
            assertThat(gateway.finishes).isZero();
            assertThat(gateway.closes).isEqualTo(1);
        }
    }

    @Test void changedTokenAndDuplicateSequenceCannotDispatchAgain() {
        for (AudioChunk invalid : List.of(chunk(2).toBuilder().setSequenceToken(ByteString.copyFromUtf8("other")).build(), chunk(1))) {
            Gateway gateway = new Gateway();
            try (var service = service(gateway, request -> SttRequestAuthorization.Decision.ADMITTED)) {
                Response response = new Response();
                var stream = start(service, response);
                stream.onNext(chunk(1));
                stream.onNext(invalid);
                stream.onCompleted();
                assertThat(response.error).isNotNull();
                assertThat(gateway.accepts).isEqualTo(1);
                assertThat(gateway.finishes).isZero();
                assertThat(gateway.closes).isEqualTo(1);
            }
        }
    }

    @Test void unknownFinalityAndClientCancellationNeverProduceAClaimedFinal() {
        Gateway gateway = new Gateway();
        gateway.unknown = true;
        try (var service = service(gateway, request -> SttRequestAuthorization.Decision.ADMITTED)) {
            Response response = new Response();
            var stream = start(service, response);
            stream.onNext(chunk(1));
            stream.onCompleted();
            assertThat(Status.fromThrowable(response.error).getCode()).isEqualTo(Status.Code.UNAVAILABLE);
            assertThat(response.values).hasSize(1);
            assertThat(response.completed).isFalse();
        }
        Gateway cancelled = new Gateway();
        try (var service = service(cancelled, request -> SttRequestAuthorization.Decision.ADMITTED)) {
            Response response = new Response();
            var stream = start(service, response);
            stream.onNext(chunk(1));
            stream.onError(Status.CANCELLED.asRuntimeException());
            stream.onCompleted();
            assertThat(cancelled.finishes).isZero();
            assertThat(cancelled.closes).isEqualTo(1);
        }
    }

    @Test void mismatchedProviderResponsesAreNeverDisclosed() {
        for (int failure = 0; failure < 4; failure++) {
            Gateway gateway = new Gateway();
            gateway.wrongPartialSession = failure == 0;
            gateway.wrongPartialSequence = failure == 1;
            gateway.wrongFinalSession = failure == 2;
            gateway.wrongFinalSequence = failure == 3;
            try (var service = service(gateway, request -> SttRequestAuthorization.Decision.ADMITTED)) {
                Response response = new Response();
                var stream = start(service, response);
                stream.onNext(chunk(1));
                stream.onCompleted();
                assertThat(Status.fromThrowable(response.error).getCode()).isEqualTo(Status.Code.UNAVAILABLE);
                assertThat(response.values).hasSize(failure < 2 ? 0 : 1);
                assertThat(response.completed).isFalse();
                assertThat(gateway.closes).isEqualTo(1);
            }
        }
    }

    @Test void cancellationSignalsInFlightPartialAndFinalBeforeWaitingForTheCallbackLock() throws Exception {
        for (boolean duringFinal : List.of(false, true)) {
            var entered = new CountDownLatch(1);
            var closes = new AtomicInteger();
            CanonicalSttStreamGateway gateway = (identity, id, token) -> new CanonicalSttStreamGateway.Session() {
                public CanonicalSttStreamGateway.Source source() { return SOURCE; }
                public Transcription accept(AudioChunk chunk) { throw new AssertionError("cancellation token required"); }
                public Transcription finish() { throw new AssertionError("cancellation token required"); }
                private Transcription waitForCancellation(java.util.function.BooleanSupplier cancelled) {
                    entered.countDown();
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (!cancelled.getAsBoolean() && System.nanoTime() < end) LockSupport.parkNanos(100_000);
                    assertThat(cancelled.getAsBoolean()).isTrue();
                    return Transcription.newBuilder().setText("must not be disclosed").setIsFinal(duringFinal).build();
                }
                public Transcription accept(AudioChunk chunk, java.util.function.BooleanSupplier cancelled) {
                    return duringFinal ? null : waitForCancellation(cancelled);
                }
                public Transcription finish(java.util.function.BooleanSupplier cancelled) { return waitForCancellation(cancelled); }
                public void close() { closes.incrementAndGet(); }
            };
            Response response = new Response();
            var bound = new java.util.concurrent.atomic.AtomicReference<StreamObserver<AudioChunk>>();
            VerifiedJwtContext.create("tenant-a", SUBJECT).run(() -> bound.set(
                    CanonicalSttStreamObserver.bind(response, gateway, source -> true)));
            var workers = Executors.newFixedThreadPool(2);
            try {
                var callback = workers.submit(() -> {
                    bound.get().onNext(chunk(1));
                    if (duringFinal) bound.get().onCompleted();
                });
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                var cancel = workers.submit(() -> bound.get().onError(Status.CANCELLED.asRuntimeException()));
                callback.get(6, TimeUnit.SECONDS);
                cancel.get(6, TimeUnit.SECONDS);
                assertThat(response.values).isEmpty();
                assertThat(response.completed).isFalse();
                assertThat(closes.get()).isEqualTo(1);
            } finally {
                workers.shutdownNow();
            }
        }
    }

    @Test void cancelledTransportContextPreventsDispatchEvenBeforeOnError() {
        Gateway gateway = new Gateway();
        Response response = new Response();
        var bound = new java.util.concurrent.atomic.AtomicReference<StreamObserver<AudioChunk>>();
        try (var rpc = io.grpc.Context.ROOT.withCancellation()) {
            rpc.run(() -> VerifiedJwtContext.create("tenant-a", SUBJECT).run(() -> bound.set(
                    CanonicalSttStreamObserver.bind(response, gateway, source -> true))));
            rpc.cancel(null);
            bound.get().onNext(chunk(1));
            bound.get().onCompleted();
        }
        assertThat(gateway.opens).isZero();
        assertThat(response.values).isEmpty();
        assertThat(response.completed).isFalse();
    }

    @Test void hostBindingRequiresVerifiedIdentityAndCurrentRights() {
        Gateway gateway = new Gateway();
        Response missing = new Response();
        var unverified = CanonicalSttStreamObserver.bind(missing, gateway, source -> true);
        unverified.onNext(chunk(1));
        assertThat(Status.fromThrowable(missing.error).getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(gateway.opens).isZero();

        Response denied = new Response();
        var bound = new java.util.concurrent.atomic.AtomicReference<StreamObserver<AudioChunk>>();
        VerifiedJwtContext.create("tenant-a", SUBJECT).run(() -> bound.set(
                CanonicalSttStreamObserver.bind(denied, gateway, source -> false)));
        bound.get().onNext(chunk(1));
        assertThat(Status.fromThrowable(denied.error).getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(gateway.accepts).isZero();
        assertThat(gateway.closes).isEqualTo(1);
    }

    @Test void hostBindingAcceptsVerifiedOidcSubjectWithoutChangingStandaloneContract() {
        String oidc = "oidc:0123456789abcdef01234567:11111111-2222-3333-4444-555555555555";
        Gateway gateway = new Gateway();
        gateway.expectedSubject = oidc;
        Response response = new Response();
        var bound = new java.util.concurrent.atomic.AtomicReference<StreamObserver<AudioChunk>>();
        VerifiedJwtContext.create("tenant-a", oidc).run(() -> bound.set(
                CanonicalSttStreamObserver.bind(response, gateway, source -> true)));
        bound.get().onNext(chunk(1));
        bound.get().onCompleted();
        assertThat(response.error).isNull();
        assertThat(response.completed).isTrue();
        assertThat(gateway.opens).isEqualTo(1);
    }
}
