package com.ghatana.media.launcher;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;
import com.ghatana.media.provider.aws.PostgresqlMediaJobStore;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleEventPublisher;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/** Child JVM that verifies cancellation replay using only persisted PostgreSQL state. */
public final class MediaRuntimePostgresqlCancellationIntentWorker {
    private static final tools.jackson.databind.ObjectMapper JSON = JsonMapper.builder().build();

    private MediaRuntimePostgresqlCancellationIntentWorker() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("marker, tenant, job, and cancel request IDs required");
        Path marker = Path.of(args[0]);
        String tenantId = args[1];
        String jobId = args[2];
        String cancellationRequestId = args[3];
        String requestIdentity = "submit-" + jobId;
        Path artifactRoot = Files.createDirectory(marker.getParent().resolve("artifacts"));
        var directPublications = new AtomicInteger();
        MediaLifecycleEventPublisher publisher = new MediaLifecycleEventPublisher() {
            @Override public String publisherId() { return "test-event-plane"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public void publish(MediaLifecycleEvent event) { directPublications.incrementAndGet(); }
        };

        var config = new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                Duration.ofSeconds(2), 1, "", "", true, false, artifactRoot);
        PostgresqlMediaJobStore jobs = new PostgresqlMediaJobStore();
        var runtime = new MediaRuntime(
                config, new LocalMediaRuntimeSupport.FileArtifactStore(artifactRoot), jobs,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(config.jobTimeout()), publisher,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()), List.of(), List.of());
        try {
            ProcessingJob accepted = new ProcessingJob(
                    jobId, requestIdentity, tenantId, "principal-cancel-runtime", "artifact-cancel-runtime",
                    JobType.VISION, "local", JobStatus.ACCEPTED, Instant.now(), null, null, Map.of(), "",
                    1L, "", "a".repeat(64));
            // Native intents must inherit the workspace persisted by the job owner.
            // A legacy unbound job must roll back both the request and its event.
            var unbound = new ProcessingJob(jobId + "-unbound", requestIdentity + "-unbound",
                    tenantId, accepted.principalId(), accepted.artifactId(), accepted.jobType(),
                    accepted.providerId(), JobStatus.ACCEPTED, accepted.createdAt(), null, null,
                    Map.of(), "", 1L, "", "b".repeat(64));
            jobs.create(unbound);
            try {
                runtime.requestJobCancellation(tenantId, unbound.principalId(), unbound.jobId(),
                        cancellationRequestId + "-unbound", 1L, "USER_REQUEST");
                throw new AssertionError("unbound cancellation wrote a native intent");
            } catch (IllegalStateException denied) {
                if (!(denied.getCause() instanceof java.sql.SQLException cause)
                        || !cause.getMessage().contains("persisted source-owner workspace attribution")) throw denied;
            }
            ProcessingJob unchanged = jobs.find(tenantId, unbound.jobId()).orElseThrow();
            if (unchanged.version() != 1 || !unchanged.result().isEmpty()) {
                throw new AssertionError("failed cancellation advanced an unbound job");
            }
            String workspaceId = "workspace-" + jobId;
            jobs.create(accepted, accepted.requestFingerprint(), workspaceId);

            var first = runtime.requestJobCancellation(
                    tenantId, accepted.principalId(), jobId, cancellationRequestId, 1L, "USER_REQUEST");
            var replay = runtime.requestJobCancellation(
                    tenantId, accepted.principalId(), jobId, cancellationRequestId, 1L, "USER_REQUEST");
            if (first.replayed() || !replay.replayed()
                    || first.state() != MediaRuntime.JobCancellationState.CANCEL_REQUESTED
                    || replay.state() != MediaRuntime.JobCancellationState.CANCEL_REQUESTED) {
                throw new AssertionError("same-key cancellation replay did not return the persisted request");
            }
            if (directPublications.get() != 0) {
                throw new AssertionError("cancellation request was published directly outside the native outbox");
            }
            ProcessingJob persisted = jobs.find(tenantId, jobId).orElseThrow();
            if (persisted.version() != 2L) throw new AssertionError("cancellation replay advanced job version");

            try (var connection = DriverManager.getConnection(
                         System.getenv("MEDIA_POSTGRES_JDBC_URL"), System.getenv("MEDIA_POSTGRES_USER"),
                         System.getenv("MEDIA_CANCEL_TEST_DB_PASSWORD"));
                 var query = connection.prepareStatement(
                         "SELECT payload_json,workspace_id,workspace_native_position FROM media_processing_lifecycle_outbox "
                                 + "WHERE tenant_id=? AND event_type='media.job.cancel_requested'")) {
                query.setString(1, tenantId);
                try (var rows = query.executeQuery()) {
                    if (!rows.next()) throw new AssertionError("native cancellation intent is missing");
                    if (!workspaceId.equals(rows.getString(2)) || rows.getLong(3) != 1L) {
                        throw new AssertionError("cancellation did not retain the job owner's first workspace position");
                    }
                    Map<String, Object> event = JSON.readValue(rows.getString(1), new TypeReference<>() { });
                    Map<?, ?> payload = (Map<?, ?>) event.get("payload");
                    if (!Set.of("jobId", "cancellationRequestId", "cancellationDisposition")
                            .equals(payload.keySet())) {
                        throw new AssertionError("native cancellation payload has unexpected fields: " + payload.keySet());
                    }
                    if (!jobId.equals(payload.get("jobId"))
                            || !cancellationRequestId.equals(payload.get("cancellationRequestId"))
                            || cancellationRequestId.equals(accepted.requestId())
                            || !"REQUESTED_NOT_FINAL".equals(payload.get("cancellationDisposition"))) {
                        throw new AssertionError("native cancellation payload does not use canonical request identity");
                    }
                    if (!"media.job.cancel_requested".equals(event.get("eventType"))
                            || !tenantId.equals(event.get("tenantId"))
                            || !accepted.principalId().equals(event.get("principalRef"))
                            || !(event.get("correlationId") instanceof String correlationId)
                            || correlationId.isBlank() || correlationId.equals(cancellationRequestId)
                            || !jobId.equals(event.get("aggregateId"))
                            || !"processing-job".equals(event.get("aggregateType"))
                            || ((Number) event.get("aggregateVersion")).longValue() != 2L) {
                        throw new AssertionError("native cancellation envelope does not match persisted reservation");
                    }
                    if (rows.next()) throw new AssertionError("same-key replay inserted a duplicate native intent");
                }
            }
            Files.writeString(marker, "NATIVE_CANCELLATION_REPLAY_PASS");
        } finally {
            runtime.close();
        }
    }
}
