package com.ghatana.media.provider.aws;

import tools.jackson.databind.ObjectMapper;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/** Writes one immutable Media lifecycle intent on the caller's transaction. */
final class PostgresqlMediaLifecycleOutboxWriter {
    private PostgresqlMediaLifecycleOutboxWriter() { }

    static void insert(Connection connection, ObjectMapper mapper, MediaLifecycleEvent event)
            throws SQLException {
        insert(connection, mapper, event.eventId(), event.eventType(), event.tenantId(), event.aggregateType(),
                event.aggregateId(), event.aggregateVersion(), event.classification(), event.occurredAt(),
                json(mapper, event));
    }

    static void insertIntent(Connection connection, ObjectMapper mapper, MediaLifecycleEventIntent event)
            throws SQLException {
        insert(connection, mapper, event.eventId(), event.eventType(), event.tenantId(), event.aggregateType(),
                event.aggregateId(), event.aggregateVersion(), event.dataClassification(), event.occurredAt(),
                json(mapper, event.toPayload()));
    }

    private static void insert(
            Connection connection, ObjectMapper mapper, String eventId, String eventType, String tenantId,
            String aggregateType, String aggregateId, long aggregateVersion, String classification,
            java.time.Instant occurredAt, String payload) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO media_processing_lifecycle_outbox (event_id,tenant_id,aggregate_type,aggregate_id,aggregate_version,"
                        + "event_type,payload_json,classification,created_at,published_at,attempts,last_error) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,NULL,0,NULL)")) {
            statement.setString(1, eventId);
            statement.setString(2, tenantId);
            statement.setString(3, aggregateType);
            statement.setString(4, aggregateId);
            statement.setLong(5, aggregateVersion);
            statement.setString(6, eventType);
            statement.setString(7, payload);
            statement.setString(8, classification);
            statement.setLong(9, occurredAt.toEpochMilli());
            statement.executeUpdate();
        }
    }

    private static String json(ObjectMapper mapper, Object event) {
        try {
            return mapper.writeValueAsString(event);
        } catch (Exception failure) {
            throw new IllegalArgumentException("Media lifecycle event is not serializable", failure);
        }
    }
}
