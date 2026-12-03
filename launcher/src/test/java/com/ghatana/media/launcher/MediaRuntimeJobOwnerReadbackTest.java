package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MediaRuntimeJobOwnerReadbackTest {
    @Test
    void ownerReadRequiresTheExactStoredJobAndDoesNotDependOnAnAttemptRead(@TempDir Path root) {
        MediaJobStore jobs = mock(MediaJobStore.class);
        var config = new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                Duration.ofSeconds(2), 1, "", "", true, false, root);
        try (var runtime = new MediaRuntime(config, new LocalMediaRuntimeSupport.FileArtifactStore(root), jobs,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(config.jobTimeout()), MediaLifecyclePublisher.disabled(),
                List.of(), List.of(), List.of())) {
            when(jobs.find("tenant", "job")).thenReturn(Optional.of(job("other-tenant", "job")));
            assertThat(runtime.jobView("tenant", "principal", "job")).isEmpty();
            when(jobs.find("tenant", "job")).thenReturn(Optional.of(job("tenant", "another-job")));
            assertThat(runtime.jobView("tenant", "principal", "job")).isEmpty();

            when(jobs.find("tenant", "job")).thenReturn(Optional.of(job("tenant", "job")));
            when(jobs.latestAttempt("tenant", "job")).thenThrow(new IllegalStateException("attempt read unavailable"));
            var view = runtime.jobView("tenant", "principal", "job").orElseThrow();
            assertThat(view.jobId()).isEqualTo("job");
            assertThat(view.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(view.logicalStatus().name()).isEqualTo("OUTCOME_UNKNOWN");
            verify(jobs, never()).latestAttempt("tenant", "job");
        }
    }

    private static ProcessingJob job(String tenant, String jobId) {
        return new ProcessingJob(jobId, "request", tenant, "principal", "source-artifact", JobType.TRANSCODE, "",
                JobStatus.OUTCOME_UNKNOWN, Instant.EPOCH, null, null, Map.of(), "", 2, "");
    }
}
