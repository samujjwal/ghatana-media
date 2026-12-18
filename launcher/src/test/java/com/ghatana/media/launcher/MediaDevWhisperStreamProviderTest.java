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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MediaDevWhisperStreamProviderTest {
    private record Fixture(LocalWhisperCppSttProvider whisper, LocalWhisperCppRunner runner, StreamContext context) {}

    private Fixture fixture() {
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
        return new Fixture(whisper, runner, context);
    }

    private StreamFrame frame(int sequence) {
        return new StreamFrame("tenant", "stream", "token", sequence, new byte[32000], false,
                Instant.now(), "artifact:audio@version", (long) sequence);
    }

    @Test void acknowledgesOnlyAfterLocalInferenceAndRejectsInvalidFrames() throws Exception {
        var fixture = fixture();
        var whisper = fixture.whisper();
        var runner = fixture.runner();
        var context = fixture.context();
        try (var provider = new MediaDevWhisperStreamProvider(whisper)) {
            assertThat(provider.accept(context, frame(0)).join().acceptedSequence()).isZero();
            verify(runner).transcribe(any(), eq("en"), eq(Duration.ofSeconds(30)), any());
            var invalid = new StreamFrame("tenant", "stream", "token", 1, new byte[3], false, Instant.now(),
                    "artifact:audio@version", 1L);
            assertThatThrownBy(() -> provider.accept(context, invalid).join()).isInstanceOf(CompletionException.class);
            var eos = new StreamFrame("tenant", "stream", "token", 1, new byte[0], true, Instant.now());
            assertThat(provider.accept(context, eos).join().acceptedSequence()).isEqualTo(1);
            verifyNoMoreInteractions(runner);
        }
    }

    @Test void saturationAndCloseCompleteEveryOutstandingRequest() throws Exception {
        var fixture = fixture();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(fixture.runner().transcribe(any(), eq("en"), eq(Duration.ofSeconds(30)), any()))
                .thenAnswer(invocation -> {
                    entered.countDown();
                    try { release.await(); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                    return null;
                });
        var provider = new MediaDevWhisperStreamProvider(fixture.whisper());
        try {
            var active = provider.accept(fixture.context(), frame(0));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var queued1 = provider.accept(fixture.context(), frame(1));
            var queued2 = provider.accept(fixture.context(), frame(2));
            var rejected = provider.accept(fixture.context(), frame(3));
            assertThatThrownBy(rejected::join).isInstanceOf(CompletionException.class)
                    .hasCauseInstanceOf(RejectedExecutionException.class);
            provider.close();
            for (var request : java.util.List.of(active, queued1, queued2)) {
                assertThatThrownBy(() -> request.get(1, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(IllegalStateException.class);
            }
            assertThat(provider.ready()).isFalse();
            assertThatThrownBy(() -> provider.accept(fixture.context(), frame(4)).join())
                    .isInstanceOf(CompletionException.class);
            verify(fixture.runner(), times(1)).transcribe(any(), eq("en"), eq(Duration.ofSeconds(30)), any());
        } finally {
            release.countDown();
            provider.close();
        }
        verify(fixture.whisper(), times(1)).close();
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
