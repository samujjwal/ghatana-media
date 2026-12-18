package com.ghatana.media.provider.aws;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrameModality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.SourcePresentationTime;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

import java.sql.DriverManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** A delayed frame reservation must not cross the durable stream lease expiry. */
@Testcontainers(disabledWithoutDocker = true)
class PostgresqlMediaStreamFrameLeaseExpiryTest {
    private static final String TOKEN_HASH = "a".repeat(64);
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));

    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void issuedLeaseFenceAndReconnectBudgetSurviveRestartAndRejectStaleEffects() throws Exception {
        String bucket = "media-stream-fence-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        String tenant = "tenant-fenced", id = "stream-" + UUID.randomUUID();
        StreamSession latest;
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             var streams = new PostgresqlMediaStreamSessionStore()) {
            Instant now = Instant.now();
            var opening = new StreamSession(tenant, id, "owner", StreamKind.AUDIO, "provider",
                    StreamState.OPEN, -1, 0, 1024, 0, now.plusSeconds(60), now, now, null, Map.of(), 1);
            var opened = streams.createWithLeasePolicy(opening, TOKEN_HASH, null, "workspace-fenced", 1);
            assertThat(streams.streamWorkspaceId(tenant, "owner", id)).contains("workspace-fenced");
            assertThat(streams.streamWorkspaceId(tenant, "other", id)).isEmpty();
            assertThat(streams.streamWorkspaceId("other", "owner", id)).isEmpty();
            assertThat(streams.streamWorkspaceId(tenant, "owner", "other")).isEmpty();
            assertThat(opened.leaseAuthority().fencingToken()).isEqualTo(1);
            var connected = streams.connect(opened, TOKEN_HASH, now.plusSeconds(60));
            assertThat(connected.leaseAuthority().fencingToken()).isEqualTo(2);
            assertThat(connected.leaseAuthority().reconnectBudgetRemaining()).isEqualTo(1);
            // An older binary does not write the issued bindings and must not renew or reserve.
            try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                    POSTGRES.getUsername(), POSTGRES.getPassword())) {
                for (String mutation : List.of("lease_expires_at=lease_expires_at+1000",
                        "reconnect_count=reconnect_count+1", "in_flight_sequence=0,in_flight_attempt_id='legacy'")) {
                    try (var statement = connection.prepareStatement("UPDATE media_stream_sessions SET " + mutation
                            + " WHERE tenant_id=? AND session_id=?")) {
                        statement.setString(1, tenant);
                        statement.setString(2, id);
                        assertThatThrownBy(statement::executeUpdate)
                                .isInstanceOfSatisfying(java.sql.SQLException.class,
                                        failure -> assertThat(failure.getSQLState()).isEqualTo("23514"));
                    }
                }
            }
            StreamSession renewed;
            try (var workers = Executors.newFixedThreadPool(2)) {
                var start = new CountDownLatch(1);
                java.util.concurrent.Callable<java.util.Optional<StreamSession>> renew = () -> {
                    start.await();
                    try { return java.util.Optional.of(streams.renewLease(connected, TOKEN_HASH, 0, now.plusSeconds(120))); }
                    catch (IllegalStateException stale) {
                        assertThat(stale.getMessage()).contains("version or ownership changed");
                        return java.util.Optional.empty();
                    }
                };
                var first = workers.submit(renew);
                var second = workers.submit(renew);
                start.countDown();
                var a = first.get(10, TimeUnit.SECONDS);
                var b = second.get(10, TimeUnit.SECONDS);
                assertThat(a.isPresent() ^ b.isPresent()).isTrue();
                renewed = a.orElseGet(b::orElseThrow);
            }
            assertThat(renewed.leaseAuthority().fencingToken()).isEqualTo(3);
            assertThat(renewed.leaseAuthority().leaseVersion()).isNotEqualTo(connected.leaseAuthority().leaseVersion());
            assertThatThrownBy(() -> streams.renewLease(renewed.withLeaseAuthority(connected.leaseAuthority()),
                    TOKEN_HASH, 0, now.plusSeconds(180))).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> streams.renewLease(renewed.withLeaseAuthority(null),
                    TOKEN_HASH, 0, now.plusSeconds(180))).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> streams.beginFrame(renewed.withLeaseAuthority(null), 0, "unfenced"))
                    .isInstanceOf(IllegalStateException.class);
            var reserved = streams.beginFrame(renewed, 0, "frame");
            streams.requireCurrentLeaseForDispatch(reserved);
            assertThatThrownBy(() -> streams.requireCurrentLeaseForDispatch(
                    reserved.withLeaseAuthority(connected.leaseAuthority())))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("fence");
            var acknowledged = streams.recordFrame(reserved, 0, 16, false);
            var reconnected = streams.connect(acknowledged, TOKEN_HASH, now.plusSeconds(120));
            assertThat(reconnected.leaseAuthority().fencingToken()).isEqualTo(4);
            assertThat(reconnected.leaseAuthority().reconnectBudgetRemaining()).isZero();
            assertThatThrownBy(() -> streams.connect(reconnected, TOKEN_HASH, now.plusSeconds(120)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("budget exhausted");
            latest = reconnected;
        }
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             var recovered = new PostgresqlMediaStreamSessionStore()) {
            var restored = recovered.find(tenant, id).orElseThrow();
            assertThat(restored).isEqualTo(latest);
            assertThatThrownBy(() -> recovered.connect(restored, TOKEN_HASH, Instant.now().plusSeconds(120)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("budget exhausted");
            var reserved = recovered.beginFrame(restored, 1, "next-frame");
            recovered.requireCurrentLeaseForDispatch(reserved);
            assertThatThrownBy(() -> recovered.requireCurrentLeaseForDispatch(
                    reserved.withLeaseAuthority(new com.ghatana.media.runtime.MediaRuntimeContracts.StreamLeaseAuthority(
                            "stale", 3, 1)))).isInstanceOf(IllegalStateException.class);
            var legacy = recovered.create(new StreamSession(tenant, "legacy-" + UUID.randomUUID(), "owner",
                    StreamKind.AUDIO, "provider", StreamState.OPEN, -1, 0, 1024, 0,
                    Instant.now().plusSeconds(60), Instant.now(), Instant.now(), null, Map.of(), 1), TOKEN_HASH);
            assertThat(recovered.find(tenant, legacy.sessionId()).orElseThrow().leaseAuthority()).isNull();
        }
    }

    @Test
    void durableClientsKeepIndependentSourceCursorsThroughReconnectAndEosAt1_16And64() throws Exception {
        String bucket = "media-stream-clients-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        String tenant = "tenant-durable-clients";
        var completed = new ArrayList<StreamSession>();
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             var streams = new PostgresqlMediaStreamSessionStore();
             var workers = Executors.newFixedThreadPool(64)) {
            for (int clients : List.of(1, 16, 64)) {
                var start = new CountDownLatch(1);
                var results = new ArrayList<java.util.concurrent.Future<StreamSession>>();
                for (int i = 0; i < clients; i++) {
                    final String id = "stream-" + clients + "-" + i + "-" + UUID.randomUUID();
                    results.add(workers.submit(() -> {
                        if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timed out");
                        Instant now = Instant.now();
                        Instant lease = now.plusSeconds(300);
                        var opened = streams.create(new StreamSession(tenant, id, "owner", StreamKind.AUDIO,
                                "fixture-provider", StreamState.OPEN, -1, 0, 1024, 0, lease, now, now, null,
                                Map.of(), 1, "", 0, StreamFinality.NONE, null, "", null, null, null,
                                "audio-clock-v1", "capture://microphone/source@v1", 0), TOKEN_HASH);
                        var connected = streams.connect(opened, TOKEN_HASH, lease);
                        assertThatThrownBy(() -> streams.beginFrame(connected, 1, "gap"))
                                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not contiguous");
                        var reserved = streams.beginFrame(connected, 0, "first");
                        assertThatThrownBy(() -> streams.recordFrame(reserved, 0, 1025, false, "audio@v1", 0L))
                                .isInstanceOf(IllegalStateException.class).hasMessageContaining("buffered bytes");
                        var first = streams.recordFrame(reserved, 0, 512, false, "audio@v1", 0L);
                        assertThatThrownBy(() -> streams.beginFrame(first, 2, "reordered"))
                                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not contiguous");
                        var reconnected = streams.connect(first, TOKEN_HASH, lease);
                        assertThat(reconnected.sourceCursor()).isZero();
                        var secondReservation = streams.beginFrame(reconnected, 1, "second");
                        var second = streams.recordFrame(secondReservation, 1, 1024, false, "audio@v1", 1L);
                        var eos = streams.recordFrame(streams.beginFrame(second, 2, "eos"), 2, 0, true);
                        assertThat(eos.state()).isEqualTo(StreamState.DRAINING);
                        assertThat(eos.sourceCursor()).isEqualTo(1L);
                        return eos;
                    }));
                }
                start.countDown();
                for (var result : results) completed.add(result.get(90, TimeUnit.SECONDS));
            }
            // An authority refusal after reservation must remain UNKNOWN across reconstruction.
            Instant now = Instant.now();
            var opened = streams.create(new StreamSession(tenant, "revoked-" + UUID.randomUUID(), "owner",
                    StreamKind.AUDIO, "fixture-provider", StreamState.OPEN, -1, 0, 1024, 0,
                    now.plusSeconds(300), now, now, null, Map.of(), 1), TOKEN_HASH);
            var reserved = streams.beginFrame(streams.connect(opened, TOKEN_HASH, now.plusSeconds(300)), 0, "revoked");
            assertThatThrownBy(() -> streams.recordFrame(reserved, 0, 0, false, null, null, null, null,
                    () -> { throw new SecurityException("authority revoked"); }))
                    .isInstanceOf(SecurityException.class);
            var unknown = streams.markFrameOutcomeUnknown(reserved);
            assertThat(unknown.finality()).isEqualTo(StreamFinality.UNKNOWN);
            completed.add(unknown);
        }
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             var recovered = new PostgresqlMediaStreamSessionStore()) {
            for (var session : completed) {
                assertThat(recovered.find(tenant, session.sessionId())).contains(session);
                if (session.finality() == StreamFinality.UNKNOWN) {
                    assertThat(recovered.frameReceipt(tenant, "owner", session.sessionId(), session.version(), 0)
                            .orElseThrow().outcome()).isEqualTo(PostgresqlMediaStreamSessionStore.FrameOutcome.UNKNOWN);
                } else {
                    for (int sequence = 0; sequence < 3; sequence++) {
                        var receipt = recovered.frameReceipt(tenant, "owner", session.sessionId(),
                                session.version(), sequence).orElseThrow();
                        assertThat(receipt.outcome()).isEqualTo(sequence == 2
                                ? PostgresqlMediaStreamSessionStore.FrameOutcome.EOS
                                : PostgresqlMediaStreamSessionStore.FrameOutcome.ACK);
                        if (sequence < 2) assertThat(receipt.sourceCursor()).isEqualTo((long) sequence);
                    }
                    assertThat(recovered.frameReceipt(tenant, "other-owner", session.sessionId(),
                            session.version(), 0)).isEmpty();
                }
            }
        }
    }

    @Test
    void streamSessionAndNativeOpenIntentCommitAndReadBackTogether() throws Exception {
        String bucket = "media-stream-open-event-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        String sessionId = "stream-open-" + UUID.randomUUID();
        Instant createdAt = Instant.now();
        StreamSession session = new StreamSession(
                "tenant-stream-open", sessionId, "principal-stream-open", StreamKind.VIDEO,
                "provider-stream-open", StreamState.OPEN, 3, 0, 1024, 0,
                createdAt.plusSeconds(60), createdAt, createdAt, null, Map.of(), 1,
                "", 0, StreamFinality.NONE, null, "", null, null, null,
                "source-clock-v1", "capture://camera-1/stream@v1", 4);
        MediaLifecycleEventIntent intent = streamOpenedIntent(session);

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaStreamSessionStore streams = new PostgresqlMediaStreamSessionStore()) {
            assertThat(streams.supportsAtomicStreamOpenedLifecycleEvent()).isTrue();
            MediaLifecycleEventIntent wrongOwner = new MediaLifecycleEventIntent(
                    intent.eventId(), intent.eventType(), intent.eventVersion(), intent.tenantId(),
                    "another-principal", intent.correlationId(), intent.causationId(), intent.aggregateType(),
                    intent.aggregateId(), intent.aggregateVersion(), intent.occurredAt(),
                    intent.dataClassification(), intent.payload());
            String workspaceId = "workspace-" + session.tenantId();
            assertThatThrownBy(() -> streams.createWithLifecycleIntent(session, TOKEN_HASH, wrongOwner, workspaceId))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Stream-open lifecycle event must exactly match the new OPEN session and P1 payload");
            assertThat(streams.find(session.tenantId(), sessionId)).isEmpty();
            assertThat(countOutbox(intent.eventId())).isZero();

            StreamSession committed = streams.createWithLifecycleIntent(session, TOKEN_HASH, intent, workspaceId);
            assertThat(committed.sessionId()).isEqualTo(sessionId);
            assertThat(streams.find(session.tenantId(), sessionId)).contains(committed);
            assertThat(readOutboxPayload(intent.eventId()))
                    .isEqualTo(normalizedPayload(streamOpenedIntent(committed).toPayload()));
            assertThat(readOutboxTimestamp(intent.eventId())).isEqualTo(committed.createdAt().toEpochMilli());
            assertThat(readOutboxPublishedAt(intent.eventId())).isNull();
            assertThat(countOutbox(intent.eventId())).isEqualTo(1);
        }
    }

    @Test
    void outboxIdentityConflictRollsBackNewStreamSession() throws Exception {
        String bucket = "media-stream-open-rollback-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        String sessionId = "stream-open-rollback-" + UUID.randomUUID();
        Instant createdAt = Instant.now();
        StreamSession session = new StreamSession(
                "tenant-stream-rollback", sessionId, "principal-stream-rollback", StreamKind.AUDIO,
                "provider-stream-rollback", StreamState.OPEN, -1, 0, 1024, 0,
                createdAt.plusSeconds(60), createdAt, createdAt, null, Map.of(), 1);
        MediaLifecycleEventIntent intent = streamOpenedIntent(session);

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaStreamSessionStore streams = new PostgresqlMediaStreamSessionStore()) {
            seedOutboxIntent(intent);

            assertThatThrownBy(() -> streams.createWithLifecycleIntent(
                    session, TOKEN_HASH, intent, "workspace-" + session.tenantId()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Media stream session or lifecycle event identity already exists");
            assertThat(streams.find(session.tenantId(), sessionId)).isEmpty();
            assertThat(countOutbox(intent.eventId())).isEqualTo(1);
        }
    }

    @Test
    void acknowledgedCloseRequiresExactReservationAndCommitsWithLifecycle() throws Exception {
        String bucket = "media-stream-close-ack-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        String tenant = "tenant-close-ack";
        Instant now = Instant.now();
        var session = new StreamSession(tenant, "ack-" + UUID.randomUUID(), "owner", StreamKind.AUDIO,
                "fixture-provider", StreamState.OPEN, -1, 0, 1024, 0, now.plusSeconds(60), now, now, null, Map.of(), 1);
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             var streams = new PostgresqlMediaStreamSessionStore()) {
            var opened = streams.createWithLifecycleIntent(session, TOKEN_HASH, streamOpenedIntent(session), "workspace-" + tenant);
            var ack = new com.ghatana.media.runtime.MediaRuntimeContracts.StreamCloseAcknowledgement(
                    tenant, opened.sessionId(), opened.providerId(), opened.version());
            assertThatThrownBy(() -> streams.closeAcknowledged(opened, ack))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("reservation");
            assertThat(streams.reserveProviderClose(opened)).isTrue();
            var wrong = new com.ghatana.media.runtime.MediaRuntimeContracts.StreamCloseAcknowledgement(
                    tenant, opened.sessionId(), opened.providerId(), opened.version() + 1);
            assertThatThrownBy(() -> streams.closeAcknowledged(opened, wrong))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("reservation");
            var closed = streams.closeAcknowledged(opened, ack);
            assertThat(closed.finality()).isEqualTo(StreamFinality.FINAL_ACKNOWLEDGED);
            assertThat(countOutbox("media:media.stream.closed:" + opened.sessionId() + ":" + closed.version())).isEqualTo(1);
        }
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             var recovered = new PostgresqlMediaStreamSessionStore()) {
            var closed = recovered.find(tenant, session.sessionId()).orElseThrow();
            assertThat(closed.state()).isEqualTo(StreamState.CLOSED);
            assertThat(closed.finality()).isEqualTo(StreamFinality.FINAL_ACKNOWLEDGED);
            assertThat(recovered.reserveProviderClose(closed)).isFalse();
        }
    }

    @Test
    void providerCloseReservationSurvivesReconstructionAndDoesNotConfuseEosDrain() throws Exception {
        String bucket = "media-stream-close-reservation-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        String tenant = "tenant-close-reservation";
        Instant now = Instant.now();
        Instant lease = now.plusSeconds(60);
        StreamSession reservedOpen;
        StreamSession eos;
        StreamSession failedUnknown;
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             var first = new PostgresqlMediaStreamSessionStore();
             var contender = new PostgresqlMediaStreamSessionStore();
             var workers = Executors.newFixedThreadPool(2)) {
            reservedOpen = first.create(new StreamSession(tenant, "open-" + UUID.randomUUID(), "owner",
                    StreamKind.AUDIO, "fixture-provider", StreamState.OPEN, -1, 0, 1024, 0,
                    lease, now, now, null, Map.of(), 1), TOKEN_HASH);
            CountDownLatch bothReady = new CountDownLatch(2);
            CountDownLatch begin = new CountDownLatch(1);
            var firstClaim = workers.submit(() -> {
                bothReady.countDown();
                if (!begin.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("close race did not start");
                return first.reserveProviderClose(reservedOpen);
            });
            var secondClaim = workers.submit(() -> {
                bothReady.countDown();
                if (!begin.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("close race did not start");
                return contender.reserveProviderClose(reservedOpen);
            });
            assertThat(bothReady.await(5, TimeUnit.SECONDS)).isTrue();
            begin.countDown();
            assertThat(java.util.List.of(firstClaim.get(10, TimeUnit.SECONDS), secondClaim.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
            var unreserved = first.create(new StreamSession(tenant, "eos-" + UUID.randomUUID(), "owner",
                    StreamKind.AUDIO, "fixture-provider", StreamState.OPEN, -1, 0, 1024, 0,
                    lease, now, now, null, Map.of(), 1), TOKEN_HASH);
            var connected = first.connect(unreserved, TOKEN_HASH, lease);
            eos = first.recordFrame(first.beginFrame(connected, 0, "fixture-eos-attempt"), 0, 0, true);
            assertThat(eos.state()).isEqualTo(StreamState.DRAINING);

            var unknownSession = first.create(new StreamSession(tenant,
                    "unknown-" + UUID.randomUUID(), "owner", StreamKind.AUDIO,
                    "fixture-provider", StreamState.OPEN, -1, 0, 1024, 0,
                    lease, now, now, null, Map.of(), 1), TOKEN_HASH);
            var unknownConnected = first.connect(unknownSession, TOKEN_HASH, lease);
            var unknownReservation = first.beginFrame(unknownConnected, 0, "fixture-unknown-attempt");
            failedUnknown = first.markFrameOutcomeUnknown(unknownReservation);
            assertThat(failedUnknown.state()).isEqualTo(StreamState.FAILED);
            assertThat(failedUnknown.finality()).isEqualTo(StreamFinality.UNKNOWN);
        }

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             var recovered = new PostgresqlMediaStreamSessionStore();
             var secondRecovered = new PostgresqlMediaStreamSessionStore()) {
            assertThat(recovered.reserveProviderClose(reservedOpen)).isFalse();
            assertThatThrownBy(() -> recovered.connect(reservedOpen, TOKEN_HASH, lease))
                    .isInstanceOf(com.ghatana.media.runtime.MediaStreamOutcomeUnknownException.class);
            assertThat(recovered.find(tenant, reservedOpen.sessionId())).contains(reservedOpen);
            var storedOpen = recovered.readStateSnapshot(tenant, reservedOpen.principalId(), reservedOpen.sessionId())
                    .orElseThrow();
            assertThat(storedOpen.storedState()).isEqualTo("OPEN");
            assertThat(storedOpen.version()).isEqualTo(reservedOpen.version());
            var end = recovered.frameReceipt(tenant, eos.principalId(), eos.sessionId(), eos.version(), 0).orElseThrow();
            assertThat(end.outcome()).isEqualTo(PostgresqlMediaStreamSessionStore.FrameOutcome.EOS);
            assertThat(end.attemptId()).isEqualTo("fixture-eos-attempt");
            var terminal = recovered.readTerminalFrameReceipt(eos, 0).orElseThrow();
            assertThat(terminal.outcome()).isEqualTo(
                    com.ghatana.media.runtime.MediaRuntimeContracts.StreamTerminalFrameOutcome.EOS_ACKNOWLEDGED);
            assertThat(terminal.attemptId()).isEqualTo("fixture-eos-attempt");
            assertThat(recovered.readTerminalFrameReceipt(eos, 1)).isEmpty();
            var unknown = recovered.readTerminalFrameReceipt(failedUnknown, 0).orElseThrow();
            assertThat(unknown.outcome()).isEqualTo(
                    com.ghatana.media.runtime.MediaRuntimeContracts.StreamTerminalFrameOutcome.UNKNOWN);
            assertThat(unknown.attemptId()).isEqualTo("fixture-unknown-attempt");
            assertThat(recovered.reserveProviderClose(eos)).isTrue();
            assertThat(recovered.reserveProviderClose(eos)).isFalse();
            assertThat(recovered.find(tenant, eos.sessionId())).contains(eos);
            assertThat(recovered.reserveProviderClose(failedUnknown)).isTrue();
            assertThat(recovered.reserveProviderClose(failedUnknown)).isFalse();
            assertThat(secondRecovered.reserveProviderClose(failedUnknown)).isFalse();
            assertThat(recovered.find(tenant, failedUnknown.sessionId())).contains(failedUnknown);
            assertThat(secondRecovered.find(tenant, failedUnknown.sessionId())).contains(failedUnknown);
            assertThat(failedUnknown.state()).isEqualTo(StreamState.FAILED);
            assertThat(failedUnknown.finality()).isEqualTo(StreamFinality.UNKNOWN);
        }
    }

    @Test
    void revokedWhileWaitingForReservationLockLeavesNoAttemptOrDispatch() throws Exception {
        String bucket = "media-reserve-authority-" + UUID.randomUUID();
        createBucket(bucket);
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             var streams = new PostgresqlMediaStreamSessionStore();
             var executor = Executors.newSingleThreadExecutor();
             var blocker = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                     POSTGRES.getUsername(), POSTGRES.getPassword())) {
            blocker.setAutoCommit(false);
            String id = UUID.randomUUID().toString();
            Instant now = Instant.now();
            var opened = streams.create(new StreamSession("tenant-guard", id, "owner", StreamKind.AUDIO,
                    "provider", StreamState.OPEN, -1, 0, 1024, 0, now.plusSeconds(90),
                    now, now, null, Map.of(), 1), TOKEN_HASH);
            var connected = streams.connect(opened, TOKEN_HASH, now.plusSeconds(90));
            var checks = new AtomicInteger();
            var allowed = new AtomicBoolean(true);
            Runnable guard = () -> {
                checks.incrementAndGet();
                if (!allowed.get()) throw new SecurityException("revoked during lock wait");
            };
            lockSessionRow(blocker, connected);
            var claim = executor.submit(() -> streams.beginFrame(connected, 0, "rejected", null, guard));
            try {
                awaitUpdateBlockedOnRowLock();
                assertThat(checks.get()).isZero();
                allowed.set(false);
            } finally {
                blocker.commit();
            }
            assertThatThrownBy(() -> claim.get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(SecurityException.class);
            assertThat(checks.get()).isOne();
            try (var reopened = new PostgresqlMediaStreamSessionStore()) {
                assertThat(reopened.find("tenant-guard", id)).contains(connected);
                assertThat(reopened.frameReceipt("tenant-guard", "owner", id, connected.version(), 0)).isEmpty();
                allowed.set(true);
                var retry = reopened.beginFrame(connected, 0, "authorized-retry", null, guard);
                assertThat(retry.inFlightAttemptId()).isEqualTo("authorized-retry");
                assertThat(checks.get()).isEqualTo(2);
            }
        }
    }

    @Test
    void authorityRevokedWhileWaitingForAckLockRejectsFrameAndEosWithoutReceipt() throws Exception {
        String bucket = "media-stream-authority-" + UUID.randomUUID();
        createBucket(bucket);
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             var streams = new PostgresqlMediaStreamSessionStore();
             var executor = Executors.newSingleThreadExecutor();
             var blocker = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                     POSTGRES.getUsername(), POSTGRES.getPassword())) {
            blocker.setAutoCommit(false);
            for (boolean eos : new boolean[]{false, true}) {
                String id = UUID.randomUUID().toString();
                Instant now = Instant.now();
                var opened = streams.create(new StreamSession("tenant-guard", id, "owner", StreamKind.AUDIO,
                        "provider", StreamState.OPEN, -1, 0, 1024, 0, now.plusSeconds(90),
                        now, now, null, Map.of(), 1), TOKEN_HASH);
                var connected = streams.connect(opened, TOKEN_HASH, now.plusSeconds(90));
                var checks = new AtomicInteger();
                var allowed = new AtomicBoolean(true);
                Runnable guard = () -> {
                    checks.incrementAndGet();
                    if (!allowed.get()) throw new SecurityException("revoked during lock wait");
                };
                var first = streams.recordFrame(streams.beginFrame(connected, 0, "accepted"),
                        0, 16, false, "version-a", 30L, null, null, guard);
                assertThat(checks.get()).isEqualTo(1);
                var reserved = streams.beginFrame(first, 1, "in-progress");
                lockSessionRow(blocker, reserved);
                var ack = executor.submit(() -> streams.recordFrame(reserved, 1, 0, eos,
                        eos ? null : "version-a", eos ? null : 31L, null, null, guard));
                try {
                    awaitUpdateBlockedOnRowLock();
                    assertThat(checks.get()).as("a pre-lock check would miss the revocation").isEqualTo(1);
                    allowed.set(false);
                } finally {
                    blocker.commit();
                }
                assertThatThrownBy(() -> ack.get(10, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(SecurityException.class);
                assertThat(checks.get()).isEqualTo(2);
                assertThat(streams.find("tenant-guard", id)).contains(reserved);
                assertThat(streams.frameReceipt("tenant-guard", "owner", id, reserved.version(), 1)).isEmpty();
                var unknown = streams.markFrameOutcomeUnknown(reserved);
                assertThat(unknown.lastSequence()).isZero();
                assertThat(unknown.sourceCursor()).isEqualTo(30L);
                try (var reopened = new PostgresqlMediaStreamSessionStore()) {
                    assertThat(reopened.find("tenant-guard", id)).contains(unknown);
                    assertThat(reopened.frameReceipt("tenant-guard", "owner", id, unknown.version(), 1)
                            .orElseThrow().outcome()).isEqualTo(PostgresqlMediaStreamSessionStore.FrameOutcome.UNKNOWN);
                }
            }
        }
    }

    @Test
    void frameReservationBlockedOnRowLockUntilLeaseExpiryIsRejected() throws Exception {
        delayedFrameMutationIsRejectedAfterLeaseExpiry(false);
    }

    @Test
    void frameAcknowledgementBlockedOnRowLockUntilLeaseExpiryIsRejected() throws Exception {
        delayedFrameMutationIsRejectedAfterLeaseExpiry(true);
    }

    @Test
    void leaseRenewalBlockedOnRowLockUntilExpiryIsRejected() throws Exception {
        String bucket = "media-stream-renewal-expiry-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaStreamSessionStore streams = new PostgresqlMediaStreamSessionStore()) {
            Instant createdAt = Instant.now();
            Instant leaseExpiry = createdAt.plusSeconds(3);
            String sessionId = "stream-renewal-expiry-" + UUID.randomUUID();
            StreamSession opened = streams.create(new StreamSession(
                    "tenant-renewal-expiry", sessionId, "principal-renewal-expiry", StreamKind.AUDIO,
                    "provider-renewal-expiry", StreamState.OPEN, -1, 0, 1024, 0,
                    leaseExpiry, createdAt, createdAt, null, Map.of(), 1), TOKEN_HASH);
            StreamSession connected = streams.connect(opened, TOKEN_HASH, leaseExpiry);

            try (var blocker = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                    POSTGRES.getUsername(), POSTGRES.getPassword())) {
                blocker.setAutoCommit(false);
                lockSessionRow(blocker, connected);
                var executor = Executors.newSingleThreadExecutor();
                boolean blockerReleased = false;
                try {
                    var renewal = executor.submit(() -> streams.renewLease(
                            connected, TOKEN_HASH, 0, leaseExpiry.plusSeconds(30)));
                    awaitRenewalBlockedOnRowLock();
                    long remainingMillis = leaseExpiry.toEpochMilli() - Instant.now().toEpochMilli();
                    if (remainingMillis > 0) Thread.sleep(remainingMillis + 150);
                    blocker.commit();
                    blockerReleased = true;

                    assertThatThrownBy(() -> renewal.get(10, TimeUnit.SECONDS))
                            .isInstanceOf(ExecutionException.class)
                            .hasCauseInstanceOf(IllegalStateException.class)
                            .hasRootCauseMessage("Expired Media stream lease cannot be renewed");
                    assertThat(streams.find(connected.tenantId(), connected.sessionId())).contains(connected);
                } finally {
                    if (!blockerReleased) blocker.rollback();
                    executor.shutdownNow();
                    assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
                }
            }
        }
    }

    @Test
    void rejectsRolloverAndNegativeSequenceReservationsWithoutMutation() throws Exception {
        String bucket = "ms-seq-exhaustion-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaStreamSessionStore streams = new PostgresqlMediaStreamSessionStore()) {
            Instant createdAt = Instant.now();
            Instant leaseExpiresAt = createdAt.plusSeconds(60);
            String sessionId = "stream-sequence-exhaustion-" + UUID.randomUUID();
            StreamSession opened = streams.create(new StreamSession(
                    "tenant-sequence-exhaustion", sessionId, "principal-sequence-exhaustion", StreamKind.AUDIO,
                    "provider-sequence-exhaustion", StreamState.OPEN, Long.MAX_VALUE, 0, 1024, 0,
                    leaseExpiresAt, createdAt, createdAt, null, Map.of(), 1), TOKEN_HASH);
            StreamSession connected = streams.connect(opened, TOKEN_HASH, leaseExpiresAt);

            assertThatThrownBy(() -> streams.beginFrame(connected, Long.MIN_VALUE, "rollover-attempt"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("sequence is not contiguous");

            assertThat(streams.find(connected.tenantId(), connected.sessionId())).contains(connected);

            String negativeSessionId = "stream-negative-sequence-" + UUID.randomUUID();
            StreamSession ordinary = streams.create(new StreamSession(
                    "tenant-negative-sequence", negativeSessionId, "principal-negative-sequence", StreamKind.AUDIO,
                    "provider-negative-sequence", StreamState.OPEN, 0, 0, 1024, 0,
                    leaseExpiresAt, createdAt, createdAt, null, Map.of(), 1), TOKEN_HASH);
            StreamSession connectedOrdinary = streams.connect(ordinary, TOKEN_HASH, leaseExpiresAt);

            assertThatThrownBy(() -> streams.beginFrame(connectedOrdinary, -1, "negative-attempt"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("sequence is not contiguous");
            assertThat(streams.find(connectedOrdinary.tenantId(), connectedOrdinary.sessionId()))
                    .contains(connectedOrdinary);
        }
    }

    @Test
    void conflictingReceiptRollsBackCheckpointAndPreservesReservation() throws Exception {
        String bucket = "media-cas-" + UUID.randomUUID();
        createBucket(bucket);
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             var streams = new PostgresqlMediaStreamSessionStore();
             var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                     POSTGRES.getUsername(), POSTGRES.getPassword());
             var inject = connection.prepareStatement("""
                     INSERT INTO media_stream_frame_outcomes
                       (tenant_id, session_id, frame_sequence, attempt_id, outcome, session_version,
                        lease_expires_at, acknowledgement_revision)
                     VALUES ('tenant-cas', ?, 0, 'conflict', 'UNKNOWN', 99, 123, 99)
                     """)) {
            Instant now = Instant.now();
            String id = UUID.randomUUID().toString();
            var opened = streams.create(new StreamSession("tenant-cas", id, "owner", StreamKind.AUDIO,
                    "provider", StreamState.OPEN, -1, 0, 1024, 0, now.plusSeconds(60),
                    now, now, null, Map.of(), 1), TOKEN_HASH);
            var pending = streams.beginFrame(streams.connect(opened, TOKEN_HASH, now.plusSeconds(60)), 0, "attempt");
            inject.setString(1, id);
            inject.executeUpdate();
            assertThatThrownBy(() -> streams.recordFrame(pending, 0, 32, false))
                    .isInstanceOf(IllegalStateException.class).hasCauseInstanceOf(java.sql.SQLException.class);
            assertThat(streams.find("tenant-cas", id)).contains(pending);
            assertThat(streams.frameReceipt("tenant-cas", "owner", id, pending.version(), 0)).isEmpty();
        }
    }

    @Test
    void persistsCanonicalSourceRefAndSequenceStartAcrossFrameAndReconnect() throws Exception {
        String bucket = "media-stream-source-binding-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaStreamSessionStore streams = new PostgresqlMediaStreamSessionStore()) {
            Instant createdAt = Instant.now();
            String tenantId = "tenant-source-binding";
            String sessionId = "stream-source-binding-" + UUID.randomUUID();
            String sourceRef = "capture://microphone-7/source@v4";
            long sequenceStart = 7;
            StreamSession opened = streams.create(new StreamSession(
                    tenantId, sessionId, "principal-source-binding", StreamKind.AUDIO,
                    "provider-source-binding", StreamState.OPEN, sequenceStart - 1, 0, 1024, 0,
                    createdAt.plusSeconds(120), createdAt, createdAt, null, Map.of(), 1,
                    "", 0, StreamFinality.NONE,
                    null, "", null, null, null, "microphone-clock-v4", sourceRef, sequenceStart), TOKEN_HASH);

            assertThat(opened.sourceRef()).isEqualTo(sourceRef);
            assertThat(opened.sequenceStart()).isEqualTo(sequenceStart);
            StreamSession connected = streams.connect(opened, TOKEN_HASH, Instant.now().plusSeconds(60));
            assertThatThrownBy(() -> streams.beginFrame(connected, sequenceStart - 1, "pre-start"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("not contiguous");
            StreamSession pending = streams.beginFrame(connected, sequenceStart, "first-bound-frame");
            assertThatThrownBy(() -> streams.recordFrame(pending, sequenceStart, 64, false))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Source-bound Media stream frame requires its initial source position");
            assertThat(streams.find(tenantId, sessionId)).contains(pending);
            StreamSession accepted = streams.recordFrame(
                    pending, sequenceStart, 64, false, "microphone-audio@v4", 0L);
            StreamSession reconnected = streams.connect(accepted, TOKEN_HASH, Instant.now().plusSeconds(60));

            try (PostgresqlMediaStreamSessionStore restarted = new PostgresqlMediaStreamSessionStore()) {
                StreamSession readback = restarted.find(tenantId, sessionId).orElseThrow();
                assertThat(readback).isEqualTo(reconnected);
                assertThat(readback.sourceRef()).isEqualTo(sourceRef);
                assertThat(readback.sequenceStart()).isEqualTo(sequenceStart);
                assertThat(readback.lastSequence()).isEqualTo(sequenceStart);
                assertThat(readback.clockDomainRef()).isEqualTo("microphone-clock-v4");
                assertThat(readback.sourceVersion()).isEqualTo("microphone-audio@v4");
                assertThat(readback.sourceCursor()).isEqualTo(0L);
            }
        }
    }

    @Test
    void mismatchedKnownSourceClockCannotCommitTheReservedFrame() throws Exception {
        String bucket = "media-stream-clock-mismatch-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        Instant createdAt = Instant.now();
        String tenantId = "tenant-stream-clock-mismatch";
        String sessionId = "stream-clock-mismatch-" + UUID.randomUUID();
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaStreamSessionStore streams = new PostgresqlMediaStreamSessionStore()) {
            StreamSession opened = streams.create(new StreamSession(
                    tenantId, sessionId, "principal-stream-clock-mismatch", StreamKind.VIDEO,
                    "provider-stream-clock-mismatch", StreamState.OPEN, -1, 0, 1024, 0,
                    createdAt.plusSeconds(120), createdAt, createdAt, null, Map.of(), 1,
                    "", 0, StreamFinality.NONE, null, "", null, null, null,
                    "camera-clock-v5", "capture://camera-15/stream@v5", 0), TOKEN_HASH);
            StreamSession connected = streams.connect(opened, TOKEN_HASH, createdAt.plusSeconds(60));
            StreamSession pending = streams.beginFrame(connected, 0, "camera-frame-attempt-v1");

            assertThatThrownBy(() -> streams.recordFrame(
                    pending, 0, 64, false, "camera-video@v5", 0L,
                    SourcePresentationTime.known(10, 1, 30, "camera-clock-v4")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Source presentation-time clockId does not match the session clockDomainRef");

            assertThat(streams.find(tenantId, sessionId)).contains(pending);
            assertThat(pending.lastSequence()).isEqualTo(-1);
            assertThat(pending.sourceVersion()).isNull();
            assertThat(pending.sourceCursor()).isNull();
            assertThat(pending.sourcePresentationTime()).isNull();
        }
    }

    @Test
    void resumedCaptureRequiresEverySourceFingerprintAcrossFetchPages() throws Exception {
        String bucket = "media-prefix-" + UUID.randomUUID();
        createBucket(bucket);
        String tenant = "tenant-prefix";
        String id = "prefix-" + UUID.randomUUID();
        Instant now = Instant.now();
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             var store = new PostgresqlMediaStreamSessionStore()) {
            var opened = store.create(new StreamSession(tenant, id, "owner", StreamKind.AUDIO, "provider",
                    StreamState.OPEN, 6, 0, 1024, 0, now.plusSeconds(120), now, now, null, Map.of(), 1,
                    "", 0, StreamFinality.NONE, null, "", null, null, null, "audio.clock",
                    "capture://microphone-7/source@v4", 7), TOKEN_HASH);
            var head = store.connect(opened, TOKEN_HASH, now.plusSeconds(120));
            java.util.function.LongFunction<com.ghatana.media.runtime.MediaRuntimeContracts.CaptureFrameProof> index =
                    seq -> new com.ghatana.media.runtime.MediaRuntimeContracts.CaptureFrameProof("%064x".formatted(seq), null);
            for (long sequence = 7; sequence <= 136; sequence++) {
                var attempt = store.beginFrame(head, sequence, "attempt-" + sequence);
                head = store.recordCaptureFrame(attempt, sequence, 16, "source-v4", sequence + 200, null, null,
                        index.apply(sequence).fingerprint(), () -> { });
            }
            try (var recovered = new PostgresqlMediaStreamSessionStore();
                 var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
                var resumed = recovered.connect(head, TOKEN_HASH, now.plusSeconds(120));
                assertThat(recovered.matchesCaptureHistory(head, index)).isFalse();
                assertThat(recovered.matchesCaptureHistory(resumed, index)).isTrue();
                assertThat(recovered.matchesCaptureHistory(resumed, seq -> index.apply(seq == 7 ? 8 : seq))).isFalse();
                for (String mutation : java.util.List.of("UPDATE media_stream_frame_outcomes SET attempt_id='attempt-7'",
                        "UPDATE media_stream_frame_outcomes SET capture_fingerprint=NULL",
                        "UPDATE media_stream_frame_outcomes SET source_cursor=337",
                        "DELETE FROM media_stream_frame_outcomes")) {
                    db.setAutoCommit(false);
                    try (var change = db.prepareStatement(mutation + " WHERE tenant_id=? AND session_id=? AND frame_sequence=8")) {
                        change.setString(1, tenant);
                        change.setString(2, id);
                        assertThat(change.executeUpdate()).isOne();
                        db.commit();
                    }
                    assertThat(recovered.matchesCaptureHistory(resumed, index)).isFalse();
                    if (!mutation.startsWith("DELETE")) {
                        try (var repair = db.prepareStatement("UPDATE media_stream_frame_outcomes SET attempt_id='attempt-8',"
                                + " capture_fingerprint=?,source_cursor=208 WHERE tenant_id=? AND session_id=? AND frame_sequence=8")) {
                            repair.setString(1, index.apply(8).fingerprint());
                            repair.setString(2, tenant);
                            repair.setString(3, id);
                            assertThat(repair.executeUpdate()).isOne();
                            db.commit();
                        }
                        assertThat(recovered.matchesCaptureHistory(resumed, index)).isTrue();
                    }
                }
                assertThat(recovered.find(tenant, id)).contains(resumed);
            }
        }
    }

    @Test
    void readsOnlyCompleteSourceRangesAtTheExactOwnedSessionVersion() throws Exception {
        String bucket = "media-stream-range-" + UUID.randomUUID();
        createBucket(bucket);
        String tenant = "tenant-range";
        String id = "stream-range-" + UUID.randomUUID();
        Instant now = Instant.now();
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             var store = new PostgresqlMediaStreamSessionStore()) {
            var opened = store.create(new StreamSession(tenant, id, "owner", StreamKind.AUDIO, "provider",
                    StreamState.OPEN, 6, 0, 1024, 0, now.plusSeconds(120), now, now, null, Map.of(), 1,
                    "", 0, StreamFinality.NONE, null, "", null, null, null, "audio.clock",
                    "capture://microphone-7/source@v4", 7), TOKEN_HASH);
            var head = store.connect(opened, TOKEN_HASH, now.plusSeconds(120));
            for (long sequence = 7; sequence <= 9; sequence++) {
                var attempt = store.beginFrame(head, sequence, "attempt-" + sequence);
                head = store.recordFrame(attempt, sequence, 16, false, "source-v4", sequence + 200);
                if (sequence == 7) head = store.connect(head, TOKEN_HASH, now.plusSeconds(120));
            }
            var pending = store.beginFrame(head, 10, "end");
            assertThat(store.acknowledgedFrameRange(tenant, "owner", id, pending.version(), 7, 10)).isEmpty();
            long version = store.recordFrame(pending, 10, 0, true).version();
            try (var recovered = new PostgresqlMediaStreamSessionStore()) {
                var full = recovered.acknowledgedFrameRange(tenant, "owner", id, version, 7, 10).orElseThrow();
                assertThat(full).extracting(PostgresqlMediaStreamSessionStore.FrameReceipt::sequence)
                        .containsExactly(7L, 8L, 9L, 10L);
                assertThat(full.getLast().outcome()).isEqualTo(PostgresqlMediaStreamSessionStore.FrameOutcome.EOS);
                assertThat(recovered.acknowledgedFrameRange(tenant, "owner", id, version, 8, 9))
                        .contains(full.subList(1, 3));
                assertThat(recovered.acknowledgedFrameRange(tenant, "other", id, version, 7, 10)).isEmpty();
                assertThat(recovered.acknowledgedFrameRange("other", "owner", id, version, 7, 10)).isEmpty();
                assertThat(recovered.acknowledgedFrameRange(tenant, "owner", id, version - 1, 7, 9)).isEmpty();
                assertThat(recovered.acknowledgedFrameRange(tenant, "owner", id, version, 6, 9)).isEmpty();
                assertThat(recovered.acknowledgedFrameRange(tenant, "owner", id, version, 8, 11)).isEmpty();
                assertThatThrownBy(() -> recovered.acknowledgedFrameRange(tenant, "owner", id, version, 9, 8))
                        .isInstanceOf(IllegalArgumentException.class);
                assertThatThrownBy(() -> recovered.acknowledgedFrameRange(tenant, "owner", id, version, 0, Long.MAX_VALUE))
                        .isInstanceOf(IllegalArgumentException.class);
                // Emulate a damaged or incomplete restored ledger. No prefix may masquerade as a full range.
                try (var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
                    try (var change = db.prepareStatement("UPDATE media_stream_frame_outcomes SET attempt_id=? "
                            + "WHERE tenant_id=? AND session_id=? AND frame_sequence=8")) {
                        change.setString(1, "attempt-7");
                        change.setString(2, tenant);
                        change.setString(3, id);
                        assertThat(change.executeUpdate()).isOne();
                        // Even a requested subset must reject an attempt reused outside that subset.
                        assertThat(recovered.acknowledgedFrameRange(tenant, "owner", id, version, 7, 7)).isEmpty();
                        assertThat(recovered.acknowledgedFrameRange(tenant, "owner", id, version, 8, 8)).isEmpty();
                        change.setString(1, "attempt-8");
                        assertThat(change.executeUpdate()).isOne();
                        assertThat(recovered.acknowledgedFrameRange(tenant, "owner", id, version, 7, 10)).isPresent();
                    }
                    for (String mutation : java.util.List.of("UPDATE media_stream_frame_outcomes SET source_cursor=209",
                            "DELETE FROM media_stream_frame_outcomes")) {
                        try (var change = db.prepareStatement(mutation + " WHERE tenant_id=? AND session_id=? AND frame_sequence=8")) {
                            change.setString(1, tenant);
                            change.setString(2, id);
                            assertThat(change.executeUpdate()).isEqualTo(1);
                        }
                        assertThat(recovered.acknowledgedFrameRange(tenant, "owner", id, version, 7, 10)).isEmpty();
                    }
                }
            }
        }
    }

    @Test
    void persistsInterleavedMultimodalModalityAndAudioPtsClearAcrossStoreReconstruction() throws Exception {
        String bucket = "media-mm-modality-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        String tenantId = "tenant-multimodal-modality";
        String sessionId = "stream-multimodal-modality-" + UUID.randomUUID();
        String sourceRef = "capture://camera-12/shared-source@v3";
        Instant createdAt = Instant.now();

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaStreamSessionStore streams = new PostgresqlMediaStreamSessionStore()) {
            assertThat(streams.supportsPerFrameModalityCheckpoint()).isTrue();
            StreamSession opened = streams.create(new StreamSession(
                    tenantId, sessionId, "principal-multimodal-modality", StreamKind.MULTIMODAL,
                    "provider-multimodal-modality", StreamState.OPEN, -1, 0, 4096, 0,
                    createdAt.plusSeconds(120), createdAt, createdAt, null, Map.of(), 1,
                    "", 0, StreamFinality.NONE, null, "", null, null, null,
                    "camera.clock.v3", sourceRef, 0), TOKEN_HASH);
            StreamSession connected = streams.connect(opened, TOKEN_HASH, createdAt.plusSeconds(120));

            assertThatThrownBy(() -> streams.beginFrame(connected, 0, "missing-modality"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Source-bound MULTIMODAL frames require an exact modality");
            StreamSession videoPending = streams.beginFrame(
                    connected, 0, "video-frame-0", StreamFrameModality.VIDEO);
            assertThat(videoPending.inFlightFrameModality()).isEqualTo(StreamFrameModality.VIDEO);
            StreamSession videoAck = streams.recordFrame(
                    videoPending, 0, 256, false, "camera-source@v3", 0L,
                    SourcePresentationTime.known(42, 1, 30, "camera.clock.v3"), StreamFrameModality.VIDEO);
            assertThat(videoAck.lastFrameModality()).isEqualTo(StreamFrameModality.VIDEO);
            assertThat(videoAck.sourcePresentationTime())
                    .isEqualTo(SourcePresentationTime.known(42, 1, 30, "camera.clock.v3"));

            StreamSession audioPending = streams.beginFrame(
                    videoAck, 1, "audio-frame-1", StreamFrameModality.AUDIO);
            assertThatThrownBy(() -> streams.recordFrame(
                    audioPending, 1, 128, false, "camera-source@v3", 1L,
                    null, StreamFrameModality.VIDEO))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Acknowledged modality does not match its durable reservation");
            StreamSession audioAck = streams.recordFrame(
                    audioPending, 1, 128, false, "camera-source@v3", 1L,
                    null, StreamFrameModality.AUDIO);
            assertThat(audioAck.lastSequence()).isEqualTo(1);
            assertThat(audioAck.sourceVersion()).isEqualTo("camera-source@v3");
            assertThat(audioAck.sourceCursor()).isEqualTo(1L);
            assertThat(audioAck.lastFrameModality()).isEqualTo(StreamFrameModality.AUDIO);
            assertThat(audioAck.sourcePresentationTime()).isNull();

            StreamSession videoUnknownPending = streams.beginFrame(
                    audioAck, 2, "video-unknown-2", StreamFrameModality.VIDEO);
            String principal = connected.principalId();
            assertThat(streams.frameReceipt(tenantId, principal, sessionId, videoUnknownPending.version(), 2)).isEmpty();
            StreamSession unknown = streams.markFrameOutcomeUnknown(videoUnknownPending);
            assertThat(unknown.inFlightFrameModality()).isEqualTo(StreamFrameModality.VIDEO);

            try (PostgresqlMediaStreamSessionStore restarted = new PostgresqlMediaStreamSessionStore()) {
                assertThat(restarted.find(tenantId, sessionId)).contains(unknown);
                long version = unknown.version();
                var video = restarted.frameReceipt(tenantId, principal, sessionId, version, 0).orElseThrow();
                assertThat(video.attemptId()).isEqualTo("video-frame-0");
                assertThat(video.outcome()).isEqualTo(PostgresqlMediaStreamSessionStore.FrameOutcome.ACK);
                assertThat(video.presentationTime()).isEqualTo(videoAck.sourcePresentationTime());
                assertThat(video.sessionVersion()).isEqualTo(videoAck.version());
                assertThat(video.acknowledgementRevision()).isEqualTo(videoAck.acknowledgementRevision());
                assertThat(video.leaseExpiresAt()).isEqualTo(videoAck.leaseExpiresAt());
                var audio = restarted.frameReceipt(tenantId, principal, sessionId, version, 1).orElseThrow();
                assertThat(audio.modality()).isEqualTo(StreamFrameModality.AUDIO);
                assertThat(audio.sourceCursor()).isEqualTo(1L);
                assertThat(audio.presentationTime()).isNull();
                assertThat(restarted.acknowledgedFrameRange(tenantId, principal, sessionId, version, 0, 1))
                        .contains(java.util.List.of(video, audio));
                assertThat(restarted.acknowledgedFrameRange(tenantId, principal, sessionId, version, 0, 2)).isEmpty();
                var failed = restarted.frameReceipt(tenantId, principal, sessionId, version, 2).orElseThrow();
                assertThat(failed.outcome()).isEqualTo(PostgresqlMediaStreamSessionStore.FrameOutcome.UNKNOWN);
                assertThat(failed.sourceCursor()).isNull();
                assertThat(failed.sourceVersion()).isNull();
                assertThat(restarted.frameReceipt(tenantId, "foreign", sessionId, version, 0)).isEmpty();
                assertThat(restarted.frameReceipt("foreign", principal, sessionId, version, 0)).isEmpty();
                assertThat(restarted.frameReceipt(tenantId, principal, sessionId, version - 1, 0)).isEmpty();
                assertThat(restarted.find(tenantId, sessionId).orElseThrow().inFlightFrameModality())
                        .isEqualTo(StreamFrameModality.VIDEO);
                assertThat(restarted.find(tenantId, sessionId).orElseThrow().lastFrameModality())
                        .isEqualTo(StreamFrameModality.AUDIO);
            }
        }
    }

    @Test
    void reservationAndAcknowledgmentUseDatabaseTimeAfterTheRowLock() throws Exception {
        String bucket = "media-stream-frame-clock-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaStreamSessionStore streams = new PostgresqlMediaStreamSessionStore()) {
            Instant createdAt = Instant.now();
            Instant leaseExpiry = createdAt.plusSeconds(60);
            String sessionId = "stream-frame-clock-" + UUID.randomUUID();
            StreamSession opened = streams.create(new StreamSession(
                    "tenant-frame-clock", sessionId, "principal-frame-clock", StreamKind.AUDIO,
                    "provider-frame-clock", StreamState.OPEN, -1, 0, 1024, 0,
                    leaseExpiry, createdAt, createdAt, null, Map.of(), 1), TOKEN_HASH);
            StreamSession connected = streams.connect(opened, TOKEN_HASH, leaseExpiry);
            StreamSession reserved = mutateFrameAfterLock(streams, connected, false);
            StreamSession acknowledged = mutateFrameAfterLock(streams, reserved, true);
            assertThat(acknowledged.lastSequence()).isZero();
            assertThat(acknowledged.acknowledgementRevision()).isEqualTo(connected.acknowledgementRevision() + 1);
            assertThat(acknowledged.inFlightSequence()).isNull();
        }
    }

    private static StreamSession mutateFrameAfterLock(
            PostgresqlMediaStreamSessionStore streams, StreamSession expected, boolean acknowledge) throws Exception {
        try (var blocker = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword());
             var executor = Executors.newSingleThreadExecutor()) {
            blocker.setAutoCommit(false);
            lockSessionRow(blocker, expected);
            boolean blockerReleased = false;
            try {
                var pending = executor.submit(() -> acknowledge
                        ? streams.recordFrame(expected, 0, 0, false)
                        : streams.beginFrame(expected, 0, "attempt-frame-clock"));
                awaitUpdateBlockedOnRowLock();
                // Separate the database sample from any timestamp captured before the lock wait.
                Thread.sleep(30);
                Instant lowerBound;
                try (var statement = blocker.prepareStatement("SELECT clock_timestamp()");
                     var row = statement.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    lowerBound = row.getTimestamp(1).toInstant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
                }
                blocker.commit();
                blockerReleased = true;
                StreamSession committed = pending.get(10, TimeUnit.SECONDS);
                assertThat(committed.updatedAt()).isAfterOrEqualTo(lowerBound);
                assertThat(streams.find(expected.tenantId(), expected.sessionId())).contains(committed);
                return committed;
            } finally {
                if (!blockerReleased) blocker.rollback();
            }
        }
    }

    private static void delayedFrameMutationIsRejectedAfterLeaseExpiry(boolean acknowledge) throws Exception {
        String bucket = "media-stream-frame-expiry-" + UUID.randomUUID().toString().replace("-", "");
        createBucket(bucket);
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaStreamSessionStore streams = new PostgresqlMediaStreamSessionStore()) {
            Instant createdAt = Instant.now();
            Instant leaseExpiry = createdAt.plusSeconds(3);
            String sessionId = "stream-frame-expiry-" + UUID.randomUUID();
            StreamSession opened = streams.create(new StreamSession(
                    "tenant-frame-expiry", sessionId, "principal-frame-expiry", StreamKind.AUDIO,
                    "provider-frame-expiry", StreamState.OPEN, -1, 0, 1024, 0,
                    leaseExpiry, createdAt, createdAt, null, Map.of(), 1), TOKEN_HASH);
            StreamSession connected = streams.connect(opened, TOKEN_HASH, leaseExpiry);
            StreamSession mutationBase = acknowledge
                    ? streams.beginFrame(connected, 0, "attempt-frame-expiry")
                    : connected;

            try (var blocker = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                    POSTGRES.getUsername(), POSTGRES.getPassword())) {
                blocker.setAutoCommit(false);
                lockSessionRow(blocker, connected);
                var executor = Executors.newSingleThreadExecutor();
                boolean blockerReleased = false;
                try {
                    var reservation = executor.submit(() -> acknowledge
                            ? streams.recordFrame(mutationBase, 0, 0, false)
                            : streams.beginFrame(mutationBase, 0, "attempt-frame-expiry"));
                    awaitUpdateBlockedOnRowLock();
                    long remainingMillis = leaseExpiry.toEpochMilli() - Instant.now().toEpochMilli();
                    if (remainingMillis > 0) Thread.sleep(remainingMillis + 150);
                    blocker.commit();
                    blockerReleased = true;

                    assertThatThrownBy(() -> reservation.get(10, TimeUnit.SECONDS))
                            .isInstanceOf(ExecutionException.class)
                            .hasCauseInstanceOf(IllegalStateException.class);
                    assertThat(streams.find(connected.tenantId(), connected.sessionId()))
                            .contains(mutationBase);
                    if (acknowledge) {
                        assertOnlyExactReservationCanBecomeUnknown(streams, mutationBase);
                    }
                } finally {
                    if (!blockerReleased) blocker.rollback();
                    executor.shutdownNow();
                    assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
                }
            }
        }
    }

    private static void assertOnlyExactReservationCanBecomeUnknown(
            PostgresqlMediaStreamSessionStore streams, StreamSession reserved) {
        StreamSession crossed = new StreamSession(reserved.tenantId(), reserved.sessionId(), reserved.principalId(),
                reserved.streamKind(), reserved.providerId(), reserved.state(), reserved.lastSequence(),
                reserved.bufferedBytes(), reserved.maximumBufferedBytes(), reserved.reconnectCount(),
                reserved.leaseExpiresAt(), reserved.createdAt(), reserved.updatedAt(), reserved.closedAt(),
                reserved.metadata(), reserved.version(), reserved.sequenceTokenHash(), reserved.acknowledgementRevision(),
                reserved.finality(), reserved.inFlightSequence(), "different-provider-attempt", reserved.sourceVersion(),
                reserved.sourceCursor(), reserved.sourcePresentationTime(), reserved.clockDomainRef(),
                reserved.sourceRef(), reserved.sequenceStart());
        assertThatThrownBy(() -> streams.transition(crossed, StreamState.DRAINING))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("version or ownership changed");
        assertThat(streams.find(reserved.tenantId(), reserved.sessionId())).contains(reserved);
        assertThatThrownBy(() -> streams.markFrameOutcomeUnknown(crossed))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("version or ownership changed");
        assertThat(streams.find(reserved.tenantId(), reserved.sessionId())).contains(reserved);

        StreamSession unknown = streams.markFrameOutcomeUnknown(reserved);
        assertThat(unknown.finality()).isEqualTo(StreamFinality.UNKNOWN);
        assertThat(unknown.inFlightSequence()).isEqualTo(reserved.inFlightSequence());
        assertThat(unknown.inFlightAttemptId()).isEqualTo(reserved.inFlightAttemptId());
        assertThat(unknown.lastSequence()).isEqualTo(reserved.lastSequence());
        assertThat(unknown.updatedAt()).isAfter(reserved.leaseExpiresAt());
        assertThat(streams.find(reserved.tenantId(), reserved.sessionId())).contains(unknown);
    }

    private static void lockSessionRow(java.sql.Connection connection, StreamSession session) throws Exception {
        try (var query = connection.prepareStatement(
                "SELECT session_id FROM media_stream_sessions WHERE tenant_id=? AND session_id=? FOR UPDATE")) {
            query.setString(1, session.tenantId());
            query.setString(2, session.sessionId());
            try (var rows = query.executeQuery()) { assertThat(rows.next()).isTrue(); }
        }
    }

    private static void awaitUpdateBlockedOnRowLock() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            try (var observer = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                    POSTGRES.getUsername(), POSTGRES.getPassword());
                 var query = observer.prepareStatement("""
                         SELECT count(*) FROM pg_stat_activity
                         WHERE datname=current_database() AND state='active' AND wait_event_type='Lock'
                           AND query LIKE 'SELECT principal_id,stream_kind,provider_id,state,connection_token_hash,lease_expires_at,%'
                         """);
                 var rows = query.executeQuery()) {
                rows.next();
                if (rows.getLong(1) > 0) return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Frame reservation did not block on the held session row lock");
    }

    private static void awaitRenewalBlockedOnRowLock() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            try (var observer = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                    POSTGRES.getUsername(), POSTGRES.getPassword());
                 var query = observer.prepareStatement("""
                         SELECT count(*) FROM pg_stat_activity
                         WHERE datname=current_database() AND state='active' AND wait_event_type='Lock'
                           AND (query LIKE 'SELECT principal_id,stream_kind,provider_id,state,connection_token_hash,lease_expires_at,%'
                             OR query LIKE 'UPDATE media_stream_sessions SET lease_expires_at,%'
                             OR query LIKE 'UPDATE media_stream_sessions SET state=?,lease_expires_at,%')
                         """);
                 var rows = query.executeQuery()) {
                rows.next();
                if (rows.getLong(1) > 0) return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Lease renewal did not block on the held session row lock");
    }

    private static void createBucket(String bucket) {
        try (S3Client client = S3Client.builder()
                .endpointOverride(LOCALSTACK.getEndpointOverride(S3))
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
    }

    private static Map<String, String> environment(String bucket) {
        Map<String, String> env = new HashMap<>();
        env.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        env.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        env.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        env.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_STREAM_FRAME_EXPIRY_DB_PASSWORD");
        env.put("MEDIA_STREAM_FRAME_EXPIRY_DB_PASSWORD", POSTGRES.getPassword());
        env.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        env.put("MEDIA_S3_BUCKET", bucket);
        env.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        env.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpointOverride(S3).toString());
        env.put("MEDIA_S3_PATH_STYLE", "true");
        env.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_STREAM_FRAME_EXPIRY_ACCESS");
        env.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_STREAM_FRAME_EXPIRY_SECRET");
        env.put("MEDIA_STREAM_FRAME_EXPIRY_ACCESS", LOCALSTACK.getAccessKey());
        env.put("MEDIA_STREAM_FRAME_EXPIRY_SECRET", LOCALSTACK.getSecretKey());
        return env;
    }

    private static MediaLifecycleEventIntent streamOpenedIntent(StreamSession session) {
        return new MediaLifecycleEventIntent(
                "media:media.stream.opened:" + session.sessionId() + ":" + session.version(),
                "media.stream.opened", MediaLifecycleEventIntent.EVENT_VERSION, session.tenantId(), session.principalId(),
                "correlation-stream-open", "", "stream-session", session.sessionId(), session.version(),
                session.createdAt(), "RESTRICTED", Map.of(
                        "streamSessionId", session.sessionId(),
                        "streamKind", session.streamKind().name(),
                        "streamState", StreamState.OPEN.name()));
    }

    private static void seedOutboxIntent(MediaLifecycleEventIntent intent) throws Exception {
        try (var connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var insert = connection.prepareStatement(
                     "INSERT INTO media_processing_lifecycle_outbox "
                             + "(event_id,tenant_id,aggregate_type,aggregate_id,aggregate_version,event_type,"
                             + "payload_json,classification,created_at,published_at,attempts,last_error) "
                             + "VALUES (?,?,?,?,?,?,?,?,?,NULL,0,NULL)")) {
            insert.setString(1, intent.eventId());
            insert.setString(2, intent.tenantId());
            insert.setString(3, intent.aggregateType());
            insert.setString(4, intent.aggregateId());
            insert.setLong(5, intent.aggregateVersion());
            insert.setString(6, intent.eventType());
            insert.setString(7, JSON.writeValueAsString(intent.toPayload()));
            insert.setString(8, intent.dataClassification());
            insert.setLong(9, intent.occurredAt().toEpochMilli());
            insert.executeUpdate();
        }
    }

    private static Map<String, Object> readOutboxPayload(String eventId) throws Exception {
        try (var connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = connection.prepareStatement(
                     "SELECT payload_json FROM media_processing_lifecycle_outbox WHERE event_id=?")) {
            query.setString(1, eventId);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return JSON.readValue(row.getString(1), new TypeReference<>() { });
            }
        }
    }

    private static Map<String, Object> normalizedPayload(Map<String, Object> payload) throws Exception {
        return JSON.readValue(JSON.writeValueAsString(payload), new TypeReference<>() { });
    }

    private static Long readOutboxTimestamp(String eventId) throws Exception {
        try (var connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = connection.prepareStatement(
                     "SELECT created_at FROM media_processing_lifecycle_outbox WHERE event_id=?")) {
            query.setString(1, eventId);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getLong(1);
            }
        }
    }

    private static Long readOutboxPublishedAt(String eventId) throws Exception {
        try (var connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = connection.prepareStatement(
                     "SELECT published_at FROM media_processing_lifecycle_outbox WHERE event_id=?")) {
            query.setString(1, eventId);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                long value = row.getLong(1);
                return row.wasNull() ? null : value;
            }
        }
    }

    private static long countOutbox(String eventId) throws Exception {
        try (var connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_processing_lifecycle_outbox WHERE event_id=?")) {
            query.setString(1, eventId);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getLong(1);
            }
        }
    }
}
