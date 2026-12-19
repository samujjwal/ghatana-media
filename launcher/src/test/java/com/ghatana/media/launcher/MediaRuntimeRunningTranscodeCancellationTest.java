package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.Cancellation;
import com.ghatana.media.runtime.MediaRuntimeContracts.CancellationOutcome;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

class MediaRuntimeRunningTranscodeCancellationTest {
    @Test
    void typedTranscodeSignalsAfterPersistenceAndBeforeProviderCanFinish(@TempDir Path root) throws Exception {
        checkOrdering(root, true, 0);
    }

    @Test
    void genericJobsRetainProviderFirstOrdering(@TempDir Path root) throws Exception {
        checkOrdering(root, false, 0);
    }

    @Test
    void terminalReadbackWinsOverProviderReturnOrException(@TempDir Path root) throws Exception {
        checkOrdering(root.resolve("return"), true, 1);
        checkOrdering(root.resolve("exception"), true, 2);
    }

    private static void checkOrdering(Path root, boolean typed, int completionMode) throws Exception {
        java.nio.file.Files.createDirectories(root);
        var store = new LocalMediaRuntimeSupport.JobStore();
        var cancellation = new Cancellation();
        var events = new ArrayList<String>();
        cancellation.onCancel(() -> {
            var persisted = store.find("tenant", "job").orElseThrow();
            events.add(persisted.result().containsKey("cancellationRequest") ? "signal-persisted" : "signal-early");
        });
        var delegate = new LocalMediaRuntimeSupport.DiagnosticProcessor();
        var provider = (MediaProcessingProvider) Proxy.newProxyInstance(
                MediaProcessingProvider.class.getClassLoader(), new Class<?>[] {MediaProcessingProvider.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("providerId")) return "provider";
                    if (method.getName().equals("cancel")) {
                        events.add(cancellation.cancelled() ? "provider-signalled" : "provider-unsignalled");
                        if (completionMode != 0) {
                            // Simulate the worker committing its terminal result while cancel returns.
                            var current = store.find("tenant", "job").orElseThrow();
                            var result = new HashMap<String, Object>(current.result());
                            @SuppressWarnings("unchecked")
                            var request = new HashMap<>((Map<String, Object>) result.get("cancellationRequest"));
                            request.put("state", "CANCELLED");
                            request.put("providerOutcome", "NO_EFFECT_PROVEN");
                            result.put("cancellationRequest", Map.copyOf(request));
                            store.update(current, new ProcessingJob(current.jobId(), current.requestId(), current.tenantId(),
                                    current.principalId(), current.artifactId(), current.jobType(), current.providerId(),
                                    JobStatus.CANCELLED, current.createdAt(), current.startedAt(), Instant.now(), result,
                                    "CANCELLED", current.version() + 1, current.expectedArtifactVersion(),
                                    current.requestFingerprint(), current.canonicalTargetOperationRef(),
                                    current.canonicalTargetOperationVersion()));
                            if (completionMode == 2) throw new IllegalStateException("provider response lost");
                        }
                        return CancellationOutcome.CONFIRMED;
                    }
                    return method.invoke(delegate, args);
                });
        var config = new MediaRuntimeConfig(true, "local", 8093, 1024, 64, 1024,
                Duration.ofSeconds(2), 1, "", "", true, false, root);
        var runtime = new MediaRuntime(config, new LocalMediaRuntimeSupport.FileArtifactStore(root), store,
                new LocalMediaRuntimeSupport.StreamStore(), null, MediaSemanticRedactionRuntime.disabled(config.jobTimeout()),
                MediaLifecyclePublisher.disabled(), List.of(provider), List.of(), List.of());
        var now = Instant.now();
        var job = new ProcessingJob("job", "submit", "tenant", "principal", "source", JobType.TRANSCODE,
                "provider", JobStatus.RUNNING, now, now, null, Map.of(), "", 2,
                "sha256:" + "b".repeat(64), "a".repeat(64),
                typed ? MediaTranscodeSubmissionSnapshot.OPERATION_REF : null,
                typed ? Long.valueOf(MediaTranscodeSubmissionSnapshot.OPERATION_VERSION) : null);
        store.create(job);
        // Install the in-flight control without dispatching a provider or claiming a real receipt.
        var controlType = Class.forName(MediaRuntime.class.getName() + "$JobControl");
        var constructor = controlType.getDeclaredConstructor(Cancellation.class, CompletableFuture.class);
        constructor.setAccessible(true);
        var field = MediaRuntime.class.getDeclaredField("activeJobs");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var active = (Map<String, Object>) field.get(runtime);
        active.put(job.jobId(), constructor.newInstance(cancellation, new CompletableFuture<>()));
        try {
            var response = runtime.requestJobCancellation("tenant", "principal", "job", "cancel", 2, "USER_REQUEST");
            assertThat(events).containsExactlyElementsOf(typed
                    ? List.of("signal-persisted", "provider-signalled")
                    : List.of("provider-unsignalled", "signal-persisted"));
            assertThat(response.state()).isEqualTo(completionMode == 0
                    ? MediaRuntime.JobCancellationState.CANCEL_REQUESTED : MediaRuntime.JobCancellationState.ALREADY_TERMINAL);
            assertThat(response.currentJobState()).isEqualTo(completionMode == 0 ? "RUNNING" : "CANCELLED");
        } finally {
            active.remove(job.jobId());
            runtime.close();
        }
    }
}
