package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Evidence;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.HumanConsentDisposition;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.SourceKind;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.RegisterRequest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** PostgreSQL fault scoped to the final publication transaction in an isolated recorder test database. */
final class MediaRecorderRollbackFixture implements AutoCloseable {
    private static final long COMPLETION_BARRIER = 64_117;
    private final Connection connection;
    private boolean faultInstalled;
    private boolean barrierHeld;

    MediaRecorderRollbackFixture(Map<String, String> environment) throws SQLException {
        String passwordKey = environment.get("MEDIA_POSTGRES_PASSWORD_REFERENCE").substring("secret:env:".length());
        connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"),
                environment.get("MEDIA_POSTGRES_USER"), environment.get(passwordKey));
    }

    void interruptCompletion() throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE FUNCTION recorder_fixture_fail_commit() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        RAISE EXCEPTION 'recorder fixture interrupts final publication' USING ERRCODE = '40001';
                    END;
                    $$""");
            statement.execute("""
                    CREATE TRIGGER recorder_fixture_fail_commit BEFORE INSERT ON media_processing_lifecycle_outbox
                    FOR EACH ROW WHEN (NEW.event_type = 'media.job.completed')
                    EXECUTE FUNCTION recorder_fixture_fail_commit()""");
            faultInstalled = true;
        }
    }

    void pauseCompletion() throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute("SELECT pg_advisory_lock(" + COMPLETION_BARRIER + ")");
            barrierHeld = true;
            statement.execute("""
                    CREATE FUNCTION recorder_fixture_fail_commit() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        PERFORM pg_advisory_xact_lock(%d);
                        RETURN NEW;
                    END;
                    $$""".formatted(COMPLETION_BARRIER));
            statement.execute("""
                    CREATE TRIGGER recorder_fixture_fail_commit BEFORE INSERT ON media_processing_lifecycle_outbox
                    FOR EACH ROW WHEN (NEW.event_type = 'media.job.completed')
                    EXECUTE FUNCTION recorder_fixture_fail_commit()""");
            faultInstalled = true;
        }
    }

    void awaitPausedCompletion() throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        try (var query = connection.prepareStatement("""
                SELECT count(*) FROM pg_locks WHERE locktype='advisory' AND NOT granted
                    AND classid=0 AND objid=? AND objsubid=1""")) {
            query.setLong(1, COMPLETION_BARRIER);
            while (System.nanoTime() < deadline) {
                try (var result = query.executeQuery()) {
                    if (result.next() && result.getLong(1) == 1) return;
                }
                Thread.sleep(40);
            }
        }
        throw new AssertionError("Recorder publication did not pause before its durable commit");
    }

    void releaseBarrier() throws SQLException {
        if (!barrierHeld) return;
        try (var statement = connection.createStatement()) {
            statement.execute("SELECT pg_advisory_unlock(" + COMPLETION_BARRIER + ")");
            barrierHeld = false;
        }
    }

    void registerSources(MediaArtifactStore artifacts, AuthenticatedPrincipal actor,
                         List<RenderSourceArtifactVersionRef> references) {
        try (var owner = sourceRightsOwner()) {
            for (var ref : references) {
                var artifact = artifacts.artifact(actor.tenantId(),
                        new MediaArtifactVersionReference(ref.artifactId(), ref.versionId())).orElseThrow();
                owner.register(new RegisterRequest(actor.tenantId(), actor.principalId(), ref.artifactId(),
                        ref.versionId(), artifact.sha256(), actor.principalId(), SourceKind.ORIGINAL_NONHUMAN,
                        HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "",
                        Set.of(RenderSubmissionSnapshot.OPERATION_REF), Set.of("media.recording.render"),
                        Set.of("local"), Set.of(ProviderDataRetention.NONE), "fixture-exact-render-source-clock",
                        "recorder-revocation-fixture", artifact.expiresAt(), "recorder-source-fixture-registration"), actor);
            }
        }
    }

    /** Materializes the explicit fixture policy decision for the owner transaction to independently verify. */
    synchronized void persistDecision(Evidence evidence) {
        try (var query = connection.prepareStatement("""
                INSERT INTO media_source_rights_decisions
                    (tenant_id,decision_id,artifact_id,source_version,principal_id,source_owner_id,operation,purpose,
                     provider_id,provider_version,processing_boundary,processing_region,provider_retention,
                     policy_decision_id,policy_version,revocation_epoch,decided_at,expires_at,revoked_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,NULL)
                """)) {
            query.setString(1, evidence.tenantId());
            query.setString(2, evidence.decisionId());
            query.setString(3, evidence.artifactId());
            query.setString(4, evidence.sourceVersionId());
            query.setString(5, evidence.principalId());
            query.setString(6, evidence.sourceOwnerId());
            query.setString(7, evidence.operation());
            query.setString(8, evidence.purpose());
            query.setString(9, evidence.providerId());
            query.setString(10, evidence.providerVersion());
            query.setString(11, evidence.processingBoundary().name());
            query.setString(12, evidence.processingRegion());
            query.setString(13, evidence.providerRetention().name());
            query.setString(14, evidence.policyDecisionId());
            query.setString(15, evidence.policyVersion());
            query.setLong(16, evidence.revocationEpoch());
            query.setLong(17, evidence.verifiedAt().toEpochMilli());
            query.setLong(18, evidence.expiresAt().toEpochMilli());
            assertThat(query.executeUpdate()).isOne();
        } catch (SQLException unavailable) {
            throw new IllegalStateException("fixture recorder policy decision could not be persisted", unavailable);
        }
    }

    void revokeExactSource(AuthenticatedPrincipal actor, RenderSourceArtifactVersionRef exact) {
        try (var owner = sourceRightsOwner()) {
            var revoked = owner.revoke(actor.tenantId(), exact.artifactId(), exact.versionId(),
                    actor, "recorder-publication-revocation").orElseThrow();
            assertThat(revoked.revoked()).isTrue();
            assertThat(revoked.revocationEpoch()).isOne();
        }
    }

    private static MediaSourceRightsAdministration sourceRightsOwner() {
        return ServiceLoader.load(MediaSourceRightsAdministration.class).stream()
                .filter(provider -> provider.type().getSimpleName().equals("PostgresqlMediaSourceRightsAdministration"))
                .findFirst().orElseThrow().get();
    }

    void permitCompletion() throws SQLException {
        releaseBarrier();
        if (!faultInstalled) return;
        try (var statement = connection.createStatement()) {
            statement.execute("DROP TRIGGER recorder_fixture_fail_commit ON media_processing_lifecycle_outbox");
            statement.execute("DROP FUNCTION recorder_fixture_fail_commit()");
            faultInstalled = false;
        }
    }

    long completedEvents(String tenant, String job) throws SQLException {
        return count("""
                SELECT count(*) FROM media_processing_lifecycle_outbox
                WHERE tenant_id = ? AND aggregate_id = ? AND event_type = 'media.job.completed'""", tenant, job);
    }

    long finalizedOutputs(String tenant, String job) throws SQLException {
        return count("""
                SELECT count(*) FROM media_processing_attempt_outputs WHERE tenant_id = ? AND job_id = ?""", tenant, job);
    }

    void requireNoUploadStarted(String tenant, String uploadId) throws SQLException {
        assertThat(count("""
                SELECT count(*) FROM media_processing_lifecycle_outbox
                WHERE tenant_id = ? AND aggregate_id = ? AND event_type = 'media.upload.started'""",
                tenant, uploadId)).as("private recorder upload start events").isZero();
    }

    void requireNoArtifactCompletion(MediaArtifact artifact) throws SQLException {
        assertThat(count("""
                SELECT count(*) FROM media_processing_lifecycle_outbox
                WHERE tenant_id = ? AND aggregate_id = ? AND event_type = 'media.artifact.completed'""",
                artifact.tenantId(), artifact.artifactId())).as("private recorder artifact completion events").isZero();
    }

    private long count(String sql, String tenant, String id) throws SQLException {
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, tenant);
            query.setString(2, id);
            try (var result = query.executeQuery()) {
                if (!result.next()) throw new SQLException("fixture count is unavailable");
                return result.getLong(1);
            }
        }
    }

    @Override public void close() throws SQLException {
        try {
            permitCompletion();
        } finally {
            connection.close();
        }
    }
}
