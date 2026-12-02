package com.ghatana.media.provider.aws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaRecorderRenderContracts;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.CurrentRightsReadback;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.DecoderProbeEvidence;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.FinalizationEvidence;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RenderPurposeBinding;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.SourceRightsDecisionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobLease;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderPlanVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderProfileVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Adverse-case coverage for the canonical local-render terminal store boundary. */
class PostgresqlMediaRenderFinalizationTest {
    private static final String FINGERPRINT = "a".repeat(64);
    private static final String DIGEST = "b".repeat(64);
    private static final String SOURCE_DIGEST = "sha256:" + "c".repeat(64);
    private static final String SLOT = "final-playable-recording-v1";

    @Test
    void staleFenceCannotFinalizeOrChangeTheRunningJob() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            ProcessingJob accepted = renderJob("request-stale-" + UUID.randomUUID());
            RenderSubmissionSnapshot snapshot = snapshot(accepted.requestId());
            store.createRenderJob(accepted, FINGERPRINT, snapshot);
            JobLease lease = store.claim(accepted, "render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = running(accepted);
            var started = store.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);
            JobLease stale = new JobLease(lease.tenantId(), lease.jobId(), lease.ownerId(),
                    lease.fencingToken() + 1, lease.expiresAt());

            assertThatThrownBy(() -> store.commitRecorderRenderFinalOutcome(
                    started.running(), started.attempt(), stale,
                    evidence(started.attempt(), snapshot, "not-registered"), completedEvent(running)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("attempt fence");
            assertThat(store.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.RUNNING);
            assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> assertThat(attempt.finality()).isEqualTo(AttemptFinality.UNKNOWN));
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void probeEvidenceBoundToAnotherJobCannotFinalize() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            ProcessingJob accepted = renderJob("request-probe-join-" + UUID.randomUUID());
            RenderSubmissionSnapshot snapshot = snapshot(accepted.requestId());
            store.createRenderJob(accepted, FINGERPRINT, snapshot);
            JobLease lease = store.claim(accepted, "render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = running(accepted);
            var started = store.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);

            FinalizationEvidence validShape = evidence(started.attempt(), snapshot, "not-registered");
            DecoderProbeEvidence probe = validShape.decoderProbeEvidence();
            DecoderProbeEvidence crossJobProbe = new DecoderProbeEvidence(
                    probe.evidenceRef(), probe.requestId(), probe.requestFingerprint(), "another-job",
                    probe.attemptNumber(), probe.fencingToken(), probe.sourceSnapshotId(),
                    probe.sourceSnapshotDigest(), probe.exactSourceVersionRefs(), probe.resolvedPlanVersionRef(),
                    probe.renderProfileRef(), probe.renderProfileVersionRef(), probe.expectedOutputSlotRef(),
                    probe.artifactVersionRef(), probe.contentDigest(), true, true, probe.observedAt());
            FinalizationEvidence mismatched = new FinalizationEvidence(
                    validShape.artifactVersionRef(), validShape.contentDigest(), crossJobProbe,
                    validShape.currentRightsReadback());

            assertThatThrownBy(() -> store.commitRecorderRenderFinalOutcome(
                    started.running(), started.attempt(), lease, mismatched, completedEvent(running)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("joined to this render attempt");
            assertThat(store.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.RUNNING);
            assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> assertThat(attempt.finality()).isEqualTo(AttemptFinality.UNKNOWN));
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void absentExactArtifactCannotFinalizeAndLeavesNoOutputReceipt() throws Exception {
        HttpServer s3 = server();
        s3.start();
        Map<String, String> environment = environment(s3.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            ProcessingJob accepted = renderJob("request-artifact-" + UUID.randomUUID());
            RenderSubmissionSnapshot snapshot = snapshot(accepted.requestId());
            store.createRenderJob(accepted, FINGERPRINT, snapshot);
            JobLease lease = store.claim(accepted, "render-worker", Instant.now().plusSeconds(90));
            ProcessingJob running = running(accepted);
            var started = store.startRenderAttempt(accepted, running, lease, 1, FINGERPRINT, SLOT);

            assertThatThrownBy(() -> store.commitRecorderRenderFinalOutcome(
                    started.running(), started.attempt(), lease,
                    evidence(started.attempt(), snapshot, "missing-artifact"), completedEvent(running)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("artifact is absent");
            assertThat(store.find(accepted.tenantId(), accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.RUNNING);
            assertThat(store.findProcessingAttempt(accepted.tenantId(), accepted.jobId(), 1))
                    .hasValueSatisfying(attempt -> assertThat(attempt.finality()).isEqualTo(AttemptFinality.UNKNOWN));
            try (var connection = DriverManager.getConnection(environment.get("MEDIA_POSTGRES_JDBC_URL"), "sa", "");
                 var query = connection.prepareStatement(
                         "SELECT COUNT(*) FROM media_processing_attempt_outputs WHERE tenant_id=? AND job_id=?")) {
                query.setString(1, accepted.tenantId());
                query.setString(2, accepted.jobId());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isZero();
                }
            }
        } finally {
            s3.stop(0);
        }
    }

    @Test
    void currentRightsReadbackRejectsReorderedPerSourceOwnerDecisions() {
        Instant now = Instant.now();
        RenderSourceArtifactVersionRef sourceA = new RenderSourceArtifactVersionRef(
                "tenant-render", "artifact-a", "version-a");
        RenderSourceArtifactVersionRef sourceB = new RenderSourceArtifactVersionRef(
                "tenant-render", "artifact-b", "version-b");
        RenderPurposeBinding purpose = new RenderPurposeBinding("media.recording.render", "purpose-render");

        assertThatThrownBy(() -> new CurrentRightsReadback(
                MediaRecorderRenderContracts.CURRENT_RIGHTS_READBACK_VERSION,
                purpose, "request-render", FINGERPRINT, "job-render", 1, 1,
                "snapshot-render", SOURCE_DIGEST, List.of(sourceA, sourceB),
                List.of(
                        new SourceRightsDecisionRef("owner-authority", "decision-b", sourceB,
                                purpose.purpose(), now, now.plusSeconds(60), 3),
                        new SourceRightsDecisionRef("owner-authority", "decision-a", sourceA,
                                purpose.purpose(), now, now.plusSeconds(60), 2)),
                new RenderPlanVersionRef("tenant-render", "plan-render", SOURCE_DIGEST),
                "profile-render", "profile-version-render", SLOT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exact snapshot source order");
    }

    private static HttpServer server() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        return server;
    }

    private static ProcessingJob renderJob(String requestId) {
        return new ProcessingJob("job-render-" + UUID.randomUUID(), requestId,
                "tenant-render", "principal-render", null, JobType.RENDER, null, JobStatus.ACCEPTED,
                Instant.now(), null, null, Map.of(), "", 1, "", FINGERPRINT,
                RenderSubmissionSnapshot.OPERATION_REF, 1L);
    }

    private static ProcessingJob running(ProcessingJob accepted) {
        return new ProcessingJob(accepted.jobId(), accepted.requestId(), accepted.tenantId(),
                accepted.principalId(), null, JobType.RENDER, null, JobStatus.RUNNING,
                accepted.createdAt(), Instant.now(), null, Map.of(), "", accepted.version() + 1, "", FINGERPRINT,
                RenderSubmissionSnapshot.OPERATION_REF, 1L);
    }

    private static FinalizationEvidence evidence(
            ProcessingAttempt attempt, RenderSubmissionSnapshot snapshot, String artifactId) {
        Instant now = Instant.now();
        MediaArtifactVersionReference output = new MediaArtifactVersionReference(artifactId, "opaque-output-version-1");
        DecoderProbeEvidence probe = new DecoderProbeEvidence(
                "decoder-probe-ref", attempt.requestId(), FINGERPRINT, attempt.jobId(),
                attempt.attemptNumber(), attempt.fencingToken(),
                snapshot.sourceSnapshot().snapshotId(), snapshot.sourceSnapshot().snapshotDigest(),
                snapshot.sourceSnapshot().artifactVersionRefs(), snapshot.resolvedPlan(),
                snapshot.renderProfile().profileRef(), snapshot.renderProfile().profileVersionRef(),
                snapshot.outputSlotId(), output, DIGEST, true, true, now);
        var exactSourceRefs = snapshot.sourceSnapshot().artifactVersionRefs();
        SourceRightsDecisionRef sourceDecision = new SourceRightsDecisionRef(
                "source-rights-authority", "source-decision-1", exactSourceRefs.getFirst(),
                "media.recording.render", now, now.plusSeconds(60), 4);
        CurrentRightsReadback rights = new CurrentRightsReadback(
                MediaRecorderRenderContracts.CURRENT_RIGHTS_READBACK_VERSION,
                new RenderPurposeBinding("media.recording.render", "purpose-render"),
                attempt.requestId(), FINGERPRINT, attempt.jobId(),
                attempt.attemptNumber(), attempt.fencingToken(),
                snapshot.sourceSnapshot().snapshotId(), snapshot.sourceSnapshot().snapshotDigest(),
                exactSourceRefs, List.of(sourceDecision), snapshot.resolvedPlan(),
                snapshot.renderProfile().profileRef(), snapshot.renderProfile().profileVersionRef(),
                snapshot.outputSlotId());
        return new FinalizationEvidence(output, DIGEST, probe, rights);
    }

    private static MediaLifecycleEvent completedEvent(ProcessingJob running) {
        return new MediaLifecycleEvent("media:render-complete:" + running.jobId(), "media.job.completed",
                running.tenantId(), running.principalId(), running.requestId(), running.requestId(),
                "processing-job", running.jobId(), running.version() + 1, "INTERNAL", Instant.now(), Map.of());
    }

    private static RenderSubmissionSnapshot snapshot(String requestId) {
        return new RenderSubmissionSnapshot(
                RenderSubmissionSnapshot.VERSION, requestId, FINGERPRINT,
                RenderSubmissionSnapshot.OPERATION_REF, 1,
                new RenderPlanVersionRef("tenant-render", "plan-render", SOURCE_DIGEST),
                new RenderSourceSnapshot("snapshot-render",
                        List.of(new RenderSourceArtifactVersionRef("tenant-render", "artifact-source", "version-source")),
                        SOURCE_DIGEST, false, ""),
                Map.of("confirmationReceiptRef", "confirmation-render"),
                new RenderProfileVersionRef("profile-render", "1", "profile-version-render", SOURCE_DIGEST),
                List.of(Map.of("slotId", "input1"), Map.of("slotId", "input2")),
                List.of(), Map.of("purpose", "media.recording.render", "purposeRef", "purpose-render"), SLOT);
    }

    private static Map<String, String> environment(int s3Port) {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        environment.put("MEDIA_POSTGRES_JDBC_URL", "jdbc:h2:mem:render_finalization_"
                + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        environment.put("MEDIA_POSTGRES_USER", "sa");
        environment.put("MEDIA_POSTGRES_DRIVER", "org.h2.Driver");
        environment.put("MEDIA_S3_BUCKET", "media-render-finalization-test");
        environment.put("MEDIA_S3_ENDPOINT", "http://127.0.0.1:" + s3Port);
        environment.put("MEDIA_S3_REGION", "us-east-1");
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:RENDER_FINAL_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:RENDER_FINAL_SECRET");
        environment.put("RENDER_FINAL_ACCESS", "test-access");
        environment.put("RENDER_FINAL_SECRET", "test-secret");
        return environment;
    }
}
