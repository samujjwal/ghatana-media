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
import com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleEventConsumer;
import com.ghatana.media.runtime.internal.MediaPolicyEngineAware;
import com.ghatana.governance.PolicyEngine;

import java.time.Clock;
import java.util.Map;
import java.util.Set;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;

/** Request-scoped PXD-261 authorization in front of the durable local feed. */
final class MediaNativeLifecycleFeedService implements AutoCloseable {
    private static final String GROUP = "media.lifecycle.v1";
    private static final Set<String> TERMINAL_JOB_STATES = Set.of("COMPLETED", "FAILED", "CANCELLED");
    private static final Set<String> READABLE_JOB_STATES = Set.of(
            "ACCEPTED", "RUNNING", "OUTCOME_UNKNOWN", "COMPLETED", "FAILED", "CANCELLED");
    private final Store store;
    private final Policy policy;
    private final Clock clock;
    private volatile boolean hostWorkspaceAuthorizationConfigured;
    private volatile boolean workloadWorkspaceAuthorizationConfigured;
    private volatile MediaNativeLifecycleSubscriberService subscriber =
            MediaNativeLifecycleSubscriberService.unavailable();

    MediaNativeLifecycleFeedService(Store store, Policy policy) {
        this(store, policy, Clock.systemUTC());
    }

    MediaNativeLifecycleFeedService(Store store, Policy policy, Clock clock) {
        this.store = java.util.Objects.requireNonNull(store, "store");
        this.policy = java.util.Objects.requireNonNull(policy, "policy");
        this.clock = java.util.Objects.requireNonNull(clock, "clock");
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
            service.configureSubscriber(MediaNativeLifecycleSubscriberService.compose(environment, service));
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
        revalidate(Operation.FEED_READ, scope);
        FeedPage page = store.pull(scope, limit, cursor);
        // The query and record serialization can outlive the request's Shared membership evidence.
        // Do not let the caller disclose the payload after that bounded currentness window.
        revalidate(Operation.FEED_READ, scope);
        return new Authorized<>(page, authority);
    }

    Authorized<Checkpoint> readCheckpoint(Scope scope) {
        String authority = authorize(Operation.CHECKPOINT_READ, scope, GROUP);
        ensureStoreReady();
        revalidate(Operation.CHECKPOINT_READ, scope);
        Checkpoint checkpoint = store.readCheckpoint(scope);
        revalidate(Operation.CHECKPOINT_READ, scope);
        return new Authorized<>(checkpoint, authority);
    }

    Authorized<Checkpoint> acknowledge(Scope scope, CheckpointAck ack) {
        String authority = authorize(Operation.CHECKPOINT_ACK, scope, GROUP);
        ensureStoreReady();
        revalidate(Operation.CHECKPOINT_ACK, scope);
        Checkpoint checkpoint = store.acknowledge(scope, ack);
        revalidate(Operation.CHECKPOINT_ACK, scope);
        return new Authorized<>(checkpoint, authority);
    }

    Authorized<JobReadback> readTerminalJob(Scope scope, String aggregateRef) {
        String authority = authorize(Operation.TERMINAL_JOB_READBACK, scope, aggregateRef);
        ensureStoreReady();
        revalidate(Operation.TERMINAL_JOB_READBACK, scope);
        String canonicalJobId = store.resolveTerminalJobPolicyTarget(scope, aggregateRef);
        revalidate(Operation.TERMINAL_JOB_READBACK, scope);
        JobReadback readback = store.readTerminalJob(scope, aggregateRef, canonicalJobId);
        revalidate(Operation.TERMINAL_JOB_READBACK, scope);
        if (readback == null || !aggregateRef.equals(readback.aggregateRef())) {
            throw new FeedException(Failure.NOT_FOUND, "lifecycle reference was not found for this principal");
        }
        boolean expectedTerminal = TERMINAL_JOB_STATES.contains(readback.jobState());
        if (!READABLE_JOB_STATES.contains(readback.jobState()) || readback.terminal() != expectedTerminal) {
            throw new FeedException(Failure.UNAVAILABLE, "lifecycle store returned a noncanonical job readback");
        }
        return new Authorized<>(readback, authority);
    }

