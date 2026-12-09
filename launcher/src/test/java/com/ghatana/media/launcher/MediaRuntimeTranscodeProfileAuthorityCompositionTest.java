package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.WorkloadDelegationGateway;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaTranscodeProfileAuthority;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptExecutionKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.TranscodeReconciliationReceipt;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MediaRuntimeTranscodeProfileAuthorityCompositionTest {
    private static final String SERVICE = "META-INF/services/"
            + MediaTranscodeProfileAuthority.class.getName();

    @Test
    void transcodeReplayRequiresTheExactPersistedLifecycleWorkspace() {
        assertThat(MediaRuntime.canonicalTranscodeReplayWorkspaceMatches(
                Optional.of("workspace-a"), "workspace-a")).isTrue();
        assertThat(MediaRuntime.canonicalTranscodeReplayWorkspaceMatches(
                Optional.of("workspace-a"), "workspace-b")).isFalse();
        assertThat(MediaRuntime.canonicalTranscodeReplayWorkspaceMatches(
                Optional.empty(), "workspace-a")).isFalse();
    }

    @Test
    void restartFinalityRequiresTheExactAcceptedTranscodeOutputManifest() {
        var candidate = MediaDevTranscodeProfileCatalog.PXD_291_FLAC_8KHZ_MONO;
        Map<String, Object> accepted = Map.of(
                "container", candidate.container(), "sampleRateHz", candidate.sampleRateHz(),
                "channels", candidate.channels(), "codec", candidate.codec(),
                "outputContentType", candidate.outputContentType());
        assertThat(MediaRuntime.transcodeOutputManifestMatches(accepted, candidate)).isTrue();

        for (Map<String, Object> malformed : List.of(
                Map.<String, Object>of("sampleRateHz", 8_000, "channels", 1,
                        "codec", "flac", "outputContentType", "audio/flac"),
                Map.<String, Object>of("container", "wav", "sampleRateHz", 8_000, "channels", 1,
                        "codec", "flac", "outputContentType", "audio/flac"),
                Map.<String, Object>of("container", "flac", "sampleRateHz", 16_000, "channels", 1,
                        "codec", "flac", "outputContentType", "audio/flac"),
                Map.<String, Object>of("container", "flac", "sampleRateHz", 8_000, "channels", 2,
                        "codec", "flac", "outputContentType", "audio/flac"),
                Map.<String, Object>of("container", "flac", "sampleRateHz", 8_000, "channels", 1,
                        "codec", "pcm_s16le", "outputContentType", "audio/flac"),
                Map.<String, Object>of("container", "flac", "sampleRateHz", 8_000, "channels", 1,
                        "codec", "flac", "outputContentType", "audio/wav"),
                Map.<String, Object>of("container", "flac", "sampleRateHz", "8000", "channels", 1,
                        "codec", "flac", "outputContentType", "audio/flac"))) {
            assertThat(MediaRuntime.transcodeOutputManifestMatches(malformed, candidate)).isFalse();
        }
    }

    @Test
    void missingAuthorityLeavesOnlyTheTranscodeCapabilityUnavailable(@TempDir Path directory) throws Exception {
        try (var loader = serviceLoader(directory)) {
            assertThat(withLoader(loader, MediaRuntime::loadOptionalTranscodeProfileAuthority)).isNull();
        }
    }

    @Test
    void postgresOwnerRecordReaderIsRegisteredWithTheExistingRuntimeComposition() {
        assertThat(java.util.ServiceLoader.load(MediaTranscodeProfileAuthority.class).stream()
                .map(provider -> provider.type().getName()))
                .contains("com.ghatana.media.provider.aws.PostgresqlMediaTranscodeProfileAuthority");
    }

    @Test
    void missingProfileAuthorityRejectsCanonicalTranscodeBeforeSourceOrJobEffects(@TempDir Path directory)
            throws Exception {
        MediaArtifactStore artifactStore = mock(MediaArtifactStore.class);
        MediaJobStore jobStore = mock(MediaJobStore.class);
        when(jobStore.durable()).thenReturn(true);
        when(jobStore.supportsAtomicAcceptedLifecycleEvent()).thenReturn(true);
        when(jobStore.recoverableAfter(org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.isNull())).thenReturn(List.of());
        try (MediaRuntime runtime = runtime(directory, null, "dev", artifactStore, jobStore)) {
            var request = MediaCanonicalJobSubmitRequest.parseTranscode(JsonMapper.builder().build()
                    .writeValueAsBytes(transcodeIntent()));
            var response = runtime.submitCanonicalTranscodeJob(request,
                    new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                            "tenant-a", "principal-a", Clock.systemUTC().instant(),
                            MediaVerifiedIdentityContracts.AssuranceSource.DEV_ISSUED));

            assertThat(response.get("outcome")).isEqualTo("REJECTED");
            assertThat(((Map<?, ?>) response.get("error")).get("code")).isEqualTo("PROFILE_NOT_ADMITTED");
            verifyNoInteractions(artifactStore);
            verify(jobStore, never()).findByRequest("tenant-a", "production-denial-test");
            verify(jobStore, never()).createTranscodeJob(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        }
    }

    @Test
    void requiredWorkloadDelegationRejectsCanonicalTranscodeWithoutBearerOrWorkspaceBeforeStoreEffects(
            @TempDir Path directory) throws Exception {
        MediaArtifactStore artifactStore = mock(MediaArtifactStore.class);
        MediaJobStore jobStore = mock(MediaJobStore.class);
        when(jobStore.durable()).thenReturn(true);
        when(jobStore.supportsAtomicAcceptedLifecycleEvent()).thenReturn(true);
        when(jobStore.recoverableAfter(org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.isNull())).thenReturn(List.of());
        AtomicInteger createCalls = new AtomicInteger();
        AtomicInteger resolveCalls = new AtomicInteger();
        MediaJobWorkloadDelegation delegation = new MediaJobWorkloadDelegation(
                new WorkloadDelegationGateway() {
                    @Override public boolean isEnabled() { return true; }
                    @Override public Optional<Outcome> create(CreateRequest request, String userBearerToken) {
                        createCalls.incrementAndGet();
                        return Optional.empty();
                    }
                    @Override public Optional<Outcome> resolve(ResolveRequest request, String workerBearerToken) {
                        resolveCalls.incrementAndGet();
                        return Optional.empty();
                    }
                },
                new MediaJobWorkloadDelegation.WorkerTokenSource() {
                    @Override public boolean ready() { return true; }
                    @Override public String currentToken() { return "test-worker-token"; }
                }, Clock.systemUTC());
        try (MediaRuntime runtime = runtime(directory, null, "dev", artifactStore, jobStore, delegation)) {
            var request = MediaCanonicalJobSubmitRequest.parseTranscode(JsonMapper.builder().build()
                    .writeValueAsBytes(transcodeIntent()));
            var response = runtime.submitCanonicalTranscodeJob(request,
                    new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                            "tenant-a", "principal-a", Clock.systemUTC().instant(),
                            MediaVerifiedIdentityContracts.AssuranceSource.DEV_ISSUED),
                    "workspace-a");

            assertThat(response.get("outcome")).isEqualTo("REJECTED");
            assertThat(((Map<?, ?>) response.get("error")).get("code"))
                    .isEqualTo("WORKLOAD_USER_BEARER_REQUIRED");
            verifyNoInteractions(artifactStore);
            verify(jobStore, never()).findByRequest("tenant-a", "production-denial-test");
            verify(jobStore, never()).createTranscodeJob(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
            assertThat(createCalls).hasValue(0);
            assertThat(resolveCalls).hasValue(0);
        }
    }

    @Test
    void oneReadyAuthorityIsSelectedAndOwnedByRuntime(@TempDir Path directory) throws Exception {
        ReadyAuthority.closeCount.set(0);
        try (var loader = serviceLoader(directory, ReadyAuthority.class)) {
            MediaTranscodeProfileAuthority selected = withLoader(
                    loader, MediaRuntime::loadOptionalTranscodeProfileAuthority);
            assertThat(selected).isSameAs(ReadyAuthority.lastInstance);

            try (MediaRuntime runtime = runtime(directory, selected)) {
                assertThat(ReadyAuthority.closeCount).hasValue(0);
            }
            assertThat(ReadyAuthority.closeCount).hasValue(1);
        }
    }

    @Test
    void ambiguousOrUnreadyAuthoritiesAreClosedAndNotSelected(@TempDir Path directory) throws Exception {
        ReadyAuthority.closeCount.set(0);
        SecondReadyAuthority.closeCount.set(0);
        try (var loader = serviceLoader(directory, ReadyAuthority.class, SecondReadyAuthority.class)) {
            assertThat(withLoader(loader, MediaRuntime::loadOptionalTranscodeProfileAuthority)).isNull();
        }
        assertThat(ReadyAuthority.closeCount).hasValue(1);
        assertThat(SecondReadyAuthority.closeCount).hasValue(1);

        UnreadyAuthority.closeCount.set(0);
        try (var loader = serviceLoader(directory, UnreadyAuthority.class)) {
            assertThat(withLoader(loader, MediaRuntime::loadOptionalTranscodeProfileAuthority)).isNull();
        }
        assertThat(UnreadyAuthority.closeCount).hasValue(1);
    }

    @Test
    void productionLikeRuntimeRejectsCanonicalTranscodeBeforeCallingFixtureAuthority(@TempDir Path directory)
            throws Exception {
        ReadyAuthority.resolveCount.set(0);
        ReadyAuthority authority = new ReadyAuthority();
        try (MediaRuntime runtime = runtime(directory, authority, "production")) {
            Map<String, Object> response = runtime.submitCanonicalTranscodeJob(
                    MediaCanonicalJobSubmitRequest.parseTranscode(JsonMapper.builder().build()
                            .writeValueAsBytes(transcodeIntent())),
                    new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                            "tenant-a", "principal-a", Clock.systemUTC().instant(),
                            MediaVerifiedIdentityContracts.AssuranceSource.DEV_ISSUED));
            assertThat(response.get("outcome")).isEqualTo("REJECTED");
            assertThat(((Map<?, ?>) response.get("error")).get("code")).isEqualTo("NOT_ADMITTED");
            assertThat(ReadyAuthority.resolveCount).hasValue(0);
        }
    }

    @Test
    void succeededReconciliationReceiptWithoutManifestEvidenceCannotReturnSuccess(@TempDir Path directory) {
        String fingerprint = "a".repeat(64);
        Instant now = Clock.systemUTC().instant();
        var source = new MediaArtifactVersionReference("source-1", "source-v1");
        var inputs = new MediaTranscodeSubmissionSnapshot.Inputs("accepted-media-artifact", source, null,
                "profile-1", "1", "destination-1", "delivery-profile-1", List.of(source.canonicalRef()));
        var snapshot = new MediaTranscodeSubmissionSnapshot(
                MediaTranscodeSubmissionSnapshot.SCHEMA_VERSION, "tenant-a", "principal-a", "job-a", "submit-a",
                MediaTranscodeSubmissionSnapshot.OPERATION_REF, MediaTranscodeSubmissionSnapshot.OPERATION_VERSION,
                "sha256:" + fingerprint, MediaTranscodeSubmissionSnapshot.CAPABILITY_REF,
                "profile-1", "1", "profile-version-1", "delivery", "delivery-purpose-1", "sha256:" + fingerprint,
                inputs);
        var job = new ProcessingJob("job-a", "submit-a", "tenant-a", "principal-a", source.artifactId(),
                JobType.TRANSCODE, "provider-1", JobStatus.OUTCOME_UNKNOWN, now, now, null, Map.of(), "", 7,
                "sha256:" + fingerprint, "sha256:" + fingerprint, MediaTranscodeSubmissionSnapshot.OPERATION_REF,
                MediaTranscodeSubmissionSnapshot.OPERATION_VERSION);
        var attempt = new ProcessingAttempt("tenant-a", "job-a", "submit-a", 1, 1, fingerprint,
                "provider-1", "provider-operation-1", "provider-receipt-1", AttemptFinality.UNKNOWN,
                "", "", now, AttemptExecutionKind.PROVIDER, "");
        var incompleteReceipt = new TranscodeReconciliationReceipt(
                "SUCCEEDED", "media.operation-slice.reconcile-job-outcome", "reconcile-a", "sha256:" + fingerprint,
                "reconciliation-receipt-1", "accepted-snapshot-1", "sha256:" + fingerprint,
                "attempt-1", 8, new MediaArtifactVersionReference("output-1", "output-v1").canonicalRef(),
                "media-transcode-package-registration:v1:upload-1",
                "", "", "", "", "");
        String manifestDigest = "sha256:" + "b".repeat(64);
        var malformedOutputReferenceReceipt = new TranscodeReconciliationReceipt(
                "SUCCEEDED", "media.operation-slice.reconcile-job-outcome", "reconcile-a", "sha256:" + fingerprint,
                "reconciliation-receipt-2", "accepted-snapshot-1", "sha256:" + fingerprint,
                "attempt-1", 8, "not-a-canonical-artifact-reference", "media-transcode-package-registration:v1:upload-1",
                "media-transcode-output-manifest:v1:" + "b".repeat(64), manifestDigest,
                "media-job/T05:fence-1", "media-job-revision:v1:job-a:8",
                "media-job-terminal-readback:v1:" + "c".repeat(64));

        MediaArtifactStore artifactStore = mock(MediaArtifactStore.class);
        MediaJobStore jobStore = mock(MediaJobStore.class);
        when(jobStore.durable()).thenReturn(true);
        when(jobStore.find("tenant-a", "job-a")).thenReturn(Optional.of(job));
        when(jobStore.findTranscodeSubmissionSnapshot("tenant-a", "job-a")).thenReturn(Optional.of(snapshot));
        when(jobStore.findProcessingAttempt("tenant-a", "job-a", 1)).thenReturn(Optional.of(attempt));
        when(jobStore.findCurrentTranscodeReconciliation(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(
                        Optional.of(incompleteReceipt), Optional.of(malformedOutputReferenceReceipt));

        try (MediaRuntime runtime = runtime(directory, null, "dev", artifactStore, jobStore)) {
            var authenticated = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                    "tenant-a", "principal-a", now, MediaVerifiedIdentityContracts.AssuranceSource.DEV_ISSUED);
            for (int attemptNumber = 0; attemptNumber < 2; attemptNumber++) {
                assertThatThrownBy(() -> runtime.reconcileCanonicalTranscodeJob(
                        new MediaCanonicalJobReconcileRequest("job-a", "reconcile-a", 7), authenticated))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("recovered output could not be safely finalized")
                        .hasRootCauseMessage("Durable reconciliation receipt is incomplete");
            }
            verifyNoInteractions(artifactStore);
        }
    }

    @Test
    void delegationRequiredBlocksExistingSuccessfulTranscodeReceiptDisclosure(@TempDir Path directory) {
        SuccessfulTranscodeReceipt fixture = successfulTranscodeReceipt();
        MediaArtifactStore artifactStore = mock(MediaArtifactStore.class);
        MediaJobStore jobStore = transcodeReceiptStore(fixture);
        AtomicInteger resolveCalls = new AtomicInteger();
        MediaJobWorkloadDelegation delegation = new MediaJobWorkloadDelegation(
                new WorkloadDelegationGateway() {
                    @Override public boolean isEnabled() { return true; }
                    @Override public Optional<Outcome> create(CreateRequest request, String userBearerToken) {
                        return Optional.empty();
                    }
                    @Override public Optional<Outcome> resolve(ResolveRequest request, String workerBearerToken) {
                        resolveCalls.incrementAndGet();
                        return Optional.empty();
                    }
                },
                new MediaJobWorkloadDelegation.WorkerTokenSource() {
                    @Override public boolean ready() { return true; }
                    @Override public String currentToken() { return "test-worker-token"; }
                },
                Clock.systemUTC());

        try (MediaRuntime runtime = runtime(directory, null, "dev", artifactStore, jobStore, delegation)) {
            assertThatThrownBy(() -> runtime.reconcileCanonicalTranscodeJob(
                    fixture.request(), fixture.authenticated()))
                    .isInstanceOf(SecurityException.class)
                    .hasMessage("Shared has no admitted operation scope for this typed transcode route");

            verify(jobStore, never()).find(fixture.job().tenantId(), fixture.job().jobId());
            verify(jobStore, never()).findCurrentTranscodeReconciliation(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any());
            verifyNoInteractions(artifactStore);
            assertThat(resolveCalls).hasValue(0);
        }
    }

    @Test
    void existingSuccessfulTranscodeReceiptStillFastReturnsWithoutRequiredDelegation(@TempDir Path directory) {
        SuccessfulTranscodeReceipt fixture = successfulTranscodeReceipt();
        MediaArtifactStore artifactStore = mock(MediaArtifactStore.class);
        MediaJobStore jobStore = transcodeReceiptStore(fixture);

        try (MediaRuntime runtime = runtime(directory, null, "dev", artifactStore, jobStore)) {
            Map<String, Object> response = runtime.reconcileCanonicalTranscodeJob(
                    fixture.request(), fixture.authenticated());

            assertThat(response).containsEntry("outcome", "SUCCEEDED")
                    .containsEntry("jobId", fixture.job().jobId());
            assertThat(response.get("outputs")).isEqualTo(List.of(Map.of(
                    "artifactVersionRef", fixture.receipt().outputVersionRef())));
            verify(jobStore).findCurrentTranscodeReconciliation(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any());
            verifyNoInteractions(artifactStore);
        }
    }

    private static MediaJobStore transcodeReceiptStore(SuccessfulTranscodeReceipt fixture) {
        MediaJobStore jobStore = mock(MediaJobStore.class);
        when(jobStore.durable()).thenReturn(true);
        when(jobStore.recoverableAfter(org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.isNull())).thenReturn(List.of());
        when(jobStore.find(fixture.job().tenantId(), fixture.job().jobId())).thenReturn(Optional.of(fixture.job()));
        when(jobStore.findTranscodeSubmissionSnapshot(fixture.job().tenantId(), fixture.job().jobId()))
                .thenReturn(Optional.of(fixture.snapshot()));
        when(jobStore.findProcessingAttempt(fixture.job().tenantId(), fixture.job().jobId(), 1))
                .thenReturn(Optional.of(fixture.attempt()));
        when(jobStore.findCurrentTranscodeReconciliation(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(Optional.of(fixture.receipt()));
        return jobStore;
    }

    private static SuccessfulTranscodeReceipt successfulTranscodeReceipt() {
        String fingerprint = "a".repeat(64);
        Instant now = Clock.systemUTC().instant();
        var source = new MediaArtifactVersionReference("source-1", "source-v1");
        var inputs = new MediaTranscodeSubmissionSnapshot.Inputs("accepted-media-artifact", source, null,
                "profile-1", "1", "destination-1", "delivery-profile-1", List.of(source.canonicalRef()));
        var snapshot = new MediaTranscodeSubmissionSnapshot(
                MediaTranscodeSubmissionSnapshot.SCHEMA_VERSION, "tenant-a", "principal-a", "job-a", "submit-a",
                MediaTranscodeSubmissionSnapshot.OPERATION_REF, MediaTranscodeSubmissionSnapshot.OPERATION_VERSION,
                "sha256:" + fingerprint, MediaTranscodeSubmissionSnapshot.CAPABILITY_REF,
                "profile-1", "1", "profile-version-1", "delivery", "delivery-purpose-1", "sha256:" + fingerprint,
                inputs);
        var job = new ProcessingJob("job-a", "submit-a", "tenant-a", "principal-a", source.artifactId(),
                JobType.TRANSCODE, "provider-1", JobStatus.OUTCOME_UNKNOWN, now, now, null, Map.of(), "", 7,
                "sha256:" + fingerprint, "sha256:" + fingerprint, MediaTranscodeSubmissionSnapshot.OPERATION_REF,
                MediaTranscodeSubmissionSnapshot.OPERATION_VERSION);
        var attempt = new ProcessingAttempt("tenant-a", "job-a", "submit-a", 1, 1, fingerprint,
                "provider-1", "provider-operation-1", "provider-receipt-1", AttemptFinality.UNKNOWN,
                "", "", now, AttemptExecutionKind.PROVIDER, "");
        String manifestDigest = "sha256:" + "b".repeat(64);
        var receipt = new TranscodeReconciliationReceipt(
                "SUCCEEDED", "media.operation-slice.reconcile-job-outcome", "reconcile-a", "sha256:" + fingerprint,
                "reconciliation-receipt-1", "accepted-snapshot-1", "sha256:" + fingerprint,
                "attempt-1", 8, new MediaArtifactVersionReference("output-1", "output-v1").canonicalRef(),
                "media-transcode-package-registration:v1:upload-1",
                "media-transcode-output-manifest:v1:" + "b".repeat(64), manifestDigest,
                "media-job/T05:fence-1", "media-job-revision:v1:job-a:8",
                "media-job-terminal-readback:v1:" + "c".repeat(64));
        return new SuccessfulTranscodeReceipt(job, snapshot, attempt, receipt,
                new MediaCanonicalJobReconcileRequest("job-a", "reconcile-a", 7),
                new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                        "tenant-a", "principal-a", now, MediaVerifiedIdentityContracts.AssuranceSource.DEV_ISSUED));
    }

    private record SuccessfulTranscodeReceipt(
            ProcessingJob job,
            MediaTranscodeSubmissionSnapshot snapshot,
            ProcessingAttempt attempt,
            TranscodeReconciliationReceipt receipt,
            MediaCanonicalJobReconcileRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) { }

    private static URLClassLoader serviceLoader(Path root, Class<?>... providers) throws Exception {
        Path services = Files.createDirectories(root.resolve("META-INF/services"));
        if (providers.length > 0) {
            Files.writeString(services.resolve(SERVICE.substring("META-INF/services/".length())),
                    java.util.Arrays.stream(providers).map(Class::getName)
                            .collect(java.util.stream.Collectors.joining("\n")));
        }
        ClassLoader parent = MediaRuntimeTranscodeProfileAuthorityCompositionTest.class.getClassLoader();
        return new URLClassLoader(new URL[] {root.toUri().toURL()}, parent) {
            @Override public Enumeration<URL> getResources(String name) throws IOException {
                if (SERVICE.equals(name)) return findResources(name);
                return super.getResources(name);
            }
        };
    }

    private static <T> T withLoader(URLClassLoader loader, java.util.function.Supplier<T> action) {
        Thread caller = Thread.currentThread();
        ClassLoader previous = caller.getContextClassLoader();
        try {
            caller.setContextClassLoader(loader);
            return action.get();
        } finally {
            caller.setContextClassLoader(previous);
        }
    }

    private static MediaRuntime runtime(Path root, MediaTranscodeProfileAuthority authority) {
        return runtime(root, authority, "dev");
    }

    private static MediaRuntime runtime(Path root, MediaTranscodeProfileAuthority authority, String environment) {
        return runtime(root, authority, environment,
                new LocalMediaRuntimeSupport.FileArtifactStore(root.resolve("artifacts")),
                new LocalMediaRuntimeSupport.JobStore());
    }

    private static MediaRuntime runtime(Path root, MediaTranscodeProfileAuthority authority, String environment,
                                        MediaArtifactStore artifactStore, MediaJobStore jobStore) {
        return runtime(root, authority, environment, artifactStore, jobStore, null);
    }

    private static MediaRuntime runtime(Path root, MediaTranscodeProfileAuthority authority, String environment,
                                        MediaArtifactStore artifactStore, MediaJobStore jobStore,
                                        MediaJobWorkloadDelegation workloadDelegation) {
        boolean productionLike = "production".equalsIgnoreCase(environment);
        return new MediaRuntime(
                new MediaRuntimeConfig(true, environment, 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(5), 1, productionLike ? "fixture-artifacts" : "",
                        productionLike ? "fixture-jobs" : "", !productionLike, false, root),
                artifactStore,
                jobStore,
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(5)),
                MediaLifecyclePublisher.disabled(), List.of(), List.of(), List.of(),
                null, null, Clock.systemUTC(), null, MediaNativeLifecycleFeedService.unavailable(), null,
                authority, workloadDelegation);
    }

    private static Map<String, Object> transcodeIntent() {
        var request = new LinkedHashMap<String, Object>();
        request.put("operationRef", "media.operation.job.submit.v1");
        request.put("operationVersion", 1);
        request.put("capabilityRef", "media.deliver.transcode");
        request.put("targetOperationRef", "media.operation.capability.media-deliver-transcode");
        request.put("targetOperationVersion", 1);
        request.put("requestId", "production-denial-test");
        request.put("typedInputs", List.of(
                Map.of("artifactType", "accepted-media-artifact-or-composition",
                        "payload", Map.of("kind", "accepted-media-artifact", "artifactId", "source-1",
                                "versionId", "source-v1")),
                Map.of("artifactType", "requested-delivery-profile-and-destination",
                        "payload", Map.of("profileId", "media.dev.transcode.flac-8khz-mono",
                                "profileVersion", "1"))));
        request.put("parameters", Map.of(
                "destinationRef", "delivery-destination:media.dev.private-artifact-registration:1",
                "deliveryProfileRef", "delivery-profile:media.dev.transcode.flac-8khz-mono:1",
                "expectedSourceVersionRefs", List.of(
                        new MediaArtifactVersionReference("source-1", "source-v1").canonicalRef())));
        request.put("profile", Map.of("profileRef", "codec@v1", "profileVersion", "v1",
                "profileVersionRef", "codec@v1", "configurationDigest", "sha256:" + "a".repeat(64)));
        request.put("fallbackPolicy", Map.of("mode", "DENY", "alternatives", List.of()));
        request.put("deadline", Map.of("maximumDurationMs", 2_000));
        request.put("resourceBudget", Map.of("maximumInputBytes", 1_024, "maximumOutputBytes", 1_024,
                "maximumAttempts", 1, "maximumCostUnits", 1));
        request.put("purpose", "delivery");
        request.put("purposeRef", "delivery-purpose@v1");
        return request;
    }

    public static final class ReadyAuthority extends TestAuthority {
        static volatile ReadyAuthority lastInstance;
        static final AtomicInteger closeCount = new AtomicInteger();
        static final AtomicInteger resolveCount = new AtomicInteger();
        public ReadyAuthority() { lastInstance = this; }
        @Override public boolean ready() { return true; }
        @Override public Decision resolve(MediaTranscodeSubmissionSnapshot.Inputs inputs,
                MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
            resolveCount.incrementAndGet();
            return null;
        }
        @Override public void close() { closeCount.incrementAndGet(); }
    }

    public static final class SecondReadyAuthority extends TestAuthority {
        static final AtomicInteger closeCount = new AtomicInteger();
        @Override public boolean ready() { return true; }
        @Override public void close() { closeCount.incrementAndGet(); }
    }

    public static final class UnreadyAuthority extends TestAuthority {
        static final AtomicInteger closeCount = new AtomicInteger();
        @Override public boolean ready() { return false; }
        @Override public void close() { closeCount.incrementAndGet(); }
    }

    public abstract static class TestAuthority implements MediaTranscodeProfileAuthority {
        @Override public Decision resolve(MediaTranscodeSubmissionSnapshot.Inputs inputs,
                MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) { return null; }
        @Override public Decision revalidate(Decision expected, MediaTranscodeSubmissionSnapshot.Inputs inputs,
                MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) { return null; }
    }
}
