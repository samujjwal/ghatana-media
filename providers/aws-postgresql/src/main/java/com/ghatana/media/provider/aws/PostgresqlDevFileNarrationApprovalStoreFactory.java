package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.Store;
import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.StoreFactory;

import java.util.Locale;
import java.util.Map;

/** Explicit DEV_ONLY selection of the canonical PostgreSQL FILE narration approval ledger. */
public final class PostgresqlDevFileNarrationApprovalStoreFactory implements StoreFactory {
    @Override public String factoryId() { return "postgresql-dev-file-narration"; }

    @Override public Store createDevOnly(Map<String, String> environment) {
        String profile = environment.getOrDefault("MEDIA_RUNTIME_ENVIRONMENT",
                environment.getOrDefault("MEDIA_PROFILE", "")).trim().toLowerCase(Locale.ROOT);
        if (!"dev".equals(profile)
                || !PostgresqlDevRuntimeAuthentication.hasSingleDevelopmentMode(environment)
                || !"true".equalsIgnoreCase(environment.getOrDefault("MEDIA_RIGHTS_DEV_ENABLED", "false"))) {
            throw new IllegalArgumentException(
                    "DEV_ONLY FILE narration approval storage requires profile=dev, one development auth mode, "
                            + "and durable rights authority");
        }
        if (!environment.getOrDefault("MEDIA_POSTGRES_JDBC_URL", "").trim()
                .toLowerCase(Locale.ROOT).startsWith("jdbc:postgresql:")) {
            throw new IllegalArgumentException(
                    "DEV_ONLY FILE narration approvals require PostgreSQL append-only storage");
        }
        return new PostgresqlMediaRecorderFileNarrationApprovalStore(
                MediaAwsPostgresqlRuntimeState.acquire(environment));
    }
}
