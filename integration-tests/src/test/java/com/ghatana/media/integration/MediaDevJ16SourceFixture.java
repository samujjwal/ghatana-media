package com.ghatana.media.integration;

import com.ghatana.media.launcher.MediaDevProjectTimelineRuntime;
import com.ghatana.media.launcher.MediaDevJ16CatalogPreflight;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts;
import org.testcontainers.containers.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;

/** Isolated, OIDC-authenticated J-16 source and registrar fixture. No human consent is asserted. */
final class MediaDevJ16SourceFixture implements AutoCloseable {
    static final String TENANT = "media-local";
    static final String AUDIO_CATALOG = "media-verified-generated-j16-stock-speech-project-v1";
    static final String VIDEO_CATALOG = "media-verified-generated-j16-animated-video-project-v3";
    static final String ANIMATION_AUDIO_CATALOG = "media-verified-generated-j16-animation-speech-v4";
    static final String ANIMATION_VIDEO_CATALOG = "media-verified-generated-j16-animation-face-v4";
    record Source(byte[] wav, byte[] mp4) { }

    private final PostgreSQLContainer<?> postgres;
    private final String schema;
    private final Path catalogSnapshot;
    private final MediaSharedAuthGatewayFixture gateway;
    private final MediaDevIssuerHeadlessAuthFixture localAuth;
    private final Map<String, String> localEnvironment = new HashMap<>();
    private final String localRegistrarSubject;
    final String principal;
    final String workspace;
    private String ownerToken;
    private String registrarToken;
    private long tokenUntil;

