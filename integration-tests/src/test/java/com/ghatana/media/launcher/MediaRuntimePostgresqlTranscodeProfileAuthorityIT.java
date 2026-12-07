package com.ghatana.media.launcher;

import com.ghatana.media.provider.aws.TestAwsStateInstall;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaTranscodeProfileAuthority;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import org.junit.jupiter.api.Tag;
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

import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** Exercises the installed PostgreSQL profile reader through MediaRuntime's ServiceLoader selection path. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaRuntimePostgresqlTranscodeProfileAuthorityIT {
    private static final String PROFILE = "media.dev.transcode.flac-8khz-mono";
    private static final String PROFILE_VERSION = "1";
    private static final String DESTINATION = "delivery-destination:media.dev.private-artifact-registration:1";
    private static final String CLASSIFICATION = "PRIVATE_MEDIA_IMMUTABLE_ARTIFACT_REGISTRATION";
    private static final String CONFIGURATION_DIGEST = "sha256:" + "a".repeat(64);
    private static final String TARGET_SCHEMA_DIGEST = "sha256:" + "b".repeat(64);

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));

    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void runtimeCompositionResolvesOnlyOneCurrentExactPersistedDecision() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "media-profile-runtime-" + suffix.substring(0, 18);
        try (S3Client client = s3()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }

        Map<String, String> environment = environment(bucket, suffix);
        try (AutoCloseable installed = TestAwsStateInstall.install(environment)) {
            Instant now = Instant.now().minusMillis(5);
            String decisionRef = "test-only:runtime-profile:" + suffix;
            seedApproval(environment, decisionRef, now.minusSeconds(1), now.plusSeconds(120));

            MediaTranscodeProfileAuthority authority = MediaRuntime.loadOptionalTranscodeProfileAuthority();
            assertThat(authority).isInstanceOf(
                    com.ghatana.media.provider.aws.PostgresqlMediaTranscodeProfileAuthority.class);
            try (authority) {
                assertThat(authority.ready()).isTrue();
                var inputs = inputs();
                var actor = new AuthenticatedPrincipal(
                        "tenant-a", "principal-a", now, AssuranceSource.DEV_ISSUED);

                var decision = authority.resolve(inputs, actor);
                assertThat(decision).isNotNull();
                assertThat(decision.decisionRef()).isEqualTo(decisionRef);
                assertThat(decision.configurationDigest()).isEqualTo(CONFIGURATION_DIGEST);
                assertThat(decision.targetSchemaDigest()).isEqualTo(TARGET_SCHEMA_DIGEST);
                assertThat(decision.destinationRef()).isEqualTo(DESTINATION);
                assertThat(decision.destinationClassification()).isEqualTo(CLASSIFICATION);

                var otherDestination = new MediaTranscodeSubmissionSnapshot.Inputs(
                        inputs.sourceKind(), inputs.source(), inputs.sourceRef(), inputs.profileId(),
                        inputs.profileVersion(), "delivery-destination:other:1", inputs.deliveryProfileRef(),
                        inputs.expectedSourceVersionRefs());
                assertThat(authority.resolve(otherDestination, actor)).isNull();

                revoke(environment, decisionRef, now);
                assertThat(authority.resolve(inputs, actor)).isNull();
                assertThat(authority.revalidate(decision, inputs, actor)).isNull();
            }
        }
    }

    private static MediaTranscodeSubmissionSnapshot.Inputs inputs() {
        var source = new MediaArtifactVersionReference("source-a", "source-v1");
        return new MediaTranscodeSubmissionSnapshot.Inputs("accepted-media-artifact", source,
                source.canonicalRef(), PROFILE, PROFILE_VERSION, DESTINATION,
                "delivery-profile:" + PROFILE + ":" + PROFILE_VERSION, List.of(source.canonicalRef()));
    }

    private static void seedApproval(Map<String, String> environment, String decisionRef,
                                     Instant validFrom, Instant validUntil) throws Exception {
        try (var connection = connection(environment);
             PreparedStatement insert = connection.prepareStatement("""
                     INSERT INTO media_transcode_profile_approvals (
                         decision_ref,profile_approval_ref,qualification_ref,destination_approval_ref,
                         profile_id,profile_version,provider_profile_ref,provider_profile_version,profile_version_ref,
                         configuration_digest,target_schema_digest,destination_ref,destination_classification,
                         approval_state,qualification_state,destination_state,approved_by_principal_id,approved_at,
                         valid_from,valid_until,maximum_input_bytes,maximum_output_bytes,maximum_attempts,
                         maximum_cost_units,maximum_duration_ms)
                     VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,'APPROVED','QUALIFIED','APPROVED',?,?,?,?,?,?,?,?,?)
                     """)) {
            insert.setString(1, decisionRef);
            insert.setString(2, "test-only:profile-approval:" + decisionRef);
            insert.setString(3, "test-only:qualification:" + decisionRef);
            insert.setString(4, "test-only:destination-approval:" + decisionRef);
            insert.setString(5, PROFILE);
            insert.setString(6, PROFILE_VERSION);
            insert.setString(7, "ffmpeg-profile:test-v1");
            insert.setString(8, "ffmpeg-build:test-v1");
            insert.setString(9, "profile-version:test:1");
            insert.setString(10, CONFIGURATION_DIGEST);
            insert.setString(11, TARGET_SCHEMA_DIGEST);
            insert.setString(12, DESTINATION);
            insert.setString(13, CLASSIFICATION);
            insert.setString(14, "test-only:approval-issuer");
            insert.setTimestamp(15, Timestamp.from(validFrom));
            insert.setTimestamp(16, Timestamp.from(validFrom));
            insert.setTimestamp(17, Timestamp.from(validUntil));
            insert.setLong(18, 1_048_576);
            insert.setLong(19, 2_097_152);
            insert.setInt(20, 1);
            insert.setLong(21, 12);
            insert.setLong(22, 20_000);
            insert.executeUpdate();
        }
    }

    private static void revoke(Map<String, String> environment, String decisionRef, Instant now) throws Exception {
        try (var connection = connection(environment);
             PreparedStatement insert = connection.prepareStatement("""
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

    private static java.sql.Connection connection(Map<String, String> environment) throws Exception {
        return DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"),
                environment.get("MEDIA_POSTGRES_USER"), POSTGRES.getPassword());
    }

    private static Map<String, String> environment(String bucket, String suffix) {
        Map<String, String> environment = new HashMap<>();
        environment.put("MEDIA_RUNTIME_ENABLED", "true");
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        environment.put("MEDIA_DEV_IDENTITY_ENABLED", "true");
        environment.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        environment.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        environment.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_PROFILE_TEST_DB_PASSWORD");
        environment.put("MEDIA_PROFILE_TEST_DB_PASSWORD", POSTGRES.getPassword());
        environment.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        environment.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        environment.put("MEDIA_S3_BUCKET", bucket);
        environment.put("MEDIA_S3_PREFIX", "profile-authority/" + suffix);
        environment.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpointOverride(S3).toString());
        environment.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_PROFILE_TEST_S3_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_PROFILE_TEST_S3_SECRET");
        environment.put("MEDIA_PROFILE_TEST_S3_ACCESS", LOCALSTACK.getAccessKey());
        environment.put("MEDIA_PROFILE_TEST_S3_SECRET", LOCALSTACK.getSecretKey());
        return Map.copyOf(environment);
    }

    private static S3Client s3() {
        return S3Client.builder().endpointOverride(LOCALSTACK.getEndpointOverride(S3))
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
    }
}
