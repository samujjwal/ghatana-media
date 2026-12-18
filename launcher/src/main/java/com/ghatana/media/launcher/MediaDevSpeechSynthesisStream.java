package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.stt.local.LocalSpeechException;
import com.ghatana.stt.local.PcmWav;

import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Base64;
import java.util.Map;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.UnsupportedAudioFileException;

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

    MediaDevSpeechSynthesisStream withReadAdmission(MediaDevSpeechReadAdmission admission) {
        return new MediaDevSpeechSynthesisStream(output, pcm, () -> admission.run(current));
    }

    static MediaDevSpeechSynthesisStream prepare(MediaRuntime runtime, MediaDevSpeechRuntime speech,
            MediaDevProjectRenderRuntime.RegistrationContext context, String tenant, String principal,
            MediaDevSpeechRuntime.SynthesizeRequest request, boolean replayOnly,
            com.ghatana.media.production.rendering.BoundedProcessRunner.CancellationToken cancellation,
            Runnable current, java.util.function.Consumer<MediaDevSpeechRuntime.SpeechOutput> bindEvidence) {
        var output = speech.synthesize(context, tenant, principal, request, replayOnly, cancellation);
        bindEvidence.accept(output);
        current.run();
        MediaArtifact artifact = output.artifact();
        if (!"audio/wav".equals(artifact.contentType()) || artifact.sizeBytes() > MediaDevSpeechRuntime.MAX_SOURCE_BYTES) {
            throw unavailable();
        }
        var bytes = new ByteArrayOutputStream((int) artifact.sizeBytes());
        try {
            runtime.copyArtifactContent(tenant, principal, MediaArtifactVersionReference.from(artifact), bytes,
                    MediaDevSpeechRuntime.MAX_SOURCE_BYTES)
                    .orElseThrow(MediaDevSpeechSynthesisStream::unavailable);
            if (bytes.size() != artifact.sizeBytes()
                    || !artifact.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(bytes.toByteArray()))) {
                throw unavailable();
            }
            Runnable authorized = () -> {
                current.run();
                var live = runtime.artifact(tenant, principal, MediaArtifactVersionReference.from(artifact)).orElseThrow(
                        MediaDevSpeechSynthesisStream::unavailable);
                if (!live.versionId().equals(artifact.versionId()) || !live.sha256().equals(artifact.sha256())) {
                    throw unavailable();
                }
            };
            authorized.run();
            return new MediaDevSpeechSynthesisStream(output, decodeRegisteredPcm(bytes.toByteArray(), output.lineage()), authorized);
        } catch (IOException | UnsupportedAudioFileException | LocalSpeechException failure) {
            throw unavailable();
        }
    }

    /** The stream must disclose the registered mono PCM, without implicit downmixing or resampling. */
    private static PcmWav.Pcm decodeRegisteredPcm(byte[] wav, Map<String, Object> lineage)
            throws IOException, UnsupportedAudioFileException, LocalSpeechException {
        if (!AudioFileFormat.Type.WAVE.equals(AudioSystem.getAudioFileFormat(new ByteArrayInputStream(wav)).getType())) {
            throw unavailable();
        }
        try (var stream = AudioSystem.getAudioInputStream(new ByteArrayInputStream(wav))) {
            var format = stream.getFormat();
            long frames = stream.getFrameLength();
            if (!AudioFormat.Encoding.PCM_SIGNED.equals(format.getEncoding()) || format.getChannels() != 1
                    || format.getSampleSizeInBits() != 16 || format.isBigEndian() || format.getSampleRate() != 24_000
                    || format.getFrameSize() != 2 || frames < 1 || frames > wav.length / 2) {
                throw unavailable();
            }
            PcmWav.Pcm pcm = PcmWav.decode(wav);
            if (pcm.samples().length != frames || !(lineage.get("audio") instanceof Map<?, ?> audio)
                    || !matchesNumber(audio.get("sampleRate"), 24_000) || !matchesNumber(audio.get("channels"), 1)
                    || !matchesNumber(audio.get("bitsPerSample"), 16)
                    || !matchesNumber(audio.get("durationMillis"), frames * 1000 / 24_000)) {
                throw unavailable();
            }
            return pcm;
        }
    }

    private static boolean matchesNumber(Object value, long expected) {
        return value instanceof Number number && number.doubleValue() == expected;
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
        // A transport write can block while authority is revoked. Do not acknowledge
        // successful completion if the authority changed during the final write.
        current.run();
    }

    private static MediaDevSpeechRuntime.SpeechRefusedException unavailable() {
        return new MediaDevSpeechRuntime.SpeechRefusedException(503, "SPEECH_OUTPUT_UNCONFIRMED",
                "the exact registered WAV could not be verified; replay the same request");
    }
}
