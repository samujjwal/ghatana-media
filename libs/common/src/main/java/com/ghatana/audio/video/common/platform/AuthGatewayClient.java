package com.ghatana.audio.video.common.platform;

import tools.jackson.core.JsonParser;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.CompletionStage;

/**
 * Singleton HTTP client for the platform auth-gateway service.
 *
 * <p>When {@code AUTH_GATEWAY_URL} is set, this client provides a fallback
 * token validation path for platform-issued tokens (e.g. cross-service calls
 * that bypass the Audio-Video local JWT secret). If the environment variable
 * is absent the client returns a disabled singleton that always reports
 * {@link ValidationResult#INVALID}.
 *
 * <p>Usage:
 * <pre>{@code
 *   AuthGatewayClient client = AuthGatewayClient.getInstance();
 *   AuthGatewayClient.ValidationResult result = client.validate(bearerToken, tenantId);
 *   if (result.valid()) {
 *     String userId = result.userId();   // non-null when valid
 *   }
 * }</pre>
 *
 * @doc.type class
 * @doc.purpose HTTP client for platform auth-gateway token validation
 * @doc.layer platform
 * @doc.pattern Singleton
 */
public final class AuthGatewayClient implements IdentityContinuationGateway, WorkloadDelegationGateway {

    private static final Logger LOG = LoggerFactory.getLogger(AuthGatewayClient.class);
    private static volatile AuthGatewayClient INSTANCE;
    private static final int MAX_VALIDATION_RESPONSE_BYTES = 16 * 1024;
    private static final int MAX_CONTINUATION_RESPONSE_BYTES = 32 * 1024;
    private static final JsonFactory JSON_FACTORY = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper(JSON_FACTORY);

    /**
     * Result of a token validation call to the auth-gateway.
     *
     * @param valid  true if the token is accepted by the platform
     * @param userId authenticated subject, non-null when {@code valid == true}
     * @param email  email associated with the token, may be null
     * @param tenantId tenant returned by the gateway, non-null when valid
     */
    public record ValidationResult(boolean valid, String userId, String email, String tenantId) {
        /** Stateless invalid singleton to avoid repeated allocation. */
        static final ValidationResult INVALID = new ValidationResult(false, null, null, null);
    }

    public enum MembershipDecision { ALLOWED, DENIED, UNAVAILABLE, UNKNOWN }

    public enum ContinuationState { PENDING, COMPLETED, EXPIRED, UNKNOWN }

    /** Exact direct membership query; caller identity is derived from the authenticated bearer. */
    public record WorkspaceMembershipResolveRequest(String workspaceId, List<String> requestedScopes) {
        public WorkspaceMembershipResolveRequest {
            if (!bounded(workspaceId, 128) || requestedScopes == null || requestedScopes.isEmpty()
                    || requestedScopes.size() > 16 || !uniqueValidScopes(requestedScopes)) {
                throw new IllegalArgumentException("Invalid workspace membership resolve request");
            }
            requestedScopes = List.copyOf(requestedScopes);
        }
    }

    /** Current membership result with no continuation, replay, receipt, or return-target fields. */
    public record WorkspaceMembershipResolutionOutcome(
            MembershipDecision decision,
            String membershipRevision,
            List<String> grantedScopes,
            Instant checkedAt,
            Instant membershipExpiresAt) {
        public WorkspaceMembershipResolutionOutcome {
            if (decision == null || grantedScopes == null || !uniqueValidScopes(grantedScopes)) {
                throw new IllegalArgumentException("Invalid workspace membership resolution outcome");
            }
            grantedScopes = List.copyOf(grantedScopes);
            if (decision == MembershipDecision.ALLOWED) {
                if (!bounded(membershipRevision, 256) || grantedScopes.isEmpty()
                        || checkedAt == null || membershipExpiresAt == null
                        || !membershipExpiresAt.isAfter(checkedAt)) {
                    throw new IllegalArgumentException("Incomplete ALLOWED workspace membership result");
                }
            } else if (membershipRevision != null || !grantedScopes.isEmpty()
                    || checkedAt != null || membershipExpiresAt != null) {
                throw new IllegalArgumentException("Non-ALLOWED result contains membership evidence");
            }
        }
    }

