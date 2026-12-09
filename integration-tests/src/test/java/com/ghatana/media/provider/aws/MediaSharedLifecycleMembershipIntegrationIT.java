package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts;
import com.ghatana.media.runtime.HmacMediaLifecycleIdentifierRedactor;
import com.ghatana.media.integration.MediaLauncherProcessFixtures;
import com.ghatana.media.integration.MediaSharedAuthGatewayFixture;
import com.ghatana.media.launcher.MediaDevProjectTimelineRuntime;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** Real Media OIDC -> HTTPS client -> Shared Auth Gateway -> PostgreSQL membership/feed boundary. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaSharedLifecycleMembershipIntegrationIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TENANT = "tenant-a-test";
    private static final String OTHER_TENANT = "tenant-b-test";
    private static final String REALM = "ghatana-media-test";
    private static final String CLIENT = "media-test-direct";
    private static final String OTHER_AUDIENCE_CLIENT = "media-test-direct-other-audience";
    private static final String PASSWORD = "TEST-only-Passw0rd-not-a-secret";
    private static final String AUDIENCE = "ghatana-media";
    private static final String SHARED_PURPOSE = "workspace-membership";
    private static final String KEYCLOAK_IMAGE = "quay.io/keycloak/keycloak:26.8.2";
    private static final String PROJECT_LIST_SCOPE = "media.operation-slice.list-projects.v1";
    private static final String STREAM_SESSION_SCOPE = "media.operation.stream-session.v1";
    private static final Set<String> SHARED_WORKSPACE_SCOPES = Set.of(
            "media.operation-slice.create-project.v1",
            "media.operation-slice.begin-upload.v1",
            "media.operation-slice.append-upload-chunk.v1",
            "media.operation-slice.complete-upload.v1",
            "media.operation-slice.submit-job.v1",
            "media.operation.job.submit.v1",
            "media.operation.artifact.derive.v1",
            Operation.FEED_READ.membershipScope(),
            Operation.CHECKPOINT_READ.membershipScope(),
            Operation.CHECKPOINT_ACK.membershipScope(),
            Operation.PROJECTION_APPLY.membershipScope(),
            Operation.TERMINAL_JOB_READBACK.membershipScope(),
            PROJECT_LIST_SCOPE);
    private static final SecureRandom FIXTURE_SECRET_RANDOM = new SecureRandom();
    private static final Path KEYCLOAK_REALM_FILE = generatedKeycloakRealm();
    private static final KeycloakProxy KEYCLOAK_PROXY = new KeycloakProxy();

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));

    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @BeforeAll
    static void startKeycloakProxy() throws IOException {
        KEYCLOAK_PROXY.start();
    }

    @AfterAll
    static void stopKeycloakProxy() throws IOException {
        KEYCLOAK_PROXY.close();
        Files.deleteIfExists(KEYCLOAK_REALM_FILE);
    }

    @Test
    void realOidcMembershipScopesLifecycleFeedAndStreamRemainBoundAcrossKeyAndMembershipRotation() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String bucket = "media-shared-it-" + run;
        String timelineSchema = "media_dev_shared_" + run;
        String runtimeSchema = "media_runtime_shared_" + run;
        int sharedPort = freePort();
        int mediaPort = freePort();
        Path work = Files.createTempDirectory("media-shared-membership-it-");
        Path services = work.resolve("services");
        Path mediaLog = work.resolve("media.log");
        Path policySnapshot = work.resolve("media-policy.json");
        Process media = null;
        GenericContainer<?> keycloak = null;
        MediaSharedAuthGatewayFixture authGatewayFixture = null;
        boolean bucketCreated = false;
        boolean passed = false;
        try {
            MediaSharedAuthGatewayFixture.migrate(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
            createMediaRuntimeSchema(runtimeSchema);
            createBucket(bucket);
            bucketCreated = true;

            keycloak = keycloakContainer();
            keycloak.start();
            KEYCLOAK_PROXY.routeTo(keycloak);
            String issuer = KEYCLOAK_PROXY.baseUrl() + "/realms/" + REALM;
            String jwksUri = issuer + "/protocol/openid-connect/certs";
            JsonNode discovery = getJson(issuer + "/.well-known/openid-configuration");
            assertThat(discovery.path("issuer").asString()).isEqualTo(issuer);

            String firstToken = keycloakToken(KEYCLOAK_PROXY.baseUrl(), CLIENT,
                    "test-owner-tenant-a", PASSWORD);
            JsonNode firstClaims = jwtClaims(firstToken);
            assertOidcWorkspaceClaims(firstClaims, issuer, TENANT, AUDIENCE);
            String principalId = MediaVerifiedIdentityContracts.oidcPrincipalId(
                    issuer, firstClaims.path("sub").asString());
            String workspaceId = MediaDevProjectTimelineRuntime.developmentWorkspaceId(TENANT, principalId);
            String firstKid = jwtKeyId(firstToken);

            String wrongAudienceToken = keycloakToken(KEYCLOAK_PROXY.baseUrl(), OTHER_AUDIENCE_CLIENT,
                    "test-owner-tenant-a", PASSWORD);
            assertThat(jwtClaims(wrongAudienceToken).path("iss").asString()).isEqualTo(issuer);

            String wrongTenantToken = keycloakToken(KEYCLOAK_PROXY.baseUrl(), CLIENT,
                    "test-owner-tenant-b", PASSWORD);
            JsonNode wrongTenantClaims = jwtClaims(wrongTenantToken);
            assertThat(wrongTenantClaims.path("media_tenant").get(0).asString()).isEqualTo(OTHER_TENANT);
            assertThat(wrongTenantClaims.path("tenantId").asString()).isEqualTo(TENANT);
            String wrongTenantPrincipalId = MediaVerifiedIdentityContracts.oidcPrincipalId(
                    issuer, wrongTenantClaims.path("sub").asString());

            String directKeycloakBase = "http://127.0.0.1:" + keycloak.getMappedPort(8080);
            String wrongIssuerToken = keycloakToken(directKeycloakBase, CLIENT,
                    "test-owner-tenant-a", PASSWORD);
            assertThat(jwtKeyId(wrongIssuerToken)).isEqualTo(firstKid);
            assertThat(jwtClaims(wrongIssuerToken).path("iss").asString()).isNotEqualTo(issuer);

            String membershipRef = UUID.randomUUID().toString();
            Instant now = Instant.now();
            resetMembershipHistory(principalId, workspaceId);
            insertMembershipRevision(principalId, workspaceId, membershipRef, 1,
                    "ACTIVE", now.minusSeconds(1), now.plusSeconds(600), null, SHARED_WORKSPACE_SCOPES);
            authGatewayFixture = MediaSharedAuthGatewayFixture.start(
                    work.resolve("shared-auth"), POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                    POSTGRES.getPassword(), sharedPort, issuer, jwksUri, AUDIENCE, SHARED_PURPOSE);
            Map<String, String> mediaEnvironment = mediaEnvironment(bucket, mediaPort, timelineSchema, runtimeSchema);
            mediaEnvironment.put("AUTH_GATEWAY_URL", authGatewayFixture.baseUrl());
            mediaEnvironment.put("JAVA_TOOL_OPTIONS", authGatewayFixture.javaToolOptions());
            mediaEnvironment.put("MEDIA_OIDC_ISSUER", issuer);
            mediaEnvironment.put("MEDIA_OIDC_AUDIENCE", AUDIENCE);
            mediaEnvironment.put("MEDIA_OIDC_JWKS_URI", jwksUri);
            mediaEnvironment.put("MEDIA_OIDC_TENANT_CLAIM", "media_tenant");
            mediaEnvironment.put("MEDIA_OIDC_PERMISSION_CLAIMS", "media_permissions");
            mediaEnvironment.put("MEDIA_OIDC_CLOCK_SKEW_SECONDS", "0");
            mediaEnvironment.put("MEDIA_OIDC_JWKS_TTL_SECONDS", "10");
            mediaEnvironment.put("MEDIA_OIDC_JWKS_MIN_REFRESH_SECONDS", "1");
            mediaEnvironment.put("MEDIA_OIDC_REQUIRED", "true");
            Path streamProviderEffects = work.resolve("stream-provider-effects.log");
            mediaEnvironment.put(MediaLauncherProcessFixtures.StreamEffectProbe.EFFECT_PATH_ENV,
                    streamProviderEffects.toString());
            String jobId = "shared-it-terminal-job-" + run;
            String terminalAggregateRef = seedTerminalLifecycleJob(
                    mediaEnvironment, TENANT, principalId, workspaceId, jobId, run);
            writeLifecyclePolicy(policySnapshot, TENANT, principalId, workspaceId, terminalAggregateRef);
            mediaEnvironment.put("MEDIA_POLICY_SNAPSHOT_PATH", policySnapshot.toAbsolutePath().toString());
            mediaEnvironment.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(Files.readAllBytes(policySnapshot)));
            installProcessingProvider(services);
            installStreamEffectProbe(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved integration runtime classpath").isNotBlank();
            String mediaClasspath = services + java.io.File.pathSeparator + childClasspath;
            seedNativeLifecycleEvent(mediaEnvironment, TENANT, principalId, workspaceId, run);
            media = startMediaLauncher(mediaClasspath, mediaEnvironment, mediaLog);
            awaitMediaReady(media, mediaPort);
            HttpResponse<String> selectedWorkspace = mediaRequest(mediaPort, TENANT, firstToken,
                    "PUT", "/api/v1/workspace-context", JSON.writeValueAsString(Map.of("workspaceId", workspaceId)));
            assertThat(selectedWorkspace.statusCode()).as(selectedWorkspace.body()).isEqualTo(204);
            persistWorkspaceSelection(timelineSchema, OTHER_TENANT, wrongTenantPrincipalId, workspaceId);

            HttpResponse<String> firstFeed = mediaRequest(mediaPort, TENANT, firstToken,
                    "GET", "/api/v1/lifecycle-events", null);
            assertAllowedFeed(firstFeed, TENANT, principalId, run);
            HttpResponse<String> firstCheckpoint = mediaRequest(mediaPort, TENANT, firstToken,
                    "GET", "/api/v1/lifecycle-events/checkpoint", null);
            assertThat(firstCheckpoint.statusCode()).as(firstCheckpoint.body()).isEqualTo(200);
            assertThat(JSON.readTree(firstCheckpoint.body()).path("version").asLong()).isZero();

            HttpResponse<String> issuerDenied = mediaRequest(mediaPort, TENANT, wrongIssuerToken,
                    "GET", "/api/v1/lifecycle-events", null);
            assertUndisclosedDenial(issuerDenied, 401, TENANT, principalId, run);
            HttpResponse<String> audienceDenied = mediaRequest(mediaPort, TENANT, wrongAudienceToken,
                    "GET", "/api/v1/lifecycle-events", null);
            assertUndisclosedDenial(audienceDenied, 401, TENANT, principalId, run);
            HttpResponse<String> tenantDenied = mediaRequest(mediaPort, OTHER_TENANT, wrongTenantToken,
                    "GET", "/api/v1/lifecycle-events", null);
            assertUndisclosedDenial(tenantDenied, 403, OTHER_TENANT, wrongTenantPrincipalId, run);
            assertThat(tenantDenied.body()).doesNotContain(TENANT, principalId);
            assertUndisclosedGatewayDenial(authGatewayFixture.resolveMembership(
                    wrongIssuerToken, TENANT, workspaceId, Operation.FEED_READ.membershipScope()),
                    TENANT, principalId, workspaceId);
            assertUndisclosedGatewayDenial(authGatewayFixture.resolveMembership(
                    wrongAudienceToken, TENANT, workspaceId, Operation.FEED_READ.membershipScope()),
                    TENANT, principalId, workspaceId);
            assertUndisclosedGatewayDenial(authGatewayFixture.resolveMembership(
                    wrongTenantToken, OTHER_TENANT, workspaceId, Operation.FEED_READ.membershipScope()),
                    OTHER_TENANT, wrongTenantPrincipalId, workspaceId);

            Set<String> withoutFeedScope = new LinkedHashSet<>(SHARED_WORKSPACE_SCOPES);
            withoutFeedScope.remove(Operation.FEED_READ.membershipScope());
            Instant revisionNow = Instant.now();
            insertMembershipRevision(principalId, workspaceId, membershipRef, 2,
                    "ACTIVE", revisionNow.minusSeconds(1), revisionNow.plusSeconds(600), null, withoutFeedScope);
            HttpResponse<String> scopeDenied = mediaRequest(mediaPort, TENANT, firstToken,
                    "GET", "/api/v1/lifecycle-events", null);
            assertUndisclosedDenial(scopeDenied, 403, TENANT, principalId, run);

            insertActiveRevision(principalId, workspaceId, membershipRef, 3, SHARED_WORKSPACE_SCOPES);
            HttpResponse<String> renewedFeed = mediaRequest(mediaPort, TENANT, firstToken,
                    "GET", "/api/v1/lifecycle-events", null);
            assertAllowedFeed(renewedFeed, TENANT, principalId, run);
            String renewedReceipt = JSON.readTree(renewedFeed.body()).path("deliveryReceipt").asString();
            HttpResponse<String> terminalJob = mediaRequest(mediaPort, TENANT, firstToken,
                    "GET", "/api/v1/jobs/by-lifecycle-ref/" + terminalAggregateRef, null);
            assertThat(terminalJob.statusCode()).as(terminalJob.body()).isEqualTo(200);
            JsonNode terminalJobBody = JSON.readTree(terminalJob.body());
            assertThat(terminalJobBody.path("aggregateRef").asString()).isEqualTo(terminalAggregateRef);
            assertThat(terminalJobBody.path("jobState").asString()).isEqualTo("FAILED");
            assertThat(terminalJobBody.path("aggregateVersion").asLong()).isEqualTo(2);
            assertThat(terminalJobBody.path("terminal").asBoolean()).isTrue();
            assertThat(terminalJob.body()).doesNotContain(jobId, principalId, TENANT, workspaceId);
            HttpResponse<String> directTerminalResolution = authGatewayFixture.resolveMembership(
                    firstToken, TENANT, workspaceId, Operation.TERMINAL_JOB_READBACK.membershipScope());
            assertThat(directTerminalResolution.statusCode()).isEqualTo(200);
            assertThat(directTerminalResolution.body()).doesNotContain(workspaceId);
            JsonNode directTerminalMembership = JSON.readTree(directTerminalResolution.body());
            assertThat(directTerminalMembership.path("decision").asString()).isEqualTo("ALLOWED");
            assertThat(directTerminalMembership.path("membershipRevision").asString()).isEqualTo("3");
            assertThat(strings(directTerminalMembership.path("grantedScopes")))
                    .containsExactly(Operation.TERMINAL_JOB_READBACK.membershipScope());

            Instant revokedAt = Instant.now();
            insertMembershipRevision(principalId, workspaceId, membershipRef, 4,
                    "REVOKED", revokedAt.minusSeconds(1), revokedAt.plusSeconds(600), revokedAt, Set.of());
            HttpResponse<String> revokedFeed = mediaRequest(mediaPort, TENANT, firstToken,
                    "GET", "/api/v1/lifecycle-events", null);
            assertUndisclosedDenial(revokedFeed, 403, TENANT, principalId, run);
            HttpResponse<String> revokedAck = mediaRequest(mediaPort, TENANT, firstToken,
                    "PUT", "/api/v1/lifecycle-events/checkpoint",
                    JSON.writeValueAsString(Map.of("expectedVersion", 0, "deliveryReceipt", renewedReceipt)));
            assertUndisclosedDenial(revokedAck, 403, TENANT, principalId, run);
            assertCheckpointUnchanged(principalId, workspaceId, 0, 0, runtimeSchema);

            Instant expiredIssuedAt = Instant.now().minusSeconds(600);
            Instant expiredAt = Instant.now().minusSeconds(30);
            insertMembershipRevision(principalId, workspaceId, membershipRef, 5,
                    "ACTIVE", expiredIssuedAt, expiredAt, null, SHARED_WORKSPACE_SCOPES);
            HttpResponse<String> staleFeed = mediaRequest(mediaPort, TENANT, firstToken,
                    "GET", "/api/v1/lifecycle-events", null);
            assertUndisclosedDenial(staleFeed, 403, TENANT, principalId, run);
            HttpResponse<String> staleAck = mediaRequest(mediaPort, TENANT, firstToken,
                    "PUT", "/api/v1/lifecycle-events/checkpoint",
                    JSON.writeValueAsString(Map.of("expectedVersion", 0, "deliveryReceipt", renewedReceipt)));
            assertUndisclosedDenial(staleAck, 403, TENANT, principalId, run);
            assertCheckpointUnchanged(principalId, workspaceId, 0, 0, runtimeSchema);

            insertActiveRevision(principalId, workspaceId, membershipRef, 6, SHARED_WORKSPACE_SCOPES);
            HttpResponse<String> currentFeed = mediaRequest(mediaPort, TENANT, firstToken,
                    "GET", "/api/v1/lifecycle-events", null);
            assertAllowedFeed(currentFeed, TENANT, principalId, run);

            int jwksFetchesBeforeRotation = KEYCLOAK_PROXY.jwksFetchCount();
            keycloak.stop();
            keycloak = null;
            GenericContainer<?> rotatedKeycloak = keycloakContainer();
            keycloak = rotatedKeycloak;
            rotatedKeycloak.start();
            KEYCLOAK_PROXY.routeTo(rotatedKeycloak);
            JsonNode rotatedDiscovery = getJson(issuer + "/.well-known/openid-configuration");
            assertThat(rotatedDiscovery.path("issuer").asString()).isEqualTo(issuer);
            String rotatedToken = keycloakToken(KEYCLOAK_PROXY.baseUrl(), CLIENT,
                    "test-owner-tenant-a", PASSWORD);
            JsonNode rotatedClaims = jwtClaims(rotatedToken);
            assertOidcWorkspaceClaims(rotatedClaims, issuer, TENANT, AUDIENCE);
            assertThat(rotatedClaims.path("sub").asString()).isEqualTo(firstClaims.path("sub").asString());
            assertThat(jwtKeyId(rotatedToken)).isNotEqualTo(firstKid);

            HttpResponse<String> rotatedFeed = mediaRequest(mediaPort, TENANT, rotatedToken,
                    "GET", "/api/v1/lifecycle-events", null);
            assertAllowedFeed(rotatedFeed, TENANT, principalId, run);
            String rotatedReceipt = JSON.readTree(rotatedFeed.body()).path("deliveryReceipt").asString();
            assertThat(KEYCLOAK_PROXY.jwksFetchCount())
                    .as("Media and Shared refresh the configured JWKS after the unknown kid")
                    .isGreaterThan(jwksFetchesBeforeRotation);

            HttpResponse<String> retiredKeyDenied = mediaRequest(mediaPort, TENANT, firstToken,
                    "GET", "/api/v1/lifecycle-events", null);
            assertUndisclosedDenial(retiredKeyDenied, 401, TENANT, principalId, run);

            HttpResponse<String> ack = mediaRequest(mediaPort, TENANT, rotatedToken,
                    "PUT", "/api/v1/lifecycle-events/checkpoint",
                    JSON.writeValueAsString(Map.of("expectedVersion", 0, "deliveryReceipt", rotatedReceipt)));
            assertThat(ack.statusCode()).as(ack.body()).isEqualTo(200);
            JsonNode acknowledged = JSON.readTree(ack.body());
            assertThat(acknowledged.path("version").asLong()).isEqualTo(1);
            assertThat(acknowledged.path("nativePosition").asLong()).isEqualTo(3);
            HttpResponse<String> checkpoint = mediaRequest(mediaPort, TENANT, rotatedToken,
                    "GET", "/api/v1/lifecycle-events/checkpoint", null);
            assertThat(checkpoint.statusCode()).as(checkpoint.body()).isEqualTo(200);
            assertThat(JSON.readTree(checkpoint.body()).path("version").asLong()).isEqualTo(1);
            assertCheckpointUnchanged(principalId, workspaceId, 1, 3, runtimeSchema);
            assertMembershipLineage(principalId, workspaceId, membershipRef, 6);
            assertThat(authGatewayFixture.membershipResolveCount()).isGreaterThanOrEqualTo(8);
            assertAuthenticatedProjectAndProcessingRoutes(mediaPort, TENANT, principalId, workspaceId,
                    rotatedToken, run, runtimeSchema);

            Set<String> streamScopes = new LinkedHashSet<>(SHARED_WORKSPACE_SCOPES);
            streamScopes.add(STREAM_SESSION_SCOPE);
            insertActiveRevision(principalId, workspaceId, membershipRef, 7, streamScopes);
            HttpResponse<String> streamMembership = authGatewayFixture.resolveMembership(
                    rotatedToken, TENANT, workspaceId, STREAM_SESSION_SCOPE);
            assertThat(streamMembership.statusCode()).as(streamMembership.body()).isEqualTo(200);
            assertThat(strings(JSON.readTree(streamMembership.body()).path("grantedScopes")))
                    .containsExactly(STREAM_SESSION_SCOPE);

            String streamCorrelationId = "shared-it-stream-" + run;
            HttpResponse<String> openedStream = mediaRequest(mediaPort, TENANT, rotatedToken,
                    "POST", "/api/v1/streams", JSON.writeValueAsString(Map.of(
                            "tenantId", TENANT,
                            "principalId", principalId,
                            "correlationId", streamCorrelationId,
                            "streamKind", "AUDIO",
                            "providerHint", MediaLauncherProcessFixtures.StreamEffectProbe.PROVIDER_ID,
                            "maximumBufferedBytes", 128,
                            "leaseDuration", "PT30S",
                            "metadata", Map.of())));
            assertThat(openedStream.statusCode()).as(openedStream.body()).isEqualTo(201);
            JsonNode openedRegistration = JSON.readTree(openedStream.body());
            String streamSessionId = openedRegistration.path("session").path("sessionId").asString();
            String streamConnectionToken = openedRegistration.path("connectionToken").asString();
            assertThat(streamSessionId).isNotBlank();
            assertThat(streamConnectionToken).isNotBlank();
            assertThat(openedRegistration.path("session").path("state").asString()).isEqualTo("OPEN");
            assertStreamStateUnchanged(runtimeSchema, TENANT, principalId, workspaceId, streamSessionId);

            HttpResponse<String> openedStreamFeed = mediaRequest(mediaPort, TENANT, rotatedToken,
                    "GET", "/api/v1/lifecycle-events", null);
            assertThat(openedStreamFeed.statusCode()).as(openedStreamFeed.body()).isEqualTo(200);
            JsonNode openedStreamPage = JSON.readTree(openedStreamFeed.body());
            assertThat(openedStreamPage.path("checkpointVersion").asLong()).isEqualTo(2);
            assertThat(openedStreamPage.path("records").size()).isEqualTo(1);
            JsonNode openedStreamEvent = openedStreamPage.path("records").get(0).path("event");
            HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(
                    mediaEnvironment.get("MEDIA_DEV_LIVE_REDACTION_KEY").getBytes(StandardCharsets.UTF_8));
            String streamEventId = "media:media.stream.opened:" + streamSessionId + ":1";
            String streamAggregateRef = redactor.redact("aggregate", streamSessionId);
            assertThat(openedStreamEvent.path("eventRef").asString())
                    .isEqualTo(redactor.redact("event", streamEventId));
            assertThat(openedStreamEvent.path("eventType").asString()).isEqualTo("media.stream.opened");
            assertThat(openedStreamEvent.path("aggregateType").asString()).isEqualTo("stream");
            assertThat(openedStreamEvent.path("aggregateRef").asString()).isEqualTo(streamAggregateRef);
            assertThat(openedStreamEvent.path("aggregateVersion").asLong()).isEqualTo(1);
            assertThat(openedStreamPage.path("records").get(0).path("data").path("streamSessionId").asString())
                    .isEqualTo(streamAggregateRef);
            assertThat(openedStreamFeed.body()).doesNotContain(TENANT, principalId, streamSessionId, streamEventId);

            Instant streamRevokedAt = Instant.now();
            insertMembershipRevision(principalId, workspaceId, membershipRef, 8,
                    "REVOKED", streamRevokedAt.minusSeconds(1), streamRevokedAt.plusSeconds(600),
                    streamRevokedAt, Set.of());
            Map<String, String> streamHeaders = Map.of("X-Stream-Token", streamConnectionToken);
            HttpResponse<String> revokedConnect = mediaRequest(mediaPort, TENANT, rotatedToken,
                    "POST", "/api/v1/streams/" + streamSessionId + "/connect", null, streamHeaders);
            assertUndisclosedStreamDenial(revokedConnect, streamSessionId, streamConnectionToken,
                    TENANT, principalId, workspaceId);
            HttpResponse<String> revokedFrame = mediaBytesRequest(mediaPort, TENANT, rotatedToken,
                    "POST", "/api/v1/streams/" + streamSessionId + "/frames/0",
                    new byte[] {1, 2, 3}, streamHeaders);
            assertUndisclosedStreamDenial(revokedFrame, streamSessionId, streamConnectionToken,
                    TENANT, principalId, workspaceId);
            HttpResponse<String> revokedClose = mediaRequest(mediaPort, TENANT, rotatedToken,
                    "POST", "/api/v1/streams/" + streamSessionId + "/close", null, streamHeaders);
            assertUndisclosedStreamDenial(revokedClose, streamSessionId, streamConnectionToken,
                    TENANT, principalId, workspaceId);
            assertStreamStateUnchanged(runtimeSchema, TENANT, principalId, workspaceId, streamSessionId);
            assertThat(Files.exists(streamProviderEffects))
                    .as("revoked stream actions must not invoke the streaming provider")
                    .isFalse();
            passed = true;
        } finally {
            if (media != null) stopProcess(media);
            if (authGatewayFixture != null) authGatewayFixture.close();
            if (keycloak != null) keycloak.stop();
            KEYCLOAK_PROXY.clearBackend();
            dropTimelineSchema(timelineSchema);
            dropMediaRuntimeSchema(runtimeSchema);
            if (bucketCreated) deleteBucket(bucket);
            if (passed) {
                deleteTree(work);
            } else {
                System.err.println("Shared lifecycle integration logs retained in " + work);
            }
        }
    }

    @Test
    void realSubscriberRefreshesMembershipAtAckAndReplaysCommittedProjectionAfterRevisionRestore() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String bucket = "media-subscriber-membership-" + run;
        String timelineSchema = "media_dev_shared_" + run;
        String runtimeSchema = "media_runtime_shared_" + run;
        int sharedPort = freePort();
        int mediaPort = freePort();
        Path work = Files.createTempDirectory("media-subscriber-membership-it-");
        Path services = work.resolve("services");
        Path mediaLog = work.resolve("media.log");
        Path policySnapshot = work.resolve("media-policy.json");
        Process media = null;
        GenericContainer<?> keycloak = null;
        MediaSharedAuthGatewayFixture authGatewayFixture = null;
        boolean bucketCreated = false;
        boolean passed = false;
        try {
            MediaSharedAuthGatewayFixture.migrate(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
            createMediaRuntimeSchema(runtimeSchema);
            createBucket(bucket);
            bucketCreated = true;

            keycloak = keycloakContainer();
            keycloak.start();
            KEYCLOAK_PROXY.routeTo(keycloak);
            String issuer = KEYCLOAK_PROXY.baseUrl() + "/realms/" + REALM;
            String jwksUri = issuer + "/protocol/openid-connect/certs";
            String token = keycloakToken(KEYCLOAK_PROXY.baseUrl(), CLIENT,
                    "test-owner-tenant-a", PASSWORD);
            JsonNode claims = jwtClaims(token);
            assertOidcWorkspaceClaims(claims, issuer, TENANT, AUDIENCE);
            String principalId = MediaVerifiedIdentityContracts.oidcPrincipalId(
                    issuer, claims.path("sub").asString());
            String workspaceId = MediaDevProjectTimelineRuntime.developmentWorkspaceId(TENANT, principalId);
            String membershipRef = UUID.randomUUID().toString();
            Instant now = Instant.now();
            resetMembershipHistory(principalId, workspaceId);
            insertMembershipRevision(principalId, workspaceId, membershipRef, 1,
                    "ACTIVE", now.minusSeconds(1), now.plusSeconds(600), null, SHARED_WORKSPACE_SCOPES);

            authGatewayFixture = MediaSharedAuthGatewayFixture.start(
                    work.resolve("shared-auth"), POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                    POSTGRES.getPassword(), sharedPort, issuer, jwksUri, AUDIENCE, SHARED_PURPOSE);
            Map<String, String> mediaEnvironment = mediaEnvironment(bucket, mediaPort, timelineSchema, runtimeSchema);
            mediaEnvironment.put("AUTH_GATEWAY_URL", authGatewayFixture.baseUrl());
            mediaEnvironment.put("JAVA_TOOL_OPTIONS", authGatewayFixture.javaToolOptions());
            mediaEnvironment.put("MEDIA_OIDC_ISSUER", issuer);
            mediaEnvironment.put("MEDIA_OIDC_AUDIENCE", AUDIENCE);
            mediaEnvironment.put("MEDIA_OIDC_JWKS_URI", jwksUri);
            mediaEnvironment.put("MEDIA_OIDC_TENANT_CLAIM", "media_tenant");
            mediaEnvironment.put("MEDIA_OIDC_PERMISSION_CLAIMS", "media_permissions");
            mediaEnvironment.put("MEDIA_OIDC_CLOCK_SKEW_SECONDS", "0");
            mediaEnvironment.put("MEDIA_OIDC_JWKS_TTL_SECONDS", "10");
            mediaEnvironment.put("MEDIA_OIDC_JWKS_MIN_REFRESH_SECONDS", "1");
            mediaEnvironment.put("MEDIA_OIDC_REQUIRED", "true");
            Path tokenFile = work.resolve("subscriber-token.txt");
            Files.writeString(tokenFile, token + "\n", StandardCharsets.UTF_8);
            mediaEnvironment.put("MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_ENABLED", "true");
            mediaEnvironment.put("MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_WORKSPACE_ID", workspaceId);
            mediaEnvironment.put("MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_PAGE_SIZE", "10");
            mediaEnvironment.put("MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_POLL_INTERVAL_MS", "1000");
            mediaEnvironment.put("MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_TOKEN_FILE", tokenFile.toAbsolutePath().toString());
            String sessionId = "shared-it-session-" + run;
            writeLifecyclePolicy(policySnapshot, TENANT, principalId, workspaceId,
                    "unused-test-target");
            mediaEnvironment.put("MEDIA_POLICY_SNAPSHOT_PATH", policySnapshot.toAbsolutePath().toString());
            mediaEnvironment.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(Files.readAllBytes(policySnapshot)));
            installProcessingProvider(services);
            installStreamEffectProbe(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved integration runtime classpath").isNotBlank();
            String mediaClasspath = services + java.io.File.pathSeparator + childClasspath;

            media = startMediaLauncher(mediaClasspath, mediaEnvironment, mediaLog);
            awaitMediaReady(media, mediaPort);
            installProjectionCommitMembershipRevocation(runtimeSchema, principalId, workspaceId, membershipRef,
                    withoutProjectionApplyScope());

            awaitMembershipResolveCount(authGatewayFixture, 2, Duration.ofSeconds(30));
            int resolveCountBeforeEvent = authGatewayFixture.membershipResolveCount();
            awaitMembershipResolveCount(authGatewayFixture, resolveCountBeforeEvent + 2, Duration.ofSeconds(30));
            int projectionResolveCountAtSeed = authGatewayFixture.membershipResolutionCount(
                    Operation.PROJECTION_APPLY.membershipScope(), "ALLOWED", "1");
            int ackResolveCountAtSeed = authGatewayFixture.membershipResolutionCount(
                    Operation.CHECKPOINT_ACK.membershipScope(), "ALLOWED", "2");
            seedNativeLifecycleEvent(mediaEnvironment, TENANT, principalId, workspaceId, run);

            awaitProjectionCommitMembershipRevocation(
                    runtimeSchema, authGatewayFixture, projectionResolveCountAtSeed + 1,
                    ackResolveCountAtSeed + 1, Duration.ofSeconds(45));
            awaitMediaLogContains(mediaLog,
                    "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_CYCLE_FAILED failureKind=CONFLICT",
                    Duration.ofSeconds(15));
            assertThat(membershipScopes(principalId, workspaceId, 2))
                    .containsExactlyInAnyOrderElementsOf(withoutProjectionApplyScope());
            assertThat(projectionReceiptCount(runtimeSchema, TENANT, workspaceId)).isEqualTo(1);
            assertThat(projectionHeadCount(runtimeSchema, TENANT, workspaceId)).isEqualTo(1);
            assertCheckpointUnchanged(principalId, workspaceId, 0, 0, runtimeSchema);
            assertAckReceiptCount(runtimeSchema, principalId, workspaceId, 0);

            int ackResolveCountAtRevisionThree = authGatewayFixture.membershipResolutionCount(
                    Operation.CHECKPOINT_ACK.membershipScope(), "ALLOWED", "3");
            insertActiveRevision(principalId, workspaceId, membershipRef, 3, SHARED_WORKSPACE_SCOPES);
            awaitMembershipResolutionCount(authGatewayFixture,
                    Operation.CHECKPOINT_ACK.membershipScope(), "ALLOWED", "3",
                    ackResolveCountAtRevisionThree + 1, Duration.ofSeconds(45));
            awaitCheckpoint(principalId, workspaceId, 1, 1, runtimeSchema, Duration.ofSeconds(45));
            assertThat(projectionReceiptCount(runtimeSchema, TENANT, workspaceId)).isEqualTo(1);
            assertThat(projectionHeadCount(runtimeSchema, TENANT, workspaceId)).isEqualTo(1);
            assertCheckpointUnchanged(principalId, workspaceId, 1, 1, runtimeSchema);
            assertAckReceiptCount(runtimeSchema, principalId, workspaceId, 1);
            passed = true;
        } finally {
            if (media != null) stopProcess(media);
            if (authGatewayFixture != null) authGatewayFixture.close();
            if (keycloak != null) keycloak.stop();
            KEYCLOAK_PROXY.clearBackend();
            dropTimelineSchema(timelineSchema);
            dropMediaRuntimeSchema(runtimeSchema);
            if (bucketCreated) deleteBucket(bucket);
            if (passed) {
                deleteTree(work);
            } else {
                System.err.println("Shared subscriber integration logs retained in " + work);
            }
        }
    }

    private static GenericContainer<?> keycloakContainer() {
        return new GenericContainer<>(DockerImageName.parse(KEYCLOAK_IMAGE))
                .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "it-admin")
                .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", "media-shared-key-rotation-test-admin")
                .withEnv("KC_PROXY_HEADERS", "xforwarded")
                .withEnv("KC_HOSTNAME_STRICT", "false")
                .withCommand("start-dev", "--import-realm")
                .withCopyFileToContainer(MountableFile.forHostPath(KEYCLOAK_REALM_FILE),
                        "/opt/keycloak/data/import/ghatana-media-test-realm.json")
                .withExposedPorts(8080)
                .waitingFor(Wait.forHttp("/realms/" + REALM).forPort(8080).forStatusCode(200)
                        .withStartupTimeout(Duration.ofMinutes(4)));
    }

    private static Path generatedKeycloakRealm() {
        try (var input = MediaSharedLifecycleMembershipIntegrationIT.class
                .getResourceAsStream("/keycloak/ghatana-media-test-realm.json")) {
            if (input == null) throw new IllegalStateException("Media test realm resource is missing");
            ObjectNode realm = (ObjectNode) JSON.readTree(input);
            for (JsonNode value : realm.path("clients")) {
                String clientId = value.path("clientId").asString();
                if (CLIENT.equals(clientId) || OTHER_AUDIENCE_CLIENT.equals(clientId)) {
                    ArrayNode mappers = (ArrayNode) value.path("protocolMappers");
                    mappers.add(hardcodedMapper("workspace-purpose", "purpose", SHARED_PURPOSE, "String"));
                    mappers.add(hardcodedMapper("workspace-access-type", "typ", "Bearer", "String"));
                    mappers.add(hardcodedMapper("workspace-not-before", "nbf", "1", "long"));
                    mappers.add(userAttributeMapper());
                    mappers.add(hardcodedMapper("media-route-permissions", "media_permissions",
                            "media:event:read media:event:checkpoint media:job:read media:job:create "
                                    + "media:artifact:create media:artifact:write media:artifact:read "
                                    + "media:project:dev:create media:stream:create media:stream:write "
                                    + "media:stream:close", "String"));
                }
            }
            for (JsonNode value : realm.path("users")) {
                ObjectNode user = (ObjectNode) value;
                String username = user.path("username").asString();
                if ("test-owner-tenant-a".equals(username)) {
                    user.put("id", "00000000-0000-4000-8000-000000000001");
                    user.set("attributes", JSON.createObjectNode()
                            .set("tenantId", JSON.createArrayNode().add(TENANT)));
                } else if ("test-owner-tenant-b".equals(username)) {
                    user.set("attributes", JSON.createObjectNode()
                            .set("tenantId", JSON.createArrayNode().add(TENANT)));
                }
            }
            Path realmFile = Files.createTempFile("media-shared-keycloak-realm-", ".json");
            Files.writeString(realmFile, JSON.writeValueAsString(realm), StandardCharsets.UTF_8);
            realmFile.toFile().deleteOnExit();
            return realmFile;
        } catch (Exception failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    private static ObjectNode hardcodedMapper(String name, String claim, String value, String jsonType) {
        ObjectNode mapper = JSON.createObjectNode();
        mapper.put("name", name);
        mapper.put("protocol", "openid-connect");
        mapper.put("protocolMapper", "oidc-hardcoded-claim-mapper");
        mapper.put("consentRequired", false);
        ObjectNode config = JSON.createObjectNode();
        config.put("claim.name", claim);
        config.put("claim.value", value);
        config.put("jsonType.label", jsonType);
        config.put("id.token.claim", "false");
        config.put("access.token.claim", "true");
        config.put("introspection.token.claim", "true");
        mapper.set("config", config);
        return mapper;
    }

    private static ObjectNode userAttributeMapper() {
        ObjectNode mapper = JSON.createObjectNode();
        mapper.put("name", "shared-tenant-id");
        mapper.put("protocol", "openid-connect");
        mapper.put("protocolMapper", "oidc-usermodel-attribute-mapper");
        mapper.put("consentRequired", false);
        ObjectNode config = JSON.createObjectNode();
        config.put("user.attribute", "tenantId");
        config.put("claim.name", "tenantId");
        config.put("jsonType.label", "String");
        config.put("id.token.claim", "false");
        config.put("access.token.claim", "true");
        config.put("introspection.token.claim", "true");
        config.put("userinfo.token.claim", "false");
        mapper.set("config", config);
        return mapper;
    }

    private static Map<String, String> mediaEnvironment(
            String bucket, int port, String timelineSchema, String runtimeSchema) {
        Map<String, String> environment = new HashMap<>();
        environment.put("MEDIA_RUNTIME_ENABLED", "true");
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        environment.put("MEDIA_PROFILE", "dev");
        environment.put("MEDIA_EVENT_PLANE_ENABLED", "false");
        environment.put("MEDIA_DEV_IDENTITY_ENABLED", "true");
        environment.put("MEDIA_DEV_JWT_HMAC_SECRET", "media-shared-it-unused-dev-secret");
        environment.put("MEDIA_HTTP_PORT", Integer.toString(port));
        environment.put("MEDIA_LOCAL_PROVIDER_ENABLED", "true");
        environment.put("MEDIA_POSTGRES_JDBC_URL", mediaJdbcUrl(runtimeSchema));
        environment.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        environment.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_LAUNCHER_DB_PASSWORD");
        environment.put("MEDIA_LAUNCHER_DB_PASSWORD", POSTGRES.getPassword());
        environment.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        environment.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        environment.put("MEDIA_S3_BUCKET", bucket);
        environment.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpointOverride(S3).toString());
        environment.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_LAUNCHER_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_LAUNCHER_SECRET");
        environment.put("MEDIA_LAUNCHER_ACCESS", LOCALSTACK.getAccessKey());
        environment.put("MEDIA_LAUNCHER_SECRET", LOCALSTACK.getSecretKey());
        environment.put("MEDIA_LIFECYCLE_FEED_TOKEN_KEY_REFERENCE", "secret:env:MEDIA_DEV_LIVE_FEED_TOKEN_KEY");
        environment.put("MEDIA_DEV_LIVE_FEED_TOKEN_KEY", fixtureSecret());
        environment.put("MEDIA_LIFECYCLE_REDACTION_KEY_REFERENCE", "secret:env:MEDIA_DEV_LIVE_REDACTION_KEY");
        environment.put("MEDIA_DEV_LIVE_REDACTION_KEY", fixtureSecret());
        environment.put("MEDIA_PROJECT_TIMELINE_DEV_ENABLED", "true");
        environment.put("MEDIA_PROJECT_TIMELINE_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        environment.put("MEDIA_PROJECT_TIMELINE_SCHEMA", timelineSchema);
        environment.put("MEDIA_PROJECT_TIMELINE_POSTGRES_USER", POSTGRES.getUsername());
        environment.put("MEDIA_PROJECT_TIMELINE_POSTGRES_PASSWORD_REFERENCE",
                "secret:env:MEDIA_PROJECT_TIMELINE_DB_PASSWORD");
        environment.put("MEDIA_PROJECT_TIMELINE_DB_PASSWORD", POSTGRES.getPassword());
        // Keep the Shared policy snapshot for lifecycle authorization while selecting no
        // source-rights authority for the explicitly local, non-production VISION diagnostic.
        environment.put("MEDIA_SOURCE_AUTHORIZATION_AUTHORITY_ID", "unselected-for-local-vision-it");
        return environment;
    }

    private static String fixtureSecret() {
        byte[] secret = new byte[32];
        FIXTURE_SECRET_RANDOM.nextBytes(secret);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    }

    private static Process startMediaLauncher(String classpath, Map<String, String> environment, Path log)
            throws IOException {
        ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, "com.ghatana.media.launcher.MediaLauncher");
        builder.environment().putAll(environment);
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        return builder.start();
    }

    private static void awaitMediaReady(Process process, int port) throws Exception {
        long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        URI ready = URI.create("http://127.0.0.1:" + port + "/health/ready");
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) throw new AssertionError("MediaLauncher exited: " + process.exitValue());
            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(ready).timeout(Duration.ofSeconds(3)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) return;
            } catch (IOException ignored) { }
            Thread.sleep(200);
        }
        throw new AssertionError("MediaLauncher did not become ready at " + ready);
    }

    private static void seedNativeLifecycleEvent(
            Map<String, String> environment, String tenant, String principal, String workspace, String run)
            throws Exception {
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment)) {
            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire(environment);
            try {
                Instant now = Instant.now();
                String sessionId = "shared-it-session-" + run;
                StreamSession session = new StreamSession(
                        tenant, sessionId, principal, StreamKind.AUDIO, "shared-it", StreamState.OPEN,
                        -1, 0, 1024, 0, now.plusSeconds(300), now, now, null, Map.of(), 1,
                        "", 0, StreamFinality.NONE, null, "", null, null, null, null, null, 0);
                MediaLifecycleEventIntent event = new MediaLifecycleEventIntent(
                        "media:media.stream.opened:" + sessionId + ":1", "media.stream.opened",
                        MediaLifecycleEventIntent.EVENT_VERSION, tenant, principal, "shared-it-correlation-" + run,
                        "", "stream-session", sessionId, 1, now, "INTERNAL",
                        Map.of("streamSessionId", sessionId, "streamKind", "AUDIO", "streamState", "OPEN"));
                try (PostgresqlMediaStreamSessionStore store = new PostgresqlMediaStreamSessionStore()) {
                    store.createWithLifecycleIntent(session, "a".repeat(64), event, workspace);
                }
            } finally {
                state.release();
            }
        }
    }

    private static void installProcessingProvider(Path services) throws IOException {
        Path serviceDir = services.resolve("META-INF/services");
        Files.createDirectories(serviceDir);
        Files.writeString(serviceDir.resolve(
                "com.ghatana.media.runtime.MediaRuntimeContracts$MediaProcessingProvider"),
                MediaLauncherProcessFixtures.Stt.class.getName() + "\n");
    }

    private static void installStreamEffectProbe(Path services) throws IOException {
        Path serviceDir = services.resolve("META-INF/services");
        Files.createDirectories(serviceDir);
        Files.writeString(serviceDir.resolve(
                "com.ghatana.media.runtime.MediaRuntimeContracts$MediaStreamingProvider"),
                MediaLauncherProcessFixtures.StreamEffectProbe.class.getName() + "\n");
    }

    private static void writeLifecyclePolicy(
            Path path, String tenant, String principal, String workspace, String terminalAggregateRef)
            throws Exception {
        List<Map<String, Object>> rules = new ArrayList<>();
        int index = 0;
        for (Operation operation : List.of(Operation.FEED_READ, Operation.CHECKPOINT_READ,
                Operation.CHECKPOINT_ACK, Operation.PROJECTION_APPLY, Operation.TERMINAL_JOB_READBACK)) {
            String targetType = switch (operation) {
                case FEED_READ -> "MEDIA_LIFECYCLE_FEED";
                case CHECKPOINT_READ, CHECKPOINT_ACK -> "MEDIA_LIFECYCLE_CHECKPOINT";
                case PROJECTION_APPLY -> "MEDIA_LIFECYCLE_PROJECTION";
                case TERMINAL_JOB_READBACK -> "MEDIA_JOB";
            };
            String action = operation == Operation.CHECKPOINT_ACK || operation == Operation.PROJECTION_APPLY
                    ? "WRITE_REVERSIBLE" : "READ";
            String policyTargetId = operation == Operation.TERMINAL_JOB_READBACK
                    ? terminalAggregateRef : "media.lifecycle.v1";
            Map<String, String> conditions = new LinkedHashMap<>(Map.of(
                    "actorPrincipalId", principal,
                    "workspaceId", workspace,
                    "operation", operation.operationId(),
                    "policyTargetType", targetType));
            conditions.put("policyTargetId", policyTargetId);
            rules.add(Map.of(
                    "id", "shared-it-lifecycle-" + (++index),
                    "name", "single actor lifecycle integration rule",
                    "priority", 1,
                    "applicableActionClasses", List.of(action),
                    "applicableCriticalities", List.of("HIGH"),
                    "tenantScopes", List.of(tenant),
                    "decision", "ALLOW",
                    "conditions", conditions,
                    "enabled", true));
        }
        byte[] bytes = JSON.writeValueAsBytes(Map.of(
                "schemaVersion", "media.policy-snapshot.v1",
                "source", "test-fixture:shared-oidc-lifecycle-integration",
                "version", "shared-oidc-lifecycle-v1",
                "rules", rules));
        Files.write(path, bytes);
    }

    private static String seedTerminalLifecycleJob(Map<String, String> environment, String tenant,
            String principal, String workspace, String jobId, String run) throws Exception {
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment)) {
            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire(environment);
            try {
                Instant acceptedAt = Instant.now();
                var accepted = new com.ghatana.media.runtime.MediaLifecycleEvent(
                        "shared-it-job-accepted-" + run, "media.job.accepted", tenant, principal,
                        "shared-it-job-correlation-" + run, "", "processing-job", jobId, 1,
                        "INTERNAL", acceptedAt,
                        Map.of("jobId", jobId, "operationRef", "media.operation-slice.submit-job",
                                "admissionState", "ACCEPTED"));
                try (Connection connection = state.connection()) {
                    connection.setAutoCommit(false);
                    try (PreparedStatement insert = connection.prepareStatement("""
                            INSERT INTO media_processing_jobs
                                (tenant_id,job_id,request_id,artifact_id,job_type,provider_id,status,created_at,
                                 result_json,failure_code,version,principal_id,workspace_id)
                            VALUES (?,?,?,?,'VISION','shared-it-fixture','ACCEPTED',?,'{}','',1,?,?)
                            """)) {
                        insert.setString(1, tenant);
                        insert.setString(2, jobId);
                        insert.setString(3, "shared-it-request-" + run);
                        insert.setString(4, "shared-it-artifact-" + run);
                        insert.setLong(5, acceptedAt.toEpochMilli());
                        insert.setString(6, principal);
                        insert.setString(7, workspace);
                        assertThat(insert.executeUpdate()).isEqualTo(1);
                    }
                    PostgresqlMediaLifecycleOutboxWriter.insert(connection, state.mapper(), accepted,
                            state.lifecycleIdentifierRedactor(), 0, workspace);
                    try (PreparedStatement update = connection.prepareStatement("""
                            UPDATE media_processing_jobs
                            SET status='FAILED',failure_code='SHARED_IT_FIXTURE_FAILURE',completed_at=?,version=2
                            WHERE tenant_id=? AND job_id=?
                            """)) {
                        update.setLong(1, Instant.now().toEpochMilli());
                        update.setString(2, tenant);
                        update.setString(3, jobId);
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    var failed = new com.ghatana.media.runtime.MediaLifecycleEvent(
                            "shared-it-job-failed-" + run, "media.job.failed", tenant, principal,
                            "shared-it-job-correlation-" + run, "", "processing-job", jobId, 2,
                            "INTERNAL", Instant.now(),
                            Map.of("jobId", jobId, "jobState", "FAILED", "failureCode", "SHARED_IT_FIXTURE_FAILURE"));
                    PostgresqlMediaLifecycleOutboxWriter.insert(connection, state.mapper(), failed,
                            state.lifecycleIdentifierRedactor(), 0, workspace);
                    connection.commit();
                }
                return state.lifecycleIdentifierRedactor().redact("aggregate", jobId);
            } finally {
                state.release();
            }
        }
    }

    private static void insertActiveRevision(
            String principal, String workspace, String membershipRef, long revision, Set<String> scopes)
            throws Exception {
        Instant now = Instant.now();
        insertMembershipRevision(principal, workspace, membershipRef, revision,
                "ACTIVE", now.minusSeconds(1), now.plusSeconds(600), null, scopes);
    }

    private static void insertMembershipRevision(
            String principal, String workspace, String membershipRef, long revision, String state,
            Instant issuedAt, Instant expiresAt, Instant revokedAt, Set<String> scopes) throws Exception {
        MediaSharedAuthGatewayFixture.insertMembershipRevision(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), TENANT, principal, workspace,
                membershipRef, revision, state, issuedAt, expiresAt, revokedAt, scopes);
    }

    private static void resetMembershipHistory(String principal, String workspace) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            try (PreparedStatement deleteScopes = connection.prepareStatement("""
                    DELETE FROM auth_workspace_membership_scope
                    WHERE tenant_id = ? AND principal_id = ? AND workspace_id = ?
                    """)) {
                deleteScopes.setString(1, TENANT);
                deleteScopes.setString(2, principal);
                deleteScopes.setString(3, workspace);
                deleteScopes.executeUpdate();
            }
            try (PreparedStatement deleteRevisions = connection.prepareStatement("""
                    DELETE FROM auth_workspace_membership_revision
                    WHERE tenant_id = ? AND principal_id = ? AND workspace_id = ?
                    """)) {
                deleteRevisions.setString(1, TENANT);
                deleteRevisions.setString(2, principal);
                deleteRevisions.setString(3, workspace);
                deleteRevisions.executeUpdate();
            }
        }
    }

    private static void persistWorkspaceSelection(String schema, String tenant, String principal, String workspace)
            throws Exception {
        if (!schema.matches("media_dev_[a-z0-9_]{1,48}")) throw new IllegalArgumentException("unsafe test schema");
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO "%s".media_dev_workspace_context (tenant_id,principal_id,workspace_id)
                     VALUES (?,?,?) ON CONFLICT (tenant_id,principal_id)
                     DO UPDATE SET workspace_id=EXCLUDED.workspace_id
                     """.formatted(schema))) {
            statement.setString(1, tenant);
            statement.setString(2, principal);
            statement.setString(3, workspace);
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    private static void assertCheckpointUnchanged(String principal, String workspace,
            long expectedVersion, long expectedPosition, String runtimeSchema) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     mediaJdbcUrl(runtimeSchema), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement query = connection.prepareStatement("""
                     SELECT checkpoint_version,native_position FROM media_lifecycle_workspace_checkpoints
                     WHERE tenant_id=? AND principal_id=? AND workspace_id=? AND family_key='media.lifecycle.v1'
                     """)) {
            query.setString(1, TENANT);
            query.setString(2, principal);
            query.setString(3, workspace);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    assertThat(expectedVersion).isZero();
                    assertThat(expectedPosition).isZero();
                    return;
                }
                assertThat(rows.getLong("checkpoint_version")).isEqualTo(expectedVersion);
                assertThat(rows.getLong("native_position")).isEqualTo(expectedPosition);
                assertThat(rows.next()).isFalse();
            }
        }
    }

    private static Set<String> withoutProjectionApplyScope() {
        Set<String> scopes = new LinkedHashSet<>(SHARED_WORKSPACE_SCOPES);
        scopes.remove(Operation.PROJECTION_APPLY.membershipScope());
        return scopes;
    }

    private static void installProjectionCommitMembershipRevocation(
            String runtimeSchema, String principal, String workspace, String membershipRef, Set<String> remainingScopes)
            throws Exception {
        if (!runtimeSchema.matches("media_runtime_shared_[a-z0-9]{12}")) {
            throw new IllegalArgumentException("Invalid isolated Media runtime schema");
        }
        String createTable = """
                CREATE TABLE "%s".media_test_projection_membership_transition (
                    singleton_id INTEGER PRIMARY KEY CHECK (singleton_id = 1),
                    tenant_id TEXT NOT NULL,
                    principal_id TEXT NOT NULL,
                    workspace_id TEXT NOT NULL,
                    membership_ref TEXT NOT NULL,
                    remaining_scopes TEXT[] NOT NULL,
                    fired BOOLEAN NOT NULL DEFAULT FALSE
                );
                """.formatted(runtimeSchema);
        String createFunction = """
                CREATE OR REPLACE FUNCTION "%s".media_test_revoke_projection_after_receipt()
                RETURNS TRIGGER LANGUAGE plpgsql AS $$
                DECLARE transition RECORD;
                BEGIN
                    SELECT * INTO transition
                    FROM "%s".media_test_projection_membership_transition
                    WHERE singleton_id = 1 AND NOT fired
                    FOR UPDATE;
                    IF FOUND THEN
                        IF NEW.tenant_id = transition.tenant_id
                                AND NEW.workspace_id = transition.workspace_id
                                AND NEW.subscription_id = 'media.lifecycle.v1' THEN
                            INSERT INTO public.auth_workspace_membership_revision
                                (tenant_id,principal_id,workspace_id,membership_revision,membership_state,
                                 issued_at,expires_at,revoked_at,membership_ref)
                            VALUES (transition.tenant_id,transition.principal_id,transition.workspace_id,
                                    2::numeric,'ACTIVE',CURRENT_TIMESTAMP,
                                    CURRENT_TIMESTAMP + INTERVAL '10 minutes',NULL,transition.membership_ref);
                            INSERT INTO public.auth_workspace_membership_scope
                                (tenant_id,principal_id,workspace_id,membership_revision,scope_id)
                            SELECT transition.tenant_id,transition.principal_id,transition.workspace_id,
                                   2::numeric,scopes.scope_id
                            FROM unnest(transition.remaining_scopes) AS scopes(scope_id);
                            UPDATE "%s".media_test_projection_membership_transition
                            SET fired = TRUE WHERE singleton_id = 1;
                        END IF;
                    END IF;
                    RETURN NEW;
                END;
                $$;
                """.formatted(runtimeSchema, runtimeSchema, runtimeSchema);
        String createTrigger = """
                CREATE TRIGGER media_test_projection_membership_transition
                AFTER INSERT ON "%s".media_lifecycle_projection_receipts
                FOR EACH ROW EXECUTE FUNCTION "%s".media_test_revoke_projection_after_receipt();
                """.formatted(runtimeSchema, runtimeSchema);
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute(createTable);
            statement.execute(createFunction);
            statement.execute(createTrigger);
        }
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement insert = connection.prepareStatement("""
                     INSERT INTO "%s".media_test_projection_membership_transition
                         (singleton_id,tenant_id,principal_id,workspace_id,membership_ref,remaining_scopes)
                     VALUES (1,?,?,?,?,?)
                     """.formatted(runtimeSchema))) {
            insert.setString(1, TENANT);
            insert.setString(2, principal);
            insert.setString(3, workspace);
            insert.setString(4, membershipRef);
            insert.setArray(5, connection.createArrayOf("text", remainingScopes.toArray(String[]::new)));
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
    }

    private static void awaitMembershipResolveCount(
            MediaSharedAuthGatewayFixture fixture, int minimum, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (fixture.membershipResolveCount() >= minimum) return;
            Thread.sleep(50);
        }
        assertThat(fixture.membershipResolveCount()).isGreaterThanOrEqualTo(minimum);
    }

    private static void awaitProjectionCommitMembershipRevocation(
            String runtimeSchema, MediaSharedAuthGatewayFixture fixture, int minimumProjectionResolveCount,
            int minimumAckResolveCount, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (projectionMembershipTransitionFired(runtimeSchema)
                    && fixture.membershipResolutionCount(Operation.PROJECTION_APPLY.membershipScope(), "ALLOWED", "1")
                            >= minimumProjectionResolveCount
                    && fixture.membershipResolutionCount(Operation.CHECKPOINT_ACK.membershipScope(), "ALLOWED", "2")
                            >= minimumAckResolveCount) return;
            Thread.sleep(50);
        }
        assertThat(projectionMembershipTransitionFired(runtimeSchema)).isTrue();
        assertThat(fixture.membershipResolutionCount(
                Operation.PROJECTION_APPLY.membershipScope(), "ALLOWED", "1"))
                .isGreaterThanOrEqualTo(minimumProjectionResolveCount);
        assertThat(fixture.membershipResolutionCount(
                Operation.CHECKPOINT_ACK.membershipScope(), "ALLOWED", "2"))
                .isGreaterThanOrEqualTo(minimumAckResolveCount);
    }

    private static void awaitMembershipResolutionCount(
            MediaSharedAuthGatewayFixture fixture, String scope, String decision, String revision,
            int minimum, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (fixture.membershipResolutionCount(scope, decision, revision) >= minimum) return;
            Thread.sleep(50);
        }
        assertThat(fixture.membershipResolutionCount(scope, decision, revision)).isGreaterThanOrEqualTo(minimum);
    }

    private static void awaitMediaLogContains(Path mediaLog, String expected, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.exists(mediaLog) && Files.readString(mediaLog).contains(expected)) return;
            Thread.sleep(50);
        }
        assertThat(Files.exists(mediaLog) ? Files.readString(mediaLog) : "").contains(expected);
    }

    private static boolean projectionMembershipTransitionFired(String runtimeSchema) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     mediaJdbcUrl(runtimeSchema), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = connection.prepareStatement(
                     "SELECT fired FROM media_test_projection_membership_transition WHERE singleton_id=1");
             ResultSet rows = query.executeQuery()) {
            return rows.next() && rows.getBoolean(1);
        }
    }

    private static Set<String> membershipScopes(String principal, String workspace, long revision) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement query = connection.prepareStatement("""
                     SELECT scope_id FROM auth_workspace_membership_scope
                     WHERE tenant_id=? AND principal_id=? AND workspace_id=? AND membership_revision=?::numeric
                     ORDER BY scope_id
                     """)) {
            query.setString(1, TENANT);
            query.setString(2, principal);
            query.setString(3, workspace);
            query.setBigDecimal(4, java.math.BigDecimal.valueOf(revision));
            try (ResultSet rows = query.executeQuery()) {
                Set<String> scopes = new LinkedHashSet<>();
                while (rows.next()) scopes.add(rows.getString(1));
                return scopes;
            }
        }
    }

    private static long projectionReceiptCount(String runtimeSchema, String tenant, String workspace)
            throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     mediaJdbcUrl(runtimeSchema), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement query = connection.prepareStatement("""
                     SELECT count(*) FROM media_lifecycle_projection_receipts
                     WHERE tenant_id=? AND workspace_id=? AND subscription_id='media.lifecycle.v1'
                     """)) {
            query.setString(1, tenant);
            query.setString(2, workspace);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    private static long projectionHeadCount(String runtimeSchema, String tenant, String workspace)
            throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     mediaJdbcUrl(runtimeSchema), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement query = connection.prepareStatement("""
                     SELECT count(*) FROM media_lifecycle_projection_heads
                     WHERE tenant_id=? AND workspace_id=? AND subscription_id='media.lifecycle.v1'
                       AND aggregate_version=1
                     """)) {
            query.setString(1, tenant);
            query.setString(2, workspace);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    private static void awaitCheckpoint(String principal, String workspace, long expectedVersion,
            long expectedPosition, String runtimeSchema, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            try (Connection connection = DriverManager.getConnection(
                         mediaJdbcUrl(runtimeSchema), POSTGRES.getUsername(), POSTGRES.getPassword());
                 PreparedStatement query = connection.prepareStatement("""
                         SELECT checkpoint_version,native_position FROM media_lifecycle_workspace_checkpoints
                         WHERE tenant_id=? AND principal_id=? AND workspace_id=?
                           AND family_key='media.lifecycle.v1'
                         """)) {
                query.setString(1, TENANT);
                query.setString(2, principal);
                query.setString(3, workspace);
                try (ResultSet rows = query.executeQuery()) {
                    if (rows.next() && rows.getLong(1) == expectedVersion
                            && rows.getLong(2) == expectedPosition) return;
                }
            }
            Thread.sleep(50);
        }
        assertCheckpointUnchanged(principal, workspace, expectedVersion, expectedPosition, runtimeSchema);
    }

    private static void assertAckReceiptCount(
            String runtimeSchema, String principal, String workspace, long expectedCount) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     mediaJdbcUrl(runtimeSchema), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement query = connection.prepareStatement("""
                     SELECT count(*) FROM media_lifecycle_workspace_ack_receipts
                     WHERE tenant_id=? AND principal_id=? AND workspace_id=? AND family_key='media.lifecycle.v1'
                     """)) {
            query.setString(1, TENANT);
            query.setString(2, principal);
            query.setString(3, workspace);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                assertThat(rows.getLong(1)).isEqualTo(expectedCount);
            }
        }
    }

    private static void assertStreamStateUnchanged(
            String runtimeSchema, String tenant, String principal, String workspace, String sessionId)
            throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     mediaJdbcUrl(runtimeSchema), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement query = connection.prepareStatement("""
                     SELECT state,version,last_sequence,buffered_bytes,workspace_id,
                            (SELECT COUNT(*) FROM media_processing_lifecycle_outbox
                             WHERE tenant_id=? AND aggregate_type='stream-session' AND aggregate_id=?)
                                AS lifecycle_events
                     FROM media_stream_sessions
                     WHERE tenant_id=? AND principal_id=? AND session_id=?
                     """)) {
            query.setString(1, tenant);
            query.setString(2, sessionId);
            query.setString(3, tenant);
            query.setString(4, principal);
            query.setString(5, sessionId);
            try (ResultSet rows = query.executeQuery()) {
                assertThat(rows.next()).as("the exact opened stream row remains persisted").isTrue();
                assertThat(rows.getString("state")).isEqualTo("OPEN");
                assertThat(rows.getLong("version")).isEqualTo(1);
                assertThat(rows.getLong("last_sequence")).isEqualTo(-1);
                assertThat(rows.getLong("buffered_bytes")).isZero();
                assertThat(rows.getString("workspace_id")).isEqualTo(workspace);
                assertThat(rows.getLong("lifecycle_events")).isEqualTo(1);
                assertThat(rows.next()).isFalse();
            }
        }
    }

    private static void assertMembershipLineage(String principal, String workspace,
            String membershipRef, long revisionCount) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement query = connection.prepareStatement("""
                     SELECT COUNT(*) AS revisions,COUNT(DISTINCT membership_ref) AS lineages,
                            MAX(membership_revision) AS current_revision
                     FROM auth_workspace_membership_revision
                     WHERE tenant_id=? AND principal_id=? AND workspace_id=?
                     """)) {
            query.setString(1, TENANT);
            query.setString(2, principal);
            query.setString(3, workspace);
            try (ResultSet rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong("revisions")).isEqualTo(revisionCount);
                assertThat(rows.getLong("lineages")).isEqualTo(1);
                assertThat(rows.getBigDecimal("current_revision")).isEqualByComparingTo(
                        java.math.BigDecimal.valueOf(revisionCount));
            }
        }
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement query = connection.prepareStatement("""
                     SELECT scope_id FROM auth_workspace_membership_scope
                     WHERE tenant_id=? AND principal_id=? AND workspace_id=? AND membership_revision=?::numeric
                     ORDER BY scope_id
                     """)) {
            query.setString(1, TENANT);
            query.setString(2, principal);
            query.setString(3, workspace);
            query.setBigDecimal(4, java.math.BigDecimal.valueOf(revisionCount));
            try (ResultSet rows = query.executeQuery()) {
                Set<String> scopes = new LinkedHashSet<>();
                while (rows.next()) scopes.add(rows.getString("scope_id"));
                assertThat(scopes).containsExactlyInAnyOrderElementsOf(SHARED_WORKSPACE_SCOPES);
            }
        }
        assertThat(membershipRef).isNotBlank();
    }

    private static void assertAllowedFeed(HttpResponse<String> response,
            String tenant, String principal, String run) throws Exception {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.path("records").size()).isEqualTo(3);
        assertThat(body.path("deliveryReceipt").asString()).isNotBlank();
        assertThat(body.path("checkpointVersion").asLong()).isZero();
        assertThat(response.body()).doesNotContain(tenant, principal, "shared-it-session-" + run,
                "media:media.stream.opened:shared-it-session-" + run + ":1",
                "shared-it-terminal-job-" + run, "dev-workspace.");
    }

    private static void assertUndisclosedDenial(HttpResponse<String> response, int status,
            String tenant, String principal, String run) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.body()).doesNotContain(tenant, principal, "shared-it-session-" + run,
                "media:media.stream.opened:shared-it-session-" + run + ":1",
                "shared-it-terminal-job-" + run, "dev-workspace.");
    }

    private static void assertUndisclosedStreamDenial(HttpResponse<String> response,
            String sessionId, String connectionToken, String tenant, String principal, String workspace) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(403);
        assertThat(response.body()).doesNotContain(tenant, principal, workspace, sessionId, connectionToken);
    }

    private static void assertUndisclosedGatewayDenial(HttpResponse<String> response,
            String tenant, String principal, String workspace) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(401);
        assertThat(response.body()).doesNotContain(tenant, principal, workspace);
    }

    private static HttpResponse<String> mediaRequest(int port, String tenant, String token,
            String method, String path, String body) throws Exception {
        return mediaRequest(port, tenant, token, method, path, body, Map.of());
    }

    private static HttpResponse<String> mediaRequest(int port, String tenant, String token,
            String method, String path, String body, Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenant);
        if (body != null) builder.header("Content-Type", "application/json");
        headers.forEach(builder::header);
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> mediaBytesRequest(int port, String tenant, String token,
            String method, String path, byte[] body) throws Exception {
        return mediaBytesRequest(port, tenant, token, method, path, body, Map.of());
    }

    private static HttpResponse<String> mediaBytesRequest(int port, String tenant, String token,
            String method, String path, byte[] body, Map<String, String> headers) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenant)
                .header("Content-Type", "application/octet-stream")
                .headers(headers.entrySet().stream().flatMap(entry -> java.util.stream.Stream.of(
                        entry.getKey(), entry.getValue())).toArray(String[]::new))
                .method(method, HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void assertAuthenticatedProjectAndProcessingRoutes(
            int port, String tenant, String principal, String workspace, String token, String run,
            String runtimeSchema) throws Exception {
        String projectRequestId = "shared-it-project-" + run;
        HttpResponse<String> projectResponse = mediaRequest(port, tenant, token, "POST", "/dev/v1/projects",
                JSON.writeValueAsString(Map.of(
                        "selectedAuthorizedWorkspaceId", workspace,
                        "title", "Shared membership integration project",
                        "requestId", projectRequestId)));
        assertThat(projectResponse.statusCode()).as(projectResponse.body()).isEqualTo(201);
        JsonNode createdProject = JSON.readTree(projectResponse.body());
        assertThat(createdProject.path("scope").asString()).isEqualTo("DEV_ONLY");
        assertThat(createdProject.path("createdNow").asBoolean()).isTrue();
        assertThat(createdProject.path("project").path("workspaceId").asString()).isEqualTo(workspace);
        assertThat(createdProject.path("project").path("ownerPrincipalId").asString()).isEqualTo(principal);
        assertThat(createdProject.path("project").path("title").asString())
                .isEqualTo("Shared membership integration project");

        byte[] sourceBytes = wavFixture();
        String digest = sha256(sourceBytes);
        String uploadRequest = JSON.writeValueAsString(Map.of(
                "tenantId", tenant,
                "principalId", principal,
                "fileName", "shared-lifecycle-source.wav",
                "contentType", "audio/wav",
                "expectedSizeBytes", sourceBytes.length,
                "expectedSha256", digest,
                "classification", "CONFIDENTIAL",
                "retention", "P30D",
                "metadata", Map.of()));
        HttpResponse<String> uploadResponse = mediaRequest(port, tenant, token, "POST",
                "/api/v1/artifacts/uploads", uploadRequest,
                Map.of("Idempotency-Key", "shared-it-upload-" + run));
        assertThat(uploadResponse.statusCode()).as(uploadResponse.body()).isEqualTo(201);
        JsonNode upload = JSON.readTree(uploadResponse.body());
        assertThat(upload.path("tenantId").asString()).isEqualTo(tenant);
        assertThat(upload.path("principalId").asString()).isEqualTo(principal);
        String uploadId = upload.path("uploadId").asString();
        assertThat(uploadId).isNotBlank();

        HttpResponse<String> chunk = mediaBytesRequest(port, tenant, token, "PUT",
                "/api/v1/artifacts/uploads/" + uploadId + "/chunks/0", sourceBytes);
        assertThat(chunk.statusCode()).as(chunk.body()).isEqualTo(200);
        assertThat(JSON.readTree(chunk.body()).path("bytesReceived").asLong()).isEqualTo(sourceBytes.length);
        HttpResponse<String> completedArtifactResponse = mediaRequest(port, tenant, token, "POST",
                "/api/v1/artifacts/uploads/" + uploadId + "/complete", "");
        assertThat(completedArtifactResponse.statusCode()).as(completedArtifactResponse.body()).isEqualTo(201);
        JsonNode artifact = JSON.readTree(completedArtifactResponse.body());
        String artifactId = artifact.path("artifactId").asString();
        assertThat(artifactId).isNotBlank();
        assertThat(artifact.path("sha256").asString()).isEqualTo(digest);

        String jobRequestId = "shared-it-processing-job-" + run;
        String jobRequest = JSON.writeValueAsString(Map.of(
                "requestId", jobRequestId,
                "tenantId", tenant,
                "principalId", principal,
                "correlationId", "shared-it-processing-correlation-" + run,
                "artifactId", artifactId,
                "expectedArtifactVersion", "sha256:" + digest,
                "jobType", "VISION",
                "providerHint", "local-diagnostic",
                "parameters", Map.of()));
        HttpResponse<String> acceptedResponse = mediaRequest(port, tenant, token, "POST",
                "/api/v1/jobs", jobRequest);
        assertThat(acceptedResponse.statusCode()).as(acceptedResponse.body()).isEqualTo(202);
        JsonNode accepted = JSON.readTree(acceptedResponse.body());
        String jobId = accepted.path("jobId").asString();
        assertThat(jobId).isNotBlank();
        assertThat(accepted.path("providerId").asString()).isEqualTo("local-diagnostic");
        assertThat(accepted.path("status").asString()).isIn("ACCEPTED", "RUNNING", "COMPLETED");

        JsonNode completedJob = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            HttpResponse<String> readback = mediaRequest(port, tenant, token, "GET",
                    "/api/v1/jobs/" + jobId + "?requestId=" + jobRequestId, null);
            assertThat(readback.statusCode()).as(readback.body()).isEqualTo(200);
            JsonNode observed = JSON.readTree(readback.body());
            if ("COMPLETED".equals(observed.path("status").asString())) {
                completedJob = observed;
                break;
            }
            assertThat(observed.path("status").asString())
                    .as("local VISION diagnostic must complete; observed job: %s", observed)
                    .isIn("ACCEPTED", "RUNNING");
            Thread.sleep(100);
        }
        assertThat(completedJob).as("local diagnostic VISION job completes").isNotNull();
        assertThat(completedJob.path("requestId").asString()).isEqualTo(jobRequestId);
        assertThat(completedJob.path("providerId").asString()).isEqualTo("local-diagnostic");
        assertThat(completedJob.path("jobType").asString()).isEqualTo("VISION");
        assertThat(completedJob.path("result").path("diagnostic").asBoolean()).isTrue();
        assertThat(completedJob.path("result").path("jobType").asString()).isEqualTo("VISION");
        assertThat(completedJob.path("result").path("rawMediaRead").asBoolean()).isFalse();
        assertThat(completedJob.path("result").path("sha256").asString()).isEqualTo(digest);

        HttpResponse<String> lifecycleFeed = mediaRequest(port, tenant, token,
                "GET", "/api/v1/lifecycle-events", null);
        assertThat(lifecycleFeed.statusCode()).as(lifecycleFeed.body()).isEqualTo(200);
        JsonNode feed = JSON.readTree(lifecycleFeed.body());
        assertThat(feed.path("checkpointVersion").asLong()).isEqualTo(1);
        Set<String> eventTypes = new LinkedHashSet<>();
        feed.path("records").forEach(record -> eventTypes.add(record.path("event").path("eventType").asString()));
        // This generic local diagnostic has no source-mapped output manifest, so its durable job readback is
        // completed without publishing a misleading terminal lifecycle event.
        assertThat(eventTypes).containsExactlyInAnyOrder(
                "media.upload.started", "media.artifact.completed", "media.job.accepted");
        assertThat(lifecycleFeed.body()).doesNotContain(tenant, principal, workspace, uploadId, artifactId, jobId);
        String processingReceipt = feed.path("deliveryReceipt").asString();
        assertThat(processingReceipt).isNotBlank();

        HttpResponse<String> processingAck = mediaRequest(port, tenant, token, "PUT",
                "/api/v1/lifecycle-events/checkpoint",
                JSON.writeValueAsString(Map.of("expectedVersion", 1, "deliveryReceipt", processingReceipt)));
        assertThat(processingAck.statusCode()).as(processingAck.body()).isEqualTo(200);
        JsonNode processingCheckpoint = JSON.readTree(processingAck.body());
        assertThat(processingCheckpoint.path("version").asLong()).isEqualTo(2);
        assertThat(processingCheckpoint.path("nativePosition").asLong()).isEqualTo(6);
        HttpResponse<String> checkpointReadback = mediaRequest(port, tenant, token,
                "GET", "/api/v1/lifecycle-events/checkpoint", null);
        assertThat(checkpointReadback.statusCode()).as(checkpointReadback.body()).isEqualTo(200);
        assertThat(JSON.readTree(checkpointReadback.body()).path("version").asLong()).isEqualTo(2);
        assertCheckpointUnchanged(principal, workspace, 2, 6, runtimeSchema);
    }

    private static byte[] wavFixture() {
        return ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(38)
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16)
                .putShort((short) 1).putShort((short) 1).putInt(8_000).putInt(16_000)
                .putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(2).putShort((short) 0)
                .array();
    }

    private static void assertOidcWorkspaceClaims(JsonNode claims, String issuer, String tenant, String audience) {
        assertThat(claims.path("iss").asString()).isEqualTo(issuer);
        assertThat(claims.path("tenantId").asString()).isEqualTo(tenant);
        assertThat(claims.path("purpose").asString()).isEqualTo(SHARED_PURPOSE);
        assertThat(claims.path("typ").asString()).isEqualTo("Bearer");
        assertThat(claims.path("nbf").asLong()).isPositive();
        assertThat(claims.path("jti").asString()).isNotBlank();
        assertThat(claims.path("media_tenant").size()).isEqualTo(1);
        assertThat(claims.path("media_tenant").get(0).asString()).isEqualTo(tenant);
        assertThat(claimsAudience(claims)).contains(audience);
    }

    private static Set<String> claimsAudience(JsonNode claims) {
        JsonNode value = claims.path("aud");
        if (value.isArray()) {
            Set<String> result = new LinkedHashSet<>();
            value.forEach(item -> result.add(item.asString()));
            return result;
        }
        return value.isString() ? Set.of(value.asString()) : Set.of();
    }

    private static Set<String> strings(JsonNode array) {
        Set<String> result = new LinkedHashSet<>();
        array.forEach(item -> result.add(item.asString()));
        return result;
    }

    private static String keycloakToken(String baseUrl, String client, String username, String password)
            throws Exception {
        String form = "grant_type=password&client_id=" + form(client)
                + "&username=" + form(username) + "&password=" + form(password);
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/realms/" + REALM
                        + "/protocol/openid-connect/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8)).build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        String token = JSON.readTree(response.body()).path("access_token").asString();
        assertThat(token).isNotBlank();
        return token;
    }

    private static String form(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static JsonNode jwtClaims(String token) throws Exception {
        String[] parts = token.split("\\.");
        assertThat(parts).hasSize(3);
        return JSON.readTree(Base64.getUrlDecoder().decode(parts[1]));
    }

    private static String jwtKeyId(String token) throws Exception {
        String[] parts = token.split("\\.");
        return JSON.readTree(Base64.getUrlDecoder().decode(parts[0])).path("kid").asString();
    }

    private static JsonNode getJson(String url) throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static void createBucket(String bucket) {
        try (var client = s3Client()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
    }

    private static void deleteBucket(String bucket) {
        try (var client = s3Client()) {
            client.listObjectsV2(builder -> builder.bucket(bucket)).contents().forEach(object ->
                    client.deleteObject(builder -> builder.bucket(bucket).key(object.key())));
            client.deleteBucket(builder -> builder.bucket(bucket));
        } catch (Exception ignored) { }
    }

    private static S3Client s3Client() {
        return S3Client.builder().endpointOverride(LOCALSTACK.getEndpointOverride(S3))
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build();
    }

    private static void dropTimelineSchema(String schema) {
        if (!schema.matches("media_dev_[a-z0-9_]{1,48}")) return;
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        } catch (Exception ignored) { }
    }

    private static void createMediaRuntimeSchema(String schema) throws Exception {
        if (!schema.matches("media_runtime_shared_[a-z0-9]{12}")) {
            throw new IllegalArgumentException("Invalid isolated Media runtime schema");
        }
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA \"" + schema + "\"");
        }
    }

    private static void dropMediaRuntimeSchema(String schema) {
        if (!schema.matches("media_runtime_shared_[a-z0-9]{12}")) return;
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        } catch (Exception ignored) { }
    }

    private static String mediaJdbcUrl(String runtimeSchema) {
        if (!runtimeSchema.matches("media_runtime_shared_[a-z0-9]{12}")) {
            throw new IllegalArgumentException("Invalid isolated Media runtime schema");
        }
        String url = POSTGRES.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "currentSchema=" + runtimeSchema;
    }

    private static void stopProcess(Process process) throws InterruptedException {
        process.destroy();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            if (!process.waitFor(10, TimeUnit.SECONDS)) throw new AssertionError("child process did not stop");
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) { return socket.getLocalPort(); }
    }

    private static String sha256(byte[] bytes) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void deleteTree(Path root) {
        try (var paths = Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) { }
    }

    private static final class KeycloakProxy implements AutoCloseable {
        private final AtomicReference<String> backend = new AtomicReference<>();
        private final AtomicInteger jwksFetches = new AtomicInteger();
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        private final HttpServer server;

        private KeycloakProxy() {
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.createContext("/", this::forward);
            } catch (IOException failure) {
                throw new IllegalStateException("Could not bind local Keycloak proxy", failure);
            }
        }

        private void start() { server.start(); }
        private String baseUrl() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        private int jwksFetchCount() { return jwksFetches.get(); }

        private void routeTo(GenericContainer<?> keycloak) {
            backend.set("http://127.0.0.1:" + keycloak.getMappedPort(8080));
        }

        private void clearBackend() { backend.set(null); }

        private void forward(HttpExchange exchange) throws IOException {
            String targetBase = backend.get();
            if (targetBase == null) {
                respond(exchange, 503, new byte[0], Map.of());
                return;
            }
            String path = exchange.getRequestURI().getRawPath();
            if (path.endsWith("/protocol/openid-connect/certs")) jwksFetches.incrementAndGet();
            URI target = URI.create(targetBase + exchange.getRequestURI());
            HttpRequest.Builder request = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(10));
            copyRequestHeaders(exchange.getRequestHeaders(), request);
            URI publicUri = URI.create(baseUrl());
            request.header("X-Forwarded-Host", publicUri.getAuthority());
            request.header("X-Forwarded-Proto", "http");
            request.header("X-Forwarded-Port", Integer.toString(publicUri.getPort()));
            request.header("X-Forwarded-For", "127.0.0.1");
            byte[] body = exchange.getRequestBody().readAllBytes();
            request.method(exchange.getRequestMethod(), body.length == 0
                    ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
            try {
                HttpResponse<byte[]> response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                respond(exchange, response.statusCode(), response.body(), response.headers().map());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                respond(exchange, 502, new byte[0], Map.of());
            } catch (RuntimeException unavailable) {
                respond(exchange, 502, new byte[0], Map.of());
            }
        }

        @Override public void close() { server.stop(0); }
    }

    private static void copyRequestHeaders(Headers source, HttpRequest.Builder target) {
        Set<String> hopByHop = Set.of("connection", "content-length", "expect", "host", "keep-alive",
                "proxy-authenticate", "proxy-authorization", "proxy-connection", "te", "trailer",
                "transfer-encoding", "upgrade");
        source.forEach((name, values) -> {
            if (!hopByHop.contains(name.toLowerCase(java.util.Locale.ROOT))) {
                values.forEach(value -> target.header(name, value));
            }
        });
    }

    private static void respond(HttpExchange exchange, int status, byte[] body,
            Map<String, ? extends List<String>> sourceHeaders) throws IOException {
        sourceHeaders.forEach((name, values) -> {
            if (!Set.of("connection", "content-length", "keep-alive", "transfer-encoding", "upgrade")
                    .contains(name.toLowerCase(java.util.Locale.ROOT))) {
                values.forEach(value -> exchange.getResponseHeaders().add(name, value));
            }
        });
        if (exchange.getResponseHeaders().getFirst("Content-Type") == null) {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
        }
        if (status == 204 || status == 304) {
            exchange.sendResponseHeaders(status, -1);
        } else {
            exchange.sendResponseHeaders(status, body.length);
            if (body.length > 0) exchange.getResponseBody().write(body);
        }
        exchange.close();
    }
}
