package com.ghatana.media.provider.aws;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
class PostgresqlMediaWorkspacePositionIntegrationTest {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));

    @Test
    void concurrentAllocationsRemainContiguousAndRollbackDoesNotConsumeAPosition() throws Exception {
        try (Connection setup = connection(); var statement = setup.createStatement()) {
            statement.execute("""
                    CREATE TABLE media_lifecycle_workspace_heads (
                      tenant_id VARCHAR NOT NULL, workspace_id VARCHAR NOT NULL, family_key VARCHAR NOT NULL,
                      last_position BIGINT NOT NULL CHECK (last_position >= 0),
                      retained_from_position BIGINT NOT NULL CHECK (retained_from_position >= 1),
                      PRIMARY KEY (tenant_id, workspace_id, family_key))
                    """);
        }
        int workers = 8;
        var pool = Executors.newFixedThreadPool(workers);
        var start = new CountDownLatch(1);
        try {
            List<Future<Long>> allocations = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                allocations.add(pool.submit(() -> {
                    try (Connection connection = connection()) {
                        connection.setAutoCommit(false);
                        if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timed out");
                        long position = PostgresqlMediaLifecycleOutboxWriter.allocateWorkspacePosition(
                                connection, "tenant", "workspace");
                        connection.commit();
                        return position;
                    }
                }));
            }
            start.countDown();
            List<Long> positions = new ArrayList<>();
            for (Future<Long> allocation : allocations) positions.add(allocation.get(20, TimeUnit.SECONDS));
            assertThat(positions).containsExactlyInAnyOrder(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L);
            try (Connection connection = connection()) {
                connection.setAutoCommit(false);
                assertThat(PostgresqlMediaLifecycleOutboxWriter.allocateWorkspacePosition(connection, "tenant", "workspace"))
                        .isEqualTo(9);
                connection.rollback();
                assertThat(PostgresqlMediaLifecycleOutboxWriter.allocateWorkspacePosition(connection, "tenant", "workspace"))
                        .isEqualTo(9);
                assertThat(PostgresqlMediaLifecycleOutboxWriter.allocateWorkspacePosition(connection, "tenant", "other"))
                        .isEqualTo(1);
                connection.commit();
            }
        } finally {
            start.countDown();
            pool.shutdownNow();
            pool.awaitTermination(20, TimeUnit.SECONDS);
        }
    }

    private static Connection connection() throws Exception {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
