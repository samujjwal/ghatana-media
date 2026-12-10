package com.ghatana.audio.video.infrastructure.messaging;

import com.ghatana.media.runtime.HmacMediaLifecycleIdentifierRedactor;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleIdentifierRedactor;
import com.ghatana.media.runtime.MediaLifecycleProjection.LogicalJobStatus;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaPublicLifecycleEvent;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.ghatana.messaging.EventEnvelope;
import com.ghatana.messaging.SimpleEventId;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaLifecycleEventConsumerTest {
    private static final MediaLifecycleIdentifierRedactor REDACTOR =
            new HmacMediaLifecycleIdentifierRedactor(new byte[32]);

    @Test
    void consumerAppliesOnlyAuthorizedNewerEventsAndTreatsReplayAndOutOfOrderAsNoEffect() {
        var store = new MemoryProjection();
        var consumer = consumer(true, store, LogicalJobStatus.RUNNING);
        var accepted = envelope(event("media.job.accepted", 2));
        var applied = consumeScoped(consumer, "consumer-a", accepted);
        assertThat(applied.disposition()).isEqualTo(MediaLifecycleEventConsumer.ProjectionDisposition.APPLIED);
        assertThat(applied.appendFinality()).isEqualTo(MediaPublicLifecycleEvent.AppendFinality.NON_FINAL_APPEND);
        assertThat(applied.terminalReadbackRequired()).isFalse();
        assertThat(consumeScoped(consumer, "consumer-a", accepted).disposition())
                .isEqualTo(MediaLifecycleEventConsumer.ProjectionDisposition.DUPLICATE);
        assertThat(consumeScoped(consumer, "consumer-a", envelope(event("media.job.cancel_requested", 1))).disposition())
                .isEqualTo(MediaLifecycleEventConsumer.ProjectionDisposition.OUT_OF_ORDER);
        assertThat(store.scopedApplied).hasSize(1);
    }

    @Test
    void workspaceProjectionRequiresDistinctCurrentEffectAuthorityAndRevalidatesAfterCommit() {
        var event = event("media.job.accepted", 1);
        var message = envelope(event);
        var store = new MemoryProjection();
        int[] authorityChecks = {0};
        var authorization = new MediaLifecycleEventConsumer.Authorization() {
            @Override public boolean mayObserve(String principal, String tenant, String eventPrincipal) { return false; }
            @Override public boolean mayApplyProjection(
                    Scope scope, String subscriptionId, MediaPublicLifecycleEvent candidate) {
                authorityChecks[0]++;
                return scope.workspaceId().equals("workspace-a")
                        && subscriptionId.equals("media.lifecycle.v1")
                        && scope.operationScope().equals(MediaLifecycleEventConsumer.PROJECTION_EFFECT_SCOPE)
                        && candidate.eventRef().equals(event.eventRef())
                        && authorityChecks[0] == 1;
            }
            @Override public boolean mayReadTerminalJob(String principal, String tenant, String jobRef) { return false; }
        };
        var consumer = new MediaLifecycleEventConsumer(REDACTOR, authorization, store,
                (principal, tenant, jobRef) -> Optional.empty());

        assertThatThrownBy(() -> consumer.consume(projectionScope(
                "consumer-a", "tenant-private", "workspace-a",
                MediaLifecycleEventConsumer.PROJECTION_EFFECT_SCOPE, Instant.now().minusSeconds(31)), "media.lifecycle.v1", message))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.UNAVAILABLE);
        assertThat(store.scopedApplied).isEmpty();

        // The first current decision permits the durable effect; revocation at post-commit
        // revalidation returns without authorizing the caller to ACK the delivery.
        assertThatThrownBy(() -> consumer.consume(projectionScope(
                "consumer-a", "tenant-private", "workspace-a",
                MediaLifecycleEventConsumer.PROJECTION_EFFECT_SCOPE, Instant.now()), "media.lifecycle.v1", message))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.FORBIDDEN);
        assertThat(authorityChecks[0]).isEqualTo(2);
        assertThat(store.scopedApplied).hasSize(1);
    }

    @Test
    void contextlessPostgresqlStyleProjectionStoreCannotBeUsedAsSubscriberEffect() {
        MediaLifecycleEventConsumer.ProjectionStore store = new MemoryProjection() {
            @Override
            public synchronized MediaLifecycleEventConsumer.ProjectionDisposition apply(
                    String tenant, String aggregateType, String aggregateRef, long aggregateVersion,
                    String eventRef, String payloadFingerprint) {
                throw new MediaLifecycleEventConsumer.WorkspaceScopedReplayUnsupportedException();
            }
        };
        var consumer = new MediaLifecycleEventConsumer(REDACTOR, allowAll(), store,
                (principal, tenant, jobRef) -> Optional.empty());
        assertThatThrownBy(() -> consumer.consume("consumer-a", envelope(event("media.job.accepted", 1))))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.UNAVAILABLE);
    }

    @Test
    void feedReadOrAckScopeCannotAuthorizeProjectionEffect() {
        var event = event("media.job.accepted", 1);
        var store = new MemoryProjection();
        int[] authorizationCalls = {0};
        var consumer = new MediaLifecycleEventConsumer(REDACTOR, new MediaLifecycleEventConsumer.Authorization() {
            @Override public boolean mayObserve(String principal, String tenant, String eventPrincipal) { return false; }
            @Override public boolean mayApplyProjection(
                    Scope scope, String subscriptionId, MediaPublicLifecycleEvent candidate) {
                authorizationCalls[0]++;
                return true;
            }
            @Override public boolean mayReadTerminalJob(String principal, String tenant, String jobRef) { return false; }
        }, store, (principal, tenant, jobRef) -> Optional.empty());

        for (String scopeName : List.of(
                com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation.FEED_READ.membershipScope(),
                com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation.CHECKPOINT_ACK.membershipScope())) {
            assertThatThrownBy(() -> consumer.consume(projectionScope(
                    "consumer-a", "tenant-private", "workspace-a", scopeName, Instant.now()),
                    "media.lifecycle.v1", envelope(event)))
                    .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                    .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                    .isEqualTo(MediaLifecycleEventConsumer.Failure.FORBIDDEN);
        }
        assertThat(authorizationCalls[0]).isZero();
        assertThat(store.scopedApplied).isEmpty();
    }

    @Test
    void authorizationFailureDoesNotAdvanceProjectionAndMalformedAbiIsRejected() {
        var store = new MemoryProjection();
        var denied = consumer(false, store, LogicalJobStatus.COMPLETED);
        assertThatThrownBy(() -> denied.consume("consumer-a", envelope(event("media.job.accepted", 1))))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.FORBIDDEN);
        assertThat(store.applied).isEmpty();

        var wrongSchema = envelope(event("media.job.accepted", 1), "2.0.0");
        assertThatThrownBy(() -> consumer(true, store, LogicalJobStatus.COMPLETED).consume("consumer-a", wrongSchema))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.INVALID_ABI);

        var wrongSchemaUri = envelope(event("media.job.accepted", 1), MediaPublicLifecycleEvent.SCHEMA_VERSION,
                "urn:ghatana:media-lifecycle-public:v1");
        assertThatThrownBy(() -> consumer(true, store, LogicalJobStatus.COMPLETED)
                .consume("consumer-a", wrongSchemaUri))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.INVALID_ABI);

        var validEvent = event("media.job.accepted", 1);
        var wrongTenant = new EventEnvelope<>(SimpleEventId.of(validEvent.eventRef()), validEvent.toPayload(),
                validEvent.occurredAt().toEpochMilli(), MediaLifecycleEventConsumer.TOPIC,
                validEvent.eventType().wireName(), MediaPublicLifecycleEvent.SCHEMA_VERSION,
                "media-runtime", "tenant-other", validEvent.correlationRef(),
                MediaLifecycleEventConsumer.SCHEMA_URI, validEvent.aggregateRef(), validEvent.eventRef(),
                Map.of(), "application/json");
        assertThatThrownBy(() -> consumer(true, store, LogicalJobStatus.COMPLETED).consume("consumer-a", wrongTenant))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.INVALID_ABI);

        var wrongContentType = new EventEnvelope<>(SimpleEventId.of(validEvent.eventRef()), validEvent.toPayload(),
                validEvent.occurredAt().toEpochMilli(), MediaLifecycleEventConsumer.TOPIC,
                validEvent.eventType().wireName(), MediaPublicLifecycleEvent.SCHEMA_VERSION,
                "media-runtime", "tenant-private", validEvent.correlationRef(),
                MediaLifecycleEventConsumer.SCHEMA_URI, validEvent.aggregateRef(), validEvent.eventRef(),
                Map.of(), "text/plain");
        assertThatThrownBy(() -> consumer(true, store, LogicalJobStatus.COMPLETED).consume("consumer-a", wrongContentType))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.INVALID_ABI);
        assertThat(store.applied).isEmpty();
    }

    @Test
    void legacyV011SharedEnvelopeIsRejectedByPublicV1ConsumerBeforeEffects() {
        int[] authorizationCalls = {0};
        int[] projectionCalls = {0};
        var store = new MemoryProjection() {
            @Override
            public synchronized MediaLifecycleEventConsumer.ProjectionDisposition apply(
                    Scope scope, String subscriptionId, String aggregateType, String aggregateRef,
                    long aggregateVersion, String eventRef, String payloadFingerprint) {
                projectionCalls[0]++;
                return super.apply(scope, subscriptionId, aggregateType, aggregateRef,
                        aggregateVersion, eventRef, payloadFingerprint);
            }
        };
        var consumer = new MediaLifecycleEventConsumer(REDACTOR, new MediaLifecycleEventConsumer.Authorization() {
            @Override public boolean mayObserve(String principal, String tenant, String eventPrincipal) {
                authorizationCalls[0]++;
                return true;
            }
            @Override public boolean mayApplyProjection(
                    Scope scope, String subscriptionId, MediaPublicLifecycleEvent event) {
                authorizationCalls[0]++;
                return true;
            }
            @Override public boolean mayReadTerminalJob(String principal, String tenant, String jobRef) {
                authorizationCalls[0]++;
                return true;
            }
        }, store, (principal, tenant, jobRef) -> {
            authorizationCalls[0]++;
            return Optional.empty();
        });

        // V011 Shared publication carries its legacy event name and generic payload;
        // subjectId is only the transport partition key, not a public-v1 aggregate or principal.
        var legacyV011 = new EventEnvelope<>(SimpleEventId.of("legacy-v011-event"),
                Map.of("state", "ACCEPTED"), Instant.parse("2026-11-05T12:00:00Z").toEpochMilli(),
                MediaLifecycleEventConsumer.TOPIC, "MEDIA_JOB_ACCEPTED", MediaPublicLifecycleEvent.SCHEMA_VERSION,
                "media-runtime", "tenant-private", "correlation-private", MediaPublicLifecycleEvent.SCHEMA_URI,
                "job-private", "legacy-v011-event", Map.of(), "application/json");

        assertThatThrownBy(() -> consumer.consume(projectionScope(
                "consumer-a", "tenant-private", "workspace-a",
                MediaLifecycleEventConsumer.PROJECTION_EFFECT_SCOPE, Instant.now()),
                "media.lifecycle.v1", legacyV011))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.INVALID_ABI);
        assertThat(authorizationCalls[0]).isZero();
        assertThat(projectionCalls[0]).isZero();
    }

    @Test
    void invalidConsumerIdentityIsTypedAndHasNoAuthorizationProjectionOrReadbackEffect() {
        int[] calls = {0};
        var consumer = new MediaLifecycleEventConsumer(REDACTOR, new MediaLifecycleEventConsumer.Authorization() {
            @Override public boolean mayObserve(String principal, String tenant, String eventPrincipal) {
                calls[0]++;
                return true;
            }
            @Override public boolean mayReadTerminalJob(String principal, String tenant, String jobRef) {
                calls[0]++;
                return true;
            }
        }, new MemoryProjection(), (principal, tenant, jobRef) -> {
            calls[0]++;
            return Optional.empty();
        });

        for (String invalidPrincipal : java.util.List.of(
                "", "consumer-a".repeat(100), " consumer-a", "consumer-a ",
                "\u00a0consumer-a", "consumer-a\u2003", "\u2003")) {
            assertThatThrownBy(() -> consumer.consume(invalidPrincipal, envelope(event("media.job.accepted", 1))))
                    .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                    .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                    .isEqualTo(MediaLifecycleEventConsumer.Failure.FORBIDDEN);
            assertThatThrownBy(() -> consumer.readTerminalJob(invalidPrincipal, "tenant-private", "job-private"))
                    .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                    .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                    .isEqualTo(MediaLifecycleEventConsumer.Failure.FORBIDDEN);
        }
        assertThat(calls[0]).isZero();
    }

    @Test
    void identicalEventAliasIsDeduplicatedWithinTenantButDoesNotCrossTenantBoundary() {
        var store = new MemoryProjection();
        var consumer = consumer(true, store, LogicalJobStatus.RUNNING);
        var original = event("media.job.accepted", 1);
        assertThat(consumeScoped(consumer, "consumer-a", envelope(original)).disposition())
                .isEqualTo(MediaLifecycleEventConsumer.ProjectionDisposition.APPLIED);

        var secondTenant = new MediaPublicLifecycleEvent(original.schemaVersion(), original.eventRef(),
                original.eventType(), REDACTOR.redact("tenant", "tenant-other"), original.principalRef(),
                original.correlationRef(), original.causationRef(), original.aggregateType(),
                original.aggregateRef(), original.aggregateVersion(), original.classification(),
                original.occurredAt(), original.appendFinality(), original.terminalReadbackRequired());
        assertThat(consumeScoped(consumer, "consumer-a", envelopeForTenant(secondTenant, "tenant-other")).disposition())
                .isEqualTo(MediaLifecycleEventConsumer.ProjectionDisposition.APPLIED);
        assertThat(store.scopedApplied).hasSize(2);
    }

    @Test
    void eventIdentityReusedWithDifferentPayloadIsRejectedBeforeProjection() {
        var store = new MemoryProjection();
        var consumer = consumer(true, store, LogicalJobStatus.RUNNING);
        var original = event("media.job.accepted", 1);
        var alteredPayload = new MediaPublicLifecycleEvent(original.schemaVersion(), original.eventRef(),
                original.eventType(), original.tenantRef(), original.principalRef(), original.correlationRef(),
                original.causationRef(), original.aggregateType(), original.aggregateRef(),
                original.aggregateVersion(), "INTERNAL", original.occurredAt(), original.appendFinality(),
                original.terminalReadbackRequired());

        assertThat(consumeScoped(consumer, "consumer-a", envelope(original)).disposition())
                .isEqualTo(MediaLifecycleEventConsumer.ProjectionDisposition.APPLIED);
        assertThatThrownBy(() -> consumeScoped(consumer, "consumer-a", envelope(alteredPayload)))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.CONFLICTING_REPLAY);
        assertThat(store.scopedApplied).hasSize(1);
    }

    @Test
    void legacyProjectionStoreRemainsSourceCompatibleButFailsClosedWithoutFingerprintSupport() {
        int[] legacyEffects = {0};
        MediaLifecycleEventConsumer.ProjectionStore legacyStore = (tenant, type, ref, version, eventRef) -> {
            legacyEffects[0]++;
            return MediaLifecycleEventConsumer.ProjectionDisposition.APPLIED;
        };
        var consumer = new MediaLifecycleEventConsumer(REDACTOR, allowAll(), legacyStore,
                (principal, tenant, jobRef) -> Optional.empty());

        assertThatThrownBy(() -> consumer.consume("consumer-a", envelope(event("media.job.accepted", 1))))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.UNAVAILABLE);
        assertThat(legacyEffects[0]).isZero();
    }

    @Test
    void envelopeCorrelationAndAggregateReferencesMustMatchPayloadBeforeProjection() {
        var store = new MemoryProjection();
        var consumer = consumer(true, store, LogicalJobStatus.RUNNING);
        var event = event("media.job.accepted", 1);

        var wrongCorrelation = new EventEnvelope<>(SimpleEventId.of(event.eventRef()), event.toPayload(),
                event.occurredAt().toEpochMilli(), MediaLifecycleEventConsumer.TOPIC,
                event.eventType().wireName(), MediaPublicLifecycleEvent.SCHEMA_VERSION,
                "media-runtime", "tenant-private", "correlation-other", MediaPublicLifecycleEvent.SCHEMA_URI,
                event.aggregateRef(), event.eventRef(), Map.of(), "application/json");
        var wrongAggregate = new EventEnvelope<>(SimpleEventId.of(event.eventRef()), event.toPayload(),
                event.occurredAt().toEpochMilli(), MediaLifecycleEventConsumer.TOPIC,
                event.eventType().wireName(), MediaPublicLifecycleEvent.SCHEMA_VERSION,
                "media-runtime", "tenant-private", event.correlationRef(), MediaPublicLifecycleEvent.SCHEMA_URI,
                "aggregate-other", event.eventRef(), Map.of(), "application/json");
        var missingCorrelation = new EventEnvelope<>(SimpleEventId.of(event.eventRef()), event.toPayload(),
                event.occurredAt().toEpochMilli(), MediaLifecycleEventConsumer.TOPIC,
                event.eventType().wireName(), MediaPublicLifecycleEvent.SCHEMA_VERSION,
                "media-runtime", "tenant-private", null, MediaPublicLifecycleEvent.SCHEMA_URI,
                event.aggregateRef(), event.eventRef(), Map.of(), "application/json");
        var missingAggregate = new EventEnvelope<>(SimpleEventId.of(event.eventRef()), event.toPayload(),
                event.occurredAt().toEpochMilli(), MediaLifecycleEventConsumer.TOPIC,
                event.eventType().wireName(), MediaPublicLifecycleEvent.SCHEMA_VERSION,
                "media-runtime", "tenant-private", event.correlationRef(), MediaPublicLifecycleEvent.SCHEMA_URI,
                null, event.eventRef(), Map.of(), "application/json");

        for (var invalidEnvelope : java.util.List.of(
                wrongCorrelation, wrongAggregate, missingCorrelation, missingAggregate)) {
            assertThatThrownBy(() -> consumer.consume("consumer-a", invalidEnvelope))
                    .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                    .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                    .isEqualTo(MediaLifecycleEventConsumer.Failure.INVALID_ABI);
        }
        assertThat(store.applied).isEmpty();
    }

    @Test
    void envelopeOccurrenceTimestampMustMatchPayloadBeforeProjection() {
        var store = new MemoryProjection();
        var consumer = consumer(true, store, LogicalJobStatus.RUNNING);
        var event = event("media.job.accepted", 1);
        var mismatchedTimestamp = new EventEnvelope<>(SimpleEventId.of(event.eventRef()), event.toPayload(),
                event.occurredAt().toEpochMilli() + 1, MediaLifecycleEventConsumer.TOPIC,
                event.eventType().wireName(), MediaPublicLifecycleEvent.SCHEMA_VERSION,
                "media-runtime", "tenant-private", event.correlationRef(), MediaPublicLifecycleEvent.SCHEMA_URI,
                event.aggregateRef(), event.eventRef(), Map.of(), "application/json");

        assertThatThrownBy(() -> consumer.consume("consumer-a", mismatchedTimestamp))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.INVALID_ABI);
        assertThat(store.applied).isEmpty();
    }

    @Test
    void invalidTenantRedactionAndUnavailableRedactionReturnTypedFailuresBeforeAuthorizationOrProjection() {
        var store = new MemoryProjection();
        var authorizationCalls = new java.util.concurrent.atomic.AtomicInteger();
        var authorization = new MediaLifecycleEventConsumer.Authorization() {
            @Override public boolean mayObserve(String principal, String tenant, String eventPrincipal) {
                authorizationCalls.incrementAndGet();
                return true;
            }
            @Override public boolean mayReadTerminalJob(String principal, String tenant, String jobRef) {
                return true;
            }
        };
        var event = event("media.job.accepted", 1);
        var invalidTenantRedactor = new MediaLifecycleEventConsumer((kind, raw) -> {
            throw new IllegalArgumentException("tenant reference is invalid");
        }, authorization, store, (principal, tenant, jobRef) -> Optional.empty());

        assertThatThrownBy(() -> invalidTenantRedactor.consume("consumer-a", envelope(event)))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.INVALID_ABI);

        var unavailableRedactor = new MediaLifecycleEventConsumer((kind, raw) -> {
            throw new IllegalStateException("redaction key unavailable");
        }, authorization, store, (principal, tenant, jobRef) -> Optional.empty());
        assertThatThrownBy(() -> unavailableRedactor.consume("consumer-a", envelope(event)))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.UNAVAILABLE);

        assertThat(authorizationCalls).hasValue(0);
        assertThat(store.applied).isEmpty();
    }

    @Test
    void concurrentConsumersMaterializeOneEventWhenProjectionStoreDeduplicatesAtomically() throws Exception {
        var store = new MemoryProjection();
        var consumer = consumer(true, store, LogicalJobStatus.RUNNING);
        var message = envelope(event("media.job.accepted", 1));
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> {
                ready.countDown();
                start.await();
                return consumeScoped(consumer, "consumer-a", message).disposition();
            });
            var second = workers.submit(() -> {
                ready.countDown();
                start.await();
                return consumeScoped(consumer, "consumer-b", message).disposition();
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(java.util.List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(MediaLifecycleEventConsumer.ProjectionDisposition.APPLIED,
                            MediaLifecycleEventConsumer.ProjectionDisposition.DUPLICATE);
        }
        assertThat(store.scopedApplied).hasSize(1);
    }

    @Test
    void terminalEventAppendRemainsNonfinalUntilSeparateAuthorizedReadback() {
        var consumer = consumer(true, new MemoryProjection(), LogicalJobStatus.RUNNING);
        var observation = consumeScoped(consumer, "consumer-a", envelope(event("media.job.completed", 4)));
        assertThat(observation.appendFinality()).isEqualTo(MediaPublicLifecycleEvent.AppendFinality.NON_FINAL_APPEND);
        assertThat(observation.terminalReadbackRequired()).isTrue();

        var notTerminal = consumer.readTerminalJob("consumer-a", "tenant-private", "job-ref");
        assertThat(notTerminal.disposition()).isEqualTo(MediaLifecycleEventConsumer.TerminalReadbackDisposition.NOT_TERMINAL);
        assertThat(notTerminal.terminalStatus()).isEqualTo(LogicalJobStatus.RUNNING);

        var confirmedConsumer = consumer(true, new MemoryProjection(), LogicalJobStatus.COMPLETED);
        var terminal = confirmedConsumer.readTerminalJob("consumer-a", "tenant-private", "job-ref");
        assertThat(terminal.disposition()).isEqualTo(MediaLifecycleEventConsumer.TerminalReadbackDisposition.TERMINAL_READBACK_CONFIRMED);
        assertThat(terminal.terminalStatus()).isEqualTo(LogicalJobStatus.COMPLETED);
    }

    @Test
    void scopedTerminalReadbackRequiresCurrentExactOperationAndPreservesUnknownState() {
        var terminalRef = event("media.job.completed", 9).aggregateRef();
        var seenScopes = new java.util.ArrayList<Scope>();
        var seenRefs = new java.util.ArrayList<String>();
        var consumer = new MediaLifecycleEventConsumer(REDACTOR, allowAll(), new MemoryProjection(),
                (principal, tenant, jobRef) -> Optional.empty(), (scope, aggregateRef) -> {
                    seenScopes.add(scope);
                    seenRefs.add(aggregateRef);
                    return Optional.of(new MediaLifecycleEventConsumer.TerminalJobSnapshot(
                            LogicalJobStatus.OUTCOME_UNKNOWN, 12));
                });
        Instant now = Instant.now();
        Scope scope = projectionScope("consumer-a", "tenant-private", "workspace-a",
                Operation.TERMINAL_JOB_READBACK.membershipScope(), now);

        var result = consumer.readTerminalJob(scope, terminalRef);

        assertThat(result.disposition())
                .isEqualTo(MediaLifecycleEventConsumer.TerminalReadbackDisposition.OUTCOME_UNKNOWN);
        assertThat(result.terminalStatus()).isEqualTo(LogicalJobStatus.OUTCOME_UNKNOWN);
        assertThat(result.version()).isEqualTo(12);
        assertThat(seenScopes).containsExactly(scope);
        assertThat(seenRefs).containsExactly(terminalRef);

        Scope wrongOperation = projectionScope("consumer-a", "tenant-private", "workspace-a",
                Operation.FEED_READ.membershipScope(), now);
        assertThat(consumer.readTerminalJob(wrongOperation, terminalRef).disposition())
                .isEqualTo(MediaLifecycleEventConsumer.TerminalReadbackDisposition.UNAVAILABLE);
        assertThat(seenScopes).hasSize(1);
    }

    @Test
    void scopedTerminalReadbackRejectsStaleMembershipBeforeCanonicalReadback() {
        var terminalRef = event("media.job.completed", 11).aggregateRef();
        var readbackCalls = new java.util.concurrent.atomic.AtomicInteger();
        var consumer = new MediaLifecycleEventConsumer(REDACTOR, allowAll(), new MemoryProjection(),
                (principal, tenant, jobRef) -> Optional.empty(), (scope, aggregateRef) -> {
                    readbackCalls.incrementAndGet();
                    return Optional.of(new MediaLifecycleEventConsumer.TerminalJobSnapshot(
                            LogicalJobStatus.COMPLETED, 13));
                });
        Instant now = Instant.now();
        Scope valid = projectionScope("consumer-a", "tenant-private", "workspace-a",
                Operation.TERMINAL_JOB_READBACK.membershipScope(), now);
        Scope stale = projectionScope("consumer-a", "tenant-private", "workspace-a",
                Operation.TERMINAL_JOB_READBACK.membershipScope(), now.minusSeconds(31));
        Scope expired = new Scope(valid.principal(), valid.identityEpoch(), valid.workspaceId(),
                valid.operationScope(), valid.membershipRevision(), now, now.minusSeconds(1));
        Scope wrongOperation = projectionScope("consumer-a", "tenant-private", "workspace-a",
                Operation.FEED_READ.membershipScope(), now);

        for (Scope invalid : List.of(stale, expired, wrongOperation)) {
            var result = consumer.readTerminalJob(invalid, terminalRef);
            assertThat(result.disposition())
                    .isEqualTo(MediaLifecycleEventConsumer.TerminalReadbackDisposition.UNAVAILABLE);
            assertThat(result.terminalStatus()).isNull();
        }
        assertThat(readbackCalls).hasValue(0);
    }

    @Test
    void scopedTerminalReadbackPreservesNonterminalAndCanonicalCompletion() {
        var terminalRef = event("media.job.completed", 10).aggregateRef();
        Instant now = Instant.now();
        Scope scope = projectionScope("consumer-a", "tenant-private", "workspace-a",
                Operation.TERMINAL_JOB_READBACK.membershipScope(), now);
        var running = new MediaLifecycleEventConsumer(REDACTOR, allowAll(), new MemoryProjection(),
                (principal, tenant, jobRef) -> Optional.empty(), (current, ref) -> Optional.of(
                        new MediaLifecycleEventConsumer.TerminalJobSnapshot(LogicalJobStatus.RUNNING, 4)));
        var completed = new MediaLifecycleEventConsumer(REDACTOR, allowAll(), new MemoryProjection(),
                (principal, tenant, jobRef) -> Optional.empty(), (current, ref) -> Optional.of(
                        new MediaLifecycleEventConsumer.TerminalJobSnapshot(LogicalJobStatus.COMPLETED, 5)));

        var pending = running.readTerminalJob(scope, terminalRef);
        var confirmed = completed.readTerminalJob(scope, terminalRef);

        assertThat(pending.disposition())
                .isEqualTo(MediaLifecycleEventConsumer.TerminalReadbackDisposition.NOT_TERMINAL);
        assertThat(pending.terminalStatus()).isEqualTo(LogicalJobStatus.RUNNING);
        assertThat(confirmed.disposition())
                .isEqualTo(MediaLifecycleEventConsumer.TerminalReadbackDisposition.TERMINAL_READBACK_CONFIRMED);
        assertThat(confirmed.terminalStatus()).isEqualTo(LogicalJobStatus.COMPLETED);
    }

    @Test
    void terminalReadbackAuthorizationIsIndependentFromEventObservationAuthorization() {
        var consumer = new MediaLifecycleEventConsumer(REDACTOR, new MediaLifecycleEventConsumer.Authorization() {
            @Override public boolean mayObserve(String principal, String tenant, String eventPrincipal) { return true; }
            @Override public boolean mayReadTerminalJob(String principal, String tenant, String jobRef) { return false; }
        }, new MemoryProjection(), (principal, tenant, jobRef) -> Optional.of(
                new MediaLifecycleEventConsumer.TerminalJobSnapshot(LogicalJobStatus.COMPLETED, 2)));
        assertThatThrownBy(() -> consumer.readTerminalJob("consumer-a", "tenant-private", "job-ref"))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.FORBIDDEN);
    }

    @Test
    void terminalReadbackRedactionFailuresAreTypedBeforeAuthorizationOrReadback() {
        var downstreamCalls = new java.util.concurrent.atomic.AtomicInteger();
        var authorization = new MediaLifecycleEventConsumer.Authorization() {
            @Override public boolean mayObserve(String principal, String tenant, String eventPrincipal) {
                downstreamCalls.incrementAndGet();
                return true;
            }
            @Override public boolean mayReadTerminalJob(String principal, String tenant, String jobRef) {
                downstreamCalls.incrementAndGet();
                return true;
            }
        };
        var readback = (MediaLifecycleEventConsumer.TerminalJobReadback) (principal, tenant, jobRef) -> {
            downstreamCalls.incrementAndGet();
            return Optional.empty();
        };

        for (var failureCase : List.of(
                new Object[] {new IllegalArgumentException("invalid internal detail"),
                        MediaLifecycleEventConsumer.Failure.FORBIDDEN},
                new Object[] {new IllegalStateException("secret key detail"),
                        MediaLifecycleEventConsumer.Failure.UNAVAILABLE})) {
            RuntimeException redactionFailure = (RuntimeException) failureCase[0];
            MediaLifecycleEventConsumer.Failure expectedFailure =
                    (MediaLifecycleEventConsumer.Failure) failureCase[1];
            var consumer = new MediaLifecycleEventConsumer((kind, raw) -> {
                if (!"aggregate".equals(kind)) throw new AssertionError("unexpected redaction purpose");
                throw redactionFailure;
            }, authorization, new MemoryProjection(), readback);

            assertThatThrownBy(() -> consumer.readTerminalJob("consumer-a", "tenant-private", "job-private"))
                    .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                    .hasMessageNotContaining("detail")
                    .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                    .isEqualTo(expectedFailure);
        }

        assertThat(downstreamCalls).hasValue(0);
    }

    @Test
    void terminalReadbackPassesOnlyTheStableRedactedAggregateReferenceToPorts() {
        String rawJobRef = "job-private";
        String expectedRedactedRef = REDACTOR.redact("aggregate", rawJobRef);
        var authorizationReference = new java.util.concurrent.atomic.AtomicReference<String>();
        var readbackReference = new java.util.concurrent.atomic.AtomicReference<String>();
        var consumer = new MediaLifecycleEventConsumer(REDACTOR, new MediaLifecycleEventConsumer.Authorization() {
            @Override public boolean mayObserve(String principal, String tenant, String eventPrincipal) { return true; }
            @Override public boolean mayReadTerminalJob(String principal, String tenant, String redactedJobRef) {
                authorizationReference.set(redactedJobRef);
                return true;
            }
        }, new MemoryProjection(), (principal, tenant, redactedJobRef) -> {
            readbackReference.set(redactedJobRef);
            return Optional.of(new MediaLifecycleEventConsumer.TerminalJobSnapshot(LogicalJobStatus.COMPLETED, 3));
        });

        var result = consumer.readTerminalJob("consumer-a", "tenant-private", rawJobRef);

        assertThat(result.disposition())
                .isEqualTo(MediaLifecycleEventConsumer.TerminalReadbackDisposition.TERMINAL_READBACK_CONFIRMED);
        assertThat(authorizationReference.get()).isEqualTo(expectedRedactedRef).isNotEqualTo(rawJobRef);
        assertThat(readbackReference.get()).isEqualTo(expectedRedactedRef).isNotEqualTo(rawJobRef);
    }

    @Test
    void authorizationUnavailableFailsBeforeProjectionAndProjectionFailureIsExplicitlyUnknown() {
        var store = new MemoryProjection();
        var unavailableAuth = new MediaLifecycleEventConsumer(REDACTOR, new MediaLifecycleEventConsumer.Authorization() {
            @Override public boolean mayObserve(String principal, String tenant, String eventPrincipal) {
                throw new IllegalStateException("authority down");
            }
            @Override public boolean mayReadTerminalJob(String principal, String tenant, String jobRef) { return true; }
        }, store, (principal, tenant, jobRef) -> Optional.empty());
        assertThatThrownBy(() -> unavailableAuth.consume("consumer-a", envelope(event("media.job.accepted", 1))))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.UNAVAILABLE);
        assertThat(store.applied).isEmpty();

        MediaLifecycleEventConsumer.ProjectionStore failingFingerprintAwareStore =
                new MediaLifecycleEventConsumer.ProjectionStore() {
                    @Override
                    public MediaLifecycleEventConsumer.ProjectionDisposition apply(String tenant, String type,
                            String ref, long version, String eventRef) {
                        throw new AssertionError("consumer must use fingerprint-aware overload");
                    }

                    @Override
                    public MediaLifecycleEventConsumer.ProjectionDisposition apply(String tenant, String type,
                            String ref, long version, String eventRef, String payloadFingerprint) {
                        throw new IllegalStateException("commit response lost");
                    }

                    @Override
                    public MediaLifecycleEventConsumer.ProjectionDisposition apply(
                            Scope scope, String subscriptionId, String type, String ref,
                            long version, String eventRef, String payloadFingerprint) {
                        throw new IllegalStateException("commit response lost");
                    }
                };
        var uncertainStore = new MediaLifecycleEventConsumer(REDACTOR, allowAll(), failingFingerprintAwareStore,
                (principal, tenant, jobRef) -> Optional.empty());
        assertThatThrownBy(() -> consumeScoped(uncertainStore, "consumer-a",
                envelope(event("media.job.accepted", 1))))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.CONSUMPTION_UNKNOWN);
    }

    @Test
    void projectionCommitWithLostResponseReplaysAsDuplicateWithoutClaimingFinality() {
        var committed = new MemoryProjection();
        boolean[] loseFirstResponse = {true};
        MediaLifecycleEventConsumer.ProjectionStore commitThenLoseResponse =
                new MediaLifecycleEventConsumer.ProjectionStore() {
                    @Override
                    public MediaLifecycleEventConsumer.ProjectionDisposition apply(String tenant, String type,
                            String ref, long version, String eventRef) {
                        throw new AssertionError("consumer must use fingerprint-aware overload");
                    }

                    @Override
                    public MediaLifecycleEventConsumer.ProjectionDisposition apply(String tenant, String aggregateType,
                            String aggregateRef, long aggregateVersion, String eventRef, String payloadFingerprint) {
                        var disposition = committed.apply(
                                tenant, aggregateType, aggregateRef, aggregateVersion, eventRef, payloadFingerprint);
                        if (loseFirstResponse[0]) {
                            loseFirstResponse[0] = false;
                            throw new IllegalStateException("projection commit response lost");
                        }
                        return disposition;
                    }

                    @Override
                    public MediaLifecycleEventConsumer.ProjectionDisposition apply(
                            Scope scope, String subscriptionId, String aggregateType, String aggregateRef,
                            long aggregateVersion, String eventRef, String payloadFingerprint) {
                        var disposition = committed.apply(scope, subscriptionId, aggregateType, aggregateRef,
                                aggregateVersion, eventRef, payloadFingerprint);
                        if (loseFirstResponse[0]) {
                            loseFirstResponse[0] = false;
                            throw new IllegalStateException("projection commit response lost");
                        }
                        return disposition;
                    }
                };
        var consumer = new MediaLifecycleEventConsumer(REDACTOR, allowAll(), commitThenLoseResponse,
                (principal, tenant, jobRef) -> Optional.empty());
        var message = envelope(event("media.job.completed", 1));

        assertThatThrownBy(() -> consumeScoped(consumer, "consumer-a", message))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                .isEqualTo(MediaLifecycleEventConsumer.Failure.CONSUMPTION_UNKNOWN);
        assertThat(committed.scopedApplied).hasSize(1);

        var replay = consumeScoped(consumer, "consumer-a", message);
        assertThat(replay.disposition()).isEqualTo(MediaLifecycleEventConsumer.ProjectionDisposition.DUPLICATE);
        assertThat(replay.appendFinality()).isEqualTo(MediaPublicLifecycleEvent.AppendFinality.NON_FINAL_APPEND);
        assertThat(replay.terminalReadbackRequired()).isTrue();
        assertThat(committed.scopedApplied).hasSize(1);
    }

    @Test
    void terminalReadbackUnavailableNeverLooksLikeConfirmedFinality() {
        var consumer = new MediaLifecycleEventConsumer(REDACTOR, allowAll(), new MemoryProjection(),
                (principal, tenant, jobRef) -> { throw new IllegalStateException("readback unavailable"); });
        var result = consumer.readTerminalJob("consumer-a", "tenant-private", "job-ref");
        assertThat(result.disposition()).isEqualTo(MediaLifecycleEventConsumer.TerminalReadbackDisposition.UNAVAILABLE);
        assertThat(result.terminalStatus()).isNull();
    }

    @Test
    void terminalReadbackRejectsNormalizedTenantOrJobIdentityBeforeAuthorizationOrReadback() {
        int[] calls = {0};
        var consumer = new MediaLifecycleEventConsumer(REDACTOR, new MediaLifecycleEventConsumer.Authorization() {
            @Override public boolean mayObserve(String principal, String tenant, String eventPrincipal) {
                calls[0]++;
                return true;
            }
            @Override public boolean mayReadTerminalJob(String principal, String tenant, String jobRef) {
                calls[0]++;
                return true;
            }
        }, new MemoryProjection(), (principal, tenant, jobRef) -> {
            calls[0]++;
            return Optional.empty();
        });

        for (var invalidIdentity : java.util.List.of(
                new String[] {" tenant-private", "job-private"},
                new String[] {"tenant-private\u2003", "job-private"},
                new String[] {"tenant-private", " job-private"},
                new String[] {"tenant-private", "job-private\u00a0"})) {
            assertThatThrownBy(() -> consumer.readTerminalJob("consumer-a", invalidIdentity[0], invalidIdentity[1]))
                    .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                    .extracting(error -> ((MediaLifecycleEventConsumer.LifecycleEventException) error).failure())
                    .isEqualTo(MediaLifecycleEventConsumer.Failure.FORBIDDEN);
        }

        assertThat(calls[0]).isZero();
    }

    private static MediaLifecycleEventConsumer consumer(boolean allowed, MemoryProjection store, LogicalJobStatus status) {
        return new MediaLifecycleEventConsumer(REDACTOR, new MediaLifecycleEventConsumer.Authorization() {
            @Override public boolean mayObserve(String principal, String tenant, String eventPrincipal) { return allowed; }
            @Override public boolean mayApplyProjection(
                    Scope scope, String subscriptionId, MediaPublicLifecycleEvent event) { return allowed; }
            @Override public boolean mayReadTerminalJob(String principal, String tenant, String jobRef) { return allowed; }
        }, store, (principal, tenant, jobRef) -> Optional.of(
                new MediaLifecycleEventConsumer.TerminalJobSnapshot(status, 5)));
    }

    private static MediaLifecycleEventConsumer.Authorization allowAll() {
        return new MediaLifecycleEventConsumer.Authorization() {
            @Override public boolean mayObserve(String principal, String tenant, String eventPrincipal) { return true; }
            @Override public boolean mayApplyProjection(
                    Scope scope, String subscriptionId, MediaPublicLifecycleEvent event) { return true; }
            @Override public boolean mayReadTerminalJob(String principal, String tenant, String jobRef) { return true; }
        };
    }

    private static MediaLifecycleEventConsumer.Observation consumeScoped(
            MediaLifecycleEventConsumer consumer, String principal, EventEnvelope<?> envelope) {
        return consumer.consume(projectionScope(principal, envelope.tenantId(), "workspace-a",
                MediaLifecycleEventConsumer.PROJECTION_EFFECT_SCOPE, Instant.now()), "media.lifecycle.v1", envelope);
    }

    private static Scope projectionScope(
            String principal, String tenant, String workspace, String operation, Instant checkedAt) {
        return new Scope(new AuthenticatedPrincipal(tenant, principal, checkedAt, AssuranceSource.OIDC_VERIFIED),
                1L, workspace, operation, "membership-revision-1", checkedAt, checkedAt.plusSeconds(3_600));
    }

    private static MediaPublicLifecycleEvent event(String type, long version) {
        return MediaPublicLifecycleEvent.fromInternal(new MediaLifecycleEvent("event-" + type + "-" + version,
                type, "tenant-private", "principal-private", "corr-private", "", "job", "job-private",
                version, "CONFIDENTIAL", Instant.parse("2026-11-05T12:00:00Z"), Map.of()), REDACTOR);
    }

    private static EventEnvelope<Map<String, Object>> envelope(MediaPublicLifecycleEvent event) {
        return envelope(event, MediaPublicLifecycleEvent.SCHEMA_VERSION);
    }

    private static EventEnvelope<Map<String, Object>> envelope(MediaPublicLifecycleEvent event, String version) {
        return envelope(event, version, MediaPublicLifecycleEvent.SCHEMA_URI);
    }

    private static EventEnvelope<Map<String, Object>> envelope(
            MediaPublicLifecycleEvent event, String version, String schemaUri) {
        return envelopeForTenant(event, "tenant-private", version, schemaUri);
    }

    private static EventEnvelope<Map<String, Object>> envelopeForTenant(MediaPublicLifecycleEvent event, String tenant) {
        return envelopeForTenant(event, tenant, MediaPublicLifecycleEvent.SCHEMA_VERSION);
    }

    private static EventEnvelope<Map<String, Object>> envelopeForTenant(
            MediaPublicLifecycleEvent event, String tenant, String version) {
        return envelopeForTenant(event, tenant, version, MediaPublicLifecycleEvent.SCHEMA_URI);
    }

    private static EventEnvelope<Map<String, Object>> envelopeForTenant(
            MediaPublicLifecycleEvent event, String tenant, String version, String schemaUri) {
        return new EventEnvelope<>(SimpleEventId.of(event.eventRef()), event.toPayload(),
                event.occurredAt().toEpochMilli(), MediaLifecycleEventConsumer.TOPIC,
                event.eventType().wireName(), version, "media-runtime", tenant,
                event.correlationRef(), schemaUri, event.aggregateRef(),
                event.eventRef(), Map.of(), "application/json");
    }

    private static class MemoryProjection implements MediaLifecycleEventConsumer.ProjectionStore {
        private final Set<String> applied = new HashSet<>();
        private final Map<String, Long> versions = new java.util.HashMap<>();
        private final Map<String, String> payloadFingerprints = new java.util.HashMap<>();
        private final Set<String> scopedApplied = new HashSet<>();
        private final Map<String, Long> scopedVersions = new java.util.HashMap<>();
        private final Map<String, String> scopedFingerprints = new java.util.HashMap<>();

        @Override
        public synchronized MediaLifecycleEventConsumer.ProjectionDisposition apply(String tenant, String aggregateType,
                String aggregateRef, long aggregateVersion, String eventRef) {
            throw new MediaLifecycleEventConsumer.FingerprintAwareReplayUnsupportedException();
        }

        @Override
        public synchronized MediaLifecycleEventConsumer.ProjectionDisposition apply(String tenant, String aggregateType,
                String aggregateRef, long aggregateVersion, String eventRef, String payloadFingerprint) {
            String key = tenant + "/" + aggregateType + "/" + aggregateRef;
            String eventKey = tenant + "/" + eventRef;
            if (applied.contains(eventKey)) {
                return payloadFingerprints.get(eventKey).equals(payloadFingerprint)
                        ? MediaLifecycleEventConsumer.ProjectionDisposition.DUPLICATE
                        : MediaLifecycleEventConsumer.ProjectionDisposition.CONFLICTING_REPLAY;
            }
            long previous = versions.getOrDefault(key, 0L);
            if (aggregateVersion <= previous) return MediaLifecycleEventConsumer.ProjectionDisposition.OUT_OF_ORDER;
            applied.add(eventKey);
            payloadFingerprints.put(eventKey, payloadFingerprint);
            versions.put(key, aggregateVersion);
            return MediaLifecycleEventConsumer.ProjectionDisposition.APPLIED;
        }

        @Override
        public synchronized MediaLifecycleEventConsumer.ProjectionDisposition apply(
                Scope scope, String subscriptionId, String aggregateType, String aggregateRef,
                long aggregateVersion, String eventRef, String payloadFingerprint) {
            String partition = scope.tenantId() + "/" + scope.workspaceId() + "/" + subscriptionId;
            String aggregateKey = partition + "/" + aggregateType + "/" + aggregateRef;
            String eventKey = partition + "/" + eventRef;
            if (scopedApplied.contains(eventKey)) {
                return scopedFingerprints.get(eventKey).equals(payloadFingerprint)
                        ? MediaLifecycleEventConsumer.ProjectionDisposition.DUPLICATE
                        : MediaLifecycleEventConsumer.ProjectionDisposition.CONFLICTING_REPLAY;
            }
            long previous = scopedVersions.getOrDefault(aggregateKey, 0L);
            if (aggregateVersion <= previous) return MediaLifecycleEventConsumer.ProjectionDisposition.OUT_OF_ORDER;
            scopedApplied.add(eventKey);
            scopedFingerprints.put(eventKey, payloadFingerprint);
            scopedVersions.put(aggregateKey, aggregateVersion);
            return MediaLifecycleEventConsumer.ProjectionDisposition.APPLIED;
        }
    }
}