    MediaDevJ16SourceFixture(PostgreSQLContainer<?> postgres, Path services) throws Exception {
        this.postgres = postgres;
        catalogSnapshot = services.resolve("j16-license-catalog.json").toAbsolutePath();
        if ("true".equals(System.getenv("MEDIA_DEV_J16_LOCAL_OIDC"))) {
            Path root = repositoryRoot();
            snapshotCatalog(root.resolve("config/development/verified-source-license-catalog.json"), catalogSnapshot);
            schema = null;
            gateway = null;
            String run = UUID.randomUUID().toString().replace("-", "");
            localRegistrarSubject = "j16-dev-registrar-" + run;
            localAuth = new MediaDevIssuerHeadlessAuthFixture(postgres, services.resolve("shared-auth"), run,
                    TENANT, "j16-owner-" + run, Set.of("media.operation-slice.create-project.v1",
                    "media.operation.artifact.derive.v1", "media.operation.transcription-submission.v1",
                    "media.operation.synthesis.v1", "media.operation.project-timeline.read.v1",
                    "media.operation.project-timeline.write.v1", "media.operation.action.submit-render.v1"));
            principal = localAuth.principal();
            workspace = localAuth.workspace();
            try {
                localAuth.configure(localEnvironment);
                localAuth.configureLicenseRegistrar(localEnvironment, localRegistrarSubject,
                        services.resolve("j16-registrar.secret"));
                localEnvironment.put("MEDIA_DEV_LICENSE_INPUT_SUBJECT", localAuth.subject());
                localEnvironment.put("MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE", catalogSnapshot.toString());
                localEnvironment.put("MEDIA_DEV_LICENSE_EVIDENCE_ROOT", root.toString());
                MediaDevJ16CatalogPreflight.verify(localEnvironment);
                refreshLocalTokens();
            } catch (Exception | AssertionError failure) {
                try { localAuth.close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
            return;
        }
        localAuth = null;
        localRegistrarSubject = null;
        snapshotCatalog(Path.of(required("MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE")), catalogSnapshot);
        schema = "media_auth_" + UUID.randomUUID().toString().replace("-", "");
        String issuer = required("MEDIA_OIDC_ISSUER");
        principal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, required("MEDIA_DEV_LICENSE_INPUT_SUBJECT"));
        workspace = MediaDevProjectTimelineRuntime.developmentWorkspaceId(TENANT, principal);
        ownerToken = token("INPUT");
        registrarToken = token("REGISTRAR");
        tokenUntil = System.nanoTime() + Duration.ofSeconds(180).toNanos();
        String jdbc = postgres.getJdbcUrl() + (postgres.getJdbcUrl().contains("?") ? "&" : "?") + "currentSchema=" + schema;
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA \"" + schema + "\"");
        }
        MediaSharedAuthGatewayFixture.migrate(jdbc, postgres.getUsername(), postgres.getPassword());
        Instant now = Instant.now().minusSeconds(1);
        MediaSharedAuthGatewayFixture.insertMembershipRevision(jdbc, postgres.getUsername(), postgres.getPassword(),
                TENANT, principal, workspace, UUID.randomUUID().toString(), 1, "ACTIVE", now, now.plusSeconds(7200), null,
                Set.of("media.operation-slice.list-projects.v1", "media.operation-slice.create-project.v1",
                        "media.operation-slice.begin-upload.v1", "media.operation-slice.append-upload-chunk.v1",
                        "media.operation-slice.complete-upload.v1", "media.operation.artifact.derive.v1",
                        "media.operation.transcription-submission.v1", "media.operation.synthesis.v1",
                        "media.operation.project-timeline.read.v1", "media.operation.project-timeline.write.v1",
                        "media.operation.action.submit-render.v1"));
        gateway = MediaSharedAuthGatewayFixture.start(services.resolve("shared-auth"), jdbc, postgres.getUsername(),
                postgres.getPassword(), MediaDevProjectTimelineRestartIT.freePort(), issuer,
                required("MEDIA_OIDC_JWKS_URI"), required("MEDIA_OIDC_AUDIENCE"), "workspace-membership");
        // Prove the exact current scopes before starting any heavyweight speech or translation work.
        try {
            for (String scope : List.of("media.operation.artifact.derive.v1",
                    "media.operation.transcription-submission.v1", "media.operation.synthesis.v1",
                    "media.operation-slice.begin-upload.v1", "media.operation-slice.append-upload-chunk.v1",
                    "media.operation-slice.complete-upload.v1")) {
                var membership = gateway.resolveMembership(ownerToken, TENANT, workspace, scope);
                JsonNode body = membership.statusCode() == 200 ? JSON.readTree(membership.body()) : null;
                boolean granted = body != null && "ALLOWED".equals(body.path("decision").asString())
                        && body.path("grantedScopes").isArray()
                        && java.util.stream.StreamSupport.stream(body.path("grantedScopes").spliterator(), false)
                                .anyMatch(value -> scope.equals(value.asString()));
                if (!granted) throw new AssertionError("J16 Shared membership did not grant " + scope
                        + " (HTTP " + membership.statusCode() + ")");
            }
        } catch (Exception | AssertionError failure) {
            try { gateway.close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    static void snapshotCatalog(Path source, Path destination) throws Exception {
        if (!source.isAbsolute() || !Files.isRegularFile(source, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || Files.size(source) > 2 * 1024 * 1024) {
            throw new IllegalArgumentException("J16 source catalog must be a bounded absolute regular file");
        }
        byte[] bytes = Files.readAllBytes(source);
        if (bytes.length < 2 || bytes.length > 2 * 1024 * 1024) {
            throw new IllegalArgumentException("J16 source catalog changed or exceeds its bound");
        }
        Files.write(destination, bytes, java.nio.file.StandardOpenOption.CREATE_NEW);
        Files.setPosixFilePermissions(destination, java.nio.file.attribute.PosixFilePermissions.fromString("r--------"));
    }

    Path writeJavaOptionsArgFile(Path destination) throws java.io.IOException {
        return localAuth != null ? localAuth.writeJavaOptionsArgFile(destination)
                : gateway.writeJavaOptionsArgFile(destination);
    }

    void configure(Map<String, String> environment) {
        environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
        environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
        environment.put("MEDIA_DEV_IDENTITY_ENABLED", "false");
        environment.remove("MEDIA_DEV_JWT_HMAC_SECRET");
        if (localAuth != null) {
            environment.putAll(localEnvironment);
            return;
        }
        for (String key : List.of("MEDIA_OIDC_ISSUER", "MEDIA_OIDC_JWKS_URI", "MEDIA_OIDC_AUDIENCE",
                "MEDIA_OIDC_TENANT_CLAIM", "MEDIA_OIDC_PERMISSION_CLAIMS",
                "MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT", "MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_ID",
                "MEDIA_DEV_LICENSE_REGISTRAR_TOKEN_URL", "MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_SECRET_FILE",
                "MEDIA_DEV_LICENSE_INPUT_SUBJECT", "MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE",
                "MEDIA_DEV_LICENSE_EVIDENCE_ROOT")) environment.put(key, required(key));
        environment.put("MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE", catalogSnapshot.toString());
        MediaDevJ16CatalogPreflight.verify(environment);
        environment.put("MEDIA_OIDC_REQUIRED", "true");
        environment.put("MEDIA_OIDC_CLOCK_SKEW_SECONDS", "30");
        environment.put("AUTH_GATEWAY_URL", gateway.baseUrl());
        environment.put("JAVA_TOOL_OPTIONS", gateway.javaToolOptions());
        environment.put("MEDIA_FIXTURE_EXPECTED_WORKSPACE_ID", workspace);
    }

    String ownerToken() throws Exception { refresh(); return ownerToken; }
    String registrarToken() throws Exception { refresh(); return registrarToken; }
    private void refresh() throws Exception {
        if (System.nanoTime() >= tokenUntil) {
            if (localAuth != null) { refreshLocalTokens(); return; }
            ownerToken = token("INPUT");
            registrarToken = token("REGISTRAR");
            tokenUntil = System.nanoTime() + Duration.ofSeconds(180).toNanos();
        }
    }

    private void refreshLocalTokens() throws Exception {
        ownerToken = localAuth.token(List.of("media:artifact:create", "media:artifact:write", "media:artifact:read",
                "media:artifact:derive", "media:project:dev:create", "media:project:dev:read", "media:project:dev:write",
                "media:job:create", "media:job:read"), 300);
        registrarToken = localAuth.syntheticLicenseRegistrarToken(TENANT, localRegistrarSubject, 300);
        tokenUntil = System.nanoTime() + Duration.ofSeconds(180).toNanos();
    }

    String register(int port, String artifact, String version, String catalog) throws Exception {
        JsonNode result = post(port, TENANT, registrarToken(), "/dev/v1/rights/license-registrations",
                Map.of("catalogEntryId", catalog, "artifactId", artifact, "artifactVersionId", version), 201);
        if (!"VERIFIED_LICENSE".equals(result.path("origin").asString())) throw new AssertionError("J16 license origin");
        return result.path("attestationId").asString();
    }

    void revoke(int port, String attestation) throws Exception {
        JsonNode result = post(port, TENANT, registrarToken(), "/dev/v1/rights/license-registrations/" + attestation + "/revoke",
                Map.of("reason", "J16 scoped license revocation test"), 200);
        if (!"REVOKED".equals(result.path("status").asString())) throw new AssertionError("J16 license not revoked");
    }

    static Source source() throws Exception {
        Path root = repositoryRoot();
        Path dir = root.resolve("examples/media-reference-pack");
        byte[] wav = Files.readAllBytes(dir.resolve("j16-generated-stock-v2/stock-speech.wav"));
        byte[] mp4 = Files.readAllBytes(dir.resolve("j16-animated-stock-v3/source.mp4"));
        if (!sha256(wav).equals("1ce6942625a39df70e2663907111cc661a542127fa86a67abfd55a888e7d5fbe")
                || !sha256(mp4).equals("b6ccabfd2382b2756e9eacd35ee470751965dafdbfc365d19b65fcb649b2b774")) {
            throw new AssertionError("J16 pinned source changed");
        }
        return new Source(wav, mp4);
    }

    /** Exact v4 artifacts admitted by the source-bound animated-dub route. */
    static Source animatedSource() throws Exception {
        Path dir = repositoryRoot().resolve("examples/media-reference-pack/j16-animated-stock-v4");
        byte[] wav = Files.readAllBytes(dir.resolve("stock-speech.wav"));
        byte[] mp4 = Files.readAllBytes(dir.resolve("source.mp4"));
        if (!sha256(wav).equals("ba21aa680fa6aec37873c49f4a0c9ac58285e1128f321bc65bbfab124ac01fc5")
                || !sha256(mp4).equals("5c0dea9cb2ab1217d6714175bfaa3946933ec06ac32871da53df66a918d896a6")) {
            throw new AssertionError("J16 pinned animated source changed");
        }
        return new Source(wav, mp4);
    }

    private static Path repositoryRoot() {
        for (Path root = Path.of("").toAbsolutePath(); root != null; root = root.getParent()) {
            if (Files.isRegularFile(root.resolve("examples/media-reference-pack/j16-generated-stock-v2/manifest.json"))) {
                return root;
            }
        }
        throw new AssertionError("J16 source root missing");
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing " + key);
        return value;
    }

    private static String token(String role) throws Exception {
        String prefix = "MEDIA_DEV_LICENSE_" + role + "_";
        URI endpoint = URI.create(required(prefix + "TOKEN_URL"));
        if (!"http".equals(endpoint.getScheme()) || !"127.0.0.1".equals(endpoint.getHost())) {
            throw new IllegalStateException("J16 requires the local OIDC token endpoint");
        }
        Path secretFile = Path.of(required(prefix + "CLIENT_SECRET_FILE"));
        if (!secretFile.isAbsolute() || Files.isSymbolicLink(secretFile) || !Files.isRegularFile(secretFile)) {
            throw new IllegalStateException("J16 local client secret file unavailable");
        }
        String secret = Files.readString(secretFile).strip();
        if (secret.isEmpty()) throw new IllegalStateException("J16 local client secret file is empty");
        String basic = Base64.getEncoder().encodeToString((required(prefix + "CLIENT_ID") + ":" + secret)
                .getBytes(StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(15))
                .header("Authorization", "Basic " + basic).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials")).build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new AssertionError("J16 local OIDC HTTP " + response.statusCode());
        String token = JSON.readTree(response.body()).path("access_token").asString();
        if (token.isBlank()) throw new AssertionError("J16 local OIDC token missing");
        return token;
    }

    @Override public void close() throws Exception {
        if (localAuth != null) { localAuth.close(); return; }
        gateway.close();
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        }
    }
}
