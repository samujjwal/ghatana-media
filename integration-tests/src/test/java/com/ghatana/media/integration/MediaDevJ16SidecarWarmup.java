package com.ghatana.media.integration;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static com.ghatana.media.integration.MediaDevLiveFixtures.JSON;

/** Loads the isolated CPU model before an OIDC-authenticated translation request starts. */
final class MediaDevJ16SidecarWarmup {
    private MediaDevJ16SidecarWarmup() { }

    static void qwen(int port, String token) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/warmup/qwen"))
                .timeout(Duration.ofSeconds(600))
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200 || !JSON.readTree(response.body()).path("qwenLoaded").asBoolean()) {
            throw new IOException("J16 Qwen warmup failed with HTTP " + response.statusCode());
        }
    }
}
