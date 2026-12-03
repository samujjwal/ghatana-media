package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleEventPublisher;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactCompletionResult;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaRuntimeArtifactCompletedIntentTest {

    @Test
    void uploadCompletionRoutesToAtomicStoreAndDoesNotPublishDirectly() throws Exception {
        var root = Files.createTempDirectory("media-artifact-completed-intent-");
        var backingStore = new LocalMediaRuntimeSupport.FileArtifactStore(root);
        var classifications = new ArrayList<String>();
        var insertedDispositions = new ArrayList<Boolean>();
        var directPublications = new AtomicInteger();
        var replacementReceipt = new AtomicReference<MediaArtifact>();
        MediaArtifactStore artifactStore = (MediaArtifactStore) Proxy.newProxyInstance(
                MediaArtifactStore.class.getClassLoader(),
                new Class<?>[] {MediaArtifactStore.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("supportsAtomicArtifactCompletedLifecycleEvent")) return true;
                    if (method.getName().equals("completeWithLifecycleIntent")) {
                        classifications.add((String) arguments[3]);
                        var disposition = backingStore.completeWithDisposition(
                                (String) arguments[0], (String) arguments[1], (String) arguments[2]);
                        insertedDispositions.add(disposition.completedNow());
                        MediaArtifact replacement = replacementReceipt.get();
                        return new ArtifactCompletionResult(replacement == null ? disposition.artifact() : replacement,
                                disposition.completedNow(), disposition.completedNow());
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
        byte[] content = "artifact-completion".getBytes(StandardCharsets.UTF_8);
        UploadRequest request = new UploadRequest(
                "tenant-artifact-completed", "principal-artifact-completed", "source.bin",
                "application/octet-stream", content.length, sha256(content), "PUBLIC",
                Duration.ofDays(1), Map.of());

        try {
            var upload = runtime.beginUpload(request, "artifact-completion-key");
            runtime.appendChunk(request.tenantId(), request.principalId(), upload.uploadId(), 0, content);
            var created = runtime.completeUpload(request.tenantId(), request.principalId(), upload.uploadId());
            var replay = runtime.completeUpload(request.tenantId(), request.principalId(), upload.uploadId());

            assertThat(replay).isEqualTo(created);
            assertThat(classifications).containsExactly("INTERNAL", "INTERNAL");
            assertThat(insertedDispositions).containsExactly(true, false);
            assertThat(directPublications).hasValue(0);

            for (MediaArtifact contradictory : List.of(
                    withReceiptIdentity(created, "foreign-tenant", created.sizeBytes(), created.sha256()),
                    withReceiptIdentity(created, created.tenantId(), created.sizeBytes() + 1, created.sha256()),
                    withReceiptIdentity(created, created.tenantId(), created.sizeBytes(), "0".repeat(64)))) {
                replacementReceipt.set(contradictory);
                assertThatThrownBy(() -> runtime.completeUpload(request.tenantId(), request.principalId(), upload.uploadId()))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("does not bind the accepted owner");
            }
            replacementReceipt.set(null);
            assertThat(runtime.completeUpload(request.tenantId(), request.principalId(), upload.uploadId())).isEqualTo(created);
            assertThat(insertedDispositions.stream().filter(Boolean::booleanValue)).hasSize(1);
            assertThat(directPublications).hasValue(0);
        } finally {
            runtime.close();
        }
    }

    private static MediaArtifact withReceiptIdentity(MediaArtifact original, String tenant, long size, String sha) {
        return new MediaArtifact(tenant, original.principalId(), original.artifactId(), original.versionId(),
                original.fileName(), original.contentType(), size, sha, original.objectReference(), original.classification(),
                original.createdAt(), original.expiresAt(), original.metadata());
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
