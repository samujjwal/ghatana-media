package com.ghatana.media.integration;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static com.ghatana.media.integration.MediaDevLiveFixtures.environmentWithS3Endpoint;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * J-01: a first-time user signs in through a real, self-hosted Keycloak (authorization code + PKCE, driven in
 * Chromium against the real Explorer and Media Studio pages), creates projects and revisions, and reopens them
 * after real launcher process restarts. The launcher verifies the Keycloak token over standard OIDC (issuer,
 * audience, JWKS signature, expiry); nothing is signed by a local test issuer.
 *
 * <p>Project listing resolves current membership through the real Shared Auth Gateway. The test revokes and restores
 * the persisted Shared membership revision and verifies Media refuses the revoked list. Fault suite, all with genuine
 * Keycloak-issued tokens: another tenant gets 404 without disclosure, duplicate
 * create replays or conflicts, expired, tampered and wrong-audience tokens are 401, a user removed from the tenant
 * group is refused on the next token, and signing out drops the in-memory token. Test credentials live in
 * {@code integration-tests/src/test/resources/keycloak/ghatana-media-test-realm.json} and are TEST values for this local realm only.
 * The final Media Studio phase also exercises the real Shared-scoped J-02 upload begin, chunk interruption, persisted
 * upload inspection after launcher restart, and completion into the exact OIDC principal's authorized workspace.
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevOidcFirstUseJourneyIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String S3_IMAGE =
            "docker.io/pgsty/silo@sha256:c20d112390b9a9ce8c11b8af95ad35bcaa62f4759663c09c936cd8d2b511f329";
    private static final String S3_ACCESS_KEY = "j01-test-root";
    private static final String S3_SECRET_KEY = "j01-test-root-secret-0123456789";
    private static final String S3_KMS_SECRET_KEY = testKmsSecretKey();
    private static final int S3_API_PORT = 9000;
    private static final String KEYCLOAK_IMAGE = "quay.io/keycloak/keycloak:26.8.2";
    private static final String REALM = "ghatana-media-test";
    private static final String AUDIENCE = "ghatana-media";
    private static final String SHARED_PURPOSE = "workspace-membership";
    private static final String PROJECT_LIST_SCOPE = "media.operation-slice.list-projects.v1";
    private static final String CREATE_PROJECT_SCOPE = "media.operation-slice.create-project.v1";
    private static final String BEGIN_UPLOAD_SCOPE = "media.operation-slice.begin-upload.v1";
    private static final String APPEND_UPLOAD_CHUNK_SCOPE = "media.operation-slice.append-upload-chunk.v1";
    private static final String COMPLETE_UPLOAD_SCOPE = "media.operation-slice.complete-upload.v1";
    private static final String PROJECT_TIMELINE_READ_SCOPE = "media.operation.project-timeline.read.v1";
    private static final String PROJECT_TIMELINE_WRITE_SCOPE = "media.operation.project-timeline.write.v1";
    private static final String EXPLORER_CLIENT = "ghatana-media-explorer";
    private static final String ADMIN_PASSWORD = randomSecret();

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final GenericContainer<?> SILO = new GenericContainer<>(DockerImageName.parse(S3_IMAGE))
            .withEnv("MINIO_ROOT_USER", S3_ACCESS_KEY)
            .withEnv("MINIO_ROOT_PASSWORD", S3_SECRET_KEY)
            .withEnv("MINIO_KMS_SECRET_KEY", S3_KMS_SECRET_KEY)
            .withCommand("server", "/data", "--console-address", ":9001")
            .withExposedPorts(S3_API_PORT)
            .waitingFor(Wait.forHttp("/minio/health/ready").forPort(S3_API_PORT).forStatusCode(200)
                    .withStartupTimeout(Duration.ofSeconds(90)));
    @Container
    private static final GenericContainer<?> KEYCLOAK = new GenericContainer<>(DockerImageName.parse(KEYCLOAK_IMAGE))
            .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "it-admin")
            .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", ADMIN_PASSWORD)
            .withCommand("start-dev", "--import-realm")
            .withCopyFileToContainer(MountableFile.forHostPath(realmFile()),
                    "/opt/keycloak/data/import/ghatana-media-test-realm.json")
            .withExposedPorts(8080)
            .waitingFor(Wait.forHttp("/realms/" + REALM).forPort(8080).forStatusCode(200)
                    .withStartupTimeout(Duration.ofMinutes(4)));

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static String keycloakBase;
    private static String issuer;
    private static JsonNode realmJson;

    private static Path realmFile() {
        return Path.of(System.getProperty("user.dir")).resolve("src/test/resources/keycloak/ghatana-media-test-realm.json")
                .normalize();
    }

    @Test
    void keycloakSignInCreatesProjectAndResumableUploadResumesAfterLauncherRestartWithFaultSuite() throws Exception {
        runFirstUseJourney(3, 0, 0, false, false);
    }

    @Test
    @Tag("soak")
    void pkceSessionRenewsAcrossShortSmokeSoakAndMidpointLauncherRestart() throws Exception {
        runFirstUseJourney(10, 90, 8, true, false);
    }

    @Test
    @Tag("soak")
    void oneHourPkceTokenCanCreateAProjectBeforeExpiry() throws Exception {
        runFirstUseJourney(3600, 0, 0, false, true);
    }

    @Test
    @Tag("soak")
    void pkceSessionRenewsForTwentyFourHoursAcrossMidpointLauncherRestart() throws Exception {
        runFirstUseJourney(3600, 24 * 60 * 60, 24, false, false);
    }

    private void runFirstUseJourney(
            int pkceTokenLifetimeSeconds, int pkceSoakDurationSeconds, int minimumExpiredReads,
            boolean pkceSoakOnly, boolean pkceSetupOnly) throws Exception {
        boolean pkceSoak = pkceSoakDurationSeconds > 0;
        realmJson = JSON.readTree(Files.readString(realmFile()));
        // 127.0.0.1 everywhere: the issuer string is derived from the host name the caller used.
        keycloakBase = "http://127.0.0.1:" + KEYCLOAK.getMappedPort(8080);
        issuer = keycloakBase + "/realms/" + REALM;
        assertThat(JSON.readTree(get(issuer + "/.well-known/openid-configuration").body()).path("issuer").asString())
                .isEqualTo(issuer);

        String ownerUser = "test-owner-tenant-a";
        String otherTenantUser = "test-owner-tenant-b";
        String removableUser = "test-removable-tenant-a";
        String ownerTenant = "tenant-a-test";
        String otherTenant = "tenant-b-test";
        String testPassword = passwordOf(ownerUser);

        String run = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-dev-oidc-" + run;
        String schema = "media_dev_" + run;
        String authSchema = "media_auth_" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        // Other sessions run Explorer dev servers on the default port 4178, so this run takes its own free port
        // and registers exactly that redirect URI/origin on the PKCE client.
        int explorerPort;
        int studioPort;
        try (var explorerSocket = new java.net.ServerSocket(0); var studioSocket = new java.net.ServerSocket(0)) {
            explorerPort = explorerSocket.getLocalPort();
            studioPort = studioSocket.getLocalPort();
        }
        registerExplorerOrigin(pkceTokenLifetimeSeconds, explorerPort, studioPort);
        Path services = Files.createTempDirectory("media-dev-oidc-services-");
        Path log = Files.createTempFile("media-dev-oidc-process-", ".log");
        Path browserLog = Files.createTempFile("media-dev-oidc-browser-", ".log");
        Path repoRoot = findMediaRepoRoot();
        Path studioNodeModules = repoRoot.resolve("apps/media-studio/node_modules");
        boolean temporaryStudioDependencyLink = false;
        List<Path> temporaryStudioPackageLinks = new ArrayList<>();
        List<Path> temporaryStudioPackageDirectories = new ArrayList<>();
        Process launcher = null;
        Process browser = null;
        MediaSharedAuthGatewayFixture sharedAuthGateway = null;
        Path launcherJvmOptionsFile = null;
        String firstProjectId = null;
        String firstHeadRevisionId = null;
        String firstProjectTitle = null;
        boolean passed = false;
        Throwable primaryFailure = null;
        try {
            try (S3Client s3 = s3()) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = new HashMap<>(environmentWithS3Endpoint(
                    POSTGRES, siloEndpoint(), "us-east-1", S3_ACCESS_KEY, S3_SECRET_KEY, bucket, port, schema));
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            environment.put("MEDIA_DEV_RENDER_FFMPEG", System.getenv().getOrDefault("MEDIA_FFMPEG", "/usr/bin/ffmpeg"));
            environment.put("MEDIA_DEV_RENDER_FFPROBE", System.getenv().getOrDefault("MEDIA_FFPROBE", "/usr/bin/ffprobe"));
            environment.put("MEDIA_LIFECYCLE_FEED_TOKEN_KEY_REFERENCE", "secret:env:MEDIA_OIDC_FIRST_USE_FEED_TOKEN_KEY");
            environment.put("MEDIA_OIDC_FIRST_USE_FEED_TOKEN_KEY", "media-oidc-first-use-feed-token-key-" + schema);
            environment.put("MEDIA_LIFECYCLE_REDACTION_KEY_REFERENCE", "secret:env:MEDIA_OIDC_FIRST_USE_REDACTION_KEY");
            environment.put("MEDIA_OIDC_FIRST_USE_REDACTION_KEY", "media-oidc-first-use-redaction-key-" + schema);
            environment.put("MEDIA_OIDC_ISSUER", issuer);
            environment.put("MEDIA_OIDC_AUDIENCE", AUDIENCE);
            environment.put("MEDIA_OIDC_TENANT_CLAIM", "media_tenant");
            environment.put("MEDIA_OIDC_CLOCK_SKEW_SECONDS", "0");
            String fixtureOwnerToken = token("media-test-direct", ownerUser, testPassword);
            JsonNode fixtureOwnerClaims = claims(fixtureOwnerToken);
            assertThat(fixtureOwnerClaims.path("purpose").asString())
                    .as("Keycloak access tokens carry Shared's configured workspace-membership purpose")
                    .isEqualTo(SHARED_PURPOSE);
            assertThat(fixtureOwnerClaims.path("tenantId").asString())
                    .as("Keycloak access tokens carry Shared's exact tenantId claim")
                    .isEqualTo(ownerTenant);
            assertThat(fixtureOwnerClaims.path("typ").asString()).isEqualTo("Bearer");
            assertThat(fixtureOwnerClaims.path("jti").asString()).isNotBlank();
            assertThat(fixtureOwnerClaims.path("iat").asLong()).isPositive();
            assertThat(fixtureOwnerClaims.path("nbf").asLong())
                    .as("Shared OIDC requires a current not-before claim")
                    .isPositive();
            assertThat(fixtureOwnerClaims.path("exp").asLong()).isGreaterThan(fixtureOwnerClaims.path("iat").asLong());
            JsonNode sharedAudience = fixtureOwnerClaims.path("aud");
            assertThat(sharedAudience.isArray() ? sharedAudience.size() : 1)
                    .as("Shared OIDC access tokens use exactly one audience")
                    .isEqualTo(1);
            assertThat(sharedAudience.isArray() ? sharedAudience.get(0).asString() : sharedAudience.asString())
                    .isEqualTo(AUDIENCE);
            String fixturePrincipal = com.ghatana.media.runtime.MediaVerifiedIdentityContracts.oidcPrincipalId(
                    issuer, fixtureOwnerClaims.path("sub").asString());
            String fixtureWorkspace = developmentWorkspaceId(ownerTenant, fixturePrincipal);
            createSchema(authSchema);
            String authJdbcUrl = jdbcUrlForSchema(POSTGRES.getJdbcUrl(), authSchema);
            MediaSharedAuthGatewayFixture.migrate(
                    authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
            String membershipRef = UUID.randomUUID().toString();
            long currentMembershipRevision = 1;
            Instant membershipIssuedAt = Instant.now().minusSeconds(1);
            Instant membershipExpiresAt = Instant.now().plusSeconds(
                    pkceSoakDurationSeconds >= Duration.ofHours(24).toSeconds()
                            ? Duration.ofHours(26).toSeconds() : 900);
            MediaSharedAuthGatewayFixture.insertMembershipRevision(
                    authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword(), ownerTenant,
                    fixturePrincipal, fixtureWorkspace, membershipRef, currentMembershipRevision, "ACTIVE",
                    membershipIssuedAt, membershipExpiresAt, null, Set.of(PROJECT_LIST_SCOPE, CREATE_PROJECT_SCOPE,
                            PROJECT_TIMELINE_READ_SCOPE, PROJECT_TIMELINE_WRITE_SCOPE, BEGIN_UPLOAD_SCOPE,
                            APPEND_UPLOAD_CHUNK_SCOPE, COMPLETE_UPLOAD_SCOPE));
            String otherTenantToken = token("media-test-direct", otherTenantUser, testPassword);
            JsonNode otherTenantClaims = claims(otherTenantToken);
            String otherTenantPrincipal = com.ghatana.media.runtime.MediaVerifiedIdentityContracts.oidcPrincipalId(
                    issuer, otherTenantClaims.path("sub").asString());
            String otherTenantWorkspace = developmentWorkspaceId(otherTenant, otherTenantPrincipal);
            MediaSharedAuthGatewayFixture.insertMembershipRevision(
                    authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword(), otherTenant,
                    otherTenantPrincipal, otherTenantWorkspace, UUID.randomUUID().toString(), 1, "ACTIVE",
                    membershipIssuedAt, membershipExpiresAt, null, Set.of(PROJECT_LIST_SCOPE, CREATE_PROJECT_SCOPE,
                            PROJECT_TIMELINE_READ_SCOPE, PROJECT_TIMELINE_WRITE_SCOPE));
            int sharedPort;
            try (var sharedSocket = new java.net.ServerSocket(0)) { sharedPort = sharedSocket.getLocalPort(); }
            sharedAuthGateway = MediaSharedAuthGatewayFixture.start(
                    services.resolve("shared-auth"), authJdbcUrl, POSTGRES.getUsername(),
                    POSTGRES.getPassword(), sharedPort, issuer, issuer + "/protocol/openid-connect/certs",
                    AUDIENCE, SHARED_PURPOSE, null, Math.max(900, pkceTokenLifetimeSeconds));
            environment.put("AUTH_GATEWAY_URL", sharedAuthGateway.baseUrl());
            launcherJvmOptionsFile = sharedAuthGateway.writeJavaOptionsArgFile(
                    services.resolve("media-launcher-private.jvmargs"));
            environment.remove("JAVA_TOOL_OPTIONS");
            List<Map<String, Object>> projectListRules = new ArrayList<>();
            Path policySnapshot = services.resolve("media-studio-live-policy.json");
            projectListRules.add(projectListBootstrapDenyRule(ownerTenant, fixturePrincipal, fixtureWorkspace,
                    Long.toString(currentMembershipRevision), "bootstrap-deny-" + run));
            writeProjectListPolicy(policySnapshot, "media-studio-live-test-v0", projectListRules);
            environment.put("MEDIA_POLICY_SNAPSHOT_PATH", policySnapshot.toAbsolutePath().toString());
            environment.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(Files.readAllBytes(policySnapshot)));
            launcher = startLauncher(classpath, environment, log, launcherJvmOptionsFile);
            awaitReady(launcher, port);
            HttpResponse<String> directMembership = sharedAuthGateway.resolveMembership(
                    fixtureOwnerToken, ownerTenant, fixtureWorkspace, PROJECT_LIST_SCOPE);
            assertThat(directMembership.statusCode())
                    .as("direct Shared workspace membership: " + directMembership.body()
                            + "\nAuth Gateway log:\n"
                            + Files.readString(services.resolve("shared-auth/auth-gateway.log")))
                    .isEqualTo(200);
            HttpResponse<String> selectedWorkspace = send(port, ownerTenant, fixtureOwnerToken, "PUT",
                    "/api/v1/workspace-context", JSON.writeValueAsString(Map.of("workspaceId", fixtureWorkspace)));
            assertThat(selectedWorkspace.statusCode()).as(selectedWorkspace.body() + "\nShared Gateway log:\n"
                    + Files.readString(services.resolve("shared-auth/auth-gateway.log"))).isEqualTo(204);

            Path script = repoRoot.resolve("apps/media-experience-explorer/test/dev-oidc-first-use-live-browser.mjs");
            assertThat(Files.isRegularFile(script)).isTrue();
            Path viteBinary = findViteBinary(repoRoot);
            Path playwrightModule = findPlaywrightModule(repoRoot);
            String viteVersion = packageVersion(viteBinary);
            ProcessBuilder browserBuilder = new ProcessBuilder("node", script.toString());
            browserBuilder.directory(repoRoot.toFile());
            browserBuilder.redirectError(ProcessBuilder.Redirect.appendTo(browserLog.toFile()));
            Map<String, String> browserEnv = browserBuilder.environment();
            browserEnv.put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(port));
            browserEnv.put("VITE_MEDIA_OIDC_ISSUER", issuer);
            browserEnv.put("VITE_MEDIA_OIDC_CLIENT_ID", EXPLORER_CLIENT);
            browserEnv.put("MEDIA_J01_EXPLORER_PORT", Integer.toString(explorerPort));
            browserEnv.put("MEDIA_J01_TEST_PASSWORD", testPassword);
            browserEnv.put("MEDIA_J01_OWNER_USER", ownerUser);
            browserEnv.put("MEDIA_J01_OWNER_TENANT", ownerTenant);
            browserEnv.put("MEDIA_J01_OTHER_TENANT_USER", otherTenantUser);
            browserEnv.put("MEDIA_J01_OTHER_TENANT", otherTenant);
            browserEnv.put("MEDIA_J01_REMOVED_USER", removableUser);
            browserEnv.put("MEDIA_J01_PKCE_SOAK_DURATION_SECONDS", Integer.toString(pkceSoakDurationSeconds));
            browserEnv.put("MEDIA_J01_PKCE_TOKEN_LIFETIME_SECONDS", Integer.toString(pkceTokenLifetimeSeconds));
            browserEnv.put("MEDIA_J01_PKCE_SOAK_MIN_EXPIRED_READS", Integer.toString(minimumExpiredReads));
            browserEnv.put("MEDIA_J01_PKCE_SOAK_ONLY", Boolean.toString(pkceSoakOnly));
            browserEnv.put("MEDIA_J01_PKCE_SETUP_ONLY", Boolean.toString(pkceSetupOnly));
            browserEnv.put("MEDIA_DEV_VITE_BINARY", viteBinary.toString());
            browserEnv.put("MEDIA_DEV_VITE_VERSION", viteVersion);
            browserEnv.put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwrightModule.toString());
            browser = browserBuilder.start();
            try (BufferedReader out = new BufferedReader(new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8));
                    BufferedWriter in = new BufferedWriter(new OutputStreamWriter(browser.getOutputStream(), StandardCharsets.UTF_8))) {

                if (!pkceSoak && !pkceSetupOnly) {
                    JsonNode pkceRenewal = readBrowserEvent(browser, out, "pkce-renewal-before-restart", browserLog);
                    assertPkceRenewalEvidence(pkceRenewal.path("evidence"), "before restart");
                    in.write("pkce-renewal-verified-before-restart\n");
                    in.flush();
                }

                // ---- 1. Browser: real sign-in, workspace, project, first revisions ----
                JsonNode recoveredCreate = readBrowserEvent(browser, out, "project-create-replayed", browserLog);
                String recoveredProjectId = recoveredCreate.path("projectId").asString();
                String recoveredTitle = recoveredCreate.path("title").asString();
                assertThat(recoveredCreate.path("principal").asString()).isEqualTo(fixturePrincipal);
                assertThat(recoveredCreate.path("workspaceId").asString()).isEqualTo(fixtureWorkspace);
                assertThat(projectRows(schema, ownerTenant, recoveredTitle))
                        .as("lost acknowledgment replay creates exactly one fixture project")
                        .isEqualTo(1);
                assertThat(revisionRows(schema, ownerTenant, recoveredProjectId))
                        .as("lost acknowledgment replay leaves exactly its one initial revision")
                        .isEqualTo(1);
                in.write("project-create-verified\n");
                in.flush();

                JsonNode created = readBrowserEvent(browser, out, "created", browserLog);
                String projectId = created.path("projectId").asString();
                String principal = created.path("principal").asString();
                String workspaceId = created.path("workspaceId").asString();
                String headRevisionId = created.path("headRevisionId").asString();
                String title = created.path("title").asString();
                assertThat(projectId).isEqualTo(recoveredProjectId);
                assertThat(title).isEqualTo(recoveredTitle);
                firstProjectId = projectId;
                firstHeadRevisionId = headRevisionId;
                firstProjectTitle = title;
                JsonNode createBody = created.path("createBody");
                assertThat(principal).startsWith("oidc:");
                assertThat(projectId).isNotBlank();
                assertThat(principal).isEqualTo(fixturePrincipal);
                assertThat(workspaceId).isEqualTo(fixtureWorkspace);

                String ownerToken = token("media-test-direct", ownerUser, testPassword);
                JsonNode claims = claims(ownerToken);
                assertThat(claims.path("iss").asString()).isEqualTo(issuer);
                assertThat(claims.path("media_tenant").size()).isEqualTo(1);
                assertThat(claims.path("media_tenant").get(0).asString()).isEqualTo(ownerTenant);
                assertThat(principal).as("browser principal is the Keycloak (issuer, sub) pair")
                        .isEqualTo(com.ghatana.media.runtime.MediaVerifiedIdentityContracts.oidcPrincipalId(
                                issuer, claims.path("sub").asString()));
                assertThat(sharedAuthGateway.membershipResolveCount())
                        .as("first-use project listing must resolve through the real Shared Auth Gateway")
                        .isPositive();
                replaceProjectListAllowRule(projectListRules, projectListAllowRule(ownerTenant, principal, workspaceId,
                        Long.toString(currentMembershipRevision), projectId, headRevisionId));
                writeProjectListPolicy(policySnapshot, "media-studio-live-test-v1", projectListRules);
                environment.put("MEDIA_POLICY_SNAPSHOT_PATH", policySnapshot.toAbsolutePath().toString());
                environment.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(Files.readAllBytes(policySnapshot)));

                if (pkceSetupOnly) {
                    assertThat(projectRows(schema, ownerTenant, title)).isEqualTo(1);
                    assertThat(revisionRows(schema, ownerTenant, projectId)).isGreaterThan(0);
                    in.write("pkce-setup-stop\n");
                    in.flush();
                    JsonNode setupDone = readBrowserEvent(browser, out, "pkce-setup-done", browserLog);
                    assertThat(setupDone.path("accessTokenLifetimeSeconds").asInt())
                            .isEqualTo(pkceTokenLifetimeSeconds);
                    assertThat(browser.waitFor(60, TimeUnit.SECONDS)).isTrue();
                    assertThat(browser.exitValue()).as("one-hour-token setup diagnostic").isZero();
                    passed = true;
                    return;
                }

                // ---- 2. Real launcher restart, then the browser reopens the exact head ----
                stopLauncher(launcher);
                launcher = null;
                launcher = startLauncher(classpath, environment, log, launcherJvmOptionsFile);
                awaitReady(launcher, port);
                in.write("host-restarted\n");
                in.flush();
                if (pkceSoak) {
                    Duration soakDuration = Duration.ofSeconds(pkceSoakDurationSeconds);
                    boolean fullDaySoak = pkceSoakDurationSeconds >= Duration.ofHours(24).toSeconds();
                    Duration midpointTimeout = fullDaySoak
                            ? Duration.ofHours(13).plusMinutes(10) : Duration.ofSeconds(130);
                    JsonNode soakStarted = readBrowserEvent(
                            browser, out, "pkce-soak-start", browserLog, Duration.ofSeconds(130));
                    assertThat(soakStarted.path("durationMs").asLong()).isEqualTo(soakDuration.toMillis());
                    long soakStartedNanos = System.nanoTime();
                    JsonNode midpoint = readBrowserEvent(
                            browser, out, "pkce-soak-midpoint", browserLog, midpointTimeout);
                    long midpointElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - soakStartedNanos);
                    assertThat(midpointElapsedMs).as("launcher restart is near the soak midpoint")
                            .isBetween(soakDuration.dividedBy(2).toMillis(),
                                    soakDuration.dividedBy(2).plusSeconds(pkceTokenLifetimeSeconds + 5L).toMillis());
                    assertThat(midpoint.path("expiredReadCount").asInt())
                            .isGreaterThanOrEqualTo(Math.max(1, minimumExpiredReads / 2));
                    assertThat(midpoint.path("refreshTokenRotationCount").asInt())
                            .isGreaterThanOrEqualTo(midpoint.path("expiredReadCount").asInt());

                    stopLauncher(launcher);
                    launcher = null;
                    launcher = startLauncher(classpath, environment, log, launcherJvmOptionsFile);
                    awaitReady(launcher, port);
                    in.write("pkce-soak-runtime-restarted\n");
                    in.flush();

                    Duration postRestartTimeout = fullDaySoak
                            ? Duration.ofHours(2) : Duration.ofSeconds(130);
                    JsonNode postRestart = readBrowserEvent(
                            browser, out, "pkce-soak-post-restart", browserLog, postRestartTimeout);
                    assertPkceRenewalEvidence(postRestart.path("evidence"), "after midpoint restart");
                    assertThat(postRestart.path("elapsedMs").asLong())
                            .as("a real token expiry and authenticated read occur after the midpoint restart")
                            .isGreaterThan(midpointElapsedMs);
                    in.write("pkce-soak-post-restart-verified\n");
                    in.flush();

                    Duration completionTimeout = fullDaySoak
                            ? Duration.ofHours(12).plusMinutes(10) : Duration.ofSeconds(130);
                    JsonNode complete = readBrowserEvent(
                            browser, out, "pkce-soak-complete", browserLog, completionTimeout);
                    long actualSoakDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - soakStartedNanos);
                    assertThat(actualSoakDurationMs)
                            .as("the isolated PKCE session remains live for the selected wall-clock soak")
                            .isBetween(soakDuration.toMillis(), soakDuration.plusMinutes(1).toMillis());
                    assertThat(complete.path("expiredReadCount").asInt())
                            .as("authenticated Media reads follow the configured access-token expiries")
                            .isGreaterThanOrEqualTo(minimumExpiredReads);
                    assertThat(complete.path("refreshTokenRotationCount").asInt())
                            .as("single-use refresh token rotation was observed for each expiry checkpoint")
                            .isGreaterThanOrEqualTo(complete.path("expiredReadCount").asInt());
                    assertThat(complete.path("postRestartReadVerified").asBoolean()).isTrue();
                    assertThat(complete.path("postRestartEvidence").path("accessTokenLifetimeSeconds").asInt())
                            .isEqualTo(pkceTokenLifetimeSeconds);
                    if (pkceSoak) {
                        // Restore the disposable realm's normal Explorer client TTL before the remaining
                        // Studio journey, which is outside this soak's selected short/long-token window.
                        setExplorerAccessTokenLifespan(300);
                        ownerToken = token("media-test-direct", ownerUser, testPassword);
                    }
                    if (pkceSoakOnly) {
                        in.write("pkce-soak-smoke-stop\n");
                        in.flush();
                        readBrowserEvent(browser, out, "pkce-soak-smoke-done", browserLog);
                        assertThat(browser.waitFor(60, TimeUnit.SECONDS)).isTrue();
                        assertThat(browser.exitValue()).as("short PKCE soak browser exits cleanly").isZero();
                        passed = true;
                        return;
                    }
                } else {
                    JsonNode pkceRenewalAfterRestart = readBrowserEvent(
                            browser, out, "pkce-renewal-after-restart", browserLog);
                    assertPkceRenewalEvidence(pkceRenewalAfterRestart.path("evidence"), "after restart");
                    in.write("pkce-renewal-verified-after-restart\n");
                    in.flush();
                }

                HttpResponse<String> reopened = send(port, "ignored", ownerToken, "GET", "/dev/v1/projects/" + projectId, null);
                assertThat(reopened.statusCode()).as(reopened.body()).isEqualTo(200);
                assertThat(JSON.readTree(reopened.body()).path("currentRevision").path("revisionId").asString())
                        .isEqualTo(headRevisionId);
                assertThat(JSON.readTree(reopened.body()).path("currentRevision").path("timelines").get(0)
                        .path("graph").path("scenes").get(0).path("sceneId").asString())
                        .isEqualTo(created.path("sceneId").asString());
                assertThat(projectRows(schema, ownerTenant, title)).as("one project after the journey").isEqualTo(1);

                // ---- 3. Duplicate create ----
                String createJson = JSON.writeValueAsString(createBody);
                HttpResponse<String> replay = send(port, "ignored", ownerToken, "POST", "/dev/v1/projects", createJson);
                assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
                assertThat(JSON.readTree(replay.body()).path("createdNow").asBoolean()).isFalse();
                assertThat(JSON.readTree(replay.body()).path("project").path("projectId").asString()).isEqualTo(projectId);
                ObjectNode changed = ((ObjectNode) createBody.deepCopy());
                changed.put("title", title + " (different payload)");
                HttpResponse<String> conflict = send(port, "ignored", ownerToken, "POST", "/dev/v1/projects",
                        JSON.writeValueAsString(changed));
                assertThat(conflict.statusCode()).as(conflict.body()).isEqualTo(409);
                assertThat(conflict.body()).doesNotContain(projectId);
                assertThat(projectRows(schema, ownerTenant, title)).isEqualTo(1);
                assertThat(projectRows(schema, ownerTenant, title + " (different payload)")).isZero();

                // ---- 4. Other principal in the same tenant: owner scope ----
                String colleagueToken = token("media-test-direct", "test-colleague-tenant-a", testPassword);
                HttpResponse<String> colleague = send(port, "ignored", colleagueToken, "GET", "/dev/v1/projects/" + projectId, null);
                assertThat(colleague.statusCode()).as(colleague.body()).isIn(403, 404);
                assertThat(colleague.body()).doesNotContain(projectId, headRevisionId, title);

                // ---- 5. Wrong tenant: 404, no leak, header cannot choose the tenant ----
                String otherToken = token("media-test-direct", otherTenantUser, testPassword);
                assertThat(claims(otherToken).path("media_tenant").get(0).asString()).isEqualTo(otherTenant);
                String otherWorkspace = JSON.readTree(send(port, otherTenant, otherToken, "GET",
                        "/dev/v1/context", null).body()).path("selectedAuthorizedWorkspaceId").asString();
                assertThat(otherWorkspace).isNotBlank().isNotEqualTo(workspaceId);
                HttpResponse<String> otherWorkspaceSelected = send(port, otherTenant, otherToken, "PUT",
                        "/api/v1/workspace-context", JSON.writeValueAsString(Map.of("workspaceId", otherWorkspace)));
                assertThat(otherWorkspaceSelected.statusCode()).as(otherWorkspaceSelected.body()).isEqualTo(204);
                for (String path : new String[] {"/dev/v1/projects/" + projectId,
                        "/dev/v1/projects/" + projectId + "/revisions/" + headRevisionId}) {
                    HttpResponse<String> foreign = send(port, ownerTenant, otherToken, "GET", path, null);
                    assertThat(foreign.statusCode()).as(path + " " + foreign.body()).isEqualTo(404);
                    assertThat(foreign.body()).doesNotContain(projectId, headRevisionId, title, ownerTenant,
                            created.path("sceneId").asString());
                }
                HttpResponse<String> foreignWrite = send(port, ownerTenant, otherToken, "POST",
                        "/dev/v1/projects/" + projectId + "/timelines", JSON.writeValueAsString(Map.of(
                                "expectedHeadRevisionId", headRevisionId, "timelineId", "intruder",
                                "requestId", "foreign-timeline-write-" + run)));
                assertThat(foreignWrite.statusCode()).as(foreignWrite.body()).isEqualTo(404);
                HttpResponse<String> foreignCreate = send(port, ownerTenant, otherToken, "POST", "/dev/v1/projects", createJson);
                assertThat(foreignCreate.statusCode()).as("tenant A's workspace id must not be usable by tenant B: "
                        + foreignCreate.body()).isIn(400, 403, 404, 409);
                assertThat(foreignCreate.body()).doesNotContain(projectId, headRevisionId);
                assertThat(projectRows(schema, ownerTenant, title))
                        .as("spoofing tenant A's header cannot create a second tenant-A project")
                        .isEqualTo(1);
                assertThat(projectRows(schema, otherTenant, title)).as("nothing was created for tenant B").isZero();
                // The same request id from tenant B's own context is a different receipt: it creates B's project.
                ObjectNode own = ((ObjectNode) createBody.deepCopy());
                own.put("selectedAuthorizedWorkspaceId", otherWorkspace);
                own.put("title", "Tenant B own project");
                HttpResponse<String> ownCreate = send(port, "x", otherToken, "POST", "/dev/v1/projects", JSON.writeValueAsString(own));
                assertThat(ownCreate.statusCode()).as(ownCreate.body()).isEqualTo(201);
                assertThat(JSON.readTree(ownCreate.body()).path("project").path("projectId").asString()).isNotEqualTo(projectId);

                JsonNode tenantB = readBrowserEvent(browser, out, "tenant-b-done", browserLog);
                assertThat(tenantB.path("status").asInt()).isEqualTo(404);

                // ---- 6. Token faults (all start from a genuine Keycloak token) ----
                assertThat(send(port, "x", ownerToken, "GET", "/dev/v1/context", null).statusCode()).isEqualTo(200);
                assertThat(sendRaw(port, "GET", "/dev/v1/context", null).statusCode()).as("no token").isEqualTo(401);
                String[] parts = ownerToken.split("\\.");
                ObjectNode swapped = (ObjectNode) claims(ownerToken).deepCopy();
                swapped.putArray("media_tenant").add(otherTenant);
                String tampered = parts[0] + "." + b64(JSON.writeValueAsBytes(swapped)) + "." + parts[2];
                assertThat(send(port, "x", tampered, "GET", "/dev/v1/context", null).statusCode()).as("tampered").isEqualTo(401);
                String stripped = parts[0] + "." + parts[1] + "." + b64(new byte[256]);
                assertThat(send(port, "x", stripped, "GET", "/dev/v1/context", null).statusCode()).as("bad signature").isEqualTo(401);

                String wrongAudience = token("media-test-direct-other-audience", ownerUser, testPassword);
                assertThat(claims(wrongAudience).path("aud").toString()).doesNotContain(AUDIENCE);
                assertThat(send(port, "x", wrongAudience, "GET", "/dev/v1/context", null).statusCode())
                        .as("different audience").isEqualTo(401);

                String shortLived = token("media-test-direct-short", ownerUser, testPassword);
                assertThat(send(port, "x", shortLived, "GET", "/dev/v1/context", null).statusCode()).as("fresh").isEqualTo(200);
                long expiresAt = claims(shortLived).path("exp").asLong();
                while (System.currentTimeMillis() / 1000 <= expiresAt) Thread.sleep(250);
                assertThat(send(port, "x", shortLived, "GET", "/dev/v1/context", null).statusCode()).as("expired").isEqualTo(401);

                assertThat(send(port, "x", token("media-test-direct", "test-no-tenant", testPassword), "GET",
                        "/dev/v1/context", null).statusCode()).as("user in no tenant group").isEqualTo(401);
                assertThat(send(port, "x", token("media-test-direct", "test-both-tenants", testPassword), "GET",
                        "/dev/v1/context", null).statusCode()).as("ambiguous tenant (two groups)").isEqualTo(401);

                // ---- 7. Removed from the tenant group: the next token is refused ----
                String removableBefore = token("media-test-direct", removableUser, testPassword);
                assertThat(send(port, "x", removableBefore, "GET", "/dev/v1/context", null).statusCode()).isEqualTo(200);
                removeFromGroup(removableUser, ownerTenant);
                String removableAfter = token("media-test-direct", removableUser, testPassword);
                assertThat(claims(removableAfter).path("media_tenant").size()).isZero();
                assertThat(send(port, "x", removableAfter, "GET", "/dev/v1/context", null).statusCode())
                        .as("token minted after removal").isEqualTo(401);
                in.write("user-removed\n");
                in.flush();

                // ---- 8. Browser finishes auth faults ----
                readBrowserEvent(browser, out, "done", browserLog);
                assertThat(browser.waitFor(60, TimeUnit.SECONDS)).isTrue();
                assertThat(browser.exitValue()).as("browser journey; see " + log).isZero();
            }

            // ---- 9. Real Shared membership revocation is enforced by the Media project-list route ----
            Instant revokedAt = Instant.now();
            MediaSharedAuthGatewayFixture.insertMembershipRevision(
                    authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword(), ownerTenant,
                    fixturePrincipal, fixtureWorkspace, membershipRef, 2, "REVOKED", membershipIssuedAt,
                    membershipExpiresAt, revokedAt, Set.of(PROJECT_LIST_SCOPE));
            String projectListPath = "/api/v1/projects?workspaceId="
                    + URLEncoder.encode(fixtureWorkspace, StandardCharsets.UTF_8);
            HttpResponse<String> revokedList = send(port, ownerTenant, token("media-test-direct", ownerUser, testPassword),
                    "GET", projectListPath, null);
            assertThat(revokedList.statusCode()).as(revokedList.body()).isEqualTo(403);
            assertThat(revokedList.body()).contains("ACCESS_DENIED")
                    .doesNotContain(firstProjectId, firstHeadRevisionId, firstProjectTitle);
            String revokedOwnerToken = token("media-test-direct", ownerUser, testPassword);
            int revisionsBeforeDeniedEdit = revisionRows(schema, ownerTenant, firstProjectId);
            HttpResponse<String> revokedProjectRead = send(port, ownerTenant, revokedOwnerToken, "GET",
                    "/dev/v1/projects/" + firstProjectId, null);
            assertThat(revokedProjectRead.statusCode()).as(revokedProjectRead.body()).isEqualTo(403);
            assertThat(revokedProjectRead.body()).contains("WORKSPACE_ACCESS_DENIED")
                    .doesNotContain(firstProjectId, firstHeadRevisionId, firstProjectTitle);
            HttpResponse<String> revokedTimelineWrite = send(port, ownerTenant, revokedOwnerToken, "POST",
                    "/dev/v1/projects/" + firstProjectId + "/timelines", JSON.writeValueAsString(Map.of(
                            "expectedHeadRevisionId", firstHeadRevisionId,
                            "timelineId", "revoked-membership-must-not-write",
                            "requestId", "revoked-timeline-write-" + run)));
            assertThat(revokedTimelineWrite.statusCode()).as(revokedTimelineWrite.body()).isEqualTo(403);
            assertThat(revokedTimelineWrite.body()).contains("WORKSPACE_ACCESS_DENIED")
                    .doesNotContain(firstProjectId, firstHeadRevisionId, firstProjectTitle);
            assertThat(revisionRows(schema, ownerTenant, firstProjectId))
                    .as("revoked workspace membership cannot append a timeline revision")
                    .isEqualTo(revisionsBeforeDeniedEdit);
            assertThat(projectRows(schema, ownerTenant, firstProjectTitle)).isEqualTo(1);

            Instant renewedAt = Instant.now();
            currentMembershipRevision = 3;
            membershipIssuedAt = renewedAt.minusSeconds(1);
            membershipExpiresAt = renewedAt.plusSeconds(900);
            MediaSharedAuthGatewayFixture.insertMembershipRevision(
                    authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword(), ownerTenant,
                    fixturePrincipal, fixtureWorkspace, membershipRef, currentMembershipRevision, "ACTIVE",
                    membershipIssuedAt, membershipExpiresAt, null,
                    Set.of(PROJECT_LIST_SCOPE, CREATE_PROJECT_SCOPE,
                            PROJECT_TIMELINE_READ_SCOPE, PROJECT_TIMELINE_WRITE_SCOPE, BEGIN_UPLOAD_SCOPE,
                            APPEND_UPLOAD_CHUNK_SCOPE, COMPLETE_UPLOAD_SCOPE));
            replaceProjectListAllowRule(projectListRules, projectListAllowRule(ownerTenant, fixturePrincipal,
                    fixtureWorkspace, Long.toString(currentMembershipRevision), firstProjectId, firstHeadRevisionId));
            writeProjectListPolicy(policySnapshot, "media-studio-live-test-v2", projectListRules);
            environment.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(Files.readAllBytes(policySnapshot)));
            stopLauncher(launcher);
            launcher = null;
            launcher = startLauncher(classpath, environment, log, launcherJvmOptionsFile);
            awaitReady(launcher, port);

            // ---- 10. The same isolated launcher and OIDC realm exercise Media Studio in Chromium ----
            Path studioScript = repoRoot.resolve("apps/media-studio/test/media-studio-live-browser.mjs");
            assertThat(Files.isRegularFile(studioScript)).isTrue();
            ProcessBuilder studioBuilder = new ProcessBuilder("node", studioScript.toString());
            studioBuilder.directory(repoRoot.toFile());
            studioBuilder.redirectError(ProcessBuilder.Redirect.appendTo(browserLog.toFile()));
            Map<String, String> studioEnv = studioBuilder.environment();
            studioEnv.put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(port));
            studioEnv.put("VITE_MEDIA_OIDC_ISSUER", issuer);
            studioEnv.put("VITE_MEDIA_OIDC_CLIENT_ID", EXPLORER_CLIENT);
            studioEnv.put("MEDIA_J01_STUDIO_PORT", Integer.toString(studioPort));
            studioEnv.put("MEDIA_J01_TEST_PASSWORD", testPassword);
            studioEnv.put("MEDIA_J01_OWNER_USER", ownerUser);
            studioEnv.put("MEDIA_J01_OWNER_TENANT", ownerTenant);
            studioEnv.remove("MEDIA_J01_PROJECT_ONLY");
            studioEnv.put("MEDIA_DEV_VITE_BINARY", viteBinary.toString());
            studioEnv.put("MEDIA_DEV_VITE_VERSION", viteVersion);
            studioEnv.put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwrightModule.toString());
            configureMediaStudioVisualMode(studioEnv);
            if (!Files.exists(studioNodeModules)
                    && Files.isDirectory(repoRoot.resolve("apps/media-experience-explorer/node_modules"))) {
                // Use the already installed workspace dependency links only for this live browser process.
                // The Studio package owns its declared dependencies; this temporary alias is removed in finally.
                Files.createSymbolicLink(studioNodeModules,
                        studioNodeModules.getParent().relativize(
                                repoRoot.resolve("apps/media-experience-explorer/node_modules")));
                temporaryStudioDependencyLink = true;
            }
            linkAvailableStudioDependencies(repoRoot, studioNodeModules, viteVersion,
                    temporaryStudioPackageLinks, temporaryStudioPackageDirectories);
            browser = studioBuilder.start();
            try (BufferedReader studioOut = new BufferedReader(
                    new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8));
                    BufferedWriter studioIn = new BufferedWriter(
                            new OutputStreamWriter(browser.getOutputStream(), StandardCharsets.UTF_8))) {
                JsonNode studioProjectCreated = readBrowserEvent(browser, studioOut, "studio-project-created", browserLog);
                String studioProjectId = studioProjectCreated.path("projectId").asString();
                String studioWorkspaceId = studioProjectCreated.path("workspaceId").asString();
                String studioRevisionId = studioProjectCreated.path("revisionId").asString();
                assertThat(studioProjectCreated.path("principal").asString()).isEqualTo(fixturePrincipal);
                assertThat(studioProjectId).isNotBlank();
                assertThat(studioWorkspaceId).isEqualTo(fixtureWorkspace);
                assertThat(studioRevisionId).isNotBlank();
                replaceProjectListAllowRule(projectListRules, projectListAllowRule(ownerTenant, fixturePrincipal,
                        fixtureWorkspace, Long.toString(currentMembershipRevision), studioProjectId, studioRevisionId));
                writeProjectListPolicy(policySnapshot, "media-studio-live-test-v3", projectListRules);
                environment.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(Files.readAllBytes(policySnapshot)));

                stopLauncher(launcher);
                launcher = null;
                launcher = startLauncher(classpath, environment, log, launcherJvmOptionsFile);
                awaitReady(launcher, port);
                studioIn.write("studio-project-authorized\n");
                studioIn.flush();

                JsonNode studioUpload = readBrowserEvent(browser, studioOut, "studio-created", browserLog);
                assertThat(studioUpload.path("principal").asString()).isEqualTo(fixturePrincipal);
                assertThat(studioUpload.path("projectId").asString()).isEqualTo(studioProjectId);
                assertThat(studioUpload.path("workspaceId").asString()).isEqualTo(studioWorkspaceId);
                assertThat(studioUpload.path("revisionId").asString()).isEqualTo(studioRevisionId);
                String uploadId = studioUpload.path("uploadId").asString();
                assertThat(uploadId).isNotBlank();
                long acknowledgedBytes = studioUpload.path("acknowledgedBytes").asLong();
                long expectedSizeBytes = studioUpload.path("expectedSizeBytes").asLong();
                assertThat(acknowledgedBytes).isPositive().isLessThan(expectedSizeBytes);
                assertThat(expectedSizeBytes).isGreaterThan(10L * 1024 * 1024);
                String uploadSha256 = studioUpload.path("artifactSha256").asString();
                assertThat(uploadSha256).matches("[a-f0-9]{64}");
                assertCurrentUploadMembershipScopes(sharedAuthGateway,
                        token("media-test-direct", ownerUser, testPassword), ownerTenant, fixtureWorkspace);
                UploadLedgerState openUpload = uploadLedgerState(ownerTenant, fixturePrincipal, uploadId);
                assertThat(openUpload.workspaceId()).isEqualTo(fixtureWorkspace);
                assertThat(openUpload.status()).isEqualTo("OPEN");
                assertThat(openUpload.bytesReceived()).isEqualTo(acknowledgedBytes);
                assertThat(openUpload.expectedSizeBytes()).isEqualTo(expectedSizeBytes);
                assertThat(openUpload.nextChunkIndex()).isEqualTo(1);
                String uploadOwnerToken = token("media-test-direct", ownerUser, testPassword);
                HttpResponse<String> uploadPolicyResponse = send(port, ownerTenant, uploadOwnerToken, "GET",
                        "/dev/v1/artifact-upload-policy", null);
                assertThat(uploadPolicyResponse.statusCode()).as(uploadPolicyResponse.body()).isEqualTo(200);
                int maximumChunkBytes = JSON.readTree(uploadPolicyResponse.body()).path("maxChunkBytes").asInt();
                assertThat(maximumChunkBytes).isPositive();
                int nextChunkBytes = (int) Math.min(maximumChunkBytes, expectedSizeBytes - acknowledgedBytes);
                assertThat(nextChunkBytes).isPositive();
                byte[] declaredChunk = new byte[nextChunkBytes];
                java.util.Arrays.fill(declaredChunk, (byte) 0x35);
                byte[] corruptedChunk = declaredChunk.clone();
                corruptedChunk[corruptedChunk.length / 2] ^= 0x5a;
                HttpResponse<String> corruptedChunkResponse = sendUploadChunk(port, ownerTenant, uploadOwnerToken,
                        uploadId, openUpload.nextChunkIndex(), corruptedChunk, sha256(declaredChunk));
                assertThat(corruptedChunkResponse.statusCode()).as(corruptedChunkResponse.body()).isEqualTo(422);
                assertThat(JSON.readTree(corruptedChunkResponse.body()).path("error").path("code").asString())
                        .isEqualTo("CHUNK_CHECKSUM_MISMATCH");
                assertThat(uploadLedgerState(ownerTenant, fixturePrincipal, uploadId))
                        .as("an OIDC and Shared-authorized checksum refusal leaves the resumable head unchanged")
                        .isEqualTo(openUpload);
                HttpResponse<String> studioProject = send(port, "ignored", token("media-test-direct", ownerUser, testPassword),
                        "GET", "/dev/v1/projects/" + studioProjectId, null);
                assertThat(studioProject.statusCode()).as(studioProject.body()).isEqualTo(200);
                assertThat(JSON.readTree(studioProject.body()).path("currentRevision").path("revisionId").asString())
                        .isEqualTo(studioRevisionId);
                assertThat(projectRows(schema, ownerTenant, studioProjectCreated.path("title").asString())).isEqualTo(1);
                studioIn.write("studio-host-restarted\n");
                studioIn.flush();
                JsonNode studioUploadDone = readBrowserEvent(browser, studioOut, "studio-done", browserLog);
                assertThat(studioUploadDone.path("projectId").asString()).isEqualTo(studioProjectId);
                assertThat(studioUploadDone.path("revisionId").asString()).isEqualTo(studioRevisionId);
                assertThat(studioUploadDone.path("uploadId").asString()).isEqualTo(uploadId);
                assertThat(studioUploadDone.path("artifactSha256").asString()).isEqualTo(uploadSha256);
                String artifactId = studioUploadDone.path("artifactId").asString();
                String artifactVersionId = studioUploadDone.path("artifactVersionId").asString();
                assertThat(artifactId).isNotBlank();
                assertThat(artifactVersionId).matches("[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}")
                        .isNotEqualTo(uploadSha256)
                        .isNotEqualTo("sha256:" + uploadSha256);
                assertThat(completedArtifactWorkspace(ownerTenant, fixturePrincipal, artifactId, uploadSha256))
                        .isEqualTo(fixtureWorkspace);
                UploadLedgerState completedUpload = uploadLedgerState(ownerTenant, fixturePrincipal, uploadId);
                assertThat(completedUpload.workspaceId()).isEqualTo(fixtureWorkspace);
                assertThat(completedUpload.status()).isEqualTo("COMPLETED");
                assertThat(completedUpload.bytesReceived()).isEqualTo(expectedSizeBytes);
                assertThat(completedUpload.artifactId()).isEqualTo(artifactId);
                readBrowserEvent(browser, studioOut, "done", browserLog);
                assertThat(browser.waitFor(60, TimeUnit.SECONDS)).isTrue();
                assertThat(browser.exitValue()).as("Media Studio browser journey; see " + browserLog).isZero();
            }
            passed = true;
        } catch (Exception | Error failure) {
            primaryFailure = failure;
            throw failure;
        } finally {
            Throwable cleanupFailure = null;
            Process browserToStop = browser;
            if (browserToStop != null && browserToStop.isAlive()) {
                cleanupFailure = runCleanupStep(cleanupFailure, "browser process", () -> stopProcessTree(browserToStop));
            }
            Process launcherToStop = launcher;
            if (launcherToStop != null && launcherToStop.isAlive()) {
                cleanupFailure = runCleanupStep(cleanupFailure, "Media launcher process", () -> stopLauncher(launcherToStop));
            }
            for (int index = temporaryStudioPackageLinks.size() - 1; index >= 0; index--) {
                Path link = temporaryStudioPackageLinks.get(index);
                cleanupFailure = runCleanupStep(cleanupFailure, "temporary Studio dependency link", () -> Files.deleteIfExists(link));
            }
            for (int index = temporaryStudioPackageDirectories.size() - 1; index >= 0; index--) {
                Path directory = temporaryStudioPackageDirectories.get(index);
                cleanupFailure = runCleanupStep(cleanupFailure, "temporary Studio dependency directory", () -> {
                    try { Files.deleteIfExists(directory); }
                    catch (java.nio.file.DirectoryNotEmptyException ignored) {
                        // Keep a directory if another installed package uses the shared scope.
                    }
                });
            }
            if (temporaryStudioDependencyLink) {
                cleanupFailure = runCleanupStep(cleanupFailure, "temporary Studio node_modules link",
                        () -> Files.deleteIfExists(studioNodeModules));
            }
            MediaSharedAuthGatewayFixture gatewayToClose = sharedAuthGateway;
            if (gatewayToClose != null) {
                cleanupFailure = runCleanupStep(cleanupFailure, "Shared Auth Gateway fixture", gatewayToClose::close);
            }
            cleanupFailure = runCleanupStep(cleanupFailure, "Media database schema", () -> dropSchema(schema));
            cleanupFailure = runCleanupStep(cleanupFailure, "Shared Auth database schema", () -> dropSchema(authSchema));
            cleanupFailure = runCleanupStep(cleanupFailure, "isolated S3 bucket", () -> deleteBucket(bucket));
            if (Files.exists(services)) {
                try (var paths = Files.walk(services)) {
                    for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                        cleanupFailure = runCleanupStep(cleanupFailure, "temporary OIDC service file",
                                () -> Files.deleteIfExists(path));
                    }
                } catch (Exception | Error failure) {
                    cleanupFailure = appendCleanupFailure(cleanupFailure, "temporary OIDC service tree", failure);
                }
            }
            if (passed && cleanupFailure == null) {
                cleanupFailure = runCleanupStep(cleanupFailure, "Media process log", () -> Files.deleteIfExists(log));
                cleanupFailure = runCleanupStep(cleanupFailure, "browser process log", () -> Files.deleteIfExists(browserLog));
            }
            if (!passed || cleanupFailure != null) {
                System.err.println("OIDC journey logs retained at " + log + " and " + browserLog);
            }
            if (cleanupFailure != null) {
                if (primaryFailure != null) primaryFailure.addSuppressed(cleanupFailure);
                else throw new AssertionError("J-01 cleanup failed after the journey completed", cleanupFailure);
            }
        }
    }

    // ---- Keycloak helpers ----

    private static String passwordOf(String username) {
        for (JsonNode user : realmJson.path("users")) {
            if (username.equals(user.path("username").asString())) {
                return user.path("credentials").get(0).path("value").asString();
            }
        }
        throw new AssertionError("No such test user in the realm file: " + username);
    }

    private static String token(String client, String username, String password) throws Exception {
        HttpResponse<String> response = post(issuer + "/protocol/openid-connect/token", form(Map.of(
                "grant_type", "password", "client_id", client, "username", username, "password", password)), null);
        assertThat(response.statusCode()).as("token for %s via %s: %s", username, client, response.body()).isEqualTo(200);
        return JSON.readTree(response.body()).path("access_token").asString();
    }

    private static JsonNode claims(String token) throws Exception {
        return JSON.readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
    }

    private static String b64(byte[] bytes) { return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }

    /** Master-realm admin tokens live 60 seconds, so every admin call mints its own. */
    private static String adminToken() throws Exception {
        return JSON.readTree(post(keycloakBase + "/realms/master/protocol/openid-connect/token", form(Map.of(
                "grant_type", "password", "client_id", "admin-cli", "username", "it-admin",
                "password", ADMIN_PASSWORD)), null).body()).path("access_token").asString();
    }

    private static void registerExplorerOrigin(int accessTokenLifespanSeconds, int... ports) throws Exception {
        String token = adminToken();
        ObjectNode realm = (ObjectNode) JSON.readTree(adminGet("/admin/realms/" + REALM).body());
        // Exercise single-use refresh-token rotation in the isolated TEST realm only.
        realm.put("revokeRefreshToken", true);
        realm.put("refreshTokenMaxReuse", 0);
        if (accessTokenLifespanSeconds >= 3600) {
            // Permit refresh through the full soak, plus teardown margin. This is the disposable TEST realm only.
            realm.put("ssoSessionIdleTimeout", (int) Duration.ofHours(26).toSeconds());
            realm.put("ssoSessionMaxLifespan", (int) Duration.ofHours(26).toSeconds());
        }
        HttpResponse<String> realmUpdated = HTTP.send(HttpRequest.newBuilder(URI.create(
                        keycloakBase + "/admin/realms/" + REALM))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(realm))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(realmUpdated.statusCode()).as(realmUpdated.body()).isEqualTo(204);

        JsonNode clients = JSON.readTree(adminGet("/admin/realms/" + REALM + "/clients?clientId=" + EXPLORER_CLIENT).body());
        ObjectNode client = (ObjectNode) clients.get(0);
        assertThat(client.path("publicClient").asBoolean()).as("PKCE test client remains public").isTrue();
        assertThat(client.path("standardFlowEnabled").asBoolean()).as("PKCE authorization-code flow remains enabled").isTrue();
        assertThat(client.path("attributes").path("pkce.code.challenge.method").asText())
                .as("PKCE S256 remains required for the browser client").isEqualTo("S256");
        var redirectUris = client.withArray("redirectUris");
        var webOrigins = client.withArray("webOrigins");
        for (int port : ports) {
            String origin = "http://127.0.0.1:" + port;
            if (!redirectUris.toString().contains(origin + "/*")) redirectUris.add(origin + "/*");
            if (!webOrigins.toString().contains(origin)) webOrigins.add(origin);
        }
        // Isolated Testcontainers realm only. Real browser PKCE tokens expire quickly enough to verify the
        // actual Keycloak refresh-token grant; production clients and realm lifetimes are never modified.
        ((ObjectNode) client.path("attributes")).put("access.token.lifespan", Integer.toString(accessTokenLifespanSeconds));
        HttpResponse<String> updated = HTTP.send(HttpRequest.newBuilder(URI.create(
                        keycloakBase + "/admin/realms/" + REALM + "/clients/" + client.path("id").asString()))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(client))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(updated.statusCode()).as(updated.body()).isEqualTo(204);
        JsonNode readback = JSON.readTree(adminGet(
                "/admin/realms/" + REALM + "/clients?clientId=" + EXPLORER_CLIENT).body());
        assertThat(readback.size()).isEqualTo(1);
        assertThat(readback.get(0).path("attributes").path("access.token.lifespan").asText())
                .isEqualTo(Integer.toString(accessTokenLifespanSeconds));
    }

    private static void setExplorerAccessTokenLifespan(int accessTokenLifespanSeconds) throws Exception {
        String token = adminToken();
        JsonNode clients = JSON.readTree(adminGet("/admin/realms/" + REALM + "/clients?clientId=" + EXPLORER_CLIENT).body());
        assertThat(clients.size()).as("isolated TEST realm has exactly one Explorer PKCE client").isEqualTo(1);
        ObjectNode client = (ObjectNode) clients.get(0);
        ((ObjectNode) client.path("attributes")).put("access.token.lifespan", Integer.toString(accessTokenLifespanSeconds));
        HttpResponse<String> updated = HTTP.send(HttpRequest.newBuilder(URI.create(
                        keycloakBase + "/admin/realms/" + REALM + "/clients/" + client.path("id").asString()))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(client))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(updated.statusCode()).as(updated.body()).isEqualTo(204);
        JsonNode readback = JSON.readTree(adminGet(
                "/admin/realms/" + REALM + "/clients?clientId=" + EXPLORER_CLIENT).body());
        assertThat(readback.size()).isEqualTo(1);
        assertThat(readback.get(0).path("attributes").path("access.token.lifespan").asText())
                .isEqualTo(Integer.toString(accessTokenLifespanSeconds));
    }

    private static void removeFromGroup(String username, String groupName) throws Exception {
        JsonNode users = JSON.readTree(adminGet("/admin/realms/" + REALM + "/users?exact=true&username=" + username).body());
        String userId = users.get(0).path("id").asString();
        JsonNode groups = JSON.readTree(adminGet("/admin/realms/" + REALM + "/groups?exact=true&search=" + groupName).body());
        String groupId = groups.get(0).path("id").asString();
        HttpResponse<String> deleted = HTTP.send(HttpRequest.newBuilder(URI.create(
                        keycloakBase + "/admin/realms/" + REALM + "/users/" + userId + "/groups/" + groupId))
                .header("Authorization", "Bearer " + adminToken()).DELETE().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(deleted.statusCode()).as(deleted.body()).isEqualTo(204);
    }

    private static HttpResponse<String> adminGet(String path) throws Exception {
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(keycloakBase + path))
                .header("Authorization", "Bearer " + adminToken()).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(path + " " + response.body()).isEqualTo(200);
        return response;
    }

    private static HttpResponse<String> get(String url) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(String url, String body, String bearer) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String form(Map<String, String> fields) {
        StringBuilder out = new StringBuilder();
        fields.forEach((key, value) -> {
            if (!out.isEmpty()) out.append('&');
            out.append(URLEncoder.encode(key, StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
        });
        return out.toString();
    }

    private static String randomSecret() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static HttpResponse<String> sendRaw(int port, String method, String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> sendUploadChunk(
            int port, String tenant, String token, String uploadId, int chunkIndex,
            byte[] bytes, String declaredSha256) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/api/v1/artifacts/uploads/" + uploadId + "/chunks/" + chunkIndex))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenant)
                .header("Content-Type", "application/octet-stream")
                .header("X-Chunk-SHA256", declaredSha256)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static int projectRows(String schema, String tenant, String title) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.prepareStatement("SELECT count(*) FROM \"" + schema
                        + "\".media_timeline_projects WHERE tenant_id=? AND title=?")) {
            statement.setString(1, tenant);
            statement.setString(2, title);
            try (var rows = statement.executeQuery()) { rows.next(); return rows.getInt(1); }
        }
    }

    private static int revisionRows(String schema, String tenant, String projectId) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
             var statement = connection.prepareStatement("SELECT count(*) FROM \"" + schema
                     + "\".media_timeline_revisions WHERE tenant_id=? AND project_id=?")) {
            statement.setString(1, tenant);
            statement.setString(2, projectId);
            try (var rows = statement.executeQuery()) { rows.next(); return rows.getInt(1); }
        }
    }

    private record UploadLedgerState(String workspaceId, String status, long bytesReceived,
                                     long expectedSizeBytes, String artifactId, int nextChunkIndex) { }

    private static void assertCurrentUploadMembershipScopes(
            MediaSharedAuthGatewayFixture gateway, String token, String tenant, String workspace) throws Exception {
        for (String scope : List.of(BEGIN_UPLOAD_SCOPE, APPEND_UPLOAD_CHUNK_SCOPE, COMPLETE_UPLOAD_SCOPE)) {
            HttpResponse<String> membership = gateway.resolveMembership(token, tenant, workspace, scope);
            assertThat(membership.statusCode())
                    .as("current Shared membership scope " + scope + ": " + membership.body())
                    .isEqualTo(200);
        }
    }

    private static UploadLedgerState uploadLedgerState(
            String tenant, String principal, String uploadId) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
             var statement = connection.prepareStatement("SELECT workspace_id,status,bytes_received,"
                     + "expected_size_bytes,artifact_id,next_chunk_index FROM media_upload_sessions "
                     + "WHERE tenant_id=? AND principal_id=? AND upload_id=?")) {
            statement.setString(1, tenant);
            statement.setString(2, principal);
            statement.setString(3, uploadId);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).as("exact persisted upload session").isTrue();
                UploadLedgerState state = new UploadLedgerState(row.getString(1), row.getString(2),
                        row.getLong(3), row.getLong(4), row.getString(5), row.getInt(6));
                assertThat(row.next()).as("upload identity is unique for its owner").isFalse();
                return state;
            }
        }
    }

    private static String completedArtifactWorkspace(
            String tenant, String principal, String artifactId, String sha256) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
             var statement = connection.prepareStatement("SELECT workspace_id FROM media_artifacts "
                     + "WHERE tenant_id=? AND principal_id=? AND artifact_id=? AND sha256=?")) {
            statement.setString(1, tenant);
            statement.setString(2, principal);
            statement.setString(3, artifactId);
            statement.setString(4, sha256);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).as("exact persisted completed artifact").isTrue();
                String workspaceId = row.getString(1);
                assertThat(row.next()).as("completed artifact identity is unique").isFalse();
                return workspaceId;
            }
        }
    }

    private static void assertPkceRenewalEvidence(JsonNode evidence, String stage) {
        assertThat(evidence.path("grantType").asText()).as("real OIDC refresh grant " + stage)
                .isEqualTo("refresh_token");
        assertThat(evidence.path("expiredBeforeRead").asBoolean()).as("waited past the short access-token expiry " + stage)
                .isTrue();
        assertThat(evidence.path("mediaReadStatus").asInt()).as("authenticated Media read " + stage).isEqualTo(200);
        String before = evidence.path("baselineAccessTokenDigest").asText();
        String after = evidence.path("renewedAccessTokenDigest").asText();
        assertThat(before).as("baseline access token is represented only by SHA-256 " + stage)
                .matches("[0-9a-f]{64}");
        assertThat(after).as("renewed access token is represented only by SHA-256 " + stage)
                .matches("[0-9a-f]{64}").isNotEqualTo(before);
        String priorRefresh = evidence.path("priorRefreshTokenDigest").asText();
        String sentRefresh = evidence.path("refreshTokenSentDigest").asText();
        String returnedRefresh = evidence.path("refreshTokenReturnedDigest").asText();
        assertThat(priorRefresh).as("prior refresh token is represented only by SHA-256 " + stage)
                .matches("[0-9a-f]{64}");
        assertThat(sentRefresh).as("sent refresh token is represented only by SHA-256 " + stage)
                .matches("[0-9a-f]{64}").isEqualTo(priorRefresh);
        assertThat(returnedRefresh).as("rotated refresh token is represented only by SHA-256 " + stage)
                .matches("[0-9a-f]{64}").isNotEqualTo(sentRefresh);
        assertThat(evidence.path("refreshTokenRotationObserved").asBoolean())
                .as("Keycloak refresh token is rotated " + stage).isTrue();
        assertThat(evidence.toString()).as("no raw bearer token is included in renewal evidence " + stage)
                .doesNotContain("Bearer ").doesNotMatch("eyJ[A-Za-z0-9_-]{10,}");
    }

    private static JsonNode readBrowserEvent(Process browser, BufferedReader output, String expectedEvent, Path log)
            throws Exception {
        return readBrowserEvent(browser, output, expectedEvent, log, Duration.ofSeconds(130));
    }

    private static JsonNode readBrowserEvent(
            Process browser, BufferedReader output, String expectedEvent, Path log, Duration waitTimeout)
            throws Exception {
        FutureTask<String> lineTask = new FutureTask<>(output::readLine);
        Thread reader = new Thread(lineTask, "media-dev-live-browser-output");
        reader.setDaemon(true);
        reader.start();
        String line;
        try {
            line = lineTask.get(waitTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException timeout) {
            stopProcessTree(browser);
            String processState = browser.isAlive() ? "still-running" : "exit=" + browser.exitValue();
            String diagnostics = safeBrowserDiagnostics(log);
            throw new AssertionError("Timed out waiting for browser event " + expectedEvent
                    + "; process=" + processState + "; log=" + diagnostics, timeout);
        }
        String processState = browser.isAlive() ? "still-running" : "exit=" + browser.exitValue();
        String diagnostics = safeBrowserDiagnostics(log);
        assertThat(line).as("browser event " + expectedEvent + "; process=" + processState + "; log=" + diagnostics)
                .isNotNull();
        JsonNode event = JSON.readTree(line);
        assertThat(event.path("event").asString()).isEqualTo(expectedEvent);
        return event;
    }

    private static String safeBrowserDiagnostics(Path log) throws Exception {
        if (!Files.exists(log)) return "<no browser log>";
        String diagnostic = Files.readString(log)
                .replaceAll("(?i)Bearer\\s+[^\\s\\\"]+", "Bearer [REDACTED]")
                .replaceAll("eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}", "[REDACTED JWT]");
        return diagnostic.length() > 12_000 ? diagnostic.substring(diagnostic.length() - 12_000) : diagnostic;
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

    private static void linkAvailableStudioDependencies(
            Path repoRoot,
            Path studioNodeModules,
            String expectedViteVersion,
            List<Path> temporaryLinks,
            List<Path> temporaryDirectories) throws Exception {
        Path manifestPath = repoRoot.resolve("apps/media-studio/package.json");
        JsonNode manifest = JSON.readTree(Files.readString(manifestPath));
        Path explorerNodeModules = repoRoot.resolve("apps/media-experience-explorer/node_modules");
        for (String section : List.of("dependencies", "devDependencies")) {
            JsonNode packages = manifest.path(section);
            if (!packages.isObject()) continue;
            for (String packageName : packages.propertyNames()) {
                Path studioPackage = studioNodeModules.resolve(packageName);
                if (Files.exists(studioPackage) || Files.isSymbolicLink(studioPackage)) continue;
                Path explorerPackage = explorerNodeModules.resolve(packageName);
                if (!Files.exists(explorerPackage)) continue;
                if (packageName.equals("vite")) {
                    assertThat(packageVersion(explorerPackage.resolve("bin/vite.js")))
                            .as("temporary Studio Vite alias uses the installed workspace pin")
                            .isEqualTo(expectedViteVersion);
                }
                Path parent = studioPackage.getParent();
                if (!Files.exists(parent)) {
                    Files.createDirectories(parent);
                    temporaryDirectories.add(parent);
                }
                Files.createSymbolicLink(studioPackage, parent.relativize(explorerPackage));
                temporaryLinks.add(studioPackage);
            }
        }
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

    private static void configureMediaStudioVisualMode(Map<String, String> studioEnv) {
        String diagnostic = studioEnv.get("MEDIA_STUDIO_VISUAL_DIAGNOSTIC");
        String candidateDirectory = studioEnv.get("MEDIA_STUDIO_VISUAL_CANDIDATE_DIR");
        String baselineUpdate = studioEnv.get("MEDIA_STUDIO_UPDATE_VISUAL_BASELINE");
        if ("off".equals(studioEnv.get("MEDIA_STUDIO_VISUAL_MODE"))) {
            if ("true".equals(diagnostic)
                    || (candidateDirectory != null && !candidateDirectory.isBlank())
                    || (baselineUpdate != null && !"false".equals(baselineUpdate))) {
                throw new IllegalStateException(
                        "MEDIA_STUDIO_VISUAL_MODE=off cannot be combined with visual diagnostics or baseline updates.");
            }
            studioEnv.put("MEDIA_STUDIO_VISUAL_MODE", "off");
            studioEnv.remove("MEDIA_STUDIO_VISUAL_CANDIDATE_DIR");
            studioEnv.remove("MEDIA_STUDIO_VISUAL_DIAGNOSTIC");
            System.err.println("MEDIA_STUDIO_VISUAL_MODE=off: functional browser checks only; visual acceptance is not run.");
            return;
        }
        if ("true".equals(diagnostic)) {
            if (candidateDirectory == null || candidateDirectory.isBlank()) {
                throw new IllegalStateException(
                        "MEDIA_STUDIO_VISUAL_DIAGNOSTIC=true requires MEDIA_STUDIO_VISUAL_CANDIDATE_DIR.");
            }
            if (baselineUpdate != null) {
                throw new IllegalStateException(
                        "Media Studio visual diagnostics require MEDIA_STUDIO_UPDATE_VISUAL_BASELINE to be unset.");
            }
            studioEnv.put("MEDIA_STUDIO_VISUAL_MODE", "candidate");
            System.err.println("MEDIA_STUDIO_VISUAL_DIAGNOSTIC: capturing candidates only; "
                    + "this first-use run is NOT strict visual acceptance.");
        } else {
            studioEnv.put("MEDIA_STUDIO_VISUAL_MODE", "strict");
            studioEnv.remove("MEDIA_STUDIO_VISUAL_CANDIDATE_DIR");
            // Preserve an explicit named snapshot update for the browser harness,
            // which independently requires pinned Chromium and the recorded contract.
        }
        studioEnv.remove("MEDIA_STUDIO_VISUAL_DIAGNOSTIC");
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


    private static void installDescriptors(Path root) throws Exception {
        Path services = root.resolve("META-INF/services");
        Files.createDirectories(services);
        Files.writeString(services.resolve("com.ghatana.governance.PolicyEngine"),
                MediaLauncherProcessFixtures.Policy.class.getName() + "\n");
        Files.writeString(services.resolve(
                "com.ghatana.media.runtime.MediaRuntimeContracts$MediaProcessingProvider"),
                MediaLauncherProcessFixtures.Stt.class.getName() + "\n");
    }


    private static URI siloEndpoint() {
        return URI.create("http://" + SILO.getHost() + ":" + SILO.getMappedPort(S3_API_PORT));
    }

    private static String testKmsSecretKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return "media-j01-test:" + Base64.getEncoder().encodeToString(key);
    }

    private static S3Client s3() {
        return S3Client.builder().endpointOverride(siloEndpoint())
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(S3_ACCESS_KEY, S3_SECRET_KEY)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build();
    }

    private static Process startLauncher(
            String classpath, Map<String, String> env, Path log, Path privateJvmOptionsFile) throws Exception {
        if (privateJvmOptionsFile == null || !Files.isRegularFile(privateJvmOptionsFile)) {
            throw new IllegalStateException("Media launcher private JVM options file is unavailable");
        }
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder builder = new ProcessBuilder(java, "@" + privateJvmOptionsFile, "-cp", classpath,
                "com.ghatana.media.integration.MediaLauncherProcessFixtures");
        Map<String, String> childEnvironment = builder.environment();
        childEnvironment.putAll(env);
        // The JVM echoes JAVA_TOOL_OPTIONS/JDK_JAVA_OPTIONS to stderr. The private
        // argfile carries TLS options without persisting its secret-valued password.
        childEnvironment.remove("JAVA_TOOL_OPTIONS");
        childEnvironment.remove("JDK_JAVA_OPTIONS");
        childEnvironment.remove("_JAVA_OPTIONS");
        builder.redirectErrorStream(true);
        builder.redirectOutput(log.toFile());
        return builder.start();
    }

    @FunctionalInterface
    private interface CleanupAction {
        void run() throws Exception;
    }

    private static Throwable runCleanupStep(Throwable existing, String label, CleanupAction action) {
        try {
            action.run();
        } catch (Exception | Error failure) {
            return appendCleanupFailure(existing, label, failure);
        }
        return existing;
    }

    private static Throwable appendCleanupFailure(Throwable existing, String label, Throwable failure) {
        AssertionError cleanup = new AssertionError("J-01 cleanup failed: " + label, failure);
        if (existing == null) return cleanup;
        existing.addSuppressed(cleanup);
        return existing;
    }

    private static void awaitReady(Process process, int port) throws Exception {
        long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) throw new AssertionError("MediaLauncher exited: " + process.exitValue());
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


    private static void stopLauncher(Process process) throws Exception {
        process.destroy();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void createSchema(String schema) throws Exception {
        if (schema == null || !schema.matches("media_(?:dev|auth)_[a-z0-9_]{1,48}")) {
            throw new IllegalArgumentException("unsafe test schema");
        }
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA \"" + schema + "\"");
        }
    }

    private static String jdbcUrlForSchema(String jdbcUrl, String schema) {
        if (jdbcUrl == null || schema == null || !schema.matches("media_auth_[a-z0-9_]{1,48}")) {
            throw new IllegalArgumentException("unsafe Auth Gateway test schema");
        }
        return jdbcUrl + (jdbcUrl.contains("?") ? "&" : "?") + "currentSchema=" + schema;
    }

    private static void dropSchema(String schema) {
        if (schema == null || !schema.matches("media_(?:dev|auth)_[a-z0-9_]{1,48}")) return;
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

    private static String developmentWorkspaceId(String tenantId, String principalId) throws Exception {
        byte[] identity = (tenantId + "\u0000" + principalId).getBytes(StandardCharsets.UTF_8);
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(identity);
        return "dev-workspace." + HexFormat.of().formatHex(digest, 0, 16);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static Map<String, Object> projectListAllowRule(
            String tenantId, String principalId, String workspaceId, String membershipRevision,
            String projectId, String headRevisionId) {
        return Map.of(
                "id", "test-visible-" + projectId,
                "name", "test-visible-" + projectId,
                "priority", 1,
                "applicableActionClasses", List.of("READ"),
                "applicableCriticalities", List.of("HIGH"),
                "tenantScopes", List.of(tenantId),
                "decision", "ALLOW",
                "conditions", Map.of(
                        "actorPrincipalId", principalId,
                        "workspaceId", workspaceId,
                        "membershipRevision", membershipRevision,
                        "operation", "media.operation-slice.inspect-project",
                        "policyTargetType", "MEDIA_PROJECT",
                        "policyTargetId", projectId,
                        "headRevisionId", headRevisionId),
                "enabled", true);
    }

    private static Map<String, Object> projectListBootstrapDenyRule(
            String tenantId, String principalId, String workspaceId, String membershipRevision, String projectId) {
        return Map.of(
                "id", "bootstrap-deny-" + projectId,
                "name", "bootstrap-deny-" + projectId,
                "priority", 1,
                "applicableActionClasses", List.of("READ"),
                "applicableCriticalities", List.of("HIGH"),
                "tenantScopes", List.of(tenantId),
                "decision", "DENY",
                "conditions", Map.of(
                        "actorPrincipalId", principalId,
                        "workspaceId", workspaceId,
                        "membershipRevision", membershipRevision,
                        "operation", "media.operation-slice.inspect-project",
                        "policyTargetType", "MEDIA_PROJECT",
                        "policyTargetId", projectId,
                        "headRevisionId", "bootstrap-no-head"),
                "enabled", true);
    }

    private static void replaceProjectListAllowRule(
            List<Map<String, Object>> rules, Map<String, Object> replacement) {
        String replacementId = (String) replacement.get("id");
        if (replacementId == null || replacementId.isBlank()) {
            throw new IllegalArgumentException("Project-list policy replacement requires a stable ID");
        }
        rules.removeIf(existing -> replacementId.equals(existing.get("id")));
        rules.add(replacement);
    }

    private static void writeProjectListPolicy(
            Path path, String version, List<Map<String, Object>> rules) throws Exception {
        Files.write(path, JSON.writeValueAsBytes(Map.of(
                "schemaVersion", "media.policy-snapshot.v1",
                "source", "test-fixture:verified-media-studio-browser",
                "version", version,
                "rules", List.copyOf(rules))));
    }

}
