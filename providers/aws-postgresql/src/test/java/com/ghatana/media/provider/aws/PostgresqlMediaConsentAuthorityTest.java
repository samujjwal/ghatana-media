package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaOperationDeadline;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaConsentAuthority;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext;
import com.ghatana.media.runtime.MediaConsentAdministration;
import com.ghatana.media.runtime.MediaConsentAdministration.ConsentRecord;
import com.ghatana.media.runtime.MediaConsentAdministration.GrantRequest;
import com.ghatana.media.runtime.MediaConsentAdministration.RevokeRequest;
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

import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
class PostgresqlMediaConsentAuthorityTest {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices("s3");

    @Test
    void futureDatedConsentIsNotActiveYet() throws Exception {
        try (Fixture fixture = openFixture()) {
            seed(fixture, "tenant-a", "consent-future", "principal-a",
                    Instant.now().plusSeconds(60).toEpochMilli(), null, null);

            var decision = fixture.authority().verify("tenant-a", "principal-a",
                    governance("consent-future"), "speech_to_text");

            assertThat(decision.verified()).isFalse();
        }
    }

    @Test
    void validConsentIsBoundToTenantAndPrincipalAndReturnsStoredScope() throws Exception {
        try (Fixture fixture = openFixture()) {
            seed(fixture, "tenant-a", "consent-valid", "principal-a",
                    Instant.now().minusSeconds(30).toEpochMilli(),
                    Instant.now().plusSeconds(300).toEpochMilli(), null);

            var allowed = fixture.authority().verify("tenant-a", "principal-a",
                    governance("consent-valid"), "speech_to_text");

            assertThat(allowed.verified()).isTrue();
            assertThat(allowed.authorityId()).isEqualTo("postgresql-media-consent");
            assertThat(allowed.consentId()).isEqualTo("consent-valid");
            assertThat(allowed.permitsPurpose("transcription")).isTrue();
            assertThat(allowed.permitsRegion("local")).isTrue();
            assertThat(allowed.externalProcessingAllowed()).isTrue();
            assertThat(allowed.biometricProcessingAllowed()).isFalse();
            assertThat(allowed.permitsProviderRetention(
                    com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention.NONE)).isTrue();

            assertThat(fixture.authority().verify("other-tenant", "principal-a",
                    governance("consent-valid"), "speech_to_text").verified()).isFalse();
            assertThat(fixture.authority().verify("tenant-a", "other-principal",
                    governance("consent-valid"), "speech_to_text").verified()).isFalse();
        }
    }

    @Test
    void readinessRequiresEveryRuntimeTableAndRecoversAfterRestoration() throws Exception {
        try (Fixture fixture = openFixture();
             var connection = fixture.state().connection();
             var schema = connection.createStatement()) {
            for (String table : new String[] {"media_upload_sessions", "media_artifacts",
                    "media_processing_jobs", "media_stream_sessions"}) {
                long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
                MediaOperationDeadline budget = () -> deadline - System.nanoTime();
                assertThat(fixture.state().ready(budget)).as(table).isTrue();
                schema.execute("ALTER TABLE " + table + " RENAME TO temporarily_unavailable");
                try {
                    assertThat(fixture.authority().ready()).as(table).isFalse();
                    assertThat(fixture.state().ready(budget)).as(table).isFalse();
                } finally {
                    schema.execute("ALTER TABLE temporarily_unavailable RENAME TO " + table);
                }
                assertThat(fixture.authority().ready()).as(table).isTrue();
                assertThat(fixture.state().ready(budget)).as(table).isTrue();
            }
        }
    }

    @Test
    void consentExpiringWhileWaitingForDatabaseIsUnverified() throws Exception {
        var expiry = new java.util.concurrent.atomic.AtomicLong();
        try (Fixture fixture = openFixture(connection -> {
            long until = expiry.get();
            if (until != 0) {
                try {
                    Thread.sleep(Math.max(0, until - System.currentTimeMillis() + 1));
                } catch (InterruptedException interrupted) {
                    throw new AssertionError(interrupted);
                }
            }
            return connection;
        })) {
            long expiresAt = Instant.now().plusMillis(500).toEpochMilli();
            seed(fixture, "tenant-a", "consent-expiring", "principal-a", expiresAt - 60_000, expiresAt, null);
            expiry.set(expiresAt);
            assertThat(System.currentTimeMillis()).isLessThan(expiresAt);
            assertThat(fixture.authority().verify("tenant-a", "principal-a",
                    governance("consent-expiring"), "speech_to_text").verified()).isFalse();
        }
    }

