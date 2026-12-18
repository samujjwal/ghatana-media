package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class MediaDevGroundingDinoCompositionTest {
    private static final String TOKEN = "isolated-test-sidecar-token-123456789";

    @Test
    void trackingSelectionRejectsInvalidValuesWithoutFlorence(@TempDir Path directory) {
        var runtime = MediaDevVisionTrackingHttpTest.runtime(directory);
        try {
            assertThat(MediaDevVisionRuntime.compose(runtime, Map.of(), null, MediaDevRequestLedger.inMemory(), null)).isEmpty();
            for (String invalid : new String[]{"", "TRUE", "yes"}) {
                assertThatIllegalArgumentException().isThrownBy(() -> MediaDevVisionRuntime.compose(runtime,
                        Map.of("MEDIA_DEV_GROUNDING_DINO_TRACKING", invalid), null, MediaDevRequestLedger.inMemory(), null));
            }
            assertThatIllegalArgumentException().isThrownBy(() -> MediaDevVisionRuntime.compose(runtime,
                    Map.of("MEDIA_DEV_GROUNDING_DINO_TRACKING", "true"), null, MediaDevRequestLedger.inMemory(), null));
        } finally {
            runtime.close();
        }
    }

    @Test
    void brokerRequiresAnExclusiveCompletePinnedDevBinding() {
        String image = "sha256:" + "a".repeat(64);
        var env = Map.of(MediaDevGroundingDinoComposition.BROKER_SOCKET, "/run/media/broker.sock",
                MediaDevGroundingDinoComposition.BROKER_TOKEN, "/run/media/client.token",
                MediaDevGroundingDinoComposition.BROKER_PROFILE, "dino-dev",
                MediaDevGroundingDinoComposition.BROKER_IMAGE, image,
                MediaDevGroundingDinoComposition.TARGET, "dog");
        var provider = MediaDevGroundingDinoComposition.from(env).orElseThrow();
        assertThat(provider.providerId()).isEqualTo("grounding-dino-oci-tiny-dev");
        assertThat(provider.providerVersion()).endsWith(":dino-dev:" + image);
        assertThat(provider.productionEligible()).isFalse();
        var mixed = new java.util.HashMap<>(env);
        mixed.put(MediaDevGroundingDinoComposition.URL, "http://127.0.0.1:1234");
        assertThatIllegalArgumentException().isThrownBy(() -> MediaDevGroundingDinoComposition.from(mixed));
        mixed.remove(MediaDevGroundingDinoComposition.URL);
        mixed.put(MediaDevGroundingDinoComposition.BROKER_IMAGE, "latest");
        assertThatIllegalArgumentException().isThrownBy(() -> MediaDevGroundingDinoComposition.from(mixed));
    }

    @Test
    void requiresExplicitCompleteLoopbackConfigurationAndFrozenTarget() {
        assertThat(MediaDevGroundingDinoComposition.from(Map.of())).isEmpty();
        assertThatIllegalArgumentException().isThrownBy(() -> MediaDevGroundingDinoComposition.from(
                Map.of(MediaDevGroundingDinoComposition.URL, "http://127.0.0.1:1234")));
        for (String endpoint : new String[] {"http://example.com:1234", "http://127.0.0.1:1234/path",
                "http://user@127.0.0.1:1234", "http://127.0.0.1:1234/?query"}) {
            assertThatIllegalArgumentException().isThrownBy(() -> provider(endpoint, "table"));
        }
        assertThatIllegalArgumentException().isThrownBy(() -> provider("http://127.0.0.1:1234", "person"));
        var provider = provider("http://127.0.0.1:1234", "table");
        assertThat(provider.providerId()).isEqualTo("grounding-dino-tiny-dev");
        assertThat(provider.providerVersion()).endsWith(":table");
        assertThat(provider.productionEligible()).isFalse();
    }

    private static com.ghatana.audio.video.vision.provider.CanonicalVisionMediaProcessingProvider provider(
            String endpoint, String target) {
        return MediaDevGroundingDinoComposition.from(Map.of(MediaDevGroundingDinoComposition.URL, endpoint,
                MediaDevGroundingDinoComposition.TOKEN, TOKEN, MediaDevGroundingDinoComposition.TARGET, target)).orElseThrow();
    }
}
