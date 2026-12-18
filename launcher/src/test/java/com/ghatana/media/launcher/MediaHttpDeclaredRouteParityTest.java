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
import com.ghatana.media.runtime.MediaConsentAdministration;
import com.ghatana.media.runtime.MediaCaptionContracts.MediaCaptionStore;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationDecision;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationStatus;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Checkpoint;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.CheckpointAck;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedRecord;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedPage;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.JobReadback;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Policy;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Store;
import com.ghatana.media.runtime.MediaLifecycleEventType;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedRecord;
import com.ghatana.media.runtime.MediaPublicLifecycleEvent;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.ManagedProjectTimelineStore;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.ghatana.media.runtime.internal.MediaPolicyAuditSinkHealth;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Exercises the declared route manifest through the actual handler without opening a socket. */
class MediaHttpDeclaredRouteParityTest {
    private static MediaRuntime mockTranscodeRuntime() throws ReflectiveOperationException {
        MediaRuntime runtime = mock(MediaRuntime.class);
        // Mockito bypasses the constructor, including initialization of the handler's metrics field.
        var metrics = MediaRuntime.class.getDeclaredField("transcodeAdmissionMetrics");
        metrics.setAccessible(true);
        metrics.set(runtime, new MediaTranscodeAdmissionMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry()));
        return runtime;
    }

    private static final String TENANT = "route-tenant";
    private static final String PRINCIPAL = "route-principal";
    private static final String JWT_SECRET = "0123456789abcdef0123456789abcdef";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-05T20:00:00Z"), ZoneOffset.UTC);

    @Test
    void nativeLifecycleEndpointsFailClosedWhenNoAuthoritativePolicyProviderIsInstalled() throws Exception {
        var root = Files.createTempDirectory("media-native-lifecycle-policy-unavailable-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(), new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new InertProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime);
            ExchangeResult feed = request(handler, "GET", "/api/v1/lifecycle-events", true);
            ExchangeResult checkpoint = request(handler, "GET", "/api/v1/lifecycle-events/checkpoint", true);
            assertThat(feed.status()).isEqualTo(503);
            assertThat(feed.body()).contains("UNAVAILABLE");
            assertThat(checkpoint.status()).isEqualTo(503);
            assertThat(checkpoint.body()).contains("UNAVAILABLE");
            assertThat(MediaRouteManifest.requiredPermission("GET", "/api/v1/lifecycle-events"))
                    .isEqualTo("media:event:read");
            assertThat(MediaRouteManifest.requiredPermission("PUT", "/api/v1/lifecycle-events/checkpoint"))
                    .isEqualTo("media:event:checkpoint");
        } finally {
            runtime.close();
        }
    }

    @Test
    void canonicalTranscodeRouteRejectsMissingExactSourceBeforeJobAttemptOutboxOrProviderEffects() throws Exception {
        var root = Files.createTempDirectory("media-pxd291-submit-guard-");
        var jobs = new LocalMediaRuntimeSupport.JobStore();
        var artifactStore = org.mockito.Mockito.spy(new LocalMediaRuntimeSupport.FileArtifactStore(root));
        AtomicInteger jobWriteEffects = new AtomicInteger();
        MediaJobStore observedJobs = (MediaJobStore) Proxy.newProxyInstance(
                MediaJobStore.class.getClassLoader(),
                new Class<?>[] {MediaJobStore.class},
                (proxy, method, arguments) -> {
                    if (Set.of("create", "createRenderJob", "createTranscodeJob", "update",
                            "updateWithCancellationRequestIntent", "claim", "startAttempt", "startRenderAttempt",
                            "activateTranscodeReservation", "activateTranscodeReservationWithReadback",
                            "markTranscodeEffectStarted", "markTranscodeEffectStartedWithReceipt", "markRenderDispatched",
                            "recordProviderReceipt", "commitRecorderRenderFinalOutcome")
                            .contains(method.getName())) {
                        jobWriteEffects.incrementAndGet();
                    }
                    try {
                        return method.invoke(jobs, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        AtomicInteger providerEffects = new AtomicInteger();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 4_096, 2_048, 4_096,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                artifactStore, observedJobs,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new InertProvider(providerEffects)),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            String candidate = pxd291TranscodeCandidate();
            MediaCanonicalJobSubmitRequest.parseTranscode(candidate.getBytes(StandardCharsets.UTF_8));

            ExchangeResult response = request(new MediaHttpHandler(runtime), "POST", "/api/v2/jobs", true,
                    null, candidate, Map.of("Content-Type", "application/json"));

            assertThat(response.status()).as(response.body()).isEqualTo(400);
            assertThat(response.body()).contains("INVALID_REQUEST").doesNotContain("DURABLE_STORE_UNAVAILABLE", "INTERNAL_ERROR");
            assertThat(jobs.list(TENANT, 100)).isEmpty();
            assertThat(jobWriteEffects).hasValue(0);
            assertThat(providerEffects).hasValue(0);
            org.mockito.Mockito.verify(artifactStore).artifact(
                    org.mockito.ArgumentMatchers.eq(TENANT),
                    org.mockito.ArgumentMatchers.eq(new MediaArtifactVersionReference("source-1", "source-v1")));
            org.mockito.Mockito.verify(artifactStore).lifecycleWorkspaceId(
                    org.mockito.ArgumentMatchers.eq(TENANT), org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
        } finally {
            runtime.close();
        }
    }

    @Test
    void canonicalTranscodeResolvesExactWorkspaceWithoutAnExtraSourceMetadataRead() throws Exception {
        MediaRuntime runtime = mockTranscodeRuntime();
        when(runtime.readyForRequest()).thenReturn(true);
        when(runtime.config()).thenReturn(new MediaRuntimeConfig(true, "local", 8093,
                4_096, 2_048, 4_096, Duration.ofSeconds(2), 2, "", "", true, false,
                Files.createTempDirectory("media-transcode-workspace-read-")));
        MediaNativeLifecycleFeedService feed = mock(MediaNativeLifecycleFeedService.class);
        when(runtime.nativeLifecycleFeed()).thenReturn(feed);
        when(runtime.artifactWorkspaceId(TENANT, PRINCIPAL, "source-1", "source-v1"))
                .thenReturn(Optional.of("workspace-a"));
        ExchangeResult response = request(new MediaHttpHandler(runtime), "POST", "/api/v2/jobs", true,
                null, pxd291TranscodeCandidate(), Map.of("Content-Type", "application/json"));

        assertThat(response.status()).as(response.body()).isEqualTo(503);
        org.mockito.Mockito.verify(runtime).artifactWorkspaceId(TENANT, PRINCIPAL, "source-1", "source-v1");
        org.mockito.Mockito.verify(runtime, org.mockito.Mockito.never()).artifact(
                org.mockito.ArgumentMatchers.eq(TENANT), org.mockito.ArgumentMatchers.eq(PRINCIPAL),
                org.mockito.ArgumentMatchers.any(MediaArtifactVersionReference.class));
        org.mockito.Mockito.verify(runtime, org.mockito.Mockito.never()).submitCanonicalTranscodeJob(
                org.mockito.ArgumentMatchers.any(MediaCanonicalJobSubmitRequest.TranscodeRequest.class),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void canonicalTranscodeResolvesCurrentWorkspaceBeforeRuntimeAdmission() throws Exception {
        String workspace = "workspace-source-owner";
        String bearerToken;
        String principalId = oidcPrincipalId();
        RSAKey signingKey = OidcTestSupport.rsa("media-canonical-transcode-route");
        OidcAccessTokenVerifier verifier = nativeLifecycleOidcVerifier(signingKey);
        var permissions = new java.util.HashSet<>(nativeLifecyclePermissions());
        permissions.add(MediaRouteManifest.requiredPermission("POST", "/api/v2/jobs"));
        bearerToken = signedOidcJwt(permissions, signingKey);

        MediaRuntime runtime = mockTranscodeRuntime();
        when(runtime.readyForRequest()).thenReturn(true);
        when(runtime.config()).thenReturn(new MediaRuntimeConfig(true, "local", 8093,
                4_096, 2_048, 4_096, Duration.ofSeconds(2), 2, "", "", true, false,
                Files.createTempDirectory("media-canonical-transcode-route-")));
        MediaNativeLifecycleFeedService feed = mock(MediaNativeLifecycleFeedService.class);
        when(runtime.nativeLifecycleFeed()).thenReturn(feed);
        when(runtime.artifactWorkspaceId(TENANT, principalId, "source-1", "source-v1"))
                .thenReturn(Optional.of(workspace));
        when(runtime.submitCanonicalTranscodeJob(
                org.mockito.ArgumentMatchers.any(MediaCanonicalJobSubmitRequest.TranscodeRequest.class),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(workspace),
                org.mockito.ArgumentMatchers.anyString())).thenReturn(Map.of(
                        "outcome", "REJECTED", "operationRef", MediaTranscodeSubmissionSnapshot.OPERATION_REF,
                        "operationVersion", 1, "requestId", "transcode-1",
                        "error", Map.of("code", "SOURCE_NOT_FOUND_OR_STALE", "message", "Source unavailable")));

        var membershipGateway = new LifecycleAllowedGateway(CLOCK);
        MediaHttpHandler mediaHandler = new MediaHttpHandler(runtime)
                .withCanonicalProjectListAuthorities(
                        new MediaSharedWorkspaceMembership(membershipGateway, CLOCK),
                        new MediaSharedProjectListPolicy(null, CLOCK), CLOCK);
        HttpHandler handler = new MediaSecurityFilter(mediaHandler, "production", Map.of(
                OidcConfig.REQUIRED, "true",
                OidcConfig.ISSUER, OidcTestSupport.ISSUER,
                OidcConfig.AUDIENCE, OidcTestSupport.AUDIENCE), CLOCK, verifier);
        ExchangeResult response = request(handler, "POST", "/api/v2/jobs", false, bearerToken,
                pxd291TranscodeCandidate(), Map.of("Content-Type", "application/json"));

        assertThat(response.status()).as(response.body()).isEqualTo(422);
        assertThat(response.body()).contains("SOURCE_NOT_FOUND_OR_STALE").doesNotContain("INTERNAL_ERROR");
        assertThat(membershipGateway.resolvedRequest).isNotNull();
        assertThat(membershipGateway.resolvedRequest.workspaceId()).isEqualTo(workspace);
        assertThat(membershipGateway.resolvedBearer).isEqualTo(bearerToken);
        org.mockito.Mockito.verify(runtime, org.mockito.Mockito.never()).artifact(
                org.mockito.ArgumentMatchers.eq(TENANT), org.mockito.ArgumentMatchers.eq(principalId),
                org.mockito.ArgumentMatchers.any(MediaArtifactVersionReference.class));
        org.mockito.Mockito.verify(runtime).submitCanonicalTranscodeJob(
                org.mockito.ArgumentMatchers.any(MediaCanonicalJobSubmitRequest.TranscodeRequest.class),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq(bearerToken));
    }

    @Test
    void canonicalTranscodeResponseRequiresExactAcknowledgmentAndErrorSchemas() throws Exception {
        var request = MediaCanonicalJobSubmitRequest.parseTranscode(
                pxd291TranscodeCandidate().getBytes(StandardCharsets.UTF_8));
        Map<String, Object> acknowledgment = Map.of(
                "outcome", "REQUEST_ACKNOWLEDGED",
                "operationRef", MediaTranscodeSubmissionSnapshot.OPERATION_REF,
                "operationVersion", MediaTranscodeSubmissionSnapshot.OPERATION_VERSION,
                "requestId", request.requestId(),
                "observedAt", CLOCK.instant().toString(),
                "durableAdmissionReceipt", Map.of(
                        "jobId", "job-transcode-1",
                        "requestFingerprint", "sha256:" + "b".repeat(64),
                        "snapshotSchemaVersion", MediaTranscodeSubmissionSnapshot.SCHEMA_VERSION,
                        "attemptNumber", 1));
        MediaHttpHandler.validateCanonicalTranscodeAdmissionResponse(request, acknowledgment);

        Map<String, Object> rejected = Map.of(
                "outcome", "REJECTED",
                "operationRef", MediaTranscodeSubmissionSnapshot.OPERATION_REF,
                "operationVersion", MediaTranscodeSubmissionSnapshot.OPERATION_VERSION,
                "requestId", request.requestId(),
                "error", Map.of("code", "WORKLOAD_DELEGATION_DENIED", "message", "denied"));
        MediaHttpHandler.validateCanonicalTranscodeAdmissionResponse(request, rejected);

        Map<String, Object> mismatched = new java.util.LinkedHashMap<>(acknowledgment);
        mismatched.put("requestId", "another-request");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> MediaHttpHandler.validateCanonicalTranscodeAdmissionResponse(request, mismatched))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("requestId");
        Map<String, Object> widenedError = new java.util.LinkedHashMap<>(rejected);
        widenedError.put("debug", "unexpected");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> MediaHttpHandler.validateCanonicalTranscodeAdmissionResponse(request, widenedError))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed transcode response schema");
    }

    @Test
    void canonicalJobSubmitRequiresApplicationJsonBeforeReadingTheBody() throws Exception {
        var root = Files.createTempDirectory("media-canonical-job-submit-content-type-");
        MediaRuntime runtime = mock(MediaRuntime.class);
        when(runtime.readyForRequest()).thenReturn(true);
        MediaNativeLifecycleFeedService feed = mock(MediaNativeLifecycleFeedService.class);
        when(runtime.nativeLifecycleFeed()).thenReturn(feed);
        when(runtime.config()).thenReturn(new MediaRuntimeConfig(true, "local", 8093,
                4_096, 2_048, 4_096, Duration.ofSeconds(2), 2, "", "", true, false, root));
        MediaHttpHandler handler = new MediaHttpHandler(runtime);
        org.mockito.Mockito.clearInvocations(runtime);
        List<Map<String, ?>> invalidHeaders = List.of(
                Map.of(),
                Map.of("Content-Type", "text/plain"),
                Map.of("Content-Type", List.of("application/json", "application/json")));

        for (Map<String, ?> headers : invalidHeaders) {
            ExchangeResult response = request(handler, "POST", "/api/v2/jobs", true, null, "{}", headers);
            assertThat(response.status()).as(response.body()).isEqualTo(400);
            assertThat(response.body()).contains("INVALID_REQUEST");
        }
        org.mockito.Mockito.verify(runtime, org.mockito.Mockito.never()).config();

        ExchangeResult json = request(handler, "POST", "/api/v2/jobs", true, null, "{}",
                Map.of("Content-Type", "application/json"));
        assertThat(json.status()).as(json.body()).isEqualTo(400);
        org.mockito.Mockito.verify(runtime, org.mockito.Mockito.times(1)).config();
    }

    @Test
    void canonicalRenderSubmitReturnsSourceUnavailableWithoutJobOrAttempt() throws Exception {
        var root = Files.createTempDirectory("media-canonical-render-submit-owner-unavailable-");
        var jobs = new LocalMediaRuntimeSupport.JobStore();
        var jobWriteEffects = new AtomicInteger();
        Set<String> writeMethods = Set.of("create", "createRenderJob", "createTranscodeJob", "update",
                "updateWithCancellationRequestIntent", "claim", "startAttempt", "startRenderAttempt",
                "activateTranscodeReservation", "activateTranscodeReservationWithReadback",
                "markTranscodeEffectStarted", "markTranscodeEffectStartedWithReceipt", "markRenderDispatched",
                "recordProviderReceipt", "commitRecorderRenderFinalOutcome");
        MediaJobStore durableJobs = (MediaJobStore) Proxy.newProxyInstance(
                MediaJobStore.class.getClassLoader(), new Class<?>[] {MediaJobStore.class},
                (proxy, method, arguments) -> {
                    if ("durable".equals(method.getName())) return true;
                    if (writeMethods.contains(method.getName())) jobWriteEffects.incrementAndGet();
                    try {
                        return method.invoke(jobs, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        var providerEffects = new AtomicInteger();
        MediaRuntime runtime = org.mockito.Mockito.spy(new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 4_096, 2_048, 4_096,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root.resolve("artifacts")), durableJobs,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new InertProvider(providerEffects)),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider())));
        // This selector isolates HTTP result mapping; native-lifecycle readiness is covered by its own route tests.
        org.mockito.Mockito.doReturn(true).when(runtime).ready();
        org.mockito.Mockito.doReturn(true).when(runtime).readyForRequest();
        try {
            String body = MediaCanonicalJobSubmitRequestTest.validCanonicalRenderRequestJson(TENANT);
            ExchangeResult response = request(new MediaHttpHandler(runtime), "POST", "/api/v2/jobs", true,
                    null, body, Map.of("Content-Type", "application/json"));

            assertThat(response.status()).as(response.body()).isEqualTo(422);
            assertThat(response.body()).contains("REJECTED", "SOURCE_UNAVAILABLE", "render-intent:one");
            assertThat(response.responseHeaders().getFirst("Location")).isNull();
            assertThat(response.responseHeaders().getFirst("Retry-After")).isNull();
            assertThat(jobs.list(TENANT, 100)).isEmpty();
            assertThat(jobWriteEffects).hasValue(0);
            assertThat(providerEffects).hasValue(0);
        } finally {
            runtime.close();
        }
    }

    @Test
    void submitProcessingJobRequiresApplicationJsonBeforeRuntimeEffects() throws Exception {
        var root = Files.createTempDirectory("media-job-submit-content-type-");
        var jobs = new LocalMediaRuntimeSupport.JobStore();
        MediaArtifactStore artifactStore = new LocalMediaRuntimeSupport.FileArtifactStore(root);
        AtomicInteger artifactLookups = new AtomicInteger();
        MediaArtifactStore observedArtifacts = (MediaArtifactStore) Proxy.newProxyInstance(
                MediaArtifactStore.class.getClassLoader(),
                new Class<?>[] {MediaArtifactStore.class},
                (proxy, method, arguments) -> {
                    if ("artifact".equals(method.getName())) artifactLookups.incrementAndGet();
                    try {
                        return method.invoke(artifactStore, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        AtomicInteger providerEffects = new AtomicInteger();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 4_096, 2_048, 4_096,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                observedArtifacts, jobs,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new InertProvider(providerEffects)),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            String body = """
                    {"requestId":"job-content-type","tenantId":"route-tenant",
                     "principalId":"route-principal","correlationId":"job-content-type-correlation",
                     "artifactId":"content-type-source","jobType":"VISION","parameters":{}}
                    """;
            List<Map<String, ?>> invalidHeaders = List.of(
                    Map.of(),
                    Map.of("Content-Type", "text/plain"),
                    Map.of("Content-Type", List.of("application/json", "application/json")));
            int artifactCallsBefore = artifactLookups.get();
            MediaHttpHandler handler = new MediaHttpHandler(runtime);

            for (Map<String, ?> headers : invalidHeaders) {
                ExchangeResult response = request(
                        handler, "POST", "/api/v1/jobs", true, null, body, headers);
                assertThat(response.status()).as(response.body()).isEqualTo(400);
                assertThat(response.body()).contains("INVALID_REQUEST");
            }

            assertThat(artifactLookups).hasValue(artifactCallsBefore);
            assertThat(jobs.list(TENANT, 100)).isEmpty();
            assertThat(providerEffects).hasValue(0);
        } finally {
            runtime.close();
        }
    }

    private static String pxd291TranscodeCandidate() {
        return """
                {
                  "operationRef":"media.operation.job.submit.v1",
                  "operationVersion":1,
                  "capabilityRef":"media.deliver.transcode",
                  "targetOperationRef":"media.operation.capability.media-deliver-transcode",
                  "targetOperationVersion":1,
                  "requestId":"transcode-1",
                  "typedInputs":[
                    {"artifactType":"accepted-media-artifact-or-composition","payload":{"kind":"accepted-media-artifact","artifactId":"source-1","versionId":"source-v1"}},
                    {"artifactType":"requested-delivery-profile-and-destination","payload":{"profileId":"media.dev.transcode.flac-8khz-mono","profileVersion":"1"}}
                  ],
                  "parameters":{
                    "destinationRef":"delivery-destination:media.dev.private-artifact-registration:1",
                    "deliveryProfileRef":"delivery-profile:media.dev.transcode.flac-8khz-mono:1",
                    "expectedSourceVersionRefs":["media-artifact-version:v1:c291cmNlLTE:c291cmNlLXYx"]
                  },
                  "profile":{"profileRef":"codec@v1","profileVersion":"v1","profileVersionRef":"codec@v1","configurationDigest":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"},
                  "fallbackPolicy":{"mode":"DENY","alternatives":[]},
                  "deadline":{"maximumDurationMs":2000},
                  "resourceBudget":{"maximumInputBytes":1024,"maximumOutputBytes":1024,"maximumAttempts":1,"maximumCostUnits":1},
                  "purpose":"delivery",
                  "purposeRef":"delivery-purpose@v1"
                }
                """;
    }

    @Test
    void nativeLifecycleOperationsStayUnavailableUntilTrustedWorkspaceContextIsBound() throws Exception {
        NativeLifecycleFixture fixture = nativeLifecycleFixture(AuthorizationStatus.ALLOW);
        try {
            RSAKey signingKey = OidcTestSupport.rsa("media-native-lifecycle-workspace-binding");
            HttpHandler handler = new MediaSecurityFilter(
                    new MediaHttpHandler(fixture.runtime()), "test", oidcEnvironment(), CLOCK,
                    nativeLifecycleOidcVerifier(signingKey));
            String token = signedOidcJwt(nativeLifecyclePermissions(), signingKey);
            ExchangeResult feed = request(handler, "GET", "/api/v1/lifecycle-events?limit=7",
                    false, token, "", Map.of());
            ExchangeResult checkpoint = request(handler, "GET", "/api/v1/lifecycle-events/checkpoint",
                    false, token, "", Map.of());
            ExchangeResult ack = request(handler, "PUT", "/api/v1/lifecycle-events/checkpoint",
                    false, token, "{\"expectedVersion\":0,\"deliveryReceipt\":\"page-receipt\"}",
                    Map.of("Content-Type", "application/json"));
            ExchangeResult terminal = request(handler, "GET",
                    "/api/v1/jobs/by-lifecycle-ref/" + NativeLifecycleFixture.AGGREGATE_ALIAS,
                    false, token, "", Map.of());

            assertThat(List.of(feed, checkpoint, ack, terminal))
                    .allSatisfy(result -> {
                        assertThat(result.status()).isEqualTo(503);
                        assertThat(result.body()).contains("UNAVAILABLE");
                    });
            @SuppressWarnings("unchecked")
            Map<String, Object> components = (Map<String, Object>) fixture.runtime()
                    .readinessSnapshot().get("components");
            @SuppressWarnings("unchecked")
            Map<String, Object> nativeLifecycle = (Map<String, Object>) components.get("nativeLifecycle");
            assertThat(nativeLifecycle).containsEntry("workspaceAuthorizationReady", false);
            assertThat(fixture.policy().observations()).isEmpty();
            assertThat(fixture.store().operations()).isEmpty();
            assertThat(fixture.store().readTerminalJobCalls()).isZero();
            assertThat(fixture.store().acknowledgeCalls()).isZero();
            assertThat(fixture.store().pullCalls()).isZero();
            assertThat(fixture.store().readCheckpointCalls()).isZero();
        } finally {
            fixture.runtime().close();
        }
    }

    @Test
    void lifecycleJobReadbackDoesNotProjectANonterminalCanonicalStateAsTerminal() throws Exception {
        NativeLifecycleFixture fixture = nativeLifecycleFixture(AuthorizationStatus.ALLOW);
        fixture.store().readbackJobState = "RUNNING";
        fixture.store().readbackTerminal = false;
        fixture.policy().enableWorkspaceAuthorizationReadiness();
        fixture.runtime().nativeLifecycleFeed().configureWorkspaceAuthorization(true);
        MediaDevProjectTimelineRuntime projectRuntime = nativeLifecycleWorkspaceRuntime();
        try {
            RSAKey signingKey = OidcTestSupport.rsa("media-native-lifecycle-nonterminal-readback");
            LifecycleAllowedGateway gateway = new LifecycleAllowedGateway(CLOCK);
            HttpHandler handler = new MediaSecurityFilter(
                    new MediaHttpHandler(fixture.runtime(), null, null, projectRuntime,
                            (MediaDevProjectRenderRuntime) null)
                            .withCanonicalProjectListAuthorities(
                                    new MediaSharedWorkspaceMembership(gateway, CLOCK),
                                    new MediaSharedProjectListPolicy(null, CLOCK), CLOCK),
                    "production", Map.of(
                            OidcConfig.REQUIRED, "true",
                            OidcConfig.ISSUER, OidcTestSupport.ISSUER,
                            OidcConfig.AUDIENCE, OidcTestSupport.AUDIENCE), CLOCK,
                    nativeLifecycleOidcVerifier(signingKey));
            ExchangeResult result = request(handler, "GET",
                    "/api/v1/jobs/by-lifecycle-ref/" + NativeLifecycleFixture.AGGREGATE_ALIAS,
                    false, signedOidcJwt(nativeLifecyclePermissions(), signingKey), "", Map.of());

            assertThat(result.status()).as(result.body()).isEqualTo(503);
            assertThat(result.body()).contains("UNAVAILABLE")
                    .doesNotContain("RUNNING", "\"terminal\":true");
            assertThat(fixture.store().readTerminalJobCalls()).isEqualTo(1);
        } finally {
            projectRuntime.close();
            fixture.runtime().close();
        }
    }

    @Test
    void nativeLifecycleFeedRejectsLimitAboveOpenApiMaximumBeforePolicyOrStoreRead() throws Exception {
        NativeLifecycleFixture fixture = nativeLifecycleFixture(AuthorizationStatus.ALLOW);
        try {
            HttpHandler handler = new MediaSecurityFilter(
                    new MediaHttpHandler(fixture.runtime()), "test", jwtEnvironment(), CLOCK);
            ExchangeResult result = request(handler, "GET", "/api/v1/lifecycle-events?limit=101", false,
                    signedJwt(nativeLifecyclePermissions()), "", Map.of(
                            "X-Tenant-Id", TENANT,
                            "X-Principal-Id", "forged-principal"));

            assertThat(result.status()).as(result.body()).isEqualTo(400);
            assertThat(result.body()).contains("INVALID_REQUEST").doesNotContain("INTERNAL_ERROR");
            assertThat(fixture.policy().observations()).isEmpty();
            assertThat(fixture.store().pullCalls()).isZero();
            assertThat(fixture.store().operations()).isEmpty();
        } finally {
            fixture.runtime().close();
        }
    }

    @Test
    void nativeLifecycleFeedAcceptsTheMaximumEncodedCursorAndRejectsDecodedOverflow() throws Exception {
        NativeLifecycleFixture fixture = nativeLifecycleFixture(AuthorizationStatus.ALLOW);
        try {
            HttpHandler handler = new MediaSecurityFilter(
                    new MediaHttpHandler(fixture.runtime()), "test", jwtEnvironment(), CLOCK);
            String token = signedJwt(nativeLifecyclePermissions());
            String path = "/api/v1/lifecycle-events?limit=100&cursor=";
            String encodedCursor = "%41".repeat(16_384);
            ExchangeResult accepted = request(handler, "GET", path + encodedCursor, false, token, "", Map.of());
            assertThat(accepted.status()).as(accepted.body()).isEqualTo(503);
            assertThat(accepted.body()).contains("UNAVAILABLE");

            ExchangeResult rejected = request(handler, "GET", path + encodedCursor + "%41", false, token, "", Map.of());
            assertThat(rejected.status()).as(rejected.body()).isEqualTo(400);
            assertThat(rejected.body()).contains("INVALID_REQUEST");
            assertThat(fixture.store().pullCalls()).isZero();
            assertThat(fixture.policy().observations()).isEmpty();
        } finally {
            fixture.runtime().close();
        }
    }

    @Test
    void nativeLifecycleCheckpointRejectsUndeclaredQueryBeforePolicyOrStoreRead() throws Exception {
        NativeLifecycleFixture fixture = nativeLifecycleFixture(AuthorizationStatus.ALLOW);
        try {
            HttpHandler handler = new MediaSecurityFilter(
                    new MediaHttpHandler(fixture.runtime()), "test", jwtEnvironment(), CLOCK);
            ExchangeResult result = request(handler, "GET", "/api/v1/lifecycle-events/checkpoint?cursor=x", false,
                    signedJwt(nativeLifecyclePermissions()), "", Map.of(
                            "X-Tenant-Id", TENANT,
                            "X-Principal-Id", "forged-principal"));

            assertThat(result.status()).as(result.body()).isEqualTo(400);
            assertThat(result.body()).contains("INVALID_REQUEST").doesNotContain("INTERNAL_ERROR");
            assertThat(fixture.policy().observations()).isEmpty();
            assertThat(fixture.store().operations()).isEmpty();
            assertThat(fixture.store().readCheckpointCalls()).isZero();
            assertThat(fixture.store().scopes()).isEmpty();
        } finally {
            fixture.runtime().close();
        }
    }

    @Test
    void nativeLifecycleDenyAndUnavailablePolicyNeverReadOrAdvanceFeedState() throws Exception {
        RSAKey oidcKey = OidcTestSupport.rsa("media-native-lifecycle-route");
        OidcAccessTokenVerifier oidcVerifier = nativeLifecycleOidcVerifier(oidcKey);
        String token = signedOidcJwt(nativeLifecyclePermissions(), oidcKey);
        for (AuthorizationStatus status : List.of(AuthorizationStatus.DENY, AuthorizationStatus.UNAVAILABLE)) {
            NativeLifecycleFixture fixture = nativeLifecycleFixture(status);
            MediaDevProjectTimelineRuntime projectRuntime = nativeLifecycleWorkspaceRuntime();
            try {
                HttpHandler handler = new MediaSecurityFilter(
                        new MediaHttpHandler(fixture.runtime(), null, null, projectRuntime,
                                (MediaDevProjectRenderRuntime) null)
                                .withCanonicalProjectListAuthorities(
                                        new MediaSharedWorkspaceMembership(new LifecycleAllowedGateway(CLOCK), CLOCK),
                                        new MediaSharedProjectListPolicy(null, CLOCK), CLOCK),
                        "production", oidcEnvironment(), CLOCK, oidcVerifier);
                Map<String, String> forgedIdentityHeaders = Map.of(
                        "X-Tenant-Id", TENANT,
                        "X-Principal-Id", "forged-principal");
                int expectedStatus = status == AuthorizationStatus.DENY ? 403 : 503;

                int readyCallsBeforeTerminal = fixture.store().readyCalls();
                ExchangeResult terminal = request(handler, "GET",
                        "/api/v1/jobs/by-lifecycle-ref/" + NativeLifecycleFixture.AGGREGATE_ALIAS,
                        false, token, "", forgedIdentityHeaders);
                assertThat(terminal.status()).as("terminal response: %s", terminal.body()).isEqualTo(expectedStatus);
                assertThat(fixture.store().readyCalls()).isEqualTo(readyCallsBeforeTerminal);
                assertThat(fixture.store().operations()).isEmpty();
                assertThat(fixture.store().resolvedAlias()).isNull();
                assertThat(fixture.store().readTerminalJobCalls()).isZero();

                assertThat(request(handler, "GET", "/api/v1/lifecycle-events", false,
                        token, "", forgedIdentityHeaders).status()).isEqualTo(expectedStatus);
                assertThat(request(handler, "GET", "/api/v1/lifecycle-events/checkpoint", false,
                        token, "", forgedIdentityHeaders).status()).isEqualTo(expectedStatus);
                assertThat(request(handler, "PUT", "/api/v1/lifecycle-events/checkpoint", false, token,
                        "{\"expectedVersion\":0,\"deliveryReceipt\":\"page-receipt\"}",
                        Map.of("Content-Type", "application/json", "X-Tenant-Id", TENANT,
                                "X-Principal-Id", "forged-principal"))
                        .status()).isEqualTo(expectedStatus);

                assertThat(fixture.policy().observations()).containsExactly(
                        new AuthorizationObservation(Operation.TERMINAL_JOB_READBACK, TENANT, oidcPrincipalId(),
                                NativeLifecycleFixture.AGGREGATE_ALIAS),
                        new AuthorizationObservation(Operation.FEED_READ, TENANT, oidcPrincipalId(), "media.lifecycle.v1"),
                        new AuthorizationObservation(Operation.CHECKPOINT_READ, TENANT, oidcPrincipalId(), "media.lifecycle.v1"),
                        new AuthorizationObservation(Operation.CHECKPOINT_ACK, TENANT, oidcPrincipalId(), "media.lifecycle.v1"));
                assertThat(fixture.store().readyCalls()).isEqualTo(readyCallsBeforeTerminal);
                assertThat(fixture.store().operations()).isEmpty();
                assertThat(fixture.store().readTerminalJobCalls()).isZero();
                assertThat(fixture.store().acknowledgeCalls()).isZero();
                assertThat(fixture.store().pullCalls()).isZero();
                assertThat(fixture.store().readCheckpointCalls()).isZero();
                assertThat(fixture.store().resolvedAlias()).isNull();
                assertThat(fixture.store().scopes()).isEmpty();
            } finally {
                projectRuntime.close();
                fixture.runtime().close();
            }
        }

        NativeLifecycleFixture fixture = nativeLifecycleFixture(AuthorizationStatus.ALLOW);
        try {
            HttpHandler handler = new MediaSecurityFilter(
                    new MediaHttpHandler(fixture.runtime()), "test", jwtEnvironment(), CLOCK);
            ExchangeResult mismatchedTenantHint = request(handler, "GET", "/api/v1/lifecycle-events", false,
                    signedJwt(nativeLifecyclePermissions()), "", Map.of(
                            "X-Tenant-Id", "forged-tenant", "X-Principal-Id", "forged-principal"));

            assertThat(mismatchedTenantHint.status()).isEqualTo(401);
            assertThat(mismatchedTenantHint.body()).contains("UNAUTHENTICATED");
            assertThat(fixture.policy().observations()).isEmpty();
            assertThat(fixture.store().operations()).isEmpty();
        } finally {
            fixture.runtime().close();
        }
    }

    @Test
    void malformedUtf8PathIdentityIsRejectedBeforeResourceLookup() throws Exception {
        var root = Files.createTempDirectory("media-http-invalid-path-utf8-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                java.util.List.of(new InertProvider(new AtomicInteger())),
                java.util.List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            ExchangeResult result = request(new MediaHttpHandler(runtime), "GET", "/api/v1/jobs/%FF", true);

            assertThat(result.status()).isEqualTo(400);
            assertThat(result.body()).contains("INVALID_REQUEST").doesNotContain("INTERNAL_ERROR");
        } finally {
            runtime.close();
        }
    }

    @Test
    void jobCancellationRejectsVersionAboveOpenApiSafeIntegerBeforeRuntimeLookup() throws Exception {
        var root = Files.createTempDirectory("media-http-cancel-version-bound-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new InertProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            String requestId = "cancel-version-bound";
            ExchangeResult result = request(
                    new MediaHttpHandler(runtime), "POST", "/api/v1/jobs/missing-job/cancel", true, null,
                    "{\"requestId\":\"" + requestId + "\",\"expectedJobVersion\":9007199254740992}",
                    Map.of("Idempotency-Key", requestId));

            assertThat(result.status()).isEqualTo(400);
            assertThat(result.body()).contains("INVALID_REQUEST").doesNotContain("JOB_NOT_FOUND", "INTERNAL_ERROR");
        } finally {
            runtime.close();
        }
    }

    @Test
    void jobCancellationRejectsUndeclaredQueryBeforeRuntimeLookup() throws Exception {
        var root = Files.createTempDirectory("media-http-cancel-query-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new InertProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            String requestId = "cancel-query-bound";
            ExchangeResult result = request(
                    new MediaHttpHandler(runtime), "POST", "/api/v1/jobs/missing-job/cancel?cursor=x", true, null,
                    "{\"requestId\":\"" + requestId + "\",\"expectedJobVersion\":1}",
                    Map.of("Idempotency-Key", requestId));

            assertThat(result.status()).isEqualTo(400);
            assertThat(result.body()).contains("INVALID_REQUEST").doesNotContain("JOB_NOT_FOUND", "INTERNAL_ERROR");
        } finally {
            runtime.close();
        }
    }

    @Test
    void captionVersionRegistrationRejectsUndeclaredQueryBeforeRuntimeReadiness() throws Exception {
        var root = Files.createTempDirectory("media-http-caption-registration-query-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new InertProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        MediaCaptionStore captionStore = mock(MediaCaptionStore.class);
        MediaSourceRightsAdministration rightsAdministration = mock(MediaSourceRightsAdministration.class);
        MediaCaptionRuntime captions = new MediaCaptionRuntime(captionStore, rightsAdministration, null, CLOCK);
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime, null, captions);
            ExchangeResult result = request(handler, "POST", "/api/v1/caption-versions?cursor=x", true, null,
                    "{}", Map.of("Idempotency-Key", "caption-query-bound"));

            assertThat(result.status()).as(result.body()).isEqualTo(400);
            assertThat(result.body()).contains("INVALID_REQUEST");
            org.mockito.Mockito.verify(captionStore, org.mockito.Mockito.never()).ready();
            org.mockito.Mockito.verify(rightsAdministration, org.mockito.Mockito.never()).ready();
            org.mockito.Mockito.verify(captionStore, org.mockito.Mockito.never())
                    .register(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.any());
        } finally {
            captions.close();
            runtime.close();
        }
    }

    @Test
    void captionVersionRegistrationRequiresJsonContentTypeBeforeRuntimeOrStoreEffects() throws Exception {
        var root = Files.createTempDirectory("media-http-caption-registration-content-type-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new InertProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        MediaCaptionStore captionStore = mock(MediaCaptionStore.class);
        MediaSourceRightsAdministration rightsAdministration = mock(MediaSourceRightsAdministration.class);
        when(captionStore.ready()).thenReturn(true);
        when(rightsAdministration.ready()).thenReturn(true);
        var registered = new com.ghatana.media.runtime.MediaCaptionContracts.Registered(
                "caption-content-type", "a".repeat(64), "caption-version-content-type", "receipt-content-type",
                "source-a", "source-version-a",
                com.ghatana.media.runtime.MediaCaptionContracts.ParentVersionKind.TRANSCRIPT_VERSION,
                "transcript-a", com.ghatana.media.runtime.MediaCaptionContracts.LanguageDisposition.UNCERTAIN,
                "source-clock-a", CLOCK.instant().toEpochMilli());
        when(captionStore.register(
                org.mockito.ArgumentMatchers.eq(TENANT),
                org.mockito.ArgumentMatchers.eq(PRINCIPAL),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(registered);
        MediaCaptionRuntime captions = new MediaCaptionRuntime(captionStore, rightsAdministration, null, CLOCK);
        String body = """
                {
                  "requestId": "caption-content-type",
                  "sourceArtifactId": "source-a",
                  "sourceArtifactVersionId": "source-version-a",
                  "parentVersionKind": "TRANSCRIPT_VERSION",
                  "parentVersionId": "transcript-a",
                  "sourceClockId": "source-clock-a",
                  "ticksPerSecond": 1000,
                  "sourceDurationTicks": 1000,
                  "languageDisposition": "UNCERTAIN",
                  "captionSegments": [
                    {"segmentId": "segment-1", "text": "caption", "startTick": 0,
                     "endTick": 500, "origin": "USER_EDITED"}
                  ]
                }
                """;
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime, null, captions);
            ExchangeResult missing = request(handler, "POST", "/api/v1/caption-versions", true, null,
                    body, Map.of("Idempotency-Key", "caption-content-type-missing"));
            ExchangeResult nonJson = request(handler, "POST", "/api/v1/caption-versions", true, null,
                    body, Map.of("Content-Type", "text/plain",
                            "Idempotency-Key", "caption-content-type-non-json"));
            ExchangeResult duplicateContentType = request(handler, "POST", "/api/v1/caption-versions", true, null,
                    body, Map.of("Content-Type", List.of("application/json", "application/json"),
                            "Idempotency-Key", "caption-content-type-duplicate"));

            assertThat(missing.status()).as(missing.body()).isEqualTo(400);
            assertThat(missing.body()).contains("INVALID_REQUEST");
            assertThat(nonJson.status()).as(nonJson.body()).isEqualTo(400);
            assertThat(nonJson.body()).contains("INVALID_REQUEST");
            assertThat(duplicateContentType.status()).as(duplicateContentType.body()).isEqualTo(400);
            assertThat(duplicateContentType.body()).contains("INVALID_REQUEST");
            org.mockito.Mockito.verify(captionStore, org.mockito.Mockito.never()).ready();
            org.mockito.Mockito.verify(rightsAdministration, org.mockito.Mockito.never()).ready();
            org.mockito.Mockito.verify(captionStore, org.mockito.Mockito.never())
                    .register(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.any());

            ExchangeResult json = request(handler, "POST", "/api/v1/caption-versions", true, null,
                    body, Map.of("Content-Type", "application/json; charset=utf-8",
                            "Idempotency-Key", "caption-content-type-valid"));
            assertThat(json.status()).as(json.body()).isEqualTo(201);
            assertThat(json.body()).contains("caption-content-type", "caption-version-content-type");
            org.mockito.Mockito.verify(captionStore, org.mockito.Mockito.times(1))
                    .register(org.mockito.ArgumentMatchers.eq(TENANT), org.mockito.ArgumentMatchers.eq(PRINCIPAL),
                            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.any());
        } finally {
            captions.close();
            runtime.close();
        }
    }

    @Test
    void artifactReadParsesBoundedOpaqueIdentityBeforeTenantScopedLookup() throws Exception {
        var root = Files.createTempDirectory("media-http-artifact-opaque-id-");
        var artifactStore = org.mockito.Mockito.spy(new LocalMediaRuntimeSupport.FileArtifactStore(root));
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                artifactStore,
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new InertProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime);
            String maximumId = "a".repeat(128);
            ExchangeResult maximum = request(handler, "GET", "/api/v1/artifacts/" + maximumId, true);
            ExchangeResult encodedAllowedCharacters = request(
                    handler, "GET", "/api/v1/artifacts/artifact%3Av1.owner%5Fone", true);
            List<String> malformedPaths = List.of(
                    "/api/v1/artifacts/" + "a".repeat(129),
                    "/api/v1/artifacts/-invalid-start",
                    "/api/v1/artifacts/encoded%20space",
                    "/api/v1/artifacts/plus+is-not-in-the-id-grammar");
            List<ExchangeResult> malformed = malformedPaths.stream()
                    .map(path -> {
                        try { return request(handler, "GET", path, true); }
                        catch (Exception failure) { throw new RuntimeException(failure); }
                    })
                    .toList();

            assertThat(maximum.status()).as(maximum.body()).isEqualTo(404);
            assertThat(maximum.body()).contains("ARTIFACT_NOT_FOUND");
            assertThat(encodedAllowedCharacters.status()).as(encodedAllowedCharacters.body()).isEqualTo(404);
            for (int index = 0; index < malformed.size(); index++) {
                assertThat(malformed.get(index).status()).as(malformedPaths.get(index)).isEqualTo(400);
                assertThat(malformed.get(index).body()).contains("INVALID_REQUEST")
                        .doesNotContain("INTERNAL_ERROR");
            }

            org.mockito.Mockito.clearInvocations(artifactStore);
            ExchangeResult unsupportedQuery = request(
                    handler, "GET", "/api/v1/artifacts/valid-artifact?cursor=x", true);
            assertThat(unsupportedQuery.status()).as(unsupportedQuery.body()).isEqualTo(400);
            assertThat(unsupportedQuery.body()).contains("INVALID_REQUEST");
            org.mockito.Mockito.verify(artifactStore, org.mockito.Mockito.never()).artifact(
                    org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
        } finally {
            runtime.close();
        }
    }

    @Test
    void artifactReadReturnsOnlyAnExactTenantPrincipalAndArtifactProjection() throws Exception {
        var root = Files.createTempDirectory("media-http-artifact-read-identity-");
        var artifactStore = org.mockito.Mockito.spy(new LocalMediaRuntimeSupport.FileArtifactStore(root));
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                artifactStore,
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new InertProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime);
            String digest = "a".repeat(64);
            Instant expiresAt = Instant.now().plusSeconds(600);
            var valid = new com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact(
                    TENANT, PRINCIPAL, "artifact-valid", "valid.wav", "audio/wav", 1, digest,
                    "private://tenant/artifact-valid", "INTERNAL", Instant.now(), expiresAt, Map.of());
            var wrongTenant = new com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact(
                    "other-tenant", PRINCIPAL, "artifact-wrong-tenant", "private.wav", "audio/wav", 1, digest,
                    "private://other-tenant/secret", "RESTRICTED", Instant.now(), expiresAt, Map.of());
            var wrongPrincipal = new com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact(
                    TENANT, "other-principal", "artifact-wrong-principal", "private.wav", "audio/wav", 1, digest,
                    "private://tenant/secret", "RESTRICTED", Instant.now(), expiresAt, Map.of());
            var wrongArtifact = new com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact(
                    TENANT, PRINCIPAL, "artifact-other", "private.wav", "audio/wav", 1, digest,
                    "private://tenant/secret", "RESTRICTED", Instant.now(), expiresAt, Map.of());
            org.mockito.Mockito.doReturn(java.util.Optional.of(valid)).when(artifactStore)
                    .artifact(TENANT, "artifact-valid");
            org.mockito.Mockito.doReturn(java.util.Optional.of(wrongTenant)).when(artifactStore)
                    .artifact(TENANT, "artifact-wrong-tenant");
            org.mockito.Mockito.doReturn(java.util.Optional.of(wrongPrincipal)).when(artifactStore)
                    .artifact(TENANT, "artifact-wrong-principal");
            org.mockito.Mockito.doReturn(java.util.Optional.of(wrongArtifact)).when(artifactStore)
                    .artifact(TENANT, "artifact-wrong-id");

            ExchangeResult validRead = request(handler, "GET", "/api/v1/artifacts/artifact-valid", true);
            assertThat(validRead.status()).as(validRead.body()).isEqualTo(200);
            assertThat(validRead.body()).contains(
                    "\"tenantId\":\"" + TENANT + "\"",
                    "\"principalId\":\"" + PRINCIPAL + "\"",
                    "\"artifactId\":\"artifact-valid\"")
                    .doesNotContain("versionId");

            for (String artifactId : List.of(
                    "artifact-wrong-tenant", "artifact-wrong-principal", "artifact-wrong-id")) {
                ExchangeResult refused = request(handler, "GET", "/api/v1/artifacts/" + artifactId, true);
                assertThat(refused.status()).as(artifactId + ": " + refused.body()).isEqualTo(404);
                assertThat(refused.body()).contains("ARTIFACT_NOT_FOUND")
                        .doesNotContain("other-tenant", "other-principal", "private://", "artifact-other");
            }
        } finally {
            runtime.close();
        }
    }

    @Test
    void v1ConsentGrantRejectsBeforeEffectWithoutCanonicalAuthorityAndReplayIdentity() throws Exception {
        var root = Files.createTempDirectory("media-http-consent-authenticated-principal-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new InertProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        MediaConsentAdministration administration = mock(MediaConsentAdministration.class);
        when(administration.ready()).thenReturn(true);
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime, administration);
            String grantBody = "{\"purposes\":[\"transcription\"],\"allowedRegions\":[],"
                    + "\"externalProcessingAllowed\":false,\"biometricProcessingAllowed\":false}";
            ExchangeResult unsupportedQuery = request(handler, "POST", "/api/v1/consents?cursor=x", true, null,
                    grantBody, Map.of("X-Principal-Id", "forged-principal"));
            assertThat(unsupportedQuery.status()).as(unsupportedQuery.body()).isEqualTo(400);
            assertThat(unsupportedQuery.body()).contains("INVALID_REQUEST");
            org.mockito.Mockito.verifyNoInteractions(administration);

            ExchangeResult malformedBody = request(handler, "POST", "/api/v1/consents", true, null,
                    "{", Map.of("Content-Type", "application/json"));
            assertThat(malformedBody.status()).as(malformedBody.body()).isEqualTo(400);
            assertThat(malformedBody.body()).contains("INVALID_REQUEST");

            ExchangeResult result = request(handler, "POST", "/api/v1/consents", true, null,
                    grantBody, Map.of(
                            "Content-Type", "application/json",
                            "X-Principal-Id", "forged-principal",
                            "X-Tenant-Id", "forged-tenant"));

            assertThat(result.status()).as(result.body()).isEqualTo(422);
            assertThat(result.body()).contains("CONSENT_REQUEST_ID_REQUIRED", "NO_EFFECT");
            org.mockito.Mockito.verifyNoInteractions(administration);
        } finally {
            runtime.close();
        }
    }

    @Test
    void consentGrantUsesVerifiedActorCurrentPolicyAndReturnsTheDurableReceiptOnReplay() throws Exception {
        var root = Files.createTempDirectory("media-http-consent-grant-policy-");
        var audit = new RecordingPolicyAuditSink();
        var policy = consentGrantPolicy(root, audit);
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(), new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)), MediaLifecyclePublisher.disabled(),
                List.of(new InertProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(), null, null,
                Clock.systemUTC(), null, MediaNativeLifecycleFeedService.unavailable(), policy);
        assertThat(policy.ready()).isTrue();
        assertThat(runtime.sharedPolicyRuntime()).isSameAs(policy);
        var verifiedActor = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                TENANT, PRINCIPAL, Instant.now(), AssuranceSource.OIDC_VERIFIED);
        assertThat(verifiedActor.idpVerified()).isTrue();
        MediaConsentAdministration administration = mock(MediaConsentAdministration.class);
        when(administration.ready()).thenReturn(true);
        AtomicInteger grantCalls = new AtomicInteger();
        AtomicReference<MediaConsentAdministration.ConsentRecord> storedRecord = new AtomicReference<>();
        when(administration.grant(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(invocation -> {
                    MediaConsentAdministration.GrantRequest grant = invocation.getArgument(0);
                    boolean replayed = grantCalls.getAndIncrement() > 0;
                    var record = new MediaConsentAdministration.ConsentRecord(
                            grant.tenantId(), "consent-created", grant.principalId(), grant.purposes(),
                            grant.allowedRegions(), grant.externalProcessingAllowed(),
                            grant.biometricProcessingAllowed(), CLOCK.instant(), grant.expiresAt(), null, 1);
                    storedRecord.set(record);
                    return new MediaConsentAdministration.ConsentMutationResult(record, grant.requestId(),
                            grant.payloadFingerprint(), "receipt:" + grant.requestId(), grant.authorityRef(),
                            CLOCK.instant(), replayed);
                });
        when(administration.inspect(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(invocation -> new MediaConsentAdministration.ConsentObservation<>(
                        Optional.ofNullable(storedRecord.get()), "consent-read-v1", CLOCK.instant()));
        AtomicInteger revokeCalls = new AtomicInteger();
        when(administration.revoke(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(invocation -> {
                    MediaConsentAdministration.RevokeRequest revoke = invocation.getArgument(0);
                    boolean replayed = revokeCalls.getAndIncrement() > 0;
                    var revoked = new MediaConsentAdministration.ConsentRecord(
                            revoke.tenantId(), revoke.consentId(), revoke.principalId(),
                            revoke.expectedRecord().purposes(), revoke.expectedRecord().allowedRegions(),
                            revoke.expectedRecord().externalProcessingAllowed(),
                            revoke.expectedRecord().biometricProcessingAllowed(),
                            revoke.expectedRecord().grantedAt(), revoke.expectedRecord().expiresAt(),
                            CLOCK.instant(), revoke.expectedVersion() + 1);
                    storedRecord.set(revoked);
                    return Optional.of(new MediaConsentAdministration.ConsentMutationResult(
                            revoked, revoke.requestId(), revoke.payloadFingerprint(),
                            "receipt:" + revoke.requestId(), revoke.authorityRef(), CLOCK.instant(), replayed));
                });
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime, administration);
            String grantBody = "{\"requestId\":\"grant-route-1\",\"purposes\":[\"transcription\"],"
                    + "\"allowedRegions\":[],\"externalProcessingAllowed\":false,"
                    + "\"biometricProcessingAllowed\":false}";
            Map<String, String> headers = Map.of(
                    "Content-Type", "application/json",
                    "Idempotency-Key", "grant-route-1",
                    "X-Correlation-Id", "grant-trace-1",
                    "X-Tenant-Id", "forged-tenant",
                    "X-Principal-Id", "forged-principal");

            ExchangeResult created = request(handler, "POST", "/api/v1/consents", true, null, grantBody,
                    headers, AssuranceSource.OIDC_VERIFIED);
            assertThat(created.status()).as(created.body()).isEqualTo(201);
            assertThat(created.responseHeaders().getFirst("Cache-Control")).isEqualTo("private, no-store");
            assertThat(created.responseHeaders().getFirst("ETag")).isEqualTo("\"1\"");
            assertThat(created.responseHeaders().getFirst("X-Media-Consent-Receipt"))
                    .isEqualTo("receipt:grant-route-1");
            assertThat(created.responseHeaders().getFirst("Idempotency-Replayed")).isEqualTo("false");
            assertThat(created.body()).contains("\"tenantId\":\"" + TENANT + "\"",
                    "\"principalId\":\"" + PRINCIPAL + "\"", "\"outcome\":\"GRANT_RECORDED\"")
                    .doesNotContain("forged-tenant", "forged-principal");

            ExchangeResult replay = request(handler, "POST", "/api/v1/consents", true, null, grantBody,
                    headers, AssuranceSource.OIDC_VERIFIED);
            assertThat(replay.status()).as(replay.body()).isEqualTo(201);
            assertThat(replay.responseHeaders().getFirst("X-Media-Consent-Receipt"))
                    .isEqualTo("receipt:grant-route-1");
            assertThat(replay.responseHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
            assertThat(grantCalls).hasValue(2);
            assertThat(audit.decisions).hasSize(2).allSatisfy(decision -> {
                assertThat(decision.outcome()).isEqualTo(com.ghatana.governance.PolicyDecisionOutcome.ALLOW);
                Map<?, ?> attributes = decision.context().attributes();
                assertThat(attributes.get("actorPrincipalId")).isEqualTo(PRINCIPAL);
                assertThat(attributes.get("policyTargetType")).isEqualTo("MEDIA_CONSENT");
                assertThat(attributes.get("policyTargetId")).isEqualTo("media.principal/" + PRINCIPAL);
                assertThat(attributes.get("requestId")).isEqualTo("grant-route-1");
            });

            Map<String, String> revokeHeaders = Map.of(
                    "Idempotency-Key", "revoke-route-1",
                    "If-Match", "\"1\"",
                    "X-Correlation-Id", "revoke-trace-1",
                    "X-Tenant-Id", "forged-tenant",
                    "X-Principal-Id", "forged-principal");
            ExchangeResult revoked = request(handler, "DELETE", "/api/v1/consents/consent-created", true,
                    null, "", revokeHeaders, AssuranceSource.OIDC_VERIFIED);
            assertThat(revoked.status()).as(revoked.body()).isEqualTo(200);
            assertThat(revoked.responseHeaders().getFirst("Cache-Control")).isEqualTo("private, no-store");
            assertThat(revoked.responseHeaders().getFirst("ETag")).isEqualTo("\"2\"");
            assertThat(revoked.responseHeaders().getFirst("X-Media-Consent-Receipt"))
                    .isEqualTo("receipt:revoke-route-1");
            assertThat(revoked.responseHeaders().getFirst("Idempotency-Replayed")).isEqualTo("false");
            assertThat(revoked.body()).contains("\"tenantId\":\"" + TENANT + "\"",
                    "\"principalId\":\"" + PRINCIPAL + "\"", "\"outcome\":\"CONSENT_REVOKED\"",
                    "\"version\":2", "\"revokedAt\"")
                    .doesNotContain("forged-tenant", "forged-principal");

            ExchangeResult revokeReplay = request(handler, "DELETE", "/api/v1/consents/consent-created", true,
                    null, "", revokeHeaders, AssuranceSource.OIDC_VERIFIED);
            assertThat(revokeReplay.status()).as(revokeReplay.body()).isEqualTo(200);
            assertThat(revokeReplay.responseHeaders().getFirst("ETag")).isEqualTo("\"2\"");
            assertThat(revokeReplay.responseHeaders().getFirst("X-Media-Consent-Receipt"))
                    .isEqualTo("receipt:revoke-route-1");
            assertThat(revokeReplay.responseHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
            assertThat(revokeCalls).hasValue(2);
            assertThat(audit.decisions).hasSize(4).allSatisfy(decision ->
                    assertThat(decision.outcome()).isEqualTo(com.ghatana.governance.PolicyDecisionOutcome.ALLOW));
            assertThat(audit.decisions.subList(2, 4)).allSatisfy(decision -> {
                Map<?, ?> attributes = decision.context().attributes();
                assertThat(attributes.get("operation")).isEqualTo(MediaConsentAdministration.REVOKE_OPERATION);
                assertThat(attributes.get("actorPrincipalId")).isEqualTo(PRINCIPAL);
                assertThat(attributes.get("policyTargetType")).isEqualTo("MEDIA_CONSENT");
                assertThat(attributes.get("policyTargetId")).isEqualTo("media.consent/consent-created");
                assertThat(attributes.get("requestId")).isEqualTo("revoke-route-1");
            });
        } finally {
            runtime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void consentReadsUseAuthenticatedPrincipalAndExposeSnapshotMetadata() throws Exception {
        var root = Files.createTempDirectory("media-http-consent-authenticated-principal-reads-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new InertProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        MediaConsentAdministration administration = mock(MediaConsentAdministration.class);
        when(administration.ready()).thenReturn(true);
        var emptyList = new MediaConsentAdministration.ConsentObservation<>(List.<MediaConsentAdministration.ConsentRecord>of(),
                "test-snapshot-1", Instant.parse("2026-12-12T12:00:00Z"));
        when(administration.listObserved(TENANT, PRINCIPAL, 100)).thenReturn(emptyList);
        var consent = new MediaConsentAdministration.ConsentRecord(
                TENANT, "consent-a", PRINCIPAL, Set.of("transcription"), Set.of("us-east-1"),
                true, false, Instant.parse("2026-11-05T19:00:00Z"), Instant.parse("2026-11-05T19:30:00Z"),
                Instant.parse("2026-11-05T19:45:00Z"), 2);
        when(administration.inspect(TENANT, PRINCIPAL, "consent-a"))
                .thenReturn(new MediaConsentAdministration.ConsentObservation<>(java.util.Optional.of(consent),
                        "test-snapshot-2", Instant.parse("2026-12-12T12:00:01Z")));
        when(administration.inspect(TENANT, PRINCIPAL, "consent-missing"))
                .thenReturn(new MediaConsentAdministration.ConsentObservation<>(java.util.Optional.empty(),
                        "test-snapshot-3", Instant.parse("2026-12-12T12:00:02Z")));
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime, administration);
            ExchangeResult listed = request(handler, "GET", "/api/v1/consents", true, null, "",
                    Map.of("X-Principal-Id", "forged-principal"));
            ExchangeResult read = request(handler, "GET", "/api/v1/consents/consent-a", true, null, "",
                    Map.of("X-Principal-Id", "forged-principal"));
            ExchangeResult missing = request(handler, "GET", "/api/v1/consents/consent-missing", true);
            ExchangeResult revoked = request(handler, "DELETE", "/api/v1/consents/consent-a", true, null, "",
                    Map.of("X-Principal-Id", "forged-principal", "X-Correlation-Id", "correlation-a"));

            assertThat(listed.status()).as(listed.body()).isEqualTo(200);
            assertThat(read.status()).as(read.body()).isEqualTo(200);
            assertThat(read.body()).contains("\"record\"", "\"observedAt\"", "\"readVersion\"", "\"version\":2")
                    .doesNotContain("activeAt");
            assertThat(missing.status()).as(missing.body()).isEqualTo(404);
            assertThat(revoked.status()).as(revoked.body()).isEqualTo(422);
            assertThat(revoked.body()).contains("CONSENT_REQUEST_ID_REQUIRED", "NO_EFFECT");
            org.mockito.Mockito.verify(administration).listObserved(TENANT, PRINCIPAL, 100);
            org.mockito.Mockito.verify(administration).inspect(TENANT, PRINCIPAL, "consent-a");
            org.mockito.Mockito.verify(administration).inspect(TENANT, PRINCIPAL, "consent-missing");
            org.mockito.Mockito.verify(administration, org.mockito.Mockito.never()).revoke(
                    org.mockito.ArgumentMatchers.any(MediaConsentAdministration.RevokeRequest.class));
        } finally {
            runtime.close();
        }
    }

    @Test
    void consentListRejectsUnsupportedQueryBeforeAdministrationRead() throws Exception {
        var root = Files.createTempDirectory("media-http-consent-query-bound-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new InertProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        MediaConsentAdministration administration = mock(MediaConsentAdministration.class);
        when(administration.ready()).thenReturn(true);
        when(administration.listObserved(TENANT, PRINCIPAL, 25)).thenReturn(
                new MediaConsentAdministration.ConsentObservation<>(List.of(), "test-snapshot-1", Instant.now()));
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime, administration);
            ExchangeResult unsupported = request(handler, "GET", "/api/v1/consents?limit=25&cursor=ignored",
                    true, null, "", Map.of());

            assertThat(unsupported.status()).as(unsupported.body()).isEqualTo(400);
            assertThat(unsupported.body()).contains("INVALID_REQUEST");

            ExchangeResult invalidLimit = request(handler, "GET", "/api/v1/consents?limit=0",
                    true, null, "", Map.of());
            assertThat(invalidLimit.status()).as(invalidLimit.body()).isEqualTo(400);
            assertThat(invalidLimit.body()).contains("INVALID_REQUEST");

            ExchangeResult duplicateLimit = request(handler, "GET", "/api/v1/consents?limit=25&limit=50",
                    true, null, "", Map.of());
            assertThat(duplicateLimit.status()).as(duplicateLimit.body()).isEqualTo(400);
            assertThat(duplicateLimit.body()).contains("INVALID_REQUEST");

            org.mockito.Mockito.verify(administration, org.mockito.Mockito.never()).listObserved(
                    org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.anyInt());

            ExchangeResult supported = request(handler, "GET", "/api/v1/consents?limit=25",
                    true, null, "", Map.of());
            assertThat(supported.status()).as(supported.body()).isEqualTo(200);
            org.mockito.Mockito.verify(administration).listObserved(TENANT, PRINCIPAL, 25);
        } finally {
            runtime.close();
        }
    }

    @Test
    void consentRoutesRejectMissingAuthenticatedActorBeforeAdministrationCalls() throws Exception {
        var root = Files.createTempDirectory("media-http-consent-missing-actor-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new InertProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        MediaConsentAdministration administration = mock(MediaConsentAdministration.class);
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime, administration);
            List<ExchangeResult> results = List.of(
                    request(handler, "POST", "/api/v1/consents", false, null,
                            "{\"purposes\":[\"transcription\"],\"allowedRegions\":[],"
                                    + "\"externalProcessingAllowed\":false,\"biometricProcessingAllowed\":false}",
                            Map.of()),
                    request(handler, "GET", "/api/v1/consents", false),
                    request(handler, "GET", "/api/v1/consents/consent-a", false),
                    request(handler, "DELETE", "/api/v1/consents/consent-a", false, null, "",
                            Map.of("X-Correlation-Id", "correlation-a")));

            assertThat(results).allSatisfy(result -> {
                assertThat(result.status()).isEqualTo(401);
                assertThat(result.body()).contains("UNAUTHENTICATED");
            });
            org.mockito.Mockito.verifyNoInteractions(administration);
        } finally {
            runtime.close();
        }
    }

    @Test
    void consentRevokeTreatsCorrelationAsTraceOnlyAndBoundsIt() throws Exception {
        var root = Files.createTempDirectory("media-http-consent-correlation-bound-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                java.util.List.of(new InertProvider(new AtomicInteger())),
                java.util.List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        MediaConsentAdministration administration = mock(MediaConsentAdministration.class);
        when(administration.ready()).thenReturn(true);
        String maximumCorrelationId = "c".repeat(255);
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime, administration);
            String path = "/api/v1/consents/consent-a";
            ExchangeResult atMaximum = request(handler, "DELETE", path, true, null, "",
                    Map.of("X-Correlation-Id", maximumCorrelationId));
            ExchangeResult oversized = request(handler, "DELETE", path, true, null, "",
                    Map.of("X-Correlation-Id", "c".repeat(256)));
            ExchangeResult missing = request(handler, "DELETE", path, true, null, "", Map.of());
            ExchangeResult bodyMissingRequestId = request(handler, "DELETE", path, true, null, "{}",
                    Map.of("Idempotency-Key", "request-id-from-header", "If-Match", "\"1\""));

            assertThat(atMaximum.status()).as(atMaximum.body()).isEqualTo(422);
            assertThat(atMaximum.body()).contains("CONSENT_REQUEST_ID_REQUIRED", "NO_EFFECT");
            assertThat(oversized.status()).isEqualTo(400);
            assertThat(oversized.body()).contains("INVALID_REQUEST");
            assertThat(missing.status()).isEqualTo(422);
            assertThat(missing.body()).contains("CONSENT_REQUEST_ID_REQUIRED");
            assertThat(bodyMissingRequestId.status()).isEqualTo(400);
            assertThat(bodyMissingRequestId.body()).contains("INVALID_REQUEST");
            org.mockito.Mockito.verify(administration, org.mockito.Mockito.never()).inspect(
                    org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.anyString());
            org.mockito.Mockito.verify(administration, org.mockito.Mockito.never()).revoke(
                    org.mockito.ArgumentMatchers.any(MediaConsentAdministration.RevokeRequest.class));
        } finally {
            runtime.close();
        }
    }

    @Test
    void consentRevokeRejectsUndeclaredQueryBeforeAdministrationCall() throws Exception {
        var root = Files.createTempDirectory("media-http-consent-revoke-query-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new InertProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        MediaConsentAdministration administration = mock(MediaConsentAdministration.class);
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime, administration);
            ExchangeResult unsupportedQuery = request(handler, "DELETE",
                    "/api/v1/consents/consent-a?cursor=x", true, null, "",
                    Map.of("X-Correlation-Id", "correlation-a"));

            assertThat(unsupportedQuery.status()).as(unsupportedQuery.body()).isEqualTo(400);
            assertThat(unsupportedQuery.body()).contains("INVALID_REQUEST");
            org.mockito.Mockito.verifyNoInteractions(administration);
        } finally {
            runtime.close();
        }
    }

    @Test
    void consentPathIdEnforcesDeclaredLengthBeforeLookup() throws Exception {
        var root = Files.createTempDirectory("media-http-consent-id-bound-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                java.util.List.of(new InertProvider(new AtomicInteger())),
                java.util.List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        MediaConsentAdministration administration = mock(MediaConsentAdministration.class);
        when(administration.ready()).thenReturn(true);
        when(administration.inspect(TENANT, PRINCIPAL, "c".repeat(255))).thenReturn(
                new MediaConsentAdministration.ConsentObservation<>(java.util.Optional.empty(),
                        "test-snapshot-1", Instant.now()));
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime, administration);
            ExchangeResult atMaximum = request(handler, "GET",
                    "/api/v1/consents/" + "c".repeat(255), true);
            ExchangeResult oversized = request(handler, "GET",
                    "/api/v1/consents/" + "c".repeat(256), true);

            assertThat(atMaximum.status()).as(atMaximum.body()).isEqualTo(404);
            assertThat(oversized.status()).isEqualTo(400);
            assertThat(oversized.body()).contains("INVALID_REQUEST").doesNotContain("INTERNAL_ERROR");
            org.mockito.Mockito.verify(administration, org.mockito.Mockito.times(1))
                    .inspect(TENANT, PRINCIPAL, "c".repeat(255));

            org.mockito.Mockito.clearInvocations(administration);
            ExchangeResult unsupportedQuery = request(handler, "GET",
                    "/api/v1/consents/" + "c".repeat(255) + "?cursor=x", true);
            assertThat(unsupportedQuery.status()).as(unsupportedQuery.body()).isEqualTo(400);
            assertThat(unsupportedQuery.body()).contains("INVALID_REQUEST");
            org.mockito.Mockito.verify(administration, org.mockito.Mockito.never()).ready();
            org.mockito.Mockito.verify(administration, org.mockito.Mockito.never())
                    .inspect(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                            org.mockito.ArgumentMatchers.anyString());
        } finally {
            runtime.close();
        }
    }

    @Test
    void uploadStatusDistinguishesStoreUnavailabilityFromScopedAbsence() throws Exception {
        var root = Files.createTempDirectory("media-http-upload-status-outage-");
        var store = org.mockito.Mockito.spy(new LocalMediaRuntimeSupport.FileArtifactStore(root));
        String uploadId = "upload-unavailable";
        String path = "/api/v1/artifacts/uploads/" + uploadId;
        org.mockito.Mockito.doThrow(new IllegalStateException("private database details"))
                .doCallRealMethod().when(store).upload(TENANT, uploadId);
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                store, new LocalMediaRuntimeSupport.JobStore(), new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new InertProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime);
            assertThat(request(handler, "GET", path, false).status()).isEqualTo(401);
            assertThat(request(handler, "GET", path + "?cursor=x", true).status()).isEqualTo(400);
            org.mockito.Mockito.verify(store, org.mockito.Mockito.never()).upload(TENANT, uploadId);

            ExchangeResult unavailable = request(handler, "GET", path, true);
            assertThat(unavailable.status()).as(unavailable.body()).isEqualTo(503);
            assertThat(unavailable.body()).contains("\"code\":\"UNAVAILABLE\"", "\"retryable\":true")
                    .doesNotContain("private database details", "UPLOAD_NOT_FOUND", "MEDIA_STATE_CONFLICT");

            ExchangeResult absent = request(handler, "GET", path, true);
            assertThat(absent.status()).as(absent.body()).isEqualTo(404);
            assertThat(absent.body()).contains("UPLOAD_NOT_FOUND");
        } finally {
            runtime.close();
        }
    }

    @Test
    void negativeUploadChunkIndexIsRejectedByDeclaredPathConstraintBeforeLookup() throws Exception {
        var root = Files.createTempDirectory("media-http-negative-chunk-index-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                java.util.List.of(new InertProvider(new AtomicInteger())),
                java.util.List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            ExchangeResult result = request(new MediaHttpHandler(runtime), "PUT",
                    "/api/v1/artifacts/uploads/missing/chunks/-1", true);

            assertThat(result.status()).isEqualTo(400);
            assertThat(result.body()).contains("INVALID_REQUEST").doesNotContain("UPLOAD_NOT_FOUND");

            ExchangeResult outOfRange = request(new MediaHttpHandler(runtime), "PUT",
                    "/api/v1/artifacts/uploads/missing/chunks/2147483648", true);
            assertThat(outOfRange.status()).isEqualTo(400);
            assertThat(outOfRange.body()).contains("INVALID_REQUEST").doesNotContain("INTERNAL_ERROR");
        } finally {
            runtime.close();
        }
    }

    @Test
    void negativeStreamFrameSequenceIsRejectedByDeclaredPathConstraintBeforeLookup() throws Exception {
        var root = Files.createTempDirectory("media-http-negative-frame-sequence-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                java.util.List.of(new InertProvider(new AtomicInteger())),
                java.util.List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            ExchangeResult result = request(new MediaHttpHandler(runtime), "POST",
                    "/api/v1/streams/missing/frames/-1", true);

            assertThat(result.status()).isEqualTo(400);
            assertThat(result.body()).contains("INVALID_REQUEST")
                    .doesNotContain("NOT_FOUND", "STREAM_NOT_FOUND");

            ExchangeResult outOfRange = request(new MediaHttpHandler(runtime), "POST",
                    "/api/v1/streams/missing/frames/9223372036854775808", true);
            assertThat(outOfRange.status()).isEqualTo(400);
            assertThat(outOfRange.body()).contains("INVALID_REQUEST").doesNotContain("INTERNAL_ERROR");
        } finally {
            runtime.close();
        }
    }

    @Test
    void operationalProbesEnforceTheirDeclaredGetMethod() throws Exception {
        var root = Files.createTempDirectory("media-http-health-methods-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                java.util.List.of(), java.util.List.of());
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime);
            for (var route : MediaRouteManifest.all().stream().filter(route -> route.publicAccess()).toList()) {
                ExchangeResult result = request(handler, "POST", concretePath(route.path()), false);
                assertThat(result.status()).as("method mismatch for %s", route.path()).isEqualTo(405);
                assertThat(result.body()).contains("METHOD_NOT_ALLOWED");
            }
        } finally {
            runtime.close();
        }
    }

    @Test
    void livenessDoesNotProbeRuntimeDependencies() throws Exception {
        var root = Files.createTempDirectory("media-http-liveness-is-independent-");
        AtomicInteger readinessChecks = new AtomicInteger();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new ReadinessCountingProvider(readinessChecks, true)),
                List.of());
        try {
            // Ignore any composition-time capability binding. The liveness request itself
            // must not probe dependency readiness or provider readiness.
            readinessChecks.set(0);
            ExchangeResult result = request(new MediaHttpHandler(runtime), "GET", "/health/live", false);

            assertThat(result.status()).isEqualTo(200);
            assertThat(result.body()).contains("\"status\":\"LIVE\"");
            assertThat(readinessChecks).hasValue(0);
        } finally {
            runtime.close();
        }
    }

    @Test
    void startupCompletionDoesNotDependOnProviderReadiness() throws Exception {
        var root = Files.createTempDirectory("media-http-startup-is-independent-");
        AtomicInteger readinessChecks = new AtomicInteger();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new ReadinessCountingProvider(readinessChecks, false)),
                List.of());
        try {
            // A handler can be installed only after runtime composition, even if an
            // external provider is still unavailable. Startup and readiness are distinct.
            readinessChecks.set(0);
            MediaHttpHandler handler = new MediaHttpHandler(runtime);
            ExchangeResult startup = request(handler, "GET", "/health/startup", false);

            assertThat(startup.status()).isEqualTo(200);
            assertThat(startup.body()).contains("\"status\":\"STARTED\"");
            assertThat(readinessChecks).hasValue(0);

            ExchangeResult readiness = request(handler, "GET", "/health/ready", false);
            assertThat(readiness.status()).isEqualTo(503);
            assertThat(readiness.body()).contains("NOT_READY", "\"readinessScope\":\"FULL_PRODUCT\"");
            assertThat(readinessChecks.get()).isGreaterThan(0);
        } finally {
            runtime.close();
        }
    }

    @Test
    void isolatedDevelopmentReadinessProbeNamesCoreExecutionScope() throws Exception {
        var root = Files.createTempDirectory("media-http-isolated-readiness-scope-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "dev", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root,
                        0, 1, 1, false, true),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new ReadinessCountingProvider(new AtomicInteger(), false)),
                List.of());
        try {
            ExchangeResult readiness = request(new MediaHttpHandler(runtime), "GET", "/health/ready", false);

            assertThat(readiness.status()).isEqualTo(503);
            assertThat(readiness.body()).contains("\"readinessScope\":\"CORE_EXECUTION\"");
        } finally {
            runtime.close();
        }
    }

    @Test
    void prometheusScrapeDoesNotProbeProviderReadiness() throws Exception {
        var root = Files.createTempDirectory("media-http-metrics-is-independent-");
        AtomicInteger readinessChecks = new AtomicInteger();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new ReadinessCountingProvider(readinessChecks, false)),
                List.of());
        try {
            readinessChecks.set(0);
            ExchangeResult scrape = request(new MediaHttpHandler(runtime), "GET", "/metrics", false,
                    null, "", Map.of("Accept", "text/plain; version=0.0.4"));

            assertThat(scrape.status()).isEqualTo(200);
            assertThat(scrape.responseHeaders().getFirst("Content-Type"))
                    .startsWith("text/plain; version=0.0.4");
            assertThat(scrape.body()).contains("media_workflow_events_total");
            assertThat(readinessChecks).hasValue(0);
        } finally {
            runtime.close();
        }
    }

    @Test
    void runtimeInfoDoesNotProbeProviderReadiness() throws Exception {
        var root = Files.createTempDirectory("media-http-info-is-independent-");
        AtomicInteger readinessChecks = new AtomicInteger();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new ReadinessCountingProvider(readinessChecks, false)),
                List.of());
        try {
            readinessChecks.set(0);
            ExchangeResult result = request(new MediaHttpHandler(runtime), "GET", "/info", false);

            assertThat(result.status()).isEqualTo(200);
            assertThat(result.body()).contains(
                    "\"service\":\"media\"",
                    "\"metadataIntegration\":\"data-cloud-capability\"",
                    "\"genericModelIntegration\":\"ai-inference-capability\"");
            assertThat(readinessChecks).hasValue(0);
        } finally {
            runtime.close();
        }
    }

    @Test
    void providersRouteRejectsUndeclaredQueryBeforeReadingProviderReadiness() throws Exception {
        var root = Files.createTempDirectory("media-http-providers-query-");
        AtomicInteger readinessChecks = new AtomicInteger();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new ReadinessCountingProvider(readinessChecks, true)),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime);
            ExchangeResult baseline = request(handler, "GET", "/api/v1/unmatched", true);
            assertThat(baseline.status()).isEqualTo(404);
            readinessChecks.set(0);
            ExchangeResult result = request(handler, "GET", "/api/v1/providers?cursor=x", true);

            assertThat(result.status()).isEqualTo(400);
            assertThat(result.body()).contains("INVALID_REQUEST");
            assertThat(readinessChecks).hasValue(0);
        } finally {
            runtime.close();
        }
    }

    @Test
    void overallHealthRoutesReturnRuntimeSnapshotWhenNotReady() throws Exception {
        var root = Files.createTempDirectory("media-http-overall-health-snapshot-");
        AtomicInteger readinessChecks = new AtomicInteger();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new ReadinessCountingProvider(readinessChecks, false)),
                List.of());
        try {
            readinessChecks.set(0);
            MediaHttpHandler handler = new MediaHttpHandler(runtime);
            for (String path : List.of("/health", "/api/v1/health")) {
                ExchangeResult result = request(handler, "GET", path, false);

                assertThat(result.status()).as(path).isEqualTo(503);
                assertThat(result.body()).as(path).contains(
                        "\"status\":\"DOWN\"",
                        "\"readiness\"",
                        "\"activeJobs\"",
                        "\"activeStreams\"",
                        "\"providerHealth\"");
            }
            assertThat(readinessChecks.get()).isGreaterThan(0);
        } finally {
            runtime.close();
        }
    }

    @Test
    void everyProtectedManifestRouteRequiresServerAuthenticatedIdentityAndReachesADeclaredHandler() throws Exception {
        var root = Files.createTempDirectory("media-http-route-matrix-");
        AtomicInteger providerEffects = new AtomicInteger();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                java.util.List.of(new InertProvider(providerEffects)),
                java.util.List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime);
            RSAKey signingKey = OidcTestSupport.rsa("media-protected-route-matrix");
            OidcAccessTokenVerifier oidcVerifier = nativeLifecycleOidcVerifier(signingKey);
            MediaSecurityFilter securityFilter = new MediaSecurityFilter(
                    handler, "production", Map.of(
                            OidcConfig.REQUIRED, "true",
                            OidcConfig.ISSUER, OidcTestSupport.ISSUER,
                            OidcConfig.AUDIENCE, OidcTestSupport.AUDIENCE), CLOCK, oidcVerifier);
            String authorizedToken = signedOidcJwt(MediaRouteManifest.all().stream()
                    .filter(route -> !route.publicAccess())
                    .map(route -> MediaRouteManifest.requiredPermission(route.method(), concretePath(route.path())))
                    .filter(permission -> permission != null)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet()), signingKey);
            ExchangeResult wrongPermission = request(securityFilter, "POST", "/api/v1/jobs", false,
                    signedOidcJwt(Set.of("media:job:read"), signingKey));
            assertThat(wrongPermission.status()).isEqualTo(403);
            assertThat(wrongPermission.body()).contains("FORBIDDEN");
            for (var route : MediaRouteManifest.all()) {
                String concretePath = concretePath(route.path());
                if (route.publicAccess()) {
                    ExchangeResult publicResult = request(handler, route.method(), concretePath, false);
                    assertThat(publicResult.status())
                            .as("public route %s %s", route.method(), concretePath)
                            .isEqualTo(200);
                    ExchangeResult filteredPublic = request(securityFilter, route.method(), concretePath, false);
                    assertThat(filteredPublic.status())
                            .as("public route %s %s remains reachable through the security filter", route.method(), concretePath)
                            .isEqualTo(200);
                    continue;
                }

                ExchangeResult filterDenied = request(securityFilter, route.method(), concretePath, false);
                assertThat(filterDenied.status())
                        .as("security filter denies missing credentials for %s %s", route.method(), concretePath)
                        .isEqualTo(401);

                ExchangeResult unauthenticated = request(handler, route.method(), concretePath, false);
                assertThat(unauthenticated.status())
                        .as("authentication gate for %s %s", route.method(), concretePath)
                        .isEqualTo(401);
                assertThat(unauthenticated.body())
                        .contains("UNAUTHENTICATED")
                        .doesNotContain(TENANT, PRINCIPAL);

                ExchangeResult scoped = request(handler, route.method(), concretePath, true);
                assertThat(scoped.status() == 503 || (scoped.status() >= 200 && scoped.status() < 500))
                        .as("declared route %s %s must not become an internal server error", route.method(), concretePath)
                        .isTrue();
                assertThat(scoped.body())
                        .as("declared route %s %s must not fall through to the generic router", route.method(), concretePath)
                        .doesNotContain("\"code\":\"INTERNAL_ERROR\"", "\"message\":\"Route not found\"");
                assertDeclaredError(scoped, route.method(), concretePath);

                ExchangeResult filteredAuthorized = request(securityFilter, route.method(), concretePath, false,
                        authorizedToken);
                assertThat(filteredAuthorized.status() == 503
                        || (filteredAuthorized.status() >= 200 && filteredAuthorized.status() < 500))
                        .as("permission-bearing identity dispatches %s %s without an internal error",
                                route.method(), concretePath)
                        .isTrue();
                assertThat(filteredAuthorized.body())
                        .as("permission-bearing identity dispatches %s %s to its declared handler",
                                route.method(), concretePath)
                        .doesNotContain("\"code\":\"INTERNAL_ERROR\"", "\"message\":\"Route not found\"");
                assertDeclaredError(filteredAuthorized, route.method(), concretePath);
            }
            assertThat(providerEffects).hasValue(0);
        } finally {
            runtime.close();
        }
    }

    private static void assertDeclaredError(ExchangeResult response, String method, String path) {
        if (method.equals("GET") && path.equals("/api/v2/jobs/missing-job")) {
            assertThat(response.status()).isEqualTo(404);
            var body = new tools.jackson.databind.ObjectMapper().readTree(response.body());
            assertThat(body.path("outcome").asString()).isEqualTo("NOT_FOUND_IN_CALLER_SCOPE");
            assertThat(body.path("errorCode").asString()).isEqualTo("JOB_NOT_FOUND");
            assertThat(body.path("effectFinality").asString()).isEqualTo("NOT_PROVEN_FROM_ABSENCE");
        } else if (response.status() < 200 || response.status() >= 300) {
            assertThat(response.body())
                    .as("declared route %s %s must return a typed error envelope", method, path)
                    .contains("\"error\"", "\"code\"");
        }
    }

    private static String concretePath(String template) {
        return template
                .replace("{consentId}", "missing-consent")
                .replace("{uploadId}", "missing-upload")
                .replace("{chunkIndex}", "0")
                .replace("{artifactId}", "missing-artifact")
                .replace("{jobId}", "missing-job")
                .replace("{aggregateRef}", "missing-aggregate")
                .replace("{sessionId}", "missing-stream")
                .replace("{sequence}", "0")
                .replace("{captionVersionId}", "missing-caption")
                .replaceAll("\\{[A-Za-z][A-Za-z0-9]*\\}", "missing-id");
    }

    @Test
    void acceptedStreamFrameReturnsItsCanonicalStatusLocationAndBoundedRetryHint() throws Exception {
        var root = Files.createTempDirectory("media-http-frame-status-headers-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                java.util.List.of(new InertProvider(new AtomicInteger())),
                java.util.List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        StreamRouteFixture fixture = streamRouteFixture(runtime, "media-stream-status-test");
        try {
            HttpHandler handler = fixture.handler();
            String principalId = oidcPrincipalId();
            String openBody = "{\"tenantId\":\"" + TENANT + "\",\"principalId\":\"" + principalId
                    + "\",\"correlationId\":\"frame-status\",\"streamKind\":\"AUDIO\","
                    + "\"maximumBufferedBytes\":64,\"leaseDuration\":\"PT1M\",\"metadata\":{}}";
            ExchangeResult opened = request(handler, "POST", "/api/v1/streams", false,
                    fixture.bearerToken(), openBody, Map.of("Content-Type", "application/json"));
            assertThat(opened.status()).isEqualTo(201);
            var registration = new tools.jackson.databind.ObjectMapper().readTree(opened.body());
            String sessionId = registration.path("session").path("sessionId").asText();
            String connectionToken = registration.path("connectionToken").asText();
            assertThat(sessionId).isNotBlank();
            assertThat(connectionToken).isNotBlank();
            ExchangeResult connected = request(handler, "POST", "/api/v1/streams/" + sessionId + "/connect",
                    false, fixture.bearerToken(), "",
                    Map.of("X-Stream-Token", connectionToken));
            assertThat(connected.status()).isEqualTo(200);

            ExchangeResult undersizedToken = request(handler, "POST",
                    "/api/v1/streams/" + sessionId + "/frames/0", false, fixture.bearerToken(), "frame-bytes",
                    Map.of("X-Stream-Token", "x".repeat(31)));
            assertThat(undersizedToken.status()).isEqualTo(400);
            assertThat(undersizedToken.body()).contains("INVALID_REQUEST");
            ExchangeResult deniedFrame = request(handler, "POST",
                    "/api/v1/streams/" + sessionId + "/frames/0", false, fixture.bearerToken(), "frame-bytes",
                    Map.of("X-Stream-Token", "x".repeat(32)));
            assertThat(deniedFrame.status()).isEqualTo(403);
            assertThat(runtime.stream(TENANT, principalId, sessionId).orElseThrow().lastSequence()).isEqualTo(-1);

            ExchangeResult frame = request(handler, "POST",
                    "/api/v1/streams/" + sessionId + "/frames/0", false, fixture.bearerToken(), "frame-bytes",
                    Map.of("X-Stream-Token", connectionToken));
            assertThat(frame.status()).isEqualTo(202);
            assertThat(frame.body()).contains("\"acceptedSequence\":0");
            assertThat(frame.responseHeaders().getFirst("Location"))
                    .isEqualTo("/api/v1/streams/" + sessionId);
            assertThat(frame.responseHeaders().getFirst("Retry-After")).isEqualTo("1");
            assertThat(fixture.gateway().resolvedRequest.requestedScopes())
                    .containsExactly(MediaSharedWorkspaceMembership.OPEN_STREAM_SCOPE);
        } finally {
            fixture.workspaceRuntime().close();
            runtime.close();
        }
    }

    @Test
    void malformedEndOfStreamHeaderIsRejectedBeforeFrameAcceptance() throws Exception {
        var root = Files.createTempDirectory("media-http-frame-end-header-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                java.util.List.of(new InertProvider(new AtomicInteger())),
                java.util.List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        StreamRouteFixture fixture = streamRouteFixture(runtime, "media-stream-end-header-test");
        try {
            HttpHandler handler = fixture.handler();
            String principalId = oidcPrincipalId();
            String openBody = "{\"tenantId\":\"" + TENANT + "\",\"principalId\":\"" + principalId
                    + "\",\"correlationId\":\"invalid-end-header\",\"streamKind\":\"AUDIO\","
                    + "\"maximumBufferedBytes\":64,\"leaseDuration\":\"PT1M\",\"metadata\":{}}";
            ExchangeResult opened = request(handler, "POST", "/api/v1/streams", false,
                    fixture.bearerToken(), openBody, Map.of("Content-Type", "application/json"));
            assertThat(opened.status()).isEqualTo(201);
            var registration = new tools.jackson.databind.ObjectMapper().readTree(opened.body());
            String sessionId = registration.path("session").path("sessionId").asText();
            String connectionToken = registration.path("connectionToken").asText();

            ExchangeResult rejected = request(handler, "POST",
                    "/api/v1/streams/" + sessionId + "/frames/0", false, fixture.bearerToken(), "frame-bytes",
                    Map.of("X-Stream-Token", connectionToken, "X-End-Of-Stream", "sometimes"));
            ExchangeResult duplicate = request(handler, "POST",
                    "/api/v1/streams/" + sessionId + "/frames/0", false, fixture.bearerToken(), "frame-bytes",
                    Map.of("X-Stream-Token", connectionToken, "X-End-Of-Stream", List.of("true", "false")));

            assertThat(rejected.status()).isEqualTo(400);
            assertThat(rejected.body()).contains("INVALID_REQUEST");
            assertThat(duplicate.status()).isEqualTo(400);
            assertThat(duplicate.body()).contains("INVALID_REQUEST");
            assertThat(runtime.stream(TENANT, principalId, sessionId).orElseThrow().lastSequence()).isEqualTo(-1);
            assertThat(fixture.gateway().resolvedRequest.requestedScopes())
                    .containsExactly(MediaSharedWorkspaceMembership.OPEN_STREAM_SCOPE);
        } finally {
            fixture.workspaceRuntime().close();
            runtime.close();
        }
    }

    private static NativeLifecycleFixture nativeLifecycleFixture(AuthorizationStatus policyStatus) throws Exception {
        var root = Files.createTempDirectory("media-native-lifecycle-authorized-route-");
        List<String> trace = new ArrayList<>();
        var store = new RecordingNativeLifecycleStore(trace);
        var policy = new RecordingNativeLifecyclePolicy(policyStatus, trace);
        var nativeFeed = new MediaNativeLifecycleFeedService(store, policy, CLOCK);
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new InertProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()),
                nativeFeed);
        return new NativeLifecycleFixture(runtime, store, policy, trace);
    }

    private static MediaDevProjectTimelineRuntime nativeLifecycleWorkspaceRuntime() {
        Actor expectedActor = new Actor(TENANT, oidcPrincipalId());
        ManagedProjectTimelineStore store = (ManagedProjectTimelineStore) Proxy.newProxyInstance(
                ManagedProjectTimelineStore.class.getClassLoader(),
                new Class<?>[] {ManagedProjectTimelineStore.class,
                        com.ghatana.media.runtime.internal.MediaWorkspaceSelectionStore.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("selectedWorkspace")) {
                        assertThat(arguments[0]).isEqualTo(expectedActor);
                        return Optional.of("workspace-route-lifecycle-test");
                    }
                    if (method.getName().equals("close")) return null;
                    if (method.getName().equals("toString")) return "NativeLifecycleWorkspaceStore";
                    if (method.getName().equals("hashCode")) return System.identityHashCode(proxy);
                    if (method.getName().equals("equals")) return proxy == arguments[0];
                    throw new AssertionError("unexpected workspace store call: " + method.getName());
                });
        return new MediaDevProjectTimelineRuntime(store);
    }

    private static StreamRouteFixture streamRouteFixture(MediaRuntime runtime, String keyId) {
        RSAKey signingKey = OidcTestSupport.rsa(keyId);
        MediaDevProjectTimelineRuntime workspaceRuntime = nativeLifecycleWorkspaceRuntime();
        LifecycleAllowedGateway gateway = new LifecycleAllowedGateway(CLOCK);
        MediaHttpHandler mediaHandler = new MediaHttpHandler(runtime, null, null, workspaceRuntime)
                .withCanonicalProjectListAuthorities(
                        new MediaSharedWorkspaceMembership(gateway, CLOCK),
                        new MediaSharedProjectListPolicy(null, CLOCK), CLOCK);
        HttpHandler handler = new MediaSecurityFilter(mediaHandler, "production", Map.of(
                OidcConfig.REQUIRED, "true",
                OidcConfig.ISSUER, OidcTestSupport.ISSUER,
                OidcConfig.AUDIENCE, OidcTestSupport.AUDIENCE), CLOCK,
                nativeLifecycleOidcVerifier(signingKey));
        Set<String> permissions = MediaRouteManifest.all().stream()
                .filter(route -> route.path().startsWith("/api/v1/streams"))
                .map(route -> MediaRouteManifest.requiredPermission(route.method(), concretePath(route.path())))
                .filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        return new StreamRouteFixture(handler, workspaceRuntime, gateway, signedOidcJwt(permissions, signingKey));
    }

    private static final class LifecycleAllowedGateway implements IdentityContinuationGateway {
        private final Clock clock;
        private AuthGatewayClient.WorkspaceMembershipResolveRequest resolvedRequest;
        private String resolvedBearer;

        private LifecycleAllowedGateway(Clock clock) { this.clock = clock; }

        @Override public boolean isEnabled() { return true; }

        @Override public Optional<AuthGatewayClient.WorkspaceMembershipResolutionOutcome> resolveMembership(
                AuthGatewayClient.WorkspaceMembershipResolveRequest request, String bearerToken, String tenantId) {
            resolvedRequest = request;
            resolvedBearer = bearerToken;
            Instant now = clock.instant();
            return Optional.of(new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(
                    AuthGatewayClient.MembershipDecision.ALLOWED, "membership-route-r1",
                    request.requestedScopes(), now, now.plusSeconds(120)));
        }

        @Override public Optional<AuthGatewayClient.ContinuationChallenge> createContinuation(
                AuthGatewayClient.ContinuationCreateRequest request) {
            return Optional.empty();
        }

        @Override public Optional<AuthGatewayClient.ContinuationOutcome> completeContinuation(
                String continuationId, String requestId, String nonce, String bearerToken, String tenantId) {
            return Optional.empty();
        }

        @Override public Optional<AuthGatewayClient.ContinuationOutcome> readContinuation(
                String continuationId, String bearerToken, String tenantId) {
            return Optional.empty();
        }
    }

    private static MediaNativeLifecycleFeedRecord streamOpenedFeedRecord() {
        String aggregateRef = NativeLifecycleFixture.AGGREGATE_ALIAS;
        MediaPublicLifecycleEvent event = new MediaPublicLifecycleEvent(
                MediaPublicLifecycleEvent.SCHEMA_VERSION,
                "r1_" + "b".repeat(64),
                MediaLifecycleEventType.STREAM_OPENED,
                "r1_" + "c".repeat(64),
                "r1_" + "d".repeat(64),
                "r1_" + "e".repeat(64),
                "",
                "stream",
                aggregateRef,
                1,
                "INTERNAL",
                Instant.parse("2026-11-05T19:59:00Z"),
                MediaPublicLifecycleEvent.AppendFinality.NON_FINAL_APPEND,
                false);
        return new MediaNativeLifecycleFeedRecord(
                MediaNativeLifecycleFeedRecord.RECORD_VERSION,
                event,
                Map.of("streamSessionId", aggregateRef, "streamKind", "VIDEO", "streamState", "OPEN"));
    }

    private static MediaSharedPolicyRuntime consentGrantPolicy(Path directory, RecordingPolicyAuditSink audit)
            throws Exception {
        Map<String, Object> rule = Map.of(
                "id", "verified-consent-owner-grant",
                "name", "verified consent owner grant",
                "priority", 1,
                "applicableActionClasses", List.of("WRITE_IRREVERSIBLE"),
                "applicableCriticalities", List.of("HIGH"),
                "tenantScopes", List.of(TENANT),
                "decision", "ALLOW",
                "conditions", Map.ofEntries(
                        Map.entry("actorPrincipalId", PRINCIPAL),
                        Map.entry("operation", MediaConsentAdministration.GRANT_OPERATION),
                        Map.entry("policyTargetType", "MEDIA_CONSENT"),
                        Map.entry("policyTargetId", "media.principal/" + PRINCIPAL),
                        Map.entry("permission", "media:consent:create"),
                        Map.entry("requestId", "grant-route-1"),
                        Map.entry("requestFingerprint", MediaConsentAdministration.grantFingerprint(
                                Set.of("transcription"), Set.of(), false, false, null)),
                        Map.entry("purposeSet", "1:13:transcription"),
                        Map.entry("regionSet", "0:"),
                        Map.entry("externalProcessingAllowed", "false"),
                        Map.entry("biometricProcessingAllowed", "false"),
                        Map.entry("expiresAt", "<never>")),
                "enabled", true);
        var revokeRecord = new MediaConsentAdministration.ConsentRecord(
                TENANT, "consent-created", PRINCIPAL, Set.of("transcription"), Set.of(),
                false, false, CLOCK.instant(), null, null, 1);
        Map<String, Object> revokeRule = Map.of(
                "id", "verified-consent-owner-revoke",
                "name", "verified consent owner revoke",
                "priority", 1,
                "applicableActionClasses", List.of("WRITE_IRREVERSIBLE"),
                "applicableCriticalities", List.of("HIGH"),
                "tenantScopes", List.of(TENANT),
                "decision", "ALLOW",
                "conditions", Map.ofEntries(
                        Map.entry("actorPrincipalId", PRINCIPAL),
                        Map.entry("operation", MediaConsentAdministration.REVOKE_OPERATION),
                        Map.entry("policyTargetType", "MEDIA_CONSENT"),
                        Map.entry("policyTargetId", MediaConsentAdministration.consentRef(revokeRecord)),
                        Map.entry("permission", "media:consent:revoke"),
                        Map.entry("requestId", "revoke-route-1"),
                        Map.entry("requestFingerprint", MediaConsentAdministration.revokeFingerprint(
                                revokeRecord.consentId(), revokeRecord.version(), revokeRecord)),
                        Map.entry("consentRef", MediaConsentAdministration.consentRef(revokeRecord)),
                        Map.entry("consentVersion", Long.toString(revokeRecord.version())),
                        Map.entry("purposeSet", "1:13:transcription"),
                        Map.entry("regionSet", "0:"),
                        Map.entry("externalProcessingAllowed", "false"),
                        Map.entry("biometricProcessingAllowed", "false"),
                        Map.entry("grantedAt", revokeRecord.grantedAt().toString()),
                        Map.entry("expiresAt", "<never>")),
                "enabled", true);
        Path snapshot = directory.resolve("consent-policy.json");
        byte[] bytes = new tools.jackson.databind.ObjectMapper().writeValueAsBytes(Map.of(
                "schemaVersion", "media.policy-snapshot.v1",
                "source", "test-owner-policy",
                "version", "media-consent-test-v1",
                "rules", List.of(rule, revokeRule)));
        Files.write(snapshot, bytes);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        return MediaSharedPolicyRuntime.compose(Map.of(
                MediaSharedPolicyRuntime.SNAPSHOT_PATH_ENV, snapshot.toAbsolutePath().toString(),
                MediaSharedPolicyRuntime.SNAPSHOT_SHA256_ENV, digest), List.of(audit)).orElseThrow();
    }

    private static ExchangeResult request(
            HttpHandler handler, String method, String path, boolean authenticated) throws Exception {
        return request(handler, method, path, authenticated, null);
    }

    private static ExchangeResult request(
            HttpHandler handler, String method, String path, boolean authenticated, String bearerToken) throws Exception {
        return request(handler, method, path, authenticated, bearerToken, "", Map.of());
    }

    private static ExchangeResult request(
            HttpHandler handler, String method, String path, boolean authenticated, String bearerToken,
            String body, Map<String, ?> extraHeaders) throws Exception {
        return request(handler, method, path, authenticated, bearerToken, body, extraHeaders,
                AssuranceSource.UNSPECIFIED);
    }

    private static ExchangeResult request(
            HttpHandler handler, String method, String path, boolean authenticated, String bearerToken,
            String body, Map<String, ?> extraHeaders, AssuranceSource assurance) throws Exception {
        HttpExchange exchange = mock(HttpExchange.class);
        Headers requestHeaders = new Headers();
        requestHeaders.set("X-Tenant-Id", TENANT);
        requestHeaders.set("X-Principal-Id", PRINCIPAL);
        if (bearerToken != null) requestHeaders.set("Authorization", "Bearer " + bearerToken);
        extraHeaders.forEach((name, value) -> {
            if (value instanceof Iterable<?> values) {
                values.forEach(item -> requestHeaders.add(name, String.valueOf(item)));
            } else {
                requestHeaders.set(name, String.valueOf(value));
            }
        });
        Headers responseHeaders = new Headers();
        ByteArrayOutputStream responseBody = new ByteArrayOutputStream();
        AtomicReference<Integer> status = new AtomicReference<>();
        Map<String, Object> attributes = new HashMap<>();
        doAnswer(invocation -> {
            attributes.put(invocation.getArgument(0), invocation.getArgument(1));
            return null;
        }).when(exchange).setAttribute(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());
        when(exchange.getAttribute(org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(invocation -> attributes.get(invocation.getArgument(0)));
        when(exchange.getRequestURI()).thenReturn(URI.create("http://localhost" + path));
        when(exchange.getRequestMethod()).thenReturn(method);
        when(exchange.getRequestHeaders()).thenReturn(requestHeaders);
        when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        when(exchange.getResponseHeaders()).thenReturn(responseHeaders);
        when(exchange.getResponseBody()).thenReturn(responseBody);
        if (authenticated) {
            Instant authenticatedAt = assurance.idpVerified() ? Instant.now() : CLOCK.instant();
            attributes.put(MediaSecurityFilter.AUTHENTICATED_PRINCIPAL_ATTRIBUTE,
                    new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                            TENANT, PRINCIPAL, authenticatedAt, assurance));
        }
        doAnswer(invocation -> {
            status.set(invocation.getArgument(0));
            return null;
        }).when(exchange).sendResponseHeaders(org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyLong());
        handler.handle(exchange);
        return new ExchangeResult(status.get(), responseBody.toString(StandardCharsets.UTF_8), responseHeaders);
    }

    private static Map<String, String> jwtEnvironment() {
        return Map.of(
                OidcConfig.REQUIRED, "false",
                "MEDIA_JWT_HMAC_SECRET_REFERENCE", "secret:env:JWT_SECRET",
                "MEDIA_JWT_ISSUER", "https://issuer.example",
                "MEDIA_JWT_AUDIENCE", "ghatana-runtime",
                "JWT_SECRET", JWT_SECRET);
    }

    private static Map<String, String> oidcEnvironment() {
        return Map.of(
                OidcConfig.REQUIRED, "true",
                OidcConfig.ISSUER, OidcTestSupport.ISSUER,
                OidcConfig.AUDIENCE, OidcTestSupport.AUDIENCE,
                "MEDIA_JWT_HMAC_SECRET_REFERENCE", "secret:env:JWT_SECRET",
                "MEDIA_JWT_ISSUER", "https://issuer.example",
                "MEDIA_JWT_AUDIENCE", "ghatana-runtime",
                "JWT_SECRET", JWT_SECRET);
    }

    private static Set<String> nativeLifecyclePermissions() {
        return java.util.stream.Stream.of(
                MediaRouteManifest.requiredPermission("GET", "/api/v1/lifecycle-events"),
                MediaRouteManifest.requiredPermission("GET", "/api/v1/lifecycle-events/checkpoint"),
                MediaRouteManifest.requiredPermission("PUT", "/api/v1/lifecycle-events/checkpoint"),
                MediaRouteManifest.requiredPermission(
                        "GET", "/api/v1/jobs/by-lifecycle-ref/" + NativeLifecycleFixture.AGGREGATE_ALIAS))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private static String signedJwt(Set<String> permissions) throws Exception {
        String header = Base64.getUrlEncoder().withoutPadding().encodeToString(
                "{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String permissionJson = permissions.stream().sorted()
                .map(permission -> "\"" + permission + "\"")
                .collect(java.util.stream.Collectors.joining(","));
        String payloadJson = "{\"sub\":\"" + PRINCIPAL + "\",\"tenant_id\":\"" + TENANT
                + "\",\"iss\":\"https://issuer.example\",\"aud\":\"ghatana-runtime\",\"exp\":"
                + CLOCK.instant().plusSeconds(300).getEpochSecond()
                + ",\"iat\":" + CLOCK.instant().getEpochSecond()
                + ",\"permissions\":[" + permissionJson + "]}";
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(JWT_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));
        return signingInput + "." + signature;
    }

    private static OidcAccessTokenVerifier nativeLifecycleOidcVerifier(RSAKey key) {
        OidcConfig config = OidcConfig.of(
                OidcTestSupport.ISSUER, OidcTestSupport.AUDIENCE, null);
        return new OidcAccessTokenVerifier(config,
                new OidcJwksCache(config, new FakeIdp(OidcTestSupport.jwks(key.toPublicJWK())), CLOCK), CLOCK);
    }

    private static String signedOidcJwt(Set<String> permissions, RSAKey key) {
        JWTClaimsSet claims = OidcTestSupport.claims(CLOCK.instant())
                .subject(PRINCIPAL)
                .claim("tenant_id", TENANT)
                .claim("realm_access", Map.of("roles", permissions.stream().sorted().toList()))
                .build();
        return OidcTestSupport.signRs256(key, claims);
    }

    private static String oidcPrincipalId() {
        return com.ghatana.media.runtime.MediaVerifiedIdentityContracts.oidcPrincipalId(
                OidcTestSupport.ISSUER, PRINCIPAL);
    }

    private static final class RecordingPolicyAuditSink
            implements PolicyAuditSink, MediaPolicyAuditSinkHealth, AutoCloseable {
        private final List<PolicyDecisionRecord> decisions = new java.util.concurrent.CopyOnWriteArrayList<>();
        @Override public java.util.concurrent.CompletionStage<Void> record(PolicyDecisionRecord decision) {
            decisions.add(decision);
            return CompletableFuture.completedFuture(null);
        }
        @Override public boolean auditReady() { return true; }
        @Override public void close() { }
    }

    private record ExchangeResult(Integer status, String body, Headers responseHeaders) { }

    private record StreamRouteFixture(
            HttpHandler handler,
            MediaDevProjectTimelineRuntime workspaceRuntime,
            LifecycleAllowedGateway gateway,
            String bearerToken) { }

    private record NativeLifecycleFixture(
            MediaRuntime runtime,
            RecordingNativeLifecycleStore store,
            RecordingNativeLifecyclePolicy policy,
            List<String> trace) {
        private static final String AGGREGATE_ALIAS = "r1_" + "a".repeat(64);
        private static final String CANONICAL_JOB_ID = "job-canonical-17";
    }

    private record AuthorizationObservation(Operation operation, String tenantId, String principalId, String target) { }

    private static final class RecordingNativeLifecycleStore implements Store {
        private final List<String> trace;
        private final List<String> operations = new ArrayList<>();
        private final List<Scope> scopes = new ArrayList<>();
        private int pulledLimit;
        private String pulledCursor;
        private CheckpointAck acknowledged;
        private String resolvedAlias;
        private String readbackJobId;
        private int readyCalls;
        private int pullCalls;
        private int readCheckpointCalls;
        private int acknowledgeCalls;
        private int readTerminalJobCalls;
        private String readbackJobState = "COMPLETED";
        private boolean readbackTerminal = true;

        private RecordingNativeLifecycleStore(List<String> trace) { this.trace = trace; }

        @Override
        public FeedPage pull(Scope scope, int limit, String cursor) {
            record("pull", scope);
            pullCalls++;
            pulledLimit = limit;
            pulledCursor = cursor;
            return new FeedPage(List.of(new FeedRecord(1, streamOpenedFeedRecord())), 0, "next-cursor", "page-receipt");
        }

        @Override
        public Checkpoint readCheckpoint(Scope scope) {
            record("readCheckpoint", scope);
            readCheckpointCalls++;
            return new Checkpoint("media.lifecycle.v1", 0, 0, "");
        }

        @Override
        public Checkpoint acknowledge(Scope scope, CheckpointAck ack) {
            record("acknowledge", scope);
            acknowledgeCalls++;
            acknowledged = ack;
            return new Checkpoint("media.lifecycle.v1", 1, 1, "cursor-1");
        }

        @Override
        public String resolveTerminalJobPolicyTarget(Scope scope, String aggregateRef) {
            record("resolve", scope);
            resolvedAlias = aggregateRef;
            return NativeLifecycleFixture.CANONICAL_JOB_ID;
        }

        @Override
        public JobReadback readTerminalJob(Scope scope, String aggregateRef, String canonicalJobId) {
            record("readTerminalJob", scope);
            readTerminalJobCalls++;
            readbackJobId = canonicalJobId;
            return new JobReadback(aggregateRef, readbackJobState, 7, readbackTerminal);
        }

        @Override public boolean ready() {
            readyCalls++;
            trace.add("store.ready");
            return true;
        }

        private void record(String operation, Scope scope) {
            operations.add(operation);
            scopes.add(scope);
            trace.add("store." + operation);
        }

        List<String> operations() { return List.copyOf(operations); }
        List<Scope> scopes() { return List.copyOf(scopes); }
        int pulledLimit() { return pulledLimit; }
        CheckpointAck acknowledged() { return acknowledged; }
        String resolvedAlias() { return resolvedAlias; }
        String readbackJobId() { return readbackJobId; }
        int readyCalls() { return readyCalls; }
        int pullCalls() { return pullCalls; }
        int readCheckpointCalls() { return readCheckpointCalls; }
        int acknowledgeCalls() { return acknowledgeCalls; }
        int readTerminalJobCalls() { return readTerminalJobCalls; }
    }

    private static final class RecordingNativeLifecyclePolicy implements Policy {
        private final AuthorizationStatus status;
        private final List<String> trace;
        private final List<AuthorizationObservation> observations = new ArrayList<>();
        private boolean workspaceAuthorizationReadinessEnabled;

        private RecordingNativeLifecyclePolicy(AuthorizationStatus status, List<String> trace) {
            this.status = status;
            this.trace = trace;
        }

        @Override
        public AuthorizationDecision authorize(Operation operation, Scope scope, String targetScope) {
            observations.add(new AuthorizationObservation(
                    operation, scope.tenantId(), scope.principalId(), targetScope));
            trace.add("policy." + operation.name() + ":" + targetScope + ":" + status.name());
            String decisionId = status == AuthorizationStatus.ALLOW
                    ? "decision-" + operation.name().toLowerCase(java.util.Locale.ROOT) : "";
            return new AuthorizationDecision(status, decisionId);
        }

        @Override public boolean ready() { return true; }
        @Override public boolean workspaceAuthorizationReady() {
            return status != AuthorizationStatus.ALLOW || workspaceAuthorizationReadinessEnabled;
        }

        void enableWorkspaceAuthorizationReadiness() { workspaceAuthorizationReadinessEnabled = true; }

        List<AuthorizationObservation> observations() { return List.copyOf(observations); }
    }

    private record InertProvider(AtomicInteger calls) implements MediaProcessingProvider {
        @Override public String providerId() { return "route-matrix-inert"; }
        @Override public String providerVersion() { return "test-v1"; }
        @Override public Set<JobType> capabilities() { return Set.of(JobType.TRANSCODE); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 0; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(Map.of("status", "completed"));
        }
    }

    private record ReadinessCountingProvider(AtomicInteger checks, boolean isReady) implements MediaProcessingProvider {
        @Override public String providerId() { return "liveness-readiness-probe"; }
        @Override public String providerVersion() { return "test-v1"; }
        @Override public Set<JobType> capabilities() { return Set.of(JobType.TRANSCODE); }
        @Override public boolean ready() { checks.incrementAndGet(); return isReady; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 0; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
            return CompletableFuture.completedFuture(Map.of("status", "completed"));
        }
    }
}
