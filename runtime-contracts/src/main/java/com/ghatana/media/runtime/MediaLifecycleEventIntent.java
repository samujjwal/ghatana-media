package com.ghatana.media.runtime;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Canonical Media-native event intent envelope persisted with its source transition. */
public record MediaLifecycleEventIntent(
        String eventId,
        String eventType,
        String eventVersion,
        String tenantId,
        String principalRef,
        String correlationId,
        String causationId,
        String aggregateType,
        String aggregateId,
        long aggregateVersion,
        Instant occurredAt,
        String dataClassification,
        Map<String, Object> payload) {
    public static final String EVENT_VERSION = "1.0.0";

    public MediaLifecycleEventIntent {
        eventId = required(eventId, "eventId", 255);
        eventType = required(eventType, "eventType", 255);
        if (!EVENT_VERSION.equals(eventVersion)) {
            throw new IllegalArgumentException("unsupported Media lifecycle event version");
        }
        tenantId = required(tenantId, "tenantId", 255);
        principalRef = optional(principalRef, "principalRef", 255);
        correlationId = optional(correlationId, "correlationId", 255);
        causationId = optional(causationId, "causationId", 255);
        aggregateType = required(aggregateType, "aggregateType", 128);
        aggregateId = required(aggregateId, "aggregateId", 255);
        if (aggregateVersion < 1) throw new IllegalArgumentException("aggregateVersion must be positive");
        occurredAt = Objects.requireNonNull(occurredAt, "occurredAt");
        dataClassification = required(dataClassification, "dataClassification", 64);
        if (!java.util.Set.of("INTERNAL", "CONFIDENTIAL", "RESTRICTED").contains(dataClassification)) {
            throw new IllegalArgumentException("dataClassification must be INTERNAL, CONFIDENTIAL, or RESTRICTED");
        }
        payload = MediaMetadataSanitizer.sanitize(payload == null ? Map.of() : payload);
    }

    /** Exact P1 envelope; absent optional identities are omitted instead of serialized as null. */
    public Map<String, Object> toPayload() {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("eventId", eventId);
        envelope.put("eventType", eventType);
        envelope.put("eventVersion", eventVersion);
        envelope.put("tenantId", tenantId);
        if (!principalRef.isEmpty()) envelope.put("principalRef", principalRef);
        if (!correlationId.isEmpty()) envelope.put("correlationId", correlationId);
        if (!causationId.isEmpty()) envelope.put("causationId", causationId);
        envelope.put("aggregateType", aggregateType);
        envelope.put("aggregateId", aggregateId);
        envelope.put("aggregateVersion", aggregateVersion);
        envelope.put("occurredAt", occurredAt.toString());
        envelope.put("dataClassification", dataClassification);
        envelope.put("payload", payload);
        return java.util.Collections.unmodifiableMap(envelope);
    }

    public MediaLifecycleEventIntent withOccurredAt(Instant timestamp) {
        return new MediaLifecycleEventIntent(eventId, eventType, eventVersion, tenantId, principalRef,
                correlationId, causationId, aggregateType, aggregateId, aggregateVersion,
                timestamp, dataClassification, payload);
    }

    private static String required(String value, String field, int maxLength) {
        if (value == null || value.isBlank() || value.length() > maxLength
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field + " must be bounded and nonblank");
        }
        return value.trim();
    }

    private static String optional(String value, String field, int maxLength) {
        if (value == null || value.isBlank()) return "";
        if (value.length() > maxLength || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field + " must be bounded");
        }
        return value.trim();
    }
}
