package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.Cancellation;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamAck;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.ghatana.media.runtime.MediaStreamOutcomeUnknownException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/** Verifies ambiguous provider timeout is persisted as UNKNOWN and cannot be replayed. */
class MediaRuntimeStreamTimeoutTest {

    @Test
    void eosFrameAckDrainsStreamWithoutClaimingProviderFinality() throws Exception {
        var root = Files.createTempDirectory("media-stream-eos-");
        AtomicInteger providerCalls = new AtomicInteger();
        MediaStreamingProvider provider = new MediaStreamingProvider() {
            @Override public String providerId() { return "eos-stream-provider"; }
            @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.AUDIO); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 1; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public String processingRegion() { return "local"; }
            @Override public CompletableFuture<StreamAck> accept(StreamContext context, StreamFrame frame) {
                providerCalls.incrementAndGet();
                return CompletableFuture.completedFuture(
                        new StreamAck(frame.sequence(), frame.payload().length, false));
            }
        };
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));
        try {
            var registration = runtime.openStream(new StreamSessionRequest(
                    "tenant-a", "principal-a", "correlation-eos", StreamKind.AUDIO,
                    provider.providerId(), 128, Duration.ofSeconds(30), java.util.Map.of()));
            var connected = runtime.connectStream(
                    "tenant-a", registration.session().sessionId(), registration.connectionToken());

            var ack = runtime.acceptFrame(new StreamFrame(
                    "tenant-a", connected.sessionId(), registration.connectionToken(), 0,
                    "final-frame".getBytes(StandardCharsets.UTF_8), true, Instant.now()));

            assertThat(ack.acceptedSequence()).isZero();
            var persisted = runtime.stream("tenant-a", connected.sessionId()).orElseThrow();
            assertThat(persisted.state()).isEqualTo(StreamState.DRAINING);
            assertThat(persisted.finality()).isEqualTo(StreamFinality.NONE);
            assertThat(persisted.inFlightSequence()).isNull();
            assertThat(providerCalls).hasValue(1);
            assertThatThrownBy(() -> runtime.acceptFrame(new StreamFrame(
                    "tenant-a", connected.sessionId(), registration.connectionToken(), 1,
                    new byte[] {1}, false, Instant.now())))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Media stream is not connected");
            assertThat(providerCalls).hasValue(1);
        } finally {
            runtime.close();
        }
    }

    @Test
    void localStoreRejectsSessionPreMarkedWithUnverifiedProviderFinality() {
        Instant now = Instant.now();
        StreamSession forgedFinal = new StreamSession(
                "tenant-a", "stream-forged-final", "principal-a", StreamKind.AUDIO,
                "provider-a", StreamState.DRAINING, -1, 0, 128, 0,
                null, now, now, null, java.util.Map.of(), 1, "", 0, StreamFinality.FINAL_ACKNOWLEDGED);

        assertThatThrownBy(() -> new LocalMediaRuntimeSupport.StreamStore()
                .create(forgedFinal, "a".repeat(64)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot contain provider outcome state");
    }

    @Test
    void localStoreRejectsNewSessionWithoutConnectionLease() {
        Instant now = Instant.now();
        StreamSession unleased = new StreamSession(
                "tenant-a", "stream-unleased", "principal-a", StreamKind.AUDIO,
                "provider-a", StreamState.OPEN, -1, 0, 128, 0,
                null, now, now, null, java.util.Map.of(), 1);

        assertThatThrownBy(() -> new LocalMediaRuntimeSupport.StreamStore()
                .create(unleased, "a".repeat(64)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("require a connection lease");
    }

    @Test
    void timeoutCancelsProviderWorkPersistsUnknownAndBlocksSequenceReplay() throws Exception {
        var root = Files.createTempDirectory("media-stream-timeout-");
        var provider = new BlockingStreamingProvider();
        var streamStore = new LocalMediaRuntimeSupport.StreamStore();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(
                        true,
                        "local",
                        8093,
                        1_024,
                        64,
                        1_024,
                        Duration.ofMillis(50),
                        1,
                        "",
                        "",
                        true,
                        false,
                        root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                streamStore,
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));

        try {
            var registration = runtime.openStream(new StreamSessionRequest(
                    "tenant-a",
                    "principal-a",
                    "correlation-a",
                    StreamKind.AUDIO,
                    provider.providerId(),
                    128,
                    Duration.ofSeconds(30),
                    java.util.Map.of()));
            var connected = runtime.connectStream(
                    "tenant-a",
                    registration.session().sessionId(),
                    registration.connectionToken());

            assertThatThrownBy(() -> runtime.acceptFrame(new StreamFrame(
                    "tenant-a",
                    connected.sessionId(),
                    registration.connectionToken(),
                    0,
                    "frame".getBytes(StandardCharsets.UTF_8),
                    false,
                    Instant.now())))
                    .isInstanceOf(MediaStreamOutcomeUnknownException.class)
                    .hasMessage("Media stream frame processing outcome is unknown")
                    .hasRootCauseInstanceOf(TimeoutException.class);

            assertThat(provider.cancellation()).isNotNull();
            assertThat(provider.cancellation().cancelled()).isTrue();
            assertThat(provider.future().isCancelled()).isTrue();
            assertThat(provider.future().complete(new StreamAck(0, 5, false))).isFalse();

            var persisted = runtime.stream("tenant-a", connected.sessionId()).orElseThrow();
            assertThat(persisted.lastSequence()).isEqualTo(connected.lastSequence());
            assertThat(persisted.bufferedBytes()).isEqualTo(connected.bufferedBytes());
            assertThat(persisted.version()).isGreaterThan(connected.version());
            assertThat(persisted.state()).isEqualTo(com.ghatana.media.runtime.MediaRuntimeContracts.StreamState.FAILED);
            assertThat(persisted.finality())
                    .isEqualTo(com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality.UNKNOWN);
            assertThat(persisted.inFlightSequence()).isZero();
            assertThat(provider.calls()).isEqualTo(1);
            assertThatThrownBy(() -> runtime.acceptFrame(new StreamFrame(
                    "tenant-a", connected.sessionId(), registration.connectionToken(),
                    0, "frame".getBytes(StandardCharsets.UTF_8), false, Instant.now())))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Media stream is not connected");
            assertThat(provider.calls()).isEqualTo(1);
        } finally {
            runtime.close();
        }
    }

    @Test
    void closeFencesAndCancelsInFlightFrameWithoutAcknowledgingIt() throws Exception {
        var root = Files.createTempDirectory("media-stream-close-cancel-");
        var provider = new CloseBlockingStreamingProvider();
        var streamStore = new LocalMediaRuntimeSupport.StreamStore();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(10), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(), streamStore, null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()), List.of(provider));
        var workers = Executors.newFixedThreadPool(2);
        try {
            var registration = runtime.openStream(new StreamSessionRequest(
                    "tenant-a", "principal-a", "correlation-close-cancel", StreamKind.AUDIO,
                    provider.providerId(), 128, Duration.ofSeconds(30), java.util.Map.of()));
            var connected = runtime.connectStream(
                    "tenant-a", registration.session().sessionId(), registration.connectionToken());
            var frame = new StreamFrame("tenant-a", connected.sessionId(), registration.connectionToken(),
                    0, "unresolved-frame".getBytes(StandardCharsets.UTF_8), false, Instant.now());

            var frameResult = workers.submit(() -> runtime.acceptFrame(frame));
            assertThat(provider.frameStarted().await(2, TimeUnit.SECONDS)).isTrue();
            var closeResult = workers.submit(() -> runtime.closeStream(
                    "tenant-a", connected.sessionId(), registration.connectionToken()));

            assertThat(provider.cancellationObserved().await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(provider.futureCancelled().await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(provider.future().isCancelled()).isTrue();
            assertThatThrownBy(() -> frameResult.get(3, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(MediaStreamOutcomeUnknownException.class);

            StreamSession closed = closeResult.get(3, TimeUnit.SECONDS);
            StreamSession persisted = runtime.stream("tenant-a", connected.sessionId()).orElseThrow();
            assertThat(closed).isEqualTo(persisted);
            assertThat(persisted.state()).isEqualTo(StreamState.FAILED);
            assertThat(persisted.finality()).isEqualTo(StreamFinality.UNKNOWN);
            assertThat(persisted.lastSequence()).isEqualTo(connected.lastSequence());
            assertThat(persisted.bufferedBytes()).isEqualTo(connected.bufferedBytes());
            assertThat(persisted.inFlightSequence()).isZero();
            assertThat(provider.future().complete(new StreamAck(0, 16, false))).isFalse();
            assertThat(provider.calls()).isOne();
            assertThat(provider.closeCalls()).isOne();
            assertThatThrownBy(() -> runtime.acceptFrame(frame))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Media stream is not connected");
            assertThat(provider.calls()).isOne();
            assertThat(runtime.closeStream(
                    "tenant-a", connected.sessionId(), registration.connectionToken())).isEqualTo(persisted);
            assertThat(provider.closeCalls()).isOne();
        } finally {
            workers.shutdownNow();
            runtime.close();
        }
    }

    @Test
    void synchronousFatalProviderFailurePersistsUnknownAndPreservesFatalSignal() throws Exception {
        var root = Files.createTempDirectory("media-stream-fatal-provider-");
        var calls = new AtomicInteger();
        LinkageError fatal = new LinkageError("private native transport detail");
        MediaStreamingProvider provider = new MediaStreamingProvider() {
            @Override public String providerId() { return "fatal-stream-provider"; }
            @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.AUDIO); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 1; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public String processingRegion() { return "local"; }
            @Override public CompletableFuture<StreamAck> accept(StreamContext context, StreamFrame frame) {
                calls.incrementAndGet();
                throw fatal;
            }
        };
        var streamStore = new LocalMediaRuntimeSupport.StreamStore();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                streamStore,
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));
        try {
            var registration = runtime.openStream(new StreamSessionRequest(
                    "tenant-a", "principal-a", "correlation-fatal", StreamKind.AUDIO,
                    provider.providerId(), 128, Duration.ofSeconds(30), java.util.Map.of()));
            var connected = runtime.connectStream(
                    "tenant-a", registration.session().sessionId(), registration.connectionToken());
            StreamFrame frame = new StreamFrame(
                    "tenant-a", connected.sessionId(), registration.connectionToken(), 0,
                    new byte[] {1, 2, 3}, false, Instant.now());

            assertThatThrownBy(() -> runtime.acceptFrame(frame)).isSameAs(fatal);

            StreamSession persisted = runtime.stream("tenant-a", connected.sessionId()).orElseThrow();
            assertThat(persisted.lastSequence()).isEqualTo(connected.lastSequence());
            assertThat(persisted.finality()).isEqualTo(StreamFinality.UNKNOWN);
            assertThat(persisted.state()).isEqualTo(StreamState.FAILED);
            assertThat(persisted.inFlightSequence()).isZero();
            assertThat(calls).hasValue(1);
            assertThatThrownBy(() -> runtime.acceptFrame(frame))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Media stream is not connected");
            assertThat(calls).hasValue(1);
        } finally {
            runtime.close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void providerAcknowledgementWithoutExactCommittedBindingRemainsUnknown(boolean wrongLease) throws Exception {
        var root = Files.createTempDirectory("media-stream-unconfirmed-ack-");
        var provider = new BlockingStreamingProvider();
        provider.future().complete(new StreamAck(0, 3, false));
        var streamStore = spy(new LocalMediaRuntimeSupport.StreamStore());
        doAnswer(call -> {
            call.<Runnable>getArgument(8).run();
            StreamSession reserved = call.getArgument(0);
            if (!wrongLease) return reserved;
            return new StreamSession(reserved.tenantId(), reserved.sessionId(), reserved.principalId(),
                    reserved.streamKind(), reserved.providerId(), reserved.state(), 0, 3,
                    reserved.maximumBufferedBytes(), reserved.reconnectCount(), reserved.leaseExpiresAt().plusSeconds(30),
                    reserved.createdAt(), Instant.now(), reserved.closedAt(), reserved.metadata(), reserved.version() + 1,
                    reserved.sequenceTokenHash(), reserved.acknowledgementRevision() + 1, reserved.finality(),
                    null, "", reserved.sourceVersion(), reserved.sourceCursor(), reserved.sourcePresentationTime(),
                    reserved.clockDomainRef(), reserved.sourceRef(), reserved.sequenceStart());
        }).when(streamStore).recordFrame(
                isA(StreamSession.class), eq(0L), anyLong(), eq(false), isNull(), isNull(), isNull(),
                org.mockito.ArgumentMatchers.any(), isA(Runnable.class));
        try (var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(), streamStore, null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()), List.of(provider))) {
            var registration = runtime.openStream(new StreamSessionRequest(
                    "tenant-a", "principal-a", "correlation-unconfirmed", StreamKind.AUDIO,
                    provider.providerId(), 128, Duration.ofSeconds(30), java.util.Map.of()));
            var connected = runtime.connectStream(
                    "tenant-a", registration.session().sessionId(), registration.connectionToken());
            var frame = new StreamFrame("tenant-a", connected.sessionId(), registration.connectionToken(),
                    0, new byte[] {1, 2, 3}, false, Instant.now());

            assertThatThrownBy(() -> runtime.acceptFrame(frame))
                    .isInstanceOf(MediaStreamOutcomeUnknownException.class)
                    .hasRootCauseMessage("Media stream store did not confirm the exact frame acknowledgement");
            var observed = runtime.stream("tenant-a", connected.sessionId()).orElseThrow();
            assertThat(observed.lastSequence()).isEqualTo(connected.lastSequence());
            assertThat(observed.inFlightSequence()).isZero();
            assertThat(observed.finality()).isEqualTo(StreamFinality.UNKNOWN);
            assertThatThrownBy(() -> runtime.acceptFrame(frame)).isInstanceOf(IllegalStateException.class);
            assertThat(provider.calls()).isOne();
        }
    }

    private static final class BlockingStreamingProvider implements MediaStreamingProvider {
        private final CompletableFuture<StreamAck> future = new CompletableFuture<>();
        private final AtomicReference<Cancellation> cancellation = new AtomicReference<>();
        private final AtomicInteger calls = new AtomicInteger();

        @Override public String providerId() { return "blocking-stream-provider"; }
        @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.AUDIO); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }

        @Override
        public CompletableFuture<StreamAck> accept(StreamContext context, StreamFrame frame) {
            calls.incrementAndGet();
            cancellation.set(context.cancellation());
            return future;
        }

        Cancellation cancellation() { return cancellation.get(); }
        CompletableFuture<StreamAck> future() { return future; }
        int calls() { return calls.get(); }
    }

    private static final class CloseBlockingStreamingProvider implements MediaStreamingProvider {
        private final CompletableFuture<StreamAck> future = new CompletableFuture<>();
        private final CountDownLatch frameStarted = new CountDownLatch(1);
        private final CountDownLatch cancellationObserved = new CountDownLatch(1);
        private final CountDownLatch futureCancelled = new CountDownLatch(1);
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicInteger closeCalls = new AtomicInteger();

        @Override public String providerId() { return "close-blocking-stream-provider"; }
        @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.AUDIO); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }

        @Override
        public CompletableFuture<StreamAck> accept(StreamContext context, StreamFrame frame) {
            calls.incrementAndGet();
            context.cancellation().onCancel(cancellationObserved::countDown);
            future.whenComplete((ack, failure) -> {
                if (future.isCancelled()) futureCancelled.countDown();
            });
            frameStarted.countDown();
            return future;
        }

        @Override
        public void closeSession(StreamContext context) {
            closeCalls.incrementAndGet();
        }

        CountDownLatch frameStarted() { return frameStarted; }
        CountDownLatch cancellationObserved() { return cancellationObserved; }
        CountDownLatch futureCancelled() { return futureCancelled; }
        CompletableFuture<StreamAck> future() { return future; }
        int calls() { return calls.get(); }
        int closeCalls() { return closeCalls.get(); }
    }
}
