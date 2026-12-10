package com.ghatana.media.launcher;

import com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleEventConsumer;
import com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleEventConsumer.Observation;
import com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleProjectionStoreFactory;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Checkpoint;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.CheckpointAck;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Failure;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedException;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedPage;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.JobReadback;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedRecord;
import com.ghatana.media.runtime.MediaLifecycleProjection.LogicalJobStatus;
import com.ghatana.media.runtime.MediaPublicLifecycleEvent;
import com.ghatana.messaging.EventEnvelope;
import com.ghatana.messaging.SimpleEventId;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;

/** One-shot native-feed projection cycle with operation-specific current membership at each boundary. */
final class MediaNativeLifecycleSubscriberService implements AutoCloseable {
    static final String SUBSCRIPTION_ID = "media.lifecycle.v1";
    private final MediaNativeLifecycleFeedService feed;
    private final MediaLifecycleEventConsumer consumer;
    private final MediaLifecycleProjectionStoreFactory.Store projectionResources;
    private final Clock clock;

    MediaNativeLifecycleSubscriberService(
            MediaNativeLifecycleFeedService feed,
            MediaLifecycleEventConsumer consumer,
            MediaLifecycleProjectionStoreFactory.Store projectionResources,
            Clock clock) {
        this.feed = feed;
        this.consumer = consumer;
        this.projectionResources = projectionResources;
        this.clock = clock;
    }

    static MediaNativeLifecycleSubscriberService unavailable() {
        return new MediaNativeLifecycleSubscriberService(null, null, null, Clock.systemUTC());
    }

    static MediaNativeLifecycleSubscriberService compose(
            Map<String, String> environment, MediaNativeLifecycleFeedService feed) {
        if (feed == null || !feed.storeReady()) return unavailable();
        MediaLifecycleEventConsumer.Authorization authorization = feed.subscriberAuthorization();
        if (authorization == null) return unavailable();
        MediaLifecycleProjectionStoreFactory.Store resources = null;
        try {
            var factories = ServiceLoader.load(MediaLifecycleProjectionStoreFactory.class).stream()
                    .limit(2).toList();
            if (factories.size() != 1) return unavailable();
            resources = factories.getFirst().get().create(Map.copyOf(environment));
            if (resources == null || !resources.ready()) {
                closeCandidate(resources, null);
                return unavailable();
            }
            MediaLifecycleEventConsumer consumer = new MediaLifecycleEventConsumer(
                    resources.identifierRedactor(), authorization, resources,
                    (principal, tenant, jobRef) -> Optional.empty(),
                    canonicalTerminalJobReadback(feed));
            return new MediaNativeLifecycleSubscriberService(feed, consumer, resources, Clock.systemUTC());
        } catch (RuntimeException | ServiceConfigurationError unavailable) {
            closeCandidate(resources, unavailable instanceof RuntimeException runtime
                    ? runtime : new IllegalStateException("Lifecycle projection provider composition failed", unavailable));
            return unavailable();
        }
    }

