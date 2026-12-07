package com.ghatana.media.provider.aws;

import com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleEventConsumer;
import com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleProjectionStoreFactory;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** Durable, workspace/subscription-scoped replay receipt and aggregate-version fence for lifecycle observations. */
public final class PostgresqlMediaLifecycleProjectionStore
        implements MediaLifecycleProjectionStoreFactory.Store {
    private static final Set<String> AGGREGATE_TYPES = Set.of("upload", "artifact", "job", "stream");
    private static final Pattern REDACTED_REF = Pattern.compile("r1_[0-9a-f]{64}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    private final MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    @Override
    public boolean ready() {
        try { return !closed.get() && state.ready(); }
        catch (RuntimeException unavailable) { return false; }
    }

    @Override
    public com.ghatana.media.runtime.MediaLifecycleIdentifierRedactor identifierRedactor() {
        ensureOpen();
        return state.lifecycleIdentifierRedactor();
    }

    @Override
    public MediaLifecycleEventConsumer.ProjectionDisposition apply(
            String tenantId, String aggregateType, String aggregateRef, long aggregateVersion, String eventRef) {
        ensureOpen();
        throw new MediaLifecycleEventConsumer.FingerprintAwareReplayUnsupportedException();
    }

    @Override
    public MediaLifecycleEventConsumer.ProjectionDisposition apply(
            String tenantId, String aggregateType, String aggregateRef, long aggregateVersion,
            String eventRef, String payloadFingerprint) {
        ensureOpen();
        throw new MediaLifecycleEventConsumer.WorkspaceScopedReplayUnsupportedException();
    }

    @Override
    public MediaLifecycleEventConsumer.ProjectionDisposition apply(
            Scope scope, String subscriptionId,
            String aggregateType, String aggregateRef, long aggregateVersion,
            String eventRef, String payloadFingerprint) {
        ensureOpen();
        validate(scope, subscriptionId, aggregateType, aggregateRef, aggregateVersion, eventRef, payloadFingerprint);
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                lockEventIdentity(connection, scope, subscriptionId, eventRef);
                Receipt existing = findReceipt(connection, scope, subscriptionId, eventRef);
                if (existing != null) {
                    connection.commit();
                    return existing.matches(aggregateType, aggregateRef, aggregateVersion, payloadFingerprint)
                            ? MediaLifecycleEventConsumer.ProjectionDisposition.DUPLICATE
                            : MediaLifecycleEventConsumer.ProjectionDisposition.CONFLICTING_REPLAY;
                }

                lockAggregateHead(connection, scope, subscriptionId, aggregateType, aggregateRef);
                long currentVersion = currentAggregateVersion(connection, scope, subscriptionId, aggregateType, aggregateRef);
                if (aggregateVersion <= currentVersion) {
                    connection.commit();
                    return MediaLifecycleEventConsumer.ProjectionDisposition.OUT_OF_ORDER;
                }

                insertReceipt(connection, scope, subscriptionId, aggregateType, aggregateRef,
                        aggregateVersion, eventRef, payloadFingerprint);
                updateAggregateVersion(connection, scope, subscriptionId, aggregateType, aggregateRef,
                        currentVersion, aggregateVersion);
                connection.commit();
                return MediaLifecycleEventConsumer.ProjectionDisposition.APPLIED;
            } catch (SQLException | RuntimeException failure) {
                rollback(connection, failure);
                if (failure instanceof SQLException sqlFailure) {
                    throw databaseFailure("apply workspace lifecycle projection", sqlFailure);
                }
                throw failure;
            }
        } catch (SQLException failure) {
            throw databaseFailure("open workspace lifecycle projection transaction", failure);
        }
    }

    /** Serialize first-seen event IDs within their exact workspace subscription partition. */
    private static void lockEventIdentity(Connection connection,
            Scope scope,
            String subscriptionId, String eventRef) throws SQLException {
        String lockKey = scope.tenantId().length() + ":" + scope.tenantId()
                + scope.workspaceId().length() + ":" + scope.workspaceId()
                + subscriptionId.length() + ":" + subscriptionId + eventRef;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
            statement.setString(1, lockKey);
            statement.execute();
        }
    }

    private static void lockAggregateHead(Connection connection,
            Scope scope, String subscriptionId,
            String aggregateType, String aggregateRef) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO media_lifecycle_projection_heads
                    (tenant_id, workspace_id, subscription_id, aggregate_type, aggregate_ref, aggregate_version)
                VALUES (?, ?, ?, ?, ?, 0)
                ON CONFLICT (tenant_id, workspace_id, subscription_id, aggregate_type, aggregate_ref) DO NOTHING
                """)) {
            insert.setString(1, scope.tenantId());
            insert.setString(2, scope.workspaceId());
            insert.setString(3, subscriptionId);
            insert.setString(4, aggregateType);
            insert.setString(5, aggregateRef);
            insert.executeUpdate();
        }
        try (PreparedStatement lock = connection.prepareStatement("""
                SELECT aggregate_version FROM media_lifecycle_projection_heads
                WHERE tenant_id=? AND workspace_id=? AND subscription_id=? AND aggregate_type=? AND aggregate_ref=? FOR UPDATE
                """)) {
            lock.setString(1, scope.tenantId());
            lock.setString(2, scope.workspaceId());
            lock.setString(3, subscriptionId);
            lock.setString(4, aggregateType);
            lock.setString(5, aggregateRef);
            try (ResultSet rows = lock.executeQuery()) {
                if (!rows.next()) throw new SQLException("Lifecycle aggregate head was not created");
            }
        }
    }

    private static long currentAggregateVersion(Connection connection,
            Scope scope, String subscriptionId,
            String aggregateType, String aggregateRef) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT aggregate_version FROM media_lifecycle_projection_heads
                WHERE tenant_id=? AND workspace_id=? AND subscription_id=? AND aggregate_type=? AND aggregate_ref=?
                """)) {
            statement.setString(1, scope.tenantId());
            statement.setString(2, scope.workspaceId());
            statement.setString(3, subscriptionId);
            statement.setString(4, aggregateType);
            statement.setString(5, aggregateRef);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) throw new SQLException("Lifecycle aggregate head disappeared while locked");
                return rows.getLong(1);
            }
        }
    }

    private static Receipt findReceipt(Connection connection,
            Scope scope,
            String subscriptionId, String eventRef) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT aggregate_type, aggregate_ref, aggregate_version, payload_fingerprint
                FROM media_lifecycle_projection_receipts
                WHERE tenant_id=? AND workspace_id=? AND subscription_id=? AND event_ref=?
                """)) {
            statement.setString(1, scope.tenantId());
            statement.setString(2, scope.workspaceId());
            statement.setString(3, subscriptionId);
            statement.setString(4, eventRef);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next()
                        ? new Receipt(rows.getString(1), rows.getString(2), rows.getLong(3), rows.getString(4))
                        : null;
            }
        }
    }

    private static void insertReceipt(Connection connection,
            Scope scope, String subscriptionId,
            String aggregateType, String aggregateRef, long aggregateVersion,
            String eventRef, String payloadFingerprint) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO media_lifecycle_projection_receipts
                    (tenant_id, workspace_id, subscription_id, event_ref, aggregate_type, aggregate_ref,
                     aggregate_version, payload_fingerprint)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            statement.setString(1, scope.tenantId());
            statement.setString(2, scope.workspaceId());
            statement.setString(3, subscriptionId);
            statement.setString(4, eventRef);
            statement.setString(5, aggregateType);
            statement.setString(6, aggregateRef);
            statement.setLong(7, aggregateVersion);
            statement.setString(8, payloadFingerprint);
            statement.executeUpdate();
        }
    }

    private static void updateAggregateVersion(Connection connection,
            Scope scope, String subscriptionId,
            String aggregateType, String aggregateRef,
            long expectedVersion, long nextVersion) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE media_lifecycle_projection_heads SET aggregate_version=?
                WHERE tenant_id=? AND workspace_id=? AND subscription_id=? AND aggregate_type=? AND aggregate_ref=?
                    AND aggregate_version=?
                """)) {
            statement.setLong(1, nextVersion);
            statement.setString(2, scope.tenantId());
            statement.setString(3, scope.workspaceId());
            statement.setString(4, subscriptionId);
            statement.setString(5, aggregateType);
            statement.setString(6, aggregateRef);
            statement.setLong(7, expectedVersion);
            if (statement.executeUpdate() != 1) throw new SQLException("Lifecycle aggregate head changed while locked");
        }
    }

    private static void validate(String tenantId, String aggregateType, String aggregateRef, long aggregateVersion,
            String eventRef, String payloadFingerprint) {
        if (tenantId == null || tenantId.isBlank() || tenantId.length() > 512) {
            throw new IllegalArgumentException("tenantId must be a bounded trusted identity");
        }
        if (!AGGREGATE_TYPES.contains(aggregateType)) {
            throw new IllegalArgumentException("aggregateType is outside the lifecycle ABI");
        }
        if (aggregateRef == null || !REDACTED_REF.matcher(aggregateRef).matches()) {
            throw new IllegalArgumentException("aggregateRef must be a public redacted reference");
        }
        if (eventRef == null || !REDACTED_REF.matcher(eventRef).matches()) {
            throw new IllegalArgumentException("eventRef must be a public redacted reference");
        }
        if (aggregateVersion < 1) throw new IllegalArgumentException("aggregateVersion must be positive");
        if (payloadFingerprint == null || !SHA256.matcher(payloadFingerprint).matches()) {
            throw new IllegalArgumentException("payloadFingerprint must be a lowercase SHA-256 value");
        }
    }

    private static void validate(
            Scope scope, String subscriptionId,
            String aggregateType, String aggregateRef, long aggregateVersion,
            String eventRef, String payloadFingerprint) {
        Objects.requireNonNull(scope, "scope");
        if (!scope.hasWorkspaceEvidence()) {
            throw new IllegalArgumentException("workspace subscription evidence is required");
        }
        Instant now = Instant.now();
        if (scope.checkedAt().isAfter(now.plusSeconds(5))
                || scope.checkedAt().isBefore(now.minusSeconds(30))
                || !scope.membershipExpiresAt().isAfter(now)) {
            throw new IllegalArgumentException("workspace subscription evidence is stale");
        }
        validate(scope.tenantId(), aggregateType, aggregateRef, aggregateVersion, eventRef, payloadFingerprint);
        if (scope.workspaceId().length() > 512 || subscriptionId == null || subscriptionId.isBlank()
                || subscriptionId.length() > 512 || !subscriptionId.equals(subscriptionId.strip())
                || subscriptionId.chars().anyMatch(Character::isISOControl) || scope.principalId().length() > 512
                || scope.operationScope().length() > 512 || scope.membershipRevision().length() > 512) {
            throw new IllegalArgumentException("workspace subscriber identities must be bounded");
        }
    }

    private static RuntimeException databaseFailure(String operation, SQLException failure) {
        return new IllegalStateException("Unable to " + operation + " in Media PostgreSQL", failure);
    }

    private static void rollback(Connection connection, Throwable failure) {
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("Media lifecycle projection store is closed");
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) state.release();
    }

    private record Receipt(String aggregateType, String aggregateRef, long aggregateVersion,
            String payloadFingerprint) {
        boolean matches(String type, String ref, long version, String fingerprint) {
            return Objects.equals(aggregateType, type) && Objects.equals(aggregateRef, ref)
                    && aggregateVersion == version && Objects.equals(payloadFingerprint, fingerprint);
        }
    }
}
