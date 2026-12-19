package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.WorkloadDelegationGateway;
import com.ghatana.governance.PolicyAuditSink;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaTranscodeProfileAuthority;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts;
import com.ghatana.media.runtime.internal.MediaPolicyAuditSinkHealth;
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
import com.sun.net.httpserver.HttpExchange;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.Set;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;

class MediaRuntimeTranscodeProfileAuthorityCompositionTest {
    private static final String SERVICE = "META-INF/services/"
            + MediaTranscodeProfileAuthority.class.getName();

    @Test
    void newTranscodeUsesAtomicallyBoundWorkspaceButStillRequiresLiveDelegation(@TempDir Path directory)
            throws Exception {
        var candidate = MediaDevTranscodeProfileCatalog.PXD_291_FLAC_8KHZ_MONO;
        var request = MediaCanonicalJobSubmitRequest.parseTranscode(JsonMapper.builder().build()
                .writeValueAsBytes(transcodeIntent()));
        Instant now = Instant.now();
        var artifact = new com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact(
                "tenant-a", "principal-a", "source-1", "source-v1", "source.wav", "audio/wav", 100,
                "a".repeat(64), "object-1", "INTERNAL", now, now.plusSeconds(300), Map.of());
        var artifacts = mock(MediaArtifactStore.class);
        when(artifacts.artifact("tenant-a", request.inputs().source())).thenReturn(Optional.of(artifact));
        var jobs = mock(MediaJobStore.class);
        when(jobs.durable()).thenReturn(true);
        when(jobs.supportsAtomicAcceptedLifecycleEvent()).thenReturn(true);
        when(jobs.supportsWorkloadDelegationReferences()).thenReturn(true);
        when(jobs.recoverableAfter(anyInt(), any())).thenReturn(List.of());
        var acceptedJob = new AtomicReference<com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob>();
        var acceptedSnapshot = new AtomicReference<MediaTranscodeSubmissionSnapshot>();
        var acceptedReservation = new AtomicReference<MediaTranscodeSubmissionSnapshot.ReservationFacts>();
        when(jobs.createTranscodeJob(any(), anyString(), any(), any(), any(), anyString()))
                .thenAnswer(call -> {
                    acceptedJob.set(call.getArgument(0));
                    acceptedSnapshot.set(call.getArgument(2));
                    acceptedReservation.set(call.getArgument(3));
                    return acceptedJob.get();
                });
        when(jobs.persistWorkloadDelegationBinding(anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(Optional.of(new MediaJobStore.WorkloadDelegationBinding("delegation-reference-12345", "workspace-a")));
        var profile = mock(MediaTranscodeProfileAuthority.class);
        when(profile.resolve(any(), any())).thenReturn(new MediaTranscodeProfileAuthority.Decision(
                candidate.profileId(), candidate.profileVersion(), "codec@v1", "v1", "codec@v1",
                "sha256:" + "a".repeat(64), "sha256:" + "b".repeat(64), candidate.destinationRef(),
                candidate.destinationClassification(), "profile-decision", now.plusSeconds(300), 1024, 1024, 1, 1, 2000));
        var rights = mock(MediaSourceAuthorizationContracts.Authority.class);
        var evidence = mock(MediaSourceAuthorizationContracts.Evidence.class);
        when(evidence.matches(any())).thenReturn(true);
        when(evidence.currentAt(any())).thenReturn(true);
        when(evidence.humanConsentDisposition()).thenReturn(MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT);
        when(evidence.rightsDecisionId()).thenReturn("rights-decision");
        when(evidence.policyDecisionId()).thenReturn("policy-decision");
        when(rights.resolve(any(), any())).thenReturn(new MediaSourceAuthorizationContracts.Decision(
                MediaSourceAuthorizationContracts.Status.ALLOWED, evidence));
        var gateway = mock(WorkloadDelegationGateway.class);
        when(gateway.isEnabled()).thenReturn(true);
        when(gateway.create(any(), anyString())).thenAnswer(call -> {
            WorkloadDelegationGateway.CreateRequest create = call.getArgument(0);
            Instant checked = Instant.now();
            return Optional.of(new WorkloadDelegationGateway.Outcome(WorkloadDelegationGateway.Decision.ALLOWED,
                    "delegation-reference-12345", create.jobId(), create.attempt(), create.operationRef(),
                    create.operationVersion(), create.operationScope(), "revision-1", checked, checked.plusSeconds(60)));
        });
        when(gateway.resolve(any(), anyString())).thenReturn(Optional.of(WorkloadDelegationGateway.Outcome.denied(
                WorkloadDelegationGateway.Decision.DENIED)));
        var delegation = new MediaJobWorkloadDelegation(gateway, new MediaJobWorkloadDelegation.WorkerTokenSource() {
            @Override public boolean ready() { return true; }
            @Override public String currentToken() { return "worker-token"; }
        }, Clock.systemUTC());
        var provider = new MediaDevFfmpegTranscodeProvider(Path.of("/bin/true"), Path.of("/bin/true"), directory, null);
        try (var runtime = new MediaRuntime(new MediaRuntimeConfig(true, "dev", 8093, 1024, 64, 1024,
                Duration.ofSeconds(5), 1, "", "", true, false, directory), artifacts, jobs,
                new LocalMediaRuntimeSupport.StreamStore(), null, MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(5)),
                MediaLifecyclePublisher.disabled(), List.of(provider), List.of(), List.of(), rights, null,
                Clock.systemUTC(), null, MediaNativeLifecycleFeedService.unavailable(), null, profile, delegation)) {
            var response = runtime.submitCanonicalTranscodeJob(request,
                    new MediaSourceAuthorizationContracts.AuthenticatedPrincipal("tenant-a", "principal-a", now,
                            MediaVerifiedIdentityContracts.AssuranceSource.DEV_ISSUED), "workspace-a", "user-token");
            verify(jobs, never()).lifecycleWorkspaceId(anyString(), anyString());
            verify(gateway, times(1)).create(any(), anyString());
            verify(gateway, times(1)).resolve(any(), anyString());
            assertThat(response.get("outcome")).isNotEqualTo("ACCEPTED");

            when(jobs.findByRequest("tenant-a", request.requestId())).thenReturn(Optional.of(acceptedJob.get()));
            when(jobs.findTranscodeSubmissionSnapshot("tenant-a", acceptedJob.get().jobId()))
                    .thenReturn(Optional.of(acceptedSnapshot.get()));
            when(jobs.findTranscodeReservationFacts("tenant-a", acceptedJob.get().jobId()))
                    .thenReturn(Optional.of(acceptedReservation.get()));
            when(jobs.lifecycleWorkspaceId("tenant-a", acceptedJob.get().jobId())).thenReturn(Optional.of("workspace-b"));
            var authenticated = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                    "tenant-a", "principal-a", now, MediaVerifiedIdentityContracts.AssuranceSource.DEV_ISSUED);
            var conflict = runtime.submitCanonicalTranscodeJob(request, authenticated, "workspace-a", "user-token");
            assertThat(conflict.get("outcome")).isEqualTo("REJECTED");
            assertThat(((Map<?, ?>) conflict.get("error")).get("code")).isEqualTo("IDEMPOTENCY_CONFLICT");
            verify(jobs, times(1)).lifecycleWorkspaceId("tenant-a", acceptedJob.get().jobId());
            verify(gateway, times(1)).create(any(), anyString());

            when(jobs.lifecycleWorkspaceId("tenant-a", acceptedJob.get().jobId())).thenReturn(Optional.of("workspace-a"));
            runtime.submitCanonicalTranscodeJob(request, authenticated, "workspace-a", "user-token");
            verify(jobs, times(2)).lifecycleWorkspaceId("tenant-a", acceptedJob.get().jobId());
            verify(gateway, times(2)).create(any(), anyString());
            verify(gateway, times(2)).resolve(any(), anyString());
        }
    }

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
    void successfulStoredReceiptMustContainExactManifestBeforeReturning(@TempDir Path directory) throws Exception {
        SuccessfulTranscodeReceipt fixture = successfulTranscodeReceipt();
        String manifestDigest = "sha256:" + "b".repeat(64);
        var incompleteReceipt = new TranscodeReconciliationReceipt(
                "SUCCEEDED", "media.operation-slice.reconcile-job-outcome", fixture.request().requestId(),
                fixture.receipt().requestFingerprint(), fixture.receipt().receiptRef(),
                fixture.receipt().acceptedSnapshotRef(), fixture.receipt().originalSubmissionFingerprint(),
                fixture.receipt().resolvedAttemptId(), fixture.receipt().jobVersion(),
                fixture.receipt().outputVersionRef(), fixture.receipt().packageRegistrationReceiptRef(),
                "", "", "", "", "");
        var malformedOutputReferenceReceipt = new TranscodeReconciliationReceipt(
                "SUCCEEDED", "media.operation-slice.reconcile-job-outcome", fixture.request().requestId(),
                fixture.receipt().requestFingerprint(), fixture.receipt().receiptRef(),
                fixture.receipt().acceptedSnapshotRef(), fixture.receipt().originalSubmissionFingerprint(),
                fixture.receipt().resolvedAttemptId(), fixture.receipt().jobVersion(),
                "not-a-canonical-artifact-reference", fixture.receipt().packageRegistrationReceiptRef(),
                "media-transcode-output-manifest:v1:" + "b".repeat(64), manifestDigest,
                "media-job/T05:fence-1", "media-job-revision:v1:job-a:8",
                "media-job-terminal-readback:v1:" + "c".repeat(64));
        MediaArtifactStore artifactStore = mock(MediaArtifactStore.class);
        MediaJobStore jobStore = transcodeReceiptStore(fixture);
        when(jobStore.findCurrentTranscodeReconciliation(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(
                        Optional.of(incompleteReceipt), Optional.of(malformedOutputReferenceReceipt));
        MediaSharedPolicyRuntime policyRuntime = reconciliationPolicy(directory, fixture.job().jobId());

        try (MediaRuntime runtime = runtime(directory, null, "dev", artifactStore, jobStore,
                null, policyRuntime)) {
            for (int attemptNumber = 0; attemptNumber < 2; attemptNumber++) {
                assertThatThrownBy(() -> runtime.reconcileCanonicalTranscodeJob(
                        fixture.request(), fixture.authenticated()))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("recovered output could not be safely finalized")
                        .hasRootCauseMessage("Durable reconciliation receipt is incomplete");
            }
            verifyNoInteractions(artifactStore);
        }
    }

    @Test
    void reconciliationRejectsProviderAttemptWithMismatchedAcceptedBindingBeforeReceiptReadback(
            @TempDir Path directory) throws Exception {
        SuccessfulTranscodeReceipt fixture = successfulTranscodeReceipt();
        ProcessingAttempt wrongProvider = new ProcessingAttempt(
                fixture.attempt().tenantId(), fixture.attempt().jobId(), fixture.attempt().requestId(),
                fixture.attempt().attemptNumber(), fixture.attempt().fencingToken(),
                fixture.attempt().requestFingerprint(), "different-provider",
                fixture.attempt().providerOperationId(), fixture.attempt().providerReceiptId(),
                fixture.attempt().finality(), fixture.attempt().resultDigest(), fixture.attempt().provenanceDigest(),
                fixture.attempt().observedAt(), fixture.attempt().executionKind(), fixture.attempt().outputSlotId());
        ProcessingAttempt wrongFingerprint = new ProcessingAttempt(
                fixture.attempt().tenantId(), fixture.attempt().jobId(), fixture.attempt().requestId(),
                fixture.attempt().attemptNumber(), fixture.attempt().fencingToken(), "d".repeat(64),
                fixture.attempt().providerId(), fixture.attempt().providerOperationId(),
                fixture.attempt().providerReceiptId(), fixture.attempt().finality(), fixture.attempt().resultDigest(),
                fixture.attempt().provenanceDigest(), fixture.attempt().observedAt(),
                fixture.attempt().executionKind(), fixture.attempt().outputSlotId());
        MediaArtifactStore artifactStore = mock(MediaArtifactStore.class);
        MediaJobStore jobStore = transcodeReceiptStore(fixture);
        when(jobStore.findProcessingAttempt(fixture.job().tenantId(), fixture.job().jobId(), 1))
                .thenReturn(Optional.of(wrongProvider), Optional.of(wrongFingerprint));
        MediaSharedPolicyRuntime policyRuntime = reconciliationPolicy(directory, fixture.job().jobId());

        try (MediaRuntime runtime = runtime(directory, null, "dev", artifactStore, jobStore,
                null, policyRuntime)) {
            for (int retry = 0; retry < 2; retry++) {
                assertThatThrownBy(() -> runtime.reconcileCanonicalTranscodeJob(
                        fixture.request(), fixture.authenticated()))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("recovered output could not be safely finalized")
                        .hasRootCauseMessage("exact accepted provider attempt is unavailable");
            }
            verify(jobStore, never()).findCurrentTranscodeReconciliation(any(), any(), any());
            verifyNoInteractions(artifactStore);
        }
    }

    @Test
    void providerFinalityWaitRestoresInterruptStatus() throws Exception {
        var pending = new CompletableFuture<com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptObservation>();
        AtomicBoolean interruptRestored = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            Thread.currentThread().interrupt();
            try {
                MediaRuntime.awaitProviderFinalityObservation(pending);
                failure.set(new AssertionError("interrupted finality wait unexpectedly returned"));
            } catch (InterruptedException expected) {
                interruptRestored.set(Thread.currentThread().isInterrupted());
            } catch (Throwable unexpected) {
                failure.set(unexpected);
            }
        }, "transcode-finality-interrupt-test");

        waiter.start();
        waiter.join(1_000);

        assertThat(waiter.isAlive()).isFalse();
        assertThat(failure.get()).isNull();
        assertThat(interruptRestored).isTrue();
    }

