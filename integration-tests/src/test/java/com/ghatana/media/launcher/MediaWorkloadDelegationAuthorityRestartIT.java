package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.WorkloadDelegationGateway;
import com.ghatana.media.integration.MediaSharedAuthGatewayFixture;
import com.ghatana.media.provider.aws.PostgresqlMediaJobStore;
import com.ghatana.media.provider.aws.TestAwsStateInstall;
import com.ghatana.media.runtime.MediaRuntimeContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaTranscodeProfileAuthority;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadBucketResponse;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;

/** Real Shared create/recheck routes around the durable Media attempt-reference restart seam. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaWorkloadDelegationAuthorityRestartIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String WORKER_CLIENT_ID = "media-job-worker";
    private static final String WORKER_PURPOSE = "media-job-worker";
    private static final String WORKER_AUDIENCE = "ghatana-media-workloads";
    private static final String WORKER_ROLE = "media:job:execute";
    private static final String OPERATION_REF = "media.operation.job.submit.v1";
    private static final int OPERATION_VERSION = 1;
    private static final String OPERATION_SCOPE = "media.operation-slice.submit-job.v1";
    private static final String CANONICAL_JOB_SUBMIT_SCOPE = "media.operation.job.submit.v1";
    private static final String REQUEST_FINGERPRINT = "a".repeat(64);
    private static final String PXD_PROFILE_ID = "media.dev.transcode.flac-8khz-mono";
    private static final String PXD_DESTINATION_REF =
            "delivery-destination:media.dev.private-artifact-registration:1";

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));

    @Test
    void rechecksPinnedWorkerAgainstRevokedMembershipAfterDurableAttemptReferenceRestart() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-delegation-" + run;
        String ownerSubject = "owner-" + run;
        String workloadSubject = "worker-" + run;
        String workspace = "workspace-" + run;
        String jobId = "job-" + run;
        String principal = null;
        String authSchema = "auth_delegation_" + run;
        String clientSecret = "test-worker-secret-" + run;
        String membershipRef = UUID.randomUUID().toString();
        Instant membershipExpiry = Instant.now().plusSeconds(3_000);
        RSAKey signingKey = new RSAKeyGenerator(2048).keyID("delegation-" + run).generate();
        HttpServer identityServer = null;
        MediaSharedAuthGatewayFixture authGateway = null;
        Path workDirectory = Files.createTempDirectory("media-workload-delegation-it-");
        try {
            identityServer = oidcServer(signingKey, tenant, workloadSubject, clientSecret);
            String issuer = "http://127.0.0.1:" + identityServer.getAddress().getPort() + "/issuer";
            String jwksUrl = "http://127.0.0.1:" + identityServer.getAddress().getPort() + "/jwks";
            principal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, ownerSubject);
            String ownerBearer = issueUserToken(signingKey, issuer, tenant, ownerSubject);

            createSchema(authSchema);
            String authJdbcUrl = schemaJdbcUrl(authSchema);
            MediaSharedAuthGatewayFixture.migrate(
                    authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
            Instant now = Instant.now();
            MediaSharedAuthGatewayFixture.insertMembershipRevision(
                    authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword(), tenant, principal,
                    workspace, membershipRef, 1, "ACTIVE", now.minusSeconds(1), membershipExpiry, null,
                    Set.of(OPERATION_SCOPE));
            authGateway = MediaSharedAuthGatewayFixture.start(
                    workDirectory.resolve("shared-auth"), authJdbcUrl, POSTGRES.getUsername(),
                    POSTGRES.getPassword(), freePort(), issuer, jwksUrl, "ghatana-media",
                    "workspace-membership", workloadSubject);

            try (AutoCloseable ignoredTrust = authGateway.installClientTrustForCurrentProcess()) {
                AuthGatewayClient gatewayClient = AuthGatewayClient.fromEnvironment(
                        Map.of("AUTH_GATEWAY_URL", authGateway.baseUrl()));

                Map<String, String> mediaEnvironment = mediaStoreEnvironment();
                try (AutoCloseable ignoredState = TestAwsStateInstall.install(
                        mediaEnvironment, s3ReadinessOnlyDecorator())) {
                    String artifactId = "artifact-" + run;
                    ProcessingJob accepted = new ProcessingJob(
                            jobId, "request-" + run, tenant, principal, artifactId, JobType.VISION,
                            "test-workload-provider", JobStatus.ACCEPTED, Instant.now(), null, null,
                            Map.of(), "", 1, "", REQUEST_FINGERPRINT);
                    String delegationRef;
                    try (PostgresqlMediaJobStore initialStore = new PostgresqlMediaJobStore()) {
                        seedArtifact(tenant, principal, artifactId);
                        accepted = initialStore.create(
                                accepted, REQUEST_FINGERPRINT, null, null, null, workspace);
                        WorkloadDelegationGateway.CreateRequest createRequest =
                                new WorkloadDelegationGateway.CreateRequest(
                                        tenant, principal, workspace,
                                        OPERATION_REF, OPERATION_VERSION, OPERATION_SCOPE,
                                        jobId, 1, Instant.now().plusSeconds(2_400));
                        WorkloadDelegationGateway.Outcome created = gatewayClient.create(
                                createRequest, ownerBearer).orElseThrow();
                        assertThat(created.decision()).isEqualTo(WorkloadDelegationGateway.Decision.ALLOWED);
                        assertThat(created.matches(createRequest)).isTrue();
                        delegationRef = created.delegationRef();
                        initialStore.persistWorkloadDelegationReference(tenant, jobId, 1, delegationRef);

                        var lease = initialStore.claim(accepted, "media-runtime-worker", Instant.now().plusSeconds(30));
                        ProcessingJob running = new ProcessingJob(
                                accepted.jobId(), accepted.requestId(), accepted.tenantId(), accepted.principalId(),
                                accepted.artifactId(), accepted.jobType(), accepted.providerId(), JobStatus.RUNNING,
                                accepted.createdAt(), Instant.now(), null, Map.of(), "", accepted.version() + 1,
                                accepted.expectedArtifactVersion(), accepted.requestFingerprint());
                        var started = initialStore.startAttempt(accepted, running, lease, 1, REQUEST_FINGERPRINT);
                        initialStore.recordProviderReceipt(started.attempt(), lease,
                                "provider-operation-" + run, "provider-receipt-" + run);
                        initialStore.release(lease);
                    }

                    WorkloadDelegationGateway.ResolveRequest resolveRequest =
                            new WorkloadDelegationGateway.ResolveRequest(
                                    tenant, principal, workspace, delegationRef, jobId, 1,
                                    OPERATION_REF, OPERATION_VERSION, OPERATION_SCOPE);
                    String workerBearer = fetchWorkerToken(
                            "http://127.0.0.1:" + identityServer.getAddress().getPort() + "/token", clientSecret);
                    try (PostgresqlMediaJobStore restartedStore = new PostgresqlMediaJobStore()) {
                        assertThat(restartedStore.workloadDelegationReference(tenant, jobId, 1))
                                .contains(delegationRef);
                        assertThat(restartedStore.findProcessingAttempt(tenant, jobId, 1)).isPresent();
                        var restartedJob = restartedStore.find(tenant, jobId).orElseThrow();
                        assertThat(restartedJob.status()).isEqualTo(JobStatus.RUNNING);
                        WorkloadDelegationGateway.Outcome allowed = gatewayClient.resolve(
                                resolveRequest, workerBearer).orElseThrow();
                        assertThat(allowed.decision()).isEqualTo(WorkloadDelegationGateway.Decision.ALLOWED);
                        assertThat(allowed.matches(resolveRequest)).isTrue();
                        var attempt = restartedStore.findProcessingAttempt(tenant, jobId, 1).orElseThrow();
                        assertThat(attempt.providerOperationId()).isEqualTo("provider-operation-" + run);
                        assertThat(attempt.providerReceiptId()).isEqualTo("provider-receipt-" + run);
                        assertThat(restartedStore.find(tenant, jobId).orElseThrow().status())
                                .isEqualTo(JobStatus.RUNNING);
                    }

                    Instant revokedAt = Instant.now();
                    MediaSharedAuthGatewayFixture.insertMembershipRevision(
                            authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword(), tenant, principal,
                            workspace, membershipRef, 2, "REVOKED", revokedAt.minusSeconds(1),
                            membershipExpiry, revokedAt, Set.of());

                    authGateway.close();
                    authGateway = null;
                    authGateway = MediaSharedAuthGatewayFixture.start(
                            workDirectory.resolve("shared-auth-restarted"), authJdbcUrl,
                            POSTGRES.getUsername(), POSTGRES.getPassword(), freePort(), issuer, jwksUrl,
                            "ghatana-media", "workspace-membership", workloadSubject);
                    try (AutoCloseable ignoredRestartTrust = authGateway.installClientTrustForCurrentProcess()) {
                        AuthGatewayClient restartedGatewayClient = AuthGatewayClient.fromEnvironment(
                                Map.of("AUTH_GATEWAY_URL", authGateway.baseUrl()));
                        MediaJobWorkloadDelegation delegation = new MediaJobWorkloadDelegation(
                                restartedGatewayClient,
                                new MediaJobWorkloadDelegation.WorkerTokenSource() {
                                    @Override public boolean ready() { return true; }
                                    @Override public String currentToken() { return workerBearer; }
                                }, Clock.systemUTC());
                        var recoveredStore = new PostgresqlMediaJobStore();
                        CountingProvider recoveredProvider = new CountingProvider();
                        var recoveredConfig = new MediaRuntimeConfig(
                                true, "dev", freePort(), 4_096, 1_024, 4_096,
                                Duration.ofSeconds(10), 2, "", "", false, false,
                                workDirectory.resolve("runtime-restarted"), 0, 2, 1, false, true);
                        MediaRuntime recoveredRuntime = new MediaRuntime(
                                recoveredConfig,
                                new LocalMediaRuntimeSupport.FileArtifactStore(
                                        workDirectory.resolve("media-artifacts")),
                                recoveredStore, new LocalMediaRuntimeSupport.StreamStore(), null,
                                MediaSemanticRedactionRuntime.disabled(recoveredConfig.jobTimeout()),
                                MediaLifecyclePublisher.disabled(), List.of(recoveredProvider),
                                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(),
                                null, null, Clock.systemUTC(), null, MediaNativeLifecycleFeedService.unavailable(),
                                null, null, delegation);
                        try (recoveredRuntime) {
                            ProcessingJob recovered = recoveredStore.find(tenant, jobId).orElseThrow();
                            assertThat(authGateway.workloadDelegationResolveCount()).isEqualTo(1);
                            assertThat(authGateway.workloadDelegationDeniedResolveCount()).isEqualTo(1);
                            assertThat(recovered.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
                            assertThat(recovered.failureCode()).isEqualTo("PROCESSING_OUTCOME_UNKNOWN");
                            assertThat(recoveredStore.findProcessingAttempt(tenant, jobId, 1)).isPresent();
                            assertThat(recoveredProvider.dispatches).hasValue(0);
                            assertThat(recoveredProvider.reconciliations).hasValue(0);
                        }
                    }
                }
            }
        } finally {
            if (authGateway != null) authGateway.close();
            if (identityServer != null) identityServer.stop(0);
            dropSchema(authSchema);
            deleteTree(workDirectory);
        }
    }

    @Test
    void mediaRuntimeFailsDurablyWithoutProviderDispatchWhenSharedRevokesBeforeDispatch() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-runtime-delegation-" + run;
        String ownerSubject = "owner-" + run;
        String workloadSubject = "worker-" + run;
        String workspace = "workspace-" + run;
        String requestId = "request-" + run;
        String unavailableRequestId = "request-unavailable-" + run;
        String principal;
        String authSchema = "auth_runtime_delegation_" + run;
        String clientSecret = "test-worker-secret-" + run;
        String membershipRef = UUID.randomUUID().toString();
        Instant membershipExpiry = Instant.now().plusSeconds(3_000);
        RSAKey signingKey = new RSAKeyGenerator(2048).keyID("runtime-delegation-" + run).generate();
        HttpServer identityServer = null;
        MediaSharedAuthGatewayFixture authGateway = null;
        Path workDirectory = Files.createTempDirectory("media-workload-runtime-it-");
        try {
            identityServer = oidcServer(signingKey, tenant, workloadSubject, clientSecret);
            String issuer = "http://127.0.0.1:" + identityServer.getAddress().getPort() + "/issuer";
            String jwksUrl = "http://127.0.0.1:" + identityServer.getAddress().getPort() + "/jwks";
            principal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, ownerSubject);
            String ownerBearer = issueUserToken(signingKey, issuer, tenant, ownerSubject);
            String workerBearer = fetchWorkerToken(
                    "http://127.0.0.1:" + identityServer.getAddress().getPort() + "/token", clientSecret);

            createSchema(authSchema);
            String authJdbcUrl = schemaJdbcUrl(authSchema);
            MediaSharedAuthGatewayFixture.migrate(
                    authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
            Instant now = Instant.now();
            MediaSharedAuthGatewayFixture.insertMembershipRevision(
                    authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword(), tenant, principal,
                    workspace, membershipRef, 1, "ACTIVE", now.minusSeconds(1), membershipExpiry, null,
                    Set.of(OPERATION_SCOPE));
            authGateway = MediaSharedAuthGatewayFixture.start(
                    workDirectory.resolve("shared-auth"), authJdbcUrl, POSTGRES.getUsername(),
                    POSTGRES.getPassword(), freePort(), issuer, jwksUrl, "ghatana-media",
                    "workspace-membership", workloadSubject);

            try (AutoCloseable ignoredTrust = authGateway.installClientTrustForCurrentProcess()) {
                AuthGatewayClient sharedClient = AuthGatewayClient.fromEnvironment(
                        Map.of("AUTH_GATEWAY_URL", authGateway.baseUrl()));
                AtomicReference<WorkloadDelegationGateway.Outcome> created = new AtomicReference<>();
                AtomicReference<WorkloadDelegationGateway.Outcome> resolved = new AtomicReference<>();
                AtomicInteger createCalls = new AtomicInteger();
                AtomicInteger resolveCalls = new AtomicInteger();
                WorkloadDelegationGateway revokeAfterCreate = new WorkloadDelegationGateway() {
                    @Override public boolean isEnabled() { return sharedClient.isEnabled(); }

                    @Override
                    public java.util.Optional<Outcome> create(CreateRequest request, String userBearerToken) {
                        java.util.Optional<Outcome> outcome = sharedClient.create(request, userBearerToken);
                        outcome.ifPresent(created::set);
                        if (outcome.isPresent() && outcome.orElseThrow().decision() == Decision.ALLOWED
                                && createCalls.incrementAndGet() == 2) {
                            Instant revokedAt = Instant.now();
                            try {
                                MediaSharedAuthGatewayFixture.insertMembershipRevision(
                                        authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword(), tenant,
                                        principal, workspace, membershipRef, 2, "REVOKED",
                                        revokedAt.minusSeconds(1), membershipExpiry, revokedAt, Set.of());
                            } catch (Exception failure) {
                                throw new IllegalStateException("test membership revocation failed", failure);
                            }
                        }
                        return outcome;
                    }

                    @Override
                    public java.util.Optional<Outcome> resolve(ResolveRequest request, String workerBearerToken) {
                        if (resolveCalls.incrementAndGet() == 1) return java.util.Optional.empty();
                        java.util.Optional<Outcome> outcome = sharedClient.resolve(request, workerBearerToken);
                        outcome.ifPresent(resolved::set);
                        return outcome;
                    }
                };
                MediaJobWorkloadDelegation.WorkerTokenSource workerTokens =
                        new MediaJobWorkloadDelegation.WorkerTokenSource() {
                            @Override public boolean ready() { return true; }
                            @Override public String currentToken() { return workerBearer; }
                        };
                MediaJobWorkloadDelegation delegation = new MediaJobWorkloadDelegation(
                        revokeAfterCreate, workerTokens, Clock.systemUTC());

                Map<String, String> mediaEnvironment = mediaStoreEnvironment();
                try (AutoCloseable ignoredState = TestAwsStateInstall.install(
                        mediaEnvironment, s3ReadinessOnlyDecorator())) {
                    var jobStore = new PostgresqlMediaJobStore();
                    var artifactStore = new LocalMediaRuntimeSupport.FileArtifactStore(
                            workDirectory.resolve("media-artifacts"));
                    byte[] sourceBytes = "delegation-pre-dispatch-source".getBytes(StandardCharsets.UTF_8);
                    String sourceSha256 = sha256Hex(sourceBytes);
                    var upload = artifactStore.begin(new MediaRuntimeContracts.UploadRequest(
                            tenant, principal, "source.bin", "application/octet-stream", sourceBytes.length,
                            sourceSha256, "INTERNAL", Duration.ofHours(1), Map.of()), "source-" + run);
                    artifactStore.append(tenant, principal, upload.uploadId(), 0, sourceBytes);
                    var artifact = artifactStore.complete(tenant, principal, upload.uploadId());
                    seedRuntimeArtifact(tenant, principal, artifact.artifactId(), artifact.sizeBytes(),
                            artifact.sha256(), artifact.expiresAt());

                    var config = new MediaRuntimeConfig(
                            true, "dev", freePort(), 4_096, 1_024, 4_096,
                            Duration.ofSeconds(10), 2, "", "", false, false,
                            workDirectory.resolve("runtime"), 0, 2, 1, false, true);
                    CountingProvider provider = new CountingProvider();
                    MediaRuntime runtime = new MediaRuntime(
                            config, artifactStore, jobStore, new LocalMediaRuntimeSupport.StreamStore(), null,
                            MediaSemanticRedactionRuntime.disabled(config.jobTimeout()),
                            MediaLifecyclePublisher.disabled(), List.of(provider),
                            List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(),
                            null, null, Clock.systemUTC(), null, MediaNativeLifecycleFeedService.unavailable(),
                            null, null, delegation);
                    try (runtime) {
                        var authenticated = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                                tenant, principal, Instant.now(),
                                MediaVerifiedIdentityContracts.AssuranceSource.OIDC_VERIFIED);
                        var unavailableRequest = new MediaRuntimeContracts.ProcessingJobRequest(
                                unavailableRequestId, tenant, principal, "correlation-unavailable-" + run,
                                artifact.artifactId(), artifact.version().value(), JobType.VISION,
                                provider.providerId(), Map.of(),
                                MediaRuntimeContracts.MediaGovernanceContext.compatibilityDefault());
                        org.assertj.core.api.Assertions.assertThatThrownBy(() -> runtime.submit(
                                        unavailableRequest, authenticated, workspace, ownerBearer))
                                .isInstanceOf(MediaRuntime.WorkloadDelegationUnavailableException.class);
                        ProcessingJob retryable = jobStore.findByRequest(tenant, unavailableRequestId).orElseThrow();
                        assertThat(retryable.status()).isEqualTo(JobStatus.ACCEPTED);
                        assertThat(jobStore.workloadDelegationReference(tenant, retryable.jobId(), 1)).isPresent();
                        assertThat(jobStore.findProcessingAttempt(tenant, retryable.jobId(), 1)).isEmpty();

                        var request = new MediaRuntimeContracts.ProcessingJobRequest(
                                requestId, tenant, principal, "correlation-" + run, artifact.artifactId(),
                                artifact.version().value(), JobType.VISION, provider.providerId(), Map.of(),
                                MediaRuntimeContracts.MediaGovernanceContext.compatibilityDefault());

                        org.assertj.core.api.Assertions.assertThatThrownBy(() -> runtime.submit(
                                        request, authenticated, workspace, ownerBearer))
                                .isInstanceOf(MediaRuntime.WorkloadDelegationDeniedException.class);
                        assertThat(created.get()).isNotNull();
                        assertThat(created.get().decision()).isEqualTo(WorkloadDelegationGateway.Decision.ALLOWED);
                        assertThat(resolved.get()).isNotNull();
                        assertThat(resolved.get().decision()).isEqualTo(WorkloadDelegationGateway.Decision.DENIED);
                        assertThat(provider.dispatches).hasValue(0);

                        ProcessingJob rejected = jobStore.findByRequest(tenant, requestId).orElseThrow();
                        assertThat(rejected.status()).isEqualTo(JobStatus.FAILED);
                        assertThat(rejected.failureCode()).isEqualTo("WORKLOAD_DELEGATION_DENIED");
                        assertThat(rejected.result()).containsEntry("providerOutcome", "NO_EFFECT_PROVEN");
                        assertThat(jobStore.workloadDelegationReference(tenant, rejected.jobId(), 1)).isPresent();
                        assertThat(jobStore.findProcessingAttempt(tenant, rejected.jobId(), 1)).isEmpty();
                    }

                    var restartedStore = new PostgresqlMediaJobStore();
                    var restartedProvider = new CountingProvider();
                    var restartedRuntime = new MediaRuntime(
                            config, new LocalMediaRuntimeSupport.FileArtifactStore(
                                    workDirectory.resolve("media-artifacts")), restartedStore,
                            new LocalMediaRuntimeSupport.StreamStore(), null,
                            MediaSemanticRedactionRuntime.disabled(config.jobTimeout()),
                            MediaLifecyclePublisher.disabled(), List.of(restartedProvider),
                            List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(),
                            null, null, Clock.systemUTC(), null, MediaNativeLifecycleFeedService.unavailable(),
                            null, null, delegation);
                    try (restartedRuntime) {
                        ProcessingJob rejected = restartedStore.findByRequest(tenant, requestId).orElseThrow();
                        String delegationRef = restartedStore.workloadDelegationReference(
                                tenant, rejected.jobId(), 1).orElseThrow();
                        var resolveRequest = new WorkloadDelegationGateway.ResolveRequest(
                                tenant, principal, workspace, delegationRef, rejected.jobId(), 1, OPERATION_REF,
                                OPERATION_VERSION, OPERATION_SCOPE);
                        WorkloadDelegationGateway.Outcome denied = sharedClient.resolve(
                                resolveRequest, workerBearer).orElseThrow();
                        assertThat(denied.decision()).isEqualTo(WorkloadDelegationGateway.Decision.DENIED);
                        assertThat(restartedStore.findProcessingAttempt(tenant, rejected.jobId(), 1)).isEmpty();
                        assertThat(restartedStore.find(tenant, rejected.jobId()).orElseThrow().status())
                                .isEqualTo(JobStatus.FAILED);
                        assertThat(restartedProvider.dispatches).hasValue(0);
                        ProcessingJob retryableAfterRestart = restartedStore.findByRequest(
                                tenant, unavailableRequestId).orElseThrow();
                        assertThat(retryableAfterRestart.status()).isEqualTo(JobStatus.FAILED);
                        assertThat(retryableAfterRestart.failureCode()).isEqualTo("RESTART_NOT_DISPATCHED");
                        assertThat(retryableAfterRestart.result()).containsEntry(
                                "providerOutcome", "NO_EFFECT_PROVEN");
                    }
                }
            }
        } finally {
            if (authGateway != null) authGateway.close();
            if (identityServer != null) identityServer.stop(0);
            dropSchema(authSchema);
            deleteTree(workDirectory);
        }
    }

    @Test
    void replaysAcceptedCanonicalTranscodeAfterDelegationReferenceWriteInterruptedAcrossPostgresRestart()
            throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-transcode-replay-" + run;
        String ownerSubject = "owner-" + run;
        String workloadSubject = "worker-" + run;
        String workspace = "workspace-" + run;
        String requestId = "transcode-replay-" + run;
        String authSchema = "auth_transcode_replay_" + run;
        String mediaSchema = "media_transcode_replay_" + run;
        String clientSecret = "test-worker-secret-" + run;
        String membershipRef = UUID.randomUUID().toString();
        Instant membershipExpiry = Instant.now().plusSeconds(7_200);
        RSAKey signingKey = new RSAKeyGenerator(2048).keyID("transcode-replay-" + run).generate();
        HttpServer identityServer = null;
        MediaSharedAuthGatewayFixture authGateway = null;
        Path workDirectory = Files.createTempDirectory("media-transcode-delegation-replay-it-");
        String principal = null;
        try {
            String ffmpeg = System.getenv().getOrDefault("MEDIA_FFMPEG", "/usr/bin/ffmpeg");
            String ffprobe = System.getenv().getOrDefault("MEDIA_FFPROBE", "/usr/bin/ffprobe");
            Assumptions.assumeTrue(Files.isExecutable(Path.of(ffmpeg)) && Files.isExecutable(Path.of(ffprobe)),
                    "MEDIA_FFMPEG and MEDIA_FFPROBE must name an executable pair");

            identityServer = oidcServer(signingKey, tenant, workloadSubject, clientSecret);
            String issuer = "http://127.0.0.1:" + identityServer.getAddress().getPort() + "/issuer";
            String jwksUrl = "http://127.0.0.1:" + identityServer.getAddress().getPort() + "/jwks";
            String workerTokenUrl = "http://127.0.0.1:" + identityServer.getAddress().getPort() + "/token";
            principal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, ownerSubject);
            String ownerBearer = issueUserToken(signingKey, issuer, tenant, ownerSubject);

            createSchema(authSchema);
            createSchema(mediaSchema);
            String authJdbcUrl = schemaJdbcUrl(authSchema);
            String mediaJdbcUrl = schemaJdbcUrl(mediaSchema);
            MediaSharedAuthGatewayFixture.migrate(
                    authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
            Instant now = Instant.now();
            MediaSharedAuthGatewayFixture.insertMembershipRevision(
                    authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword(), tenant, principal,
                    workspace, membershipRef, 1, "ACTIVE", now.minusSeconds(1), membershipExpiry, null,
                    Set.of(CANONICAL_JOB_SUBMIT_SCOPE));
            authGateway = MediaSharedAuthGatewayFixture.start(
                    workDirectory.resolve("shared-auth"), authJdbcUrl, POSTGRES.getUsername(),
                    POSTGRES.getPassword(), freePort(), issuer, jwksUrl, "ghatana-media",
                    "workspace-membership", workloadSubject);

            byte[] sourceBytes = pcmWave(8_000);
            String sourceDigest = sha256Hex(sourceBytes);
            Path artifactRoot = workDirectory.resolve("media-artifacts");
            Path spool = workDirectory.resolve("ffmpeg-spool");
            Path gate = workDirectory.resolve("ffmpeg-gates");
            var artifactStore = new LocalMediaRuntimeSupport.FileArtifactStore(artifactRoot);
            var upload = artifactStore.begin(new MediaRuntimeContracts.UploadRequest(
                    tenant, principal, "source.wav", "audio/wav", sourceBytes.length, sourceDigest,
                    "INTERNAL", Duration.ofDays(1), Map.of()), "source-upload-" + run);
            artifactStore.append(tenant, principal, upload.uploadId(), 0, sourceBytes);
            var source = artifactStore.complete(tenant, principal, upload.uploadId());

            Map<String, String> mediaEnvironment = mediaStoreEnvironment();
            mediaEnvironment.put("MEDIA_POSTGRES_JDBC_URL", mediaJdbcUrl);
            var profileAuthority = pxd291ProfileAuthority(source, tenant, principal);
            var sourceAuthority = testTranscodeSourceAuthority(source, tenant, principal);
            Clock runtimeClock = Clock.systemUTC();
            var config = new MediaRuntimeConfig(true, "dev", freePort(), 1_048_576, 64 * 1024,
                    1_048_576, Duration.ofSeconds(20), 2, "", "", false, false,
                    workDirectory.resolve("runtime"), 0, 2, 1, false, true);
            var request = MediaCanonicalJobSubmitRequest.parseTranscode(JSON.writeValueAsBytes(
                    canonicalTranscodeIntent(source, requestId)));

            try (AutoCloseable ignoredTrust = authGateway.installClientTrustForCurrentProcess()) {
                AuthGatewayClient gatewayClient = AuthGatewayClient.fromEnvironment(
                        Map.of("AUTH_GATEWAY_URL", authGateway.baseUrl()));
                MediaJobWorkloadDelegation delegation = refreshingWorkloadDelegation(
                        gatewayClient, workerTokenUrl, clientSecret);

                ProcessingJob accepted;
                long acceptedOutboxCount;
                try (AutoCloseable ignoredState = TestAwsStateInstall.install(
                        mediaEnvironment, s3ReadinessOnlyDecorator())) {
                    seedCanonicalRuntimeArtifact(mediaJdbcUrl, source.tenantId(), source.principalId(),
                            source.artifactId(), source.versionId(), source.sizeBytes(), source.sha256(),
                            source.expiresAt());
                    createDelegationReferenceFailureTrigger(mediaJdbcUrl);
                    var jobStore = new PostgresqlMediaJobStore();
                    var provider = ffmpegProvider(ffmpeg, ffprobe, spool, gate);
                    var runtime = transcodeRuntime(config,
                            catalogingRuntimeArtifactStore(artifactStore, mediaJdbcUrl), jobStore, provider,
                            profileAuthority, sourceAuthority, delegation, runtimeClock);
                    try (runtime) {
                        var authenticated = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                                tenant, principal, Instant.now(),
                                MediaVerifiedIdentityContracts.AssuranceSource.OIDC_VERIFIED);
                        Map<String, Object> interrupted = runtime.submitCanonicalTranscodeJob(
                                request, authenticated, workspace, ownerBearer);
                        assertCanonicalTranscodeOutcome(interrupted, "UNKNOWN_OUTCOME", requestId);
                        assertThat(((Map<?, ?>) interrupted.get("error")).get("code")).isEqualTo("UNKNOWN_OUTCOME");

                        accepted = jobStore.findByRequest(tenant, requestId).orElseThrow();
                        assertThat(accepted.status()).isEqualTo(JobStatus.ACCEPTED);
                        assertThat(accepted.jobType()).isEqualTo(JobType.TRANSCODE);
                        assertThat(accepted.canonicalTargetOperationRef())
                                .isEqualTo(MediaTranscodeSubmissionSnapshot.OPERATION_REF);
                        assertThat(accepted.canonicalTargetOperationVersion())
                                .isEqualTo(MediaTranscodeSubmissionSnapshot.OPERATION_VERSION);
                        var snapshot = jobStore.findTranscodeSubmissionSnapshot(tenant, accepted.jobId()).orElseThrow();
                        snapshot.requireJobBinding(accepted);
                        assertThat(snapshot.inputs().source()).isEqualTo(
                                new MediaArtifactVersionReference(source.artifactId(), source.versionId()));
                        assertThat(snapshot.originalSubmitRequestId()).isEqualTo(requestId);
                        assertThat(jobStore.findTranscodeReservationFacts(tenant, accepted.jobId())).isPresent();
                        assertThat(jobStore.lifecycleWorkspaceId(tenant, accepted.jobId())).contains(workspace);
                        assertThat(jobStore.workloadDelegationReference(tenant, accepted.jobId(), 1)).isEmpty();
                        var reservedAttempt = jobStore.findProcessingAttempt(tenant, accepted.jobId(), 1).orElseThrow();
                        assertThat(reservedAttempt.providerOperationId()).isEmpty();
                        assertThat(reservedAttempt.providerReceiptId()).isEmpty();
                        assertThat(attemptRowCount(mediaJdbcUrl, tenant, accepted.jobId())).isEqualTo(1);
                        assertThat(transcodeEffectStartedCount(mediaJdbcUrl, tenant, accepted.jobId())).isZero();
                        acceptedOutboxCount = lifecycleOutboxCount(mediaJdbcUrl, tenant, accepted.jobId());
                        assertThat(acceptedOutboxCount).isEqualTo(1);
                        assertThat(lifecycleOutboxAcceptedCount(mediaJdbcUrl, tenant, accepted.jobId())).isEqualTo(1);
                        assertThat(ffmpegSpoolAttemptCount(spool)).isZero();
                    }
                    // The first runtime and its Postgres connection pool are fully stopped before recovery.
                }

                assertThat(lifecycleOutboxCount(mediaJdbcUrl, tenant, accepted.jobId()))
                        .isEqualTo(acceptedOutboxCount);
                try (AutoCloseable ignoredState = TestAwsStateInstall.install(
                        mediaEnvironment, s3ReadinessOnlyDecorator())) {
                    var restartedStore = new PostgresqlMediaJobStore();
                    var provider = ffmpegProvider(ffmpeg, ffprobe, spool, gate);
                    var restartedRuntime = transcodeRuntime(config,
                            catalogingRuntimeArtifactStore(
                                    new LocalMediaRuntimeSupport.FileArtifactStore(artifactRoot), mediaJdbcUrl),
                            restartedStore,
                            provider, profileAuthority, sourceAuthority, delegation, runtimeClock);
                    try (restartedRuntime) {
                        ProcessingJob afterRecovery = restartedStore.find(tenant, accepted.jobId()).orElseThrow();
                        assertThat(afterRecovery.status()).isEqualTo(JobStatus.ACCEPTED);
                        assertThat(restartedStore.workloadDelegationReference(tenant, accepted.jobId(), 1)).isEmpty();
                        var recoveredReservation = restartedStore.findProcessingAttempt(
                                tenant, accepted.jobId(), 1).orElseThrow();
                        assertThat(recoveredReservation.providerOperationId()).isEmpty();
                        assertThat(recoveredReservation.providerReceiptId()).isEmpty();
                        assertThat(attemptRowCount(mediaJdbcUrl, tenant, accepted.jobId())).isEqualTo(1);
                        assertThat(transcodeEffectStartedCount(mediaJdbcUrl, tenant, accepted.jobId())).isZero();
                        assertThat(lifecycleOutboxCount(mediaJdbcUrl, tenant, accepted.jobId()))
                                .isEqualTo(acceptedOutboxCount);
                        assertThat(lifecycleOutboxAcceptedCount(mediaJdbcUrl, tenant, accepted.jobId())).isEqualTo(1);
                        assertThat(ffmpegSpoolAttemptCount(spool)).isZero();

                        // Startup did not make the missing-ref row dispatchable. Allow the exact authenticated
                        // request to repair the current binding before releasing any provider effect.
                        dropDelegationReferenceFailureTrigger(mediaJdbcUrl);
                        var authenticated = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                                tenant, principal, Instant.now(),
                                MediaVerifiedIdentityContracts.AssuranceSource.OIDC_VERIFIED);
                        Map<String, Object> replay = restartedRuntime.submitCanonicalTranscodeJob(
                                request, authenticated, workspace, ownerBearer);
                        assertCanonicalTranscodeOutcome(replay, "REQUEST_ACKNOWLEDGED", requestId);
                        @SuppressWarnings("unchecked")
                        Map<String, Object> receipt = (Map<String, Object>) replay.get("durableAdmissionReceipt");
                        assertThat(receipt).containsEntry("jobId", accepted.jobId())
                                .containsEntry("attemptNumber", 1);
                        String delegationRef = restartedStore.workloadDelegationReference(
                                tenant, accepted.jobId(), 1).orElseThrow();
                        assertThat(delegationRef).isNotBlank();
                        assertThat(authGateway.workloadDelegationResolveCount()).isGreaterThanOrEqualTo(1);

                        ProcessingJob completed = awaitJobStatus(restartedStore, tenant, accepted.jobId(),
                                Set.of(JobStatus.COMPLETED, JobStatus.FAILED, JobStatus.OUTCOME_UNKNOWN),
                                Duration.ofSeconds(30));
                        assertThat(completed.status()).as("exact replay result: %s", completed.result())
                                .isEqualTo(JobStatus.COMPLETED);
                        assertThat(restartedStore.findProcessingAttempt(tenant, accepted.jobId(), 1)).isPresent();
                        assertThat(restartedStore.findProcessingAttempt(tenant, accepted.jobId(), 2)).isEmpty();
                        assertThat(attemptRowCount(mediaJdbcUrl, tenant, accepted.jobId())).isEqualTo(1);
                        assertThat(transcodeEffectStartedCount(mediaJdbcUrl, tenant, accepted.jobId())).isEqualTo(1);
                        assertThat(lifecycleOutboxAcceptedCount(mediaJdbcUrl, tenant, accepted.jobId())).isEqualTo(1);
                        assertThat(lifecycleOutboxCount(mediaJdbcUrl, tenant, accepted.jobId()))
                                .isGreaterThan(acceptedOutboxCount);
                        assertThat(ffmpegSpoolAttemptCount(spool)).isEqualTo(1);
                        assertThat(ffmpegReceiptCount(spool)).isEqualTo(1);

                        // Revoke membership after durable activation has begun, before the
                        // provider effect marker. The worker must recheck at that boundary.
                        var revokedDuringActivation = new java.util.concurrent.atomic.AtomicBoolean();
                        MediaTranscodeProfileAuthority revokingProfile = new MediaTranscodeProfileAuthority() {
                            @Override public boolean ready() { return profileAuthority.ready(); }
                            @Override public Decision resolve(MediaTranscodeSubmissionSnapshot.Inputs inputs,
                                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal identity) {
                                return profileAuthority.resolve(inputs, identity);
                            }
                            @Override public Decision revalidate(Decision expected,
                                    MediaTranscodeSubmissionSnapshot.Inputs inputs,
                                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal identity) {
                                if (revokedDuringActivation.compareAndSet(false, true)) {
                                    Instant revokedAt = Instant.now();
                                    try {
                                        MediaSharedAuthGatewayFixture.insertMembershipRevision(
                                                authJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword(), tenant,
                                                authenticated.principalId(), workspace, membershipRef, 2, "REVOKED",
                                                revokedAt.minusSeconds(1), membershipExpiry, revokedAt, Set.of());
                                    } catch (Exception failure) {
                                        throw new IllegalStateException("test membership revocation failed", failure);
                                    }
                                }
                                return profileAuthority.revalidate(expected, inputs, identity);
                            }
                        };
                        String revokedRequestId = "transcode-revoked-at-effect-" + run;
                        var revokedRequest = MediaCanonicalJobSubmitRequest.parseTranscode(JSON.writeValueAsBytes(
                                canonicalTranscodeIntent(source, revokedRequestId)));
                        var revokedStore = new PostgresqlMediaJobStore();
                        var revokedRuntime = transcodeRuntime(config,
                                catalogingRuntimeArtifactStore(
                                        new LocalMediaRuntimeSupport.FileArtifactStore(artifactRoot), mediaJdbcUrl),
                                revokedStore, ffmpegProvider(ffmpeg, ffprobe, spool, gate),
                                revokingProfile, sourceAuthority, delegation, runtimeClock);
                        try (revokedRuntime) {
                            Map<String, Object> submitted = revokedRuntime.submitCanonicalTranscodeJob(
                                    revokedRequest, authenticated, workspace, ownerBearer);
                            assertCanonicalTranscodeOutcome(submitted, "REQUEST_ACKNOWLEDGED", revokedRequestId);
                            ProcessingJob revokedJob = revokedStore.findByRequest(tenant, revokedRequestId).orElseThrow();
                            ProcessingJob stopped = awaitJobStatus(revokedStore, tenant, revokedJob.jobId(),
                                    Set.of(JobStatus.COMPLETED, JobStatus.FAILED, JobStatus.OUTCOME_UNKNOWN),
                                    Duration.ofSeconds(30));
                            assertThat(revokedDuringActivation).isTrue();
                            assertThat(stopped.status()).isNotEqualTo(JobStatus.COMPLETED);
                            assertThat(transcodeEffectStartedCount(mediaJdbcUrl, tenant, stopped.jobId())).isZero();
                            assertThat(ffmpegSpoolAttemptCount(spool)).isEqualTo(1);
                        }

                        long completedOutboxCount = lifecycleOutboxCount(mediaJdbcUrl, tenant, accepted.jobId());
                        Map<String, Object> terminalReplay = restartedRuntime.submitCanonicalTranscodeJob(
                                request, authenticated, workspace, ownerBearer);
                        assertCanonicalTranscodeOutcome(terminalReplay, "REQUEST_ACKNOWLEDGED", requestId);
                        assertThat(restartedStore.find(tenant, accepted.jobId()).orElseThrow().status())
                                .isEqualTo(JobStatus.COMPLETED);
                        assertThat(attemptRowCount(mediaJdbcUrl, tenant, accepted.jobId())).isEqualTo(1);
                        assertThat(transcodeEffectStartedCount(mediaJdbcUrl, tenant, accepted.jobId())).isEqualTo(1);
                        assertThat(lifecycleOutboxCount(mediaJdbcUrl, tenant, accepted.jobId()))
                                .isEqualTo(completedOutboxCount);
                        assertThat(lifecycleOutboxAcceptedCount(mediaJdbcUrl, tenant, accepted.jobId())).isEqualTo(1);
                        assertThat(ffmpegSpoolAttemptCount(spool)).isEqualTo(1);
                        assertThat(ffmpegReceiptCount(spool)).isEqualTo(1);
                    }
                }
            }
        } finally {
            if (authGateway != null) authGateway.close();
            if (identityServer != null) identityServer.stop(0);
            dropSchema(authSchema);
            dropSchema(mediaSchema);
            deleteTree(workDirectory);
        }
    }

    private static Map<String, Object> canonicalTranscodeIntent(
            MediaRuntimeContracts.MediaArtifact source, String requestId) {
        String sourceRef = new MediaArtifactVersionReference(source.artifactId(), source.versionId()).canonicalRef();
        return Map.ofEntries(
                Map.entry("operationRef", "media.operation.job.submit.v1"),
                Map.entry("operationVersion", 1),
                Map.entry("capabilityRef", "media.deliver.transcode"),
                Map.entry("targetOperationRef", MediaTranscodeSubmissionSnapshot.OPERATION_REF),
                Map.entry("targetOperationVersion", MediaTranscodeSubmissionSnapshot.OPERATION_VERSION),
                Map.entry("requestId", requestId),
                Map.entry("typedInputs", List.of(
                        Map.of("artifactType", "accepted-media-artifact-or-composition",
                                "payload", Map.of("kind", "accepted-media-artifact",
                                        "artifactId", source.artifactId(), "versionId", source.versionId())),
                        Map.of("artifactType", "requested-delivery-profile-and-destination",
                                "payload", Map.of("profileId", PXD_PROFILE_ID, "profileVersion", "1")))),
                Map.entry("parameters", Map.of(
                        "destinationRef", PXD_DESTINATION_REF,
                        "deliveryProfileRef", "delivery-profile:" + PXD_PROFILE_ID + ":1",
                        "expectedSourceVersionRefs", List.of(sourceRef))),
                Map.entry("profile", Map.of("profileRef", "codec@v1", "profileVersion", "v1",
                        "profileVersionRef", "codec@v1", "configurationDigest", "sha256:" + "a".repeat(64))),
                Map.entry("fallbackPolicy", Map.of("mode", "DENY", "alternatives", List.of())),
                Map.entry("deadline", Map.of("maximumDurationMs", 20_000)),
                Map.entry("resourceBudget", Map.of("maximumInputBytes", 1_048_576,
                        "maximumOutputBytes", 1_048_576, "maximumAttempts", 1, "maximumCostUnits", 1)),
                Map.entry("purpose", "delivery"), Map.entry("purposeRef", "delivery-purpose@v1"));
    }

    private static MediaTranscodeProfileAuthority pxd291ProfileAuthority(
            MediaRuntimeContracts.MediaArtifact source, String tenant, String principal) {
        return new MediaTranscodeProfileAuthority() {
            private static final String CONFIG_DIGEST = "sha256:" + "a".repeat(64);
            private static final String TARGET_SCHEMA_DIGEST = "sha256:" + "c".repeat(64);

            @Override public boolean ready() { return true; }

            @Override
            public Decision resolve(
                    MediaTranscodeSubmissionSnapshot.Inputs inputs,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                if (inputs == null || authenticated == null
                        || !tenant.equals(authenticated.tenantId())
                        || !principal.equals(authenticated.principalId())
                        || !PXD_PROFILE_ID.equals(inputs.profileId()) || !"1".equals(inputs.profileVersion())
                        || !PXD_DESTINATION_REF.equals(inputs.destinationRef())
                        || !new MediaArtifactVersionReference(source.artifactId(), source.versionId())
                                .equals(inputs.source())) {
                    throw new SecurityException("test fixture admits only its exact PXD-291 request");
                }
                return new Decision(inputs.profileId(), inputs.profileVersion(), "codec@v1", "v1", "codec@v1",
                        CONFIG_DIGEST, TARGET_SCHEMA_DIGEST, inputs.destinationRef(),
                        "PRIVATE_MEDIA_IMMUTABLE_ARTIFACT_REGISTRATION", "test-only:pxd-291-profile-v1",
                        Instant.now().plus(Duration.ofHours(1)), 1_048_576, 1_048_576, 1, 1, 20_000);
            }

            @Override
            public Decision revalidate(
                    Decision expected,
                    MediaTranscodeSubmissionSnapshot.Inputs inputs,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                Decision current = resolve(inputs, authenticated);
                if (expected == null || !expected.decisionRef().equals(current.decisionRef())
                        || !expected.configurationDigest().equals(current.configurationDigest())
                        || !expected.targetSchemaDigest().equals(current.targetSchemaDigest())) {
                    throw new SecurityException("test fixture profile decision changed");
                }
                return current;
            }
        };
    }

    private static MediaSourceAuthorizationContracts.Authority testTranscodeSourceAuthority(
            MediaRuntimeContracts.MediaArtifact source, String tenant, String principal) {
        return new MediaSourceAuthorizationContracts.Authority() {
            @Override public String authorityId() { return "test-only:canonical-transcode-source-rights"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }

            @Override
            public MediaSourceAuthorizationContracts.Decision resolve(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                if (request == null || authenticated == null
                        || !tenant.equals(authenticated.tenantId()) || !principal.equals(authenticated.principalId())
                        || !tenant.equals(request.tenantId()) || !principal.equals(request.principalId())
                        || !source.artifactId().equals(request.artifactId())
                        || !source.versionId().equals(request.sourceVersionId())
                        || !source.sha256().equals(request.sourceSha256())
                        || !"TRANSCODE".equals(request.operation())
                        || request.useMode() != MediaSourceAuthorizationContracts.UseMode.PROCESSING
                        || request.processingBoundary() != MediaRuntimeContracts.ProcessingBoundary.LOCAL
                        || !"local".equals(request.processingRegion())
                        || request.providerRetention() != MediaRuntimeContracts.ProviderDataRetention.TRANSIENT) {
                    return new MediaSourceAuthorizationContracts.Decision(
                            MediaSourceAuthorizationContracts.Status.DENIED, null);
                }
                Instant verifiedAt = Instant.now().minusSeconds(1);
                var evidence = new MediaSourceAuthorizationContracts.Evidence(
                        authorityId(), "test-only:source-decision:" + request.artifactId(),
                        request.tenantId(), request.principalId(), request.principalId(), request.artifactId(),
                        request.sourceVersion(), request.sourceSha256(), request.operation(), request.purpose(),
                        request.providerId(), request.providerVersion(), request.processingBoundary(),
                        request.processingRegion(), request.providerRetention(), Set.of(request.operation()),
                        Set.of(request.processingRegion()), Set.of(request.providerRetention()),
                        "test-only:rights-decision", "test-only:policy-decision", "", "test-only-policy-v1",
                        MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                        MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                        "", "test-only:source-clock", 0, verifiedAt, verifiedAt.plus(Duration.ofHours(1)),
                        request.sourceVersionId(), MediaSourceAuthorizationContracts.UseMode.PROCESSING, null, null);
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED, evidence);
            }

            @Override
            public MediaSourceAuthorizationContracts.Decision revalidate(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.Evidence expectedEvidence,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                return expectedEvidence != null && expectedEvidence.matches(request)
                        ? new MediaSourceAuthorizationContracts.Decision(
                                MediaSourceAuthorizationContracts.Status.ALLOWED, expectedEvidence)
                        : new MediaSourceAuthorizationContracts.Decision(
                                MediaSourceAuthorizationContracts.Status.DENIED, null);
            }
        };
    }

    private static MediaJobWorkloadDelegation workloadDelegation(
            AuthGatewayClient gatewayClient, String workerBearer) {
        return new MediaJobWorkloadDelegation(gatewayClient,
                new MediaJobWorkloadDelegation.WorkerTokenSource() {
                    @Override public boolean ready() { return true; }
                    @Override public String currentToken() { return workerBearer; }
                }, Clock.systemUTC());
    }

    private static MediaJobWorkloadDelegation refreshingWorkloadDelegation(
            AuthGatewayClient gatewayClient, String workerTokenUrl, String clientSecret) {
        return new MediaJobWorkloadDelegation(gatewayClient,
                new MediaJobWorkloadDelegation.WorkerTokenSource() {
                    @Override public boolean ready() { return true; }
                    @Override public String currentToken() {
                        try {
                            return fetchWorkerToken(workerTokenUrl, clientSecret);
                        } catch (Exception failure) {
                            throw new IllegalStateException("Unable to refresh test Media worker token", failure);
                        }
                    }
                }, Clock.systemUTC());
    }

    private static MediaDevFfmpegTranscodeProvider ffmpegProvider(
            String ffmpeg, String ffprobe, Path spool, Path gate) throws IOException {
        Files.createDirectories(spool);
        Files.createDirectories(gate);
        return new MediaDevFfmpegTranscodeProvider(Path.of(ffmpeg).toAbsolutePath(),
                Path.of(ffprobe).toAbsolutePath(), spool.toAbsolutePath(), gate.toAbsolutePath());
    }

    private static MediaRuntime transcodeRuntime(
            MediaRuntimeConfig config,
            MediaRuntimeContracts.MediaArtifactStore artifactStore,
            PostgresqlMediaJobStore jobStore,
            MediaDevFfmpegTranscodeProvider provider,
            MediaTranscodeProfileAuthority profileAuthority,
            MediaSourceAuthorizationContracts.Authority sourceAuthority,
            MediaJobWorkloadDelegation delegation,
            Clock clock) {
        return new MediaRuntime(config, artifactStore, jobStore, new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(config.jobTimeout()), MediaLifecyclePublisher.disabled(),
                List.of(provider), List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(),
                sourceAuthority, null, clock, null, MediaNativeLifecycleFeedService.unavailable(),
                null, profileAuthority, delegation);
    }

    /**
     * The restart test combines the real PostgreSQL job store with the local file artifact fixture. Mirror only
     * completed artifact rows from that fixture into the PostgreSQL catalog, preserving their returned immutable
     * identity and letting the job store's normal CLEAN/owner/version checks run unchanged.
     */
    private static MediaRuntimeContracts.MediaArtifactStore catalogingRuntimeArtifactStore(
            MediaRuntimeContracts.MediaArtifactStore delegate, String jdbcUrl) {
        return (MediaRuntimeContracts.MediaArtifactStore) Proxy.newProxyInstance(
                MediaRuntimeContracts.MediaArtifactStore.class.getClassLoader(),
                new Class<?>[] {MediaRuntimeContracts.MediaArtifactStore.class}, (proxy, method, arguments) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return switch (method.getName()) {
                            case "toString" -> "CatalogingMediaArtifactStore[" + delegate.storeId() + "]";
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == arguments[0];
                            default -> throw new UnsupportedOperationException(method.getName());
                        };
                    }
                    final Object result;
                    try {
                        result = method.invoke(delegate, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                    MediaRuntimeContracts.MediaArtifact completed = null;
                    if (result instanceof MediaRuntimeContracts.UploadCompletionResult completion) {
                        completed = completion.artifact();
                    } else if (result instanceof MediaRuntimeContracts.ArtifactCompletionResult completion) {
                        completed = completion.artifact();
                    }
                    if (completed != null && (method.getName().equals("completeWithDisposition")
                            || method.getName().equals("completeWithLifecycleIntent"))) {
                        seedCanonicalRuntimeArtifact(jdbcUrl, completed);
                    }
                    return result;
                });
    }

    private static byte[] pcmWave(int sampleCount) {
        int dataBytes = sampleCount * Short.BYTES;
        ByteBuffer buffer = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + dataBytes);
        buffer.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buffer.put("fmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16);
        buffer.putShort((short) 1).putShort((short) 1).putInt(8_000).putInt(16_000);
        buffer.putShort((short) 2).putShort((short) 16);
        buffer.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(dataBytes);
        for (int i = 0; i < sampleCount; i++) {
            double phase = 2.0 * Math.PI * 440.0 * i / 8_000.0;
            buffer.putShort((short) Math.round(Math.sin(phase) * 2_000));
        }
        return buffer.array();
    }

    private static void assertCanonicalTranscodeOutcome(
            Map<String, Object> outcome, String expectedOutcome, String requestId) {
        assertThat(outcome).containsEntry("outcome", expectedOutcome)
                .containsEntry("operationRef", MediaTranscodeSubmissionSnapshot.OPERATION_REF)
                .containsEntry("operationVersion", MediaTranscodeSubmissionSnapshot.OPERATION_VERSION)
                .containsEntry("requestId", requestId);
    }

    private static void createDelegationReferenceFailureTrigger(String jdbcUrl) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("CREATE FUNCTION fail_media_delegation_ref_insert() RETURNS trigger "
                    + "LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'injected delegation reference write interruption'; "
                    + "END; $$");
            statement.execute("CREATE TRIGGER fail_media_delegation_ref_insert BEFORE INSERT "
                    + "ON media_job_workload_delegation_refs FOR EACH ROW "
                    + "EXECUTE FUNCTION fail_media_delegation_ref_insert()");
        }
    }

    private static void dropDelegationReferenceFailureTrigger(String jdbcUrl) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP TRIGGER IF EXISTS fail_media_delegation_ref_insert "
                    + "ON media_job_workload_delegation_refs");
            statement.execute("DROP FUNCTION IF EXISTS fail_media_delegation_ref_insert()");
        }
    }

    private static long attemptRowCount(String jdbcUrl, String tenant, String jobId) throws Exception {
        return scalarCount(jdbcUrl, "SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=?",
                tenant, jobId);
    }

    private static long transcodeEffectStartedCount(String jdbcUrl, String tenant, String jobId) throws Exception {
        return scalarCount(jdbcUrl, "SELECT COUNT(*) FROM media_processing_attempts "
                + "WHERE tenant_id=? AND job_id=? AND transcode_effect_started IS NOT NULL", tenant, jobId);
    }

    private static long lifecycleOutboxCount(String jdbcUrl, String tenant, String jobId) throws Exception {
        return scalarCount(jdbcUrl, "SELECT COUNT(*) FROM media_processing_lifecycle_outbox "
                + "WHERE tenant_id=? AND aggregate_id=?", tenant, jobId);
    }

    private static long lifecycleOutboxAcceptedCount(String jdbcUrl, String tenant, String jobId) throws Exception {
        return scalarCount(jdbcUrl, "SELECT COUNT(*) FROM media_processing_lifecycle_outbox "
                + "WHERE tenant_id=? AND aggregate_id=? AND event_type='media.job.accepted'", tenant, jobId);
    }

    private static long scalarCount(String jdbcUrl, String sql, String tenant, String jobId) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = connection.prepareStatement(sql)) {
            query.setString(1, tenant);
            query.setString(2, jobId);
            try (var row = query.executeQuery()) {
                if (!row.next()) throw new IllegalStateException("count query returned no row");
                return row.getLong(1);
            }
        }
    }

    private static long ffmpegSpoolAttemptCount(Path spool) throws IOException {
        if (!Files.isDirectory(spool)) return 0;
        try (var children = Files.list(spool)) {
            return children.filter(Files::isDirectory)
                    .filter(directory -> Files.isRegularFile(directory.resolve("begin.json"))).count();
        }
    }

    private static long ffmpegReceiptCount(Path spool) throws IOException {
        if (!Files.isDirectory(spool)) return 0;
        try (var children = Files.list(spool)) {
            return children.filter(Files::isDirectory)
                    .filter(directory -> Files.isRegularFile(directory.resolve("receipt.json"))).count();
        }
    }

    private static ProcessingJob awaitJobStatus(
            PostgresqlMediaJobStore jobStore, String tenant, String jobId,
            Set<JobStatus> terminalStatuses, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        ProcessingJob job;
        do {
            job = jobStore.find(tenant, jobId).orElseThrow();
            if (terminalStatuses.contains(job.status())) return job;
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);
        return jobStore.find(tenant, jobId).orElseThrow();
    }

    private static HttpServer oidcServer(RSAKey key, String tenant, String subject, String secret)
            throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] jwks = new JWKSet(key.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
        server.createContext("/jwks", exchange -> respond(exchange, 200, "application/json", jwks));
        server.createContext("/token", exchange -> {
            String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> parameters = formParameters(form);
            if (!"client_credentials".equals(parameters.get("grant_type"))
                    || !WORKER_CLIENT_ID.equals(parameters.get("client_id"))
                    || !secret.equals(parameters.get("client_secret"))) {
                respond(exchange, 401, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String issuer = "http://127.0.0.1:" + server.getAddress().getPort() + "/issuer";
            try {
                String token = issueWorkerToken(key, issuer, tenant, subject);
                byte[] response = JSON.writeValueAsBytes(Map.of(
                        "access_token", token, "token_type", "Bearer", "expires_in", 120));
                respond(exchange, 200, "application/json", response);
            } catch (Exception failure) {
                respond(exchange, 500, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        return server;
    }

    private static String issueUserToken(RSAKey key, String issuer, String tenant, String subject)
            throws Exception {
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(issuer).audience("ghatana-media")
                .subject(subject).issueTime(java.util.Date.from(now))
                .notBeforeTime(java.util.Date.from(now.minusSeconds(1)))
                .expirationTime(java.util.Date.from(now.plusSeconds(300)))
                .claim("typ", "Bearer").claim("tenant_id", tenant).claim("tenantId", tenant)
                .claim("purpose", "workspace-membership").claim("jti", UUID.randomUUID().toString())
                .claim("permissions", List.of("media:job:create")).build();
        return sign(key, claims);
    }

    private static String issueWorkerToken(RSAKey key, String issuer, String tenant, String subject)
            throws Exception {
        return issueWorkerToken(key, issuer, tenant, subject, Duration.ofSeconds(120));
    }

    private static String issueWorkerToken(
            RSAKey key, String issuer, String tenant, String subject, Duration lifetime) throws Exception {
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(issuer).audience(WORKER_AUDIENCE)
                .subject(subject).issueTime(java.util.Date.from(now))
                .notBeforeTime(java.util.Date.from(now.minusSeconds(1)))
                .expirationTime(java.util.Date.from(now.plus(lifetime)))
                .claim("typ", "Bearer").claim("tenant_id", tenant).claim("tenantId", tenant)
                .claim("purpose", WORKER_PURPOSE).claim("azp", WORKER_CLIENT_ID)
                .claim("jti", UUID.randomUUID().toString())
                .claim("realm_access", Map.of("roles", List.of(WORKER_ROLE))).build();
        return sign(key, claims);
    }

    private static String sign(RSAKey key, JWTClaimsSet claims) throws Exception {
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256)
                .type(JOSEObjectType.JWT).keyID(key.getKeyID()).build(), claims);
        signed.sign(new RSASSASigner(key));
        return signed.serialize();
    }

    private static String fetchWorkerToken(String tokenUrl, String clientSecret) throws Exception {
        String form = "grant_type=client_credentials&client_id=" + WORKER_CLIENT_ID
                + "&client_secret=" + clientSecret;
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(tokenUrl))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(form)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body()).path("access_token").asString();
    }

    private static Map<String, String> formParameters(String form) {
        Map<String, String> result = new HashMap<>();
        for (String pair : form.split("&")) {
            int separator = pair.indexOf('=');
            if (separator <= 0) continue;
            result.put(URLDecoder.decode(pair.substring(0, separator), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(separator + 1), StandardCharsets.UTF_8));
        }
        return result;
    }

    private static void respond(HttpExchange exchange, int status, String contentType, byte[] body)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static Map<String, String> mediaStoreEnvironment() {
        Map<String, String> environment = new HashMap<>();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        environment.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        environment.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        environment.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_DELEGATION_DB_PASSWORD");
        environment.put("MEDIA_DELEGATION_DB_PASSWORD", POSTGRES.getPassword());
        environment.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        environment.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        environment.put("MEDIA_S3_BUCKET", "delegation-readiness-only");
        environment.put("MEDIA_S3_REGION", "us-east-1");
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_DELEGATION_S3_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_DELEGATION_S3_SECRET");
        environment.put("MEDIA_DELEGATION_S3_ACCESS", "test-access-key");
        environment.put("MEDIA_DELEGATION_S3_SECRET", "test-secret-key");
        return environment;
    }

    private static UnaryOperator<S3Client> s3ReadinessOnlyDecorator() {
        return delegate -> (S3Client) Proxy.newProxyInstance(S3Client.class.getClassLoader(),
                new Class<?>[] {S3Client.class}, (proxy, method, arguments) -> switch (method.getName()) {
                    case "headBucket" -> HeadBucketResponse.builder().build();
                    case "close" -> { delegate.close(); yield null; }
                    case "toString" -> "S3Client[readiness-only test double]";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == arguments[0];
                    default -> throw new UnsupportedOperationException(
                            "Unexpected S3 call in workload delegation restart test: " + method.getName());
                });
    }

    private static void seedArtifact(String tenant, String principal, String artifactId) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var insert = connection.prepareStatement("""
                     INSERT INTO media_artifacts
                         (tenant_id,artifact_id,principal_id,file_name,content_type,size_bytes,sha256,
                          object_reference,classification,created_at,expires_at,metadata_json)
                     VALUES (?,?,?,'source.bin','application/octet-stream',1,?,?,?,1,2,'{}')
                     """)) {
            insert.setString(1, tenant);
            insert.setString(2, artifactId);
            insert.setString(3, principal);
            insert.setString(4, "b".repeat(64));
            insert.setString(5, "object:" + artifactId);
            insert.setString(6, "INTERNAL");
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
    }

    private static void seedRuntimeArtifact(
            String tenant, String principal, String artifactId, long sizeBytes,
            String sha256, Instant expiresAt) throws Exception {
        seedRuntimeArtifact(POSTGRES.getJdbcUrl(), tenant, principal, artifactId, sizeBytes, sha256, expiresAt);
    }

    private static void seedRuntimeArtifact(
            String jdbcUrl, String tenant, String principal, String artifactId, long sizeBytes,
            String sha256, Instant expiresAt) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
             var insert = connection.prepareStatement("""
                     INSERT INTO media_artifacts
                         (tenant_id,artifact_id,principal_id,file_name,content_type,size_bytes,sha256,
                          object_reference,classification,created_at,expires_at,metadata_json)
                     VALUES (?,?,?,'source.bin','application/octet-stream',?,?,?,'INTERNAL',?,?, '{}')
                     """)) {
            insert.setString(1, tenant);
            insert.setString(2, artifactId);
            insert.setString(3, principal);
            insert.setLong(4, sizeBytes);
            insert.setString(5, sha256);
            insert.setString(6, "local:" + artifactId);
            insert.setLong(7, Instant.now().toEpochMilli());
            insert.setLong(8, expiresAt.toEpochMilli());
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
    }

    private static void seedCanonicalRuntimeArtifact(
            String jdbcUrl, String tenant, String principal, String artifactId, String versionId,
            long sizeBytes, String sha256, Instant expiresAt) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
             var insert = connection.prepareStatement("""
                     INSERT INTO media_artifacts
                         (tenant_id,artifact_id,principal_id,file_name,content_type,size_bytes,version_id,sha256,
                          object_reference,classification,created_at,expires_at,metadata_json)
                     VALUES (?,?,?,'source.wav','audio/wav',?,?,?,?,'INTERNAL',?,?, '{}')
                     """)) {
            insert.setString(1, tenant);
            insert.setString(2, artifactId);
            insert.setString(3, principal);
            insert.setLong(4, sizeBytes);
            insert.setString(5, versionId);
            insert.setString(6, sha256);
            insert.setString(7, "local:" + artifactId);
            insert.setLong(8, Instant.now().toEpochMilli());
            insert.setLong(9, expiresAt.toEpochMilli());
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
    }

    private static void seedCanonicalRuntimeArtifact(
            String jdbcUrl, MediaRuntimeContracts.MediaArtifact artifact) throws Exception {
        String metadata = JSON.writeValueAsString(artifact.metadata());
        try (Connection connection = DriverManager.getConnection(
                     jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
             var insert = connection.prepareStatement("""
                     INSERT INTO media_artifacts
                         (tenant_id,artifact_id,principal_id,version_id,file_name,content_type,size_bytes,sha256,
                          object_reference,classification,created_at,expires_at,metadata_json,scan_status,
                          scan_policy_version,scanner_id,scanned_at)
                     VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,'CLEAN','test-fixture/local-output-v1',
                             'test-fixture/verified-provider-output',?)
                     ON CONFLICT (tenant_id,artifact_id) DO NOTHING
                     """)) {
            insert.setString(1, artifact.tenantId());
            insert.setString(2, artifact.artifactId());
            insert.setString(3, artifact.principalId());
            insert.setString(4, artifact.versionId());
            insert.setString(5, artifact.fileName());
            insert.setString(6, artifact.contentType());
            insert.setLong(7, artifact.sizeBytes());
            insert.setString(8, artifact.sha256());
            insert.setString(9, artifact.objectReference());
            insert.setString(10, artifact.classification());
            insert.setLong(11, artifact.createdAt().toEpochMilli());
            insert.setLong(12, artifact.expiresAt().toEpochMilli());
            insert.setString(13, metadata);
            insert.setLong(14, artifact.createdAt().toEpochMilli());
            insert.executeUpdate();
        }
        try (Connection connection = DriverManager.getConnection(
                     jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = connection.prepareStatement("""
                     SELECT principal_id,version_id,file_name,content_type,size_bytes,sha256,object_reference,
                            classification,created_at,expires_at,metadata_json,scan_status
                     FROM media_artifacts WHERE tenant_id=? AND artifact_id=?
                     """)) {
            query.setString(1, artifact.tenantId());
            query.setString(2, artifact.artifactId());
            try (var row = query.executeQuery()) {
                if (!row.next()
                        || !artifact.principalId().equals(row.getString("principal_id"))
                        || !artifact.versionId().equals(row.getString("version_id"))
                        || !artifact.fileName().equals(row.getString("file_name"))
                        || !artifact.contentType().equals(row.getString("content_type"))
                        || artifact.sizeBytes() != row.getLong("size_bytes")
                        || !artifact.sha256().equals(row.getString("sha256"))
                        || !artifact.objectReference().equals(row.getString("object_reference"))
                        || !artifact.classification().equals(row.getString("classification"))
                        || artifact.createdAt().toEpochMilli() != row.getLong("created_at")
                        || artifact.expiresAt().toEpochMilli() != row.getLong("expires_at")
                        || !metadata.equals(row.getString("metadata_json"))
                        || !"CLEAN".equals(row.getString("scan_status"))) {
                    throw new IllegalStateException(
                            "PostgreSQL catalog did not retain the exact completed local output artifact");
                }
            }
        }
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void createSchema(String schema) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA \"" + schema + "\"");
        }
    }

    private static String schemaJdbcUrl(String schema) {
        return POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + schema;
    }

    private static void dropSchema(String schema) {
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        } catch (Exception ignored) { }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) { return socket.getLocalPort(); }
    }

    private static void deleteTree(Path root) {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) { }
    }

    private static final class CountingProvider implements MediaRuntimeContracts.MediaProcessingProvider {
        private final AtomicInteger dispatches = new AtomicInteger();
        private final AtomicInteger reconciliations = new AtomicInteger();

        @Override public String providerId() { return "test-workload-provider"; }
        @Override public Set<JobType> capabilities() { return Set.of(JobType.VISION); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public MediaRuntimeContracts.ProcessingBoundary processingBoundary() {
            return MediaRuntimeContracts.ProcessingBoundary.LOCAL;
        }
        @Override public CompletableFuture<Map<String, Object>> process(
                MediaRuntimeContracts.ProcessingContext context) {
            dispatches.incrementAndGet();
            return CompletableFuture.completedFuture(Map.of("diagnostic", true));
        }
        @Override public boolean reconcilesExpiredAttempts() { return true; }
        @Override public CompletableFuture<MediaRuntimeContracts.ProviderAttemptObservation> reconcileAttempt(
                MediaRuntimeContracts.ProviderAttemptQuery query) {
            reconciliations.incrementAndGet();
            return CompletableFuture.completedFuture(new MediaRuntimeContracts.ProviderAttemptObservation(
                    query, MediaRuntimeContracts.AttemptFinality.UNKNOWN, query.providerReceiptId(),
                    Map.of(), "", Instant.now()));
        }
    }
}
