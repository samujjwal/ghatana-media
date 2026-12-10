package com.ghatana.media.launcher;

import com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleEventConsumer;
import com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleProjectionStoreFactory;
import com.ghatana.media.runtime.HmacMediaLifecycleIdentifierRedactor;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleIdentifierRedactor;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationDecision;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationStatus;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Checkpoint;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.CheckpointAck;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Failure;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedException;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedPage;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedRecord;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.JobReadback;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Store;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Policy;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedRecord;
import com.ghatana.media.runtime.MediaPublicLifecycleEvent;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaNativeLifecycleSubscriberServiceTest {
    private static final String TENANT = "tenant-a";
    private static final String PRINCIPAL = "principal-a";
    private static final String WORKSPACE = "workspace-a";
    private static final String REVISION = "membership-rev-4";
    private static final String SUBSCRIPTION = MediaNativeLifecycleSubscriberService.SUBSCRIPTION_ID;
    private static final MediaLifecycleIdentifierRedactor REDACTOR =
            new HmacMediaLifecycleIdentifierRedactor(new byte[32]);

    @Test
    void commitsWorkspaceProjectionBeforeAcknowledgingWithSeparateExactScopes() {
        List<String> operations = new ArrayList<>();
        FeedStore feedStore = new FeedStore(record(), operations);
        var projection = new MemoryProjection(operations, false);
        var subscriber = subscriber(feedStore, projection, true, operations);

        var result = subscriber.consumeOnce(readScope(), effectScope(), ackScope(), 10, "");

        assertThat(operations).containsExactly("pull", "effect-authorize", "projection-commit",
                "effect-authorize", "ack");
        assertThat(result.observations()).hasSize(1);
        assertThat(result.acknowledgedCheckpoint()).contains(new Checkpoint(SUBSCRIPTION, 1, 1, "cursor-1"));
        assertThat(projection.receipts()).hasSize(1);
        assertThat(feedStore.lastAckScope.operationScope()).isEqualTo(Operation.CHECKPOINT_ACK.membershipScope());
    }

    @Test
    void rejectsWrongWorkspaceBeforeReadingAndNeverEffectsOrAcks() {
        List<String> operations = new ArrayList<>();
        FeedStore feedStore = new FeedStore(record(), operations);
        var subscriber = subscriber(feedStore, new MemoryProjection(operations, false), true, operations);

        assertThatThrownBy(() -> subscriber.consumeOnce(readScope(), effectScope("workspace-b"), ackScope(), 10, ""))
                .isInstanceOf(FeedException.class)
                .extracting(error -> ((FeedException) error).failure())
                .isEqualTo(Failure.FORBIDDEN);
        assertThat(operations).isEmpty();
        assertThat(feedStore.acknowledgements).isZero();
    }

    @Test
    void feedReadAndAckScopesCannotSubstituteForProjectionEffectScope() {
        for (Scope substitutedEffectScope : List.of(readScope(), ackScope())) {
            List<String> operations = new ArrayList<>();
            FeedStore feedStore = new FeedStore(record(), operations);
            var projection = new MemoryProjection(operations, false);
            var subscriber = subscriber(feedStore, projection, true, operations);

            assertThatThrownBy(() -> subscriber.consumeOnce(
                            readScope(), substitutedEffectScope, ackScope(), 10, ""))
                    .isInstanceOf(FeedException.class)
                    .extracting(error -> ((FeedException) error).failure())
                    .isEqualTo(Failure.UNAVAILABLE);
            assertThat(operations).isEmpty();
            assertThat(projection.receipts()).isEmpty();
            assertThat(feedStore.acknowledgements).isZero();
        }
    }

    @Test
    void deniedProjectionAuthorityDoesNotEffectOrAcknowledge() {
        List<String> operations = new ArrayList<>();
        FeedStore feedStore = new FeedStore(record(), operations);
        var projection = new MemoryProjection(operations, false);
        var subscriber = subscriber(feedStore, projection, false, operations);

        assertThatThrownBy(() -> subscriber.consumeOnce(readScope(), effectScope(), ackScope(), 10, ""))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.FORBIDDEN);
        assertThat(operations).containsExactly("pull", "effect-authorize");
        assertThat(projection.receipts()).isEmpty();
        assertThat(feedStore.acknowledgements).isZero();
    }

    @Test
    void uncertainProjectionFailureDoesNotAcknowledge() {
        List<String> operations = new ArrayList<>();
        FeedStore feedStore = new FeedStore(record(), operations);
        var projection = new MemoryProjection(operations, true);
        var subscriber = subscriber(feedStore, projection, true, operations);

        assertThatThrownBy(() -> subscriber.consumeOnce(readScope(), effectScope(), ackScope(), 10, ""))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.CONSUMPTION_UNKNOWN);
        assertThat(operations).containsExactly("pull", "effect-authorize", "projection-commit");
        assertThat(feedStore.acknowledgements).isZero();
    }

    @Test
    void replayAfterLostAckIsIdempotentAndEventuallyAdvancesCheckpoint() {
        List<String> operations = new ArrayList<>();
        FeedStore feedStore = new FeedStore(record(), operations);
        feedStore.loseFirstAck = true;
        var projection = new MemoryProjection(operations, false);
        var subscriber = subscriber(feedStore, projection, true, operations);

        assertThatThrownBy(() -> subscriber.consumeOnce(readScope(), effectScope(), ackScope(), 10, ""))
                .isInstanceOf(FeedException.class)
                .extracting(error -> ((FeedException) error).failure())
                .isEqualTo(Failure.UNAVAILABLE);
        var replay = subscriber.consumeOnce(readScope(), effectScope(), ackScope(), 10, "");

        assertThat(replay.observations()).hasSize(1);
        assertThat(replay.observations().getFirst().disposition())
                .isEqualTo(MediaLifecycleEventConsumer.ProjectionDisposition.DUPLICATE);
        assertThat(projection.receipts()).hasSize(1);
        assertThat(feedStore.acknowledgements).isEqualTo(2);
        assertThat(operations).containsSubsequence("projection-commit", "ack", "pull", "projection-commit", "ack");
    }

    @Test
    void committedAckWithLostResponseDoesNotRepeatProjectionAfterSubscriberRestart() {
        List<String> operations = new ArrayList<>();
        FeedStore feedStore = new FeedStore(record(), operations);
        feedStore.loseFirstAck = true;
        feedStore.commitFirstAckBeforeLosingResponse = true;
        var projection = new MemoryProjection(operations, false);
        var firstProcess = subscriber(feedStore, projection, true, operations);

        assertThatThrownBy(() -> firstProcess.consumeOnce(readScope(), effectScope(), ackScope(), 10, ""))
                .isInstanceOf(FeedException.class)
                .extracting(error -> ((FeedException) error).failure())
                .isEqualTo(Failure.UNAVAILABLE);
        assertThat(projection.receipts()).hasSize(1);
        assertThat(feedStore.checkpoint).isEqualTo(new Checkpoint(SUBSCRIPTION, 1, 1, "cursor-1"));

        // Reconstruct the one-shot subscriber while retaining only durable feed and projection state.
        var restartedProcess = subscriber(feedStore, projection, true, operations);
        var resumed = restartedProcess.consumeOnce(readScope(), effectScope(), ackScope(), 10, "");

        assertThat(resumed.observations()).isEmpty();
        assertThat(resumed.acknowledgedCheckpoint()).isEmpty();
        assertThat(projection.receipts()).hasSize(1);
        assertThat(feedStore.acknowledgements).isEqualTo(1);
        assertThat(operations).containsExactly("pull", "effect-authorize", "projection-commit",
                "effect-authorize", "ack", "pull");
    }

    @Test
    void terminalEventUsesCanonicalReadbackScopeAndKeepsAppendNonfinalUntilConfirmed() {
        List<String> operations = new ArrayList<>();
        FeedRecord terminalRecord = record("media.job.completed");
        FeedStore feedStore = new FeedStore(terminalRecord, operations);
        var projection = new MemoryProjection(operations, false);
        var subscriber = subscriber(feedStore, projection, true, operations, null);

        var result = subscriber.consumeOnce(operation -> scope(operation, WORKSPACE), 10, "");

        assertThat(result.observations()).hasSize(1);
        assertThat(result.observations().getFirst().appendFinality())
                .isEqualTo(MediaPublicLifecycleEvent.AppendFinality.NON_FINAL_APPEND);
        assertThat(result.observations().getFirst().terminalReadbackRequired()).isTrue();
        assertThat(result.terminalReadbacks()).singleElement().satisfies(observation -> {
            assertThat(observation.aggregateRef()).isEqualTo(terminalRecord.record().event().aggregateRef());
            assertThat(observation.result().disposition()).isEqualTo(
                    MediaLifecycleEventConsumer.TerminalReadbackDisposition.TERMINAL_READBACK_CONFIRMED);
            assertThat(observation.result().terminalStatus())
                    .isEqualTo(com.ghatana.media.runtime.MediaLifecycleProjection.LogicalJobStatus.COMPLETED);
        });
        assertThat(feedStore.lastTerminalReadbackScope.operationScope())
                .isEqualTo(Operation.TERMINAL_JOB_READBACK.membershipScope());
        assertThat(feedStore.lastTerminalReadbackScope.tenantId()).isEqualTo(TENANT);
        assertThat(feedStore.lastTerminalAggregateRef).isEqualTo(terminalRecord.record().event().aggregateRef());
        assertThat(operations).containsExactly("pull", "effect-authorize", "projection-commit", "effect-authorize",
                "terminal-target", "terminal-readback", "ack");
        assertThat(result.acknowledgedCheckpoint()).isPresent();
    }

    @Test
    void canonicalReadbackPreservesNonterminalAndUnknownWithoutChangingAckOutcome() {
        for (var expected : List.of(
                new ReadbackExpectation("RUNNING", MediaLifecycleEventConsumer.TerminalReadbackDisposition.NOT_TERMINAL,
                        com.ghatana.media.runtime.MediaLifecycleProjection.LogicalJobStatus.RUNNING),
                new ReadbackExpectation("OUTCOME_UNKNOWN",
                        MediaLifecycleEventConsumer.TerminalReadbackDisposition.OUTCOME_UNKNOWN,
                        com.ghatana.media.runtime.MediaLifecycleProjection.LogicalJobStatus.OUTCOME_UNKNOWN))) {
            List<String> operations = new ArrayList<>();
            FeedStore feedStore = new FeedStore(record("media.job.completed"), operations);
            feedStore.jobReadbackState = expected.jobState();
            var projection = new MemoryProjection(operations, false);
            var subscriber = subscriber(feedStore, projection, true, operations, null);

            var result = subscriber.consumeOnce(operation -> scope(operation, WORKSPACE), 10, "");

            assertThat(result.terminalReadbacks()).singleElement().satisfies(observation -> {
                assertThat(observation.result().disposition()).isEqualTo(expected.disposition());
                assertThat(observation.result().terminalStatus()).isEqualTo(expected.status());
            });
            assertThat(result.acknowledgedCheckpoint()).isPresent();
            assertThat(operations).endsWith("ack");
        }
    }

    @Test
    void terminalReadbackPolicyDenialHasNoCanonicalStoreEffectsAndDoesNotBlockProjectionAck() {
        List<String> operations = new ArrayList<>();
        FeedStore feedStore = new FeedStore(record("media.job.completed"), operations);
        var projection = new MemoryProjection(operations, false);
        var subscriber = subscriber(feedStore, projection, true, operations, Operation.TERMINAL_JOB_READBACK);

        var result = subscriber.consumeOnce(operation -> scope(operation, WORKSPACE), 10, "");

        assertThat(result.terminalReadbacks()).singleElement().satisfies(observation ->
                assertThat(observation.result().disposition())
                        .isEqualTo(MediaLifecycleEventConsumer.TerminalReadbackDisposition.DENIED));
        assertThat(result.acknowledgedCheckpoint()).isPresent();
        assertThat(feedStore.terminalTargetResolutions).isZero();
        assertThat(feedStore.terminalReadbacks).isZero();
        assertThat(operations).containsExactly("pull", "effect-authorize", "projection-commit", "effect-authorize", "ack");
    }

    @Test
    void terminalMembershipRevocationHasNoCanonicalStoreEffectsAndAckRemainsIndependent() {
        List<String> operations = new ArrayList<>();
        FeedStore feedStore = new FeedStore(record("media.job.completed"), operations);
        var projection = new MemoryProjection(operations, false);
        var subscriber = subscriber(feedStore, projection, true, operations, null);

        var result = subscriber.consumeOnce(operation -> {
            if (operation == Operation.TERMINAL_JOB_READBACK) {
                throw new FeedException(Failure.FORBIDDEN, "terminal readback membership was revoked");
            }
            return scope(operation, WORKSPACE);
        }, 10, "");

        assertThat(result.terminalReadbacks()).singleElement().satisfies(observation ->
                assertThat(observation.result().disposition())
                        .isEqualTo(MediaLifecycleEventConsumer.TerminalReadbackDisposition.DENIED));
        assertThat(result.acknowledgedCheckpoint()).isPresent();
        assertThat(feedStore.terminalTargetResolutions).isZero();
        assertThat(feedStore.terminalReadbacks).isZero();
        assertThat(operations).containsExactly("pull", "effect-authorize", "projection-commit", "effect-authorize", "ack");
    }

    private static MediaNativeLifecycleSubscriberService subscriber(
            FeedStore feedStore, MemoryProjection projection, boolean effectAllowed, List<String> operations) {
        return subscriber(feedStore, projection, effectAllowed, operations, null);
    }

    private static MediaNativeLifecycleSubscriberService subscriber(
            FeedStore feedStore, MemoryProjection projection, boolean effectAllowed, List<String> operations,
            Operation deniedOperation) {
        var feed = new MediaNativeLifecycleFeedService(feedStore, new AllowFeedPolicy(deniedOperation));
        feed.configureWorkspaceAuthorization(true);
        var authorization = new MediaLifecycleEventConsumer.Authorization() {
            @Override public boolean mayObserve(String principal, String tenant, String eventPrincipal) { return false; }
            @Override public boolean mayApplyProjection(
                    Scope scope, String subscriptionId, MediaPublicLifecycleEvent event) {
                operations.add("effect-authorize");
                return effectAllowed && subscriptionId.equals(SUBSCRIPTION)
                        && scope.operationScope().equals(MediaNativeLifecycleFeedContracts.LIFECYCLE_PROJECTION_APPLY_SCOPE);
            }
            @Override public boolean mayReadTerminalJob(String principal, String tenant, String jobRef) { return false; }
        };
        var consumer = new MediaLifecycleEventConsumer(REDACTOR, authorization, projection,
                (principal, tenant, jobRef) -> Optional.empty(),
                MediaNativeLifecycleSubscriberService.canonicalTerminalJobReadback(feed));
        return new MediaNativeLifecycleSubscriberService(feed, consumer, projection, Clock.systemUTC());
    }

    private static Scope readScope() { return scope(Operation.FEED_READ, WORKSPACE); }
    private static Scope ackScope() { return scope(Operation.CHECKPOINT_ACK, WORKSPACE); }
    private static Scope effectScope() { return effectScope(WORKSPACE); }
    private static Scope effectScope(String workspace) {
        return scope(Operation.PROJECTION_APPLY, workspace);
    }

    private static Scope scope(Operation operation, String workspace) {
        Instant now = Instant.now();
        return new Scope(new AuthenticatedPrincipal(TENANT, PRINCIPAL, now, AssuranceSource.OIDC_VERIFIED),
                9L, workspace, operation.membershipScope(), REVISION, now, now.plusSeconds(600));
    }

    private static FeedRecord record() { return record("media.job.accepted"); }

    private static FeedRecord record(String eventType) {
        Map<String, Object> attributes = eventType.equals("media.job.completed")
                ? Map.of("jobId", "job-1", "attemptId", "media-attempt-v1:" + "a".repeat(64),
                        "jobState", "COMPLETED", "outputVersionRefs", List.of())
                : Map.of("jobId", "job-1", "operationRef", "media.operation-slice.submit-job",
                        "admissionState", "ACCEPTED");
        MediaLifecycleEvent source = new MediaLifecycleEvent(
                "event-" + eventType.substring("media.job.".length()), eventType, TENANT, PRINCIPAL, "correlation-1", "",
                "processing-job", "job-1", 1, "INTERNAL", Instant.now(),
                attributes);
        return new FeedRecord(1, MediaNativeLifecycleFeedRecord.fromInternal(source, REDACTOR));
    }

    private static final class AllowFeedPolicy implements Policy {
        private final Operation deniedOperation;
        private AllowFeedPolicy() { this(null); }
        private AllowFeedPolicy(Operation deniedOperation) { this.deniedOperation = deniedOperation; }
        @Override public AuthorizationDecision authorize(Operation operation, Scope scope, String target) {
            return operation == deniedOperation
                    ? new AuthorizationDecision(AuthorizationStatus.DENY, "")
                    : new AuthorizationDecision(AuthorizationStatus.ALLOW, "policy-decision-1");
        }
        @Override public boolean ready() { return true; }
        @Override public boolean workspaceAuthorizationReady() { return true; }
    }

    private record ReadbackExpectation(
            String jobState,
            MediaLifecycleEventConsumer.TerminalReadbackDisposition disposition,
            com.ghatana.media.runtime.MediaLifecycleProjection.LogicalJobStatus status) { }

    private static final class FeedStore implements Store {
        private final FeedPage page;
        private final List<String> operations;
        private int acknowledgements;
        private boolean loseFirstAck;
        private boolean commitFirstAckBeforeLosingResponse;
        private Scope lastAckScope;
        private Scope lastTerminalReadbackScope;
        private String lastTerminalAggregateRef;
        private int terminalTargetResolutions;
        private int terminalReadbacks;
        private String jobReadbackState = "COMPLETED";
        private Checkpoint checkpoint = new Checkpoint(SUBSCRIPTION, 0, 0, "");

        private FeedStore(FeedRecord record, List<String> operations) {
            this.page = new FeedPage(List.of(record), 0, "cursor-1", "receipt-1");
            this.operations = operations;
        }

        @Override public FeedPage pull(Scope scope, int limit, String cursor) {
            operations.add("pull");
            return checkpoint.nativePosition() >= page.records().getLast().nativePosition()
                    ? new FeedPage(List.of(), checkpoint.version(), "", "")
                    : new FeedPage(page.records(), checkpoint.version(), page.nextCursor(), page.deliveryReceipt());
        }

        @Override public Checkpoint acknowledge(Scope scope, CheckpointAck ack) {
            operations.add("ack");
            acknowledgements++;
            lastAckScope = scope;
            if (loseFirstAck && acknowledgements == 1) {
                if (commitFirstAckBeforeLosingResponse) {
                    checkpoint = new Checkpoint(SUBSCRIPTION, ack.expectedVersion() + 1,
                            page.records().getLast().nativePosition(), page.nextCursor());
                }
                throw new FeedException(Failure.UNAVAILABLE, "acknowledgement response lost");
            }
            checkpoint = new Checkpoint(SUBSCRIPTION, ack.expectedVersion() + 1,
                    page.records().getLast().nativePosition(), page.nextCursor());
            return checkpoint;
        }

        @Override public Checkpoint readCheckpoint(Scope scope) { return checkpoint; }
        @Override public String resolveTerminalJobPolicyTarget(Scope scope, String ref) {
            operations.add("terminal-target");
            lastTerminalReadbackScope = scope;
            lastTerminalAggregateRef = ref;
            terminalTargetResolutions++;
            return "job-1";
        }
        @Override public JobReadback readTerminalJob(Scope scope, String ref, String jobId) {
            operations.add("terminal-readback");
            lastTerminalReadbackScope = scope;
            lastTerminalAggregateRef = ref;
            terminalReadbacks++;
            boolean terminal = List.of("COMPLETED", "FAILED", "CANCELLED").contains(jobReadbackState);
            return new JobReadback(ref, jobReadbackState, 7, terminal);
        }
        @Override public boolean ready() { return true; }
    }

    private static final class MemoryProjection implements MediaLifecycleProjectionStoreFactory.Store {
        private final List<String> operations;
        private final boolean fail;
        private final Map<String, String> receipts = new HashMap<>();

        private MemoryProjection(List<String> operations, boolean fail) {
            this.operations = operations;
            this.fail = fail;
        }

        @Override public MediaLifecycleIdentifierRedactor identifierRedactor() { return REDACTOR; }
        @Override public boolean ready() { return true; }
        @Override public void close() { }
        @Override public MediaLifecycleEventConsumer.ProjectionDisposition apply(
                String tenantId, String aggregateType, String aggregateRef, long aggregateVersion, String eventRef) {
            throw new UnsupportedOperationException();
        }
        @Override public MediaLifecycleEventConsumer.ProjectionDisposition apply(
                String tenantId, String aggregateType, String aggregateRef, long aggregateVersion,
                String eventRef, String payloadFingerprint) {
            throw new UnsupportedOperationException();
        }
        @Override public MediaLifecycleEventConsumer.ProjectionDisposition apply(
                Scope scope, String subscriptionId, String aggregateType, String aggregateRef,
                long aggregateVersion, String eventRef, String payloadFingerprint) {
            operations.add("projection-commit");
            if (fail) throw new IllegalStateException("projection response lost");
            String existing = receipts.putIfAbsent(eventRef, payloadFingerprint);
            return existing == null ? MediaLifecycleEventConsumer.ProjectionDisposition.APPLIED
                    : existing.equals(payloadFingerprint)
                            ? MediaLifecycleEventConsumer.ProjectionDisposition.DUPLICATE
                            : MediaLifecycleEventConsumer.ProjectionDisposition.CONFLICTING_REPLAY;
        }
        Map<String, String> receipts() { return Map.copyOf(receipts); }
    }
}
