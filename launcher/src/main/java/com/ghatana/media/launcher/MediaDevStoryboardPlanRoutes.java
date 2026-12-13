package com.ghatana.media.launcher;

import com.ghatana.media.production.timeline.StoryboardPlanner;
import com.ghatana.media.production.timeline.StoryboardSceneGraphResolver;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaJobRequestFingerprint;
import com.ghatana.media.runtime.MediaProjectTimelineContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.sun.net.httpserver.HttpExchange;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Authenticated DEV_ONLY owner action for an immutable, exact-reference storyboard edition. */
final class MediaDevStoryboardPlanRoutes {
    private static final Pattern PATH = Pattern.compile("^/dev/v1/projects/([^/]+)/storyboard-plans$");
    private static final Pattern OPAQUE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$");
    private static final Pattern SEMANTIC = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9.+:-]{0,127}$");
    private static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).build();
    private static final String OPERATION = "media.operation.action.save-storyboard-revision";
    private static final String ACTION = "media.action.save-storyboard-revision";

    private final MediaRuntime runtime;
    private final MediaDevProjectTimelineRuntime projects;

    MediaDevStoryboardPlanRoutes(MediaRuntime runtime, MediaDevProjectTimelineRuntime projects) {
        this.runtime = java.util.Objects.requireNonNull(runtime, "runtime");
        this.projects = java.util.Objects.requireNonNull(projects, "projects");
    }

    static boolean handles(String path) { return PATH.matcher(path).matches(); }

    /** Parses the optional exact ScenePlan-to-Timeline mapping on the existing project-render operation. */
    static MediaDevProjectRenderRuntime.StoryboardRenderBinding parseRenderBinding(Object value) {
        Map<String, Object> binding = object(value, "storyboardRenderBinding");
        requireKeys(binding, Set.of("scenePlanId", "semanticVersion", "gapPolicy", "shotBindings"),
                "storyboardRenderBinding");
        List<MediaDevProjectRenderRuntime.ShotClipBinding> rows = new ArrayList<>();
        for (Object raw : list(binding.get("shotBindings"), "shotBindings")) {
            Map<String, Object> row = object(raw, "shotBindings[]");
            requireKeys(row, Set.of("sceneId", "shotId", "clipId", "layerOrder"), "shotBindings[]");
            rows.add(new MediaDevProjectRenderRuntime.ShotClipBinding(
                    opaque(string(row.get("sceneId"), "sceneId"), "sceneId"),
                    opaque(string(row.get("shotId"), "shotId"), "shotId"),
                    opaque(string(row.get("clipId"), "clipId"), "clipId"),
                    integer(row.get("layerOrder"), "layerOrder")));
        }
        return new MediaDevProjectRenderRuntime.StoryboardRenderBinding(
                opaque(string(binding.get("scenePlanId"), "scenePlanId"), "scenePlanId"),
                semantic(string(binding.get("semanticVersion"), "semanticVersion"), "semanticVersion"),
                string(binding.get("gapPolicy"), "gapPolicy"), rows);
    }

    void handle(HttpExchange exchange, String path, String method, String tenantId, String principalId,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated, int maximumBodyBytes,
            MediaDevCreativeOutputRoutes.Responder out) throws IOException {
        Matcher pathMatch = PATH.matcher(path);
        if (!pathMatch.matches()) {
            error(out, exchange, 404, "NOT_FOUND_IN_CALLER_SCOPE", "Storyboard project is not available", Map.of());
            return;
        }
        if (!"POST".equals(method)) {
            exchange.getResponseHeaders().set("Allow", "POST");
            error(out, exchange, 405, "INVALID_REQUEST", "Method not allowed", Map.of());
            return;
        }
        if (!MediaSecurityFilter.isDevOnlyIdentity(exchange) || !isLoopback(exchange)) {
            runtime.recordDeniedRequest();
            error(out, exchange, 403, "ACCESS_DENIED", "DEV_ONLY storyboard writes are loopback-only", Map.of());
            return;
        }
        if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")) {
            runtime.recordDeniedRequest();
            error(out, exchange, 403, "ACCESS_DENIED", "Current source metadata-read authority is required", Map.of());
            return;
        }
        if (exchange.getRequestURI().getRawQuery() != null) {
            error(out, exchange, 400, "INVALID_REQUEST", "Query parameters are not supported", Map.of());
            return;
        }

        final Request request;
        try {
            String projectId = decodeSegment(pathMatch.group(1));
            if (!OPAQUE.matcher(projectId).matches()) throw new IllegalArgumentException("projectId is invalid");
            Map<String, Object> body = JSON.readValue(MediaHttpHandler.boundedBody(exchange, maximumBodyBytes),
                    new TypeReference<>() { });
            request = parse(projectId, body, tenantId, principalId, authenticated);
        } catch (Refused refused) {
            error(out, exchange, refused.status, refused.code, refused.getMessage(), refused.details);
            return;
        } catch (Exception invalid) {
            error(out, exchange, 400, "INVALID_REQUEST",
                    "Exact target, parent or revision, confirmation, authored draft, and request identity are required",
                    Map.of());
            return;
        }

        try {
            var project = projects.project(tenantId, principalId, request.projectId());
            if (!tenantId.equals(project.tenantId()) || !principalId.equals(project.ownerPrincipalId())
                    || !request.projectId().equals(project.projectId())
                    || !projects.workspaceId(tenantId, principalId).equals(project.workspaceId())) {
                throw new Refused(404, "NOT_FOUND_IN_CALLER_SCOPE", "Storyboard project is not available", Map.of());
            }
            // A retry may arrive after a durable append whose HTTP response was lost. Reconstruct only the
            // deterministic candidate and ask the read-only receipt authority; this path performs no rights
            // assertion and cannot append when the exact request receipt does not already exist.
            StoryboardPlanner replayPlanner = new StoryboardPlanner((actor, source, purpose) ->
                    StoryboardPlanner.SourceDecision.UNKNOWN, projects.storyboardTimelineEngine());
            StoryboardPlanner.ScenePlan replayDraft = replayPlanner.prepareForReceiptLookup(
                    new MediaProjectTimelineContracts.Actor(tenantId, principalId), request.projectId(),
                    request.projectRevisionId(), request.scenePlanId(), request.planSemanticVersion(),
                    request.brief(), request.scenes(), request.storyTimebase(), request.transitions());
            StoryboardPlanner.ScenePlan replayBound = replayPlanner.bind(
                    new MediaProjectTimelineContracts.Actor(tenantId, principalId), replayDraft,
                    request.projectRevisionId(), request.planRef(), request.plannerSceneRefs(), request.timelineRef());
            StoryboardPlanner.SavedPlan replay = projects.findStoryboardReplay(tenantId, principalId, replayBound,
                    request.expectedProjectHeadRevisionId(), request.expectedParentSemanticVersion(), request.requestId());
            if (replay != null) {
                StoryboardPlanner.SavedPlan exact = projects.readStoryboardPlan(tenantId, principalId,
                        request.projectId(), request.scenePlanId(), request.planSemanticVersion());
                if (!replay.equals(exact)) throw new Refused(503, "STORYBOARD_READBACK_MISMATCH",
                        "The exact saved request receipt could not be reconciled", Map.of());
                exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
                exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
                out.json(exchange, 200, response(request, exact));
                return;
            }
            String currentHead = projects.currentRevision(tenantId, principalId, request.projectId()).revisionId();
            if (!request.projectRevisionId().equals(currentHead)) {
                throw new Refused(409, "PROJECT_REVISION_STALE", "The project head changed before storyboard save",
                        Map.of("expectedRevisionId", request.projectRevisionId(), "currentRevisionId", currentHead));
            }
            if (!request.projectRevisionId().equals(request.expectedProjectHeadRevisionId())) {
                throw new Refused(409, "PROJECT_REVISION_STALE", "Expected revision is not the authored ProjectRevision", Map.of());
            }

            List<MediaProjectTimelineContracts.SourceVersion> authoredSources = authoredSources(request);
            authorizeSources(tenantId, principalId, authenticated, project.workspaceId(), request, authoredSources);

            StoryboardSceneGraphResolver.CandidateRequest candidateRequest =
                    new StoryboardSceneGraphResolver.CandidateRequest(request.projectId(), request.projectRevisionId(),
                            request.sceneRefs().stream().map(ref -> new StoryboardSceneGraphResolver.SceneGraphSelector(
                                    request.projectId(), ref.sceneGraphId(), ref.semanticVersion())).toList());
            StoryboardSceneGraphResolver.CandidateResult candidate =
                    projects.resolveStoryboardCandidate(tenantId, principalId, candidateRequest);
            if (candidate.resolution() != StoryboardSceneGraphResolver.Resolution.RESOLVED_EXACT
                    || !candidate.projectRevisionRef().revisionId().equals(request.projectRevisionId())
                    || !candidate.sceneGraphs().stream().map(StoryboardSceneGraphResolver.SceneGraphSnapshot::sceneGraphRef)
                            .toList().equals(request.sceneRefs().stream().map(ref ->
                                    new StoryboardSceneGraphResolver.SceneGraphRef(tenantId, request.projectId(),
                                            ref.sceneGraphId(), ref.semanticVersion())).toList())) {
                int status = candidate.resolution() == StoryboardSceneGraphResolver.Resolution.STALE ? 409
                        : candidate.resolution() == StoryboardSceneGraphResolver.Resolution.NOT_FOUND_IN_CALLER_SCOPE ? 404
                        : 503;
                throw new Refused(status, candidate.resolution().name(),
                        "Exact SceneGraph versions are not all current members of the authored ProjectRevision", Map.of());
            }
            LinkedHashSet<MediaProjectTimelineContracts.SourceVersion> allSources = new LinkedHashSet<>(authoredSources);
            for (StoryboardSceneGraphResolver.SceneGraphSnapshot graph : candidate.sceneGraphs()) {
                for (StoryboardSceneGraphResolver.AssetVersionRef asset : graph.assetVersionRefs()) {
                    var ref = asset.artifactVersionRef();
                    allSources.add(new MediaProjectTimelineContracts.SourceVersion(ref.artifactId(), ref.versionId()));
                }
            }
            authorizeSources(tenantId, principalId, authenticated, project.workspaceId(), request, List.copyOf(allSources));

            StoryboardPlanner.CurrentSourceRights rights = (actor, source, purpose) ->
                    rightsDecision(tenantId, principalId, authenticated, project.workspaceId(), request, source);
            StoryboardPlanner planner = new StoryboardPlanner(rights, projects.storyboardTimelineEngine());
            StoryboardPlanner.ScenePlan draft = planner.prepare(new MediaProjectTimelineContracts.Actor(tenantId, principalId),
                    request.projectId(), request.projectRevisionId(), request.scenePlanId(), request.planSemanticVersion(),
                    request.brief(), request.scenes(), request.storyTimebase(), request.transitions());
            StoryboardPlanner.ScenePlan bound = planner.bind(new MediaProjectTimelineContracts.Actor(tenantId, principalId),
                    draft, request.projectRevisionId(), request.planRef(), request.plannerSceneRefs(), request.timelineRef());

            // Recheck every source and exact graph asset immediately before the durable CAS effect.
            authorizeSources(tenantId, principalId, authenticated, project.workspaceId(), request, List.copyOf(allSources));
            StoryboardPlanner.SavedPlan saved = planner.save(new MediaProjectTimelineContracts.Actor(tenantId, principalId),
                    bound, request.expectedParentSemanticVersion(), request.requestId(), projects.storyboardPlanAuthority());
            StoryboardPlanner.SavedPlan readback = projects.readStoryboardPlan(tenantId, principalId, request.projectId(),
                    request.scenePlanId(), request.planSemanticVersion());
            if (!saved.plan().equals(readback.plan()) || !saved.ownerReceipt().equals(readback.ownerReceipt())
                    || saved.acceptedAt() == null || !saved.acceptedAt().equals(readback.acceptedAt())) {
                throw new Refused(503, "STORYBOARD_READBACK_MISMATCH", "Persisted storyboard readback is not exact", Map.of());
            }
            exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            out.json(exchange, 200, response(request, readback));
        } catch (Refused refused) {
            error(out, exchange, refused.status, refused.code, refused.getMessage(), refused.details);
        } catch (StoryboardPlanner.ScenePlanConflictException | StoryboardPlanner.DuplicateScenePlanVersionException conflict) {
            error(out, exchange, 409, "STORYBOARD_VERSION_STALE", "The project head or storyboard parent changed", Map.of());
        } catch (StoryboardPlanner.SourceRightsDeniedException denied) {
            runtime.recordDeniedRequest();
            error(out, exchange, 403, "STORYBOARD_SOURCE_RIGHTS_DENIED",
                    "Current source rights do not authorize this storyboard reference", Map.of());
        } catch (StoryboardPlanner.SourceAuthorityUnavailableException unavailable) {
            error(out, exchange, 503, "STORYBOARD_SOURCE_AUTHORITY_UNAVAILABLE",
                    "Current source-rights authority is unavailable", Map.of());
        } catch (MediaProjectTimelineContracts.ProjectNotFoundException invisible) {
            error(out, exchange, 404, "NOT_FOUND_IN_CALLER_SCOPE", "Storyboard project is not available", Map.of());
        } catch (MediaProjectTimelineContracts.ProjectAccessDeniedException denied) {
            runtime.recordDeniedRequest();
            error(out, exchange, 403, "ACCESS_DENIED", "Current project authority denied storyboard save", Map.of());
        } catch (RuntimeException unavailable) {
            error(out, exchange, 503, "STORYBOARD_AUTHORITY_UNAVAILABLE",
                    "Current storyboard authority or durable readback is unavailable", Map.of());
        }
    }

    private Request parse(String projectId, Map<String, Object> body, String tenantId, String principalId,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        requireKeys(body, Set.of("operationRef", "actionRef", "requestId", "exactTarget",
                "expectedParentOrRevision", "explicitConfirmation", "payload"), "request");
        if (!OPERATION.equals(string(body.get("operationRef"), "operationRef"))
                || !ACTION.equals(string(body.get("actionRef"), "actionRef"))) throw invalid("wrong action identity");
        String requestId = opaque(string(body.get("requestId"), "requestId"), "requestId");
        if (requestId.length() > 128) throw invalid("requestId is too long");
        if (authenticated == null || !tenantId.equals(authenticated.tenantId())
                || !principalId.equals(authenticated.principalId())) throw new Refused(401, "UNAUTHENTICATED",
                        "Authenticated host identity is required", Map.of());

        Map<String, Object> payload = object(body.get("payload"), "payload");
        requireKeys(payload, Set.of("scenePlanRef", "sceneRefs", "timelineRef", "authoredDraft"), "payload");
        Ref planRef = planRef(payload.get("scenePlanRef"), tenantId, projectId, "payload.scenePlanRef");
        Ref targetRef = planRef(body.get("exactTarget"), tenantId, projectId, "exactTarget");
        if (!planRef.equals(targetRef)) throw invalid("exactTarget must equal payload.scenePlanRef");
        Map<String, Object> confirmation = object(body.get("explicitConfirmation"), "explicitConfirmation");
        requireKeys(confirmation, Set.of("confirmed", "targetRef", "effectDigest"), "explicitConfirmation");
        if (!Boolean.TRUE.equals(confirmation.get("confirmed")) || !targetRef.wire().equals(confirmation.get("targetRef"))) {
            throw new Refused(403, "EXPLICIT_CONFIRMATION_REQUIRED", "Confirmation must bind the exact ScenePlan target", Map.of());
        }
        Map<String, Object> effect = new LinkedHashMap<>(body);
        effect.remove("explicitConfirmation");
        String expectedDigest = digest(MediaJobRequestFingerprint.canonicalJson(effect));
        if (!expectedDigest.equals(confirmation.get("effectDigest"))) {
            throw new Refused(409, "CONFIRMATION_DIGEST_MISMATCH", "Confirmation does not bind the submitted storyboard draft", Map.of());
        }

        Ref parent = genericRef(body.get("expectedParentOrRevision"), tenantId, projectId,
                "expectedParentOrRevision", Set.of("media.domain.project-revision", "media.domain.scene-plan"));
        Map<String, Object> authored = object(payload.get("authoredDraft"), "authoredDraft");
        requireKeys(authored, Set.of("projectRevisionRef", "storyTimebase", "brief", "scenes", "transitionSpecs"),
                "authoredDraft");
        Ref revision = genericRef(authored.get("projectRevisionRef"), tenantId, projectId,
                "authoredDraft.projectRevisionRef", Set.of("media.domain.project-revision"));
        if (parent.objectType().equals("media.domain.project-revision")) {
            if (!parent.identity().get("revisionId").equals(revision.identity().get("revisionId"))) {
                throw invalid("expected ProjectRevision must identify the authored ProjectRevision");
            }
        } else if (!parent.identity().get("scenePlanId").equals(planRef.identity().get("scenePlanId"))
                || parent.identity().get("semanticVersion").equals(planRef.identity().get("semanticVersion"))) {
            throw invalid("expected storyboard parent must identify an earlier edition of this ScenePlan");
        }
        List<StoryboardSceneGraphResolver.SceneGraphSelector> sceneRefs = parseSceneRefs(payload.get("sceneRefs"), tenantId, projectId);
        if (sceneRefs.size() != list(authored.get("scenes"), "authoredDraft.scenes").size()) {
            throw invalid("scene array position must map one-to-one to sceneRefs");
        }
        Ref timelineRef = genericRef(payload.get("timelineRef"), tenantId, projectId,
                "payload.timelineRef", Set.of("media.domain.timeline"));
        StoryboardPlanner.StoryTimebase timebase = parseTimebase(authored.get("storyTimebase"));
        StoryboardPlanner.AuthoredBrief brief = parseBrief(authored.get("brief"), tenantId);
        List<StoryboardPlanner.AuthoredScene> scenes = parseScenes(authored.get("scenes"), tenantId, timebase);
        for (int index = 0; index < scenes.size(); index++) {
            if (scenes.get(index).order() != index) throw invalid("scene order must match its authored array and sceneRefs position");
        }
        List<StoryboardPlanner.TransitionSpec> transitions = parseTransitions(authored.get("transitionSpecs"),
                tenantId, projectId, timebase);
        return new Request(projectId, requestId, targetRef, parent, revision,
                revision.identity().get("revisionId").toString(),
                targetRef.identity().get("scenePlanId").toString(), targetRef.identity().get("semanticVersion").toString(),
                timelineRef, sceneRefs, timebase, brief, scenes, transitions);
    }

    private static StoryboardPlanner.AuthoredBrief parseBrief(Object value, String tenantId) {
        Map<String, Object> brief = object(value, "brief");
        requireKeys(brief, Set.of("briefId", "semanticVersion", "purpose", "narrative", "exactReferences"), "brief");
        return new StoryboardPlanner.AuthoredBrief(string(brief.get("briefId"), "briefId"),
                semantic(string(brief.get("semanticVersion"), "brief.semanticVersion"), "brief.semanticVersion"),
                boundedText(brief.get("purpose"), "brief.purpose", 256),
                boundedText(brief.get("narrative"), "brief.narrative", 16384),
                parseSources(brief.get("exactReferences"), tenantId, "brief.exactReferences", 4096));
    }

    private static List<StoryboardPlanner.AuthoredScene> parseScenes(Object value, String tenantId,
            StoryboardPlanner.StoryTimebase timebase) {
        List<?> rows = list(value, "scenes");
        if (rows.isEmpty() || rows.size() > 256) throw invalid("scenes must contain 1-256 authored rows");
        List<StoryboardPlanner.AuthoredScene> scenes = new ArrayList<>();
        for (int index = 0; index < rows.size(); index++) {
            String path = "scenes[" + index + "]";
            Map<String, Object> scene = object(rows.get(index), path);
            requireKeys(scene, Set.of("sceneId", "order", "intent", "sourceVersionRefs", "interval", "continuity", "shots"), path);
            int order = integer(scene.get("order"), path + ".order");
            String continuityRaw = string(scene.get("continuity"), path + ".continuity");
            StoryboardPlanner.ContinuityDisposition continuity = switch (continuityRaw) {
                case "needs-review" -> StoryboardPlanner.ContinuityDisposition.NEEDS_REVIEW;
                case "unknown" -> StoryboardPlanner.ContinuityDisposition.UNKNOWN;
                case "validated" -> throw invalid(path + ".continuity cannot be caller-asserted validated");
                default -> throw invalid(path + ".continuity is invalid");
            };
            Interval sceneInterval = parseInterval(scene.get("interval"), timebase, path + ".interval");
            List<?> shotRows = list(scene.get("shots"), path + ".shots");
            if (shotRows.isEmpty() || shotRows.size() > 1024) throw invalid(path + ".shots must contain 1-1024 rows");
            List<StoryboardPlanner.ShotInput> shots = new ArrayList<>();
            for (int shotIndex = 0; shotIndex < shotRows.size(); shotIndex++) {
                String shotPath = path + ".shots[" + shotIndex + "]";
                Map<String, Object> shot = object(shotRows.get(shotIndex), shotPath);
                requireKeys(shot, Set.of("shotId", "order", "intent", "sourceVersionRefs", "interval"), shotPath);
                Interval interval = parseInterval(shot.get("interval"), timebase, shotPath + ".interval");
                if (integer(shot.get("order"), shotPath + ".order") != shotIndex) {
                    throw invalid(shotPath + ".order must match its authored array position");
                }
                shots.add(new StoryboardPlanner.ShotInput(string(shot.get("shotId"), shotPath + ".shotId"), shotIndex,
                        boundedText(shot.get("intent"), shotPath + ".intent", 4096), interval.start(), interval.duration(),
                        parseSources(shot.get("sourceVersionRefs"), tenantId, shotPath + ".sourceVersionRefs", 4096)));
            }
            scenes.add(new StoryboardPlanner.AuthoredScene(string(scene.get("sceneId"), path + ".sceneId"), order,
                    boundedText(scene.get("intent"), path + ".intent", 4096), sceneInterval.start(), sceneInterval.duration(),
                    shots, parseSources(scene.get("sourceVersionRefs"), tenantId, path + ".sourceVersionRefs", 4096), continuity));
        }
        return List.copyOf(scenes);
    }

    private static List<StoryboardPlanner.TransitionSpec> parseTransitions(Object value, String tenantId,
            String projectId, StoryboardPlanner.StoryTimebase timebase) {
        List<?> rows = list(value, "transitionSpecs");
        if (rows.size() > 255) throw invalid("transitionSpecs exceeds 255 transitions");
        List<StoryboardPlanner.TransitionSpec> transitions = new ArrayList<>();
        for (int index = 0; index < rows.size(); index++) {
            String path = "transitionSpecs[" + index + "]";
            Map<String, Object> transition = object(rows.get(index), path);
            requireKeys(transition, Set.of("transitionId", "versionId", "fromSceneRef", "toSceneRef", "duration", "kind"), path);
            StoryboardPlanner.SceneGraphRef from = parseGraphRef(transition.get("fromSceneRef"), tenantId, projectId, path + ".fromSceneRef");
            StoryboardPlanner.SceneGraphRef to = parseGraphRef(transition.get("toSceneRef"), tenantId, projectId, path + ".toSceneRef");
            MediaProjectTimelineContracts.RationalTime duration = parseTime(transition.get("duration"), timebase, path + ".duration");
            String kindText = string(transition.get("kind"), path + ".kind");
            StoryboardPlanner.TransitionKind kind = switch (kindText) {
                case "cut" -> StoryboardPlanner.TransitionKind.CUT;
                case "dissolve" -> StoryboardPlanner.TransitionKind.DISSOLVE;
                case "wipe" -> StoryboardPlanner.TransitionKind.WIPE;
                case "other-explicit" -> StoryboardPlanner.TransitionKind.OTHER_EXPLICIT;
                default -> throw invalid(path + ".kind is invalid");
            };
            transitions.add(new StoryboardPlanner.TransitionSpec(string(transition.get("transitionId"), path + ".transitionId"),
                    semantic(string(transition.get("versionId"), path + ".versionId"), path + ".versionId"),
                    from, to, duration, kind));
        }
        return List.copyOf(transitions);
    }

    private static StoryboardPlanner.StoryTimebase parseTimebase(Object value) {
        Map<String, Object> map = object(value, "storyTimebase");
        requireKeys(map, Set.of("clockKind", "clockId", "streamId", "originRef", "secondsPerTick", "originTicks", "unit"),
                "storyTimebase");
        if (!"story".equals(map.get("clockKind")) || !"tick".equals(map.get("unit"))) {
            throw invalid("storyTimebase must use clockKind=story and unit=tick");
        }
        long originTicks = longString(map.get("originTicks"), "storyTimebase.originTicks");
        Map<String, Object> rate = object(map.get("secondsPerTick"), "storyTimebase.secondsPerTick");
        requireKeys(rate, Set.of("numerator", "denominator"), "storyTimebase.secondsPerTick");
        long secondsNumerator = positiveLong(rate.get("numerator"), "storyTimebase.secondsPerTick.numerator");
        long secondsDenominator = positiveLong(rate.get("denominator"), "storyTimebase.secondsPerTick.denominator");
        return new StoryboardPlanner.StoryTimebase(string(map.get("clockId"), "storyTimebase.clockId"),
                string(map.get("streamId"), "storyTimebase.streamId"), string(map.get("originRef"), "storyTimebase.originRef"),
                originTicks, secondsDenominator, secondsNumerator);
    }

    private static Interval parseInterval(Object value, StoryboardPlanner.StoryTimebase base, String path) {
        Map<String, Object> interval = object(value, path);
        requireKeys(interval, Set.of("start", "end"), path);
        MediaProjectTimelineContracts.RationalTime start = parseTime(interval.get("start"), base, path + ".start");
        MediaProjectTimelineContracts.RationalTime end = parseTime(interval.get("end"), base, path + ".end");
        if (end.compareTo(start) <= 0) throw invalid(path + " must be a positive half-open interval");
        long duration;
        try { duration = Math.subtractExact(end.ticks(), start.ticks()); }
        catch (ArithmeticException overflow) { throw invalid(path + " duration is not representable"); }
        if (duration <= 0) throw invalid(path + " duration must be positive");
        return new Interval(start, new MediaProjectTimelineContracts.RationalTime(duration, start.rateNumerator(),
                start.rateDenominator(), start.clock()));
    }

    private static MediaProjectTimelineContracts.RationalTime parseTime(Object value, StoryboardPlanner.StoryTimebase base,
            String path) {
        Map<String, Object> time = object(value, path);
        requireKeys(time, Set.of("clockKind", "clockId", "streamId", "originRef", "ticks", "secondsPerTick"), path);
        if (!"story".equals(time.get("clockKind")) || !base.clockId().equals(time.get("clockId"))
                || !base.streamId().equals(time.get("streamId")) || !base.originRef().equals(time.get("originRef"))) {
            throw invalid(path + " does not match the full STORY clock, stream, and origin identity");
        }
        Map<String, Object> rate = object(time.get("secondsPerTick"), path + ".secondsPerTick");
        requireKeys(rate, Set.of("numerator", "denominator"), path + ".secondsPerTick");
        long secondsNumerator = positiveLong(rate.get("numerator"), path + ".secondsPerTick.numerator");
        long secondsDenominator = positiveLong(rate.get("denominator"), path + ".secondsPerTick.denominator");
        if (java.math.BigInteger.valueOf(secondsNumerator).multiply(java.math.BigInteger.valueOf(base.ticksPerSecondNumerator()))
                        .compareTo(java.math.BigInteger.valueOf(secondsDenominator)
                                .multiply(java.math.BigInteger.valueOf(base.ticksPerSecondDenominator()))) != 0) {
            throw invalid(path + " rational rate does not match the exact STORY timebase");
        }
        long ticks = longString(time.get("ticks"), path + ".ticks");
        if (ticks < 0) throw invalid(path + " ticks must be non-negative for the supported exact time value");
        return new MediaProjectTimelineContracts.RationalTime(ticks, base.ticksPerSecondNumerator(),
                base.ticksPerSecondDenominator(), MediaProjectTimelineContracts.Clock.STORY);
    }

    private static List<StoryboardSceneGraphResolver.SceneGraphSelector> parseSceneRefs(
            Object value, String tenantId, String projectId) {
        List<?> refs = list(value, "sceneRefs");
        if (refs.isEmpty() || refs.size() > 256) throw invalid("sceneRefs must contain 1-256 exact versions");
        List<StoryboardPlanner.SceneGraphRef> parsed = refs.stream()
                .map(ref -> parseGraphRef(ref, tenantId, projectId, "sceneRefs[]")).toList();
        if (parsed.stream().distinct().count() != parsed.size()) throw invalid("sceneRefs must be unique");
        return parsed.stream().map(ref -> new StoryboardSceneGraphResolver.SceneGraphSelector(
                projectId, ref.sceneGraphId(), ref.semanticVersion())).toList();
    }

    private static StoryboardPlanner.SceneGraphRef parseGraphRef(Object value, String tenantId, String projectId, String field) {
        Ref ref = genericRef(value, tenantId, projectId, field, Set.of("media.domain.scene-graph"));
        return new StoryboardPlanner.SceneGraphRef(tenantId, projectId,
                ref.identity().get("sceneGraphId").toString(), ref.identity().get("semanticVersion").toString());
    }

    private static List<MediaProjectTimelineContracts.SourceVersion> parseSources(Object value, String tenantId,
            String field, int maximum) {
        List<?> refs = list(value, field);
        if (refs.isEmpty() || refs.size() > maximum) throw invalid(field + " must contain 1-" + maximum + " exact artifact versions");
        List<MediaProjectTimelineContracts.SourceVersion> sources = new ArrayList<>();
        for (Object raw : refs) {
            Ref ref = genericRef(raw, tenantId, null, field + "[]", Set.of("media.domain.artifact-version"));
            sources.add(new MediaProjectTimelineContracts.SourceVersion(ref.identity().get("artifactId").toString(),
                    ref.identity().get("versionId").toString()));
        }
        if (sources.stream().distinct().count() != sources.size()) throw invalid(field + " must not repeat exact source versions");
        return List.copyOf(sources);
    }

    private static Ref genericRef(Object value, String tenantId, String projectId, String field, Set<String> allowedTypes) {
        Map<String, Object> ref = object(value, field);
        requireKeys(ref, Set.of("objectType", "identity"), field);
        String objectType = string(ref.get("objectType"), field + ".objectType");
        if (!allowedTypes.contains(objectType)) throw invalid(field + " has an unsupported objectType");
        Map<String, Object> identity = object(ref.get("identity"), field + ".identity");
        String expectedKeys = switch (objectType) {
            case "media.domain.project-revision" -> "tenantId,projectId,revisionId";
            case "media.domain.scene-plan" -> "tenantId,projectId,scenePlanId,semanticVersion";
            case "media.domain.scene-graph" -> "tenantId,projectId,sceneGraphId,semanticVersion";
            case "media.domain.timeline" -> "tenantId,projectId,timelineId,semanticVersionId";
            case "media.domain.artifact-version" -> "tenantId,artifactId,versionId";
            default -> throw invalid(field + " has an unsupported reference type");
        };
        requireKeys(identity, Set.of(expectedKeys.split(",")), field + ".identity");
        if (!tenantId.equals(identity.get("tenantId"))) throw invalid(field + " tenant must match authenticated host identity");
        if (projectId != null && identity.containsKey("projectId") && !projectId.equals(identity.get("projectId"))) {
            throw invalid(field + " project must match the path project");
        }
        for (String key : identity.keySet()) {
            String valueText = string(identity.get(key), field + "." + key);
            if (key.equals("semanticVersion") || key.equals("semanticVersionId")) semantic(valueText, field + "." + key);
            else if (key.equals("versionId")) {
                if (!valueText.matches("^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$")) {
                    throw invalid(field + ".versionId is invalid");
                }
            } else opaque(valueText, field + "." + key);
        }
        return new Ref(objectType, identity);
    }

    private static Ref planRef(Object value, String tenantId, String projectId, String field) {
        return genericRef(value, tenantId, projectId, field, Set.of("media.domain.scene-plan"));
    }

    private void authorizeSources(String tenantId, String principalId,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated, String workspaceId,
            Request request, List<MediaProjectTimelineContracts.SourceVersion> sources) {
        for (MediaProjectTimelineContracts.SourceVersion source : sources) {
            StoryboardPlanner.SourceDecision decision = rightsDecision(tenantId, principalId, authenticated,
                    workspaceId, request, new MediaProjectTimelineContracts.SourceVersion(source.artifactId(), source.artifactVersionId()));
            if (decision != StoryboardPlanner.SourceDecision.ELIGIBLE) {
                int status = decision == StoryboardPlanner.SourceDecision.STALE ? 409
                        : decision == StoryboardPlanner.SourceDecision.UNKNOWN ? 503 : 403;
                throw new Refused(status, "STORYBOARD_SOURCE_" + decision.name(),
                        "Current source rights do not admit every exact storyboard reference", Map.of());
            }
        }
    }

    private StoryboardPlanner.SourceDecision rightsDecision(String tenantId, String principalId,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated, String workspaceId,
            Request request, MediaProjectTimelineContracts.SourceVersion source) {
        MediaArtifact artifact;
        String sourceWorkspace;
        try {
            MediaArtifactVersionReference exact = new MediaArtifactVersionReference(source.artifactId(), source.artifactVersionId());
            artifact = runtime.artifact(tenantId, principalId, exact).orElse(null);
            sourceWorkspace = runtime.artifactWorkspaceId(tenantId, principalId, source.artifactId(),
                    source.artifactVersionId()).orElse(null);
        } catch (RuntimeException unavailable) {
            return StoryboardPlanner.SourceDecision.UNKNOWN;
        }
        if (artifact == null || !tenantId.equals(artifact.tenantId()) || !principalId.equals(artifact.principalId())
                || !source.artifactVersionId().equals(artifact.versionId())) return StoryboardPlanner.SourceDecision.MISSING;
        if (sourceWorkspace == null || sourceWorkspace.isBlank()) return StoryboardPlanner.SourceDecision.UNKNOWN;
        MediaSourceAuthorizationContracts.ProjectReferenceBinding binding =
                new MediaSourceAuthorizationContracts.ProjectReferenceBinding(sourceWorkspace, workspaceId,
                        request.projectId(), request.projectRevisionId(), request.projectRevisionId(),
                        request.timelineCanonicalRef().identity().get("timelineId").toString(),
                        request.timelineCanonicalRef().identity().get("semanticVersionId").toString());
        MediaSourceAuthorizationContracts.Decision decision = runtime.authorizeProjectTimelineSourceReference(
                tenantId, principalId, new MediaArtifactVersionReference(source.artifactId(), source.artifactVersionId()),
                binding, authenticated);
        if (decision == null) return StoryboardPlanner.SourceDecision.UNKNOWN;
        return switch (decision.status()) {
            case ALLOWED -> StoryboardPlanner.SourceDecision.ELIGIBLE;
            case STALE -> StoryboardPlanner.SourceDecision.STALE;
            case REVOKED -> StoryboardPlanner.SourceDecision.REVOKED;
            case DENIED -> StoryboardPlanner.SourceDecision.DENIED;
            case UNAVAILABLE -> StoryboardPlanner.SourceDecision.UNKNOWN;
        };
    }

    private static List<MediaProjectTimelineContracts.SourceVersion> authoredSources(Request request) {
        LinkedHashSet<MediaProjectTimelineContracts.SourceVersion> sources = new LinkedHashSet<>();
        request.brief().exactReferences().forEach(sources::add);
        for (StoryboardPlanner.AuthoredScene scene : request.scenes()) {
            sources.addAll(scene.exactSources());
            for (StoryboardPlanner.ShotInput shot : scene.shots()) sources.addAll(shot.exactSources());
        }
        if (sources.isEmpty()) throw invalid("storyboard must contain at least one exact source-version reference");
        return List.copyOf(sources);
    }

    private static Object response(Request request, StoryboardPlanner.SavedPlan saved) {
        Instant observedAt = Instant.now();
        String targetDigest = digest(MediaJobRequestFingerprint.canonicalJson(request.planWireRef()));
        String receiptDigest = digest(request.requestId() + "\u0000" + targetDigest + "\u0000"
                + saved.ownerReceipt() + "\u0000" + saved.acceptedAt());
        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("operationRef", OPERATION); receipt.put("actionRef", ACTION);
        receipt.put("requestId", request.requestId()); receipt.put("targetDigest", targetDigest);
        receipt.put("acceptedAt", saved.acceptedAt().toString()); receipt.put("receiptDigest", receiptDigest);
        receipt.put("storeReceiptRef", saved.ownerReceipt());

        Map<String, Object> persisted = new LinkedHashMap<>();
        persisted.put("scenePlanRef", request.planWireRef());
        persisted.put("projectRevisionRef", canonicalRef("media.domain.project-revision", Map.of(
                "tenantId", request.targetRef().identity().get("tenantId"), "projectId", request.projectId(),
                "revisionId", request.projectRevisionId())));
        persisted.put("storyTimebase", timebaseWire(saved.plan().storyTimebase()));
        persisted.put("brief", briefWire(saved.plan().brief(), request.targetRef().identity().get("tenantId").toString()));
        persisted.put("scenes", scenesWire(saved.plan().scenes(), saved.plan().storyTimebase(),
                request.targetRef().identity().get("tenantId").toString()));
        persisted.put("transitionSpecs", transitionsWire(saved.plan().transitions(), saved.plan().storyTimebase()));
        persisted.put("state", "PERSISTED_DRAFT");

        Map<String, Object> bound = new LinkedHashMap<>();
        bound.put("projectRevisionRef", persisted.get("projectRevisionRef"));
        bound.put("timelineRef", timelineWire(saved.plan().binding().timelineRef()));
        bound.put("orderedSceneRefs", saved.plan().binding().sceneRefs().stream().map(ref -> graphRefWire(ref)).toList());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("operationRef", OPERATION); result.put("actionRef", ACTION); result.put("outcome", "ACKNOWLEDGED");
        result.put("requestId", request.requestId()); result.put("targetRefs", List.of(request.planWireRef()));
        result.put("ownerReceipt", receipt); result.put("persistedEdition", persisted); result.put("boundRefs", bound);
        result.put("observedAt", observedAt.toString());
        return result;
    }

    private static Map<String, Object> timebaseWire(StoryboardPlanner.StoryTimebase timebase) {
        return Map.of("clockKind", "story", "clockId", timebase.clockId(), "streamId", timebase.streamId(),
                "originRef", timebase.originRef(), "secondsPerTick", Map.of("numerator",
                        Long.toString(timebase.ticksPerSecondDenominator()), "denominator",
                        Long.toString(timebase.ticksPerSecondNumerator())), "originTicks",
                Long.toString(timebase.originTicks()), "unit", "tick");
    }

    private static Map<String, Object> briefWire(StoryboardPlanner.AuthoredBrief brief, String tenantId) {
        return Map.of("briefId", brief.briefId(), "semanticVersion", brief.semanticVersion(), "purpose", brief.purpose(),
                "narrative", brief.narrative(), "exactReferences", brief.exactReferences().stream()
                        .map(source -> sourceRefWire(tenantId, source)).toList());
    }

    private static List<Object> scenesWire(List<StoryboardPlanner.PlannedScene> scenes,
            StoryboardPlanner.StoryTimebase timebase, String tenantId) {
        return scenes.stream().<Object>map(scene -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("sceneId", scene.sceneId()); view.put("order", scene.authoredOrder()); view.put("intent", scene.intent());
            view.put("sourceVersionRefs", scene.exactSources().stream().map(source -> sourceRefWire(tenantId, source)).toList());
            view.put("interval", intervalWire(timebase, scene.storyStart(), scene.storyDuration()));
            view.put("continuity", scene.continuityDisposition() == StoryboardPlanner.ContinuityDisposition.NEEDS_REVIEW
                    ? "needs-review" : "unknown");
            view.put("shots", scene.shots().stream().map(shot -> Map.of("shotId", shot.shotId(),
                    "order", shot.authoredOrder(), "intent", shot.intent(),
                    "sourceVersionRefs", shot.exactSources().stream().map(source -> sourceRefWire(tenantId, source)).toList(),
                    "interval", intervalWire(timebase, shot.storyStart(), shot.storyDuration()))).toList());
            return view;
        }).toList();
    }

    private static List<Object> transitionsWire(List<StoryboardPlanner.TransitionSpec> transitions,
            StoryboardPlanner.StoryTimebase timebase) {
        return transitions.stream().<Object>map(transition -> Map.of("transitionId", transition.transitionId(),
                "versionId", transition.semanticVersion(), "fromSceneRef", graphRefWire(transition.fromSceneRef()),
                "toSceneRef", graphRefWire(transition.toSceneRef()), "duration", timeWire(timebase, transition.duration()),
                "kind", switch (transition.kind()) {
                    case CUT -> "cut"; case DISSOLVE -> "dissolve"; case WIPE -> "wipe"; case OTHER_EXPLICIT -> "other-explicit";
                })).toList();
    }

    private static Map<String, Object> intervalWire(StoryboardPlanner.StoryTimebase timebase,
            MediaProjectTimelineContracts.RationalTime start,
            MediaProjectTimelineContracts.RationalTime duration) {
        long endTicks = Math.addExact(start.ticks(), duration.ticks());
        MediaProjectTimelineContracts.RationalTime end = new MediaProjectTimelineContracts.RationalTime(endTicks,
                start.rateNumerator(), start.rateDenominator(), start.clock());
        return Map.of("start", timeWire(timebase, start), "end", timeWire(timebase, end));
    }

    private static Map<String, Object> timeWire(StoryboardPlanner.StoryTimebase timebase,
            MediaProjectTimelineContracts.RationalTime time) {
        if (!timebase.matches(time)) throw new IllegalStateException("persisted time does not match its exact STORY timebase");
        return Map.of("clockKind", "story", "clockId", timebase.clockId(), "streamId", timebase.streamId(),
                "originRef", timebase.originRef(), "ticks", Long.toString(time.ticks()),
                "secondsPerTick", Map.of("numerator", Long.toString(timebase.ticksPerSecondDenominator()),
                        "denominator", Long.toString(timebase.ticksPerSecondNumerator())));
    }

    private static Map<String, Object> timelineWire(StoryboardPlanner.TimelineRef timeline) {
        return canonicalRef("media.domain.timeline", Map.of("tenantId", timeline.tenantId(),
                "projectId", timeline.projectId(), "timelineId", timeline.timelineId(),
                "semanticVersionId", timeline.semanticVersion()));
    }

    private static Map<String, Object> graphRefWire(StoryboardPlanner.SceneGraphRef graph) {
        return canonicalRef("media.domain.scene-graph", Map.of("tenantId", graph.tenantId(),
                "projectId", graph.projectId(), "sceneGraphId", graph.sceneGraphId(),
                "semanticVersion", graph.semanticVersion()));
    }

    private static Map<String, Object> sourceRefWire(String tenantId, MediaProjectTimelineContracts.SourceVersion source) {
        return canonicalRef("media.domain.artifact-version", Map.of("tenantId", tenantId,
                "artifactId", source.artifactId(), "versionId", source.artifactVersionId()));
    }

    private static String digest(String value) {
        return "sha256:" + MediaDevProjectRenderRuntime.sha256Hex(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String decodeSegment(String value) {
        String decoded = URLDecoder.decode(value, StandardCharsets.UTF_8);
        if (decoded.contains("/") || decoded.contains("\\") || decoded.equals(".") || decoded.equals("..")) {
            throw invalid("project path segment is invalid");
        }
        return decoded;
    }

    private static boolean isLoopback(HttpExchange exchange) {
        try {
            InetAddress address = exchange.getRemoteAddress().getAddress();
            return address != null && address.isLoopbackAddress();
        } catch (RuntimeException invalidAddress) { return false; }
    }

    private static void error(MediaDevCreativeOutputRoutes.Responder out, HttpExchange exchange, int status,
            String code, String message, Map<String, ?> details) throws IOException {
        exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        out.error(exchange, status, code, message, details);
    }

    private static Map<String, Object> object(Object value, String field) {
        if (!(value instanceof Map<?, ?> raw)) throw invalid(field + " must be an object");
        Map<String, Object> result = new LinkedHashMap<>();
        raw.forEach((key, item) -> {
            if (!(key instanceof String name)) throw invalid(field + " contains an invalid property name");
            result.put(name, item);
        });
        return result;
    }

    private static List<?> list(Object value, String field) {
        if (!(value instanceof List<?> list)) throw invalid(field + " must be an array");
        return list;
    }

    private static void requireKeys(Map<String, Object> value, Set<String> expected, String field) {
        if (!value.keySet().equals(expected)) throw invalid(field + " fields do not match the exact storyboard action schema");
    }

    private static String string(Object value, String field) {
        if (!(value instanceof String string) || string.isBlank() || !string.equals(string.strip())) {
            throw invalid(field + " must be a nonblank string");
        }
        return string;
    }

    private static String opaque(String value, String field) {
        if (!OPAQUE.matcher(value).matches()) throw invalid(field + " is not a canonical opaque identifier");
        return value;
    }

    private static String semantic(String value, String field) {
        if (!SEMANTIC.matcher(value).matches()) throw invalid(field + " is not a canonical semantic version");
        return value;
    }

    private static String boundedText(Object value, String field, int max) {
        String text = string(value, field);
        if (text.length() > max) throw invalid(field + " exceeds its maximum length");
        return text;
    }

    private static int integer(Object value, String field) {
        long number = longNumber(value, field);
        if (number < 0 || number > Integer.MAX_VALUE) throw invalid(field + " must be a non-negative integer");
        return (int) number;
    }

    private static long positiveLong(Object value, String field) {
        long number = longString(value, field);
        if (number <= 0) throw invalid(field + " must be a positive integer");
        return number;
    }

    private static long longString(Object value, String field) {
        try {
            if (value instanceof String text && text.matches("^(?:0|-?[1-9][0-9]*)$")) return Long.parseLong(text);
        } catch (ArithmeticException | NumberFormatException invalid) {
            throw invalid(field + " must be a signed 64-bit integer");
        }
        throw invalid(field + " must be a signed 64-bit decimal string");
    }

    private static long longNumber(Object value, String field) {
        try {
            if (value instanceof Number number) return new java.math.BigDecimal(number.toString()).longValueExact();
        } catch (ArithmeticException | NumberFormatException invalid) {
            throw invalid(field + " must be an integer");
        }
        throw invalid(field + " must be an integer");
    }

    private static IllegalArgumentException invalid(String message) { return new IllegalArgumentException(message); }

    private static Map<String, Object> canonicalRef(String objectType, Map<String, ?> identity) {
        return Map.of("objectType", objectType, "identity", new LinkedHashMap<>(identity));
    }

    private record Ref(String objectType, Map<String, Object> identity) {
        private Ref { identity = Map.copyOf(identity); }
        Map<String, Object> wire() { return canonicalRef(objectType, identity); }
    }

    private record Interval(MediaProjectTimelineContracts.RationalTime start,
            MediaProjectTimelineContracts.RationalTime duration) { }

    private record Request(String projectId, String requestId, Ref targetRef, Ref expectedParent,
            Ref projectRevisionRef, String projectRevisionId, String scenePlanId, String planSemanticVersion,
            Ref timelineCanonicalRef, List<StoryboardSceneGraphResolver.SceneGraphSelector> sceneRefs,
            StoryboardPlanner.StoryTimebase storyTimebase,
            StoryboardPlanner.AuthoredBrief brief, List<StoryboardPlanner.AuthoredScene> scenes,
            List<StoryboardPlanner.TransitionSpec> transitions) {
        private Request {
            sceneRefs = List.copyOf(sceneRefs); scenes = List.copyOf(scenes); transitions = List.copyOf(transitions);
        }
        String expectedProjectHeadRevisionId() { return projectRevisionId; }
        String expectedParentSemanticVersion() {
            return "media.domain.scene-plan".equals(expectedParent.objectType())
                    ? expectedParent.identity().get("semanticVersion").toString() : null;
        }
        StoryboardPlanner.ScenePlanRef planRef() {
            return new StoryboardPlanner.ScenePlanRef(targetRef.identity().get("tenantId").toString(), projectId,
                    scenePlanId, planSemanticVersion);
        }
        StoryboardPlanner.TimelineRef timelineRef() {
            return new StoryboardPlanner.TimelineRef(timelineCanonicalRef.identity().get("tenantId").toString(), projectId,
                    timelineCanonicalRef.identity().get("timelineId").toString(),
                    timelineCanonicalRef.identity().get("semanticVersionId").toString());
        }
        Map<String, Object> planWireRef() { return targetRef.wire(); }
        Map<String, Object> timelineWireRef() { return timelineCanonicalRef.wire(); }
        List<StoryboardPlanner.SceneGraphRef> plannerSceneRefs() {
            return sceneRefs.stream().map(ref -> new StoryboardPlanner.SceneGraphRef(
                    targetRef.identity().get("tenantId").toString(), projectId,
                    ref.sceneGraphId(), ref.semanticVersion())).toList();
        }
        Map<String, Object> storyTimebaseWire() {
            return Map.of("clockKind", "story", "clockId", storyTimebase.clockId(), "streamId", storyTimebase.streamId(),
                    "originRef", storyTimebase.originRef(), "secondsPerTick", Map.of("numerator",
                            Long.toString(storyTimebase.ticksPerSecondDenominator()), "denominator",
                            Long.toString(storyTimebase.ticksPerSecondNumerator())), "originTicks",
                    Long.toString(storyTimebase.originTicks()), "unit", "tick");
        }
        Map<String, Object> authoredBriefWire() {
            return Map.of("briefId", brief.briefId(), "semanticVersion", brief.semanticVersion(), "purpose", brief.purpose(),
                    "narrative", brief.narrative(), "exactReferences", brief.exactReferences().stream()
                            .map(source -> canonicalRef("media.domain.artifact-version", Map.of("tenantId",
                                    targetRef.identity().get("tenantId"), "artifactId", source.artifactId(),
                                    "versionId", source.artifactVersionId()))).toList());
        }
        List<Object> authoredScenesWire() {
            return scenes.stream().<Object>map(scene -> {
                Map<String, Object> view = new LinkedHashMap<>();
                view.put("sceneId", scene.sceneId()); view.put("order", scene.order()); view.put("intent", scene.intent());
                view.put("sourceVersionRefs", scene.exactSources().stream().map(source -> canonicalRef(
                        "media.domain.artifact-version", Map.of("tenantId", targetRef.identity().get("tenantId"),
                                "artifactId", source.artifactId(), "versionId", source.artifactVersionId()))).toList());
                view.put("interval", intervalWire(scene.storyStart(), scene.storyDuration()));
                view.put("continuity", scene.continuityDisposition() == StoryboardPlanner.ContinuityDisposition.NEEDS_REVIEW
                        ? "needs-review" : "unknown");
                view.put("shots", scene.shots().stream().map(shot -> Map.of("shotId", shot.shotId(), "order", shot.order(),
                        "intent", shot.intent(), "sourceVersionRefs", shot.exactSources().stream().map(source -> canonicalRef(
                                "media.domain.artifact-version", Map.of("tenantId", targetRef.identity().get("tenantId"),
                                        "artifactId", source.artifactId(), "versionId", source.artifactVersionId()))).toList(),
                        "interval", intervalWire(shot.storyStart(), shot.storyDuration()))).toList());
                return view;
            }).toList();
        }
        List<Object> authoredTransitionsWire() {
            return transitions.stream().<Object>map(transition -> Map.of("transitionId", transition.transitionId(),
                    "versionId", transition.semanticVersion(), "fromSceneRef", canonicalRef("media.domain.scene-graph",
                            Map.of("tenantId", transition.fromSceneRef().tenantId(), "projectId", projectId,
                                    "sceneGraphId", transition.fromSceneRef().sceneGraphId(),
                                    "semanticVersion", transition.fromSceneRef().semanticVersion())),
                    "toSceneRef", canonicalRef("media.domain.scene-graph", Map.of("tenantId",
                            transition.toSceneRef().tenantId(), "projectId", projectId,
                            "sceneGraphId", transition.toSceneRef().sceneGraphId(),
                            "semanticVersion", transition.toSceneRef().semanticVersion())),
                    "duration", timeWire(transition.duration()), "kind", switch (transition.kind()) {
                        case CUT -> "cut"; case DISSOLVE -> "dissolve"; case WIPE -> "wipe"; case OTHER_EXPLICIT -> "other-explicit";
                    })).toList();
        }
        private Map<String, Object> intervalWire(MediaProjectTimelineContracts.RationalTime start,
                MediaProjectTimelineContracts.RationalTime duration) {
            long end = Math.addExact(start.ticks(), duration.ticks());
            MediaProjectTimelineContracts.RationalTime endTime = new MediaProjectTimelineContracts.RationalTime(end,
                    start.rateNumerator(), start.rateDenominator(), start.clock());
            return Map.of("start", timeWire(start), "end", timeWire(endTime));
        }
        private Map<String, Object> timeWire(MediaProjectTimelineContracts.RationalTime time) {
            return Map.of("clockKind", "story", "clockId", storyTimebase.clockId(), "streamId", storyTimebase.streamId(),
                    "originRef", storyTimebase.originRef(), "ticks", Long.toString(time.ticks()),
                    "secondsPerTick", Map.of("numerator", Long.toString(storyTimebase.ticksPerSecondDenominator()),
                            "denominator", Long.toString(storyTimebase.ticksPerSecondNumerator())));
        }
    }

    private static final class Refused extends RuntimeException {
        private final int status;
        private final String code;
        private final Map<String, ?> details;
        private Refused(int status, String code, String message, Map<String, ?> details) {
            super(message); this.status = status; this.code = code; this.details = Map.copyOf(details);
        }
    }
}
