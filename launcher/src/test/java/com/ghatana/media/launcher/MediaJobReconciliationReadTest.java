package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.CancellationOutcome;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobListSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobListUnavailableException;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/** Verifies exact request identity matching on the tenant/principal-scoped job read path. */
class MediaJobReconciliationReadTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void exactRequestIdMatchesAndDifferentRequestIdFailsClosed() {
        ProcessingJob unknown = new ProcessingJob(
                "job-1", "request-1", "tenant-a", "principal-a", "artifact-1", JobType.VISION,
                "provider-1", JobStatus.OUTCOME_UNKNOWN, Instant.EPOCH, Instant.EPOCH, Instant.EPOCH,
                Map.of("providerOutcome", "UNKNOWN"), "PROCESSING_OUTCOME_UNKNOWN", 3);

        assertThat(MediaHttpHandler.matchesRequestIdentity(unknown, "request-1")).isTrue();
        assertThat(MediaHttpHandler.matchesRequestIdentity(unknown, "request-2")).isFalse();
        assertThat(MediaHttpHandler.matchesRequestIdentity(unknown, null)).isTrue();
    }

    @Test
    void jobReadReturnsUnknownOnlyForExactRequestIdAndNeverDispatchesWork() throws Exception {
        var root = Files.createTempDirectory("media-reconciliation-read-");
        var jobs = Mockito.spy(new LocalMediaRuntimeSupport.JobStore());
        var providerCalls = new AtomicInteger();
        jobs.create(new ProcessingJob(
                "job-1", "request-1", "tenant-a", "principal-a", "artifact-1", JobType.VISION,
                "provider-1", JobStatus.OUTCOME_UNKNOWN, Instant.EPOCH, Instant.EPOCH, Instant.EPOCH,
                Map.of("providerOutcome", "UNKNOWN"), "PROCESSING_OUTCOME_UNKNOWN", 3));
        jobs.create(new ProcessingJob(
                "job%2F1", "request-encoded", "tenant-a", "principal-a", "artifact-1", JobType.VISION,
                "provider-1", JobStatus.OUTCOME_UNKNOWN, Instant.EPOCH, Instant.EPOCH, Instant.EPOCH,
                Map.of("providerOutcome", "UNKNOWN"), "PROCESSING_OUTCOME_UNKNOWN", 3));
        jobs.create(new ProcessingJob(
                "job-plus", "request+exact", "tenant-a", "principal-a", "artifact-1", JobType.VISION,
                "provider-1", JobStatus.OUTCOME_UNKNOWN, Instant.EPOCH, Instant.EPOCH, Instant.EPOCH,
                Map.of("providerOutcome", "UNKNOWN"), "PROCESSING_OUTCOME_UNKNOWN", 3));
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                jobs,
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                List.of(processingProvider(providerCalls)),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime);

            ExchangeResult matching = request(handler, "/api/v1/jobs/job-1?requestId=request-1");
            assertThat(matching.status()).isEqualTo(200);
            assertThat(matching.body()).contains("OUTCOME_UNKNOWN", "PROCESSING_OUTCOME_UNKNOWN");

            // A percent-encoded percent sequence is decoded once as the literal identifier
            // "job%2F1"; it must not become a slash through a second decode pass.
            ExchangeResult encodedIdentifier = request(
                    handler, "/api/v1/jobs/job%252F1?requestId=request-encoded");
            assertThat(encodedIdentifier.status()).isEqualTo(200);
            assertThat(encodedIdentifier.body()).contains("request-encoded");

            // In a URI query a raw '+' is part of the exact request ID, not a space
            // as it would be under application/x-www-form-urlencoded decoding.
            ExchangeResult plusRequestId = request(handler, "/api/v1/jobs/job-plus?requestId=request+exact");
            assertThat(plusRequestId.status()).isEqualTo(200);
            assertThat(plusRequestId.body()).contains("request+exact");

            ExchangeResult encodedPlusRequestId = request(
                    handler, "/api/v1/jobs/job-plus?requestId=request%2Bexact");
            assertThat(encodedPlusRequestId.status()).isEqualTo(200);
            assertThat(encodedPlusRequestId.body()).contains("request+exact");

            // Invalid percent-encoded UTF-8 must not be silently replaced with U+FFFD,
            // which would make a malformed wire identity indistinguishable from a real one.
            for (String malformed : List.of("%FF", "%C3")) {
                ExchangeResult invalidUtf8 = request(
                        handler, "/api/v1/jobs/job-1?requestId=" + malformed);
                assertThat(invalidUtf8.status()).as("requestId=%s", malformed).isEqualTo(400);
                assertThat(invalidUtf8.body()).contains("INVALID_REQUEST");
            }

            ExchangeResult untrustedHeaders = request(
                    handler, "/api/v1/jobs/job-1?requestId=request-1", null, false);
            assertThat(untrustedHeaders.status()).isEqualTo(401);
            assertThat(untrustedHeaders.body()).contains("UNAUTHENTICATED")
                    .doesNotContain("job-1", "request-1");

            ExchangeResult mismatching = request(handler, "/api/v1/jobs/job-1?requestId=request-2");
            assertThat(mismatching.status()).isEqualTo(404);
            assertThat(mismatching.body()).contains("JOB_NOT_FOUND");

            ExchangeResult duplicate = request(
                    handler, "/api/v1/jobs/job-1?requestId=request-1&requestId=request-1");
            assertThat(duplicate.status()).isEqualTo(400);

            Mockito.clearInvocations(jobs);
            ExchangeResult unsupportedOnly = request(handler, "/api/v1/jobs/job-1?cursor=x");
            ExchangeResult unsupportedMixed = request(
                    handler, "/api/v1/jobs/job-1?requestId=request-1&cursor=x");
            assertThat(unsupportedOnly.status()).isEqualTo(400);
            assertThat(unsupportedOnly.body()).contains("INVALID_REQUEST");
            assertThat(unsupportedMixed.status()).isEqualTo(400);
            assertThat(unsupportedMixed.body()).contains("INVALID_REQUEST");
            Mockito.verify(jobs, Mockito.never()).find(Mockito.anyString(), Mockito.anyString());
            assertThat(providerCalls).hasValue(0);

            ExchangeResult scrape = request(handler, "/metrics", "text/plain; version=0.0.4");
            assertThat(scrape.status()).isEqualTo(200);
            assertThat(scrape.contentType()).startsWith("text/plain; version=0.0.4");
            assertThat(scrape.body()).contains(
                    "media_workflow_events_total",
                    "event=\"unknown\"",
                    "media_workflow_unknown_backlog",
                    "service=\"launcher\"");
            assertThat(scrape.body()).doesNotContain("tenant-a", "job-1", "request-1", "provider-1");
            ExchangeResult openMetrics = request(handler, "/metrics", "application/openmetrics-text; version=1.0.0");
            assertThat(openMetrics.status()).isEqualTo(200);
            assertThat(openMetrics.contentType()).startsWith("application/openmetrics-text; version=1.0.0");
            assertThat(openMetrics.body()).contains(
                    "media_workflow_events_total",
                    "event=\"unknown\"",
                    "# EOF");
            assertThat(openMetrics.body()).doesNotContain("tenant-a", "job-1", "request-1", "provider-1");
            ExchangeResult refusedOpenMetrics = request(
                    handler, "/metrics", "application/openmetrics-text;q=0, text/plain");
            assertThat(refusedOpenMetrics.contentType()).startsWith("text/plain; version=0.0.4");
            assertThat(refusedOpenMetrics.body()).doesNotContain("# EOF");
            ExchangeResult preferredOpenMetrics = request(
                    handler, "/metrics", "application/openmetrics-text;q=0.9, text/plain;q=0.5");
            assertThat(preferredOpenMetrics.contentType()).startsWith("application/openmetrics-text; version=1.0.0");
            ExchangeResult preferredPrometheus = request(
                    handler, "/metrics", "application/openmetrics-text;q=0.2, text/plain;q=0.8");
            assertThat(preferredPrometheus.contentType()).startsWith("text/plain; version=0.0.4");
            ExchangeResult tiedMetrics = request(
                    handler, "/metrics", "text/plain;q=0.7, application/openmetrics-text;q=0.7");
            assertThat(tiedMetrics.contentType()).startsWith("application/openmetrics-text; version=1.0.0");
            ExchangeResult noAcceptedMetrics = request(
                    handler, "/metrics", "application/openmetrics-text;q=0, text/plain;q=0");
            assertThat(noAcceptedMetrics.contentType()).isEqualTo("application/json");
            ExchangeResult invalidQuality = request(
                    handler, "/metrics", "application/openmetrics-text;q=1.1, text/plain;q=0");
            assertThat(invalidQuality.contentType()).isEqualTo("application/json");
            ExchangeResult legacyMetrics = request(handler, "/metrics");
            assertThat(legacyMetrics.contentType()).isEqualTo("application/json");
            assertThat(legacyMetrics.body()).contains("\"service\":\"media\"");
        } finally {
            runtime.close();
        }
    }

    @Test
    void listLimitRejectsDuplicateAndOutOfSchemaValuesWithoutChangingQueryMeaning() throws Exception {
        var root = Files.createTempDirectory("media-http-list-limit-");
        var jobs = Mockito.spy(new LocalMediaRuntimeSupport.JobStore());
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                jobs,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(processingProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime);
            for (String invalid : List.of(
                    "/api/v1/jobs?limit=0",
                    "/api/v1/jobs?limit=1001",
                    "/api/v1/jobs?limit=1&limit=2",
                    "/api/v1/jobs?limit=",
                    "/api/v1/jobs?limit=1&",
                    "/api/v1/jobs?status=COMPLETED",
                    "/api/v1/jobs?page=2",
                    "/api/v1/jobs?limit=1&status=COMPLETED")) {
                ExchangeResult response = request(handler, invalid);
                assertThat(response.status()).as("query %s", invalid).isEqualTo(400);
                assertThat(response.body()).contains("INVALID_REQUEST");
            }
            Mockito.verify(jobs, Mockito.never())
                    .listSnapshot(Mockito.anyString(), Mockito.anyString(), Mockito.anyInt());
            assertThat(request(handler, "/api/v1/jobs?limit=1").status()).isEqualTo(200);
        } finally {
            runtime.close();
        }
    }

    @Test
    void jobListScopesBeforeLimitAndReturnsStoreSnapshotMetadata() throws Exception {
        var root = Files.createTempDirectory("media-job-list-snapshot-");
        var jobs = new LocalMediaRuntimeSupport.JobStore();
        jobs.create(new ProcessingJob(
                "foreign-latest", "request-foreign", "tenant-a", "principal-b", "artifact-1", JobType.VISION,
                "provider-1", JobStatus.ACCEPTED, Instant.EPOCH.plusSeconds(3), null, null, Map.of(), "", 1));
        jobs.create(new ProcessingJob(
                "owned-latest", "request-owned-latest", "tenant-a", "principal-a", "artifact-1", JobType.VISION,
                "provider-1", JobStatus.OUTCOME_UNKNOWN, Instant.EPOCH.plusSeconds(2), null, null, Map.of(), "", 2));
        jobs.create(new ProcessingJob(
                "owned-older", "request-owned-older", "tenant-a", "principal-a", "artifact-1", JobType.VISION,
                "provider-1", JobStatus.ACCEPTED, Instant.EPOCH.plusSeconds(1), null, null, Map.of(), "", 1));
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root), jobs,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(processingProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            ExchangeResult response = request(new MediaHttpHandler(runtime), "/api/v1/jobs?limit=1");
            assertThat(response.status()).isEqualTo(200);
            assertThat(response.body()).contains("\"jobId\":\"owned-latest\"", "\"readVersion\":\"",
                    "\"observedAt\":\"")
                    .contains("\"requestId\":\"request-owned-latest\"", "\"principalId\":\"principal-a\"")
                    .contains("\"status\":\"OUTCOME_UNKNOWN\"")
                    .doesNotContain("foreign-latest", "owned-older");
        } finally {
            runtime.close();
        }
    }

    @Test
    void emptyJobListReturnsStoreSnapshotMetadata() throws Exception {
        var root = Files.createTempDirectory("media-job-list-empty-snapshot-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(processingProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            ExchangeResult response = request(new MediaHttpHandler(runtime), "/api/v1/jobs");

            assertThat(response.status()).isEqualTo(200);
            var result = JSON.readTree(response.body());
            assertThat(result.path("jobs").isArray()).isTrue();
            assertThat(result.path("jobs").size()).isZero();
            assertThat(result.path("readVersion").asString()).isNotBlank();
            assertThat(result.path("observedAt").asString()).isNotBlank();
        } finally {
            runtime.close();
        }
    }

    @Test
    void unknownOrUnavailableJobListSnapshotNeverReturnsPartialJobs() throws Exception {
        for (boolean unavailable : List.of(false, true)) {
            var root = Files.createTempDirectory("media-job-list-unknown-");
            var jobs = Mockito.spy(new LocalMediaRuntimeSupport.JobStore());
            jobs.create(new ProcessingJob(
                    "job-hidden-on-unknown", "request-unknown", "tenant-a", "principal-a", "artifact-1",
                    JobType.VISION, "provider-1", JobStatus.ACCEPTED, Instant.EPOCH, null, null,
                    Map.of(), "", 1));
            if (unavailable) {
                Mockito.doThrow(new MediaJobListUnavailableException("fixture unavailable", new IllegalStateException()))
                        .when(jobs).listSnapshot("tenant-a", "principal-a", 100);
            } else {
                Mockito.doReturn(JobListSnapshot.unknown())
                        .when(jobs).listSnapshot("tenant-a", "principal-a", 100);
            }
            var runtime = new MediaRuntime(
                    new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                            Duration.ofSeconds(2), 2, "", "", true, false, root),
                    new LocalMediaRuntimeSupport.FileArtifactStore(root), jobs,
                    new LocalMediaRuntimeSupport.StreamStore(), null,
                    List.of(processingProvider(new AtomicInteger())),
                    List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
            try {
                ExchangeResult response = request(new MediaHttpHandler(runtime), "/api/v1/jobs");
                assertThat(response.status()).isEqualTo(503);
                assertThat(response.body()).contains(unavailable ? "UNAVAILABLE" : "UNKNOWN_OBSERVATION")
                        .doesNotContain("job-hidden-on-unknown", "\"jobs\"");
            } finally {
                runtime.close();
            }
        }
    }

    @Test
    void restartPreservesUnknownProviderFinalityAndDoesNotDispatchAgain() throws Exception {
        var root = Files.createTempDirectory("media-restart-reconciliation-");
        var jobs = new LocalMediaRuntimeSupport.JobStore();
        var providerCalls = new AtomicInteger();
        jobs.create(new ProcessingJob(
                "job-restart", "request-restart", "tenant-a", "principal-a", "artifact-1", JobType.VISION,
                "provider-1", JobStatus.RUNNING, Instant.EPOCH, Instant.EPOCH, null,
                Map.of(), "", 2));
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                jobs,
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                List.of(processingProvider(providerCalls)),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            ProcessingJob reconciled = runtime.job("tenant-a", "principal-a", "job-restart").orElseThrow();
            assertThat(reconciled.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(reconciled.failureCode()).isEqualTo("PROCESSING_OUTCOME_UNKNOWN");
            assertThat(reconciled.result()).containsEntry("providerOutcome", "UNKNOWN");
            assertThat(providerCalls).hasValue(0);
        } finally {
            runtime.close();
        }
    }

    @Test
    void jobReadsExposeLogicalStatusWithoutConflatingDurableStates() throws Exception {
        var root = Files.createTempDirectory("media-logical-status-read-");
        var jobs = new LocalMediaRuntimeSupport.JobStore();
        jobs.create(new ProcessingJob(
                "job-unknown", "request-u", "tenant-a", "principal-a", "artifact-1", JobType.VISION,
                "provider-1", JobStatus.OUTCOME_UNKNOWN, Instant.EPOCH, Instant.EPOCH, Instant.EPOCH,
                Map.of("providerOutcome", "UNKNOWN"), "PROCESSING_OUTCOME_UNKNOWN", 3));
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                jobs,
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                List.of(processingProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime);
            // Created after the startup reconciliation pass so the durable ACCEPTED state is
            // observed live rather than reconciled to FAILED as a restart orphan.
            jobs.create(new ProcessingJob(
                    "job-queued", "request-q", "tenant-a", "principal-a", "artifact-1", JobType.VISION,
                    "provider-1", JobStatus.ACCEPTED, Instant.EPOCH, null, null, Map.of(), "", 1));

            ExchangeResult queued = request(handler, "/api/v1/jobs/job-queued");
            assertThat(queued.status()).isEqualTo(200);
            assertThat(queued.body()).contains("\"status\":\"ACCEPTED\"");
            assertThat(queued.body()).contains("\"logicalStatus\":\"QUEUED\"");

            ExchangeResult unknown = request(handler, "/api/v1/jobs/job-unknown");
            assertThat(unknown.status()).isEqualTo(200);
            assertThat(unknown.body()).contains("\"status\":\"OUTCOME_UNKNOWN\"");
            assertThat(unknown.body()).contains("\"logicalStatus\":\"OUTCOME_UNKNOWN\"");
            // No reconciliation evidence was durably recorded, so the read must not claim
            // RECONCILING, and no retry authority exists to claim RETRY_PENDING.
            assertThat(unknown.body()).doesNotContain("RECONCILING", "RETRY_PENDING");

            ExchangeResult list = request(handler, "/api/v1/jobs");
            assertThat(list.status()).isEqualTo(200);
            assertThat(list.body()).contains("\"logicalStatus\":\"QUEUED\"");
        } finally {
            runtime.close();
        }
    }

    @Test
    void priorWireReaderToleratesAdditiveLogicalStatusField() throws Exception {
        var root = Files.createTempDirectory("media-prior-wire-");
        var jobs = new LocalMediaRuntimeSupport.JobStore();
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                jobs,
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                List.of(processingProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            jobs.create(new ProcessingJob(
                    "job-wire", "request-wire", "tenant-a", "principal-a", "artifact-1", JobType.VISION,
                    "provider-1", JobStatus.COMPLETED, Instant.EPOCH, Instant.EPOCH, Instant.EPOCH,
                    Map.of("providerOutcome", "SUCCEEDED"), "", 4));
            MediaHttpHandler handler = new MediaHttpHandler(runtime);
            ExchangeResult read = request(handler, "/api/v1/jobs/job-wire");
            assertThat(read.status()).isEqualTo(200);
            assertThat(read.body()).contains("\"logicalStatus\":\"COMPLETED\"");

            // A prior-version reader tolerant of unknown fields still parses the view as the
            // pre-projection ProcessingJob payload: every former field name and value survives.
            tools.jackson.databind.ObjectMapper tolerant = tools.jackson.databind.json.JsonMapper
                    .builder()
                    .addModules(tools.jackson.databind.cfg.MapperBuilder.findModules())
                    .configure(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                    .build();
            ProcessingJob prior = tolerant.readValue(read.body(), ProcessingJob.class);
            assertThat(prior.jobId()).isEqualTo("job-wire");
            assertThat(prior.requestId()).isEqualTo("request-wire");
            assertThat(prior.tenantId()).isEqualTo("tenant-a");
            assertThat(prior.principalId()).isEqualTo("principal-a");
            assertThat(prior.artifactId()).isEqualTo("artifact-1");
            assertThat(prior.jobType()).isEqualTo(JobType.VISION);
            assertThat(prior.providerId()).isEqualTo("provider-1");
            assertThat(prior.status()).isEqualTo(JobStatus.COMPLETED);
            assertThat(prior.result()).containsEntry("providerOutcome", "SUCCEEDED");
            assertThat(prior.version()).isEqualTo(4);
        } finally {
            runtime.close();
        }
    }

    @Test
    void jobReadReturnsTypedNotFoundForMismatchedStoreIdentity() throws Exception {
        var root = Files.createTempDirectory("media-job-read-identity-mismatch-");
        var jobs = Mockito.spy(new LocalMediaRuntimeSupport.JobStore());
        var providerCalls = new AtomicInteger();
        jobs.create(new ProcessingJob(
                "foreign-principal-job", "request-foreign", "tenant-a", "principal-b", "artifact-secret",
                JobType.VISION, "provider-secret", JobStatus.OUTCOME_UNKNOWN,
                Instant.EPOCH, Instant.EPOCH, Instant.EPOCH,
                Map.of("providerOutcome", "UNKNOWN"), "PROCESSING_OUTCOME_UNKNOWN", 3));
        Mockito.doReturn(java.util.Optional.of(new ProcessingJob(
                "tenant-mismatch-job", "request-tenant-secret", "tenant-b", "principal-a", "artifact-secret",
                JobType.VISION, "provider-secret", JobStatus.OUTCOME_UNKNOWN,
                Instant.EPOCH, Instant.EPOCH, Instant.EPOCH,
                Map.of("providerOutcome", "UNKNOWN"), "PROCESSING_OUTCOME_UNKNOWN", 3)))
                .when(jobs).find("tenant-a", "tenant-mismatch-job");
        Mockito.doReturn(java.util.Optional.of(new ProcessingJob(
                "different-job-id", "request-id-secret", "tenant-a", "principal-a", "artifact-secret",
                JobType.VISION, "provider-secret", JobStatus.OUTCOME_UNKNOWN,
                Instant.EPOCH, Instant.EPOCH, Instant.EPOCH,
                Map.of("providerOutcome", "UNKNOWN"), "PROCESSING_OUTCOME_UNKNOWN", 3)))
                .when(jobs).find("tenant-a", "requested-job-id");

        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root), jobs,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(processingProvider(providerCalls)),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime);
            for (String requestedJobId : List.of(
                    "foreign-principal-job", "tenant-mismatch-job", "requested-job-id")) {
                ExchangeResult response = request(handler, "/api/v1/jobs/" + requestedJobId);
                assertThat(response.status()).as(requestedJobId + ": " + response.body()).isEqualTo(404);
                assertThat(response.body()).contains("JOB_NOT_FOUND")
                        .doesNotContain("request-foreign", "request-tenant-secret", "request-id-secret",
                                "artifact-secret", "provider-secret", "different-job-id", "tenant-b", "principal-b");
            }
            assertThat(providerCalls).hasValue(0);
        } finally {
            runtime.close();
        }
    }

    @Test
    void canonicalJobReadWithholdsRenderResultUntilCurrentRightsReadbackExists() throws Exception {
        var root = Files.createTempDirectory("media-canonical-job-readback-");
        var jobs = new LocalMediaRuntimeSupport.JobStore();
        jobs.create(new ProcessingJob(
                "render-job", "render-request", "tenant-a", "principal-a", "", JobType.RENDER,
                "", JobStatus.COMPLETED, Instant.EPOCH, Instant.EPOCH, Instant.EPOCH,
                Map.of("recorderRenderResult", Map.of("artifactId", "render-output-secret"),
                        "completionProof", "not-authoritative-current-rights"), "", 5,
                "", "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                "media.operation.action.submit-render", 1L));
        jobs.create(new ProcessingJob(
                "vision-job", "vision-request", "tenant-a", "principal-a", "artifact-1", JobType.VISION,
                "provider-1", JobStatus.COMPLETED, Instant.EPOCH, Instant.EPOCH, Instant.EPOCH,
                Map.of("providerOutcome", "SUCCEEDED"), "", 4, "",
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"));
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root), jobs,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(processingProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            MediaHttpHandler handler = new MediaHttpHandler(runtime);

            ExchangeResult renderRead = request(handler, "/api/v2/jobs/render-job");
            assertThat(renderRead.status()).isEqualTo(200);
            var render = JSON.readTree(renderRead.body());
            assertThat(render.path("outcome").asString()).isEqualTo("OBSERVATION_UNAVAILABLE");
            assertThat(render.path("observationDisposition").asString()).isEqualTo("READ_UNAVAILABLE");
            assertThat(render.path("effectFinality").asString()).isEqualTo("UNKNOWN");
            assertThat(render.path("job").isMissingNode() || render.path("job").isNull()).isTrue();
            assertThat(renderRead.body()).doesNotContain("render-job", "recorderRenderResult", "render-output-secret",
                    "not-authoritative-current-rights");

            ExchangeResult legacyRenderRead = request(handler, "/api/v1/jobs/render-job");
            assertThat(legacyRenderRead.status()).isEqualTo(200);
            var legacyRender = JSON.readTree(legacyRenderRead.body());
            assertThat(legacyRender.path("status").asString()).isEqualTo("COMPLETED");
            assertThat(legacyRender.path("result").isEmpty()).isTrue();
            assertThat(legacyRenderRead.body()).doesNotContain(
                    "recorderRenderResult", "render-output-secret", "not-authoritative-current-rights");

            ExchangeResult visionRead = request(handler, "/api/v2/jobs/vision-job");
            assertThat(visionRead.status()).isEqualTo(200);
            var vision = JSON.readTree(visionRead.body());
            assertThat(vision.path("outcome").asString()).isEqualTo("OBSERVED");
            assertThat(vision.path("job").path("status").asString()).isEqualTo("COMPLETED");
            assertThat(vision.path("job").path("result").path("disposition").asString())
                    .isEqualTo("UNVALIDATED_LEGACY_RESULT");
            assertThat(vision.path("job").path("result").path("rawJsonText").asString())
                    .contains("providerOutcome", "SUCCEEDED");

            ExchangeResult listRead = request(handler, "/api/v1/jobs?limit=10");
            assertThat(listRead.status()).isEqualTo(200);
            var listedJobs = JSON.readTree(listRead.body()).path("jobs");
            assertThat(listedJobs.size()).isEqualTo(2);
            boolean sawRender = false;
            boolean sawVision = false;
            for (var listedJob : listedJobs) {
                if ("render-job".equals(listedJob.path("jobId").asString())) {
                    sawRender = true;
                    assertThat(listedJob.path("result").isEmpty()).isTrue();
                } else if ("vision-job".equals(listedJob.path("jobId").asString())) {
                    sawVision = true;
                    assertThat(listedJob.path("result").path("providerOutcome").asString())
                            .isEqualTo("SUCCEEDED");
                }
            }
            assertThat(sawRender).isTrue();
            assertThat(sawVision).isTrue();
            assertThat(listRead.body()).doesNotContain("render-output-secret", "not-authoritative-current-rights");
        } finally {
            runtime.close();
        }
    }

    @Test
    void unknownEnumAndMalformedJobSubmitAreRejectedWithoutEffect() throws Exception {
        var root = Files.createTempDirectory("media-unknown-enum-");
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                List.of(processingProvider(new AtomicInteger())),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            String unknownEnum = "{\"requestId\":\"r1\",\"tenantId\":\"tenant-a\","
                    + "\"principalId\":\"principal-a\",\"correlationId\":\"c1\","
                    + "\"artifactId\":\"a1\",\"jobType\":\"NONSENSE\",\"parameters\":{}}";
            ExchangeResult rejected = post(runtime, "/api/v1/jobs", unknownEnum);
            assertThat(rejected.status()).isEqualTo(400);
            assertThat(rejected.body()).contains("INVALID_REQUEST");

            ExchangeResult malformed = post(runtime, "/api/v1/jobs", "{\"requestId\":");
            assertThat(malformed.status()).isEqualTo(400);
            assertThat(runtime.jobs("tenant-a", "principal-a", 10)).isEmpty();
        } finally {
            runtime.close();
        }
    }

    @Test
    void unadmittedSpeechToTextReturnsTypedZeroEffectApiError() throws Exception {
        var root = Files.createTempDirectory("media-stt-not-admitted-");
        var providerCalls = new AtomicInteger();
        MediaProcessingProvider visionOnly = new MediaProcessingProvider() {
            @Override public String providerId() { return "vision-only"; }
            @Override public String providerVersion() { return "test-v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.VISION); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                providerCalls.incrementAndGet();
                throw new AssertionError("an unadmitted STT request must not call a provider");
            }
            @Override public CancellationOutcome cancel(
                    String tenantId, String principalId, String correlationId, String jobId) {
                return CancellationOutcome.UNSUPPORTED;
            }
        };
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                List.of(visionOnly),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            byte[] bytes = "speech-source".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var upload = runtime.beginUpload(new com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest(
                    "tenant-a", "principal-a", "speech.wav", "audio/wav", bytes.length,
                    sha256(bytes), "RESTRICTED", Duration.ofMinutes(30), Map.of()), "stt-upload");
            runtime.appendChunk("tenant-a", "principal-a", upload.uploadId(), 0, bytes);
            var artifact = runtime.completeUpload("tenant-a", "principal-a", upload.uploadId());
            String json = "{\"requestId\":\"stt-request\",\"tenantId\":\"tenant-a\","
                    + "\"principalId\":\"principal-a\",\"correlationId\":\"stt-correlation\","
                    + "\"artifactId\":\"" + artifact.artifactId() + "\","
                    + "\"expectedArtifactVersion\":\"" + artifact.version().value() + "\","
                    + "\"jobType\":\"SPEECH_TO_TEXT\",\"parameters\":{}}";
            ExchangeResult unsupportedQuery = post(runtime, "/api/v1/jobs?cursor=x", json);

            assertThat(unsupportedQuery.status()).isEqualTo(400);
            assertThat(unsupportedQuery.body()).contains("INVALID_REQUEST");
            assertThat(runtime.jobs("tenant-a", "principal-a", 10)).isEmpty();
            assertThat(providerCalls).hasValue(0);

            ExchangeResult response = post(runtime, "/api/v1/jobs", json);

            assertThat(response.status()).isEqualTo(422);
            assertThat(response.body()).contains("MEDIA_CAPABILITY_NOT_ADMITTED", "NOT_ADMITTED", "SPEECH_TO_TEXT");
            assertThat(runtime.jobs("tenant-a", "principal-a", 10)).isEmpty();
            assertThat(providerCalls).hasValue(0);
        } finally {
            runtime.close();
        }
    }

    private static MediaProcessingProvider processingProvider(AtomicInteger providerCalls) {
        return new MediaProcessingProvider() {
            @Override public String providerId() { return "provider-1"; }
            @Override public String providerVersion() { return "test"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.VISION); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                providerCalls.incrementAndGet();
                return CompletableFuture.completedFuture(Map.of());
            }
            @Override public CancellationOutcome cancel(
                    String tenantId, String principalId, String correlationId, String jobId) {
                return CancellationOutcome.UNSUPPORTED;
            }
        };
    }

    private static ExchangeResult request(MediaHttpHandler handler, String pathAndQuery) throws IOException {
        return request(handler, pathAndQuery, null);
    }

    private static ExchangeResult request(MediaHttpHandler handler, String pathAndQuery, String accept)
            throws IOException {
        return request(handler, pathAndQuery, accept, true);
    }

    private static ExchangeResult request(
            MediaHttpHandler handler, String pathAndQuery, String accept, boolean authenticated) throws IOException {
        HttpExchange exchange = Mockito.mock(HttpExchange.class);
        Headers requestHeaders = new Headers();
        requestHeaders.set("X-Tenant-Id", "tenant-a");
        requestHeaders.set("X-Principal-Id", "principal-a");
        if (accept != null) requestHeaders.set("Accept", accept);
        Headers responseHeaders = new Headers();
        ByteArrayOutputStream responseBody = new ByteArrayOutputStream();
        AtomicInteger status = new AtomicInteger();
        when(exchange.getRequestURI()).thenReturn(URI.create("http://localhost" + pathAndQuery));
        when(exchange.getRequestMethod()).thenReturn("GET");
        when(exchange.getRequestHeaders()).thenReturn(requestHeaders);
        if (authenticated) {
            when(exchange.getAttribute(MediaSecurityFilter.AUTHENTICATED_PRINCIPAL_ATTRIBUTE))
                    .thenReturn(new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                            "tenant-a", "principal-a", Instant.now()));
        }
        when(exchange.getResponseHeaders()).thenReturn(responseHeaders);
        when(exchange.getResponseBody()).thenReturn(responseBody);
        doAnswer(invocation -> {
            status.set((Integer) invocation.getArgument(0));
            return null;
        }).when(exchange).sendResponseHeaders(anyInt(), anyLong());

        handler.handle(exchange);
        return new ExchangeResult(status.get(), responseBody.toString(java.nio.charset.StandardCharsets.UTF_8),
                responseHeaders.getFirst("Content-Type"));
    }

    private static ExchangeResult post(MediaRuntime runtime, String path, String body) throws IOException {
        MediaHttpHandler handler = new MediaHttpHandler(runtime);
        HttpExchange exchange = Mockito.mock(HttpExchange.class);
        Headers requestHeaders = new Headers();
        requestHeaders.set("X-Tenant-Id", "tenant-a");
        requestHeaders.set("X-Principal-Id", "principal-a");
        Headers responseHeaders = new Headers();
        ByteArrayOutputStream responseBody = new ByteArrayOutputStream();
        AtomicInteger status = new AtomicInteger();
        when(exchange.getRequestURI()).thenReturn(URI.create("http://localhost" + path));
        when(exchange.getRequestMethod()).thenReturn("POST");
        when(exchange.getRequestHeaders()).thenReturn(requestHeaders);
        when(exchange.getAttribute(MediaSecurityFilter.AUTHENTICATED_PRINCIPAL_ATTRIBUTE))
                .thenReturn(new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                        "tenant-a", "principal-a", Instant.now()));
        when(exchange.getRequestBody()).thenReturn(new java.io.ByteArrayInputStream(
                body.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        when(exchange.getResponseHeaders()).thenReturn(responseHeaders);
        when(exchange.getResponseBody()).thenReturn(responseBody);
        doAnswer(invocation -> {
            status.set((Integer) invocation.getArgument(0));
            return null;
        }).when(exchange).sendResponseHeaders(anyInt(), anyLong());
        handler.handle(exchange);
        return new ExchangeResult(status.get(), responseBody.toString(java.nio.charset.StandardCharsets.UTF_8),
                responseHeaders.getFirst("Content-Type"));
    }

    private static String sha256(byte[] bytes) throws Exception {
        return java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    }


    private record ExchangeResult(int status, String body, String contentType) {}

}
