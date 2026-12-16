package com.ghatana.media.launcher;

import com.ghatana.launcher.routemanifest.ReconciliationResult;
import com.ghatana.launcher.routemanifest.RouteCategory;
import com.ghatana.launcher.routemanifest.RouteEntry;
import com.ghatana.launcher.routemanifest.RouteManifestSupport;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Canonical executable route manifest for the standalone Media Runtime.
 *
 * @doc.type class
 * @doc.purpose Provide Media Route Manifest behavior
 * @doc.layer product
 * @doc.pattern Component
 */
public final class MediaRouteManifest {
    private MediaRouteManifest() { }
    public static final String SERVICE_ID = "media";
    public static final String SERVICE_VERSION = "1.3.0";

    private static final List<RouteEntry> CANONICAL_ROUTES = List.of(
            new RouteEntry("GET", "/health", RouteCategory.HEALTH, true, "Aggregate health"),
            new RouteEntry("GET", "/health/live", RouteCategory.HEALTH, true, "Process liveness"),
            new RouteEntry("GET", "/health/ready", RouteCategory.HEALTH, true, "Dependency readiness"),
            new RouteEntry("GET", "/health/startup", RouteCategory.HEALTH, true, "Startup completion"),
            new RouteEntry("GET", "/ready", RouteCategory.HEALTH, true, "Readiness alias"),
            new RouteEntry("GET", "/metrics", RouteCategory.METRICS, true, "Runtime metrics"),
            new RouteEntry("GET", "/info", RouteCategory.INFO, true, "Runtime information"),
            new RouteEntry("GET", "/api/v1/health", RouteCategory.HEALTH, true, "Versioned health"),
            new RouteEntry("PUT", "/api/v1/workspace-context", RouteCategory.APPLICATION, false,
                    "Confirm and retain the selected Shared workspace preference"),
            new RouteEntry("GET", "/api/v1/projects", RouteCategory.APPLICATION, false,
                    "Observe current policy-authorized project summaries"),
            new RouteEntry("POST", "/api/v1/consents", RouteCategory.APPLICATION, false,
                    "Reject v1 consent grant until canonical authority and replay identity are admitted"),
            new RouteEntry("GET", "/api/v1/consents", RouteCategory.APPLICATION, false, "List principal-owned Media consents"),
            new RouteEntry("GET", "/api/v1/consents/{consentId}", RouteCategory.APPLICATION, false, "Read principal-owned Media consent"),
            new RouteEntry("DELETE", "/api/v1/consents/{consentId}", RouteCategory.APPLICATION, false,
                    "Reject v1 consent revoke before effect until exact authority and scope are admitted"),
            new RouteEntry("POST", "/api/v1/artifacts/uploads", RouteCategory.APPLICATION, false, "Begin resumable upload"),
            new RouteEntry("GET", "/api/v1/artifacts/uploads/{uploadId}", RouteCategory.APPLICATION, false, "Read upload status"),
            new RouteEntry("PUT", "/api/v1/artifacts/uploads/{uploadId}/chunks/{chunkIndex}", RouteCategory.APPLICATION, false, "Append upload chunk"),
            new RouteEntry("POST", "/api/v1/artifacts/uploads/{uploadId}/complete", RouteCategory.APPLICATION, false, "Verify and complete upload"),
            new RouteEntry("GET", "/api/v1/artifacts/{artifactId}", RouteCategory.APPLICATION, false, "Read artifact metadata"),
            new RouteEntry("POST", "/api/v1/jobs", RouteCategory.APPLICATION, false, "Submit processing job"),
            new RouteEntry("GET", "/api/v1/jobs", RouteCategory.APPLICATION, false, "List processing jobs"),
            new RouteEntry("POST", "/api/v2/jobs", RouteCategory.APPLICATION, false, "Submit canonical render job"),
            new RouteEntry("GET", "/api/v2/jobs/{jobId}", RouteCategory.APPLICATION, false, "Read canonical processing job"),
            new RouteEntry("GET", "/api/v1/lifecycle-events", RouteCategory.APPLICATION, false, "Pull local Media lifecycle records"),
            new RouteEntry("GET", "/api/v1/lifecycle-events/checkpoint", RouteCategory.APPLICATION, false, "Read local lifecycle checkpoint"),
            new RouteEntry("PUT", "/api/v1/lifecycle-events/checkpoint", RouteCategory.APPLICATION, false, "Acknowledge local lifecycle delivery"),
            new RouteEntry("GET", "/api/v1/jobs/by-lifecycle-ref/{aggregateRef}", RouteCategory.APPLICATION, false, "Read canonical job terminal state by lifecycle alias"),
            new RouteEntry("GET", "/api/v1/jobs/{jobId}", RouteCategory.APPLICATION, false, "Read processing job"),
            new RouteEntry("POST", "/api/v1/jobs/{jobId}/cancel", RouteCategory.APPLICATION, false, "Cancel processing job"),
            new RouteEntry("POST", "/api/v1/streams", RouteCategory.APPLICATION, false, "Open stream session"),
            new RouteEntry("POST", "/api/v1/streams/capture", RouteCategory.APPLICATION, false, "Open a server-bound capture session"),
            new RouteEntry("GET", "/api/v1/streams/{sessionId}", RouteCategory.APPLICATION, false, "Read stream session"),
            new RouteEntry("POST", "/api/v1/streams/{sessionId}/connect", RouteCategory.APPLICATION, false, "Connect or reconnect stream"),
            new RouteEntry("POST", "/api/v1/streams/{sessionId}/frames/{sequence}", RouteCategory.APPLICATION, false, "Submit ordered stream frame"),
            new RouteEntry("POST", "/api/v1/streams/{sessionId}/capture/{sequence}", RouteCategory.APPLICATION, false, "Pull one bounded authenticated source batch"),
            new RouteEntry("GET", "/api/v1/streams/{sessionId}/capture/{sequence}/receipt", RouteCategory.APPLICATION, false, "Read a verified committed capture receipt"),
            new RouteEntry("GET", "/api/v1/streams/{sessionId}/terminal/{sequence}/receipt", RouteCategory.APPLICATION, false, "Read a terminal frame receipt"),
            new RouteEntry("POST", "/api/v1/streams/{sessionId}/close", RouteCategory.APPLICATION, false, "Close stream session"),
            new RouteEntry("GET", "/api/v1/providers", RouteCategory.APPLICATION, false, "Read provider readiness"),
            new RouteEntry("POST", "/api/v1/caption-versions", RouteCategory.APPLICATION, false, "Register immutable caption version"),
            new RouteEntry("GET", "/api/v1/caption-versions", RouteCategory.APPLICATION, false, "List caption versions for a source version"),
            new RouteEntry("GET", "/api/v1/caption-versions/{captionVersionId}", RouteCategory.APPLICATION, false, "Read one registered caption version"),
            new RouteEntry("POST", "/api/v1/rights/verified-license-registrations/{attestationId}/revoke",
                    RouteCategory.APPLICATION, false, "Revoke one exact catalog-backed product license registration"));

