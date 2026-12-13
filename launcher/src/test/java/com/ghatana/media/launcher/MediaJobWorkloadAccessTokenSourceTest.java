package com.ghatana.media.launcher;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaJobWorkloadAccessTokenSourceTest {
    @TempDir Path temporaryDirectory;

    @Test
    void requestsAndCachesOnlyShortLivedBearerTokensFromPrivateSecretFile() throws Exception {
        Path secretFile = privateSecretFile("private+worker-secret");
        AtomicInteger tokenRequests = new AtomicInteger();
        AtomicReference<String> tokenRequestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/realms/media/protocol/openid-connect/token", exchange -> {
            tokenRequests.incrementAndGet();
            tokenRequestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{\"access_token\":\"signed.worker.token\","
                    + "\"token_type\":\"Bearer\",\"expires_in\":300}");
        });
        server.start();
        try {
            URI tokenUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort()
                    + "/realms/media/protocol/openid-connect/token");
            var source = MediaJobWorkloadAccessTokenSource.forTest(tokenUrl, secretFile,
                    HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
                    Clock.fixed(Instant.parse("2026-12-07T12:00:00Z"), ZoneOffset.UTC));

            assertThat(source.ready()).isTrue();
            assertThat(source.currentToken()).isEqualTo("signed.worker.token");
            assertThat(source.currentToken()).isEqualTo("signed.worker.token");
            assertThat(tokenRequests).hasValue(1);
            assertThat(tokenRequestBody.get()).contains("grant_type=client_credentials")
                    .contains("client_id=media-job-worker")
                    .contains("client_secret=private%2Bworker-secret");
            assertThat(source.toString()).doesNotContain("private+worker-secret", "signed.worker.token");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void mediaJobWorkerRefreshesBeforeExpiryAndUsesRotatedSecretAfterRuntimeRecomposition() throws Exception {
        Path secretFile = privateSecretFile("first-worker-secret");
        AtomicInteger tokenRequests = new AtomicInteger();
        AtomicReference<String> tokenRequestBody = new AtomicReference<>();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-07T12:00:00Z"));
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            int request = tokenRequests.incrementAndGet();
            tokenRequestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{\"access_token\":\"signed.worker." + request
                    + ".token\",\"token_type\":\"Bearer\",\"expires_in\":300}");
        });
        server.start();
        try {
            URI tokenUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/token");
            var firstRuntimeSource = MediaJobWorkloadAccessTokenSource.forTest(tokenUrl, secretFile,
                    HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(), clock);

            assertThat(firstRuntimeSource.currentToken()).isEqualTo("signed.worker.1.token");
            assertThat(firstRuntimeSource.currentToken()).isEqualTo("signed.worker.1.token");
            assertThat(tokenRequests).hasValue(1);

            try {
                Files.setPosixFilePermissions(secretFile,
                        Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX filesystem ACL remains authoritative in the test environment.
            }
            Files.writeString(secretFile, "rotated-worker-secret", StandardCharsets.UTF_8);
            try {
                Files.setPosixFilePermissions(secretFile, Set.of(PosixFilePermission.OWNER_READ));
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX filesystem ACL remains authoritative in the test environment.
            }
            now.set(now.get().plusSeconds(271));
            assertThat(firstRuntimeSource.currentToken()).isEqualTo("signed.worker.2.token");
            assertThat(tokenRequests).hasValue(2);
            assertThat(tokenRequestBody.get()).contains("client_id=media-job-worker")
                    .contains("client_secret=rotated-worker-secret")
                    .doesNotContain("first-worker-secret");

            var restartedRuntimeSource = MediaJobWorkloadAccessTokenSource.forTest(tokenUrl, secretFile,
                    HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(), clock);
            assertThat(restartedRuntimeSource.currentToken()).isEqualTo("signed.worker.3.token");
            assertThat(tokenRequests).hasValue(3);
            assertThat(tokenRequestBody.get()).contains("client_id=media-job-worker")
                    .contains("client_secret=rotated-worker-secret")
                    .doesNotContain("first-worker-secret");
            assertThat(firstRuntimeSource.toString()).doesNotContain(
                    "first-worker-secret", "rotated-worker-secret", "signed.worker.");
            assertThat(restartedRuntimeSource.toString()).doesNotContain(
                    "first-worker-secret", "rotated-worker-secret", "signed.worker.");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void lifecycleSubscriberCredentialsAreAllowlistedAndRefreshAtTheBoundedExpirySkew() throws Exception {
        Path secretFile = privateSecretFile("private+subscriber-secret");
        AtomicInteger tokenRequests = new AtomicInteger();
        AtomicReference<String> tokenRequestBody = new AtomicReference<>();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-07T12:00:00Z"));
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            int request = tokenRequests.incrementAndGet();
            tokenRequestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{\"access_token\":\"signed.subscriber." + request
                    + ".token\",\"token_type\":\"Bearer\",\"expires_in\":300}");
        });
        server.start();
        try {
            URI tokenUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/token");
            var source = MediaJobWorkloadAccessTokenSource.lifecycleSubscriberForTest(tokenUrl, secretFile,
                    HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(), clock);

            assertThat(source.currentToken()).isEqualTo("signed.subscriber.1.token");
            assertThat(source.currentToken()).isEqualTo("signed.subscriber.1.token");
            assertThat(tokenRequests).hasValue(1);
            assertThat(tokenRequestBody.get()).contains("grant_type=client_credentials")
                    .contains("client_id=media-lifecycle-subscriber")
                    .contains("client_secret=private%2Bsubscriber-secret")
                    .doesNotContain("client_id=media-job-worker");

            now.set(now.get().plusSeconds(271));
            assertThat(source.currentToken()).isEqualTo("signed.subscriber.2.token");
            assertThat(tokenRequests).hasValue(2);
            assertThat(source.toString()).doesNotContain("private+subscriber-secret", "signed.subscriber");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void lifecycleSubscriberRejectsAnyClientIdOutsideItsExactAllowlist() throws Exception {
        Path secretFile = privateSecretFile("private-subscriber-secret");
        assertThatThrownBy(() -> MediaJobWorkloadAccessTokenSource.lifecycleSubscriberFromEnvironment(Map.of(
                MediaJobWorkloadAccessTokenSource.LIFECYCLE_SUBSCRIBER_TOKEN_URL_ENV,
                "https://127.0.0.1:18180/realms/ghatana-media/protocol/openid-connect/token",
                MediaJobWorkloadAccessTokenSource.LIFECYCLE_SUBSCRIBER_CLIENT_ID_ENV, "media-job-worker",
                MediaJobWorkloadAccessTokenSource.LIFECYCLE_SUBSCRIBER_CLIENT_SECRET_FILE_ENV,
                secretFile.toString())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(MediaJobWorkloadAccessTokenSource.LIFECYCLE_SUBSCRIBER_CLIENT_ID_ENV);
    }

    @Test
    void rejectsRemoteCleartextAndGroupReadableClientSecrets() throws Exception {
        assertThatThrownBy(() -> MediaJobWorkloadAccessTokenSource.forTest(
                URI.create("http://keycloak.example.test/realms/media/token"),
                privateSecretFile("secret"), HttpClient.newHttpClient(), Clock.systemUTC()))
                .isInstanceOf(IllegalArgumentException.class);

        Path secretFile = privateSecretFile("secret");
        try {
            Files.setPosixFilePermissions(secretFile, Set.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.GROUP_READ));
            var source = MediaJobWorkloadAccessTokenSource.forTest(
                    URI.create("http://127.0.0.1:18180/realms/media/token"), secretFile,
                    HttpClient.newHttpClient(), Clock.systemUTC());
            assertThat(source.ready()).isFalse();
            assertThatThrownBy(source::currentToken)
                    .hasMessage("Media workload service-account credentials are unavailable")
                    .hasMessageNotContaining("secret");
        } catch (UnsupportedOperationException unsupportedPosixPermissions) {
            // The source retains the platform ACL boundary when POSIX mode bits are unavailable.
        }
    }

    @Test
    void rejectsMalformedOrNonBearerTokenResponsesWithoutDisclosingSecret() throws Exception {
        Path secretFile = privateSecretFile("private-secret");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> respond(exchange, 200,
                "{\"access_token\":\"signed.worker.token\",\"token_type\":\"Basic\",\"expires_in\":300}"));
        server.start();
        try {
            var source = MediaJobWorkloadAccessTokenSource.forTest(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/token"), secretFile,
                    HttpClient.newHttpClient(), Clock.systemUTC());
            assertThatThrownBy(source::currentToken)
                    .hasMessage("Media workload service-account credentials are unavailable")
                    .hasMessageNotContaining("private-secret")
                    .hasMessageNotContaining("signed.worker.token");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void boundsTokenResponseBodyCompletionByTheOperationDeadline() throws Exception {
        Path secretFile = privateSecretFile("private-stalled-secret");
        CountDownLatch bodyStarted = new CountDownLatch(1);
        CountDownLatch releaseBody = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            try {
                exchange.sendResponseHeaders(200, 64);
                exchange.getResponseBody().write("{\"access_token\":\"partial".getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                bodyStarted.countDown();
                releaseBody.await(5, TimeUnit.SECONDS);
            } catch (IOException | InterruptedException ignored) {
                if (ignored instanceof InterruptedException) Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            var source = MediaJobWorkloadAccessTokenSource.forTest(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/token"), secretFile,
                    HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(), Clock.systemUTC());
            long deadlineAt = System.nanoTime() + Duration.ofSeconds(1).toNanos();
            long startedAt = System.nanoTime();
            assertThatThrownBy(() -> source.currentToken(() -> deadlineAt - System.nanoTime()))
                    .isInstanceOf(com.ghatana.media.runtime.MediaOperationDeadline.DeadlineExceededException.class);
            assertThat(bodyStarted.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(Duration.ofSeconds(3));
        } finally {
            releaseBody.countDown();
            server.stop(0);
        }
    }

    private Path privateSecretFile(String value) throws IOException {
        Path path = Files.createTempFile(temporaryDirectory, "worker-client-secret-", ".txt");
        Files.writeString(path, value, StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(path, Set.of(PosixFilePermission.OWNER_READ));
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystem ACL remains authoritative in the test environment.
        }
        return path;
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
