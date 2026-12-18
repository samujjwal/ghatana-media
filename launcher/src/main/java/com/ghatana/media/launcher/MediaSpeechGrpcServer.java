package com.ghatana.media.launcher;

import com.ghatana.media.runtime.internal.MediaWorkspaceSelectionStore;
import io.grpc.Grpc;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.TlsServerCredentials;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** Optional isolated DEV speech transport. Both services retain their own per-call authorization. */
final class MediaSpeechGrpcServer implements AutoCloseable {
    static final String PREFIX = "MEDIA_DEV_SPEECH_GRPC_";
    private final Server server;

    MediaSpeechGrpcServer(Server server) {
        this.server = server;
    }

    /** Listener state only. Provider qualification and per-call authority are checked separately. */
    boolean running() {
        return !server.isShutdown() && !server.isTerminated();
    }

    static Optional<MediaSpeechGrpcServer> compose(Map<String, String> env, MediaRuntime runtime,
            MediaDevSpeechRuntime speech, Optional<MediaWorkspaceSelectionStore> selections) {
        return compose(env, runtime, speech, null, selections);
    }

    static Optional<MediaSpeechGrpcServer> compose(Map<String, String> env, MediaRuntime runtime,
            MediaDevSpeechRuntime speech, MediaDevCaptionRuntime captions, Optional<MediaWorkspaceSelectionStore> selections) {
        if (env.keySet().stream().noneMatch(key -> key.startsWith(PREFIX))) return Optional.empty();
        if (!runtime.config().isolatedDevelopmentExecution() || speech == null || selections.isEmpty()) {
            throw new IllegalStateException("DEV speech gRPC requires isolated development, speech and workspace selection");
        }
        int port;
        try {
            port = Integer.parseInt(required(env, "PORT"));
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("Invalid DEV speech gRPC port", invalid);
        }
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid DEV speech gRPC port");
        Path roots = file(env, "TRUST_ROOTS");
        Path cert = file(env, "SERVER_CERT");
        Path key = file(env, "SERVER_KEY");
        var stt = MediaCanonicalSttGrpcBinding.create(runtime, speech, captions, env, Clock.systemUTC());
        var tts = MediaCanonicalTtsGrpcBinding.create(runtime, speech, selections.orElseThrow(), env, Clock.systemUTC());
        try {
            return Optional.of(new MediaSpeechGrpcServer(start(port, roots, cert, key,
                    List.of(stt.serviceDefinition(), tts.serviceDefinition()))));
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot start configured DEV speech gRPC transport", failure);
        }
    }

    static Server start(int port, Path roots, Path cert, Path key, List<ServerServiceDefinition> services)
            throws IOException {
        io.grpc.ServerCredentials credentials;
        try (var privateKey = CaptureGrpcClient.openPrivateKey(key);
             var chain = Files.newInputStream(cert, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            credentials = TlsServerCredentials.newBuilder().trustManager(roots.toFile())
                    .keyManager(chain, privateKey)
                    .clientAuth(TlsServerCredentials.ClientAuth.REQUIRE).build();
        }
        var builder = Grpc.newServerBuilderForPort(port, credentials).maxInboundMessageSize(1024 * 1024);
        services.forEach(builder::addService);
        return builder.build().start();
    }

    private static String required(Map<String, String> env, String name) {
        String value = env.get(PREFIX + name);
        if (value == null || value.isBlank() || !value.equals(value.strip())
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Missing or invalid " + PREFIX + name);
        }
        return value;
    }

    private static Path file(Map<String, String> env, String name) {
        Path path = Path.of(required(env, name));
        try {
            if (!path.isAbsolute() || !path.normalize().equals(path) || !path.toRealPath().equals(path)
                    || !Files.isRegularFile(path) || !Files.isReadable(path)) {
                throw new IllegalArgumentException("Invalid file for " + PREFIX + name);
            }
        } catch (IOException invalid) {
            throw new IllegalArgumentException("Invalid file for " + PREFIX + name, invalid);
        }
        return path;
    }

    @Override public void close() {
        server.shutdownNow();
        try {
            if (!server.awaitTermination(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("DEV speech gRPC transport did not stop");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("DEV speech gRPC shutdown interrupted", interrupted);
        }
    }
}
