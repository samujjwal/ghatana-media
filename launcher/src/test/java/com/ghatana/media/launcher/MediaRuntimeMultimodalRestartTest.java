package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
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
import org.junit.jupiter.api.Test;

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
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** M5: restart recovery of a crashed multimodal parent from durable spec + child states. */
class MediaRuntimeMultimodalRestartTest {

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
    void crashedParentWithCompletedChildrenRemainsUnknownWithoutFreshAuthority() throws Exception {
        var root = Files.createTempDirectory("media-mm-restart-");
        var jobStore = crashRecoveryJobStore();
        var submitted = new CountDownLatch(1);
        var runtime1 = runtime(root, jobStore,
                blockingMmProvider(submitted, Map.of("text", "grounded")),
                sttProvider(Map.of("text", "grounded",
                        "timedObservations", List.of(Map.of(
                                "startTick", 0L, "endTick", 48_000L,
                                "sourceClockId", "src-clock", "ticksPerSecond", 48_000L)))));
        var source = artifact(runtime1);
        var childArtifact = artifact(runtime1);
        runtime1.submit(mmRequest(source, spec(source, childArtifact)), authenticatedPrincipal());
        assertThat(submitted.await(10, TimeUnit.SECONDS)).isTrue();
        awaitStatus(jobStore, "req-mm:stt", JobStatus.COMPLETED);
        runtime1.close(); // parent attempt thread dies mid-dispatch; job stays RUNNING

        var restartDispatch = new CountDownLatch(1);
        var runtime2 = runtime(root, jobStore,
                blockingMmProvider(restartDispatch, Map.of()),
                sttProvider(Map.of()));
        try {
            var parentId = jobStore.findByRequest("tenant-a", "req-mm").orElseThrow().jobId();
            var parent = runtime2.job("tenant-a", "principal-a", parentId).orElseThrow();
            assertThat(parent.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(parent.result()).doesNotContainKey("observations");
            assertThat(parent.result()).containsEntry("providerOutcome", "UNKNOWN");
            assertThat(jobStore.findByRequest("tenant-a", "req-mm:stt")
                    .orElseThrow().status()).isEqualTo(JobStatus.COMPLETED);

            // No current authenticated principal or full prior Evidence is available at
            // startup, so even completed child rows must not be replayed as parent success.
            var replay = runtime2.submit(mmRequest(source, spec(source, childArtifact)),
                    authenticatedPrincipal());
            assertThat(replay.jobId()).isEqualTo(parentId);
            assertThat(replay.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(restartDispatch.getCount()).isEqualTo(1);
        } finally {
            runtime2.close();
        }
    }

    @Test
    void oversizedCompletedChildCannotCompleteParentWithoutFreshAuthority() throws Exception {
        var root = Files.createTempDirectory("media-mm-restart-oversized-");
        var jobStore = crashRecoveryJobStore();
        var submitted = new CountDownLatch(1);
        var runtime1 = runtime(root, jobStore,
                blockingMmProvider(submitted, Map.of()),
                sttProvider(Map.of("text", "x".repeat(8_192))));
        try {
            var source = artifact(runtime1);
            var childArtifact = artifact(runtime1);
            runtime1.submit(mmRequest(source, spec(source, childArtifact)), authenticatedPrincipal());
            assertThat(submitted.await(10, TimeUnit.SECONDS)).isTrue();
            awaitStatus(jobStore, "req-mm:stt", JobStatus.COMPLETED);
            runtime1.close(); // parent attempt thread dies while the durable child has a result

            var runtime2 = runtime(root, jobStore,
                    blockingMmProvider(new CountDownLatch(1), Map.of()),
                    sttProvider(Map.of()));
            try {
                // Startup refuses completed-child composition before projection because it
                // has no fresh authenticated principal or current authority evidence. The
                // live oversized-projection path is exercised by
                // DelegatingMultimodalProviderTest instead.
                var parentId = jobStore.findByRequest("tenant-a", "req-mm").orElseThrow().jobId();
                var parent = runtime2.job("tenant-a", "principal-a", parentId).orElseThrow();
                assertThat(parent.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
                assertThat(parent.result()).doesNotContainKey("observations");
                assertThat(parent.result()).containsEntry("providerOutcome", "UNKNOWN");
            } finally {
                runtime2.close();
            }
        } finally {
            runtime1.close();
        }
    }

    @Test
    void crashedParentWithUnknownChildPreservesOutcomeUnknown() throws Exception {
        var root = Files.createTempDirectory("media-mm-restart-fail-");
        var jobStore = crashRecoveryJobStore();
        var submitted = new CountDownLatch(1);
        var runtime1 = runtime(root, jobStore,
                blockingMmProvider(submitted, Map.of()),
                failingSttProvider());
        var source = artifact(runtime1);
        var childArtifact = artifact(runtime1);
        runtime1.submit(mmRequest(source, spec(source, childArtifact)), authenticatedPrincipal());
        assertThat(submitted.await(10, TimeUnit.SECONDS)).isTrue();
        awaitStatus(jobStore, "req-mm:stt", JobStatus.OUTCOME_UNKNOWN);
        runtime1.close();

        var runtime2 = runtime(root, jobStore,
                blockingMmProvider(new CountDownLatch(1), Map.of()),
                failingSttProvider());
        try {
            var parent = runtime2.job("tenant-a", "principal-a",
                    jobStore.findByRequest("tenant-a", "req-mm").orElseThrow().jobId()).orElseThrow();
            // An ambiguous child outcome can never be relabeled success or fabricated
            // failure: the parent honestly remains OUTCOME_UNKNOWN.
            assertThat(parent.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
        } finally {
            runtime2.close();
        }
    }

    @Test
    void crashedParentWithFailedChildAndUnresolvedSiblingPreservesOutcomeUnknown() throws Exception {
        var root = Files.createTempDirectory("media-mm-restart-sibling-");
        var jobStore = crashRecoveryJobStore();
        var submitted = new CountDownLatch(1);
        var providers = List.of(
                blockingMmProvider(submitted, Map.of()), failedSttProvider(), blockingVisionProvider());
        var runtime1 = runtime(root, jobStore, providers);
        var source = artifact(runtime1);
        var sttArtifact = artifact(runtime1);
        var visionArtifact = artifact(runtime1);
        var operation = specWithVision(source, sttArtifact, visionArtifact);
        runtime1.submit(mmRequest(source, operation), authenticatedPrincipal());
        assertThat(submitted.await(10, TimeUnit.SECONDS)).isTrue();
        awaitStatus(jobStore, "req-mm:stt", JobStatus.FAILED);
        awaitStatus(jobStore, "req-mm:vision", JobStatus.RUNNING);
        assertThat(jobStore.findByRequest("tenant-a", "req-mm:vision").orElseThrow().status())
                .isEqualTo(JobStatus.RUNNING);
        runtime1.close();

        var runtime2 = runtime(root, jobStore, providers);
        try {
            var parent = jobStore.findByRequest("tenant-a", "req-mm").orElseThrow();
            // A failed child cannot finalize the parent while its sibling is still
            // nonterminal, but RUNNING alone does not prove a live owner after restart.
            assertThat(parent.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(jobStore.findByRequest("tenant-a", "req-mm:stt").orElseThrow().status())
                    .isEqualTo(JobStatus.FAILED);
            assertThat(jobStore.findByRequest("tenant-a", "req-mm:vision").orElseThrow().status())
                    .isEqualTo(JobStatus.OUTCOME_UNKNOWN);
        } finally {
            runtime2.close();
        }
    }

    @Test
    void crashedParentWithFailedAndUnconfirmedCancellationDoesNotClaimNoEffect() throws Exception {
        var root = Files.createTempDirectory("media-mm-restart-cancelled-child-");
        var jobStore = crashRecoveryJobStore();
        var submitted = new CountDownLatch(1);
        var providers = List.of(
                blockingMmProvider(submitted, Map.of()), failedSttProvider(), cancellableBlockingVisionProvider());
        var runtime1 = runtime(root, jobStore, providers);
        var source = artifact(runtime1);
        var sttArtifact = artifact(runtime1);
        var visionArtifact = artifact(runtime1);
        runtime1.submit(mmRequest(source, specWithVision(source, sttArtifact, visionArtifact)),
                authenticatedPrincipal());
        assertThat(submitted.await(10, TimeUnit.SECONDS)).isTrue();
        awaitStatus(jobStore, "req-mm:stt", JobStatus.FAILED);
        awaitStatus(jobStore, "req-mm:vision", JobStatus.RUNNING);
        var vision = jobStore.findByRequest("tenant-a", "req-mm:vision").orElseThrow();
        var cancellation = runtime1.requestJobCancellation(
                "tenant-a", "principal-a", vision.jobId(), "cancel-vision-restart",
                vision.version(), "USER_REQUEST");
        assertThat(cancellation.state()).isEqualTo(MediaRuntime.JobCancellationState.CANCEL_REQUESTED);
        var afterStopAcknowledgement = jobStore.findByRequest("tenant-a", "req-mm:vision").orElseThrow();
        assertThat(afterStopAcknowledgement.status()).isEqualTo(JobStatus.RUNNING);
        assertThat(((Map<?, ?>) afterStopAcknowledgement.result().get("cancellationRequest"))
                .get("providerOutcome")).isEqualTo("CONFIRMED");
        runtime1.close();

        var runtime2 = runtime(root, jobStore, providers);
        try {
            awaitStatus(jobStore, "req-mm:vision", JobStatus.OUTCOME_UNKNOWN);
            var parent = jobStore.findByRequest("tenant-a", "req-mm").orElseThrow();
            assertThat(parent.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(parent.result()).containsEntry("providerOutcome", "UNKNOWN");
            assertThat(jobStore.findByRequest("tenant-a", "req-mm:vision").orElseThrow().status())
                    .isEqualTo(JobStatus.OUTCOME_UNKNOWN);
        } finally {
            runtime2.close();
        }
    }

    @Test
    void crashedParentWithCompletedAndFailedChildrenPreservesUnknownFinality() throws Exception {
        var root = Files.createTempDirectory("media-mm-restart-mixed-terminal-");
        var jobStore = crashRecoveryJobStore();
        var submitted = new CountDownLatch(1);
        var providers = List.of(
                blockingMmProvider(submitted, Map.of()), failedSttProvider(),
                completedVisionProvider());
        var runtime1 = runtime(root, jobStore, providers);
        var source = artifact(runtime1);
        var sttArtifact = artifact(runtime1);
        var visionArtifact = artifact(runtime1);
        runtime1.submit(mmRequest(source, specWithVision(source, sttArtifact, visionArtifact)),
                authenticatedPrincipal());
        assertThat(submitted.await(10, TimeUnit.SECONDS)).isTrue();
        awaitStatus(jobStore, "req-mm:stt", JobStatus.FAILED);
        awaitStatus(jobStore, "req-mm:vision", JobStatus.COMPLETED);
        runtime1.close();

        var runtime2 = runtime(root, jobStore, providers);
        try {
            var parent = jobStore.findByRequest("tenant-a", "req-mm").orElseThrow();
            // A completed child proves an effect. With no declared partial-result contract,
            // restart must not claim the parent failed with NO_EFFECT_PROVEN.
            assertThat(parent.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(parent.result()).containsEntry("providerOutcome", "UNKNOWN");
            assertThat(jobStore.findByRequest("tenant-a", "req-mm:stt").orElseThrow().status())
                    .isEqualTo(JobStatus.FAILED);
            assertThat(jobStore.findByRequest("tenant-a", "req-mm:vision").orElseThrow().status())
                    .isEqualTo(JobStatus.COMPLETED);
        } finally {
            runtime2.close();
        }
    }

    // ── Fixtures ────────────────────────────────────────────────────────────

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
                List.of(), allowAll(), transcriptStore(), Clock.systemUTC());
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

    private static void awaitStatus(
            LocalMediaRuntimeSupport.JobStore store, String requestId, JobStatus status)
            throws InterruptedException {
        for (int i = 0; i < 400; i++) {
            var job = store.findByRequest("tenant-a", requestId);
            if (job.isPresent() && job.orElseThrow().status() == status) return;
            Thread.sleep(25);
        }
        throw new AssertionError("child job did not reach " + status);
    }
}
