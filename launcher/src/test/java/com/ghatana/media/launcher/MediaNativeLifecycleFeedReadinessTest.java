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
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaNativeLifecycleFeedReadinessTest {
    @Test
    void httpHostRefreshCannotDisableConfiguredWorkloadAuthorization() {
        MediaNativeLifecycleFeedService feed = new MediaNativeLifecycleFeedService(
                new RecordingStore(), new WorkspaceAvailablePolicy());

        feed.configureWorkloadAuthorization(true);
        feed.configureWorkspaceAuthorization(true);
        feed.configureWorkspaceAuthorization(false);

        assertThat(feed.workspaceAuthorizationReady()).isTrue();
        assertThat(feed.ready()).isTrue();
    }

    @Test
    void unavailableWorkspaceAuthorizationKeepsProtectedFeedOperationsUnavailableBeforeStoreAccess() {
        RecordingStore store = new RecordingStore();
        WorkspaceUnavailablePolicy policy = new WorkspaceUnavailablePolicy();
        MediaNativeLifecycleFeedService feed = new MediaNativeLifecycleFeedService(store, policy);
        Scope scope = new Scope(new AuthenticatedPrincipal("tenant-a", "principal-a", Instant.now()));

        assertThat(feed.storeReady()).isTrue();
        assertThat(feed.policyEngineReady()).isTrue();
        assertThat(feed.workspaceAuthorizationReady()).isFalse();
        assertThat(feed.ready()).isFalse();

        store.resetCalls();
        assertUnavailable(() -> feed.pull(scope, 10, ""));
        assertUnavailable(() -> feed.readCheckpoint(scope));
        assertUnavailable(() -> feed.acknowledge(scope, new CheckpointAck(0, "receipt-a")));
        assertUnavailable(() -> feed.readTerminalJob(scope, "opaque-aggregate-ref"));

        assertThat(policy.authorizationCalls()).as("request policy is not invoked without workspace authority").isZero();
        assertThat(store.calls()).as("protected operations fail before touching feed storage").isZero();
    }

    private static void assertUnavailable(org.assertj.core.api.ThrowableAssert.ThrowingCallable operation) {
        assertThatThrownBy(operation)
                .isInstanceOfSatisfying(FeedException.class,
                        failure -> assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));
    }

    private static final class WorkspaceUnavailablePolicy implements MediaNativeLifecycleFeedContracts.Policy {
        private final AtomicInteger authorizationCalls = new AtomicInteger();

        @Override
        public AuthorizationDecision authorize(Operation operation, Scope scope, String targetScope) {
            authorizationCalls.incrementAndGet();
            if (!workspaceAuthorizationReady()) {
                return new AuthorizationDecision(AuthorizationStatus.UNAVAILABLE, "");
            }
            throw new AssertionError("this fixture has no workspace authorization capability");
        }

        @Override public boolean ready() { return true; }
        @Override public boolean workspaceAuthorizationReady() { return false; }
        int authorizationCalls() { return authorizationCalls.get(); }
    }

    private static final class WorkspaceAvailablePolicy implements MediaNativeLifecycleFeedContracts.Policy {
        @Override public AuthorizationDecision authorize(Operation operation, Scope scope, String targetScope) {
            return new AuthorizationDecision(AuthorizationStatus.ALLOW, "policy-decision-a");
        }
        @Override public boolean ready() { return true; }
        @Override public boolean workspaceAuthorizationReady() { return true; }
    }

    private static final class RecordingStore implements Store {
        private final AtomicInteger calls = new AtomicInteger();

        @Override public FeedPage pull(Scope scope, int limit, String cursor) {
            return unexpectedStoreCall();
        }

        @Override public Checkpoint readCheckpoint(Scope scope) {
            return unexpectedStoreCall();
        }

        @Override public Checkpoint acknowledge(Scope scope, CheckpointAck ack) {
            return unexpectedStoreCall();
        }

        @Override public String resolveTerminalJobPolicyTarget(Scope scope, String aggregateRef) {
            return unexpectedStoreCall();
        }

        @Override public JobReadback readTerminalJob(Scope scope, String aggregateRef, String canonicalJobId) {
            return unexpectedStoreCall();
        }

        @Override public boolean ready() {
            calls.incrementAndGet();
            return true;
        }

        private <T> T unexpectedStoreCall() {
            calls.incrementAndGet();
            throw new AssertionError("protected native lifecycle store operation was invoked");
        }

        int calls() { return calls.get(); }
        void resetCalls() { calls.set(0); }
    }
}
