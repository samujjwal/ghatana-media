package com.ghatana.media.provider.aws;

import com.ghatana.governance.PolicyDecisionOutcome;
import com.ghatana.governance.PolicyDecisionRecord;
import com.ghatana.governance.PolicyEvaluationContext;
import com.ghatana.governance.PolicyReasonCode;
import com.ghatana.governance.VerifiedPolicyContext;
import com.ghatana.security.identity.PrincipalIdentity;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers(disabledWithoutDocker = true)
class PostgresqlMediaPolicyAuditSinkTest {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices("s3");

    @Test
    void auditReadinessRecognizesTheZeroPaddedV070MigrationVersion() throws Exception {
        try (Fixture fixture = openFixture()) {
            try (Connection connection = fixture.state().connection();
                 var migration = connection.prepareStatement(
                         "SELECT version FROM flyway_schema_history "
                                 + "WHERE script='V070__media_policy_decision_audit.sql' AND success=TRUE");
                 ResultSet history = migration.executeQuery()) {
                assertThat(history.next()).isTrue();
                assertThat(history.getString("version")).isEqualTo("070");
                assertThat(history.next()).isFalse();
            }
            assertThat(fixture.sink().auditReady()).isTrue();
        }
    }

    @Test
    void durableReadbackAndIdenticalDecisionIdReplayKeepOneReceipt() throws Exception {
        try (Fixture fixture = openFixture()) {
            PolicyDecisionRecord decision = decision("audit-replay-1", PolicyDecisionOutcome.ALLOW,
                    "raw-reason-must-not-be-stored");

            fixture.sink().record(decision).toCompletableFuture().join();
            fixture.sink().record(decision).toCompletableFuture().join();

            assertThat(count(fixture.state(), decision.decisionId())).isEqualTo(1);
            assertThat(readFingerprint(fixture.state(), decision.decisionId())).hasSize(64);
        }
    }

    @Test
    void durableDenyReceiptIsPersistedBeforeCompletion() throws Exception {
        try (Fixture fixture = openFixture()) {
            PolicyDecisionRecord decision = decision("audit-deny-1", PolicyDecisionOutcome.DENY,
                    "deny reason must not be stored");

            fixture.sink().record(decision).toCompletableFuture().join();

            assertThat(count(fixture.state(), decision.decisionId())).isEqualTo(1);
            assertThat(readOutcome(fixture.state(), decision.decisionId())).isEqualTo("DENY");
        }
    }

    @Test
    void conflictingDecisionIdReplayFailsWithoutChangingTheOriginalReceipt() throws Exception {
        try (Fixture fixture = openFixture()) {
            PolicyDecisionRecord original = decision("audit-conflict-1", PolicyDecisionOutcome.ALLOW, "allow reason");
            PolicyDecisionRecord conflict = decision("audit-conflict-1", PolicyDecisionOutcome.DENY, "deny reason");
            fixture.sink().record(original).toCompletableFuture().join();
            String originalFingerprint = readFingerprint(fixture.state(), original.decisionId());

            assertThatThrownBy(() -> fixture.sink().record(conflict).toCompletableFuture().join())
                    .isInstanceOf(CompletionException.class);

            assertThat(count(fixture.state(), original.decisionId())).isEqualTo(1);
            assertThat(readFingerprint(fixture.state(), original.decisionId())).isEqualTo(originalFingerprint);
        }
    }

