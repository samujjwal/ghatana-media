package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.stt.local.LocalSpeechException;
import com.ghatana.stt.local.PcmWav;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Base64;
import java.util.Map;

/** Delivers bounded PCM chunks from one registered synthesis result. */
final class MediaDevSpeechSynthesisStream {
    static final int CHUNK_SAMPLES = 16_384;
    private final MediaDevSpeechRuntime.SpeechOutput output;
    private final PcmWav.Pcm pcm;
    private final Runnable current;

    private MediaDevSpeechSynthesisStream(MediaDevSpeechRuntime.SpeechOutput output, PcmWav.Pcm pcm, Runnable current) {
        this.output = output;
        this.pcm = pcm;
        this.current = current;
    }

    static MediaDevSpeechSynthesisStream prepare(MediaRuntime runtime, MediaDevSpeechRuntime speech,
            MediaDevProjectRenderRuntime.RegistrationContext context, String tenant, String principal,
            MediaDevSpeechRuntime.SynthesizeRequest request, boolean replayOnly, Runnable current,
            java.util.function.Consumer<MediaDevSpeechRuntime.SpeechOutput> bindEvidence) {
        var output = speech.synthesize(context, tenant, principal, request, replayOnly);
        bindEvidence.accept(output);
        current.run();
        MediaArtifact artifact = output.artifact();
        if (!"audio/wav".equals(artifact.contentType()) || artifact.sizeBytes() > MediaDevSpeechRuntime.MAX_SOURCE_BYTES) {
            throw unavailable();
        }
        var bytes = new ByteArrayOutputStream((int) artifact.sizeBytes());
        try {
            runtime.copyArtifactContent(tenant, principal, artifact.artifactId(), artifact.version(), bytes,
                    MediaDevSpeechRuntime.MAX_SOURCE_BYTES)
                    .orElseThrow(MediaDevSpeechSynthesisStream::unavailable);
            if (bytes.size() != artifact.sizeBytes()
                    || !artifact.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(bytes.toByteArray()))) {
                throw unavailable();
            }
            Runnable authorized = () -> {
                current.run();
                var live = runtime.artifact(tenant, principal, artifact.artifactId()).orElseThrow(
                        MediaDevSpeechSynthesisStream::unavailable);
                if (!live.versionId().equals(artifact.versionId()) || !live.sha256().equals(artifact.sha256())) {
                    throw unavailable();
                }
            };
            authorized.run();
            return new MediaDevSpeechSynthesisStream(output, PcmWav.decode(bytes.toByteArray()), authorized);
        } catch (IOException | LocalSpeechException failure) {
            throw unavailable();
        }
    }

    void deliver(MediaDevSpeechStream.EventSink sink) throws IOException {
        int sequence = 0;
        for (int start = 0; start < pcm.samples().length; start += CHUNK_SAMPLES) {
            current.run();
            int count = Math.min(CHUNK_SAMPLES, pcm.samples().length - start);
            var bytes = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < count; i++) bytes.putShort(pcm.samples()[start + i]);
            sink.emit(Map.of("event", "audio", "scope", "DEV_ONLY", "sequence", sequence++,
                    "sampleStart", start, "sampleRate", pcm.sampleRate(), "encoding", "PCM_S16LE_MONO",
                    "data", Base64.getEncoder().encodeToString(bytes.array())));
        }
        current.run();
        var artifact = output.artifact();
        sink.emit(Map.of("event", "final", "scope", "DEV_ONLY", "artifactId", artifact.artifactId(),
                "artifactVersionId", artifact.versionId(), "sha256", artifact.sha256(),
                "sampleRate", pcm.sampleRate(), "sampleCount", pcm.samples().length, "replayed", output.replayed()));
    }

    private static MediaDevSpeechRuntime.SpeechRefusedException unavailable() {
        return new MediaDevSpeechRuntime.SpeechRefusedException(503, "SPEECH_OUTPUT_UNCONFIRMED",
                "the exact registered WAV could not be verified; replay the same request");
    }
}
