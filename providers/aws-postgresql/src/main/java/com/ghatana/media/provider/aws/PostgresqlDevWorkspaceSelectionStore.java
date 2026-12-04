package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaProjectTimelineContracts;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor;
import com.ghatana.media.runtime.internal.MediaWorkspaceSelectionStore;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;

/** DEV_ONLY persistence for one latest selected-workspace preference per verified identity pair. */
final class PostgresqlDevWorkspaceSelectionStore implements MediaWorkspaceSelectionStore {
    private static final String TABLE = "media_dev_workspace_context";
    private static final String UPSERT = """
            INSERT INTO media_dev_workspace_context (tenant_id, principal_id, workspace_id)
            VALUES (?, ?, ?)
            ON CONFLICT (tenant_id, principal_id) DO UPDATE SET workspace_id = EXCLUDED.workspace_id
            """;
    private final PostgresqlDevProjectTimelinePersistenceState state;

    PostgresqlDevWorkspaceSelectionStore(ProjectTimelinePersistenceState state) {
        if (!(state instanceof PostgresqlDevProjectTimelinePersistenceState devState)) {
            throw new IllegalArgumentException("workspace selection storage requires DEV_ONLY project timeline persistence");
        }
        this.state = devState;
    }

    @Override
    public void replaceConfirmedSelection(Actor actor, String workspaceId) {
        Objects.requireNonNull(actor, "actor");
        String tenantId = MediaProjectTimelineContracts.requiredOpaqueId(actor.tenantId(), "tenantId");
        String principalId = MediaProjectTimelineContracts.requiredOpaqueId(actor.principalId(), "principalId");
        workspaceId = MediaProjectTimelineContracts.requireSelectedWorkspaceId(workspaceId);
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(true);
            try (PreparedStatement statement = connection.prepareStatement(UPSERT)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.setString(3, workspaceId);
                if (statement.executeUpdate() != 1) {
                    throw new IllegalStateException("DEV_ONLY workspace selection was not persisted");
                }
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("DEV_ONLY workspace selection persistence is unavailable", failure);
        }
    }

    @Override
    public Optional<String> selectedWorkspace(Actor actor) {
        Objects.requireNonNull(actor, "actor");
        String tenantId = MediaProjectTimelineContracts.requiredOpaqueId(actor.tenantId(), "tenantId");
        String principalId = MediaProjectTimelineContracts.requiredOpaqueId(actor.principalId(), "principalId");
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT workspace_id
                     FROM media_dev_workspace_context
                     WHERE tenant_id = ? AND principal_id = ?
                     """)) {
            statement.setString(1, tenantId);
            statement.setString(2, principalId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                String workspaceId = MediaProjectTimelineContracts.requireSelectedWorkspaceId(
                        result.getString("workspace_id"));
                if (result.next()) {
                    throw new IllegalStateException("DEV_ONLY workspace selection key returned multiple rows");
                }
                return Optional.of(workspaceId);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("DEV_ONLY workspace selection readback is unavailable", failure);
        }
    }
}
