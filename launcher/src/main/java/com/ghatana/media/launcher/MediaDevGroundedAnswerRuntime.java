package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRequestLedgerContracts.OutputRef;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * DEV_ONLY grounded cross-modal answer lane. For one exact video source version it (1) requires current PROCESSING
 * rights, (2) derives the source clock (container start_time and stream timebases) with ffprobe, (3) requires a
 * Document Intelligence result bound to the parent's exact source version and clock before any local model dispatch,
 * (4) runs speech-to-text and vision children whose results repeat that binding, (5) asks Qwen2.5-VL a question
 * constrained to the offered evidence ids, (6) validates every citation server-side and (7) registers the typed
 * result as an immutable artifact through the canonical idempotent upload path.
 *
 * <p>Honesty rules: an uncited, unknown, un-offered or out-of-range citation is flagged and never presented as
 * grounded; a failed child is reported (typed failure by default, partial only when the caller opts in) and its
 * evidence is never invented; a child whose outcome is unknown (sidecar lost mid-run) makes the whole request
 * OUTCOME_UNKNOWN with nothing registered. The Document Intelligence child is UNAVAILABLE until an authenticated DI
 * v1 gateway is wired in this launcher; no local OCR fallback is attempted. Local open-model output; no quality,
 * entailment or production claim.
 *
 * @doc.type class
 * @doc.purpose DEV_ONLY grounded typed answer over exact-source STT and vision evidence with citation validation
 * @doc.layer product
 * @doc.pattern Service
 */
public final class MediaDevGroundedAnswerRuntime {
    public static final String SCHEMA = "media.dev.grounded-answer.v1";
    static final String PROCESSING_PURPOSE =
            com.ghatana.media.runtime.MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE;
    public static final String KIND = "LOCAL_GROUNDED_ANSWER";
    static final int MAX_SOURCE_BYTES = 128 * 1024 * 1024;
    static final int MAX_SCENE_TEXT_CHARS = 8192;
    static final int MAX_SCENE_TEXT_ITEMS = 5000;
    static final int MAX_CHILD_DROPPED_ITEMS = 5000;
    private static final List<String> LINEAGE_KEYS = List.of("groundedSchema", "scope", "kind", "requestId", "source",
            "question", "sourceClockId", "answerStatus", "children", "evidenceCompleteness", "models", "rightsDecision",
            "resultSha256");
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    // ---- seams ----

    /** Staged source and request-scoped decoded frame index (removed afterwards with the staged file tree). */
    static final class Source {
        private final MediaArtifact artifact;
        private final Path file;
        private final AuthenticatedPrincipal authenticatedPrincipal;
        private final String requestId;
        private volatile long[] framePts;

        Source(MediaArtifact artifact, Path file, AuthenticatedPrincipal authenticatedPrincipal, String requestId) {
            this.artifact = Objects.requireNonNull(artifact, "artifact");
            this.file = Objects.requireNonNull(file, "file");
            this.authenticatedPrincipal = Objects.requireNonNull(authenticatedPrincipal, "authenticatedPrincipal");
            this.requestId = Objects.requireNonNull(requestId, "requestId");
            if (!artifact.tenantId().equals(authenticatedPrincipal.tenantId())) {
                throw new IllegalArgumentException("authenticated source tenant must match the staged artifact");
            }
            if (!requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
                throw new IllegalArgumentException("requestId must be a bounded opaque id");
            }
        }

        MediaArtifact artifact() { return artifact; }
        Path file() { return file; }
        AuthenticatedPrincipal authenticatedPrincipal() { return authenticatedPrincipal; }
        String requestId() { return requestId; }

        void bindFramePts(long[] decodedFramePts) {
            if (decodedFramePts == null || decodedFramePts.length == 0) {
                throw new IllegalArgumentException("decoded frame index must not be empty");
            }
            if (framePts != null) throw new IllegalStateException("decoded frame index is already bound");
            framePts = decodedFramePts.clone();
        }

        long[] framePts() {
            long[] decodedFramePts = framePts;
            return decodedFramePts == null ? null : decodedFramePts.clone();
        }
    }

    /** Derives the source clock and, after DI completes, decoded frame PTS values for the staged file. */
    interface Probe {
        MediaDevGroundedClock probe(Source source) throws IOException;
        /** Returns PTS values in decoded frame ordinal order; missing PTS must fail instead of shifting ordinals. */
        long[] framePts(Source source, MediaDevGroundedClock clock) throws IOException;
    }

    /** Allowlisted result metadata only, never source pixels, recognized text or policy internals. */
    record SceneTextFrame(int ordinal, long pts, String timebase, long ptsUs, int width, int height,
                               String frameSha256, String cropSha256) { }

    /** One child's attempt outcome. */
    enum ChildStatus { COMPLETED, UNAVAILABLE, FAILED, OUTCOME_UNKNOWN, TIMED_OUT }

    /**
     * What one evidence child returns. {@code pin} is what the child states about the source version and clock its
     * evidence is on; the parent compares it with its own. {@code frameForQuestion} is the PNG of the first sampled
     * frame (vision child only); it is never persisted.
     */
    record ChildResult(String kind, ChildStatus status, MediaDevGroundedClock.Pin pin,
                       List<MediaDevGroundedEvidence.Item> items, Map<String, Object> model, String reason,
                       int droppedItems, byte[] frameForQuestion, List<SceneTextFrame> sceneTextFrames) {
        ChildResult(String kind, ChildStatus status, MediaDevGroundedClock.Pin pin,
                    List<MediaDevGroundedEvidence.Item> items, Map<String, Object> model, String reason,
                    int droppedItems, byte[] frameForQuestion) {
            this(kind, status, pin, items, model, reason, droppedItems, frameForQuestion, List.of());
        }
        ChildResult {
            sceneTextFrames = List.copyOf(sceneTextFrames);
            items = items == null ? List.of() : List.copyOf(items);
            model = model == null ? Map.of() : model;
            reason = reason == null ? "" : reason;
            if (droppedItems < 0 || droppedItems > MAX_CHILD_DROPPED_ITEMS) {
                throw new IllegalArgumentException("droppedItems must be between 0 and 5000");
            }
        }
        static ChildResult failed(String kind, ChildStatus status, String reason) {
            return new ChildResult(kind, status, null, List.of(), Map.of(), reason, 0, null);
        }
    }