    @Test
    void storedReceiptContainsBoundedMetadataAndDigestsButNoPayloadOrFreeformReason() throws Exception {
        try (Fixture fixture = openFixture()) {
            PolicyDecisionRecord decision = decision("audit-private-1", PolicyDecisionOutcome.ALLOW,
                    "freeform-reason-private-sentinel");
            fixture.sink().record(decision).toCompletableFuture().join();

            try (Connection connection = fixture.state().connection(); Statement statement = connection.createStatement();
                 ResultSet row = statement.executeQuery("SELECT * FROM media_policy_decision_audit WHERE decision_id='audit-private-1'")) {
                assertThat(row.next()).isTrue();
                StringBuilder stored = new StringBuilder();
                for (int column = 1; column <= row.getMetaData().getColumnCount(); column++) {
                    stored.append(row.getString(column)).append('|');
                }
                assertThat(stored).doesNotContain(
                        "raw-media-payload-private-sentinel", "private-prompt-private-sentinel",
                        "freeform-reason-private-sentinel", "raw-target-private-sentinel",
                        "provenance-private-sentinel");
                assertThat(row.getString("principal_id")).isEqualTo("principal-audit-test");
                assertThat(row.getString("workspace_id")).isEqualTo("workspace-audit-test");
                assertThat(row.getString("operation_id")).isEqualTo("SOURCE_USE");
                assertThat(row.getString("subject_ref_sha256")).hasSize(64);
                assertThat(row.getString("source_version")).isEqualTo("source-version-audit-test");
                assertThat(row.getString("purpose")).isEqualTo("transcription");
                assertThat(row.getString("processing_region")).isEqualTo("us-east-1");
                assertThat(row.getString("provider_retention")).isEqualTo("NONE");
                assertThat(row.getString("consent_reference")).isEqualTo("consent-reference-audit-test");
                assertThat(row.getLong("revocation_epoch")).isEqualTo(7L);
                assertThat(row.getString("provenance_ref_sha256")).hasSize(64);
                assertThat(row.getString("attributes_sha256")).hasSize(64);
            }
        }
    }

    @Test
    void databaseUnavailableCompletesAuditStageExceptionally() {
        PostgresqlMediaPolicyAuditSink sink = new PostgresqlMediaPolicyAuditSink(
                MediaAwsPostgresqlRuntimeState.create(Map.of()));
        try {
            assertThatThrownBy(() -> sink.record(decision(
                    "audit-no-db-1", PolicyDecisionOutcome.DENY, "safe reason")).toCompletableFuture().join())
                    .isInstanceOf(CompletionException.class);
        } finally {
            sink.close();
        }
    }

