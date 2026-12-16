package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.*;
import com.ghatana.media.runtime.localmodel.LocalModelInstall;
import com.ghatana.media.runtime.localmodel.LocalModelManifest;
import com.ghatana.stt.local.LocalWhisperCppRunner;
import com.ghatana.stt.provider.LocalWhisperCppSttProvider;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MediaDevWhisperStreamProviderTest {
    @Test void acknowledgesOnlyAfterLocalInferenceAndRejectsInvalidFrames() throws Exception {
        var whisper = mock(LocalWhisperCppSttProvider.class);
        var install = mock(LocalModelInstall.class);
        var manifest = mock(LocalModelManifest.class);
        var runner = mock(LocalWhisperCppRunner.class);
        when(whisper.ready()).thenReturn(true);
        when(whisper.streamConfigurationDigest()).thenReturn("a".repeat(64));
        when(whisper.install()).thenReturn(install);
        when(install.manifest()).thenReturn(manifest);
        when(manifest.verifiedLanguages()).thenReturn(Set.of("en"));
        when(whisper.runner()).thenReturn(runner);
        var session = mock(StreamSession.class);
        when(session.streamKind()).thenReturn(StreamKind.AUDIO);
        when(session.providerId()).thenReturn(MediaDevWhisperStreamProvider.ID);
        when(session.sourceRef()).thenReturn("artifact:audio@version");
        when(session.clockDomainRef()).thenReturn("pcm-16000");
        when(session.metadata()).thenReturn(Map.of(MediaDevWhisperStreamProvider.LANGUAGE_KEY, "en",
                MediaDevWhisperStreamProvider.MODEL_BINDING_KEY, "a".repeat(64)));
        var governance = new MediaGovernanceContext("consent", "transcription", DataClassification.INTERNAL,
                "local", Set.of("local"), false, "none", false, false, "", BiometricSensitivity.NONE,
                AutomationRisk.ASSISTIVE);
        var context = new StreamContext(session, new Cancellation(), ConsentDecision.unverified(), governance);
        try (var provider = new MediaDevWhisperStreamProvider(whisper)) {
            var frame = new StreamFrame("tenant", "stream", "token", 0, new byte[32000], false,
                    Instant.now(), "artifact:audio@version", 0L);
            assertThat(provider.accept(context, frame).join().acceptedSequence()).isZero();
            verify(runner).transcribe(any(), eq("en"), eq(Duration.ofSeconds(30)), any());
            var invalid = new StreamFrame("tenant", "stream", "token", 1, new byte[3], false, Instant.now(),
                    "artifact:audio@version", 1L);
            assertThatThrownBy(() -> provider.accept(context, invalid).join()).isInstanceOf(CompletionException.class);
            var eos = new StreamFrame("tenant", "stream", "token", 1, new byte[0], true, Instant.now());
            assertThat(provider.accept(context, eos).join().acceptedSequence()).isEqualTo(1);
            verifyNoMoreInteractions(runner);
        }
    }

    @Test void disabledByDefault() {
        assertThat(MediaDevWhisperStreamProvider.from(Map.of())).isEmpty();
    }

    @Test void resumedStreamRequiresTheSameModelAndExecutionConfiguration() {
        var whisper = mock(LocalWhisperCppSttProvider.class);
        when(whisper.streamConfigurationDigest()).thenReturn("a".repeat(64), "b".repeat(64), "");
        try (var provider = new MediaDevWhisperStreamProvider(whisper)) {
            var saved = Map.<String, Object>of(MediaDevWhisperStreamProvider.MODEL_BINDING_KEY, "a".repeat(64));
            assertThat(provider.matchesModelBinding(saved)).isTrue();
            assertThat(provider.matchesModelBinding(saved)).isFalse();
            assertThat(provider.matchesModelBinding(Map.of())).isFalse();
        }
    }
}
