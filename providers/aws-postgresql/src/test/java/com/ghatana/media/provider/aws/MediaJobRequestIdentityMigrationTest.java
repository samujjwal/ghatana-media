package com.ghatana.media.provider.aws;

import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Fresh-install and upgrade checks for the versioned job request-identity discriminator. */
class MediaJobRequestIdentityMigrationTest {

    @Test
    void freshInstallCreatesVersionedIdentityAndReplacementUniqueKey() throws Exception {
        JdbcDataSource ds = dataSource();
        flyway(ds, null).migrate();

        try (Connection connection = ds.getConnection()) {
            assertThat(columnExists(connection, "request_identity_scope")).isTrue();
            assertThat(columnExists(connection, "request_identity_version")).isTrue();
            assertThat(columnExists(connection, "request_identity_principal_id")).isTrue();
            assertThat(constraintExists(connection, "uk_media_job_request_identity")).isTrue();
            assertThat(constraintExists(connection, "uk_media_job_request")).isFalse();
            assertThat(constraintExists(connection, "uk_media_job_reconciliation_owner")).isTrue();
        }
    }

    @Test
    void upgradeBackfillsExactSubmitRenderAndPreservesBothIdentityFamilies() throws Exception {
        JdbcDataSource ds = dataSource();
        flyway(ds, "83").migrate();

        try (Connection connection = ds.getConnection()) {
            insertLegacyJob(connection, "legacy-before-upgrade", "legacy-key", "principal-old");
            insertCanonicalRenderBeforeUpgrade(
                    connection, "render-before-upgrade", "render-key", "principal-render");
        }

        flyway(ds, null).migrate();

        try (Connection connection = ds.getConnection()) {
            assertThat(value(connection, "SELECT request_identity_scope FROM media_processing_jobs "
                    + "WHERE job_id='legacy-before-upgrade'")).isEqualTo("TENANT_REQUEST");
            assertThat(value(connection, "SELECT request_identity_version FROM media_processing_jobs "
                    + "WHERE job_id='legacy-before-upgrade'")).isEqualTo("1");
            assertThat(value(connection, "SELECT request_identity_principal_id FROM media_processing_jobs "
                    + "WHERE job_id='legacy-before-upgrade'")).isEmpty();
            assertThat(value(connection, "SELECT request_identity_scope FROM media_processing_jobs "
                    + "WHERE job_id='render-before-upgrade'")).isEqualTo("TENANT_PRINCIPAL");
            assertThat(value(connection, "SELECT request_identity_principal_id FROM media_processing_jobs "
                    + "WHERE job_id='render-before-upgrade'")).isEqualTo("principal-render");
            assertThat(value(connection, "SELECT principal_id FROM media_processing_jobs "
                    + "WHERE job_id='render-before-upgrade'")).isEqualTo("principal-render");

            // A second canonical principal may reuse the request key; that same principal may not.
            insertCanonicalRender(connection, "render-second-principal", "render-key", "principal-second");
            assertInsertFails(() -> insertCanonicalRender(
                    connection, "render-same-principal", "render-key", "principal-render"));
            // A pre-upgrade writer that omits the discriminator cannot silently persist a new canonical row as legacy.
            assertInsertFails(() -> insertCanonicalRenderBeforeUpgrade(
                    connection, "render-unscoped-writer", "unscoped-writer-key", "principal-unscoped"));

            // Legacy tenant-wide collisions remain forbidden, even for another principal.
            insertLegacyJob(connection, "legacy-after-upgrade", "legacy-after-key", "principal-one");
            assertInsertFails(() -> insertLegacyJob(
                    connection, "legacy-collision", "legacy-after-key", "principal-two"));

            // The same literal ID may exist in both explicitly distinct identity families.
            insertLegacyJob(connection, "legacy-cross-family", "family-key", "principal-legacy");
            insertCanonicalRender(connection, "render-cross-family", "family-key", "principal-canonical");

            assertThat(value(connection, "SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id='tenant-id'")).isEqualTo("6");
            assertThat(constraintExists(connection, "uk_media_job_request_identity")).isTrue();
            assertThat(constraintExists(connection, "uk_media_job_request")).isFalse();
            assertThat(constraintExists(connection, "uk_media_job_reconciliation_owner")).isTrue();
        }
    }

