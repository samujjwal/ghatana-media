package com.ghatana.media.integration;

import com.ghatana.media.runtime.MediaVerifiedIdentityContracts;
import org.testcontainers.containers.PostgreSQLContainer;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Synthetic, distinct OIDC identities for exercising the assigned-review contract. */
final class MediaDevReviewIdentities implements AutoCloseable {
    private final MediaDevIssuerHeadlessAuthFixture auth;
    private final String tenant;
    private final Map<String, String> subjects = new HashMap<>();
    final String uploader, reviewer, intruder, confirmer;

    MediaDevReviewIdentities(PostgreSQLContainer<?> postgres, Path services, String tenant, String run) throws Exception {
        this(postgres, services, tenant, run, java.util.Set.of());
    }

    MediaDevReviewIdentities(PostgreSQLContainer<?> postgres, Path services, String tenant, String run,
            java.util.Set<String> additionalScopes) throws Exception {
        this.tenant = tenant;
        String uploaderSubject = "test-principal-uploader-" + run;
        var scopes = new java.util.HashSet<>(additionalScopes);
        scopes.add("media.operation.artifact.derive.v1");
        auth = new MediaDevIssuerHeadlessAuthFixture(postgres, services.resolve("shared-auth"),
                UUID.randomUUID().toString().replace("-", ""), tenant, uploaderSubject,
                scopes);
        uploader = principal(uploaderSubject);
        reviewer = principal("test-principal-reviewer-" + run);
        intruder = principal("test-principal-intruder-" + run);
        confirmer = principal("test-principal-confirmer-" + run);
    }

    private String principal(String subject) {
        String principal = MediaVerifiedIdentityContracts.oidcPrincipalId(auth.issuer(), subject);
        subjects.put(principal, subject);
        return principal;
    }

    String token(String principal, String... extraPermissions) { return tokenForTenant(tenant, principal, extraPermissions); }

    String tokenForTenant(String tokenTenant, String principal, String... extraPermissions) {
        String subject = subjects.get(principal);
        if (subject == null) throw new IllegalArgumentException("Unknown test review principal");
        var permissions = new ArrayList<>(List.of("media:project:dev:create", "media:project:dev:read",
                "media:project:dev:write", "media:artifact:create", "media:artifact:write", "media:artifact:read"));
        permissions.addAll(List.of(extraPermissions));
        // This signs a synthetic claim shape for test routing. It conveys no actual human approval.
        return auth.syntheticHumanExplorerToken(tokenTenant, subject, List.copyOf(permissions), 300);
    }

    void configure(Map<String, String> environment) {
        auth.configure(environment);
        // DEV intake requires local identity mode. All requests still use the verified OIDC fixture;
        // no DEV-HMAC token is issued by these tests.
        environment.put("MEDIA_DEV_IDENTITY_ENABLED", "true");
        environment.put("MEDIA_OIDC_REQUIRED", "false");
        environment.put("MEDIA_DEV_JWT_HMAC_SECRET", UUID.randomUUID() + "-unused-test-dev-key");
    }
    void selectWorkspace(int port) throws Exception { auth.selectWorkspaceContext(port, token(uploader)); }
    @Override public void close() throws Exception { auth.close(); }
}
