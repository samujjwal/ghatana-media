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
        return new ProcessingJob("job", "submit", "tenant", "principal", "source", JobType.TRANSCODE,
                "provider", JobStatus.RUNNING, Instant.now(), Instant.now(), null, result, "", 3,
                "sha256:" + "b".repeat(64), FINGERPRINT, MediaTranscodeSubmissionSnapshot.OPERATION_REF,
                MediaTranscodeSubmissionSnapshot.OPERATION_VERSION);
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
        return Map.of("cancellationRequest", Map.of("operationRef", "media.operation-slice.cancel-job",
                "state", "CANCEL_REQUESTED", "requestId", "cancel", "requestFingerprint", "d".repeat(64)));
    }

    @Test void onlyExactPersistedCancellationAndProviderProofCanSkipSubmitDelegation() {
        var job = job(request());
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
