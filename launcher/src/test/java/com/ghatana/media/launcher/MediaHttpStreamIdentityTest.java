package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;

import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.IdentityContinuationGateway;
import com.ghatana.media.capture.v1.Decision;
import com.ghatana.media.capture.v1.Scope;
import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;
import com.ghatana.media.launcher.oidc.OidcConfig;
import com.ghatana.media.launcher.oidc.OidcJwksCache;
import com.ghatana.media.launcher.oidc.OidcTestSupport;
import com.ghatana.media.launcher.oidc.OidcTestSupport.FakeIdp;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamAck;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.ManagedProjectTimelineStore;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor;
import com.ghatana.media.runtime.internal.MediaWorkspaceSelectionStore;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class MediaHttpStreamIdentityTest {
    private static final String TENANT = "tenant-stream-identity";
    private static final String ISSUER = "https://media-test-issuer.example";
    private static final String AUDIENCE = "media-stream-identity-test";
    private static final String WORKSPACE = "workspace-stream-identity";
    private static final String MEMBERSHIP_REVISION = "stream-membership-revision-1";
    private static final String PRINCIPAL_A = com.ghatana.media.runtime.MediaVerifiedIdentityContracts
            .oidcPrincipalId(ISSUER, "subject-A");
    private static final RSAKey OIDC_KEY = OidcTestSupport.rsa("media-stream-identity-test");
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-03T12:00:00Z"), ZoneOffset.UTC);
    private static final Set<String> STREAM_PERMISSIONS = Set.of(
            "media:stream:create", "media:stream:read", "media:stream:write", "media:stream:close");
    private static final JsonMapper JSON = JsonMapper.builder()
            .addModules(tools.jackson.databind.cfg.MapperBuilder.findModules()).build();

    @Test
    void authenticatedCapturePullsPinnedPeerOnlyAtOwnersNextSequence(@TempDir Path root) throws Exception {
        for (String peer : List.of("server", "client")) {
            var issuer = new ProcessBuilder("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                    "-keyout", peer + ".key", "-out", peer + ".pem", "-days", "1", "-subj", "/CN=" + peer,
                    "-addext", "subjectAltName=IP:127.0.0.1").directory(root.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            assertThat(issuer.waitFor()).isZero();
        }
        var provider = new LocalAudioProvider();
        var store = new LocalMediaRuntimeSupport.StreamStore();
        var membership = new StreamMembershipGateway();
        var source = new AtomicReference<CaptureGrpcProvider.Source>();
        var reads = new AtomicInteger();
        var recheckCountdown = new AtomicInteger(-1);
        var onRecheck = new AtomicReference<Runnable>();
        byte[] pcm = {1, 2, 3, 4};
        Path file = Files.write(root.resolve("capture.pcm"), pcm);
        long cursor = 9_007_199_254_740_993L; // Round-trips only as a decimal string in browser clients.
        String sourceRef = "capture://device-7/session@v4";
        String clock = "device-clock-v2";
        String purpose = "media.stream.audio.capture";
        byte[] body = JSON.writeValueAsBytes(Map.of(
                "tenantId", TENANT, "principalId", PRINCIPAL_A, "correlationId", "http-capture",
                "streamKind", "AUDIO", "providerHint", provider.providerId(), "maximumBufferedBytes", 128,
                "leaseDuration", "PT30S", "metadata", Map.of(), "governanceContext", Map.of(
                        "consentId", "capture-consent", "purpose", purpose, "residency", "local", "allowedRegions", List.of("local"),
                        "retentionPolicy", "service-default")));
        try (var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "test", 8093, 1024, 128, 1024,
                        Duration.ofSeconds(2), 1, "", "", true, true, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root), new LocalMediaRuntimeSupport.JobStore(),
                store, new ReceiptConsentAuthority(Clock.systemUTC()),
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()), List.of(provider));
             var client = HttpClient.newHttpClient()) {
            var http = streamHttpServer(runtime, membership);
            String base = "http://127.0.0.1:" + http.server().getAddress().getPort();
            var peer = CaptureGrpcProvider.start(0, root.resolve("client.pem"), root.resolve("server.pem"),
                    root.resolve("server.key"), runtime, (certificate, requested) -> {
                        reads.incrementAndGet();
                        if (recheckCountdown.getAndDecrement() == 0) {
                            Runnable action = onRecheck.getAndSet(null);
                            if (action != null) action.run();
                        }
                        var current = source.get();
                        if (!"CN=client".equals(certificate.getSubjectX500Principal().getName())
                                || current == null || !requested.equals(current.scope())) {
                            return new CaptureGrpcProvider.Access(Decision.Status.DENIED, null);
                        }
                        return new CaptureGrpcProvider.Access(Decision.Status.AUTHORIZED, current);
                    });
            try {
                String open = "/api/v1/streams/capture";
                Response unavailable = send(client, base, "POST", open, "application/json", "subject-A", false, null, body);
                assertThat(unavailable.status()).as(unavailable.body()).isEqualTo(503);
                assertThat(store.sessionCount()).isZero();
                runtime.configureGrpcCapture(Map.of(
                        "MEDIA_CAPTURE_GRPC_HOST", "127.0.0.1", "MEDIA_CAPTURE_GRPC_PORT", Integer.toString(peer.getPort()),
                        "MEDIA_CAPTURE_GRPC_TRUST_ROOTS", root.resolve("server.pem").toString(),
                        "MEDIA_CAPTURE_GRPC_CLIENT_CERT", root.resolve("client.pem").toString(),
                        "MEDIA_CAPTURE_GRPC_CLIENT_KEY", root.resolve("client.key").toString(),
                        "MEDIA_CAPTURE_GRPC_AUDIO_SOURCE_REF", sourceRef, "MEDIA_CAPTURE_GRPC_AUDIO_SOURCE_VERSION", "v1",
                        "MEDIA_CAPTURE_GRPC_AUDIO_CLOCK_EPOCH", clock));
                Response opened = send(client, base, "POST", open, "application/json", "subject-A", false, null, body);
                assertThat(opened.status()).as(opened.body()).isEqualTo(201);
                var registration = JSON.readTree(opened.body());
                assertThat(registration.path("session").path("metadata").path("capture.grpc.clockDomainRef").asString())
                        .isEqualTo(clock);
                String id = registration.path("session").path("sessionId").asString();
                String token = registration.path("connectionToken").asString();
                String path = "/api/v1/streams/" + id;
                String pull = path + "/capture/0";
                var scope = Scope.newBuilder().setTenant(TENANT).setPrincipal(PRINCIPAL_A).setWorkspace(WORKSPACE)
                        .setKind(Scope.Kind.AUDIO).setSession(id).setSource(sourceRef).setVersion("v1")
                        .setClockEpoch(clock).setSequenceStart(0).setPurpose(purpose).build();
                var segment = new CaptureGrpcProvider.Segment(0, pcm.length,
                        MediaDevProjectRenderRuntime.sha256Hex(pcm), 100, null);
                source.set(new CaptureGrpcProvider.Source(scope, cursor, file, List.of(segment), false));
                Response connected = send(client, base, "POST", path + "/connect", "application/json",
                        "subject-A", false, token, new byte[0]);
                assertThat(connected.status()).as(connected.body()).isEqualTo(200);
                Response forged = send(client, base, "POST", pull, null, "subject-B", true, token, new byte[0]);
                Response absent = send(client, base, "POST", "/api/v1/streams/absent-session/capture/0",
                        null, "subject-B", true, token, new byte[0]);
                assertSameNotFoundEnvelope(forged, absent);
                assertThat(forged.body()).doesNotContain(id);
                assertThat(send(client, base, "POST", pull, null, "subject-A", false, "bad-token", new byte[0])
                        .status()).isEqualTo(400);
                assertThat(send(client, base, "POST", pull, null, "subject-A", false, "x".repeat(43), new byte[0])
                        .status()).isEqualTo(403);
                assertThat(send(client, base, "POST", pull, null, "subject-A", false, token, new byte[]{1})
                        .status()).isEqualTo(400);
                assertThat(send(client, base, "POST", pull + "?cursor=1", null, "subject-A", false, token, new byte[0])
                        .status()).isEqualTo(400);
                Response future = send(client, base, "POST", path + "/capture/1", null, "subject-A", false, token, new byte[0]);
                assertThat(future.status()).as(future.body()).isEqualTo(409);
                assertThat(reads).hasValue(0);
                assertThat(provider.calls()).isZero();
                // Even the owner cannot finish a peer-controlled stream via an ordinary frame.
                var injectedEnd = HttpRequest.newBuilder(URI.create(base + path + "/frames/0"))
                        .header("Authorization", "Bearer " + signedJwt("subject-A"))
                        .header("X-Tenant-Id", TENANT).header("X-Stream-Token", token)
                        .header("Content-Type", "application/octet-stream").header("X-End-Of-Stream", "true")
                        .POST(HttpRequest.BodyPublishers.noBody()).build();
                assertThat(client.send(injectedEnd, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
                // A correctly authenticated peer with a different source version cannot disclose
                // bytes in the gap between session creation and the first durable checkpoint.
                var selected = source.get();
                source.set(new CaptureGrpcProvider.Source(scope.toBuilder().setVersion("v2").build(),
                        cursor, file, List.of(segment), false));
                try (var other = CaptureGrpcClient.connect("127.0.0.1", peer.getPort(),
                        root.resolve("server.pem"), root.resolve("client.pem"), root.resolve("client.key"),
                        Duration.ofSeconds(5))) {
                    var request = new com.ghatana.audio.streaming.GrpcAudioSourceCapture.Request(
                            TENANT, id, PRINCIPAL_A, purpose, "v2", sourceRef, 0, clock);
                    assertThat(other.audio(WORKSPACE).readback(request, -1, 0).authorization())
                            .isEqualTo(com.ghatana.audio.streaming.GrpcAudioSourceCapture.Authorization.DENIED);
                }
                source.set(selected);
                assertThat(provider.calls()).isZero();
                assertThat(store.find(TENANT, id).orElseThrow().sourceCursor()).isNull();
                Response accepted = send(client, base, "POST", pull, null, "subject-A", false, token, new byte[0]);
                assertThat(accepted.status()).as(accepted.body()).isEqualTo(200);
                var receipt = JSON.readTree(accepted.body());
                assertThat(receipt.path("disposition").asString()).isEqualTo("ACCEPTED");
                assertThat(receipt.path("acknowledgedFrames").asInt()).isEqualTo(1);
                assertThat(receipt.path("lastSourceCursor").isString()).isTrue();
                assertThat(receipt.path("lastSourceCursor").asString()).isEqualTo(Long.toString(cursor));
                assertThat(provider.payloads).singleElement().satisfies(bytes -> assertThat(bytes).isEqualTo(pcm));
                var persisted = store.find(TENANT, id).orElseThrow();
                assertThat(persisted.lastSequence()).isZero();
                assertThat(persisted.sourceCursor()).isEqualTo(cursor);
                assertThat(persisted.sourceVersion()).isEqualTo("v1");
                int priorReads = reads.get();
                assertThat(priorReads).isPositive();
                Response stale = send(client, base, "POST", pull, null, "subject-A", false, token, new byte[0]);
                assertThat(stale.status()).as(stale.body()).isEqualTo(409);
                assertThat(reads).hasValue(priorReads);
                assertThat(provider.calls()).isEqualTo(1);
                assertThat(store.find(TENANT, id)).contains(persisted);
                // A caller that lost the successful HTTP response can inspect the exact committed
                // prefix without sending the source payload or invoking the provider a second time.
                String receiptPath = pull + "/receipt";
                Response receiptRead = send(client, base, "GET", receiptPath, null, "subject-A", false, token, new byte[0]);
                assertThat(receiptRead.status()).as(receiptRead.body()).isEqualTo(200);
                var confirmed = JSON.readTree(receiptRead.body());
                assertThat(confirmed.path("disposition").asString()).isEqualTo("ACKNOWLEDGED");
                assertThat(confirmed.path("sequence").asLong()).isZero();
                assertThat(confirmed.path("sourceCursor").asString()).isEqualTo(Long.toString(cursor));
                assertThat(confirmed.path("sessionVersion").asLong()).isEqualTo(persisted.version());
                assertThat(send(client, base, "GET", receiptPath, null, "subject-A", false,
                        "x".repeat(43), new byte[0]).status()).isEqualTo(403);
                assertSameNotFoundEnvelope(
                        send(client, base, "GET", receiptPath, null, "subject-B", true, token, new byte[0]),
                        send(client, base, "GET", "/api/v1/streams/absent-session/capture/0/receipt",
                                null, "subject-B", true, token, new byte[0]));
                assertThat(send(client, base, "GET", path + "/capture/1/receipt", null, "subject-A",
                        false, token, new byte[0]).status()).isEqualTo(409);
                source.set(new CaptureGrpcProvider.Source(scope, cursor, file, List.of(new CaptureGrpcProvider.Segment(
                        0, pcm.length, "0".repeat(64), 100, null)), false));
                assertThat(send(client, base, "GET", receiptPath, null, "subject-A", false, token, new byte[0])
                        .status()).isEqualTo(409);
                source.set(null);
                assertThat(send(client, base, "GET", receiptPath, null, "subject-A", false, token, new byte[0])
                        .status()).isEqualTo(403);
                assertThat(provider.calls()).isEqualTo(1);
                assertThat(store.find(TENANT, id)).contains(persisted);
                source.set(selected);
                onRecheck.set(() -> runtime.connectStream(TENANT, PRINCIPAL_A, id, token));
                recheckCountdown.set(1);
                assertThat(send(client, base, "GET", receiptPath, null, "subject-A", false, token, new byte[0])
                        .status()).isEqualTo(403);
                assertThat(provider.calls()).isEqualTo(1);
                source.set(new CaptureGrpcProvider.Source(scope, cursor, file, List.of(segment), true));
                Response eos = send(client, base, "POST", path + "/capture/1", null, "subject-A", false, token, new byte[0]);
                assertThat(eos.status()).as(eos.body()).isEqualTo(200);
                assertThat(JSON.readTree(eos.body()).path("disposition").asString()).isEqualTo("EOS");
                assertThat(provider.calls()).isEqualTo(2);
                assertThat(provider.payloads.getLast()).isEmpty();
                Response terminal = send(client, base, "GET", path + "/terminal/1/receipt", null,
                        "subject-A", false, token, new byte[0]);
                assertThat(terminal.status()).as(terminal.body()).isEqualTo(200);
                var terminalBody = JSON.readTree(terminal.body());
                assertThat(terminalBody.path("frameOutcome").asString()).isEqualTo("EOS_ACKNOWLEDGED");
                assertThat(terminalBody.path("sessionState").asString()).isEqualTo("DRAINING");
                assertThat(terminalBody.path("sessionFinality").asString()).isEqualTo("NONE");
                assertThat(terminalBody.path("attemptId").asString()).isNotBlank();
                assertThat(send(client, base, "GET", path + "/terminal/0/receipt", null,
                        "subject-A", false, token, new byte[0]).status()).isEqualTo(409);
                var sealed = source.get();
                source.set(null);
                assertThat(send(client, base, "GET", path + "/terminal/1/receipt", null,
                        "subject-A", false, token, new byte[0]).status()).isEqualTo(403);
                source.set(sealed);
                onRecheck.set(() -> source.set(null));
                recheckCountdown.set(1);
                assertThat(send(client, base, "GET", path + "/terminal/1/receipt", null,
                        "subject-A", false, token, new byte[0]).status()).isEqualTo(403);
                assertThat(provider.calls()).isEqualTo(2);
            } finally {
                peer.shutdownNow();
                http.server().stop(0);
                http.projectTimeline().close();
            }
        }
    }

    @Test
    void lostCaptureAckRemainsReadableAfterLeaseExpiryUntilConsentIsRevoked(@TempDir Path root) throws Exception {
        for (String peer : List.of("server", "client")) {
            var issuer = new ProcessBuilder("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                    "-keyout", peer + ".key", "-out", peer + ".pem", "-days", "1", "-subj", "/CN=" + peer,
                    "-addext", "subjectAltName=IP:127.0.0.1").directory(root.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            assertThat(issuer.waitFor()).isZero();
        }
        var now = new AtomicReference<>(Instant.now());
        Clock streamClock = org.mockito.Mockito.mock(Clock.class);
        org.mockito.Mockito.when(streamClock.instant()).thenAnswer(ignored -> now.get());
        var consent = new ReceiptConsentAuthority(streamClock);
        var provider = new LocalAudioProvider();
        var store = new LocalMediaRuntimeSupport.StreamStore();
        var source = new AtomicReference<CaptureGrpcProvider.Source>();
        byte[] pcm = {1, 2, 3, 4};
        Path file = Files.write(root.resolve("capture.pcm"), pcm);
        String sourceRef = "capture://device-7/session@v4", epoch = "device-clock-v2";
        String purpose = "media.stream.audio.capture";
        byte[] body = JSON.writeValueAsBytes(Map.of(
                "tenantId", TENANT, "principalId", PRINCIPAL_A, "correlationId", "lost-capture-ack",
                "streamKind", "AUDIO", "providerHint", provider.providerId(), "maximumBufferedBytes", 128,
                "leaseDuration", "PT30S", "metadata", Map.of(), "governanceContext", Map.of(
                        "consentId", "capture-consent", "purpose", purpose, "residency", "local",
                        "allowedRegions", List.of("local"), "retentionPolicy", "service-default")));
        try (var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "test", 8093, 1024, 128, 1024,
                        Duration.ofSeconds(2), 1, "", "", true, true, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root), new LocalMediaRuntimeSupport.JobStore(),
                store, consent, MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)),
                MediaLifecyclePublisher.disabled(), List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider), List.of(), null, null, streamClock);
             var client = HttpClient.newHttpClient()) {
            var http = streamHttpServer(runtime, new StreamMembershipGateway());
            var peer = CaptureGrpcProvider.start(0, root.resolve("client.pem"), root.resolve("server.pem"),
                    root.resolve("server.key"), runtime, (certificate, requested) -> {
                        var current = source.get();
                        if (!"CN=client".equals(certificate.getSubjectX500Principal().getName())
                                || current == null || !requested.equals(current.scope())) {
                            return new CaptureGrpcProvider.Access(Decision.Status.DENIED, null);
                        }
                        return new CaptureGrpcProvider.Access(Decision.Status.AUTHORIZED, current);
                    });
            try {
                runtime.configureGrpcCapture(Map.of(
                        "MEDIA_CAPTURE_GRPC_HOST", "127.0.0.1", "MEDIA_CAPTURE_GRPC_PORT", Integer.toString(peer.getPort()),
                        "MEDIA_CAPTURE_GRPC_TRUST_ROOTS", root.resolve("server.pem").toString(),
                        "MEDIA_CAPTURE_GRPC_CLIENT_CERT", root.resolve("client.pem").toString(),
                        "MEDIA_CAPTURE_GRPC_CLIENT_KEY", root.resolve("client.key").toString(),
                        "MEDIA_CAPTURE_GRPC_AUDIO_SOURCE_REF", sourceRef, "MEDIA_CAPTURE_GRPC_AUDIO_SOURCE_VERSION", "v1",
                        "MEDIA_CAPTURE_GRPC_AUDIO_CLOCK_EPOCH", epoch));
                String base = "http://127.0.0.1:" + http.server().getAddress().getPort();
                Response opened = send(client, base, "POST", "/api/v1/streams/capture", "application/json",
                        "subject-A", false, null, body);
                assertThat(opened.status()).as(opened.body()).isEqualTo(201);
                var registration = JSON.readTree(opened.body());
                String id = registration.path("session").path("sessionId").asString();
                String token = registration.path("connectionToken").asString();
                String path = "/api/v1/streams/" + id;
                var scope = Scope.newBuilder().setTenant(TENANT).setPrincipal(PRINCIPAL_A).setWorkspace(WORKSPACE)
                        .setKind(Scope.Kind.AUDIO).setSession(id).setSource(sourceRef).setVersion("v1")
                        .setClockEpoch(epoch).setSequenceStart(0).setPurpose(purpose).build();
                source.set(new CaptureGrpcProvider.Source(scope, 17, file, List.of(new CaptureGrpcProvider.Segment(
                        0, pcm.length, MediaDevProjectRenderRuntime.sha256Hex(pcm), 100, null)), false));
                Response connected = send(client, base, "POST", path + "/connect", "application/json",
                        "subject-A", false, token, new byte[0]);
                assertThat(connected.status()).as(connected.body()).isEqualTo(200);
                // Deliberately discard the successful response body as a lost ACK.
                assertThat(send(client, base, "POST", path + "/capture/0", null, "subject-A", false, token,
                        new byte[0]).status()).isEqualTo(200);
                var committed = store.find(TENANT, id).orElseThrow();
                assertThat(committed.sourceCursor()).isEqualTo(17L);
                assertThat(provider.calls()).isEqualTo(1);
                now.set(committed.leaseExpiresAt().plusSeconds(1));
                String receiptPath = path + "/capture/0/receipt";
                Response receipt = send(client, base, "GET", receiptPath, null, "subject-A", false, token, new byte[0]);
                assertThat(receipt.status()).as(receipt.body()).isEqualTo(200);
                var observed = JSON.readTree(receipt.body());
                assertThat(observed.path("disposition").asString()).isEqualTo("ACKNOWLEDGED");
                assertThat(observed.path("sourceCursor").asString()).isEqualTo("17");
                assertThat(observed.path("sessionVersion").asLong()).isEqualTo(committed.version());
                consent.active.set(false);
                assertThat(send(client, base, "GET", receiptPath, null, "subject-A", false, token, new byte[0])
                        .status()).isEqualTo(403);
                assertThat(provider.calls()).isEqualTo(1);
                assertThat(store.find(TENANT, id)).contains(committed);
            } finally {
                peer.shutdownNow();
                http.server().stop(0);
                http.projectTimeline().close();
            }
        }
    }

    @Test
    void jwtIdentityScopesStreamSessionAndForgedPrincipalCannotReadOrAdvanceIt() throws Exception {
        var root = Files.createTempDirectory("media-http-stream-identity-");
        var provider = new LocalAudioProvider();
        var streamStore = org.mockito.Mockito.spy(new LocalMediaRuntimeSupport.StreamStore());
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "test", 8093, 1_024, 128, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, true, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                streamStore,
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));
        var membershipGateway = new StreamMembershipGateway();
        HttpServer server = null;
        MediaDevProjectTimelineRuntime projectTimeline = null;
        try {
            StreamHttpServer http = streamHttpServer(runtime, membershipGateway);
            server = http.server();
            projectTimeline = http.projectTimeline();
            HttpClient client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String openBody = "{\"tenantId\":\"" + TENANT + "\",\"principalId\":\"" + PRINCIPAL_A + "\","
                    + "\"correlationId\":\"stream-identity-frame\",\"streamKind\":\"AUDIO\","
                    + "\"providerHint\":\"" + provider.providerId() + "\",\"maximumBufferedBytes\":128,"
                    + "\"leaseDuration\":\"PT30S\",\"metadata\":{}}";
            Response unsupportedOpenQuery = send(client, base, "POST", "/api/v1/streams?cursor=x",
                    "application/json", "subject-A", false, null, openBody.getBytes(StandardCharsets.UTF_8));
            assertThat(unsupportedOpenQuery.status()).as(unsupportedOpenQuery.body()).isEqualTo(400);
            assertThat(unsupportedOpenQuery.body()).contains("INVALID_REQUEST");
            assertThat(streamStore.sessionCount()).as("query rejection must precede stream-session creation").isZero();
            assertThat(membershipGateway.lookups()).as("query rejection must precede membership lookup").isEmpty();

            Response missingOpenContentType = send(client, base, "POST", "/api/v1/streams",
                    null, "subject-A", false, null, openBody.getBytes(StandardCharsets.UTF_8));
            assertThat(missingOpenContentType.status()).as(missingOpenContentType.body()).isEqualTo(400);
            assertThat(missingOpenContentType.body()).contains("INVALID_REQUEST");
            assertThat(streamStore.sessionCount())
                    .as("missing Content-Type must precede stream-session creation")
                    .isZero();
            assertThat(membershipGateway.lookups())
                    .as("missing Content-Type must precede membership lookup")
                    .isEmpty();

            Response nonJsonOpenContentType = send(client, base, "POST", "/api/v1/streams",
                    "text/plain", "subject-A", false, null, openBody.getBytes(StandardCharsets.UTF_8));
            assertThat(nonJsonOpenContentType.status()).as(nonJsonOpenContentType.body()).isEqualTo(400);
            assertThat(nonJsonOpenContentType.body()).contains("INVALID_REQUEST");
            assertThat(streamStore.sessionCount())
                    .as("non-JSON Content-Type must precede stream-session creation")
                    .isZero();
            assertThat(membershipGateway.lookups())
                    .as("non-JSON Content-Type must precede membership lookup")
                    .isEmpty();

            Response opened = send(client, base, "POST", "/api/v1/streams",
                    "application/json; charset=utf-8", "subject-A", false, null,
                    openBody.getBytes(StandardCharsets.UTF_8));
            assertThat(opened.status()).as(opened.body()).isEqualTo(201);
            JsonNode registration = JSON.readTree(opened.body());
            String sessionId = registration.path("session").path("sessionId").asString();
            String streamToken = registration.path("connectionToken").asString();
            assertThat(sessionId).isNotBlank();
            assertThat(streamToken).isNotBlank();

            var beforeConnectQuery = streamStore.find(TENANT, sessionId).orElseThrow();
            org.mockito.Mockito.clearInvocations(streamStore);
            Response unsupportedConnectQuery = send(client, base, "POST",
                    "/api/v1/streams/" + sessionId + "/connect?cursor=x",
                    "application/json", "subject-A", false, streamToken, new byte[0]);
            assertThat(unsupportedConnectQuery.status()).as(unsupportedConnectQuery.body()).isEqualTo(400);
            assertThat(unsupportedConnectQuery.body()).contains("INVALID_REQUEST");
            org.mockito.Mockito.verify(streamStore, org.mockito.Mockito.never()).find(TENANT, sessionId);
            assertThat(streamStore.find(TENANT, sessionId).orElseThrow()).isEqualTo(beforeConnectQuery);
            assertThat(provider.calls()).isZero();

            Response connected = send(client, base, "POST", "/api/v1/streams/" + sessionId + "/connect",
                    "application/json", "subject-A", false, streamToken, new byte[0]);
            assertThat(connected.status()).as(connected.body()).isEqualTo(200);

            byte[] audioFrame = new byte[] {0x00, 0x10, 0x20, 0x30, (byte) 0x80, (byte) 0xff};
            var beforeFrameQuery = streamStore.find(TENANT, sessionId).orElseThrow();
            org.mockito.Mockito.clearInvocations(streamStore);
            Response unsupportedFrameQuery = send(client, base, "POST",
                    "/api/v1/streams/" + sessionId + "/frames/0?cursor=x",
                    "application/octet-stream", "subject-A", false, streamToken, audioFrame);
            assertThat(unsupportedFrameQuery.status()).as(unsupportedFrameQuery.body()).isEqualTo(400);
            assertThat(unsupportedFrameQuery.body()).contains("INVALID_REQUEST");
            org.mockito.Mockito.verify(streamStore, org.mockito.Mockito.never()).find(TENANT, sessionId);
            assertThat(streamStore.find(TENANT, sessionId).orElseThrow()).isEqualTo(beforeFrameQuery);
            assertThat(provider.calls()).isZero();

            Response accepted = send(client, base, "POST", "/api/v1/streams/" + sessionId + "/frames/0",
                    "application/octet-stream", "subject-A", false, streamToken, audioFrame);
            assertThat(accepted.status()).as(accepted.body()).isEqualTo(202);
            assertThat(JSON.readTree(accepted.body()).path("acceptedSequence").asLong()).isZero();
            assertThat(provider.calls()).isEqualTo(1);

            String forgedReadPath = "/api/v1/streams/" + sessionId;
            Response bRead = send(client, base, "GET", forgedReadPath, null, "subject-B", true, null, new byte[0]);
            Response absentRead = send(client, base, "GET", "/api/v1/streams/absent-session",
                    null, "subject-B", true, null, new byte[0]);
            assertThat(bRead.status()).isEqualTo(404);
            assertSameNotFoundEnvelope(bRead, absentRead);
            assertThat(bRead.body()).doesNotContain(sessionId);

            String forgedFramePath = "/api/v1/streams/" + sessionId + "/frames/1";
            Response bFrame = send(client, base, "POST", forgedFramePath, "application/octet-stream",
                    "subject-B", true, streamToken, new byte[] {0x55, 0x66});
            Response absentFrame = send(client, base, "POST", "/api/v1/streams/absent-session/frames/1",
                    "application/octet-stream", "subject-B", true, streamToken, new byte[] {0x55, 0x66});
            assertThat(bFrame.status()).isEqualTo(404);
            assertSameNotFoundEnvelope(bFrame, absentFrame);
            assertThat(bFrame.body()).doesNotContain(sessionId);

            Response unsupportedQuery = send(client, base, "GET", forgedReadPath + "?cursor=x", null,
                    "subject-A", false, null, new byte[0]);
            assertThat(unsupportedQuery.status()).as(unsupportedQuery.body()).isEqualTo(400);
            assertThat(unsupportedQuery.body()).contains("INVALID_REQUEST");

            Response readback = send(client, base, "GET", forgedReadPath, null,
                    "subject-A", false, null, new byte[0]);
            assertThat(readback.status()).as(readback.body()).isEqualTo(200);
            assertThat(JSON.readTree(readback.body()).path("lastSequence").asLong()).isZero();
            assertThat(provider.calls()).isEqualTo(1);

            var beforeCloseQuery = streamStore.find(TENANT, sessionId).orElseThrow();
            org.mockito.Mockito.clearInvocations(streamStore);
            Response unsupportedCloseQuery = send(client, base, "POST",
                    "/api/v1/streams/" + sessionId + "/close?cursor=x",
                    "application/json", "subject-A", false, streamToken, new byte[0]);
            assertThat(unsupportedCloseQuery.status()).as(unsupportedCloseQuery.body()).isEqualTo(400);
            assertThat(unsupportedCloseQuery.body()).contains("INVALID_REQUEST");
            org.mockito.Mockito.verify(streamStore, org.mockito.Mockito.never()).find(TENANT, sessionId);
            assertThat(streamStore.find(TENANT, sessionId).orElseThrow()).isEqualTo(beforeCloseQuery);
            assertThat(provider.calls()).isEqualTo(1);

            Response closed = send(client, base, "POST", "/api/v1/streams/" + sessionId + "/close",
                    "application/json", "subject-A", false, streamToken, new byte[0]);
            assertThat(closed.status()).as(closed.body()).isEqualTo(200);
            assertThat(JSON.readTree(closed.body()).path("state").asString()).isEqualTo("CLOSED");
            assertThat(membershipGateway.lookups()).hasSize(5);
            assertThat(membershipGateway.lookups()).allSatisfy(lookup -> {
                assertThat(lookup.workspaceId()).isEqualTo(WORKSPACE);
                assertThat(lookup.scopes()).containsExactly(MediaSharedWorkspaceMembership.OPEN_STREAM_SCOPE);
                assertThat(lookup.tenantId()).isEqualTo(TENANT);
            });
        } finally {
            try {
                if (server != null) server.stop(0);
                if (projectTimeline != null) projectTimeline.close();
                runtime.close();
            } finally {
                try (var paths = Files.walk(root)) {
                    for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(path);
                    }
                }
            }
        }
    }

    @Test
    void ambiguousFrameOutcomeIsReportedAsUnknownAndNotRetryable() throws Exception {
        var root = Files.createTempDirectory("media-http-stream-unknown-");
        var provider = new LocalAudioProvider(true);
        var now = new AtomicReference<>(Instant.now());
        Clock streamClock = org.mockito.Mockito.mock(Clock.class);
        org.mockito.Mockito.when(streamClock.instant()).thenAnswer(ignored -> now.get());
        var consent = new ReceiptConsentAuthority(streamClock);
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "test", 8093, 1_024, 128, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, true, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(),
                consent, MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)), MediaLifecyclePublisher.disabled(),
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider), List.of(), null, null, streamClock);
        var membershipGateway = new StreamMembershipGateway();
        HttpServer server = null;
        MediaDevProjectTimelineRuntime projectTimeline = null;
        try {
            StreamHttpServer http = streamHttpServer(runtime, membershipGateway);
            server = http.server();
            projectTimeline = http.projectTimeline();
            HttpClient client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String openBody = "{\"tenantId\":\"" + TENANT + "\",\"principalId\":\"" + PRINCIPAL_A + "\","
                    + "\"correlationId\":\"stream-unknown-outcome\",\"streamKind\":\"AUDIO\","
                    + "\"providerHint\":\"" + provider.providerId() + "\",\"maximumBufferedBytes\":128,"
                    + "\"leaseDuration\":\"PT30S\",\"metadata\":{},\"governanceContext\":{"
                    + "\"consentId\":\"stream-consent\",\"purpose\":\"stream-test\",\"residency\":\"local\","
                    + "\"allowedRegions\":[\"local\"],\"retentionPolicy\":\"service-default\"}}";
            Response opened = send(client, base, "POST", "/api/v1/streams", "application/json",
                    "subject-A", false, null, openBody.getBytes(StandardCharsets.UTF_8));
            assertThat(opened.status()).as(opened.body()).isEqualTo(201);
            JsonNode registration = JSON.readTree(opened.body());
            String sessionId = registration.path("session").path("sessionId").asString();
            String streamToken = registration.path("connectionToken").asString();
            Response connected = send(client, base, "POST", "/api/v1/streams/" + sessionId + "/connect",
                    "application/json", "subject-A", false, streamToken, new byte[0]);
            assertThat(connected.status()).as(connected.body()).isEqualTo(200);

            byte[] frame = new byte[] {1, 2, 3};
            Response uncertain = send(client, base, "POST", "/api/v1/streams/" + sessionId + "/frames/0",
                    "application/octet-stream", "subject-A", false, streamToken, frame);
            JsonNode error = JSON.readTree(uncertain.body()).path("error");
            assertThat(uncertain.status()).isEqualTo(503);
            assertThat(error.path("code").asString()).isEqualTo("UNKNOWN_OUTCOME");
            assertThat(error.path("retryable").asBoolean()).isFalse();
            assertThat(uncertain.body()).doesNotContain("provider-private-detail");

            var persisted = runtime.stream(TENANT, sessionId).orElseThrow();
            assertThat(persisted.finality()).isEqualTo(
                    com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality.UNKNOWN);
            assertThat(persisted.inFlightSequence()).isZero();
            assertThat(provider.calls()).isEqualTo(1);
            String receiptPath = "/api/v1/streams/" + sessionId + "/terminal/0/receipt";
            Response receipt = send(client, base, "GET", receiptPath, null, "subject-A", false, streamToken, new byte[0]);
            assertThat(receipt.status()).as(receipt.body()).isEqualTo(200);
            var observed = JSON.readTree(receipt.body());
            assertThat(observed.path("frameOutcome").asString()).isEqualTo("UNKNOWN");
            assertThat(observed.path("sessionFinality").asString()).isEqualTo("UNKNOWN");
            assertThat(observed.path("attemptId").asString()).isEqualTo(persisted.inFlightAttemptId());
            assertThat(send(client, base, "GET", receiptPath, null, "subject-A", false,
                    "x".repeat(43), new byte[0]).status()).isEqualTo(403);
            now.set(now.get().plusSeconds(60));
            Response expired = send(client, base, "GET", receiptPath, null, "subject-A", false, streamToken, new byte[0]);
            assertThat(expired.status()).as(expired.body()).isEqualTo(200);
            assertThat(JSON.readTree(expired.body()).path("leaseExpired").asBoolean()).isTrue();
            assertThat(JSON.readTree(expired.body()).path("frameOutcome").asString()).isEqualTo("UNKNOWN");
            consent.active.set(false);
            assertThat(send(client, base, "GET", receiptPath, null, "subject-A", false, streamToken, new byte[0])
                    .status()).isEqualTo(403);
            consent.active.set(true);
            assertThat(send(client, base, "GET", receiptPath.replace("/0/", "/1/"), null,
                    "subject-A", false, streamToken, new byte[0]).status()).isEqualTo(409);
            assertSameNotFoundEnvelope(
                    send(client, base, "GET", receiptPath, null, "subject-B", true, streamToken, new byte[0]),
                    send(client, base, "GET", "/api/v1/streams/absent-session/terminal/0/receipt", null,
                            "subject-B", true, streamToken, new byte[0]));
            assertThat(provider.calls()).isEqualTo(1);
            assertThat(runtime.stream(TENANT, sessionId)).contains(persisted);
        } finally {
            try {
                if (server != null) server.stop(0);
                if (projectTimeline != null) projectTimeline.close();
                runtime.close();
            } finally {
                try (var paths = Files.walk(root)) {
                    for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(path);
                    }
                }
            }
        }
    }

    @Test
    void currentMembershipRevocationBlocksConnectFrameAndCloseBeforeEffects() throws Exception {
        var root = Files.createTempDirectory("media-http-stream-revocation-");
        var provider = new LocalAudioProvider();
        var streamStore = org.mockito.Mockito.spy(new LocalMediaRuntimeSupport.StreamStore());
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "test", 8093, 1_024, 128, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, true, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                streamStore,
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));
        var membershipGateway = new StreamMembershipGateway();
        HttpServer server = null;
        MediaDevProjectTimelineRuntime projectTimeline = null;
        try {
            StreamHttpServer http = streamHttpServer(runtime, membershipGateway);
            server = http.server();
            projectTimeline = http.projectTimeline();
            HttpClient client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String openBody = "{\"tenantId\":\"" + TENANT + "\",\"principalId\":\"" + PRINCIPAL_A + "\","
                    + "\"correlationId\":\"stream-membership-revocation\",\"streamKind\":\"AUDIO\","
                    + "\"providerHint\":\"" + provider.providerId() + "\",\"maximumBufferedBytes\":128,"
                    + "\"leaseDuration\":\"PT30S\",\"metadata\":{}}";
            Response opened = send(client, base, "POST", "/api/v1/streams", "application/json",
                    "subject-A", false, null, openBody.getBytes(StandardCharsets.UTF_8));
            assertThat(opened.status()).as(opened.body()).isEqualTo(201);
            JsonNode registration = JSON.readTree(opened.body());
            String sessionId = registration.path("session").path("sessionId").asString();
            String streamToken = registration.path("connectionToken").asString();
            var beforeConnect = streamStore.find(TENANT, sessionId).orElseThrow();

            membershipGateway.setDecision(AuthGatewayClient.MembershipDecision.DENIED);
            Response deniedConnect = send(client, base, "POST", "/api/v1/streams/" + sessionId + "/connect",
                    "application/json", "subject-A", false, streamToken, new byte[0]);
            assertThat(deniedConnect.status()).as(deniedConnect.body()).isEqualTo(403);
            assertThat(deniedConnect.body()).contains("WORKSPACE_ACCESS_DENIED");
            assertThat(streamStore.find(TENANT, sessionId).orElseThrow()).isEqualTo(beforeConnect);
            assertThat(provider.calls()).isZero();
            org.mockito.Mockito.verify(streamStore, org.mockito.Mockito.never()).connect(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.any());

            membershipGateway.setDecision(AuthGatewayClient.MembershipDecision.ALLOWED);
            Response connected = send(client, base, "POST", "/api/v1/streams/" + sessionId + "/connect",
                    "application/json", "subject-A", false, streamToken, new byte[0]);
            assertThat(connected.status()).as(connected.body()).isEqualTo(200);
            var beforeFrame = streamStore.find(TENANT, sessionId).orElseThrow();
            org.mockito.Mockito.clearInvocations(streamStore);

            membershipGateway.setDecision(AuthGatewayClient.MembershipDecision.DENIED);
            Response deniedFrame = send(client, base, "POST", "/api/v1/streams/" + sessionId + "/frames/0",
                    "application/octet-stream", "subject-A", false, streamToken, new byte[] {1, 2, 3});
            assertThat(deniedFrame.status()).as(deniedFrame.body()).isEqualTo(403);
            assertThat(deniedFrame.body()).contains("WORKSPACE_ACCESS_DENIED");
            assertThat(streamStore.find(TENANT, sessionId).orElseThrow()).isEqualTo(beforeFrame);
            assertThat(provider.calls()).isZero();
            org.mockito.Mockito.verify(streamStore, org.mockito.Mockito.never()).beginFrame(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(0L),
                    org.mockito.ArgumentMatchers.anyString());

            membershipGateway.setDecision(AuthGatewayClient.MembershipDecision.ALLOWED);
            Response accepted = send(client, base, "POST", "/api/v1/streams/" + sessionId + "/frames/0",
                    "application/octet-stream", "subject-A", false, streamToken, new byte[] {1, 2, 3});
            assertThat(accepted.status()).as(accepted.body()).isEqualTo(202);
            assertThat(provider.calls()).isEqualTo(1);
            var beforeClose = streamStore.find(TENANT, sessionId).orElseThrow();
            org.mockito.Mockito.clearInvocations(streamStore);

            membershipGateway.setDecision(AuthGatewayClient.MembershipDecision.DENIED);
            Response deniedClose = send(client, base, "POST", "/api/v1/streams/" + sessionId + "/close",
                    "application/json", "subject-A", false, streamToken, new byte[0]);
            assertThat(deniedClose.status()).as(deniedClose.body()).isEqualTo(403);
            assertThat(deniedClose.body()).contains("WORKSPACE_ACCESS_DENIED");
            assertThat(streamStore.find(TENANT, sessionId).orElseThrow()).isEqualTo(beforeClose);
            assertThat(provider.calls()).isEqualTo(1);
            org.mockito.Mockito.verify(streamStore, org.mockito.Mockito.never()).reserveProviderClose(
                    org.mockito.ArgumentMatchers.any());

            assertThat(membershipGateway.lookups()).hasSize(7);
            assertThat(membershipGateway.lookups()).allSatisfy(lookup -> {
                assertThat(lookup.workspaceId()).isEqualTo(WORKSPACE);
                assertThat(lookup.scopes()).containsExactly(MediaSharedWorkspaceMembership.OPEN_STREAM_SCOPE);
                assertThat(lookup.tenantId()).isEqualTo(TENANT);
            });
            String requestBearer = signedJwt("subject-A");
            assertThat(membershipGateway.lookups()).allSatisfy(
                    lookup -> assertThat(lookup.bearerToken()).isEqualTo(requestBearer));
            assertThat(streamStore.find(TENANT, sessionId).orElseThrow().toString()).doesNotContain(requestBearer);
        } finally {
            try {
                if (server != null) server.stop(0);
                if (projectTimeline != null) projectTimeline.close();
                runtime.close();
            } finally {
                try (var paths = Files.walk(root)) {
                    for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(path);
                    }
                }
            }
        }
    }

    @Test
    void streamFrameRevocationAfterPreBodyAuthorizationStopsBeforeFrameReservation() throws Exception {
        var root = Files.createTempDirectory("media-http-stream-body-revocation-");
        var provider = new LocalAudioProvider();
        var streamStore = org.mockito.Mockito.spy(new LocalMediaRuntimeSupport.StreamStore());
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "test", 8093, 1_024, 128, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, true, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                streamStore,
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));
        var membershipGateway = new StreamMembershipGateway();
        HttpServer server = null;
        MediaDevProjectTimelineRuntime projectTimeline = null;
        try {
            StreamHttpServer http = streamHttpServer(runtime, membershipGateway);
            server = http.server();
            projectTimeline = http.projectTimeline();
            HttpClient client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String openBody = "{\"tenantId\":\"" + TENANT + "\",\"principalId\":\"" + PRINCIPAL_A + "\","
                    + "\"correlationId\":\"stream-body-revocation\",\"streamKind\":\"AUDIO\","
                    + "\"providerHint\":\"" + provider.providerId() + "\",\"maximumBufferedBytes\":128,"
                    + "\"leaseDuration\":\"PT30S\",\"metadata\":{}}";
            Response opened = send(client, base, "POST", "/api/v1/streams", "application/json",
                    "subject-A", false, null, openBody.getBytes(StandardCharsets.UTF_8));
            assertThat(opened.status()).as(opened.body()).isEqualTo(201);
            JsonNode registration = JSON.readTree(opened.body());
            String sessionId = registration.path("session").path("sessionId").asString();
            String streamToken = registration.path("connectionToken").asString();
            Response connected = send(client, base, "POST", "/api/v1/streams/" + sessionId + "/connect",
                    "application/json", "subject-A", false, streamToken, new byte[0]);
            assertThat(connected.status()).as(connected.body()).isEqualTo(200);

            var beforeFrame = streamStore.find(TENANT, sessionId).orElseThrow();
            org.mockito.Mockito.clearInvocations(streamStore);
            membershipGateway.allowNextLookupThenDeny();
            Response revokedDuringBody = send(client, base, "POST",
                    "/api/v1/streams/" + sessionId + "/frames/0", "application/octet-stream",
                    "subject-A", false, streamToken, new byte[] {1, 2, 3});

            assertThat(revokedDuringBody.status()).as(revokedDuringBody.body()).isEqualTo(403);
            assertThat(revokedDuringBody.body()).contains("WORKSPACE_ACCESS_DENIED");
            assertThat(membershipGateway.lookups()).hasSize(4);
            assertThat(membershipGateway.lookups()).allSatisfy(lookup -> {
                assertThat(lookup.workspaceId()).isEqualTo(WORKSPACE);
                assertThat(lookup.scopes()).containsExactly(MediaSharedWorkspaceMembership.OPEN_STREAM_SCOPE);
                assertThat(lookup.tenantId()).isEqualTo(TENANT);
            });
            assertThat(streamStore.find(TENANT, sessionId).orElseThrow()).isEqualTo(beforeFrame);
            assertThat(provider.calls()).isZero();
            org.mockito.Mockito.verify(streamStore, org.mockito.Mockito.never()).beginFrame(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(0L),
                    org.mockito.ArgumentMatchers.anyString());
        } finally {
            try {
                if (server != null) server.stop(0);
                if (projectTimeline != null) projectTimeline.close();
                runtime.close();
            } finally {
                try (var paths = Files.walk(root)) {
                    for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(path);
                    }
                }
            }
        }
    }

    @Test
    void unavailableCurrentMembershipFailsClosedBeforeStreamMutation() throws Exception {
        var root = Files.createTempDirectory("media-http-stream-membership-unavailable-");
        var provider = new LocalAudioProvider();
        var streamStore = org.mockito.Mockito.spy(new LocalMediaRuntimeSupport.StreamStore());
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "test", 8093, 1_024, 128, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, true, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                streamStore,
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(provider));
        var membershipGateway = new StreamMembershipGateway();
        HttpServer server = null;
        MediaDevProjectTimelineRuntime projectTimeline = null;
        try {
            StreamHttpServer http = streamHttpServer(runtime, membershipGateway);
            server = http.server();
            projectTimeline = http.projectTimeline();
            HttpClient client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String openBody = "{\"tenantId\":\"" + TENANT + "\",\"principalId\":\"" + PRINCIPAL_A + "\","
                    + "\"correlationId\":\"stream-membership-unavailable\",\"streamKind\":\"AUDIO\","
                    + "\"providerHint\":\"" + provider.providerId() + "\",\"maximumBufferedBytes\":128,"
                    + "\"leaseDuration\":\"PT30S\",\"metadata\":{}}";
            Response opened = send(client, base, "POST", "/api/v1/streams", "application/json",
                    "subject-A", false, null, openBody.getBytes(StandardCharsets.UTF_8));
            assertThat(opened.status()).as(opened.body()).isEqualTo(201);
            JsonNode registration = JSON.readTree(opened.body());
            String sessionId = registration.path("session").path("sessionId").asString();
            String streamToken = registration.path("connectionToken").asString();
            var beforeConnect = streamStore.find(TENANT, sessionId).orElseThrow();
            org.mockito.Mockito.clearInvocations(streamStore);

            membershipGateway.setUnavailable(true);
            Response unavailable = send(client, base, "POST", "/api/v1/streams/" + sessionId + "/connect",
                    "application/json", "subject-A", false, streamToken, new byte[0]);
            assertThat(unavailable.status()).as(unavailable.body()).isEqualTo(503);
            assertThat(unavailable.body()).contains("WORKSPACE_AUTHORITY_UNAVAILABLE");
            assertThat(streamStore.find(TENANT, sessionId).orElseThrow()).isEqualTo(beforeConnect);
            assertThat(provider.calls()).isZero();
            org.mockito.Mockito.verify(streamStore, org.mockito.Mockito.never()).connect(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.any());
            assertThat(membershipGateway.lookups()).hasSize(2);
        } finally {
            try {
                if (server != null) server.stop(0);
                if (projectTimeline != null) projectTimeline.close();
                runtime.close();
            } finally {
                try (var paths = Files.walk(root)) {
                    for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(path);
                    }
                }
            }
        }
    }

    private static Response send(HttpClient client, String base, String method, String path,
            String contentType, String subject, boolean forgePrincipal, String streamToken, byte[] body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path))
                .header("Authorization", "Bearer " + signedJwt(subject))
                .header("X-Tenant-Id", TENANT);
        if (contentType != null) request.header("Content-Type", contentType);
        if (forgePrincipal) request.header("X-Principal-Id", "subject-A");
        if (streamToken != null) request.header("X-Stream-Token", streamToken);
        if ("GET".equals(method)) request.GET();
        else request.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        return new Response(response.statusCode(), response.body());
    }

    private static StreamHttpServer streamHttpServer(
            MediaRuntime runtime, StreamMembershipGateway gateway) throws Exception {
        ManagedProjectTimelineStore timelineStore = org.mockito.Mockito.mock(
                ManagedProjectTimelineStore.class,
                org.mockito.Mockito.withSettings().extraInterfaces(MediaWorkspaceSelectionStore.class));
        MediaWorkspaceSelectionStore selections = (MediaWorkspaceSelectionStore) timelineStore;
        org.mockito.Mockito.when(selections.selectedWorkspace(new Actor(TENANT, PRINCIPAL_A)))
                .thenReturn(Optional.of(WORKSPACE));
        MediaDevProjectTimelineRuntime projectTimeline = new MediaDevProjectTimelineRuntime(timelineStore);
        MediaSharedWorkspaceMembership membership = new MediaSharedWorkspaceMembership(gateway, CLOCK);
        MediaHttpHandler handler = new MediaHttpHandler(runtime, null, null, projectTimeline)
                .withCanonicalProjectListAuthorities(
                        membership, new MediaSharedProjectListPolicy(null, CLOCK), CLOCK);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", new MediaSecurityFilter(handler, "test", Map.of(), CLOCK, oidcVerifier()));
        server.start();
        return new StreamHttpServer(server, projectTimeline);
    }

    private static void assertSameNotFoundEnvelope(Response actual, Response absent) throws Exception {
        assertThat(actual.status()).isEqualTo(404);
        assertThat(absent.status()).isEqualTo(404);
        JsonNode actualEnvelope = JSON.readTree(actual.body());
        JsonNode absentEnvelope = JSON.readTree(absent.body());
        assertThat(actualEnvelope.path("error")).isEqualTo(absentEnvelope.path("error"));
        assertThat(actualEnvelope.path("meta").path("apiVersion"))
                .isEqualTo(absentEnvelope.path("meta").path("apiVersion"));
    }

    private static String signedJwt(String subject) {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .audience(AUDIENCE)
                .subject(subject)
                .issueTime(Date.from(CLOCK.instant()))
                .expirationTime(Date.from(CLOCK.instant().plusSeconds(300)))
                .claim("typ", "Bearer")
                .claim("tenant_id", TENANT)
                .claim("realm_access", Map.of("roles", STREAM_PERMISSIONS.stream().sorted().toList()))
                .build();
        return OidcTestSupport.signRs256(OIDC_KEY, claims);
    }

    private static OidcAccessTokenVerifier oidcVerifier() {
        OidcConfig config = OidcConfig.of(ISSUER, AUDIENCE,
                java.net.URI.create("https://media-test-issuer.example/certs"));
        FakeIdp idp = new FakeIdp(OidcTestSupport.jwks(OIDC_KEY.toPublicJWK()));
        return new OidcAccessTokenVerifier(config, new OidcJwksCache(config, idp, CLOCK), CLOCK);
    }

    private record Response(int status, String body) { }

    private record StreamHttpServer(HttpServer server, MediaDevProjectTimelineRuntime projectTimeline) { }

    private record MembershipLookup(
            String workspaceId, List<String> scopes, String bearerToken, String tenantId) { }

    private static final class ReceiptConsentAuthority
            implements com.ghatana.media.runtime.MediaRuntimeContracts.MediaConsentAuthority {
        private final Clock clock;
        private final AtomicBoolean active = new AtomicBoolean(true);

        ReceiptConsentAuthority(Clock clock) { this.clock = clock; }
        @Override public String authorityId() { return "stream-test-consent"; }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public com.ghatana.media.runtime.MediaRuntimeContracts.ConsentDecision verify(
                String tenant, String principal,
                com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext governance, String operation) {
            if (!active.get() || !TENANT.equals(tenant) || !PRINCIPAL_A.equals(principal)
                    || !Set.of("stream-consent", "capture-consent").contains(governance.consentId())) {
                return com.ghatana.media.runtime.MediaRuntimeContracts.ConsentDecision.unverified();
            }
            Instant now = clock.instant();
            return new com.ghatana.media.runtime.MediaRuntimeContracts.ConsentDecision(true, authorityId(),
                    governance.consentId(), now, now.plusSeconds(120), Set.of(governance.purpose()),
                    Set.of("local"), false, false);
        }
    }

    private static final class StreamMembershipGateway implements IdentityContinuationGateway {
        private final AtomicReference<AuthGatewayClient.MembershipDecision> decision =
                new AtomicReference<>(AuthGatewayClient.MembershipDecision.ALLOWED);
        private final AtomicReference<AuthGatewayClient.MembershipDecision> decisionAfterNextAllowedLookup =
                new AtomicReference<>();
        private final AtomicBoolean unavailable = new AtomicBoolean();
        private final List<MembershipLookup> lookups = new CopyOnWriteArrayList<>();

        void setDecision(AuthGatewayClient.MembershipDecision next) { decision.set(next); }
        void allowNextLookupThenDeny() {
            decision.set(AuthGatewayClient.MembershipDecision.ALLOWED);
            decisionAfterNextAllowedLookup.set(AuthGatewayClient.MembershipDecision.DENIED);
        }
        void setUnavailable(boolean value) { unavailable.set(value); }
        List<MembershipLookup> lookups() { return List.copyOf(lookups); }
        @Override public boolean isEnabled() { return true; }

        @Override public Optional<AuthGatewayClient.WorkspaceMembershipResolutionOutcome> resolveMembership(
                AuthGatewayClient.WorkspaceMembershipResolveRequest request, String bearerToken, String tenantId) {
            lookups.add(new MembershipLookup(
                    request.workspaceId(), request.requestedScopes(), bearerToken, tenantId));
            if (unavailable.get()) return Optional.empty();
            AuthGatewayClient.MembershipDecision current = decision.get();
            if (current != AuthGatewayClient.MembershipDecision.ALLOWED) {
                return Optional.of(new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(
                        current, null, List.of(), null, null));
            }
            Instant now = CLOCK.instant();
            var outcome = new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(
                    current, MEMBERSHIP_REVISION, request.requestedScopes(), now, now.plusSeconds(120));
            AuthGatewayClient.MembershipDecision next = decisionAfterNextAllowedLookup.getAndSet(null);
            if (next != null) decision.set(next);
            return Optional.of(outcome);
        }

        @Override public Optional<AuthGatewayClient.ContinuationChallenge> createContinuation(
                AuthGatewayClient.ContinuationCreateRequest request) { return Optional.empty(); }
        @Override public Optional<AuthGatewayClient.ContinuationOutcome> completeContinuation(
                String continuationId, String requestId, String nonce, String bearerToken, String tenantId) {
            return Optional.empty();
        }
        @Override public Optional<AuthGatewayClient.ContinuationOutcome> readContinuation(
                String continuationId, String bearerToken, String tenantId) { return Optional.empty(); }
    }

    private static final class LocalAudioProvider implements MediaStreamingProvider {
        private final AtomicInteger calls = new AtomicInteger();
        private final boolean unknownOutcome;
        private final List<byte[]> payloads = new CopyOnWriteArrayList<>();

        private LocalAudioProvider() { this(false); }

        private LocalAudioProvider(boolean unknownOutcome) {
            this.unknownOutcome = unknownOutcome;
        }

        @Override public String providerId() { return "local-stream-identity-provider"; }
        @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.AUDIO); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }

        @Override
        public CompletableFuture<StreamAck> accept(StreamContext context,
                com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame frame) {
            calls.incrementAndGet();
            payloads.add(frame.payload());
            if (unknownOutcome) {
                return CompletableFuture.failedFuture(new IllegalStateException("provider-private-detail"));
            }
            return CompletableFuture.completedFuture(
                    new StreamAck(frame.sequence(), frame.payload().length, false));
        }

        int calls() { return calls.get(); }
    }
}
