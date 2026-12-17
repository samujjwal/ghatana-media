package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Verifies runtime profile typos and disabled production composition fail closed. */
class MediaRuntimeConfigValidationTest {

    @Test
    void streamReconnectBudgetIsExplicitAndBounded() {
        Map<String, String> environment = localEnvironment();
        assertThat(MediaRuntimeConfig.fromEnvironment(environment).streamReconnectBudget()).isEqualTo(-1);
        for (int budget : new int[] {0, 1, 1000}) {
            environment.put("MEDIA_STREAM_RECONNECT_BUDGET", Integer.toString(budget));
            assertThat(MediaRuntimeConfig.fromEnvironment(environment).streamReconnectBudget()).isEqualTo(budget);
        }
        environment.put("MEDIA_STREAM_RECONNECT_BUDGET", "1001");
        assertThatThrownBy(() -> MediaRuntimeConfig.fromEnvironment(environment))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("MEDIA_STREAM_RECONNECT_BUDGET");
    }

    @Test
    void artifactServiceMaximumMatchesTheProductUploadBound() {
        long maximum = com.ghatana.media.runtime.MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES;
        MediaRuntimeConfig defaults = MediaRuntimeConfig.fromEnvironment(localEnvironment());
        assertThat(defaults.maximumArtifactBytes()).isEqualTo(maximum);

        Map<String, String> exactLimit = localEnvironment();
        exactLimit.put("MEDIA_MAX_ARTIFACT_BYTES", Long.toString(maximum));
        assertThat(MediaRuntimeConfig.fromEnvironment(exactLimit).maximumArtifactBytes()).isEqualTo(maximum);

        Map<String, String> aboveLimit = localEnvironment();
        aboveLimit.put("MEDIA_MAX_ARTIFACT_BYTES", Long.toString(maximum + 1));
        assertThatThrownBy(() -> MediaRuntimeConfig.fromEnvironment(aboveLimit))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most " + maximum);
    }

    @Test
    void stagingBudgetIsConfigurationDrivenAcrossRuntimeProfiles() {
        String configuredBudget = Long.toString(64L * 1024 * 1024);
        assertThat(MediaRuntimeConfig.fromEnvironment(localEnvironment()).renderMaxStagingBytes())
                .isEqualTo(MediaRuntimeConfig.DEFAULT_RENDER_MAX_STAGING_BYTES);

        Map<String, String> dev = localEnvironment();
        dev.put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        dev.put("MEDIA_RENDER_MAX_STAGING_BYTES", configuredBudget);

        Map<String, String> production = localEnvironment();
        production.put("MEDIA_RUNTIME_ENVIRONMENT", "production");
        production.put("MEDIA_LOCAL_STORES_ENABLED", "false");
        production.put("MEDIA_LOCAL_PROVIDER_ENABLED", "false");
        production.put("MEDIA_ARTIFACT_STORE_ID", "artifact-store");
        production.put("MEDIA_JOB_STORE_ID", "job-store");
        production.put("MEDIA_RENDER_MAX_STAGING_BYTES", configuredBudget);

        assertThat(MediaRuntimeConfig.fromEnvironment(dev).renderMaxStagingBytes())
                .isEqualTo(64L * 1024 * 1024);
        assertThat(MediaRuntimeConfig.fromEnvironment(production).renderMaxStagingBytes())
                .isEqualTo(64L * 1024 * 1024);

        Map<String, String> belowMinimum = localEnvironment();
        belowMinimum.put("MEDIA_RENDER_MAX_STAGING_BYTES",
                Long.toString(MediaRuntimeConfig.MIN_RENDER_MAX_STAGING_BYTES - 1));
        assertThatThrownBy(() -> MediaRuntimeConfig.fromEnvironment(belowMinimum))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MEDIA_RENDER_MAX_STAGING_BYTES");

        Map<String, String> aboveMaximum = localEnvironment();
        aboveMaximum.put("MEDIA_RENDER_MAX_STAGING_BYTES",
                Long.toString(MediaRuntimeConfig.MAX_RENDER_MAX_STAGING_BYTES + 1));
        assertThatThrownBy(() -> MediaRuntimeConfig.fromEnvironment(aboveMaximum))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MEDIA_RENDER_MAX_STAGING_BYTES");
    }

