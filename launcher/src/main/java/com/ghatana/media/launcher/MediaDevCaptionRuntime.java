package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRequestLedgerContracts.OutputRef;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.stt.local.WebVttWriter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * DEV_ONLY human caption correction (outside the canonical manifest/OpenAPI).
 *
 * <p>A correction takes one exact owner-visible WebVTT caption version (the unreviewed Whisper rendering from
 * {@link MediaDevSpeechRuntime}, or an earlier correction) and registers the caller's edited cues as a NEW immutable
 * {@code text/vtt} artifact. The base is never modified. Lineage records the exact parent version and digest, the
 * machine version the chain started from, the corrector principal (the authenticated caller; no request field names a
 * principal), the source audio and the rights decision.</p>
 *
 * <ul>
 *   <li><b>Optimistic concurrency, no overwrite:</b> the request names the exact version it edited
 *       ({@code expectedVersionId}); a different current version is {@code CAPTION_VERSION_CONFLICT}. Each parent
 *       version has at most one child: the child is registered under an idempotency key derived from the parent, so the
 *       durable idempotency store makes the race between two correctors atomic. The loser gets a conflict.</li>
 *   <li><b>Rights are re-resolved</b> for the exact source audio ({@code Scope.PROCESSING}) on every correction. A
 *       revoked, stale or unavailable decision refuses the correction with no new artifact.</li>
 *   <li><b>Use gate:</b> {@link #captionUseGate()} lets a timeline render require that the exact caption version has a
 *       current ACCEPT from an assigned reviewer and still-admitted rights.</li>
 * </ul>
 *
 * <p>Honesty boundary: the corrector is a DEV_ONLY authenticated principal, not a verified human; a correction is a
 * statement by that principal, makes no quality or approval claim and authorizes no delivery.</p>
 */
public final class MediaDevCaptionRuntime {
    public static final String SCHEMA = "media.dev.caption-version.v1";
    public static final String KIND_CORRECTED = "LOCAL_CAPTION_USER_CORRECTED";
    static final String KIND_REVISED_TRANSCRIPT = "LOCAL_STT_TRANSCRIPT_DEV_REVISED";
    static final String LANE_REVISE_TRANSCRIPT = "captions.revise-transcript";
    public static final String REVIEW_REQUIRED_ENV = "MEDIA_DEV_CAPTION_REVIEW_REQUIRED";
    static final long MAX_MILLIS = 24L * 3_600_000L;

    record CueInput(long startMillis, long endMillis, String text) { }

    public record CorrectionRequest(String requestId, String baseArtifactId, String expectedVersionId,
                                    List<CueInput> cues) {
        public CorrectionRequest {
            requestId = boundedId(requestId, "requestId");
            baseArtifactId = boundedId(baseArtifactId, "baseArtifactId");
            expectedVersionId = Objects.requireNonNull(expectedVersionId, "expectedVersionId");
            cues = List.copyOf(Objects.requireNonNull(cues, "cues"));
        }
    }

    /** Registered caption version with its durable lineage and parsed cues. */
    public record CaptionVersion(MediaArtifact artifact, Map<String, Object> lineage, List<MediaDevWebVtt.Cue> cues,
                                 boolean replayed) { }

    /** A text edit over the complete recognizer interval, not a new alignment measurement. */
    public record TranscriptRevisionRequest(String requestId, String baseArtifactId, String expectedVersionId,
                                            String correctedText) {
        public TranscriptRevisionRequest {
            requestId = boundedId(requestId, "requestId");
            baseArtifactId = boundedId(baseArtifactId, "baseArtifactId");
            expectedVersionId = boundedId(expectedVersionId, "expectedVersionId");
            Objects.requireNonNull(correctedText, "correctedText");
        }
    }

    /** Typed refusal; code and message never carry content. */
    public static final class CaptionRefusedException extends RuntimeException {
        private final int status;
        private final String code;
        private final Map<String, Object> details;
        CaptionRefusedException(int status, String code, String message) { this(status, code, message, Map.of()); }
        CaptionRefusedException(int status, String code, String message, Map<String, Object> details) {
            super(message, null, false, false);
            this.status = status;
            this.code = code;
            this.details = details;
        }
        public int status() { return status; }
        public String code() { return code; }
        public Map<String, Object> details() { return details; }
    }

    public static final class CaptionRegistrationFailedException extends IllegalStateException {
        CaptionRegistrationFailedException(Throwable cause) {
            super("caption version could not be registered as an immutable artifact", cause);
        }
    }

    /** Render-time check that one exact caption version may be used. */
    interface CaptionUseGate {
        /** @throws MediaDevProjectRenderRuntime.RenderNotSupportedException when the exact version may not be used. */
        void requireReviewed(String tenantId, String principalId, MediaArtifact caption);
    }


    private final MediaRuntime runtime;
    private final MediaDevProjectRenderRuntime.OutputRegistrar registrar;
    private final RightsConsentResolver rights;
    private final MediaDevReviewRuntime reviews;
    private final MediaDevRequestLedger ledger;
    private final MediaDevDubSupport revisionSupport;
    static final String LANE_CORRECT = "captions.correct";

    MediaDevCaptionRuntime(MediaRuntime runtime, MediaDevProjectRenderRuntime.OutputRegistrar registrar,
                           RightsConsentResolver rights, MediaDevReviewRuntime reviews) {
        this(runtime, registrar, rights, reviews, MediaDevRequestLedger.inMemory());
    }

    MediaDevCaptionRuntime(MediaRuntime runtime, MediaDevProjectRenderRuntime.OutputRegistrar registrar,
                           RightsConsentResolver rights, MediaDevReviewRuntime reviews,
                           MediaDevRequestLedger ledger) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.registrar = Objects.requireNonNull(registrar, "registrar");
        this.rights = rights == null ? RightsConsentResolver.unavailable() : rights;
        this.reviews = reviews;
        this.revisionSupport = new MediaDevDubSupport(runtime, registrar, this.rights);
    }

    static MediaDevCaptionRuntime compose(MediaRuntime runtime, RightsConsentResolver rights,
                                          MediaDevReviewRuntime reviews) {
        return compose(runtime, rights, reviews, MediaDevRequestLedger.inMemory());
    }

    static MediaDevCaptionRuntime compose(MediaRuntime runtime, RightsConsentResolver rights,
                                          MediaDevReviewRuntime reviews, MediaDevRequestLedger ledger) {
        return new MediaDevCaptionRuntime(runtime, MediaDevProjectRenderRuntime.canonicalRegistrar(runtime), rights,
                reviews, ledger);
    }

    // ---- read ----

    /** Reopens one caption version for its owner, or empty when absent, not a caption, or another owner's. */
    public Optional<CaptionVersion> reopen(String tenantId, String principalId, String artifactId) {
        Optional<MediaArtifact> found = runtime.artifact(tenantId, principalId, artifactId)
                .filter(MediaDevCaptionRuntime::isCaptionVersion);
        if (found.isEmpty()) return Optional.empty();
        MediaArtifact artifact = found.get();
        Map<String, Object> lineage = lineageOf(artifact);
        Map<String, Object> source = requireBoundLineage(tenantId, principalId, lineage);
        // A persisted machine output or correction is not a current disclosure grant.
        requireRights(tenantId, source, KIND_CORRECTED.equals(lineage.get("kind"))
                ? "caption-correction" : "transcription");
        List<MediaDevWebVtt.Cue> cues = parse(readExact(tenantId, principalId, artifact));
        return Optional.of(new CaptionVersion(artifact, lineage, cues, true));
    }

    /** Review use of the exact version, when the review lane is enabled. */
    public Optional<MediaDevReviewRuntime.SubjectReviewStatus> reviewStatus(String tenantId, String principalId,
                                                                            MediaArtifact artifact) {
        if (reviews == null) return Optional.empty();
        return Optional.of(reviews.artifactReviewStatus(tenantId, principalId, artifact.artifactId(),
                artifact.versionId()));
    }

    // ---- correct ----

    /**
     * Revise the complete machine transcript and derive a caption from that exact new artifact.
     * The recognizer's enclosing interval is retained as a coarse window. No word alignment is
     * inferred from the edited text. These are DEV artifacts, not canonical STT store revisions.
     */
    /** Verify the wire correction against the exact immutable machine output before revising it. */
    void requireCorrectionBase(MediaDevProjectRenderRuntime.RegistrationContext context, String tenantId,
            String principalId, TranscriptRevisionRequest request, String transcriptVersion, String sourceVersion,
            String originalText) {
        requireContext(context, tenantId, principalId, request.requestId());
        MediaArtifact base = revisionSupport.exact(tenantId, principalId, request.baseArtifactId(), request.expectedVersionId());
        if (!MediaDevSpeechRuntime.KIND_CAPTIONS.equals(base.metadata().get("kind")) || !isCaptionVersion(base)) {
            throw invalidParent();
        }
        var lineage = lineageOf(base);
        var source = map(lineage.get("source"));
        if (source == null || !sourceVersion.equals(source.get("artifactVersionId"))) throw invalidParent();
        revisionSupport.requireOutputWorkspace(context, base);
        requireRights(tenantId, source);
        var ref = requireExactTranscript(tenantId, principalId, lineage, source);
        if (!transcriptVersion.equals(ref.get("artifactVersionId"))) throw invalidParent();
        var transcript = revisionSupport.exact(tenantId, principalId, str(ref.get("artifactId")), transcriptVersion);
        revisionSupport.requireOutputWorkspace(context, transcript);
        try {
            var document = MediaDevDubSupport.JSON.readTree(revisionSupport.read(tenantId, principalId, transcript));
            if (!"media.dev.speech-transcript.v1".equals(document.path("schema").asString(""))
                    || !originalText.equals(document.path("text").asString(""))) {
                throw new CaptionRefusedException(409, "TRANSCRIPT_BASE_CONFLICT", "the original transcript does not match");
            }
        } catch (CaptionRefusedException failure) {
            throw failure;
        } catch (RuntimeException malformed) {
            throw invalidParent();
        }
    }

    public CaptionVersion reviseTranscript(MediaDevProjectRenderRuntime.RegistrationContext context,
            String tenantId, String principalId, TranscriptRevisionRequest request) {
        requireContext(context, tenantId, principalId, request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.CAPTION_DRAFT_WRITE_SCOPE);
        context.authorize(MediaSharedWorkspaceMembership.CAPTION_VERSION_WRITE_SCOPE);
        return runtime.devAdmission().run(MediaDevRenderAdmission.LANE_CREATIVE, "transcript_revise", tenantId,
                () -> reviseTranscriptAdmitted(context, tenantId, principalId, request));
    }

    private CaptionVersion reviseTranscriptAdmitted(MediaDevProjectRenderRuntime.RegistrationContext context,
            String tenantId, String principalId, TranscriptRevisionRequest request) {
        MediaArtifact base = revisionSupport.exact(tenantId, principalId, request.baseArtifactId(), request.expectedVersionId());
        if (!MediaDevSpeechRuntime.KIND_CAPTIONS.equals(base.metadata().get("kind")) || !isCaptionVersion(base)) {
            throw new CaptionRefusedException(422, "CAPTION_BASE_NOT_SUPPORTED",
                    "a transcript revision requires the original machine caption");
        }
        Map<String, Object> baseLineage = lineageOf(base);
        Map<String, Object> source = map(baseLineage.get("source"));
        if (source == null) throw invalidParent();
        Map<String, Object> originalRef = requireExactTranscript(tenantId, principalId, baseLineage, source);
        MediaArtifact original = revisionSupport.exact(tenantId, principalId,
                str(originalRef.get("artifactId")), str(originalRef.get("artifactVersionId")));
        revisionSupport.requireOutputWorkspace(context, base);
        revisionSupport.requireOutputWorkspace(context, original);
        MediaArtifact sourceArtifact = requireRevisionSource(context, tenantId, principalId, source);
        String rightsEvidence = requireRights(tenantId, source);
        List<MediaDevWebVtt.Cue> machineCues = parse(readExact(tenantId, principalId, base));
        List<MediaDevWebVtt.Cue> revisedCues = revisedCues(machineCues, request.correctedText());
        Map<String, Object> document = revisedTranscriptDocument(
                revisionSupport.read(tenantId, principalId, original), machineCues, revisedCues.getFirst().text(),
                request.requestId());
        byte[] transcriptBytes = jsonBytes(document);
        byte[] captionBytes = serialize(revisedCues);
        String fingerprint = MediaDevRequestLedger.fingerprint("media.dev.transcript.revise.v1",
                base.artifactId(), base.versionId(), base.sha256(), original.sha256(), request.correctedText());
        Runnable reauthorize = () -> {
            revisionSupport.requireOutputWorkspace(context, base);
            revisionSupport.requireOutputWorkspace(context, original);
            revisionSupport.requireOutputWorkspace(context, sourceArtifact);
            if (!sourceArtifact.sha256().equals(requireRevisionSource(context, tenantId, principalId, source).sha256())) {
                throw invalidParent();
            }
            if (!rightsEvidence.equals(requireRights(tenantId, source))) throw denied("RIGHTS_DECISION_STALE");
            revisionSupport.exact(tenantId, principalId, base.artifactId(), base.versionId());
            revisionSupport.exact(tenantId, principalId, original.artifactId(), original.versionId());
        };
        return ledger.run(tenantId, principalId, LANE_REVISE_TRANSCRIPT, request.requestId(), fingerprint,
                outputs -> {
                    if (outputs.size() != 2) throw MediaDevRequestLedger.outputUnavailable(LANE_REVISE_TRANSCRIPT);
                    var captionRef = outputs.get(1);
                    CaptionVersion result = reopen(tenantId, principalId, captionRef.artifactId())
                            .filter(found -> MediaDevRequestLedger.matchesOutput(found.artifact(), captionRef))
                            .orElseThrow(() -> MediaDevRequestLedger.outputUnavailable(LANE_REVISE_TRANSCRIPT));
                    Map<String, Object> ref = map(result.lineage().get("transcript"));
                    if (ref == null || !outputs.getFirst().artifactId().equals(ref.get("artifactId"))
                            || !outputs.getFirst().versionId().equals(ref.get("artifactVersionId"))) {
                        throw MediaDevRequestLedger.outputUnavailable(LANE_REVISE_TRANSCRIPT);
                    }
                    return result;
                },
                () -> {
                    Map<String, Object> transcriptLineage = new LinkedHashMap<>();
                    transcriptLineage.put("speechSchema", MediaDevSpeechRuntime.SCHEMA);
                    transcriptLineage.put("scope", "DEV_ONLY");
                    transcriptLineage.put("kind", KIND_REVISED_TRANSCRIPT);
                    transcriptLineage.put("requestId", request.requestId());
                    transcriptLineage.put("source", source);
                    if (baseLineage.containsKey("sourceClockEvidence")) {
                        transcriptLineage.put("sourceClockEvidence", baseLineage.get("sourceClockEvidence"));
                    }
                    transcriptLineage.put("parent", MediaDevDubSupport.ref(original));
                    transcriptLineage.put("language", baseLineage.get("language"));
                    transcriptLineage.put("rightsDecision", rightsEvidence);
                    transcriptLineage.put("editedByPrincipalId", principalId);
                    transcriptLineage.put("timing", "COARSE_RECOGNIZER_INTERVAL_NO_WORD_ALIGNMENT");
                    transcriptLineage.put("note", "DEV artifact revision by the authenticated principal; no canonical "
                            + "transcript admission, verified human authorship, review or quality claim.");
                    var transcript = registerRevisionOutput(context, base, "dev-transcript-revision:v1:",
                            "transcript-revised.json", "application/json", transcriptBytes, transcriptLineage, reauthorize);
                    Map<String, Object> lineage = new LinkedHashMap<>();
                    lineage.put("captionSchema", SCHEMA);
                    lineage.put("scope", "DEV_ONLY");
                    lineage.put("kind", KIND_CORRECTED);
                    lineage.put("requestId", request.requestId());
                    Map<String, Object> parent = new LinkedHashMap<>(MediaDevDubSupport.ref(base));
                    parent.put("kind", MediaDevSpeechRuntime.KIND_CAPTIONS);
                    lineage.put("parent", parent);
                    lineage.put("machineVersion", MediaDevDubSupport.ref(base));
                    lineage.put("transcript", MediaDevDubSupport.ref(transcript.artifact()));
                    lineage.put("transcriptArtifactId", transcript.artifact().artifactId());
                    lineage.put("correctionNumber", 1);
                    lineage.put("correctedByPrincipalId", principalId);
                    lineage.put("source", source);
                    if (baseLineage.containsKey("sourceClockEvidence")) {
                        lineage.put("sourceClockEvidence", baseLineage.get("sourceClockEvidence"));
                    }
                    lineage.put("language", baseLineage.get("language"));
                    lineage.put("rightsDecision", rightsEvidence);
                    lineage.put("cueCount", 1);
                    lineage.put("edit", Edit.between(machineCues, revisedCues).view());
                    lineage.put("note", "Caption rendered from the exact DEV transcript revision using its coarse "
                            + "recognizer interval; not a reviewed or word-aligned caption.");
                    var caption = registerRevisionOutput(context, base, "dev-caption:v1:",
                            "captions-from-transcript.vtt", "text/vtt", captionBytes, lineage, reauthorize);
                    return new CaptionVersion(caption.artifact(), lineage, revisedCues, caption.replayed());
                },
                result -> {
                    Map<String, Object> ref = map(result.lineage().get("transcript"));
                    return List.of(new OutputRef("transcript", str(ref.get("artifactId")), str(ref.get("artifactVersionId"))),
                            new OutputRef("caption", result.artifact().artifactId(), result.artifact().versionId()));
                },
                () -> new CaptionRefusedException(409, "CAPTION_REQUEST_ID_REUSED",
                        "this requestId was already used for a different transcript revision"));
    }

    private MediaDevProjectRenderRuntime.Registered registerRevisionOutput(
            MediaDevProjectRenderRuntime.RegistrationContext context, MediaArtifact base, String keyPrefix,
            String name, String contentType, byte[] bytes, Map<String, Object> lineage, Runnable reauthorize) {
        Map<String, Object> metadata = new LinkedHashMap<>(lineage);
        metadata.put("purpose", "caption-correction");
        String digest = MediaDevProjectRenderRuntime.sha256Hex(bytes);
        UploadRequest upload = new UploadRequest(context.tenantId(), context.principalId(), name, contentType,
                bytes.length, digest, base.classification(), Duration.ofDays(30), metadata);
        String key = keyPrefix + MediaDevProjectRenderRuntime.sha256Hex(
                (context.tenantId() + "\u0000" + context.principalId() + "\u0000" + base.artifactId() + "\u0000"
                        + base.versionId()).getBytes(StandardCharsets.UTF_8));
        try {
            context.authorize(MediaSharedWorkspaceMembership.CAPTION_VERSION_WRITE_SCOPE);
            var result = registrar.register(context, upload, key, bytes, () -> {
                context.authorize(MediaSharedWorkspaceMembership.CAPTION_DRAFT_WRITE_SCOPE);
                context.authorize(MediaSharedWorkspaceMembership.CAPTION_VERSION_WRITE_SCOPE);
                reauthorize.run();
            });
            if (!digest.equals(result.artifact().sha256())) throw invalidParent();
            return result;
        } catch (IllegalArgumentException conflict) {
            if (conflict.getMessage() != null && conflict.getMessage().contains("Idempotency-Key")) {
                throw new CaptionRefusedException(409, "CAPTION_VERSION_CONFLICT",
                        "this caption version already has a correction; reload the current version");
            }
            throw conflict;
        } catch (CaptionRefusedException | MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException
                 | MediaDevProjectRenderRuntime.SourceVersionUnavailableException refusal) {
            throw refusal;
        } catch (RuntimeException failure) {
            throw new CaptionRegistrationFailedException(failure);
        }
    }

    static List<MediaDevWebVtt.Cue> revisedCues(List<MediaDevWebVtt.Cue> machine, String correctedText) {
        if (machine.isEmpty()) throw invalidParent();
        validate(machine.stream().map(c -> new CueInput(c.startMillis(), c.endMillis(), c.text())).toList());
        String original = String.join(" ", machine.stream().map(MediaDevWebVtt.Cue::text).toList());
        if (correctedText.isBlank() || correctedText.equals(original)) {
            throw new CaptionRefusedException(422, "TRANSCRIPT_UNCHANGED", "a distinct transcript text is required");
        }
        return validate(List.of(new CueInput(machine.getFirst().startMillis(), machine.getLast().endMillis(), correctedText)));
    }

    static Map<String, Object> revisedTranscriptDocument(byte[] original, List<MediaDevWebVtt.Cue> cues,
            String text, String requestId) {
        try {
            var document = MediaDevDubSupport.JSON.readTree(original);
            if (!"media.dev.speech-transcript.v1".equals(document.path("schema").asString(""))
                    || document.path("language").asString("").isBlank()
                    || !document.path("segments").isArray() || document.path("segments").isEmpty()
                    || document.path("segments").size() > MediaDevWebVtt.MAX_CUES) {
                throw invalidParent();
            }
            List<WebVttWriter.Cue> rendered = new ArrayList<>();
            for (int i = 0; i < document.path("segments").size(); i++) {
                var segment = document.path("segments").get(i);
                if (!segment.path("startMillis").isIntegralNumber() || !segment.path("endMillis").isIntegralNumber()
                        || !segment.path("text").isString()) throw invalidParent();
                long start = segment.path("startMillis").longValue();
                long end = segment.path("endMillis").longValue();
                String segmentText = segment.path("text").asString("");
                if (start < 0 || end <= start || end > MAX_MILLIS || segmentText.isBlank()) throw invalidParent();
                rendered.add(new WebVttWriter.Cue(start, end, segmentText));
            }
            // The machine VTT uses this writer's escaping and ordered-window normalization.
            // Compare its exact parsed projection rather than treating escaped text as transcript text.
            if (!MediaDevWebVtt.parse(WebVttWriter.write(rendered)).equals(cues)) throw invalidParent();
            return Map.of("schema", "media.dev.speech-transcript-revision.v1", "language",
                    document.path("language").asString(""), "text", text,
                    "segments", List.of(Map.of("startMillis", cues.getFirst().startMillis(),
                            "endMillis", cues.getLast().endMillis(), "text", text)),
                    "segmentTimeBase", "coarse enclosing recognizer interval; word alignment unavailable",
                    "registration", Map.of("requestId", requestId));
        } catch (CaptionRefusedException refused) {
            throw refused;
        } catch (RuntimeException malformed) {
            throw invalidParent();
        }
    }

    private static byte[] jsonBytes(Map<String, Object> document) {
        return MediaDevDubSupport.JSON.writeValueAsBytes(document);
    }

    public CaptionVersion correct(String tenantId, String principalId, CorrectionRequest request) {
        throw new MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException(
                "caption correction requires a server-resolved producer and output registration context");
    }

    public CaptionVersion correct(MediaDevProjectRenderRuntime.RegistrationContext context,
                                  String tenantId, String principalId, CorrectionRequest request) {
        Objects.requireNonNull(request, "request");
        requireContext(context, tenantId, principalId, request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.CAPTION_DRAFT_WRITE_SCOPE);
        context.authorize(MediaSharedWorkspaceMembership.CAPTION_VERSION_WRITE_SCOPE);
        return runtime.devAdmission().run(MediaDevRenderAdmission.LANE_CREATIVE, "caption_correct", tenantId,
                () -> correctAdmitted(context, tenantId, principalId, request));
    }

    private CaptionVersion correctAdmitted(MediaDevProjectRenderRuntime.RegistrationContext context,
                                           String tenantId, String principalId, CorrectionRequest request) {
        context.authorize(MediaSharedWorkspaceMembership.CAPTION_DRAFT_WRITE_SCOPE);
        context.authorize(MediaSharedWorkspaceMembership.CAPTION_VERSION_WRITE_SCOPE);
        MediaArtifact base = runtime.artifact(tenantId, principalId, request.baseArtifactId())
                .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
        if (!base.versionId().equals(request.expectedVersionId())) {
            throw new CaptionRefusedException(409, "CAPTION_VERSION_CONFLICT",
                    "the caption version you edited is not the current version of this caption; reload it",
                    Map.of("expectedVersionId", request.expectedVersionId(),
                            "currentVersionId", base.versionId()));
        }
        if (!isCaptionVersion(base)) {
            throw new CaptionRefusedException(422, "CAPTION_BASE_NOT_SUPPORTED",
                    "only a DEV_ONLY machine WebVTT or an earlier correction can be corrected");
        }
        Map<String, Object> baseLineage = lineageOf(base);
        Map<String, Object> source = map(baseLineage.get("source"));
        if (source == null) {
            throw new CaptionRefusedException(422, "CAPTION_BASE_NOT_SUPPORTED",
                    "the caption version has no recorded source audio to authorize against");
        }
        Map<String, Object> transcript = requireExactTranscript(tenantId, principalId, baseLineage, source);
        String rightsEvidence = requireRights(tenantId, source);

        List<MediaDevWebVtt.Cue> parentCues = parse(readExact(tenantId, principalId, base));
        List<MediaDevWebVtt.Cue> cues = validate(request.cues());
        Edit edit = Edit.between(parentCues, cues);
        if (edit.unchanged()) {
            throw new CaptionRefusedException(422, "CAPTION_UNCHANGED",
                    "the edited cues are identical to the base version; nothing was registered");
        }
        byte[] bytes = serialize(cues);

        Map<String, Object> lineage = new LinkedHashMap<>();
        lineage.put("captionSchema", SCHEMA);
        lineage.put("scope", "DEV_ONLY");
        lineage.put("kind", KIND_CORRECTED);
        lineage.put("requestId", request.requestId());
        Map<String, Object> parent = new LinkedHashMap<>();
        parent.put("artifactId", base.artifactId());
        parent.put("artifactVersionId", base.versionId());
        parent.put("sha256", base.sha256());
        parent.put("kind", String.valueOf(baseLineage.get("kind")));
        lineage.put("parent", parent);
        Map<String, Object> machine = map(baseLineage.get("machineVersion"));
        if (machine == null) {
            machine = new LinkedHashMap<>();
            machine.put("artifactId", base.artifactId());
            machine.put("artifactVersionId", base.versionId());
            machine.put("sha256", base.sha256());
        }
        lineage.put("machineVersion", machine);
        lineage.put("transcript", transcript);
        lineage.put("transcriptArtifactId", transcript.get("artifactId"));
        Object priorNumber = baseLineage.get("correctionNumber");
        lineage.put("correctionNumber", (priorNumber instanceof Number number ? number.intValue() : 0) + 1);
        lineage.put("correctedByPrincipalId", principalId);
        lineage.put("source", source);
        if (baseLineage.containsKey("sourceClockEvidence")) {
            lineage.put("sourceClockEvidence", baseLineage.get("sourceClockEvidence"));
        }
        lineage.put("language", baseLineage.getOrDefault("language", "en"));
        lineage.put("rightsDecision", rightsEvidence);
        lineage.put("cueCount", cues.size());
        lineage.put("edit", edit.view());
        lineage.put("note", "Edited caption text and timing registered as a new version by a DEV_ONLY "
                + "authenticated principal; human authorship is not verified and no review, quality, approval "
                + "or delivery claim is made.");
        // Rights were re-resolved above on every call (a revoked source refuses even a replay). The ledger maps the
        // requestId to the registered correction, so a retry of the same correction replays it (200) and the same
        // requestId with different cues is refused.
        StringBuilder cueCanonical = new StringBuilder();
        for (MediaDevWebVtt.Cue cue : cues) {
            cueCanonical.append(cue.startMillis()).append('>').append(cue.endMillis()).append('=')
                    .append(cue.text().length()).append(':').append(cue.text()).append('|');
        }
        String fingerprint = MediaDevRequestLedger.fingerprint("media.dev.caption.correct.v1", base.artifactId(),
                base.versionId(), base.sha256(), cueCanonical.toString());
        return ledger.run(tenantId, principalId, LANE_CORRECT, request.requestId(), fingerprint,
                outputs -> {
                    OutputRef ref = outputs.getFirst();
                    return reopen(tenantId, principalId, ref.artifactId())
                            .filter(found -> MediaDevRequestLedger.matchesOutput(found.artifact(), ref))
                            .orElseThrow(() -> MediaDevRequestLedger.outputUnavailable(LANE_CORRECT));
                },
                () -> registerCorrection(context, tenantId, principalId, request, base, lineage, cues, bytes),
                version -> List.of(new OutputRef("caption", version.artifact().artifactId(),
                        version.artifact().versionId())),
                () -> new CaptionRefusedException(409, "CAPTION_REQUEST_ID_REUSED",
                        "this requestId was already used with a different caption correction",
                        Map.of("expectedVersionId", request.expectedVersionId())));
    }

    private CaptionVersion registerCorrection(MediaDevProjectRenderRuntime.RegistrationContext context,
                                              String tenantId, String principalId, CorrectionRequest request,
                                              MediaArtifact base, Map<String, Object> lineage,
                                              List<MediaDevWebVtt.Cue> cues, byte[] bytes) {
        context.authorize(MediaSharedWorkspaceMembership.CAPTION_DRAFT_WRITE_SCOPE);
        context.authorize(MediaSharedWorkspaceMembership.CAPTION_VERSION_WRITE_SCOPE);
        Map<String, Object> metadata = new LinkedHashMap<>(lineage);
        metadata.put("purpose", "caption-correction");
        UploadRequest upload = new UploadRequest(tenantId, principalId,
                "captions-corrected-" + safeName(base.artifactId()) + ".vtt", "text/vtt", bytes.length,
                MediaDevProjectRenderRuntime.sha256Hex(bytes), base.classification(), Duration.ofDays(30), metadata);
        // One child per parent version: the idempotency key binds the parent, so a second corrector of the same
        // parent collides in the durable idempotency store instead of silently forking or overwriting the chain.
        String idempotencyKey = "dev-caption:v1:" + MediaDevProjectRenderRuntime.sha256Hex(
                (tenantId + "\u0000" + principalId + "\u0000" + base.artifactId() + "\u0000"
                        + base.versionId()).getBytes(StandardCharsets.UTF_8));
        MediaDevProjectRenderRuntime.Registered registered;
        try {
            registered = registrar.register(context, upload, idempotencyKey, bytes, () -> {
                context.authorize(MediaSharedWorkspaceMembership.CAPTION_DRAFT_WRITE_SCOPE);
                context.authorize(MediaSharedWorkspaceMembership.CAPTION_VERSION_WRITE_SCOPE);
                // Upload staging is asynchronous with respect to rights and artifact expiry.
                // Commit only against the exact parent and grant recorded in this correction.
                runtime.artifact(tenantId, principalId, base.artifactId())
                        .filter(current -> current.versionId().equals(base.versionId())
                                && current.sha256().equals(base.sha256()) && isCaptionVersion(current))
                        .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
                String currentRights = requireRights(tenantId, map(lineage.get("source")));
                if (!currentRights.equals(lineage.get("rightsDecision"))) throw denied("RIGHTS_DECISION_STALE");
            });
        } catch (CaptionRefusedException | MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException
                 | MediaDevProjectRenderRuntime.SourceVersionUnavailableException refusal) {
            throw refusal;
        } catch (IllegalArgumentException conflict) {
            if (conflict.getMessage() != null && conflict.getMessage().contains("Idempotency-Key")) {
                throw new CaptionRefusedException(409, "CAPTION_VERSION_CONFLICT",
                        "this caption version already has a correction (or the requestId was used for different "
                                + "cues); reload the caption and edit the current version",
                        Map.of("expectedVersionId", request.expectedVersionId()));
            }
            throw new CaptionRegistrationFailedException(conflict);
        } catch (RuntimeException failure) {
            throw new CaptionRegistrationFailedException(failure);
        }
        MediaArtifact artifact = registered.artifact();
        if (!artifact.sha256().equals(upload.expectedSha256())) {
            throw new CaptionRegistrationFailedException(
                    new IllegalStateException("registered artifact digest does not match the corrected cues"));
        }
        return new CaptionVersion(artifact, lineage, cues, registered.replayed());
    }

    private static void requireContext(MediaDevProjectRenderRuntime.RegistrationContext context,
                                       String tenantId, String principalId, String requestId) {
        if (context == null || !tenantId.equals(context.tenantId()) || !principalId.equals(context.principalId())
                || !requestId.equals(context.requestId())) {
            throw new MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException(
                    "caption correction requires a matching server-resolved registration context");
        }
    }

    // ---- use gate ----

    CaptionUseGate captionUseGate() {
        return (tenantId, principalId, caption) -> {
            if (!isCaptionVersion(caption)) {
                throw new MediaDevProjectRenderRuntime.RenderNotSupportedException("CAPTION_NOT_REVIEWED",
                        "review-required rendering accepts only DEV_ONLY caption versions");
            }
            if (reviews == null) {
                throw new MediaDevProjectRenderRuntime.RenderNotSupportedException("CAPTION_NOT_REVIEWED",
                        "the DEV_ONLY review lane is not enabled, so no caption version can be reviewed");
            }
            var status = reviews.artifactReviewStatus(tenantId, principalId, caption.artifactId(),
                    caption.versionId());
            if (!status.acceptedByAssignedReviewer()) {
                throw new MediaDevProjectRenderRuntime.RenderNotSupportedException("CAPTION_NOT_REVIEWED",
                        "the exact caption version has no current ACCEPT from an assigned reviewer");
            }
            try {
                Map<String, Object> source = requireBoundLineage(tenantId, principalId, lineageOf(caption));
                requireRights(tenantId, source);
            } catch (CaptionRefusedException refused) {
                if (refused.code().startsWith("CAPTION_")) {
                    throw new MediaDevProjectRenderRuntime.RenderNotSupportedException("CAPTION_NOT_REVIEWED",
                            "the exact caption source or parent lineage is unavailable or inconsistent");
                }
                throw new MediaDevProjectRenderRuntime.RenderNotSupportedException("CAPTION_RIGHTS_NOT_ADMITTED",
                        "source rights no longer admit use of this caption version: " + refused.code());
            }
        };
    }

    // ---- helpers ----

    /** Verify the exact source and typed ancestry before disclosure or reviewed use. */
    private Map<String, Object> requireBoundLineage(String tenantId, String principalId, Map<String, Object> lineage) {
        Map<String, Object> source = map(lineage.get("source"));
        if (source == null || !(source.get("artifactId") instanceof String id) || id.isBlank()
                || !(source.get("artifactVersionId") instanceof String version) || version.isBlank()
                || !(source.get("sha256") instanceof String digest) || !digest.matches("[0-9a-f]{64}")
                || !(source.get("contentType") instanceof String contentType)) throw invalidParent();
        MediaArtifact original = runtime.artifact(tenantId, principalId,
                new MediaArtifactVersionReference(id, version)).orElseThrow(MediaDevCaptionRuntime::invalidParent);
        if (!digest.equals(original.sha256()) || !contentType.equals(original.contentType())
                || !contentType.toLowerCase(java.util.Locale.ROOT).startsWith("audio/")) throw invalidParent();
        requireExactTranscript(tenantId, principalId, lineage, source);
        if (KIND_CORRECTED.equals(lineage.get("kind"))) requireExactParent(tenantId, principalId, lineage, source);
        return source;
    }

    private MediaArtifact requireRevisionSource(MediaDevProjectRenderRuntime.RegistrationContext context,
            String tenantId, String principalId, Map<String, Object> source) {
        MediaArtifact artifact = revisionSupport.exact(tenantId, principalId, str(source.get("artifactId")),
                str(source.get("artifactVersionId")));
        if (!artifact.sha256().equals(source.get("sha256"))) throw invalidParent();
        revisionSupport.requireOutputWorkspace(context, artifact);
        return artifact;
    }

    private String requireRights(String tenantId, Map<String, Object> source) {
        return requireRights(tenantId, source, "caption-correction");
    }

    private String requireRights(String tenantId, Map<String, Object> source, String purpose) {
        Resolution resolution;
        try {
            resolution = rights.resolve(new ResolutionRequest(tenantId, str(source.get("artifactId")),
                    str(source.get("artifactVersionId")), str(source.get("sha256")), Scope.PROCESSING,
                    purpose));
        } catch (RuntimeException unavailable) {
            throw new CaptionRefusedException(422, "RIGHTS_AUTHORITY_UNAVAILABLE",
                    "source rights and consent could not be resolved for this correction");
        }
        return switch (resolution.verdict()) {
            case ADMITTED -> "rights-attestation:" + String.join(",", resolution.attestationIds());
            case UNAVAILABLE -> throw new CaptionRefusedException(422, "RIGHTS_AUTHORITY_UNAVAILABLE",
                    "source rights and consent could not be resolved for this correction");
            case DENIED -> throw denied("RIGHTS_DECISION_DENIED");
            case REVOKED -> throw denied("RIGHTS_DECISION_REVOKED");
            case STALE -> throw denied("RIGHTS_DECISION_STALE");
            case MISMATCH -> throw denied("RIGHTS_DECISION_MISMATCH");
        };
    }

    /** A caption may be edited only against the immutable transcript from which it was rendered. */
    private Map<String, Object> requireExactTranscript(String tenantId, String principalId,
                                                        Map<String, Object> lineage, Map<String, Object> source) {
        Map<String, Object> reference = map(lineage.get("transcript"));
        if (reference == null || !(reference.get("artifactId") instanceof String id) || id.isBlank()
                || !id.equals(lineage.get("transcriptArtifactId"))
                || !(reference.get("artifactVersionId") instanceof String version) || version.isBlank()
                || !(reference.get("sha256") instanceof String digest) || !digest.matches("[0-9a-f]{64}")) {
            throw new CaptionRefusedException(422, "CAPTION_TRANSCRIPT_NOT_BOUND",
                    "the caption has no complete exact transcript reference");
        }
        MediaArtifact transcript = runtime.artifact(tenantId, principalId,
                new MediaArtifactVersionReference(id, version)).orElse(null);
        boolean revised = transcript != null && KIND_REVISED_TRANSCRIPT.equals(transcript.metadata().get("kind"));
        if (transcript == null || !version.equals(transcript.versionId()) || !digest.equals(transcript.sha256())
                || !"application/json".equals(transcript.contentType())
                || !MediaDevSpeechRuntime.SCHEMA.equals(transcript.metadata().get("speechSchema"))
                || !(MediaDevSpeechRuntime.KIND_TRANSCRIPT.equals(transcript.metadata().get("kind")) || revised)
                || !source.equals(transcript.metadata().get("source"))
                || !Objects.equals(lineage.get("language"), transcript.metadata().get("language"))
                || MediaDevSpeechRuntime.KIND_CAPTIONS.equals(lineage.get("kind"))
                   && !Objects.equals(lineage.get("requestId"), transcript.metadata().get("requestId"))) {
            throw new CaptionRefusedException(422, "CAPTION_TRANSCRIPT_MISMATCH",
                    "the caption's exact transcript is unavailable or does not match its source");
        }
        requireSourceClock(tenantId, principalId, lineage, transcript, source);
        if (revised) requireRevisionParent(tenantId, principalId, transcript, source);
        return Map.of("artifactId", id, "artifactVersionId", version, "sha256", digest);
    }

    /** Recompute any DEV PCM receipt from the immutable source, never from caller metadata alone. */
    private void requireSourceClock(String tenantId, String principalId, Map<String, Object> lineage,
                                    MediaArtifact transcript, Map<String, Object> source) {
        Object claimed = lineage.get("sourceClockEvidence");
        Object parentClaim = transcript.metadata().get("sourceClockEvidence");
        if (claimed == null && parentClaim == null) return; // legacy unqualified output
        if (claimed == null || parentClaim == null || !java.util.Arrays.equals(
                MediaDevSourceClockEvidence.canonicalJson(claimed),
                MediaDevSourceClockEvidence.canonicalJson(parentClaim))) throw invalidParent();
        MediaArtifact original = runtime.artifact(tenantId, principalId, new MediaArtifactVersionReference(
                str(source.get("artifactId")), str(source.get("artifactVersionId")))).orElseThrow(
                        MediaDevCaptionRuntime::invalidParent);
        if (!original.sha256().equals(source.get("sha256"))
                || original.sizeBytes() > MediaDevSpeechRuntime.MAX_SOURCE_BYTES) throw invalidParent();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream((int) original.sizeBytes());
        try {
            runtime.copyArtifactContent(tenantId, principalId, original.artifactId(), original.version(), bytes,
                    MediaDevSpeechRuntime.MAX_SOURCE_BYTES).orElseThrow(MediaDevCaptionRuntime::invalidParent);
            Object measured = MediaDevSourceClockEvidence.pcmReceipt(original, bytes.toByteArray())
                    .orElseThrow(MediaDevCaptionRuntime::invalidParent);
            if (!java.util.Arrays.equals(MediaDevSourceClockEvidence.canonicalJson(claimed),
                    MediaDevSourceClockEvidence.canonicalJson(measured))) throw invalidParent();
        } catch (IOException | IllegalArgumentException unavailable) {
            throw invalidParent();
        }
    }

    /** A DEV revision must retain the exact original machine transcript and source binding. */
    private Map<String, Object> requireRevisionParent(String tenantId, String principalId, MediaArtifact revision,
                                                      Map<String, Object> source) {
        Map<String, Object> parent = map(revision.metadata().get("parent"));
        if (parent == null || !(parent.get("artifactId") instanceof String id)
                || !(parent.get("artifactVersionId") instanceof String version)
                || !(parent.get("sha256") instanceof String digest)) throw invalidParent();
        MediaArtifact original = revisionSupport.exact(tenantId, principalId, id, version);
        if (!digest.equals(original.sha256())
                || !MediaDevSpeechRuntime.SCHEMA.equals(original.metadata().get("speechSchema"))
                || !MediaDevSpeechRuntime.KIND_TRANSCRIPT.equals(original.metadata().get("kind"))
                || !source.equals(original.metadata().get("source"))
                || !Objects.equals(revision.metadata().get("language"), original.metadata().get("language"))) {
            throw invalidParent();
        }
        return parent;
    }

    /** Verify the immediate immutable parent and its shared source/transcript bindings on readback. */
    private void requireExactParent(String tenantId, String principalId, Map<String, Object> lineage,
                                    Map<String, Object> source) {
        Map<String, Object> ref = map(lineage.get("parent"));
        if (ref == null || !(ref.get("artifactId") instanceof String id) || id.isBlank()
                || !(ref.get("artifactVersionId") instanceof String version) || version.isBlank()
                || !(ref.get("sha256") instanceof String digest) || !digest.matches("[0-9a-f]{64}")) {
            throw invalidParent();
        }
        MediaArtifact parent = runtime.artifact(tenantId, principalId,
                new MediaArtifactVersionReference(id, version)).orElseThrow(MediaDevCaptionRuntime::invalidParent);
        Map<String, Object> parentLineage = lineageOf(parent);
        Object parentKind = parentLineage.get("kind");
        Map<String, Object> machine = map(lineage.get("machineVersion"));
        Map<String, Object> expectedMachine = KIND_CORRECTED.equals(parentKind)
                ? map(parentLineage.get("machineVersion"))
                : Map.of("artifactId", id, "artifactVersionId", version, "sha256", digest);
        boolean transcriptMatches = Objects.equals(lineage.get("transcript"), parentLineage.get("transcript"));
        if (!transcriptMatches && KIND_CORRECTED.equals(lineage.get("kind"))
                && MediaDevSpeechRuntime.KIND_CAPTIONS.equals(parentKind)) {
            Map<String, Object> transcriptRef = map(lineage.get("transcript"));
            if (transcriptRef != null && transcriptRef.get("artifactId") instanceof String transcriptId
                    && transcriptRef.get("artifactVersionId") instanceof String transcriptVersion) {
                MediaArtifact revision = revisionSupport.exact(tenantId, principalId, transcriptId, transcriptVersion);
                if (KIND_REVISED_TRANSCRIPT.equals(revision.metadata().get("kind"))) {
                    transcriptMatches = Objects.equals(requireRevisionParent(tenantId, principalId, revision, source),
                            parentLineage.get("transcript"));
                }
            }
        }
        if (!isCaptionVersion(parent) || !digest.equals(parent.sha256()) || !Objects.equals(ref.get("kind"), parentKind)
                || !source.equals(parentLineage.get("source"))
                || !transcriptMatches
                || machine == null || !machine.equals(expectedMachine)) {
            throw invalidParent();
        }
    }

    private static CaptionRefusedException invalidParent() {
        return new CaptionRefusedException(422, "CAPTION_PARENT_MISMATCH",
                "the caption's exact parent or source lineage is unavailable or inconsistent");
    }

    private static CaptionRefusedException denied(String code) {
        return new CaptionRefusedException(403, code,
                "source rights and consent do not admit this caption correction; nothing was registered",
                Map.of("operation", "CAPTION_CORRECTION"));
    }

    static boolean isCaptionVersion(MediaArtifact artifact) {
        Object kind = artifact.metadata().get("kind");
        String type = artifact.contentType().toLowerCase(java.util.Locale.ROOT);
        if (!(type.equals("text/vtt") || type.startsWith("text/vtt;"))) return false;
        return MediaDevSpeechRuntime.KIND_CAPTIONS.equals(kind) && MediaDevSpeechRuntime.SCHEMA.equals(
                artifact.metadata().get("speechSchema"))
                || KIND_CORRECTED.equals(kind) && SCHEMA.equals(artifact.metadata().get("captionSchema"));
    }

    static Map<String, Object> lineageOf(MediaArtifact artifact) {
        Map<String, Object> lineage = new LinkedHashMap<>();
        for (String key : List.of("speechSchema", "captionSchema", "scope", "kind", "requestId", "engine", "source",
                "sourceClockEvidence", "language", "model", "runtime", "rightsDecision", "cueCount", "transcriptArtifactId", "transcript", "parent",
                "machineVersion", "correctionNumber", "correctedByPrincipalId", "edit", "note")) {
            if (artifact.metadata().containsKey(key)) lineage.put(key, artifact.metadata().get(key));
        }
        return lineage;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    private static String str(Object value) {
        if (!(value instanceof String text) || text.isBlank()) {
            throw new CaptionRefusedException(422, "CAPTION_BASE_NOT_SUPPORTED",
                    "the caption version has an incomplete source reference");
        }
        return text;
    }

    private byte[] readExact(String tenantId, String principalId, MediaArtifact artifact) {
        if (artifact.sizeBytes() > MediaDevWebVtt.MAX_BYTES) {
            throw new CaptionRefusedException(422, "CAPTION_LIMIT_EXCEEDED", "caption exceeds the byte ceiling");
        }
        ByteArrayOutputStream staged = new ByteArrayOutputStream((int) artifact.sizeBytes());
        try {
            runtime.copyArtifactContent(tenantId, principalId, artifact.artifactId(), artifact.version(), staged,
                    MediaDevWebVtt.MAX_BYTES).orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
        } catch (IOException failure) {
            throw new IllegalStateException("caption artifact content could not be read", failure);
        }
        byte[] bytes = staged.toByteArray();
        if (bytes.length != artifact.sizeBytes() || !artifact.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(bytes))) {
            throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
        }
        return bytes;
    }

    private static List<MediaDevWebVtt.Cue> parse(byte[] bytes) {
        try {
            return MediaDevWebVtt.parse(bytes);
        } catch (MediaDevWebVtt.WebVttException refused) {
            throw new CaptionRefusedException(422, refused.code(), refused.getMessage());
        }
    }

    /** Bounded, strict cue validation; never repairs or reorders the caller's cues. */
    static List<MediaDevWebVtt.Cue> validate(List<CueInput> inputs) {
        if (inputs.isEmpty()) {
            throw new CaptionRefusedException(422, "CAPTION_DRAFT_EMPTY", "a caption needs at least one cue");
        }
        if (inputs.size() > MediaDevWebVtt.MAX_CUES) {
            throw new CaptionRefusedException(422, "CAPTION_LIMIT_EXCEEDED", "too many cues");
        }
        List<MediaDevWebVtt.Cue> cues = new ArrayList<>(inputs.size());
        long previousEnd = 0;
        int index = 0;
        for (CueInput input : inputs) {
            index++;
            if (input.startMillis() < 0 || input.endMillis() > MAX_MILLIS || input.endMillis() <= input.startMillis()) {
                throw new CaptionRefusedException(422, "CAPTION_TIMING_INVALID",
                        "cue " + index + " must end after it starts, within [0, 24h]");
            }
            if (input.startMillis() < previousEnd) {
                throw new CaptionRefusedException(422, "CAPTION_TIMING_INVALID",
                        "cue " + index + " starts before the previous cue ends; cues must be ordered and not overlap");
            }
            String text = input.text() == null ? "" : input.text();
            if (text.isBlank()) {
                throw new CaptionRefusedException(422, "CAPTION_TEXT_EMPTY", "cue " + index + " has no text");
            }
            if (text.startsWith("\n") || text.endsWith("\n") || text.contains("\n\n")) {
                throw new CaptionRefusedException(422, "CAPTION_TEXT_INVALID",
                        "cue " + index + " contains an empty WebVTT separator line");
            }
            if (text.indexOf('<') >= 0) {
                throw new CaptionRefusedException(422, "CAPTION_MARKUP_NOT_SUPPORTED",
                        "cue " + index + " contains '<'; cue text is plain text");
            }
            if (text.contains("-->")) {
                throw new CaptionRefusedException(422, "CAPTION_TEXT_INVALID",
                        "cue " + index + " contains the cue timing separator");
            }
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (ch != '\n' && (ch < 0x20 || ch == 0x7f)) {
                    throw new CaptionRefusedException(422, "CAPTION_TEXT_INVALID",
                            "cue " + index + " contains a control character");
                }
            }
            if (text.length() > MediaDevWebVtt.MAX_CUE_TEXT_CHARS) {
                throw new CaptionRefusedException(422, "CAPTION_LIMIT_EXCEEDED", "cue " + index + " text is too long");
            }
            cues.add(new MediaDevWebVtt.Cue(input.startMillis(), input.endMillis(), text));
            previousEnd = input.endMillis();
        }
        return cues;
    }

    static byte[] serialize(List<MediaDevWebVtt.Cue> cues) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes("WEBVTT\n\n".getBytes(StandardCharsets.UTF_8));
        var encoder = StandardCharsets.UTF_8.newEncoder();
        int index = 1;
        for (MediaDevWebVtt.Cue cue : cues) {
            String cueBlock = index++ + "\n" + MediaDevWebVtt.timingLine(cue) + "\n" + cue.text() + "\n\n";
            ByteBuffer encoded;
            try {
                encoded = encoder.encode(CharBuffer.wrap(cueBlock));
            } catch (CharacterCodingException invalid) {
                throw new CaptionRefusedException(422, "CAPTION_TEXT_INVALID", "caption cue is not valid Unicode");
            }
            if (encoded.remaining() > MediaDevWebVtt.MAX_BYTES - out.size()) {
                throw new CaptionRefusedException(422, "RENDER_LIMIT_EXCEEDED", "WebVTT file exceeds the byte ceiling");
            }
            out.write(encoded.array(), encoded.arrayOffset() + encoded.position(), encoded.remaining());
        }
        byte[] bytes = out.toByteArray();
        if (!parse(bytes).equals(cues)) {
            throw new CaptionRefusedException(422, "CAPTION_TEXT_INVALID",
                    "caption cues do not round-trip as exact UTF-8 WebVTT");
        }
        return bytes;
    }

    /** Per-cue difference summary between the parent and the corrected cues. */
    record Edit(int textChanged, int timingChanged, int added, int removed, int unchangedCues) {
        static Edit between(List<MediaDevWebVtt.Cue> parent, List<MediaDevWebVtt.Cue> corrected) {
            int text = 0, timing = 0, same = 0;
            int common = Math.min(parent.size(), corrected.size());
            for (int i = 0; i < common; i++) {
                boolean t = !parent.get(i).text().equals(corrected.get(i).text());
                boolean m = parent.get(i).startMillis() != corrected.get(i).startMillis()
                        || parent.get(i).endMillis() != corrected.get(i).endMillis();
                if (t) text++;
                if (m) timing++;
                if (!t && !m) same++;
            }
            return new Edit(text, timing, Math.max(0, corrected.size() - parent.size()),
                    Math.max(0, parent.size() - corrected.size()), same);
        }
        boolean unchanged() { return textChanged == 0 && timingChanged == 0 && added == 0 && removed == 0; }
        Map<String, Object> view() {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("textChanged", textChanged);
            view.put("timingChanged", timingChanged);
            view.put("added", added);
            view.put("removed", removed);
            view.put("unchanged", unchangedCues);
            return view;
        }
    }

    private static String safeName(String value) {
        String safe = value.replaceAll("[^A-Za-z0-9._-]", "_");
        return safe.length() > 64 ? safe.substring(0, 64) : safe;
    }

    private static String boundedId(String value, String name) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new IllegalArgumentException(name + " must be a 1-128 character opaque id");
        }
        return value;
    }
}