    @Test
    void expiredAndRevokedConsentAreUnverified() throws Exception {
        try (Fixture fixture = openFixture()) {
            long now = Instant.now().toEpochMilli();
            seed(fixture, "tenant-a", "consent-expired", "principal-a",
                    now - 60_000, now - 1, null);
            seed(fixture, "tenant-a", "consent-revoked", "principal-a",
                    now - 60_000, now + 60_000, now);

            assertThat(fixture.authority().verify("tenant-a", "principal-a",
                    governance("consent-expired"), "speech_to_text").verified()).isFalse();
            assertThat(fixture.authority().verify("tenant-a", "principal-a",
                    governance("consent-revoked"), "speech_to_text").verified()).isFalse();
            assertThat(fixture.authority().verify("tenant-a", "principal-a",
                    governance("missing-consent"), "speech_to_text").verified()).isFalse();
        }
    }

    @Test
    void consentMutationsCommitExactReceiptsReplayAndVersionFenceWholeRecordRevoke() throws Exception {
        try (Fixture fixture = openFixture()) {
            Instant expiresAt = Instant.now().plusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            GrantRequest grant = new GrantRequest("tenant-a", "principal-a", "grant-request-1", "trace-1",
                    "test-policy-grant-decision", java.util.Set.of("transcription"), java.util.Set.of("local"),
                    false, false, expiresAt);

            var granted = fixture.administration().grant(grant);
            var grantReplay = fixture.administration().grant(grant);
            assertThat(granted.record().version()).isEqualTo(1);
            assertThat(granted.record().revokedAt()).isNull();
            assertThat(granted.receiptRef()).isNotBlank();
            assertThat(grantReplay.replayed()).isTrue();
            assertThat(grantReplay.record()).isEqualTo(granted.record());
            assertThat(grantReplay.receiptRef()).isEqualTo(granted.receiptRef());
            assertThat(grantReplay.observedAt()).isEqualTo(granted.observedAt());
            assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> fixture.administration().grant(
                    new GrantRequest("tenant-a", "principal-a", "grant-request-1", "trace-2",
                            "test-policy-grant-decision-2", java.util.Set.of("captioning"), java.util.Set.of("local"),
                            false, false, expiresAt))))
                    .isInstanceOf(MediaConsentAdministration.IdempotencyConflictException.class);

            var delimiterGrant = fixture.administration().grant(new GrantRequest(
                    "tenant-a", "principal-a", "grant-request-delimiter", "trace-delimiter",
                    "test-policy-grant-decision", java.util.Set.of("captioning,transcription", "voice"),
                    java.util.Set.of("region,local", "region-2"), false, false, expiresAt));
            assertThat(fixture.administration().inspect(
                    "tenant-a", "principal-a", delimiterGrant.record().consentId()).value())
                    .contains(delimiterGrant.record());
            assertThat(delimiterGrant.record().purposes())
                    .containsExactlyInAnyOrder("captioning,transcription", "voice");
            assertThat(delimiterGrant.record().allowedRegions())
                    .containsExactlyInAnyOrder("region,local", "region-2");
            var verified = fixture.authority().verify("tenant-a", "principal-a",
                    governance(delimiterGrant.record().consentId()), "speech_to_text");
            assertThat(verified.allowedPurposes()).containsExactlyInAnyOrder("captioning,transcription", "voice");
            assertThat(verified.allowedRegions()).containsExactlyInAnyOrder("region,local", "region-2");
            assertThat(verified.permitsPurpose("transcription")).isFalse();
            assertThat(verified.permitsRegion("local")).isFalse();

            var read = fixture.administration().inspect("tenant-a", "principal-a", granted.record().consentId());
            assertThat(read.value()).contains(granted.record());
            assertThat(read.readVersion()).isNotBlank();
            assertThat(read.observedAt()).isNotNull();
            assertThat(fixture.administration().inspect("tenant-a", "other-principal", granted.record().consentId())
                    .value()).isEmpty();

            RevokeRequest revoke = new RevokeRequest("tenant-a", "principal-a", "revoke-request-1", "trace-3",
                    granted.record().consentId(), granted.record().version(), granted.record(),
                    "test-policy-revoke-decision");
            var revoked = fixture.administration().revoke(revoke).orElseThrow();
            var revokeReplay = fixture.administration().revoke(revoke).orElseThrow();
            assertThat(revoked.record().version()).isEqualTo(2);
            assertThat(revoked.record().revokedAt()).isNotNull();
            assertThat(revokeReplay.replayed()).isTrue();
            assertThat(revokeReplay.record()).isEqualTo(revoked.record());
            assertThat(revokeReplay.receiptRef()).isEqualTo(revoked.receiptRef());

