package com.ghatana.media.launcher;

import com.ghatana.audio.streaming.AudioStreamSession;
import com.ghatana.audio.streaming.CanonicalStreamFramePort;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.ghatana.media.runtime.localmodel.LocalModelInstall;
import com.ghatana.media.runtime.localmodel.LocalModelManifest;
import com.ghatana.stt.local.LocalWhisperCppRunner;
import com.ghatana.stt.local.PcmWav;
import com.ghatana.stt.provider.LocalWhisperCppSttProvider;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Exercises source and canonical fences with controlled provider results. Real inference is tested separately. */
class MediaDevSpeechStreamTest {
    private static final String TENANT = "tenant-1", PRINCIPAL = "owner-1", STREAM = "stream-1";
    private final MediaRuntime runtime = mock(MediaRuntime.class);
    private final MediaDevSpeechRuntime speech = mock(MediaDevSpeechRuntime.class);
    private final LocalWhisperCppSttProvider provider = mock(LocalWhisperCppSttProvider.class);
    private final LocalWhisperCppRunner runner = mock(LocalWhisperCppRunner.class);
    private final LocalModelInstall install = mock(LocalModelInstall.class);
    private final LocalModelManifest manifest = mock(LocalModelManifest.class);
    private final AtomicBoolean allowed = new AtomicBoolean(true);
    private final TestStreamPort port = new TestStreamPort();
    private final MediaDevProjectRenderRuntime.RegistrationContext context =
            mock(MediaDevProjectRenderRuntime.RegistrationContext.class);
    private final MediaDevSpeechRuntime.TranscribeRequest request =
            new MediaDevSpeechRuntime.TranscribeRequest(MediaDevSpeechStream.requestId(TENANT, PRINCIPAL, STREAM,
                    "audio-1", "av1_source"), "audio-1", "av1_source", "en");

    private static final class TestStreamPort implements CanonicalStreamFramePort {
        int last = -1;
        int offers;
        boolean closed;
        String source = MediaDevSpeechStream.sourceRef("audio-1", "av1_source");
        @Override public Optional<Binding> currentBinding(String tenant, String stream, String principal) {
            if (closed) return Optional.empty();
            return Optional.of(new Binding(STREAM, TENANT, PRINCIPAL, "purpose", 1, last + 2L, last,
                    Instant.now().plusSeconds(60), last < 0 ? null : source, last < 0 ? null : (long) last,
                    source, 0, "pcm-16000"));
        }
        @Override public Result offer(Binding binding, AudioStreamSession.DecodedFrame frame) {
            throw new AssertionError("source-current fence required");
        }
        @Override public OfferFeedback offerWithFeedback(Binding binding, AudioStreamSession.DecodedFrame frame,
                BooleanSupplier current) {
            assertThat(current.getAsBoolean()).isTrue();
            assertThat(frame.sequenceNumber()).isEqualTo(last + 1);
            assertThat(frame.sourceVersion()).isEqualTo(source);
            last++; offers++;
            return new OfferFeedback(Result.acknowledged(last), 0, false, true);
        }
        @Override public OfferFeedback endOfStreamWithFeedback(Binding binding, BooleanSupplier current) {
            assertThat(current.getAsBoolean()).isTrue();
            return new OfferFeedback(Result.acknowledged(last + 1), 0, false, true);
        }
    }

