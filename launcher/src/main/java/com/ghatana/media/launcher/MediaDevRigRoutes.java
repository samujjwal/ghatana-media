package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Project;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TimelineSnapshot;
import com.sun.net.httpserver.HttpExchange;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DEV_ONLY deterministic 3D rig render routes (outside the canonical manifest/OpenAPI):
 * {@code GET /dev/v1/rigs/status}, {@code POST /dev/v1/rigs/renders},
 * {@code POST /dev/v1/rigs/operation-bindings} and
 * {@code GET /dev/v1/rigs/renders/{renderId}} (the render id is the manifest artifact id). Permissions are
 * {@code media:project:dev:write|read} plus {@code media:artifact:read} (and {@code media:artifact:create} for the
 * POST). The acting principal is the authenticated caller; no body field names one. The MP4 and the GLB are read back through the
 * existing exact-version {@code GET /dev/v1/artifacts/{id}/content} route (Range supported).
 */
final class MediaDevRigRoutes {
    static final String STATUS = "/dev/v1/rigs/status";
    static final String RENDERS = "/dev/v1/rigs/renders";
    static final String OPERATION_BINDINGS = "/dev/v1/rigs/operation-bindings";
    private static final Pattern CANCEL = Pattern.compile("^/dev/v1/rigs/renders/([^/]+)/cancel$");
    private static final Pattern RENDER = Pattern.compile("^/dev/v1/rigs/renders/([^/]+)$");
    private static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).build();
    private static final String NOTE = "DEV_ONLY deterministic 3D rig render encoded as lossy H.264 plus a float32 GLB; no "
            + "quality, rights, approval or production claim";

    private static final Logger log = LoggerFactory.getLogger(MediaDevRigRoutes.class);

    private final MediaDevRigRuntime rig;
    private final MediaRuntime runtime;
    private final MediaDevProjectTimelineRuntime projects;
    private final RegistrationContextResolver registrationContextResolver;
    private final ReadWorkspaceResolver readWorkspaceResolver;

    @FunctionalInterface
    interface RegistrationContextResolver {
        MediaDevProjectRenderRuntime.RegistrationContext resolve(
                HttpExchange exchange, String tenantId, String principalId, String requestId);
    }

    @FunctionalInterface
    interface ReadWorkspaceResolver {
        String resolve(HttpExchange exchange, String tenantId, String principalId, String manifestArtifactId);
    }

    MediaDevRigRoutes(MediaDevRigRuntime rig, MediaRuntime runtime, MediaDevProjectTimelineRuntime projects,
                      RegistrationContextResolver registrationContextResolver,
                      ReadWorkspaceResolver readWorkspaceResolver) {
        this.rig = rig;
        this.runtime = runtime;
        this.projects = projects;
        this.registrationContextResolver = registrationContextResolver;
        this.readWorkspaceResolver = readWorkspaceResolver;
    }

    MediaDevRigRoutes(MediaDevRigRuntime rig, MediaRuntime runtime,
                      RegistrationContextResolver registrationContextResolver,
                      ReadWorkspaceResolver readWorkspaceResolver) {
        this(rig, runtime, null, registrationContextResolver, readWorkspaceResolver);
    }

    static boolean handles(String path) {
        return path.equals(STATUS) || path.equals(RENDERS) || path.startsWith(RENDERS + "/")
                || path.equals(OPERATION_BINDINGS);
    }

    void handle(HttpExchange exchange, String path, String method, String tenantId, String principalId, int maxBody,
                MediaDevCreativeOutputRoutes.Responder out) throws IOException {
        try {
            dispatch(exchange, path, method, tenantId, principalId, maxBody, out);
        } catch (MediaDevRenderAdmission.CapacityExhaustedException failure) {
            out.error(exchange, 429, MediaDevRenderAdmission.CAPACITY_CODE,
                    "DEV_ONLY rig-render capacity is exhausted; retry the same requestId after the Retry-After delay",
                    Map.of("scope", failure.scope()));
        } catch (MediaDevProjectRenderRuntime.SourceVersionUnavailableException failure) {
            runtime.recordDeniedRequest();
            out.error(exchange, 404, "SOURCE_VERSION_NOT_FOUND",
                    "The exact texture asset artifact version is not available to this DEV_ONLY principal", Map.of());
        } catch (MediaDevSimulationRuntime.SimulationWorkspaceAuthorityUnavailableException failure) {
            out.error(exchange, 503, "WORKSPACE_AUTHORITY_UNAVAILABLE",
                    "The rig render workspace could not be verified", Map.of());
        } catch (MediaDevRigRuntime.RigRefusedException failure) {
            if (failure.status() == 403) runtime.recordDeniedRequest();
            out.error(exchange, failure.status(), failure.code(), failure.getMessage(), failure.details());
        } catch (MediaDevRigRuntime.RigCancelledException failure) {
            out.error(exchange, 409, "RIG_RENDER_CANCELLED",
                    "The render was cancelled before artifact registration; retry the same requestId to render again",
                    Map.of("outcome", "CANCELLED"));
        } catch (MediaDevRigRuntime.RigOutcomeUnknownException failure) {
            out.error(exchange, 503, "RIG_OUTCOME_UNKNOWN",
                    "The render process did not finish; its outcome is UNKNOWN and nothing was registered. "
                            + "Retry the same requestId",
                    Map.of("outcome", "UNKNOWN"));
        } catch (MediaDevRequestLedger.LedgerRefusedException failure) {
            out.error(exchange, failure.status(), failure.code(), failure.getMessage(), failure.details());
        } catch (MediaDevRigRuntime.RigRequestReusedException failure) {
            out.error(exchange, 409, "RIG_REQUEST_ID_REUSED",
                    "requestId was already used with a different rig render request", Map.of());
        } catch (MediaDevRigRuntime.RigRegistrationFailedException failure) {
            out.error(exchange, 502, "RIG_OUTPUT_REGISTRATION_FAILED",
                    "Artifact registration is unconfirmed; outputs may already exist. Retry the identical request with "
                            + "the same requestId; matching registered outputs will be reused",
                    Map.of());
        } catch (IllegalArgumentException | IllegalStateException | SecurityException handled) {
            throw handled; // mapped to 400/409/403 by the host handler
        } catch (RuntimeException unexpected) {
            log.error("DEV rig request failed unexpectedly", unexpected);
            throw unexpected;
        }
    }

    private void dispatch(HttpExchange exchange, String path, String method, String tenantId, String principalId,
                          int maxBody, MediaDevCreativeOutputRoutes.Responder out) throws IOException {
        if (STATUS.equals(path)) {
            if (!"GET".equals(method)) { notAllowed(exchange, "GET", out); return; }
            out.json(exchange, 200, rig.status());
            return;
        }
        Matcher cancel = CANCEL.matcher(path);
        if (cancel.matches()) {
            if (!"POST".equals(method)) { notAllowed(exchange, "POST", out); return; }
            if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, MediaDevOnlyRoutePermissions.JOB_CANCEL)) {
                runtime.recordDeniedRequest();
                out.error(exchange, 403, "JOB_CANCEL_PERMISSION_REQUIRED",
                        "DEV_ONLY job cancellation permission is required", Map.of());
                return;
            }
            String requestId = MediaDevDubSupport.boundedId(pathSegment(cancel.group(1)), "requestId");
            var context = registrationContextResolver.resolve(exchange, tenantId, principalId, requestId);
            MediaDevRenderCancellation.CancelResult result = rig.cancel(context, requestId);
            if (result == null) {
                out.error(exchange, 404, "RIG_RENDER_NOT_IN_FLIGHT",
                        "No cancellable rig render with this requestId is running for this workspace and principal",
                        Map.of());
                return;
            }
            if (result == MediaDevRenderCancellation.CancelResult.COMMITTING) {
                out.error(exchange, 409, "RIG_RENDER_COMMITTING",
                        "Artifact registration has started; cancellation is too late and the render must be read back",
                        Map.of("outcome", "COMMITTING"));
                return;
            }
            out.json(exchange, 200, Map.of("requestId", requestId, "cancelRequested", true, "scope", "DEV_ONLY"));
            return;
        }
        if (OPERATION_BINDINGS.equals(path)) {
            if (!"POST".equals(method)) { notAllowed(exchange, "POST", out); return; }
            if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")
                    || !MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:create")) {
                runtime.recordDeniedRequest();
                out.error(exchange, 403, "ARTIFACT_PERMISSION_REQUIRED",
                        "DEV_ONLY artifact read and create permissions are required for canonical rig execution", Map.of());
                return;
            }
            Map<String, Object> body = requestBody(exchange, maxBody);
            requireKeys(body, Set.of("requestId", "projectRevision", "rigSpec", "animationIntent"),
                    Set.of("encoder", "assetBindings"), "rig operation-binding request");
            String animationIntent = animationIntent(body.get("animationIntent"));
            int crf = encoderCrf(body);
            if (!(body.get("requestId") instanceof String requestId)) {
                throw new IllegalArgumentException("requestId must be a string");
            }
            var context = registrationContextResolver.resolve(exchange, tenantId, principalId, requestId);
            context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
            ResolvedRigInput input = resolveRigInput(context, body.get("projectRevision"), body.get("rigSpec"),
                    animationIntent, body);
            MediaDevRigRuntime.CanonicalOperationResponse binding = rig.bindCanonicalOperation(context,
                    new MediaDevRigRuntime.RenderRequest(requestId, input.spec(), crf, input.projectBinding(), null,
                            input.projectRevisionRevalidator()));
            out.json(exchange, binding.httpStatus(), binding.body());
            return;
        }
        if (RENDERS.equals(path)) {
            if (!"POST".equals(method)) { notAllowed(exchange, "POST", out); return; }
            if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")
                    || !MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:create")) {
                runtime.recordDeniedRequest();
                out.error(exchange, 403, "ARTIFACT_PERMISSION_REQUIRED",
                        "DEV_ONLY artifact read and create permissions are required for rig renders", Map.of());
                return;
            }
            Map<String, Object> body = requestBody(exchange, maxBody);
            if (body.containsKey("spec")) {
                requireKeys(body, Set.of("requestId", "spec"), Set.of("encoder"), "rig render request");
                throw new MediaDevRigRuntime.RigRefusedException(422, "RIG_PROJECT_BINDING_REQUIRED",
                        "the DEV rig GLB renderer requires a current project revision and exact registered source versions",
                        Map.of());
            }
            requireKeys(body, Set.of("requestId", "projectRevision", "rigSpec", "animationIntent"),
                    Set.of("encoder", "assetBindings"), "project-bound rig render request");
            int crf = encoderCrf(body);
            if (!(body.get("requestId") instanceof String requestId)) {
                throw new IllegalArgumentException("requestId must be a string");
            }
            var registrationContext = registrationContextResolver.resolve(exchange, tenantId, principalId, requestId);
            registrationContext.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
            String animationIntent = animationIntent(body.get("animationIntent"));
            ResolvedRigInput input = resolveRigInput(registrationContext, body.get("projectRevision"),
                    body.get("rigSpec"), animationIntent, body);
            MediaDevRigRuntime.Render render = rig.render(registrationContext,
                    new MediaDevRigRuntime.RenderRequest(requestId, input.spec(), crf, input.projectBinding(), null,
                            input.projectRevisionRevalidator()));
            out.json(exchange, render.replayed() ? 200 : 201, view(render));
            return;
        }
        Matcher one = RENDER.matcher(path);
        if (one.matches()) {
            if (!"GET".equals(method)) { notAllowed(exchange, "GET", out); return; }
            if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")) {
                runtime.recordDeniedRequest();
                out.error(exchange, 403, "ARTIFACT_PERMISSION_REQUIRED",
                        "DEV_ONLY artifact read permission is required", Map.of());
                return;
            }
            String manifestArtifactId = pathSegment(one.group(1));
            String workspaceId = readWorkspaceResolver.resolve(exchange, tenantId, principalId, manifestArtifactId);
            var found = rig.reopenInWorkspace(tenantId, principalId, manifestArtifactId, workspaceId);
            if (found.isEmpty()) {
                out.error(exchange, 404, "RIG_RENDER_NOT_FOUND",
                        "Rig render is not available in this tenant and owner scope", Map.of());
                return;
            }
            out.json(exchange, 200, view(found.get()));
            return;
        }
        out.error(exchange, 404, "NOT_FOUND", "Rig route not found", Map.of());
    }

    private record ResolvedRigInput(Object spec, MediaDevRigRuntime.ProjectBinding projectBinding,
                                    MediaDevRigRuntime.ProjectRevisionRevalidator projectRevisionRevalidator) { }

    private static Map<String, Object> requestBody(HttpExchange exchange, int maxBody) throws IOException {
        try {
            Map<String, Object> body = JSON.readValue(MediaHttpHandler.boundedBody(exchange, maxBody, false),
                    new TypeReference<Map<String, Object>>() { });
            if (body == null) throw MediaDevRigSpec.invalid("$", "the request body is required");
            return body;
        } catch (tools.jackson.core.JacksonException malformed) {
            throw MediaDevRigSpec.invalid("$", "the request body is not a valid JSON object");
        }
    }

    private static int encoderCrf(Map<String, Object> body) {
        int crf = MediaDevRigRuntime.DEFAULT_CRF;
        if (body.containsKey("encoder")) {
            if (!(body.get("encoder") instanceof Map<?, ?> encoder)) {
                throw MediaDevRigSpec.invalid("$.encoder", "encoder must be an object");
            }
            for (Object key : encoder.keySet()) {
                if (!"crf".equals(key)) throw MediaDevRigSpec.invalid("$.encoder." + key, "is not a known field");
            }
            if (encoder.containsKey("crf")) {
                if (!(encoder.get("crf") instanceof Integer || encoder.get("crf") instanceof Long)) {
                    throw MediaDevRigSpec.invalid("$.encoder.crf", "crf must be an integer");
                }
                crf = (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE,
                        ((Number) encoder.get("crf")).longValue()));
            }
        }
        return crf;
    }

    private ResolvedRigInput resolveRigInput(MediaDevProjectRenderRuntime.RegistrationContext context,
                                             Object rawProjectRevision, Object rawRigSpec,
                                             String animationIntent, Map<String, Object> requestBody) throws IOException {
        if (projects == null) {
            throw new MediaDevRigRuntime.RigRefusedException(503, "RIG_PROJECT_AUTHORITY_UNAVAILABLE",
                    "the existing project timeline owner is unavailable", Map.of());
        }
        Map<String, Object> projectRevision = object(rawProjectRevision, "projectRevision");
        requireKeys(projectRevision, Set.of("projectId", "revisionId"), Set.of(), "projectRevision");
        String projectId = opaqueId(projectRevision.get("projectId"), "projectRevision.projectId");
        String revisionId = opaqueId(projectRevision.get("revisionId"), "projectRevision.revisionId");
        Map<String, Object> rigSpecRef = object(rawRigSpec, "rigSpec");
        requireKeys(rigSpecRef, Set.of("artifactId", "versionId"), Set.of(), "rigSpec");
        String rigSpecArtifactId = opaqueId(rigSpecRef.get("artifactId"), "rigSpec.artifactId");
        String rigSpecVersionId = opaqueVersion(rigSpecRef.get("versionId"), "rigSpec.versionId");

        final Project project;
        final Revision revision;
        try {
            project = projects.project(context.tenantId(), context.principalId(), projectId);
            if (!context.tenantId().equals(project.tenantId())
                    || !context.principalId().equals(project.ownerPrincipalId())
                    || !context.workspaceId().equals(project.workspaceId())) {
                throw notFoundProject();
            }
            if (!revisionId.equals(project.headRevisionId())) {
                throw new MediaDevRigRuntime.RigRefusedException(409, "RIG_PROJECT_REVISION_STALE",
                        "the requested project revision is not the current project head", Map.of());
            }
            revision = projects.revision(context.tenantId(), context.principalId(), projectId, revisionId);
        } catch (MediaDevRigRuntime.RigRefusedException refusal) {
            throw refusal;
        } catch (RuntimeException unavailable) {
            if (unavailable instanceof com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectNotFoundException) {
                throw notFoundProject();
            }
            throw new MediaDevRigRuntime.RigRefusedException(503, "RIG_PROJECT_AUTHORITY_UNAVAILABLE",
                    "the requested current project revision could not be read", Map.of());
        }
        if (!context.tenantId().equals(revision.tenantId()) || !projectId.equals(revision.projectId())
                || !revisionId.equals(revision.revisionId())) throw notFoundProject();

        MediaArtifact rigSpec = exactProjectArtifact(context, rigSpecArtifactId, rigSpecVersionId);
        rig.requireRigSpecProcessingRights(context, rigSpec);
        if (!"application/json".equalsIgnoreCase(rigSpec.contentType())
                || rigSpec.sizeBytes() > MediaDevRigRuntime.MAX_DOCUMENT_BYTES) {
            throw new MediaDevRigRuntime.RigRefusedException(422, "RIG_SPEC_ARTIFACT_UNSUPPORTED",
                    "the exact registered rig specification must be a bounded application/json artifact", Map.of());
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream((int) Math.max(1, rigSpec.sizeBytes()));
        final com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactContentReadReceipt readReceipt;
        try {
            readReceipt = runtime.copyArtifactContent(context.tenantId(), context.principalId(), rigSpecArtifactId,
                    ArtifactVersion.fromSha256(rigSpec.sha256()), bytes,
                    MediaDevRigRuntime.MAX_DOCUMENT_BYTES).orElse(null);
        } catch (IOException | RuntimeException unavailable) {
            throw new MediaDevRigRuntime.RigRefusedException(503, "RIG_SPEC_SOURCE_UNAVAILABLE",
                    "the exact registered rig specification bytes could not be read", Map.of());
        }
        if (readReceipt == null || bytes.size() != rigSpec.sizeBytes()
                || !rigSpec.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(bytes.toByteArray()))) {
            throw new MediaDevRigRuntime.RigRefusedException(404, "RIG_SPEC_SOURCE_NOT_FOUND",
                    "the exact registered rig specification version is not available", Map.of());
        }
        final Map<String, Object> spec;
        final MediaDevRigSpec.Parsed parsed;
        try {
            Map<String, Object> original = JSON.readValue(bytes.toByteArray(), new TypeReference<Map<String, Object>>() { });
            spec = bindProjectAssets(context.tenantId(), original, requestBody);
            parsed = MediaDevRigSpec.parse(context.tenantId(), spec);
        } catch (tools.jackson.core.JacksonException malformed) {
            throw MediaDevRigSpec.invalid("$", "the registered rig specification is not a valid JSON object");
        }

        List<MediaDevRigRuntime.ExactSourceVersion> sources = new ArrayList<>();
        sources.add(exactSource(rigSpec));
        for (MediaDevRigSpec.AssetRef assetRef : parsed.assets()) {
            MediaArtifact texture = exactProjectArtifact(context, assetRef.artifactId(), assetRef.artifactVersionId());
            sources.add(exactSource(texture));
        }
        Set<String> revisionSources = new HashSet<>();
        for (TimelineSnapshot timeline : revision.timelines()) {
            for (Clip clip : timeline.graph().clips()) {
                SourceVersion source = clip.source();
                revisionSources.add(source.artifactId() + "\u0000" + source.artifactVersionId());
            }
        }
        for (MediaDevRigRuntime.ExactSourceVersion source : sources) {
            if (!revisionSources.contains(source.artifactId() + "\u0000" + source.versionId())) {
                throw new MediaDevRigRuntime.RigRefusedException(409, "RIG_PROJECT_SOURCE_MISMATCH",
                        "the current project revision does not contain every exact rig input version", Map.of());
            }
        }
        String revisionDigest = immutableRevisionDigest(revision);
        MediaDevRigRuntime.ProjectBinding binding = new MediaDevRigRuntime.ProjectBinding(context.tenantId(), projectId,
                revisionId, revisionDigest, animationIntent,
                "sha256:" + MediaDevProjectRenderRuntime.sha256Hex(animationIntent.getBytes(StandardCharsets.UTF_8)),
                sources.getFirst(), sources);
        return new ResolvedRigInput(spec, binding, expected -> revalidateProjectRevision(context, expected));
    }

    /** Resolves explicit project asset slots without changing the registered source specification. */
    static Map<String, Object> bindProjectAssets(String tenant, Map<String, Object> original,
                                                 Map<String, Object> requestBody) {
        MediaDevRigSpec.Parsed parsed = MediaDevRigSpec.parse(tenant, original);
        boolean supplied = requestBody.containsKey("assetBindings");
        if (!supplied) {
            if (parsed.assets().stream().anyMatch(a -> a.artifactId().startsWith("project-binding:")
                    || a.artifactVersionId().startsWith("project-binding:"))) {
                throw MediaDevRigSpec.invalid("$.assetBindings", "explicit project asset bindings are required");
            }
            return original;
        }
        Map<String, Object> bindings = object(requestBody.get("assetBindings"), "assetBindings");
        Set<String> slots = new HashSet<>();
        for (var asset : parsed.assets()) slots.add(asset.id());
        if (slots.isEmpty() || !bindings.keySet().equals(slots)) {
            throw MediaDevRigSpec.invalid("$.assetBindings", "must bind exactly the declared asset slots");
        }
        List<Map<String, Object>> assets = new ArrayList<>();
        Set<MediaArtifactVersionReference> distinct = new HashSet<>();
        for (var asset : parsed.assets()) {
            String placeholder = "project-binding:" + asset.id();
            if (!placeholder.equals(asset.artifactId()) || !placeholder.equals(asset.artifactVersionId())) {
                throw MediaDevRigSpec.invalid(asset.path(), "only explicit project binding placeholders may be substituted");
            }
            Map<String, Object> binding = object(bindings.get(asset.id()), "assetBindings." + asset.id());
            requireKeys(binding, Set.of("artifactId", "versionId"), Set.of(), "asset binding");
            String id = opaqueId(binding.get("artifactId"), "assetBindings." + asset.id() + ".artifactId");
            String version = opaqueVersion(binding.get("versionId"), "assetBindings." + asset.id() + ".versionId");
            if (!distinct.add(new MediaArtifactVersionReference(id, version))) {
                throw MediaDevRigSpec.invalid("$.assetBindings", "asset bindings must identify distinct versions");
            }
            assets.add(Map.of("id", asset.id(), "artifactId", id, "artifactVersionId", version));
        }
        Map<String, Object> resolved = new LinkedHashMap<>(original);
        resolved.put("assets", assets);
        return resolved;
    }

    private void revalidateProjectRevision(MediaDevProjectRenderRuntime.RegistrationContext context,
                                           MediaDevRigRuntime.ProjectBinding expected) {
        if (projects == null) {
            throw new MediaDevRigRuntime.RigRefusedException(503, "RIG_PROJECT_AUTHORITY_UNAVAILABLE",
                    "the current project revision could not be revalidated", Map.of());
        }
        if (!context.tenantId().equals(expected.tenantId())) throw notFoundProject();
        final Project project;
        try {
            project = projects.project(context.tenantId(), context.principalId(), expected.projectId());
        } catch (com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectNotFoundException missing) {
            throw notFoundProject();
        } catch (RuntimeException unavailable) {
            throw new MediaDevRigRuntime.RigRefusedException(503, "RIG_PROJECT_AUTHORITY_UNAVAILABLE",
                    "the current project revision could not be revalidated", Map.of());
        }
        if (!context.tenantId().equals(project.tenantId())
                || !context.principalId().equals(project.ownerPrincipalId())
                || !context.workspaceId().equals(project.workspaceId())) {
            throw notFoundProject();
        }
        if (!expected.revisionId().equals(project.headRevisionId())) throw staleProjectRevision();

        final Revision revision;
        try {
            revision = projects.revision(context.tenantId(), context.principalId(), expected.projectId(),
                    expected.revisionId());
        } catch (com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectNotFoundException missing) {
            throw staleProjectRevision();
        } catch (RuntimeException unavailable) {
            throw new MediaDevRigRuntime.RigRefusedException(503, "RIG_PROJECT_AUTHORITY_UNAVAILABLE",
                    "the exact immutable project revision could not be revalidated", Map.of());
        }
        if (!context.tenantId().equals(revision.tenantId())
                || !expected.projectId().equals(revision.projectId())
                || !expected.revisionId().equals(revision.revisionId())) {
            throw staleProjectRevision();
        }
        if (!expected.revisionDigest().equals(immutableRevisionDigest(revision))) throw staleProjectRevision();
    }

    static String immutableRevisionDigest(Revision revision) {
        try {
            Object canonicalRevision = JSON.readValue(JSON.writeValueAsBytes(revision), Object.class);
            return "sha256:" + MediaDevProjectRenderRuntime.sha256Hex(
                    com.ghatana.media.runtime.MediaJobRequestFingerprint.canonicalJson(canonicalRevision));
        } catch (tools.jackson.core.JacksonException unavailable) {
            throw new MediaDevRigRuntime.RigRefusedException(503, "RIG_PROJECT_AUTHORITY_UNAVAILABLE",
                    "the complete immutable project revision could not be fingerprinted", Map.of());
        }
    }

    private static MediaDevRigRuntime.RigRefusedException staleProjectRevision() {
        return new MediaDevRigRuntime.RigRefusedException(409, "RIG_PROJECT_REVISION_STALE",
                "the requested project revision is no longer the exact current project head", Map.of());
    }

    private MediaArtifact exactProjectArtifact(MediaDevProjectRenderRuntime.RegistrationContext context,
                                               String artifactId, String versionId) {
        MediaArtifact artifact = runtime.artifact(context.tenantId(), context.principalId(),
                new MediaArtifactVersionReference(artifactId, versionId)).orElse(null);
        if (artifact == null || !artifactId.equals(artifact.artifactId()) || !versionId.equals(artifact.versionId())) {
            throw new MediaDevRigRuntime.RigRefusedException(404, "RIG_SOURCE_VERSION_NOT_FOUND",
                    "an exact project source artifact version is not available", Map.of());
        }
        final String workspaceId;
        try {
            workspaceId = runtime.artifactWorkspaceId(context.tenantId(), context.principalId(), artifactId, versionId)
                    .orElse(null);
        } catch (RuntimeException unavailable) {
            throw new MediaDevRigRuntime.RigRefusedException(503, "RIG_SOURCE_WORKSPACE_UNAVAILABLE",
                    "the exact source workspace could not be confirmed", Map.of());
        }
        if (!context.workspaceId().equals(workspaceId)) {
            throw new MediaDevRigRuntime.RigRefusedException(404, "RIG_SOURCE_VERSION_NOT_FOUND",
                    "an exact project source artifact version is not available", Map.of());
        }
        return artifact;
    }

    private static MediaDevRigRuntime.ExactSourceVersion exactSource(MediaArtifact artifact) {
        return new MediaDevRigRuntime.ExactSourceVersion(artifact.tenantId(), artifact.artifactId(), artifact.versionId(),
                artifact.sha256(), artifact.contentType(), artifact.sizeBytes());
    }

    private static MediaDevRigRuntime.RigRefusedException notFoundProject() {
        return new MediaDevRigRuntime.RigRefusedException(404, "RIG_PROJECT_NOT_FOUND",
                "the project revision is not available in this owner and workspace", Map.of());
    }

    private static Map<String, Object> object(Object value, String field) {
        if (!(value instanceof Map<?, ?> raw)) throw MediaDevRigSpec.invalid("$." + field, field + " must be an object");
        Map<String, Object> copy = new LinkedHashMap<>();
        raw.forEach((key, item) -> {
            if (!(key instanceof String name)) throw MediaDevRigSpec.invalid("$." + field, field + " keys must be strings");
            copy.put(name, item);
        });
        return copy;
    }

    private static String opaqueId(Object value, String field) {
        if (!(value instanceof String text) || !text.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw MediaDevRigSpec.invalid("$." + field, field + " must be a bounded opaque identifier");
        }
        return text;
    }

    private static String opaqueVersion(Object value, String field) {
        if (!(value instanceof String text) || !text.matches("[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}")) {
            throw MediaDevRigSpec.invalid("$." + field, field + " must be a bounded opaque version ID");
        }
        return text;
    }

    private static String animationIntent(Object value) {
        if (!(value instanceof String text) || text.isBlank()
                || text.codePointCount(0, text.length()) > 4096) {
            throw MediaDevRigSpec.invalid("$.animationIntent",
                    "animationIntent must contain 1-4096 Unicode code points");
        }
        return text;
    }

    private static Map<String, Object> view(MediaDevRigRuntime.Render render) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("schema", MediaDevRigRuntime.SCHEMA);
        view.put("scope", "DEV_ONLY");
        view.put("renderId", render.manifest().artifactId());
        view.put("video", artifactView(render.video()));
        view.put("glb", artifactView(render.glb()));
        view.put("manifestArtifact", artifactView(render.manifest()));
        view.put("manifest", render.manifestDocument());
        view.put("videoLineage", render.videoLineage());
        view.put("glbLineage", render.glbLineage());
        view.put("replayed", render.replayed());
        view.put("note", NOTE);
        return view;
    }

    private static Map<String, Object> artifactView(MediaArtifact artifact) {
        return Map.of(
                "artifactId", artifact.artifactId(),
                "artifactVersionId", artifact.versionId(),
                "contentType", artifact.contentType(),
                "sizeBytes", artifact.sizeBytes(),
                "sha256", artifact.sha256(),
                "artifactPath", "/api/v1/artifacts/" + artifact.artifactId());
    }

    private static void requireKeys(Map<String, Object> value, Set<String> required, Set<String> optional, String field) {
        for (String key : required) {
            if (!value.containsKey(key)) throw MediaDevRigSpec.invalid("$." + key, "is required");
        }
        for (String key : value.keySet()) {
            if (!required.contains(key) && !optional.contains(key)) {
                throw MediaDevRigSpec.invalid("$." + key, field + " has no field " + key);
            }
        }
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
