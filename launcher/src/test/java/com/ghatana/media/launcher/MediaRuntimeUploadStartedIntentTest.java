package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleEventPublisher;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class MediaRuntimeUploadStartedIntentTest {

    @Test
    void uploadBeginRoutesToAtomicStoreAndDoesNotPublishDirectly() throws Exception {
        var root = Files.createTempDirectory("media-upload-start-intent-");
        var backingStore = new LocalMediaRuntimeSupport.FileArtifactStore(root);
        var eventClassifications = new ArrayList<String>();
        var directPublications = new AtomicInteger();
        MediaArtifactStore artifactStore = (MediaArtifactStore) Proxy.newProxyInstance(
                MediaArtifactStore.class.getClassLoader(),
                new Class<?>[] {MediaArtifactStore.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("supportsAtomicUploadStartedLifecycleEvent")) return true;
                    if (method.getName().equals("beginWithLifecycleIntent")) {
                        eventClassifications.add((String) arguments[2]);
                        return backingStore.beginWithDisposition(
                                (UploadRequest) arguments[0], (String) arguments[1]);
                    }
                    try {
                        return method.invoke(backingStore, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        MediaLifecycleEventPublisher publisher = new MediaLifecycleEventPublisher() {
            @Override public String publisherId() { return "test-event-plane"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public void publish(MediaLifecycleEvent event) { directPublications.incrementAndGet(); }
        };
        var config = new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                Duration.ofSeconds(2), 1, "", "", true, false, root);
        var runtime = new MediaRuntime(
                config, artifactStore, new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(config.jobTimeout()), publisher,
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()), List.of(), List.of());
        UploadRequest request = new UploadRequest(
                "tenant-upload-start", "principal-upload-start", "source.bin", "application/octet-stream",
                17, "a".repeat(64), "PUBLIC", Duration.ofDays(1), Map.of());

        try {
            var created = runtime.beginUpload(request, "upload-start-key");
            var replay = runtime.beginUpload(request, "upload-start-key");

            assertThat(replay.uploadId()).isEqualTo(created.uploadId());
            assertThat(eventClassifications).containsExactly("INTERNAL", "INTERNAL");
            assertThat(directPublications).hasValue(0);
        } finally {
            runtime.close();
        }
    }
}