    /** The question answerer: Qwen2.5-VL over the first sampled frame and the bounded evidence prompt. */
    record Answered(String reply, Map<String, Object> model) { }

    interface Children {
        void revalidateSource(MediaArtifact artifact, AuthenticatedPrincipal principal);
        /**
         * Generic OCR is owned by Document Intelligence. Implementations without the admitted DI binding must return
         * a typed UNAVAILABLE result; this required child is checked before any local speech or vision dispatch.
         */
        ChildResult documentIntelligence(Source source, MediaDevGroundedClock clock, MediaDevGroundedClock.Pin pin);
        ChildResult speech(Source source, MediaDevGroundedClock clock, MediaDevGroundedClock.Pin pin, String language);
        ChildResult vision(Source source, MediaDevGroundedClock clock, MediaDevGroundedClock.Pin pin);
        Answered answer(byte[] framePng, String prompt, Map<String, List<String>> evidenceGroups);
        /** Status for the DEV status route; never discloses paths. */
        Map<String, Object> status();
    }

    // ---- request / result ----

    public record AskRequest(String requestId, String artifactId, String artifactVersionId, String question,
                             String language, boolean allowPartial) {
        public AskRequest {
            if (requestId == null || !requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
                throw new IllegalArgumentException("requestId must be a 1-128 character opaque id");
            }
            Objects.requireNonNull(artifactId, "artifactId");
            Objects.requireNonNull(artifactVersionId, "artifactVersionId");
            if (question == null || question.isBlank() || question.length() > 200
                    || question.chars().anyMatch(c -> c < 0x20)) {
                throw new IllegalArgumentException("question must be 1-200 printable characters");
            }
            language = language == null || language.isBlank() ? "en" : language;
            if (!language.matches("[a-z]{2,3}")) throw new IllegalArgumentException("language must be a 2-3 letter tag");
        }
    }

    /** Durable view of a registered grounded answer; {@code document} is the registered JSON (null if unread). */
    public record GroundedResult(MediaArtifact artifact, Map<String, Object> lineage, Map<String, Object> document,
                                 boolean replayed, Resolution admission)
            implements MediaDevRenderAdmission.ReplayAware {
        @Override public boolean replayedResult() { return replayed; }
    }

    /** Typed refusal or failure; {@code code} and {@code details} carry no content. */
    public static final class GroundedRefusedException extends RuntimeException {
        private final int status;
        private final String code;
        private final Map<String, Object> details;
        GroundedRefusedException(int status, String code, String message, Map<String, Object> details) {
            super(message, null, false, false);
            this.status = status;
            this.code = code;
            this.details = details;
        }
        GroundedRefusedException(int status, String code, String message) { this(status, code, message, Map.of()); }
        public int status() { return status; }
        public String code() { return code; }
        public Map<String, Object> details() { return details; }
    }

    public static final class GroundedRightsNotAdmittedException extends RuntimeException {
        private final String code;
        private final Resolution resolution;
        GroundedRightsNotAdmittedException(String code, Resolution resolution) {
            super("source rights/consent is not admitted for PROCESSING");
            this.code = code;
            this.resolution = resolution;
        }
        public String code() { return code; }
        public Resolution resolution() { return resolution; }
    }

    public static final class GroundedRequestReusedException extends IllegalStateException {
        GroundedRequestReusedException(Throwable cause) {
            super("grounded answer requestId was already used for a different request", cause);
        }
    }

    public static final class GroundedRegistrationFailedException extends IllegalStateException {
        GroundedRegistrationFailedException(Throwable cause) {
            super("grounded answer could not be registered as an immutable artifact", cause);
        }
    }

    private final MediaRuntime runtime;
    private final Probe probe;
    private final Children children;
    private final MediaDevProjectRenderRuntime.OutputRegistrar registrar;
    private final RightsConsentResolver rights;
    private final MediaDevRequestLedger ledger;
    static final String LANE = "grounded.answer";

    MediaDevGroundedAnswerRuntime(MediaRuntime runtime, Probe probe, Children children,
                                  RightsConsentResolver rights) {
        this(runtime, probe, children, rights, MediaDevProjectRenderRuntime.canonicalRegistrar(runtime));
    }

    MediaDevGroundedAnswerRuntime(MediaRuntime runtime, Probe probe, Children children,
                                  RightsConsentResolver rights, MediaDevRequestLedger ledger) {
        this(runtime, probe, children, rights, MediaDevProjectRenderRuntime.canonicalRegistrar(runtime), ledger);
    }

    MediaDevGroundedAnswerRuntime(MediaRuntime runtime, Probe probe, Children children, RightsConsentResolver rights,
                                  MediaDevProjectRenderRuntime.OutputRegistrar registrar) {
        this(runtime, probe, children, rights, registrar, MediaDevRequestLedger.inMemory());
    }

