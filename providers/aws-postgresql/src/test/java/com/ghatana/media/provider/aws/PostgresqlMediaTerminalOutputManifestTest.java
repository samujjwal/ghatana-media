package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaAttemptId;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobLease;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStoreConflictException;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeActivation;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptObservation;
import com.ghatana.media.runtime.MediaRuntimeContracts.SttSubmissionSnapshot;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import org.junit.jupiter.api.Test;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Durable source binding for attempt-scoped terminal output manifests. */
@Testcontainers(disabledWithoutDocker = true)
class PostgresqlMediaTerminalOutputManifestTest {
    private static final String FINGERPRINT = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String PROVENANCE = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
    private static final String VISION_DETECT_V1 = "media.operation.capability.media-vision-detect";
    private static final String VISION_CLASSIFY_V1 = "media.operation.capability.media-vision-classify";
    private static final String VISION_ARTIFACT_BACKED_V1 =
            "media.operation.capability.media-vision-scene-text-region-track";
    private static final String SCENE_TEXT_OBSERVATION_CREATE_V1 =
            "media.operation.capability.media-vision-scene-text-observation-create";
    private static final String SCENE_TEXT_OBSERVATION_MEDIA_TYPE =
            "application/vnd.ghatana.media.scene-text-observation+json";
    private static final String MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1 =
            "media.operation.capability.media-multimodal-observe-source-grounded";
    private static final String MULTIMODAL_RESULT_ARTIFACT_TYPE =
            "source-grounded-cross-modal-result-with-provenance-and-uncertainty";
    private static final String MULTIMODAL_RESULT_CONTENT_SCHEMA_REF =
            "media.multimodal.result-content.cross-modal.v1";
    private static final String MULTIMODAL_RESULT_MEDIA_TYPE = "application/json";

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices("s3");

