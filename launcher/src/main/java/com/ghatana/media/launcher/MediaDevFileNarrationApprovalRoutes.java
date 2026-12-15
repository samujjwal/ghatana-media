package com.ghatana.media.launcher;

import com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalContracts.Record;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.sun.net.httpserver.HttpExchange;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Authenticated DEV_ONLY issue, readback and revocation routes for FILE narration approvals. */
final class MediaDevFileNarrationApprovalRoutes {
    private static final String BASE = "/dev/v1/recorder/file-narration-approvals";
    private static final Pattern CREATE = Pattern.compile("^" + Pattern.quote(BASE) + "$");
    private static final Pattern ONE = Pattern.compile("^" + Pattern.quote(BASE) + "/([^/]+)$");
    private static final Pattern REVOKE = Pattern.compile("^" + Pattern.quote(BASE) + "/([^/]+)/revoke$");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}");
    private static final Set<String> CREATE_FIELDS = Set.of(
            "projectId", "revisionId", "timelineVersion", "clipId", "expiresAt");
    private final ObjectMapper mapper = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).build();
    private final MediaRuntime runtime;
    private final MediaDevFileNarrationApprovalRuntime approvals;

    MediaDevFileNarrationApprovalRoutes(MediaRuntime runtime, MediaDevFileNarrationApprovalRuntime approvals) {
        this.runtime = java.util.Objects.requireNonNull(runtime, "runtime");
        this.approvals = java.util.Objects.requireNonNull(approvals, "approvals");
    }

    static boolean handles(String path) { return path.startsWith(BASE); }

    void handle(HttpExchange exchange, String path, String method, AuthenticatedPrincipal actor) throws IOException {
        try {
            if (CREATE.matcher(path).matches()) {
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")) {
                    runtime.recordDeniedRequest();
                    error(exchange, 403, "ARTIFACT_PERMISSION_REQUIRED",
                            "DEV_ONLY artifact read permission is required to approve exact narration sources");
                    return;
                }
                Map<String, Object> body = body(exchange);
                if (!CREATE_FIELDS.containsAll(body.keySet()) || !body.keySet().equals(CREATE_FIELDS)) {
                    throw new IllegalArgumentException("approval request fields do not match the declared shape");
                }
                Record created = approvals.approve(actor, text(body.get("projectId"), "projectId"),
                        text(body.get("revisionId"), "revisionId"), text(body.get("timelineVersion"), "timelineVersion"),
                        text(body.get("clipId"), "clipId"), instant(body.get("expiresAt")));
                json(exchange, 201, view(created, approvals.currentlyAdmitted(actor, created)));
                return;
            }
            Matcher revoke = REVOKE.matcher(path);
            if (revoke.matches()) {
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                Map<String, Object> body = body(exchange);
                if (!body.keySet().equals(Set.of("reason"))) {
                    throw new IllegalArgumentException("a revocation reason is required");
                }
                Record revoked = approvals.revoke(actor, segment(revoke.group(1)),
                        text(body.get("reason"), "reason", 2000));
                json(exchange, 200, view(revoked, approvals.currentlyAdmitted(actor, revoked)));
                return;
            }
            Matcher one = ONE.matcher(path);
            if (one.matches()) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                Record found = approvals.find(actor, segment(one.group(1)));
                json(exchange, 200, view(found, approvals.currentlyAdmitted(actor, found)));
                return;
            }
            error(exchange, 404, "NOT_FOUND", "FILE narration approval route not found");
        } catch (MediaDevFileNarrationApprovalRuntime.RefusedException failure) {
            int status = switch (failure.code()) {
                case "APPROVAL_AUTHORITY_UNAVAILABLE" -> 503;
                case "PROJECT_OWNER_REQUIRED" -> 403;
                case "APPROVAL_NOT_FOUND", "REVISION_NOT_FOUND", "FILE_NARRATION_NOT_FOUND",
                        "SOURCE_VERSION_NOT_FOUND", "VOICE_RIGHTS_NOT_FOUND" -> 404;
                case "SOURCE_RIGHTS_NOT_CURRENT", "VOICE_RIGHTS_NOT_CURRENT", "SOURCE_VERSION_STALE",
                        "TIMELINE_NOT_CURRENT", "EXPIRY_EXCEEDS_RIGHTS", "EXPIRY_EXCEEDS_SOURCE",
                        "APPROVAL_ALREADY_REVOKED" -> 409;
                default -> 422;
            };
            if (status == 403) runtime.recordDeniedRequest();
            error(exchange, status, failure.code(), failure.getMessage());
        } catch (IllegalArgumentException | tools.jackson.core.JacksonException invalid) {
            error(exchange, 400, "INVALID_REQUEST", "FILE narration approval request is invalid");
        } catch (IllegalStateException unavailable) {
            error(exchange, 503, "APPROVAL_STATE_UNAVAILABLE", "FILE narration approval state is unavailable");
        }
    }

    private Map<String, Object> body(HttpExchange exchange) throws IOException {
        Map<String, Object> body = mapper.readValue(
                MediaHttpHandler.boundedBody(exchange, runtime.config().maximumBodyBytes(), false),
                new TypeReference<Map<String, Object>>() { });
        if (body == null) throw new IllegalArgumentException("a JSON object body is required");
        return body;
    }

    private static Instant instant(Object value) {
        if (!(value instanceof String text)) throw new IllegalArgumentException("expiresAt must be an ISO-8601 instant");
        try { return Instant.parse(text); }
        catch (DateTimeParseException invalid) { throw new IllegalArgumentException("expiresAt must be an ISO-8601 instant"); }
    }

    private static String text(Object value, String field) { return text(value, field, 384); }

    private static String text(Object value, String field, int max) {
        if (!(value instanceof String text) || text.isBlank() || !text.equals(text.strip())
                || text.length() > max || text.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field + " must be a bounded non-blank string");
        }
        return text;
    }

    private static String segment(String raw) {
        String decoded = URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
        if (decoded.indexOf('/') >= 0 || decoded.indexOf('\\') >= 0 || !ID.matcher(decoded).matches()) {
            throw new IllegalArgumentException("Path identifier is not a valid opaque id");
        }
        return decoded;
    }

    static Map<String, Object> view(Record record, boolean currentlyAdmitted) {
        ApprovalView approval = new ApprovalView(record, currentlyAdmitted);
        return approval.asMap();
    }

    private record ApprovalView(Record record, boolean currentlyAdmitted) {
        Map<String, Object> asMap() {
            var a = record.approval();
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("performanceApprovalRef", a.performanceApprovalRef());
            view.put("workspaceId", a.workspaceId());
            view.put("projectId", a.projectId());
            view.put("revisionId", a.revisionId());
            view.put("timelineVersion", a.timelineVersion());
            view.put("clipId", a.clipId());
            view.put("narrationId", a.narrationId());
            view.put("scriptArtifactId", a.scriptArtifactId());
            view.put("scriptVersionId", a.scriptVersionId());
            view.put("scriptSha256", a.scriptSha256());
            view.put("audioArtifactId", a.audioArtifactId());
            view.put("audioVersionId", a.audioVersionId());
            view.put("audioSha256", a.audioSha256());
            view.put("purposeRef", a.purposeRef());
            view.put("voiceRightsRef", a.voiceRightsRef());
            view.put("timeMapRef", a.timeMapRef());
            view.put("locale", a.locale());
            view.put("approvedByPrincipalId", a.approvedByPrincipalId());
            view.put("approvedAt", a.approvedAt().toString());
            view.put("expiresAt", a.expiresAt().toString());
            view.put("approvalRecordStatus", record.revocation() != null ? "REVOKED"
                    : record.activeAt(Instant.now()) ? "RECORDED" : "EXPIRED");
            view.put("currentUseAdmitted", currentlyAdmitted);
            view.put("revocation", record.revocation() == null ? null : Map.of(
                    "revokedByPrincipalId", record.revocation().revokedByPrincipalId(),
                    "revokedAt", record.revocation().revokedAt().toString(),
                    "reason", record.revocation().reason()));
            view.put("scope", "DEV_ONLY");
            view.put("establishesLegalApproval", false);
            return view;
        }
    }

    private void methodNotAllowed(HttpExchange exchange, String allow) throws IOException {
        exchange.getResponseHeaders().set("Allow", allow);
        error(exchange, 405, "METHOD_NOT_ALLOWED", "Method not allowed");
    }

    private void error(HttpExchange exchange, int status, String code, String message) throws IOException {
        String requestId = exchange.getRequestHeaders().getFirst("X-Request-ID");
        if (requestId == null || !ID.matcher(requestId).matches()) requestId = UUID.randomUUID().toString();
        exchange.getResponseHeaders().set("X-Request-ID", requestId);
        json(exchange, status, Map.of("error", Map.of("code", code, "message", message,
                "retryable", status == 503, "evidenceRefs", List.of(), "actionRefs", List.of()),
                "meta", Map.of("requestId", requestId, "correlationId", requestId,
                        "timestamp", Instant.now().toString(), "apiVersion", "1.0.0")));
    }

    private void json(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) { output.write(bytes); }
    }
}
