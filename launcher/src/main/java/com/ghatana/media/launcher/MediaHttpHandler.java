package com.ghatana.media.launcher;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.media.runtime.MediaCapabilityNotAdmittedException;
import com.ghatana.media.runtime.MediaConsentAdministration;
import com.ghatana.media.runtime.MediaMetadataSanitizer;
import com.ghatana.audiovideo.observability.MediaWorkflowMetrics;
import com.ghatana.media.runtime.MediaJobRequestFingerprint;
import com.ghatana.media.runtime.MediaJobView;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RecorderRenderResult;
import com.ghatana.media.runtime.MediaJ18RenderContracts.J18MultitrackRenderResult;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus;
import com.ghatana.media.runtime.MediaOperationDeadline;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobListUnavailableException;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedException;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Failure;
import com.ghatana.media.runtime.MediaStreamOutcomeUnknownException;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadSession;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.IdempotencyConflictException;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Project;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectAccessDeniedException;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectNotFoundException;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RevisionConflictException;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TimelineSnapshot;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Scene;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Track;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackKind;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackSemanticRole;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.FileNarrationSource;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RegisteredCreditSource;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectListObserved;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectListUnknown;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectListResult;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.CanonicalProjectListContext;
import com.ghatana.media.runtime.internal.MediaWorkspaceSelectionStore;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddScene;
import com.ghatana.media.production.timeline.ProjectSceneGraphBinding;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddTrack;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.Edit;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.RemoveScene;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.RemoveTrack;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.PutClip;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.RemoveClip;
import tools.jackson.core.type.TypeReference;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bounded tenant-scoped Media Runtime HTTP transport.
 *
 * @doc.type class
 * @doc.purpose Provide Media Http Handler behavior
 * @doc.layer product
 * @doc.pattern Controller
 */
public final class MediaHttpHandler implements HttpHandler {
    private static final Set<String> HEALTH_PATHS = Set.of(
            "/health", "/health/live", "/health/ready", "/health/startup",
            "/ready", "/metrics", "/info", "/api/v1/health");
    static final String CHUNK_SHA256_HEADER = "X-Chunk-SHA256";
    private static final Pattern UPLOAD_PATH = Pattern.compile("^/api/v1/artifacts/uploads/([^/]+)$");
    private static final Pattern CHUNK_PATH = Pattern.compile("^/api/v1/artifacts/uploads/([^/]+)/chunks/(-?\\d+)$");
    private static final Pattern COMPLETE_PATH = Pattern.compile("^/api/v1/artifacts/uploads/([^/]+)/complete$");
    private static final Pattern ARTIFACT_PATH = Pattern.compile("^/api/v1/artifacts/([^/]+)$");
    private static final Pattern OPAQUE_ARTIFACT_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$");
    private static final Pattern CANONICAL_SHA256 = Pattern.compile("^sha256:[a-f0-9]{64}$");
    private static final Pattern CANONICAL_ERROR_CODE = Pattern.compile("^[A-Z][A-Z0-9_]{0,63}$");
    private static final String INSPECT_JOB_OPERATION = "media.operation-slice.inspect-job";
    private static final String INSPECT_JOB_READ_AUTHORITY_REF =
            ".product-experience/pdp-1-domain-data/authority.yaml#ownerDefinedPdp10AuthorityScopes/jobOwnerInspectRead";
    private static final DateTimeFormatter CANONICAL_READ_OBSERVED_AT =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final Pattern JOB_PATH = Pattern.compile("^/api/v1/jobs/([^/]+)$");
    private static final Pattern CANONICAL_JOB_PATH = Pattern.compile("^/api/v2/jobs/([^/]+)$");
    private static final Pattern LIFECYCLE_JOB_REF_PATH = Pattern.compile("^/api/v1/jobs/by-lifecycle-ref/([^/]+)$");
    private static final Pattern CANCEL_PATH = Pattern.compile("^/api/v1/jobs/([^/]+)/cancel$");
    private static final Pattern STREAM_STATE_OBSERVATION_PATH = Pattern.compile("^/api/v2/streams/([^/]+)$");
    private static final Pattern STREAM_PATH = Pattern.compile("^/api/v1/streams/([^/]+)$");
    private static final Pattern STREAM_SESSION_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$");
    private static final Pattern STREAM_CAPTURE_PATH = Pattern.compile("^/api/v1/streams/([^/]+)/capture/([0-9]+)$");
    private static final Pattern STREAM_CAPTURE_RECEIPT_PATH = Pattern.compile("^/api/v1/streams/([^/]+)/capture/([0-9]+)/receipt$");
    private static final Pattern STREAM_TERMINAL_RECEIPT_PATH = Pattern.compile("^/api/v1/streams/([^/]+)/terminal/([0-9]+)/receipt$");
    private static final Pattern STREAM_CONNECT_PATH = Pattern.compile("^/api/v1/streams/([^/]+)/connect$");
    private static final Pattern STREAM_FRAME_PATH = Pattern.compile("^/api/v1/streams/([^/]+)/frames/(-?\\d+)$");
    private static final Pattern STREAM_CLOSE_PATH = Pattern.compile("^/api/v1/streams/([^/]+)/close$");
    private static final Pattern CONSENT_PATH = Pattern.compile("^/api/v1/consents/([^/]+)$");
    private static final Pattern CAPTION_VERSION_PATH = Pattern.compile("^/api/v1/caption-versions/([^/]+)$");