    @Test
    void h2VendorLineageCreatesTheSameOutputManifestSchema() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:terminal_manifest_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        var migrated = Flyway.configure().dataSource(dataSource)
                .locations(MediaRuntimeMigrations.locations(MediaRuntimeMigrations.H2))
                .validateMigrationNaming(true).load().migrate();
        assertThat(migrated.migrations).anySatisfy(migration -> assertThat(Integer.parseInt(migration.version)).isEqualTo(68));
        try (Connection connection = dataSource.getConnection();
             PreparedStatement attemptColumn = connection.prepareStatement(
                     "SELECT outputs_recorded FROM media_processing_attempts WHERE 1=0");
             PreparedStatement outputVersionColumn = connection.prepareStatement(
                     "SELECT artifact_version_id FROM media_processing_attempt_outputs WHERE 1=0");
             PreparedStatement artifactVersionColumn = connection.prepareStatement(
                     "SELECT version_id FROM media_artifacts WHERE 1=0");
             PreparedStatement outputTable = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_processing_attempt_outputs");
             PreparedStatement jobReconciliation = connection.prepareStatement(
                     "SELECT reconciliation_fence_epoch FROM media_processing_jobs WHERE 1=0");
             PreparedStatement reconciliationLedger = connection.prepareStatement(
                     "SELECT reconciliation_request_id, fence_epoch FROM media_job_reconciliation_ledger WHERE 1=0")) {
            try (ResultSet columns = attemptColumn.executeQuery()) {
                assertThat(columns.next()).isFalse();
            }
            try (ResultSet job = jobReconciliation.executeQuery();
                 ResultSet ledger = reconciliationLedger.executeQuery()) {
                assertThat(job.next()).isFalse();
                assertThat(ledger.next()).isFalse();
            }
            try (ResultSet rows = outputTable.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isZero();
            }
        }
    }

    @Test
    void persistsExactAttemptOutputRefsAndRejectsUnmappedEmptyTranscodeManifest() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest", suffix);
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            Fixture withOutput = started(store, suffix + "-with-output", true);
            String outputSha = sha256("output:" + suffix);
            String outputId = "output-" + suffix;
            String outputVersionId = insertArtifact(withOutput.tenantId(), withOutput.principalId(), outputId, outputSha, bucket);
            String reference = new MediaArtifactVersionReference(outputId, outputVersionId).canonicalRef();
            ProcessingJob completed = terminal(withOutput.running(), JobStatus.COMPLETED,
                    Map.of("providerResult", "opaque", "outputVersionRefs", List.of(reference),
                            "transcodeResult", transcodePackageResult(reference)), "");
            store.commitFinalOutcome(withOutput.running(), withOutput.attempt(), completed,
                    observation(withOutput), terminalEvent(completed, "media.job.completed"));

            assertThat(readEvent(withOutput.tenantId(), completed.jobId()).get("attributes")).isEqualTo(Map.of(
                    "jobId", completed.jobId(),
                    "attemptId", MediaAttemptId.fromPersistedKey(
                            withOutput.tenantId(), completed.jobId(), withOutput.attempt().attemptNumber()),
                    "jobState", "COMPLETED",
                    "outputVersionRefs", List.of(reference),
                    "transcodeResult", transcodePackageResult(reference)));
            assertThat(readOutputRows(withOutput.tenantId(), completed.jobId())).containsExactly(
                    outputId + ":" + outputVersionId);
            assertThat(readOutputsRecorded(withOutput.tenantId(), completed.jobId())).isTrue();

            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
            try {
                String aggregateRef = state.lifecycleIdentifierRedactor().redact("aggregate", completed.jobId());
                var scope = testLifecycleScope(withOutput.tenantId(), withOutput.principalId(),
                        workspaceForTenant(withOutput.tenantId()),
                        MediaNativeLifecycleFeedContracts.Operation.TERMINAL_JOB_READBACK);
                try (MediaNativeLifecycleFeedContracts.Store feed =
                             new PostgresqlMediaNativeLifecycleStoreFactory().create(environment)) {
                    assertThat(feed.readTerminalJob(scope, aggregateRef, completed.jobId()).transcodeResult())
                            .isEqualTo(transcodePackageResult(reference));
                }
                try (Connection connection = DriverManager.getConnection(
                             POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                     PreparedStatement corrupt = connection.prepareStatement(
                             "UPDATE media_processing_jobs SET result_json=REPLACE(result_json,?,?) "
                                     + "WHERE tenant_id=? AND job_id=?")) {
                    corrupt.setString(1, reference);
                    corrupt.setString(2, reference("tampered", "av1_" + UUID.randomUUID().toString().replace("-", "")));
                    corrupt.setString(3, withOutput.tenantId());
                    corrupt.setString(4, completed.jobId());
                    assertThat(corrupt.executeUpdate()).isEqualTo(1);
                }
                try (MediaNativeLifecycleFeedContracts.Store feed =
                             new PostgresqlMediaNativeLifecycleStoreFactory().create(environment)) {
                    assertThatThrownBy(() -> feed.readTerminalJob(scope, aggregateRef, completed.jobId()))
                            .isInstanceOf(MediaNativeLifecycleFeedContracts.FeedException.class)
                            .hasMessageContaining("canonical job readback unavailable");
                }
            } finally {
                state.release();
            }

            Fixture emptyTranscode = started(store, suffix + "-empty-transcode", true);
            assertRejected(store, emptyTranscode, List.of());
        }
    }

    @Test
    void persistsAndReadsBackAttemptBoundExplicitNoPackageWithRecordedEmptyManifest() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-no-package", suffix);
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            assertNoPackageTerminalFinality(store, started(store, suffix + "-no-package", true), environment);
        }
    }

    @Test
    void completesMarkedTypedTranscodeWithExactReceiptAndNativeNoPackageFinality() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("typed-no-package", suffix);
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            assertNoPackageTerminalFinality(store, startedTypedTranscode(store, suffix, bucket), environment);
        }
    }

    @Test
    void reconciliationLedgerRejectsWrongJobOwnerAndDuplicateJobFence() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("typed-reconciliation", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            Fixture fixture = startedTypedTranscode(store, suffix, bucket);
            ProcessingJob unknown = markTypedTranscodeUnknown(store, fixture);
            var acceptedSnapshot = store.findTranscodeSubmissionSnapshot(unknown.tenantId(), unknown.jobId()).orElseThrow();
            var persistedJob = store.find(unknown.tenantId(), unknown.jobId()).orElseThrow();
            var persistedAttempt = store.findProcessingAttempt(unknown.tenantId(), unknown.jobId(), 1).orElseThrow();
            assertThat(persistedJob.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(persistedAttempt.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(persistedAttempt.providerReceiptId()).isEqualTo(fixture.attempt().providerReceiptId());

            try (Connection connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
                insertReconciliationLedgerRow(connection, unknown, unknown.principalId(), "reconcile-first", 1);
                assertThatThrownBy(() -> insertReconciliationLedgerRow(
                        connection, unknown, "wrong-principal", "reconcile-unowned", 2))
                        .isInstanceOfSatisfying(SQLException.class, failure ->
                                assertThat(failure.getSQLState()).isEqualTo("23503"))
                        .hasMessageContaining("fk_media_job_reconciliation_owner");
                assertThatThrownBy(() -> insertReconciliationLedgerRow(
                        connection, unknown, unknown.principalId(), "reconcile-duplicate-epoch", 1))
                        .isInstanceOfSatisfying(SQLException.class, failure ->
                                assertThat(failure.getSQLState()).isEqualTo("23505"))
                        .hasMessageContaining("uk_media_job_reconciliation_epoch");
                insertReconciliationLedgerRow(connection, unknown, unknown.principalId(), "reconcile-next", 2);
                try (PreparedStatement query = connection.prepareStatement("""
                        SELECT reconciliation_request_id, fence_epoch
                        FROM media_job_reconciliation_ledger
                        WHERE tenant_id=? AND job_id=? ORDER BY fence_epoch
                        """)) {
                    query.setString(1, unknown.tenantId());
                    query.setString(2, unknown.jobId());
                    try (ResultSet rows = query.executeQuery()) {
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getString(1)).isEqualTo("reconcile-first");
                        assertThat(rows.getLong(2)).isEqualTo(1);
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getString(1)).isEqualTo("reconcile-next");
                        assertThat(rows.getLong(2)).isEqualTo(2);
                        assertThat(rows.next()).isFalse();
                    }
                }
            }
            assertThat(store.find(unknown.tenantId(), unknown.jobId())).contains(persistedJob);
            assertThat(store.findProcessingAttempt(unknown.tenantId(), unknown.jobId(), 1)).contains(persistedAttempt);
            assertThat(store.findProcessingAttempt(unknown.tenantId(), unknown.jobId(), 2)).isEmpty();
            assertThat(store.findTranscodeSubmissionSnapshot(unknown.tenantId(), unknown.jobId())).contains(acceptedSnapshot);
        }
    }

    @Test
    void reconciliationT04ClaimsOnceAndPreservesRecoveredAttemptAcrossReplayAndRollback() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("typed-t04", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            Fixture fixture = startedTypedTranscode(store, suffix, bucket);
            ProcessingJob unknown = markTypedTranscodeUnknown(store, fixture);
            String tenant = unknown.tenantId();
            String principal = unknown.principalId();
            String jobId = unknown.jobId();
            var persistedUnknown = store.find(tenant, jobId).orElseThrow();
            var snapshot = store.findTranscodeSubmissionSnapshot(tenant, jobId).orElseThrow();
            var attempt = store.findProcessingAttempt(tenant, jobId, 1).orElseThrow();
            var request = new PostgresqlMediaReconciliationLedger.ClaimRequest(
                    tenant, principal, jobId, "reconcile~exact", unknown.version(), snapshot, attempt);
            assertThatThrownBy(() -> new PostgresqlMediaReconciliationLedger.ClaimRequest(
                    tenant, "foreign-principal", jobId, request.requestId(), unknown.version(), snapshot, attempt))
                    .isInstanceOf(IllegalArgumentException.class);
            var wrongVersion = new PostgresqlMediaReconciliationLedger.ClaimRequest(
                    tenant, principal, jobId, "reconcile-stale-version", unknown.version() - 1, snapshot, attempt);
            var changedReplay = new PostgresqlMediaReconciliationLedger.ClaimRequest(
                    tenant, principal, jobId, request.requestId(), unknown.version() + 1, snapshot, attempt);

            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
            try (Connection connection = state.connection()) {
                connection.setAutoCommit(false);
                assertThatThrownBy(() -> PostgresqlMediaReconciliationLedger.claim(
                        connection, state.mapper(), wrongVersion)).isInstanceOf(IllegalStateException.class);
                connection.rollback();

                var tentative = PostgresqlMediaReconciliationLedger.claim(connection, state.mapper(), request);
                assertThat(tentative.fenceEpoch()).isEqualTo(1);
                assertThat(tentative.replayed()).isFalse();
                try (PreparedStatement forcedFailure = connection.prepareStatement("SELECT 1 / 0")) {
                    assertThatThrownBy(forcedFailure::executeQuery)
                            .isInstanceOfSatisfying(SQLException.class, failure ->
                                    assertThat(failure.getSQLState()).isEqualTo("22012"));
                }
                connection.rollback();
                assertThat(store.find(tenant, jobId)).contains(persistedUnknown);
                assertThat(store.findProcessingAttempt(tenant, jobId, 1)).contains(attempt);

                List<PostgresqlMediaReconciliationLedger.Claim> simultaneous;
                var start = new CyclicBarrier(2);
                try (var workers = Executors.newFixedThreadPool(2)) {
                    var first = workers.submit(() -> claimReconciliationTogether(state, request, start));
                    var second = workers.submit(() -> claimReconciliationTogether(state, request, start));
                    simultaneous = List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
                }
                assertThat(simultaneous).extracting(PostgresqlMediaReconciliationLedger.Claim::replayed)
                        .containsExactlyInAnyOrder(false, true);
                var claimed = simultaneous.stream().filter(claim -> !claim.replayed()).findFirst().orElseThrow();
                var concurrentReplay = simultaneous.stream().filter(PostgresqlMediaReconciliationLedger.Claim::replayed)
                        .findFirst().orElseThrow();
                assertThat(concurrentReplay).usingRecursiveComparison().ignoringFields("replayed").isEqualTo(claimed);
                assertThat(claimed.replayed()).isFalse();
                assertThat(claimed.current()).isTrue();
                assertThat(claimed.fenceEpoch()).isEqualTo(1);
                assertThat(claimed.expectedJobVersion()).isEqualTo(unknown.version());
                assertThat(claimed.reconcilingJobVersion()).isEqualTo(unknown.version() + 1);
                assertThat(claimed.outcome()).isEqualTo("RECONCILING");
                assertThat(claimed.resolvedAttemptId()).isEqualTo(MediaAttemptId.fromPersistedKey(tenant, jobId, 1));
                assertThat(claimed.requestFingerprint()).matches("sha256:[0-9a-f]{64}");
                connection.commit();
                var committedJob = store.find(tenant, jobId).orElseThrow();
                assertThat(committedJob.version()).isEqualTo(claimed.reconcilingJobVersion());

                var replay = PostgresqlMediaReconciliationLedger.claim(connection, state.mapper(), request);
                assertThat(replay.replayed()).isTrue();
                assertThat(replay).usingRecursiveComparison().ignoringFields("replayed").isEqualTo(claimed);
                connection.commit();
                assertThatThrownBy(() -> PostgresqlMediaReconciliationLedger.claim(
                        connection, state.mapper(), changedReplay)).isInstanceOf(IllegalStateException.class);
                connection.rollback();

                var successorRequest = new PostgresqlMediaReconciliationLedger.ClaimRequest(
                        tenant, principal, jobId, "reconcile-successor", committedJob.version(), snapshot, attempt);
                assertThatThrownBy(() -> PostgresqlMediaReconciliationLedger.claim(
                        connection, state.mapper(), successorRequest)).isInstanceOf(IllegalStateException.class);
                connection.rollback();

                var observedUnknown = PostgresqlMediaReconciliationLedger.recordUnknown(
                        connection, state.mapper(), request, claimed, "PROVIDER_OUTCOME_UNKNOWN");
                assertThat(observedUnknown.outcome()).isEqualTo("UNKNOWN_OUTCOME");
                assertThat(observedUnknown).usingRecursiveComparison().ignoringFields("outcome").isEqualTo(claimed);
                connection.commit();
                assertThat(store.find(tenant, jobId)).contains(committedJob);
                var unknownReplay = PostgresqlMediaReconciliationLedger.claim(connection, state.mapper(), request);
                assertThat(unknownReplay.replayed()).isTrue();
                assertThat(unknownReplay).usingRecursiveComparison().ignoringFields("replayed").isEqualTo(observedUnknown);
                connection.commit();

                var successor = PostgresqlMediaReconciliationLedger.claim(connection, state.mapper(), successorRequest);
                assertThat(successor.fenceEpoch()).isEqualTo(2);
                assertThat(successor.reconcilingJobVersion()).isEqualTo(committedJob.version() + 1);
                assertThat(successor.current()).isTrue();
                connection.commit();

                var supersededReplay = PostgresqlMediaReconciliationLedger.claim(connection, state.mapper(), request);
                assertThat(supersededReplay.replayed()).isTrue();
                assertThat(supersededReplay.current()).isFalse();
                assertThat(supersededReplay).usingRecursiveComparison().ignoringFields("current").isEqualTo(unknownReplay);
                connection.commit();
                assertThatThrownBy(() -> PostgresqlMediaReconciliationLedger.recordUnknown(
                        connection, state.mapper(), request, claimed, "PROVIDER_OUTCOME_UNKNOWN"))
                        .isInstanceOf(IllegalStateException.class);
                connection.rollback();

                assertThat(store.find(tenant, jobId)).hasValueSatisfying(job ->
                        assertThat(job.version()).isEqualTo(successor.reconcilingJobVersion()));
                assertThat(store.findProcessingAttempt(tenant, jobId, 1)).contains(attempt);
                assertThat(store.findProcessingAttempt(tenant, jobId, 2)).isEmpty();
                assertThat(store.findTranscodeSubmissionSnapshot(tenant, jobId)).contains(snapshot);
                try (PreparedStatement query = connection.prepareStatement("""
                        SELECT l.fence_epoch, l.outcome, o.observation_sequence, o.observation_json
                        FROM media_job_reconciliation_ledger l
                        LEFT JOIN media_job_reconciliation_observations o USING
                            (tenant_id, principal_id, job_id, reconciliation_request_id)
                        WHERE l.tenant_id=? AND l.job_id=? ORDER BY l.fence_epoch
                        """)) {
                    query.setString(1, tenant);
                    query.setString(2, jobId);
                    try (ResultSet rows = query.executeQuery()) {
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getLong("fence_epoch")).isEqualTo(1);
                        assertThat(rows.getString("outcome")).isEqualTo("UNKNOWN_OUTCOME");
                        assertThat(rows.getLong("observation_sequence")).isEqualTo(1);
                        assertThat(rows.getString("observation_json")).contains("PROVIDER_OUTCOME_UNKNOWN");
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getLong("fence_epoch")).isEqualTo(2);
                        assertThat(rows.getString("outcome")).isEqualTo("RECONCILING");
                        assertThat(rows.getObject("observation_sequence")).isNull();
                        assertThat(rows.next()).isFalse();
                    }
                }
            } finally {
                state.release();
            }
        }
    }

    @Test
    void reconciliationT05RollsBackLateAuthorityDenialAndPersistsExactPackageReceipt() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("typed-t05", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore();
             S3PostgresqlMediaArtifactStore artifacts = new S3PostgresqlMediaArtifactStore()) {
            Fixture fixture = startedTypedTranscode(store, suffix, bucket);
            ProcessingJob unknown = markTypedTranscodeUnknown(store, fixture);
            String tenant = unknown.tenantId();
            String principal = unknown.principalId();
            String jobId = unknown.jobId();
            var attempt = store.findProcessingAttempt(tenant, jobId, 1).orElseThrow();
            var snapshot = store.findTranscodeSubmissionSnapshot(tenant, jobId).orElseThrow();
            var request = new PostgresqlMediaReconciliationLedger.ClaimRequest(
                    tenant, principal, jobId, "reconcile-t05", unknown.version(), snapshot, attempt);
            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
            try (Connection connection = state.connection()) {
                connection.setAutoCommit(false);
                var claim = PostgresqlMediaReconciliationLedger.claim(connection, state.mapper(), request);
                connection.commit();
                var reconciling = store.find(tenant, jobId).orElseThrow();

                byte[] wav = java.util.HexFormat.of().parseHex(
                        "524946462600000057415645666d74201000000001000100401f0000803e00000200100064617461020000000000");
                String sha = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(wav));
                var uploadRequest = new com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest(
                        tenant, principal, "package.wav", "audio/wav", wav.length, sha, "INTERNAL",
                        java.time.Duration.ofHours(1), Map.of("derivation", "TRANSCODE", "attemptId", claim.resolvedAttemptId()),
                        Instant.now().plusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
                var upload = artifacts.beginReconciledDeliveryPackage(uploadRequest, claim.resolvedAttemptId());
                artifacts.append(tenant, principal, upload.uploadId(), 0, wav);
                var staged = (S3PostgresqlMediaArtifactStore.StagedArtifact)
                        artifacts.stageReconciledDeliveryPackage(tenant, principal, upload.uploadId());

                var success = new ProviderAttemptObservation(attempt.query(), AttemptFinality.SUCCEEDED,
                        attempt.providerReceiptId(), Map.of(
                                "operationId", attempt.providerOperationId(), "outputSha256", sha,
                                "outputBytes", wav.length, "outputContentType", "audio/wav",
                                "sourceSha256", fixture.sourceSha256()),
                        PROVENANCE, Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
                var rightsChecks = new java.util.concurrent.atomic.AtomicInteger();
                var rolledBackArtifact = new java.util.concurrent.atomic.AtomicReference<String>();
                assertThatThrownBy(() -> store.finalizeReconciledTranscode(
                        connection, request, claim, success, artifacts, staged, upload.uploadId(), "correlation-" + jobId,
                        (transaction, exactRequest, exactClaim, digest, bytes) -> {
                            if (rightsChecks.incrementAndGet() == 1) return "rights-decision:test-t05";
                            try (PreparedStatement stagedReadback = transaction.prepareStatement("""
                                    SELECT artifact_id FROM media_upload_sessions
                                    WHERE tenant_id=? AND upload_id=? AND status='COMPLETED'
                                    """)) {
                                stagedReadback.setString(1, tenant);
                                stagedReadback.setString(2, upload.uploadId());
                                try (ResultSet rows = stagedReadback.executeQuery()) {
                                    assertThat(rows.next()).isTrue();
                                    rolledBackArtifact.set(rows.getString(1));
                                }
                            }
                            throw new SecurityException("fixture withdraws authority after T05 writes");
                        })).isInstanceOf(SecurityException.class).hasMessage("fixture withdraws authority after T05 writes");
                assertThat(rightsChecks).hasValue(2);
                // The outer transaction deliberately commits. The writer must already have rolled back its savepoint.
                connection.commit();
                assertThat(rolledBackArtifact.get()).isNotBlank();
                assertThat(artifacts.artifact(tenant, rolledBackArtifact.get())).isEmpty();
                assertThat(store.find(tenant, jobId)).contains(reconciling);
                assertThat(readOutputRows(tenant, jobId)).isEmpty();
                assertThat(readOutputsRecorded(tenant, jobId)).isFalse();
                assertThat(countNativeTerminalEvents(tenant, jobId)).isZero();
                assertThat(store.findProcessingAttempt(tenant, jobId, 1)).contains(attempt);
                assertThat(artifacts.upload(tenant, upload.uploadId())).hasValueSatisfying(session ->
                        assertThat(session.status().name()).isEqualTo("FINALIZING"));
                assertThat(PostgresqlMediaReconciliationLedger.readCompleted(connection, state.mapper(), request))
                        .isEmpty();
                var stillClaimed = PostgresqlMediaReconciliationLedger.claim(connection, state.mapper(), request);
                assertThat(stillClaimed).usingRecursiveComparison().ignoringFields("replayed").isEqualTo(claim);
                connection.commit();

                var receipt = store.finalizeReconciledTranscode(
                        connection, request, claim, success, artifacts, staged, upload.uploadId(), "correlation-" + jobId,
                        (transaction, exactRequest, exactClaim, digest, bytes) -> {
                            assertThat(transaction).isSameAs(connection);
                            assertThat(exactRequest).isEqualTo(request);
                            assertThat(exactClaim.fenceRef()).isEqualTo(claim.fenceRef());
                            assertThat(digest).isEqualTo(sha);
                            assertThat(bytes).isEqualTo(wav.length);
                            return "rights-decision:test-t05";
                        });
                connection.commit();

                var evidence = receipt.output();
                var artifact = evidence.artifact();
                assertThat(evidence.uploadId()).isEqualTo(upload.uploadId());
                assertThat(evidence.sha256()).isEqualTo(sha);
                assertThat(evidence.currentRightsDecisionRef()).isEqualTo("rights-decision:test-t05");
                var exactArtifact = artifacts.artifact(tenant, artifact).orElseThrow();
                assertThat(exactArtifact.principalId()).isEqualTo(principal);
                assertThat(exactArtifact.sha256()).isEqualTo(sha);
                var actualBytes = new java.io.ByteArrayOutputStream();
                assertThat(artifacts.copyContent(tenant, principal, artifact.artifactId(), exactArtifact.version(),
                        actualBytes, wav.length)).hasValueSatisfying(readback ->
                                assertThat(readback.sha256()).isEqualTo(sha));
                assertThat(actualBytes.toByteArray()).containsExactly(wav);
                assertThat(countNativeTerminalEvents(tenant, jobId)).isEqualTo(1);
                assertThat(readEvent(tenant, jobId).get("attributes")).isEqualTo(Map.of(
                        "jobId", jobId, "attemptId", claim.resolvedAttemptId(), "jobState", "COMPLETED",
                        "outputVersionRefs", List.of(artifact.canonicalRef()),
                        "transcodeResult", transcodePackageResult(artifact.canonicalRef())));
                assertThat(readOutputRows(tenant, jobId)).containsExactly(artifact.artifactId() + ":" + artifact.versionId());
                assertThat(store.find(tenant, jobId)).hasValueSatisfying(job -> {
                    assertThat(job.status()).isEqualTo(JobStatus.COMPLETED);
                    assertThat(job.version()).isEqualTo(receipt.terminalJobVersion());
                    assertThat(job.result()).containsEntry("transcodeResult", transcodePackageResult(artifact.canonicalRef()));
                });
                assertThat(store.findProcessingAttempt(tenant, jobId, 2)).isEmpty();
                assertThat(PostgresqlMediaReconciliationLedger.readCompleted(connection, state.mapper(), request))
                        .contains(receipt);
                connection.commit();
            } finally {
                state.release();
            }
        }
    }

    private static PostgresqlMediaReconciliationLedger.Claim claimReconciliationTogether(
            MediaAwsPostgresqlRuntimeState state, PostgresqlMediaReconciliationLedger.ClaimRequest request,
            CyclicBarrier start) throws Exception {
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            start.await(10, TimeUnit.SECONDS);
            var claim = PostgresqlMediaReconciliationLedger.claim(connection, state.mapper(), request);
            connection.commit();
            return claim;
        }
    }

    private static ProcessingJob markTypedTranscodeUnknown(PostgresqlMediaJobStore store, Fixture fixture) {
        ProcessingJob running = fixture.running();
        ProcessingJob unknown = new ProcessingJob(running.jobId(), running.requestId(), running.tenantId(),
                running.principalId(), running.artifactId(), running.jobType(), running.providerId(),
                JobStatus.OUTCOME_UNKNOWN, running.createdAt(), running.startedAt(),
                Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS), Map.of(),
                "PROCESSING_OUTCOME_UNKNOWN", running.version() + 1, running.expectedArtifactVersion(),
                running.requestFingerprint(), running.canonicalTargetOperationRef(),
                running.canonicalTargetOperationVersion());
        store.markOutcomeUnknown(running, fixture.attempt(), unknown, Map.of("providerOutcome", "UNKNOWN"),
                terminalEvent(unknown, "MEDIA_JOB_OUTCOME_UNKNOWN"));
        return unknown;
    }

    private static void insertReconciliationLedgerRow(
            Connection connection, ProcessingJob job, String principalId, String requestId, long epoch) throws Exception {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO media_job_reconciliation_ledger (
                    tenant_id, principal_id, job_id, reconciliation_request_id, reconciliation_request_fingerprint,
                    expected_job_version, accepted_request_snapshot_ref, original_submit_request_id,
                    original_submission_fingerprint, resolved_attempt_id, attempt_number, reconciliation_fence_ref,
                    fence_epoch, reconciling_job_revision_ref, reconciliation_receipt_ref, outcome,
                    t04_transition_ref, created_at, updated_at
                ) VALUES (?,?,?,?,?,?,?,?,?,?,1,?,?,?,?,'RECONCILING',?,?,?)
                """)) {
            String binding = job.jobId() + ":" + requestId;
            long now = System.currentTimeMillis();
            insert.setString(1, job.tenantId());
            insert.setString(2, principalId);
            insert.setString(3, job.jobId());
            insert.setString(4, requestId);
            insert.setString(5, "sha256:" + sha256(binding));
            insert.setLong(6, job.version());
            insert.setString(7, "snapshot:" + job.jobId());
            insert.setString(8, job.requestId());
            insert.setString(9, job.requestFingerprint());
            insert.setString(10, MediaAttemptId.fromPersistedKey(job.tenantId(), job.jobId(), 1));
            insert.setString(11, "fence:" + binding);
            insert.setLong(12, epoch);
            insert.setString(13, "revision:" + binding);
            insert.setString(14, "receipt:" + binding);
            insert.setString(15, "t04:" + binding);
            insert.setLong(16, now);
            insert.setLong(17, now);
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
    }

    private static Fixture startedTypedTranscode(PostgresqlMediaJobStore store, String suffix, String bucket)
            throws Exception {
        String tenant = "tenant-" + suffix;
        String principal = "principal-" + suffix;
        String sourceSha = sha256("source:" + suffix);
        String artifactId = "source-" + suffix;
        String sourceVersion = insertArtifact(tenant, principal, artifactId, sourceSha, bucket);
        ProcessingJob accepted = typedTranscodeJob("job-" + suffix, "request-" + suffix,
                tenant, principal, artifactId, sourceSha,
                Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
        var snapshot = transcodeSnapshot(accepted, sourceVersion, "private-destination@v1");
        var reservation = new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                "sha256:" + FINGERPRINT, 1000, 2000, 1, 0, List.of("acceptance-observation:test"));
        String workspaceId = workspaceForTenant(tenant);
        store.createTranscodeJob(accepted, FINGERPRINT, snapshot, reservation, acceptedEventFor(accepted),
                workspaceId);
        assertThat(store.lifecycleWorkspaceId(tenant, accepted.jobId())).contains(workspaceId);
        var lease = store.activateTranscodeReservation(accepted, snapshot, reservation,
                transcodeDispatchAuthority(accepted, 1, "activation"), "worker-" + suffix,
                Instant.now().plusSeconds(60));
        ProcessingJob running = store.find(tenant, accepted.jobId()).orElseThrow();
        store.markTranscodeEffectStarted(running, snapshot, reservation,
                transcodeDispatchAuthority(running, lease.fencingToken(), "before-crossing"), lease);
        var started = store.findProcessingAttempt(tenant, running.jobId(), 1).orElseThrow();
        var withReceipt = store.recordProviderReceipt(started, lease, "provider-run", "provider-receipt");
        return new Fixture(tenant, principal, running.jobId(), running.requestId(), artifactId,
                accepted, running, withReceipt, lease, sourceSha);
    }

    private static void assertNoPackageTerminalFinality(
            PostgresqlMediaJobStore store, Fixture fixture, Map<String, String> environment) throws Exception {
        String attemptId = MediaAttemptId.fromPersistedKey(
                fixture.tenantId(), fixture.jobId(), fixture.attempt().attemptNumber());
        Map<String, Object> result = Map.of(
                "operationRef", "media.deliver.transcode",
                "artifactType", "EXPLICIT_DELIVERY_OUTCOME",
                "result", Map.of(
                        "kind", "EXPLICIT_DELIVERY_OUTCOME",
                        "reference", "media-transcode-no-package:v1:" + attemptId,
                        "disposition", "NO_RECONSTRUCTION_OR_INFERENCE"));
        ProcessingJob completed = terminal(fixture.running(), JobStatus.COMPLETED,
                Map.of("providerResult", "verified-success", "outputVersionRefs", List.of(),
                        "transcodeResult", result), "");

        store.commitFinalOutcome(fixture.running(), fixture.attempt(), completed,
                observation(fixture), terminalEvent(completed, "media.job.completed"));

        assertThat(store.find(fixture.tenantId(), fixture.jobId())).hasValueSatisfying(readback -> {
            assertThat(readback.status()).isEqualTo(JobStatus.COMPLETED);
            assertThat(readback.result()).containsEntry("transcodeResult", result);
        });
        assertThat(store.findProcessingAttempt(fixture.tenantId(), fixture.jobId(), 1)).hasValueSatisfying(readback -> {
            assertThat(readback.finality()).isEqualTo(AttemptFinality.SUCCEEDED);
            assertThat(readback.providerReceiptId()).isEqualTo(fixture.attempt().providerReceiptId());
        });
        assertThat(countNativeTerminalEvents(fixture.tenantId(), fixture.jobId())).isEqualTo(1);
        assertThat(readOutputsRecorded(fixture.tenantId(), fixture.jobId())).isTrue();
        assertThat(readOutputRows(fixture.tenantId(), fixture.jobId())).isEmpty();
        assertThat(readEvent(fixture.tenantId(), fixture.jobId()).get("attributes")).isEqualTo(Map.of(
                "jobId", fixture.jobId(), "attemptId", attemptId, "jobState", "COMPLETED",
                "outputVersionRefs", List.of(), "transcodeResult", result));

        MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
        try {
            String aggregateRef = state.lifecycleIdentifierRedactor().redact("aggregate", fixture.jobId());
            var scope = testLifecycleScope(fixture.tenantId(), fixture.principalId(),
                    workspaceForTenant(fixture.tenantId()),
                    MediaNativeLifecycleFeedContracts.Operation.TERMINAL_JOB_READBACK);
            try (MediaNativeLifecycleFeedContracts.Store feed =
                         new PostgresqlMediaNativeLifecycleStoreFactory().create(environment)) {
                assertThat(feed.readTerminalJob(scope, aggregateRef, fixture.jobId()).transcodeResult())
                        .isEqualTo(result);
            }
        } finally {
            state.release();
        }
    }

    @Test
    void successfulUnmappedVisionCompletionCommitsCoreStateWithoutInventingAnEmptyManifestOrNativeEvent() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-unmapped", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            for (JobType jobType : List.of(JobType.VISION, JobType.MULTIMODAL)) {
                Fixture fixture = started(store, suffix + "-unmapped-" + jobType, true, jobType);
                ProcessingJob completed = terminal(fixture.running(), JobStatus.COMPLETED,
                        Map.of("providerResult", "source-succeeded-but-output-binding-unresolved"), "");

                ProcessingJob persisted = store.commitFinalOutcome(fixture.running(), fixture.attempt(), completed,
                        observation(fixture), terminalEvent(completed, "media.job.completed"));

                assertThat(persisted.status()).isEqualTo(JobStatus.COMPLETED);
                assertThat(store.find(fixture.tenantId(), fixture.jobId()).orElseThrow().status())
                        .isEqualTo(JobStatus.COMPLETED);
                assertThat(store.findProcessingAttempt(fixture.tenantId(), fixture.jobId(), 1).orElseThrow().finality())
                        .isEqualTo(AttemptFinality.SUCCEEDED);
                assertThat(readOutputsRecorded(fixture.tenantId(), fixture.jobId())).isFalse();
                assertThat(readOutputRows(fixture.tenantId(), fixture.jobId())).isEmpty();
                assertThat(countNativeTerminalEvents(fixture.tenantId(), fixture.jobId())).isZero();
            }
        }
    }

    @Test
    void persistsExactTypedInlineDetectV1EmptyManifestAndAttemptIdAtomically() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-vision-detect-inline", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            Fixture fixture = started(store, suffix + "-detect-v1", true,
                    JobType.VISION, VISION_DETECT_V1, 1L);
            ProcessingJob completed = terminal(fixture.running(), JobStatus.COMPLETED,
                    Map.of("outputVersionRefs", List.of()), "");

            ProcessingJob persisted = store.commitFinalOutcome(fixture.running(), fixture.attempt(), completed,
                    emptyResultObservation(fixture), terminalEvent(completed, "media.job.completed"));

            String attemptId = MediaAttemptId.fromPersistedKey(
                    fixture.tenantId(), fixture.jobId(), fixture.attempt().attemptNumber());
            assertThat(persisted.canonicalTargetOperationRef()).isEqualTo(VISION_DETECT_V1);
            assertThat(persisted.canonicalTargetOperationVersion()).isEqualTo(1L);
            assertThat(persisted.result()).isEqualTo(Map.of("outputVersionRefs", List.of()));
            assertThat(readOutputsRecorded(fixture.tenantId(), fixture.jobId())).isTrue();
            assertThat(readOutputRows(fixture.tenantId(), fixture.jobId())).isEmpty();
            assertThat(readAttemptResult(fixture.tenantId(), fixture.jobId())).isEmpty();
            assertThat(store.findProcessingAttempt(fixture.tenantId(), fixture.jobId(), 1).orElseThrow().finality())
                    .isEqualTo(AttemptFinality.SUCCEEDED);
            assertThat(countNativeTerminalEvents(fixture.tenantId(), fixture.jobId())).isEqualTo(1);
            assertThat(readEvent(fixture.tenantId(), fixture.jobId()).get("attributes")).isEqualTo(Map.of(
                    "jobId", fixture.jobId(), "attemptId", attemptId, "jobState", "COMPLETED",
                    "outputVersionRefs", List.of()));
        }
    }

    @Test
    void typedInlineVisionTerminalFeedJoinsCanonicalReadbackWithoutClaimingInlineResult() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-vision-feed-readback", suffix);
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            Fixture fixture = started(store, suffix + "-detect-feed", true,
                    JobType.VISION, VISION_DETECT_V1, 1L);
            ProcessingJob completed = terminal(fixture.running(), JobStatus.COMPLETED,
                    Map.of("outputVersionRefs", List.of()), "");

            ProcessingJob persisted = store.commitFinalOutcome(fixture.running(), fixture.attempt(), completed,
                    emptyResultObservation(fixture), terminalEvent(completed, "media.job.completed"));
            String attemptId = MediaAttemptId.fromPersistedKey(
                    fixture.tenantId(), fixture.jobId(), fixture.attempt().attemptNumber());

            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
            try {
                String aggregateRef = state.lifecycleIdentifierRedactor().redact("aggregate", fixture.jobId());
                var scope = testLifecycleScope(fixture.tenantId(), fixture.principalId(),
                        workspaceForTenant(fixture.tenantId()),
                        MediaNativeLifecycleFeedContracts.Operation.FEED_READ);
                try (MediaNativeLifecycleFeedContracts.Store feed =
                             new PostgresqlMediaNativeLifecycleStoreFactory().create(environment)) {
                    var page = feed.pull(scope, 10, "");
                    var terminalRecord = page.records().stream()
                            .map(MediaNativeLifecycleFeedContracts.FeedRecord::record)
                            .filter(record -> "media.job.completed".equals(record.event().eventType().wireName()))
                            .findFirst().orElseThrow();

                    assertThat(page.records()).hasSize(2);
                    assertThat(page.deliveryReceipt()).isNotBlank();
                    assertThat(terminalRecord.event().aggregateRef()).isEqualTo(aggregateRef);
                    assertThat(terminalRecord.event().aggregateVersion()).isEqualTo(persisted.version());
                    assertThat(terminalRecord.event().terminalReadbackRequired()).isTrue();
                    assertThat(terminalRecord.data()).containsOnlyKeys(
                            "jobId", "attemptId", "jobState", "outputVersionRefs")
                            .containsEntry("jobId", aggregateRef)
                            .containsEntry("jobState", "COMPLETED")
                            .containsEntry("outputVersionRefs", List.of());
                    assertThat(terminalRecord.data().get("attemptId")).isNotEqualTo(attemptId);
                    assertThat(terminalRecord.toPayload().toString())
                            .doesNotContain(fixture.tenantId(), fixture.principalId(), fixture.jobId(), attemptId,
                                    "transcodeResult", "inlineResult");

                    var readbackScope = testLifecycleScope(fixture.tenantId(), fixture.principalId(),
                            workspaceForTenant(fixture.tenantId()),
                            MediaNativeLifecycleFeedContracts.Operation.TERMINAL_JOB_READBACK);
                    var readback = feed.readTerminalJob(readbackScope, aggregateRef, fixture.jobId());
                    assertThat(readback.jobState()).isEqualTo("COMPLETED");
                    assertThat(readback.aggregateVersion()).isEqualTo(persisted.version());
                    assertThat(readback.terminal()).isTrue();
                    assertThat(readback.transcodeResult()).isEmpty();
                }
            } finally {
                state.release();
            }
        }
    }

    @Test
    void persistsExactTypedInlineClassifyV1EmptyManifestAndAttemptIdAtomically() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-vision-classify-inline", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            Fixture fixture = started(store, suffix + "-classify-v1", true,
                    JobType.VISION, VISION_CLASSIFY_V1, 1L);
            ProcessingJob completed = terminal(fixture.running(), JobStatus.COMPLETED,
                    Map.of("outputVersionRefs", List.of()), "");

            ProcessingJob persisted = store.commitFinalOutcome(fixture.running(), fixture.attempt(), completed,
                    emptyResultObservation(fixture), terminalEvent(completed, "media.job.completed"));

            String attemptId = MediaAttemptId.fromPersistedKey(
                    fixture.tenantId(), fixture.jobId(), fixture.attempt().attemptNumber());
            assertThat(persisted.canonicalTargetOperationRef()).isEqualTo(VISION_CLASSIFY_V1);
            assertThat(persisted.canonicalTargetOperationVersion()).isEqualTo(1L);
            assertThat(persisted.result()).isEqualTo(Map.of("outputVersionRefs", List.of()));
            assertThat(readOutputsRecorded(fixture.tenantId(), fixture.jobId())).isTrue();
            assertThat(readOutputRows(fixture.tenantId(), fixture.jobId())).isEmpty();
            assertThat(readAttemptResult(fixture.tenantId(), fixture.jobId())).isEmpty();
            assertThat(store.findProcessingAttempt(fixture.tenantId(), fixture.jobId(), 1).orElseThrow().finality())
                    .isEqualTo(AttemptFinality.SUCCEEDED);
            assertThat(countNativeTerminalEvents(fixture.tenantId(), fixture.jobId())).isEqualTo(1);
            assertThat(readEvent(fixture.tenantId(), fixture.jobId()).get("attributes")).isEqualTo(Map.of(
                    "jobId", fixture.jobId(), "attemptId", attemptId, "jobState", "COMPLETED",
                    "outputVersionRefs", List.of()));
        }
    }

    @Test
    void persistsSceneTextObservationOutputAndRejectsWrongMediaTypeOrOversizeAtomically() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-scene-text-observation", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            Fixture valid = started(store, suffix + "-valid", true,
                    JobType.VISION, SCENE_TEXT_OBSERVATION_CREATE_V1, 1L);
            String validOutputId = "scene-text-observation-valid-" + suffix;
            String validOutputVersion = insertArtifact(
                    valid.tenantId(), valid.principalId(), validOutputId, sha256("valid:" + suffix), bucket);
            setArtifactMediaTypeAndSize(valid.tenantId(), validOutputId, SCENE_TEXT_OBSERVATION_MEDIA_TYPE, 128);
            String validOutputRef = reference(validOutputId, validOutputVersion);
            ProcessingJob completed = terminal(valid.running(), JobStatus.COMPLETED,
                    Map.of("outputVersionRefs", List.of(validOutputRef)), "");

            store.commitFinalOutcome(valid.running(), valid.attempt(), completed,
                    emptyResultObservation(valid), terminalEvent(completed, "media.job.completed"));

            String attemptId = MediaAttemptId.fromPersistedKey(
                    valid.tenantId(), valid.jobId(), valid.attempt().attemptNumber());
            assertThat(readOutputRows(valid.tenantId(), valid.jobId())).containsExactly(
                    validOutputId + ":" + validOutputVersion);
            assertThat(readOutputsRecorded(valid.tenantId(), valid.jobId())).isTrue();
            assertThat(store.findProcessingAttempt(valid.tenantId(), valid.jobId(), 1).orElseThrow().finality())
                    .isEqualTo(AttemptFinality.SUCCEEDED);
            assertThat(countNativeTerminalEvents(valid.tenantId(), valid.jobId())).isEqualTo(1);
            assertThat(readEvent(valid.tenantId(), valid.jobId()).get("attributes")).isEqualTo(Map.of(
                    "jobId", valid.jobId(), "attemptId", attemptId, "jobState", "COMPLETED",
                    "outputVersionRefs", List.of(validOutputRef)));

            for (String invalidCase : List.of("wrong-media-type", "oversize")) {
                Fixture invalid = started(store, suffix + "-" + invalidCase, true,
                        JobType.VISION, SCENE_TEXT_OBSERVATION_CREATE_V1, 1L);
                String outputId = "scene-text-observation-" + invalidCase + "-" + suffix;
                String outputVersion = insertArtifact(
                        invalid.tenantId(), invalid.principalId(), outputId, sha256(invalidCase + ":" + suffix), bucket);
                setArtifactMediaTypeAndSize(invalid.tenantId(), outputId,
                        "wrong-media-type".equals(invalidCase) ? "application/octet-stream"
                                : SCENE_TEXT_OBSERVATION_MEDIA_TYPE,
                        "oversize".equals(invalidCase) ? 65_537 : 128);
                ProcessingJob invalidTerminal = terminal(invalid.running(), JobStatus.COMPLETED,
                        Map.of("outputVersionRefs", List.of(reference(outputId, outputVersion))), "");

                assertThatThrownBy(() -> store.commitFinalOutcome(
                        invalid.running(), invalid.attempt(), invalidTerminal,
                        emptyResultObservation(invalid), terminalEvent(invalidTerminal, "media.job.completed")))
                        .isInstanceOf(RuntimeException.class)
                        .satisfies(failure -> assertThat(failure.getCause())
                                .hasMessageContaining("source-defined media type and byte bound"));
                assertFinalizationWasRejectedWithoutWrites(store, invalid);
            }
        }
    }

    @Test
    void regionTrackRequiresOneExactCommittedArtifactButKeepsItsGenericOutputSchema() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-scene-text-region-track", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            Fixture valid = started(store, suffix + "-valid", true,
                    JobType.VISION, VISION_ARTIFACT_BACKED_V1, 1L);
            String outputId = "scene-text-region-track-output-" + suffix;
            String outputVersion = insertArtifact(
                    valid.tenantId(), valid.principalId(), outputId, sha256("region-track:" + suffix), bucket);
            // region.track retains its generic source-defined output schema; observation.create's MIME/size
            // constraints must not be applied to it.
            setArtifactMediaTypeAndSize(valid.tenantId(), outputId, "application/octet-stream", 65_537);
            String outputRef = reference(outputId, outputVersion);
            ProcessingJob completed = terminal(valid.running(), JobStatus.COMPLETED,
                    Map.of("outputVersionRefs", List.of(outputRef)), "");

            ProcessingJob persisted = store.commitFinalOutcome(valid.running(), valid.attempt(), completed,
                    emptyResultObservation(valid), terminalEvent(completed, "media.job.completed"));

            assertThat(persisted.status()).isEqualTo(JobStatus.COMPLETED);
            assertThat(persisted.canonicalTargetOperationRef()).isEqualTo(VISION_ARTIFACT_BACKED_V1);
            assertThat(persisted.canonicalTargetOperationVersion()).isEqualTo(1L);
            assertThat(readOutputRows(valid.tenantId(), valid.jobId())).containsExactly(outputId + ":" + outputVersion);
            assertThat(readOutputsRecorded(valid.tenantId(), valid.jobId())).isTrue();
            assertThat(countNativeTerminalEvents(valid.tenantId(), valid.jobId())).isEqualTo(1);
            @SuppressWarnings("unchecked") Map<String, Object> attributes =
                    (Map<String, Object>) readEvent(valid.tenantId(), valid.jobId()).get("attributes");
            assertThat(attributes).containsEntry("outputVersionRefs", List.of(outputRef));

            Fixture empty = started(store, suffix + "-empty", true,
                    JobType.VISION, VISION_ARTIFACT_BACKED_V1, 1L);
            ProcessingJob emptyCompleted = terminal(empty.running(), JobStatus.COMPLETED,
                    Map.of("outputVersionRefs", List.of()), "");
            assertThatThrownBy(() -> store.commitFinalOutcome(empty.running(), empty.attempt(), emptyCompleted,
                    emptyResultObservation(empty), terminalEvent(emptyCompleted, "media.job.completed")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("source-defined operation output mapping");
            assertFinalizationWasRejectedWithoutWrites(store, empty);
        }
    }

    @Test
    void mappedOperationRegistryMatchesP1TerminalOutputMappings() throws Exception {
        Path repositoryRoot = mediaRepositoryRoot();
        String source = Files.readString(repositoryRoot.resolve(".product-experience/pdp-1-domain-data/events.yaml"));
        int mappingStart = source.indexOf("        operationVariantMappings:");
        int visionStart = source.indexOf("\n          VISION:", mappingStart);
        int multimodalStart = source.indexOf("\n          MULTIMODAL:", visionStart);
        int mappingEnd = source.indexOf("\n      parentRequestedChildCancellation:", multimodalStart);
        assertThat(mappingStart).isGreaterThanOrEqualTo(0);
        assertThat(visionStart).isGreaterThan(mappingStart);
        assertThat(multimodalStart).isGreaterThan(visionStart);
        assertThat(mappingEnd).isGreaterThan(multimodalStart);

        Set<String> sourceVisionRefs = operationRefs(source.substring(visionStart, multimodalStart));
        Set<String> sourceMultimodalRefs = operationRefs(source.substring(multimodalStart, mappingEnd));
        int typedInlineStart = source.indexOf("\n            typedInline:", visionStart);
        int artifactBackedStart = source.indexOf("\n            artifactBacked:", typedInlineStart);
        assertThat(typedInlineStart).isGreaterThan(visionStart);
        assertThat(artifactBackedStart).isGreaterThan(typedInlineStart);
        Set<String> sourceTypedInlineVisionRefs = operationRefs(source.substring(typedInlineStart, artifactBackedStart));
        Set<String> sourceArtifactBackedVisionRefs = operationRefs(source.substring(artifactBackedStart, multimodalStart));

        assertThat(sourceVisionRefs).hasSize(22);
        assertThat(sourceMultimodalRefs).hasSize(7);
        assertThat(sourceTypedInlineVisionRefs).hasSize(20).contains(VISION_DETECT_V1, VISION_CLASSIFY_V1)
                .doesNotContain(VISION_ARTIFACT_BACKED_V1);
        assertThat(sourceArtifactBackedVisionRefs)
                .containsExactlyInAnyOrder(
                        VISION_ARTIFACT_BACKED_V1,
                        "media.operation.capability.media-vision-scene-text-observation-create");
        assertThat(PostgresqlMediaJobStore.locallyImplementedTypedInlineVisionOutputOperationRefs())
                .containsExactlyInAnyOrderElementsOf(sourceTypedInlineVisionRefs)
                .doesNotContain(
                        VISION_ARTIFACT_BACKED_V1,
                        "media.operation.capability.media-vision-scene-text-observation-create",
                        "media.operation.vision-analysis");
        assertThat(PostgresqlMediaJobStore.locallyImplementedVisionArtifactOutputOperationRefs())
                .containsExactlyInAnyOrder(SCENE_TEXT_OBSERVATION_CREATE_V1, VISION_ARTIFACT_BACKED_V1);
        assertThat(PostgresqlMediaJobStore.mappedTerminalOutputOperationRefs(JobType.VISION))
                .containsExactlyInAnyOrderElementsOf(sourceVisionRefs);
        assertThat(PostgresqlMediaJobStore.mappedTerminalOutputOperationRefs(JobType.MULTIMODAL))
                .containsExactlyInAnyOrderElementsOf(sourceMultimodalRefs);
    }

    @Test
    void missingManifestForExactMappedVisionOrMultimodalBindingRejectsBeforePersistingFinality() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-mapped-operation", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            List<OperationBinding> mappedOperations = List.of(
                    new OperationBinding(JobType.MULTIMODAL,
                            "media.operation.capability.media-multimodal-observe-source-grounded", 1L),
                    new OperationBinding(JobType.VISION, VISION_DETECT_V1, 1L),
                    new OperationBinding(JobType.VISION, VISION_ARTIFACT_BACKED_V1, 1L),
                    new OperationBinding(JobType.VISION, SCENE_TEXT_OBSERVATION_CREATE_V1, 1L));
            int mappedOperationIndex = 0;
            for (OperationBinding binding : mappedOperations) {
                Fixture fixture = started(store, suffix + "-mapped-" + binding.jobType() + "-" + mappedOperationIndex++, true,
                        binding.jobType(), binding.operationRef(), binding.operationVersion());
                ProcessingJob completed = terminal(fixture.running(), JobStatus.COMPLETED,
                        Map.of("providerResult", "source-succeeded-without-output-manifest"), "");

                assertThatThrownBy(() -> store.commitFinalOutcome(fixture.running(), fixture.attempt(), completed,
                        observation(fixture), terminalEvent(completed, "media.job.completed")))
                        .as("missing manifest for mapped %s operation %s",
                                binding.jobType(), binding.operationRef())
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("explicit outputVersionRefs manifest");

                assertThat(store.find(fixture.tenantId(), fixture.jobId()).orElseThrow().status())
                        .isEqualTo(JobStatus.RUNNING);
                assertThat(store.findProcessingAttempt(fixture.tenantId(), fixture.jobId(), 1).orElseThrow().finality())
                        .isEqualTo(AttemptFinality.UNKNOWN);
                assertThat(readOutputsRecorded(fixture.tenantId(), fixture.jobId())).isFalse();
                assertThat(readOutputRows(fixture.tenantId(), fixture.jobId())).isEmpty();
                assertThat(countNativeTerminalEvents(fixture.tenantId(), fixture.jobId())).isZero();
            }
        }
    }

    @Test
    void multimodalCompletionRequiresMappedV1BindingAndOneCurrentOwnedOutput() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-multimodal-mapped", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            Fixture valid = started(store, suffix + "-valid", true, JobType.MULTIMODAL,
                    MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1, 1L);
            String validOutputId = "multimodal-valid-output-" + suffix;
            String validOutputVersion = insertArtifact(valid.tenantId(), valid.principalId(), validOutputId,
                    sha256("multimodal-valid:" + suffix), bucket);
            String validReference = reference(validOutputId, validOutputVersion);
            setArtifactMediaTypeAndSize(valid.tenantId(), validOutputId, MULTIMODAL_RESULT_MEDIA_TYPE, 2);
            ProcessingJob completed = terminal(valid.running(), JobStatus.COMPLETED,
                    multimodalResult(validReference, validOutputId, validOutputVersion, 2,
                            MULTIMODAL_RESULT_CONTENT_SCHEMA_REF), "");

            ProcessingJob persisted = store.commitFinalOutcome(valid.running(), valid.attempt(), completed,
                    observation(valid), terminalEvent(completed, "media.job.completed"));

            assertThat(persisted.status()).isEqualTo(JobStatus.COMPLETED);
            assertThat(persisted.canonicalTargetOperationRef())
                    .isEqualTo(MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1);
            assertThat(persisted.canonicalTargetOperationVersion()).isEqualTo(1L);
            ProcessingJob durableReadback = store.find(valid.tenantId(), valid.jobId()).orElseThrow();
            assertThat(durableReadback.result().get("outputVersionRefs")).isEqualTo(List.of(validReference));
            assertThat(durableReadback.result().get("outputs")).isEqualTo(completed.result().get("outputs"));
            assertThat(readOutputsRecorded(valid.tenantId(), valid.jobId())).isTrue();
            assertThat(readOutputRows(valid.tenantId(), valid.jobId()))
                    .containsExactly(validOutputId + ":" + validOutputVersion);
            assertThat(countNativeTerminalEvents(valid.tenantId(), valid.jobId())).isEqualTo(1);
            @SuppressWarnings("unchecked") Map<String, Object> eventAttributes =
                    (Map<String, Object>) readEvent(valid.tenantId(), valid.jobId()).get("attributes");
            assertThat(eventAttributes).containsEntry("outputVersionRefs", List.of(validReference));

            Fixture missingTypedResult = started(store, suffix + "-missing-typed-result", true,
                    JobType.MULTIMODAL, MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1, 1L);
            String missingTypedOutputId = "multimodal-missing-typed-output-" + suffix;
            String missingTypedOutputVersion = insertArtifact(missingTypedResult.tenantId(),
                    missingTypedResult.principalId(), missingTypedOutputId,
                    sha256("multimodal-missing-typed:" + suffix), bucket);
            setArtifactMediaTypeAndSize(missingTypedResult.tenantId(), missingTypedOutputId,
                    MULTIMODAL_RESULT_MEDIA_TYPE, 2);
            ProcessingJob missingTypedTerminal = terminal(missingTypedResult.running(), JobStatus.COMPLETED,
                    Map.of("outputVersionRefs", List.of(reference(missingTypedOutputId, missingTypedOutputVersion))), "");
            assertMultimodalTerminalRejected(store, missingTypedResult, missingTypedTerminal);

            Fixture mismatchedTypedResult = started(store, suffix + "-mismatched-typed-result", true,
                    JobType.MULTIMODAL, MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1, 1L);
            String mismatchedOutputId = "multimodal-mismatched-typed-output-" + suffix;
            String mismatchedOutputVersion = insertArtifact(mismatchedTypedResult.tenantId(),
                    mismatchedTypedResult.principalId(), mismatchedOutputId,
                    sha256("multimodal-mismatched-typed:" + suffix), bucket);
            setArtifactMediaTypeAndSize(mismatchedTypedResult.tenantId(), mismatchedOutputId,
                    MULTIMODAL_RESULT_MEDIA_TYPE, 2);
            String mismatchedRef = reference(mismatchedOutputId, mismatchedOutputVersion);
            ProcessingJob mismatchedTerminal = terminal(mismatchedTypedResult.running(), JobStatus.COMPLETED,
                    multimodalResult(mismatchedRef, mismatchedOutputId, "av1_" + "0".repeat(32), 2,
                            MULTIMODAL_RESULT_CONTENT_SCHEMA_REF), "");
            assertMultimodalTerminalRejected(store, mismatchedTypedResult, mismatchedTerminal);

            Fixture wrongSchema = started(store, suffix + "-wrong-typed-schema", true,
                    JobType.MULTIMODAL, MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1, 1L);
            String wrongSchemaOutputId = "multimodal-wrong-schema-output-" + suffix;
            String wrongSchemaOutputVersion = insertArtifact(wrongSchema.tenantId(), wrongSchema.principalId(),
                    wrongSchemaOutputId, sha256("multimodal-wrong-schema:" + suffix), bucket);
            setArtifactMediaTypeAndSize(wrongSchema.tenantId(), wrongSchemaOutputId,
                    MULTIMODAL_RESULT_MEDIA_TYPE, 2);
            String wrongSchemaRef = reference(wrongSchemaOutputId, wrongSchemaOutputVersion);
            ProcessingJob wrongSchemaTerminal = terminal(wrongSchema.running(), JobStatus.COMPLETED,
                    multimodalResult(wrongSchemaRef, wrongSchemaOutputId, wrongSchemaOutputVersion, 2,
                            "media.multimodal.result-content.cross-modal.v0"), "");
            assertMultimodalTerminalRejected(store, wrongSchema, wrongSchemaTerminal);

            Fixture wrongByteLength = started(store, suffix + "-wrong-typed-byte-length", true,
                    JobType.MULTIMODAL, MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1, 1L);
            String wrongByteLengthOutputId = "multimodal-wrong-byte-length-output-" + suffix;
            String wrongByteLengthOutputVersion = insertArtifact(wrongByteLength.tenantId(),
                    wrongByteLength.principalId(), wrongByteLengthOutputId,
                    sha256("multimodal-wrong-byte-length:" + suffix), bucket);
            setArtifactMediaTypeAndSize(wrongByteLength.tenantId(), wrongByteLengthOutputId,
                    MULTIMODAL_RESULT_MEDIA_TYPE, 2);
            String wrongByteLengthRef = reference(wrongByteLengthOutputId, wrongByteLengthOutputVersion);
            ProcessingJob wrongByteLengthTerminal = terminal(wrongByteLength.running(), JobStatus.COMPLETED,
                    multimodalResult(wrongByteLengthRef, wrongByteLengthOutputId,
                            wrongByteLengthOutputVersion, 3, MULTIMODAL_RESULT_CONTENT_SCHEMA_REF), "");
            assertMultimodalTerminalRejected(store, wrongByteLength, wrongByteLengthTerminal);

            Fixture fractionalByteLength = started(store, suffix + "-fractional-typed-byte-length", true,
                    JobType.MULTIMODAL, MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1, 1L);
            String fractionalOutputId = "multimodal-fractional-byte-length-output-" + suffix;
            String fractionalOutputVersion = insertArtifact(fractionalByteLength.tenantId(),
                    fractionalByteLength.principalId(), fractionalOutputId,
                    sha256("multimodal-fractional-byte-length:" + suffix), bucket);
            setArtifactMediaTypeAndSize(fractionalByteLength.tenantId(), fractionalOutputId,
                    MULTIMODAL_RESULT_MEDIA_TYPE, 2);
            String fractionalRef = reference(fractionalOutputId, fractionalOutputVersion);
            Map<String, Object> fractionalResult = multimodalResult(fractionalRef, fractionalOutputId,
                    fractionalOutputVersion, new BigDecimal("2.0000000000000001"),
                    MULTIMODAL_RESULT_CONTENT_SCHEMA_REF);
            assertMultimodalTerminalRejected(store, fractionalByteLength,
                    terminal(fractionalByteLength.running(), JobStatus.COMPLETED, fractionalResult, ""));

            Fixture nonJsonOutput = started(store, suffix + "-non-json-typed-output", true,
                    JobType.MULTIMODAL, MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1, 1L);
            String nonJsonOutputId = "multimodal-non-json-output-" + suffix;
            String nonJsonOutputVersion = insertArtifact(nonJsonOutput.tenantId(), nonJsonOutput.principalId(),
                    nonJsonOutputId, sha256("multimodal-non-json:" + suffix), bucket);
            assertMultimodalRejected(store, nonJsonOutput,
                    List.of(reference(nonJsonOutputId, nonJsonOutputVersion)));

            Fixture forgedBinding = started(store, suffix + "-forged-binding", true, JobType.MULTIMODAL,
                    MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1, 1L);
            String forgedOutputId = "multimodal-forged-output-" + suffix;
            String forgedOutputVersion = insertArtifact(forgedBinding.tenantId(), forgedBinding.principalId(),
                    forgedOutputId, sha256("multimodal-forged:" + suffix), bucket);
            ProcessingJob callerClaimedUnmapped = new ProcessingJob(
                    forgedBinding.running().jobId(), forgedBinding.running().requestId(),
                    forgedBinding.running().tenantId(), forgedBinding.running().principalId(),
                    forgedBinding.running().artifactId(), forgedBinding.running().jobType(),
                    forgedBinding.running().providerId(), forgedBinding.running().status(),
                    forgedBinding.running().createdAt(), forgedBinding.running().startedAt(),
                    forgedBinding.running().completedAt(), forgedBinding.running().result(),
                    forgedBinding.running().failureCode(), forgedBinding.running().version(),
                    forgedBinding.running().expectedArtifactVersion(), forgedBinding.running().requestFingerprint(),
                    "media.operation.capability.media-multimodal-unmapped", 1L);
            String forgedOutputRef = reference(forgedOutputId, forgedOutputVersion);
            ProcessingJob forgedTerminal = terminal(callerClaimedUnmapped, JobStatus.COMPLETED,
                    Map.of("outputVersionRefs", List.of(forgedOutputRef)), "");
            assertThatThrownBy(() -> store.commitFinalOutcome(
                    callerClaimedUnmapped, forgedBinding.attempt(), forgedTerminal,
                    observation(forgedBinding), terminalEvent(forgedTerminal, "media.job.completed")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("persisted operation binding changed");
            assertFinalizationWasRejectedWithoutWrites(store, forgedBinding);

            Fixture empty = started(store, suffix + "-empty", true, JobType.MULTIMODAL,
                    MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1, 1L);
            assertMultimodalRejected(store, empty, List.of());

            Fixture multiple = started(store, suffix + "-multiple", true, JobType.MULTIMODAL,
                    MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1, 1L);
            String multipleAId = "multimodal-multiple-a-" + suffix;
            String multipleBId = "multimodal-multiple-b-" + suffix;
            String multipleA = reference(multipleAId, insertArtifact(multiple.tenantId(), multiple.principalId(),
                    multipleAId, sha256("multimodal-multiple-a:" + suffix), bucket));
            String multipleB = reference(multipleBId, insertArtifact(multiple.tenantId(), multiple.principalId(),
                    multipleBId, sha256("multimodal-multiple-b:" + suffix), bucket));
            assertMultimodalRejected(store, multiple, List.of(multipleA, multipleB).stream().sorted().toList());

            Fixture unsupported = started(store, suffix + "-unsupported", true, JobType.MULTIMODAL,
                    "media.operation.capability.media-multimodal-unmapped", 1L);
            String unsupportedId = "multimodal-unsupported-" + suffix;
            assertMultimodalRejected(store, unsupported, List.of(reference(unsupportedId,
                    insertArtifact(unsupported.tenantId(), unsupported.principalId(), unsupportedId,
                            sha256("multimodal-unsupported:" + suffix), bucket))));

            Fixture wrongOperationVersion = started(store, suffix + "-wrong-operation-version", true,
                    JobType.MULTIMODAL, MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1, 2L);
            String wrongOperationVersionId = "multimodal-wrong-operation-version-" + suffix;
            assertMultimodalRejected(store, wrongOperationVersion, List.of(reference(wrongOperationVersionId,
                    insertArtifact(wrongOperationVersion.tenantId(), wrongOperationVersion.principalId(),
                            wrongOperationVersionId, sha256("multimodal-wrong-operation-version:" + suffix), bucket))));

            Fixture wrongTenant = started(store, suffix + "-wrong-tenant", true, JobType.MULTIMODAL,
                    MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1, 1L);
            String wrongTenantId = "multimodal-wrong-tenant-" + suffix;
            assertMultimodalRejected(store, wrongTenant, List.of(reference(wrongTenantId,
                    insertArtifact("foreign-tenant-" + suffix, wrongTenant.principalId(), wrongTenantId,
                            sha256("multimodal-wrong-tenant:" + suffix), bucket))));

            Fixture wrongOwner = started(store, suffix + "-wrong-owner", true, JobType.MULTIMODAL,
                    MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1, 1L);
            String wrongOwnerId = "multimodal-wrong-owner-" + suffix;
            assertMultimodalRejected(store, wrongOwner, List.of(reference(wrongOwnerId,
                    insertArtifact(wrongOwner.tenantId(), "foreign-principal-" + suffix, wrongOwnerId,
                            sha256("multimodal-wrong-owner:" + suffix), bucket))));

            Fixture staleVersion = started(store, suffix + "-stale-version", true, JobType.MULTIMODAL,
                    MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1, 1L);
            String staleVersionId = "multimodal-stale-version-" + suffix;
            insertArtifact(staleVersion.tenantId(), staleVersion.principalId(), staleVersionId,
                    sha256("multimodal-stale-version:" + suffix), bucket);
            assertMultimodalRejected(store, staleVersion, List.of(reference(staleVersionId,
                    "av1_" + UUID.randomUUID().toString().replace("-", ""))));

            Fixture expiredOutput = started(store, suffix + "-expired-output", true, JobType.MULTIMODAL,
                    MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1, 1L);
            String expiredOutputId = "multimodal-expired-output-" + suffix;
            String expiredOutputVersion = insertArtifact(expiredOutput.tenantId(), expiredOutput.principalId(),
                    expiredOutputId, sha256("multimodal-expired-output:" + suffix), bucket);
            expireArtifact(expiredOutput.tenantId(), expiredOutputId);
            assertMultimodalRejected(store, expiredOutput, List.of(reference(expiredOutputId, expiredOutputVersion)));

            Fixture quarantinedOutput = started(store, suffix + "-quarantined-output", true, JobType.MULTIMODAL,
                    MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1, 1L);
            String quarantinedOutputId = "multimodal-quarantined-output-" + suffix;
            String quarantinedOutputVersion = insertArtifact(quarantinedOutput.tenantId(),
                    quarantinedOutput.principalId(), quarantinedOutputId,
                    sha256("multimodal-quarantined-output:" + suffix), bucket, "REJECTED");
            assertMultimodalRejected(store, quarantinedOutput,
                    List.of(reference(quarantinedOutputId, quarantinedOutputVersion)));
        }
    }

    @Test
    void mappedVisionAndMultimodalCompletionFeedExactOutputRefsAndReadBackCanonicalState() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-operation-feed-readback", suffix);
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            List<OperationBinding> operations = List.of(
                    new OperationBinding(JobType.VISION, VISION_ARTIFACT_BACKED_V1, 1L),
                    new OperationBinding(JobType.MULTIMODAL, MULTIMODAL_OBSERVE_SOURCE_GROUNDED_V1, 1L));
            for (int index = 0; index < operations.size(); index++) {
                OperationBinding binding = operations.get(index);
                Fixture fixture = started(store, suffix + "-feed-" + index, true,
                        binding.jobType(), binding.operationRef(), binding.operationVersion());
                String outputId = "operation-feed-output-" + index + "-" + suffix;
                String outputVersion = insertArtifact(fixture.tenantId(), fixture.principalId(), outputId,
                        sha256("operation-feed-output:" + index + ":" + suffix), bucket);
                String outputRef = reference(outputId, outputVersion);
                if (binding.jobType() == JobType.MULTIMODAL) {
                    setArtifactMediaTypeAndSize(fixture.tenantId(), outputId, MULTIMODAL_RESULT_MEDIA_TYPE, 2);
                }
                Map<String, Object> completedResult = binding.jobType() == JobType.MULTIMODAL
                        ? multimodalResult(outputRef, outputId, outputVersion, 2,
                                MULTIMODAL_RESULT_CONTENT_SCHEMA_REF)
                        : Map.of("outputVersionRefs", List.of(outputRef));
                ProcessingJob completed = terminal(fixture.running(), JobStatus.COMPLETED,
                        completedResult, "");

                ProcessingJob persisted = store.commitFinalOutcome(fixture.running(), fixture.attempt(), completed,
                        emptyResultObservation(fixture), terminalEvent(completed, "media.job.completed"));
                assertThat(persisted.canonicalTargetOperationRef()).isEqualTo(binding.operationRef());
                assertThat(persisted.canonicalTargetOperationVersion()).isEqualTo(binding.operationVersion());
                assertThat(readOutputRows(fixture.tenantId(), fixture.jobId()))
                        .containsExactly(outputId + ":" + outputVersion);
                assertThat(countNativeTerminalEvents(fixture.tenantId(), fixture.jobId())).isEqualTo(1);

                MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
                try {
                    String aggregateRef = state.lifecycleIdentifierRedactor()
                            .redact("aggregate", fixture.jobId());
                    String outputAlias = state.lifecycleIdentifierRedactor()
                            .redact("output-version", outputRef);
                    try (MediaNativeLifecycleFeedContracts.Store feed =
                                 new PostgresqlMediaNativeLifecycleStoreFactory().create(environment)) {
                        var page = feed.pull(testLifecycleScope(fixture.tenantId(), fixture.principalId(),
                                workspaceForTenant(fixture.tenantId()),
                                MediaNativeLifecycleFeedContracts.Operation.FEED_READ), 10, "");
                        var terminalRecord = page.records().stream()
                                .map(MediaNativeLifecycleFeedContracts.FeedRecord::record)
                                .filter(record -> "media.job.completed".equals(
                                        record.event().eventType().wireName()))
                                .findFirst().orElseThrow();
                        assertThat(terminalRecord.event().aggregateRef()).isEqualTo(aggregateRef);
                        assertThat(terminalRecord.event().aggregateVersion()).isEqualTo(persisted.version());
                        assertThat(terminalRecord.data()).containsEntry("outputVersionRefs", List.of(outputAlias))
                                .doesNotContainKey("operationRef");
                        assertThat(terminalRecord.toPayload().toString())
                                .doesNotContain(fixture.tenantId(), fixture.principalId(), fixture.jobId(),
                                        outputId, outputVersion, binding.operationRef());

                        var readback = feed.readTerminalJob(testLifecycleScope(fixture.tenantId(),
                                fixture.principalId(), workspaceForTenant(fixture.tenantId()),
                                MediaNativeLifecycleFeedContracts.Operation.TERMINAL_JOB_READBACK),
                                aggregateRef, fixture.jobId());
                        assertThat(readback.jobState()).isEqualTo("COMPLETED");
                        assertThat(readback.aggregateVersion()).isEqualTo(persisted.version());
                        assertThat(readback.terminal()).isTrue();
                        assertThat(readback.transcodeResult()).isEmpty();
                    }
                } finally {
                    state.release();
                }
            }
        }
    }

    @Test
    void rejectsEmptyManifestForUnsupportedOrArtifactBackedVisionBindingBeforePersistingFinality() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-vision-wrong-binding", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            List<OperationBinding> wrongBindings = List.of(
                    new OperationBinding(JobType.VISION, VISION_CLASSIFY_V1, 2L),
                    new OperationBinding(JobType.VISION, VISION_ARTIFACT_BACKED_V1, 1L),
                    new OperationBinding(JobType.VISION, VISION_DETECT_V1, 2L),
                    new OperationBinding(JobType.VISION, "media.operation.capability.media-vision-unknown", 1L));
            for (int index = 0; index < wrongBindings.size(); index++) {
                OperationBinding binding = wrongBindings.get(index);
                Fixture fixture = started(store, suffix + "-wrong-" + index, true,
                        binding.jobType(), binding.operationRef(), binding.operationVersion());
                ProcessingJob completed = terminal(fixture.running(), JobStatus.COMPLETED,
                        Map.of("outputVersionRefs", List.of()), "");

                assertThatThrownBy(() -> store.commitFinalOutcome(fixture.running(), fixture.attempt(), completed,
                        observation(fixture), terminalEvent(completed, "media.job.completed")))
                        .as("empty manifest for Vision binding %s v%s",
                                binding.operationRef(), binding.operationVersion())
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("source-defined operation output mapping");

                assertFinalizationWasRejectedWithoutWrites(store, fixture);
            }
        }
    }

    @Test
    void rejectsTypedInlineVisionV1CompletionThatWouldPersistTypedInlineResultValues() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-vision-inline-not-persisted", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            List<String> operations = List.of(VISION_DETECT_V1, VISION_CLASSIFY_V1);
            for (int index = 0; index < operations.size(); index++) {
                String operationRef = operations.get(index);
                Fixture jobResultFixture = started(store, suffix + "-job-result-" + index, true,
                        JobType.VISION, operationRef, 1L);
                ProcessingJob jobResultWithTypedValue = terminal(jobResultFixture.running(), JobStatus.COMPLETED,
                        Map.of("outputVersionRefs", List.of(),
                                "typedInlineResult", Map.of("analysisRef", "inline:analysis:v1")), "");
                assertThatThrownBy(() -> store.commitFinalOutcome(
                        jobResultFixture.running(), jobResultFixture.attempt(), jobResultWithTypedValue,
                        emptyResultObservation(jobResultFixture),
                        terminalEvent(jobResultWithTypedValue, "media.job.completed")))
                        .as("inline job result for %s", operationRef)
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("typed-inline Vision result values are nonpersistent");
                assertFinalizationWasRejectedWithoutWrites(store, jobResultFixture);

                Fixture attemptResultFixture = started(store, suffix + "-attempt-result-" + index, true,
                        JobType.VISION, operationRef, 1L);
                ProcessingJob completed = terminal(attemptResultFixture.running(), JobStatus.COMPLETED,
                        Map.of("outputVersionRefs", List.of()), "");
                ProviderAttemptObservation attemptResultWithTypedValue = new ProviderAttemptObservation(
                        attemptResultFixture.attempt().query(), AttemptFinality.SUCCEEDED,
                        attemptResultFixture.attempt().providerReceiptId(),
                        Map.of("typedInlineResult", Map.of("analysisRef", "inline:analysis:v1")),
                        PROVENANCE, Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
                assertThatThrownBy(() -> store.commitFinalOutcome(
                        attemptResultFixture.running(), attemptResultFixture.attempt(), completed,
                        attemptResultWithTypedValue, terminalEvent(completed, "media.job.completed")))
                        .as("inline attempt result for %s", operationRef)
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("typed-inline Vision result values are nonpersistent");
                assertFinalizationWasRejectedWithoutWrites(store, attemptResultFixture);
            }
        }
    }

    @Test
    void emptyTypedInlineVisionManifestRequiresTheOperationBindingPersistedOnTheJobRow() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-vision-persisted-binding", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            Fixture fixture = started(store, suffix + "-persisted-classify", true,
                    JobType.VISION, VISION_CLASSIFY_V1, 1L);
            ProcessingJob callerClaimedDetect = new ProcessingJob(
                    fixture.running().jobId(), fixture.running().requestId(), fixture.running().tenantId(),
                    fixture.running().principalId(), fixture.running().artifactId(), fixture.running().jobType(),
                    fixture.running().providerId(), fixture.running().status(), fixture.running().createdAt(),
                    fixture.running().startedAt(), fixture.running().completedAt(), fixture.running().result(),
                    fixture.running().failureCode(), fixture.running().version(),
                    fixture.running().expectedArtifactVersion(), fixture.running().requestFingerprint(),
                    VISION_DETECT_V1, 1L);
            ProcessingJob completed = terminal(callerClaimedDetect, JobStatus.COMPLETED,
                    Map.of("outputVersionRefs", List.of()), "");

            assertThatThrownBy(() -> store.commitFinalOutcome(callerClaimedDetect, fixture.attempt(), completed,
                    emptyResultObservation(fixture), terminalEvent(completed, "media.job.completed")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Media job persisted operation binding changed before finalization");

            assertFinalizationWasRejectedWithoutWrites(store, fixture);
        }
    }

    @Test
    void unknownVisionBindingCannotBypassPersistedClassificationByOmittingOutputManifest() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-vision-unknown-binding-bypass", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String unknownVisionOperation = "media.operation.capability.media-vision-unmapped";

            Fixture finalization = started(store, suffix + "-finalization", true,
                    JobType.VISION, VISION_CLASSIFY_V1, 1L);
            ProcessingJob callerClaimedUnknown = new ProcessingJob(
                    finalization.running().jobId(), finalization.running().requestId(),
                    finalization.running().tenantId(), finalization.running().principalId(),
                    finalization.running().artifactId(), finalization.running().jobType(),
                    finalization.running().providerId(), finalization.running().status(),
                    finalization.running().createdAt(), finalization.running().startedAt(),
                    finalization.running().completedAt(), finalization.running().result(),
                    finalization.running().failureCode(), finalization.running().version(),
                    finalization.running().expectedArtifactVersion(), finalization.running().requestFingerprint(),
                    unknownVisionOperation, 1L);
            ProcessingJob forgedTerminal = terminal(callerClaimedUnknown, JobStatus.COMPLETED,
                    Map.of("arbitraryResult", "must-not-persist"), "");

            assertThatThrownBy(() -> store.commitFinalOutcome(callerClaimedUnknown, finalization.attempt(),
                    forgedTerminal, observation(finalization),
                    terminalEvent(forgedTerminal, "media.job.completed")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("persisted operation binding changed");
            assertFinalizationWasRejectedWithoutWrites(store, finalization);

            Fixture recovery = started(store, suffix + "-recovery", true,
                    JobType.VISION, VISION_CLASSIFY_V1, 1L);
            expireTranscodeLease(recovery.running());
            ProcessingJob recoveryCallerClaimedUnknown = new ProcessingJob(
                    recovery.running().jobId(), recovery.running().requestId(), recovery.running().tenantId(),
                    recovery.running().principalId(), recovery.running().artifactId(), recovery.running().jobType(),
                    recovery.running().providerId(), recovery.running().status(), recovery.running().createdAt(),
                    recovery.running().startedAt(), recovery.running().completedAt(), recovery.running().result(),
                    recovery.running().failureCode(), recovery.running().version(),
                    recovery.running().expectedArtifactVersion(), recovery.running().requestFingerprint(),
                    unknownVisionOperation, 1L);
            ProcessingJob recoveryForgedTerminal = terminal(recoveryCallerClaimedUnknown, JobStatus.COMPLETED,
                    Map.of("arbitraryResult", "must-not-persist"), "");

            assertThatThrownBy(() -> store.resolveExpiredAttempt(recoveryCallerClaimedUnknown,
                    recovery.attempt(), recoveryForgedTerminal, observation(recovery),
                    terminalEvent(recoveryForgedTerminal, "media.job.completed")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("persisted operation binding changed");
            assertFinalizationWasRejectedWithoutWrites(store, recovery);
        }
    }

    @Test
    void expiredAttemptFinalizationRequiresThePersistedTypedInlineVisionBinding() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-vision-recovery-binding", suffix);
        createBucket(bucket);
        Map<String, String> environment = environment(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            Fixture fixture = started(store, suffix + "-classify", true,
                    JobType.VISION, VISION_CLASSIFY_V1, 1L);
            expireTranscodeLease(fixture.running());

            ProcessingJob callerClaimedDetect = new ProcessingJob(
                    fixture.running().jobId(), fixture.running().requestId(), fixture.running().tenantId(),
                    fixture.running().principalId(), fixture.running().artifactId(), fixture.running().jobType(),
                    fixture.running().providerId(), fixture.running().status(), fixture.running().createdAt(),
                    fixture.running().startedAt(), fixture.running().completedAt(), fixture.running().result(),
                    fixture.running().failureCode(), fixture.running().version(),
                    fixture.running().expectedArtifactVersion(), fixture.running().requestFingerprint(),
                    VISION_DETECT_V1, 1L);
            ProcessingJob forgedTerminal = terminal(callerClaimedDetect, JobStatus.COMPLETED,
                    Map.of("outputVersionRefs", List.of()), "");

            assertThatThrownBy(() -> store.resolveExpiredAttempt(callerClaimedDetect, fixture.attempt(), forgedTerminal,
                    emptyResultObservation(fixture), terminalEvent(forgedTerminal, "media.job.completed")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("persisted operation binding changed");
            assertFinalizationWasRejectedWithoutWrites(store, fixture);

            ProcessingJob typedResult = terminal(fixture.running(), JobStatus.COMPLETED,
                    Map.of("outputVersionRefs", List.of(), "typedInlineResult", Map.of("analysisRef", "inline:v1")), "");
            assertThatThrownBy(() -> store.resolveExpiredAttempt(fixture.running(), fixture.attempt(), typedResult,
                    emptyResultObservation(fixture), terminalEvent(typedResult, "media.job.completed")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("typed-inline Vision result values are nonpersistent");
            assertFinalizationWasRejectedWithoutWrites(store, fixture);

            ProcessingJob completed = terminal(fixture.running(), JobStatus.COMPLETED,
                    Map.of("outputVersionRefs", List.of()), "");
            ProcessingJob persisted = store.resolveExpiredAttempt(fixture.running(), fixture.attempt(), completed,
                    emptyResultObservation(fixture), terminalEvent(completed, "media.job.completed"));
            assertThat(persisted.status()).isEqualTo(JobStatus.COMPLETED);
            assertThat(countNativeTerminalEvents(fixture.tenantId(), fixture.jobId())).isEqualTo(1);
            assertThat(readEvent(fixture.tenantId(), fixture.jobId()).get("attributes")).isEqualTo(Map.of(
                    "jobId", fixture.jobId(),
                    "attemptId", MediaAttemptId.fromPersistedKey(
                            fixture.tenantId(), fixture.jobId(), fixture.attempt().attemptNumber()),
                    "jobState", "COMPLETED", "outputVersionRefs", List.of()));

            try (PostgresqlMediaJobStore restarted = new PostgresqlMediaJobStore()) {
                ProcessingJob readback = restarted.find(fixture.tenantId(), fixture.jobId()).orElseThrow();
                assertThat(readback.canonicalTargetOperationRef()).isEqualTo(VISION_CLASSIFY_V1);
                assertThat(readback.canonicalTargetOperationVersion()).isEqualTo(1L);
                assertThat(readback.status()).isEqualTo(JobStatus.COMPLETED);
            }

            MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
            try {
                String aggregateRef = state.lifecycleIdentifierRedactor().redact("aggregate", fixture.jobId());
                var scope = testLifecycleScope(fixture.tenantId(), fixture.principalId(),
                        workspaceForTenant(fixture.tenantId()),
                        MediaNativeLifecycleFeedContracts.Operation.TERMINAL_JOB_READBACK);
                try (MediaNativeLifecycleFeedContracts.Store feed =
                             new PostgresqlMediaNativeLifecycleStoreFactory().create(environment)) {
                    var readback = feed.readTerminalJob(scope, aggregateRef, fixture.jobId());
                    assertThat(readback.jobState()).isEqualTo("COMPLETED");
                    assertThat(readback.aggregateVersion()).isEqualTo(persisted.version());
                }
            } finally {
                state.release();
            }
        }
    }

    @Test
    void persistsExactTranscodeAcceptanceAndRejectsLegacyOrChangedReplay() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("typed-transcode", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String artifactId = "source-" + suffix;
            String tenant = "tenant-" + suffix;
            String principal = "principal-" + suffix;
            String requestId = "request-" + suffix;
            String sourceSha = sha256("source:" + suffix);
            String sourceVersion = insertArtifact(tenant, principal, artifactId, sourceSha, bucket);
            Instant at = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            ProcessingJob accepted = typedTranscodeJob("job-" + suffix, requestId, tenant, principal, artifactId, sourceSha, at);
            var retained = transcodeSnapshot(accepted, sourceVersion, "destination@v1");
            String workspaceId = workspaceForTenant(tenant);

            assertThatThrownBy(() -> store.create(accepted, FINGERPRINT))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.createTranscodeJob(accepted, FINGERPRINT,
                    transcodeSnapshot(accepted, "different-source-version", "destination@v1"),
                    acceptedEventFor(accepted), workspaceId))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("exact owned source version");
            assertThat(store.findByRequest(tenant, requestId)).isEmpty();

            assertThat(store.createTranscodeJob(accepted, FINGERPRINT, retained, acceptedEventFor(accepted),
                    workspaceId)).isEqualTo(accepted);
            ProcessingJob retry = typedTranscodeJob("replay-" + suffix, requestId, tenant, principal, artifactId, sourceSha, at);
            var reservation = new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                    "sha256:" + FINGERPRINT, 1000, 2000, 1, 0, List.of("approval-observation:test"));
            assertThatThrownBy(() -> store.createTranscodeJob(retry, FINGERPRINT,
                    transcodeSnapshot(retry, sourceVersion, "destination@v1"), reservation,
                    acceptedEventFor(retry), workspaceId))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("reservation is unavailable");
            assertThat(store.createTranscodeJob(retry, FINGERPRINT,
                    transcodeSnapshot(retry, sourceVersion, "destination@v1"), acceptedEventFor(retry),
                    workspaceId)).isEqualTo(accepted);
            assertThatThrownBy(() -> store.createTranscodeJob(retry, FINGERPRINT,
                    transcodeSnapshot(retry, sourceVersion, "destination@v2"),
                    acceptedEventFor(retry), workspaceId))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("different transcode submission snapshot");

            ProcessingJob legacy = new ProcessingJob("legacy-" + suffix, requestId, tenant, principal,
                    artifactId, JobType.TRANSCODE, "provider-local", JobStatus.ACCEPTED, at, null, null, Map.of(), "",
                    1, "sha256:" + sourceSha, accepted.requestFingerprint());
            assertThatThrownBy(() -> store.create(legacy, FINGERPRINT, workspaceId))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("different submission");
            assertThat(store.findTranscodeSubmissionSnapshot("foreign-tenant", accepted.jobId())).isEmpty();
            try (PostgresqlMediaJobStore restarted = new PostgresqlMediaJobStore()) {
                assertThat(restarted.findTranscodeSubmissionSnapshot(tenant, accepted.jobId())).contains(retained);
                assertThat(restarted.findTranscodeSubmissionSnapshot(tenant, retry.jobId())).isEmpty();
            }
            try (Connection connection = DriverManager.getConnection(
                         POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 PreparedStatement query = connection.prepareStatement(
                         "SELECT COUNT(*) FROM media_processing_lifecycle_outbox WHERE tenant_id=? AND event_type='media.job.accepted'")) {
                query.setString(1, tenant);
                try (ResultSet row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isEqualTo(1);
                }
            }
        }
    }

    @Test
    void onlyExactUndispatchedCancellationReleasesReservedTranscodeForRecovery() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("cancel-reserved", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String tenant = "tenant-" + suffix, principal = "principal-" + suffix;
            String sourceSha = sha256("source:" + suffix), artifact = "source-" + suffix;
            String sourceVersion = insertArtifact(tenant, principal, artifact, sourceSha, bucket);
            ProcessingJob accepted = typedTranscodeJob("job-" + suffix, "request-" + suffix,
                    tenant, principal, artifact, sourceSha, Instant.now());
            var snapshot = transcodeSnapshot(accepted, sourceVersion, "private-destination@v1");
            var reservation = new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                    "sha256:" + FINGERPRINT, 1000, 2000, 1, 0, List.of("approval-observation:test"));
            store.createTranscodeJob(accepted, FINGERPRINT, snapshot, reservation, acceptedEventFor(accepted),
                    workspaceForTenant(tenant));
            assertThat(store.recoverable(1_000)).noneMatch(job -> job.jobId().equals(accepted.jobId()));
            try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                    POSTGRES.getPassword()); PreparedStatement update = connection.prepareStatement(
                    "UPDATE media_processing_jobs SET result_json=? WHERE tenant_id=? AND job_id=?")) {
                update.setString(2, tenant); update.setString(3, accepted.jobId());
                update.setString(1, "{\"cancellationRequest\":{\"operationRef\":\"media.operation-slice.cancel-job\","
                        + "\"state\":\"CANCEL_REQUESTED\",\"providerOutcome\":\"UNKNOWN\"}}");
                update.executeUpdate();
                assertThat(store.recoverable(1_000)).noneMatch(job -> job.jobId().equals(accepted.jobId()));
                update.setString(1, "{\"cancellationRequest\":{\"operationRef\":\"media.operation-slice.cancel-job\","
                        + "\"state\":\"CANCEL_REQUESTED\",\"providerOutcome\":\"NO_DISPATCH\"}}");
                update.executeUpdate();
                assertThat(store.recoverable(1_000)).anyMatch(job -> job.jobId().equals(accepted.jobId()));
            }
        }
    }

    @Test
    void reconcilesOnlyExactUnstartedReservedTranscodeCancellation() throws Exception {
        verifyUnstartedReservedTranscodeCancellation(false);
    }

    @Test
    void reconcilesUnstartedReservedTranscodeAfterDelegationWithoutDispatch() throws Exception {
        verifyUnstartedReservedTranscodeCancellation(true);
    }

    @Test
    void failsOnlyUnstartedReservedTranscodeOnExactDelegationDenial() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("refused-reservation", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String tenant = "tenant-" + suffix, principal = "principal-" + suffix;
            String sourceSha = sha256("source:" + suffix), artifact = "source-" + suffix;
            String sourceVersion = insertArtifact(tenant, principal, artifact, sourceSha, bucket);
            ProcessingJob accepted = typedTranscodeJob("job-" + suffix, "request-" + suffix,
                    tenant, principal, artifact, sourceSha, Instant.now());
            var snapshot = transcodeSnapshot(accepted, sourceVersion, "private-destination@v1");
            var reservation = new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                    "sha256:" + FINGERPRINT, 1000, 2000, 1, 0, List.of("approval-observation:test"));
            store.createTranscodeJob(accepted, FINGERPRINT, snapshot, reservation, acceptedEventFor(accepted),
                    workspaceForTenant(tenant));
            ProcessingJob persisted = store.find(tenant, accepted.jobId()).orElseThrow();
            var result = Map.<String, Object>of("providerOutcome", "NO_EFFECT_PROVEN", "workloadDecision", "DENIED");
            ProcessingJob wrong = terminal(persisted, JobStatus.FAILED, result, "UNRELATED_FAILURE");
            assertThatThrownBy(() -> store.failReservedTranscode(persisted, wrong, terminalEvent(wrong, "media.job.failed")))
                    .isInstanceOf(IllegalArgumentException.class);
            ProcessingJob failed = terminal(persisted, JobStatus.FAILED, result, "WORKLOAD_DELEGATION_DENIED");
            verifyUnmarkedIdentityAndReservationFences(store, persisted, failed);
            assertThat(store.failReservedTranscode(persisted, failed, terminalEvent(failed, "media.job.failed")).status())
                    .isEqualTo(JobStatus.FAILED);
            assertThat(store.find(tenant, accepted.jobId()).orElseThrow().result()).isEqualTo(result);
            assertThat(store.findProcessingAttempt(tenant, accepted.jobId(), 1)).hasValueSatisfying(attempt -> {
                assertThat(attempt.finality()).isEqualTo(AttemptFinality.NO_EFFECT_PROVEN);
                assertThat(attempt.providerOperationId()).isEmpty();
                assertThat(attempt.providerReceiptId()).isEmpty();
            });
            assertThat(countNativeTerminalEvents(tenant, accepted.jobId())).isEqualTo(1);
            assertThatThrownBy(() -> store.failReservedTranscode(persisted, failed, terminalEvent(failed, "media.job.failed")))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    private static void verifyUnmarkedIdentityAndReservationFences(
            PostgresqlMediaJobStore store, ProcessingJob expected, ProcessingJob terminal) throws SQLException {
        String eventType = terminal.status() == JobStatus.CANCELLED ? "media.job.cancelled" : "media.job.failed";
        for (ProcessingJob changed : List.of(
                withTranscodeIdentity(terminal, "other-provider", terminal.requestFingerprint()),
                withTranscodeIdentity(terminal, terminal.providerId(), "sha256:" + PROVENANCE))) {
            assertThatThrownBy(() -> store.reconcileExpired(expected, changed, terminalEvent(changed, eventType)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("terminal identity");
        }
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = connection.prepareStatement("""
                     SELECT transcode_reservation::text FROM media_processing_attempts
                     WHERE tenant_id=? AND job_id=? AND attempt_number=1
                     """);
             var alter = connection.prepareStatement("""
                     UPDATE media_processing_attempts SET transcode_reservation=CAST(? AS jsonb), fencing_token=?
                     WHERE tenant_id=? AND job_id=? AND attempt_number=1
                     """);
             var job = connection.prepareStatement(
                     "UPDATE media_processing_jobs SET lease_token=? WHERE tenant_id=? AND job_id=?")) {
            query.setString(1, expected.tenantId());
            query.setString(2, expected.jobId());
            String original;
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                original = row.getString(1);
            }
            alter.setString(3, expected.tenantId());
            alter.setString(4, expected.jobId());
            job.setString(2, expected.tenantId());
            job.setString(3, expected.jobId());
            // V102 requires a JSON object for an unowned attempt. Lose the binding inside that object.
            for (String damaged : List.of("{}", original.replace("media-attempt-v1:", "other-attempt:"),
                    original.replace("media-dispatch-intent-v1:", "other-intent:"), original)) {
                long fence = damaged.equals(original) ? 7 : 1;
                alter.setString(1, damaged);
                alter.setLong(2, fence);
                job.setLong(1, fence);
                assertThat(alter.executeUpdate()).isEqualTo(1);
                assertThat(job.executeUpdate()).isEqualTo(1);
                assertThatThrownBy(() -> store.reconcileExpired(expected, terminal, terminalEvent(terminal, eventType)))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("reservation");
                assertThat(store.find(expected.tenantId(), expected.jobId())).contains(expected);
                assertThat(countNativeTerminalEvents(expected.tenantId(), expected.jobId())).isZero();
            }
            alter.setString(1, original);
            alter.setLong(2, 1);
            job.setLong(1, 1);
            assertThat(alter.executeUpdate()).isEqualTo(1);
            assertThat(job.executeUpdate()).isEqualTo(1);
        }
    }

    private static ProcessingJob withTranscodeIdentity(ProcessingJob job, String provider, String fingerprint) {
        return new ProcessingJob(job.jobId(), job.requestId(), job.tenantId(), job.principalId(), job.artifactId(),
                job.jobType(), provider, job.status(), job.createdAt(), job.startedAt(), job.completedAt(), job.result(),
                job.failureCode(), job.version(), job.expectedArtifactVersion(), fingerprint,
                job.canonicalTargetOperationRef(), job.canonicalTargetOperationVersion());
    }

    @Test
    void atomicallyCancelsUnstartedTranscodeWithBothLifecycleRecords() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("atomic-cancel", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String tenant = "tenant-" + suffix, principal = "principal-" + suffix;
            String artifact = "source-" + suffix, sourceSha = sha256("source:" + suffix);
            String version = insertArtifact(tenant, principal, artifact, sourceSha, bucket);
            ProcessingJob proposed = typedTranscodeJob("job-" + suffix, "request-" + suffix,
                    tenant, principal, artifact, sourceSha, Instant.now());
            var snapshot = transcodeSnapshot(proposed, version, "private-destination@v1");
            var reservation = new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                    "sha256:" + FINGERPRINT, 1000, 2000, 1, 0, List.of("approval-observation:test"));
            store.createTranscodeJob(proposed, FINGERPRINT, snapshot, reservation, acceptedEventFor(proposed),
                    workspaceForTenant(tenant));
            ProcessingJob accepted = store.find(tenant, proposed.jobId()).orElseThrow();
            String cancelId = "cancel-" + suffix;
            ProcessingJob requested = cancellationReservation(accepted, cancelId);
            var intent = cancellationIntent(requested, cancelId, cancellationRequestEventId(requested, cancelId));
            ProcessingJob cancelled = terminal(requested, JobStatus.CANCELLED,
                    Map.of("cancellationRequest", confirmedCancellation(requested, "NO_DISPATCH_PROVEN")), "CANCELLED");
            ProcessingJob failed = terminal(requested, JobStatus.FAILED, Map.of("providerOutcome", "NO_EFFECT_PROVEN"),
                    "TRANSCODE_NOT_DISPATCHED");
            assertThatThrownBy(() -> store.cancelReservedTranscode(accepted, requested, failed, intent,
                    terminalEvent(failed, "media.job.failed"))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.cancelReservedTranscode(accepted, requested, cancelled, intent,
                    terminalEvent(cancelled, "media.job.failed"))).isInstanceOf(IllegalArgumentException.class);
            var initialAttempt = store.findProcessingAttempt(tenant, accepted.jobId(), 1).orElseThrow();
            var terminalEvent = terminalEvent(cancelled, "media.job.cancelled");
            var duplicateEvent = new MediaLifecycleEvent(acceptedEventFor(accepted).eventId(),
                    terminalEvent.eventType(), terminalEvent.tenantId(), terminalEvent.principalId(),
                    terminalEvent.correlationId(), terminalEvent.causationId(), terminalEvent.aggregateType(),
                    terminalEvent.aggregateId(), terminalEvent.aggregateVersion(), terminalEvent.classification(),
                    terminalEvent.occurredAt(), terminalEvent.attributes());
            // A terminal outbox conflict occurs after the request and attempt writes.
            assertThatThrownBy(() -> store.cancelReservedTranscode(accepted, requested, cancelled, intent, duplicateEvent))
                    .isInstanceOf(IllegalStateException.class).hasRootCauseInstanceOf(SQLException.class);
            assertThat(store.find(tenant, accepted.jobId())).contains(accepted);
            assertThat(store.findProcessingAttempt(tenant, accepted.jobId(), 1)).contains(initialAttempt);
            assertThat(countNativeTerminalEvents(tenant, accepted.jobId())).isZero();
            assertThat(store.find(tenant, accepted.jobId()).orElseThrow().status()).isEqualTo(JobStatus.ACCEPTED);
            assertThat(store.cancelReservedTranscode(accepted, requested, cancelled, intent,
                    terminalEvent(cancelled, "media.job.cancelled")).status()).isEqualTo(JobStatus.CANCELLED);
            assertThat(store.find(tenant, accepted.jobId()).orElseThrow().version()).isEqualTo(cancelled.version());
            assertThat(store.findProcessingAttempt(tenant, accepted.jobId(), 1)).hasValueSatisfying(attempt -> {
                assertThat(attempt.finality()).isEqualTo(AttemptFinality.NO_EFFECT_PROVEN);
                assertThat(attempt.providerOperationId()).isEmpty();
            });
            assertThat(readEvent(tenant, accepted.jobId(), "media.job.cancel_requested"))
                    .containsEntry("eventId", cancellationRequestEventId(requested, cancelId));
            assertThat(readEvent(tenant, accepted.jobId(), "media.job.cancelled")).isNotEmpty();
            assertThatThrownBy(() -> store.cancelReservedTranscode(accepted, requested, cancelled, intent,
                    terminalEvent(cancelled, "media.job.cancelled"))).isInstanceOf(MediaJobStoreConflictException.class);
        }
    }

    @Test
    void atomicCancellationAndActivationCannotBothWin() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("cancel-activation-race", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore();
             var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            String tenant = "tenant-" + suffix, principal = "principal-" + suffix;
            String artifact = "source-" + suffix, sourceSha = sha256("source:" + suffix);
            String version = insertArtifact(tenant, principal, artifact, sourceSha, bucket);
            for (int index = 0; index < 6; index++) {
                ProcessingJob proposed = typedTranscodeJob("job-" + suffix + "-" + index,
                        "request-" + suffix + "-" + index, tenant, principal, artifact, sourceSha, Instant.now());
                var snapshot = transcodeSnapshot(proposed, version, "private-destination@v1");
                var reservation = new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                        "sha256:" + FINGERPRINT, 1000, 2000, 1, 0, List.of("approval-observation:test"));
                store.createTranscodeJob(proposed, FINGERPRINT, snapshot, reservation, acceptedEventFor(proposed),
                        workspaceForTenant(tenant));
                ProcessingJob accepted = store.find(tenant, proposed.jobId()).orElseThrow();
                String cancelId = "cancel-" + suffix + "-" + index;
                ProcessingJob requested = cancellationReservation(accepted, cancelId);
                var intent = cancellationIntent(requested, cancelId, cancellationRequestEventId(requested, cancelId));
                ProcessingJob cancelled = terminal(requested, JobStatus.CANCELLED,
                        Map.of("cancellationRequest", confirmedCancellation(requested, "NO_DISPATCH_PROVEN")), "CANCELLED");
                var barrier = new CyclicBarrier(2);
                var cancel = workers.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try {
                        store.cancelReservedTranscode(accepted, requested, cancelled, intent,
                                terminalEvent(cancelled, "media.job.cancelled"));
                        return true;
                    } catch (MediaJobStoreConflictException lost) { return false; }
                });
                var activate = workers.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try {
                        store.activateTranscodeReservation(accepted, snapshot, reservation,
                                transcodeDispatchAuthority(accepted, 1, "race"), "worker-" + cancelId,
                                Instant.now().plusSeconds(60));
                        return true;
                    } catch (MediaJobStoreConflictException lost) { return false; }
                });
                boolean cancelledWon = cancel.get(20, TimeUnit.SECONDS);
                boolean activatedWon = activate.get(20, TimeUnit.SECONDS);
                assertThat(cancelledWon ^ activatedWon).isTrue();
                assertThat(store.find(tenant, accepted.jobId()).orElseThrow().status())
                        .isEqualTo(cancelledWon ? JobStatus.CANCELLED : JobStatus.RUNNING);
                assertThat(countNativeTerminalEvents(tenant, accepted.jobId())).isEqualTo(cancelledWon ? 1 : 0);
            }
        }
    }

    private void verifyUnstartedReservedTranscodeCancellation(boolean delegated) throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("reconcile-reserved", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String tenant = "tenant-" + suffix, principal = "principal-" + suffix;
            String sourceSha = sha256("source:" + suffix), artifact = "source-" + suffix;
            String sourceVersion = insertArtifact(tenant, principal, artifact, sourceSha, bucket);
            ProcessingJob accepted = typedTranscodeJob("job-" + suffix, "request-" + suffix,
                    tenant, principal, artifact, sourceSha, Instant.now());
            var snapshot = transcodeSnapshot(accepted, sourceVersion, "private-destination@v1");
            var reservation = new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                    "sha256:" + FINGERPRINT, 1000, 2000, 1, 0, List.of("approval-observation:test"));
            store.createTranscodeJob(accepted, FINGERPRINT, snapshot, reservation, acceptedEventFor(accepted),
                    workspaceForTenant(tenant));
            if (delegated) {
                store.persistWorkloadDelegationReference(tenant, accepted.jobId(), 1, "delegation-" + suffix);
                assertThat(store.workloadDelegationReference(tenant, accepted.jobId(), 1)).isPresent();
            }
            assertThat(store.recoverable(1_000)).noneMatch(job -> job.jobId().equals(accepted.jobId()));
            String cancelId = "cancel-" + suffix;
            ProcessingJob requestedBase = cancellationReservation(accepted, cancelId);
            ProcessingJob requested = new ProcessingJob(requestedBase.jobId(), requestedBase.requestId(), tenant,
                    principal, artifact, JobType.TRANSCODE, requestedBase.providerId(), JobStatus.ACCEPTED,
                    requestedBase.createdAt(), null, null, requestedBase.result(), requestedBase.failureCode(),
                    requestedBase.version(), requestedBase.expectedArtifactVersion(), requestedBase.requestFingerprint(),
                    accepted.canonicalTargetOperationRef(), accepted.canonicalTargetOperationVersion());
            store.updateWithCancellationRequestIntent(accepted, requested, cancellationIntent(
                    requested, cancelId, cancellationRequestEventId(requested, cancelId)));
            ProcessingJob persisted = store.find(tenant, accepted.jobId()).orElseThrow();
            ProcessingJob refused = terminal(persisted, JobStatus.FAILED,
                    Map.of("providerOutcome", "NO_EFFECT_PROVEN", "workloadDecision", "DENIED"),
                    "WORKLOAD_DELEGATION_DENIED");
            assertThatThrownBy(() -> store.failReservedTranscode(
                    persisted, refused, terminalEvent(refused, "media.job.failed")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(store.recoverable(1_000)).anyMatch(job -> job.jobId().equals(accepted.jobId()));
            assertThatThrownBy(() -> store.activateTranscodeReservation(persisted, snapshot, reservation,
                    transcodeDispatchAuthority(persisted, 1, "cancelled"), "late-worker", Instant.now().plusSeconds(60)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("cancellation");
            Map<String, Object> proof = confirmedCancellation(persisted, "NO_DISPATCH_PROVEN");
            ProcessingJob cancelled = new ProcessingJob(persisted.jobId(), persisted.requestId(), tenant, principal,
                    artifact, JobType.TRANSCODE, persisted.providerId(), JobStatus.CANCELLED, persisted.createdAt(),
                    null, Instant.now(), Map.of("cancellationRequest", proof), "CANCELLED", persisted.version() + 1,
                    persisted.expectedArtifactVersion(), persisted.requestFingerprint(),
                    persisted.canonicalTargetOperationRef(), persisted.canonicalTargetOperationVersion());
            Map<String, Object> wrongProof = new HashMap<>(proof);
            wrongProof.put("requestId", "different-cancellation");
            ProcessingJob wrong = new ProcessingJob(cancelled.jobId(), cancelled.requestId(), tenant, principal,
                    artifact, JobType.TRANSCODE, cancelled.providerId(), JobStatus.CANCELLED, cancelled.createdAt(),
                    null, cancelled.completedAt(), Map.of("cancellationRequest", wrongProof), "CANCELLED",
                    cancelled.version(), cancelled.expectedArtifactVersion(), cancelled.requestFingerprint(),
                    cancelled.canonicalTargetOperationRef(), cancelled.canonicalTargetOperationVersion());
            assertThatThrownBy(() -> store.reconcileExpired(persisted, wrong, terminalEvent(wrong, "media.job.cancelled")))
                    .isInstanceOf(IllegalArgumentException.class);
            if (delegated) verifyUnmarkedIdentityAndReservationFences(store, persisted, cancelled);
            assertThat(store.reconcileExpired(persisted, cancelled, terminalEvent(cancelled, "media.job.cancelled"))
                    .status()).isEqualTo(JobStatus.CANCELLED);
            assertThat(store.find(tenant, accepted.jobId()).orElseThrow().status()).isEqualTo(JobStatus.CANCELLED);
            assertThat(store.findProcessingAttempt(tenant, accepted.jobId(), 1)).hasValueSatisfying(attempt -> {
                assertThat(attempt.finality()).isEqualTo(AttemptFinality.NO_EFFECT_PROVEN);
                assertThat(attempt.providerOperationId()).isEmpty();
                assertThat(attempt.providerReceiptId()).isEmpty();
            });
            assertThat(countNativeTerminalEvents(tenant, accepted.jobId())).isEqualTo(1);
        }
    }

    @Test
    void reservesCanonicalTranscodeAttemptWithAcceptanceWithoutMakingItDispatchable() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("reserved-transcode", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String tenant = "tenant-" + suffix;
            String principal = "principal-" + suffix;
            String sourceSha = sha256("source:" + suffix);
            String artifactId = "source-" + suffix;
            String sourceVersion = insertArtifact(tenant, principal, artifactId, sourceSha, bucket);
            Instant at = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            ProcessingJob accepted = typedTranscodeJob("job-" + suffix, "request-" + suffix,
                    tenant, principal, artifactId, sourceSha, at);
            var snapshot = transcodeSnapshot(accepted, sourceVersion, "private-destination@v1");
            var reservation = new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                    "sha256:" + FINGERPRINT, 1000, 2000, 1, 0, List.of("approval-observation:test"));

            String workspaceId = workspaceForTenant(tenant);
            assertThat(store.createTranscodeJob(accepted, FINGERPRINT, snapshot, reservation,
                    acceptedEventFor(accepted), workspaceId))
                    .isEqualTo(accepted);
            assertThat(store.lifecycleWorkspaceId(tenant, accepted.jobId())).contains(workspaceId);
            assertThat(store.findTranscodeSubmissionSnapshot(tenant, accepted.jobId())).contains(snapshot);
            ProcessingJob rejectedFailure = terminal(
                    accepted, JobStatus.FAILED, Map.of(), "ATTEMPT_NOT_ADMITTED");
            assertThatThrownBy(() -> store.failUnclaimedJob(accepted, rejectedFailure))
                    .isInstanceOf(MediaJobStoreConflictException.class);
            assertThat(store.find(tenant, accepted.jobId())).contains(accepted);

            assertThat(store.findProcessingAttempt(tenant, accepted.jobId(), 1)).hasValueSatisfying(attempt -> {
                assertThat(attempt.fencingToken()).isEqualTo(1);
                assertThat(attempt.finality()).isEqualTo(AttemptFinality.UNKNOWN);
                assertThat(attempt.providerOperationId()).isEmpty();
                assertThat(attempt.providerReceiptId()).isEmpty();
            });

            ProcessingJob retry = typedTranscodeJob("retry-" + suffix, accepted.requestId(),
                    tenant, principal, artifactId, sourceSha, at);
            var retrySnapshot = transcodeSnapshot(retry, sourceVersion, "private-destination@v1");
            try (var restarted = new PostgresqlMediaJobStore()) {
                assertThatThrownBy(() -> restarted.createTranscodeJob(retry, FINGERPRINT, retrySnapshot, reservation,
                        acceptedEventFor(retry), workspaceId + "-other"))
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("workspace");
                assertThatThrownBy(() -> restarted.createTranscodeJob(retry, FINGERPRINT, retrySnapshot, reservation,
                        acceptedEventFor(retry), null))
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("workspace");
                assertThat(restarted.createTranscodeJob(retry, FINGERPRINT, retrySnapshot, reservation,
                        acceptedEventFor(retry), workspaceId)).isEqualTo(accepted);
                assertThat(restarted.recoverable(1_000)).noneMatch(job -> job.jobId().equals(accepted.jobId()));
                assertThatThrownBy(() -> restarted.claim(accepted, "generic-worker", at.plusSeconds(30)))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("owner activation");
                var changed = new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                        "sha256:" + FINGERPRINT, 1000, 2001, 1, 0, List.of("approval-observation:test"));
                assertThatThrownBy(() -> restarted.createTranscodeJob(retry, FINGERPRINT, retrySnapshot, changed,
                        acceptedEventFor(retry), workspaceId)).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("different transcode reservation");
            }

            try (Connection connection = DriverManager.getConnection(
                         POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 PreparedStatement query = connection.prepareStatement("""
                        SELECT a.transcode_reservation->>'dispatchIntentId', a.lease_owner, j.lease_owner, j.lease_token,
                               (SELECT count(*) FROM media_processing_lifecycle_outbox e
                                WHERE e.tenant_id=j.tenant_id AND e.aggregate_id=j.job_id)
                        FROM media_processing_attempts a JOIN media_processing_jobs j USING (tenant_id, job_id)
                        WHERE a.tenant_id=? AND a.job_id=?
                        """)) {
                query.setString(1, tenant);
                query.setString(2, accepted.jobId());
                try (ResultSet row = query.executeQuery()) {
                    String attemptId = MediaAttemptId.fromPersistedKey(tenant, accepted.jobId(), 1);
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString(1)).isEqualTo("media-dispatch-intent-v1:"
                            + attemptId.substring("media-attempt-v1:".length()));
                    assertThat(row.getString(2)).isNull();
                    assertThat(row.getString(3)).isNull();
                    assertThat(row.getLong(4)).isEqualTo(1);
                    assertThat(row.getLong(5)).isEqualTo(1);
                    assertThat(row.next()).isFalse();
                }
            }
        }
    }

    @Test
    void unmarkedTranscodeFinalityRequiresTheExactLiveLeaseAndRollsBackWithTheOutbox() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("unmarked-owner", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String tenant = "tenant-" + suffix, principal = "principal-" + suffix;
            String sourceSha = sha256("source:" + suffix), artifact = "source-" + suffix;
            String sourceVersion = insertArtifact(tenant, principal, artifact, sourceSha, bucket);
            var reservation = new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                    "sha256:" + FINGERPRINT, 1000, 2000, 1, 0, List.of("approval-observation:test"));
            for (boolean cancel : List.of(false, true)) {
                String id = suffix + "-" + cancel;
                ProcessingJob accepted = typedTranscodeJob("job-" + id, "request-" + id, tenant, principal,
                        artifact, sourceSha, Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
                var snapshot = transcodeSnapshot(accepted, sourceVersion, "private-destination@v1");
                store.createTranscodeJob(accepted, FINGERPRINT, snapshot, reservation, acceptedEventFor(accepted),
                        workspaceForTenant(tenant));
                var activation = store.activateTranscodeReservationWithReadback(accepted, snapshot, reservation,
                        transcodeDispatchAuthority(accepted, 1, "activation"), "worker", Instant.now().plusSeconds(60));
                var running = activation.running();
                var lease = activation.lease();
                var failed = terminal(running, JobStatus.FAILED, Map.of("providerOutcome", "NO_EFFECT_PROVEN"),
                        "TRANSCODE_NOT_DISPATCHED");
                var failureEvent = terminalEvent(failed, "media.job.failed");
                var wrongOwner = new TranscodeActivation(new JobLease(tenant, running.jobId(), "other-worker",
                        lease.fencingToken(), lease.expiresAt()), running, activation.attempt());
                assertThatThrownBy(() -> store.finalizeUnmarkedTranscode(
                        wrongOwner, snapshot, reservation, running, failed, failureEvent))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("lease changed");
                var wrongFacts = new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                        "sha256:" + PROVENANCE, 1000, 2000, 1, 0, List.of("approval-observation:test"));
                assertThatThrownBy(() -> store.finalizeUnmarkedTranscode(
                        activation, snapshot, wrongFacts, running, failed, failureEvent))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("reservation");
                if (!cancel) {
                    // A leased attempt may legally have no reservation if it belongs to a legacy job.
                    try (var connection = DriverManager.getConnection(
                            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                         var query = connection.prepareStatement(
                                 "SELECT transcode_reservation::text FROM media_processing_attempts "
                                         + "WHERE tenant_id=? AND job_id=? AND attempt_number=1");
                         var update = connection.prepareStatement(
                                 "UPDATE media_processing_attempts SET transcode_reservation=CAST(? AS jsonb) "
                                         + "WHERE tenant_id=? AND job_id=? AND attempt_number=1")) {
                        query.setString(1, tenant);
                        query.setString(2, running.jobId());
                        String original;
                        try (var row = query.executeQuery()) {
                            assertThat(row.next()).isTrue();
                            original = row.getString(1);
                        }
                        update.setString(1, null);
                        update.setString(2, tenant);
                        update.setString(3, running.jobId());
                        assertThat(update.executeUpdate()).isEqualTo(1);
                        assertThatThrownBy(() -> store.finalizeUnmarkedTranscode(
                                activation, snapshot, reservation, running, failed, failureEvent))
                                .isInstanceOf(IllegalStateException.class).hasMessageContaining("reservation is unavailable");
                        update.setString(1, original);
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                }
                var duplicateEvent = new MediaLifecycleEvent(acceptedEventFor(accepted).eventId(),
                        failureEvent.eventType(), tenant, principal, failureEvent.correlationId(), failureEvent.causationId(),
                        "job", running.jobId(), failed.version(), "INTERNAL", failed.completedAt(), Map.of());
                assertThatThrownBy(() -> store.finalizeUnmarkedTranscode(
                        activation, snapshot, reservation, running, failed, duplicateEvent))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(store.leaseValid(lease)).isTrue();
                assertThat(store.find(tenant, running.jobId())).contains(running);
                assertThat(store.findProcessingAttempt(tenant, running.jobId(), 1)).contains(activation.attempt());
                assertThat(countNativeTerminalEvents(tenant, running.jobId())).isZero();
                if (cancel) {
                    String cancelId = "cancel-" + id;
                    var request = cancellationReservation(running, cancelId);
                    store.updateWithCancellationRequestIntent(running, request, cancellationIntent(
                            request, cancelId, cancellationRequestEventId(request, cancelId)));
                    var pending = store.find(tenant, running.jobId()).orElseThrow();
                    assertThatThrownBy(() -> store.finalizeUnmarkedTranscode(
                            activation, snapshot, reservation, running, failed, failureEvent))
                            .isInstanceOf(IllegalStateException.class).hasMessageContaining("job changed");
                    var proof = new HashMap<>(confirmedCancellation(pending, "NO_DISPATCH_PROVEN"));
                    proof.put("finalizedAt", Instant.now().toString());
                    var altered = new HashMap<>(proof);
                    altered.put("reason", "ADMINISTRATIVE_STOP");
                    var wrong = terminal(pending, JobStatus.CANCELLED, Map.of("cancellationRequest", altered), "CANCELLED");
                    assertThatThrownBy(() -> store.finalizeUnmarkedTranscode(activation, snapshot, reservation, pending,
                            wrong, terminalEvent(wrong, "media.job.cancelled"))).isInstanceOf(IllegalArgumentException.class);
                    var cancelled = terminal(pending, JobStatus.CANCELLED, Map.of("cancellationRequest", proof), "CANCELLED");
                    assertThat(store.finalizeUnmarkedTranscode(activation, snapshot, reservation, pending,
                            cancelled, terminalEvent(cancelled, "media.job.cancelled"))).isEqualTo(cancelled);
                } else {
                    assertThat(store.finalizeUnmarkedTranscode(
                            activation, snapshot, reservation, running, failed, failureEvent)).isEqualTo(failed);
                }
                assertThat(store.leaseValid(lease)).isFalse();
                assertThat(store.findProcessingAttempt(tenant, running.jobId(), 1)).hasValueSatisfying(attempt -> {
                    assertThat(attempt.finality()).isEqualTo(AttemptFinality.NO_EFFECT_PROVEN);
                    assertThat(attempt.providerOperationId()).isEmpty();
                    assertThat(attempt.providerReceiptId()).isEmpty();
                });
                assertThat(countNativeTerminalEvents(tenant, running.jobId())).isEqualTo(1);
            }
        }
    }

    @Test
    void transcodeMarkerAndPreparedIdentityCommitTogetherAndSurviveRestart() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("effect-identity", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String tenant = "tenant-" + suffix;
            String principal = "principal-" + suffix;
            String sourceSha = sha256("source:" + suffix);
            String artifactId = "source-" + suffix;
            String sourceVersion = insertArtifact(tenant, principal, artifactId, sourceSha, bucket);
            ProcessingJob accepted = typedTranscodeJob("job-" + suffix, "request-" + suffix,
                    tenant, principal, artifactId, sourceSha, Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
            var snapshot = transcodeSnapshot(accepted, sourceVersion, "private-destination@v1");
            var reservation = new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                    "sha256:" + FINGERPRINT, 1000, 2000, 1, 0, List.of("acceptance-observation:test"));
            store.createTranscodeJob(accepted, FINGERPRINT, snapshot, reservation, acceptedEventFor(accepted),
                    workspaceForTenant(tenant));
            var activation = store.activateTranscodeReservationWithReadback(accepted, snapshot, reservation,
                    transcodeDispatchAuthority(accepted, 1, "activation"), "worker-" + suffix,
                    Instant.now().plusSeconds(60));
            var crossing = transcodeDispatchAuthority(activation.running(), activation.lease().fencingToken(),
                    "before-crossing");
            var identity = new com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptIdentity(
                    "provider-run", "provider-receipt");
            // PostgreSQL text rejects an embedded NUL. A rejected identity must leave no marker.
            var invalid = new com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptIdentity(
                    "provider-run", "bad\0receipt");
            assertThatThrownBy(() -> store.markTranscodeEffectStartedWithReceipt(activation, snapshot,
                    reservation, crossing, invalid)).isInstanceOf(IllegalStateException.class);
            assertThat(store.findProcessingAttempt(tenant, accepted.jobId(), 1)).contains(activation.attempt());
            var recorded = store.markTranscodeEffectStartedWithReceipt(activation, snapshot, reservation, crossing, identity);
            var invalidFailure = terminal(activation.running(), JobStatus.FAILED,
                    Map.of("providerOutcome", "NO_EFFECT_PROVEN"), "TRANSCODE_NOT_DISPATCHED");
            assertThatThrownBy(() -> store.finalizeUnmarkedTranscode(activation, snapshot, reservation,
                    activation.running(), invalidFailure, terminalEvent(invalidFailure, "media.job.failed")))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("unstarted");
            assertThat(countNativeTerminalEvents(tenant, accepted.jobId())).isZero();
            assertThat(recorded.providerOperationId()).isEqualTo(identity.providerOperationId());
            assertThat(recorded.providerReceiptId()).isEqualTo(identity.providerReceiptId());
            try (var restarted = new PostgresqlMediaJobStore()) {
                assertThat(restarted.findProcessingAttempt(tenant, accepted.jobId(), 1)).contains(recorded);
                assertThatThrownBy(() -> restarted.markTranscodeEffectStartedWithReceipt(activation, snapshot,
                        reservation, crossing, identity)).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("unstarted");
                assertThatThrownBy(() -> restarted.recordProviderReceipt(activation.attempt(), activation.lease(),
                        "second-run", "second-receipt")).isInstanceOf(IllegalStateException.class);
                assertThat(restarted.findProcessingAttempt(tenant, accepted.jobId(), 1)).contains(recorded);
            }
        }
    }

    @Test
    void recoversOnlyExpiredOrReleasedUnmarkedTranscodes() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("recover-unmarked", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String tenant = "tenant-" + suffix, principal = "principal-" + suffix;
            String sourceSha = sha256("source:" + suffix), artifact = "source-" + suffix;
            String sourceVersion = insertArtifact(tenant, principal, artifact, sourceSha, bucket);
            var reservation = new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                    "sha256:" + FINGERPRINT, 1000, 2000, 1, 0, List.of("approval-observation:test"));
            for (String mode : List.of("live", "expired", "released", "cancelled", "marked")) {
                String id = suffix + "-" + mode;
                var accepted = typedTranscodeJob("job-" + id, "request-" + id, tenant, principal,
                        artifact, sourceSha, Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
                var snapshot = transcodeSnapshot(accepted, sourceVersion, "private-destination@v1");
                store.createTranscodeJob(accepted, FINGERPRINT, snapshot, reservation, acceptedEventFor(accepted),
                        workspaceForTenant(tenant));
                var activation = store.activateTranscodeReservationWithReadback(accepted, snapshot, reservation,
                        transcodeDispatchAuthority(accepted, 1, "activation"), "worker-" + mode, Instant.now().plusSeconds(60));
                var running = activation.running();
                if (mode.equals("cancelled")) {
                    var request = cancellationReservation(running, "cancel-" + id);
                    store.updateWithCancellationRequestIntent(running, request, cancellationIntent(
                            request, "cancel-" + id, cancellationRequestEventId(request, "cancel-" + id)));
                    running = store.find(tenant, accepted.jobId()).orElseThrow();
                }
                if (mode.equals("marked")) {
                    store.markTranscodeEffectStartedWithReceipt(activation, snapshot, reservation,
                            transcodeDispatchAuthority(activation.running(), activation.lease().fencingToken(), "crossing"),
                            new com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptIdentity("operation", "receipt"));
                }
                if (mode.equals("released")) store.release(activation.lease());
                else if (!mode.equals("live")) expireTranscodeLease(running);
                var attempt = store.findProcessingAttempt(tenant, accepted.jobId(), 1).orElseThrow();
                var terminal = mode.equals("cancelled")
                        ? terminal(running, JobStatus.CANCELLED, Map.of("cancellationRequest",
                                confirmedCancellation(running, "NO_DISPATCH_PROVEN")), "CANCELLED")
                        : terminal(running, JobStatus.FAILED, Map.of("providerOutcome", "NO_EFFECT_PROVEN"),
                                "TRANSCODE_NOT_DISPATCHED");
                var event = terminalEvent(terminal, mode.equals("cancelled") ? "media.job.cancelled" : "media.job.failed");
                var expected = running;
                if (mode.equals("live")) {
                    assertThatThrownBy(() -> store.classifyExpiredUnmarkedTranscodeNoEffect(expected, attempt, terminal, event))
                            .isInstanceOf(IllegalStateException.class).hasMessageContaining("still live");
                } else if (mode.equals("marked")) {
                    assertThat(store.classifyExpiredUnmarkedTranscodeNoEffect(expected, attempt, terminal, event)).isEmpty();
                    // A stale pre-marker observation must not override the locked durable marker.
                    assertThatThrownBy(() -> store.classifyExpiredUnmarkedTranscodeNoEffect(
                            expected, activation.attempt(), terminal, event))
                            .isInstanceOf(IllegalStateException.class).hasMessageContaining("unstarted");
                } else {
                    assertThat(store.recoverable(1_000)).anyMatch(job -> job.jobId().equals(accepted.jobId()));
                    assertThat(store.classifyExpiredUnmarkedTranscodeNoEffect(expected, attempt, terminal, event))
                            .contains(terminal);
                    assertThat(store.findProcessingAttempt(tenant, accepted.jobId(), 1).orElseThrow().finality())
                            .isEqualTo(AttemptFinality.NO_EFFECT_PROVEN);
                    assertThat(countNativeTerminalEvents(tenant, accepted.jobId())).isEqualTo(1);
                }
            }
        }
    }

    @Test
    void activatesAndReclaimsOnlyTheUnmarkedCanonicalTranscodeAttempt() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("activate-transcode", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String tenant = "tenant-" + suffix;
            String principal = "principal-" + suffix;
            String sourceSha = sha256("source:" + suffix);
            String artifactId = "source-" + suffix;
            String sourceVersion = insertArtifact(tenant, principal, artifactId, sourceSha, bucket);
            Instant at = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            ProcessingJob accepted = typedTranscodeJob("job-" + suffix, "request-" + suffix,
                    tenant, principal, artifactId, sourceSha, at);
            var snapshot = transcodeSnapshot(accepted, sourceVersion, "private-destination@v1");
            var reservation = new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                    "sha256:" + FINGERPRINT, 1000, 2000, 1, 0, List.of("acceptance-observation:test"));
        store.createTranscodeJob(accepted, FINGERPRINT, snapshot, reservation, acceptedEventFor(accepted),
                workspaceForTenant(tenant));

            var authority = transcodeDispatchAuthority(accepted, 1, "activation");
            var changedReservation = new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                    "sha256:" + PROVENANCE, 1000, 2000, 1, 0, List.of("acceptance-observation:test"));
            var changedSnapshot = transcodeSnapshot(accepted, sourceVersion, "different-destination@v1");
            assertThatThrownBy(() -> store.activateTranscodeReservation(accepted, changedSnapshot, reservation,
                    authority, "worker-invalid", Instant.now().plusSeconds(60)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("submission snapshot");
            assertThatThrownBy(() -> store.activateTranscodeReservation(accepted, snapshot, changedReservation,
                    authority, "worker-invalid", Instant.now().plusSeconds(60)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("transcode reservation");
            assertThat(store.find(tenant, accepted.jobId())).contains(accepted);
            JobLease acquired;
            CyclicBarrier start = new CyclicBarrier(2);
            try (var workers = Executors.newFixedThreadPool(2)) {
                var first = workers.submit(() -> activateTranscodeRace(store, accepted, snapshot,
                        reservation, authority, "worker-a", start));
                var second = workers.submit(() -> activateTranscodeRace(store, accepted, snapshot,
                        reservation, authority, "worker-b", start));
                List<JobLease> leases = List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS))
                        .stream().flatMap(Optional::stream).toList();
                assertThat(leases).hasSize(1);
                acquired = leases.getFirst();
            }
            assertThat(acquired.fencingToken()).isEqualTo(2);
            ProcessingJob running = store.find(tenant, accepted.jobId()).orElseThrow();
            assertThat(running.status()).isEqualTo(JobStatus.RUNNING);
            assertThat(running.version()).isEqualTo(2);
            var unmarked = store.findProcessingAttempt(tenant, running.jobId(), 1).orElseThrow();
            assertThatThrownBy(() -> store.recordProviderReceipt(unmarked, acquired, "provider-run", "provider-receipt"))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("stale");

            expireTranscodeLease(running);
            var expired = new TranscodeActivation(new JobLease(
                    tenant, running.jobId(), acquired.ownerId(), acquired.fencingToken(), Instant.EPOCH), running, unmarked);
            var failed = terminal(running, JobStatus.FAILED, Map.of("providerOutcome", "NO_EFFECT_PROVEN"),
                    "TRANSCODE_NOT_DISPATCHED");
            assertThatThrownBy(() -> store.finalizeUnmarkedTranscode(expired, snapshot, reservation,
                    running, failed, terminalEvent(failed, "media.job.failed")))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("job fence changed");
            assertThat(store.findProcessingAttempt(tenant, running.jobId(), 1)).contains(unmarked);
            assertThat(countNativeTerminalEvents(tenant, running.jobId())).isZero();
            try (var restarted = new PostgresqlMediaJobStore()) {
                assertThat(restarted.recoverable(1_000)).noneMatch(job -> job.jobId().equals(accepted.jobId()));
                var activation = restarted.activateTranscodeReservationWithReadback(running, snapshot, reservation,
                        transcodeDispatchAuthority(running, acquired.fencingToken(), "reclaim"),
                        "worker-after-restart", Instant.now().plusSeconds(60));
                JobLease reclaimed = activation.lease();
                assertThat(reclaimed.fencingToken()).isEqualTo(3);
                ProcessingJob active = restarted.find(tenant, running.jobId()).orElseThrow();
                assertThat(activation.running()).isEqualTo(active);
                assertThat(activation.attempt()).isEqualTo(
                        restarted.findProcessingAttempt(tenant, running.jobId(), 1).orElseThrow());
                assertThat(active.version()).isEqualTo(3);
                assertThat(restarted.findProcessingAttempt(tenant, running.jobId(), 1)).hasValueSatisfying(attempt ->
                        assertThat(attempt.fencingToken()).isEqualTo(reclaimed.fencingToken()));
                assertThat(restarted.findProcessingAttempt(tenant, running.jobId(), 2)).isEmpty();
                var crossing = transcodeDispatchAuthority(active, reclaimed.fencingToken(), "before-crossing");
                assertThatThrownBy(() -> restarted.markTranscodeEffectStarted(active, snapshot, changedReservation,
                        crossing, reclaimed)).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("transcode reservation");
                assertThatThrownBy(() -> restarted.markTranscodeEffectStarted(active, snapshot, reservation,
                        crossing, acquired)).isInstanceOf(IllegalStateException.class).hasMessageContaining("stale");
                restarted.markTranscodeEffectStarted(active, snapshot, reservation, crossing, reclaimed);
                assertThatThrownBy(() -> restarted.markTranscodeEffectStarted(active, snapshot, reservation,
                        crossing, reclaimed)).isInstanceOf(IllegalStateException.class).hasMessageContaining("unstarted");
                expireTranscodeLease(active);
                try (var afterMarkerRestart = new PostgresqlMediaJobStore()) {
                    assertThatThrownBy(() -> afterMarkerRestart.activateTranscodeReservation(active, snapshot, reservation,
                            transcodeDispatchAuthority(active, reclaimed.fencingToken(), "marked-reclaim"),
                            "worker-after-marker", Instant.now().plusSeconds(60)))
                            .isInstanceOf(IllegalStateException.class).hasMessageContaining("unstarted");
                    assertThat(afterMarkerRestart.recoverable(1_000)).anyMatch(job -> job.jobId().equals(active.jobId()));
                }
                assertTranscodeEffectMarker(active, reclaimed);
            }
        }
    }

    private static Optional<JobLease> activateTranscodeRace(PostgresqlMediaJobStore store, ProcessingJob accepted,
            MediaTranscodeSubmissionSnapshot snapshot, MediaTranscodeSubmissionSnapshot.ReservationFacts reservation,
            MediaTranscodeSubmissionSnapshot.DispatchAuthority authority, String worker, CyclicBarrier start) throws Exception {
        start.await(10, TimeUnit.SECONDS);
        try {
            return Optional.of(store.activateTranscodeReservation(accepted, snapshot, reservation, authority,
                    worker, Instant.now().plusSeconds(60)));
        } catch (IllegalStateException conflict) {
            assertThat(conflict).hasMessageContaining("reservation job changed");
            return Optional.empty();
        }
    }

    private static MediaTranscodeSubmissionSnapshot.DispatchAuthority transcodeDispatchAuthority(
            ProcessingJob job, long fence, String observation) {
        String attemptId = MediaAttemptId.fromPersistedKey(job.tenantId(), job.jobId(), 1);
        return new MediaTranscodeSubmissionSnapshot.DispatchAuthority(job.tenantId(), job.principalId(), job.jobId(),
                job.requestFingerprint(), "media-dispatch-intent-v1:" + attemptId.substring("media-attempt-v1:".length()),
                job.version(), fence, Instant.now().minusSeconds(1), Instant.now().plusSeconds(60),
                List.of("current-observation:" + observation));
    }

    private static void expireTranscodeLease(ProcessingJob job) throws SQLException {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var update = connection.prepareStatement(
                     "UPDATE media_processing_jobs SET lease_expires_at=0 WHERE tenant_id=? AND job_id=?")) {
            update.setString(1, job.tenantId());
            update.setString(2, job.jobId());
            assertThat(update.executeUpdate()).isEqualTo(1);
        }
    }

    private static void assertTranscodeEffectMarker(ProcessingJob job, JobLease lease) throws SQLException {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = connection.prepareStatement("""
                     SELECT state, transcode_effect_started->>'fencingToken',
                            transcode_effect_started->'authorityDecisionRefs'->>0,
                            provider_operation_id, provider_receipt_id
                     FROM media_processing_attempts WHERE tenant_id=? AND job_id=?
                     """)) {
            query.setString(1, job.tenantId());
            query.setString(2, job.jobId());
            try (var result = query.executeQuery()) {
                assertThat(result.next()).isTrue();
                assertThat(result.getString(1)).isEqualTo("DISPATCHED");
                assertThat(result.getLong(2)).isEqualTo(lease.fencingToken());
                assertThat(result.getString(3)).isEqualTo("current-observation:before-crossing");
                assertThat(result.getString(4)).isNull();
                assertThat(result.getString(5)).isNull();
                assertThat(result.next()).isFalse();
            }
        }
    }

    private static ProcessingJob typedTranscodeJob(String jobId, String requestId, String tenant, String principal,
            String artifactId, String sourceSha, Instant at) {
        return new ProcessingJob(jobId, requestId, tenant, principal, artifactId, JobType.TRANSCODE, "provider-local",
                JobStatus.ACCEPTED, at, null, null, Map.of(), "", 1, "sha256:" + sourceSha, "sha256:" + FINGERPRINT,
                MediaTranscodeSubmissionSnapshot.OPERATION_REF, MediaTranscodeSubmissionSnapshot.OPERATION_VERSION);
    }

    private static MediaTranscodeSubmissionSnapshot transcodeSnapshot(ProcessingJob job, String sourceVersion, String destination) {
        var source = new MediaArtifactVersionReference(job.artifactId(), sourceVersion);
        return new MediaTranscodeSubmissionSnapshot(MediaTranscodeSubmissionSnapshot.SCHEMA_VERSION,
                job.tenantId(), job.principalId(), job.jobId(), job.requestId(),
                MediaTranscodeSubmissionSnapshot.OPERATION_REF, MediaTranscodeSubmissionSnapshot.OPERATION_VERSION,
                "sha256:" + PROVENANCE, MediaTranscodeSubmissionSnapshot.CAPABILITY_REF, "profile", "v1", "profile@v1",
                "delivery", "purpose@v1", job.requestFingerprint(),
                new MediaTranscodeSubmissionSnapshot.Inputs("accepted-media-artifact", source, source.canonicalRef(),
                        "delivery-profile", "v1", destination, "delivery-profile@v1", List.of(source.canonicalRef())));
    }

    private static MediaLifecycleEvent acceptedEventFor(ProcessingJob job) {
        return new MediaLifecycleEvent("media:media.job.accepted:" + job.jobId() + ":" + job.version(),
                "media.job.accepted", job.tenantId(), job.principalId(), "correlation-" + job.jobId(),
                job.requestId(), "processing-job", job.jobId(), job.version(), "INTERNAL", job.createdAt(),
                Map.of("jobId", job.jobId(), "operationRef", "media.operation-slice.submit-job",
                        "admissionState", "ACCEPTED"));
    }

    private static String workspaceForTenant(String tenantId) {
        return "workspace-" + tenantId;
    }

    private static MediaNativeLifecycleFeedContracts.Scope testLifecycleScope(
            String tenant, String principal, String workspace,
            MediaNativeLifecycleFeedContracts.Operation operation) {
        Instant now = Instant.now();
        return new MediaNativeLifecycleFeedContracts.Scope(
                new AuthenticatedPrincipal(tenant, principal, now, AssuranceSource.OIDC_VERIFIED),
                3L, workspace, operation.membershipScope(), "membership-revision-1", now, now.plusSeconds(3600));
    }

    @Test
    void missingManifestForMappedTranscodeFailsBeforePersistingTerminalFinality() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-missing-transcode", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            for (JobType jobType : List.of(JobType.TRANSCODE, JobType.TEXT_TO_SPEECH, JobType.SPEECH_TO_TEXT)) {
                Fixture fixture = started(store, suffix + "-missing-" + jobType, true, jobType);
                ProcessingJob completed = terminal(fixture.running(), JobStatus.COMPLETED,
                        Map.of("providerResult", "provider-succeeded-without-output-manifest"), "");

                assertThatThrownBy(() -> store.commitFinalOutcome(fixture.running(), fixture.attempt(), completed,
                        observation(fixture), terminalEvent(completed, "media.job.completed")))
                        .as("missing output manifest for %s", jobType)
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("explicit outputVersionRefs manifest");

                assertThat(store.find(fixture.tenantId(), fixture.jobId()).orElseThrow().status())
                        .isEqualTo(JobStatus.RUNNING);
                assertThat(readOutputsRecorded(fixture.tenantId(), fixture.jobId())).isFalse();
                assertThat(readOutputRows(fixture.tenantId(), fixture.jobId())).isEmpty();
                assertThat(countNativeTerminalEvents(fixture.tenantId(), fixture.jobId())).isZero();
            }
        }
    }

    @Test
    void providerSuccessWithDeliveryRegistrationFailureCommitsTruthfulFailedJobAndNativeFailure() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-registration-failed", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            Fixture fixture = started(store, suffix + "-registration-failed", true);
            ProcessingJob failed = terminal(fixture.running(), JobStatus.FAILED,
                    Map.of("providerOutcome", "SUCCEEDED"), "DELIVERY_PACKAGE_REGISTRATION_FAILED");

            ProcessingJob persisted = store.commitFinalOutcome(fixture.running(), fixture.attempt(), failed,
                    observation(fixture), terminalEvent(failed, "media.job.failed"));

            assertThat(persisted.status()).isEqualTo(JobStatus.FAILED);
            assertThat(store.findProcessingAttempt(fixture.tenantId(), fixture.jobId(), 1).orElseThrow().finality())
                    .isEqualTo(AttemptFinality.SUCCEEDED);
            assertThat(readOutputsRecorded(fixture.tenantId(), fixture.jobId())).isFalse();
            @SuppressWarnings("unchecked") Map<String, Object> attributes =
                    (Map<String, Object>) readEvent(fixture.tenantId(), fixture.jobId(), "media.job.failed")
                            .get("attributes");
            assertThat(attributes).containsEntry("failureCode", "DELIVERY_PACKAGE_REGISTRATION_FAILED")
                    .containsEntry("attemptId", MediaAttemptId.fromPersistedKey(
                            fixture.tenantId(), fixture.jobId(), fixture.attempt().attemptNumber()));
        }
    }

    @Test
    void rejectsWrongTenantPrincipalVersionDuplicateAndInvalidManifestsAtomically() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-reject", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String sha = sha256("committed-output:" + suffix);

            Fixture wrongTenant = started(store, suffix + "-wrong-tenant", true);
            String wrongTenantId = "foreign-output-" + suffix;
            String foreignTenantVersion = insertArtifact(
                    "foreign-tenant-" + suffix, wrongTenant.principalId(), wrongTenantId, sha, bucket);
            assertRejected(store, wrongTenant, List.of(reference(wrongTenantId, foreignTenantVersion)));

            Fixture wrongPrincipal = started(store, suffix + "-wrong-principal", true);
            String wrongPrincipalId = "wrong-principal-output-" + suffix;
            String foreignPrincipalVersion = insertArtifact(wrongPrincipal.tenantId(), "foreign-principal-" + suffix,
                    wrongPrincipalId, sha, bucket);
            assertRejected(store, wrongPrincipal, List.of(reference(wrongPrincipalId, foreignPrincipalVersion)));

            Fixture wrongVersion = started(store, suffix + "-wrong-version", true);
            String wrongVersionId = "wrong-version-output-" + suffix;
            insertArtifact(wrongVersion.tenantId(), wrongVersion.principalId(), wrongVersionId, sha, bucket);
            assertRejected(store, wrongVersion,
                    List.of(reference(wrongVersionId, "av1_" + UUID.randomUUID().toString().replace("-", ""))));

            Fixture digestOnly = started(store, suffix + "-digest-only", true);
            String digestOnlyId = "digest-only-output-" + suffix;
            insertArtifact(digestOnly.tenantId(), digestOnly.principalId(), digestOnlyId, sha, bucket);
            assertRejected(store, digestOnly, List.of(rawReference(digestOnlyId, "sha256:" + sha)));

            Fixture duplicate = started(store, suffix + "-duplicate", true);
            String duplicateId = "duplicate-output-" + suffix;
            String duplicateVersionId = insertArtifact(duplicate.tenantId(), duplicate.principalId(), duplicateId, sha, bucket);
            String duplicateRef = reference(duplicateId, duplicateVersionId);
            assertRejected(store, duplicate, List.of(duplicateRef, duplicateRef));

            Fixture malformed = started(store, suffix + "-malformed", true);
            assertRejected(store, malformed, List.of("media-artifact-version:v2:bad"));

            Fixture missingOrigin = started(store, suffix + "-missing-origin", false);
            assertRejected(store, missingOrigin, List.of());
        }
    }

    @Test
    void omitsAttemptIdForFailedJobOnlyAfterPersistedNoAttemptQuery() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-no-attempt", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            Fixture accepted = accepted(store, suffix + "-failed-no-attempt", true);
            ProcessingJob failed = terminal(accepted.accepted(), JobStatus.FAILED, Map.of(), "EXPIRED_BEFORE_DISPATCH");
            store.reconcileExpired(accepted.accepted(), failed, terminalEvent(failed, "media.job.failed"));
            @SuppressWarnings("unchecked") Map<String, Object> attributes =
                    (Map<String, Object>) readEvent(accepted.tenantId(), failed.jobId(), "media.job.failed")
                            .get("attributes");
            assertThat(attributes).isEqualTo(Map.of(
                    "jobId", failed.jobId(), "jobState", "FAILED", "failureCode", "EXPIRED_BEFORE_DISPATCH"));
        }
    }

    @Test
    void persistsNativeFailureForPreDispatchUpdateOnlyWhenAcceptedOriginExists() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-pre-dispatch-failure", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            Fixture nativeAccepted = accepted(store, suffix + "-native", true);
            ProcessingJob nativeFailure = terminal(
                    nativeAccepted.accepted(), JobStatus.FAILED, Map.of(), "ATTEMPT_NOT_ADMITTED");

            ProcessingJob persistedNativeFailure = store.failUnclaimedJob(nativeAccepted.accepted(), nativeFailure);

            assertThat(persistedNativeFailure.status()).isEqualTo(JobStatus.FAILED);
            assertThat(store.find(nativeAccepted.tenantId(), nativeFailure.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.FAILED);
            assertThat(countNativeTerminalEvents(nativeAccepted.tenantId(), nativeFailure.jobId())).isEqualTo(1);
            Map<String, Object> nativeEvent = readEvent(
                    nativeAccepted.tenantId(), nativeFailure.jobId(), "media.job.failed");
            assertThat(nativeEvent).containsEntry("eventId",
                    "media:media.job.failed:" + nativeFailure.jobId() + ":" + nativeFailure.version());
            assertThat(nativeEvent.get("attributes")).isEqualTo(Map.of(
                    "jobId", nativeFailure.jobId(), "jobState", "FAILED", "failureCode", "ATTEMPT_NOT_ADMITTED"));

            Fixture possiblyClaimed = accepted(store, suffix + "-claimed", true);
            var lease = store.claim(possiblyClaimed.accepted(), "worker-" + suffix, Instant.now().plusSeconds(60));
            ProcessingJob unprovenFailure = terminal(
                    possiblyClaimed.accepted(), JobStatus.FAILED, Map.of(), "ATTEMPT_NOT_ADMITTED");
            assertThatThrownBy(() -> store.failUnclaimedJob(possiblyClaimed.accepted(), unprovenFailure))
                    .isInstanceOf(MediaJobStoreConflictException.class);
            assertThat(store.leaseValid(lease)).isTrue();
            assertThat(store.find(possiblyClaimed.tenantId(), possiblyClaimed.jobId()))
                    .contains(possiblyClaimed.accepted());
            assertThat(countNativeTerminalEvents(possiblyClaimed.tenantId(), possiblyClaimed.jobId())).isZero();

            Fixture legacyAccepted = accepted(store, suffix + "-legacy", false);
            ProcessingJob legacyFailure = terminal(
                    legacyAccepted.accepted(), JobStatus.FAILED, Map.of(), "ATTEMPT_NOT_ADMITTED");
            store.update(legacyAccepted.accepted(), legacyFailure);

            assertThat(store.find(legacyAccepted.tenantId(), legacyFailure.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.FAILED);
            assertThat(countNativeTerminalEvents(legacyAccepted.tenantId(), legacyFailure.jobId())).isZero();
        }
    }

    @Test
    void refusesNoAttemptIdentityWhenLegacyV011AttemptHistoryExists() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-legacy-attempt", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            Fixture accepted = accepted(store, suffix + "-legacy-attempt", true);
            try (Connection connection = DriverManager.getConnection(
                         POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 PreparedStatement insert = connection.prepareStatement(
                         "INSERT INTO media_processing_job_attempts "
                                 + "(tenant_id,job_id,attempt_number,provider_id,request_id,fencing_token,status,"
                                 + "created_at,outcome_code) VALUES (?,?,1,'provider-legacy',?,1,'DISPATCH_INTENT',?,"
                                 + "'LEGACY_UNMAPPED')")) {
                insert.setString(1, accepted.tenantId());
                insert.setString(2, accepted.jobId());
                insert.setString(3, accepted.requestId());
                insert.setLong(4, System.currentTimeMillis());
                insert.executeUpdate();
            }

            ProcessingJob failed = terminal(
                    accepted.accepted(), JobStatus.FAILED, Map.of(), "EXPIRED_BEFORE_DISPATCH");
            assertThatThrownBy(() -> store.reconcileExpired(
                    accepted.accepted(), failed, terminalEvent(failed, "media.job.failed")))
                    .isInstanceOf(RuntimeException.class);

            assertThat(store.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.ACCEPTED);
            assertThat(countAttempts(accepted.tenantId(), accepted.jobId())).isZero();
            assertThat(countNativeTerminalEvents(accepted.tenantId(), accepted.jobId())).isZero();
        }
    }

    @Test
    void reconcilesConfirmedNoDispatchCancellationFromPersistedIntentWithoutAttempt() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-cancel-no-attempt", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            Fixture accepted = accepted(store, suffix + "-cancel-no-attempt", true);
            String cancellationRequestId = "cancel-request-" + suffix;
            ProcessingJob requested = cancellationReservation(accepted.accepted(), cancellationRequestId);
            String cancellationEventId = cancellationRequestEventId(requested, cancellationRequestId);
            assertThat(((Map<?, ?>) requested.result().get("cancellationRequest")).get("providerOutcome"))
                    .isEqualTo("NO_DISPATCH");
            MediaLifecycleEventIntent cancellationIntent = cancellationIntent(
                    requested, cancellationRequestId, cancellationEventId);

            ProcessingJob persistedRequest = store.updateWithCancellationRequestIntent(
                    accepted.accepted(), requested, cancellationIntent);
            assertThat(countAttempts(accepted.tenantId(), accepted.jobId())).isZero();
            Map<String, Object> persistedOrigin = readEvent(
                    accepted.tenantId(), accepted.jobId(), "media.job.cancel_requested");
            assertThat(persistedOrigin).containsEntry("eventId", cancellationEventId)
                    .containsEntry("correlationId", "origin-correlation-" + cancellationRequestId);
            assertThat(persistedOrigin).doesNotContainKey("causationId");

            ProcessingJob cancelled = terminal(persistedRequest, JobStatus.CANCELLED,
                    Map.of("cancellationRequest", confirmedCancellation(persistedRequest, null)), "CANCELLED");
            store.reconcileExpired(persistedRequest, cancelled, terminalEvent(cancelled, "media.job.cancelled"));

            assertThat(store.find(accepted.tenantId(), accepted.jobId())).hasValueSatisfying(readback -> {
                assertThat(readback.status()).isEqualTo(JobStatus.CANCELLED);
                assertThat(readback.version()).isEqualTo(cancelled.version());
                assertThat(readback.failureCode()).isEqualTo("CANCELLED");
                Map<?, ?> cancellation = (Map<?, ?>) readback.result().get("cancellationRequest");
                assertThat(cancellation.get("state")).isEqualTo("CANCELLED");
                assertThat(cancellation.get("providerOutcome")).isEqualTo("NO_DISPATCH");
            });
            assertThat(countAttempts(accepted.tenantId(), accepted.jobId())).isZero();
            assertThat(countNativeTerminalEvents(accepted.tenantId(), accepted.jobId())).isEqualTo(1);

            Map<String, Object> event = readEvent(accepted.tenantId(), accepted.jobId(), "media.job.cancelled");
            assertThat(event).containsEntry("eventType", "media.job.cancelled")
                    .containsEntry("correlationId", "origin-correlation-" + cancellationRequestId)
                    .containsEntry("causationId", cancellationEventId)
                    .containsEntry("aggregateType", "processing-job")
                    .doesNotContainEntry("correlationId", accepted.requestId());
            assertThat(((Number) event.get("aggregateVersion")).longValue()).isEqualTo(cancelled.version());
            @SuppressWarnings("unchecked") Map<String, Object> attributes =
                    (Map<String, Object>) event.get("attributes");
            assertThat(attributes).isEqualTo(Map.of(
                    "jobId", accepted.jobId(), "cancellationDisposition", "CONFIRMED_CANCELLED"));
            assertThat(attributes).doesNotContainKey("attemptId");
        }
    }

    @Test
    void commitsConfirmedCancellationWithPersistedAttemptAndOriginIdentity() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String bucket = bucket("manifest-cancel-attempt", suffix);
        createBucket(bucket);
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            Fixture running = started(store, suffix + "-cancel-attempt", true);
            String cancellationRequestId = "cancel-request-" + suffix;
            ProcessingJob requested = cancellationReservation(running.running(), cancellationRequestId);
            assertThat(((Map<?, ?>) requested.result().get("cancellationRequest")).get("providerOutcome"))
                    .isEqualTo("DISPATCH_STARTED");
            String cancellationEventId = cancellationRequestEventId(requested, cancellationRequestId);
            MediaLifecycleEventIntent cancellationIntent = cancellationIntent(
                    requested, cancellationRequestId, cancellationEventId);

            ProcessingJob persistedRequest = store.updateWithCancellationRequestIntent(
                    running.running(), requested, cancellationIntent);
            Map<String, Object> persistedOrigin = readEvent(
                    running.tenantId(), running.jobId(), "media.job.cancel_requested");
            assertThat(persistedOrigin).containsEntry("eventId", cancellationEventId)
                    .containsEntry("correlationId", "origin-correlation-" + cancellationRequestId);
            ProcessingJob cancelled = terminal(persistedRequest, JobStatus.CANCELLED,
                    Map.of("cancellationRequest", confirmedCancellation(persistedRequest, "NO_EFFECT_PROVEN")),
                    "CANCELLED");
            Instant observedAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            ProviderAttemptObservation noEffect = new ProviderAttemptObservation(
                    running.attempt().query(), AttemptFinality.NO_EFFECT_PROVEN,
                    running.attempt().providerReceiptId(), Map.of(), PROVENANCE, observedAt);

            store.commitFinalOutcome(persistedRequest, running.attempt(), cancelled,
                    noEffect, terminalEvent(cancelled, "media.job.cancelled"));

            assertThat(store.find(running.tenantId(), running.jobId())).hasValueSatisfying(readback -> {
                assertThat(readback.status()).isEqualTo(JobStatus.CANCELLED);
                assertThat(readback.version()).isEqualTo(cancelled.version());
                assertThat(readback.failureCode()).isEqualTo("CANCELLED");
                Map<?, ?> cancellation = (Map<?, ?>) readback.result().get("cancellationRequest");
                assertThat(cancellation.get("state")).isEqualTo("CANCELLED");
                assertThat(cancellation.get("providerOutcome")).isEqualTo("NO_EFFECT_PROVEN");
            });
            assertThat(store.findProcessingAttempt(
                    running.tenantId(), running.jobId(), running.attempt().attemptNumber()))
                    .hasValueSatisfying(readback -> assertThat(readback.finality())
                            .isEqualTo(AttemptFinality.NO_EFFECT_PROVEN));
            assertThat(countNativeTerminalEvents(running.tenantId(), running.jobId())).isEqualTo(1);

            Map<String, Object> event = readEvent(running.tenantId(), running.jobId(), "media.job.cancelled");
            assertThat(event).containsEntry("eventType", "media.job.cancelled")
                    .containsEntry("correlationId", persistedOrigin.get("correlationId"))
                    .containsEntry("causationId", persistedOrigin.get("eventId"))
                    .containsEntry("aggregateType", "processing-job")
                    .doesNotContainEntry("correlationId", running.requestId());
            assertThat(((Number) event.get("aggregateVersion")).longValue()).isEqualTo(cancelled.version());
            @SuppressWarnings("unchecked") Map<String, Object> attributes =
                    (Map<String, Object>) event.get("attributes");
            assertThat(attributes).isEqualTo(Map.of(
                    "jobId", running.jobId(),
                    "attemptId", MediaAttemptId.fromPersistedKey(
                            running.tenantId(), running.jobId(), running.attempt().attemptNumber()),
                    "cancellationDisposition", "CONFIRMED_CANCELLED"));
        }
    }

    private static void assertRejected(
            PostgresqlMediaJobStore store, Fixture fixture, List<String> outputs) throws Exception {
        Map<String, Object> result = new HashMap<>();
        result.put("providerResult", "opaque");
        if (outputs != null) {
            result.put("outputVersionRefs", outputs);
            if (outputs.size() == 1) result.put("transcodeResult", transcodePackageResult(outputs.getFirst()));
            else if (outputs.isEmpty()) {
                result.put("transcodeResult", transcodePackageResult(
                        new MediaArtifactVersionReference("not-output", "opaque-not-output").canonicalRef()));
            }
        }
        ProcessingJob completed = terminal(fixture.running(), JobStatus.COMPLETED, result, "");
        MediaLifecycleEvent event = terminalEvent(completed, "media.job.completed");
        assertThatThrownBy(() -> store.commitFinalOutcome(fixture.running(), fixture.attempt(), completed,
                observation(fixture), event))
                .isInstanceOf(RuntimeException.class);

        assertThat(store.find(fixture.tenantId(), fixture.jobId()).orElseThrow().status()).isEqualTo(JobStatus.RUNNING);
        assertThat(store.findProcessingAttempt(fixture.tenantId(), fixture.jobId(), 1).orElseThrow().finality())
                .isEqualTo(AttemptFinality.UNKNOWN);
        assertThat(readOutputsRecorded(fixture.tenantId(), fixture.jobId())).isFalse();
        assertThat(readOutputRows(fixture.tenantId(), fixture.jobId())).isEmpty();
        assertThat(countNativeTerminalEvents(fixture.tenantId(), fixture.jobId())).isZero();
    }

    private static void assertFinalizationWasRejectedWithoutWrites(
            PostgresqlMediaJobStore store, Fixture fixture) throws Exception {
        assertThat(store.find(fixture.tenantId(), fixture.jobId()).orElseThrow().status())
                .isEqualTo(JobStatus.RUNNING);
        assertThat(store.findProcessingAttempt(fixture.tenantId(), fixture.jobId(), 1).orElseThrow().finality())
                .isEqualTo(AttemptFinality.UNKNOWN);
        assertThat(readOutputsRecorded(fixture.tenantId(), fixture.jobId())).isFalse();
        assertThat(readOutputRows(fixture.tenantId(), fixture.jobId())).isEmpty();
        assertThat(countNativeTerminalEvents(fixture.tenantId(), fixture.jobId())).isZero();
    }

    private static void assertMultimodalRejected(
            PostgresqlMediaJobStore store, Fixture fixture, List<String> outputRefs) throws Exception {
        Map<String, Object> result = new HashMap<>();
        result.put("outputVersionRefs", outputRefs);
        if (outputRefs.size() == 1) {
            MediaArtifactVersionReference output = MediaArtifactVersionReference.parse(outputRefs.getFirst());
            result.put("outputs", multimodalResult(outputRefs.getFirst(), output.artifactId(),
                    output.versionId(), 2, MULTIMODAL_RESULT_CONTENT_SCHEMA_REF).get("outputs"));
        }
        ProcessingJob completed = terminal(fixture.running(), JobStatus.COMPLETED, result, "");
        assertMultimodalTerminalRejected(store, fixture, completed);
    }

    private static void assertMultimodalTerminalRejected(
            PostgresqlMediaJobStore store, Fixture fixture, ProcessingJob completed) throws Exception {
        assertThatThrownBy(() -> store.commitFinalOutcome(fixture.running(), fixture.attempt(), completed,
                observation(fixture), terminalEvent(completed, "media.job.completed")))
                .as("reject invalid multimodal manifest for %s v%s",
                        fixture.running().canonicalTargetOperationRef(),
                        fixture.running().canonicalTargetOperationVersion())
                .isInstanceOf(RuntimeException.class);
        assertFinalizationWasRejectedWithoutWrites(store, fixture);
    }

    private static Map<String, Object> multimodalResult(
            String outputRef, String artifactId, String versionId, Number byteLength, String contentSchemaRef) {
        Map<String, Object> payload = Map.of(
                "artifactId", artifactId,
                "versionId", versionId,
                "contentSchemaRef", contentSchemaRef,
                "sourceRef", "media-source-version:v1:test",
                "declaredMediaType", MULTIMODAL_RESULT_MEDIA_TYPE,
                "declaredByteLength", byteLength);
        return Map.of(
                "outputVersionRefs", List.of(outputRef),
                "outputs", List.of(Map.of("artifactType", MULTIMODAL_RESULT_ARTIFACT_TYPE, "payload", payload)));
    }

    private static Map<String, Object> transcodePackageResult(String artifactVersionRef) {
        return Map.of("operationRef", "media.deliver.transcode", "artifactType", "DELIVERY_PACKAGE",
                "result", Map.of("kind", "DELIVERY_PACKAGE", "artifactVersionRef", artifactVersionRef));
    }

    private static Set<String> operationRefs(String yamlSection) {
        Matcher matcher = Pattern.compile(
                "media\\.operation\\.capability\\.media-(?:vision|multimodal)-[a-z0-9-]+")
                .matcher(yamlSection);
        Set<String> references = new HashSet<>();
        while (matcher.find()) references.add(matcher.group());
        return Set.copyOf(references);
    }

    private static Path mediaRepositoryRoot() throws Exception {
        Path candidate = Path.of("").toAbsolutePath();
        while (candidate != null) {
            if (Files.isRegularFile(candidate.resolve(".product-experience/pdp-1-domain-data/events.yaml"))) {
                return candidate;
            }
            candidate = candidate.getParent();
        }
        throw new IllegalStateException("Could not locate Media P1 events.yaml from the test working directory");
    }

    private static Fixture started(PostgresqlMediaJobStore store, String suffix, boolean includeAcceptedOrigin)
            throws Exception {
        return started(store, suffix, includeAcceptedOrigin, JobType.TRANSCODE);
    }

    private static Fixture started(
            PostgresqlMediaJobStore store, String suffix, boolean includeAcceptedOrigin, JobType jobType)
            throws Exception {
        return started(store, suffix, includeAcceptedOrigin, jobType, null, null);
    }

    private static Fixture started(
            PostgresqlMediaJobStore store, String suffix, boolean includeAcceptedOrigin,
            JobType jobType, String operationRef, Long operationVersion) throws Exception {
        Fixture accepted = accepted(store, suffix, includeAcceptedOrigin, jobType, operationRef, operationVersion);
        var lease = store.claim(accepted.accepted(), "worker-" + suffix, Instant.now().plusSeconds(60));
        ProcessingJob running = new ProcessingJob(accepted.jobId(), accepted.requestId(), accepted.tenantId(),
                accepted.principalId(), accepted.sourceArtifactId(), jobType, "provider-local",
                JobStatus.RUNNING, accepted.accepted().createdAt(), Instant.now(), null, Map.of(), "",
                accepted.accepted().version() + 1, accepted.accepted().expectedArtifactVersion(), FINGERPRINT,
                accepted.accepted().canonicalTargetOperationRef(),
                accepted.accepted().canonicalTargetOperationVersion());
        var start = store.startAttempt(accepted.accepted(), running, lease, 1, FINGERPRINT);
        var withReceipt = store.recordProviderReceipt(start.attempt(), lease,
                "operation-" + suffix, "receipt-" + suffix);
        return new Fixture(accepted.tenantId(), accepted.principalId(), accepted.jobId(), accepted.requestId(),
                accepted.sourceArtifactId(), accepted.accepted(), start.running(), withReceipt, lease,
                accepted.sourceSha256());
    }

    private static Fixture accepted(PostgresqlMediaJobStore store, String suffix, boolean includeAcceptedOrigin)
            throws Exception {
        return accepted(store, suffix, includeAcceptedOrigin, JobType.TRANSCODE);
    }

    private static Fixture accepted(
            PostgresqlMediaJobStore store, String suffix, boolean includeAcceptedOrigin, JobType jobType)
            throws Exception {
        return accepted(store, suffix, includeAcceptedOrigin, jobType, null, null);
    }

    private static Fixture accepted(
            PostgresqlMediaJobStore store, String suffix, boolean includeAcceptedOrigin,
            JobType jobType, String operationRef, Long operationVersion) throws Exception {
        String tenant = "tenant-" + suffix;
        String principal = "principal-" + suffix;
        String jobId = "job-" + suffix;
        String requestId = "request-" + suffix;
        String sourceArtifactId = "source-" + suffix;
        String sourceSha = sha256("source:" + suffix);
        insertArtifact(tenant, principal, sourceArtifactId, sourceSha, "media-output-bucket");
        Instant createdAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        ProcessingJob job = new ProcessingJob(jobId, requestId, tenant, principal, sourceArtifactId,
                jobType, "provider-local", JobStatus.ACCEPTED, createdAt, null, null,
                Map.of(), "", 1, "sha256:" + sourceSha, FINGERPRINT, operationRef, operationVersion);
        MediaLifecycleEvent acceptedEvent = new MediaLifecycleEvent(
                "media:media.job.accepted:" + jobId + ":1", "media.job.accepted", tenant, principal,
                "correlation-" + suffix, requestId, "processing-job", jobId, 1, "INTERNAL", createdAt,
                Map.of("jobId", jobId, "operationRef", "media.operation-slice.submit-job", "admissionState", "ACCEPTED"));
        SttSubmissionSnapshot sttSnapshot = jobType == JobType.SPEECH_TO_TEXT
                ? new SttSubmissionSnapshot(SttSubmissionSnapshot.VERSION, "glossary:en:v3", false) : null;
        MultimodalOperationSnapshot multimodalSnapshot = jobType == JobType.MULTIMODAL
                ? multimodalSnapshot(suffix, sourceArtifactId, sourceSha) : null;
        String workspaceId = workspaceForTenant(tenant);
        if (includeAcceptedOrigin) {
            store.create(job, "", sttSnapshot, multimodalSnapshot, acceptedEvent, workspaceId);
        } else {
            store.create(job, "", sttSnapshot, multimodalSnapshot, null, workspaceId);
        }
        return new Fixture(tenant, principal, jobId, requestId, sourceArtifactId, job, null, null, null, sourceSha);
    }

    private static MultimodalOperationSnapshot multimodalSnapshot(
            String suffix, String sourceArtifactId, String sourceSha) {
        MultimodalOperationSpec spec = new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION,
                "media.multimodal.observe.source-grounded",
                "media.operation.capability.media-multimodal-observe-source-grounded",
                1, sourceArtifactId, "sha256:" + sourceSha, sourceSha,
                List.of(
                        new MultimodalOperationSpec.ChildOperationSpec("stt", JobType.SPEECH_TO_TEXT,
                                "artifact-stt-" + suffix, "sha256:" + "a".repeat(64), "a".repeat(64), "", Map.of()),
                        new MultimodalOperationSpec.ChildOperationSpec("vision", JobType.VISION,
                                "artifact-vision-" + suffix, "sha256:" + "b".repeat(64), "b".repeat(64), "", Map.of())),
                new MultimodalOperationSpec.SourceClockBinding("clock-evidence-" + suffix,
                        48_000, 0, "source-clock-" + suffix, 96_000),
                Map.of("purpose", "terminal-output-manifest-test"));
        return new MultimodalOperationSnapshot(MultimodalOperationSnapshot.AUTHORIZED_VERSION,
                spec.toParametersValue(), "rights-" + suffix, "policy-" + suffix, "policy-v1",
                "consent-" + suffix, "clock-evidence-" + suffix, 0L);
    }

    private static ProcessingJob terminal(ProcessingJob running, JobStatus status,
            Map<String, Object> result, String failureCode) {
        return new ProcessingJob(running.jobId(), running.requestId(), running.tenantId(), running.principalId(),
                running.artifactId(), running.jobType(), running.providerId(), status, running.createdAt(),
                running.startedAt(), Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS),
                result, failureCode, running.version() + 1, running.expectedArtifactVersion(), running.requestFingerprint(),
                running.canonicalTargetOperationRef(), running.canonicalTargetOperationVersion());
    }

    private static ProcessingJob cancellationReservation(ProcessingJob current, String cancellationRequestId) {
        Map<String, Object> cancellation = Map.of(
                "operationRef", "media.operation-slice.cancel-job",
                "requestId", cancellationRequestId,
                "originCorrelationId", "origin-correlation-" + cancellationRequestId,
                "requestFingerprint", "b".repeat(64),
                "expectedJobVersion", current.version(),
                "reason", "USER_REQUEST",
                "state", "CANCEL_REQUESTED",
                "providerOutcome", current.status() == JobStatus.ACCEPTED ? "NO_DISPATCH" : "DISPATCH_STARTED",
                "requestedAt", Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString());
        Map<String, Object> result = new HashMap<>(current.result());
        result.put("cancellationRequest", cancellation);
        return new ProcessingJob(current.jobId(), current.requestId(), current.tenantId(), current.principalId(),
                current.artifactId(), current.jobType(), current.providerId(), current.status(), current.createdAt(),
                current.startedAt(), current.completedAt(), result, current.failureCode(), current.version() + 1,
                current.expectedArtifactVersion(), current.requestFingerprint(),
                current.canonicalTargetOperationRef(), current.canonicalTargetOperationVersion());
    }

    private static MediaLifecycleEventIntent cancellationIntent(
            ProcessingJob job, String cancellationRequestId, String eventId) {
        Map<?, ?> cancellation = (Map<?, ?>) job.result().get("cancellationRequest");
        return new MediaLifecycleEventIntent(eventId, "media.job.cancel_requested",
                MediaLifecycleEventIntent.EVENT_VERSION, job.tenantId(), job.principalId(),
                (String) cancellation.get("originCorrelationId"), "", "processing-job",
                job.jobId(), job.version(), Instant.parse((String) cancellation.get("requestedAt")),
                "RESTRICTED", Map.of(
                        "jobId", job.jobId(),
                        "cancellationRequestId", cancellationRequestId,
                        "cancellationDisposition", "REQUESTED_NOT_FINAL"));
    }

    private static String cancellationRequestEventId(ProcessingJob job, String cancellationRequestId) {
        String identity = "media.job.cancel_requested:" + job.tenantId() + ":" + job.jobId() + ":"
                + cancellationRequestId;
        return "media:media.job.cancel_requested:"
                + UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, Object> confirmedCancellation(ProcessingJob requested, String providerOutcome) {
        @SuppressWarnings("unchecked") Map<String, Object> request = new HashMap<>(
                (Map<String, Object>) requested.result().get("cancellationRequest"));
        request.put("state", "CANCELLED");
        if (providerOutcome != null) request.put("providerOutcome", providerOutcome);
        return Map.copyOf(request);
    }

    private static ProviderAttemptObservation observation(Fixture fixture) {
        Instant observedAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        return new ProviderAttemptObservation(fixture.attempt().query(), AttemptFinality.SUCCEEDED,
                fixture.attempt().providerReceiptId(),
                Map.of("providerResult", "opaque"), PROVENANCE, observedAt);
    }

    private static ProviderAttemptObservation emptyResultObservation(Fixture fixture) {
        Instant observedAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        return new ProviderAttemptObservation(fixture.attempt().query(), AttemptFinality.SUCCEEDED,
                fixture.attempt().providerReceiptId(), Map.of(), PROVENANCE, observedAt);
    }

    private static MediaLifecycleEvent terminalEvent(ProcessingJob terminal, String eventType) {
        return new MediaLifecycleEvent("media:" + eventType + ":" + terminal.jobId() + ":" + terminal.version(),
                eventType, terminal.tenantId(), terminal.principalId(), "untrusted-caller-correlation",
                terminal.requestId(), "job", terminal.jobId(), terminal.version(), "INTERNAL",
                terminal.completedAt(), Map.of("untrusted", true));
    }

    private static String insertArtifact(String tenant, String principal, String artifactId, String sha, String bucket)
            throws SQLException {
        return insertArtifact(tenant, principal, artifactId, sha, bucket, "CLEAN");
    }

    private static String insertArtifact(
            String tenant, String principal, String artifactId, String sha, String bucket, String scanStatus)
            throws SQLException {
        String versionId = "av1_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement insert = connection.prepareStatement(
                     "INSERT INTO media_artifacts (tenant_id,artifact_id,principal_id,file_name,content_type,size_bytes,"
                             + "version_id,sha256,object_reference,classification,created_at,expires_at,metadata_json,scan_status) "
                             + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            long now = System.currentTimeMillis();
            insert.setString(1, tenant);
            insert.setString(2, artifactId);
            insert.setString(3, principal);
            insert.setString(4, artifactId + ".bin");
            insert.setString(5, "application/octet-stream");
            insert.setLong(6, 1);
            insert.setString(7, versionId);
            insert.setString(8, sha);
            insert.setString(9, "s3://" + bucket + "/" + artifactId);
            insert.setString(10, "INTERNAL");
            insert.setLong(11, now);
            insert.setLong(12, now + 86_400_000L);
            insert.setString(13, "{}");
            insert.setString(14, scanStatus);
            insert.executeUpdate();
        }
        return versionId;
    }

    private static void setArtifactMediaTypeAndSize(
            String tenantId, String artifactId, String mediaType, long sizeBytes) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement update = connection.prepareStatement(
                     "UPDATE media_artifacts SET content_type=?,size_bytes=? WHERE tenant_id=? AND artifact_id=?")) {
            update.setString(1, mediaType);
            update.setLong(2, sizeBytes);
            update.setString(3, tenantId);
            update.setString(4, artifactId);
            assertThat(update.executeUpdate()).isEqualTo(1);
        }
    }

    private static void expireArtifact(String tenantId, String artifactId) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement update = connection.prepareStatement(
                     "UPDATE media_artifacts SET expires_at=? WHERE tenant_id=? AND artifact_id=?")) {
            update.setLong(1, Instant.now().minusSeconds(1).toEpochMilli());
            update.setString(2, tenantId);
            update.setString(3, artifactId);
            assertThat(update.executeUpdate()).isEqualTo(1);
        }
    }

    private static Map<String, Object> readEvent(String tenantId, String jobId) throws Exception {
        return readEvent(tenantId, jobId, "media.job.completed");
    }

    private static Map<String, Object> readEvent(String tenantId, String jobId, String eventType) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement query = connection.prepareStatement(
                     "SELECT payload_json FROM media_processing_lifecycle_outbox WHERE tenant_id=? "
                             + "AND aggregate_id=? AND event_type=?")) {
            query.setString(1, tenantId);
            query.setString(2, jobId);
            query.setString(3, eventType);
            try (ResultSet row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                @SuppressWarnings("unchecked") Map<String, Object> event =
                        tools.jackson.databind.json.JsonMapper.builder().build().readValue(row.getString(1), Map.class);
                assertThat(row.next()).isFalse();
                return event;
            }
        }
    }

    private static List<String> readOutputRows(String tenantId, String jobId) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement query = connection.prepareStatement(
                     "SELECT artifact_id,artifact_version_id FROM media_processing_attempt_outputs "
                             + "WHERE tenant_id=? AND job_id=? ORDER BY artifact_id,artifact_version_id")) {
            query.setString(1, tenantId);
            query.setString(2, jobId);
            try (ResultSet rows = query.executeQuery()) {
                java.util.ArrayList<String> result = new java.util.ArrayList<>();
                while (rows.next()) result.add(rows.getString(1) + ":" + rows.getString(2));
                return List.copyOf(result);
            }
        }
    }

    private static Map<String, Object> readAttemptResult(String tenantId, String jobId) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement query = connection.prepareStatement(
                     "SELECT result_json FROM media_processing_attempts WHERE tenant_id=? AND job_id=? AND attempt_number=1")) {
            query.setString(1, tenantId);
            query.setString(2, jobId);
            try (ResultSet row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                @SuppressWarnings("unchecked") Map<String, Object> result =
                        tools.jackson.databind.json.JsonMapper.builder().build().readValue(row.getString(1), Map.class);
                assertThat(row.next()).isFalse();
                return result;
            }
        }
    }

    private static boolean readOutputsRecorded(String tenantId, String jobId) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement query = connection.prepareStatement(
                     "SELECT outputs_recorded FROM media_processing_attempts WHERE tenant_id=? AND job_id=? AND attempt_number=1")) {
            query.setString(1, tenantId);
            query.setString(2, jobId);
            try (ResultSet row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getBoolean(1);
            }
        }
    }

    private static long countNativeTerminalEvents(String tenantId, String jobId) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement query = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_processing_lifecycle_outbox WHERE tenant_id=? AND aggregate_id=? "
                             + "AND event_type IN ('media.job.completed','media.job.failed','media.job.cancelled')")) {
            query.setString(1, tenantId);
            query.setString(2, jobId);
            try (ResultSet row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getLong(1);
            }
        }
    }

    private static long countAttempts(String tenantId, String jobId) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement query = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=? AND job_id=?")) {
            query.setString(1, tenantId);
            query.setString(2, jobId);
            try (ResultSet row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getLong(1);
            }
        }
    }

    private static String reference(String artifactId, String versionId) {
        return new MediaArtifactVersionReference(artifactId, versionId).canonicalRef();
    }

    private static String rawReference(String artifactId, String versionId) {
        java.util.Base64.Encoder encoder = java.util.Base64.getUrlEncoder().withoutPadding();
        return "media-artifact-version:v1:"
                + encoder.encodeToString(artifactId.getBytes(StandardCharsets.UTF_8)) + ":"
                + encoder.encodeToString(versionId.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256(String value) throws Exception {
        return java.util.HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static String bucket(String prefix, String suffix) {
        return "media-" + prefix + "-" + suffix.substring(0, 18);
    }

    private static void createBucket(String bucket) {
        try (S3Client client = S3Client.builder()
                .endpointOverride(LOCALSTACK.getEndpoint())
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
    }

    private static Map<String, String> environment(String bucket) {
        Map<String, String> environment = new HashMap<>();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        environment.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        environment.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        environment.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_TERMINAL_MANIFEST_PASSWORD");
        environment.put("MEDIA_TERMINAL_MANIFEST_PASSWORD", POSTGRES.getPassword());
        environment.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        environment.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        environment.put("MEDIA_S3_BUCKET", bucket);
        environment.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpoint().toString());
        environment.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_TERMINAL_MANIFEST_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_TERMINAL_MANIFEST_SECRET");
        environment.put("MEDIA_TERMINAL_MANIFEST_ACCESS", LOCALSTACK.getAccessKey());
        environment.put("MEDIA_TERMINAL_MANIFEST_SECRET", LOCALSTACK.getSecretKey());
        environment.put("MEDIA_LIFECYCLE_FEED_TOKEN_KEY_REFERENCE", "secret:env:MEDIA_TERMINAL_FEED_KEY");
        environment.put("MEDIA_TERMINAL_FEED_KEY", "terminal-manifest-feed-key-0123456789");
        environment.put("MEDIA_LIFECYCLE_REDACTION_KEY_REFERENCE", "secret:env:MEDIA_TERMINAL_REDACTION_KEY");
        environment.put("MEDIA_TERMINAL_REDACTION_KEY", "terminal-manifest-redaction-key-0123456789");
        return environment;
    }

    private record Fixture(
            String tenantId, String principalId, String jobId, String requestId, String sourceArtifactId,
            ProcessingJob accepted, ProcessingJob running,
            com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingAttempt attempt,
            com.ghatana.media.runtime.MediaRuntimeContracts.JobLease lease, String sourceSha256) { }

    private record OperationBinding(JobType jobType, String operationRef, Long operationVersion) { }
}
