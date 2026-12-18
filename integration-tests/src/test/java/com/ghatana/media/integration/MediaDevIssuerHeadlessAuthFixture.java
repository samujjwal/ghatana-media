package com.ghatana.media.integration;

import com.ghatana.media.runtime.MediaVerifiedIdentityContracts;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.testcontainers.containers.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpResponse;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Isolated OIDC and exact Shared workspace scopes for the headless restart journey. */
final class MediaDevIssuerHeadlessAuthFixture implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> JOURNEY_MEMBERSHIP_SCOPES = Set.of(
            "media.operation-slice.list-projects.v1",
            "media.operation-slice.begin-upload.v1",
            "media.operation-slice.append-upload-chunk.v1",
            "media.operation-slice.complete-upload.v1",
            "media.operation-slice.submit-job.v1");

    private final PostgreSQLContainer<?> postgres;
    private final String tenant;
    private final String subject;
    private final String authSchema;
    private String issuer;
    private String principal;
    private String workspace;
    private RSAKey signingKey;
    private HttpServer idp;
    private HttpServer registrarTokenEndpoint;
    private String registrarSecret;
    private HttpServer productLicenseRegistrarTokenEndpoint;
    private String productLicenseRegistrarSecret;
    private MediaSharedAuthGatewayFixture authGateway;

    MediaDevIssuerHeadlessAuthFixture(
            PostgreSQLContainer<?> postgres, Path workDirectory, String run, String tenant, String subject)
            throws Exception {
        this(postgres, workDirectory, run, tenant, subject, Set.of());
    }

    MediaDevIssuerHeadlessAuthFixture(
            PostgreSQLContainer<?> postgres, Path workDirectory, String run, String tenant, String subject,
            Set<String> additionalMembershipScopes) throws Exception {
        this(postgres, workDirectory, run, tenant, subject, additionalMembershipScopes, 1_000);
    }

    MediaDevIssuerHeadlessAuthFixture(
            PostgreSQLContainer<?> postgres, Path workDirectory, String run, String tenant, String subject,
            Set<String> additionalMembershipScopes, int requestsPerMinute) throws Exception {
        this.postgres = postgres;
        this.tenant = tenant;
        this.subject = subject;
        this.authSchema = "media_auth_" + run;
        try {
            createAuthSchema(authSchema);
            signingKey = new RSAKeyGenerator(2048).keyID("media-dev-headless-" + run).generate();
            idp = MediaDevProjectTimelineRestartIT.oidcJwksServer(signingKey);
            issuer = "http://127.0.0.1:" + idp.getAddress().getPort() + "/issuer";
            String jwksUri = "http://127.0.0.1:" + idp.getAddress().getPort() + "/jwks";
            principal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject);
            workspace = com.ghatana.media.launcher.MediaDevProjectTimelineRuntime
                    .developmentWorkspaceId(tenant, principal);

            String authJdbcUrl = schemaJdbcUrl(authSchema);
            MediaSharedAuthGatewayFixture.migrate(authJdbcUrl, postgres.getUsername(), postgres.getPassword());
            Instant membershipNow = Instant.now();
            Set<String> membershipScopes = new LinkedHashSet<>(JOURNEY_MEMBERSHIP_SCOPES);
            membershipScopes.addAll(additionalMembershipScopes);
            MediaSharedAuthGatewayFixture.insertMembershipRevision(
                    authJdbcUrl, postgres.getUsername(), postgres.getPassword(), tenant, principal, workspace,
                    UUID.nameUUIDFromBytes(("media-dev-headless-membership-" + run)
                            .getBytes(StandardCharsets.UTF_8)).toString(),
                    1, "ACTIVE", membershipNow.minusSeconds(1),
                    membershipNow.plusSeconds(3600), null, membershipScopes);
            authGateway = MediaSharedAuthGatewayFixture.start(workDirectory, authJdbcUrl,
                    postgres.getUsername(), postgres.getPassword(), MediaDevProjectTimelineRestartIT.freePort(),
                    issuer, jwksUri, "ghatana-media", "workspace-membership", null, 900, requestsPerMinute);
        } catch (Exception failure) {
            try {
                close();
            } catch (Exception cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    String issuer() { return issuer; }

    String principal() { return principal; }

    String subject() { return subject; }

    String workspace() { return workspace; }

    /** Give one additional synthetic uploader only its own isolated workspace and upload scopes. */
    String registerUploadOwner(String uploadSubject) throws Exception {
        String owner = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, uploadSubject);
        String ownerWorkspace = com.ghatana.media.launcher.MediaDevProjectTimelineRuntime
                .developmentWorkspaceId(tenant, owner);
        Instant now = Instant.now();
        MediaSharedAuthGatewayFixture.insertMembershipRevision(schemaJdbcUrl(authSchema), postgres.getUsername(),
                postgres.getPassword(), tenant, owner, ownerWorkspace, UUID.randomUUID().toString(),
                1, "ACTIVE", now.minusSeconds(1), now.plusSeconds(3600), null, Set.of(
                        "media.operation-slice.list-projects.v1", "media.operation-slice.begin-upload.v1",
                        "media.operation-slice.append-upload-chunk.v1", "media.operation-slice.complete-upload.v1"));
        return ownerWorkspace;
    }

    void reviseOwnerMembership(String run, long revision, Set<String> scopes, Instant issuedAt, Instant expiresAt)
            throws Exception {
        MediaSharedAuthGatewayFixture.insertMembershipRevision(schemaJdbcUrl(authSchema), postgres.getUsername(),
                postgres.getPassword(), tenant, principal, workspace,
                UUID.nameUUIDFromBytes(("media-dev-headless-membership-" + run)
                        .getBytes(StandardCharsets.UTF_8)).toString(),
                revision, "ACTIVE", issuedAt, expiresAt, null, scopes);
    }

    String ownerToken() {
        return token(List.of("media:artifact:create", "media:artifact:write", "media:artifact:read",
                "media:job:create", "media:job:read", "media:project:dev:read"));
    }

    String token(List<String> permissions) {
        return tokenForTenant(tenant, subject, permissions);
    }

    String token(List<String> permissions, long validitySeconds) {
        return tokenForTenant(tenant, subject, permissions, validitySeconds);
    }

    /**
     * Issues a synthetic, locally signed token with the human explorer client claim for route integration tests.
     * This simulates a verified claim shape; it is not evidence of an actual PKCE login or human rights.
     */
    String syntheticHumanExplorerToken(List<String> permissions, long validitySeconds) {
        return syntheticHumanExplorerToken(tenant, subject, permissions, validitySeconds);
    }

    String syntheticHumanExplorerToken(String tokenTenant, String tokenSubject, List<String> permissions,
            long validitySeconds) {
        if (validitySeconds <= 0) throw new IllegalArgumentException("OIDC test-token lifetime must be positive");
        try {
            Instant now = Instant.now();
            JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(issuer).audience("ghatana-media").subject(tokenSubject)
                    .issueTime(java.util.Date.from(now))
                    .expirationTime(java.util.Date.from(now.plusSeconds(validitySeconds)))
                    .notBeforeTime(java.util.Date.from(now.minusSeconds(1)))
                    .claim("typ", "Bearer").claim("tenant_id", tokenTenant).claim("tenantId", tokenTenant)
                    .claim("media_tenant", List.of(tokenTenant)).claim("purpose", "workspace-membership")
                    .claim("jti", UUID.randomUUID().toString()).claim("permissions", permissions)
                    .claim("azp", "ghatana-media-explorer").build();
            SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256)
                    .type(JOSEObjectType.JWT).keyID(signingKey.getKeyID()).build(), claims);
            signed.sign(new RSASSASigner(signingKey));
            return signed.serialize();
        } catch (Exception failure) {
            throw new IllegalStateException("Could not issue synthetic explorer OIDC test token", failure);
        }
    }

    TestMember addMember(String memberTenant, String memberSubject, Set<String> additionalMembershipScopes)
            throws Exception {
        String memberPrincipal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, memberSubject);
        String memberWorkspace = com.ghatana.media.launcher.MediaDevProjectTimelineRuntime
                .developmentWorkspaceId(memberTenant, memberPrincipal);
        Instant issuedAt = Instant.now().minusSeconds(1);
        Set<String> scopes = new LinkedHashSet<>(JOURNEY_MEMBERSHIP_SCOPES);
        scopes.addAll(additionalMembershipScopes);
        MediaSharedAuthGatewayFixture.insertMembershipRevision(schemaJdbcUrl(authSchema),
                postgres.getUsername(), postgres.getPassword(), memberTenant, memberPrincipal, memberWorkspace,
                UUID.nameUUIDFromBytes(("media-dev-headless-membership:" + authSchema + ":" + memberTenant + ":"
                        + memberSubject).getBytes(StandardCharsets.UTF_8)).toString(),
                1, "ACTIVE", issuedAt, issuedAt.plusSeconds(3600), null, scopes);
        return new TestMember(memberTenant, memberSubject, memberPrincipal, memberWorkspace);
    }

    record TestMember(String tenant, String subject, String principal, String workspace) { }

    String tokenForTenant(String tokenTenant, String tokenSubject, List<String> permissions) {
        return tokenForTenant(tokenTenant, tokenSubject, permissions, 300);
    }

    String tokenForTenant(
            String tokenTenant, String tokenSubject, List<String> permissions, long validitySeconds) {
        try {
            return MediaDevProjectTimelineRestartIT.issueOidcToken(
                    signingKey, issuer, tokenTenant, tokenSubject, permissions, validitySeconds);
        } catch (Exception failure) {
            throw new IllegalStateException("Could not issue isolated OIDC test token", failure);
        }
    }

    String otherOwnerToken(String otherSubject, List<String> permissions) {
        return tokenForTenant(tenant, otherSubject, permissions);
    }

    Path writeJavaOptionsArgFile(Path destination) throws java.io.IOException {
        return authGateway.writeJavaOptionsArgFile(destination);
    }

    void configure(Map<String, String> environment) {
        environment.put("MEDIA_DEV_IDENTITY_ENABLED", "false");
        environment.remove("MEDIA_DEV_JWT_HMAC_SECRET");
        environment.put("MEDIA_OIDC_ISSUER", issuer);
        environment.put("MEDIA_OIDC_AUDIENCE", "ghatana-media");
        environment.put("MEDIA_OIDC_JWKS_URI", "http://127.0.0.1:" + idp.getAddress().getPort() + "/jwks");
        environment.put("MEDIA_OIDC_TENANT_CLAIM", "tenant_id");
        environment.put("MEDIA_OIDC_PERMISSION_CLAIMS", "permissions");
        environment.put("MEDIA_OIDC_CLOCK_SKEW_SECONDS", "0");
        environment.put("MEDIA_OIDC_REQUIRED", "true");
        environment.put("MEDIA_FIXTURE_EXPECTED_WORKSPACE_ID", workspace);
        environment.put("AUTH_GATEWAY_URL", authGateway.baseUrl());
        environment.put("JAVA_TOOL_OPTIONS", authGateway.javaToolOptions());
    }

    void addGatewayTrust(java.security.KeyStore destination) throws Exception {
        authGateway.addTrustedCertificates(destination);
    }

    void configureLicenseRegistrar(Map<String, String> environment, String registrarSubject, Path secretFile)
            throws Exception {
        if (registrarTokenEndpoint != null) throw new IllegalStateException("license registrar fixture already configured");
        registrarSecret = "test-only-license-registrar-secret-" + UUID.randomUUID();
        Files.writeString(secretFile, registrarSecret, StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(secretFile, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException ignored) {
            // Test hosts without POSIX ACLs still use an isolated temporary file.
        }
        registrarTokenEndpoint = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        registrarTokenEndpoint.createContext("/token", exchange -> {
            try {
                String form = new String(exchange.getRequestBody().readNBytes(8193), StandardCharsets.UTF_8);
                Map<String, String> fields = new java.util.HashMap<>();
                for (String pair : form.split("&", -1)) {
                    int separator = pair.indexOf('=');
                    if (separator < 0) continue;
                    fields.put(URLDecoder.decode(pair.substring(0, separator), StandardCharsets.UTF_8),
                            URLDecoder.decode(pair.substring(separator + 1), StandardCharsets.UTF_8));
                }
                if (!"POST".equals(exchange.getRequestMethod())
                        || !"client_credentials".equals(fields.get("grant_type"))
                        || !"media-license-source-registrar".equals(fields.get("client_id"))
                        || !registrarSecret.equals(fields.get("client_secret"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                String token = MediaDevProjectTimelineRestartIT.issueOidcToken(signingKey, issuer, tenant,
                        registrarSubject, List.of("media:source-rights:dev:license-register"), 300,
                        "media-license-source-registrar");
                byte[] response = ("{\"access_token\":\"" + token
                        + "\",\"token_type\":\"Bearer\",\"expires_in\":300}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                try (var output = exchange.getResponseBody()) { output.write(response); }
            } catch (Exception failure) {
                try { exchange.sendResponseHeaders(500, -1); }
                catch (Exception ignored) { }
            } finally {
                exchange.close();
            }
        });
        registrarTokenEndpoint.start();
        environment.put("MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT", registrarSubject);
        environment.put("MEDIA_DEV_LICENSE_INPUT_SUBJECT", "storyboard-test-license-ingester-unused");
        environment.put("MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_ID", "media-license-source-registrar");
        environment.put("MEDIA_DEV_LICENSE_REGISTRAR_TOKEN_URL",
                "http://127.0.0.1:" + registrarTokenEndpoint.getAddress().getPort() + "/token");
        environment.put("MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_SECRET_FILE", secretFile.toAbsolutePath().toString());
    }

    /** Configures a distinct TEST workload identity for the product license-ingestion path. */
    void configureProductLicenseRegistrar(
            Map<String, String> environment, String registrarSubject, Path secretFile) throws Exception {
        if (productLicenseRegistrarTokenEndpoint != null) {
            throw new IllegalStateException("product license registrar fixture already configured");
        }
        productLicenseRegistrarSecret = "test-only-product-license-registrar-secret-" + UUID.randomUUID();
        Files.writeString(secretFile, productLicenseRegistrarSecret, StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(secretFile,
                    Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException ignored) {
            // Test hosts without POSIX ACLs still use an isolated temporary file.
        }
        productLicenseRegistrarTokenEndpoint = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        productLicenseRegistrarTokenEndpoint.createContext("/token", exchange -> {
            try {
                String form = new String(exchange.getRequestBody().readNBytes(8193), StandardCharsets.UTF_8);
                Map<String, String> fields = new java.util.HashMap<>();
                for (String pair : form.split("&", -1)) {
                    int separator = pair.indexOf('=');
                    if (separator < 0) continue;
                    fields.put(URLDecoder.decode(pair.substring(0, separator), StandardCharsets.UTF_8),
                            URLDecoder.decode(pair.substring(separator + 1), StandardCharsets.UTF_8));
                }
                if (!"POST".equals(exchange.getRequestMethod())
                        || !"client_credentials".equals(fields.get("grant_type"))
                        || !"media-license-registrar".equals(fields.get("client_id"))
                        || !productLicenseRegistrarSecret.equals(fields.get("client_secret"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                String token = MediaDevProjectTimelineRestartIT.issueOidcToken(signingKey, issuer, tenant,
                        registrarSubject, List.of("media:source-rights:license-register",
                                "media:source-rights:license-revoke"), 300,
                        "media-license-registrar");
                byte[] response = ("{\"access_token\":\"" + token
                        + "\",\"token_type\":\"Bearer\",\"expires_in\":300}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                try (var output = exchange.getResponseBody()) { output.write(response); }
            } catch (Exception failure) {
                try { exchange.sendResponseHeaders(500, -1); }
                catch (Exception ignored) { }
            } finally {
                exchange.close();
            }
        });
        productLicenseRegistrarTokenEndpoint.start();
        environment.put("MEDIA_LICENSE_REGISTRAR_SUBJECT", registrarSubject);
        environment.put("MEDIA_LICENSE_REGISTRAR_CLIENT_ID", "media-license-registrar");
        environment.put("MEDIA_LICENSE_REGISTRAR_TOKEN_URL",
                "http://127.0.0.1:" + productLicenseRegistrarTokenEndpoint.getAddress().getPort() + "/token");
        environment.put("MEDIA_LICENSE_REGISTRAR_CLIENT_SECRET_FILE", secretFile.toAbsolutePath().toString());
    }

    String syntheticLicenseRegistrarToken(String tokenTenant, String registrarSubject, long validitySeconds)
            throws Exception {
        return MediaDevProjectTimelineRestartIT.issueOidcToken(signingKey, issuer, tokenTenant, registrarSubject,
                List.of("media:source-rights:dev:license-register"), validitySeconds,
                "media-license-source-registrar");
    }

    void assertExactSubmitScope(String token) throws Exception {
        HttpResponse<String> submit = authGateway.resolveMembership(
                token, tenant, workspace, "media.operation-slice.submit-job.v1");
        assertThat(submit.statusCode()).as(submit.body()).isEqualTo(200);
        JsonNode submitBody = JSON.readTree(submit.body());
        assertThat(submitBody.path("decision").asString()).isEqualTo("ALLOWED");
        assertThat(submitBody.path("grantedScopes").get(0).asString())
                .isEqualTo("media.operation-slice.submit-job.v1");

        HttpResponse<String> canonicalSubmit = authGateway.resolveMembership(
                token, tenant, workspace, "media.operation.job.submit.v1");
        assertThat(canonicalSubmit.statusCode()).as(canonicalSubmit.body()).isEqualTo(200);
        JsonNode canonicalSubmitBody = JSON.readTree(canonicalSubmit.body());
        assertThat(canonicalSubmitBody.path("decision").asString()).isEqualTo("DENIED");
        assertThat(canonicalSubmitBody.path("grantedScopes").isEmpty()).isTrue();
    }

    void selectWorkspaceContext(int port, String token) throws Exception {
        MediaDevProjectTimelineRestartIT.selectWorkspaceContext(port, tenant, token, workspace);
    }

    String continuationStatusCounts() { return authGateway.continuationStatusCounts(); }

    String membershipStatusCounts() { return authGateway.membershipStatusCounts(); }

    HttpResponse<String> resolveMembership(String token, String scope) throws Exception {
        return authGateway.resolveMembership(token, tenant, workspace, scope);
    }

    void selectWorkspaceContext(int port, String token, String tokenTenant, String tokenWorkspace) throws Exception {
        MediaDevProjectTimelineRestartIT.selectWorkspaceContext(port, tokenTenant, token, tokenWorkspace);
    }

    @Override
    public void close() throws Exception {
        Exception failure = null;
        if (authGateway != null) {
            try { authGateway.close(); }
            catch (Exception closeFailure) { failure = closeFailure; }
            authGateway = null;
        }
        if (registrarTokenEndpoint != null) {
            try { registrarTokenEndpoint.stop(0); }
            catch (RuntimeException closeFailure) {
                if (failure == null) failure = closeFailure;
                else failure.addSuppressed(closeFailure);
            }
            registrarTokenEndpoint = null;
        }
        if (productLicenseRegistrarTokenEndpoint != null) {
            try { productLicenseRegistrarTokenEndpoint.stop(0); }
            catch (RuntimeException closeFailure) {
                if (failure == null) failure = closeFailure;
                else failure.addSuppressed(closeFailure);
            }
            productLicenseRegistrarTokenEndpoint = null;
        }
        if (idp != null) {
            try { idp.stop(0); }
            catch (RuntimeException closeFailure) {
                if (failure == null) failure = closeFailure;
                else failure.addSuppressed(closeFailure);
            }
            idp = null;
        }
        dropAuthSchema(authSchema);
        if (failure != null) throw failure;
    }

    private void createAuthSchema(String schema) throws Exception {
        validateSchema(schema);
        try (var connection = DriverManager.getConnection(
                     postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA \"" + schema + "\"");
        }
    }

    private String schemaJdbcUrl(String schema) {
        validateSchema(schema);
        return postgres.getJdbcUrl() + (postgres.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + schema;
    }

    private void validateSchema(String schema) {
        if (schema == null || !schema.matches("media_auth_[a-f0-9]{32}")) {
            throw new IllegalArgumentException("Invalid Media Auth Gateway schema");
        }
    }

    private void dropAuthSchema(String schema) {
        if (schema == null || !schema.matches("media_auth_[a-f0-9]{32}")) return;
        try (var connection = DriverManager.getConnection(
                     postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        } catch (Exception ignored) { }
    }
}
