package com.ghatana.audio.video.common.platform;

import org.junit.jupiter.api.Test;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuthGatewayClientTest {

    @Test
    void identityContinuationUsesBoundedNoStoreCallsAndForwardsOnlyVerifiedCallInputs() throws Exception {
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        String continuationId = "continuation-123456789";
        String requestId = "request-123";
        String nonce = "n".repeat(43);
        AtomicReference<String> createBody = new AtomicReference<>();
        AtomicReference<String> completeBody = new AtomicReference<>();
        AtomicReference<String> completeAuthorization = new AtomicReference<>();
        AtomicReference<String> completeTenant = new AtomicReference<>();
        AtomicReference<String> readAuthorization = new AtomicReference<>();
        AtomicReference<String> readTenant = new AtomicReference<>();
        AtomicReference<String> resolveBody = new AtomicReference<>();
        AtomicReference<String> resolveAuthorization = new AtomicReference<>();
        AtomicReference<String> resolveTenant = new AtomicReference<>();
        AtomicReference<String> resolveRequestCacheControl = new AtomicReference<>();
        AtomicReference<String> resolveResponseCacheControl = new AtomicReference<>("no-store");
        AtomicReference<Integer> resolveResponseStatus = new AtomicReference<>(200);
        AtomicReference<String> resolveResponseBody = new AtomicReference<>("{\"decision\":\"ALLOWED\","
                + "\"membershipRevision\":\"revision-8\","
                + "\"grantedScopes\":[\"media.operation-slice.list-projects.v1\"],"
                + "\"checkedAt\":\"" + now + "\",\"membershipExpiresAt\":\""
                + now.plusSeconds(60) + "\"}");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/auth/continuations", exchange -> {
            if ("POST".equals(exchange.getRequestMethod())
                    && "/api/v1/auth/continuations".equals(exchange.getRequestURI().getPath())) {
                createBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                respond(exchange, 201, "{\"continuationId\":\"" + continuationId
                        + "\",\"requestId\":\"" + requestId
                        + "\",\"returnTargetRef\":\"media.return.first-use.project-list.v1\","
                        + "\"state\":\"PENDING\",\"expiresAt\":\"" + now.plusSeconds(120) + "\"}");
                return;
            }
            if (exchange.getRequestURI().getPath().endsWith("/complete")) {
                completeBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                completeAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                completeTenant.set(exchange.getRequestHeaders().getFirst("X-Tenant-ID"));
                respond(exchange, 200, allowedOutcome(continuationId, requestId, now));
                return;
            }
            readAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            readTenant.set(exchange.getRequestHeaders().getFirst("X-Tenant-ID"));
            respond(exchange, 200, allowedOutcome(continuationId, requestId, now.plusSeconds(1)));
        });
        server.createContext("/api/v1/auth/membership/resolve", exchange -> {
            resolveBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            resolveAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            resolveTenant.set(exchange.getRequestHeaders().getFirst("X-Tenant-ID"));
            resolveRequestCacheControl.set(exchange.getRequestHeaders().getFirst("Cache-Control"));
            respond(exchange, resolveResponseStatus.get(), resolveResponseBody.get(), resolveResponseCacheControl.get());
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            AuthGatewayClient client = new AuthGatewayClient(baseUrl,
                    HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(), true);
            var create = new AuthGatewayClient.ContinuationCreateRequest(requestId, nonce, "workspace-a",
                    java.util.List.of("media.operation-slice.list-projects.v1"),
                    "media.return.first-use.project-list.v1");
            var resolve = new AuthGatewayClient.WorkspaceMembershipResolveRequest("workspace-a",
                    java.util.List.of("media.operation-slice.list-projects.v1"));
            assertThatThrownBy(() -> new AuthGatewayClient.WorkspaceMembershipResolveRequest("workspace-a",
                    java.util.List.of())).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new AuthGatewayClient.WorkspaceMembershipResolveRequest("workspace-a",
                    java.util.stream.IntStream.range(0, 17).mapToObj(i -> "scope." + i).toList()))
                    .isInstanceOf(IllegalArgumentException.class);

            var challenge = client.createContinuation(create);
            var completion = client.completeContinuation(continuationId, requestId, nonce, "signed-user-token", "tenant-a");
            var readback = client.readContinuation(continuationId, "signed-user-token", "tenant-a");
            var resolvedMembership = client.resolveMembership(resolve, "signed-user-token", "tenant-a");

            assertThat(client.isEnabled()).isTrue();
            assertThat(challenge).isPresent();
            assertThat(challenge.orElseThrow().continuationId()).isEqualTo(continuationId);
            assertThat(completion).isPresent();
            assertThat(completion.orElseThrow().decision()).isEqualTo(AuthGatewayClient.MembershipDecision.ALLOWED);
            assertThat(readback).isPresent();
            assertThat(readback.orElseThrow().checkedAt()).isEqualTo(now.plusSeconds(1));
            assertThat(resolvedMembership).isPresent();
            assertThat(resolvedMembership.orElseThrow().decision()).isEqualTo(AuthGatewayClient.MembershipDecision.ALLOWED);
            assertThat(resolvedMembership.orElseThrow().membershipRevision()).isEqualTo("revision-8");
            assertThat(resolveBody.get()).isEqualTo("{\"workspaceId\":\"workspace-a\","
                    + "\"requestedScopes\":[\"media.operation-slice.list-projects.v1\"]}");
            assertThat(resolveAuthorization.get()).isEqualTo("Bearer signed-user-token");
            assertThat(resolveTenant.get()).isEqualTo("tenant-a");
            assertThat(resolveRequestCacheControl.get()).isEqualTo("no-store");
            assertThat(createBody.get()).contains("\"workspaceId\":\"workspace-a\"")
                    .contains("\"requestedScopes\":[\"media.operation-slice.list-projects.v1\"]")
                    .doesNotContain("principalId", "tenantId");
            assertThat(completeBody.get()).isEqualTo("{\"requestId\":\"request-123\",\"nonce\":\"" + nonce + "\"}");
            assertThat(completeAuthorization.get()).isEqualTo("Bearer signed-user-token");
            assertThat(readAuthorization.get()).isEqualTo("Bearer signed-user-token");
            assertThat(completeTenant.get()).isEqualTo("tenant-a");
            assertThat(readTenant.get()).isEqualTo("tenant-a");

            resolveResponseBody.set("{\"decision\":\"DENIED\"}");
            assertThat(client.resolveMembership(resolve, "signed-user-token", "tenant-a").orElseThrow().decision())
                    .isEqualTo(AuthGatewayClient.MembershipDecision.DENIED);
            for (String nonAllow : java.util.List.of("UNAVAILABLE", "UNKNOWN")) {
                resolveResponseBody.set("{\"decision\":\"" + nonAllow + "\"}");
                assertThat(client.resolveMembership(resolve, "signed-user-token", "tenant-a").orElseThrow().decision())
                        .isEqualTo(AuthGatewayClient.MembershipDecision.valueOf(nonAllow));
            }
            resolveResponseBody.set("{\"decision\":\"DENIED\",\"membershipRevision\":\"hidden\"}");
            assertThat(client.resolveMembership(resolve, "signed-user-token", "tenant-a")).isEmpty();
            resolveResponseBody.set("{\"decision\":\"ALLOWED\",\"membershipRevision\":\"rev\","
                    + "\"grantedScopes\":[\"media.operation-slice.list-projects.v1\","
                    + "\"media.operation-slice.mutate-projects.v1\"],\"checkedAt\":\"" + now
                    + "\",\"membershipExpiresAt\":\"" + now.plusSeconds(60) + "\"}");
            var supersetMembership = client.resolveMembership(resolve, "signed-user-token", "tenant-a");
            assertThat(supersetMembership).isPresent();
            assertThat(supersetMembership.orElseThrow().grantedScopes())
                    .containsExactly("media.operation-slice.list-projects.v1");
            resolveResponseBody.set("{\"decision\":\"ALLOWED\",\"membershipRevision\":\"rev\","
                    + "\"grantedScopes\":[\"media.operation-slice.mutate-projects.v1\"],"
                    + "\"checkedAt\":\"" + now + "\",\"membershipExpiresAt\":\""
                    + now.plusSeconds(60) + "\"}");
            assertThat(client.resolveMembership(resolve, "signed-user-token", "tenant-a"))
                    .as("ALLOWED response missing the requested list-projects scope")
                    .isEmpty();
            resolveResponseBody.set("{\"decision\":\"ALLOWED\",\"membershipRevision\":\"rev\","
                    + "\"grantedScopes\":[\"media.operation-slice.list-projects.v1\"],"
                    + "\"checkedAt\":\"" + now + "\",\"membershipExpiresAt\":\""
                    + now.plusSeconds(60) + "\",\"receiptId\":\"forbidden\"}");
            assertThat(client.resolveMembership(resolve, "signed-user-token", "tenant-a")).isEmpty();
            resolveResponseBody.set("{\"decision\":\"ALLOWED\",\"membershipRevision\":\"rev\","
                    + "\"grantedScopes\":[\"media.operation-slice.list-projects.v1\"],"
                    + "\"checkedAt\":\"" + now + "\",\"membershipExpiresAt\":\""
                    + now.plusSeconds(60) + "\"}");
            resolveResponseCacheControl.set("private, max-age=1");
            assertThat(client.resolveMembership(resolve, "signed-user-token", "tenant-a")).isEmpty();
            resolveResponseCacheControl.set("no-store");
            for (int deniedStatus : java.util.List.of(401, 403)) {
                resolveResponseStatus.set(deniedStatus);
                assertThat(client.resolveMembership(resolve, "signed-user-token", "tenant-a").orElseThrow().decision())
                        .as("HTTP %s from the authenticated Shared gateway is an authorization denial", deniedStatus)
                        .isEqualTo(AuthGatewayClient.MembershipDecision.DENIED);
            }
            resolveResponseStatus.set(503);
            assertThat(client.resolveMembership(resolve, "signed-user-token", "tenant-a"))
                    .as("gateway outage remains unavailable, not a denial")
                    .isEmpty();
            resolveResponseStatus.set(200);
            resolveResponseBody.set("x".repeat(32 * 1024 + 1));
            assertThat(client.resolveMembership(resolve, "signed-user-token", "tenant-a")).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void productionTransportRejectsUnencryptedOrCredentialBearingGatewayUrls() {
        assertThat(new AuthGatewayClient("http://gateway.example.test", null, false).isEnabled()).isFalse();
        assertThat(new AuthGatewayClient("https://user:secret@gateway.example.test", null, false).isEnabled()).isFalse();
        assertThat(new AuthGatewayClient("https://gateway.example.test/auth", null, false).isEnabled()).isTrue();
    }

    @Test
    void parsesEscapedFieldsFromOneWellFormedValidationObject() {
        byte[] response = "{\"valid\":true,\"userId\":\"user\\\"-1\",\"email\":\"a\\\\b@example.test\",\"tenantId\":\"tenant-1\"}"
                .getBytes(StandardCharsets.UTF_8);

        assertThat(AuthGatewayClient.parseValidationResponse(response))
                .isEqualTo(new AuthGatewayClient.ValidationResult(
                        true, "user\"-1", "a\\b@example.test", "tenant-1"));
    }

    @Test
    void rejectsMalformedDuplicateAndTrailingValidationData() {
        assertThat(parse("{\"valid\":truex,\"tenantId\":\"tenant-1\"}")).isEqualTo(invalid());
        assertThat(parse("{\"valid\":false,\"valid\":true,\"tenantId\":\"tenant-1\"}")).isEqualTo(invalid());
        assertThat(parse("{\"valid\":true,\"tenantId\":\"tenant-1\"} false")).isEqualTo(invalid());
    }

    @Test
    void rejectsInvalidOrMissingTenantValidation() {
        assertThat(parse("{\"valid\":false,\"tenantId\":\"tenant-1\"}")).isEqualTo(invalid());
        assertThat(parse("{\"valid\":true,\"tenantId\":\" \"}")).isEqualTo(invalid());
        assertThat(parse("{\"valid\":true}")).isEqualTo(invalid());
    }

    @Test
    void rejectsValidResponseWithoutUsablePrincipal() {
        assertThat(parse("{\"valid\":true,\"tenantId\":\"tenant-1\"}")).isEqualTo(invalid());
        assertThat(parse("{\"valid\":true,\"userId\":7,\"tenantId\":\"tenant-1\"}"))
                .isEqualTo(invalid());
        assertThat(parse("{\"valid\":true,\"userId\":\" \",\"tenantId\":\"tenant-1\"}"))
                .isEqualTo(invalid());
        assertThat(parse("{\"valid\":true,\"userId\":\"platform\",\"tenantId\":\"tenant-1\"}"))
                .isEqualTo(invalid());
        assertThat(parse("{\"valid\":true,\"userId\":\" Unknown \",\"tenantId\":\"tenant-1\"}"))
                .isEqualTo(invalid());
    }

    @Test
    void rejectsValidationResponseAboveBoundedSize() {
        byte[] oversized = new byte[16 * 1024 + 1];
        assertThat(AuthGatewayClient.parseValidationResponse(oversized)).isEqualTo(invalid());
    }

    private static AuthGatewayClient.ValidationResult parse(String json) {
        return AuthGatewayClient.parseValidationResponse(json.getBytes(StandardCharsets.UTF_8));
    }

    private static AuthGatewayClient.ValidationResult invalid() {
        return new AuthGatewayClient.ValidationResult(false, null, null, null);
    }

    private static String allowedOutcome(String continuationId, String requestId, Instant checkedAt) {
        return "{\"continuationId\":\"" + continuationId + "\",\"requestId\":\"" + requestId
                + "\",\"returnTargetRef\":\"media.return.first-use.project-list.v1\","
                + "\"completionState\":\"COMPLETED\",\"decision\":\"ALLOWED\","
                + "\"receiptId\":\"receipt-1\",\"membershipRevision\":\"rev-4\","
                + "\"grantedScopes\":[\"media.operation-slice.list-projects.v1\"],"
                + "\"checkedAt\":\"" + checkedAt + "\",\"membershipExpiresAt\":\""
                + checkedAt.plusSeconds(60) + "\",\"continuationExpiresAt\":\""
                + checkedAt.plusSeconds(120) + "\"}";
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        respond(exchange, status, body, "no-store");
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body,
                                String cacheControl) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("Cache-Control", cacheControl);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