    public static List<RouteEntry> all() { return CANONICAL_ROUTES; }
    public static Set<String> allPaths() { return RouteManifestSupport.allPaths(CANONICAL_ROUTES); }
    public static Set<String> publicPaths() { return RouteManifestSupport.publicPaths(CANONICAL_ROUTES); }
    public static boolean isKnownPath(String path) { return RouteManifestSupport.isKnownPath(CANONICAL_ROUTES, path); }
    public static int routeCount() { return RouteManifestSupport.routeCount(CANONICAL_ROUTES); }

    /** Returns the canonical permission for a permission-gated route, or {@code null} for other routes. */
    public static String requiredPermission(String method, String path) {
        if ("POST".equals(method) && path.matches(
                "^/api/v1/rights/verified-license-registrations/[^/]+/revoke$")) {
            return MediaProductVerifiedLicenseRoutes.REVOKE_PERMISSION;
        }
        if ("POST".equals(method) && "/api/v1/consents".equals(path)) return "media:consent:create";
        if ("GET".equals(method) && path.matches("^/api/v1/consents(?:/[^/]+)?$")) return "media:consent:read";
        if ("DELETE".equals(method) && path.matches("^/api/v1/consents/[^/]+$")) return "media:consent:revoke";
        if ("POST".equals(method) && "/api/v1/artifacts/uploads".equals(path)) return "media:artifact:create";
        if ("GET".equals(method) && path.matches("^/api/v1/artifacts/(?:uploads/)?[^/]+$")) return "media:artifact:read";
        if (("PUT".equals(method) && path.matches("^/api/v1/artifacts/uploads/[^/]+/chunks/[^/]+$"))
                || ("POST".equals(method) && path.matches("^/api/v1/artifacts/uploads/[^/]+/complete$"))) return "media:artifact:write";
        if ("POST".equals(method) && "/api/v1/jobs".equals(path)) return "media:job:create";
        if ("POST".equals(method) && "/api/v2/jobs".equals(path)) return "media:job:create";
        if ("GET".equals(method) && "/api/v1/lifecycle-events".equals(path)) return "media:event:read";
        if ("GET".equals(method) && "/api/v1/lifecycle-events/checkpoint".equals(path)) return "media:event:read";
        if ("PUT".equals(method) && "/api/v1/lifecycle-events/checkpoint".equals(path)) return "media:event:checkpoint";
        if ("GET".equals(method) && path.matches("^/api/v1/jobs/by-lifecycle-ref/[^/]+$")) return "media:job:read";
        if ("GET".equals(method) && path.matches("^/api/v1/jobs(?:/[^/]+)?$")) return "media:job:read";
        if ("GET".equals(method) && path.matches("^/api/v2/jobs/[^/]+$")) return "media:job:read";
        if ("POST".equals(method) && path.matches("^/api/v1/jobs/[^/]+/cancel$")) return "media:job:cancel";
        if ("POST".equals(method) && ("/api/v1/streams".equals(path)
                || "/api/v1/streams/capture".equals(path))) return "media:stream:create";
        if ("GET".equals(method) && path.matches("^/api/v1/streams/[^/]+$")) return "media:stream:read";
        if ("GET".equals(method) && path.matches("^/api/v1/streams/[^/]+/capture/[^/]+/receipt$")) return "media:stream:read";
        if ("GET".equals(method) && path.matches("^/api/v1/streams/[^/]+/terminal/[^/]+/receipt$")) return "media:stream:read";
        if ("POST".equals(method) && path.matches("^/api/v1/streams/[^/]+/(?:connect|(?:frames|capture)/[^/]+)$")) return "media:stream:write";
        if ("POST".equals(method) && path.matches("^/api/v1/streams/[^/]+/close$")) return "media:stream:close";
        if ("GET".equals(method) && "/api/v1/providers".equals(path)) return "media:provider:read";
        if ("POST".equals(method) && "/api/v1/caption-versions".equals(path)) return "media:caption-version:write";
        if ("GET".equals(method) && path.matches("^/api/v1/caption-versions(?:/[^/]+)?$")) return "media:caption-version:read";
        return null;
    }

    /** These exact routes use verified OIDC plus current Shared membership and Media project policy. */
    static boolean isSharedAuthorityRoute(String method, String path) {
        return ("PUT".equals(method) && "/api/v1/workspace-context".equals(path))
                || ("GET".equals(method) && "/api/v1/projects".equals(path));
    }

    public static Map<String, Object> toManifest() { return RouteManifestSupport.toManifest(SERVICE_ID, SERVICE_VERSION, CANONICAL_ROUTES); }
    public static ReconciliationResult reconcile(Set<String> servedPaths) { return RouteManifestSupport.reconcile(CANONICAL_ROUTES, servedPaths); }
}
