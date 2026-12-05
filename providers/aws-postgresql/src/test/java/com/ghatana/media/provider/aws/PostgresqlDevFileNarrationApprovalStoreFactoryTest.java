package com.ghatana.media.provider.aws;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

class PostgresqlDevFileNarrationApprovalStoreFactoryTest {
    @Test
    void rejectsH2BecauseItCannotEnforceAppendOnlyApprovalStorage() {
        var environment = Map.of(
                "MEDIA_RUNTIME_ENVIRONMENT", "dev",
                "MEDIA_DEV_IDENTITY_ENABLED", "true",
                "MEDIA_RIGHTS_DEV_ENABLED", "true",
                "MEDIA_POSTGRES_JDBC_URL", "jdbc:h2:mem:media");

        assertThatThrownBy(() -> new PostgresqlDevFileNarrationApprovalStoreFactory().createDevOnly(environment))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("require PostgreSQL append-only storage");
    }
}