            ConsentRecord changedExpected = new ConsentRecord(
                    revoked.record().tenantId(), revoked.record().consentId(), revoked.record().principalId(),
                    revoked.record().purposes(), revoked.record().allowedRegions(),
                    revoked.record().externalProcessingAllowed(), revoked.record().biometricProcessingAllowed(),
                    revoked.record().grantedAt(), revoked.record().expiresAt(), revoked.record().revokedAt(),
                    revoked.record().version());
            RevokeRequest divergentRetry = new RevokeRequest("tenant-a", "principal-a", "revoke-request-1", "trace-4",
                    revoked.record().consentId(), changedExpected.version(), changedExpected,
                    "test-policy-revoke-decision");
            assertThat(org.assertj.core.api.Assertions.catchThrowable(
                    () -> fixture.administration().revoke(divergentRetry)))
                    .isInstanceOf(MediaConsentAdministration.IdempotencyConflictException.class);

            RevokeRequest stale = new RevokeRequest("tenant-a", "principal-a", "revoke-request-stale", "trace-5",
                    granted.record().consentId(), granted.record().version(), granted.record(),
                    "test-policy-revoke-decision");
            assertThat(org.assertj.core.api.Assertions.catchThrowable(
                    () -> fixture.administration().revoke(stale)))
                    .isInstanceOf(MediaConsentAdministration.VersionConflictException.class);
            var finalRead = fixture.administration().inspect("tenant-a", "principal-a", granted.record().consentId())
                    .value().orElseThrow();
            assertThat(finalRead).isEqualTo(revoked.record());
            assertThat(fixture.administration().inspect("other-tenant", "principal-a", granted.record().consentId())
                    .value()).isEmpty();
        }
    }

    private static MediaGovernanceContext governance(String consentId) {
        return new MediaGovernanceContext(consentId, "transcription", "local", java.util.Set.of("local"),
                true, false);
    }

    private static void seed(Fixture fixture, String tenant, String consentId, String principal,
            long grantedAt, Long expiresAt, Long revokedAt) throws Exception {
        try (var connection = fixture.state().connection();
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO media_consents
                       (tenant_id,consent_id,principal_id,purposes_csv,allowed_regions_csv,
                        external_processing_allowed,biometric_processing_allowed,granted_at,
                        expires_at,revoked_at,version)
                     VALUES (?,?,?,?,?,?,?,?,?,?,1)
                     """)) {
            statement.setString(1, tenant);
            statement.setString(2, consentId);
            statement.setString(3, principal);
            statement.setString(4, "transcription");
            statement.setString(5, "local");
            statement.setBoolean(6, true);
            statement.setBoolean(7, false);
            statement.setLong(8, grantedAt);
            if (expiresAt == null) statement.setNull(9, java.sql.Types.BIGINT);
            else statement.setLong(9, expiresAt);
            if (revokedAt == null) statement.setNull(10, java.sql.Types.BIGINT);
            else statement.setLong(10, revokedAt);
            statement.executeUpdate();
        }
    }

    private static Fixture openFixture() throws Exception {
        return openFixture(null);
    }

    private static Fixture openFixture(java.util.function.UnaryOperator<java.sql.Connection> decorator) throws Exception {
        String bucket = "media-consent-test-" + java.util.UUID.randomUUID();
        try (S3Client client = S3Client.builder()
                .endpointOverride(LOCALSTACK.getEndpoint())
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
        Map<String, String> environment = new HashMap<>();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "local");
        environment.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        environment.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        environment.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_TEST_DB_PASSWORD");
        environment.put("MEDIA_TEST_DB_PASSWORD", POSTGRES.getPassword());
        environment.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        environment.put("MEDIA_S3_BUCKET", bucket);
        environment.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        environment.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpoint().toString());
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_TEST_S3_ACCESS_KEY");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_TEST_S3_SECRET_KEY");
        environment.put("MEDIA_TEST_S3_ACCESS_KEY", LOCALSTACK.getAccessKey());
        environment.put("MEDIA_TEST_S3_SECRET_KEY", LOCALSTACK.getSecretKey());
        AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment, null, decorator);
        MediaConsentAuthority authority = null;
        PostgresqlMediaConsentAdministration administration = null;
        MediaAwsPostgresqlRuntimeState state = null;
        try {
            authority = new PostgresqlMediaConsentAuthority();
            administration = new PostgresqlMediaConsentAdministration();
            state = MediaAwsPostgresqlRuntimeState.acquire();
            return new Fixture(installed, authority, administration, state);
        } catch (RuntimeException failure) {
            if (state != null) state.release();
            if (administration != null) administration.close();
            if (authority != null) authority.close();
            installed.close();
            throw failure;
        }
    }

    private record Fixture(AutoCloseable installed, MediaConsentAuthority authority,
            PostgresqlMediaConsentAdministration administration, MediaAwsPostgresqlRuntimeState state)
            implements AutoCloseable {
        @Override public void close() throws Exception {
            try {
                administration.close();
            } finally {
                try {
                    authority.close();
                } finally {
                    try {
                        state.release();
                    } finally {
                        installed.close();
                    }
                }
            }
        }
    }
}
