package com.ghatana.media.integration;

import com.ghatana.media.launcher.MediaDevProjectTimelineRuntime;
import com.ghatana.media.provider.aws.PostgresqlMediaSourceRightsAdministration;
import com.ghatana.media.provider.aws.TestAwsStateInstall;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.OperationPurposePair;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Disabled;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.ghatana.media.integration.MediaLauncherProcessFixtures.*;
import static com.ghatana.media.integration.MediaDevLiveFixtures.storedArtifact;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** Exercises the DEV_ONLY project/timeline routes through a real launcher restart. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevProjectTimelineRestartIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DEV_SECRET = "media-dev-project-timeline-restart-secret";
    private static final int MAX_CONTAINER_CPUS = 4;
    private static final Pattern CPU_SET_ENTRY = Pattern.compile("^([0-9]+)(?:-([0-9]+))?$");
    private static final String CONTAINER_CPU_SET = configuredContainerCpuSet();

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"))
            .withCreateContainerCmdModifier(command -> command.withCpusetCpus(CONTAINER_CPU_SET));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3)
            .withCreateContainerCmdModifier(command -> command.withCpusetCpus(CONTAINER_CPU_SET));

    private static String configuredContainerCpuSet() {
        String configured = System.getenv("GHATANA_CPUSET");
        return validatedContainerCpuSet(configured == null || configured.isBlank() ? "0-3" : configured.trim());
    }

    private static String validatedContainerCpuSet(String cpuSet) {
        int selectedCpuCount = 0;
        for (String entry : cpuSet.split(",", -1)) {
            Matcher matcher = CPU_SET_ENTRY.matcher(entry);
            if (!matcher.matches()) {
                throw new IllegalArgumentException("Invalid CPU selection in GHATANA_CPUSET: " + entry);
            }
            long first;
            long last;
            try {
                first = Long.parseLong(matcher.group(1));
                last = matcher.group(2) == null ? first : Long.parseLong(matcher.group(2));
            } catch (NumberFormatException invalidCpuId) {
                throw new IllegalArgumentException("Invalid CPU selection in GHATANA_CPUSET: " + entry,
                        invalidCpuId);
            }
            if (first > last) {
                throw new IllegalArgumentException("Invalid CPU range in GHATANA_CPUSET: " + entry);
            }
            long rangeDifference = last - first;
            if (rangeDifference >= MAX_CONTAINER_CPUS - selectedCpuCount) {
                throw new IllegalArgumentException("GHATANA_CPUSET may select at most " + MAX_CONTAINER_CPUS
                        + " CPUs for PostgreSQL and LocalStack containers");
            }
            selectedCpuCount += (int) (rangeDifference + 1);
        }
        return cpuSet;
    }

    @Test
    void ownerProjectTimelineCanBeReopenedAfterLauncherRestart() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-project-" + run;
        String subject = "media-dev-owner-" + run;
        String principal = null;
        String bucket = "media-dev-project-" + run;
        String schema = "media_dev_" + run;
        String authSchema = "media_auth_" + run;
        int port;
        Path services = Files.createTempDirectory("media-dev-project-services-");
        Path log = Files.createTempFile("media-dev-project-process-", ".log");
        Process launcher = null;
        HttpServer idp = null;
        MediaSharedAuthGatewayFixture authGateway = null;
        try {
            try (S3Client s3 = s3()) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            RSAKey signingKey = new RSAKeyGenerator(2048).keyID("media-dev-project-timeline-" + run)
                    .algorithm(JWSAlgorithm.RS256).generate();
            idp = oidcJwksServer(signingKey);
            String issuer = "http://127.0.0.1:" + idp.getAddress().getPort() + "/issuer";
            String jwksUri = "http://127.0.0.1:" + idp.getAddress().getPort() + "/jwks";
            principal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject);
            String workspaceId = MediaDevProjectTimelineRuntime.developmentWorkspaceId(tenant, principal);
            createSchema(authSchema);
            String authJdbcUrl = schemaJdbcUrl(authSchema);
            MediaSharedAuthGatewayFixture.migrate(authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
            Instant membershipIssuedAt = Instant.now().minusSeconds(1);
            MediaSharedAuthGatewayFixture.insertMembershipRevision(
                    authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword(), tenant, principal, workspaceId,
                    UUID.randomUUID().toString(), 1, "ACTIVE", membershipIssuedAt,
                    membershipIssuedAt.plusSeconds(900), null, Set.of(
                            "media.operation-slice.list-projects.v1",
                            "media.operation-slice.create-project.v1",
                            "media.operation-slice.begin-upload.v1",
                            "media.operation-slice.append-upload-chunk.v1",
                            "media.operation-slice.complete-upload.v1",
                            "media.operation.project-timeline.read.v1",
                            "media.operation.project-timeline.write.v1"));
            authGateway = MediaSharedAuthGatewayFixture.start(services.resolve("shared-auth"), authJdbcUrl,
                    POSTGRES.getUsername(), POSTGRES.getPassword(), freePort(), issuer, jwksUri,
                    "ghatana-media", "workspace-membership");

            // Allocate the launcher port after the slower container and auth-gateway setup, immediately before the
            // process binds it. Holding a released ephemeral port through that setup makes unrelated local services
            // more likely to claim it before Media starts.
            try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
            Map<String, String> environment = environment(bucket, port, schema, run);
            environment.put("MEDIA_DEV_TIMELINE_EDIT_RECEIPT_ENABLED", "true");
            environment.put("MEDIA_OIDC_ISSUER", issuer);
            environment.put("MEDIA_OIDC_AUDIENCE", "ghatana-media");
            environment.put("MEDIA_OIDC_JWKS_URI", jwksUri);
            environment.put("MEDIA_OIDC_TENANT_CLAIM", "tenant_id");
            environment.put("MEDIA_OIDC_PERMISSION_CLAIMS", "permissions");
            environment.put("MEDIA_OIDC_CLOCK_SKEW_SECONDS", "0");
            environment.put("MEDIA_OIDC_REQUIRED", "true");
            environment.put("MEDIA_DEV_IDENTITY_ENABLED", "false");
            environment.put("AUTH_GATEWAY_URL", authGateway.baseUrl());
            environment.put("JAVA_TOOL_OPTIONS", authGateway.javaToolOptions());
            List<String> permissions = List.of("media:project:dev:read", "media:project:dev:write",
                    "media:project:dev:create", "media:artifact:create", "media:artifact:read", "media:artifact:write");
            String token = issueOidcToken(signingKey, issuer, tenant, subject, permissions);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port, log);
            selectWorkspaceContext(port, tenant, token, workspaceId);

            HttpResponse<String> context = send(port, tenant, token, "GET", "/dev/v1/context", null);
            assertThat(context.statusCode()).as(context.body()).isEqualTo(200);
            JsonNode contextBody = JSON.readTree(context.body());
            assertThat(contextBody.path("scope").asString()).isEqualTo("DEV_ONLY");
            assertThat(contextBody.path("authority").asString())
                    .contains("verified OIDC identity; current Shared membership is required per workspace operation");
            assertThat(contextBody.path("selectedAuthorizedWorkspaceId").asString()).isEqualTo(workspaceId);

            String requestId = "dev-project-create-" + run;
            HttpResponse<String> created = send(port, tenant, token, "POST", "/dev/v1/projects",
                    JSON.writeValueAsString(Map.of("selectedAuthorizedWorkspaceId", workspaceId,
                            "title", "Restart-persisted project", "requestId", requestId)));
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            JsonNode createdBody = JSON.readTree(created.body());
            String projectId = createdBody.path("project").path("projectId").asString();
            String initialRevisionId = createdBody.path("initialRevision").path("revisionId").asString();
            assertThat(projectId).isNotBlank();
            assertThat(initialRevisionId).isNotBlank();
            assertThat(createdBody.path("initialRevision").path("timelines").isEmpty()).isTrue();

            String timelineRequestId = "timeline-create-" + run;
            HttpResponse<String> timeline = send(port, tenant, token, "POST",
                    "/dev/v1/projects/" + projectId + "/timelines",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", initialRevisionId,
                            "timelineId", "timeline-main", "requestId", timelineRequestId)));
            assertThat(timeline.statusCode()).as(timeline.body()).isEqualTo(201);
            JsonNode timelineRevision = JSON.readTree(timeline.body()).path("revision");
            String timelineRevisionId = timelineRevision.path("revisionId").asString();
            String timelineSemanticVersionId = timelineRevision.path("timelines").get(0)
                    .path("semanticVersionId").asString();
            assertThat(timelineRevision.path("parentRevisionId").asString()).isEqualTo(initialRevisionId);
            assertThat(timelineRevision.path("timelines").get(0).path("graph").path("timelineId").asString())
                    .isEqualTo("timeline-main");
            assertThat(timelineSemanticVersionId).isNotBlank();

            String artifactId = uploadOwnedImageArtifact(port, tenant, principal, token, run + "-restore",
                    solidPng(0xff0000ff));
            var sourceArtifact = storedArtifact(POSTGRES, tenant, principal, artifactId);
            String sourceProvenanceRef = "test-fixture:j23-synthetic-png:" + run;

            stopLauncher(launcher);
            launcher = null;
            provisionTimelineSourceRights(environment, tenant, principal, workspaceId, artifactId,
                    sourceArtifact.versionId(), sourceArtifact.sha256(), sourceProvenanceRef, run);
            writeTimelineSourceUsePolicy(services.resolve("j23-source-use-policy.json"), environment, run,
                    tenant, principal, workspaceId, projectId, timelineRevisionId, "timeline-main",
                    timelineSemanticVersionId,
                    artifactId, sourceArtifact.versionId(), sourceArtifact.sha256(), sourceProvenanceRef, "attach");
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port, log);

            HttpResponse<String> reopened = send(port, tenant, token, "GET",
                    "/dev/v1/projects/" + projectId, null);
            assertThat(reopened.statusCode()).as(reopened.body()).isEqualTo(200);
            JsonNode reopenedBody = JSON.readTree(reopened.body());
            assertThat(reopenedBody.path("currentRevision").path("revisionId").asString())
                    .isEqualTo(timelineRevisionId);
            assertThat(reopenedBody.path("currentRevision").path("timelines").get(0)
                    .path("graph").path("timelineId").asString()).isEqualTo("timeline-main");

            HttpResponse<String> timelineReceipt = send(port, tenant, token, "POST",
                    "/dev/v1/projects/" + projectId + "/timelines/receipt",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", initialRevisionId,
                            "timelineId", "timeline-main", "requestId", timelineRequestId)));
            assertThat(timelineReceipt.statusCode()).as(timelineReceipt.body()).isEqualTo(200);
            JsonNode receiptBody = JSON.readTree(timelineReceipt.body());
            assertThat(receiptBody.path("scope").asString()).isEqualTo("DEV_ONLY");
            assertThat(receiptBody.path("outcome").asString()).isEqualTo("APPLIED");
            assertThat(receiptBody.path("requestId").asString()).isEqualTo(timelineRequestId);
            assertThat(receiptBody.path("revisionId").asString()).isEqualTo(timelineRevisionId);
            assertThat(timelineReceipt.headers().firstValue("Cache-Control")).contains("no-store");

            HttpResponse<String> exactInitial = send(port, tenant, token, "GET",
                    "/dev/v1/projects/" + projectId + "/revisions/" + initialRevisionId, null);
            assertThat(exactInitial.statusCode()).as(exactInitial.body()).isEqualTo(200);
            assertThat(JSON.readTree(exactInitial.body()).path("revision").path("timelines").isEmpty()).isTrue();

            HttpResponse<String> replay = send(port, tenant, token, "POST", "/dev/v1/projects",
                    JSON.writeValueAsString(Map.of("selectedAuthorizedWorkspaceId", workspaceId,
                            "title", "Restart-persisted project", "requestId", requestId)));
            assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
            assertThat(JSON.readTree(replay.body()).path("createdNow").asBoolean()).isFalse();
            assertThat(JSON.readTree(replay.body()).path("project").path("projectId").asString())
                    .isEqualTo(projectId);

            String otherOwnerToken = issueOidcToken(signingKey, issuer, tenant, "media-dev-other-" + run,
                    List.of("media:project:dev:read"));
            HttpResponse<String> wrongOwner = send(port, tenant, otherOwnerToken, "GET",
                    "/dev/v1/projects/" + projectId, null);
            assertThat(wrongOwner.statusCode()).as(wrongOwner.body()).isEqualTo(404);
            assertProjectAccessDeniedWithoutDisclosure(wrongOwner, projectId, initialRevisionId,
                    timelineRevisionId, "Restart-persisted project");

            String otherTenant = "tenant-dev-other-" + run;
            String otherTenantToken = issueOidcToken(signingKey, issuer, otherTenant, subject, permissions);
            HttpResponse<String> wrongTenant = send(port, otherTenant, otherTenantToken, "GET",
                    "/dev/v1/projects/" + projectId, null);
            assertThat(wrongTenant.statusCode()).as(wrongTenant.body()).isEqualTo(404);
            assertProjectAccessDeniedWithoutDisclosure(wrongTenant, projectId, initialRevisionId,
                    timelineRevisionId, "Restart-persisted project");
            HttpResponse<String> authored = send(port, tenant, token, "POST",
                    "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", timelineRevisionId,
                            "requestId", "edit-with-source-" + run, "edits", List.of(
                                    Map.of("type", "addScene", "sceneId", "scene-main", "order", 0),
                                    Map.of("type", "addTrack", "trackId", "video-main", "sceneId", "scene-main",
                                            "trackKind", "VIDEO", "order", 0),
                                    renderClip("clip-restore", artifactId, sourceArtifact.versionId(), 0)))));
            assertThat(authored.statusCode()).as(authored.body()).isEqualTo(201);
            String authoredId = JSON.readTree(authored.body()).path("revision").path("revisionId").asString();
            String authoredSemanticVersionId = JSON.readTree(authored.body()).path("revision").path("timelines")
                    .get(0).path("semanticVersionId").asString();
            stopLauncher(launcher);
            launcher = null;
            writeTimelineSourceUsePolicy(services.resolve("j23-source-use-policy.json"), environment, run,
                    tenant, principal, workspaceId, projectId, authoredId, "timeline-main",
                    authoredSemanticVersionId,
                    artifactId, sourceArtifact.versionId(), sourceArtifact.sha256(), sourceProvenanceRef, "restore");
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port, log);
            assertTimelineRestoreDoesNotReinstateExpiredSource(port, tenant, principal, token, projectId,
                    authoredId, timelineRevisionId, artifactId, sourceArtifact.versionId(), run);
        } finally {
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            if (authGateway != null) authGateway.close();
            if (idp != null) idp.stop(0);
            dropSchema(schema);
            dropSchema(authSchema);
            deleteBucket(bucket);
            Files.deleteIfExists(log);
            if (Files.exists(services)) try (var paths = Files.walk(services)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
        }
    }

    @Test
    void projectListSnapshotPagesRemainStableAfterMutationAndLauncherRestart() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-list-" + run;
        String principal = "media-dev-list-owner-" + run;
        String bucket = "media-dev-list-" + run;
        String schema = "media_dev_list_" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-list-services-");
        Path log = Files.createTempFile("media-dev-list-process-", ".log");
        Process launcher = null;
        try {
            try (S3Client s3 = s3()) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = environment(bucket, port, schema, run);
            String token = issueDevToken(tenant, principal);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);

            JsonNode context = JSON.readTree(send(port, tenant, token, "GET", "/dev/v1/context", null).body());
            String workspaceId = context.path("selectedAuthorizedWorkspaceId").asString();
            for (int index = 0; index < 51; index++) {
                HttpResponse<String> created = send(port, tenant, token, "POST", "/dev/v1/projects",
                        JSON.writeValueAsString(Map.of("selectedAuthorizedWorkspaceId", workspaceId,
                                "title", "Snapshot project " + index,
                                "requestId", "list-snapshot-create-" + run + "-" + index)));
                assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            }

            HttpResponse<String> firstResponse = send(port, tenant, token, "GET",
                    "/dev/v1/projects?workspaceId=" + workspaceId, null);
            assertThat(firstResponse.statusCode()).as(firstResponse.body()).isEqualTo(200);
            JsonNode firstPage = JSON.readTree(firstResponse.body());
            assertThat(firstPage.path("outcome").asString()).isEqualTo("OBSERVED");
            assertThat(firstPage.path("records").size()).isEqualTo(50);
            String snapshotRef = firstPage.path("snapshotRef").asString();
            String observedAt = firstPage.path("observedAt").asString();
            String nextPageToken = firstPage.path("nextPageToken").asString();
            assertThat(snapshotRef).isNotBlank();
            assertThat(observedAt).isNotBlank();
            assertThat(nextPageToken).isNotBlank();

            HttpResponse<String> lateCreate = send(port, tenant, token, "POST", "/dev/v1/projects",
                    JSON.writeValueAsString(Map.of("selectedAuthorizedWorkspaceId", workspaceId,
                            "title", "Created after snapshot", "requestId", "list-snapshot-late-" + run)));
            assertThat(lateCreate.statusCode()).as(lateCreate.body()).isEqualTo(201);

            String continuationPath = "/dev/v1/projects?workspaceId=" + workspaceId + "&pageToken=" + nextPageToken;
            HttpResponse<String> beforeRestartResponse = send(port, tenant, token, "GET", continuationPath, null);
            assertThat(beforeRestartResponse.statusCode()).as(beforeRestartResponse.body()).isEqualTo(200);
            JsonNode beforeRestartPage = JSON.readTree(beforeRestartResponse.body());
            assertThat(beforeRestartPage.path("snapshotRef").asString()).isEqualTo(snapshotRef);
            assertThat(beforeRestartPage.path("observedAt").asString()).isEqualTo(observedAt);
            assertThat(beforeRestartPage.path("records").size()).isEqualTo(1);
            assertThat(beforeRestartPage.path("nextPageToken").isNull()).isTrue();
            assertThat(beforeRestartResponse.body()).doesNotContain("Created after snapshot");

            stopLauncher(launcher);
            launcher = null;
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);

            HttpResponse<String> secondResponse = send(port, tenant, token, "GET", continuationPath, null);
            assertThat(secondResponse.statusCode()).as(secondResponse.body()).isEqualTo(200);
            JsonNode secondPage = JSON.readTree(secondResponse.body());
            assertThat(secondPage.path("outcome").asString()).isEqualTo("OBSERVED");
            assertThat(secondPage.path("snapshotRef").asString()).isEqualTo(snapshotRef);
            assertThat(secondPage.path("observedAt").asString()).isEqualTo(observedAt);
            assertThat(secondPage.path("records").size()).isEqualTo(1);
            assertThat(secondPage.path("nextPageToken").isNull()).isTrue();
            assertThat(secondPage.path("records")).isEqualTo(beforeRestartPage.path("records"));
            assertThat(secondPage.path("nextPageToken")).isEqualTo(beforeRestartPage.path("nextPageToken"));
            assertThat(secondResponse.body()).doesNotContain("Created after snapshot");
            String selectedProjectId = secondPage.path("records").get(0).path("projectId").asString();
            HttpResponse<String> selectedReadback = send(port, tenant, token, "GET",
                    "/dev/v1/projects/" + selectedProjectId, null);
            assertThat(selectedReadback.statusCode()).as(selectedReadback.body()).isEqualTo(200);
            assertThat(JSON.readTree(selectedReadback.body()).path("project").path("projectId").asString())
                    .isEqualTo(selectedProjectId);

            HttpResponse<String> freshSnapshot = send(port, tenant, token, "GET",
                    "/dev/v1/projects?workspaceId=" + workspaceId, null);
            assertThat(freshSnapshot.statusCode()).as(freshSnapshot.body()).isEqualTo(200);
            JsonNode freshPage = JSON.readTree(freshSnapshot.body());
            assertThat(freshPage.path("snapshotRef").asString()).isNotEqualTo(snapshotRef);
            assertThat(freshPage.path("records").size()).isEqualTo(50);
            assertThat(freshPage.path("nextPageToken").asString()).isNotBlank();
        } finally {
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            dropSchema(schema);
            deleteBucket(bucket);
            Files.deleteIfExists(log);
            if (Files.exists(services)) try (var paths = Files.walk(services)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
        }
    }

    @Test
    void projectRevisionRendersRegisteredArtifactThatReopensAfterLauncherRestart() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-render-" + run;
        String principal = "media-dev-render-" + run;
        String bucket = "media-dev-render-" + run;
        String schema = "media_dev_render_" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-render-services-");
        Path log = Files.createTempFile("media-dev-render-process-", ".log");
        Process launcher = null;
        try {
            try (S3Client s3 = s3()) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = new HashMap<>(environment(bucket, port, schema, run));
            String ffmpeg = System.getenv("GHATANA_MEDIA_FFMPEG");
            String ffprobe = System.getenv("GHATANA_MEDIA_FFPROBE");
            boolean mp4 = ffmpeg != null && !ffmpeg.isBlank() && ffprobe != null && !ffprobe.isBlank();
            if (mp4) {
                environment.put("MEDIA_DEV_RENDER_FFMPEG", ffmpeg);
                environment.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe);
            }
            String token = issueDevToken(tenant, principal, true);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);

            byte[] red = solidPng(0xffff0000);
            byte[] blue = solidPng(0xff0000ff);
            String redId = uploadOwnedImageArtifact(port, tenant, principal, token, run + "-red", red);
            String blueId = uploadOwnedImageArtifact(port, tenant, principal, token, run + "-blue", blue);
            String redVersion = storedArtifact(POSTGRES, tenant, principal, redId).versionId();
            String blueVersion = storedArtifact(POSTGRES, tenant, principal, blueId).versionId();

            String workspaceId = JSON.readTree(send(port, tenant, token, "GET", "/dev/v1/context", null).body())
                    .path("selectedAuthorizedWorkspaceId").asString();
            HttpResponse<String> created = send(port, tenant, token, "POST", "/dev/v1/projects",
                    JSON.writeValueAsString(Map.of("selectedAuthorizedWorkspaceId", workspaceId,
                            "title", "Render restart project", "requestId", "render-project-" + run)));
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            JsonNode createdBody = JSON.readTree(created.body());
            String projectId = createdBody.path("project").path("projectId").asString();
            String head = createdBody.path("initialRevision").path("revisionId").asString();
            HttpResponse<String> timeline = send(port, tenant, token, "POST",
                    "/dev/v1/projects/" + projectId + "/timelines",
                    JSON.writeValueAsString(Map.of(
                            "expectedHeadRevisionId", head,
                            "timelineId", "timeline-main",
                            "requestId", "timeline-create-" + run)));
            assertThat(timeline.statusCode()).as(timeline.body()).isEqualTo(201);
            head = JSON.readTree(timeline.body()).path("revision").path("revisionId").asString();
            String editPath = "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits";
            HttpResponse<String> edited = send(port, tenant, token, "POST", editPath, JSON.writeValueAsString(Map.of(
                    "expectedHeadRevisionId", head, "requestId", "timeline-edit-" + run, "edits", List.of(
                            Map.of("type", "addScene", "sceneId", "scene-main", "order", 0),
                            Map.of("type", "addTrack", "trackId", "video-main", "sceneId", "scene-main",
                                    "trackKind", "VIDEO", "order", 0),
                            renderClip("clip-red", redId, redVersion, 0),
                            renderClip("clip-blue", blueId, blueVersion, 24)))));
            assertThat(edited.statusCode()).as(edited.body()).isEqualTo(201);
            String revisionId = JSON.readTree(edited.body()).path("revision").path("revisionId").asString();

            String renderBody = JSON.writeValueAsString(Map.of("requestId", "render-" + run,
                    "revisionId", revisionId, "timelineId", "timeline-main",
                    "width", 32, "height", 24, "framesPerSecond", 10));
            HttpResponse<String> rendered = send(port, tenant, token, "POST",
                    "/dev/v1/projects/" + projectId + "/renders", renderBody);
            assertThat(rendered.statusCode()).as(rendered.body()).isEqualTo(201);
            JsonNode render = JSON.readTree(rendered.body());
            String renderId = render.path("renderId").asString();
            String renderSha = render.path("artifact").path("sha256").asString();
            assertThat(render.path("lineage").path("revisionId").asString()).isEqualTo(revisionId);
            assertThat(render.path("lineage").path("sources").get(0).path("artifactVersionId").asString())
                    .isEqualTo(redVersion);

            String mp4Id = null;
            String mp4Sha = null;
            if (mp4) {
                HttpResponse<String> mp4Rendered = send(port, tenant, token, "POST",
                        "/dev/v1/projects/" + projectId + "/renders", JSON.writeValueAsString(Map.of(
                                "requestId", "render-mp4-" + run, "revisionId", revisionId,
                                "timelineId", "timeline-main", "width", 32, "height", 24,
                                "framesPerSecond", 10, "format", "mp4")));
                assertThat(mp4Rendered.statusCode()).as(mp4Rendered.body()).isEqualTo(201);
                JsonNode mp4Body = JSON.readTree(mp4Rendered.body());
                mp4Id = mp4Body.path("renderId").asString();
                mp4Sha = mp4Body.path("artifact").path("sha256").asString();
                assertThat(mp4Body.path("artifact").path("contentType").asString()).isEqualTo("video/mp4");
                assertThat(mp4Body.path("lineage").path("encoding").path("videoCodec").asString()).isEqualTo("h264");
                assertThat(mp4Body.path("lineage").path("encoding").path("videoPtsExact").asBoolean()).isTrue();
            }

            // Kill and restart the real launcher process; the same media reopens from PostgreSQL + S3.
            stopLauncher(launcher);
            launcher = null;
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);

            HttpResponse<String> reopened = send(port, tenant, token, "GET",
                    "/dev/v1/projects/" + projectId + "/renders/" + renderId, null);
            assertThat(reopened.statusCode()).as(reopened.body()).isEqualTo(200);
            JsonNode reopenedBody = JSON.readTree(reopened.body());
            assertThat(reopenedBody.path("artifact").path("sha256").asString()).isEqualTo(renderSha);
            assertThat(reopenedBody.path("lineage")).isEqualTo(render.path("lineage"));

            HttpResponse<String> replay = send(port, tenant, token, "POST",
                    "/dev/v1/projects/" + projectId + "/renders", renderBody);
            assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
            assertThat(JSON.readTree(replay.body()).path("renderId").asString()).isEqualTo(renderId);
            assertThat(JSON.readTree(replay.body()).path("replayed").asBoolean()).isTrue();

            // Independent decode of the durable object bytes.
            String objectReference;
            try (var connection = DriverManager.getConnection(
                         POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                    var statement = connection.prepareStatement(
                            "SELECT object_reference, content_type, sha256 FROM media_artifacts "
                                    + "WHERE tenant_id=? AND artifact_id=? AND principal_id=?")) {
                statement.setString(1, tenant);
                statement.setString(2, renderId);
                statement.setString(3, principal);
                try (var row = statement.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString("content_type")).isEqualTo("image/gif");
                    assertThat(row.getString("sha256")).isEqualTo(renderSha);
                    objectReference = row.getString("object_reference");
                    assertThat(row.next()).as("exactly one durable render artifact").isFalse();
                }
            }
            String key = objectReference.substring(("s3://" + bucket + "/").length());
            byte[] gif;
            try (S3Client s3 = s3()) {
                gif = s3.getObjectAsBytes(software.amazon.awssdk.services.s3.model.GetObjectRequest.builder()
                        .bucket(bucket).key(key).build()).asByteArray();
            }
            assertThat(sha256(gif)).isEqualTo(renderSha);
            try (var input = javax.imageio.ImageIO.createImageInputStream(new java.io.ByteArrayInputStream(gif))) {
                var reader = javax.imageio.ImageIO.getImageReadersByFormatName("gif").next();
                reader.setInput(input);
                assertThat(reader.getNumImages(true)).isEqualTo(20);
                assertThat(reader.read(5).getRGB(16, 12)).isEqualTo(0xffff0000);
                assertThat(reader.read(15).getRGB(16, 12)).isEqualTo(0xff0000ff);
                reader.dispose();
            }

            String otherToken = issueDevToken(tenant, "media-dev-render-other-" + run, true);
            HttpResponse<String> foreign = send(port, tenant, otherToken, "GET",
                    "/dev/v1/projects/" + projectId + "/renders/" + renderId, null);
            assertThat(foreign.statusCode()).as(foreign.body()).isIn(403, 404);
            assertThat(foreign.body()).doesNotContain(renderSha);
            if (mp4) {
                HttpResponse<String> mp4Reopened = send(port, tenant, token, "GET",
                        "/dev/v1/projects/" + projectId + "/renders/" + mp4Id, null);
                assertThat(mp4Reopened.statusCode()).as(mp4Reopened.body()).isEqualTo(200);
                assertThat(JSON.readTree(mp4Reopened.body()).path("artifact").path("sha256").asString())
                        .isEqualTo(mp4Sha);
            }
        } finally {
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            dropSchema(schema);
            deleteBucket(bucket);
            Files.deleteIfExists(log);
            if (Files.exists(services)) try (var paths = Files.walk(services)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
        }
    }

    private static void assertTimelineRestoreDoesNotReinstateExpiredSource(int port, String tenant,
            String principal, String token, String projectId, String authoredRevision, String emptyRevision,
            String artifactId, String versionId, String run) throws Exception {
        String path = "/dev/v1/projects/" + projectId;
        String originalRequest = JSON.writeValueAsString(Map.of("expectedHeadRevisionId", authoredRevision,
                "targetRevisionId", authoredRevision, "requestId", "restore-authored-" + run));
        HttpResponse<String> accepted = send(port, tenant, token, "POST", path + "/restore", originalRequest);
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(201);
        String acceptedId = JSON.readTree(accepted.body()).path("revision").path("revisionId").asString();

        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
             var expire = connection.prepareStatement("UPDATE media_artifacts SET expires_at=? WHERE tenant_id=? "
                     + "AND principal_id=? AND artifact_id=? AND version_id=?")) {
            expire.setLong(1, System.currentTimeMillis() - 1);
            expire.setString(2, tenant);
            expire.setString(3, principal);
            expire.setString(4, artifactId);
            expire.setString(5, versionId);
            assertThat(expire.executeUpdate()).isEqualTo(1);
        }

        HttpResponse<String> replay = send(port, tenant, token, "POST", path + "/restore", originalRequest);
        // A matching receipt cannot bypass current source availability. The expired source is refused, and the
        // previously committed head remains intact because the replay creates no new restore effect.
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(404);
        assertThat(replay.body()).contains("SOURCE_VERSION_NOT_FOUND");
        var afterExpiredReplay = JSON.readTree(send(port, tenant, token, "GET", path, null).body())
                .path("currentRevision");
        assertThat(afterExpiredReplay.path("revisionId").asString()).isEqualTo(acceptedId);

        HttpResponse<String> cleared = send(port, tenant, token, "POST", path + "/restore",
                JSON.writeValueAsString(Map.of("expectedHeadRevisionId", acceptedId, "targetRevisionId", emptyRevision,
                        "requestId", "restore-empty-" + run)));
        assertThat(cleared.statusCode()).as(cleared.body()).isEqualTo(201);
        String clearedId = JSON.readTree(cleared.body()).path("revision").path("revisionId").asString();
        HttpResponse<String> refused = send(port, tenant, token, "POST", path + "/restore",
                JSON.writeValueAsString(Map.of("expectedHeadRevisionId", clearedId, "targetRevisionId", authoredRevision,
                        "requestId", "restore-expired-" + run)));
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(404);
        assertThat(refused.body()).contains("SOURCE_VERSION_NOT_FOUND").doesNotContain(artifactId, versionId);

        var current = JSON.readTree(send(port, tenant, token, "GET", path, null).body()).path("currentRevision");
        assertThat(current.path("revisionId").asString()).isEqualTo(clearedId);
        var historical = send(port, tenant, token, "GET", path + "/revisions/" + authoredRevision, null);
        assertThat(historical.statusCode()).as(historical.body()).isEqualTo(200);
        assertThat(historical.body()).contains(artifactId, versionId);
    }

    private static Map<String, Object> renderClip(String clipId, String artifactId, String artifactVersionId,
                                                  long startTicks) {
        Map<String, Object> time0 = Map.of("ticks", "0", "rateNumerator", "24", "rateDenominator", "1",
                "clock", "SOURCE_PRESENTATION");
        Map<String, Object> time1 = Map.of("ticks", "1", "rateNumerator", "24", "rateDenominator", "1",
                "clock", "SOURCE_PRESENTATION");
        return Map.of("type", "putClip", "clip", Map.of(
                "clipId", clipId, "sceneId", "scene-main", "trackId", "video-main",
                "source", Map.of("artifactId", artifactId, "artifactVersionId", artifactVersionId),
                "sourceIn", time0, "sourceOut", time1,
                "storyStart", Map.of("ticks", Long.toString(startTicks), "rateNumerator", "24",
                        "rateDenominator", "1", "clock", "STORY"),
                "storyDuration", Map.of("ticks", "24", "rateNumerator", "24", "rateDenominator", "1",
                        "clock", "STORY")));
    }

    static void provisionTimelineSourceRights(
            Map<String, String> environment, String tenant, String principal, String workspaceId,
            String artifactId, String versionId, String sourceSha256, String provenanceRef, String run)
            throws Exception {
        provisionTimelineSourceRights(environment, tenant, principal, workspaceId, artifactId, versionId,
                sourceSha256, provenanceRef, run, false);
    }

    /** Isolated integration fixture only, with optional exact-source render permission. */
    static void provisionTimelineSourceRights(
            Map<String, String> environment, String tenant, String principal, String workspaceId,
            String artifactId, String versionId, String sourceSha256, String provenanceRef, String run,
            boolean includeRender) throws Exception {
        var authenticatedFixtureOwner = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                tenant, principal, Instant.now());
        var attachPair = new OperationPurposePair(MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION,
                MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE);
        var pairs = new java.util.HashSet<>(Set.of(attachPair));
        if (includeRender) {
            pairs.add(new OperationPurposePair(MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION,
                    MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE));
        }
        var request = new MediaSourceRightsAdministration.RegisterRequest(
                tenant, principal, artifactId, versionId, sourceSha256, principal,
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", pairs.stream().map(OperationPurposePair::operation).collect(java.util.stream.Collectors.toSet()),
                pairs.stream().map(OperationPurposePair::purpose).collect(java.util.stream.Collectors.toSet()), pairs,
                Set.of("local"), Set.of(ProviderDataRetention.NONE),
                "test-fixture:synthetic-nonhuman-source:" + run, provenanceRef,
                Instant.now().plus(Duration.ofHours(2)), "test-fixture:synthetic-source-rights:" + run, workspaceId);
        try (AutoCloseable installed = TestAwsStateInstall.install(environment);
             PostgresqlMediaSourceRightsAdministration rights = new PostgresqlMediaSourceRightsAdministration()) {
            var registered = rights.register(request, authenticatedFixtureOwner);
            assertThat(registered.tenantId()).isEqualTo(tenant);
            assertThat(registered.principalId()).isEqualTo(principal);
            assertThat(registered.sourceOwnerId()).isEqualTo(principal);
            assertThat(registered.sourceWorkspaceId()).isEqualTo(workspaceId);
            assertThat(registered.sourceVersion()).isEqualTo(versionId);
            assertThat(registered.sourceSha256()).isEqualTo(sourceSha256);
            assertThat(registered.allowedOperationPurposePairs()).containsExactlyInAnyOrderElementsOf(pairs);
            assertThat(registered.provenanceRef()).isEqualTo(provenanceRef);
            assertThat(registered.revoked()).isFalse();
        }
    }

    static void writeTimelineSourceUsePolicy(
            Path snapshotPath, Map<String, String> environment, String run, String tenant, String principal,
            String workspaceId, String projectId, String revisionId, String timelineId,
            String timelineSemanticVersionId,
            String artifactId, String sourceVersionId, String sourceSha256, String provenanceRef, String phase)
            throws Exception {
        environment.put("MEDIA_SOURCE_AUTHORIZATION_AUTHORITY_ID", "postgresql-media-source-authorization");
        Map<String, Object> sourceConditions = timelineSourceUseConditions(principal, workspaceId, projectId,
                timelineId,
                revisionId, timelineSemanticVersionId, artifactId, sourceVersionId, sourceSha256, provenanceRef,
                "MEDIA_SOURCE_ARTIFACT", artifactId);
        Map<String, Object> projectConditions = timelineSourceUseConditions(principal, workspaceId, projectId,
                timelineId,
                revisionId, timelineSemanticVersionId, artifactId, sourceVersionId, sourceSha256, provenanceRef,
                "MEDIA_PROJECT", projectId);
        List<Map<String, Object>> rules = List.of(
                timelineSourceUseRule("dev-test-source-read-" + run + "-" + phase, tenant,
                        "MEDIA_SOURCE_ARTIFACT", artifactId, "READ", sourceConditions),
                timelineSourceUseRule("dev-test-project-write-" + run + "-" + phase, tenant,
                        "MEDIA_PROJECT", projectId, "WRITE_REVERSIBLE", projectConditions));
        byte[] bytes = JSON.writeValueAsBytes(Map.of(
                "schemaVersion", "media.policy-snapshot.v1",
                "source", "test-fixture:exact-synthetic-source-use",
                "version", "dev-test-source-use-" + run + "-" + phase,
                "rules", rules));
        Files.write(snapshotPath, bytes);
        environment.put("MEDIA_POLICY_SNAPSHOT_PATH", snapshotPath.toAbsolutePath().toString());
        environment.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(bytes));
    }

    static Map<String, Object> timelineSourceUseConditions(
            String principal, String workspaceId, String projectId, String timelineId, String revisionId,
            String timelineSemanticVersionId, String artifactId, String sourceVersionId,
            String sourceSha256, String provenanceRef, String targetType, String targetId) {
        Map<String, Object> conditions = new LinkedHashMap<>();
        conditions.put("actorPrincipalId", principal);
        conditions.put("workspaceId", workspaceId);
        conditions.put("operation", MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION);
        conditions.put("policyTargetType", targetType);
        conditions.put("policyTargetId", targetId);
        conditions.put("effectMode", "LOCAL_METADATA_REFERENCE");
        conditions.put("sourceWorkspaceId", workspaceId);
        conditions.put("projectWorkspaceId", workspaceId);
        conditions.put("projectId", projectId);
        conditions.put("expectedHeadRevisionId", revisionId);
        conditions.put("projectRevisionId", revisionId);
        conditions.put("timelineId", timelineId);
        conditions.put("timelineSemanticVersionId", timelineSemanticVersionId);
        conditions.put("sourceVersion", sourceVersionId);
        conditions.put("sourceSha256", sourceSha256);
        conditions.put("processingBoundary", "LOCAL");
        conditions.put("purpose", MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE);
        conditions.put("processingRegion", "local");
        conditions.put("providerRetention", ProviderDataRetention.NONE.name());
        conditions.put("provenanceRef", provenanceRef);
        conditions.put("consentDisposition", "NOT_APPLICABLE_HUMAN_CONSENT");
        conditions.put("revocationEpoch", "0");
        return Map.copyOf(conditions);
    }

    static Map<String, Object> timelineSourceUseRule(
            String id, String tenant, String targetType, String targetId, String actionClass,
            Map<String, Object> conditions) {
        return Map.of("id", id, "name", "Development test exact synthetic source-use " + targetType,
                "priority", 1, "applicableActionClasses", List.of(actionClass),
                "applicableCriticalities", List.of("HIGH"), "tenantScopes", List.of(tenant),
                "decision", "ALLOW", "conditions", conditions, "enabled", true);
    }

    private static byte[] solidPng(int argb) throws Exception {
        var image = new java.awt.image.BufferedImage(8, 6, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 6; y++) for (int x = 0; x < 8; x++) image.setRGB(x, y, argb);
        var out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    private static String uploadOwnedImageArtifact(int port, String tenant, String principal, String token,
            String key, byte[] bytes) throws Exception {
        Map<String, Object> requestBody = Map.of(
                "tenantId", tenant, "principalId", principal, "fileName", "frame-" + key + ".png",
                "contentType", "image/png", "expectedSizeBytes", bytes.length, "expectedSha256", sha256(bytes),
                "classification", "INTERNAL", "retention", "P30D",
                "metadata", Map.of("scope", "DEV_ONLY", "fixture", "synthetic-render-source"));
        HttpResponse<String> begun = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/api/v1/artifacts/uploads"))
                .header("Authorization", "Bearer " + token).header("X-Tenant-Id", tenant)
                .header("Idempotency-Key", "render-source-" + key).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(requestBody), StandardCharsets.UTF_8))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(begun.statusCode()).as(begun.body()).isEqualTo(201);
        String uploadId = JSON.readTree(begun.body()).path("uploadId").asString();
        HttpResponse<String> chunk = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + port + "/api/v1/artifacts/uploads/" + uploadId + "/chunks/0"))
                .header("Authorization", "Bearer " + token).header("X-Tenant-Id", tenant)
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(chunk.statusCode()).as(chunk.body()).isEqualTo(200);
        HttpResponse<String> completed = send(port, tenant, token, "POST",
                "/api/v1/artifacts/uploads/" + uploadId + "/complete", "");
        assertThat(completed.statusCode()).as(completed.body()).isEqualTo(201);
        return JSON.readTree(completed.body()).path("artifactId").asString();
    }

    @Test
    void realExplorerBrowserCreatesReplaysAndReopensExactTimelineAcrossLauncherRestart() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-browser-" + run;
        String subject = "media-dev-owner-" + run;
        List<String> oidcPermissions = List.of("media:project:dev:read", "media:project:dev:write",
                "media:project:dev:create", "media:artifact:create", "media:artifact:read",
                "media:artifact:write");
        String principal = null;
        String bucket = "media-dev-browser-" + run;
        String schema = "media_dev_" + run;
        String authSchema = "media_auth_" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-browser-services-");
        Path log = Files.createTempFile("media-dev-browser-process-", ".log");
        Process launcher = null;
        Process browser = null;
        HttpServer idp = null;
        MediaSharedAuthGatewayFixture authGateway = null;
        try {
            try (S3Client s3 = s3()) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = environment(bucket, port, schema, run);
            RSAKey signingKey = new RSAKeyGenerator(2048).keyID("media-dev-timeline-" + run)
                    .algorithm(JWSAlgorithm.RS256).generate();
            idp = oidcBrowserProviderServer(signingKey, tenant, subject, "media-studio-j01",
                    "http://127.0.0.1:4178", oidcPermissions);
            String issuer = "http://127.0.0.1:" + idp.getAddress().getPort() + "/issuer";
            String jwksUri = "http://127.0.0.1:" + idp.getAddress().getPort() + "/jwks";
            principal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject);
            String workspaceId = MediaDevProjectTimelineRuntime.developmentWorkspaceId(tenant, principal);
            environment.put("MEDIA_OIDC_ISSUER", issuer);
            environment.put("MEDIA_OIDC_AUDIENCE", "ghatana-media");
            environment.put("MEDIA_OIDC_JWKS_URI", jwksUri);
            environment.put("MEDIA_OIDC_TENANT_CLAIM", "tenant_id");
            environment.put("MEDIA_OIDC_PERMISSION_CLAIMS", "permissions");
            environment.put("MEDIA_OIDC_CLOCK_SKEW_SECONDS", "0");
            environment.put("MEDIA_OIDC_REQUIRED", "true");
            environment.put("MEDIA_DEV_IDENTITY_ENABLED", "false");
            createSchema(authSchema);
            String authJdbcUrl = schemaJdbcUrl(authSchema);
            MediaSharedAuthGatewayFixture.migrate(authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
            Instant membershipIssuedAt = Instant.now().minusSeconds(1);
            MediaSharedAuthGatewayFixture.insertMembershipRevision(
                    authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword(), tenant, principal, workspaceId,
                    UUID.randomUUID().toString(), 1, "ACTIVE", membershipIssuedAt,
                    membershipIssuedAt.plusSeconds(900), null, Set.of(
                            "media.operation-slice.list-projects.v1",
                            "media.operation-slice.create-project.v1",
                            "media.operation-slice.begin-upload.v1",
                            "media.operation-slice.append-upload-chunk.v1",
                            "media.operation-slice.complete-upload.v1",
                            "media.operation.project-timeline.read.v1",
                            "media.operation.project-timeline.write.v1"));
            Path sharedWork = services.resolve("shared-auth");
            authGateway = MediaSharedAuthGatewayFixture.start(sharedWork, authJdbcUrl,
                    POSTGRES.getUsername(), POSTGRES.getPassword(), freePort(), issuer, jwksUri,
                    "ghatana-media", "workspace-membership");
            environment.put("AUTH_GATEWAY_URL", authGateway.baseUrl());
            environment.put("JAVA_TOOL_OPTIONS", authGateway.javaToolOptions());
            String token = issueOidcToken(signingKey, issuer, tenant, subject, oidcPermissions);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port, log);
            selectWorkspaceContext(port, tenant, token, workspaceId);

            byte[] clipArtifactBytes = deterministicClipArtifactBytes();
            String clipArtifactSha256 = sha256(clipArtifactBytes);
            String clipArtifactId = uploadOwnedClipArtifact(port, tenant, principal, token, run,
                    clipArtifactBytes, clipArtifactSha256);
            String clipArtifactVersionId = storedArtifact(POSTGRES, tenant, principal, clipArtifactId).versionId();

            Path repoRoot = findMediaRepoRoot();
            Path liveBrowserScript = repoRoot.resolve(
                    "apps/media-experience-explorer/test/dev-project-timeline-live-browser.mjs");
            assertThat(Files.isRegularFile(liveBrowserScript)).isTrue();
            Path viteBinary = findViteBinary(repoRoot);
            Path playwrightModule = findPlaywrightModule(repoRoot);
            String viteVersion = packageVersion(viteBinary);
            assertThat(viteVersion).as("Vite must resolve to the source pin or recorded host fallback")
                    .isIn("7.3.1", "8.3.0");
            ProcessBuilder browserBuilder = new ProcessBuilder("node", liveBrowserScript.toString());
            browserBuilder.directory(repoRoot.toFile());
            browserBuilder.redirectError(ProcessBuilder.Redirect.appendTo(log.toFile()));
            browserBuilder.environment().put("MEDIA_DEV_PROJECT_TIMELINE_BROWSER_TENANT", tenant);
            browserBuilder.environment().put("MEDIA_DEV_PROJECT_TIMELINE_BROWSER_PRINCIPAL", principal);
            browserBuilder.environment().put("MEDIA_DEV_PROJECT_TIMELINE_BROWSER_ARTIFACT_ID", clipArtifactId);
            browserBuilder.environment().put("MEDIA_DEV_PROJECT_TIMELINE_BROWSER_ARTIFACT_SHA256", clipArtifactSha256);
            browserBuilder.environment().put("MEDIA_DEV_PROJECT_TIMELINE_BROWSER_ARTIFACT_VERSION_ID",
                    clipArtifactVersionId);
            browserBuilder.environment().put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(port));
            browserBuilder.environment().put("MEDIA_DEV_VITE_BINARY", viteBinary.toString());
            browserBuilder.environment().put("MEDIA_DEV_VITE_VERSION", viteVersion);
            browserBuilder.environment().put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwrightModule.toString());
            browserBuilder.environment().put("VITE_MEDIA_OIDC_ISSUER", issuer);
            browserBuilder.environment().put("VITE_MEDIA_OIDC_CLIENT_ID", "media-studio-j01");
            browser = browserBuilder.start();
            try (BufferedReader browserOutput = new BufferedReader(
                    new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8));
                    BufferedWriter browserInput = new BufferedWriter(
                            new OutputStreamWriter(browser.getOutputStream(), StandardCharsets.UTF_8))) {
                JsonNode sourceAuthorization = readBrowserEvent(
                        browser, browserOutput, "sourceAuthorizationNeeded", log);
                String authorizationProjectId = sourceAuthorization.path("projectId").asString();
                String authorizationTimelineId = sourceAuthorization.path("timelineId").asString();
                String authorizationHeadRevisionId = sourceAuthorization.path("expectedHeadRevisionId").asString();
                String authorizationTimelineVersionId = sourceAuthorization.path("timelineSemanticVersionId").asString();
                assertThat(authorizationProjectId).isNotBlank();
                assertThat(authorizationTimelineId).startsWith("browser-");
                assertThat(authorizationHeadRevisionId).isNotBlank();
                assertThat(authorizationTimelineVersionId).isNotBlank();
                assertThat(sourceAuthorization.path("artifactId").asString()).isEqualTo(clipArtifactId);
                assertThat(sourceAuthorization.path("artifactVersionId").asString())
                        .isEqualTo(clipArtifactVersionId);
                assertThat(sourceAuthorization.path("artifactSha256").asString()).isEqualTo(clipArtifactSha256);

                stopLauncher(launcher);
                launcher = null;
                String sourceProvenanceRef = "test-fixture:j01-synthetic-nonhuman-source:" + run;
                provisionTimelineSourceRights(environment, tenant, principal, workspaceId, clipArtifactId,
                        clipArtifactVersionId, clipArtifactSha256, sourceProvenanceRef, run);
                writeTimelineSourceUsePolicy(services.resolve("j01-source-use-policy.json"), environment, run,
                        tenant, principal, workspaceId, authorizationProjectId, authorizationHeadRevisionId,
                        authorizationTimelineId, authorizationTimelineVersionId, clipArtifactId,
                        clipArtifactVersionId, clipArtifactSha256, sourceProvenanceRef, "attach");
                launcher = startLauncher(classpath, environment, log);
                awaitReady(launcher, port, log);
                browserInput.write("source-authorized\n");
                browserInput.flush();

                JsonNode created = readBrowserEvent(browser, browserOutput, "created", log);
                String projectId = created.path("projectId").asString();
                String initialRevisionId = created.path("initialRevisionId").asString();
                String timelineId = created.path("timelineId").asString();
                String timelineRevisionId = created.path("timelineRevisionId").asString();
                String sceneRevisionId = created.path("sceneRevisionId").asString();
                String trackRevisionId = created.path("trackRevisionId").asString();
                String clipRevisionId = created.path("clipRevisionId").asString();
                String removeClipRevisionId = created.path("removeClipRevisionId").asString();
                String removeTrackRevisionId = created.path("removeTrackRevisionId").asString();
                String removeSceneRevisionId = created.path("removeSceneRevisionId").asString();
                String undoRevisionId = created.path("undoRevisionId").asString();
                String redoRevisionId = created.path("redoRevisionId").asString();
                String sceneId = created.path("sceneId").asString();
                String trackId = created.path("trackId").asString();
                assertThat(projectId).isNotBlank();
                assertThat(projectId).isEqualTo(authorizationProjectId);
                assertThat(initialRevisionId).isNotBlank();
                assertThat(timelineId).isEqualTo(authorizationTimelineId);
                assertThat(timelineRevisionId).isNotBlank();
                assertThat(sceneRevisionId).isNotBlank();
                assertThat(trackRevisionId).isNotBlank();
                assertThat(clipRevisionId).isNotBlank();
                assertThat(removeClipRevisionId).isNotBlank();
                assertThat(created.path("artifactId").asString()).isEqualTo(clipArtifactId);
                assertThat(created.path("artifactSha256").asString()).isEqualTo(clipArtifactSha256);
                assertThat(removeTrackRevisionId).isNotBlank();
                assertThat(removeSceneRevisionId).isNotBlank();
                assertThat(undoRevisionId).isNotBlank();
                assertThat(redoRevisionId).isEqualTo(timelineRevisionId);
                assertThat(sceneId).startsWith("scene-");
                assertThat(trackId).startsWith("track-");

                stopLauncher(launcher);
                launcher = null;
                launcher = startLauncher(classpath, environment, log);
                awaitReady(launcher, port, log);
                browserInput.write("host-restarted\n");
                browserInput.flush();

                JsonNode readback = readBrowserEvent(browser, browserOutput, "readback", log);
                assertThat(readback.path("projectId").asString()).isEqualTo(projectId);
                assertThat(readback.path("timelineRevisionId").asString()).isEqualTo(timelineRevisionId);
                assertThat(readback.path("removeTrackRevisionId").asString()).isEqualTo(removeTrackRevisionId);
                assertThat(readback.path("removeSceneRevisionId").asString()).isEqualTo(removeSceneRevisionId);
                assertThat(readback.path("undoRevisionId").asString()).isEqualTo(undoRevisionId);
                assertThat(readback.path("redoRevisionId").asString()).isEqualTo(redoRevisionId);
                assertThat(readback.path("timelineId").asString()).isEqualTo(timelineId);
                assertThat(readback.path("sceneId").asString()).isEqualTo(sceneId);
                assertThat(readback.path("trackId").asString()).isEqualTo(trackId);
                assertThat(readback.path("clipRevisionId").asString()).isEqualTo(clipRevisionId);
                assertThat(readback.path("removeClipRevisionId").asString()).isEqualTo(removeClipRevisionId);
                assertThat(readback.path("artifactId").asString()).isEqualTo(clipArtifactId);
                assertThat(readback.path("artifactSha256").asString()).isEqualTo(clipArtifactSha256);
                HttpResponse<String> reopenedHead = send(port, tenant, token, "GET",
                        "/dev/v1/projects/" + projectId, null);
                assertThat(reopenedHead.statusCode()).as(reopenedHead.body()).isEqualTo(200);
                JsonNode persistedHead = JSON.readTree(reopenedHead.body()).path("currentRevision");
                assertThat(persistedHead.path("revisionId").asString()).isEqualTo(redoRevisionId);
                assertThat(persistedHead.path("parentRevisionId").asString()).isEqualTo(undoRevisionId);
                assertThat(persistedHead.path("timelines").get(0).path("graph").path("scenes").isEmpty()).isTrue();
                assertThat(persistedHead.path("timelines").get(0).path("graph").path("tracks").isEmpty()).isTrue();
                HttpResponse<String> exactSceneRevision = send(port, tenant, token, "GET",
                        "/dev/v1/projects/" + projectId + "/revisions/" + sceneRevisionId, null);
                assertThat(exactSceneRevision.statusCode()).as(exactSceneRevision.body()).isEqualTo(200);
                assertThat(JSON.readTree(exactSceneRevision.body()).path("revision").path("timelines").get(0)
                        .path("graph").path("tracks").isEmpty()).isTrue();
                HttpResponse<String> exactTrackRevision = send(port, tenant, token, "GET",
                        "/dev/v1/projects/" + projectId + "/revisions/" + trackRevisionId, null);
                assertThat(exactTrackRevision.statusCode()).as(exactTrackRevision.body()).isEqualTo(200);
                JsonNode historicalTrack = JSON.readTree(exactTrackRevision.body()).path("revision");
                assertThat(historicalTrack.path("parentRevisionId").asString()).isEqualTo(sceneRevisionId);
                assertThat(historicalTrack.path("timelines").get(0).path("graph").path("tracks").get(0)
                        .path("trackId").asString()).isEqualTo(trackId);
                HttpResponse<String> exactClipRevision = send(port, tenant, token, "GET",
                        "/dev/v1/projects/" + projectId + "/revisions/" + clipRevisionId, null);
                assertThat(exactClipRevision.statusCode()).as(exactClipRevision.body()).isEqualTo(200);
                JsonNode historicalClip = JSON.readTree(exactClipRevision.body()).path("revision");
                assertThat(historicalClip.path("parentRevisionId").asString()).isEqualTo(trackRevisionId);
                JsonNode persistedClip = historicalClip.path("timelines").get(0).path("graph").path("clips").get(0);
                assertThat(persistedClip.path("source").path("artifactId").asString()).isEqualTo(clipArtifactId);
                assertThat(persistedClip.path("source").path("artifactVersionId").asString())
                        .isEqualTo(clipArtifactVersionId);
                assertThat(persistedClip.path("sourceIn").path("ticks").asString())
                        .isEqualTo("9007199254740993");
                assertThat(persistedClip.path("sourceIn").path("rateNumerator").asString()).isEqualTo("8000");
                assertThat(persistedClip.path("sourceIn").path("rateDenominator").asString()).isEqualTo("1");
                assertThat(persistedClip.path("sourceIn").path("clock").asString()).isEqualTo("SOURCE_PRESENTATION");
                assertThat(persistedClip.path("sourceOut").path("ticks").asString())
                        .isEqualTo("9007199254748993");
                assertThat(persistedClip.path("sourceOut").path("rateNumerator").asString()).isEqualTo("8000");
                assertThat(persistedClip.path("sourceOut").path("rateDenominator").asString()).isEqualTo("1");
                assertThat(persistedClip.path("sourceOut").path("clock").asString())
                        .isEqualTo("SOURCE_PRESENTATION");
                assertThat(persistedClip.path("storyStart").path("ticks").asString()).isEqualTo("0");
                assertThat(persistedClip.path("storyDuration").path("ticks").asString()).isEqualTo("24");
                HttpResponse<String> exactRemoveTrackRevision = send(port, tenant, token, "GET",
                        "/dev/v1/projects/" + projectId + "/revisions/" + removeTrackRevisionId, null);
                assertThat(exactRemoveTrackRevision.statusCode()).as(exactRemoveTrackRevision.body()).isEqualTo(200);
                JsonNode historicalRemoveTrack = JSON.readTree(exactRemoveTrackRevision.body()).path("revision");
                assertThat(historicalRemoveTrack.path("parentRevisionId").asString()).isEqualTo(removeClipRevisionId);
                assertThat(historicalRemoveTrack.path("timelines").get(0).path("graph").path("scenes").size())
                        .isEqualTo(1);
                assertThat(historicalRemoveTrack.path("timelines").get(0).path("graph").path("tracks").isEmpty())
                        .isTrue();
                HttpResponse<String> exactRemoveSceneRevision = send(port, tenant, token, "GET",
                        "/dev/v1/projects/" + projectId + "/revisions/" + removeSceneRevisionId, null);
                assertThat(exactRemoveSceneRevision.statusCode()).as(exactRemoveSceneRevision.body()).isEqualTo(200);
                JsonNode historicalRemoveScene = JSON.readTree(exactRemoveSceneRevision.body()).path("revision");
                assertThat(historicalRemoveScene.path("parentRevisionId").asString()).isEqualTo(removeTrackRevisionId);
                assertThat(historicalRemoveScene.path("timelines").get(0).path("graph").path("scenes").isEmpty())
                        .isTrue();
                HttpResponse<String> exactUndoRevision = send(port, tenant, token, "GET",
                        "/dev/v1/projects/" + projectId + "/revisions/" + undoRevisionId, null);
                assertThat(exactUndoRevision.statusCode()).as(exactUndoRevision.body()).isEqualTo(200);
                JsonNode historicalUndo = JSON.readTree(exactUndoRevision.body()).path("revision");
                assertThat(historicalUndo.path("parentRevisionId").asString()).isEqualTo(removeSceneRevisionId);
                assertThat(historicalUndo.path("timelines").get(0).path("graph").path("tracks").get(0)
                        .path("trackId").asString()).isEqualTo(trackId);
                HttpResponse<String> exactRedoRevision = send(port, tenant, token, "GET",
                        "/dev/v1/projects/" + projectId + "/revisions/" + redoRevisionId, null);
                assertThat(exactRedoRevision.statusCode()).as(exactRedoRevision.body()).isEqualTo(200);
                JsonNode historicalRedo = JSON.readTree(exactRedoRevision.body()).path("revision");
                assertThat(historicalRedo.path("parentRevisionId").asString()).isEqualTo(undoRevisionId);
                assertThat(historicalRedo.path("timelines").get(0).path("graph").path("scenes").isEmpty()).isTrue();
                assertThat(historicalRedo.path("timelines").get(0).path("graph").path("tracks").isEmpty()).isTrue();
                assertThat(browser.waitFor(90, TimeUnit.SECONDS))
                        .as("live Media Explorer browser interaction exit").isTrue();
                assertThat(browser.exitValue()).as("live browser must complete without errors; see " + log).isZero();
            }
        } finally {
            if (browser != null && browser.isAlive()) stopProcessTree(browser);
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            if (authGateway != null) authGateway.close();
            if (idp != null) idp.stop(0);
            dropSchema(schema);
            dropSchema(authSchema);
            deleteBucket(bucket);
            Files.deleteIfExists(log);
            if (Files.exists(services)) try (var paths = Files.walk(services)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
        }
    }

    @Test
    @Disabled("Requires a Shared upload-operation scope and immutable source-owner workspace readback; upload-backed project inspection is not currently authorized")
    void realExplorerUploadKeepsProductInspectionNotAdmittedAcrossLauncherRestart() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-artifact-browser-" + run;
        String principal = "media-dev-owner-" + run;
        String bucket = "media-dev-artifact-" + run;
        String schema = "media_dev_" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-artifact-services-");
        Path log = Files.createTempFile("media-dev-artifact-process-", ".log");
        Process launcher = null;
        Process browser = null;
        String artifactId = null;
        String expectedObjectReference = null;
        byte[] expectedBytes = deterministicBrowserUploadBytes();
        String expectedSha256 = sha256(expectedBytes);
        String expectedFileName = "dev-browser-source-" + run + ".wav";
        String expectedClassification = "INTERNAL";
        boolean journeyPassed = false;
        try {
            try (S3Client s3 = s3()) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = environment(bucket, port, schema, run);
            String token = issueDevToken(tenant, principal, true);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);

            HttpResponse<String> contextResponse = send(port, tenant, token, "GET", "/dev/v1/context", null);
            assertThat(contextResponse.statusCode()).as(contextResponse.body()).isEqualTo(200);
            JsonNode context = JSON.readTree(contextResponse.body());
            assertThat(context.path("capabilities").path("artifactUpload").asBoolean()).isTrue();
            assertThat(context.path("capabilities").path("artifactRead").asBoolean()).isTrue();

            Path repoRoot = findMediaRepoRoot();
            Path browserScript = repoRoot.resolve("integration-tests/src/test/resources/media-dev-artifact-intake-live-browser.mjs");
            assertThat(Files.isRegularFile(browserScript)).isTrue();
            Path viteBinary = findViteBinary(repoRoot);
            Path playwrightModule = findPlaywrightModule(repoRoot);
            String viteVersion = packageVersion(viteBinary);
            assertThat(viteVersion).as("Vite must resolve to the source pin or recorded host fallback")
                    .isIn("7.3.1", "8.3.0");
            ProcessBuilder browserBuilder = new ProcessBuilder("node", browserScript.toString());
            browserBuilder.directory(repoRoot.toFile());
            browserBuilder.redirectError(ProcessBuilder.Redirect.appendTo(log.toFile()));
            browserBuilder.environment().put("MEDIA_DEV_ARTIFACT_BROWSER_TOKEN", token);
            browserBuilder.environment().put("MEDIA_DEV_ARTIFACT_BROWSER_TENANT", tenant);
            browserBuilder.environment().put("MEDIA_DEV_ARTIFACT_BROWSER_PRINCIPAL", principal);
            browserBuilder.environment().put("MEDIA_DEV_ARTIFACT_PROXY_PORT", Integer.toString(port));
            browserBuilder.environment().put("MEDIA_DEV_VITE_BINARY", viteBinary.toString());
            browserBuilder.environment().put("MEDIA_DEV_VITE_VERSION", viteVersion);
            browserBuilder.environment().put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwrightModule.toString());
            browserBuilder.environment().put("MEDIA_DEV_ARTIFACT_FILE_NAME", expectedFileName);
            browserBuilder.environment().put("MEDIA_DEV_ARTIFACT_EXPECTED_SIZE", Integer.toString(expectedBytes.length));
            browserBuilder.environment().put("MEDIA_DEV_ARTIFACT_EXPECTED_SHA256", expectedSha256);
            browser = browserBuilder.start();

            try (BufferedReader browserOutput = new BufferedReader(
                    new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8));
                    BufferedWriter browserInput = new BufferedWriter(
                            new OutputStreamWriter(browser.getOutputStream(), StandardCharsets.UTF_8))) {
                JsonNode completed = readBrowserEvent(browser, browserOutput, "completed", log);
                artifactId = completed.path("artifactId").asString();
                assertThat(artifactId).isNotBlank();
                assertThat(completed.path("fileName").asString()).isEqualTo(expectedFileName);
                assertThat(completed.path("contentType").asString()).isEqualTo("audio/wav");
                assertThat(completed.path("sizeBytes").asLong()).isEqualTo(expectedBytes.length);
                assertThat(completed.path("sha256").asString()).isEqualTo(expectedSha256);
                assertThat(completed.path("classification").asString()).isEqualTo(expectedClassification);
                assertThat(completed.path("inspectionDisposition").asString()).isEqualTo("NOT_ADMITTED");

                stopLauncher(launcher);
                launcher = null;
                launcher = startLauncher(classpath, environment, log);
                awaitReady(launcher, port, log);
                browserInput.write("host-restarted\n");
                browserInput.flush();

                JsonNode reopened = readBrowserEvent(browser, browserOutput, "readback", log);
                assertThat(reopened.path("artifactId").asString()).isEqualTo(artifactId);
                assertThat(reopened.path("fileName").asString()).isEqualTo(expectedFileName);
                assertThat(reopened.path("sizeBytes").asLong()).isEqualTo(expectedBytes.length);
                assertThat(reopened.path("sha256").asString()).isEqualTo(expectedSha256);
                assertThat(reopened.path("inspectionDisposition").asString()).isEqualTo("NOT_ADMITTED");
                assertThat(browser.waitFor(90, TimeUnit.SECONDS))
                        .as("live Media Explorer artifact browser interaction exit").isTrue();
                assertThat(browser.exitValue()).as("live artifact browser must complete without errors; see " + log).isZero();
            }

            expectedObjectReference = assertArtifactRowAndObject(tenant, principal, artifactId, expectedFileName,
                    expectedClassification, expectedBytes, expectedSha256, null, bucket);
            assertThat(expectedObjectReference).startsWith("s3://" + bucket + "/");
            journeyPassed = true;
        } finally {
            if (browser != null && browser.isAlive()) stopProcessTree(browser);
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            dropSchema(schema);
            deleteBucket(bucket);
            if (journeyPassed) Files.deleteIfExists(log);
            else System.err.println("Live artifact browser failure log retained at " + log);
            if (Files.exists(services)) try (var paths = Files.walk(services)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
        }
    }

    @Test
    @Disabled("Requires a Shared upload-operation scope and immutable source-owner workspace readback; upload-backed timeline linking is not currently authorized")
    void realExplorerUploadsThenLinksExactArtifactVersionAcrossLauncherRestart() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-artifact-timeline-" + run;
        String principal = "media-dev-owner-" + run;
        String bucket = "media-dev-artifact-timeline-" + run;
        String schema = "media_dev_" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-artifact-timeline-services-");
        Path log = Files.createTempFile("media-dev-artifact-timeline-process-", ".log");
        Process launcher = null;
        Process artifactBrowser = null;
        Process timelineBrowser = null;
        byte[] expectedBytes = deterministicBrowserUploadBytes();
        String expectedSha256 = sha256(expectedBytes);
        String expectedFileName = "dev-artifact-timeline-source-" + run + ".wav";
        String expectedObjectReference = null;
        String artifactId = null;
        String artifactVersionId = null;
        boolean journeyPassed = false;
        try {
            try (S3Client s3 = s3()) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = environment(bucket, port, schema, run);
            String token = issueDevToken(tenant, principal, true);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);

            HttpResponse<String> contextResponse = send(port, tenant, token, "GET", "/dev/v1/context", null);
            assertThat(contextResponse.statusCode()).as(contextResponse.body()).isEqualTo(200);
            JsonNode context = JSON.readTree(contextResponse.body());
            assertThat(context.path("capabilities").path("artifactUpload").asBoolean()).isTrue();
            assertThat(context.path("capabilities").path("artifactRead").asBoolean()).isTrue();

            Path repoRoot = findMediaRepoRoot();
            Path artifactBrowserScript = repoRoot.resolve(
                    "integration-tests/src/test/resources/media-dev-artifact-intake-live-browser.mjs");
            Path timelineBrowserScript = repoRoot.resolve(
                    "apps/media-experience-explorer/test/dev-project-timeline-live-browser.mjs");
            assertThat(Files.isRegularFile(artifactBrowserScript)).isTrue();
            assertThat(Files.isRegularFile(timelineBrowserScript)).isTrue();
            Path viteBinary = findViteBinary(repoRoot);
            Path playwrightModule = findPlaywrightModule(repoRoot);
            String viteVersion = packageVersion(viteBinary);
            assertThat(viteVersion).as("Vite must resolve to the source pin or recorded host fallback")
                    .isIn("7.3.1", "8.3.0");

            ProcessBuilder artifactBrowserBuilder = new ProcessBuilder("node", artifactBrowserScript.toString());
            artifactBrowserBuilder.directory(repoRoot.toFile());
            artifactBrowserBuilder.redirectError(ProcessBuilder.Redirect.appendTo(log.toFile()));
            artifactBrowserBuilder.environment().put("MEDIA_DEV_ARTIFACT_BROWSER_TOKEN", token);
            artifactBrowserBuilder.environment().put("MEDIA_DEV_ARTIFACT_BROWSER_TENANT", tenant);
            artifactBrowserBuilder.environment().put("MEDIA_DEV_ARTIFACT_BROWSER_PRINCIPAL", principal);
            artifactBrowserBuilder.environment().put("MEDIA_DEV_ARTIFACT_PROXY_PORT", Integer.toString(port));
            artifactBrowserBuilder.environment().put("MEDIA_DEV_VITE_BINARY", viteBinary.toString());
            artifactBrowserBuilder.environment().put("MEDIA_DEV_VITE_VERSION", viteVersion);
            artifactBrowserBuilder.environment().put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwrightModule.toString());
            artifactBrowserBuilder.environment().put("MEDIA_DEV_ARTIFACT_FILE_NAME", expectedFileName);
            artifactBrowserBuilder.environment().put("MEDIA_DEV_ARTIFACT_EXPECTED_SIZE", Integer.toString(expectedBytes.length));
            artifactBrowserBuilder.environment().put("MEDIA_DEV_ARTIFACT_EXPECTED_SHA256", expectedSha256);
            artifactBrowser = artifactBrowserBuilder.start();

            try (BufferedReader browserOutput = new BufferedReader(
                    new InputStreamReader(artifactBrowser.getInputStream(), StandardCharsets.UTF_8));
                    BufferedWriter browserInput = new BufferedWriter(
                            new OutputStreamWriter(artifactBrowser.getOutputStream(), StandardCharsets.UTF_8))) {
                JsonNode completed = readBrowserEvent(artifactBrowser, browserOutput, "completed", log);
                artifactId = completed.path("artifactId").asString();
                artifactVersionId = storedArtifact(POSTGRES, tenant, principal, artifactId).versionId();
                assertThat(artifactId).isNotBlank();
                assertThat(completed.path("fileName").asString()).isEqualTo(expectedFileName);
                assertThat(completed.path("contentType").asString()).isEqualTo("audio/wav");
                assertThat(completed.path("sizeBytes").asLong()).isEqualTo(expectedBytes.length);
                assertThat(completed.path("sha256").asString()).isEqualTo(expectedSha256);
                assertThat(completed.path("classification").asString()).isEqualTo("INTERNAL");
                expectedObjectReference = assertArtifactRowAndObject(tenant, principal, artifactId, expectedFileName,
                        "INTERNAL", expectedBytes, expectedSha256, null, bucket);

                stopLauncher(launcher);
                launcher = null;
                launcher = startLauncher(classpath, environment, log);
                awaitReady(launcher, port);
                browserInput.write("host-restarted\n");
                browserInput.flush();

                JsonNode uploadReadback = readBrowserEvent(artifactBrowser, browserOutput, "readback", log);
                assertThat(uploadReadback.path("artifactId").asString()).isEqualTo(artifactId);
                assertThat(uploadReadback.path("fileName").asString()).isEqualTo(expectedFileName);
                assertThat(uploadReadback.path("sizeBytes").asLong()).isEqualTo(expectedBytes.length);
                assertThat(uploadReadback.path("sha256").asString()).isEqualTo(expectedSha256);
                assertThat(uploadReadback.has("objectReference"))
                        .as("the product upload view must not expose canonical storage inspection")
                        .isFalse();
                assertThat(artifactBrowser.waitFor(90, TimeUnit.SECONDS))
                        .as("live artifact intake browser must finish before the timeline browser starts").isTrue();
                assertThat(artifactBrowser.exitValue()).as("artifact browser must complete without errors; see " + log)
                        .isZero();
            }
            artifactBrowser = null;

            ProcessBuilder timelineBrowserBuilder = new ProcessBuilder("node", timelineBrowserScript.toString());
            timelineBrowserBuilder.directory(repoRoot.toFile());
            timelineBrowserBuilder.redirectError(ProcessBuilder.Redirect.appendTo(log.toFile()));
            timelineBrowserBuilder.environment().put("MEDIA_DEV_PROJECT_TIMELINE_BROWSER_TOKEN", token);
            timelineBrowserBuilder.environment().put("MEDIA_DEV_PROJECT_TIMELINE_BROWSER_TENANT", tenant);
            timelineBrowserBuilder.environment().put("MEDIA_DEV_PROJECT_TIMELINE_BROWSER_PRINCIPAL", principal);
            timelineBrowserBuilder.environment().put("MEDIA_DEV_PROJECT_TIMELINE_BROWSER_ARTIFACT_ID", artifactId);
            timelineBrowserBuilder.environment().put("MEDIA_DEV_PROJECT_TIMELINE_BROWSER_ARTIFACT_SHA256", expectedSha256);
            timelineBrowserBuilder.environment().put("MEDIA_DEV_PROJECT_TIMELINE_BROWSER_ARTIFACT_VERSION_ID",
                    artifactVersionId);
            timelineBrowserBuilder.environment().put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(port));
            timelineBrowserBuilder.environment().put("MEDIA_DEV_VITE_BINARY", viteBinary.toString());
            timelineBrowserBuilder.environment().put("MEDIA_DEV_VITE_VERSION", viteVersion);
            timelineBrowserBuilder.environment().put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwrightModule.toString());
            timelineBrowser = timelineBrowserBuilder.start();

            try (BufferedReader browserOutput = new BufferedReader(
                    new InputStreamReader(timelineBrowser.getInputStream(), StandardCharsets.UTF_8));
                    BufferedWriter browserInput = new BufferedWriter(
                            new OutputStreamWriter(timelineBrowser.getOutputStream(), StandardCharsets.UTF_8))) {
                JsonNode created = readBrowserEvent(timelineBrowser, browserOutput, "created", log);
                String projectId = created.path("projectId").asString();
                String timelineId = created.path("timelineId").asString();
                String clipRevisionId = created.path("clipRevisionId").asString();
                String trackRevisionId = created.path("trackRevisionId").asString();
                String timelineRevisionId = created.path("timelineRevisionId").asString();
                assertThat(projectId).isNotBlank();
                assertThat(timelineId).isNotBlank();
                assertThat(clipRevisionId).isNotBlank();
                assertThat(trackRevisionId).isNotBlank();
                assertThat(timelineRevisionId).isNotBlank();
                assertThat(created.path("artifactId").asString()).isEqualTo(artifactId);
                assertThat(created.path("artifactSha256").asString()).isEqualTo(expectedSha256);

                stopLauncher(launcher);
                launcher = null;
                launcher = startLauncher(classpath, environment, log);
                awaitReady(launcher, port);
                browserInput.write("host-restarted\n");
                browserInput.flush();

                JsonNode timelineReadback = readBrowserEvent(timelineBrowser, browserOutput, "readback", log);
                assertThat(timelineReadback.path("projectId").asString()).isEqualTo(projectId);
                assertThat(timelineReadback.path("timelineId").asString()).isEqualTo(timelineId);
                assertThat(timelineReadback.path("clipRevisionId").asString()).isEqualTo(clipRevisionId);
                assertThat(timelineReadback.path("timelineRevisionId").asString()).isEqualTo(timelineRevisionId);
                assertThat(timelineReadback.path("artifactId").asString()).isEqualTo(artifactId);
                assertThat(timelineReadback.path("artifactVersionId").asString()).isEqualTo(artifactVersionId);
                assertThat(timelineReadback.path("artifactSha256").asString()).isEqualTo(expectedSha256);

                HttpResponse<String> artifactResponse = send(port, tenant, token, "GET",
                        "/api/v1/artifacts/" + artifactId, null);
                assertThat(artifactResponse.statusCode()).as(artifactResponse.body()).isEqualTo(200);
                JsonNode durableArtifact = JSON.readTree(artifactResponse.body());
                assertThat(durableArtifact.path("artifactId").asString()).isEqualTo(artifactId);
                assertThat(durableArtifact.path("sha256").asString()).isEqualTo(expectedSha256);
                assertThat(durableArtifact.path("sizeBytes").asLong()).isEqualTo(expectedBytes.length);
                assertThat(durableArtifact.path("objectReference").asString()).isEqualTo(expectedObjectReference);

                HttpResponse<String> exactClipResponse = send(port, tenant, token, "GET",
                        "/dev/v1/projects/" + projectId + "/revisions/" + clipRevisionId, null);
                assertThat(exactClipResponse.statusCode()).as(exactClipResponse.body()).isEqualTo(200);
                JsonNode exactClipRevision = JSON.readTree(exactClipResponse.body()).path("revision");
                assertThat(exactClipRevision.path("revisionId").asString()).isEqualTo(clipRevisionId);
                assertThat(exactClipRevision.path("parentRevisionId").asString()).isEqualTo(trackRevisionId);
                JsonNode persistedClip = exactClipRevision.path("timelines").get(0).path("graph").path("clips").get(0);
                assertThat(persistedClip.path("source").path("artifactId").asString()).isEqualTo(artifactId);
                assertThat(persistedClip.path("source").path("artifactVersionId").asString())
                        .isEqualTo(artifactVersionId);
                assertThat(timelineBrowser.waitFor(90, TimeUnit.SECONDS))
                        .as("live project timeline browser interaction exit").isTrue();
                assertThat(timelineBrowser.exitValue()).as("timeline browser must complete without errors; see " + log)
                        .isZero();
            }
            timelineBrowser = null;

            assertArtifactRowAndObject(tenant, principal, artifactId, expectedFileName,
                    "INTERNAL", expectedBytes, expectedSha256,
                    java.util.Objects.requireNonNull(expectedObjectReference), bucket);
            journeyPassed = true;
        } finally {
            if (artifactBrowser != null && artifactBrowser.isAlive()) stopProcessTree(artifactBrowser);
            if (timelineBrowser != null && timelineBrowser.isAlive()) stopProcessTree(timelineBrowser);
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            dropSchema(schema);
            deleteBucket(bucket);
            if (journeyPassed) Files.deleteIfExists(log);
            else System.err.println("Live artifact-to-timeline browser failure log retained at " + log);
            if (Files.exists(services)) try (var paths = Files.walk(services)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
        }
    }

    @Test
    void realExplorerResumesUploadAfterReloadAndLauncherRestart() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-upload-recovery-" + run;
        String subject = "media-dev-owner-" + run;
        String bucket = "media-dev-recovery-" + run;
        String schema = "media_dev_" + run;
        String authSchema = "media_auth_" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-recovery-services-");
        Path log = Files.createTempFile("media-dev-recovery-process-", ".log");
        Process launcher = null;
        Process browser = null;
        HttpServer idp = null;
        MediaSharedAuthGatewayFixture authGateway = null;
        String token = null;
        String principal = null;
        String workspaceId = null;
        byte[] expectedBytes = deterministicBrowserUploadBytes();
        String expectedSha256 = sha256(expectedBytes);
        String expectedFileName = "dev-recovery-source-" + run + ".wav";
        boolean journeyPassed = false;
        try {
            try (S3Client s3 = s3()) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = environment(bucket, port, schema, run);
            RSAKey signingKey = new RSAKeyGenerator(2048).keyID("media-dev-recovery-" + run)
                    .algorithm(JWSAlgorithm.RS256).generate();
            idp = oidcJwksServer(signingKey);
            String issuer = "http://127.0.0.1:" + idp.getAddress().getPort() + "/issuer";
            String jwksUri = "http://127.0.0.1:" + idp.getAddress().getPort() + "/jwks";
            principal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject);
            workspaceId = MediaDevProjectTimelineRuntime.developmentWorkspaceId(tenant, principal);
            environment.put("MEDIA_OIDC_ISSUER", issuer);
            environment.put("MEDIA_OIDC_AUDIENCE", "ghatana-media");
            environment.put("MEDIA_OIDC_JWKS_URI", jwksUri);
            environment.put("MEDIA_OIDC_TENANT_CLAIM", "tenant_id");
            environment.put("MEDIA_OIDC_PERMISSION_CLAIMS", "permissions");
            environment.put("MEDIA_OIDC_CLOCK_SKEW_SECONDS", "0");
            environment.put("MEDIA_OIDC_REQUIRED", "true");
            environment.put("MEDIA_DEV_IDENTITY_ENABLED", "false");

            createSchema(authSchema);
            String authJdbcUrl = schemaJdbcUrl(authSchema);
            MediaSharedAuthGatewayFixture.migrate(
                    authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
            Instant membershipIssuedAt = Instant.now().minusSeconds(1);
            MediaSharedAuthGatewayFixture.insertMembershipRevision(
                    authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword(), tenant, principal, workspaceId,
                    UUID.randomUUID().toString(), 1, "ACTIVE", membershipIssuedAt,
                    membershipIssuedAt.plusSeconds(900), null, Set.of(
                            "media.operation-slice.list-projects.v1",
                            "media.operation-slice.begin-upload.v1",
                            "media.operation-slice.append-upload-chunk.v1",
                            "media.operation-slice.complete-upload.v1"));
            Path sharedWork = services.resolve("shared-auth");
            authGateway = MediaSharedAuthGatewayFixture.start(sharedWork, authJdbcUrl,
                    POSTGRES.getUsername(), POSTGRES.getPassword(), freePort(), issuer, jwksUri,
                    "ghatana-media", "workspace-membership");
            environment.put("AUTH_GATEWAY_URL", authGateway.baseUrl());
            environment.put("JAVA_TOOL_OPTIONS", authGateway.javaToolOptions());
            token = issueOidcToken(signingKey, issuer, tenant, subject,
                    List.of("media:project:dev:read", "media:artifact:create", "media:artifact:read",
                            "media:artifact:write"), 300, "media-dev-artifact-recovery-browser-test");
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port, log);
            selectWorkspaceContext(port, tenant, token, workspaceId);

            Path repoRoot = findMediaRepoRoot();
            Path browserScript = repoRoot.resolve(
                    "integration-tests/src/test/resources/media-dev-artifact-upload-recovery-live-browser.mjs");
            assertThat(Files.isRegularFile(browserScript)).isTrue();
            Path viteBinary = findViteBinary(repoRoot);
            Path playwrightModule = findPlaywrightModule(repoRoot);
            int browserPort;
            try (var browserSocket = new java.net.ServerSocket(0)) { browserPort = browserSocket.getLocalPort(); }
            String viteVersion = packageVersion(viteBinary);
            assertThat(viteVersion).as("Vite must resolve to the source pin or recorded host fallback")
                    .isIn("7.3.1", "8.3.0");
            ProcessBuilder browserBuilder = new ProcessBuilder("node", browserScript.toString());
            browserBuilder.directory(repoRoot.toFile());
            browserBuilder.redirectError(ProcessBuilder.Redirect.appendTo(log.toFile()));
            browserBuilder.environment().put("MEDIA_DEV_RECOVERY_BROWSER_TOKEN", token);
            browserBuilder.environment().put("MEDIA_DEV_RECOVERY_BROWSER_TENANT", tenant);
            browserBuilder.environment().put("MEDIA_DEV_RECOVERY_BROWSER_PRINCIPAL", principal);
            browserBuilder.environment().put("MEDIA_DEV_RECOVERY_BROWSER_OIDC_ISSUER", issuer);
            browserBuilder.environment().put("MEDIA_DEV_RECOVERY_PROXY_PORT", Integer.toString(port));
            browserBuilder.environment().put("MEDIA_DEV_RECOVERY_VITE_PORT", Integer.toString(browserPort));
            browserBuilder.environment().put("MEDIA_DEV_VITE_BINARY", viteBinary.toString());
            browserBuilder.environment().put("MEDIA_DEV_VITE_VERSION", viteVersion);
            browserBuilder.environment().put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwrightModule.toString());
            browserBuilder.environment().put("MEDIA_DEV_RECOVERY_FILE_NAME", expectedFileName);
            browserBuilder.environment().put("MEDIA_DEV_RECOVERY_EXPECTED_SIZE", Integer.toString(expectedBytes.length));
            browserBuilder.environment().put("MEDIA_DEV_RECOVERY_EXPECTED_SHA256", expectedSha256);
            browser = browserBuilder.start();

            try (BufferedReader browserOutput = new BufferedReader(
                    new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8));
                    BufferedWriter browserInput = new BufferedWriter(
                            new OutputStreamWriter(browser.getOutputStream(), StandardCharsets.UTF_8))) {
                JsonNode partial = readRecoveryBrowserEvent(browser, browserOutput, "partial", log, token);
                String uploadId = partial.path("uploadId").asString();
                assertThat(uploadId).isNotBlank();
                assertThat(partial.path("firstAcknowledgedBytes").asLong()).isEqualTo(4L * 1024 * 1024);
                assertThat(partial.path("lostAckStatus").asInt()).isEqualTo(200);
                assertThat(partial.path("bytesReceived").asLong()).isEqualTo(8L * 1024 * 1024);
                assertThat(partial.path("nextChunkIndex").asInt()).isEqualTo(2);
                assertThat(partial.path("lostAckBytesReceived").asLong()).isEqualTo(8L * 1024 * 1024);
                assertThat(partial.path("lostAckNextChunkIndex").asInt()).isEqualTo(2);
                assertThat(partial.path("sha256").asString()).isEqualTo(expectedSha256);
                assertThat(partial.path("fileName").asString()).isEqualTo(expectedFileName);
                assertThat(partial.path("tenantId").asString()).isEqualTo(tenant);
                assertThat(partial.path("principalId").asString()).isEqualTo(principal);
                assertThat(partial.path("classification").asString()).isEqualTo("INTERNAL");
                assertThat(Duration.parse(partial.path("retention").asString())).isEqualTo(Duration.ofDays(30));

                stopLauncher(launcher);
                launcher = null;
                launcher = startLauncher(classpath, environment, log);
                awaitReady(launcher, port);
                browserInput.write("host-restarted\n");
                browserInput.flush();

                JsonNode completed = readRecoveryBrowserEvent(browser, browserOutput, "completed", log, token);
                String artifactId = completed.path("artifactId").asString();
                assertThat(artifactId).isNotBlank();
                assertThat(completed.path("uploadId").asString()).isEqualTo(uploadId);
                assertThat(completed.path("fileName").asString()).isEqualTo(expectedFileName);
                assertThat(completed.path("contentType").asString()).isEqualTo("audio/wav");
                assertThat(completed.path("sizeBytes").asLong()).isEqualTo(expectedBytes.length);
                assertThat(completed.path("sha256").asString()).isEqualTo(expectedSha256);
                assertThat(completed.path("classification").asString()).isEqualTo("INTERNAL");
                assertThat(browser.waitFor(90, TimeUnit.SECONDS))
                        .as("live Media Explorer upload recovery interaction exit").isTrue();
                assertThat(browser.exitValue()).as("live recovery browser must complete without errors; see " + log)
                        .isZero();

                assertArtifactRowAndObject(tenant, principal, artifactId, expectedFileName,
                        "INTERNAL", expectedBytes, expectedSha256, null, bucket);
                ArtifactOwnerReadback ownerReadback = artifactOwnerReadback(tenant, principal, artifactId);
                assertThat(ownerReadback.versionId()).isNotBlank();
                assertThat(ownerReadback.workspaceId())
                        .as("immutable PostgreSQL artifact owner attribution")
                        .isEqualTo(workspaceId);
                assertThat(authGateway.membershipResolveCount())
                        .as("begin, append, and complete must resolve current Shared producer membership")
                        .isGreaterThanOrEqualTo(4);
                journeyPassed = true;
            }
        } finally {
            try {
                if (browser != null && browser.isAlive()) stopProcessTree(browser);
                if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            } finally {
                if (browser != null && browser.isAlive()) browser.destroyForcibly();
                if (launcher != null && launcher.isAlive()) launcher.destroyForcibly();
                if (authGateway != null) authGateway.close();
                if (idp != null) idp.stop(0);
                dropSchema(schema);
                dropSchema(authSchema);
                deleteBucket(bucket);
                if (journeyPassed) Files.deleteIfExists(log);
                else {
                    try {
                        String contents = Files.readString(log);
                        if (token != null && !token.isBlank()) contents = contents.replace(token, "[redacted-token]");
                        Files.writeString(log, contents, StandardCharsets.UTF_8);
                        if (token != null && !token.isBlank() && Files.readString(log).contains(token)) {
                            Files.deleteIfExists(log);
                            if (Files.exists(log)) throw new AssertionError("Unable to remove an unredacted recovery failure log");
                        }
                        if (Files.exists(log)) System.err.println("Sanitized live artifact recovery failure log retained at " + log);
                    } catch (Exception sanitizationFailure) {
                        Files.deleteIfExists(log);
                        if (Files.exists(log)) throw new AssertionError("Unable to safely remove recovery failure log", sanitizationFailure);
                    }
                }
                if (Files.exists(services)) try (var paths = Files.walk(services)) {
                    paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                        try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                    });
                }
            }
        }
    }

    private static JsonNode readBrowserEvent(Process browser, BufferedReader output, String expectedEvent, Path log)
            throws Exception {
        FutureTask<String> lineTask = new FutureTask<>(output::readLine);
        Thread reader = new Thread(lineTask, "media-dev-live-browser-output");
        reader.setDaemon(true);
        reader.start();
        String line;
        try {
            line = lineTask.get(130, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException timeout) {
            stopProcessTree(browser);
            String processState = browser.isAlive() ? "still-running" : "exit=" + browser.exitValue();
            String diagnostics = sanitizedBrowserLog(log);
            throw new AssertionError("Timed out waiting for browser event " + expectedEvent
                    + "; process=" + processState + "; sanitized diagnostics=" + diagnostics, timeout);
        }
        if (line == null) {
            boolean processWasAliveAtEof = browser.isAlive();
            if (processWasAliveAtEof) {
                stopProcessTree(browser);
                browser.waitFor(1, TimeUnit.SECONDS);
            }
            String processState = browser.isAlive() ? "still-running-after-cleanup"
                    : "exited-early(exit=" + browser.exitValue() + ")";
            String diagnostics = sanitizedBrowserLog(log);
            throw new AssertionError("Browser stdout closed before event " + expectedEvent
                    + "; process-at-EOF=" + (processWasAliveAtEof ? "alive" : "already-exited")
                    + "; process-after-cleanup=" + processState + "; sanitized diagnostics=" + diagnostics);
        }
        JsonNode event = JSON.readTree(line);
        assertThat(event.path("event").asString()).isEqualTo(expectedEvent);
        return event;
    }

    private static String sanitizedBrowserLog(Path log) {
        if (!Files.isRegularFile(log)) return "<browser log unavailable>";
        try {
            List<String> lines = Files.readAllLines(log);
            List<String> diagnostics = lines.stream()
                    .filter(line -> line.matches(".*(?i)(ERROR|FATAL|Exception|Caused by:|AssertionError|Timeout|locator\\.|waiting for|failed|ERR_|dev-project-timeline-live-browser).*"))
                    .map(MediaDevProjectTimelineRestartIT::redactStartupDiagnostic)
                    .toList();
            return diagnostics.stream().skip(Math.max(0, diagnostics.size() - 12L))
                    .reduce((left, right) -> left + System.lineSeparator() + right)
                    .orElse("no browser error diagnostics");
        } catch (IOException ignored) {
            return "<browser log could not be read>";
        }
    }

    private static JsonNode readRecoveryBrowserEvent(
            Process browser, BufferedReader output, String expectedEvent, Path log, String token) throws Exception {
        FutureTask<String> lineTask = new FutureTask<>(output::readLine);
        Thread reader = new Thread(lineTask, "media-dev-upload-recovery-browser-output");
        reader.setDaemon(true);
        reader.start();
        String line;
        try {
            line = lineTask.get(130, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException timeout) {
            stopProcessTree(browser);
            String processState = browser.isAlive() ? "still-running" : "exit=" + browser.exitValue();
            throw new AssertionError("Timed out waiting for browser event " + expectedEvent
                    + "; process=" + processState + "; sanitized log=" + sanitizedRecoveryLog(log, token), timeout);
        }
        String processState = browser.isAlive() ? "still-running" : "exit=" + browser.exitValue();
        assertThat(line).as("recovery browser event " + expectedEvent + "; process=" + processState
                + "; sanitized log=" + sanitizedRecoveryLog(log, token)).isNotNull();
        String safeLine = token == null || token.isBlank() ? line : line.replace(token, "[redacted-token]");
        JsonNode event = JSON.readTree(safeLine);
        assertThat(event.path("event").asString()).isEqualTo(expectedEvent);
        return event;
    }

    private static String sanitizedRecoveryLog(Path log, String token) {
        try {
            String contents = Files.exists(log) ? Files.readString(log) : "<no browser log>";
            if (token != null && !token.isBlank()) contents = contents.replace(token, "[redacted-token]");
            contents = contents.lines()
                    .map(line -> line.startsWith("Picked up JAVA_TOOL_OPTIONS:")
                            ? "[redacted JVM options]"
                            : line.replaceAll("(?i)(trustStorePassword=)[^\\s]+", "$1[redacted]"))
                    .collect(java.util.stream.Collectors.joining(System.lineSeparator()));
            if (token != null && !token.isBlank() && contents.contains(token)) {
                return "<log omitted because token redaction could not be verified>";
            }
            return contents;
        } catch (Exception readFailure) {
            return "<recovery log unavailable>";
        }
    }

    private static void stopProcessTree(Process process) throws InterruptedException {
        if (process == null) return;
        var descendants = process.toHandle().descendants().toList();
        for (int index = descendants.size() - 1; index >= 0; index--) {
            descendants.get(index).destroy();
        }
        process.destroy();
        if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        for (ProcessHandle descendant : descendants) {
            if (!descendant.isAlive()) continue;
            descendant.destroyForcibly();
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) break;
            try {
                descendant.onExit().get(remaining, TimeUnit.NANOSECONDS);
            } catch (java.util.concurrent.TimeoutException ignored) {
                break;
            } catch (java.util.concurrent.ExecutionException ignored) {
                // The descendant already exited; continue cleaning up siblings.
            }
        }
    }

    private static Path findMediaRepoRoot() {
        Path repoRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (!Files.isRegularFile(repoRoot.resolve("scripts/media-dev-identity-token.mjs"))) {
            repoRoot = repoRoot.getParent();
            if (repoRoot == null) throw new AssertionError("Could not locate the Media repository root");
        }
        return repoRoot;
    }

    private static Path findViteBinary(Path repoRoot) throws Exception {
        Path local = repoRoot.resolve("apps/media-experience-explorer/node_modules/vite/bin/vite.js");
        if (Files.isRegularFile(local)) {
            assertThat(packageVersion(local)).as("workspace Vite pin").isEqualTo("7.3.1");
            return local;
        }
        Path localPnpm = findPnpmPackageBinary(repoRoot, "vite@7.3.1", "vite/bin/vite.js");
        if (localPnpm != null) {
            assertThat(packageVersion(localPnpm)).as("workspace Vite pin").isEqualTo("7.3.1");
            return localPnpm;
        }
        Path globalRoot = globalNodeModules();
        Path globalVite = globalRoot.resolve("vitest/node_modules/vite/bin/vite.js");
        assertThat(Files.isRegularFile(globalVite))
                .as("Vite 8.3.0 from the documented global Vitest toolchain is required when the workspace link is absent")
                .isTrue();
        assertThat(packageVersion(globalVite)).as("documented host Vite fallback pin").isEqualTo("8.3.0");
        return globalVite;
    }

    private static Path findPlaywrightModule(Path repoRoot) throws Exception {
        Path local = repoRoot.resolve("node_modules/playwright/index.mjs");
        if (Files.isRegularFile(local)) return local;
        Path appLocal = repoRoot.resolve("apps/media-experience-explorer/node_modules/playwright/index.mjs");
        if (Files.isRegularFile(appLocal)) return appLocal;
        Path localPnpm = findPnpmPackageBinary(repoRoot, "playwright@1.63.0", "playwright/index.mjs");
        if (localPnpm != null) return localPnpm;
        Path global = globalNodeModules().resolve("@playwright/test/index.mjs");
        assertThat(Files.isRegularFile(global))
                .as("Playwright 1.63.0 global runner is required when the workspace package link is absent").isTrue();
        return global;
    }

    private static Path findPnpmPackageBinary(Path repoRoot, String packagePrefix, String relativeBinary)
            throws Exception {
        Path pnpmStore = repoRoot.resolve("node_modules/.pnpm");
        if (!Files.isDirectory(pnpmStore)) return null;
        try (var entries = Files.list(pnpmStore)) {
            return entries.filter(path -> path.getFileName().toString().startsWith(packagePrefix))
                    .map(path -> path.resolve("node_modules").resolve(relativeBinary))
                    .filter(Files::isRegularFile)
                    .findFirst().orElse(null);
        }
    }

    private static String packageVersion(Path executable) throws Exception {
        Path resolved = executable.toRealPath();
        Path packageJson = resolved.getParent().getParent().resolve("package.json");
        return JSON.readTree(Files.readString(packageJson)).path("version").asString();
    }

    private static Path globalNodeModules() throws Exception {
        Process npm = new ProcessBuilder("npm", "root", "-g").redirectErrorStream(true).start();
        byte[] output = npm.getInputStream().readAllBytes();
        assertThat(npm.waitFor(10, TimeUnit.SECONDS)).as("npm root -g must finish").isTrue();
        assertThat(npm.exitValue()).as("npm root -g output: " + new String(output, StandardCharsets.UTF_8)).isZero();
        return Path.of(new String(output, StandardCharsets.UTF_8).trim());
    }

    private static String issueDevToken(String tenant, String principal) throws Exception {
        return issueDevToken(tenant, principal, false);
    }

    private static String issueDevToken(String tenant, String principal, boolean artifactCapabilities) throws Exception {
        Path repoRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (!Files.isRegularFile(repoRoot.resolve("scripts/media-dev-identity-token.mjs"))) {
            repoRoot = repoRoot.getParent();
            if (repoRoot == null) throw new AssertionError("Could not locate the Media DEV_ONLY token issuer");
        }
        ProcessBuilder builder = new ProcessBuilder("node", "scripts/media-dev-identity-token.mjs",
                "--tenant", tenant, "--subject", principal,
                "--permission", "media:project:dev:create",
                "--permission", "media:project:dev:read",
                "--permission", "media:project:dev:write",
                "--expires-in", "300");
        if (artifactCapabilities) {
            builder.command().add("--permission"); builder.command().add("media:artifact:create");
            builder.command().add("--permission"); builder.command().add("media:artifact:write");
            builder.command().add("--permission"); builder.command().add("media:artifact:read");
        }
        builder.directory(repoRoot.toFile());
        builder.redirectErrorStream(true);
        builder.environment().put("MEDIA_PROFILE", "dev");
        builder.environment().put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        builder.environment().put("MEDIA_DEV_IDENTITY_ENABLED", "true");
        builder.environment().put("MEDIA_DEV_JWT_HMAC_SECRET", DEV_SECRET);
        Process issuer = builder.start();
        byte[] outputBytes = issuer.getInputStream().readAllBytes();
        if (!issuer.waitFor(10, TimeUnit.SECONDS)) {
            issuer.destroyForcibly();
            throw new AssertionError("DEV_ONLY issuer did not exit");
        }
        String output = new String(outputBytes, StandardCharsets.US_ASCII).trim();
        assertThat(issuer.exitValue()).as("DEV_ONLY issuer output: " + output).isZero();
        return output;
    }

    private static Map<String, String> environment(String bucket, int port, String schema, String run) {
        Map<String, String> env = new HashMap<>();
        env.put("MEDIA_RUNTIME_ENABLED", "true");
        env.put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        env.put("MEDIA_PROFILE", "dev");
        env.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
        env.put("MEDIA_DEV_IDENTITY_ENABLED", "true");
        env.put("MEDIA_DEV_JWT_HMAC_SECRET", DEV_SECRET);
        env.put("MEDIA_HTTP_PORT", Integer.toString(port));
        env.put("MEDIA_LOCAL_PROVIDER_ENABLED", "true");
        env.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        env.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        env.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_LAUNCHER_DB_PASSWORD");
        env.put("MEDIA_LAUNCHER_DB_PASSWORD", POSTGRES.getPassword());
        env.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        env.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        env.put("MEDIA_S3_BUCKET", bucket);
        env.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpointOverride(S3).toString());
        env.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        env.put("MEDIA_S3_PATH_STYLE", "true");
        env.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
        env.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_LAUNCHER_ACCESS");
        env.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_LAUNCHER_SECRET");
        env.put("MEDIA_LAUNCHER_ACCESS", LOCALSTACK.getAccessKey());
        env.put("MEDIA_LAUNCHER_SECRET", LOCALSTACK.getSecretKey());
        env.put("MEDIA_LIFECYCLE_FEED_TOKEN_KEY_REFERENCE", "secret:env:MEDIA_PROJECT_TIMELINE_FEED_TOKEN_KEY");
        env.put("MEDIA_PROJECT_TIMELINE_FEED_TOKEN_KEY", "media-project-timeline-feed-token-key-" + run);
        env.put("MEDIA_LIFECYCLE_REDACTION_KEY_REFERENCE", "secret:env:MEDIA_PROJECT_TIMELINE_REDACTION_KEY");
        env.put("MEDIA_PROJECT_TIMELINE_REDACTION_KEY", "media-project-timeline-redaction-key-" + run);
        env.put("MEDIA_PROJECT_TIMELINE_DEV_ENABLED", "true");
        env.put("MEDIA_PROJECT_TIMELINE_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        env.put("MEDIA_PROJECT_TIMELINE_SCHEMA", schema);
        env.put("MEDIA_PROJECT_TIMELINE_POSTGRES_USER", POSTGRES.getUsername());
        env.put("MEDIA_PROJECT_TIMELINE_POSTGRES_PASSWORD_REFERENCE",
                "secret:env:MEDIA_PROJECT_TIMELINE_DB_PASSWORD");
        env.put("MEDIA_PROJECT_TIMELINE_DB_PASSWORD", POSTGRES.getPassword());
        return env;
    }

    private static void installDescriptors(Path root) throws Exception {
        Path services = root.resolve("META-INF/services");
        Files.createDirectories(services);
        Files.writeString(services.resolve("com.ghatana.governance.PolicyEngine"),
                MediaLauncherProcessFixtures.Policy.class.getName() + "\n");
        Files.writeString(services.resolve(
                "com.ghatana.media.runtime.MediaRuntimeContracts$MediaProcessingProvider"),
                MediaLauncherProcessFixtures.Stt.class.getName() + "\n");
    }

    private static S3Client s3() {
        return S3Client.builder().endpointOverride(LOCALSTACK.getEndpointOverride(S3))
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build();
    }

    private static Process startLauncher(String classpath, Map<String, String> env, Path log) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder builder = new ProcessBuilder(java, "-cp", classpath,
                "com.ghatana.media.integration.MediaLauncherProcessFixtures");
        builder.environment().putAll(env);
        builder.redirectErrorStream(true);
        builder.redirectOutput(log.toFile());
        return builder.start();
    }

    private static void awaitReady(Process process, int port) throws Exception {
        awaitReady(process, port, null);
    }

    private static void awaitReady(Process process, int port, Path launcherLog) throws Exception {
        long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) {
                throw new AssertionError("MediaLauncher exited: " + process.exitValue()
                        + startupFailureDetails(launcherLog));
            }
            try {
                HttpResponse<String> response = HttpClient.newHttpClient().send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health/ready"))
                                .GET().build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) return;
            } catch (java.io.IOException ignored) { }
            Thread.sleep(200);
        }
        throw new AssertionError("MediaLauncher did not become ready");
    }

    private static String startupFailureDetails(Path launcherLog) {
        if (launcherLog == null || !Files.isRegularFile(launcherLog)) return "; launcher log unavailable";
        try {
            List<String> lines = Files.readAllLines(launcherLog);
            List<String> diagnostics = lines.stream()
                    .filter(line -> line.matches(".*(?i)(\\bERROR\\b|\\bFATAL\\b|Exception|Caused by:|\\bfailed\\b).*"))
                    .toList();
            if (diagnostics.isEmpty()) diagnostics = lines.subList(Math.max(0, lines.size() - 8), lines.size());
            String summary = diagnostics.stream().skip(Math.max(0, diagnostics.size() - 12L))
                    .map(MediaDevProjectTimelineRestartIT::redactStartupDiagnostic)
                    .reduce((left, right) -> left + System.lineSeparator() + right).orElse("no launcher output");
            return "; launcher startup diagnostics:" + System.lineSeparator() + summary;
        } catch (IOException ignored) {
            return "; launcher log could not be read";
        }
    }

    private static String redactStartupDiagnostic(String line) {
        return line.replaceAll("(?i)(\\\"?(?:password|secret|token|authorization|client_secret)\\\"?\\s*[:=]\\s*\\\"?)[^\\s,;\\\"}]+", "$1[redacted]")
                .replaceAll("\\b[A-Za-z0-9_-]{24,}\\.[A-Za-z0-9_-]{12,}\\.[A-Za-z0-9_-]{24,}\\b", "[jwt-redacted]");
    }

    private static HttpResponse<String> send(int port, String tenant, String token,
            String method, String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenant);
        if (body != null) request.header("Content-Type", "application/json");
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertProjectAccessDeniedWithoutDisclosure(HttpResponse<String> response,
            String projectId, String initialRevisionId, String currentRevisionId, String title) throws Exception {
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.path("error").path("code").asString())
                .isIn("PROJECT_ACCESS_DENIED", "PROJECT_NOT_FOUND");
        assertThat(response.body()).doesNotContain(projectId, initialRevisionId, currentRevisionId, title);
        assertThat(body.has("project")).isFalse();
        assertThat(body.has("currentRevision")).isFalse();
        assertThat(body.has("initialRevision")).isFalse();
    }

    private static void stopLauncher(Process process) throws Exception {
        process.destroy();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    static HttpServer oidcJwksServer(RSAKey key) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] document = new JWKSet(List.of(key.toPublicJWK())).toString().getBytes(StandardCharsets.UTF_8);
        server.createContext("/jwks", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, document.length);
            try (OutputStream output = exchange.getResponseBody()) { output.write(document); }
        });
        server.start();
        return server;
    }

    private record PendingBrowserAuthorization(String challenge, String redirectUri, String clientId) { }

    private static HttpServer oidcBrowserProviderServer(
            RSAKey key, String tenant, String subject, String clientId, String allowedOrigin,
            List<String> permissions) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String issuer = "http://127.0.0.1:" + server.getAddress().getPort() + "/issuer";
        String expectedRedirectUri = allowedOrigin + "/dev-project-timeline.html";
        byte[] jwks = new JWKSet(List.of(key.toPublicJWK())).toString().getBytes(StandardCharsets.UTF_8);
        Map<String, PendingBrowserAuthorization> codes = new ConcurrentHashMap<>();

        server.createContext("/issuer/.well-known/openid-configuration", exchange -> {
            setOidcCorsHeaders(exchange, allowedOrigin);
            if (!"GET".equals(exchange.getRequestMethod())) {
                sendOidcStatus(exchange, 405);
                return;
            }
            sendOidcJson(exchange, 200, Map.of(
                    "issuer", issuer,
                    "authorization_endpoint", issuer + "/authorize",
                    "token_endpoint", issuer + "/token",
                    "jwks_uri", "http://127.0.0.1:" + server.getAddress().getPort() + "/jwks",
                    "response_types_supported", List.of("code"),
                    "subject_types_supported", List.of("public"),
                    "id_token_signing_alg_values_supported", List.of("RS256")));
        });
        server.createContext("/issuer/authorize", exchange -> {
            if (!"GET".equals(exchange.getRequestMethod())) {
                sendOidcStatus(exchange, 405);
                return;
            }
            Map<String, String> request = decodeOidcForm(exchange.getRequestURI().getRawQuery());
            String redirectUri = request.getOrDefault("redirect_uri", "");
            String state = request.getOrDefault("state", "");
            String challenge = request.getOrDefault("code_challenge", "");
            if (!"code".equals(request.get("response_type"))
                    || !clientId.equals(request.get("client_id"))
                    || !expectedRedirectUri.equals(redirectUri)
                    || !"S256".equals(request.get("code_challenge_method"))
                    || !challenge.matches("[A-Za-z0-9_-]{43}") || state.isBlank()) {
                sendOidcStatus(exchange, 400);
                return;
            }
            String code = UUID.randomUUID().toString();
            codes.put(code, new PendingBrowserAuthorization(challenge, redirectUri, clientId));
            String callback = redirectUri + "?code=" + URLEncoder.encode(code, StandardCharsets.UTF_8)
                    + "&state=" + URLEncoder.encode(state, StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("Location", callback);
            sendOidcStatus(exchange, 302);
        });
        server.createContext("/issuer/token", exchange -> {
            setOidcCorsHeaders(exchange, allowedOrigin);
            if ("OPTIONS".equals(exchange.getRequestMethod())) {
                sendOidcStatus(exchange, 204);
                return;
            }
            if (!"POST".equals(exchange.getRequestMethod())) {
                sendOidcStatus(exchange, 405);
                return;
            }
            Map<String, String> request = decodeOidcForm(new String(
                    exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String code = request.getOrDefault("code", "");
            PendingBrowserAuthorization pending = codes.remove(code);
            String verifier = request.getOrDefault("code_verifier", "");
            String challenge;
            try {
                challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                        MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
            } catch (Exception digestFailure) {
                sendOidcStatus(exchange, 500);
                return;
            }
            boolean pkceMatches = MessageDigest.isEqual(
                    challenge.getBytes(StandardCharsets.US_ASCII),
                    (pending == null ? "" : pending.challenge()).getBytes(StandardCharsets.US_ASCII));
            if (!"authorization_code".equals(request.get("grant_type"))
                    || !clientId.equals(request.get("client_id"))
                    || pending == null || !pending.redirectUri().equals(request.get("redirect_uri"))
                    || !pending.clientId().equals(request.get("client_id"))
                    || !pkceMatches) {
                sendOidcJson(exchange, 400, Map.of("error", "invalid_grant"));
                return;
            }
            try {
                sendOidcJson(exchange, 200, Map.of(
                        "access_token", issueOidcToken(key, issuer, tenant, subject, permissions),
                        "token_type", "Bearer",
                        "expires_in", 300));
            } catch (Exception tokenFailure) {
                sendOidcStatus(exchange, 500);
            }
        });
        server.createContext("/jwks", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, jwks.length);
            try (OutputStream output = exchange.getResponseBody()) { output.write(jwks); }
        });
        server.start();
        return server;
    }

    private static void setOidcCorsHeaders(HttpExchange exchange, String allowedOrigin) {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", allowedOrigin);
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("Vary", "Origin");
    }

    private static Map<String, String> decodeOidcForm(String encoded) {
        if (encoded == null || encoded.isEmpty()) return Map.of();
        Map<String, String> values = new HashMap<>();
        for (String part : encoded.split("&")) {
            String[] pair = part.split("=", 2);
            String name = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            String value = pair.length == 1 ? "" : URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
            values.put(name, value);
        }
        return values;
    }

    private static void sendOidcJson(HttpExchange exchange, int status, Map<String, ?> body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) { output.write(bytes); }
    }

    private static void sendOidcStatus(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }

    static int freePort() throws IOException {
        try (var socket = new java.net.ServerSocket(0)) { return socket.getLocalPort(); }
    }

    static String issueOidcToken(
            RSAKey key, String issuer, String tenant, String subject, List<String> permissions) throws Exception {
        return issueOidcToken(key, issuer, tenant, subject, permissions, 300);
    }

    static String issueOidcToken(
            RSAKey key, String issuer, String tenant, String subject, List<String> permissions,
            long validitySeconds) throws Exception {
        return issueOidcToken(key, issuer, tenant, subject, permissions, validitySeconds, null);
    }

    static String issueOidcToken(
            RSAKey key, String issuer, String tenant, String subject, List<String> permissions,
            long validitySeconds, String authorizedParty) throws Exception {
        if (validitySeconds <= 0) throw new IllegalArgumentException("OIDC test-token lifetime must be positive");
        Instant now = Instant.now();
        JWTClaimsSet.Builder claimsBuilder = new JWTClaimsSet.Builder()
                .issuer(issuer).audience("ghatana-media").subject(subject)
                .issueTime(java.util.Date.from(now)).expirationTime(java.util.Date.from(now.plusSeconds(validitySeconds)))
                .notBeforeTime(java.util.Date.from(now.minusSeconds(1)))
                .claim("typ", "Bearer").claim("tenant_id", tenant).claim("tenantId", tenant)
                .claim("media_tenant", List.of(tenant)).claim("purpose", "workspace-membership")
                .claim("jti", UUID.randomUUID().toString()).claim("permissions", permissions);
        if (authorizedParty != null && !authorizedParty.isBlank()) claimsBuilder.claim("azp", authorizedParty);
        JWTClaimsSet claims = claimsBuilder.build();
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256)
                .type(JOSEObjectType.JWT).keyID(key.getKeyID()).build(), claims);
        signed.sign(new RSASSASigner(key));
        return signed.serialize();
    }

    static void selectWorkspaceContext(int port, String tenant, String token, String workspaceId)
            throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/api/v1/workspace-context"))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenant)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("workspaceId", workspaceId)),
                        StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("Shared-confirmed workspace selection: " + response.body())
                .isEqualTo(204);
    }

    private static void createSchema(String schema) throws Exception {
        if (schema == null || !schema.matches("media_(?:dev|auth)_[a-f0-9]{32}")) {
            throw new IllegalArgumentException("Invalid Media integration schema");
        }
        try (var connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA \"" + schema + "\"");
        }
    }

    private static String schemaJdbcUrl(String schema) {
        if (schema == null || !schema.matches("media_auth_[a-f0-9]{32}")) {
            throw new IllegalArgumentException("Invalid Media Auth Gateway schema");
        }
        return POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + schema;
    }

    private static void dropSchema(String schema) {
        if (schema == null || !schema.matches("media_(?:dev|auth)_[a-f0-9]{32}")) return;
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        } catch (Exception ignored) { }
    }

    private static void deleteBucket(String bucket) {
        try (S3Client s3 = s3()) {
            s3.listObjectsV2(builder -> builder.bucket(bucket)).contents().forEach(object ->
                    s3.deleteObject(builder -> builder.bucket(bucket).key(object.key())));
            s3.deleteBucket(builder -> builder.bucket(bucket));
        } catch (Exception ignored) { }
    }

    private static byte[] deterministicBrowserUploadBytes() {
        byte[] bytes = new byte[10 * 1024 * 1024 + 256];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) ((i * 31 + 17) & 0xff);
        ByteBuffer header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        header.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        header.putInt(bytes.length - 8);
        header.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        header.putInt(16);
        header.putShort((short) 1);
        header.putShort((short) 1);
        header.putInt(8_000);
        header.putInt(16_000);
        header.putShort((short) 2);
        header.putShort((short) 16);
        header.put("data".getBytes(StandardCharsets.US_ASCII));
        header.putInt(bytes.length - 44);
        return bytes;
    }

    private static byte[] deterministicClipArtifactBytes() {
        byte[] bytes = new byte[44 + 8_000 * 2];
        ByteBuffer header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        header.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        header.putInt(bytes.length - 8);
        header.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        header.putInt(16);
        header.putShort((short) 1);
        header.putShort((short) 1);
        header.putInt(8_000);
        header.putInt(16_000);
        header.putShort((short) 2);
        header.putShort((short) 16);
        header.put("data".getBytes(StandardCharsets.US_ASCII));
        header.putInt(bytes.length - 44);
        for (int i = 44; i < bytes.length; i++) bytes[i] = (byte) ((i * 31 + 17) & 0xff);
        return bytes;
    }

    private static String uploadOwnedClipArtifact(int port, String tenant, String principal, String token,
            String run, byte[] bytes, String digest) throws Exception {
        String fileName = "timeline-clip-source-" + run + ".wav";
        Map<String, Object> requestBody = Map.of(
                "tenantId", tenant,
                "principalId", principal,
                "fileName", fileName,
                "contentType", "audio/wav",
                "expectedSizeBytes", bytes.length,
                "expectedSha256", digest,
                "classification", "INTERNAL",
                "retention", "P30D",
                "metadata", Map.of("scope", "DEV_ONLY", "fixture", "synthetic-timeline-clip"));
        HttpRequest begin = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/artifacts/uploads"))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenant)
                .header("Idempotency-Key", "timeline-clip-artifact-" + run)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(requestBody), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> begun = HttpClient.newHttpClient().send(begin, HttpResponse.BodyHandlers.ofString());
        assertThat(begun.statusCode()).as(begun.body()).isEqualTo(201);
        String uploadId = JSON.readTree(begun.body()).path("uploadId").asString();
        assertThat(uploadId).isNotBlank();

        HttpRequest chunk = HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + port + "/api/v1/artifacts/uploads/" + uploadId + "/chunks/0"))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenant)
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build();
        HttpResponse<String> acknowledged = HttpClient.newHttpClient().send(chunk, HttpResponse.BodyHandlers.ofString());
        assertThat(acknowledged.statusCode()).as(acknowledged.body()).isEqualTo(200);
        assertThat(JSON.readTree(acknowledged.body()).path("bytesReceived").asLong()).isEqualTo(bytes.length);

        HttpResponse<String> completed = send(port, tenant, token, "POST",
                "/api/v1/artifacts/uploads/" + uploadId + "/complete", "");
        assertThat(completed.statusCode()).as(completed.body()).isEqualTo(201);
        JsonNode artifact = JSON.readTree(completed.body());
        String artifactId = artifact.path("artifactId").asString();
        assertThat(artifactId).isNotBlank();
        assertThat(artifact.path("tenantId").asString()).isEqualTo(tenant);
        assertThat(artifact.path("principalId").asString()).isEqualTo(principal);
        assertThat(artifact.path("fileName").asString()).isEqualTo(fileName);
        assertThat(artifact.path("sha256").asString()).isEqualTo(digest);
        assertThat("sha256:" + artifact.path("sha256").asString()).isEqualTo("sha256:" + digest);
        return artifactId;
    }

    private static String sha256(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder hex = new StringBuilder(digest.length * 2);
        for (byte value : digest) hex.append(String.format("%02x", value & 0xff));
        return hex.toString();
    }

    private static String assertArtifactRowAndObject(String tenant, String principal, String artifactId,
            String fileName, String classification, byte[] expectedBytes, String expectedSha256,
            String expectedObjectReference, String bucket)
            throws Exception {
        String objectReference;
        try (var connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.prepareStatement(
                        "SELECT file_name,content_type,size_bytes,sha256,object_reference,classification,"
                                + "metadata_json,created_at,expires_at FROM media_artifacts "
                                + "WHERE tenant_id=? AND artifact_id=? AND principal_id=?")) {
            statement.setString(1, tenant);
            statement.setString(2, artifactId);
            statement.setString(3, principal);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).as("one durable owner-scoped artifact row").isTrue();
                assertThat(row.getString("file_name")).isEqualTo(fileName);
                assertThat(row.getString("content_type")).isEqualTo("audio/wav");
                assertThat(row.getLong("size_bytes")).isEqualTo(expectedBytes.length);
                assertThat(row.getString("sha256")).isEqualTo(expectedSha256);
                assertThat(row.getString("classification")).isEqualTo(classification);
                long createdAt = row.getLong("created_at");
                long expiresAt = row.getLong("expires_at");
                assertThat(createdAt).isPositive();
                assertThat(expiresAt - createdAt).isEqualTo(Duration.ofDays(30).toMillis());
                JsonNode metadata = JSON.readTree(row.getString("metadata_json"));
                assertThat(metadata.path("classification").asString()).isEqualTo(classification);
                assertThat(metadata.path("retention").asString()).isEqualTo("P30D");
                assertThat(metadata.path("scope").asString()).isEqualTo("DEV_ONLY");
                objectReference = row.getString("object_reference");
                if (expectedObjectReference != null) assertThat(objectReference).isEqualTo(expectedObjectReference);
                assertThat(row.next()).as("no duplicate durable artifact row").isFalse();
            }
        }
        String bucketPrefix = "s3://" + bucket + "/";
        assertThat(objectReference).startsWith(bucketPrefix);
        String key = objectReference.substring(bucketPrefix.length());
        assertThat(key).isNotBlank();
        try (S3Client s3 = s3()) {
            byte[] stored = s3.getObjectAsBytes(
                    software.amazon.awssdk.services.s3.model.GetObjectRequest.builder()
                            .bucket(bucket).key(key).build()).asByteArray();
            assertThat(stored).containsExactly(expectedBytes);
            assertThat(sha256(stored)).isEqualTo(expectedSha256);
        }
        return objectReference;
    }

    private static ArtifactOwnerReadback artifactOwnerReadback(
            String tenant, String principal, String artifactId) throws Exception {
        try (var connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "SELECT version_id,workspace_id FROM media_artifacts "
                             + "WHERE tenant_id=? AND principal_id=? AND artifact_id=?")) {
            statement.setString(1, tenant);
            statement.setString(2, principal);
            statement.setString(3, artifactId);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).as("exact immutable artifact version owner row").isTrue();
                ArtifactOwnerReadback owner = new ArtifactOwnerReadback(row.getString("version_id"),
                        row.getString("workspace_id"));
                assertThat(row.next()).as("one exact artifact version owner row").isFalse();
                assertThat(owner.versionId()).isNotBlank();
                assertThat(owner.workspaceId()).isNotBlank();
                return owner;
            }
        }
    }

    private record ArtifactOwnerReadback(String versionId, String workspaceId) { }
}
