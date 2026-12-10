package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeOperationSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeOperationStageSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeOperationStageResult;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeOutputSlot;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeOutputVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeInputVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.sun.net.httpserver.HttpExchange;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DEV_ONLY deterministic 2D animation routes (outside the canonical manifest/OpenAPI):
 * {@code GET /dev/v1/animations/status}, {@code POST /dev/v1/animations/renders} and
 * {@code GET /dev/v1/animations/renders/{renderId}} (the render id is the manifest artifact id), and
 * {@code POST /dev/v1/animations/renders/{requestId}/cancel}. Permissions are
 * {@code media:project:dev:write|read} plus {@code media:artifact:read} (and {@code media:artifact:create} for the
 * POST). The acting principal is the authenticated caller; no body field names one. The MP4 is read back through the
 * existing exact-version {@code GET /dev/v1/artifacts/{id}/content} route (Range supported).
 */
final class MediaDevAnimationRoutes {
    static final String STATUS = "/dev/v1/animations/status";
    static final String RENDERS = "/dev/v1/animations/renders";
    private static final Pattern COMPOSITED_VIDEO = Pattern.compile(
            "^/dev/v1/projects/([^/]+)/revisions/([^/]+)/animation-output$");
    private static final Pattern COMPOSITED_VIDEO_RESULT = Pattern.compile(
            "^/dev/v1/animation-jobs/([^/]+)/result$");
    private static final Pattern CANCEL = Pattern.compile("^/dev/v1/animations/renders/([^/]+)/cancel$");
    private static final Pattern RENDER = Pattern.compile("^/dev/v1/animations/renders/([^/]+)$");
    private static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    private static final String NOTE = "DEV_ONLY deterministic 2D render encoded as lossy H.264; no quality, rights, "
            + "approval or production claim";

    private static final Logger log = LoggerFactory.getLogger(MediaDevAnimationRoutes.class);

    private final MediaDevAnimationRuntime animation;
    private final MediaRuntime runtime;
    private final MediaDevProjectTimelineRuntime projects;
    private final RegistrationContextResolver registrationContextResolver;

    @FunctionalInterface
    interface RegistrationContextResolver {
        MediaDevProjectRenderRuntime.RegistrationContext resolve(
                HttpExchange exchange, String tenantId, String principalId, String requestId);
    }

    MediaDevAnimationRoutes(MediaDevAnimationRuntime animation, MediaRuntime runtime,
                            RegistrationContextResolver registrationContextResolver) {
        this(animation, runtime, null, registrationContextResolver);
    }

    MediaDevAnimationRoutes(MediaDevAnimationRuntime animation, MediaRuntime runtime,
                            MediaDevProjectTimelineRuntime projects,
                            RegistrationContextResolver registrationContextResolver) {
        this.animation = animation;
        this.runtime = runtime;
        this.projects = projects;
        this.registrationContextResolver = registrationContextResolver;
    }

    static boolean handles(String path) {
        return path.equals(STATUS) || path.equals(RENDERS) || path.startsWith(RENDERS + "/")
                || COMPOSITED_VIDEO.matcher(path).matches() || COMPOSITED_VIDEO_RESULT.matcher(path).matches();
    }

