package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobAttemptStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptObservation;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptQuery;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderOutputDescriptor;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderOutputKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Live delivery-package registration, stable replay, deadline, and restart authorization coverage. */
final class MediaRuntimeDeliveryPackageRegistrationTest {
    private static final String TENANT = "tenant-transcode-package";
    private static final String PRINCIPAL = "principal-transcode-package";
    private static final String FINGERPRINT = "d".repeat(64);
    private static final byte[] OUTPUT = "fixture verified FLAC package".getBytes(StandardCharsets.UTF_8);

    private static String sha(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static final class FixtureProvider implements MediaProcessingProvider {
        private final Instant receiptExpiry;
        private final String reportedDigest;
        private final boolean reconcileSuccess;
        private final JobType jobType;
        private int copyCalls;
        private int reconciliationCalls;

        private FixtureProvider(Instant receiptExpiry, String reportedDigest, boolean reconcileSuccess) {
            this(receiptExpiry, reportedDigest, reconcileSuccess, JobType.TRANSCODE);
        }

        private FixtureProvider(
                Instant receiptExpiry, String reportedDigest, boolean reconcileSuccess, JobType jobType) {
            this.receiptExpiry = receiptExpiry;
            this.reportedDigest = reportedDigest;
            this.reconcileSuccess = reconcileSuccess;
            this.jobType = jobType;
        }

        @Override public String providerId() { return "fixture-transcode-package"; }
        @Override public String providerVersion() { return "fixture-transcode-v1"; }
        @Override public String modelVersion(JobType modality) { return "fixture-encoder-v1"; }
        @Override public Set<JobType> capabilities() { return Set.of(jobType); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
            return CompletableFuture.completedFuture(Map.of());
        }
        @Override public boolean reconcilesExpiredAttempts() { return reconcileSuccess; }
        @Override public CompletableFuture<ProviderAttemptObservation> reconcileAttempt(ProviderAttemptQuery query) {
            reconciliationCalls++;
            return CompletableFuture.completedFuture(new ProviderAttemptObservation(
                    query, reconcileSuccess ? AttemptFinality.SUCCEEDED : AttemptFinality.UNKNOWN,
                    query.providerReceiptId(), Map.of(), "a".repeat(64), Instant.now()));
        }
        @Override public Optional<ProviderOutputDescriptor> copyCommittedOutput(
                ProviderAttemptQuery query, java.io.OutputStream target, long maxBytes) throws java.io.IOException {
            copyCalls++;
            if (OUTPUT.length > maxBytes) return Optional.empty();
            target.write(OUTPUT);
            return Optional.of(new ProviderOutputDescriptor(ProviderOutputKind.DELIVERY_PACKAGE,
                    "audio/flac", OUTPUT.length, reportedDigest, receiptExpiry));
        }
    }

    @Test
    void livePackageRegistrationIsBoundedAttemptScopedAndReplayUsesTheSameVersion(@TempDir Path root)
            throws Exception {
        Instant receiptExpiry = Instant.now().plus(Duration.ofDays(5)).truncatedTo(
                java.time.temporal.ChronoUnit.MILLIS);
        FixtureProvider provider = new FixtureProvider(receiptExpiry, sha(OUTPUT), false);
        LocalMediaRuntimeSupport.JobStore jobStore = spy(new LocalMediaRuntimeSupport.JobStore());
        try (MediaRuntime runtime = runtime(root, provider, jobStore)) {
            MediaArtifact source = uploadSource(runtime);
            Instant attemptCreatedAt = Instant.now().minus(Duration.ofHours(12))
                    .truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            ProcessingJobRequest request = request(source, provider);
            ProcessingJob job = job(source, request, provider, attemptCreatedAt);
            ProcessingAttempt attempt = attempt(job, provider);
            stubAttempt(jobStore, job, attempt, attemptCreatedAt);

            MediaRuntime.DeliveryPackageRegistration first = runtime.registerDeliveryPackage(
                    request, source, job, attempt, provider, Map.of("outputBytes", OUTPUT.length), null, null);
            MediaRuntime.DeliveryPackageRegistration replay = runtime.registerDeliveryPackage(
                    request, source, job, attempt, provider, Map.of("outputBytes", OUTPUT.length), null, null);

            MediaArtifact artifact = first.registeredArtifact();
            Instant expectedExpiry = min(receiptExpiry, source.expiresAt(), attemptCreatedAt.plus(Duration.ofDays(7)));
            assertThat(artifact).isNotNull();
            assertThat(replay.registeredArtifact().artifactId()).isEqualTo(artifact.artifactId());
            assertThat(replay.registeredArtifact().versionId()).isEqualTo(artifact.versionId());
            assertThat(artifact.expiresAt()).isEqualTo(expectedExpiry);
            assertThat(artifact.classification()).isEqualTo(source.classification());
            assertThat(artifact.metadata()).containsEntry("derivation", "TRANSCODE")
                    .containsEntry("derivedFromArtifactVersionId", source.versionId())
                    .containsEntry("providerReceiptId", attempt.providerReceiptId());
            assertThat(provider.copyCalls).isEqualTo(2);

            String outputRef = MediaArtifactVersionReference.from(artifact).canonicalRef();
            Map<String, Object> terminalResult = MediaRuntime.completedResultWithOutputManifest(
                    JobType.TRANSCODE, Map.of(), artifact, false, first.descriptor());
            assertThat(terminalResult.get("outputVersionRefs")).isEqualTo(List.of(outputRef));
            assertThat(terminalResult.get("transcodeResult")).isEqualTo(Map.of(
                    "operationRef", "media.deliver.transcode", "artifactType", "DELIVERY_PACKAGE",
                    "result", Map.of("kind", "DELIVERY_PACKAGE", "artifactVersionRef", outputRef)));

            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            runtime.copyArtifactContent(TENANT, PRINCIPAL, artifact.artifactId(), artifact.version(), bytes,
                    1_048_576).orElseThrow();
            assertThat(bytes.toByteArray()).containsExactly(OUTPUT);
        }
    }

    @Test
    void mismatchedTypedDigestFailsBeforeCanonicalArtifactRegistration(@TempDir Path root) throws Exception {
        Instant receiptExpiry = Instant.now().plus(Duration.ofDays(2)).truncatedTo(
                java.time.temporal.ChronoUnit.MILLIS);
        FixtureProvider provider = new FixtureProvider(receiptExpiry, "f".repeat(64), false);
        LocalMediaRuntimeSupport.JobStore jobStore = spy(new LocalMediaRuntimeSupport.JobStore());
        try (MediaRuntime runtime = runtime(root, provider, jobStore)) {
            MediaArtifact source = uploadSource(runtime);
            Instant createdAt = Instant.now().minusSeconds(60).truncatedTo(
                    java.time.temporal.ChronoUnit.MILLIS);
            ProcessingJobRequest request = request(source, provider);
            ProcessingJob job = job(source, request, provider, createdAt);
            ProcessingAttempt attempt = attempt(job, provider);
            stubAttempt(jobStore, job, attempt, createdAt);

            assertThatThrownBy(() -> runtime.registerDeliveryPackage(
                    request, source, job, attempt, provider, Map.of(), null, null))
                    .isInstanceOf(MediaRuntime.DeliveryPackageRegistrationException.class);
        }
    }

    @Test
    void restartCannotFinalizePackageWithoutIngressMintedAuthorization(@TempDir Path root) throws Exception {
        Instant expiry = Instant.now().plus(Duration.ofDays(2)).truncatedTo(
                java.time.temporal.ChronoUnit.MILLIS);
        FixtureProvider provider = new FixtureProvider(expiry, sha(OUTPUT), true);
        LocalMediaRuntimeSupport.JobStore jobStore = spy(new LocalMediaRuntimeSupport.JobStore());
        try (MediaRuntime runtime = runtime(root, provider, jobStore)) {
            Instant createdAt = Instant.now().minusSeconds(120).truncatedTo(
                    java.time.temporal.ChronoUnit.MILLIS);
            ProcessingJob job = new ProcessingJob("job-restart-package", "req-restart-package", TENANT, PRINCIPAL,
                    "source-restart-package", JobType.TRANSCODE, provider.providerId(), JobStatus.RUNNING,
                    createdAt, createdAt, null, Map.of(), "", 2, "sha256:" + "a".repeat(64), FINGERPRINT);
            // The provider fingerprint binds a narrower operation than the accepted job fingerprint.
            ProcessingAttempt attempt = new ProcessingAttempt(TENANT, job.jobId(), job.requestId(), 1, 1,
                    "e".repeat(64), provider.providerId(), "operation", "receipt", AttemptFinality.UNKNOWN, "", "", null);
            doReturn(Optional.of(attempt)).when(jobStore).findProcessingAttempt(TENANT, job.jobId(), 1);

            assertThat(runtime.resolveExpiredAttemptFromProvider(job)).isFalse();
            assertThat(provider.reconciliationCalls).isEqualTo(1);
            assertThat(provider.copyCalls).isZero();
            verify(jobStore, never()).resolveExpiredAttempt(any(), any(), any(), any(), any());
        }
    }

    @Test
    void startupKeepsSourceRightsVisionSuccessUnknownWithoutFreshIngressEvidence(@TempDir Path root)
            throws Exception {
        Instant createdAt = Instant.now().minusSeconds(120).truncatedTo(
                java.time.temporal.ChronoUnit.MILLIS);
        FixtureProvider provider = new FixtureProvider(
                Instant.now().plus(Duration.ofDays(2)), sha(OUTPUT), true, JobType.VISION);
        ProcessingJob job = new ProcessingJob("job-restart-vision", "req-restart-vision", TENANT, PRINCIPAL,
                "source-restart-vision", JobType.VISION, provider.providerId(), JobStatus.RUNNING,
                createdAt, createdAt, null, Map.of(), "", 2, "sha256:" + "b".repeat(64), FINGERPRINT);
        ProcessingAttempt attempt = new ProcessingAttempt(TENANT, job.jobId(), job.requestId(), 1, 1,
                FINGERPRINT, provider.providerId(), "vision-operation", "vision-receipt",
                AttemptFinality.UNKNOWN, "", "", null);
        MediaJobStore jobStore = org.mockito.Mockito.mock(MediaJobStore.class);
        AtomicReference<ProcessingJob> reconciled = new AtomicReference<>();
        org.mockito.Mockito.doReturn(List.of(job)).when(jobStore).recoverableAfter(
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.isNull());
        org.mockito.Mockito.doReturn(List.of()).when(jobStore).recoverableAfter(
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.notNull());
        org.mockito.Mockito.doReturn(Optional.of(attempt)).when(jobStore)
                .findProcessingAttempt(TENANT, job.jobId(), 1);
        org.mockito.Mockito.doAnswer(invocation -> {
            ProcessingJob terminal = invocation.getArgument(1);
            reconciled.set(terminal);
            return terminal;
        }).when(jobStore).reconcileExpired(
                org.mockito.ArgumentMatchers.eq(job), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());

        try (MediaRuntime ignored = runtime(root, provider, jobStore)) {
            assertThat(reconciled).hasValueSatisfying(terminal -> {
                assertThat(terminal.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
                assertThat(terminal.failureCode()).isEqualTo("PROCESSING_OUTCOME_UNKNOWN");
                assertThat(terminal.result()).containsEntry("providerOutcome", "UNKNOWN")
                        .doesNotContainKey("labels");
            });
            assertThat(provider.reconciliationCalls).isEqualTo(1);
            assertThat(provider.copyCalls).isZero();
            org.mockito.Mockito.verify(jobStore, org.mockito.Mockito.never()).resolveExpiredAttempt(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any());
        }
    }

    private static MediaRuntime runtime(Path root, FixtureProvider provider, MediaJobStore jobStore) {
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_048_576, 262_144, 1_048_576,
                        Duration.ofMinutes(5), 8, "", "", false, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root), jobStore,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(10)), MediaLifecyclePublisher.disabled(),
                List.of(provider), List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(),
                null, null, Clock.systemUTC());
    }

    private static MediaArtifact uploadSource(MediaRuntime runtime) {
        byte[] bytes = "source media bytes".getBytes(StandardCharsets.UTF_8);
        UploadRequest upload = new UploadRequest(TENANT, PRINCIPAL, "source.bin", "application/octet-stream",
                bytes.length, sha(bytes), "CONFIDENTIAL", Duration.ofDays(4), Map.of());
        var session = runtime.beginUpload(upload, "source-upload-key");
        runtime.appendChunk(TENANT, PRINCIPAL, session.uploadId(), 0, bytes);
        return runtime.completeUpload(TENANT, PRINCIPAL, session.uploadId());
    }

    private static ProcessingJobRequest request(MediaArtifact source, FixtureProvider provider) {
        return new ProcessingJobRequest("req-transcode-package", TENANT, PRINCIPAL, "corr-transcode-package",
                source.artifactId(), source.version().value(), JobType.TRANSCODE, provider.providerId(),
                Map.of("container", "flac"));
    }

    private static ProcessingJob job(MediaArtifact source, ProcessingJobRequest request,
            FixtureProvider provider, Instant createdAt) {
        return new ProcessingJob("job-transcode-package", request.requestId(), TENANT, PRINCIPAL,
                source.artifactId(), JobType.TRANSCODE, provider.providerId(), JobStatus.RUNNING,
                createdAt, createdAt, null, Map.of(), "", 2, source.version().value(), FINGERPRINT);
    }

    private static ProcessingAttempt attempt(ProcessingJob job, FixtureProvider provider) {
        String operation = "fixture-operation:" + job.jobId() + ":1";
        String receipt = "fixture-receipt:" + job.jobId() + ":1";
        return new ProcessingAttempt(job.tenantId(), job.jobId(), job.requestId(), 1, 1, FINGERPRINT,
                provider.providerId(), operation, receipt, AttemptFinality.UNKNOWN, "", "", null);
    }

    private static void stubAttempt(LocalMediaRuntimeSupport.JobStore jobStore, ProcessingJob job,
            ProcessingAttempt attempt, Instant createdAt) {
        doReturn(Optional.of(attempt)).when(jobStore)
                .findProcessingAttempt(job.tenantId(), job.jobId(), attempt.attemptNumber());
        doReturn(Optional.of(new JobAttempt(job.tenantId(), job.jobId(), attempt.attemptNumber(),
                attempt.providerId(), attempt.requestId(), attempt.fencingToken(),
                JobAttemptStatus.DISPATCH_INTENT, createdAt, null, "")))
                .when(jobStore).latestAttempt(job.tenantId(), job.jobId());
    }

    private static Instant min(Instant first, Instant second, Instant third) {
        Instant minimum = first.isBefore(second) ? first : second;
        return (third.isBefore(minimum) ? third : minimum).truncatedTo(
                java.time.temporal.ChronoUnit.MILLIS);
    }
}
