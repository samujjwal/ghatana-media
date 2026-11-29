package com.ghatana.media.runtime;

import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CanonicalTargetOperationBindingTest {
    private static final String OPERATION_REF = "media.operation.capability.media-vision-detect";

    @Test
    void requestCarriesExactTargetOperationPairOutsideParameters() {
        ProcessingJobRequest request = new ProcessingJobRequest(
                "request-1", "tenant-1", "principal-1", "correlation-1", "artifact-1", null,
                JobType.VISION, "provider", Map.of(), MediaGovernanceContext.compatibilityDefault(),
                OPERATION_REF, 1L);

        assertThat(request.canonicalTargetOperationRef()).isEqualTo(OPERATION_REF);
        assertThat(request.canonicalTargetOperationVersion()).isEqualTo(1L);
        assertThat(request.parameters()).isEmpty();
    }

    @Test
    void historicalConstructorLeavesBindingAbsent() {
        ProcessingJobRequest request = new ProcessingJobRequest(
                "request-1", "tenant-1", "principal-1", "correlation-1", "artifact-1", null,
                JobType.MULTIMODAL, "provider", Map.of(), MediaGovernanceContext.compatibilityDefault());

        assertThat(request.canonicalTargetOperationRef()).isNull();
        assertThat(request.canonicalTargetOperationVersion()).isNull();
    }

    @Test
    void requestRejectsPartialOrOutOfScopeBinding() {
        assertThatThrownBy(() -> new ProcessingJobRequest(
                "request-1", "tenant-1", "principal-1", "correlation-1", "artifact-1", null,
                JobType.VISION, "provider", Map.of(), MediaGovernanceContext.compatibilityDefault(),
                OPERATION_REF, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProcessingJobRequest(
                "request-1", "tenant-1", "principal-1", "correlation-1", "artifact-1", null,
                JobType.TRANSCODE, "provider", Map.of(), MediaGovernanceContext.compatibilityDefault(),
                OPERATION_REF, 1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProcessingJobRequest(
                "request-1", "tenant-1", "principal-1", "correlation-1", "artifact-1", null,
                JobType.VISION, "provider", Map.of(), MediaGovernanceContext.compatibilityDefault(),
                " " + OPERATION_REF, 1L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void persistedJobCarriesSamePairAndLegacyConstructorStaysUnmapped() {
        ProcessingJob bound = job(OPERATION_REF, 1L);
        ProcessingJob legacy = new ProcessingJob(
                "job-1", "request-1", "tenant-1", "principal-1", "artifact-1", JobType.VISION,
                "provider", JobStatus.ACCEPTED, Instant.parse("2026-01-01T00:00:00Z"), null, null,
                Map.of(), "", 1, "", "fingerprint");

        assertThat(bound.canonicalTargetOperationRef()).isEqualTo(OPERATION_REF);
        assertThat(bound.canonicalTargetOperationVersion()).isEqualTo(1L);
        assertThat(legacy.canonicalTargetOperationRef()).isNull();
        assertThat(legacy.canonicalTargetOperationVersion()).isNull();
    }

    @Test
    void persistedJobRejectsUnpairedBinding() {
        assertThatThrownBy(() -> job(OPERATION_REF, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ProcessingJob job(String operationRef, Long operationVersion) {
        return new ProcessingJob(
                "job-1", "request-1", "tenant-1", "principal-1", "artifact-1", JobType.VISION,
                "provider", JobStatus.ACCEPTED, Instant.parse("2026-01-01T00:00:00Z"), null, null,
                Map.of(), "", 1, "", "fingerprint", operationRef, operationVersion);
    }
}
