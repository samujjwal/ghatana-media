package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.audio.streaming.GrpcAudioSourceCapture;
import com.ghatana.media.runtime.MediaRuntimeContracts;
import com.ghatana.media.runtime.MediaRuntimeContracts.CanonicalStreamSessionOpenRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamAck;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionRequest;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class MediaRuntimeGrpcAudioSourceCaptureTest {

    @Test
    void captureUsesCurrentCanonicalSessionTupleAndPersistsAuthorizedCheckpoint() throws Exception {
        var root = Files.createTempDirectory("media-runtime-grpc-audio-capture-");
        var provider = new LocalAudioProvider();
        var runtime = runtime(root, provider);
        var source = new AuthorizedSource(false);
        try {
            var registration = openCanonical(runtime, provider);
            runtime.connectStream("tenant-capture", registration.session().sessionId(), registration.connectionToken());

            var result = runtime.captureAudioSource(
                    "tenant-capture", "principal-capture", registration.session().sessionId(),
                    registration.connectionToken(), "artifact-audio@v9", source);

            assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.ACCEPTED);
            assertThat(result.acknowledgedFrames()).isEqualTo(1);
            assertThat(source.request).isNotNull();
            assertThat(source.request.get().streamId()).isEqualTo(registration.session().sessionId());
            assertThat(source.request.get().sourceRef()).isEqualTo("capture://device-7/session@v4");
            assertThat(source.request.get().sourceVersion()).isEqualTo("artifact-audio@v9");
            assertThat(source.request.get().sequenceStart()).isEqualTo(8);
            assertThat(source.request.get().clockDomainRef()).isEqualTo("device-clock-v2");

            var persisted = runtime.stream("tenant-capture", "principal-capture", registration.session().sessionId())
                    .orElseThrow();
            assertThat(persisted.lastSequence()).isEqualTo(8);
            assertThat(persisted.sourceRef()).isEqualTo("capture://device-7/session@v4");
            assertThat(persisted.sequenceStart()).isEqualTo(8);
            assertThat(persisted.clockDomainRef()).isEqualTo("device-clock-v2");
            assertThat(persisted.sourceVersion()).isEqualTo("artifact-audio@v9");
            assertThat(persisted.sourceCursor()).isEqualTo(0L);
            assertThat(provider.calls()).isEqualTo(1);
        } finally {
            runtime.close();
        }
    }

    @Test
    void mismatchedSourceClockReadbackStopsBeforeFetchingOrOfferingAudio() throws Exception {
        var root = Files.createTempDirectory("media-runtime-grpc-audio-clock-mismatch-");
        var provider = new LocalAudioProvider();
        var runtime = runtime(root, provider);
        var source = new AuthorizedSource(true);
        try {
            var registration = openCanonical(runtime, provider);
            runtime.connectStream("tenant-capture", registration.session().sessionId(), registration.connectionToken());
            var result = runtime.captureAudioSource(
                    "tenant-capture", "principal-capture", registration.session().sessionId(),
                    registration.connectionToken(), "artifact-audio@v9", source);

            assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.UNKNOWN);
            assertThat(source.readbacks()).isEqualTo(1);
            assertThat(source.batches()).isZero();
            assertThat(provider.calls()).isZero();
            var unchanged = runtime.stream(
                    "tenant-capture", "principal-capture", registration.session().sessionId()).orElseThrow();
            assertThat(unchanged.lastSequence()).isEqualTo(7);
            assertThat(unchanged.sourceVersion()).isNull();
            assertThat(unchanged.sourceCursor()).isNull();
        } finally {
            runtime.close();
        }
    }

    @Test
    void bindRejectsCallerVersionThatContradictsPersistedSourceCheckpoint() throws Exception {
        var root = Files.createTempDirectory("media-runtime-grpc-audio-version-mismatch-");
        var provider = new LocalAudioProvider();
        var runtime = runtime(root, provider);
        var source = new AuthorizedSource(false);
        try {
            var registration = openCanonical(runtime, provider);
            runtime.connectStream("tenant-capture", registration.session().sessionId(), registration.connectionToken());
            assertThat(runtime.captureAudioSource(
                    "tenant-capture", "principal-capture", registration.session().sessionId(),
                    registration.connectionToken(), "artifact-audio@v9", source).disposition())
                    .isEqualTo(GrpcAudioSourceCapture.Disposition.ACCEPTED);

            assertThatThrownBy(() -> runtime.captureAudioSource(
                    "tenant-capture", "principal-capture", registration.session().sessionId(),
                    registration.connectionToken(), "artifact-audio@v10", source))
                    .isInstanceOf(SecurityException.class)
                    .hasMessageContaining("canonical Media checkpoint");
            assertThat(provider.calls()).isEqualTo(1);
        } finally {
            runtime.close();
        }
    }

    @Test
    void sourceRevokedDuringProviderCallLeavesUnknownReservationAndPreventsReplay() throws Exception {
        var provider = new LocalAudioProvider();
        var source = new AuthorizedSource(false);
        provider.onAccept = () -> source.revoked = true;
        try (var runtime = runtime(Files.createTempDirectory("capture-revoke-"), provider)) {
            var registration = openCanonical(runtime, provider);
            String session = registration.session().sessionId();
            runtime.connectStream("tenant-capture", session, registration.connectionToken());
            var result = runtime.captureAudioSource("tenant-capture", "principal-capture", session,
                    registration.connectionToken(), "artifact-audio@v9", source);
            assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.OUTCOME_UNKNOWN);
            var stored = runtime.stream("tenant-capture", "principal-capture", session).orElseThrow();
            assertThat(stored.lastSequence()).isEqualTo(7);
            assertThat(stored.sourceCursor()).isNull();
            assertThatThrownBy(() -> runtime.captureAudioSource("tenant-capture", "principal-capture", session,
                    registration.connectionToken(), "artifact-audio@v9", source))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(provider.calls()).isEqualTo(1);
        }
    }

    private static MediaRuntime runtime(java.nio.file.Path root, LocalAudioProvider provider) {
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()), List.of(provider));
    }

    private static MediaRuntimeContracts.StreamSessionRegistration openCanonical(
            MediaRuntime runtime, LocalAudioProvider provider) {
        var sessionRequest = new StreamSessionRequest(
                "tenant-capture", "principal-capture", "capture-source-test", StreamKind.AUDIO,
                provider.providerId(), 128, Duration.ofSeconds(30), java.util.Map.of(),
                new MediaGovernanceContext("consent-capture", "media.stream.audio.capture",
                        "local", Set.of("local"), false, false), "device-clock-v2");
        return runtime.openCanonicalStreamSession(
                new CanonicalStreamSessionOpenRequest(
                        sessionRequest, "capture://device-7/session@v4", 8),
                new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                        "tenant-capture", "principal-capture", Instant.now()),
                "workspace-capture");
    }

    private static final class AuthorizedSource implements GrpcAudioSourceCapture.AuthenticatedGrpcSource {
        private final boolean wrongClock;
        private volatile boolean revoked;
        private final AtomicReference<GrpcAudioSourceCapture.Request> request = new AtomicReference<>();
        private final AtomicInteger readbacks = new AtomicInteger();
        private final AtomicInteger batches = new AtomicInteger();
        private volatile long authorizedCursor;
        private volatile long authorizedSequence;

        private AuthorizedSource(boolean wrongClock) {
            this.wrongClock = wrongClock;
        }

        @Override
        public GrpcAudioSourceCapture.Readback readback(
                GrpcAudioSourceCapture.Request request, long requestedSourceCursor, long requestedMediaSequence) {
            this.request.set(request);
            readbacks.incrementAndGet();
            authorizedCursor = requestedSourceCursor < 0 ? 0 : requestedSourceCursor;
            authorizedSequence = requestedMediaSequence;
            if (revoked) {
                return new GrpcAudioSourceCapture.Readback(GrpcAudioSourceCapture.Authorization.REVOKED,
                        null, authorizedCursor, authorizedSequence);
            }
            return new GrpcAudioSourceCapture.Readback(
                    GrpcAudioSourceCapture.Authorization.AUTHORIZED,
                    request.sourceVersion(), authorizedCursor, requestedMediaSequence,
                    request.streamId(), request.sourceRef(), request.sequenceStart(),
                    wrongClock ? "different-device-clock" : request.clockDomainRef());
        }

        @Override
        public GrpcAudioSourceCapture.Batch readBatch(
                GrpcAudioSourceCapture.Request request,
                GrpcAudioSourceCapture.Readback admittedReadback,
                int maxFrames,
                long maxBytes) {
            batches.incrementAndGet();
            return new GrpcAudioSourceCapture.Batch(List.of(new GrpcAudioSourceCapture.SourceFrame(
                    request.sourceVersion(), authorizedCursor, Math.toIntExact(authorizedSequence),
                    1_234L, new byte[] {1, 2, 3}, request.streamId(), request.sourceRef(),
                    request.sequenceStart(), request.clockDomainRef())), false);
        }

        private int readbacks() { return readbacks.get(); }
        private int batches() { return batches.get(); }
    }

    private static final class LocalAudioProvider implements MediaStreamingProvider {
        private final AtomicInteger calls = new AtomicInteger();
        private Runnable onAccept = () -> {};

        @Override public String providerId() { return "local-audio-capture-test"; }
        @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.AUDIO); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }

        @Override
        public CompletableFuture<StreamAck> accept(
                StreamContext context, com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame frame) {
            calls.incrementAndGet();
            onAccept.run();
            return CompletableFuture.completedFuture(
                    new StreamAck(frame.sequence(), frame.payload().length, false));
        }

        private int calls() { return calls.get(); }
    }
}