    void handle(HttpExchange exchange, String path, String method, String tenantId, String principalId, int maxBody,
                MediaDevCreativeOutputRoutes.Responder out) throws IOException {
        try {
            dispatch(exchange, path, method, tenantId, principalId, maxBody, out);
        } catch (MediaDevRenderAdmission.CapacityExhaustedException failure) {
            out.error(exchange, 429, MediaDevRenderAdmission.CAPACITY_CODE,
                    "DEV_ONLY animation capacity is exhausted; retry the same requestId after the Retry-After delay",
                    Map.of("scope", failure.scope()));
        } catch (MediaDevProjectRenderRuntime.SourceVersionUnavailableException failure) {
            runtime.recordDeniedRequest();
            out.error(exchange, 404, "SOURCE_VERSION_NOT_FOUND",
                    "The exact asset artifact version is not available to this DEV_ONLY principal", Map.of());
        } catch (MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException failure) {
            boolean denied = failure instanceof MediaHttpHandler.WorkspaceProducerAuthorityDeniedException;
            if (denied) runtime.recordDeniedRequest();
            out.error(exchange, denied ? 403 : 503,
                    denied ? "WORKSPACE_ACCESS_DENIED" : "WORKSPACE_AUTHORITY_UNAVAILABLE",
                    denied ? "Current workspace membership does not authorize this operation"
                            : "Current producer or output registration authority is unavailable", Map.of());
        } catch (MediaDevAnimationRuntime.AnimationRefusedException failure) {
            if (failure.status() == 403) runtime.recordDeniedRequest();
            out.error(exchange, failure.status(), failure.code(), failure.getMessage(), failure.details());
        } catch (MediaDevAnimationRuntime.AnimationCancelledException failure) {
            out.error(exchange, 409, "ANIMATION_RENDER_CANCELLED",
                    "The render was cancelled before artifact registration; retry the same requestId to render again",
                    Map.of("outcome", "CANCELLED"));
        } catch (MediaDevAnimationRuntime.AnimationOutcomeUnknownException failure) {
            out.error(exchange, 503, "ANIMATION_OUTCOME_UNKNOWN",
                    "The render process did not finish; its outcome is UNKNOWN and nothing was registered. "
                            + "Retry the same requestId",
                    Map.of("outcome", "UNKNOWN"));
        } catch (MediaDevRequestLedger.LedgerRefusedException failure) {
            out.error(exchange, failure.status(), failure.code(), failure.getMessage(), failure.details());
        } catch (MediaDevAnimationRuntime.AnimationRequestReusedException failure) {
            out.error(exchange, 409, "ANIMATION_REQUEST_ID_REUSED",
                    "requestId was already used with a different animation request", Map.of());
        } catch (MediaDevAnimationRuntime.AnimationRegistrationFailedException failure) {
            out.error(exchange, 502, "ANIMATION_OUTPUT_REGISTRATION_FAILED",
                    "Output registration could not be confirmed; one or more outputs may already be registered. "
                            + "Retry the same requestId; matching registered outputs are reused", Map.of());
        } catch (MediaRuntime.CreativeOperationStoreUnavailableException failure) {
            out.error(exchange, 503, "ANIMATION_JOB_STORE_UNAVAILABLE",
                    "A durable Media job and lifecycle store is required before animation rendering can start", Map.of());
        } catch (IllegalArgumentException | IllegalStateException | SecurityException handled) {
            throw handled; // mapped to 400/409/403 by the host handler
        } catch (RuntimeException unexpected) {
            log.error("DEV animation request failed unexpectedly", unexpected);
            throw unexpected;
        }
    }

