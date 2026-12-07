package com.ghatana.media.provider.aws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaTranscodeProfileAuthority;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

/** Reads persisted PXD-291 owner admissions; seeded rows are synthetic fixtures, not owner approval. */
@Testcontainers(disabledWithoutDocker = true)
class PostgresqlMediaTranscodeProfileAuthorityTest {
    private static final String PROFILE = "media.dev.transcode.flac-8khz-mono";
    private static final String PROFILE_VERSION = "1";
    private static final String DESTINATION = "delivery-destination:media.dev.private-artifact-registration:1";
    private static final String CLASSIFICATION = "PRIVATE_MEDIA_IMMUTABLE_ARTIFACT_REGISTRATION";
    private static final String CONFIG_DIGEST = "sha256:" + "a".repeat(64);
    private static final String TARGET_DIGEST = "sha256:" + "b".repeat(64);

    @Container private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void resolvesAndRevalidatesOneExactPersistedAdmission() throws Exception {
        try (Fixture fixture = openFixture()) {
            Instant now = Instant.now().minusMillis(5);
            String decisionRef = "test-only:transcode-admission:" + UUID.randomUUID();
            seed(fixture.state(), approval(decisionRef, PROFILE, PROFILE_VERSION, DESTINATION,
                    "APPROVED", "QUALIFIED", "APPROVED", now.minusSeconds(1), now.plusSeconds(120)));
            var inputs = inputs(PROFILE, PROFILE_VERSION, DESTINATION);
            var actor = actor(now);

            try (var authority = new PostgresqlMediaTranscodeProfileAuthority(
                    MediaAwsPostgresqlRuntimeState.acquire(fixture.environment()), Clock.fixed(now, ZoneOffset.UTC))) {
                assertThat(authority.ready()).isTrue();
                var decision = authority.resolve(inputs, actor);
                assertThat(decision).isNotNull();
                assertThat(decision.decisionRef()).isEqualTo(decisionRef);
                assertThat(decision.profileVersionRef()).isEqualTo("profile-version:test:1");
                assertThat(decision.configurationDigest()).isEqualTo(CONFIG_DIGEST);
                assertThat(decision.targetSchemaDigest()).isEqualTo(TARGET_DIGEST);
                assertThat(decision.destinationRef()).isEqualTo(DESTINATION);
                assertThat(decision.destinationClassification()).isEqualTo(CLASSIFICATION);
                assertThat(decision.maximumInputBytes()).isEqualTo(1_048_576);
                assertThat(decision.maximumOutputBytes()).isEqualTo(2_097_152);
                assertThat(decision.maximumAttempts()).isEqualTo(1);
                assertThat(decision.maximumCostUnits()).isEqualTo(12);
                assertThat(decision.maximumDurationMs()).isEqualTo(20_000);
                assertThat(decision.admitsBudget(1_048_576, 2_097_152, 1, 12, 20_000)).isTrue();
                assertThat(decision.admitsBudget(1_048_577, 2_097_152, 1, 12, 20_000)).isFalse();
                assertThat(authority.revalidate(decision, inputs, actor)).isEqualTo(decision);

                var otherDestination = inputs(PROFILE, PROFILE_VERSION, "delivery-destination:external:1");
                assertThat(authority.resolve(otherDestination, actor)).isNull();
                var otherProfileVersion = inputs(PROFILE, "2", DESTINATION);
                assertThat(authority.resolve(otherProfileVersion, actor)).isNull();
                var mismatchedSourceVersions = new MediaTranscodeSubmissionSnapshot.Inputs(
                        inputs.sourceKind(), inputs.source(), inputs.sourceRef(), inputs.profileId(),
                        inputs.profileVersion(), inputs.destinationRef(), inputs.deliveryProfileRef(),
                        List.of("source:other:version"));
                assertThat(authority.resolve(mismatchedSourceVersions, actor)).isNull();
                var changedDecision = new MediaTranscodeProfileAuthority.Decision(
                        decision.profileId(), decision.profileVersion(), decision.providerProfileRef(),
                        decision.providerProfileVersion(), decision.profileVersionRef(),
                        "sha256:" + "c".repeat(64), decision.targetSchemaDigest(), decision.destinationRef(),
                        decision.destinationClassification(), decision.decisionRef(), decision.validUntil(),
                        decision.maximumInputBytes(), decision.maximumOutputBytes(), decision.maximumAttempts(),
                        decision.maximumCostUnits(), decision.maximumDurationMs());
                assertThat(authority.revalidate(changedDecision, inputs, actor)).isNull();

                var changedReference = new MediaTranscodeProfileAuthority.Decision(
                        decision.profileId(), decision.profileVersion(), decision.providerProfileRef(),
                        decision.providerProfileVersion(), decision.profileVersionRef(),
                        decision.configurationDigest(), decision.targetSchemaDigest(), decision.destinationRef(),
                        decision.destinationClassification(), "test-only:substituted-decision", decision.validUntil(),
                        decision.maximumInputBytes(), decision.maximumOutputBytes(), decision.maximumAttempts(),
                        decision.maximumCostUnits(), decision.maximumDurationMs());
                assertThat(authority.revalidate(changedReference, inputs, actor)).isNull();

                try (var expiredAuthority = new PostgresqlMediaTranscodeProfileAuthority(
                        MediaAwsPostgresqlRuntimeState.acquire(fixture.environment()),
                        Clock.fixed(decision.validUntil(), ZoneOffset.UTC))) {
                    assertThat(expiredAuthority.revalidate(decision, inputs, actor)).isNull();
                }
            }
        }
    }

