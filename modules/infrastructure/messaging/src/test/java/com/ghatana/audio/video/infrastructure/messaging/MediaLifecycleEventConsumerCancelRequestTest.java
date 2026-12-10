package com.ghatana.audio.video.infrastructure.messaging;

import com.ghatana.media.runtime.HmacMediaLifecycleIdentifierRedactor;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleIdentifierRedactor;
import com.ghatana.media.runtime.MediaPublicLifecycleEvent;
import com.ghatana.messaging.EventEnvelope;
import com.ghatana.messaging.SimpleEventId;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaLifecycleEventConsumerCancelRequestTest {
    private static final MediaLifecycleIdentifierRedactor REDACTOR =
            new HmacMediaLifecycleIdentifierRedactor(new byte[32]);

    @Test
    void contextlessCancelRequestCannotProjectOrTriggerTerminalReadback() {
        AtomicInteger projectionWrites = new AtomicInteger();
        AtomicInteger terminalReads = new AtomicInteger();
        var projection = new MediaLifecycleEventConsumer.ProjectionStore() {
            @Override
            public MediaLifecycleEventConsumer.ProjectionDisposition apply(String tenantId, String aggregateType,
                    String aggregateRef, long aggregateVersion, String eventRef) {
                throw new AssertionError("consumer must use fingerprint-aware projection");
            }

            @Override
            public MediaLifecycleEventConsumer.ProjectionDisposition apply(String tenantId, String aggregateType,
                    String aggregateRef, long aggregateVersion, String eventRef, String payloadFingerprint) {
                projectionWrites.incrementAndGet();
                return MediaLifecycleEventConsumer.ProjectionDisposition.APPLIED;
            }
        };
        var consumer = new MediaLifecycleEventConsumer(REDACTOR,
                new MediaLifecycleEventConsumer.Authorization() {
                    @Override
                    public boolean mayObserve(String principal, String tenant, String eventPrincipal) {
                        return true;
                    }

                    @Override
                    public boolean mayReadTerminalJob(String principal, String tenant, String jobRef) {
                        return true;
                    }
                }, projection, (principal, tenant, jobRef) -> {
                    terminalReads.incrementAndGet();
                    return Optional.empty();
                });
        var source = new MediaLifecycleEvent("event-cancel-request-1", "media.job.cancel_requested",
                "tenant-private", "principal-private", "corr-private", "request-origin", "job", "job-private",
                7, "CONFIDENTIAL", Instant.parse("2026-11-29T12:00:00Z"), Map.of());
        var event = MediaPublicLifecycleEvent.fromInternal(source, REDACTOR);
        var message = new EventEnvelope<>(SimpleEventId.of(event.eventRef()), event.toPayload(),
                event.occurredAt().toEpochMilli(), MediaLifecycleEventConsumer.TOPIC, event.eventType().wireName(),
                MediaPublicLifecycleEvent.SCHEMA_VERSION, "media-runtime", "tenant-private",
                event.correlationRef(), MediaPublicLifecycleEvent.SCHEMA_URI, event.aggregateRef(),
                event.eventRef(), Map.of(), "application/json");

        assertThatThrownBy(() -> consumer.consume("consumer-a", message))
                .isInstanceOf(MediaLifecycleEventConsumer.LifecycleEventException.class)
                .satisfies(failure -> assertThat(
                        ((MediaLifecycleEventConsumer.LifecycleEventException) failure).failure())
                        .isEqualTo(MediaLifecycleEventConsumer.Failure.UNAVAILABLE))
                .hasMessage("Workspace-scoped subscription context is required for lifecycle projection");
        assertThat(projectionWrites).hasValue(0);
        assertThat(terminalReads).hasValue(0);
    }
}
