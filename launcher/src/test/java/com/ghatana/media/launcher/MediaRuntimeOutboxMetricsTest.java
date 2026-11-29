package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaLifecycleEventPublisher;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecyclePublicationOutcomeUnknownException;
import com.ghatana.media.runtime.MediaLifecycleOutboxSource;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Verifies that runtime scraping preserves measured and unsupported outbox query states. */
class MediaRuntimeOutboxMetricsTest {

    @Test
    void scrapeReportsMeasuredOutboxLeaseCountFromConfiguredSource() throws Exception {
        var root = Files.createTempDirectory("media-outbox-metrics-measured-");
        var source = new CountingOutboxSource(2, false);
        MediaRuntime runtime = runtime(root, source);
        try {
            String scrape = runtime.prometheusMetrics();

            assertThat(source.countCalls).hasValue(1);
            assertThat(scrape).contains(
                    "media_workflow_outbox_lease_overdue{contract_version=\"v1\",service=\"launcher\"} 2.0",
                    "media_workflow_outbox_aggregate_store_queries_supported"
                            + "{contract_version=\"v1\",service=\"launcher\"} 1.0",
                    "media_workflow_outbox_unknown{contract_version=\"v1\",service=\"launcher\"} 3.0",
                    "media_workflow_outbox_unknown_store_queries_supported"
                            + "{contract_version=\"v1\",service=\"launcher\"} 1.0",
                    "media_lifecycle_event_plane_bridge_status"
                            + "{contract_version=\"v1\",service=\"launcher\",status=\"disabled\"} 1.0");
        } finally {
            runtime.close();
        }
    }

    @Test
    void scrapeReportsUnknownOutboxLeaseCountWhenSourceDoesNotSupportQuery() throws Exception {
        var root = Files.createTempDirectory("media-outbox-metrics-unsupported-");
        var source = new CountingOutboxSource(0, true);
        MediaRuntime runtime = runtime(root, source);
        try {
            String scrape = runtime.prometheusMetrics();

            assertThat(source.countCalls).hasValue(1);
            assertThat(scrape).contains(
                    "media_workflow_outbox_lease_overdue{contract_version=\"v1\",service=\"launcher\"} NaN",
                    "media_workflow_outbox_aggregate_store_queries_supported"
                            + "{contract_version=\"v1\",service=\"launcher\"} 0.0",
                    "media_workflow_outbox_unknown{contract_version=\"v1\",service=\"launcher\"} NaN",
                    "media_workflow_outbox_unknown_store_queries_supported"
                            + "{contract_version=\"v1\",service=\"launcher\"} 0.0");
        } finally {
            runtime.close();
        }
    }

