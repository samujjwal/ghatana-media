package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.IdentityContinuationGateway;
import com.ghatana.governance.PolicyAuditSink;
import com.ghatana.governance.PolicyDecisionRecord;
import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;
import com.ghatana.media.launcher.oidc.OidcConfig;
import com.ghatana.media.launcher.oidc.OidcJwksCache;
import com.ghatana.media.launcher.oidc.OidcTestSupport;
import com.ghatana.media.launcher.oidc.OidcTestSupport.FakeIdp;
import com.ghatana.media.launcher.oidc.OidcTestSupport.TestClock;
import com.ghatana.media.production.timeline.InMemoryProjectTimelineStore;
import com.ghatana.media.production.timeline.ProjectTimelineEngine;
import com.ghatana.media.runtime.ManagedProjectTimelineStore;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Created;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Project;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectListQuery;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectListResult;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TimelineSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.internal.MediaPolicyAuditSinkHealth;
import com.ghatana.media.runtime.internal.MediaWorkspaceSelectionStore;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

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
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

class MediaCanonicalProjectListHttpTest {
    private static final String TENANT = "tenant-a";
    private static final String SUBJECT = "5b6c1c1e-0000-4000-8000-000000000001";
    private static final String WORKSPACE = "workspace-selected";
    private static final String MEMBERSHIP_REVISION = "revision-7";
    private static final String POLICY_VERSION = "media-project-list-test-v1";
    private static final RSAKey OIDC_KEY = OidcTestSupport.rsa("media-project-list-test");
    private static final ObjectMapper JSON = JsonMapper.builder()
            .addModules(tools.jackson.databind.cfg.MapperBuilder.findModules()).build();

    @Test
    void confirmsSelectionAndReturnsOnlyCurrentPolicyAllowedRows(@TempDir Path directory) throws Exception {
        TestClock clock = currentClock();
        String principalId = principalId();
        ManagedStore store = new ManagedStore();
        Actor actor = new Actor(TENANT, principalId);
        ProjectTimelineEngine engine = new ProjectTimelineEngine(store);
        Project allowed = engine.createProject(actor, WORKSPACE, "Visible project", "create-visible").project();
        Project denied = engine.createProject(actor, WORKSPACE, "Hidden project", "create-hidden").project();
        RecordingAuditSink auditSink = new RecordingAuditSink();
        MediaSharedPolicyRuntime policyRuntime = policyRuntime(directory, List.of(
                policyRule("allow-visible", "ALLOW", attributes(principalId, allowed, clock)),
                policyRule("deny-hidden", "DENY", attributes(principalId, denied, clock))), auditSink);
        MediaRuntime runtime = mediaRuntime(directory);
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(store);
        AllowedGateway gateway = new AllowedGateway(clock);
        HttpServer server = server(runtime, projectRuntime, policyRuntime, gateway, clock);
        try {
            String base = base(server);
            HttpResponse<String> selected = send(base, "PUT", "/api/v1/workspace-context",
                    JSON.writeValueAsString(Map.of("workspaceId", WORKSPACE)), TENANT, clock);
            assertThat(selected.statusCode()).as(selected.body()).isEqualTo(204);
            assertThat(selected.body()).isEmpty();
            assertThat(selected.headers().firstValue("Cache-Control")).contains("private, no-store");
            assertThat(store.selectedWorkspace(actor)).contains(WORKSPACE);
            assertThat(gateway.createCalls).isEqualTo(1);
            assertThat(gateway.completeCalls).isEqualTo(1);
            assertThat(gateway.readCalls).isEqualTo(1);
            assertThat(gateway.lastCreate.returnTargetRef()).isEqualTo(MediaSharedWorkspaceMembership.RETURN_TARGET);
            assertThat(gateway.lastCreate.requestedScopes())
                    .containsExactly(MediaSharedWorkspaceMembership.LIST_PROJECTS_SCOPE);

            HttpResponse<String> listed = send(base, "GET", "/api/v1/projects?workspaceId=" + WORKSPACE,
                    null, TENANT, clock);
            assertThat(listed.statusCode()).as(listed.body()).isEqualTo(200);
            assertThat(listed.headers().firstValue("Cache-Control")).contains("private, no-store");
            Map<String, Object> page = read(listed.body());
            assertThat(page).containsEntry("outcome", "OBSERVED");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> records = (List<Map<String, Object>>) page.get("records");
            assertThat(records).hasSize(1);
            assertThat(records.getFirst()).containsEntry("projectId", allowed.projectId());
            assertThat(listed.body()).doesNotContain(denied.projectId());
            assertThat(gateway.resolveCalls).isEqualTo(2);
            assertThat(auditSink.decisions).hasSize(2);
            assertThat(auditSink.decisions).allSatisfy(decision -> {
                assertThat(decision.context().actionClass()).isEqualTo("READ");
                assertThat(decision.context().targetType()).isEqualTo("MEDIA_PROJECT");
                assertThat(decision.context().attributes().get("operation"))
                        .isEqualTo("media.operation-slice.inspect-project");
                assertThat(decision.context().attributes().get("workspaceId")).isEqualTo(WORKSPACE);
                assertThat(decision.context().attributes().get("membershipRevision")).isEqualTo(MEMBERSHIP_REVISION);
                assertThat(decision.context().attributes().get("headRevisionId")).isIn(
                        allowed.headRevisionId(), denied.headRevisionId());
                assertThat(decision.policyVersion()).isEqualTo(POLICY_VERSION);
            });

            HttpResponse<String> nextRequest = send(base, "GET", "/api/v1/projects?workspaceId=" + WORKSPACE,
                    null, TENANT, clock);
            assertThat(nextRequest.statusCode()).isEqualTo(200);
            assertThat(gateway.resolveCalls).isEqualTo(4);
        } finally {
            server.stop(0);
            projectRuntime.close();
            runtime.close();
            policyRuntime.close();
        }
    }

