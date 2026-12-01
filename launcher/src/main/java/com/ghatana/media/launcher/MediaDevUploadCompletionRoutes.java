package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** DEV_ONLY projection of the existing J-02 complete-upload command and its exact artifact/version result. */
final class MediaDevUploadCompletionRoutes {
    private static final Pattern PATH =
            Pattern.compile("^/dev/v1/artifacts/uploads/([^/]+)/completion$");
    private static final Pattern UPLOAD_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$");
    private static final String OPERATION_REF = "media.operation-slice.complete-upload";
    private static final String VERSION_REFERENCE_OUTPUT =
            "artifact-version-reference-only-after-owner-confirmed-registration";
    private static final String UPLOAD_NOT_FOUND = "Upload session not found";

    private final MediaRuntime runtime;

    MediaDevUploadCompletionRoutes(MediaRuntime runtime) {
        this.runtime = java.util.Objects.requireNonNull(runtime, "runtime");
    }

    static boolean handles(String path) {
        return PATH.matcher(path).matches();
    }

    void handle(HttpExchange exchange, String path, String method, String tenantId, String principalId,
                MediaDevCreativeOutputRoutes.Responder out) throws IOException {
        Matcher match = PATH.matcher(path);
        if (!match.matches()) {
            out.error(exchange, 404, "UPLOAD_NOT_FOUND", UPLOAD_NOT_FOUND, Map.of());
            return;
        }
        if (!"POST".equals(method)) {
            exchange.getResponseHeaders().set("Allow", "POST");
            out.error(exchange, 405, "INVALID_REQUEST", "Method not allowed", Map.of());
            return;
        }
        if (exchange.getRemoteAddress() == null || exchange.getRemoteAddress().getAddress() == null
                || !exchange.getRemoteAddress().getAddress().isLoopbackAddress()) {
            out.error(exchange, 403, "ACCESS_DENIED", "DEV_ONLY upload completion is loopback-only", Map.of());
            return;
        }
        if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:write")) {
            runtime.recordDeniedRequest();
            out.error(exchange, 403, "ACCESS_DENIED", "Current DEV_ONLY artifact-write authority is required", Map.of());
            return;
        }
        if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")) {
            runtime.recordDeniedRequest();
            out.error(exchange, 403, "ACCESS_DENIED", "Current DEV_ONLY artifact-read authority is required", Map.of());
            return;
        }

        final String uploadId;
        try {
            uploadId = decodePathSegment(match.group(1));
            if (!UPLOAD_ID.matcher(uploadId).matches()) {
                throw new IllegalArgumentException("uploadId is malformed");
            }
            if (exchange.getRequestURI().getRawQuery() != null || hasRequestBody(exchange)) {
                throw new IllegalArgumentException("Upload completion accepts no query or request body");
            }
        } catch (IllegalArgumentException malformed) {
            out.error(exchange, 400, "INVALID_REQUEST", "A bodyless uploadId-only completion request is required", Map.of());
            return;
        }

        final UploadSession session;
        try {
            session = runtime.upload(tenantId, principalId, uploadId).orElse(null);
        } catch (RuntimeException unavailable) {
            out.json(exchange, 503, unknownOutcome("The same upload could not be inspected; no artifact identity is returned"));
            return;
        }
        if (session == null) {
            out.error(exchange, 404, "UPLOAD_NOT_FOUND", UPLOAD_NOT_FOUND, Map.of());
            return;
        }
        if (session.status() == UploadStatus.OPEN && session.bytesReceived() != session.expectedSizeBytes()) {
            out.json(exchange, 409, rejected("UPLOAD_NOT_COMPLETABLE", "The same upload is incomplete"));
            return;
        }
        if (session.status() == UploadStatus.ABORTED || session.status() == UploadStatus.EXPIRED) {
            out.json(exchange, 409, rejected("UPLOAD_NOT_COMPLETABLE", "The same upload is not completable"));
            return;
        }

        final MediaArtifact artifact;
        try {
            // This invokes the existing command: its first successful call finalizes the upload (T01),
            // while a replay of this same uploadId returns the original artifact/version tuple.
            artifact = runtime.completeUpload(tenantId, principalId, uploadId);
        } catch (RuntimeException uncertain) {
            // A durable terminal rejection is distinguishable from an ambiguous finalization. Re-read
            // only this caller-owned upload; every other state (or an unavailable read) stays unknown.
            try {
                UploadSession afterFailure = runtime.upload(tenantId, principalId, uploadId).orElse(null);
                if (afterFailure != null
                        && (afterFailure.status() == UploadStatus.ABORTED
                        || afterFailure.status() == UploadStatus.EXPIRED)) {
                    out.json(exchange, 409, rejected("UPLOAD_NOT_COMPLETABLE",
                            "The same upload was durably aborted or expired during completion"));
                    return;
                }
            } catch (RuntimeException unavailable) {
                // The state could not be confirmed, so do not turn the exception into a rejection.
            }
            out.json(exchange, 503, unknownOutcome("Completion was not confirmed; reconcile this same uploadId"));
            return;
        }

        Map<String, Object> output = Map.of(
                "artifactType", VERSION_REFERENCE_OUTPUT,
                "payload", Map.of("artifactId", artifact.artifactId(), "versionId", artifact.versionId()));
        out.json(exchange, 201, result("SUCCEEDED", List.of(output), null, null));
    }

    private static Map<String, Object> rejected(String code, String message) {
        return result("REJECTED", List.of(), Map.of("code", code, "message", message), null);
    }

    private static Map<String, Object> unknownOutcome(String uncertainty) {
        return result("UNKNOWN_OUTCOME", List.of(), null, uncertainty);
    }

    private static Map<String, Object> result(String outcome, List<Map<String, Object>> outputs,
                                              Map<String, String> error, String uncertainty) {
        java.util.LinkedHashMap<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("operationRef", OPERATION_REF);
        result.put("outcome", outcome);
        result.put("observedAt", Instant.now().toString());
        result.put("outputs", outputs);
        if (error != null) result.put("error", error);
        if (uncertainty != null) result.put("uncertainty", uncertainty);
        return Map.copyOf(result);
    }

    private static String decodePathSegment(String raw) {
        return java.net.URLDecoder.decode(raw.replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8);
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