    MediaDevGroundedAnswerRuntime(MediaRuntime runtime, Probe probe, Children children, RightsConsentResolver rights,
                                  MediaDevProjectRenderRuntime.OutputRegistrar registrar,
                                  MediaDevRequestLedger ledger) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.probe = Objects.requireNonNull(probe, "probe");
        this.children = Objects.requireNonNull(children, "children");
        this.rights = rights == null ? RightsConsentResolver.unavailable() : rights;
        this.registrar = Objects.requireNonNull(registrar, "registrar");
    }

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>(children.status());
        out.put("rightsAuthority", Map.of("resolverId", rights.resolverId(), "ready", rights.ready(),
                "scope", Scope.PROCESSING.name()));
        out.putIfAbsent("documentIntelligence", documentIntelligenceUnavailable());
        out.put("scope", "DEV_ONLY");
        return out;
    }

    static Map<String, Object> documentIntelligenceUnavailable() {
        return Map.of("kind", "DOCUMENT_INTELLIGENCE", "status", ChildStatus.UNAVAILABLE.name(),
                "binding", "UNAVAILABLE", "health", "NOT_CHECKED",
                "reason", "no Document Intelligence v1 gateway client is configured; grounded answers fail closed "
                        + "without local OCR fallback");
    }

    public GroundedResult ask(String tenantId, String principalId, AskRequest request) {
        throw new MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException(
                "grounded analysis requires a server-resolved producer and output registration context");
    }

    public GroundedResult ask(MediaDevProjectRenderRuntime.RegistrationContext context,
                              String tenantId, String principalId, AskRequest request) {
        Objects.requireNonNull(request, "request");
        requireContext(context, tenantId, principalId, request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.MULTIMODAL_ANALYSIS_SCOPE);
        return runtime.devAdmission().run(MediaDevRenderAdmission.LANE_CREATIVE, "grounded_answer", tenantId,
                () -> execute(context, tenantId, principalId, request));
    }

    private GroundedResult execute(MediaDevProjectRenderRuntime.RegistrationContext context,
                                   String tenantId, String principalId, AskRequest request) {
        AuthorizedSource authorized = authorizeSource(context, tenantId, principalId, request);
        MediaArtifact artifact = authorized.artifact();
        Resolution admission = authorized.admission();
        // Rights were re-checked above on every call (a revoked source refuses even a replay). The ledger maps the
        // requestId to its registered answer, so the (nondeterministic) children and answering model run at most
        // once per request.
        String fingerprint = MediaDevRequestLedger.fingerprint("media.dev.grounded.answer.v1", artifact.artifactId(),
                artifact.versionId(), artifact.sha256(), request.question(), request.language(),
                request.allowPartial());
        return ledger.run(tenantId, principalId, LANE, request.requestId(), fingerprint,
                outputs -> {
                    if (outputs.size() != 1 || !"answer".equals(outputs.getFirst().role())) {
                        throw MediaDevRequestLedger.outputUnavailable(LANE);
                    }
                    OutputRef ref = outputs.getFirst();
                    return reopen(tenantId, principalId, ref.artifactId())
                            .filter(found -> MediaDevRequestLedger.matchesOutput(found.artifact(), ref)
                                    && request.requestId().equals(found.lineage().get("requestId"))
                                    && request.question().equals(found.lineage().get("question"))
                                    && found.lineage().get("source") instanceof Map<?, ?> source
                                    && artifact.artifactId().equals(source.get("artifactId"))
                                    && artifact.versionId().equals(source.get("artifactVersionId"))
                                    && artifact.sha256().equals(source.get("sha256")))
                            .map(found -> new GroundedResult(found.artifact(), found.lineage(), found.document(), true,
                                    admission))
                            .orElseThrow(() -> MediaDevRequestLedger.outputUnavailable(LANE));
                },
                () -> produceAnswer(context, tenantId, principalId, request, artifact, admission),
                result -> List.of(new OutputRef("answer", result.artifact().artifactId(),
                        result.artifact().versionId())),
                () -> new GroundedRequestReusedException(new IllegalArgumentException("requestId used with a different request")));
    }

    private record AuthorizedSource(MediaArtifact artifact, Resolution admission) { }

    private AuthorizedSource authorizeSource(MediaDevProjectRenderRuntime.RegistrationContext context,
                                             String tenantId, String principalId, AskRequest request) {
        context.authorize(MediaSharedWorkspaceMembership.MULTIMODAL_ANALYSIS_SCOPE);
        MediaArtifact artifact = runtime.artifact(tenantId, principalId, request.artifactId())
                .filter(found -> found.versionId().equals(request.artifactVersionId()))
                .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
        Resolution admission = requireRights(tenantId, artifact);
        children.revalidateSource(artifact, context.authenticatedPrincipal());
        if (!artifact.contentType().toLowerCase(Locale.ROOT).startsWith("video/")) {
            throw new GroundedRefusedException(422, "SOURCE_FORMAT_NOT_SUPPORTED",
                    "a grounded answer requires a video/* source artifact version");
        }
        if (artifact.sizeBytes() > MAX_SOURCE_BYTES) {
            throw new GroundedRefusedException(422, "GROUNDED_LIMIT_EXCEEDED", "source exceeds the byte ceiling");
        }
        return new AuthorizedSource(artifact, admission);
    }

    /** Read-only DI child result. No speech, captioning, answer model or artifact publication. */
    Map<String, Object> sceneText(MediaDevProjectRenderRuntime.RegistrationContext context,
                                  String tenantId, String principalId, AskRequest request) {
        requireContext(context, tenantId, principalId, request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.MULTIMODAL_ANALYSIS_SCOPE);
        return runtime.devAdmission().run(MediaDevRenderAdmission.LANE_CREATIVE, "grounded_answer", tenantId, () -> {
            MediaArtifact artifact = authorizeSource(context, tenantId, principalId, request).artifact();
            if (!artifact.principalId().equals(principalId)) throw new SecurityException("Owner required");
            return withSource(context, tenantId, principalId, request, artifact, source -> {
                var clock = sourceClock(source);
                var pin = clock.pin(artifact.versionId(), artifact.sha256());
                var dropped = new LinkedHashMap<String, Long>();
                var child = recognize(context, tenantId, principalId, request, source, clock, pin, dropped, true);
                if (child.sceneTextFrames().isEmpty() || child.droppedItems() != 0) {
                    throw new GroundedRefusedException(422, "GROUNDED_INCOMPLETE_CROPS",
                            "An incomplete recognition cannot establish a full scene-text result");
                }
                context.authorize(MediaSharedWorkspaceMembership.MULTIMODAL_ANALYSIS_SCOPE);
                requireRights(tenantId, artifact);
                children.revalidateSource(artifact, source.authenticatedPrincipal());
                return Map.<String, Object>of("scope", "DEV_ONLY", "requestId", request.requestId(),
                        "artifactId", artifact.artifactId(), "artifactVersionId", artifact.versionId(),
                        "sha256", artifact.sha256(), "roi", "FULL_FRAME", "frames", child.sceneTextFrames(),
                        "children", childViews(List.of(child), child.items(), dropped),
                        "observations", child.items().stream().map(MediaDevGroundedEvidence.Item::view).toList());
            });
        });
    }

    private GroundedResult produceAnswer(MediaDevProjectRenderRuntime.RegistrationContext context,
                                         String tenantId, String principalId, AskRequest request,
                                         MediaArtifact artifact, Resolution admission) {
        return withSource(context, tenantId, principalId, request, artifact,
                source -> run(context, tenantId, principalId, request, admission, source));
    }

    private <T> T withSource(MediaDevProjectRenderRuntime.RegistrationContext context,
                             String tenantId, String principalId, AskRequest request, MediaArtifact artifact,
                             java.util.function.Function<Source, T> operation) {
        Path dir = null;
        Path file = null;
        Throwable primaryFailure = null;
        try {
            dir = Files.createTempDirectory("media-dev-grounded-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            file = dir.resolve("source.bin");
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            try (OutputStream staged = Files.newOutputStream(file)) {
                try {
                    runtime.copyArtifactContent(tenantId, principalId, artifact.artifactId(), artifact.version(),
                            staged, MAX_SOURCE_BYTES)
                            .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
                } catch (IOException failure) {
                    throw new IllegalStateException("source artifact content could not be read", failure);
                }
            }
            return operation.apply(new Source(artifact, file, context.authenticatedPrincipal(), request.requestId()));
        } catch (IOException failure) {
            IllegalStateException wrapped = new IllegalStateException("source staging failed", failure);
            primaryFailure = wrapped;
            throw wrapped;
        } catch (RuntimeException | Error failure) {
            primaryFailure = failure;
            throw failure;
        } finally {
            if (file != null) {
                RuntimeException cleanupFailure = cleanupStagedSource(file);
                if (cleanupFailure != null) {
                    if (primaryFailure != null) {
                        primaryFailure.addSuppressed(cleanupFailure);
                    } else {
                        throw cleanupFailure;
                    }
                }
            }
        }
    }

    /** Deletes the request-private source tree, including bounded child intermediates, and returns any cleanup error. */
    static RuntimeException cleanupStagedSource(Path sourceFile) {
        if (sourceFile == null) return null;
        try {
            Path directory = sourceFile.getParent();
            if (directory == null) return new IllegalStateException("source staging directory is unavailable");
            try (var paths = Files.walk(directory)) {
                IOException cleanupFailure = null;
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException failure) {
                        if (cleanupFailure == null) cleanupFailure = failure;
                        else cleanupFailure.addSuppressed(failure);
                    }
                }
                if (cleanupFailure != null) throw cleanupFailure;
            }
            return null;
        } catch (java.nio.file.NoSuchFileException absent) {
            return null;
        } catch (IOException | SecurityException failure) {
            return new IllegalStateException("source staging cleanup failed", failure);
        }
    }

    private Resolution requireRights(String tenantId, MediaArtifact artifact) {
        Resolution resolution;
        try {
            resolution = rights.resolve(new ResolutionRequest(tenantId, artifact.artifactId(),
                    artifact.versionId(), artifact.sha256(), Scope.PROCESSING, PROCESSING_PURPOSE));
        } catch (RuntimeException failure) {
            resolution = Resolution.unavailable(rights.resolverId());
        }
        if (!resolution.admitted()) {
            throw new GroundedRightsNotAdmittedException(
                    resolution.verdict() == Verdict.UNAVAILABLE ? "RIGHTS_AUTHORITY_UNAVAILABLE"
                            : "RIGHTS_" + resolution.verdict().name(), resolution);
        }
        return resolution;
    }

    private GroundedResult run(MediaDevProjectRenderRuntime.RegistrationContext context,
                               String tenantId, String principalId, AskRequest request, Resolution admission,
                               Source source) {
        MediaArtifact artifact = source.artifact();
        MediaDevGroundedClock clock = sourceClock(source);
        MediaDevGroundedClock.Pin pin = clock.pin(artifact.versionId(), artifact.sha256());

        Map<String, Long> droppedByChild = new LinkedHashMap<>();
        ChildResult documentIntelligence = recognize(context, tenantId, principalId, request, source, clock, pin,
                droppedByChild, false);
        // Independent speech/vision attempts. A child that throws is recorded as FAILED; it never aborts its sibling.
        children.revalidateSource(artifact, source.authenticatedPrincipal());
        ChildResult speech = attempt("STT", () -> children.speech(source, clock, pin, request.language()));
        children.revalidateSource(artifact, source.authenticatedPrincipal());
        ChildResult vision = attempt("VISION", () -> children.vision(source, clock, pin));
        List<ChildResult> results = new ArrayList<>(List.of(speech, vision, documentIntelligence));

        // The exact source file is no longer needed after both children return. Remove it before answer generation
        // or output registration so a cleanup failure cannot follow a durable answer side effect.
        RuntimeException stagingCleanupFailure = cleanupStagedSource(source.file());
        if (stagingCleanupFailure != null) throw stagingCleanupFailure;

        // Clock/version binding is checked before any status handling: a mismatched child is refused outright.
        List<MediaDevGroundedEvidence.Item> evidence = new ArrayList<>();
        long droppedEvidenceItems = 0;
        for (ChildResult child : results) {
            long childDroppedEvidenceItems = droppedByChild.getOrDefault(child.kind(),
                    (long) child.droppedItems());
            if (child.status() != ChildStatus.COMPLETED) {
                droppedByChild.put(child.kind(), childDroppedEvidenceItems);
                droppedEvidenceItems = Math.addExact(droppedEvidenceItems, childDroppedEvidenceItems);
                continue;
            }
            clock.requireBound(pin, child.pin() == null ? null : child.pin(), child.kind());
            for (MediaDevGroundedEvidence.Item item : child.items()) {
                if (item.startMicros() > item.endMicros()
                        || item.startMicros() < clock.containerStartMicros() - MediaDevGroundedEvidence.TIME_TOLERANCE_MICROS
                        || item.endMicros() > clock.containerEndMicros() + MediaDevGroundedEvidence.TIME_TOLERANCE_MICROS) {
                    throw new MediaDevGroundedClock.ClockBindingException("SOURCE_CLOCK_MISMATCH",
                            child.kind() + " child evidence time is outside the source clock");
                }
                if (!MediaDevGroundedEvidence.inRange(item, clock)) {
                    childDroppedEvidenceItems++;
                    continue;
                }
                evidence.add(item);
            }
            droppedByChild.put(child.kind(), childDroppedEvidenceItems);
            droppedEvidenceItems = Math.addExact(droppedEvidenceItems, childDroppedEvidenceItems);
        }

        for (ChildResult child : results) {
            if (child.status() == ChildStatus.OUTCOME_UNKNOWN) {
                throw new GroundedRefusedException(503, "GROUNDED_OUTCOME_UNKNOWN",
                        "a child outcome is unknown; nothing was registered and the same requestId may be retried",
                        Map.of("children", childViews(results, evidence, droppedByChild)));
            }
        }
        for (ChildResult child : results) {
            if (child.status() == ChildStatus.TIMED_OUT) {
                throw new GroundedRefusedException(504, "GROUNDED_TIMEOUT",
                        "a child exceeded its time budget and was abandoned; nothing was registered and the same "
                                + "requestId may be retried", Map.of("children", childViews(results, evidence,
                                        droppedByChild)));
            }
        }
        boolean partial = results.stream().anyMatch(child -> child.status() != ChildStatus.COMPLETED);
        if (partial && !request.allowPartial()
                && results.stream().anyMatch(child -> child.status() == ChildStatus.UNAVAILABLE)
                && results.stream().noneMatch(child -> child.status() == ChildStatus.FAILED)) {
            // Nothing ran for the unavailable child: report the outage as such, never as a generic failure.
            throw new GroundedRefusedException(503, "GROUNDED_UNAVAILABLE",
                    "an evidence provider is unavailable; nothing ran for it and no answer was produced (retry, or "
                            + "set allowPartial to accept the remaining evidence)",
                    Map.of("children", childViews(results, evidence, droppedByChild)));
        }
        if (partial && !request.allowPartial()) {
            throw new GroundedRefusedException(502, "GROUNDED_CHILD_FAILED",
                    "an evidence child failed; no answer was produced (retry, or set allowPartial to accept the "
                            + "remaining evidence)", Map.of("children", childViews(results, evidence, droppedByChild)));
        }
        if (evidence.isEmpty() || vision.status() != ChildStatus.COMPLETED || vision.frameForQuestion() == null) {
            throw new GroundedRefusedException(422, "GROUNDED_NO_EVIDENCE",
                    "no evidence is available to answer from; no answer was produced",
                    Map.of("children", childViews(results, evidence, droppedByChild)));
        }

        MediaDevGroundedEvidence.Prompt prompt = MediaDevGroundedEvidence.prompt(request.question(), evidence);
        children.revalidateSource(artifact, source.authenticatedPrincipal());
        final Answered answered;
        try {
            answered = children.answer(vision.frameForQuestion(), prompt.text(), prompt.evidenceGroups());
        } catch (GroundedRefusedException refused) {
            throw refused;
        } catch (RuntimeException failure) {
            throw new GroundedRefusedException(502, "GROUNDED_ANSWER_FAILED",
                    "the answering model failed; no answer was produced");
        }
        MediaDevGroundedEvidence.Answer answer = MediaDevGroundedEvidence.validate(answered.reply(), evidence,
                prompt.offeredIds(), clock);

        // Rights are re-resolved after the (long) inference: a revocation during the run leaves no effect.
        Resolution still = requireRights(tenantId, artifact);

        Map<String, Object> sourceRef = new LinkedHashMap<>();
        sourceRef.put("artifactId", artifact.artifactId());
        sourceRef.put("artifactVersionId", artifact.versionId());
        sourceRef.put("sha256", artifact.sha256());
        sourceRef.put("contentType", artifact.contentType());
        List<Map<String, Object>> childViews = childViews(results, evidence, droppedByChild);
        String completeness = partial ? "PARTIAL" : "COMPLETE";

        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("modelReplyChars", answered.reply().length());
        reply.put("modelReplySha256", MediaDevProjectRenderRuntime.sha256Hex(answered.reply()));

        Map<String, Object> document = new LinkedHashMap<>();
        document.put("schema", SCHEMA);
        document.put("scope", "DEV_ONLY");
        document.put("kind", KIND);
        document.put("requestId", request.requestId());
        document.put("question", request.question());
        document.put("source", sourceRef);
        document.put("sourceClock", clock.view());
        document.put("children", childViews);
        document.put("evidenceCompleteness", completeness);
        document.put("evidence", evidence.stream().map(MediaDevGroundedEvidence.Item::view).toList());
        document.put("evidenceOffered", prompt.offeredIds());
        document.put("evidenceOmittedForPromptBudget", prompt.omitted());
        document.put("droppedEvidenceItems", droppedEvidenceItems);
        document.put("answer", answer.view());
        document.put("answerModel", answered.model());
        document.put("modelReply", reply);
        document.put("claims", Map.of("quality", "NONE", "note",
                "Local open-model output. Citation integrity is validated server-side; entailment of a claim by its "
                        + "cited evidence is not verified and no accuracy, rights or production claim is made."));
        final byte[] bytes;
        try {
            bytes = JSON.writeValueAsBytes(document);
        } catch (RuntimeException failure) {
            throw new GroundedRegistrationFailedException(failure);
        }

        Map<String, Object> lineage = new LinkedHashMap<>();
        lineage.put("groundedSchema", SCHEMA);
        lineage.put("scope", "DEV_ONLY");
        lineage.put("kind", KIND);
        lineage.put("requestId", request.requestId());
        lineage.put("source", sourceRef);
        lineage.put("question", request.question());
        lineage.put("sourceClockId", clock.clockId());
        lineage.put("answerStatus", answer.status());
        lineage.put("children", childViews.stream().map(view -> Map.of("kind", view.get("kind"),
                "status", view.get("status"))).toList());
        lineage.put("evidenceCompleteness", completeness);
        List<Object> models = new ArrayList<>();
        for (ChildResult child : results) if (!child.model().isEmpty()) models.add(child.model());
        models.add(answered.model());
        lineage.put("models", models);
        Map<String, Object> rightsDecision = new LinkedHashMap<>();
        rightsDecision.put("kind", "RIGHTS_CONSENT_ATTESTATION");
        rightsDecision.put("scope", Scope.PROCESSING.name());
        rightsDecision.put("verdict", still.verdict().name());
        rightsDecision.put("resolverId", still.resolverId());
        rightsDecision.put("productionGrant", false);
        lineage.put("rightsDecision", rightsDecision);
        lineage.put("resultSha256", MediaDevProjectRenderRuntime.sha256Hex(bytes));
        children.revalidateSource(artifact, source.authenticatedPrincipal());
        return register(context, tenantId, principalId, request.requestId(), bytes, lineage, document, still);
    }

    private MediaDevGroundedClock sourceClock(Source source) {
        final MediaDevGroundedClock clock;
        try {
            clock = probe.probe(source);
        } catch (MediaDevGroundedClock.ClockBindingException refused) {
            throw new GroundedRefusedException(422, refused.code(),
                    "the source clock (container start_time and timebase) could not be determined");
        } catch (IOException | RuntimeException failure) {
            throw new GroundedRefusedException(422, "SOURCE_CLOCK_UNDETERMINED",
                    "the source could not be probed for its clock");
        }
        if (!clock.video().present()) {
            throw new GroundedRefusedException(422, "SOURCE_FORMAT_NOT_SUPPORTED",
                    "a grounded answer requires a video stream to answer from");
        }
        return clock;
    }

    private ChildResult recognize(MediaDevProjectRenderRuntime.RegistrationContext context, String tenantId,
                                  String principalId, AskRequest request, Source source, MediaDevGroundedClock clock,
                                  MediaDevGroundedClock.Pin pin, Map<String, Long> droppedByChild, boolean only) {
        MediaArtifact artifact = source.artifact();
        // Document Intelligence owns generic OCR. Resolve and bind this required child before dispatching local
        // speech/vision models: an absent or stale DI result cannot silently fall back to reading the raw frame.
        ChildResult documentIntelligence = attempt("DOCUMENT_INTELLIGENCE",
                () -> children.documentIntelligence(source, clock, pin));
        if (!"DOCUMENT_INTELLIGENCE".equals(documentIntelligence.kind())) {
            documentIntelligence = ChildResult.failed("DOCUMENT_INTELLIGENCE", ChildStatus.FAILED,
                    "DOCUMENT_INTELLIGENCE_CHILD_KIND_MISMATCH");
        }
        droppedByChild.put("DOCUMENT_INTELLIGENCE", (long) documentIntelligence.droppedItems());
        if (documentIntelligence.status() == ChildStatus.COMPLETED) {
            clock.requireBound(pin, documentIntelligence.pin(), "DOCUMENT_INTELLIGENCE");
            boolean hasFrameTextCandidate = documentIntelligence.items().stream().anyMatch(item ->
                    item.kind() == MediaDevGroundedEvidence.Kind.FRAME_TEXT && item.frame() != null
                            && item.text() != null && !item.text().isBlank()
                            && item.text().length() <= MAX_SCENE_TEXT_CHARS);
            long[] decodedFramePts = new long[0];
            if (hasFrameTextCandidate) {
                try {
                    decodedFramePts = probe.framePts(source, clock);
                    if (decodedFramePts == null || decodedFramePts.length == 0) {
                        throw new IOException("decoded source frame index is empty");
                    }
                    source.bindFramePts(decodedFramePts);
                } catch (IOException | RuntimeException unavailable) {
                    throw new GroundedRefusedException(422, "SOURCE_FRAME_INDEX_UNAVAILABLE",
                            "the source video frame index is unavailable; no answer was produced");
                }
            }
            List<MediaDevGroundedEvidence.Item> acceptedText = acceptedDocumentIntelligenceText(
                    documentIntelligence, clock, decodedFramePts);
            long totalDiDropped = (long) documentIntelligence.droppedItems()
                    + documentIntelligence.items().size() - acceptedText.size();
            droppedByChild.put("DOCUMENT_INTELLIGENCE", totalDiDropped);
            List<SceneTextFrame> sampledCrops = documentIntelligence.sceneTextFrames();
            documentIntelligence = new ChildResult(documentIntelligence.kind(), documentIntelligence.status(),
                    documentIntelligence.pin(), acceptedText, documentIntelligence.model(),
                    acceptedText.isEmpty() ? "NO_VALID_SCENE_TEXT_EVIDENCE" : documentIntelligence.reason(),
                    (int) Math.min(MAX_CHILD_DROPPED_ITEMS, totalDiDropped), null, sampledCrops);
            if (acceptedText.isEmpty() && !only) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("children", childViews(List.of(documentIntelligence), List.of(), droppedByChild));
                if (!sampledCrops.isEmpty() && totalDiDropped == 0 && artifact.principalId().equals(principalId)) {
                    // This readback is only for a completed, empty recognition. Failed or filtered rows cannot
                    // establish the absence of text. Recheck the owner and source before disclosing digests.
                    context.authorize(MediaSharedWorkspaceMembership.MULTIMODAL_ANALYSIS_SCOPE);
                    requireRights(tenantId, artifact);
                    children.revalidateSource(artifact, source.authenticatedPrincipal());
                    details.put("sceneText", Map.of("requestId", request.requestId(),
                            "artifactId", artifact.artifactId(), "artifactVersionId", artifact.versionId(),
                            "sha256", artifact.sha256(), "roi", "FULL_FRAME", "observationCount", 0,
                            "frames", sampledCrops));
                }
                throw new GroundedRefusedException(422, "GROUNDED_NO_EVIDENCE",
                        "Document Intelligence completed without valid on-screen text evidence; no answer was produced",
                        details);
            }
        }
        if (documentIntelligence.status() != ChildStatus.COMPLETED) {
            List<ChildResult> diOnly = List.of(documentIntelligence);
            GroundedRefusedException refused;
            if (documentIntelligence.status() == ChildStatus.UNAVAILABLE) {
                refused = new GroundedRefusedException(503, "GROUNDED_UNAVAILABLE",
                        "Document Intelligence is unavailable; no local OCR fallback ran and no answer was produced",
                        Map.of("children", childViews(diOnly, List.of(), droppedByChild)));
            } else if (documentIntelligence.status() == ChildStatus.OUTCOME_UNKNOWN) {
                refused = new GroundedRefusedException(503, "GROUNDED_OUTCOME_UNKNOWN",
                        "the Document Intelligence outcome is unknown; no answer was produced and the same requestId "
                                + "may be retried", Map.of("children", childViews(diOnly, List.of(), droppedByChild)));
            } else if (documentIntelligence.status() == ChildStatus.TIMED_OUT) {
                refused = new GroundedRefusedException(504, "GROUNDED_TIMEOUT",
                        "Document Intelligence exceeded its time budget; no answer was produced and the same requestId "
                                + "may be retried", Map.of("children", childViews(diOnly, List.of(), droppedByChild)));
            } else {
                refused = new GroundedRefusedException(502, "GROUNDED_CHILD_FAILED",
                        "Document Intelligence failed; no answer was produced",
                        Map.of("children", childViews(diOnly, List.of(), droppedByChild)));
            }
            throw refused;
        }

        return documentIntelligence;
    }

    private interface ChildCall { ChildResult call(); }

    /** Retains only usable DI text regions before any local model can receive the sampled frame. */
    private static List<MediaDevGroundedEvidence.Item> acceptedDocumentIntelligenceText(
            ChildResult child, MediaDevGroundedClock clock, long[] decodedFramePts) {
        List<MediaDevGroundedEvidence.Item> accepted = new ArrayList<>();
        for (MediaDevGroundedEvidence.Item item : child.items()) {
            if (item.kind() != MediaDevGroundedEvidence.Kind.FRAME_TEXT) continue;
            if (accepted.size() >= MAX_SCENE_TEXT_ITEMS) continue;
            if (item.startMicros() > item.endMicros()
                    || item.startMicros() < clock.containerStartMicros()
                    - MediaDevGroundedEvidence.TIME_TOLERANCE_MICROS
                    || item.endMicros() > clock.containerEndMicros()
                    + MediaDevGroundedEvidence.TIME_TOLERANCE_MICROS) {
                throw new MediaDevGroundedClock.ClockBindingException("SOURCE_CLOCK_MISMATCH",
                        "DOCUMENT_INTELLIGENCE child evidence time is outside the source clock");
            }
            MediaDevGroundedEvidence.Frame frame = item.frame();
            MediaDevGroundedEvidence.Box box = item.box();
            if (frame == null) continue;
            if (!clock.video().timebase().equals(frame.timebase())) {
                throw new MediaDevGroundedClock.ClockBindingException("SOURCE_CLOCK_MISMATCH",
                        "DOCUMENT_INTELLIGENCE child frame declares a different video timebase");
            }
            final long frameMicros;
            try {
                // Convert on the source video timebase; the decoded-frame index check below binds this PTS to the
                // claimed ordinal.
                frameMicros = MediaDevGroundedClock.ticksToMicros(frame.ptsTicks(), clock.video().timebaseNum(),
                        clock.video().timebaseDen());
            } catch (ArithmeticException invalidPts) {
                throw new MediaDevGroundedClock.ClockBindingException("SOURCE_CLOCK_MISMATCH",
                        "DOCUMENT_INTELLIGENCE child frame PTS cannot be represented on the source clock");
            }
            if (item.startMicros() != frameMicros || item.endMicros() != frameMicros) {
                throw new MediaDevGroundedClock.ClockBindingException("SOURCE_CLOCK_MISMATCH",
                        "DOCUMENT_INTELLIGENCE child frame timestamp does not match its video PTS");
            }
            if (item.id() == null || item.id().isBlank() || item.text() == null || item.text().isBlank()
                    || item.text().length() > MAX_SCENE_TEXT_CHARS
                    || frame.width() != clock.video().width() || frame.height() != clock.video().height()
                    || frame.frameNumber() < 0
                    || box == null || !Double.isFinite(box.x()) || !Double.isFinite(box.y())
                    || !Double.isFinite(box.width()) || !Double.isFinite(box.height())
                    || box.width() <= 0 || box.height() <= 0 || !MediaDevGroundedEvidence.inRange(item, clock)) {
                continue;
            }
            if (frame.frameNumber() >= decodedFramePts.length
                    || decodedFramePts[frame.frameNumber()] != frame.ptsTicks()) {
                throw new MediaDevGroundedClock.ClockBindingException("SOURCE_CLOCK_MISMATCH",
                        "DOCUMENT_INTELLIGENCE child frame ordinal and PTS do not match the decoded source frame index");
            }
            // Child evidence IDs are untrusted and may collide with STT (for example, T0). Give DI its own stable
            // citation namespace while preserving the child-supplied text and geometry.
            accepted.add(new MediaDevGroundedEvidence.Item("D" + accepted.size(), item.kind(), item.startMicros(),
                    item.endMicros(), item.frame(), item.box(), item.text(), item.origin()));
        }
        return List.copyOf(accepted);
    }

    private static ChildResult attempt(String kind, ChildCall call) {
        try {
            ChildResult result = call.call();
            return result == null ? ChildResult.failed(kind, ChildStatus.FAILED, "CHILD_RETURNED_NOTHING") : result;
        } catch (MediaDevGroundedClock.ClockBindingException refused) {
            throw refused;
        } catch (RuntimeException failure) {
            return ChildResult.failed(kind, ChildStatus.FAILED, "CHILD_FAILED");
        }
    }

    private static List<Map<String, Object>> childViews(List<ChildResult> results,
                                                        List<MediaDevGroundedEvidence.Item> evidence,
                                                        Map<String, Long> droppedByChild) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ChildResult child : results) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("kind", child.kind());
            view.put("status", child.status().name());
            if (!child.reason().isEmpty()) view.put("reason", child.reason());
            if (!child.model().isEmpty()) view.put("model", child.model());
            view.put("evidenceCount", child.status() == ChildStatus.COMPLETED ? child.items().size() : 0);
            view.put("droppedEvidenceItems", droppedByChild.getOrDefault(child.kind(),
                    (long) child.droppedItems()));
            out.add(view);
        }
        return out;
    }

    private GroundedResult register(MediaDevProjectRenderRuntime.RegistrationContext context,
                                    String tenantId, String principalId, String requestId, byte[] bytes,
                                    Map<String, Object> lineage, Map<String, Object> document, Resolution resolution) {
        requireContext(context, tenantId, principalId, requestId);
        context.authorize(MediaSharedWorkspaceMembership.MULTIMODAL_ANALYSIS_SCOPE);
        String sha256 = MediaDevProjectRenderRuntime.sha256Hex(bytes);
        Map<String, Object> metadata = new LinkedHashMap<>(lineage);
        metadata.put("purpose", PROCESSING_PURPOSE);
        UploadRequest upload = new UploadRequest(tenantId, principalId, "grounded-answer.json", "application/json",
                bytes.length, sha256, "INTERNAL", Duration.ofDays(30), metadata);
        String idempotencyKey = "dev-grounded:" + MediaDevProjectRenderRuntime.sha256Hex(
                tenantId + "\u0000" + principalId + "\u0000" + requestId);
        MediaDevProjectRenderRuntime.Registered registered;
        try {
            registered = registrar.register(context, upload, idempotencyKey, bytes);
        } catch (IllegalArgumentException conflict) {
            if (conflict.getMessage() != null && conflict.getMessage().contains("Idempotency-Key")) {
                throw new GroundedRequestReusedException(conflict);
            }
            throw new GroundedRegistrationFailedException(conflict);
        } catch (RuntimeException failure) {
            throw new GroundedRegistrationFailedException(failure);
        }
        if (!registered.artifact().sha256().equals(sha256)) {
            throw new GroundedRegistrationFailedException(
                    new IllegalStateException("registered artifact digest does not match produced bytes"));
        }
        // This path owns a new ledger claim. An idempotent upload may reuse an artifact after an
        // interrupted earlier attempt, but only the ledger's replay branch replays the request.
        return new GroundedResult(registered.artifact(), lineage, document, false, resolution);
    }

    private static void requireContext(MediaDevProjectRenderRuntime.RegistrationContext context,
                                       String tenantId, String principalId, String requestId) {
        if (context == null || !tenantId.equals(context.tenantId()) || !principalId.equals(context.principalId())
                || !requestId.equals(context.requestId())) {
            throw new MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException(
                    "grounded analysis requires a matching server-resolved registration context");
        }
    }

    /** Reopens a registered grounded answer for its owner, with its registered document, or returns empty. */
    public Optional<GroundedResult> reopen(String tenantId, String principalId, String artifactId) {
        return runtime.artifact(tenantId, principalId, artifactId)
                .filter(artifact -> SCHEMA.equals(artifact.metadata().get("groundedSchema")))
                .map(artifact -> {
                    Map<String, Object> lineage = new LinkedHashMap<>();
                    for (String key : LINEAGE_KEYS) {
                        if (artifact.metadata().containsKey(key)) lineage.put(key, artifact.metadata().get(key));
                    }
                    ByteArrayOutputStream content = new ByteArrayOutputStream();
                    try {
                        Optional<?> copied = runtime.copyArtifactContent(tenantId, principalId, artifactId,
                                artifact.version(), content, 4 * 1024 * 1024);
                        if (copied.isEmpty()) return null;
                        byte[] bytes = content.toByteArray();
                        if (!artifact.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(bytes))
                                || !artifact.sha256().equals(lineage.get("resultSha256"))) return null;
                        Map<String, Object> document = JSON.readValue(bytes,
                                new tools.jackson.core.type.TypeReference<Map<String, Object>>() { });
                        if (!matchesRegisteredLineage(document, lineage)) return null;
                        return new GroundedResult(artifact, lineage, document, true, null);
                    } catch (IOException | RuntimeException unreadable) {
                        return null;
                    }
                });
    }

    private static boolean matchesRegisteredLineage(Map<String, Object> document, Map<String, Object> lineage) {
        return SCHEMA.equals(document.get("schema"))
                && KIND.equals(document.get("kind")) && KIND.equals(lineage.get("kind"))
                && document.get("requestId") instanceof String requestId && requestId.equals(lineage.get("requestId"))
                && document.get("question") instanceof String question && question.equals(lineage.get("question"))
                && document.get("source") instanceof Map<?, ?> source && source.equals(lineage.get("source"))
                && document.get("sourceClock") instanceof Map<?, ?> clock
                && clock.get("clockId") instanceof String clockId && clockId.equals(lineage.get("sourceClockId"))
                && document.get("answer") instanceof Map<?, ?> answer
                && answer.get("status") instanceof String status && status.equals(lineage.get("answerStatus"));
    }

    static String preview(byte[] bytes) { return new String(bytes, StandardCharsets.UTF_8); }
}
