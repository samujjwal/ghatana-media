package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import org.mockito.ArgumentCaptor;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaTranscodeProfileAuthority;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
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
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadBeginResult;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadSession;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
        private final Runnable afterCopy;
        private int copyCalls;
        private int reconciliationCalls;

        private FixtureProvider(Instant receiptExpiry, String reportedDigest, boolean reconcileSuccess) {
            this(receiptExpiry, reportedDigest, reconcileSuccess, JobType.TRANSCODE, () -> { });
        }

        private FixtureProvider(
                Instant receiptExpiry, String reportedDigest, boolean reconcileSuccess, Runnable afterCopy) {
            this(receiptExpiry, reportedDigest, reconcileSuccess, JobType.TRANSCODE, afterCopy);
        }

        private FixtureProvider(
                Instant receiptExpiry, String reportedDigest, boolean reconcileSuccess, JobType jobType) {
            this(receiptExpiry, reportedDigest, reconcileSuccess, jobType, () -> { });
        }

        private FixtureProvider(
                Instant receiptExpiry, String reportedDigest, boolean reconcileSuccess,
                JobType jobType, Runnable afterCopy) {
            this.receiptExpiry = receiptExpiry;
            this.reportedDigest = reportedDigest;
            this.reconcileSuccess = reconcileSuccess;
            this.jobType = jobType;
            this.afterCopy = afterCopy;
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
            afterCopy.run();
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
    void revocationDuringProviderCopyPreventsCanonicalUploadRegistration(@TempDir Path root) throws Exception {
        AtomicBoolean revoked = new AtomicBoolean();
        AtomicInteger revalidations = new AtomicInteger();
        FixtureProvider provider = new FixtureProvider(
                Instant.now().plus(Duration.ofDays(2)), sha(OUTPUT), false, () -> revoked.set(true));
        LocalMediaRuntimeSupport.JobStore jobStore = spy(new LocalMediaRuntimeSupport.JobStore());
        LocalMediaRuntimeSupport.FileArtifactStore artifactStore = spy(
                new LocalMediaRuntimeSupport.FileArtifactStore(root.resolve("artifacts")));
        MediaSourceAuthorizationContracts.Authority authority = sourceAuthority(revoked, revalidations);
        try (MediaRuntime runtime = runtime(root, provider, jobStore, artifactStore, authority)) {
            MediaArtifact source = uploadSource(runtime);
            ProcessingJobRequest request = request(source, provider);
            ProcessingJob job = job(source, request, provider, Instant.now().minusSeconds(60));
            ProcessingAttempt attempt = attempt(job, provider);
            stubAttempt(jobStore, job, attempt, job.createdAt());
            MediaSourceAuthorizationContracts.Evidence evidence = evidence(source, request, provider);

            assertThatThrownBy(() -> runtime.registerDeliveryPackage(
                    request, source, job, attempt, provider, Map.of(), evidence,
                    new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                            TENANT, PRINCIPAL, Instant.now())))
                    .isInstanceOf(MediaRuntime.DeliveryPackageRegistrationException.class)
                    .hasRootCauseInstanceOf(com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.class);

            assertThat(provider.copyCalls).isEqualTo(1);
            assertThat(revalidations.get()).isEqualTo(2);
            verify(artifactStore, times(1)).beginWithDisposition(
                    any(UploadRequest.class), anyString(), isNull());
            verify(artifactStore, times(1)).completeWithDisposition(eq(TENANT), eq(PRINCIPAL), anyString());
            verify(artifactStore, never()).beginDeliveryPackage(
                    any(UploadRequest.class), anyString(), anyString(), anyString(), isNull());
        }
    }

    @Test
    void revocationDuringUploadStagingPreventsArtifactPublication(@TempDir Path root) throws Exception {
        AtomicBoolean revoked = new AtomicBoolean();
        AtomicBoolean revokeAfterOutputAppend = new AtomicBoolean();
        AtomicInteger revalidations = new AtomicInteger();
        FixtureProvider provider = new FixtureProvider(
                Instant.now().plus(Duration.ofDays(2)), sha(OUTPUT), false,
                () -> revokeAfterOutputAppend.set(true));
        LocalMediaRuntimeSupport.JobStore jobStore = spy(new LocalMediaRuntimeSupport.JobStore());
        LocalMediaRuntimeSupport.FileArtifactStore artifactStore = spy(
                new LocalMediaRuntimeSupport.FileArtifactStore(root.resolve("artifacts")));
        MediaSourceAuthorizationContracts.Authority authority = sourceAuthority(revoked, revalidations);
        doAnswer(invocation -> {
            Object appended = invocation.callRealMethod();
            if (revokeAfterOutputAppend.get()) revoked.set(true);
            return appended;
        }).when(artifactStore).append(
                anyString(), anyString(), anyString(), anyInt(), any(byte[].class), anyLong());

        try (MediaRuntime runtime = runtime(root, provider, jobStore, artifactStore, authority)) {
            MediaArtifact source = uploadSource(runtime);
            ProcessingJobRequest request = request(source, provider);
            ProcessingJob job = job(source, request, provider, Instant.now().minusSeconds(60));
            ProcessingAttempt attempt = attempt(job, provider);
            stubAttempt(jobStore, job, attempt, job.createdAt());
            MediaSourceAuthorizationContracts.Evidence evidence = evidence(source, request, provider);

            assertThatThrownBy(() -> runtime.registerDeliveryPackage(
                    request, source, job, attempt, provider, Map.of(), evidence,
                    new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                            TENANT, PRINCIPAL, Instant.now())))
                    .isInstanceOf(MediaRuntime.DeliveryPackageRegistrationException.class)
                    .hasRootCauseInstanceOf(com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.class);

            assertThat(provider.copyCalls).isEqualTo(1);
            assertThat(revalidations.get()).isEqualTo(3);
            verify(artifactStore, times(1)).completeWithDisposition(eq(TENANT), eq(PRINCIPAL), anyString());
            String attemptId = com.ghatana.media.runtime.MediaAttemptId.fromPersistedKey(
                    TENANT, job.jobId(), attempt.attemptNumber());
            ArgumentCaptor<String> abortedUploadId = ArgumentCaptor.forClass(String.class);
            verify(artifactStore, times(1)).abortDeliveryPackage(
                    eq(TENANT), eq(PRINCIPAL), abortedUploadId.capture(), eq(attemptId));
            assertThatThrownBy(() -> artifactStore.append(
                    TENANT, PRINCIPAL, abortedUploadId.getValue(), 0, OUTPUT,
                    com.ghatana.media.runtime.MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("not open");
        }
    }

    @Test
    void sameRequestReplayDispositionDoesNotAcquireAbortOwnership(@TempDir Path root) throws Exception {
        AtomicBoolean revoked = new AtomicBoolean();
        AtomicBoolean revokeAfterOutputAppend = new AtomicBoolean();
        AtomicInteger revalidations = new AtomicInteger();
        AtomicReference<UploadSession> replayedOutput = new AtomicReference<>();
        FixtureProvider provider = new FixtureProvider(
                Instant.now().plus(Duration.ofDays(2)), sha(OUTPUT), false,
                () -> revokeAfterOutputAppend.set(true));
        LocalMediaRuntimeSupport.JobStore jobStore = spy(new LocalMediaRuntimeSupport.JobStore());
        LocalMediaRuntimeSupport.FileArtifactStore artifactStore = spy(
                new LocalMediaRuntimeSupport.FileArtifactStore(root.resolve("artifacts")));
        MediaSourceAuthorizationContracts.Authority authority = sourceAuthority(revoked, revalidations);
        doAnswer(invocation -> {
            UploadBeginResult created = (UploadBeginResult) invocation.callRealMethod();
            assertThat(created.created()).isTrue();
            UploadBeginResult replay = (UploadBeginResult) invocation.callRealMethod();
            assertThat(replay.created()).isFalse();
            replayedOutput.set(replay.session());
            return replay;
        }).when(artifactStore).beginDeliveryPackage(
                any(UploadRequest.class), anyString(), anyString(), anyString(), isNull());
        doAnswer(invocation -> {
            Object appended = invocation.callRealMethod();
            if (revokeAfterOutputAppend.get()) revoked.set(true);
            return appended;
        }).when(artifactStore).append(
                anyString(), anyString(), anyString(), anyInt(), any(byte[].class), anyLong());

        try (MediaRuntime runtime = runtime(root, provider, jobStore, artifactStore, authority)) {
            MediaArtifact source = uploadSource(runtime);
            ProcessingJobRequest request = request(source, provider);
            ProcessingJob job = job(source, request, provider, Instant.now().minusSeconds(60));
            ProcessingAttempt attempt = attempt(job, provider);
            stubAttempt(jobStore, job, attempt, job.createdAt());
            MediaSourceAuthorizationContracts.Evidence evidence = evidence(source, request, provider);

            assertThatThrownBy(() -> runtime.registerDeliveryPackage(
                    request, source, job, attempt, provider, Map.of(), evidence,
                    new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                            TENANT, PRINCIPAL, Instant.now())))
                    .isInstanceOf(MediaRuntime.DeliveryPackageRegistrationException.class)
                    .hasRootCauseInstanceOf(com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.class);

            assertThat(replayedOutput.get()).isNotNull();
            assertThat(artifactStore.upload(TENANT, replayedOutput.get().uploadId()).orElseThrow().status())
                    .isEqualTo(com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.OPEN);
            verify(artifactStore, never()).abortDeliveryPackage(anyString(), anyString(), anyString(), anyString());
        }
    }

    @Test
    void reapprovedProfileDecisionMatchingRightsRefCannotReplaceAcceptedProfileSlot(@TempDir Path root)
            throws Exception {
        AtomicBoolean sourceRevoked = new AtomicBoolean();
        AtomicBoolean profileRevoked = new AtomicBoolean();
        AtomicInteger sourceRevalidations = new AtomicInteger();
        AtomicInteger profileRevalidations = new AtomicInteger();
        FixtureProvider provider = new FixtureProvider(
                Instant.now().plus(Duration.ofDays(2)), sha(OUTPUT), false);
        LocalMediaRuntimeSupport.JobStore jobStore = spy(new LocalMediaRuntimeSupport.JobStore());
        LocalMediaRuntimeSupport.FileArtifactStore artifactStore = spy(
                new LocalMediaRuntimeSupport.FileArtifactStore(root.resolve("artifacts")));
        MediaSourceAuthorizationContracts.Authority sourceAuthority =
                sourceAuthority(sourceRevoked, sourceRevalidations);
        MediaTranscodeProfileAuthority profileAuthority = profileAuthority(profileRevoked, profileRevalidations);
        try (MediaRuntime runtime = runtime(
                root, provider, jobStore, artifactStore, sourceAuthority, profileAuthority)) {
            MediaArtifact source = uploadSource(runtime);
            ProcessingJobRequest request = typedRequest(source, provider);
            Instant createdAt = Instant.now().minusSeconds(60).truncatedTo(
                    java.time.temporal.ChronoUnit.MILLIS);
            ProcessingJob job = typedJob(source, request, provider, createdAt);
            ProcessingAttempt attempt = attempt(job, provider);
            stubAttempt(jobStore, job, attempt, createdAt);

            MediaTranscodeProfileAuthority.Decision profileDecision = profileDecision("rights-transcode-1");
            MediaTranscodeSubmissionSnapshot snapshot = snapshot(source, request, job, profileDecision);
            MediaSourceAuthorizationContracts.Evidence rightsEvidence = evidence(source, request, provider);
            var facts = new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                    profileDecision.configurationDigest(), profileDecision.maximumInputBytes(),
                    profileDecision.maximumOutputBytes(), profileDecision.maximumAttempts(),
                    profileDecision.maximumCostUnits(),
                    List.of("old-profile-decision", rightsEvidence.rightsDecisionId(),
                            rightsEvidence.policyDecisionId()));
            assertThat(facts.acceptanceAuthorityDecisionRefs()).containsExactly(
                    "old-profile-decision", "rights-transcode-1", "policy-transcode-1");
            assertThat(facts.profileDecisionRef()).isEqualTo("old-profile-decision");
            doReturn(Optional.of(snapshot)).when(jobStore)
                    .findTranscodeSubmissionSnapshot(job.tenantId(), job.jobId());
            doReturn(Optional.of(facts)).when(jobStore)
                    .findTranscodeReservationFacts(job.tenantId(), job.jobId());
            var execution = new MediaRuntime.CanonicalTranscodeExecution(
                    snapshot, facts, profileDecision, rightsEvidence,
                    Duration.ofMillis(profileDecision.maximumDurationMs()));

            assertThatThrownBy(() -> runtime.registerDeliveryPackage(
                    request, source, job, attempt, provider, Map.of(), rightsEvidence,
                    new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                            TENANT, PRINCIPAL, Instant.now()), execution))
                    .isInstanceOf(MediaRuntime.DeliveryPackageRegistrationException.class)
                    .hasRootCauseInstanceOf(IllegalStateException.class);

            assertThat(provider.copyCalls).isZero();
            assertThat(profileRevalidations).hasValue(1);
            assertThat(sourceRevalidations).hasValue(0);
            verify(artifactStore, never()).beginDeliveryPackage(
                    any(UploadRequest.class), anyString(), anyString(), anyString(), isNull());
        }
    }

    @Test
    void reservationFactsRejectMissingOrBlankProfileDecisionRefs() {
        String profileDigest = "sha256:" + "b".repeat(64);
        assertThatThrownBy(() -> new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                profileDigest, 1, 1, 1, 0, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                profileDigest, 1, 1, 1, 0, List.of(" ")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void outputRegistrationRejectsMissingOrExcessivePersistedDuration(@TempDir Path root) throws Exception {
        var provider = new FixtureProvider(Instant.now().plus(Duration.ofDays(2)), sha(OUTPUT), false);
        var jobStore = spy(new LocalMediaRuntimeSupport.JobStore());
        var artifactStore = spy(new LocalMediaRuntimeSupport.FileArtifactStore(root.resolve("artifacts")));
        var profileDecision = profileDecision();
        try (MediaRuntime runtime = runtime(root, provider, jobStore, artifactStore,
                sourceAuthority(new AtomicBoolean(), new AtomicInteger()),
                profileAuthority(new AtomicBoolean(), new AtomicInteger()))) {
            MediaArtifact source = uploadSource(runtime);
            ProcessingJobRequest request = typedRequest(source, provider);
            Instant createdAt = Instant.now().minusSeconds(60).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            ProcessingJob job = typedJob(source, request, provider, createdAt);
            ProcessingAttempt attempt = attempt(job, provider);
            stubAttempt(jobStore, job, attempt, createdAt);
            var snapshot = snapshot(source, request, job, profileDecision);
            var rights = evidence(source, request, provider);
            doReturn(Optional.of(snapshot)).when(jobStore)
                    .findTranscodeSubmissionSnapshot(job.tenantId(), job.jobId());
            for (long duration : new long[] {0, profileDecision.maximumDurationMs() + 1}) {
                var facts = new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                        profileDecision.configurationDigest(), profileDecision.maximumInputBytes(),
                        profileDecision.maximumOutputBytes(), profileDecision.maximumAttempts(),
                        profileDecision.maximumCostUnits(),
                        List.of(profileDecision.decisionRef(), rights.rightsDecisionId(), rights.policyDecisionId()),
                        duration);
                doReturn(Optional.of(facts)).when(jobStore)
                        .findTranscodeReservationFacts(job.tenantId(), job.jobId());
                var execution = new MediaRuntime.CanonicalTranscodeExecution(
                        snapshot, facts, profileDecision, rights, Duration.ofMillis(duration));
                assertThatThrownBy(() -> runtime.registerDeliveryPackage(request, source, job, attempt, provider,
                        Map.of(), rights, new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                                TENANT, PRINCIPAL, Instant.now()), execution))
                        .isInstanceOf(MediaRuntime.DeliveryPackageRegistrationException.class)
                        .hasRootCauseInstanceOf(IllegalStateException.class);
            }
            assertThat(provider.copyCalls).isZero();
            verify(artifactStore, never()).beginDeliveryPackage(
                    any(UploadRequest.class), anyString(), anyString(), anyString(), isNull());
        }
    }

    @Test
    void typedProfileRevocationDuringProviderCopyPreventsCanonicalUploadRegistration(@TempDir Path root)
            throws Exception {
        AtomicBoolean sourceRevoked = new AtomicBoolean();
        AtomicBoolean profileRevoked = new AtomicBoolean();
        AtomicInteger sourceRevalidations = new AtomicInteger();
        AtomicInteger profileRevalidations = new AtomicInteger();
        FixtureProvider provider = new FixtureProvider(
                Instant.now().plus(Duration.ofDays(2)), sha(OUTPUT), false, () -> profileRevoked.set(true));
        LocalMediaRuntimeSupport.JobStore jobStore = spy(new LocalMediaRuntimeSupport.JobStore());
        LocalMediaRuntimeSupport.FileArtifactStore artifactStore = spy(
                new LocalMediaRuntimeSupport.FileArtifactStore(root.resolve("artifacts")));
        MediaSourceAuthorizationContracts.Authority sourceAuthority =
                sourceAuthority(sourceRevoked, sourceRevalidations);
        MediaTranscodeProfileAuthority profileAuthority =
                profileAuthority(profileRevoked, profileRevalidations);
        try (MediaRuntime runtime = runtime(
                root, provider, jobStore, artifactStore, sourceAuthority, profileAuthority)) {
            MediaArtifact source = uploadSource(runtime);
            ProcessingJobRequest request = typedRequest(source, provider);
            Instant createdAt = Instant.now().minusSeconds(60).truncatedTo(
                    java.time.temporal.ChronoUnit.MILLIS);
            ProcessingJob job = typedJob(source, request, provider, createdAt);
            ProcessingAttempt attempt = attempt(job, provider);
            stubAttempt(jobStore, job, attempt, createdAt);

            MediaTranscodeProfileAuthority.Decision profileDecision = profileDecision();
            MediaTranscodeSubmissionSnapshot snapshot = snapshot(source, request, job, profileDecision);
            MediaTranscodeSubmissionSnapshot.ReservationFacts facts = reservationFacts(profileDecision);
            doReturn(Optional.of(snapshot)).when(jobStore)
                    .findTranscodeSubmissionSnapshot(job.tenantId(), job.jobId());
            doReturn(Optional.of(facts)).when(jobStore)
                    .findTranscodeReservationFacts(job.tenantId(), job.jobId());
            MediaSourceAuthorizationContracts.Evidence rightsEvidence = evidence(source, request, provider);
            var execution = new MediaRuntime.CanonicalTranscodeExecution(
                    snapshot, facts, profileDecision, rightsEvidence, Duration.ofMillis(profileDecision.maximumDurationMs()));

            assertThatThrownBy(() -> runtime.registerDeliveryPackage(
                    request, source, job, attempt, provider, Map.of(), rightsEvidence,
                    new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                            TENANT, PRINCIPAL, Instant.now()), execution))
                    .isInstanceOf(MediaRuntime.DeliveryPackageRegistrationException.class)
                    .hasRootCauseInstanceOf(IllegalStateException.class);

            assertThat(provider.copyCalls).isEqualTo(1);
            assertThat(profileRevalidations.get()).isEqualTo(2);
            assertThat(sourceRevalidations.get()).isEqualTo(2);
            verify(artifactStore, times(1)).completeWithDisposition(eq(TENANT), eq(PRINCIPAL), anyString());
            verify(artifactStore, never()).beginDeliveryPackage(
                    any(UploadRequest.class), anyString(), anyString(), anyString(), isNull());
        }
    }

    @Test
    void typedProfileRevocationDuringUploadStagingPreventsArtifactPublication(@TempDir Path root)
            throws Exception {
        AtomicBoolean sourceRevoked = new AtomicBoolean();
        AtomicBoolean profileRevoked = new AtomicBoolean();
        AtomicBoolean revokeAfterOutputAppend = new AtomicBoolean();
        AtomicInteger sourceRevalidations = new AtomicInteger();
        AtomicInteger profileRevalidations = new AtomicInteger();
        FixtureProvider provider = new FixtureProvider(
                Instant.now().plus(Duration.ofDays(2)), sha(OUTPUT), false,
                () -> revokeAfterOutputAppend.set(true));
        LocalMediaRuntimeSupport.JobStore jobStore = spy(new LocalMediaRuntimeSupport.JobStore());
        LocalMediaRuntimeSupport.FileArtifactStore artifactStore = spy(
                new LocalMediaRuntimeSupport.FileArtifactStore(root.resolve("artifacts")));
        doAnswer(invocation -> {
            Object appended = invocation.callRealMethod();
            if (revokeAfterOutputAppend.get()) profileRevoked.set(true);
            return appended;
        }).when(artifactStore).append(
                anyString(), anyString(), anyString(), anyInt(), any(byte[].class), anyLong());
        MediaSourceAuthorizationContracts.Authority sourceAuthority =
                sourceAuthority(sourceRevoked, sourceRevalidations);
        MediaTranscodeProfileAuthority profileAuthority = profileAuthority(profileRevoked, profileRevalidations);
        try (MediaRuntime runtime = runtime(
                root, provider, jobStore, artifactStore, sourceAuthority, profileAuthority)) {
            MediaArtifact source = uploadSource(runtime);
            ProcessingJobRequest request = typedRequest(source, provider);
            Instant createdAt = Instant.now().minusSeconds(60).truncatedTo(
                    java.time.temporal.ChronoUnit.MILLIS);
            ProcessingJob job = typedJob(source, request, provider, createdAt);
            ProcessingAttempt attempt = attempt(job, provider);
            stubAttempt(jobStore, job, attempt, createdAt);

            MediaTranscodeProfileAuthority.Decision profileDecision = profileDecision();
            MediaTranscodeSubmissionSnapshot snapshot = snapshot(source, request, job, profileDecision);
            MediaTranscodeSubmissionSnapshot.ReservationFacts facts = reservationFacts(profileDecision);
            doReturn(Optional.of(snapshot)).when(jobStore)
                    .findTranscodeSubmissionSnapshot(job.tenantId(), job.jobId());
            doReturn(Optional.of(facts)).when(jobStore)
                    .findTranscodeReservationFacts(job.tenantId(), job.jobId());
            MediaSourceAuthorizationContracts.Evidence rightsEvidence = evidence(source, request, provider);
            var execution = new MediaRuntime.CanonicalTranscodeExecution(
                    snapshot, facts, profileDecision, rightsEvidence,
                    Duration.ofMillis(profileDecision.maximumDurationMs()));

            assertThatThrownBy(() -> runtime.registerDeliveryPackage(
                    request, source, job, attempt, provider, Map.of(), rightsEvidence,
                    new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                            TENANT, PRINCIPAL, Instant.now()), execution))
                    .isInstanceOf(MediaRuntime.DeliveryPackageRegistrationException.class)
                    .hasRootCauseInstanceOf(IllegalStateException.class);

            assertThat(profileRevoked).isTrue();
            assertThat(provider.copyCalls).isEqualTo(1);
            assertThat(profileRevalidations).hasValue(3);
            assertThat(sourceRevalidations).hasValue(3);
            verify(artifactStore, times(1)).beginDeliveryPackage(
                    any(UploadRequest.class), anyString(), anyString(), anyString(), isNull());
            // The source upload completed; the staged output remains private and is never published.
            verify(artifactStore, times(1)).completeWithDisposition(eq(TENANT), eq(PRINCIPAL), anyString());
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
        return runtime(root, provider, jobStore,
                new LocalMediaRuntimeSupport.FileArtifactStore(root), null);
    }

    private static MediaRuntime runtime(
            Path root, FixtureProvider provider, MediaJobStore jobStore,
            LocalMediaRuntimeSupport.FileArtifactStore artifactStore,
            MediaSourceAuthorizationContracts.Authority sourceAuthority) {
        return runtime(root, provider, jobStore, artifactStore, sourceAuthority, null);
    }

    private static MediaRuntime runtime(
            Path root, FixtureProvider provider, MediaJobStore jobStore,
            LocalMediaRuntimeSupport.FileArtifactStore artifactStore,
            MediaSourceAuthorizationContracts.Authority sourceAuthority,
            MediaTranscodeProfileAuthority profileAuthority) {
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_048_576, 262_144, 1_048_576,
                        Duration.ofMinutes(5), 8, "", "", false, false, root),
                artifactStore, jobStore,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(10)), MediaLifecyclePublisher.disabled(),
                List.of(provider), List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(),
                sourceAuthority, null, Clock.systemUTC(), null,
                MediaNativeLifecycleFeedService.unavailable(), null, profileAuthority);
    }

    private static MediaSourceAuthorizationContracts.Authority sourceAuthority(
            AtomicBoolean revoked, AtomicInteger revalidations) {
        return new MediaSourceAuthorizationContracts.Authority() {
            @Override public String authorityId() { return "fixture-transcode-rights"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public MediaSourceAuthorizationContracts.Decision resolve(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                throw new UnsupportedOperationException("registration test uses ingress-minted evidence");
            }
            @Override public MediaSourceAuthorizationContracts.Decision revalidate(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.Evidence expected,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                revalidations.incrementAndGet();
                return revoked.get()
                        ? new MediaSourceAuthorizationContracts.Decision(
                                MediaSourceAuthorizationContracts.Status.REVOKED, null)
                        : new MediaSourceAuthorizationContracts.Decision(
                                MediaSourceAuthorizationContracts.Status.ALLOWED, expected);
            }
        };
    }

    private static MediaSourceAuthorizationContracts.Evidence evidence(
            MediaArtifact source, ProcessingJobRequest request, FixtureProvider provider) {
        Instant now = Instant.now();
        String operation = request.jobType().name();
        return new MediaSourceAuthorizationContracts.Evidence(
                "fixture-transcode-rights", "decision-transcode-output", TENANT, PRINCIPAL,
                "fixture-source-owner", source.artifactId(), source.version(), source.sha256(), operation,
                request.governanceContext().purpose(), provider.providerId(), provider.providerVersion(),
                provider.processingBoundary(), provider.processingRegion(), provider.providerDataRetention(),
                Set.of(operation.toLowerCase(java.util.Locale.ROOT)), Set.of(provider.processingRegion()),
                Set.of(provider.providerDataRetention()), "rights-transcode-1", "policy-transcode-1", "policy-v1",
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", "fixture-source-clock", 0, now.minusSeconds(1), now.plus(Duration.ofMinutes(5)),
                source.versionId());
    }

    private static MediaTranscodeProfileAuthority profileAuthority(
            AtomicBoolean revoked, AtomicInteger revalidations) {
        return new MediaTranscodeProfileAuthority() {
            @Override public boolean ready() { return true; }
            @Override public Decision resolve(
                    MediaTranscodeSubmissionSnapshot.Inputs inputs,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                throw new UnsupportedOperationException("output registration uses accepted profile evidence");
            }
            @Override public Decision revalidate(
                    Decision expected, MediaTranscodeSubmissionSnapshot.Inputs inputs,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                revalidations.incrementAndGet();
                return revoked.get() ? null : expected;
            }
        };
    }

    private static MediaTranscodeProfileAuthority.Decision profileDecision() {
        return profileDecision("profile-decision-1");
    }

    private static MediaTranscodeProfileAuthority.Decision profileDecision(String decisionRef) {
        var candidate = MediaDevTranscodeProfileCatalog.PXD_291_FLAC_8KHZ_MONO;
        return new MediaTranscodeProfileAuthority.Decision(
                candidate.profileId(), candidate.profileVersion(), "codec@v1", "v1", "codec@v1",
                "sha256:" + "b".repeat(64), "sha256:" + "c".repeat(64), candidate.destinationRef(),
                candidate.destinationClassification(), decisionRef, Instant.now().plus(Duration.ofMinutes(5)),
                1_048_576, 1_048_576, 1, 1, 120_000);
    }

    private static MediaTranscodeSubmissionSnapshot snapshot(
            MediaArtifact source, ProcessingJobRequest request, ProcessingJob job,
            MediaTranscodeProfileAuthority.Decision decision) {
        var candidate = MediaDevTranscodeProfileCatalog.PXD_291_FLAC_8KHZ_MONO;
        MediaArtifactVersionReference sourceRef = new MediaArtifactVersionReference(
                source.artifactId(), source.versionId());
        var inputs = new MediaTranscodeSubmissionSnapshot.Inputs(
                candidate.sourceKind(), sourceRef, sourceRef.canonicalRef(), candidate.profileId(),
                candidate.profileVersion(), candidate.destinationRef(), candidate.deliveryProfileRef(),
                List.of(sourceRef.canonicalRef()));
        return new MediaTranscodeSubmissionSnapshot(
                MediaTranscodeSubmissionSnapshot.SCHEMA_VERSION, TENANT, PRINCIPAL, job.jobId(),
                request.requestId(), MediaTranscodeSubmissionSnapshot.OPERATION_REF,
                MediaTranscodeSubmissionSnapshot.OPERATION_VERSION, decision.targetSchemaDigest(),
                MediaTranscodeSubmissionSnapshot.CAPABILITY_REF, decision.providerProfileRef(),
                decision.providerProfileVersion(), decision.profileVersionRef(),
                request.governanceContext().purpose(), "delivery-purpose@v1", job.requestFingerprint(), inputs);
    }

    private static MediaTranscodeSubmissionSnapshot.ReservationFacts reservationFacts(
            MediaTranscodeProfileAuthority.Decision decision) {
        return new MediaTranscodeSubmissionSnapshot.ReservationFacts(
                decision.configurationDigest(), decision.maximumInputBytes(), decision.maximumOutputBytes(),
                decision.maximumAttempts(), decision.maximumCostUnits(),
                List.of(decision.decisionRef(), "rights-transcode-1", "policy-transcode-1"),
                decision.maximumDurationMs());
    }

    private static ProcessingJobRequest typedRequest(MediaArtifact source, FixtureProvider provider) {
        return new ProcessingJobRequest("req-transcode-package", TENANT, PRINCIPAL, "corr-transcode-package",
                source.artifactId(), source.version().value(), JobType.TRANSCODE, provider.providerId(),
                Map.of("container", "flac"),
                com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext.compatibilityDefault(),
                MediaTranscodeSubmissionSnapshot.OPERATION_REF, MediaTranscodeSubmissionSnapshot.OPERATION_VERSION);
    }

    private static ProcessingJob typedJob(
            MediaArtifact source, ProcessingJobRequest request, FixtureProvider provider, Instant createdAt) {
        return new ProcessingJob("job-transcode-package", request.requestId(), TENANT, PRINCIPAL,
                source.artifactId(), JobType.TRANSCODE, provider.providerId(), JobStatus.RUNNING,
                createdAt, createdAt, null, Map.of(), "", 2, source.version().value(), "sha256:" + FINGERPRINT,
                MediaTranscodeSubmissionSnapshot.OPERATION_REF, MediaTranscodeSubmissionSnapshot.OPERATION_VERSION);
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
