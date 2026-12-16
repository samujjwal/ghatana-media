package com.ghatana.media.provider.aws;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class PostgresqlDevDeliveryStoreFactoryTest {
    private final PostgresqlDevDeliveryStoreFactory factory = new PostgresqlDevDeliveryStoreFactory();

    @Test
    void acceptsRequiredOidcOrExplicitDevIdentity() throws Exception {
        for (boolean devIdentity : new boolean[] {false, true}) {
            var store = factory.createDevOnly(environment(devIdentity, !devIdentity, true, "dev"));
            assertThat(store).isNotNull();
            ((AutoCloseable) store).close();
        }
    }

    @Test
    void refusesAmbiguousMissingDisabledOrNonDevConfiguration() {
        for (var env : new Map[] {
                environment(false, false, true, "dev"), environment(true, true, true, "dev"),
                environment(false, true, false, "dev"), environment(false, true, true, "prod")}) {
            assertThatIllegalArgumentException().isThrownBy(() -> factory.createDevOnly(env));
        }
    }

    private static Map<String, String> environment(boolean dev, boolean oidc, boolean enabled, String profile) {
        return Map.of("MEDIA_RUNTIME_ENVIRONMENT", profile, "MEDIA_DEV_IDENTITY_ENABLED", Boolean.toString(dev),
                "MEDIA_OIDC_REQUIRED", Boolean.toString(oidc), "MEDIA_DELIVERY_DEV_ENABLED", Boolean.toString(enabled));
    }
}
