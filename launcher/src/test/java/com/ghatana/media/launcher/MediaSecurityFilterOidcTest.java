package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.IdentityContinuationGateway;
import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;
import com.ghatana.media.launcher.oidc.OidcConfig;
import com.ghatana.media.launcher.oidc.OidcJwksCache;
import com.ghatana.media.launcher.oidc.OidcTestSupport;
import com.ghatana.media.launcher.oidc.OidcTestSupport.FakeIdp;
import com.ghatana.media.launcher.oidc.OidcTestSupport.TestClock;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.time.Instant;
import java.util.Optional;

import static com.ghatana.media.launcher.oidc.OidcTestSupport.AUDIENCE;
import static com.ghatana.media.launcher.oidc.OidcTestSupport.ISSUER;
import static com.ghatana.media.launcher.oidc.OidcTestSupport.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("Media security filter with an OIDC identity provider")
class MediaSecurityFilterOidcTest {
    private static final String DEV_SECRET = "dev-only-secret-value-at-least-32-bytes";
    private static final String DEV_ISSUER = "urn:ghatana:media:dev-only";
    private static final String DEV_AUDIENCE = "ghatana-media-dev";

    private RSAKey key;
    private FakeIdp idp;
    private TestClock clock;
    private OidcAccessTokenVerifier verifier;

    @BeforeEach
    void setUp() {
        key = OidcTestSupport.rsa("rsa-1");
        idp = new FakeIdp(OidcTestSupport.jwks(key.toPublicJWK()));
        clock = new TestClock();
        OidcConfig config = OidcConfig.of(ISSUER, AUDIENCE, null);
        verifier = new OidcAccessTokenVerifier(config, new OidcJwksCache(config, idp, clock), clock);
    }

    private MediaSecurityFilter production(HttpHandler delegate) {
        return new MediaSecurityFilter(delegate, "production", Map.of(
                OidcConfig.REQUIRED, "true",
                OidcConfig.ISSUER, ISSUER,
                OidcConfig.AUDIENCE, AUDIENCE,
                "MEDIA_API_KEY", "k"), clock, verifier);
    }

    private MediaSecurityFilter dev(HttpHandler delegate) {
        Map<String, String> environment = new HashMap<>();
        environment.put("MEDIA_DEV_IDENTITY_ENABLED", "true");
        environment.put("MEDIA_DEV_JWT_HMAC_SECRET", DEV_SECRET);
        return new MediaSecurityFilter(delegate, "dev", environment, clock, verifier);
    }

    private MediaSecurityFilter oidcOnlyDev(HttpHandler delegate) {
        return new MediaSecurityFilter(delegate, "dev", Map.of(
                OidcConfig.REQUIRED, "true",
                OidcConfig.ISSUER, ISSUER,
                OidcConfig.AUDIENCE, AUDIENCE,
                "MEDIA_DEV_IDENTITY_ENABLED", "false"), clock, verifier);
    }

    private JWTClaimsSet.Builder claims() { return OidcTestSupport.claims(NOW); }

    private String token(JWTClaimsSet claims) { return OidcTestSupport.signRs256(key, claims); }

    private static String devToken(String subject) throws Exception {
        String header = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(("{\"sub\":\"" + subject
                + "\",\"tenant_id\":\"tenant-dev\",\"iss\":\"" + DEV_ISSUER + "\",\"aud\":\"" + DEV_AUDIENCE
                + "\",\"dev_only\":true,\"exp\":" + NOW.plusSeconds(120).getEpochSecond()
                + ",\"permissions\":[\"media:job:read\",\"media:project:dev:read\"]}").getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(DEV_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String input = header + "." + payload;
        return input + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(input.getBytes(StandardCharsets.US_ASCII)));
    }

    private static HttpExchange exchange(String method, String path, Map<String, String> headers) throws IOException {
        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestURI()).thenReturn(URI.create(path));
        when(exchange.getRequestMethod()).thenReturn(method);
        Map<String, Object> attributes = new HashMap<>();
        doAnswer(invocation -> {
            attributes.put(invocation.getArgument(0), invocation.getArgument(1));
            return null;
        }).when(exchange).setAttribute(anyString(), any());
        when(exchange.getAttribute(anyString())).thenAnswer(invocation -> attributes.get(invocation.getArgument(0)));
        Headers requestHeaders = new Headers();
        headers.forEach(requestHeaders::add);
        when(exchange.getRequestHeaders()).thenReturn(requestHeaders);
        when(exchange.getResponseBody()).thenReturn(new ByteArrayOutputStream());
        doNothing().when(exchange).sendResponseHeaders(anyInt(), anyLong());
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        return exchange;
    }

    private static Map<String, String> bearer(String token) {
        return Map.of("Authorization", "Bearer " + token, "X-Tenant-Id", "caller-chosen-tenant");
    }

    @Test
    void productionAdmitsAValidOidcTokenAndBindsTenantAndPrincipalFromClaimsNotHeaders() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        String bearerToken = token(claims().claim("azp", "ghatana-media-explorer").build());
        HttpExchange exchange = exchange("GET", "/api/v1/jobs", bearer(bearerToken));

        production(delegate).handle(exchange);

