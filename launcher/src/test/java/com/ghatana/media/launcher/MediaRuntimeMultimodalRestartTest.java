package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaJobRequestFingerprint;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaChildJobDispatcher;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderSubmission;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaRuntimeContracts.CancellationOutcome;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaRuntimeContracts.ChildCleanupContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ChildCleanupTrigger;
import com.ghatana.media.runtime.MediaCapabilityNotAdmittedException;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** M5: multimodal admission gating and persisted restart-binding checks. */
class MediaRuntimeMultimodalRestartTest {
    @Test
    void ambiguousChildLookupRequiresTheCompleteOriginalSubmission() {
        var governance = com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext.compatibilityDefault();
        String version = "sha256:" + "a".repeat(64);
        var request = new ProcessingJobRequest("parent:stt", "tenant", "principal", "correlation:stt",
                "source", version, JobType.SPEECH_TO_TEXT, "stt", Map.of("language", "en"), governance);
        var rebound = new ProcessingJobRequest("parent:stt", "tenant", "principal", "correlation:stt",
                "source", version, JobType.SPEECH_TO_TEXT, "stt", Map.of("language", "es"), governance);
        var providers = List.of(new MediaJobRequestFingerprint.ProviderDescriptor("stt", "v1", "model-v1"));
        Instant now = Instant.now();
        var job = new ProcessingJob("child", request.requestId(), request.tenantId(), request.principalId(),
                request.artifactId(), request.jobType(), "stt", JobStatus.RUNNING, now, now, null,
                Map.of(), "", 1, version, MediaJobRequestFingerprint.compute(request, providers));

        assertThat(MediaRuntime.matchesExactMultimodalChildSubmission(request, providers, job)).isTrue();
        assertThat(MediaRuntime.matchesExactMultimodalChildSubmission(rebound, providers, job)).isFalse();
        assertThat(MediaRuntime.matchesExactMultimodalChildSubmission(request,
                List.of(new MediaJobRequestFingerprint.ProviderDescriptor("stt", "v2", "model-v1")), job)).isFalse();
    }

    private static final String TARGET_CAPABILITY_REF = "media.multimodal.observe.source-grounded";
    private static final String TARGET_OPERATION_REF =
            "media.operation.capability.media-multimodal-observe-source-grounded";

    private static LocalMediaRuntimeSupport.JobStore crashRecoveryJobStore() {
        // These restart cases model a worker process that has been gone long enough for its
        // lease to expire. Advance only the fixture recovery clock; live lease protection in
        // production and the dedicated live-lease regression remain unchanged.
        return new LocalMediaRuntimeSupport.JobStore(false,
                Clock.offset(Clock.systemUTC(), Duration.ofMinutes(2)));
    }

    @Test
    void reconstructedChildObservationsAreDetachedFromMutableReadbackValues() {
        Instant now = Instant.now();
        var mutableNested = new java.util.LinkedHashMap<String, Object>();
        mutableNested.put("label", "before");
        var mutableObservation = new java.util.LinkedHashMap<String, Object>();
        mutableObservation.put("startTick", 10L);
        mutableObservation.put("endTick", 20L);
        mutableObservation.put("sourceClockId", "unmapped-clock");
        var timedObservations = new java.util.ArrayList<Object>();
        timedObservations.add(mutableObservation);
        var childResult = new java.util.LinkedHashMap<String, Object>();
        childResult.put("metadata", mutableNested);
        childResult.put("timedObservations", timedObservations);
        var child = new ProcessingJob("child", "req-mm:stt", "tenant-a", "principal-a",
                "stt-artifact", JobType.SPEECH_TO_TEXT, "stt", JobStatus.COMPLETED,
                now, now, now, childResult, "", 2,
                "sha256:" + "c".repeat(64), "sha256:" + "d".repeat(64));

        Map<String, Object> fused = MultimodalOperationSpec.fusedResult(List.of(child));
        @SuppressWarnings("unchecked")
        Map<String, Object> observations = (Map<String, Object>) ((Map<?, ?>)
                ((List<?>) fused.get("observations")).get(0)).get("observations");
        @SuppressWarnings("unchecked")
        Map<String, Object> detachedMetadata = (Map<String, Object>) observations.get("metadata");
        @SuppressWarnings("unchecked")
        Map<String, Object> detachedTiming = (Map<String, Object>)
                ((List<?>) observations.get("timedObservations")).get(0);

        mutableNested.put("label", "after");
        mutableObservation.put("startTick", 99L);
        timedObservations.add(Map.of("startTick", 30L, "endTick", 40L));

        assertThat(detachedMetadata.get("label")).isEqualTo("before");
        assertThat(detachedTiming.get("startTick")).isEqualTo(10L);
        assertThat((List<?>) observations.get("timedObservations")).hasSize(1);
        assertThat(detachedMetadata).isUnmodifiable();
        assertThat(detachedTiming).isUnmodifiable();
    }

