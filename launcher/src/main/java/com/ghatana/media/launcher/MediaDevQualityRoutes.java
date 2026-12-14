package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaHeadLedgerContracts.Event;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DEV_ONLY quality-optimization routes (outside the canonical manifest/OpenAPI), J-19:
 * {@code GET /dev/v1/quality/status}, {@code POST /dev/v1/quality/optimizations},
 * {@code GET /dev/v1/quality/optimizations/{reportArtifactId}},
 * {@code POST /dev/v1/quality/optimizations/{reportArtifactId}/local-choice},
 * {@code POST /dev/v1/quality/optimizations/{requestId}/cancel}, {@code GET /dev/v1/quality/lineages/{lineageId}} and
 * {@code POST /dev/v1/quality/lineages/{lineageId}/undo}, plus separate explicit project clip {@code apply} and
 * {@code undo} commands. Quality report and lineage reads, and the local-choice projection, require authenticated
 * DEV_ONLY artifact-read permission; optimization also requires artifact-create. The project follow-up additionally
 * requires current project timeline write membership and fresh exact source-use/PROCESSING checks. The acting principal
 * is always the authenticated caller; no body field names one. The local-choice projection is non-persistent and has
 * no project effect. Every optimization bound is validated during parsing, so an out-of-range request is refused (422
 * {@code QUALITY_PARAMETER_OUT_OF_RANGE}) before source lookup, rights admission or process launch.
 */
