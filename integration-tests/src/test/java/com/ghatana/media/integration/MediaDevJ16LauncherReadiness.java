package com.ghatana.media.integration;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;

/** Bounded startup wait and sanitized diagnostics for the isolated J16 launcher. */
final class MediaDevJ16LauncherReadiness {
    private MediaDevJ16LauncherReadiness() { }

    static void await(Process process, int port, Path log) throws Exception {
        long deadline = System.nanoTime() + Duration.ofMinutes(5).toNanos();
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        String status = "not connected";
        while (process.isAlive() && System.nanoTime() < deadline) {
            try {
                var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health/ready"))
                        .timeout(Duration.ofSeconds(5)).GET().build();
                var response = client.send(request, HttpResponse.BodyHandlers.discarding());
                status = Integer.toString(response.statusCode());
                if (response.statusCode() == 200) return;
            } catch (IOException unavailable) {
                status = unavailable.getClass().getSimpleName();
            }
            Thread.sleep(200);
        }
        throw new AssertionError("J16 launcher did not become ready (last status " + status + ")\n" + tail(log));
    }

    static String tail(Path log) {
        if (log == null || !Files.isRegularFile(log)) return "launcher log unavailable";
        try (SeekableByteChannel channel = Files.newByteChannel(log)) {
            long start = Math.max(0, channel.size() - 16 * 1024);
            channel.position(start);
            ByteBuffer bytes = ByteBuffer.allocate(16 * 1024);
            while (bytes.hasRemaining() && channel.read(bytes) > 0) { }
            bytes.flip();
            String text = StandardCharsets.UTF_8.decode(bytes).toString();
            if (start > 0 && text.contains("\n")) text = text.substring(text.indexOf('\n') + 1);
            return text.lines().map(line -> {
                String lower = line.toLowerCase(Locale.ROOT);
                if (lower.contains("token") || lower.contains("password") || lower.contains("secret")
                        || lower.contains("authorization") || lower.contains("credential")
                        || lower.contains("java_tool_options") || lower.contains("private key")) return "[REDACTED]";
                String sanitized = line.replaceAll("\\b[A-Za-z0-9_-]{20,}\\.[A-Za-z0-9_-]{20,}\\.[A-Za-z0-9_-]{20,}\\b",
                        "[REDACTED-JWT]");
                return sanitized.substring(0, Math.min(sanitized.length(), 1000));
            }).reduce("", (left, right) -> left + right + "\n");
        } catch (IOException unavailable) {
            return "launcher log unavailable";
        }
    }
}
