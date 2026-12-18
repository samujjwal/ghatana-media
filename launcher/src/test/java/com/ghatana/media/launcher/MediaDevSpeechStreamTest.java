package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.audio.streaming.AudioStreamSession;
import com.ghatana.media.production.rendering.BoundedProcessRunner;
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
import org.junit.jupiter.api.io.TempDir;

import java.time.Duration;
import java.time.Instant;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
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
        int endings;
        boolean closed;
        int versionOffset;
        boolean renewSoon;
        String source = MediaDevSpeechStream.sourceRef("audio-1", "av1_source");
        @Override public Optional<Binding> currentBinding(String tenant, String stream, String principal) {
            if (closed) return Optional.empty();
            return Optional.of(new Binding(STREAM, TENANT, PRINCIPAL, "purpose", 1, last + 2L + versionOffset, last,
                    Instant.now().plusSeconds(renewSoon ? 5 : 60), last < 0 ? null : source, last < 0 ? null : (long) last,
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
            endings++;
            return new OfferFeedback(Result.acknowledged(last + 1), 0, false, true);
        }
    }

    private MediaArtifact setup() throws Exception {
        byte[] wav = PcmWav.encode(new PcmWav.Pcm(new short[16_000 * 6], 16_000));
        String digest = MediaDevProjectRenderRuntime.sha256Hex(wav);
        var artifact = new MediaArtifact(TENANT, PRINCIPAL, "audio-1", "av1_source", "source.wav", "audio/wav",
                wav.length, digest, "object", "INTERNAL", Instant.now(), Instant.now().plusSeconds(3600), Map.of());
        when(runtime.artifact(TENANT, PRINCIPAL,
                com.ghatana.media.runtime.MediaArtifactVersionReference.from(artifact))).thenReturn(Optional.of(artifact));
        when(runtime.artifact(TENANT, PRINCIPAL, "audio-1")).thenReturn(Optional.of(artifact));
        when(runtime.copyArtifactContent(eq(TENANT), eq(PRINCIPAL),
                eq(com.ghatana.media.runtime.MediaArtifactVersionReference.from(artifact)), any(), anyLong()))
                .thenAnswer(call -> {
                    ((java.io.OutputStream) call.getArgument(3)).write(wav);
                    return Optional.of(new com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactContentReadReceipt(
                            artifact.version(), digest, wav.length));
                });
        when(runtime.devSpeechAudioStreamFramePort(TENANT, PRINCIPAL, STREAM, "token", null, "en")).thenReturn(port);
        when(runtime.currentTime()).thenReturn(Instant.now());
        when(runtime.devSpeechStreamDisclosureAllowed(TENANT, PRINCIPAL, STREAM, "token")).thenReturn(true);
        when(runtime.devAdmission()).thenReturn(new MediaDevRenderAdmission(
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), 2, 2));
        when(provider.runner()).thenReturn(runner);
        when(provider.install()).thenReturn(install);
        when(install.manifest()).thenReturn(manifest);
        when(manifest.verifiedLanguages()).thenReturn(Set.of("en"));
        when(install.stillCurrent()).thenReturn(true);
        when(runner.transcribe(any(), eq("en"), any(), any())).thenReturn(
                new LocalWhisperCppRunner.Transcription("partial text", List.of(), "en", "a".repeat(64), 1));
        when(runner.transcribeTimed(any(), eq("en"), any(), any())).thenReturn(
                new LocalWhisperCppRunner.TimedTranscription(
                        new LocalWhisperCppRunner.Transcription("partial text", List.of(), "en", "a".repeat(64), 1),
                        Optional.of(new com.ghatana.stt.local.WhisperWordAlignment.Result("b".repeat(64),
                                "c".repeat(64), "a".repeat(64), "d".repeat(64), List.of(
                                new com.ghatana.stt.local.WhisperWordAlignment.Word("partial", 0, 400, 0.9),
                                new com.ghatana.stt.local.WhisperWordAlignment.Word("text", 400, 800, 0.9)),
                                "WHISPER_WORD_SPLIT_SEGMENTS"))));
        var output = new MediaDevSpeechRuntime.SpeechOutput(artifact, Map.of(), false);
        when(speech.transcribe(eq(context), eq(TENANT), eq(PRINCIPAL), eq(request), eq(false), any(Duration.class), any(BoundedProcessRunner.CancellationToken.class))).thenReturn(
                new MediaDevSpeechRuntime.TranscriptionResult(output, output, "final text", 1));
        return artifact;
    }

    private MediaDevSpeechStream prepare() { return prepare(System::nanoTime); }

    private MediaDevSpeechStream prepare(LongSupplier nanoTime) {
        MediaDevSpeechRuntime.SpeechRightsGate gate = (tenant, principal, operation, source) ->
                new MediaDevSpeechRuntime.SpeechRightsGate.Decision(allowed.get()
                        ? MediaDevSpeechRuntime.SpeechRightsGate.Outcome.ALLOWED
                        : MediaDevSpeechRuntime.SpeechRightsGate.Outcome.DENIED, "RIGHTS_REVOKED", "evidence-1");
        return MediaDevSpeechStream.prepare(runtime, speech, provider, gate, Duration.ofSeconds(30),
                context, TENANT, PRINCIPAL, request, STREAM, "token", nanoTime);
    }

    @Test void streamsOnlyCanonicalAcknowledgedFramesAndRegistersFinalSeparately() throws Exception {
        setup();
        var events = new ArrayList<Map<String, Object>>();
        prepare().execute(events::add);
        assertThat(port.offers).isEqualTo(2);
        assertThat(events.stream().filter(e -> "ack".equals(e.get("event"))).count()).isEqualTo(2);
        assertThat(events).anySatisfy(e -> assertThat(e).containsEntry("event", "partial").containsEntry("text", "partial text"));
        assertThat(events).anySatisfy(e -> assertThat(e).containsEntry("event", "partial")
                .containsEntry("wordTimingBasis", "WHISPER_WORD_SPLIT_SEGMENTS")
                .containsEntry("words", List.of(Map.of("text", "partial", "startMillis", 0L, "endMillis", 400L),
                        Map.of("text", "text", "startMillis", 400L, "endMillis", 800L))));
        assertThat(events.getLast()).containsEntry("event", "final").containsEntry("text", "final text");
        verify(speech).transcribe(eq(context), eq(TENANT), eq(PRINCIPAL), eq(request), eq(false), any(Duration.class), any(BoundedProcessRunner.CancellationToken.class));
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
        verify(speech).transcribe(eq(context), eq(TENANT), eq(PRINCIPAL), eq(request), eq(false), any(Duration.class), any(BoundedProcessRunner.CancellationToken.class));
        stream.disposeExternal();
    }

    @Test void grpcFinalUsesRemainingBudgetAndRejectsExpiredEos() throws Exception {
        setup();
        var clock = new AtomicLong();
        var stream = prepare(clock::get);
        try {
            stream.acceptExternalFrame(1, 0, new byte[MediaDevSpeechStream.FRAME_BYTES]);
            stream.acceptExternalFrame(2, 5000, new byte[16_000 * 2]);
            clock.set(Duration.ofSeconds(30).toNanos());
            assertThatThrownBy(stream::finishExternal)
                    .isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class,
                            failure -> assertThat(failure.code()).isEqualTo("SPEECH_TIMEOUT"));
            assertThat(port.endings).isZero();
            verify(speech, never()).transcribe(any(), anyString(), anyString(), any(), anyBoolean(), any(Duration.class), any(BoundedProcessRunner.CancellationToken.class));
        } finally {
            stream.disposeExternal();
        }
    }

    @Test void grpcFinalPassesOnlyUnspentBudgetToTranscription() throws Exception {
        setup();
        var clock = new AtomicLong();
        var stream = prepare(clock::get);
        try {
            stream.acceptExternalFrame(1, 0, new byte[MediaDevSpeechStream.FRAME_BYTES]);
            stream.acceptExternalFrame(2, 5000, new byte[16_000 * 2]);
            clock.set(Duration.ofSeconds(11).toNanos());
            assertThat(stream.finishExternal()).isEqualTo("final text");
            verify(speech).transcribe(eq(context), eq(TENANT), eq(PRINCIPAL), eq(request), eq(false),
                    eq(Duration.ofSeconds(19)), any(BoundedProcessRunner.CancellationToken.class));
        } finally {
            stream.disposeExternal();
        }
    }

    @Test void pullStreamRejectsExpiredEosAfterLastFrame() throws Exception {
        setup();
        var clock = new AtomicLong();
        var events = new ArrayList<Map<String, Object>>();
        assertThatThrownBy(() -> prepare(clock::get).execute(event -> {
            events.add(event);
            if ("ack".equals(event.get("event")) && Integer.valueOf(1).equals(event.get("sequence"))) {
                clock.set(Duration.ofSeconds(30).toNanos());
            }
        })).isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class,
                failure -> assertThat(failure.code()).isEqualTo("SPEECH_TIMEOUT"));
        assertThat(port.offers).isEqualTo(2);
        assertThat(port.endings).isZero();
        assertThat(events).noneMatch(event -> "final".equals(event.get("event")));
        verify(speech, never()).transcribe(any(), anyString(), anyString(), any(), anyBoolean(), any(Duration.class), any(BoundedProcessRunner.CancellationToken.class));
    }

    @Test void finalRecognizerReceivesTheStreamingDeadline(@TempDir Path scratch) throws Exception {
        setup();
        when(context.tenantId()).thenReturn(TENANT);
        when(context.principalId()).thenReturn(PRINCIPAL);
        when(context.requestId()).thenReturn(request.requestId());
        var gate = (MediaDevSpeechRuntime.SpeechRightsGate) (tenant, principal, operation, artifact) ->
                new MediaDevSpeechRuntime.SpeechRightsGate.Decision(
                        MediaDevSpeechRuntime.SpeechRightsGate.Outcome.ALLOWED, "", "evidence-1");
        var realSpeech = new MediaDevSpeechRuntime(runtime, mock(MediaDevProjectRenderRuntime.OutputRegistrar.class),
                provider, null, gate, MediaDevSpeechRuntime.SpeechRightsGate.unavailable(),
                RightsConsentResolver.unavailable(), new MediaDevSpeechSpool(scratch), MediaDevRequestLedger.inMemory());
        assertThatThrownBy(() -> realSpeech.transcribe(context, TENANT, PRINCIPAL, request, false, Duration.ZERO))
                .isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class,
                        failure -> assertThat(failure.code()).isEqualTo("SPEECH_TIMEOUT"));
        verify(runner, never()).transcribeWithTokenTiming(any(), anyString(), any(), any());
        when(runner.transcribeWithTokenTiming(any(), eq("en"), any(), any())).thenThrow(new com.ghatana.stt.local.LocalSpeechException(
                com.ghatana.stt.local.LocalSpeechException.Code.PROCESS_FAILED, "test"));
        assertThatThrownBy(() -> realSpeech.transcribe(context, TENANT, PRINCIPAL, request, false, Duration.ofSeconds(30)))
                .isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class,
                        failure -> assertThat(failure.code()).isEqualTo("SPEECH_OUTCOME_UNKNOWN"));
        var timeout = org.mockito.ArgumentCaptor.forClass(Duration.class);
        verify(runner).transcribeWithTokenTiming(any(), eq("en"), timeout.capture(), any());
        assertThat(timeout.getValue()).isGreaterThan(Duration.ZERO).isLessThan(Duration.ofSeconds(30));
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

    @Test void cancellationReachesPartialInferenceAndPreventsFinalPublication() throws Exception {
        setup();
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        when(runner.transcribe(any(), eq("en"), any(), any())).thenAnswer(call -> {
            cancelled.set(true);
            BoundedProcessRunner.CancellationToken token = call.getArgument(3);
            assertThat(token.isCancelled()).isTrue();
            return new LocalWhisperCppRunner.Transcription("discarded", List.of(), "en", "a".repeat(64), 1);
        });
        var stream = prepare();
        assertThatThrownBy(() -> stream.acceptExternalFrame(1, 0,
                new byte[MediaDevSpeechStream.FRAME_BYTES], cancelled::get))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        assertThatThrownBy(() -> stream.finishExternal(cancelled::get))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        assertThat(port.endings).isZero();
        verify(speech, never()).transcribe(any(), anyString(), anyString(), any(), anyBoolean(), any(), any());
        stream.disposeExternal();
    }

    @Test void grpcReconnectVerifiesCommittedHistoryBeforeContinuingWithoutRedispatch() throws Exception {
        setup();
        port.last = 0;
        var session = mock(StreamSession.class);
        when(session.version()).thenReturn(2L);
        when(runtime.stream(TENANT, PRINCIPAL, STREAM)).thenReturn(Optional.of(session));
        var stream = prepare();
        byte[] first = new byte[MediaDevSpeechStream.FRAME_BYTES];
        byte[] last = new byte[16_000 * 2];
        assertThatThrownBy(() -> stream.acceptExternalFrame(1, 0, first))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        assertThat(port.offers).isZero();
        // A failed proof requires a new RPC binding.
        stream.disposeExternal();
        when(runtime.matchesCaptureHistory(eq(session), any())).thenAnswer(call -> {
            java.util.function.LongFunction<com.ghatana.media.runtime.MediaRuntimeContracts.CaptureFrameProof> proof = call.getArgument(1);
            assertThat(proof.apply(0).fingerprint()).isEqualTo(CaptureGrpcProvider.fingerprint(
                    MediaDevProjectRenderRuntime.sha256Hex(first), 0, null, null));
            return true;
        });
        var resumed = prepare();
        assertThat(resumed.acceptExternalFrame(1, 0, first)).isNull();
        assertThat(port.offers).isZero();
        assertThat(resumed.acceptExternalFrame(2, 5000, last)).isNull();
        assertThat(port.offers).isEqualTo(1);
        assertThat(resumed.finishExternal()).isEqualTo("final text");
        verify(runner, never()).transcribe(any(), anyString(), any(), any());
        resumed.disposeExternal();
    }

    @Test void grpcAdvertisesDurableResumeOnlyForReadableExactHistory() throws Exception {
        setup();
        when(runtime.durableDevSpeechStreamStore()).thenReturn(true);
        var session = mock(StreamSession.class);
        when(session.version()).thenReturn(2L);
        when(session.lastSequence()).thenReturn(0L);
        when(runtime.stream(TENANT, PRINCIPAL, STREAM)).thenReturn(Optional.of(session));
        byte[] first = new byte[MediaDevSpeechStream.FRAME_BYTES];
        when(runtime.matchesCaptureHistory(eq(session), any())).thenAnswer(call -> {
            java.util.function.LongFunction<com.ghatana.media.runtime.MediaRuntimeContracts.CaptureFrameProof> proof = call.getArgument(1);
            assertThat(proof.apply(0).fingerprint()).isEqualTo(CaptureGrpcProvider.fingerprint(
                    MediaDevProjectRenderRuntime.sha256Hex(first), 0, null, null));
            return false;
        });
        var unverified = prepare();
        unverified.acceptExternalFrame(1, 0, first);
        assertThat(unverified.durableResumeEnabled()).isFalse();
        unverified.disposeExternal();

        port.last = -1;
        when(runtime.matchesCaptureHistory(eq(session), any())).thenReturn(true);
        var verified = prepare();
        verified.acceptExternalFrame(1, 0, first);
        assertThat(verified.durableResumeEnabled()).isTrue();
        verified.disposeExternal();
    }

    @Test void grpcRenewalRevalidatesHistoryAndRejectsConcurrentAdvanceOrChangedProof() throws Exception {
        setup();
        port.last = 0;
        port.renewSoon = true;
        var session = mock(StreamSession.class);
        when(session.version()).thenAnswer(call -> port.last + 2L + port.versionOffset);
        when(session.lastSequence()).thenAnswer(call -> (long) port.last);
        when(runtime.stream(TENANT, PRINCIPAL, STREAM)).thenReturn(Optional.of(session));
        when(runtime.matchesCaptureHistory(eq(session), any())).thenReturn(true);
        doAnswer(call -> { port.versionOffset++; port.renewSoon = false; return null; })
                .when(runtime).reconnectDevSpeechStream(eq(TENANT), eq(PRINCIPAL), eq(STREAM), eq("token"), any());
        var resumed = prepare();
        try {
            assertThat(resumed.acceptExternalFrame(1, 0, new byte[MediaDevSpeechStream.FRAME_BYTES])).isNull();
            assertThat(resumed.acceptExternalFrame(2, 5000, new byte[16_000 * 2])).isNull();
            assertThat(port.offers).isEqualTo(1);
            verify(runtime, times(2)).matchesCaptureHistory(eq(session), any());
        } finally { resumed.disposeExternal(); }

        // A changed proof under a renewed revision must not dispatch the next frame.
        port.last = 0;
        port.renewSoon = true;
        when(runtime.matchesCaptureHistory(eq(session), any())).thenReturn(true, false);
        var refused = prepare();
        try {
            assertThat(refused.acceptExternalFrame(1, 0, new byte[MediaDevSpeechStream.FRAME_BYTES])).isNull();
            assertThatThrownBy(() -> refused.acceptExternalFrame(2, 5000, new byte[16_000 * 2]))
                    .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
            assertThat(port.offers).isEqualTo(1);
        } finally { refused.disposeExternal(); }

        // Another writer advancing the cursor is never treated as lease renewal.
        port.renewSoon = false;
        when(runtime.matchesCaptureHistory(eq(session), any())).thenReturn(true);
        var concurrent = prepare();
        try {
            assertThat(concurrent.acceptExternalFrame(1, 0, new byte[MediaDevSpeechStream.FRAME_BYTES])).isNull();
            port.last = 1;
            assertThatThrownBy(() -> concurrent.acceptExternalFrame(2, 5000, new byte[16_000 * 2]))
                    .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
            assertThat(port.offers).isEqualTo(1);
        } finally { concurrent.disposeExternal(); }
    }

    @Test void grpcTerminalReplayRequiresReceiptAndAllExactFrames() throws Exception {
        var artifact = setup();
        port.closed = true;
        var session = mock(StreamSession.class);
        when(runtime.streamConnectionTokenMatches(TENANT, STREAM, "token")).thenReturn(true);
        when(runtime.stream(TENANT, PRINCIPAL, STREAM)).thenReturn(Optional.of(session));
        when(session.streamKind()).thenReturn(StreamKind.AUDIO);
        when(session.sourceRef()).thenReturn(port.source);
        when(session.sourceVersion()).thenReturn(port.source);
        when(session.clockDomainRef()).thenReturn("pcm-16000");
        when(session.sequenceStart()).thenReturn(0L);
        when(session.lastSequence()).thenReturn(2L);
        when(session.sourceCursor()).thenReturn(1L);
        when(session.inFlightSequence()).thenReturn(null);
        when(session.state()).thenReturn(StreamState.CLOSED);
        when(session.finality()).thenReturn(StreamFinality.FINAL_ACKNOWLEDGED);
        assertThatThrownBy(this::prepare).isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        when(runtime.terminalReceiptMatches(session, 2)).thenReturn(true);
        var output = new MediaDevSpeechRuntime.SpeechOutput(artifact, Map.of(), true);
        when(speech.transcribe(eq(context), eq(TENANT), eq(PRINCIPAL), eq(request), eq(true), any(Duration.class), any(BoundedProcessRunner.CancellationToken.class))).thenReturn(
                new MediaDevSpeechRuntime.TranscriptionResult(output, output, "final text", 1));
        var stream = prepare();
        assertThat(stream.acceptExternalFrame(1, 0, new byte[MediaDevSpeechStream.FRAME_BYTES])).isNull();
        assertThatThrownBy(stream::finishExternal).isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        assertThat(stream.acceptExternalFrame(2, 5000, new byte[16_000 * 2])).isNull();
        assertThat(stream.finishExternal()).isEqualTo("final text");
        assertThat(port.offers).isZero();
        verify(speech).transcribe(eq(context), eq(TENANT), eq(PRINCIPAL), eq(request), eq(true), any(Duration.class), any(BoundedProcessRunner.CancellationToken.class));
        stream.disposeExternal();
    }

    @Test void pinnedSourceRemainsUsableWhenALaterVersionExists() throws Exception {
        var source = setup();
        var newer = new MediaArtifact(TENANT, PRINCIPAL, source.artifactId(), "av1_later", "later.wav",
                "audio/wav", source.sizeBytes(), "b".repeat(64), "later-object", "INTERNAL",
                Instant.now(), Instant.now().plusSeconds(3600), Map.of());
        when(runtime.artifact(TENANT, PRINCIPAL, source.artifactId())).thenReturn(Optional.of(newer));
        var stream = prepare();
        try {
            assertThat(stream.currentExternal()).isTrue();
            assertThat(stream.acceptExternalFrame(1, 0, new byte[MediaDevSpeechStream.FRAME_BYTES]))
                    .isEqualTo("partial text");
            when(runtime.artifact(TENANT, PRINCIPAL,
                    com.ghatana.media.runtime.MediaArtifactVersionReference.from(source))).thenReturn(Optional.empty());
            assertThat(stream.currentExternal()).isFalse();
            assertThatThrownBy(() -> stream.acceptExternalFrame(2, 5000, new byte[16_000 * 2]))
                    .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
            assertThat(port.offers).isEqualTo(1);
        } finally {
            stream.disposeExternal();
        }
    }

    @Test void revokedSourceStopsBeforeAnotherFrameOrFinal() throws Exception {
        setup();
        var stream = prepare();
        assertThatThrownBy(() -> stream.execute(event -> allowed.set(false)))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        assertThat(port.offers).isEqualTo(1);
        verify(speech, never()).transcribe(any(), anyString(), anyString(), any(), anyBoolean(), any(Duration.class), any(BoundedProcessRunner.CancellationToken.class));
    }

    @Test void finalTranscriptionRejectsChangedSourceBytesBeforeInference(@TempDir Path scratch) throws Exception {
        var source = setup();
        byte[] changed = PcmWav.encode(new PcmWav.Pcm(new short[16_000 * 6], 16_000));
        changed[44] ^= 1;
        doAnswer(call -> {
            ((java.io.OutputStream) call.getArgument(3)).write(changed);
            return Optional.of(new com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactContentReadReceipt(
                    source.version(), source.sha256(), changed.length));
        }).when(runtime).copyArtifactContent(eq(TENANT), eq(PRINCIPAL),
                eq(com.ghatana.media.runtime.MediaArtifactVersionReference.from(source)), any(), anyLong());
        when(context.tenantId()).thenReturn(TENANT);
        when(context.principalId()).thenReturn(PRINCIPAL);
        when(context.requestId()).thenReturn(request.requestId());
        var allowedGate = (MediaDevSpeechRuntime.SpeechRightsGate) (tenant, principal, operation, artifact) ->
                new MediaDevSpeechRuntime.SpeechRightsGate.Decision(
                        MediaDevSpeechRuntime.SpeechRightsGate.Outcome.ALLOWED, "", "evidence-1");
        var realSpeech = new MediaDevSpeechRuntime(runtime, mock(MediaDevProjectRenderRuntime.OutputRegistrar.class),
                provider, null, allowedGate, MediaDevSpeechRuntime.SpeechRightsGate.unavailable(),
                RightsConsentResolver.unavailable(), new MediaDevSpeechSpool(scratch), MediaDevRequestLedger.inMemory());
        assertThatThrownBy(() -> realSpeech.transcribe(context, TENANT, PRINCIPAL, request, false))
                .isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class,
                        failure -> assertThat(failure.code()).isEqualTo("SOURCE_INTEGRITY_MISMATCH"));
        verify(runner, never()).transcribe(any(), anyString(), any(), any());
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
        when(runtime.terminalReceiptMatches(session, 2)).thenReturn(true);
        when(session.leaseExpiresAt()).thenReturn(Instant.now().plusSeconds(60));
        when(runtime.currentTime()).thenReturn(Instant.now());
        var replayOutput = new MediaDevSpeechRuntime.SpeechOutput(setupArtifact(), Map.of(), true);
        var replayResult = new MediaDevSpeechRuntime.TranscriptionResult(replayOutput, replayOutput, "final text", 1);
        when(speech.transcribe(eq(context), eq(TENANT), eq(PRINCIPAL), eq(request), eq(true), any(Duration.class), any(BoundedProcessRunner.CancellationToken.class))).thenReturn(replayResult);
        var events = new ArrayList<Map<String, Object>>();
        prepare().execute(events::add);
        assertThat(port.offers).isZero();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).containsEntry("event", "final");
        verify(speech, never()).transcribe(eq(context), eq(TENANT), eq(PRINCIPAL), eq(request), eq(false), any(Duration.class), any(BoundedProcessRunner.CancellationToken.class));
        when(session.state()).thenReturn(StreamState.CLOSED);
        when(session.finality()).thenReturn(StreamFinality.FINAL_ACKNOWLEDGED);
        prepare().execute(event -> { });
        verify(speech, times(2)).transcribe(eq(context), eq(TENANT), eq(PRINCIPAL), eq(request), eq(true), any(Duration.class), any(BoundedProcessRunner.CancellationToken.class));
        assertThat(port.offers).isZero();
        when(session.state()).thenReturn(StreamState.DRAINING);
        when(session.finality()).thenReturn(StreamFinality.NONE);
        when(speech.transcribe(eq(context), eq(TENANT), eq(PRINCIPAL), eq(request), eq(true), any(Duration.class), any(BoundedProcessRunner.CancellationToken.class)))
                .thenThrow(new MediaDevRequestLedger.LedgerRefusedException(503, "REQUEST_REPLAY_UNAVAILABLE", "missing", Map.of()));
        var failedEvents = new ArrayList<Map<String, Object>>();
        assertThatThrownBy(() -> prepare().execute(failedEvents::add))
                .isInstanceOf(MediaDevRequestLedger.LedgerRefusedException.class);
        assertThat(failedEvents).isEmpty();
        verify(speech, never()).transcribe(eq(context), eq(TENANT), eq(PRINCIPAL), eq(request), eq(false), any(Duration.class), any(BoundedProcessRunner.CancellationToken.class));
        when(session.finality()).thenReturn(StreamFinality.UNKNOWN);
        assertThatThrownBy(this::prepare).isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
    }

    private MediaArtifact setupArtifact() { return runtime.artifact(TENANT, PRINCIPAL, "audio-1").orElseThrow(); }
}
