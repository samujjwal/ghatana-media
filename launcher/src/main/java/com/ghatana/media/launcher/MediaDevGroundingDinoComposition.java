package com.ghatana.media.launcher;

import com.ghatana.audio.video.vision.local.GroundingDinoDetector;
import com.ghatana.audio.video.vision.local.LocalVisionSidecarClient;
import com.ghatana.audio.video.vision.provider.CanonicalVisionMediaProcessingProvider;
import com.ghatana.audio.video.vision.video.MediaOciBrokerClient;

import java.net.URI;
import java.time.Duration;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/** Explicit DEV-only binding for the frozen single-class detector. */
final class MediaDevGroundingDinoComposition {
    static final String URL = "MEDIA_DEV_GROUNDING_DINO_URL";
    static final String TOKEN = "MEDIA_DEV_GROUNDING_DINO_TOKEN";
    static final String TARGET = "MEDIA_DEV_GROUNDING_DINO_TARGET_CLASS";
    static final String BROKER_SOCKET = "MEDIA_DEV_GROUNDING_DINO_BROKER_SOCKET";
    static final String BROKER_TOKEN = "MEDIA_DEV_GROUNDING_DINO_BROKER_TOKEN_FILE";
    static final String BROKER_PROFILE = "MEDIA_DEV_GROUNDING_DINO_BROKER_PROFILE";
    static final String BROKER_IMAGE = "MEDIA_DEV_GROUNDING_DINO_BROKER_IMAGE";

    private MediaDevGroundingDinoComposition() { }

    static Optional<CanonicalVisionMediaProcessingProvider> from(Map<String, String> environment) {
        return detectorFrom(environment).map(GroundingDinoDetector::developmentProvider);
    }

    static Optional<GroundingDinoDetector> detectorFrom(Map<String, String> environment) {
        String url = environment.getOrDefault(URL, "");
        String token = environment.getOrDefault(TOKEN, "");
        String target = environment.getOrDefault(TARGET, "");
        String socket = environment.getOrDefault(BROKER_SOCKET, "");
        String tokenFile = environment.getOrDefault(BROKER_TOKEN, "");
        String profile = environment.getOrDefault(BROKER_PROFILE, "");
        String image = environment.getOrDefault(BROKER_IMAGE, "");
        if (!socket.isEmpty() || !tokenFile.isEmpty() || !profile.isEmpty() || !image.isEmpty()) {
            if (!url.isEmpty() || !token.isEmpty() || target.isBlank() || socket.isBlank() || tokenFile.isBlank()
                    || !socket.equals(socket.strip()) || !tokenFile.equals(tokenFile.strip())
                    || !Path.of(socket).isAbsolute() || !Path.of(tokenFile).isAbsolute()) {
                throw new IllegalArgumentException("Complete exclusive Grounding DINO DEV broker configuration is required");
            }
            return Optional.of(new GroundingDinoDetector(new MediaOciBrokerClient(Path.of(socket), Path.of(tokenFile)),
                    profile, image, target));
        }
        if (url.isEmpty() && token.isEmpty() && target.isEmpty()) return Optional.empty();
        if (url.isBlank() || token.isBlank() || target.isBlank()
                || !url.equals(url.strip()) || !token.equals(token.strip()) || !target.equals(target.strip())) {
            throw new IllegalArgumentException("Complete Grounding DINO DEV sidecar configuration is required");
        }
        URI endpoint = URI.create(url);
        if (endpoint.getRawUserInfo() != null || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null
                || endpoint.getRawPath() != null && !endpoint.getRawPath().isEmpty() && !endpoint.getRawPath().equals("/")) {
            throw new IllegalArgumentException("Grounding DINO DEV endpoint must be a loopback origin");
        }
        var client = new LocalVisionSidecarClient(endpoint, token, Duration.ofMinutes(5));
        return Optional.of(new GroundingDinoDetector(client, target));
    }
}
