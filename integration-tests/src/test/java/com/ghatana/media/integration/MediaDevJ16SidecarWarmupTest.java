package com.ghatana.media.integration;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("integration")
class MediaDevJ16SidecarWarmupTest {
    @Test
    void startupDiagnosticsAreBoundedAndRedactCredentials(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("launcher.log");
        Files.writeString(log, "old line\n".repeat(4000)
                + "Picked up JAVA_TOOL_OPTIONS: -Dpassword=private-value\n"
                + "Authorization: Bearer private-value\n"
                + "startup failed\n");
        String tail = MediaDevJ16LauncherReadiness.tail(log);
        assertThat(tail).contains("startup failed", "[REDACTED]").doesNotContain("private-value", "old line\n".repeat(4000));
        assertThat(tail.length()).isLessThan(17 * 1024);
    }

    @Test
    void warmupUsesFixedAuthenticatedEmptyRequestAndRequiresLoadedConfirmation() throws Exception {
        AtomicReference<String> observed = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/warmup/qwen", exchange -> {
            observed.set(exchange.getRequestMethod() + " " + exchange.getRequestURI()
                    + " " + exchange.getRequestHeaders().getFirst("Authorization")
                    + " " + exchange.getRequestBody().readAllBytes().length);
            byte[] body = "{\"qwenLoaded\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        try {
            MediaDevJ16SidecarWarmup.qwen(server.getAddress().getPort(), "test-only-token");
            assertThat(observed.get()).isEqualTo("POST /v1/warmup/qwen Bearer test-only-token 0");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void unconfirmedWarmupDoesNotProceed() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/warmup/qwen", exchange -> {
            byte[] body = "{\"qwenLoaded\":false}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        try {
            assertThatThrownBy(() -> MediaDevJ16SidecarWarmup.qwen(server.getAddress().getPort(), "test-only-token"))
                    .isInstanceOf(IOException.class);
        } finally {
            server.stop(0);
        }
    }
}
