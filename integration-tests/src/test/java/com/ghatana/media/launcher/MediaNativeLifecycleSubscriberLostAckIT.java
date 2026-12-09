package com.ghatana.media.launcher;

import com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleEventConsumer;
import com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleProjectionStoreFactory;
import com.ghatana.media.provider.aws.PostgresqlMediaLifecycleProjectionStore;
import com.ghatana.media.provider.aws.PostgresqlMediaNativeLifecycleStoreFactory;
import com.ghatana.media.provider.aws.PostgresqlMediaStreamSessionStore;
import com.ghatana.media.provider.aws.TestAwsStateInstall;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationDecision;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationStatus;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.CheckpointAck;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Failure;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedException;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedPage;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.JobReadback;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Policy;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Store;
import com.ghatana.media.runtime.MediaPublicLifecycleEvent;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.DeleteBucketRequest;

import java.net.URI;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real PostgreSQL projection/feed coverage for the one-shot subscriber's committed-ACK/lost-response recovery. */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
class MediaNativeLifecycleSubscriberLostAckIT {
    private static final String S3_IMAGE =
            "docker.io/pgsty/silo@sha256:c20d112390b9a9ce8c11b8af95ad35bcaa62f4759663c09c936cd8d2b511f329";
    private static final String S3_ACCESS_KEY = "media-subscriber-test";
    private static final String S3_SECRET_KEY = "media-subscriber-test-secret-0123456789";
    private static final int S3_API_PORT = 9000;

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final GenericContainer<?> SILO = new GenericContainer<>(DockerImageName.parse(S3_IMAGE))
            .withEnv("MINIO_ROOT_USER", S3_ACCESS_KEY)
            .withEnv("MINIO_ROOT_PASSWORD", S3_SECRET_KEY)
            .withCommand("server", "/data", "--console-address", ":9001")
            .withExposedPorts(S3_API_PORT)
            .waitingFor(Wait.forHttp("/minio/health/ready").forPort(S3_API_PORT).forStatusCode(200)
                    .withStartupTimeout(Duration.ofSeconds(90)));

    private static final String SUBSCRIPTION = MediaNativeLifecycleSubscriberService.SUBSCRIPTION_ID;
    private static final String FEED_TOKEN_KEY = "native-feed-token-key-0123456789abcdef";
    private static final String REDACTION_KEY = "native-feed-redaction-key-0123456789abcd";

    @Test
    void committedPostgresqlAckWithLostResponseIsNotRepeatedAfterSubscriberReconstruction() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-subscriber-" + suffix.substring(0, 24);
        String tenant = "subscriber-tenant-" + suffix;
        String principal = "subscriber-principal-" + suffix;
        String workspace = "workspace-" + tenant;
        String sessionId = "subscriber-stream-" + suffix;
        String correlationId = "subscriber-open-" + suffix;
        Map<String, String> environment = environment(bucket);
        createBucket(bucket);

        try (AutoCloseable installed = TestAwsStateInstall.install(environment)) {
            seedStreamOpened(tenant, principal, workspace, sessionId, correlationId);
            TestSubscriberPolicy policy = new TestSubscriberPolicy(tenant, principal, workspace);

            try (SubscriberResources first = subscriber(environment, policy, true)) {
                assertThatThrownBy(() -> first.subscriber().consumeOnce(
                                scope(tenant, principal, workspace, Operation.FEED_READ),
                                scope(tenant, principal, workspace, Operation.PROJECTION_APPLY),
                                scope(tenant, principal, workspace, Operation.CHECKPOINT_ACK), 10, ""))
                        .isInstanceOfSatisfying(FeedException.class,
                                failure -> assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));
            }

            assertThat(projectionReceiptCount(tenant, workspace)).isEqualTo(1);

            try (SubscriberResources restarted = subscriber(environment, policy, false)) {
                var resumed = restarted.subscriber().consumeOnce(
                        scope(tenant, principal, workspace, Operation.FEED_READ),
                        scope(tenant, principal, workspace, Operation.PROJECTION_APPLY),
                        scope(tenant, principal, workspace, Operation.CHECKPOINT_ACK), 10, "");
                assertThat(resumed.observations()).isEmpty();
                assertThat(resumed.acknowledgedCheckpoint()).isEmpty();

                var checkpoint = restarted.feed().readCheckpoint(
                        scope(tenant, principal, workspace, Operation.CHECKPOINT_READ)).value();
                assertThat(checkpoint.version()).isEqualTo(1);
                assertThat(checkpoint.nativePosition()).isEqualTo(1);
            }

