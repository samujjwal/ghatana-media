package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class MediaDevIntakeRuntimeTest {
    @Test
    void acceptsRequiredOidcOrDevIdentityButRejectsMixedAndMissingModes() {
        for (String mode : new String[] {"MEDIA_OIDC_REQUIRED", "MEDIA_DEV_IDENTITY_ENABLED"}) {
            var environment = Map.of("MEDIA_DEV_INTAKE_ENABLED", "true", "MEDIA_PROFILE", "dev", mode, "true");
            // Authentication is accepted and validation continues to the required ffprobe path.
            assertThatIllegalArgumentException().isThrownBy(() -> MediaDevIntakeRuntime.compose(environment, null, null))
                    .withMessageContaining("MEDIA_DEV_RENDER_FFPROBE");
        }
        for (var modes : new boolean[][] {{false, false}, {true, true}}) {
            var environment = Map.of("MEDIA_DEV_INTAKE_ENABLED", "true", "MEDIA_PROFILE", "dev",
                    "MEDIA_OIDC_REQUIRED", Boolean.toString(modes[0]),
                    "MEDIA_DEV_IDENTITY_ENABLED", Boolean.toString(modes[1]));
            assertThatIllegalArgumentException().isThrownBy(() -> MediaDevIntakeRuntime.compose(environment, null, null))
                    .withMessageContaining("exactly one development auth mode");
        }
    }
}
