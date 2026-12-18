package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.sun.net.httpserver.HttpExchange;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DEV_ONLY local speech routes (outside the canonical manifest/OpenAPI):
 * {@code GET /dev/v1/speech/capabilities}, {@code POST /dev/v1/speech/transcriptions},
 * {@code POST /dev/v1/speech/syntheses} and {@code GET /dev/v1/speech/outputs/{artifactId}}.
 * Every response is labelled DEV_ONLY.
 */
final class MediaDevSpeechRoutes {
    static final String CAPABILITIES = "/dev/v1/speech/capabilities";
    static final String TRANSCRIPTIONS = "/dev/v1/speech/transcriptions";
    static final String TRANSCRIPTION_STREAM = TRANSCRIPTIONS + "/stream";
    static final String SYNTHESES = "/dev/v1/speech/syntheses";
    private static final Pattern OUTPUT = Pattern.compile("^/dev/v1/speech/outputs/([^/]+)$");
    private static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).build();

    private final MediaDevSpeechRuntime speech;
    private final MediaRuntime runtime;
    private final RegistrationContextResolver registrationContextResolver;

    interface RegistrationContextResolver {
        MediaDevProjectRenderRuntime.RegistrationContext sourceWorkspace(
                HttpExchange exchange, String tenantId, String principalId, String requestId,
                String artifactId, String artifactVersionId);
        MediaDevProjectRenderRuntime.RegistrationContext selectedWorkspace(
                HttpExchange exchange, String tenantId, String principalId, String requestId);
    }

    MediaDevSpeechRoutes(MediaDevSpeechRuntime speech, MediaRuntime runtime) {
        this(speech, runtime, null);
    }

    MediaDevSpeechRoutes(MediaDevSpeechRuntime speech, MediaRuntime runtime,
                         RegistrationContextResolver registrationContextResolver) {
        this.speech = speech;
        this.runtime = runtime;
        this.registrationContextResolver = registrationContextResolver;
    }

    static boolean handles(String path) {
        return path.startsWith("/dev/v1/speech/");
    }

    MediaDevSpeechRuntime speechRuntime() { return speech; }

    void handle(HttpExchange exchange, String path, String method, String tenantId, String principalId,
                int maxBody, MediaDevCreativeOutputRoutes.Responder out) throws IOException {
        try {
            boolean synthesisStream = (SYNTHESES + "/stream").equals(path)
                    || (SYNTHESES + "/stream/replay").equals(path);
            boolean replayOnly = (TRANSCRIPTIONS + "/replay").equals(path) || (SYNTHESES + "/replay").equals(path)
                    || (SYNTHESES + "/stream/replay").equals(path);
            if (replayOnly) path = path.substring(0, path.length() - "/replay".length());
            if (synthesisStream) path = SYNTHESES;
            dispatch(exchange, path, method, tenantId, principalId, maxBody, out, replayOnly, synthesisStream);
        } catch (MediaDevRenderAdmission.CapacityExhaustedException failure) {
            out.error(exchange, 429, MediaDevRenderAdmission.CAPACITY_CODE,
                    "DEV_ONLY speech capacity is exhausted; retry the same requestId after the Retry-After delay",
                    Map.of("scope", failure.scope()));
        } catch (MediaDevProjectRenderRuntime.SourceVersionUnavailableException failure) {
            runtime.recordDeniedRequest();
            out.error(exchange, 404, "SOURCE_VERSION_NOT_FOUND",
                    "The exact source artifact version is not available to this DEV_ONLY principal", Map.of());
        } catch (MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException failure) {
            boolean denied = failure instanceof MediaHttpHandler.WorkspaceProducerAuthorityDeniedException;
            if (denied) runtime.recordDeniedRequest();
            out.error(exchange, denied ? 403 : 503,
                    denied ? "WORKSPACE_ACCESS_DENIED" : "WORKSPACE_AUTHORITY_UNAVAILABLE",
                    denied ? "Current workspace membership does not authorize this operation"
                            : "Current producer or output registration authority is unavailable", Map.of());
        } catch (MediaDevSpeechRuntime.SpeechRefusedException failure) {
            if (failure.status() == 403) runtime.recordDeniedRequest();
            out.error(exchange, failure.status(), failure.code(), failure.getMessage(), failure.details());
        } catch (MediaDevRequestLedger.LedgerRefusedException failure) {
            out.error(exchange, failure.status(), failure.code(), failure.getMessage(), failure.details());
        } catch (MediaDevRequestLedger.OutcomeUnknownException failure) {
            out.error(exchange, 503, "REQUEST_OUTCOME_UNKNOWN",
                    "Speech output may be durable, but rights finalization is unresolved; reconcile the same requestId",
                    Map.of("outcome", "UNKNOWN", "requestState", "IN_PROGRESS"));
        } catch (MediaDevSpeechRuntime.SpeechRequestReusedException failure) {
            out.error(exchange, 409, "SPEECH_REQUEST_ID_REUSED",
                    "requestId was already used with a different speech request", Map.of());
        } catch (MediaDevSpeechRuntime.SpeechRegistrationFailedException failure) {
            out.error(exchange, 502, "SPEECH_OUTPUT_REGISTRATION_FAILED",
                    "Output registration could not be confirmed; reconcile the original request before any new effect", Map.of());
        }
    }

    private void dispatch(HttpExchange exchange, String path, String method, String tenantId, String principalId,
                          int maxBody, MediaDevCreativeOutputRoutes.Responder out, boolean replayOnly, boolean synthesisStream) throws IOException {
        if (CAPABILITIES.equals(path)) {
            if (!"GET".equals(method)) { notAllowed(exchange, "GET", out); return; }
            out.json(exchange, 200, speech.capabilities());
            return;
        }
        if ((TRANSCRIPTION_STREAM + "/open").equals(path)) {
            if (!"POST".equals(method)) { notAllowed(exchange, "POST", out); return; }
            if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")
                    || !MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:create")) {
                runtime.recordDeniedRequest();
                out.error(exchange, 403, "ARTIFACT_PERMISSION_REQUIRED", "Artifact read and create permissions are required", Map.of());
                return;
            }
            Map<String, Object> body = body(exchange, maxBody);
            requireKeys(body, Set.of("artifactId", "artifactVersionId"), Set.of("language"), "stream open request");
            String artifactId = string(body.get("artifactId"), "artifactId");
            String version = string(body.get("artifactVersionId"), "artifactVersionId");
            String requestId = "stt-open-" + java.util.UUID.randomUUID();
            var context = sourceWorkspace(exchange, tenantId, principalId, requestId, artifactId, version);
            var request = new MediaDevSpeechRuntime.TranscribeRequest(requestId, artifactId, version,
                    body.get("language") == null ? null : string(body.get("language"), "language"));
            var opened = speech.openStream(context, tenantId, principalId, request);
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            out.json(exchange, 201, Map.of("scope", "DEV_ONLY", "streamId", opened.session().sessionId(),
                    "connectionToken", opened.connectionToken(), "sourceRef", opened.session().sourceRef(),
                    "clockDomainRef", opened.session().clockDomainRef(), "leaseExpiresAt", opened.session().leaseExpiresAt().toString()));
            return;
        }
        if (TRANSCRIPTION_STREAM.equals(path)) {
            if (!"POST".equals(method)) { notAllowed(exchange, "POST", out); return; }
            if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")
                    || !MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:create")) {
                runtime.recordDeniedRequest();
                out.error(exchange, 403, "ARTIFACT_PERMISSION_REQUIRED", "Artifact read and create permissions are required", Map.of());
                return;
            }
            Map<String, Object> body = body(exchange, maxBody);
            requireKeys(body, Set.of("artifactId", "artifactVersionId", "streamId", "connectionToken"),
                    Set.of("language"), "transcription stream request");
            String artifactId = string(body.get("artifactId"), "artifactId");
            String version = string(body.get("artifactVersionId"), "artifactVersionId");
            String streamId = string(body.get("streamId"), "streamId");
            String requestId = MediaDevSpeechStream.requestId(tenantId, principalId, streamId, artifactId, version);
            var context = sourceWorkspace(exchange, tenantId, principalId, requestId, artifactId, version);
            var request = new MediaDevSpeechRuntime.TranscribeRequest(requestId, artifactId, version,
                    body.get("language") == null ? null : string(body.get("language"), "language"));
            var stream = speech.prepareStream(context, tenantId, principalId, request,
                    streamId, string(body.get("connectionToken"), "connectionToken"));
            exchange.getResponseHeaders().set("Content-Type", "application/x-ndjson; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) {
                MediaDevSpeechStream.EventSink events = event -> {
                    output.write(JSON.writeValueAsBytes(event));
                    output.write('\n');
                    output.flush();
                };
                try { stream.execute(events); }
                catch (MediaDevSpeechRuntime.SpeechRefusedException refused) {
                    events.emit(Map.of("event", "error", "code", refused.code(), "status", refused.status()));
                } catch (RuntimeException uncertain) {
                    events.emit(Map.of("event", "error", "code", "STREAM_OUTCOME_UNCONFIRMED", "status", 503));
                }
            }
            return;
        }
        if (TRANSCRIPTIONS.equals(path) || SYNTHESES.equals(path)) {
            if (!"POST".equals(method)) { notAllowed(exchange, "POST", out); return; }
            boolean transcription = TRANSCRIPTIONS.equals(path);
            if ((transcription && !MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read"))
                    || !MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:create")) {
                runtime.recordDeniedRequest();
                out.error(exchange, 403, "ARTIFACT_PERMISSION_REQUIRED",
                        "DEV_ONLY artifact create" + (transcription ? " and read" : "")
                                + " permissions are required for speech outputs", Map.of());
                return;
            }
            Map<String, Object> body = body(exchange, maxBody);
            if (transcription) {
                requireKeys(body, Set.of("requestId", "artifactId", "artifactVersionId"), Set.of("language"),
                        "transcription request");
                String requestId = string(body.get("requestId"), "requestId");
                String artifactId = string(body.get("artifactId"), "artifactId");
                String artifactVersionId = string(body.get("artifactVersionId"), "artifactVersionId");
                var context = sourceWorkspace(exchange, tenantId, principalId, requestId, artifactId,
                        artifactVersionId);
                var result = speech.transcribe(context, tenantId, principalId, new MediaDevSpeechRuntime.TranscribeRequest(
                        requestId, artifactId,
                        artifactVersionId,
                        body.get("language") == null ? null : string(body.get("language"), "language")), replayOnly);
                Map<String, Object> view = new LinkedHashMap<>();
                view.put("schema", MediaDevSpeechRuntime.SCHEMA);
                view.put("transcript", outputView(result.transcript()));
                view.put("captions", outputView(result.captions()));
                view.put("text", result.text());
                view.put("cueCount", result.cueCount());
                view.put("replayed", result.transcript().replayed() && result.captions().replayed());
                view.put("scope", "DEV_ONLY");
                view.put("note", "DEV_ONLY local recognizer output; not a production, quality, measurement or approval claim");
                out.json(exchange, result.transcript().replayed() ? 200 : 201, view);
            } else {
                requireKeys(body, Set.of("requestId", "text"),
                        Set.of("voice", "speakingRate", "locale", "voiceReference", "likenessReference"),
                        "synthesis request");
                String requestId = string(body.get("requestId"), "requestId");
                var voiceReference = reference(body.get("voiceReference"), "voiceReference");
                var likenessReference = reference(body.get("likenessReference"), "likenessReference");
                if ((voiceReference != null || likenessReference != null)
                        && !MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")) {
                    runtime.recordDeniedRequest();
                    out.error(exchange, 403, "ARTIFACT_PERMISSION_REQUIRED",
                            "Reading voice or likeness references requires artifact read permission", Map.of());
                    return;
                }
                var request = new MediaDevSpeechRuntime.SynthesizeRequest(
                        requestId, string(body.get("text"), "text"),
                        body.get("voice") == null ? null : string(body.get("voice"), "voice"),
                        body.get("speakingRate") == null ? 1.0 : decimal(body.get("speakingRate"), "speakingRate"),
                        body.get("locale") == null ? null : string(body.get("locale"), "locale"),
                        voiceReference, likenessReference);
                var context = selectedWorkspace(exchange, tenantId, principalId, requestId);
                for (var ref : new MediaDevSpeechRuntime.ArtifactVersionRef[]{voiceReference, likenessReference}) {
                    if (ref == null) continue;
                    var source = sourceWorkspace(exchange, tenantId, principalId, requestId,
                            ref.artifactId(), ref.artifactVersionId());
                    if (!source.workspaceId().equals(context.workspaceId())) {
                        throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
                    }
                }
                if (synthesisStream) {
                    if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")) {
                        runtime.recordDeniedRequest();
                        out.error(exchange, 403, "ARTIFACT_PERMISSION_REQUIRED",
                                "Artifact read permission is required for speech streaming", Map.of());
                        return;
                    }
                    var stream = speech.prepareSynthesisStream(context, tenantId, principalId, request, replayOnly);
                    exchange.getResponseHeaders().set("Content-Type", "application/x-ndjson; charset=utf-8");
                    exchange.getResponseHeaders().set("Cache-Control", "no-store");
                    exchange.sendResponseHeaders(200, 0);
                    try (var output = exchange.getResponseBody()) {
                        MediaDevSpeechStream.EventSink events = event -> {
                            output.write(JSON.writeValueAsBytes(event));
                            output.write('\n');
                            output.flush();
                        };
                        try { stream.deliver(events); }
                        catch (MediaDevSpeechRuntime.SpeechRefusedException refused) {
                            events.emit(Map.of("event", "error", "code", refused.code(), "status", refused.status()));
                        }
                    }
                    return;
                }
                var result = speech.synthesize(context, tenantId, principalId, request, replayOnly);
                Map<String, Object> view = outputView(result);
                view.put("schema", MediaDevSpeechRuntime.SCHEMA);
                view.put("scope", "DEV_ONLY");
                view.put("note", "DEV_ONLY synthesized speech (stock voice, no cloning); not a production or quality claim");
                out.json(exchange, result.replayed() ? 200 : 201, view);
            }
            return;
        }
        Matcher single = OUTPUT.matcher(path);
        if (single.matches()) {
            if (!"GET".equals(method)) { notAllowed(exchange, "GET", out); return; }
            if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")) {
                runtime.recordDeniedRequest();
                out.error(exchange, 403, "ARTIFACT_PERMISSION_REQUIRED",
                        "DEV_ONLY artifact read permission is required", Map.of());
                return;
            }
            String artifactId = pathSegment(single.group(1));
            String query = exchange.getRequestURI().getRawQuery();
            java.util.Optional<MediaDevSpeechRuntime.SpeechOutput> found;
            if (query == null) {
                found = speech.reopen(tenantId, principalId, artifactId);
            } else {
                final MediaArtifactVersionReference reference;
                try {
                    if (!query.startsWith("versionId=") || query.length() > 512 || query.indexOf('&') >= 0) {
                        throw new IllegalArgumentException("invalid version query");
                    }
                    String version = URLDecoder.decode(query.substring("versionId=".length()).replace("+", "%2B"),
                            StandardCharsets.UTF_8);
                    if (!version.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
                        throw new IllegalArgumentException("invalid version identity");
                    }
                    reference = new MediaArtifactVersionReference(artifactId, version);
                } catch (IllegalArgumentException malformed) {
                    out.error(exchange, 400, "INVALID_REQUEST", "A single exact versionId is required", Map.of());
                    return;
                }
                found = speech.reopen(tenantId, principalId, reference);
            }
            if (found.isEmpty()) {
                out.error(exchange, 404, "SPEECH_OUTPUT_NOT_FOUND",
                        "Speech output is not available in this tenant and owner scope", Map.of());
                return;
            }
            Map<String, Object> view = outputView(found.get());
            view.put("schema", MediaDevSpeechRuntime.SCHEMA);
            view.put("scope", "DEV_ONLY");
            out.json(exchange, 200, view);
            return;
        }
        out.error(exchange, 404, "NOT_FOUND", "Speech route not found", Map.of());
    }

    private MediaDevProjectRenderRuntime.RegistrationContext sourceWorkspace(
            HttpExchange exchange, String tenantId, String principalId, String requestId,
            String artifactId, String artifactVersionId) {
        if (registrationContextResolver == null) throw new MediaHttpHandler.WorkspaceProducerAuthorityUnavailableException();
        return registrationContextResolver.sourceWorkspace(exchange, tenantId, principalId, requestId,
                artifactId, artifactVersionId);
    }

    private MediaDevProjectRenderRuntime.RegistrationContext selectedWorkspace(
            HttpExchange exchange, String tenantId, String principalId, String requestId) {
        if (registrationContextResolver == null) throw new MediaHttpHandler.WorkspaceProducerAuthorityUnavailableException();
        return registrationContextResolver.selectedWorkspace(exchange, tenantId, principalId, requestId);
    }

    private static Map<String, Object> outputView(MediaDevSpeechRuntime.SpeechOutput output) {
        MediaArtifact artifact = output.artifact();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("outputId", artifact.artifactId());
        view.put("artifact", Map.of(
                "artifactId", artifact.artifactId(),
                "artifactVersionId", artifact.versionId(),
                "contentType", artifact.contentType(),
                "sizeBytes", artifact.sizeBytes(),
                "sha256", artifact.sha256(),
                "artifactPath", "/api/v1/artifacts/" + artifact.artifactId()));
        view.put("lineage", output.lineage());
        view.put("replayed", output.replayed());
        return view;
    }

    private static Map<String, Object> body(HttpExchange exchange, int maxBody) throws IOException {
        Map<String, Object> body = JSON.readValue(MediaHttpHandler.boundedBody(exchange, maxBody, false),
                new TypeReference<Map<String, Object>>() { });
        if (body == null) throw new IllegalArgumentException("request body is required");
        return body;
    }

    private static void requireKeys(Map<String, Object> value, Set<String> required, Set<String> optional,
                                    String field) {
        if (!value.keySet().containsAll(required)
                || !java.util.stream.Stream.concat(required.stream(), optional.stream())
                        .collect(java.util.stream.Collectors.toSet()).containsAll(value.keySet())) {
            throw new IllegalArgumentException(field + " fields do not match its declared shape");
        }
    }

    private static MediaDevSpeechRuntime.ArtifactVersionRef reference(Object value, String field) {
        if (value == null) return null;
        if (!(value instanceof Map<?, ?> map) || map.size() != 2 || !map.containsKey("artifactId")
                || !map.containsKey("artifactVersionId")) {
            throw new IllegalArgumentException(field + " must be {artifactId, artifactVersionId}");
        }
        return new MediaDevSpeechRuntime.ArtifactVersionRef(string(map.get("artifactId"), field + ".artifactId"),
                string(map.get("artifactVersionId"), field + ".artifactVersionId"));
    }

    private static String string(Object value, String field) {
        if (!(value instanceof String text)) throw new IllegalArgumentException(field + " must be a string");
        return text;
    }

    private static double decimal(Object value, String field) {
        if (!(value instanceof Number number) || value instanceof Boolean) {
            throw new IllegalArgumentException(field + " must be a number");
        }
        double parsed = new java.math.BigDecimal(number.toString()).doubleValue();
        if (!Double.isFinite(parsed)) throw new IllegalArgumentException(field + " must be finite");
        return parsed;
    }

    private static void notAllowed(HttpExchange exchange, String allow, MediaDevCreativeOutputRoutes.Responder out)
            throws IOException {
        exchange.getResponseHeaders().set("Allow", allow);
        out.error(exchange, 405, "METHOD_NOT_ALLOWED", "Method not allowed", Map.of());
    }

    private static String pathSegment(String raw) {
        String decoded = URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
        if (decoded.indexOf('/') >= 0 || decoded.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("Path identifier must not contain a separator");
        }
        return decoded;
    }
}
