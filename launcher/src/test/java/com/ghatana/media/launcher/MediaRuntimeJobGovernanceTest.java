package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.Cancellation;
import com.ghatana.media.runtime.MediaRuntimeContracts.CancellationOutcome;
import com.ghatana.media.runtime.MediaRuntimeContracts.ConsentDecision;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaConsentAuthority;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification;
import com.ghatana.media.runtime.MediaRuntimeContracts.BiometricSensitivity;
import com.ghatana.media.runtime.MediaRuntimeContracts.AutomationRisk;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaJobRequestFingerprint;
import com.ghatana.media.runtime.MediaJobRequestFingerprint.ProviderDescriptor;
import com.ghatana.media.runtime.MediaCapabilityNotAdmittedException;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaRuntimeJobGovernanceTest {

    @Test
    void transcodeActivationRejectsChangedCurrentSourceBeforeRightsRevalidation() throws Exception {
        var root = Files.createTempDirectory("media-transcode-current-source-");
        var store = org.mockito.Mockito.mock(
                com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore.class);
        var authority = allowSourceAuthorization();
        var provider = new LocalMediaRuntimeSupport.DiagnosticProcessor();
        var now = Instant.now();
        var source = new com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact(
                "tenant-a", "principal-a", "artifact-a", "version-a", "clip.wav", "audio/wav", 5,
                "a".repeat(64), "object-a", "CONFIDENTIAL", now, now.plusSeconds(300), Map.of());
        var reference = com.ghatana.media.runtime.MediaArtifactVersionReference.from(source);
        var job = new ProcessingJobRequest("request-a", "tenant-a", "principal-a", "correlation-a",
                source.artifactId(), source.version().value(), JobType.TRANSCODE, provider.providerId(), Map.of(), governance());
        var principal = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal("tenant-a", "principal-a", now);
        var request = new MediaSourceAuthorizationContracts.Request("tenant-a", "principal-a", source.artifactId(),
                source.version(), source.sha256(), JobType.TRANSCODE.name(), job.governanceContext().purpose(),
                provider.providerId(), provider.providerVersion(), provider.processingBoundary(), provider.processingRegion(),
                provider.providerDataRetention(), source.versionId());
        var evidence = authority.resolve(request, principal).evidence();
        var changed = List.of(
                new com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact("tenant-a", "other-owner", "artifact-a",
                        "version-a", "clip.wav", "audio/wav", 5, "a".repeat(64), "object-a", "CONFIDENTIAL", now,
                        now.plusSeconds(300), Map.of()),
                new com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact("tenant-a", "principal-a", "artifact-a",
                        "version-b", "clip.wav", "audio/wav", 5, "a".repeat(64), "object-a", "CONFIDENTIAL", now,
                        now.plusSeconds(300), Map.of()),
                new com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact("tenant-a", "principal-a", "artifact-a",
                        "version-a", "clip.wav", "audio/wav", 5, "b".repeat(64), "object-a", "CONFIDENTIAL", now,
                        now.plusSeconds(300), Map.of()),
                new com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact("tenant-a", "principal-a", "artifact-a",
                        "version-a", "clip.wav", "audio/wav", 5, "a".repeat(64), "object-a", "CONFIDENTIAL", now,
                        now.minusSeconds(1), Map.of()),
                new com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact("other-tenant", "principal-a", "artifact-a",
                        "version-a", "clip.wav", "audio/wav", 5, "a".repeat(64), "object-a", "CONFIDENTIAL", now,
                        now.plusSeconds(300), Map.of()),
                new com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact("tenant-a", "principal-a", "other-artifact",
                        "version-a", "clip.wav", "audio/wav", 5, "a".repeat(64), "object-a", "CONFIDENTIAL", now,
                        now.plusSeconds(300), Map.of()));
        try (var runtime = new MediaRuntime(new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                Duration.ofSeconds(2), 2, "", "", true, false, root), store, new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null, MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)),
                MediaLifecyclePublisher.disabled(), List.of(provider),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(), authority, null,
                java.time.Clock.systemUTC())) {
            org.mockito.Mockito.when(store.artifact("tenant-a", reference)).thenReturn(java.util.Optional.of(source));
            org.mockito.Mockito.clearInvocations(store);
            var readback = runtime.currentSourceAuthorization(job, source, provider, evidence, principal);
            assertThat(readback.source()).isSameAs(source);
            assertThat(readback.evidence()).isEqualTo(evidence);
            org.mockito.Mockito.verify(store, org.mockito.Mockito.times(1)).artifact("tenant-a", reference);
            org.mockito.Mockito.verifyNoMoreInteractions(store);
            assertThat(runtime.requireCurrentSourceAuthorization(job, source, provider, evidence, principal)).isEqualTo(evidence);
            for (var current : changed) {
                org.mockito.Mockito.when(store.artifact("tenant-a", reference)).thenReturn(java.util.Optional.of(current));
                assertThatThrownBy(() -> runtime.requireCurrentSourceAuthorization(job, source, provider, evidence, principal))
                        .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                        .satisfies(failure -> assertThat(((MediaCapabilityNotAdmittedException) failure).reason())
                                .isEqualTo(MediaCapabilityNotAdmittedException.Reason.SOURCE_VERSION_STALE));
            }
        }
    }

    @Test
    void transcodeBoundaryRevalidatesOnceAndRejectsRevokedExpiredOrMismatchedEvidence() throws Exception {
        var delegate = allowSourceAuthorization();
        var calls = new AtomicInteger();
        var mode = new AtomicReference<>("current");
        var authority = new MediaSourceAuthorizationContracts.Authority() {
            @Override public String authorityId() { return delegate.authorityId(); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public MediaSourceAuthorizationContracts.Decision resolve(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal principal) {
                return delegate.resolve(request, principal);
            }
            @Override public MediaSourceAuthorizationContracts.Decision revalidate(
                    MediaSourceAuthorizationContracts.Request request, MediaSourceAuthorizationContracts.Evidence expected,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal principal) {
                calls.incrementAndGet();
                if (mode.get().equals("revoked")) {
                    return new MediaSourceAuthorizationContracts.Decision(MediaSourceAuthorizationContracts.Status.DENIED, null);
                }
                if (mode.get().equals("expired")) {
                    Instant now = Instant.now();
                    var expired = new MediaSourceAuthorizationContracts.Evidence(
                            expected.authorityId(), expected.decisionId(), expected.tenantId(), expected.principalId(),
                            expected.sourceOwnerId(), expected.artifactId(), expected.sourceVersion(), expected.sourceSha256(),
                            expected.operation(), expected.purpose(), expected.providerId(), expected.providerVersion(),
                            expected.processingBoundary(), expected.processingRegion(), expected.providerRetention(),
                            expected.allowedOperations(), expected.allowedRegions(), expected.allowedProviderRetentions(),
                            expected.rightsDecisionId(), expected.policyDecisionId(), expected.policyVersion(), expected.sourceKind(),
                            expected.humanConsentDisposition(), expected.consentDecisionId(), expected.sourceClockEvidenceRef(),
                            expected.revocationEpoch(), now.minusSeconds(60), now.minusSeconds(1), expected.sourceVersionId());
                    return new MediaSourceAuthorizationContracts.Decision(MediaSourceAuthorizationContracts.Status.ALLOWED, expired);
                }
                return delegate.revalidate(request, expected, principal);
            }
        };
        var provider = new LocalMediaRuntimeSupport.DiagnosticProcessor();
        try (var runtime = runtime(Files.createTempDirectory("media-transcode-rights-boundary-"),
                List.of(provider), null, authority)) {
            var artifact = artifact(runtime);
            var job = new ProcessingJobRequest("request-transcode-rights", "tenant-a", "principal-a", "correlation",
                    artifact.artifactId(), artifact.version().value(), JobType.TRANSCODE, provider.providerId(), Map.of(), governance());
            var principal = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal("tenant-a", "principal-a", Instant.now());
            var sourceRequest = new MediaSourceAuthorizationContracts.Request("tenant-a", "principal-a", artifact.artifactId(),
                    artifact.version(), artifact.sha256(), JobType.TRANSCODE.name(), job.governanceContext().purpose(),
                    provider.providerId(), provider.providerVersion(), provider.processingBoundary(), provider.processingRegion(),
                    provider.providerDataRetention(), artifact.versionId());
            var evidence = authority.resolve(sourceRequest, principal).evidence();
            assertThat(runtime.requireCurrentSourceAuthorization(job, artifact, provider, evidence, principal)).isEqualTo(evidence);
            assertThat(calls).hasValue(1);
            for (String failure : List.of("revoked", "expired")) {
                mode.set(failure);
                assertThatThrownBy(() -> runtime.requireCurrentSourceAuthorization(job, artifact, provider, evidence, principal))
                        .isInstanceOf(MediaCapabilityNotAdmittedException.class);
            }
            var staleSource = new MediaSourceAuthorizationContracts.Request("tenant-a", "principal-a", artifact.artifactId(),
                    artifact.version(), artifact.sha256(), JobType.TRANSCODE.name(), job.governanceContext().purpose(),
                    provider.providerId(), provider.providerVersion(), provider.processingBoundary(), provider.processingRegion(),
                    provider.providerDataRetention(), "different-source-version");
            var mismatched = authority.resolve(staleSource, principal).evidence();
            assertThatThrownBy(() -> runtime.requireCurrentSourceAuthorization(job, artifact, provider, mismatched, principal))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class);
            assertThat(calls).hasValue(3);
        }
    }

    @Test
    void deferredLocalTranscodeCopyRequiresCurrentRightsBeforeAndAfterStaging(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        var checks = new AtomicInteger();
        var denyAt = new AtomicInteger(0);
        var authority = allowSourceAuthorization(() -> checks.incrementAndGet() != denyAt.get());
        var provider = new LocalMediaRuntimeSupport.DiagnosticProcessor();
        try (var runtime = runtime(root, List.of(provider), null, authority)) {
            var source = artifact(runtime);
            var request = new ProcessingJobRequest("copy-transcode", "tenant-a", "principal-a", "correlation",
                    source.artifactId(), source.version().value(), JobType.TRANSCODE, provider.providerId(),
                    Map.of(), governance());
            var principal = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                    "tenant-a", "principal-a", Instant.now());
            var rights = new MediaSourceAuthorizationContracts.Request("tenant-a", "principal-a", source.artifactId(),
                    source.version(), source.sha256(), JobType.TRANSCODE.name(), request.governanceContext().purpose(),
                    provider.providerId(), provider.providerVersion(), provider.processingBoundary(),
                    provider.processingRegion(), provider.providerDataRetention(), source.versionId());
            var evidence = authority.resolve(rights, principal).evidence();
            var cancellation = new Cancellation();
            var budget = ProcessingContext.MonotonicDeadline.after(Duration.ofSeconds(30));
            var reader = runtime.localTranscodeSourceReader(request, source, provider, null, cancellation,
                    budget, evidence, principal);
            var output = new java.io.ByteArrayOutputStream();
            assertThat(reader.copyTo(output, 100).sha256()).isEqualTo(source.sha256());
            assertThat(output.toString(StandardCharsets.UTF_8)).isEqualTo("media");
            assertThat(checks).hasValue(2);
            output.reset();
            for (int boundary : List.of(1, 2)) {
                checks.set(0);
                denyAt.set(boundary);
                assertThatThrownBy(() -> reader.copyTo(output, 100))
                        .isInstanceOf(MediaCapabilityNotAdmittedException.class);
                assertThat(checks).hasValue(boundary);
                assertThat(output.size()).isZero();
            }
            assertThatThrownBy(() -> runtime.localTranscodeSourceReader(request, source, provider, null,
                    cancellation, budget, null, principal)).isInstanceOf(MediaCapabilityNotAdmittedException.class);
            cancellation.cancel();
            assertThatThrownBy(() -> reader.copyTo(output, 100))
                    .isInstanceOf(java.util.concurrent.CancellationException.class);
            assertThat(output.size()).isZero();
        }
    }

    @Test
    void submitPolicyDenialCreatesNoJobAndCallsNoProvider() throws Exception {
        var root = Files.createTempDirectory("media-policy-preflight-");
        var store = new LocalMediaRuntimeSupport.JobStore();
        var providerCalls = new AtomicInteger();
        MediaProcessingProvider provider = new MediaProcessingProvider() {
            @Override public String providerId() { return "external-policy-test"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.VISION); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 1; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.EXTERNAL; }
            @Override public String processingRegion() { return "us-west-2"; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                providerCalls.incrementAndGet();
                return CompletableFuture.completedFuture(Map.of());
            }
        };
        MediaConsentAuthority authority = new MediaConsentAuthority() {
            @Override public String authorityId() { return "revoked-consent"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public ConsentDecision verify(String tenant, String principal,
                    MediaGovernanceContext governance, String operation) {
                return ConsentDecision.unverified();
            }
        };
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root), store,
                new LocalMediaRuntimeSupport.StreamStore(), authority,
                List.of(provider), List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
        try {
            var artifact = artifact(runtime);
            var governance = new MediaGovernanceContext("revoked", "vision-analysis",
                    DataClassification.CONFIDENTIAL, "us", Set.of("us-west-2"), true,
                    "short-lived", false, false, "", BiometricSensitivity.NONE, AutomationRisk.ASSISTIVE);
            var request = new ProcessingJobRequest(
                    "request-policy-denied", "tenant-a", "principal-a", "correlation-policy",
                    artifact.artifactId(), artifact.version().value(), JobType.VISION,
                    "external-policy-test", Map.of(), governance);
            assertThatThrownBy(() -> submitAsTestIdentity(runtime, request))
                    .isInstanceOf(com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.class);
            assertThat(runtime.jobs("tenant-a", "principal-a", 100)).isEmpty();
            assertThat(providerCalls).hasValue(0);

        } finally {
            runtime.close();
        }
    }

    @Test
    void providerPolicyDenialAfterHandoffRemainsUnknownAndNeverFallsBack() throws Exception {
        for (boolean asynchronous : List.of(false, true)) {
            var root = Files.createTempDirectory("media-provider-denial-after-handoff-");
            var calls = new AtomicInteger();
            var fallbackCalls = new AtomicInteger();
            MediaProcessingProvider handedOff = new MediaProcessingProvider() {
                @Override public String providerId() { return "external-denial-" + asynchronous; }
                @Override public String providerVersion() { return "v1"; }
                @Override public Set<JobType> capabilities() { return Set.of(JobType.VISION); }
                @Override public boolean ready() { return true; }
                @Override public boolean productionEligible() { return false; }
                @Override public int priority() { return 0; }
                @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.EXTERNAL; }
                @Override public String processingRegion() { return "us"; }
                @Override public com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention
                        providerDataRetention() {
                    return com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention.NONE;
                }
                @Override public boolean fallbackEligible(Throwable failure) { return true; }
                @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                    calls.incrementAndGet();
                    var denied = new com.ghatana.media.runtime.MediaCapabilityNotAdmittedException(
                            com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.Reason.POLICY_DENIED,
                            "provider-policy", "provider refused after receiving the request");
                    if (asynchronous) return CompletableFuture.failedFuture(denied);
                    throw denied;
                }
            };
            MediaProcessingProvider fallback = provider(
                    "fallback", 1, fallbackCalls, CompletableFuture.completedFuture(Map.of()),
                    CancellationOutcome.UNSUPPORTED, true);
            var runtime = runtime(root, List.of(handedOff, fallback), consentAuthority(allowedConsent()));
            try {
                var artifact = artifact(runtime);
                var accepted = submitAsTestIdentity(runtime, new ProcessingJobRequest(
                        "request-after-handoff-" + asynchronous, "tenant-a", "principal-a",
                        "correlation-after-handoff", artifact.artifactId(), JobType.VISION,
                        "", Map.of(), governance()));
                var terminal = awaitTerminal(runtime, accepted.jobId());
                assertThat(terminal.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
                assertThat(terminal.result()).containsEntry("providerOutcome", "UNKNOWN");
                assertThat(calls).hasValue(1);
                assertThat(fallbackCalls).hasValue(0);
            } finally {
                runtime.close();
            }
        }
    }

    @Test
    void externalProviderTimeoutSignalsCancellationAndNeverFallsBack() throws Exception {
        var root = Files.createTempDirectory("media-external-timeout-after-handoff-");
        var pending = new CompletableFuture<Map<String, Object>>();
        var cancellation = new AtomicReference<com.ghatana.media.runtime.MediaRuntimeContracts.Cancellation>();
        var calls = new AtomicInteger();
        var fallbackCalls = new AtomicInteger();
        MediaProcessingProvider external = new MediaProcessingProvider() {
            @Override public String providerId() { return "external-timeout"; }
            @Override public String providerVersion() { return "v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.VISION); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.EXTERNAL; }
            @Override public String processingRegion() { return "us"; }
            @Override public com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention
                    providerDataRetention() {
                return com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention.NONE;
            }
            @Override public boolean fallbackEligible(Throwable failure) { return true; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                calls.incrementAndGet();
                cancellation.set(context.cancellation());
                return pending;
            }
        };
        MediaProcessingProvider fallback = provider(
                "timeout-fallback", 1, fallbackCalls, CompletableFuture.completedFuture(Map.of("fallback", true)),
                CancellationOutcome.UNSUPPORTED, true);
        var runtime = runtime(root, List.of(external, fallback), consentAuthority(allowedConsent()));
        try {
            var artifact = artifact(runtime);
            var accepted = submitAsTestIdentity(runtime, new ProcessingJobRequest(
                    "request-external-timeout", "tenant-a", "principal-a", "correlation-timeout",
                    artifact.artifactId(), null, JobType.VISION, "", Map.of(), governance()));
            var terminal = awaitTerminal(runtime, accepted.jobId());
            assertThat(terminal.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(terminal.result()).containsEntry("providerOutcome", "UNKNOWN");
            assertThat(calls).hasValue(1);
            assertThat(cancellation.get()).isNotNull();
            assertThat(cancellation.get().cancelled()).isTrue();
            assertThat(pending.isCancelled()).isTrue();
            assertThat(fallbackCalls).hasValue(0);
        } finally {
            runtime.close();
        }
    }

    @Test
    void exactIdempotentSubmissionReplaysAndChangedNormalizedFieldsConflict() throws Exception {
        var root = Files.createTempDirectory("media-submission-digest-");
        AtomicReference<String> providerVersion = new AtomicReference<>("local-v1");
        var localProvider = new MediaProcessingProvider() {
            @Override public String providerId() { return "local"; }
            @Override public String providerVersion() { return providerVersion.get(); }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.VISION); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                return CompletableFuture.completedFuture(Map.of("labels", List.of("safe")));
            }
        };
        var runtime = runtime(root, List.of(localProvider));
        try {
            var artifact = artifact(runtime);
            var request = new ProcessingJobRequest(
                    "request-digest", "tenant-a", "principal-a", "correlation-a",
                    artifact.artifactId(), JobType.VISION, "local", Map.of("threshold", 0.5));
            var accepted = runtime.submit(request);
            var replay = runtime.submit(request);

            assertThat(replay.jobId()).isEqualTo(accepted.jobId());
            assertThatThrownBy(() -> runtime.submit(new ProcessingJobRequest(
                    "request-digest", "tenant-a", "principal-a", "correlation-a",
                    artifact.artifactId(), JobType.VISION, "local", Map.of("threshold", 0.6))))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("different submission");

            providerVersion.set("local-v2");
            assertThatThrownBy(() -> runtime.submit(request))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("different submission");

        } finally {
            runtime.close();
        }
    }

    @Test
    void normalizedSubmissionDigestIncludesTheSelectedProviderPlan() {
        AtomicReference<String> providerVersion = new AtomicReference<>("provider-v1");
        MediaProcessingProvider provider = new MediaProcessingProvider() {
            @Override public String providerId() { return "provider"; }
            @Override public String providerVersion() { return providerVersion.get(); }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.VISION); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                return CompletableFuture.completedFuture(Map.of());
            }
        };
        Map<String, Object> firstParameters = new java.util.LinkedHashMap<>();
        firstParameters.put("labels", List.of("one", "two"));
        firstParameters.put("threshold", 0.5);
        Map<String, Object> sameParametersDifferentOrder = new java.util.LinkedHashMap<>();
        sameParametersDifferentOrder.put("threshold", 0.5);
        sameParametersDifferentOrder.put("labels", List.of("one", "two"));
        var first = new ProcessingJobRequest("digest", "tenant-a", "principal-a", "correlation-a",
                "artifact-a", "sha256:" + "a".repeat(64), JobType.VISION, "provider", firstParameters,
                governance());
        var reordered = new ProcessingJobRequest("digest", "tenant-a", "principal-a", "correlation-a",
                "artifact-a", "sha256:" + "a".repeat(64), JobType.VISION, "provider", sameParametersDifferentOrder,
                governance());

        String firstDigest = MediaSubmissionDigest.compute(first, first.expectedArtifactVersion(), List.of(provider));
        String reorderedDigest = MediaSubmissionDigest.compute(
                reordered, reordered.expectedArtifactVersion(), List.of(provider));
        providerVersion.set("provider-v2");
        String changedProviderDigest = MediaSubmissionDigest.compute(
                first, first.expectedArtifactVersion(), List.of(provider));

        assertThat(firstDigest).isEqualTo(reorderedDigest).matches("[0-9a-f]{64}");
        assertThat(changedProviderDigest).isNotEqualTo(firstDigest);

        var detectTarget = new ProcessingJobRequest(
                first.requestId(), first.tenantId(), first.principalId(), first.correlationId(),
                first.artifactId(), first.expectedArtifactVersion(), first.jobType(), first.providerHint(),
                first.parameters(), first.governanceContext(),
                "media.operation.capability.media-vision-detect", 1L);
        var classifyTarget = new ProcessingJobRequest(
                first.requestId(), first.tenantId(), first.principalId(), first.correlationId(),
                first.artifactId(), first.expectedArtifactVersion(), first.jobType(), first.providerHint(),
                first.parameters(), first.governanceContext(),
                "media.operation.capability.media-vision-classify", 1L);
        assertThat(MediaSubmissionDigest.compute(
                detectTarget, detectTarget.expectedArtifactVersion(), List.of(provider)))
                .isNotEqualTo(firstDigest)
                .isNotEqualTo(MediaSubmissionDigest.compute(
                        classifyTarget, classifyTarget.expectedArtifactVersion(), List.of(provider)));

        var source = new com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact(
                "tenant-a", "principal-a", "artifact-a", "av1_fixture", "artifact.bin",
                "application/octet-stream", 1, "a".repeat(64), "object://fixture/artifact",
                "CONFIDENTIAL", Instant.now(), Instant.now().plusSeconds(300), Map.of());
        assertThat(MediaRuntime.attemptFingerprint(detectTarget, source, provider))
                .isNotEqualTo(MediaRuntime.attemptFingerprint(classifyTarget, source, provider));
    }

    @Test
    void localJobStoreTreatsTargetOperationBindingAsImmutableSubmissionIdentity() {
        var store = new LocalMediaRuntimeSupport.JobStore();
        Instant createdAt = Instant.parse("2026-01-01T00:00:00Z");
        String detectOperation = "media.operation.capability.media-vision-detect";
        String classifyOperation = "media.operation.capability.media-vision-classify";
        var accepted = new com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob(
                "job-1", "request-1", "tenant-a", "principal-a", "artifact-a", JobType.VISION,
                "provider", JobStatus.ACCEPTED, createdAt, null, null, Map.of(), "", 1,
                "sha256:" + "a".repeat(64), "f".repeat(64), detectOperation, 1L);
        store.create(accepted);

        var changedReplay = new com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob(
                "job-2", "request-1", "tenant-a", "principal-a", "artifact-a", JobType.VISION,
                "provider", JobStatus.ACCEPTED, createdAt, null, null, Map.of(), "", 1,
                "sha256:" + "a".repeat(64), "f".repeat(64), classifyOperation, 1L);
        assertThatThrownBy(() -> store.create(changedReplay, "f".repeat(64)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("different submission");

        var changedUpdate = new com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob(
                accepted.jobId(), accepted.requestId(), accepted.tenantId(), accepted.principalId(),
                accepted.artifactId(), accepted.jobType(), accepted.providerId(), JobStatus.ACCEPTED,
                accepted.createdAt(), accepted.startedAt(), accepted.completedAt(), accepted.result(),
                accepted.failureCode(), accepted.version() + 1, accepted.expectedArtifactVersion(),
                accepted.requestFingerprint(), classifyOperation, 1L);
        assertThatThrownBy(() -> store.update(accepted, changedUpdate))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("identity/version");
    }

    @Test
    void currentConsentPermissionsAreEnforcedBeforeCustomExternalProviderIo() throws Exception {
        AtomicInteger providerCalls = new AtomicInteger();
        var provider = externalProvider(providerCalls);
        var authority = consentAuthority(allowedConsent());
        var root = Files.createTempDirectory("media-external-permission-");
        var runtime = runtime(root, List.of(provider), authority);
        try {
            var artifact = artifact(runtime);
            var accepted = submitAsTestIdentity(runtime, new ProcessingJobRequest(
                    "request-external-allowed", "tenant-a", "principal-a", "correlation-a",
                    artifact.artifactId(), JobType.VISION, "external-test", Map.of(), governance()));
            var terminal = awaitTerminal(runtime, accepted.jobId());

            assertThat(terminal.status()).as("terminal result %s", terminal).isEqualTo(JobStatus.COMPLETED);
            assertThat(providerCalls).hasValue(1);
        } finally {
            runtime.close();
        }
    }

    @Test
    void biometricParametersAreDeniedBeforeJobAndExternalProviderEffect() throws Exception {
        AtomicInteger providerCalls = new AtomicInteger();
        var provider = externalProvider(providerCalls);
        var runtime = runtime(Files.createTempDirectory("media-biometric-denied-"),
                List.of(provider), consentAuthority(allowedConsent()));
        try {
            var artifact = artifact(runtime);
            for (String parameter : List.of("biometric", "biometricProcessing", "faceDetection",
                    "faceRecognition", "speakerIdentification", "speakerEmbedding", "voicePrint",
                    "voiceprint", "voiceClone", "voiceCloning")) {
                var request = new ProcessingJobRequest(
                        "request-biometric-denied-" + parameter, "tenant-a", "principal-a",
                        "correlation-biometric-" + parameter, artifact.artifactId(), JobType.VISION,
                        "external-test", Map.of(parameter, true), governance());

                assertThatThrownBy(() -> submitAsTestIdentity(runtime, request))
                        .as("biometric alias %s must be denied before submission", parameter)
                        .isInstanceOf(com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.class);
                assertThat(runtime.jobs("tenant-a", "principal-a", 100))
                        .as("biometric alias %s must not persist a job", parameter).isEmpty();
                assertThat(providerCalls).as("biometric alias %s must not reach the external provider", parameter)
                        .hasValue(0);
            }
        } finally {
            runtime.close();
        }
    }

    @Test
    void requestDerivedCompatibilityIdentityCannotResolveConfiguredSourceRights() throws Exception {
        AtomicInteger providerCalls = new AtomicInteger();
        var provider = provider("local-rights-test", 1, providerCalls,
                CompletableFuture.completedFuture(Map.of("labels", List.of("safe"))),
                CancellationOutcome.CONFIRMED);
        var runtime = runtime(Files.createTempDirectory("media-forged-principal-"),
                List.of(provider), null, allowSourceAuthorization());
        try {
            var artifact = artifact(runtime);
            var request = new ProcessingJobRequest(
                    "request-forged-principal", "tenant-a", "principal-a", "correlation-forged",
                    artifact.artifactId(), artifact.version().value(), JobType.VISION, "local-rights-test", Map.of());

            assertThatThrownBy(() -> runtime.submit(request))
                    .isInstanceOf(com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.class)
                    .hasMessageContaining("authenticated ingress identity");
            assertThat(runtime.jobs("tenant-a", "principal-a", 100)).isEmpty();
            assertThat(providerCalls).hasValue(0);
        } finally {
            runtime.close();
        }
    }

    @Test
    void wrongTenantAuthenticatedSourceRightsMismatchCreatesNoJobOrProviderEffect() throws Exception {
        AtomicInteger providerCalls = new AtomicInteger();
        var runtime = runtime(Files.createTempDirectory("media-wrong-tenant-rights-"),
                List.of(externalProvider(providerCalls)), null, allowSourceAuthorization());
        try {
            var artifact = artifact(runtime);
            var request = new ProcessingJobRequest(
                    "request-wrong-tenant-rights", "tenant-a", "principal-a", "correlation-wrong-tenant",
                    artifact.artifactId(), artifact.version().value(), JobType.VISION,
                    "external-test", Map.of(), governance());

            assertThatThrownBy(() -> runtime.submit(request,
                    new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                            "tenant-b", "principal-a", Instant.now())))
                    .isInstanceOf(SecurityException.class)
                    .hasMessageContaining("does not match the authenticated principal");
            assertThat(runtime.jobs("tenant-a", "principal-a", 100)).isEmpty();
            assertThat(runtime.jobs("tenant-b", "principal-a", 100)).isEmpty();
            assertThat(providerCalls).hasValue(0);
        } finally {
            runtime.close();
        }
    }

    @Test
    void providerRetentionRequiresVerifiedAuthorityPermission() throws Exception {
        var retention = com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention.TRANSIENT;
        AtomicInteger deniedCalls = new AtomicInteger();
        var deniedRuntime = runtime(Files.createTempDirectory("media-retention-denied-"),
                List.of(retainingExternalProvider("retaining-denied", deniedCalls, retention)),
                consentAuthority(allowedConsent()));
        try {
            var artifact = artifact(deniedRuntime);
            var deniedRequest = new ProcessingJobRequest(
                    "request-retention-denied", "tenant-a", "principal-a", "correlation-a",
                    artifact.artifactId(), JobType.VISION, "retaining-denied", Map.of(),
                    governanceWithProviderRetention(true));
            assertThatThrownBy(() -> submitAsTestIdentity(deniedRuntime, deniedRequest))
                    .isInstanceOf(com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.class);
            assertThat(deniedRuntime.jobs("tenant-a", "principal-a", 100)).isEmpty();
            assertThat(deniedCalls).hasValue(0);
        } finally {
            deniedRuntime.close();
        }

        AtomicInteger allowedCalls = new AtomicInteger();
        var allowedRuntime = runtime(Files.createTempDirectory("media-retention-allowed-"),
                List.of(retainingExternalProvider("retaining-allowed", allowedCalls, retention)),
                consentAuthority(consentWithRetention(retention)));
        try {
            var artifact = artifact(allowedRuntime);
            var accepted = submitAsTestIdentity(allowedRuntime, new ProcessingJobRequest(
                    "request-retention-allowed", "tenant-a", "principal-a", "correlation-a",
                    artifact.artifactId(), JobType.VISION, "retaining-allowed", Map.of(),
                    governanceWithProviderRetention(true)));
            var terminal = awaitTerminal(allowedRuntime, accepted.jobId());

            assertThat(terminal.status()).isEqualTo(JobStatus.COMPLETED);
            assertThat(allowedCalls).hasValue(1);
        } finally {
            allowedRuntime.close();
        }
    }

    @Test
    void revokedPurposeMismatchWrongRegionAndStaleConsentHaveNoProviderEffect() throws Exception {
        List<ConsentDecision> denials = List.of(
                ConsentDecision.unverified(),
                new ConsentDecision(true, "test-authority", "consent-a", Instant.now(),
                        Instant.now().plusSeconds(300), Set.of("other-purpose"), Set.of("us"),
                        true, false),
                new ConsentDecision(true, "test-authority", "consent-a", Instant.now(),
                        Instant.now().plusSeconds(300), Set.of("media-analysis"), Set.of("eu"),
                        true, false),
                new ConsentDecision(true, "test-authority", "consent-a", Instant.now().minusSeconds(90),
                        Instant.now().plusSeconds(300), Set.of("media-analysis"), Set.of("us"),
                        true, false));
        for (int index = 0; index < denials.size(); index++) {
            AtomicInteger providerCalls = new AtomicInteger();
            var runtime = runtime(Files.createTempDirectory("media-external-denied-" + index),
                    List.of(externalProvider(providerCalls)), consentAuthority(denials.get(index)));
            try {
                var artifact = artifact(runtime);
                var deniedRequest = new ProcessingJobRequest(
                        "request-external-denied-" + index, "tenant-a", "principal-a", "correlation-a",
                        artifact.artifactId(), JobType.VISION, "external-test", Map.of(), governance());
                assertThatThrownBy(() -> submitAsTestIdentity(runtime, deniedRequest))
                        .as("denial case %s", index)
                        .isInstanceOf(com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.class);
                assertThat(runtime.jobs("tenant-a", "principal-a", 100)).isEmpty();
                assertThat(providerCalls).as("denial case %s", index).hasValue(0);
            } finally {
                runtime.close();
            }
        }
    }

    @Test
    void internalSourceReaderNeverExposesUnverifiedBytesAndRechecksRevocationBeforeExposure() throws Exception {
        for (String mode : List.of("corrupt", "interrupted", "revoked-during-stage")) {
            var root = Files.createTempDirectory("media-provider-source-integrity-" + mode + "-");
            byte[] source = "media".getBytes(StandardCharsets.UTF_8);
            var revoked = new AtomicBoolean();
            var providerEffects = new AtomicInteger();
            var providerSink = new AtomicReference<java.io.ByteArrayOutputStream>();
            var delegate = new LocalMediaRuntimeSupport.FileArtifactStore(root);
            var artifactStore = (com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore)
                    java.lang.reflect.Proxy.newProxyInstance(
                            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore.class.getClassLoader(),
                            new Class<?>[] {com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore.class},
                            (proxy, method, arguments) -> {
                                if (method.getName().equals("copyContent")) {
                                    if (mode.equals("corrupt")) {
                                        byte[] changed = source.clone();
                                        changed[0] ^= 1;
                                        ((java.io.OutputStream) arguments[4]).write(changed);
                                        var version = (com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion) arguments[3];
                                        return java.util.Optional.of(
                                                new com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactContentReadReceipt(
                                                        version, version.value().substring(7), changed.length));
                                    }
                                    if (mode.equals("interrupted")) {
                                        ((java.io.OutputStream) arguments[4]).write(source, 0, 2);
                                        throw new IOException("injected interruption after staging a prefix");
                                    }
                                    Object result;
                                    try {
                                        result = method.invoke(delegate, arguments);
                                    } catch (java.lang.reflect.InvocationTargetException failure) {
                                        throw failure.getCause();
                                    }
                                    revoked.set(true);
                                    return result;
                                }
                                try {
                                    return method.invoke(delegate, arguments);
                                } catch (java.lang.reflect.InvocationTargetException failure) {
                                    throw failure.getCause();
                                }
                            });
            MediaConsentAuthority authority = new MediaConsentAuthority() {
                @Override public String authorityId() { return "test-authority"; }
                @Override public boolean ready() { return true; }
                @Override public boolean productionEligible() { return false; }
                @Override public ConsentDecision verify(String tenant, String principal,
                        MediaGovernanceContext governance, String operation) {
                    return revoked.get() ? ConsentDecision.unverified() : allowedConsent();
                }
            };
            MediaProcessingProvider provider = new MediaProcessingProvider() {
                @Override public String providerId() { return "source-reader-" + mode; }
                @Override public String providerVersion() { return "source-reader-v1"; }
                @Override public Set<JobType> capabilities() { return Set.of(JobType.VISION); }
                @Override public boolean ready() { return true; }
                @Override public boolean productionEligible() { return false; }
                @Override public int priority() { return 0; }
                @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.EXTERNAL; }
                @Override public String processingRegion() { return "us"; }
                @Override public com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention
                        providerDataRetention() {
                    return com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention.NONE;
                }
                @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                    var sink = new java.io.ByteArrayOutputStream();
                    providerSink.set(sink);
                    try {
                        context.copySourceContentTo(sink, source.length);
                        providerEffects.incrementAndGet();
                        return CompletableFuture.completedFuture(Map.of("effect", "after-verified-read"));
                    } catch (Exception failure) {
                        return CompletableFuture.failedFuture(failure);
                    }
                }
            };
            MediaRuntime runtime = new MediaRuntime(
                    new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                            Duration.ofSeconds(2), 2, "", "", true, false, root),
                    artifactStore, new LocalMediaRuntimeSupport.JobStore(),
                    new LocalMediaRuntimeSupport.StreamStore(), authority,
                    MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)),
                    MediaLifecyclePublisher.disabled(), List.of(provider),
                    List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(),
                    allowSourceAuthorization(), null, java.time.Clock.systemUTC());
            try {
                var artifact = artifact(runtime);
                var job = submitAsTestIdentity(runtime, new ProcessingJobRequest(
                        "source-integrity-" + mode, "tenant-a", "principal-a", "correlation-source-integrity-" + mode,
                        artifact.artifactId(), artifact.version().value(), JobType.VISION, provider.providerId(), Map.of(),
                        governance()));
                awaitTerminal(runtime, job.jobId());
                assertThat(providerEffects).as(mode).hasValue(0);
                assertThat(providerSink.get()).as(mode).isNotNull();
                assertThat(providerSink.get().toByteArray()).as(mode).isEmpty();
            } finally {
                runtime.close();
            }
        }
    }

    @Test

    void retryableProviderFailureUsesBoundedDeterministicFallbackWithActualProvenance() throws Exception {
        AtomicInteger primaryCalls = new AtomicInteger();
        AtomicInteger fallbackCalls = new AtomicInteger();
        MediaProcessingProvider primary = provider("primary", 0, primaryCalls,
                CompletableFuture.failedFuture(new CompletionException(new IOException("temporary outage"))),
                CancellationOutcome.UNSUPPORTED, true);
        MediaProcessingProvider fallback = provider("fallback", 1, fallbackCalls,
                CompletableFuture.completedFuture(Map.of("labels", List.of("safe"))),
                CancellationOutcome.UNSUPPORTED);
        var root = Files.createTempDirectory("media-fallback-");
        var runtime = runtime(root, List.of(primary, fallback));
        try {
            var artifact = artifact(runtime);
            var accepted = runtime.submit(new ProcessingJobRequest(
                    "request-fallback", "tenant-a", "principal-a", "correlation-a",
                    artifact.artifactId(), JobType.VISION, "", Map.of()));
            var terminal = awaitTerminal(runtime, accepted.jobId());
            assertThat(terminal.status()).isEqualTo(JobStatus.COMPLETED);
            assertThat(terminal.providerId()).isEqualTo("fallback");
            assertThat(terminal.result()).containsEntry("providerId", "fallback");
            assertThat(primaryCalls).hasValue(1);
            assertThat(fallbackCalls).hasValue(1);
            assertThat(runtime.prometheusMetrics()).contains(
                    "media_workflow_events_total",
                    "event=\"retry\"",
                    "media_workflow_stage_duration_seconds_bucket",
                    "stage=\"provider\"");
        } finally {
            runtime.close();
        }
    }

    @Test
    void providerFailureWithoutSafeFallbackIsPersistedAsUnknownOutcome() throws Exception {

        MediaProcessingProvider provider = provider(
                "failing", 0, new AtomicInteger(),
                CompletableFuture.failedFuture(new IllegalStateException("provider failure")),
                CancellationOutcome.UNSUPPORTED);
        var root = Files.createTempDirectory("media-provider-failure-");
        var runtime = runtime(root, List.of(provider));
        try {
            var artifact = artifact(runtime);
            var accepted = runtime.submit(new ProcessingJobRequest(
                    "request-provider-failure", "tenant-a", "principal-a", "correlation-a",
                    artifact.artifactId(), JobType.VISION, "failing", Map.of()));

            var terminal = awaitTerminal(runtime, accepted.jobId());

            assertThat(terminal.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(terminal.failureCode()).isEqualTo("PROCESSING_OUTCOME_UNKNOWN");
            assertThat(terminal.result()).containsEntry("failureType", "IllegalStateException")
                    .containsEntry("providerOutcome", "UNKNOWN");
            assertThat(runtime.prometheusMetrics()).contains(
                    "event=\"unknown\"",
                    "media_workflow_unknown_backlog",
                    "service=\"launcher\"");

        } finally {
            runtime.close();
        }
    }

    @Test
    void providerFutureCancellationWithoutConfirmationRemainsOutcomeUnknown() throws Exception {
        CompletableFuture<Map<String, Object>> cancelledByProvider = new CompletableFuture<>();
        AtomicInteger providerCalls = new AtomicInteger();
        var provider = provider("remote-cancel", 0, providerCalls, cancelledByProvider,
                CancellationOutcome.UNSUPPORTED);
        var runtime = runtime(Files.createTempDirectory("media-provider-cancel-unknown-"), List.of(provider));
        try {
            var artifact = artifact(runtime);
            var accepted = runtime.submit(new ProcessingJobRequest(
                    "request-provider-cancel-unknown", "tenant-a", "principal-a", "correlation-a",
                    artifact.artifactId(), JobType.VISION, "remote-cancel", Map.of()));

            assertThat(cancelledByProvider.cancel(false)).isTrue();
            var terminal = awaitTerminal(runtime, accepted.jobId());

            assertThat(terminal.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(terminal.failureCode()).isEqualTo("PROCESSING_OUTCOME_UNKNOWN");
            assertThat(terminal.result())
                    .containsEntry("providerOutcome", "UNKNOWN")
                    .doesNotContainKey("cancellationOutcome");
            assertThat(providerCalls).hasValue(1);
        } finally {
            runtime.close();
        }
    }

    @Test
    void providerCancellationConfirmationWithoutAttemptProofRemainsUnknown() throws Exception {
        CompletableFuture<Map<String, Object>> pending = new CompletableFuture<>();
        MediaProcessingProvider provider = provider(
                "remote", 0, new AtomicInteger(), pending,
                CancellationOutcome.CONFIRMED);
        var root = Files.createTempDirectory("media-cancel-confirmed-");
        var runtime = runtime(root, List.of(provider));
        try {
            var artifact = artifact(runtime);
            var accepted = runtime.submit(new ProcessingJobRequest(
                    "request-cancel-confirmed", "tenant-a", "principal-a", "correlation-a",
                    artifact.artifactId(), JobType.VISION, "remote", Map.of()));

            var beforeCancellation = runtime.job("tenant-a", "principal-a", accepted.jobId()).orElseThrow();
            var requested = runtime.requestJobCancellation("tenant-a", "principal-a", accepted.jobId(),
                    "cancel-confirmed", beforeCancellation.version(), "USER_REQUEST");
            assertThat(requested.state()).isEqualTo(MediaRuntime.JobCancellationState.CANCEL_REQUESTED);
            var terminal = awaitTerminal(runtime, accepted.jobId());

            assertThat(terminal.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(terminal.failureCode()).isEqualTo("PROCESSING_OUTCOME_UNKNOWN");
            assertThat(terminal.result()).containsEntry("providerOutcome", "UNKNOWN");
            assertThat(((Map<?, ?>) terminal.result().get("cancellationRequest"))
                    .get("providerOutcome")).isEqualTo("CONFIRMED");
        } finally {
            runtime.close();
        }
    }

    @Test
    void legacyPortCancelFailsClosedAndProviderAckDoesNotProveTerminalCancellation() throws Exception {
        var provider = provider("remote", 0, new AtomicInteger(), new CompletableFuture<>(), CancellationOutcome.CONFIRMED);
        var runtime = runtime(Files.createTempDirectory("media-port-cancel-confirmed-"), List.of(provider));
        try {
            var artifact = artifact(runtime);
            var accepted = runtime.submit(new ProcessingJobRequest(
                    "request-port-cancel", "tenant-a", "principal-a", "correlation-a",
                    artifact.artifactId(), JobType.VISION, "remote", Map.of()));

            assertThatThrownBy(() -> runtime.cancelJob("tenant-a", "principal-a", accepted.jobId()))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .hasMessageContaining("stable requestId and expected job version");
            assertThatThrownBy(() -> runtime.requestJobCancellation(
                    "tenant-b", "principal-a", accepted.jobId(), "wrong-tenant", accepted.version(), "USER_REQUEST"))
                    .isInstanceOf(MediaRuntime.JobCancellationNotFoundException.class);
            assertThatThrownBy(() -> runtime.requestJobCancellation(
                    "tenant-a", "principal-b", accepted.jobId(), "wrong-principal", accepted.version(), "USER_REQUEST"))
                    .isInstanceOf(MediaRuntime.JobCancellationNotFoundException.class);
            assertThat(runtime.job("tenant-a", "principal-a", accepted.jobId()).orElseThrow().status())
                    .isNotEqualTo(JobStatus.CANCELLED);

            var beforeCancellation = runtime.job("tenant-a", "principal-a", accepted.jobId()).orElseThrow();
            var requested = runtime.requestJobCancellation("tenant-a", "principal-a", accepted.jobId(),
                    "cancel-port-confirmed", beforeCancellation.version(), "USER_REQUEST");
            assertThat(requested.state()).isEqualTo(MediaRuntime.JobCancellationState.CANCEL_REQUESTED);
            var terminal = awaitTerminal(runtime, accepted.jobId());
            assertThat(terminal.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(terminal.failureCode()).isEqualTo("PROCESSING_OUTCOME_UNKNOWN");
            assertThat(((Map<?, ?>) terminal.result().get("cancellationRequest"))
                    .get("providerOutcome")).isEqualTo("CONFIRMED");
            var replay = runtime.requestJobCancellation("tenant-a", "principal-a", accepted.jobId(),
                    "cancel-port-confirmed", beforeCancellation.version(), "USER_REQUEST");
            assertThat(replay.state()).isEqualTo(MediaRuntime.JobCancellationState.UNKNOWN_OUTCOME);
            assertThat(replay.currentJobState()).isEqualTo(JobStatus.OUTCOME_UNKNOWN.name());
            assertThat(replay.replayed()).isTrue();
        } finally {
            runtime.close();
        }
    }

    @Test
    void portCancelJobIsUnknownWhenProviderCannotConfirmAndNotFoundForUnknownJob() throws Exception {
        var provider = provider("remote", 0, new AtomicInteger(), new CompletableFuture<>(), CancellationOutcome.UNSUPPORTED);
        var runtime = runtime(Files.createTempDirectory("media-port-cancel-unknown-"), List.of(provider));
        try {
            var artifact = artifact(runtime);
            var accepted = runtime.submit(new ProcessingJobRequest(
                    "request-port-cancel-unknown", "tenant-a", "principal-a", "correlation-a",
                    artifact.artifactId(), JobType.VISION, "remote", Map.of()));
            assertThatThrownBy(() -> runtime.cancelJob("tenant-a", "principal-a", accepted.jobId()))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class);
            var beforeCancellation = runtime.job("tenant-a", "principal-a", accepted.jobId()).orElseThrow();
            var requested = runtime.requestJobCancellation("tenant-a", "principal-a", accepted.jobId(),
                    "cancel-port-unsupported", beforeCancellation.version(), "USER_REQUEST");
            assertThat(requested.state()).isIn(
                    MediaRuntime.JobCancellationState.CANCEL_REQUESTED,
                    MediaRuntime.JobCancellationState.UNKNOWN_OUTCOME);
            assertThat(awaitTerminal(runtime, accepted.jobId()).status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThatThrownBy(() -> runtime.requestJobCancellation(
                    "tenant-a", "principal-a", "no-such-job", "cancel-missing", 1L, "USER_REQUEST"))
                    .isInstanceOf(MediaRuntime.JobCancellationNotFoundException.class);
        } finally {
            runtime.close();
        }
    }

    @Test
    void portCancelJobOnCompletedJobReportsAlreadyTerminalNotCancelled() throws Exception {
        CompletableFuture<Map<String, Object>> done = CompletableFuture.completedFuture(Map.of("labels", List.of("safe")));
        var provider = provider("remote", 0, new AtomicInteger(), done, CancellationOutcome.CONFIRMED);
        var runtime = runtime(Files.createTempDirectory("media-port-cancel-completed-"), List.of(provider));
        try {
            var artifact = artifact(runtime);
            var accepted = runtime.submit(new ProcessingJobRequest(
                    "request-port-cancel-done", "tenant-a", "principal-a", "correlation-a",
                    artifact.artifactId(), JobType.VISION, "remote", Map.of()));
            var terminal = awaitTerminal(runtime, accepted.jobId());
            assertThat(terminal.status()).isEqualTo(JobStatus.COMPLETED);
            var terminalVersion = runtime.job("tenant-a", "principal-a", accepted.jobId()).orElseThrow().version();
            var result = runtime.requestJobCancellation("tenant-a", "principal-a", accepted.jobId(),
                    "cancel-already-completed", terminalVersion, "USER_REQUEST");
            assertThat(result.state()).isEqualTo(MediaRuntime.JobCancellationState.ALREADY_TERMINAL);
            assertThat(result.job().status()).isEqualTo(JobStatus.COMPLETED);
        } finally {
            runtime.close();
        }
    }

    @Test
    void submissionDigestAndProviderObserveTheSameDeepParameterSnapshot() throws Exception {
        var root = Files.createTempDirectory("media-runtime-request-snapshot-");
        AtomicReference<Map<String, Object>> observed = new AtomicReference<>();
        CountDownLatch dispatched = new CountDownLatch(1);
        MediaProcessingProvider snapshotProvider = new MediaProcessingProvider() {
            @Override public String providerId() { return "snapshot-provider"; }
            @Override public String providerVersion() { return "snapshot-v1"; }
            @Override public String modelVersion(JobType modality) { return "snapshot-model-v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.VISION); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 1; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                observed.set(context.request().parameters());
                dispatched.countDown();
                return CompletableFuture.completedFuture(Map.of("accepted", true));
            }
        };
        MediaRuntime runtime = runtime(root, List.of(snapshotProvider));
        try {
            var artifact = artifact(runtime);
            Map<String, Object> nested = new LinkedHashMap<>();
            nested.put("value", "before");
            List<Object> values = new ArrayList<>();
            values.add(nested);
            int[] array = {3, 4};
            Map<String, Object> parameters = new LinkedHashMap<>();
            parameters.put("values", values);
            parameters.put("array", array);
            ProcessingJobRequest request = new ProcessingJobRequest(
                    "request-snapshot", "tenant-a", "principal-a", "correlation-snapshot",
                    artifact.artifactId(), JobType.VISION, "snapshot-provider", parameters);
            String expectedFingerprint = MediaJobRequestFingerprint.compute(request,
                    List.of(new ProviderDescriptor("snapshot-provider", "snapshot-v1", "snapshot-model-v1")));

            nested.put("value", "mutated-before-submit");
            values.add(Map.of("value", "late-before-submit"));
            array[0] = 99;
            var accepted = runtime.submit(request);
            nested.put("value", "mutated-after-submit");
            array[1] = 99;

            assertThat(dispatched.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(accepted.requestFingerprint()).isEqualTo(expectedFingerprint);
            Map<String, Object> providerPayload = observed.get();
            assertThat(((Map<?, ?>) ((List<?>) providerPayload.get("values")).get(0)).get("value"))
                    .isEqualTo("before");
            assertThat((int[]) providerPayload.get("array")).containsExactly(3, 4);
            var observedRequest = new ProcessingJobRequest(
                    request.requestId(), request.tenantId(), request.principalId(), request.correlationId(),
                    request.artifactId(), request.jobType(), request.providerHint(), providerPayload,
                    request.governanceContext());
            assertThat(MediaJobRequestFingerprint.compute(observedRequest,
                    List.of(new ProviderDescriptor("snapshot-provider", "snapshot-v1", "snapshot-model-v1"))))
                    .isEqualTo(accepted.requestFingerprint());
        } finally {
            runtime.close();
        }
    }

    @Test
    void lateCancellationConfirmationCannotOverwriteCompletedProviderOutcome() throws Exception {
        CompletableFuture<Map<String, Object>> pending = new CompletableFuture<>();
        CountDownLatch cancellationEntered = new CountDownLatch(1);
        CountDownLatch allowCancellationReturn = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        MediaProcessingProvider provider = new MediaProcessingProvider() {
            @Override public String providerId() { return "remote"; }
            @Override public String providerVersion() { return "remote-v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.VISION); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                calls.incrementAndGet();
                return pending;
            }
            @Override public CancellationOutcome cancel(String tenantId, String principalId,
                                                         String correlationId, String jobId) {
                cancellationEntered.countDown();
                try {
                    if (!allowCancellationReturn.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("test cancellation release timed out");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
                return CancellationOutcome.CONFIRMED;
            }
        };
        var root = Files.createTempDirectory("media-cancel-completion-race-");
        var runtime = runtime(root, List.of(provider));
        var cancelExecutor = Executors.newSingleThreadExecutor();
        try {
            var artifact = artifact(runtime);
            var accepted = runtime.submit(new ProcessingJobRequest(
                    "request-cancel-race", "tenant-a", "principal-a", "correlation-a",
                    artifact.artifactId(), JobType.VISION, "remote", Map.of()));
            var beforeCancellation = runtime.job("tenant-a", "principal-a", accepted.jobId()).orElseThrow();
            var cancellation = cancelExecutor.submit(() -> runtime.requestJobCancellation(
                    "tenant-a", "principal-a", accepted.jobId(), "cancel-completion-race",
                    beforeCancellation.version(), "USER_REQUEST"));
            assertThat(cancellationEntered.await(5, TimeUnit.SECONDS)).isTrue();

            pending.complete(Map.of("labels", List.of("completed")));
            var completed = awaitTerminal(runtime, accepted.jobId());
            assertThat(completed.status()).isEqualTo(JobStatus.COMPLETED);
            allowCancellationReturn.countDown();

            assertThat(cancellation.get(5, TimeUnit.SECONDS).job().status()).isEqualTo(JobStatus.COMPLETED);
            assertThat(runtime.job("tenant-a", "principal-a", accepted.jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.COMPLETED);
            assertThat(calls).hasValue(1);
        } finally {
            allowCancellationReturn.countDown();
            cancelExecutor.shutdownNow();
            runtime.close();
        }
    }

    private static MediaRuntime runtime(
            java.nio.file.Path root, List<MediaProcessingProvider> providers) {
        return runtime(root, providers, null);
    }

    private static MediaRuntime runtime(
            java.nio.file.Path root,
            List<MediaProcessingProvider> providers,
            MediaConsentAuthority authority) {
        var sourceAuthorization = providers.stream()
                .anyMatch(provider -> provider.processingBoundary() == ProcessingBoundary.EXTERNAL)
                ? allowSourceAuthorization() : null;
        return runtime(root, providers, authority, sourceAuthorization);
    }

    private static MediaRuntime runtime(
            java.nio.file.Path root,
            List<MediaProcessingProvider> providers,
            MediaConsentAuthority authority,
            com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Authority sourceAuthorization) {
        return new MediaRuntime(
                new MediaRuntimeConfig(
                        true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(),
                authority, MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)),
                MediaLifecyclePublisher.disabled(),
                providers,
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(),
                sourceAuthorization, null, java.time.Clock.systemUTC());
    }

    /** Test-host boundary explicitly pins the upload and installs the test identity. */
    private static com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob submitAsTestIdentity(
            MediaRuntime runtime, ProcessingJobRequest request) {
        var artifact = runtime.artifact(request.tenantId(), request.principalId(), request.artifactId())
                .orElseThrow(() -> new AssertionError("test artifact is missing"));
        var pinned = request.requestedArtifactVersion().isPresent() ? request
                : new ProcessingJobRequest(
                        request.requestId(), request.tenantId(), request.principalId(), request.correlationId(),
                        request.artifactId(), artifact.version().value(), request.jobType(), request.providerHint(),
                        request.parameters(), request.governanceContext());
        return runtime.submit(pinned, new com.ghatana.media.runtime.MediaSourceAuthorizationContracts
                .AuthenticatedPrincipal(request.tenantId(), request.principalId(), Instant.now()));
    }

    private static com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Authority
            allowSourceAuthorization() {
        return allowSourceAuthorization(() -> true);
    }

    private static MediaSourceAuthorizationContracts.Authority allowSourceAuthorization(
            java.util.function.BooleanSupplier current) {
        return new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Authority() {
            @Override public String authorityId() { return "test-source-policy-authority"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Decision resolve(
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Request request,
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                if (!authenticated.tenantId().equals(request.tenantId())
                        || !authenticated.principalId().equals(request.principalId())) {
                    return new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Decision(
                            com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Status.DENIED, null);
                }
                Instant now = Instant.now();
                var evidence = new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Evidence(
                        authorityId(), "fixture-decision-" + request.artifactId(), request.tenantId(),
                        request.principalId(), "fixture-source-owner", request.artifactId(), request.sourceVersion(),
                        request.sourceSha256(), request.operation(), request.purpose(), request.providerId(),
                        request.providerVersion(), request.processingBoundary(), request.processingRegion(),
                        request.providerRetention(), Set.of(request.operation().toLowerCase(java.util.Locale.ROOT)),
                        Set.of(request.processingRegion()), Set.of(request.providerRetention()), "fixture-rights",
                        "fixture-policy", "fixture-policy-v1",
                        com.ghatana.media.runtime.MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                        com.ghatana.media.runtime.MediaSourceAuthorizationContracts.HumanConsentDisposition
                                .NOT_APPLICABLE_HUMAN_CONSENT,
                        "", "fixture-source-clock", 0, now.minusSeconds(1), now.plusSeconds(300),
                        request.sourceVersionId());
                return new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Decision(
                        com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Status.ALLOWED, evidence);
            }
            @Override public com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Decision revalidate(
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Request request,
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Evidence expectedEvidence,
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                if (!current.getAsBoolean() || !expectedEvidence.matches(request)
                        || !authenticated.tenantId().equals(request.tenantId())
                        || !authenticated.principalId().equals(request.principalId())) {
                    return new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Decision(
                            com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Status.DENIED, null);
                }
                return new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Decision(
                        com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Status.ALLOWED, expectedEvidence);
            }
        };
    }

    private static MediaProcessingProvider externalProvider(AtomicInteger calls) {
        return new MediaProcessingProvider() {
            @Override public String providerId() { return "external-test"; }
            @Override public String providerVersion() { return "external-test-v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.VISION); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.EXTERNAL; }
            @Override public String processingRegion() { return "us"; }
            @Override public com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention providerDataRetention() {
                return com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention.NONE;
            }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                calls.incrementAndGet();
                return CompletableFuture.completedFuture(Map.of("labels", List.of("safe")));
            }
        };
    }

    private static MediaConsentAuthority consentAuthority(ConsentDecision decision) {
        return new MediaConsentAuthority() {
            @Override public String authorityId() { return "test-authority"; }
            @Override public ConsentDecision verify(
                    String tenantId, String principalId, MediaGovernanceContext governance, String operation) {
                assertThat(tenantId).isEqualTo("tenant-a");
                assertThat(principalId).isEqualTo("principal-a");
                return decision;
            }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
        };
    }

    private static ConsentDecision allowedConsent() {
        Instant now = Instant.now();
        return new ConsentDecision(true, "test-authority", "consent-a", now,
                now.plusSeconds(300), Set.of("media-analysis"), Set.of("us"), true, false);
    }

    private static ConsentDecision consentWithRetention(
            com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention retention) {
        Instant now = Instant.now();
        return new ConsentDecision(true, "test-authority", "consent-a", now,
                now.plusSeconds(300), Set.of("media-analysis"), Set.of("us"), true, false,
                Set.of(retention));
    }

    private static MediaGovernanceContext governance() {
        return new MediaGovernanceContext("consent-a", "media-analysis", DataClassification.RESTRICTED,
                "us", Set.of("us"), true, "service-default", false, false, "",
                com.ghatana.media.runtime.MediaRuntimeContracts.BiometricSensitivity.NONE,
                com.ghatana.media.runtime.MediaRuntimeContracts.AutomationRisk.ASSISTIVE);
    }

    private static MediaGovernanceContext governanceWithProviderRetention(boolean allowed) {
        return new MediaGovernanceContext("consent-a", "media-analysis", DataClassification.RESTRICTED,
                "us", Set.of("us"), true, "short-lived-media", allowed, false, "",
                com.ghatana.media.runtime.MediaRuntimeContracts.BiometricSensitivity.NONE,
                com.ghatana.media.runtime.MediaRuntimeContracts.AutomationRisk.ASSISTIVE);
    }

    private static MediaProcessingProvider retainingExternalProvider(
            String id, AtomicInteger calls,
            com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention retention) {
        return new MediaProcessingProvider() {
            @Override public String providerId() { return id; }
            @Override public String providerVersion() { return id + "-v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.VISION); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.EXTERNAL; }
            @Override public String processingRegion() { return "us"; }
            @Override public com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention providerDataRetention() {
                return retention;
            }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                calls.incrementAndGet();
                return CompletableFuture.completedFuture(Map.of("labels", List.of("safe")));
            }
        };
    }

    private static MediaProcessingProvider provider(
            String id,
            int priority,
            AtomicInteger calls,
            CompletableFuture<Map<String, Object>> response,
            CancellationOutcome cancellation) {
        return provider(id, priority, calls, response, cancellation, false);
    }

    private static MediaProcessingProvider provider(
            String id,
            int priority,
            AtomicInteger calls,
            CompletableFuture<Map<String, Object>> response,
            CancellationOutcome cancellation,
            boolean fallbackEligible) {
        return new MediaProcessingProvider() {
            @Override public String providerId() { return id; }
            @Override public String providerVersion() { return id + "-v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.VISION); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return priority; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                calls.incrementAndGet();
                return response;
            }
            @Override public CancellationOutcome cancel(
                    String tenantId, String principalId, String correlationId, String jobId) {
                return cancellation;
            }
            @Override public boolean fallbackEligible(Throwable failure) {
                return fallbackEligible && failure instanceof IOException;
            }
        };
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact artifact(
            MediaRuntime runtime) throws Exception {
        byte[] bytes = "media".getBytes(StandardCharsets.UTF_8);
        var upload = runtime.beginUpload(new UploadRequest(
                "tenant-a", "principal-a", "clip.bin", "application/octet-stream", bytes.length,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                "CONFIDENTIAL", Duration.ofMinutes(10), Map.of()), "governance-upload");
        runtime.appendChunk("tenant-a", "principal-a", upload.uploadId(), 0, bytes);
        return runtime.completeUpload("tenant-a", "principal-a", upload.uploadId());
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob awaitTerminal(
            MediaRuntime runtime, String jobId) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        var value = runtime.job("tenant-a", "principal-a", jobId).orElseThrow();
        while (!Set.of(JobStatus.COMPLETED, JobStatus.FAILED, JobStatus.CANCELLED, JobStatus.OUTCOME_UNKNOWN)
                .contains(value.status())
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
            value = runtime.job("tenant-a", "principal-a", jobId).orElseThrow();
        }
        return value;
    }
}
