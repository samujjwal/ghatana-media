package com.ghatana.media.launcher;

import com.ghatana.media.production.delivery.DeliveryOperationStore;
import com.ghatana.media.production.delivery.MediaDeliveryEngine;
import com.ghatana.media.production.delivery.InMemoryDeliveryOperationStore;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaDevHttpReceiverDestinationTest {
    private static MediaDevHttpReceiverDestination destination(String url) {
        return new MediaDevHttpReceiverDestination(URI.create(url), "receiver-1", "credential", "0123456789abcdef-key".getBytes(),
                Set.of("tenant-a"), Duration.ofSeconds(1), new InMemoryDeliveryOperationStore());
    }

    @Test
    void onlyABareLoopbackHttpOriginIsAccepted() {
        assertThat(destination("http://127.0.0.1:9").permits("tenant-a")).isTrue();
        assertThat(destination("http://127.0.0.1:9").permits("tenant-b")).isFalse();
        for (String refused : new String[] {"http://10.1.2.3:9", "https://127.0.0.1:9", "http://user@127.0.0.1:9",
                "http://127.0.0.1:9/path", "http://127.0.0.1:9?x=1", "http://example.invalid:9"}) {
            assertThatThrownBy(() -> destination(refused)).as(refused).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void composeIsAbsentWithoutAUrlAndFailsClosedWhenMisconfigured() {
        var store = new InMemoryDeliveryOperationStore();
        assertThat(MediaDevHttpReceiverDestination.compose(Map.of(), store)).isNull();
        assertThatThrownBy(() -> MediaDevHttpReceiverDestination.compose(
                Map.of(MediaDevHttpReceiverDestination.URL_ENV, "http://127.0.0.1:9"), store))
                .as("credential reference is mandatory").isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> MediaDevHttpReceiverDestination.compose(Map.of(
                MediaDevHttpReceiverDestination.URL_ENV, "http://127.0.0.1:9",
                MediaDevHttpReceiverDestination.CREDENTIAL_REFERENCE_ENV, "secret:env:C",
                MediaDevHttpReceiverDestination.ACK_KEY_REFERENCE_ENV, "secret:env:K",
                MediaDevHttpReceiverDestination.IDENTITY_ENV, "receiver-1", "C", "credential", "K", "0123456789abcdef-key"), store))
                .as("the permitted tenants must be listed").hasMessageContaining("TENANTS");
    }

    @Test
    void signedCompleteStatusCannotVerifyAnIncompleteObject() throws Exception {
        byte[] bytes = {1, 2, 3};
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        AtomicLong received = new AtomicLong(2);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/objects/", exchange -> {
            String key = exchange.getRequestURI().getPath().substring("/v1/objects/".length());
            String nonce = exchange.getRequestHeaders().getFirst("X-Ack-Nonce");
            byte[] response = """
                    {"identity":"receiver-1","destinationId":"%s","objectKey":"%s","kind":"STATUS",
                     "nonce":"%s","state":"COMPLETE","receivedBytes":%d,"size":3,"sha256":"%s","ackId":"ack-1"}
                    """.formatted(MediaDevHttpReceiverDestination.DESTINATION_ID, key, nonce, received.get(), digest)
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("X-Ack-Signature", signature(response));
            exchange.sendResponseHeaders(200, response.length);
            try (var body = exchange.getResponseBody()) { body.write(response); }
        });
        server.start();
        try {
            var receiver = destination("http://127.0.0.1:" + server.getAddress().getPort());
            var artifact = new MediaDeliveryEngine.Artifact("tenant-a", "artifact-a", "version-a", "sha256:" + digest, bytes);
            var request = new MediaDeliveryEngine.ExportRequest("tenant-a", "owner", "request-a", artifact,
                    MediaDevHttpReceiverDestination.DESTINATION_ID);
            assertThat(receiver.inspect(request).finding())
                    .isEqualTo(MediaDevHttpReceiverDestination.Finding.DESTINATION_REJECTED);
            received.set(bytes.length);
            assertThat(receiver.inspect(request).finding())
                    .isEqualTo(MediaDevHttpReceiverDestination.Finding.ACK_VERIFIED);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void signedPartAndPartialStatusRequireExactOffsetsBeforeAcknowledgingProgress() throws Exception {
        byte[] bytes = {1, 2, 3};
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        AtomicReference<String> fields = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/objects/", exchange -> {
            boolean part = "PUT".equals(exchange.getRequestMethod());
            String path = exchange.getRequestURI().getPath().substring("/v1/objects/".length());
            String key = part ? path.substring(0, path.length() - "/parts".length()) : path;
            exchange.getRequestBody().close();
            byte[] response = """
                    {"identity":"receiver-1","destinationId":"%s","objectKey":"%s","kind":"%s","nonce":"%s",%s}
                    """.formatted(MediaDevHttpReceiverDestination.DESTINATION_ID, key, part ? "PART" : "STATUS",
                    exchange.getRequestHeaders().getFirst("X-Ack-Nonce"), fields.get()).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("X-Ack-Signature", signature(response));
            exchange.sendResponseHeaders(200, response.length);
            try (var body = exchange.getResponseBody()) { body.write(response); }
        });
        server.start();
        try {
            var store = new InMemoryDeliveryOperationStore();
            var receiver = new MediaDevHttpReceiverDestination(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "receiver-1", "credential",
                    "0123456789abcdef-key".getBytes(StandardCharsets.UTF_8), Set.of("tenant-a"), Duration.ofSeconds(3), store);
            var artifact = new MediaDeliveryEngine.Artifact("tenant-a", "artifact-a", "version-a", "sha256:" + digest, bytes);
            var request = new MediaDeliveryEngine.ExportRequest("tenant-a", "owner", "request-a", artifact,
                    MediaDevHttpReceiverDestination.DESTINATION_ID);
            var operation = new DeliveryOperationStore.Operation(request.tenantId(), request.principalId(), request.requestId(),
                    artifact.artifactId(), artifact.versionRef(), artifact.digest(), request.destinationRef(),
                    "test-fingerprint", MediaDeliveryEngine.Status.QUEUED, 0, null);
            assertThat(store.insertIfAbsent(operation)).isTrue();
            var claim = store.acquireDispatchClaim(operation, "dispatcher", Duration.ofMinutes(1)).orElseThrow();
            var authorization = new MediaDeliveryEngine.TransferAuthorization("authorization", request.tenantId(),
                    request.principalId(), request.requestId(), artifact.artifactId(), artifact.versionRef(),
                    artifact.digest(), request.destinationRef(), Instant.now().plusSeconds(60));

            for (String ack : List.of(
                    "\"offset\":\"0\",\"nextOffset\":3,\"ackId\":\"part-1\"",
                    "\"offset\":0,\"nextOffset\":3.5,\"ackId\":\"part-1\"",
                    "\"offset\":0,\"nextOffset\":3",
                    "\"offset\":0,\"nextOffset\":3,\"ackId\":\" \"")) {
                fields.set(ack + ",\"partSha256\":\"" + digest + "\"");
                assertThatThrownBy(() -> receiver.sendChunk(request, 0, bytes, artifact.digest(), authorization, claim))
                        .isInstanceOfSatisfying(MediaDevHttpReceiverDestination.ReceiverException.class,
                                failure -> assertThat(failure.finding())
                                        .isEqualTo(MediaDevHttpReceiverDestination.Finding.DESTINATION_REJECTED));
            }
            fields.set("\"offset\":0,\"nextOffset\":3,\"ackId\":\"part-1\",\"partSha256\":\"" + digest + "\"");
            assertThat(receiver.sendChunk(request, 0, bytes, artifact.digest(), authorization, claim).receipt().receiptRef())
                    .isEqualTo("dev-http-receiver-part:part-1");

            for (String ambiguous : List.of(
                    "\"state\":\"COMPLETE\",\"state\":\"ABSENT\"",
                    "\"state\":\"ABSENT\"},{\"state\":\"COMPLETE\"")) {
                fields.set(ambiguous);
                assertThat(receiver.inspect(request).finding())
                        .isEqualTo(MediaDevHttpReceiverDestination.Finding.ACK_SIGNATURE_INVALID);
                assertThatThrownBy(() -> receiver.reconcile(request, claim))
                        .isInstanceOf(MediaDevHttpReceiverDestination.ReceiverException.class);
            }
            for (String partial : List.of("\"size\":3", "\"receivedBytes\":1.5,\"size\":3",
                    "\"receivedBytes\":1,\"size\":\"3\"", "\"receivedBytes\":3,\"size\":3")) {
                fields.set("\"state\":\"PARTIAL\"," + partial);
                assertThat(receiver.inspect(request).finding())
                        .isEqualTo(MediaDevHttpReceiverDestination.Finding.DESTINATION_REJECTED);
                assertThatThrownBy(() -> receiver.reconcile(request, claim))
                        .isInstanceOf(MediaDevHttpReceiverDestination.ReceiverException.class);
            }
            fields.set("\"state\":\"PARTIAL\",\"receivedBytes\":1,\"size\":3");
            assertThat(receiver.inspect(request).finding()).isEqualTo(MediaDevHttpReceiverDestination.Finding.PARTIAL);
            assertThat(receiver.reconcile(request, claim).nextOffset()).isZero();
        } finally {
            server.stop(0);
        }
    }

    private static String signature(byte[] response) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec("0123456789abcdef-key".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return "v1=" + HexFormat.of().formatHex(mac.doFinal(response));
        } catch (java.security.GeneralSecurityException failure) {
            throw new AssertionError(failure);
        }
    }

    @Test
    void ackStateIsDeliveredOnlyForADestinationConfirmedReceipt() {
        var absent = new MediaDevHttpReceiverDestination.Observation(MediaDevHttpReceiverDestination.Finding.OBJECT_ABSENT, 0, java.time.Instant.now());
        var mismatch = new MediaDevHttpReceiverDestination.Observation(MediaDevHttpReceiverDestination.Finding.CHECKSUM_MISMATCH, 0, java.time.Instant.now());
        var verified = new MediaDevHttpReceiverDestination.Observation(MediaDevHttpReceiverDestination.Finding.ACK_VERIFIED, 0, java.time.Instant.now());
        for (MediaDeliveryEngine.Status status : MediaDeliveryEngine.Status.values()) {
            for (var observed : new MediaDevHttpReceiverDestination.Observation[] {null, absent, mismatch, verified}) {
                String state = MediaDevDeliveryRoutes.ackState(status, observed);
                assertThat(state.equals("DELIVERED")).as(status + " " + observed)
                        .isEqualTo(status == MediaDeliveryEngine.Status.DESTINATION_CONFIRMED);
            }
        }
        assertThat(MediaDevDeliveryRoutes.ackState(MediaDeliveryEngine.Status.OUTCOME_UNKNOWN, absent)).isEqualTo("NOT_DELIVERED");
        assertThat(MediaDevDeliveryRoutes.ackState(MediaDeliveryEngine.Status.OUTCOME_UNKNOWN, mismatch)).isEqualTo("UNKNOWN");
        assertThat(MediaDevDeliveryRoutes.ackState(MediaDeliveryEngine.Status.OUTCOME_UNKNOWN, verified)).isEqualTo("UNKNOWN");
        assertThat(MediaDevDeliveryRoutes.ackState(MediaDeliveryEngine.Status.UNAVAILABLE, null)).isEqualTo("NOT_DELIVERED");
    }
}
