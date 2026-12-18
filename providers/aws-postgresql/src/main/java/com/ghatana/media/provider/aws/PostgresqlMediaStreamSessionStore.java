package com.ghatana.media.provider.aws;

import tools.jackson.core.type.TypeReference;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaRuntimeContracts.CaptureFrameProof;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamSessionStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrameModality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionReadSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamLeaseAuthority;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamTerminalFrameOutcome;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamTerminalFrameReceipt;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamCloseAcknowledgement;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.ghatana.media.runtime.MediaRuntimeContracts.SourcePresentationTime;
import com.ghatana.media.runtime.MediaRuntimeContracts.SourcePresentationTimeStatus;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * PostgreSQL-backed leased and ordered Media stream-session store.
 *
 * @doc.type class
 * @doc.purpose Provide Postgresql Media Stream Session Store behavior
 * @doc.layer product
 * @doc.pattern Repository
 */
public final class PostgresqlMediaStreamSessionStore implements MediaStreamSessionStore {
    private final MediaAwsPostgresqlRuntimeState state;
    private final Clock clock;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public PostgresqlMediaStreamSessionStore() {
        this(Clock.systemUTC());
    }

    PostgresqlMediaStreamSessionStore(Clock clock) {
        this.clock = java.util.Objects.requireNonNull(clock, "clock");
        this.state = MediaAwsPostgresqlRuntimeState.acquire();
    }

    @Override public String storeId() { return "postgresql"; }
    @Override public boolean supportsSourcePresentationTimeCheckpoint() { return true; }
    @Override public boolean supportsPerFrameModalityCheckpoint() { return true; }
    @Override public boolean supportsAtomicStreamOpenedLifecycleEvent() { return true; }

