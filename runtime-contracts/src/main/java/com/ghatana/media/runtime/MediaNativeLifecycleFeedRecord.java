package com.ghatana.media.runtime;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Additive native-feed wrapper. The nested public-v1 event envelope is unchanged. */
public record MediaNativeLifecycleFeedRecord(
        int recordVersion,
        MediaPublicLifecycleEvent event,
        Map<String, Object> data) {
    public static final int RECORD_VERSION = 1;

    public MediaNativeLifecycleFeedRecord {
        if (recordVersion != RECORD_VERSION) throw new IllegalArgumentException("unsupported native feed record version");
        Objects.requireNonNull(event, "event");
        data = Map.copyOf(Objects.requireNonNull(data, "data"));
        validateData(event, data);
    }

    /** Projects only the exact P1 payload for the event type and redacts identifiers by purpose. */
    public static MediaNativeLifecycleFeedRecord fromInternal(
            MediaLifecycleEvent source, MediaLifecycleIdentifierRedactor redactor) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(redactor, "redactor");
        MediaLifecycleEventType type = MediaLifecycleEventType.fromWireName(source.eventType());
        String aggregateType = publicAggregateType(source.aggregateType());
        String aggregateRef = alias(redactor, "aggregate", source.aggregateId());
        MediaPublicLifecycleEvent event = new MediaPublicLifecycleEvent(
                MediaPublicLifecycleEvent.SCHEMA_VERSION,
                alias(redactor, "event", source.eventId()), type,
                alias(redactor, "tenant", source.tenantId()),
                alias(redactor, "principal", source.principalId()),
                alias(redactor, "correlation", source.correlationId()),
                source.causationId().isBlank() ? "" : alias(redactor, "causation", source.causationId()),
                aggregateType, aggregateRef, source.aggregateVersion(), source.classification(),
                source.occurredAt(), MediaPublicLifecycleEvent.AppendFinality.NON_FINAL_APPEND,
                type.terminalReadbackRequired());
        Map<String, Object> data = projectData(source, type, source.attributes(), aggregateRef, redactor);
        return new MediaNativeLifecycleFeedRecord(RECORD_VERSION, event, data);
    }

    /** JSON-compatible wrapper with exactly the three v1 fields. */
    public Map<String, Object> toPayload() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("recordVersion", recordVersion);
        result.put("event", event.toPayload());
        result.put("data", data);
        return Map.copyOf(result);
    }

    private static Map<String, Object> projectData(
            MediaLifecycleEvent source, MediaLifecycleEventType type, Map<String, Object> payload,
            String aggregateRef, MediaLifecycleIdentifierRedactor redactor) {
        String aggregateId = source.aggregateId();
        Map<String, Object> data = new LinkedHashMap<>();
        switch (type) {
            case UPLOAD_STARTED -> {
                exact(payload, Set.of("uploadId", "expectedByteLength"), Set.of("declaredMediaType"));
                same(payload, "uploadId", aggregateId);
                data.put("uploadId", aggregateRef);
                data.put("expectedByteLength", boundedBytes(payload.get("expectedByteLength"), "expectedByteLength"));
                optionalString(payload, data, "declaredMediaType");
            }
            case ARTIFACT_COMPLETED -> {
                exact(payload, Set.of("artifactId", "artifactVersionId", "byteLength"), Set.of("contentDigest"));
                same(payload, "artifactId", aggregateId);
                data.put("artifactId", aggregateRef);
                String versionId = MediaRuntimeContracts.requireOpaqueArtifactVersionId(
                        string(payload, "artifactVersionId"));
                data.put("artifactVersionId", alias(redactor, "artifact-version", versionId));
                data.put("byteLength", boundedBytes(payload.get("byteLength"), "byteLength"));
                // contentDigest is intentionally not projected.
            }
            case JOB_ACCEPTED -> {
                exact(payload, Set.of("jobId", "operationRef", "admissionState"), Set.of());
                same(payload, "jobId", aggregateId);
                data.put("jobId", aggregateRef);
                String operationRef = string(payload, "operationRef");
                if (!"media.operation-slice.submit-job".equals(operationRef)) {
                    throw new IllegalArgumentException("operationRef is not a registered canonical Media operation");
                }
                data.put("operationRef", operationRef);
                if (!"ACCEPTED".equals(payload.get("admissionState"))) {
                    throw new IllegalArgumentException("admissionState must be ACCEPTED");
                }
                data.put("admissionState", "ACCEPTED");
            }
            case JOB_CANCELLED -> {
                exact(payload, Set.of("jobId", "cancellationDisposition"), Set.of("attemptId"));
                same(payload, "jobId", aggregateId);
                data.put("jobId", aggregateRef);
                if (payload.containsKey("attemptId")) {
                    data.put("attemptId", attemptAlias(redactor, payload.get("attemptId")));
                }
                if (!"CONFIRMED_CANCELLED".equals(payload.get("cancellationDisposition"))) {
                    throw new IllegalArgumentException("cancellationDisposition is invalid");
                }
                data.put("cancellationDisposition", "CONFIRMED_CANCELLED");
            }
            case JOB_CANCEL_REQUESTED -> {
                exact(payload, Set.of("jobId", "cancellationRequestId", "cancellationDisposition"), Set.of());
                same(payload, "jobId", aggregateId);
                data.put("jobId", aggregateRef);
                data.put("cancellationRequestId",
                        alias(redactor, "cancellation-request", string(payload, "cancellationRequestId")));
                if (!"REQUESTED_NOT_FINAL".equals(payload.get("cancellationDisposition"))) {
                    throw new IllegalArgumentException("cancellationDisposition is invalid");
                }
                data.put("cancellationDisposition", "REQUESTED_NOT_FINAL");
            }
            case STREAM_OPENED -> {
                exact(payload, Set.of("streamSessionId", "streamKind", "streamState"), Set.of());
                same(payload, "streamSessionId", aggregateId);
                data.put("streamSessionId", aggregateRef);
                String streamKind = string(payload, "streamKind");
                if (!Set.of("AUDIO", "VIDEO", "MULTIMODAL").contains(streamKind)) {
                    throw new IllegalArgumentException("streamKind is not registered");
                }
                data.put("streamKind", streamKind);
                if (!"OPEN".equals(payload.get("streamState"))) throw new IllegalArgumentException("streamState is invalid");
                data.put("streamState", "OPEN");
            }
            case STREAM_CLOSED -> {
                exact(payload, Set.of("streamSessionId", "lastAcceptedSequence", "streamState"), Set.of());
                same(payload, "streamSessionId", aggregateId);
                data.put("streamSessionId", aggregateRef);
                long sequence = integer(payload.get("lastAcceptedSequence"), "lastAcceptedSequence");
                if (sequence < -1) throw new IllegalArgumentException("lastAcceptedSequence is invalid");
                data.put("lastAcceptedSequence", sequence);
                if (!"CLOSED".equals(payload.get("streamState"))) throw new IllegalArgumentException("streamState is invalid");
                data.put("streamState", "CLOSED");
            }
            case JOB_COMPLETED -> {
                exact(payload, Set.of("jobId", "attemptId", "jobState", "outputVersionRefs"), Set.of("transcodeResult"));
                same(payload, "jobId", aggregateId);
                data.put("jobId", aggregateRef);
                data.put("attemptId", attemptAlias(redactor, payload.get("attemptId")));
                if (!"COMPLETED".equals(payload.get("jobState"))) throw new IllegalArgumentException("jobState is invalid");
                data.put("jobState", "COMPLETED");
                List<String> outputAliases = aliases(redactor, payload.get("outputVersionRefs"), "output-version");
                data.put("outputVersionRefs", outputAliases);
                if (payload.containsKey("transcodeResult")) {
                    data.put("transcodeResult", transcodeResult(payload, outputAliases, redactor));
                }
            }
            case JOB_FAILED -> {
                exact(payload, Set.of("jobId", "jobState", "failureCode"), Set.of("attemptId"));
                same(payload, "jobId", aggregateId);
                data.put("jobId", aggregateRef);
                if (payload.containsKey("attemptId")) {
                    data.put("attemptId", attemptAlias(redactor, payload.get("attemptId")));
                }
                if (!"FAILED".equals(payload.get("jobState"))) throw new IllegalArgumentException("jobState is invalid");
                data.put("jobState", "FAILED");
                String failureCode = string(payload, "failureCode");
                if (!failureCode.matches("^[A-Z][A-Z0-9_]{0,127}$")) {
                    throw new IllegalArgumentException("failureCode must be a stable uppercase problem token");
                }
                data.put("failureCode", failureCode);
            }
        }
        return Map.copyOf(data);
    }

    private static void validateData(MediaPublicLifecycleEvent event, Map<String, Object> data) {
        if (data.isEmpty()) throw new IllegalArgumentException("data must not be empty");
        String aggregateField = switch (event.eventType()) {
            case UPLOAD_STARTED -> "uploadId";
            case ARTIFACT_COMPLETED -> "artifactId";
            case STREAM_OPENED, STREAM_CLOSED -> "streamSessionId";
            default -> "jobId";
        };
        if (!event.aggregateRef().equals(data.get(aggregateField))) {
            throw new IllegalArgumentException("aggregate data reference must reuse event.aggregateRef");
        }
    }

    private static String publicAggregateType(String source) {
        return switch (source) {
            case "processing-job" -> "job";
            case "stream-session" -> "stream";
            case "upload", "artifact", "job", "stream" -> source;
            default -> throw new IllegalArgumentException("aggregate type is not mapped to the native feed ABI");
        };
    }

    private static List<String> aliases(
            MediaLifecycleIdentifierRedactor redactor, Object input, String purpose) {
        if (!(input instanceof List<?> values) || values.size() > 64) {
            throw new IllegalArgumentException("outputVersionRefs must be a bounded array");
        }
        List<String> result = new ArrayList<>(values.size());
        String previous = null;
        for (Object value : values) {
            if (!(value instanceof String reference)) throw new IllegalArgumentException("outputVersionRefs must contain strings");
            try {
                MediaArtifactVersionReference.parse(reference);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("outputVersionRefs must contain canonical artifact versions", invalid);
            }
            if (previous != null && previous.compareTo(reference) >= 0) {
                throw new IllegalArgumentException("outputVersionRefs must be unique and canonically ordered");
            }
            result.add(alias(redactor, purpose, reference));
            previous = reference;
        }
        return List.copyOf(result);
    }

    private static String attemptAlias(MediaLifecycleIdentifierRedactor redactor, Object value) {
        String attemptId = attemptId(value);
        return alias(redactor, "attempt", attemptId);
    }

    private static String attemptId(Object value) {
        if (!(value instanceof String attemptId) || !attemptId.matches("media-attempt-v1:[0-9a-f]{64}")) {
            throw new IllegalArgumentException("attemptId must be a canonical persisted-attempt identity");
        }
        return attemptId;
    }

    private static Map<String, Object> transcodeResult(
            Map<String, Object> payload, List<String> outputAliases,
            MediaLifecycleIdentifierRedactor redactor) {
        Object raw = payload.get("transcodeResult");
        if (!(raw instanceof Map<?, ?> value)
                || !value.keySet().equals(Set.of("operationRef", "artifactType", "result"))
                || !"media.deliver.transcode".equals(value.get("operationRef"))) {
            throw new IllegalArgumentException("transcodeResult must match the closed Media TRANSCODE schema");
        }
        Object rawResult = value.get("result");
        if (!(rawResult instanceof Map<?, ?> result)) {
            throw new IllegalArgumentException("transcodeResult.result must be an object");
        }
        String artifactType = stringValue(value.get("artifactType"), "transcodeResult.artifactType");
        if ("DELIVERY_PACKAGE".equals(artifactType)) {
            if (!result.keySet().equals(Set.of("kind", "artifactVersionRef"))
                    || !"DELIVERY_PACKAGE".equals(result.get("kind")) || outputAliases.size() != 1) {
                throw new IllegalArgumentException("DELIVERY_PACKAGE requires one exact output artifact version");
            }
            String canonicalRef = stringValue(result.get("artifactVersionRef"),
                    "transcodeResult.result.artifactVersionRef");
            try {
                MediaArtifactVersionReference.parse(canonicalRef);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("DELIVERY_PACKAGE reference is not a canonical artifact version", invalid);
            }
            String outputAlias = alias(redactor, "output-version", canonicalRef);
            if (!outputAliases.getFirst().equals(outputAlias)) {
                throw new IllegalArgumentException("DELIVERY_PACKAGE result does not match outputVersionRefs");
            }
            return Map.of("operationRef", "media.deliver.transcode", "artifactType", artifactType,
                    "result", Map.of("kind", "DELIVERY_PACKAGE", "artifactVersionRef", outputAlias));
        }
        if ("EXPLICIT_DELIVERY_OUTCOME".equals(artifactType)) {
            if (!result.keySet().equals(Set.of("kind", "reference", "disposition"))
                    || !"EXPLICIT_DELIVERY_OUTCOME".equals(result.get("kind"))
                    || !"NO_RECONSTRUCTION_OR_INFERENCE".equals(result.get("disposition"))
                    || !outputAliases.isEmpty()) {
                throw new IllegalArgumentException("EXPLICIT_DELIVERY_OUTCOME requires a typed result and empty artifact manifest");
            }
            String attemptId = attemptId(payload.get("attemptId"));
            String reference = stringValue(result.get("reference"), "transcodeResult.result.reference");
            String expected = "media-transcode-no-package:v1:" + attemptId;
            if (!expected.equals(reference)) {
                throw new IllegalArgumentException("no-package reference does not match the persisted attempt identity");
            }
            return Map.of("operationRef", "media.deliver.transcode", "artifactType", artifactType,
                    "result", Map.of("kind", "EXPLICIT_DELIVERY_OUTCOME",
                            "reference", alias(redactor, "transcode-result", reference),
                            "disposition", "NO_RECONSTRUCTION_OR_INFERENCE"));
        }
        throw new IllegalArgumentException("transcodeResult.artifactType is not a registered variant");
    }

    private static String stringValue(Object value, String field) {
        if (!(value instanceof String text) || text.isBlank() || text.length() > 512
                || text.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field + " must be a bounded nonblank string");
        }
        return text;
    }

    private static void optionalString(Map<String, Object> payload, Map<String, Object> output, String field) {
        Object value = payload.get(field);
        if (value == null) return;
        if (!(value instanceof String text) || text.length() > 255
                || !text.matches("^[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+$")) {
            throw new IllegalArgumentException(field + " must be an IANA media type token");
        }
        output.put(field, text);
    }

    private static String string(Map<String, Object> map, String field) {
        Object value = map.get(field);
        if (!(value instanceof String text) || text.isBlank() || text.length() > 512
                || text.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field + " must be a bounded nonblank string");
        }
        return text;
    }

    private static long nonnegativeLong(Object value, String field) {
        long number = integer(value, field);
        if (number < 0) throw new IllegalArgumentException(field + " must not be negative");
        return number;
    }

    private static long boundedBytes(Object value, String field) {
        long bytes = nonnegativeLong(value, field);
        if (bytes > MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES) {
            throw new IllegalArgumentException(field + " exceeds the Media artifact size limit");
        }
        return bytes;
    }

    private static long integer(Object value, String field) {
        if (!(value instanceof Byte || value instanceof Short || value instanceof Integer
                || value instanceof Long || value instanceof BigInteger || value instanceof BigDecimal)) {
            throw new IllegalArgumentException(field + " must be an integer");
        }
        try {
            return value instanceof BigDecimal decimal ? decimal.longValueExact()
                    : value instanceof BigInteger integer ? integer.longValueExact() : ((Number) value).longValue();
        } catch (ArithmeticException failure) {
            throw new IllegalArgumentException(field + " exceeds the supported integer range", failure);
        }
    }

    private static void exact(Map<String, Object> payload, Set<String> required, Set<String> optional) {
        if (!payload.keySet().containsAll(required) || !required.containsAll(payload.keySet().stream()
                .filter(key -> !optional.contains(key)).toList())
                || payload.keySet().stream().anyMatch(key -> !required.contains(key) && !optional.contains(key))) {
            throw new IllegalArgumentException("event payload fields do not match the P1 schema");
        }
    }

    private static void same(Map<String, Object> payload, String field, String expected) {
        if (!expected.equals(payload.get(field))) throw new IllegalArgumentException(field + " must equal aggregateId");
    }

    private static String alias(MediaLifecycleIdentifierRedactor redactor, String purpose, String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 512) {
            throw new IllegalArgumentException("required lifecycle source identity is missing");
        }
        String value = redactor.redact(purpose, raw);
        if (value == null || value.equals(raw) || !value.matches("r1_[0-9a-f]{64}")) {
            throw new IllegalArgumentException("lifecycle redactor returned an invalid purpose alias");
        }
        return value;
    }
}