    @Test
    void eventPlaneDefaultsOffAndRejectsInvalidOrAmbiguousLegacyConfiguration() {
        assertThat(MediaRuntimeConfig.fromEnvironment(localEnvironment()).eventPlaneEnabled()).isFalse();

        Map<String, String> invalid = localEnvironment();
        invalid.put("MEDIA_EVENT_PLANE_ENABLED", "sometimes");
        assertThatThrownBy(() -> MediaRuntimeConfig.fromEnvironment(invalid))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MEDIA_EVENT_PLANE_ENABLED must be true or false");

        Map<String, String> ambiguousLegacy = localEnvironment();
        ambiguousLegacy.put("MEDIA_EVENT_PLANE_URL", "https://event-plane.example");
        assertThatThrownBy(() -> MediaRuntimeConfig.fromEnvironment(ambiguousLegacy))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be set explicitly when legacy Event Plane settings are present");

        ambiguousLegacy.put("MEDIA_EVENT_PLANE_ENABLED", "false");
        assertThat(MediaRuntimeConfig.fromEnvironment(ambiguousLegacy).eventPlaneEnabled()).isFalse();
    }

    @Test
    void unknownProfileCannotSilentlyDowngradeProductionPosture() {
        Map<String, String> environment = localEnvironment();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "prodution");
        assertThatThrownBy(() -> MediaRuntimeConfig.fromEnvironment(environment))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported Media Runtime profile");
    }

    @Test
    void onlyExplicitDevProfileEnablesIsolatedExecutionReadiness() {
        Map<String, String> environment = localEnvironment();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        assertThat(MediaRuntimeConfig.fromEnvironment(environment).isolatedDevelopmentExecution()).isFalse();

        environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
        assertThat(MediaRuntimeConfig.fromEnvironment(environment).isolatedDevelopmentExecution()).isTrue();

        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        assertThatThrownBy(() -> MediaRuntimeConfig.fromEnvironment(environment))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("allowed only with the dev profile");

        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "production");
        environment.put("MEDIA_LOCAL_STORES_ENABLED", "false");
        environment.put("MEDIA_LOCAL_PROVIDER_ENABLED", "false");
        environment.put("MEDIA_ARTIFACT_STORE_ID", "artifact-store");
        environment.put("MEDIA_JOB_STORE_ID", "job-store");
        assertThatThrownBy(() -> MediaRuntimeConfig.fromEnvironment(environment))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("allowed only with the dev profile");

        environment.remove("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION");
        assertThat(MediaRuntimeConfig.fromEnvironment(environment).isolatedDevelopmentExecution()).isFalse();
    }

    @Test
    void productionLikeRuntimeCannotBeDisabled() {
        Map<String, String> environment = localEnvironment();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "production");
        environment.put("MEDIA_RUNTIME_ENABLED", "false");
        environment.put("MEDIA_LOCAL_STORES_ENABLED", "false");
        environment.put("MEDIA_LOCAL_PROVIDER_ENABLED", "false");
        environment.put("MEDIA_ARTIFACT_STORE_ID", "object-store");
        environment.put("MEDIA_JOB_STORE_ID", "durable-job-store");

        assertThatThrownBy(() -> MediaRuntimeConfig.fromEnvironment(environment))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot be disabled");
    }

    private static Map<String, String> localEnvironment() {
        Map<String, String> environment = new HashMap<>();
        environment.put("MEDIA_RUNTIME_ENABLED", "true");
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "local");
        environment.put("MEDIA_LOCAL_STORES_ENABLED", "true");
        environment.put("MEDIA_LOCAL_PROVIDER_ENABLED", "true");
        return environment;
    }
}
