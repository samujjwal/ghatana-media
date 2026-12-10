package com.ghatana.media.runtime;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaNativeLifecycleFeedRecordTest {
    private static final byte[] KEY = "native-feed-test-key-native-feed-test".getBytes(java.nio.charset.StandardCharsets.UTF_8);

    @Test
    void projectsP1JobDataIntoTheUnchangedPublicEnvelopeAndReusesAggregateAlias() {
        MediaLifecycleEvent source = new MediaLifecycleEvent(
                "event-job-1", "media.job.accepted", "tenant-1", "principal-1", "corr-1", "",
                "processing-job", "job-1", 1, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-1", "operationRef", "media.operation-slice.submit-job",
                        "admissionState", "ACCEPTED"));
        HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(KEY);

        MediaNativeLifecycleFeedRecord record = MediaNativeLifecycleFeedRecord.fromInternal(source, redactor);

        assertThat(record.recordVersion()).isEqualTo(1);
        assertThat(record.event().aggregateType()).isEqualTo("job");
        assertThat(record.event().aggregateRef()).isEqualTo(redactor.redact("aggregate", "job-1"));
        assertThat(record.data()).containsEntry("jobId", record.event().aggregateRef())
                .containsEntry("operationRef", "media.operation-slice.submit-job")
                .containsEntry("admissionState", "ACCEPTED");
        assertThat(record.event().toPayload().keySet()).containsExactlyInAnyOrder(
                "schemaVersion", "eventRef", "eventType", "tenantRef", "principalRef", "correlationRef",
                "causationRef", "aggregateType", "aggregateRef", "aggregateVersion", "classification",
                "occurredAt", "appendFinality", "terminalReadbackRequired");
        assertThat(record.toPayload().keySet()).containsExactlyInAnyOrder("recordVersion", "event", "data");
    }

    @Test
    void publicConstructorCannotBypassTheTypedPayloadSchemaOrRetainMutableNestedData() {
        HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(KEY);
        MediaLifecycleEvent acceptedSource = new MediaLifecycleEvent(
                "event-constructor-accepted", "media.job.accepted", "tenant-1", "principal-1", "corr-1", "",
                "processing-job", "job-constructor", 1, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-constructor", "operationRef", "media.operation-slice.submit-job",
                        "admissionState", "ACCEPTED"));
        MediaNativeLifecycleFeedRecord accepted = MediaNativeLifecycleFeedRecord.fromInternal(acceptedSource, redactor);

        Map<String, Object> extraField = new java.util.LinkedHashMap<>(accepted.data());
        extraField.put("providerToken", "must-not-pass");
        assertThatThrownBy(() -> new MediaNativeLifecycleFeedRecord(1, accepted.event(), extraField))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("fields");

        Map<String, Object> rawAggregate = new java.util.LinkedHashMap<>(accepted.data());
        rawAggregate.put("jobId", "job-constructor");
        assertThatThrownBy(() -> new MediaNativeLifecycleFeedRecord(1, accepted.event(), rawAggregate))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("redacted-ID format");

        String attemptId = "media-attempt-v1:" + "f".repeat(64);
        String outputRef = new MediaArtifactVersionReference("constructor-output", "av1_" + "e".repeat(36))
                .canonicalRef();
        MediaLifecycleEvent completedSource = new MediaLifecycleEvent(
                "event-constructor-completed", "media.job.completed", "tenant-1", "principal-1", "corr-2", "",
                "processing-job", "job-constructor-completed", 2, "INTERNAL", Instant.parse("2026-01-01T00:00:01Z"),
                Map.of("jobId", "job-constructor-completed", "attemptId", attemptId, "jobState", "COMPLETED",
                        "outputVersionRefs", List.of(outputRef),
                        "transcodeResult", Map.of("operationRef", "media.deliver.transcode",
                                "artifactType", "DELIVERY_PACKAGE",
                                "result", Map.of("kind", "DELIVERY_PACKAGE", "artifactVersionRef", outputRef))));
        MediaNativeLifecycleFeedRecord projected = MediaNativeLifecycleFeedRecord.fromInternal(completedSource, redactor);
        String outputAlias = redactor.redact("output-version", outputRef);
        Map<String, Object> nestedResult = new java.util.LinkedHashMap<>(Map.of(
                "kind", "DELIVERY_PACKAGE", "artifactVersionRef", outputAlias));
        Map<String, Object> nestedTranscode = new java.util.LinkedHashMap<>(Map.of(
                "operationRef", "media.deliver.transcode", "artifactType", "DELIVERY_PACKAGE",
                "result", nestedResult));
        Map<String, Object> completedData = new java.util.LinkedHashMap<>(projected.data());
        completedData.put("transcodeResult", nestedTranscode);

        MediaNativeLifecycleFeedRecord defensiveCopy =
                new MediaNativeLifecycleFeedRecord(1, projected.event(), completedData);
        nestedResult.put("artifactVersionRef", "raw-artifact-version");

        Map<?, ?> frozenTranscode = (Map<?, ?>) defensiveCopy.data().get("transcodeResult");
        Map<?, ?> frozenResult = (Map<?, ?>) frozenTranscode.get("result");
        assertThat(frozenResult.get("artifactVersionRef")).isEqualTo(outputAlias);
    }

    @Test
    void rejectsUnknownP1PayloadFieldsAndAggregateIdentityMismatch() {
        HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(KEY);
        MediaLifecycleEvent extra = new MediaLifecycleEvent(
                "event-job-2", "media.job.accepted", "tenant-1", "principal-1", "corr-1", "",
                "processing-job", "job-2", 1, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-2", "operationRef", "media.operation-slice.submit-job",
                        "admissionState", "ACCEPTED", "unexpected", "value"));
        assertThatThrownBy(() -> MediaNativeLifecycleFeedRecord.fromInternal(extra, redactor))
                .isInstanceOf(IllegalArgumentException.class);

        MediaLifecycleEvent mismatch = new MediaLifecycleEvent(
                "event-job-3", "media.job.accepted", "tenant-1", "principal-1", "corr-1", "",
                "processing-job", "job-3", 1, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-other", "operationRef", "media.operation-slice.submit-job",
                        "admissionState", "ACCEPTED"));
        assertThatThrownBy(() -> MediaNativeLifecycleFeedRecord.fromInternal(mismatch, redactor))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMissingRequiredPublicIdentityAndUnknownAggregateMapping() {
        assertThatThrownBy(() -> new MediaLifecycleEvent(
                "event-job-4", "media.job.accepted", "tenant-1", "principal-1", "", "",
                "processing-job", "job-4", 1, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-4", "operationRef", "media.operation-slice.submit-job",
                        "admissionState", "ACCEPTED")))
                .isInstanceOf(IllegalArgumentException.class);

        MediaLifecycleEvent unknownAggregate = new MediaLifecycleEvent(
                "event-job-5", "media.job.accepted", "tenant-1", "principal-1", "corr-1", "",
                "unknown", "job-5", 1, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-5", "operationRef", "media.operation-slice.submit-job",
                        "admissionState", "ACCEPTED"));
        assertThatThrownBy(() -> MediaNativeLifecycleFeedRecord.fromInternal(
                unknownAggregate, new HmacMediaLifecycleIdentifierRedactor(KEY)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsUnregisteredTypesAndOutOfContractSizes() {
        HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(KEY);
        long maximumBytes = MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES;
        MediaLifecycleEvent badUpload = new MediaLifecycleEvent(
                "event-upload", "media.upload.started", "tenant-1", "principal-1", "corr-1", "",
                "upload", "upload-1", 1, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("uploadId", "upload-1", "expectedByteLength", maximumBytes + 1,
                        "declaredMediaType", "not-a-media-type"));
        assertThatThrownBy(() -> MediaNativeLifecycleFeedRecord.fromInternal(badUpload, redactor))
                .isInstanceOf(IllegalArgumentException.class);

        MediaLifecycleEvent badStream = new MediaLifecycleEvent(
                "event-stream", "media.stream.opened", "tenant-1", "principal-1", "corr-1", "",
                "stream-session", "stream-1", 1, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("streamSessionId", "stream-1", "streamKind", "UNKNOWN", "streamState", "OPEN"));
        assertThatThrownBy(() -> MediaNativeLifecycleFeedRecord.fromInternal(badStream, redactor))
                .isInstanceOf(IllegalArgumentException.class);

        MediaLifecycleEvent badFailure = new MediaLifecycleEvent(
                "event-failed", "media.job.failed", "tenant-1", "principal-1", "corr-1", "",
                "processing-job", "job-6", 2, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-6", "attemptId", "attempt-1", "jobState", "FAILED",
                        "failureCode", "provider said no"));
        assertThatThrownBy(() -> MediaNativeLifecycleFeedRecord.fromInternal(badFailure, redactor))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsNonCanonicalAcceptedOperationReference() {
        MediaLifecycleEvent badAccepted = new MediaLifecycleEvent(
                "event-job-7", "media.job.accepted", "tenant-1", "principal-1", "corr-1", "",
                "processing-job", "job-7", 1, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-7", "operationRef", "made-up.operation", "admissionState", "ACCEPTED"));
        assertThatThrownBy(() -> MediaNativeLifecycleFeedRecord.fromInternal(
                badAccepted, new HmacMediaLifecycleIdentifierRedactor(KEY)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void acceptsSignedFeedTokensUpToVerifierLimitAndRejectsLongerTokens() {
        MediaLifecycleEvent source = new MediaLifecycleEvent(
                "event-token-boundary", "media.job.accepted", "tenant-1", "principal-1", "corr-1", "",
                "processing-job", "job-token-boundary", 1, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-token-boundary", "operationRef", "media.operation-slice.submit-job",
                        "admissionState", "ACCEPTED"));
        MediaNativeLifecycleFeedRecord record = MediaNativeLifecycleFeedRecord.fromInternal(
                source, new HmacMediaLifecycleIdentifierRedactor(KEY));
        String maximumToken = "x".repeat(16_384);

        MediaNativeLifecycleFeedContracts.FeedPage page = new MediaNativeLifecycleFeedContracts.FeedPage(
                java.util.List.of(new MediaNativeLifecycleFeedContracts.FeedRecord(1, record)),
                0, "", maximumToken);

        assertThat(page.deliveryReceipt()).hasSize(16_384);
        assertThatThrownBy(() -> new MediaNativeLifecycleFeedContracts.FeedPage(
                java.util.List.of(new MediaNativeLifecycleFeedContracts.FeedRecord(1, record)),
                0, "", maximumToken + "x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("deliveryReceipt must be bounded");
        assertThatThrownBy(() -> new MediaNativeLifecycleFeedContracts.FeedPage(
                java.util.List.of(), 0, maximumToken + "x", ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nextCursor must be bounded");
    }

    @Test
    void projectsCancellationRequestAsNonfinalWithPurposeRedactedRequestIdentity() {
        HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(KEY);
        String cancellationRequestId = "cancel-request-1";
        MediaLifecycleEvent source = new MediaLifecycleEvent(
                "event-cancel-request-1", "media.job.cancel_requested", "tenant-1", "principal-1",
                "corr-1", "request-origin-1", "processing-job", "job-1", 7, "INTERNAL",
                Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-1", "cancellationRequestId", cancellationRequestId,
                        "cancellationDisposition", "REQUESTED_NOT_FINAL"));

        MediaNativeLifecycleFeedRecord record = MediaNativeLifecycleFeedRecord.fromInternal(source, redactor);

        assertThat(record.event().appendFinality()).isEqualTo(MediaPublicLifecycleEvent.AppendFinality.NON_FINAL_APPEND);
        assertThat(record.event().terminalReadbackRequired()).isFalse();
        assertThat(record.event().aggregateRef()).isEqualTo(redactor.redact("aggregate", "job-1"));
        assertThat(record.data()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "jobId", record.event().aggregateRef(),
                "cancellationRequestId", redactor.redact("cancellation-request", cancellationRequestId),
                "cancellationDisposition", "REQUESTED_NOT_FINAL"));
        assertThat(record.data()).doesNotContainValue(cancellationRequestId).doesNotContainKey("attemptId");
        assertThat(record.event().causationRef()).isEqualTo(redactor.redact("causation", "request-origin-1"));
    }

    @Test
    void terminalFailedAndCancelledRecordsAllowOmittedAttemptOnlyForNoAttemptSourceCase() {
        HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(KEY);
        MediaLifecycleEvent cancelledBeforeDispatch = new MediaLifecycleEvent(
                "event-cancelled-no-attempt", "media.job.cancelled", "tenant-1", "principal-1", "corr-1", "",
                "processing-job", "job-8", 2, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-8", "cancellationDisposition", "CONFIRMED_CANCELLED"));
        MediaNativeLifecycleFeedRecord cancelled = MediaNativeLifecycleFeedRecord.fromInternal(
                cancelledBeforeDispatch, redactor);
        assertThat(cancelled.data()).containsEntry("jobId", cancelled.event().aggregateRef())
                .containsEntry("cancellationDisposition", "CONFIRMED_CANCELLED")
                .doesNotContainKey("attemptId");

        MediaLifecycleEvent failedBeforeDispatch = new MediaLifecycleEvent(
                "event-failed-no-attempt", "media.job.failed", "tenant-1", "principal-1", "corr-1", "",
                "processing-job", "job-9", 2, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-9", "jobState", "FAILED", "failureCode", "INPUT_UNAVAILABLE"));
        MediaNativeLifecycleFeedRecord failed = MediaNativeLifecycleFeedRecord.fromInternal(failedBeforeDispatch, redactor);
        assertThat(failed.data()).containsEntry("jobId", failed.event().aggregateRef())
                .containsEntry("jobState", "FAILED")
                .containsEntry("failureCode", "INPUT_UNAVAILABLE")
                .doesNotContainKey("attemptId");
    }

    @Test
    void optionalTerminalAttemptIdStillRequiresAValidOpaqueIdentityWhenPresent() {
        MediaLifecycleEvent event = new MediaLifecycleEvent(
                "event-failed-attempt", "media.job.failed", "tenant-1", "principal-1", "corr-1", "",
                "processing-job", "job-10", 2, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-10", "attemptId", "media-attempt-v1:" + "a".repeat(64),
                        "jobState", "FAILED", "failureCode", "PROVIDER_FAILED"));
        MediaNativeLifecycleFeedRecord record = MediaNativeLifecycleFeedRecord.fromInternal(event,
                new HmacMediaLifecycleIdentifierRedactor(KEY));
        assertThat(record.data()).containsEntry("attemptId",
                new HmacMediaLifecycleIdentifierRedactor(KEY).redact("attempt", "media-attempt-v1:" + "a".repeat(64)));
    }

    @Test
    void artifactCompletedRedactsPersistedOpaqueVersionAndRejectsDigestIdentity() {
        HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(KEY);
        String versionId = "av1_" + "d".repeat(36);
        MediaLifecycleEvent event = new MediaLifecycleEvent(
                "event-artifact-completed", "media.artifact.completed", "tenant-1", "principal-1", "corr-1", "",
                "artifact", "artifact-1", 1, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("artifactId", "artifact-1", "artifactVersionId", versionId, "byteLength", 12));

        assertThat(MediaNativeLifecycleFeedRecord.fromInternal(event, redactor).data())
                .containsEntry("artifactVersionId", redactor.redact("artifact-version", versionId))
                .doesNotContainValue(versionId);

        MediaLifecycleEvent digestIdentity = new MediaLifecycleEvent(
                "event-artifact-digest", "media.artifact.completed", "tenant-1", "principal-1", "corr-2", "",
                "artifact", "artifact-2", 1, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("artifactId", "artifact-2", "artifactVersionId", "sha256:" + "e".repeat(64),
                        "byteLength", 12));
        assertThatThrownBy(() -> MediaNativeLifecycleFeedRecord.fromInternal(digestIdentity, redactor))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("opaque non-digest");
    }

    @Test
    void acceptsServiceMaximumUploadAndArtifactLengthsAndRejectsValuesAboveTheLimit() {
        HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(KEY);
        long maximumBytes = MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES;
        MediaLifecycleEvent uploadAtLimit = new MediaLifecycleEvent(
                "event-upload-limit", "media.upload.started", "tenant-1", "principal-1", "corr-1", "",
                "upload", "upload-limit", 1, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("uploadId", "upload-limit", "expectedByteLength", maximumBytes));
        assertThat(MediaNativeLifecycleFeedRecord.fromInternal(uploadAtLimit, redactor).data())
                .containsEntry("expectedByteLength", maximumBytes);

        MediaLifecycleEvent artifactAtLimit = new MediaLifecycleEvent(
                "event-artifact-limit", "media.artifact.completed", "tenant-1", "principal-1", "corr-1", "",
                "artifact", "artifact-limit", 1, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("artifactId", "artifact-limit", "artifactVersionId", "av1_" + "d".repeat(36),
                        "byteLength", maximumBytes));
        assertThat(MediaNativeLifecycleFeedRecord.fromInternal(artifactAtLimit, redactor).data())
                .containsEntry("byteLength", maximumBytes);

        MediaLifecycleEvent uploadAboveLimit = new MediaLifecycleEvent(
                "event-upload-over-limit", "media.upload.started", "tenant-1", "principal-1", "corr-1", "",
                "upload", "upload-over-limit", 1, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("uploadId", "upload-over-limit", "expectedByteLength", maximumBytes + 1));
        assertThatThrownBy(() -> MediaNativeLifecycleFeedRecord.fromInternal(uploadAboveLimit, redactor))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Media artifact size limit");

        MediaLifecycleEvent artifactAboveLimit = new MediaLifecycleEvent(
                "event-artifact-over-limit", "media.artifact.completed", "tenant-1", "principal-1", "corr-1", "",
                "artifact", "artifact-over-limit", 1, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("artifactId", "artifact-over-limit", "artifactVersionId", "av1_" + "e".repeat(36),
                        "byteLength", maximumBytes + 1));
        assertThatThrownBy(() -> MediaNativeLifecycleFeedRecord.fromInternal(artifactAboveLimit, redactor))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Media artifact size limit");
    }

    @Test
    void completedEventAcceptsAnExplicitEmptyOutputSetAndRedactsCanonicalArtifactVersions() {
        HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(KEY);
        String attemptId = "media-attempt-v1:" + "b".repeat(64);
        String output = new MediaArtifactVersionReference("artifact:render/one", "av1_" + "c".repeat(36))
                .canonicalRef();
        MediaLifecycleEvent empty = new MediaLifecycleEvent(
                "event-completed-empty", "media.job.completed", "tenant-1", "principal-1", "corr-1", "",
                "processing-job", "job-11", 3, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-11", "attemptId", attemptId, "jobState", "COMPLETED",
                        "outputVersionRefs", java.util.List.of()));
        MediaLifecycleEvent withOutput = new MediaLifecycleEvent(
                "event-completed-output", "media.job.completed", "tenant-1", "principal-1", "corr-1", "",
                "processing-job", "job-12", 3, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-12", "attemptId", attemptId, "jobState", "COMPLETED",
                        "outputVersionRefs", java.util.List.of(output)));

        assertThat(MediaNativeLifecycleFeedRecord.fromInternal(empty, redactor).data())
                .containsEntry("outputVersionRefs", java.util.List.of());
        assertThat(MediaNativeLifecycleFeedRecord.fromInternal(withOutput, redactor).data())
                .containsEntry("outputVersionRefs", java.util.List.of(redactor.redact("output-version", output)));

        MediaLifecycleEvent unsorted = new MediaLifecycleEvent(
                "event-completed-unsorted", "media.job.completed", "tenant-1", "principal-1", "corr-1", "",
                "processing-job", "job-13", 3, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-13", "attemptId", attemptId, "jobState", "COMPLETED",
                        "outputVersionRefs", java.util.List.of(output, output)));
        assertThatThrownBy(() -> MediaNativeLifecycleFeedRecord.fromInternal(unsorted, redactor))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unique and canonically ordered");
    }

    @Test
    void completedTranscodeVariantsRedactTheirReferencesWithDifferentPurposes() {
        HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(KEY);
        String attemptId = "media-attempt-v1:" + "f".repeat(64);
        String outputRef = new MediaArtifactVersionReference("transcode-output", "av1_" + "e".repeat(36))
                .canonicalRef();
        Map<String, Object> packageResult = Map.of(
                "operationRef", "media.deliver.transcode",
                "artifactType", "DELIVERY_PACKAGE",
                "result", Map.of("kind", "DELIVERY_PACKAGE", "artifactVersionRef", outputRef));
        MediaLifecycleEvent packageEvent = new MediaLifecycleEvent(
                "event-transcode-package", "media.job.completed", "tenant-1", "principal-1", "corr-package", "",
                "processing-job", "job-transcode-package", 3, "INTERNAL", Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-transcode-package", "attemptId", attemptId, "jobState", "COMPLETED",
                        "outputVersionRefs", java.util.List.of(outputRef), "transcodeResult", packageResult));

        MediaNativeLifecycleFeedRecord projectedPackage = MediaNativeLifecycleFeedRecord.fromInternal(
                packageEvent, redactor);
        @SuppressWarnings("unchecked") Map<String, Object> publicPackage =
                (Map<String, Object>) projectedPackage.data().get("transcodeResult");
        @SuppressWarnings("unchecked") Map<String, Object> publicPackageResult =
                (Map<String, Object>) publicPackage.get("result");
        assertThat(publicPackageResult.get("artifactVersionRef"))
                .isEqualTo(redactor.redact("output-version", outputRef));
        assertThat(projectedPackage.data().get("outputVersionRefs"))
                .isEqualTo(java.util.List.of(publicPackageResult.get("artifactVersionRef")));

        String noPackageRef = "media-transcode-no-package:v1:" + attemptId;
        Map<String, Object> noPackageResult = Map.of(
                "operationRef", "media.deliver.transcode",
                "artifactType", "EXPLICIT_DELIVERY_OUTCOME",
                "result", Map.of("kind", "EXPLICIT_DELIVERY_OUTCOME", "reference", noPackageRef,
                        "disposition", "NO_RECONSTRUCTION_OR_INFERENCE"));
        MediaLifecycleEvent noPackageEvent = new MediaLifecycleEvent(
                "event-transcode-no-package", "media.job.completed", "tenant-1", "principal-1", "corr-no-package", "",
                "processing-job", "job-transcode-no-package", 3, "INTERNAL",
                Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-transcode-no-package", "attemptId", attemptId, "jobState", "COMPLETED",
                        "outputVersionRefs", java.util.List.of(), "transcodeResult", noPackageResult));

        MediaNativeLifecycleFeedRecord projectedNoPackage = MediaNativeLifecycleFeedRecord.fromInternal(
                noPackageEvent, redactor);
        @SuppressWarnings("unchecked") Map<String, Object> publicNoPackage =
                (Map<String, Object>) projectedNoPackage.data().get("transcodeResult");
        @SuppressWarnings("unchecked") Map<String, Object> publicNoPackageResult =
                (Map<String, Object>) publicNoPackage.get("result");
        assertThat(publicNoPackageResult.get("reference")).isEqualTo(redactor.redact("transcode-result", noPackageRef));
        assertThat(publicNoPackageResult.get("disposition")).isEqualTo("NO_RECONSTRUCTION_OR_INFERENCE");
        assertThat(projectedNoPackage.data().get("outputVersionRefs")).isEqualTo(java.util.List.of());
    }

    @Test
    void rejectsTranscodeVariantReferenceOrManifestMismatch() {
        HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(KEY);
        String attemptId = "media-attempt-v1:" + "f".repeat(64);
        String outputRef = new MediaArtifactVersionReference("transcode-output", "av1_" + "e".repeat(36))
                .canonicalRef();
        MediaLifecycleEvent mismatchedPackage = new MediaLifecycleEvent(
                "event-transcode-mismatch", "media.job.completed", "tenant-1", "principal-1", "corr-mismatch", "",
                "processing-job", "job-transcode-mismatch", 3, "INTERNAL",
                Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-transcode-mismatch", "attemptId", attemptId, "jobState", "COMPLETED",
                        "outputVersionRefs", java.util.List.of(outputRef),
                        "transcodeResult", Map.of("operationRef", "media.deliver.transcode",
                                "artifactType", "DELIVERY_PACKAGE",
                                "result", Map.of("kind", "DELIVERY_PACKAGE", "artifactVersionRef",
                                        new MediaArtifactVersionReference("other-output", "av1_" + "d".repeat(36))
                                                .canonicalRef()))));
        assertThatThrownBy(() -> MediaNativeLifecycleFeedRecord.fromInternal(mismatchedPackage, redactor))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not match outputVersionRefs");

        MediaLifecycleEvent badNoPackage = new MediaLifecycleEvent(
                "event-transcode-bad-empty", "media.job.completed", "tenant-1", "principal-1", "corr-bad-empty", "",
                "processing-job", "job-transcode-bad-empty", 3, "INTERNAL",
                Instant.parse("2026-01-01T00:00:00Z"),
                Map.of("jobId", "job-transcode-bad-empty", "attemptId", attemptId, "jobState", "COMPLETED",
                        "outputVersionRefs", java.util.List.of(outputRef),
                        "transcodeResult", Map.of("operationRef", "media.deliver.transcode",
                                "artifactType", "EXPLICIT_DELIVERY_OUTCOME",
                                "result", Map.of("kind", "EXPLICIT_DELIVERY_OUTCOME",
                                        "reference", "media-transcode-no-package:v1:" + attemptId,
                                        "disposition", "NO_RECONSTRUCTION_OR_INFERENCE"))));
        assertThatThrownBy(() -> MediaNativeLifecycleFeedRecord.fromInternal(badNoPackage, redactor))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty artifact manifest");
    }
}