final class MediaDevQualityRoutes {
    static final String PREFIX = "/dev/v1/quality/";
    static final String OPTIMIZATIONS = "/dev/v1/quality/optimizations";
    private static final Pattern OPTIMIZATION = Pattern.compile("^/dev/v1/quality/optimizations/([^/]+)$");
    private static final Pattern LOCAL_CHOICE = Pattern.compile("^/dev/v1/quality/optimizations/([^/]+)/local-choice$");
    private static final Pattern CANCEL = Pattern.compile("^/dev/v1/quality/optimizations/([^/]+)/cancel$");
    private static final Pattern LINEAGE = Pattern.compile("^/dev/v1/quality/lineages/([^/]+)$");
    private static final Pattern UNDO = Pattern.compile("^/dev/v1/quality/lineages/([^/]+)/undo$");
    private static final Pattern PROJECT_APPLY = Pattern.compile(
            "^/dev/v1/quality/projects/([^/]+)/timelines/([^/]+)/clips/([^/]+)/apply$");
    private static final Pattern PROJECT_UNDO = Pattern.compile(
            "^/dev/v1/quality/projects/([^/]+)/timelines/([^/]+)/clips/([^/]+)/undo$");
    private static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).build();

    /** Internal transport marker for bytes serialized under the optimizer deadline. */
    record PreSerializedJson(byte[] bytes) { }

    private final MediaDevQualityOptimizationRuntime quality;
    private final MediaRuntime runtime;
    private final RegistrationContextResolver registrationContextResolver;
    private final ProjectTimelineCommands projectTimelineCommands;
    private final MediaDevQualityOptimizationSupervisor supervisor;

    @FunctionalInterface
    interface RegistrationContextResolver {
        MediaDevProjectRenderRuntime.RegistrationContext selectedWorkspace(
                HttpExchange exchange, String tenantId, String principalId, String requestId);
    }

    record ProjectApplyCommand(String expectedHeadRevisionId, String requestId,
                               MediaDevQualityOptimizationRuntime.ProjectApplyInputs inputs) { }

    record ProjectUndoCommand(String expectedHeadRevisionId, String requestId, String applyRevisionId,
                              String previousRevisionId, String applyRequestId,
                              MediaDevQualityOptimizationRuntime.ProjectApplyInputs inputs) { }

    interface ProjectTimelineCommands {
        Map<String, Object> apply(HttpExchange exchange, String tenantId, String principalId, String projectId,
                                  String timelineId, String clipId, ProjectApplyCommand command);
        Map<String, Object> undo(HttpExchange exchange, String tenantId, String principalId, String projectId,
                                 String timelineId, String clipId, ProjectUndoCommand command);
    }

    MediaDevQualityRoutes(MediaDevQualityOptimizationRuntime quality, MediaRuntime runtime) {
        this(quality, runtime, null, null);
    }

    MediaDevQualityRoutes(MediaDevQualityOptimizationRuntime quality, MediaRuntime runtime,
                          RegistrationContextResolver registrationContextResolver) {
        this(quality, runtime, registrationContextResolver, null);
    }

    MediaDevQualityRoutes(MediaDevQualityOptimizationRuntime quality, MediaRuntime runtime,
                          RegistrationContextResolver registrationContextResolver,
                          ProjectTimelineCommands projectTimelineCommands) {
        this(quality, runtime, registrationContextResolver, projectTimelineCommands, null);
    }

    MediaDevQualityRoutes(MediaDevQualityOptimizationRuntime quality, MediaRuntime runtime,
                          RegistrationContextResolver registrationContextResolver,
                          ProjectTimelineCommands projectTimelineCommands,
                          MediaDevQualityOptimizationSupervisor supervisor) {
        this.quality = quality;
        this.runtime = runtime;
        this.registrationContextResolver = registrationContextResolver;
        this.projectTimelineCommands = projectTimelineCommands;
        this.supervisor = supervisor;
    }

    static boolean handles(String path) { return path.startsWith(PREFIX); }

    void handle(HttpExchange exchange, String path, String method, String tenantId, String principalId,
                int maxBody, MediaDevCreativeOutputRoutes.Responder out) throws IOException {
        try {
            dispatch(exchange, path, method, tenantId, principalId, maxBody, out);
        } catch (MediaDevRenderAdmission.CapacityExhaustedException failure) {
            out.error(exchange, 429, MediaDevRenderAdmission.CAPACITY_CODE,
                    "DEV_ONLY quality capacity is exhausted; retry the same requestId after the Retry-After delay",
                    Map.of("scope", failure.scope()));
        } catch (MediaDevQualityOptimizationRuntime.QualityParameterException failure) {
            out.error(exchange, 422, failure.code(), failure.getMessage(), Map.of("parameter", failure.parameter()));
        } catch (MediaDevVideoRuntime.VideoParameterException failure) {
            out.error(exchange, 422, "QUALITY_PARAMETER_OUT_OF_RANGE", failure.getMessage(),
                    Map.of("parameter", failure.parameter()));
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
        } catch (MediaDevProjectRenderRuntime.SourceUseAuthorityUnavailableException failure) {
            out.error(exchange, 503, "SOURCE_USE_AUTHORITY_UNAVAILABLE",
                    "Current project source-use authority is unavailable; no project change was made",
                    Map.of("scope", "DEV_ONLY", "outcome", "UNAVAILABLE"));
        } catch (MediaRuntime.SourceUseAuthorizationException failure) {
            switch (failure.status()) {
                case UNAVAILABLE -> out.error(exchange, 503, "SOURCE_USE_AUTHORITY_UNAVAILABLE",
                        "Current project source-use authority is unavailable; no project change was made",
                        Map.of("scope", "DEV_ONLY", "outcome", "UNAVAILABLE"));
                case STALE -> out.error(exchange, 409, "SOURCE_USE_AUTHORITY_STALE",
                        "Current project source-use authority changed before the project change",
                        Map.of("scope", "DEV_ONLY", "outcome", "STALE"));
                case REVOKED -> out.error(exchange, 403, "SOURCE_USE_REVOKED",
                        "Current project source-use authority does not allow this change",
                        Map.of("scope", "DEV_ONLY", "outcome", "REVOKED"));
                case DENIED -> out.error(exchange, 403, "SOURCE_USE_NOT_AUTHORIZED",
                        "Current project source-use authority does not allow this change",
                        Map.of("scope", "DEV_ONLY", "outcome", "DENIED"));
            }
        } catch (MediaDevVideoRuntime.VideoRightsNotAdmittedException failure) {
            runtime.recordDeniedRequest();
            out.error(exchange, "RIGHTS_AUTHORITY_UNAVAILABLE".equals(failure.code()) ? 503 : 403, failure.code(),
                    "The source version has no current PROCESSING rights and consent admission; nothing was run",
                    Map.of("scope", "PROCESSING", "verdict", failure.resolution().verdict().name(),
                            "artifactId", failure.artifactId(),
                            "reasons", failure.resolution().reasons().stream().map(Enum::name).sorted().toList()));
        } catch (MediaDevQualityOptimizationRuntime.QualityCancelledException failure) {
            out.error(exchange, 409, "OPTIMIZATION_CANCELLED",
                    "The search was cancelled; nothing was registered and the head did not move. "
                            + "Retry the same requestId to run it again",
                    Map.of("outcome", "CANCELLED"));
        } catch (MediaDevVideoRuntime.VideoOutcomeUnknownException failure) {
            out.error(exchange, 503, "OPTIMIZATION_OUTCOME_UNKNOWN",
                    "A video process did not finish; its outcome is UNKNOWN and nothing was registered. "
                            + "Retry the same requestId",
                    Map.of("outcome", "UNKNOWN"));
        } catch (MediaDevQualityOptimizationRuntime.QualityRefusedException failure) {
            out.error(exchange, failure.status(), failure.code(), failure.getMessage(), failure.details());
        } catch (MediaDevVideoRuntime.VideoRefusedException failure) {
            out.error(exchange, failure.status(), failure.code(), failure.getMessage(), failure.details());
        } catch (MediaDevRequestLedger.LedgerRefusedException failure) {
            out.error(exchange, failure.status(), failure.code(), failure.getMessage(), failure.details());
        } catch (MediaDevRequestLedger.OutcomeUnknownException failure) {
            out.error(exchange, 503, "QUALITY_SEARCH_OUTCOME_UNKNOWN", failure.getMessage(),
                    Map.of("outcome", "UNKNOWN", "retrySameRequestId", true));
        } catch (MediaDevVideoRuntime.VideoRequestReusedException failure) {
            out.error(exchange, 409, "QUALITY_REQUEST_ID_REUSED",
                    "requestId was already used with a different optimization request", Map.of());
        } catch (MediaDevVideoRuntime.VideoRegistrationFailedException failure) {
            out.error(exchange, 502, "QUALITY_OUTPUT_REGISTRATION_FAILED",
                    "The output was not registered; retry with the same requestId to resume", Map.of());
        }
    }

    private void dispatch(HttpExchange exchange, String path, String method, String tenantId, String principalId,
                          int maxBody, MediaDevCreativeOutputRoutes.Responder out) throws IOException {
        if ((PREFIX + "status").equals(path)) {
            if (!"GET".equals(method)) { notAllowed(exchange, "GET", out); return; }
            out.json(exchange, 200, quality.status());
            return;
        }
        if (OPTIMIZATIONS.equals(path)) {
            if (!"POST".equals(method)) { notAllowed(exchange, "POST", out); return; }
            if (!artifactPermissions(exchange, out, true)) return;
            Map<String, Object> body = body(exchange, maxBody);
            MediaDevQualityOptimizationRuntime.OptimizeRequest request = parseOptimization(body);
            if (registrationContextResolver == null) {
                throw new MediaHttpHandler.WorkspaceProducerAuthorityUnavailableException();
            }
            if (supervisor != null) {
                MediaDevQualityOptimizationSupervisor.WorkerResponse response = supervisor.execute(exchange,
                        JSON.writeValueAsBytes(body), tenantId, principalId, request.requestId());
                out.json(exchange, response.status(), new PreSerializedJson(response.body()));
                return;
            }
            Duration operationBudget = MediaDevQualityOptimizationRuntime.MAX_SEARCH_DURATION;
            Object delegatedBudget = exchange.getAttribute(MediaDevQualityWorkerGate.REMAINING_NANOS_ATTRIBUTE);
            if (delegatedBudget instanceof MediaDevQualityWorkerGate.Budget budget) {
                long remaining = budget.remainingAt(System.nanoTime());
                if (remaining <= 0) {
                    throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(408,
                            "QUALITY_SEARCH_DEADLINE_EXCEEDED",
                            "the worker's delegated optimization budget elapsed before execution",
                            Map.of("outcome", "NOT_STARTED", "retrySameRequestId", true));
                }
                operationBudget = Duration.ofNanos(remaining);
            }
            MediaDevQualityOptimizationRuntime.Run operationRun = quality.beginRun(tenantId, principalId,
                    request.requestId(), operationBudget);
            try {
                Object cancellation = exchange.getAttribute(
                        MediaDevQualityWorkerGate.CANCELLATION_SIGNAL_ATTRIBUTE);
                if (cancellation instanceof MediaDevQualityWorkerGate.CancellationSignal signal) {
                    signal.bind(operationRun);
                }
                operationRun.requireTime();
                var context = registrationContextResolver.selectedWorkspace(exchange, tenantId, principalId,
                        request.requestId());
                MediaDevQualityOptimizationRuntime.QualityResult result =
                        quality.optimize(context, tenantId, principalId, request, operationRun);
                operationRun.requireTime();
                Map<String, Object> response = view(tenantId, principalId, result, lineageIdOf(body));
                operationRun.requireTime();
                byte[] responseBytes = JSON.writeValueAsBytes(response);
                operationRun.requireTime();
                // The final JDK HttpExchange socket write has no cancellable timeout API. Do not claim a hard
                // end-to-end cap; if it blocks past this fence, recover by requestId replay.
                out.json(exchange, result.replayed() ? 200 : 201, new PreSerializedJson(responseBytes), operationRun);
            } catch (com.ghatana.media.runtime.MediaOperationDeadline.DeadlineExceededException expired) {
                throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(503,
                        "QUALITY_SEARCH_OUTCOME_UNKNOWN",
                        "the optimization completed but its response missed the deadline; retry the same requestId",
                        Map.of("outcome", "UNKNOWN", "retrySameRequestId", true,
                                "endToEndHardCap", false));
            } finally {
                quality.finishRun(tenantId, principalId, request.requestId(), operationRun);
            }
            return;
        }
        Matcher localChoice = LOCAL_CHOICE.matcher(path);
        if (localChoice.matches()) {
            if (!"POST".equals(method)) { notAllowed(exchange, "POST", out); return; }
            if (!artifactPermissions(exchange, out, false)) return;
            Map<String, Object> body = body(exchange, maxBody);
            requireKeys(body, Set.of("reportArtifactVersionId", "choice"), Set.of(), "local successor choice");
            Map<String, Object> receipt = quality.localSuccessorChoice(tenantId, principalId,
                    pathSegment(localChoice.group(1)), string(body.get("reportArtifactVersionId"),
                            "reportArtifactVersionId"), string(body.get("choice"), "choice"));
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            out.json(exchange, 200, receipt);
            return;
        }
        Matcher projectApply = PROJECT_APPLY.matcher(path);
        if (projectApply.matches()) {
            if (!"POST".equals(method)) { notAllowed(exchange, "POST", out); return; }
            if (!artifactPermissions(exchange, out, false)) return;
            Map<String, Object> body = body(exchange, maxBody);
            requireKeys(body, Set.of("expectedHeadRevisionId", "requestId", "choiceReceipt"), Set.of(),
                    "quality project apply request");
            var inputs = quality.bindProjectApplyChoice(tenantId, principalId,
                    object(body.get("choiceReceipt"), "choiceReceipt"));
            if (projectTimelineCommands == null) {
                throw new MediaHttpHandler.WorkspaceProducerAuthorityUnavailableException();
            }
            Map<String, Object> response = projectTimelineCommands.apply(exchange, tenantId, principalId,
                    pathSegment(projectApply.group(1)), pathSegment(projectApply.group(2)),
                    pathSegment(projectApply.group(3)), new ProjectApplyCommand(
                            string(body.get("expectedHeadRevisionId"), "expectedHeadRevisionId"),
                            string(body.get("requestId"), "requestId"), inputs));
            out.json(exchange, Boolean.TRUE.equals(response.get("replayed")) ? 200 : 201, response);
            return;
        }
        Matcher projectUndo = PROJECT_UNDO.matcher(path);
        if (projectUndo.matches()) {
            if (!"POST".equals(method)) { notAllowed(exchange, "POST", out); return; }
            if (!artifactPermissions(exchange, out, false)) return;
            Map<String, Object> body = body(exchange, maxBody);
            requireKeys(body, Set.of("expectedHeadRevisionId", "requestId", "applyRevisionId",
                    "previousRevisionId", "applyRequestId", "choiceReceipt"), Set.of(),
                    "quality project undo request");
            var inputs = quality.bindProjectApplyChoice(tenantId, principalId,
                    object(body.get("choiceReceipt"), "choiceReceipt"));
            if (projectTimelineCommands == null) {
                throw new MediaHttpHandler.WorkspaceProducerAuthorityUnavailableException();
            }
            Map<String, Object> response = projectTimelineCommands.undo(exchange, tenantId, principalId,
                    pathSegment(projectUndo.group(1)), pathSegment(projectUndo.group(2)),
                    pathSegment(projectUndo.group(3)), new ProjectUndoCommand(
                            string(body.get("expectedHeadRevisionId"), "expectedHeadRevisionId"),
                            string(body.get("requestId"), "requestId"), string(body.get("applyRevisionId"), "applyRevisionId"),
                            string(body.get("previousRevisionId"), "previousRevisionId"),
                            string(body.get("applyRequestId"), "applyRequestId"), inputs));
            out.json(exchange, Boolean.TRUE.equals(response.get("replayed")) ? 200 : 201, response);
            return;
        }
        Matcher cancel = CANCEL.matcher(path);
        if (cancel.matches()) {
            if (!"POST".equals(method)) { notAllowed(exchange, "POST", out); return; }
            String requestId = pathSegment(cancel.group(1));
            if (supervisor != null) {
                MediaDevQualityOptimizationSupervisor.WorkerResponse response = supervisor.cancel(exchange,
                        tenantId, principalId, requestId);
                if (response == null) {
                    out.error(exchange, 404, "OPTIMIZATION_NOT_RUNNING",
                            "No search with this requestId is running for this principal", Map.of());
                } else {
                    out.json(exchange, response.status(), new PreSerializedJson(response.body()));
                }
                return;
            }
            if (!quality.cancel(tenantId, principalId, requestId)) {
                out.error(exchange, 404, "OPTIMIZATION_NOT_RUNNING",
                        "No search with this requestId is running for this principal", Map.of());
                return;
            }
            out.json(exchange, 200, Map.of("requestId", requestId, "cancelRequested", true, "scope", "DEV_ONLY"));
            return;
        }
        Matcher optimization = OPTIMIZATION.matcher(path);
        if (optimization.matches()) {
            if (!"GET".equals(method)) { notAllowed(exchange, "GET", out); return; }
            if (!artifactPermissions(exchange, out, false)) return;
            var found = quality.reopenReport(tenantId, principalId, pathSegment(optimization.group(1)));
            if (found.isEmpty()) {
                out.error(exchange, 404, "QUALITY_OUTPUT_NOT_FOUND",
                        "The optimization report is not available in this tenant and owner scope", Map.of());
                return;
            }
            Object lineageId = found.get().reportLineage().get("lineageId");
            out.json(exchange, 200, view(tenantId, principalId, found.get(),
                    lineageId instanceof String text ? text : null));
            return;
        }
        Matcher undo = UNDO.matcher(path);
        if (undo.matches()) {
            if (!"POST".equals(method)) { notAllowed(exchange, "POST", out); return; }
            if (!artifactPermissions(exchange, out, false)) return;
            Map<String, Object> body = body(exchange, maxBody);
            requireKeys(body, Set.of("requestId", "expectedHeadArtifactVersionId"), Set.of(), "undo request");
            String lineageId = pathSegment(undo.group(1));
            var result = quality.undo(tenantId, principalId, lineageId, string(body.get("requestId"), "requestId"),
                    string(body.get("expectedHeadArtifactVersionId"), "expectedHeadArtifactVersionId"));
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("schema", "media.dev.quality-undo.v1");
            view.put("lineageId", lineageId);
            if (result.undone() != null) view.put("undone", MediaDevQualityOptimizationRuntime.eventView(result.undone()));
            view.put("head", MediaDevQualityOptimizationRuntime.eventView(result.head()));
            view.put("undoable", result.state().undoable());
            view.put("replayed", result.replayed());
            view.put("scope", "DEV_ONLY");
            out.json(exchange, result.replayed() ? 200 : 201, view);
            return;
        }
        Matcher lineage = LINEAGE.matcher(path);
        if (lineage.matches()) {
            if (!"GET".equals(method)) { notAllowed(exchange, "GET", out); return; }
            if (!artifactPermissions(exchange, out, false)) return;
            String lineageId = pathSegment(lineage.group(1));
            var found = quality.lineage(tenantId, principalId, lineageId);
            if (found.isEmpty()) {
                out.error(exchange, 404, "QUALITY_LINEAGE_NOT_FOUND", "No such lineage for this principal", Map.of());
                return;
            }
            out.json(exchange, 200, lineageView(found.get()));
            return;
        }
        out.error(exchange, 404, "NOT_FOUND", "Quality route not found", Map.of());
    }

    private boolean artifactPermissions(HttpExchange exchange, MediaDevCreativeOutputRoutes.Responder out,
                                        boolean create) throws IOException {
        if (MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")
                && (!create || MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:create"))) {
            return true;
        }
        runtime.recordDeniedRequest();
        out.error(exchange, 403, "ARTIFACT_PERMISSION_REQUIRED",
                "DEV_ONLY artifact read" + (create ? " and create" : "") + " permissions are required", Map.of());
        return false;
    }

    private static Map<String, Object> body(HttpExchange exchange, int maxBody) throws IOException {
        Map<String, Object> body = JSON.readValue(MediaHttpHandler.boundedBody(exchange, maxBody, false),
                new TypeReference<Map<String, Object>>() { });
        if (body == null) throw new IllegalArgumentException("request body is required");
        return body;
    }

    // ------------------------------------------------------------------ request parsing

    private static String lineageIdOf(Map<String, Object> body) { return (String) body.get("lineageId"); }

    private static MediaDevQualityOptimizationRuntime.OptimizeRequest parseOptimization(Map<String, Object> body) {
        requireKeys(body, Set.of("requestId", "lineageId", "artifactId", "artifactVersionId", "target"),
                Set.of("search", "comparisonBasis", "reference"), "optimization request");
        MediaDevQualityOptimizationRuntime.ComparisonBasis comparisonBasis;
        if (body.containsKey("comparisonBasis")) {
            comparisonBasis = MediaDevQualityOptimizationRuntime.ComparisonBasis.parse(
                    string(body.get("comparisonBasis"), "comparisonBasis"));
        } else if (body.containsKey("reference")) {
            // The original request shape is retained as an independent-reference request.
            comparisonBasis = MediaDevQualityOptimizationRuntime.ComparisonBasis.INDEPENDENT_REFERENCE;
        } else {
            throw new MediaDevQualityOptimizationRuntime.QualityParameterException("comparisonBasis",
                    "comparisonBasis is required when no independent reference is supplied");
        }
        boolean hasReference = body.containsKey("reference");
        if (comparisonBasis == MediaDevQualityOptimizationRuntime.ComparisonBasis.SOURCE_RELATIVE_ENCODING_FIDELITY
                && hasReference) {
            throw new MediaDevQualityOptimizationRuntime.QualityParameterException("reference",
                    "source-relative encoding fidelity must omit the reference field");
        }
        if (comparisonBasis == MediaDevQualityOptimizationRuntime.ComparisonBasis.INDEPENDENT_REFERENCE
                && !hasReference) {
            throw new MediaDevQualityOptimizationRuntime.QualityParameterException("reference",
                    "INDEPENDENT_REFERENCE requires an exact independent reference");
        }
        Map<String, Object> reference = hasReference ? object(body.get("reference"), "reference") : null;
        if (reference != null) {
            requireKeys(reference, Set.of("artifactId", "artifactVersionId", "provenanceRef"), Set.of(), "reference");
        }
        Map<String, Object> target = object(body.get("target"), "target");
        String type = string(target.get("type"), "target.type");
        MediaDevQualityOptimizationRuntime.Target parsed;
        switch (type) {
            case "MIN_BYTES_AT_QUALITY" -> {
                requireKeys(target, Set.of("type", "metric", "minQuality"), Set.of(), "target");
                parsed = new MediaDevQualityOptimizationRuntime.Target(MediaDevQualitySearch.Goal.MIN_BYTES_AT_QUALITY,
                        MediaDevQualityOptimizationRuntime.Metric.parse(string(target.get("metric"), "target.metric")),
                        decimal(target.get("minQuality"), "target.minQuality"), 0);
            }
            case "MAX_QUALITY_UNDER_BYTES" -> {
                requireKeys(target, Set.of("type", "metric", "maxBytes"), Set.of(), "target");
                parsed = new MediaDevQualityOptimizationRuntime.Target(MediaDevQualitySearch.Goal.MAX_QUALITY_UNDER_BYTES,
                        MediaDevQualityOptimizationRuntime.Metric.parse(string(target.get("metric"), "target.metric")),
                        0, whole(target.get("maxBytes"), "target.maxBytes"));
            }
            default -> throw new MediaDevQualityOptimizationRuntime.QualityParameterException("target.type",
                    "target.type must be MIN_BYTES_AT_QUALITY or MAX_QUALITY_UNDER_BYTES");
        }
        int crfMin = MediaDevQualityOptimizationRuntime.DEFAULT_CRF_MIN;
        int crfMax = MediaDevQualityOptimizationRuntime.DEFAULT_CRF_MAX;
        int attempts = MediaDevQualityOptimizationRuntime.DEFAULT_ATTEMPTS;
        if (body.containsKey("search")) {
            Map<String, Object> search = object(body.get("search"), "search");
            requireKeys(search, Set.of(), Set.of("crfMin", "crfMax", "maxAttempts"), "search");
            if (search.containsKey("crfMin")) crfMin = (int) clampedInt(search.get("crfMin"), "search.crfMin");
            if (search.containsKey("crfMax")) crfMax = (int) clampedInt(search.get("crfMax"), "search.crfMax");
            if (search.containsKey("maxAttempts")) attempts = (int) clampedInt(search.get("maxAttempts"), "search.maxAttempts");
        }
        return new MediaDevQualityOptimizationRuntime.OptimizeRequest(string(body.get("requestId"), "requestId"),
                string(body.get("lineageId"), "lineageId"), string(body.get("artifactId"), "artifactId"),
                string(body.get("artifactVersionId"), "artifactVersionId"), comparisonBasis,
                reference == null ? null : new MediaDevQualityOptimizationRuntime.Reference(
                        string(reference.get("artifactId"), "reference.artifactId"),
                        string(reference.get("artifactVersionId"), "reference.artifactVersionId"),
                        string(reference.get("provenanceRef"), "reference.provenanceRef")),
                parsed, crfMin, crfMax, attempts);
    }

    // ------------------------------------------------------------------ response

    private Map<String, Object> view(String tenantId, String principalId,
                                     MediaDevQualityOptimizationRuntime.QualityResult result, String lineageId) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("schema", result.document().getOrDefault("schema", MediaDevQualityOptimizationRuntime.REPORT_SCHEMA));
        view.put("outcome", result.selected() ? "SELECTED" : "ABSTAINED");
        view.put("report", result.document());
        view.put("reportSha256", result.reportLineage().get("reportSha256"));
        view.put("reportArtifact", artifactView(result.report()));
        if (result.reportLineage().get("resourceConsumption") != null) {
            view.put("resourceConsumption", result.reportLineage().get("resourceConsumption"));
        }
        if (result.selected()) {
            Map<String, Object> chosen = new LinkedHashMap<>(artifactView(result.chosen()));
            chosen.put("lineage", result.chosenLineage());
            view.put("chosen", chosen);
        } else {
            view.put("chosen", null);
        }
        if (result.declineCandidate() != null) {
            Map<String, Object> declineCandidate = new LinkedHashMap<>(artifactView(result.declineCandidate()));
            declineCandidate.put("lineage", result.declineCandidateLineage());
            view.put("declineCandidate", declineCandidate);
        } else {
            view.put("declineCandidate", null);
        }
        if (result.applied() != null) view.put("applied", MediaDevQualityOptimizationRuntime.eventView(result.applied()));
        if (lineageId != null) {
            quality.lineage(tenantId, principalId, lineageId, result.operationRun())
                    .ifPresent(found -> view.put("lineage", lineageView(found)));
        }
        view.put("replayed", result.replayed());
        if (result.admission() != null) {
            view.put("admission", Map.of("scope", "PROCESSING", "verdict", result.admission().verdict().name(),
                    "attestationIds", result.admission().attestationIds(),
                    "resolverId", result.admission().resolverId()));
        }
        if (result.referenceAdmission() != null) {
            view.put("referenceAdmission", Map.of("scope", "PROCESSING",
                    "verdict", result.referenceAdmission().verdict().name(),
                    "attestationIds", result.referenceAdmission().attestationIds(),
                    "resolverId", result.referenceAdmission().resolverId()));
        }
        view.put("scope", "DEV_ONLY");
        view.put("note", "DEV_ONLY measured luma SSIM/PSNR of real encodes; an eligible chosen version or an "
                + "ineligible decline-review candidate is a new immutable artifact with no rights attestation of its own; "
                + "only an explicit user action records selection or decline; no perceptual, rights, approval or production claim");
        return view;
    }

    private static Map<String, Object> artifactView(MediaArtifact artifact) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("artifactId", artifact.artifactId());
        view.put("artifactVersionId", artifact.versionId());
        view.put("contentType", artifact.contentType());
        view.put("sizeBytes", artifact.sizeBytes());
        view.put("sha256", artifact.sha256());
        view.put("artifactPath", "/api/v1/artifacts/" + artifact.artifactId());
        return view;
    }

    private static Map<String, Object> lineageView(MediaDevQualityOptimizationRuntime.LineageView found) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("lineageId", found.lineageId());
        Event head = found.state().head().orElseThrow();
        view.put("head", MediaDevQualityOptimizationRuntime.eventView(head));
        view.put("undoable", found.state().undoable());
        List<Map<String, Object>> events = new ArrayList<>();
        for (Event event : found.events()) events.add(MediaDevQualityOptimizationRuntime.eventView(event));
        view.put("events", events);
        return view;
    }

    // ------------------------------------------------------------------ strict JSON helpers

    private static void requireKeys(Map<String, Object> value, Set<String> required, Set<String> optional, String field) {
        if (!value.keySet().containsAll(required)
                || !java.util.stream.Stream.concat(required.stream(), optional.stream())
                        .collect(java.util.stream.Collectors.toSet()).containsAll(value.keySet())) {
            throw new IllegalArgumentException(field + " fields do not match its declared shape");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value, String field) {
        if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException(field + " must be an object");
        return (Map<String, Object>) map;
    }

    private static String string(Object value, String field) {
        if (!(value instanceof String text)) throw new IllegalArgumentException(field + " must be a string");
        return text;
    }

    private static long whole(Object value, String field) {
        if (!(value instanceof Integer || value instanceof Long || value instanceof Short)) {
            throw new IllegalArgumentException(field + " must be an integer");
        }
        return ((Number) value).longValue();
    }

    /** An integer; a value beyond int range is refused as out of range rather than wrapped. */
    private static long clampedInt(Object value, String field) {
        long v = whole(value, field);
        if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
            throw new MediaDevQualityOptimizationRuntime.QualityParameterException(field, field + " is out of range");
        }
        return v;
    }

    private static double decimal(Object value, String field) {
        if (!(value instanceof Number number)) throw new IllegalArgumentException(field + " must be a number");
        return number.doubleValue();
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
