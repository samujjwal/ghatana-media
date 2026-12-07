package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.IdentityContinuationGateway;
import com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleEventConsumer;
import com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleProjectionStoreFactory;
import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;
import com.ghatana.media.launcher.oidc.OidcConfig;
import com.ghatana.media.launcher.oidc.OidcJwksCache;
import com.ghatana.media.launcher.oidc.OidcTestSupport;
import com.ghatana.media.runtime.HmacMediaLifecycleIdentifierRedactor;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleIdentifierRedactor;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationDecision;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationStatus;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Checkpoint;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.CheckpointAck;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedPage;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedRecord;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.JobReadback;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Store;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedRecord;
import com.ghatana.media.runtime.MediaPublicLifecycleEvent;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts;
import com.nimbusds.jose.jwk.RSAKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaNativeLifecycleSubscriberWorkerTest {
    @TempDir
    Path tempDir;

    @Test
    void remainsDisabledWithoutExplicitOptIn() {
        assertThat(MediaNativeLifecycleSubscriberWorker.compose(Map.of(), null, null, null)).isEmpty();
        assertThat(MediaNativeLifecycleSubscriberWorker.compose(
                Map.of(MediaNativeLifecycleSubscriberWorker.ENABLED_ENV, "false"), null, null, null)).isEmpty();
    }

    @Test
    void rejectsNonBooleanOptIn() {
        assertThatThrownBy(() -> MediaNativeLifecycleSubscriberWorker.compose(
                Map.of(MediaNativeLifecycleSubscriberWorker.ENABLED_ENV, "yes"), null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(MediaNativeLifecycleSubscriberWorker.ENABLED_ENV);
    }

    @Test
    void enabledWorkerRequiresConfiguredOidcVerifierBeforeItCanStart() throws Exception {
        Path tokenFile = tempDir.resolve("projected-token");
        Files.writeString(tokenFile, "opaque-test-token");
        Map<String, String> environment = Map.of(
                MediaNativeLifecycleSubscriberWorker.ENABLED_ENV, "true",
                MediaNativeLifecycleSubscriberWorker.WORKSPACE_ENV, "workspace-a",
                MediaNativeLifecycleSubscriberAccessTokenSource.TOKEN_FILE_ENV, tokenFile.toString());

        assertThatThrownBy(() -> MediaNativeLifecycleSubscriberWorker.compose(environment, null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requires configured Media OIDC verification");
    }

    @Test
    void pollOnceResolvesRotatedTokenReadsCheckpointProjectsThenAcknowledgesWithExactScopes() throws Exception {
        try (Fixture fixture = new Fixture(tempDir.resolve("worker-token"), false)) {
            fixture.gateway.rotateTokenFileAfterFirstLookup(fixture.tokenFile, fixture.rotatedBearerToken);

            MediaNativeLifecycleSubscriberService.CycleResult cycle = fixture.worker.pollOnce();

            assertThat(cycle.observations()).hasSize(1);
            assertThat(cycle.acknowledgedCheckpoint())
                    .contains(new Checkpoint(MediaNativeLifecycleSubscriberService.SUBSCRIPTION_ID, 1, 1, "cursor-1"));
            assertThat(fixture.gateway.requests).hasSize(4);
            assertThat(fixture.gateway.requests).allSatisfy(request ->
                    assertThat(request.workspaceId()).isEqualTo(Fixture.WORKSPACE));
            assertThat(fixture.gateway.requests).extracting(request -> request.requestedScopes())
                    .containsExactly(
                            List.of(Operation.CHECKPOINT_READ.membershipScope()),
                            List.of(Operation.FEED_READ.membershipScope()),
                            List.of(Operation.PROJECTION_APPLY.membershipScope()),
                            List.of(Operation.CHECKPOINT_ACK.membershipScope()));
            assertThat(fixture.gateway.bearerTokens).containsExactly(
                    fixture.bearerToken, fixture.rotatedBearerToken,
                    fixture.rotatedBearerToken, fixture.rotatedBearerToken);
            assertThat(fixture.gateway.tenantIds).containsOnly(Fixture.TENANT);
            assertThat(fixture.store.operations).containsExactly("checkpoint-read", "feed-read", "acknowledge");
            assertThat(fixture.feedPolicy.authorizedOperations).containsExactly(
                    Operation.CHECKPOINT_READ, Operation.FEED_READ, Operation.CHECKPOINT_ACK);
            assertThat(fixture.projection.appliedEvents).hasSize(1)
                    .allSatisfy(eventRef -> assertThat(eventRef).startsWith("r1_").doesNotContain("event-accepted-1"));
            assertThat(fixture.feedPolicy.projectionAuthorizationScopes)
                    .containsOnly(Operation.PROJECTION_APPLY.membershipScope());
        }
    }

    @Test
    void deniedMembershipStopsBeforeCheckpointReadProjectionOrAcknowledgement() throws Exception {
        try (Fixture fixture = new Fixture(tempDir.resolve("denied-worker-token"), true)) {
            assertThatThrownBy(fixture.worker::pollOnce)
                    .isInstanceOfSatisfying(MediaNativeLifecycleFeedContracts.FeedException.class,
                            failure -> assertThat(failure.failure())
                                    .isEqualTo(MediaNativeLifecycleFeedContracts.Failure.FORBIDDEN));

            assertThat(fixture.gateway.requests).hasSize(1);
            assertThat(fixture.store.operations).isEmpty();
            assertThat(fixture.feedPolicy.authorizedOperations).isEmpty();
            assertThat(fixture.projection.appliedEvents).isEmpty();
            assertThat(fixture.feedPolicy.projectionAuthorizationScopes).isEmpty();
        }
    }

    @Test
    void membershipRevokedAfterProjectionStopsAckAndReplayCanConverge() throws Exception {
        try (Fixture fixture = new Fixture(tempDir.resolve("revoked-worker-token"), false)) {
            fixture.gateway.denyOperation = Operation.CHECKPOINT_ACK;

            assertThatThrownBy(fixture.worker::pollOnce)
                    .isInstanceOfSatisfying(MediaNativeLifecycleFeedContracts.FeedException.class,
                            failure -> assertThat(failure.failure())
                                    .isEqualTo(MediaNativeLifecycleFeedContracts.Failure.FORBIDDEN));

            assertThat(fixture.gateway.requests).hasSize(4);
            assertThat(fixture.gateway.requests).extracting(request -> request.requestedScopes().getFirst())
                    .containsExactly(Operation.CHECKPOINT_READ.membershipScope(),
                            Operation.FEED_READ.membershipScope(), Operation.PROJECTION_APPLY.membershipScope(),
                            Operation.CHECKPOINT_ACK.membershipScope());
            assertThat(fixture.store.operations).containsExactly("checkpoint-read", "feed-read");
            assertThat(fixture.store.checkpoint.nativePosition()).isZero();
            assertThat(fixture.projection.appliedEvents).hasSize(1);

            fixture.gateway.denyOperation = null;
            MediaNativeLifecycleSubscriberService.CycleResult replay = fixture.worker.pollOnce();

            assertThat(replay.observations()).hasSize(1);
            assertThat(replay.observations().getFirst().disposition())
                    .isEqualTo(MediaLifecycleEventConsumer.ProjectionDisposition.DUPLICATE);
            assertThat(replay.acknowledgedCheckpoint())
                    .contains(new Checkpoint(MediaNativeLifecycleSubscriberService.SUBSCRIPTION_ID, 1, 1, "cursor-1"));
            assertThat(fixture.store.operations).containsExactly("checkpoint-read", "feed-read",
                    "checkpoint-read", "feed-read", "acknowledge");
            assertThat(fixture.projection.appliedEvents).hasSize(1);
            assertThat(fixture.store.checkpoint.nativePosition()).isEqualTo(1);
        }
    }

    @Test
    void changedMembershipRevisionReachesAckCasAndLeavesProjectionReplayable() throws Exception {
        try (Fixture fixture = new Fixture(tempDir.resolve("changed-revision-worker-token"), false)) {
            fixture.gateway.acknowledgementRevision = "membership-rev-8";

            assertThatThrownBy(fixture.worker::pollOnce)
                    .isInstanceOfSatisfying(MediaNativeLifecycleFeedContracts.FeedException.class,
                            failure -> assertThat(failure.failure())
                                    .isEqualTo(MediaNativeLifecycleFeedContracts.Failure.CONFLICT));

            assertThat(fixture.gateway.requests).hasSize(4);
            assertThat(fixture.store.operations).containsExactly(
                    "checkpoint-read", "feed-read", "acknowledge");
            assertThat(fixture.store.checkpoint.nativePosition()).isZero();
            assertThat(fixture.projection.appliedEvents).hasSize(1);

            fixture.gateway.acknowledgementRevision = null;
            MediaNativeLifecycleSubscriberService.CycleResult replay = fixture.worker.pollOnce();
            assertThat(replay.observations().getFirst().disposition())
                    .isEqualTo(MediaLifecycleEventConsumer.ProjectionDisposition.DUPLICATE);
            assertThat(fixture.store.checkpoint.nativePosition()).isEqualTo(1);
            assertThat(fixture.projection.appliedEvents).hasSize(1);
        }
    }

    @Test
    void changedMembershipRevisionBeforeProjectionStopsEffectAndAck() throws Exception {
        try (Fixture fixture = new Fixture(tempDir.resolve("changed-projection-revision-worker-token"), false)) {
            fixture.gateway.projectionRevision = "membership-rev-8";

            assertThatThrownBy(fixture.worker::pollOnce)
                    .isInstanceOfSatisfying(MediaNativeLifecycleFeedContracts.FeedException.class,
                            failure -> assertThat(failure.failure())
                                    .isEqualTo(MediaNativeLifecycleFeedContracts.Failure.RESET_REQUIRED));

            assertThat(fixture.gateway.requests).hasSize(3);
            assertThat(fixture.gateway.requests).extracting(request -> request.requestedScopes().getFirst())
                    .containsExactly(Operation.CHECKPOINT_READ.membershipScope(),
                            Operation.FEED_READ.membershipScope(), Operation.PROJECTION_APPLY.membershipScope());
            assertThat(fixture.store.operations).containsExactly("checkpoint-read", "feed-read");
            assertThat(fixture.projection.appliedEvents).isEmpty();
            assertThat(fixture.store.checkpoint.nativePosition()).isZero();
        }
    }

    private static final class Fixture implements AutoCloseable {
        private static final String TENANT = "tenant-a";
        private static final String SUBJECT = "media-lifecycle-worker";
        private static final String WORKSPACE = "workspace-a";
        private static final String REVISION = "membership-rev-7";
        private static final Instant NOW = Instant.now();
        private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
        private static final MediaLifecycleIdentifierRedactor REDACTOR =
                new HmacMediaLifecycleIdentifierRedactor(new byte[32]);

        private final Path tokenFile;
        private final String bearerToken;
        private final String rotatedBearerToken;
        private final RecordingGateway gateway;
        private final RecordingFeedStore store;
        private final RecordingPolicy feedPolicy;
        private final RecordingProjection projection;
        private final MediaNativeLifecycleFeedService feed;
        private final MediaNativeLifecycleSubscriberService subscriber;
        private final MediaNativeLifecycleSubscriberWorker worker;

        private Fixture(Path tokenFile, boolean denied) throws Exception {
            this.tokenFile = tokenFile;
            RSAKey signingKey = OidcTestSupport.rsa("workload-worker-key");
            OidcConfig config = new OidcConfig(
                    OidcTestSupport.ISSUER,
                    OidcTestSupport.AUDIENCE,
                    null,
                    "tenantId",
                    List.of("realm_access.roles"),
                    Duration.ofSeconds(30),
                    Duration.ofMinutes(5),
                    Duration.ofSeconds(30),
                    Duration.ofMinutes(2),
                    Duration.ofSeconds(5));
            bearerToken = OidcTestSupport.signRs256(signingKey, OidcTestSupport.claims(NOW)
                    .subject(SUBJECT).claim("tenantId", TENANT).claim("typ", "Bearer").build());
            rotatedBearerToken = OidcTestSupport.signRs256(signingKey, OidcTestSupport.claims(NOW.minusSeconds(1))
                    .subject(SUBJECT).claim("tenantId", TENANT).claim("typ", "Bearer").build());
            Files.writeString(tokenFile, bearerToken);
            OidcAccessTokenVerifier verifier = new OidcAccessTokenVerifier(
                    config,
                    new OidcJwksCache(config,
                            new OidcTestSupport.FakeIdp(OidcTestSupport.jwks(signingKey.toPublicJWK())), CLOCK),
                    CLOCK);

            gateway = new RecordingGateway(denied);
            MediaNativeLifecycleWorkloadScopes workloadScopes =
                    new MediaNativeLifecycleWorkloadScopes(gateway, verifier, CLOCK);
            store = new RecordingFeedStore();
            feedPolicy = new RecordingPolicy();
            feed = new MediaNativeLifecycleFeedService(store, feedPolicy, CLOCK);
            feed.configureWorkloadAuthorization(true);
            projection = new RecordingProjection();
            MediaLifecycleEventConsumer consumer = new MediaLifecycleEventConsumer(
                    REDACTOR, feedPolicy, projection, (principal, tenant, jobRef) -> Optional.empty());
            subscriber = new MediaNativeLifecycleSubscriberService(feed, consumer, projection, CLOCK);
            MediaNativeLifecycleSubscriberAccessTokenSource tokenSource =
                    MediaNativeLifecycleSubscriberAccessTokenSource.fromEnvironment(Map.of(
                            MediaNativeLifecycleSubscriberAccessTokenSource.TOKEN_FILE_ENV, tokenFile.toString()))
                            .orElseThrow();
            worker = new MediaNativeLifecycleSubscriberWorker(
                    feed, subscriber, tokenSource, workloadScopes, WORKSPACE, 10, Duration.ofSeconds(5));
        }

        @Override public void close() {
            worker.close();
            subscriber.close();
            feed.close();
        }
    }

    private static final class RecordingGateway implements IdentityContinuationGateway {
        private final boolean denied;
        private final List<AuthGatewayClient.WorkspaceMembershipResolveRequest> requests = new ArrayList<>();
        private final List<String> bearerTokens = new ArrayList<>();
        private final List<String> tenantIds = new ArrayList<>();
        private Operation denyOperation;
        private String acknowledgementRevision;
        private String projectionRevision;
        private Path tokenFileToRotate;
        private String replacementToken;

        private RecordingGateway(boolean denied) { this.denied = denied; }

        private void rotateTokenFileAfterFirstLookup(Path tokenFile, String token) {
            tokenFileToRotate = tokenFile;
            replacementToken = token;
        }

        @Override public boolean isEnabled() { return true; }

        @Override public Optional<AuthGatewayClient.WorkspaceMembershipResolutionOutcome> resolveMembership(
                AuthGatewayClient.WorkspaceMembershipResolveRequest request, String bearerToken, String tenantId) {
            requests.add(request);
            bearerTokens.add(bearerToken);
            tenantIds.add(tenantId);
            if (requests.size() == 1 && tokenFileToRotate != null) {
                try { Files.writeString(tokenFileToRotate, replacementToken); }
                catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
            }
            Operation requestedOperation = java.util.Arrays.stream(Operation.values())
                    .filter(operation -> request.requestedScopes().contains(operation.membershipScope()))
                    .findFirst().orElseThrow();
            if (denied || requestedOperation == denyOperation) {
                return Optional.of(new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(
                        AuthGatewayClient.MembershipDecision.DENIED, null, List.of(), null, null));
            }
            return Optional.of(new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(
                    AuthGatewayClient.MembershipDecision.ALLOWED,
                    requestedOperation == Operation.CHECKPOINT_ACK && acknowledgementRevision != null
                            ? acknowledgementRevision
                            : requestedOperation == Operation.PROJECTION_APPLY && projectionRevision != null
                                    ? projectionRevision : Fixture.REVISION,
                    request.requestedScopes(),
                    Fixture.NOW,
                    Fixture.NOW.plusSeconds(120)));
        }

        @Override public Optional<AuthGatewayClient.ContinuationChallenge> createContinuation(
                AuthGatewayClient.ContinuationCreateRequest request) { return Optional.empty(); }
        @Override public Optional<AuthGatewayClient.ContinuationOutcome> completeContinuation(
                String continuationId, String requestId, String nonce, String bearerToken, String tenantId) {
            return Optional.empty();
        }
        @Override public Optional<AuthGatewayClient.ContinuationOutcome> readContinuation(
                String continuationId, String bearerToken, String tenantId) { return Optional.empty(); }
    }

    private static final class RecordingPolicy implements MediaNativeLifecycleFeedContracts.Policy,
            MediaLifecycleEventConsumer.Authorization {
        private final List<Operation> authorizedOperations = new ArrayList<>();
        private final List<String> projectionAuthorizationScopes = new ArrayList<>();

        @Override public AuthorizationDecision authorize(Operation operation, Scope scope, String target) {
            authorizedOperations.add(operation);
            return new AuthorizationDecision(AuthorizationStatus.ALLOW, "policy-" + operation.name());
        }
        @Override public boolean ready() { return true; }
        @Override public boolean workspaceAuthorizationReady() { return true; }
        @Override public boolean mayObserve(String principal, String tenant, String eventPrincipal) { return false; }
        @Override public boolean mayApplyProjection(
                Scope scope, String subscriptionId, MediaPublicLifecycleEvent event) {
            projectionAuthorizationScopes.add(scope.operationScope());
            return subscriptionId.equals(MediaNativeLifecycleSubscriberService.SUBSCRIPTION_ID)
                    && scope.operationScope().equals(Operation.PROJECTION_APPLY.membershipScope());
        }
        @Override public boolean mayReadTerminalJob(String principal, String tenant, String jobRef) { return false; }
    }

    private static final class RecordingFeedStore implements Store {
        private final List<String> operations = new ArrayList<>();
        private final FeedRecord record = record();
        private Checkpoint checkpoint = new Checkpoint(
                MediaNativeLifecycleSubscriberService.SUBSCRIPTION_ID, 0, 0, "");
        private String pageMembershipRevision;

        @Override public FeedPage pull(Scope scope, int limit, String cursor) {
            operations.add("feed-read");
            pageMembershipRevision = scope.membershipRevision();
            if (checkpoint.nativePosition() > 0) return new FeedPage(List.of(), checkpoint.version(), "", "");
            return new FeedPage(List.of(record), checkpoint.version(), "cursor-1", "receipt-1");
        }
        @Override public Checkpoint readCheckpoint(Scope scope) {
            operations.add("checkpoint-read");
            return checkpoint;
        }
        @Override public Checkpoint acknowledge(Scope scope, CheckpointAck ack) {
            operations.add("acknowledge");
            if (!scope.membershipRevision().equals(pageMembershipRevision)) {
                throw new MediaNativeLifecycleFeedContracts.FeedException(
                        MediaNativeLifecycleFeedContracts.Failure.CONFLICT,
                        "membership revision changed after feed receipt issuance");
            }
            checkpoint = new Checkpoint(MediaNativeLifecycleSubscriberService.SUBSCRIPTION_ID,
                    ack.expectedVersion() + 1, 1, "cursor-1");
            return checkpoint;
        }
        @Override public String resolveTerminalJobPolicyTarget(Scope scope, String ref) { return "job-1"; }
        @Override public JobReadback readTerminalJob(Scope scope, String ref, String jobId) {
            throw new UnsupportedOperationException("terminal readback is outside this worker scope");
        }
        @Override public boolean ready() { return true; }
    }

    private static final class RecordingProjection implements MediaLifecycleProjectionStoreFactory.Store {
        private final List<String> appliedEvents = new ArrayList<>();
        @Override public MediaLifecycleIdentifierRedactor identifierRedactor() { return Fixture.REDACTOR; }
        @Override public boolean ready() { return true; }
        @Override public void close() { }
        @Override public MediaLifecycleEventConsumer.ProjectionDisposition apply(
                String tenantId, String aggregateType, String aggregateRef, long aggregateVersion, String eventRef) {
            throw new UnsupportedOperationException("workspace scope is required");
        }
        @Override public MediaLifecycleEventConsumer.ProjectionDisposition apply(
                String tenantId, String aggregateType, String aggregateRef, long aggregateVersion,
                String eventRef, String payloadFingerprint) {
            throw new UnsupportedOperationException("workspace scope is required");
        }
        @Override public MediaLifecycleEventConsumer.ProjectionDisposition apply(
                Scope scope, String subscriptionId, String aggregateType, String aggregateRef,
                long aggregateVersion, String eventRef, String payloadFingerprint) {
            if (appliedEvents.contains(eventRef)) return MediaLifecycleEventConsumer.ProjectionDisposition.DUPLICATE;
            appliedEvents.add(eventRef);
            return MediaLifecycleEventConsumer.ProjectionDisposition.APPLIED;
        }
    }

    private static FeedRecord record() {
        MediaLifecycleEvent source = new MediaLifecycleEvent(
                "event-accepted-1", "media.job.accepted", Fixture.TENANT,
                MediaVerifiedIdentityContracts.oidcPrincipalId(OidcTestSupport.ISSUER, Fixture.SUBJECT),
                "correlation-1", "", "processing-job", "job-1", 1, "INTERNAL", Fixture.NOW,
                Map.of("jobId", "job-1", "operationRef", "media.operation-slice.submit-job",
                        "admissionState", "ACCEPTED"));
        return new FeedRecord(1, MediaNativeLifecycleFeedRecord.fromInternal(source, Fixture.REDACTOR));
    }
}
