package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Runs the writer contract against H2 here and PostgreSQL in the integration subclass. */
class PostgresqlMediaLifecycleOutboxWriterTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ACCEPTED = "media.job.accepted";
    private static final String FAILED = "media.job.failed";

    Connection connect() throws SQLException {
        return DriverManager.getConnection("jdbc:h2:mem:writer_" + UUID.randomUUID() + ";MODE=PostgreSQL");
    }

    @Test
    void terminalOriginRequiresExactlyOneMatchingEnvelopeWhileLookupKeepsEarliestVersion() throws Exception {
        try (var connection = connect()) {
            prepare(connection);
            var failed = event("tenant", "job", FAILED, 3);
            assertThat(origin(connection, ACCEPTED)).isNull();
            assertThatThrownBy(() -> PostgresqlMediaLifecycleOutboxWriter.insert(connection, JSON, failed))
                    .isInstanceOf(SQLException.class).hasMessageContaining("missing or ambiguous");

            var accepted = event("tenant", "job", ACCEPTED, 1);
            PostgresqlMediaLifecycleOutboxWriter.insert(connection, JSON, accepted);
            PostgresqlMediaLifecycleOutboxWriter.insert(connection, JSON, event("other", "job", ACCEPTED, 1));
            connection.commit();
            PostgresqlMediaLifecycleOutboxWriter.insert(connection, JSON, event("tenant", "job", ACCEPTED, 2));
            assertThat(origin(connection, ACCEPTED)).isEqualTo(accepted);
            assertThatThrownBy(() -> PostgresqlMediaLifecycleOutboxWriter.insert(connection, JSON, failed))
                    .isInstanceOf(SQLException.class).hasMessageContaining("missing or ambiguous");
            assertThat(origin(connection, FAILED)).isNull();
            connection.rollback();

            PostgresqlMediaLifecycleOutboxWriter.insert(connection, JSON, failed);
            var terminal = origin(connection, FAILED);
            assertThat(terminal.causationId()).isEqualTo(accepted.eventId());
            assertThat(terminal.correlationId()).isEqualTo(accepted.correlationId());
            assertThat(terminal.attributes()).containsEntry("failureCode", "FAILED_BEFORE_EFFECT");
        }
    }

    @Test
    void cancellationBindsTheCanonicalIntentEnvelope() throws Exception {
        try (var connection = connect()) {
            prepare(connection);
            var intent = new MediaLifecycleEventIntent("cancel-request", "media.job.cancel_requested",
                    MediaLifecycleEventIntent.EVENT_VERSION, "tenant", "principal", "cancel-correlation", "",
                    "processing-job", "job", 2, Instant.EPOCH, "CONFIDENTIAL", Map.of("jobId", "job"));
            PostgresqlMediaLifecycleOutboxWriter.insertIntent(connection, JSON, intent);
            try (var job = connection.prepareStatement(
                    "UPDATE media_processing_jobs SET status='CANCELLED',failure_code='CANCELLED',result_json=? "
                            + "WHERE tenant_id='tenant' AND job_id='job'")) {
                job.setString(1, JSON.writeValueAsString(Map.of("cancellationRequest", Map.of(
                        "operationRef", "media.operation-slice.cancel-job", "requestId", "cancel",
                        "requestFingerprint", "a".repeat(64), "state", "CANCELLED"))));
                assertThat(job.executeUpdate()).isEqualTo(1);
            }
            PostgresqlMediaLifecycleOutboxWriter.insert(connection, JSON,
                    event("tenant", "job", "media.job.cancelled", 3));
            var cancelled = origin(connection, "media.job.cancelled");
            assertThat(cancelled.causationId()).isEqualTo(intent.eventId());
            assertThat(cancelled.correlationId()).isEqualTo(intent.correlationId());
            assertThat(cancelled.classification()).isEqualTo(intent.dataClassification());
        }
    }

    @Test
    void acceptedAliasIsTenantScopedAndCollisionRollsBackTheEntireOwnerTransition() throws Exception {
        try (var connection = connect()) {
            prepare(connection);
            insertWithAlias(connection, "tenant", "job", 1);
            connection.rollback();
            assertThat(origin(connection, ACCEPTED)).isNull();
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT aggregate_id FROM media_lifecycle_native_aliases")) {
                assertThat(rows.next()).isFalse();
            }
            insertWithAlias(connection, "tenant", "job", 1);
            insertWithAlias(connection, "tenant", "job", 2);
            insertWithAlias(connection, "other", "another", 1);
            connection.commit();

            assertThatThrownBy(() -> insertWithAlias(connection, "tenant", "another", 1))
                    .isInstanceOf(SQLException.class).hasMessageContaining("alias collision");
            connection.rollback();
            assertThat(PostgresqlMediaLifecycleOutboxWriter.findOrigin(
                    connection, JSON, "tenant", ACCEPTED, "processing-job", "another")).isNull();
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery("""
                         SELECT a.aggregate_id,h.last_position,i.indexed_through_position
                         FROM media_lifecycle_native_aliases a
                         JOIN media_lifecycle_workspace_heads h ON h.tenant_id=a.tenant_id
                         JOIN media_lifecycle_workspace_alias_index_state i
                           ON i.tenant_id=h.tenant_id AND i.workspace_id=h.workspace_id AND i.family_key=h.family_key
                         WHERE a.tenant_id='tenant' AND a.aggregate_type='job' AND a.aggregate_alias='alias'
                         """)) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("job");
                assertThat(rows.getLong(2)).isEqualTo(2);
                assertThat(rows.getLong(3)).isEqualTo(2);
                assertThat(rows.next()).isFalse();
            }
        }
    }

    private static void insertWithAlias(Connection connection, String tenant, String job, int version)
            throws SQLException {
        PostgresqlMediaLifecycleOutboxWriter.insert(connection, JSON, event(tenant, job, ACCEPTED, version),
                (kind, raw) -> "alias");
    }

    private static MediaLifecycleEvent origin(Connection connection, String type) throws SQLException {
        return PostgresqlMediaLifecycleOutboxWriter.findOrigin(connection, JSON, "tenant", type, "processing-job", "job");
    }

    private static MediaLifecycleEvent event(String tenant, String job, String type, int version) {
        String id = tenant + "-" + job + "-" + type + "-" + version;
        return new MediaLifecycleEvent(id, type, tenant, "principal", id + "-correlation", "",
                "processing-job", job, version, "INTERNAL", Instant.EPOCH, Map.of("jobId", job));
    }

    private static void prepare(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TEMPORARY TABLE media_processing_jobs (
                        tenant_id VARCHAR, job_id VARCHAR, workspace_id VARCHAR, principal_id VARCHAR DEFAULT 'principal',
                        job_type VARCHAR DEFAULT 'TRANSCODE', status VARCHAR DEFAULT 'FAILED', version BIGINT DEFAULT 3,
                        failure_code VARCHAR DEFAULT 'FAILED_BEFORE_EFFECT', completed_at BIGINT DEFAULT 1000,
                        result_json TEXT DEFAULT '{}', PRIMARY KEY (tenant_id,job_id))
                    """);
            statement.execute("""
                    INSERT INTO media_processing_jobs (tenant_id,job_id,workspace_id)
                    VALUES ('tenant','job','workspace'),('tenant','another','workspace'),
                           ('other','job','workspace'),('other','another','workspace')
                    """);
            statement.execute("""
                    CREATE TEMPORARY TABLE media_processing_attempts (
                        tenant_id VARCHAR, job_id VARCHAR, attempt_number INTEGER, state VARCHAR, outputs_recorded BOOLEAN)
                    """);
            statement.execute("""
                    CREATE TEMPORARY TABLE media_processing_job_attempts (
                        tenant_id VARCHAR, job_id VARCHAR, attempt_number INTEGER)
                    """);
            statement.execute("""
                    CREATE TEMPORARY TABLE media_processing_lifecycle_outbox (
                        event_id VARCHAR PRIMARY KEY, tenant_id VARCHAR, aggregate_type VARCHAR, aggregate_id VARCHAR,
                        aggregate_version BIGINT, event_type VARCHAR, payload_json TEXT, classification VARCHAR,
                        created_at BIGINT, published_at BIGINT, attempts INTEGER, last_error TEXT, native_position BIGINT,
                        workspace_id VARCHAR, workspace_family_key VARCHAR, workspace_native_position BIGINT,
                        UNIQUE (tenant_id,aggregate_type,aggregate_id,aggregate_version,event_type))
                    """);
            statement.execute("""
                    CREATE TEMPORARY TABLE media_lifecycle_native_aliases (
                        tenant_id VARCHAR, aggregate_type VARCHAR, aggregate_alias VARCHAR, aggregate_id VARCHAR NOT NULL,
                        PRIMARY KEY (tenant_id,aggregate_type,aggregate_alias))
                    """);
            statement.execute("""
                    CREATE TEMPORARY TABLE media_lifecycle_workspace_heads (
                        tenant_id VARCHAR, workspace_id VARCHAR, family_key VARCHAR, last_position BIGINT,
                        retained_from_position BIGINT, PRIMARY KEY (tenant_id,workspace_id,family_key))
                    """);
            statement.execute("""
                    CREATE TEMPORARY TABLE media_lifecycle_workspace_alias_index_state (
                        tenant_id VARCHAR, workspace_id VARCHAR, family_key VARCHAR, indexed_through_position BIGINT,
                        PRIMARY KEY (tenant_id,workspace_id,family_key))
                    """);
        }
        connection.setAutoCommit(false);
    }
}
