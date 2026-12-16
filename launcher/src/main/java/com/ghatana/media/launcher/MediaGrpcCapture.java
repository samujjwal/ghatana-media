package com.ghatana.media.launcher;

import com.ghatana.audio.streaming.GrpcAudioSourceCapture;
import com.ghatana.video.streaming.GrpcVideoSourceCapture;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/** One deployment-selected mTLS peer. These pins restrict routing, never establish a source grant. */
final class MediaGrpcCapture implements AutoCloseable {
    private static final String PREFIX = "MEDIA_CAPTURE_GRPC_";
    private final CaptureGrpcClient client;
    private final Source audio;
    private final Source video;

    private record Source(String ref, String version, String clock) {
        static Source read(Map<String, String> env, String kind) {
            if (env.keySet().stream().noneMatch(key -> key.startsWith(PREFIX + kind))) return null;
            return new Source(required(env, kind + "SOURCE_REF"), required(env, kind + "SOURCE_VERSION"),
                    required(env, kind + "CLOCK_EPOCH"));
        }
    }

    private MediaGrpcCapture(CaptureGrpcClient client, Source audio, Source video) {
        this.client = client;
        this.audio = audio;
        this.video = video;
    }

    static Optional<MediaGrpcCapture> compose(Map<String, String> env) {
        if (env.keySet().stream().noneMatch(key -> key.startsWith(PREFIX))) return Optional.empty();
        Source audio = Source.read(env, "AUDIO_");
        Source video = Source.read(env, "VIDEO_");
        if (audio == null && video == null) throw new IllegalArgumentException("Missing capture source pins");
        String host = required(env, "HOST");
        int port = Integer.parseInt(required(env, "PORT"));
        long millis = Long.parseLong(env.getOrDefault(PREFIX + "TIMEOUT_MS", "5000"));
        if (port < 1 || port > 65535 || millis < 1 || millis > 30000 || host.contains("/") || host.contains("@")) {
            throw new IllegalArgumentException("Invalid capture endpoint or deadline");
        }
        try {
            var client = CaptureGrpcClient.connect(host, port, pem(env, "TRUST_ROOTS"), pem(env, "CLIENT_CERT"),
                    pem(env, "CLIENT_KEY"), Duration.ofMillis(millis));
            return Optional.of(new MediaGrpcCapture(client, audio, video));
        } catch (IOException invalid) {
            throw new IllegalStateException("Failed to initialize capture mTLS credentials", invalid);
        }
    }

    private static String required(Map<String, String> env, String key) {
        String value = env.get(PREFIX + key);
        if (value == null || value.isBlank() || !value.equals(value.strip())
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Missing or invalid " + PREFIX + key);
        }
        return value;
    }

    private static Path pem(Map<String, String> env, String key) {
        Path path = Path.of(required(env, key));
        if (!path.isAbsolute() || !Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new IllegalArgumentException("Expected readable absolute PEM path for " + PREFIX + key);
        }
        return path;
    }

    private static String version(MediaRuntime runtime, Source source, String tenant, String principal, String id) {
        if (source == null) throw new IllegalStateException("Capture modality not configured");
        var session = runtime.stream(tenant, principal, id)
                .orElseThrow(() -> new SecurityException("Capture session unavailable"));
        if (!source.ref().equals(session.sourceRef()) || !source.clock().equals(session.clockDomainRef())
                || session.sourceVersion() != null && !source.version().equals(session.sourceVersion())) {
            throw new SecurityException("Capture source does not match the canonical session");
        }
        return source.version();
    }

    GrpcAudioSourceCapture.Result audio(MediaRuntime runtime, String tenant, String principal, String id, String token) {
        return client.captureAudio(runtime, tenant, principal, id, token, version(runtime, audio, tenant, principal, id));
    }

    GrpcVideoSourceCapture.Result video(MediaRuntime runtime, String tenant, String principal, String id, String token) {
        return client.captureVideo(runtime, tenant, principal, id, token, version(runtime, video, tenant, principal, id));
    }

    @Override public void close() { client.close(); }
}
