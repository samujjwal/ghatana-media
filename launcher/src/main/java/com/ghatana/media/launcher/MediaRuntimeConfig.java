package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaDeploymentProfiles;
import com.ghatana.media.runtime.MediaRuntimeContracts;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

/**
 * Typed standalone Media Runtime configuration.
 *
 * @doc.type record
 * @doc.purpose Represent Media Runtime Config values
 * @doc.layer product
 * @doc.pattern Configuration
 */
public record MediaRuntimeConfig(
        boolean runtimeEnabled,
        String profile,
        int httpPort,
        int maximumBodyBytes,
        int maximumChunkBytes,
        long maximumArtifactBytes,
        Duration jobTimeout,
        int maximumConcurrentJobs,
        String artifactStoreId,
        String jobStoreId,
        boolean localStoresEnabled,
        boolean localProviderEnabled,
        Path localStorageRoot,
        int maximumConcurrentJobsPerTenant,
        int devRenderMaxConcurrent,
        int devRenderMaxConcurrentPerTenant,
        boolean eventPlaneEnabled,
        boolean isolatedDevelopmentExecution,
        Duration creativeOperationLeaseDuration,
        long renderMaxStagingBytes,
        int streamReconnectBudget) {

    /** Default global bound on concurrently executing DEV_ONLY render and creative-output operations. */
    public static final int DEFAULT_DEV_RENDER_MAX_CONCURRENT = 4;
    /** Default per-tenant bound on the same lane. */
    public static final int DEFAULT_DEV_RENDER_MAX_CONCURRENT_PER_TENANT = 2;
    /** Minimum canonical creative lease covers the renderer's bounded encode, probe and output registration window. */
    public static final Duration MIN_CREATIVE_OPERATION_LEASE_DURATION = Duration.ofMinutes(7);
    public static final Duration DEFAULT_CREATIVE_OPERATION_LEASE_DURATION = Duration.ofMinutes(10);
    public static final long MIN_RENDER_MAX_STAGING_BYTES = 16L * 1024 * 1024;
    public static final long DEFAULT_RENDER_MAX_STAGING_BYTES = 1024L * 1024 * 1024;
    public static final long MAX_RENDER_MAX_STAGING_BYTES = 2L * 1024 * 1024 * 1024;

    public MediaRuntimeConfig {
        if (streamReconnectBudget < -1 || streamReconnectBudget > 1000) {
            throw new IllegalArgumentException("MEDIA_STREAM_RECONNECT_BUDGET must be between 0 and 1000, or -1 when disabled");
        }
        profile = required(profile, "profile").toLowerCase(java.util.Locale.ROOT);
        if (!MediaDeploymentProfiles.isSupported(profile)) {
            throw new IllegalArgumentException(
                    "Unsupported Media Runtime profile '" + profile + "'; supported profiles: "
                            + MediaDeploymentProfiles.supportedProfiles());
        }
        artifactStoreId = canonicalOptional(artifactStoreId);
        jobStoreId = canonicalOptional(jobStoreId);
        localStorageRoot = java.util.Objects.requireNonNull(localStorageRoot, "localStorageRoot")
                .toAbsolutePath().normalize();
        if (httpPort < 1 || httpPort > 65_535) throw new IllegalArgumentException("MEDIA_HTTP_PORT must be between 1 and 65535");
        if (maximumBodyBytes < 1 || maximumBodyBytes > 32 * 1024 * 1024) {
            throw new IllegalArgumentException("MEDIA_MAX_BODY_BYTES must be between 1 and 33554432");
        }
        if (maximumChunkBytes < 1 || maximumChunkBytes > maximumBodyBytes) {
            throw new IllegalArgumentException("MEDIA_MAX_CHUNK_BYTES must be positive and not exceed MEDIA_MAX_BODY_BYTES");
        }
        if (maximumArtifactBytes < maximumChunkBytes
                || maximumArtifactBytes > MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES) {
            throw new IllegalArgumentException(
                    "MEDIA_MAX_ARTIFACT_BYTES must be at least MEDIA_MAX_CHUNK_BYTES and at most "
                            + MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES);
        }
        if (jobTimeout == null || jobTimeout.isZero() || jobTimeout.isNegative()
                || jobTimeout.compareTo(Duration.ofHours(24)) > 0) {
            throw new IllegalArgumentException("MEDIA_JOB_TIMEOUT_MS must be between 1 and 86400000");
        }
        if (creativeOperationLeaseDuration == null
                || creativeOperationLeaseDuration.compareTo(MIN_CREATIVE_OPERATION_LEASE_DURATION) < 0
                || creativeOperationLeaseDuration.compareTo(Duration.ofHours(1)) > 0) {
            throw new IllegalArgumentException("MEDIA_CREATIVE_OPERATION_LEASE_MS must be between 420000 and 3600000");
        }
        if (renderMaxStagingBytes < MIN_RENDER_MAX_STAGING_BYTES
                || renderMaxStagingBytes > MAX_RENDER_MAX_STAGING_BYTES) {
            throw new IllegalArgumentException("MEDIA_RENDER_MAX_STAGING_BYTES must be between "
                    + MIN_RENDER_MAX_STAGING_BYTES + " and " + MAX_RENDER_MAX_STAGING_BYTES);
        }
        if (maximumConcurrentJobs < 1 || maximumConcurrentJobs > 10_000) {
            throw new IllegalArgumentException("MEDIA_MAX_CONCURRENT_JOBS must be between 1 and 10000");
        }
        if (maximumConcurrentJobsPerTenant < 0 || maximumConcurrentJobsPerTenant > maximumConcurrentJobs) {
            throw new IllegalArgumentException(
                    "MEDIA_MAX_CONCURRENT_JOBS_PER_TENANT must be 0 (unbounded) or at most MEDIA_MAX_CONCURRENT_JOBS");
        }
        if (devRenderMaxConcurrent < 1 || devRenderMaxConcurrent > 64) {
            throw new IllegalArgumentException("MEDIA_DEV_RENDER_MAX_CONCURRENT must be between 1 and 64");
        }
        if (devRenderMaxConcurrentPerTenant < 0 || devRenderMaxConcurrentPerTenant > devRenderMaxConcurrent) {
            throw new IllegalArgumentException(
                    "MEDIA_DEV_RENDER_MAX_CONCURRENT_PER_TENANT must be 0 (unbounded) or at most "
                            + "MEDIA_DEV_RENDER_MAX_CONCURRENT");
        }
        boolean productionLike = productionLike(profile);
        if (productionLike && !runtimeEnabled) {
            throw new IllegalArgumentException("Production-like Media Runtime cannot be disabled");
        }
        if (isolatedDevelopmentExecution && (!"dev".equals(profile) || productionLike)) {
            throw new IllegalArgumentException(
                    "MEDIA_ISOLATED_DEVELOPMENT_EXECUTION is allowed only with the dev profile");
        }
        if (productionLike && (localStoresEnabled || localProviderEnabled)) {
            throw new IllegalArgumentException("Production-like Media Runtime cannot use local stores or provider");
        }
        if (productionLike && (artifactStoreId.isBlank() || jobStoreId.isBlank())) {
            throw new IllegalArgumentException(
                    "MEDIA_ARTIFACT_STORE_ID and MEDIA_JOB_STORE_ID are required for production-like profiles");
        }
    }

    /** Compatibility constructor for configurations without an explicit stream lease policy. */
    public MediaRuntimeConfig(
            boolean runtimeEnabled, String profile, int httpPort, int maximumBodyBytes,
            int maximumChunkBytes, long maximumArtifactBytes, Duration jobTimeout,
            int maximumConcurrentJobs, String artifactStoreId, String jobStoreId,
            boolean localStoresEnabled, boolean localProviderEnabled, Path localStorageRoot,
            int maximumConcurrentJobsPerTenant, int devRenderMaxConcurrent,
            int devRenderMaxConcurrentPerTenant, boolean eventPlaneEnabled,
            boolean isolatedDevelopmentExecution, Duration creativeOperationLeaseDuration,
            long renderMaxStagingBytes) {
        this(runtimeEnabled, profile, httpPort, maximumBodyBytes, maximumChunkBytes, maximumArtifactBytes,
                jobTimeout, maximumConcurrentJobs, artifactStoreId, jobStoreId, localStoresEnabled,
                localProviderEnabled, localStorageRoot, maximumConcurrentJobsPerTenant, devRenderMaxConcurrent,
                devRenderMaxConcurrentPerTenant, eventPlaneEnabled, isolatedDevelopmentExecution,
                creativeOperationLeaseDuration, renderMaxStagingBytes, -1);
    }

    /** Compatibility constructor preserving the prior canonical configuration shape. */
    public MediaRuntimeConfig(
            boolean runtimeEnabled, String profile, int httpPort, int maximumBodyBytes,
            int maximumChunkBytes, long maximumArtifactBytes, Duration jobTimeout,
            int maximumConcurrentJobs, String artifactStoreId, String jobStoreId,
            boolean localStoresEnabled, boolean localProviderEnabled, Path localStorageRoot,
            int maximumConcurrentJobsPerTenant, int devRenderMaxConcurrent,
            int devRenderMaxConcurrentPerTenant, boolean eventPlaneEnabled,
            boolean isolatedDevelopmentExecution, Duration creativeOperationLeaseDuration) {
        this(runtimeEnabled, profile, httpPort, maximumBodyBytes, maximumChunkBytes, maximumArtifactBytes,
                jobTimeout, maximumConcurrentJobs, artifactStoreId, jobStoreId, localStoresEnabled,
                localProviderEnabled, localStorageRoot, maximumConcurrentJobsPerTenant, devRenderMaxConcurrent,
                devRenderMaxConcurrentPerTenant, eventPlaneEnabled, isolatedDevelopmentExecution,
                creativeOperationLeaseDuration, DEFAULT_RENDER_MAX_STAGING_BYTES);
    }

    /** Compatibility constructor preserving the prior canonical configuration shape. */
    public MediaRuntimeConfig(
            boolean runtimeEnabled, String profile, int httpPort, int maximumBodyBytes,
            int maximumChunkBytes, long maximumArtifactBytes, Duration jobTimeout,
            int maximumConcurrentJobs, String artifactStoreId, String jobStoreId,
            boolean localStoresEnabled, boolean localProviderEnabled, Path localStorageRoot,
            int maximumConcurrentJobsPerTenant, int devRenderMaxConcurrent,
            int devRenderMaxConcurrentPerTenant, boolean eventPlaneEnabled,
            boolean isolatedDevelopmentExecution) {
        this(runtimeEnabled, profile, httpPort, maximumBodyBytes, maximumChunkBytes, maximumArtifactBytes,
                jobTimeout, maximumConcurrentJobs, artifactStoreId, jobStoreId, localStoresEnabled,
                localProviderEnabled, localStorageRoot, maximumConcurrentJobsPerTenant, devRenderMaxConcurrent,
                devRenderMaxConcurrentPerTenant, eventPlaneEnabled, isolatedDevelopmentExecution,
                DEFAULT_CREATIVE_OPERATION_LEASE_DURATION);
    }

    /** Compatibility constructor for callers that predate explicit isolated development execution. */
    public MediaRuntimeConfig(
            boolean runtimeEnabled, String profile, int httpPort, int maximumBodyBytes,
            int maximumChunkBytes, long maximumArtifactBytes, Duration jobTimeout,
            int maximumConcurrentJobs, String artifactStoreId, String jobStoreId,
            boolean localStoresEnabled, boolean localProviderEnabled, Path localStorageRoot,
            int maximumConcurrentJobsPerTenant, int devRenderMaxConcurrent,
            int devRenderMaxConcurrentPerTenant, boolean eventPlaneEnabled) {
        this(runtimeEnabled, profile, httpPort, maximumBodyBytes, maximumChunkBytes,
                maximumArtifactBytes, jobTimeout, maximumConcurrentJobs, artifactStoreId,
                jobStoreId, localStoresEnabled, localProviderEnabled, localStorageRoot,
                maximumConcurrentJobsPerTenant, devRenderMaxConcurrent,
                devRenderMaxConcurrentPerTenant, eventPlaneEnabled, false);
    }

    /** Compatibility constructor for callers that predate optional Event Plane configuration. */
    public MediaRuntimeConfig(
            boolean runtimeEnabled, String profile, int httpPort, int maximumBodyBytes,
            int maximumChunkBytes, long maximumArtifactBytes, Duration jobTimeout,
            int maximumConcurrentJobs, String artifactStoreId, String jobStoreId,
            boolean localStoresEnabled, boolean localProviderEnabled, Path localStorageRoot,
            int maximumConcurrentJobsPerTenant, int devRenderMaxConcurrent,
            int devRenderMaxConcurrentPerTenant) {
        this(runtimeEnabled, profile, httpPort, maximumBodyBytes, maximumChunkBytes,
                maximumArtifactBytes, jobTimeout, maximumConcurrentJobs, artifactStoreId,
                jobStoreId, localStoresEnabled, localProviderEnabled, localStorageRoot,
                maximumConcurrentJobsPerTenant, devRenderMaxConcurrent,
                devRenderMaxConcurrentPerTenant, false);
    }

    /** Compatibility constructor for callers that predate the DEV_ONLY render admission bounds. */
    public MediaRuntimeConfig(
            boolean runtimeEnabled, String profile, int httpPort, int maximumBodyBytes,
            int maximumChunkBytes, long maximumArtifactBytes, Duration jobTimeout,
            int maximumConcurrentJobs, String artifactStoreId, String jobStoreId,
            boolean localStoresEnabled, boolean localProviderEnabled, Path localStorageRoot,
            int maximumConcurrentJobsPerTenant) {
        this(runtimeEnabled, profile, httpPort, maximumBodyBytes, maximumChunkBytes,
                maximumArtifactBytes, jobTimeout, maximumConcurrentJobs, artifactStoreId,
                jobStoreId, localStoresEnabled, localProviderEnabled, localStorageRoot,
                maximumConcurrentJobsPerTenant, DEFAULT_DEV_RENDER_MAX_CONCURRENT,
                DEFAULT_DEV_RENDER_MAX_CONCURRENT_PER_TENANT);
    }

    /** Compatibility constructor for callers that predate the per-tenant fairness bound. */
    public MediaRuntimeConfig(
            boolean runtimeEnabled, String profile, int httpPort, int maximumBodyBytes,
            int maximumChunkBytes, long maximumArtifactBytes, Duration jobTimeout,
            int maximumConcurrentJobs, String artifactStoreId, String jobStoreId,
            boolean localStoresEnabled, boolean localProviderEnabled, Path localStorageRoot) {
        this(runtimeEnabled, profile, httpPort, maximumBodyBytes, maximumChunkBytes,
                maximumArtifactBytes, jobTimeout, maximumConcurrentJobs, artifactStoreId,
                jobStoreId, localStoresEnabled, localProviderEnabled, localStorageRoot, 0,
                DEFAULT_DEV_RENDER_MAX_CONCURRENT, DEFAULT_DEV_RENDER_MAX_CONCURRENT_PER_TENANT);
    }

    public static MediaRuntimeConfig fromEnvironment(Map<String, String> environment) {
        java.util.Objects.requireNonNull(environment, "environment");
        return new MediaRuntimeConfig(
                bool(environment, "MEDIA_RUNTIME_ENABLED", false),
                environment.getOrDefault("MEDIA_RUNTIME_ENVIRONMENT", environment.getOrDefault("MEDIA_PROFILE", "local")),
                integer(environment, "MEDIA_HTTP_PORT", 8093),
                integer(environment, "MEDIA_MAX_BODY_BYTES", 8 * 1024 * 1024),
                integer(environment, "MEDIA_MAX_CHUNK_BYTES", 4 * 1024 * 1024),
                longValue(environment, "MEDIA_MAX_ARTIFACT_BYTES", MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES),
                Duration.ofMillis(longValue(environment, "MEDIA_JOB_TIMEOUT_MS", 900_000L)),
                integer(environment, "MEDIA_MAX_CONCURRENT_JOBS", 64),
                environment.getOrDefault("MEDIA_ARTIFACT_STORE_ID", ""),
                environment.getOrDefault("MEDIA_JOB_STORE_ID", ""),
                bool(environment, "MEDIA_LOCAL_STORES_ENABLED", false),
                bool(environment, "MEDIA_LOCAL_PROVIDER_ENABLED", false),
                Path.of(environment.getOrDefault("MEDIA_LOCAL_STORAGE_ROOT", "build/media-runtime-local")),
                integer(environment, "MEDIA_MAX_CONCURRENT_JOBS_PER_TENANT", 0),
                integer(environment, "MEDIA_DEV_RENDER_MAX_CONCURRENT", DEFAULT_DEV_RENDER_MAX_CONCURRENT),
                integer(environment, "MEDIA_DEV_RENDER_MAX_CONCURRENT_PER_TENANT",
                        DEFAULT_DEV_RENDER_MAX_CONCURRENT_PER_TENANT),
                eventPlaneEnabled(environment),
                bool(environment, "MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", false),
                Duration.ofMillis(longValue(environment, "MEDIA_CREATIVE_OPERATION_LEASE_MS",
                        DEFAULT_CREATIVE_OPERATION_LEASE_DURATION.toMillis())),
                longValue(environment, "MEDIA_RENDER_MAX_STAGING_BYTES", DEFAULT_RENDER_MAX_STAGING_BYTES),
                integer(environment, "MEDIA_STREAM_RECONNECT_BUDGET", -1));
    }

    static boolean eventPlaneEnabled(Map<String, String> environment) {
        String configured = environment.get("MEDIA_EVENT_PLANE_ENABLED");
        if (configured != null && configured.isBlank()) {
            throw new IllegalArgumentException("MEDIA_EVENT_PLANE_ENABLED must be true or false");
        }
        boolean explicit = configured != null && !configured.isBlank();
        boolean legacySettingsPresent = java.util.List.of(
                        "MEDIA_EVENT_PLANE_URL", "MEDIA_EVENT_PLANE_STREAM_ID",
                        "MEDIA_EVENT_PLANE_TOKEN_REFERENCE", "MEDIA_EVENT_PLANE_TOKEN",
                        "MEDIA_EVENT_PLANE_READ_TOKEN_REFERENCE", "MEDIA_EVENT_PLANE_READ_TOKEN")
                .stream().anyMatch(key -> {
                    String value = environment.get(key);
                    return value != null && !value.isBlank();
                });
        if (!explicit && legacySettingsPresent) {
            throw new IllegalArgumentException(
                    "MEDIA_EVENT_PLANE_ENABLED must be set explicitly when legacy Event Plane settings are present");
        }
        return bool(environment, "MEDIA_EVENT_PLANE_ENABLED", false);
    }

    public boolean productionLike() {
        return MediaDeploymentProfiles.productionLike(profile);
    }

    /**
     * True only for the explicitly selected isolated development profile. This profile may serve
     * core execution while a protected consumer capability is unavailable; it never weakens the
     * requirements applied to production-like or other profiles.
     */
    public boolean isolatedDevelopmentExecution() {
        return isolatedDevelopmentExecution && "dev".equals(profile) && !productionLike();
    }

    private static boolean productionLike(String profile) {
        return MediaDeploymentProfiles.productionLike(profile);
    }

    private static boolean bool(Map<String, String> environment, String key, boolean fallback) {
        String value = environment.get(key);
        if (value == null || value.isBlank()) return fallback;
        if ("true".equalsIgnoreCase(value)) return true;
        if ("false".equalsIgnoreCase(value)) return false;
        throw new IllegalArgumentException(key + " must be true or false");
    }
    private static int integer(Map<String, String> environment, String key, int fallback) {
        long value = longValue(environment, key, fallback);
        if (value > Integer.MAX_VALUE || value < Integer.MIN_VALUE) {
            throw new IllegalArgumentException(key + " exceeds integer range");
        }
        return (int) value;
    }
    private static long longValue(Map<String, String> environment, String key, long fallback) {
        try { return Long.parseLong(environment.getOrDefault(key, Long.toString(fallback)).trim()); }
        catch (NumberFormatException failure) { throw new IllegalArgumentException(key + " must be an integer", failure); }
    }
    private static String canonicalOptional(String value) {
        return value == null ? "" : value.trim().toLowerCase(java.util.Locale.ROOT);
    }
    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        return value.trim();
    }
}
