package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.stt.local.PcmWav;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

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
        String digest = MediaDevProjectRenderRuntime.sha256Hex(wav);
        var artifact = new MediaArtifact("tenant", "owner", "audio", "av1_audio", "out.wav", "audio/wav",
                wav.length, digest, "object", "INTERNAL", Instant.now(), Instant.now().plusSeconds(3600), Map.of());
        var output = new MediaDevSpeechRuntime.SpeechOutput(artifact, Map.of("rightsDecision", "stock"), replayOnly);
        when(speech.synthesize(context, "tenant", "owner", request, replayOnly)).thenReturn(output);
        when(runtime.artifact("tenant", "owner", "audio")).thenReturn(Optional.of(artifact));
        when(runtime.copyArtifactContent(eq("tenant"), eq("owner"), eq("audio"), eq(artifact.version()),
                any(), anyLong())).thenAnswer(call -> {
            byte[] content = wav.clone();
            if (corrupt) content[content.length - 1] ^= 1;
            ((java.io.OutputStream) call.getArgument(4)).write(content);
            return Optional.of(new com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactContentReadReceipt(
                    artifact.version(), digest, wav.length));
        });
        return MediaDevSpeechSynthesisStream.prepare(runtime, speech, context, "tenant", "owner", request, replayOnly,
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
        verify(speech).synthesize(context, "tenant", "owner", request, true);
    }

    @Test void revocationStopsBeforeFurtherAudioOrFinal() throws Exception {
        var stream = prepare(false, false);
        var events = new ArrayList<Map<String, Object>>();
        assertThatThrownBy(() -> stream.deliver(event -> { events.add(event); allowed.set(false); }))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).containsEntry("event", "audio");
    }

    @Test void rejectsCorruptedRegisteredAudio() {
        assertThatThrownBy(() -> prepare(false, true))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
    }
}