    private static JdbcDataSource dataSource() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:job_request_identity_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        return ds;
    }

    private static Flyway flyway(JdbcDataSource ds, String target) {
        var config = Flyway.configure()
                .dataSource(ds)
                .locations(MediaRuntimeMigrations.locations(MediaRuntimeMigrations.H2))
                .validateMigrationNaming(true);
        if (target != null) config = config.target(target);
        return config.load();
    }

    private static void insertLegacyJob(Connection connection, String jobId, String requestId, String principalId)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO media_processing_jobs
                    (tenant_id,job_id,request_id,principal_id,artifact_id,job_type,provider_id,status,created_at,
                     result_json,failure_code,version,expected_artifact_version,submission_digest,request_fingerprint)
                VALUES ('tenant-id',?,?,?,'artifact-id','VISION','provider-id','ACCEPTED',1700000000000,
                        '{}','',1,'','aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa',
                        'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa')
                """)) {
            insert.setString(1, jobId);
            insert.setString(2, requestId);
            insert.setString(3, principalId);
            insert.executeUpdate();
        }
    }

    private static void insertCanonicalRender(
            Connection connection, String jobId, String requestId, String principalId) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO media_processing_jobs
                    (tenant_id,job_id,request_id,principal_id,artifact_id,job_type,provider_id,status,created_at,
                     result_json,failure_code,version,expected_artifact_version,submission_digest,request_fingerprint,
                     canonical_target_operation_ref,canonical_target_operation_version,render_submission_snapshot,
                     request_identity_scope,request_identity_version,request_identity_principal_id)
                VALUES ('tenant-id',?,?,?,NULL,'RENDER',NULL,'ACCEPTED',1700000000000,'{}','',1,'',
                        'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
                        'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
                        'media.operation.action.submit-render',1,'{}','TENANT_PRINCIPAL',1,?)
                """)) {
            insert.setString(1, jobId);
            insert.setString(2, requestId);
            insert.setString(3, principalId);
            insert.setString(4, principalId);
            insert.executeUpdate();
        }
    }

    private static void insertCanonicalRenderBeforeUpgrade(
            Connection connection, String jobId, String requestId, String principalId) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO media_processing_jobs
                    (tenant_id,job_id,request_id,principal_id,artifact_id,job_type,provider_id,status,created_at,
                     result_json,failure_code,version,expected_artifact_version,submission_digest,request_fingerprint,
                     canonical_target_operation_ref,canonical_target_operation_version,render_submission_snapshot)
                VALUES ('tenant-id',?,?,?,NULL,'RENDER',NULL,'ACCEPTED',1700000000000,'{}','',1,'',
                        'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
                        'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
                        'media.operation.action.submit-render',1,'{}')
                """)) {
            insert.setString(1, jobId);
            insert.setString(2, requestId);
            insert.setString(3, principalId);
            insert.executeUpdate();
        }
    }

    private static void assertInsertFails(SqlAction action) {
        assertThatThrownBy(() -> action.run()).isInstanceOf(SQLException.class);
    }

    private static String value(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement(); var result = statement.executeQuery(sql)) {
            if (!result.next()) throw new SQLException("query returned no row");
            return result.getString(1);
        }
    }

    private static boolean columnExists(Connection connection, String columnName) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.columns WHERE UPPER(table_name)='MEDIA_PROCESSING_JOBS' "
                        + "AND UPPER(column_name)=UPPER(?)")) {
            query.setString(1, columnName);
            try (var result = query.executeQuery()) {
                result.next();
                return result.getLong(1) > 0;
            }
        }
    }

    private static boolean constraintExists(Connection connection, String constraintName) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.table_constraints "
                        + "WHERE UPPER(table_name)='MEDIA_PROCESSING_JOBS' AND UPPER(constraint_name)=UPPER(?)")) {
            query.setString(1, constraintName);
            try (var result = query.executeQuery()) {
                result.next();
                return result.getLong(1) > 0;
            }
        }
    }

    @FunctionalInterface
    private interface SqlAction { void run() throws SQLException; }
}
