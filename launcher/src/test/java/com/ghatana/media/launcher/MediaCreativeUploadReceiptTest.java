package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaOperationDeadline;
import com.ghatana.media.runtime.MediaRuntimeContracts.*;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class MediaCreativeUploadReceiptTest {
    @Test
    void bothReadPathsRequireIndependentUploadAndExactVersionWorkspaceBindings(@TempDir Path root) {
        var store = mock(MediaArtifactStore.class);
        var now = Instant.now();
        var expires = now.plusSeconds(90);
        var session = new UploadSession("upload", "tenant", "actor", "clip.wav", "audio/wav", 4,
                "1".repeat(64), "INTERNAL", Duration.ofDays(1), now, expires, 4, 1, UploadStatus.COMPLETED, Map.of());
        var artifact = new MediaArtifact("tenant", "actor", "clip", "version", "clip.wav", "audio/wav", 4,
                session.expectedSha256(), "object", "INTERNAL", now, expires, Map.of());
        var receipt = Optional.of(new UploadReceipt(session, "key", "sha256:" + "2".repeat(64), "clip", Optional.of(artifact)));
        MediaOperationDeadline deadline = () -> Long.MAX_VALUE;
        when(store.findUploadReceipt("tenant", "actor", "key")).thenReturn(receipt);
        when(store.findUploadReceipt("tenant", "actor", "key", deadline)).thenReturn(receipt);
        var config = new MediaRuntimeConfig(true, "local", 8093, 1024, 64, 1024,
                Duration.ofSeconds(2), 1, "", "", true, false, root);
        try (var runtime = new MediaRuntime(config, store, new LocalMediaRuntimeSupport.JobStore(),
                new LocalMediaRuntimeSupport.StreamStore(), null, List.of(), List.of())) {
            var bindings = List.of(Optional.of("workspace"), Optional.of("other"), Optional.<String>empty());
            for (var upload : bindings) {
                when(store.lifecycleWorkspaceId("tenant", "actor", "upload")).thenReturn(upload);
                when(store.lifecycleWorkspaceId("tenant", "actor", "upload", deadline)).thenReturn(upload);
                for (var exact : bindings) {
                    when(store.lifecycleWorkspaceId("tenant", "actor", "clip", "version")).thenReturn(exact);
                    when(store.lifecycleWorkspaceId("tenant", "actor", "clip", "version", deadline)).thenReturn(exact);
                    boolean matches = upload.equals(Optional.of("workspace")) && exact.equals(upload);
                    var expected = matches ? receipt : Optional.<UploadReceipt>empty();
                    assertThat(runtime.creativeUploadReceipt("tenant", "actor", "workspace", "key")).isEqualTo(expected);
                    assertThat(runtime.creativeUploadReceipt("tenant", "actor", "workspace", "key", deadline)).isEqualTo(expected);
                }
            }
            assertThatThrownBy(() -> runtime.creativeUploadReceipt("tenant", "actor", "workspace", "key", () -> 0))
                    .isInstanceOf(MediaOperationDeadline.DeadlineExceededException.class);
        }
    }
}