    @Test
    void expiredPendingUnqualifiedOrAmbiguousRecordsAreNotCurrentAuthority() throws Exception {
        try (Fixture fixture = openFixture();
             var authority = new PostgresqlMediaTranscodeProfileAuthority(
                     MediaAwsPostgresqlRuntimeState.acquire(fixture.environment()), Clock.systemUTC())) {
            Instant now = Instant.now();
            var actor = actor(now);

            seed(fixture.state(), approval("test-only:expired:" + UUID.randomUUID(), PROFILE, PROFILE_VERSION,
                    DESTINATION, "APPROVED", "QUALIFIED", "APPROVED", now.minusSeconds(120), now.minusSeconds(1)));
            assertThat(authority.resolve(inputs(PROFILE, PROFILE_VERSION, DESTINATION), actor)).isNull();

            String futureProfile = PROFILE + ".future";
            seed(fixture.state(), approval("test-only:future:" + UUID.randomUUID(), futureProfile,
                    PROFILE_VERSION, DESTINATION, "APPROVED", "QUALIFIED", "APPROVED",
                    now.plusSeconds(60), now.plusSeconds(120)));
            assertThat(authority.resolve(inputs(futureProfile, PROFILE_VERSION, DESTINATION), actor)).isNull();

            String pendingProfile = PROFILE + ".pending";
            seed(fixture.state(), approval("test-only:pending:" + UUID.randomUUID(), pendingProfile,
                    PROFILE_VERSION, DESTINATION, "PENDING", "QUALIFIED", "APPROVED",
                    now.minusSeconds(1), now.plusSeconds(120)));
            assertThat(authority.resolve(inputs(pendingProfile, PROFILE_VERSION, DESTINATION), actor)).isNull();

            String unqualifiedProfile = PROFILE + ".unqualified";
            seed(fixture.state(), approval("test-only:unqualified:" + UUID.randomUUID(), unqualifiedProfile,
                    PROFILE_VERSION, DESTINATION, "APPROVED", "NOT_EVALUATED", "APPROVED",
                    now.minusSeconds(1), now.plusSeconds(120)));
            assertThat(authority.resolve(inputs(unqualifiedProfile, PROFILE_VERSION, DESTINATION), actor)).isNull();

            String destinationPendingProfile = PROFILE + ".destination-pending";
            seed(fixture.state(), approval("test-only:destination-pending:" + UUID.randomUUID(),
                    destinationPendingProfile, PROFILE_VERSION, DESTINATION, "APPROVED", "QUALIFIED", "PENDING",
                    now.minusSeconds(1), now.plusSeconds(120)));
            assertThat(authority.resolve(inputs(destinationPendingProfile, PROFILE_VERSION, DESTINATION), actor)).isNull();

            String revokedRef = "test-only:revoked:" + UUID.randomUUID();
            seed(fixture.state(), approval(revokedRef, PROFILE + ".revoked", PROFILE_VERSION, DESTINATION,
                    "APPROVED", "QUALIFIED", "APPROVED", now.minusSeconds(1), now.plusSeconds(120)));
            var priorToRevocation = authority.resolve(inputs(PROFILE + ".revoked", PROFILE_VERSION, DESTINATION), actor);
            assertThat(priorToRevocation).isNotNull();
            revoke(fixture.state(), revokedRef, now);
            assertThat(authority.resolve(inputs(PROFILE + ".revoked", PROFILE_VERSION, DESTINATION), actor)).isNull();
            assertThat(authority.revalidate(priorToRevocation,
                    inputs(PROFILE + ".revoked", PROFILE_VERSION, DESTINATION), actor)).isNull();

            String ambiguousProfile = PROFILE + ".ambiguous";
            seed(fixture.state(), approval("test-only:ambiguous-a:" + UUID.randomUUID(), ambiguousProfile,
                    PROFILE_VERSION, DESTINATION, "APPROVED", "QUALIFIED", "APPROVED",
                    now.minusSeconds(1), now.plusSeconds(120)));
            seed(fixture.state(), approval("test-only:ambiguous-b:" + UUID.randomUUID(), ambiguousProfile,
                    PROFILE_VERSION, DESTINATION, "APPROVED", "QUALIFIED", "APPROVED",
                    now.minusSeconds(1), now.plusSeconds(120)));
            assertThat(authority.resolve(inputs(ambiguousProfile, PROFILE_VERSION, DESTINATION), actor)).isNull();
        }
    }

