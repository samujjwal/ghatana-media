package com.ghatana.audio.video.multimodal.grpc;

import com.ghatana.audio.video.multimodal.grpc.proto.CanonicalOperationBinding;
import com.ghatana.audio.video.multimodal.grpc.proto.CanonicalAnalysisRequest;
import com.ghatana.audio.video.multimodal.grpc.proto.CanonicalAnalysisCriteria;
import com.ghatana.audio.video.multimodal.grpc.proto.CanonicalReferenceList;
import com.ghatana.media.runtime.MediaCapabilityNotAdmittedException;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactContentReadReceipt;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import io.grpc.Context;
import io.grpc.Deadline;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Unit coverage of the durable MM operation executor's submit/await/finality split. */
class MediaCanonicalOperationExecutorTest {

    private static final String SHA = "ab".repeat(32);
    private static final String MULTIMODAL_CAPABILITY_REF = "media.multimodal.describe";
    private static final String MULTIMODAL_OPERATION_REF =
            "media.operation.capability.media-multimodal-describe";
    private static final String CROSS_MODAL_CAPABILITY_REF = "media.multimodal.analyze.cross-modal";
    private static final String CROSS_MODAL_OPERATION_REF =
            "media.operation.capability.media-multimodal-analyze-cross-modal";
    private static final AuthenticatedPrincipal AUTH =
            new AuthenticatedPrincipal("tenant-a", "principal-a", Instant.now());
    private static final ScheduledExecutorService DEADLINE_TIMER = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "multimodal-deadline-test");
        thread.setDaemon(true);
        return thread;
    });

    @Test
    void timeoutWinningDispatchGatePreventsLatePortAction() throws Exception {
        var gate = new MediaCanonicalOperationExecutor.PortCallDispatchGate();
        CountDownLatch workerAtDispatchBoundary = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        AtomicBoolean actionInvoked = new AtomicBoolean();
        AtomicBoolean dispatchWon = new AtomicBoolean();

        Thread worker = Thread.startVirtualThread(() -> {
            workerAtDispatchBoundary.countDown();
            awaitIgnoringInterrupts(releaseWorker);
            if (gate.tryDispatch()) {
                dispatchWon.set(true);
                actionInvoked.set(true);
            }
        });
        try {
            assertThat(workerAtDispatchBoundary.await(1, TimeUnit.SECONDS)).isTrue();
            // Models the caller observing its deadline while the worker has passed its
            // initial budget check but has not yet crossed the actual effect boundary.
            gate.closeBeforeDispatch();
        } finally {
            releaseWorker.countDown();
            worker.join(1_000);
        }

        assertThat(worker.isAlive()).isFalse();
        assertThat(dispatchWon).isFalse();
        assertThat(actionInvoked).isFalse();
        assertThat(gate.dispatched()).isFalse();
    }

    @Test
    void deadlineBeforeInlineUploadDispatchDoesNotMarkEffectStartedOrCallPort() throws Exception {
        byte[] payload = "deadline-before-upload-dispatch".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var port = new FixturePort().withSource(Map.of());
        CountDownLatch beforeUploadDispatch = new CountDownLatch(1);
        CountDownLatch releaseUploadDispatch = new CountDownLatch(1);
        CountDownLatch uploadDispatchResumed = new CountDownLatch(1);
        AtomicInteger portCallCount = new AtomicInteger();
        ThreadPoolExecutor workers = new ThreadPoolExecutor(
                1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
        var executor = new MediaCanonicalOperationExecutor(
                port, Duration.ofMillis(180), Duration.ofMillis(5), workers, () -> {
                    if (portCallCount.incrementAndGet() == 2) {
                        beforeUploadDispatch.countDown();
                        awaitIgnoringInterrupts(releaseUploadDispatch);
                        uploadDispatchResumed.countDown();
                    }
                });
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread execution = Thread.startVirtualThread(() -> {
            try {
                executor.execute(binding(), MULTIMODAL_OPERATION_REF, inlineOperation(payload), AUTH);
            } catch (Throwable thrown) {
                failure.set(thrown);
            }
        });

        try {
            assertThat(beforeUploadDispatch.await(1, TimeUnit.SECONDS)).isTrue();
            execution.join(1_000);
            assertThat(execution.isAlive()).isFalse();
            assertThat(failure.get()).isInstanceOf(CanonicalOperationDeadlineExceededException.class);
        } finally {
            releaseUploadDispatch.countDown();
            execution.join(1_000);
            workers.shutdownNow();
        }

        assertThat(uploadDispatchResumed.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(port.uploads).isEmpty();
        assertThat(port.submitted).isEmpty();
    }

    @Test
    void completedParentFusesAndSpecBindsArtifactDeclaredSourceClock() throws Exception {
        var port = new FixturePort().withSource(clockMetadata())
                .thenStatuses(JobStatus.RUNNING, JobStatus.COMPLETED);
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        CanonicalOperation<CanonicalOperationOutcome> operation = operation();

        CanonicalOperationOutcome outcome = executor.execute(
                binding(), MULTIMODAL_OPERATION_REF, operation, AUTH);

        assertThat(outcome.status()).isEqualTo(JobStatus.COMPLETED);
        ProcessingJobRequest submitted = port.submitted.peek();
        assertThat(submitted.jobType()).isEqualTo(JobType.MULTIMODAL);
        assertThat(submitted.canonicalTargetOperationRef()).isEqualTo(MULTIMODAL_OPERATION_REF);
        assertThat(submitted.canonicalTargetOperationVersion()).isEqualTo(1L);
        MultimodalOperationSpec spec = MultimodalOperationSpec.from(submitted);
        MultimodalOperationSpec.SourceClockBinding clock = spec.sourceClock();
        assertThat(clock).isNotNull();
        assertThat(clock.clockId()).isEqualTo("src-clock");
        assertThat(clock.evidenceRef()).isEqualTo("ev-1");
        assertThat(clock.ticksPerSecond()).isEqualTo(48_000);
        assertThat(clock.durationTicks()).isEqualTo(96_000);
        assertThat(spec.children()).hasSize(1);
        assertThat(spec.plan()).isEqualTo(Map.of("purpose", "mm-observe"));
    }

    @Test
    void targetOperationIdentityMustMatchBeforeAnySourceReadOrSubmission() {
        var port = new FixturePort().withSource(Map.of());
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));

        assertThatThrownBy(() -> executor.execute(
                binding(), "media.operation.capability.media-multimodal-summarize", operation(), AUTH))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("target operation reference and version");
        assertThat(port.artifactReads).hasValue(0);
        assertThat(port.uploads).isEmpty();
        assertThat(port.submitted).isEmpty();

        CanonicalOperationBinding unsupportedVersion = binding().toBuilder().setOperationVersion(2).build();
        assertThatThrownBy(() -> executor.execute(
                unsupportedVersion, MULTIMODAL_OPERATION_REF, operation(), AUTH))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("target operation reference and version");
        assertThat(port.artifactReads).hasValue(0);
        assertThat(port.submitted).isEmpty();
    }

    @Test
    void emptyChildPlanFailsBeforeAnySourceReadUploadOrSubmission() {
        var port = new FixturePort().withSource(Map.of());
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        CanonicalOperation<CanonicalOperationOutcome> noChildren = CanonicalOperations.of(
                CanonicalOperations.plan(MULTIMODAL_CAPABILITY_REF, List.of()),
                () -> null, outcome -> outcome);

        assertThatThrownBy(() -> executor.execute(
                binding(), MULTIMODAL_OPERATION_REF, noChildren, AUTH))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least one modality child");

        assertThat(port.artifactReads).hasValue(0);
        assertThat(port.uploads).isEmpty();
        assertThat(port.submitted).isEmpty();
    }

    @Test
    void canonicalCrossModalDimensionsAreValidatedBeforeAnyArtifactReadOrUpload() {
        List<CanonicalOperationBinding> invalidBindings = List.of(
                crossModalBinding(List.of()),
                crossModalBinding(java.util.Collections.nCopies(33, "media.dimension.audio")),
                crossModalBinding(List.of("not a dimension reference")),
                crossModalBinding(List.of("a".repeat(129))),
                binding().toBuilder()
                        .setCapabilityRef(CROSS_MODAL_CAPABILITY_REF)
                        .setOperationRef(CROSS_MODAL_OPERATION_REF)
                        .build(),
                crossModalBinding(CanonicalAnalysisRequest.newBuilder()
                        .addDimensions("media.dimension.audio")
                        .build()),
                crossModalBinding(canonicalAnalysisRequest(List.of("media.dimension.audio"))
                        .setCriteria(CanonicalAnalysisCriteria.newBuilder()
                                .addSubjectRefs("subject-v1")
                                .setAnalysisMethodRef("method-v1")
                                .setProfileRef("profile-v1")
                                .setConfigurationDigest("not-a-digest")
                                .setPurposeRef("purpose-v1"))
                        .build()),
                crossModalBinding(canonicalAnalysisRequest(List.of("media.dimension.audio"))
                        .setCriteria(CanonicalAnalysisCriteria.newBuilder()
                                .addSubjectRefs("subject-v1")
                                .addSubjectRefs("subject-v1")
                                .setAnalysisMethodRef("method-v1")
                                .setProfileRef("profile-v1")
                                .setConfigurationDigest("sha256:" + "a".repeat(64))
                                .setPurposeRef("purpose-v1"))
                        .build()),
                crossModalBinding(canonicalAnalysisRequest(List.of("media.dimension.audio"))
                        .setPageSize(101)
                        .build()),
                crossModalBinding(canonicalAnalysisRequest(List.of("media.dimension.audio"))
                        .setCriteria(canonicalAnalysisRequest(List.of("media.dimension.audio"))
                                .getCriteria().toBuilder()
                                .setRegionOrChannelRefs(CanonicalReferenceList.newBuilder()
                                        .addValues("channel-v1")
                                        .addValues("channel-v1")))
                        .build()),
                crossModalBinding(List.of("media.dimension.audio")).toBuilder()
                        .addDimensions("media.dimension.video")
                        .build());

        for (CanonicalOperationBinding invalidBinding : invalidBindings) {
            var port = new FixturePort().withSource(Map.of());
            var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));

            assertThatThrownBy(() -> executor.execute(
                    invalidBinding, CROSS_MODAL_OPERATION_REF, crossModalOperation(), AUTH))
                    .isInstanceOf(IllegalArgumentException.class);

            assertThat(port.artifactReads).hasValue(0);
            assertThat(port.uploads).isEmpty();
            assertThat(port.submitted).isEmpty();
        }
    }

    @Test
    void canonicalCrossModalRequestRoundTripsExactPdp1CriteriaAndOptions() throws Exception {
        List<String> dimensions = List.of("media.dimension.audio", "media.dimension.video");
        CanonicalAnalysisRequest request = canonicalAnalysisRequest(dimensions)
                .setTimeRange("source-time-window-v1")
                .setPageSize(17)
                .setPageToken("page-token-v1")
                .setCriteria(canonicalAnalysisRequest(dimensions).getCriteria().toBuilder()
                        .addSubjectRefs("subject-v2")
                        .setAnalysisMethodRef("method-v2")
                        .setProfileRef("profile-v2")
                        .setConfigurationDigest("sha256:" + "b".repeat(64))
                        .setPurposeRef("purpose-v2")
                        .setSourceTimeRangeRef("source-clock-range-v2")
                        .setRegionOrChannelRefs(CanonicalReferenceList.newBuilder()
                                .addValues("region-v2")
                                .addValues("channel-v2"))
                        .setUncertaintyPolicyRef("uncertainty-policy-v2"))
                .build();
        FixturePort port = new FixturePort() {
            @Override public Optional<MediaArtifact> artifact(
                    String tenantId, String principalId, String artifactId) {
                Optional<MediaArtifact> existing = super.artifact(tenantId, principalId, artifactId);
                if (existing.isPresent()) return existing;
                if ("vision-art".equals(artifactId)) {
                    return Optional.of(new MediaArtifact("tenant-a", "principal-a", "vision-art",
                            "vision.bin", "application/octet-stream", 4, SHA, "ref", "CONFIDENTIAL",
                            Instant.now(), Instant.now().plusSeconds(3_600), Map.of()));
                }
                return Optional.empty();
            }
        }.withSource(Map.of()).thenStatuses(JobStatus.COMPLETED);
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));

        executor.execute(crossModalBinding(request), CROSS_MODAL_OPERATION_REF,
                crossModalOperation(), AUTH);

        ProcessingJobRequest submitted = port.submitted.peek();
        MultimodalOperationSpec spec = MultimodalOperationSpec.from(submitted);
        assertThat(spec.boundSourceVersionId()).contains(port.source.versionId());
        assertThat(spec.boundChildVersionId("stt")).isPresent();
        assertThat(spec.boundChildVersionId("vision")).isPresent();
        assertThat(spec.matchesRequest(submitted, port.source)).isTrue();
        var anotherVersion = new MediaArtifact(port.source.tenantId(), port.source.principalId(),
                port.source.artifactId(), "another-owner-version", port.source.fileName(), port.source.contentType(),
                port.source.sizeBytes(), port.source.sha256(), port.source.objectReference(), port.source.classification(),
                port.source.createdAt(), port.source.expiresAt(), port.source.metadata());
        assertThat(spec.matchesRequest(submitted, anotherVersion)).isFalse();
        assertThat(spec.plan().get("analysisRequest")).isEqualTo(Map.of(
                "dimensions", dimensions,
                "timeRange", "source-time-window-v1",
                "pageSize", 17,
                "pageToken", "page-token-v1",
                "criteria", Map.of(
                        "subjectRefs", List.of("subject-v1", "subject-v2"),
                        "analysisMethodRef", "method-v2",
                        "profileRef", "profile-v2",
                        "configurationDigest", "sha256:" + "b".repeat(64),
                        "purposeRef", "purpose-v2",
                        "sourceTimeRangeRef", "source-clock-range-v2",
                        "regionOrChannelRefs", List.of("region-v2", "channel-v2"),
                        "uncertaintyPolicyRef", "uncertainty-policy-v2")));
        assertThat(MultimodalOperationSpec.fromParameterValue(spec.toParametersValue()).plan())
                .isEqualTo(spec.plan());
        assertThat(port.uploads).isEmpty();
    }

    @Test
    void canonicalCrossModalRequestPresenceAndCriteriaBindSameRequestIdFingerprint() throws Exception {
        FixturePort port = new FixturePort() {
            @Override public Optional<MediaArtifact> artifact(
                    String tenantId, String principalId, String artifactId) {
                Optional<MediaArtifact> existing = super.artifact(tenantId, principalId, artifactId);
                if (existing.isPresent()) return existing;
                if ("vision-art".equals(artifactId)) {
                    return Optional.of(new MediaArtifact("tenant-a", "principal-a", "vision-art",
                            "vision.bin", "application/octet-stream", 4, SHA, "ref", "CONFIDENTIAL",
                            Instant.now(), Instant.now().plusSeconds(3_600), Map.of()));
                }
                return Optional.empty();
            }
        }.withSource(Map.of()).thenStatuses(JobStatus.COMPLETED, JobStatus.COMPLETED);
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        List<String> firstDimensions = new ArrayList<>();
        for (int index = 0; index < 32; index++) firstDimensions.add("dimension-" + index);
        firstDimensions.set(0, "media.dimension.audio");
        firstDimensions.set(1, "media.dimension.audio");
        firstDimensions.set(31, "a".repeat(128));
        firstDimensions = List.copyOf(firstDimensions);
        CanonicalAnalysisRequest firstRequest = canonicalAnalysisRequest(firstDimensions).build();
        CanonicalAnalysisRequest secondRequest = canonicalAnalysisRequest(
                List.of("media.dimension.video", "media.dimension.audio"))
                .setCriteria(canonicalAnalysisRequest(List.of("media.dimension.video"))
                        .getCriteria().toBuilder()
                        .setProfileRef("profile-v2")
                        .setRegionOrChannelRefs(CanonicalReferenceList.newBuilder()))
                .build();

        executor.execute(crossModalBinding(firstRequest), CROSS_MODAL_OPERATION_REF,
                crossModalOperation(), AUTH);
        executor.execute(crossModalBinding(secondRequest), CROSS_MODAL_OPERATION_REF,
                crossModalOperation(), AUTH);

        ProcessingJobRequest first = port.submitted.getFirst();
        ProcessingJobRequest second = port.submitted.getLast();
        assertThat(first.requestId()).isEqualTo(second.requestId());
        MultimodalOperationSpec firstSpec = MultimodalOperationSpec.from(first);
        MultimodalOperationSpec secondSpec = MultimodalOperationSpec.from(second);
        assertThat(firstSpec.plan().get("analysisRequest")).isEqualTo(Map.of(
                "dimensions", firstDimensions,
                "criteria", Map.of(
                        "subjectRefs", List.of("subject-v1"),
                        "analysisMethodRef", "analysis-method-v1",
                        "profileRef", "profile-v1",
                        "configurationDigest", "sha256:" + "a".repeat(64),
                        "purposeRef", "purpose-v1")));
        assertThat(secondSpec.plan().get("analysisRequest")).isEqualTo(Map.of(
                "dimensions", List.of("media.dimension.video", "media.dimension.audio"),
                "criteria", Map.of(
                        "subjectRefs", List.of("subject-v1"),
                        "analysisMethodRef", "analysis-method-v1",
                        "profileRef", "profile-v2",
                        "configurationDigest", "sha256:" + "a".repeat(64),
                        "purposeRef", "purpose-v1",
                        "regionOrChannelRefs", List.of())));
        assertThat(firstSpec.specDigest()).isNotEqualTo(secondSpec.specDigest());
        assertThat(com.ghatana.media.runtime.MediaJobRequestFingerprint.compute(first, List.of()))
                .isNotEqualTo(com.ghatana.media.runtime.MediaJobRequestFingerprint.compute(second, List.of()));
        assertThat(port.uploads).isEmpty();
    }

    @Test
    void parentStillRunningAtDeadlineThrowsUnknownCarryingJobId() {
        var port = new FixturePort().withSource(Map.of())
                .thenStatuses(JobStatus.RUNNING);
        var executor = executor(port, Duration.ofMillis(40), Duration.ofMillis(5));
        assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation(), AUTH))
                .isInstanceOf(CanonicalOperationUnknownException.class)
                .satisfies(error -> assertThat(
                        ((CanonicalOperationUnknownException) error).jobId()).isEqualTo("job-1"));
    }

    @Test
    void callerDeadlineAfterSubmitReturnsUnknownWithJobIdInsteadOfLateSuccess() {
        var port = new FixturePort().withSource(Map.of()).thenStatuses(JobStatus.RUNNING);
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        Context request = Context.current().withDeadline(Deadline.after(150, TimeUnit.MILLISECONDS), DEADLINE_TIMER);
        Context previous = request.attach();
        try {
            assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation(), AUTH))
                    .isInstanceOf(CanonicalOperationUnknownException.class)
                    .satisfies(error -> assertThat(
                            ((CanonicalOperationUnknownException) error).jobId()).isEqualTo("job-1"));
            assertThat(port.submitted).hasSize(1);
        } finally {
            request.detach(previous);
        }
    }

    @Test
    void blockedSourceReadStopsAtOperationDeadlineAndCannotContinueToSubmit() throws Exception {
        CountDownLatch readStarted = new CountDownLatch(1);
        CountDownLatch releaseRead = new CountDownLatch(1);
        CountDownLatch readReturned = new CountDownLatch(1);
        AtomicBoolean fused = new AtomicBoolean();
        FixturePort port = new FixturePort() {
            @Override public Optional<MediaArtifact> artifact(String tenantId, String principalId, String artifactId) {
                if ("src".equals(artifactId)) {
                    readStarted.countDown();
                    awaitIgnoringInterrupts(releaseRead);
                    readReturned.countDown();
                }
                return super.artifact(tenantId, principalId, artifactId);
            }
        };
        port.withSource(Map.of());
        var executor = executor(port, Duration.ofMillis(100), Duration.ofMillis(5));
        CanonicalOperation<CanonicalOperationOutcome> operation = CanonicalOperations.of(
                CanonicalOperations.plan(MULTIMODAL_CAPABILITY_REF, List.of(
                        CanonicalOperations.childArtifact("stt", JobType.SPEECH_TO_TEXT, "child-art"))),
                () -> null, outcome -> { fused.set(true); return outcome; });

        try {
            assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation, AUTH))
                    .isInstanceOf(io.grpc.StatusRuntimeException.class)
                    .satisfies(failure -> assertThat(io.grpc.Status.fromThrowable((Throwable) failure).getCode())
                            .isEqualTo(io.grpc.Status.Code.DEADLINE_EXCEEDED));
            assertThat(readStarted.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(port.submitted).isEmpty();
        } finally {
            releaseRead.countDown();
        }
        assertThat(readReturned.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(port.submitted).isEmpty();
        assertThat(fused).isFalse();
    }

    @Test
    void expiredCallerDeadlineRejectsBeforeSourceReadOrSubmit() {
        var port = new FixturePort().withSource(Map.of());
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        Context.CancellableContext request = Context.current()
                .withDeadline(Deadline.after(-1, TimeUnit.MILLISECONDS), DEADLINE_TIMER);
        Context previous = request.attach();
        try {
            assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation(), AUTH))
                    .isInstanceOf(io.grpc.StatusRuntimeException.class)
                    .satisfies(failure -> assertThat(io.grpc.Status.fromThrowable((Throwable) failure).getCode())
                            .isEqualTo(io.grpc.Status.Code.DEADLINE_EXCEEDED));
            assertThat(port.artifactReads.get()).isZero();
            assertThat(port.submitted).isEmpty();
        } finally {
            request.detach(previous);
            request.cancel(null);
        }
    }

    @Test
    void blockedSubmitTimesOutUnknownAndLateJobReturnCannotFuseSuccess() throws Exception {
        CountDownLatch submitStarted = new CountDownLatch(1);
        CountDownLatch releaseSubmit = new CountDownLatch(1);
        CountDownLatch submitReturned = new CountDownLatch(1);
        AtomicBoolean fused = new AtomicBoolean();
        FixturePort port = new FixturePort() {
            @Override public ProcessingJob submit(
                    ProcessingJobRequest request, AuthenticatedPrincipal authenticated) {
                submitStarted.countDown();
                awaitIgnoringInterrupts(releaseSubmit);
                ProcessingJob job = super.submit(request, authenticated);
                submitReturned.countDown();
                return job;
            }
        };
        port.withSource(Map.of());
        var executor = executor(port, Duration.ofMillis(100), Duration.ofMillis(5));
        CanonicalOperation<CanonicalOperationOutcome> operation = CanonicalOperations.of(
                CanonicalOperations.plan(MULTIMODAL_CAPABILITY_REF, List.of(
                        CanonicalOperations.childArtifact("stt", JobType.SPEECH_TO_TEXT, "child-art"))),
                () -> null, outcome -> { fused.set(true); return outcome; });

        try {
            assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation, AUTH))
                    .isInstanceOf(CanonicalOperationUnknownException.class)
                    .satisfies(failure -> assertThat(
                            ((CanonicalOperationUnknownException) failure).jobId()).isNull());
            assertThat(submitStarted.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(port.submitted).isEmpty();
        } finally {
            releaseSubmit.countDown();
        }
        assertThat(submitReturned.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(port.submitted).hasSize(1);
        assertThat(fused).isFalse();
    }

    @Test
    void startedInlineUploadTimeoutIsUnknownAndDoesNotContinueWithLateSession() throws Exception {
        byte[] payload = "pcm-fixture".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        CountDownLatch uploadStarted = new CountDownLatch(1);
        CountDownLatch releaseUpload = new CountDownLatch(1);
        CountDownLatch uploadReturned = new CountDownLatch(1);
        FixturePort port = new FixturePort() {
            @Override public UploadSession beginUpload(
                    UploadRequest request, String idempotencyKey, AuthenticatedPrincipal authenticated) {
                uploadStarted.countDown();
                awaitIgnoringInterrupts(releaseUpload);
                UploadSession session = super.beginUpload(request, idempotencyKey, authenticated);
                uploadReturned.countDown();
                return session;
            }
        };
        port.withSource(Map.of());
        var executor = executor(port, Duration.ofMillis(100), Duration.ofMillis(5));

        try {
            assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, inlineOperation(payload), AUTH))
                    .isInstanceOf(CanonicalOperationUnknownException.class)
                    .satisfies(failure -> assertThat(
                            ((CanonicalOperationUnknownException) failure).jobId()).isNull());
            assertThat(uploadStarted.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(port.submitted).isEmpty();
        } finally {
            releaseUpload.countDown();
        }
        assertThat(uploadReturned.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(port.submitted).isEmpty();
    }

    @Test
    void boundedPortQueueRejectsExcessCallersAsResourceExhausted() throws Exception {
        CountDownLatch firstReadStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstRead = new CountDownLatch(1);
        AtomicInteger sourceCalls = new AtomicInteger();
        FixturePort port = new FixturePort() {
            @Override public Optional<MediaArtifact> artifact(String tenantId, String principalId, String artifactId) {
                if ("src".equals(artifactId) && sourceCalls.incrementAndGet() == 1) {
                    firstReadStarted.countDown();
                    awaitIgnoringInterrupts(releaseFirstRead);
                }
                return super.artifact(tenantId, principalId, artifactId);
            }
        };
        port.withSource(Map.of());
        ThreadPoolExecutor boundedWorkers = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1), runnable -> {
                    Thread thread = new Thread(runnable, "multimodal-port-saturation-test");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        var executor = new MediaCanonicalOperationExecutor(
                port, Duration.ofSeconds(3), Duration.ofMillis(5), boundedWorkers);
        CanonicalOperationBinding staleBinding = binding().toBuilder()
                .setSourceVersionId("sha256:" + "cd".repeat(32)).build();
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        AtomicReference<Throwable> secondFailure = new AtomicReference<>();
        Thread first = startExecution(executor, staleBinding, firstFailure);
        Thread second = null;
        try {
            assertThat(firstReadStarted.await(1, TimeUnit.SECONDS)).isTrue();
            second = startExecution(executor, staleBinding, secondFailure);
            long queueDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (boundedWorkers.getQueue().size() != 1 && System.nanoTime() < queueDeadline) {
                Thread.onSpinWait();
            }
            assertThat(boundedWorkers.getQueue()).hasSize(1);

            assertThatThrownBy(() -> executor.execute(staleBinding, MULTIMODAL_OPERATION_REF, operation(), AUTH))
                    .isInstanceOf(io.grpc.StatusRuntimeException.class)
                    .satisfies(failure -> assertThat(io.grpc.Status.fromThrowable((Throwable) failure).getCode())
                            .isEqualTo(io.grpc.Status.Code.RESOURCE_EXHAUSTED));
        } finally {
            releaseFirstRead.countDown();
            first.join(1_000);
            if (second != null) second.join(1_000);
            boundedWorkers.shutdownNow();
        }
        assertThat(first.isAlive()).isFalse();
        assertThat(second).isNotNull();
        assertThat(second.isAlive()).isFalse();
        assertThat(firstFailure.get()).isInstanceOf(IllegalArgumentException.class);
        assertThat(secondFailure.get()).isInstanceOf(IllegalArgumentException.class);
        assertThat(port.submitted).isEmpty();
    }

    @Test
    void contextCancellationInterruptsStartedSubmitAndReturnsUnknown() throws Exception {
        CountDownLatch submitStarted = new CountDownLatch(1);
        CountDownLatch releaseSubmit = new CountDownLatch(1);
        CountDownLatch submitReturned = new CountDownLatch(1);
        AtomicBoolean fused = new AtomicBoolean();
        FixturePort port = new FixturePort() {
            @Override public ProcessingJob submit(
                    ProcessingJobRequest request, AuthenticatedPrincipal authenticated) {
                submitStarted.countDown();
                awaitIgnoringInterrupts(releaseSubmit);
                ProcessingJob job = super.submit(request, authenticated);
                submitReturned.countDown();
                return job;
            }
        };
        port.withSource(Map.of());
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        CanonicalOperation<CanonicalOperationOutcome> operation = CanonicalOperations.of(
                CanonicalOperations.plan(MULTIMODAL_CAPABILITY_REF, List.of(
                        CanonicalOperations.childArtifact("stt", JobType.SPEECH_TO_TEXT, "child-art"))),
                () -> null, outcome -> { fused.set(true); return outcome; });
        Context.CancellableContext request = Context.current().withCancellation();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread caller = Thread.startVirtualThread(() -> {
            Context previous = request.attach();
            try {
                executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation, AUTH);
            } catch (Throwable thrown) {
                failure.set(thrown);
            } finally {
                request.detach(previous);
            }
        });
        try {
            assertThat(submitStarted.await(1, TimeUnit.SECONDS)).isTrue();
            request.cancel(null);
            caller.join(1_000);
            assertThat(caller.isAlive()).isFalse();
            assertThat(failure.get()).isInstanceOf(CanonicalOperationUnknownException.class)
                    .satisfies(thrown -> assertThat(
                            ((CanonicalOperationUnknownException) thrown).jobId()).isNull());
        } finally {
            releaseSubmit.countDown();
            caller.join(1_000);
            request.cancel(null);
        }
        assertThat(submitReturned.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(port.submitted).hasSize(1);
        assertThat(fused).isFalse();
    }

    @Test
    void cancelledQueuedReadIsRemovedImmediatelyAndReturnsCancelledWithoutDispatch() throws Exception {
        CountDownLatch firstReadStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstRead = new CountDownLatch(1);
        AtomicInteger sourceReads = new AtomicInteger();
        FixturePort port = new FixturePort() {
            @Override public Optional<MediaArtifact> artifact(String tenantId, String principalId, String artifactId) {
                if ("src".equals(artifactId)) {
                    sourceReads.incrementAndGet();
                    firstReadStarted.countDown();
                    awaitIgnoringInterrupts(releaseFirstRead);
                }
                return super.artifact(tenantId, principalId, artifactId);
            }
        };
        port.withSource(Map.of());
        ThreadPoolExecutor workers = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1), runnable -> {
                    Thread thread = new Thread(runnable, "multimodal-cancel-queue-test");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        var executor = new MediaCanonicalOperationExecutor(
                port, Duration.ofSeconds(3), Duration.ofMillis(5), workers);
        CanonicalOperationBinding staleBinding = binding().toBuilder()
                .setSourceVersionId("sha256:" + "cd".repeat(32)).build();
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        Thread first = startExecution(executor, staleBinding, firstFailure);
        Context.CancellableContext cancelledRequest = Context.current().withCancellation();
        AtomicReference<Throwable> cancelledFailure = new AtomicReference<>();
        Thread queued = null;

        try {
            assertThat(firstReadStarted.await(1, TimeUnit.SECONDS)).isTrue();
            queued = Thread.startVirtualThread(() -> {
                Context previous = cancelledRequest.attach();
                try {
                    executor.execute(staleBinding, MULTIMODAL_OPERATION_REF, operation(), AUTH);
                } catch (Throwable failure) {
                    cancelledFailure.set(failure);
                } finally {
                    cancelledRequest.detach(previous);
                }
            });
            long queueDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (workers.getQueue().size() != 1 && System.nanoTime() < queueDeadline) {
                Thread.onSpinWait();
            }
            assertThat(workers.getQueue()).hasSize(1);

            cancelledRequest.cancel(null);
            queued.join(1_000);
            assertThat(queued.isAlive()).isFalse();
            assertThat(cancelledFailure.get()).isInstanceOf(CanonicalOperationCancelledException.class);
            assertThat(workers.getQueue()).isEmpty();
            assertThat(sourceReads).hasValue(1);
        } finally {
            releaseFirstRead.countDown();
            first.join(1_000);
            if (queued != null) queued.join(1_000);
            workers.shutdownNow();
            cancelledRequest.cancel(null);
        }

        assertThat(first.isAlive()).isFalse();
        assertThat(queued).isNotNull();
        assertThat(workers.getActiveCount()).isZero();
        assertThat(firstFailure.get()).isInstanceOf(IllegalArgumentException.class);
        assertThat(sourceReads).hasValue(1);
        assertThat(port.submitted).isEmpty();
    }

    @Test
    void outcomeUnknownParentThrowsUnknownCarryingJobId() {
        var port = new FixturePort().withSource(Map.of())
                .thenStatuses(JobStatus.OUTCOME_UNKNOWN);
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation(), AUTH))
                .isInstanceOf(CanonicalOperationUnknownException.class)
                .satisfies(error -> assertThat(
                        ((CanonicalOperationUnknownException) error).jobId()).isEqualTo("job-1"));
    }

    @Test
    void terminalReadbackForAnotherJobDoesNotReachFusion() {
        var port = new FixturePort() {
            @Override public Optional<ProcessingJob> job(String tenantId, String principalId, String jobId) {
                return super.job(tenantId, principalId, "different-job");
            }
        }.withSource(Map.of()).thenStatuses(JobStatus.COMPLETED);
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation(), AUTH))
                .isInstanceOfSatisfying(CanonicalOperationUnknownException.class,
                        error -> assertThat(error.jobId()).isEqualTo("job-1"));
    }

    @Test
    void mismatchedSubmitAcknowledgementCannotBecomeTheReadbackIdentity() {
        var port = new FixturePort() {
            @Override public ProcessingJob submit(ProcessingJobRequest request, AuthenticatedPrincipal actor) {
                ProcessingJob job = super.submit(request, actor);
                return new ProcessingJob(job.jobId(), "another-request", job.tenantId(), job.principalId(),
                        job.artifactId(), job.jobType(), job.providerId(), job.status(), job.createdAt(),
                        job.startedAt(), job.completedAt(), job.result(), job.failureCode(), job.version(),
                        job.expectedArtifactVersion(), job.requestFingerprint(), job.canonicalTargetOperationRef(),
                        job.canonicalTargetOperationVersion());
            }
            @Override public Optional<ProcessingJob> job(String tenant, String principal, String id) {
                throw new AssertionError("mismatched acknowledgement must not be read");
            }
        }.withSource(Map.of());
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation(), AUTH))
                .isInstanceOfSatisfying(CanonicalOperationUnknownException.class,
                        error -> assertThat(error.jobId()).isNull());
        assertThat(port.submitted).hasSize(1);
    }

    @Test
    void crossModalReplayRequiresTheExactPersistedOperationSpec() {
        var port = new FixturePort() {
            @Override public Optional<MediaArtifact> artifact(String tenant, String principal, String id) {
                return super.artifact(tenant, principal, id).or(() -> "vision-art".equals(id)
                        ? Optional.of(FixturePort.artifact(id, SHA, Map.of())) : Optional.empty());
            }
            @Override public Optional<com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSnapshot>
                    multimodalSnapshot(String tenant, String principal, String id) {
                var snapshot = super.multimodalSnapshot(tenant, principal, id).orElseThrow();
                var changed = new java.util.LinkedHashMap<>(snapshot.spec());
                changed.put("plan", Map.of("changed", true));
                return Optional.of(new com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSnapshot(
                        snapshot.version(), changed, snapshot.rightsDecisionId(), snapshot.policyDecisionId(),
                        snapshot.policyVersion(), snapshot.consentDecisionId(), snapshot.sourceClockEvidenceRef(),
                        snapshot.revocationEpoch()));
            }
            @Override public Optional<ProcessingJob> job(String tenant, String principal, String id) {
                throw new AssertionError("mismatched operation must not be read");
            }
        }.withSource(Map.of());
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        assertThatThrownBy(() -> executor.execute(crossModalBinding(List.of("media.dimension.audio")),
                CROSS_MODAL_OPERATION_REF, crossModalOperation(), AUTH))
                .isInstanceOfSatisfying(CanonicalOperationUnknownException.class,
                        error -> assertThat(error.jobId()).isEqualTo("job-1"));
        assertThat(port.submitted).hasSize(1);
    }

    @Test
    void revokedSourceRightsPreventTerminalFusion() {
        var port = new FixturePort() {
            @Override public com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Decision resolveSourceAuthorization(
                    String tenant, String principal, String artifact, ArtifactVersion version, JobType type,
                    String purpose, AuthenticatedPrincipal actor) {
                return new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Decision(
                        com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Status.REVOKED, null);
            }
        }.withSource(Map.of()).thenStatuses(JobStatus.COMPLETED);
        var fused = new AtomicBoolean();
        var operation = CanonicalOperations.of(CanonicalOperations.plan(MULTIMODAL_CAPABILITY_REF, List.of(
                CanonicalOperations.childArtifact("stt", JobType.SPEECH_TO_TEXT, "child-art"))),
                () -> null, outcome -> { fused.set(true); return outcome; });
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation, AUTH))
                .isInstanceOfSatisfying(CanonicalOperationUnknownException.class,
                        error -> assertThat(error.jobId()).isEqualTo("job-1"));
        assertThat(fused).isFalse();
        assertThat(port.submitted).hasSize(1);
    }

    @Test
    void revocationDuringFusionPreventsDisclosure() {
        var checks = new AtomicInteger();
        var port = new FixturePort() {
            @Override public com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Decision resolveSourceAuthorization(
                    String tenant, String principal, String artifact, ArtifactVersion version, JobType type,
                    String purpose, AuthenticatedPrincipal actor) {
                if (checks.incrementAndGet() > 1) return new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Decision(
                        com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Status.REVOKED, null);
                return super.resolveSourceAuthorization(tenant, principal, artifact, version, type, purpose, actor);
            }
        }.withSource(Map.of()).thenStatuses(JobStatus.COMPLETED);
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation(), AUTH))
                .isInstanceOfSatisfying(CanonicalOperationUnknownException.class,
                        error -> assertThat(error.jobId()).isEqualTo("job-1"));
        assertThat(checks).hasValue(2);
        assertThat(port.submitted).hasSize(1);
    }

    @Test
    void failedParentReachesFusionAsTypedFailedOutcome() {
        var port = new FixturePort().withSource(Map.of())
                .thenStatuses(JobStatus.FAILED);
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        CanonicalOperation<Object> operation = CanonicalOperations.of(
                CanonicalOperations.plan(MULTIMODAL_CAPABILITY_REF, List.of(
                        CanonicalOperations.childArtifact("stt", JobType.SPEECH_TO_TEXT, "child-art"))),
                () -> null,
                outcome -> CanonicalOperations.toVideoAudioResult(outcome, true, false));
        assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation, AUTH))
                .isInstanceOf(CanonicalOperationFailedException.class)
                .satisfies(error -> {
                    assertThat(((CanonicalOperationFailedException) error).jobId()).isEqualTo("job-1");
                    assertThat(((CanonicalOperationFailedException) error).failureCode())
                            .isEqualTo("CHILD_FAILED");
                });
    }

    @Test
    void cancelledParentRemainsCancelledThroughFusion() {
        var port = new FixturePort().withSource(Map.of())
                .thenStatuses(JobStatus.CANCELLED);
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        CanonicalOperation<Object> operation = CanonicalOperations.of(
                CanonicalOperations.plan(MULTIMODAL_CAPABILITY_REF, List.of(
                        CanonicalOperations.childArtifact("stt", JobType.SPEECH_TO_TEXT, "child-art"))),
                () -> null,
                outcome -> {
                    assertThat(outcome.status()).isEqualTo(JobStatus.CANCELLED);
                    return CanonicalOperations.toVideoAudioResult(outcome, true, false);
                });

        assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation, AUTH))
                .isInstanceOf(CanonicalOperationFailedException.class)
                .satisfies(error -> {
                    var failure = (CanonicalOperationFailedException) error;
                    assertThat(failure.jobId()).isEqualTo("job-1");
                    assertThat(failure.status()).isEqualTo(JobStatus.CANCELLED);
                });
    }

    @Test
    void postSubmitReadbackFailureThrowsUnknownCarryingJobId() {
        var port = new FixturePort().withSource(Map.of());
        port.jobFailure = new IllegalStateException("readback lost");
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation(), AUTH))
                .isInstanceOf(CanonicalOperationUnknownException.class)
                .satisfies(error -> assertThat(
                        ((CanonicalOperationUnknownException) error).jobId()).isEqualTo("job-1"));
    }

    @Test
    void missingSourceArtifactFailsValidationBeforeSubmit() {
        var port = new FixturePort();
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation(), AUTH))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(port.submitted).isEmpty();
    }

    @Test
    void admissionRefusalAndSubmitAmbiguityKeepDistinctFinality() {
        var denied = new FixturePort().withSource(Map.of());
        denied.submitFailure = new MediaCapabilityNotAdmittedException(
                MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "MULTIMODAL", "denied");
        var executor = executor(denied, Duration.ofSeconds(5), Duration.ofMillis(5));
        assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation(), AUTH))
                .isInstanceOf(MediaCapabilityNotAdmittedException.class);

        var ambiguous = new FixturePort().withSource(Map.of());
        ambiguous.submitFailure = new IllegalStateException("connection lost mid-submit");
        var executor2 = executor(ambiguous, Duration.ofSeconds(5), Duration.ofMillis(5));
        assertThatThrownBy(() -> executor2.execute(binding(), MULTIMODAL_OPERATION_REF, operation(), AUTH))
                .isInstanceOf(CanonicalOperationUnknownException.class)
                .satisfies(error -> assertThat(
                        ((CanonicalOperationUnknownException) error).jobId()).isNull());
    }

    @Test
    void malformedArtifactClockMetadataFailsClosed() {
        byte[] payload = "inline-source".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var port = new FixturePort().withSource(Map.of(
                "sourceClockMappingEvidenceRef", "ev-1",
                "sourceClockTicksPerSecond", "not-a-number"));
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        CanonicalOperation<CanonicalOperationOutcome> operation = CanonicalOperations.of(
                CanonicalOperations.plan(MULTIMODAL_CAPABILITY_REF, List.of(
                        CanonicalOperations.childInline(
                                "stt", JobType.SPEECH_TO_TEXT, payload, "audio/wav"))),
                () -> null, outcome -> outcome);

        assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation, AUTH))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(port.uploads).isEmpty();
        assertThat(port.submitted).isEmpty();
    }

    @Test
    void partialArtifactClockMetadataFailsClosedBeforeInlineUpload() {
        List<Map<String, Object>> partialClockMetadata = List.of(
                Map.of("sourceClockId", "src-clock"),
                Map.of("sourceClockEpochOffsetTicks", 10),
                Map.of("sourceDurationTicks", 96_000));

        for (Map<String, Object> metadata : partialClockMetadata) {
            byte[] payload = "inline-source".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var port = new FixturePort().withSource(metadata);
            var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
            CanonicalOperation<CanonicalOperationOutcome> operation = CanonicalOperations.of(
                    CanonicalOperations.plan(MULTIMODAL_CAPABILITY_REF, List.of(
                            CanonicalOperations.childInline(
                                    "stt", JobType.SPEECH_TO_TEXT, payload, "audio/wav"))),
                    () -> null, outcome -> outcome);

            assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation, AUTH))
                    .as("partial source clock metadata %s", metadata)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(port.uploads).as("uploads for %s", metadata).isEmpty();
            assertThat(port.submitted).as("submissions for %s", metadata).isEmpty();
        }
    }

    @Test
    void malformedPresentClockMetadataFailsBeforeChildResolutionOrEffects() {
        List<Map<String, Object>> malformedMetadata = new ArrayList<>();
        for (String field : List.of(
                "sourceClockId", "sourceClockEpochOffsetTicks", "sourceDurationTicks")) {
            Map<String, Object> metadata = new java.util.HashMap<>(clockMetadata());
            metadata.put(field, field.equals("sourceClockId") ? 17 : "not-a-tick-count");
            malformedMetadata.add(metadata);
        }

        byte[] payload = "inline-source".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        for (Map<String, Object> metadata : malformedMetadata) {
            var port = new FixturePort().withSource(metadata);
            var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
            CanonicalOperation<CanonicalOperationOutcome> operation = CanonicalOperations.of(
                    CanonicalOperations.plan(MULTIMODAL_CAPABILITY_REF, List.of(
                            CanonicalOperations.childInline(
                                    "stt", JobType.SPEECH_TO_TEXT, payload, "audio/wav"))),
                    () -> null, outcome -> outcome);

            assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation, AUTH))
                    .as("malformed declared source clock metadata %s", metadata)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(port.artifactReads).as("artifact reads for %s", metadata).hasValue(1);
            assertThat(port.uploads).as("uploads for %s", metadata).isEmpty();
            assertThat(port.submitted).as("submissions for %s", metadata).isEmpty();
        }
    }

    @Test
    void explicitNullClockMetadataIsRejectedByArtifactContractBeforeExecutorCanReadIt() {
        for (String field : List.of(
                "sourceClockId", "sourceClockEpochOffsetTicks", "sourceDurationTicks")) {
            Map<String, Object> metadata = new java.util.HashMap<>(clockMetadata());
            metadata.put(field, null);

            assertThatThrownBy(() -> FixturePort.artifact("src", SHA, metadata))
                    .as("explicit null source clock metadata field %s", field)
                    .isInstanceOf(NullPointerException.class);
        }
    }

    @Test
    void invalidGovernancePurposeFailsBeforeInlineChildUpload() {
        byte[] payload = "inline-source".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var port = new FixturePort().withSource(Map.of());
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        CanonicalOperation<CanonicalOperationOutcome> operation = CanonicalOperations.of(
                CanonicalOperations.plan(MULTIMODAL_CAPABILITY_REF, List.of(
                        CanonicalOperations.childInline(
                                "stt", JobType.SPEECH_TO_TEXT, payload, "audio/wav"))),
                () -> null, outcome -> outcome);
        CanonicalOperationBinding noPurpose = binding().toBuilder().setPurpose(" ").build();

        assertThatThrownBy(() -> executor.execute(noPurpose, MULTIMODAL_OPERATION_REF, operation, AUTH))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("purpose");

        assertThat(port.uploads).isEmpty();
        assertThat(port.submitted).isEmpty();
    }

    @Test
    void missingLaterReferencedChildFailsBeforeEarlierInlineUpload() {
        byte[] payload = "inline-source".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var port = new FixturePort().withSource(Map.of());
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        CanonicalOperation<CanonicalOperationOutcome> operation = CanonicalOperations.of(
                CanonicalOperations.plan(MULTIMODAL_CAPABILITY_REF, List.of(
                        CanonicalOperations.childInline(
                                "stt", JobType.SPEECH_TO_TEXT, payload, "audio/wav"),
                        CanonicalOperations.childArtifact("vision", JobType.VISION, "missing-vision"))),
                () -> null, outcome -> outcome);

        assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation, AUTH))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing-vision");

        assertThat(port.uploads).isEmpty();
        assertThat(port.submitted).isEmpty();
    }

    @Test
    void inlineChildBytesIngestThroughCanonicalUploadBeforeSubmit() throws Exception {
        byte[] payload = "pcm-fixture".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var port = new FixturePort().withSource(Map.of())
                .thenStatuses(JobStatus.COMPLETED);
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        CanonicalOperation<CanonicalOperationOutcome> operation = CanonicalOperations.of(
                CanonicalOperations.plan(MULTIMODAL_CAPABILITY_REF, List.of(
                        CanonicalOperations.childInline(
                                "stt", JobType.SPEECH_TO_TEXT, payload, "audio/wav"))),
                () -> null, outcome -> outcome);

        executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation, AUTH);

        assertThat(port.uploads).hasSize(1);
        assertThat(port.uploads.peek().expectedSha256()).isEqualTo(sha256(payload));
        ProcessingJobRequest submitted = port.submitted.peek();
        MultimodalOperationSpec spec = MultimodalOperationSpec.from(submitted);
        var child = spec.child("stt");
        assertThat(child.artifactId()).isEqualTo("uploaded-art");
        assertThat(child.artifactSha256()).isEqualTo(sha256(payload));
    }

    @Test
    void completedInlineUploadReplayReadsBackSameArtifactWithoutAppendingChunks() throws Exception {
        byte[] payload = "pcm-fixture".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        AtomicInteger beginCalls = new AtomicInteger();
        AtomicInteger appendCalls = new AtomicInteger();
        AtomicInteger completeCalls = new AtomicInteger();
        var port = new FixturePort() {
            @Override public UploadSession beginUpload(
                    UploadRequest request, String idempotencyKey, AuthenticatedPrincipal authenticated) {
                UploadSession open = super.beginUpload(request, idempotencyKey, authenticated);
                if (beginCalls.getAndIncrement() == 0) return open;
                return new UploadSession(open.uploadId(), open.tenantId(), open.principalId(),
                        open.fileName(), open.contentType(), open.expectedSizeBytes(), open.expectedSha256(),
                        open.classification(), open.retention(), open.createdAt(), open.expiresAt(), open.expectedSizeBytes(),
                        1, com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.COMPLETED,
                        open.metadata());
            }

            @Override public UploadSession appendUploadChunk(
                    AuthenticatedPrincipal authenticated, String uploadId, int chunkIndex, byte[] bytes) {
                appendCalls.incrementAndGet();
                return super.appendUploadChunk(authenticated, uploadId, chunkIndex, bytes);
            }

            @Override public MediaArtifact completeUpload(
                    AuthenticatedPrincipal authenticated, String uploadId) {
                completeCalls.incrementAndGet();
                return super.completeUpload(authenticated, uploadId);
            }
        }.withSource(Map.of()).thenStatuses(JobStatus.COMPLETED, JobStatus.COMPLETED);
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        CanonicalOperation<CanonicalOperationOutcome> operation = inlineOperation(payload);

        executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation, AUTH);
        executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation, AUTH);

        assertThat(beginCalls).hasValue(2);
        assertThat(appendCalls).hasValue(1);
        assertThat(completeCalls).hasValue(2);
        assertThat(port.submitted).hasSize(2);
        MultimodalOperationSpec first = MultimodalOperationSpec.from(port.submitted.getFirst());
        MultimodalOperationSpec replay = MultimodalOperationSpec.from(port.submitted.getLast());
        assertThat(replay.child("stt").artifactId()).isEqualTo(first.child("stt").artifactId());
        assertThat(replay.child("stt").artifactSha256()).isEqualTo(first.child("stt").artifactSha256());
    }

    @Test
    void finalizingInlineUploadReplayRemainsUnknownWithoutAppendingChunks() throws Exception {
        byte[] payload = "pcm-fixture".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        AtomicInteger beginCalls = new AtomicInteger();
        AtomicInteger appendCalls = new AtomicInteger();
        AtomicInteger completeCalls = new AtomicInteger();
        var port = new FixturePort() {
            @Override public UploadSession beginUpload(
                    UploadRequest request, String idempotencyKey, AuthenticatedPrincipal authenticated) {
                UploadSession open = super.beginUpload(request, idempotencyKey, authenticated);
                if (beginCalls.getAndIncrement() == 0) return open;
                return new UploadSession(open.uploadId(), open.tenantId(), open.principalId(),
                        open.fileName(), open.contentType(), open.expectedSizeBytes(), open.expectedSha256(),
                        open.classification(), open.retention(), open.createdAt(), open.expiresAt(), open.expectedSizeBytes(),
                        1,
                        com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.FINALIZING,
                        open.metadata());
            }

            @Override public UploadSession appendUploadChunk(
                    AuthenticatedPrincipal authenticated, String uploadId, int chunkIndex, byte[] bytes) {
                appendCalls.incrementAndGet();
                return super.appendUploadChunk(authenticated, uploadId, chunkIndex, bytes);
            }

            @Override public MediaArtifact completeUpload(
                    AuthenticatedPrincipal authenticated, String uploadId) {
                if (completeCalls.incrementAndGet() > 1) {
                    throw new IllegalStateException("finalization lease is still fresh");
                }
                return super.completeUpload(authenticated, uploadId);
            }
        }.withSource(Map.of()).thenStatuses(JobStatus.COMPLETED);
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        CanonicalOperation<CanonicalOperationOutcome> operation = inlineOperation(payload);

        executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation, AUTH);

        assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation, AUTH))
                .isInstanceOf(CanonicalOperationUnknownException.class)
                .satisfies(failure -> assertThat(
                        ((CanonicalOperationUnknownException) failure).jobId()).isNull());
        assertThat(beginCalls).hasValue(2);
        assertThat(appendCalls).hasValue(1);
        assertThat(completeCalls).hasValue(2);
        assertThat(port.submitted).hasSize(1);
    }

    @Test
    void ambiguousInlineUploadFailureIsUnknownAndMustNotBeBlindlyRetried() {
        byte[] payload = "pcm-fixture".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var port = new FixturePort().withSource(Map.of());
        port.beginUploadFailure = new IllegalStateException("upload response lost after acceptance");
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        CanonicalOperation<CanonicalOperationOutcome> operation = inlineOperation(payload);

        assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation, AUTH))
                .isInstanceOf(CanonicalOperationUnknownException.class)
                .satisfies(failure -> {
                    CanonicalOperationUnknownException unknown = (CanonicalOperationUnknownException) failure;
                    assertThat(unknown.jobId()).isNull();
                    assertThat(unknown).hasMessageContaining("do not resubmit blindly");
                });

        assertThat(port.uploads).hasSize(1);
        assertThat(port.submitted).isEmpty();
    }

    @Test
    void parentAdmissionRejectionAfterInlineUploadIsUnknownAndMustNotBeBlindlyRetried() {
        byte[] payload = "pcm-fixture".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var port = new FixturePort().withSource(Map.of());
        port.submitFailure = new MediaCapabilityNotAdmittedException(
                MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED, "MULTIMODAL", "denied");
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));

        assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, inlineOperation(payload), AUTH))
                .isInstanceOf(CanonicalOperationUnknownException.class)
                .satisfies(failure -> {
                    CanonicalOperationUnknownException unknown = (CanonicalOperationUnknownException) failure;
                    assertThat(unknown.jobId()).isNull();
                    assertThat(unknown).hasMessageContaining("do not resubmit blindly");
                });

        assertThat(port.uploads).hasSize(1);
        assertThat(port.submitted).isEmpty();
    }

    @Test
    void mixedInlineAndReferencedChildrenPreserveDeclaredOrder() throws Exception {
        byte[] payload = "pcm-fixture".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var port = new FixturePort().withSource(Map.of())
                .thenStatuses(JobStatus.COMPLETED);
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        CanonicalOperation<CanonicalOperationOutcome> operation = CanonicalOperations.of(
                CanonicalOperations.plan(MULTIMODAL_CAPABILITY_REF, List.of(
                        CanonicalOperations.childInline(
                                "stt", JobType.SPEECH_TO_TEXT, payload, "audio/wav"),
                        CanonicalOperations.childArtifact("vision", JobType.VISION, "child-art"))),
                () -> null, outcome -> outcome);

        executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation, AUTH);

        MultimodalOperationSpec spec = MultimodalOperationSpec.from(port.submitted.peek());
        assertThat(spec.children()).extracting(MultimodalOperationSpec.ChildOperationSpec::childKey)
                .containsExactly("stt", "vision");
        assertThat(spec.children()).extracting(MultimodalOperationSpec.ChildOperationSpec::jobType)
                .containsExactly(JobType.SPEECH_TO_TEXT, JobType.VISION);
    }

    @Test
    void mismatchedParentSourceVersionFailsBeforeInlineChildUpload() {
        byte[] payload = "pcm-fixture".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var port = new FixturePort().withSource(Map.of());
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        CanonicalOperation<CanonicalOperationOutcome> operation = CanonicalOperations.of(
                CanonicalOperations.plan(MULTIMODAL_CAPABILITY_REF, List.of(
                        CanonicalOperations.childInline(
                                "stt", JobType.SPEECH_TO_TEXT, payload, "audio/wav"))),
                () -> null, outcome -> outcome);
        CanonicalOperationBinding staleBinding = binding().toBuilder()
                .setSourceVersionId("sha256:" + "cd".repeat(32))
                .build();

        assertThatThrownBy(() -> executor.execute(staleBinding, MULTIMODAL_OPERATION_REF, operation, AUTH))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("source artifact version does not match");

        assertThat(port.uploads).isEmpty();
        assertThat(port.submitted).isEmpty();
    }

    @Test
    void shaDerivedCompatibilityVersionCannotStandInForOwnerIssuedSourceVersionId() {
        var port = new FixturePort().withSource(Map.of()).thenStatuses(JobStatus.COMPLETED);
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        CanonicalOperationBinding digestAlias = binding().toBuilder()
                .setSourceVersionId("sha256:" + SHA)
                .build();

        assertThatThrownBy(() -> executor.execute(digestAlias, MULTIMODAL_OPERATION_REF, operation(), AUTH))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("source artifact version does not match");

        assertThat(port.uploads).isEmpty();
        assertThat(port.submitted).isEmpty();
    }

    @Test
    void sourceArtifactReadbackMustMatchAuthenticatedOwnerAndRequestedIdentity() {
        FixturePort port = new FixturePort() {
            @Override public Optional<MediaArtifact> artifact(
                    String tenantId, String principalId, String artifactId) {
                super.artifact(tenantId, principalId, artifactId);
                if ("src".equals(artifactId)) {
                    return Optional.of(new MediaArtifact("tenant-other", "principal-a", "src",
                            "src.bin", "application/octet-stream", 4, SHA, "ref", "CONFIDENTIAL",
                            Instant.now(), Instant.now().plusSeconds(3_600), Map.of()));
                }
                return super.artifact(tenantId, principalId, artifactId);
            }
        };
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));

        assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, inlineOperation(
                "inline-child".getBytes(java.nio.charset.StandardCharsets.UTF_8)), AUTH))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("authenticated owner and requested identity");

        assertThat(port.artifactReads).hasValue(1);
        assertThat(port.uploads).isEmpty();
        assertThat(port.submitted).isEmpty();
    }

    @Test
    void referencedChildReadbackMustMatchAuthenticatedOwnerBeforeParentSubmit() {
        FixturePort port = new FixturePort() {
            @Override public Optional<MediaArtifact> artifact(
                    String tenantId, String principalId, String artifactId) {
                super.artifact(tenantId, principalId, artifactId);
                if ("child-art".equals(artifactId)) {
                    return Optional.of(new MediaArtifact("tenant-a", "principal-other", "child-art",
                            "child.bin", "application/octet-stream", 4, SHA, "ref", "CONFIDENTIAL",
                            Instant.now(), Instant.now().plusSeconds(3_600), Map.of()));
                }
                if ("src".equals(artifactId)) return Optional.of(FixturePort.artifact("src", SHA, Map.of()));
                return Optional.empty();
            }
        };
        var executor = executor(port, Duration.ofSeconds(5), Duration.ofMillis(5));
        AtomicBoolean fused = new AtomicBoolean();
        CanonicalOperation<CanonicalOperationOutcome> operation = CanonicalOperations.of(
                CanonicalOperations.plan(MULTIMODAL_CAPABILITY_REF, List.of(
                        CanonicalOperations.childArtifact("stt", JobType.SPEECH_TO_TEXT, "child-art"))),
                () -> null, outcome -> {
                    fused.set(true);
                    return outcome;
                });

        assertThatThrownBy(() -> executor.execute(binding(), MULTIMODAL_OPERATION_REF, operation, AUTH))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("authenticated owner and requested identity");

        assertThat(port.artifactReads).hasValue(2);
        assertThat(port.uploads).isEmpty();
        assertThat(port.submitted).isEmpty();
        assertThat(fused).isFalse();
    }

    // ── Fixtures ────────────────────────────────────────────────────────────

    private static MediaCanonicalOperationExecutor executor(
            FixturePort port, Duration deadline, Duration poll) {
        return new MediaCanonicalOperationExecutor(port, deadline, poll);
    }

    private static Thread startExecution(
            MediaCanonicalOperationExecutor executor,
            CanonicalOperationBinding binding,
            AtomicReference<Throwable> failure) {
        return Thread.startVirtualThread(() -> {
            try {
                executor.execute(binding, MULTIMODAL_OPERATION_REF, operation(), AUTH);
            } catch (Throwable thrown) {
                failure.set(thrown);
            }
        });
    }

    private static void awaitIgnoringInterrupts(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException ignored) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private static CanonicalOperation<CanonicalOperationOutcome> operation() {
        return CanonicalOperations.of(
                CanonicalOperations.plan(MULTIMODAL_CAPABILITY_REF, List.of(
                        CanonicalOperations.childArtifact("stt", JobType.SPEECH_TO_TEXT, "child-art"))),
                () -> null, outcome -> outcome);
    }

    private static CanonicalOperation<CanonicalOperationOutcome> inlineOperation(byte[] payload) {
        return CanonicalOperations.of(
                CanonicalOperations.plan(MULTIMODAL_CAPABILITY_REF, List.of(
                        CanonicalOperations.childInline(
                                "stt", JobType.SPEECH_TO_TEXT, payload, "audio/wav"))),
                () -> null, outcome -> outcome);
    }

    private static CanonicalOperation<CanonicalOperationOutcome> crossModalOperation() {
        return CanonicalOperations.of(
                CanonicalOperations.plan(CROSS_MODAL_CAPABILITY_REF, List.of(
                        CanonicalOperations.childArtifact("stt", JobType.SPEECH_TO_TEXT, "child-art"),
                        CanonicalOperations.childArtifact("vision", JobType.VISION, "vision-art"))),
                () -> null, outcome -> outcome);
    }

    private static CanonicalAnalysisRequest.Builder canonicalAnalysisRequest(List<String> dimensions) {
        return CanonicalAnalysisRequest.newBuilder()
                .addAllDimensions(dimensions)
                .setCriteria(CanonicalAnalysisCriteria.newBuilder()
                        .addSubjectRefs("subject-v1")
                        .setAnalysisMethodRef("analysis-method-v1")
                        .setProfileRef("profile-v1")
                        .setConfigurationDigest("sha256:" + "a".repeat(64))
                        .setPurposeRef("purpose-v1"));
    }

    private static CanonicalOperationBinding crossModalBinding(List<String> dimensions) {
        return crossModalBinding(canonicalAnalysisRequest(dimensions).build());
    }

    private static CanonicalOperationBinding crossModalBinding(CanonicalAnalysisRequest request) {
        return binding().toBuilder()
                .setCapabilityRef(CROSS_MODAL_CAPABILITY_REF)
                .setOperationRef(CROSS_MODAL_OPERATION_REF)
                .setAnalysisRequest(request)
                .build();
    }

    private static CanonicalOperationBinding binding() {
        return CanonicalOperationBinding.newBuilder()
                .setCapabilityRef(MULTIMODAL_CAPABILITY_REF)
                .setOperationRef(MULTIMODAL_OPERATION_REF)
                .setOperationVersion(1)
                .setRequestId("req-mm-1")
                .setSourceArtifactId("src")
                .setSourceVersionId("src-owner-version-1")
                .setPurpose("mm-observe")
                .build();
    }

    private static Map<String, Object> clockMetadata() {
        return Map.of("sourceClockId", "src-clock",
                "sourceClockMappingEvidenceRef", "ev-1",
                "sourceClockTicksPerSecond", 48_000,
                "sourceDurationTicks", 96_000);
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static class FixturePort implements MediaProcessingRuntimePort {
        private final Deque<ProcessingJobRequest> submitted = new ConcurrentLinkedDeque<>();
        private final Deque<UploadRequest> uploads = new ConcurrentLinkedDeque<>();
        private final Deque<JobStatus> statuses = new ConcurrentLinkedDeque<>();
        private final AtomicInteger artifactReads = new AtomicInteger();
        private MediaArtifact source;
        private RuntimeException submitFailure;
        private RuntimeException beginUploadFailure;
        private RuntimeException jobFailure;

        FixturePort withSource(Map<String, Object> metadata) {
            this.source = artifact("src", SHA, metadata);
            return this;
        }

        FixturePort thenStatuses(JobStatus... sequence) {
            statuses.addAll(List.of(sequence));
            return this;
        }

        private static MediaArtifact artifact(String id, String sha, Map<String, Object> metadata) {
            return new MediaArtifact("tenant-a", "principal-a", id, id + "-owner-version-1", id + ".bin",
                    "application/octet-stream", 4, sha, "ref", "CONFIDENTIAL",
                    Instant.now(), Instant.now().plusSeconds(3_600), metadata);
        }

        @Override public ProcessingJob submit(ProcessingJobRequest request) {
            return submit(request, AUTH);
        }

        @Override public ProcessingJob submit(
                ProcessingJobRequest request, AuthenticatedPrincipal authenticated) {
            if (submitFailure != null) throw submitFailure;
            submitted.add(request);
            return job("job-1", request, JobStatus.ACCEPTED, Map.of(), "");
        }

        @Override public Optional<ProcessingJob> job(
                String tenantId, String principalId, String jobId) {
            if (jobFailure != null) throw jobFailure;
            JobStatus status = statuses.isEmpty() ? JobStatus.RUNNING
                    : statuses.size() == 1 ? statuses.peek() : statuses.poll();
            Map<String, Object> result = status == JobStatus.COMPLETED
                    ? Map.of("observations", List.of(Map.of(
                            "childJobType", "SPEECH_TO_TEXT",
                            "observations", Map.of("text", "grounded"))))
                    : Map.of();
            String failureCode = status == JobStatus.FAILED ? "CHILD_FAILED" : "";
            ProcessingJobRequest request = submitted.peekLast();
            return Optional.of(job(jobId, request, status, result, failureCode));
        }

        @Override public Optional<com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSnapshot>
                multimodalSnapshot(String tenantId, String principalId, String jobId) {
            var spec = MultimodalOperationSpec.from(submitted.peekLast());
            return Optional.of(new com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSnapshot(
                    com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSnapshot.AUTHORIZED_VERSION,
                    spec.toParametersValue(), "rights", "policy", "v1", "consent", "clock", 0L));
        }

        @Override public com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Decision resolveSourceAuthorization(
                String tenant, String principal, String artifact, ArtifactVersion version, JobType type,
                String purpose, AuthenticatedPrincipal actor) {
            var now = Instant.now();
            var evidence = new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Evidence(
                    "fixture-authority", "decision", tenant, principal, principal, artifact, version,
                    source.sha256(), type.name(), purpose, "mm", "multimodal-delegating-v1",
                    com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary.LOCAL, "local",
                    com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention.NONE, java.util.Set.of(type.name()),
                    java.util.Set.of("local"), java.util.Set.of(com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention.NONE),
                    "rights", "policy", "v1", com.ghatana.media.runtime.MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                    "", "clock", 0, now.minusSeconds(1), now.plusSeconds(60), source.versionId());
            return new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Decision(
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Status.ALLOWED, evidence);
        }

        private static ProcessingJob job(String jobId, ProcessingJobRequest request, JobStatus status,
                                         Map<String, Object> result, String failureCode) {
            return new ProcessingJob(jobId, request.requestId(), request.tenantId(), request.principalId(),
                    request.artifactId(), request.jobType(), "mm", status, Instant.now(), Instant.now(),
                    status == JobStatus.ACCEPTED || status == JobStatus.RUNNING
                            ? null : Instant.now(),
                    result, failureCode, 1, request.expectedArtifactVersion(), "sha256:" + SHA,
                    request.canonicalTargetOperationRef(), request.canonicalTargetOperationVersion());
        }

        @Override public Optional<MediaArtifact> artifact(
                String tenantId, String principalId, String artifactId) {
            artifactReads.incrementAndGet();
            if (source != null && artifactId.equals(source.artifactId())) {
                return Optional.of(source);
            }
            if ("child-art".equals(artifactId)) {
                return Optional.of(artifact("child-art", SHA, Map.of()));
            }
            if ("uploaded-art".equals(artifactId)) {
                return Optional.of(artifact("uploaded-art", SHA, Map.of()));
            }
            return Optional.empty();
        }

        @Override public UploadSession beginUpload(
                UploadRequest request, String idempotencyKey, AuthenticatedPrincipal authenticated) {
            uploads.add(request);
            if (beginUploadFailure != null) throw beginUploadFailure;
            return new UploadSession("up-1", request.tenantId(), request.principalId(),
                    request.fileName(), request.contentType(), request.expectedSizeBytes(),
                    request.expectedSha256(), request.classification(), request.retention(), Instant.now(),
                    Instant.now().plusSeconds(3_600), 0, 0,
                    UploadStatus.OPEN, request.metadata());
        }

        @Override public UploadSession appendUploadChunk(
                AuthenticatedPrincipal authenticated, String uploadId, int chunkIndex, byte[] bytes) {
            UploadRequest request = uploads.peek();
            return new UploadSession(uploadId, authenticated.tenantId(), authenticated.principalId(),
                    request.fileName(), request.contentType(), request.expectedSizeBytes(),
                    request.expectedSha256(), request.classification(), request.retention(), Instant.now(),
                    Instant.now().plusSeconds(3_600), 0, chunkIndex + 1,
                    UploadStatus.OPEN, request.metadata());
        }

        @Override public MediaArtifact completeUpload(
                AuthenticatedPrincipal authenticated, String uploadId) {
            UploadRequest request = uploads.peek();
            return new MediaArtifact(request.tenantId(), request.principalId(), "uploaded-art",
                    request.fileName(), request.contentType(), request.expectedSizeBytes(),
                    request.expectedSha256(), "ref", request.classification(), Instant.now(),
                    Instant.now().plusSeconds(3_600), request.metadata());
        }
    }
}