    boolean ready() {
        try {
            return feed != null && feed.ready() && consumer != null
                    && projectionResources != null && projectionResources.ready();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Executes one page using fresh, operation-specific Shared scopes at every native boundary. */
    CycleResult consumeOnce(
            Scope feedReadScope,
            Scope projectionEffectScope,
            Scope checkpointAckScope,
            int limit,
            String cursor) {
        Objects.requireNonNull(feedReadScope, "feedReadScope");
        Objects.requireNonNull(projectionEffectScope, "projectionEffectScope");
        Objects.requireNonNull(checkpointAckScope, "checkpointAckScope");
        requireSameWorkspace(feedReadScope, projectionEffectScope);
        requireSameWorkspace(feedReadScope, checkpointAckScope);
        requireSameMembershipRevision(feedReadScope, projectionEffectScope);
        requireCurrent(feedReadScope, Operation.FEED_READ);
        requireCurrent(projectionEffectScope, Operation.PROJECTION_APPLY);
        requireCurrent(checkpointAckScope, Operation.CHECKPOINT_ACK);
        return consumeOnce(operation -> switch (operation) {
            case FEED_READ -> feedReadScope;
            case PROJECTION_APPLY -> projectionEffectScope;
            case CHECKPOINT_ACK -> checkpointAckScope;
            // This compatibility overload has no terminal-readback authority. The projection ACK remains
            // independent; callers that need terminal truth use the operation resolver overload.
            case TERMINAL_JOB_READBACK -> null;
            default -> throw new IllegalArgumentException("operation is outside the subscriber cycle");
        }, limit, cursor);
    }

    /** Resolves fresh operation-specific membership immediately before every native subscriber boundary. */
    CycleResult consumeOnce(ScopeResolver scopeResolver, int limit, String cursor) {
        Objects.requireNonNull(scopeResolver, "scopeResolver");
        if (feed == null || consumer == null || projectionResources == null) {
            throw unavailable("native lifecycle subscriber is unavailable");
        }
        Scope feedReadScope = resolveScope(scopeResolver, Operation.FEED_READ);
        requireCurrent(feedReadScope, Operation.FEED_READ);

        FeedPage page = feed.pull(feedReadScope, limit, cursor).value();
        if (page.records().isEmpty()) return new CycleResult(List.of(), Optional.empty(), List.of());

        List<Observation> observations = new java.util.ArrayList<>(page.records().size());
        List<TerminalReadbackObservation> terminalReadbacks = new java.util.ArrayList<>();
        for (var feedRecord : page.records()) {
            Scope projectionEffectScope = resolveScope(scopeResolver, Operation.PROJECTION_APPLY);
            requireSameWorkspace(feedReadScope, projectionEffectScope);
            requireSameMembershipRevision(feedReadScope, projectionEffectScope);
            requireCurrent(projectionEffectScope, Operation.PROJECTION_APPLY);
            Observation observation = consumer.consume(projectionEffectScope, SUBSCRIPTION_ID,
                    envelope(feedRecord.record(), feedReadScope.tenantId()));
            observations.add(observation);
            if (observation.terminalReadbackRequired()) {
                terminalReadbacks.add(readTerminalJob(scopeResolver, feedReadScope,
                        feedRecord.record().event().aggregateRef()));
            }
        }

        // Every durable projection must commit before this independently authorized ACK can advance.
        Scope checkpointAckScope = resolveScope(scopeResolver, Operation.CHECKPOINT_ACK);
        requireSameWorkspace(feedReadScope, checkpointAckScope);
        requireCurrent(checkpointAckScope, Operation.CHECKPOINT_ACK);
        Checkpoint acknowledged = feed.acknowledge(checkpointAckScope,
                new CheckpointAck(page.checkpointVersion(), page.deliveryReceipt())).value();
        return new CycleResult(observations, Optional.of(acknowledged), terminalReadbacks);
    }

    private TerminalReadbackObservation readTerminalJob(
            ScopeResolver scopeResolver, Scope feedReadScope, String aggregateRef) {
        try {
            Scope terminalReadbackScope = resolveScope(scopeResolver, Operation.TERMINAL_JOB_READBACK);
            requireSameWorkspace(feedReadScope, terminalReadbackScope);
            requireCurrent(terminalReadbackScope, Operation.TERMINAL_JOB_READBACK);
            return new TerminalReadbackObservation(aggregateRef,
                    consumer.readTerminalJob(terminalReadbackScope, aggregateRef));
        } catch (RuntimeException unavailableOrDenied) {
            var disposition = unavailableOrDenied instanceof FeedException feedFailure
                    && feedFailure.failure() == Failure.FORBIDDEN
                    ? MediaLifecycleEventConsumer.TerminalReadbackDisposition.DENIED
                    : MediaLifecycleEventConsumer.TerminalReadbackDisposition.UNAVAILABLE;
            return new TerminalReadbackObservation(aggregateRef,
                    new MediaLifecycleEventConsumer.TerminalReadbackResult(disposition, null, 0));
        }
    }

    static MediaLifecycleEventConsumer.ScopedTerminalJobReadback canonicalTerminalJobReadback(
            MediaNativeLifecycleFeedService feed) {
        Objects.requireNonNull(feed, "feed");
        return (scope, aggregateRef) -> {
            JobReadback readback = feed.readTerminalJob(scope, aggregateRef).value();
            return Optional.of(new MediaLifecycleEventConsumer.TerminalJobSnapshot(
                    logicalJobStatus(readback.jobState()), readback.aggregateVersion()));
        };
    }

    private static LogicalJobStatus logicalJobStatus(String jobState) {
        return switch (jobState) {
            case "ACCEPTED" -> LogicalJobStatus.QUEUED;
            case "RUNNING" -> LogicalJobStatus.RUNNING;
            case "OUTCOME_UNKNOWN" -> LogicalJobStatus.OUTCOME_UNKNOWN;
            case "COMPLETED" -> LogicalJobStatus.COMPLETED;
            case "FAILED" -> LogicalJobStatus.FAILED;
            case "CANCELLED" -> LogicalJobStatus.CANCELLED;
            default -> throw new FeedException(Failure.UNAVAILABLE,
                    "canonical lifecycle readback returned an unsupported job status");
        };
    }

    private static Scope resolveScope(ScopeResolver scopeResolver, Operation operation) {
        Scope scope = scopeResolver.resolve(operation);
        if (scope == null) throw unavailable("fresh operation-specific lifecycle subscriber membership is required");
        return scope;
    }

    private void requireCurrent(Scope scope, Operation operation) {
        if (scope == null || !scope.hasCurrentMembership(operation, clock.instant())) {
            throw new FeedException(Failure.UNAVAILABLE,
                    "fresh operation-specific lifecycle subscriber membership is required");
        }
    }

    private static void requireSameWorkspace(Scope left, Scope right) {
        if (!sameIdentity(left, right)) {
            throw new FeedException(Failure.FORBIDDEN,
                    "feed, projection and acknowledgement scopes must identify the same trusted workspace");
        }
    }

    private static void requireSameMembershipRevision(Scope pageScope, Scope effectScope) {
        if (!pageScope.membershipRevision().equals(effectScope.membershipRevision())) {
            throw new FeedException(Failure.RESET_REQUIRED,
                    "workspace membership revision changed before lifecycle projection");
        }
    }

    private static boolean sameIdentity(Scope left, Scope right) {
        return left != null && right != null
                && left.principalId().equals(right.principalId())
                && left.tenantId().equals(right.tenantId())
                && left.workspaceId().equals(right.workspaceId());
    }

    @FunctionalInterface
    interface ScopeResolver {
        Scope resolve(Operation operation);
    }

    private static EventEnvelope<?> envelope(MediaNativeLifecycleFeedRecord record, String tenantId) {
        MediaPublicLifecycleEvent event = record.event();
        return new EventEnvelope<>(SimpleEventId.of(event.eventRef()), event.toPayload(),
                event.occurredAt().toEpochMilli(), MediaLifecycleEventConsumer.TOPIC,
                event.eventType().wireName(), MediaPublicLifecycleEvent.SCHEMA_VERSION,
                "media-runtime", tenantId, event.correlationRef(), MediaPublicLifecycleEvent.SCHEMA_URI,
                event.aggregateRef(), event.eventRef(), Map.of(), "application/json");
    }

    private static FeedException unavailable(String message) {
        return new FeedException(Failure.UNAVAILABLE, message);
    }

    private static void closeCandidate(
            MediaLifecycleProjectionStoreFactory.Store candidate, RuntimeException primary) {
        if (candidate == null) return;
        try { candidate.close(); }
        catch (RuntimeException closeFailure) {
            if (primary != null) primary.addSuppressed(closeFailure);
        }
    }

    @Override public void close() {
        closeCandidate(projectionResources, null);
    }

    record CycleResult(
            List<Observation> observations,
            Optional<Checkpoint> acknowledgedCheckpoint,
            List<TerminalReadbackObservation> terminalReadbacks) {
        CycleResult {
            observations = List.copyOf(observations);
            acknowledgedCheckpoint = acknowledgedCheckpoint == null ? Optional.empty() : acknowledgedCheckpoint;
            terminalReadbacks = List.copyOf(terminalReadbacks);
            if (observations.isEmpty() != acknowledgedCheckpoint.isEmpty()) {
                throw new IllegalArgumentException("a checkpoint is acknowledged exactly for non-empty pages");
            }
        }
    }

    record TerminalReadbackObservation(
            String aggregateRef,
            MediaLifecycleEventConsumer.TerminalReadbackResult result) {
        TerminalReadbackObservation {
            Objects.requireNonNull(aggregateRef, "aggregateRef");
            Objects.requireNonNull(result, "result");
        }
    }
}
