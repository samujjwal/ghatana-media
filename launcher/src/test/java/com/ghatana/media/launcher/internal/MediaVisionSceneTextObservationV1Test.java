package com.ghatana.media.launcher.internal;

import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaVisionSceneTextObservationV1Test {
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
            .build();
    private static final String OBSERVED_AT = "2026-12-03T00:00:00Z";

    @Test
    void validatesExactTargetAndSerializesOnlyReferenceContentAndTypedOutputShape() throws Exception {
        Map<String, Object> requestWire = validRequest();
        var request = parse(requestWire);
        var resolved = localFixtureResolvedVersions();

        byte[] content = MediaVisionSceneTextObservationV1.serializeContent(request, resolved, OBSERVED_AT);
        MediaVisionSceneTextObservationV1.validateContent(content, request, OBSERVED_AT);

        Map<String, Object> contentWire = read(content);
        assertThat(contentWire.keySet()).containsExactlyInAnyOrder(
                "schemaVersion", "observedAt", "input1", "input2", "input3");
        assertThat(contentWire).containsEntry("schemaVersion", MediaVisionSceneTextObservationV1.CONTENT_SCHEMA_REF)
                .containsEntry("observedAt", OBSERVED_AT);
        Map<String, Object> parsedRequestWire = read(json(requestWire));
        assertThat(contentWire.get("input1")).isEqualTo(parsedRequestWire.get("input1"));
        assertThat(contentWire.get("input2")).isEqualTo(parsedRequestWire.get("input2"));
        assertThat(readObject(contentWire.get("input3"))).containsEntry("artifactType",
                "public-document-intelligence-result-reference");
        assertThat(readObject(readObject(contentWire.get("input3")).get("payload")))
                .containsExactlyInAnyOrderEntriesOf(Map.of("artifactId", "mdi-result", "versionId", "mdi-v1"));

        var output = MediaVisionSceneTextObservationV1.describeSerializedOutput(
                "observation-output", "observation-v1", content, request, resolved, OBSERVED_AT);
        assertThat(output.toWireValue()).isEqualTo(Map.of(
                "artifactType", MediaVisionSceneTextObservationV1.OUTPUT_ARTIFACT_TYPE,
                "payload", Map.of(
                        "artifactId", "observation-output",
                        "versionId", "observation-v1",
                        "contentSchemaRef", MediaVisionSceneTextObservationV1.CONTENT_SCHEMA_REF,
                        "declaredMediaType", MediaVisionSceneTextObservationV1.OUTPUT_MEDIA_TYPE,
                        "declaredByteLength", content.length)));
        assertThat(content.length).isLessThanOrEqualTo(MediaVisionSceneTextObservationV1.MAX_CONTENT_BYTES);
    }

    @Test
    void rejectsMismatchedCapabilityOperationAndVersionBeforeProducingContent() {
        byte[] body = json(validRequest());
        assertThatThrownBy(() -> MediaVisionSceneTextObservationV1.parse(
                "media.vision.scene-text.region.track",
                MediaVisionSceneTextObservationV1.OPERATION_REF, 1, body))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MediaVisionSceneTextObservationV1.parse(
                MediaVisionSceneTextObservationV1.CAPABILITY_REF,
                "media.operation.capability.media-vision-scene-text-region-track", 1, body))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MediaVisionSceneTextObservationV1.parse(
                MediaVisionSceneTextObservationV1.CAPABILITY_REF,
                MediaVisionSceneTextObservationV1.OPERATION_REF, 2, body))
                .isInstanceOf(IllegalArgumentException.class);

        Map<String, Object> opaqueRequestId = validRequest();
        opaqueRequestId.put("requestId", "scene~text-request-1");
        assertThat(parse(opaqueRequestId).requestId()).isEqualTo("scene~text-request-1");
        opaqueRequestId.put("requestId", "bad key");
        assertThatThrownBy(() -> parse(opaqueRequestId)).isInstanceOf(IllegalArgumentException.class);
        opaqueRequestId.put("requestId", "bad☃key");
        assertThatThrownBy(() -> parse(opaqueRequestId)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void enforcesTheExactRequestByteLimit() {
        byte[] request = json(validRequest());
        byte[] atLimit = new byte[MediaVisionSceneTextObservationV1.MAX_REQUEST_BYTES];
        System.arraycopy(request, 0, atLimit, 0, request.length);
        Arrays.fill(atLimit, request.length, atLimit.length, (byte) ' ');
        assertThat(MediaVisionSceneTextObservationV1.parse(
                MediaVisionSceneTextObservationV1.CAPABILITY_REF,
                MediaVisionSceneTextObservationV1.OPERATION_REF,
                MediaVisionSceneTextObservationV1.OPERATION_VERSION,
                atLimit).requestId()).isEqualTo("scene-text-request-1");

        byte[] overLimit = Arrays.copyOf(atLimit, atLimit.length + 1);
        overLimit[overLimit.length - 1] = ' ';
        assertThatThrownBy(() -> MediaVisionSceneTextObservationV1.parse(
                MediaVisionSceneTextObservationV1.CAPABILITY_REF,
                MediaVisionSceneTextObservationV1.OPERATION_REF,
                MediaVisionSceneTextObservationV1.OPERATION_VERSION,
                overLimit))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1 to 65,536 bytes");
    }

    @Test
    void preservesHighPrecisionJsonCoordinatesWithoutDoubleRounding() throws Exception {
        Map<String, Object> wire = validRequest();
        Map<String, Object> input2 = readObject(wire.get("input2"));
        Map<String, Object> payload = readObject(input2.get("payload"));
        BigDecimal first = new BigDecimal("0.10000000000000000000000000000000000001");
        BigDecimal second = new BigDecimal("0.90000000000000000000000000000000000009");
        payload.put("region", Map.of("coordinateSystemRef", "coordinates:source-v1",
                "coordinates", List.of(first, second)));
        var request = parse(wire);
        byte[] contentBytes = MediaVisionSceneTextObservationV1.serializeContent(
                request, localFixtureResolvedVersions(), OBSERVED_AT);
        Map<String, Object> contentInput2 = readObject(read(contentBytes).get("input2"));
        Map<String, Object> contentPayload = readObject(contentInput2.get("payload"));
        Map<String, Object> region = readObject(contentPayload.get("region"));

        assertThat(region.get("coordinates")).isEqualTo(List.of(first, second));
    }

    @Test
    void rejectsMissingOrMismatchedExactSourceArtifactVersions() {
        Map<String, Object> missingVideoVersion = validRequest();
        Map<String, Object> videoPayload = readObject(readObject(missingVideoVersion.get("input1")).get("payload"));
        videoPayload.remove("versionId");
        assertThatThrownBy(() -> parse(missingVideoVersion)).isInstanceOf(IllegalArgumentException.class);

        var request = parse(validRequest());
        var resolved = localFixtureResolvedVersions();
        var wrongVideoVersion = new MediaVisionSceneTextObservationV1.ResolvedSourceVersions(
                new MediaVisionSceneTextObservationV1.ResolvedArtifactVersion(
                        "video-source", "video-v2", "media.domain.artifact-version:video-v2"),
                resolved.input3());
        assertThatThrownBy(() -> MediaVisionSceneTextObservationV1.serializeContent(
                request, wrongVideoVersion, OBSERVED_AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("input1");

        var wrongDocumentVersion = new MediaVisionSceneTextObservationV1.ResolvedSourceVersions(
                resolved.input1(), new MediaVisionSceneTextObservationV1.ResolvedArtifactVersion(
                        "mdi-result", "mdi-v2", "media.domain.artifact-version:mdi-v2"));
        assertThatThrownBy(() -> MediaVisionSceneTextObservationV1.serializeContent(
                request, wrongDocumentVersion, OBSERVED_AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("input3");
    }

    @Test
    void unresolvedFrameReferenceDoesNotProduceObservationContent() {
        Map<String, Object> wire = validRequest();
        wire.put("input1", Map.of(
                "artifactType", "video-or-frame-reference",
                "payload", Map.of("kind", "frame-reference", "reference", "frame:video-v1#frame-4")));
        var request = parse(wire);
        var unresolved = new MediaVisionSceneTextObservationV1.ResolvedSourceVersions(
                new MediaVisionSceneTextObservationV1.ResolvedArtifactVersion(
                        "video-source", "video-v1", "frame:video-v1#different-frame"),
                localFixtureResolvedVersions().input3());

        assertThatThrownBy(() -> MediaVisionSceneTextObservationV1.serializeContent(
                request, unresolved, OBSERVED_AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("frame reference is unresolved");
    }

    @Test
    void rejectsInvalidTimeRangesAndNonSchemaPayloadFields() {
        Map<String, Object> invalidRange = validRequest();
        Map<String, Object> input2 = readObject(invalidRange.get("input2"));
        Map<String, Object> payload = readObject(input2.get("payload"));
        Map<String, Object> timeRange = new LinkedHashMap<>(readObject(payload.get("timeRange")));
        timeRange.put("end", 10L);
        payload.put("timeRange", timeRange);
        assertThatThrownBy(() -> parse(invalidRange)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("start must be less than end");

        Map<String, Object> recognizedText = validRequest();
        Map<String, Object> textPayload = readObject(readObject(recognizedText.get("input3")).get("payload"));
        textPayload.put("recognizedText", "must-not-be-copied");
        assertThatThrownBy(() -> parse(recognizedText)).isInstanceOf(IllegalArgumentException.class);

        Map<String, Object> diPayload = validRequest();
        Map<String, Object> rawDi = readObject(readObject(diPayload.get("input3")).get("payload"));
        rawDi.put("result", Map.of("blocks", List.of("di-payload")));
        assertThatThrownBy(() -> parse(diPayload)).isInstanceOf(IllegalArgumentException.class);

        Map<String, Object> rawMedia = validRequest();
        Map<String, Object> video = readObject(readObject(rawMedia.get("input1")).get("payload"));
        video.put("mediaBytes", "c291cmNlLW1lZGlh");
        assertThatThrownBy(() -> parse(rawMedia)).isInstanceOf(IllegalArgumentException.class);

        Map<String, Object> mediaTypeTooLong = validRequest();
        Map<String, Object> document = readObject(readObject(mediaTypeTooLong.get("input3")).get("payload"));
        document.put("declaredMediaType", "application/" + "a".repeat(128));
        assertThatThrownBy(() -> parse(mediaTypeTooLong)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void preservesUnboundedNonnegativeIntegerTicksWithoutUnitConversion() throws Exception {
        Map<String, Object> wire = validRequest();
        Map<String, Object> input2 = readObject(wire.get("input2"));
        Map<String, Object> payload = readObject(input2.get("payload"));
        BigInteger start = new BigInteger("9223372036854775808");
        BigInteger end = start.add(BigInteger.TEN);
        payload.put("timeRange", Map.of(
                "start", start, "end", end, "clockDomainRef", "clock:source-v1"));
        var parsed = parse(wire);
        byte[] serialized = MediaVisionSceneTextObservationV1.serializeContent(
                parsed, localFixtureResolvedVersions(), OBSERVED_AT);
        Map<String, Object> content = read(serialized);
        Map<String, Object> contentInput2 = readObject(content.get("input2"));
        Map<String, Object> contentPayload = readObject(contentInput2.get("payload"));
        Map<String, Object> contentTimeRange = readObject(contentPayload.get("timeRange"));
        assertThat(new BigInteger(contentTimeRange.get("start").toString())).isEqualTo(start);
        assertThat(new BigInteger(contentTimeRange.get("end").toString())).isEqualTo(end);
    }

    @Test
    void rejectsContentLargerThanTheSourceDefinedByteLimit() {
        var request = parse(validRequest());
        byte[] oversized = new byte[MediaVisionSceneTextObservationV1.MAX_CONTENT_BYTES + 1];
        assertThatThrownBy(() -> MediaVisionSceneTextObservationV1.validateContent(
                oversized, request, OBSERVED_AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("65,536 bytes");
        assertThatThrownBy(() -> new MediaVisionSceneTextObservationV1.OutputReference(
                "observation-output", "observation-v1", oversized.length))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void serializerRejectsReferenceContentThatExceedsTheByteLimit() {
        Map<String, Object> wire = validRequest();
        wire.put("requestId", "a");
        Map<String, Object> input3 = readObject(wire.get("input3"));
        Map<String, Object> document = readObject(input3.get("payload"));
        document.remove("sourceRef");
        document.remove("declaredMediaType");
        document.remove("declaredByteLength");
        Map<String, Object> input2 = readObject(wire.get("input2"));
        Map<String, Object> payload = readObject(input2.get("payload"));
        payload.put("region", Map.of("coordinateSystemRef", "coordinates:source-v1",
                "coordinates", List.of(BigDecimal.ZERO, BigDecimal.ONE)));
        int baseRequestBytes = json(wire).length;
        int firstCoordinateDigits = MediaVisionSceneTextObservationV1.MAX_REQUEST_BYTES - baseRequestBytes + 1;
        payload.put("region", Map.of("coordinateSystemRef", "coordinates:source-v1",
                "coordinates", List.of(new BigDecimal("9".repeat(firstCoordinateDigits)), BigDecimal.ONE)));
        byte[] requestBytes = json(wire);
        assertThat(requestBytes.length).isEqualTo(MediaVisionSceneTextObservationV1.MAX_REQUEST_BYTES);
        var request = MediaVisionSceneTextObservationV1.parse(
                MediaVisionSceneTextObservationV1.CAPABILITY_REF,
                MediaVisionSceneTextObservationV1.OPERATION_REF,
                MediaVisionSceneTextObservationV1.OPERATION_VERSION,
                requestBytes);

        assertThatThrownBy(() -> MediaVisionSceneTextObservationV1.serializeContent(
                request, localFixtureResolvedVersions(), OBSERVED_AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exceeds 65,536 bytes");
    }

    private static MediaVisionSceneTextObservationV1.ValidatedRequest parse(Map<String, Object> request) {
        return MediaVisionSceneTextObservationV1.parse(
                MediaVisionSceneTextObservationV1.CAPABILITY_REF,
                MediaVisionSceneTextObservationV1.OPERATION_REF,
                MediaVisionSceneTextObservationV1.OPERATION_VERSION,
                json(request));
    }

    private static Map<String, Object> validRequest() {
        Map<String, Object> video = new LinkedHashMap<>();
        video.put("kind", "video");
        video.put("artifactId", "video-source");
        video.put("versionId", "video-v1");
        video.put("sourceRef", "media.domain.artifact-version:video-v1");

        Map<String, Object> input2Payload = new LinkedHashMap<>();
        input2Payload.put("timeRange", Map.of("start", 10L, "end", 20L, "clockDomainRef", "clock:source-v1"));
        input2Payload.put("region", Map.of("coordinateSystemRef", "coordinates:source-v1",
                "coordinates", List.of(new BigDecimal("0.10"), new BigDecimal("0.90"))));

        Map<String, Object> document = new LinkedHashMap<>();
        document.put("artifactId", "mdi-result");
        document.put("versionId", "mdi-v1");
        document.put("sourceRef", "media.domain.artifact-version:mdi-v1");
        document.put("declaredMediaType", "application/json");
        document.put("declaredByteLength", 128L);

        return new LinkedHashMap<>(Map.of(
                "requestId", "scene-text-request-1",
                "parameters", Map.of(),
                "input1", Map.of("artifactType", "video-or-frame-reference", "payload", video),
                "input2", Map.of("artifactType", "time-range-and-region-context", "payload", input2Payload),
                "input3", Map.of("artifactType", "public-document-intelligence-result-reference", "payload", document)));
    }

    /** Explicit fixture-only source-version resolver; not a production authority or currentness proof. */
    private static MediaVisionSceneTextObservationV1.ResolvedSourceVersions localFixtureResolvedVersions() {
        return new MediaVisionSceneTextObservationV1.ResolvedSourceVersions(
                new MediaVisionSceneTextObservationV1.ResolvedArtifactVersion(
                        "video-source", "video-v1", "media.domain.artifact-version:video-v1"),
                new MediaVisionSceneTextObservationV1.ResolvedArtifactVersion(
                        "mdi-result", "mdi-v1", "media.domain.artifact-version:mdi-v1"));
    }

    private static byte[] json(Object value) {
        return JSON.writeValueAsBytes(value);
    }

    private static Map<String, Object> read(byte[] json) throws Exception {
        return JSON.readValue(json, new TypeReference<>() { });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readObject(Object value) {
        return (Map<String, Object>) value;
    }
}
