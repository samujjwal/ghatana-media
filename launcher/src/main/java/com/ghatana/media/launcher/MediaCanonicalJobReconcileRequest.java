package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaJobRequestFingerprint;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Closed request shape for the DEV_ONLY recovered transcode outcome operation. */
record MediaCanonicalJobReconcileRequest(String jobId, String requestId, long expectedJobVersion) {
    private static final long MAX_EXPECTED_JOB_VERSION = 9_007_199_254_740_991L;
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}");
    private static final ObjectMapper JSON = JsonMapper.builder(
                    JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    MediaCanonicalJobReconcileRequest {
        if (jobId == null || !IDENTIFIER.matcher(jobId).matches()) {
            throw new IllegalArgumentException("Reconciliation jobId must be an opaque job ID");
        }
        if (requestId == null || !REQUEST_ID.matcher(requestId).matches()) {
            throw new IllegalArgumentException("Reconciliation requestId must be an opaque request ID");
        }
        if (expectedJobVersion < 1 || expectedJobVersion > MAX_EXPECTED_JOB_VERSION) {
            throw new IllegalArgumentException("Reconciliation expectedJobVersion must be a positive safe integer");
        }
    }

    static MediaCanonicalJobReconcileRequest parse(String jobId, byte[] body) throws IOException {
        if (body == null) throw new IllegalArgumentException("Reconciliation request body is required");
        Map<String, Object> fields = JSON.readValue(body, new TypeReference<>() { });
        if (fields == null || !fields.keySet().equals(Set.of("requestId", "expectedJobVersion"))) {
            throw new IllegalArgumentException("Reconciliation body requires only requestId and expectedJobVersion");
        }
        if (!(fields.get("requestId") instanceof String requestId)) {
            throw new IllegalArgumentException("Reconciliation requestId must be an opaque request ID");
        }
        Object version = fields.get("expectedJobVersion");
        if (!(version instanceof Integer || version instanceof Long)) {
            throw new IllegalArgumentException("Reconciliation expectedJobVersion must be a positive safe integer");
        }
        return new MediaCanonicalJobReconcileRequest(jobId, requestId, ((Number) version).longValue());
    }

    /** Binds the exact command to owner-resolved immutable references after host authorization. */
    String fingerprint(String tenantId, String principalId, String acceptedRequestSnapshotRef,
                       String originalSubmitRequestId, String originalSubmissionFingerprint, String resolvedAttemptId) {
        return MediaJobRequestFingerprint.computeReconciliation(tenantId, principalId, jobId, requestId,
                expectedJobVersion, acceptedRequestSnapshotRef, originalSubmitRequestId,
                originalSubmissionFingerprint, resolvedAttemptId);
    }
}