    @Test
    void workloadDelegationIsNotReusedWhenReplayingUnderCurrentJobPolicy(@TempDir Path directory) throws Exception {
        SuccessfulTranscodeReceipt fixture = successfulTranscodeReceipt();
        MediaArtifactStore artifactStore = mock(MediaArtifactStore.class);
        MediaJobStore jobStore = transcodeReceiptStore(fixture);
        MediaSharedPolicyRuntime policyRuntime = reconciliationPolicy(directory, fixture.job().jobId());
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

        try (MediaRuntime runtime = runtime(directory, null, "dev", artifactStore, jobStore,
                delegation, policyRuntime)) {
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
            assertThat(resolveCalls).hasValue(0);
        }
    }

    @Test
    void existingSuccessfulTranscodeReceiptReplaysWithCurrentJobPolicy(@TempDir Path directory) throws Exception {
        SuccessfulTranscodeReceipt fixture = successfulTranscodeReceipt();
        MediaArtifactStore artifactStore = mock(MediaArtifactStore.class);
        MediaJobStore jobStore = transcodeReceiptStore(fixture);
        MediaSharedPolicyRuntime policyRuntime = reconciliationPolicy(directory, fixture.job().jobId());

        try (MediaRuntime runtime = runtime(directory, null, "dev", artifactStore, jobStore,
                null, policyRuntime)) {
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

    @Test
    void reconciliationRouteReplaysTerminalReceiptAfterRuntimeReconstructionAndRejectsWrongTenant(
            @TempDir Path directory) throws Exception {
        SuccessfulTranscodeReceipt fixture = successfulTranscodeReceipt();
        MediaArtifactStore artifactStore = mock(MediaArtifactStore.class);
        MediaJobStore jobStore = transcodeReceiptStore(fixture);
        when(artifactStore.ready()).thenReturn(true);
        when(jobStore.ready()).thenReturn(true);
        when(jobStore.supportsAtomicAcceptedLifecycleEvent()).thenReturn(true);
        when(jobStore.supportsAtomicCancellationRequestLifecycleIntent()).thenReturn(true);
        var readinessProcessingProvider = readinessProcessingProvider();
        var readinessStreamingProvider = readinessStreamingProvider();
        String requestBody = "{\"requestId\":\"reconcile-a\",\"expectedJobVersion\":7}";
        RouteResponse first;
        try (MediaRuntime runtime = reconciliationRouteRuntime(directory, artifactStore, jobStore,
                reconciliationPolicy(directory, fixture.job().jobId()),
                readinessProcessingProvider, readinessStreamingProvider)) {
            first = postReconciliation(runtime, "tenant-a", requestBody);
            assertThat(first.status()).isEqualTo(200);
            assertThat(first.json()).containsEntry("outcome", "SUCCEEDED")
                    .containsEntry("jobId", fixture.job().jobId())
                    .containsEntry("requestId", fixture.request().requestId())
                    .containsEntry("outputs", List.of(Map.of(
                            "artifactVersionRef", fixture.receipt().outputVersionRef())));
        }

        RouteResponse replay;
        try (MediaRuntime restartedRuntime = reconciliationRouteRuntime(directory, artifactStore, jobStore,
                reconciliationPolicy(directory, fixture.job().jobId()),
                readinessProcessingProvider, readinessStreamingProvider)) {
            replay = postReconciliation(restartedRuntime, "tenant-a", requestBody);
            assertThat(replay.status()).isEqualTo(200);
            Map<String, Object> firstStableReceipt = new LinkedHashMap<>(first.json());
            Map<String, Object> replayStableReceipt = new LinkedHashMap<>(replay.json());
            firstStableReceipt.remove("observedAt");
            replayStableReceipt.remove("observedAt");
            assertThat(replayStableReceipt).isEqualTo(firstStableReceipt);
        }

        try (MediaRuntime runtime = reconciliationRouteRuntime(directory, artifactStore, jobStore,
                reconciliationPolicy(directory, fixture.job().jobId()),
                readinessProcessingProvider, readinessStreamingProvider)) {
            RouteResponse wrongTenant = postReconciliation(runtime, "tenant-b", requestBody);
            assertThat(wrongTenant.status()).isEqualTo(403);
            assertThat(((Map<?, ?>) wrongTenant.json().get("error")).get("code"))
                    .isEqualTo("ACCESS_DENIED");
        }

        verify(jobStore, org.mockito.Mockito.times(2)).findCurrentTranscodeReconciliation(
                any(), any(), any());
        verify(jobStore, never()).find("tenant-b", fixture.job().jobId());
        verify(readinessProcessingProvider, never()).process(any());
        verify(readinessStreamingProvider, never()).accept(any(), any());
        verify(artifactStore, never()).beginReconciledDeliveryPackage(
                any(), anyString(), org.mockito.ArgumentMatchers.isNull());
        verify(artifactStore, never()).append(anyString(), anyString(), anyString(), anyInt(), any(), anyLong());
        verify(artifactStore, never()).stageReconciledDeliveryPackage(anyString(), anyString(), anyString());
    }

    private static MediaRuntime reconciliationRouteRuntime(
            Path root, MediaArtifactStore artifactStore, MediaJobStore jobStore,
            MediaSharedPolicyRuntime sharedPolicyRuntime,
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider processingProvider,
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamingProvider streamingProvider) {
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "dev", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(5), 1, "", "", true, false, root,
                        0, MediaRuntimeConfig.DEFAULT_DEV_RENDER_MAX_CONCURRENT,
                        MediaRuntimeConfig.DEFAULT_DEV_RENDER_MAX_CONCURRENT_PER_TENANT, false, true),
                artifactStore,
                jobStore,
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(5)),
                MediaLifecyclePublisher.disabled(),
                List.of(processingProvider), List.of(streamingProvider), List.of(),
                null, null, Clock.systemUTC(), null, MediaNativeLifecycleFeedService.unavailable(),
                sharedPolicyRuntime, null, null);
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider
            readinessProcessingProvider() {
        var provider = mock(com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider.class);
        when(provider.providerId()).thenReturn("test-route-readiness-processing");
        when(provider.capabilities()).thenReturn(java.util.Set.of(JobType.TRANSCODE));
        when(provider.processingBoundary()).thenReturn(
                com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary.LOCAL);
        when(provider.ready()).thenReturn(true);
        when(provider.productionEligible()).thenReturn(false);
        return provider;
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamingProvider
            readinessStreamingProvider() {
        var provider = mock(com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamingProvider.class);
        when(provider.providerId()).thenReturn("test-route-readiness-streaming");
        when(provider.capabilities()).thenReturn(
                java.util.Set.of(com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind.AUDIO));
        when(provider.processingBoundary()).thenReturn(
                com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary.LOCAL);
        when(provider.ready()).thenReturn(true);
        when(provider.productionEligible()).thenReturn(false);
        return provider;
    }

    private static RouteResponse postReconciliation(MediaRuntime runtime, String tenantId, String body)
            throws Exception {
        String secret = "test-only-dev-reconcile-secret-32-bytes";
        HttpExchange exchange = mock(HttpExchange.class);
        var requestHeaders = new com.sun.net.httpserver.Headers();
        requestHeaders.set("Authorization", "Bearer " + signedDevJwt(tenantId, "principal-a", secret));
        var responseHeaders = new com.sun.net.httpserver.Headers();
        var responseBody = new ByteArrayOutputStream();
        var attributes = new HashMap<String, Object>();
        AtomicReference<Integer> status = new AtomicReference<>();
        doAnswer(invocation -> {
            attributes.put(invocation.getArgument(0), invocation.getArgument(1));
            return null;
        }).when(exchange).setAttribute(anyString(), any());
        when(exchange.getAttribute(anyString())).thenAnswer(invocation -> attributes.get(invocation.getArgument(0)));
        when(exchange.getRequestURI()).thenReturn(URI.create(
                "http://localhost/dev/v1/jobs/job-a/reconcile-outcome"));
        when(exchange.getRequestMethod()).thenReturn("POST");
        when(exchange.getRequestHeaders()).thenReturn(requestHeaders);
        when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        when(exchange.getResponseHeaders()).thenReturn(responseHeaders);
        when(exchange.getResponseBody()).thenReturn(responseBody);
        doAnswer(invocation -> {
            status.set(invocation.getArgument(0));
            return null;
        }).when(exchange).sendResponseHeaders(anyInt(), anyLong());

        Map<String, String> devEnvironment = Map.of(
                "MEDIA_DEV_IDENTITY_ENABLED", "true",
                "MEDIA_DEV_JWT_HMAC_SECRET", secret);
        new MediaSecurityFilter(new MediaHttpHandler(runtime), "dev", devEnvironment, Clock.systemUTC())
                .handle(exchange);
        @SuppressWarnings("unchecked")
        Map<String, Object> json = JsonMapper.builder().build().readValue(
                responseBody.toByteArray(), Map.class);
        return new RouteResponse(status.get(), json);
    }

    private static String signedDevJwt(String tenantId, String subject, String secret) throws Exception {
        Instant now = Clock.systemUTC().instant();
        String header = Base64.getUrlEncoder().withoutPadding().encodeToString(
                "{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String claims = "{\"sub\":\"" + subject + "\",\"tenant_id\":\"" + tenantId
                + "\",\"iss\":\"urn:ghatana:media:dev-only\",\"aud\":\"ghatana-media-dev\""
                + ",\"dev_only\":true,\"iat\":" + now.getEpochSecond()
                + ",\"exp\":" + now.plusSeconds(120).getEpochSecond()
                + ",\"permissions\":[\"media:job:reconcile\"]}";
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(claims.getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return signingInput + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));
    }

    private record RouteResponse(int status, Map<String, Object> json) { }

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
        return runtime(root, authority, environment, artifactStore, jobStore, workloadDelegation, null);
    }

    private static MediaRuntime runtime(Path root, MediaTranscodeProfileAuthority authority, String environment,
                                        MediaArtifactStore artifactStore, MediaJobStore jobStore,
                                        MediaJobWorkloadDelegation workloadDelegation,
                                        MediaSharedPolicyRuntime sharedPolicyRuntime) {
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
                null, null, Clock.systemUTC(), null, MediaNativeLifecycleFeedService.unavailable(), sharedPolicyRuntime,
                authority, workloadDelegation);
    }

