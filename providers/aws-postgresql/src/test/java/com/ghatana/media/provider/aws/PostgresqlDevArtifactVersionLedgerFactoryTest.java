package com.ghatana.media.provider.aws;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class PostgresqlDevArtifactVersionLedgerFactoryTest {
    private final PostgresqlDevArtifactVersionLedgerFactory factory = new PostgresqlDevArtifactVersionLedgerFactory();

    @Test
    void createsDevOnlyLedgerWithOidcWithoutEnablingSyntheticHmacIdentity() {
        assertThat(factory.createDevOnly(Map.of(
                "MEDIA_RUNTIME_ENVIRONMENT", "dev",
                "MEDIA_DEV_IDENTITY_ENABLED", "false",
                "MEDIA_OIDC_REQUIRED", "true"))).isNotNull();
    }

    @Test
    void continuesToCreateDevOnlyLedgerWithSyntheticDevelopmentIdentity() {
        assertThat(factory.createDevOnly(Map.of(
                "MEDIA_PROFILE", "dev",
                "MEDIA_DEV_IDENTITY_ENABLED", "true",
                "MEDIA_OIDC_REQUIRED", "false"))).isNotNull();
    }

    @Test
    void refusesNeitherOrBothDevelopmentAuthenticationModes() {
        assertThatIllegalArgumentException().isThrownBy(() -> factory.createDevOnly(Map.of(
                "MEDIA_RUNTIME_ENVIRONMENT", "dev",
                "MEDIA_DEV_IDENTITY_ENABLED", "false",
                "MEDIA_OIDC_REQUIRED", "false")));
        assertThatIllegalArgumentException().isThrownBy(() -> factory.createDevOnly(Map.of(
                "MEDIA_RUNTIME_ENVIRONMENT", "dev",
                "MEDIA_DEV_IDENTITY_ENABLED", "true",
                "MEDIA_OIDC_REQUIRED", "true")));
    }

    @Test
    void refusesLedgerOutsideTheDevProfileEvenWithOidc() {
        assertThatIllegalArgumentException().isThrownBy(() -> factory.createDevOnly(Map.of(
                "MEDIA_RUNTIME_ENVIRONMENT", "prod",
                "MEDIA_DEV_IDENTITY_ENABLED", "false",
                "MEDIA_OIDC_REQUIRED", "true")));
    }
}