        ArgumentCaptor<HttpExchange> seen = ArgumentCaptor.forClass(HttpExchange.class);
        verify(delegate).handle(seen.capture());
        AuthenticatedPrincipal principal = MediaSecurityFilter.authenticatedPrincipal(seen.getValue());
        assertThat(principal.tenantId()).isEqualTo("tenant-a");
        assertThat(principal.principalId()).isEqualTo(
                MediaVerifiedIdentityContracts.oidcPrincipalId(ISSUER, "5b6c1c1e-0000-4000-8000-000000000001"));
        assertThat(principal.assurance()).isEqualTo(AssuranceSource.OIDC_VERIFIED);
        assertThat(principal.idpVerified()).isTrue();
        var identity = MediaSecurityFilter.verifiedIdentity(seen.getValue());
        assertThat(identity.assurance()).isEqualTo(AssuranceSource.OIDC_VERIFIED);
        assertThat(identity.issuer()).isEqualTo(ISSUER);
        assertThat(seen.getValue().getRequestHeaders().getFirst("X-Tenant-Id")).isEqualTo("tenant-a");
        assertThat(seen.getValue().getRequestHeaders().getFirst("X-Principal-Id")).isEqualTo(principal.principalId());
        assertThat(seen.getValue().getRequestHeaders().getFirst("Authorization")).isNull();
        assertThat(MediaSecurityFilter.isDevOnlyIdentity(seen.getValue())).isFalse();
        var credential = MediaSecurityFilter.verifiedOidcBearer(seen.getValue());
        assertThat(credential).isNotNull();
        assertThat(credential.token()).isEqualTo(bearerToken);
        assertThat(credential.identity()).isEqualTo(identity);
        assertThat(credential.identityEpoch()).isEqualTo(clock.instant().getEpochSecond());
        assertThat(credential.authorizedParty()).isEqualTo("ghatana-media-explorer");
        assertThat(credential.toString()).doesNotContain(bearerToken);
    }

    @Test
    void missingIssuedAtPreservesGeneralOidcAdmissionButRefusesMembershipResolution() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        HttpExchange exchange = exchange("GET", "/api/v1/jobs",
                bearer(token(claims().issueTime(null).build())));

        production(delegate).handle(exchange);

        ArgumentCaptor<HttpExchange> seen = ArgumentCaptor.forClass(HttpExchange.class);
        verify(delegate).handle(seen.capture());
        HttpExchange admittedExchange = seen.getValue();
        var credential = MediaSecurityFilter.verifiedOidcBearer(admittedExchange);
        assertThat(credential).isNotNull();
        assertThat(credential.identityEpoch()).isNull();

        AllowedMembershipGateway gateway = new AllowedMembershipGateway(clock, "workspace-selected");
        assertThat(new MediaSharedWorkspaceMembership(gateway, clock)
                .resolveCurrentSelectedWorkspace(admittedExchange, "workspace-selected")).isEmpty();
        assertThat(gateway.resolveRequest.get()).isNull();
    }

    @Test
    void sharedWorkspaceMembershipUsesOnlyOidcContextAndBindsExactWorkspaceAndScope() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        String bearerToken = token(claims().build());
        HttpExchange exchange = exchange("GET", "/api/v1/jobs", bearer(bearerToken));
        production(delegate).handle(exchange);
        ArgumentCaptor<HttpExchange> seen = ArgumentCaptor.forClass(HttpExchange.class);
        verify(delegate).handle(seen.capture());
        HttpExchange authenticatedExchange = seen.getValue();
        var identity = MediaSecurityFilter.verifiedIdentity(authenticatedExchange);
        Long identityEpoch = MediaSecurityFilter.verifiedOidcBearer(authenticatedExchange).identityEpoch();
        var gateway = new AllowedMembershipGateway(clock, "workspace-selected");
        var membership = new MediaSharedWorkspaceMembership(gateway, clock);

        var context = membership.checkSelectedWorkspace(authenticatedExchange, "workspace-selected");

        assertThat(context).isPresent();
        assertThat(gateway.createRequest.get().workspaceId()).isEqualTo("workspace-selected");
        assertThat(gateway.createRequest.get().requestedScopes())
                .containsExactly(MediaSharedWorkspaceMembership.LIST_PROJECTS_SCOPE);
        assertThat(gateway.createRequest.get().returnTargetRef())
                .isEqualTo(MediaSharedWorkspaceMembership.RETURN_TARGET);
        assertThat(gateway.completedBearer).isEqualTo(bearerToken);
        assertThat(gateway.readBearer).isEqualTo(bearerToken);
        assertThat(gateway.completedTenant).isEqualTo(identity.tenantId());
        assertThat(gateway.readTenant).isEqualTo(identity.tenantId());
        var bound = context.orElseThrow();
        assertThat(bound.workspaceId()).isEqualTo("workspace-selected");
        assertThat(bound.operationScope()).isEqualTo(MediaSharedWorkspaceMembership.LIST_PROJECTS_SCOPE);
        assertThat(bound.identityEpoch()).isEqualTo(identityEpoch);
        assertThat(bound.consumeForProjectList(identity, "workspace-selected", identityEpoch)).isTrue();
        assertThat(bound.consumeForProjectList(identity, "workspace-selected", identityEpoch)).isFalse();
        var mismatchedWorkspace = new MediaSharedWorkspaceMembership(
                new AllowedMembershipGateway(clock, "workspace-selected"), clock)
                .checkSelectedWorkspace(authenticatedExchange, "workspace-selected").orElseThrow();
        assertThat(mismatchedWorkspace.consumeForProjectList(identity, "workspace-substituted", identityEpoch)).isFalse();
        var mismatchedEpoch = new MediaSharedWorkspaceMembership(
                new AllowedMembershipGateway(clock, "workspace-selected"), clock)
                .checkSelectedWorkspace(authenticatedExchange, "workspace-selected").orElseThrow();
        assertThat(mismatchedEpoch.consumeForProjectList(identity, "workspace-selected", identityEpoch + 1)).isFalse();
    }

    @Test
    void sharedWorkspaceMembershipDirectResolutionUsesOnlyOidcContextAndBindsExactWorkspaceAndScope()
            throws Exception {
        String bearerToken = token(claims().build());
        HttpHandler delegate = mock(HttpHandler.class);
        HttpExchange exchange = exchange("GET", "/api/v1/jobs", bearer(bearerToken));
        production(delegate).handle(exchange);
        ArgumentCaptor<HttpExchange> seen = ArgumentCaptor.forClass(HttpExchange.class);
        verify(delegate).handle(seen.capture());
        HttpExchange authenticatedExchange = seen.getValue();
        var identity = MediaSecurityFilter.verifiedIdentity(authenticatedExchange);
        Long identityEpoch = MediaSecurityFilter.verifiedOidcBearer(authenticatedExchange).identityEpoch();
        var gateway = new AllowedMembershipGateway(clock, "workspace-selected");
        var membership = new MediaSharedWorkspaceMembership(gateway, clock);

        var context = membership.resolveCurrentSelectedWorkspace(authenticatedExchange, "workspace-selected");

        assertThat(context).isPresent();
        assertThat(gateway.resolveRequest.get().workspaceId()).isEqualTo("workspace-selected");
        assertThat(gateway.resolveRequest.get().requestedScopes())
                .containsExactly(MediaSharedWorkspaceMembership.LIST_PROJECTS_SCOPE);
        assertThat(gateway.resolvedBearer).isEqualTo(bearerToken);
        assertThat(gateway.resolvedTenant).isEqualTo(identity.tenantId());
        var bound = context.orElseThrow();
        assertThat(bound.workspaceId()).isEqualTo("workspace-selected");
        assertThat(bound.operationScope()).isEqualTo(MediaSharedWorkspaceMembership.LIST_PROJECTS_SCOPE);
        assertThat(bound.membershipRevision()).isEqualTo("revision-7");
        assertThat(bound.identityEpoch()).isEqualTo(identityEpoch);
        assertThat(bound.consumeForProjectList(identity, "workspace-selected", identityEpoch)).isTrue();
        assertThat(bound.consumeForProjectList(identity, "workspace-selected", identityEpoch)).isFalse();

        var mismatchedWorkspace = membership.resolveCurrentSelectedWorkspace(
                verifiedOidcExchange(), "workspace-selected").orElseThrow();
        assertThat(mismatchedWorkspace.consumeForProjectList(
                identity, "workspace-substituted", identityEpoch)).isFalse();
        var mismatchedIdentity = membership.resolveCurrentSelectedWorkspace(
                verifiedOidcExchange(), "workspace-selected").orElseThrow();
        var otherIdentity = new MediaVerifiedIdentityContracts.VerifiedIdentity(identity.issuer(),
                identity.subject() + "-other", identity.tenantId(), identity.authenticatedAt(), identity.assurance());
        assertThat(mismatchedIdentity.consumeForProjectList(otherIdentity, "workspace-selected", identityEpoch)).isFalse();
        var mismatchedEpoch = membership.resolveCurrentSelectedWorkspace(
                verifiedOidcExchange(), "workspace-selected").orElseThrow();
        assertThat(mismatchedEpoch.consumeForProjectList(identity, "workspace-selected", identityEpoch + 1)).isFalse();
    }

    @Test
    void sharedWorkspaceMembershipDirectResolutionIgnoresAdditionalGrants() throws Exception {
        HttpExchange exchange = verifiedOidcExchange();
        AllowedMembershipGateway gateway = new AllowedMembershipGateway(clock, "workspace-selected") {
            @Override AuthGatewayClient.WorkspaceMembershipResolutionOutcome resolveOutcome() {
                return resolutionOutcome(clock.instant(), AuthGatewayClient.MembershipDecision.ALLOWED,
                        List.of(MediaSharedWorkspaceMembership.LIST_PROJECTS_SCOPE,
                                "media.operation-slice.mutate-projects.v1"), clock.instant().plusSeconds(60));
            }
        };

        var evidence = new MediaSharedWorkspaceMembership(gateway, clock)
                .resolveCurrentSelectedWorkspace(exchange, "workspace-selected");

        assertThat(evidence).isPresent();
        var bound = evidence.orElseThrow();
        assertThat(bound.operationScope()).isEqualTo(MediaSharedWorkspaceMembership.LIST_PROJECTS_SCOPE);
        var identity = MediaSecurityFilter.verifiedIdentity(exchange);
        Long identityEpoch = MediaSecurityFilter.verifiedOidcBearer(exchange).identityEpoch();
        assertThat(bound.consumeForProjectList(identity, "workspace-selected", identityEpoch)).isTrue();
    }

    @Test
    void sharedWorkspaceMembershipDirectResolutionWithoutRequestedScopeProducesNoEvidence() throws Exception {
        AllowedMembershipGateway gateway = new AllowedMembershipGateway(clock, "workspace-selected") {
            @Override AuthGatewayClient.WorkspaceMembershipResolutionOutcome resolveOutcome() {
                return resolutionOutcome(clock.instant(), AuthGatewayClient.MembershipDecision.ALLOWED,
                        List.of("media.operation-slice.mutate-projects.v1"), clock.instant().plusSeconds(60));
            }
        };

        assertThat(new MediaSharedWorkspaceMembership(gateway, clock)
                .resolveCurrentSelectedWorkspace(verifiedOidcExchange(), "workspace-selected")).isEmpty();
    }

    @Test
    void producerOperationScopesAreRequestedSeparatelyFromUploadScopes() throws Exception {
        for (String operationScope : List.of(MediaSharedWorkspaceMembership.TRANSCRIPTION_SUBMISSION_SCOPE,
                MediaSharedWorkspaceMembership.SYNTHESIS_SCOPE,
                MediaSharedWorkspaceMembership.CAPTION_DRAFT_WRITE_SCOPE,
                MediaSharedWorkspaceMembership.CAPTION_VERSION_WRITE_SCOPE,
                MediaSharedWorkspaceMembership.VISION_ANALYSIS_SCOPE,
                MediaSharedWorkspaceMembership.MULTIMODAL_ANALYSIS_SCOPE,
                MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE,
                MediaSharedWorkspaceMembership.PROJECT_RENDER_SCOPE)) {
            AllowedMembershipGateway allowed = new AllowedMembershipGateway(clock, "workspace-selected");
            var result = new MediaSharedWorkspaceMembership(allowed, clock).resolveCurrentSelectedWorkspaceResult(
                    verifiedOidcExchange(), "workspace-selected", operationScope);

            assertThat(result).as(operationScope)
                    .isInstanceOf(MediaSharedWorkspaceMembership.DirectResolutionAllowed.class);
            assertThat(allowed.resolveRequest.get().requestedScopes()).as(operationScope)
                    .containsExactly(operationScope);

            AllowedMembershipGateway uploadOnly = new AllowedMembershipGateway(clock, "workspace-selected") {
                @Override AuthGatewayClient.WorkspaceMembershipResolutionOutcome resolveOutcome() {
                    return resolutionOutcome(clock.instant(), AuthGatewayClient.MembershipDecision.ALLOWED,
                            List.of(MediaSharedWorkspaceMembership.BEGIN_UPLOAD_SCOPE), clock.instant().plusSeconds(60));
                }
            };
            var denied = new MediaSharedWorkspaceMembership(uploadOnly, clock).resolveCurrentSelectedWorkspaceResult(
                    verifiedOidcExchange(), "workspace-selected", operationScope);
            assertThat(denied).as(operationScope)
                    .isNotInstanceOf(MediaSharedWorkspaceMembership.DirectResolutionAllowed.class);
        }
    }

    @Test
    void transcodeMembershipMeasuresOnlyAnActualGatewayRoundTrip() throws Exception {
        var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        try {
            var metrics = new MediaTranscodeAdmissionMetrics(registry);
            var gateway = new AllowedMembershipGateway(clock, "workspace-selected");
            var membership = new MediaSharedWorkspaceMembership(gateway, clock);
            var result = membership.resolveCurrentSelectedWorkspaceResult(
                    verifiedOidcExchange(), "workspace-selected", MediaSharedWorkspaceMembership.SUBMIT_JOB_SCOPE,
                    null, metrics);
            assertThat(result).isInstanceOf(MediaSharedWorkspaceMembership.DirectResolutionAllowed.class);
            assertThat(registry.get("media.transcode.admission.duration")
                    .tag("stage", "auth_gateway_round_trip").timer().count()).isEqualTo(1);
            membership.resolveCurrentSelectedWorkspaceResult((HttpExchange) null, "workspace-selected",
                    MediaSharedWorkspaceMembership.SUBMIT_JOB_SCOPE, null, metrics);
            assertThat(registry.get("media.transcode.admission.duration")
                    .tag("stage", "auth_gateway_round_trip").timer().count()).isEqualTo(1);
        } finally {
            registry.close();
        }
    }

    @Test
    void sharedWorkspaceMembershipDirectResolutionFailsClosedOnNonOidcStaleOrMismatchedResults()
            throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        HttpExchange viaDev = exchange("GET", "/dev/v1/context", Map.of(
                "Authorization", "Bearer " + devToken("dev-user")));
        dev(delegate).handle(viaDev);
        ArgumentCaptor<HttpExchange> seen = ArgumentCaptor.forClass(HttpExchange.class);
        verify(delegate).handle(seen.capture());
        AllowedMembershipGateway gateway = new AllowedMembershipGateway(clock, "workspace-selected");
        assertThat(new MediaSharedWorkspaceMembership(gateway, clock)
                .resolveCurrentSelectedWorkspace(seen.getValue(), "workspace-selected")).isEmpty();
        assertThat(gateway.resolveRequest.get()).isNull();

        AllowedMembershipGateway stale = new AllowedMembershipGateway(clock, "workspace-selected") {
            @Override AuthGatewayClient.WorkspaceMembershipResolutionOutcome resolveOutcome() {
                return resolutionOutcome(clock.instant().minusSeconds(31),
                        AuthGatewayClient.MembershipDecision.ALLOWED,
                        List.of(MediaSharedWorkspaceMembership.LIST_PROJECTS_SCOPE), clock.instant().plusSeconds(60));
            }
        };
        assertThat(new MediaSharedWorkspaceMembership(stale, clock)
                .resolveCurrentSelectedWorkspace(verifiedOidcExchange(), "workspace-selected")).isEmpty();

        AllowedMembershipGateway missingScope = new AllowedMembershipGateway(clock, "workspace-selected") {
            @Override AuthGatewayClient.WorkspaceMembershipResolutionOutcome resolveOutcome() {
                return resolutionOutcome(clock.instant(), AuthGatewayClient.MembershipDecision.ALLOWED,
                        List.of("media.operation-slice.mutate-projects.v1"), clock.instant().plusSeconds(60));
            }
        };
        assertThat(new MediaSharedWorkspaceMembership(missingScope, clock)
                .resolveCurrentSelectedWorkspace(verifiedOidcExchange(), "workspace-selected")).isEmpty();

        AllowedMembershipGateway denied = new AllowedMembershipGateway(clock, "workspace-selected") {
            @Override AuthGatewayClient.WorkspaceMembershipResolutionOutcome resolveOutcome() {
                return resolutionOutcome(null, AuthGatewayClient.MembershipDecision.DENIED, List.of(), null);
            }
        };
        assertThat(new MediaSharedWorkspaceMembership(denied, clock)
                .resolveCurrentSelectedWorkspace(verifiedOidcExchange(), "workspace-selected")).isEmpty();

        AllowedMembershipGateway expired = new AllowedMembershipGateway(clock, "workspace-selected") {
            @Override AuthGatewayClient.WorkspaceMembershipResolutionOutcome resolveOutcome() {
                Instant checkedAt = clock.instant();
                Instant expiresAt = checkedAt.plusSeconds(1);
                clock.advance(java.time.Duration.ofSeconds(2));
                return resolutionOutcome(checkedAt, AuthGatewayClient.MembershipDecision.ALLOWED,
                        List.of(MediaSharedWorkspaceMembership.LIST_PROJECTS_SCOPE), expiresAt);
            }
        };
        assertThat(new MediaSharedWorkspaceMembership(expired, clock)
                .resolveCurrentSelectedWorkspace(verifiedOidcExchange(), "workspace-selected")).isEmpty();
    }

    @Test
    void sharedWorkspaceMembershipFailsClosedOnNonOidcOrNonCurrentOutcome() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        HttpExchange viaDev = exchange("GET", "/dev/v1/context", Map.of(
                "Authorization", "Bearer " + devToken("dev-user")));
        dev(delegate).handle(viaDev);
        ArgumentCaptor<HttpExchange> seen = ArgumentCaptor.forClass(HttpExchange.class);
        verify(delegate).handle(seen.capture());
        AllowedMembershipGateway gateway = new AllowedMembershipGateway(clock, "workspace-selected");
        assertThat(new MediaSharedWorkspaceMembership(gateway, clock)
                .checkSelectedWorkspace(seen.getValue(), "workspace-selected")).isEmpty();
        assertThat(gateway.createRequest.get()).isNull();

        HttpHandler oidcDelegate = mock(HttpHandler.class);
        String bearerToken = token(claims().build());
        HttpExchange oidc = exchange("GET", "/api/v1/jobs", bearer(bearerToken));
        production(oidcDelegate).handle(oidc);
        ArgumentCaptor<HttpExchange> oidcSeen = ArgumentCaptor.forClass(HttpExchange.class);
        verify(oidcDelegate).handle(oidcSeen.capture());
        HttpExchange verifiedOidcExchange = oidcSeen.getValue();
        var stale = new AllowedMembershipGateway(clock, "workspace-selected") {
            @Override AuthGatewayClient.ContinuationOutcome readOutcome() {
                return outcome(clock.instant().minusSeconds(31), AuthGatewayClient.MembershipDecision.ALLOWED,
                        List.of(MediaSharedWorkspaceMembership.LIST_PROJECTS_SCOPE));
            }
        };
        assertThat(new MediaSharedWorkspaceMembership(stale, clock)
                .checkSelectedWorkspace(verifiedOidcExchange, "workspace-selected")).isEmpty();
    }

    @Test
    void sharedWorkspaceMembershipReconcilesAmbiguousCompletionByReadingSameContinuation() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        String bearerToken = token(claims().build());
        HttpExchange exchange = exchange("GET", "/api/v1/jobs", bearer(bearerToken));
        production(delegate).handle(exchange);
        ArgumentCaptor<HttpExchange> seen = ArgumentCaptor.forClass(HttpExchange.class);
        verify(delegate).handle(seen.capture());
        AllowedMembershipGateway ambiguous = new AllowedMembershipGateway(clock, "workspace-selected") {
            @Override public Optional<AuthGatewayClient.ContinuationOutcome> completeContinuation(
                    String id, String requestId, String nonce, String bearer, String tenant) {
                this.completedBearer = bearer;
                this.completedTenant = tenant;
                return Optional.empty();
            }
        };

        var context = new MediaSharedWorkspaceMembership(ambiguous, clock)
                .checkSelectedWorkspace(seen.getValue(), "workspace-selected");

        assertThat(context).isPresent();
        assertThat(ambiguous.readBearer).isEqualTo(bearerToken);
        assertThat(ambiguous.readTenant).isEqualTo("tenant-a");
        assertThat(context.orElseThrow().membershipRevision()).isEqualTo("revision-7");
    }

    @Test
    void sharedWorkspaceMembershipRejectsOutOfRangeChallengeAndReadbackWithoutRequestedScope() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        HttpExchange exchange = exchange("GET", "/api/v1/jobs", bearer(token(claims().build())));
        production(delegate).handle(exchange);
        ArgumentCaptor<HttpExchange> seen = ArgumentCaptor.forClass(HttpExchange.class);
        verify(delegate).handle(seen.capture());

        AllowedMembershipGateway tooLong = new AllowedMembershipGateway(clock, "workspace-selected") {
            @Override public Optional<AuthGatewayClient.ContinuationChallenge> createContinuation(
                    AuthGatewayClient.ContinuationCreateRequest request) {
                createRequest.set(request);
                this.requestId = request.requestId();
                return Optional.of(new AuthGatewayClient.ContinuationChallenge("continuation-123456789",
                        request.requestId(), request.returnTargetRef(), AuthGatewayClient.ContinuationState.PENDING,
                        clock.instant().plusSeconds(360)));
            }
        };
        assertThat(new MediaSharedWorkspaceMembership(tooLong, clock)
                .checkSelectedWorkspace(seen.getValue(), "workspace-selected")).isEmpty();
        assertThat(tooLong.completedBearer).isNull();

        AllowedMembershipGateway missingScope = new AllowedMembershipGateway(clock, "workspace-selected") {
            @Override AuthGatewayClient.ContinuationOutcome readOutcome() {
                return outcome(clock.instant(), AuthGatewayClient.MembershipDecision.ALLOWED,
                        List.of("media.operation-slice.mutate-projects.v1"));
            }
        };
        assertThat(new MediaSharedWorkspaceMembership(missingScope, clock)
                .checkSelectedWorkspace(seen.getValue(), "workspace-selected")).isEmpty();
    }

    @Test
    void sharedWorkspaceMembershipEnforcesInclusiveLifetimeAndFiveSecondSkewBounds() throws Exception {
        for (long challengeLifetimeSeconds : List.of(25, 30, 300, 305)) {
            HttpExchange verified = verifiedOidcExchange();
            AllowedMembershipGateway gateway = new AllowedMembershipGateway(
                    clock, "workspace-selected", challengeLifetimeSeconds);
            assertThat(new MediaSharedWorkspaceMembership(gateway, clock)
                    .checkSelectedWorkspace(verified, "workspace-selected"))
                    .as("challenge lifetime %s seconds", challengeLifetimeSeconds).isPresent();
        }
        for (long challengeLifetimeSeconds : List.of(24, 306)) {
            HttpExchange verified = verifiedOidcExchange();
            AllowedMembershipGateway gateway = new AllowedMembershipGateway(
                    clock, "workspace-selected", challengeLifetimeSeconds);
            assertThat(new MediaSharedWorkspaceMembership(gateway, clock)
                    .checkSelectedWorkspace(verified, "workspace-selected"))
                    .as("challenge lifetime %s seconds", challengeLifetimeSeconds).isEmpty();
            assertThat(gateway.completedBearer).isNull();
        }
    }

    @Test
    void sharedWorkspaceMembershipRejectsReadbackForAnotherRequest() throws Exception {
        AllowedMembershipGateway mismatched = new AllowedMembershipGateway(clock, "workspace-selected") {
            @Override AuthGatewayClient.ContinuationOutcome readOutcome() {
                AuthGatewayClient.ContinuationOutcome allowed = super.readOutcome();
                return new AuthGatewayClient.ContinuationOutcome(allowed.continuationId(),
                        allowed.requestId() + "-other", allowed.returnTargetRef(), allowed.completionState(),
                        allowed.decision(), allowed.receiptId(), allowed.membershipRevision(), allowed.grantedScopes(),
                        allowed.checkedAt(), allowed.membershipExpiresAt(), allowed.continuationExpiresAt());
            }
        };

        assertThat(new MediaSharedWorkspaceMembership(mismatched, clock)
                .checkSelectedWorkspace(verifiedOidcExchange(), "workspace-selected")).isEmpty();
    }

    private HttpExchange verifiedOidcExchange() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        production(delegate).handle(exchange("GET", "/api/v1/jobs", bearer(token(claims().build()))));
        ArgumentCaptor<HttpExchange> seen = ArgumentCaptor.forClass(HttpExchange.class);
        verify(delegate).handle(seen.capture());
        return seen.getValue();
    }

    private static class AllowedMembershipGateway implements IdentityContinuationGateway {
        final TestClock clock;
        final String workspaceId;
        final long challengeLifetimeSeconds;
        final java.util.concurrent.atomic.AtomicReference<AuthGatewayClient.ContinuationCreateRequest> createRequest =
                new java.util.concurrent.atomic.AtomicReference<>();
        String completedBearer;
        String readBearer;
        String completedTenant;
        String readTenant;
        final java.util.concurrent.atomic.AtomicReference<AuthGatewayClient.WorkspaceMembershipResolveRequest>
                resolveRequest = new java.util.concurrent.atomic.AtomicReference<>();
        String resolvedBearer;
        String resolvedTenant;
        private final String continuationId = "continuation-123456789";
        String requestId;

        AllowedMembershipGateway(TestClock clock, String workspaceId) {
            this(clock, workspaceId, 120);
        }

        AllowedMembershipGateway(TestClock clock, String workspaceId, long challengeLifetimeSeconds) {
            this.clock = clock;
            this.workspaceId = workspaceId;
            this.challengeLifetimeSeconds = challengeLifetimeSeconds;
        }

        @Override public boolean isEnabled() { return true; }

        @Override public Optional<AuthGatewayClient.WorkspaceMembershipResolutionOutcome> resolveMembership(
                AuthGatewayClient.WorkspaceMembershipResolveRequest request, String bearer, String tenant) {
            resolveRequest.set(request);
            resolvedBearer = bearer;
            resolvedTenant = tenant;
            if (!workspaceId.equals(request.workspaceId())) return Optional.empty();
            return Optional.of(resolveOutcome());
        }

        AuthGatewayClient.WorkspaceMembershipResolutionOutcome resolveOutcome() {
            return resolutionOutcome(clock.instant(), AuthGatewayClient.MembershipDecision.ALLOWED,
                    resolveRequest.get().requestedScopes(), clock.instant().plusSeconds(60));
        }

        AuthGatewayClient.WorkspaceMembershipResolutionOutcome resolutionOutcome(
                Instant checkedAt, AuthGatewayClient.MembershipDecision decision, List<String> scopes,
                Instant expiresAt) {
            return new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(decision,
                    decision == AuthGatewayClient.MembershipDecision.ALLOWED ? "revision-7" : null,
                    decision == AuthGatewayClient.MembershipDecision.ALLOWED ? scopes : List.of(),
                    decision == AuthGatewayClient.MembershipDecision.ALLOWED ? checkedAt : null,
                    decision == AuthGatewayClient.MembershipDecision.ALLOWED ? expiresAt : null);
        }

        @Override public Optional<AuthGatewayClient.ContinuationChallenge> createContinuation(
                AuthGatewayClient.ContinuationCreateRequest request) {
            createRequest.set(request);
            this.requestId = request.requestId();
            if (!workspaceId.equals(request.workspaceId())) return Optional.empty();
            return Optional.of(new AuthGatewayClient.ContinuationChallenge(continuationId, request.requestId(),
                    request.returnTargetRef(), AuthGatewayClient.ContinuationState.PENDING,
                    clock.instant().plusSeconds(challengeLifetimeSeconds)));
        }

        @Override public Optional<AuthGatewayClient.ContinuationOutcome> completeContinuation(
                String id, String requestId, String nonce, String bearer, String tenant) {
            this.completedBearer = bearer;
            this.completedTenant = tenant;
            return Optional.of(outcome(clock.instant(), AuthGatewayClient.MembershipDecision.ALLOWED,
                    List.of(MediaSharedWorkspaceMembership.LIST_PROJECTS_SCOPE, "media.unused.extra")));
        }

        @Override public Optional<AuthGatewayClient.ContinuationOutcome> readContinuation(
                String id, String bearer, String tenant) {
            this.readBearer = bearer;
            this.readTenant = tenant;
            return Optional.of(readOutcome());
        }

        AuthGatewayClient.ContinuationOutcome readOutcome() {
            return outcome(clock.instant(), AuthGatewayClient.MembershipDecision.ALLOWED,
                    List.of(MediaSharedWorkspaceMembership.LIST_PROJECTS_SCOPE, "media.unused.extra"));
        }

        AuthGatewayClient.ContinuationOutcome outcome(
                Instant checkedAt, AuthGatewayClient.MembershipDecision decision, List<String> scopes) {
            return new AuthGatewayClient.ContinuationOutcome(continuationId, requestId,
                    MediaSharedWorkspaceMembership.RETURN_TARGET, AuthGatewayClient.ContinuationState.COMPLETED,
                    decision, decision == AuthGatewayClient.MembershipDecision.ALLOWED ? "receipt-1" : null,
                    decision == AuthGatewayClient.MembershipDecision.ALLOWED ? "revision-7" : null,
                    decision == AuthGatewayClient.MembershipDecision.ALLOWED ? scopes : List.of(),
                    decision == AuthGatewayClient.MembershipDecision.ALLOWED ? checkedAt : null,
                    decision == AuthGatewayClient.MembershipDecision.ALLOWED ? clock.instant().plusSeconds(60) : null,
                    clock.instant().plusSeconds(120));
        }
    }

    @Test
    void productionRefusesForeignWrongAudienceExpiredAndHmacTokensWithoutCallingTheDelegate() throws Exception {
        RSAKey foreign = OidcTestSupport.rsa("rsa-1");
        List<String> refused = List.of(
                OidcTestSupport.signRs256(foreign, claims().build()),
                token(claims().audience("someone-else").build()),
                token(claims().issuer("https://evil.example.test").build()),
                token(claims().expirationTime(java.util.Date.from(NOW.minusSeconds(3600))).build()),
                OidcTestSupport.hmac(claims().build(), "rsa-1"),
                OidcTestSupport.algNone(claims().build()),
                devToken("attacker"));
        for (String candidate : refused) {
            HttpHandler delegate = mock(HttpHandler.class);
            HttpExchange exchange = exchange("GET", "/api/v1/jobs", bearer(candidate));

            production(delegate).handle(exchange);

            verify(delegate, never()).handle(any());
            verify(exchange).sendResponseHeaders(eq(401), anyLong());
        }
    }

    @Test
    void productionRefusesApiKeysAndMissingCredentialsWhenAnIdentityProviderIsConfigured() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        HttpExchange apiKey = exchange("GET", "/api/v1/jobs", Map.of("X-API-Key", "k", "X-Tenant-Id", "t"));
        production(delegate).handle(apiKey);
        verify(apiKey).sendResponseHeaders(eq(401), anyLong());

        HttpExchange none = exchange("GET", "/api/v1/jobs", Map.of("X-Tenant-Id", "t"));
        production(delegate).handle(none);
        verify(none).sendResponseHeaders(eq(401), anyLong());
        verify(delegate, never()).handle(any());
    }

    @Test
    void permissionsComeFromMappedRolesAndAnUnmappedRouteOrMissingRoleIsForbidden() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        HttpExchange noRole = exchange("POST", "/api/v1/jobs", bearer(token(claims().build())));
        production(delegate).handle(noRole);
        verify(noRole).sendResponseHeaders(eq(403), anyLong());

        HttpExchange unknownRoute = exchange("GET", "/api/v1/not-a-route", bearer(token(claims().build())));
        production(delegate).handle(unknownRoute);
        verify(unknownRoute).sendResponseHeaders(eq(403), anyLong());

        // Dev routes are never served to production-like profiles, whatever the token claims.
        HttpExchange devRoute = exchange("GET", "/dev/v1/context", bearer(token(claims()
                .claim("realm_access", Map.of("roles", List.of("media:project:dev:read"))).build())));
        production(delegate).handle(devRoute);
        verify(devRoute).sendResponseHeaders(eq(403), anyLong());
        verify(delegate, never()).handle(any());
    }

    @Test
    void productLicenseRevocationRequiresItsDistinctOidcPermission() throws Exception {
        String route = "/api/v1/rights/verified-license-registrations/att-license-a/revoke";
        HttpHandler delegate = mock(HttpHandler.class);
        HttpExchange registrationOnly = exchange("POST", route, bearer(token(claims()
                .claim("azp", MediaProductVerifiedLicenseRoutes.PRODUCT_REGISTRAR_CLIENT_ID)
                .claim("realm_access", Map.of("roles", List.of("media:source-rights:license-register")))
                .build())));

        production(delegate).handle(registrationOnly);

        verify(registrationOnly).sendResponseHeaders(eq(403), anyLong());
        verify(delegate, never()).handle(any());

        HttpExchange revokePermission = exchange("POST", route, bearer(token(claims()
                .claim("azp", MediaProductVerifiedLicenseRoutes.PRODUCT_REGISTRAR_CLIENT_ID)
                .claim("realm_access", Map.of("roles", List.of("media:source-rights:license-revoke")))
                .build())));
        production(delegate).handle(revokePermission);

        verify(delegate).handle(any());
    }

    @Test
    void productLicenseRevocationRejectsAnotherOidcClientEvenWithTheRevokeRole() throws Exception {
        String route = "/api/v1/rights/verified-license-registrations/att-license-a/revoke";
        int[] responseStatus = {0};
        HttpHandler revokeHandler = exchange -> new MediaProductVerifiedLicenseRoutes(mock(MediaRuntime.class))
                .handle(exchange, route, "POST", 1024, new MediaDevCreativeOutputRoutes.Responder() {
                    @Override public void json(HttpExchange ignored, int status, Object body) {
                        responseStatus[0] = status;
                    }

                    @Override public void error(HttpExchange ignored, int status, String code, String message,
                                                Map<String, ?> details) {
                        responseStatus[0] = status;
                    }
                });
        HttpExchange otherClient = exchange("POST", route, bearer(token(claims()
                .claim("azp", "ghatana-media-explorer")
                .claim("realm_access", Map.of("roles", List.of("media:source-rights:license-revoke")))
                .build())));

        production(revokeHandler).handle(otherClient);

        assertThat(responseStatus[0]).isEqualTo(403);
    }

    @Test
    void missingTenantClaimIsRefused() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        HttpExchange exchange = exchange("GET", "/api/v1/jobs", bearer(token(claims().claim("tenant_id", null).build())));
        production(delegate).handle(exchange);
        verify(exchange).sendResponseHeaders(eq(401), anyLong());
        verify(delegate, never()).handle(any());
    }

    @Test
    void unreachableIdentityProviderFailsClosedWith503() throws Exception {
        idp.unreachable = true;
        HttpHandler delegate = mock(HttpHandler.class);
        HttpExchange exchange = exchange("GET", "/api/v1/jobs", bearer(token(claims().build())));

        production(delegate).handle(exchange);

        verify(exchange).sendResponseHeaders(eq(503), anyLong());
        verify(delegate, never()).handle(any());
    }

    @Test
    void publicProbesStayOpenWithoutCredentials() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        production(delegate).handle(exchange("GET", "/health/ready", Map.of()));
        verify(delegate).handle(any());
    }

    @Test
    void devModeAcceptsBothAndTheIdentityRecordSaysWhichOneItWas() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        HttpExchange viaDev = exchange("GET", "/dev/v1/context", Map.of(
                "Authorization", "Bearer " + devToken("dev-user")));
        dev(delegate).handle(viaDev);
        HttpExchange viaOidc = exchange("GET", "/dev/v1/context", Map.of(
                "Authorization", "Bearer " + token(claims()
                        .claim("realm_access", Map.of("roles", List.of("media:project:dev:read"))).build())));
        dev(delegate).handle(viaOidc);

        ArgumentCaptor<HttpExchange> seen = ArgumentCaptor.forClass(HttpExchange.class);
        verify(delegate, org.mockito.Mockito.times(2)).handle(seen.capture());
        var first = MediaSecurityFilter.verifiedIdentity(seen.getAllValues().get(0));
        var second = MediaSecurityFilter.verifiedIdentity(seen.getAllValues().get(1));
        assertThat(first.assurance()).isEqualTo(AssuranceSource.DEV_ISSUED);
        assertThat(first.idpVerified()).isFalse();
        assertThat(MediaSecurityFilter.authenticatedPrincipal(seen.getAllValues().get(0)).assurance())
                .isEqualTo(AssuranceSource.DEV_ISSUED);
        assertThat(second.assurance()).isEqualTo(AssuranceSource.OIDC_VERIFIED);
        assertThat(second.idpVerified()).isTrue();
        assertThat(MediaSecurityFilter.isDevOnlyIdentity(seen.getAllValues().get(1))).isTrue();
        assertThat(MediaSecurityFilter.verifiedOidcBearer(seen.getAllValues().get(0))).isNull();
        assertThat(MediaSecurityFilter.verifiedOidcBearer(seen.getAllValues().get(1))).isNotNull();
    }

    @Test
    void aDevTokenCannotMintAPrincipalInTheReservedOidcSpace() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        String forged = devToken(MediaVerifiedIdentityContracts.oidcPrincipalId(ISSUER, "victim"));
        HttpExchange exchange = exchange("GET", "/dev/v1/context", Map.of("Authorization", "Bearer " + forged));

        dev(delegate).handle(exchange);

        verify(exchange).sendResponseHeaders(eq(401), anyLong());
        verify(delegate, never()).handle(any());
    }

    @Test
    void devModeStillRefusesAForgedOidcTokenAndGarbage() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        for (String candidate : List.of(OidcTestSupport.signRs256(OidcTestSupport.rsa("rsa-1"), claims().build()), "garbage")) {
            HttpExchange exchange = exchange("GET", "/dev/v1/context", Map.of("Authorization", "Bearer " + candidate));
            dev(delegate).handle(exchange);
            verify(exchange).sendResponseHeaders(eq(401), anyLong());
        }
        verify(delegate, never()).handle(any());
    }

    @Test
    void productionLikeProfilesRequireOidcAtStartupWhenRequiredIsUnsetOrFalse() {
        assertThatThrownBy(() -> new MediaSecurityFilter(mock(HttpHandler.class), "production", Map.of(), clock))
                .as("an unset requirement cannot enable the shared-secret or API-key fallback")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(OidcConfig.REQUIRED + "=true is required");
        assertThatThrownBy(() -> new MediaSecurityFilter(mock(HttpHandler.class), "production",
                Map.of(OidcConfig.REQUIRED, "false"), clock, verifier))
                .as("a configured verifier still cannot override an explicit production opt-out")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(OidcConfig.REQUIRED + "=true is required");
    }

    @Test
    void requiredOidcMakesAProductionLikeProfileRefuseToStartWithoutAnIdentityProvider() {
        Map<String, String> environment = Map.of(OidcConfig.REQUIRED, "true");
        assertThatThrownBy(() -> new MediaSecurityFilter(mock(HttpHandler.class), "production", environment, clock))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(OidcConfig.ISSUER);
        assertThatThrownBy(() -> new MediaSecurityFilter(mock(HttpHandler.class), "production",
                Map.of(OidcConfig.ISSUER, ISSUER), clock))
                .as("an issuer without an audience is a startup failure, not silently disabled verification")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void oidcRequiredMustBeABooleanEvenWhenAnIdentityProviderIsConfigured() {
        Map<String, String> invalid = Map.of(OidcConfig.REQUIRED, "enabled");

        assertThatThrownBy(() -> new MediaSecurityFilter(
                mock(HttpHandler.class), "production", invalid, clock, verifier))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(OidcConfig.REQUIRED + " must be true or false");
        assertThatThrownBy(() -> new MediaSecurityFilter(
                mock(HttpHandler.class), "dev", invalid, clock, verifier))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(OidcConfig.REQUIRED + " must be true or false");
    }

    @Test
    void requiredOidcRequiresCompleteConfigurationInDevProfile() {
        Map<String, String> missing = Map.of(OidcConfig.REQUIRED, "true");
        assertThatThrownBy(() -> new MediaSecurityFilter(
                mock(HttpHandler.class), "dev", missing, clock, verifier))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(OidcConfig.ISSUER)
                .hasMessageContaining(OidcConfig.AUDIENCE);

        Map<String, String> issuerOnly = Map.of(
                OidcConfig.REQUIRED, "true",
                OidcConfig.ISSUER, ISSUER);
        assertThatThrownBy(() -> new MediaSecurityFilter(
                mock(HttpHandler.class), "dev", issuerOnly, clock, verifier))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void requiredOidcInDevRejectsMissingBearerAndAdmitsConfiguredIssuerIdentity() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        Map<String, String> environment = Map.of(
                OidcConfig.REQUIRED, "true",
                OidcConfig.ISSUER, ISSUER,
                OidcConfig.AUDIENCE, AUDIENCE);
        MediaSecurityFilter filter = new MediaSecurityFilter(delegate, "dev", environment, clock, verifier);

        HttpExchange missingBearer = exchange("GET", "/api/v1/jobs", Map.of("X-Tenant-Id", "tenant-a"));
        filter.handle(missingBearer);
        verify(missingBearer).sendResponseHeaders(eq(401), anyLong());
        verify(delegate, never()).handle(any());

        HttpExchange validBearer = exchange("GET", "/api/v1/jobs", bearer(token(claims().build())));
        filter.handle(validBearer);

        ArgumentCaptor<HttpExchange> seen = ArgumentCaptor.forClass(HttpExchange.class);
        verify(delegate).handle(seen.capture());
        AuthenticatedPrincipal principal = MediaSecurityFilter.authenticatedPrincipal(seen.getValue());
        assertThat(principal.assurance()).isEqualTo(AssuranceSource.OIDC_VERIFIED);
        assertThat(principal.tenantId()).isEqualTo("tenant-a");
    }

    @Test
    void requiredOidcCannotBeCombinedWithDevOnlyIdentityOptIn() {
        Map<String, String> environment = Map.of(
                OidcConfig.REQUIRED, "true",
                OidcConfig.ISSUER, ISSUER,
                OidcConfig.AUDIENCE, AUDIENCE,
                "MEDIA_DEV_IDENTITY_ENABLED", "true");

        assertThatThrownBy(() -> new MediaSecurityFilter(
                mock(HttpHandler.class), "dev", environment, clock, verifier))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot be enabled");
    }

    @Test
    void oidcOnlyDevProfileAllowsMappedDevOnlyRouteWhenDevIdentityIsDisabled() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        HttpExchange exchange = exchange("GET", "/dev/v1/context", bearer(token(claims()
                .claim("realm_access", Map.of("roles", List.of("media:project:dev:read"))).build())));

        oidcOnlyDev(delegate).handle(exchange);

        ArgumentCaptor<HttpExchange> seen = ArgumentCaptor.forClass(HttpExchange.class);
        verify(delegate).handle(seen.capture());
        assertThat(MediaSecurityFilter.isDevOnlyIdentity(seen.getValue())).isTrue();
        assertThat(MediaSecurityFilter.verifiedIdentity(seen.getValue()).assurance())
                .isEqualTo(AssuranceSource.OIDC_VERIFIED);
        assertThat(MediaSecurityFilter.authenticatedPrincipal(seen.getValue()).tenantId()).isEqualTo("tenant-a");
    }

    @Test
    void oidcOnlyDevDeliveryUsesVerifiedPrincipalAndOperationSpecificScopes() throws Exception {
        HttpHandler exportDelegate = mock(HttpHandler.class);
        Map<String, String> exportHeaders = new HashMap<>(bearer(token(claims().subject("delivery-user")
                .claim("realm_access", Map.of("roles", List.of(
                        MediaDevOnlyRoutePermissions.DELIVERY_EXPORT, "media:artifact:read"))).build())));
        exportHeaders.put("X-Principal-Id", "spoofed-principal");
        exportHeaders.put("X-Tenant-Id", "spoofed-tenant");
        HttpExchange export = exchange("POST", "/dev/v1/exports", exportHeaders);

        oidcOnlyDev(exportDelegate).handle(export);

        ArgumentCaptor<HttpExchange> seenExport = ArgumentCaptor.forClass(HttpExchange.class);
        verify(exportDelegate).handle(seenExport.capture());
        HttpExchange authenticatedExport = seenExport.getValue();
        var verifiedExportPrincipal = MediaSecurityFilter.authenticatedPrincipal(authenticatedExport);
        assertThat(MediaSecurityFilter.verifiedIdentity(authenticatedExport).assurance())
                .isEqualTo(AssuranceSource.OIDC_VERIFIED);
        assertThat(MediaSecurityFilter.verifiedOidcBearer(authenticatedExport)).isNotNull();
        assertThat(verifiedExportPrincipal.tenantId()).isEqualTo("tenant-a");
        assertThat(verifiedExportPrincipal.principalId())
                .isEqualTo(MediaVerifiedIdentityContracts.oidcPrincipalId(ISSUER, "delivery-user"));
        assertThat(authenticatedExport.getRequestHeaders().getFirst("X-Principal-Id"))
                .isEqualTo(verifiedExportPrincipal.principalId());
        assertThat(authenticatedExport.getRequestHeaders().getFirst("X-Tenant-Id")).isEqualTo("tenant-a");
        assertThat(MediaSecurityFilter.hasDevOnlyPermission(authenticatedExport, "media:artifact:read")).isTrue();
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("POST", "/dev/v1/exports"))
                .isEqualTo(MediaDevOnlyRoutePermissions.DELIVERY_EXPORT);

        HttpHandler readDelegate = mock(HttpHandler.class);
        HttpExchange read = exchange("GET", "/dev/v1/exports/request-1", bearer(token(claims()
                .claim("realm_access", Map.of("roles", List.of(MediaDevOnlyRoutePermissions.DELIVERY_READ))).build())));
        oidcOnlyDev(readDelegate).handle(read);
        verify(readDelegate).handle(any());
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("GET", "/dev/v1/exports/request-1"))
                .isEqualTo(MediaDevOnlyRoutePermissions.DELIVERY_READ);

        HttpHandler deniedDelegate = mock(HttpHandler.class);
        HttpExchange missingExportPermission = exchange("POST", "/dev/v1/exports", bearer(token(claims()
                .claim("realm_access", Map.of("roles", List.of("media:artifact:read"))).build())));
        oidcOnlyDev(deniedDelegate).handle(missingExportPermission);
        verify(missingExportPermission).sendResponseHeaders(eq(403), anyLong());
        verify(deniedDelegate, never()).handle(any());
    }

    @Test
    void licenseRegistrationRouteRequiresItsDedicatedOidcWorkloadPermission() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        String permission = MediaDevVerifiedLicenseCatalog.REGISTRATION_PERMISSION;
        HttpExchange admitted = exchange("POST", "/dev/v1/rights/license-registrations", bearer(token(claims()
                .claim("realm_access", Map.of("roles", List.of(permission))).build())));

        oidcOnlyDev(delegate).handle(admitted);

        ArgumentCaptor<HttpExchange> seen = ArgumentCaptor.forClass(HttpExchange.class);
        verify(delegate).handle(seen.capture());
        HttpExchange authenticated = seen.getValue();
        assertThat(MediaSecurityFilter.verifiedIdentity(authenticated).assurance()).isEqualTo(AssuranceSource.OIDC_VERIFIED);
        assertThat(MediaSecurityFilter.verifiedOidcBearer(authenticated)).isNotNull();
        assertThat(MediaSecurityFilter.hasDevOnlyPermission(authenticated, permission)).isTrue();

        HttpHandler revokeDelegate = mock(HttpHandler.class);
        HttpExchange revoke = exchange("POST", "/dev/v1/rights/license-registrations/att-license-id/revoke",
                bearer(token(claims().claim("realm_access", Map.of("roles", List.of(permission))).build())));
        oidcOnlyDev(revokeDelegate).handle(revoke);
        verify(revokeDelegate).handle(any());

        HttpExchange missingPermission = exchange("POST", "/dev/v1/rights/license-registrations",
                bearer(token(claims().build())));
        oidcOnlyDev(mock(HttpHandler.class)).handle(missingPermission);
        verify(missingPermission).sendResponseHeaders(eq(403), anyLong());
    }

    @Test
    void oidcOnlyDevProfileDeniesDevRouteWithoutRoleAndUnmappedDevRoute() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        MediaSecurityFilter filter = oidcOnlyDev(delegate);
        HttpExchange missingRole = exchange("GET", "/dev/v1/context", bearer(token(claims().build())));
        filter.handle(missingRole);
        verify(missingRole).sendResponseHeaders(eq(403), anyLong());

        HttpExchange unmappedRoute = exchange("GET", "/dev/v1/not-a-route", bearer(token(claims()
                .claim("realm_access", Map.of("roles", List.of("media:project:dev:read"))).build())));
        filter.handle(unmappedRoute);
        verify(unmappedRoute).sendResponseHeaders(eq(403), anyLong());
        verify(delegate, never()).handle(any());
    }

    @Test
    void oidcOnlyDevPermissionCannotAuthorizeCanonicalRoute() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        HttpExchange canonicalJobRead = exchange("GET", "/api/v2/jobs/job-1", bearer(token(claims()
                .claim("realm_access", Map.of("roles", List.of("media:project:dev:read"))).build())));

        oidcOnlyDev(delegate).handle(canonicalJobRead);

        verify(canonicalJobRead).sendResponseHeaders(eq(403), anyLong());
        verify(delegate, never()).handle(any());
    }

    @Test
    void oidcOnlyDevProfileRejectsDevSignedToken() throws Exception {
        HttpHandler delegate = mock(HttpHandler.class);
        HttpExchange devSigned = exchange("GET", "/dev/v1/context",
                Map.of("Authorization", "Bearer " + devToken("dev-user")));

        oidcOnlyDev(delegate).handle(devSigned);

        verify(devSigned).sendResponseHeaders(eq(401), anyLong());
        verify(delegate, never()).handle(any());
    }
}
