package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaArtifactVersionLedgerContracts.VersionLedger;
import com.ghatana.media.runtime.MediaArtifactVersionLedgerContracts.VersionLedgerFactory;

import java.util.Locale;
import java.util.Map;

/** Explicit DEV_ONLY factory over the canonical PostgreSQL schema (V040); never selected by the canonical runtime. */
public final class PostgresqlDevArtifactVersionLedgerFactory implements VersionLedgerFactory {
    public static final String FACTORY_ID = "postgresql-dev-artifact-version-ledger";

    @Override public String factoryId() { return FACTORY_ID; }

    @Override public VersionLedger createDevOnly(Map<String, String> environment) {
        String profile = environment.getOrDefault("MEDIA_RUNTIME_ENVIRONMENT",
                environment.getOrDefault("MEDIA_PROFILE", "")).trim().toLowerCase(Locale.ROOT);
        if (!"dev".equals(profile)
                || !PostgresqlDevRuntimeAuthentication.hasSingleDevelopmentMode(environment)) {
            throw new IllegalArgumentException(
                    "DEV_ONLY artifact version ledger requires profile=dev and exactly one development auth mode");
        }
        return new PostgresqlMediaArtifactVersionLedger();
    }
}