    @Test
    void verifiedStudioHostComposesWorkspaceProjectUploadAndArtifactReadback(@TempDir Path directory) throws Exception {
        TestClock clock = currentClock();
        ManagedStore store = new ManagedStore();
        MediaRuntime runtime = mediaRuntime(directory);
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(store);
        AllowedGateway gateway = new AllowedGateway(clock);
        HttpServer server = devOidcServer(runtime, projectRuntime, gateway, clock);
        try {
            String base = base(server);
            Set<String> permissions = Set.of(
                    "media:project:dev:read", "media:project:dev:create",
                    "media:artifact:create", "media:artifact:write", "media:artifact:read");

            HttpResponse<String> contextResponse = sendWithPermissions(base, "GET", "/dev/v1/context", null,
                    TENANT, clock, permissions);
            assertThat(contextResponse.statusCode()).as(contextResponse.body()).isEqualTo(200);
            Map<String, Object> devContext = read(contextResponse.body());
            String workspaceId = (String) devContext.get("selectedAuthorizedWorkspaceId");
            String principalId = principalId();
            assertThat(devContext).containsEntry("tenantId", TENANT).containsEntry("principalId", principalId)
                    .containsEntry("scope", "DEV_ONLY");

            HttpResponse<String> confirmed = sendWithPermissions(base, "PUT", "/api/v1/workspace-context",
                    JSON.writeValueAsString(Map.of("workspaceId", workspaceId)), TENANT, clock, permissions);
            assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(204);
            assertThat(store.selectedWorkspace(new Actor(TENANT, principalId))).contains(workspaceId);
            assertThat(gateway.lastCreate.requestedScopes())
                    .containsExactly(MediaSharedWorkspaceMembership.LIST_PROJECTS_SCOPE);
            assertThat(gateway.lastCreate.returnTargetRef()).isEqualTo(MediaSharedWorkspaceMembership.RETURN_TARGET);

            HttpResponse<String> created = sendWithPermissions(base, "POST", "/dev/v1/projects",
                    JSON.writeValueAsString(Map.of("selectedAuthorizedWorkspaceId", workspaceId,
                            "title", "Studio project", "requestId", "studio-first-project")),
                    TENANT, clock, permissions);
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            Map<String, Object> projectEnvelope = read(created.body());
            assertThat(projectEnvelope).containsEntry("scope", "DEV_ONLY");
            @SuppressWarnings("unchecked")
            Map<String, Object> project = (Map<String, Object>) projectEnvelope.get("project");
            String projectId = (String) project.get("projectId");
            assertThat(project).containsEntry("workspaceId", workspaceId).containsEntry("title", "Studio project");

            byte[] bytes = "studio-source-bytes".getBytes(StandardCharsets.UTF_8);
            String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            Map<String, Object> uploadRequest = Map.of(
                    "tenantId", TENANT,
                    "principalId", principalId,
                    "fileName", "source.wav",
                    "contentType", "audio/wav",
                    "expectedSizeBytes", bytes.length,
                    "expectedSha256", sha256,
                    "classification", "INTERNAL",
                    "retention", "PT24H",
                    "metadata", Map.of());
            HttpResponse<String> begun = sendWithPermissions(base, "POST", "/api/v1/artifacts/uploads",
                    JSON.writeValueAsString(uploadRequest), TENANT, clock, permissions,
                    Map.of("Idempotency-Key", "studio-first-upload"));
            assertThat(begun.statusCode()).as(begun.body()).isEqualTo(201);
            String uploadId = (String) read(begun.body()).get("uploadId");

            HttpResponse<String> appended = sendBytesWithPermissions(base, "PUT",
                    "/api/v1/artifacts/uploads/" + uploadId + "/chunks/0", bytes, TENANT, clock, permissions);
            assertThat(appended.statusCode()).as(appended.body()).isEqualTo(200);
            HttpResponse<String> completed = sendWithPermissions(base, "POST",
                    "/api/v1/artifacts/uploads/" + uploadId + "/complete", null, TENANT, clock, permissions);
            assertThat(completed.statusCode()).as(completed.body()).isEqualTo(201);
            Map<String, Object> artifact = read(completed.body());
            String artifactId = (String) artifact.get("artifactId");
            assertThat(artifact).containsEntry("tenantId", TENANT).containsEntry("principalId", principalId)
                    .containsEntry("sha256", sha256);
            assertThat(((Number) artifact.get("sizeBytes")).longValue()).isEqualTo(bytes.length);

            HttpResponse<String> uploadRead = sendWithPermissions(base, "GET",
                    "/api/v1/artifacts/uploads/" + uploadId, null, TENANT, clock, permissions);
            assertThat(uploadRead.statusCode()).as(uploadRead.body()).isEqualTo(200);
            assertThat(read(uploadRead.body())).containsEntry("status", "COMPLETED");
            HttpResponse<String> artifactRead = sendWithPermissions(base, "GET",
                    "/api/v1/artifacts/" + artifactId, null, TENANT, clock, permissions);
            assertThat(artifactRead.statusCode()).as(artifactRead.body()).isEqualTo(200);
            Map<String, Object> artifactMetadata = read(artifactRead.body());
            assertThat(artifactMetadata).containsEntry("artifactId", artifactId).containsEntry("sha256", sha256);
            assertThat(((Number) artifactMetadata.get("sizeBytes")).longValue()).isEqualTo(bytes.length);
            assertThat(artifactRead.body()).doesNotContain(new String(bytes, StandardCharsets.UTF_8));
            assertThat(projectId).isNotBlank();
        } finally {
            server.stop(0);
            projectRuntime.close();
            runtime.close();
        }
    }

