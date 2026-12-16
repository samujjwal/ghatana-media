package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaRuntimeContracts.AutomationRisk;
import com.ghatana.media.runtime.MediaRuntimeContracts.BiometricSensitivity;
import com.ghatana.media.runtime.MediaRuntimeContracts.Cancellation;
import com.ghatana.media.runtime.MediaRuntimeContracts.ConsentDecision;
import com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrameModality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Proves provider-session close fencing for external Media streaming. */
class HttpMediaStreamingCloseFenceTest {
    private HttpServer server;
    private ExecutorService executor;
    private final AtomicReference<String> observedFrameModality = new AtomicReference<>();

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
        if (executor != null) executor.shutdownNow();
    }

    @Test
    void closeThatWinsRejectsLaterFrameEvenFromStaleContext() throws Exception {
        AtomicInteger frameCalls = new AtomicInteger();
        AtomicInteger closeCalls = new AtomicInteger();
        startServer(frameCalls, closeCalls, null, null);
        HttpMediaStreamingProvider provider = provider();

        provider.closeSession(context("session-a", new Cancellation()));

        assertThatThrownBy(() -> provider.accept(
                        context("session-a", new Cancellation()), frame("session-a", 0)).join())
                .satisfies(failure -> assertThat(root(failure))
                        .isInstanceOf(CancellationException.class));
        assertThat(frameCalls).hasValue(0);
        assertThat(closeCalls).hasValue(1);
    }

    @Test
    void unconfiguredProviderCannotReportSuccessfulClose() {
        var unavailable = new HttpMediaStreamingProvider(Map.of());
        assertThatThrownBy(() -> unavailable.closeSession(context("session-a", new Cancellation())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not configured");
    }

    @Test
    void acceptedCloseIsNotACompletedCloseAcknowledgement() throws Exception {
        var frameCalls = new AtomicInteger();
        var closeCalls = new AtomicInteger();
        var closeStatus = new AtomicInteger(202);
        startServer(frameCalls, closeCalls, null, null, "{}", closeStatus::get);
        var provider = provider();
        assertThatThrownBy(() -> provider.closeSession(context("session-a", new Cancellation())))
                .isInstanceOf(IllegalStateException.class)
                .satisfies(failure -> assertThat(root(failure)).hasMessageContaining("not confirmed by status 202"));
        assertThat(closeCalls).hasValue(1);

        closeStatus.set(200);
        provider.closeSession(context("session-b", new Cancellation()));
        assertThat(closeCalls).hasValue(2);
        assertThat(frameCalls).hasValue(0);
    }

    @Test
    void explicitCloseAcknowledgmentRequiresExactAttemptAndFinality() throws Exception {
        var request = new AtomicReference<String>();
        var response = new AtomicReference<String>();
        var status = new AtomicInteger(200);
        String valid = """
                {"protocol":"media.stream.close.ack.v1","tenantId":"tenant-a","sessionId":"session-a",
                 "providerId":"http-media-streaming","sessionVersion":1,"attemptId":"close-1",
                 "finality":"FINAL_ACKNOWLEDGED"}
                """;
        response.set(valid);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/streams/session-a/close", exchange -> {
            request.set(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            respond(exchange, status.get(), response.get());
        });
        server.start();
        var context = context("session-a", new Cancellation());
        assertThat(provider().closeSessionAcknowledged(context)).isEmpty();
        assertThat(request.get()).isEqualTo("{}");
        var provider = new HttpMediaStreamingProvider(Map.of(
                "MEDIA_HTTP_PROVIDER_ENDPOINT", endpoint(), "MEDIA_HTTP_PROVIDER_REGION", "us-west-2",
                "MEDIA_HTTP_PROVIDER_DATA_RETENTION", "NONE",
                "MEDIA_HTTP_PROVIDER_STREAM_CLOSE_ACK_V1_ENABLED", "true"));
        var ack = provider.closeSessionAcknowledged(context).orElseThrow();
        assertThat(ack.matches(context.session())).isTrue();
        assertThat(request.get()).contains("\"attemptId\":\"close-1\"", "\"sessionVersion\":1");
        for (String invalid : new String[] {"{}", valid + "{}", valid.replace("\"tenantId\":", "\"tenantId\":\"tenant-a\",\"tenantId\":"),
                valid.replace("session-a", "session-b"),
                valid.replace("tenant-a", "tenant-b"), valid.replace("close-1", "close-2"),
                valid.replace("FINAL_ACKNOWLEDGED", "UNKNOWN"), valid.replace("\"sessionVersion\":1", "\"sessionVersion\":2")}) {
            response.set(invalid);
            assertThatThrownBy(() -> provider.closeSessionAcknowledged(context)).isInstanceOf(IllegalStateException.class);
        }
        status.set(204);
        assertThatThrownBy(() -> provider.closeSessionAcknowledged(context)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void acceptsOnlyCompleteTypedBoundedAcknowledgement() throws Exception {
        AtomicInteger frameCalls = new AtomicInteger();
        AtomicInteger closeCalls = new AtomicInteger();
        startServer(frameCalls, closeCalls, null, null,
                "{\"acceptedSequence\":0,\"bufferedBytes\":3,\"backpressured\":true}");
        var ack = provider().accept(context("session-a", new Cancellation()), frame("session-a", 0)).join();
        assertThat(ack.acceptedSequence()).isZero();
        assertThat(ack.bufferedBytes()).isEqualTo(3);
        assertThat(ack.backpressured()).isTrue();
        assertThat(observedFrameModality.get()).isNull();
    }

    @Test
    void forwardsModalityHeaderOnlyForTaggedCanonicalFrames() throws Exception {
        AtomicInteger frameCalls = new AtomicInteger();
        AtomicInteger closeCalls = new AtomicInteger();
        startServer(frameCalls, closeCalls, null, null,
                "{\"acceptedSequence\":0,\"bufferedBytes\":3,\"backpressured\":false}");

        provider().accept(context("session-a", new Cancellation(), StreamKind.MULTIMODAL),
                taggedVideoFrame("session-a", 0)).join();

        assertThat(frameCalls).hasValue(1);
        assertThat(observedFrameModality.get()).isEqualTo("VIDEO");
    }

    @Test
    void malformedAcknowledgementsFailAfterDispatchWithoutAnAck() throws Exception {
        for (String body : new String[] {
                "{}",
                "[]",
                "{\"acceptedSequence\":\"0\",\"bufferedBytes\":3,\"backpressured\":false}",
                "{\"acceptedSequence\":0.0,\"bufferedBytes\":3,\"backpressured\":false}",
                "{\"acceptedSequence\":1,\"bufferedBytes\":3,\"backpressured\":false}",
                "{\"acceptedSequence\":0,\"bufferedBytes\":-1,\"backpressured\":false}",
                "{\"acceptedSequence\":0,\"bufferedBytes\":1025,\"backpressured\":false}",
                "{\"acceptedSequence\":0,\"bufferedBytes\":3,\"backpressured\":0}"
        }) {
            AtomicInteger frameCalls = new AtomicInteger();
            AtomicInteger closeCalls = new AtomicInteger();
            startServer(frameCalls, closeCalls, null, null, body);
            var future = provider().accept(context("session-a", new Cancellation()), frame("session-a", 0));
            assertThatThrownBy(future::join).isInstanceOf(java.util.concurrent.CompletionException.class);
            assertThat(frameCalls).hasValue(1);
            server.stop(0);
            server = null;
            executor.shutdownNow();
            executor = null;
        }
    }

    @Test
    void closeCancelsFrameThatWasAlreadyDispatched() throws Exception {
        AtomicInteger frameCalls = new AtomicInteger();
        AtomicInteger closeCalls = new AtomicInteger();
        CountDownLatch frameStarted = new CountDownLatch(1);
        CountDownLatch releaseFrame = new CountDownLatch(1);
        startServer(frameCalls, closeCalls, frameStarted, releaseFrame);
        HttpMediaStreamingProvider provider = provider();
        StreamContext context = context("session-b", new Cancellation());

        var future = provider.accept(context, frame("session-b", 0));
        assertThat(frameStarted.await(2, TimeUnit.SECONDS)).isTrue();

        provider.closeSession(context);
        releaseFrame.countDown();

        assertThatThrownBy(future::join)
                .satisfies(failure -> assertThat(root(failure))
                        .isInstanceOf(CancellationException.class));
        assertThat(frameCalls).hasValue(1);
        assertThat(closeCalls).hasValue(1);
    }

    private HttpMediaStreamingProvider provider() {
        return new HttpMediaStreamingProvider(Map.of(
                "MEDIA_HTTP_PROVIDER_ENDPOINT", endpoint(),
                "MEDIA_HTTP_PROVIDER_REGION", "us-west-2",
                "MEDIA_HTTP_PROVIDER_DATA_RETENTION", "NONE",
                "MEDIA_HTTP_PROVIDER_TIMEOUT_MS", "2000",
                "MEDIA_HTTP_PROVIDER_MAX_RESPONSE_BYTES", "4096"));
    }

    private StreamContext context(String sessionId, Cancellation cancellation) {
        return context(sessionId, cancellation, StreamKind.VIDEO);
    }

    private StreamContext context(String sessionId, Cancellation cancellation, StreamKind streamKind) {
        Instant now = Instant.now();
        MediaGovernanceContext governance = new MediaGovernanceContext(
                "consent-a",
                "streaming",
                DataClassification.CONFIDENTIAL,
                "us",
                Set.of("us-west-2"),
                true,
                "delete-after-stream",
                false,
                false,
                "",
                BiometricSensitivity.NONE,
                AutomationRisk.ASSISTIVE);
        StreamSession session = new StreamSession(
                "tenant-a",
                sessionId,
                "principal-a",
                streamKind,
                "http-media-streaming",
                StreamState.CONNECTED,
                -1,
                0,
                1024,
                0,
                now.plusSeconds(30),
                now,
                now,
                null,
                Map.of(),
                1);
        ConsentDecision consent = new ConsentDecision(
                true,
                "consent-authority",
                "consent-a",
                now,
                now.plusSeconds(3600),
                Set.of("streaming"),
                Set.of("us-west-2"),
                true,
                false);
        return new StreamContext(session, cancellation, consent, governance);
    }

    private StreamFrame frame(String sessionId, long sequence) {
        return new StreamFrame(
                "tenant-a",
                sessionId,
                "connection-token",
                sequence,
                new byte[] {1, 2, 3},
                false,
                Instant.now());
    }

    private StreamFrame taggedVideoFrame(String sessionId, long sequence) {
        return new StreamFrame(
                "tenant-a", sessionId, "connection-token", sequence, new byte[] {1, 2, 3}, false,
                Instant.now(), null, null, null, StreamFrameModality.VIDEO);
    }

    private void startServer(
            AtomicInteger frameCalls,
            AtomicInteger closeCalls,
            CountDownLatch frameStarted,
            CountDownLatch releaseFrame) throws IOException {
        startServer(frameCalls, closeCalls, frameStarted, releaseFrame,
                "{\"acceptedSequence\":0,\"bufferedBytes\":3,\"backpressured\":false}");
    }

    private void startServer(
            AtomicInteger frameCalls,
            AtomicInteger closeCalls,
            CountDownLatch frameStarted,
            CountDownLatch releaseFrame,
            String frameResponse) throws IOException {
        startServer(frameCalls, closeCalls, frameStarted, releaseFrame, frameResponse, () -> 204);
    }

    private void startServer(
            AtomicInteger frameCalls,
            AtomicInteger closeCalls,
            CountDownLatch frameStarted,
            CountDownLatch releaseFrame,
            String frameResponse,
            java.util.function.IntSupplier closeStatus) throws IOException {
        observedFrameModality.set(null);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/v1/streams/session-a/frames/0", exchange -> {
            frameCalls.incrementAndGet();
            observedFrameModality.set(exchange.getRequestHeaders().getFirst("X-Stream-Modality"));
            respond(exchange, 200, frameResponse);
        });
        server.createContext("/v1/streams/session-a/close", exchange -> {
            closeCalls.incrementAndGet();
            respond(exchange, closeStatus.getAsInt(), "");
        });
        server.createContext("/v1/streams/session-b/frames/0", exchange -> {
            frameCalls.incrementAndGet();
            if (frameStarted != null) frameStarted.countDown();
            if (releaseFrame != null) {
                try {
                    releaseFrame.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            respond(exchange, 200, "{\"acceptedSequence\":0,\"bufferedBytes\":3,\"backpressured\":false}");
        });
        server.createContext("/v1/streams/session-b/close", exchange -> {
            closeCalls.incrementAndGet();
            respond(exchange, closeStatus.getAsInt(), "");
        });
        server.start();
    }

    private String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        long responseLength = status == 204 ? -1L : bytes.length;
        exchange.sendResponseHeaders(status, responseLength);
        if (responseLength < 0) {
            exchange.close();
            return;
        }
        try (var output = exchange.getResponseBody()) {
            if (bytes.length > 0) output.write(bytes);
        } catch (IOException ignored) {
            // Active frame requests may be cancelled while the test server is responding.
        }
    }

    private static Throwable root(Throwable failure) {
        Throwable current = failure;
        while (current.getCause() != null) {
            Throwable cause = current.getCause();
            if (cause.equals(current)) {
                break;
            }
            current = cause;
        }
        return current;
    }
}
