package com.ghatana.media.integration;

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
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/**
 * J-01: a first-time user signs in through a real, self-hosted Keycloak (authorization code + PKCE, driven in
 * Chromium against the real Explorer and Media Studio pages), creates projects and revisions, and reopens them
 * after real launcher process restarts. The launcher verifies the Keycloak token over standard OIDC (issuer,
 * audience, JWKS signature, expiry); nothing is signed by a local test issuer.
 *
 * <p>Fault suite, all with genuine Keycloak-issued tokens: another tenant gets 404 without disclosure, duplicate
 * create replays or conflicts, expired, tampered and wrong-audience tokens are 401, a user removed from the tenant
 * group is refused on the next token, and signing out drops the in-memory token. Test credentials live in
 * {@code integration-tests/src/test/resources/keycloak/ghatana-media-test-realm.json} and are TEST values for this local realm only.
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevOidcFirstUseJourneyIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DEV_SECRET = "media-dev-oidc-first-use-secret-0123456789abcdef";
    private static final String KEYCLOAK_IMAGE = "quay.io/keycloak/keycloak:26.8.2";
    private static final String REALM = "ghatana-media-test";
    private static final String AUDIENCE = "ghatana-media";
    private static final String EXPLORER_CLIENT = "ghatana-media-explorer";
    private static final String ADMIN_PASSWORD = randomSecret();

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);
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
    void keycloakSignInCreatesProjectRevisionAndReopensAfterLauncherRestartWithFaultSuite() throws Exception {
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
        registerExplorerOrigin(explorerPort, studioPort);
        Path services = Files.createTempDirectory("media-dev-oidc-services-");
        Path log = Files.createTempFile("media-dev-oidc-process-", ".log");
        Path browserLog = Files.createTempFile("media-dev-oidc-browser-", ".log");
        Path repoRoot = findMediaRepoRoot();
        Path studioNodeModules = repoRoot.resolve("apps/media-studio/node_modules");
        boolean temporaryStudioDependencyLink = false;
        Process launcher = null;
        Process browser = null;
        TestSharedAuthGateway sharedAuthGateway = null;
        boolean passed = false;
        try {
            try (S3Client s3 = s3()) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = new HashMap<>(environment(bucket, port, schema));
            environment.put("MEDIA_OIDC_ISSUER", issuer);
            environment.put("MEDIA_OIDC_AUDIENCE", AUDIENCE);
            environment.put("MEDIA_OIDC_TENANT_CLAIM", "media_tenant");
            environment.put("MEDIA_OIDC_CLOCK_SKEW_SECONDS", "0");
            String fixtureOwnerToken = token("media-test-direct", ownerUser, testPassword);
            JsonNode fixtureOwnerClaims = claims(fixtureOwnerToken);
            String fixturePrincipal = com.ghatana.media.runtime.MediaVerifiedIdentityContracts.oidcPrincipalId(
                    issuer, fixtureOwnerClaims.path("sub").asString());
            String fixtureWorkspace = developmentWorkspaceId(ownerTenant, fixturePrincipal);
            sharedAuthGateway = new TestSharedAuthGateway(
                    services, issuer, ownerTenant, fixturePrincipal, fixtureWorkspace);
            sharedAuthGateway.start();
            environment.put("AUTH_GATEWAY_URL", sharedAuthGateway.baseUrl());
            environment.put("JAVA_TOOL_OPTIONS", sharedAuthGateway.javaToolOptions());
            List<Map<String, Object>> projectListRules = new ArrayList<>();
            Path policySnapshot = services.resolve("media-studio-live-policy.json");
            projectListRules.add(projectListBootstrapDenyRule(ownerTenant, fixturePrincipal, fixtureWorkspace,
                    sharedAuthGateway.membershipRevision(), "bootstrap-deny-" + run));
            writeProjectListPolicy(policySnapshot, "media-studio-live-test-v0", projectListRules);
            environment.put("MEDIA_POLICY_SNAPSHOT_PATH", policySnapshot.toAbsolutePath().toString());
            environment.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(Files.readAllBytes(policySnapshot)));
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);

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
            browserEnv.put("MEDIA_DEV_VITE_BINARY", viteBinary.toString());
            browserEnv.put("MEDIA_DEV_VITE_VERSION", viteVersion);
            browserEnv.put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwrightModule.toString());
            browser = browserBuilder.start();
            try (BufferedReader out = new BufferedReader(new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8));
                    BufferedWriter in = new BufferedWriter(new OutputStreamWriter(browser.getOutputStream(), StandardCharsets.UTF_8))) {

                // ---- 1. Browser: real sign-in, workspace, project, first revisions ----
                JsonNode created = readBrowserEvent(browser, out, "created", browserLog);
                String projectId = created.path("projectId").asString();
                String principal = created.path("principal").asString();
                String workspaceId = created.path("workspaceId").asString();
                String headRevisionId = created.path("headRevisionId").asString();
                String title = created.path("title").asString();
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
                projectListRules.add(projectListAllowRule(ownerTenant, principal, workspaceId,
                        sharedAuthGateway.membershipRevision(), projectId, headRevisionId));
                writeProjectListPolicy(policySnapshot, "media-studio-live-test-v1", projectListRules);
                environment.put("MEDIA_POLICY_SNAPSHOT_PATH", policySnapshot.toAbsolutePath().toString());
                environment.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(Files.readAllBytes(policySnapshot)));

                // ---- 2. Real launcher restart, then the browser reopens the exact head ----
                stopLauncher(launcher);
                launcher = null;
                launcher = startLauncher(classpath, environment, log);
                awaitReady(launcher, port);
                in.write("host-restarted\n");
                in.flush();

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
                String otherWorkspace = JSON.readTree(send(port, "x", otherToken, "GET", "/dev/v1/context", null).body())
                        .path("selectedAuthorizedWorkspaceId").asString();
                assertThat(otherWorkspace).isNotEqualTo(workspaceId);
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

            // ---- 9. The same isolated launcher and OIDC realm exercise Media Studio in Chromium ----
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
            studioEnv.put("MEDIA_DEV_VITE_BINARY", viteBinary.toString());
            studioEnv.put("MEDIA_DEV_VITE_VERSION", viteVersion);
            studioEnv.put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwrightModule.toString());
            if (!Files.exists(studioNodeModules)
                    && Files.isDirectory(repoRoot.resolve("apps/media-experience-explorer/node_modules"))) {
                // Use the already installed workspace dependency links only for this live browser process.
                // The Studio package owns its declared dependencies; this temporary alias is removed in finally.
                Files.createSymbolicLink(studioNodeModules,
                        studioNodeModules.getParent().relativize(
                                repoRoot.resolve("apps/media-experience-explorer/node_modules")));
                temporaryStudioDependencyLink = true;
            }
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
                projectListRules.add(projectListAllowRule(ownerTenant, fixturePrincipal, fixtureWorkspace,
                        sharedAuthGateway.membershipRevision(), studioProjectId, studioRevisionId));
                writeProjectListPolicy(policySnapshot, "media-studio-live-test-v2", projectListRules);
                environment.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(Files.readAllBytes(policySnapshot)));

                stopLauncher(launcher);
                launcher = null;
                launcher = startLauncher(classpath, environment, log);
                awaitReady(launcher, port);
                studioIn.write("studio-project-authorized\n");
                studioIn.flush();

                JsonNode studioCreated = readBrowserEvent(browser, studioOut, "studio-created", browserLog);
                String studioUploadId = studioCreated.path("uploadId").asString();
                assertThat(studioCreated.path("principal").asString()).startsWith("oidc:");
                assertThat(studioCreated.path("principal").asString()).isEqualTo(fixturePrincipal);
                assertThat(studioCreated.path("projectId").asString()).isEqualTo(studioProjectId);
                assertThat(studioCreated.path("workspaceId").asString()).isEqualTo(studioWorkspaceId);
                assertThat(studioCreated.path("revisionId").asString()).isEqualTo(studioRevisionId);
                assertThat(studioUploadId).isNotBlank();
                assertThat(studioCreated.path("acknowledgedBytes").asLong()).isGreaterThan(0);
                assertThat(studioCreated.path("acknowledgedBytes").asLong())
                        .isLessThan(studioCreated.path("expectedSizeBytes").asLong());

                stopLauncher(launcher);
                launcher = null;
                launcher = startLauncher(classpath, environment, log);
                awaitReady(launcher, port);
                studioIn.write("studio-host-restarted\n");
                studioIn.flush();
                JsonNode studioDone = readBrowserEvent(browser, studioOut, "studio-done", browserLog);
                assertThat(studioDone.path("projectId").asString()).isEqualTo(studioProjectId);
                assertThat(studioDone.path("revisionId").asString()).isEqualTo(studioRevisionId);
                assertThat(studioDone.path("uploadId").asString()).isEqualTo(studioUploadId);
                assertThat(studioDone.path("artifactId").asString()).isNotBlank();
                assertThat(studioDone.path("artifactSha256").asString()).matches("[a-f0-9]{64}");
                String studioOwnerToken = token("media-test-direct", ownerUser, testPassword);
                HttpResponse<String> studioProject = send(port, "ignored", studioOwnerToken, "GET",
                        "/dev/v1/projects/" + studioProjectId, null);
                assertThat(studioProject.statusCode()).as(studioProject.body()).isEqualTo(200);
                assertThat(JSON.readTree(studioProject.body()).path("currentRevision").path("revisionId").asString())
                        .isEqualTo(studioRevisionId);
                readBrowserEvent(browser, studioOut, "done", browserLog);
                assertThat(browser.waitFor(60, TimeUnit.SECONDS)).isTrue();
                assertThat(browser.exitValue()).as("Media Studio browser journey; see " + browserLog).isZero();
            }
            passed = true;
        } finally {
            if (browser != null && browser.isAlive()) stopProcessTree(browser);
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            if (temporaryStudioDependencyLink) {
                try { Files.deleteIfExists(studioNodeModules); }
                catch (Exception cleanupFailure) {
                    System.err.println("Could not remove temporary Studio node_modules link: " + cleanupFailure);
                }
            }
            if (sharedAuthGateway != null) sharedAuthGateway.close();
            dropSchema(schema);
            deleteBucket(bucket);
            if (passed) { Files.deleteIfExists(log); Files.deleteIfExists(browserLog); }
            else System.err.println("OIDC journey logs retained at " + log + " and " + browserLog);
            if (Files.exists(services)) try (var paths = Files.walk(services)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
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

    private static void registerExplorerOrigin(int... ports) throws Exception {
        String token = adminToken();
        JsonNode clients = JSON.readTree(adminGet("/admin/realms/" + REALM + "/clients?clientId=" + EXPLORER_CLIENT).body());
        ObjectNode client = (ObjectNode) clients.get(0);
        var redirectUris = client.withArray("redirectUris");
        var webOrigins = client.withArray("webOrigins");
        for (int port : ports) {
            String origin = "http://127.0.0.1:" + port;
            if (!redirectUris.toString().contains(origin + "/*")) redirectUris.add(origin + "/*");
            if (!webOrigins.toString().contains(origin)) webOrigins.add(origin);
        }
        HttpResponse<String> updated = HTTP.send(HttpRequest.newBuilder(URI.create(
                        keycloakBase + "/admin/realms/" + REALM + "/clients/" + client.path("id").asString()))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(client))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(updated.statusCode()).as(updated.body()).isEqualTo(204);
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

    private static int projectRows(String schema, String tenant, String title) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.prepareStatement("SELECT count(*) FROM \"" + schema
                        + "\".media_timeline_projects WHERE tenant_id=? AND title=?")) {
            statement.setString(1, tenant);
            statement.setString(2, title);
            try (var rows = statement.executeQuery()) { rows.next(); return rows.getInt(1); }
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
            String diagnostics = Files.exists(log) ? Files.readString(log) : "<no browser log>";
            throw new AssertionError("Timed out waiting for browser event " + expectedEvent
                    + "; process=" + processState + "; log=" + diagnostics, timeout);
        }
        String processState = browser.isAlive() ? "still-running" : "exit=" + browser.exitValue();
        String diagnostics = Files.exists(log) ? Files.readString(log) : "<no browser log>";
        assertThat(line).as("browser event " + expectedEvent + "; process=" + processState + "; log=" + diagnostics)
                .isNotNull();
        JsonNode event = JSON.readTree(line);
        assertThat(event.path("event").asString()).isEqualTo(expectedEvent);
        return event;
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


    private static Map<String, String> environment(String bucket, int port, String schema) {
        Map<String, String> env = new HashMap<>();
        env.put("MEDIA_RUNTIME_ENABLED", "true");
        env.put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        env.put("MEDIA_PROFILE", "dev");
        env.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
        env.put("MEDIA_DEV_IDENTITY_ENABLED", "true");
        env.put("MEDIA_DEV_JWT_HMAC_SECRET", DEV_SECRET);
        env.put("MEDIA_DEV_RENDER_FFMPEG", System.getenv().getOrDefault("MEDIA_FFMPEG", "/usr/bin/ffmpeg"));
        env.put("MEDIA_DEV_RENDER_FFPROBE", System.getenv().getOrDefault("MEDIA_FFPROBE", "/usr/bin/ffprobe"));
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
        env.put("MEDIA_LIFECYCLE_FEED_TOKEN_KEY_REFERENCE", "secret:env:MEDIA_OIDC_FIRST_USE_FEED_TOKEN_KEY");
        env.put("MEDIA_OIDC_FIRST_USE_FEED_TOKEN_KEY", "media-oidc-first-use-feed-token-key-" + schema);
        env.put("MEDIA_LIFECYCLE_REDACTION_KEY_REFERENCE", "secret:env:MEDIA_OIDC_FIRST_USE_REDACTION_KEY");
        env.put("MEDIA_OIDC_FIRST_USE_REDACTION_KEY", "media-oidc-first-use-redaction-key-" + schema);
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
                "com.ghatana.media.launcher.MediaLauncher");
        builder.environment().putAll(env);
        builder.redirectErrorStream(true);
        builder.redirectOutput(log.toFile());
        return builder.start();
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

    private static void dropSchema(String schema) {
        if (schema == null || !schema.matches("media_dev_[a-z0-9_]{1,48}")) return;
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

    private static void writeProjectListPolicy(
            Path path, String version, List<Map<String, Object>> rules) throws Exception {
        Files.write(path, JSON.writeValueAsBytes(Map.of(
                "schemaVersion", "media.policy-snapshot.v1",
                "source", "test-fixture:verified-media-studio-browser",
                "version", version,
                "rules", List.copyOf(rules))));
    }

    /** HTTPS AuthGateway protocol fixture bound to one real Keycloak tenant and its exact DEV workspace. */
    private static final class TestSharedAuthGateway implements AutoCloseable {
        private static final String MEMBERSHIP_REVISION = "media-studio-browser-fixture-membership-v1";
        private static final String LIST_SCOPE = "media.operation-slice.list-projects.v1";
        private static final String RETURN_TARGET = "media.return.first-use.project-list.v1";
        private final String issuer;
        private final String tenantId;
        private final String principalId;
        private final String workspaceId;
        private final Path trustStore;
        private final String keyPassword = randomSecret();
        private final Map<String, FixtureContinuation> continuations = new ConcurrentHashMap<>();
        private HttpsServer server;

        private TestSharedAuthGateway(
                Path directory, String issuer, String tenantId, String principalId, String workspaceId)
                throws Exception {
            this.issuer = issuer;
            this.tenantId = tenantId;
            this.principalId = principalId;
            this.workspaceId = workspaceId;
            Path keyStore = directory.resolve("shared-auth-fixture.p12");
            trustStore = directory.resolve("shared-auth-fixture-trust.p12");
            Path certificate = directory.resolve("shared-auth-fixture.cer");
            runKeytool("-genkeypair", "-noprompt", "-alias", "shared-fixture", "-keyalg", "RSA",
                    "-keysize", "2048", "-validity", "2", "-dname", "CN=127.0.0.1",
                    "-ext", "SAN=IP:127.0.0.1", "-storetype", "PKCS12", "-keystore", keyStore.toString(),
                    "-storepass", keyPassword, "-keypass", keyPassword);
            runKeytool("-exportcert", "-rfc", "-alias", "shared-fixture", "-keystore", keyStore.toString(),
                    "-storepass", keyPassword, "-file", certificate.toString());
            runKeytool("-importcert", "-noprompt", "-trustcacerts", "-alias", "shared-fixture",
                    "-file", certificate.toString(), "-keystore", trustStore.toString(),
                    "-storetype", "PKCS12", "-storepass", keyPassword);

            KeyStore credentials = KeyStore.getInstance("PKCS12");
            try (InputStream input = Files.newInputStream(keyStore)) { credentials.load(input, keyPassword.toCharArray()); }
            KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManagers.init(credentials, keyPassword.toCharArray());
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(keyManagers.getKeyManagers(), null, new SecureRandom());
            server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setHttpsConfigurator(new HttpsConfigurator(tls));
            server.createContext("/api/v1/auth/continuations", this::handle);
            server.createContext("/api/v1/auth/continuations/", this::handle);
            server.createContext("/api/v1/auth/membership/resolve", this::handle);
        }

        private void start() { server.start(); }
        private String baseUrl() { return "https://127.0.0.1:" + server.getAddress().getPort(); }
        private String membershipRevision() { return MEMBERSHIP_REVISION; }
        private String javaToolOptions() {
            return "-Djavax.net.ssl.trustStore=" + trustStore
                    + " -Djavax.net.ssl.trustStoreType=PKCS12"
                    + " -Djavax.net.ssl.trustStorePassword=" + keyPassword;
        }

        private void handle(com.sun.net.httpserver.HttpExchange exchange) throws java.io.IOException {
            try {
                String path = exchange.getRequestURI().getPath();
                if ("POST".equals(exchange.getRequestMethod()) && path.equals("/api/v1/auth/continuations")) {
                    createContinuation(exchange);
                } else if ("POST".equals(exchange.getRequestMethod())
                        && path.equals("/api/v1/auth/membership/resolve")) {
                    resolveMembership(exchange);
                } else if ("POST".equals(exchange.getRequestMethod()) && path.endsWith("/complete")) {
                    completeContinuation(exchange, path.substring(
                            "/api/v1/auth/continuations/".length(), path.length() - "/complete".length()));
                } else if ("GET".equals(exchange.getRequestMethod())
                        && path.startsWith("/api/v1/auth/continuations/")) {
                    readContinuation(exchange, path.substring("/api/v1/auth/continuations/".length()));
                } else {
                    respond(exchange, 404, Map.of("error", "NOT_FOUND"));
                }
            } catch (Exception invalid) {
                respond(exchange, 400, Map.of("error", "INVALID_TEST_FIXTURE_REQUEST"));
            }
        }

        private void createContinuation(com.sun.net.httpserver.HttpExchange exchange) throws Exception {
            JsonNode request = JSON.readTree(exchange.getRequestBody());
            String requestedWorkspace = request.path("workspaceId").asString();
            if (!workspaceId.equals(requestedWorkspace) || !request.path("requestedScopes").isArray()
                    || request.path("requestedScopes").size() != 1
                    || !LIST_SCOPE.equals(request.path("requestedScopes").get(0).asString())
                    || !RETURN_TARGET.equals(request.path("returnTargetRef").asString())) {
                respond(exchange, 403, Map.of("error", "TEST_FIXTURE_SCOPE_DENIED"));
                return;
            }
            String continuationId = "fixture-" + UUID.randomUUID();
            Instant expiresAt = Instant.now().plusSeconds(180);
            FixtureContinuation continuation = new FixtureContinuation(continuationId,
                    request.path("requestId").asString(), request.path("nonce").asString(), expiresAt);
            continuations.put(continuationId, continuation);
            respond(exchange, 201, Map.of("continuationId", continuationId,
                    "requestId", continuation.requestId(), "returnTargetRef", RETURN_TARGET,
                    "state", "PENDING", "expiresAt", expiresAt.toString()));
        }

        private void completeContinuation(com.sun.net.httpserver.HttpExchange exchange, String id) throws Exception {
            FixtureContinuation continuation = continuations.get(id);
            JsonNode request = JSON.readTree(exchange.getRequestBody());
            if (continuation == null || !authenticatedTestToken(exchange)
                    || !continuation.requestId().equals(request.path("requestId").asString())
                    || !continuation.nonce().equals(request.path("nonce").asString())) {
                respond(exchange, 403, Map.of("error", "TEST_FIXTURE_SCOPE_DENIED"));
                return;
            }
            Instant now = Instant.now();
            continuation = continuation.allow(now);
            continuations.put(id, continuation);
            respond(exchange, 200, continuation.outcome());
        }

        private void readContinuation(com.sun.net.httpserver.HttpExchange exchange, String id) throws Exception {
            FixtureContinuation continuation = continuations.get(id);
            if (continuation == null || !authenticatedTestToken(exchange) || continuation.checkedAt() == null) {
                respond(exchange, 404, Map.of("error", "NOT_FOUND"));
                return;
            }
            respond(exchange, 200, continuation.outcome());
        }

        private void resolveMembership(com.sun.net.httpserver.HttpExchange exchange) throws Exception {
            JsonNode request = JSON.readTree(exchange.getRequestBody());
            if (!authenticatedTestToken(exchange) || !workspaceId.equals(request.path("workspaceId").asString())
                    || !request.path("requestedScopes").isArray() || request.path("requestedScopes").size() != 1
                    || !LIST_SCOPE.equals(request.path("requestedScopes").get(0).asString())) {
                respond(exchange, 403, Map.of("error", "TEST_FIXTURE_SCOPE_DENIED"));
                return;
            }
            Instant now = Instant.now();
            respond(exchange, 200, Map.of("decision", "ALLOWED", "membershipRevision", MEMBERSHIP_REVISION,
                    "grantedScopes", List.of(LIST_SCOPE), "checkedAt", now.toString(),
                    "membershipExpiresAt", now.plusSeconds(120).toString()));
        }

        private boolean authenticatedTestToken(com.sun.net.httpserver.HttpExchange exchange) {
            if (!tenantId.equals(exchange.getRequestHeaders().getFirst("X-Tenant-ID"))) return false;
            String header = exchange.getRequestHeaders().getFirst("Authorization");
            if (header == null || !header.startsWith("Bearer ")) return false;
            try {
                JsonNode claims = JSON.readTree(Base64.getUrlDecoder().decode(header.substring(7).split("\\.")[1]));
                if (!issuer.equals(claims.path("iss").asString())) return false;
                String subject = claims.path("sub").asString();
                if (!principalId.equals(com.ghatana.media.runtime.MediaVerifiedIdentityContracts
                        .oidcPrincipalId(issuer, subject))) return false;
                JsonNode tenants = claims.path("media_tenant");
                if (!tenants.isArray() || tenants.size() != 1) return false;
                return tenantId.equals(tenants.get(0).asString());
            } catch (Exception malformed) { return false; }
        }

        private static void respond(
                com.sun.net.httpserver.HttpExchange exchange, int status, Map<String, ?> body)
                throws java.io.IOException {
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        }

        private static void runKeytool(String... args) throws Exception {
            String executable = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
            Process process = new ProcessBuilder(concat(executable, args)).redirectErrorStream(true).start();
            ByteArrayOutputStream captured = new ByteArrayOutputStream();
            Thread outputReader = new Thread(() -> drainKeytoolOutput(process.getInputStream(), captured),
                    "media-test-keytool-output");
            outputReader.setDaemon(true);
            outputReader.start();
            try {
                if (!process.waitFor(30, TimeUnit.SECONDS)) {
                    terminateKeytool(process);
                    joinKeytoolOutput(outputReader, process, captured);
                    throw new AssertionError("keytool command timed out after 30 seconds: "
                            + keytoolDiagnostics(args, captured));
                }
                joinKeytoolOutput(outputReader, process, captured);
                assertThat(process.exitValue()).as("keytool output: %s", keytoolDiagnostics(args, captured)).isZero();
            } finally {
                if (process.isAlive()) terminateKeytool(process);
                if (outputReader.isAlive()) {
                    try { process.getInputStream().close(); } catch (java.io.IOException ignored) { }
                    outputReader.interrupt();
                    outputReader.join(2_000);
                }
            }
        }

        private static void drainKeytoolOutput(InputStream input, ByteArrayOutputStream captured) {
            byte[] buffer = new byte[4096];
            int remaining = 64 * 1024;
            try (input) {
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    if (remaining > 0) {
                        int keep = Math.min(read, remaining);
                        captured.write(buffer, 0, keep);
                        remaining -= keep;
                    }
                }
            } catch (java.io.IOException failure) {
                byte[] notice = "\n[keytool output capture ended during cleanup]".getBytes(StandardCharsets.UTF_8);
                if (remaining > notice.length) captured.write(notice, 0, notice.length);
            }
        }

        private static void joinKeytoolOutput(Thread outputReader, Process process, ByteArrayOutputStream captured)
                throws InterruptedException {
            outputReader.join(2_000);
            if (outputReader.isAlive()) {
                try { process.getInputStream().close(); } catch (java.io.IOException ignored) { }
                outputReader.interrupt();
                outputReader.join(2_000);
            }
            if (outputReader.isAlive()) {
                throw new AssertionError("keytool output reader did not terminate: "
                        + new String(captured.toByteArray(), StandardCharsets.UTF_8));
            }
        }

        private static void terminateKeytool(Process process) throws InterruptedException {
            if (!process.isAlive()) return;
            process.destroy();
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("Timed-out keytool process could not be terminated");
                }
            }
        }

        private static String keytoolDiagnostics(String[] args, ByteArrayOutputStream captured) {
            String text = new String(captured.toByteArray(), StandardCharsets.UTF_8).trim();
            for (int index = 0; index + 1 < args.length; index++) {
                if ("-storepass".equals(args[index]) || "-keypass".equals(args[index])) {
                    text = text.replace(args[index + 1], "[redacted]");
                }
            }
            return text;
        }

        private static List<String> concat(String head, String[] tail) {
            List<String> command = new ArrayList<>(tail.length + 1);
            command.add(head);
            command.addAll(List.of(tail));
            return command;
        }

        @Override public void close() { if (server != null) server.stop(0); }

        private record FixtureContinuation(String id, String requestId, String nonce, Instant expiresAt,
                Instant checkedAt, String receiptId) {
            private FixtureContinuation(String id, String requestId, String nonce, Instant expiresAt) {
                this(id, requestId, nonce, expiresAt, null, null);
            }
            private FixtureContinuation allow(Instant now) {
                return new FixtureContinuation(id, requestId, nonce, expiresAt, now, "fixture-receipt-" + UUID.randomUUID());
            }
            private Map<String, Object> outcome() {
                return Map.ofEntries(Map.entry("continuationId", id), Map.entry("requestId", requestId),
                        Map.entry("returnTargetRef", RETURN_TARGET), Map.entry("completionState", "COMPLETED"),
                        Map.entry("decision", "ALLOWED"), Map.entry("receiptId", receiptId),
                        Map.entry("membershipRevision", MEMBERSHIP_REVISION),
                        Map.entry("grantedScopes", List.of(LIST_SCOPE)), Map.entry("checkedAt", checkedAt.toString()),
                        Map.entry("membershipExpiresAt", checkedAt.plusSeconds(120).toString()),
                        Map.entry("continuationExpiresAt", expiresAt.toString()));
            }
        }
    }

}