    private String authorize(Operation operation, Scope scope, String target) {
        ensurePolicyAndWorkspaceAuthorizationReady();
        if (scope == null || !scope.hasWorkspaceEvidence()) {
            throw new FeedException(Failure.UNAVAILABLE, "current verified workspace membership is unavailable");
        }
        if (!operation.membershipScope().equals(scope.operationScope())) {
            throw new FeedException(Failure.FORBIDDEN, "workspace membership does not cover this exact operation");
        }
        if (!scope.hasCurrentMembership(operation, clock.instant())) {
            throw new FeedException(Failure.UNAVAILABLE, "current verified workspace membership is stale");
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

    /** Rechecks request evidence and policy readiness at the store-operation boundary after policy evaluation. */
    private void revalidate(Operation operation, Scope scope) {
        ensurePolicyAndWorkspaceAuthorizationReady();
        if (scope == null || !scope.hasWorkspaceEvidence()) {
            throw new FeedException(Failure.UNAVAILABLE, "current verified workspace membership is unavailable");
        }
        if (!operation.membershipScope().equals(scope.operationScope())) {
            throw new FeedException(Failure.FORBIDDEN, "workspace membership does not cover this exact operation");
        }
        if (!scope.hasCurrentMembership(operation, clock.instant())) {
            throw new FeedException(Failure.UNAVAILABLE, "current verified workspace membership is stale");
        }
    }

    private void ensurePolicyAndWorkspaceAuthorizationReady() {
        if (!policyEngineReady() || !workspaceAuthorizationReady()) {
            throw new FeedException(Failure.UNAVAILABLE, "authoritative Media policy is unavailable");
        }
    }

    private void ensureStoreReady() {
        if (!storeReady()) {
            throw new FeedException(Failure.UNAVAILABLE, "native Media lifecycle feed store is unavailable");
        }
    }

    boolean ready() {
        try {
            return storeReady() && policyEngineReady() && workspaceAuthorizationReady();
        }
        catch (RuntimeException unavailable) { return false; }
    }

    boolean storeReady() {
        try { return store != null && store.ready(); }
        catch (RuntimeException unavailable) { return false; }
    }

    boolean policyEngineReady() {
        try { return policy != null && policy.ready(); }
        catch (RuntimeException unavailable) { return false; }
    }

    boolean workspaceAuthorizationReady() {
        try {
            return (hostWorkspaceAuthorizationConfigured || workloadWorkspaceAuthorizationConfigured)
                    && policy != null && policy.workspaceAuthorizationReady();
        }
        catch (RuntimeException unavailable) { return false; }
    }

    MediaLifecycleEventConsumer.Authorization subscriberAuthorization() {
        return policy instanceof MediaLifecycleEventConsumer.Authorization authorization
                ? authorization : null;
    }

    MediaNativeLifecycleSubscriberService subscriber() { return subscriber; }

    private void configureSubscriber(MediaNativeLifecycleSubscriberService configured) {
        subscriber = java.util.Objects.requireNonNull(configured, "configured");
    }

    /** HTTP host readiness for request-scoped OIDC, retained workspace selection, and Shared membership. */
    void configureWorkspaceAuthorization(boolean available) {
        hostWorkspaceAuthorizationConfigured = available;
    }

    /** Workload readiness for the opt-in subscriber's exact configured workspace and Shared membership. */
    void configureWorkloadAuthorization(boolean available) {
        workloadWorkspaceAuthorizationConfigured = available;
    }

    @Override public void close() {
        RuntimeException failure = null;
        try { subscriber.close(); }
        catch (RuntimeException closeFailure) { failure = closeFailure; }
        if (store != null) {
            try { store.close(); }
            catch (RuntimeException closeFailure) {
                if (failure == null) failure = closeFailure;
                else failure.addSuppressed(closeFailure);
            }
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
