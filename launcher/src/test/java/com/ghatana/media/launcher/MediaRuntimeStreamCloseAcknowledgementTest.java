package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.AcknowledgingMediaStreamingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamAck;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamCloseAcknowledgement;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.ghatana.media.runtime.MediaStreamOutcomeUnknownException;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaRuntimeStreamCloseAcknowledgementTest {
    @Test void onlyExactProviderAcknowledgmentPersistsFinality() throws Exception {
        for (String response : List.of("ack", "legacy", "wrong")) {
            var root = Files.createTempDirectory("media-stream-close-ack-");
            var provider = new Provider(response);
            try (var runtime = new MediaRuntime(
                    new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                            Duration.ofSeconds(2), 1, "", "", true, false, root),
                    new LocalMediaRuntimeSupport.FileArtifactStore(root), new LocalMediaRuntimeSupport.JobStore(),
                    new LocalMediaRuntimeSupport.StreamStore(), null,
                    List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()), List.of(provider))) {
                var registration = runtime.openStream(new StreamSessionRequest("tenant-a", "principal-a", "correlation",
                        StreamKind.AUDIO, provider.providerId(), 128, Duration.ofSeconds(30), Map.of()));
                var session = runtime.connectStream("tenant-a", registration.session().sessionId(), registration.connectionToken());
                if (response.equals("wrong")) {
                    assertThatThrownBy(() -> runtime.closeStream("tenant-a", session.sessionId(), registration.connectionToken()))
                            .isInstanceOf(MediaStreamOutcomeUnknownException.class);
                    assertThat(runtime.stream("tenant-a", session.sessionId()).orElseThrow().state()).isEqualTo(StreamState.FAILED);
                } else {
                    var closed = runtime.closeStream("tenant-a", session.sessionId(), registration.connectionToken());
                    assertThat(closed.state()).isEqualTo(StreamState.CLOSED);
                    assertThat(closed.finality()).isEqualTo(response.equals("ack")
                            ? StreamFinality.FINAL_ACKNOWLEDGED : StreamFinality.UNKNOWN);
                    assertThat(runtime.closeStream("tenant-a", session.sessionId(), registration.connectionToken())).isEqualTo(closed);
                }
                assertThat(provider.calls).hasValue(1);
            }
        }
    }

    private static final class Provider implements AcknowledgingMediaStreamingProvider {
        private final String response;
        private final AtomicInteger calls = new AtomicInteger();
        private Provider(String response) { this.response = response; }
        @Override public String providerId() { return "fixture"; }
        @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.AUDIO); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }
        @Override public CompletableFuture<StreamAck> accept(StreamContext context, StreamFrame frame) {
            throw new UnsupportedOperationException();
        }
        @Override public Optional<StreamCloseAcknowledgement> closeSessionAcknowledged(StreamContext context) {
            calls.incrementAndGet();
            var session = context.session();
            return response.equals("legacy") ? Optional.empty() : Optional.of(new StreamCloseAcknowledgement(
                    session.tenantId(), session.sessionId(), providerId(), session.version() + (response.equals("wrong") ? 1 : 0)));
        }
    }
}
