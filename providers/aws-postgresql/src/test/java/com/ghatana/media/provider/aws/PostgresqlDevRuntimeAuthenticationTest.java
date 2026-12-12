package com.ghatana.media.provider.aws;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PostgresqlDevRuntimeAuthenticationTest {
    @Test
    void acceptsExactlyOneDevelopmentAuthModeAndParsesTrueCaseInsensitively() {
        assertThat(PostgresqlDevRuntimeAuthentication.hasSingleDevelopmentMode(Map.of())).isFalse();
        assertThat(PostgresqlDevRuntimeAuthentication.hasSingleDevelopmentMode(Map.of(
                "MEDIA_DEV_IDENTITY_ENABLED", "true", "MEDIA_OIDC_REQUIRED", "false"))).isTrue();
        assertThat(PostgresqlDevRuntimeAuthentication.hasSingleDevelopmentMode(Map.of(
                "MEDIA_DEV_IDENTITY_ENABLED", "false", "MEDIA_OIDC_REQUIRED", "true"))).isTrue();
        assertThat(PostgresqlDevRuntimeAuthentication.hasSingleDevelopmentMode(Map.of(
                "MEDIA_DEV_IDENTITY_ENABLED", "false", "MEDIA_OIDC_REQUIRED", "false"))).isFalse();
        assertThat(PostgresqlDevRuntimeAuthentication.hasSingleDevelopmentMode(Map.of(
                "MEDIA_DEV_IDENTITY_ENABLED", "true", "MEDIA_OIDC_REQUIRED", "true"))).isFalse();
        assertThat(PostgresqlDevRuntimeAuthentication.hasSingleDevelopmentMode(Map.of(
                "MEDIA_DEV_IDENTITY_ENABLED", "TrUe", "MEDIA_OIDC_REQUIRED", "false"))).isTrue();
        assertThat(PostgresqlDevRuntimeAuthentication.hasSingleDevelopmentMode(Map.of(
                "MEDIA_DEV_IDENTITY_ENABLED", "false", "MEDIA_OIDC_REQUIRED", "tRuE"))).isTrue();
    }
}
