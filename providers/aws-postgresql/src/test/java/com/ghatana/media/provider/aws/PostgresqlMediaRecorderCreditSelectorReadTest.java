package com.ghatana.media.provider.aws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RegisteredCreditSource;
import com.ghatana.media.runtime.MediaRecorderCreditRegistration;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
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

/** Exact timeline-selector lookup must recover only the persisted owner request and recheck current authority. */
@Testcontainers(disabledWithoutDocker = true)
class PostgresqlMediaRecorderCreditSelectorReadTest {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));

    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    private record Harness(AutoCloseable installed, S3PostgresqlMediaArtifactStore store,
                           MediaAwsPostgresqlRuntimeState state) implements AutoCloseable {
        @Override
        public void close() throws Exception {
            state.release();
            store.close();
            installed.close();
        }
    }

    @Test
    void exactTimelineSelectorsReturnPersistedRequestOnlyAfterCurrentAuthorization() throws Exception {
        try (Harness harness = harness()) {
            MediaRecorderCreditRegistration.Request request = request("credit-request-exact", "a".repeat(64),
                    Instant.now().plusSeconds(600));
            String receiptRef = "credit-receipt-exact";
            seedCommittedRegistration(harness.state(), request, receiptRef, "credit-artifact-exact");
            RegisteredCreditSource selectors = selectors(request, receiptRef);

            var authorityCalls = new java.util.concurrent.atomic.AtomicInteger();
            var result = harness.store().findRecorderCreditRegistrationByTimelineSelectors(
                    request.tenantId(), request.principalId(), selectors, (exact, observedAt) -> {
                        authorityCalls.incrementAndGet();
                        return request.equals(exact) && observedAt != null;
                    });

            assertThat(result).isPresent();
            assertThat(result.orElseThrow().request()).isEqualTo(request);
            assertThat(result.orElseThrow().receiptRef()).isEqualTo(receiptRef);
            assertThat(result.orElseThrow().artifact()).isEqualTo(new MediaArtifactVersionReference(
                    "credit-artifact-exact", "av1_credit_version_exact"));
            assertThat(authorityCalls).hasValue(1);
        }
    }

    @Test
    void mismatchedTimelineSelectorsAndAuthenticatedIdentityDoNotResolveAnotherRegistration() throws Exception {
        try (Harness harness = harness()) {
            MediaRecorderCreditRegistration.Request request = request("credit-request-selectors", "b".repeat(64),
                    Instant.now().plusSeconds(600));
            String receiptRef = "credit-receipt-selectors";
            seedCommittedRegistration(harness.state(), request, receiptRef, "credit-artifact-selectors");
            RegisteredCreditSource exact = selectors(request, receiptRef);

            assertThat(harness.store().findRecorderCreditRegistrationByTimelineSelectors(
                    request.tenantId(), request.principalId(),
                    new RegisteredCreditSource("other-revision", exact.candidateSha256(),
                            exact.registrationRequestId(), exact.registrationReceiptRef()), (ignored, now) -> true))
                    .isEmpty();
            assertThat(harness.store().findRecorderCreditRegistrationByTimelineSelectors(
                    request.tenantId(), request.principalId(),
                    new RegisteredCreditSource(exact.authoredRevisionId(), "sha256:" + "c".repeat(64),
                            exact.registrationRequestId(), exact.registrationReceiptRef()), (ignored, now) -> true))
                    .isEmpty();
            assertThat(harness.store().findRecorderCreditRegistrationByTimelineSelectors(
                    request.tenantId(), request.principalId(),
                    new RegisteredCreditSource(exact.authoredRevisionId(), exact.candidateSha256(),
                            "credit-request-missing", exact.registrationReceiptRef()), (ignored, now) -> true))
                    .isEmpty();
            assertThat(harness.store().findRecorderCreditRegistrationByTimelineSelectors(
                    request.tenantId(), request.principalId(),
                    new RegisteredCreditSource(exact.authoredRevisionId(), exact.candidateSha256(),
                            exact.registrationRequestId(), "credit-receipt-other"), (ignored, now) -> true))
                    .isEmpty();
            assertThat(harness.store().findRecorderCreditRegistrationByTimelineSelectors(
                    "tenant-other", request.principalId(), exact, (ignored, now) -> true)).isEmpty();
            assertThat(harness.store().findRecorderCreditRegistrationByTimelineSelectors(
                    request.tenantId(), "principal-other", exact, (ignored, now) -> true)).isEmpty();
        }
    }

    @Test
    void currentAuthorizationAndExpiryAreRequiredForSelectorReadback() throws Exception {
        try (Harness harness = harness()) {
            MediaRecorderCreditRegistration.Request current = request("credit-request-revoked", "d".repeat(64),
                    Instant.now().plusSeconds(600));
            String currentReceipt = "credit-receipt-revoked";
            seedCommittedRegistration(harness.state(), current, currentReceipt, "credit-artifact-revoked");
            assertThatThrownBy(() -> harness.store().findRecorderCreditRegistrationByTimelineSelectors(
                    current.tenantId(), current.principalId(), selectors(current, currentReceipt),
                    (ignored, now) -> false)).isInstanceOf(SecurityException.class);

            MediaRecorderCreditRegistration.Request expired = request("credit-request-expired", "e".repeat(64),
                    Instant.now().minusSeconds(30));
            String expiredReceipt = "credit-receipt-expired";
            seedCommittedRegistration(harness.state(), expired, expiredReceipt, "credit-artifact-expired");
            var policyCalls = new java.util.concurrent.atomic.AtomicInteger();
            assertThatThrownBy(() -> harness.store().findRecorderCreditRegistrationByTimelineSelectors(
                    expired.tenantId(), expired.principalId(), selectors(expired, expiredReceipt),
                    (ignored, now) -> {
                        policyCalls.incrementAndGet();
                        return true;
                    })).isInstanceOf(SecurityException.class);
            assertThat(policyCalls).hasValue(0);
        }
    }

    private static Harness harness() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = "credit-selector-" + suffix.substring(0, 18);
        try (S3Client client = s3()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
        AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket, suffix));
        S3PostgresqlMediaArtifactStore store = new S3PostgresqlMediaArtifactStore();
        MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
        return new Harness(installed, store, state);
    }

    private static Map<String, String> environment(String bucket, String suffix) {
        Map<String, String> environment = new HashMap<>();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        environment.put("MEDIA_DEV_IDENTITY_ENABLED", "true");
        environment.put("MEDIA_PROJECT_TIMELINE_DEV_ENABLED", "true");
        environment.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        environment.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        environment.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_CREDIT_TEST_DB_PASSWORD");
        environment.put("MEDIA_CREDIT_TEST_DB_PASSWORD", POSTGRES.getPassword());
        environment.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        environment.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        environment.put("MEDIA_PROJECT_TIMELINE_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        environment.put("MEDIA_PROJECT_TIMELINE_SCHEMA", "media_dev_credit_selector_test");
        environment.put("MEDIA_S3_BUCKET", bucket);
        environment.put("MEDIA_S3_PREFIX", "credit-selector/" + suffix);
        environment.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpointOverride(S3).toString());
        environment.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_CREDIT_TEST_S3_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_CREDIT_TEST_S3_SECRET");
        environment.put("MEDIA_CREDIT_TEST_S3_ACCESS", LOCALSTACK.getAccessKey());
        environment.put("MEDIA_CREDIT_TEST_S3_SECRET", LOCALSTACK.getSecretKey());
        return environment;
    }

    private static S3Client s3() {
        return S3Client.builder()
                .endpointOverride(LOCALSTACK.getEndpointOverride(S3))
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
    }

    private static MediaRecorderCreditRegistration.Request request(String requestId, String digest,
                                                                    Instant expiresAt) {
        return new MediaRecorderCreditRegistration.Request(
                "credit-tenant", "credit-principal", requestId, "credit-workspace", "credit-project",
                "credit-revision", "credit-timeline", "credit-timeline-version", "credit-candidate-" + requestId,
                digest, 32, "credit-origin", "credit-layout", "credit-typography",
                new MediaArtifactVersionReference("font-artifact", "av1_font_credit_selector"), "f".repeat(64),
                List.of(new MediaRecorderCreditRegistration.TextInput(
                        "edit-" + requestId, "credit-layer", "credit-text-version", "credit-text-approval")),
                "credit-purpose", List.of("credit-rights"), "credit-consent", "credit-retention", "credit-policy",
                "INTERNAL", expiresAt);
    }

    private static RegisteredCreditSource selectors(MediaRecorderCreditRegistration.Request request,
                                                     String receiptRef) {
        return new RegisteredCreditSource(request.revisionId(), "sha256:" + request.digest(),
                request.requestId(), receiptRef);
    }

    private static void seedCommittedRegistration(MediaAwsPostgresqlRuntimeState state,
            MediaRecorderCreditRegistration.Request request, String receiptRef, String artifactId) throws Exception {
        String versionId = "av1_credit_version_exact";
        long now = System.currentTimeMillis();
        String requestBody = state.mapper().writeValueAsString(request);
        String fingerprint = sha256(requestBody.getBytes(StandardCharsets.UTF_8));
        try (var connection = state.connection()) {
            try (var upload = connection.prepareStatement("""
                    INSERT INTO media_upload_sessions
                        (tenant_id, upload_id, principal_id, file_name, content_type, expected_size_bytes,
                         expected_sha256, classification, retention_millis, created_at, expires_at, bytes_received,
                         next_chunk_index, status, metadata_json, artifact_id, updated_at, scan_status,
                         scan_policy_version, scanner_id, scanned_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '{}', ?, ?, 'CLEAN', 'test/v1', 'test/v1', ?)
                    """)) {
                upload.setString(1, request.tenantId());
                upload.setString(2, "upload-" + request.requestId());
                upload.setString(3, request.principalId());
                upload.setString(4, "credit.png");
                upload.setString(5, "image/png");
                upload.setLong(6, request.byteLength());
                upload.setString(7, request.digest());
                upload.setString(8, request.classification());
                upload.setLong(9, 86_400_000L);
                upload.setLong(10, now);
                upload.setLong(11, request.artifactExpiresAt().toEpochMilli());
                upload.setLong(12, request.byteLength());
                upload.setInt(13, 1);
                upload.setString(14, "COMPLETED");
                upload.setString(15, artifactId);
                upload.setLong(16, now);
                upload.setLong(17, now);
                upload.executeUpdate();
            }
            try (var artifact = connection.prepareStatement("""
                    INSERT INTO media_artifacts
                        (tenant_id, artifact_id, principal_id, version_id, file_name, content_type, size_bytes,
                         sha256, object_reference, classification, created_at, expires_at, metadata_json,
                         scan_status, scan_policy_version, scanner_id, scanned_at, registration_scope)
                    VALUES (?, ?, ?, ?, 'credit.png', 'image/png', ?, ?, ?, ?, ?, ?, '{}',
                            'CLEAN', 'test/v1', 'test/v1', ?, '')
                    """)) {
                artifact.setString(1, request.tenantId());
                artifact.setString(2, artifactId);
                artifact.setString(3, request.principalId());
                artifact.setString(4, versionId);
                artifact.setLong(5, request.byteLength());
                artifact.setString(6, request.digest());
                artifact.setString(7, "s3://credit-selector-test/" + artifactId);
                artifact.setString(8, request.classification());
                artifact.setLong(9, now);
                artifact.setLong(10, request.artifactExpiresAt().toEpochMilli());
                artifact.setLong(11, now);
                artifact.executeUpdate();
            }
            try (var verification = connection.prepareStatement("""
                    INSERT INTO media_artifact_format_verifications
                        (tenant_id, upload_id, artifact_id, policy_version, state, claimed_file_name,
                         claimed_content_type, detected_format, detail, checked_at)
                    VALUES (?, ?, ?, 'test/v1', 'SIGNATURE_MATCH', 'credit.png', 'image/png', 'PNG', 'test', ?)
                    """)) {
                verification.setString(1, request.tenantId());
                verification.setString(2, "upload-" + request.requestId());
                verification.setString(3, artifactId);
                verification.setLong(4, now);
                verification.executeUpdate();
            }
            try (var receipt = connection.prepareStatement("""
                    INSERT INTO media_recorder_credit_registration_receipts
                        (tenant_id, principal_id, request_id, request_fingerprint, request_body, receipt_ref,
                         candidate_ref, artifact_id, artifact_version_id, committed_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """)) {
                receipt.setString(1, request.tenantId());
                receipt.setString(2, request.principalId());
                receipt.setString(3, request.requestId());
                receipt.setString(4, fingerprint);
                receipt.setString(5, requestBody);
                receipt.setString(6, receiptRef);
                receipt.setString(7, request.candidateRef());
                receipt.setString(8, artifactId);
                receipt.setString(9, versionId);
                receipt.setLong(10, now);
                receipt.executeUpdate();
            }
        }
    }

    private static String sha256(byte[] value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    }
}
