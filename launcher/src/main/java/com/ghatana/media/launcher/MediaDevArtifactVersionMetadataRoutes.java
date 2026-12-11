package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaJ18RenderContracts;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** DEV_ONLY, exact-version metadata-only read for media.operation-slice.inspect-artifact-version. */
final class MediaDevArtifactVersionMetadataRoutes {
    private static final Pattern PATH = Pattern.compile("^/dev/v1/artifacts/([^/]+)/metadata$");
    private static final Pattern ARTIFACT_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$");
    private static final Pattern VERSION_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$");
    private static final String NOT_FOUND_MESSAGE = "Artifact version is not visible in this tenant and owner scope";

    private final MediaRuntime runtime;

    MediaDevArtifactVersionMetadataRoutes(MediaRuntime runtime) {
        this.runtime = java.util.Objects.requireNonNull(runtime, "runtime");
    }

    static boolean handles(String path) {
        return PATH.matcher(path).matches();
    }

    void handle(HttpExchange exchange, String path, String method, String tenantId, String principalId,
                MediaDevCreativeOutputRoutes.Responder out) throws IOException {
        Matcher match = PATH.matcher(path);
        if (!match.matches()) {
            out.error(exchange, 404, "NOT_FOUND_IN_CALLER_SCOPE", NOT_FOUND_MESSAGE, Map.of());
            return;
        }
        if (!"GET".equals(method)) {
            exchange.getResponseHeaders().set("Allow", "GET");
            out.error(exchange, 405, "INVALID_REQUEST", "Method not allowed", Map.of());
            return;
        }
        if (exchange.getRemoteAddress() == null || exchange.getRemoteAddress().getAddress() == null
                || !exchange.getRemoteAddress().getAddress().isLoopbackAddress()) {
            out.error(exchange, 403, "ACCESS_DENIED", "DEV_ONLY metadata reads are loopback-only", Map.of());
            return;
        }
        if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")) {
            runtime.recordDeniedRequest();
            out.error(exchange, 403, "ACCESS_DENIED", "Current DEV_ONLY artifact-read authority is required", Map.of());
            return;
        }

        final String artifactId;
        final String versionId;
        try {
            artifactId = decodePathSegment(match.group(1));
            versionId = exactVersionId(exchange.getRequestURI().getRawQuery());
            if (exchange.getRequestBody() != null && hasRequestBody(exchange)) {
                throw new IllegalArgumentException("GET metadata request must not include a body");
            }
            if (!ARTIFACT_ID.matcher(artifactId).matches() || !VERSION_ID.matcher(versionId).matches()) {
                throw new IllegalArgumentException("artifact version identity is malformed");
            }
            new MediaArtifactVersionReference(artifactId, versionId);
        } catch (IllegalArgumentException malformed) {
            out.error(exchange, 400, "INVALID_REQUEST", "Exact artifactId and artifactVersionId are required", Map.of());
            return;
        }

        final MediaArtifact artifact;
        try {
            artifact = runtime.artifact(tenantId, principalId,
                    new MediaArtifactVersionReference(artifactId, versionId)).orElse(null);
        } catch (RuntimeException unavailable) {
            out.error(exchange, 503, "UNAVAILABLE", "Exact artifact-version metadata could not be read", Map.of());
            return;
        }
        if (artifact == null) {
            out.error(exchange, 404, "NOT_FOUND_IN_CALLER_SCOPE", NOT_FOUND_MESSAGE, Map.of());
            return;
        }

        // Canonical J18 outputs are disclosed only while their exact published result remains readable under
        // current source rights. Legacy recorder metadata keeps its existing publication-only behavior.
        if (MediaRuntime.isRecorderOutput(artifact)
                && MediaJ18RenderContracts.J18_MULTITRACK_PROFILE_REF
                        .equals(artifact.metadata().get("renderProfileRef"))
                && !runtime.recorderOutputReadable(artifact, MediaSecurityFilter.authenticatedPrincipal(exchange))) {
            out.error(exchange, 404, "NOT_FOUND_IN_CALLER_SCOPE", NOT_FOUND_MESSAGE, Map.of());
            return;
        }

        if (artifact.sizeBytes() < 0 || artifact.sizeBytes() > 2_147_483_648L
                || !artifact.contentType().matches("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+")
                || artifact.contentType().length() > 127) {
            out.error(exchange, 503, "UNAVAILABLE", "Stored artifact metadata is outside the P1 result bounds", Map.of());
            return;
        }

        Map<String, Object> summary = Map.of(
                "artifactId", artifact.artifactId(),
                "versionId", artifact.versionId(),
                "declaredMediaType", artifact.contentType(),
                "declaredByteLength", artifact.sizeBytes());
        Map<String, Object> dispositions = Map.of(
                "integrityDisposition", "UNKNOWN",
                "lifecycleDisposition", "UNKNOWN");
        Map<String, Object> result = Map.of(
                "operationRef", "media.operation-slice.inspect-artifact-version",
                "outcome", "SUCCEEDED",
                "observedAt", Instant.now().toString(),
                "outputs", List.of(
                        Map.of("artifactType", "authorized-artifact-version-summary", "payload", summary),
                        Map.of("artifactType", "integrity-and-lifecycle-disposition",
                                "payload", Map.of("value", dispositions))));
        exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        out.json(exchange, 200, result);
    }

    private static String exactVersionId(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty() || rawQuery.indexOf('&') >= 0) {
            throw new IllegalArgumentException("exact versionId query is required");
        }
        int equals = rawQuery.indexOf('=');
        if (equals < 0 || !"versionId".equals(decode(rawQuery.substring(0, equals)))) {
            throw new IllegalArgumentException("only versionId is accepted");
        }
        String value = decode(rawQuery.substring(equals + 1));
        if (value.isBlank() || value.length() > 128) {
            throw new IllegalArgumentException("versionId is invalid");
        }
        return value;
    }

    private static String decode(String raw) {
        return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    private static String decodePathSegment(String raw) {
        return decode(raw);
    }

    private static boolean hasRequestBody(HttpExchange exchange) {
        String length = exchange.getRequestHeaders().getFirst("Content-Length");
        if (length != null) {
            try {
                if (Long.parseLong(length) > 0) return true;
            } catch (NumberFormatException malformedLength) {
                return true;
            }
        }
        return exchange.getRequestHeaders().getFirst("Transfer-Encoding") != null;
    }
}