    private final MediaRuntime runtime;
    private final MediaConsentAdministration consentAdministration;
    private final MediaSharedConsentPolicy sharedConsentPolicy;
    private final MediaCaptionRuntime captions;
    private final MediaDevProjectTimelineRuntime devProjectTimeline;
    private MediaSharedWorkspaceMembership sharedWorkspaceMembership;
    private MediaSharedProjectListPolicy sharedProjectListPolicy;
    private java.time.Clock canonicalProjectListClock;
    private final MediaDevProjectRenderRuntime devProjectRender;
    private final MediaDevReviewRoutes devReview;
    private MediaDevDeliveryRoutes devDelivery;
    private MediaDevRightsRoutes devRights;
    private MediaDevFileNarrationApprovalRoutes devFileNarrationApprovals;
    private MediaDevIntakeRoutes devIntake;
    private final MediaDevCreativeOutputRoutes devCreative;
    private MediaDevArtifactContentRoutes devArtifactContent;
    private MediaDevArtifactVersionMetadataRoutes devArtifactVersionMetadata;
    private MediaDevUploadCompletionRoutes devUploadCompletion;
    private MediaDevSpeechRoutes devSpeech;
    private MediaDevRequestOutcomeRoutes devRequestOutcomes;
    private MediaDevVisionRoutes devVision;
    private MediaDevGroundedRoutes devGrounded;
    private MediaDevVideoRoutes devVideo;
    private MediaDevSpatialRoutes devSpatial;
    private MediaDevAnimationRoutes devAnimation;
    private MediaDevReferenceSceneRoutes devReferenceScenes;
    private MediaDevReferenceSceneRuntime devReferenceSceneRuntime;
    private MediaDevRigRoutes devRig;
    private MediaDevSimulationRoutes devSimulation;
    private MediaDevQualityRoutes devQuality;
    private MediaDevQualityOptimizationRuntime devQualityRuntime;
    private MediaDevRegionEditRoutes devRegionEdit;
    private MediaDevErasureRoutes devErasure;
    private MediaDevDubRoutes devDub;
    private MediaDevCompositeRenderRoutes devComposite;
    private MediaDevCompositeRenderRuntime devCompositeRuntime;
    private MediaDevStoryboardRoutes devStoryboards;
    private MediaDevStoryboardSceneGraphRoutes devStoryboardSceneGraphs;
    private MediaDevStoryboardPlanRoutes devStoryboardPlans;
    private MediaDevCaptionRoutes devCaptions;
    private MediaDevAudioRoutes devAudio;
    private MediaDevMasterRoutes devMasters;
    private MediaDevLiveSessionRoutes devLive;
    private MediaDevProviderCatalogRoutes devProviderCatalog;
    private final ObjectMapper mapper = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build())
            .addModules(tools.jackson.databind.cfg.MapperBuilder.findModules())
            .build();

    public MediaHttpHandler(MediaRuntime runtime) {
        this(runtime, null, null);
    }

    public MediaHttpHandler(MediaRuntime runtime, MediaConsentAdministration consentAdministration) {
        this(runtime, consentAdministration, null);
    }

    public MediaHttpHandler(MediaRuntime runtime, MediaConsentAdministration consentAdministration,
                            MediaCaptionRuntime captions) {
        this(runtime, consentAdministration, captions, null);
    }

    public MediaHttpHandler(MediaRuntime runtime, MediaConsentAdministration consentAdministration,
                            MediaCaptionRuntime captions, MediaDevProjectTimelineRuntime devProjectTimeline) {
        this(runtime, consentAdministration, captions, devProjectTimeline,
                defaultRender(runtime, devProjectTimeline));
    }

    public MediaHttpHandler(MediaRuntime runtime, MediaConsentAdministration consentAdministration,
                            MediaCaptionRuntime captions, MediaDevProjectTimelineRuntime devProjectTimeline,
                            MediaDevReviewRuntime devReview) {
        this(runtime, consentAdministration, captions, devProjectTimeline,
                defaultRender(runtime, devProjectTimeline),
                devReview);
    }

    /** Host composition of the DEV_ONLY render lane; MP4 tools come only from explicit environment paths. */
    private static MediaDevProjectRenderRuntime defaultRender(
            MediaRuntime runtime, MediaDevProjectTimelineRuntime devProjectTimeline) {
        return devProjectTimeline == null ? null : new MediaDevProjectRenderRuntime(runtime, devProjectTimeline,
                MediaDevProjectRenderRuntime.canonicalRegistrar(runtime),
                MediaDevProjectRenderRuntime.mp4RendererFrom(System.getenv(),
                        runtime.config().renderMaxStagingBytes()));
    }

    MediaHttpHandler(MediaRuntime runtime, MediaConsentAdministration consentAdministration,
                     MediaCaptionRuntime captions, MediaDevProjectTimelineRuntime devProjectTimeline,
                     MediaDevProjectRenderRuntime devProjectRender) {
        this(runtime, consentAdministration, captions, devProjectTimeline, devProjectRender, null);
    }

    public MediaHttpHandler(MediaRuntime runtime, MediaConsentAdministration consentAdministration,
                            MediaCaptionRuntime captions, MediaDevProjectTimelineRuntime devProjectTimeline,
                            MediaDevReviewRuntime devReview, MediaDevCreativeOutputRuntime devCreative) {
        this(runtime, consentAdministration, captions, devProjectTimeline,
                defaultRender(runtime, devProjectTimeline), devReview, devCreative);
    }

    MediaHttpHandler(MediaRuntime runtime, MediaConsentAdministration consentAdministration,
                     MediaCaptionRuntime captions, MediaDevProjectTimelineRuntime devProjectTimeline,
                     MediaDevProjectRenderRuntime devProjectRender, MediaDevReviewRuntime devReview) {
        this(runtime, consentAdministration, captions, devProjectTimeline, devProjectRender, devReview, null);
    }

    MediaHttpHandler(MediaRuntime runtime, MediaConsentAdministration consentAdministration,
                     MediaCaptionRuntime captions, MediaDevProjectTimelineRuntime devProjectTimeline,
                     MediaDevProjectRenderRuntime devProjectRender, MediaDevReviewRuntime devReview,
                     MediaDevCreativeOutputRuntime devCreative) {
        this.devArtifactContent = new MediaDevArtifactContentRoutes(runtime,
                MediaDevArtifactContentRoutes.ceilingFrom(System.getenv()));
        this.devArtifactVersionMetadata = new MediaDevArtifactVersionMetadataRoutes(runtime);
        this.devUploadCompletion = new MediaDevUploadCompletionRoutes(runtime);
        this.devCreative = devCreative == null ? null
                : new MediaDevCreativeOutputRoutes(devCreative, runtime, this::simulationRegistrationContext);
        this.devReview = devReview == null ? null : new MediaDevReviewRoutes(devReview, () -> this.devArtifactContent);
        this.runtime = java.util.Objects.requireNonNull(runtime, "runtime");
        this.consentAdministration = consentAdministration;
        this.captions = captions;
        this.devProjectTimeline = devProjectTimeline;
        this.canonicalProjectListClock = java.time.Clock.systemUTC();
        this.sharedConsentPolicy = new MediaSharedConsentPolicy(runtime.sharedPolicyRuntime(), canonicalProjectListClock);
        this.sharedWorkspaceMembership = new MediaSharedWorkspaceMembership(
                AuthGatewayClient.getInstance(), canonicalProjectListClock);
        this.sharedProjectListPolicy = new MediaSharedProjectListPolicy(
                runtime.sharedPolicyRuntime(), canonicalProjectListClock);
        refreshNativeLifecycleWorkspaceAuthorization();
        this.devStoryboardSceneGraphs = devProjectTimeline == null ? null
                : new MediaDevStoryboardSceneGraphRoutes(runtime, devProjectTimeline);
        this.devStoryboardPlans = devProjectTimeline == null ? null
                : new MediaDevStoryboardPlanRoutes(runtime, devProjectTimeline);
        this.devProjectRender = devProjectRender;
    }

    /** Package-private authority seam for focused canonical project-list route tests. */
    MediaHttpHandler withCanonicalProjectListAuthorities(
            MediaSharedWorkspaceMembership membership, MediaSharedProjectListPolicy policy, java.time.Clock clock) {
        this.sharedWorkspaceMembership = java.util.Objects.requireNonNull(membership, "membership");
        this.sharedProjectListPolicy = java.util.Objects.requireNonNull(policy, "policy");
        this.canonicalProjectListClock = java.util.Objects.requireNonNull(clock, "clock");
        refreshNativeLifecycleWorkspaceAuthorization();
        return this;
    }

    /** Overrides the DEV_ONLY artifact content read ceiling (default from MEDIA_DEV_ARTIFACT_CONTENT_MAX_BYTES). */
    MediaHttpHandler withDevArtifactContentCeiling(long maxBytes) {
        this.devArtifactContent = new MediaDevArtifactContentRoutes(runtime, maxBytes);
        return this;
    }

    /** Installs the optional DEV_ONLY rights and consent routes. */
    /** DEV_ONLY provider catalog over the speech and vision providers this handler already serves. */
    MediaHttpHandler withDevProviderCatalog(Map<String, String> environment) {
        this.devProviderCatalog = new MediaDevProviderCatalogRoutes(MediaDevProviderCatalog.compose(runtime, environment,
                devSpeech == null ? null : devSpeech.speechRuntime().sttProvider(),
                devSpeech == null ? null : devSpeech.speechRuntime().ttsProvider(),
                devVision == null ? null : devVision.visionRuntime().engine()));
        return this;
    }

    /** Installs the optional DEV_ONLY versioned artifact intake routes. */
    MediaHttpHandler withDevIntake(MediaDevIntakeRuntime intake) {
        this.devIntake = intake == null ? null : new MediaDevIntakeRoutes(runtime, intake);
        return this;
    }

    MediaHttpHandler withDevRights(MediaDevRightsRuntime rights) {
        this.devRights = rights == null ? null : new MediaDevRightsRoutes(runtime, rights);
        return this;
    }

    /** Installs DEV_ONLY FILE narration approval issue, current readback and revocation routes. */
    MediaHttpHandler withDevFileNarrationApprovals(MediaDevFileNarrationApprovalRuntime approvals) {
        this.devFileNarrationApprovals = approvals == null ? null
                : new MediaDevFileNarrationApprovalRoutes(runtime, approvals);
        return this;
    }

    /** Installs the optional DEV_ONLY local speech routes (real whisper.cpp STT and Kokoro TTS). */
    MediaHttpHandler withDevSpeech(MediaDevSpeechRuntime speechRuntime) {
        this.devSpeech = speechRuntime == null ? null : new MediaDevSpeechRoutes(speechRuntime, runtime,
                new MediaDevSpeechRoutes.RegistrationContextResolver() {
                    @Override
                    public MediaDevProjectRenderRuntime.RegistrationContext sourceWorkspace(
                            HttpExchange exchange, String tenantId, String principalId, String requestId,
                            String artifactId, String artifactVersionId) {
                        return sourceArtifactRegistrationContext(exchange, tenantId, principalId, requestId,
                                artifactId, artifactVersionId);
                    }

                    @Override
                    public MediaDevProjectRenderRuntime.RegistrationContext selectedWorkspace(
                            HttpExchange exchange, String tenantId, String principalId, String requestId) {
                        return simulationRegistrationContext(exchange, tenantId, principalId, requestId);
                    }
                });
        return this;
    }

    /** Installs the DEV_ONLY read-only request-outcome lookup over the shared request ledger (J-25). */
    MediaHttpHandler withDevRequestOutcomes(MediaDevRequestLedger ledger) {
        this.devRequestOutcomes = ledger == null ? null : new MediaDevRequestOutcomeRoutes(ledger, runtime);
        return this;
    }

    /** Installs the optional DEV_ONLY erasure and legal-hold routes (J-26). */
    MediaHttpHandler withDevErasure(MediaDevErasureRuntime erasure, boolean requireOidc) {
        this.devErasure = erasure == null ? null : new MediaDevErasureRoutes(erasure, runtime, requireOidc);
        return this;
    }

    /** Installs the optional DEV_ONLY multitrack composite render routes (J-18). */
    MediaHttpHandler withDevComposite(MediaDevCompositeRenderRuntime composite) {
        this.devCompositeRuntime = composite;
        this.devComposite = composite == null ? null : new MediaDevCompositeRenderRoutes(composite, runtime)
                .withRegistrationContextResolver((exchange, tenantId, principalId, requestId, projectId) -> {
                    Project project = requirePersistedProjectWorkspaceAuthority(exchange, tenantId, principalId,
                            projectId, MediaSharedWorkspaceMembership.PROJECT_RENDER_SCOPE);
                    return projectRenderRegistrationContext(exchange, tenantId, principalId, requestId,
                            project.workspaceId());
                });
        return this;
    }

    /** Installs the optional DEV_ONLY versioned storyboard routes (J-09). */
    MediaHttpHandler withDevStoryboards(MediaDevStoryboardRuntime storyboards) {
        this.devStoryboards = storyboards == null ? null : new MediaDevStoryboardRoutes(storyboards, runtime)
                .withRegistrationContextResolver(new MediaDevStoryboardRoutes.RegistrationContextResolver() {
                    @Override
                    public MediaDevProjectRenderRuntime.RegistrationContext selectedWorkspace(
                            HttpExchange exchange, String tenantId, String principalId, String requestId) {
                        return simulationRegistrationContext(exchange, tenantId, principalId, requestId);
                    }

                    @Override
                    public MediaDevProjectRenderRuntime.RegistrationContext sourceWorkspace(
                            HttpExchange exchange, String tenantId, String principalId, String requestId,
                            String artifactId, String artifactVersionId) {
                        return sourceArtifactRegistrationContext(exchange, tenantId, principalId, requestId,
                                artifactId, artifactVersionId);
                    }
                });
        return this;
    }

    /** Installs the optional DEV_ONLY translation and dubbing routes. */
    MediaHttpHandler withDevDub(MediaDevDubRoutes routes) {
        this.devDub = routes == null ? null : routes.withRegistrationContextResolver(
                (exchange, tenantId, principalId, requestId, artifactId, artifactVersionId) ->
                        sourceArtifactRegistrationContext(exchange, tenantId, principalId, requestId,
                                artifactId, artifactVersionId));
        return this;
    }

    /** Installs the optional DEV_ONLY grounded cross-modal answer routes. */
    MediaHttpHandler withDevGrounded(MediaDevGroundedAnswerRuntime grounded) {
        return withDevGrounded(grounded,
                (exchange, tenantId, principalId, requestId, artifactId, artifactVersionId) ->
                        sourceArtifactRegistrationContext(exchange, tenantId, principalId, requestId,
                                artifactId, artifactVersionId));
    }

    MediaHttpHandler withDevGrounded(MediaDevGroundedAnswerRuntime grounded,
                                     MediaDevGroundedRoutes.RegistrationContextResolver registrationContextResolver) {
        this.devGrounded = grounded == null ? null
                : new MediaDevGroundedRoutes(grounded, runtime, registrationContextResolver);
        return this;
    }

    /**
     * Installs the optional DEV_ONLY caption-correction routes; when {@code requireReviewedCaptions} is set, a timeline
     * render accepts a caption clip only for an exact version with a current assigned-reviewer ACCEPT.
     */
    MediaHttpHandler withDevCaptions(MediaDevCaptionRuntime captionRuntime, boolean requireReviewedCaptions) {
        this.devCaptions = captionRuntime == null ? null : new MediaDevCaptionRoutes(captionRuntime, runtime,
                (exchange, tenantId, principalId, requestId, artifactId, artifactVersionId) ->
                        sourceArtifactRegistrationContext(exchange, tenantId, principalId, requestId,
                                artifactId, artifactVersionId, true));
        if (captionRuntime != null && requireReviewedCaptions && devProjectRender != null) {
            devProjectRender.requireReviewedCaptions(captionRuntime.captionUseGate());
            if (devCompositeRuntime != null) devCompositeRuntime.requireReviewedCaptions(captionRuntime.captionUseGate());
        }
        return this;
    }

    /** Installs the optional DEV_ONLY live session routes (J-29). */
    MediaHttpHandler withDevLiveSessions(MediaDevLiveSessionRuntime live) {
        this.devLive = live == null ? null : new MediaDevLiveSessionRoutes(live, runtime);
        return this;
    }

    /** Installs the optional DEV_ONLY audio restoration and measured comparison routes (J-07). */
    MediaHttpHandler withDevMasters(MediaDevMasterRuntime masters) {
        this.devMasters = masters == null ? null : new MediaDevMasterRoutes(masters, runtime,
                new MediaDevMasterRoutes.RegistrationContextResolver() {
                    @Override
                    public MediaDevProjectRenderRuntime.RegistrationContext selectedWorkspace(
                            HttpExchange exchange, String tenantId, String principalId, String requestId) {
                        return simulationRegistrationContext(exchange, tenantId, principalId, requestId);
                    }

                    @Override
                    public MediaDevProjectRenderRuntime.RegistrationContext sourceWorkspace(
                            HttpExchange exchange, String tenantId, String principalId, String requestId,
                            String artifactId, String artifactVersionId) {
                        return sourceArtifactRegistrationContext(exchange, tenantId, principalId, requestId,
                                artifactId, artifactVersionId);
                    }
                });
        return this;
    }

    MediaHttpHandler withDevAudio(MediaDevAudioRestorationRuntime audio) {
        this.devAudio = audio == null ? null : new MediaDevAudioRoutes(audio, runtime,
                (exchange, tenantId, principalId, requestId, artifactId, artifactVersionId) ->
                        audioSourceArtifactRegistrationContext(exchange, tenantId, principalId, requestId,
                                artifactId, artifactVersionId));
        return this;
    }

    /** Installs the optional DEV_ONLY local vision routes (Florence-2 analysis, Qwen2.5-VL questions). */
    MediaHttpHandler withDevVision(MediaDevVisionRuntime vision) {
        return withDevVision(vision,
                (exchange, tenantId, principalId, requestId, artifactId, artifactVersionId) ->
                        sourceArtifactRegistrationContext(exchange, tenantId, principalId, requestId,
                                artifactId, artifactVersionId));
    }

    MediaHttpHandler withDevVision(MediaDevVisionRuntime vision,
                                   MediaDevVisionRoutes.RegistrationContextResolver registrationContextResolver) {
        this.devVision = vision == null ? null : new MediaDevVisionRoutes(vision, runtime,
                registrationContextResolver);
        return this;
    }

    /** Installs the optional DEV_ONLY video enhancement and measured comparison routes (J-08). */
    MediaHttpHandler withDevVideo(MediaDevVideoRuntime videoRuntime) {
        this.devVideo = videoRuntime == null ? null
                : new MediaDevVideoRoutes(videoRuntime, runtime, this::simulationRegistrationContext);
        this.devSpatial = videoRuntime == null ? null : new MediaDevSpatialRoutes(
                new MediaDevSpatialRuntime(runtime, videoRuntime),
                new MediaDevInteractiveDemoRuntime(runtime, videoRuntime), runtime,
                (exchange, tenantId, principalId, requestId, artifactId, artifactVersionId) ->
                        sourceArtifactRegistrationContext(exchange, tenantId, principalId, requestId,
                                artifactId, artifactVersionId),
                this::simulationRegistrationContext);
        return this;
    }

    /** Installs the optional DEV_ONLY scientific simulation routes (J-14/J-15). */
    MediaHttpHandler withDevSimulation(MediaDevSimulationRuntime simulationRuntime) {
        this.devSimulation = simulationRuntime == null ? null
                : new MediaDevSimulationRoutes(simulationRuntime, runtime, this::simulationRegistrationContext,
                        this::simulationReadWorkspace);
        return this;
    }

    /** Installs the optional DEV_ONLY bounded quality optimization routes (J-19). */
    MediaHttpHandler withDevQuality(MediaDevQualityOptimizationRuntime qualityRuntime) {
        return withDevQuality(qualityRuntime, null);
    }

    /** Installs J-19 routes and the parent-side supervised worker for the 300-second execution budget. */
    MediaHttpHandler withDevQuality(MediaDevQualityOptimizationRuntime qualityRuntime,
                                    MediaDevQualityOptimizationSupervisor supervisor) {
        this.devQualityRuntime = qualityRuntime;
        this.devQuality = qualityRuntime == null ? null
                : new MediaDevQualityRoutes(qualityRuntime, runtime, this::simulationRegistrationContext,
                        new MediaDevQualityRoutes.ProjectTimelineCommands() {
                            @Override
                            public Map<String, Object> apply(HttpExchange exchange, String tenantId, String principalId,
                                    String projectId, String timelineId, String clipId,
                                    MediaDevQualityRoutes.ProjectApplyCommand command) {
                                return applyQualitySuccessor(exchange, tenantId, principalId, projectId, timelineId,
                                        clipId, command);
                            }

                            @Override
                            public Map<String, Object> undo(HttpExchange exchange, String tenantId, String principalId,
                                    String projectId, String timelineId, String clipId,
                                    MediaDevQualityRoutes.ProjectUndoCommand command) {
                                return undoQualitySuccessor(exchange, tenantId, principalId, projectId, timelineId,
                                        clipId, command);
                            }
                        }, supervisor);
        return this;
    }

    private Map<String, Object> applyQualitySuccessor(HttpExchange exchange, String tenantId, String principalId,
            String projectId, String timelineId, String clipId, MediaDevQualityRoutes.ProjectApplyCommand command) {
        if (devProjectTimeline == null || devQualityRuntime == null) {
            throw new WorkspaceProducerAuthorityUnavailableException();
        }
        Project project = requirePersistedProjectWorkspaceAuthority(exchange, tenantId, principalId, projectId,
                MediaSharedWorkspaceMembership.PROJECT_TIMELINE_WRITE_SCOPE);
        if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")) {
            runtime.recordDeniedRequest();
            throw new WorkspaceProducerAuthorityDeniedException();
        }
        Revision sourceRevision = devProjectTimeline.revision(tenantId, principalId, projectId,
                command.expectedHeadRevisionId());
        TimelineSnapshot timeline = requireTimelineSnapshot(sourceRevision, timelineId);
        Clip existing = timeline.graph().clips().stream().filter(clip -> clip.clipId().equals(clipId)).findFirst()
                .orElseThrow(() -> new MediaDevQualityOptimizationRuntime.QualityRefusedException(404,
                        "QUALITY_APPLY_TARGET_NOT_FOUND", "The exact clip occurrence is not present on this revision"));
        var inputs = command.inputs();
        if (!existing.source().artifactId().equals(inputs.original().artifactId())
                || !existing.source().artifactVersionId().equals(inputs.original().versionId())) {
            throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409,
                    "QUALITY_APPLY_SOURCE_MOVED", "The exact clip occurrence no longer references the selected original version");
        }
        Clip replacement = qualityClipWithSource(existing, inputs.candidate());
        Revision current = devProjectTimeline.currentRevision(tenantId, principalId, projectId);
        String ownerRequestId = qualityProjectOwnerRequestId("apply", command.requestId(), inputs.localChoice());
        if (!current.revisionId().equals(command.expectedHeadRevisionId())) {
            if (!devProjectTimeline.editReceiptEnabled()) {
                throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(503,
                        "QUALITY_APPLY_RECEIPT_UNAVAILABLE",
                        "Exact apply replay readback is unavailable on this project owner");
            }
            Revision recorded;
            try {
                recorded = devProjectTimeline.readEditReceipt(tenantId, principalId, projectId, timelineId,
                        command.expectedHeadRevisionId(), List.of(new PutClip(replacement)), ownerRequestId,
                        qualityProjectOwnerFingerprintBinding(inputs.localChoice()));
            } catch (IdempotencyConflictException conflict) {
                throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409,
                        "QUALITY_APPLY_REQUEST_ID_REUSED", "The requestId is already bound to another apply");
            }
            if (recorded == null || !recorded.revisionId().equals(current.revisionId())
                    || !command.expectedHeadRevisionId().equals(current.parentRevisionId())) {
                throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409,
                        "QUALITY_APPLY_HEAD_MOVED", "The project head moved after the exact apply command");
            }
            TimelineSnapshot currentTimeline = requireTimelineSnapshot(current, timelineId);
            Clip currentClip = currentTimeline.graph().clips().stream().filter(clip -> clip.clipId().equals(clipId))
                    .findFirst().orElseThrow(() -> new MediaDevQualityOptimizationRuntime.QualityRefusedException(409,
                            "QUALITY_APPLY_TARGET_MOVED", "The exact applied clip occurrence is no longer present"));
            if (!replacement.equals(currentClip)) {
                throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409,
                        "QUALITY_APPLY_TARGET_MOVED", "The exact applied clip occurrence changed after apply");
            }
            // The exact owner receipt proves this command already committed. Reconcile it without new PROCESSING or
            // source-use admission; a revoked right cannot change the meaning of a no-effect receipt read.
            return Map.ofEntries(Map.entry("schema", "media.dev.quality-project-apply.v1"),
                    Map.entry("scope", "DEV_ONLY"), Map.entry("requestId", command.requestId()),
                    Map.entry("ownerRequestId", ownerRequestId), Map.entry("replayed", true),
                    Map.entry("projectId", projectId), Map.entry("timelineId", timelineId),
                    Map.entry("clipId", clipId),
                    Map.entry("previousRevisionId", command.expectedHeadRevisionId()),
                    Map.entry("applyRevisionId", recorded.revisionId()),
                    Map.entry("originalArtifactVersionRef", qualityVersionRef(inputs.original())),
                    Map.entry("candidateArtifactVersionRef", qualityVersionRef(inputs.candidate())),
                    Map.entry("reportArtifactVersionRef", qualityVersionRef(inputs.report())),
                    Map.entry("choiceDigest", inputs.localChoice().get("receiptDigest")));
        }
        // This is the single fresh PROCESSING admission point, immediately before the project-owner CAS/replay.
        inputs = devQualityRuntime.validateProjectApplyChoice(tenantId, principalId, inputs.localChoice());
        Revision beforeCommit = devProjectTimeline.currentRevision(tenantId, principalId, projectId);
        if (!beforeCommit.revisionId().equals(current.revisionId())) {
            throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409, "QUALITY_APPLY_HEAD_MOVED",
                    "The project head changed during apply admission");
        }
        requireCurrentTimelineSources(exchange, tenantId, principalId, project,
                beforeCommit.revisionId(), sourceRevision, timeline, java.util.stream.Stream.of(existing, replacement));
        Project currentWriteAuthority = requirePersistedProjectWorkspaceAuthority(exchange, tenantId, principalId,
                projectId, MediaSharedWorkspaceMembership.PROJECT_TIMELINE_WRITE_SCOPE);
        if (!project.workspaceId().equals(currentWriteAuthority.workspaceId())) {
            throw new ProjectNotFoundException();
        }
        try {
            Revision committed = devProjectTimeline.editTimeline(tenantId, principalId, projectId, timelineId,
                    command.expectedHeadRevisionId(), List.of(new PutClip(replacement)), ownerRequestId,
                    qualityProjectOwnerFingerprintBinding(inputs.localChoice()));
            boolean replayed = !current.revisionId().equals(command.expectedHeadRevisionId())
                    && current.revisionId().equals(committed.revisionId());
            return Map.ofEntries(Map.entry("schema", "media.dev.quality-project-apply.v1"),
                    Map.entry("scope", "DEV_ONLY"), Map.entry("requestId", command.requestId()),
                    Map.entry("ownerRequestId", ownerRequestId), Map.entry("replayed", replayed),
                    Map.entry("projectId", projectId), Map.entry("timelineId", timelineId),
                    Map.entry("clipId", clipId),
                    Map.entry("previousRevisionId", command.expectedHeadRevisionId()),
                    Map.entry("applyRevisionId", committed.revisionId()),
                    Map.entry("originalArtifactVersionRef", qualityVersionRef(inputs.original())),
                    Map.entry("candidateArtifactVersionRef", qualityVersionRef(inputs.candidate())),
                    Map.entry("reportArtifactVersionRef", qualityVersionRef(inputs.report())),
                    Map.entry("choiceDigest", inputs.localChoice().get("receiptDigest")));
        } catch (RevisionConflictException stale) {
            throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409, "QUALITY_APPLY_HEAD_MOVED",
                    "The project head changed before the selected candidate could be applied",
                    Map.of("expectedHeadRevisionId", stale.expectedRevisionId(),
                            "currentHeadRevisionId", stale.currentHeadRevisionId()));
        } catch (IdempotencyConflictException conflict) {
            throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409, "QUALITY_APPLY_REQUEST_ID_REUSED",
                    "The requestId is already bound to a different project edit");
        }
    }

    private Map<String, Object> undoQualitySuccessor(HttpExchange exchange, String tenantId, String principalId,
            String projectId, String timelineId, String clipId, MediaDevQualityRoutes.ProjectUndoCommand command) {
        if (devProjectTimeline == null || devQualityRuntime == null) {
            throw new WorkspaceProducerAuthorityUnavailableException();
        }
        Project project = requirePersistedProjectWorkspaceAuthority(exchange, tenantId, principalId, projectId,
                MediaSharedWorkspaceMembership.PROJECT_TIMELINE_WRITE_SCOPE);
        var inputs = command.inputs();
        if (!command.expectedHeadRevisionId().equals(command.applyRevisionId())) {
            throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409,
                    "QUALITY_UNDO_APPLY_REVISION_MISMATCH", "Undo must name its exact applied head revision");
        }
        Revision prior = devProjectTimeline.revision(tenantId, principalId, projectId, command.previousRevisionId());
        Revision applied = devProjectTimeline.revision(tenantId, principalId, projectId, command.applyRevisionId());
        if (!command.previousRevisionId().equals(applied.parentRevisionId())) {
            throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409,
                    "QUALITY_UNDO_REVISION_MISMATCH", "The applied revision is not the direct successor of the named prior revision");
        }
        TimelineSnapshot priorTimeline = requireTimelineSnapshot(prior, timelineId);
        TimelineSnapshot appliedTimeline = requireTimelineSnapshot(applied, timelineId);
        Clip priorClip = priorTimeline.graph().clips().stream().filter(clip -> clip.clipId().equals(clipId)).findFirst()
                .orElseThrow(() -> new MediaDevQualityOptimizationRuntime.QualityRefusedException(409,
                        "QUALITY_UNDO_TARGET_MISMATCH", "The prior revision does not contain the exact clip occurrence"));
        Clip appliedClip = appliedTimeline.graph().clips().stream().filter(clip -> clip.clipId().equals(clipId)).findFirst()
                .orElseThrow(() -> new MediaDevQualityOptimizationRuntime.QualityRefusedException(409,
                        "QUALITY_UNDO_TARGET_MISMATCH", "The applied revision does not contain the exact clip occurrence"));
        if (!priorClip.source().artifactId().equals(inputs.original().artifactId())
                || !priorClip.source().artifactVersionId().equals(inputs.original().versionId())
                || !appliedClip.source().artifactId().equals(inputs.candidate().artifactId())
                || !appliedClip.source().artifactVersionId().equals(inputs.candidate().versionId())
                || !qualityClipWithSource(priorClip, inputs.candidate()).equals(appliedClip)) {
            throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409,
                    "QUALITY_UNDO_TARGET_MISMATCH", "The apply revision does not contain the exact selected clip replacement");
        }
        if (!devProjectTimeline.editReceiptEnabled()) {
            throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(503,
                    "QUALITY_APPLY_RECEIPT_UNAVAILABLE", "Exact apply replay readback is unavailable on this project owner");
        }
        String ownerApplyRequestId = qualityProjectOwnerRequestId("apply", command.applyRequestId(), inputs.localChoice());
        Revision applyReceipt;
        try {
            applyReceipt = devProjectTimeline.readEditReceipt(tenantId, principalId, projectId, timelineId,
                    command.previousRevisionId(), List.of(new PutClip(appliedClip)), ownerApplyRequestId,
                    qualityProjectOwnerFingerprintBinding(inputs.localChoice()));
        } catch (IdempotencyConflictException conflict) {
            throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409,
                    "QUALITY_APPLY_RECEIPT_MISMATCH", "The apply requestId is bound to a different project edit");
        }
        if (applyReceipt == null || !applyReceipt.revisionId().equals(command.applyRevisionId())) {
            throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409,
                    "QUALITY_APPLY_RECEIPT_MISMATCH", "The exact apply request receipt does not match the named revision");
        }
        Revision current = devProjectTimeline.currentRevision(tenantId, principalId, projectId);
        if (!current.revisionId().equals(command.applyRevisionId())) {
            boolean exactUndoReplay = command.applyRevisionId().equals(current.parentRevisionId())
                    && current.timelines().stream().map(TimelineSnapshot::graph).toList()
                    .equals(prior.timelines().stream().map(TimelineSnapshot::graph).toList());
            if (!exactUndoReplay) {
                throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409,
                        "QUALITY_UNDO_HEAD_MOVED", "The project head moved beyond the exact apply or its restore");
            }
            // The project owner must confirm the same restore request receipt below. Reconciliation is a read/replay
            // with no new source use, so later source or PROCESSING revocations do not change the completed result.
        } else {
            // Undo needs current authority for the restored original, while allowing a revoked candidate to be removed.
            inputs = devQualityRuntime.validateProjectUndoChoice(tenantId, principalId, inputs.localChoice());
            Revision beforeCommit = devProjectTimeline.currentRevision(tenantId, principalId, projectId);
            if (!beforeCommit.revisionId().equals(current.revisionId())) {
                throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409, "QUALITY_UNDO_HEAD_MOVED",
                        "The project head changed during undo admission");
            }
        }
        String ownerUndoRequestId = qualityProjectOwnerRequestId("undo", command.requestId(), inputs.localChoice());
        try {
            Revision restored = devProjectTimeline.restoreRevision(tenantId, principalId, projectId,
                    command.expectedHeadRevisionId(), command.previousRevisionId(), ownerUndoRequestId,
                    qualityProjectOwnerFingerprintBinding(inputs.localChoice()),
                    target -> {
                        target.timelines().forEach(targetTimeline -> requireCurrentTimelineSources(
                                exchange, tenantId, principalId, project, command.expectedHeadRevisionId(), target,
                                targetTimeline, targetTimeline.graph().clips().stream()));
                        Project currentWriteAuthority = requirePersistedProjectWorkspaceAuthority(exchange, tenantId,
                                principalId, projectId, MediaSharedWorkspaceMembership.PROJECT_TIMELINE_WRITE_SCOPE);
                        if (!project.workspaceId().equals(currentWriteAuthority.workspaceId())) {
                            throw new ProjectNotFoundException();
                        }
                    });
            boolean replayed = !current.revisionId().equals(command.expectedHeadRevisionId())
                    && current.revisionId().equals(restored.revisionId());
            return Map.ofEntries(Map.entry("schema", "media.dev.quality-project-undo.v1"),
                    Map.entry("scope", "DEV_ONLY"), Map.entry("requestId", command.requestId()),
                    Map.entry("ownerRequestId", ownerUndoRequestId), Map.entry("replayed", replayed),
                    Map.entry("projectId", projectId), Map.entry("timelineId", timelineId),
                    Map.entry("clipId", clipId), Map.entry("applyRevisionId", command.applyRevisionId()),
                    Map.entry("restoredRevisionId", restored.revisionId()),
                    Map.entry("previousRevisionId", command.previousRevisionId()),
                    Map.entry("applyOwnerRequestId", ownerApplyRequestId),
                    Map.entry("originalArtifactVersionRef", qualityVersionRef(inputs.original())),
                    Map.entry("candidateArtifactVersionRef", qualityVersionRef(inputs.candidate())),
                    Map.entry("reportArtifactVersionRef", qualityVersionRef(inputs.report())));
        } catch (RevisionConflictException stale) {
            throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409, "QUALITY_UNDO_HEAD_MOVED",
                    "The project head changed after apply; exact undo was not performed",
                    Map.of("expectedHeadRevisionId", stale.expectedRevisionId(),
                            "currentHeadRevisionId", stale.currentHeadRevisionId()));
        } catch (IdempotencyConflictException conflict) {
            throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409, "QUALITY_UNDO_REQUEST_ID_REUSED",
                    "The undo requestId is already bound to a different project restore");
        }
    }

    private static Clip qualityClipWithSource(Clip clip, MediaArtifact candidate) {
        return new Clip(clip.clipId(), clip.sceneId(), clip.trackId(),
                new SourceVersion(candidate.artifactId(), candidate.versionId()), clip.sourceIn(), clip.sourceOut(),
                clip.storyStart(), clip.storyDuration(), clip.videoSourceProvenance(),
                clip.registeredCreditSource(), clip.fileNarrationSource());
    }

    private static Map<String, Object> qualityVersionRef(MediaArtifact artifact) {
        return Map.of("artifactId", artifact.artifactId(), "artifactVersionId", artifact.versionId(),
                "sha256", artifact.sha256());
    }

    /** Stable timeline-owner request identity; the exact choice digest is bound separately in its receipt fingerprint. */
    private static String qualityProjectOwnerRequestId(String operation, String callerRequestId,
                                                       Map<String, Object> localChoice) {
        Object rawDigest = localChoice.get("receiptDigest");
        if (callerRequestId == null || !callerRequestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}")) {
            throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(422,
                    "QUALITY_PARAMETER_OUT_OF_RANGE", "requestId must be a bounded opaque identifier");
        }
        if (!(rawDigest instanceof String digest) || !digest.matches("[0-9a-f]{64}")) {
            throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409,
                    "QUALITY_CHOICE_RECEIPT_MISMATCH", "The local choice digest is missing");
        }
        String binding = operation + "\u0000" + callerRequestId;
        return "quality-" + operation + "-" + MediaDevProjectRenderRuntime.sha256Hex(
                binding.getBytes(StandardCharsets.UTF_8));
    }

    private static String qualityProjectOwnerFingerprintBinding(Map<String, Object> localChoice) {
        Object rawDigest = localChoice.get("receiptDigest");
        if (!(rawDigest instanceof String digest) || !digest.matches("[0-9a-f]{64}")) {
            throw new MediaDevQualityOptimizationRuntime.QualityRefusedException(409,
                    "QUALITY_CHOICE_RECEIPT_MISMATCH", "The local choice digest is missing");
        }
        return digest;
    }

    /** Installs the optional DEV_ONLY rights-checked reference-conditioned scene routes (J-10). */
    MediaHttpHandler withDevReferenceScenes(MediaDevReferenceSceneRuntime referenceScenes) {
        this.devReferenceSceneRuntime = referenceScenes;
        this.devReferenceScenes = referenceScenes == null ? null
                : new MediaDevReferenceSceneRoutes(referenceScenes, runtime, this::simulationRegistrationContext);
        return this;
    }

    /** Installs the optional DEV_ONLY deterministic 3D rig render routes (J-13). */
    MediaHttpHandler withDevRig(MediaDevRigRuntime rigRuntime) {
        this.devRig = rigRuntime == null ? null
                : new MediaDevRigRoutes(rigRuntime, runtime, devProjectTimeline,
                        this::simulationRegistrationContext,
                        this::rigReadWorkspace);
        return this;
    }

    /** Installs the optional DEV_ONLY deterministic 2D animation render routes (J-12). */
    MediaHttpHandler withDevAnimation(MediaDevAnimationRuntime animationRuntime) {
        this.devAnimation = animationRuntime == null ? null
                : new MediaDevAnimationRoutes(animationRuntime, runtime, devProjectTimeline,
                        this::simulationRegistrationContext);
        return this;
    }

    /** Installs the optional DEV_ONLY tracked region edit routes (J-11). */
    MediaHttpHandler withDevRegionEdit(MediaDevRegionEditRuntime regionEdit) {
        this.devRegionEdit = regionEdit == null ? null : new MediaDevRegionEditRoutes(regionEdit, runtime,
                (exchange, tenantId, principalId, requestId) ->
                        simulationRegistrationContext(exchange, tenantId, principalId, requestId), this::commitRegionSelection);
        return this;
    }

    private Map<String, Object> commitRegionSelection(HttpExchange exchange, String tenant, String principal,
            MediaDevRegionEditRuntime.ProjectSelection selection, String projectId, String timelineId,
            String clipId, String previous, String applied) {
        if (devProjectTimeline == null || !devProjectTimeline.editReceiptEnabled()) {
            throw new MediaDevRegionEditRuntime.RegionEditRefusedException(503, "REGION_RECEIPT_UNAVAILABLE",
                    "Project edit receipts are required for reversible region edits", Map.of());
        }
        Project project = requirePersistedProjectWorkspaceAuthority(exchange, tenant, principal, projectId,
                MediaSharedWorkspaceMembership.PROJECT_TIMELINE_WRITE_SCOPE);
        Revision prior = devProjectTimeline.revision(tenant, principal, projectId, previous);
        TimelineSnapshot timeline = requireTimelineSnapshot(prior, timelineId);
        Clip clip = timeline.graph().clips().stream().filter(c -> c.clipId().equals(clipId))
                .findFirst().orElseThrow(MediaHttpHandler::regionConflict);
        if (!clip.source().equals(new SourceVersion(selection.original().artifactId(), selection.original().versionId()))
                || clip.registeredCreditSource() != null || clip.fileNarrationSource() != null
                || timeline.graph().tracks().stream().noneMatch(track -> track.trackId().equals(clip.trackId())
                        && track.kind() == TrackKind.VIDEO)) throw regionConflict();
        // The registered derivative preserves the verified presentation timestamps, never the capture receipt.
        Clip replacement = new Clip(clipId, clip.sceneId(), clip.trackId(),
                new SourceVersion(selection.rendered().artifactId(), selection.rendered().versionId()),
                clip.sourceIn(), clip.sourceOut(), clip.storyStart(), clip.storyDuration());
        var edit = selection.edit();
        String binding = MediaDevRequestLedger.fingerprint("media.dev.region.project.v1", projectId, previous,
                timelineId, clipId, edit.lineageId(), edit.versionNumber(), edit.manifestArtifactId(),
                edit.manifestArtifactVersionId(), edit.contentSha256());
        String applyId = "region-apply-" + binding;
        String head = devProjectTimeline.currentRevision(tenant, principal, projectId).revisionId();
        Revision result;
        try {
            if (applied == null && head.equals(previous)) {
                requireCurrentTimelineSources(exchange, tenant, principal, project, previous, prior, timeline,
                        java.util.stream.Stream.of(clip, replacement));
                requirePersistedProjectWorkspaceAuthority(exchange, tenant, principal, projectId,
                        MediaSharedWorkspaceMembership.PROJECT_TIMELINE_WRITE_SCOPE);
                result = devProjectTimeline.editTimeline(tenant, principal, projectId, timelineId, previous,
                        List.of(new PutClip(replacement)), applyId, binding);
            } else {
                Revision receipt = devProjectTimeline.readEditReceipt(tenant, principal, projectId, timelineId,
                        previous, List.of(new PutClip(replacement)), applyId, binding);
                if (receipt == null || !previous.equals(receipt.parentRevisionId())
                        || !receipt.revisionId().equals(applied == null ? head : applied)) throw regionConflict();
                result = applied == null ? receipt : devProjectTimeline.restoreRevision(tenant, principal,
                        projectId, applied, previous, "region-undo-" + binding, binding, target -> {
                            target.timelines().forEach(snapshot -> requireCurrentTimelineSources(exchange, tenant,
                                    principal, project, applied, target, snapshot, snapshot.graph().clips().stream()));
                            requirePersistedProjectWorkspaceAuthority(exchange, tenant, principal, projectId,
                                    MediaSharedWorkspaceMembership.PROJECT_TIMELINE_WRITE_SCOPE);
                        });
            }
        } catch (RevisionConflictException | IdempotencyConflictException stale) {
            throw regionConflict();
        }
        if (!devProjectTimeline.currentRevision(tenant, principal, projectId).revisionId().equals(result.revisionId())) {
            throw regionConflict();
        }
        return Map.of("projectId", projectId, "timelineId", timelineId, "clipId", clipId,
                "lineageId", edit.lineageId(), "version", edit.versionNumber(), "previousRevisionId", previous,
                "applyRevisionId", applied == null ? result.revisionId() : applied,
                "revisionId", result.revisionId(), "restored", applied != null);
    }

    private static MediaDevRegionEditRuntime.RegionEditRefusedException regionConflict() {
        return new MediaDevRegionEditRuntime.RegionEditRefusedException(409, "REGION_PROJECT_CONFLICT",
                "The project head, clip source or exact region apply receipt does not match", Map.of());
    }

    /** Installs the optional DEV_ONLY hosted-export routes (media.dev.delivery-export-destination-ack). */
    MediaHttpHandler withDevDelivery(MediaDevDeliveryRuntime delivery) {
        this.devDelivery = delivery == null ? null : new MediaDevDeliveryRoutes(runtime, delivery);
        return this;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        // Route against the raw path so each dynamic segment is decoded exactly once below.
        // URI#getPath() is already decoded; decoding a captured value again can turn an
        // encoded percent sequence into a path separator and select a different resource.
        String requestPath = exchange.getRequestURI().getRawPath();
        io.micrometer.core.instrument.Timer.Sample requestSample = HEALTH_PATHS.contains(requestPath)
                ? null : runtime.startWorkflowStage();
        try {
            String path = requestPath;
            String method = exchange.getRequestMethod();
            if (HEALTH_PATHS.contains(path)) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                health(exchange, path);
                return;
            }
            runtime.recordHttpRequest();
            boolean nativeLifecycleAuthorizationRoute = ("GET".equals(method)
                    && ("/api/v1/lifecycle-events".equals(path)
                    || "/api/v1/lifecycle-events/checkpoint".equals(path)))
                    || ("PUT".equals(method) && "/api/v1/lifecycle-events/checkpoint".equals(path))
                    || ("GET".equals(method) && LIFECYCLE_JOB_REF_PATH.matcher(path).matches());
            boolean canonicalInspectRead = "GET".equals(method) && CANONICAL_JOB_PATH.matcher(path).matches();
            if (!nativeLifecycleAuthorizationRoute && !canonicalInspectRead && !runtime.readyForRequest()) {
                error(exchange, 503, "RUNTIME_NOT_READY", "Media Runtime is not ready");
                return;
            }
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated =
                    MediaSecurityFilter.authenticatedPrincipal(exchange);
            if (authenticated == null) {
                runtime.recordDeniedRequest();
                error(exchange, 401, "UNAUTHENTICATED", "Authenticated Media identity is required");
                return;
            }
            String tenantId = authenticated.tenantId();
            String principalId = authenticated.principalId();

            if (MediaRouteManifest.isSharedAuthorityRoute(method, path)) {
                privateNoStore(exchange);
                if ("PUT".equals(method)) {
                    selectWorkspaceContext(exchange);
                } else {
                    listCanonicalProjects(exchange);
                }
                return;
            }

            if (path.startsWith("/dev/v1/")) {
                devOnlyRoutes(exchange, path, method, tenantId, principalId, authenticated);
                return;
            }

            if (MediaProductVerifiedLicenseRoutes.handles(path)) {
                rejectQuery(exchange);
                new MediaProductVerifiedLicenseRoutes(runtime).handle(exchange, path, method,
                        runtime.config().maximumBodyBytes(), new MediaDevCreativeOutputRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }

            if ("/api/v1/consents".equals(path)) {
                if ("POST".equals(method)) grantConsent(exchange, authenticated);
                else if ("GET".equals(method)) listConsents(exchange, tenantId, principalId);
                else methodNotAllowed(exchange, "GET, POST");
                return;
            }
            if ("/api/v1/lifecycle-events".equals(path)) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                NativeLifecycleQuery query = nativeLifecycleQuery(exchange);
                MediaNativeLifecycleFeedContracts.Authorized<MediaNativeLifecycleFeedContracts.FeedPage> result =
                        runtime.nativeLifecycleFeed().pull(nativeLifecycleScope(
                                exchange, MediaNativeLifecycleFeedContracts.Operation.FEED_READ),
                                query.limit(), query.cursor());
                json(exchange, 200, nativeLifecyclePage(result));
                return;
            }
            if ("/api/v1/lifecycle-events/checkpoint".equals(path)) {
                if ("GET".equals(method)) {
                    rejectQuery(exchange);
                    var result = runtime.nativeLifecycleFeed().readCheckpoint(
                            nativeLifecycleScope(exchange, MediaNativeLifecycleFeedContracts.Operation.CHECKPOINT_READ));
                    json(exchange, 200, nativeLifecycleCheckpoint(result));
                } else if ("PUT".equals(method)) {
                    rejectQuery(exchange);
                    Map<String, Object> body = nativeLifecycleAckBody(exchange);
                    var result = runtime.nativeLifecycleFeed().acknowledge(
                            nativeLifecycleScope(exchange, MediaNativeLifecycleFeedContracts.Operation.CHECKPOINT_ACK),
                            new MediaNativeLifecycleFeedContracts.CheckpointAck(
                                    integral(body.get("expectedVersion"), "expectedVersion"), stringValue(body.get("deliveryReceipt"))));
                    json(exchange, 200, nativeLifecycleCheckpoint(result));
                } else methodNotAllowed(exchange, "GET, PUT");
                return;
            }
            Matcher lifecycleJobRef = LIFECYCLE_JOB_REF_PATH.matcher(path);
            if (lifecycleJobRef.matches()) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                rejectQuery(exchange);
                String ref = decodePathSegment(lifecycleJobRef.group(1));
                var result = runtime.nativeLifecycleFeed().readTerminalJob(
                        nativeLifecycleScope(exchange,
                                MediaNativeLifecycleFeedContracts.Operation.TERMINAL_JOB_READBACK), ref);
                if (!result.value().terminal()) {
                    throw new FeedException(Failure.UNAVAILABLE,
                            "canonical lifecycle job is not currently terminal");
                }
                Map<String, Object> payload = new java.util.LinkedHashMap<>();
                payload.put("authorityRef", result.authorityRef());
                payload.put("aggregateRef", result.value().aggregateRef());
                payload.put("jobState", result.value().jobState());
                payload.put("aggregateVersion", result.value().aggregateVersion());
                payload.put("terminal", true);
                if (!result.value().transcodeResult().isEmpty()) {
                    payload.put("transcodeResult", result.value().transcodeResult());
                }
                json(exchange, 200, payload);
                return;
            }
            Matcher consent = CONSENT_PATH.matcher(path);
            if (consent.matches()) {
                String consentId = decodePathSegment(consent.group(1));
                if (consentId.isEmpty() || consentId.codePointCount(0, consentId.length()) > 255) {
                    throw new IllegalArgumentException("consentId must contain between 1 and 255 characters");
                }
                if ("GET".equals(method)) readConsent(exchange, tenantId, principalId, consentId);
                else if ("DELETE".equals(method)) revokeConsent(exchange, authenticated, consentId);
                else methodNotAllowed(exchange, "GET, DELETE");
                return;
            }
            if ("/api/v1/artifacts/uploads".equals(path)) {
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                beginUpload(exchange, tenantId, principalId); return;
            }
            Matcher chunk = CHUNK_PATH.matcher(path);
            if (chunk.matches()) {
                if (!"PUT".equals(method)) { methodNotAllowed(exchange, "PUT"); return; }
                int index;
                try {
                    index = Integer.parseInt(chunk.group(2));
                } catch (NumberFormatException failure) {
                    throw new IllegalArgumentException("chunkIndex must be an integer", failure);
                }
                if (index < 0) throw new IllegalArgumentException("chunkIndex must not be negative");
                appendChunk(exchange, tenantId, principalId, decodePathSegment(chunk.group(1)), index); return;
            }
            Matcher complete = COMPLETE_PATH.matcher(path);
            if (complete.matches()) {
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                completeUpload(exchange, tenantId, principalId, decodePathSegment(complete.group(1))); return;
            }
            Matcher upload = UPLOAD_PATH.matcher(path);
            if (upload.matches()) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                upload(exchange, tenantId, principalId, decodePathSegment(upload.group(1))); return;
            }
            Matcher artifact = ARTIFACT_PATH.matcher(path);
            if (artifact.matches()) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                String artifactId = decodePathSegment(artifact.group(1));
                if (!OPAQUE_ARTIFACT_ID.matcher(artifactId).matches()) {
                    throw new IllegalArgumentException("artifactId must be a bounded opaque identifier");
                }
                artifact(exchange, tenantId, principalId, artifactId); return;
            }
            if ("/api/v1/jobs".equals(path)) {
                if ("POST".equals(method)) submit(exchange, tenantId, principalId);
                else if ("GET".equals(method)) listJobs(exchange, tenantId, principalId);
                else methodNotAllowed(exchange, "GET, POST");
                return;
            }
            if ("/api/v2/jobs".equals(path)) {
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                submitCanonicalJob(exchange, tenantId);
                return;
            }
            Matcher canonicalJob = CANONICAL_JOB_PATH.matcher(path);
            if (canonicalJob.matches()) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                String jobId = decodePathSegment(canonicalJob.group(1));
                if (!OPAQUE_ARTIFACT_ID.matcher(jobId).matches()) {
                    throw new IllegalArgumentException("jobId must be a bounded opaque identifier");
                }
                canonicalJob(exchange, authenticated, jobId);
                return;
            }
            Matcher cancel = CANCEL_PATH.matcher(path);
            if (cancel.matches()) {
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                cancel(exchange, tenantId, principalId, decodePathSegment(cancel.group(1))); return;
            }
            Matcher job = JOB_PATH.matcher(path);
            if (job.matches()) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                job(exchange, tenantId, principalId, decodePathSegment(job.group(1))); return;
            }
            Matcher streamStateObservation = STREAM_STATE_OBSERVATION_PATH.matcher(path);
            if (streamStateObservation.matches()) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                inspectStreamStateSnapshot(exchange, tenantId, principalId,
                        decodePathSegment(streamStateObservation.group(1)));
                return;
            }
            if ("/api/v1/streams".equals(path) || "/api/v1/streams/capture".equals(path) && "POST".equals(method)) {
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                openStream(exchange, tenantId, principalId, path.endsWith("/capture")); return;
            }
            Matcher terminalReceipt = STREAM_TERMINAL_RECEIPT_PATH.matcher(path);
            if (terminalReceipt.matches()) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                readTerminalReceipt(exchange, tenantId, principalId, decodePathSegment(terminalReceipt.group(1)),
                        Long.parseLong(terminalReceipt.group(2)));
                return;
            }
            Matcher captureReceipt = STREAM_CAPTURE_RECEIPT_PATH.matcher(path);
            if (captureReceipt.matches()) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                readCaptureReceipt(exchange, tenantId, principalId, decodePathSegment(captureReceipt.group(1)),
                        Long.parseLong(captureReceipt.group(2)));
                return;
            }
            Matcher capture = STREAM_CAPTURE_PATH.matcher(path);
            if (capture.matches()) {
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                pullCapture(exchange, tenantId, principalId, decodePathSegment(capture.group(1)),
                        Long.parseLong(capture.group(2)));
                return;
            }
            Matcher connect = STREAM_CONNECT_PATH.matcher(path);
            if (connect.matches()) {
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                connectStream(exchange, tenantId, principalId, decodePathSegment(connect.group(1))); return;
            }
            Matcher frame = STREAM_FRAME_PATH.matcher(path);
            if (frame.matches()) {
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                long sequence;
                try {
                    sequence = Long.parseLong(frame.group(2));
                } catch (NumberFormatException failure) {
                    throw new IllegalArgumentException("sequence must be an integer", failure);
                }
                if (sequence < 0) throw new IllegalArgumentException("sequence must not be negative");
                frame(exchange, tenantId, principalId, decodePathSegment(frame.group(1)), sequence); return;
            }
            Matcher close = STREAM_CLOSE_PATH.matcher(path);
            if (close.matches()) {
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                closeStream(exchange, tenantId, principalId, decodePathSegment(close.group(1))); return;
            }
            Matcher stream = STREAM_PATH.matcher(path);
            if (stream.matches()) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                stream(exchange, tenantId, principalId, decodePathSegment(stream.group(1))); return;
            }
            if ("/api/v1/caption-versions".equals(path)) {
                if ("POST".equals(method)) registerCaptionVersion(exchange, tenantId, principalId);
                else if ("GET".equals(method)) listCaptionVersions(exchange, tenantId, principalId);
                else methodNotAllowed(exchange, "GET, POST");
                return;
            }
            Matcher captionVersion = CAPTION_VERSION_PATH.matcher(path);
            if (captionVersion.matches()) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                String captionVersionId = decodePathSegment(captionVersion.group(1));
                if (captionVersionId.isBlank() || captionVersionId.codePointCount(0, captionVersionId.length()) > 255) {
                    throw new IllegalArgumentException("captionVersionId must contain between 1 and 255 characters");
                }
                readCaptionVersion(exchange, tenantId, principalId, captionVersionId);
                return;
            }
            if ("/api/v1/providers".equals(path)) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                providers(exchange); return;
            }
            error(exchange, 404, "NOT_FOUND", "Route not found");
        } catch (MediaCapabilityNotAdmittedException failure) {
            admissionFailure(exchange, failure);
        } catch (WorkspaceProducerAuthorityDeniedException denied) {
            runtime.recordDeniedRequest();
            error(exchange, 403, "WORKSPACE_ACCESS_DENIED",
                    "Current workspace membership does not authorize this operation");
        } catch (WorkspaceProducerAuthorityUnavailableException unavailable) {
            error(exchange, 503, "WORKSPACE_AUTHORITY_UNAVAILABLE",
                    "Current workspace authorization and canonical source ownership are unavailable");
        } catch (MediaRuntime.WorkloadDelegationDeniedException denied) {
            runtime.recordDeniedRequest();
            error(exchange, 403, "WORKLOAD_AUTHORITY_DENIED",
                    "Current workload authorization no longer permits this job disclosure");
        } catch (MediaRuntime.WorkloadDelegationUnavailableException unavailable) {
            error(exchange, 503, "WORKLOAD_AUTHORITY_UNAVAILABLE",
                    "Current workload authorization could not be verified; inspect the job before retrying");
        } catch (MediaRuntime.WorkloadDelegationConflictException conflict) {
            error(exchange, 409, "WORKLOAD_AUTHORITY_CONFLICT",
                    "The workload authorization is expired or conflicts with the durable job attempt");
        } catch (MediaStreamOutcomeUnknownException failure) {
            error(exchange, 503, "UNKNOWN_OUTCOME",
                    "Media stream operation outcome is uncertain; inspect the session before retrying",
                    false, Map.of());
        } catch (MediaRuntime.JobCancellationNotFoundException failure) {
            error(exchange, 404, "JOB_NOT_FOUND", "Media job not found");
        } catch (MediaRuntime.JobCancellationVersionConflictException failure) {
            error(exchange, 409, "VERSION_CONFLICT", "Job version changed before cancellation was reserved",
                    Map.of("expectedVersion", failure.expected(), "currentVersion", failure.actual()));
        } catch (MediaRuntime.JobCancellationRequestConflictException failure) {
            error(exchange, 409, "IDEMPOTENCY_CONFLICT",
                    "A different cancellation request already owns this job; inspect the durable job state");
        } catch (MediaJobListUnavailableException failure) {
            error(exchange, 503, "UNAVAILABLE", "Media job-list store is unavailable");
        } catch (MediaSharedJobReconciliationPolicy.DeniedException failure) {
            runtime.recordDeniedRequest();
            error(exchange, 403, "ACCESS_DENIED",
                    "Current policy does not authorize this job reconciliation");
        } catch (MediaSharedJobReconciliationPolicy.UnavailableException failure) {
            error(exchange, 503, "UNAVAILABLE",
                    "Current job reconciliation authority could not be verified");
        } catch (MediaSharedConsentPolicy.DeniedException denied) {
            runtime.recordDeniedRequest();
            error(exchange, 403, "CONSENT_POLICY_DENIED",
                    "Current Media policy does not authorize this exact consent mutation");
        } catch (MediaSharedConsentPolicy.UnavailableException unavailable) {
            error(exchange, 503, "CONSENT_AUTHORITY_UNAVAILABLE",
                    "Current Media consent authority could not be verified");
        } catch (MediaConsentAdministration.IdempotencyConflictException conflict) {
            error(exchange, 409, "IDEMPOTENCY_CONFLICT",
                    "The requestId is already bound to a different consent mutation");
        } catch (MediaConsentAdministration.VersionConflictException conflict) {
            error(exchange, 409, "CONSENT_VERSION_CONFLICT",
                    "The consent version changed before the requested mutation",
                    Map.of("expectedVersion", conflict.expectedVersion(),
                            "currentVersion", conflict.currentVersion()));
        } catch (MediaConsentAdministration.AlreadyRevokedException conflict) {
            error(exchange, 409, "CONSENT_ALREADY_REVOKED",
                    "The current consent revision is already revoked");
        } catch (MediaConsentAdministration.AuthorityMismatchException denied) {
            runtime.recordDeniedRequest();
            error(exchange, 403, "CONSENT_SCOPE_DENIED",
                    "The requested consent target or scope does not match the current owner record");
        } catch (MediaConsentAdministration.OutcomeUnknownException unknown) {
            error(exchange, 503, "UNKNOWN_OUTCOME",
                    "Consent mutation outcome is uncertain; retry the same requestId to reconcile",
                    false, Map.of());
        } catch (MediaConsentAdministration.OwnerUnavailableException unavailable) {
            error(exchange, 503, "CONSENT_OWNER_UNAVAILABLE",
                    "The canonical consent owner is unavailable");
        } catch (FeedException failure) {
            nativeLifecycleFailure(exchange, failure);
        } catch (MediaCanonicalRecorderRenderPlanResolver.ResolutionFailure failure) {
            error(exchange, 422, failure.errorCode(),
                    "Exact J18 render plan is unavailable for this project revision");
        } catch (MediaGrpcCapture.Unavailable unavailable) {
            error(exchange, 503, "CAPTURE_UNAVAILABLE", "Capture provider unavailable");
        } catch (SecurityException failure) {
            runtime.recordDeniedRequest();
            error(exchange, 403, "TENANT_FORBIDDEN", "Request tenant is not permitted");
        } catch (IllegalArgumentException failure) {
            error(exchange, 400, "INVALID_REQUEST", "Media request is invalid");
        } catch (IllegalStateException failure) {
            error(exchange, 409, "MEDIA_STATE_CONFLICT", "Media resource state changed; re-read before retrying");
        } catch (Exception failure) {
            error(exchange, 500, "INTERNAL_ERROR", "Media Runtime request failed");
        } finally {
            runtime.stopWorkflowStage(requestSample, MediaWorkflowMetrics.Stage.REQUEST);
        }
    }

    private void grantConsent(
            HttpExchange exchange, MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated)
            throws IOException {
        rejectQuery(exchange);
        privateNoStore(exchange);
        requireJsonRequest(exchange);
        ConsentGrantBody body;
        try {
            Map<String, Object> payload = mapper.readValue(
                    boundedBody(exchange, runtime.config().maximumBodyBytes()), new TypeReference<>() { });
            Set<String> allowed = Set.of("requestId", "purposes", "allowedRegions", "externalProcessingAllowed",
                    "biometricProcessingAllowed", "expiresAt");
            Set<String> required = Set.of("purposes", "allowedRegions", "externalProcessingAllowed",
                    "biometricProcessingAllowed");
            if (!allowed.containsAll(payload.keySet()) || !payload.keySet().containsAll(required)) {
                throw new IllegalArgumentException("Consent grant body fields do not match its declared shape");
            }
            String requestId = payload.containsKey("requestId") && payload.get("requestId") != null
                    ? requiredString(payload.get("requestId"), "requestId") : null;
            Instant expiresAt = payload.get("expiresAt") == null ? null
                    : requiredInstant(payload.get("expiresAt"), "expiresAt");
            body = new ConsentGrantBody(requestId,
                    requiredStringSet(payload.get("purposes"), "purposes"),
                    requiredStringSet(payload.get("allowedRegions"), "allowedRegions"),
                    requiredBoolean(payload.get("externalProcessingAllowed"), "externalProcessingAllowed"),
                    requiredBoolean(payload.get("biometricProcessingAllowed"), "biometricProcessingAllowed"),
                    expiresAt);
        } catch (Exception invalidBody) {
            throw new IllegalArgumentException("Consent grant body is invalid", invalidBody);
        }
        if (body.requestId() == null || body.requestId().isBlank()) {
            error(exchange, 422, "CONSENT_REQUEST_ID_REQUIRED",
                    "A body requestId is required for a replay-safe consent grant",
                    false, Map.of("effectDisposition", "NO_EFFECT"));
            return;
        }
        String requestId = body.requestId();
        requireRequestId(requestId);
        String idempotencyKey = optionalSingleHeader(exchange, "Idempotency-Key");
        if (idempotencyKey != null && !requestId.equals(idempotencyKey)) {
            throw new IllegalArgumentException("Idempotency-Key must equal the body requestId");
        }
        String correlationId = optionalCorrelationHeader(exchange);
        validateConsentGrantBody(body);
        MediaConsentAdministration administration = requireConsentAdministration();
        String fingerprint = MediaConsentAdministration.grantFingerprint(body.purposes(), body.allowedRegions(),
                body.externalProcessingAllowed(), body.biometricProcessingAllowed(), body.expiresAt());
        Map<String, String> facts = Map.of(
                "requestFingerprint", fingerprint,
                "purposeSet", canonicalSet(body.purposes()),
                "regionSet", canonicalSet(body.allowedRegions()),
                "externalProcessingAllowed", Boolean.toString(body.externalProcessingAllowed()),
                "biometricProcessingAllowed", Boolean.toString(body.biometricProcessingAllowed()),
                "expiresAt", body.expiresAt() == null ? "<never>" : body.expiresAt().toString());
        String targetId = "media.principal/" + authenticated.principalId();
        var authority = sharedConsentPolicy.authorize(authenticated,
                MediaConsentAdministration.GRANT_OPERATION, "media:consent:create", targetId, requestId, facts);
        var grant = new MediaConsentAdministration.GrantRequest(
                authenticated.tenantId(), authenticated.principalId(), requestId, correlationId,
                authority.decisionId(), body.purposes(), body.allowedRegions(),
                body.externalProcessingAllowed(), body.biometricProcessingAllowed(), body.expiresAt());
        var result = administration.grant(grant);
        consentMutationResponse(exchange, 201, result, "GRANT_RECORDED");
    }

    /**
     * Noncanonical local-development APIs. Routes are reachable only after the security filter
     * validates a signed DEV_ONLY token and remain absent from MediaRouteManifest/OpenAPI.
     */
    private void devOnlyRoutes(HttpExchange exchange, String path, String method,
                               String tenantId, String principalId,
                               MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) throws IOException {
        if (!MediaSecurityFilter.isDevOnlyIdentity(exchange)) {
            error(exchange, 403, "DEV_ONLY_IDENTITY_REQUIRED", "A signed DEV_ONLY identity is required");
            return;
        }
        if (devStoryboardPlans != null && MediaDevStoryboardPlanRoutes.handles(path)) {
            devStoryboardPlans.handle(exchange, path, method, tenantId, principalId, authenticated,
                    runtime.config().maximumBodyBytes(), new MediaDevCreativeOutputRoutes.Responder() {
                        @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                            MediaHttpHandler.this.json(e, status, body);
                        }
                        @Override public void error(HttpExchange e, int status, String code, String message,
                                                    Map<String, ?> details) throws IOException {
                            MediaHttpHandler.this.error(e, status, code, message, details);
                        }
                    });
            return;
        }
        if (devStoryboardSceneGraphs != null && MediaDevStoryboardSceneGraphRoutes.handles(path)) {
            devStoryboardSceneGraphs.handle(exchange, path, method, tenantId, principalId,
                    runtime.config().maximumBodyBytes(), new MediaDevCreativeOutputRoutes.Responder() {
                        @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                            MediaHttpHandler.this.json(e, status, body);
                        }
                        @Override public void error(HttpExchange e, int status, String code, String message,
                                                    Map<String, ?> details) throws IOException {
                            MediaHttpHandler.this.error(e, status, code, message, details);
                        }
                    });
            return;
        }
        if (devErasure != null) {
            MediaDevCreativeOutputRoutes.Responder erasureOut = new MediaDevCreativeOutputRoutes.Responder() {
                @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                    MediaHttpHandler.this.json(e, status, body);
                }
                @Override public void error(HttpExchange e, int status, String code, String message,
                                            Map<String, ?> details) throws IOException {
                    MediaHttpHandler.this.error(e, status, code, message, details);
                }
            };
            if (MediaDevErasureRoutes.handles(path)) {
                devErasure.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                        erasureOut);
                return;
            }
            // A read of an erased artifact id answers a typed 410 on every artifact-bearing DEV route.
            if (devErasure.refuseIfErased(exchange, path, method, tenantId, principalId, erasureOut)) return;
        }
        if (devProviderCatalog != null && MediaDevProviderCatalogRoutes.handles(path)) {
            devProviderCatalog.handle(exchange, path, method, new MediaDevCreativeOutputRoutes.Responder() {
                @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                    MediaHttpHandler.this.json(e, status, body);
                }
                @Override public void error(HttpExchange e, int status, String code, String message,
                                            Map<String, ?> details) throws IOException {
                    MediaHttpHandler.this.error(e, status, code, message, details);
                }
            });
            return;
        }
        if (devIntake != null && MediaDevIntakeRoutes.handles(path)) {
            devIntake.handle(exchange, path, method, tenantId, principalId);
            return;
        }
        if (devRights != null && MediaDevRightsRoutes.handles(path)) {
            devRights.handle(exchange, path, method, tenantId, principalId);
            return;
        }
        if (devFileNarrationApprovals != null && MediaDevFileNarrationApprovalRoutes.handles(path)) {
            devFileNarrationApprovals.handle(exchange, path, method, authenticated);
            return;
        }
        if (devDelivery != null && MediaDevDeliveryRoutes.handles(path)) {
            devDelivery.handle(exchange, path, method, tenantId, principalId);
            return;
        }
        if (devCaptions != null && MediaDevCaptionRoutes.handles(path)) {
            devCaptions.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                    new MediaDevCreativeOutputRoutes.Responder() {
                        @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                            MediaHttpHandler.this.json(e, status, body);
                        }
                        @Override public void error(HttpExchange e, int status, String code, String message,
                                                    Map<String, ?> details) throws IOException {
                            MediaHttpHandler.this.error(e, status, code, message, details);
                        }
                    });
            return;
        }
        if (devLive != null && MediaDevLiveSessionRoutes.handles(path)) {
            devLive.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                    new MediaDevCreativeOutputRoutes.Responder() {
                        @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                            MediaHttpHandler.this.json(e, status, body);
                        }
                        @Override public void error(HttpExchange e, int status, String code, String message,
                                                    Map<String, ?> details) throws IOException {
                            MediaHttpHandler.this.error(e, status, code, message, details);
                        }
                    });
            return;
        }
        if (devMasters != null && MediaDevMasterRoutes.handles(path)) {
            devMasters.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                    new MediaDevCreativeOutputRoutes.Responder() {
                        @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                            MediaHttpHandler.this.json(e, status, body);
                        }
                        @Override public void error(HttpExchange e, int status, String code, String message,
                                                    Map<String, ?> details) throws IOException {
                            MediaHttpHandler.this.error(e, status, code, message, details);
                        }
                    });
            return;
        }
        if (devAudio != null && MediaDevAudioRoutes.handles(path)) {
            devAudio.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                    new MediaDevCreativeOutputRoutes.Responder() {
                        @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                            MediaHttpHandler.this.json(e, status, body);
                        }
                        @Override public void error(HttpExchange e, int status, String code, String message,
                                                    Map<String, ?> details) throws IOException {
                            MediaHttpHandler.this.error(e, status, code, message, details);
                        }
                    });
            return;
        }
        if (devRequestOutcomes != null && MediaDevRequestOutcomeRoutes.handles(path)) {
            devRequestOutcomes.handle(exchange, path, method, tenantId, principalId,
                    new MediaDevCreativeOutputRoutes.Responder() {
                        @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                            MediaHttpHandler.this.json(e, status, body);
                        }
                        @Override public void error(HttpExchange e, int status, String code, String message,
                                                    Map<String, ?> details) throws IOException {
                            MediaHttpHandler.this.error(e, status, code, message, details);
                        }
                    });
            return;
        }
        if (devSpeech != null && MediaDevSpeechRoutes.handles(path)) {
            devSpeech.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                    new MediaDevCreativeOutputRoutes.Responder() {
                        @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                            MediaHttpHandler.this.json(e, status, body);
                        }
                        @Override public void error(HttpExchange e, int status, String code, String message,
                                                    Map<String, ?> details) throws IOException {
                            MediaHttpHandler.this.error(e, status, code, message, details);
                        }
                    });
            return;
        }
        try {
            if ("/dev/v1/artifact-upload-policy".equals(path)) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                json(exchange, 200, Map.of(
                        "schemaVersion", "media.dev.artifact-upload-policy.v1",
                        "scope", "DEV_ONLY",
                        "maxChunkBytes", runtime.config().maximumChunkBytes()));
                return;
            }
            if (MediaDevUploadCompletionRoutes.handles(path)) {
                devUploadCompletion.handle(exchange, path, method, tenantId, principalId,
                        new MediaDevCreativeOutputRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }
            if (MediaDevArtifactVersionMetadataRoutes.handles(path)) {
                devArtifactVersionMetadata.handle(exchange, path, method, tenantId, principalId,
                        new MediaDevCreativeOutputRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }
            if (MediaDevArtifactContentRoutes.handles(path)) {
                devArtifactContent.handle(exchange, path, method, tenantId, principalId,
                        new MediaDevCreativeOutputRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }
            Matcher localJobReconcile = Pattern.compile("^/dev/v1/jobs/([^/]+)/reconcile-outcome$").matcher(path);
            if (localJobReconcile.matches()) {
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                rejectQuery(exchange);
                if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, MediaDevOnlyRoutePermissions.JOB_RECONCILE)) {
                    error(exchange, 403, "JOB_RECONCILE_PERMISSION_REQUIRED",
                            "A signed DEV_ONLY media:job:reconcile permission is required");
                    return;
                }
                String jobId = decodePathSegment(localJobReconcile.group(1));
                byte[] body = boundedBody(exchange, runtime.config().maximumBodyBytes());
                MediaCanonicalJobReconcileRequest request = MediaCanonicalJobReconcileRequest.parse(jobId, body);
                json(exchange, 200, runtime.reconcileCanonicalTranscodeJob(request, authenticated));
                return;
            }
            Matcher localJobCancel = Pattern.compile("^/dev/v1/jobs/([^/]+)/cancel$").matcher(path);
            if (localJobCancel.matches()) {
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, MediaDevOnlyRoutePermissions.JOB_CANCEL)) {
                    error(exchange, 403, "JOB_CANCEL_PERMISSION_REQUIRED",
                            "A DEV_ONLY job cancellation permission is required");
                    return;
                }
                String jobId = decodePathSegment(localJobCancel.group(1));
                if (runtime.job(tenantId, principalId, jobId).isEmpty()) {
                    error(exchange, 404, "JOB_NOT_FOUND", "Media job not found");
                    return;
                }
                Map<String, Object> body = mapper.readValue(
                        boundedBody(exchange, runtime.config().maximumBodyBytes()), new TypeReference<>() { });
                if (body == null || body.isEmpty()
                        || !Set.of("requestId", "expectedVersion").containsAll(body.keySet())
                        || !body.containsKey("requestId")) {
                    throw new IllegalArgumentException("job cancellation request fields do not match its declared shape");
                }
                String requestId = requiredString(body.get("requestId"), "requestId");
                Long expectedVersion = null;
                if (body.containsKey("expectedVersion")) {
                    Object rawVersion = body.get("expectedVersion");
                    if (!(rawVersion instanceof Number number)) {
                        throw new IllegalArgumentException("expectedVersion must be an integer");
                    }
                    try {
                        expectedVersion = new java.math.BigDecimal(number.toString()).longValueExact();
                        if (expectedVersion < 1) throw new IllegalArgumentException("expectedVersion must be positive");
                    } catch (ArithmeticException invalid) {
                        throw new IllegalArgumentException("expectedVersion must be a positive 64-bit integer", invalid);
                    }
                }
                json(exchange, 200, runtime.cancelLocalDevelopmentJob(
                        tenantId, principalId, jobId, requestId, expectedVersion));
                return;
            }
            if (devComposite != null && MediaDevCompositeRenderRoutes.handles(path)) {
                devComposite.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                        new MediaDevCreativeOutputRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }
            if (devStoryboards != null && MediaDevStoryboardRoutes.handles(path)) {
                devStoryboards.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                        new MediaDevCreativeOutputRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }
            if (devDub != null && MediaDevDubRoutes.handles(path)) {
                devDub.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                        new MediaDevCreativeOutputRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }
            if (devGrounded != null && MediaDevGroundedRoutes.handles(path)) {
                devGrounded.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                        new MediaDevCreativeOutputRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }
            if (devSimulation != null && MediaDevSimulationRoutes.handles(path)) {
                devSimulation.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                        new MediaDevCreativeOutputRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }
            if (devRegionEdit != null && MediaDevRegionEditRoutes.handles(path)) {
                devRegionEdit.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                        new MediaDevCreativeOutputRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }
            if (devAnimation != null && MediaDevAnimationRoutes.handles(path)) {
                devAnimation.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                        new MediaDevCreativeOutputRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }
            if (devReferenceScenes != null && MediaDevReferenceSceneRoutes.handles(path)) {
                devReferenceScenes.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                        new MediaDevCreativeOutputRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }
            if (devRig != null && MediaDevRigRoutes.handles(path)) {
                devRig.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                        new MediaDevCreativeOutputRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }
            if (devQuality != null && MediaDevQualityRoutes.handles(path)) {
                devQuality.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                        new MediaDevCreativeOutputRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }
            if (devVideo != null && MediaDevVideoRoutes.handles(path)) {
                devVideo.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                        new MediaDevCreativeOutputRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }
            if (devSpatial != null && MediaDevSpatialRoutes.handles(path)) {
                devSpatial.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                        new MediaDevCreativeOutputRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }
            if (devVision != null && MediaDevVisionRoutes.handles(path)) {
                devVision.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                        new MediaDevCreativeOutputRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }
            if (devProjectTimeline == null) {
                error(exchange, 404, "NOT_FOUND", "Local project timeline routes are not enabled");
                return;
            }
            if (devReview != null && MediaDevReviewRoutes.handles(path)) {
                devReview.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                        new MediaDevReviewRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }
            if (devCreative != null && MediaDevCreativeOutputRoutes.handles(path)) {
                devCreative.handle(exchange, path, method, tenantId, principalId, runtime.config().maximumBodyBytes(),
                        new MediaDevCreativeOutputRoutes.Responder() {
                            @Override public void json(HttpExchange e, int status, Object body) throws IOException {
                                MediaHttpHandler.this.json(e, status, body);
                            }
                            @Override public void error(HttpExchange e, int status, String code, String message,
                                                        Map<String, ?> details) throws IOException {
                                MediaHttpHandler.this.error(e, status, code, message, details);
                            }
                        });
                return;
            }
            if ("/dev/v1/context".equals(path)) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                boolean artifactCreate = MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:create");
                boolean artifactWrite = MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:write");
                boolean artifactRead = MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read");
                String authority = MediaSecurityFilter.verifiedOidcBearer(exchange) == null
                        ? "synthetic-local-owner-scope; no Shared membership or production authority"
                        : "verified OIDC identity; current Shared membership is required per workspace operation; DEV_ONLY";
                json(exchange, 200, Map.of(
                        "tenantId", tenantId,
                        "principalId", principalId,
                        "selectedAuthorizedWorkspaceId", devProjectTimeline.workspaceId(tenantId, principalId),
                        "workspaceName", "Private DEV_ONLY workspace",
                        "authority", authority,
                        "capabilities", Map.of(
                                "artifactUpload", artifactCreate && artifactWrite,
                                "artifactRead", artifactRead),
                        "scope", "DEV_ONLY"));
                return;
            }
            if ("/dev/v1/projects".equals(path)) {
                if ("GET".equals(method)) {
                    ProjectListQueryParameters query = projectListQuery(exchange);
                    ProjectListResult result = devProjectTimeline.listProjects(tenantId, principalId,
                            query.workspaceId(), query.pageToken());
                    json(exchange, 200, projectListView(result));
                    return;
                }
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "GET, POST"); return; }
                rejectQuery(exchange);
                Map<String, Object> body = mapper.readValue(
                        boundedBody(exchange, runtime.config().maximumBodyBytes()), new TypeReference<>() { });
                if (body == null) throw new IllegalArgumentException("project create request is required");
                requireExactKeys(body, Set.of("selectedAuthorizedWorkspaceId", "title", "requestId"),
                        "project create request");
                String requestedWorkspace = requiredString(
                        body.get("selectedAuthorizedWorkspaceId"), "selectedAuthorizedWorkspaceId");
                String selectedWorkspace = selectedWorkspacePreference(tenantId, principalId);
                if (selectedWorkspace == null && localDevOwnerAuthority(exchange)) {
                    selectedWorkspace = devProjectTimeline.workspaceId(tenantId, principalId);
                }
                if (selectedWorkspace == null) throw new WorkspaceProducerAuthorityUnavailableException();
                if (!selectedWorkspace.equals(requestedWorkspace)) {
                    throw new WorkspaceProducerAuthorityDeniedException();
                }
                requireProjectCreateAuthority(exchange, selectedWorkspace);
                var created = devProjectTimeline.createProject(tenantId, principalId,
                        selectedWorkspace,
                        requiredString(body.get("title"), "title"), requiredString(body.get("requestId"), "requestId"));
                json(exchange, created.createdNow() ? 201 : 200, Map.of(
                        "project", created.project(),
                        "initialRevision", devRevisionView(created.initialRevision()),
                        "createdNow", created.createdNow(),
                        "scope", "DEV_ONLY"));
                return;
            }
            Matcher graphBinding = Pattern.compile("^/dev/v1/projects/([^/]+)/scene-graphs/bindings$").matcher(path);
            if (graphBinding.matches()) {
                String bindingStage = "authority";
                try {
                    if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                    rejectQuery(exchange);
                    if (exchange.getRemoteAddress().getAddress() == null
                            || !exchange.getRemoteAddress().getAddress().isLoopbackAddress()
                            || !MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")) {
                        error(exchange, 403, "ACCESS_DENIED", "Local artifact read authority is required", Map.of());
                        return;
                    }
                    String projectId = decodePathSegment(graphBinding.group(1));
                    Project project = requirePersistedProjectWorkspaceAuthority(exchange, tenantId, principalId,
                            projectId, MediaSharedWorkspaceMembership.PROJECT_TIMELINE_WRITE_SCOPE);
                    Map<String, Object> body = mapper.readValue(boundedBody(exchange, runtime.config().maximumBodyBytes()),
                            new TypeReference<>() { });
                    if (body == null) throw new IllegalArgumentException("SceneGraph binding request is required");
                    requireExactKeys(body, Set.of("expectedHeadRevisionId", "timelineId", "requestId", "graphs"),
                            "SceneGraph binding request");
                    String head = requiredString(body.get("expectedHeadRevisionId"), "expectedHeadRevisionId");
                    String timelineId = requiredString(body.get("timelineId"), "timelineId");
                    if (devReferenceSceneRuntime == null) throw new IllegalStateException("reference scene authority unavailable");
                    bindingStage = "provenance";
                    var request = new ProjectSceneGraphBinding.Request(projectId, head, timelineId,
                            requiredString(body.get("requestId"), "requestId"),
                            sceneGraphDrafts(body.get("graphs"), tenantId, principalId, project.workspaceId()));
                    bindingStage = "revision";
                    Revision base = devProjectTimeline.revision(tenantId, principalId, projectId, head);
                    bindingStage = "append";
                    var result = devProjectTimeline.bindSceneGraphs(tenantId, principalId, request, (actor, id, source) -> {
                        for (TimelineSnapshot snapshot : base.timelines()) {
                            List<Clip> matching = snapshot.graph().clips().stream().filter(clip -> clip.source().equals(source)).toList();
                            if (!matching.isEmpty()) {
                                requireCurrentTimelineSources(exchange, tenantId, principalId, project, head, base, snapshot,
                                        matching.stream());
                                return true;
                            }
                        }
                        return false;
                    });
                    bindingStage = "readback";
                    var candidate = devProjectTimeline.resolveStoryboardCandidate(tenantId, principalId,
                            new com.ghatana.media.production.timeline.StoryboardSceneGraphResolver.CandidateRequest(
                                    projectId, result.revisionId(), request.graphs().stream().map(graph ->
                                    new com.ghatana.media.production.timeline.StoryboardSceneGraphResolver.SceneGraphSelector(
                                            projectId, graph.sceneGraphId(), graph.semanticVersion())).toList()));
                    if (candidate.resolution() != com.ghatana.media.production.timeline.StoryboardSceneGraphResolver.Resolution.RESOLVED_EXACT) {
                        error(exchange, 503, "SCENE_GRAPH_READBACK_UNAVAILABLE", "Exact SceneGraph readback is unavailable", Map.of());
                        return;
                    }
                    json(exchange, 201, Map.of("revision", devRevisionView(result), "sceneGraphs", candidate.sceneGraphs(), "scope", "DEV_ONLY"));
                    return;
                } catch (IllegalStateException failure) {
                    // Report the fixed stage and exception types only. Graph contents and identities are private.
                    System.getLogger(MediaHttpHandler.class.getName()).log(System.Logger.Level.WARNING,
                            sceneGraphBindingFailureSummary(bindingStage, failure));
                    throw failure;
                }
            }
            Matcher projectSourceMetadata = Pattern.compile(
                    "^/dev/v1/projects/([^/]+)/source-artifacts/([^/]+)/metadata$").matcher(path);
            if (projectSourceMetadata.matches()) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                rejectQuery(exchange);
                if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")) {
                    runtime.recordDeniedRequest();
                    error(exchange, 403, "ARTIFACT_READ_PERMISSION_REQUIRED",
                            "A DEV_ONLY artifact read permission is required to inspect source metadata");
                    return;
                }
                String projectId = decodePathSegment(projectSourceMetadata.group(1));
                String artifactId = decodePathSegment(projectSourceMetadata.group(2));
                if (!OPAQUE_ARTIFACT_ID.matcher(artifactId).matches()) {
                    throw new IllegalArgumentException("artifactId must be a bounded opaque identifier");
                }
                Project project = requirePersistedProjectWorkspaceAuthority(exchange, tenantId, principalId,
                        projectId, MediaSharedWorkspaceMembership.PROJECT_TIMELINE_READ_SCOPE);
                MediaArtifact artifact = runtime.artifact(tenantId, principalId, artifactId).orElse(null);
                if (artifact == null
                        || !tenantId.equals(artifact.tenantId())
                        || !principalId.equals(artifact.principalId())
                        || !artifactId.equals(artifact.artifactId())) {
                    error(exchange, 404, "SOURCE_ARTIFACT_NOT_FOUND",
                            "Source artifact is not available in this project and owner scope");
                    return;
                }
                json(exchange, 200, Map.of(
                        "projectId", project.projectId(),
                        "artifactId", artifact.artifactId(),
                        "artifactVersionId", artifact.versionId(),
                        "fileName", artifact.fileName(),
                        "contentType", artifact.contentType(),
                        "sizeBytes", artifact.sizeBytes(),
                        "sha256", artifact.sha256(),
                        "observedAt", Instant.now().toString(),
                        "scope", "DEV_ONLY"));
                return;
            }
            Matcher editReceipt = Pattern.compile("^/dev/v1/projects/([^/]+)/timelines/([^/]+)/edits/receipt$")
                    .matcher(path);
            if (editReceipt.matches()) {
                if (!devProjectTimeline.editReceiptEnabled()) {
                    error(exchange, 404, "NOT_FOUND", "Local timeline edit receipt observation is not enabled");
                    return;
                }
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                rejectQuery(exchange);
                Map<String, Object> body = mapper.readValue(
                        boundedBody(exchange, runtime.config().maximumBodyBytes()), new TypeReference<>() { });
                if (body == null) throw new IllegalArgumentException("timeline edit request is required");
                requireExactKeys(body, Set.of("expectedHeadRevisionId", "edits", "requestId"), "timeline edit receipt request");
                String requestId = requiredString(body.get("requestId"), "requestId");
                String projectId = decodePathSegment(editReceipt.group(1));
                String timelineId = decodePathSegment(editReceipt.group(2));
                Project editProject = requirePersistedProjectWorkspaceAuthority(exchange, tenantId, principalId,
                        projectId,
                        MediaSharedWorkspaceMembership.PROJECT_TIMELINE_READ_SCOPE);
                List<Edit> edits = toTimelineEdits(body.get("edits"));
                List<Clip> putClips = edits.stream().filter(PutClip.class::isInstance)
                        .map(PutClip.class::cast).map(PutClip::clip).toList();
                if (!putClips.isEmpty()) {
                    if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")) {
                        runtime.recordDeniedRequest();
                        error(exchange, 403, "ARTIFACT_READ_PERMISSION_REQUIRED",
                                "A DEV_ONLY artifact read permission is required to reference a source version");
                        return;
                    }
                    String expectedHead = requiredString(body.get("expectedHeadRevisionId"), "expectedHeadRevisionId");
                    Revision sourceRevision = devProjectTimeline.revision(
                            tenantId, principalId, projectId, expectedHead);
                    TimelineSnapshot sourceTimeline = requireTimelineSnapshot(sourceRevision, timelineId);
                    requireCurrentTimelineSources(exchange, tenantId, principalId, editProject, expectedHead,
                            sourceRevision, sourceTimeline, putClips.stream());
                }
                Map<String, Object> observation = new LinkedHashMap<>(Map.of("scope", "DEV_ONLY", "requestId", requestId));
                try {
                    Revision revision = devProjectTimeline.readEditReceipt(tenantId, principalId,
                            projectId, timelineId, requiredString(body.get("expectedHeadRevisionId"), "expectedHeadRevisionId"),
                            edits, requestId);
                    observation.put("outcome", revision == null ? "OUTCOME_UNKNOWN" : "APPLIED");
                    if (revision != null) observation.put("revisionId", revision.revisionId());
                } catch (IdempotencyConflictException conflict) {
                    observation.put("outcome", "IDEMPOTENCY_CONFLICT");
                } catch (ProjectAccessDeniedException denied) {
                    throw new ProjectNotFoundException();
                } catch (IllegalStateException unavailable) {
                    observation.put("outcome", "OUTCOME_UNKNOWN");
                }
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                json(exchange, 200, observation);
                return;
            }
            Matcher timelineEdits = Pattern.compile("^/dev/v1/projects/([^/]+)/timelines/([^/]+)/edits$")
                    .matcher(path);
            if (timelineEdits.matches()) {
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                rejectQuery(exchange);
                Map<String, Object> body = mapper.readValue(
                        boundedBody(exchange, runtime.config().maximumBodyBytes()), new TypeReference<>() { });
                if (body == null) throw new IllegalArgumentException("timeline edit request is required");
                requireExactKeys(body, Set.of("expectedHeadRevisionId", "edits", "requestId"), "timeline edit request");
                List<Edit> edits = toTimelineEdits(body.get("edits"));
                String projectId = decodePathSegment(timelineEdits.group(1));
                String timelineId = decodePathSegment(timelineEdits.group(2));
                Project revisionProject = requirePersistedProjectWorkspaceAuthority(exchange, tenantId, principalId,
                        projectId,
                        MediaSharedWorkspaceMembership.PROJECT_TIMELINE_WRITE_SCOPE);
                List<Clip> putClips = edits.stream().filter(PutClip.class::isInstance)
                        .map(PutClip.class::cast).map(PutClip::clip).toList();
                if (!putClips.isEmpty()) {
                    if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")) {
                        error(exchange, 403, "ARTIFACT_READ_PERMISSION_REQUIRED",
                                "A DEV_ONLY artifact read permission is required to reference a source version");
                        return;
                    }
                    String expectedHead = requiredString(body.get("expectedHeadRevisionId"), "expectedHeadRevisionId");
                    Revision sourceRevision = devProjectTimeline.revision(
                            tenantId, principalId, projectId, expectedHead);
                    TimelineSnapshot sourceTimeline = requireTimelineSnapshot(sourceRevision, timelineId);
                    requireCurrentTimelineSources(exchange, tenantId, principalId, revisionProject, expectedHead,
                            sourceRevision, sourceTimeline, putClips.stream());
                }
                Revision revision = devProjectTimeline.editTimeline(tenantId, principalId,
                        projectId, timelineId,
                        requiredString(body.get("expectedHeadRevisionId"), "expectedHeadRevisionId"), edits,
                        requiredString(body.get("requestId"), "requestId"));
                json(exchange, 201, Map.of("revision", devRevisionView(revision), "scope", "DEV_ONLY"));
                return;
            }
            Matcher restoreProject = Pattern.compile("^/dev/v1/projects/([^/]+)/restore$").matcher(path);
            if (restoreProject.matches()) {
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                Map<String, Object> body = mapper.readValue(
                        boundedBody(exchange, runtime.config().maximumBodyBytes()), new TypeReference<>() { });
                if (body == null) throw new IllegalArgumentException("restore body is required");
                requireExactKeys(body, Set.of("expectedHeadRevisionId", "targetRevisionId", "requestId"), "restore request");
                String projectId = decodePathSegment(restoreProject.group(1));
                String expectedHead = requiredString(body.get("expectedHeadRevisionId"), "expectedHeadRevisionId");
                String targetRevisionId = requiredString(body.get("targetRevisionId"), "targetRevisionId");
                Project project = requirePersistedProjectWorkspaceAuthority(exchange, tenantId, principalId,
                        projectId, MediaSharedWorkspaceMembership.PROJECT_TIMELINE_WRITE_SCOPE);
                Revision revision = devProjectTimeline.restoreRevision(tenantId, principalId,
                        projectId, expectedHead, targetRevisionId,
                        requiredString(body.get("requestId"), "requestId"),
                        target -> target.timelines().forEach(timeline -> requireCurrentTimelineSources(
                                exchange, tenantId, principalId, project, expectedHead, target, timeline,
                                timeline.graph().clips().stream())));
                json(exchange, 201, Map.of("revision", devRevisionView(revision), "scope", "DEV_ONLY"));
                return;
            }
            Matcher project = Pattern.compile("^/dev/v1/projects/([^/]+)$").matcher(path);
            if (project.matches()) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                String projectId = decodePathSegment(project.group(1));
                Project ownerProject = requirePersistedProjectWorkspaceAuthority(exchange, tenantId, principalId,
                        projectId, MediaSharedWorkspaceMembership.PROJECT_TIMELINE_READ_SCOPE);
                json(exchange, 200, Map.of(
                        "project", ownerProject,
                        "currentRevision", devRevisionView(devProjectTimeline.currentRevision(tenantId, principalId, projectId)),
                        "scope", "DEV_ONLY"));
                return;
            }
            Matcher timelineCreateReceipt = Pattern.compile("^/dev/v1/projects/([^/]+)/timelines/receipt$")
                    .matcher(path);
            if (timelineCreateReceipt.matches()) {
                if (!devProjectTimeline.editReceiptEnabled()) {
                    error(exchange, 404, "NOT_FOUND", "Local timeline receipt observation is not enabled");
                    return;
                }
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                rejectQuery(exchange);
                Map<String, Object> body = mapper.readValue(
                        boundedBody(exchange, runtime.config().maximumBodyBytes()), new TypeReference<>() { });
                if (body == null) throw new IllegalArgumentException("timeline create receipt request is required");
                requireExactKeys(body, Set.of("expectedHeadRevisionId", "timelineId", "requestId"),
                        "timeline create receipt request");
                String requestId = requiredString(body.get("requestId"), "requestId");
                String projectId = decodePathSegment(timelineCreateReceipt.group(1));
                requirePersistedProjectWorkspaceAuthority(exchange, tenantId, principalId, projectId,
                        MediaSharedWorkspaceMembership.PROJECT_TIMELINE_READ_SCOPE);
                Map<String, Object> observation = new LinkedHashMap<>(Map.of("scope", "DEV_ONLY", "requestId", requestId));
                try {
                    Revision receipt = devProjectTimeline.readTimelineCreateReceipt(tenantId, principalId, projectId,
                            requiredString(body.get("expectedHeadRevisionId"), "expectedHeadRevisionId"),
                            requiredString(body.get("timelineId"), "timelineId"), requestId);
                    observation.put("outcome", receipt == null ? "OUTCOME_UNKNOWN" : "APPLIED");
                    if (receipt != null) observation.put("revisionId", receipt.revisionId());
                } catch (IdempotencyConflictException conflict) {
                    observation.put("outcome", "IDEMPOTENCY_CONFLICT");
                } catch (ProjectAccessDeniedException denied) {
                    throw new ProjectNotFoundException();
                } catch (IllegalStateException unavailable) {
                    observation.put("outcome", "OUTCOME_UNKNOWN");
                }
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                json(exchange, 200, observation);
                return;
            }
            Matcher timelines = Pattern.compile("^/dev/v1/projects/([^/]+)/timelines$").matcher(path);
            if (timelines.matches()) {
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                Map<String, Object> body = mapper.readValue(
                        boundedBody(exchange, runtime.config().maximumBodyBytes()), new TypeReference<>() { });
                if (body == null) throw new IllegalArgumentException("timeline creation request is required");
                requireExactKeys(body, Set.of("expectedHeadRevisionId", "timelineId", "requestId"), "timeline creation request");
                requirePersistedProjectWorkspaceAuthority(exchange, tenantId, principalId,
                        decodePathSegment(timelines.group(1)),
                        MediaSharedWorkspaceMembership.PROJECT_TIMELINE_WRITE_SCOPE);
                var revision = devProjectTimeline.createTimeline(tenantId, principalId,
                        decodePathSegment(timelines.group(1)),
                        requiredString(body.get("expectedHeadRevisionId"), "expectedHeadRevisionId"),
                        requiredString(body.get("timelineId"), "timelineId"),
                        requiredString(body.get("requestId"), "requestId"));
                json(exchange, 201, Map.of("revision", devRevisionView(revision), "scope", "DEV_ONLY"));
                return;
            }
            Matcher renders = Pattern.compile("^/dev/v1/projects/([^/]+)/renders$").matcher(path);
            if (renders.matches()) {
                if (!"POST".equals(method)) { methodNotAllowed(exchange, "POST"); return; }
                if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")
                        || !MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:create")) {
                    runtime.recordDeniedRequest();
                    error(exchange, 403, "ARTIFACT_PERMISSION_REQUIRED",
                            "DEV_ONLY artifact read and create permissions are required to render a project");
                    return;
                }
                Map<String, Object> body = mapper.readValue(
                        boundedBody(exchange, runtime.config().maximumBodyBytes()), new TypeReference<>() { });
                if (body == null) throw new IllegalArgumentException("render request is required");
                Set<String> renderKeys = new java.util.HashSet<>(Set.of("requestId", "revisionId", "timelineId",
                        "width", "height", "framesPerSecond"));
                if (body.containsKey("format")) renderKeys.add("format");
                if (body.containsKey("storyboardRenderBinding")) renderKeys.add("storyboardRenderBinding");
                requireExactKeys(body, renderKeys, "render request");
                MediaDevProjectRenderRuntime.Format format = MediaDevProjectRenderRuntime.Format.GIF;
                if (body.containsKey("format")) {
                    String requested = requiredString(body.get("format"), "format");
                    if ("mp4".equals(requested)) format = MediaDevProjectRenderRuntime.Format.MP4;
                    else if (!"gif".equals(requested)) throw new IllegalArgumentException("format must be gif or mp4");
                }
                var request = new MediaDevProjectRenderRuntime.RenderRequest(
                        requiredString(body.get("requestId"), "requestId"),
                        requiredString(body.get("revisionId"), "revisionId"),
                        requiredString(body.get("timelineId"), "timelineId"),
                        boundedInt(body.get("width"), "width"), boundedInt(body.get("height"), "height"),
                        boundedInt(body.get("framesPerSecond"), "framesPerSecond"), format,
                        body.containsKey("storyboardRenderBinding")
                                ? MediaDevStoryboardPlanRoutes.parseRenderBinding(body.get("storyboardRenderBinding"))
                                : null);
                String projectId = decodePathSegment(renders.group(1));
                Project projectOwner = requirePersistedProjectWorkspaceAuthority(exchange, tenantId, principalId,
                        projectId, MediaSharedWorkspaceMembership.PROJECT_TIMELINE_READ_SCOPE);
                var registrationContext = projectRenderRegistrationContext(exchange, tenantId, principalId,
                        request.requestId(), projectOwner.workspaceId());
                var result = devProjectRender.render(registrationContext, projectId, request);
                json(exchange, result.replayed() ? 200 : 201, devRenderView(result));
                return;
            }
            Matcher renderRead = Pattern.compile("^/dev/v1/projects/([^/]+)/renders/([^/]+)$").matcher(path);
            if (renderRead.matches()) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                var result = devProjectRender.reopen(tenantId, principalId,
                        decodePathSegment(renderRead.group(1)), decodePathSegment(renderRead.group(2)));
                if (result.isEmpty()) {
                    error(exchange, 404, "RENDER_NOT_FOUND", "Render is not available in this project and owner scope");
                    return;
                }
                json(exchange, 200, devRenderView(result.get()));
                return;
            }
            Matcher revision = Pattern.compile("^/dev/v1/projects/([^/]+)/revisions/([^/]+)$").matcher(path);
            if (revision.matches()) {
                if (!"GET".equals(method)) { methodNotAllowed(exchange, "GET"); return; }
                String projectId = decodePathSegment(revision.group(1));
                Project revisionProject = requirePersistedProjectWorkspaceAuthority(exchange, tenantId, principalId,
                        projectId,
                        MediaSharedWorkspaceMembership.PROJECT_TIMELINE_READ_SCOPE);
                String revisionId = decodePathSegment(revision.group(2));
                J18RenderPreparationQuery preparationQuery = j18RenderPreparationQuery(exchange);
                if (preparationQuery != null) {
                    privateNoStore(exchange);
                    Map<String, Object> preparation = j18RenderPreparation(
                            authenticated, revisionProject, revisionId, preparationQuery);
                    json(exchange, 200, Map.of("scope", "DEV_ONLY", "renderPreparation", preparation));
                    return;
                }
                rejectQuery(exchange);
                json(exchange, 200, Map.of("revision", devRevisionView(
                        devProjectTimeline.revision(tenantId, principalId, projectId, revisionId)),
                        "scope", "DEV_ONLY"));
                return;
            }
            error(exchange, 404, "NOT_FOUND", "Local project timeline route not found");
        } catch (ProjectNotFoundException failure) {
            error(exchange, 404, "PROJECT_NOT_FOUND", "Project is not available in this tenant and owner scope");
        } catch (MediaDevRenderAdmission.CapacityExhaustedException failure) {
            error(exchange, 429, MediaDevRenderAdmission.CAPACITY_CODE,
                    "DEV_ONLY render capacity is exhausted; retry the same requestId after the Retry-After delay",
                    true, Map.of("scope", failure.scope()));
        } catch (MediaDevProjectRenderRuntime.SourceUseAuthorityUnavailableException failure) {
            error(exchange, 503, "SOURCE_USE_AUTHORITY_UNAVAILABLE",
                    "This operation is blocked because current workspace-scoped source rights and policy are unavailable",
                    true, Map.of("scope", "DEV_ONLY", "outcome", "UNAVAILABLE"));
        } catch (MediaRuntime.SourceUseAuthorizationException failure) {
            switch (failure.status()) {
                case UNAVAILABLE -> error(exchange, 503, "SOURCE_USE_AUTHORITY_UNAVAILABLE",
                        "This operation is blocked because current workspace-scoped source rights and policy are unavailable",
                        true, Map.of("scope", "DEV_ONLY", "outcome", "UNAVAILABLE"));
                case STALE -> error(exchange, 409, "SOURCE_USE_AUTHORITY_STALE",
                        "Current source-use authority changed or expired during this render",
                        true, Map.of("scope", "DEV_ONLY", "outcome", "STALE"));
                case REVOKED -> error(exchange, 403, "SOURCE_USE_REVOKED",
                        "Current source-use authority does not allow this render",
                        false, Map.of("scope", "DEV_ONLY", "outcome", "REVOKED"));
                case DENIED -> error(exchange, 403, "SOURCE_USE_NOT_AUTHORIZED",
                        "Current source-use authority does not allow this render",
                        false, Map.of("scope", "DEV_ONLY", "outcome", "DENIED"));
                case ALLOWED -> throw new IllegalStateException("allowed source-use status cannot be an exception");
            }
        } catch (MediaDevProjectRenderRuntime.SourceVersionUnavailableException failure) {
            runtime.recordDeniedRequest();
            error(exchange, 404, "SOURCE_VERSION_NOT_FOUND",
                    "The exact source artifact version is not available to this DEV_ONLY principal");
        } catch (MediaDevProjectRenderRuntime.RenderNotSupportedException failure) {
            error(exchange, 422, failure.code(), failure.getMessage());
        } catch (MediaDevProjectRenderRuntime.RenderCodecUnavailableException failure) {
            error(exchange, 503, "RENDER_CODEC_UNAVAILABLE",
                    "The DEV_ONLY MP4 codec pipeline is not configured or not runnable on this host");
        } catch (MediaDevProjectRenderRuntime.RenderTimeoutException failure) {
            error(exchange, 504, "RENDER_TIMEOUT",
                    "The DEV_ONLY render exceeded its time budget and was cancelled; nothing was registered. "
                            + "Retry the same requestId");
        } catch (MediaDevProjectRenderRuntime.RenderOutcomeUnknownException failure) {
            error(exchange, 503, "RENDER_OUTCOME_UNKNOWN",
                    "The DEV_ONLY render process ended abnormally; its outcome is unknown and nothing was registered. "
                            + "Retry the same requestId");
        } catch (MediaDevProjectRenderRuntime.RenderExecutionFailedException failure) {
            error(exchange, 502, "RENDER_EXECUTION_FAILED", "Render did not produce a verified output",
                    Map.of("reason", failure.reason()));
        } catch (MediaDevProjectRenderRuntime.RenderRegistrationFailedException failure) {
            error(exchange, 502, "RENDER_REGISTRATION_FAILED",
                    "Rendered output was not registered; retry with the same requestId to resume");
        } catch (ProjectAccessDeniedException failure) {
            runtime.recordDeniedRequest();
            error(exchange, 403, "PROJECT_ACCESS_DENIED", "Principal is not authorized to access this project");
        } catch (IdempotencyConflictException failure) {
            error(exchange, 409, "IDEMPOTENCY_CONFLICT", "Request ID was already used for this operation with another payload");
        } catch (MediaRuntime.DevJobCancellationVersionConflictException failure) {
            error(exchange, 409, "JOB_VERSION_CONFLICT", "Job version changed before cancellation was reserved",
                    Map.of("expectedVersion", failure.expected(), "currentVersion", failure.actual()));
        } catch (MediaRuntime.DevJobCancellationConflictException failure) {
            error(exchange, 409, "CANCELLATION_REQUEST_CONFLICT",
                    "A different cancellation request already owns this job; inspect the durable job state");
        } catch (MediaRuntime.DevJobCancellationNotAdmittedException failure) {
            error(exchange, 422, "JOB_CANCELLATION_NOT_ADMITTED",
                    "Local cancellation requires the exact dev profile and an in-process LOCAL provider");
        } catch (RevisionConflictException failure) {
            error(exchange, 409, "REVISION_CONFLICT", "Project head changed; re-read before retrying", Map.of(
                    "expectedHeadRevisionId", failure.expectedRevisionId(),
                    "currentHeadRevisionId", failure.currentHeadRevisionId()));
        } catch (IllegalArgumentException failure) {
            error(exchange, 400, "INVALID_REQUEST", "Local project timeline request is invalid");
        } catch (IllegalStateException failure) {
            error(exchange, 409, "MEDIA_STATE_CONFLICT", "Project timeline state changed; re-read before retrying");
        }
    }

    private void listConsents(HttpExchange exchange, String tenantId, String principalId) throws IOException {
        privateNoStore(exchange);
        MediaConsentAdministration administration = requireConsentAdministration();
        var observed = administration.listObserved(tenantId, principalId, queryLimit(exchange, 100, true));
        var values = observed.value();
        json(exchange, 200, Map.of("consents", values, "records", values, "count", values.size(),
                "readVersion", observed.readVersion(), "observedAt", observed.observedAt()));
    }

    private void readConsent(HttpExchange exchange, String tenantId, String principalId, String consentId)
            throws IOException {
        rejectQuery(exchange);
        privateNoStore(exchange);
        MediaConsentAdministration administration = requireConsentAdministration();
        var observed = administration.inspect(tenantId, principalId, consentId);
        if (observed.value().isEmpty()) {
            error(exchange, 404, "CONSENT_NOT_FOUND", "Media consent not found");
            return;
        }
        MediaConsentAdministration.ConsentRecord record = observed.value().orElseThrow();
        exchange.getResponseHeaders().set("ETag", consentEtag(record.version()));
        Map<String, Object> payload = consentRecordPayload(record);
        payload.put("record", consentRecordPayload(record));
        payload.put("readVersion", observed.readVersion());
        payload.put("observedAt", observed.observedAt());
        json(exchange, 200, payload);
    }

    private void revokeConsent(HttpExchange exchange,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated, String consentId)
            throws IOException {
        rejectQuery(exchange);
        privateNoStore(exchange);
        byte[] bodyBytes = boundedBody(exchange, runtime.config().maximumBodyBytes(), true);
        Map<String, Object> body = Map.of();
        if (bodyBytes.length > 0) {
            requireJsonRequest(exchange);
            try {
                body = mapper.readValue(bodyBytes, new TypeReference<>() { });
            } catch (Exception invalidBody) {
                throw new IllegalArgumentException("Consent revoke body is invalid", invalidBody);
            }
            if (!Set.of("requestId").containsAll(body.keySet())) {
                throw new IllegalArgumentException("Consent revoke body has unsupported fields");
            }
            if (!body.containsKey("requestId")) {
                throw new IllegalArgumentException("Consent revoke requestId is required when a body is supplied");
            }
        }
        String idempotencyKey = optionalSingleHeader(exchange, "Idempotency-Key");
        String correlationId = optionalCorrelationHeader(exchange);
        String bodyRequestId = body.get("requestId") == null ? null : requiredString(body.get("requestId"), "requestId");
        if (idempotencyKey != null && bodyRequestId != null && !bodyRequestId.equals(idempotencyKey)) {
            throw new IllegalArgumentException("Idempotency-Key must equal the body requestId");
        }
        String requestId = bodyRequestId == null ? idempotencyKey : bodyRequestId;
        if (requestId == null) {
            error(exchange, 422, "CONSENT_REQUEST_ID_REQUIRED",
                    "Supply requestId in the body or Idempotency-Key for a replay-safe consent revoke",
                    false, Map.of("effectDisposition", "NO_EFFECT"));
            return;
        }
        requireRequestId(requestId);
        long expectedVersion = consentVersionFromIfMatch(exchange);
        MediaConsentAdministration administration = requireConsentAdministration();
        var observation = administration.inspect(authenticated.tenantId(), authenticated.principalId(), consentId);
        var current = observation.value().orElse(null);
        if (current == null) {
            error(exchange, 404, "CONSENT_NOT_FOUND", "Media consent not found");
            return;
        }
        MediaConsentAdministration.ConsentRecord expectedRecord;
        if (expectedVersion == current.version() && current.revokedAt() == null) {
            expectedRecord = current;
        } else if (current.revokedAt() != null && current.version() == expectedVersion + 1) {
            // Same-request retries after a committed revoke are matched against the exact preimage
            // persisted in the request fingerprint. The owner receipt still decides replay vs conflict.
            expectedRecord = new MediaConsentAdministration.ConsentRecord(
                    current.tenantId(), current.consentId(), current.principalId(), current.purposes(),
                    current.allowedRegions(), current.externalProcessingAllowed(), current.biometricProcessingAllowed(),
                    current.grantedAt(), current.expiresAt(), null, expectedVersion);
        } else {
            throw new MediaConsentAdministration.VersionConflictException(expectedVersion, current.version());
        }
        String consentRef = MediaConsentAdministration.consentRef(expectedRecord);
        String fingerprint = MediaConsentAdministration.revokeFingerprint(
                consentId, expectedVersion, expectedRecord);
        Map<String, String> facts = Map.of(
                "requestFingerprint", fingerprint,
                "consentRef", consentRef,
                "consentVersion", Long.toString(expectedRecord.version()),
                "purposeSet", canonicalSet(expectedRecord.purposes()),
                "regionSet", canonicalSet(expectedRecord.allowedRegions()),
                "externalProcessingAllowed", Boolean.toString(expectedRecord.externalProcessingAllowed()),
                "biometricProcessingAllowed", Boolean.toString(expectedRecord.biometricProcessingAllowed()),
                "grantedAt", expectedRecord.grantedAt().toString(),
                "expiresAt", expectedRecord.expiresAt() == null ? "<never>" : expectedRecord.expiresAt().toString());
        // Re-evaluate the exact stored scope immediately before the atomic version-fenced mutation.
        var authorization = sharedConsentPolicy.authorize(authenticated,
                MediaConsentAdministration.REVOKE_OPERATION, "media:consent:revoke", consentRef, requestId, facts);
        var request = new MediaConsentAdministration.RevokeRequest(
                authenticated.tenantId(), authenticated.principalId(), requestId, correlationId,
                consentId, expectedVersion, expectedRecord, authorization.decisionId());
        var result = administration.revoke(request);
        if (result.isEmpty()) {
            error(exchange, 404, "CONSENT_NOT_FOUND", "Media consent not found");
            return;
        }
        consentMutationResponse(exchange, 200, result.orElseThrow(), "CONSENT_REVOKED");
    }

    private void beginUpload(HttpExchange exchange, String tenantId, String principalId) throws IOException {
        rejectQuery(exchange);
        UploadRequest request;
        try {
            Map<String, Object> body = mapper.readValue(
                    boundedBody(exchange, runtime.config().maximumBodyBytes()), new TypeReference<>() { });
            requireExactKeys(body, Set.of("tenantId", "principalId", "fileName", "contentType",
                    "expectedSizeBytes", "expectedSha256", "classification", "retention", "metadata"),
                    "upload request");
            Map<String, Object> metadata = stringMap(body.get("metadata"), "metadata");
            if (metadata.size() > 64) throw new IllegalArgumentException("metadata exceeds 64 properties");
            request = new UploadRequest(
                    requiredString(body.get("tenantId"), "tenantId"),
                    requiredString(body.get("principalId"), "principalId"),
                    requiredString(body.get("fileName"), "fileName"),
                    requiredString(body.get("contentType"), "contentType"),
                    integral(body.get("expectedSizeBytes"), "expectedSizeBytes"),
                    requiredString(body.get("expectedSha256"), "expectedSha256"),
                    requiredString(body.get("classification"), "classification"),
                    Duration.parse(requiredString(body.get("retention"), "retention")), metadata);
        } catch (Exception invalidBody) {
            throw new IllegalArgumentException("Upload request body is invalid", invalidBody);
        }
        if (!tenantId.equals(request.tenantId())) {
            throw new SecurityException("Upload tenant does not match authenticated tenant");
        }
        if (!principalId.equals(request.principalId())) {
            throw new SecurityException("Upload principal does not match authenticated principal");
        }
        Map<String, Object> sanitizedMetadata = MediaMetadataSanitizer.sanitize(request.metadata());
        if (MediaDevProjectRenderRuntime.RENDER_SCHEMA.equals(sanitizedMetadata.get("renderSchema"))) {
            throw new IllegalArgumentException("project render metadata is server-owned");
        }
        if (sanitizedMetadata.containsKey(MediaDevSpeechRuntime.SCHEMA_FIELD)) {
            throw new IllegalArgumentException("speechSchema metadata is server-owned");
        }
        UploadRequest sanitized = new UploadRequest(
                request.tenantId(),
                principalId,
                request.fileName(),
                request.contentType(),
                request.expectedSizeBytes(),
                request.expectedSha256(),
                request.classification(),
                request.retention(),
                sanitizedMetadata);
        String idempotencyKey = requiredHeader(exchange, "Idempotency-Key");
        if (idempotencyKey.strip().startsWith("dev-render:")) {
            throw new IllegalArgumentException("project render idempotency keys are server-owned");
        }
        String originCorrelationId = optionalCorrelationHeader(exchange);
        String workspaceId = requireSelectedWorkspaceProducerAuthority(
                exchange, tenantId, principalId, MediaSharedWorkspaceMembership.BEGIN_UPLOAD_SCOPE);
        json(exchange, 201, UploadSessionObservation.from(
                runtime.beginUpload(sanitized, idempotencyKey, authenticatedPrincipal(exchange), originCorrelationId,
                        workspaceId)));
    }

    private void appendChunk(
            HttpExchange exchange, String tenantId, String principalId, String uploadId, int index) throws IOException {
        rejectQuery(exchange);
        UploadSession existing = runtime.upload(tenantId, principalId, uploadId).orElse(null);
        if (existing == null) {
            error(exchange, 404, "UPLOAD_NOT_FOUND", "Upload session not found");
            return;
        }
        String ownerWorkspace = runtime.uploadWorkspaceId(tenantId, principalId, uploadId)
                .orElseThrow(WorkspaceProducerAuthorityUnavailableException::new);
        requireCurrentWorkspaceProducerAuthority(
                exchange, ownerWorkspace, MediaSharedWorkspaceMembership.APPEND_UPLOAD_CHUNK_SCOPE);
        byte[] chunk = boundedBody(exchange, runtime.config().maximumChunkBytes());
        // Optional per-chunk integrity: a client that declares the chunk SHA-256 gets a typed refusal, and nothing is
        // appended, when the bytes that arrived are not the bytes it hashed (corruption in transit).
        String declared = exchange.getRequestHeaders().getFirst(CHUNK_SHA256_HEADER);
        if (declared != null) {
            if (!declared.matches("[0-9a-f]{64}")) {
                error(exchange, 400, "CHUNK_CHECKSUM_INVALID", "X-Chunk-SHA256 must be 64 lowercase hex characters");
                return;
            }
            if (!declared.equals(sha256Hex(chunk))) {
                error(exchange, 422, "CHUNK_CHECKSUM_MISMATCH",
                        "The received chunk does not match its declared SHA-256; the chunk was not appended");
                return;
            }
        }
        json(exchange, 200, UploadSessionObservation.from(runtime.appendUploadChunk(
                authenticatedPrincipal(exchange), uploadId, index, chunk)));
    }

    private void completeUpload(
            HttpExchange exchange, String tenantId, String principalId, String uploadId) throws IOException {
        rejectQuery(exchange);
        UploadSession existing = runtime.upload(tenantId, principalId, uploadId).orElse(null);
        if (existing == null) {
            error(exchange, 404, "UPLOAD_NOT_FOUND", "Upload session not found");
            return;
        }
        String ownerWorkspace = runtime.uploadWorkspaceId(tenantId, principalId, uploadId)
                .orElseThrow(WorkspaceProducerAuthorityUnavailableException::new);
        requireCurrentWorkspaceProducerAuthority(
                exchange, ownerWorkspace, MediaSharedWorkspaceMembership.COMPLETE_UPLOAD_SCOPE);
        try {
            json(exchange, 201, ArtifactResponse.from(
                    runtime.completeUpload(authenticatedPrincipal(exchange), uploadId)));
        } catch (MediaVerifiedLicenseIngestion.RegistrationException unavailable) {
            error(exchange, 503, "LICENSE_REGISTRATION_UNAVAILABLE",
                    "Upload is durable; authorized source-rights registration could not be confirmed");
        }
    }

    private void upload(HttpExchange exchange, String tenantId, String principalId, String uploadId) throws IOException {
        rejectQuery(exchange);
        final UploadSession session;
        try {
            session = runtime.upload(tenantId, principalId, uploadId).orElse(null);
        } catch (IllegalStateException | UnsupportedOperationException unavailable) {
            error(exchange, 503, "UNAVAILABLE", "Media upload status is unavailable");
            return;
        }
        if (session == null) {
            error(exchange, 404, "UPLOAD_NOT_FOUND", "Upload session not found"); return;
        }
        // The source contract defines this read-only query as tenant-and-owning-principal scoped.
        // runtime.upload filters by that verified host identity; mutation routes separately read
        // the persisted owner workspace and require their operation-specific Shared scopes.
        // Do not borrow append authority for inspect-upload: Shared has no approved inspect scope.
        json(exchange, 200, UploadSessionObservation.from(session));
    }

    private void artifact(HttpExchange exchange, String tenantId, String principalId, String artifactId) throws IOException {
        rejectQuery(exchange);
        MediaArtifact artifact = runtime.artifact(tenantId, principalId, artifactId).orElse(null);
        if (artifact == null) {
            error(exchange, 404, "ARTIFACT_NOT_FOUND", "Media artifact not found"); return;
        }
        json(exchange, 200, ArtifactResponse.from(artifact));
    }

    private void submit(HttpExchange exchange, String tenantId, String principalId) throws IOException {
        requireJsonRequest(exchange);
        rejectQuery(exchange);
        ProcessingJobRequest request;
        try {
            request = mapper.readValue(
                    boundedBody(exchange, runtime.config().maximumBodyBytes()), ProcessingJobRequest.class);
        } catch (Exception invalidBody) {
            throw new IllegalArgumentException("Job request body is invalid", invalidBody);
        }
        if (!tenantId.equals(request.tenantId())) throw new SecurityException("Job tenant does not match authenticated tenant");
        if (!principalId.equals(request.principalId())) {
            throw new SecurityException("Job principal does not match authenticated principal");
        }
        String workspaceId;
        if (request.jobType() == JobType.RENDER) {
            workspaceId = requireSelectedWorkspaceProducerAuthority(
                    exchange, tenantId, principalId, MediaSharedWorkspaceMembership.SUBMIT_JOB_SCOPE);
        } else {
            // Use the exact version when it is present, but retain the owned current artifact for
            // workspace authorization when the requested digest is stale. Runtime.submit owns the
            // typed stale-version rejection; this preflight must not turn it into INVALID_REQUEST.
            MediaArtifact source = request.requestedArtifactVersion()
                    .flatMap(version -> runtime.artifact(tenantId, principalId, request.artifactId(), version))
                    .or(() -> runtime.artifact(tenantId, principalId, request.artifactId()))
                    .orElseThrow(() -> new IllegalArgumentException("Media artifact not found or source version is stale"));
            String sourceWorkspace = runtime.artifactWorkspaceId(
                            tenantId, principalId, source.artifactId(), source.versionId())
                    .orElseThrow(WorkspaceProducerAuthorityUnavailableException::new);
            workspaceId = requireCurrentWorkspaceProducerAuthority(
                    exchange, sourceWorkspace, MediaSharedWorkspaceMembership.SUBMIT_JOB_SCOPE);
        }
        MediaSecurityFilter.VerifiedOidcBearer userBearer = MediaSecurityFilter.verifiedOidcBearer(exchange);
        ProcessingJob submitted = runtime.submit(request, authenticatedPrincipal(exchange), workspaceId,
                userBearer == null ? null : userBearer.token());
        operationStatusHeaders(exchange, "/api/v1/jobs/" + submitted.jobId());
        json(exchange, 202, runtime.projectJobView(submitted));
    }

    private void submitCanonicalJob(HttpExchange exchange, String tenantId) throws IOException {
        requireJsonRequest(exchange);
        rejectQuery(exchange);
        byte[] body = boundedBody(exchange, runtime.config().maximumBodyBytes());
        MediaSourceAuthorizationContracts.AuthenticatedPrincipal principal = authenticatedPrincipal(exchange);
        final boolean transcode;
        try {
            transcode = MediaCanonicalJobSubmitRequest.targetsTranscodeOperation(body);
        } catch (Exception invalidBody) {
            throw new IllegalArgumentException("Canonical job request body is invalid", invalidBody);
        }
        if (transcode) {
            submitCanonicalTranscodeJob(exchange, tenantId, principal, body);
            return;
        }
        MediaCanonicalJobSubmitRequest request;
        try {
            request = MediaCanonicalJobSubmitRequest.parse(body, mapper, tenantId);
        } catch (Exception invalidBody) {
            throw new IllegalArgumentException("Canonical job request body is invalid", invalidBody);
        }
        MediaSecurityFilter.VerifiedOidcBearer userBearer = MediaSecurityFilter.verifiedOidcBearer(exchange);
        Map<String, Object> response = runtime.submitCanonicalRenderJob(
                request, principal, devProjectTimeline, devCompositeRuntime,
                selectedWorkspacePreference(tenantId, principal.principalId()),
                userBearer == null ? null : userBearer.token());
        try {
            validateCanonicalRenderSubmitResponse(request, principal, response);
        } catch (IllegalStateException invalidResponse) {
            response = canonicalRenderUnknownSubmitResponse(request, principal);
        }
        if (response == null || !(response.get("outcome") instanceof String outcome)) {
            throw new IllegalStateException("Canonical job submit returned no outcome");
        }
        int status = switch (outcome) {
            case "REQUEST_ACKNOWLEDGED" -> 202;
            case "UNKNOWN_OUTCOME" -> 503;
            case "REJECTED" -> 422;
            default -> throw new IllegalStateException("Canonical job submit returned an unsupported outcome");
        };
        if ("REQUEST_ACKNOWLEDGED".equals(outcome)
                && response.get("durableAdmissionReceipt") instanceof Map<?, ?> receipt
                && receipt.get("jobId") instanceof String jobId
                && OPAQUE_ARTIFACT_ID.matcher(jobId).matches()) {
            operationStatusHeaders(exchange, "/api/v2/jobs/" + jobId);
        }
        json(exchange, status, response);
    }

    private Map<String, Object> canonicalRenderUnknownSubmitResponse(
            MediaCanonicalJobSubmitRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal principal) {
        String fingerprint = MediaRuntime.canonicalRenderSubmissionFingerprint(
                request.canonicalRequest(), request.directRequestFields(), principal);
        return Map.of(
                "outcome", "UNKNOWN_OUTCOME",
                "operationRef", "media.operation.job.submit.v1",
                "operationVersion", 1,
                "requestId", request.requestId(),
                "requestFingerprint", fingerprint,
                "observedAt", Instant.now().toString(),
                "uncertaintyReason", "submit response could not be verified; replay the identical requestId");
    }

    private void submitCanonicalTranscodeJob(
            HttpExchange exchange,
            String tenantId,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal principal,
            byte[] body) throws IOException {
        long handlerStarted = System.nanoTime();
        Long gatewayQueueNanos = MediaHttpService.dispatchDelayNanos();
        if (gatewayQueueNanos != null) {
            runtime.transcodeAdmissionMetrics.record(MediaTranscodeAdmissionMetrics.Stage.GATEWAY_QUEUE, gatewayQueueNanos);
        }
        MediaCanonicalJobSubmitRequest.TranscodeRequest request;
        try {
            request = MediaCanonicalJobSubmitRequest.parseTranscode(body);
        } catch (Exception invalidBody) {
            throw new IllegalArgumentException("Canonical transcode request body is invalid", invalidBody);
        }
        if (principal == null || !tenantId.equals(principal.tenantId())) {
            throw new SecurityException("Canonical job tenant does not match authenticated tenant");
        }

        var sourceReference = request.inputs().source();
        // The immutable workspace attribution is owner-scoped. Resolve current membership first;
        // the runtime then reads and validates the exact live source before admission.
        String sourceWorkspace = runtime.transcodeAdmissionMetrics.measure(
                MediaTranscodeAdmissionMetrics.Stage.SOURCE_WORKSPACE, () -> runtime.artifactWorkspaceId(
                        tenantId, principal.principalId(), sourceReference.artifactId(), sourceReference.versionId())
                .orElseGet(() -> {
                    // Preserve the existing missing-source response on the failure path only.
                    if (runtime.artifact(tenantId, principal.principalId(), sourceReference).isEmpty()) {
                        throw new IllegalArgumentException("Canonical transcode source artifact version is unavailable");
                    }
                    throw new WorkspaceProducerAuthorityUnavailableException();
                }));
        long authorityStarted = System.nanoTime();
        String workspaceId = runtime.transcodeAdmissionMetrics.measure(
                MediaTranscodeAdmissionMetrics.Stage.WORKSPACE_AUTHORITY,
                () -> resolveCurrentWorkspaceProducerAuthority(
                        exchange, sourceWorkspace, MediaSharedWorkspaceMembership.SUBMIT_JOB_SCOPE, null, true).workspaceId());
        double authorityMs = (System.nanoTime() - authorityStarted) / 1_000_000.0;
        MediaSecurityFilter.VerifiedOidcBearer userBearer = MediaSecurityFilter.verifiedOidcBearer(exchange);
        Map<String, Object> response = runtime.submitCanonicalTranscodeJob(
                request, principal, workspaceId, userBearer == null ? null : userBearer.token());
        validateCanonicalTranscodeAdmissionResponse(request, response);

        String outcome = (String) response.get("outcome");
        int status = switch (outcome) {
            case "REQUEST_ACKNOWLEDGED" -> 202;
            case "UNKNOWN_OUTCOME" -> 503;
            case "REJECTED" -> 422;
            default -> throw new IllegalStateException("Canonical transcode submit returned an unsupported outcome");
        };
        if ("REQUEST_ACKNOWLEDGED".equals(outcome)) {
            Map<?, ?> receipt = (Map<?, ?>) response.get("durableAdmissionReceipt");
            String jobId = (String) receipt.get("jobId");
            operationStatusHeaders(exchange, "/api/v2/jobs/" + jobId);
        }
        double handlerMs = (System.nanoTime() - handlerStarted) / 1_000_000.0;
        String timing = String.format(java.util.Locale.ROOT,
                "media-handler;dur=%.3f, workspace-authority;dur=%.3f", handlerMs, authorityMs);
        if (gatewayQueueNanos != null) {
            timing += String.format(java.util.Locale.ROOT, ", gateway-dispatch;dur=%.3f", gatewayQueueNanos / 1_000_000.0);
        }
        exchange.getResponseHeaders().set("Server-Timing", timing);
        json(exchange, status, response);
    }

    static void validateCanonicalTranscodeAdmissionResponse(
            MediaCanonicalJobSubmitRequest.TranscodeRequest request,
            Map<String, Object> response) {
        if (request == null || response == null) {
            throw invalidCanonicalTranscodeResponse("request or response is missing");
        }
        requireTranscodeResponseConstant(response, "operationRef",
                com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot.OPERATION_REF);
        requireTranscodeResponseInteger(response, "operationVersion",
                com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot.OPERATION_VERSION);
        requireTranscodeResponseEqual(response.get("requestId"), request.requestId(), "requestId");

        Object outcomeValue = response.get("outcome");
        if (!(outcomeValue instanceof String outcome)) {
            throw invalidCanonicalTranscodeResponse("outcome is missing");
        }
        switch (outcome) {
            case "REQUEST_ACKNOWLEDGED" -> {
                requireTranscodeResponseKeys(response, Set.of("outcome", "operationRef", "operationVersion",
                        "requestId", "observedAt", "durableAdmissionReceipt"), "acknowledgment");
                requireTranscodeResponseTimestamp(response.get("observedAt"), "observedAt");
                Map<?, ?> receipt = transcodeResponseObject(
                        response.get("durableAdmissionReceipt"), "durableAdmissionReceipt");
                requireTranscodeResponseKeys(receipt, Set.of(
                        "jobId", "requestFingerprint", "snapshotSchemaVersion", "attemptNumber"),
                        "durableAdmissionReceipt");
                transcodeResponseText(receipt.get("jobId"), "durableAdmissionReceipt.jobId",
                        OPAQUE_ARTIFACT_ID, 128);
                transcodeResponseText(receipt.get("requestFingerprint"),
                        "durableAdmissionReceipt.requestFingerprint", CANONICAL_SHA256, 71);
                requireTranscodeResponseConstant(receipt, "snapshotSchemaVersion",
                        com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot.SCHEMA_VERSION);
                requireTranscodeResponseInteger(receipt, "attemptNumber", 1);
            }
            case "REJECTED", "UNKNOWN_OUTCOME" -> {
                requireTranscodeResponseKeys(response, Set.of(
                        "outcome", "operationRef", "operationVersion", "requestId", "error"), "error result");
                Map<?, ?> error = transcodeResponseObject(response.get("error"), "error");
                requireTranscodeResponseKeys(error, Set.of("code", "message"), "error");
                String code = transcodeResponseText(error.get("code"), "error.code",
                        CANONICAL_ERROR_CODE, 64);
                if ("UNKNOWN_OUTCOME".equals(outcome) != "UNKNOWN_OUTCOME".equals(code)) {
                    throw invalidCanonicalTranscodeResponse("error.code does not match outcome");
                }
                transcodeResponseText(error.get("message"), "error.message", null, 512);
            }
            default -> throw invalidCanonicalTranscodeResponse("outcome is unsupported");
        }
    }

    private static void requireTranscodeResponseKeys(Map<?, ?> value, Set<String> expected, String field) {
        if (!expected.equals(value.keySet())) {
            throw invalidCanonicalTranscodeResponse(field + " fields do not match the closed transcode response schema");
        }
    }

    private static Map<?, ?> transcodeResponseObject(Object value, String field) {
        if (!(value instanceof Map<?, ?> object)) {
            throw invalidCanonicalTranscodeResponse(field + " must be an object");
        }
        return object;
    }

    private static void requireTranscodeResponseConstant(Map<?, ?> value, String field, String expected) {
        requireTranscodeResponseEqual(value.get(field), expected, field);
    }

    private static void requireTranscodeResponseInteger(Map<?, ?> value, String field, long expected) {
        Object actual = value.get(field);
        if (!(actual instanceof Number number) || !Long.toString(expected).equals(number.toString())) {
            throw invalidCanonicalTranscodeResponse(field + " must equal " + expected);
        }
    }

    private static void requireTranscodeResponseEqual(Object actual, Object expected, String field) {
        if (!expected.equals(actual)) {
            throw invalidCanonicalTranscodeResponse(field + " does not join to the submitted request");
        }
    }

    private static String transcodeResponseText(Object value, String field, Pattern pattern, int maximumLength) {
        if (!(value instanceof String text) || text.isEmpty() || text.length() > maximumLength
                || !text.equals(text.trim()) || text.codePoints().anyMatch(Character::isISOControl)
                || (pattern != null && !pattern.matcher(text).matches())) {
            throw invalidCanonicalTranscodeResponse(field + " is invalid");
        }
        return text;
    }

    private static void requireTranscodeResponseTimestamp(Object value, String field) {
        if (!(value instanceof String timestamp)) {
            throw invalidCanonicalTranscodeResponse(field + " must be a date-time");
        }
        try {
            java.time.OffsetDateTime.parse(timestamp);
        } catch (java.time.DateTimeException invalid) {
            throw invalidCanonicalTranscodeResponse(field + " must be a date-time");
        }
    }

    private static IllegalStateException invalidCanonicalTranscodeResponse(String detail) {
        return new IllegalStateException("Canonical transcode admission response is invalid: " + detail);
    }

    /**
     * Checks the PDP-1 submit-render ACK joins before the handler exposes HTTP 202. Runtime admission is
     * currently disabled; this guard keeps a future ACK path fail-closed until it can prove the complete
     * request/receipt identity contract.
     */
    static void validateCanonicalRenderAdmissionAcknowledgment(
            MediaCanonicalJobSubmitRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal principal,
            Map<String, Object> response) {
        if (request == null || principal == null || response == null) {
            throw invalidCanonicalRenderAcknowledgment("request identity is missing");
        }
        requireExactAcknowledgmentKeys(response, Set.of(
                "operationRef", "operationVersion", "outcome", "requestId", "requestFingerprint",
                "logicalJobId", "canonicalStatus", "sourceSnapshotDigest", "renderProfileRef",
                "renderProfileVersionRef", "durableAdmissionReceipt"), "admission result");
        requireAcknowledgmentConstant(response, "operationRef", "media.operation.action.submit-render");
        requireAcknowledgmentInteger(response, "operationVersion", 1);
        requireAcknowledgmentConstant(response, "outcome", "REQUEST_ACKNOWLEDGED");
        requireAcknowledgmentConstant(response, "canonicalStatus", "QUEUED");

        Map<String, Object> canonicalRequest = request.canonicalRequest();
        Map<String, Object> directFields = request.directRequestFields();
        Map<?, ?> profile = acknowledgmentObject(canonicalRequest.get("profile"), "submitted profile");
        Map<?, ?> sourceSnapshot = acknowledgmentObject(directFields.get("sourceSnapshot"), "submitted source snapshot");
        String requestId = request.requestId();
        String expectedSourceDigest = acknowledgmentText(
                sourceSnapshot.get("snapshotDigest"), "submitted source snapshot digest", CANONICAL_SHA256, 71);
        String expectedProfileRef = acknowledgmentText(
                profile.get("profileRef"), "submitted render profile reference", null, 384);
        String expectedProfileVersionRef = acknowledgmentText(
                profile.get("profileVersionRef"), "submitted render profile version reference", null, 384);
        requireAcknowledgmentEqual(
                directFields.get("renderProfileRef"), expectedProfileRef, "submitted renderProfileRef");

        requireAcknowledgmentEqual(response.get("requestId"), requestId, "requestId");
        requireAcknowledgmentEqual(response.get("sourceSnapshotDigest"), expectedSourceDigest, "sourceSnapshotDigest");
        requireAcknowledgmentEqual(response.get("renderProfileRef"), expectedProfileRef, "renderProfileRef");
        requireAcknowledgmentEqual(response.get("renderProfileVersionRef"), expectedProfileVersionRef,
                "renderProfileVersionRef");

        String expectedFingerprint = MediaRuntime.canonicalRenderSubmissionFingerprint(
                canonicalRequest, directFields, principal);
        String requestFingerprint = acknowledgmentText(
                response.get("requestFingerprint"), "requestFingerprint", CANONICAL_SHA256, 71);
        if (!expectedFingerprint.equals(requestFingerprint)) {
            throw invalidCanonicalRenderAcknowledgment("requestFingerprint does not match the submitted request");
        }

        Map<?, ?> receipt = acknowledgmentObject(response.get("durableAdmissionReceipt"), "durable admission receipt");
        requireExactAcknowledgmentKeys(receipt, Set.of(
                "outcome", "operationRef", "operationVersion", "requestId", "requestFingerprint", "jobId",
                "canonicalStatus", "observationLocation", "replayDisposition", "acceptedAt"),
                "durable admission receipt");
        requireAcknowledgmentConstant(receipt, "outcome", "REQUEST_ACKNOWLEDGED");
        requireAcknowledgmentConstant(receipt, "operationRef", "media.operation.job.submit.v1");
        requireAcknowledgmentInteger(receipt, "operationVersion", 1);
        requireAcknowledgmentEqual(receipt.get("requestId"), requestId, "receipt.requestId");
        requireAcknowledgmentEqual(receipt.get("requestFingerprint"), expectedFingerprint,
                "receipt.requestFingerprint");
        requireAcknowledgmentConstant(receipt, "canonicalStatus", "QUEUED");
        requireAcknowledgmentTimestamp(receipt.get("acceptedAt"), "receipt.acceptedAt");
        if (!(receipt.get("replayDisposition") instanceof String replayDisposition)
                || !Set.of("NEW_LOGICAL_REQUEST", "SAME_REQUEST_REPLAY").contains(replayDisposition)) {
            throw invalidCanonicalRenderAcknowledgment("receipt.replayDisposition is invalid");
        }

        String jobId = acknowledgmentText(receipt.get("jobId"), "receipt.jobId",
                OPAQUE_ARTIFACT_ID, 128);
        requireAcknowledgmentEqual(response.get("logicalJobId"), jobId, "logicalJobId");
        Map<?, ?> observation = acknowledgmentObject(receipt.get("observationLocation"), "receipt observation location");
        requireExactAcknowledgmentKeys(observation, Set.of("operationRef", "jobId", "observedAt"),
                "receipt observation location");
        requireAcknowledgmentConstant(observation, "operationRef", "media.operation-slice.inspect-job");
        requireAcknowledgmentEqual(observation.get("jobId"), jobId, "receipt observation jobId");
        requireAcknowledgmentTimestamp(observation.get("observedAt"), "receipt observation observedAt");
    }

    /** Validates each exact source-defined submit-render result before HTTP status mapping or disclosure. */
    static void validateCanonicalRenderSubmitResponse(
            MediaCanonicalJobSubmitRequest request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal principal,
            Map<String, Object> response) {
        if (request == null || principal == null || response == null) {
            throw invalidCanonicalRenderAcknowledgment("request identity or response is missing");
        }
        Object outcome = response.get("outcome");
        if ("REQUEST_ACKNOWLEDGED".equals(outcome)) {
            validateCanonicalRenderAdmissionAcknowledgment(request, principal, response);
            return;
        }

        String expectedFingerprint = MediaRuntime.canonicalRenderSubmissionFingerprint(
                request.canonicalRequest(), request.directRequestFields(), principal);
        requireAcknowledgmentConstant(response, "operationRef", "media.operation.job.submit.v1");
        requireAcknowledgmentInteger(response, "operationVersion", 1);
        requireAcknowledgmentEqual(response.get("requestId"), request.requestId(), "requestId");
        requireAcknowledgmentEqual(response.get("requestFingerprint"), expectedFingerprint, "requestFingerprint");
        requireAcknowledgmentTimestamp(response.get("observedAt"), "observedAt");

        if ("REJECTED".equals(outcome)) {
            requireExactAcknowledgmentKeys(response, Set.of(
                    "outcome", "operationRef", "operationVersion", "requestId", "requestFingerprint",
                    "observedAt", "error"), "rejected submit result");
            Map<?, ?> error = acknowledgmentObject(response.get("error"), "error");
            if (!Set.of(Set.of("code"), Set.of("code", "message")).contains(error.keySet())) {
                throw invalidCanonicalRenderAcknowledgment("error fields do not match the closed result schema");
            }
            acknowledgmentText(error.get("code"), "error.code", null, 128);
            if (error.containsKey("message")) {
                acknowledgmentText(error.get("message"), "error.message", null, 512);
            }
            return;
        }
        if ("UNKNOWN_OUTCOME".equals(outcome)) {
            requireExactAcknowledgmentKeys(response, Set.of(
                    "outcome", "operationRef", "operationVersion", "requestId", "requestFingerprint",
                    "observedAt", "uncertaintyReason"), "unknown submit result");
            acknowledgmentText(response.get("uncertaintyReason"), "uncertaintyReason", null, 256);
            return;
        }
        throw invalidCanonicalRenderAcknowledgment("outcome is unsupported");
    }

    private static void requireExactAcknowledgmentKeys(Map<?, ?> value, Set<String> expected, String field) {
        if (!expected.equals(value.keySet())) {
            throw invalidCanonicalRenderAcknowledgment(field + " fields do not match the closed PDP-1 schema");
        }
    }

    private static Map<?, ?> acknowledgmentObject(Object value, String field) {
        if (!(value instanceof Map<?, ?> object)) {
            throw invalidCanonicalRenderAcknowledgment(field + " must be an object");
        }
        return object;
    }

    private static void requireAcknowledgmentConstant(Map<?, ?> value, String field, String expected) {
        requireAcknowledgmentEqual(value.get(field), expected, field);
    }

    private static void requireAcknowledgmentInteger(Map<?, ?> value, String field, int expected) {
        Object actual = value.get(field);
        if (!(actual instanceof Number number) || !Integer.toString(expected).equals(number.toString())) {
            throw invalidCanonicalRenderAcknowledgment(field + " must equal " + expected);
        }
    }

    private static void requireAcknowledgmentEqual(Object actual, Object expected, String field) {
        if (!expected.equals(actual)) {
            throw invalidCanonicalRenderAcknowledgment(field + " does not join to the submitted request");
        }
    }

    private static String acknowledgmentText(Object value, String field, Pattern pattern, int maximumLength) {
        if (!(value instanceof String text) || text.isEmpty() || text.length() > maximumLength
                || !text.equals(text.trim()) || (pattern != null && !pattern.matcher(text).matches())) {
            throw invalidCanonicalRenderAcknowledgment(field + " is invalid");
        }
        return text;
    }

    private static void requireAcknowledgmentTimestamp(Object value, String field) {
        if (!(value instanceof String timestamp)) {
            throw invalidCanonicalRenderAcknowledgment(field + " must be a date-time");
        }
        try {
            java.time.OffsetDateTime.parse(timestamp);
        } catch (java.time.DateTimeException invalid) {
            throw invalidCanonicalRenderAcknowledgment(field + " must be a date-time");
        }
    }

    private static IllegalStateException invalidCanonicalRenderAcknowledgment(String detail) {
        return new IllegalStateException("Canonical render admission acknowledgment is invalid: " + detail);
    }

    private void listJobs(HttpExchange exchange, String tenantId, String principalId) throws IOException {
        var observation = runtime.jobListSnapshot(tenantId, principalId, jobListLimit(exchange));
        if (!observation.observed()) {
            error(exchange, 503, "UNKNOWN_OBSERVATION", "Media job-list snapshot could not be established");
            return;
        }
        var jobs = observation.jobs().stream().map(runtime::projectJobListView).toList();
        json(exchange, 200, Map.of(
                "jobs", jobs,
                "observedAt", observation.observedAt(),
                "readVersion", observation.readVersion()));
    }

    private void job(HttpExchange exchange, String tenantId, String principalId, String jobId) throws IOException {
        String requestId = reconciliationRequestId(exchange);
        ProcessingJob job = runtime.job(tenantId, principalId, jobId).orElse(null);
        if (job == null || !matchesRequestIdentity(job, requestId)) {
            error(exchange, 404, "JOB_NOT_FOUND", "Media job not found"); return;
        }
        json(exchange, 200, runtime.projectJobView(job));
    }

    private void canonicalJob(
            HttpExchange exchange,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String jobId) throws IOException {
        rejectQuery(exchange);
        final ProcessingJob job;
        try {
            job = runtime.job(authenticated.tenantId(), authenticated.principalId(), jobId).orElse(null);
        } catch (RuntimeException unavailable) {
            json(exchange, 200, inspectJobUnavailable(authenticated, Instant.now()));
            return;
        }
        if (job == null || !authenticated.tenantId().equals(job.tenantId())
                || !authenticated.principalId().equals(job.principalId())) {
            json(exchange, 404, inspectJobNotFound(authenticated, Instant.now()));
            return;
        }

        Optional<RecorderRenderResult> publishedRenderResult = Optional.empty();
        Optional<J18MultitrackRenderResult> publishedJ18RenderResult = Optional.empty();
        Optional<Map<String, Object>> devJ13RigResult = Optional.empty();
        boolean j18RenderJob = false;
        Instant observedAt = Instant.now();
        boolean completedRender = job.jobType() == JobType.RENDER
                && job.status() == com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus.COMPLETED;
        if (completedRender && job.result().containsKey("recorderRenderResult")
                && job.result().containsKey("j18MultitrackRenderResult")) {
            json(exchange, 200, inspectJobUnavailable(authenticated, observedAt));
            return;
        }
        if (completedRender && com.ghatana.media.runtime.MediaRuntimeContracts.CreativeOperationSubmissionSnapshot
                .SPATIAL_EXPORT_OPERATION_REF.equals(job.canonicalTargetOperationRef())) {
            devJ13RigResult = runtime.verifiedDevJ13RigOperationResult(job);
            if (devJ13RigResult.isEmpty()) {
                json(exchange, 200, inspectJobUnavailable(authenticated, observedAt));
                return;
            }
        } else if (completedRender) {
            MediaRuntime.J18MultitrackRenderReadback j18Readback =
                    runtime.readJ18MultitrackRenderResult(jobId, authenticated);
            observedAt = j18Readback.observedAt();
            if (j18Readback.disposition() == MediaRuntime.J18MultitrackRenderReadbackDisposition.UNKNOWN) {
                json(exchange, 200, inspectJobUnavailable(authenticated, observedAt));
                return;
            }
            if (j18Readback.disposition() == MediaRuntime.J18MultitrackRenderReadbackDisposition.NOT_APPLICABLE) {
                MediaRuntime.RecorderRenderReadback readback = runtime.readRecorderRenderResult(jobId, authenticated);
                observedAt = readback.observedAt();
                if (readback.disposition() == MediaRuntime.RecorderRenderReadbackDisposition.UNKNOWN) {
                    json(exchange, 200, inspectJobUnavailable(authenticated, observedAt));
                    return;
                }
                if (!recorderReadbackMatchesProjectedJob(job, readback.currentJob())) {
                    json(exchange, 200, inspectJobUnavailable(authenticated, observedAt));
                    return;
                }
                if (readback.disposition() == MediaRuntime.RecorderRenderReadbackDisposition.PUBLISHED) {
                    publishedRenderResult = readback.result();
                    if (publishedRenderResult.isEmpty()
                            || !publishedResultMatchesProjectedJob(job, publishedRenderResult.get())) {
                        json(exchange, 200, inspectJobUnavailable(authenticated, readback.observedAt()));
                        return;
                    }
                }
            } else {
                j18RenderJob = true;
                if (!renderReadbackMatchesProjectedJob(job, j18Readback.currentJob())) {
                    json(exchange, 200, inspectJobUnavailable(authenticated, observedAt));
                    return;
                }
                if (j18Readback.disposition() == MediaRuntime.J18MultitrackRenderReadbackDisposition.PUBLISHED) {
                    publishedJ18RenderResult = j18Readback.result();
                    if (publishedJ18RenderResult.isEmpty()
                            || !publishedJ18ResultMatchesProjectedJob(job, publishedJ18RenderResult.get())) {
                        json(exchange, 200, inspectJobUnavailable(authenticated, j18Readback.observedAt()));
                        return;
                    }
                }
            }
        }

        final Map<String, Object> response;
        try {
            Map<String, Object> jobProjection = inspectJobProjection(
                    job, publishedRenderResult, publishedJ18RenderResult, j18RenderJob, devJ13RigResult);
            Map<String, Object> statusMapping = inspectJobStatusMapping(
                    job, publishedRenderResult.isPresent(), publishedJ18RenderResult.isPresent(),
                    devJ13RigResult.isPresent());
            response = inspectJobObserved(authenticated, job, jobProjection, statusMapping, observedAt);
        } catch (RuntimeException invalidOrUnavailableProjection) {
            json(exchange, 200, inspectJobUnavailable(authenticated, Instant.now()));
            return;
        }
        json(exchange, 200, response);
    }

    private Map<String, Object> inspectJobProjection(
            ProcessingJob job, java.util.Optional<RecorderRenderResult> publishedRenderResult,
            java.util.Optional<J18MultitrackRenderResult> publishedJ18RenderResult,
            boolean j18RenderJob,
            java.util.Optional<Map<String, Object>> devJ13RigResult) throws IOException {
        Map<String, Object> projection = new java.util.LinkedHashMap<>();
        projection.put("jobId", job.jobId());
        projection.put("requestId", job.requestId());
        projection.put("tenantId", job.tenantId());
        projection.put("principalId", job.principalId());
        projection.put("artifactId", job.artifactId());
        projection.put("jobType", job.jobType().name());
        projection.put("providerId", job.providerId().isBlank() ? null : job.providerId());
        projection.put("status", job.status().name());
        projection.put("createdAt", canonicalReadDateTime(job.createdAt()));
        projection.put("startedAt", job.startedAt() == null ? null : canonicalReadDateTime(job.startedAt()));
        projection.put("completedAt", job.completedAt() == null ? null : canonicalReadDateTime(job.completedAt()));
        projection.put("result", inspectJobResult(job, publishedRenderResult, publishedJ18RenderResult,
                j18RenderJob, devJ13RigResult));
        projection.put("failureCode", job.failureCode().isBlank() ? null : job.failureCode());
        projection.put("version", job.version());
        projection.put("requestFingerprint", canonicalRequestFingerprint(job.requestFingerprint()));
        return projection;
    }

    private Map<String, Object> inspectJobResult(
            ProcessingJob job, java.util.Optional<RecorderRenderResult> publishedRenderResult,
            java.util.Optional<J18MultitrackRenderResult> publishedJ18RenderResult,
            boolean j18RenderJob,
            java.util.Optional<Map<String, Object>> devJ13RigResult) throws IOException {
        if (job.jobType() == JobType.RENDER) {
            if (devJ13RigResult.isPresent()) {
                return Map.of("disposition", "DEV_ONLY_RESULT_OBSERVED",
                        "outputVersionRefs", job.result().get("outputVersionRefs"),
                        "j13RigRenderResult", devJ13RigResult.get());
            }
            if (publishedJ18RenderResult.isPresent()) {
                J18MultitrackRenderResult result = publishedJ18RenderResult.get();
                String outputRef = new MediaArtifactVersionReference(
                        result.artifactVersionRef().artifactId(), result.artifactVersionRef().versionId()).canonicalRef();
                return Map.of("outputVersionRefs", List.of(outputRef),
                        "j18MultitrackRenderResult", result.toJsonValue());
            }
            if (publishedRenderResult.isEmpty()) {
                if (job.result().isEmpty() && !j18RenderJob) return Map.of("disposition", "RESULT_NOT_PRESENT");
                return Map.of(
                        "disposition", "RENDER_RESULT_WITHHELD",
                        "reason", "PUBLISHED_FINALITY_NOT_ESTABLISHED");
            }
            RecorderRenderResult result = publishedRenderResult.get();
            Map<String, Object> resultProjection = result.toPdpV2JsonValue();
            String outputRef = new MediaArtifactVersionReference(
                    result.artifactVersionRef().artifactId(), result.artifactVersionRef().versionId()).canonicalRef();
            return Map.of("outputVersionRefs", List.of(outputRef), "recorderRenderResult", resultProjection);
        }

        Map<String, Object> exactTranscodeResult = exactCompletedTranscodeResult(job);
        if (exactTranscodeResult != null) return exactTranscodeResult;

        Object raw = MediaJobView.externalResult(job);
        if (raw instanceof Map<?, ?> map
                && ("UNVALIDATED_LEGACY_RESULT".equals(map.get("disposition"))
                    || "TARGET_SCHEMA_VALIDATED".equals(map.get("disposition")))) {
            return mapper.convertValue(raw, new TypeReference<>() { });
        }
        return Map.of("disposition", "UNVALIDATED_LEGACY_RESULT",
                "rawJsonText", MediaJobRequestFingerprint.canonicalJson(raw));
    }

    private static Map<String, Object> exactCompletedTranscodeResult(ProcessingJob job) {
        if (job.jobType() != JobType.TRANSCODE || job.status() != JobStatus.COMPLETED
                || !MediaTranscodeSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())) {
            return null;
        }
        Map<String, Object> result = job.result();
        if (!result.keySet().equals(Set.of("outputVersionRefs", "transcodeResult"))) return null;
        Object rawRefs = result.get("outputVersionRefs");
        if (!(rawRefs instanceof List<?> refs) || refs.size() != 1 || !(refs.getFirst() instanceof String outputRef)) {
            return null;
        }
        try {
            MediaArtifactVersionReference.parse(outputRef);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
        if (!(result.get("transcodeResult") instanceof Map<?, ?> transcode)
                || !transcode.keySet().equals(Set.of("operationRef", "artifactType", "result"))
                || !"media.deliver.transcode".equals(transcode.get("operationRef"))
                || !"DELIVERY_PACKAGE".equals(transcode.get("artifactType"))
                || !(transcode.get("result") instanceof Map<?, ?> delivery)
                || !delivery.keySet().equals(Set.of("kind", "artifactVersionRef"))
                || !"DELIVERY_PACKAGE".equals(delivery.get("kind"))
                || !outputRef.equals(delivery.get("artifactVersionRef"))) {
            return null;
        }
        return Map.of("outputVersionRefs", List.of(outputRef), "transcodeResult", Map.of(
                "operationRef", "media.deliver.transcode", "artifactType", "DELIVERY_PACKAGE",
                "result", Map.of("kind", "DELIVERY_PACKAGE", "artifactVersionRef", outputRef)));
    }

    private Map<String, Object> inspectJobStatusMapping(
            ProcessingJob job, boolean publishedRecorder, boolean publishedJ18, boolean devJ13Observed) {
        String status = job.status().name();
        String finality;
        String disposition;
        String reason;
        String canonicalStateRef = null;
        switch (job.status()) {
            case ACCEPTED -> {
                finality = "NOT_TERMINAL";
                disposition = "NOT_MAPPED_RUNTIME_ONLY";
                reason = "OpenAPI and runtime contracts state ACCEPTED does not establish durable queueing; PDP-1 QUEUED requires durable registration and no executing attempt.";
            }
            case RUNNING -> {
                finality = "EFFECT_MAY_BE_ACTIVE";
                disposition = "NOT_MAPPED_RUNTIME_ONLY";
                reason = "The stored status has no fenced current attempt or admitted-stage evidence; PDP-1 RUNNING requires a current fenced attempt executing an admitted stage.";
            }
            case OUTCOME_UNKNOWN -> {
                finality = "OUTCOME_UNKNOWN";
                disposition = "EXACT_CANONICAL_STATE";
                canonicalStateRef = ".product-experience/pdp-1-domain-data/states.yaml#stateMachines/media-job/stateDefinitions/OUTCOME_UNKNOWN";
                reason = "Both source and PDP-1 explicitly preserve uncertainty that an external effect may have occurred without a known result; this does not establish completion, failure, replay safety, or provider reconciliation.";
            }
            case COMPLETED -> {
                if (devJ13Observed) {
                    finality = "DEV_ONLY_RESULT_OBSERVED";
                    disposition = "NOT_MAPPED_RUNTIME_ONLY";
                    reason = "The exact J13 rig output identities and stored bytes were verified for a DEV_ONLY job; this does not establish owner admission, P1 completion, or qualification.";
                } else if (publishedRecorder || publishedJ18) {
                    finality = "PUBLISHED";
                    disposition = "EXACT_CANONICAL_STATE";
                    canonicalStateRef = ".product-experience/pdp-1-domain-data/states.yaml#stateMachines/media-job/stateDefinitions/COMPLETED";
                    reason = publishedJ18
                            ? "RENDER completion is canonical only when the typed J18 result is joined to the exact request, job revision, successful attempt fence, immutable project revision, timeline, source and plan/profile versions, required output slot, registered artifact digest, decode/probe evidence, current per-source rights decisions, and result authority."
                            : "RENDER completion is canonical only when the typed recorder result is joined to the exact request, job revision, successful attempt fence, immutable source and plan/profile versions, required output slot, registered artifact digest, decode/probe evidence, current per-source rights decisions, and result authority.";
                } else {
                    finality = "OUTPUT_REGISTRATION_UNVERIFIED";
                    disposition = "NOT_MAPPED_RUNTIME_ONLY";
                    reason = "The stored response does not establish verified outputs are registered and satisfy the accepted result contract required by PDP-1 COMPLETED.";
                }
            }
            case FAILED -> {
                finality = "CONTINUATION_FINALITY_UNVERIFIED";
                disposition = "NOT_MAPPED_RUNTIME_ONLY";
                reason = "The stored response does not establish that no eligible continuation remains or that failure truth is persisted as required by PDP-1 FAILED.";
            }
            case CANCELLED -> {
                finality = "CANCELLATION_EFFECTS_UNFENCED";
                disposition = "NOT_MAPPED_RUNTIME_ONLY";
                reason = "The stored response does not establish cancellation finality for every effect that could still mutate the job, as required by PDP-1 CANCELLED.";
            }
            default -> throw new IllegalStateException("Unsupported inspect-job status " + job.status());
        }
        Map<String, Object> mapping = new java.util.LinkedHashMap<>();
        mapping.put("sourceStatus", status);
        mapping.put("disposition", disposition);
        if (canonicalStateRef != null) mapping.put("canonicalStateRef", canonicalStateRef);
        mapping.put("reason", reason);
        return Map.of("effectFinality", finality, "canonicalStateMapping", Map.copyOf(mapping));
    }

    private Map<String, Object> inspectJobObserved(
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            ProcessingJob job,
            Map<String, Object> jobProjection,
            Map<String, Object> statusMapping,
            Instant observedAt) {
        Map<String, Object> readObservation = new java.util.LinkedHashMap<>();
        readObservation.put("tenantId", authenticated.tenantId());
        readObservation.put("principalId", authenticated.principalId());
        readObservation.put("readVersion", job.version());
        readObservation.put("observedAt", canonicalReadDateTime(observedAt));
        readObservation.put("readAuthorityRef", INSPECT_JOB_READ_AUTHORITY_REF);
        readObservation.putAll(statusMapping);

        Map<String, Object> response = new java.util.LinkedHashMap<>();
        response.put("outcome", "OBSERVED");
        response.put("operationRef", INSPECT_JOB_OPERATION);
        response.put("operationVersion", 1);
        response.put("tenantId", authenticated.tenantId());
        response.put("principalId", authenticated.principalId());
        response.put("job", jobProjection);
        response.put("readObservation", readObservation);
        String resultDigest = "sha256:" + sha256Hex(
                MediaJobRequestFingerprint.canonicalJson(response).getBytes(StandardCharsets.UTF_8));
        readObservation.put("resultDigest", resultDigest);
        return response;
    }

    private static Map<String, Object> inspectJobNotFound(
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated, Instant observedAt) {
        return Map.of(
                "outcome", "NOT_FOUND_IN_CALLER_SCOPE",
                "operationRef", INSPECT_JOB_OPERATION,
                "operationVersion", 1,
                "tenantId", authenticated.tenantId(),
                "principalId", authenticated.principalId(),
                "observationDisposition", "ABSENT_OR_INACCESSIBLE_IN_CALLER_SCOPE",
                "observedAt", canonicalReadDateTime(observedAt),
                "effectFinality", "NOT_PROVEN_FROM_ABSENCE",
                "errorCode", "JOB_NOT_FOUND");
    }

    private static Map<String, Object> inspectJobUnavailable(
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated, Instant observedAt) {
        return Map.of(
                "outcome", "OBSERVATION_UNAVAILABLE",
                "operationRef", INSPECT_JOB_OPERATION,
                "operationVersion", 1,
                "tenantId", authenticated.tenantId(),
                "principalId", authenticated.principalId(),
                "observationDisposition", "READ_UNAVAILABLE",
                "observedAt", canonicalReadDateTime(observedAt),
                "effectFinality", "UNKNOWN",
                "retryDisposition", "BOUNDED_REOBSERVATION_ONLY");
    }

    private static String canonicalReadDateTime(Instant value) {
        return CANONICAL_READ_OBSERVED_AT.format(value.truncatedTo(ChronoUnit.MILLIS));
    }

    private static String canonicalRequestFingerprint(String fingerprint) {
        if (fingerprint == null || fingerprint.isBlank()) {
            throw new IllegalStateException("inspect-job cannot project a job without its request fingerprint");
        }
        if (fingerprint.matches("[a-f0-9]{64}")) return "sha256:" + fingerprint;
        if (CANONICAL_SHA256.matcher(fingerprint).matches()) return fingerprint;
        throw new IllegalStateException("inspect-job request fingerprint is not canonical SHA-256");
    }

    private static boolean publishedResultMatchesProjectedJob(ProcessingJob job, RecorderRenderResult result) {
        try {
            String fingerprint = canonicalRequestFingerprint(job.requestFingerprint());
            return job.jobType() == JobType.RENDER
                    && job.status() == com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus.COMPLETED
                    && job.tenantId().equals(result.jobRevisionRef().tenantId())
                    && job.jobId().equals(result.jobRevisionRef().jobId())
                    && job.jobId().equals(result.logicalJobId())
                    && job.version() == result.jobRevisionRef().revision()
                    && job.requestId().equals(result.requestId())
                    && fingerprint.equals("sha256:" + result.requestFingerprint());
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static boolean publishedJ18ResultMatchesProjectedJob(ProcessingJob job, J18MultitrackRenderResult result) {
        try {
            String fingerprint = canonicalRequestFingerprint(job.requestFingerprint());
            return job.jobType() == JobType.RENDER
                    && job.status() == com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus.COMPLETED
                    && job.tenantId().equals(result.jobRevisionRef().tenantId())
                    && job.jobId().equals(result.jobRevisionRef().jobId())
                    && job.jobId().equals(result.logicalJobId())
                    && job.version() == result.jobRevisionRef().revision()
                    && job.requestId().equals(result.requestId())
                    && fingerprint.equals("sha256:" + result.requestFingerprint());
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static boolean renderReadbackMatchesProjectedJob(
            ProcessingJob projectedJob, Optional<ProcessingJob> currentJob) {
        if (currentJob == null || currentJob.isEmpty()) return false;
        ProcessingJob current = currentJob.get();
        try {
            return projectedJob.jobType() == JobType.RENDER
                    && projectedJob.status() == com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus.COMPLETED
                    && current.jobType() == JobType.RENDER
                    && current.status() == com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus.COMPLETED
                    && current.completedAt() != null
                    && projectedJob.tenantId().equals(current.tenantId())
                    && projectedJob.principalId().equals(current.principalId())
                    && projectedJob.jobId().equals(current.jobId())
                    && projectedJob.version() == current.version()
                    && projectedJob.requestId().equals(current.requestId())
                    && canonicalRequestFingerprint(projectedJob.requestFingerprint())
                            .equals(canonicalRequestFingerprint(current.requestFingerprint()));
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static boolean recorderReadbackMatchesProjectedJob(
            ProcessingJob projectedJob, Optional<ProcessingJob> currentJob) {
        if (currentJob == null || currentJob.isEmpty()) return false;
        ProcessingJob current = currentJob.get();
        try {
            return projectedJob.jobType() == JobType.RENDER
                    && projectedJob.status() == com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus.COMPLETED
                    && current.jobType() == JobType.RENDER
                    && current.status() == com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus.COMPLETED
                    && current.completedAt() != null
                    && projectedJob.tenantId().equals(current.tenantId())
                    && projectedJob.principalId().equals(current.principalId())
                    && projectedJob.jobId().equals(current.jobId())
                    && projectedJob.version() == current.version()
                    && projectedJob.requestId().equals(current.requestId())
                    && canonicalRequestFingerprint(projectedJob.requestFingerprint())
                            .equals(canonicalRequestFingerprint(current.requestFingerprint()));
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private void cancel(HttpExchange exchange, String tenantId, String principalId, String jobId) throws IOException {
        rejectQuery(exchange);
        Map<String, Object> body = mapper.readValue(
                boundedBody(exchange, runtime.config().maximumBodyBytes()), new TypeReference<>() { });
        if (body == null || body.keySet().stream()
                .anyMatch(key -> !Set.of("requestId", "expectedJobVersion", "reason").contains(key))
                || !body.containsKey("requestId") || !body.containsKey("expectedJobVersion")) {
            throw new IllegalArgumentException("job cancellation request fields do not match its declared shape");
        }
        String requestId = requiredString(body.get("requestId"), "requestId");
        String idempotencyKey = requiredHeader(exchange, "Idempotency-Key");
        if (!requestId.equals(idempotencyKey)) {
            throw new IllegalArgumentException("Idempotency-Key must equal the cancellation requestId");
        }
        Object rawVersion = body.get("expectedJobVersion");
        if (!(rawVersion instanceof Number number)) {
            throw new IllegalArgumentException("expectedJobVersion must be an integer");
        }
        long expectedVersion;
        try {
            expectedVersion = new java.math.BigDecimal(number.toString()).longValueExact();
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException("expectedJobVersion must be a positive 64-bit integer", invalid);
        }
        if (expectedVersion > 9_007_199_254_740_991L) {
            throw new IllegalArgumentException("expectedJobVersion must not exceed 9007199254740991");
        }
        String reason = body.containsKey("reason") ? requiredString(body.get("reason"), "reason") : "USER_REQUEST";
        MediaRuntime.JobCancellationResponse response = runtime.requestJobCancellation(
                tenantId, principalId, jobId, requestId, expectedVersion, reason);
        String statusPath = "/api/v1/jobs/" + jobId;
        exchange.getResponseHeaders().set("Location", statusPath);
        if (response.state() != MediaRuntime.JobCancellationState.ALREADY_TERMINAL) {
            exchange.getResponseHeaders().set("Retry-After", "1");
        }
        json(exchange, response.state() == MediaRuntime.JobCancellationState.ALREADY_TERMINAL ? 200 : 202,
                response);
    }

    private void openStream(HttpExchange exchange, String tenantId, String principalId, boolean capture) throws IOException {
        rejectQuery(exchange);
        requireJsonRequest(exchange);
        StreamSessionRequest request;
        try {
            request = mapper.readValue(
                    boundedBody(exchange, runtime.config().maximumBodyBytes()), StreamSessionRequest.class);
        } catch (Exception invalidBody) {
            throw new IllegalArgumentException("Stream session request body is invalid", invalidBody);
        }
        if (!tenantId.equals(request.tenantId())) {
            throw new SecurityException("Stream tenant does not match authenticated tenant");
        }
        if (!principalId.equals(request.principalId())) {
            throw new SecurityException("Stream principal does not match authenticated principal");
        }
        StreamSessionRequest sanitized = new StreamSessionRequest(
                request.tenantId(),
                request.principalId(),
                request.correlationId(),
                request.streamKind(),
                request.providerHint(),
                request.maximumBufferedBytes(),
                request.leaseDuration(),
                MediaMetadataSanitizer.sanitize(request.metadata()),
                request.governanceContext(), capture ? request.clockDomainRef() : null);
        String workspaceId = requireSelectedWorkspaceProducerAuthority(
                exchange, tenantId, principalId, MediaSharedWorkspaceMembership.OPEN_STREAM_SCOPE);
        var registration = capture
                ? runtime.openCanonicalStreamSession(runtime.configuredCapture().openRequest(sanitized),
                        authenticatedPrincipal(exchange), workspaceId)
                : runtime.openStream(sanitized, authenticatedPrincipal(exchange), workspaceId);
        json(exchange, 201, new StreamSessionRegistrationView(
                streamSessionView(registration.session()), registration.connectionToken()));
    }

    private void pullCapture(HttpExchange exchange, String tenantId, String principalId,
            String sessionId, long expectedSequence) throws IOException {
        rejectQuery(exchange);
        privateNoStore(exchange);
        var session = runtime.stream(tenantId, principalId, sessionId).orElse(null);
        if (session == null) {
            error(exchange, 404, "STREAM_NOT_FOUND", "Media stream not found");
            return;
        }
        requireStreamWorkspaceMembership(exchange, tenantId, principalId, sessionId);
        String token = requiredStreamToken(exchange);
        if (!runtime.streamConnectionTokenMatches(tenantId, sessionId, token)) {
            throw new SecurityException("Invalid stream token");
        }
        if (exchange.getRequestBody().read() != -1) throw new IllegalArgumentException("No capture payload allowed");
        requireStreamWorkspaceMembership(exchange, tenantId, principalId, sessionId);
        var result = runtime.configuredCapture().pull(runtime, session, token, expectedSequence);
        operationStatusHeaders(exchange, "/api/v1/streams/" + sessionId);
        json(exchange, 200, result);
    }

    /** Read-only recovery for a lost capture response. This never submits or replays a frame. */
    private void readCaptureReceipt(HttpExchange exchange, String tenantId, String principalId,
            String sessionId, long sequence) throws IOException {
        rejectQuery(exchange);
        privateNoStore(exchange);
        var session = runtime.stream(tenantId, principalId, sessionId).orElse(null);
        if (session == null) {
            error(exchange, 404, "STREAM_NOT_FOUND", "Media stream not found");
            return;
        }
        requireStreamWorkspaceMembership(exchange, tenantId, principalId, sessionId);
        String token = requiredStreamToken(exchange);
        if (!runtime.streamConnectionTokenMatches(tenantId, sessionId, token)) {
            throw new SecurityException("Invalid stream token");
        }
        if (exchange.getRequestBody().read() != -1) throw new IllegalArgumentException("No receipt payload allowed");
        var receipt = runtime.configuredCapture().committed(runtime, session, token, sequence);
        requireStreamWorkspaceMembership(exchange, tenantId, principalId, sessionId);
        json(exchange, 200, receipt);
    }

    /** Metadata-only terminal observation. An unknown result never authorizes replay. */
    private void readTerminalReceipt(HttpExchange exchange, String tenantId, String principalId,
            String sessionId, long sequence) throws IOException {
        rejectQuery(exchange);
        privateNoStore(exchange);
        if (runtime.stream(tenantId, principalId, sessionId).isEmpty()) {
            error(exchange, 404, "STREAM_NOT_FOUND", "Media stream not found");
            return;
        }
        requireStreamWorkspaceMembership(exchange, tenantId, principalId, sessionId);
        String token = requiredStreamToken(exchange);
        if (exchange.getRequestBody().read() != -1) throw new IllegalArgumentException("No receipt payload allowed");
        var receipt = runtime.readTerminalFrameReceipt(tenantId, principalId, sessionId, token, sequence);
        requireStreamWorkspaceMembership(exchange, tenantId, principalId, sessionId);
        if (receipt.isEmpty()) {
            error(exchange, 409, "TERMINAL_RECEIPT_UNAVAILABLE",
                    "No exact terminal frame receipt is available; do not replay based on this response");
            return;
        }
        json(exchange, 200, receipt.get());
    }

    private void connectStream(
            HttpExchange exchange, String tenantId, String principalId, String sessionId) throws IOException {
        rejectQuery(exchange);
        if (runtime.stream(tenantId, principalId, sessionId).isEmpty()) {
            error(exchange, 404, "STREAM_NOT_FOUND", "Media stream not found"); return;
        }
        requireStreamWorkspaceMembership(exchange, tenantId, principalId, sessionId);
        json(exchange, 200, streamSessionView(runtime.connectStream(
                tenantId, principalId, sessionId, requiredStreamToken(exchange))));
    }

    private void frame(
            HttpExchange exchange, String tenantId, String principalId, String sessionId, long sequence) throws IOException {
        rejectQuery(exchange);
        if (runtime.stream(tenantId, principalId, sessionId).isEmpty()) {
            error(exchange, 404, "STREAM_NOT_FOUND", "Media stream not found"); return;
        }
        requireStreamWorkspaceMembership(exchange, tenantId, principalId, sessionId);
        boolean end = booleanHeader(exchange, "X-End-Of-Stream", false);
        byte[] payload = boundedBody(exchange, runtime.config().maximumChunkBytes(), end);
        // Preserve the pre-body authorization check above so a denied caller cannot make Media consume
        // a frame payload. Re-resolve immediately before the stream mutation as membership may have
        // been revoked while the bounded body was being received.
        requireStreamWorkspaceMembership(exchange, tenantId, principalId, sessionId);
        var acknowledgement = runtime.acceptFrame(new StreamFrame(
                tenantId, sessionId, requiredStreamToken(exchange),
                sequence, payload, end, Instant.now()));
        operationStatusHeaders(exchange, "/api/v1/streams/" + sessionId);
        json(exchange, 202, acknowledgement);
    }

    private void closeStream(
            HttpExchange exchange, String tenantId, String principalId, String sessionId) throws IOException {
        rejectQuery(exchange);
        if (runtime.stream(tenantId, principalId, sessionId).isEmpty()) {
            error(exchange, 404, "STREAM_NOT_FOUND", "Media stream not found"); return;
        }
        requireStreamWorkspaceMembership(exchange, tenantId, principalId, sessionId);
        json(exchange, 200, streamSessionView(runtime.closeStream(
                tenantId, principalId, sessionId, requiredStreamToken(exchange))));
    }

    /** Re-resolves current Shared membership against the exact workspace retained with this owner-scoped stream. */
    private void requireStreamWorkspaceMembership(
            HttpExchange exchange, String tenantId, String principalId, String sessionId) {
        final String workspaceId;
        try {
            workspaceId = runtime.streamWorkspaceId(tenantId, principalId, sessionId)
                    .orElseThrow(WorkspaceProducerAuthorityUnavailableException::new);
        } catch (WorkspaceProducerAuthorityUnavailableException unavailable) {
            throw unavailable;
        } catch (RuntimeException unavailable) {
            throw new WorkspaceProducerAuthorityUnavailableException();
        }
        requireCurrentWorkspaceProducerAuthority(
                exchange, workspaceId, MediaSharedWorkspaceMembership.OPEN_STREAM_SCOPE);
    }

    private void stream(HttpExchange exchange, String tenantId, String principalId, String sessionId) throws IOException {
        rejectQuery(exchange);
        StreamSession session = runtime.stream(tenantId, principalId, sessionId).orElse(null);
        if (session == null) {
            error(exchange, 404, "STREAM_NOT_FOUND", "Media stream not found"); return;
        }
        json(exchange, 200, streamSessionView(session));
    }

    private void inspectStreamStateSnapshot(
            HttpExchange exchange, String tenantId, String principalId, String sessionId) throws IOException {
        rejectQuery(exchange);
        if (!MediaSecurityFilter.isDevOnlyIdentity(exchange)
                || exchange.getRemoteAddress() == null
                || exchange.getRemoteAddress().getAddress() == null
                || !exchange.getRemoteAddress().getAddress().isLoopbackAddress()) {
            runtime.recordDeniedRequest();
            error(exchange, 403, "ACCESS_DENIED", "DEV_ONLY stream inspection is loopback-only");
            return;
        }
        if (!STREAM_SESSION_ID.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("sessionId must be a bounded opaque identifier");
        }
        final java.util.Optional<com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionReadSnapshot> snapshot;
        try {
            snapshot = runtime.readStreamStateSnapshot(tenantId, principalId, sessionId);
        } catch (UnsupportedOperationException | IllegalStateException unavailable) {
            error(exchange, 503, "UNAVAILABLE", "Exact stream state observation is unavailable");
            return;
        } catch (IllegalArgumentException invalidReceipt) {
            error(exchange, 503, "UNKNOWN_OBSERVATION", "Exact stream state receipt is incomplete");
            return;
        }
        if (snapshot.isEmpty()) {
            error(exchange, 404, "NOT_FOUND_IN_CALLER_SCOPE", "Media stream session was not found in caller scope");
            return;
        }
        var receipt = snapshot.orElseThrow();
        String canonicalStateRef = streamStateRef(receipt.storedState());
        Map<String, String> observation = canonicalStateRef == null
                ? Map.of("disposition", "UNKNOWN")
                : Map.of(
                        "disposition", "OBSERVED",
                        "canonicalStateRef", canonicalStateRef,
                        "stateAuthorityRef", receipt.stateAuthorityRef(),
                        "stateEvidenceRef", receipt.stateEvidenceRef());
        json(exchange, 200, Map.of(
                "sessionId", receipt.sessionId(),
                "observation", observation,
                "observedAt", receipt.observedAt().toString(),
                "readVersion", receipt.readVersion()));
    }

    private static String streamStateRef(String storedState) {
        if (storedState == null) return null;
        return switch (storedState) {
            case "OPEN" -> ".product-experience/pdp-1-domain-data/states.yaml#stateMachines/media-stream-session/stateDefinitions/OPEN";
            case "CONNECTED" -> ".product-experience/pdp-1-domain-data/states.yaml#stateMachines/media-stream-session/stateDefinitions/CONNECTED";
            case "DEGRADED" -> ".product-experience/pdp-1-domain-data/states.yaml#stateMachines/media-stream-session/stateDefinitions/DEGRADED";
            case "DRAINING" -> ".product-experience/pdp-1-domain-data/states.yaml#stateMachines/media-stream-session/stateDefinitions/DRAINING";
            case "CLOSED" -> ".product-experience/pdp-1-domain-data/states.yaml#stateMachines/media-stream-session/stateDefinitions/CLOSED";
            case "FAILED" -> ".product-experience/pdp-1-domain-data/states.yaml#stateMachines/media-stream-session/stateDefinitions/FAILED";
            default -> null;
        };
    }

    private static StreamSessionView streamSessionView(StreamSession session) {
        Map<String, Object> metadata = session.metadata();
        if (MediaGrpcCapture.configuredSession(session) && session.clockDomainRef() != null) {
            // The strict v1 session DTO carries the canonical clock in extensible metadata.
            metadata = new LinkedHashMap<>(metadata);
            metadata.put("capture.grpc.clockDomainRef", session.clockDomainRef());
            metadata = Map.copyOf(metadata);
        }
        return new StreamSessionView(session.tenantId(), session.sessionId(), session.principalId(),
                session.streamKind(), session.providerId(), session.state(), session.lastSequence(),
                session.bufferedBytes(), session.maximumBufferedBytes(), session.reconnectCount(),
                session.leaseExpiresAt(), session.createdAt(), session.updatedAt(), session.closedAt(),
                metadata, session.version(), session.acknowledgementRevision(), session.finality());
    }

    private void registerCaptionVersion(
            HttpExchange exchange, String tenantId, String principalId) throws IOException {
        rejectQuery(exchange);
        requireJsonRequest(exchange);
        MediaCaptionRuntime captionRuntime = requireCaptionRuntime();
        CaptionRegistrationBody body;
        try {
            body = mapper.readValue(
                    boundedBody(exchange, runtime.config().maximumBodyBytes()), CaptionRegistrationBody.class);
        } catch (Exception invalidBody) {
            throw new IllegalArgumentException("Caption registration body is invalid", invalidBody);
        }
        com.ghatana.media.runtime.MediaCaptionContracts.RegistrationRequest request;
        try {
            request = body.toRequest();
        } catch (com.ghatana.media.runtime.MediaCaptionContracts.CaptionRegistrationException invalid) {
            captionRejected(exchange, body.requestId(), null,
                    new com.ghatana.media.runtime.MediaCaptionContracts.Rejected(
                            body.requestId() == null ? "" : body.requestId(), null, invalid.error(), false));
            return;
        }
        // A caller-supplied fingerprint must equal the authoritative server-side digest; a
        // mismatch proves client/contract drift and fails closed before any durable effect.
        if (body.requestFingerprint() != null
                && !body.requestFingerprint().equals(
                        com.ghatana.media.runtime.MediaCaptionContracts.fingerprint(
                                tenantId, principalId, request))) {
            error(exchange, 400, "INVALID_REQUEST", "Supplied requestFingerprint does not match the canonical digest",
                    Map.of("error", "INVALID_REQUEST"));
            return;
        }
        var result = captionRuntime.register(tenantId, principalId, request);
        if (result instanceof com.ghatana.media.runtime.MediaCaptionContracts.Registered registered) {
            json(exchange, 201, registered);
        } else if (result instanceof com.ghatana.media.runtime.MediaCaptionContracts.Rejected rejected) {
            captionRejected(exchange, rejected.requestId(), rejected.requestFingerprint(), rejected);
        } else {
            error(exchange, 503, "UNKNOWN_OUTCOME", "Caption registration outcome is uncertain; reconcile by requestId",
                    Map.of("error", "UNKNOWN_OUTCOME", "retryable", true));
        }
    }

    private void captionRejected(HttpExchange exchange, String requestId, String fingerprint,
                                 com.ghatana.media.runtime.MediaCaptionContracts.Rejected rejected)
            throws IOException {
        int status = switch (rejected.error()) {
            case INVALID_REQUEST -> 400;
            case IDEMPOTENCY_CONFLICT, CAPTION_VERSION_CONFLICT, SOURCE_NOT_READY -> 409;
            case ACCESS_DENIED, VERSION_REGISTRATION_NOT_ALLOWED -> 403;
            case UNAVAILABLE, UNKNOWN_OUTCOME -> 503;
            default -> 422;
        };
        error(exchange, status, rejected.error().name(),
                "Caption version registration rejected", Map.of(
                        "requestId", rejected.requestId() == null ? "" : rejected.requestId(),
                        "requestFingerprint", rejected.requestFingerprint() == null
                                ? "" : rejected.requestFingerprint(),
                        "error", rejected.error().name(),
                        "retryable", rejected.retryable()));
    }

    private void listCaptionVersions(
            HttpExchange exchange, String tenantId, String principalId) throws IOException {
        rejectUnsupportedQueryParameters(exchange, Set.of("sourceArtifactId", "sourceArtifactVersionId"));
        MediaCaptionRuntime captionRuntime = requireCaptionRuntime();
        String sourceArtifactId = requiredQuery(exchange, "sourceArtifactId");
        String sourceArtifactVersionId = requiredQuery(exchange, "sourceArtifactVersionId");
        var versions = captionRuntime.versions(tenantId, principalId, sourceArtifactId, sourceArtifactVersionId);
        json(exchange, 200, Map.of("captionVersions", versions, "count", versions.size()));
    }

    private static final int MAX_LIFECYCLE_CURSOR_LENGTH = 16_384;
    // The signed cursor is ASCII and each character may use three URI characters.
    private static final int MAX_LIFECYCLE_QUERY_LENGTH = 3 * MAX_LIFECYCLE_CURSOR_LENGTH + 64;

    private static NativeLifecycleQuery nativeLifecycleQuery(HttpExchange exchange) {
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw == null || raw.isEmpty()) return new NativeLifecycleQuery(50, "");
        if (raw.length() > MAX_LIFECYCLE_QUERY_LENGTH) {
            throw new IllegalArgumentException("lifecycle query is too long");
        }
        Integer limit = null;
        String cursor = "";
        boolean cursorSeen = false;
        for (String part : raw.split("&", -1)) {
            if (part.isEmpty()) throw new IllegalArgumentException("lifecycle query contains an empty parameter");
            int separator = part.indexOf('=');
            if (separator <= 0 || separator == part.length() - 1) {
                throw new IllegalArgumentException("lifecycle query parameters must have values");
            }
            String name = decodeOpaqueQueryValue(part.substring(0, separator));
            String value = decodeOpaqueQueryValue(part.substring(separator + 1));
            if ("limit".equals(name)) {
                if (limit != null || !value.matches("[0-9]{1,3}")) {
                    throw new IllegalArgumentException("limit must be supplied once as a bounded integer");
                }
                limit = Integer.parseInt(value);
                if (limit < 1 || limit > 100) throw new IllegalArgumentException("limit must be between 1 and 100");
            } else if ("cursor".equals(name)) {
                if (cursorSeen || value.length() > MAX_LIFECYCLE_CURSOR_LENGTH) throw new IllegalArgumentException("cursor is invalid");
                cursorSeen = true;
                cursor = value;
            } else {
                throw new IllegalArgumentException("lifecycle query contains an unsupported parameter");
            }
        }
        return new NativeLifecycleQuery(limit == null ? 50 : limit, cursor);
    }

    private static void rejectQuery(HttpExchange exchange) {
        if (exchange.getRequestURI().getRawQuery() != null) {
            throw new IllegalArgumentException("query parameters are not supported for this route");
        }
    }

    private Map<String, Object> nativeLifecycleAckBody(HttpExchange exchange) throws IOException {
        Object parsed;
        try { parsed = mapper.readValue(boundedBody(exchange, runtime.config().maximumBodyBytes()), Map.class); }
        catch (Exception invalidBody) { throw new IllegalArgumentException("checkpoint ACK body is invalid", invalidBody); }
        if (!(parsed instanceof Map<?, ?> values)
                || !values.keySet().equals(Set.of("expectedVersion", "deliveryReceipt"))) {
            throw new IllegalArgumentException("checkpoint ACK body must contain exactly expectedVersion and deliveryReceipt");
        }
        if (values.get("expectedVersion") == null || values.get("deliveryReceipt") == null) {
            throw new IllegalArgumentException("checkpoint ACK fields must not be null");
        }
        return Map.of("expectedVersion", values.get("expectedVersion"), "deliveryReceipt", values.get("deliveryReceipt"));
    }

    private static long integral(Object value, String field) {
        if (!(value instanceof Byte || value instanceof Short || value instanceof Integer
                || value instanceof Long || value instanceof java.math.BigInteger || value instanceof java.math.BigDecimal)) {
            throw new IllegalArgumentException(field + " must be an integer");
        }
        try {
            long result = value instanceof java.math.BigDecimal decimal ? decimal.longValueExact()
                    : value instanceof java.math.BigInteger integer ? integer.longValueExact() : ((Number) value).longValue();
            if (result < 0) throw new IllegalArgumentException(field + " must not be negative");
            return result;
        } catch (ArithmeticException invalid) { throw new IllegalArgumentException(field + " is out of range", invalid); }
    }

    private static String stringValue(Object value) {
        if (!(value instanceof String text) || text.isBlank() || text.length() > 16_384) {
            throw new IllegalArgumentException("deliveryReceipt must be a bounded nonempty string");
        }
        return text;
    }

    private static Map<String, Object> nativeLifecyclePage(
            MediaNativeLifecycleFeedContracts.Authorized<MediaNativeLifecycleFeedContracts.FeedPage> result) {
        var page = result.value();
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("authorityRef", result.authorityRef());
        body.put("records", page.records().stream().map(record -> record.record().toPayload()).toList());
        body.put("checkpointVersion", page.checkpointVersion());
        if (!page.nextCursor().isBlank()) body.put("nextCursor", page.nextCursor());
        if (!page.deliveryReceipt().isBlank()) body.put("deliveryReceipt", page.deliveryReceipt());
        return Map.copyOf(body);
    }

    private static Map<String, Object> nativeLifecycleCheckpoint(
            MediaNativeLifecycleFeedContracts.Authorized<MediaNativeLifecycleFeedContracts.Checkpoint> result) {
        var checkpoint = result.value();
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("authorityRef", result.authorityRef());
        body.put("consumerGroup", checkpoint.consumerGroup());
        body.put("version", checkpoint.version());
        body.put("nativePosition", checkpoint.nativePosition());
        if (!checkpoint.cursor().isBlank()) body.put("cursor", checkpoint.cursor());
        return Map.copyOf(body);
    }

    private void nativeLifecycleFailure(HttpExchange exchange, FeedException failure) throws IOException {
        int status = switch (failure.failure()) {
            case INVALID_REQUEST -> 400;
            case NOT_FOUND -> 404;
            case FORBIDDEN -> 403;
            case RESET_REQUIRED -> 410;
            case CONFLICT -> 409;
            case UNAVAILABLE -> 503;
        };
        String code = failure.failure() == Failure.RESET_REQUIRED ? "RESET_REQUIRED"
                : failure.failure() == Failure.CONFLICT ? "CHECKPOINT_CONFLICT"
                : failure.failure() == Failure.NOT_FOUND ? "JOB_NOT_FOUND"
                : failure.failure() == Failure.FORBIDDEN ? "FORBIDDEN"
                : failure.failure() == Failure.UNAVAILABLE ? "UNAVAILABLE" : "INVALID_REQUEST";
        error(exchange, status, code, "Native Media lifecycle operation could not be completed");
    }

    private void readCaptionVersion(HttpExchange exchange, String tenantId, String principalId,
                                    String captionVersionId) throws IOException {
        rejectQuery(exchange);
        MediaCaptionRuntime captionRuntime = requireCaptionRuntime();
        var snapshot = captionRuntime.version(tenantId, principalId, captionVersionId);
        if (snapshot.isEmpty()) {
            error(exchange, 404, "CAPTION_VERSION_NOT_FOUND", "Caption version not found");
            return;
        }
        json(exchange, 200, snapshot.orElseThrow());
    }

    private MediaCaptionRuntime requireCaptionRuntime() {
        if (captions == null || !captions.ready()) {
            throw new MediaCapabilityNotAdmittedException(
                    MediaCapabilityNotAdmittedException.Reason.PROVIDER_UNAVAILABLE, "caption-version");
        }
        return captions;
    }

    private static String requiredQuery(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        String value = null;
        if (query != null) {
            for (String part : query.split("&")) {
                String[] pair = part.split("=", 2);
                if (name.equals(decode(pair[0]))) {
                    if (value != null) throw new IllegalArgumentException(name + " must be supplied once");
                    if (pair.length != 2) {
                        throw new IllegalArgumentException(name + " must be supplied with a value");
                    }
                    // Query identifiers are opaque URI values: a literal '+' is not a
                    // form-encoded space. Keep it distinct while still decoding % escapes.
                    value = decodeOpaqueQueryValue(pair[1]);
                }
            }
        }
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " query parameter is required");
        if (value.codePointCount(0, value.length()) > 256) {
            throw new IllegalArgumentException(name + " query parameter exceeds 256 characters");
        }
        return value;
    }

    private static void rejectUnsupportedQueryParameters(HttpExchange exchange, Set<String> allowedNames) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isEmpty()) return;
        if (query.length() > 8192) throw new IllegalArgumentException("query is too long");
        for (String part : query.split("&", -1)) {
            if (part.isEmpty()) throw new IllegalArgumentException("query contains an empty parameter");
            int separator = part.indexOf('=');
            String rawName = separator < 0 ? part : part.substring(0, separator);
            String name = decode(rawName);
            if (!allowedNames.contains(name)) {
                throw new IllegalArgumentException("query contains an unsupported parameter");
            }
        }
    }

    /** Strict opt-in selector for a read-only J18 owner-resolved render preparation. */
    private static J18RenderPreparationQuery j18RenderPreparationQuery(HttpExchange exchange) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isEmpty()) return null;
        if (query.length() > 2_048) throw new IllegalArgumentException("render preparation query is too long");
        Map<String, String> values = new java.util.HashMap<>();
        for (String part : query.split("&", -1)) {
            if (part.isEmpty()) throw new IllegalArgumentException("render preparation query contains an empty parameter");
            int separator = part.indexOf('=');
            if (separator <= 0 || separator == part.length() - 1) {
                throw new IllegalArgumentException("render preparation query parameters must have values");
            }
            String name = decodeOpaqueQueryValue(part.substring(0, separator));
            String value = decodeOpaqueQueryValue(part.substring(separator + 1));
            if (!Set.of("prepareRender", "requestId", "purposeRef", "maximumInputBytes",
                    "maximumOutputBytes").contains(name)
                    || values.putIfAbsent(name, value) != null) {
                throw new IllegalArgumentException("render preparation query contains an unsupported or repeated parameter");
            }
        }
        if (!Set.of("j18", "j18-generated").contains(values.getOrDefault("prepareRender", ""))
                || !values.keySet().containsAll(Set.of("prepareRender", "requestId", "purposeRef"))
                || !values.get("requestId").matches("^[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}$")) {
            throw new IllegalArgumentException("J18 render preparation requires a supported selector and one valid requestId");
        }
        String purposeRef = values.get("purposeRef");
        if (purposeRef == null || purposeRef.isBlank() || purposeRef.length() > 256
                || !purposeRef.equals(purposeRef.strip()) || purposeRef.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("purposeRef must be canonical and at most 256 characters");
        }
        long maximumInputBytes = boundedJ18PreparationBudget(values.get("maximumInputBytes"),
                268_435_456L, "maximumInputBytes");
        long maximumOutputBytes = boundedJ18PreparationBudget(values.get("maximumOutputBytes"),
                1_073_741_824L, "maximumOutputBytes");
        return new J18RenderPreparationQuery(values.get("requestId"), purposeRef,
                maximumInputBytes, maximumOutputBytes, "j18-generated".equals(values.get("prepareRender")));
    }

    private static long boundedJ18PreparationBudget(String value, long maximum, String field) {
        if (value == null) return maximum;
        if (!value.matches("^[1-9][0-9]{0,9}$")) {
            throw new IllegalArgumentException(field + " must be a canonical positive integer");
        }
        long parsed = Long.parseLong(value);
        if (parsed > maximum) throw new IllegalArgumentException(field + " exceeds the DEV J18 ceiling");
        return parsed;
    }

    /**
     * Prepares only exact owner-backed fields. The returned effect digest requires a later explicit user
     * confirmation and is re-derived by the canonical submit owner before admission.
     */
    private Map<String, Object> j18RenderPreparation(
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            Project authorizedProject,
            String revisionId,
            J18RenderPreparationQuery query) {
        var requestedRevision = new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(
                authenticated.tenantId(), authorizedProject.projectId(), revisionId);
        String profile = query.generatedCreative() ? MediaCanonicalRecorderRenderPlanResolver.J18_GENERATED_PROFILE_ID
                : MediaCanonicalRecorderRenderPlanResolver.J18_PROFILE_ID;
        var owner = devCompositeRuntime == null
                ? MediaCanonicalRecorderRenderPlanResolver.resolveOwnerForProfile(
                        requestedRevision, authenticated, devProjectTimeline, profile)
                : devCompositeRuntime.prepareRecorderOwner(requestedRevision, authenticated, devProjectTimeline,
                        profile, query.purposeRef());
        if (!authorizedProject.workspaceId().equals(owner.workspaceId())) {
            throw new WorkspaceProducerAuthorityUnavailableException();
        }
        if (query.generatedCreative()) {
            runtime.requireGeneratedCreativeSources(owner, authenticated);
        }

        Map<String, Object> direct = new LinkedHashMap<>();
        direct.put("exactTargetRefs", List.of(owner.expectedExactTargetRef()));
        direct.put("admittedOperationRef", "media.operation.action.submit-render");
        direct.put("explicitConfirmation", Map.of(
                "confirmed", true,
                "targetRef", Map.of(
                        "objectType", "media.domain.resolved-plan",
                        "identity", owner.expectedExactTargetRef().get("identity")),
                "effectDigest", "sha256:" + "0".repeat(64)));
        direct.put("sourceSnapshot", owner.expectedSourceSnapshotValue());
        direct.put("renderProfileRef", owner.profile().version().profileRef());
        direct.put("destinationOptions", List.of());

        Map<String, Object> request = new LinkedHashMap<>();
        request.put("operationRef", "media.operation.job.submit.v1");
        request.put("operationVersion", 1);
        request.put("capabilityRef", "media.job.submit");
        request.put("targetOperationRef", "media.operation.action.submit-render");
        request.put("targetOperationVersion", 1);
        request.put("directRequestFields", direct);
        request.put("parameters", Map.of());
        request.put("requestId", query.requestId());
        request.put("typedInputs", List.of());
        request.put("profile", owner.expectedProfileValue());
        request.put("fallbackPolicy", Map.of("mode", "DENY", "alternatives", List.of()));
        request.put("deadline", Map.of("maximumDurationMs", 60_000));
        Map<String, Object> resourceBudget = Map.of(
                "maximumInputBytes", query.maximumInputBytes(),
                "maximumOutputBytes", query.maximumOutputBytes(),
                "maximumAttempts", 1,
                "maximumCostUnits", 0);
        request.put("resourceBudget", resourceBudget);
        request.put("purpose", "media.recording.render");
        request.put("purposeRef", query.purposeRef());

        List<Map<String, Object>> companions = owner.requiredCompanionArtifacts().stream()
                .map(com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifact::toJsonValue)
                .toList();
        String immutableInputFingerprint = MediaRuntime.canonicalRenderImmutableInputFingerprint(
                request, direct, authenticated, companions);
        String effectDigest = MediaRuntime.canonicalRenderEffectDigest(
                authenticated, query.requestId(), owner.planVersion(), immutableInputFingerprint);
        direct.put("explicitConfirmation", Map.of(
                "confirmed", true,
                "targetRef", Map.of(
                        "objectType", "media.domain.resolved-plan",
                        "identity", owner.expectedExactTargetRef().get("identity")),
                "effectDigest", effectDigest));

        var timeline = owner.plan().timelineSnapshot();
        Map<String, Object> timelineRef = Map.of(
                "tenantId", authenticated.tenantId(),
                "projectId", authorizedProject.projectId(),
                "timelineId", timeline.graph().timelineId(),
                "semanticVersionId", timeline.semanticVersionId());
        Map<String, Object> summary = Map.of(
                "timelineRef", timelineRef,
                "sourceSnapshotDigest", owner.sourceSnapshot().snapshotDigest(),
                "sourceCount", owner.sourceSnapshot().artifactVersionRefs().size(),
                "durationFrames", owner.plan().finalDurationFrames(),
                "frameRateNumerator", 25,
                "frameRateDenominator", 1,
                "captionCompanionRequired", !companions.isEmpty());
        Map<String, Object> prepared = new LinkedHashMap<>();
        prepared.put("schemaVersion", query.generatedCreative() ? "media.canonical-render-preparation.j18-generated.v1"
                : "media.canonical-render-preparation.j18.v1");
        prepared.put("authenticatedContext", Map.of(
                "tenantId", authenticated.tenantId(), "principalId", authenticated.principalId()));
        prepared.put("projectRevisionRef", Map.of(
                "tenantId", authorizedProject.tenantId(),
                "projectId", authorizedProject.projectId(),
                "revisionId", revisionId));
        prepared.put("requestId", query.requestId());
        prepared.put("resolvedPlan", Map.of(
                "planId", owner.planVersion().planId(),
                "fingerprint", owner.planVersion().fingerprint()));
        prepared.put("sourceSnapshot", owner.expectedSourceSnapshotValue());
        prepared.put("profile", owner.expectedProfileValue());
        prepared.put("deadline", request.get("deadline"));
        prepared.put("resourceBudget", resourceBudget);
        prepared.put("purpose", request.get("purpose"));
        prepared.put("purposeRef", query.purposeRef());
        prepared.put("requiredCompanionArtifacts", companions);
        prepared.put("immutableInputFingerprint", immutableInputFingerprint);
        prepared.put("effectDigest", effectDigest);
        prepared.put("summary", summary);
        return Map.copyOf(prepared);
    }

    private record J18RenderPreparationQuery(
            String requestId,
            String purposeRef,
            long maximumInputBytes,
            long maximumOutputBytes,
            boolean generatedCreative) { }

    /** Parses only the two PDP-1 list parameters; duplicate, malformed, and trusted-context overrides fail closed. */
    private static ProjectListQueryParameters projectListQuery(HttpExchange exchange) {
        String rawQuery = exchange.getRequestURI().getRawQuery();
        if (rawQuery == null || rawQuery.isEmpty()) {
            throw new IllegalArgumentException("workspaceId query parameter is required");
        }
        if (rawQuery.length() > 8192) {
            throw new IllegalArgumentException("project-list query exceeds its bounded URI length");
        }
        String workspaceId = null;
        String pageToken = null;
        for (String rawPart : rawQuery.split("&", -1)) {
            if (rawPart.isEmpty()) throw new IllegalArgumentException("project-list query contains an empty parameter");
            int separator = rawPart.indexOf('=');
            if (separator <= 0 || separator == rawPart.length() - 1) {
                throw new IllegalArgumentException("project-list query parameter must have a value");
            }
            String name = decodeOpaqueQueryValue(rawPart.substring(0, separator));
            String value = decodeOpaqueQueryValue(rawPart.substring(separator + 1));
            if ("workspaceId".equals(name)) {
                if (workspaceId != null) throw new IllegalArgumentException("workspaceId must be supplied once");
                workspaceId = value;
            } else if ("pageToken".equals(name)) {
                if (pageToken != null) throw new IllegalArgumentException("pageToken must be supplied once");
                pageToken = value;
            } else {
                throw new IllegalArgumentException("project-list query contains an unsupported parameter");
            }
        }
        workspaceId = com.ghatana.media.runtime.MediaProjectTimelineContracts.requireSelectedWorkspaceId(workspaceId);
        if (pageToken != null && !pageToken.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,2047}")) {
            throw new IllegalArgumentException("pageToken must be a bounded opaque identifier");
        }
        return new ProjectListQueryParameters(workspaceId, pageToken);
    }

    private void selectWorkspaceContext(HttpExchange exchange) throws IOException {
        WorkspaceRequestIdentity requestIdentity = workspaceRequestIdentity(exchange);
        if (requestIdentity == null) {
            error(exchange, 401, "UNAUTHENTICATED", "A verified OIDC bearer with a current identity epoch is required");
            return;
        }
        rejectQuery(exchange);
        requireJsonRequest(exchange);
        Map<String, Object> body;
        try {
            body = mapper.readValue(boundedBody(exchange, runtime.config().maximumBodyBytes()),
                    new TypeReference<>() { });
        } catch (Exception invalid) {
            throw new IllegalArgumentException("Workspace selection request body is invalid", invalid);
        }
        if (body == null) throw new IllegalArgumentException("Workspace selection request body is required");
        requireExactKeys(body, Set.of("workspaceId"), "workspace selection request");
        String workspaceId = com.ghatana.media.runtime.MediaProjectTimelineContracts
                .requireSelectedWorkspaceId(requiredString(body.get("workspaceId"), "workspaceId"));

        Optional<MediaWorkspaceSelectionStore> selectionStore = workspaceSelectionStore();
        if (selectionStore.isEmpty()) {
            error(exchange, 503, "UNAVAILABLE", "Workspace selection preference storage is unavailable");
            return;
        }
        MediaSharedWorkspaceMembership.SelectionCheckResult check;
        try {
            check = sharedWorkspaceMembership.checkSelectedWorkspaceResult(exchange, workspaceId);
        } catch (RuntimeException unavailable) {
            error(exchange, 503, "UNAVAILABLE", "Current Shared workspace membership could not be established");
            return;
        }
        if (check instanceof MediaSharedWorkspaceMembership.SelectionDenied) {
            runtime.recordDeniedRequest();
            error(exchange, 403, "ACCESS_DENIED", "Shared denied the selected workspace");
            return;
        }
        if (!(check instanceof MediaSharedWorkspaceMembership.SelectionAllowed allowed)) {
            error(exchange, 503, "UNAVAILABLE", "Current Shared workspace membership could not be established");
            return;
        }
        if (!allowed.membership().consumeForProjectList(
                requestIdentity.identity(), workspaceId, requestIdentity.identityEpoch())) {
            error(exchange, 503, "UNAVAILABLE", "Current Shared workspace membership could not be established");
            return;
        }
        try {
            selectionStore.orElseThrow().replaceConfirmedSelection(
                    new com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor(
                            requestIdentity.identity().tenantId(), requestIdentity.identity().principalId()),
                    workspaceId);
        } catch (RuntimeException unavailable) {
            error(exchange, 503, "UNAVAILABLE", "Workspace selection preference could not be persisted");
            return;
        }
        exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
        exchange.sendResponseHeaders(204, -1);
        exchange.close();
    }

    private void listCanonicalProjects(HttpExchange exchange) throws IOException {
        WorkspaceRequestIdentity requestIdentity = workspaceRequestIdentity(exchange);
        if (requestIdentity == null) {
            error(exchange, 401, "UNAUTHENTICATED", "A verified OIDC bearer with a current identity epoch is required");
            return;
        }
        rejectRequestBody(exchange);
        ProjectListQueryParameters query = projectListQuery(exchange);
        Optional<MediaWorkspaceSelectionStore> selectionStore = workspaceSelectionStore();
        if (selectionStore.isEmpty()) {
            json(exchange, 200, projectListView(projectListUnknown("AUTHORITY_UNAVAILABLE")));
            return;
        }

        final com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor actor;
        final Optional<String> selectedWorkspace;
        try {
            actor = new com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor(
                    requestIdentity.identity().tenantId(), requestIdentity.identity().principalId());
            selectedWorkspace = selectionStore.orElseThrow().selectedWorkspace(actor);
        } catch (RuntimeException unavailable) {
            json(exchange, 200, projectListView(projectListUnknown("QUERY_UNAVAILABLE")));
            return;
        }
        if (selectedWorkspace == null || selectedWorkspace.isEmpty()) {
            json(exchange, 200, projectListView(projectListUnknown("AUTHORITY_UNAVAILABLE")));
            return;
        }
        if (!selectedWorkspace.orElseThrow().equals(query.workspaceId())) {
            runtime.recordDeniedRequest();
            error(exchange, 403, "ACCESS_DENIED", "Workspace assertion does not match the retained selection");
            return;
        }

        MediaSharedWorkspaceMembership.DirectResolutionResult resolution;
        try {
            resolution = sharedWorkspaceMembership.resolveCurrentSelectedWorkspaceResult(
                    exchange, selectedWorkspace.orElseThrow());
        } catch (RuntimeException unavailable) {
            json(exchange, 200, projectListView(projectListUnknown("AUTHORITY_UNAVAILABLE")));
            return;
        }
        if (resolution instanceof MediaSharedWorkspaceMembership.DirectResolutionDenied) {
            runtime.recordDeniedRequest();
            error(exchange, 403, "ACCESS_DENIED", "Shared denied current workspace membership");
            return;
        }
        if (!(resolution instanceof MediaSharedWorkspaceMembership.DirectResolutionAllowed allowed)) {
            json(exchange, 200, projectListView(projectListUnknown("AUTHORITY_UNAVAILABLE")));
            return;
        }
        if (!allowed.membership().consumeForProjectList(requestIdentity.identity(),
                selectedWorkspace.orElseThrow(), requestIdentity.identityEpoch())) {
            json(exchange, 200, projectListView(projectListUnknown("AUTHORITY_UNAVAILABLE")));
            return;
        }

        ProjectListResult result;
        try {
            CanonicalProjectListContext context = new CanonicalProjectListContext(
                    requestIdentity.identity().tenantId(), requestIdentity.identity().principalId(),
                    selectedWorkspace.orElseThrow(), requestIdentity.identityEpoch(),
                    CanonicalProjectListContext.DIRECT_DELEGATION_REF,
                    MediaSharedWorkspaceMembership.LIST_PROJECTS_SCOPE,
                    allowed.membership().membershipRevision(), allowed.membership().checkedAt(),
                    allowed.membership().membershipExpiresAt());
            if (devProjectTimeline == null) {
                result = projectListUnknown("AUTHORITY_UNAVAILABLE");
            } else {
                result = devProjectTimeline.listCanonicalProjects(context, query.pageToken());
            }
        } catch (RuntimeException unavailable) {
            result = projectListUnknown("QUERY_UNAVAILABLE");
        }
        if (result instanceof ProjectListUnknown) {
            json(exchange, 200, projectListView(result));
            return;
        }
        ProjectListResult authorized = sharedProjectListPolicy.authorizePage(
                requestIdentity.identity(), requestIdentity.identityEpoch(),
                new CanonicalProjectListContext(requestIdentity.identity().tenantId(),
                        requestIdentity.identity().principalId(), selectedWorkspace.orElseThrow(),
                        requestIdentity.identityEpoch(), CanonicalProjectListContext.DIRECT_DELEGATION_REF,
                        MediaSharedWorkspaceMembership.LIST_PROJECTS_SCOPE,
                        allowed.membership().membershipRevision(), allowed.membership().checkedAt(),
                        allowed.membership().membershipExpiresAt()), result);
        if (authorized instanceof ProjectListObserved) {
            // Membership can be revoked while the snapshot and per-project policy decisions are being read.
            // Re-resolve immediately before releasing rows or a continuation cursor, and keep the page bound
            // to the same revision that the store used in its query fingerprint.
            MediaSharedWorkspaceMembership.DirectResolutionResult releaseResolution;
            try {
                releaseResolution = sharedWorkspaceMembership.resolveCurrentSelectedWorkspaceResult(
                        exchange, selectedWorkspace.orElseThrow());
            } catch (RuntimeException unavailable) {
                json(exchange, 200, projectListView(projectListUnknown("AUTHORITY_UNAVAILABLE")));
                return;
            }
            if (releaseResolution instanceof MediaSharedWorkspaceMembership.DirectResolutionDenied) {
                runtime.recordDeniedRequest();
                error(exchange, 403, "ACCESS_DENIED", "Shared denied current workspace membership");
                return;
            }
            if (!(releaseResolution instanceof MediaSharedWorkspaceMembership.DirectResolutionAllowed current)
                    || !current.membership().consumeForProjectList(requestIdentity.identity(),
                            selectedWorkspace.orElseThrow(), requestIdentity.identityEpoch())) {
                json(exchange, 200, projectListView(projectListUnknown("AUTHORITY_UNAVAILABLE")));
                return;
            }
            if (!allowed.membership().membershipRevision().equals(current.membership().membershipRevision())) {
                runtime.recordDeniedRequest();
                error(exchange, 403, "ACCESS_DENIED", "Shared membership changed while observing the project page");
                return;
            }
        }
        json(exchange, 200, projectListView(authorized));
    }

    private Optional<MediaWorkspaceSelectionStore> workspaceSelectionStore() {
        if (devProjectTimeline == null) return Optional.empty();
        try { return devProjectTimeline.workspaceSelectionStore(); }
        catch (RuntimeException unavailable) { return Optional.empty(); }
    }

    /**
     * Reads the exact owner project row before checking current operation membership. A local fallback is accepted
     * only for a signed non-OIDC DEV_ONLY owner when the handler has no Shared membership integration at all; it is
     * never available to an OIDC request or a production-like runtime.
     */
    private Project requirePersistedProjectWorkspaceAuthority(
            HttpExchange exchange, String tenantId, String principalId, String projectId, String operationScope) {
        final Project project;
        try {
            project = devProjectTimeline.project(tenantId, principalId, projectId);
        } catch (ProjectNotFoundException missing) {
            throw missing;
        } catch (RuntimeException unavailable) {
            throw new WorkspaceProducerAuthorityUnavailableException();
        }
        if (project == null || !tenantId.equals(project.tenantId())
                || !principalId.equals(project.ownerPrincipalId()) || !projectId.equals(project.projectId())) {
            throw new ProjectNotFoundException();
        }
        String ownerWorkspace = project.workspaceId();
        if (ownerWorkspace == null || ownerWorkspace.isBlank() || !ownerWorkspace.equals(ownerWorkspace.strip())) {
            throw new WorkspaceProducerAuthorityUnavailableException();
        }
        if (localDevOwnerAuthority(exchange)) {
            if (!ownerWorkspace.equals(devProjectTimeline.workspaceId(tenantId, principalId))) {
                throw new ProjectNotFoundException();
            }
            return project;
        }
        requireCurrentWorkspaceProducerAuthority(exchange, ownerWorkspace, operationScope);
        return project;
    }

    private void requireProjectCreateAuthority(HttpExchange exchange, String workspaceId) {
        if (localDevOwnerAuthority(exchange)) return;
        requireCurrentWorkspaceProducerAuthority(
                exchange, workspaceId, MediaSharedWorkspaceMembership.CREATE_PROJECT_SCOPE);
    }

    private boolean localDevOwnerAuthority(HttpExchange exchange) {
        return runtime.config().profile().equals("dev")
                && !runtime.config().productionLike()
                && !sharedWorkspaceMembership.ready()
                && MediaSecurityFilter.verifiedOidcBearer(exchange) == null
                && MediaSecurityFilter.isDevOnlyIdentity(exchange);
    }

    /** Resolves the selected target through Shared before creating a new workspace-owned resource. */
    private String requireSelectedWorkspaceProducerAuthority(
            HttpExchange exchange, String tenantId, String principalId, String operationScope) {
        String selectedWorkspace = selectedWorkspacePreference(tenantId, principalId);
        if (selectedWorkspace == null && localDevOwnerAuthority(exchange)
                && isArtifactUploadProducerScope(operationScope)) {
            if (devProjectTimeline == null) throw new WorkspaceProducerAuthorityUnavailableException();
            selectedWorkspace = devProjectTimeline.workspaceId(tenantId, principalId);
        }
        if (selectedWorkspace == null) throw new WorkspaceProducerAuthorityUnavailableException();
        return requireCurrentWorkspaceProducerAuthority(exchange, selectedWorkspace, operationScope);
    }

    /**
     * Membership evidence is resolved against a server-derived workspace target. For existing resources, callers
     * must supply the immutable PostgreSQL owner readback; for new resources, callers supply the host-retained target
     * and this method independently asks Shared for current operation-specific membership.
     */
    private String requireCurrentWorkspaceProducerAuthority(
            HttpExchange exchange, String workspaceId, String operationScope) {
        if (localDevOwnerAuthority(exchange) && isArtifactUploadProducerScope(operationScope)) {
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal principal = authenticatedPrincipal(exchange);
            if (!MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:create")
                    || !MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")) {
                throw new WorkspaceProducerAuthorityDeniedException();
            }
            if (devProjectTimeline == null) throw new WorkspaceProducerAuthorityUnavailableException();
            String ownerWorkspace = devProjectTimeline.workspaceId(principal.tenantId(), principal.principalId());
            if (!ownerWorkspace.equals(workspaceId)) throw new WorkspaceProducerAuthorityDeniedException();
            return ownerWorkspace;
        }
        return resolveCurrentWorkspaceProducerAuthority(exchange, workspaceId, operationScope).workspaceId();
    }

    private static boolean isArtifactUploadProducerScope(String operationScope) {
        return MediaSharedWorkspaceMembership.BEGIN_UPLOAD_SCOPE.equals(operationScope)
                || MediaSharedWorkspaceMembership.APPEND_UPLOAD_CHUNK_SCOPE.equals(operationScope)
                || MediaSharedWorkspaceMembership.COMPLETE_UPLOAD_SCOPE.equals(operationScope);
    }

    private MediaDevProjectRenderRuntime.RegistrationAuthority resolveCurrentWorkspaceProducerAuthority(
            HttpExchange exchange, String workspaceId, String operationScope) {
        return resolveCurrentWorkspaceProducerAuthority(exchange, workspaceId, operationScope, null);
    }

    private MediaDevProjectRenderRuntime.RegistrationAuthority resolveCurrentWorkspaceProducerAuthority(
            HttpExchange exchange, String workspaceId, String operationScope, MediaOperationDeadline deadline) {
        return resolveCurrentWorkspaceProducerAuthority(exchange, workspaceId, operationScope, deadline, false);
    }

    private MediaDevProjectRenderRuntime.RegistrationAuthority resolveCurrentWorkspaceProducerAuthority(
            HttpExchange exchange, String workspaceId, String operationScope, MediaOperationDeadline deadline,
            boolean measureTranscode) {
        if (deadline != null) deadline.requireRemainingNanos();
        if (workspaceId == null || workspaceId.isBlank() || !workspaceId.equals(workspaceId.strip())) {
            throw new WorkspaceProducerAuthorityUnavailableException();
        }
        WorkspaceRequestIdentity requestIdentity = workspaceRequestIdentity(exchange);
        if (requestIdentity == null || sharedWorkspaceMembership == null) {
            throw new WorkspaceProducerAuthorityUnavailableException();
        }
        final MediaSharedWorkspaceMembership.DirectResolutionResult resolution;
        try {
            if (measureTranscode) {
                resolution = runtime.transcodeAdmissionMetrics.measure(MediaTranscodeAdmissionMetrics.Stage.AUTH_GATEWAY,
                        () -> sharedWorkspaceMembership.resolveCurrentSelectedWorkspaceResult(
                                exchange, workspaceId, operationScope, deadline, runtime.transcodeAdmissionMetrics));
            } else {
                resolution = sharedWorkspaceMembership.resolveCurrentSelectedWorkspaceResult(
                        exchange, workspaceId, operationScope, deadline);
            }
        } catch (RuntimeException unavailable) {
            throw new WorkspaceProducerAuthorityUnavailableException();
        }
        if (resolution instanceof MediaSharedWorkspaceMembership.DirectResolutionDenied) {
            throw new WorkspaceProducerAuthorityDeniedException();
        }
        if (!(resolution instanceof MediaSharedWorkspaceMembership.DirectResolutionAllowed allowed)) {
            throw new WorkspaceProducerAuthorityUnavailableException();
        }
        MediaSharedWorkspaceMembership.ResolvedWorkspaceMembership membership = allowed.membership();
        if (!membership.consumeForOperation(
                requestIdentity.identity(), workspaceId, requestIdentity.identityEpoch(), operationScope)) {
            throw new WorkspaceProducerAuthorityUnavailableException();
        }
        if (deadline != null) deadline.requireRemainingNanos();
        return new MediaDevProjectRenderRuntime.RegistrationAuthority(
                requestIdentity.identity().tenantId(), requestIdentity.identity().principalId(), membership.workspaceId(),
                operationScope, MediaDevProjectRenderRuntime.RegistrationAuthority.AuthorityKind.SHARED_MEMBERSHIP,
                membership.membershipRevision(), membership.identityEpoch(), membership.checkedAt(),
                membership.membershipExpiresAt());
    }

    private MediaDevProjectRenderRuntime.RegistrationContext simulationRegistrationContext(
            HttpExchange exchange, String tenantId, String principalId, String requestId) {
        String workspaceId = selectedWorkspacePreference(tenantId, principalId);
        if (workspaceId == null && localDevOwnerAuthority(exchange)) {
            if (devProjectTimeline == null) throw new WorkspaceProducerAuthorityUnavailableException();
            workspaceId = devProjectTimeline.workspaceId(tenantId, principalId);
        }
        if (workspaceId == null) throw new WorkspaceProducerAuthorityUnavailableException();
        return workspaceRegistrationContext(exchange, tenantId, principalId, requestId, workspaceId);
    }

    /** Derives an output target from the immutable workspace owner of an exact source version. */
    private MediaDevProjectRenderRuntime.RegistrationContext sourceArtifactRegistrationContext(
            HttpExchange exchange, String tenantId, String principalId, String requestId,
            String artifactId, String artifactVersionId) {
        return sourceArtifactRegistrationContext(exchange, tenantId, principalId, requestId,
                artifactId, artifactVersionId, false);
    }

    /** Audio's existing stale-version contract is 409 for an owned artifact; the runtime rejects before effects. */
    private MediaDevProjectRenderRuntime.RegistrationContext audioSourceArtifactRegistrationContext(
            HttpExchange exchange, String tenantId, String principalId, String requestId,
            String artifactId, String artifactVersionId) {
        return sourceArtifactRegistrationContext(exchange, tenantId, principalId, requestId,
                artifactId, artifactVersionId, true);
    }

    private MediaDevProjectRenderRuntime.RegistrationContext sourceArtifactRegistrationContext(
            HttpExchange exchange, String tenantId, String principalId, String requestId,
            String artifactId, String artifactVersionId, boolean allowCurrentVersionForStaleRequest) {
        final String persistedVersionId;
        try {
            var artifact = runtime.artifact(tenantId, principalId, artifactId)
                    .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
            if (!allowCurrentVersionForStaleRequest && !artifact.versionId().equals(artifactVersionId)) {
                throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
            }
            persistedVersionId = artifact.versionId();
        } catch (MediaDevProjectRenderRuntime.SourceVersionUnavailableException missing) {
            throw missing;
        } catch (RuntimeException unavailable) {
            throw new WorkspaceProducerAuthorityUnavailableException();
        }
        final String workspaceId;
        try {
            workspaceId = runtime.artifactWorkspaceId(tenantId, principalId, artifactId, persistedVersionId)
                    .orElse(null);
        } catch (RuntimeException unavailable) {
            throw new WorkspaceProducerAuthorityUnavailableException();
        }
        if (workspaceId == null || workspaceId.isBlank() || !workspaceId.equals(workspaceId.strip())) {
            throw new WorkspaceProducerAuthorityUnavailableException();
        }
        return workspaceRegistrationContext(exchange, tenantId, principalId, requestId, workspaceId);
    }

    private MediaDevProjectRenderRuntime.RegistrationContext workspaceRegistrationContext(
            HttpExchange exchange, String tenantId, String principalId, String requestId, String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank() || !workspaceId.equals(workspaceId.strip())) {
            throw new WorkspaceProducerAuthorityUnavailableException();
        }
        MediaSourceAuthorizationContracts.AuthenticatedPrincipal principal = authenticatedPrincipal(exchange);
        if (!tenantId.equals(principal.tenantId()) || !principalId.equals(principal.principalId())) {
            throw new WorkspaceProducerAuthorityDeniedException();
        }
        String targetWorkspace = workspaceId;
        return new MediaDevProjectRenderRuntime.RegistrationContext(principal, targetWorkspace, requestId,
                (MediaDevProjectRenderRuntime.DeadlineRegistrationAuthorityResolver) (operationScope, deadline) -> {
                    if (deadline != null) deadline.requireRemainingNanos();
                    if (localDevOwnerAuthority(exchange)) {
                        if (devProjectTimeline == null
                                || !targetWorkspace.equals(devProjectTimeline.workspaceId(tenantId, principalId))
                                || !MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:create")
                                || !MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")) {
                            throw new WorkspaceProducerAuthorityDeniedException();
                        }
                        if (deadline != null) deadline.requireRemainingNanos();
                        return new MediaDevProjectRenderRuntime.RegistrationAuthority(
                                tenantId, principalId, targetWorkspace, operationScope,
                                MediaDevProjectRenderRuntime.RegistrationAuthority.AuthorityKind.LOCAL_DEV_OWNER,
                                null, null, null, null);
                    }
                    return resolveCurrentWorkspaceProducerAuthority(exchange, targetWorkspace, operationScope, deadline);
                });
    }

    /** Binds project-render output to the exact persisted project workspace, not the current selection preference. */
    private MediaDevProjectRenderRuntime.RegistrationContext projectRenderRegistrationContext(
            HttpExchange exchange, String tenantId, String principalId, String requestId, String projectWorkspaceId) {
        if (projectWorkspaceId == null || projectWorkspaceId.isBlank()
                || !projectWorkspaceId.equals(projectWorkspaceId.strip())) {
            throw new WorkspaceProducerAuthorityUnavailableException();
        }
        MediaSourceAuthorizationContracts.AuthenticatedPrincipal principal = authenticatedPrincipal(exchange);
        if (!tenantId.equals(principal.tenantId()) || !principalId.equals(principal.principalId())) {
            throw new WorkspaceProducerAuthorityDeniedException();
        }
        return new MediaDevProjectRenderRuntime.RegistrationContext(principal, projectWorkspaceId, requestId,
                (MediaDevProjectRenderRuntime.DeadlineRegistrationAuthorityResolver) (operationScope, deadline) -> {
                    if (deadline != null) deadline.requireRemainingNanos();
                    if (localDevOwnerAuthority(exchange)) {
                        if (devProjectTimeline == null
                                || !projectWorkspaceId.equals(devProjectTimeline.workspaceId(tenantId, principalId))
                                || !MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:create")
                                || !MediaSecurityFilter.hasDevOnlyPermission(exchange, "media:artifact:read")) {
                            throw new WorkspaceProducerAuthorityDeniedException();
                        }
                        if (deadline != null) deadline.requireRemainingNanos();
                        return new MediaDevProjectRenderRuntime.RegistrationAuthority(
                                tenantId, principalId, projectWorkspaceId, operationScope,
                                MediaDevProjectRenderRuntime.RegistrationAuthority.AuthorityKind.LOCAL_DEV_OWNER,
                                null, null, null, null);
                    }
                    return resolveCurrentWorkspaceProducerAuthority(exchange, projectWorkspaceId, operationScope,
                            deadline);
                });
    }

    /** Reopens only a manifest bound to this owner's exact persisted project revision and current read scope. */
    private String rigReadWorkspace(HttpExchange exchange, String tenantId, String principalId, String manifestId) {
        if (devProjectTimeline == null) {
            throw new MediaDevRigRuntime.RigRefusedException(503, "RIG_PROJECT_AUTHORITY_UNAVAILABLE",
                    "The project timeline owner is unavailable", Map.of());
        }
        final MediaArtifact manifest;
        final String artifactWorkspace;
        try {
            manifest = runtime.artifact(tenantId, principalId, manifestId).orElseThrow(MediaHttpHandler::rigReadNotFound);
            artifactWorkspace = runtime.artifactWorkspaceId(tenantId, principalId, manifestId, manifest.versionId())
                    .orElse(null);
        } catch (MediaDevRigRuntime.RigRefusedException missing) {
            throw missing;
        } catch (RuntimeException unavailable) {
            throw new MediaDevRigRuntime.RigRefusedException(503, "RIG_WORKSPACE_AUTHORITY_UNAVAILABLE",
                    "The exact rig workspace could not be verified", Map.of());
        }
        if (!manifest.metadata().containsKey("projectBinding") && localDevOwnerAuthority(exchange)) {
            String localWorkspace = devProjectTimeline.workspaceId(tenantId, principalId);
            if (!localWorkspace.equals(artifactWorkspace)) throw rigReadNotFound();
            return localWorkspace;
        }
        if (!(manifest.metadata().get("projectBinding") instanceof Map<?, ?> binding)
                || !tenantId.equals(binding.get("tenantId"))
                || !(binding.get("projectId") instanceof String projectId) || projectId.isBlank()
                || !(binding.get("revisionId") instanceof String revisionId) || revisionId.isBlank()
                || !(binding.get("revisionDigest") instanceof String revisionDigest)) {
            throw rigReadNotFound();
        }
        final Project project;
        try {
            project = requirePersistedProjectWorkspaceAuthority(exchange, tenantId, principalId, projectId,
                    MediaSharedWorkspaceMembership.PROJECT_TIMELINE_READ_SCOPE);
        } catch (ProjectNotFoundException missing) {
            throw rigReadNotFound();
        }
        if (artifactWorkspace == null || !artifactWorkspace.equals(project.workspaceId())) throw rigReadNotFound();
        final com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision revision;
        try {
            revision = devProjectTimeline.revision(tenantId, principalId, projectId, revisionId);
        } catch (ProjectNotFoundException missing) {
            throw rigReadNotFound();
        } catch (RuntimeException unavailable) {
            throw new MediaDevRigRuntime.RigRefusedException(503, "RIG_PROJECT_AUTHORITY_UNAVAILABLE",
                    "The exact rig project revision could not be verified", Map.of());
        }
        if (!tenantId.equals(revision.tenantId()) || !projectId.equals(revision.projectId())
                || !revisionId.equals(revision.revisionId())
                || !revisionDigest.equals(MediaDevRigRoutes.immutableRevisionDigest(revision))) throw rigReadNotFound();
        return project.workspaceId();
    }

    private static MediaDevRigRuntime.RigRefusedException rigReadNotFound() {
        return new MediaDevRigRuntime.RigRefusedException(404, "RIG_RENDER_NOT_FOUND",
                "Rig render is not available in this tenant and owner scope", Map.of());
    }

    private String simulationReadWorkspace(HttpExchange exchange, String tenantId, String principalId) {
        // Shared has no approved simulation-result read scope. Do not infer one from the selected workspace or
        // borrow a project-list/upload producer scope; direct readback remains local DEV owner-only until defined.
        if (!localDevOwnerAuthority(exchange) || devProjectTimeline == null) {
            throw new MediaDevSimulationRuntime.SimulationWorkspaceAuthorityUnavailableException();
        }
        return devProjectTimeline.workspaceId(tenantId, principalId);
    }

    static final class WorkspaceProducerAuthorityUnavailableException
            extends MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException {
        private static final long serialVersionUID = 1L;

        WorkspaceProducerAuthorityUnavailableException() { super("workspace producer authority is unavailable"); }
    }

    static final class WorkspaceProducerAuthorityDeniedException
            extends MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException {
        private static final long serialVersionUID = 1L;

        WorkspaceProducerAuthorityDeniedException() { super("workspace producer authority denied the request"); }
    }

    /** Returns the retained workspace preference for same-workspace consistency checks only. */
    private String selectedWorkspacePreference(String tenantId, String principalId) {
        try {
            var actor = new com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor(tenantId, principalId);
            return workspaceSelectionStore().flatMap(store -> store.selectedWorkspace(actor)).orElse(null);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /** Builds lifecycle scope only from the verified request identity, retained selection, and current Shared result. */
    private MediaNativeLifecycleFeedContracts.Scope nativeLifecycleScope(
            HttpExchange exchange, MediaNativeLifecycleFeedContracts.Operation operation) {
        WorkspaceRequestIdentity requestIdentity = workspaceRequestIdentity(exchange);
        if (requestIdentity == null) {
            throw new FeedException(Failure.UNAVAILABLE,
                    "verified OIDC identity and current identity epoch are required for lifecycle access");
        }
        final com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor actor;
        final Optional<String> selectedWorkspace;
        try {
            actor = new com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor(
                    requestIdentity.identity().tenantId(), requestIdentity.identity().principalId());
            selectedWorkspace = workspaceSelectionStore().flatMap(store -> store.selectedWorkspace(actor));
        } catch (RuntimeException unavailable) {
            throw new FeedException(Failure.UNAVAILABLE,
                    "host-retained workspace selection is unavailable", unavailable);
        }
        if (selectedWorkspace == null || selectedWorkspace.isEmpty()) {
            throw new FeedException(Failure.UNAVAILABLE,
                    "host-retained workspace selection is unavailable");
        }

        MediaSharedWorkspaceMembership.DirectResolutionResult resolution;
        try {
            resolution = sharedWorkspaceMembership.resolveCurrentSelectedWorkspaceResult(
                    exchange, selectedWorkspace.orElseThrow(), operation.membershipScope());
        } catch (RuntimeException unavailable) {
            throw new FeedException(Failure.UNAVAILABLE,
                    "current Shared lifecycle membership is unavailable", unavailable);
        }
        if (resolution instanceof MediaSharedWorkspaceMembership.DirectResolutionDenied) {
            throw new FeedException(Failure.FORBIDDEN,
                    "current Shared membership denies this lifecycle operation");
        }
        if (!(resolution instanceof MediaSharedWorkspaceMembership.DirectResolutionAllowed allowed)) {
            throw new FeedException(Failure.UNAVAILABLE,
                    "current Shared lifecycle membership is unavailable");
        }
        MediaSharedWorkspaceMembership.ResolvedWorkspaceMembership membership = allowed.membership();
        if (!membership.consumeForOperation(requestIdentity.identity(), selectedWorkspace.orElseThrow(),
                requestIdentity.identityEpoch(), operation.membershipScope())) {
            throw new FeedException(Failure.UNAVAILABLE,
                    "current Shared lifecycle membership evidence is stale or mismatched");
        }
        return new MediaNativeLifecycleFeedContracts.Scope(
                requestIdentity.identity().toAuthenticatedPrincipal(), requestIdentity.identityEpoch(),
                membership.workspaceId(), operation.membershipScope(), membership.membershipRevision(),
                membership.checkedAt(), membership.membershipExpiresAt());
    }

    private void refreshNativeLifecycleWorkspaceAuthorization() {
        boolean available = sharedWorkspaceMembership != null && sharedWorkspaceMembership.ready()
                && workspaceSelectionStore().isPresent();
        runtime.nativeLifecycleFeed().configureWorkspaceAuthorization(available);
    }

    private static WorkspaceRequestIdentity workspaceRequestIdentity(HttpExchange exchange) {
        MediaSecurityFilter.VerifiedOidcBearer credential = MediaSecurityFilter.verifiedOidcBearer(exchange);
        var identity = MediaSecurityFilter.verifiedIdentity(exchange);
        if (credential == null || identity == null || !identity.idpVerified()
                || credential.identityEpoch() == null || credential.identityEpoch() < 0
                || !identity.equals(credential.identity())) return null;
        List<String> tenantHeaders = exchange.getRequestHeaders().get("X-Tenant-Id");
        if (tenantHeaders == null || tenantHeaders.size() != 1
                || !identity.tenantId().equals(tenantHeaders.getFirst())) return null;
        return new WorkspaceRequestIdentity(identity, credential.identityEpoch());
    }

    static void requireJsonRequest(HttpExchange exchange) {
        List<String> contentTypes = exchange.getRequestHeaders().get("Content-Type");
        if (contentTypes == null || contentTypes.size() != 1 || contentTypes.getFirst() == null) {
            throw new IllegalArgumentException("Content-Type must be application/json");
        }
        String mediaType = contentTypes.getFirst().split(";", 2)[0].trim();
        if (!"application/json".equalsIgnoreCase(mediaType)) {
            throw new IllegalArgumentException("Content-Type must be application/json");
        }
    }

    private static void rejectRequestBody(HttpExchange exchange) {
        List<String> contentLengths = exchange.getRequestHeaders().get("Content-Length");
        if (contentLengths != null && (contentLengths.size() != 1
                || !"0".equals(contentLengths.getFirst()))) {
            throw new IllegalArgumentException("project-list request must not contain a body");
        }
        if (exchange.getRequestHeaders().getFirst("Transfer-Encoding") != null) {
            throw new IllegalArgumentException("project-list request must not contain a body");
        }
    }

    private static ProjectListUnknown projectListUnknown(String reason) {
        return new ProjectListUnknown("media.operation-slice.list-projects", "UNKNOWN_OBSERVATION", reason);
    }

    private static void privateNoStore(HttpExchange exchange) {
        exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
    }

    private record WorkspaceRequestIdentity(
            com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity identity,
            Long identityEpoch) { }

    private static Object projectListView(ProjectListResult result) {
        if (result instanceof ProjectListUnknown unknown) {
            return Map.of("operationRef", unknown.operationRef(), "outcome", unknown.outcome(),
                    "reason", unknown.reason());
        }
        ProjectListObserved observed = (ProjectListObserved) result;
        Map<String, Object> response = new java.util.LinkedHashMap<>();
        response.put("operationRef", observed.operationRef());
        response.put("outcome", observed.outcome());
        response.put("tenantId", observed.tenantId());
        response.put("principalId", observed.principalId());
        response.put("workspaceId", observed.workspaceId());
        response.put("queryFingerprint", observed.queryFingerprint());
        response.put("snapshotRef", observed.snapshotRef());
        response.put("observedAt", observed.observedAt());
        response.put("records", observed.records().stream().map(record -> Map.of(
                "projectId", record.projectId(),
                "workspaceId", record.workspaceId(),
                "title", record.title(),
                "projectState", record.projectState(),
                "headRevisionId", record.headRevisionId())).toList());
        response.put("nextPageToken", observed.nextPageToken());
        return response;
    }

    private record ProjectListQueryParameters(String workspaceId, String pageToken) { }

    private void providers(HttpExchange exchange) throws IOException {
        rejectQuery(exchange);
        Map<String, Object> health = runtime.healthSnapshot();
        Map<String, Object> response = new java.util.LinkedHashMap<>();
        response.put("processingProviders", runtime.providerIds());
        response.put("capabilityProfiles", runtime.capabilityProfiles());
        response.put("streamingProviders", runtime.streamingProviderIds());
        response.put("artifactStoreId", health.get("artifactStoreId"));
        response.put("jobStoreId", health.get("jobStoreId"));
        response.put("streamStoreId", health.get("streamStoreId"));
        response.put("consentAdministrationId", consentAdministration == null
                ? "not-configured" : consentAdministration.administrationId());
        response.put("metadataIntegration", "data-cloud-capability");
        response.put("genericModelIntegration", "ai-inference-capability");
        json(exchange, 200, Map.copyOf(response));
    }

    private void health(HttpExchange exchange, String path) throws IOException {
        // Liveness answers only whether the HTTP process can serve requests. Dependency
        // probes belong to readiness and may call remote stores/providers; do not make a
        // live process look dead because a dependency is unavailable.
        if ("/health/live".equals(path)) {
            json(exchange, 200, Map.of("status", "LIVE"));
            return;
        }
        // This endpoint only runs after MediaRuntime composition has completed and the
        // HTTP service has started accepting requests. Dependency health belongs to readiness.
        if ("/health/startup".equals(path)) {
            json(exchange, 200, Map.of("status", "STARTED"));
            return;
        }
        if ("/metrics".equals(path)) {
            String accept = exchange.getRequestHeaders().getFirst("Accept");
            String metricsContentType = metricsContentType(accept);
            if (metricsContentType != null) {
                byte[] bytes = runtime.prometheusMetrics(metricsContentType).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", metricsContentType);
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.sendResponseHeaders(200, bytes.length);
                try (var output = exchange.getResponseBody()) { output.write(bytes); }
                return;
            }
        }
        if ("/info".equals(path)) {
            json(exchange, 200, Map.of(
                    "service", "media",
                    "metadataIntegration", "data-cloud-capability",
                    "genericModelIntegration", "ai-inference-capability"));
            return;
        }
        if ("/health".equals(path) || "/api/v1/health".equals(path)) {
            Map<String, Object> snapshot = runtime.healthSnapshot();
            int status = "UP".equals(snapshot.get("status")) ? 200 : 503;
            json(exchange, status, snapshot);
            return;
        }
        boolean ready = runtime.ready();
        if ("/health/ready".equals(path) || "/ready".equals(path)) {
            Map<String, Object> readiness = runtime.readinessSnapshot();
            json(exchange, ready ? 200 : 503, Map.of(
                    "status", ready ? "READY" : "NOT_READY",
                    "readinessScope", runtime.config().isolatedDevelopmentExecution()
                            ? "CORE_EXECUTION" : "FULL_PRODUCT",
                    "coreExecutionReady", readiness.get("coreExecutionReady"),
                    "fullProductReady", readiness.get("fullProductReady")));
        } else if ("/metrics".equals(path)) {
            Map<String, Object> snapshot = runtime.healthSnapshot();
            json(exchange, 200, Map.of(
                    "service", "media", "ready", ready,
                    "fullProductReady", snapshot.get("fullProductReady"),
                    "activeJobs", snapshot.get("activeJobs"),
                    "activeStreams", snapshot.get("activeStreams")));
        }
    }

    private static String metricsContentType(String accept) {
        if (accept == null) return null;
        double openMetricsQuality = 0.0;
        double prometheusQuality = 0.0;
        for (String range : accept.split(",")) {
            String[] parameters = range.trim().split(";");
            String mediaType = parameters[0].trim().toLowerCase(java.util.Locale.ROOT);
            double quality = acceptedQuality(parameters);
            if (mediaType.equals("application/openmetrics-text")) {
                openMetricsQuality = Math.max(openMetricsQuality, quality);
            } else if (mediaType.equals("text/plain")) {
                prometheusQuality = Math.max(prometheusQuality, quality);
            }
        }
        if (openMetricsQuality <= 0.0 && prometheusQuality <= 0.0) return null;
        if (openMetricsQuality >= prometheusQuality) {
            return "application/openmetrics-text; version=1.0.0; charset=utf-8";
        }
        return "text/plain; version=0.0.4; charset=utf-8";
    }

    private static double acceptedQuality(String[] parameters) {
        double quality = 1.0;
        boolean sawQuality = false;
        for (int index = 1; index < parameters.length; index++) {
            String parameter = parameters[index].trim();
            int equals = parameter.indexOf('=');
            if (equals < 0 || !parameter.substring(0, equals).trim().equalsIgnoreCase("q")) continue;
            if (sawQuality) return 0.0;
            sawQuality = true;
            String value = parameter.substring(equals + 1).trim();
            if (!value.matches("(?:0(?:\\.\\d{0,3})?|1(?:\\.0{0,3})?)")) return 0.0;
            quality = Double.parseDouble(value);
        }
        return quality;
    }

    private MediaConsentAdministration requireConsentAdministration() {
        if (consentAdministration == null || !consentAdministration.ready()) {
            throw new MediaConsentAdministration.OwnerUnavailableException();
        }
        return consentAdministration;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static byte[] boundedBody(HttpExchange exchange, int maximum) throws IOException {
        return boundedBody(exchange, maximum, false);
    }

    static byte[] boundedBody(HttpExchange exchange, int maximum, boolean allowEmpty) throws IOException {
        if (maximum < 1) throw new IllegalArgumentException("maximum must be positive");
        byte[] bytes = exchange.getRequestBody().readNBytes(maximum + 1);
        if (bytes.length > maximum) throw new IllegalArgumentException("Request body exceeds " + maximum + " bytes");
        if (!allowEmpty && bytes.length == 0) throw new IllegalArgumentException("Request body is required");
        return bytes;
    }

    private static int jobListLimit(HttpExchange exchange) {
        return queryLimit(exchange, 100, true);
    }

    private static int queryLimit(HttpExchange exchange, int fallback) {
        return queryLimit(exchange, fallback, false);
    }

    private static int queryLimit(
            HttpExchange exchange, int fallback, boolean rejectUnsupportedParameters) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) return fallback;
        Integer limit = null;
        for (String part : query.split("&", -1)) {
            String[] pair = part.split("=", 2);
            if (pair.length > 0 && "limit".equals(decode(pair[0]))) {
                if (limit != null || pair.length != 2) {
                    throw new IllegalArgumentException("limit must be supplied once with a value");
                }
                try {
                    limit = Integer.parseInt(decode(pair[1]));
                } catch (NumberFormatException failure) {
                    throw new IllegalArgumentException("limit must be an integer", failure);
                }
                if (limit < 1 || limit > 1_000) {
                    throw new IllegalArgumentException("limit must be between 1 and 1000");
                }
            } else if (rejectUnsupportedParameters) {
                throw new IllegalArgumentException("Unsupported query parameter");
            }
        }
        return limit == null ? fallback : limit;
    }

    /** Optional exact request identity for a read-only reconciliation lookup. */
    private static String reconciliationRequestId(HttpExchange exchange) {
        rejectUnsupportedQueryParameters(exchange, Set.of("requestId"));
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) return null;
        String requestId = null;
        for (String part : query.split("&")) {
            String[] pair = part.split("=", 2);
            if (pair.length > 0 && "requestId".equals(decode(pair[0]))) {
                if (requestId != null || pair.length != 2) {
                    throw new IllegalArgumentException("requestId must be supplied once");
                }
                // URLDecoder implements form-url-encoded semantics, where a raw plus
                // becomes a space. This is an opaque identity in a URI query, so keep
                // literal '+' distinct and only decode percent escapes.
                requestId = decodeOpaqueQueryValue(pair[1]);
                if (requestId.isBlank() || requestId.codePointCount(0, requestId.length()) > 255) {
                    throw new IllegalArgumentException("requestId must contain between 1 and 255 characters");
                }
            }
        }
        return requestId;
    }

    static boolean matchesRequestIdentity(ProcessingJob job, String requestId) {
        return requestId == null || requestId.equals(job.requestId());
    }

    private static String requiredHeader(HttpExchange exchange, String name) {
        if ("X-Tenant-Id".equalsIgnoreCase(name)) return authenticatedPrincipal(exchange).tenantId();
        if ("X-Principal-Id".equalsIgnoreCase(name)) return authenticatedPrincipal(exchange).principalId();
        List<String> values = exchange.getRequestHeaders().get(name);
        if (values == null || values.size() != 1 || values.get(0).isBlank()) {
            throw new IllegalArgumentException(name + " header must be supplied exactly once");
        }
        String value = values.get(0);
        if ("Idempotency-Key".equalsIgnoreCase(name)
                && value.codePointCount(0, value.length()) > 255) {
            throw new IllegalArgumentException("Idempotency-Key header exceeds 255 characters");
        }
        return value.trim();
    }

    private static String requiredStreamToken(HttpExchange exchange) {
        String token = requiredHeader(exchange, "X-Stream-Token");
        if (token.codePointCount(0, token.length()) < 32) {
            throw new IllegalArgumentException("X-Stream-Token must contain at least 32 characters");
        }
        return token;
    }

    private static String requiredCorrelationHeader(HttpExchange exchange) {
        List<String> values = exchange.getRequestHeaders().get("X-Correlation-Id");
        if (values != null && values.size() == 1 && values.get(0) != null
                && values.get(0).codePointCount(0, values.get(0).length()) > 255) {
            throw new IllegalArgumentException("X-Correlation-Id header exceeds 255 characters");
        }
        String value = requiredHeader(exchange, "X-Correlation-Id");
        return value;
    }

    private static String optionalCorrelationHeader(HttpExchange exchange) {
        List<String> values = exchange.getRequestHeaders().get("X-Correlation-Id");
        if (values == null || values.isEmpty()) return UUID.randomUUID().toString();
        if (values.size() != 1 || values.getFirst() == null) {
            throw new IllegalArgumentException("X-Correlation-Id must be supplied at most once");
        }
        String value = values.getFirst().trim();
        if (value.isBlank()) return UUID.randomUUID().toString();
        if (value.length() > 255 || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("X-Correlation-Id must not exceed 255 characters or contain controls");
        }
        return value;
    }

    private static MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticatedPrincipal(
            HttpExchange exchange) {
        MediaSourceAuthorizationContracts.AuthenticatedPrincipal principal =
                MediaSecurityFilter.authenticatedPrincipal(exchange);
        if (principal == null) throw new SecurityException("Authenticated Media identity is unavailable");
        return principal;
    }

    private static String optionalHeader(HttpExchange exchange, String name, String fallback) {
        String value = exchange.getRequestHeaders().getFirst(name);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static boolean booleanHeader(HttpExchange exchange, String name, boolean fallback) {
        List<String> values = exchange.getRequestHeaders().get(name);
        if (values == null || values.isEmpty()) return fallback;
        if (values.size() != 1 || values.get(0) == null) {
            throw new IllegalArgumentException(name + " header must be supplied at most once");
        }
        String value = values.get(0);
        String normalized = value.trim();
        if ("true".equalsIgnoreCase(normalized)) return true;
        if ("false".equalsIgnoreCase(normalized)) return false;
        throw new IllegalArgumentException(name + " must be true or false");
    }

    private void methodNotAllowed(HttpExchange exchange, String allow) throws IOException {
        exchange.getResponseHeaders().set("Allow", allow);
        error(exchange, 405, "METHOD_NOT_ALLOWED", "Method not allowed");
    }

    private void error(HttpExchange exchange, int status, String code, String message) throws IOException {
        error(exchange, status, code, message, Map.of());
    }

    private void admissionFailure(
            HttpExchange exchange, MediaCapabilityNotAdmittedException failure) throws IOException {
        int status;
        String code;
        String message;
        switch (failure.reason()) {
            case NOT_ADMITTED -> {
                status = 422;
                code = "MEDIA_CAPABILITY_NOT_ADMITTED";
                message = "The requested Media capability is not admitted";
            }
            case PROVIDER_UNAVAILABLE -> {
                status = 503;
                code = "MEDIA_PROVIDER_UNAVAILABLE";
                message = "The admitted Media capability is temporarily unavailable";
            }
            case POLICY_DENIED -> {
                status = 403;
                code = "MEDIA_POLICY_DENIED";
                message = "The Media request was denied by policy";
            }
            case SOURCE_VERSION_STALE -> {
                status = 409;
                code = "MEDIA_SOURCE_VERSION_STALE";
                message = "The Media source version is stale; select a current version";
            }
            default -> throw new IllegalStateException("Unhandled Media admission reason");
        }
        error(exchange, status, code, message, Map.of(
                "reason", failure.reason().name(),
                "modality", failure.modality()));
    }

    private void error(
            HttpExchange exchange, int status, String code, String message, Map<String, ?> details)
            throws IOException {
        error(exchange, status, code, message, isRetryable(status), details);
    }

    private void error(
            HttpExchange exchange, int status, String code, String message,
            boolean retryable, Map<String, ?> details) throws IOException {
        String requestId = safeIdentity(exchange.getRequestHeaders().getFirst("X-Request-ID"));
        if (requestId == null) requestId = UUID.randomUUID().toString();
        String correlationId = safeIdentity(exchange.getRequestHeaders().getFirst("X-Correlation-ID"));
        if (correlationId == null) correlationId = requestId;
        exchange.getResponseHeaders().set("X-Request-ID", requestId);
        exchange.getResponseHeaders().set("X-Correlation-ID", correlationId);
        if (status == 429) exchange.getResponseHeaders().set("Retry-After", "1");
        var outage = MediaDevOutage.classify(exchange.getRequestURI().getRawPath(), code);
        if (outage.isPresent()) {
            // DEV lane provider outage: shared outcome vocabulary, the no-fallback policy and a bounded-label counter.
            details = MediaDevOutage.enrich(outage.get(), details);
            runtime.workflowMetrics().recordLocalProviderOutage(outage.get().lane(), outage.get().outcome());
        }
        Map<String, Object> error = new java.util.LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        // A fenced speech request can only be reconciled; retrying cannot start it again.
        error.put("retryable", retryable && !"REQUEST_OUTCOME_UNKNOWN".equals(code)
                && !"SPEECH_OUTCOME_UNKNOWN".equals(code));
        error.put("evidenceRefs", List.of());
        error.put("actionRefs", List.of());
        if (details != null && !details.isEmpty()) error.put("details", Map.copyOf(details));
        json(exchange, status, Map.of(
                "error", Map.copyOf(error),
                "meta", Map.of("requestId", requestId, "correlationId", correlationId,
                        "timestamp", Instant.now().toString(), "apiVersion", "1.0.0")));
    }

    private void json(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = body instanceof MediaDevQualityRoutes.PreSerializedJson encoded
                ? encoded.bytes() : mapper.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        if (!"private, no-store".equals(exchange.getResponseHeaders().getFirst("Cache-Control"))) {
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) { output.write(bytes); }
    }

    private static void operationStatusHeaders(HttpExchange exchange, String statusPath) {
        exchange.getResponseHeaders().set("Location", statusPath);
        exchange.getResponseHeaders().set("Retry-After", "1");
    }

    private static String decode(String value) { return URLDecoder.decode(value, StandardCharsets.UTF_8); }

    /** Decode an opaque URI query value without accepting lossy malformed UTF-8 replacement. */
    private static String decodeOpaqueQueryValue(String value) {
        validatePercentEncodedUtf8(value);
        return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    private static String decodePathSegment(String value) {
        validatePercentEncodedUtf8(value);
        String decoded = URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
        if (decoded.indexOf('/') >= 0 || decoded.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("Path identifier must not contain a separator");
        }
        return decoded;
    }

    /** Reject invalid UTF-8 octets in percent-encoded path identity before replacement decoding. */
    private static void validatePercentEncodedUtf8(String value) {
        for (int index = 0; index < value.length();) {
            if (value.charAt(index) != '%') {
                index++;
                continue;
            }
            ByteArrayOutputStream octets = new ByteArrayOutputStream();
            while (index < value.length() && value.charAt(index) == '%') {
                if (index + 2 >= value.length()) {
                    throw new IllegalArgumentException("Path identifier contains an invalid escape");
                }
                int high = Character.digit(value.charAt(index + 1), 16);
                int low = Character.digit(value.charAt(index + 2), 16);
                if (high < 0 || low < 0) {
                    throw new IllegalArgumentException("Path identifier contains an invalid escape");
                }
                octets.write((high << 4) | low);
                index += 3;
            }
            try {
                StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(octets.toByteArray()));
            } catch (CharacterCodingException invalidUtf8) {
                throw new IllegalArgumentException("Path identifier contains invalid UTF-8", invalidUtf8);
            }
        }
    }

    private static boolean isRetryable(int status) {
        return status == 429 || status == 502 || status == 503 || status == 504;
    }

    private static String safeIdentity(String value) {
        if (value == null || value.isBlank() || value.length() > 255) return null;
        return value.chars().allMatch(character -> character >= 0x21 && character <= 0x7e) ? value : null;
    }

    private record ConsentGrantBody(
            String requestId,
            Set<String> purposes,
            Set<String> allowedRegions,
            boolean externalProcessingAllowed,
            boolean biometricProcessingAllowed,
            Instant expiresAt) {
        private ConsentGrantBody {
            purposes = Set.copyOf(purposes == null ? Set.of() : purposes);
            allowedRegions = Set.copyOf(allowedRegions == null ? Set.of() : allowedRegions);
            if (expiresAt != null) {
                Instant persistedPrecision = Instant.ofEpochMilli(expiresAt.toEpochMilli());
                if (!persistedPrecision.equals(expiresAt)) {
                    throw new IllegalArgumentException("expiresAt must have millisecond precision");
                }
                expiresAt = persistedPrecision;
            }
        }
    }

    /** Canonical HTTP projection; retention is explicit ISO-8601 text, never session expiry. */
    private record UploadSessionObservation(
            String uploadId,
            String tenantId,
            String principalId,
            String fileName,
            String contentType,
            long expectedSizeBytes,
            String expectedSha256,
            String classification,
            String retention,
            Instant createdAt,
            Instant expiresAt,
            long bytesReceived,
            int nextChunkIndex,
            UploadStatus status,
            Map<String, Object> metadata) {
        private static UploadSessionObservation from(UploadSession session) {
            return new UploadSessionObservation(session.uploadId(), session.tenantId(), session.principalId(),
                    session.fileName(), session.contentType(), session.expectedSizeBytes(), session.expectedSha256(),
                    session.classification(), session.retention().toString(), session.createdAt(), session.expiresAt(),
                    session.bytesReceived(), session.nextChunkIndex(), session.status(), session.metadata());
        }
    }

    private static int boundedInt(Object value, String name) {
        if (!(value instanceof Integer || value instanceof Long || value instanceof Short)) {
            throw new IllegalArgumentException(name + " must be an integer");
        }
        long number = ((Number) value).longValue();
        if (number < 1 || number > 1_000_000) throw new IllegalArgumentException(name + " is out of range");
        return (int) number;
    }

    private static Map<String, Object> devRenderView(MediaDevProjectRenderRuntime.RenderResult result) {
        MediaArtifact artifact = result.artifact();
        Map<String, Object> view = new java.util.LinkedHashMap<>();
        view.put("renderId", artifact.artifactId());
        view.put("artifact", Map.of(
                "artifactId", artifact.artifactId(),
                "artifactVersionId", artifact.versionId(),
                "contentType", artifact.contentType(),
                "sizeBytes", artifact.sizeBytes(),
                "sha256", artifact.sha256(),
                "artifactPath", "/api/v1/artifacts/" + artifact.artifactId()));
        view.put("lineage", result.lineage());
        view.put("replayed", result.replayed());
        view.put("scope", "DEV_ONLY");
        return view;
    }


    static String sceneGraphBindingFailureSummary(String stage, IllegalStateException failure) {
        Throwable cause = failure.getCause();
        String sqlState = cause instanceof java.sql.SQLException sql && sql.getSQLState() != null
                && sql.getSQLState().matches("[A-Z0-9]{5}") ? sql.getSQLState() : "none";
        return "DEV SceneGraph binding failed stage=" + stage + " type=" + failure.getClass().getSimpleName()
                + " cause=" + (cause == null ? "none" : cause.getClass().getSimpleName()) + " sqlState=" + sqlState;
    }

    private List<ProjectSceneGraphBinding.GraphDraft> sceneGraphDrafts(Object raw, String tenant, String principal,
                                                                     String workspace) {
        if (!(raw instanceof List<?> graphs) || graphs.isEmpty() || graphs.size() > 256) {
            throw new IllegalArgumentException("graphs must contain 1-256 entries");
        }
        return graphs.stream().map(value -> {
            Map<String, Object> graph = stringMap(value, "scene graph");
            requireExactKeys(graph, Set.of("sceneGraphId", "semanticVersion", "content", "sources"), "scene graph");
            Map<String, Object> content = stringMap(graph.get("content"), "scene graph content");
            if (!(graph.get("sources") instanceof List<?> sources) || sources.isEmpty() || sources.size() > 256) {
                throw new IllegalArgumentException("scene graph sources must contain 1-256 entries");
            }
            List<SourceVersion> exact = sources.stream().map(rawSource -> {
                Map<String, Object> source = stringMap(rawSource, "scene graph source");
                requireExactKeys(source, Set.of("artifactId", "versionId"), "scene graph source");
                return new SourceVersion(requiredString(source.get("artifactId"), "artifactId"),
                        requiredString(source.get("versionId"), "versionId"));
            }).toList();
            devReferenceSceneRuntime.validateProjectGraph(tenant, principal, workspace, content, exact);
            return new ProjectSceneGraphBinding.GraphDraft(requiredString(graph.get("sceneGraphId"), "sceneGraphId"),
                    requiredString(graph.get("semanticVersion"), "semanticVersion"),
                    MediaJobRequestFingerprint.canonicalJson(content).getBytes(java.nio.charset.StandardCharsets.UTF_8), exact);
        }).toList();
    }

    private static List<Edit> toTimelineEdits(Object rawEdits) {
        if (!(rawEdits instanceof List<?> edits) || edits.isEmpty() || edits.size() > 10_000) {
            throw new IllegalArgumentException("timeline edits must contain between one and 10000 operations");
        }
        return edits.stream().map(MediaHttpHandler::toTimelineEdit).toList();
    }

    private static Edit toTimelineEdit(Object rawEdit) {
        Map<String, Object> edit = stringMap(rawEdit, "timeline edit");
        String type = requiredString(edit.get("type"), "timeline edit type");
        return switch (type) {
            case "addScene" -> {
                requireExactKeys(edit, Set.of("type", "sceneId", "order"), type);
                yield new AddScene(new Scene(requiredString(edit.get("sceneId"), "sceneId"),
                        requiredInteger(edit.get("order"), "scene order")));
            }
            case "removeScene" -> {
                requireExactKeys(edit, Set.of("type", "sceneId"), type);
                yield new RemoveScene(requiredString(edit.get("sceneId"), "sceneId"));
            }
            case "addTrack" -> {
                Set<String> keys = new java.util.HashSet<>(Set.of("type", "trackId", "sceneId", "trackKind", "order"));
                if (edit.containsKey("semanticRole")) keys.add("semanticRole");
                requireExactKeys(edit, keys, type);
                final TrackKind kind;
                try { kind = TrackKind.valueOf(requiredString(edit.get("trackKind"), "trackKind")); }
                catch (RuntimeException invalidKind) { throw new IllegalArgumentException("track kind is invalid", invalidKind); }
                final TrackSemanticRole semanticRole;
                try {
                    semanticRole = edit.containsKey("semanticRole")
                            ? TrackSemanticRole.valueOf(requiredString(edit.get("semanticRole"), "semanticRole"))
                            : null;
                } catch (RuntimeException invalidRole) {
                    throw new IllegalArgumentException("track semanticRole is invalid", invalidRole);
                }
                yield new AddTrack(new Track(requiredString(edit.get("trackId"), "trackId"),
                        requiredString(edit.get("sceneId"), "sceneId"), kind,
                        requiredInteger(edit.get("order"), "track order"), semanticRole));
            }
            case "removeTrack" -> {
                requireExactKeys(edit, Set.of("type", "trackId"), type);
                yield new RemoveTrack(requiredString(edit.get("trackId"), "trackId"));
            }
            case "putClip" -> {
                requireExactKeys(edit, Set.of("type", "clip"), type);
                yield new PutClip(toClip(edit.get("clip")));
            }
            case "removeClip" -> {
                requireExactKeys(edit, Set.of("type", "clipId"), type);
                yield new RemoveClip(requiredString(edit.get("clipId"), "clipId"));
            }
            default -> throw new IllegalArgumentException("timeline edit type is not supported by this DEV_ONLY route");
        };
    }

    private static Clip toClip(Object rawClip) {
        Map<String, Object> clip = stringMap(rawClip, "clip");
        // A FILE selector is only a request to use an exact recording. It cannot issue approval.
        // Registered credits still require the dedicated owner-checked attach operation.
        boolean file = clip.containsKey("fileNarrationSource");
        requireExactKeys(clip, file
                ? Set.of("clipId", "sceneId", "trackId", "source", "sourceIn", "sourceOut",
                        "storyStart", "storyDuration", "fileNarrationSource")
                : Set.of("clipId", "sceneId", "trackId", "source", "sourceIn", "sourceOut",
                        "storyStart", "storyDuration"), "clip");
        Map<String, Object> source = stringMap(clip.get("source"), "clip source");
        requireExactKeys(source, Set.of("artifactId", "artifactVersionId"), "clip source");
        return new Clip(requiredString(clip.get("clipId"), "clipId"),
                requiredString(clip.get("sceneId"), "sceneId"), requiredString(clip.get("trackId"), "trackId"),
                new SourceVersion(requiredString(source.get("artifactId"), "artifactId"),
                        requiredString(source.get("artifactVersionId"), "artifactVersionId")),
                toRationalTime(clip.get("sourceIn"), "sourceIn"),
                toRationalTime(clip.get("sourceOut"), "sourceOut"),
                toRationalTime(clip.get("storyStart"), "storyStart"),
                toRationalTime(clip.get("storyDuration"), "storyDuration"), null, null,
                file ? toFileNarrationSource(clip.get("fileNarrationSource")) : null);
    }

    private static FileNarrationSource toFileNarrationSource(Object raw) {
        Map<String, Object> source = stringMap(raw, "fileNarrationSource");
        requireExactKeys(source, Set.of("narrationId", "approvedScript", "locale", "purposeRef",
                "contentSha256", "performanceApprovalRef", "voiceRightsRef", "timeMapRef"), "fileNarrationSource");
        Map<String, Object> script = stringMap(source.get("approvedScript"), "approvedScript");
        requireExactKeys(script, Set.of("artifactId", "versionId"), "approvedScript");
        return new FileNarrationSource(requiredString(source.get("narrationId"), "narrationId"),
                new MediaArtifactVersionReference(requiredString(script.get("artifactId"), "artifactId"),
                        requiredString(script.get("versionId"), "versionId")),
                requiredString(source.get("locale"), "locale"), requiredString(source.get("purposeRef"), "purposeRef"),
                requiredString(source.get("contentSha256"), "contentSha256"),
                requiredString(source.get("performanceApprovalRef"), "performanceApprovalRef"),
                requiredString(source.get("voiceRightsRef"), "voiceRightsRef"),
                requiredString(source.get("timeMapRef"), "timeMapRef"));
    }

    private static RationalTime toRationalTime(Object rawTime, String field) {
        Map<String, Object> time = stringMap(rawTime, field);
        requireExactKeys(time, Set.of("ticks", "rateNumerator", "rateDenominator", "clock"), field);
        final Clock clock;
        try { clock = Clock.valueOf(requiredString(time.get("clock"), field + ".clock")); }
        catch (RuntimeException invalidClock) { throw new IllegalArgumentException(field + ".clock is invalid", invalidClock); }
        return new RationalTime(requiredExactLong(time.get("ticks"), field + ".ticks"),
                requiredExactLong(time.get("rateNumerator"), field + ".rateNumerator"),
                requiredExactLong(time.get("rateDenominator"), field + ".rateDenominator"), clock);
    }

    private static long requiredExactLong(Object value, String field) {
        if (!(value instanceof String text) || !text.matches("0|[1-9][0-9]*")) {
            throw new IllegalArgumentException(field + " must be a canonical non-negative decimal string");
        }
        try { return Long.parseLong(text); }
        catch (NumberFormatException outOfRange) { throw new IllegalArgumentException(field + " exceeds signed 64-bit range", outOfRange); }
    }

    private static Map<String, Object> stringMap(Object value, String field) {
        if (!(value instanceof Map<?, ?> raw)) throw new IllegalArgumentException(field + " must be an object");
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (!(entry.getKey() instanceof String key)) throw new IllegalArgumentException(field + " has an invalid field name");
            result.put(key, entry.getValue());
        }
        return result;
    }

    private static Set<String> requiredStringSet(Object value, String field) {
        if (!(value instanceof List<?> items)) throw new IllegalArgumentException(field + " must be an array");
        boolean emptyAllowed = "allowedRegions".equals(field);
        if ((!emptyAllowed && items.isEmpty()) || items.size() > ("purposes".equals(field) ? 64 : 128)) {
            throw new IllegalArgumentException(field + " has an invalid item count");
        }
        java.util.LinkedHashSet<String> normalized = new java.util.LinkedHashSet<>();
        for (Object item : items) {
            String text = requiredString(item, field + " item").trim();
            if (text.isEmpty() || text.codePointCount(0, text.length()) > 255
                    || text.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException(field + " items must be bounded nonempty text");
            }
            if (!normalized.add(text.toLowerCase(java.util.Locale.ROOT))) {
                throw new IllegalArgumentException(field + " must not contain duplicate values");
            }
        }
        return Set.copyOf(normalized);
    }

    private static boolean requiredBoolean(Object value, String field) {
        if (!(value instanceof Boolean result)) throw new IllegalArgumentException(field + " must be a boolean");
        return result;
    }

    private static Instant requiredInstant(Object value, String field) {
        String text = requiredString(value, field);
        try {
            return Instant.parse(text);
        } catch (java.time.format.DateTimeParseException invalid) {
            throw new IllegalArgumentException(field + " must be an ISO-8601 instant", invalid);
        }
    }

    private static void validateConsentGrantBody(ConsentGrantBody body) {
        if (body.purposes().isEmpty() || body.purposes().size() > 64 || body.allowedRegions().size() > 128) {
            throw new IllegalArgumentException("Consent grant scope exceeds the supported bounds");
        }
        if (body.externalProcessingAllowed() && body.allowedRegions().isEmpty()) {
            throw new IllegalArgumentException("allowedRegions is required for external processing");
        }
    }

    private static String canonicalSet(Set<String> values) {
        List<String> sorted = values == null ? List.of()
                : values.stream().map(value -> value.toLowerCase(java.util.Locale.ROOT)).sorted().toList();
        StringBuilder canonical = new StringBuilder().append(sorted.size()).append(':');
        for (String value : sorted) canonical.append(value.length()).append(':').append(value);
        return canonical.toString();
    }

    private static void requireRequestId(String requestId) {
        if (requestId == null || !requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new IllegalArgumentException("requestId must be a 1-128 character opaque identifier");
        }
    }

    private static String optionalSingleHeader(HttpExchange exchange, String name) {
        List<String> values = exchange.getRequestHeaders().get(name);
        if (values == null) return null;
        if (values.size() != 1 || values.getFirst() == null) {
            throw new IllegalArgumentException(name + " must be supplied at most once");
        }
        String value = values.getFirst().trim();
        if (value.isBlank() || value.codePointCount(0, value.length()) > 255
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(name + " must be bounded nonempty text");
        }
        return value;
    }

    private static long consentVersionFromIfMatch(HttpExchange exchange) {
        List<String> values = exchange.getRequestHeaders().get("If-Match");
        if (values == null || values.size() != 1 || values.getFirst() == null) {
            throw new IllegalArgumentException("If-Match must contain the expected consent version exactly once");
        }
        String value = values.getFirst().trim();
        if (value.startsWith("W/")) throw new IllegalArgumentException("If-Match must use a strong version");
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            value = value.substring(1, value.length() - 1);
        }
        if (!value.matches("[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException("If-Match must be a positive consent version or its strong ETag");
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("If-Match consent version is outside the supported range", invalid);
        }
    }

    private static String consentEtag(long version) {
        return "\"" + version + "\"";
    }

    private static Map<String, Object> consentRecordPayload(MediaConsentAdministration.ConsentRecord record) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tenantId", record.tenantId());
        payload.put("consentId", record.consentId());
        payload.put("principalId", record.principalId());
        payload.put("purposes", record.purposes());
        payload.put("allowedRegions", record.allowedRegions());
        payload.put("externalProcessingAllowed", record.externalProcessingAllowed());
        payload.put("biometricProcessingAllowed", record.biometricProcessingAllowed());
        payload.put("grantedAt", record.grantedAt());
        payload.put("expiresAt", record.expiresAt());
        payload.put("revokedAt", record.revokedAt());
        payload.put("version", record.version());
        return payload;
    }

    private void consentMutationResponse(HttpExchange exchange, int status,
            MediaConsentAdministration.ConsentMutationResult result, String outcome) throws IOException {
        privateNoStore(exchange);
        exchange.getResponseHeaders().set("ETag", consentEtag(result.record().version()));
        exchange.getResponseHeaders().set("X-Media-Consent-Receipt", result.receiptRef());
        exchange.getResponseHeaders().set("Idempotency-Replayed", Boolean.toString(result.replayed()));
        Map<String, Object> payload = consentRecordPayload(result.record());
        payload.put("outcome", outcome);
        payload.put("requestId", result.requestId());
        payload.put("consentRef", MediaConsentAdministration.consentRef(result.record()));
        payload.put("authorityRef", result.authorityRef());
        payload.put("observedAt", result.observedAt());
        json(exchange, status, payload);
    }

    private static void requireExactKeys(Map<String, Object> value, Set<String> expected, String field) {
        if (!value.keySet().equals(expected)) throw new IllegalArgumentException(field + " fields do not match its declared shape");
    }

    private static String requiredString(Object value, String field) {
        if (!(value instanceof String text)) throw new IllegalArgumentException(field + " must be a string");
        return text;
    }

    private static int requiredInteger(Object value, String field) {
        if (!(value instanceof Number number)) throw new IllegalArgumentException(field + " must be an integer");
        try {
            int integer = new java.math.BigDecimal(number.toString()).intValueExact();
            if (integer < 0) throw new IllegalArgumentException(field + " must be non-negative");
            return integer;
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException(field + " must be a non-negative 32-bit integer", invalid);
        }
    }

    private static TimelineSnapshot requireTimelineSnapshot(Revision revision, String timelineId) {
        if (revision == null || timelineId == null || timelineId.isBlank()) {
            throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
        }
        return revision.timelines().stream()
                .filter(snapshot -> snapshot.timelineId().equals(timelineId))
                .findFirst()
                .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
    }

    private void requireCurrentTimelineSources(
            HttpExchange exchange,
            String tenantId,
            String principalId,
            Project project,
            String expectedHeadRevisionId,
            Revision sourceRevision,
            TimelineSnapshot sourceTimeline,
            java.util.stream.Stream<Clip> clips) {
        String projectWorkspaceId = project == null ? null : project.workspaceId();
        if (projectWorkspaceId == null || projectWorkspaceId.isBlank()
                || !projectWorkspaceId.equals(projectWorkspaceId.strip())
                || sourceRevision == null || sourceTimeline == null
                || !tenantId.equals(project.tenantId()) || !principalId.equals(project.ownerPrincipalId())
                || !project.projectId().equals(sourceRevision.projectId())
                || !expectedHeadRevisionId.equals(expectedHeadRevisionId.strip())) {
            throw new WorkspaceProducerAuthorityUnavailableException();
        }
        List<MediaArtifactVersionReference> sourceRefs = clips.flatMap(clip -> {
            var source = new MediaArtifactVersionReference(clip.source().artifactId(), clip.source().artifactVersionId());
            return clip.fileNarrationSource() == null ? java.util.stream.Stream.of(source)
                    : java.util.stream.Stream.of(source, clip.fileNarrationSource().approvedScript());
        }).distinct().toList();
        if (sourceRefs.isEmpty()) return;
        Map<MediaArtifactVersionReference, String> sourceWorkspaces = new LinkedHashMap<>();
        for (MediaArtifactVersionReference ref : sourceRefs) {
            final boolean exactArtifactAvailable;
            try {
                exactArtifactAvailable = runtime.artifact(tenantId, principalId, ref).isPresent();
            } catch (RuntimeException unavailable) {
                throw new WorkspaceProducerAuthorityUnavailableException();
            }
            if (!exactArtifactAvailable) {
                throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
            }
            final String sourceWorkspaceId;
            try {
                sourceWorkspaceId = runtime.artifactWorkspaceId(
                        tenantId, principalId, ref.artifactId(), ref.versionId()).orElse(null);
            } catch (RuntimeException unavailable) {
                throw new WorkspaceProducerAuthorityUnavailableException();
            }
            if (sourceWorkspaceId == null || sourceWorkspaceId.isBlank()
                    || !sourceWorkspaceId.equals(sourceWorkspaceId.strip())) {
                throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
            }
            sourceWorkspaces.put(ref, sourceWorkspaceId);
        }
        MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated =
                MediaSecurityFilter.authenticatedPrincipal(exchange);
        if (authenticated == null || !tenantId.equals(authenticated.tenantId())
                || !principalId.equals(authenticated.principalId())) {
            throw new MediaDevProjectRenderRuntime.SourceUseAuthorityUnavailableException();
        }
        for (MediaArtifactVersionReference ref : sourceRefs) {
            var projectContext = new MediaSourceAuthorizationContracts.ProjectReferenceBinding(
                    sourceWorkspaces.get(ref), projectWorkspaceId, project.projectId(), expectedHeadRevisionId,
                    sourceRevision.revisionId(), sourceTimeline.timelineId(), sourceTimeline.semanticVersionId());
            MediaSourceAuthorizationContracts.Decision decision = runtime.authorizeProjectTimelineSourceReference(
                    tenantId, principalId, ref, projectContext, authenticated);
            if (decision == null
                    || decision.status() == MediaSourceAuthorizationContracts.Status.UNAVAILABLE) {
                throw new MediaDevProjectRenderRuntime.SourceUseAuthorityUnavailableException();
            }
            if (decision.status() != MediaSourceAuthorizationContracts.Status.ALLOWED
                    || decision.evidence() == null) {
                throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
            }
        }
    }

    private static DevRevisionView devRevisionView(Revision revision) {
        return new DevRevisionView(revision.tenantId(), revision.projectId(), revision.revisionId(),
                revision.parentRevisionId(), revision.timelines().stream().map(snapshot -> new DevTimelineView(
                        snapshot.semanticVersionId(), new DevTimelineGraphView(snapshot.graph().timelineId(),
                        snapshot.graph().scenes(), snapshot.graph().tracks().stream()
                        .map(track -> new DevTrackView(track.trackId(), track.sceneId(), track.kind(),
                                track.order(), track.semanticRole())).toList(), snapshot.graph().clips().stream()
                        .map(clip -> new DevClipView(clip.clipId(), clip.sceneId(), clip.trackId(), clip.source(),
                                devTimeView(clip.sourceIn()), devTimeView(clip.sourceOut()),
                                devTimeView(clip.storyStart()), devTimeView(clip.storyDuration()),
                                clip.fileNarrationSource(), clip.registeredCreditSource())).toList()))).toList());
    }

    private static DevRationalTimeView devTimeView(RationalTime time) {
        return new DevRationalTimeView(Long.toString(time.ticks()), Long.toString(time.rateNumerator()),
                Long.toString(time.rateDenominator()), time.clock());
    }

    private record DevRevisionView(String tenantId, String projectId, String revisionId, String parentRevisionId,
                                   List<DevTimelineView> timelines) { }
    private record DevTimelineView(String semanticVersionId, DevTimelineGraphView graph) { }
    private record DevTimelineGraphView(String timelineId, List<Scene> scenes, List<DevTrackView> tracks,
                                        List<DevClipView> clips) { }
    private record DevTrackView(String trackId, String sceneId, TrackKind kind, int order,
                                @JsonInclude(JsonInclude.Include.NON_NULL) TrackSemanticRole semanticRole) { }
    private record DevClipView(String clipId, String sceneId, String trackId, SourceVersion source,
                               DevRationalTimeView sourceIn, DevRationalTimeView sourceOut,
                               DevRationalTimeView storyStart, DevRationalTimeView storyDuration,
                               @JsonInclude(JsonInclude.Include.NON_NULL) FileNarrationSource fileNarrationSource,
                               @JsonInclude(JsonInclude.Include.NON_NULL) RegisteredCreditSource registeredCreditSource) { }
    private record DevRationalTimeView(String ticks, String rateNumerator, String rateDenominator, Clock clock) { }

    private record StreamSessionRegistrationView(StreamSessionView session, String connectionToken) { }

    /** HTTP body for media.operation.caption-version-write; converted into the validated contract request. */
    private record CaptionRegistrationBody(
            String requestId,
            String requestFingerprint,
            String sourceArtifactId,
            String sourceArtifactVersionId,
            String parentVersionKind,
            String parentVersionId,
            String sourceClockId,
            long ticksPerSecond,
            long sourceDurationTicks,
            String languageDisposition,
            String languageTag,
            java.util.List<CaptionSegmentBody> captionSegments,
            String purpose) {
        com.ghatana.media.runtime.MediaCaptionContracts.RegistrationRequest toRequest() {
            java.util.List<com.ghatana.media.runtime.MediaCaptionContracts.CaptionSegment> segments =
                    new java.util.ArrayList<>();
            if (captionSegments != null) {
                for (CaptionSegmentBody segment : captionSegments) {
                    if (segment == null) throw new IllegalArgumentException("caption segment is required");
                    segments.add(new com.ghatana.media.runtime.MediaCaptionContracts.CaptionSegment(
                            segment.segmentId(), segment.text() == null ? "" : segment.text(),
                            segment.startTick(), segment.endTick(),
                            com.ghatana.media.runtime.MediaCaptionContracts.SegmentOrigin.valueOf(
                                    segment.origin() == null ? "" : segment.origin()),
                            segment.speakerLabel() == null ? java.util.Optional.empty()
                                    : java.util.Optional.of(segment.speakerLabel())));
                }
            }
            return new com.ghatana.media.runtime.MediaCaptionContracts.RegistrationRequest(
                    requestId, sourceArtifactId, sourceArtifactVersionId,
                    com.ghatana.media.runtime.MediaCaptionContracts.ParentVersionKind.valueOf(
                            parentVersionKind == null ? "" : parentVersionKind),
                    parentVersionId, sourceClockId, ticksPerSecond, sourceDurationTicks,
                    com.ghatana.media.runtime.MediaCaptionContracts.LanguageDisposition.valueOf(
                            languageDisposition == null ? "" : languageDisposition),
                    languageTag == null ? java.util.Optional.empty() : java.util.Optional.of(languageTag),
                    segments,
                    purpose == null ? java.util.Optional.empty() : java.util.Optional.of(purpose));
        }
    }

    private record CaptionSegmentBody(
            String segmentId, String text, long startTick, long endTick,
            String origin, String speakerLabel) { }

    private record NativeLifecycleQuery(int limit, String cursor) { }

    /** Stable public artifact response; owner-issued version IDs remain internal. */
    private record ArtifactResponse(
            String tenantId,
            String principalId,
            String artifactId,
            String fileName,
            String contentType,
            long sizeBytes,
            String sha256,
            String objectReference,
            String classification,
            Instant createdAt,
            Instant expiresAt,
            Map<String, Object> metadata) {
        private static ArtifactResponse from(MediaArtifact artifact) {
            return new ArtifactResponse(artifact.tenantId(), artifact.principalId(), artifact.artifactId(),
                    artifact.fileName(), artifact.contentType(), artifact.sizeBytes(), artifact.sha256(),
                    artifact.objectReference(), artifact.classification(), artifact.createdAt(), artifact.expiresAt(),
                    artifact.metadata());
        }
    }

    /** HTTP projection that omits credential hashes and internal provider-attempt identifiers. */
    private record StreamSessionView(
            String tenantId,
            String sessionId,
            String principalId,
            StreamKind streamKind,
            String providerId,
            StreamState state,
            long lastSequence,
            long bufferedBytes,
            long maximumBufferedBytes,
            int reconnectCount,
            Instant leaseExpiresAt,
            Instant createdAt,
            Instant updatedAt,
            Instant closedAt,
            Map<String, Object> metadata,
            long version,
            long acknowledgementRevision,
            StreamFinality finality) { }
}