            assertThat(projectionReceiptCount(tenant, workspace)).isEqualTo(1);
            assertThat(projectionHeadCount(tenant, workspace)).isEqualTo(1);
        } finally {
            deleteBucket(bucket);
        }
    }

    @Test
    void twoSubscriberInstancesConcurrentlyApplyAndAckTheSamePageOnce() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-subscriber-race-" + suffix.substring(0, 20);
        String tenant = "subscriber-race-tenant-" + suffix;
        String principal = "subscriber-race-principal-" + suffix;
        String workspace = "workspace-" + tenant;
        String sessionId = "subscriber-race-stream-" + suffix;
        String correlationId = "subscriber-race-open-" + suffix;
        Map<String, String> environment = environment(bucket);
        createBucket(bucket);

        try (AutoCloseable installed = TestAwsStateInstall.install(environment)) {
            seedStreamOpened(tenant, principal, workspace, sessionId, correlationId);
            TestSubscriberPolicy policy = new TestSubscriberPolicy(tenant, principal, workspace);
            CountDownLatch bothPagesRead = new CountDownLatch(2);

            try (SubscriberResources first = subscriber(environment, policy, false, bothPagesRead);
                 SubscriberResources second = subscriber(environment, policy, false, bothPagesRead);
                 var workers = Executors.newFixedThreadPool(2)) {
                var firstCycle = workers.submit(() -> consume(first.subscriber(), tenant, principal, workspace));
                var secondCycle = workers.submit(() -> consume(second.subscriber(), tenant, principal, workspace));
                var attempts = List.of(firstCycle.get(20, TimeUnit.SECONDS), secondCycle.get(20, TimeUnit.SECONDS));
                long successfulAcks = attempts.stream().filter(attempt -> attempt.result() != null).count();
                long fencedAcks = attempts.stream().filter(attempt -> attempt.failure() != null).count();
                assertThat(successfulAcks).isBetween(1L, 2L);
                assertThat(fencedAcks).isBetween(0L, 1L);
                assertThat(attempts.stream().filter(attempt -> attempt.failure() != null)
                        .allMatch(attempt -> attempt.failure().failure() == Failure.CONFLICT)).isTrue();

                List<MediaLifecycleEventConsumer.ProjectionDisposition> dispositions = new ArrayList<>();
                dispositions.addAll(first.projectionDispositions());
                dispositions.addAll(second.projectionDispositions());
                assertThat(dispositions).containsExactlyInAnyOrder(
                        MediaLifecycleEventConsumer.ProjectionDisposition.APPLIED,
                        MediaLifecycleEventConsumer.ProjectionDisposition.DUPLICATE);

                var successfulCycle = attempts.stream().filter(attempt -> attempt.result() != null)
                        .findFirst().orElseThrow().result();
                assertThat(successfulCycle.observations()).hasSize(1);
                assertThat(successfulCycle.acknowledgedCheckpoint().orElseThrow().version()).isEqualTo(1);
                assertThat(successfulCycle.acknowledgedCheckpoint().orElseThrow().nativePosition()).isEqualTo(1);

                var converged = first.subscriber().consumeOnce(
                        scope(tenant, principal, workspace, Operation.FEED_READ),
                        scope(tenant, principal, workspace, Operation.PROJECTION_APPLY),
                        scope(tenant, principal, workspace, Operation.CHECKPOINT_ACK), 10, "");
                assertThat(converged.observations()).isEmpty();
                assertThat(converged.acknowledgedCheckpoint()).isEmpty();

                var checkpoint = first.feed().readCheckpoint(
                        scope(tenant, principal, workspace, Operation.CHECKPOINT_READ)).value();
                assertThat(checkpoint.version()).isEqualTo(1);
                assertThat(checkpoint.nativePosition()).isEqualTo(1);
            }

            assertThat(projectionReceiptCount(tenant, workspace)).isEqualTo(1);
            assertThat(projectionHeadCount(tenant, workspace)).isEqualTo(1);
        } finally {
            deleteBucket(bucket);
        }
    }

    private static SubscriberResources subscriber(Map<String, String> environment,
                                                   TestSubscriberPolicy policy,
                                                   boolean loseAckResponse) {
        return subscriber(environment, policy, loseAckResponse, null);
    }

    private static SubscriberResources subscriber(Map<String, String> environment,
                                                   TestSubscriberPolicy policy,
                                                   boolean loseAckResponse,
                                                   CountDownLatch bothPagesRead) {
        Store delegate = new PostgresqlMediaNativeLifecycleStoreFactory().create(environment);
        Store feedStore = loseAckResponse ? new LoseFirstAckResponseStore(delegate)
                : bothPagesRead == null ? delegate : new BarrierPullStore(delegate, bothPagesRead);
        MediaNativeLifecycleFeedService feed = new MediaNativeLifecycleFeedService(feedStore, policy, Clock.systemUTC());
        feed.configureWorkspaceAuthorization(true);
        ConcurrentLinkedQueue<MediaLifecycleEventConsumer.ProjectionDisposition> dispositions =
                new ConcurrentLinkedQueue<>();
        MediaLifecycleProjectionStoreFactory.Store projection = new RecordingProjectionStore(
                new PostgresqlMediaLifecycleProjectionStore(), dispositions);
        MediaLifecycleEventConsumer consumer = new MediaLifecycleEventConsumer(
                projection.identifierRedactor(), policy, projection,
                (consumerPrincipal, eventTenant, jobRef) -> Optional.empty());
        MediaNativeLifecycleSubscriberService subscriber = new MediaNativeLifecycleSubscriberService(
                feed, consumer, projection, Clock.systemUTC());
        return new SubscriberResources(feed, subscriber, dispositions);
    }

    private static CycleAttempt consume(MediaNativeLifecycleSubscriberService subscriber,
                                        String tenant, String principal, String workspace) {
        try {
            return new CycleAttempt(subscriber.consumeOnce(
                    scope(tenant, principal, workspace, Operation.FEED_READ),
                    scope(tenant, principal, workspace, Operation.PROJECTION_APPLY),
                    scope(tenant, principal, workspace, Operation.CHECKPOINT_ACK), 10, ""), null);
        } catch (FeedException failure) {
            return new CycleAttempt(null, failure);
        }
    }

    private static void seedStreamOpened(String tenant, String principal, String workspace,
                                         String sessionId, String correlationId) {
        Instant now = Instant.now();
        StreamSession opening = new StreamSession(tenant, sessionId, principal, StreamKind.AUDIO, "local",
                StreamState.OPEN, -1, 0, 1024, 0, now.plusSeconds(60), now, now, null, Map.of(), 1,
                "", 0, StreamFinality.NONE, null, "", null, null, null, null, null, 0);
        MediaLifecycleEventIntent event = new MediaLifecycleEventIntent(
                "media:media.stream.opened:" + sessionId + ":1", "media.stream.opened",
                MediaLifecycleEventIntent.EVENT_VERSION, tenant, principal, correlationId, "",
                "stream-session", sessionId, 1, now, "INTERNAL",
                Map.of("streamSessionId", sessionId, "streamKind", "AUDIO", "streamState", "OPEN"));
        try (PostgresqlMediaStreamSessionStore store = new PostgresqlMediaStreamSessionStore()) {
            store.createWithLifecycleIntent(opening, "a".repeat(64), event, workspace);
        }
    }

    private static Scope scope(String tenant, String principal, String workspace, Operation operation) {
        Instant now = Instant.now();
        return new Scope(new AuthenticatedPrincipal(tenant, principal, now, AssuranceSource.OIDC_VERIFIED),
                9L, workspace, operation.membershipScope(), "test-membership-revision-1", now, now.plusSeconds(600));
    }

    private static Map<String, String> environment(String bucket) {
        Map<String, String> environment = new HashMap<>();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        environment.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        environment.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        environment.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_NATIVE_DB_PASSWORD");
        environment.put("MEDIA_NATIVE_DB_PASSWORD", POSTGRES.getPassword());
        environment.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        environment.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        environment.put("MEDIA_S3_BUCKET", bucket);
        environment.put("MEDIA_S3_ENDPOINT", s3Endpoint().toString());
        environment.put("MEDIA_S3_REGION", Region.US_EAST_1.id());
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_NATIVE_S3_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_NATIVE_S3_SECRET");
        environment.put("MEDIA_NATIVE_S3_ACCESS", S3_ACCESS_KEY);
        environment.put("MEDIA_NATIVE_S3_SECRET", S3_SECRET_KEY);
        environment.put("MEDIA_LIFECYCLE_FEED_TOKEN_KEY_REFERENCE", "secret:env:MEDIA_NATIVE_FEED_TOKEN_KEY");
        environment.put("MEDIA_NATIVE_FEED_TOKEN_KEY", FEED_TOKEN_KEY);
        environment.put("MEDIA_LIFECYCLE_REDACTION_KEY_REFERENCE", "secret:env:MEDIA_NATIVE_REDACTION_KEY");
        environment.put("MEDIA_NATIVE_REDACTION_KEY", REDACTION_KEY);
        return environment;
    }

    private static void createBucket(String bucket) {
        try (S3Client s3 = s3()) {
            s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
    }

    private static void deleteBucket(String bucket) {
        try (S3Client s3 = s3()) {
            s3.deleteBucket(DeleteBucketRequest.builder().bucket(bucket).build());
        } catch (RuntimeException ignored) {
            // The unique test bucket is disposable if its container has already stopped.
        }
    }

    private static S3Client s3() {
        return S3Client.builder().endpointOverride(s3Endpoint())
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(S3_ACCESS_KEY, S3_SECRET_KEY)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
    }

    private static URI s3Endpoint() {
        return URI.create("http://" + SILO.getHost() + ":" + SILO.getMappedPort(S3_API_PORT));
    }

    private static long projectionReceiptCount(String tenant, String workspace) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = connection.prepareStatement("SELECT count(*) FROM media_lifecycle_projection_receipts "
                     + "WHERE tenant_id=? AND workspace_id=? AND subscription_id=?")) {
            query.setString(1, tenant);
            query.setString(2, workspace);
            query.setString(3, SUBSCRIPTION);
            try (var rows = query.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    private static long projectionHeadCount(String tenant, String workspace) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = connection.prepareStatement("SELECT count(*) FROM media_lifecycle_projection_heads "
                     + "WHERE tenant_id=? AND workspace_id=? AND subscription_id=? AND aggregate_version=1")) {
            query.setString(1, tenant);
            query.setString(2, workspace);
            query.setString(3, SUBSCRIPTION);
            try (var rows = query.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    private record SubscriberResources(
            MediaNativeLifecycleFeedService feed,
            MediaNativeLifecycleSubscriberService subscriber,
            ConcurrentLinkedQueue<MediaLifecycleEventConsumer.ProjectionDisposition> projectionDispositions)
            implements AutoCloseable {
        @Override
        public void close() {
            subscriber.close();
            feed.close();
        }
    }

    private record CycleAttempt(MediaNativeLifecycleSubscriberService.CycleResult result, FeedException failure) { }

    private static final class RecordingProjectionStore implements MediaLifecycleProjectionStoreFactory.Store {
        private final PostgresqlMediaLifecycleProjectionStore delegate;
        private final ConcurrentLinkedQueue<MediaLifecycleEventConsumer.ProjectionDisposition> dispositions;

        private RecordingProjectionStore(PostgresqlMediaLifecycleProjectionStore delegate,
                                         ConcurrentLinkedQueue<MediaLifecycleEventConsumer.ProjectionDisposition> dispositions) {
            this.delegate = delegate;
            this.dispositions = dispositions;
        }

        @Override public com.ghatana.media.runtime.MediaLifecycleIdentifierRedactor identifierRedactor() {
            return delegate.identifierRedactor();
        }

        @Override public boolean ready() { return delegate.ready(); }

        @Override public MediaLifecycleEventConsumer.ProjectionDisposition apply(
                String tenantId, String aggregateType, String aggregateRef, long aggregateVersion, String eventRef) {
            return delegate.apply(tenantId, aggregateType, aggregateRef, aggregateVersion, eventRef);
        }

        @Override public MediaLifecycleEventConsumer.ProjectionDisposition apply(
                String tenantId, String aggregateType, String aggregateRef, long aggregateVersion,
                String eventRef, String payloadFingerprint) {
            return delegate.apply(tenantId, aggregateType, aggregateRef, aggregateVersion,
                    eventRef, payloadFingerprint);
        }

        @Override public MediaLifecycleEventConsumer.ProjectionDisposition apply(
                Scope scope, String subscriptionId, String aggregateType, String aggregateRef,
                long aggregateVersion, String eventRef, String payloadFingerprint) {
            MediaLifecycleEventConsumer.ProjectionDisposition disposition = delegate.apply(
                    scope, subscriptionId, aggregateType, aggregateRef, aggregateVersion, eventRef, payloadFingerprint);
            dispositions.add(disposition);
            return disposition;
        }

        @Override public void close() { delegate.close(); }
    }

    private static final class LoseFirstAckResponseStore implements Store {
        private final Store delegate;
        private boolean loseResponse = true;

        private LoseFirstAckResponseStore(Store delegate) { this.delegate = delegate; }

        @Override public FeedPage pull(Scope scope, int limit, String cursor) {
            return delegate.pull(scope, limit, cursor);
        }

        @Override public MediaNativeLifecycleFeedContracts.Checkpoint readCheckpoint(Scope scope) {
            return delegate.readCheckpoint(scope);
        }

        @Override public MediaNativeLifecycleFeedContracts.Checkpoint acknowledge(Scope scope, CheckpointAck ack) {
            MediaNativeLifecycleFeedContracts.Checkpoint committed = delegate.acknowledge(scope, ack);
            if (loseResponse) {
                loseResponse = false;
                throw new FeedException(Failure.UNAVAILABLE, "simulated lost checkpoint ACK response");
            }
            return committed;
        }

        @Override public String resolveTerminalJobPolicyTarget(Scope scope, String aggregateRef) {
            return delegate.resolveTerminalJobPolicyTarget(scope, aggregateRef);
        }

        @Override public JobReadback readTerminalJob(Scope scope, String aggregateRef, String canonicalJobId) {
            return delegate.readTerminalJob(scope, aggregateRef, canonicalJobId);
        }

        @Override public boolean ready() { return delegate.ready(); }
        @Override public void close() { delegate.close(); }
    }

    private static final class BarrierPullStore implements Store {
        private final Store delegate;
        private final CountDownLatch bothPagesRead;

        private BarrierPullStore(Store delegate, CountDownLatch bothPagesRead) {
            this.delegate = delegate;
            this.bothPagesRead = bothPagesRead;
        }

        @Override public FeedPage pull(Scope scope, int limit, String cursor) {
            FeedPage page = delegate.pull(scope, limit, cursor);
            bothPagesRead.countDown();
            try {
                if (!bothPagesRead.await(10, TimeUnit.SECONDS)) {
                    throw new FeedException(Failure.UNAVAILABLE, "concurrent subscriber page barrier timed out");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new FeedException(Failure.UNAVAILABLE, "concurrent subscriber page barrier interrupted", interrupted);
            }
            return page;
        }

        @Override public MediaNativeLifecycleFeedContracts.Checkpoint readCheckpoint(Scope scope) {
            return delegate.readCheckpoint(scope);
        }

        @Override public MediaNativeLifecycleFeedContracts.Checkpoint acknowledge(Scope scope, CheckpointAck ack) {
            return delegate.acknowledge(scope, ack);
        }

        @Override public String resolveTerminalJobPolicyTarget(Scope scope, String aggregateRef) {
            return delegate.resolveTerminalJobPolicyTarget(scope, aggregateRef);
        }

        @Override public JobReadback readTerminalJob(Scope scope, String aggregateRef, String canonicalJobId) {
            return delegate.readTerminalJob(scope, aggregateRef, canonicalJobId);
        }

        @Override public boolean ready() { return delegate.ready(); }
        @Override public void close() { delegate.close(); }
    }

    private static final class TestSubscriberPolicy implements Policy, MediaLifecycleEventConsumer.Authorization {
        private final String tenant;
        private final String principal;
        private final String workspace;

        private TestSubscriberPolicy(String tenant, String principal, String workspace) {
            this.tenant = tenant;
            this.principal = principal;
            this.workspace = workspace;
        }

        @Override public AuthorizationDecision authorize(Operation operation, Scope scope, String target) {
            boolean allowed = tenant.equals(scope.tenantId()) && principal.equals(scope.principalId())
                    && workspace.equals(scope.workspaceId())
                    && operation.membershipScope().equals(scope.operationScope());
            return allowed ? new AuthorizationDecision(AuthorizationStatus.ALLOW, "test-decision-1")
                    : new AuthorizationDecision(AuthorizationStatus.DENY, "");
        }

        @Override public boolean mayObserve(String consumerPrincipal, String eventTenant, String eventPrincipal) {
            return false;
        }

        @Override public boolean mayApplyProjection(Scope scope, String subscriptionId, MediaPublicLifecycleEvent event) {
            return tenant.equals(scope.tenantId()) && principal.equals(scope.principalId())
                    && workspace.equals(scope.workspaceId())
                    && Operation.PROJECTION_APPLY.membershipScope().equals(scope.operationScope())
                    && SUBSCRIPTION.equals(subscriptionId);
        }

        @Override public boolean mayReadTerminalJob(String consumerPrincipal, String eventTenant, String jobRef) {
            return false;
        }

        @Override public boolean ready() { return true; }
        @Override public boolean workspaceAuthorizationReady() { return true; }
    }
}