    @Test
    void failedRefreshInvalidatesPreviouslyMeasuredJobAndOutboxCounts() throws Exception {
        var root = Files.createTempDirectory("media-aggregate-metrics-refresh-failure-");
        var delegate = new LocalMediaRuntimeSupport.JobStore(false);
        var failJobCounts = new java.util.concurrent.atomic.AtomicBoolean();
        MediaJobStore jobs = (MediaJobStore) Proxy.newProxyInstance(
                MediaJobStore.class.getClassLoader(), new Class<?>[] {MediaJobStore.class},
                (proxy, method, args) -> {
                    if ("countByStatus".equals(method.getName())) {
                        if (failJobCounts.get()) throw new IllegalStateException("fixture read failure");
                        JobStatus status = (JobStatus) args[0];
                        return status == JobStatus.ACCEPTED ? 4L
                                : status == JobStatus.OUTCOME_UNKNOWN ? 3L : 0L;
                    }
                    if ("countOverdueLeases".equals(method.getName())) {
                        if (failJobCounts.get()) throw new IllegalStateException("fixture read failure");
                        return 2L;
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException wrapped) {
                        throw wrapped.getCause();
                    }
                });
        var source = new CountingOutboxSource(5, false);
        MediaRuntime runtime = runtime(root, jobs, source);
        try {
            String measured = runtime.prometheusMetrics();
            assertThat(measured).contains(
                    "media_workflow_queue_depth{contract_version=\"v1\",service=\"launcher\"} 4.0",
                    "media_workflow_unknown_backlog{contract_version=\"v1\",service=\"launcher\"} 3.0",
                    "media_workflow_lease_overdue{contract_version=\"v1\",service=\"launcher\"} 2.0",
                    "media_workflow_aggregate_store_queries_supported"
                            + "{contract_version=\"v1\",service=\"launcher\"} 1.0",
                    "media_workflow_outbox_lease_overdue{contract_version=\"v1\",service=\"launcher\"} 5.0",
                    "media_workflow_outbox_aggregate_store_queries_supported"
                            + "{contract_version=\"v1\",service=\"launcher\"} 1.0",
                    "media_workflow_outbox_unknown{contract_version=\"v1\",service=\"launcher\"} 3.0",
                    "media_workflow_outbox_unknown_store_queries_supported"
                            + "{contract_version=\"v1\",service=\"launcher\"} 1.0");

            failJobCounts.set(true);
            source.fail.set(true);
            String failed = runtime.prometheusMetrics();
            assertThat(failed).contains(
                    "media_workflow_queue_depth{contract_version=\"v1\",service=\"launcher\"} NaN",
                    "media_workflow_unknown_backlog{contract_version=\"v1\",service=\"launcher\"} NaN",
                    "media_workflow_lease_overdue{contract_version=\"v1\",service=\"launcher\"} NaN",
                    "media_workflow_aggregate_store_queries_supported"
                            + "{contract_version=\"v1\",service=\"launcher\"} 0.0",
                    "media_workflow_outbox_lease_overdue{contract_version=\"v1\",service=\"launcher\"} NaN",
                    "media_workflow_outbox_aggregate_store_queries_supported"
                            + "{contract_version=\"v1\",service=\"launcher\"} 0.0",
                    "media_workflow_outbox_unknown{contract_version=\"v1\",service=\"launcher\"} NaN",
                    "media_workflow_outbox_unknown_store_queries_supported"
                            + "{contract_version=\"v1\",service=\"launcher\"} 0.0");
        } finally {
            runtime.close();
        }
    }

    @Test
    void scrapeTracksOptionalBridgeStatesWithoutChangingCoreReadiness() throws Exception {
        var disabledRoot = Files.createTempDirectory("media-bridge-metrics-disabled-");
        MediaRuntime disabled = bridgeRuntime(disabledRoot, MediaLifecyclePublisher.disabled());
        try {
            assertThat(disabled.ready()).isTrue();
            assertBridgeStatus(disabled.prometheusMetrics(), "disabled");
        } finally {
            disabled.close();
        }

        var missingRoot = Files.createTempDirectory("media-bridge-metrics-missing-");
        MediaRuntime missing = bridgeRuntime(missingRoot, MediaLifecyclePublisher.compose(
                Map.of("MEDIA_EVENT_PLANE_ENABLED", "true"), true));
        try {
            assertThat(missing.ready()).isTrue();
            assertBridgeStatus(missing.prometheusMetrics(), "not_configured");
        } finally {
            missing.close();
        }

        var notAdmittedRoot = Files.createTempDirectory("media-bridge-metrics-not-admitted-");
        MediaRuntime notAdmitted = bridgeRuntime(notAdmittedRoot, MediaLifecyclePublisher.compose(
                bridgeEnvironment(Map.of("MEDIA_EVENT_PLANE_URL", "http://127.0.0.1:8099")), true));
        try {
            assertThat(notAdmitted.ready()).isTrue();
            assertBridgeStatus(notAdmitted.prometheusMetrics(), "not_admitted");
        } finally {
            notAdmitted.close();
        }

        var readyRoot = Files.createTempDirectory("media-bridge-metrics-ready-");
        MediaLifecyclePublisher publisher = MediaLifecyclePublisher.compose(
                bridgeEnvironment(Map.of("MEDIA_EVENT_PLANE_URL", "http://127.0.0.1:1")), false);
        MediaRuntime ready = bridgeRuntime(readyRoot, publisher);
        try {
            assertThat(ready.ready()).isTrue();
            assertBridgeStatus(ready.prometheusMetrics(), "ready");
            assertThatThrownBy(() -> publisher.publish(new MediaLifecycleEvent(
                    "media:media.job.completed:job-bridge:1", "media.job.completed",
                    "tenant-a", "principal-a", "correlation-a", "request-a", "job", "job-bridge", 1,
                    "INTERNAL", Instant.now(), Map.of("artifactId", "artifact-a", "status", "COMPLETED"))))
                    .isInstanceOf(MediaLifecyclePublicationOutcomeUnknownException.class);
            assertBridgeStatus(ready.prometheusMetrics(), "degraded");
            assertThat(ready.ready()).isTrue();
        } finally {
            ready.close();
        }
    }