    private static MediaSharedPolicyRuntime reconciliationPolicy(Path directory, String jobId) throws Exception {
        String version = "test-job-reconciliation-policy-v1";
        String json = """
                {"schemaVersion":"media.policy-snapshot.v1","source":"test-policy-fixture","version":"%s",
                 "rules":[{"id":"exact-job-reconcile","name":"exact job reconciliation","priority":1,
                 "applicableActionClasses":["WRITE_IRREVERSIBLE"],"applicableCriticalities":["HIGH"],
                 "tenantScopes":["tenant-a"],"decision":"ALLOW","conditions":{
                 "actorPrincipalId":"principal-a","operation":"%s","policyTargetType":"MEDIA_JOB",
                 "policyTargetId":"%s","jobId":"%s","permission":"%s","purpose":"%s"},
                 "enabled":true}]}
                """.formatted(version, MediaSharedJobReconciliationPolicy.OPERATION,
                jobId, jobId, MediaSharedJobReconciliationPolicy.PERMISSION,
                MediaSharedJobReconciliationPolicy.PURPOSE);
        Path path = directory.resolve("media-job-reconciliation-policy.json");
        Files.writeString(path, json, StandardCharsets.UTF_8);
        String digest = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
        Map<String, String> environment = Map.of(
                MediaSharedPolicyRuntime.SNAPSHOT_PATH_ENV, path.toAbsolutePath().toString(),
                MediaSharedPolicyRuntime.SNAPSHOT_SHA256_ENV, digest);
        return MediaSharedPolicyRuntime.compose(environment, List.of(new ReconciliationAuditSink())).orElseThrow();
    }

    private static final class ReconciliationAuditSink
            implements PolicyAuditSink, MediaPolicyAuditSinkHealth, AutoCloseable {
        private final AtomicBoolean ready = new AtomicBoolean(true);
        @Override public CompletableFuture<Void> record(com.ghatana.governance.PolicyDecisionRecord decision) {
            return CompletableFuture.completedFuture(null);
        }
        @Override public boolean auditReady() { return ready.get(); }
        @Override public void close() { ready.set(false); }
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
