package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Authorized;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationDecision;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationStatus;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Checkpoint;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.CheckpointAck;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedException;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedPage;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Failure;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.JobReadback;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Policy;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Store;

import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

/** Request-scoped PXD-261 authorization in front of the durable local feed. */
final class MediaNativeLifecycleFeedService implements AutoCloseable {
    private static final String GROUP = "media.lifecycle.v1";
    private final Store store;
    private final Policy policy;

    MediaNativeLifecycleFeedService(Store store, Policy policy) {
        this.store = java.util.Objects.requireNonNull(store, "store");
        this.policy = java.util.Objects.requireNonNull(policy, "policy");
    }

    static MediaNativeLifecycleFeedService unavailable() {
        return new MediaNativeLifecycleFeedService(new Store() {
            @Override public FeedPage pull(Scope scope, int limit, String cursor) { throw unavailable(); }
            @Override public Checkpoint readCheckpoint(Scope scope) { throw unavailable(); }
            @Override public Checkpoint acknowledge(Scope scope, CheckpointAck ack) { throw unavailable(); }
            @Override public String resolveTerminalJobPolicyTarget(Scope scope, String ref) { throw unavailable(); }
            @Override public JobReadback readTerminalJob(Scope scope, String ref, String jobId) { throw unavailable(); }
            @Override public boolean ready() { return false; }
            private FeedException unavailable() { return new FeedException(Failure.UNAVAILABLE, "native lifecycle feed unavailable"); }
        }, new Policy() {
            @Override public AuthorizationDecision authorize(Operation op, Scope scope, String target) {
                return new AuthorizationDecision(AuthorizationStatus.UNAVAILABLE, "");
            }
            @Override public boolean ready() { return false; }
        });
    }

    static MediaNativeLifecycleFeedService compose(Map<String, String> environment) {
        List<MediaNativeLifecycleFeedContracts.StoreFactory> factories = ServiceLoader
                .load(MediaNativeLifecycleFeedContracts.StoreFactory.class).stream()
                .map(ServiceLoader.Provider::get).toList();
        List<Policy> policies = ServiceLoader.load(Policy.class).stream()
                .map(ServiceLoader.Provider::get).toList();
        if (factories.size() != 1 || policies.size() != 1) return unavailable();
        Store store = null;
        try {
            store = factories.getFirst().create(Map.copyOf(environment));
            Policy policy = policies.getFirst();
            if (store == null || policy == null) return unavailable();
            return new MediaNativeLifecycleFeedService(store, policy);
        } catch (RuntimeException unavailable) {
            if (store != null) try { store.close(); } catch (RuntimeException ignored) { }
            return unavailable();
        }
    }

    Authorized<FeedPage> pull(Scope scope, int limit, String cursor) {
        String authority = authorize(Operation.FEED_READ, scope, GROUP);
        ensureStoreReady();
        return new Authorized<>(store.pull(scope, limit, cursor), authority);
    }

    Authorized<Checkpoint> readCheckpoint(Scope scope) {
        String authority = authorize(Operation.CHECKPOINT_READ, scope, GROUP);
        ensureStoreReady();
        return new Authorized<>(store.readCheckpoint(scope), authority);
    }

    Authorized<Checkpoint> acknowledge(Scope scope, CheckpointAck ack) {
        String authority = authorize(Operation.CHECKPOINT_ACK, scope, GROUP);
        ensureStoreReady();
        return new Authorized<>(store.acknowledge(scope, ack), authority);
    }

    Authorized<JobReadback> readTerminalJob(Scope scope, String aggregateRef) {
        String authority = authorize(Operation.TERMINAL_JOB_READBACK, scope, aggregateRef);
        ensureStoreReady();
        String canonicalJobId = store.resolveTerminalJobPolicyTarget(scope, aggregateRef);
        return new Authorized<>(store.readTerminalJob(scope, aggregateRef, canonicalJobId), authority);
    }

    private String authorize(Operation operation, Scope scope, String target) {
        if (policy == null || !policy.ready()) {
            throw new FeedException(Failure.UNAVAILABLE, "authoritative Media policy is unavailable");
        }
        AuthorizationDecision decision;
        try { decision = policy.authorize(operation, scope, target); }
        catch (RuntimeException unavailable) {
            throw new FeedException(Failure.UNAVAILABLE, "authoritative Media policy is unavailable", unavailable);
        }
        if (decision == null || decision.status() == AuthorizationStatus.UNAVAILABLE) {
            throw new FeedException(Failure.UNAVAILABLE, "authoritative Media policy is unavailable");
        }
        if (decision.status() != AuthorizationStatus.ALLOW || decision.decisionId().isBlank()) {
            throw new FeedException(Failure.FORBIDDEN, "current exact Media policy ALLOW is required");
        }
        return decision.decisionId();
    }

    private void ensureStoreReady() {
        if (store == null || !store.ready()) {
            throw new FeedException(Failure.UNAVAILABLE, "native Media lifecycle feed store is unavailable");
        }
    }

    boolean ready() {
        try { return store != null && store.ready() && policy != null && policy.ready(); }
        catch (RuntimeException unavailable) { return false; }
    }

    @Override public void close() { if (store != null) store.close(); }
}