    @Test
    void launcherDispatchBindingAcceptsOnlyThePersistedChildRequest() {
        String parentDigest = "a".repeat(64);
        String childDigest = "b".repeat(64);
        String parentVersion = "sha256:" + parentDigest;
        String childVersion = "sha256:" + childDigest;
        var declared = new MultimodalOperationSpec.ChildOperationSpec(
                "stt", JobType.SPEECH_TO_TEXT, "child-artifact", childVersion,
                childDigest, "", sttParameters());
        var operation = new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION, TARGET_CAPABILITY_REF, TARGET_OPERATION_REF, 1,
                "parent-artifact", parentVersion, parentDigest, List.of(declared), null, Map.of());
        var parent = new ProcessingJobRequest("req-mm", "tenant-a", "principal-a", "corr-mm",
                "parent-artifact", parentVersion, JobType.MULTIMODAL, "",
                Map.of(MultimodalOperationSpec.PARAMETERS_KEY, operation.toParametersValue()),
                new MediaGovernanceContext("consent-a", "mm-observe",
                        com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification.CONFIDENTIAL,
                        "us", Set.of("us"), true, "short-lived-media", false, false, "",
                        com.ghatana.media.runtime.MediaRuntimeContracts.BiometricSensitivity.NONE,
                        com.ghatana.media.runtime.MediaRuntimeContracts.AutomationRisk.ASSISTIVE),
                operation.operationRef(), (long) operation.operationVersion());
        var child = new ProcessingJobRequest("req-mm:stt", "tenant-a", "principal-a", "corr-mm:stt",
                "child-artifact", childVersion, JobType.SPEECH_TO_TEXT, "", sttParameters(),
                parent.governanceContext());

