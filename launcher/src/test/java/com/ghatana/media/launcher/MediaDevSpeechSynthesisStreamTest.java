package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.stt.local.PcmWav;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MediaDevSpeechSynthesisStreamTest {
    private final MediaRuntime runtime = mock(MediaRuntime.class);
    private final MediaDevSpeechRuntime speech = mock(MediaDevSpeechRuntime.class);
    private final MediaDevProjectRenderRuntime.RegistrationContext context =
            mock(MediaDevProjectRenderRuntime.RegistrationContext.class);
    private final MediaDevSpeechRuntime.SynthesizeRequest request =
            new MediaDevSpeechRuntime.SynthesizeRequest("request-1", "A lawful stock voice.", null, 1);
    private final AtomicBoolean allowed = new AtomicBoolean(true);

    private MediaDevSpeechSynthesisStream prepare(boolean replayOnly, boolean corrupt) throws Exception {
        short[] samples = new short[MediaDevSpeechSynthesisStream.CHUNK_SAMPLES + 10];
        for (int i = 0; i < samples.length; i++) samples[i] = (short) i;
        byte[] wav = PcmWav.encode(new PcmWav.Pcm(samples, 24_000));
        return prepare(replayOnly, corrupt, wav, Map.of("sampleRate", 24_000, "channels", 1,
                "bitsPerSample", 16, "durationMillis", samples.length * 1000 / 24_000));
    }

    private MediaDevSpeechSynthesisStream prepare(boolean replayOnly, boolean corrupt, byte[] wav,
                                                   Map<String, Object> audio) throws Exception {
        String digest = MediaDevProjectRenderRuntime.sha256Hex(wav);
        var artifact = new MediaArtifact("tenant", "owner", "audio", "av1_audio", "out.wav", "audio/wav",
                wav.length, digest, "object", "INTERNAL", Instant.now(), Instant.now().plusSeconds(3600), Map.of());
        var output = new MediaDevSpeechRuntime.SpeechOutput(artifact, Map.of("rightsDecision", "stock", "audio", audio), replayOnly);
        when(speech.synthesize(context, "tenant", "owner", request, replayOnly,
                com.ghatana.media.production.rendering.BoundedProcessRunner.CancellationToken.NEVER)).thenReturn(output);
        when(runtime.artifact("tenant", "owner", MediaArtifactVersionReference.from(artifact)))
                .thenReturn(Optional.of(artifact));
        when(runtime.copyArtifactContent(eq("tenant"), eq("owner"), eq(MediaArtifactVersionReference.from(artifact)),
                any(), anyLong())).thenAnswer(call -> {
            byte[] content = wav.clone();
            if (corrupt) content[content.length - 1] ^= 1;
            ((java.io.OutputStream) call.getArgument(3)).write(content);
            return Optional.of(new com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactContentReadReceipt(
                    artifact.version(), digest, wav.length));
        });
        return MediaDevSpeechSynthesisStream.prepare(runtime, speech, context, "tenant", "owner", request, replayOnly,
                com.ghatana.media.production.rendering.BoundedProcessRunner.CancellationToken.NEVER,
                () -> { if (!allowed.get()) throw new MediaDevSpeechRuntime.SpeechRefusedException(403, "REVOKED", "revoked"); },
                result -> assertThat(result.lineage()).containsEntry("rightsDecision", "stock"));
    }

    @Test void streamsExactPcmAndFinalReceiptOnReplay() throws Exception {
        var events = new ArrayList<Map<String, Object>>();
        prepare(true, false).deliver(events::add);
        assertThat(events).hasSize(3);
        assertThat(events.get(0)).containsEntry("event", "audio").containsEntry("sampleStart", 0);
        assertThat(events.get(1)).containsEntry("sequence", 1).containsEntry("sampleStart",
                MediaDevSpeechSynthesisStream.CHUNK_SAMPLES);
        byte[] second = Base64.getDecoder().decode((String) events.get(1).get("data"));
        assertThat(ByteBuffer.wrap(second).order(ByteOrder.LITTLE_ENDIAN).getShort())
                .isEqualTo((short) MediaDevSpeechSynthesisStream.CHUNK_SAMPLES);
        assertThat(events.get(2)).containsEntry("event", "final").containsEntry("artifactVersionId", "av1_audio")
                .containsEntry("replayed", true);
        verify(speech).synthesize(context, "tenant", "owner", request, true,
                com.ghatana.media.production.rendering.BoundedProcessRunner.CancellationToken.NEVER);
    }

    @Test void revocationStopsBeforeFurtherAudioOrFinal() throws Exception {
        var stream = prepare(false, false);
        var events = new ArrayList<Map<String, Object>>();
        assertThatThrownBy(() -> stream.deliver(event -> { events.add(event); allowed.set(false); }))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).containsEntry("event", "audio");
    }

    @Test void disclosureUsesThePinnedVersionEvenWhenTheArtifactHeadChanges() throws Exception {
        var stream = prepare(true, false);
        var pinned = new MediaArtifactVersionReference("audio", "av1_audio");
        var later = new MediaArtifact("tenant", "owner", "audio", "av1_later", "later.wav", "audio/wav",
                10, "b".repeat(64), "later-object", "INTERNAL", Instant.now(), Instant.now().plusSeconds(3600), Map.of());
        when(runtime.artifact("tenant", "owner", "audio")).thenReturn(Optional.of(later));
        var events = new ArrayList<Map<String, Object>>();
        assertThatThrownBy(() -> stream.deliver(event -> {
            events.add(event);
            when(runtime.artifact("tenant", "owner", pinned)).thenReturn(Optional.empty());
        })).isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).containsEntry("event", "audio");
        verify(runtime, never()).artifact("tenant", "owner", "audio");
    }

    @Test void revocationAfterLastAudioDoesNotPublishTheFinalReceipt() throws Exception {
        var stream = prepare(false, false);
        var events = new ArrayList<Map<String, Object>>();
        assertThatThrownBy(() -> stream.deliver(event -> {
            events.add(event);
            if (Integer.valueOf(1).equals(event.get("sequence"))) allowed.set(false);
        })).isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class,
                failure -> assertThat(failure.code()).isEqualTo("REVOKED"));
        assertThat(events).hasSize(2).allSatisfy(event -> assertThat(event).containsEntry("event", "audio"));
    }

    @Test void revocationDuringFinalWriteDoesNotCompleteSuccessfully() throws Exception {
        var stream = prepare(false, false);
        var events = new ArrayList<Map<String, Object>>();
        assertThatThrownBy(() -> stream.deliver(event -> {
            events.add(event);
            if ("final".equals(event.get("event"))) allowed.set(false);
        })).isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class,
                failure -> assertThat(failure.code()).isEqualTo("REVOKED"));
        // The final write already happened, but its completion cannot be acknowledged.
        assertThat(events).hasSize(3);
        assertThat(events.getLast()).containsEntry("event", "final");
    }

    @Test void readAdmissionIsReleasedBeforeAudioIsDelivered() throws Exception {
        var admission = new MediaDevSpeechReadAdmission(1, java.time.Duration.ofMillis(100));
        var events = new ArrayList<Map<String, Object>>();
        prepare(true, false).withReadAdmission(admission).deliver(event -> {
            admission.run(() -> events.add(event));
        });
        assertThat(events).hasSize(3);
        assertThat(events.getLast()).containsEntry("event", "final");
    }

    @Test void registeredPcmStreamsHaveIndependentCursorsAtOneSixteenAndSixtyFourClients() throws Exception {
        var stream = prepare(true, false);
        var expected = new ArrayList<Map<String, Object>>();
        stream.deliver(expected::add);
        for (int clients : new int[] {1, 16, 64}) {
            var start = new java.util.concurrent.CyclicBarrier(clients);
            try (var callers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var results = new ArrayList<java.util.concurrent.Future<java.util.List<Map<String, Object>>>>();
                for (int i = 0; i < clients; i++) {
                    results.add(callers.submit(() -> {
                        start.await(10, java.util.concurrent.TimeUnit.SECONDS);
                        var events = new ArrayList<Map<String, Object>>();
                        stream.deliver(events::add);
                        return events;
                    }));
                }
                for (var result : results) {
                    assertThat(result.get(15, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(expected);
                }
            }
        }
    }

    @Test void rejectsCorruptedRegisteredAudio() {
        assertThatThrownBy(() -> prepare(false, true))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
    }

    @Test void replayRequiresTheOriginalRightsAndInstalledModel() {
        var lineage = Map.<String, Object>of("rightsDecision", "grant-1", "model",
                Map.of("manifestSha256", "manifest-1"));
        assertThatCode(() -> MediaDevSpeechRuntime.requireMatchingSynthesisLineage(
                lineage, "grant-1", "manifest-1")).doesNotThrowAnyException();
        for (String[] changed : new String[][] {{"grant-2", "manifest-1"}, {"grant-1", "manifest-2"},
                {"", "manifest-1"}, {"grant-1", null}}) {
            assertThatThrownBy(() -> MediaDevSpeechRuntime.requireMatchingSynthesisLineage(lineage, changed[0], changed[1]))
                    .isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class,
                            failure -> assertThat(failure.code()).isEqualTo("RIGHTS_DECISION_STALE"));
        }
        assertThatThrownBy(() -> MediaDevSpeechRuntime.requireMatchingSynthesisLineage(
                Map.of("rightsDecision", "grant-1"), "grant-1", "manifest-1"))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
    }

    @Test void refusesImplicitConversionAndMismatchedAudioLineageBeforeDelivery() throws Exception {
        var audio = Map.<String, Object>of("sampleRate", 24_000, "channels", 1, "bitsPerSample", 16,
                "durationMillis", 100);
        byte[] wrongRate = PcmWav.encode(new PcmWav.Pcm(new short[2400], 16_000));
        byte[] mono = PcmWav.encode(new PcmWav.Pcm(new short[2400], 24_000));
        var stereoBytes = new ByteArrayOutputStream();
        var stereoFormat = new AudioFormat(24_000, 16, 2, true, false);
        try (var stream = new AudioInputStream(new ByteArrayInputStream(new byte[2400 * 4]), stereoFormat, 2400)) {
            AudioSystem.write(stream, AudioFileFormat.Type.WAVE, stereoBytes);
        }
        for (byte[] invalid : new byte[][] {wrongRate, stereoBytes.toByteArray(),
                java.util.Arrays.copyOf(mono, mono.length - 4)}) {
            assertThatThrownBy(() -> prepare(false, false, invalid, audio))
                    .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        }
        var wrongDuration = Map.<String, Object>of("sampleRate", 24_000, "channels", 1, "bitsPerSample", 16,
                "durationMillis", 101);
        assertThatThrownBy(() -> prepare(false, false, mono, wrongDuration))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        assertThatThrownBy(() -> prepare(false, false, mono, Map.of()))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
    }
}
