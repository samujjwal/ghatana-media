package com.ghatana.media.launcher;

import com.ghatana.media.production.timeline.StoryboardSceneGraphResolver;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Project;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectAccessDeniedException;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectNotFoundException;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Loopback DEV_ONLY adapter for the passive, exact-version SceneGraph metadata query. */
final class MediaDevStoryboardSceneGraphRoutes {
    private static final Pattern PATH = Pattern.compile(
            "^/dev/v1/projects/([^/]+)/storyboard-scene-graphs/resolve$");
    private static final Pattern OPAQUE_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$");
    private static final String NOT_FOUND_MESSAGE = "Storyboard reference is not visible in caller scope";
    private static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).build();

    private final MediaRuntime runtime;
    private final MediaDevProjectTimelineRuntime projects;

    MediaDevStoryboardSceneGraphRoutes(MediaRuntime runtime, MediaDevProjectTimelineRuntime projects) {
        this.runtime = java.util.Objects.requireNonNull(runtime, "runtime");
        this.projects = java.util.Objects.requireNonNull(projects, "projects");
    }

    static boolean handles(String path) { return PATH.matcher(path).matches(); }

    void handle(HttpExchange exchange, String path, String method, String tenantId, String principalId,
                int maximumBodyBytes, MediaDevCreativeOutputRoutes.Responder out) throws IOException {
        Matcher pathMatch = PATH.matcher(path);
        if (!pathMatch.matches()) {
            out.error(exchange, 404, "NOT_FOUND_IN_CALLER_SCOPE", NOT_FOUND_MESSAGE, Map.of());
            return;
        }
        if (!"POST".equals(method)) {
            exchange.getResponseHeaders().set("Allow", "POST");
            out.error(exchange, 405, "INVALID_REQUEST", "Method not allowed", Map.of());
            return;
        }
        if (!MediaSecurityFilter.isDevOnlyIdentity(exchange) || !isLoopback(exchange)) {
            runtime.recordDeniedRequest();
            out.error(exchange, 403, "ACCESS_DENIED", "DEV_ONLY storyboard reads are loopback-only", Map.of());
            return;
        }
        if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")) {
            runtime.recordDeniedRequest();
            out.error(exchange, 403, "ACCESS_DENIED",
                    "Current DEV_ONLY artifact-metadata-read authority is required", Map.of());
            return;
        }
        if (exchange.getRequestURI().getRawQuery() != null) {
            out.error(exchange, 400, "INVALID_REQUEST", "Query parameters are not supported", Map.of());
            return;
        }

        final String projectId;
        final StoryboardSceneGraphResolver.Request request;
        try {
            projectId = decodePathSegment(pathMatch.group(1));
            if (!OPAQUE_ID.matcher(projectId).matches()) throw new IllegalArgumentException("projectId is invalid");
            request = request(projectId, JSON.readValue(
                    MediaHttpHandler.boundedBody(exchange, maximumBodyBytes), new TypeReference<>() { }));
        } catch (Exception invalid) {
            out.error(exchange, 400, "INVALID_REQUEST", "Exact ScenePlan, ProjectRevision, Timeline, and sceneRefs are required",
                    Map.of());
            return;
        }

        final Project project;
        try {
            project = projects.project(tenantId, principalId, projectId);
            if (!projectId.equals(project.projectId()) || !tenantId.equals(project.tenantId())
                    || !principalId.equals(project.ownerPrincipalId())
                    || !projects.workspaceId(tenantId, principalId).equals(project.workspaceId())) {
                out.error(exchange, 404, "NOT_FOUND_IN_CALLER_SCOPE", NOT_FOUND_MESSAGE, Map.of());
                return;
            }
        } catch (ProjectNotFoundException invisible) {
            out.error(exchange, 404, "NOT_FOUND_IN_CALLER_SCOPE", NOT_FOUND_MESSAGE, Map.of());
            return;
        } catch (ProjectAccessDeniedException denied) {
            runtime.recordDeniedRequest();
            out.error(exchange, 403, "ACCESS_DENIED", "Current DEV_ONLY project-read authority is required", Map.of());
            return;
        } catch (RuntimeException unavailable) {
            out.error(exchange, 503, "UNAVAILABLE", "Current project authority could not be checked", Map.of());
            return;
        }

        final StoryboardSceneGraphResolver.Result result;
        try {
            result = projects.resolveSceneGraphs(tenantId, principalId, request);
        } catch (ProjectAccessDeniedException denied) {
            runtime.recordDeniedRequest();
            out.error(exchange, 403, "ACCESS_DENIED", "Current DEV_ONLY project-read authority is required", Map.of());
            return;
        } catch (RuntimeException unavailable) {
            out.error(exchange, 503, "UNAVAILABLE", "Exact SceneGraph metadata could not be read", Map.of());
            return;
        }

        if (result.resolution() == StoryboardSceneGraphResolver.Resolution.RESOLVED_EXACT) {
            for (StoryboardSceneGraphResolver.SceneGraphSnapshot graph : result.sceneGraphs()) {
                for (StoryboardSceneGraphResolver.AssetVersionRef assetVersion : graph.assetVersionRefs()) {
                    StoryboardSceneGraphResolver.ArtifactVersionRef ref = assetVersion.artifactVersionRef();
                    final MediaArtifact artifact;
                    try {
                        artifact = runtime.artifact(tenantId, principalId,
                                new MediaArtifactVersionReference(ref.artifactId(), ref.versionId())).orElse(null);
                    } catch (RuntimeException unavailable) {
                        out.error(exchange, 503, "UNAVAILABLE", "Exact artifact metadata could not be read", Map.of());
                        return;
                    }
                    if (artifact == null || !tenantId.equals(artifact.tenantId())
                            || !principalId.equals(artifact.principalId())
                            || !ref.artifactId().equals(artifact.artifactId())
                            || !ref.versionId().equals(artifact.versionId())) {
                        writeResult(exchange, out, StoryboardSceneGraphResolver.negative(
                                StoryboardSceneGraphResolver.Resolution.NOT_FOUND_IN_CALLER_SCOPE, Instant.now()));
                        return;
                    }
                }
            }
        }
        writeResult(exchange, out, result);
    }

    private static StoryboardSceneGraphResolver.Request request(String pathProjectId, Map<String, Object> body) {
        requireKeys(body, Set.of("scenePlanRef", "projectRevisionRef", "timelineRef", "sceneRefs"), "request");
        Map<String, Object> plan = object(body.get("scenePlanRef"), "scenePlanRef");
        requireKeys(plan, Set.of("projectId", "scenePlanId", "semanticVersion"), "scenePlanRef");
        Map<String, Object> revision = object(body.get("projectRevisionRef"), "projectRevisionRef");
        requireKeys(revision, Set.of("projectId", "revisionId"), "projectRevisionRef");
        Map<String, Object> timeline = object(body.get("timelineRef"), "timelineRef");
        requireKeys(timeline, Set.of("projectId", "timelineId", "semanticVersionId"), "timelineRef");
        Object rawScenes = body.get("sceneRefs");
        if (!(rawScenes instanceof List<?> refs)) throw new IllegalArgumentException("sceneRefs must be an array");
        List<StoryboardSceneGraphResolver.SceneGraphSelector> sceneRefs = refs.stream().map(raw -> {
            Map<String, Object> scene = object(raw, "sceneRef");
            requireKeys(scene, Set.of("projectId", "sceneGraphId", "semanticVersion"), "sceneRef");
            return new StoryboardSceneGraphResolver.SceneGraphSelector(
                    string(scene.get("projectId"), "sceneRef.projectId"),
                    string(scene.get("sceneGraphId"), "sceneRef.sceneGraphId"),
                    string(scene.get("semanticVersion"), "sceneRef.semanticVersion"));
        }).toList();
        return new StoryboardSceneGraphResolver.Request(pathProjectId,
                new StoryboardSceneGraphResolver.ScenePlanSelector(
                        string(plan.get("projectId"), "scenePlanRef.projectId"),
                        string(plan.get("scenePlanId"), "scenePlanRef.scenePlanId"),
                        string(plan.get("semanticVersion"), "scenePlanRef.semanticVersion")),
                new StoryboardSceneGraphResolver.ProjectRevisionSelector(
                        string(revision.get("projectId"), "projectRevisionRef.projectId"),
                        string(revision.get("revisionId"), "projectRevisionRef.revisionId")),
                new StoryboardSceneGraphResolver.TimelineSelector(
                        string(timeline.get("projectId"), "timelineRef.projectId"),
                        string(timeline.get("timelineId"), "timelineRef.timelineId"),
                        string(timeline.get("semanticVersionId"), "timelineRef.semanticVersionId")),
                sceneRefs);
    }

    private static void writeResult(HttpExchange exchange, MediaDevCreativeOutputRoutes.Responder out,
            StoryboardSceneGraphResolver.Result result) throws IOException {
        exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("resolution", result.resolution());
        response.put("observedAt", result.observedAt());
        if (result.resolution() == StoryboardSceneGraphResolver.Resolution.RESOLVED_EXACT) {
            response.put("scenePlanRef", result.scenePlanRef());
            response.put("projectRevisionRef", result.projectRevisionRef());
            response.put("timelineRef", result.timelineRef());
        }
        response.put("sceneGraphs", result.sceneGraphs());
        response.put("sourceRightsDisposition", result.sourceRightsDisposition());
        response.put("reviewDisposition", result.reviewDisposition());
        response.put("contentBytesReturned", result.contentBytesReturned());
        response.put("renderAdmission", result.renderAdmission());
        out.json(exchange, 200, response);
    }

    private static Map<String, Object> object(Object value, String field) {
        if (!(value instanceof Map<?, ?> raw)) throw new IllegalArgumentException(field + " must be an object");
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (!(entry.getKey() instanceof String key)) throw new IllegalArgumentException(field + " has an invalid field name");
            result.put(key, entry.getValue());
        }
        return result;
    }

    private static void requireKeys(Map<String, Object> value, Set<String> expected, String field) {
        if (!value.keySet().equals(expected)) throw new IllegalArgumentException(field + " fields do not match the exact P1 schema");
    }

    private static String string(Object value, String field) {
        if (!(value instanceof String text)) throw new IllegalArgumentException(field + " must be a string");
        return text;
    }

    private static String decodePathSegment(String raw) {
        return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    private static boolean isLoopback(HttpExchange exchange) {
        return exchange.getRemoteAddress() != null && exchange.getRemoteAddress().getAddress() != null
                && exchange.getRemoteAddress().getAddress().isLoopbackAddress();
    }
}