    @Test
    void rejectsTenantMismatchMalformedBodyAndSharedDenialWithoutReplacingPreference(@TempDir Path directory)
            throws Exception {
        TestClock clock = currentClock();
        ManagedStore store = new ManagedStore();
        Actor actor = new Actor(TENANT, principalId());
        store.replaceConfirmedSelection(actor, "workspace-prior");
        MediaRuntime runtime = mediaRuntime(directory);
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(store);
        AllowedGateway gateway = new AllowedGateway(clock);
        gateway.selectionDecision = AuthGatewayClient.MembershipDecision.DENIED;
        HttpServer server = server(runtime, projectRuntime, null, gateway, clock);
        try {
            String base = base(server);
            HttpResponse<String> mismatch = send(base, "PUT", "/api/v1/workspace-context",
                    "{\"workspaceId\":\"workspace-new\"}", "tenant-other", clock);
            assertThat(mismatch.statusCode()).isEqualTo(403);
            assertThat(mismatch.body()).contains("ACCESS_DENIED");
            assertThat(gateway.createCalls).isZero();
            assertThat(store.selectedWorkspace(actor)).contains("workspace-prior");

            HttpResponse<String> malformed = send(base, "PUT", "/api/v1/workspace-context",
                    "{\"workspaceId\":\"workspace-new\",\"returnTarget\":\"caller\"}", TENANT, clock);
            assertThat(malformed.statusCode()).isEqualTo(400);
            assertThat(malformed.body()).contains("INVALID_REQUEST");
            assertThat(gateway.createCalls).isZero();
            assertThat(store.selectedWorkspace(actor)).contains("workspace-prior");

            HttpResponse<String> denied = send(base, "PUT", "/api/v1/workspace-context",
                    "{\"workspaceId\":\"workspace-new\"}", TENANT, clock);
            assertThat(denied.statusCode()).isEqualTo(403);
            assertThat(denied.body()).contains("ACCESS_DENIED");
            assertThat(store.selectedWorkspace(actor)).contains("workspace-prior");
        } finally {
            server.stop(0);
            projectRuntime.close();
            runtime.close();
        }
    }

