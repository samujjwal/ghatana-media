package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationDecision;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationStatus;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Checkpoint;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.CheckpointAck;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Failure;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedException;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedPage;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.JobReadback;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Store;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaNativeLifecycleFeedAuthorizationTest {
    private static final String GROUP = "media.lifecycle.v1";
    private static final Instant START = Instant.parse("2026-12-05T12:00:00Z");

    @Test
    void freshWorkspaceEvidenceAuthorizesEachExactReadAndAckBeforeStoreAccess() {
        MutableClock clock = new MutableClock(START);
        List<String> trace = new ArrayList<>();
        RecordingStore store = new RecordingStore(trace);
        RecordingPolicy policy = new RecordingPolicy(trace);
        MediaNativeLifecycleFeedService feed = readyFeed(store, policy, clock);

        var page = feed.pull(scope(Operation.FEED_READ, clock.instant(), clock.instant().plusSeconds(60)),
                17, "cursor-a");
        var checkpoint = feed.readCheckpoint(
                scope(Operation.CHECKPOINT_READ, clock.instant(), clock.instant().plusSeconds(60)));
        var acknowledged = feed.acknowledge(
                scope(Operation.CHECKPOINT_ACK, clock.instant(), clock.instant().plusSeconds(60)),
                new CheckpointAck(0, "receipt-a"));

        assertThat(page.authorityRef()).isEqualTo("decision-FEED_READ");
        assertThat(page.value().records()).isEmpty();
        assertThat(checkpoint.authorityRef()).isEqualTo("decision-CHECKPOINT_READ");
        assertThat(acknowledged.authorityRef()).isEqualTo("decision-CHECKPOINT_ACK");
        assertThat(policy.observations()).containsExactly(
                new PolicyObservation(Operation.FEED_READ, GROUP),
                new PolicyObservation(Operation.CHECKPOINT_READ, GROUP),
                new PolicyObservation(Operation.CHECKPOINT_ACK, GROUP));
        assertThat(store.operations()).containsExactly("pull:17:cursor-a", "readCheckpoint", "acknowledge:0:receipt-a");
        assertThat(trace).containsSubsequence(
                "policy.FEED_READ:" + GROUP, "store.ready", "policy.workspace-ready", "store.pull",
                "policy.CHECKPOINT_READ:" + GROUP, "store.ready", "policy.workspace-ready", "store.readCheckpoint",
                "policy.CHECKPOINT_ACK:" + GROUP, "store.ready", "policy.workspace-ready", "store.acknowledge");
    }

    @Test
    void staleOrExpiredMembershipAndMismatchedOperationFailBeforePolicyOrStoreMutation() {
        MutableClock clock = new MutableClock(START);
        List<String> trace = new ArrayList<>();
        RecordingStore store = new RecordingStore(trace);
        RecordingPolicy policy = new RecordingPolicy(trace);
        MediaNativeLifecycleFeedService feed = readyFeed(store, policy, clock);

        assertUnavailable(() -> feed.pull(scope(Operation.FEED_READ,
                clock.instant().minusSeconds(31), clock.instant().plusSeconds(60)), 10, ""));
        assertUnavailable(() -> feed.acknowledge(scope(Operation.CHECKPOINT_ACK,
                clock.instant(), clock.instant()), new CheckpointAck(0, "receipt-expired")));
        assertForbidden(() -> feed.readCheckpoint(
                scope(Operation.FEED_READ, clock.instant(), clock.instant().plusSeconds(60))));

        assertThat(policy.observations()).isEmpty();
        assertThat(store.readyCalls()).isZero();
        assertThat(store.operations()).isEmpty();
        assertThat(store.acknowledgeCalls()).isZero();
    }

    @Test
    void policyDenyBlocksFeedAndAckBeforeStoreAccessOrCheckpointMutation() {
        MutableClock clock = new MutableClock(START);
        List<String> trace = new ArrayList<>();
        RecordingStore store = new RecordingStore(trace);
        RecordingPolicy policy = new RecordingPolicy(trace);
        policy.authorizationStatus = AuthorizationStatus.DENY;
        MediaNativeLifecycleFeedService feed = readyFeed(store, policy, clock);

        assertForbidden(() -> feed.pull(
                scope(Operation.FEED_READ, clock.instant(), clock.instant().plusSeconds(60)), 10, ""));
        assertForbidden(() -> feed.acknowledge(
                scope(Operation.CHECKPOINT_ACK, clock.instant(), clock.instant().plusSeconds(60)),
                new CheckpointAck(0, "receipt-denied")));

        assertThat(policy.observations()).containsExactly(
                new PolicyObservation(Operation.FEED_READ, GROUP),
                new PolicyObservation(Operation.CHECKPOINT_ACK, GROUP));
        assertThat(store.readyCalls()).isZero();
        assertThat(store.operations()).isEmpty();
        assertThat(store.acknowledgeCalls()).isZero();
    }

    @Test
    void policyEvaluationThatOutlivesMembershipCannotAdvanceCheckpoint() {
        MutableClock clock = new MutableClock(START);
        List<String> trace = new ArrayList<>();
        RecordingStore store = new RecordingStore(trace);
        RecordingPolicy policy = new RecordingPolicy(trace);
        policy.afterAuthorize = () -> clock.advanceSeconds(6);
        MediaNativeLifecycleFeedService feed = readyFeed(store, policy, clock);

        assertUnavailable(() -> feed.acknowledge(scope(Operation.CHECKPOINT_ACK,
                clock.instant(), clock.instant().plusSeconds(5)), new CheckpointAck(0, "receipt-expiring")));

        assertThat(policy.observations()).containsExactly(new PolicyObservation(Operation.CHECKPOINT_ACK, GROUP));
        assertThat(store.readyCalls()).isEqualTo(1);
        assertThat(store.operations()).isEmpty();
        assertThat(store.acknowledgeCalls()).isZero();
    }

    @Test
    void policyEvaluationThatOutlivesMembershipObservationCannotAdvanceCheckpoint() {
        MutableClock clock = new MutableClock(START);
        List<String> trace = new ArrayList<>();
        RecordingStore store = new RecordingStore(trace);
        RecordingPolicy policy = new RecordingPolicy(trace);
        policy.afterAuthorize = () -> clock.advanceSeconds(31);
        MediaNativeLifecycleFeedService feed = readyFeed(store, policy, clock);

        assertUnavailable(() -> feed.acknowledge(scope(Operation.CHECKPOINT_ACK,
                clock.instant(), clock.instant().plusSeconds(60)), new CheckpointAck(0, "receipt-stale-observation")));

        assertThat(policy.observations()).containsExactly(new PolicyObservation(Operation.CHECKPOINT_ACK, GROUP));
        assertThat(store.readyCalls()).isEqualTo(1);
        assertThat(store.operations()).isEmpty();
        assertThat(store.acknowledgeCalls()).isZero();
    }

    @Test
    void workspaceAuthorizationReadinessLossAfterAllowCannotAdvanceCheckpoint() {
        MutableClock clock = new MutableClock(START);
        List<String> trace = new ArrayList<>();
        RecordingStore store = new RecordingStore(trace);
        RecordingPolicy policy = new RecordingPolicy(trace);
        policy.afterAuthorize = () -> policy.workspaceReady = false;
        MediaNativeLifecycleFeedService feed = readyFeed(store, policy, clock);

        assertUnavailable(() -> feed.acknowledge(scope(Operation.CHECKPOINT_ACK,
                clock.instant(), clock.instant().plusSeconds(60)), new CheckpointAck(0, "receipt-policy-loss")));

        assertThat(policy.observations()).containsExactly(new PolicyObservation(Operation.CHECKPOINT_ACK, GROUP));
        assertThat(store.readyCalls()).isEqualTo(1);
        assertThat(store.operations()).isEmpty();
        assertThat(store.acknowledgeCalls()).isZero();
    }

    @Test
    void completedStoreReadsAreNotDisclosedAfterMembershipCurrentnessExpires() {
        MutableClock clock = new MutableClock(START);
        List<String> trace = new ArrayList<>();
        RecordingStore store = new RecordingStore(trace);
        RecordingPolicy policy = new RecordingPolicy(trace);
        MediaNativeLifecycleFeedService feed = readyFeed(store, policy, clock);
        store.afterRead = () -> clock.advanceSeconds(6);

        assertUnavailable(() -> feed.pull(scope(Operation.FEED_READ,
                clock.instant(), clock.instant().plusSeconds(5)), 10, ""));

        clock.reset(START);
        assertUnavailable(() -> feed.readCheckpoint(scope(Operation.CHECKPOINT_READ,
                clock.instant(), clock.instant().plusSeconds(5))));

        clock.reset(START);
        assertUnavailable(() -> feed.readTerminalJob(scope(Operation.TERMINAL_JOB_READBACK,
                clock.instant(), clock.instant().plusSeconds(5)), "r1_" + "a".repeat(64)));

        assertThat(store.operations()).contains("pull:10:", "readCheckpoint");
        assertThat(store.operations()).anySatisfy(operation ->
                assertThat(operation).startsWith("readTerminalJob:"));
    }

    private static MediaNativeLifecycleFeedService readyFeed(
            RecordingStore store, RecordingPolicy policy, Clock clock) {
        MediaNativeLifecycleFeedService feed = new MediaNativeLifecycleFeedService(store, policy, clock);
        feed.configureWorkspaceAuthorization(true);
        return feed;
    }

    private static Scope scope(Operation operation, Instant checkedAt, Instant expiresAt) {
        AuthenticatedPrincipal principal = new AuthenticatedPrincipal(
                "tenant-a", "principal-a", START, AssuranceSource.OIDC_VERIFIED);
        return new Scope(principal, 4L, "workspace-a", operation.membershipScope(), "membership-r4",
                checkedAt, expiresAt);
    }

    private static void assertUnavailable(org.assertj.core.api.ThrowableAssert.ThrowingCallable operation) {
        assertThatThrownBy(operation)
                .isInstanceOfSatisfying(FeedException.class,
                        failure -> assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));
    }

    private static void assertForbidden(org.assertj.core.api.ThrowableAssert.ThrowingCallable operation) {
        assertThatThrownBy(operation)
                .isInstanceOfSatisfying(FeedException.class,
                        failure -> assertThat(failure.failure()).isEqualTo(Failure.FORBIDDEN));
    }

    private record PolicyObservation(Operation operation, String target) { }

    private static final class RecordingPolicy implements MediaNativeLifecycleFeedContracts.Policy {
        private final List<String> trace;
        private final List<PolicyObservation> observations = new ArrayList<>();
        private boolean engineReady = true;
        private boolean workspaceReady = true;
        private AuthorizationStatus authorizationStatus = AuthorizationStatus.ALLOW;
        private Runnable afterAuthorize = () -> { };

        private RecordingPolicy(List<String> trace) {
            this.trace = trace;
        }

        @Override
        public AuthorizationDecision authorize(Operation operation, Scope scope, String target) {
            observations.add(new PolicyObservation(operation, target));
            trace.add("policy." + operation + ":" + target);
            afterAuthorize.run();
            return authorizationStatus == AuthorizationStatus.ALLOW
                    ? new AuthorizationDecision(AuthorizationStatus.ALLOW, "decision-" + operation)
                    : new AuthorizationDecision(authorizationStatus, "");
        }

        @Override public boolean ready() {
            trace.add("policy.ready");
            return engineReady;
        }

        @Override public boolean workspaceAuthorizationReady() {
            trace.add("policy.workspace-ready");
            return workspaceReady;
        }

        List<PolicyObservation> observations() { return List.copyOf(observations); }
    }

    private static final class RecordingStore implements Store {
        private final List<String> trace;
        private final List<String> operations = new ArrayList<>();
        private int readyCalls;
        private int acknowledgeCalls;
        private Runnable afterRead = () -> { };

        private RecordingStore(List<String> trace) { this.trace = trace; }

        @Override public FeedPage pull(Scope scope, int limit, String cursor) {
            trace.add("store.pull");
            operations.add("pull:" + limit + ":" + cursor);
            afterRead.run();
            return new FeedPage(List.of(), 0, "", "");
        }

        @Override public Checkpoint readCheckpoint(Scope scope) {
            trace.add("store.readCheckpoint");
            operations.add("readCheckpoint");
            afterRead.run();
            return new Checkpoint("media.lifecycle.v1", 0, 0, "");
        }

        @Override public Checkpoint acknowledge(Scope scope, CheckpointAck ack) {
            trace.add("store.acknowledge");
            operations.add("acknowledge:" + ack.expectedVersion() + ":" + ack.deliveryReceipt());
            acknowledgeCalls++;
            return new Checkpoint("media.lifecycle.v1", 1, 1, "cursor-1");
        }

        @Override public String resolveTerminalJobPolicyTarget(Scope scope, String aggregateRef) {
            trace.add("store.resolveTerminalJobPolicyTarget");
            operations.add("resolve:" + aggregateRef);
            return "job-1";
        }

        @Override public JobReadback readTerminalJob(Scope scope, String aggregateRef, String canonicalJobId) {
            trace.add("store.readTerminalJob");
            operations.add("readTerminalJob:" + aggregateRef + ":" + canonicalJobId);
            afterRead.run();
            return new JobReadback(aggregateRef, "COMPLETED", 1, true);
        }

        @Override public boolean ready() {
            trace.add("store.ready");
            readyCalls++;
            return true;
        }

        List<String> operations() { return List.copyOf(operations); }
        int readyCalls() { return readyCalls; }
        int acknowledgeCalls() { return acknowledgeCalls; }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        private MutableClock(Instant initial) { current = new AtomicReference<>(initial); }
        private void advanceSeconds(long seconds) { current.updateAndGet(value -> value.plusSeconds(seconds)); }
        private void reset(Instant instant) { current.set(instant); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return current.get(); }
    }
}
