package com.ghatana.media.provider.aws;

import java.util.Map;

/** Keeps private DEV_ONLY storage factories aligned with the launcher's selected authentication mode. */
final class PostgresqlDevRuntimeAuthentication {
    private PostgresqlDevRuntimeAuthentication() { }

    static boolean hasSingleDevelopmentMode(Map<String, String> environment) {
        boolean devIdentity = "true".equalsIgnoreCase(environment.getOrDefault("MEDIA_DEV_IDENTITY_ENABLED", "false"));
        boolean requiredOidc = "true".equalsIgnoreCase(environment.getOrDefault("MEDIA_OIDC_REQUIRED", "false"));
        return devIdentity != requiredOidc;
    }
}
