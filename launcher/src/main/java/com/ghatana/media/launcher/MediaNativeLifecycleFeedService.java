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
import com.ghatana.media.runtime.internal.MediaPolicyEngineAware;
import com.ghatana.governance.PolicyEngine;

import java.util.Map;
import java.util.ServiceConfigurationError;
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
        return compose(environment, null, "");
    }

    /** Uses the one engine instance owned by {@link MediaRuntime} for both authorization paths. */
    static MediaNativeLifecycleFeedService compose(
            Map<String, String> environment, PolicyEngine engine, String policyVersion) {
        if (engine == null || !engine.isOpen() || policyVersion == null || policyVersion.isBlank()) {
            return unavailable();
        }
        Policy policy = null;
        Store store = null;
        boolean policyOwnershipTransferred = false;
        try {
            var factories = ServiceLoader.load(MediaNativeLifecycleFeedContracts.StoreFactory.class).stream()
                    .limit(2).toList();
            var policies = ServiceLoader.load(Policy.class).stream().limit(2).toList();
            if (factories.size() != 1 || policies.size() != 1) return unavailable();

            policy = policies.getFirst().get();
            if (!(policy instanceof MediaPolicyEngineAware aware)) {
                policyOwnershipTransferred = true;
                closePolicyCandidate(policy, null);
                return unavailable();
            }
            aware.configurePolicyEngine(engine, policyVersion);
            if (!policy.ready()) {
                policyOwnershipTransferred = true;
                closePolicyCandidate(policy, null);
                return unavailable();
            }
            store = factories.getFirst().get().create(Map.copyOf(environment));
            if (store == null) {
                policyOwnershipTransferred = true;
                closePolicyCandidate(policy, null);
                return unavailable();
            }
            MediaNativeLifecycleFeedService service = new MediaNativeLifecycleFeedService(store, policy);
            policyOwnershipTransferred = true;
            return service;
        } catch (RuntimeException | ServiceConfigurationError unavailable) {
            RuntimeException cleanupFailure = unavailable instanceof RuntimeException runtimeFailure
                    ? runtimeFailure
                    : new IllegalStateException("Native lifecycle provider composition failed", unavailable);
            if (store != null) closeStoreCandidate(store, cleanupFailure);
            if (!policyOwnershipTransferred) closePolicyCandidate(policy, cleanupFailure);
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

    @Override public void close() {
        RuntimeException failure = null;
        if (store != null) {
            try { store.close(); }
            catch (RuntimeException closeFailure) { failure = closeFailure; }
        }
        failure = closePolicyCandidate(policy, failure);
        if (failure != null) throw failure;
    }

    private static RuntimeException closePolicyCandidate(Policy candidate, RuntimeException primary) {
        if (!(candidate instanceof AutoCloseable closeable)) return primary;
        try { closeable.close(); }
        catch (Exception failure) {
            if (primary == null) return new IllegalStateException("Native lifecycle policy close failed", failure);
            primary.addSuppressed(failure);
        }
        return primary;
    }

    private static void closeStoreCandidate(Store candidate, RuntimeException primary) {
        try { candidate.close(); }
        catch (RuntimeException failure) { primary.addSuppressed(failure); }
    }
}