    private MediaArtifact setup() throws Exception {
        byte[] wav = PcmWav.encode(new PcmWav.Pcm(new short[16_000 * 6], 16_000));
        String digest = MediaDevProjectRenderRuntime.sha256Hex(wav);
        var artifact = new MediaArtifact(TENANT, PRINCIPAL, "audio-1", "av1_source", "source.wav", "audio/wav",
                wav.length, digest, "object", "INTERNAL", Instant.now(), Instant.now().plusSeconds(3600), Map.of());
        when(runtime.artifact(TENANT, PRINCIPAL, "audio-1")).thenReturn(Optional.of(artifact));
        when(runtime.copyArtifactContent(eq(TENANT), eq(PRINCIPAL), eq("audio-1"), eq(artifact.version()), any(), anyLong()))
                .thenAnswer(call -> {
                    ((java.io.OutputStream) call.getArgument(4)).write(wav);
                    return Optional.of(new com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactContentReadReceipt(
                            artifact.version(), digest, wav.length));
                });
        when(runtime.devSpeechAudioStreamFramePort(TENANT, PRINCIPAL, STREAM, "token", null, "en")).thenReturn(port);
        when(runtime.currentTime()).thenReturn(Instant.now());
        when(runtime.devAdmission()).thenReturn(new MediaDevRenderAdmission(
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), 2, 2));
        when(provider.runner()).thenReturn(runner);
        when(provider.install()).thenReturn(install);
        when(install.manifest()).thenReturn(manifest);
        when(manifest.verifiedLanguages()).thenReturn(Set.of("en"));
        when(install.stillCurrent()).thenReturn(true);
        when(runner.transcribe(any(), eq("en"), any(), any())).thenReturn(
                new LocalWhisperCppRunner.Transcription("partial text", List.of(), "en", "a".repeat(64), 1));
        var output = new MediaDevSpeechRuntime.SpeechOutput(artifact, Map.of(), false);
        when(speech.transcribe(context, TENANT, PRINCIPAL, request, false)).thenReturn(
                new MediaDevSpeechRuntime.TranscriptionResult(output, output, "final text", 1));
        return artifact;
    }

    private MediaDevSpeechStream prepare() {
        MediaDevSpeechRuntime.SpeechRightsGate gate = (tenant, principal, operation, source) ->
                new MediaDevSpeechRuntime.SpeechRightsGate.Decision(allowed.get()
                        ? MediaDevSpeechRuntime.SpeechRightsGate.Outcome.ALLOWED
                        : MediaDevSpeechRuntime.SpeechRightsGate.Outcome.DENIED, "RIGHTS_REVOKED", "evidence-1");
        return MediaDevSpeechStream.prepare(runtime, speech, provider, gate, Duration.ofSeconds(30),
                context, TENANT, PRINCIPAL, request, STREAM, "token");
    }

    @Test void streamsOnlyCanonicalAcknowledgedFramesAndRegistersFinalSeparately() throws Exception {
        setup();
        var events = new ArrayList<Map<String, Object>>();
        prepare().execute(events::add);
        assertThat(port.offers).isEqualTo(2);
        assertThat(events.stream().filter(e -> "ack".equals(e.get("event"))).count()).isEqualTo(2);
        assertThat(events).anySatisfy(e -> assertThat(e).containsEntry("event", "partial").containsEntry("text", "partial text"));
        assertThat(events.getLast()).containsEntry("event", "final").containsEntry("text", "final text");
        verify(speech).transcribe(context, TENANT, PRINCIPAL, request, false);
    }

    @Test void grpcFramesMustMatchExactSourceClockAndCompleteBeforeFinality() throws Exception {
        setup();
        var stream = prepare();
        byte[] first = new byte[MediaDevSpeechStream.FRAME_BYTES];
        byte[] last = new byte[16_000 * 2];
        byte[] altered = first.clone();
        altered[0] = 1;
        assertThatThrownBy(() -> stream.acceptExternalFrame(1, 0, altered))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        assertThatThrownBy(() -> stream.acceptExternalFrame(1, 1, first))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        assertThatThrownBy(stream::finishExternal).isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        assertThat(port.offers).isZero();
        assertThat(stream.acceptExternalFrame(1, 0, first)).isEqualTo("partial text");
        assertThatThrownBy(() -> stream.acceptExternalFrame(1, 0, first))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        assertThat(stream.acceptExternalFrame(2, 5000, last)).isNull();
        assertThat(stream.finishExternal()).isEqualTo("final text");
        assertThat(port.offers).isEqualTo(2);
        verify(speech).transcribe(context, TENANT, PRINCIPAL, request, false);
        stream.disposeExternal();
    }

    @Test void grpcFramesStopOnRevokedRights() throws Exception {
        setup();
        var stream = prepare();
        allowed.set(false);
        assertThatThrownBy(() -> stream.acceptExternalFrame(1, 0, new byte[MediaDevSpeechStream.FRAME_BYTES]))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        assertThat(port.offers).isZero();
        verify(runner, never()).transcribe(any(), anyString(), any(), any());
        stream.disposeExternal();
    }

    @Test void revokedSourceStopsBeforeAnotherFrameOrFinal() throws Exception {
        setup();
        var stream = prepare();
        assertThatThrownBy(() -> stream.execute(event -> allowed.set(false)))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        assertThat(port.offers).isEqualTo(1);
        verify(speech, never()).transcribe(any(), anyString(), anyString(), any(), anyBoolean());
    }

    @Test void refusesDifferentCanonicalSourceBeforeAnyProviderEffect() throws Exception {
        setup();
        port.source = "artifact:other@av1_other";
        assertThatThrownBy(this::prepare).isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        assertThat(port.offers).isZero();
        verify(runner, never()).transcribe(any(), anyString(), any(), any());
    }

    @Test void recoversAcknowledgedEosWithoutRepeatingProviderFrames() throws Exception {
        setup();
        port.closed = true;
        var session = mock(StreamSession.class);
        when(runtime.stream(TENANT, PRINCIPAL, STREAM)).thenReturn(Optional.of(session));
        when(runtime.streamConnectionTokenMatches(TENANT, STREAM, "token")).thenReturn(true);
        when(session.streamKind()).thenReturn(StreamKind.AUDIO);
        when(session.sourceRef()).thenReturn(port.source);
        when(session.sourceVersion()).thenReturn(port.source);
        when(session.clockDomainRef()).thenReturn("pcm-16000");
        when(session.sequenceStart()).thenReturn(0L);
        when(session.lastSequence()).thenReturn(2L);
        when(session.sourceCursor()).thenReturn(1L);
        when(session.inFlightSequence()).thenReturn(null);
        when(session.state()).thenReturn(StreamState.DRAINING);
        when(session.finality()).thenReturn(StreamFinality.NONE);
        when(session.leaseExpiresAt()).thenReturn(Instant.now().plusSeconds(60));
        when(runtime.currentTime()).thenReturn(Instant.now());
        var events = new ArrayList<Map<String, Object>>();
        prepare().execute(events::add);
        assertThat(port.offers).isZero();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).containsEntry("event", "final");
        verify(speech).transcribe(context, TENANT, PRINCIPAL, request, false);
        when(session.state()).thenReturn(StreamState.CLOSED);
        when(session.finality()).thenReturn(StreamFinality.FINAL_ACKNOWLEDGED);
        var replayOutput = new MediaDevSpeechRuntime.SpeechOutput(setupArtifact(), Map.of(), true);
        var replayResult = new MediaDevSpeechRuntime.TranscriptionResult(replayOutput, replayOutput, "final text", 1);
        when(speech.transcribe(context, TENANT, PRINCIPAL, request, true)).thenReturn(replayResult);
        prepare().execute(event -> { });
        verify(speech).transcribe(context, TENANT, PRINCIPAL, request, true);
        assertThat(port.offers).isZero();
        when(session.finality()).thenReturn(StreamFinality.UNKNOWN);
        assertThatThrownBy(this::prepare).isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
    }

    private MediaArtifact setupArtifact() { return runtime.artifact(TENANT, PRINCIPAL, "audio-1").orElseThrow(); }
}
