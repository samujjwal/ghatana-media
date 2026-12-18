package com.ghatana.audio.video.common.platform;

import org.junit.jupiter.api.Test;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
            var deadlineBoundMembership = client.resolveMembership(resolve, "signed-user-token", "tenant-a",
                    Duration.ofSeconds(1));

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
            assertThat(deadlineBoundMembership).isPresent();
            assertThat(deadlineBoundMembership.orElseThrow().decision())
                    .isEqualTo(AuthGatewayClient.MembershipDecision.ALLOWED);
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
            assertThat(client.resolveMembership(resolve, "signed-user-token", "tenant-a", Duration.ofSeconds(1)))
                    .as("deadline-aware membership lookup caps the complete response body")
                    .isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void deadlineBoundMembershipResolutionUsesTheSuppliedTimeout() throws Exception {
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/auth/membership/resolve", exchange -> {
            try { Thread.sleep(250); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            try {
                respond(exchange, 200, "{\"decision\":\"ALLOWED\",\"membershipRevision\":\"rev\","
                        + "\"grantedScopes\":[\"media.operation-slice.list-projects.v1\"],\"checkedAt\":\""
                        + now + "\",\"membershipExpiresAt\":\"" + now.plusSeconds(60) + "\"}");
            } catch (IOException clientTimedOut) {
                // The request under test uses a shorter deadline and closes its response before this write.
            }
        });
        server.start();
        try {
            AuthGatewayClient client = new AuthGatewayClient("http://127.0.0.1:" + server.getAddress().getPort(),
                    HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(), true);
            var request = new AuthGatewayClient.WorkspaceMembershipResolveRequest("workspace-a",
                    java.util.List.of("media.operation-slice.list-projects.v1"));
            assertThat(client.resolveMembership(request, "signed-user-token", "tenant-a", Duration.ofMillis(20)))
                    .isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void membershipTimeoutAlsoBoundsAStalledResponseBody() throws Exception {
        var headersSent = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/auth/membership/resolve", exchange -> {
            try {
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                headersSent.countDown();
                release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            AuthGatewayClient client = new AuthGatewayClient("http://127.0.0.1:" + server.getAddress().getPort(),
                    HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(), true);
            var request = new AuthGatewayClient.WorkspaceMembershipResolveRequest("workspace-a",
                    java.util.List.of("media.operation-slice.list-projects.v1"));
            long started = System.nanoTime();
            assertThat(client.resolveMembership(request, "signed-user-token", "tenant-a", Duration.ofSeconds(1)))
                    .isEmpty();
            assertThat(headersSent.getCount()).isZero();
            assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4));
        } finally {
            release.countDown();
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
    void workloadDelegationUsesSeparateUserAndWorkerBearerCallsWithExactBindings() throws Exception {
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        String ref = "opaque-delegation-reference-123456";
        String allowed = "{\"decision\":\"ALLOWED\",\"delegationRef\":\"" + ref
                + "\",\"jobId\":\"job-123\",\"attempt\":1,"
                + "\"operationRef\":\"media.operation.job.submit.v1\",\"operationVersion\":1,"
                + "\"operationScope\":\"media.operation-slice.submit-job.v1\","
                + "\"membershipRevision\":\"membership-revision-9\",\"checkedAt\":\"" + now
                + "\",\"expiresAt\":\"" + now.plusSeconds(600) + "\"}";
        AtomicReference<String> createBody = new AtomicReference<>();
        AtomicReference<String> createAuthorization = new AtomicReference<>();
        AtomicReference<String> createTenant = new AtomicReference<>();
        AtomicReference<String> createCacheControl = new AtomicReference<>();
        AtomicReference<String> resolvePath = new AtomicReference<>();
        AtomicReference<String> resolveBody = new AtomicReference<>();
        AtomicReference<String> resolveAuthorization = new AtomicReference<>();
        AtomicReference<String> resolveTenant = new AtomicReference<>();
        AtomicReference<String> resolveCacheControl = new AtomicReference<>();
        AtomicReference<String> responseBody = new AtomicReference<>(allowed);
        AtomicReference<Integer> responseStatus = new AtomicReference<>(201);
        AtomicReference<String> responseCacheControl = new AtomicReference<>("no-store");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/auth/workload-delegations", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/resolve")) {
                resolvePath.set(path);
                resolveBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                resolveAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                resolveTenant.set(exchange.getRequestHeaders().getFirst("X-Tenant-ID"));
                resolveCacheControl.set(exchange.getRequestHeaders().getFirst("Cache-Control"));
                respond(exchange, responseStatus.get(), responseBody.get(), responseCacheControl.get());
                return;
            }
            createBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            createAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            createTenant.set(exchange.getRequestHeaders().getFirst("X-Tenant-ID"));
            createCacheControl.set(exchange.getRequestHeaders().getFirst("Cache-Control"));
            respond(exchange, responseStatus.get(), responseBody.get(), responseCacheControl.get());
        });
        server.start();
        try {
            AuthGatewayClient client = new AuthGatewayClient("http://127.0.0.1:" + server.getAddress().getPort(),
                    HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(), true);
            var create = new WorkloadDelegationGateway.CreateRequest("tenant-a", "principal-a", "workspace-a",
                    "media.operation.job.submit.v1", 1, "media.operation-slice.submit-job.v1",
                    "job-123", 1, now.plusSeconds(900));
            var issued = client.create(create, "signed-user-token");
            assertThat(issued).isPresent();
            assertThat(issued.orElseThrow().decision()).isEqualTo(WorkloadDelegationGateway.Decision.ALLOWED);
            assertThat(issued.orElseThrow().matches(create)).isTrue();
            assertThat(createBody.get()).isEqualTo("{\"expectedTenantId\":\"tenant-a\","
                    + "\"expectedPrincipalId\":\"principal-a\",\"workspaceId\":\"workspace-a\","
                    + "\"operationRef\":\"media.operation.job.submit.v1\",\"operationVersion\":1,"
                    + "\"operationScope\":\"media.operation-slice.submit-job.v1\","
                    + "\"jobId\":\"job-123\",\"attempt\":1,\"expiresAt\":\"" + now.plusSeconds(900) + "\"}");
            assertThat(createAuthorization.get()).isEqualTo("Bearer signed-user-token");
            assertThat(createTenant.get()).isNull();
            assertThat(createCacheControl.get()).isEqualTo("no-store");

            responseStatus.set(200);
            var resolve = new WorkloadDelegationGateway.ResolveRequest("tenant-a", "principal-a", "workspace-a",
                    ref, "job-123", 1,
                    "media.operation.job.submit.v1", 1, "media.operation-slice.submit-job.v1");
            var resolved = client.resolve(resolve, "worker-access-token");
            assertThat(resolved).isPresent();
            assertThat(resolved.orElseThrow().matches(resolve)).isTrue();
            assertThat(resolvePath.get()).isEqualTo("/api/v1/auth/workload-delegations/" + ref + "/resolve");
            assertThat(resolveBody.get()).isEqualTo("{\"expectedTenantId\":\"tenant-a\","
                    + "\"expectedPrincipalId\":\"principal-a\",\"expectedWorkspaceId\":\"workspace-a\","
                    + "\"jobId\":\"job-123\",\"attempt\":1,"
                    + "\"operationRef\":\"media.operation.job.submit.v1\",\"operationVersion\":1,"
                    + "\"operationScope\":\"media.operation-slice.submit-job.v1\"}");
            assertThat(resolveAuthorization.get()).isEqualTo("Bearer worker-access-token");
            assertThat(resolveTenant.get()).isNull();
            assertThat(resolveCacheControl.get()).isEqualTo("no-store");

            responseStatus.set(200);
            responseBody.set("{\"decision\":\"DENIED\"}");
            assertThat(client.resolve(resolve, "worker-access-token").orElseThrow().decision())
                    .isEqualTo(WorkloadDelegationGateway.Decision.DENIED);
            responseStatus.set(409);
            responseBody.set("{\"decision\":\"EXPIRED\"}");
            assertThat(client.create(create, "signed-user-token").orElseThrow().decision())
                    .isEqualTo(WorkloadDelegationGateway.Decision.EXPIRED);
            responseStatus.set(503);
            assertThat(client.resolve(resolve, "worker-access-token")).isEmpty();
            responseStatus.set(200);
            responseBody.set(allowed.replace("job-123", "other-job"));
            assertThat(client.resolve(resolve, "worker-access-token")).isEmpty();
            responseBody.set(allowed);
            responseCacheControl.set("private, max-age=1");
            assertThat(client.resolve(resolve, "worker-access-token")).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void workloadDelegationTimesOutWhenResponseBodyStallsAfterHeaders() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(2);
        var release = new java.util.concurrent.CountDownLatch(1);
        var serverWorkers = java.util.concurrent.Executors.newFixedThreadPool(2);
        var callers = java.util.concurrent.Executors.newFixedThreadPool(2);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverWorkers);
        server.createContext("/api/v1/auth/workload-delegations", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                entered.countDown();
                release.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            AuthGatewayClient client = new AuthGatewayClient("http://127.0.0.1:" + server.getAddress().getPort(),
                    HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(), true);
            var create = new WorkloadDelegationGateway.CreateRequest("tenant-a", "principal-a", "workspace-a",
                    "media.operation.job.submit.v1", 1, "media.operation-slice.submit-job.v1",
                    "job-123", 1, Instant.now().plusSeconds(60));
            var resolve = new WorkloadDelegationGateway.ResolveRequest("tenant-a", "principal-a", "workspace-a",
                    "opaque-delegation-reference-123456", "job-123", 1, "media.operation.job.submit.v1", 1,
                    "media.operation-slice.submit-job.v1");
            var creation = callers.submit(() -> client.create(create, "signed-user-token"));
            var resolution = callers.submit(() -> client.resolve(resolve, "worker-access-token"));
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(creation.get(8, java.util.concurrent.TimeUnit.SECONDS)).isEmpty();
            assertThat(resolution.get(8, java.util.concurrent.TimeUnit.SECONDS)).isEmpty();
        } finally {
            release.countDown();
            server.stop(0);
            callers.shutdownNow();
            serverWorkers.shutdownNow();
        }
    }

    @Test
    void workloadDelegationRequestsRejectUnboundedOrMismatchedIdentityFields() {
        assertThatThrownBy(() -> new WorkloadDelegationGateway.CreateRequest("tenant-a", "principal-a",
                "workspace-a", "wrong.operation", 1,
                "media.operation-slice.submit-job.v1", "job-123", 1, Instant.now().plusSeconds(60)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WorkloadDelegationGateway.ResolveRequest("tenant-a", "principal-a",
                "workspace-a", "short", "job-123", 0,
                "media.operation.job.submit.v1", 1, "media.operation-slice.submit-job.v1"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(WorkloadDelegationGateway.Outcome.denied(WorkloadDelegationGateway.Decision.DENIED).decision())
                .isEqualTo(WorkloadDelegationGateway.Decision.DENIED);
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
