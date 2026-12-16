package com.ghatana.media.integration;

import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import org.testcontainers.containers.PostgreSQLContainer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.ghatana.media.integration.MediaDevLiveFixtures.JSON;
import static com.ghatana.media.integration.MediaDevLiveFixtures.sha256;

/** Installs isolated test policy for exact, already registered J16 sources and one current project revision. */
final class MediaDevJ16ProjectRenderFixture {
    record Source(String artifact, String version, String sha256) { }

    private MediaDevJ16ProjectRenderFixture() { }

    static void install(PostgreSQLContainer<?> postgres, Path snapshot,
                        Map<String, String> environment, String tenant, String principal, String workspace,
                        String project, String revision, String timelineVersion, List<Source> sources) throws Exception {
        install(postgres, snapshot, environment, tenant, principal, workspace,
                project, revision, timelineVersion, sources, true);
    }

    static void installAttachment(PostgreSQLContainer<?> postgres, Path snapshot,
                        Map<String, String> environment, String tenant, String principal, String workspace,
                        String project, String revision, String timelineVersion, List<Source> sources) throws Exception {
        install(postgres, snapshot, environment, tenant, principal, workspace,
                project, revision, timelineVersion, sources, false);
    }

    private static void install(PostgreSQLContainer<?> postgres, Path snapshot,
                        Map<String, String> environment, String tenant, String principal, String workspace,
                        String project, String revision, String timelineVersion, List<Source> sources,
                        boolean render) throws Exception {
        if (sources.isEmpty() || sources.size() > 3) throw new IllegalArgumentException("J16 source count");
        List<Map<String, Object>> rules = new ArrayList<>();
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            // Source rights use the Media PostgreSQL connection, independently of the project timeline schema.
            for (Source source : sources) {
                // The policy is derived from the current durable source registration. The runtime independently
                // checks its license lineage, workspace and expiry again on every use and before commit.
                String query = """
                    SELECT s.principal_id, s.source_workspace_id, s.source_sha256, s.provenance_ref,
                           s.revocation_epoch, s.revoked_at, s.expires_at, s.allowed_operation_purpose_pairs_csv,
                           a.expires_at AS license_expires_at,
                           EXISTS (SELECT 1 FROM media_rights_attestation_events e
                              WHERE e.tenant_id=a.tenant_id AND e.attestation_id=a.attestation_id
                                AND e.event_kind='REVOKED') AS license_revoked
                      FROM media_source_records s JOIN media_rights_attestations a
                        ON a.tenant_id=s.tenant_id AND a.attestation_id=s.license_attestation_id
                       AND a.artifact_id=s.artifact_id AND a.artifact_version_id=s.source_version
                       AND a.content_sha256=s.source_sha256
                     WHERE s.tenant_id=? AND s.artifact_id=? AND s.source_version=?
                    """;
                String provenance;
                long epoch;
                try (var statement = connection.prepareStatement(query)) {
                    statement.setString(1, tenant);
                    statement.setString(2, source.artifact());
                    statement.setString(3, source.version());
                    try (var row = statement.executeQuery()) {
                        if (!row.next()) throw new SecurityException("J16 exact licensed source row missing");
                        boolean ownerMatches = principal.equals(row.getString("principal_id"));
                        boolean workspaceMatches = workspace.equals(row.getString("source_workspace_id"));
                        boolean digestMatches = source.sha256().equals(row.getString("source_sha256"));
                        boolean current = row.getObject("revoked_at") == null && row.getLong("expires_at") > Instant.now().toEpochMilli()
                                && row.getTimestamp("license_expires_at") != null
                                && row.getTimestamp("license_expires_at").toInstant().isAfter(Instant.now())
                                && !row.getBoolean("license_revoked");
                        boolean purposeMatches = List.of(row.getString("allowed_operation_purpose_pairs_csv")
                                .replaceFirst("^PAIR_V1:", "").split(",")).contains(
                                    (render ? MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION
                                            : MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION) + "="
                                        + (render ? MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE
                                            : MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE));
                        if (!ownerMatches || !workspaceMatches || !digestMatches || !current || !purposeMatches) {
                            throw new SecurityException("J16 source binding rejected owner=" + ownerMatches
                                    + " workspace=" + workspaceMatches + " digest=" + digestMatches
                                    + " current=" + current + " purpose=" + purposeMatches);
                        }
                        provenance = row.getString("provenance_ref");
                        epoch = row.getLong("revocation_epoch");
                        if (row.next()) throw new SecurityException("J16 ambiguous source registration");
                    }
                }
                for (String targetType : List.of("MEDIA_SOURCE_ARTIFACT", "MEDIA_PROJECT")) {
                    String target = targetType.equals("MEDIA_PROJECT") ? project : source.artifact();
                    var conditions = new LinkedHashMap<>(MediaDevProjectTimelineRestartIT.timelineSourceUseConditions(
                            principal, workspace, project, "timeline-main", revision, timelineVersion,
                            source.artifact(), source.version(), source.sha256(), provenance, targetType, target));
                    if (render) {
                        conditions.put("operation", MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION);
                        conditions.put("purpose", MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE);
                        conditions.put("effectMode", "WORKSPACE_BOUND_PROCESSING");
                        conditions.put("providerId", MediaSourceAuthorizationContracts.PROJECT_RENDER_PROVIDER);
                        conditions.put("providerVersion", MediaSourceAuthorizationContracts.PROJECT_RENDER_PROVIDER_VERSION);
                    }
                    conditions.put("revocationEpoch", Long.toString(epoch));
                    rules.add(MediaDevProjectTimelineRestartIT.timelineSourceUseRule(
                            "j16-" + source.artifact() + "-" + targetType, tenant, targetType, target,
                            targetType.equals("MEDIA_PROJECT") ? (render ? "WRITE_IRREVERSIBLE" : "WRITE_REVERSIBLE") : "READ", conditions));
                }
            }
        }
        byte[] bytes = JSON.writeValueAsBytes(Map.of("schemaVersion", "media.policy-snapshot.v1",
                "source", "test-fixture:exact-j16-licensed-project-render",
                "version", "j16-" + UUID.randomUUID(), "rules", rules));
        Files.write(snapshot, bytes);
        environment.put("MEDIA_SOURCE_AUTHORIZATION_AUTHORITY_ID", "postgresql-media-source-authorization");
        environment.put("MEDIA_POLICY_SNAPSHOT_PATH", snapshot.toAbsolutePath().toString());
        environment.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(bytes));
    }
}
