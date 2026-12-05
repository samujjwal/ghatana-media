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
        var originCorrelations = new ArrayList<String>();
        var workspaceAttributions = new ArrayList<String>();
        var directPublications = new AtomicInteger();
        MediaArtifactStore artifactStore = (MediaArtifactStore) Proxy.newProxyInstance(
                MediaArtifactStore.class.getClassLoader(),
                new Class<?>[] {MediaArtifactStore.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("supportsAtomicUploadStartedLifecycleEvent")) return true;
                    if (method.getName().equals("beginWithLifecycleIntent")) {
                        eventClassifications.add((String) arguments[2]);
                        originCorrelations.add((String) arguments[3]);
                        workspaceAttributions.add((String) arguments[4]);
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
        var authenticated = new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                request.tenantId(), request.principalId(), java.time.Instant.now());

        try {
            var created = runtime.beginUpload(request, "upload-start-key", authenticated,
                    "trusted-upload-correlation-a", "workspace-a");
            var replay = runtime.beginUpload(request, "upload-start-key", authenticated,
                    "trusted-upload-correlation-b", "workspace-a");
            runtime.beginUpload(request, "upload-start-key-with-generated-correlation", authenticated);

            assertThat(replay.uploadId()).isEqualTo(created.uploadId());
            assertThat(eventClassifications).containsExactly("INTERNAL", "INTERNAL", "INTERNAL");
            assertThat(originCorrelations).hasSize(3);
            assertThat(originCorrelations.subList(0, 2))
                    .containsExactly("trusted-upload-correlation-a", "trusted-upload-correlation-b");
            assertThat(originCorrelations.getLast()).isNotEqualTo("upload-start-key-with-generated-correlation");
            assertThat(java.util.UUID.fromString(originCorrelations.getLast())).isNotNull();
            assertThat(workspaceAttributions).containsExactly("workspace-a", "workspace-a", null);
            assertThat(directPublications).hasValue(0);
        } finally {
            runtime.close();
        }
    }
}