    @Test
    void workspaceContextRequiresApplicationJsonBeforePreferenceOrSharedEffects(@TempDir Path directory)
            throws Exception {
        TestClock clock = currentClock();
        ManagedStore store = new ManagedStore();
        Actor actor = new Actor(TENANT, principalId());
        store.replaceConfirmedSelection(actor, "workspace-prior");
        MediaRuntime runtime = mediaRuntime(directory);
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(store);
        AllowedGateway gateway = new AllowedGateway(clock);
        HttpServer server = server(runtime, projectRuntime, null, gateway, clock);
        String body = "{\"workspaceId\":\"workspace-new\"}";
        try {
            String base = base(server);
            List<List<String>> invalidContentTypes = List.of(
                    List.of(),
                    List.of("text/plain"),
                    List.of("application/json", "application/json"));
            for (List<String> contentTypes : invalidContentTypes) {
                HttpResponse<String> rejected = sendWithContentTypes(base, "PUT", "/api/v1/workspace-context",
                        body, TENANT, clock, contentTypes);
                assertThat(rejected.statusCode()).as(rejected.body()).isEqualTo(400);
                assertThat(rejected.body()).contains("INVALID_REQUEST");
            }
            assertThat(store.selectedWorkspace(actor)).contains("workspace-prior");
            assertThat(gateway.createCalls).isZero();
            assertThat(gateway.completeCalls).isZero();
            assertThat(gateway.readCalls).isZero();

            HttpResponse<String> confirmed = send(base, "PUT", "/api/v1/workspace-context",
                    body, TENANT, clock);
            assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(204);
            assertThat(store.selectedWorkspace(actor)).contains("workspace-new");
            assertThat(gateway.createCalls).isEqualTo(1);
            assertThat(gateway.completeCalls).isEqualTo(1);
            assertThat(gateway.readCalls).isEqualTo(1);
        } finally {
            server.stop(0);
            projectRuntime.close();
            runtime.close();
        }
    }

