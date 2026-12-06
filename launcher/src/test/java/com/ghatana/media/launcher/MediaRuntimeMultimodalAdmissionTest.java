package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaCapabilityNotAdmittedException;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaChildJobDispatcher;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave-2 multimodal/vision admission, durable spec persistence and authenticated child
 * dispatch coverage over the canonical runtime path.
 */
class MediaRuntimeMultimodalAdmissionTest {

    private static final String TARGET_OPERATION_REF =
            "media.operation.capability.media-multimodal-observe-source-grounded";
    private static final String TARGET_CAPABILITY_REF = "media.multimodal.observe.source-grounded";

    @Test
    void jobByRequestIdUsesTheAuthenticatedTenantAndPrincipalScope() throws Exception {
        var root = Files.createTempDirectory("media-mm-request-readback-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        Instant createdAt = Instant.parse("2026-11-25T12:00:00Z");
        jobStore.create(new ProcessingJob("job-request-readback", "request-readback", "tenant-a", "principal-a",
                "artifact-a", JobType.VISION, "provider-a", JobStatus.ACCEPTED, createdAt, null, null,
                Map.of(), "", 1, "", "a".repeat(64)));
        var runtime = runtime(root, jobStore, List.of(), null);
        var owner = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                "tenant-a", "principal-a", createdAt);
        var otherPrincipal = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                "tenant-a", "principal-b", createdAt);
        var otherTenant = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                "tenant-b", "principal-a", createdAt);
        try {
            assertThat(runtime.jobByRequestId("request-readback", owner))
                    .contains(jobStore.find("tenant-a", "job-request-readback").orElseThrow());
            assertThat(runtime.jobByRequestId("request-readback", otherPrincipal)).isEmpty();
            assertThat(runtime.jobByRequestId("request-readback", otherTenant)).isEmpty();
            assertThat(runtime.jobByRequestId("other-request", owner)).isEmpty();
            assertThat(runtime.jobByRequestId("request-readback", null)).isEmpty();
        } finally {
            runtime.close();
        }
    }

    @Test
    void authenticatedPortSubmitRejectsMismatchedPrincipal() throws Exception {
        var root = Files.createTempDirectory("media-mm-auth-");
        var runtime = runtime(root, List.of(), null);
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            ProcessingJobRequest request = mmRequest(source, spec(source, List.of()));
            var wrongPrincipal = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                    "tenant-a", "other-principal", Instant.now());
            assertThatThrownBy(() -> runtime.submit(request, wrongPrincipal))
                    .isInstanceOf(SecurityException.class);
        } finally {
            runtime.close();
        }
    }

    @Test
    void multimodalAdmissionRejectsTargetOperationThatDiffersFromValidatedSpec() throws Exception {
        var root = Files.createTempDirectory("media-mm-operation-binding-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        AtomicInteger calls = new AtomicInteger();
        var runtime = runtimeWithAuthority(
                root, jobStore, List.of(mmProvider(calls)), allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var valid = mmRequest(source, spec(source, List.of()));
            var mismatched = new ProcessingJobRequest(
                    valid.requestId(), valid.tenantId(), valid.principalId(), valid.correlationId(),
                    valid.artifactId(), valid.expectedArtifactVersion(), valid.jobType(), valid.providerHint(),
                    valid.parameters(), valid.governanceContext(),
                    "media.operation.capability.media-multimodal-describe", 1L);
            var missingBinding = new ProcessingJobRequest(
                    valid.requestId(), valid.tenantId(), valid.principalId(), valid.correlationId(),
                    valid.artifactId(), valid.expectedArtifactVersion(), valid.jobType(), valid.providerHint(),
                    valid.parameters(), valid.governanceContext());

            assertThatThrownBy(() -> submitAuthenticated(runtime, mismatched))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .hasMessageContaining("canonical target operation binding");
            assertThatThrownBy(() -> submitAuthenticated(runtime, missingBinding))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .hasMessageContaining("canonical target operation binding");
            assertThat(jobStore.list("tenant-a", 100)).isEmpty();
            assertThat(calls.get()).isZero();
        } finally {
            runtime.close();
        }
    }

    @Test
    void visionTargetOperationWithoutTypedAdapterIsRejectedBeforeProviderDispatch() throws Exception {
        var root = Files.createTempDirectory("media-vision-operation-binding-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        AtomicInteger calls = new AtomicInteger();
        var runtime = runtime(root, jobStore, List.of(visionProvider(Map.of(), calls)), null);
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var request = new ProcessingJobRequest(
                    "req-vision-bound-operation", "tenant-a", "principal-a", "correlation-vision-bound-operation",
                    source.artifactId(), source.version().value(), JobType.VISION, "", Map.of(), governance(),
                    "media.operation.capability.media-vision-detect", 1L);

            assertThatThrownBy(() -> submitAuthenticated(runtime, request))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .satisfies(failure -> assertThat(((MediaCapabilityNotAdmittedException) failure).reason())
                            .isEqualTo(MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED))
                    .hasMessageContaining("canonical VISION operation binding");
            assertThat(jobStore.list("tenant-a", 100)).isEmpty();
            assertThat(calls.get()).isZero();
        } finally {
            runtime.close();
        }
    }

    @Test
    void multimodalJobWithoutAuthorityIsNotAdmitted() throws Exception {
        var root = Files.createTempDirectory("media-mm-noauth-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        AtomicInteger calls = new AtomicInteger();
        var runtime = runtime(root, jobStore, List.of(mmProvider(calls)), null);
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            assertThatThrownBy(() -> runtime.submit(mmRequest(source, spec(source, List.of()))))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class);
            assertThat(jobStore.list("tenant-a", 100)).isEmpty();
            assertThat(calls.get()).isEqualTo(0);
        } finally {
            runtime.close();
        }
    }

    @Test
    void admittedMultimodalJobFusesDurableCanonicalChildResults() throws Exception {
        var root = Files.createTempDirectory("media-mm-admit-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        var authority = allowAllAuthority();
        var mm = new com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider();
        var stt = sttProvider();
        // The real composition provider is eligible only when both child modalities
        // are bound, even though this operation declares an STT child only.
        var vision = visionProvider(Map.of());
        var runtime = runtimeWithAuthority(root, jobStore, List.of(mm, stt, vision), authority);
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var child = artifact(runtime, "tenant-a", "principal-a", sourceClockMetadata());
            var spec = spec(source, List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("stt", JobType.SPEECH_TO_TEXT,
                            child.artifactId(), child.version().value(), child.sha256(), "",
                            sttParameters())));
            var accepted = submitAuthenticated(runtime, mmRequest(source, spec));
            assertThat(accepted.canonicalTargetOperationRef()).isEqualTo(spec.operationRef());
            assertThat(accepted.canonicalTargetOperationVersion()).isEqualTo((long) spec.operationVersion());
            awaitTerminal(jobStore, accepted.jobId());
            var terminal = runtime.job("tenant-a", "principal-a", accepted.jobId()).orElseThrow();
            assertThat(terminal.canonicalTargetOperationRef()).isEqualTo(spec.operationRef());
            assertThat(terminal.canonicalTargetOperationVersion()).isEqualTo((long) spec.operationVersion());
            assertThat(terminal.status()).isEqualTo(JobStatus.COMPLETED);
            assertThat(terminal.result()).containsKey("observations");
            // The child ran as its own canonical job with deterministic request identity.
            var childJob = jobStore.findByRequest("tenant-a", "req-mm:stt").orElseThrow();
            assertThat(childJob.jobType()).isEqualTo(JobType.SPEECH_TO_TEXT);
            assertThat(childJob.status()).isEqualTo(JobStatus.COMPLETED);
            assertThat(childJob.result()).containsEntry("text", "grounded transcript");
            var observations = (List<?>) terminal.result().get("observations");
            assertThat(observations).hasSize(1);
            var observation = (Map<?, ?>) observations.get(0);
            assertThat(observation.get("childStatus")).isEqualTo(JobStatus.COMPLETED.name());
            assertThat(observation.get("childJobType")).isEqualTo(JobType.SPEECH_TO_TEXT.name());
            assertThat(((Map<?, ?>) observation.get("observations")).get("text"))
                    .isEqualTo("grounded transcript");
            // The durable operation snapshot is reconstructible from the job store alone.
            var snapshot = jobStore.findMultimodalOperationSnapshot("tenant-a", accepted.jobId());
            assertThat(snapshot).isPresent();
            assertThat(snapshot.orElseThrow().operationSpec()).isEqualTo(spec);
        } finally {
            runtime.close();
        }
    }

    @Test
    void workspaceBoundMultimodalChildrenInheritAndMatchParentWorkspace() throws Exception {
        var root = Files.createTempDirectory("media-mm-child-workspace-match-");
        var backingStore = new LocalMediaRuntimeSupport.JobStore();
        var workspaceStore = workspaceTrackingJobStore(backingStore);
        var runtime = runtimeWithAuthority(root, workspaceStore.store(),
                List.of(mmProvider(new AtomicInteger()), visionProvider(Map.of())), allowAllAuthority());
        try {
            String workspaceId = "workspace-mm-parent";
            var source = artifact(runtime, "tenant-a", "principal-a", Map.of(), workspaceId);
            var child = artifact(runtime, "tenant-a", "principal-a", Map.of(), workspaceId);
            var spec = spec(source, List.of(new MultimodalOperationSpec.ChildOperationSpec(
                    "vision", JobType.VISION, child.artifactId(), child.version().value(),
                    child.sha256(), "", Map.of())));
            var authenticated = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                    "tenant-a", "principal-a", Instant.now());

            var accepted = runtime.submit(mmRequest(source, spec), authenticated, workspaceId);
            awaitTerminal(backingStore, accepted.jobId());

            var childJob = backingStore.findByRequest("tenant-a", "req-mm:vision").orElseThrow();
            assertThat(workspaceStore.workspaceByJob().get(accepted.jobId())).isEqualTo(workspaceId);
            assertThat(workspaceStore.workspaceByJob().get(childJob.jobId())).isEqualTo(workspaceId);
        } finally {
            runtime.close();
        }
    }

    @Test
    void workspaceBoundMultimodalChildRejectsCrossWorkspaceOrUnattributedSource() throws Exception {
        assertMultimodalChildWorkspaceRejected("workspace-mm-other");
        assertMultimodalChildWorkspaceRejected(null);
    }

    @Test
    void admittedVisionAndSttChildrenFuseOntoTheBoundSourceClock() throws Exception {
        var root = Files.createTempDirectory("media-mm-vision-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        var mm = new com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider();
        var stt = sttProvider(Map.of("text", "grounded transcript",
                "timedObservations", List.of(MultimodalOperationSpec.timedObservation(
                        "transcript-span", 0, 48_000, "src-clock", 48_000))));
        var vision = visionProvider(Map.of(
                "detections", List.of(Map.of(
                        "label", "synthetic-object",
                        "confidence", 0.9,
                        "boundingBox", Map.of("x", 0.1, "y", 0.1, "w", 0.2, "h", 0.2))),
                "timedObservations", List.of(MultimodalOperationSpec.timedObservation(
                        "frame-window", 14_400, 43_200, "src-clock", 48_000))));
        var runtime = runtimeWithAuthority(root, jobStore, List.of(mm, stt, vision),
                allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var sttChild = artifact(runtime, "tenant-a", "principal-a", sourceClockMetadata());
            var visionChild = artifact(runtime, "tenant-a", "principal-a", sourceClockMetadata());
            var spec = clockedSpec(source, List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("stt", JobType.SPEECH_TO_TEXT,
                            sttChild.artifactId(), sttChild.version().value(),
                            sttChild.sha256(), "", sttParameters()),
                    new MultimodalOperationSpec.ChildOperationSpec("vision", JobType.VISION,
                            visionChild.artifactId(), visionChild.version().value(),
                            visionChild.sha256(), "", Map.of())));
            var accepted = submitAuthenticated(runtime, mmRequest(source, spec));
            awaitTerminal(jobStore, accepted.jobId());
            var terminal = runtime.job("tenant-a", "principal-a", accepted.jobId()).orElseThrow();
            assertThat(terminal.status()).isEqualTo(JobStatus.COMPLETED);
            // Both children ran as canonical jobs and their declared ticks grounded on the
            // operation's bound source clock — timestamp comparability, not measured sync.
            var sttJob = jobStore.findByRequest("tenant-a", "req-mm:stt").orElseThrow();
            var visionJob = jobStore.findByRequest("tenant-a", "req-mm:vision").orElseThrow();
            assertThat(sttJob.jobType()).isEqualTo(JobType.SPEECH_TO_TEXT);
            assertThat(visionJob.jobType()).isEqualTo(JobType.VISION);
            String fused = String.valueOf(terminal.result().get("observations"));
            assertThat(fused).contains("TIMESTAMP_ALIGNED")
                    .contains("mediaStartMs=300").contains("mediaEndMs=900");
            assertThat(terminal.result().get("clockComparability"))
                    .isEqualTo("SOURCE_CLOCK_SHARED");
        } finally {
            runtime.close();
        }
    }

    @Test
    void visionChildOnAnUnrelatedClockStaysSyncUndetermined() throws Exception {
        var root = Files.createTempDirectory("media-mm-wrongclock-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        var mm = new com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider();
        var stt = sttProvider(Map.of("text", "grounded transcript",
                "timedObservations", List.of(MultimodalOperationSpec.timedObservation(
                        "transcript-span", 0, 48_000, "src-clock", 48_000))));
        var vision = visionProvider(Map.of(
                "detections", List.of(Map.of("label", "synthetic-object")),
                "timedObservations", List.of(MultimodalOperationSpec.timedObservation(
                        "frame-window", 14_400, 43_200, "other-clock", 48_000))));
        var runtime = runtimeWithAuthority(root, jobStore, List.of(mm, stt, vision),
                allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var sttChild = artifact(runtime, "tenant-a", "principal-a", sourceClockMetadata());
            var visionChild = artifact(runtime, "tenant-a", "principal-a", sourceClockMetadata());
            var spec = clockedSpec(source, List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("stt", JobType.SPEECH_TO_TEXT,
                            sttChild.artifactId(), sttChild.version().value(),
                            sttChild.sha256(), "", sttParameters()),
                    new MultimodalOperationSpec.ChildOperationSpec("vision", JobType.VISION,
                            visionChild.artifactId(), visionChild.version().value(),
                            visionChild.sha256(), "", Map.of())));
            var accepted = submitAuthenticated(runtime, mmRequest(source, spec));
            awaitTerminal(jobStore, accepted.jobId());
            var terminal = runtime.job("tenant-a", "principal-a", accepted.jobId()).orElseThrow();
            // Composition succeeded, but a child on an unverifiable clock cannot ground:
            // comparability degrades honestly, never an estimated position.
            assertThat(terminal.status()).isEqualTo(JobStatus.COMPLETED);
            assertThat(String.valueOf(terminal.result().get("observations")))
                    .contains("SYNC_UNDETERMINED").contains("SOURCE_CLOCK_MISMATCH");
            assertThat(terminal.result().get("clockComparability"))
                    .isEqualTo("SYNC_UNDETERMINED");
        } finally {
            runtime.close();
        }
    }

    @Test
    void deniedMultimodalRightsProduceNoJobOrChildEffect() throws Exception {
        var root = Files.createTempDirectory("media-mm-deny-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        AtomicInteger calls = new AtomicInteger();
        var runtime = runtimeWithAuthority(root, jobStore, List.of(mmProvider(calls)),
                denyAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            assertThatThrownBy(() -> submitAuthenticated(runtime, mmRequest(source, spec(source, List.of()))))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .satisfies(f -> assertThat(((MediaCapabilityNotAdmittedException) f).reason())
                            .isEqualTo(MediaCapabilityNotAdmittedException.Reason.POLICY_DENIED));
            assertThat(jobStore.list("tenant-a", 100)).isEmpty();
            assertThat(calls.get()).isEqualTo(0);
        } finally {
            runtime.close();
        }
    }

    @Test
    void staleChildArtifactIsRejectedBeforeJobCreation() throws Exception {
        var root = Files.createTempDirectory("media-mm-stalechild-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        var runtime = runtimeWithAuthority(root, jobStore, List.of(mmProvider(new AtomicInteger())),
                allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            String fakeSha = "0".repeat(64);
            var spec = spec(source, List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("vision", JobType.VISION,
                            "missing-artifact", "sha256:" + fakeSha, fakeSha, "", Map.of())));
            assertThatThrownBy(() -> submitAuthenticated(runtime, mmRequest(source, spec)))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .satisfies(f -> assertThat(((MediaCapabilityNotAdmittedException) f).reason())
                            .isEqualTo(MediaCapabilityNotAdmittedException.Reason.SOURCE_VERSION_STALE));
            assertThat(jobStore.list("tenant-a", 100)).isEmpty();
        } finally {
            runtime.close();
        }
    }

    @Test
    void parentCancellationPersistsChildRequestAndKeepsParentUnknownUntilChildFinality() throws Exception {
        var root = Files.createTempDirectory("media-mm-cancel-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        var nativeCancellationEvents = new CopyOnWriteArrayList<CapturedNativeCancellationEvent>();
        MediaJobStore recordingJobStore = recordingNativeCancellationStore(jobStore, nativeCancellationEvents);
        var mm = new com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider();
        var stt = pendingCancellableSttProvider();
        var runtime = runtimeWithAuthority(root, recordingJobStore, List.of(mm, stt), allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var child = artifact(runtime, "tenant-a", "principal-a", sourceClockMetadata());
            var spec = spec(source, List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("stt", JobType.SPEECH_TO_TEXT,
                            child.artifactId(), child.version().value(), child.sha256(), "",
                            sttParameters())));
            var accepted = submitAuthenticated(runtime, mmRequest(source, spec));
            var childJob = awaitJob(jobStore, "req-mm:stt");
            var parentBeforeCancellation = jobStore.find("tenant-a", accepted.jobId()).orElseThrow();
            var cancellationRequested = runtime.requestJobCancellation("tenant-a", "principal-a", accepted.jobId(),
                    "cancel-req-mm-parent-1", parentBeforeCancellation.version(), "USER_REQUEST");
            assertThat(cancellationRequested.job().status()).isEqualTo(JobStatus.RUNNING);
            assertThat(cancellationRequested.state()).isEqualTo(MediaRuntime.JobCancellationState.CANCEL_REQUESTED);
            assertThat(((Map<?, ?>) cancellationRequested.job().result().get("cancellationRequest"))
                    .get("providerOutcome")).isEqualTo("REQUESTED_UNCONFIRMED");
            assertThat(runtime.requestJobCancellation("tenant-a", "principal-a", accepted.jobId(),
                    "cancel-req-mm-parent-1", parentBeforeCancellation.version(), "USER_REQUEST").replayed())
                    .isTrue();
            awaitTerminal(jobStore, accepted.jobId());
            var childAfter = jobStore.find("tenant-a", childJob.jobId()).orElseThrow();
            assertThat(childAfter.status()).isEqualTo(JobStatus.RUNNING);
            Map<?, ?> childCancellation = (Map<?, ?>) childAfter.result().get("cancellationRequest");
            assertThat(childCancellation.get("providerOutcome")).isEqualTo("CONFIRMED");
            var parentAfter = jobStore.find("tenant-a", accepted.jobId()).orElseThrow();
            assertThat(parentAfter.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(parentAfter.result()).containsEntry("cancellationOutcome", "UNCONFIRMED")
                    .containsEntry("providerOutcome", "UNKNOWN");
            assertThat(parentAfter.result()).doesNotContainKey("observations");
            var parentRequestEvent = nativeCancellationEvents.stream()
                    .filter(event -> event.eventType().equals("media.job.cancel_requested"))
                    .filter(event -> event.aggregateId().equals(accepted.jobId()))
                    .findFirst().orElseThrow();
            var childRequestEvent = nativeCancellationEvents.stream()
                    .filter(event -> event.eventType().equals("media.job.cancel_requested"))
                    .filter(event -> event.aggregateId().equals(childJob.jobId()))
                    .findFirst().orElseThrow();
            assertThat(childRequestEvent.eventId()).isNotBlank();
            assertThat(childRequestEvent.causationId()).isEqualTo(parentRequestEvent.eventId());
            assertThat(childRequestEvent.correlationId()).isEqualTo(parentRequestEvent.correlationId());
            var childEvents = nativeCancellationEvents.stream()
                    .filter(event -> event.eventType().equals("media.job.cancel_requested"))
                    .filter(event -> event.aggregateId().equals(childJob.jobId())).toList();
            assertThat(childEvents).hasSize(1);
            assertThat(nativeCancellationEvents.stream()
                    .filter(event -> event.aggregateId().equals(childJob.jobId()))
                    .map(CapturedNativeCancellationEvent::eventType))
                    .doesNotContain("media.job.cancelled");
            assertThat(childCancellation.get("requestId").toString())
                    .matches("media-child-cancel-v1-[0-9a-f]{64}");
            Map<?, ?> parentCause = (Map<?, ?>) childCancellation.get("parentCancellationCause");
            assertThat(parentCause.get("parentJobId")).isEqualTo(accepted.jobId());
            assertThat(parentCause.get("parentCancellationRequestId"))
                    .isEqualTo("cancel-req-mm-parent-1");
            assertThat(parentCause.get("parentCancellationEventId")).isEqualTo(parentRequestEvent.eventId());
        } finally {
            runtime.close();
        }
    }

    @Test
    void parentCancellationKeepsUnknownWhenChildStopIsUnconfirmed() throws Exception {
        var root = Files.createTempDirectory("media-mm-cancel-unconfirmed-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        var mm = new com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider();
        var stt = pendingSttProvider(
                com.ghatana.media.runtime.MediaRuntimeContracts.CancellationOutcome.REQUESTED_UNCONFIRMED);
        var runtime = runtimeWithAuthority(root, jobStore, List.of(mm, stt), allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var child = artifact(runtime, "tenant-a", "principal-a", sourceClockMetadata());
            var spec = spec(source, List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("stt", JobType.SPEECH_TO_TEXT,
                            child.artifactId(), child.version().value(), child.sha256(), "",
                            sttParameters())));
            var accepted = submitAuthenticated(runtime, mmRequest(source, spec));
            var childBefore = awaitJob(jobStore, "req-mm:stt");
            var parentBeforeCancellation = jobStore.find("tenant-a", accepted.jobId()).orElseThrow();
            var cancellationRequested = runtime.requestJobCancellation(
                    "tenant-a", "principal-a", accepted.jobId(), "cancel-req-mm-parent-2",
                    parentBeforeCancellation.version(), "USER_REQUEST");
            assertThat(cancellationRequested.state()).isEqualTo(MediaRuntime.JobCancellationState.CANCEL_REQUESTED);
            awaitTerminal(jobStore, accepted.jobId());

            var parentAfter = jobStore.find("tenant-a", accepted.jobId()).orElseThrow();
            var childAfter = jobStore.find("tenant-a", childBefore.jobId()).orElseThrow();
            assertThat(parentAfter.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(parentAfter.result()).containsEntry("cancellationOutcome", "UNCONFIRMED")
                    .containsEntry("providerOutcome", "UNKNOWN")
                    .doesNotContainKey("observations");
            assertThat(childAfter.status()).isEqualTo(JobStatus.RUNNING);
            assertThat(((Map<?, ?>) childAfter.result().get("cancellationRequest"))
                    .get("providerOutcome")).isEqualTo("REQUESTED_UNCONFIRMED");
        } finally {
            runtime.close();
        }
    }

    @Test
    void deniedChildDuringFanoutCancelsAlreadySubmittedSiblings() throws Exception {
        var root = Files.createTempDirectory("media-mm-partial-");
        var backingStore = new LocalMediaRuntimeSupport.JobStore();
        var nativeCancellationEvents = new CopyOnWriteArrayList<CapturedNativeCancellationEvent>();
        var directLifecycleEvents = new CopyOnWriteArrayList<String>();
        MediaJobStore jobStore = recordingNativeCancellationStore(backingStore, nativeCancellationEvents);
        var mm = new com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider();
        var stt = pendingCancellableSttProvider();
        var runtime = runtimeWithAuthority(root, jobStore, List.of(mm, stt),
                denyOperationAuthority(JobType.VISION.name()), recordingLifecyclePublisher(directLifecycleEvents));
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var sttChild = artifact(runtime, "tenant-a", "principal-a", sourceClockMetadata());
            var deniedChild = artifact(runtime, "tenant-a", "principal-a");
            var spec = spec(source, List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("stt", JobType.SPEECH_TO_TEXT,
                            sttChild.artifactId(), sttChild.version().value(), sttChild.sha256(), "",
                            sttParameters()),
                    new MultimodalOperationSpec.ChildOperationSpec("vision", JobType.VISION,
                            deniedChild.artifactId(), deniedChild.version().value(),
                            deniedChild.sha256(), "", Map.of())));
            var accepted = submitAuthenticated(runtime, mmRequest(source, spec));
            awaitTerminal(backingStore, accepted.jobId());
            var parent = jobStore.find("tenant-a", accepted.jobId()).orElseThrow();
            assertThat(parent.status()).isEqualTo(JobStatus.FAILED);
            // The refused vision child never created a durable job; the submitted STT
            // sibling was cancelled rather than left running as a leaked effect.
            assertThat(backingStore.findByRequest("tenant-a", "req-mm:vision")).isEmpty();
            var sttJob = awaitJob(backingStore, "req-mm:stt");
            assertThat(sttJob.status()).isEqualTo(JobStatus.CANCELLED);
            assertThat(nativeCancellationEvents).isEmpty();
            assertThat(directLifecycleEvents).doesNotContain("media.job.cancelled");
        } finally {
            runtime.close();
        }
    }

    @Test
    void foreignPrincipalChildArtifactIsRejectedBeforeFanout() throws Exception {
        var root = Files.createTempDirectory("media-mm-foreign-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        var calls = new AtomicInteger();
        var runtime = runtimeWithAuthority(root, jobStore, List.of(mmProvider(calls)),
                allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var foreign = artifact(runtime, "tenant-a", "principal-b");
            var spec = spec(source, List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("stt", JobType.SPEECH_TO_TEXT,
                            foreign.artifactId(), foreign.version().value(), foreign.sha256(), "",
                            sttParameters())));
            assertThatThrownBy(() -> runtime.submit(mmRequest(source, spec)))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class);
            assertThat(jobStore.list("tenant-a", 100)).isEmpty();
            assertThat(calls.get()).isEqualTo(0);
        } finally {
            runtime.close();
        }
    }

    // ── Fixtures ────────────────────────────────────────────────────────────

    private static MediaRuntime runtime(
            java.nio.file.Path root, List<MediaProcessingProvider> providers,
            MediaSourceAuthorizationContracts.Authority authority) {
        return runtimeWithAuthority(root, new LocalMediaRuntimeSupport.JobStore(),
                providers, authority);
    }

    private static MediaRuntime runtime(
            java.nio.file.Path root, LocalMediaRuntimeSupport.JobStore jobStore,
            List<MediaProcessingProvider> providers,
            MediaSourceAuthorizationContracts.Authority authority) {
        return runtimeWithAuthority(root, jobStore, providers, authority);
    }

    private static MediaRuntime runtimeWithAuthority(
            java.nio.file.Path root, MediaJobStore jobStore,
            List<MediaProcessingProvider> providers,
            MediaSourceAuthorizationContracts.Authority authority) {
        return runtimeWithAuthority(root, jobStore, providers, authority, MediaLifecyclePublisher.disabled());
    }

    private static MediaRuntime runtimeWithAuthority(
            java.nio.file.Path root, MediaJobStore jobStore,
            List<MediaProcessingProvider> providers,
            MediaSourceAuthorizationContracts.Authority authority,
            com.ghatana.media.runtime.MediaLifecycleEventPublisher lifecyclePublisher) {
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(10), 8, "", "", false, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                jobStore,
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                com.ghatana.media.launcher.MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(10)),
                lifecyclePublisher,
                providers,
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()),
                List.of(), authority, transcriptStore(), Clock.systemUTC());
    }

    private static MediaJobStore recordingNativeCancellationStore(
            LocalMediaRuntimeSupport.JobStore backingStore,
            List<CapturedNativeCancellationEvent> cancellationEvents) {
        return (MediaJobStore) Proxy.newProxyInstance(
                MediaJobStore.class.getClassLoader(),
                new Class<?>[] {MediaJobStore.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("supportsAtomicCancellationRequestLifecycleIntent")) return true;
                    if (method.getName().equals("updateWithCancellationRequestIntent")) {
                        recordCancellationIntent(
                                cancellationEvents, (MediaLifecycleEventIntent) arguments[2]);
                        return backingStore.update(
                                (ProcessingJob) arguments[0], (ProcessingJob) arguments[1]);
                    }
                    if (method.getName().startsWith("commitFinalOutcome")
                            && arguments.length >= 5 && arguments[4] instanceof MediaLifecycleEvent event) {
                        recordCancellationEvent(cancellationEvents, event.eventType(), event.aggregateId(),
                                event.eventId(), event.causationId(), event.correlationId());
                    }
                    try {
                        return method.invoke(backingStore, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private static com.ghatana.media.runtime.MediaLifecycleEventPublisher recordingLifecyclePublisher(
            List<String> eventTypes) {
        return new com.ghatana.media.runtime.MediaLifecycleEventPublisher() {
            @Override public String publisherId() { return "test-direct-lifecycle-recorder"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public void publish(MediaLifecycleEvent event) { eventTypes.add(event.eventType()); }
        };
    }

    private static void recordCancellationIntent(
            List<CapturedNativeCancellationEvent> cancellationEvents, MediaLifecycleEventIntent event) {
        recordCancellationEvent(cancellationEvents, event.eventType(), event.aggregateId(),
                event.eventId(), event.causationId(), event.correlationId());
    }

    private static void recordCancellationEvent(
            List<CapturedNativeCancellationEvent> cancellationEvents, String eventType, String aggregateId,
            String eventId, String causationId, String correlationId) {
        if ("media.job.cancel_requested".equals(eventType) || "media.job.cancelled".equals(eventType)) {
            cancellationEvents.add(new CapturedNativeCancellationEvent(
                    eventType, aggregateId, eventId, causationId, correlationId));
        }
    }

    private record CapturedNativeCancellationEvent(
            String eventType, String aggregateId, String eventId, String causationId, String correlationId) { }

    private static com.ghatana.media.runtime.MediaTranscriptContracts.MediaTranscriptStore
            transcriptStore() {
        return new com.ghatana.media.runtime.MediaTranscriptContracts.MediaTranscriptStore() {
            @Override public com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptRevision
                    append(com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptDraft draft) {
                throw new UnsupportedOperationException("test store does not write transcripts");
            }
            @Override public java.util.List<com.ghatana.media.runtime.MediaTranscriptContracts
                    .TranscriptRevision> revisions(String tenantId, String transcriptId) {
                return java.util.List.of();
            }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return true; }
            @Override public void close() { }
        };
    }

    private static MediaSourceAuthorizationContracts.Authority allowAllAuthority() {
        return new MediaSourceAuthorizationContracts.Authority() {
            @Override public String authorityId() { return "fixture-authority"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public MediaSourceAuthorizationContracts.Decision resolve(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                if (!authenticated.tenantId().equals(request.tenantId())
                        || !authenticated.principalId().equals(request.principalId())) {
                    return new MediaSourceAuthorizationContracts.Decision(
                            MediaSourceAuthorizationContracts.Status.DENIED, null);
                }
                Instant now = Instant.now();
                var evidence = new MediaSourceAuthorizationContracts.Evidence(
                        authorityId(), "decision-" + request.artifactId(),
                        request.tenantId(), request.principalId(), "fixture-owner",
                        request.artifactId(), request.sourceVersion(), request.sourceSha256(),
                        request.operation(), request.purpose(), request.providerId(),
                        request.providerVersion(), request.processingBoundary(),
                        request.processingRegion(), request.providerRetention(),
                        Set.of(request.operation().toLowerCase(java.util.Locale.ROOT)),
                        Set.of(request.processingRegion()), Set.of(request.providerRetention()),
                        "rights-1", "policy-1", "policy-v1",
                        MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                        MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                        "", "fixture-clock", 0, now.minusSeconds(1), now.plusSeconds(300),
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

    /** Fixture authority identical to {@link #allowAllAuthority()} except one denied operation. */
    private static MediaSourceAuthorizationContracts.Authority denyOperationAuthority(String operation) {
        var delegate = allowAllAuthority();
        return new MediaSourceAuthorizationContracts.Authority() {
            @Override public String authorityId() { return "fixture-authority"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public MediaSourceAuthorizationContracts.Decision resolve(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                if (operation.equals(request.operation())) {
                    return new MediaSourceAuthorizationContracts.Decision(
                            MediaSourceAuthorizationContracts.Status.DENIED, null);
                }
                return delegate.resolve(request, authenticated);
            }
            @Override public MediaSourceAuthorizationContracts.Decision revalidate(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.Evidence expectedEvidence,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                return delegate.revalidate(request, expectedEvidence, authenticated);
            }
        };
    }

    private static MediaSourceAuthorizationContracts.Authority denyAuthority() {
        return new MediaSourceAuthorizationContracts.Authority() {
            @Override public String authorityId() { return "fixture-authority"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public MediaSourceAuthorizationContracts.Decision resolve(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.DENIED, null);
            }
            @Override public MediaSourceAuthorizationContracts.Decision revalidate(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.Evidence expectedEvidence,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.DENIED, null);
            }
        };
    }

    /**
     * Synthetic admission fixture: submits declared children and reports their immediate
     * snapshots. Successful fusion coverage uses DelegatingMultimodalProvider so parent
     * completion is based on terminal child readback.
     */
    private static MediaProcessingProvider mmProvider(AtomicInteger calls) {
        return new MediaProcessingProvider() {
            @Override public String providerId() { return "test-mm"; }
            @Override public String providerVersion() { return "v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.MULTIMODAL); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public String processingRegion() { return "local"; }
            @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                calls.incrementAndGet();
                MediaChildJobDispatcher dispatcher = context.requireChildDispatcher();
                MultimodalOperationSpec spec = MultimodalOperationSpec.from(context.request());
                List<Object> observations = new java.util.ArrayList<>();
                for (var child : spec.children()) {
                    var childRequest = new ProcessingJobRequest(
                            MultimodalOperationSpec.childRequestId(
                                    context.request().requestId(), child.childKey()),
                            context.request().tenantId(), context.request().principalId(),
                            context.request().correlationId() + ":" + child.childKey(), child.artifactId(),
                            child.artifactVersion(), child.jobType(), child.providerHint(),
                            child.parameters(), context.request().governanceContext());
                    var childJob = dispatcher.submitChild(childRequest);
                    observations.add(Map.of(
                            "childJobId", childJob.jobId(),
                            "childJobType", childJob.jobType().name(),
                            "observations", childJob.result()));
                }
                return CompletableFuture.completedFuture(
                        Map.<String, Object>of("observations", observations));
            }
        };
    }

    /** STT test provider returning a governed grounded transcript shape. */
    private static MediaProcessingProvider sttProvider() {
        return sttProvider(Map.of("text", "grounded transcript"));
    }

    /** STT test provider returning the supplied governed result. */
    private static MediaProcessingProvider sttProvider(Map<String, Object> result) {
        return new MediaProcessingProvider() {
            @Override public String providerId() { return "test-stt"; }
            @Override public String providerVersion() { return "v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.SPEECH_TO_TEXT); }
            @Override public java.util.Optional<com.ghatana.media.runtime
                    .MediaSpeechToTextAdmission.Profile> speechToTextProfile() {
                return java.util.Optional.of(new com.ghatana.media.runtime
                        .MediaSpeechToTextAdmission.Profile(
                        "test-stt", "v1", "profile-a", "v1",
                        "sha256:" + "a".repeat(64),
                        com.ghatana.media.runtime.MediaSpeechToTextAdmission
                                .ProfileQualification.QUALIFIED,
                        Set.of("en-US"), false,
                        com.ghatana.media.runtime.MediaSpeechToTextAdmission
                                .TimingDisposition.SOURCE_CLOCK_BOUND,
                        "fixture-qualification-evidence"));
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

    /** Vision test provider returning the supplied governed result. */
    private static MediaProcessingProvider visionProvider(Map<String, Object> result) {
        return visionProvider(result, new AtomicInteger());
    }

    private static MediaProcessingProvider visionProvider(Map<String, Object> result, AtomicInteger calls) {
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
                calls.incrementAndGet();
                return CompletableFuture.completedFuture(result);
            }
        };
    }

    /**
     * STT test provider whose attempt stays in flight until cancelled; its cancel is
     * provider-confirmed so the canonical child cancel path is exercised end to end.
     */
    private static MediaProcessingProvider pendingCancellableSttProvider() {
        return pendingSttProvider(
                com.ghatana.media.runtime.MediaRuntimeContracts.CancellationOutcome.CONFIRMED);
    }

    private static MediaProcessingProvider pendingSttProvider(
            com.ghatana.media.runtime.MediaRuntimeContracts.CancellationOutcome cancelOutcome) {
        return new MediaProcessingProvider() {
            @Override public String providerId() { return "test-stt-pending"; }
            @Override public String providerVersion() { return "v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.SPEECH_TO_TEXT); }
            @Override public java.util.Optional<com.ghatana.media.runtime
                    .MediaSpeechToTextAdmission.Profile> speechToTextProfile() {
                return java.util.Optional.of(new com.ghatana.media.runtime
                        .MediaSpeechToTextAdmission.Profile(
                        "test-stt-pending", "v1", "profile-a", "v1",
                        "sha256:" + "a".repeat(64),
                        com.ghatana.media.runtime.MediaSpeechToTextAdmission
                                .ProfileQualification.QUALIFIED,
                        Set.of("en-US"), false,
                        com.ghatana.media.runtime.MediaSpeechToTextAdmission
                                .TimingDisposition.SOURCE_CLOCK_BOUND,
                        "fixture-qualification-evidence"));
            }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public String processingRegion() { return "local"; }
            @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                return new CompletableFuture<>();
            }
            @Override public com.ghatana.media.runtime.MediaRuntimeContracts.CancellationOutcome cancel(
                    String tenantId, String principalId, String correlationId, String jobId) {
                return cancelOutcome;
            }
        };
    }

    private static Map<String, Object> sttParameters() {
        return Map.of(
                "profileId", "profile-a",
                "profileVersion", "v1",
                "profileConfigurationDigest", "sha256:" + "a".repeat(64),
                "languageIntent", Map.of("mode", "EXPLICIT", "languageTag", "en-US"));
    }

    private static MultimodalOperationSpec clockedSpec(
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact source,
            List<MultimodalOperationSpec.ChildOperationSpec> children) {
        return new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION,
                TARGET_CAPABILITY_REF,
                TARGET_OPERATION_REF,
                1, source.artifactId(), source.version().value(), source.sha256(),
                children,
                new MultimodalOperationSpec.SourceClockBinding(
                        "fixture-clock-evidence", 48_000, 0, "src-clock", 96_000),
                Map.of("purpose", "mm-observe"));
    }

    private static MultimodalOperationSpec spec(
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact source,
            List<MultimodalOperationSpec.ChildOperationSpec> children) {
        List<MultimodalOperationSpec.ChildOperationSpec> actual = children.isEmpty()
                ? List.of(new MultimodalOperationSpec.ChildOperationSpec("stt",
                        JobType.SPEECH_TO_TEXT, source.artifactId(), source.version().value(),
                        source.sha256(), "", sttParameters()))
                : children;
        return new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION,
                TARGET_CAPABILITY_REF,
                TARGET_OPERATION_REF,
                1, source.artifactId(), source.version().value(), source.sha256(),
                actual, null, Map.of());
    }

    private static ProcessingJobRequest mmRequest(
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact source,
            MultimodalOperationSpec spec) {
        return new ProcessingJobRequest("req-mm", "tenant-a", "principal-a", "correlation-mm",
                source.artifactId(), source.version().value(), JobType.MULTIMODAL, "",
                Map.of(MultimodalOperationSpec.PARAMETERS_KEY, spec.toParametersValue()),
                governance(), spec.operationRef(), (long) spec.operationVersion());
    }

    private static MediaGovernanceContext governance() {
        return new MediaGovernanceContext(
                "consent-a", "mm-observe",
                com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification.CONFIDENTIAL,
                "us", Set.of("us"), true, "short-lived-media", false, false, "",
                com.ghatana.media.runtime.MediaRuntimeContracts.BiometricSensitivity.NONE,
                com.ghatana.media.runtime.MediaRuntimeContracts.AutomationRisk.ASSISTIVE);
    }

    private static Map<String, Object> sourceClockMetadata() {
        return Map.of("sourceClockId", "fixture-clock",
                "sourceClockMappingEvidenceRef", "fixture-clock-evidence",
                "sourceClockTicksPerSecond", 1,
                "sourceDurationTicks", 1);
    }

    private static ProcessingJob submitAuthenticated(MediaRuntime runtime, ProcessingJobRequest request) {
        return runtime.submit(request, new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                request.tenantId(), request.principalId(), Instant.now()));
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact artifact(
            MediaRuntime runtime, String tenantId, String principalId) throws Exception {
        return artifact(runtime, tenantId, principalId, Map.of());
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact artifact(
            MediaRuntime runtime, String tenantId, String principalId,
            Map<String, Object> metadata) throws Exception {
        byte[] bytes = ("mm-source-" + java.util.UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        var upload = runtime.beginUpload(new com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest(
                tenantId, principalId, "source.wav", "audio/wav", bytes.length,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                "CONFIDENTIAL", Duration.ofMinutes(10), metadata), "mm-upload-" + java.util.UUID.randomUUID());
        runtime.appendChunk(tenantId, principalId, upload.uploadId(), 0, bytes);
        return runtime.completeUpload(tenantId, principalId, upload.uploadId());
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact artifact(
            MediaRuntime runtime, String tenantId, String principalId,
            Map<String, Object> metadata, String workspaceId) throws Exception {
        byte[] bytes = ("mm-source-" + java.util.UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        var principal = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                tenantId, principalId, Instant.now());
        var upload = runtime.beginUpload(new com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest(
                tenantId, principalId, "source.wav", "audio/wav", bytes.length,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                "CONFIDENTIAL", Duration.ofMinutes(10), metadata), "mm-upload-" + java.util.UUID.randomUUID(),
                principal, "mm-workspace-fixture", workspaceId);
        runtime.appendChunk(tenantId, principalId, upload.uploadId(), 0, bytes);
        return runtime.completeUpload(principal, upload.uploadId());
    }

    private static void assertMultimodalChildWorkspaceRejected(String childWorkspaceId) throws Exception {
        var root = Files.createTempDirectory("media-mm-child-workspace-reject-");
        var backingStore = new LocalMediaRuntimeSupport.JobStore();
        var workspaceStore = workspaceTrackingJobStore(backingStore);
        var runtime = runtimeWithAuthority(root, workspaceStore.store(),
                List.of(mmProvider(new AtomicInteger()), visionProvider(Map.of())), allowAllAuthority());
        try {
            String workspaceId = "workspace-mm-parent";
            var source = artifact(runtime, "tenant-a", "principal-a", Map.of(), workspaceId);
            var child = childWorkspaceId == null
                    ? artifact(runtime, "tenant-a", "principal-a", Map.of())
                    : artifact(runtime, "tenant-a", "principal-a", Map.of(), childWorkspaceId);
            var spec = spec(source, List.of(new MultimodalOperationSpec.ChildOperationSpec(
                    "vision", JobType.VISION, child.artifactId(), child.version().value(),
                    child.sha256(), "", Map.of())));
            var authenticated = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                    "tenant-a", "principal-a", Instant.now());

            var accepted = runtime.submit(mmRequest(source, spec), authenticated, workspaceId);
            awaitTerminal(backingStore, accepted.jobId());

            assertThat(backingStore.findByRequest("tenant-a", "req-mm:vision")).isEmpty();
            assertThat(workspaceStore.workspaceByJob()).containsKey(accepted.jobId());
        } finally {
            runtime.close();
        }
    }

    private record WorkspaceTrackingJobStore(MediaJobStore store, Map<String, String> workspaceByJob) { }

    private static WorkspaceTrackingJobStore workspaceTrackingJobStore(LocalMediaRuntimeSupport.JobStore backing) {
        var workspaces = new java.util.concurrent.ConcurrentHashMap<String, String>();
        MediaJobStore store = (MediaJobStore) Proxy.newProxyInstance(
                MediaJobStore.class.getClassLoader(), new Class<?>[] {MediaJobStore.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("lifecycleWorkspaceId") && arguments != null
                            && arguments.length == 2) {
                        return java.util.Optional.ofNullable(workspaces.get((String) arguments[1]));
                    }
                    if (method.getName().equals("create") && arguments != null && arguments.length == 6) {
                        ProcessingJob stored = backing.create(
                                (ProcessingJob) arguments[0], (String) arguments[1],
                                (com.ghatana.media.runtime.MediaRuntimeContracts.SttSubmissionSnapshot) arguments[2],
                                (com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSnapshot) arguments[3],
                                (MediaLifecycleEvent) arguments[4]);
                        String workspaceId = (String) arguments[5];
                        if (workspaceId != null) workspaces.put(stored.jobId(), workspaceId);
                        return stored;
                    }
                    try {
                        return method.invoke(backing, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        return new WorkspaceTrackingJobStore(store, workspaces);
    }

    private static void awaitTerminal(
            LocalMediaRuntimeSupport.JobStore store, String jobId) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            var job = store.find("tenant-a", jobId);
            if (job.isPresent() && Set.of(JobStatus.COMPLETED, JobStatus.FAILED,
                    JobStatus.CANCELLED, JobStatus.OUTCOME_UNKNOWN).contains(job.orElseThrow().status())) {
                return;
            }
            Thread.sleep(25);
        }
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob awaitJob(
            LocalMediaRuntimeSupport.JobStore store, String requestId) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            var job = store.findByRequest("tenant-a", requestId);
            if (job.isPresent()) return job.orElseThrow();
            Thread.sleep(25);
        }
        throw new AssertionError("durable child job never appeared: " + requestId
                + " jobs=" + store.list("tenant-a", 100));
    }
}
