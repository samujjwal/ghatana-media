package com.ghatana.media.integration;

import com.ghatana.media.runtime.MediaVerifiedIdentityContracts;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.sun.net.httpserver.HttpServer;
import org.testcontainers.containers.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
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
    private MediaSharedAuthGatewayFixture authGateway;

    MediaDevIssuerHeadlessAuthFixture(
            PostgreSQLContainer<?> postgres, Path workDirectory, String run, String tenant, String subject)
            throws Exception {
        this(postgres, workDirectory, run, tenant, subject, Set.of());
    }

    MediaDevIssuerHeadlessAuthFixture(
            PostgreSQLContainer<?> postgres, Path workDirectory, String run, String tenant, String subject,
            Set<String> additionalMembershipScopes) throws Exception {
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
                    issuer, jwksUri, "ghatana-media", "workspace-membership");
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

    @Override
    public void close() throws Exception {
        Exception failure = null;
        if (authGateway != null) {
            try { authGateway.close(); }
            catch (Exception closeFailure) { failure = closeFailure; }
            authGateway = null;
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