    @Test
    void noMatchDenyAbortsTheWholePageWithoutRowsOrContinuation(@TempDir Path directory) throws Exception {
        TestClock clock = currentClock();
        String principalId = principalId();
        ManagedStore store = new ManagedStore();
        Actor actor = new Actor(TENANT, principalId);
        ProjectTimelineEngine engine = new ProjectTimelineEngine(store);
        Project visible = engine.createProject(actor, WORKSPACE, "Visible project", "create-visible").project();
        engine.createProject(actor, WORKSPACE, "No matching policy", "create-no-match");
        store.replaceConfirmedSelection(actor, WORKSPACE);
        RecordingAuditSink auditSink = new RecordingAuditSink();
        MediaSharedPolicyRuntime policyRuntime = policyRuntime(directory, List.of(
                policyRule("allow-visible", "ALLOW", attributes(principalId, visible, clock))), auditSink);
        MediaRuntime runtime = mediaRuntime(directory);
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(store);
        AllowedGateway gateway = new AllowedGateway(clock);
        HttpServer server = server(runtime, projectRuntime, policyRuntime, gateway, clock);
        try {
            HttpResponse<String> response = send(base(server), "GET",
                    "/api/v1/projects?workspaceId=" + WORKSPACE, null, TENANT, clock);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(read(response.body())).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "operationRef", "media.operation-slice.list-projects",
                    "outcome", "UNKNOWN_OBSERVATION",
                    "reason", "QUERY_UNAVAILABLE"));
            assertThat(response.body()).doesNotContain(visible.projectId(), "records", "nextPageToken");
            assertThat(gateway.resolveCalls).isEqualTo(1);
            assertThat(auditSink.decisions).hasSize(2);
        } finally {
            server.stop(0);
            projectRuntime.close();
            runtime.close();
            policyRuntime.close();
        }
    }

    @Test
    void membershipRevisionChangeBeforePageReleaseReturnsNoRowsOrContinuation(@TempDir Path directory)
            throws Exception {
        TestClock clock = currentClock();
        String principalId = principalId();
        ManagedStore store = new ManagedStore();
        Actor actor = new Actor(TENANT, principalId);
        ProjectTimelineEngine engine = new ProjectTimelineEngine(store);
        Project project = engine.createProject(actor, WORKSPACE, "Visible project", "create-visible").project();
        store.replaceConfirmedSelection(actor, WORKSPACE);
        RecordingAuditSink auditSink = new RecordingAuditSink();
        MediaSharedPolicyRuntime policyRuntime = policyRuntime(directory, List.of(
                policyRule("allow-visible", "ALLOW", attributes(principalId, project, clock))), auditSink);
        MediaRuntime runtime = mediaRuntime(directory);
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(store);
        AllowedGateway gateway = new AllowedGateway(clock);
        gateway.membershipRevisionOnSecondResolve = "membership-revoked-during-page";
        HttpServer server = server(runtime, projectRuntime, policyRuntime, gateway, clock);
        try {
            HttpResponse<String> response = send(base(server), "GET",
                    "/api/v1/projects?workspaceId=" + WORKSPACE, null, TENANT, clock);
            assertThat(response.statusCode()).isEqualTo(403);
            assertThat(response.body()).contains("ACCESS_DENIED");
            assertThat(response.body()).doesNotContain(project.projectId(), "records", "nextPageToken");
            assertThat(gateway.resolveCalls).isEqualTo(2);
            assertThat(auditSink.decisions).hasSize(1);
        } finally {
            server.stop(0);
            projectRuntime.close();
            runtime.close();
            policyRuntime.close();
        }
    }

    @Test
    void listAssertsPreferenceAndReturnsEmptyUnknownForUnavailableMembershipOrPolicy(@TempDir Path directory)
            throws Exception {
        TestClock clock = currentClock();
        ManagedStore store = new ManagedStore();
        Actor actor = new Actor(TENANT, principalId());
        store.replaceConfirmedSelection(actor, WORKSPACE);
        MediaRuntime runtime = mediaRuntime(directory);
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(store);
        AllowedGateway gateway = new AllowedGateway(clock);
        gateway.directDecision = AuthGatewayClient.MembershipDecision.UNKNOWN;
        HttpServer server = server(runtime, projectRuntime, null, gateway, clock);
        try {
            String base = base(server);
            HttpResponse<String> mismatch = send(base,
                    "GET", "/api/v1/projects?workspaceId=workspace-other", null, TENANT, clock);
            assertThat(mismatch.statusCode()).isEqualTo(403);
            assertThat(mismatch.body()).contains("ACCESS_DENIED");
            assertThat(gateway.resolveCalls).isZero();

            HttpResponse<String> unknownMembership = send(base,
                    "GET", "/api/v1/projects?workspaceId=" + WORKSPACE, null, TENANT, clock);
            assertThat(unknownMembership.statusCode()).isEqualTo(200);
            assertThat(read(unknownMembership.body())).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "operationRef", "media.operation-slice.list-projects",
                    "outcome", "UNKNOWN_OBSERVATION",
                    "reason", "AUTHORITY_UNAVAILABLE"));
            assertThat(unknownMembership.body()).doesNotContain("records", "nextPageToken");
            assertThat(gateway.resolveCalls).isEqualTo(1);

            gateway.directDecision = AuthGatewayClient.MembershipDecision.ALLOWED;
            HttpResponse<String> missingPolicy = send(base,
                    "GET", "/api/v1/projects?workspaceId=" + WORKSPACE, null, TENANT, clock);
            assertThat(missingPolicy.statusCode()).isEqualTo(200);
            assertThat(read(missingPolicy.body())).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "operationRef", "media.operation-slice.list-projects",
                    "outcome", "UNKNOWN_OBSERVATION",
                    "reason", "AUTHORITY_UNAVAILABLE"));
            assertThat(missingPolicy.body()).doesNotContain("records", "nextPageToken");
            assertThat(gateway.resolveCalls).isEqualTo(2);
        } finally {
            server.stop(0);
            projectRuntime.close();
            runtime.close();
        }
    }

    private static MediaSharedPolicyRuntime policyRuntime(
            Path directory, List<Map<String, Object>> rules, RecordingAuditSink sink) throws Exception {
        Path file = directory.resolve("project-list-policy.json");
        Files.writeString(file, JSON.writeValueAsString(Map.of(
                "schemaVersion", "media.policy-snapshot.v1",
                "source", "test-owner-snapshot",
                "version", POLICY_VERSION,
                "rules", rules)), StandardCharsets.UTF_8);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        return MediaSharedPolicyRuntime.compose(Map.of(
                MediaSharedPolicyRuntime.SNAPSHOT_PATH_ENV, file.toAbsolutePath().toString(),
                MediaSharedPolicyRuntime.SNAPSHOT_SHA256_ENV, digest), List.of(sink)).orElseThrow();
    }

    private static TestClock currentClock() {
        TestClock clock = new TestClock();
        Instant now = Instant.now();
        if (now.isAfter(clock.instant())) clock.advance(Duration.between(clock.instant(), now));
        return clock;
    }

    private static Map<String, Object> policyRule(String id, String decision, Map<String, String> attributes) {
        return Map.of(
                "id", id,
                "name", id,
                "priority", 1,
                "applicableActionClasses", List.of("READ"),
                "applicableCriticalities", List.of("HIGH"),
                "tenantScopes", List.of(TENANT),
                "decision", decision,
                "conditions", attributes,
                "enabled", true);
    }

    private static Map<String, String> attributes(String principalId, Project project, Clock clock) {
        return Map.of(
                "actorPrincipalId", principalId,
                "identityEpoch", Long.toString(clock.instant().getEpochSecond()),
                "workspaceId", WORKSPACE,
                "membershipRevision", MEMBERSHIP_REVISION,
                "operation", "media.operation-slice.inspect-project",
                "policyTargetType", "MEDIA_PROJECT",
                "policyTargetId", project.projectId(),
                "headRevisionId", project.headRevisionId());
    }

    private static HttpServer server(
            MediaRuntime runtime,
            MediaDevProjectTimelineRuntime projectRuntime,
            MediaSharedPolicyRuntime policyRuntime,
            AllowedGateway gateway,
            TestClock clock) throws Exception {
        MediaSharedWorkspaceMembership membership = new MediaSharedWorkspaceMembership(gateway, clock);
        MediaSharedProjectListPolicy projectPolicy = new MediaSharedProjectListPolicy(policyRuntime, clock);
        MediaHttpHandler handler = new MediaHttpHandler(runtime, null, null, projectRuntime)
                .withCanonicalProjectListAuthorities(membership, projectPolicy, clock);
        OidcAccessTokenVerifier verifier = verifier(clock);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", new MediaSecurityFilter(handler, "production",
                Map.of(OidcConfig.REQUIRED, "true",
                        OidcConfig.ISSUER, OidcTestSupport.ISSUER,
                        OidcConfig.AUDIENCE, OidcTestSupport.AUDIENCE,
                        "MEDIA_API_KEY", "test-only"), clock, verifier));
        server.start();
        return server;
    }

    private static HttpServer devOidcServer(
            MediaRuntime runtime, MediaDevProjectTimelineRuntime projectRuntime,
            AllowedGateway gateway, TestClock clock) throws Exception {
        MediaSharedWorkspaceMembership membership = new MediaSharedWorkspaceMembership(gateway, clock);
        MediaSharedProjectListPolicy projectPolicy = new MediaSharedProjectListPolicy(null, clock);
        MediaHttpHandler handler = new MediaHttpHandler(runtime, null, null, projectRuntime)
                .withCanonicalProjectListAuthorities(membership, projectPolicy, clock);
        OidcAccessTokenVerifier verifier = verifier(clock);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", new MediaSecurityFilter(handler, "dev",
                Map.of("MEDIA_API_KEY", "test-only", "MEDIA_DEV_IDENTITY_ENABLED", "true",
                        "MEDIA_DEV_JWT_HMAC_SECRET", "test-only-dev-jwt-secret-at-least-32-bytes"), clock, verifier));
        server.start();
        return server;
    }

    private static OidcAccessTokenVerifier verifier(TestClock clock) {
        FakeIdp idp = new FakeIdp(OidcTestSupport.jwks(OIDC_KEY.toPublicJWK()));
        OidcConfig config = OidcConfig.of(OidcTestSupport.ISSUER, OidcTestSupport.AUDIENCE, null);
        return new OidcAccessTokenVerifier(config, new OidcJwksCache(config, idp, clock), clock);
    }

    private static HttpResponse<String> send(
            String base, String method, String path, String body, String tenant, TestClock clock) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path))
                .header("Authorization", "Bearer " + token(clock))
                .header("X-Tenant-Id", tenant);
        if (body != null) request.header("Content-Type", "application/json");
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static HttpResponse<String> sendWithContentTypes(
            String base, String method, String path, String body, String tenant, TestClock clock,
            List<String> contentTypes) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path))
                .header("Authorization", "Bearer " + token(clock))
                .header("X-Tenant-Id", tenant);
        contentTypes.forEach(value -> request.header("Content-Type", value));
        request.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static HttpResponse<String> sendWithPermissions(
            String base, String method, String path, String body, String tenant, TestClock clock,
            Set<String> permissions) throws Exception {
        return sendWithPermissions(base, method, path, body, tenant, clock, permissions, Map.of());
    }

    private static HttpResponse<String> sendWithPermissions(
            String base, String method, String path, String body, String tenant, TestClock clock,
            Set<String> permissions, Map<String, String> extraHeaders) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path))
                .header("Authorization", "Bearer " + tokenWithPermissions(clock, permissions))
                .header("X-Tenant-Id", tenant);
        extraHeaders.forEach(request::header);
        if (body != null) request.header("Content-Type", "application/json");
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static HttpResponse<String> sendBytesWithPermissions(
            String base, String method, String path, byte[] body, String tenant, TestClock clock,
            Set<String> permissions) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + path))
                .header("Authorization", "Bearer " + tokenWithPermissions(clock, permissions))
                .header("X-Tenant-Id", tenant)
                .header("Content-Type", "application/octet-stream")
                .method(method, HttpRequest.BodyPublishers.ofByteArray(body)).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String token(TestClock clock) throws Exception {
        JWTClaimsSet claims = OidcTestSupport.claims(clock.instant()).subject(SUBJECT).claim("tenant_id", TENANT).build();
        return OidcTestSupport.signRs256(OIDC_KEY, claims);
    }

    private static String tokenWithPermissions(TestClock clock, Set<String> permissions) throws Exception {
        JWTClaimsSet claims = OidcTestSupport.claims(clock.instant()).subject(SUBJECT).claim("tenant_id", TENANT)
                .claim("realm_access", Map.of("roles", List.copyOf(permissions))).build();
        return OidcTestSupport.signRs256(OIDC_KEY, claims);
    }

    private static String principalId() {
        return com.ghatana.media.runtime.MediaVerifiedIdentityContracts
                .oidcPrincipalId(OidcTestSupport.ISSUER, SUBJECT);
    }

    private static String base(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static Map<String, Object> read(String value) throws Exception {
        return JSON.readValue(value, new tools.jackson.core.type.TypeReference<>() { });
    }

    private static MediaRuntime mediaRuntime(Path root) {
        return new MediaRuntime(new MediaRuntimeConfig(true, "dev", 8093, 1_048_576, 131_072, 1_048_576,
                Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(false), new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new NoEffectProvider()), List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
    }

    private static final class ManagedStore implements ManagedProjectTimelineStore, MediaWorkspaceSelectionStore {
        private final InMemoryProjectTimelineStore delegate = new InMemoryProjectTimelineStore();
        private final Map<Actor, String> selections = new ConcurrentHashMap<>();
        @Override public Created create(Actor actor, String workspaceId, String title, String requestId,
                String projectId, String initialRevisionId) {
            return delegate.create(actor, workspaceId, title, requestId, projectId, initialRevisionId);
        }
        @Override public Project project(Actor actor, String projectId) { return delegate.project(actor, projectId); }
        @Override public Revision revision(Actor actor, String projectId, String revisionId) {
            return delegate.revision(actor, projectId, revisionId);
        }
        @Override public Revision commit(Actor actor, String projectId, String expectedHeadRevisionId,
                String newRevisionId, List<TimelineSnapshot> timelines) {
            return delegate.commit(actor, projectId, expectedHeadRevisionId, newRevisionId, timelines);
        }
        @Override public ProjectListResult listProjects(ProjectListQuery query) { return delegate.listProjects(query); }
        @Override public Revision replayCommand(Actor actor, String projectId, String operationRef,
                String requestId, String fingerprint) {
            return delegate.replayCommand(actor, projectId, operationRef, requestId, fingerprint);
        }
        @Override public Revision commitCommand(Actor actor, String projectId, String expectedHeadRevisionId,
                String operationRef, String requestId, String fingerprint, String newRevisionId,
                List<TimelineSnapshot> timelines) {
            return delegate.commitCommand(actor, projectId, expectedHeadRevisionId, operationRef,
                    requestId, fingerprint, newRevisionId, timelines);
        }
        @Override public void replaceConfirmedSelection(Actor actor, String workspaceId) {
            selections.put(actor, workspaceId);
        }
        @Override public Optional<String> selectedWorkspace(Actor actor) {
            return Optional.ofNullable(selections.get(actor));
        }
        @Override public void close() { }
    }

    private static final class AllowedGateway implements IdentityContinuationGateway {
        private final Clock clock;
        private AuthGatewayClient.ContinuationCreateRequest lastCreate;
        private AuthGatewayClient.ContinuationOutcome lastOutcome;
        private int createCalls;
        private int completeCalls;
        private int readCalls;
        private int resolveCalls;
        private AuthGatewayClient.MembershipDecision selectionDecision = AuthGatewayClient.MembershipDecision.ALLOWED;
        private AuthGatewayClient.MembershipDecision directDecision = AuthGatewayClient.MembershipDecision.ALLOWED;
        private String membershipRevisionOnSecondResolve;
        private AllowedGateway(Clock clock) { this.clock = clock; }
        @Override public boolean isEnabled() { return true; }
        @Override public Optional<AuthGatewayClient.WorkspaceMembershipResolutionOutcome> resolveMembership(
                AuthGatewayClient.WorkspaceMembershipResolveRequest request, String bearerToken, String tenantId) {
            resolveCalls++;
            if (directDecision != AuthGatewayClient.MembershipDecision.ALLOWED) {
                return Optional.of(new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(
                        directDecision, null, List.of(), null, null));
            }
            Instant now = clock.instant();
            String revision = membershipRevisionOnSecondResolve != null && resolveCalls == 2
                    ? membershipRevisionOnSecondResolve : MEMBERSHIP_REVISION;
            return Optional.of(new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(directDecision,
                    revision, request.requestedScopes(), now, now.plusSeconds(120)));
        }
        @Override public Optional<AuthGatewayClient.ContinuationChallenge> createContinuation(
                AuthGatewayClient.ContinuationCreateRequest request) {
            createCalls++;
            lastCreate = request;
            return Optional.of(new AuthGatewayClient.ContinuationChallenge(
                    "continuation-123456789", request.requestId(), request.returnTargetRef(),
                    AuthGatewayClient.ContinuationState.PENDING, clock.instant().plusSeconds(60)));
        }
        @Override public Optional<AuthGatewayClient.ContinuationOutcome> completeContinuation(
                String continuationId, String requestId, String nonce, String bearerToken, String tenantId) {
            completeCalls++;
            lastOutcome = outcome(continuationId, requestId, selectionDecision);
            return Optional.of(lastOutcome);
        }
        @Override public Optional<AuthGatewayClient.ContinuationOutcome> readContinuation(
                String continuationId, String bearerToken, String tenantId) {
            readCalls++;
            return Optional.of(lastOutcome);
        }
        private AuthGatewayClient.ContinuationOutcome outcome(
                String continuationId, String requestId, AuthGatewayClient.MembershipDecision decision) {
            Instant now = clock.instant();
            if (decision == AuthGatewayClient.MembershipDecision.ALLOWED) {
                return new AuthGatewayClient.ContinuationOutcome(continuationId, requestId,
                        MediaSharedWorkspaceMembership.RETURN_TARGET, AuthGatewayClient.ContinuationState.COMPLETED,
                        decision, "receipt-project-list", MEMBERSHIP_REVISION,
                        List.of(MediaSharedWorkspaceMembership.LIST_PROJECTS_SCOPE), now, now.plusSeconds(120),
                        now.plusSeconds(60));
            }
            return new AuthGatewayClient.ContinuationOutcome(continuationId, requestId,
                    MediaSharedWorkspaceMembership.RETURN_TARGET, AuthGatewayClient.ContinuationState.COMPLETED,
                    decision, "receipt-project-list", null, List.of(), null, null, now.plusSeconds(60));
        }
    }

    private static final class RecordingAuditSink implements PolicyAuditSink, MediaPolicyAuditSinkHealth, AutoCloseable {
        private final List<PolicyDecisionRecord> decisions = new CopyOnWriteArrayList<>();
        @Override public CompletableFuture<Void> record(PolicyDecisionRecord decision) {
            decisions.add(decision);
            return CompletableFuture.completedFuture(null);
        }
        @Override public boolean auditReady() { return true; }
        @Override public void close() { }
    }

    private static final class NoEffectProvider implements MediaProcessingProvider {
        @Override public String providerId() { return "canonical-project-list-no-effect"; }
        @Override public Set<JobType> capabilities() { return Set.of(JobType.TRANSCODE); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 0; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
            return CompletableFuture.failedFuture(new AssertionError("project-list route must not dispatch jobs"));
        }
    }
}
