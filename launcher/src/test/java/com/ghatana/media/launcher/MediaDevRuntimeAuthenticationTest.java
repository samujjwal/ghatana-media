package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MediaDevRuntimeAuthenticationTest {
    @Test
    void acceptsExactlyOneDevelopmentAuthModeAndParsesTrueCaseInsensitively() {
        assertThat(MediaDevRuntimeAuthentication.hasSingleDevelopmentMode(Map.of())).isFalse();
        assertThat(MediaDevRuntimeAuthentication.hasSingleDevelopmentMode(Map.of(
                "MEDIA_DEV_IDENTITY_ENABLED", "true", "MEDIA_OIDC_REQUIRED", "false"))).isTrue();
        assertThat(MediaDevRuntimeAuthentication.hasSingleDevelopmentMode(Map.of(
                "MEDIA_DEV_IDENTITY_ENABLED", "false", "MEDIA_OIDC_REQUIRED", "true"))).isTrue();
        assertThat(MediaDevRuntimeAuthentication.hasSingleDevelopmentMode(Map.of(
                "MEDIA_DEV_IDENTITY_ENABLED", "false", "MEDIA_OIDC_REQUIRED", "false"))).isFalse();
        assertThat(MediaDevRuntimeAuthentication.hasSingleDevelopmentMode(Map.of(
                "MEDIA_DEV_IDENTITY_ENABLED", "true", "MEDIA_OIDC_REQUIRED", "true"))).isFalse();
        assertThat(MediaDevRuntimeAuthentication.hasSingleDevelopmentMode(Map.of(
                "MEDIA_DEV_IDENTITY_ENABLED", "TrUe", "MEDIA_OIDC_REQUIRED", "false"))).isTrue();
        assertThat(MediaDevRuntimeAuthentication.hasSingleDevelopmentMode(Map.of(
                "MEDIA_DEV_IDENTITY_ENABLED", "false", "MEDIA_OIDC_REQUIRED", "tRuE"))).isTrue();
    }
}