    @Override public void requireCurrentLeaseForDispatch(StreamSession expected) {
        ensureOpen();
        if (expected == null || expected.leaseAuthority() == null || expected.inFlightSequence() == null
                || expected.finality() != StreamFinality.NONE
                || expected.state() != StreamState.CONNECTED && expected.state() != StreamState.DEGRADED) {
            throw new IllegalArgumentException("An exact fenced stream reservation is required");
        }
        try (Connection connection = state.connection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                StreamRow current = read(connection, expected.tenantId(), expected.sessionId(), true);
                Instant now = currentDatabaseTime(connection);
                if (current == null || !current.session().equals(expected)
                        || current.session().leaseExpiresAt() == null
                        || !current.session().leaseExpiresAt().isAfter(now)) {
                    throw new IllegalStateException("Media stream lease fence is stale or expired");
                }
                requireNoProviderCloseReservation(connection, expected);
                connection.commit();
            } catch (SQLException | RuntimeException | Error failure) {
                try { connection.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                throw failure;
            } finally {
                connection.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException failure) {
            throw databaseFailure("check Media stream dispatch lease", failure);
        }
    }

    @Override
    public StreamSession create(StreamSession session, String connectionTokenHash) {
        return createInternal(session, connectionTokenHash, null, null, null);
    }

    @Override
    public StreamSession createWithLifecycleIntent(
            StreamSession session, String connectionTokenHash, MediaLifecycleEventIntent event) {
        return createWithLifecycleIntent(session, connectionTokenHash, event, null);
    }

    @Override
    public StreamSession createWithLifecycleIntent(
            StreamSession session, String connectionTokenHash, MediaLifecycleEventIntent event,
            String workspaceId) {
        validateStreamOpenedIntent(session, event);
        return createInternal(session, connectionTokenHash, event, workspaceId, null);
    }

    @Override public StreamSession createWithLeasePolicy(StreamSession session, String connectionTokenHash,
            MediaLifecycleEventIntent event, String workspaceId, int reconnectBudget) {
        if (reconnectBudget < 0 || reconnectBudget > 1000 || session.state() != StreamState.OPEN
                || session.reconnectCount() != 0 || session.version() != 1) {
            throw new IllegalArgumentException("Invalid initial stream lease policy");
        }
        if (event != null) validateStreamOpenedIntent(session, event);
        return createInternal(session, connectionTokenHash, event, workspaceId, reconnectBudget);
    }

    private StreamSession createInternal(
            StreamSession session, String connectionTokenHash, MediaLifecycleEventIntent event, String workspaceId,
            Integer reconnectBudget) {
        ensureOpen();
        java.util.Objects.requireNonNull(session, "session");
        requireHash(connectionTokenHash);
        if (session.leaseAuthority() != null || session.finality() != StreamFinality.NONE || session.inFlightSequence() != null
                || session.inFlightFrameModality() != null || session.lastFrameModality() != null) {
            throw new IllegalArgumentException("New Media stream sessions cannot contain provider outcome state");
        }
        if (session.sourceVersion() != null) {
            throw new IllegalArgumentException("New Media stream sessions cannot contain a source checkpoint");
        }
        if (session.sourcePresentationTime() != null) {
            throw new IllegalArgumentException("New Media stream sessions cannot contain source presentation time");
        }
        if (session.leaseExpiresAt() == null) {
            throw new IllegalArgumentException("New Media stream sessions require a connection lease");
        }
        StreamSession persistable = persistedPrecision(new StreamSession(
                session.tenantId(), session.sessionId(), session.principalId(), session.streamKind(),
                session.providerId(), session.state(), session.lastSequence(), session.bufferedBytes(),
                session.maximumBufferedBytes(), session.reconnectCount(), session.leaseExpiresAt(),
                session.createdAt(), session.updatedAt(), session.closedAt(), session.metadata(),
                session.version(), connectionTokenHash, session.acknowledgementRevision(), session.finality(),
                session.inFlightSequence(), session.inFlightAttemptId(), null, null, null,
                session.clockDomainRef(), session.sourceRef(), session.sequenceStart(), null, null));
        if (reconnectBudget != null) {
            persistable = persistable.withLeaseAuthority(new StreamLeaseAuthority(
                    java.util.UUID.randomUUID().toString(), 1, reconnectBudget));
        }
        try (Connection connection = state.connection()) {
            if (event == null) {
                insertSession(connection, persistable, connectionTokenHash, workspaceId);
                return persistable;
            }
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                persistable = withCreatedAt(persistable, currentDatabaseTime(connection));
                insertSession(connection, persistable, connectionTokenHash, workspaceId);
                PostgresqlMediaLifecycleOutboxWriter.insertIntent(
                        connection, state.mapper(), event.withOccurredAt(persistable.createdAt()),
                        state.lifecycleIdentifierRedactor(), workspaceId);
                connection.commit();
                return persistable;
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            } finally {
                connection.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException failure) {
            if ("23505".equals(failure.getSQLState())) {
                throw new IllegalStateException(event == null
                        ? "Media stream session already exists"
                        : "Media stream session or lifecycle event identity already exists", failure);
            }
            throw databaseFailure("create Media stream session", failure);
        }
    }

    private void insertSession(
            Connection connection, StreamSession session, String connectionTokenHash, String workspaceId)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO media_stream_sessions "
                        + "(tenant_id,session_id,principal_id,stream_kind,provider_id,state,connection_token_hash,"
                        + "lease_owner,lease_expires_at,last_sequence,buffered_bytes,maximum_buffered_bytes,"
                        + "reconnect_count,created_at,updated_at,closed_at,metadata_json,version,"
                        + "sequence_token_hash,acknowledgement_revision,finality,in_flight_sequence,"
                        + "in_flight_attempt_id,source_version,source_cursor,clock_domain_ref,source_pts_status,source_pts_ticks,"
                        + "source_pts_timebase_numerator,source_pts_timebase_denominator,source_pts_clock_id,"
                        + "source_pts_unknown_reason,source_ref,sequence_start,in_flight_frame_modality,"
                        + "last_frame_modality,workspace_id,lease_authority_version,lease_fencing_token,reconnect_budget_remaining,"
                        + "lease_authority_expires_at,lease_authority_reconnect_count,frame_lease_fencing_token) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            bindInsert(statement, session, connectionTokenHash);
            statement.setString(37, workspaceId);
            bindLeaseAuthority(statement, 38, session.leaseAuthority());
            bindLeaseBindings(statement, 41, session);
            statement.executeUpdate();
        }
    }

    private static void validateStreamOpenedIntent(StreamSession session, MediaLifecycleEventIntent event) {
        java.util.Objects.requireNonNull(session, "session");
        java.util.Objects.requireNonNull(event, "event");
        Map<String, Object> expectedPayload = Map.of(
                "streamSessionId", session.sessionId(),
                "streamKind", session.streamKind().name(),
                "streamState", StreamState.OPEN.name());
        if (session.state() != StreamState.OPEN || session.version() < 1
                || !event.eventId().equals(
                        "media:media.stream.opened:" + session.sessionId() + ":" + session.version())
                || !event.eventType().equals("media.stream.opened")
                || !event.eventVersion().equals(MediaLifecycleEventIntent.EVENT_VERSION)
                || !event.tenantId().equals(session.tenantId())
                || (!event.principalRef().isEmpty() && !event.principalRef().equals(session.principalId()))
                || !event.aggregateType().equals("stream-session")
                || !event.aggregateId().equals(session.sessionId())
                || event.aggregateVersion() != session.version()
                || !java.util.Set.of("INTERNAL", "CONFIDENTIAL", "RESTRICTED")
                        .contains(event.dataClassification())
                || !event.payload().equals(expectedPayload)) {
            throw new IllegalArgumentException(
                    "Stream-open lifecycle event must exactly match the new OPEN session and P1 payload");
        }
    }

    private static StreamSession withCreatedAt(StreamSession session, Instant createdAt) {
        return persistedPrecision(new StreamSession(
                session.tenantId(), session.sessionId(), session.principalId(), session.streamKind(),
                session.providerId(), session.state(), session.lastSequence(), session.bufferedBytes(),
                session.maximumBufferedBytes(), session.reconnectCount(), session.leaseExpiresAt(),
                createdAt, createdAt, session.closedAt(), session.metadata(), session.version(),
                session.sequenceTokenHash(), session.acknowledgementRevision(), session.finality(),
                session.inFlightSequence(), session.inFlightAttemptId(), session.sourceVersion(),
                session.sourceCursor(), session.sourcePresentationTime(), session.clockDomainRef(),
                session.sourceRef(), session.sequenceStart(), session.inFlightFrameModality(),
                session.lastFrameModality())).withLeaseAuthority(session.leaseAuthority());
    }

    @Override
    public Optional<StreamSession> find(String tenantId, String sessionId) {
        ensureOpen();
        try (Connection connection = state.connection()) {
            StreamRow row = read(connection, tenantId, sessionId, false);
            return row == null ? Optional.empty() : Optional.of(row.session());
        } catch (SQLException failure) {
            throw databaseFailure("find Media stream session", failure);
        }
    }

    @Override
    public Optional<String> lifecycleWorkspaceId(String tenantId, String sessionId) {
        ensureOpen();
        try (Connection connection = state.connection();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT workspace_id FROM media_stream_sessions WHERE tenant_id=? AND session_id=?")) {
            query.setString(1, tenantId);
            query.setString(2, sessionId);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return Optional.empty();
                return Optional.ofNullable(row.getString(1));
            }
        } catch (SQLException failure) {
            throw databaseFailure("read Media stream lifecycle workspace", failure);
        }
    }

    @Override
    public Optional<String> streamWorkspaceId(String tenantId, String principalId, String sessionId) {
        ensureOpen();
        requireScopedIdentity(tenantId, principalId, sessionId);
        try (Connection connection = state.connection();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT workspace_id FROM media_stream_sessions WHERE tenant_id=? AND principal_id=? AND session_id=?")) {
            query.setString(1, tenantId);
            query.setString(2, principalId);
            query.setString(3, sessionId);
            try (ResultSet row = query.executeQuery()) {
                return row.next() ? Optional.ofNullable(row.getString(1)) : Optional.empty();
            }
        } catch (SQLException failure) {
            throw databaseFailure("read owner-scoped Media stream workspace", failure);
        }
    }

    @Override
    public Optional<StreamSessionReadSnapshot> readStateSnapshot(
            String tenantId, String principalId, String sessionId) {
        ensureOpen();
        requireScopedIdentity(tenantId, principalId, sessionId);
        try (Connection connection = state.connection()) {
            boolean postgres = connection.getMetaData().getDatabaseProductName()
                    .toLowerCase(java.util.Locale.ROOT).contains("postgresql");
            String observedAtExpression = postgres ? "statement_timestamp()" : "CURRENT_TIMESTAMP";
            String sql = "SELECT state,version," + observedAtExpression + " AS observed_at "
                    + "FROM media_stream_sessions WHERE tenant_id=? AND session_id=? AND principal_id=?";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, tenantId);
                statement.setString(2, sessionId);
                statement.setString(3, principalId);
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next()) return Optional.empty();
                    long version = result.getLong("version");
                    boolean missingVersion = result.wasNull();
                    java.sql.Timestamp observedAt = result.getTimestamp("observed_at");
                    if (missingVersion || observedAt == null || version < 1) {
                        throw new IllegalStateException("Media stream state snapshot is incomplete");
                    }
                    return Optional.of(new StreamSessionReadSnapshot(
                            sessionId, result.getString("state"), version, observedAt.toInstant()));
                }
            }
        } catch (SQLException failure) {
            throw databaseFailure("read exact Media stream state snapshot", failure);
        }
    }

    private static void requireScopedIdentity(String tenantId, String principalId, String sessionId) {
        if (tenantId == null || tenantId.isBlank() || principalId == null || principalId.isBlank()
                || sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("tenant, principal, and session identity are required");
        }
    }

    @Override
    public StreamSession connect(StreamSession expected, String tokenHash, Instant leaseExpiresAt) {
        ensureOpen();
        java.util.Objects.requireNonNull(expected, "expected");
        java.util.Objects.requireNonNull(leaseExpiresAt, "leaseExpiresAt");
        requireHash(tokenHash);
        if (!leaseExpiresAt.isAfter(clock.instant())) {
            throw new IllegalArgumentException("Media stream lease must expire in the future");
        }
        if (!tokenMatches(expected.tenantId(), expected.sessionId(), tokenHash)) {
            throw new SecurityException("Invalid media stream connection token");
        }
        if (expected.inFlightSequence() != null) {
            // A reconnect can be retried after the first recovery persisted UNKNOWN. Keep that
            // durable observation and attempt identity stable; never rewrite UNKNOWN or replay.
            if (expected.finality() == StreamFinality.NONE) {
                try {
                    markFrameOutcomeUnknown(expected);
                } catch (IllegalStateException failure) {
                    if (!"Media stream session version or ownership changed".equals(failure.getMessage())
                            || !sameUnknownReservation(expected)) {
                        throw failure;
                    }
                }
            }
            throw new IllegalStateException("Media stream provider outcome is unknown; frame replay is blocked");
        }
        if (expected.state() != StreamState.OPEN
                && expected.state() != StreamState.CONNECTED
                && expected.state() != StreamState.DEGRADED) {
            throw new IllegalStateException("Media stream state cannot connect: " + expected.state());
        }
        try (Connection connection = state.connection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                StreamRow current = read(connection, expected.tenantId(), expected.sessionId(), true);
                if (current == null || !current.session().equals(expected)) {
                    throw new IllegalStateException("Media stream session version or ownership changed");
                }
                if (expected.leaseAuthority() != null && expected.state() != StreamState.OPEN
                        && expected.leaseAuthority().reconnectBudgetRemaining() == 0) {
                    throw new IllegalStateException("Media stream reconnect budget exhausted");
                }
                if (!MessageDigest.isEqual(
                        current.tokenHash().getBytes(StandardCharsets.UTF_8),
                        tokenHash.getBytes(StandardCharsets.UTF_8))) {
                    throw new SecurityException("Invalid media stream connection token");
                }
                requireNoProviderCloseReservation(connection, expected);
                // The row lock serializes this sample after any competing writer. The SQL
                // UPDATE also applies PostgreSQL's wall clock after the lock is acquired.
                Instant now = currentDatabaseTime(connection);
                if (!leaseExpiresAt.isAfter(now)) {
                    throw new IllegalArgumentException("Media stream lease must expire in the future");
                }
                if (current.session().leaseExpiresAt() == null
                        || !current.session().leaseExpiresAt().isAfter(now)) {
                    throw new IllegalStateException("Media stream connection lease is absent or expired");
                }
                StreamSession updated = persistedPrecision(new StreamSession(
                        expected.tenantId(), expected.sessionId(), expected.principalId(), expected.streamKind(),
                        expected.providerId(), StreamState.CONNECTED, expected.lastSequence(), expected.bufferedBytes(),
                        expected.maximumBufferedBytes(), expected.reconnectCount() + 1, leaseExpiresAt,
                        expected.createdAt(), now, null, expected.metadata(), expected.version() + 1,
                        expected.sequenceTokenHash(), expected.acknowledgementRevision() + 1, expected.finality(),
                        null, "", expected.sourceVersion(), expected.sourceCursor(),
                        expected.sourcePresentationTime(), expected.clockDomainRef(), expected.sourceRef(), expected.sequenceStart(),
                        expected.inFlightFrameModality(), expected.lastFrameModality()))
                        .withLeaseAuthority(nextLeaseAuthority(
                                expected.leaseAuthority(), expected.state() == StreamState.OPEN ? 0 : 1));
                update(connection, expected, updated, "connection_token_hash=?",
                        statement -> statement.setString(1, tokenHash), true, now,
                        "Media stream connection lease is absent or expired");
                StreamRow committed = read(connection, expected.tenantId(), expected.sessionId(), false);
                if (committed == null) {
                    throw new IllegalStateException("Media stream session disappeared during connection");
                }
                connection.commit();
                return committed.session();
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            } finally {
                connection.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException failure) {
            throw databaseFailure("connect Media stream session", failure);
        }
    }

    private Instant currentDatabaseTime(Connection connection) throws SQLException {
        if (connection.getMetaData().getDatabaseProductName().toLowerCase(java.util.Locale.ROOT)
                .contains("postgresql")) {
            try (PreparedStatement statement = connection.prepareStatement("SELECT clock_timestamp()");
                 ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new SQLException("PostgreSQL clock query returned no row");
                return result.getTimestamp(1).toInstant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            }
        }
        return clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
    }

    @Override
    public StreamSession renewLease(
            StreamSession expected,
            String tokenHash,
            long sequenceStart,
            Instant leaseExpiresAt) {
        ensureOpen();
        java.util.Objects.requireNonNull(expected, "expected");
        java.util.Objects.requireNonNull(leaseExpiresAt, "leaseExpiresAt");
        requireHash(tokenHash);
        Instant persistedLeaseExpiry = persistedMillis(leaseExpiresAt, "leaseExpiresAt");
        try (Connection connection = state.connection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                // Serialize renewal with frame/reconnect writes, then sample the owning store's
                // clock. Sampling before the row lock would let a renewal waiting on another
                // writer pass an already-expired lease using a stale application timestamp.
                StreamRow currentRow = read(connection, expected.tenantId(), expected.sessionId(), true);
                Instant now = currentDatabaseTime(connection);
                if (currentRow == null || !currentRow.session().equals(expected)) {
                    throw new IllegalStateException("Media stream lease version or ownership changed");
                }
                if (!MessageDigest.isEqual(
                        currentRow.tokenHash().getBytes(StandardCharsets.UTF_8),
                        tokenHash.getBytes(StandardCharsets.UTF_8))) {
                    throw new SecurityException("Invalid media stream connection token");
                }
                requireNoProviderCloseReservation(connection, expected);
                validateLeaseRenewal(currentRow.session(), sequenceStart, persistedLeaseExpiry, now);
                StreamSession renewedSession = persistedPrecision(new StreamSession(
                        expected.tenantId(), expected.sessionId(), expected.principalId(), expected.streamKind(),
                        expected.providerId(), expected.state(), expected.lastSequence(), expected.bufferedBytes(),
                        expected.maximumBufferedBytes(), expected.reconnectCount(), persistedLeaseExpiry,
                        expected.createdAt(), now, expected.closedAt(), expected.metadata(), expected.version() + 1,
                        expected.sequenceTokenHash(), expected.acknowledgementRevision(), expected.finality(),
                        expected.inFlightSequence(), expected.inFlightAttemptId(),
                        expected.sourceVersion(), expected.sourceCursor(), expected.sourcePresentationTime(),
                        expected.clockDomainRef(), expected.sourceRef(), expected.sequenceStart(),
                        expected.inFlightFrameModality(), expected.lastFrameModality()))
                        .withLeaseAuthority(nextLeaseAuthority(expected.leaseAuthority(), 0));
                update(connection, expected, renewedSession, null, null, true, now,
                        "Expired Media stream lease cannot be renewed");
                StreamRow renewed = read(connection, expected.tenantId(), expected.sessionId(), false);
                if (renewed == null) {
                    throw new IllegalStateException("Media stream session disappeared during lease renewal");
                }
                connection.commit();
                return renewed.session();
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            } finally {
                connection.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException failure) {
            throw databaseFailure("renew Media stream lease", failure);
        }
    }

    private static void validateLeaseRenewal(
            StreamSession current, long sequenceStart, Instant leaseExpiresAt, Instant now) {
        if (current.state() != StreamState.CONNECTED && current.state() != StreamState.DEGRADED) {
            throw new IllegalStateException("Only a connected Media stream lease can be renewed");
        }
        if (current.leaseExpiresAt() == null || !current.leaseExpiresAt().isAfter(now)) {
            throw new IllegalStateException("Expired Media stream lease cannot be renewed");
        }
        if (current.finality() != StreamFinality.NONE || current.inFlightSequence() != null) {
            throw new IllegalStateException("Media stream with terminal or unresolved frame state cannot renew");
        }
        if (current.lastSequence() == Long.MAX_VALUE || sequenceStart != current.lastSequence() + 1) {
            throw new IllegalArgumentException("Media stream renewal sequence must be the exact next sequence");
        }
        if (!leaseExpiresAt.isAfter(current.leaseExpiresAt())) {
            throw new IllegalArgumentException("Renewed Media stream lease must extend the current expiry");
        }
        try {
            if (!leaseExpiresAt.isAfter(now)
                    || java.time.Duration.between(now, leaseExpiresAt)
                            .compareTo(java.time.Duration.ofHours(1)) > 0
                    || leaseExpiresAt.isAfter(current.createdAt().plus(java.time.Duration.ofHours(24)))) {
                throw new IllegalArgumentException("Renewed Media stream lease exceeds its bounded horizon");
            }
        } catch (java.time.DateTimeException | ArithmeticException overflow) {
            throw new IllegalArgumentException("Renewed Media stream lease exceeds its bounded horizon", overflow);
        }
    }

    private static Instant persistedMillis(Instant value, String field) {
        try {
            return Instant.ofEpochMilli(value.toEpochMilli());
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException(field + " is outside the supported epoch-millisecond range", overflow);
        }
    }

    private boolean sameUnknownReservation(StreamSession expected) {
        StreamSession current = find(expected.tenantId(), expected.sessionId()).orElse(null);
        return current != null
                && current.tenantId().equals(expected.tenantId())
                && current.sessionId().equals(expected.sessionId())
                && current.finality() == StreamFinality.UNKNOWN
                && java.util.Objects.equals(current.inFlightSequence(), expected.inFlightSequence())
                && current.inFlightAttemptId().equals(expected.inFlightAttemptId())
                && current.inFlightFrameModality() == expected.inFlightFrameModality()
                && current.lastFrameModality() == expected.lastFrameModality();
    }

    @Override
    public StreamSession beginFrame(StreamSession expected, long sequence, String attemptId) {
        return beginFrame(expected, sequence, attemptId, null);
    }

    @Override
    public StreamSession beginFrame(
            StreamSession expected, long sequence, String attemptId, StreamFrameModality modality) {
        return beginFrame(expected, sequence, attemptId, modality, () -> { });
    }

    @Override
    public StreamSession beginFrame(StreamSession expected, long sequence, String attemptId,
                                    StreamFrameModality modality, Runnable revalidateAuthority) {
        java.util.Objects.requireNonNull(revalidateAuthority, "revalidateAuthority");
        ensureOpen();
        java.util.Objects.requireNonNull(expected, "expected");
        if (expected.streamKind() != StreamKind.MULTIMODAL && modality != null) {
            throw new IllegalArgumentException("Per-frame modality is only valid for MULTIMODAL sessions");
        }
        if (expected.streamKind() == StreamKind.MULTIMODAL
                && (expected.sourceRef() != null || expected.sourceVersion() != null
                        || expected.lastFrameModality() != null)
                && modality == null) {
            throw new IllegalArgumentException("Source-bound MULTIMODAL frames require an exact modality");
        }
        if (expected.state() != StreamState.CONNECTED && expected.state() != StreamState.DEGRADED) {
            throw new IllegalStateException("Media stream must be connected before reserving a frame");
        }
        if (expected.leaseExpiresAt() == null) {
            throw new IllegalStateException("Media stream lease is absent or expired");
        }
        if (expected.finality() != StreamFinality.NONE) {
            throw new IllegalStateException("Media stream finality is already terminal");
        }
        if (expected.inFlightSequence() != null) {
            throw new IllegalStateException("Media stream already has an unresolved provider attempt");
        }
        if (expected.lastSequence() == Long.MAX_VALUE || sequence < 0
                || sequence != expected.lastSequence() + 1) {
            throw new IllegalArgumentException("Media stream frame sequence is not contiguous");
        }
        String boundedAttemptId = requireAttemptId(attemptId);
        return state.withStreamCommitPermit(() -> updateLockedSession(expected, true, now -> {
            revalidateAuthority.run();
            return new StreamSession(
                    expected.tenantId(), expected.sessionId(), expected.principalId(), expected.streamKind(),
                    expected.providerId(), expected.state(), expected.lastSequence(), expected.bufferedBytes(),
                    expected.maximumBufferedBytes(), expected.reconnectCount(), expected.leaseExpiresAt(),
                    expected.createdAt(), now, expected.closedAt(), expected.metadata(),
                    expected.version() + 1, expected.sequenceTokenHash(), expected.acknowledgementRevision(),
                    expected.finality(), sequence, boundedAttemptId, expected.sourceVersion(), expected.sourceCursor(),
                    expected.sourcePresentationTime(), expected.clockDomainRef(), expected.sourceRef(), expected.sequenceStart(),
                    modality, expected.lastFrameModality());
        }));
    }

    @Override
    public StreamSession recordFrame(
            StreamSession expected, long sequence, long bufferedBytes, boolean endOfStream) {
        return recordFrame(expected, sequence, bufferedBytes, endOfStream, null, null, null);
    }

    @Override
    public StreamSession recordFrame(
            StreamSession expected, long sequence, long bufferedBytes, boolean endOfStream,
            String sourceVersion, Long sourceCursor) {
        return recordFrame(expected, sequence, bufferedBytes, endOfStream, sourceVersion, sourceCursor, null);
    }

    @Override
    public StreamSession recordFrame(
            StreamSession expected, long sequence, long bufferedBytes, boolean endOfStream,
            String sourceVersion, Long sourceCursor, SourcePresentationTime sourcePresentationTime) {
        return recordFrame(expected, sequence, bufferedBytes, endOfStream,
                sourceVersion, sourceCursor, sourcePresentationTime,
                expected == null ? null : expected.inFlightFrameModality());
    }

    @Override
    public StreamSession recordFrame(
            StreamSession expected, long sequence, long bufferedBytes, boolean endOfStream,
            String sourceVersion, Long sourceCursor, SourcePresentationTime sourcePresentationTime,
            StreamFrameModality modality) {
        return recordFrame(expected, sequence, bufferedBytes, endOfStream,
                sourceVersion, sourceCursor, sourcePresentationTime, modality, () -> { });
    }

    @Override
    public StreamSession recordFrame(
            StreamSession expected, long sequence, long bufferedBytes, boolean endOfStream,
            String sourceVersion, Long sourceCursor, SourcePresentationTime sourcePresentationTime,
            StreamFrameModality modality, Runnable revalidateAuthority) {
        return commitFrame(expected, sequence, bufferedBytes, endOfStream, sourceVersion, sourceCursor,
                sourcePresentationTime, modality, null, revalidateAuthority);
    }

    @Override
    public StreamSession recordCaptureFrame(StreamSession expected, long sequence, long bufferedBytes,
            String sourceVersion, long sourceCursor, SourcePresentationTime pts, StreamFrameModality modality,
            String fingerprint, Runnable revalidateAuthority) {
        if (fingerprint == null || !fingerprint.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Invalid source capture fingerprint");
        }
        return commitFrame(expected, sequence, bufferedBytes, false, sourceVersion, sourceCursor, pts,
                modality, fingerprint, revalidateAuthority);
    }

    private StreamSession commitFrame(StreamSession expected, long sequence, long bufferedBytes,
            boolean endOfStream, String sourceVersion, Long sourceCursor, SourcePresentationTime sourcePresentationTime,
            StreamFrameModality modality, String fingerprint, Runnable revalidateAuthority) {
        java.util.Objects.requireNonNull(revalidateAuthority, "revalidateAuthority");
        ensureOpen();
        java.util.Objects.requireNonNull(expected, "expected");
        StreamFrameModality reservedModality = expected.inFlightFrameModality();
        if (!java.util.Objects.equals(reservedModality, modality)) {
            throw new IllegalArgumentException("Acknowledged modality does not match its durable reservation");
        }
        if (expected.streamKind() != StreamKind.MULTIMODAL && modality != null) {
            throw new IllegalArgumentException("Per-frame modality is only valid for MULTIMODAL sessions");
        }
        if (expected.streamKind() == StreamKind.MULTIMODAL
                && (expected.sourceRef() != null || expected.sourceVersion() != null
                        || expected.lastFrameModality() != null)
                && modality == null) {
            throw new IllegalArgumentException("Source-bound MULTIMODAL frames require an exact modality");
        }
        if (expected.state() != StreamState.CONNECTED && expected.state() != StreamState.DEGRADED) {
            throw new IllegalStateException("Media stream must be connected before accepting frames");
        }
        if (expected.leaseExpiresAt() == null) {
            throw new IllegalStateException("Media stream lease is absent or expired");
        }
        if (sequence != expected.lastSequence() + 1) {
            throw new IllegalArgumentException("Media stream frame sequence is not contiguous");
        }
        if (!java.util.Objects.equals(expected.inFlightSequence(), sequence)
                || expected.inFlightAttemptId().isBlank()) {
            throw new IllegalStateException("Media stream frame has no durable provider reservation");
        }
        if (bufferedBytes < 0 || bufferedBytes > expected.maximumBufferedBytes()) {
            throw new IllegalStateException("Media stream buffered bytes exceed the configured limit");
        }
        String committedSourceVersion = expected.sourceVersion();
        Long committedSourceCursor = expected.sourceCursor();
        SourcePresentationTime committedPresentationTime = expected.sourcePresentationTime();
        if (endOfStream) {
            if (sourceVersion != null || sourceCursor != null || sourcePresentationTime != null) {
                throw new IllegalArgumentException("Media stream EOS cannot advance a source checkpoint");
            }
        } else {
            boolean videoFrame = expected.streamKind() == StreamKind.VIDEO
                    || (expected.streamKind() == StreamKind.MULTIMODAL
                            && modality == StreamFrameModality.VIDEO);
            if (videoFrame) {
                if ((sourceVersion != null) != (sourcePresentationTime != null)) {
                    throw new IllegalArgumentException(
                            "Source-bound VIDEO modality requires one source presentation-time observation");
                }
                if (sourceVersion != null && expected.clockDomainRef() == null) {
                    throw new IllegalArgumentException(
                            "Source-bound VIDEO frame requires a clockDomainRef bound to its session");
                }
                if (sourcePresentationTime != null
                        && sourcePresentationTime.status() == SourcePresentationTimeStatus.KNOWN
                        && !expected.clockDomainRef().equals(sourcePresentationTime.clockId())) {
                    throw new IllegalArgumentException(
                            "Source presentation-time clockId does not match the session clockDomainRef");
                }
            } else if (sourcePresentationTime != null) {
                throw new IllegalArgumentException("AUDIO stream frames do not carry source presentation time");
            }
            if (sourcePresentationTime != null && (sourceVersion == null
                    || !(expected.streamKind() == StreamKind.VIDEO
                            || expected.streamKind() == StreamKind.MULTIMODAL
                                    && modality == StreamFrameModality.VIDEO))) {
                throw new IllegalArgumentException(
                        "Source presentation time requires a source-bound VIDEO modality frame");
            }
        }
        if (!endOfStream && (sourceVersion != null || sourceCursor != null)) {
            if (sourceVersion == null || sourceCursor == null || sourceCursor < 0
                    || sourceCursor == Long.MAX_VALUE || sourceVersion.isBlank()
                    || sourceVersion.codePointCount(0, sourceVersion.length()) > 384) {
                throw new IllegalArgumentException("Media stream source checkpoint is invalid");
            }
            if (expected.sourceVersion() == null) {
                if (expected.lastSequence() != expected.sequenceStart() - 1) {
                    throw new IllegalStateException("Media stream cannot begin source binding after unbound frames");
                }
            } else if (!expected.sourceVersion().equals(sourceVersion)
                    || expected.sourceCursor() == Long.MAX_VALUE - 1
                    || sourceCursor != expected.sourceCursor() + 1) {
                throw new IllegalStateException("Media stream source checkpoint is not the exact next position");
            }
            committedSourceVersion = sourceVersion;
            committedSourceCursor = sourceCursor;
            committedPresentationTime = expected.streamKind() == StreamKind.MULTIMODAL
                    && modality == StreamFrameModality.AUDIO ? null : sourcePresentationTime;
        } else if (!endOfStream && expected.sourceRef() != null && expected.sourceVersion() == null) {
            throw new IllegalStateException("Source-bound Media stream frame requires its initial source position");
        } else if (expected.sourceVersion() != null && !endOfStream) {
            throw new IllegalStateException("Source-bound Media stream frame requires its next source position");
        }
        if (expected.streamKind() == StreamKind.MULTIMODAL && modality == StreamFrameModality.AUDIO) {
            committedPresentationTime = null;
        }
        if (endOfStream && expected.streamKind() == StreamKind.MULTIMODAL
                && modality == StreamFrameModality.AUDIO) {
            committedPresentationTime = null;
        }
        StreamState target = endOfStream ? StreamState.DRAINING : expected.state();
        String nextSourceVersion = committedSourceVersion;
        Long nextSourceCursor = committedSourceCursor;
        SourcePresentationTime nextPresentationTime = committedPresentationTime;
        return state.withStreamCommitPermit(() -> updateLockedSession(expected, true, fingerprint, now -> {
            // This callback runs only after SELECT FOR UPDATE has matched the full reservation.
            // A refusal leaves the attempt pending so the caller can record UNKNOWN, never an ACK.
            revalidateAuthority.run();
            return new StreamSession(
                    expected.tenantId(), expected.sessionId(), expected.principalId(), expected.streamKind(),
                    expected.providerId(), target, sequence, bufferedBytes, expected.maximumBufferedBytes(),
                    expected.reconnectCount(), expected.leaseExpiresAt(), expected.createdAt(), now,
                    expected.closedAt(), expected.metadata(), expected.version() + 1,
                    expected.sequenceTokenHash(), expected.acknowledgementRevision() + 1, expected.finality(),
                    null, "", nextSourceVersion, nextSourceCursor, nextPresentationTime,
                    expected.clockDomainRef(), expected.sourceRef(), expected.sequenceStart(), null,
                    expected.streamKind() == StreamKind.MULTIMODAL ? modality : null);
        }));
    }

    @Override
    public StreamSession markFrameOutcomeUnknown(StreamSession expected) {
        ensureOpen();
        java.util.Objects.requireNonNull(expected, "expected");
        if (expected.inFlightSequence() == null || expected.inFlightAttemptId().isBlank()) {
            throw new IllegalStateException("Media stream has no unresolved provider attempt");
        }
        if (expected.finality() != StreamFinality.NONE) {
            throw new IllegalStateException("Media stream finality cannot be upgraded or rewritten");
        }
        // Terminal observation is valid after expiry, but only for the exact durable reservation.
        return updateLockedSession(expected, false, now -> new StreamSession(
                expected.tenantId(), expected.sessionId(), expected.principalId(), expected.streamKind(),
                expected.providerId(), StreamState.FAILED, expected.lastSequence(), expected.bufferedBytes(),
                expected.maximumBufferedBytes(), expected.reconnectCount(), expected.leaseExpiresAt(),
                expected.createdAt(), now, now, expected.metadata(), expected.version() + 1,
                expected.sequenceTokenHash(), expected.acknowledgementRevision() + 1,
                StreamFinality.UNKNOWN, expected.inFlightSequence(), expected.inFlightAttemptId(),
                expected.sourceVersion(), expected.sourceCursor(), expected.sourcePresentationTime(),
                expected.clockDomainRef(), expected.sourceRef(), expected.sequenceStart(),
                expected.inFlightFrameModality(), expected.lastFrameModality()));
    }

    @Override
    public StreamSession transition(StreamSession expected, StreamState target) {
        ensureOpen();
        java.util.Objects.requireNonNull(expected, "expected");
        java.util.Objects.requireNonNull(target, "target");
        if (!allowed(expected.state(), target)) {
            throw new IllegalStateException(
                    "Invalid Media stream transition " + expected.state() + " -> " + target);
        }
        return updateLockedSession(expected, false, now -> new StreamSession(
                expected.tenantId(), expected.sessionId(), expected.principalId(), expected.streamKind(),
                expected.providerId(), target, expected.lastSequence(), expected.bufferedBytes(),
                expected.maximumBufferedBytes(), expected.reconnectCount(), expected.leaseExpiresAt(),
                expected.createdAt(), now,
                target == StreamState.CLOSED || target == StreamState.FAILED ? now : expected.closedAt(),
                expected.metadata(), expected.version() + 1, expected.sequenceTokenHash(),
                expected.acknowledgementRevision() + 1,
                (target == StreamState.CLOSED || target == StreamState.FAILED)
                        && (expected.finality() == StreamFinality.NONE || expected.inFlightSequence() != null)
                        ? StreamFinality.UNKNOWN : expected.finality(),
                expected.inFlightSequence(), expected.inFlightAttemptId(),
                expected.sourceVersion(), expected.sourceCursor(), expected.sourcePresentationTime(),
                expected.clockDomainRef(), expected.sourceRef(), expected.sequenceStart(),
                expected.inFlightFrameModality(), expected.lastFrameModality()));
    }

    @Override
    public boolean reserveProviderClose(StreamSession expected) {
        ensureOpen();
        java.util.Objects.requireNonNull(expected, "expected");
        try (Connection connection = state.connection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                StreamRow current = read(connection, expected.tenantId(), expected.sessionId(), true);
                if (current == null || !current.session().equals(expected)) {
                    throw new IllegalStateException("Media stream session version or ownership changed");
                }
                boolean terminalUnknownCleanup = expected.state() == StreamState.FAILED
                        && expected.finality() == StreamFinality.UNKNOWN;
                if ((!allowed(expected.state(), StreamState.CLOSED) && !terminalUnknownCleanup)
                        || hasProviderCloseReservation(connection, expected)) {
                    connection.commit();
                    return false;
                }
                try (PreparedStatement insert = connection.prepareStatement("""
                        INSERT INTO media_stream_provider_close_reservations
                            (tenant_id,session_id,reserved_session_version,reserved_at) VALUES (?,?,?,?)
                        """)) {
                    insert.setString(1, expected.tenantId());
                    insert.setString(2, expected.sessionId());
                    insert.setLong(3, expected.version());
                    insert.setLong(4, currentDatabaseTime(connection).toEpochMilli());
                    if (insert.executeUpdate() != 1) throw new SQLException("Media stream close reservation was not stored");
                }
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            } finally {
                connection.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException failure) {
            throw databaseFailure("reserve Media stream provider close", failure);
        }
    }

    private static final String NO_PROVIDER_CLOSE_RESERVED = """
            NOT EXISTS (SELECT 1 FROM media_stream_provider_close_reservations close_reservation
                        WHERE close_reservation.tenant_id=media_stream_sessions.tenant_id
                          AND close_reservation.session_id=media_stream_sessions.session_id)
            """;

    private static void requireNoProviderCloseReservation(Connection connection, StreamSession session)
            throws SQLException {
        if (hasProviderCloseReservation(connection, session)) {
            throw new com.ghatana.media.runtime.MediaStreamOutcomeUnknownException(
                    "Media stream provider close outcome is unknown", null);
        }
    }

    private static boolean hasProviderCloseReservation(Connection connection, StreamSession session)
            throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT 1 FROM media_stream_provider_close_reservations WHERE tenant_id=? AND session_id=?
                """)) {
            query.setString(1, session.tenantId());
            query.setString(2, session.sessionId());
            try (ResultSet rows = query.executeQuery()) {
                return rows.next();
            }
        }
    }

    @Override
    public boolean supportsAtomicStreamClosedLifecycleEvent() {
        return true;
    }

    @Override
    public StreamSession closeWithLifecycleIntent(StreamSession expected) {
        return closeWithLifecycleIntent(expected, null);
    }

    @Override public boolean supportsAcknowledgedStreamClose() { return true; }

    @Override public StreamSession closeAcknowledged(StreamSession expected, StreamCloseAcknowledgement acknowledgement) {
        java.util.Objects.requireNonNull(acknowledgement, "acknowledgement");
        return closeWithLifecycleIntent(expected, acknowledgement);
    }

    private StreamSession closeWithLifecycleIntent(StreamSession expected, StreamCloseAcknowledgement acknowledgement) {
        ensureOpen();
        java.util.Objects.requireNonNull(expected, "expected");
        if (!allowed(expected.state(), StreamState.CLOSED)) {
            throw new IllegalStateException("Invalid Media stream transition " + expected.state() + " -> CLOSED");
        }
        try (Connection connection = state.connection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                StreamRow current = read(connection, expected.tenantId(), expected.sessionId(), true);
                if (current == null || !current.session().equals(expected)) {
                    throw new IllegalStateException("Media stream session version or ownership changed");
                }
                if (acknowledgement != null && (!acknowledgement.matches(expected)
                        || !hasExactProviderCloseReservation(connection, expected))) {
                    throw new IllegalStateException("Media stream close acknowledgment does not match its reservation");
                }
                Instant occurredAt = currentDatabaseTime(connection);
                StreamSession closed = persistedPrecision(new StreamSession(
                        expected.tenantId(), expected.sessionId(), expected.principalId(), expected.streamKind(),
                        expected.providerId(), StreamState.CLOSED, expected.lastSequence(), expected.bufferedBytes(),
                        expected.maximumBufferedBytes(), expected.reconnectCount(), expected.leaseExpiresAt(),
                        expected.createdAt(), occurredAt, occurredAt, expected.metadata(), expected.version() + 1,
                        expected.sequenceTokenHash(), expected.acknowledgementRevision() + 1,
                        acknowledgement != null ? StreamFinality.FINAL_ACKNOWLEDGED
                                : expected.finality() == StreamFinality.NONE || expected.inFlightSequence() != null
                                ? StreamFinality.UNKNOWN : expected.finality(),
                        expected.inFlightSequence(), expected.inFlightAttemptId(), expected.sourceVersion(),
                        expected.sourceCursor(), expected.sourcePresentationTime(), expected.clockDomainRef(),
                        expected.sourceRef(), expected.sequenceStart(), expected.inFlightFrameModality(),
                        expected.lastFrameModality())).withLeaseAuthority(expected.leaseAuthority());
                MediaLifecycleEvent origin = PostgresqlMediaLifecycleOutboxWriter.findOrigin(
                        connection, state.mapper(), expected.tenantId(), "media.stream.opened",
                        "stream-session", expected.sessionId());
                if (origin == null || !expected.principalId().equals(origin.principalId())
                        || origin.correlationId().isBlank()) {
                    throw new SQLException("persisted stream-open origin identity is unavailable for close");
                }
                update(connection, expected, closed, null, null, false, null);
                MediaLifecycleEventIntent intent = new MediaLifecycleEventIntent(
                        "media:media.stream.closed:" + expected.sessionId() + ":" + closed.version(),
                        "media.stream.closed", MediaLifecycleEventIntent.EVENT_VERSION,
                        expected.tenantId(), expected.principalId(), origin.correlationId(), origin.eventId(),
                        "stream-session", expected.sessionId(), closed.version(), occurredAt,
                        origin.classification(), java.util.Map.of(
                                "streamSessionId", expected.sessionId(),
                                "lastAcceptedSequence", closed.lastSequence(),
                                "streamState", "CLOSED"));
                PostgresqlMediaLifecycleOutboxWriter.insertIntent(
                        connection, state.mapper(), intent, state.lifecycleIdentifierRedactor());
                connection.commit();
                return closed;
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            } finally {
                connection.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException failure) {
            throw databaseFailure("close Media stream with native lifecycle intent", failure);
        }
    }

    private static boolean hasExactProviderCloseReservation(Connection connection, StreamSession session) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT 1 FROM media_stream_provider_close_reservations
                WHERE tenant_id=? AND session_id=? AND reserved_session_version=?
                """)) {
            query.setString(1, session.tenantId());
            query.setString(2, session.sessionId());
            query.setLong(3, session.version());
            try (ResultSet rows = query.executeQuery()) { return rows.next(); }
        }
    }

    @Override
    public boolean tokenMatches(String tenantId, String sessionId, String tokenHash) {
        ensureOpen();
        requireHash(tokenHash);
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT connection_token_hash FROM media_stream_sessions "
                             + "WHERE tenant_id=? AND session_id=?")) {
            statement.setString(1, tenantId);
            statement.setString(2, sessionId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return false;
                return MessageDigest.isEqual(
                        result.getString(1).getBytes(StandardCharsets.UTF_8),
                        tokenHash.getBytes(StandardCharsets.UTF_8));
            }
        } catch (SQLException failure) {
            throw databaseFailure("verify Media stream token", failure);
        }
    }

    @Override public boolean durable() { return true; }
    @Override public boolean productionEligible() { return state.productionEligible(); }
    @Override public boolean ready() { return !closed.get() && state.ready(); }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) state.release();
    }

    /** Compare the full durable snapshot under its row lock, including the lease when required. */
    private StreamSession updateLockedSession(StreamSession expected, boolean requireLiveLease,
                                            Function<Instant, StreamSession> mutation) {
        return updateLockedSession(expected, requireLiveLease, null, mutation);
    }

    private StreamSession updateLockedSession(StreamSession expected, boolean requireLiveLease,
            String fingerprint, Function<Instant, StreamSession> mutation) {
        try (Connection connection = state.connection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                StreamRow row = read(connection, expected.tenantId(), expected.sessionId(), true);
                Instant now = currentDatabaseTime(connection);
                if (row == null || !row.session().equals(expected)) {
                    throw new IllegalStateException("Media stream session version or ownership changed");
                }
                if (requireLiveLease
                        && (row.session().leaseExpiresAt() == null || !row.session().leaseExpiresAt().isAfter(now))) {
                    throw new IllegalStateException("Media stream connection lease is absent or expired");
                }
                StreamSession updated = mutation.apply(now).withLeaseAuthority(expected.leaseAuthority());
                update(connection, expected, updated, requireLiveLease ? NO_PROVIDER_CLOSE_RESERVED : null,
                        null, requireLiveLease, now, "Media stream session version or ownership changed", fingerprint);
                connection.commit();
                return updated;
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            } finally {
                connection.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException failure) {
            throw databaseFailure("fence Media stream frame update", failure);
        }
    }

    private void update(
            Connection connection,
            StreamSession expected,
            StreamSession updated,
            String extraPredicate,
            SqlBinder extraBinder,
            boolean databaseClockLeaseFence,
            Instant applicationClockFallback) throws SQLException {
        update(connection, expected, updated, extraPredicate, extraBinder,
                databaseClockLeaseFence, applicationClockFallback,
                "Media stream session version or ownership changed");
    }

    private void update(
            Connection connection,
            StreamSession expected,
            StreamSession updated,
            String extraPredicate,
            SqlBinder extraBinder,
            boolean databaseClockLeaseFence,
            Instant applicationClockFallback,
            String noRowsMessage) throws SQLException {
        update(connection, expected, updated, extraPredicate, extraBinder, databaseClockLeaseFence,
                applicationClockFallback, noRowsMessage, null);
    }

    private void update(Connection connection, StreamSession expected, StreamSession updated,
            String extraPredicate, SqlBinder extraBinder, boolean databaseClockLeaseFence,
            Instant applicationClockFallback, String noRowsMessage, String fingerprint) throws SQLException {
        if (!java.util.Objects.equals(expected.sourceRef(), updated.sourceRef())
                || expected.sequenceStart() != updated.sequenceStart()) {
            throw new IllegalArgumentException("Media stream source binding is immutable");
        }
        if (databaseClockLeaseFence) {
            java.util.Objects.requireNonNull(applicationClockFallback, "applicationClockFallback");
        }
        boolean postgresClock = databaseClockLeaseFence
                && connection.getMetaData().getDatabaseProductName().toLowerCase(java.util.Locale.ROOT)
                        .contains("postgresql");
        boolean bindApplicationClock = databaseClockLeaseFence && !postgresClock;
        String sql = "UPDATE media_stream_sessions SET state=?,lease_expires_at=?,last_sequence=?,"
                + "buffered_bytes=?,reconnect_count=?,updated_at=?,closed_at=?,metadata_json=?,version=?,"
                + "sequence_token_hash=?,acknowledgement_revision=?,finality=?,in_flight_sequence=?,"
                + "in_flight_attempt_id=?,source_version=?,source_cursor=?,clock_domain_ref=?,source_pts_status=?,source_pts_ticks=?,"
                + "source_pts_timebase_numerator=?,source_pts_timebase_denominator=?,source_pts_clock_id=?,"
                + "source_pts_unknown_reason=?,in_flight_frame_modality=?,last_frame_modality=?,"
                + "lease_authority_version=?,lease_fencing_token=?,reconnect_budget_remaining=?,"
                + "lease_authority_expires_at=?,lease_authority_reconnect_count=?,frame_lease_fencing_token=? "
                + "WHERE tenant_id=? AND session_id=? AND version=?"
                + (extraPredicate == null ? "" : " AND " + extraPredicate)
                + (databaseClockLeaseFence
                        ? " AND lease_expires_at>" + (postgresClock
                                ? "CAST(EXTRACT(EPOCH FROM clock_timestamp()) * 1000 AS BIGINT)" : "?")
                        : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, updated.state().name());
            nullableLong(statement, 2, updated.leaseExpiresAt());
            statement.setLong(3, updated.lastSequence());
            statement.setLong(4, updated.bufferedBytes());
            statement.setInt(5, updated.reconnectCount());
            statement.setLong(6, updated.updatedAt().toEpochMilli());
            nullableLong(statement, 7, updated.closedAt());
            statement.setString(8, json(updated.metadata()));
            statement.setLong(9, updated.version());
            statement.setString(10, updated.sequenceTokenHash());
            statement.setLong(11, updated.acknowledgementRevision());
            statement.setString(12, updated.finality().name());
            nullableLongValue(statement, 13, updated.inFlightSequence());
            statement.setString(14, updated.inFlightAttemptId());
            statement.setString(15, updated.sourceVersion());
            nullableLongValue(statement, 16, updated.sourceCursor());
            statement.setString(17, updated.clockDomainRef());
            bindSourcePresentationTime(statement, 18, updated.sourcePresentationTime());
            statement.setString(24, enumName(updated.inFlightFrameModality()));
            statement.setString(25, enumName(updated.lastFrameModality()));
            bindLeaseAuthority(statement, 26, updated.leaseAuthority());
            bindLeaseBindings(statement, 29, updated);
            statement.setString(32, expected.tenantId());
            statement.setString(33, expected.sessionId());
            statement.setLong(34, expected.version());
            OffsetPreparedStatement extras = new OffsetPreparedStatement(statement, 34);
            if (extraBinder != null) extraBinder.bind(extras);
            if (bindApplicationClock) {
                statement.setLong(extras.nextIndex(), applicationClockFallback.toEpochMilli());
            }
            if (statement.executeUpdate() != 1) {
                throw new IllegalStateException(noRowsMessage);
            }
        }
        if (expected.inFlightSequence() != null && expected.finality() == StreamFinality.NONE) {
            if (updated.lastSequence() == expected.inFlightSequence()) {
                appendOutcome(connection, expected, updated,
                        updated.state() == StreamState.DRAINING ? FrameOutcome.EOS : FrameOutcome.ACK, fingerprint);
            } else if (updated.finality() == StreamFinality.UNKNOWN) {
                appendOutcome(connection, expected, updated, FrameOutcome.UNKNOWN, null);
            }
        }
    }

    enum FrameOutcome { ACK, EOS, UNKNOWN }

    record FrameReceipt(long sequence, String attemptId, FrameOutcome outcome, long sessionVersion,
                        Instant leaseExpiresAt, long acknowledgementRevision, StreamFrameModality modality,
                        String sourceVersion, Long sourceCursor, SourcePresentationTime presentationTime) { }

    // The session is the durable reservation. Write its terminal receipt before committing the same CAS.
    private static void appendOutcome(Connection connection, StreamSession reserved, StreamSession updated,
                                      FrameOutcome outcome, String fingerprint) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO media_stream_frame_outcomes
                    (tenant_id, session_id, frame_sequence, attempt_id, outcome, session_version,
                     lease_expires_at, acknowledgement_revision, frame_modality, source_version,
                     source_cursor, source_pts_status, source_pts_ticks, source_pts_timebase_numerator,
                     source_pts_timebase_denominator, source_pts_clock_id, source_pts_unknown_reason, capture_fingerprint)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """)) {
            insert.setString(1, reserved.tenantId());
            insert.setString(2, reserved.sessionId());
            insert.setLong(3, reserved.inFlightSequence());
            insert.setString(4, reserved.inFlightAttemptId());
            insert.setString(5, outcome.name());
            insert.setLong(6, updated.version());
            insert.setLong(7, reserved.leaseExpiresAt().toEpochMilli());
            insert.setLong(8, updated.acknowledgementRevision());
            insert.setString(9, enumName(reserved.inFlightFrameModality()));
            // EOS and UNKNOWN must never inherit the previous frame's checkpoint.
            insert.setString(10, outcome == FrameOutcome.ACK ? updated.sourceVersion() : null);
            nullableLongValue(insert, 11, outcome == FrameOutcome.ACK ? updated.sourceCursor() : null);
            bindSourcePresentationTime(insert, 12, outcome == FrameOutcome.ACK ? updated.sourcePresentationTime() : null);
            insert.setString(18, fingerprint);
            if (insert.executeUpdate() != 1) throw new SQLException("Missing stream frame receipt");
        }
    }

    /** Internal readback only. A local receipt cannot establish exhaustive source coverage or allow replay. */
    Optional<FrameReceipt> frameReceipt(String tenantId, String principalId, String sessionId,
                                        long sessionVersion, long sequence) {
        ensureOpen();
        requireScopedIdentity(tenantId, principalId, sessionId);
        try (Connection connection = state.connection();
             PreparedStatement query = connection.prepareStatement("""
                     SELECT f.* FROM media_stream_frame_outcomes f
                     JOIN media_stream_sessions s USING (tenant_id, session_id)
                     WHERE s.tenant_id=? AND s.principal_id=? AND s.session_id=? AND s.version=?
                       AND f.frame_sequence=? AND f.session_version <= s.version
                       AND f.acknowledgement_revision <= s.acknowledgement_revision
                       AND NOT EXISTS (
                           SELECT 1 FROM media_stream_frame_outcomes duplicate
                           WHERE duplicate.tenant_id=f.tenant_id AND duplicate.session_id=f.session_id
                             AND duplicate.attempt_id=f.attempt_id AND duplicate.frame_sequence<>f.frame_sequence)
                     """)) {
            query.setString(1, tenantId);
            query.setString(2, principalId);
            query.setString(3, sessionId);
            query.setLong(4, sessionVersion);
            query.setLong(5, sequence);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return Optional.empty();
                return Optional.of(readReceipt(row));
            }
        } catch (SQLException failure) {
            throw databaseFailure("read Media stream frame receipt", failure);
        }
    }

    @Override public Optional<StreamTerminalFrameReceipt> readTerminalFrameReceipt(StreamSession expected, long sequence) {
        if (expected == null || sequence < 0) return Optional.empty();
        return frameReceipt(expected.tenantId(), expected.principalId(), expected.sessionId(), expected.version(), sequence)
                .filter(frame -> frame.outcome() == FrameOutcome.EOS || frame.outcome() == FrameOutcome.UNKNOWN)
                .filter(frame -> frame.attemptId() != null && !frame.attemptId().isBlank()
                        && frame.sessionVersion() > 0 && frame.acknowledgementRevision() > 0)
                .map(frame -> new StreamTerminalFrameReceipt(frame.sequence(), frame.attemptId(),
                        frame.outcome() == FrameOutcome.EOS ? StreamTerminalFrameOutcome.EOS_ACKNOWLEDGED
                                : StreamTerminalFrameOutcome.UNKNOWN,
                        frame.sessionVersion(), frame.acknowledgementRevision()))
                .filter(receipt -> receipt.matches(expected));
    }

    private static FrameReceipt readReceipt(ResultSet row) throws SQLException {
        return new FrameReceipt(row.getLong("frame_sequence"), row.getString("attempt_id"),
                FrameOutcome.valueOf(row.getString("outcome")), row.getLong("session_version"),
                Instant.ofEpochMilli(row.getLong("lease_expires_at")), row.getLong("acknowledgement_revision"),
                enumValue(row.getString("frame_modality")), row.getString("source_version"),
                nullable(row, "source_cursor"), readSourcePresentationTime(row));
    }

    /** One scoped statement, streamed in bounded pages. Missing pre-migration hashes are not proof. */
    @Override
    public boolean matchesCaptureHistory(StreamSession session,
            java.util.function.LongFunction<CaptureFrameProof> sourceFingerprint) {
        ensureOpen();
        if (session.sourceVersion() == null || session.sourceCursor() == null
                || session.lastSequence() < session.sequenceStart() || session.inFlightSequence() != null) return false;
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT f.*, s.stream_kind, s.clock_domain_ref, s.last_sequence,
                           s.source_cursor AS head_cursor, 'ACK' AS head_outcome,
                           count(*) OVER (PARTITION BY f.attempt_id) AS uses_of_attempt
                    FROM media_stream_sessions s
                    JOIN media_stream_frame_outcomes f USING(tenant_id,session_id)
                    WHERE s.tenant_id=? AND s.principal_id=? AND s.session_id=? AND s.version=?
                      AND s.state IN ('CONNECTED','DEGRADED') AND s.finality='NONE'
                      AND s.in_flight_sequence IS NULL AND s.source_ref=? AND s.source_version=?
                      AND s.sequence_start=? AND s.last_sequence=? AND s.source_cursor=? AND s.clock_domain_ref=?
                      AND NOT EXISTS (SELECT 1 FROM media_stream_provider_close_reservations c
                                      WHERE c.tenant_id=s.tenant_id AND c.session_id=s.session_id)
                    ORDER BY f.frame_sequence
                    """)) {
                query.setFetchSize(128);
                query.setString(1, session.tenantId());
                query.setString(2, session.principalId());
                query.setString(3, session.sessionId());
                query.setLong(4, session.version());
                query.setString(5, session.sourceRef());
                query.setString(6, session.sourceVersion());
                query.setLong(7, session.sequenceStart());
                query.setLong(8, session.lastSequence());
                query.setLong(9, session.sourceCursor());
                query.setString(10, session.clockDomainRef());
                long sequence = session.sequenceStart(), revision = 0, version = 0;
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        FrameReceipt frame = readReceipt(rows);
                        String hash = rows.getString("capture_fingerprint");
                        if (frame.sequence() != sequence || frame.outcome() != FrameOutcome.ACK
                                || frame.attemptId().isBlank() || rows.getLong("uses_of_attempt") != 1
                                || frame.sessionVersion() <= version || frame.sessionVersion() > session.version()
                                || frame.acknowledgementRevision() <= revision
                                || frame.acknowledgementRevision() > session.acknowledgementRevision()
                                || !session.sourceVersion().equals(frame.sourceVersion()) || frame.sourceCursor() == null
                                || frame.sourceCursor() < 0 || !matchesCheckpoint(rows, frame)
                                || hash == null || !new CaptureFrameProof(hash, frame.presentationTime())
                                        .equals(sourceFingerprint.apply(sequence))
                                || sequence == session.lastSequence() && (frame.modality() != session.lastFrameModality()
                                || !java.util.Objects.equals(frame.presentationTime(), session.sourcePresentationTime()))) {
                            return false;
                        }
                        revision = frame.acknowledgementRevision();
                        version = frame.sessionVersion();
                        sequence++;
                    }
                }
                return sequence - 1 == session.lastSequence();
            } finally {
                connection.rollback();
            }
        } catch (SQLException failure) {
            throw databaseFailure("validate capture history", failure);
        }
    }

    static final int MAX_FRAME_RECEIPTS = 1024;

    /**
     * One statement pins the owner, session revision, committed head and every requested sequence to
     * the same snapshot. Bounds are inclusive. This proves only the local source-bound interval,
     * never provider coverage or permission to dispatch again. EOS has no source position of its own.
     */
    Optional<List<FrameReceipt>> acknowledgedFrameRange(String tenantId, String principalId, String sessionId,
                                                        long sessionVersion, long first, long last) {
        ensureOpen();
        requireScopedIdentity(tenantId, principalId, sessionId);
        if (first < 0 || last < first || last - first >= MAX_FRAME_RECEIPTS) {
            throw new IllegalArgumentException("Invalid or oversized stream frame range");
        }
        int count = (int) (last - first) + 1;
        try (Connection connection = state.connection();
             PreparedStatement query = connection.prepareStatement("""
                     SELECT f.*, s.stream_kind, s.clock_domain_ref, s.last_sequence,
                            s.source_cursor AS head_cursor, h.outcome AS head_outcome
                     FROM media_stream_sessions s
                     JOIN media_stream_frame_outcomes h ON h.tenant_id=s.tenant_id AND h.session_id=s.session_id
                          AND h.frame_sequence=s.last_sequence AND h.outcome IN ('ACK','EOS')
                          AND h.session_version <= s.version
                     JOIN media_stream_frame_outcomes f ON f.tenant_id=s.tenant_id AND f.session_id=s.session_id
                     WHERE s.tenant_id=? AND s.principal_id=? AND s.session_id=? AND s.version=?
                       AND s.source_ref IS NOT NULL AND s.source_cursor IS NOT NULL
                       AND f.frame_sequence BETWEEN ? AND ?
                       AND f.frame_sequence BETWEEN s.sequence_start AND s.last_sequence
                       AND f.session_version <= s.version AND f.acknowledgement_revision <= s.acknowledgement_revision
                       AND NOT EXISTS (
                           SELECT 1 FROM media_stream_frame_outcomes duplicate
                           WHERE duplicate.tenant_id=f.tenant_id AND duplicate.session_id=f.session_id
                             AND duplicate.attempt_id=f.attempt_id AND duplicate.frame_sequence<>f.frame_sequence)
                       AND ((f.outcome='ACK' AND f.source_version=s.source_version AND f.source_cursor >= 0)
                            OR (f.outcome='EOS' AND f.frame_sequence=s.last_sequence))
                     ORDER BY f.frame_sequence
                     """)) {
            query.setString(1, tenantId);
            query.setString(2, principalId);
            query.setString(3, sessionId);
            query.setLong(4, sessionVersion);
            query.setLong(5, first);
            query.setLong(6, last);
            List<FrameReceipt> frames = new ArrayList<>(count);
            try (ResultSet row = query.executeQuery()) {
                while (row.next()) {
                    FrameReceipt frame = readReceipt(row);
                    if (frame.sequence() != first + frames.size() || frame.attemptId().isBlank()
                            || frame.sessionVersion() <= 0 || frame.acknowledgementRevision() <= 0
                            || (!frames.isEmpty() && (frame.sessionVersion() <= frames.getLast().sessionVersion()
                            || frame.acknowledgementRevision() <= frames.getLast().acknowledgementRevision()))) {
                        return Optional.empty();
                    }
                    if (frame.outcome() == FrameOutcome.ACK && !matchesCheckpoint(row, frame)) return Optional.empty();
                    frames.add(frame);
                }
            }
            return frames.size() == count ? Optional.of(List.copyOf(frames)) : Optional.empty();
        } catch (SQLException failure) {
            throw databaseFailure("read Media stream frame range", failure);
        }
    }

    private static boolean matchesCheckpoint(ResultSet row, FrameReceipt frame) throws SQLException {
        long lastDataSequence = row.getLong("last_sequence") - ("EOS".equals(row.getString("head_outcome")) ? 1 : 0);
        long distance = lastDataSequence - frame.sequence();
        if (distance < 0 || row.getLong("head_cursor") - distance != frame.sourceCursor()) return false;
        StreamKind kind = StreamKind.valueOf(row.getString("stream_kind"));
        if ((kind == StreamKind.MULTIMODAL) != (frame.modality() != null)) return false;
        if (kind != StreamKind.VIDEO && frame.modality() != StreamFrameModality.VIDEO) {
            return frame.presentationTime() == null;
        }
        SourcePresentationTime pts = frame.presentationTime();
        return pts != null && pts.status() == SourcePresentationTimeStatus.KNOWN
                && pts.clockId().equals(row.getString("clock_domain_ref"));
    }

    private StreamRow read(Connection connection, String tenantId, String sessionId, boolean lock)
            throws SQLException {
        String sql = "SELECT principal_id,stream_kind,provider_id,state,connection_token_hash,lease_expires_at,"
                + "last_sequence,buffered_bytes,maximum_buffered_bytes,reconnect_count,created_at,updated_at,"
                + "closed_at,metadata_json,version,sequence_token_hash,acknowledgement_revision,finality,"
                + "in_flight_sequence,in_flight_attempt_id,source_version,source_cursor,clock_domain_ref,source_pts_status,"
                + "source_pts_ticks,source_pts_timebase_numerator,source_pts_timebase_denominator,"
                + "source_pts_clock_id,source_pts_unknown_reason,source_ref,sequence_start,"
                + "in_flight_frame_modality,last_frame_modality,lease_authority_version,lease_fencing_token,"
                + "reconnect_budget_remaining "
                + "FROM media_stream_sessions "
                + "WHERE tenant_id=? AND session_id=?" + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, sessionId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return null;
                Long lease = nullable(result, "lease_expires_at");
                Long closedAt = nullable(result, "closed_at");
                return new StreamRow(
                        new StreamSession(
                                tenantId, sessionId, result.getString("principal_id"),
                                StreamKind.valueOf(result.getString("stream_kind")),
                                result.getString("provider_id"),
                                StreamState.valueOf(result.getString("state")),
                                result.getLong("last_sequence"), result.getLong("buffered_bytes"),
                                result.getLong("maximum_buffered_bytes"), result.getInt("reconnect_count"),
                                lease == null ? null : Instant.ofEpochMilli(lease),
                                Instant.ofEpochMilli(result.getLong("created_at")),
                                Instant.ofEpochMilli(result.getLong("updated_at")),
                                closedAt == null ? null : Instant.ofEpochMilli(closedAt),
                                objectMap(result.getString("metadata_json")), result.getLong("version"),
                                result.getString("sequence_token_hash"), result.getLong("acknowledgement_revision"),
                                StreamFinality.valueOf(result.getString("finality")),
                                nullable(result, "in_flight_sequence"), result.getString("in_flight_attempt_id"),
                                result.getString("source_version"), nullable(result, "source_cursor"),
                                readSourcePresentationTime(result), result.getString("clock_domain_ref"),
                                result.getString("source_ref"), result.getLong("sequence_start"),
                                enumValue(result.getString("in_flight_frame_modality")),
                                enumValue(result.getString("last_frame_modality")))
                                .withLeaseAuthority(readLeaseAuthority(result)),
                        result.getString("connection_token_hash"));
            }
        }
    }

    private void bindInsert(PreparedStatement statement, StreamSession session, String tokenHash)
            throws SQLException {
        statement.setString(1, session.tenantId());
        statement.setString(2, session.sessionId());
        statement.setString(3, session.principalId());
        statement.setString(4, session.streamKind().name());
        statement.setString(5, session.providerId());
        statement.setString(6, session.state().name());
        statement.setString(7, tokenHash);
        statement.setNull(8, java.sql.Types.VARCHAR);
        nullableLong(statement, 9, session.leaseExpiresAt());
        statement.setLong(10, session.lastSequence());
        statement.setLong(11, session.bufferedBytes());
        statement.setLong(12, session.maximumBufferedBytes());
        statement.setInt(13, session.reconnectCount());
        statement.setLong(14, session.createdAt().toEpochMilli());
        statement.setLong(15, session.updatedAt().toEpochMilli());
        nullableLong(statement, 16, session.closedAt());
        statement.setString(17, json(session.metadata()));
        statement.setLong(18, session.version());
        statement.setString(19, session.sequenceTokenHash());
        statement.setLong(20, session.acknowledgementRevision());
        statement.setString(21, session.finality().name());
        nullableLongValue(statement, 22, session.inFlightSequence());
        statement.setString(23, session.inFlightAttemptId());
        statement.setString(24, session.sourceVersion());
        nullableLongValue(statement, 25, session.sourceCursor());
        statement.setString(26, session.clockDomainRef());
        bindSourcePresentationTime(statement, 27, session.sourcePresentationTime());
        statement.setString(33, session.sourceRef());
        statement.setLong(34, session.sequenceStart());
        statement.setString(35, enumName(session.inFlightFrameModality()));
        statement.setString(36, enumName(session.lastFrameModality()));
    }

    private static boolean allowed(StreamState current, StreamState target) {
        if (current == target) return true;
        return switch (current) {
            case OPEN -> target == StreamState.CONNECTED || target == StreamState.CLOSED || target == StreamState.FAILED;
            case CONNECTED -> target == StreamState.DEGRADED || target == StreamState.DRAINING
                    || target == StreamState.CLOSED || target == StreamState.FAILED;
            case DEGRADED -> target == StreamState.CONNECTED || target == StreamState.DRAINING
                    || target == StreamState.CLOSED || target == StreamState.FAILED;
            case DRAINING -> target == StreamState.CLOSED || target == StreamState.FAILED;
            case CLOSED, FAILED -> false;
        };
    }

    private String json(Object value) {
        try { return state.mapper().writeValueAsString(value); }
        catch (Exception failure) { throw new IllegalArgumentException("Media stream metadata is not serializable", failure); }
    }

    private Map<String, Object> objectMap(String json) {
        try { return state.mapper().readValue(json, new TypeReference<>() { }); }
        catch (Exception failure) { throw new IllegalStateException("Stored Media stream metadata is malformed", failure); }
    }

    private static Long nullable(ResultSet result, String column) throws SQLException {
        return result.getObject(column) == null ? null : result.getLong(column);
    }

    private static void nullableLong(PreparedStatement statement, int index, Instant value) throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.BIGINT);
        else statement.setLong(index, value.toEpochMilli());
    }

    private static StreamSession persistedPrecision(StreamSession session) {
        return new StreamSession(
                session.tenantId(), session.sessionId(), session.principalId(), session.streamKind(),
                session.providerId(), session.state(), session.lastSequence(), session.bufferedBytes(),
                session.maximumBufferedBytes(), session.reconnectCount(), millis(session.leaseExpiresAt()),
                millis(session.createdAt()), millis(session.updatedAt()), millis(session.closedAt()),
                session.metadata(), session.version(), session.sequenceTokenHash(),
                session.acknowledgementRevision(), session.finality(),
                session.inFlightSequence(), session.inFlightAttemptId(), session.sourceVersion(), session.sourceCursor(),
                session.sourcePresentationTime(), session.clockDomainRef(),
                session.sourceRef(), session.sequenceStart(), session.inFlightFrameModality(),
                session.lastFrameModality()).withLeaseAuthority(session.leaseAuthority());
    }

    private static StreamLeaseAuthority nextLeaseAuthority(StreamLeaseAuthority current, int reconnects) {
        if (current == null) return null;
        if (current.reconnectBudgetRemaining() < reconnects) {
            throw new IllegalStateException("Media stream reconnect budget exhausted");
        }
        return new StreamLeaseAuthority(java.util.UUID.randomUUID().toString(),
                Math.incrementExact(current.fencingToken()), current.reconnectBudgetRemaining() - reconnects);
    }

    private static void bindLeaseAuthority(PreparedStatement statement, int index, StreamLeaseAuthority authority)
            throws SQLException {
        if (authority == null) {
            statement.setNull(index, java.sql.Types.VARCHAR);
            statement.setNull(index + 1, java.sql.Types.BIGINT);
            statement.setNull(index + 2, java.sql.Types.INTEGER);
        } else {
            statement.setString(index, authority.leaseVersion());
            statement.setLong(index + 1, authority.fencingToken());
            statement.setInt(index + 2, authority.reconnectBudgetRemaining());
        }
    }

    private static StreamLeaseAuthority readLeaseAuthority(ResultSet row) throws SQLException {
        String version = row.getString("lease_authority_version");
        Long fence = nullable(row, "lease_fencing_token");
        Long budget = nullable(row, "reconnect_budget_remaining");
        if (version == null && fence == null && budget == null) return null;
        if (version == null || fence == null || budget == null) {
            throw new IllegalStateException("Incomplete Media stream lease authority");
        }
        return new StreamLeaseAuthority(version, fence, Math.toIntExact(budget));
    }

    /** Mirrored bindings make old, unfenced SQL writers fail the database constraint on a fenced session. */
    private static void bindLeaseBindings(PreparedStatement statement, int index, StreamSession session)
            throws SQLException {
        if (session.leaseAuthority() == null) {
            statement.setNull(index, java.sql.Types.BIGINT);
            statement.setNull(index + 1, java.sql.Types.INTEGER);
            statement.setNull(index + 2, java.sql.Types.BIGINT);
            return;
        }
        statement.setLong(index, session.leaseExpiresAt().toEpochMilli());
        statement.setInt(index + 1, session.reconnectCount());
        if (session.inFlightSequence() == null) statement.setNull(index + 2, java.sql.Types.BIGINT);
        else statement.setLong(index + 2, session.leaseAuthority().fencingToken());
    }

    private static String enumName(StreamFrameModality modality) {
        return modality == null ? null : modality.name();
    }

    private static StreamFrameModality enumValue(String value) {
        return value == null ? null : StreamFrameModality.valueOf(value);
    }

    private static void bindSourcePresentationTime(
            PreparedStatement statement, int startIndex, SourcePresentationTime observation) throws SQLException {
        if (observation == null) {
            statement.setNull(startIndex, java.sql.Types.VARCHAR);
            nullableLongValue(statement, startIndex + 1, null);
            nullableLongValue(statement, startIndex + 2, null);
            nullableLongValue(statement, startIndex + 3, null);
            statement.setNull(startIndex + 4, java.sql.Types.VARCHAR);
            statement.setNull(startIndex + 5, java.sql.Types.VARCHAR);
            return;
        }
        statement.setString(startIndex, observation.status().name());
        nullableLongValue(statement, startIndex + 1, observation.ticks());
        nullableLongValue(statement, startIndex + 2, observation.timebaseNumerator());
        nullableLongValue(statement, startIndex + 3, observation.timebaseDenominator());
        statement.setString(startIndex + 4, observation.clockId());
        statement.setString(startIndex + 5, observation.unknownReason());
    }

    private static SourcePresentationTime readSourcePresentationTime(ResultSet result) throws SQLException {
        String rawStatus = result.getString("source_pts_status");
        if (rawStatus == null) return null;
        return new SourcePresentationTime(SourcePresentationTimeStatus.valueOf(rawStatus),
                nullable(result, "source_pts_ticks"),
                nullable(result, "source_pts_timebase_numerator"),
                nullable(result, "source_pts_timebase_denominator"),
                result.getString("source_pts_clock_id"),
                result.getString("source_pts_unknown_reason"));
    }

    private static Instant millis(Instant value) {
        return value == null ? null : Instant.ofEpochMilli(value.toEpochMilli());
    }

    private static void requireHash(String value) {
        if (value == null || !value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("connection token hash must be SHA-256");
        }
    }

    private static String requireAttemptId(String value) {
        if (value == null || value.isBlank() || value.length() > 128
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Media stream attempt ID must be bounded and nonblank");
        }
        return value;
    }

    private static void nullableLongValue(PreparedStatement statement, int index, Long value) throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.BIGINT);
        else statement.setLong(index, value);
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("Media stream store is closed");
        if (!state.configured()) throw new IllegalStateException("Media AWS/PostgreSQL providers are not configured");
    }

    private static IllegalStateException databaseFailure(String operation, SQLException failure) {
        return new IllegalStateException("Unable to " + operation, failure);
    }

    @FunctionalInterface
    private interface SqlBinder { void bind(OffsetPreparedStatement statement) throws SQLException; }

    private static final class OffsetPreparedStatement {
        private final PreparedStatement statement;
        private final int offset;
        private int highestRelativeIndex;
        private OffsetPreparedStatement(PreparedStatement statement, int offset) {
            this.statement = statement;
            this.offset = offset;
        }
        void setString(int relativeIndex, String value) throws SQLException {
            remember(relativeIndex);
            statement.setString(offset + relativeIndex, value);
        }
        void setLong(int relativeIndex, long value) throws SQLException {
            remember(relativeIndex);
            statement.setLong(offset + relativeIndex, value);
        }
        int nextIndex() { return offset + highestRelativeIndex + 1; }
        private void remember(int relativeIndex) {
            if (relativeIndex < 1) throw new IllegalArgumentException("SQL parameter index must be positive");
            highestRelativeIndex = Math.max(highestRelativeIndex, relativeIndex);
        }
    }

    private record StreamRow(StreamSession session, String tokenHash) { }
}