    @Test
    void unavailableStorageAndServiceLoaderCompositionFailClosed() throws Exception {
        try (var unavailable = new PostgresqlMediaTranscodeProfileAuthority(null, Clock.systemUTC())) {
            assertThat(unavailable.ready()).isFalse();
            assertThatThrownBy(() -> unavailable.resolve(inputs(PROFILE, PROFILE_VERSION, DESTINATION),
                    actor(Instant.now()))).isInstanceOf(IllegalStateException.class);
        }

        try (Fixture fixture = openFixture()) {
            Instant now = Instant.now();
            String serviceProfile = PROFILE + ".service-loader";
            String decisionRef = "test-only:service-loader:" + UUID.randomUUID();
            seed(fixture.state(), approval(decisionRef, serviceProfile, PROFILE_VERSION, DESTINATION,
                    "APPROVED", "QUALIFIED", "APPROVED", now.minusSeconds(1), now.plusSeconds(120)));
            List<MediaTranscodeProfileAuthority> authorities = ServiceLoader
                    .load(MediaTranscodeProfileAuthority.class).stream()
                    .map(ServiceLoader.Provider::get)
                    .filter(PostgresqlMediaTranscodeProfileAuthority.class::isInstance)
                    .toList();
            assertThat(authorities).hasSize(1);
            MediaTranscodeProfileAuthority authority = authorities.getFirst();
            try {
                assertThat(authority.ready()).isTrue();
                assertThat(authority.resolve(inputs(serviceProfile, PROFILE_VERSION, DESTINATION), actor(now)))
                        .extracting(MediaTranscodeProfileAuthority.Decision::decisionRef).isEqualTo(decisionRef);
            } finally {
                authorities.forEach(MediaTranscodeProfileAuthority::close);
            }
        }
    }

    @Test
    void postgresRejectsMalformedApprovalDigestsAtPersistenceBoundary() throws Exception {
        try (Fixture fixture = openFixture()) {
            var approval = approval("test-only:malformed-digest:" + UUID.randomUUID(), PROFILE, PROFILE_VERSION,
                    DESTINATION, "APPROVED", "QUALIFIED", "APPROVED",
                    Instant.now().minusSeconds(1), Instant.now().plusSeconds(120));
            assertThatThrownBy(() -> seedWithConfigurationDigest(fixture.state(), approval,
                    "sha256:" + "g".repeat(64), TARGET_DIGEST))
                    .isInstanceOf(java.sql.SQLException.class)
                    .hasMessageContaining("media_transcode_profile_approvals_configuration_digest_check");
        }
    }

    private static MediaTranscodeSubmissionSnapshot.Inputs inputs(String profileId, String version,
                                                                   String destination) {
        var source = new MediaArtifactVersionReference("source-a", "source-v1");
        return new MediaTranscodeSubmissionSnapshot.Inputs("accepted-media-artifact", source,
                source.canonicalRef(), profileId, version, destination,
                "delivery-profile:" + profileId + ":" + version, List.of(source.canonicalRef()));
    }

    private static AuthenticatedPrincipal actor(Instant now) {
        return new AuthenticatedPrincipal("tenant-a", "principal-a", now, AssuranceSource.DEV_ISSUED);
    }

    private static Approval approval(String decisionRef, String profileId, String profileVersion,
                                     String destination, String approvalState, String qualificationState,
                                     String destinationState, Instant validFrom, Instant validUntil) {
        return new Approval(decisionRef, profileId, profileVersion, destination, approvalState,
                qualificationState, destinationState, validFrom.minusSeconds(1), validFrom, validUntil);
    }

    private static void seed(MediaAwsPostgresqlRuntimeState state, Approval approval) throws Exception {
        seedWithConfigurationDigest(state, approval, CONFIG_DIGEST, TARGET_DIGEST);
    }

