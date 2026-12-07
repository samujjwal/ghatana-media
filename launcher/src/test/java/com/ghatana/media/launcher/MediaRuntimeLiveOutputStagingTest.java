package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadBeginResult;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MediaRuntimeLiveOutputStagingTest {
    private static final String SESSION_ID = "ls-0123456789abcdef01234567";
    private static final String KEY = "dev-live:" + SESSION_ID + ":wav";
    private static final String UPLOAD_ID = "live-wav-upload";
    private static final int MAX_CHUNK_BYTES = 2;
    private static final long MAX_ARTIFACT_BYTES = 1_024;

    @TempDir Path work;

    @Test
    void resumesOnlyTheSuffixWhenTheCurrentChunkLimitIsSmallerThanTheStoredChunk() throws Exception {
        byte[] output = bytes("abcdefghi");
        var request = request(output);
        var store = withStoredPrefix(request);
        when(store.append(eq(request.tenantId()), eq(request.principalId()), eq(UPLOAD_ID), anyInt(),
                any(byte[].class), eq(MAX_ARTIFACT_BYTES)))
                .thenReturn(checkpoint(request, 7, 2), checkpoint(request, 9, 3));

        try (var runtime = runtime(store)) {
            assertThat(runtime.stageLiveSessionOutput(request, KEY, SESSION_ID, output)).isEqualTo(UPLOAD_ID);
        }

        var writes = inOrder(store);
        writes.verify(store).append(request.tenantId(), request.principalId(), UPLOAD_ID, 1,
                bytes("fg"), MAX_ARTIFACT_BYTES);
        writes.verify(store).append(request.tenantId(), request.principalId(), UPLOAD_ID, 2,
                bytes("hi"), MAX_ARTIFACT_BYTES);
        verify(store, times(2)).append(eq(request.tenantId()), eq(request.principalId()),
                eq(UPLOAD_ID), anyInt(), any(byte[].class), eq(MAX_ARTIFACT_BYTES));
    }

    @Test
    void refusesAnAppendCheckpointThatDidNotAcknowledgeTheExpectedPrefix() throws Exception {
        byte[] output = bytes("abcdefghi");
        var request = request(output);
        var store = withStoredPrefix(request);
        when(store.append(eq(request.tenantId()), eq(request.principalId()), eq(UPLOAD_ID), anyInt(),
                any(byte[].class), eq(MAX_ARTIFACT_BYTES)))
                .thenReturn(checkpoint(request, 6, 2));

        try (var runtime = runtime(store)) {
            assertThatThrownBy(() -> runtime.stageLiveSessionOutput(request, KEY, SESSION_ID, output))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("did not acknowledge the expected prefix");
        }

        verify(store).append(request.tenantId(), request.principalId(), UPLOAD_ID, 1,
                bytes("fg"), MAX_ARTIFACT_BYTES);
        verify(store, never()).append(eq(request.tenantId()), eq(request.principalId()),
                eq(UPLOAD_ID), eq(2), any(byte[].class), eq(MAX_ARTIFACT_BYTES));
    }

    private static MediaArtifactStore withStoredPrefix(UploadRequest request) {
        var store = mock(MediaArtifactStore.class);
        when(store.beginLiveSessionOutput(request, KEY, "INTERNAL", SESSION_ID, (String) null))
                .thenReturn(new UploadBeginResult(checkpoint(request, 5, 1), false));
        return store;
    }

    private MediaRuntime runtime(MediaArtifactStore store) {
        var config = new MediaRuntimeConfig(true, "local", 8093, 1_024, MAX_CHUNK_BYTES, MAX_ARTIFACT_BYTES,
                Duration.ofSeconds(2), 1, "", "", true, false, work);
        var streams = new LocalMediaRuntimeSupport.StreamStore();
        Instant now = Instant.now();
        streams.create(new StreamSession("tenant", SESSION_ID, "principal", StreamKind.AUDIO, "local",
                StreamState.OPEN, -1, 0, 1_024, 0, now.plus(Duration.ofMinutes(5)), now, now,
                null, Map.of(), 1), "a".repeat(64));
        return new MediaRuntime(config, store, new LocalMediaRuntimeSupport.JobStore(),
                streams, null,
                MediaSemanticRedactionRuntime.disabled(config.jobTimeout()), MediaLifecyclePublisher.disabled(),
                List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()), List.of(), List.of());
    }

    private static UploadRequest request(byte[] output) throws Exception {
        var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(output));
        return new UploadRequest("tenant", "principal", "live.wav", "audio/wav", output.length, digest,
                "INTERNAL", Duration.ofDays(1), Map.of("purpose", "live-session-output", "sessionId", SESSION_ID));
    }

    private static UploadSession checkpoint(UploadRequest request, long bytesReceived, int nextChunkIndex) {
        return new UploadSession(UPLOAD_ID, request.tenantId(), request.principalId(), request.fileName(),
                request.contentType(), request.expectedSizeBytes(), request.expectedSha256(), request.classification(),
                request.retention(), Instant.EPOCH, Instant.EPOCH.plus(request.retention()), bytesReceived,
                nextChunkIndex, UploadStatus.OPEN, request.metadata());
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
