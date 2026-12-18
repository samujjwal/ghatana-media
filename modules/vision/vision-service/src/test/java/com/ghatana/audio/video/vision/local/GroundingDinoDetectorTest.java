package com.ghatana.audio.video.vision.local;

import com.ghatana.audio.video.vision.detection.VisionDetector;
import com.ghatana.audio.video.vision.model.DetectionOptions;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GroundingDinoDetectorTest {
    private static final String TOKEN = LocalVisionTestFixtures.FIXTURE_TOKEN;
    private final AtomicReference<String> health = new AtomicReference<>(JsonMapper.builder().build().writeValueAsString(
            java.util.Map.of("status", "UP", "groundingDino", GroundingDinoDetector.IDENTITY)));
    private final AtomicReference<String> response = new AtomicReference<>("""
            {"imageSize":{"width":100,"height":50},"results":{"detect":[
            {"label":"dog","score":0.9,"box":[0.1,0.2,0.5,0.8]}]}}
            """);
    private final AtomicReference<String> request = new AtomicReference<>();
    private final AtomicInteger calls = new AtomicInteger();

    @Test
    void bindsExactIdentitySingleQueryAndOrientedPixelCoordinates() throws Exception {
        HttpServer server = server();
        try {
            var detector = detector(server);
            assertThat(detector.isInitialized()).isTrue();
            assertThat(detector.developmentProvider().productionEligible()).isFalse();
            var found = detector.detectObjects(image(), DetectionOptions.builder().targetClasses(Set.of("dog")).build());
            assertThat(found).hasSize(1);
            assertThat(found.getFirst().getClassName()).isEqualTo("dog");
            var box = found.getFirst().getBoundingBox();
            assertThat(box.getX()).isEqualTo(10);
            assertThat(box.getY()).isEqualTo(10);
            assertThat(box.getWidth()).isEqualTo(40);
            assertThat(box.getHeight()).isCloseTo(30, org.assertj.core.data.Offset.offset(1e-9));
            assertThat(request.get()).contains("\"targetClasses\":[\"dog\"]", "\"tasks\":[\"detect\"]");
            assertThat(calls.get()).isEqualTo(1);
        } finally { server.stop(0); }
    }

    @Test
    void rejectsMismatchedIdentityOptionsAndMalformedResults() throws Exception {
        HttpServer server = server();
        try {
            var detector = detector(server);
            byte[] image = image();
            assertThatThrownBy(() -> new GroundingDinoDetector(client(server), "person"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> detector.detectObjects(image,
                    DetectionOptions.builder().targetClasses(Set.of("table")).build()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> detector.detectObjects(image,
                    DetectionOptions.builder().confidenceThreshold(0.5).build()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(calls.get()).isZero();
            health.set("{\"status\":\"UP\",\"groundingDino\":{\"qualification\":\"DEV_ONLY\"}}");
            assertThat(detector.isInitialized()).isFalse();
            assertThatThrownBy(() -> detector.detectObjects(image, DetectionOptions.builder().build()))
                    .isInstanceOf(VisionDetector.DetectionException.class);
            assertThat(calls.get()).isZero();
            health.set(JsonMapper.builder().build().writeValueAsString(
                    java.util.Map.of("status", "UP", "groundingDino", GroundingDinoDetector.IDENTITY)));
            response.set("""
                    {"imageSize":{"width":100,"height":50},"results":{"detect":[
                    {"label":"dog","score":0.9,"box":[0.5,0.2,0.1,0.8]}]}}
                    """);
            assertThatThrownBy(() -> detector.detectObjects(image, DetectionOptions.builder().build()))
                    .isInstanceOf(VisionDetector.DetectionException.class);
            response.set("{\"imageSize\":{\"width\":50,\"height\":100},\"results\":{\"detect\":[]}}");
            assertThatThrownBy(() -> detector.detectObjects(image, DetectionOptions.builder().build()))
                    .isInstanceOf(VisionDetector.DetectionException.class);
        } finally { server.stop(0); }
    }

    private LocalVisionSidecarClient client(HttpServer server) {
        return new LocalVisionSidecarClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                TOKEN, Duration.ofSeconds(3));
    }

    private GroundingDinoDetector detector(HttpServer server) {
        return new GroundingDinoDetector(client(server), "dog");
    }

    private HttpServer server() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    send(exchange, 401, "{\"error\":\"UNAUTHORIZED\"}");
                } else if (exchange.getRequestURI().getPath().equals("/v1/health")) {
                    send(exchange, 200, health.get());
                } else if (exchange.getRequestURI().getPath().equals("/v1/analyze")) {
                    calls.incrementAndGet();
                    request.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    send(exchange, 200, response.get());
                } else {
                    send(exchange, 404, "{}");
                }
            } finally { exchange.close(); }
        });
        server.start();
        return server;
    }

    private static void send(HttpExchange exchange, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static byte[] image() throws IOException {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(100, 50, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }
}