    private static void seedWithConfigurationDigest(MediaAwsPostgresqlRuntimeState state, Approval approval,
                                                    String configurationDigest, String targetSchemaDigest)
            throws Exception {
        try (Connection connection = state.connection(); PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO media_transcode_profile_approvals (
                    decision_ref,profile_approval_ref,qualification_ref,destination_approval_ref,
                    profile_id,profile_version,provider_profile_ref,provider_profile_version,profile_version_ref,
                    configuration_digest,target_schema_digest,destination_ref,destination_classification,
                    approval_state,qualification_state,destination_state,approved_by_principal_id,approved_at,
                    valid_from,valid_until,maximum_input_bytes,maximum_output_bytes,maximum_attempts,
                    maximum_cost_units,maximum_duration_ms)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """)) {
            insert.setString(1, approval.decisionRef());
            insert.setString(2, "test-only:profile-approval:" + approval.decisionRef());
            insert.setString(3, "test-only:provider-qualification:" + approval.decisionRef());
            insert.setString(4, "test-only:destination-approval:" + approval.decisionRef());
            insert.setString(5, approval.profileId());
            insert.setString(6, approval.profileVersion());
            insert.setString(7, "ffmpeg-profile:test-v1");
            insert.setString(8, "ffmpeg-build:test-v1");
            insert.setString(9, "profile-version:test:1");
            insert.setString(10, configurationDigest);
            insert.setString(11, targetSchemaDigest);
            insert.setString(12, approval.destinationRef());
            insert.setString(13, CLASSIFICATION);
            insert.setString(14, approval.approvalState());
            insert.setString(15, approval.qualificationState());
            insert.setString(16, approval.destinationState());
            insert.setString(17, "test-only:approval-issuer");
            insert.setTimestamp(18, Timestamp.from(approval.approvedAt()));
            insert.setTimestamp(19, Timestamp.from(approval.validFrom()));
            insert.setTimestamp(20, Timestamp.from(approval.validUntil()));
            insert.setLong(21, 1_048_576);
            insert.setLong(22, 2_097_152);
            insert.setInt(23, 1);
            insert.setLong(24, 12);
            insert.setLong(25, 20_000);
            insert.executeUpdate();
        }
    }

    private static void revoke(MediaAwsPostgresqlRuntimeState state, String decisionRef, Instant now)
            throws Exception {
        try (Connection connection = state.connection(); PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO media_transcode_profile_approval_events
                    (decision_ref,event_kind,event_ref,recorded_by_principal_id,occurred_at,detail)
                VALUES (?,'REVOKED',?,?,?,'test-only revocation fixture')
                """)) {
            insert.setString(1, decisionRef);
            insert.setString(2, "test-only:revocation:" + decisionRef);
            insert.setString(3, "test-only:revocation-issuer");
            insert.setTimestamp(4, Timestamp.from(now));
            insert.executeUpdate();
        }
    }

    private static Fixture openFixture() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "transcode-" + suffix.substring(0, 18);
        try (S3Client client = s3()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
        Map<String, String> environment = environment(bucket, suffix);
        AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
        MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire(environment);
        return new Fixture(environment, installed, state);
    }

    private static Map<String, String> environment(String bucket, String suffix) {
        Map<String, String> environment = new HashMap<>();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        environment.put("MEDIA_DEV_IDENTITY_ENABLED", "true");
        environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
        environment.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        environment.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        environment.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_TRANSCODE_TEST_DB_PASSWORD");
        environment.put("MEDIA_TRANSCODE_TEST_DB_PASSWORD", POSTGRES.getPassword());
        environment.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        environment.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        environment.put("MEDIA_S3_BUCKET", bucket);
        environment.put("MEDIA_S3_PREFIX", "transcode/" + suffix);
        environment.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpointOverride(S3).toString());
        environment.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_TRANSCODE_TEST_S3_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_TRANSCODE_TEST_S3_SECRET");
        environment.put("MEDIA_TRANSCODE_TEST_S3_ACCESS", LOCALSTACK.getAccessKey());
        environment.put("MEDIA_TRANSCODE_TEST_S3_SECRET", LOCALSTACK.getSecretKey());
        return environment;
    }

    private static S3Client s3() {
        return S3Client.builder().endpointOverride(LOCALSTACK.getEndpointOverride(S3))
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build();
    }

    private record Approval(String decisionRef, String profileId, String profileVersion, String destinationRef,
                            String approvalState, String qualificationState, String destinationState,
                            Instant approvedAt, Instant validFrom, Instant validUntil) { }

    private record Fixture(Map<String, String> environment, AutoCloseable installation,
                           MediaAwsPostgresqlRuntimeState state) implements AutoCloseable {
        @Override public void close() throws Exception {
            state.release();
            installation.close();
        }
    }
}
