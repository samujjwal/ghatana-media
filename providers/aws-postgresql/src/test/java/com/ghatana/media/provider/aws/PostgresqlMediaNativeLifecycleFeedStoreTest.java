package com.ghatana.media.provider.aws;

import com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleEventConsumer;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Failure;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedException;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.ghatana.media.runtime.MediaPublicLifecycleEvent;
import com.ghatana.messaging.EventEnvelope;
import com.ghatana.messaging.SimpleEventId;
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

import java.time.Instant;
import java.sql.DriverManager;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** PostgreSQL coverage for local native feed position, signed receipt ACK and principal checkpoint behavior. */
@Testcontainers(disabledWithoutDocker = true)
class PostgresqlMediaNativeLifecycleFeedStoreTest {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void streamCloseIntentReusesPersistedOpenOwnerAndCorrelationAtomically() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-native-stream-close-" + suffix;
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        String tenant = "stream-close-tenant-" + suffix;
        String principal = "stream-close-principal-" + suffix;
        String sessionId = "stream-close-session-" + suffix;
        String correlationId = "stream-open-correlation-" + suffix;
        Instant now = Instant.parse("2026-11-27T00:00:00Z");
        StreamSession opening = new StreamSession(tenant, sessionId, principal, StreamKind.AUDIO, "local",
                StreamState.OPEN, -1, 0, 1024, 0, now.plusSeconds(60), now, now, null, Map.of(), 1,
                "", 0, StreamFinality.NONE, null, "", null, null, null, null, null, 0);
        MediaLifecycleEventIntent opened = new MediaLifecycleEventIntent(
                "media:media.stream.opened:" + sessionId + ":1", "media.stream.opened",
                MediaLifecycleEventIntent.EVENT_VERSION, tenant, principal, correlationId, "",
                "stream-session", sessionId, 1, now, "INTERNAL",
                Map.of("streamSessionId", sessionId, "streamKind", "AUDIO", "streamState", "OPEN"));

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaStreamSessionStore store = new PostgresqlMediaStreamSessionStore()) {
            StreamSession persistedOpen = store.createWithLifecycleIntent(
                    opening, "a".repeat(64), opened, workspaceForTenant(tenant));
            StreamSession closed = store.closeWithLifecycleIntent(persistedOpen);
            assertThat(closed.state()).isEqualTo(StreamState.CLOSED);
            assertThat(closed.version()).isEqualTo(2);
            assertThat(closed.lastSequence()).isEqualTo(-1);

            try (var connection = DriverManager.getConnection(
                         POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var query = connection.prepareStatement(
                         "SELECT payload_json FROM media_processing_lifecycle_outbox WHERE tenant_id=? "
                                 + "AND event_type='media.stream.closed'")) {
                query.setString(1, tenant);
                try (var rows = query.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    @SuppressWarnings("unchecked") Map<String, Object> event =
                            tools.jackson.databind.json.JsonMapper.builder().build()
                                    .readValue(rows.getString(1), Map.class);
                    assertThat(event).containsEntry("principalRef", principal)
                            .containsEntry("correlationId", correlationId)
                            .containsEntry("causationId", opened.eventId())
                            .containsEntry("aggregateVersion", 2);
                    assertThat(Instant.parse((String) event.get("occurredAt"))).isEqualTo(closed.updatedAt());
                    assertThat(event.get("payload")).isEqualTo(Map.of(
                            "streamSessionId", sessionId,
                            "lastAcceptedSequence", -1,
                            "streamState", "CLOSED"));
                    assertThat(rows.next()).isFalse();
                }
            }
        }
    }

    @Test
    void persistedStreamOpenIntentIsPulledAfterNativeFeedStoreReconstruction() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-native-stream-open-feed-" + suffix;
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        String tenant = "stream-open-feed-tenant-" + suffix;
        String principal = "stream-open-feed-principal-" + suffix;
        String sessionId = "stream-open-feed-session-" + suffix;
        String correlationId = "stream-open-feed-correlation-" + suffix;
        Instant now = Instant.now();
        StreamSession opening = new StreamSession(tenant, sessionId, principal, StreamKind.AUDIO, "local",
                StreamState.OPEN, -1, 0, 1024, 0, now.plusSeconds(60), now, now, null, Map.of(), 1,
                "", 0, StreamFinality.NONE, null, "", null, null, null, null, null, 0);
        MediaLifecycleEventIntent opened = new MediaLifecycleEventIntent(
                "media:media.stream.opened:" + sessionId + ":1", "media.stream.opened",
                MediaLifecycleEventIntent.EVENT_VERSION, tenant, principal, correlationId, "",
                "stream-session", sessionId, 1, now, "INTERNAL",
                Map.of("streamSessionId", sessionId, "streamKind", "AUDIO", "streamState", "OPEN"));
        var scope = testScope(tenant, principal, workspaceForTenant(tenant));

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment)) {
            MediaAwsPostgresqlRuntimeState lifecycleKeeper = MediaAwsPostgresqlRuntimeState.acquire();
            try {
                try (PostgresqlMediaStreamSessionStore streams = new PostgresqlMediaStreamSessionStore()) {
                    StreamSession persisted = streams.createWithLifecycleIntent(
                            opening, "a".repeat(64), opened, workspaceForTenant(tenant));
                    assertThat(persisted.sessionId()).isEqualTo(sessionId);
                    assertThat(persisted.state()).isEqualTo(StreamState.OPEN);
                }

                try (MediaNativeLifecycleFeedContracts.Store feed =
                             operationScoped(new PostgresqlMediaNativeLifecycleStoreFactory().create(environment))) {
                    var page = feed.pull(scope, 10, "");
                    assertThat(page.records()).hasSize(1);
                    assertThat(page.deliveryReceipt()).isNotBlank();
                    var record = page.records().getFirst();
                    var event = record.record().event();
                    assertThat(record.nativePosition()).isEqualTo(1);
                    assertThat(record.record().recordVersion()).isEqualTo(1);
                    assertThat(event.eventType().wireName()).isEqualTo("media.stream.opened");
                    assertThat(event.aggregateType()).isEqualTo("stream");
                    assertThat(event.aggregateRef()).isEqualTo(record.record().data().get("streamSessionId"));
                    assertThat(record.record().data()).containsEntry("streamKind", "AUDIO")
                            .containsEntry("streamState", "OPEN")
                            .doesNotContainValue(sessionId);
                    assertThat(record.record().toString()).doesNotContain(tenant, principal, sessionId);
                }
            } finally {
                lifecycleKeeper.release();
            }
        }
    }

    @Test
    void persistedStreamOpenAndCloseIntentsArePulledAfterNativeFeedStoreReconstruction() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-native-open-close-" + suffix;
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        String tenant = "stream-open-close-feed-tenant-" + suffix;
        String principal = "stream-open-close-feed-principal-" + suffix;
        String sessionId = "stream-open-close-feed-session-" + suffix;
        String correlationId = "stream-open-close-feed-correlation-" + suffix;
        Instant now = Instant.now();
        StreamSession opening = new StreamSession(tenant, sessionId, principal, StreamKind.AUDIO, "local",
                StreamState.OPEN, -1, 0, 1024, 0, now.plusSeconds(60), now, now, null, Map.of(), 1,
                "", 0, StreamFinality.NONE, null, "", null, null, null, null, null, 0);
        MediaLifecycleEventIntent opened = new MediaLifecycleEventIntent(
                "media:media.stream.opened:" + sessionId + ":1", "media.stream.opened",
                MediaLifecycleEventIntent.EVENT_VERSION, tenant, principal, correlationId, "",
                "stream-session", sessionId, 1, now, "INTERNAL",
                Map.of("streamSessionId", sessionId, "streamKind", "AUDIO", "streamState", "OPEN"));
        String closedEventId = "media:media.stream.closed:" + sessionId + ":2";
        var scope = testScope(tenant, principal, workspaceForTenant(tenant));

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment)) {
            MediaAwsPostgresqlRuntimeState lifecycleKeeper = MediaAwsPostgresqlRuntimeState.acquire();
            try {
                StreamSession persistedOpen;
                StreamSession closed;
                try (PostgresqlMediaStreamSessionStore streams = new PostgresqlMediaStreamSessionStore()) {
                    persistedOpen = streams.createWithLifecycleIntent(
                            opening, "a".repeat(64), opened, workspaceForTenant(tenant));
                    closed = streams.closeWithLifecycleIntent(persistedOpen);
                }
                assertThat(persistedOpen.state()).isEqualTo(StreamState.OPEN);
                assertThat(closed.state()).isEqualTo(StreamState.CLOSED);
                assertThat(closed.version()).isEqualTo(2);
                assertThat(closed.lastSequence()).isEqualTo(-1);

                try (MediaNativeLifecycleFeedContracts.Store feed =
                             operationScoped(new PostgresqlMediaNativeLifecycleStoreFactory().create(environment))) {
                    var page = feed.pull(scope, 10, "");
                    assertThat(page.records()).hasSize(2);
                    assertThat(page.deliveryReceipt()).isNotBlank();

                    var openedRecord = page.records().getFirst();
                    var closedRecord = page.records().get(1);
                    var openedEvent = openedRecord.record().event();
                    var closedEvent = closedRecord.record().event();
                    var redactor = lifecycleKeeper.lifecycleIdentifierRedactor();
                    String aggregateRef = redactor.redact("aggregate", sessionId);
                    String tenantRef = redactor.redact("tenant", tenant);
                    String principalRef = redactor.redact("principal", principal);
                    String correlationRef = redactor.redact("correlation", correlationId);

                    assertThat(openedRecord.nativePosition()).isEqualTo(1);
                    assertThat(closedRecord.nativePosition()).isEqualTo(2);
                    assertThat(openedRecord.record().recordVersion()).isEqualTo(1);
                    assertThat(closedRecord.record().recordVersion()).isEqualTo(1);
                    assertThat(openedEvent.eventType().wireName()).isEqualTo("media.stream.opened");
                    assertThat(closedEvent.eventType().wireName()).isEqualTo("media.stream.closed");
                    assertThat(openedEvent.aggregateType()).isEqualTo("stream");
                    assertThat(closedEvent.aggregateType()).isEqualTo("stream");
                    assertThat(openedEvent.aggregateVersion()).isEqualTo(1);
                    assertThat(closedEvent.aggregateVersion()).isEqualTo(2);

                    assertThat(openedEvent.eventRef()).isEqualTo(redactor.redact("event", opened.eventId()));
                    assertThat(closedEvent.eventRef()).isEqualTo(redactor.redact("event", closedEventId));
                    assertThat(openedEvent.tenantRef()).isEqualTo(tenantRef);
                    assertThat(closedEvent.tenantRef()).isEqualTo(tenantRef);
                    assertThat(openedEvent.principalRef()).isEqualTo(principalRef);
                    assertThat(closedEvent.principalRef()).isEqualTo(principalRef);
                    assertThat(openedEvent.correlationRef()).isEqualTo(correlationRef);
                    assertThat(closedEvent.correlationRef()).isEqualTo(correlationRef);
                    assertThat(openedEvent.causationRef()).isEmpty();
                    assertThat(closedEvent.causationRef()).isEqualTo(redactor.redact("causation", opened.eventId()));
                    assertThat(openedEvent.aggregateRef()).isEqualTo(aggregateRef);
                    assertThat(closedEvent.aggregateRef()).isEqualTo(aggregateRef);
                    assertThat(openedRecord.record().data()).containsExactlyInAnyOrderEntriesOf(Map.of(
                            "streamSessionId", aggregateRef,
                            "streamKind", "AUDIO",
                            "streamState", "OPEN"));
                    assertThat(closedRecord.record().data()).containsExactlyInAnyOrderEntriesOf(Map.of(
                            "streamSessionId", aggregateRef,
                            "lastAcceptedSequence", -1L,
                            "streamState", "CLOSED"));

                    assertThat(List.of(opened.eventId(), closedEventId)).doesNotHaveDuplicates();
                    assertThat(List.of(openedEvent.eventRef(), closedEvent.eventRef())).doesNotHaveDuplicates();
                    List<String> rawIdentifiers = List.of(
                            tenant, principal, sessionId, correlationId, opened.eventId(), closedEventId);
                    for (var record : page.records()) {
                        String publicPayload = record.record().toPayload().toString();
                        for (String rawIdentifier : rawIdentifiers) {
                            assertThat(publicPayload).doesNotContain(rawIdentifier);
                        }
                    }
                }
            } finally {
                lifecycleKeeper.release();
            }
        }
    }

    @Test
    void pullReplayAndConcurrentSameReceiptAckAreTenantPrincipalScopedAndDurable() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-native-feed-" + suffix;
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        String tenant = "native-tenant-" + suffix;
        String principal = "native-principal-" + suffix;
        var scope = testScope(tenant, principal, workspaceForTenant(tenant));

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment)) {
            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
            try {
                var event = new MediaLifecycleEvent(
                        "event-native-" + suffix, "media.job.accepted", tenant, principal,
                        "correlation-native-" + suffix, "", "processing-job", "job-" + suffix,
                        1, "INTERNAL", Instant.parse("2026-11-27T00:00:01Z"),
                        Map.of("jobId", "job-" + suffix,
                                "operationRef", "media.operation-slice.submit-job", "admissionState", "ACCEPTED"));
                try (var connection = state.connection()) {
                    connection.setAutoCommit(false);
                    insertWorkspaceEvent(
                            connection, state.mapper(), event, state.lifecycleIdentifierRedactor());
                    connection.commit();
                }
            try (MediaNativeLifecycleFeedContracts.Store store =
                         operationScoped(new PostgresqlMediaNativeLifecycleStoreFactory().create(environment))) {
                assertThat(store.ready()).isTrue();
                var firstPage = store.pull(scope, 10, "");
                assertThat(firstPage.records()).hasSize(1);
                assertThat(firstPage.checkpointVersion()).isZero();
                assertThat(firstPage.nextCursor()).isBlank();
                assertThat(firstPage.records().getFirst().record().data())
                        .containsEntry("operationRef", "media.operation-slice.submit-job");
                var replay = store.pull(scope, 10, "");
                assertThat(replay.records()).containsExactlyElementsOf(firstPage.records());

                var ack = new MediaNativeLifecycleFeedContracts.CheckpointAck(
                        firstPage.checkpointVersion(), firstPage.deliveryReceipt());
                try (var workers = Executors.newFixedThreadPool(2)) {
                    var first = workers.submit(() -> store.acknowledge(scope, ack));
                    var second = workers.submit(() -> store.acknowledge(scope, ack));
                    assertThat(first.get().nativePosition()).isEqualTo(1);
                    assertThat(second.get().nativePosition()).isEqualTo(1);
                }
                var checkpoint = store.readCheckpoint(scope);
                assertThat(checkpoint.consumerGroup()).isEqualTo("media.lifecycle.v1");
                assertThat(checkpoint.version()).isEqualTo(1);
                assertThat(checkpoint.nativePosition()).isEqualTo(1);

                var otherPrincipal = testScope(tenant, "other-principal-" + suffix, workspaceForTenant(tenant));
                assertThat(store.readCheckpoint(otherPrincipal).nativePosition()).isZero();
                var otherTenant = testScope("other-tenant-" + suffix, principal, workspaceForTenant("other-tenant-" + suffix));
                assertThat(store.pull(otherTenant, 10, "").records()).isEmpty();
                assertThat(store.pull(otherTenant, 10, "").deliveryReceipt()).isBlank();

                assertThatThrownBy(() -> store.acknowledge(otherPrincipal,
                        new MediaNativeLifecycleFeedContracts.CheckpointAck(0, firstPage.deliveryReceipt())))
                        .isInstanceOf(MediaNativeLifecycleFeedContracts.FeedException.class);
                assertThatThrownBy(() -> store.acknowledge(scope,
                        new MediaNativeLifecycleFeedContracts.CheckpointAck(0, firstPage.deliveryReceipt() + "x")))
                        .isInstanceOf(MediaNativeLifecycleFeedContracts.FeedException.class);

                try (var connection = state.connection();
                     var update = connection.prepareStatement("""
                             UPDATE media_lifecycle_workspace_checkpoints SET native_position=2
                             WHERE tenant_id=? AND principal_id=? AND workspace_id=?
                             """)) {
                    update.setString(1, tenant);
                    update.setString(2, principal);
                    update.setString(3, workspaceForTenant(tenant));
                    assertThat(update.executeUpdate()).isEqualTo(1);
                }
                assertThatThrownBy(() -> store.readCheckpoint(scope))
                        .isInstanceOfSatisfying(FeedException.class,
                                failure -> assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));
                assertThatThrownBy(() -> store.acknowledge(scope, ack))
                        .isInstanceOfSatisfying(FeedException.class,
                                failure -> assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));
                try (var connection = state.connection();
                     var checkpointUpdate = connection.prepareStatement("""
                             UPDATE media_lifecycle_workspace_checkpoints SET checkpoint_version=?,native_position=?
                             WHERE tenant_id=? AND principal_id=? AND workspace_id=?
                             """);
                     var receiptUpdate = connection.prepareStatement("""
                             UPDATE media_lifecycle_workspace_ack_receipts SET applied_checkpoint_version=?
                             WHERE tenant_id=? AND principal_id=? AND workspace_id=? AND from_position=1 AND to_position=1
                             """)) {
                    checkpointUpdate.setString(3, tenant);
                    checkpointUpdate.setString(4, principal);
                    checkpointUpdate.setString(5, workspaceForTenant(tenant));
                    receiptUpdate.setString(2, tenant);
                    receiptUpdate.setString(3, principal);
                    receiptUpdate.setString(4, workspaceForTenant(tenant));
                    checkpointUpdate.setLong(1, 1);
                    checkpointUpdate.setLong(2, 1);
                    assertThat(checkpointUpdate.executeUpdate()).isEqualTo(1);
                    receiptUpdate.setLong(1, 2);
                    assertThat(receiptUpdate.executeUpdate()).isEqualTo(1);
                    assertAckReplayUnavailable(store, scope, ack);
                    assertThat(store.readCheckpoint(scope).version()).isEqualTo(1);
                    receiptUpdate.setLong(1, 1);
                    assertThat(receiptUpdate.executeUpdate()).isEqualTo(1);

                    connection.setAutoCommit(false);
                    insertWorkspaceEvent(connection, state.mapper(),
                            acceptedEvent("event-native-next-" + suffix, tenant, principal, "next-job-" + suffix),
                            state.lifecycleIdentifierRedactor());
                    connection.commit();
                    connection.setAutoCommit(true);
                    var next = store.pull(scope, 10, "");
                    var nextCheckpoint = store.acknowledge(scope, new MediaNativeLifecycleFeedContracts.CheckpointAck(
                            next.checkpointVersion(), next.deliveryReceipt()));
                    assertThat(nextCheckpoint.version()).isEqualTo(2);
                    assertThat(nextCheckpoint.nativePosition()).isEqualTo(2);
                    var historicalReplay = store.acknowledge(scope, ack);
                    assertThat(historicalReplay.version()).isEqualTo(2);
                    assertThat(historicalReplay.nativePosition()).isEqualTo(2);

                    checkpointUpdate.setLong(1, 2);
                    checkpointUpdate.setLong(2, 1);
                    assertThat(checkpointUpdate.executeUpdate()).isEqualTo(1);
                    assertAckReplayUnavailable(store, scope, ack);
                    assertThat(store.readCheckpoint(scope).nativePosition()).isEqualTo(1);
                }
            }
            } finally { state.release(); }
        }
    }

    private static void assertAckReplayUnavailable(MediaNativeLifecycleFeedContracts.Store store,
            MediaNativeLifecycleFeedContracts.Scope scope, MediaNativeLifecycleFeedContracts.CheckpointAck ack) {
        assertThatThrownBy(() -> store.acknowledge(scope, ack))
                .isInstanceOfSatisfying(FeedException.class,
                        failure -> assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));
    }

    @Test
    void firstAckStartsAtRetainedFloorAndStaleCursorRequiresReset() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-native-retained-floor-" + suffix;
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        String tenant = "native-retained-tenant-" + suffix;
        String principal = "native-retained-principal-" + suffix;
        var scope = testScope(tenant, principal, workspaceForTenant(tenant));

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment)) {
            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
            try {
                try (var connection = state.connection()) {
                    connection.setAutoCommit(false);
                    for (int index = 1; index <= 3; index++) {
                        MediaLifecycleEvent event = acceptedEvent(
                                "event-native-retained-" + index + "-" + suffix,
                                tenant, principal, "job-native-retained-" + index + "-" + suffix);
                        insertWorkspaceEvent(
                                connection, state.mapper(), event, state.lifecycleIdentifierRedactor());
                    }
                    connection.commit();
                }

                try (MediaNativeLifecycleFeedContracts.Store store =
                             operationScoped(new PostgresqlMediaNativeLifecycleStoreFactory().create(environment))) {
                    var beforeRetention = store.pull(scope, 1, "");
                    assertThat(beforeRetention.records()).extracting(
                            MediaNativeLifecycleFeedContracts.FeedRecord::nativePosition).containsExactly(1L);
                    assertThat(beforeRetention.nextCursor()).isNotBlank();

                    // Advance the persisted floor and remove expired rows as a retention worker would.
                    try (var connection = state.connection()) {
                        connection.setAutoCommit(false);
                        try (var delete = connection.prepareStatement(
                                "DELETE FROM media_processing_lifecycle_outbox WHERE tenant_id=? AND workspace_id=? "
                                        + "AND workspace_native_position<?")) {
                            delete.setString(1, tenant);
                            delete.setString(2, workspaceForTenant(tenant));
                            delete.setLong(3, 3);
                            assertThat(delete.executeUpdate()).isEqualTo(2);
                        }
                        try (var update = connection.prepareStatement(
                                "UPDATE media_lifecycle_workspace_heads SET retained_from_position=? "
                                        + "WHERE tenant_id=? AND workspace_id=? AND family_key=?")) {
                            update.setLong(1, 3);
                            update.setString(2, tenant);
                            update.setString(3, workspaceForTenant(tenant));
                            update.setString(4, "media.lifecycle.v1");
                            assertThat(update.executeUpdate()).isEqualTo(1);
                        }
                        connection.commit();
                    }

                    var firstRetainedPage = store.pull(scope, 10, "");
                    assertThat(firstRetainedPage.records()).extracting(
                            MediaNativeLifecycleFeedContracts.FeedRecord::nativePosition).containsExactly(3L);
                    assertThatThrownBy(() -> store.pull(scope, 1, beforeRetention.nextCursor()))
                            .isInstanceOfSatisfying(FeedException.class, failure ->
                                    assertThat(failure.failure()).isEqualTo(Failure.RESET_REQUIRED));

                    var checkpoint = store.acknowledge(scope,
                            new MediaNativeLifecycleFeedContracts.CheckpointAck(
                                    firstRetainedPage.checkpointVersion(), firstRetainedPage.deliveryReceipt()));
                    assertThat(checkpoint.version()).isEqualTo(1);
                    assertThat(checkpoint.nativePosition()).isEqualTo(3);
                    assertThat(store.pull(scope, 10, "").records()).isEmpty();
                }
            } finally {
                state.release();
            }
        }
    }

    @Test
    void laterCursorPageCannotBeAckedBeforeEarlierPosition() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-native-contiguous-ack-" + suffix;
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        String tenant = "native-contiguous-tenant-" + suffix;
        String principal = "native-contiguous-principal-" + suffix;
        var scope = testScope(tenant, principal, workspaceForTenant(tenant));

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment)) {
            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
            try {
                try (var connection = state.connection()) {
                    connection.setAutoCommit(false);
                    for (int index = 1; index <= 2; index++) {
                        MediaLifecycleEvent event = acceptedEvent(
                                "event-native-contiguous-" + index + "-" + suffix,
                                tenant, principal, "job-native-contiguous-" + index + "-" + suffix);
                        insertWorkspaceEvent(
                                connection, state.mapper(), event, state.lifecycleIdentifierRedactor());
                    }
                    connection.commit();
                }

                try (MediaNativeLifecycleFeedContracts.Store store =
                             operationScoped(new PostgresqlMediaNativeLifecycleStoreFactory().create(environment))) {
                    var firstPage = store.pull(scope, 1, "");
                    assertThat(firstPage.records()).extracting(
                            MediaNativeLifecycleFeedContracts.FeedRecord::nativePosition).containsExactly(1L);
                    assertThat(firstPage.nextCursor()).isNotBlank();

                    var laterPage = store.pull(scope, 1, firstPage.nextCursor());
                    assertThat(laterPage.records()).extracting(
                            MediaNativeLifecycleFeedContracts.FeedRecord::nativePosition).containsExactly(2L);
                    assertThat(laterPage.checkpointVersion()).isZero();
                    assertThatThrownBy(() -> store.acknowledge(scope,
                            new MediaNativeLifecycleFeedContracts.CheckpointAck(
                                    laterPage.checkpointVersion(), laterPage.deliveryReceipt())))
                            .isInstanceOfSatisfying(FeedException.class, failure ->
                                    assertThat(failure.failure()).isEqualTo(Failure.CONFLICT));
                    var unchanged = store.readCheckpoint(scope);
                    assertThat(unchanged.version()).isZero();
                    assertThat(unchanged.nativePosition()).isZero();

                    var firstCheckpoint = store.acknowledge(scope,
                            new MediaNativeLifecycleFeedContracts.CheckpointAck(
                                    firstPage.checkpointVersion(), firstPage.deliveryReceipt()));
                    assertThat(firstCheckpoint.version()).isEqualTo(1);
                    assertThat(firstCheckpoint.nativePosition()).isEqualTo(1);

                    var nextContiguousPage = store.pull(scope, 1, "");
                    assertThat(nextContiguousPage.records()).extracting(
                            MediaNativeLifecycleFeedContracts.FeedRecord::nativePosition).containsExactly(2L);
                    assertThat(nextContiguousPage.checkpointVersion()).isEqualTo(1);
                    var secondCheckpoint = store.acknowledge(scope,
                            new MediaNativeLifecycleFeedContracts.CheckpointAck(
                                    nextContiguousPage.checkpointVersion(), nextContiguousPage.deliveryReceipt()));
                    assertThat(secondCheckpoint.version()).isEqualTo(2);
                    assertThat(secondCheckpoint.nativePosition()).isEqualTo(2);
                }

                try (MediaNativeLifecycleFeedContracts.Store reopened =
                             operationScoped(new PostgresqlMediaNativeLifecycleStoreFactory().create(environment))) {
                    var durableCheckpoint = reopened.readCheckpoint(scope);
                    assertThat(durableCheckpoint.version()).isEqualTo(2);
                    assertThat(durableCheckpoint.nativePosition()).isEqualTo(2);
                    assertThat(reopened.pull(scope, 10, "").records()).isEmpty();
                }
            } finally {
                state.release();
            }
        }
    }

    @Test
    void pullRefusesCorruptTenantBindingsAndMissingSnapshotPositions() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-native-feed-gap-" + suffix;
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        String tenant = "native-gap-tenant-" + suffix;
        String principal = "native-gap-principal-" + suffix;
        var scope = testScope(tenant, principal, workspaceForTenant(tenant));

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment)) {
            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
            try {
                try (var connection = state.connection()) {
                    connection.setAutoCommit(false);
                    for (int index = 1; index <= 3; index++) {
                        var event = acceptedEvent("event-native-gap-" + index + "-" + suffix,
                                tenant, principal, "job-native-gap-" + index + "-" + suffix);
                        insertWorkspaceEvent(
                                connection, state.mapper(), event, state.lifecycleIdentifierRedactor());
                    }
                    connection.commit();
                }

                try (var store = operationScoped(new PostgresqlMediaNativeLifecycleStoreFactory().create(environment));
                     var connection = state.connection();
                     var delete = connection.prepareStatement(
                             "DELETE FROM media_processing_lifecycle_outbox WHERE tenant_id=? AND workspace_native_position=?")) {
                    var firstPage = store.pull(scope, 1, "");
                    assertThat(firstPage.nextCursor()).isNotBlank();

                    connection.setAutoCommit(true);
                    try (var update = connection.prepareStatement(
                            "UPDATE media_processing_lifecycle_outbox "
                                    + "SET payload_json=jsonb_set(payload_json::jsonb, '{tenantId}', "
                                    + "to_jsonb(CAST(? AS text)))::text WHERE tenant_id=? AND workspace_native_position=1")) {
                        update.setString(1, "foreign-" + tenant);
                        update.setString(2, tenant);
                        assertThat(update.executeUpdate()).isEqualTo(1);
                        assertThatThrownBy(() -> store.pull(scope, 1, ""))
                                .isInstanceOfSatisfying(FeedException.class, failure ->
                                        assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));
                        update.setString(1, tenant);
                        assertThat(update.executeUpdate()).isEqualTo(1);
                        assertThat(store.pull(scope, 1, "").deliveryReceipt()).isNotBlank();
                    }
                    var exactPage = store.pull(scope, 1, "");
                    try (var update = connection.prepareStatement("""
                            UPDATE media_processing_lifecycle_outbox SET event_type=?
                            WHERE tenant_id=? AND workspace_native_position=1
                            """)) {
                        update.setString(1, "media.job.completed");
                        update.setString(2, tenant);
                        assertThat(update.executeUpdate()).isEqualTo(1);
                        assertThatThrownBy(() -> store.pull(scope, 1, ""))
                                .isInstanceOfSatisfying(FeedException.class,
                                        failure -> assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));
                        assertThatThrownBy(() -> store.acknowledge(scope,
                                new MediaNativeLifecycleFeedContracts.CheckpointAck(
                                        exactPage.checkpointVersion(), exactPage.deliveryReceipt())))
                                .isInstanceOfSatisfying(FeedException.class,
                                        failure -> assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));
                        assertThat(store.readCheckpoint(scope).version()).isZero();
                        update.setString(1, "media.job.accepted");
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    delete.setString(1, tenant);
                    for (long position : List.of(2L, 3L, 1L)) {
                        delete.setLong(2, position);
                        assertThat(delete.executeUpdate()).isEqualTo(1);
                        assertThatThrownBy(() -> store.pull(scope, 1, ""))
                                .isInstanceOfSatisfying(FeedException.class, failure ->
                                        assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));
                        assertThatThrownBy(() -> store.pull(scope, 1, firstPage.nextCursor()))
                                .isInstanceOfSatisfying(FeedException.class, failure ->
                                        assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));
                    }
                    assertThat(store.readCheckpoint(scope).version()).isZero();
                }
            } finally {
                state.release();
            }
        }
    }

    @Test
    void rotatedTokenEpochCanResumeCurrentCursorButChangedMembershipRevisionCannot() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-native-rotated-token-" + suffix;
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        String tenant = "native-rotated-tenant-" + suffix;
        String principal = "native-rotated-principal-" + suffix;
        String workspace = workspaceForTenant(tenant);

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment)) {
            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
            try {
                try (var connection = state.connection()) {
                    connection.setAutoCommit(false);
                    insertWorkspaceEvent(connection, state.mapper(),
                            acceptedEvent("event-native-rotated-" + suffix, tenant, principal,
                                    "job-native-rotated-" + suffix), state.lifecycleIdentifierRedactor());
                    connection.commit();
                }

                try (MediaNativeLifecycleFeedContracts.Store store =
                             new PostgresqlMediaNativeLifecycleStoreFactory().create(environment)) {
                    var checkpointReadAtEpoch7 = testScope(tenant, principal, workspace,
                            MediaNativeLifecycleFeedContracts.Operation.CHECKPOINT_READ, "revision-1", 7L);
                    var feedReadAtEpoch7 = testScope(tenant, principal, workspace,
                            MediaNativeLifecycleFeedContracts.Operation.FEED_READ, "revision-1", 7L);
                    var firstCheckpoint = store.readCheckpoint(checkpointReadAtEpoch7);
                    var page = store.pull(feedReadAtEpoch7, 10, firstCheckpoint.cursor());
                    assertThat(page.records()).hasSize(1);

                    var ackAtRotatedEpoch8 = testScope(tenant, principal, workspace,
                            MediaNativeLifecycleFeedContracts.Operation.CHECKPOINT_ACK, "revision-1", 8L);
                    var acknowledged = store.acknowledge(ackAtRotatedEpoch8,
                            new MediaNativeLifecycleFeedContracts.CheckpointAck(
                                    page.checkpointVersion(), page.deliveryReceipt()));
                    assertThat(acknowledged.version()).isEqualTo(1);

                    var checkpointReadAtEpoch8 = testScope(tenant, principal, workspace,
                            MediaNativeLifecycleFeedContracts.Operation.CHECKPOINT_READ, "revision-1", 8L);
                    var checkpoint = store.readCheckpoint(checkpointReadAtEpoch8);
                    assertThat(checkpoint.cursor()).isNotBlank();
                    var feedReadAtEpoch9 = testScope(tenant, principal, workspace,
                            MediaNativeLifecycleFeedContracts.Operation.FEED_READ, "revision-1", 9L);
                    assertThat(store.pull(feedReadAtEpoch9, 50, checkpoint.cursor()).records()).isEmpty();

                    var changedRevisionFeedRead = testScope(tenant, principal, workspace,
                            MediaNativeLifecycleFeedContracts.Operation.FEED_READ, "revision-2", 10L);
                    assertThatThrownBy(() -> store.pull(
                            changedRevisionFeedRead, 50, checkpoint.cursor()))
                            .isInstanceOfSatisfying(FeedException.class,
                                    failure -> assertThat(failure.failure()).isEqualTo(Failure.RESET_REQUIRED));
                    var changedRevisionAck = testScope(tenant, principal, workspace,
                            MediaNativeLifecycleFeedContracts.Operation.CHECKPOINT_ACK, "revision-2", 10L);
                    assertThatThrownBy(() -> store.acknowledge(changedRevisionAck,
                            new MediaNativeLifecycleFeedContracts.CheckpointAck(
                                    page.checkpointVersion(), page.deliveryReceipt())))
                            .isInstanceOfSatisfying(FeedException.class,
                                    failure -> assertThat(failure.failure()).isEqualTo(Failure.CONFLICT));
                    assertThat(store.readCheckpoint(checkpointReadAtEpoch8).version()).isEqualTo(1);
                }
            } finally {
                state.release();
            }
        }
    }

    @Test
    void nativeFeedConsumerEffectCommitsBeforeAckAndReplaysAfterProjectionStoreRestart() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-native-consumer-" + suffix;
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        String tenant = "native-consumer-tenant-" + suffix;
        String principal = "native-consumer-principal-" + suffix;
        String jobId = "native-consumer-job-" + suffix;
        var scope = testScope(tenant, principal, workspaceForTenant(tenant));

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment)) {
            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
            try {
                MediaLifecycleEvent sourceEvent = acceptedEvent(
                        "event-native-consumer-" + suffix, tenant, principal, jobId);
                try (var connection = state.connection()) {
                    connection.setAutoCommit(false);
                    insertWorkspaceEvent(
                            connection, state.mapper(), sourceEvent, state.lifecycleIdentifierRedactor());
                    connection.commit();
                }

                try (MediaNativeLifecycleFeedContracts.Store feed =
                             operationScoped(new PostgresqlMediaNativeLifecycleStoreFactory().create(environment))) {
                    var page = feed.pull(scope, 10, "");
                    assertThat(page.records()).hasSize(1);
                    assertThat(page.records().getFirst().nativePosition()).isEqualTo(1);
                    assertThat(page.deliveryReceipt()).isNotBlank();
                    var nativeRecord = page.records().getFirst().record();
                    var publicEvent = nativeRecord.event();
                    var subscriberScope = projectionScope(scope);
                    String expectedEventRef = state.lifecycleIdentifierRedactor().redact("event", sourceEvent.eventId());
                    String expectedTenantRef = state.lifecycleIdentifierRedactor().redact("tenant", tenant);
                    String expectedPrincipalRef = state.lifecycleIdentifierRedactor().redact("principal", principal);
                    assertThat(publicEvent.eventRef()).isEqualTo(expectedEventRef);
                    assertThat(publicEvent.tenantRef()).isEqualTo(expectedTenantRef);
                    assertThat(publicEvent.principalRef()).isEqualTo(expectedPrincipalRef);
                    assertThat(nativeRecord.data()).containsEntry("jobId",
                            state.lifecycleIdentifierRedactor().redact("aggregate", jobId));

                    EventEnvelope<?> envelope = nativeEnvelope(publicEvent, scope.tenantId());
                    AtomicInteger projectionAuthorityChecks = new AtomicInteger();
                    MediaLifecycleEventConsumer.Authorization testAuthorization =
                            new MediaLifecycleEventConsumer.Authorization() {
                                @Override
                                public boolean mayObserve(String consumerPrincipal, String eventTenant,
                                        String eventPrincipal) {
                                    return false;
                                }

                                @Override
                                public boolean mayApplyProjection(
                                        MediaNativeLifecycleFeedContracts.Scope effectScope,
                                        String subscriptionId, MediaPublicLifecycleEvent event) {
                                    projectionAuthorityChecks.incrementAndGet();
                                    return scope.principalId().equals(effectScope.principalId())
                                            && scope.tenantId().equals(effectScope.tenantId())
                                            && scope.workspaceId().equals(effectScope.workspaceId())
                                            && "media.lifecycle.v1".equals(subscriptionId)
                                            && MediaNativeLifecycleFeedContracts.LIFECYCLE_PROJECTION_APPLY_SCOPE
                                                    .equals(effectScope.operationScope())
                                            && expectedPrincipalRef.equals(event.principalRef());
                                }

                                @Override
                                public boolean mayReadTerminalJob(String consumerPrincipal, String eventTenant,
                                        String jobRef) {
                                    return false;
                                }
                            };

                    MediaLifecycleEventConsumer.Observation first;
                    try (PostgresqlMediaLifecycleProjectionStore projection =
                                 new PostgresqlMediaLifecycleProjectionStore()) {
                        first = consumer(state, testAuthorization, projection)
                                .consume(subscriberScope, "media.lifecycle.v1", envelope);
                    }
                    assertThat(first.disposition())
                            .isEqualTo(MediaLifecycleEventConsumer.ProjectionDisposition.APPLIED);
                    assertThat(first.terminalReadbackRequired()).isFalse();
                    assertThat(projectionAuthorityChecks).hasValue(2);

                    var redelivery = feed.pull(scope, 10, "");
                    assertThat(redelivery.records()).containsExactlyElementsOf(page.records());
                    assertThat(redelivery.records().getFirst().nativePosition())
                            .isEqualTo(page.records().getFirst().nativePosition());
                    assertThat(redelivery.deliveryReceipt()).isNotBlank();
                    EventEnvelope<?> replayEnvelope = nativeEnvelope(
                            redelivery.records().getFirst().record().event(), scope.tenantId());

                    // Reopening the durable projection adapter models a lost feed ACK after effect commit.
                    MediaLifecycleEventConsumer.Observation replay;
                    try (PostgresqlMediaLifecycleProjectionStore reopenedProjection =
                                 new PostgresqlMediaLifecycleProjectionStore()) {
                        replay = consumer(state, testAuthorization, reopenedProjection)
                                .consume(subscriberScope, "media.lifecycle.v1", replayEnvelope);
                    }
                    assertThat(replay.disposition())
                            .isEqualTo(MediaLifecycleEventConsumer.ProjectionDisposition.DUPLICATE);
                    assertThat(projectionAuthorityChecks).hasValue(4);

                    var acknowledged = feed.acknowledge(scope,
                            new MediaNativeLifecycleFeedContracts.CheckpointAck(
                                    redelivery.checkpointVersion(), redelivery.deliveryReceipt()));
                    assertThat(acknowledged.nativePosition())
                            .isEqualTo(redelivery.records().getFirst().nativePosition());
                    var checkpoint = feed.readCheckpoint(scope);
                    assertThat(checkpoint.consumerGroup()).isEqualTo("media.lifecycle.v1");
                    assertThat(checkpoint.version()).isEqualTo(1);
                    assertThat(checkpoint.nativePosition())
                            .isEqualTo(redelivery.records().getFirst().nativePosition());

                    assertProjectionReceipt(tenant, expectedEventRef,
                            publicEvent.aggregateRef(), publicEvent.aggregateVersion());
                }
            } finally {
                state.release();
            }
        }
    }

    @Test
    void nativeFeedDoesNotSkipAnEarlierUncommittedConcurrentEvent() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-native-order-" + suffix;
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        String tenant = "native-order-tenant-" + suffix;
        String principal = "native-order-principal-" + suffix;
        String firstJobId = "native-order-first-" + suffix;
        String secondJobId = "native-order-second-" + suffix;
        String secondApplication = "native-order-writer-" + suffix;
        var scope = testScope(tenant, principal, workspaceForTenant(tenant));

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             MediaNativeLifecycleFeedContracts.Store store =
                     operationScoped(new PostgresqlMediaNativeLifecycleStoreFactory().create(environment));
             var workers = Executors.newSingleThreadExecutor();
             Connection firstWriter = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Connection lockObserver = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
            try {
                firstWriter.setAutoCommit(false);
                MediaLifecycleEvent firstEvent = acceptedEvent(
                        "event-native-order-first-" + suffix, tenant, principal, firstJobId);
                insertWorkspaceEvent(
                        firstWriter, state.mapper(), firstEvent, state.lifecycleIdentifierRedactor());

                CountDownLatch secondWriterAttempting = new CountDownLatch(1);
                CountDownLatch secondEventInserted = new CountDownLatch(1);
                CountDownLatch allowSecondCommit = new CountDownLatch(1);
                Future<?> secondWrite = workers.submit(() -> {
                    try (Connection connection = DriverManager.getConnection(
                            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
                        connection.setAutoCommit(false);
                        try (PreparedStatement configure = connection.prepareStatement(
                                "SELECT set_config('application_name', ?, false)")) {
                            configure.setString(1, secondApplication);
                            configure.execute();
                        }
                        secondWriterAttempting.countDown();
                        MediaLifecycleEvent secondEvent = acceptedEvent(
                                "event-native-order-second-" + suffix, tenant, principal, secondJobId);
                        insertWorkspaceEvent(
                                connection, state.mapper(), secondEvent, state.lifecycleIdentifierRedactor());
                        secondEventInserted.countDown();
                        if (!allowSecondCommit.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("timed out waiting to commit the second native event");
                        }
                        connection.commit();
                    }
                    return null;
                });

                try {
                    assertThat(secondWriterAttempting.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(awaitDatabaseLockWait(lockObserver, secondApplication)).isTrue();
                    assertThat(secondWrite).isNotDone();
                    assertThat(store.pull(scope, 10, "").records()).isEmpty();

                    firstWriter.commit();
                    assertThat(secondEventInserted.await(5, TimeUnit.SECONDS)).isTrue();

                    var firstCommittedPage = store.pull(scope, 10, "");
                    assertThat(firstCommittedPage.records()).hasSize(1);
                    assertThat(firstCommittedPage.records().getFirst().nativePosition()).isEqualTo(1);
                    assertThat(firstCommittedPage.records().getFirst().record().data())
                            .containsEntry("jobId", state.lifecycleIdentifierRedactor().redact("aggregate", firstJobId));

                    allowSecondCommit.countDown();
                    secondWrite.get(5, TimeUnit.SECONDS);

                    var bothCommittedPage = store.pull(scope, 10, "");
                    assertThat(bothCommittedPage.records())
                            .extracting(MediaNativeLifecycleFeedContracts.FeedRecord::nativePosition)
                            .containsExactly(1L, 2L);
                    assertThat(bothCommittedPage.records())
                            .extracting(record -> record.record().data().get("jobId"))
                            .containsExactly(
                                    state.lifecycleIdentifierRedactor().redact("aggregate", firstJobId),
                                    state.lifecycleIdentifierRedactor().redact("aggregate", secondJobId));
                } finally {
                    allowSecondCommit.countDown();
                }
            } finally {
                state.release();
            }
        }
    }

    @Test
    void workspaceFeedsHaveIndependentPositionsAndRejectStaleMembershipTokens() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-workspace-feed-" + suffix;
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        String tenant = "workspace-feed-tenant-" + suffix;
        String principal = "workspace-feed-principal-" + suffix;
        String workspaceA = "workspace-a-" + suffix;
        String workspaceB = "workspace-b-" + suffix;

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment)) {
            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
            try (var connection = state.connection()) {
                connection.setAutoCommit(false);
                insertWorkspaceEvent(connection, state.mapper(),
                        acceptedEvent("event-ws-a1-" + suffix, tenant, principal, "job-ws-a1-" + suffix),
                        state.lifecycleIdentifierRedactor(), workspaceA);
                insertWorkspaceEvent(connection, state.mapper(),
                        acceptedEvent("event-ws-a2-" + suffix, tenant, principal, "job-ws-a2-" + suffix),
                        state.lifecycleIdentifierRedactor(), workspaceA);
                insertWorkspaceEvent(connection, state.mapper(),
                        acceptedEvent("event-ws-b1-" + suffix, tenant, principal, "job-ws-b1-" + suffix),
                        state.lifecycleIdentifierRedactor(), workspaceB);
                connection.commit();
            }

            var feedA = testScope(tenant, principal, workspaceA,
                    MediaNativeLifecycleFeedContracts.Operation.FEED_READ, "revision-a1");
            var feedB = testScope(tenant, principal, workspaceB,
                    MediaNativeLifecycleFeedContracts.Operation.FEED_READ, "revision-b1");
            try (MediaNativeLifecycleFeedContracts.Store store =
                         new PostgresqlMediaNativeLifecycleStoreFactory().create(environment)) {
                var firstA = store.pull(feedA, 1, "");
                var firstB = store.pull(feedB, 10, "");
                assertThat(firstA.records()).extracting(
                        MediaNativeLifecycleFeedContracts.FeedRecord::nativePosition).containsExactly(1L);
                assertThat(firstB.records()).extracting(
                        MediaNativeLifecycleFeedContracts.FeedRecord::nativePosition).containsExactly(1L);
                assertThat(firstA.nextCursor()).isNotBlank();
                assertThat(firstB.records().getFirst().record().data())
                        .containsEntry("jobId", state.lifecycleIdentifierRedactor()
                                .redact("aggregate", "job-ws-b1-" + suffix));

                var staleFeedA = testScope(tenant, principal, workspaceA,
                        MediaNativeLifecycleFeedContracts.Operation.FEED_READ, "revision-a2");
                assertThatThrownBy(() -> store.pull(staleFeedA, 1, firstA.nextCursor()))
                        .isInstanceOfSatisfying(FeedException.class,
                                failure -> assertThat(failure.failure()).isEqualTo(Failure.RESET_REQUIRED));
                var staleAckA = testScope(tenant, principal, workspaceA,
                        MediaNativeLifecycleFeedContracts.Operation.CHECKPOINT_ACK, "revision-a2");
                assertThatThrownBy(() -> store.acknowledge(staleAckA,
                        new MediaNativeLifecycleFeedContracts.CheckpointAck(
                                firstA.checkpointVersion(), firstA.deliveryReceipt())))
                        .isInstanceOfSatisfying(FeedException.class,
                                failure -> assertThat(failure.failure()).isEqualTo(Failure.CONFLICT));

                var ackA = testScope(tenant, principal, workspaceA,
                        MediaNativeLifecycleFeedContracts.Operation.CHECKPOINT_ACK, "revision-a1");
                assertThat(store.acknowledge(ackA, new MediaNativeLifecycleFeedContracts.CheckpointAck(
                        firstA.checkpointVersion(), firstA.deliveryReceipt())).nativePosition()).isEqualTo(1);
                var checkpointA = testScope(tenant, principal, workspaceA,
                        MediaNativeLifecycleFeedContracts.Operation.CHECKPOINT_READ, "revision-a1");
                var checkpointB = testScope(tenant, principal, workspaceB,
                        MediaNativeLifecycleFeedContracts.Operation.CHECKPOINT_READ, "revision-b1");
                assertThat(store.readCheckpoint(checkpointA).nativePosition()).isEqualTo(1);
                assertThat(store.readCheckpoint(checkpointB).nativePosition()).isZero();
                assertThat(store.pull(feedA, 10, "").records()).extracting(
                        MediaNativeLifecycleFeedContracts.FeedRecord::nativePosition).containsExactly(2L);
            } finally {
                state.release();
            }
        }
    }

    @Test
    void unmappedLegacyRowsMakeAckUnavailableWithoutCheckpointProgress() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-workspace-legacy-" + suffix;
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        String tenant = "workspace-legacy-tenant-" + suffix;
        String principal = "workspace-legacy-principal-" + suffix;
        String workspace = workspaceForTenant(tenant);

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment)) {
            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
            try {
                try (var connection = state.connection()) {
                    connection.setAutoCommit(false);
                    insertWorkspaceEvent(connection, state.mapper(),
                            acceptedEvent("event-ws-before-legacy-" + suffix, tenant, principal,
                                    "job-ws-before-legacy-" + suffix),
                            state.lifecycleIdentifierRedactor());
                    connection.commit();
                }
                try (MediaNativeLifecycleFeedContracts.Store store =
                             new PostgresqlMediaNativeLifecycleStoreFactory().create(environment)) {
                    var feedScope = testScope(tenant, principal, workspace,
                            MediaNativeLifecycleFeedContracts.Operation.FEED_READ, "revision-1");
                    var page = store.pull(feedScope, 10, "");
                    assertThat(page.records()).hasSize(1);
                    try (var connection = state.connection();
                         var insert = connection.prepareStatement(
                                 "INSERT INTO media_processing_lifecycle_outbox "
                                         + "(event_id,tenant_id,aggregate_type,aggregate_id,aggregate_version,event_type,"
                                         + "payload_json,classification,created_at,published_at,attempts,last_error,native_position) "
                                         + "VALUES (?,?,?,?,?,'media.job.accepted','{}','INTERNAL',?,NULL,0,NULL,NULL)")) {
                        insert.setString(1, "legacy-unmapped-" + suffix);
                        insert.setString(2, tenant);
                        insert.setString(3, "processing-job");
                        insert.setString(4, "legacy-ownerless-job-" + suffix);
                        insert.setLong(5, 1);
                        insert.setLong(6, System.currentTimeMillis());
                        insert.executeUpdate();
                    }
                    var ackScope = testScope(tenant, principal, workspace,
                            MediaNativeLifecycleFeedContracts.Operation.CHECKPOINT_ACK, "revision-1");
                    assertThatThrownBy(() -> store.acknowledge(ackScope,
                            new MediaNativeLifecycleFeedContracts.CheckpointAck(
                                    page.checkpointVersion(), page.deliveryReceipt())))
                            .isInstanceOfSatisfying(FeedException.class,
                                    failure -> assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));
                    try (var connection = state.connection();
                         var query = connection.prepareStatement(
                                 "SELECT COUNT(*) FROM media_lifecycle_workspace_checkpoints WHERE tenant_id=? "
                                         + "AND principal_id=? AND workspace_id=?")) {
                        query.setString(1, tenant);
                        query.setString(2, principal);
                        query.setString(3, workspace);
                        try (var row = query.executeQuery()) {
                            assertThat(row.next()).isTrue();
                            assertThat(row.getLong(1)).isZero();
                        }
                    }
                }
            } finally {
                state.release();
            }
        }
    }

    @Test
    void checkpointAckWaitingPastMembershipExpiryDoesNotAdvanceCheckpoint() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-native-expiring-ack-" + suffix;
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        String tenant = "native-expiring-ack-tenant-" + suffix;
        String principal = "native-expiring-ack-principal-" + suffix;
        String workspace = workspaceForTenant(tenant);
        String family = "media.lifecycle.v1";
        var feedScope = testScope(tenant, principal, workspace,
                MediaNativeLifecycleFeedContracts.Operation.FEED_READ, "membership-revision-1");

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             MediaNativeLifecycleFeedContracts.Store store =
                     new PostgresqlMediaNativeLifecycleStoreFactory().create(environment);
             Connection lockOwner = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var workers = Executors.newSingleThreadExecutor()) {
            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
            try {
                try (Connection writer = state.connection()) {
                    writer.setAutoCommit(false);
                    insertWorkspaceEvent(writer, state.mapper(),
                            acceptedEvent("event-expiring-ack-" + suffix, tenant, principal, "job-expiring-ack-" + suffix),
                            state.lifecycleIdentifierRedactor());
                    writer.commit();
                }
                var page = store.pull(feedScope, 10, "");
                var ack = new MediaNativeLifecycleFeedContracts.CheckpointAck(
                        page.checkpointVersion(), page.deliveryReceipt());
                try (var seed = state.connection();
                     var insert = seed.prepareStatement(
                             "INSERT INTO media_lifecycle_workspace_checkpoints (tenant_id,principal_id,workspace_id,"
                                     + "family_key,checkpoint_version,native_position,membership_revision,last_receipt_hash,updated_at) "
                                     + "VALUES (?,?,?, ?,0,0,?,'',?)")) {
                    insert.setString(1, tenant);
                    insert.setString(2, principal);
                    insert.setString(3, workspace);
                    insert.setString(4, family);
                    insert.setString(5, "membership-revision-1");
                    insert.setLong(6, System.currentTimeMillis());
                    assertThat(insert.executeUpdate()).isEqualTo(1);
                }

                lockOwner.setAutoCommit(false);
                try (PreparedStatement lock = lockOwner.prepareStatement(
                        "SELECT checkpoint_version FROM media_lifecycle_workspace_checkpoints "
                                + "WHERE tenant_id=? AND principal_id=? AND workspace_id=? FOR UPDATE")) {
                    lock.setString(1, tenant);
                    lock.setString(2, principal);
                    lock.setString(3, workspace);
                    try (var row = lock.executeQuery()) { assertThat(row.next()).isTrue(); }
                }
                Instant checkedAt = Instant.now();
                var expiringAckScope = new MediaNativeLifecycleFeedContracts.Scope(
                        feedScope.principal(), feedScope.identityEpoch(), workspace,
                        MediaNativeLifecycleFeedContracts.Operation.CHECKPOINT_ACK.membershipScope(),
                        "membership-revision-1", checkedAt, checkedAt.plusMillis(1800));
                Future<Object> pendingAck = workers.submit(() -> {
                    try {
                        return store.acknowledge(expiringAckScope, ack);
                    } catch (RuntimeException failure) {
                        return failure;
                    }
                });

                Thread.sleep(2000);
                lockOwner.commit();
                Object result = pendingAck.get(5, TimeUnit.SECONDS);
                assertThat(result).isInstanceOfSatisfying(FeedException.class,
                        failure -> assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));
                try (Connection readback = state.connection();
                     var query = readback.prepareStatement(
                        "SELECT checkpoint_version,native_position FROM media_lifecycle_workspace_checkpoints "
                                + "WHERE tenant_id=? AND principal_id=? AND workspace_id=?")) {
                    query.setString(1, tenant);
                    query.setString(2, principal);
                    query.setString(3, workspace);
                    try (var row = query.executeQuery()) {
                        assertThat(row.next()).isTrue();
                        assertThat(row.getLong(1)).isZero();
                        assertThat(row.getLong(2)).isZero();
                    }
                }
            } finally {
                state.release();
            }
        }
    }

    @Test
    void terminalJobReadbackChecksImmutableOwnerWorkspace() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-workspace-terminal-" + suffix;
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        String tenant = "workspace-terminal-tenant-" + suffix;
        String principal = "workspace-terminal-principal-" + suffix;
        String jobId = "workspace-terminal-job-" + suffix;
        String workspace = "workspace-terminal-" + suffix;

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment)) {
            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
            try {
                var event = acceptedEvent("event-terminal-workspace-" + suffix, tenant, principal, jobId);
                try (var connection = state.connection()) {
                    connection.setAutoCommit(false);
                    insertWorkspaceEvent(connection, state.mapper(), event,
                            state.lifecycleIdentifierRedactor(), workspace);
                    connection.commit();
                }
                String aggregateRef = state.lifecycleIdentifierRedactor().redact("aggregate", jobId);
                try (MediaNativeLifecycleFeedContracts.Store store =
                             new PostgresqlMediaNativeLifecycleStoreFactory().create(environment)) {
                    var ownerScope = testScope(tenant, principal, workspace,
                            MediaNativeLifecycleFeedContracts.Operation.TERMINAL_JOB_READBACK, "revision-1");
                    assertThat(store.resolveTerminalJobPolicyTarget(ownerScope, aggregateRef)).isEqualTo(jobId);

                    var accepted = store.readTerminalJob(ownerScope, aggregateRef, jobId);
                    assertThat(accepted.jobState()).isEqualTo("ACCEPTED");
                    assertThat(accepted.terminal()).isFalse();

                    try (var connection = state.connection();
                         var update = connection.prepareStatement(
                                 "UPDATE media_processing_jobs SET status='OUTCOME_UNKNOWN',version=2 "
                                         + "WHERE tenant_id=? AND job_id=?")) {
                        update.setString(1, tenant);
                        update.setString(2, jobId);
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    var unknown = store.readTerminalJob(ownerScope, aggregateRef, jobId);
                    assertThat(unknown.jobState()).isEqualTo("OUTCOME_UNKNOWN");
                    assertThat(unknown.terminal()).isFalse();

                    try (var connection = state.connection();
                         var update = connection.prepareStatement(
                                 "UPDATE media_processing_jobs SET status='COMPLETED',completed_at=?,version=3 "
                                         + "WHERE tenant_id=? AND job_id=?")) {
                        update.setLong(1, Instant.now().toEpochMilli());
                        update.setString(2, tenant);
                        update.setString(3, jobId);
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    var readback = store.readTerminalJob(ownerScope, aggregateRef, jobId);
                    assertThat(readback.terminal()).isTrue();
                    assertThat(readback.jobState()).isEqualTo("COMPLETED");
                    assertThat(readback.aggregateVersion()).isEqualTo(3);

                    var otherWorkspace = testScope(tenant, principal, "different-workspace-" + suffix,
                            MediaNativeLifecycleFeedContracts.Operation.TERMINAL_JOB_READBACK, "revision-1");
                    assertThatThrownBy(() -> store.resolveTerminalJobPolicyTarget(otherWorkspace, aggregateRef))
                            .isInstanceOfSatisfying(FeedException.class,
                                    failure -> assertThat(failure.failure()).isEqualTo(Failure.NOT_FOUND));
                }
            } finally {
                state.release();
            }
        }
    }

    @Test
    void ackRechecksForLegacyUnpositionedRowsAddedAfterPull() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-native-feed-legacy-" + suffix;
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        String tenant = "native-legacy-tenant-" + suffix;
        String principal = "native-legacy-principal-" + suffix;
        var scope = testScope(tenant, principal, workspaceForTenant(tenant));

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment)) {
            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
            try {
                var event = new MediaLifecycleEvent(
                        "event-native-before-legacy-" + suffix, "media.job.accepted", tenant, principal,
                        "correlation-native-before-legacy-" + suffix, "", "processing-job", "job-before-legacy-" + suffix,
                        1, "INTERNAL", Instant.parse("2026-11-27T00:00:01Z"),
                        Map.of("jobId", "job-before-legacy-" + suffix,
                                "operationRef", "media.operation-slice.submit-job", "admissionState", "ACCEPTED"));
                try (var connection = state.connection()) {
                    connection.setAutoCommit(false);
                    insertWorkspaceEvent(
                            connection, state.mapper(), event, state.lifecycleIdentifierRedactor());
                    connection.commit();
                }
                try (MediaNativeLifecycleFeedContracts.Store store =
                             operationScoped(new PostgresqlMediaNativeLifecycleStoreFactory().create(environment))) {
                    var page = store.pull(scope, 10, "");
                    assertThat(page.records()).hasSize(1);
                    try (var connection = state.connection();
                         var insert = connection.prepareStatement(
                                 "INSERT INTO media_processing_lifecycle_outbox "
                                         + "(event_id,tenant_id,aggregate_type,aggregate_id,aggregate_version,event_type,"
                                         + "payload_json,classification,created_at,published_at,attempts,last_error,native_position) "
                                         + "VALUES (?,?,?,?,?,'media.job.accepted','{}','INTERNAL',?,NULL,0,NULL,NULL)")) {
                        insert.setString(1, "legacy-unpositioned-" + suffix);
                        insert.setString(2, tenant);
                        insert.setString(3, "processing-job");
                        insert.setString(4, "legacy-job-" + suffix);
                        insert.setLong(5, 1);
                        insert.setLong(6, System.currentTimeMillis());
                        insert.executeUpdate();
                    }

                    assertThatThrownBy(() -> store.acknowledge(scope,
                            new MediaNativeLifecycleFeedContracts.CheckpointAck(
                                    page.checkpointVersion(), page.deliveryReceipt())))
                            .isInstanceOf(MediaNativeLifecycleFeedContracts.FeedException.class)
                            .isInstanceOfSatisfying(FeedException.class,
                                    failure -> assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));
                    assertThatThrownBy(() -> store.readCheckpoint(scope))
                            .isInstanceOfSatisfying(FeedException.class,
                                    failure -> assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));
                }
            } finally { state.release(); }
        }
    }

    @Test
    void unpositionedLegacyRowsBlockOnlyTheirTenantFeedAndKeepTheStoreReady() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-native-legacy-isolation-" + suffix;
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        String legacyTenant = "native-legacy-tenant-" + suffix;
        String cleanTenant = "native-clean-tenant-" + suffix;
        String principal = "native-feed-principal-" + suffix;
        var legacyScope = testScope(legacyTenant, principal, workspaceForTenant(legacyTenant));
        var cleanScope = testScope(cleanTenant, principal, workspaceForTenant(cleanTenant));

        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment)) {
            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
            try {
                MediaLifecycleEvent legacyEvent = acceptedEvent(
                        "event-native-legacy-" + suffix, legacyTenant, principal, "job-native-legacy-" + suffix);
                MediaLifecycleEvent cleanEvent = acceptedEvent(
                        "event-native-clean-" + suffix, cleanTenant, principal, "job-native-clean-" + suffix);
                try (var connection = state.connection()) {
                    connection.setAutoCommit(false);
                    try (var insert = connection.prepareStatement(
                            "INSERT INTO media_processing_lifecycle_outbox "
                                    + "(event_id,tenant_id,aggregate_type,aggregate_id,aggregate_version,event_type,"
                                    + "payload_json,classification,created_at,published_at,attempts,last_error,native_position) "
                                    + "VALUES (?,?,?,?,?,?,?,?,?,NULL,0,NULL,NULL)")) {
                        insert.setString(1, legacyEvent.eventId());
                        insert.setString(2, legacyEvent.tenantId());
                        insert.setString(3, legacyEvent.aggregateType());
                        insert.setString(4, legacyEvent.aggregateId());
                        insert.setLong(5, legacyEvent.aggregateVersion());
                        insert.setString(6, legacyEvent.eventType());
                        insert.setString(7, state.mapper().writeValueAsString(legacyEvent));
                        insert.setString(8, legacyEvent.classification());
                        insert.setLong(9, legacyEvent.occurredAt().toEpochMilli());
                        assertThat(insert.executeUpdate()).isEqualTo(1);
                    }
                    insertWorkspaceEvent(
                            connection, state.mapper(), cleanEvent, state.lifecycleIdentifierRedactor());
                    connection.commit();
                }

                try (MediaNativeLifecycleFeedContracts.Store store =
                             operationScoped(new PostgresqlMediaNativeLifecycleStoreFactory().create(environment))) {
                    assertThat(store.ready()).isTrue();
                    assertThatThrownBy(() -> store.pull(legacyScope, 10, ""))
                            .isInstanceOfSatisfying(FeedException.class, failure ->
                                    assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));
                    assertThatThrownBy(() -> store.readCheckpoint(legacyScope))
                            .isInstanceOfSatisfying(FeedException.class, failure ->
                                    assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));

                    var cleanPage = store.pull(cleanScope, 10, "");
                    assertThat(cleanPage.records()).hasSize(1);
                    assertThat(cleanPage.records().getFirst().nativePosition()).isEqualTo(1);
                    var cleanCheckpoint = store.acknowledge(cleanScope,
                            new MediaNativeLifecycleFeedContracts.CheckpointAck(
                                    cleanPage.checkpointVersion(), cleanPage.deliveryReceipt()));
                    assertThat(cleanCheckpoint.nativePosition()).isEqualTo(1);
                    assertThatThrownBy(() -> store.readCheckpoint(legacyScope))
                            .isInstanceOfSatisfying(FeedException.class, failure ->
                                    assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));

                    try (var connection = state.connection();
                         var query = connection.prepareStatement(
                                 "SELECT native_position FROM media_processing_lifecycle_outbox "
                                         + "WHERE tenant_id=? AND event_id=?")) {
                        query.setString(1, legacyTenant);
                        query.setString(2, legacyEvent.eventId());
                        try (var row = query.executeQuery()) {
                            assertThat(row.next()).isTrue();
                            assertThat(row.getObject(1)).isNull();
                        }
                    }
                }
            } finally {
                state.release();
            }
        }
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
        environment.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpointOverride(S3).toString());
        environment.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_NATIVE_S3_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_NATIVE_S3_SECRET");
        environment.put("MEDIA_NATIVE_S3_ACCESS", LOCALSTACK.getAccessKey());
        environment.put("MEDIA_NATIVE_S3_SECRET", LOCALSTACK.getSecretKey());
        environment.put("MEDIA_LIFECYCLE_FEED_TOKEN_KEY_REFERENCE", "secret:env:MEDIA_NATIVE_FEED_TOKEN_KEY");
        environment.put("MEDIA_NATIVE_FEED_TOKEN_KEY", "native-feed-token-key-0123456789abcdef");
        environment.put("MEDIA_LIFECYCLE_REDACTION_KEY_REFERENCE", "secret:env:MEDIA_NATIVE_REDACTION_KEY");
        environment.put("MEDIA_NATIVE_REDACTION_KEY", "native-feed-redaction-key-0123456789abcd");
        return environment;
    }

    private static MediaLifecycleEvent acceptedEvent(
            String eventId, String tenantId, String principalId, String jobId) {
        return new MediaLifecycleEvent(
                eventId, "media.job.accepted", tenantId, principalId,
                "correlation-" + eventId, "", "processing-job", jobId,
                1, "INTERNAL", Instant.parse("2026-11-27T00:00:01Z"),
                Map.of("jobId", jobId,
                        "operationRef", "media.operation-slice.submit-job", "admissionState", "ACCEPTED"));
    }

    private static String workspaceForTenant(String tenantId) {
        return "workspace-" + tenantId;
    }

    private static MediaNativeLifecycleFeedContracts.Scope testScope(
            String tenantId, String principalId, String workspaceId) {
        return testScope(tenantId, principalId, workspaceId,
                MediaNativeLifecycleFeedContracts.Operation.FEED_READ, "membership-revision-1");
    }

    private static MediaNativeLifecycleFeedContracts.Scope testScope(
            String tenantId, String principalId, String workspaceId,
            MediaNativeLifecycleFeedContracts.Operation operation, String revision) {
        return testScope(tenantId, principalId, workspaceId, operation, revision, 7L);
    }

    private static MediaNativeLifecycleFeedContracts.Scope testScope(
            String tenantId, String principalId, String workspaceId,
            MediaNativeLifecycleFeedContracts.Operation operation, String revision, long identityEpoch) {
        Instant now = Instant.now();
        return new MediaNativeLifecycleFeedContracts.Scope(
                new AuthenticatedPrincipal(tenantId, principalId, now, AssuranceSource.OIDC_VERIFIED),
                identityEpoch, workspaceId, operation.membershipScope(), revision, now, now.plusSeconds(3600));
    }

    /** Adapts existing store behavior tests to each route's independently resolved current scope. */
    private static MediaNativeLifecycleFeedContracts.Store operationScoped(
            MediaNativeLifecycleFeedContracts.Store delegate) {
        return new MediaNativeLifecycleFeedContracts.Store() {
            private MediaNativeLifecycleFeedContracts.Scope forOperation(
                    MediaNativeLifecycleFeedContracts.Scope source,
                    MediaNativeLifecycleFeedContracts.Operation operation) {
                return new MediaNativeLifecycleFeedContracts.Scope(source.principal(), source.identityEpoch(),
                        source.workspaceId(), operation.membershipScope(), source.membershipRevision(),
                        Instant.now(), Instant.now().plusSeconds(3600));
            }
            @Override public MediaNativeLifecycleFeedContracts.FeedPage pull(
                    MediaNativeLifecycleFeedContracts.Scope scope, int limit, String cursor) {
                return delegate.pull(forOperation(scope, MediaNativeLifecycleFeedContracts.Operation.FEED_READ),
                        limit, cursor);
            }
            @Override public MediaNativeLifecycleFeedContracts.Checkpoint readCheckpoint(
                    MediaNativeLifecycleFeedContracts.Scope scope) {
                return delegate.readCheckpoint(forOperation(
                        scope, MediaNativeLifecycleFeedContracts.Operation.CHECKPOINT_READ));
            }
            @Override public MediaNativeLifecycleFeedContracts.Checkpoint acknowledge(
                    MediaNativeLifecycleFeedContracts.Scope scope,
                    MediaNativeLifecycleFeedContracts.CheckpointAck ack) {
                return delegate.acknowledge(forOperation(
                        scope, MediaNativeLifecycleFeedContracts.Operation.CHECKPOINT_ACK), ack);
            }
            @Override public String resolveTerminalJobPolicyTarget(
                    MediaNativeLifecycleFeedContracts.Scope scope, String aggregateRef) {
                return delegate.resolveTerminalJobPolicyTarget(forOperation(
                        scope, MediaNativeLifecycleFeedContracts.Operation.TERMINAL_JOB_READBACK), aggregateRef);
            }
            @Override public MediaNativeLifecycleFeedContracts.JobReadback readTerminalJob(
                    MediaNativeLifecycleFeedContracts.Scope scope, String aggregateRef, String canonicalJobId) {
                return delegate.readTerminalJob(forOperation(
                        scope, MediaNativeLifecycleFeedContracts.Operation.TERMINAL_JOB_READBACK),
                        aggregateRef, canonicalJobId);
            }
            @Override public boolean ready() { return delegate.ready(); }
            @Override public void close() { delegate.close(); }
        };
    }

    private static void insertWorkspaceEvent(
            Connection connection, ObjectMapper mapper, MediaLifecycleEvent event,
            com.ghatana.media.runtime.MediaLifecycleIdentifierRedactor redactor) throws Exception {
        insertWorkspaceEvent(connection, mapper, event, redactor, workspaceForTenant(event.tenantId()));
    }

    private static void insertWorkspaceEvent(
            Connection connection, ObjectMapper mapper, MediaLifecycleEvent event,
            com.ghatana.media.runtime.MediaLifecycleIdentifierRedactor redactor, String workspaceId) throws Exception {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO media_processing_jobs (tenant_id,job_id,request_id,artifact_id,job_type,provider_id,"
                        + "status,created_at,result_json,failure_code,version,principal_id,workspace_id) "
                        + "VALUES (?,?,?,?,'VISION','fixture-provider','ACCEPTED',?,'{}','',1,?,?) "
                        + "ON CONFLICT (tenant_id,job_id) DO NOTHING")) {
            insert.setString(1, event.tenantId());
            insert.setString(2, event.aggregateId());
            insert.setString(3, "request-" + event.aggregateId());
            insert.setString(4, "artifact-" + event.aggregateId());
            insert.setLong(5, event.occurredAt().toEpochMilli());
            insert.setString(6, event.principalId());
            insert.setString(7, workspaceId);
            insert.executeUpdate();
        }
        PostgresqlMediaLifecycleOutboxWriter.insert(
                connection, mapper, event, redactor, 0, workspaceId);
    }

    private static EventEnvelope<?> nativeEnvelope(MediaPublicLifecycleEvent event, String trustedTenantId) {
        return new EventEnvelope<>(SimpleEventId.of(event.eventRef()), event.toPayload(),
                event.occurredAt().toEpochMilli(), MediaLifecycleEventConsumer.TOPIC,
                event.eventType().wireName(), MediaPublicLifecycleEvent.SCHEMA_VERSION,
                "media-runtime", trustedTenantId, event.correlationRef(), MediaPublicLifecycleEvent.SCHEMA_URI,
                event.aggregateRef(), event.eventRef(), Map.of(), "application/json");
    }

    private static MediaLifecycleEventConsumer consumer(
            MediaAwsPostgresqlRuntimeState state, MediaLifecycleEventConsumer.Authorization authorization,
            PostgresqlMediaLifecycleProjectionStore projection) {
        return new MediaLifecycleEventConsumer(state.lifecycleIdentifierRedactor(), authorization, projection,
                (consumerPrincipal, tenantId, jobRef) -> Optional.empty());
    }

    private static MediaNativeLifecycleFeedContracts.Scope projectionScope(
            MediaNativeLifecycleFeedContracts.Scope source) {
        Instant now = Instant.now();
        return new MediaNativeLifecycleFeedContracts.Scope(source.principal(), source.identityEpoch(),
                source.workspaceId(), MediaNativeLifecycleFeedContracts.LIFECYCLE_PROJECTION_APPLY_SCOPE,
                source.membershipRevision(),
                now, source.membershipExpiresAt());
    }

    private static void assertProjectionReceipt(
            String tenant, String eventRef, String aggregateRef, long aggregateVersion) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement receipts = connection.prepareStatement(
                     "SELECT aggregate_type,aggregate_ref,aggregate_version FROM media_lifecycle_projection_receipts "
                             + "WHERE tenant_id=? AND event_ref=?")) {
            receipts.setString(1, tenant);
            receipts.setString(2, eventRef);
            try (var rows = receipts.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString("aggregate_type")).isEqualTo("job");
                assertThat(rows.getString("aggregate_ref")).isEqualTo(aggregateRef);
                assertThat(rows.getLong("aggregate_version")).isEqualTo(aggregateVersion);
                assertThat(rows.next()).isFalse();
            }
        }
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement counts = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_lifecycle_projection_receipts WHERE tenant_id=?")) {
            counts.setString(1, tenant);
            try (var rows = counts.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isEqualTo(1);
            }
        }
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement head = connection.prepareStatement(
                     "SELECT aggregate_version FROM media_lifecycle_projection_heads "
                             + "WHERE tenant_id=? AND aggregate_type='job' AND aggregate_ref=?")) {
            head.setString(1, tenant);
            head.setString(2, aggregateRef);
            try (var rows = head.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isEqualTo(aggregateVersion);
                assertThat(rows.next()).isFalse();
            }
        }
    }

    private static boolean awaitDatabaseLockWait(Connection observer, String applicationName) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            try (PreparedStatement query = observer.prepareStatement(
                    "SELECT wait_event_type FROM pg_stat_activity WHERE application_name=? AND state='active'")) {
                query.setString(1, applicationName);
                try (var rows = query.executeQuery()) {
                    if (rows.next() && "Lock".equals(rows.getString(1))) return true;
                }
            }
            Thread.sleep(10);
        }
        return false;
    }

    private static void createBucket(String bucket) {
        try (S3Client client = S3Client.builder()
                .endpointOverride(LOCALSTACK.getEndpointOverride(S3))
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
    }
}