    @Test
    void missingV070TableMakesSinkNotReadyAndSqlFailureCompletesExceptionally() throws Exception {
        try (Fixture fixture = openFixture()) {
            try (Connection connection = fixture.state().connection(); Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE media_policy_decision_audit "
                        + "RENAME TO media_policy_decision_audit_temporarily_unavailable");
            }
            try {
                assertThat(fixture.sink().auditReady()).isFalse();
                assertThatThrownBy(() -> fixture.sink().record(decision(
                        "audit-sql-failure-1", PolicyDecisionOutcome.DENY, "safe reason"))
                        .toCompletableFuture().join()).isInstanceOf(CompletionException.class);
            } finally {
                try (Connection connection = fixture.state().connection(); Statement statement = connection.createStatement()) {
                    statement.execute("ALTER TABLE media_policy_decision_audit_temporarily_unavailable "
                            + "RENAME TO media_policy_decision_audit");
                }
            }
        }
    }

    private static Fixture openFixture() throws Exception {
        String bucket = "media-policy-audit-" + UUID.randomUUID().toString().replace("-", "");
        try (S3Client client = S3Client.builder().endpointOverride(LOCALSTACK.getEndpoint())
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
        AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
        MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
        return new Fixture(installed, state, new PostgresqlMediaPolicyAuditSink(state));
    }

    private static Map<String, String> environment(String bucket) {
        Map<String, String> env = new HashMap<>();
        env.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        env.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        env.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        env.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_AUDIT_DB_PASSWORD");
        env.put("MEDIA_AUDIT_DB_PASSWORD", POSTGRES.getPassword());
        env.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        env.put("MEDIA_S3_BUCKET", bucket);
        env.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        env.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpoint().toString());
        env.put("MEDIA_S3_PATH_STYLE", "true");
        env.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_AUDIT_ACCESS");
        env.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_AUDIT_SECRET");
        env.put("MEDIA_AUDIT_ACCESS", LOCALSTACK.getAccessKey());
        env.put("MEDIA_AUDIT_SECRET", LOCALSTACK.getSecretKey());
        return env;
    }

    private static PolicyDecisionRecord decision(String id, PolicyDecisionOutcome outcome, String reason) {
        Instant timestamp = Instant.parse("2026-12-01T12:00:00Z");
        String tenant = "tenant-audit-test";
        String principal = "principal-audit-test";
        String correlation = "correlation-audit-test";
        PrincipalIdentity identity = new PrincipalIdentity(
                tenant, principal, null, Set.of("media:read"), timestamp);
        VerifiedPolicyContext verified = VerifiedPolicyContext.from(identity, correlation);
        PolicyEvaluationContext context = new PolicyEvaluationContext(
                principal, tenant, "READ", "MEDIA_SOURCE", "raw-target-private-sentinel", null,
                "HIGH", "REVERSIBLE",
                Map.ofEntries(
                        Map.entry("workspaceId", "workspace-audit-test"),
                        Map.entry("operation", "SOURCE_USE"),
                        Map.entry("sourceVersion", "source-version-audit-test"),
                        Map.entry("sourceSha256", "a".repeat(64)),
                        Map.entry("purpose", "transcription"),
                        Map.entry("processingRegion", "us-east-1"),
                        Map.entry("providerRetention", "NONE"),
                        Map.entry("consentReference", "consent-reference-audit-test"),
                        Map.entry("revocationEpoch", "7"),
                        Map.entry("providerId", "provider-audit-test"),
                        Map.entry("providerVersion", "provider-version-audit-test"),
                        Map.entry("processingBoundary", "EXTERNAL"),
                        Map.entry("provenanceRef", "provenance-private-sentinel"),
                        Map.entry("sourcePayload", "raw-media-payload-private-sentinel"),
                        Map.entry("promptText", "private-prompt-private-sentinel")),
                timestamp, correlation, verified);
        boolean allowed = outcome == PolicyDecisionOutcome.ALLOW;
        return new PolicyDecisionRecord(id, outcome,
                List.of("policy:source-use:v1"), List.of(allowed ? "allow-source-use" : "deny-source-use"),
                List.of(reason), context, timestamp, null, "source-policy-v1",
                List.of(allowed ? PolicyReasonCode.POLICY_ALLOWED : PolicyReasonCode.POLICY_DENIED));
    }

    private static long count(MediaAwsPostgresqlRuntimeState state, String id) throws Exception {
        try (Connection connection = state.connection(); var statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM media_policy_decision_audit WHERE decision_id=?")) {
            statement.setString(1, id);
            try (ResultSet row = statement.executeQuery()) {
                row.next();
                return row.getLong(1);
            }
        }
    }

    private static String readFingerprint(MediaAwsPostgresqlRuntimeState state, String id) throws Exception {
        try (Connection connection = state.connection(); var statement = connection.prepareStatement(
                "SELECT decision_fingerprint FROM media_policy_decision_audit WHERE decision_id=?")) {
            statement.setString(1, id);
            try (ResultSet row = statement.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getString(1);
            }
        }
    }

    private static String readOutcome(MediaAwsPostgresqlRuntimeState state, String id) throws Exception {
        try (Connection connection = state.connection(); var statement = connection.prepareStatement(
                "SELECT outcome FROM media_policy_decision_audit WHERE decision_id=?")) {
            statement.setString(1, id);
            try (ResultSet row = statement.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getString(1);
            }
        }
    }

    private record Fixture(
            AutoCloseable installed, MediaAwsPostgresqlRuntimeState state,
            PostgresqlMediaPolicyAuditSink sink) implements AutoCloseable {
        @Override public void close() throws Exception {
            sink.close();
            installed.close();
        }
    }
}
