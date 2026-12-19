package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaLifecycleEventPublisher;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaRuntimeJobCancellationIntentTest {

    @Test
    void typedUnstartedCancellationUsesOneAtomicStoreOperation(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) {
        var backing = new LocalMediaRuntimeSupport.JobStore();
        var calls = new AtomicInteger();
        MediaJobStore store = (MediaJobStore) Proxy.newProxyInstance(
                MediaJobStore.class.getClassLoader(), new Class<?>[] {MediaJobStore.class}, (proxy, method, args) -> {
                    if (method.getName().equals("durable") || method.getName().equals("supportsAtomicReservedTranscodeCancellation"))
                        return true;
                    if (method.getName().equals("cancelReservedTranscode")) {
                        calls.incrementAndGet();
                        var expected = (ProcessingJob) args[0];
                        var requested = (ProcessingJob) args[1];
                        var cancelled = (ProcessingJob) args[2];
                        assertThat(((MediaLifecycleEventIntent) args[3]).eventType()).isEqualTo("media.job.cancel_requested");
                        assertThat(((MediaLifecycleEvent) args[4]).eventType()).isEqualTo("media.job.cancelled");
                        backing.update(expected, requested);
                        return backing.update(requested, cancelled);
                    }
                    if (method.getName().equals("updateWithCancellationRequestIntent") || method.getName().equals("reconcileExpired"))
                        throw new AssertionError("atomic cancellation must use the combined store operation");
                    try { return method.invoke(backing, args); }
                    catch (InvocationTargetException failure) { throw failure.getCause(); }
                });
        var config = new MediaRuntimeConfig(true, "local", 8093, 1024, 64, 1024,
                Duration.ofSeconds(2), 1, "", "", true, false, root);
        var runtime = new MediaRuntime(config, new LocalMediaRuntimeSupport.FileArtifactStore(root), store,
                new LocalMediaRuntimeSupport.StreamStore(), null, MediaSemanticRedactionRuntime.disabled(config.jobTimeout()),
                MediaLifecyclePublisher.disabled(), List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(), List.of());
        var job = new ProcessingJob("job-atomic", "submit-atomic", "tenant", "principal", "source", JobType.TRANSCODE,
                "provider", JobStatus.ACCEPTED, Instant.now(), null, null, Map.of(), "", 1,
                "sha256:" + "b".repeat(64), "a".repeat(64), MediaTranscodeSubmissionSnapshot.OPERATION_REF,
                MediaTranscodeSubmissionSnapshot.OPERATION_VERSION);
        backing.create(job);
        try {
            var first = runtime.requestJobCancellation("tenant", "principal", "job-atomic", "cancel-atomic", 1, "USER_REQUEST");
            assertThat(first.currentJobState()).isEqualTo("CANCELLED");
            assertThat(first.replayed()).isFalse();
            assertThat(((Map<?, ?>) first.job().result().get("cancellationRequest")).get("providerOutcome"))
                    .isEqualTo("NO_DISPATCH_PROVEN");
            assertThat(runtime.requestJobCancellation("tenant", "principal", "job-atomic", "cancel-atomic", 1,
                    "USER_REQUEST").replayed()).isTrue();
            assertThat(calls).hasValue(1);
        } finally { runtime.close(); }
    }

    @Test
    void sameCancellationRetriesUnmarkedTranscodeFinalization(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) {
        var backingStore = new LocalMediaRuntimeSupport.JobStore();
        var finalizations = new AtomicInteger();
        MediaJobStore jobStore = (MediaJobStore) Proxy.newProxyInstance(
                MediaJobStore.class.getClassLoader(), new Class<?>[] {MediaJobStore.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("durable")) return true;
                    if (method.getName().equals("reconcileExpired")) {
                        if (finalizations.incrementAndGet() == 1) throw new IllegalStateException("temporary failure");
                        return backingStore.update((ProcessingJob) arguments[0], (ProcessingJob) arguments[1]);
                    }
                    try { return method.invoke(backingStore, arguments); }
                    catch (InvocationTargetException failure) { throw failure.getCause(); }
                });
        var config = new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                Duration.ofSeconds(2), 1, "", "", false, false, root);
        var runtime = new MediaRuntime(config, new LocalMediaRuntimeSupport.FileArtifactStore(root), jobStore,
                new LocalMediaRuntimeSupport.StreamStore(), null, MediaSemanticRedactionRuntime.disabled(config.jobTimeout()),
                new MediaLifecycleEventPublisher() {
                    @Override public String publisherId() { return "test"; }
                    @Override public boolean ready() { return true; }
                    @Override public boolean productionEligible() { return false; }
                    @Override public void publish(MediaLifecycleEvent event) { }
                }, List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(), List.of());
        var job = new ProcessingJob("job-transcode", "submit-transcode", "tenant", "principal", "source",
                JobType.TRANSCODE, "provider", JobStatus.ACCEPTED, Instant.now(), null, null, Map.of(), "", 1,
                "sha256:" + "b".repeat(64), "a".repeat(64), MediaTranscodeSubmissionSnapshot.OPERATION_REF,
                MediaTranscodeSubmissionSnapshot.OPERATION_VERSION);
        backingStore.create(job);
        try {
            assertThatThrownBy(() -> runtime.requestJobCancellation("tenant", "principal", "job-transcode",
                    "cancel-transcode", 1, "USER_REQUEST")).isInstanceOf(IllegalStateException.class);
            assertThat(backingStore.find("tenant", "job-transcode").orElseThrow().status()).isEqualTo(JobStatus.ACCEPTED);
            var replay = runtime.requestJobCancellation("tenant", "principal", "job-transcode",
                    "cancel-transcode", 1, "USER_REQUEST");
            assertThat(replay.replayed()).isTrue();
            assertThat(replay.currentJobState()).isEqualTo("CANCELLED");
            assertThat(finalizations).hasValue(2);
        } finally {
            runtime.close();
        }
    }

    @Test
    void unknownOutcomeCancellationDoesNotWriteOrContactProvider(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) {
        var backingStore = new LocalMediaRuntimeSupport.JobStore();
        var writes = new AtomicInteger();
        var cancellations = new AtomicInteger();
        MediaJobStore jobStore = (MediaJobStore) Proxy.newProxyInstance(
                MediaJobStore.class.getClassLoader(), new Class<?>[] {MediaJobStore.class},
                (proxy, method, arguments) -> {
                    if (method.getName().startsWith("update")) writes.incrementAndGet();
                    try { return method.invoke(backingStore, arguments); }
                    catch (InvocationTargetException failure) { throw failure.getCause(); }
                });
        var delegate = new LocalMediaRuntimeSupport.DiagnosticProcessor();
        MediaProcessingProvider provider = (MediaProcessingProvider) Proxy.newProxyInstance(
                MediaProcessingProvider.class.getClassLoader(), new Class<?>[] {MediaProcessingProvider.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("cancel")) cancellations.incrementAndGet();
                    try { return method.invoke(delegate, arguments); }
                    catch (InvocationTargetException failure) { throw failure.getCause(); }
                });
        var config = new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                Duration.ofSeconds(2), 1, "", "", false, false, root);
        var runtime = new MediaRuntime(config, new LocalMediaRuntimeSupport.FileArtifactStore(root), jobStore,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(config.jobTimeout()), new MediaLifecycleEventPublisher() {
                    @Override public String publisherId() { return "test-no-publication"; }
                    @Override public boolean ready() { return true; }
                    @Override public boolean productionEligible() { return false; }
                    @Override public void publish(com.ghatana.media.runtime.MediaLifecycleEvent event) {
                        throw new AssertionError("Unknown cancellation must not publish");
                    }
                },
                List.of(provider), List.of(), List.of());
        ProcessingJob job = new ProcessingJob("job-unknown", "submit-unknown", "tenant-unknown", "principal-unknown",
                "artifact-unknown", JobType.SPEECH_TO_TEXT, delegate.providerId(), JobStatus.OUTCOME_UNKNOWN,
                Instant.now(), null, Instant.now(), Map.of(), "PROCESSING_OUTCOME_UNKNOWN", 3L, "", "a".repeat(64));
        backingStore.create(job);
        try {
            var result = runtime.requestJobCancellation(job.tenantId(), job.principalId(), job.jobId(),
                    "cancel-unknown", job.version(), "USER_REQUEST");
            assertThat(result.state()).isEqualTo(MediaRuntime.JobCancellationState.UNKNOWN_OUTCOME);
            assertThat(result.currentJobState()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(result.job().failureCode()).isEqualTo("PROCESSING_OUTCOME_UNKNOWN");
            assertThat(backingStore.find(job.tenantId(), job.jobId()).orElseThrow()).isEqualTo(job);
            assertThat(writes).hasValue(0);
            assertThat(cancellations).hasValue(0);
        } finally {
            runtime.close();
        }
    }

    @Test
    void cancellationRequestUsesNativeIntentAndReplayDoesNotPublishOrWriteAgain() throws Exception {
        var root = Files.createTempDirectory("media-cancel-request-intent-");
        var backingStore = new LocalMediaRuntimeSupport.JobStore();
        var intent = new AtomicReference<MediaLifecycleEventIntent>();
        var atomicWrites = new AtomicInteger();
        var directPublications = new AtomicInteger();
        MediaJobStore jobStore = (MediaJobStore) Proxy.newProxyInstance(
                MediaJobStore.class.getClassLoader(),
                new Class<?>[] {MediaJobStore.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("supportsAtomicCancellationRequestLifecycleIntent")) return true;
                    if (method.getName().equals("updateWithCancellationRequestIntent")) {
                        intent.set((MediaLifecycleEventIntent) arguments[2]);
                        atomicWrites.incrementAndGet();
                        return backingStore.update(
                                (ProcessingJob) arguments[0], (ProcessingJob) arguments[1]);
                    }
                    try {
                        return method.invoke(backingStore, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        MediaLifecycleEventPublisher publisher = new MediaLifecycleEventPublisher() {
            @Override public String publisherId() { return "test-event-plane"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public void publish(MediaLifecycleEvent event) { directPublications.incrementAndGet(); }
        };
        var config = new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                Duration.ofSeconds(2), 1, "", "", true, false, root);
        var runtime = new MediaRuntime(
                config, new LocalMediaRuntimeSupport.FileArtifactStore(root), jobStore,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(config.jobTimeout()), publisher,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()), List.of(), List.of());
        ProcessingJob job = new ProcessingJob(
                "job-cancel-native", "submit-cancel-native", "tenant-cancel-native", "principal-cancel-native",
                "artifact-cancel-native", JobType.VISION, "local", JobStatus.ACCEPTED, Instant.now(),
                null, null, Map.of(), "", 1L, "", "a".repeat(64));
        backingStore.create(job);

        try {
            var first = runtime.requestJobCancellation(
                    job.tenantId(), job.principalId(), job.jobId(), "cancel-request-native", 1L, "USER_REQUEST");
            var replay = runtime.requestJobCancellation(
                    job.tenantId(), job.principalId(), job.jobId(), "cancel-request-native", 1L, "USER_REQUEST");

            assertThat(first.state()).isEqualTo(MediaRuntime.JobCancellationState.CANCEL_REQUESTED);
            assertThat(first.replayed()).isFalse();
            assertThat(replay.state()).isEqualTo(MediaRuntime.JobCancellationState.CANCEL_REQUESTED);
            assertThat(replay.replayed()).isTrue();
            assertThat(atomicWrites).hasValue(1);
            assertThat(intent).hasValueSatisfying(event -> {
                assertThat(event.eventType()).isEqualTo("media.job.cancel_requested");
                assertThat(event.tenantId()).isEqualTo(job.tenantId());
                assertThat(event.principalRef()).isEqualTo(job.principalId());
                assertThat(event.correlationId()).isNotBlank().isNotEqualTo("cancel-request-native");
                assertThat(event.aggregateType()).isEqualTo("processing-job");
                assertThat(event.aggregateId()).isEqualTo(job.jobId());
                assertThat(event.aggregateVersion()).isEqualTo(2L);
                assertThat(event.dataClassification()).isEqualTo("RESTRICTED");
                assertThat(event.payload()).containsExactlyInAnyOrderEntriesOf(Map.of(
                        "jobId", job.jobId(),
                        "cancellationRequestId", "cancel-request-native",
                        "cancellationDisposition", "REQUESTED_NOT_FINAL"));
                assertThat(event.toPayload()).containsEntry("principalRef", job.principalId())
                        .containsEntry("correlationId", event.correlationId());
            });
            assertThat(backingStore.find(job.tenantId(), job.jobId()).orElseThrow().version()).isEqualTo(2L);
            assertThat(directPublications).hasValue(0);
        } finally {
            runtime.close();
        }
    }
}
