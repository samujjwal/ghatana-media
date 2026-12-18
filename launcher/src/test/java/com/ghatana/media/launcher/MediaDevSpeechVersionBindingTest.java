package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.OutputRef;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.sun.net.httpserver.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class MediaDevSpeechVersionBindingTest {
    private static final String SHA = "a".repeat(64);

    private static MediaArtifact output(boolean captions, String version) {
        var lineage = Map.<String, Object>of(
                "speechSchema", MediaDevSpeechRuntime.SCHEMA, "scope", "DEV_ONLY",
                "kind", captions ? MediaDevSpeechRuntime.KIND_CAPTIONS : MediaDevSpeechRuntime.KIND_TRANSCRIPT,
                "requestId", "request", "engine", "whisper.cpp",
                "model", Map.of("modelId", "model", "revision", "r", "weightsSha256", SHA,
                        "manifestSha256", SHA, "licenseSpdx", "MIT", "ownerDecisionDate", "2026-11-15"),
                "runtime", Map.of(), "source", Map.of("artifactId", "source", "artifactVersionId", "av1_source",
                        "sha256", SHA, "contentType", "audio/wav"), "language", "en",
                "transcriptArtifactId", "transcript");
        return new MediaArtifact("tenant", "owner", captions ? "captions" : "transcript", version,
                captions ? "out.vtt" : "out.json", captions ? "text/vtt" : "application/json", 1, SHA,
                "object", "private", Instant.now(), Instant.now().plusSeconds(3600), lineage);
    }

    @Test void replayReadsTheLedgerVersionAndFailsClosedWhenItIsUnavailable(@TempDir Path directory) {
        var runtime = mock(MediaRuntime.class);
        var gate = MediaDevSpeechRuntime.SpeechRightsGate.unavailable();
        var speech = new MediaDevSpeechRuntime(runtime, mock(MediaDevProjectRenderRuntime.OutputRegistrar.class),
                null, null, gate, gate, RightsConsentResolver.unavailable(), new MediaDevSpeechSpool(directory),
                MediaDevRequestLedger.inMemory());
        var transcript = output(false, "av1_original");
        var captions = output(true, "av1_original");
        when(runtime.artifact("tenant", "owner", "transcript")).thenReturn(Optional.of(output(false, "av1_newer")));
        when(runtime.artifact("tenant", "owner", "captions")).thenReturn(Optional.of(output(true, "av1_newer")));
        when(runtime.artifact("tenant", "owner", MediaArtifactVersionReference.from(transcript)))
                .thenReturn(Optional.of(transcript));
        when(runtime.artifact("tenant", "owner", MediaArtifactVersionReference.from(captions)))
                .thenReturn(Optional.of(captions));
        var outputs = List.of(new OutputRef("transcript", "transcript", "av1_original"),
                new OutputRef("captions", "captions", "av1_original"));
        assertThat(speech.reopenExact("tenant", "owner", outputs, "transcript").artifact()).isEqualTo(transcript);
        assertThat(speech.reopenExact("tenant", "owner", outputs, "captions").artifact()).isEqualTo(captions);
        verify(runtime, never()).artifact("tenant", "owner", "transcript");
        verify(runtime, never()).artifact("tenant", "owner", "captions");
        when(runtime.artifact("tenant", "owner", MediaArtifactVersionReference.from(transcript)))
                .thenReturn(Optional.empty());
        assertThatThrownBy(() -> speech.reopenExact("tenant", "owner", outputs, "transcript"))
                .isInstanceOfSatisfying(MediaDevRequestLedger.LedgerRefusedException.class,
                        failure -> assertThat(failure.code()).isEqualTo("REQUEST_OUTPUT_UNAVAILABLE"));
    }

    @Test void outputRouteReadsOnlyTheRequestedVersion(@TempDir Path directory) throws Exception {
        var runtime = mock(MediaRuntime.class);
        var gate = MediaDevSpeechRuntime.SpeechRightsGate.unavailable();
        var speech = new MediaDevSpeechRuntime(runtime, mock(MediaDevProjectRenderRuntime.OutputRegistrar.class),
                null, null, gate, gate, RightsConsentResolver.unavailable(), new MediaDevSpeechSpool(directory),
                MediaDevRequestLedger.inMemory());
        var routes = new MediaDevSpeechRoutes(speech, runtime);
        var original = output(false, "av1_original");
        var reference = MediaArtifactVersionReference.from(original);
        when(runtime.artifact("tenant", "owner", reference)).thenReturn(Optional.of(original));
        when(runtime.artifact("tenant", "owner", "transcript")).thenReturn(Optional.of(output(false, "av1_newer")));
        var exchange = mock(HttpExchange.class);
        when(exchange.getAttribute(MediaSecurityFilter.class.getName() + ".devOnlyPermissions"))
                .thenReturn(Set.of("media:artifact:read"));
        when(exchange.getRequestURI()).thenReturn(URI.create("/dev/v1/speech/outputs/transcript?versionId=av1_original"));
        var out = mock(MediaDevCreativeOutputRoutes.Responder.class);
        routes.handle(exchange, "/dev/v1/speech/outputs/transcript", "GET", "tenant", "owner", 1024, out);
        verify(out).json(eq(exchange), eq(200), argThat(body -> body instanceof Map<?, ?> view
                && view.get("artifact") instanceof Map<?, ?> artifact && "av1_original".equals(artifact.get("artifactVersionId"))));
        verify(runtime, never()).artifact("tenant", "owner", "transcript");
        when(exchange.getRequestURI()).thenReturn(URI.create("/dev/v1/speech/outputs/transcript?versionId=av1_original&other=x"));
        routes.handle(exchange, "/dev/v1/speech/outputs/transcript", "GET", "tenant", "owner", 1024, out);
        verify(out).error(eq(exchange), eq(400), eq("INVALID_REQUEST"), anyString(), anyMap());
        when(exchange.getRequestURI()).thenReturn(URI.create("/dev/v1/speech/outputs/transcript?versionId=av1_missing"));
        routes.handle(exchange, "/dev/v1/speech/outputs/transcript", "GET", "tenant", "owner", 1024, out);
        verify(out).error(eq(exchange), eq(404), eq("SPEECH_OUTPUT_NOT_FOUND"), anyString(), anyMap());
    }
}
