package com.ghatana.media.launcher;

import java.util.Map;

/** Shared composition check for explicitly enabled DEV_ONLY runtimes. */
final class MediaDevRuntimeAuthentication {
    private MediaDevRuntimeAuthentication() { }

    /** Exactly one authenticated development mode must be selected; OIDC is validated by MediaSecurityFilter. */
    static boolean hasSingleDevelopmentMode(Map<String, String> environment) {
        boolean devIdentity = "true".equalsIgnoreCase(environment.getOrDefault("MEDIA_DEV_IDENTITY_ENABLED", "false"));
        boolean requiredOidc = "true".equalsIgnoreCase(environment.getOrDefault("MEDIA_OIDC_REQUIRED", "false"));
        return devIdentity != requiredOidc;
    }
}
