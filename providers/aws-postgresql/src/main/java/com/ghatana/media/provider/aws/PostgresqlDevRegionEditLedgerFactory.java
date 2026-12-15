package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaRegionEditLedgerContracts.RegionEditLedger;
import com.ghatana.media.runtime.MediaRegionEditLedgerContracts.RegionEditLedgerFactory;

import java.util.Locale;
import java.util.Map;

/** Explicit DEV_ONLY factory over the canonical PostgreSQL schema (V042); never selected by the canonical runtime. */
public final class PostgresqlDevRegionEditLedgerFactory implements RegionEditLedgerFactory {
    public static final String FACTORY_ID = "postgresql-dev-region-edit-ledger";

    @Override public String factoryId() { return FACTORY_ID; }

    @Override public RegionEditLedger createDevOnly(Map<String, String> environment) {
        String profile = environment.getOrDefault("MEDIA_RUNTIME_ENVIRONMENT",
                environment.getOrDefault("MEDIA_PROFILE", "")).trim().toLowerCase(Locale.ROOT);
        if (!"dev".equals(profile)
                || !PostgresqlDevRuntimeAuthentication.hasSingleDevelopmentMode(environment)) {
            throw new IllegalArgumentException(
                    "DEV_ONLY region edit ledger requires profile=dev and exactly one development authentication mode");
        }
        return new PostgresqlMediaRegionEditLedger();
    }
}