    private static MediaRuntime runtime(
            java.nio.file.Path root, MediaLifecycleOutboxSource source) {
        return runtime(root, new LocalMediaRuntimeSupport.JobStore(false), source);
    }

    private static MediaRuntime runtime(
            java.nio.file.Path root, MediaJobStore jobs, MediaLifecycleOutboxSource source) {
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                jobs,
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)),
                MediaLifecyclePublisher.disabled(),
                List.of(),
                List.of(),
                List.of(source));
    }

    private static MediaRuntime bridgeRuntime(
            java.nio.file.Path root, MediaLifecycleEventPublisher publisher) {
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(false),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)),
                publisher,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()),
                List.of());
    }

    private static void assertBridgeStatus(String scrape, String status) {
        assertThat(scrape).contains("media_lifecycle_event_plane_bridge_status"
                + "{contract_version=\"v1\",service=\"launcher\",status=\"" + status + "\"} 1.0");
    }

    private static Map<String, String> bridgeEnvironment(Map<String, String> additions) {
        java.util.HashMap<String, String> environment = new java.util.HashMap<>(Map.of(
                "MEDIA_PROFILE", "dev",
                "MEDIA_DEV_IDENTITY_ENABLED", "true",
                "MEDIA_EVENT_PLANE_ENABLED", "true",
                "MEDIA_EVENT_PLANE_TOKEN_REFERENCE", "secret:env:MEDIA_EVENT_PLANE_TOKEN",
                "MEDIA_EVENT_PLANE_TOKEN", "dev-event-plane-token",
                "MEDIA_EVENT_PLANE_READ_TOKEN_REFERENCE", "secret:env:MEDIA_EVENT_PLANE_READ_TOKEN",
                "MEDIA_EVENT_PLANE_READ_TOKEN", "dev-event-plane-read-token"));
        environment.putAll(additions);
        return Map.copyOf(environment);
    }

    private static final class CountingOutboxSource implements MediaLifecycleOutboxSource {
        private final long overdue;
        private final boolean unsupported;
        private final AtomicInteger countCalls = new AtomicInteger();
        private final java.util.concurrent.atomic.AtomicBoolean fail = new java.util.concurrent.atomic.AtomicBoolean();

        private CountingOutboxSource(long overdue, boolean unsupported) {
            this.overdue = overdue;
            this.unsupported = unsupported;
        }

        @Override
        public int publishConfirmed(MediaLifecycleEventPublisher publisher, int limit) {
            return 0;
        }

        @Override
        public long countOverdueClaims(Instant now) {
            countCalls.incrementAndGet();
            if (fail.get()) throw new IllegalStateException("fixture read failure");
            if (unsupported) {
                throw new UnsupportedOperationException("fixture source does not support aggregate queries");
            }
            return overdue;
        }

        @Override
        public long countUnknownOutcomes() {
            if (fail.get()) throw new IllegalStateException("fixture read failure");
            if (unsupported) throw new UnsupportedOperationException("fixture source does not support aggregate queries");
            return 3;
        }
    }
}