    public record ContinuationCreateRequest(
            String requestId,
            String nonce,
            String workspaceId,
            List<String> requestedScopes,
            String returnTargetRef) {
        public ContinuationCreateRequest {
            if (!bounded(requestId, 128) || !nonceMatches(nonce) || !bounded(workspaceId, 128)
                    || requestedScopes == null || requestedScopes.isEmpty() || requestedScopes.size() > 16
                    || !uniqueValidScopes(requestedScopes) || !bounded(returnTargetRef, 128)
                    || !returnTargetRef.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
                throw new IllegalArgumentException("Invalid identity continuation create request");
            }
            requestedScopes = List.copyOf(requestedScopes);
        }
    }

    public record ContinuationChallenge(
            String continuationId, String requestId, String returnTargetRef,
            ContinuationState state, Instant expiresAt) {
        public ContinuationChallenge {
            if (!bounded(continuationId, 128) || continuationId.length() < 16
                    || !bounded(requestId, 128) || !bounded(returnTargetRef, 128)
                    || state == null || expiresAt == null) {
                throw new IllegalArgumentException("Invalid identity continuation challenge");
            }
        }
    }

    public record ContinuationOutcome(
            String continuationId,
            String requestId,
            String returnTargetRef,
            ContinuationState completionState,
            MembershipDecision decision,
            String receiptId,
            String membershipRevision,
            List<String> grantedScopes,
            Instant checkedAt,
            Instant membershipExpiresAt,
            Instant continuationExpiresAt) {
        public ContinuationOutcome {
            if (!bounded(continuationId, 128) || continuationId.length() < 16
                    || !bounded(requestId, 128) || !bounded(returnTargetRef, 128)
                    || completionState == null || decision == null || grantedScopes == null
                    || !uniqueValidScopes(grantedScopes) || continuationExpiresAt == null) {
                throw new IllegalArgumentException("Invalid identity continuation outcome");
            }
            grantedScopes = List.copyOf(grantedScopes);
            if (decision == MembershipDecision.ALLOWED) {
                if (completionState != ContinuationState.COMPLETED || !bounded(receiptId, 256)
                        || !bounded(membershipRevision, 256) || grantedScopes.isEmpty()
                        || checkedAt == null || membershipExpiresAt == null
                        || !membershipExpiresAt.isAfter(checkedAt)) {
                    throw new IllegalArgumentException("Incomplete ALLOWED identity continuation outcome");
                }
            } else if (membershipRevision != null || checkedAt != null || membershipExpiresAt != null
                    || !grantedScopes.isEmpty()) {
                throw new IllegalArgumentException("Non-ALLOWED outcome contains membership evidence");
            }
            if (completionState == ContinuationState.COMPLETED && !bounded(receiptId, 256)) {
                throw new IllegalArgumentException("Completed outcome must carry its receipt");
            }
            if ((completionState == ContinuationState.PENDING || completionState == ContinuationState.UNKNOWN)
                    && decision != MembershipDecision.UNKNOWN) {
                throw new IllegalArgumentException("Non-final outcome must be UNKNOWN");
            }
            if (completionState == ContinuationState.EXPIRED && decision != MembershipDecision.DENIED) {
                throw new IllegalArgumentException("Expired outcome must be DENIED");
            }
        }
    }

    private final String baseUrl;
    private final HttpClient http;
    private final boolean enabled;

    private AuthGatewayClient(String baseUrl) {
        this(baseUrl, null, false);
    }

    AuthGatewayClient(String baseUrl, HttpClient transport, boolean allowLoopbackHttpForTest) {
        this.baseUrl = normalizedBaseUrl(baseUrl, allowLoopbackHttpForTest).orElse(null);
        this.enabled = this.baseUrl != null;
        this.http = enabled
                ? (transport == null ? HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(3))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build() : transport)
                : null;

