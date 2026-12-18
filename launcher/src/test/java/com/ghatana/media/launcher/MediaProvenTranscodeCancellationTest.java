package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderSubmission;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MediaProvenTranscodeCancellationTest {
    private static final String FINGERPRINT = "a".repeat(64);

    private static ProcessingJob job(Map<String, Object> result) {
        return job(result, FINGERPRINT, true);
    }

    private static ProcessingJob job(Map<String, Object> result, String fingerprint, boolean typed) {
        return new ProcessingJob("job", "submit", "tenant", "principal", "source", JobType.TRANSCODE,
                "provider", JobStatus.RUNNING, Instant.now(), Instant.now(), null, result, "", 3,
                "sha256:" + "b".repeat(64), fingerprint, typed ? MediaTranscodeSubmissionSnapshot.OPERATION_REF : null,
                typed ? MediaTranscodeSubmissionSnapshot.OPERATION_VERSION : null);
    }

    private static ProcessingAttempt attempt(String jobId) {
        return new ProcessingAttempt("tenant", jobId, "submit", 1, 1, FINGERPRINT, "provider", "operation", "receipt",
                AttemptFinality.UNKNOWN, "", "", null);
    }

    private static ProviderSubmission proof(String operation, String receipt) {
        return new ProviderSubmission(AttemptFinality.NO_EFFECT_PROVEN, operation, receipt, Map.of(),
                "c".repeat(64), Instant.now());
    }

    private static Map<String, Object> request() {
        return Map.of("cancellationRequest", cancellation());
    }

    private static Map<String, Object> cancellation() {
        return Map.of("operationRef", "media.operation-slice.cancel-job", "state", "CANCEL_REQUESTED",
                "requestId", "cancel", "expectedJobVersion", 2, "reason", "USER_REQUEST",
                "requestFingerprint", "e1866ee57e6197a2e8d3959710f6ca6aefc35886c778947cfccbfe08e5a1c81b");
    }

    @Test void onlyTheOriginalDirectCommandCanProveTheStop() {
        var proof = proof("operation", "receipt");
        for (var changed : java.util.List.<Map<String, Object>>of(
                Map.of("requestId", "other"), Map.of("reason", "ADMINISTRATIVE_STOP"),
                Map.of("expectedJobVersion", 1), Map.of("expectedJobVersion", 3L),
                Map.of("expectedJobVersion", 2.0), Map.of("requestFingerprint", "d".repeat(64)),
                Map.of("parentCancellationCause", Map.of("parentJobId", "another")))) {
            var command = new java.util.HashMap<>(cancellation());
            command.putAll(changed);
            var value = job(Map.of("cancellationRequest", command), "sha256:" + FINGERPRINT, true);
            assertThat(MediaRuntime.provenTranscodeCancellation(value, attempt("job"), proof, true, true)).isFalse();
        }
    }

    @Test void onlyExactPersistedCancellationAndProviderProofCanSkipSubmitDelegation() {
        checkProof(job(request()));
        checkProof(job(request(), "sha256:" + FINGERPRINT, true));
    }

    @Test void onlyCanonicalFirstAttemptMayMatchTaggedSubmissionDigest() {
        var proof = proof("operation", "receipt");
        for (String invalid : new String[]{"sha256:" + "b".repeat(64), "SHA256:" + FINGERPRINT,
                "sha256:sha256:" + FINGERPRINT, "sha256:" + FINGERPRINT.substring(1)}) {
            assertThat(MediaRuntime.provenTranscodeCancellation(job(request(), invalid, true),
                    attempt("job"), proof, true, true)).isFalse();
        }
        String tagged = "sha256:" + FINGERPRINT;
        assertThat(MediaRuntime.provenTranscodeCancellation(job(request(), tagged, false),
                attempt("job"), proof, true, true)).isFalse();
        var retry = new ProcessingAttempt("tenant", "job", "submit", 2, 1, FINGERPRINT, "provider",
                "operation", "receipt", AttemptFinality.UNKNOWN, "", "", null);
        assertThat(MediaRuntime.provenTranscodeCancellation(job(request(), tagged, true),
                retry, proof, true, true)).isFalse();
        assertThat(MediaRuntime.provenTranscodeCancellation(job(Map.of(), tagged, true),
                attempt("job"), proof, true, true)).isFalse();
    }

    private static void checkProof(ProcessingJob job) {
        var attempt = attempt("job");
        var proof = proof("operation", "receipt");
        assertThat(MediaRuntime.provenTranscodeCancellation(job, attempt, proof, true, true)).isTrue();
        assertThat(MediaRuntime.provenTranscodeCancellation(job, attempt, proof, false, true)).isFalse();
        assertThat(MediaRuntime.provenTranscodeCancellation(job, attempt, proof, true, false)).isFalse();
        assertThat(MediaRuntime.provenTranscodeCancellation(job, attempt("another-job"), proof, true, true)).isFalse();
        assertThat(MediaRuntime.provenTranscodeCancellation(job, attempt, proof("other", "receipt"), true, true)).isFalse();
        assertThat(MediaRuntime.provenTranscodeCancellation(job, attempt, proof("operation", "other"), true, true)).isFalse();
        assertThat(MediaRuntime.provenTranscodeCancellation(job(Map.of()), attempt, proof, true, true)).isFalse();
        assertThat(MediaRuntime.provenTranscodeCancellation(job(Map.of("cancellationRequest", Map.of(
                "operationRef", "other", "state", "CANCEL_REQUESTED", "requestId", "cancel",
                "requestFingerprint", "d".repeat(64)))), attempt, proof, true, true)).isFalse();
        var success = new ProviderSubmission(AttemptFinality.SUCCEEDED, "operation", "receipt", Map.of(),
                "c".repeat(64), Instant.now());
        assertThat(MediaRuntime.provenTranscodeCancellation(job, attempt, success, true, true)).isFalse();
    }
}