        assertThat(MediaRuntime.matchesDeclaredMultimodalChildRequest(parent, child)).isTrue();
        assertThat(MediaRuntime.matchesDeclaredMultimodalChildRequest(parent,
                new ProcessingJobRequest("req-mm:other", "tenant-a", "principal-a", "corr-mm:other",
                        "child-artifact", childVersion, JobType.SPEECH_TO_TEXT, "", sttParameters(),
                        parent.governanceContext()))).isFalse();
        assertThat(MediaRuntime.matchesDeclaredMultimodalChildRequest(parent,
                new ProcessingJobRequest("req-mm:stt", "tenant-a", "principal-a", "corr-mm:stt",
                        "different-artifact", childVersion, JobType.SPEECH_TO_TEXT, "", sttParameters(),
                        parent.governanceContext()))).isFalse();
        assertThat(MediaRuntime.matchesDeclaredMultimodalChildRequest(parent,
                new ProcessingJobRequest("req-mm:stt", "tenant-a", "principal-a", "other-correlation",
                        "child-artifact", childVersion, JobType.SPEECH_TO_TEXT, "", sttParameters(),
                        parent.governanceContext()))).isFalse();
    }

    @Test
    void restartSpecMustRemainBoundToThePersistedParentSource() {
        Instant now = Instant.now();
        String sourceDigest = "a".repeat(64);
        String sourceVersion = "sha256:" + sourceDigest;
        var parent = new ProcessingJob("parent", "parent-request", "tenant-a", "principal-a",
                "source", JobType.MULTIMODAL, "mm", JobStatus.OUTCOME_UNKNOWN,
                now, now, null, Map.of(), "", 1, sourceVersion,
                "sha256:" + "b".repeat(64), TARGET_OPERATION_REF, 1L);
        var child = new MultimodalOperationSpec.ChildOperationSpec(
                "stt", JobType.SPEECH_TO_TEXT, "stt-artifact",
                "sha256:" + "c".repeat(64), "c".repeat(64), "", Map.of());
        var matching = new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION, TARGET_CAPABILITY_REF, TARGET_OPERATION_REF, 1,
                "source", sourceVersion, sourceDigest, List.of(child), null, Map.of());
        var wrongArtifact = new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION, TARGET_CAPABILITY_REF, TARGET_OPERATION_REF, 1,
                "other-source", sourceVersion, sourceDigest, List.of(child), null, Map.of());
        String otherDigest = "d".repeat(64);
        var wrongVersion = new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION, TARGET_CAPABILITY_REF, TARGET_OPERATION_REF, 1,
                "source", "sha256:" + otherDigest, otherDigest, List.of(child), null, Map.of());
        var wrongOperation = new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION,
                "media.multimodal.describe", "media.operation.capability.media-multimodal-describe", 1,
                "source", sourceVersion, sourceDigest, List.of(child), null, Map.of());
        var missingOperationBinding = new ProcessingJob(
                "parent", "parent-request", "tenant-a", "principal-a", "source", JobType.MULTIMODAL,
                "mm", JobStatus.OUTCOME_UNKNOWN, now, now, null, Map.of(), "", 1, sourceVersion,
                "sha256:" + "b".repeat(64));
        var wrongOperationVersion = new ProcessingJob(
                "parent", "parent-request", "tenant-a", "principal-a", "source", JobType.MULTIMODAL,
                "mm", JobStatus.OUTCOME_UNKNOWN, now, now, null, Map.of(), "", 1, sourceVersion,
                "sha256:" + "b".repeat(64), TARGET_OPERATION_REF, 2L);

        assertThat(MediaRuntime.matchesMultimodalParentSourceBinding(parent, matching)).isTrue();
        assertThat(MediaRuntime.matchesMultimodalParentSourceBinding(parent, wrongArtifact)).isFalse();
        assertThat(MediaRuntime.matchesMultimodalParentSourceBinding(parent, wrongVersion)).isFalse();
        assertThat(MediaRuntime.matchesMultimodalParentSourceBinding(parent, wrongOperation)).isFalse();
        assertThat(MediaRuntime.matchesMultimodalParentSourceBinding(missingOperationBinding, matching)).isFalse();
        assertThat(MediaRuntime.matchesMultimodalParentSourceBinding(wrongOperationVersion, matching)).isFalse();
        assertThat(MediaRuntime.matchesMultimodalParentSourceBinding(null, matching)).isFalse();
    }

    @Test
    void terminalChildReadbackMustMatchPersistedTenantAndSourceBinding() {
        Instant now = Instant.now();
        var parent = new ProcessingJob("parent", "parent-request", "tenant-a", "principal-a",
                "source", JobType.MULTIMODAL, "mm", JobStatus.OUTCOME_UNKNOWN,
                now, now, null, Map.of(), "", 1, "sha256:" + "a".repeat(64),
                "sha256:" + "b".repeat(64), TARGET_OPERATION_REF, 1L);
        var childSpec = new MultimodalOperationSpec.ChildOperationSpec(
                "stt", JobType.SPEECH_TO_TEXT, "stt-artifact",
                "sha256:" + "c".repeat(64), "c".repeat(64), "", Map.of());
        String requestId = MultimodalOperationSpec.childRequestId(parent.requestId(), "stt");
        var matching = new ProcessingJob("child", requestId, "tenant-a", "principal-a",
                "stt-artifact", JobType.SPEECH_TO_TEXT, "stt", JobStatus.COMPLETED,
                now, now, now, Map.of("text", "fixture"), "", 2,
                "sha256:" + "c".repeat(64), "sha256:" + "d".repeat(64));

        assertThat(MediaRuntime.matchesMultimodalChildBinding(parent, requestId, childSpec, matching))
                .isTrue();
        var spec = new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION, TARGET_CAPABILITY_REF, TARGET_OPERATION_REF, 1,
                "source", parent.expectedArtifactVersion(), "a".repeat(64), List.of(childSpec), null, Map.of());
        var cleanup = new ChildCleanupContext(ChildCleanupTrigger.AMBIGUOUS_SUBMISSION, parent.requestId(), null,
                matching.jobId(), requestId, matching.requestFingerprint(), requestId);
        assertThat(MediaRuntime.matchesMultimodalCleanupTarget(parent, spec, cleanup, matching)).isTrue();
        assertThat(MediaRuntime.matchesMultimodalCleanupTarget(parent, spec, cleanup, null)).isFalse();
        var wrongTrigger = new ChildCleanupContext(cleanup.trigger(), parent.requestId(), null,
                matching.jobId(), requestId, matching.requestFingerprint(), "other-request");
        assertThat(MediaRuntime.matchesMultimodalCleanupTarget(parent, spec, wrongTrigger, matching)).isFalse();
        var rebound = new ChildCleanupContext(cleanup.trigger(), parent.requestId(), null,
                matching.jobId(), requestId, "sha256:" + "e".repeat(64), requestId);
        assertThat(MediaRuntime.matchesMultimodalCleanupTarget(parent, spec, rebound, matching)).isFalse();
        assertThat(MediaRuntime.matchesMultimodalChildBinding(parent, requestId, childSpec,
                new ProcessingJob("child", requestId, "other-tenant", "principal-a",
                        "stt-artifact", JobType.SPEECH_TO_TEXT, "stt", JobStatus.COMPLETED,
                        now, now, now, Map.of("text", "fixture"), "", 2,
                        "sha256:" + "c".repeat(64), "sha256:" + "d".repeat(64))))
                .isFalse();
        assertThat(MediaRuntime.matchesMultimodalChildBinding(parent, requestId, childSpec,
                new ProcessingJob("child", requestId, "tenant-a", "principal-a",
                        "different-artifact", JobType.SPEECH_TO_TEXT, "stt", JobStatus.COMPLETED,
                        now, now, now, Map.of("text", "fixture"), "", 2,
                        "sha256:" + "c".repeat(64), "sha256:" + "d".repeat(64))))
                .isFalse();
        assertThat(MediaRuntime.matchesMultimodalChildBinding(parent, requestId, childSpec,
                new ProcessingJob("child", requestId, "tenant-a", "principal-a",
                        "stt-artifact", JobType.SPEECH_TO_TEXT, "stt", JobStatus.COMPLETED,
                        now, now, now, Map.of("text", "fixture"), "", 2,
                        "sha256:" + "c".repeat(64), "malformed-fingerprint")))
                .isFalse();

        var providerBoundSpec = new MultimodalOperationSpec.ChildOperationSpec(
                "stt", JobType.SPEECH_TO_TEXT, "stt-artifact",
                "sha256:" + "c".repeat(64), "c".repeat(64), "stt-provider", Map.of());
        var providerBoundChild = new ProcessingJob("child", requestId, "tenant-a", "principal-a",
                "stt-artifact", JobType.SPEECH_TO_TEXT, "stt-provider", JobStatus.COMPLETED,
                now, now, now, Map.of("text", "fixture"), "", 2,
                "sha256:" + "c".repeat(64), "sha256:" + "d".repeat(64));
        assertThat(MediaRuntime.matchesMultimodalChildBinding(
                parent, requestId, providerBoundSpec, providerBoundChild)).isTrue();
        assertThat(MediaRuntime.matchesMultimodalChildBinding(parent, requestId, providerBoundSpec,
                new ProcessingJob("child", requestId, "tenant-a", "principal-a",
                        "stt-artifact", JobType.SPEECH_TO_TEXT, "other-stt-provider", JobStatus.COMPLETED,
                        now, now, now, Map.of("text", "rebound"), "", 2,
                        "sha256:" + "c".repeat(64), "sha256:" + "d".repeat(64))))
                .isFalse();
    }

    @Test
    void multimodalSubmitIsRejectedBeforeRestartRecoveryCanBegin() throws Exception {
        var root = Files.createTempDirectory("media-mm-restart-");
        var jobStore = crashRecoveryJobStore();
        var providerStarted = new CountDownLatch(1);
        var providerCalls = new AtomicInteger();
        var runtime = runtime(root, jobStore, List.of(
                countProviderCalls(blockingMmProvider(providerStarted, Map.of("text", "grounded")), providerCalls),
                countProviderCalls(sttProvider(Map.of("text", "grounded")), providerCalls)));
        try {
            var source = artifact(runtime);
            var childArtifact = artifact(runtime);
            assertMultimodalSubmitNotAdmitted(runtime, jobStore,
                    mmRequest(source, spec(source, childArtifact)), providerStarted, providerCalls, "req-mm:stt");
        } finally {
            runtime.close();
        }
    }

    @Test
    void oversizedChildScenarioIsRejectedBeforeProviderDispatch() throws Exception {
        var root = Files.createTempDirectory("media-mm-restart-oversized-");
        var jobStore = crashRecoveryJobStore();
        var providerStarted = new CountDownLatch(1);
        var providerCalls = new AtomicInteger();
        var runtime = runtime(root, jobStore, List.of(
                countProviderCalls(blockingMmProvider(providerStarted, Map.of()), providerCalls),
                countProviderCalls(sttProvider(Map.of("text", "x".repeat(8_192))), providerCalls)));
        try {
            var source = artifact(runtime);
            var childArtifact = artifact(runtime);
            assertMultimodalSubmitNotAdmitted(runtime, jobStore,
                    mmRequest(source, spec(source, childArtifact)), providerStarted, providerCalls, "req-mm:stt");
        } finally {
            runtime.close();
        }
    }

    @Test
    void unknownChildScenarioIsRejectedBeforeProviderDispatch() throws Exception {
        var root = Files.createTempDirectory("media-mm-restart-fail-");
        var jobStore = crashRecoveryJobStore();
        var providerStarted = new CountDownLatch(1);
        var providerCalls = new AtomicInteger();
        var runtime = runtime(root, jobStore, List.of(
                countProviderCalls(blockingMmProvider(providerStarted, Map.of()), providerCalls),
                countProviderCalls(failingSttProvider(), providerCalls)));
        try {
            var source = artifact(runtime);
            var childArtifact = artifact(runtime);
            assertMultimodalSubmitNotAdmitted(runtime, jobStore,
                    mmRequest(source, spec(source, childArtifact)), providerStarted, providerCalls, "req-mm:stt");
        } finally {
            runtime.close();
        }
    }

    @Test
    void failedChildSiblingScenarioIsRejectedBeforeChildDispatch() throws Exception {
        var root = Files.createTempDirectory("media-mm-restart-sibling-");
        var jobStore = crashRecoveryJobStore();
        var providerStarted = new CountDownLatch(1);
        var providerCalls = new AtomicInteger();
        var runtime = runtime(root, jobStore, List.of(
                countProviderCalls(blockingMmProvider(providerStarted, Map.of()), providerCalls),
                countProviderCalls(failedSttProvider(), providerCalls),
                countProviderCalls(blockingVisionProvider(), providerCalls)));
        try {
            var source = artifact(runtime);
            var sttArtifact = artifact(runtime);
            var visionArtifact = artifact(runtime);
            assertMultimodalSubmitNotAdmitted(runtime, jobStore,
                    mmRequest(source, specWithVision(source, sttArtifact, visionArtifact)),
                    providerStarted, providerCalls, "req-mm:stt", "req-mm:vision");
        } finally {
            runtime.close();
        }
    }

    @Test
    void unconfirmedCancellationScenarioIsRejectedBeforeChildDispatch() throws Exception {
        var root = Files.createTempDirectory("media-mm-restart-cancelled-child-");
        var jobStore = crashRecoveryJobStore();
        var providerStarted = new CountDownLatch(1);
        var providerCalls = new AtomicInteger();
        var runtime = runtime(root, jobStore, List.of(
                countProviderCalls(blockingMmProvider(providerStarted, Map.of()), providerCalls),
                countProviderCalls(failedSttProvider(), providerCalls),
                countProviderCalls(cancellableBlockingVisionProvider(), providerCalls)));
        try {
            var source = artifact(runtime);
            var sttArtifact = artifact(runtime);
            var visionArtifact = artifact(runtime);
            assertMultimodalSubmitNotAdmitted(runtime, jobStore,
                    mmRequest(source, specWithVision(source, sttArtifact, visionArtifact)),
                    providerStarted, providerCalls, "req-mm:stt", "req-mm:vision");
        } finally {
            runtime.close();
        }
    }

    @Test
    void completedAndFailedChildScenarioIsRejectedBeforeChildDispatch() throws Exception {
        var root = Files.createTempDirectory("media-mm-restart-mixed-terminal-");
        var jobStore = crashRecoveryJobStore();
        var providerStarted = new CountDownLatch(1);
        var providerCalls = new AtomicInteger();
        var runtime = runtime(root, jobStore, List.of(
                countProviderCalls(blockingMmProvider(providerStarted, Map.of()), providerCalls),
                countProviderCalls(failedSttProvider(), providerCalls),
                countProviderCalls(completedVisionProvider(), providerCalls)));
        try {
            var source = artifact(runtime);
            var sttArtifact = artifact(runtime);
            var visionArtifact = artifact(runtime);
            assertMultimodalSubmitNotAdmitted(runtime, jobStore,
                    mmRequest(source, specWithVision(source, sttArtifact, visionArtifact)),
                    providerStarted, providerCalls, "req-mm:stt", "req-mm:vision");
        } finally {
            runtime.close();
        }
    }

    // ── Fixtures ────────────────────────────────────────────────────────────

    private static void assertMultimodalSubmitNotAdmitted(
            MediaRuntime runtime, LocalMediaRuntimeSupport.JobStore jobStore, ProcessingJobRequest request,
            CountDownLatch providerStarted, AtomicInteger providerCalls, String... childRequestIds) {
        assertThatThrownBy(() -> runtime.submit(request, authenticatedPrincipal()))
                .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                .satisfies(failure -> assertThat(((MediaCapabilityNotAdmittedException) failure).reason())
                        .isEqualTo(MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED))
                .hasMessageContaining("PXD-239");
        assertThat(jobStore.list("tenant-a", 100)).isEmpty();
        assertThat(jobStore.findByRequest("tenant-a", "req-mm")).isEmpty();
        for (String childRequestId : childRequestIds) {
            assertThat(jobStore.findByRequest("tenant-a", childRequestId)).isEmpty();
        }
        assertThat(providerStarted.getCount()).isEqualTo(1);
        assertThat(providerCalls).hasValue(0);
    }

    private static MediaProcessingProvider countProviderCalls(
            MediaProcessingProvider delegate, AtomicInteger calls) {
        return (MediaProcessingProvider) Proxy.newProxyInstance(
                MediaProcessingProvider.class.getClassLoader(), new Class<?>[] {MediaProcessingProvider.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("process") || method.getName().equals("processAttempt")) {
                        calls.incrementAndGet();
                    }
                    try {
                        return method.invoke(delegate, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private static MediaRuntime runtime(
            java.nio.file.Path root, LocalMediaRuntimeSupport.JobStore jobStore,
            MediaProcessingProvider mmProvider, MediaProcessingProvider sttProvider) {
        return runtime(root, jobStore, List.of(mmProvider, sttProvider));
    }

    private static MediaRuntime runtime(
            java.nio.file.Path root, LocalMediaRuntimeSupport.JobStore jobStore,
            List<MediaProcessingProvider> providers) {
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(30), 8, "", "", false, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                jobStore,
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                com.ghatana.media.launcher.MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(30)),
                MediaLifecyclePublisher.disabled(),
                providers,
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()),
                List.of(), allowAll(), transcriptStore(), MediaSttFixtureQualifications.profileA(), Clock.systemUTC());
    }

    /** MM provider: submits children through the canonical dispatcher, then never returns. */
    private static MediaProcessingProvider blockingMmProvider(
            CountDownLatch submitted, Map<String, Object> ignored) {
        return new MediaProcessingProvider() {
            @Override public String providerId() { return "test-mm-blocking"; }
            @Override public String providerVersion() { return "v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.MULTIMODAL); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public String processingRegion() { return "local"; }
            @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                MediaChildJobDispatcher dispatcher = context.requireChildDispatcher();
                MultimodalOperationSpec spec = MultimodalOperationSpec.from(context.request());
                for (var child : spec.children()) {
                    dispatcher.submitChild(new ProcessingJobRequest(
                            MultimodalOperationSpec.childRequestId(
                                    context.request().requestId(), child.childKey()),
                            context.request().tenantId(), context.request().principalId(),
                            childCorrelation(context.request().correlationId(), child.childKey()), child.artifactId(),
                            child.artifactVersion(), child.jobType(), child.providerHint(),
                            child.parameters(), context.request().governanceContext()));
                }
                submitted.countDown();
                return new CompletableFuture<>(); // never completes — simulates crash mid-dispatch
            }
        };
    }

    private static String childCorrelation(String parent, String childKey) {
        String combined = (parent == null || parent.isBlank() ? "mm" : parent) + ":" + childKey;
        return combined.length() > 512 ? combined.substring(0, 512) : combined;
    }

    private static MediaProcessingProvider sttProvider(Map<String, Object> result) {
        return new MediaProcessingProvider() {
            @Override public String providerId() { return "test-stt"; }
            @Override public String providerVersion() { return "v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.SPEECH_TO_TEXT); }
            @Override public java.util.Optional<com.ghatana.media.runtime
                    .MediaSpeechToTextAdmission.Profile> speechToTextProfile() {
                return java.util.Optional.of(new com.ghatana.media.runtime
                        .MediaSpeechToTextAdmission.Profile("test-stt", "v1", "profile-a", "v1",
                        "sha256:" + "a".repeat(64),
                        com.ghatana.media.runtime.MediaSpeechToTextAdmission
                                .ProfileQualification.QUALIFIED,
                        Set.of("en-US"), false,
                        com.ghatana.media.runtime.MediaSpeechToTextAdmission
                                .TimingDisposition.SOURCE_CLOCK_BOUND, "fixture"));
            }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public String processingRegion() { return "local"; }
            @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                return CompletableFuture.completedFuture(result);
            }
        };
    }

    private static MediaProcessingProvider failingSttProvider() {
        var base = sttProvider(Map.of());
        return new MediaProcessingProvider() {
            @Override public String providerId() { return "test-stt"; }
            @Override public String providerVersion() { return "v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.SPEECH_TO_TEXT); }
            @Override public java.util.Optional<com.ghatana.media.runtime
                    .MediaSpeechToTextAdmission.Profile> speechToTextProfile() {
                return base.speechToTextProfile();
            }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public String processingRegion() { return "local"; }
            @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                return CompletableFuture.failedFuture(new IllegalStateException("child effect failed"));
            }
        };
    }

    private static MediaProcessingProvider failedSttProvider() {
        var base = sttProvider(Map.of());
        return new MediaProcessingProvider() {
            @Override public String providerId() { return "test-stt-failed"; }
            @Override public String providerVersion() { return "v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.SPEECH_TO_TEXT); }
            @Override public java.util.Optional<com.ghatana.media.runtime
                    .MediaSpeechToTextAdmission.Profile> speechToTextProfile() {
                return base.speechToTextProfile().map(profile -> new com.ghatana.media.runtime
                        .MediaSpeechToTextAdmission.Profile("test-stt-failed", profile.providerVersion(),
                        profile.profileId(), profile.profileVersion(), profile.configurationDigest(),
                        profile.qualification(), profile.supportedLanguageTags(),
                        profile.autoDetectionQualified(), profile.timingDisposition(),
                        profile.qualificationEvidenceRef()));
            }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public String processingRegion() { return "local"; }
            @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                return CompletableFuture.completedFuture(Map.of());
            }
            @Override public CompletableFuture<ProviderSubmission> processAttempt(
                    ProcessingContext context, ProviderAttemptContext attempt) {
                return CompletableFuture.completedFuture(new ProviderSubmission(
                        AttemptFinality.FAILED, "failed-op", "failed-receipt", Map.of(),
                        "a".repeat(64), Instant.now()));
            }
        };
    }

    private static MediaProcessingProvider blockingVisionProvider() {
        return new MediaProcessingProvider() {
            @Override public String providerId() { return "test-vision-blocking"; }
            @Override public String providerVersion() { return "v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.VISION); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public String processingRegion() { return "local"; }
            @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                return new CompletableFuture<>();
            }
        };
    }

    private static MediaProcessingProvider completedVisionProvider() {
        return new MediaProcessingProvider() {
            @Override public String providerId() { return "test-vision"; }
            @Override public String providerVersion() { return "v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.VISION); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public String processingRegion() { return "local"; }
            @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                return CompletableFuture.completedFuture(Map.of("detections", List.of(Map.of(
                        "label", "synthetic-object", "confidence", 0.9,
                        "boundingBox", Map.of("x", 0.1, "y", 0.1, "w", 0.2, "h", 0.2))),
                        "timedObservations", List.of(MultimodalOperationSpec.timedObservation(
                                "frame-window", 14_400, 43_200, "src-clock", 48_000))));
            }
        };
    }

    private static MediaProcessingProvider cancellableBlockingVisionProvider() {
        var provider = blockingVisionProvider();
        return new MediaProcessingProvider() {
            @Override public String providerId() { return provider.providerId(); }
            @Override public String providerVersion() { return provider.providerVersion(); }
            @Override public Set<JobType> capabilities() { return provider.capabilities(); }
            @Override public boolean ready() { return provider.ready(); }
            @Override public boolean productionEligible() { return provider.productionEligible(); }
            @Override public int priority() { return provider.priority(); }
            @Override public ProcessingBoundary processingBoundary() { return provider.processingBoundary(); }
            @Override public String processingRegion() { return provider.processingRegion(); }
            @Override public ProviderDataRetention providerDataRetention() {
                return provider.providerDataRetention();
            }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                return provider.process(context);
            }
            @Override public CancellationOutcome cancel(
                    String tenantId, String principalId, String correlationId, String jobId) {
                return CancellationOutcome.CONFIRMED;
            }
        };
    }

    private static MediaSourceAuthorizationContracts.Authority allowAll() {
        return new MediaSourceAuthorizationContracts.Authority() {
            @Override public String authorityId() { return "fixture-authority"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public MediaSourceAuthorizationContracts.Decision resolve(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                Instant now = Instant.now();
                var evidence = new MediaSourceAuthorizationContracts.Evidence(
                        authorityId(), "d-" + request.artifactId(),
                        request.tenantId(), request.principalId(), "owner",
                        request.artifactId(), request.sourceVersion(), request.sourceSha256(),
                        request.operation(), request.purpose(), request.providerId(),
                        request.providerVersion(), request.processingBoundary(),
                        request.processingRegion(), request.providerRetention(),
                        Set.of(request.operation().toLowerCase(java.util.Locale.ROOT)),
                        Set.of(request.processingRegion()), Set.of(request.providerRetention()),
                        "rights-1", "policy-1", "policy-v1",
                        MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                        MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                        "", "clock", 0, now.minusSeconds(1), now.plusSeconds(300),
                        request.sourceVersionId());
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED, evidence);
            }
            @Override public MediaSourceAuthorizationContracts.Decision revalidate(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.Evidence expectedEvidence,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED, expectedEvidence);
            }
        };
    }

    private static MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticatedPrincipal() {
        return new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                "tenant-a", "principal-a", Instant.now());
    }

    private static com.ghatana.media.runtime.MediaTranscriptContracts.MediaTranscriptStore
            transcriptStore() {
        return new com.ghatana.media.runtime.MediaTranscriptContracts.MediaTranscriptStore() {
            @Override public com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptRevision
                    append(com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptDraft draft) {
                throw new UnsupportedOperationException();
            }
            @Override public java.util.List<com.ghatana.media.runtime.MediaTranscriptContracts
                    .TranscriptRevision> revisions(String t, String id) { return List.of(); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return true; }
            @Override public void close() { }
        };
    }

    private static Map<String, Object> sttParameters() {
        return Map.of("profileId", "profile-a", "profileVersion", "v1",
                "profileConfigurationDigest", "sha256:" + "a".repeat(64),
                "languageIntent", Map.of("mode", "EXPLICIT", "languageTag", "en-US"));
    }

    private static MultimodalOperationSpec spec(
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact source,
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact child) {
        return new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION, TARGET_CAPABILITY_REF, TARGET_OPERATION_REF, 1,
                source.artifactId(), source.version().value(), source.sha256(),
                List.of(new MultimodalOperationSpec.ChildOperationSpec("stt",
                        JobType.SPEECH_TO_TEXT, child.artifactId(), child.version().value(),
                        child.sha256(), "", sttParameters())),
                new MultimodalOperationSpec.SourceClockBinding(
                        "fixture-clock-evidence", 48_000, 0, "src-clock", 96_000),
                Map.of("purpose", "mm-observe"));
    }

    private static MultimodalOperationSpec specWithVision(
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact source,
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact stt,
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact vision) {
        return new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION, TARGET_CAPABILITY_REF, TARGET_OPERATION_REF, 1,
                source.artifactId(), source.version().value(), source.sha256(),
                List.of(new MultimodalOperationSpec.ChildOperationSpec("stt",
                                JobType.SPEECH_TO_TEXT, stt.artifactId(), stt.version().value(),
                                stt.sha256(), "", sttParameters()),
                        new MultimodalOperationSpec.ChildOperationSpec("vision",
                                JobType.VISION, vision.artifactId(), vision.version().value(),
                                vision.sha256(), "", Map.of())),
                new MultimodalOperationSpec.SourceClockBinding(
                        "fixture-clock-evidence", 48_000, 0, "src-clock", 96_000),
                Map.of("purpose", "mm-observe"));
    }

    private static ProcessingJobRequest mmRequest(
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact source,
            MultimodalOperationSpec spec) {
        return new ProcessingJobRequest("req-mm", "tenant-a", "principal-a", "corr-mm",
                source.artifactId(), source.version().value(), JobType.MULTIMODAL, "",
                Map.of(MultimodalOperationSpec.PARAMETERS_KEY, spec.toParametersValue()),
                new MediaGovernanceContext("consent-a", "mm-observe",
                        com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification.CONFIDENTIAL,
                        "us", Set.of("us"), true, "short-lived-media", false, false, "",
                        com.ghatana.media.runtime.MediaRuntimeContracts.BiometricSensitivity.NONE,
                        com.ghatana.media.runtime.MediaRuntimeContracts.AutomationRisk.ASSISTIVE),
                spec.operationRef(), (long) spec.operationVersion());
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact artifact(
            MediaRuntime runtime) throws Exception {
        byte[] bytes = ("src-" + java.util.UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        var upload = runtime.beginUpload(new com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest(
                "tenant-a", "principal-a", "s.wav", "audio/wav", bytes.length,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                "CONFIDENTIAL", Duration.ofMinutes(10), Map.of("sourceClockId", "c",
                        "sourceClockMappingEvidenceRef", "e", "sourceClockTicksPerSecond", 1,
                        "sourceDurationTicks", 1)), "up-" + java.util.UUID.randomUUID());
        runtime.appendChunk("tenant-a", "principal-a", upload.uploadId(), 0, bytes);
        return runtime.completeUpload("tenant-a", "principal-a", upload.uploadId());
    }

}
