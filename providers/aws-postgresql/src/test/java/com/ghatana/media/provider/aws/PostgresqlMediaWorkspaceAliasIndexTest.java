package com.ghatana.media.provider.aws;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PostgresqlMediaWorkspaceAliasIndexTest {
    @Test
    void portableWorkspaceHeadRollsBackWithTheOwnerTransaction() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:workspace_head_" + UUID.randomUUID())) {
            try (var create = connection.createStatement()) {
                create.execute("""
                        CREATE TABLE media_lifecycle_workspace_heads (
                          tenant_id VARCHAR NOT NULL, workspace_id VARCHAR NOT NULL, family_key VARCHAR NOT NULL,
                          last_position BIGINT NOT NULL, retained_from_position BIGINT NOT NULL,
                          PRIMARY KEY (tenant_id, workspace_id, family_key))
                        """);
            }
            connection.setAutoCommit(false);
            assertThat(PostgresqlMediaLifecycleOutboxWriter.allocateWorkspacePosition(connection, "tenant", "workspace"))
                    .isEqualTo(1);
            connection.commit();
            assertThat(PostgresqlMediaLifecycleOutboxWriter.allocateWorkspacePosition(connection, "tenant", "workspace"))
                    .isEqualTo(2);
            connection.rollback();
            assertThat(PostgresqlMediaLifecycleOutboxWriter.allocateWorkspacePosition(connection, "tenant", "workspace"))
                    .isEqualTo(2);
            connection.commit();
        }
    }

    @Test
    void advancesOnlyContiguousPositionsAndRollsBackWithTheOwnerTransaction() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:alias_index_" + UUID.randomUUID())) {
            try (var create = connection.createStatement()) {
                create.execute("""
                        CREATE TABLE media_lifecycle_workspace_alias_index_state (
                          tenant_id VARCHAR NOT NULL, workspace_id VARCHAR NOT NULL, family_key VARCHAR NOT NULL,
                          indexed_through_position BIGINT NOT NULL,
                          PRIMARY KEY (tenant_id, workspace_id, family_key))
                        """);
            }
            connection.setAutoCommit(false);
            PostgresqlMediaLifecycleOutboxWriter.advanceWorkspaceAliasIndex(connection, "tenant", "workspace", 1);
            assertThat(position(connection)).isEqualTo(1);
            connection.commit();

            PostgresqlMediaLifecycleOutboxWriter.advanceWorkspaceAliasIndex(connection, "tenant", "workspace", 2);
            PostgresqlMediaLifecycleOutboxWriter.advanceWorkspaceAliasIndex(connection, "tenant", "workspace", 4);
            assertThat(position(connection)).isEqualTo(2);
            connection.rollback();
            assertThat(position(connection)).isEqualTo(1);
            PostgresqlMediaLifecycleOutboxWriter.advanceWorkspaceAliasIndex(connection, "tenant", "workspace", 2);
            assertThat(position(connection)).isEqualTo(2);
            connection.commit();
        }
    }

    private static long position(Connection connection) throws Exception {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT indexed_through_position FROM media_lifecycle_workspace_alias_index_state
                WHERE tenant_id='tenant' AND workspace_id='workspace' AND family_key='media.lifecycle.v1'
                """)) {
            try (ResultSet row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getLong(1);
            }
        }
    }
}