        if (enabled) {
            LOG.info("AuthGatewayClient configured for secure Auth Gateway transport");
        } else {
            LOG.info("AuthGatewayClient disabled — AUTH_GATEWAY_URL must be an HTTPS origin");
        }
    }

    /**
     * Returns the process-wide singleton, initialised from {@code AUTH_GATEWAY_URL}.
     *
     * <p>Thread-safe via double-checked locking.
     */
    public static AuthGatewayClient getInstance() {
        if (INSTANCE == null) {
            synchronized (AuthGatewayClient.class) {
                if (INSTANCE == null) {
                    INSTANCE = new AuthGatewayClient(System.getenv("AUTH_GATEWAY_URL"));
                }
            }
        }
        return INSTANCE;
    }

    /** Creates an isolated client from one explicit process environment snapshot. */
    public static AuthGatewayClient fromEnvironment(Map<String, String> environment) {
        if (environment == null) throw new IllegalArgumentException("environment is required");
        return new AuthGatewayClient(environment.get("AUTH_GATEWAY_URL"));
    }

    /** Returns {@code true} when the client is configured and can make real calls. */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Validates a raw Bearer token string against the auth-gateway.
     *
     * <p>Sends {@code GET /api/v1/auth/validate} with the token in an Authorization header
     * and the tenant in {@code X-Tenant-ID}
     * and interprets the JSON response. Returns {@link ValidationResult#INVALID}
     * on any network or parse error so callers never see an exception from this
     * method.
     *
     * @param token the raw token (without "Bearer " prefix)
     * @param tenantId tenant scope asserted by the caller
     * @return validation outcome — never {@code null}
     */
    public ValidationResult validate(String token, String tenantId) {
        if (!enabled || token == null || token.isBlank() || tenantId == null || tenantId.isBlank()) {
            return ValidationResult.INVALID;
        }

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v1/auth/validate"))
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-ID", tenantId)
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();

            HttpResponse<InputStream> response = http.send(request,
                    HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                if (response.statusCode() != 200) {
                    LOG.debug("AuthGateway rejected token: HTTP {}", response.statusCode());
                    return ValidationResult.INVALID;
                }
                byte[] responseBytes = body.readNBytes(MAX_VALIDATION_RESPONSE_BYTES + 1);
                if (responseBytes.length > MAX_VALIDATION_RESPONSE_BYTES) {
                    LOG.debug("AuthGateway validation response exceeded its byte limit");
                    return ValidationResult.INVALID;
                }
                return parseValidationResponse(responseBytes);
            }

        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            LOG.warn("AuthGateway call failed: {}", e.getMessage());
            return ValidationResult.INVALID;
        }
    }

    @Override
    public Optional<ContinuationChallenge> createContinuation(ContinuationCreateRequest request) {
        if (!enabled || request == null) return Optional.empty();
        try {
            ObjectNode body = JSON_MAPPER.createObjectNode();
            body.put("requestId", request.requestId());
            body.put("nonce", request.nonce());
            body.put("workspaceId", request.workspaceId());
            ArrayNode scopes = body.putArray("requestedScopes");
            request.requestedScopes().forEach(scopes::add);
            body.put("returnTargetRef", request.returnTargetRef());
            HttpRequest httpRequest = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v1/auth/continuations"))
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .header("Cache-Control", "no-store")
                    .timeout(Duration.ofSeconds(3))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON_MAPPER.writeValueAsBytes(body)))
                    .build();
            HttpResponse<InputStream> response = http.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream stream = response.body()) {
                if (response.statusCode() != 201 || !isNoStore(response)) return Optional.empty();
                return parseChallenge(readBounded(stream, MAX_CONTINUATION_RESPONSE_BYTES), request);
            }
        } catch (IOException | InterruptedException | RuntimeException failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            LOG.warn("Auth Gateway continuation create unavailable ({})", failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    @Override
    public Optional<ContinuationOutcome> completeContinuation(
            String continuationId, String requestId, String nonce, String bearerToken, String tenantId) {
        if (!enabled || !usableToken(bearerToken) || !bounded(requestId, 128) || !nonceMatches(nonce)
                || !bounded(tenantId, 255) || !bounded(continuationId, 128) || continuationId.length() < 16) {
            return Optional.empty();
        }
        try {
            ObjectNode body = JSON_MAPPER.createObjectNode();
            body.put("requestId", requestId);
            body.put("nonce", nonce);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(continuationUri(continuationId, "/complete"))
                    .header("Authorization", "Bearer " + bearerToken)
                    .header("X-Tenant-ID", tenantId)
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .header("Cache-Control", "no-store")
                    .timeout(Duration.ofSeconds(3))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON_MAPPER.writeValueAsBytes(body)))
                    .build();
            return sendOutcome(request);
        } catch (IOException | InterruptedException | RuntimeException failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            LOG.warn("Auth Gateway continuation completion unavailable ({})", failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    @Override
    public Optional<ContinuationOutcome> readContinuation(String continuationId, String bearerToken, String tenantId) {
        if (!enabled || !usableToken(bearerToken) || !bounded(tenantId, 255)
                || !bounded(continuationId, 128) || continuationId.length() < 16) {
            return Optional.empty();
        }
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(continuationUri(continuationId, ""))
                    .header("Authorization", "Bearer " + bearerToken)
                    .header("X-Tenant-ID", tenantId)
                    .header("Accept", "application/json")
                    .header("Cache-Control", "no-store")
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();
            return sendOutcome(request);
        } catch (IOException | InterruptedException | RuntimeException failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            LOG.warn("Auth Gateway continuation read unavailable ({})", failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    @Override
    public Optional<WorkspaceMembershipResolutionOutcome> resolveMembership(
            WorkspaceMembershipResolveRequest membershipRequest, String bearerToken, String tenantId) {
        if (!enabled || membershipRequest == null || !usableToken(bearerToken) || !bounded(tenantId, 255)) {
            return Optional.empty();
        }
        try {
            ObjectNode body = JSON_MAPPER.createObjectNode();
            body.put("workspaceId", membershipRequest.workspaceId());
            ArrayNode scopes = body.putArray("requestedScopes");
            membershipRequest.requestedScopes().forEach(scopes::add);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v1/auth/membership/resolve"))
                    .header("Authorization", "Bearer " + bearerToken)
                    .header("X-Tenant-ID", tenantId)
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .header("Cache-Control", "no-store")
                    .timeout(Duration.ofSeconds(3))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON_MAPPER.writeValueAsBytes(body)))
                    .build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream stream = response.body()) {
                if (!isNoStore(response)) return Optional.empty();
                if (response.statusCode() == 401 || response.statusCode() == 403) {
                    return Optional.of(new WorkspaceMembershipResolutionOutcome(
                            MembershipDecision.DENIED, null, List.of(), null, null));
                }
                if (response.statusCode() != 200) return Optional.empty();
                return parseMembershipResolution(
                        readBounded(stream, MAX_CONTINUATION_RESPONSE_BYTES), membershipRequest);
            }
        } catch (IOException | InterruptedException | RuntimeException failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            LOG.warn("Auth Gateway membership resolution unavailable ({})", failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    @Override
    public Optional<WorkspaceMembershipResolutionOutcome> resolveMembership(
            WorkspaceMembershipResolveRequest membershipRequest, String bearerToken, String tenantId,
            Duration timeout) {
        if (!enabled || membershipRequest == null || !usableToken(bearerToken) || !bounded(tenantId, 255)
                || timeout == null || timeout.isZero() || timeout.isNegative()) {
            return Optional.empty();
        }
        try {
            ObjectNode body = JSON_MAPPER.createObjectNode();
            body.put("workspaceId", membershipRequest.workspaceId());
            ArrayNode scopes = body.putArray("requestedScopes");
            membershipRequest.requestedScopes().forEach(scopes::add);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v1/auth/membership/resolve"))
                    .header("Authorization", "Bearer " + bearerToken)
                    .header("X-Tenant-ID", tenantId)
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .header("Cache-Control", "no-store")
                    .timeout(timeout)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON_MAPPER.writeValueAsBytes(body)))
                    .build();
            HttpResponse<byte[]> response = http.send(request,
                    ignored -> new BoundedByteArraySubscriber(MAX_CONTINUATION_RESPONSE_BYTES));
            if (!isNoStore(response)) return Optional.empty();
            if (response.statusCode() == 401 || response.statusCode() == 403) {
                return Optional.of(new WorkspaceMembershipResolutionOutcome(
                        MembershipDecision.DENIED, null, List.of(), null, null));
            }
            if (response.statusCode() != 200) return Optional.empty();
            return parseMembershipResolution(response.body(), membershipRequest);
        } catch (IOException | InterruptedException | RuntimeException failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            LOG.warn("Auth Gateway deadline-bound membership resolution unavailable ({})",
                    failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /** Collects at most the protocol's small fixed response limit while the HTTP request timeout is active. */
    private static final class BoundedByteArraySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final int maximumBytes;
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private Flow.Subscription subscription;

        private BoundedByteArraySubscriber(int maximumBytes) { this.maximumBytes = maximumBytes; }

        @Override public CompletionStage<byte[]> getBody() { return body; }

        @Override public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            value.request(1);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            try {
                for (ByteBuffer buffer : buffers) {
                    if (buffer.remaining() > maximumBytes - output.size()) {
                        subscription.cancel();
                        body.completeExceptionally(new IOException("membership response exceeds its size limit"));
                        return;
                    }
                    byte[] chunk = new byte[buffer.remaining()];
                    buffer.get(chunk);
                    output.writeBytes(chunk);
                }
                subscription.request(1);
            } catch (RuntimeException failure) {
                subscription.cancel();
                body.completeExceptionally(failure);
            }
        }

        @Override public void onError(Throwable failure) { body.completeExceptionally(failure); }
        @Override public void onComplete() { body.complete(output.toByteArray()); }
    }

    @Override
    public Optional<WorkloadDelegationGateway.Outcome> create(
            WorkloadDelegationGateway.CreateRequest delegationRequest, String userBearerToken) {
        if (!enabled || delegationRequest == null || !usableToken(userBearerToken)) return Optional.empty();
        try {
            ObjectNode body = JSON_MAPPER.createObjectNode();
            body.put("expectedTenantId", delegationRequest.expectedTenantId());
            body.put("expectedPrincipalId", delegationRequest.expectedPrincipalId());
            body.put("workspaceId", delegationRequest.workspaceId());
            body.put("operationRef", delegationRequest.operationRef());
            body.put("operationVersion", delegationRequest.operationVersion());
            body.put("operationScope", delegationRequest.operationScope());
            body.put("jobId", delegationRequest.jobId());
            body.put("attempt", delegationRequest.attempt());
            body.put("expiresAt", delegationRequest.expiresAt().toString());
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v1/auth/workload-delegations"))
                    .header("Authorization", "Bearer " + userBearerToken)
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .header("Cache-Control", "no-store")
                    .timeout(Duration.ofSeconds(3))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON_MAPPER.writeValueAsBytes(body)))
                    .build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream stream = response.body()) {
                if (!isNoStore(response)) return Optional.empty();
                if (response.statusCode() == 401 || response.statusCode() == 403) {
                    return Optional.of(WorkloadDelegationGateway.Outcome.denied(
                            WorkloadDelegationGateway.Decision.DENIED));
                }
                if (response.statusCode() == 409) {
                    return parseDelegationDenial(readBounded(stream, MAX_CONTINUATION_RESPONSE_BYTES));
                }
                if (response.statusCode() != 200 && response.statusCode() != 201) return Optional.empty();
                return parseCreatedDelegation(
                        readBounded(stream, MAX_CONTINUATION_RESPONSE_BYTES), delegationRequest);
            }
        } catch (IOException | InterruptedException | RuntimeException failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            LOG.warn("Auth Gateway workload delegation create unavailable ({})",
                    failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    @Override
    public Optional<WorkloadDelegationGateway.Outcome> resolve(
            WorkloadDelegationGateway.ResolveRequest delegationRequest, String workerBearerToken) {
        if (!enabled || delegationRequest == null || !usableToken(workerBearerToken)) return Optional.empty();
        try {
            ObjectNode body = JSON_MAPPER.createObjectNode();
            body.put("expectedTenantId", delegationRequest.expectedTenantId());
            body.put("expectedPrincipalId", delegationRequest.expectedPrincipalId());
            body.put("expectedWorkspaceId", delegationRequest.expectedWorkspaceId());
            body.put("jobId", delegationRequest.jobId());
            body.put("attempt", delegationRequest.attempt());
            body.put("operationRef", delegationRequest.operationRef());
            body.put("operationVersion", delegationRequest.operationVersion());
            body.put("operationScope", delegationRequest.operationScope());
            String ref = URLEncoder.encode(delegationRequest.delegationRef(), StandardCharsets.UTF_8)
                    .replace("+", "%20");
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v1/auth/workload-delegations/" + ref + "/resolve"))
                    .header("Authorization", "Bearer " + workerBearerToken)
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .header("Cache-Control", "no-store")
                    .timeout(Duration.ofSeconds(3))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON_MAPPER.writeValueAsBytes(body)))
                    .build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream stream = response.body()) {
                if (!isNoStore(response)) return Optional.empty();
                if (response.statusCode() == 200) {
                    return parseResolvedDelegation(
                            readBounded(stream, MAX_CONTINUATION_RESPONSE_BYTES), delegationRequest);
                }
                if (response.statusCode() == 401 || response.statusCode() == 403) {
                    return Optional.of(WorkloadDelegationGateway.Outcome.denied(
                            WorkloadDelegationGateway.Decision.DENIED));
                }
                return Optional.empty();
            }
        } catch (IOException | InterruptedException | RuntimeException failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            LOG.warn("Auth Gateway workload delegation resolve unavailable ({})",
                    failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private Optional<ContinuationOutcome> sendOutcome(HttpRequest request)
            throws IOException, InterruptedException {
        HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream stream = response.body()) {
            if (response.statusCode() != 200 || !isNoStore(response)) return Optional.empty();
            return parseOutcome(readBounded(stream, MAX_CONTINUATION_RESPONSE_BYTES));
        }
    }

    private URI continuationUri(String continuationId, String suffix) {
        String encoded = URLEncoder.encode(continuationId, StandardCharsets.UTF_8).replace("+", "%20");
        return URI.create(baseUrl + "/api/v1/auth/continuations/" + encoded + suffix);
    }

    private static Optional<ContinuationChallenge> parseChallenge(
            byte[] json, ContinuationCreateRequest request) {
        JsonNode root = parseObject(json, MAX_CONTINUATION_RESPONSE_BYTES);
        if (root == null) return Optional.empty();
        String continuationId = textField(root.get("continuationId"));
        String requestId = textField(root.get("requestId"));
        String target = textField(root.get("returnTargetRef"));
        String state = textField(root.get("state"));
        Instant expiresAt = instantField(root.get("expiresAt"));
        if (!request.requestId().equals(requestId) || !request.returnTargetRef().equals(target)
                || !"PENDING".equals(state) || continuationId == null || expiresAt == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(new ContinuationChallenge(continuationId, requestId, target,
                    ContinuationState.PENDING, expiresAt));
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    private static Optional<ContinuationOutcome> parseOutcome(byte[] json) {
        JsonNode root = parseObject(json, MAX_CONTINUATION_RESPONSE_BYTES);
        if (root == null) return Optional.empty();
        try {
            String completion = textField(root.get("completionState"));
            String decision = textField(root.get("decision"));
            JsonNode scopesNode = root.get("grantedScopes");
            if (scopesNode == null || !scopesNode.isArray()) return Optional.empty();
            List<String> scopes = new ArrayList<>();
            for (JsonNode scope : scopesNode) {
                if (!scope.isTextual()) return Optional.empty();
                scopes.add(scope.textValue());
            }
            return Optional.of(new ContinuationOutcome(
                    textField(root.get("continuationId")), textField(root.get("requestId")),
                    textField(root.get("returnTargetRef")), ContinuationState.valueOf(completion),
                    MembershipDecision.valueOf(decision), textField(root.get("receiptId")),
                    textField(root.get("membershipRevision")), scopes,
                    instantField(root.get("checkedAt")), instantField(root.get("membershipExpiresAt")),
                    instantField(root.get("continuationExpiresAt"))));
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    private static Optional<WorkspaceMembershipResolutionOutcome> parseMembershipResolution(
            byte[] json, WorkspaceMembershipResolveRequest request) {
        JsonNode root = parseObject(json, MAX_CONTINUATION_RESPONSE_BYTES);
        if (root == null) return Optional.empty();
        try {
            String decisionValue = textField(root.get("decision"));
            if (decisionValue == null) return Optional.empty();
            MembershipDecision decision = MembershipDecision.valueOf(decisionValue);
            if (decision != MembershipDecision.ALLOWED) {
                if (!hasExactFields(root, Set.of("decision"))) return Optional.empty();
                return Optional.of(new WorkspaceMembershipResolutionOutcome(
                        decision, null, List.of(), null, null));
            }
            if (!hasExactFields(root, Set.of("decision", "membershipRevision", "grantedScopes", "checkedAt",
                    "membershipExpiresAt"))) return Optional.empty();
            JsonNode scopesNode = root.get("grantedScopes");
            if (scopesNode == null || !scopesNode.isArray()) return Optional.empty();
            List<String> grantedScopes = new ArrayList<>();
            for (JsonNode scope : scopesNode) {
                if (!scope.isTextual()) return Optional.empty();
                grantedScopes.add(scope.textValue());
            }
            if (!uniqueValidScopes(grantedScopes)
                    || !grantedScopes.containsAll(request.requestedScopes())) {
                return Optional.empty();
            }
            List<String> consumedScopes = grantedScopes.stream()
                    .filter(request.requestedScopes()::contains)
                    .toList();
            return Optional.of(new WorkspaceMembershipResolutionOutcome(
                    decision, textField(root.get("membershipRevision")), consumedScopes,
                    instantField(root.get("checkedAt")), instantField(root.get("membershipExpiresAt"))));
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    private static Optional<WorkloadDelegationGateway.Outcome> parseCreatedDelegation(
            byte[] json, WorkloadDelegationGateway.CreateRequest request) {
        JsonNode root = parseObject(json, MAX_CONTINUATION_RESPONSE_BYTES);
        if (root == null) return Optional.empty();
        try {
            String decision = textField(root.get("decision"));
            if ("DENIED".equals(decision)) return parseDelegationDenial(json);
            if (!"ALLOWED".equals(decision) || !hasExactFields(root, Set.of("decision", "delegationRef", "jobId",
                    "attempt", "operationRef", "operationVersion", "operationScope", "membershipRevision",
                    "checkedAt", "expiresAt"))) return Optional.empty();
            WorkloadDelegationGateway.Outcome outcome = delegationOutcome(root);
            return outcome.matches(request) ? Optional.of(outcome) : Optional.empty();
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    private static Optional<WorkloadDelegationGateway.Outcome> parseResolvedDelegation(
            byte[] json, WorkloadDelegationGateway.ResolveRequest request) {
        JsonNode root = parseObject(json, MAX_CONTINUATION_RESPONSE_BYTES);
        if (root == null) return Optional.empty();
        try {
            String decision = textField(root.get("decision"));
            if ("DENIED".equals(decision)) return parseDelegationDenial(json);
            if (!"ALLOWED".equals(decision) || !hasExactFields(root, Set.of("decision", "delegationRef", "jobId",
                    "attempt", "operationRef", "operationVersion", "operationScope", "membershipRevision",
                    "checkedAt", "expiresAt"))) return Optional.empty();
            WorkloadDelegationGateway.Outcome outcome = delegationOutcome(root);
            return outcome.matches(request) ? Optional.of(outcome) : Optional.empty();
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    private static Optional<WorkloadDelegationGateway.Outcome> parseDelegationDenial(byte[] json) {
        JsonNode root = parseObject(json, MAX_CONTINUATION_RESPONSE_BYTES);
        if (root == null || !hasExactFields(root, Set.of("decision"))) return Optional.empty();
        try {
            return switch (textField(root.get("decision"))) {
                case "DENIED" -> Optional.of(WorkloadDelegationGateway.Outcome.denied(
                        WorkloadDelegationGateway.Decision.DENIED));
                case "CONFLICT" -> Optional.of(WorkloadDelegationGateway.Outcome.denied(
                        WorkloadDelegationGateway.Decision.CONFLICT));
                case "EXPIRED" -> Optional.of(WorkloadDelegationGateway.Outcome.denied(
                        WorkloadDelegationGateway.Decision.EXPIRED));
                default -> Optional.empty();
            };
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    private static WorkloadDelegationGateway.Outcome delegationOutcome(JsonNode root) {
        return new WorkloadDelegationGateway.Outcome(
                WorkloadDelegationGateway.Decision.valueOf(textField(root.get("decision"))),
                textField(root.get("delegationRef")), textField(root.get("jobId")),
                integerField(root.get("attempt")), textField(root.get("operationRef")),
                integerField(root.get("operationVersion")), textField(root.get("operationScope")),
                textField(root.get("membershipRevision")), instantField(root.get("checkedAt")),
                instantField(root.get("expiresAt")));
    }

    private static int integerField(JsonNode node) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToInt()) {
            throw new IllegalArgumentException("integer response field is invalid");
        }
        return node.intValue();
    }

    private static boolean hasExactFields(JsonNode object, Set<String> expected) {
        if (!object.isObject()) return false;
        Set<String> actual = new HashSet<>();
        object.properties().forEach(property -> actual.add(property.getKey()));
        return actual.equals(expected);
    }

    private static JsonNode parseObject(byte[] json, int maxBytes) {
        if (json == null || json.length == 0 || json.length > maxBytes) return null;
        try (JsonParser parser = JSON_FACTORY.createParser(json)) {
            JsonNode root = JSON_MAPPER.readTree(parser);
            return root != null && root.isObject() && parser.nextToken() == null ? root : null;
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    private static byte[] readBounded(InputStream stream, int maxBytes) throws IOException {
        byte[] body = stream.readNBytes(maxBytes + 1);
        return body.length > maxBytes ? null : body;
    }

    private static boolean isNoStore(HttpResponse<?> response) {
        return response.headers().allValues("Cache-Control").stream()
                .flatMap(value -> java.util.Arrays.stream(value.split(",")))
                .map(String::trim).anyMatch(value -> value.equalsIgnoreCase("no-store"));
    }

    private static Instant instantField(JsonNode node) {
        if (node == null || !node.isTextual()) return null;
        try { return Instant.parse(node.textValue()); }
        catch (DateTimeParseException invalid) { return null; }
    }

    private static Optional<String> normalizedBaseUrl(String value, boolean allowLoopbackHttpForTest) {
        if (value == null || value.isBlank()) return Optional.empty();
        try {
            URI uri = URI.create(value.trim());
            boolean secure = "https".equalsIgnoreCase(uri.getScheme());
            boolean loopbackTest = allowLoopbackHttpForTest && "http".equalsIgnoreCase(uri.getScheme())
                    && ("localhost".equalsIgnoreCase(uri.getHost()) || "127.0.0.1".equals(uri.getHost())
                    || "[::1]".equals(uri.getHost()));
            if ((!secure && !loopbackTest) || uri.getHost() == null || uri.getUserInfo() != null
                    || uri.getQuery() != null || uri.getFragment() != null) return Optional.empty();
            String normalized = uri.toString();
            while (normalized.endsWith("/")) normalized = normalized.substring(0, normalized.length() - 1);
            return Optional.of(normalized);
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    private static boolean bounded(String value, int maxLength) {
        return value != null && !value.isBlank() && value.equals(value.strip()) && value.length() <= maxLength
                && value.chars().noneMatch(Character::isISOControl);
    }

    private static boolean usableToken(String token) {
        return token != null && !token.isBlank() && token.length() <= 16_384
                && !token.chars().anyMatch(Character::isWhitespace);
    }

    private static boolean nonceMatches(String nonce) {
        return nonce != null && nonce.matches("[A-Za-z0-9_-]{43}");
    }

    private static boolean uniqueValidScopes(List<String> scopes) {
        if (scopes == null) return false;
        Set<String> seen = new HashSet<>();
        for (String scope : scopes) {
            if (!bounded(scope, 128) || !scope.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                    || !seen.add(scope)) return false;
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // Strictly parse the bounded response using the module's existing Jackson dependency.
    // -------------------------------------------------------------------------

    /**
     * Parses a minimal {@code {valid, userId, email, tenantId}} JSON payload.
     * Expected format: {@code {"valid":true,"userId":"u1","email":"a@b.com","tenantId":"t1"}}
     */
    static ValidationResult parseValidationResponse(byte[] json) {
        if (json == null || json.length == 0 || json.length > MAX_VALIDATION_RESPONSE_BYTES) {
            return ValidationResult.INVALID;
        }
        try (JsonParser parser = JSON_FACTORY.createParser(json)) {
            JsonNode root = JSON_MAPPER.readTree(parser);
            if (root == null || !root.isObject() || parser.nextToken() != null) {
                return ValidationResult.INVALID;
            }
            JsonNode validNode = root.get("valid");
            JsonNode tenantNode = root.get("tenantId");
            if (validNode == null || !validNode.isBoolean() || !validNode.booleanValue()
                    || tenantNode == null || !tenantNode.isTextual()) {
                return ValidationResult.INVALID;
            }
            String userId = textField(root.get("userId"));
            String email = textField(root.get("email"));
            String tenantId = tenantNode.textValue();
            return !isUsableSubject(userId) || tenantId.isBlank()
                    ? ValidationResult.INVALID
                    : new ValidationResult(true, userId, email, tenantId);
        } catch (RuntimeException malformed) {
            return ValidationResult.INVALID;
        }
    }

    private static boolean isUsableSubject(String subject) {
        if (subject == null || subject.isBlank()) {
            return false;
        }
        String normalized = subject.trim();
        return !normalized.equalsIgnoreCase("platform") && !normalized.equalsIgnoreCase("unknown");
    }

    private static String textField(JsonNode value) {
        return value != null && value.isTextual() ? value.textValue() : null;
    }
}
