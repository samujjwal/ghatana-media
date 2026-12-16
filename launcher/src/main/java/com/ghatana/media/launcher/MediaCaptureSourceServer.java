package com.ghatana.media.launcher;

import io.grpc.Server;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** Optional private capture service using deployment-provisioned mTLS and a pinned source index. */
final class MediaCaptureSourceServer implements AutoCloseable {
    private static final String PREFIX = "MEDIA_CAPTURE_SOURCE_";
    private final Server server;

    private MediaCaptureSourceServer(Server server) {
        this.server = server;
    }

    static Optional<MediaCaptureSourceServer> compose(Map<String, String> environment, MediaRuntime runtime,
                                                      RightsConsentResolver rights) {
        if (environment.keySet().stream().noneMatch(key -> key.startsWith(PREFIX))) return Optional.empty();
        if (rights == null) throw new IllegalStateException("Capture source requires the configured rights authority");
        int port;
        try {
            port = Integer.parseInt(required(environment, "PORT"));
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("Invalid capture source port", invalid);
        }
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid capture source port");
        Path index = file(environment, "INDEX_FILE");
        Path roots = file(environment, "TRUST_ROOTS");
        Path certificate = file(environment, "SERVER_CERT");
        Path key = file(environment, "SERVER_KEY");
        try {
            var authority = MediaCaptureSourceIndex.load(index, required(environment, "INDEX_SHA256"), runtime, rights);
            return Optional.of(new MediaCaptureSourceServer(
                    CaptureGrpcProvider.start(port, roots, certificate, key, runtime, authority)));
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot start the configured capture source", failure);
        }
    }

    private static String required(Map<String, String> environment, String name) {
        String value = environment.get(PREFIX + name);
        if (value == null || value.isBlank() || !value.equals(value.strip())
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Missing or invalid " + PREFIX + name);
        }
        return value;
    }

    private static Path file(Map<String, String> environment, String name) {
        Path path = Path.of(required(environment, name));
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
                throw new IllegalStateException("Capture source server did not stop");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Capture source shutdown interrupted", interrupted);
        }
    }
}
