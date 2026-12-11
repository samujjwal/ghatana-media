package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderPlanVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderProfileVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.sun.net.httpserver.HttpServer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** PostgreSQL 16 upgrade regression for the V084/V085 request-identity expand/contract. */
@Testcontainers(disabledWithoutDocker = true)
class MediaJobRequestIdentityPostgresqlUpgradeTest {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));

    private static final String TENANT = "tenant-request-identity-upgrade";
    private static final String WORKSPACE_ID = "workspace-request-identity-upgrade";
    private static final String FINGERPRINT_A = "a".repeat(64);
    private static final String FINGERPRINT_B = "b".repeat(64);
    private static final String SNAPSHOT_DIGEST = "sha256:" + "c".repeat(64);
    private static final String OUTPUT_SLOT = "final-playable-recording-v1";

    @Test
    void upgradesV083RowsPreservesDependentsAndEnforcesVersionedIdentityUnderConcurrency() throws Exception {
        String schema = "job_identity_" + UUID.randomUUID().toString().replace("-", "");
        createSchema(schema);
        String jdbcUrl = scopedJdbcUrl(schema);
        RenderSubmissionSnapshot seededCanonicalSnapshot = snapshot("render-request", FINGERPRINT_B);
        String seededCanonicalSnapshotJson = JsonMapper.builder()
                .addModules(tools.jackson.databind.cfg.MapperBuilder.findModules())
                .build()
                .writeValueAsString(seededCanonicalSnapshot);

        Flyway.configure()
                .dataSource(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations(MediaRuntimeMigrations.locations(MediaRuntimeMigrations.POSTGRESQL))
                .schemas(schema)
                .defaultSchema(schema)
                .createSchemas(false)
                .target("83")
                .validateMigrationNaming(true)
                .load()
                .migrate();

        try (Connection connection = connection(jdbcUrl)) {
            assertThat(currentAppliedVersion(connection)).isEqualTo("83");
        }

        try (Connection connection = connection(jdbcUrl)) {
            insertLegacyJob(connection, "legacy-before-upgrade", "legacy-request", "legacy-principal");
            insertCanonicalRender(connection, "render-before-upgrade", "render-request", "render-principal",
                    seededCanonicalSnapshotJson, WORKSPACE_ID);
            insertAttemptAndReconciliation(connection, "legacy-before-upgrade", "legacy-request",
                    "legacy-principal", "legacy", "a".repeat(64));
            insertAttemptAndReconciliation(connection, "render-before-upgrade", "render-request",
                    "render-principal", "render", "b".repeat(64));
        }

        Flyway upgraded = Flyway.configure()
                .dataSource(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations(MediaRuntimeMigrations.locations(MediaRuntimeMigrations.POSTGRESQL))
                .schemas(schema)
                .defaultSchema(schema)
                .createSchemas(false)
                .target("85")
                .validateMigrationNaming(true)
                .load();
        assertThat(upgraded.migrate().migrationsExecuted).isEqualTo(2);

        try (Connection connection = connection(jdbcUrl)) {
            assertThat(currentAppliedVersion(connection)).isEqualTo("85");
            assertThat(value(connection, "SELECT request_identity_scope FROM media_processing_jobs "
                    + "WHERE job_id='legacy-before-upgrade'")).isEqualTo("TENANT_REQUEST");
            assertThat(value(connection, "SELECT request_identity_version FROM media_processing_jobs "
                    + "WHERE job_id='legacy-before-upgrade'")).isEqualTo("1");
            assertThat(value(connection, "SELECT request_identity_principal_id FROM media_processing_jobs "
                    + "WHERE job_id='legacy-before-upgrade'")).isEmpty();

            assertThat(value(connection, "SELECT request_identity_scope FROM media_processing_jobs "
                    + "WHERE job_id='render-before-upgrade'")).isEqualTo("TENANT_PRINCIPAL");
            assertThat(value(connection, "SELECT request_identity_principal_id FROM media_processing_jobs "
                    + "WHERE job_id='render-before-upgrade'")).isEqualTo("render-principal");
            assertThat(value(connection, "SELECT principal_id FROM media_processing_jobs "
                    + "WHERE job_id='render-before-upgrade'")).isEqualTo("render-principal");

            // V084/V085 must not rewrite job identities or orphan their pre-existing attempt/reconciliation rows.
            assertThat(value(connection, "SELECT request_id FROM media_processing_jobs "
                    + "WHERE job_id='legacy-before-upgrade'")).isEqualTo("legacy-request");
            assertThat(values(connection, "SELECT principal_id || ':' || job_id || ':' || original_submit_request_id "
                    + "|| ':' || original_submission_fingerprint || ':' || attempt_number "
                    + "FROM media_job_reconciliation_ledger "
                    + "WHERE job_id IN ('legacy-before-upgrade','render-before-upgrade') ORDER BY job_id"))
                    .containsExactly("legacy-principal:legacy-before-upgrade:legacy-request:sha256:"
                                    + "a".repeat(64) + ":1",
                            "render-principal:render-before-upgrade:render-request:sha256:"
                                    + "b".repeat(64) + ":1");
            assertThat(values(connection, "SELECT job_id || ':' || request_id || ':' || request_fingerprint "
                    + "FROM media_processing_attempts "
                    + "WHERE job_id IN ('legacy-before-upgrade','render-before-upgrade') ORDER BY job_id"))
                    .containsExactly("legacy-before-upgrade:legacy-request:" + "a".repeat(64),
                            "render-before-upgrade:render-request:" + "b".repeat(64));

            assertThat(constraintExists(connection, "uk_media_job_request_identity")).isTrue();
            assertThat(constraintExists(connection, "media_job_request_identity_shape_check")).isTrue();
            assertThat(constraintExists(connection, "uk_media_job_request")).isFalse();
            assertThat(constraintExists(connection, "uk_media_job_reconciliation_owner")).isTrue();

            // Same request ID is valid for distinct canonical principals, but not twice for one principal.
            insertCanonicalRender(connection, "render-principal-a", "shared-canonical-request", "principal-a");
            insertCanonicalRender(connection, "render-principal-b", "shared-canonical-request", "principal-b");
            assertInsertFails(() -> insertCanonicalRender(
                    connection, "render-principal-a-duplicate", "shared-canonical-request", "principal-a"));

            // Legacy rows retain tenant-wide collision semantics across principals.
            insertLegacyJob(connection, "legacy-owner-one", "shared-legacy-request", "principal-one");
            assertInsertFails(() -> insertLegacyJob(
                    connection, "legacy-owner-two", "shared-legacy-request", "principal-two"));

            // The old tenant/request family and principal-scoped canonical family may share a literal request ID.
            insertLegacyJob(connection, "legacy-cross-family", "cross-family-request", "legacy-owner");
            insertCanonicalRender(connection, "render-cross-family", "cross-family-request", "render-owner");
            assertThat(value(connection, "SELECT COUNT(*) FROM media_processing_jobs "
                    + "WHERE request_id='cross-family-request'")).isEqualTo("2");
        }

        assertConcurrentCanonicalInsertConverges(jdbcUrl);

        // A fresh connection after the migration/parallel writers sees the same committed identity rows.
        try (Connection restarted = connection(jdbcUrl)) {
            assertThat(value(restarted, "SELECT COUNT(*) FROM media_processing_jobs "
                    + "WHERE request_identity_scope='TENANT_PRINCIPAL' AND request_id='concurrent-request'")).isEqualTo("1");
            assertThat(value(restarted, "SELECT COUNT(*) FROM media_job_reconciliation_ledger "
                    + "WHERE job_id='render-before-upgrade'")).isEqualTo("1");
        }

        exercisePostgresqlJobStoreAfterUpgrade(jdbcUrl, seededCanonicalSnapshot);
    }

    private void exercisePostgresqlJobStoreAfterUpgrade(
            String jdbcUrl, RenderSubmissionSnapshot seededCanonicalSnapshot) throws Exception {
        HttpServer s3 = fakeS3();
        Map<String, String> environment = runtimeEnvironment(jdbcUrl, s3.getAddress().getPort());
        RenderSubmissionSnapshot snapshotA = snapshot("store-shared-request", FINGERPRINT_A);
        RenderSubmissionSnapshot snapshotB = snapshot("store-shared-request", FINGERPRINT_B);
        RenderSubmissionSnapshot crossFamilySnapshot = snapshot("store-cross-family", FINGERPRINT_A);
        RenderSubmissionSnapshot concurrentSnapshot = snapshot("store-concurrent-request", FINGERPRINT_A);
        insertSourceVersion(environment, snapshotA);

        String principalAJobId;
        String principalBJobId;
        String legacyJobId;
        ProcessingJob seededLegacy = seededLegacyJob();
        ProcessingJob seededCanonical = seededCanonicalJob();
        try {
            try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
                 PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
                assertThat(store.findByRequest(TENANT, "legacy-request"))
                        .hasValueSatisfying(found -> assertThat(found).isEqualTo(seededLegacy));
                assertThat(store.create(seededLegacy, FINGERPRINT_A).jobId())
                        .isEqualTo("legacy-before-upgrade");
                assertThat(store.findCanonicalRenderByRequest(TENANT, "render-principal", "render-request"))
                        .hasValueSatisfying(found -> assertThat(found).isEqualTo(seededCanonical));
                assertThat(store.findRenderSubmissionSnapshot(TENANT, "render-before-upgrade"))
                        .contains(seededCanonicalSnapshot);
                assertThat(createRender(store, seededCanonical, seededCanonicalSnapshot).jobId())
                        .isEqualTo("render-before-upgrade");

                ProcessingJob acceptedA = createRender(store,
                        renderJob("store-principal-a", "store-shared-request", FINGERPRINT_A), snapshotA);
                principalAJobId = acceptedA.jobId();
                ProcessingJob acceptedB = createRender(store,
                        renderJob("store-principal-b", "store-shared-request", FINGERPRINT_B), snapshotB);
                principalBJobId = acceptedB.jobId();
                assertThat(principalAJobId).isNotEqualTo(principalBJobId);
                assertThat(createRender(store,
                        renderJob("store-principal-a", "store-shared-request", FINGERPRINT_A), snapshotA).jobId())
                        .isEqualTo(principalAJobId);
                assertThat(store.findCanonicalRenderByRequest(TENANT, "store-principal-a", "store-shared-request"))
                        .hasValueSatisfying(found -> assertThat(found.jobId()).isEqualTo(principalAJobId));
                assertThat(store.findCanonicalRenderByRequest(TENANT, "store-principal-b", "store-shared-request"))
                        .hasValueSatisfying(found -> assertThat(found.jobId()).isEqualTo(principalBJobId));

                try (PostgresqlMediaJobStore peer = new PostgresqlMediaJobStore()) {
                    assertConcurrentStoreSubmissions(store, peer, environment, concurrentSnapshot);
                }

                ProcessingJob crossFamilyRender = createRender(store,
                        renderJob("store-render-owner", "store-cross-family", FINGERPRINT_A), crossFamilySnapshot);
                ProcessingJob legacy = legacyJob("store-legacy-owner", "store-cross-family", FINGERPRINT_B);
                legacyJobId = store.create(legacy, FINGERPRINT_B).jobId();
                assertThat(store.findCanonicalRenderByRequest(TENANT, "store-render-owner", "store-cross-family"))
                        .hasValueSatisfying(found -> assertThat(found.jobId()).isEqualTo(crossFamilyRender.jobId()));
                assertThat(store.findByRequest(TENANT, "store-cross-family"))
                        .hasValueSatisfying(found -> assertThat(found.jobId()).isEqualTo(legacyJobId));
                assertThatThrownBy(() -> store.create(
                        legacyJob("store-legacy-collision", "store-cross-family", FINGERPRINT_B), FINGERPRINT_B))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("request ID was reused");
            }

            // A newly installed provider state models a process restart while retaining only PostgreSQL rows.
            try (AutoCloseable restartedConfiguration = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
                 PostgresqlMediaJobStore restarted = new PostgresqlMediaJobStore()) {
                assertThat(restarted.findCanonicalRenderByRequest(
                        TENANT, "store-principal-a", "store-shared-request"))
                        .hasValueSatisfying(found -> assertThat(found.jobId()).isEqualTo(principalAJobId));
                assertThat(createRender(restarted,
                        renderJob("store-principal-a", "store-shared-request", FINGERPRINT_A), snapshotA).jobId())
                        .isEqualTo(principalAJobId);
                assertThat(restarted.findByRequest(TENANT, "store-cross-family"))
                        .hasValueSatisfying(found -> assertThat(found.jobId()).isEqualTo(legacyJobId));
                assertThat(restarted.findByRequest(TENANT, "legacy-request"))
                        .hasValueSatisfying(found -> assertThat(found).isEqualTo(seededLegacy));
                assertThat(restarted.create(seededLegacy, FINGERPRINT_A).jobId())
                        .isEqualTo("legacy-before-upgrade");
                assertThat(restarted.findCanonicalRenderByRequest(TENANT, "render-principal", "render-request"))
                        .hasValueSatisfying(found -> assertThat(found).isEqualTo(seededCanonical));
                assertThat(restarted.findRenderSubmissionSnapshot(TENANT, "render-before-upgrade"))
                        .contains(seededCanonicalSnapshot);
                assertThat(createRender(restarted, seededCanonical, seededCanonicalSnapshot).jobId())
                        .isEqualTo("render-before-upgrade");
            }
        } finally {
            s3.stop(0);
        }
    }

    private static ProcessingJob renderJob(String principalId, String requestId, String fingerprint) {
        return new ProcessingJob("store-render-job-" + UUID.randomUUID(), requestId, TENANT, principalId,
                null, JobType.RENDER, null, JobStatus.ACCEPTED, Instant.now(), null, null,
                Map.of(), "", 1, "", fingerprint, RenderSubmissionSnapshot.OPERATION_REF, 1L);
    }

    private static ProcessingJob legacyJob(String principalId, String requestId, String fingerprint) {
        return new ProcessingJob("store-legacy-job-" + UUID.randomUUID(), requestId, TENANT, principalId,
                "artifact-legacy", JobType.VISION, "provider-legacy", JobStatus.ACCEPTED,
                Instant.now(), null, null, Map.of(), "", 1, "sha256:" + "f".repeat(64), fingerprint);
    }

    private static ProcessingJob seededLegacyJob() {
        return new ProcessingJob("legacy-before-upgrade", "legacy-request", TENANT, "legacy-principal",
                "artifact-legacy", JobType.VISION, "provider-legacy", JobStatus.ACCEPTED,
                Instant.ofEpochMilli(1_700_000_000_000L), null, null, Map.of(), "", 1,
                "sha256:" + "f".repeat(64), FINGERPRINT_A);
    }

    private static ProcessingJob seededCanonicalJob() {
        return new ProcessingJob("render-before-upgrade", "render-request", TENANT, "render-principal",
                null, JobType.RENDER, null, JobStatus.ACCEPTED,
                Instant.ofEpochMilli(1_700_000_000_000L), null, null, Map.of(), "", 1, "",
                FINGERPRINT_B, RenderSubmissionSnapshot.OPERATION_REF, 1L);
    }

    private static ProcessingJob createRender(
            PostgresqlMediaJobStore store, ProcessingJob job, RenderSubmissionSnapshot snapshot) {
        MediaLifecycleEvent acceptedEvent = new MediaLifecycleEvent(
                "media:media.job.accepted:" + job.jobId() + ":" + job.version(),
                "media.job.accepted", job.tenantId(), job.principalId(), job.requestId(), job.requestId(),
                "processing-job", job.jobId(), job.version(), "RESTRICTED", job.createdAt(),
                Map.of("jobId", job.jobId(), "operationRef", "media.operation-slice.submit-job",
                        "admissionState", "ACCEPTED"));
        return store.createRenderJob(job, job.requestFingerprint(), snapshot, acceptedEvent, WORKSPACE_ID);
    }

    private static void assertConcurrentStoreSubmissions(
            PostgresqlMediaJobStore firstStore, PostgresqlMediaJobStore secondStore,
            Map<String, String> environment, RenderSubmissionSnapshot snapshot) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> {
                start.await();
                return createRender(firstStore,
                        renderJob("store-concurrent-owner", snapshot.requestId(), FINGERPRINT_A), snapshot);
            });
            var second = executor.submit(() -> {
                start.await();
                return createRender(secondStore,
                        renderJob("store-concurrent-owner", snapshot.requestId(), FINGERPRINT_A), snapshot);
            });
            start.countDown();
            String firstJobId = first.get(15, TimeUnit.SECONDS).jobId();
            String secondJobId = second.get(15, TimeUnit.SECONDS).jobId();
            assertThat(firstJobId).isEqualTo(secondJobId);
            try (Connection connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"),
                         environment.get("MEDIA_POSTGRES_USER"), environment.get("MEDIA_POSTGRES_PASSWORD"))) {
                assertThat(value(connection, "SELECT COUNT(*) FROM media_processing_jobs "
                        + "WHERE request_id='store-concurrent-request' AND principal_id='store-concurrent-owner'"))
                        .isEqualTo("1");
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private static RenderSubmissionSnapshot snapshot(String requestId, String fingerprint) {
        return new RenderSubmissionSnapshot(
                RenderSubmissionSnapshot.VERSION, requestId, fingerprint,
                RenderSubmissionSnapshot.OPERATION_REF, 1,
                new RenderPlanVersionRef(TENANT, "plan-request-identity", SNAPSHOT_DIGEST),
                new RenderSourceSnapshot("source-request-identity",
                        List.of(new RenderSourceArtifactVersionRef(TENANT, "source-artifact", "source-version")),
                        SNAPSHOT_DIGEST, false, ""),
                Map.of("confirmationReceiptRef", "confirmed-request-identity"),
                new RenderProfileVersionRef("profile-request-identity", "1", "profile-version-request-identity",
                        SNAPSHOT_DIGEST),
                List.of(Map.of("objectType", "media.domain.artifact-version",
                        "identity", Map.of("tenantId", TENANT, "artifactId", "source-artifact",
                                "versionId", "source-version"))),
                List.of(), Map.of("purpose", "media.recording.render", "purposeRef", "purpose-request-identity",
                        "rightsDecisionRef", "rights-request-identity"), OUTPUT_SLOT);
    }

    private static HttpServer fakeS3() throws Exception {
        HttpServer s3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s3.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        s3.start();
        return s3;
    }

    private static Map<String, String> runtimeEnvironment(String jdbcUrl, int s3Port) {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        environment.put("MEDIA_POSTGRES_JDBC_URL", jdbcUrl);
        environment.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        environment.put("MEDIA_POSTGRES_PASSWORD", POSTGRES.getPassword());
        environment.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:REQUEST_IDENTITY_DB_PASSWORD");
        environment.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        environment.put("MEDIA_S3_BUCKET", "media-request-identity-test");
        environment.put("MEDIA_S3_ENDPOINT", "http://127.0.0.1:" + s3Port);
        environment.put("MEDIA_S3_REGION", "us-east-1");
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:REQUEST_IDENTITY_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:REQUEST_IDENTITY_SECRET");
        environment.put("REQUEST_IDENTITY_ACCESS", "test-access");
        environment.put("REQUEST_IDENTITY_SECRET", "test-secret");
        environment.put("REQUEST_IDENTITY_DB_PASSWORD", POSTGRES.getPassword());
        return environment;
    }

    private static void insertSourceVersion(
            Map<String, String> environment, RenderSubmissionSnapshot snapshot) throws SQLException {
        long now = System.currentTimeMillis();
        try (Connection connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"),
                     environment.get("MEDIA_POSTGRES_USER"), environment.get("MEDIA_POSTGRES_PASSWORD"));
             PreparedStatement insert = connection.prepareStatement(
                     "INSERT INTO media_artifacts (tenant_id,artifact_id,principal_id,file_name,content_type,size_bytes,"
                             + "version_id,sha256,object_reference,classification,created_at,expires_at,metadata_json,"
                             + "scan_status,workspace_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            for (RenderSourceArtifactVersionRef source : snapshot.sourceSnapshot().artifactVersionRefs().stream()
                    .distinct().toList()) {
                insert.setString(1, source.tenantId());
                insert.setString(2, source.artifactId());
                insert.setString(3, "source-principal");
                insert.setString(4, "source-" + source.artifactId() + ".bin");
                insert.setString(5, "application/octet-stream");
                insert.setLong(6, 128);
                insert.setString(7, source.versionId());
                insert.setString(8, "d".repeat(64));
                insert.setString(9, "s3://media-request-identity-test/" + source.artifactId());
                insert.setString(10, "INTERNAL");
                insert.setLong(11, now);
                insert.setLong(12, now + 86_400_000L);
                insert.setString(13, "{}");
                insert.setString(14, "CLEAN");
                insert.setString(15, WORKSPACE_ID);
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    private static void assertConcurrentCanonicalInsertConverges(String jdbcUrl) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> concurrentInsert(jdbcUrl, "concurrent-render-a", start));
            var second = executor.submit(() -> concurrentInsert(jdbcUrl, "concurrent-render-b", start));
            start.countDown();
            boolean firstInserted = first.get(10, TimeUnit.SECONDS);
            boolean secondInserted = second.get(10, TimeUnit.SECONDS);
            assertThat(firstInserted ^ secondInserted).isTrue();
            try (Connection connection = connection(jdbcUrl)) {
                assertThat(value(connection, "SELECT COUNT(*) FROM media_processing_jobs "
                        + "WHERE request_id='concurrent-request'")).isEqualTo("1");
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private static boolean concurrentInsert(String jdbcUrl, String jobId, CountDownLatch start) throws Exception {
        start.await();
        try (Connection connection = connection(jdbcUrl)) {
            insertCanonicalRender(connection, jobId, "concurrent-request", "same-principal");
            return true;
        } catch (SQLException conflict) {
            if ("23505".equals(conflict.getSQLState())) return false;
            throw conflict;
        }
    }

    private static Connection connection(String jdbcUrl) throws SQLException {
        return DriverManager.getConnection(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static void insertLegacyJob(Connection connection, String jobId, String requestId, String principalId)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO media_processing_jobs
                    (tenant_id,job_id,request_id,principal_id,artifact_id,job_type,provider_id,status,created_at,
                     result_json,failure_code,version,expected_artifact_version,submission_digest,request_fingerprint)
                VALUES (?,?,?,?,'artifact-legacy','VISION','provider-legacy','ACCEPTED',1700000000000,
                        '{}','',1,'sha256:ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff',
                        'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa',
                        'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa')
                """)) {
            insert.setString(1, TENANT);
            insert.setString(2, jobId);
            insert.setString(3, requestId);
            insert.setString(4, principalId);
            insert.executeUpdate();
        }
    }

    private static void insertCanonicalRender(Connection connection, String jobId, String requestId, String principalId)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO media_processing_jobs
                    (tenant_id,job_id,request_id,principal_id,artifact_id,job_type,provider_id,status,created_at,
                     result_json,failure_code,version,expected_artifact_version,submission_digest,request_fingerprint,
                     canonical_target_operation_ref,canonical_target_operation_version,render_submission_snapshot,
                     request_identity_scope,request_identity_version,request_identity_principal_id)
                VALUES (?,?,?, ?,NULL,'RENDER',NULL,'ACCEPTED',1700000000000,'{}','',1,'',
                        'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
                        'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
                        'media.operation.action.submit-render',1,'{}','TENANT_PRINCIPAL',1,?)
                """)) {
            insert.setString(1, TENANT);
            insert.setString(2, jobId);
            insert.setString(3, requestId);
            insert.setString(4, principalId);
            insert.setString(5, principalId);
            insert.executeUpdate();
        }
    }

    private static void insertCanonicalRender(
            Connection connection, String jobId, String requestId, String principalId,
            String snapshotJson, String workspaceId) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO media_processing_jobs
                    (tenant_id,job_id,request_id,principal_id,artifact_id,job_type,provider_id,status,created_at,
                     result_json,failure_code,version,expected_artifact_version,submission_digest,request_fingerprint,
                     canonical_target_operation_ref,canonical_target_operation_version,render_submission_snapshot,
                     workspace_id)
                VALUES (?,?,?, ?,NULL,'RENDER',NULL,'ACCEPTED',1700000000000,'{}','',1,'',
                        'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
                        'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
                        'media.operation.action.submit-render',1,?,?)
                """)) {
            insert.setString(1, TENANT);
            insert.setString(2, jobId);
            insert.setString(3, requestId);
            insert.setString(4, principalId);
            insert.setString(5, snapshotJson);
            insert.setString(6, workspaceId);
            insert.executeUpdate();
        }
    }

    private static void insertAttemptAndReconciliation(
            Connection connection, String jobId, String requestId, String principalId, String token,
            String submissionFingerprint) throws SQLException {
        long now = 1_700_000_000_000L;
        try (PreparedStatement attempt = connection.prepareStatement("""
                INSERT INTO media_processing_attempts
                    (tenant_id,job_id,attempt_number,request_id,provider_id,request_fingerprint,lease_owner,
                     fencing_token,state,result_json,provenance_json,observation_json,created_at,updated_at)
                VALUES (?,?,1,?,'fixture-provider',?,'migration-fixture',1,'OUTCOME_UNKNOWN','{}','{}','{}',?,?)
                """)) {
            attempt.setString(1, TENANT);
            attempt.setString(2, jobId);
            attempt.setString(3, requestId);
            attempt.setString(4, submissionFingerprint);
            attempt.setLong(5, now);
            attempt.setLong(6, now);
            attempt.executeUpdate();
        }
        try (PreparedStatement ledger = connection.prepareStatement("""
                INSERT INTO media_job_reconciliation_ledger
                    (tenant_id,principal_id,job_id,reconciliation_request_id,reconciliation_request_fingerprint,
                     expected_job_version,accepted_request_snapshot_ref,original_submit_request_id,
                     original_submission_fingerprint,resolved_attempt_id,attempt_number,reconciliation_fence_ref,
                     fence_epoch,reconciling_job_revision_ref,reconciliation_receipt_ref,outcome,
                     t04_transition_ref,created_at,updated_at)
                VALUES (?,?,?,?,?,1,?,?,?, ?,1,?,1,?,?,'RECONCILING',?,?,?)
                """)) {
            ledger.setString(1, TENANT);
            ledger.setString(2, principalId);
            ledger.setString(3, jobId);
            ledger.setString(4, "reconcile:" + token);
            ledger.setString(5, "sha256:" + "d".repeat(64));
            ledger.setString(6, "accepted-snapshot:" + token);
            ledger.setString(7, requestId);
            ledger.setString(8, "sha256:" + submissionFingerprint);
            ledger.setString(9, "attempt:" + token + ":1");
            ledger.setString(10, "fence:" + token);
            ledger.setString(11, "revision:" + token);
            ledger.setString(12, "receipt:" + token);
            ledger.setString(13, "t04:" + token);
            ledger.setLong(14, now);
            ledger.setLong(15, now);
            ledger.executeUpdate();
        }
    }

    private static void assertInsertFails(SqlAction action) {
        assertThatThrownBy(action::run).isInstanceOf(SQLException.class);
    }

    private static String value(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            if (!rows.next()) throw new SQLException("query returned no row");
            return rows.getString(1);
        }
    }

    private static List<String> values(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            java.util.ArrayList<String> values = new java.util.ArrayList<>();
            while (rows.next()) values.add(rows.getString(1));
            return values;
        }
    }

    private static String currentAppliedVersion(Connection connection) throws SQLException {
        return value(connection, "SELECT version::integer FROM flyway_schema_history "
                + "WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1");
    }

    private static String scopedJdbcUrl(String schema) {
        String base = POSTGRES.getJdbcUrl();
        return base + (base.contains("?") ? "&" : "?") + "currentSchema=" + schema;
    }

    private static void createSchema(String schema) throws SQLException {
        try (Connection connection = connection(POSTGRES.getJdbcUrl());
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
        }
    }

    private static boolean constraintExists(Connection connection, String name) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT COUNT(*) FROM information_schema.table_constraints
                WHERE table_schema=current_schema() AND UPPER(table_name)='MEDIA_PROCESSING_JOBS'
                  AND UPPER(constraint_name)=UPPER(?)
                """)) {
            query.setString(1, name);
            try (var rows = query.executeQuery()) {
                rows.next();
                return rows.getLong(1) > 0;
            }
        }
    }

    @FunctionalInterface
    private interface SqlAction { void run() throws SQLException; }
}
