package com.ghatana.media.launcher.internal;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.type.TypeReference;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pure, internal validator/serializer for the source-defined scene-text observation v1 shape.
 *
 * <p>This type has no production caller. It validates values and emits bounded reference-only bytes; it does not
 * resolve or authorize artifact versions, assign an acceptance timestamp, persist an artifact/job, dispatch a
 * provider, append an event, or admit runtime execution. Callers must not treat its output as an authorization or
 * persistence receipt.</p>
 */
final class MediaVisionSceneTextObservationV1 {
    static final String CAPABILITY_REF = "media.vision.scene-text.observation.create";
    static final String OPERATION_REF = "media.operation.capability.media-vision-scene-text-observation-create";
    static final long OPERATION_VERSION = 1L;
    static final String CONTENT_SCHEMA_REF = "media.vision.scene-text-observation.v1";
    static final String OUTPUT_ARTIFACT_TYPE = "timestamped-scene-text-observation-with-source-reference";
    static final String OUTPUT_MEDIA_TYPE = "application/vnd.ghatana.media.scene-text-observation+json";
    static final int MAX_REQUEST_BYTES = 65_536;
    static final int MAX_CONTENT_BYTES = 65_536;

    private static final Pattern OPAQUE_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$");
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}$");
    private static final Pattern OPAQUE_VERSION = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$");
    private static final Pattern VERSIONED_REFERENCE = Pattern.compile("^.{1,384}$", Pattern.DOTALL);
    private static final Pattern OPAQUE_REFERENCE = Pattern.compile("^.{1,256}$", Pattern.DOTALL);
    private static final Pattern MEDIA_TYPE = Pattern.compile("^[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+$");
    private static final Pattern UTC_DATE_TIME = Pattern.compile(
            "^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z$");
    private static final ObjectMapper JSON = JsonMapper.builder(
                    JsonFactory.builder()
                            .streamReadConstraints(StreamReadConstraints.builder()
                                    .maxNumberLength(MAX_REQUEST_BYTES)
                                    .build())
                            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                            .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
            .build();

    private MediaVisionSceneTextObservationV1() { }

    sealed interface SourceReference permits VideoArtifact, FrameReference { }

    record VideoArtifact(String artifactId, String versionId, String sourceRef) implements SourceReference {
        VideoArtifact {
            requireMatch(artifactId, OPAQUE_ID, "input1.payload.artifactId");
            requireMatch(versionId, OPAQUE_VERSION, "input1.payload.versionId");
            optionalMatch(sourceRef, VERSIONED_REFERENCE, "input1.payload.sourceRef");
        }
    }

    record FrameReference(String reference) implements SourceReference {
        FrameReference {
            requireMatch(reference, VERSIONED_REFERENCE, "input1.payload.reference");
        }
    }

    record TimeRange(BigInteger start, BigInteger end, String clockDomainRef) {
        TimeRange {
            Objects.requireNonNull(start, "start");
            Objects.requireNonNull(end, "end");
            if (start.signum() < 0 || end.signum() < 0 || start.compareTo(end) >= 0) {
                throw invalid("input2.payload.timeRange.start must be less than end");
            }
            requireMatch(clockDomainRef, OPAQUE_REFERENCE, "input2.payload.timeRange.clockDomainRef");
        }
    }

    record Region(String coordinateSystemRef, List<BigDecimal> coordinates) {
        Region {
            requireMatch(coordinateSystemRef, OPAQUE_REFERENCE, "input2.payload.region.coordinateSystemRef");
            coordinates = List.copyOf(coordinates);
            if (coordinates.size() < 2 || coordinates.size() > 32) {
                throw invalid("input2.payload.region.coordinates must contain 2 to 32 numbers");
            }
        }
    }

    record TimeRangeAndRegion(TimeRange timeRange, Region region) {
        TimeRangeAndRegion {
            Objects.requireNonNull(timeRange, "timeRange");
        }
    }

    record PublicDocumentIntelligenceReference(
            String artifactId, String versionId, String sourceRef, String declaredMediaType,
            Long declaredByteLength) {
        PublicDocumentIntelligenceReference {
            requireMatch(artifactId, OPAQUE_ID, "input3.payload.artifactId");
            requireMatch(versionId, OPAQUE_VERSION, "input3.payload.versionId");
            optionalMatch(sourceRef, VERSIONED_REFERENCE, "input3.payload.sourceRef");
            if (declaredMediaType != null && (declaredMediaType.length() > 127
                    || !MEDIA_TYPE.matcher(declaredMediaType).matches())) {
                throw invalid("input3.payload.declaredMediaType is invalid");
            }
            if (declaredByteLength != null && (declaredByteLength < 0 || declaredByteLength > 2_147_483_648L)) {
                throw invalid("input3.payload.declaredByteLength is outside the source-defined range");
            }
        }
    }

    /** A syntactically validated request; the exact owner versions still require external resolution. */
    record ValidatedRequest(
            String requestId, SourceReference input1, TimeRangeAndRegion input2,
            PublicDocumentIntelligenceReference input3) {
        ValidatedRequest {
            requireMatch(requestId, IDEMPOTENCY_KEY, "requestId");
            Objects.requireNonNull(input1, "input1");
            Objects.requireNonNull(input2, "input2");
            Objects.requireNonNull(input3, "input3");
        }
    }

    /**
     * Exact references returned by a separate owner-version resolver. This value does not itself prove authorization
     * or currentness; this class only checks that it corresponds to the request's immutable references.
     */
    record ResolvedArtifactVersion(String artifactId, String versionId, String sourceRef) {
        ResolvedArtifactVersion {
            requireMatch(artifactId, OPAQUE_ID, "resolved.artifactId");
            requireMatch(versionId, OPAQUE_VERSION, "resolved.versionId");
            optionalMatch(sourceRef, VERSIONED_REFERENCE, "resolved.sourceRef");
        }
    }

    record ResolvedSourceVersions(ResolvedArtifactVersion input1, ResolvedArtifactVersion input3) {
        ResolvedSourceVersions {
            Objects.requireNonNull(input1, "input1 resolution");
            Objects.requireNonNull(input3, "input3 resolution");
        }
    }

    /** Purely describes a typed output reference; it does not assert that an artifact was committed. */
    record OutputReference(String artifactId, String versionId, int declaredByteLength) {
        OutputReference {
            requireMatch(artifactId, OPAQUE_ID, "output.artifactId");
            requireMatch(versionId, OPAQUE_VERSION, "output.versionId");
            if (declaredByteLength < 1 || declaredByteLength > MAX_CONTENT_BYTES) {
                throw invalid("output.declaredByteLength is outside the source-defined range");
            }
        }

        Map<String, Object> toWireValue() {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("artifactId", artifactId);
            payload.put("versionId", versionId);
            payload.put("contentSchemaRef", CONTENT_SCHEMA_REF);
            payload.put("declaredMediaType", OUTPUT_MEDIA_TYPE);
            payload.put("declaredByteLength", declaredByteLength);
            return Map.of("artifactType", OUTPUT_ARTIFACT_TYPE, "payload", payload);
        }
    }

    static ValidatedRequest parse(
            String capabilityRef, String targetOperationRef, long targetOperationVersion, byte[] requestBytes) {
        if (!CAPABILITY_REF.equals(capabilityRef)) throw invalid("capabilityRef does not select observation.create");
        if (!OPERATION_REF.equals(targetOperationRef) || targetOperationVersion != OPERATION_VERSION) {
            throw invalid("target operation binding does not select observation.create v1");
        }
        if (requestBytes == null || requestBytes.length == 0 || requestBytes.length > MAX_REQUEST_BYTES) {
            throw invalid("request must be 1 to 65,536 bytes");
        }

        Map<String, Object> request = readObject(requestBytes, "request");
        exactKeys(request, Set.of("requestId", "parameters", "input1", "input2", "input3"), "request");
        String requestId = text(request.get("requestId"), "requestId", IDEMPOTENCY_KEY);
        Map<String, Object> parameters = object(request.get("parameters"), "parameters");
        exactKeys(parameters, Set.of(), "parameters");
        return new ValidatedRequest(
                requestId,
                parseInput1(request.get("input1")),
                parseInput2(request.get("input2")),
                parseInput3(request.get("input3")));
    }

    /** Serializes only the PXD-270 reference-only content, using an externally supplied observedAt value. */
    static byte[] serializeContent(
            ValidatedRequest request, ResolvedSourceVersions resolved, String observedAt) {
        Objects.requireNonNull(request, "request");
        requireResolvedVersions(request, resolved);
        requireObservedAt(observedAt);

        Map<String, Object> content = new LinkedHashMap<>();
        content.put("schemaVersion", CONTENT_SCHEMA_REF);
        content.put("observedAt", observedAt);
        content.put("input1", input1WireValue(request.input1()));
        content.put("input2", input2WireValue(request.input2()));
        content.put("input3", Map.of(
                "artifactType", "public-document-intelligence-result-reference",
                "payload", Map.of("artifactId", request.input3().artifactId(),
                        "versionId", request.input3().versionId())));
        byte[] bytes = writeJson(content);
        if (bytes.length > MAX_CONTENT_BYTES) {
            throw invalid("serialized observation content exceeds 65,536 bytes");
        }
        return bytes;
    }

    /** Validates already-serialized content against the exact typed request and supplied observedAt value. */
    static void validateContent(byte[] bytes, ValidatedRequest request, String observedAt) {
        Objects.requireNonNull(request, "request");
        requireObservedAt(observedAt);
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_CONTENT_BYTES) {
            throw invalid("serialized observation content must be 1 to 65,536 bytes");
        }
        Map<String, Object> content = readObject(bytes, "content");
        exactKeys(content, Set.of("schemaVersion", "observedAt", "input1", "input2", "input3"), "content");
        requireConstant(content.get("schemaVersion"), CONTENT_SCHEMA_REF, "content.schemaVersion");
        if (!observedAt.equals(text(content.get("observedAt"), "content.observedAt", UTC_DATE_TIME))) {
            throw invalid("content.observedAt does not match the supplied value");
        }
        if (!request.input1().equals(parseInput1(content.get("input1")))) {
            throw invalid("content.input1 does not preserve the exact request reference");
        }
        if (!sameInput2(request.input2(), parseInput2(content.get("input2")))) {
            throw invalid("content.input2 does not preserve the exact request context");
        }
        Map<String, Object> input3 = object(content.get("input3"), "content.input3");
        exactKeys(input3, Set.of("artifactType", "payload"), "content.input3");
        requireConstant(input3.get("artifactType"), "public-document-intelligence-result-reference",
                "content.input3.artifactType");
        Map<String, Object> payload = object(input3.get("payload"), "content.input3.payload");
        exactKeys(payload, Set.of("artifactId", "versionId"), "content.input3.payload");
        requireConstant(payload.get("artifactId"), request.input3().artifactId(), "content.input3.payload.artifactId");
        requireConstant(payload.get("versionId"), request.input3().versionId(), "content.input3.payload.versionId");
    }

    static OutputReference describeSerializedOutput(
            String artifactId, String versionId, byte[] contentBytes,
            ValidatedRequest request, ResolvedSourceVersions resolved, String observedAt) {
        requireResolvedVersions(request, resolved);
        validateContent(contentBytes, request, observedAt);
        return new OutputReference(artifactId, versionId, contentBytes.length);
    }

    private static SourceReference parseInput1(Object value) {
        Map<String, Object> input = object(value, "input1");
        exactKeys(input, Set.of("artifactType", "payload"), "input1");
        requireConstant(input.get("artifactType"), "video-or-frame-reference", "input1.artifactType");
        Map<String, Object> payload = object(input.get("payload"), "input1.payload");
        String kind = text(payload.get("kind"), "input1.payload.kind", Pattern.compile("^(video|frame-reference)$"));
        if ("video".equals(kind)) {
            exactKeys(payload, Set.of("kind", "artifactId", "versionId"), Set.of("sourceRef"), "input1.payload");
            return new VideoArtifact(
                    text(payload.get("artifactId"), "input1.payload.artifactId", OPAQUE_ID),
                    text(payload.get("versionId"), "input1.payload.versionId", OPAQUE_VERSION),
                    optionalText(payload.get("sourceRef"), "input1.payload.sourceRef", VERSIONED_REFERENCE));
        }
        exactKeys(payload, Set.of("kind", "reference"), "input1.payload");
        return new FrameReference(text(payload.get("reference"), "input1.payload.reference", VERSIONED_REFERENCE));
    }

    private static TimeRangeAndRegion parseInput2(Object value) {
        Map<String, Object> input = object(value, "input2");
        exactKeys(input, Set.of("artifactType", "payload"), "input2");
        requireConstant(input.get("artifactType"), "time-range-and-region-context", "input2.artifactType");
        Map<String, Object> payload = object(input.get("payload"), "input2.payload");
        exactKeys(payload, Set.of("timeRange"), Set.of("region"), "input2.payload");
        Map<String, Object> range = object(payload.get("timeRange"), "input2.payload.timeRange");
        exactKeys(range, Set.of("start", "end", "clockDomainRef"), "input2.payload.timeRange");
        TimeRange timeRange = new TimeRange(
                nonNegativeInteger(range.get("start"), "input2.payload.timeRange.start"),
                nonNegativeInteger(range.get("end"), "input2.payload.timeRange.end"),
                text(range.get("clockDomainRef"), "input2.payload.timeRange.clockDomainRef", OPAQUE_REFERENCE));
        Region region = null;
        if (payload.containsKey("region")) {
            Map<String, Object> rawRegion = object(payload.get("region"), "input2.payload.region");
            exactKeys(rawRegion, Set.of("coordinateSystemRef", "coordinates"), "input2.payload.region");
            List<?> rawCoordinates = list(rawRegion.get("coordinates"), "input2.payload.region.coordinates");
            List<BigDecimal> coordinates = new ArrayList<>(rawCoordinates.size());
            for (int index = 0; index < rawCoordinates.size(); index++) {
                coordinates.add(decimal(rawCoordinates.get(index), "input2.payload.region.coordinates[" + index + "]"));
            }
            region = new Region(
                    text(rawRegion.get("coordinateSystemRef"),
                            "input2.payload.region.coordinateSystemRef", OPAQUE_REFERENCE),
                    coordinates);
        }
        return new TimeRangeAndRegion(timeRange, region);
    }

    private static PublicDocumentIntelligenceReference parseInput3(Object value) {
        Map<String, Object> input = object(value, "input3");
        exactKeys(input, Set.of("artifactType", "payload"), "input3");
        requireConstant(input.get("artifactType"), "public-document-intelligence-result-reference",
                "input3.artifactType");
        Map<String, Object> payload = object(input.get("payload"), "input3.payload");
        exactKeys(payload, Set.of("artifactId", "versionId"),
                Set.of("sourceRef", "declaredMediaType", "declaredByteLength"), "input3.payload");
        String declaredMediaType = payload.containsKey("declaredMediaType")
                ? text(payload.get("declaredMediaType"), "input3.payload.declaredMediaType", MEDIA_TYPE)
                : null;
        if (declaredMediaType != null && declaredMediaType.length() > 127) {
            throw invalid("input3.payload.declaredMediaType is invalid");
        }
        Long declaredByteLength = payload.containsKey("declaredByteLength")
                ? nonNegativeLong(payload.get("declaredByteLength"), "input3.payload.declaredByteLength") : null;
        return new PublicDocumentIntelligenceReference(
                text(payload.get("artifactId"), "input3.payload.artifactId", OPAQUE_ID),
                text(payload.get("versionId"), "input3.payload.versionId", OPAQUE_VERSION),
                optionalText(payload.get("sourceRef"), "input3.payload.sourceRef", VERSIONED_REFERENCE),
                declaredMediaType,
                declaredByteLength);
    }

    private static void requireResolvedVersions(ValidatedRequest request, ResolvedSourceVersions resolved) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(resolved, "resolved source versions");
        if (request.input1() instanceof VideoArtifact video) {
            if (!video.artifactId().equals(resolved.input1().artifactId())
                    || !video.versionId().equals(resolved.input1().versionId())
                    || video.sourceRef() != null && !video.sourceRef().equals(resolved.input1().sourceRef())) {
                throw invalid("input1 did not resolve to its exact requested artifact version");
            }
        } else if (request.input1() instanceof FrameReference frame) {
            if (!frame.reference().equals(resolved.input1().sourceRef())) {
                throw invalid("input1 frame reference is unresolved or resolved to a different source reference");
            }
        }
        PublicDocumentIntelligenceReference document = request.input3();
        if (!document.artifactId().equals(resolved.input3().artifactId())
                || !document.versionId().equals(resolved.input3().versionId())
                || document.sourceRef() != null && !document.sourceRef().equals(resolved.input3().sourceRef())) {
            throw invalid("input3 did not resolve to its exact requested artifact version");
        }
    }

    private static boolean sameInput2(TimeRangeAndRegion expected, TimeRangeAndRegion actual) {
        if (!expected.timeRange().equals(actual.timeRange())) return false;
        Region left = expected.region();
        Region right = actual.region();
        if (left == null || right == null) return left == right;
        if (!left.coordinateSystemRef().equals(right.coordinateSystemRef())
                || left.coordinates().size() != right.coordinates().size()) return false;
        for (int index = 0; index < left.coordinates().size(); index++) {
            if (left.coordinates().get(index).compareTo(right.coordinates().get(index)) != 0) return false;
        }
        return true;
    }

    private static Map<String, Object> input1WireValue(SourceReference input) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (input instanceof VideoArtifact video) {
            payload.put("kind", "video");
            payload.put("artifactId", video.artifactId());
            payload.put("versionId", video.versionId());
            if (video.sourceRef() != null) payload.put("sourceRef", video.sourceRef());
        } else if (input instanceof FrameReference frame) {
            payload.put("kind", "frame-reference");
            payload.put("reference", frame.reference());
        } else {
            throw new IllegalArgumentException("unsupported input1 reference type");
        }
        return Map.of("artifactType", "video-or-frame-reference", "payload", payload);
    }

    private static Map<String, Object> input2WireValue(TimeRangeAndRegion input) {
        Map<String, Object> timeRange = new LinkedHashMap<>();
        timeRange.put("start", input.timeRange().start());
        timeRange.put("end", input.timeRange().end());
        timeRange.put("clockDomainRef", input.timeRange().clockDomainRef());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("timeRange", timeRange);
        if (input.region() != null) {
            Map<String, Object> region = new LinkedHashMap<>();
            region.put("coordinateSystemRef", input.region().coordinateSystemRef());
            region.put("coordinates", input.region().coordinates());
            payload.put("region", region);
        }
        return Map.of("artifactType", "time-range-and-region-context", "payload", payload);
    }

    private static byte[] writeJson(Object value) {
        try {
            return JSON.writeValueAsBytes(value);
        } catch (tools.jackson.core.JacksonException failure) {
            throw new IllegalStateException("scene-text observation JSON serialization failed", failure);
        }
    }

    private static Map<String, Object> readObject(byte[] bytes, String field) {
        try {
            Map<String, Object> value = JSON.readValue(bytes, new TypeReference<>() { });
            return object(value, field);
        } catch (tools.jackson.core.JacksonException failure) {
            throw new IllegalArgumentException(field + " is not one strict JSON object", failure);
        }
    }

    private static Map<String, Object> object(Object value, String field) {
        if (!(value instanceof Map<?, ?> raw)) throw invalid(field + " must be an object");
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (!(entry.getKey() instanceof String key)) throw invalid(field + " contains a non-string key");
            result.put(key, entry.getValue());
        }
        return result;
    }

    private static List<?> list(Object value, String field) {
        if (!(value instanceof List<?> result)) throw invalid(field + " must be an array");
        return result;
    }

    private static void exactKeys(Map<String, Object> value, Set<String> exact, String field) {
        exactKeys(value, exact, Set.of(), field);
    }

    private static void exactKeys(Map<String, Object> value, Set<String> required, Set<String> optional, String field) {
        if (!value.keySet().containsAll(required) || !union(required, optional).containsAll(value.keySet())) {
            throw invalid(field + " has missing or unrecognized fields");
        }
    }

    private static Set<String> union(Set<String> left, Set<String> right) {
        java.util.HashSet<String> all = new java.util.HashSet<>(left);
        all.addAll(right);
        return all;
    }

    private static String text(Object value, String field, Pattern pattern) {
        if (!(value instanceof String text) || !pattern.matcher(text).matches()) {
            throw invalid(field + " is missing or invalid");
        }
        return text;
    }

    private static String optionalText(Object value, String field, Pattern pattern) {
        if (value == null) return null;
        return text(value, field, pattern);
    }

    private static void requireMatch(String value, Pattern pattern, String field) {
        if (value == null || !pattern.matcher(value).matches()) throw invalid(field + " is missing or invalid");
    }

    private static void optionalMatch(String value, Pattern pattern, String field) {
        if (value != null && !pattern.matcher(value).matches()) throw invalid(field + " is invalid");
    }

    private static void requireConstant(Object value, String expected, String field) {
        if (!expected.equals(value)) throw invalid(field + " does not match its source-defined value");
    }

    private static long nonNegativeLong(Object value, String field) {
        if (!(value instanceof Number number)) throw invalid(field + " must be an integer");
        try {
            long result = new BigDecimal(number.toString()).longValueExact();
            if (result < 0) throw invalid(field + " must be non-negative");
            return result;
        } catch (NumberFormatException | ArithmeticException invalid) {
            throw invalid(field + " must be a non-negative integer");
        }
    }

    private static BigInteger nonNegativeInteger(Object value, String field) {
        if (!(value instanceof Number number)) throw invalid(field + " must be an integer");
        try {
            BigInteger result = new BigDecimal(number.toString()).toBigIntegerExact();
            if (result.signum() < 0) throw invalid(field + " must be non-negative");
            return result;
        } catch (NumberFormatException | ArithmeticException invalid) {
            throw invalid(field + " must be a non-negative integer");
        }
    }

    private static BigDecimal decimal(Object value, String field) {
        if (!(value instanceof Number number)) throw invalid(field + " must be a number");
        try {
            return new BigDecimal(number.toString());
        } catch (NumberFormatException invalid) {
            throw invalid(field + " must be a finite JSON number");
        }
    }

    private static void requireObservedAt(String observedAt) {
        if (observedAt == null || !UTC_DATE_TIME.matcher(observedAt).matches()) {
            throw invalid("observedAt must be a UTC date-time value supplied by the owner path");
        }
        try {
            Instant.parse(observedAt);
        } catch (java.time.format.DateTimeParseException invalid) {
            throw invalid("observedAt is not a valid UTC date-time value");
        }
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message);
    }
}
