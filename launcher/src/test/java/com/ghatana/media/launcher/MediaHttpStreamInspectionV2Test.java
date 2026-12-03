package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamAck;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionReadSnapshot;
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
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/** Focused loopback test for the PXD-278 DEV_ONLY point-in-time stream observation. */
class MediaHttpStreamInspectionV2Test {
    private static final String TENANT = "tenant-stream-inspection";
    private static final String OWNER = "principal-stream-inspection";
    private static final String DEV_SECRET = "stream-inspection-dev-secret-at-least-32-bytes";
    private static final String DEV_ISSUER = "urn:ghatana:media:dev-only";
    private static final String DEV_AUDIENCE = "ghatana-media-dev";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-30T12:00:00Z"), ZoneOffset.UTC);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void returnsExactSnapshotUnknownAndScopedAbsenceWithoutChangingCanonicalRoute() throws Exception {
        var root = Files.createTempDirectory("media-stream-inspect-v2-");
        var streamStore = spy(new LocalMediaRuntimeSupport.StreamStore());
        var known = new StreamSessionReadSnapshot(
                "session-known", "CONNECTED", 4, Instant.parse("2026-11-30T11:59:59Z"));
        var unknown = new StreamSessionReadSnapshot(
                "session-unknown", "FUTURE_STATE", 5, Instant.parse("2026-11-30T12:00:00Z"));
        doAnswer(invocation -> {
            String tenant = invocation.getArgument(0);
            String principal = invocation.getArgument(1);
            String sessionId = invocation.getArgument(2);
            if ("session-unavailable".equals(sessionId)) {
                throw new UnsupportedOperationException("exact receipt is unsupported");
            }
            if (!TENANT.equals(tenant) || !OWNER.equals(principal)) {
                return java.util.Optional.empty();
            }
            return switch (sessionId) {
                case "session-known" -> java.util.Optional.of(known);
                case "session-unknown" -> java.util.Optional.of(unknown);
                default -> java.util.Optional.empty();
            };
        }).when(streamStore).readStateSnapshot(anyString(), anyString(), anyString());

        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "dev", 8093, 1_024, 128, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, true, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                streamStore,
                null,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(new LocalAudioProvider()));
        HttpServer server = null;
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", new MediaSecurityFilter(
                    new MediaHttpHandler(runtime), "dev", devEnvironment(), CLOCK));
            server.start();
            HttpClient client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();

            Response observed = send(client, base, "/api/v2/streams/session-known", OWNER);
            assertThat(observed.status()).as(observed.body()).isEqualTo(200);
            JsonNode result = JSON.readTree(observed.body());
            assertThat(result.properties().stream().map(Map.Entry::getKey).toList())
                    .containsExactlyInAnyOrder("sessionId", "observation", "observedAt", "readVersion");
            assertThat(result.path("sessionId").asString()).isEqualTo("session-known");
            assertThat(result.path("observation").path("disposition").asString()).isEqualTo("OBSERVED");
            assertThat(result.path("observation").path("canonicalStateRef").asString())
                    .endsWith("/stateDefinitions/CONNECTED");
            assertThat(result.path("observation").path("stateAuthorityRef").asString())
                    .isEqualTo(known.stateAuthorityRef());
            assertThat(result.path("observation").path("stateEvidenceRef").asString())
                    .isEqualTo(known.stateEvidenceRef());
            assertThat(result.path("readVersion").asString()).isEqualTo(known.readVersion());
            assertThat(result.path("observedAt").asString()).isEqualTo(known.observedAt().toString());
            assertThat(result.has("tenantId")).isFalse();
            assertThat(result.has("principalId")).isFalse();
            assertThat(result.has("version")).isFalse();
            assertThat(result.has("connectionToken")).isFalse();

            Response unknownState = send(client, base, "/api/v2/streams/session-unknown", OWNER);
            assertThat(unknownState.status()).isEqualTo(200);
            JsonNode unknownResult = JSON.readTree(unknownState.body());
            assertThat(unknownResult.path("observation").properties().stream()
                    .map(Map.Entry::getKey).toList()).containsExactly("disposition");
            assertThat(unknownResult.path("observation").path("disposition").asString()).isEqualTo("UNKNOWN");
            assertThat(unknownResult.path("readVersion").asString()).isEqualTo(unknown.readVersion());
            assertThat(unknownResult.path("observedAt").asString()).isEqualTo(unknown.observedAt().toString());

            clearInvocations(streamStore);
            Response denied = send(client, base, "/api/v2/streams/session-known", OWNER, false);
            assertThat(denied.status()).isEqualTo(403);
            assertThat(JSON.readTree(denied.body()).path("error").path("code").asString())
                    .isEqualTo("ACCESS_DENIED");
            verify(streamStore, never()).readStateSnapshot(TENANT, OWNER, "session-known");

            Response foreign = send(client, base, "/api/v2/streams/session-known", "foreign-principal");
            Response absent = send(client, base, "/api/v2/streams/absent-session", OWNER);
            assertThat(foreign.status()).isEqualTo(404);
            assertThat(absent.status()).isEqualTo(404);
            assertThat(JSON.readTree(foreign.body()).path("error").path("code").asString())
                    .isEqualTo("NOT_FOUND_IN_CALLER_SCOPE");
            assertThat(JSON.readTree(foreign.body()).path("error"))
                    .isEqualTo(JSON.readTree(absent.body()).path("error"));
            assertThat(foreign.body()).doesNotContain("session-known");

            Response unavailable = send(client, base, "/api/v2/streams/session-unavailable", OWNER);
            assertThat(unavailable.status()).isEqualTo(503);
            assertThat(JSON.readTree(unavailable.body()).path("error").path("code").asString())
                    .isEqualTo("UNAVAILABLE");

            Response legacy = send(client, base, "/api/v1/streams/session-known", OWNER);
            assertThat(legacy.status()).isEqualTo(404);
            assertThat(JSON.readTree(legacy.body()).path("error").path("code").asString())
                    .isEqualTo("STREAM_NOT_FOUND");
            verifyBuiltSdkWhenConfigured(base, observed.body(), unknownState.body());
        } finally {
            if (server != null) server.stop(0);
            runtime.close();
        }
    }

    private static void verifyBuiltSdkWhenConfigured(String base, String observed, String unknown) throws Exception {
        String sdk = System.getenv("MEDIA_DEV_STREAM_INSPECTION_SDK");
        if (sdk == null || sdk.isBlank()) return;
        Path module = Path.of(sdk).toAbsolutePath();
        assertThat(Files.isRegularFile(module)).as("build the stream inspection SDK before running its HTTP check").isTrue();
        Path output = Files.createTempFile("media-stream-inspection-sdk-", ".log");
        ProcessBuilder script = new ProcessBuilder("node", "--input-type=module", "-e", """
                import assert from 'node:assert/strict';
                import { pathToFileURL } from 'node:url';
                const { MediaDevOnlyStreamInspectionClient } = await import(pathToFileURL(process.argv[1]));
                const [baseUrl, tenantId, principalId, observed, unknown] = process.argv.slice(2);
                const readAs = (principal, token) => new MediaDevOnlyStreamInspectionClient({
                  baseUrl, tenantId, getAccessToken: () => token,
                  defaultHeaders: { 'X-Principal-Id': principal }, requestTimeoutMs: 5000,
                });
                const owner = readAs(principalId, process.env.MEDIA_INSPECTION_OWNER_TOKEN);
                assert.deepEqual(await owner.inspectStream('session-known'), JSON.parse(observed));
                assert.deepEqual(await owner.inspectStream('session-unknown'), JSON.parse(unknown));
                const foreign = readAs('foreign-principal', process.env.MEDIA_INSPECTION_FOREIGN_TOKEN);
                await assert.rejects(() => foreign.inspectStream('session-known'),
                  error => error.statusCode === 404 && error.detail?.code === 'NOT_FOUND_IN_CALLER_SCOPE');
                """, module.toString(), base, TENANT, OWNER, observed, unknown)
                .redirectErrorStream(true).redirectOutput(output.toFile());
        script.environment().put("MEDIA_INSPECTION_OWNER_TOKEN", signedDevJwt(OWNER));
        script.environment().put("MEDIA_INSPECTION_FOREIGN_TOKEN", signedDevJwt("foreign-principal"));
        Process child = null;
        try {
            child = script.start();
            assertThat(child.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)).as("SDK HTTP check timed out").isTrue();
            assertThat(child.exitValue()).as("SDK HTTP check: %s", Files.readString(output)).isZero();
        } finally {
            if (child != null && child.isAlive()) child.destroyForcibly();
            Files.deleteIfExists(output);
        }
    }

    private static Response send(HttpClient client, String base, String path, String subject) throws Exception {
        return send(client, base, path, subject, true);
    }

    private static Response send(HttpClient client, String base, String path, String subject,
                                 boolean includeProjectReadPermission) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + path))
                .header("Authorization", "Bearer " + signedDevJwt(subject, includeProjectReadPermission))
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        return new Response(response.statusCode(), response.body());
    }

    private static String signedDevJwt(String subject) throws Exception {
        return signedDevJwt(subject, true);
    }

    private static String signedDevJwt(String subject, boolean includeProjectReadPermission) throws Exception {
        String header = encode("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
        String payload = "{\"sub\":\"" + subject + "\",\"tenant_id\":\"" + TENANT
                + "\",\"iss\":\"" + DEV_ISSUER + "\",\"aud\":\"" + DEV_AUDIENCE
                + "\",\"dev_only\":true,\"exp\":" + CLOCK.instant().plusSeconds(300).getEpochSecond()
                + ",\"permissions\":["
                + (includeProjectReadPermission ? "\"media:project:dev:read\"," : "")
                + "\"media:stream:read\"]}";
        String signingInput = header + "." + encode(payload);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(DEV_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return signingInput + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, String> devEnvironment() {
        return Map.of("MEDIA_DEV_IDENTITY_ENABLED", "true", "MEDIA_DEV_JWT_HMAC_SECRET", DEV_SECRET);
    }

    private record Response(int status, String body) { }

    private static final class LocalAudioProvider implements MediaStreamingProvider {
        @Override public String providerId() { return "local-stream-inspection-provider"; }
        @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.AUDIO); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }
        @Override public CompletableFuture<StreamAck> accept(
                StreamContext context, com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame frame) {
            return CompletableFuture.completedFuture(new StreamAck(frame.sequence(), frame.payload().length, false));
        }
    }
}
