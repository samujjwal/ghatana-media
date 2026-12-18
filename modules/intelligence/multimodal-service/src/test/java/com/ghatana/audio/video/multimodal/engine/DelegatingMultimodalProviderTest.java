package com.ghatana.audio.video.multimodal.engine;

import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.Cancellation;
import com.ghatana.media.runtime.MediaRuntimeContracts.CancellationOutcome;
import com.ghatana.media.runtime.MediaRuntimeContracts.ChildCleanupContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ChildCleanupTrigger;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaChildJobDispatcher;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStoreConflictException;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.media.runtime.MediaRuntimeContracts.ParentCancellationContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptIdentity;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptQuery;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext.MonotonicDeadline;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** Verifies child fanout, finality mapping and UNKNOWN preservation of the real provider. */
class DelegatingMultimodalProviderTest {

    private static final String SHA = "ab".repeat(32);
    private static final String TARGET_CAPABILITY_REF = "media.multimodal.observe.source-grounded";
    private static final String TARGET_OPERATION_REF =
            "media.operation.capability.media-multimodal-observe-source-grounded";

    @Test
    void boundedFanoutRejectsBeforeChildEffectsAndReleasesCapacityAfterCancellation() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(30), Duration.ofMillis(5));
            var dispatcher = new FixtureDispatcher().with(JobStatus.RUNNING, Map.of());
            var cancellations = new java.util.ArrayList<Cancellation>();
            var pending = new java.util.ArrayList<
                    java.util.concurrent.CompletableFuture<com.ghatana.media.runtime.MediaRuntimeContracts.ProviderSubmission>>();
            for (int i = 0; i < 64; i++) {
                var cancellation = new Cancellation();
                cancellations.add(cancellation);
                pending.add(provider.processAttempt(context(cancellation, dispatcher, request()), attempt()));
            }
            var rejected = provider.processAttempt(context(dispatcher), attempt()).get(1, TimeUnit.SECONDS);
            assertThat(rejected.finality()).isEqualTo(AttemptFinality.NO_EFFECT_PROVEN);
            assertThat(dispatcher.submits).hasValue(1);
            cancellations.forEach(Cancellation::cancel);
            for (var future : pending) {
                assertThat(future.get(5, TimeUnit.SECONDS).finality()).isEqualTo(AttemptFinality.UNKNOWN);
            }
            var nextDispatcher = new FixtureDispatcher().with(JobStatus.COMPLETED, Map.of("text", "result"));
            assertThat(provider.processAttempt(context(nextDispatcher), attempt()).get(5, TimeUnit.SECONDS).finality())
                    .isEqualTo(AttemptFinality.SUCCEEDED);
            assertThat(nextDispatcher.submits).hasValue(1);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void blockedChildReadbackDoesNotBlockTheSubmittingAttemptThread() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(10), Duration.ofMillis(5));
            var dispatcher = new FixtureDispatcher() {
                @Override public Optional<ProcessingJob> findJob(String jobId) {
                    entered.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("readback timeout");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                    return super.findJob(jobId);
                }
            };
            var invocation = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> provider.processAttempt(context(dispatcher), attempt()));
            var result = invocation.get(3, TimeUnit.SECONDS);
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(result.isDone()).isFalse();
            release.countDown();
            assertThat(result.get(3, TimeUnit.SECONDS).finality()).isEqualTo(AttemptFinality.SUCCEEDED);
        } finally {
            release.countDown();
            scheduler.shutdownNow();
        }
    }

    @Test
    void preparedIdentityKeepsUnknownSubmissionAndReadbackBoundToTheSameAttempt() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            ProcessingJobRequest request = request();
            ProviderAttemptIdentity identity = provider.prepareAttemptIdentity(request, artifact(), attempt())
                    .orElseThrow();
            assertThat(identity.providerOperationId()).isEqualTo("mm:job-1:1");
            assertThat(identity.providerReceiptId()).matches("[0-9a-f]{64}");

            ProviderAttemptContext preparedAttempt = new ProviderAttemptContext(
                    "tenant-a", "job-1", "req-1", 1, 1, SHA,
                    identity.providerOperationId(), identity.providerReceiptId());
            var dispatcher = new FixtureDispatcher().with(JobStatus.OUTCOME_UNKNOWN, Map.of());
            var submission = provider.processAttempt(context(dispatcher, request), preparedAttempt)
                    .get(10, TimeUnit.SECONDS);

            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
            assertThat(submission.providerOperationId()).isEqualTo(identity.providerOperationId());
            assertThat(submission.providerReceiptId()).isEqualTo(identity.providerReceiptId());

            var query = new ProviderAttemptQuery("tenant-a", "job-1", "req-1", 1, 1, SHA,
                    provider.providerId(), identity.providerOperationId(), identity.providerReceiptId());
            var observation = provider.reconcileAttempt(query).get(1, TimeUnit.SECONDS);
            assertThat(observation.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(observation.providerReceiptId()).isEqualTo(identity.providerReceiptId());
            assertThat(observation.result()).isEmpty();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void localCompositionRemainsAvailableWithoutAProductionCapabilityProfile() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher()
                    .with(JobStatus.COMPLETED, Map.of("text", "local result"));

            assertThat(provider.ready()).isTrue();
            assertThat(provider.capabilities()).containsExactly(JobType.MULTIMODAL);
            assertThat(provider.capabilityProfiles()).isEmpty();
            assertThat(provider.productionEligible()).isFalse();
            assertThatCode(provider::verifyReady).doesNotThrowAnyException();

            var submission = provider.processAttempt(context(dispatcher), attempt())
                    .get(10, TimeUnit.SECONDS);
            assertThat(submission.finality()).isEqualTo(AttemptFinality.SUCCEEDED);
            assertThat(dispatcher.submits).hasValue(1);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void availableDelegatedChildrenDoNotQualifyMultimodalProductionAdmission() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));

            provider.bindRuntimeCapabilities(Set.of(JobType.SPEECH_TO_TEXT, JobType.VISION));

            assertThat(provider.delegatedCapabilities())
                    .containsExactlyInAnyOrder(JobType.SPEECH_TO_TEXT, JobType.VISION);
            assertThat(provider.productionEligible()).isFalse();
            assertThat(provider.capabilityProfiles()).isEmpty();
            assertThatCode(provider::verifyReady).doesNotThrowAnyException();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void completedChildrenProduceSucceededSubmissionWithGroundedObservations() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher()
                    .with(JobStatus.COMPLETED, Map.of("text", "grounded"));
            var submission = provider.processAttempt(context(dispatcher), attempt())
                    .get(10, TimeUnit.SECONDS);
            assertThat(submission.finality()).isEqualTo(AttemptFinality.SUCCEEDED);
            assertThat(submission.providerOperationId()).isNotBlank();
            assertThat(submission.providerReceiptId()).isNotBlank();
            assertThat(submission.provenanceDigest()).matches("[0-9a-f]{64}");
            assertThat(submission.result()).containsKey("observations");
            assertThat(dispatcher.submits).hasValue(1);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void completedCrossModalChildrenRemainUnknownWithoutTypedResultArtifactReadback() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher()
                    .with(JobType.SPEECH_TO_TEXT, JobStatus.COMPLETED, Map.of("text", "transcript"))
                    .with(JobType.VISION, JobStatus.COMPLETED, Map.of("detections", List.of()));

            var submission = provider.processAttempt(context(dispatcher, crossModalRequest()), attempt())
                    .get(10, TimeUnit.SECONDS);

            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
            assertThat(dispatcher.submits).hasValue(2);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void oversizedChildProjectionPreservesUnknownFinalityWithoutPartialSuccess() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher()
                    .with(JobStatus.COMPLETED, Map.of("text", "x".repeat(8_192)));

            var submission = provider.processAttempt(context(dispatcher), attempt())
                    .get(10, TimeUnit.SECONDS);

            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
            assertThat(dispatcher.submits).hasValue(1);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void fusedChildObservationIsDetachedFromMutableDurableResultValues() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var nested = new java.util.ArrayList<Object>();
            nested.add(new java.util.LinkedHashMap<>(Map.of("label", "before")));
            var childResult = new java.util.LinkedHashMap<String, Object>();
            childResult.put("detections", nested);
            var dispatcher = new FixtureDispatcher()
                    .with(JobType.SPEECH_TO_TEXT, JobStatus.COMPLETED, childResult)
                    .with(JobType.VISION, JobStatus.COMPLETED, Map.of());

            var submission = provider.processAttempt(context(dispatcher, twoChildRequest()), attempt())
                    .get(10, TimeUnit.SECONDS);
            @SuppressWarnings("unchecked")
            Map<String, Object> fused = (Map<String, Object>) submission.result();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> observations = (List<Map<String, Object>>) fused.get("observations");
            @SuppressWarnings("unchecked")
            Map<String, Object> childObservations = (Map<String, Object>) observations.get(0).get("observations");
            String digest = (String) observations.get(0).get("childResultDigest");

            nested.clear();
            nested.add(Map.of("label", "after"));

            List<?> detections = (List<?>) childObservations.get("detections");
            assertThat(detections).as("fused result is a stable snapshot").hasSize(1);
            assertThat(detections.get(0)).isEqualTo(Map.of("label", "before"));
            assertThat(observations.get(0).get("childResultDigest")).isEqualTo(digest);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void mutableNumberInChildResultCannotEscapeAsAStableSnapshot() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var mutableNumber = new java.util.concurrent.atomic.AtomicInteger(1);
            var dispatcher = new FixtureDispatcher()
                    .with(JobType.SPEECH_TO_TEXT, JobStatus.COMPLETED, Map.of("count", mutableNumber))
                    .with(JobType.VISION, JobStatus.COMPLETED, Map.of());

            var submission = provider.processAttempt(context(dispatcher, twoChildRequest()), attempt())
                    .get(10, TimeUnit.SECONDS);
            mutableNumber.set(2);

            // A mutable Number is outside the runtime's JSON value contract. The
            // provider must abstain instead of retaining a value that can change
            // after the child observation digest was derived.
            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void cyclicChildResultPreservesUnknownWithoutStrandingOperationFuture() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var cyclic = new java.util.LinkedHashMap<String, Object>();
            cyclic.put("self", cyclic);
            var dispatcher = new FixtureDispatcher().with(JobStatus.COMPLETED, cyclic);

            var submission = provider.processAttempt(context(dispatcher), attempt())
                    .get(5, TimeUnit.SECONDS);

            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
            assertThat(dispatcher.submits).hasValue(1);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void overDeepChildResultPreservesUnknownWithoutStrandingOperationFuture() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            Map<String, Object> nested = Map.of("leaf", "value");
            for (int i = 0; i < 65; i++) nested = Map.of("nested", nested);
            var dispatcher = new FixtureDispatcher().with(JobStatus.COMPLETED, nested);

            var submission = provider.processAttempt(context(dispatcher), attempt())
                    .get(5, TimeUnit.SECONDS);

            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
            assertThat(dispatcher.submits).hasValue(1);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void failedChildDoesNotProveNoEffect() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher()
                    .with(JobStatus.FAILED, Map.of());
            var submission = provider.processAttempt(context(dispatcher), attempt())
                    .get(10, TimeUnit.SECONDS);
            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void childStillRunningAtDeadlinePreservesOutcomeUnknown() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofMillis(120), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher()
                    .with(JobStatus.RUNNING, Map.of());
            var submission = provider.processAttempt(context(dispatcher), attempt())
                    .get(10, TimeUnit.SECONDS);
            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
            assertThat(dispatcher.cancelledJobIds()).containsExactly("job-req-1:stt");
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void expiredParentDeadlinePreventsAnyChildDispatch() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher().with(JobStatus.RUNNING, Map.of());
            AtomicLong monotonicClock = new AtomicLong(Long.MAX_VALUE - 5);
            MonotonicDeadline monotonicDeadline = MonotonicDeadline.after(
                    Duration.ofNanos(10), monotonicClock::get);
            monotonicClock.set(Long.MIN_VALUE + 5); // elapsed 11ns across nanoTime wrap
            var expired = new ProcessingContext(request(), artifact(), new Cancellation(), null,
                    null, null, dispatcher, Instant.MAX,
                    monotonicDeadline);

            var submission = provider.processAttempt(expired, attempt()).get(10, TimeUnit.SECONDS);

            assertThat(submission.finality()).isEqualTo(AttemptFinality.NO_EFFECT_PROVEN);
            assertThat(dispatcher.submits).hasValue(0);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void earlierParentDeadlineBoundsProviderOperationDeadline() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(5));
            var dispatcher = new FixtureDispatcher().with(JobStatus.RUNNING, Map.of());
            var parentDeadline = Instant.now().plusMillis(100);
            var bounded = new ProcessingContext(request(), artifact(), new Cancellation(), null,
                    null, null, dispatcher, parentDeadline);

            var submission = provider.processAttempt(bounded, attempt()).get(10, TimeUnit.SECONDS);

            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(dispatcher.submits).hasValue(1);
            assertThat(dispatcher.cancelledJobIds()).containsExactly("job-req-1:stt");
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void closeAfterChildSubmissionCompletesUnknownAndAttemptsChildCancellation() throws Exception {
        var provider = new DelegatingMultimodalProvider();
        var dispatcher = new FixtureDispatcher().with(JobStatus.RUNNING, Map.of());
        var future = provider.processAttempt(context(dispatcher), attempt());

        assertThat(dispatcher.submits).hasValue(1);
        provider.close();

        var submission = future.get(5, TimeUnit.SECONDS);
        assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
        assertThat(submission.result()).isEmpty();
        assertThat(dispatcher.cancelledJobIds()).containsExactly("job-req-1:stt");
    }

    @Test
    void samePrincipalMismatchedReturnedChildIsNotCancelled() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher() {
                @Override public ProcessingJob submitChild(ProcessingJobRequest request) {
                    ProcessingJob submitted = super.submitChild(request);
                    return new ProcessingJob(submitted.jobId(), submitted.requestId(), submitted.tenantId(),
                            submitted.principalId(), "rebound-artifact", submitted.jobType(),
                            submitted.providerId(), submitted.status(), submitted.createdAt(),
                            submitted.startedAt(), submitted.completedAt(), submitted.result(),
                            submitted.failureCode(), submitted.version(),
                            submitted.expectedArtifactVersion(), submitted.requestFingerprint());
                }
            }.with(JobStatus.COMPLETED, Map.of("text", "unbound result"));

            var submission = provider.processAttempt(context(dispatcher), attempt())
                    .get(10, TimeUnit.SECONDS);
            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
            assertThat(dispatcher.cancelledJobIds()).isEmpty();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void legacyOrMalformedChildRequestFingerprintCannotBeFused() throws Exception {
        for (String fingerprint : List.of("", "malformed-fingerprint")) {
            var scheduler = Executors.newSingleThreadScheduledExecutor();
            try {
                var provider = DelegatingMultimodalProvider.forTesting(
                        scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
                var dispatcher = new FixtureDispatcher() {
                    @Override public ProcessingJob submitChild(ProcessingJobRequest request) {
                        ProcessingJob submitted = super.submitChild(request);
                        return new ProcessingJob(submitted.jobId(), submitted.requestId(),
                                submitted.tenantId(), submitted.principalId(), submitted.artifactId(),
                                submitted.jobType(), submitted.providerId(), submitted.status(),
                                submitted.createdAt(), submitted.startedAt(), submitted.completedAt(),
                                submitted.result(), submitted.failureCode(), submitted.version(),
                                submitted.expectedArtifactVersion(), fingerprint);
                    }
                }.with(JobStatus.COMPLETED, Map.of("text", "unbound result"));

                var submission = provider.processAttempt(context(dispatcher), attempt())
                        .get(10, TimeUnit.SECONDS);
                assertThat(submission.finality()).as("fingerprint=%s", fingerprint)
                        .isEqualTo(AttemptFinality.UNKNOWN);
                assertThat(submission.result()).as("fingerprint=%s", fingerprint).isEmpty();
                assertThat(dispatcher.cancelledJobIds()).as("fingerprint=%s", fingerprint).isEmpty();
            } finally {
                scheduler.shutdownNow();
            }
        }
    }

    @Test
    void fusedResultGroundsChildTimedObservationsOnTheBoundSourceClock() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher()
                    .with(JobStatus.COMPLETED, Map.of("text", "grounded",
                            "timedObservations", List.of(Map.of(
                                    "startTick", 0L, "endTick", 48_000L,
                                    "sourceClockId", "src-clock", "ticksPerSecond", 48_000L))));
            var submission = provider.processAttempt(clockedContext(dispatcher), attempt())
                    .get(10, TimeUnit.SECONDS);
            assertThat(submission.finality()).isEqualTo(AttemptFinality.SUCCEEDED);
            List<?> observations = (List<?>) submission.result().get("observations");
            Map<?, ?> timing = (Map<?, ?>) ((Map<?, ?>) observations.get(0)).get("timing");
            assertThat(timing.get("status")).isEqualTo("TIMESTAMP_ALIGNED");
            Map<?, ?> entry = (Map<?, ?>) ((List<?>) timing.get("entries")).get(0);
            assertThat(entry.get("mediaEndMs")).isEqualTo(1_000L);
            assertThat(submission.result().get("clockComparability"))
                    .isEqualTo("SOURCE_CLOCK_SHARED");
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void unknownChildWithSucceededSiblingKeepsParentUnknown() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher()
                    .with(JobType.SPEECH_TO_TEXT, JobStatus.OUTCOME_UNKNOWN, Map.of())
                    .with(JobType.VISION, JobStatus.COMPLETED, Map.of("detections", List.of()));
            var submission = provider.processAttempt(context(dispatcher, twoChildRequest()), attempt())
                    .get(10, TimeUnit.SECONDS);
            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void unknownChildWithFailedSiblingKeepsParentUnknownWithoutPartialFailureResult() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher()
                    .with(JobType.SPEECH_TO_TEXT, JobStatus.FAILED, Map.of())
                    .with(JobType.VISION, JobStatus.OUTCOME_UNKNOWN, Map.of());
            var submission = provider.processAttempt(context(dispatcher, twoChildRequest()), attempt())
                    .get(10, TimeUnit.SECONDS);

            // A known child failure does not settle the parent while its sibling may
            // still have produced an unobserved effect. Do not expose CHILD_FAILED as
            // a complete parent outcome until every declared child is terminal.
            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void completedChildWithFailedSiblingKeepsParentUnknownWithoutPartialFailureResult() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher()
                    .with(JobType.SPEECH_TO_TEXT, JobStatus.FAILED, Map.of())
                    .with(JobType.VISION, JobStatus.COMPLETED,
                            Map.of("detections", List.of(Map.of("label", "fixture-object"))));

            var submission = provider.processAttempt(context(dispatcher, twoChildRequest()), attempt())
                    .get(10, TimeUnit.SECONDS);

            // The completed child proves an effect. Keep live finality consistent with
            // restart reconciliation and do not claim NO_EFFECT_PROVEN for the parent.
            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
            assertThat(dispatcher.submits).hasValue(2);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void failedChildStopsRunningSiblingWithoutWaitingForDeadline() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            for (JobType failed : List.of(JobType.SPEECH_TO_TEXT, JobType.VISION)) {
                JobType running = failed == JobType.SPEECH_TO_TEXT ? JobType.VISION : JobType.SPEECH_TO_TEXT;
                var dispatcher = new FixtureDispatcher()
                        .with(failed, JobStatus.FAILED, Map.of())
                        .with(running, JobStatus.RUNNING, Map.of());
                var submission = provider.processAttempt(context(dispatcher, twoChildRequest()), attempt())
                        .get(2, TimeUnit.SECONDS);
                String runningId = running == JobType.SPEECH_TO_TEXT ? "job-req-1:stt" : "job-req-1:vision";
                String failedRequest = failed == JobType.SPEECH_TO_TEXT ? "req-1:stt" : "req-1:vision";
                assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
                assertThat(submission.result()).isEmpty();
                assertThat(dispatcher.cancelledJobIds()).containsExactly(runningId);
                assertThat(dispatcher.cleanups.get(runningId).trigger())
                        .isEqualTo(ChildCleanupTrigger.AMBIGUOUS_READBACK);
                assertThat(dispatcher.cleanups.get(runningId).triggerChildRequestId()).isEqualTo(failedRequest);
            }
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void allCancelledChildrenResolveParentUnknownWithoutWaitingForDeadline() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher()
                    .with(JobType.SPEECH_TO_TEXT, JobStatus.CANCELLED, Map.of())
                    .with(JobType.VISION, JobStatus.CANCELLED, Map.of());

            var submission = provider.processAttempt(context(dispatcher, twoChildRequest()), attempt())
                    .get(1, TimeUnit.SECONDS);

            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
            assertThat(dispatcher.submits).hasValue(2);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void completedChildWithCancelledSiblingKeepsParentUnknownWithoutPartialResult() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher()
                    .with(JobType.SPEECH_TO_TEXT, JobStatus.COMPLETED, Map.of("text", "fixture"))
                    .with(JobType.VISION, JobStatus.CANCELLED, Map.of());

            var submission = provider.processAttempt(context(dispatcher, twoChildRequest()), attempt())
                    .get(1, TimeUnit.SECONDS);

            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
            assertThat(dispatcher.submits).hasValue(2);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void failedChildWithCancelledSiblingKeepsParentUnknownWithoutNoEffectClaim() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher()
                    .with(JobType.SPEECH_TO_TEXT, JobStatus.FAILED, Map.of())
                    .with(JobType.VISION, JobStatus.CANCELLED, Map.of());

            var submission = provider.processAttempt(context(dispatcher, twoChildRequest()), attempt())
                    .get(1, TimeUnit.SECONDS);

            // A cancelled dispatch does not establish that its provider had no effect.
            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
            assertThat(dispatcher.submits).hasValue(2);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void unknownChildStopsRunningSiblingWithoutWaitingForDeadline() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(30), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher()
                    .with(JobType.SPEECH_TO_TEXT, JobStatus.RUNNING, Map.of())
                    .with(JobType.VISION, JobStatus.OUTCOME_UNKNOWN, Map.of());
            var submission = provider.processAttempt(context(dispatcher, twoChildRequest()), attempt())
                    .get(2, TimeUnit.SECONDS);
            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
            assertThat(dispatcher.cancelledJobIds()).containsExactly("job-req-1:stt");
            var cleanup = dispatcher.cleanups.get("job-req-1:stt");
            assertThat(cleanup.trigger()).isEqualTo(ChildCleanupTrigger.AMBIGUOUS_READBACK);
            assertThat(cleanup.triggerChildRequestId()).isEqualTo("req-1:vision");
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void cancellationDuringDurableReadbackCannotPublishSuccess() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var cancellation = new Cancellation();
            var dispatcher = new FixtureDispatcher() {
                @Override public Optional<ProcessingJob> findJob(String jobId) {
                    var read = super.findJob(jobId);
                    if (jobId.endsWith(":vision")) cancellation.cancel();
                    return read;
                }
            };
            var submission = provider.processAttempt(context(cancellation, dispatcher, twoChildRequest()), attempt())
                    .get(2, TimeUnit.SECONDS);
            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void parentCancellationPropagatesToInflightChildren() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(30), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher()
                    .with(JobType.SPEECH_TO_TEXT, JobStatus.RUNNING, Map.of())
                    .with(JobType.VISION, JobStatus.RUNNING, Map.of());
            var cancellation = new Cancellation();
            var parentCancellation = new ParentCancellationContext(
                    "tenant-a", "job-1", "cancel-req-1", "corr-1", "cancel-event-1", "USER_REQUEST");
            var future = provider.processAttempt(
                    context(cancellation, dispatcher, twoChildRequest()), attempt());
            assertThat(dispatcher.submits.get()).isEqualTo(2);
            cancellation.cancel(parentCancellation);
            var submission = future.get(10, TimeUnit.SECONDS);
            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(dispatcher.cancelledJobIds()).containsExactlyInAnyOrder(
                    "job-req-1:stt", "job-req-1:vision");
            assertThat(dispatcher.parentCancellations()).containsOnlyKeys(
                    "job-req-1:stt", "job-req-1:vision").allSatisfy((childId, propagated) ->
                            assertThat(propagated).isEqualTo(parentCancellation));
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void deniedSecondChildCancelsAlreadySubmittedSiblings() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher()
                    .with(JobType.SPEECH_TO_TEXT, JobStatus.RUNNING, Map.of())
                    .failOn(JobType.VISION, new SecurityException("child source rights revoked"));
            var submission = provider.processAttempt(context(dispatcher, twoChildRequest()), attempt())
                    .get(10, TimeUnit.SECONDS);
            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(dispatcher.cancelledJobIds()).containsExactly("job-req-1:stt");
            assertThat(dispatcher.cleanups).containsOnlyKeys("job-req-1:stt");
            assertThat(dispatcher.cleanups.get("job-req-1:stt")).isEqualTo(new ChildCleanupContext(
                    ChildCleanupTrigger.PARTIAL_FANOUT, "req-1", attempt(), "job-req-1:stt", "req-1:stt",
                    "sha256:" + SHA, "req-1:vision"));
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void expiredOperationDeadlineCancelsStillRunningChildren() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofMillis(120), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher()
                    .with(JobType.SPEECH_TO_TEXT, JobStatus.RUNNING, Map.of())
                    .with(JobType.VISION, JobStatus.RUNNING, Map.of());
            var submission = provider.processAttempt(context(dispatcher, twoChildRequest()), attempt())
                    .get(10, TimeUnit.SECONDS);
            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(dispatcher.cancelledJobIds()).containsExactlyInAnyOrder(
                    "job-req-1:stt", "job-req-1:vision");
            assertThat(dispatcher.cleanups.values()).hasSize(2).allSatisfy(cleanup -> {
                assertThat(cleanup.trigger()).isEqualTo(ChildCleanupTrigger.TIMEOUT);
                assertThat(cleanup.parentAttempt()).isEqualTo(attempt());
                assertThat(cleanup.triggerChildRequestId()).isEmpty();
            });
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void terminalChildReadbackAfterOperationDeadlineCannotCompleteParent() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofMillis(60), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher() {
                @Override public Optional<ProcessingJob> findJob(String jobId) {
                    try {
                        Thread.sleep(120);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("test readback interrupted", interrupted);
                    }
                    return super.findJob(jobId);
                }
            };
            dispatcher.with(JobStatus.COMPLETED, Map.of("text", "done"));

            var submission = provider.processAttempt(context(dispatcher), attempt())
                    .get(10, TimeUnit.SECONDS);

            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void missingDispatcherProducesNoEffectProven() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var submission = provider.processAttempt(context(), attempt())
                    .get(10, TimeUnit.SECONDS);
            assertThat(submission.finality()).isEqualTo(AttemptFinality.NO_EFFECT_PROVEN);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void completedSubmissionWithoutCurrentDurableReadbackRemainsUnknown() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher() {
                @Override public Optional<ProcessingJob> findJob(String jobId) {
                    return Optional.empty();
                }
            }.with(JobStatus.COMPLETED, Map.of("text", "stale snapshot"));

            var submission = provider.processAttempt(context(dispatcher), attempt())
                    .get(10, TimeUnit.SECONDS);
            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
            assertThat(dispatcher.cancelledJobIds()).isEmpty(); // terminal child cancellation is a no-op
            assertThat(dispatcher.cleanups.get("job-req-1:stt").trigger())
                    .isEqualTo(ChildCleanupTrigger.AMBIGUOUS_READBACK);
            assertThat(dispatcher.cleanups.get("job-req-1:stt").triggerChildRequestId()).isEqualTo("req-1:stt");
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void changedChildProviderOnReadbackCannotBeFusedAsSucceeded() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher() {
                @Override public Optional<ProcessingJob> findJob(String jobId) {
                    return super.findJob(jobId).map(job -> new ProcessingJob(
                            job.jobId(), job.requestId(), job.tenantId(), job.principalId(),
                            job.artifactId(), job.jobType(), "rebound-provider", job.status(),
                            job.createdAt(), job.startedAt(), job.completedAt(), job.result(),
                            job.failureCode(), job.version(), job.expectedArtifactVersion(),
                            job.requestFingerprint()));
                }
            }.with(JobStatus.COMPLETED, Map.of("text", "unbound result"));

            var submission = provider.processAttempt(context(dispatcher), attempt())
                    .get(10, TimeUnit.SECONDS);

            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void mismatchedChildTenantCannotBeFusedAsSucceeded() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher() {
                @Override public ProcessingJob submitChild(ProcessingJobRequest request) {
                    ProcessingJob submitted = super.submitChild(request);
                    return new ProcessingJob(submitted.jobId(), submitted.requestId(), "other-tenant",
                            submitted.principalId(), submitted.artifactId(), submitted.jobType(),
                            submitted.providerId(), submitted.status(), submitted.createdAt(),
                            submitted.startedAt(), submitted.completedAt(), submitted.result(),
                            submitted.failureCode(), submitted.version(),
                            submitted.expectedArtifactVersion(), submitted.requestFingerprint());
                }
            }.with(JobStatus.COMPLETED, Map.of("text", "unbound result"));

            var submission = provider.processAttempt(context(dispatcher), attempt())
                    .get(10, TimeUnit.SECONDS);
            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
            assertThat(dispatcher.cancelledJobIds()).isEmpty();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void durableReadbackWithChangedSourceBindingRemainsUnknown() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher() {
                @Override public Optional<ProcessingJob> findJob(String jobId) {
                    return super.findJob(jobId).map(job -> new ProcessingJob(
                            job.jobId(), job.requestId(), job.tenantId(), job.principalId(), "rebound-artifact",
                            job.jobType(), job.providerId(), job.status(), job.createdAt(), job.startedAt(),
                            job.completedAt(), job.result(), job.failureCode(), job.version(),
                            job.expectedArtifactVersion(), job.requestFingerprint()));
                }
            }.with(JobStatus.COMPLETED, Map.of("text", "rebound result"));

            var submission = provider.processAttempt(context(dispatcher), attempt())
                    .get(10, TimeUnit.SECONDS);
            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
            assertThat(dispatcher.cancelledJobIds()).isEmpty(); // terminal child cancellation is a no-op
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void sameChildRequestIdWithChangedParametersAndGovernanceRemainsUnknown() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher().with(JobStatus.COMPLETED, Map.of("text", "result"));
            var first = singleChildRequest(Map.of("language", "en"),
                    new MediaGovernanceContext("consent-v1", "transcription", "local", Set.of("local"),
                            false, false));
            var changed = singleChildRequest(Map.of("language", "hi"),
                    new MediaGovernanceContext("consent-v2", "transcription", "local", Set.of("local"),
                            false, false));

            var firstSubmission = provider.processAttempt(context(dispatcher, first), attempt())
                    .get(10, TimeUnit.SECONDS);
            var replaySubmission = provider.processAttempt(context(dispatcher, changed), attempt())
                    .get(10, TimeUnit.SECONDS);

            assertThat(firstSubmission.finality()).isEqualTo(AttemptFinality.SUCCEEDED);
            assertThat(replaySubmission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(replaySubmission.result()).isEmpty();
            assertThat(dispatcher.submits).hasValue(1);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void conflictingChildRequestDoesNotCancelTheExistingDifferentRequest() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher() {
                @Override public ProcessingJob submitChild(ProcessingJobRequest request) {
                    // The same durable key already belongs to a different normalized
                    // request. Its visible source and actor fields are identical.
                    var prior = new ProcessingJobRequest(request.requestId(), request.tenantId(),
                            request.principalId(), request.correlationId(), request.artifactId(),
                            request.expectedArtifactVersion(), request.jobType(), request.providerHint(),
                            Map.of("language", "different"), request.governanceContext());
                    super.submitChild(prior);
                    return super.submitChild(request);
                }
            }.with(JobStatus.RUNNING, Map.of());
            var request = singleChildRequest(Map.of("language", "en"),
                    MediaGovernanceContext.compatibilityDefault());

            var submission = provider.processAttempt(context(dispatcher, request), attempt())
                    .get(10, TimeUnit.SECONDS);

            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
            assertThat(dispatcher.cancelledJobIds()).isEmpty();
            assertThat(dispatcher.findJobByRequest("req-1:stt"))
                    .isPresent().get().extracting(ProcessingJob::status).isEqualTo(JobStatus.RUNNING);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void lostChildSubmissionAcknowledgementRemainsUnknownThenExactReplayReadsSameJob() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            AtomicInteger acknowledgements = new AtomicInteger();
            var dispatcher = new FixtureDispatcher() {
                @Override public ProcessingJob submitChild(ProcessingJobRequest request) {
                    ProcessingJob job = super.submitChild(request);
                    if (acknowledgements.getAndIncrement() == 0) {
                        throw new IllegalStateException("simulated lost child acknowledgement");
                    }
                    return job;
                }
            }.with(JobStatus.COMPLETED, Map.of("text", "durable result"));
            ProcessingJobRequest request = singleChildRequest(Map.of("language", "en"),
                    MediaGovernanceContext.compatibilityDefault());

            var first = provider.processAttempt(context(dispatcher, request), attempt())
                    .get(10, TimeUnit.SECONDS);
            var replay = provider.processAttempt(context(dispatcher, request), attempt())
                    .get(10, TimeUnit.SECONDS);

            assertThat(first.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(first.result()).isEmpty();
            assertThat(replay.finality()).isEqualTo(AttemptFinality.SUCCEEDED);
            assertThat(dispatcher.submits).hasValue(1);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void lostSecondChildAcknowledgementCancelsExactDurableChildAndPriorSibling() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher() {
                @Override public ProcessingJob submitChild(ProcessingJobRequest request) {
                    ProcessingJob submitted = super.submitChild(request);
                    if (request.jobType() == JobType.VISION) {
                        throw new IllegalStateException("simulated lost vision acknowledgement");
                    }
                    return submitted;
                }
            }.with(JobType.SPEECH_TO_TEXT, JobStatus.RUNNING, Map.of())
                    .with(JobType.VISION, JobStatus.RUNNING, Map.of());

            var submission = provider.processAttempt(context(dispatcher, twoChildRequest()), attempt())
                    .get(10, TimeUnit.SECONDS);

            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(submission.result()).isEmpty();
            assertThat(dispatcher.cancelledJobIds()).containsExactlyInAnyOrder(
                    "job-req-1:stt", "job-req-1:vision");
            assertThat(dispatcher.cleanups.get("job-req-1:vision").trigger())
                    .isEqualTo(ChildCleanupTrigger.AMBIGUOUS_SUBMISSION);
            assertThat(dispatcher.cleanups.get("job-req-1:vision").triggerChildRequestId())
                    .isEqualTo("req-1:vision");
            assertThat(dispatcher.cleanups.get("job-req-1:stt").trigger())
                    .isEqualTo(ChildCleanupTrigger.PARTIAL_FANOUT);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void lostAcknowledgementDoesNotCancelReboundDeterministicRequestReadback() throws Exception {
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var provider = DelegatingMultimodalProvider.forTesting(
                    scheduler, Duration.ofSeconds(5), Duration.ofMillis(10));
            var dispatcher = new FixtureDispatcher() {
                @Override public ProcessingJob submitChild(ProcessingJobRequest request) {
                    ProcessingJob submitted = super.submitChild(request);
                    if (request.jobType() == JobType.VISION) {
                        throw new IllegalStateException("simulated lost vision acknowledgement");
                    }
                    return submitted;
                }

                @Override public Optional<ProcessingJob> findJobByRequest(String requestId) {
                    return super.findJobByRequest(requestId).map(job -> job.jobType() == JobType.VISION
                            ? new ProcessingJob(job.jobId(), job.requestId(), job.tenantId(), job.principalId(),
                                    "rebound-artifact", job.jobType(), job.providerId(), job.status(),
                                    job.createdAt(), job.startedAt(), job.completedAt(), job.result(),
                                    job.failureCode(), job.version(), job.expectedArtifactVersion(),
                                    job.requestFingerprint())
                            : job);
                }
            }.with(JobType.SPEECH_TO_TEXT, JobStatus.RUNNING, Map.of())
                    .with(JobType.VISION, JobStatus.RUNNING, Map.of());

            var submission = provider.processAttempt(context(dispatcher, twoChildRequest()), attempt())
                    .get(10, TimeUnit.SECONDS);

            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
            assertThat(dispatcher.cancelledJobIds()).containsExactly("job-req-1:stt");
        } finally {
            scheduler.shutdownNow();
        }
    }

    // ── Fixtures ────────────────────────────────────────────────────────────

    private static ProcessingContext context() {
        return new ProcessingContext(request(), artifact(), new Cancellation());
    }

    private static ProcessingContext context(FixtureDispatcher dispatcher) {
        return new ProcessingContext(request(), artifact(), new Cancellation(), null,
                null, null, dispatcher);
    }

    private static ProcessingContext context(FixtureDispatcher dispatcher, ProcessingJobRequest request) {
        return new ProcessingContext(request, artifact(), new Cancellation(), null,
                null, null, dispatcher);
    }

    private static ProcessingContext context(
            Cancellation cancellation, FixtureDispatcher dispatcher, ProcessingJobRequest request) {
        return new ProcessingContext(request, artifact(), cancellation, null,
                null, null, dispatcher);
    }

    private static ProcessingJobRequest twoChildRequest() {
        var spec = new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION,
                TARGET_CAPABILITY_REF, TARGET_OPERATION_REF, 1, "src", "sha256:" + SHA, SHA,
                List.of(new MultimodalOperationSpec.ChildOperationSpec(
                        "stt", JobType.SPEECH_TO_TEXT, "stt-art",
                        "sha256:" + SHA, SHA, "", Map.of()),
                        new MultimodalOperationSpec.ChildOperationSpec(
                        "vision", JobType.VISION, "vision-art",
                        "sha256:" + SHA, SHA, "", Map.of())),
                null, Map.of());
        return new ProcessingJobRequest("req-1", "tenant-a", "principal-a", "corr-1",
                "src", "sha256:" + SHA, JobType.MULTIMODAL, "",
                Map.of(MultimodalOperationSpec.PARAMETERS_KEY, spec.toParametersValue()),
                MediaGovernanceContext.compatibilityDefault(), spec.operationRef(),
                (long) spec.operationVersion());
    }

    private static ProcessingJobRequest crossModalRequest() {
        Map<String, Object> analysisRequest = Map.of(
                "dimensions", List.of("dimension:a", "dimension:b"),
                "criteria", Map.of(
                        "subjectRefs", List.of("subject:test"),
                        "analysisMethodRef", "method:test",
                        "profileRef", "profile:test",
                        "configurationDigest", "sha256:" + "00".repeat(32),
                        "purposeRef", "purpose:test"));
        var spec = new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION,
                "media.multimodal.analyze.cross-modal",
                "media.operation.capability.media-multimodal-analyze-cross-modal",
                1, "src", "sha256:" + SHA, SHA,
                List.of(new MultimodalOperationSpec.ChildOperationSpec(
                        "stt", JobType.SPEECH_TO_TEXT, "stt-art",
                        "sha256:" + SHA, SHA, "", Map.of()),
                        new MultimodalOperationSpec.ChildOperationSpec(
                        "vision", JobType.VISION, "vision-art",
                        "sha256:" + SHA, SHA, "", Map.of())),
                null, Map.of("analysisRequest", analysisRequest));
        return new ProcessingJobRequest("req-1", "tenant-a", "principal-a", "corr-1",
                "src", "sha256:" + SHA, JobType.MULTIMODAL, "",
                Map.of(MultimodalOperationSpec.PARAMETERS_KEY, spec.toParametersValue()),
                MediaGovernanceContext.compatibilityDefault(), spec.operationRef(),
                (long) spec.operationVersion());
    }

    private static ProcessingJobRequest singleChildRequest(
            Map<String, Object> childParameters, MediaGovernanceContext governance) {
        var spec = new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION,
                TARGET_CAPABILITY_REF, TARGET_OPERATION_REF, 1, "src", "sha256:" + SHA, SHA,
                List.of(new MultimodalOperationSpec.ChildOperationSpec(
                        "stt", JobType.SPEECH_TO_TEXT, "child-art",
                        "sha256:" + SHA, SHA, "", childParameters)),
                null, Map.of());
        return new ProcessingJobRequest("req-1", "tenant-a", "principal-a", "corr-1",
                "src", "sha256:" + SHA, JobType.MULTIMODAL, "",
                Map.of(MultimodalOperationSpec.PARAMETERS_KEY, spec.toParametersValue()), governance,
                spec.operationRef(), (long) spec.operationVersion());
    }

    private static ProcessingContext clockedContext(FixtureDispatcher dispatcher) {
        var spec = new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION,
                TARGET_CAPABILITY_REF, TARGET_OPERATION_REF, 1, "src", "sha256:" + SHA, SHA,
                List.of(new MultimodalOperationSpec.ChildOperationSpec(
                        "stt", JobType.SPEECH_TO_TEXT, "child-art",
                        "sha256:" + SHA, SHA, "", Map.of())),
                new MultimodalOperationSpec.SourceClockBinding(
                        "ev-1", 48_000, 0, "src-clock", 96_000),
                Map.of());
        var request = new ProcessingJobRequest("req-1", "tenant-a", "principal-a", "corr-1",
                "src", "sha256:" + SHA, JobType.MULTIMODAL, "",
                Map.of(MultimodalOperationSpec.PARAMETERS_KEY, spec.toParametersValue()),
                MediaGovernanceContext.compatibilityDefault(), spec.operationRef(),
                (long) spec.operationVersion());
        return new ProcessingContext(request, artifact(), new Cancellation(), null,
                null, null, dispatcher);
    }

    private static ProcessingJobRequest request() {
        var spec = new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION,
                TARGET_CAPABILITY_REF, TARGET_OPERATION_REF, 1, "src", "sha256:" + SHA, SHA,
                List.of(new MultimodalOperationSpec.ChildOperationSpec(
                        "stt", JobType.SPEECH_TO_TEXT, "child-art",
                        "sha256:" + SHA, SHA, "", Map.of())),
                null, Map.of());
        return new ProcessingJobRequest("req-1", "tenant-a", "principal-a", "corr-1",
                "src", "sha256:" + SHA, JobType.MULTIMODAL, "",
                Map.of(MultimodalOperationSpec.PARAMETERS_KEY, spec.toParametersValue()),
                MediaGovernanceContext.compatibilityDefault(), spec.operationRef(),
                (long) spec.operationVersion());
    }

    private static MediaArtifact artifact() {
        return new MediaArtifact("tenant-a", "principal-a", "src", "src.bin",
                "application/octet-stream", 4, SHA, "ref", "CONFIDENTIAL",
                Instant.now(), Instant.now().plusSeconds(3600), Map.of());
    }

    private static ProviderAttemptContext attempt() {
        return new ProviderAttemptContext("tenant-a", "job-1", "req-1", 1, 1, SHA);
    }

    private static class FixtureDispatcher implements MediaChildJobDispatcher {
        private final Map<String, ProcessingJob> jobs = new ConcurrentHashMap<>();
        private final Map<String, ProcessingJobRequest> requests = new ConcurrentHashMap<>();
        private final Map<JobType, JobStatus> statuses = new ConcurrentHashMap<>();
        private final Map<JobType, Map<String, Object>> results = new ConcurrentHashMap<>();
        private final Map<JobType, RuntimeException> failures = new ConcurrentHashMap<>();
        private final Map<String, ParentCancellationContext> parentCancellations = new ConcurrentHashMap<>();
        private final Map<String, ChildCleanupContext> cleanups = new ConcurrentHashMap<>();
        private final java.util.Set<String> cancelled = ConcurrentHashMap.newKeySet();
        private final AtomicInteger submits = new AtomicInteger();
        private JobStatus defaultStatus = JobStatus.COMPLETED;
        private Map<String, Object> defaultResult = Map.of();

        FixtureDispatcher with(JobStatus status, Map<String, Object> result) {
            this.defaultStatus = status;
            this.defaultResult = result;
            return this;
        }

        FixtureDispatcher with(JobType jobType, JobStatus status, Map<String, Object> result) {
            statuses.put(jobType, status);
            results.put(jobType, result);
            return this;
        }

        FixtureDispatcher failOn(JobType jobType, RuntimeException failure) {
            failures.put(jobType, failure);
            return this;
        }

        java.util.Set<String> cancelledJobIds() {
            return cancelled;
        }

        Map<String, ParentCancellationContext> parentCancellations() {
            return parentCancellations;
        }

        @Override public ProcessingJob submitChild(ProcessingJobRequest childRequest) {
            RuntimeException failure = failures.get(childRequest.jobType());
            if (failure != null) throw failure;
            ProcessingJobRequest priorRequest = requests.putIfAbsent(childRequest.requestId(), childRequest);
            if (priorRequest != null) {
                if (!priorRequest.equals(childRequest)) {
                    throw new MediaJobStoreConflictException(
                            "same child request id was resubmitted with different normalized input");
                }
                return jobs.get(childRequest.requestId());
            }
            submits.incrementAndGet();
            JobStatus status = statuses.getOrDefault(childRequest.jobType(), defaultStatus);
            Map<String, Object> result =
                    results.getOrDefault(childRequest.jobType(), defaultResult);
            boolean terminal = status == JobStatus.COMPLETED || status == JobStatus.FAILED
                    || status == JobStatus.CANCELLED || status == JobStatus.OUTCOME_UNKNOWN;
            ProcessingJob job = new ProcessingJob("job-" + childRequest.requestId(),
                    childRequest.requestId(),
                    childRequest.tenantId(), childRequest.principalId(), childRequest.artifactId(),
                    childRequest.jobType(), "child-provider", status, Instant.now(), Instant.now(),
                    terminal ? Instant.now() : null,
                    result, "", 1, "sha256:" + SHA, "sha256:" + SHA);
            jobs.put(childRequest.requestId(), job);
            return job;
        }

        @Override public Optional<ProcessingJob> findJob(String jobId) {
            return jobs.values().stream().filter(j -> j.jobId().equals(jobId)).findFirst();
        }

        @Override public Optional<ProcessingJob> findJobByRequest(String requestId) {
            return Optional.ofNullable(jobs.get(requestId));
        }

        @Override public CancellationOutcome cancelChild(String jobId) {
            jobs.replaceAll((requestId, job) -> job.jobId().equals(jobId)
                    && (job.status() == JobStatus.ACCEPTED || job.status() == JobStatus.RUNNING)
                    ? new ProcessingJob(job.jobId(), job.requestId(), job.tenantId(),
                            job.principalId(), job.artifactId(), job.jobType(), job.providerId(),
                            JobStatus.CANCELLED, job.createdAt(), job.startedAt(), Instant.now(),
                            job.result(), job.failureCode(), job.version() + 1,
                            job.expectedArtifactVersion(), job.requestFingerprint())
                    : job);
            if (jobs.values().stream().anyMatch(job -> job.jobId().equals(jobId)
                    && job.status() == JobStatus.CANCELLED)) cancelled.add(jobId);
            return CancellationOutcome.CONFIRMED;
        }

        @Override public CancellationOutcome cancelChild(ChildCleanupContext cleanup) {
            cleanups.put(cleanup.childJobId(), cleanup);
            return cancelChild(cleanup.childJobId());
        }

        @Override public CancellationOutcome cancelChild(String jobId, ParentCancellationContext parentRequest) {
            parentCancellations.put(jobId, parentRequest);
            return cancelChild(jobId);
        }
    }
}