    private void dispatch(HttpExchange exchange, String path, String method, String tenantId, String principalId,
                          int maxBody, MediaDevCreativeOutputRoutes.Responder out) throws IOException {
        if (STATUS.equals(path)) {
            if (!"GET".equals(method)) { notAllowed(exchange, "GET", out); return; }
            out.json(exchange, 200, animation.status());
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
            MediaDevRenderCancellation.CancelResult result = animation.cancel(context, requestId);
            if (result == null) {
                out.error(exchange, 404, "ANIMATION_RENDER_NOT_IN_FLIGHT",
                        "No cancellable animation render with this requestId is running for this workspace and principal",
                        Map.of());
                return;
            }
            if (result == MediaDevRenderCancellation.CancelResult.COMMITTING) {
                out.error(exchange, 409, "ANIMATION_RENDER_COMMITTING",
                        "Artifact registration has started; cancellation is too late and the render must be read back",
                        Map.of("outcome", "COMMITTING"));
                return;
            }
            out.json(exchange, 200, Map.of("requestId", requestId, "cancelRequested", true, "scope", "DEV_ONLY"));
            return;
        }
        Matcher operation = COMPOSITED_VIDEO.matcher(path);
        if (operation.matches()) {
            if (!"POST".equals(method)) { notAllowed(exchange, "POST", out); return; }
            if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")
                    || !MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:create")) {
                runtime.recordDeniedRequest();
                out.error(exchange, 403, "ARTIFACT_PERMISSION_REQUIRED",
                        "DEV_ONLY artifact read and create permissions are required for animation output", Map.of());
                return;
            }
            if (projects == null) {
                out.error(exchange, 503, "ANIMATION_PROJECT_AUTHORITY_UNAVAILABLE",
                        "the DEV_ONLY project revision authority is unavailable", Map.of());
                return;
            }
            Map<String, Object> body;
            try {
                body = JSON.readValue(MediaHttpHandler.boundedBody(exchange, maxBody, false),
                        new TypeReference<Map<String, Object>>() { });
            } catch (tools.jackson.core.JacksonException malformed) {
                throw MediaDevAnimationSpec.invalid("$", "the request body is not a valid JSON object");
            }
            if (body == null) throw MediaDevAnimationSpec.invalid("$", "the request body is required");
            requireKeys(body, Set.of("requestId", "input1", "input2", "parameters"), Set.of(),
                    "composited-video operation request");
            if (!(body.get("requestId") instanceof String requestId)) {
                throw MediaDevAnimationSpec.invalid("$.requestId", "requestId must be a string");
            }
            Map<String, Object> input1 = mapField(body.get("input1"), "$.input1");
            requireKeys(input1, Set.of("artifactType", "payload"), Set.of(), "animation scene input");
            if (!"versioned-animation-scene".equals(input1.get("artifactType"))) {
                throw MediaDevAnimationSpec.invalid("$.input1.artifactType", "must be versioned-animation-scene");
            }
            Map<String, Object> scenePayload = mapField(input1.get("payload"), "$.input1.payload");
            requireKeys(scenePayload, Set.of("artifactId", "versionId"),
                    Set.of("sourceRef", "declaredMediaType", "declaredByteLength"), "versioned animation scene");
            if (!(scenePayload.get("artifactId") instanceof String sceneId)
                    || !(scenePayload.get("versionId") instanceof String sceneVersion)) {
                throw MediaDevAnimationSpec.invalid("$.input1.payload", "artifactId and versionId must be strings");
            }
            String exactSceneRef = sceneId + "@" + sceneVersion;
            if (scenePayload.containsKey("sourceRef")
                    && !exactSceneRef.equals(scenePayload.get("sourceRef"))) {
                throw new MediaDevAnimationRuntime.AnimationRefusedException(409,
                        "ANIMATION_SCENE_REFERENCE_MISMATCH",
                        "sourceRef must identify the exact input artifact version", Map.of());
            }
            String declaredMediaType = null;
            if (scenePayload.containsKey("declaredMediaType")) {
                if (!(scenePayload.get("declaredMediaType") instanceof String mediaType)) {
                    throw MediaDevAnimationSpec.invalid("$.input1.payload.declaredMediaType", "must be a string");
                }
                declaredMediaType = mediaType;
            }
            Long declaredByteLength = null;
            if (scenePayload.containsKey("declaredByteLength")) {
                Object length = scenePayload.get("declaredByteLength");
                if (!(length instanceof Integer || length instanceof Long) || ((Number) length).longValue() < 0) {
                    throw MediaDevAnimationSpec.invalid("$.input1.payload.declaredByteLength", "must be a non-negative integer");
                }
                declaredByteLength = ((Number) length).longValue();
            }
            Map<String, Object> input2 = mapField(body.get("input2"), "$.input2");
            requireKeys(input2, Set.of("artifactType", "payload"), Set.of(), "animation output profile input");
            if (!"requested-output-profile".equals(input2.get("artifactType"))) {
                throw MediaDevAnimationSpec.invalid("$.input2.artifactType", "must be requested-output-profile");
            }
            Map<String, Object> profile = mapField(input2.get("payload"), "$.input2.payload");
            requireKeys(profile, Set.of("profileId", "profileVersion"), Set.of(), "requested animation profile");
            if (!(profile.get("profileId") instanceof String profileId)
                    || !(profile.get("profileVersion") instanceof String profileVersion)
                    || !animation.supportsOutputProfile(profileId, profileVersion)) {
                throw new MediaDevAnimationRuntime.AnimationRefusedException(422, "ANIMATION_PROFILE_UNSUPPORTED",
                        "the requested animation profile is not available in DEV_ONLY", Map.of());
            }
            if (!(body.get("parameters") instanceof Map<?, ?> parameters) || !parameters.isEmpty()) {
                throw MediaDevAnimationSpec.invalid("$.parameters", "the selected operation accepts no additional parameters");
            }
            var context = registrationContextResolver.resolve(exchange, tenantId, principalId, requestId);
            String projectId = pathSegment(operation.group(1));
            String projectRevisionId = pathSegment(operation.group(2));
            animation.requireProjectSceneBinding(context, projectId, projectRevisionId, sceneId, sceneVersion);
            MediaDevAnimationRuntime.VersionedScene scene = animation.readVersionedScene(context, sceneId, sceneVersion,
                    declaredMediaType, declaredByteLength);
            submitCompositedVideo(exchange, out, context, requestId, projectId, projectRevisionId, scene);
            return;
        }
        Matcher resultPath = COMPOSITED_VIDEO_RESULT.matcher(path);
        if (resultPath.matches()) {
            if (!"GET".equals(method)) { notAllowed(exchange, "GET", out); return; }
            if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")) {
                runtime.recordDeniedRequest();
                out.error(exchange, 403, "ARTIFACT_PERMISSION_REQUIRED",
                        "DEV_ONLY artifact read permission is required", Map.of());
                return;
            }
            String jobId = pathSegment(resultPath.group(1));
            ProcessingJob job = runtime.job(tenantId, principalId, jobId).orElse(null);
            if (job == null || job.jobType() != com.ghatana.media.runtime.MediaRuntimeContracts.JobType.RENDER
                    || !MediaDevAnimationRuntime.COMPOSITED_VIDEO_OPERATION.equals(job.canonicalTargetOperationRef())) {
                out.error(exchange, 404, "ANIMATION_JOB_NOT_FOUND",
                        "composited animation job is not available in this tenant and owner scope", Map.of());
                return;
            }
            var context = registrationContextResolver.resolve(exchange, tenantId, principalId, job.requestId());
            var snapshot = runtime.creativeOperationSnapshot(tenantId, principalId, context.workspaceId(), jobId)
                    .orElse(null);
            if (snapshot == null || job.status() != JobStatus.COMPLETED) {
                out.error(exchange, job.status() == JobStatus.OUTCOME_UNKNOWN ? 503 : 409,
                        job.status() == JobStatus.OUTCOME_UNKNOWN ? "ANIMATION_OUTCOME_UNKNOWN" : "ANIMATION_JOB_NOT_COMPLETE",
                        "the canonical animation job has no readable completed result", Map.of("jobId", jobId,
                                "status", job.status().name()));
                return;
            }
            Map<String, Object> result = verifiedCompletedResult(context, job, snapshot);
            out.json(exchange, 200, jobResponse(job, result));
            return;
        }
        if (RENDERS.equals(path)) {
            if (!"POST".equals(method)) { notAllowed(exchange, "POST", out); return; }
            if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")
                    || !MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:create")) {
                runtime.recordDeniedRequest();
                out.error(exchange, 403, "ARTIFACT_PERMISSION_REQUIRED",
                        "DEV_ONLY artifact read and create permissions are required for animation renders", Map.of());
                return;
            }
            Map<String, Object> body;
            try {
                body = JSON.readValue(MediaHttpHandler.boundedBody(exchange, maxBody, false),
                        new TypeReference<Map<String, Object>>() { });
            } catch (tools.jackson.core.JacksonException malformed) {
                throw MediaDevAnimationSpec.invalid("$", "the request body is not a valid JSON object");
            }
            if (body == null) throw MediaDevAnimationSpec.invalid("$", "the request body is required");
            requireKeys(body, Set.of("requestId", "spec"), Set.of("encoder"), "animation render request");
            int crf = MediaDevAnimationRuntime.DEFAULT_CRF;
            if (body.containsKey("encoder")) {
                if (!(body.get("encoder") instanceof Map<?, ?> encoder)) {
                    throw MediaDevAnimationSpec.invalid("$.encoder", "encoder must be an object");
                }
                for (Object key : encoder.keySet()) {
                    if (!"crf".equals(key)) throw MediaDevAnimationSpec.invalid("$.encoder." + key, "is not a known field");
                }
                if (encoder.containsKey("crf")) {
                    if (!(encoder.get("crf") instanceof Integer || encoder.get("crf") instanceof Long)) {
                        throw MediaDevAnimationSpec.invalid("$.encoder.crf", "crf must be an integer");
                    }
                    crf = (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, ((Number) encoder.get("crf")).longValue()));
                }
            }
            if (!(body.get("requestId") instanceof String requestId)) {
                throw new IllegalArgumentException("requestId must be a string");
            }
            var registrationContext = registrationContextResolver.resolve(exchange, tenantId, principalId, requestId);
            MediaDevAnimationRuntime.Render render = animation.render(registrationContext,
                    new MediaDevAnimationRuntime.RenderRequest(requestId, body.get("spec"), crf));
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
            var found = animation.reopen(tenantId, principalId, pathSegment(one.group(1)));
            if (found.isEmpty()) {
                out.error(exchange, 404, "ANIMATION_RENDER_NOT_FOUND",
                        "Animation render is not available in this tenant and owner scope", Map.of());
                return;
            }
            out.json(exchange, 200, view(found.get()));
            return;
        }
        out.error(exchange, 404, "NOT_FOUND", "Animation route not found", Map.of());
    }

    private void submitCompositedVideo(HttpExchange exchange, MediaDevCreativeOutputRoutes.Responder out,
            MediaDevProjectRenderRuntime.RegistrationContext context, String requestId, String projectId,
            String projectRevisionId, MediaDevAnimationRuntime.VersionedScene scene) throws IOException {
        List<CreativeInputVersionRef> inputs = animation.preflightCanonicalInputs(context, scene);
        CreativeOperationSubmissionSnapshot snapshot = snapshot(context, requestId, projectId, projectRevisionId,
                scene, inputs, animation.outputProfileId(), animation.outputProfileVersion());
        ProcessingJob job = runtime.createCreativeOperationJob(snapshot, context.authenticatedPrincipal(), context.workspaceId());
        if (job.status() == JobStatus.COMPLETED) {
            var stored = runtime.creativeOperationSnapshot(context.tenantId(), context.principalId(),
                    context.workspaceId(), job.jobId()).orElseThrow(() -> new IllegalStateException(
                            "completed creative job lost its immutable operation snapshot"));
            if (!snapshot.equals(stored)) {
                throw new MediaDevAnimationRuntime.AnimationRequestReusedException();
            }
            out.json(exchange, 200, jobResponse(job, verifiedCompletedResult(context, job, stored)));
            return;
        }
        if (job.status() == JobStatus.OUTCOME_UNKNOWN) {
            out.error(exchange, 503, "ANIMATION_OUTCOME_UNKNOWN",
                    "the canonical animation job has an unresolved outcome; no new render was started",
                    Map.of("jobId", job.jobId(), "status", job.status().name()));
            return;
        }
        if (job.status() == JobStatus.FAILED || job.status() == JobStatus.CANCELLED) {
            out.error(exchange, 409, "ANIMATION_JOB_TERMINAL",
                    "the canonical animation job is terminal and cannot be rendered again",
                    Map.of("jobId", job.jobId(), "status", job.status().name()));
            return;
        }
        boolean newlyAccepted = job.status() == JobStatus.ACCEPTED;
        ProcessingJob observed = job;
        job = runtime.claimCreativeOperationJob(observed).orElse(null);
        if (job == null) {
            ProcessingJob current = runtime.job(context.tenantId(), context.principalId(), observed.jobId())
                    .orElse(observed);
            out.json(exchange, 202, Map.of("job", jobView(current), "result", Map.of("outcome", "PROCESSING")));
            return;
        }
        try {
            if (job.status() != JobStatus.RUNNING) {
                out.json(exchange, 200, Map.of("job", jobView(job), "result", Map.of("outcome", job.status().name())));
                return;
            }
            MediaDevAnimationRuntime.OperationBinding binding = new MediaDevAnimationRuntime.OperationBinding(
                    projectId, projectRevisionId, scene.artifact().artifactId(), scene.artifact().versionId(),
                    scene.artifact().sha256(), animation.outputProfileId(), animation.outputProfileVersion(),
                    snapshot.stages().getFirst().profileConfigurationDigest(), job.jobId());
            MediaDevAnimationRuntime.Render render = animation.render(context,
                    new MediaDevAnimationRuntime.RenderRequest(requestId, scene.spec(),
                            animation.outputProfileCrf(), scene.artifact(), binding));
            Map<String, Object> operationResult = operationResult(render.video(), snapshot);
            CreativeOutputVersionRef output = new CreativeOutputVersionRef("animation-video",
                    "declared-animation-output-artifact", render.video().artifactId(), render.video().versionId(),
                    "sha256:" + render.video().sha256(), render.video().contentType(), render.video().sizeBytes());
            CreativeOperationStageResult stageResult = new CreativeOperationStageResult(
                    MediaDevAnimationRuntime.COMPOSITED_VIDEO_OPERATION, 1L,
                    com.ghatana.media.runtime.MediaRuntimeContracts.CreativeStageDisposition.SUCCEEDED,
                    List.of(output), operationResult);
            job = runtime.completeCreativeOperationJob(job, snapshot, List.of(stageResult));
            var retained = runtime.creativeOperationSnapshot(context.tenantId(), context.principalId(),
                    context.workspaceId(), job.jobId()).orElseThrow(() -> new IllegalStateException(
                            "completed creative job lost its immutable operation snapshot"));
            Map<String, Object> exactResult = verifiedCompletedResult(context, job, retained);
            out.json(exchange, newlyAccepted ? 201 : 200, jobResponse(job, exactResult));
        } catch (MediaDevAnimationRuntime.AnimationCancelledException cancelled) {
            if (job.status() == JobStatus.RUNNING) runtime.retryCreativeOperationJobAfterNoOutput(job);
            throw cancelled;
        } catch (MediaDevAnimationRuntime.AnimationOutcomeUnknownException uncertain) {
            if (job.status() == JobStatus.RUNNING) runtime.markCreativeOperationUnknown(job);
            throw uncertain;
        } catch (MediaDevAnimationRuntime.AnimationRegistrationFailedException ambiguousRegistration) {
            if (job.status() == JobStatus.RUNNING) runtime.releaseCreativeOperationClaimForRecovery(job);
            throw ambiguousRegistration;
        } catch (MediaDevAnimationRuntime.AnimationRefusedException knownFailure) {
            if (job.status() == JobStatus.RUNNING) runtime.failCreativeOperationJob(job, knownFailure.code());
            throw knownFailure;
        } catch (RuntimeException failure) {
            if (job.status() == JobStatus.RUNNING) {
                runtime.releaseCreativeOperationClaimForRecovery(job);
            }
            throw failure;
        }
    }

    private Map<String, Object> verifiedCompletedResult(
            MediaDevProjectRenderRuntime.RegistrationContext context, ProcessingJob job,
            CreativeOperationSubmissionSnapshot snapshot) {
        if (job.status() != JobStatus.COMPLETED || snapshot.stages().size() != 1
                || !MediaDevAnimationRuntime.COMPOSITED_VIDEO_OPERATION.equals(snapshot.operationRef())) {
            throw new IllegalStateException("the requested result is not a completed composited-video operation");
        }
        CreativeOperationStageSnapshot stage = snapshot.stages().getFirst();
        Map<?, ?> binding = stage.binding();
        Map<?, ?> project = requireMap(binding.get("project"), "stored project binding");
        Map<?, ?> sceneBinding = requireMap(binding.get("scene"), "stored scene binding");
        Map<?, ?> profile = requireMap(binding.get("profile"), "stored profile binding");
        String projectId = requireString(project.get("projectId"), "projectId");
        String revisionId = requireString(project.get("revisionId"), "revisionId");
        String sceneId = requireString(sceneBinding.get("artifactId"), "scene artifactId");
        String sceneVersion = requireString(sceneBinding.get("versionId"), "scene versionId");
        animation.requireProjectSceneBinding(context, projectId, revisionId, sceneId, sceneVersion);
        var scene = animation.readVersionedScene(context, sceneId, sceneVersion, null, null);
        List<CreativeInputVersionRef> currentInputs = animation.preflightCanonicalInputs(context, scene);
        CreativeOperationSubmissionSnapshot current = snapshot(context, job.requestId(), projectId, revisionId,
                scene, currentInputs, requireString(profile.get("profileId"), "profileId"),
                requireString(profile.get("profileVersion"), "profileVersion"));
        if (!snapshot.equals(current)) {
            throw new MediaDevAnimationRuntime.AnimationRefusedException(409, "ANIMATION_JOB_BINDING_STALE",
                    "the current scene, profile, project revision or source rights no longer match the accepted job",
                    Map.of("jobId", job.jobId()));
        }
        Object rawResult = job.result().get("creativeOperationResult");
        if (!(rawResult instanceof Map<?, ?> operationResult)
                || !"SUCCEEDED".equals(operationResult.get("outcome"))
                || !(operationResult.get("outputs") instanceof List<?> declaredOutputs)
                || declaredOutputs.size() != 1
                || !(declaredOutputs.getFirst() instanceof Map<?, ?> declared)
                || !"declared-animation-output-artifact".equals(declared.get("artifactType"))
                || !(declared.get("payload") instanceof Map<?, ?> payload)) {
            throw new IllegalStateException("canonical animation job has no exact successful P1 result");
        }
        Object rawStageResults = job.result().get("creativeOperationStageResults");
        if (!(rawStageResults instanceof List<?> stageResults) || stageResults.size() != 1
                || !(stageResults.getFirst() instanceof Map<?, ?> stageResult)
                || !stage.operationRef().equals(stageResult.get("operationRef"))
                || !(stageResult.get("outputs") instanceof List<?> outputs) || outputs.size() != 1
                || !(stageResult.get("operationResult") instanceof Map<?, ?> stageP1Result)
                || !stageP1Result.equals(operationResult)) {
            throw new IllegalStateException("canonical animation job has no exact stage output references");
        }
        CreativeOutputVersionRef exactOutput = outputVersionRef(outputs.getFirst());
        MediaRuntime.validateCreativeOperationResultEnvelope(snapshot, stage,
                new CreativeOperationStageResult(stage.operationRef(), stage.operationVersion(),
                        com.ghatana.media.runtime.MediaRuntimeContracts.CreativeStageDisposition.SUCCEEDED,
                        List.of(exactOutput), mapField(stageP1Result, "$.operationResult")), Map.of());
        if (!exactOutput.artifactType().equals(declared.get("artifactType"))
                || !exactOutput.artifactId().equals(payload.get("artifactId"))
                || !exactOutput.versionId().equals(payload.get("versionId"))
                || !exactOutput.mediaType().equals(payload.get("declaredMediaType"))
                || !(payload.get("declaredByteLength") instanceof Number length)
                || length.longValue() != exactOutput.byteLength()) {
            throw new IllegalStateException("P1 result pointer does not match its exact registered video reference");
        }
        List<?> outputRefs = (List<?>) job.result().get("outputVersionRefs");
        if (outputRefs == null || !outputRefs.contains(exactOutput.artifactId() + "@" + exactOutput.versionId())) {
            throw new IllegalStateException("canonical Media job result omitted its exact output artifact version");
        }
        MediaArtifact artifact = animation.reopenCompositedVideo(context.tenantId(), context.principalId(),
                job.jobId(), exactOutput.artifactId(), exactOutput.versionId())
                .orElseThrow(() -> new IllegalStateException("exact canonical animation output artifact is unavailable"));
        if (!artifact.sha256().equals(exactOutput.sha256().substring("sha256:".length()))
                || artifact.sizeBytes() != exactOutput.byteLength()
                || !artifact.contentType().equalsIgnoreCase(exactOutput.mediaType())
                || !Objects.equals(stage.binding(), artifact.metadata().get("operationBinding"))) {
            throw new IllegalStateException("registered animation output does not match the completed job's exact output ref");
        }
        java.io.ByteArrayOutputStream content = new java.io.ByteArrayOutputStream((int) artifact.sizeBytes());
        try {
            runtime.copyArtifactContent(context.tenantId(), context.principalId(), artifact.artifactId(),
                    ArtifactVersion.fromSha256(artifact.sha256()), content, MediaDevAnimationRuntime.MAX_OUTPUT_BYTES)
                    .orElseThrow(() -> new IllegalStateException("exact animation output bytes are unavailable"));
        } catch (IOException unavailable) {
            throw new IllegalStateException("exact animation output bytes could not be read", unavailable);
        }
        if (content.size() != exactOutput.byteLength()
                || !MediaDevProjectRenderRuntime.sha256Hex(content.toByteArray())
                        .equals(exactOutput.sha256().substring("sha256:".length()))) {
            throw new IllegalStateException("exact animation output bytes do not match the completed job digest");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> immutableCopy = (Map<String, Object>) operationResult;
        return immutableCopy;
    }

    private CreativeOperationSubmissionSnapshot snapshot(
            MediaDevProjectRenderRuntime.RegistrationContext context, String requestId,
            String projectId, String projectRevisionId, MediaDevAnimationRuntime.VersionedScene scene,
            List<CreativeInputVersionRef> inputs, String profileId, String profileVersion) {
        Revision revision = projects.revision(context.tenantId(), context.principalId(), projectId, projectRevisionId);
        String projectDigest = "sha256:" + MediaDevRequestLedger.fingerprint("media.project.revision.v1", json(revision));
        Map<String, Object> profileConfig = animation.outputProfileConfiguration();
        String profileDigest = "sha256:" + MediaDevRequestLedger.fingerprint(
                "media.animation.output-profile.v1", json(profileConfig));
        Map<String, Object> binding = operationBinding(projectId, projectRevisionId, scene.artifact(), profileId,
                profileVersion, profileDigest);
        CreativeOperationStageSnapshot stage = new CreativeOperationStageSnapshot(
                MediaDevAnimationRuntime.COMPOSITED_VIDEO_OPERATION, 1L, inputs,
                profileId, profileVersion, profileDigest, binding,
                List.of(new CreativeOutputSlot("animation-video", "declared-animation-output-artifact", "video/mp4")));
        String requestFingerprint = MediaDevRequestLedger.fingerprint("media.creative.composited-video.v1",
                requestId, context.tenantId(), context.principalId(), context.workspaceId(),
                MediaDevAnimationRuntime.COMPOSITED_VIDEO_OPERATION, 1L, projectId, projectRevisionId,
                projectDigest, json(stage));
        return new CreativeOperationSubmissionSnapshot(CreativeOperationSubmissionSnapshot.VERSION, requestId,
                requestFingerprint, MediaDevAnimationRuntime.COMPOSITED_VIDEO_OPERATION, 1L,
                context.tenantId(), context.principalId(), context.workspaceId(), projectId, projectRevisionId,
                projectDigest, List.of(stage));
    }

    private static Map<String, Object> operationBinding(String projectId, String revisionId, MediaArtifact scene,
            String profileId, String profileVersion, String profileDigest) {
        return Map.of("operationRef", MediaDevAnimationRuntime.COMPOSITED_VIDEO_OPERATION,
                "executionLane", MediaDevAnimationRuntime.COMPOSITED_VIDEO_LANE,
                "project", Map.of("projectId", projectId, "revisionId", revisionId),
                "scene", Map.of("artifactId", scene.artifactId(), "versionId", scene.versionId(),
                        "sha256", scene.sha256()),
                "profile", Map.of("profileId", profileId, "profileVersion", profileVersion,
                        "configurationDigest", profileDigest));
    }

    private static CreativeOutputVersionRef outputVersionRef(Object raw) {
        if (raw instanceof CreativeOutputVersionRef ref) return ref;
        if (!(raw instanceof Map<?, ?> map)
                || !map.keySet().equals(Set.of("slotId", "artifactType", "artifactId", "versionId", "sha256",
                        "mediaType", "byteLength"))) {
            throw new IllegalStateException("creative output version ref is malformed");
        }
        return new CreativeOutputVersionRef(requireString(map.get("slotId"), "output slotId"),
                requireString(map.get("artifactType"), "output artifactType"),
                requireString(map.get("artifactId"), "output artifactId"),
                requireString(map.get("versionId"), "output versionId"),
                requireString(map.get("sha256"), "output SHA-256"),
                requireString(map.get("mediaType"), "output mediaType"),
                ((Number) map.get("byteLength")).longValue());
    }

    private static Map<String, Object> jobResponse(ProcessingJob job, Map<String, Object> result) {
        return Map.of("job", jobView(job), "result", result);
    }

    private static Map<String, Object> jobView(ProcessingJob job) {
        return Map.of("jobId", job.jobId(), "requestId", job.requestId(), "operationRef",
                job.canonicalTargetOperationRef(), "operationVersion", job.canonicalTargetOperationVersion(),
                "status", job.status().name(), "version", job.version());
    }

    private static String json(Object value) {
        try { return JSON.writeValueAsString(value); }
        catch (RuntimeException failure) { throw new IllegalStateException("creative operation binding is not serializable", failure); }
    }

    private static Map<?, ?> requireMap(Object value, String name) {
        if (!(value instanceof Map<?, ?> map)) throw new IllegalStateException(name + " is malformed");
        return map;
    }

    private static String requireString(Object value, String name) {
        if (!(value instanceof String text) || text.isBlank()) throw new IllegalStateException(name + " is malformed");
        return text;
    }

    private static Map<String, Object> view(MediaDevAnimationRuntime.Render render) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("schema", MediaDevAnimationRuntime.SCHEMA);
        view.put("scope", "DEV_ONLY");
        view.put("renderId", render.manifest().artifactId());
        view.put("video", artifactView(render.video()));
        view.put("manifestArtifact", artifactView(render.manifest()));
        view.put("manifest", render.manifestDocument());
        view.put("videoLineage", render.videoLineage());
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

    private static Map<String, Object> operationResult(
            MediaArtifact output, CreativeOperationSubmissionSnapshot snapshot) {
        Map<?, ?> binding = (Map<?, ?>) output.metadata().get("operationBinding");
        CreativeOperationStageSnapshot stage = snapshot.stages().getFirst();
        List<String> sourceRefs = new java.util.ArrayList<>();
        for (CreativeInputVersionRef input : stage.inputs()) {
            sourceRefs.add(input.artifactId() + "@" + input.versionId());
        }
        Map<String, Object> outputPayload = new LinkedHashMap<>();
        outputPayload.put("artifactId", output.artifactId());
        outputPayload.put("versionId", output.versionId());
        outputPayload.put("sourceRef", output.artifactId() + "@" + output.versionId());
        outputPayload.put("declaredMediaType", output.contentType());
        outputPayload.put("declaredByteLength", output.sizeBytes());
        Map<String, Object> provenance = new LinkedHashMap<>();
        provenance.put("operationRef", MediaDevAnimationRuntime.COMPOSITED_VIDEO_OPERATION);
        provenance.put("observedAt", Instant.now().toString());
        provenance.put("sourceRefs", List.copyOf(sourceRefs));
        provenance.put("inputDigest", stage.inputs().getFirst().sha256());
        provenance.put("outputDigest", "sha256:" + output.sha256());
        provenance.put("profileRef", stage.profileRef() + "@" + stage.profileVersion());
        return Map.of("outcome", "SUCCEEDED", "observedAt", provenance.get("observedAt"),
                "outputs", java.util.List.of(Map.of("artifactType", "declared-animation-output-artifact",
                        "payload", outputPayload)), "provenance", provenance,
                "implementationState", "UNKNOWN", "qualificationState", "NOT_EVALUATED",
                "runtimeAvailability", "UNKNOWN");
    }

    private static Map<String, Object> mapField(Object value, String path) {
        if (!(value instanceof Map<?, ?> raw)) throw MediaDevAnimationSpec.invalid(path, "must be an object");
        Map<String, Object> mapped = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (!(entry.getKey() instanceof String key)) throw MediaDevAnimationSpec.invalid(path, "contains a non-string key");
            mapped.put(key, entry.getValue());
        }
        return mapped;
    }

    private static void requireKeys(Map<String, Object> value, Set<String> required, Set<String> optional, String field) {
        for (String key : required) {
            if (!value.containsKey(key)) throw MediaDevAnimationSpec.invalid("$." + key, "is required");
        }
        for (String key : value.keySet()) {
            if (!required.contains(key) && !optional.contains(key)) {
                throw MediaDevAnimationSpec.invalid("$." + key, field + " has no field " + key);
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
