package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;

import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Exercises authenticated resumable artifact intake through the declared HTTP routes. */
class MediaHttpUploadJourneyTest {
    private static final String TENANT = "http-upload-tenant";
    private static final String PRINCIPAL = "http-upload-owner";
    private static final String SECRET = "media-http-upload-test-secret-0123456789";
    private static final String ISSUER = "https://media-http-upload.example";
    private static final String AUDIENCE = "media-http-upload";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-05T20:00:00Z"), ZoneOffset.UTC);
    private static final Set<String> PERMISSIONS = Set.of(
            "media:artifact:create", "media:artifact:read", "media:artifact:write");
    private static final JsonMapper JSON = JsonMapper.builder()
            .addModules(tools.jackson.databind.cfg.MapperBuilder.findModules()).build();

    @Test
    void uploadFailsClosedWhenCurrentWorkspaceAuthorityIsUnavailable() throws Exception {
        Path root = Files.createTempDirectory("media-http-upload-authority-");
        MediaRuntime runtime = runtime(root);
        HttpServer server = null;
        try {
            server = server(runtime);
            byte[] content = "source-bytes".getBytes(StandardCharsets.UTF_8);
            UploadRequest request = new UploadRequest(TENANT, PRINCIPAL, "source.wav", "audio/wav",
                    content.length, sha256(content), "INTERNAL", Duration.ofMinutes(10), Map.of());
            HttpResponse<String> response = send(base(server), "POST", "/api/v1/artifacts/uploads",
                    uploadBody(request), PRINCIPAL, PERMISSIONS, "application/json", "upload-key-authority");
            assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
            assertThat(response.body()).contains("WORKSPACE_AUTHORITY_UNAVAILABLE");
            try (var uploadFiles = Files.list(root.resolve("uploads"))) {
                assertThat(uploadFiles.count()).isZero();
            }
        } finally {
            if (server != null) server.stop(0);
            runtime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void jobAndStreamCreationFailClosedWithoutCurrentWorkspaceOwnerAuthority() throws Exception {
        Path root = Files.createTempDirectory("media-http-producer-authority-");
        MediaRuntime runtime = runtime(root);
        HttpServer server = null;
        try {
            server = server(runtime);
            String job = "{\"requestId\":\"job-request\",\"tenantId\":\"" + TENANT
                    + "\",\"principalId\":\"" + PRINCIPAL
                    + "\",\"correlationId\":\"job-correlation\",\"artifactId\":\"source-artifact\",\"jobType\":\"VISION\",\"parameters\":{}}";
            HttpResponse<String> jobResponse = send(base(server), "POST", "/api/v1/jobs",
                    job.getBytes(StandardCharsets.UTF_8), PRINCIPAL, Set.of("media:job:create"),
                    "application/json", null);
            assertThat(jobResponse.statusCode()).as(jobResponse.body()).isEqualTo(503);
            assertThat(jobResponse.body()).contains("WORKSPACE_AUTHORITY_UNAVAILABLE");

            String stream = "{\"tenantId\":\"" + TENANT + "\",\"principalId\":\"" + PRINCIPAL
                    + "\",\"correlationId\":\"stream-correlation\",\"streamKind\":\"AUDIO\","
                    + "\"maximumBufferedBytes\":1024,\"leaseDuration\":\"PT5M\",\"metadata\":{}}";
            HttpResponse<String> streamResponse = send(base(server), "POST", "/api/v1/streams",
                    stream.getBytes(StandardCharsets.UTF_8), PRINCIPAL, Set.of("media:stream:create"),
                    "application/json", null);
            assertThat(streamResponse.statusCode()).as(streamResponse.body()).isEqualTo(503);
            assertThat(streamResponse.body()).contains("WORKSPACE_AUTHORITY_UNAVAILABLE");
        } finally {
            if (server != null) server.stop(0);
            runtime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void duplicateIdempotencyKeyHeadersAreRejectedBeforeUploadCreation() throws Exception {
        Path root = Files.createTempDirectory("media-http-upload-duplicate-key-");
        MediaRuntime runtime = runtime(root);
        HttpServer server = null;
        try {
            server = server(runtime);
            byte[] content = "valid-upload".getBytes(StandardCharsets.UTF_8);
            UploadRequest request = new UploadRequest(TENANT, PRINCIPAL, "source.wav", "audio/wav",
                    content.length, sha256(content), "INTERNAL", Duration.ofMinutes(10), Map.of());
            HttpResponse<String> unsupportedQuery = send(base(server), "POST",
                    "/api/v1/artifacts/uploads?cursor=x", uploadBody(request),
                    PRINCIPAL, PERMISSIONS, "application/json", "upload-key-query");
            assertThat(unsupportedQuery.statusCode()).as(unsupportedQuery.body()).isEqualTo(400);
            assertThat(unsupportedQuery.body()).contains("INVALID_REQUEST");
            try (var uploadFiles = Files.list(root.resolve("uploads"))) {
                assertThat(uploadFiles.count()).isZero();
            }

            HttpRequest duplicateKeyRequest = HttpRequest.newBuilder(
                            URI.create(base(server) + "/api/v1/artifacts/uploads"))
                    .header("Authorization", "Bearer " + signedJwt(PRINCIPAL, PERMISSIONS))
                    .header("X-Tenant-Id", TENANT)
                    .header("Content-Type", "application/json")
                    .header("Idempotency-Key", "upload-key-first")
                    .header("Idempotency-Key", "upload-key-second")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(uploadBody(request)))
                    .build();

            HttpResponse<String> response = HttpClient.newHttpClient().send(
                    duplicateKeyRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
            try (var uploadFiles = Files.list(root.resolve("uploads"))) {
                assertThat(uploadFiles.count()).isZero();
            }

            HttpResponse<String> singleKey = send(base(server), "POST", "/api/v1/artifacts/uploads",
                    uploadBody(request), PRINCIPAL, PERMISSIONS, "application/json", "upload-key-first");
            assertThat(singleKey.statusCode()).as(singleKey.body()).isEqualTo(503);
            assertThat(singleKey.body()).contains("WORKSPACE_AUTHORITY_UNAVAILABLE");
        } finally {
            if (server != null) server.stop(0);
            runtime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void idempotencyKeyEnforcesDeclaredMaximumBeforeUploadCreation() throws Exception {
        Path root = Files.createTempDirectory("media-http-upload-key-bound-");
        MediaRuntime runtime = runtime(root);
        HttpServer server = null;
        try {
            server = server(runtime);
            byte[] content = "valid-upload".getBytes(StandardCharsets.UTF_8);
            UploadRequest request = new UploadRequest(TENANT, PRINCIPAL, "source.wav", "audio/wav",
                    content.length, sha256(content), "INTERNAL", Duration.ofMinutes(10), Map.of());
            byte[] body = uploadBody(request);

            HttpResponse<String> atMaximum = send(base(server), "POST", "/api/v1/artifacts/uploads",
                    body, PRINCIPAL, PERMISSIONS, "application/json", "k".repeat(255));
            assertThat(atMaximum.statusCode()).as(atMaximum.body()).isEqualTo(503);
            assertThat(atMaximum.body()).contains("WORKSPACE_AUTHORITY_UNAVAILABLE");

            HttpResponse<String> oversized = send(base(server), "POST", "/api/v1/artifacts/uploads",
                    body, PRINCIPAL, PERMISSIONS, "application/json", "k".repeat(256));
            assertThat(oversized.statusCode()).as(oversized.body()).isEqualTo(400);
            assertThat(oversized.body()).contains("INVALID_REQUEST");
            try (var uploadFiles = Files.list(root.resolve("uploads"))) {
                assertThat(uploadFiles.count()).isZero();
            }
        } finally {
            if (server != null) server.stop(0);
            runtime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void malformedJsonPropertiesAreRejectedBeforeUploadCreation() throws Exception {
        Path root = Files.createTempDirectory("media-http-upload-duplicate-json-");
        MediaRuntime runtime = runtime(root);
        HttpServer server = null;
        try {
            server = server(runtime);
            String body = "{\"tenantId\":\"" + TENANT + "\",\"principalId\":\"" + PRINCIPAL
                    + "\",\"fileName\":\"source.wav\",\"contentType\":\"audio/wav\","
                    + "\"expectedSizeBytes\":1,\"expectedSha256\":\""
                    + sha256("x".getBytes(StandardCharsets.UTF_8))
                    + "\",\"classification\":\"INTERNAL\",\"retention\":\"PT10M\",\"metadata\":{}}";
            Map<String, Integer> oversizedMetadata = new java.util.LinkedHashMap<>();
            for (int index = 0; index < 65; index++) oversizedMetadata.put(Integer.toString(index), index);
            for (String invalid : java.util.List.of(
                    body.replace("{\"tenantId\"", "{\"tenantId\":\"other-tenant\",\"tenantId\""),
                    body.replace("\"expectedSizeBytes\":1", "\"expectedSizeBytes\":\"1\""),
                    body.replace("\"expectedSizeBytes\":1", "\"expectedSizeBytes\":1.000000000000001"),
                    body.replace("\"fileName\":\"source.wav\"", "\"fileName\":true"),
                    body.replace("\"retention\":\"PT10M\"", "\"retention\":600"),
                    body.replace("\"metadata\":{}", "\"metadata\":null"),
                    body.replace("\"metadata\":{}", "\"metadata\":" + JSON.writeValueAsString(oversizedMetadata)),
                    body.replace(",\"metadata\":{}", ""),
                    body.replace("\"metadata\":{}", "\"metadata\":{},\"absoluteExpiresAt\":\"2030-01-01T00:00:00Z\""))) {
                HttpResponse<String> response = send(base(server), "POST", "/api/v1/artifacts/uploads",
                        invalid.getBytes(StandardCharsets.UTF_8), PRINCIPAL, PERMISSIONS, "application/json",
                        "invalid-upload-json");
                assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
                assertThat(response.body()).contains("INVALID_REQUEST");
            }
            try (var uploadFiles = Files.list(root.resolve("uploads"))) {
                assertThat(uploadFiles.count()).isZero();
            }
        } finally {
            if (server != null) server.stop(0);
            runtime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private static byte[] uploadBody(UploadRequest request) {
        return JSON.writeValueAsBytes(Map.of(
                "tenantId", request.tenantId(), "principalId", request.principalId(),
                "fileName", request.fileName(), "contentType", request.contentType(),
                "expectedSizeBytes", request.expectedSizeBytes(), "expectedSha256", request.expectedSha256(),
                "classification", request.classification(), "retention", request.retention().toString(),
                "metadata", request.metadata()));
    }

    private static MediaRuntime runtime(Path root) {
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "test", 8093, 1_024, 128, 1_024,
                        Duration.ofSeconds(2), 1, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(false),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                java.util.List.of(new NoEffectProvider()),
                java.util.List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
    }

    private static HttpServer server(MediaRuntime runtime) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", new MediaSecurityFilter(
                new MediaHttpHandler(runtime), "test", jwtEnvironment(), CLOCK));
        server.start();
        return server;
    }

    private static String base(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static HttpResponse<String> send(String base, String method, String path, byte[] body,
            String principal, Set<String> permissions, String contentType, String idempotencyKey) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .header("Authorization", "Bearer " + signedJwt(principal, permissions))
                .header("X-Tenant-Id", TENANT);
        if (contentType != null) builder.header("Content-Type", contentType);
        if (idempotencyKey != null) builder.header("Idempotency-Key", idempotencyKey);
        HttpRequest.BodyPublisher publisher = body.length == 0
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body);
        builder.method(method, publisher);
        return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String signedJwt(String principal, Set<String> permissions) throws Exception {
        String header = encode("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
        String claims = permissions.stream().sorted().map(permission -> "\"" + permission + "\"")
                .collect(java.util.stream.Collectors.joining(","));
        String payload = encode("{\"sub\":\"" + principal + "\",\"tenant_id\":\"" + TENANT
                + "\",\"iss\":\"" + ISSUER + "\",\"aud\":\"" + AUDIENCE + "\",\"exp\":"
                + CLOCK.instant().plusSeconds(300).getEpochSecond() + ",\"permissions\":[" + claims + "]}");
        String signingInput = header + "." + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return signingInput + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, String> jwtEnvironment() {
        return Map.of("MEDIA_JWT_HMAC_SECRET_REFERENCE", "secret:env:JWT_SECRET",
                "MEDIA_JWT_ISSUER", ISSUER, "MEDIA_JWT_AUDIENCE", AUDIENCE, "JWT_SECRET", SECRET);
    }

    private static String sha256(byte[] content) throws Exception {
        return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    }

    private static final class NoEffectProvider implements MediaProcessingProvider {
        @Override public String providerId() { return "http-upload-no-effect"; }
        @Override public String providerVersion() { return "test-only"; }
        @Override public Set<JobType> capabilities() { return Set.of(JobType.TRANSCODE); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 0; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public java.util.concurrent.CompletableFuture<Map<String, Object>> process(
                ProcessingContext context) {
            throw new AssertionError("artifact upload must not invoke a processing provider");
        }
    }
}
